package client

import (
	"context"
	"crypto/rand"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"gecko-relay/internal/crypto"
	"gecko-relay/internal/server"
)

const (
	muxFrameData      byte = 0x00
	muxFrameOpen      byte = 0x01
	muxFrameOpenReply byte = 0x02
	muxFrameEOF       byte = 0x03
	muxFrameReset     byte = 0x04
	muxFramePing      byte = 0x05
	muxFrameWindow    byte = 0x06

	muxHeaderSize           = 5
	muxWindowUpdateMinBytes = 2 * 1024 * 1024 // 2 MiB credit replenish (8 MiB server window)
)

type StatusSnapshot struct {
	State              string `json:"state"`
	ProfileName        string `json:"profile_name"`
	ServerURL          string `json:"server_url"`
	RTTMs              int64  `json:"rtt_ms"`
	ExitIP             string `json:"exit_ip"`
	ServerHostname     string `json:"server_hostname"`
	ServerVersion      string `json:"server_version"`
	ExitTimezone       string `json:"exit_timezone"`
	Transport          string `json:"transport"`
	SocksPort          int    `json:"socks_port"`
	Error              string `json:"error,omitempty"`
	DomainConnects     int64  `json:"domain_connects"`
	RawIPConnects      int64  `json:"raw_ip_connects"`
	ActiveLocalStreams int64  `json:"active_local_streams"`
	BlockedSSRF        int64  `json:"blocked_ssrf"`
	FailClosedRejects  int64  `json:"fail_closed_rejects"`
	LastStream         string `json:"last_stream"`
}

type Stream interface {
	SendData(p []byte) error
	ReceiveChunk() ([]byte, error)
	SendEOF()
	Close()
}

type muxStreamEntry struct {
	openCh   chan []byte
	incoming chan []byte
	errMu    sync.Mutex
	err      error
	closed   atomic.Bool
}

func (e *muxStreamEntry) closeWithErr(err error) {
	if e.closed.CompareAndSwap(false, true) {
		e.errMu.Lock()
		e.err = err
		e.errMu.Unlock()
		close(e.incoming)
		select {
		case e.openCh <- nil:
		default:
		}
	}
}

type muxConn struct {
	ws         *WSClientConn
	sendCipher *crypto.FrameCipher
	recvCipher *crypto.FrameCipher
	sendMu     sync.Mutex
	alive      atomic.Bool
	nextID     atomic.Uint32

	streamsMu sync.Mutex
	streams   map[uint32]*muxStreamEntry
	onDead    func(*muxConn)
}

func newMuxConn(ws *WSClientConn, sendC, recvC *crypto.FrameCipher, onDead func(*muxConn)) *muxConn {
	m := &muxConn{
		ws:         ws,
		sendCipher: sendC,
		recvCipher: recvC,
		streams:    make(map[uint32]*muxStreamEntry),
		onDead:     onDead,
	}
	m.alive.Store(true)
	ws.SetReadIdleTimeout(90 * time.Second)
	go m.readLoop()
	go m.pingLoop()
	return m
}

func (m *muxConn) pingLoop() {
	ticker := time.NewTicker(12 * time.Second)
	defer ticker.Stop()
	for range ticker.C {
		if !m.alive.Load() {
			return
		}
		if err := m.ws.WritePing(); err != nil {
			m.fail(err)
			return
		}
	}
}

