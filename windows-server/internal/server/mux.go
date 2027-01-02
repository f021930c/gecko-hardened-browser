package server

import (
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/http"
	"sync"
	"time"

	"gecko-relay/internal/ws"
)

const (
	muxFrameData      byte = 0x00
	muxFrameOpen      byte = 0x01
	muxFrameOpenReply byte = 0x02
	muxFrameEOF       byte = 0x03
	muxFrameReset     byte = 0x04
	muxFramePing      byte = 0x05
	muxFrameWindow    byte = 0x06

	muxHeaderSize        = 5 // 4B streamID (uint32BE) + 1B frameType
	muxStreamSendBufCap  = 128
	muxInitialRecvWindow = 8 * 1024 * 1024 // 8 MiB per-stream credit window for high-RTT links
)

type muxStream struct {
	id          uint32
	toRemote    chan []byte
	cancel      context.CancelFunc
	closeOnce   sync.Once
	inputMu     sync.Mutex
	inputClosed bool
	targetMu    sync.Mutex
	targetConn  net.Conn

	winMu      sync.Mutex
	sendWindow int64
	winSignal  chan struct{}
}

func (s *muxStream) addSendWindow(delta int64) {
	if delta <= 0 {
		return
	}
	s.winMu.Lock()
	s.sendWindow += delta
	s.winMu.Unlock()
	select {
	case s.winSignal <- struct{}{}:
	default:
	}
}

func (s *muxStream) waitAndConsumeWindow(ctx context.Context, n int64) bool {
	for {
		s.winMu.Lock()
		if s.sendWindow > 0 {
			s.sendWindow -= n
			s.winMu.Unlock()
			return true
		}
		s.winMu.Unlock()

		select {
		case <-s.winSignal:
		case <-ctx.Done():
			return false
		}
	}
}

func (s *muxStream) setConn(c net.Conn) {
	s.targetMu.Lock()
	s.targetConn = c
	s.targetMu.Unlock()
}

func (s *muxStream) closeTarget() {
	s.targetMu.Lock()
	c := s.targetConn
	s.targetConn = nil
	s.targetMu.Unlock()
	if c != nil {
		_ = c.Close()
	}
}

func (s *muxStream) closeInput() {
	s.inputMu.Lock()
	if !s.inputClosed {
		s.inputClosed = true
		close(s.toRemote)
	}
	s.inputMu.Unlock()
}

// enqueue pushes a client->remote chunk safely (never panics after EOF/abort).
// Returns false if the stream is already closed or timed out on backpressure.
func (s *muxStream) enqueue(ctx context.Context, chunk []byte) bool {
	s.inputMu.Lock()
	if s.inputClosed {
		s.inputMu.Unlock()
		return false
	}
	select {
	case s.toRemote <- chunk:
		s.inputMu.Unlock()
		return true
	default:
	}
	// Channel full: wait briefly while holding inputMu so closeInput can't race,
	// or abort if slow consumer exceeds 5s.
	timer := time.NewTimer(5 * time.Second)
	defer timer.Stop()
	select {
	case s.toRemote <- chunk:
		s.inputMu.Unlock()
		return true
	case <-timer.C:
		s.inputMu.Unlock()
		return false
	case <-ctx.Done():
		s.inputMu.Unlock()
		return false
	}
}

func (s *muxStream) abort() {
	s.closeOnce.Do(func() {
		s.cancel()
		s.closeTarget()
	})
}

