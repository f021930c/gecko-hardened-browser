package ws

import (
	"bufio"
	"crypto/sha1"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"strings"
	"sync"
	"time"
)

const (
	wsGUID      = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
	opCont      = 0x0
	opText      = 0x1
	opBinary    = 0x2
	opClose     = 0x8
	opPing      = 0x9
	opPong      = 0xA
	MaxFrameLen = 2 * 1024 * 1024 // 2 MiB hard cap against memory exhaustion
)

// Conn is a lightweight, thread-safe RFC 6455 WebSocket server connection.
type Conn struct {
	raw             net.Conn
	br              *bufio.Reader
	writeMu         sync.Mutex
	writeBuf        []byte
	readIdleTimeout time.Duration
	closed          bool
}

// Upgrade performs an RFC 6455 HTTP -> WebSocket server handshake.
func Upgrade(w http.ResponseWriter, r *http.Request) (*Conn, error) {
	if !headerContainsToken(r.Header, "Connection", "upgrade") ||
		!strings.EqualFold(strings.TrimSpace(r.Header.Get("Upgrade")), "websocket") {
		http.Error(w, "websocket upgrade required", http.StatusUpgradeRequired)
		return nil, errors.New("missing websocket upgrade headers")
	}
	if strings.TrimSpace(r.Header.Get("Sec-WebSocket-Version")) != "13" {
		http.Error(w, "unsupported websocket version", http.StatusBadRequest)
		return nil, errors.New("unsupported Sec-WebSocket-Version")
	}
	key := strings.TrimSpace(r.Header.Get("Sec-WebSocket-Key"))
	if key == "" {
		http.Error(w, "missing Sec-WebSocket-Key", http.StatusBadRequest)
		return nil, errors.New("missing Sec-WebSocket-Key")
	}

	hj, ok := w.(http.Hijacker)
	if !ok {
		http.Error(w, "hijacking unsupported", http.StatusInternalServerError)
		return nil, errors.New("http.ResponseWriter does not support Hijacker")
	}
	rawConn, rw, err := hj.Hijack()
	if err != nil {
		return nil, err
	}
	if tcpConn, ok := rawConn.(*net.TCPConn); ok {
		_ = tcpConn.SetNoDelay(true)
		_ = tcpConn.SetReadBuffer(1 << 20)
		_ = tcpConn.SetWriteBuffer(1 << 20)
	}

	sum := sha1.Sum([]byte(key + wsGUID))
	accept := base64.StdEncoding.EncodeToString(sum[:])

	resp := "HTTP/1.1 101 Switching Protocols\r\n" +
		"Upgrade: websocket\r\n" +
		"Connection: Upgrade\r\n" +
		"Sec-WebSocket-Accept: " + accept + "\r\n\r\n"
	if _, err := rw.WriteString(resp); err != nil {
		_ = rawConn.Close()
		return nil, err
	}
	if err := rw.Flush(); err != nil {
		_ = rawConn.Close()
		return nil, err
	}
	return &Conn{raw: rawConn, br: rw.Reader}, nil
}

func headerContainsToken(h http.Header, key, token string) bool {
	for _, v := range h.Values(key) {
		for _, part := range strings.Split(v, ",") {
			if strings.EqualFold(strings.TrimSpace(part), token) {
				return true
			}
		}
	}
	return false
}

func (c *Conn) SetReadDeadline(t time.Time) error {
	return c.raw.SetReadDeadline(t)
}

// SetReadIdleTimeout refreshes the underlying TCP read deadline on every incoming
// WebSocket frame (including RFC 6455 Ping/Pong) so download-only streams never
// spuriously time out while the peer is still pinging.
func (c *Conn) SetReadIdleTimeout(d time.Duration) {
	c.readIdleTimeout = d
}

// ReadBinary reads the next complete data message (assembling continuations and answering Ping frames).
func (c *Conn) ReadBinary() ([]byte, error) {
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

		if payloadLen > MaxFrameLen || uint64(len(msgBuf))+payloadLen > MaxFrameLen {
			_ = c.WriteClose(1009, "frame too large")
			return nil, fmt.Errorf("websocket message exceeds %d bytes", MaxFrameLen)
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
			// Ignore unsolicited pong
		case opClose:
			_ = c.writeFrame(opClose, nil)
			_ = c.raw.Close()
			return nil, io.EOF
		case opBinary, opText:
			if inFragment {
				return nil, errors.New("unexpected new data opcode mid-fragment")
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

// WriteBinary writes an unmasked server->client binary WebSocket frame.
func (c *Conn) WriteBinary(data []byte) error {
	return c.writeFrame(opBinary, data)
}

// WriteClose sends a WebSocket close frame with status code and closes the underlying TCP socket.
func (c *Conn) WriteClose(code uint16, reason string) error {
	buf := make([]byte, 2+len(reason))
	binary.BigEndian.PutUint16(buf[:2], code)
	copy(buf[2:], reason)
	err := c.writeFrame(opClose, buf)
	_ = c.raw.Close()
	return err
}

func (c *Conn) Close() error {
	c.writeMu.Lock()
	already := c.closed
	c.closed = true
	c.writeMu.Unlock()
	if !already {
		_ = c.WriteClose(1000, "")
	}
	return c.raw.Close()
}

func (c *Conn) writeFrame(opcode byte, payload []byte) error {
	c.writeMu.Lock()
	defer c.writeMu.Unlock()

	_ = c.raw.SetWriteDeadline(time.Now().Add(30 * time.Second))
	var hdr [10]byte
	hdr[0] = 0x80 | opcode
	hdrLen := 2
	n := len(payload)
	switch {
	case n < 126:
		hdr[1] = byte(n)
	case n <= 65535:
		hdr[1] = 126
		binary.BigEndian.PutUint16(hdr[2:4], uint16(n))
		hdrLen = 4
	default:
		hdr[1] = 127
		binary.BigEndian.PutUint64(hdr[2:10], uint64(n))
		hdrLen = 10
	}

	// Coalesce WS header + payload into a single Write call so TCP_NODELAY
	// never splits a frame into two separate TCP packets.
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
	if n > 0 {
		copy(frame[hdrLen:], payload)
	}
	_, err := c.raw.Write(frame)
	return err
}
