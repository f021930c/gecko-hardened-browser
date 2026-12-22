package server

import (
	"context"
	"crypto/rand"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"runtime/debug"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"gecko-relay/internal/config"
	"gecko-relay/internal/crypto"
	"gecko-relay/internal/ws"
)

const ServerVersion = "2.11.0"

// RelayHandler serves /healthz, /ws/status, /ws/tunnel, and /ws/mux.
type RelayHandler struct {
	cfg           *config.Config
	psk           []byte
	startedAt     time.Time
	hostname      string
	timezone      string
	activeStreams atomic.Int64
	exitIP        *ExitIPTracker
	logger        *log.Logger
	importantLog  *log.Logger

	replayMu       sync.Mutex
	seenNonces     map[string]int64
	authFailWindow int64
	authFailCount  int
}

func NewRelayHandler(cfg *config.Config, logger *log.Logger, importantLogger ...*log.Logger) (*RelayHandler, error) {
	psk, err := cfg.PSKBytes()
	if err != nil {
		return nil, err
	}
	host, _ := os.Hostname()
	if host == "" {
		host = "gecko-relay"
	}
	if logger == nil {
		logger = log.Default()
	}
	impLog := logger
	if len(importantLogger) > 0 && importantLogger[0] != nil {
		impLog = importantLogger[0]
	}
	tz := detectServerTimezone(cfg.Timezone)
	h := &RelayHandler{
		cfg:          cfg,
		psk:          psk,
		startedAt:    time.Now(),
		hostname:     host,
		timezone:     tz,
		exitIP:       NewExitIPTracker(),
		logger:       logger,
		importantLog: impLog,
		seenNonces:   make(map[string]int64),
	}
	return h, nil
}

func detectServerTimezone(configured string) string {
	if strings.TrimSpace(configured) != "" {
		return strings.TrimSpace(configured)
	}
	if envTZ := strings.TrimSpace(os.Getenv("TZ")); envTZ != "" {
		return envTZ
	}
	// Try /etc/timezone or /etc/localtime symlink on Linux/Docker
	if b, err := os.ReadFile("/etc/timezone"); err == nil {
		if s := strings.TrimSpace(string(b)); s != "" {
			return s
		}
	}
	if link, err := os.Readlink("/etc/localtime"); err == nil {
		if idx := strings.Index(link, "zoneinfo/"); idx != -1 {
			return link[idx+len("zoneinfo/"):]
		}
	}
	// Infer common IANA zone from local UTC offset (e.g. +05:30 -> Asia/Kolkata)
	_, offsetSec := time.Now().Zone()
	switch offsetSec {
	case 5*3600 + 30*60:
		return "Asia/Kolkata"
	case 0:
		return "UTC"
	default:
		return time.Now().Location().String()
	}
}

func (h *RelayHandler) recoverHandlerPanic(where string) {
	if r := recover(); r != nil {
		h.importantLog.Printf("PANIC RECOVERED in %s: %v\n%s", where, r, string(debug.Stack()))
	}
}

func (h *RelayHandler) Routes() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("/healthz", h.handleHealthz)
	mux.HandleFunc("/ws/status", h.handleStatusWS)
	mux.HandleFunc("/ws/tunnel", h.handleTunnelWS)
	mux.HandleFunc("/ws/mux", h.handleMuxWS)
	return mux
}

func (h *RelayHandler) handleHealthz(w http.ResponseWriter, _ *http.Request) {
	w.Header().Set("Content-Type", "application/json")
	_, _ = w.Write([]byte(`{"ok":true}`))
}

func (h *RelayHandler) authenticateRequest(w http.ResponseWriter, r *http.Request) bool {
	now := time.Now().Unix()
	ts := r.Header.Get("X-Relay-Timestamp")
	nonce := r.Header.Get("X-Relay-Nonce")
	auth := r.Header.Get("X-Relay-Auth")

	if err := crypto.VerifyUpgradeHeaders(h.psk, r.Method, r.URL.Path, ts, nonce, auth, now); err != nil {
		h.replayMu.Lock()
		if now-h.authFailWindow > 60 {
			h.authFailWindow = now
			h.authFailCount = 0
		}
		h.authFailCount++
		count := h.authFailCount
		h.replayMu.Unlock()

		// Rate-limit normal auth failure logs (max 5/min) and escalate brute-force bursts to 180-day important log
		if count <= 5 {
			h.logger.Printf("[AUTH] rejected %s from %s: %v", r.URL.Path, r.RemoteAddr, err)
		} else if count == 20 {
			h.importantLog.Printf("[SECURITY] 20+ failed auth attempts in 60s on %s (latest from %s)", r.URL.Path, r.RemoteAddr)
		}
		http.Error(w, "unauthorized", http.StatusUnauthorized)
		return false
	}

	// Replay cache across the 300s timestamp window
	h.replayMu.Lock()
	for k, exp := range h.seenNonces {
		if exp < now {
			delete(h.seenNonces, k)
		}
	}
	if _, exists := h.seenNonces[nonce]; exists {
		h.replayMu.Unlock()
		h.logger.Printf("[AUTH] replay nonce rejected on %s from %s", r.URL.Path, r.RemoteAddr)
		http.Error(w, "replayed nonce", http.StatusUnauthorized)
		return false
	}
	h.seenNonces[nonce] = now + crypto.MaxSkewSeconds + 10
	h.replayMu.Unlock()
	return true
}

