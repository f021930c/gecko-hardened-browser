package main

import (
	"bufio"
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"runtime"
	"syscall"
	"time"

	"gecko-relay/internal/config"
	"gecko-relay/internal/server"
)

const ServiceName = "GeckoRelayService"
const ServiceDisplayName = "GeckoView Encrypted Relay Service"
const ServiceDescription = "24/7 background WebSocket + AES-256-GCM relay behind Pangolin or Cloudflare Zero Trust Tunnel."

func main() {
	// 1. If started by Windows Service Control Manager at boot/background, run service immediately.
	if handled, err := maybeRunAsWindowsService(); handled {
		if err != nil {
			log.Fatalf("Windows service failed: %v", err)
		}
		return
	}

	defaultCfgPath, _ := config.DefaultPath()
	cfgPath := flag.String("config", defaultCfgPath, "Path to config.json")
	sourceCfgPath := flag.String("source-config", "", "Existing config.json to migrate during service install")
	flag.Parse()

	// On Windows, double-clicking the .exe (no arguments) automatically installs & starts
	// the permanent 24/7 auto-start background Windows Service!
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
		if err := ensurePermanentWindowsService(*cfgPath, *sourceCfgPath); err != nil {
			fmt.Fprintf(os.Stderr, "\n[ERROR] Service setup failed: %v\n", err)
			waitForEnterOnWindows()
			os.Exit(1)
		}
	case "run", "console":
		if err := runInteractive(*cfgPath); err != nil {
			log.Fatalf("Error: %v", err)
		}
	case "show-config":
		resolved := resolveActiveConfigPath(*cfgPath)
		cfg, created, err := config.LoadOrInit(resolved)
		if err != nil {
			log.Fatalf("Config error: %v", err)
		}
		printBanner(cfg, resolved, created)
	case "uninstall":
		if err := uninstallWindowsService(); err != nil {
			log.Fatalf("Uninstall failed (run as Administrator): %v", err)
		}
		fmt.Println("GeckoRelayService stopped and uninstalled.")
	case "start":
		if err := startWindowsService(); err != nil {
			log.Fatalf("Start failed (run as Administrator): %v", err)
		}
		fmt.Println("GeckoRelayService started.")
	case "stop":
		if err := stopWindowsService(); err != nil {
			log.Fatalf("Stop failed (run as Administrator): %v", err)
		}
		fmt.Println("GeckoRelayService stopped.")
	case "status":
		st, err := queryWindowsServiceStatus()
		if err != nil {
			log.Fatalf("Status query failed: %v", err)
		}
		fmt.Printf("%s status: %s\n", ServiceName, st)
		resolved := resolveActiveConfigPath(*cfgPath)
		if cfg, _, cErr := config.LoadOrInit(resolved); cErr == nil {
			printBanner(cfg, resolved, false)
		}
	default:
		fmt.Fprintf(os.Stderr, "Usage: gecko-relay.exe [-config path] [ensure-service|install|status|start|stop|uninstall|show-config|console]\n")
		os.Exit(2)
	}
}

func waitForEnterOnWindows() {
	if runtime.GOOS == "windows" {
		fmt.Print("\nPress Enter to close this window...")
		_, _ = bufio.NewReader(os.Stdin).ReadBytes('\n')
	}
}

func runInteractive(cfgPath string) error {
	cfg, created, err := config.LoadOrInit(cfgPath)
	if err != nil {
		return err
	}
	printBanner(cfg, cfgPath, created)

	logger, closer := buildLogger(cfgPath, cfg.LogFile, true)
	if closer != nil {
		defer closer.Close()
	}

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	return serveUntilDone(ctx, cfg, logger)
}

func serveUntilDone(ctx context.Context, cfg *config.Config, logger *log.Logger) error {
	handler, err := server.NewRelayHandler(cfg, logger)
	if err != nil {
		return err
	}
	httpSrv := &http.Server{
		Addr:              cfg.ListenAddr,
		Handler:           handler.Routes(),
		ReadHeaderTimeout: 15 * time.Second,
	}

	errCh := make(chan error, 1)
	go func() {
		logger.Printf("Listening on http://%s (point Pangolin/Cloudflare Tunnel here)", cfg.ListenAddr)
		if sErr := httpSrv.ListenAndServe(); sErr != nil && !errors.Is(sErr, http.ErrServerClosed) {
			errCh <- sErr
		}
		close(errCh)
	}()

	select {
	case <-ctx.Done():
		logger.Printf("Shutting down relay server...")
		shutCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		return httpSrv.Shutdown(shutCtx)
	case sErr := <-errCh:
		return sErr
	}
}

func buildLogger(cfgPath, logFile string, alsoStdout bool) (*log.Logger, io.Closer) {
	if logFile == "" {
		return log.New(os.Stdout, "", log.LstdFlags), nil
	}
	if !filepath.IsAbs(logFile) {
		logFile = filepath.Join(filepath.Dir(cfgPath), logFile)
	}
	f, err := os.OpenFile(logFile, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o600)
	if err != nil {
		return log.New(os.Stdout, "", log.LstdFlags), nil
	}
	if alsoStdout {
		return log.New(io.MultiWriter(os.Stdout, f), "", log.LstdFlags), f
	}
	return log.New(f, "", log.LstdFlags), f
}

func printBanner(cfg *config.Config, cfgPath string, created bool) {
	fmt.Println("================================================================")
	fmt.Printf("  GeckoView Encrypted Relay Server v%s\n", server.ServerVersion)
	fmt.Println("================================================================")
	if created {
		fmt.Printf("  [NEW] Generated config file: %s\n", cfgPath)
	} else {
		fmt.Printf("  Config file : %s\n", cfgPath)
	}
	fmt.Printf("  Local bind  : http://%s\n", cfg.ListenAddr)
	fmt.Printf("  Relay PSK   : %s\n", cfg.RelayPSK)
	fmt.Println("----------------------------------------------------------------")
	fmt.Println("  1. Point Pangolin (Newt) or Cloudflare Tunnel to the Local bind URL above.")
	fmt.Println("  2. Paste your HTTPS tunnel URL, Relay PSK, and edge token header into the Android app.")
	fmt.Println("================================================================")
}
