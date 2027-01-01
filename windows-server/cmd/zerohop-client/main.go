package main

import (
	"flag"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"syscall"

	"gecko-relay/internal/client"
	"gecko-relay/internal/server"
)

func main() {
	noOpen := flag.Bool("no-open", false, "Do not auto-open the local ZeroHop dashboard")
	uiAddr := flag.String("ui", "127.0.0.1:8790", "Local dashboard listen address")
	flag.Parse()

	logger := log.New(os.Stdout, "[ZeroHop] ", log.LstdFlags)
	store := client.NewProfileStore("")
	zh := client.NewZeroHopClient(logger)
	defer zh.Close()

	socksPort, err := zh.StartSocks5()
	if err != nil {
		logger.Fatalf("failed to start local SOCKS5 relay: %v", err)
	}

	st := store.Load()
	if active := st.ActiveProfile(); active != nil {
		zh.SetProfile(active)
	}

	ln, err := net.Listen("tcp", *uiAddr)
	if err != nil {
		// Fall back to any free loopback port if 8790 is busy
		ln, err = net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			logger.Fatalf("failed to start dashboard listener: %v", err)
		}
	}
	dashURL := fmt.Sprintf("http://%s", ln.Addr().String())

	fmt.Println("================================================================")
	fmt.Printf("  ZeroHop Desktop Client v%s\n", server.ServerVersion)
	fmt.Println("================================================================")
	fmt.Printf("  Dashboard   : %s\n", dashURL)
	fmt.Printf("  Local SOCKS5: socks5://127.0.0.1:%d (Remote DNS + Fail-Closed)\n", socksPort)
	fmt.Println("----------------------------------------------------------------")
	fmt.Println("  Keep this window running while browsing. Press Ctrl+C to quit.")
	fmt.Println("================================================================")

	srv := &http.Server{Handler: client.NewDashboardHandler(zh, store, server.ServerVersion)}
	go func() {
		if err := srv.Serve(ln); err != nil && err != http.ErrServerClosed {
			logger.Printf("dashboard stopped: %v", err)
		}
	}()

	if !*noOpen {
		client.OpenDefaultURL(dashURL)
	}

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, os.Interrupt, syscall.SIGTERM)
	<-sigCh
	logger.Println("Shutting down ZeroHop Desktop...")
	_ = srv.Close()
}
