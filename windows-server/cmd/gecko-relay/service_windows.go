//go:build windows

package main

import (
	"context"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"time"

	"gecko-relay/internal/config"

	"golang.org/x/sys/windows"
	"golang.org/x/sys/windows/svc"
	"golang.org/x/sys/windows/svc/eventlog"
	"golang.org/x/sys/windows/svc/mgr"
)

func programDataDir() string {
	pd := os.Getenv("ProgramData")
	if pd == "" {
		pd = `C:\ProgramData`
	}
	return filepath.Join(pd, "GeckoRelay")
}

func resolveActiveConfigPath(fallback string) string {
	svcCfg := filepath.Join(programDataDir(), "config.json")
	if _, err := os.Stat(svcCfg); err == nil {
		return svcCfg
	}
	return fallback
}

type relayWinService struct {
	cfgPath string
}

func (s *relayWinService) Execute(_ []string, r <-chan svc.ChangeRequest, changes chan<- svc.Status) (bool, uint32) {
	const cmdsAccepted = svc.AcceptStop | svc.AcceptShutdown
	changes <- svc.Status{State: svc.StartPending}

	cfg, _, err := config.LoadOrInit(s.cfgPath)
	if err != nil {
		return false, 1
	}
	logger, closer := buildLogger(s.cfgPath, cfg.LogFile, false)
	if closer != nil {
		defer closer.Close()
	}

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	// Supervised loop inside the service itself as a first line of always-alive defense
	// (backed up by Windows SCM SetRecoveryActions 24/7 auto-restart).
	doneCh := make(chan struct{})
	go func() {
		defer close(doneCh)
		for {
			err := serveUntilDone(ctx, cfg, logger)
			if ctx.Err() != nil {
				return
			}
			logger.Printf("Server loop exited unexpectedly (%v); restarting in 2s...", err)
			select {
			case <-ctx.Done():
				return
			case <-time.After(2 * time.Second):
			}
		}
	}()

	changes <- svc.Status{State: svc.Running, Accepts: cmdsAccepted}

loop:
	for {
		select {
		case c := <-r:
			switch c.Cmd {
			case svc.Interrogate:
				changes <- c.CurrentStatus
			case svc.Stop, svc.Shutdown:
				changes <- svc.Status{State: svc.StopPending}
				cancel()
				break loop
			}
		case <-doneCh:
			break loop
		}
	}

	select {
	case <-doneCh:
	case <-time.After(6 * time.Second):
	}
	return false, 0
}

func maybeRunAsWindowsService() (bool, error) {
	isSvc, err := svc.IsWindowsService()
	if err != nil || !isSvc {
		return false, err
	}
	cfgPath := filepath.Join(programDataDir(), "config.json")
	for i := 1; i < len(os.Args)-1; i++ {
		if os.Args[i] == "-config" || os.Args[i] == "--config" {
			cfgPath = os.Args[i+1]
		}
	}
	return true, svc.Run(ServiceName, &relayWinService{cfgPath: cfgPath})
}

func isProcessElevated() bool {
	return windows.GetCurrentProcessToken().IsElevated()
}

func relaunchElevated(sourceCfgPath string) error {
	exePath, err := os.Executable()
	if err != nil {
		return err
	}
	exePath, _ = filepath.Abs(exePath)

	args := fmt.Sprintf(`-source-config "%s" ensure-service`, sourceCfgPath)
	verbPtr, _ := windows.UTF16PtrFromString("runas")
	exePtr, _ := windows.UTF16PtrFromString(exePath)
	argPtr, _ := windows.UTF16PtrFromString(args)
	cwdPtr, _ := windows.UTF16PtrFromString(filepath.Dir(exePath))

	return windows.ShellExecute(0, verbPtr, exePtr, argPtr, cwdPtr, windows.SW_SHOWNORMAL)
}

