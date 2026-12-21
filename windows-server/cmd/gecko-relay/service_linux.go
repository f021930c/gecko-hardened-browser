//go:build linux

package main

import (
	"fmt"
	"io"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"time"

	"gecko-relay/internal/config"
)

const (
	linuxBinPath     = "/usr/local/bin/gecko-relay"
	linuxEtcDir      = "/etc/gecko-relay"
	linuxCfgPath     = "/etc/gecko-relay/config.json"
	linuxLogDir      = "/var/log/gecko-relay"
	systemdUnitPath  = "/etc/systemd/system/gecko-relay.service"
	systemdServiceID = "gecko-relay.service"
)

func resolveActiveConfigPath(fallback string) string {
	if _, err := os.Stat(linuxCfgPath); err == nil {
		return linuxCfgPath
	}
	return fallback
}

func maybeRunAsWindowsService() (bool, error) { return false, nil }

func ensurePermanentService(localCfgPath, migratedSourceCfg string) error {
	if os.Geteuid() != 0 {
		return fmt.Errorf("root privileges required to install systemd service — re-run with: sudo %s install", os.Args[0])
	}

	if err := os.MkdirAll(linuxEtcDir, 0o700); err != nil {
		return err
	}
	if err := os.MkdirAll(linuxLogDir, 0o700); err != nil {
		return err
	}

	// Preserve existing /etc/gecko-relay/config.json or migrate local config.json
	if _, err := os.Stat(linuxCfgPath); os.IsNotExist(err) {
		for _, candidate := range []string{migratedSourceCfg, localCfgPath} {
			if candidate == "" {
				continue
			}
			if data, rErr := os.ReadFile(candidate); rErr == nil {
				_ = os.WriteFile(linuxCfgPath, data, 0o600)
				fmt.Printf("Migrated existing config & Relay PSK from: %s\n", candidate)
				break
			}
		}
	}

	cfg, created, err := config.LoadOrInit(linuxCfgPath)
	if err != nil {
		return err
	}
	if cfg.LogDir == "logs" {
		cfg.LogDir = linuxLogDir
	}

	// Stop running service briefly before replacing binary
	_ = exec.Command("systemctl", "stop", systemdServiceID).Run()

	currentExe, err := os.Executable()
	if err != nil {
		return err
	}
	currentExe, _ = filepath.Abs(currentExe)
	if currentExe != linuxBinPath {
		if err := copyExecutable(currentExe, linuxBinPath); err != nil {
			return fmt.Errorf("install binary to %s: %w", linuxBinPath, err)
		}
	}

	// Systemd unit with automatic boot startup + infinite Always-Restart recovery (StartLimitIntervalSec=0)
	unitContent := fmt.Sprintf(`[Unit]
Description=GeckoHardened Encrypted Relay Service
After=network-online.target
Wants=network-online.target
StartLimitIntervalSec=0

[Service]
Type=simple
ExecStart=%s -config %s run
WorkingDirectory=%s
Restart=always
RestartSec=2
LimitNOFILE=65535
NoNewPrivileges=true
PrivateTmp=true

[Install]
WantedBy=multi-user.target
`, linuxBinPath, linuxCfgPath, linuxEtcDir)

	if err := os.WriteFile(systemdUnitPath, []byte(unitContent), 0o644); err != nil {
		return fmt.Errorf("write %s: %w", systemdUnitPath, err)
	}

	if out, err := exec.Command("systemctl", "daemon-reload").CombinedOutput(); err != nil {
		return fmt.Errorf("systemctl daemon-reload: %v (%s)", err, strings.TrimSpace(string(out)))
	}
	if out, err := exec.Command("systemctl", "enable", "--now", systemdServiceID).CombinedOutput(); err != nil {
		return fmt.Errorf("systemctl enable --now: %v (%s)", err, strings.TrimSpace(string(out)))
	}

	// Verify /healthz
	healthHost := cfg.ListenAddr
	if strings.HasPrefix(healthHost, "0.0.0.0:") {
		healthHost = "127.0.0.1:" + strings.TrimPrefix(healthHost, "0.0.0.0:")
	}
	healthy := false
	client := &http.Client{Timeout: 1 * time.Second}
	for i := 0; i < 15; i++ {
		if resp, hErr := client.Get("http://" + healthHost + "/healthz"); hErr == nil {
			_ = resp.Body.Close()
			if resp.StatusCode == http.StatusOK {
				healthy = true
				break
			}
		}
		time.Sleep(300 * time.Millisecond)
	}

	printBanner(cfg, linuxCfgPath, created)
	fmt.Println()
	if healthy {
		fmt.Println("  [SUCCESS] gecko-relay.service is ACTIVE and RUNNING in the background!")
	} else {
		fmt.Println("  [STARTED] gecko-relay.service is enabled and starting.")
	}
	fmt.Println("  - Auto-Start on Boot : ENABLED (systemd multi-user.target)")
	fmt.Println("  - Always-Restart     : ENABLED (Restart=always, RestartSec=2s, StartLimitIntervalSec=0)")
	fmt.Printf("  - Rotating Logs      : %s (30d normal / 180d crash & important)\n", linuxLogDir)
	return nil
}

func copyExecutable(src, dst string) error {
	in, err := os.Open(src)
	if err != nil {
		return err
	}
	defer in.Close()
	tmp := dst + ".new"
	out, err := os.OpenFile(tmp, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0o755)
	if err != nil {
		return err
	}
	if _, err := io.Copy(out, in); err != nil {
		_ = out.Close()
		return err
	}
	if err := out.Close(); err != nil {
		return err
	}
	return os.Rename(tmp, dst)
}

func uninstallService() error {
	if os.Geteuid() != 0 {
		return fmt.Errorf("run with sudo to uninstall systemd service")
	}
	_ = exec.Command("systemctl", "disable", "--now", systemdServiceID).Run()
	_ = os.Remove(systemdUnitPath)
	_ = exec.Command("systemctl", "daemon-reload").Run()
	return nil
}

func startService() error {
	return exec.Command("systemctl", "start", systemdServiceID).Run()
}

func stopService() error {
	return exec.Command("systemctl", "stop", systemdServiceID).Run()
}

func queryServiceStatus() (string, error) {
	out, err := exec.Command("systemctl", "is-active", systemdServiceID).CombinedOutput()
	st := strings.TrimSpace(string(out))
	if st == "" && err != nil {
		return "", err
	}
	return st, nil
}
