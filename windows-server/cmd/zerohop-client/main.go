package main

import (
	"flag"
	"fmt"
	"io"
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
	noOpen := flag.Bool("no-open", false, "Run headless without launching the browser window")
	uiAddr := flag.String("ui", "127.0.0.1:8790", "Local Gecko Browser home/settings listen address")
	flag.Parse()

	logger := log.New(io.Discard, "[GeckoBrowser] ", log.LstdFlags)
	if *noOpen {
		logger.SetOutput(os.Stdout)
	}

	store := client.NewProfileStore("")
	zh := client.NewZeroHopClient(logger)
	defer zh.Close()

	socksPort, err := zh.StartSocks5()
	if err != nil {
		log.Fatalf("failed to start local SOCKS5 relay: %v", err)
	}

	st := store.Load()
	if active := st.ActiveProfile(); active != nil {
		zh.SetProfile(active)
	}

	ln, err := net.Listen("tcp", *uiAddr)
	if err != nil {
		ln, err = net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			log.Fatalf("failed to start home/settings listener: %v", err)
		}
	}
	dashURL := fmt.Sprintf("http://%s/", ln.Addr().String())

	srv := &http.Server{Handler: client.NewDashboardHandler(zh, store, server.ServerVersion)}
	go func() {
		_ = srv.Serve(ln)
	}()
	defer srv.Close()

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, os.Interrupt, syscall.SIGTERM)

	if *noOpen {
		fmt.Printf("Gecko Browser v%s headless mode | Home: %s | SOCKS5: 127.0.0.1:%d\n",
			server.ServerVersion, dashURL, socksPort)
		<-sigCh
		return
	}

	// Single-app flow: launch ONE isolated hardened Chromium window directly to Gecko Browser's
	// built-in Home/Settings/OTT page, and cleanly exit when the user closes that window.
	cmd, _, err := client.LaunchHardenedBrowserCmd(socksPort, dashURL)
	if err != nil {
		client.OpenDefaultURL(dashURL)
		<-sigCh
		return
	}

	doneCh := make(chan error, 1)
	go func() {
		doneCh <- cmd.Wait()
	}()

	select {
	case <-doneCh:
	case <-sigCh:
	}
}