// handshakeAEAD performs the 32-byte client/server salt exchange and initializes directional AES-256-GCM ciphers.
func (h *RelayHandler) handshakeAEAD(conn *ws.Conn) (recvCipher, sendCipher *crypto.FrameCipher, err error) {
	_ = conn.SetReadDeadline(time.Now().Add(15 * time.Second))
	clientSalt, err := conn.ReadBinary()
	if err != nil {
		return nil, nil, fmt.Errorf("read client salt: %w", err)
	}
	if len(clientSalt) != crypto.SaltSize {
		_ = conn.WriteClose(1008, "invalid salt size")
		return nil, nil, fmt.Errorf("invalid client salt length %d", len(clientSalt))
	}

	serverSalt := make([]byte, crypto.SaltSize)
	if _, err := rand.Read(serverSalt); err != nil {
		return nil, nil, err
	}
	if err := conn.WriteBinary(serverSalt); err != nil {
		return nil, nil, fmt.Errorf("write server salt: %w", err)
	}

	c2sKey, s2cKey, err := crypto.DeriveSessionKeys(h.psk, clientSalt, serverSalt)
	if err != nil {
		return nil, nil, err
	}
	recvCipher, err = crypto.NewFrameCipher(c2sKey)
	if err != nil {
		return nil, nil, err
	}
	sendCipher, err = crypto.NewFrameCipher(s2cKey)
	if err != nil {
		return nil, nil, err
	}
	_ = conn.SetReadDeadline(time.Time{})
	return recvCipher, sendCipher, nil
}

type statusPing struct {
	Type         string `json:"type"`
	ClientTimeMs int64  `json:"client_time_ms"`
}

type statusPong struct {
	Type          string `json:"type"`
	ClientTimeMs  int64  `json:"client_time_ms"`
	ServerVersion string `json:"server_version"`
	ExitIP        string `json:"exit_ip"`
	Hostname      string `json:"hostname"`
	Timezone      string `json:"timezone"`
	TzOffsetMin   int    `json:"tz_offset_min"`
	ActiveStreams int64  `json:"active_streams"`
	UptimeSec     int64  `json:"uptime_sec"`
}

func (h *RelayHandler) handleStatusWS(w http.ResponseWriter, r *http.Request) {
	defer h.recoverHandlerPanic("handleStatusWS")
	if !h.authenticateRequest(w, r) {
		return
	}
	conn, err := ws.Upgrade(w, r)
	if err != nil {
		return
	}
	defer conn.Close()

	recvCipher, sendCipher, err := h.handshakeAEAD(conn)
	if err != nil {
		if !errors.Is(err, io.EOF) {
			h.logger.Printf("[STATUS] handshake error: %v", err)
		}
		return
	}
	h.logger.Printf("[STATUS] client connected (%s)", r.RemoteAddr)

	for {
		_ = conn.SetReadDeadline(time.Now().Add(90 * time.Second))
		encFrame, err := conn.ReadBinary()
		if err != nil {
			return
		}
		plain, err := recvCipher.Open(encFrame)
		if err != nil {
			_ = conn.WriteClose(1008, "aead error")
			return
		}
		var ping statusPing
		if err := json.Unmarshal(plain, &ping); err != nil {
			continue
		}
		_, offsetSec := time.Now().Zone()
		pong := statusPong{
			Type:          "pong",
			ClientTimeMs:  ping.ClientTimeMs,
			ServerVersion: ServerVersion,
			ExitIP:        h.exitIP.Current(),
			Hostname:      h.hostname,
			Timezone:      h.timezone,
			TzOffsetMin:   -(offsetSec / 60), // JS Date.getTimezoneOffset() sign convention (UTC+05:30 -> -330)
			ActiveStreams: h.activeStreams.Load(),
			UptimeSec:     int64(time.Since(h.startedAt).Seconds()),
		}
		respBytes, _ := json.Marshal(pong)
		sealed, err := sendCipher.Seal(respBytes)
		if err != nil {
			return
		}
		if err := conn.WriteBinary(sealed); err != nil {
			return
		}
	}
}