func (m *muxConn) readLoop() {
	for {
		enc, err := m.ws.ReadBinary()
		if err != nil {
			m.fail(err)
			return
		}
		plain, err := m.recvCipher.Open(enc)
		if err != nil {
			m.fail(err)
			return
		}
		if len(plain) < muxHeaderSize {
			continue
		}
		sid := binary.BigEndian.Uint32(plain[0:4])
		ftype := plain[4]
		payload := plain[muxHeaderSize:]

		switch ftype {
		case muxFramePing:
			continue
		case muxFrameOpenReply:
			cp := make([]byte, len(payload))
			copy(cp, payload)
			m.streamsMu.Lock()
			st := m.streams[sid]
			m.streamsMu.Unlock()
			if st != nil {
				select {
				case st.openCh <- cp:
				default:
				}
			}
		case muxFrameData:
			if len(payload) == 0 {
				continue
			}
			cp := make([]byte, len(payload))
			copy(cp, payload)
			m.streamsMu.Lock()
			st := m.streams[sid]
			m.streamsMu.Unlock()
			if st != nil && !st.closed.Load() {
				st.incoming <- cp
			}
		case muxFrameEOF:
			m.streamsMu.Lock()
			st := m.streams[sid]
			delete(m.streams, sid)
			m.streamsMu.Unlock()
			if st != nil {
				st.closeWithErr(io.EOF)
			}
		case muxFrameReset:
			m.streamsMu.Lock()
			st := m.streams[sid]
			delete(m.streams, sid)
			m.streamsMu.Unlock()
			if st != nil {
				st.closeWithErr(errors.New("stream reset by relay"))
			}
		}
	}
}

func (m *muxConn) sendFrame(sid uint32, ftype byte, payload []byte) error {
	if !m.alive.Load() {
		return errors.New("mux closed")
	}
	plain := make([]byte, muxHeaderSize+len(payload))
	binary.BigEndian.PutUint32(plain[0:4], sid)
	plain[4] = ftype
	copy(plain[muxHeaderSize:], payload)

	m.sendMu.Lock()
	defer m.sendMu.Unlock()
	if !m.alive.Load() {
		return errors.New("mux closed")
	}
	sealed, err := m.sendCipher.Seal(plain)
	if err != nil {
		return err
	}
	if err := m.ws.WriteBinary(sealed); err != nil {
		go m.fail(err)
		return err
	}
	return nil
}

func (m *muxConn) openStream(ctx context.Context, host string, port uint16) (Stream, uint8, error) {
	if !m.alive.Load() {
		return nil, 0x01, errors.New("mux closed")
	}
	sid := m.nextID.Add(1) & 0x7FFFFFFF
	if sid == 0 {
		sid = m.nextID.Add(1) & 0x7FFFFFFF
	}
	entry := &muxStreamEntry{
		openCh:   make(chan []byte, 1),
		incoming: make(chan []byte, 256),
	}
	m.streamsMu.Lock()
	m.streams[sid] = entry
	m.streamsMu.Unlock()

	req := buildConnectReq(host, port)
	if err := m.sendFrame(sid, muxFrameOpen, req); err != nil {
		m.removeStream(sid)
		return nil, 0x01, err
	}

	timer := time.NewTimer(20 * time.Second)
	defer timer.Stop()
	select {
	case rep := <-entry.openCh:
		if rep == nil {
			m.removeStream(sid)
			return nil, 0x01, errors.New("mux closed during open")
		}
		status, errMsg, err := parseConnectReply(rep)
		if err != nil {
			m.removeStream(sid)
			return nil, 0x01, err
		}
		if status != 0x00 {
			m.removeStream(sid)
			return nil, status, errors.New(errMsg)
		}
		return &muxStream{mux: m, sid: sid, entry: entry}, 0x00, nil
	case <-timer.C:
		m.removeStream(sid)
		_ = m.sendFrame(sid, muxFrameReset, nil)
		return nil, 0x01, errors.New("mux open timeout")
	case <-ctx.Done():
		m.removeStream(sid)
		_ = m.sendFrame(sid, muxFrameReset, nil)
		return nil, 0x01, ctx.Err()
	}
}

func (m *muxConn) removeStream(sid uint32) {
	m.streamsMu.Lock()
	delete(m.streams, sid)
	m.streamsMu.Unlock()
}

