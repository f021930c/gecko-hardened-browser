package client

import (
	"bufio"
	"context"
	"crypto/rand"
	"crypto/sha1"
	"crypto/tls"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	wsClientGUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
	opCont       = 0x0
	opText       = 0x1
	opBinary     = 0x2
	opClose      = 0x8
	opPing       = 0x9
	opPong       = 0xA
	maxFrameLen  = 2 * 1024 * 1024
)

// HTTPUpgradeError is returned when the server responds with a non-101 HTTP status.
type HTTPUpgradeError struct {
	StatusCode int
	Status     string
}

func (e *HTTPUpgradeError) Error() string {
	return fmt.Sprintf("websocket upgrade failed: HTTP %d (%s)", e.StatusCode, e.Status)
}

// WSClientConn is a lightweight RFC 6455 masked WebSocket client connection.
type WSClientConn struct {
	raw             net.Conn
	br              *bufio.Reader
	writeMu         sync.Mutex
	writeBuf        []byte
	readIdleTimeout time.Duration
	closed          bool
}

// DialWS performs an RFC 6455 WebSocket client upgrade over TLS (wss://) or TCP (ws://).
func DialWS(ctx context.Context, rawURL string, headers http.Header) (*WSClientConn, error) {
	u, err := url.Parse(rawURL)
	if err != nil {
		return nil, err
	}
	isTLS := strings.EqualFold(u.Scheme, "wss") || strings.EqualFold(u.Scheme, "https")
	host := u.Hostname()
	port := u.Port()
	if port == "" {
		if isTLS {
			port = "443"
		} else {
			port = "80"
		}
	}
	addr := net.JoinHostPort(host, port)

	dialer := &net.Dialer{Timeout: 12 * time.Second, KeepAlive: 30 * time.Second}
	var conn net.Conn
	if isTLS {
		tlsDialer := &tls.Dialer{
			NetDialer: dialer,
			Config:    &tls.Config{ServerName: host, MinVersion: tls.VersionTLS12},
		}
		conn, err = tlsDialer.DialContext(ctx, "tcp", addr)
	} else {
		conn, err = dialer.DialContext(ctx, "tcp", addr)
	}
	if err != nil {
		return nil, err
	}
	if tcpConn, ok := conn.(*net.TCPConn); ok {
		_ = tcpConn.SetNoDelay(true)
		_ = tcpConn.SetReadBuffer(1 << 20)
		_ = tcpConn.SetWriteBuffer(1 << 20)
	}

	var keyBytes [16]byte
	if _, err := rand.Read(keyBytes[:]); err != nil {
		_ = conn.Close()
		return nil, err
	}
	wsKey := base64.StdEncoding.EncodeToString(keyBytes[:])

	reqPath := u.EscapedPath()
	if reqPath == "" {
		reqPath = "/"
	}
	if u.RawQuery != "" {
		reqPath += "?" + u.RawQuery
	}

	var sb strings.Builder
	sb.WriteString("GET " + reqPath + " HTTP/1.1\r\n")
	sb.WriteString("Host: " + u.Host + "\r\n")
	sb.WriteString("Upgrade: websocket\r\n")
	sb.WriteString("Connection: Upgrade\r\n")
	sb.WriteString("Sec-WebSocket-Version: 13\r\n")
	sb.WriteString("Sec-WebSocket-Key: " + wsKey + "\r\n")
	for k, vals := range headers {
		for _, v := range vals {
			sb.WriteString(k + ": " + v + "\r\n")
		}
	}
	sb.WriteString("\r\n")

	_ = conn.SetDeadline(time.Now().Add(15 * time.Second))
	if _, err := io.WriteString(conn, sb.String()); err != nil {
		_ = conn.Close()
		return nil, err
	}

	br := bufio.NewReaderSize(conn, 64*1024)
	statusLine, err := br.ReadString('\n')
	if err != nil {
		_ = conn.Close()
		return nil, fmt.Errorf("read upgrade status: %w", err)
	}
	parts := strings.SplitN(strings.TrimSpace(statusLine), " ", 3)
	if len(parts) < 2 {
		_ = conn.Close()
		return nil, fmt.Errorf("malformed HTTP status line: %q", statusLine)
	}
	code, _ := strconv.Atoi(parts[1])
	statusText := ""
	if len(parts) == 3 {
		statusText = parts[2]
	}

	respHeaders := make(http.Header)
	for {
		line, rErr := br.ReadString('\n')
		if rErr != nil {
			_ = conn.Close()
			return nil, rErr
		}
		if line == "\r\n" || line == "\n" {
			break
		}
		if idx := strings.IndexByte(line, ':'); idx > 0 {
			respHeaders.Add(strings.TrimSpace(line[:idx]), strings.TrimSpace(line[idx+1:]))
		}
	}

	if code != 101 {
		_ = conn.Close()
		return nil, &HTTPUpgradeError{StatusCode: code, Status: statusText}
	}

	expectedAccept := sha1.Sum([]byte(wsKey + wsClientGUID))
	if respHeaders.Get("Sec-WebSocket-Accept") != base64.StdEncoding.EncodeToString(expectedAccept[:]) {
		_ = conn.Close()
		return nil, errors.New("invalid Sec-WebSocket-Accept")
	}

	_ = conn.SetDeadline(time.Time{})
	return &WSClientConn{raw: conn, br: br}, nil
}