func (h *RelayHandler) handleTunnelWS(w http.ResponseWriter, r *http.Request) {
	defer h.recoverHandlerPanic("handleTunnelWS")
	if !h.authenticateRequest(w, r) {
		return
	}
	conn, err := ws.Upgrade(w, r)
	if err != nil {
		return
	}
	defer conn.Close()

	recvCipher, sendCipher, err := h.handshakeAEAD(conn)
	if err != nil {
		h.logger.Printf("[TUNNEL] handshake error: %v", err)
		return
	}

	// Read encrypted Client Connect Request (seq = 0)
	_ = conn.SetReadDeadline(time.Now().Add(20 * time.Second))
	firstFrame, err := conn.ReadBinary()
	if err != nil {
		return
	}
	reqPlain, err := recvCipher.Open(firstFrame)
	if err != nil {
		_ = conn.WriteClose(1008, "aead error")
		return
	}

	host, port, err := parseConnectRequest(reqPlain)
	if err != nil {
		_ = sendConnectReply(conn, sendCipher, 0x01, err.Error())
		return
	}

	timeout := time.Duration(h.cfg.DialTimeoutSec) * time.Second
	targetConn, status, dialErr := ResolveAndDial(r.Context(), host, port, timeout, h.cfg.AllowPrivateDest)
	if dialErr != nil {
		h.logger.Printf("[TUNNEL] dial blocked/failed %s:%d (code=0x%02x): %v", host, port, status, dialErr)
		_ = sendConnectReply(conn, sendCipher, status, dialErr.Error())
		return
	}
	defer targetConn.Close()

	if err := sendConnectReply(conn, sendCipher, 0x00, ""); err != nil {
		return
	}
	_ = conn.SetReadDeadline(time.Time{})

	h.activeStreams.Add(1)
	defer h.activeStreams.Add(-1)

	ctx, cancel := context.WithCancel(r.Context())
	defer cancel()

	var wg sync.WaitGroup
	wg.Add(2)

	// Client WS -> Remote TCP
	go func() {
		defer wg.Done()
		defer cancel()
		for {
			enc, rErr := conn.ReadBinary()
			if rErr != nil {
				return
			}
			plain, oErr := recvCipher.Open(enc)
			if oErr != nil {
				_ = conn.WriteClose(1008, "aead error")
				return
			}
			if len(plain) == 0 {
				continue
			}
			switch plain[0] {
			case 0x00: // Data chunk
				if len(plain) > 1 {
					if _, wErr := targetConn.Write(plain[1:]); wErr != nil {
						return
					}
				}
			case 0x01: // Clean EOF
				if tcpConn, ok := targetConn.(*net.TCPConn); ok {
					_ = tcpConn.CloseWrite()
				}
				return
			default:
				return
			}
		}
	}()

	// Remote TCP -> Client WS
	if tcpConn, ok := targetConn.(*net.TCPConn); ok {
		_ = tcpConn.SetNoDelay(true)
	}
	go func() {
		defer wg.Done()
		defer cancel()
		buf := make([]byte, 1+64*1024)
		for {
			buf[0] = 0x00
			n, rErr := targetConn.Read(buf[1:])
			if n > 0 {
				sealed, sErr := sendCipher.Seal(buf[:1+n])
				if sErr != nil {
					return
				}
				if wErr := conn.WriteBinary(sealed); wErr != nil {
					return
				}
			}
			if rErr != nil {
				if errors.Is(rErr, io.EOF) {
					eofFrame, sErr := sendCipher.Seal([]byte{0x01})
					if sErr == nil {
						_ = conn.WriteBinary(eofFrame)
					}
				}
				_ = conn.Close()
				return
			}
		}
	}()

	<-ctx.Done()
	_ = targetConn.Close()
	_ = conn.Close()
	wg.Wait()
}

func parseConnectRequest(b []byte) (string, uint16, error) {
	if len(b) < 4 {
		return "", 0, errors.New("connect request too short")
	}
	if b[0] != 0x01 {
		return "", 0, fmt.Errorf("unsupported command 0x%02x", b[0])
	}
	hostLen := int(b[1])
	if hostLen == 0 || len(b) != 2+hostLen+2 {
		return "", 0, errors.New("invalid connect request length")
	}
	host := string(b[2 : 2+hostLen])
	port := binary.BigEndian.Uint16(b[2+hostLen : 4+hostLen])
	if port == 0 {
		return "", 0, errors.New("invalid port 0")
	}
	return host, port, nil
}

func sendConnectReply(conn *ws.Conn, cipher *crypto.FrameCipher, status uint8, msg string) error {
	if len(msg) > 1024 {
		msg = msg[:1024]
	}
	buf := make([]byte, 3+len(msg))
	buf[0] = status
	binary.BigEndian.PutUint16(buf[1:3], uint16(len(msg)))
	copy(buf[3:], msg)
	sealed, err := cipher.Seal(buf)
	if err != nil {
		return err
	}
	return conn.WriteBinary(sealed)
}