func (m *muxConn) fail(err error) {
	if !m.alive.CompareAndSwap(true, false) {
		return
	}
	m.streamsMu.Lock()
	for id, st := range m.streams {
		delete(m.streams, id)
		st.closeWithErr(err)
	}
	m.streamsMu.Unlock()
	_ = m.ws.Close()
	if m.onDead != nil {
		m.onDead(m)
	}
}

type muxStream struct {
	mux      *muxConn
	sid      uint32
	entry    *muxStreamEntry
	consumed int
	eofSent  atomic.Bool
	closed   atomic.Bool
}

func (s *muxStream) SendData(p []byte) error {
	for len(p) > 0 {
		n := len(p)
		if n > 64*1024 {
			n = 64 * 1024
		}
		if err := s.mux.sendFrame(s.sid, muxFrameData, p[:n]); err != nil {
			return err
		}
		p = p[n:]
	}
	return nil
}

func (s *muxStream) ReceiveChunk() ([]byte, error) {
	chunk, ok := <-s.entry.incoming
	if !ok {
		s.entry.errMu.Lock()
		err := s.entry.err
		s.entry.errMu.Unlock()
		if err == nil || errors.Is(err, io.EOF) {
			return nil, io.EOF
		}
		return nil, err
	}
	s.consumed += len(chunk)
	if s.consumed >= muxWindowUpdateMinBytes && !s.closed.Load() {
		var win [4]byte
		binary.BigEndian.PutUint32(win[:], uint32(s.consumed))
		s.consumed = 0
		_ = s.mux.sendFrame(s.sid, muxFrameWindow, win[:])
	}
	return chunk, nil
}

func (s *muxStream) SendEOF() {
	if s.eofSent.CompareAndSwap(false, true) {
		_ = s.mux.sendFrame(s.sid, muxFrameEOF, nil)
	}
}

func (s *muxStream) Close() {
	if s.closed.CompareAndSwap(false, true) {
		s.mux.removeStream(s.sid)
		if !s.eofSent.Load() && s.mux.alive.Load() {
			_ = s.mux.sendFrame(s.sid, muxFrameReset, nil)
		}
	}
}

// directStream is the /ws/tunnel fallback for older servers.
type directStream struct {
	ws         *WSClientConn
	sendCipher *crypto.FrameCipher
	recvCipher *crypto.FrameCipher
	sendMu     sync.Mutex
	closed     atomic.Bool
}

func (d *directStream) SendData(p []byte) error {
	if len(p) == 0 {
		return nil
	}
	buf := make([]byte, 1+len(p))
	buf[0] = 0x00
	copy(buf[1:], p)
	d.sendMu.Lock()
	defer d.sendMu.Unlock()
	sealed, err := d.sendCipher.Seal(buf)
	if err != nil {
		return err
	}
	return d.ws.WriteBinary(sealed)
}

func (d *directStream) ReceiveChunk() ([]byte, error) {
	for {
		enc, err := d.ws.ReadBinary()
		if err != nil {
			return nil, err
		}
		plain, err := d.recvCipher.Open(enc)
		if err != nil {
			return nil, err
		}
		if len(plain) == 0 {
			continue
		}
		switch plain[0] {
		case 0x00:
			if len(plain) > 1 {
				return plain[1:], nil
			}
		case 0x01:
			return nil, io.EOF
		default:
			return nil, fmt.Errorf("unknown frame type %d", plain[0])
		}
	}
}

func (d *directStream) SendEOF() {
	d.sendMu.Lock()
	defer d.sendMu.Unlock()
	if sealed, err := d.sendCipher.Seal([]byte{0x01}); err == nil {
		_ = d.ws.WriteBinary(sealed)
	}
}

func (d *directStream) Close() {
	if d.closed.CompareAndSwap(false, true) {
		_ = d.ws.Close()
	}
}