func (c *WSClientConn) SetReadIdleTimeout(d time.Duration) {
	c.readIdleTimeout = d
}

func (c *WSClientConn) SetReadDeadline(t time.Time) error {
	return c.raw.SetReadDeadline(t)
}

func (c *WSClientConn) ReadBinary() ([]byte, error) {
	var msgBuf []byte
	inFragment := false

	for {
		if c.readIdleTimeout > 0 {
			_ = c.raw.SetReadDeadline(time.Now().Add(c.readIdleTimeout))
		}
		var hdr [2]byte
		if _, err := io.ReadFull(c.br, hdr[:]); err != nil {
			return nil, err
		}
		fin := (hdr[0] & 0x80) != 0
		opcode := hdr[0] & 0x0F
		masked := (hdr[1] & 0x80) != 0
		payloadLen := uint64(hdr[1] & 0x7F)

		switch payloadLen {
		case 126:
			var ext [2]byte
			if _, err := io.ReadFull(c.br, ext[:]); err != nil {
				return nil, err
			}
			payloadLen = uint64(binary.BigEndian.Uint16(ext[:]))
		case 127:
			var ext [8]byte
			if _, err := io.ReadFull(c.br, ext[:]); err != nil {
				return nil, err
			}
			payloadLen = binary.BigEndian.Uint64(ext[:])
		}

		if payloadLen > maxFrameLen || uint64(len(msgBuf))+payloadLen > maxFrameLen {
			_ = c.Close()
			return nil, fmt.Errorf("websocket message exceeds %d bytes", maxFrameLen)
		}

		var maskKey [4]byte
		if masked {
			if _, err := io.ReadFull(c.br, maskKey[:]); err != nil {
				return nil, err
			}
		}

		payload := make([]byte, payloadLen)
		if _, err := io.ReadFull(c.br, payload); err != nil {
			return nil, err
		}
		if masked {
			for i := range payload {
				payload[i] ^= maskKey[i&3]
			}
		}

		switch opcode {
		case opPing:
			_ = c.writeFrame(opPong, payload)
		case opPong:
			// Keepalive pong
		case opClose:
			_ = c.writeFrame(opClose, nil)
			_ = c.raw.Close()
			return nil, io.EOF
		case opBinary, opText:
			if inFragment {
				return nil, errors.New("unexpected data opcode mid-fragment")
			}
			msgBuf = append(msgBuf, payload...)
			if fin {
				return msgBuf, nil
			}
			inFragment = true
		case opCont:
			if !inFragment {
				return nil, errors.New("unexpected continuation frame")
			}
			msgBuf = append(msgBuf, payload...)
			if fin {
				return msgBuf, nil
			}
		default:
			return nil, fmt.Errorf("unsupported websocket opcode %d", opcode)
		}
	}
}

func (c *WSClientConn) WriteBinary(data []byte) error {
	return c.writeFrame(opBinary, data)
}

func (c *WSClientConn) WritePing() error {
	return c.writeFrame(opPing, nil)
}

func (c *WSClientConn) Close() error {
	c.writeMu.Lock()
	already := c.closed
	c.closed = true
	c.writeMu.Unlock()
	if !already {
		_ = c.writeFrame(opClose, nil)
	}
	return c.raw.Close()
}

func (c *WSClientConn) writeFrame(opcode byte, payload []byte) error {
	c.writeMu.Lock()
	defer c.writeMu.Unlock()

	_ = c.raw.SetWriteDeadline(time.Now().Add(30 * time.Second))
	var mask [4]byte
	_, _ = rand.Read(mask[:])

	var hdr [14]byte
	hdr[0] = 0x80 | opcode
	hdrLen := 2
	n := len(payload)
	switch {
	case n < 126:
		hdr[1] = 0x80 | byte(n)
	case n <= 65535:
		hdr[1] = 0x80 | 126
		binary.BigEndian.PutUint16(hdr[2:4], uint16(n))
		hdrLen = 4
	default:
		hdr[1] = 0x80 | 127
		binary.BigEndian.PutUint64(hdr[2:10], uint64(n))
		hdrLen = 10
	}
	copy(hdr[hdrLen:hdrLen+4], mask[:])
	hdrLen += 4

	total := hdrLen + n
	var frame []byte
	if total <= 128*1024 {
		if cap(c.writeBuf) < total {
			c.writeBuf = make([]byte, total)
		}
		frame = c.writeBuf[:total]
	} else {
		frame = make([]byte, total)
	}
	copy(frame, hdr[:hdrLen])
	for i := 0; i < n; i++ {
		frame[hdrLen+i] = payload[i] ^ mask[i&3]
	}
	_, err := c.raw.Write(frame)
	return err
}
