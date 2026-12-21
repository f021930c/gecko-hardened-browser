//go:build windows

package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"time"
	"unsafe"

	"gecko-relay/internal/config"
	"gecko-relay/internal/server"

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
	logMgr, err := openLogManager(s.cfgPath, cfg, false)
	if err != nil {
		return false, 1
	}
	defer logMgr.Close()
	logMgr.ImportantLog.Printf("GeckoRelayService v%s starting in background", server.ServerVersion)

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	doneCh := make(chan struct{})
	go func() {
		defer close(doneCh)
		serveWithSelfWatchdog(ctx, cfg, logMgr)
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

// terminateOtherRelayProcesses finds and terminates every running old gecko-relay*.exe
// process (foreground windows, hung services, or renamed browser downloads like
// "gecko-relay-windows-x64 (1).exe") except our own PID, waiting for OS handles & port 8787 to close.
func terminateOtherRelayProcesses(currentExe string) int {
	selfPID := uint32(os.Getpid())
	currentBase := strings.ToLower(filepath.Base(currentExe))

	snap, err := windows.CreateToolhelp32Snapshot(windows.TH32CS_SNAPPROCESS, 0)
	if err != nil {
		return 0
	}
	defer windows.CloseHandle(snap)

	var entry windows.ProcessEntry32
	entry.Size = uint32(unsafe.Sizeof(entry))
	if err := windows.Process32First(snap, &entry); err != nil {
		return 0
	}

	killed := 0
	for {
		pid := entry.ProcessID
		exeName := strings.ToLower(windows.UTF16ToString(entry.ExeFile[:]))
		if pid != 0 && pid != selfPID {
			if strings.HasPrefix(exeName, "gecko-relay") || (currentBase != "" && exeName == currentBase) {
				h, oErr := windows.OpenProcess(windows.PROCESS_TERMINATE|windows.SYNCHRONIZE, false, pid)
				if oErr == nil {
					_ = windows.TerminateProcess(h, 0)
					_, _ = windows.WaitForSingleObject(h, 4000)
					_ = windows.CloseHandle(h)
					killed++
				}
			}
		}
		if err := windows.Process32Next(snap, &entry); err != nil {
			break
		}
	}
	return killed
}

// installBinaryWithRetry atomically replaces C:\ProgramData\GeckoRelay\gecko-relay.exe,
// renaming any lingering locked old binary to .old so upgrades never fail with "Access is denied".
func installBinaryWithRetry(srcExe, dstExe string) error {
	oldBackup := dstExe + ".old"
	_ = os.Remove(oldBackup)

	if strings.EqualFold(srcExe, dstExe) {
		return nil
	}

	var lastErr error
	for attempt := 0; attempt < 12; attempt++ {
		if err := copyFile(srcExe, dstExe); err == nil {
			_ = os.Remove(oldBackup)
			return nil
		} else {
			lastErr = err
		}
		// Rename locked existing binary out of the way if Windows still holds an image section
		_ = os.Remove(oldBackup)
		if rErr := os.Rename(dstExe, oldBackup); rErr == nil {
			if err := copyFile(srcExe, dstExe); err == nil {
				_ = os.Remove(oldBackup)
				return nil
			} else {
				lastErr = err
			}
		}
		// Re-sweep any auto-respawned old process before retrying
		terminateOtherRelayProcesses(srcExe)
		time.Sleep(300 * time.Millisecond)
	}
	return fmt.Errorf("install binary to %s: %w", dstExe, lastErr)
}

// ensurePermanentService stops & cleans up any older service/console instances, installs the
// new gecko-relay.exe binary, updates or recreates GeckoRelayService with valid Win32 parameters,
// and starts the new version immediately in the background.
func ensurePermanentService(localCfgPath, migratedSourceCfg string) error {
	if !isProcessElevated() {
		fmt.Println("Requesting Windows Administrator permission to install/upgrade GeckoRelayService...")
		if err := relaunchElevated(localCfgPath); err != nil {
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
	// Downloads\config.json so their Relay PSK stays unchanged across updates.
	if _, err := os.Stat(targetCfg); os.IsNotExist(err) {
		for _, candidate := range []string{migratedSourceCfg, localCfgPath} {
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

	// Step 1: Disable crash-recovery & gracefully stop any previous GeckoRelayService
	upgradedExisting := false
	if existing, oErr := m.OpenService(ServiceName); oErr == nil {
		upgradedExisting = true
		_ = existing.SetRecoveryActions(nil, 0)
		_ = existing.SetRecoveryActionsOnNonCrashFailures(false)

		st, qErr := existing.Query()
		if qErr == nil && st.State != svc.Stopped {
			fmt.Println("Stopping older GeckoRelayService version...")
			_, _ = existing.Control(svc.Stop)
			deadline := time.Now().Add(6 * time.Second)
			for time.Now().Before(deadline) {
				st, qErr = existing.Query()
				if qErr != nil || st.State == svc.Stopped {
					break
				}
				time.Sleep(200 * time.Millisecond)
			}
		}
		existing.Close()
	}

	// Step 2: Terminate any lingering old service or foreground gecko-relay*.exe processes holding port 8787
	currentExe, err := os.Executable()
	if err != nil {
		return err
	}
	currentExe, _ = filepath.Abs(currentExe)
	if killed := terminateOtherRelayProcesses(currentExe); killed > 0 {
		fmt.Printf("Closed %d older running gecko-relay process(es).\n", killed)
		time.Sleep(250 * time.Millisecond)
	}

	// Step 3: Replace C:\ProgramData\GeckoRelay\gecko-relay.exe with this new executable
	if err := installBinaryWithRetry(currentExe, targetExe); err != nil {
		return err
	}

	// Step 4: Configure or cleanly recreate GeckoRelayService (always passing valid ServiceType + BinaryPathName!)
	quotedBinaryPath := fmt.Sprintf(`"%s" -config "%s"`, targetExe, targetCfg)
	desiredCfg := mgr.Config{
		ServiceType:      windows.SERVICE_WIN32_OWN_PROCESS,
		StartType:        mgr.StartAutomatic,
		ErrorControl:     mgr.ErrorNormal,
		BinaryPathName:   quotedBinaryPath,
		DisplayName:      ServiceDisplayName,
		Description:      ServiceDescription,
		DelayedAutoStart: false,
	}

	var s *mgr.Service
	s, err = m.OpenService(ServiceName)
	if err == nil {
		// Read existing SCM config first so all Windows fields remain valid, then overlay our target settings
		updCfg, cErr := s.Config()
		if cErr != nil {
			updCfg = desiredCfg
		} else {
			if updCfg.ServiceType == 0 {
				updCfg.ServiceType = windows.SERVICE_WIN32_OWN_PROCESS
			}
			updCfg.StartType = mgr.StartAutomatic
			updCfg.ErrorControl = mgr.ErrorNormal
			updCfg.BinaryPathName = quotedBinaryPath
			updCfg.DisplayName = ServiceDisplayName
			updCfg.Description = ServiceDescription
			updCfg.DelayedAutoStart = false
		}

		if uErr := s.UpdateConfig(updCfg); uErr != nil {
			// Fallback: completely uninstall the broken old service record and register a fresh one
			fmt.Printf("Recreating service cleanly after config update warning (%v)...\n", uErr)
			_ = s.Delete()
			s.Close()
			s = nil

			for i := 0; i < 15; i++ {
				probe, pErr := m.OpenService(ServiceName)
				if pErr != nil {
					break
				}
				probe.Close()
				time.Sleep(250 * time.Millisecond)
			}

			s, err = m.CreateService(ServiceName, targetExe, desiredCfg, "-config", targetCfg)
			if err != nil {
				return fmt.Errorf("recreate service: %w", err)
			}
		}
	} else {
		// If a prior manual delete left SCM in MARKED_FOR_DELETE, wait briefly and create cleanly
		for attempt := 0; attempt < 12; attempt++ {
			s, err = m.CreateService(ServiceName, targetExe, desiredCfg, "-config", targetCfg)
			if err == nil || !errors.Is(err, windows.ERROR_SERVICE_MARKED_FOR_DELETE) {
				break
			}
			time.Sleep(350 * time.Millisecond)
		}
		if err != nil {
			return fmt.Errorf("create service: %w", err)
		}
	}
	defer s.Close()

	// Step 5: Re-arm 24/7 Always-Restart recovery on crashes & non-zero exits (2s, 5s, 10s)
	_ = s.SetRecoveryActions([]mgr.RecoveryAction{
		{Type: mgr.ServiceRestart, Delay: 2 * time.Second},
		{Type: mgr.ServiceRestart, Delay: 5 * time.Second},
		{Type: mgr.ServiceRestart, Delay: 10 * time.Second},
	}, 60)
	_ = s.SetRecoveryActionsOnNonCrashFailures(true)
	_ = eventlog.InstallAsEventCreate(ServiceName, eventlog.Error|eventlog.Warning|eventlog.Info)

	// Step 6: Start the updated service immediately
	st, err := s.Query()
	if err == nil && st.State != svc.Running && st.State != svc.StartPending {
		if err := s.Start(); err != nil {
			return fmt.Errorf("start service: %w", err)
		}
	}

	// Step 7: Probe local /healthz to confirm live background operation
	healthURL := "http://" + localLoopbackProbeAddr(cfg.ListenAddr) + "/healthz"
	healthy := false
	client := &http.Client{Timeout: 1 * time.Second}
	for i := 0; i < 18; i++ {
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
	switch {
	case healthy && upgradedExisting:
		fmt.Printf("  [UPDATED & RUNNING] Old version replaced -> GeckoRelayService v%s is RUNNING!\n", server.ServerVersion)
	case healthy:
		fmt.Printf("  [SUCCESS] GeckoRelayService v%s is RUNNING in the background!\n", server.ServerVersion)
	default:
		fmt.Printf("  [STARTED] GeckoRelayService v%s is registered and starting in the background.\n", server.ServerVersion)
	}
	fmt.Println("  - Auto-Start on Boot : ENABLED (runs before Windows login, no window needed)")
	fmt.Println("  - Always-Restart     : ENABLED (auto-recovers within 2s if ever stopped/crashed)")
	fmt.Printf("  - Service Binary     : %s\n", targetExe)
	fmt.Printf("  - Rotating Logs      : %s (%dd normal / %dd crash & important)\n", filepath.Join(targetDir, cfg.LogDir), cfg.LogRetentionDays, cfg.ImportantRetentionDays)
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

func uninstallService() error {
	if !isProcessElevated() {
		return fmt.Errorf("please run uninstall from an Administrator prompt")
	}
	m, err := mgr.Connect()
	if err != nil {
		return err
	}
	defer m.Disconnect()

	if s, oErr := m.OpenService(ServiceName); oErr == nil {
		_ = s.SetRecoveryActions(nil, 0)
		_, _ = s.Control(svc.Stop)
		_ = s.Delete()
		s.Close()
	}
	terminateOtherRelayProcesses("")
	_ = eventlog.Remove(ServiceName)
	return nil
}

func startService() error {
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

func stopService() error {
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
	_ = s.SetRecoveryActions(nil, 0)
	_, err = s.Control(svc.Stop)
	return err
}

func queryServiceStatus() (string, error) {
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