// ZeroHopClient manages the encrypted relay connection and local loopback SOCKS5 proxy.
type ZeroHopClient struct {
	logger *log.Logger

	cfgMu       sync.RWMutex
	activeCfg   *TunnelProfile
	statusLoop  context.CancelFunc
	statusState StatusSnapshot

	lastConnectedMs atomic.Int64
	fatalBlocked    atomic.Bool

	muxMu        sync.Mutex
	muxPool      []*muxConn
	muxRR        atomic.Uint32
	muxSupported atomic.Bool

	socksLn       net.Listener
	socksPort     int
	domainCount   atomic.Int64
	rawIPCount    atomic.Int64
	activeStreams atomic.Int64
	blockedSSRF   atomic.Int64
	failClosed    atomic.Int64
	lastStream    atomic.Value

	allowPrivateForTest bool
}

func NewZeroHopClient(logger *log.Logger) *ZeroHopClient {
	if logger == nil {
		logger = log.Default()
	}
	c := &ZeroHopClient{
		logger: logger,
		statusState: StatusSnapshot{
			State: "unconfigured",
		},
	}
	c.muxSupported.Store(true)
	c.lastStream.Store("none")
	return c
}

func (c *ZeroHopClient) StartSocks5() (int, error) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return 0, err
	}
	c.socksLn = ln
	c.socksPort = ln.Addr().(*net.TCPAddr).Port
	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			go c.handleSocksConn(conn)
		}
	}()
	return c.socksPort, nil
}

func (c *ZeroHopClient) SocksPort() int {
	return c.socksPort
}

func (c *ZeroHopClient) Close() {
	c.cfgMu.Lock()
	if c.statusLoop != nil {
		c.statusLoop()
		c.statusLoop = nil
	}
	c.cfgMu.Unlock()
	c.clearMuxPool()
	if c.socksLn != nil {
		_ = c.socksLn.Close()
	}
}

func (c *ZeroHopClient) SetProfile(p *TunnelProfile) {
	c.cfgMu.Lock()
	if c.statusLoop != nil {
		c.statusLoop()
		c.statusLoop = nil
	}
	if p == nil || !p.IsComplete() {
		c.activeCfg = nil
		c.statusState = StatusSnapshot{State: "unconfigured"}
		c.cfgMu.Unlock()
		c.clearMuxPool()
		return
	}
	cp := *p
	c.activeCfg = &cp
	c.muxSupported.Store(true)
	c.fatalBlocked.Store(false)
	c.lastConnectedMs.Store(0)
	c.statusState = StatusSnapshot{
		State:       "connecting",
		ProfileName: cp.Name,
		ServerURL:   cp.ServerURL,
	}
	ctx, cancel := context.WithCancel(context.Background())
	c.statusLoop = cancel
	c.cfgMu.Unlock()

	c.clearMuxPool()
	go c.runStatusLoop(ctx, cp)
}

func (c *ZeroHopClient) Snapshot() StatusSnapshot {
	c.cfgMu.RLock()
	st := c.statusState
	c.cfgMu.RUnlock()

	c.muxMu.Lock()
	aliveMux := 0
	for _, m := range c.muxPool {
		if m.alive.Load() {
			aliveMux++
		}
	}
	c.muxMu.Unlock()

	if c.muxSupported.Load() {
		st.Transport = fmt.Sprintf("/ws/mux (%d/6 sockets, 8MiB window)", aliveMux)
	} else {
		st.Transport = "/ws/tunnel fallback"
	}
	st.SocksPort = c.socksPort
	st.DomainConnects = c.domainCount.Load()
	st.RawIPConnects = c.rawIPCount.Load()
	st.ActiveLocalStreams = c.activeStreams.Load()
	st.BlockedSSRF = c.blockedSSRF.Load()
	st.FailClosedRejects = c.failClosed.Load()
	if v, ok := c.lastStream.Load().(string); ok {
		st.LastStream = v
	}
	return st
}

