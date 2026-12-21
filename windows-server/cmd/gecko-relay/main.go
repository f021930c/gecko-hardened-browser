package main

import (
	"bufio"
	"context"
	"errors"
	"flag"
	"fmt"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"runtime"
	"strings"
	"syscall"
	"time"

	"gecko-relay/internal/config"
	"gecko-relay/internal/logging"
	"gecko-relay/internal/server"
)

const ServiceName = "GeckoRelayService"
const ServiceDisplayName = "GeckoView Encrypted Relay Service"
const ServiceDescription = "24/7 background WebSocket + AES-256-GCM relay behind Pangolin or Cloudflare Zero Trust Tunnel."

func main() {
	// 1. If started by Windows Service Control Manager at boot/background, run service immediately.
	if handled, err := maybeRunAsWindowsService(); handled {
		if err != nil {
			fmt.Fprintf(os.Stderr, "Windows service failed: %v\n", err)
			os.Exit(1)
		}
		return
	}

	defaultCfgPath, _ := config.DefaultPath()
	cfgPath := flag.String("config", defaultCfgPath, "Path to config.json")
	sourceCfgPath := flag.String("source-config", "", "Existing config.json to migrate during service install")
	healthCheckOnly := flag.Bool("healthcheck", false, "Probe local /healthz and exit 0/1 (for Docker HEALTHCHECK)")
	flag.Parse()

	if *healthCheckOnly {
		resolved := resolveActiveConfigPath(*cfgPath)
		addr := "127.0.0.1:8787"
		if cfg, _, err := config.LoadOrInit(resolved); err == nil {
			addr = localLoopbackProbeAddr(cfg.ListenAddr)
		}
		client := &http.Client{Timeout: 3 * time.Second}
		resp, err := client.Get("http://" + addr + "/healthz")
		if err != nil {
			os.Exit(1)
		}
		_ = resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			os.Exit(1)
		}
		os.Exit(0)
	}

	// On Windows, double-clicking the .exe (no args) auto-installs & starts the 24/7 background service.
	defaultCmd := "run"
	if runtime.GOOS == "windows" {
		defaultCmd = "ensure-service"
	}

	cmd := defaultCmd
	if flag.NArg() > 0 {
		cmd = flag.Arg(0)
	}

	switch cmd {
	case "ensure-service", "install":
		if err := ensurePermanentService(*cfgPath, *sourceCfgPath); err != nil {
			fmt.Fprintf(os.Stderr, "\n[ERROR] Service setup failed: %v\n", err)
			waitForEnterOnWindows()
			os.Exit(1)
		}
	case "run", "console":
		if err := runSupervisedConsole(*cfgPath); err != nil {
			fmt.Fprintf(os.Stderr, "Error: %v\n", err)
			os.Exit(1)
		}
	case "show-config":
		resolved := resolveActiveConfigPath(*cfgPath)
		cfg, created, err := config.LoadOrInit(resolved)
		if err != nil {
			fmt.Fprintf(os.Stderr, "Config error: %v\n", err)
			os.Exit(1)
		}
		printBanner(cfg, resolved, created)
	case "uninstall":
		if err := uninstallService(); err != nil {
			fmt.Fprintf(os.Stderr, "Uninstall failed: %v\n", err)
			os.Exit(1)
		}
		fmt.Println("Service stopped and uninstalled.")
	case "start":
		if err := startService(); err != nil {
			fmt.Fprintf(os.Stderr, "Start failed: %v\n", err)
			os.Exit(1)
		}
		fmt.Println("Service started.")
	case "stop":
		if err := stopService(); err != nil {
			fmt.Fprintf(os.Stderr, "Stop failed: %v\n", err)
			os.Exit(1)
		}
		fmt.Println("Service stopped.")
	case "restart":
		_ = stopService()
		if err := startService(); err != nil {
			fmt.Fprintf(os.Stderr, "Restart failed: %v\n", err)
			os.Exit(1)
		}
		fmt.Println("Service restarted.")
	case "status":
		st, err := queryServiceStatus()
		if err != nil {
			fmt.Fprintf(os.Stderr, "Status query failed: %v\n", err)
			os.Exit(1)
		}
		fmt.Printf("Service status: %s\n", st)
		resolved := resolveActiveConfigPath(*cfgPath)
		if cfg, _, cErr := config.LoadOrInit(resolved); cErr == nil {
			printBanner(cfg, resolved, false)
		}
	default:
		fmt.Fprintf(os.Stderr, "Usage: gecko-relay [-config path] [-healthcheck] [install|status|start|stop|restart|uninstall|show-config|run]\n")
		os.Exit(2)
	}
}

func waitForEnterOnWindows() {
	if runtime.GOOS == "windows" {
		fmt.Print("\nPress Enter to close this window...")
		_, _ = bufio.NewReader(os.Stdin).ReadBytes('\n')
	}
}

func openLogManager(cfgPath string, cfg *config.Config, alsoStdout bool) (*logging.Manager, error) {
	logDir := cfg.LogDir
	if logDir == "" {
		logDir = "logs"
	}
	if !filepath.IsAbs(logDir) {
		logDir = filepath.Join(filepath.Dir(cfgPath), logDir)
	}
	return logging.NewManager(logDir, cfg.LogRetentionDays, cfg.ImportantRetentionDays, alsoStdout)
}