// ensurePermanentWindowsService auto-elevates via UAC if needed, copies gecko-relay.exe
// and config.json into C:\ProgramData\GeckoRelay\, registers GeckoRelayService for
// Automatic Boot Startup + Always-Restart recovery, and starts it immediately in the background.
func ensurePermanentWindowsService(localCfgPath, migratedSourceCfg string) error {
	if !isProcessElevated() {
		fmt.Println("Requesting Windows Administrator permission to install & start GeckoRelayService...")
		srcCfg := localCfgPath
		if err := relaunchElevated(srcCfg); err != nil {
			return fmt.Errorf("UAC elevation declined or failed: %w", err)
		}
		return nil
	}

	targetDir := programDataDir()
	if err := os.MkdirAll(targetDir, 0o700); err != nil {
		return fmt.Errorf("create %s: %w", targetDir, err)
	}

	targetExe := filepath.Join(targetDir, "gecko-relay.exe")
	targetCfg := filepath.Join(targetDir, "config.json")

	// Preserve existing C:\ProgramData\GeckoRelay\config.json, OR migrate user's existing
	// Downloads\config.json so their Relay PSK stays unchanged!
	if _, err := os.Stat(targetCfg); os.IsNotExist(err) {
		candidates := []string{migratedSourceCfg, localCfgPath}
		for _, candidate := range candidates {
			if candidate == "" {
				continue
			}
			if _, sErr := os.Stat(candidate); sErr == nil {
				if data, rErr := os.ReadFile(candidate); rErr == nil {
					_ = os.WriteFile(targetCfg, data, 0o600)
					fmt.Printf("Migrated existing config & Relay PSK from: %s\n", candidate)
					break
				}
			}
		}
	}

	cfg, created, err := config.LoadOrInit(targetCfg)
	if err != nil {
		return err
	}

	m, err := mgr.Connect()
	if err != nil {
		return fmt.Errorf("connect Windows Service Manager: %w", err)
	}
	defer m.Disconnect()

	// If service already exists, stop it briefly so we can update gecko-relay.exe cleanly
	if existing, oErr := m.OpenService(ServiceName); oErr == nil {
		st, qErr := existing.Query()
		if qErr == nil && st.State != svc.Stopped {
			fmt.Println("Stopping previous GeckoRelayService instance for update...")
			_, _ = existing.Control(svc.Stop)
			deadline := time.Now().Add(8 * time.Second)
			for time.Now().Before(deadline) {
				st, qErr = existing.Query()
				if qErr != nil || st.State == svc.Stopped {
					break
				}
				time.Sleep(250 * time.Millisecond)
			}
		}
		existing.Close()
	}

	// Copy current executable into C:\ProgramData\GeckoRelay\gecko-relay.exe
	currentExe, err := os.Executable()
	if err != nil {
		return err
	}
	currentExe, _ = filepath.Abs(currentExe)

	// If an old foreground console window is still holding 127.0.0.1:8787, terminate other instances
	// (excluding our own installer PID) so the 24/7 background service binds port 8787 cleanly.
	myPIDFilter := fmt.Sprintf("PID ne %d", os.Getpid())
	_ = exec.Command("taskkill", "/F", "/FI", myPIDFilter, "/IM", filepath.Base(currentExe)).Run()
	_ = exec.Command("taskkill", "/F", "/FI", myPIDFilter, "/IM", "gecko-relay-windows-x64.exe").Run()
	_ = exec.Command("taskkill", "/F", "/FI", myPIDFilter, "/IM", "gecko-relay.exe").Run()
	time.Sleep(300 * time.Millisecond)

	if !strings.EqualFold(currentExe, targetExe) {
		if err := copyFile(currentExe, targetExe); err != nil {
			return fmt.Errorf("install binary to %s: %w", targetExe, err)
		}
	}

	svcConfig := mgr.Config{
		DisplayName:      ServiceDisplayName,
		Description:      ServiceDescription,
		StartType:        mgr.StartAutomatic,
		ErrorControl:     mgr.ErrorNormal,
		DelayedAutoStart: false,
	}

	s, err := m.OpenService(ServiceName)
	if err != nil {
		s, err = m.CreateService(ServiceName, targetExe, svcConfig, "-config", targetCfg)
		if err != nil {
			return fmt.Errorf("create service: %w", err)
		}
	} else {
		// Update existing service binary path & automatic start config
		if uErr := s.UpdateConfig(svcConfig); uErr != nil {
			s.Close()
			return fmt.Errorf("update service config: %w", uErr)
		}
	}
	defer s.Close()

	// Always-restart recovery on both crashes and non-zero exits (2s, 5s, 10s forever)
	_ = s.SetRecoveryActions([]mgr.RecoveryAction{
		{Type: mgr.ServiceRestart, Delay: 2 * time.Second},
		{Type: mgr.ServiceRestart, Delay: 5 * time.Second},
		{Type: mgr.ServiceRestart, Delay: 10 * time.Second},
	}, 60)
	_ = s.SetRecoveryActionsOnNonCrashFailures(true)
	_ = eventlog.InstallAsEventCreate(ServiceName, eventlog.Error|eventlog.Warning|eventlog.Info)

	// Start the background service now!
	st, err := s.Query()
	if err == nil && st.State != svc.Running && st.State != svc.StartPending {
		if err := s.Start(); err != nil {
			return fmt.Errorf("start service: %w", err)
		}
	}

	// Wait up to 5s for /healthz on local bind to confirm live background operation
	healthURL := "http://" + cfg.ListenAddr + "/healthz"
	healthy := false
	client := &http.Client{Timeout: 1 * time.Second}
	for i := 0; i < 15; i++ {
		resp, hErr := client.Get(healthURL)
		if hErr == nil {
			_ = resp.Body.Close()
			if resp.StatusCode == http.StatusOK {
				healthy = true
				break
			}
		}
		time.Sleep(300 * time.Millisecond)
	}

	printBanner(cfg, targetCfg, created)
	fmt.Println()
	if healthy {
		fmt.Println("  [SUCCESS] GeckoRelayService is RUNNING in the background!")
	} else {
		fmt.Println("  [STARTED] GeckoRelayService is registered and starting in the background.")
	}
	fmt.Println("  - Auto-Start on Boot : ENABLED (runs before Windows login, no window needed)")
	fmt.Println("  - Always-Restart     : ENABLED (auto-recovers within 2s if ever stopped/crashed)")
	fmt.Printf("  - Service Binary     : %s\n", targetExe)
	fmt.Printf("  - Background Log     : %s\n", filepath.Join(targetDir, cfg.LogFile))
	fmt.Println()
	fmt.Println("  You can close this window — the relay service stays running 24/7!")
	waitForEnterOnWindows()
	return nil
}