func (c *ZeroHopClient) isReadyForTraffic() bool {
	c.cfgMu.RLock()
	cfg := c.activeCfg
	state := c.statusState.State
	c.cfgMu.RUnlock()
	if cfg == nil || !cfg.IsComplete() || c.fatalBlocked.Load() {
		return false
	}
	if state == "connected" {
		return true
	}
	last := c.lastConnectedMs.Load()
	return last > 0 && time.Since(time.UnixMilli(last)) <= 4500*time.Millisecond
}

func (c *ZeroHopClient) clearMuxPool() {
	c.muxMu.Lock()
	old := c.muxPool
	c.muxPool = nil
	c.muxMu.Unlock()
	for _, m := range old {
		m.fail(errors.New("reconfiguring"))
	}
}

func (c *ZeroHopClient) dialAuthenticatedWS(ctx context.Context, cfg TunnelProfile, endpoint string) (*WSClientConn, *crypto.FrameCipher, *crypto.FrameCipher, error) {
	psk, err := cfg.PSKBytes()
	if err != nil {
		return nil, nil, nil, err
	}
	wsURL, exactPath, err := cfg.BuildWSURL(endpoint)
	if err != nil {
		return nil, nil, nil, err
	}
	nonceBytes := make([]byte, 16)
	_, _ = rand.Read(nonceBytes)
	nonceHex := hex.EncodeToString(nonceBytes)
	ts := strconv.FormatInt(time.Now().Unix(), 10)
	authHex := crypto.ComputeUpgradeHMAC(psk, "GET", exactPath, ts, nonceHex)

	hdr := make(http.Header)
	for _, h := range cfg.EdgeHeaders {
		if strings.TrimSpace(h.Name) != "" {
			hdr.Set(strings.TrimSpace(h.Name), strings.TrimSpace(h.Value))
		}
	}
	hdr.Set("X-Relay-Timestamp", ts)
	hdr.Set("X-Relay-Nonce", nonceHex)
	hdr.Set("X-Relay-Auth", authHex)

	ws, err := DialWS(ctx, wsURL, hdr)
	if err != nil {
		return nil, nil, nil, err
	}

	clientSalt := make([]byte, crypto.SaltSize)
	_, _ = rand.Read(clientSalt)
	if err := ws.WriteBinary(clientSalt); err != nil {
		_ = ws.Close()
		return nil, nil, nil, err
	}
	_ = ws.SetReadDeadline(time.Now().Add(10 * time.Second))
	serverSalt, err := ws.ReadBinary()
	if err != nil || len(serverSalt) != crypto.SaltSize {
		_ = ws.Close()
		if err == nil {
			err = fmt.Errorf("invalid server salt length %d", len(serverSalt))
		}
		return nil, nil, nil, err
	}
	_ = ws.SetReadDeadline(time.Time{})

	c2s, s2c, err := crypto.DeriveSessionKeys(psk, clientSalt, serverSalt)
	if err != nil {
		_ = ws.Close()
		return nil, nil, nil, err
	}
	sendC, err := crypto.NewFrameCipher(c2s)
	if err != nil {
		_ = ws.Close()
		return nil, nil, nil, err
	}
	recvC, err := crypto.NewFrameCipher(s2c)
	if err != nil {
		_ = ws.Close()
		return nil, nil, nil, err
	}
	return ws, sendC, recvC, nil
}

func (c *ZeroHopClient) runStatusLoop(ctx context.Context, cfg TunnelProfile) {
	attempt := 1
	for {
		if ctx.Err() != nil {
			return
		}
		err := c.runStatusOnce(ctx, cfg)
		if ctx.Err() != nil {
			return
		}
		var httpErr *HTTPUpgradeError
		if errors.As(err, &httpErr) {
			c.fatalBlocked.Store(true)
			c.clearMuxPool()
		}
		c.cfgMu.Lock()
		c.statusState.State = "blocked"
		if err != nil {
			c.statusState.Error = err.Error()
		}
		c.cfgMu.Unlock()

		backoff := 150 * time.Millisecond
		if attempt > 1 {
			shift := attempt - 2
			if shift > 4 {
				shift = 4
			}
			backoff = time.Duration(1<<shift) * time.Second
			if backoff > 15*time.Second {
				backoff = 15 * time.Second
			}
		}
		attempt++
		select {
		case <-time.After(backoff):
		case <-ctx.Done():
			return
		}
	}
}