func runSupervisedConsole(cfgPath string) error {
	cfg, created, err := config.LoadOrInit(cfgPath)
	if err != nil {
		return err
	}
	printBanner(cfg, cfgPath, created)

	logMgr, err := openLogManager(cfgPath, cfg, true)
	if err != nil {
		return err
	}
	defer logMgr.Close()

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	serveWithSelfWatchdog(ctx, cfg, logMgr)
	return nil
}

// serveWithSelfWatchdog runs the HTTP/WS listener inside an infinite self-healing supervisor
// with panic recovery + a 30s local /healthz watchdog that restarts the listener automatically
// if it ever stops or hangs.
func serveWithSelfWatchdog(ctx context.Context, cfg *config.Config, logMgr *logging.Manager) {
	for {
		if ctx.Err() != nil {
			return
		}
		runSingleCycle(ctx, cfg, logMgr)
		if ctx.Err() != nil {
			return
		}
		logMgr.ImportantLog.Printf("Relay listener exited unexpectedly; auto-restarting in 2s...")
		select {
		case <-ctx.Done():
			return
		case <-time.After(2 * time.Second):
		}
	}
}

func runSingleCycle(ctx context.Context, cfg *config.Config, logMgr *logging.Manager) {
	defer logMgr.LogPanicIfAny("runSingleCycle")

	handler, err := server.NewRelayHandler(cfg, logMgr.InfoLogger, logMgr.ImportantLog)
	if err != nil {
		logMgr.ImportantLog.Printf("Failed creating relay handler: %v", err)
		return
	}

	cycleCtx, cancelCycle := context.WithCancel(ctx)
	defer cancelCycle()

	httpSrv := &http.Server{
		Addr:              cfg.ListenAddr,
		Handler:           handler.Routes(),
		ReadHeaderTimeout: 15 * time.Second,
	}

	errCh := make(chan error, 1)
	go func() {
		defer logMgr.LogPanicIfAny("ListenAndServe")
		logMgr.InfoLogger.Printf("Listening on http://%s (retention: %dd normal / %dd important)",
			cfg.ListenAddr, cfg.LogRetentionDays, cfg.ImportantRetentionDays)
		if sErr := httpSrv.ListenAndServe(); sErr != nil && !errors.Is(sErr, http.ErrServerClosed) {
			errCh <- sErr
		}
		close(errCh)
	}()

	// Local self-health watchdog: probes /healthz every 30s; restarts cycle after 3 consecutive failures
	go func() {
		defer logMgr.LogPanicIfAny("selfHealthWatchdog")
		probeURL := "http://" + localLoopbackProbeAddr(cfg.ListenAddr) + "/healthz"
		client := &http.Client{Timeout: 4 * time.Second}
		ticker := time.NewTicker(30 * time.Second)
		defer ticker.Stop()
		failures := 0

		for {
			select {
			case <-cycleCtx.Done():
				return
			case <-ticker.C:
				resp, pErr := client.Get(probeURL)
				if resp != nil {
					_ = resp.Body.Close()
				}
				if pErr != nil || resp.StatusCode != http.StatusOK {
					failures++
					if failures >= 3 {
						logMgr.ImportantLog.Printf("Self-watchdog failed 3 probes on %s (%v) — restarting listener", probeURL, pErr)
						cancelCycle()
						return
					}
				} else {
					failures = 0
				}
			}
		}
	}()

	select {
	case <-cycleCtx.Done():
		shutCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_ = httpSrv.Shutdown(shutCtx)
	case sErr := <-errCh:
		if sErr != nil {
			logMgr.ImportantLog.Printf("HTTP listener error: %v", sErr)
		}
	}
}

func localLoopbackProbeAddr(listenAddr string) string {
	switch {
	case strings.HasPrefix(listenAddr, "0.0.0.0:"):
		return "127.0.0.1:" + strings.TrimPrefix(listenAddr, "0.0.0.0:")
	case strings.HasPrefix(listenAddr, "[::]:"):
		return "127.0.0.1:" + strings.TrimPrefix(listenAddr, "[::]:")
	case strings.HasPrefix(listenAddr, ":"):
		return "127.0.0.1" + listenAddr
	default:
		return listenAddr
	}
}

func printBanner(cfg *config.Config, cfgPath string, created bool) {
	fmt.Println("================================================================")
	fmt.Printf("  GeckoHardened Encrypted Relay Server v%s (%s/%s)\n", server.ServerVersion, runtime.GOOS, runtime.GOARCH)
	fmt.Println("================================================================")
	if created {
		fmt.Printf("  [NEW] Generated config file: %s\n", cfgPath)
	} else {
		fmt.Printf("  Config file : %s\n", cfgPath)
	}
	fmt.Printf("  Local bind  : http://%s\n", cfg.ListenAddr)
	fmt.Printf("  Relay PSK   : %s\n", cfg.RelayPSK)
	fmt.Printf("  Log policy  : %d days normal / %d days crash & important\n", cfg.LogRetentionDays, cfg.ImportantRetentionDays)
	fmt.Println("----------------------------------------------------------------")
	fmt.Println("  1. Point Pangolin (Newt) or Cloudflare Tunnel to the Local bind URL above.")
	fmt.Println("  2. Paste your HTTPS tunnel URL, Relay PSK, and edge token header into the Android app.")
	fmt.Println("================================================================")
}
