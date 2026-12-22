package server

import (
	"bufio"
	"crypto/rand"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"io"
	"log"
	"net"
	"net/http/httptest"
	"net/url"
	"strconv"
	"testing"
	"time"

	"gecko-relay/internal/config"
	"gecko-relay/internal/crypto"
)

func TestSSRFBlocklist(t *testing.T) {
	blocked := []string{
		"127.0.0.1",
		"127.0.0.53",
		"10.0.0.1",
		"172.16.5.4",
		"192.168.1.254",
		"169.254.169.254",
		"100.64.1.10",
		"0.0.0.0",
		"::1",
		"fe80::1",
		"fd00::1234",
	}
	for _, s := range blocked {
		ip := net.ParseIP(s)
		if !IsBlockedIP(ip) {
			t.Errorf("expected IP %s to be blocked by SSRF guard", s)
		}
	}

	allowed := []string{"1.1.1.1", "8.8.8.8", "2606:4700:4700::1111"}
	for _, s := range allowed {
		ip := net.ParseIP(s)
		if IsBlockedIP(ip) {
			t.Errorf("expected public IP %s to be allowed", s)
		}
	}
}

// minimal masked client WebSocket helper for end-to-end Go server verification
type testWSClient struct {
	conn net.Conn
	br   *bufio.Reader
}