func (c *ZeroHopClient) runStatusOnce(ctx context.Context, cfg TunnelProfile) error {
	ws, sendC, recvC, err := c.dialAuthenticatedWS(ctx, cfg, "/ws/status")
	if err != nil {
		return err
	}
	defer ws.Close()

	go func() {
		<-ctx.Done()
		_ = ws.Close()
	}()

	for {
		sent := time.Now().UnixMilli()
		pingBytes, _ := json.Marshal(map[string]any{
			"type":           "ping",
			"client_time_ms": sent,
		})
		sealed, err := sendC.Seal(pingBytes)
		if err != nil {
			return err
		}
		if err := ws.WriteBinary(sealed); err != nil {
			return err
		}
		_ = ws.SetReadDeadline(time.Now().Add(30 * time.Second))
		enc, err := ws.ReadBinary()
		if err != nil {
			return err
		}
		plain, err := recvC.Open(enc)
		if err != nil {
			return err
		}
		var pong struct {
			ClientTimeMs  int64  `json:"client_time_ms"`
			ServerVersion string `json:"server_version"`
			ExitIP        string `json:"exit_ip"`
			Hostname      string `json:"hostname"`
			Timezone      string `json:"timezone"`
		}
		_ = json.Unmarshal(plain, &pong)
		rtt := time.Now().UnixMilli() - pong.ClientTimeMs
		if rtt < 1 {
			rtt = 1
		}

		c.lastConnectedMs.Store(time.Now().UnixMilli())
		c.fatalBlocked.Store(false)
		c.cfgMu.Lock()
		c.statusState = StatusSnapshot{
			State:          "connected",
			ProfileName:    cfg.Name,
			ServerURL:      cfg.ServerURL,
			RTTMs:          rtt,
			ExitIP:         pong.ExitIP,
			ServerHostname: pong.Hostname,
			ServerVersion:  pong.ServerVersion,
			ExitTimezone:   pong.Timezone,
		}
		c.cfgMu.Unlock()

		go c.ensureMuxPool(ctx, cfg)

		select {
		case <-time.After(10 * time.Second):
		case <-ctx.Done():
			return ctx.Err()
		}
	}
}

func (c *ZeroHopClient) ensureMuxPool(ctx context.Context, cfg TunnelProfile) {
	if !c.muxSupported.Load() {
		return
	}
	c.muxMu.Lock()
	defer c.muxMu.Unlock()

	live := c.muxPool[:0]
	for _, m := range c.muxPool {
		if m.alive.Load() {
			live = append(live, m)
		}
	}
	c.muxPool = live

	for len(c.muxPool) < 6 && c.muxSupported.Load() && ctx.Err() == nil {
		ws, sendC, recvC, err := c.dialAuthenticatedWS(ctx, cfg, "/ws/mux")
		if err != nil {
			var httpErr *HTTPUpgradeError
			if errors.As(err, &httpErr) && (httpErr.StatusCode == 404 || httpErr.StatusCode == 405 || httpErr.StatusCode == 501) {
				c.muxSupported.Store(false)
			}
			return
		}
		mc := newMuxConn(ws, sendC, recvC, func(dead *muxConn) {
			c.muxMu.Lock()
			kept := c.muxPool[:0]
			for _, x := range c.muxPool {
				if x != dead && x.alive.Load() {
					kept = append(kept, x)
				}
			}
			c.muxPool = kept
			c.muxMu.Unlock()
		})
		c.muxPool = append(c.muxPool, mc)
	}
}