func copyFile(src, dst string) error {
	in, err := os.Open(src)
	if err != nil {
		return err
	}
	defer in.Close()

	out, err := os.OpenFile(dst, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0o755)
	if err != nil {
		return err
	}
	defer out.Close()

	if _, err := io.Copy(out, in); err != nil {
		return err
	}
	return out.Sync()
}

func uninstallWindowsService() error {
	m, err := mgr.Connect()
	if err != nil {
		return err
	}
	defer m.Disconnect()

	s, err := m.OpenService(ServiceName)
	if err != nil {
		return fmt.Errorf("service %s is not installed", ServiceName)
	}
	defer s.Close()

	_, _ = s.Control(svc.Stop)
	if err := s.Delete(); err != nil {
		return err
	}
	_ = eventlog.Remove(ServiceName)
	return nil
}

func startWindowsService() error {
	m, err := mgr.Connect()
	if err != nil {
		return err
	}
	defer m.Disconnect()

	s, err := m.OpenService(ServiceName)
	if err != nil {
		return err
	}
	defer s.Close()
	return s.Start()
}

func stopWindowsService() error {
	m, err := mgr.Connect()
	if err != nil {
		return err
	}
	defer m.Disconnect()

	s, err := m.OpenService(ServiceName)
	if err != nil {
		return err
	}
	defer s.Close()
	_, err = s.Control(svc.Stop)
	return err
}

func queryWindowsServiceStatus() (string, error) {
	m, err := mgr.Connect()
	if err != nil {
		return "", err
	}
	defer m.Disconnect()

	s, err := m.OpenService(ServiceName)
	if err != nil {
		return "", err
	}
	defer s.Close()

	st, err := s.Query()
	if err != nil {
		return "", err
	}
	switch st.State {
	case svc.Stopped:
		return "Stopped", nil
	case svc.StartPending:
		return "StartPending", nil
	case svc.StopPending:
		return "StopPending", nil
	case svc.Running:
		return "Running (24/7 Background Service)", nil
	default:
		return fmt.Sprintf("State(%d)", st.State), nil
	}
}
