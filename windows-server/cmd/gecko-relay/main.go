package main

import (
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
	"syscall"
	"time"

	"gecko-relay/internal/config"
	"gecko-relay/internal/server"
)

const ServiceName = "GeckoRelayService"
const ServiceDisplayName = "GeckoView Encrypted Relay Service"
const ServiceDescription = "Local WebSocket + AES-256-GCM relay backend behind Pangolin or Cloudflare Zero Trust Tunnel."

func main() {
	// If started automatically by Windows Service Control Manager, run service loop immediately.
	if handled, err := maybeRunAsWindowsService(); handled {
		if err != nil {
			log.Fatalf("Windows service failed: %v", err)
		}
		return
	}

	defaultCfgPath, _ := config.DefaultPath()
	cfgPath := flag.String("config", defaultCfgPath, "Path to config.json")
	flag.Parse()

	cmd := "run"
	if flag.NArg() > 0 {
		cmd = flag.Arg(0)
	}

	switch cmd {
	case "run":
		if err := runInteractive(*cfgPath); err != nil {
			log.Fatalf("Error: %v", err)
		}
	case "show-config":
		cfg, created, err := config.LoadOrInit(*cfgPath)
		if err != nil {
			log.Fatalf("Config error: %v", err)
		}
		printBanner(cfg, *cfgPath, created)
	case "install":
		cfg, created, err := config.LoadOrInit(*cfgPath)
		if err != nil {
			log.Fatalf("Config error: %v", err)
		}
		printBanner(cfg, *cfgPath, created)
		if err := installWindowsService(*cfgPath); err != nil {
			log.Fatalf("Install failed (run PowerShell/CMD as Administrator): %v", err)
		}
		fmt.Println("Service installed successfully. Run `gecko-relay.exe start` to start it now.")
	case "uninstall":
		if err := uninstallWindowsService(); err != nil {
			log.Fatalf("Uninstall failed: %v", err)
		}
		fmt.Println("Service uninstalled.")
	case "start":
		if err := startWindowsService(); err != nil {
			log.Fatalf("Start failed: %v", err)
		}
		fmt.Println("Service started.")
	case "stop":
		if err := stopWindowsService(); err != nil {
			log.Fatalf("Stop failed: %v", err)
		}
		fmt.Println("Service stopped.")
	case "status":
		st, err := queryWindowsServiceStatus()
		if err != nil {
			log.Fatalf("Status query failed: %v", err)
		}
		fmt.Printf("%s status: %s\n", ServiceName, st)
	default:
		fmt.Fprintf(os.Stderr, "Usage: gecko-relay.exe [-config path] [run|show-config|install|start|stop|status|uninstall]\n")
		os.Exit(2)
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