func (c *ZeroHopClient) openStream(ctx context.Context, host string, port uint16) (Stream, uint8, error) {
	if !c.isReadyForTraffic() {
		c.failClosed.Add(1)
		return nil, 0x01, errors.New("tunnel disconnected (fail-closed)")
	}
	c.cfgMu.RLock()
	cfg := *c.activeCfg
	c.cfgMu.RUnlock()

	if c.muxSupported.Load() {
		c.muxMu.Lock()
		var live []*muxConn
		for _, m := range c.muxPool {
			if m.alive.Load() {
				live = append(live, m)
			}
		}
		c.muxMu.Unlock()
		if len(live) == 0 {
			c.ensureMuxPool(ctx, cfg)
			c.muxMu.Lock()
			for _, m := range c.muxPool {
				if m.alive.Load() {
					live = append(live, m)
				}
			}
			c.muxMu.Unlock()
		}
		if len(live) > 0 {
			mc := live[int(c.muxRR.Add(1))%len(live)]
			st, code, err := mc.openStream(ctx, host, port)
			if err == nil || code != 0x01 {
				return st, code, err
			}
		}
	}

	// Fallback to /ws/tunnel
	ws, sendC, recvC, err := c.dialAuthenticatedWS(ctx, cfg, "/ws/tunnel")
	if err != nil {
		return nil, 0x01, err
	}
	req := buildConnectReq(host, port)
	sealed, err := sendC.Seal(req)
	if err != nil {
		_ = ws.Close()
		return nil, 0x01, err
	}
	if err := ws.WriteBinary(sealed); err != nil {
		_ = ws.Close()
		return nil, 0x01, err
	}
	_ = ws.SetReadDeadline(time.Now().Add(20 * time.Second))
	encRep, err := ws.ReadBinary()
	if err != nil {
		_ = ws.Close()
		return nil, 0x01, err
	}
	_ = ws.SetReadDeadline(time.Time{})
	repPlain, err := recvC.Open(encRep)
	if err != nil {
		_ = ws.Close()
		return nil, 0x01, err
	}
	status, errMsg, err := parseConnectReply(repPlain)
	if err != nil {
		_ = ws.Close()
		return nil, 0x01, err
	}
	if status != 0x00 {
		_ = ws.Close()
		return nil, status, errors.New(errMsg)
	}
	return &directStream{ws: ws, sendCipher: sendC, recvCipher: recvC}, 0x00, nil
}