func dialTestWS(t *testing.T, rawURL string, psk []byte, path string) *testWSClient {
	t.Helper()
	u, err := url.Parse(rawURL)
	if err != nil {
		t.Fatal(err)
	}
	conn, err := net.DialTimeout("tcp", u.Host, 5*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	nonceBytes := make([]byte, 16)
	_, _ = rand.Read(nonceBytes)
	nonceHex := hex.EncodeToString(nonceBytes)
	ts := strconv.FormatInt(time.Now().Unix(), 10)
	auth := crypto.ComputeUpgradeHMAC(psk, "GET", path, ts, nonceHex)

	wsKey := base64.StdEncoding.EncodeToString(nonceBytes)
	req := "GET " + path + " HTTP/1.1\r\n" +
		"Host: " + u.Host + "\r\n" +
		"Upgrade: websocket\r\n" +
		"Connection: Upgrade\r\n" +
		"Sec-WebSocket-Version: 13\r\n" +
		"Sec-WebSocket-Key: " + wsKey + "\r\n" +
		"CF-Access-Client-Id: test-token-id\r\n" +
		"X-Relay-Timestamp: " + ts + "\r\n" +
		"X-Relay-Nonce: " + nonceHex + "\r\n" +
		"X-Relay-Auth: " + auth + "\r\n\r\n"
	if _, err := conn.Write([]byte(req)); err != nil {
		t.Fatal(err)
	}
	br := bufio.NewReader(conn)
	statusLine, err := br.ReadString('\n')
	if err != nil || len(statusLine) < 12 || statusLine[9:12] != "101" {
		t.Fatalf("expected HTTP 101 upgrade, got %q (err=%v)", statusLine, err)
	}
	for {
		line, err := br.ReadString('\n')
		if err != nil {
			t.Fatal(err)
		}
		if line == "\r\n" {
			break
		}
	}
	return &testWSClient{conn: conn, br: br}
}

func (c *testWSClient) writeMaskedBinary(payload []byte) error {
	var mask [4]byte
	_, _ = rand.Read(mask[:])
	var hdr [14]byte
	hdr[0] = 0x82 // FIN + Binary
	hdrLen := 2
	n := len(payload)
	if n < 126 {
		hdr[1] = 0x80 | byte(n)
	} else {
		hdr[1] = 0x80 | 126
		binary.BigEndian.PutUint16(hdr[2:4], uint16(n))
		hdrLen = 4
	}
	copy(hdr[hdrLen:hdrLen+4], mask[:])
	hdrLen += 4
	if _, err := c.conn.Write(hdr[:hdrLen]); err != nil {
		return err
	}
	masked := make([]byte, n)
	for i := range payload {
		masked[i] = payload[i] ^ mask[i&3]
	}
	_, err := c.conn.Write(masked)
	return err
}

func (c *testWSClient) readServerBinary() ([]byte, error) {
	var hdr [2]byte
	if _, err := io.ReadFull(c.br, hdr[:]); err != nil {
		return nil, err
	}
	n := int(hdr[1] & 0x7F)
	if n == 126 {
		var ext [2]byte
		if _, err := io.ReadFull(c.br, ext[:]); err != nil {
			return nil, err
		}
		n = int(binary.BigEndian.Uint16(ext[:]))
	}
	buf := make([]byte, n)
	_, err := io.ReadFull(c.br, buf)
	return buf, err
}

func TestEndToEndStatusAndTunnel(t *testing.T) {
	// Start local echo TCP target (representing remote website; allowPrivate=true only for loopback unit test)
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

	pskHex := "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
	pskBytes, _ := hex.DecodeString(pskHex)
	cfg := &config.Config{
		ListenAddr:       "127.0.0.1:0",
		RelayPSK:         pskHex,
		DialTimeoutSec:   5,
		AllowPrivateDest: true, // enabled strictly to test local echo target
	}
	handler, err := NewRelayHandler(cfg, log.New(io.Discard, "", 0))
	if err != nil {
		t.Fatal(err)
	}
	srv := httptest.NewServer(handler.Routes())
	defer srv.Close()

	// 1. Test /ws/status
	stClient := dialTestWS(t, srv.URL, pskBytes, "/ws/status")
	defer stClient.conn.Close()

	clientSalt := make([]byte, 32)
	_, _ = rand.Read(clientSalt)
	if err := stClient.writeMaskedBinary(clientSalt); err != nil {
		t.Fatal(err)
	}
	serverSalt, err := stClient.readServerBinary()
	if err != nil || len(serverSalt) != 32 {
		t.Fatalf("read serverSalt: %v len=%d", err, len(serverSalt))
	}
	c2s, s2c, _ := crypto.DeriveSessionKeys(pskBytes, clientSalt, serverSalt)
	cSend, _ := crypto.NewFrameCipher(c2s)
	cRecv, _ := crypto.NewFrameCipher(s2c)

	pingFrame, _ := cSend.Seal([]byte(`{"type":"ping","client_time_ms":12345}`))
	if err := stClient.writeMaskedBinary(pingFrame); err != nil {
		t.Fatal(err)
	}
	pongEnc, err := stClient.readServerBinary()
	if err != nil {
		t.Fatal(err)
	}
	pongPlain, err := cRecv.Open(pongEnc)
	if err != nil {
		t.Fatal(err)
	}
	var pong statusPong
	if err := json.Unmarshal(pongPlain, &pong); err != nil || pong.Type != "pong" || pong.ClientTimeMs != 12345 {
		t.Fatalf("unexpected pong: %s (err=%v)", string(pongPlain), err)
	}

	// 2. Test /ws/tunnel bidirectional relay
	tunClient := dialTestWS(t, srv.URL, pskBytes, "/ws/tunnel")
	defer tunClient.conn.Close()
	_, _ = rand.Read(clientSalt)
	_ = tunClient.writeMaskedBinary(clientSalt)
	serverSalt, err = tunClient.readServerBinary()
	if err != nil {
		t.Fatal(err)
	}
	c2s, s2c, _ = crypto.DeriveSessionKeys(pskBytes, clientSalt, serverSalt)
	tSend, _ := crypto.NewFrameCipher(c2s)
	tRecv, _ := crypto.NewFrameCipher(s2c)

	echoPort := uint16(echoLn.Addr().(*net.TCPAddr).Port)
	hostStr := "127.0.0.1"
	reqBuf := make([]byte, 2+len(hostStr)+2)
	reqBuf[0] = 0x01
	reqBuf[1] = byte(len(hostStr))
	copy(reqBuf[2:], hostStr)
	binary.BigEndian.PutUint16(reqBuf[2+len(hostStr):], echoPort)

	encReq, _ := tSend.Seal(reqBuf)
	_ = tunClient.writeMaskedBinary(encReq)

	encRep, err := tunClient.readServerBinary()
	if err != nil {
		t.Fatal(err)
	}
	repPlain, err := tRecv.Open(encRep)
	if err != nil || repPlain[0] != 0x00 {
		t.Fatalf("connect reply failed: %v %v", err, repPlain)
	}

	// Send encrypted TCP payload chunk
	msg := []byte("\x00GET / HTTP/1.1\r\nHost: example.com\r\n\r\n")
	encData, _ := tSend.Seal(msg)
	_ = tunClient.writeMaskedBinary(encData)

	echoEnc, err := tunClient.readServerBinary()
	if err != nil {
		t.Fatal(err)
	}
	echoPlain, err := tRecv.Open(echoEnc)
	if err != nil || string(echoPlain) != string(msg) {
		t.Fatalf("echo mismatch: got %q want %q (err=%v)", string(echoPlain), string(msg), err)
	}
}

func TestDNSCacheHitAndEvict(t *testing.T) {
	c := &hostDNSCache{entries: make(map[string]dnsCacheEntry)}
	ips := []net.IP{net.ParseIP("1.1.1.1")}
	c.set("example.com", ips)

	got, ok := c.get("example.com")
	if !ok || len(got) != 1 || got[0].String() != "1.1.1.1" {
		t.Fatalf("expected DNS cache hit for example.com, got ok=%v ips=%v", ok, got)
	}
	c.evict("example.com")
	if _, ok := c.get("example.com"); ok {
		t.Fatal("expected DNS cache miss after evict")
	}
}

func TestEndToEndMuxConcurrentStreams(t *testing.T) {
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

	pskHex := "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
	pskBytes, _ := hex.DecodeString(pskHex)
	cfg := &config.Config{
		ListenAddr:       "127.0.0.1:0",
		RelayPSK:         pskHex,
		DialTimeoutSec:   5,
		AllowPrivateDest: true,
	}
	handler, err := NewRelayHandler(cfg, log.New(io.Discard, "", 0))
	if err != nil {
		t.Fatal(err)
	}
	srv := httptest.NewServer(handler.Routes())
	defer srv.Close()

	muxClient := dialTestWS(t, srv.URL, pskBytes, "/ws/mux")
	defer muxClient.conn.Close()

	clientSalt := make([]byte, 32)
	_, _ = rand.Read(clientSalt)
	if err := muxClient.writeMaskedBinary(clientSalt); err != nil {
		t.Fatal(err)
	}
	serverSalt, err := muxClient.readServerBinary()
	if err != nil || len(serverSalt) != 32 {
		t.Fatalf("read serverSalt: %v len=%d", err, len(serverSalt))
	}
	c2s, s2c, _ := crypto.DeriveSessionKeys(pskBytes, clientSalt, serverSalt)
	mSend, _ := crypto.NewFrameCipher(c2s)
	mRecv, _ := crypto.NewFrameCipher(s2c)

	sendMux := func(streamID uint32, ftype byte, payload []byte) {
		buf := make([]byte, muxHeaderSize+len(payload))
		binary.BigEndian.PutUint32(buf[0:4], streamID)
		buf[4] = ftype
		copy(buf[muxHeaderSize:], payload)
		sealed, sErr := mSend.Seal(buf)
		if sErr != nil {
			t.Fatal(sErr)
		}
		if wErr := muxClient.writeMaskedBinary(sealed); wErr != nil {
			t.Fatal(wErr)
		}
	}

	echoPort := uint16(echoLn.Addr().(*net.TCPAddr).Port)
	hostStr := "127.0.0.1"
	openPayload := make([]byte, 2+len(hostStr)+2)
	openPayload[0] = 0x01
	openPayload[1] = byte(len(hostStr))
	copy(openPayload[2:], hostStr)
	binary.BigEndian.PutUint16(openPayload[2+len(hostStr):], echoPort)

	// Open 3 concurrent streams over the single /ws/mux socket
	for id := uint32(1); id <= 3; id++ {
		sendMux(id, muxFrameOpen, openPayload)
	}

	replied := make(map[uint32]bool)
	for len(replied) < 3 {
		enc, rErr := muxClient.readServerBinary()
		if rErr != nil {
			t.Fatal(rErr)
		}
		plain, oErr := mRecv.Open(enc)
		if oErr != nil {
			t.Fatal(oErr)
		}
		sid := binary.BigEndian.Uint32(plain[0:4])
		ftype := plain[4]
		if ftype != muxFrameOpenReply || plain[muxHeaderSize] != 0x00 {
			t.Fatalf("unexpected open reply for stream %d: type=%d payload=%v", sid, ftype, plain[muxHeaderSize:])
		}
		replied[sid] = true
	}

	// Send distinct data on all 3 streams simultaneously
	expected := map[uint32]string{
		1: "stream-one-video-chunk",
		2: "stream-two-audio-chunk",
		3: "stream-three-manifest",
	}
	for id, body := range expected {
		sendMux(id, muxFrameData, []byte(body))
		sendMux(id, muxFrameEOF, nil)
	}

	gotData := make(map[uint32]string)
	gotEOF := make(map[uint32]bool)
	for len(gotEOF) < 3 {
		enc, rErr := muxClient.readServerBinary()
		if rErr != nil {
			t.Fatal(rErr)
		}
		plain, oErr := mRecv.Open(enc)
		if oErr != nil {
			t.Fatal(oErr)
		}
		sid := binary.BigEndian.Uint32(plain[0:4])
		ftype := plain[4]
		switch ftype {
		case muxFrameData:
			gotData[sid] += string(plain[muxHeaderSize:])
		case muxFrameEOF:
			gotEOF[sid] = true
		default:
			t.Fatalf("unexpected frame type %d for stream %d", ftype, sid)
		}
	}

	for id, want := range expected {
		if gotData[id] != want {
			t.Fatalf("stream %d mismatch: got %q want %q", id, gotData[id], want)
		}
	}
}
