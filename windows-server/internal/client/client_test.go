package client

import (
	"encoding/binary"
	"io"
	"log"
	"net"
	"net/http/httptest"
	"strconv"
	"testing"
	"time"

	"gecko-relay/internal/config"
	"gecko-relay/internal/server"
)

func TestDesktopClientEndToEndSocks5OverMux(t *testing.T) {
	// 1. Start local TCP echo server representing remote site
	echoLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer echoLn.Close()
	go func() {
		for {
			c, aErr := echoLn.Accept()
			if aErr != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				_, _ = io.Copy(conn, conn)
			}(c)
		}
	}()

	// 2. Start RelayHandler server
	pskHex := "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
	cfg := &config.Config{
		ListenAddr:       "127.0.0.1:0",
		RelayPSK:         pskHex,
		DialTimeoutSec:   5,
		AllowPrivateDest: true,
	}
	handler, err := server.NewRelayHandler(cfg, log.New(io.Discard, "", 0))
	if err != nil {
		t.Fatal(err)
	}
	srv := httptest.NewServer(handler.Routes())
	defer srv.Close()

	// 3. Start ZeroHopClient connected to RelayHandler over /ws/mux
	zh := NewZeroHopClient(log.New(io.Discard, "", 0))
	zh.allowPrivateForTest = true
	defer zh.Close()

	socksPort, err := zh.StartSocks5()
	if err != nil {
		t.Fatal(err)
	}
	zh.SetProfile(&TunnelProfile{
		ID:        "test",
		Name:      "Test Relay",
		ServerURL: srv.URL,
		RelayPSK:  pskHex,
	})

	// Wait for /ws/status connected
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		if zh.Snapshot().State == "connected" {
			break
		}
		time.Sleep(25 * time.Millisecond)
	}
	if zh.Snapshot().State != "connected" {
		t.Fatalf("expected connected state, got %+v", zh.Snapshot())
	}

	// 4. Connect through local SOCKS5 using ATYP=0x03 (DOMAINNAME -> localhost)
	conn, err := net.DialTimeout("tcp", "127.0.0.1:"+strconv.Itoa(socksPort), 5*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()

	// SOCKS5 greeting: ver=5, nmethods=1, NO_AUTH=0
	_, _ = conn.Write([]byte{0x05, 0x01, 0x00})
	var greetRep [2]byte
	if _, err := io.ReadFull(conn, greetRep[:]); err != nil || greetRep[1] != 0x00 {
		t.Fatalf("SOCKS5 greeting failed: %v %v", err, greetRep)
	}

	// SOCKS5 CONNECT to 127.0.0.1:<echoPort> via ATYP=0x03
	host := "127.0.0.1"
	echoPort := uint16(echoLn.Addr().(*net.TCPAddr).Port)
	req := make([]byte, 4+1+len(host)+2)
	req[0], req[1], req[2], req[3] = 0x05, 0x01, 0x00, 0x03
	req[4] = byte(len(host))
	copy(req[5:], host)
	binary.BigEndian.PutUint16(req[5+len(host):], echoPort)
	_, _ = conn.Write(req)

	var connRep [10]byte
	if _, err := io.ReadFull(conn, connRep[:]); err != nil || connRep[1] != 0x00 {
		t.Fatalf("SOCKS5 connect failed: %v %v", err, connRep)
	}

	payload := []byte("ZeroHop Desktop /ws/mux E2E test payload!")
	if _, err := conn.Write(payload); err != nil {
		t.Fatal(err)
	}
	got := make([]byte, len(payload))
	if _, err := io.ReadFull(conn, got); err != nil {
		t.Fatal(err)
	}
	if string(got) != string(payload) {
		t.Fatalf("echo mismatch: got %q want %q", string(got), string(payload))
	}
	snap := zh.Snapshot()
	if snap.DomainConnects < 1 || snap.RawIPConnects != 0 {
		t.Fatalf("unexpected DNS canary stats: %+v", snap)
	}
}