func (c *ZeroHopClient) handleSocksConn(conn net.Conn) {
	defer conn.Close()
	if tcp, ok := conn.(*net.TCPConn); ok {
		_ = tcp.SetNoDelay(true)
	}
	_ = conn.SetDeadline(time.Now().Add(25 * time.Second))

	var hdr [2]byte
	if _, err := io.ReadFull(conn, hdr[:]); err != nil || hdr[0] != 0x05 {
		return
	}
	methods := make([]byte, hdr[1])
	if _, err := io.ReadFull(conn, methods); err != nil {
		return
	}
	// Accept NO_AUTH (0x00) strictly on 127.0.0.1
	if _, err := conn.Write([]byte{0x05, 0x00}); err != nil {
		return
	}

	var reqHdr [4]byte
	if _, err := io.ReadFull(conn, reqHdr[:]); err != nil || reqHdr[0] != 0x05 {
		return
	}
	if reqHdr[1] != 0x01 { // TCP CONNECT only (reject BIND & UDP ASSOCIATE)
		_, _ = conn.Write([]byte{0x05, 0x07, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
		return
	}

	var host string
	switch reqHdr[3] {
	case 0x03: // DOMAINNAME (remote DNS!)
		var dLen [1]byte
		if _, err := io.ReadFull(conn, dLen[:]); err != nil {
			return
		}
		dom := make([]byte, dLen[0])
		if _, err := io.ReadFull(conn, dom); err != nil {
			return
		}
		host = string(dom)
		c.domainCount.Add(1)
	case 0x01: // IPv4 literal
		var ip [4]byte
		if _, err := io.ReadFull(conn, ip[:]); err != nil {
			return
		}
		host = net.IP(ip[:]).String()
		c.rawIPCount.Add(1)
	case 0x04: // IPv6 literal
		var ip [16]byte
		if _, err := io.ReadFull(conn, ip[:]); err != nil {
			return
		}
		host = net.IP(ip[:]).String()
		c.rawIPCount.Add(1)
	default:
		_, _ = conn.Write([]byte{0x05, 0x08, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
		return
	}

	var portBytes [2]byte
	if _, err := io.ReadFull(conn, portBytes[:]); err != nil {
		return
	}
	port := binary.BigEndian.Uint16(portBytes[:])

	// Localhost / RFC1918 SSRF guard
	if !c.allowPrivateForTest {
		hLower := strings.ToLower(strings.TrimSpace(host))
		if hLower == "localhost" || strings.HasSuffix(hLower, ".localhost") {
			c.blockedSSRF.Add(1)
			_, _ = conn.Write([]byte{0x05, 0x02, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
			return
		}
		if ip := net.ParseIP(hLower); ip != nil && server.IsBlockedIP(ip) {
			c.blockedSSRF.Add(1)
			_, _ = conn.Write([]byte{0x05, 0x02, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
			return
		}
	}

	stream, code, err := c.openStream(context.Background(), host, port)
	if err != nil {
		c.lastStream.Store(fmt.Sprintf("ERR %s:%d (%v)", host, port, err))
		_, _ = conn.Write([]byte{0x05, code, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
		return
	}
	defer stream.Close()

	_ = conn.SetDeadline(time.Time{})
	if _, err := conn.Write([]byte{0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0}); err != nil {
		return
	}
	c.lastStream.Store(fmt.Sprintf("OK -> %s:%d", host, port))
	c.activeStreams.Add(1)
	defer c.activeStreams.Add(-1)

	var wg sync.WaitGroup
	wg.Add(2)

	// Relay -> Local browser
	go func() {
		defer wg.Done()
		for {
			chunk, rErr := stream.ReceiveChunk()
			if len(chunk) > 0 {
				if _, wErr := conn.Write(chunk); wErr != nil {
					stream.Close()
					return
				}
			}
			if rErr != nil {
				if tcp, ok := conn.(*net.TCPConn); ok {
					_ = tcp.CloseWrite()
				}
				return
			}
		}
	}()

	// Local browser -> Relay
	go func() {
		defer wg.Done()
		buf := make([]byte, 64*1024)
		for {
			n, rErr := conn.Read(buf)
			if n > 0 {
				if wErr := stream.SendData(buf[:n]); wErr != nil {
					return
				}
			}
			if rErr != nil {
				stream.SendEOF()
				return
			}
		}
	}()

	wg.Wait()
}

func buildConnectReq(host string, port uint16) []byte {
	hb := []byte(host)
	buf := make([]byte, 2+len(hb)+2)
	buf[0] = 0x01
	buf[1] = byte(len(hb))
	copy(buf[2:], hb)
	binary.BigEndian.PutUint16(buf[2+len(hb):], port)
	return buf
}

func parseConnectReply(b []byte) (uint8, string, error) {
	if len(b) < 3 {
		return 0x01, "", errors.New("malformed connect reply")
	}
	status := b[0]
	msgLen := int(binary.BigEndian.Uint16(b[1:3]))
	msg := ""
	if msgLen > 0 && len(b) >= 3+msgLen {
		msg = string(b[3 : 3+msgLen])
	}
	if msg == "" && status != 0x00 {
		msg = fmt.Sprintf("remote rejected (0x%02x)", status)
	}
	return status, msg, nil
}