// handleMuxWS serves /ws/mux: a single persistent AEAD WebSocket carrying many concurrent
// TCP streams tagged by a 4-byte stream_id. Keeps /ws/tunnel intact for backward compatibility.
func (h *RelayHandler) handleMuxWS(w http.ResponseWriter, r *http.Request) {
	defer h.recoverHandlerPanic("handleMuxWS")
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
			h.logger.Printf("[MUX] handshake error: %v", err)
		}
		return
	}

	sessionCtx, sessionCancel := context.WithCancel(r.Context())
	defer sessionCancel()

	// sendMu serializes Seal + WriteBinary together so AEAD sequence numbers
	// arrive on the wire in strict monotonic order across concurrent stream goroutines.
	var sendMu sync.Mutex
	sendMuxFrame := func(streamID uint32, frameType byte, payload []byte) error {
		plain := make([]byte, muxHeaderSize+len(payload))
		binary.BigEndian.PutUint32(plain[0:4], streamID)
		plain[4] = frameType
		if len(payload) > 0 {
			copy(plain[muxHeaderSize:], payload)
		}
		sendMu.Lock()
		defer sendMu.Unlock()
		sealed, sErr := sendCipher.Seal(plain)
		if sErr != nil {
			return sErr
		}
		return conn.WriteBinary(sealed)
	}

	sendOpenReply := func(streamID uint32, status uint8, msg string) error {
		if len(msg) > 1024 {
			msg = msg[:1024]
		}
		payload := make([]byte, 3+len(msg))
		payload[0] = status
		binary.BigEndian.PutUint16(payload[1:3], uint16(len(msg)))
		copy(payload[3:], msg)
		return sendMuxFrame(streamID, muxFrameOpenReply, payload)
	}

	var streamsMu sync.Mutex
	streams := make(map[uint32]*muxStream)

	removeStream := func(id uint32) {
		streamsMu.Lock()
		delete(streams, id)
		streamsMu.Unlock()
	}

	defer func() {
		sessionCancel()
		streamsMu.Lock()
		for _, s := range streams {
			s.abort()
		}
		streams = make(map[uint32]*muxStream)
		streamsMu.Unlock()
	}()

	var wg sync.WaitGroup
	defer wg.Wait()

	// Refresh 90s idle deadline on every WS frame (including RFC 6455 Ping/Pong)
	// so long download-only video streams never spuriously time out.
	conn.SetReadIdleTimeout(90 * time.Second)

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
		if len(plain) < muxHeaderSize {
			continue
		}

		streamID := binary.BigEndian.Uint32(plain[0:4])
		frameType := plain[4]
		payload := plain[muxHeaderSize:]

		switch frameType {
		case muxFramePing:
			if err := sendMuxFrame(0, muxFramePing, nil); err != nil {
				return
			}

		case muxFrameOpen:
			if streamID == 0 {
				continue
			}
			host, port, pErr := parseConnectRequest(payload)
			if pErr != nil {
				_ = sendOpenReply(streamID, 0x01, pErr.Error())
				continue
			}

			sCtx, sCancel := context.WithCancel(sessionCtx)
			st := &muxStream{
				id:         streamID,
				toRemote:   make(chan []byte, muxStreamSendBufCap),
				cancel:     sCancel,
				sendWindow: muxInitialRecvWindow,
				winSignal:  make(chan struct{}, 1),
			}

			streamsMu.Lock()
			if existing, exists := streams[streamID]; exists {
				existing.abort()
			}
			streams[streamID] = st
			streamsMu.Unlock()

			wg.Add(1)
			go func(st *muxStream, host string, port uint16, sCtx context.Context) {
				defer wg.Done()
				defer removeStream(st.id)
				defer st.abort()

				timeout := time.Duration(h.cfg.DialTimeoutSec) * time.Second
				targetConn, status, dialErr := ResolveAndDial(sCtx, host, port, timeout, h.cfg.AllowPrivateDest)
				if dialErr != nil {
					h.logger.Printf("[MUX] dial blocked/failed %s:%d (code=0x%02x): %v", host, port, status, dialErr)
					_ = sendOpenReply(st.id, status, dialErr.Error())
					return
				}
				if tcpConn, ok := targetConn.(*net.TCPConn); ok {
					_ = tcpConn.SetNoDelay(true)
				}
				st.setConn(targetConn)

				if err := sendOpenReply(st.id, 0x00, ""); err != nil {
					sessionCancel()
					return
				}

				h.activeStreams.Add(1)
				defer h.activeStreams.Add(-1)

				var pumpWG sync.WaitGroup
				pumpWG.Add(2)

				// Client -> Remote TCP
				go func() {
					defer pumpWG.Done()
					for {
						select {
						case <-sCtx.Done():
							return
						case chunk, ok := <-st.toRemote:
							if !ok {
								if tcpConn, ok := targetConn.(*net.TCPConn); ok {
									_ = tcpConn.CloseWrite()
								}
								return
							}
							if len(chunk) > 0 {
								if _, wErr := targetConn.Write(chunk); wErr != nil {
									_ = sendMuxFrame(st.id, muxFrameReset, nil)
									st.abort()
									return
								}
							}
						}
					}
				}()

				// Remote TCP -> Client WS (paced by per-stream 4 MiB credit window)
				go func() {
					defer pumpWG.Done()
					buf := make([]byte, 64*1024)
					for {
						if !st.waitAndConsumeWindow(sCtx, 0) {
							return
						}
						n, rErr := targetConn.Read(buf)
						if n > 0 {
							st.winMu.Lock()
							st.sendWindow -= int64(n)
							st.winMu.Unlock()
							if wErr := sendMuxFrame(st.id, muxFrameData, buf[:n]); wErr != nil {
								sessionCancel()
								return
							}
						}
						if rErr != nil {
							if errors.Is(rErr, io.EOF) {
								_ = sendMuxFrame(st.id, muxFrameEOF, nil)
							} else {
								_ = sendMuxFrame(st.id, muxFrameReset, nil)
							}
							return
						}
					}
				}()

				pumpWG.Wait()
			}(st, host, port, sCtx)

		case muxFrameData:
			streamsMu.Lock()
			st := streams[streamID]
			streamsMu.Unlock()
			if st == nil || len(payload) == 0 {
				continue
			}
			chunk := make([]byte, len(payload))
			copy(chunk, payload)
			if !st.enqueue(sessionCtx, chunk) {
				st.abort()
				removeStream(streamID)
				_ = sendMuxFrame(streamID, muxFrameReset, nil)
			}

		case muxFrameEOF:
			streamsMu.Lock()
			st := streams[streamID]
			streamsMu.Unlock()
			if st != nil {
				st.closeInput()
			}

		case muxFrameReset:
			streamsMu.Lock()
			st := streams[streamID]
			delete(streams, streamID)
			streamsMu.Unlock()
			if st != nil {
				st.abort()
			}

		case muxFrameWindow:
			if len(payload) < 4 {
				continue
			}
			delta := int64(binary.BigEndian.Uint32(payload[0:4]))
			streamsMu.Lock()
			st := streams[streamID]
			streamsMu.Unlock()
			if st != nil {
				st.addSendWindow(delta)
			}
		}
	}
}
