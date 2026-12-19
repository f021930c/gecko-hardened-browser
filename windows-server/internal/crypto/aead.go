package crypto

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"math"
	"strconv"
	"sync"
)

const (
	SaltSize       = 32
	KeySize        = 32
	NonceSize      = 12
	SeqHeaderSize  = 8
	InfoClientToSv = "gecko-relay-v1-c2s"
	InfoSvToClient = "gecko-relay-v1-s2c"
	MaxSkewSeconds = 300
)

// ComputeUpgradeHMAC computes lowercase hex HMAC-SHA256(psk, "METHOD\nPATH\nTS\nNONCE").
func ComputeUpgradeHMAC(psk []byte, method, path, timestamp, nonceHex string) string {
	mac := hmac.New(sha256.New, psk)
	mac.Write([]byte(method))
	mac.Write([]byte("\n"))
	mac.Write([]byte(path))
	mac.Write([]byte("\n"))
	mac.Write([]byte(timestamp))
	mac.Write([]byte("\n"))
	mac.Write([]byte(nonceHex))
	return hex.EncodeToString(mac.Sum(nil))
}

// VerifyUpgradeHeaders verifies X-Relay-Timestamp, X-Relay-Nonce, and X-Relay-Auth.
func VerifyUpgradeHeaders(psk []byte, method, path, timestamp, nonceHex, authHex string, nowUnix int64) error {
	if timestamp == "" || nonceHex == "" || authHex == "" {
		return errors.New("missing X-Relay-* authentication headers")
	}
	nonceBytes, err := hex.DecodeString(nonceHex)
	if err != nil || len(nonceBytes) < 16 {
		return errors.New("invalid X-Relay-Nonce")
	}
	ts, err := strconv.ParseInt(timestamp, 10, 64)
	if err != nil {
		return errors.New("invalid X-Relay-Timestamp")
	}
	diff := nowUnix - ts
	if diff < 0 {
		diff = -diff
	}
	if diff > MaxSkewSeconds {
		return fmt.Errorf("timestamp skew %ds exceeds %ds limit", diff, MaxSkewSeconds)
	}
	expectedHex := ComputeUpgradeHMAC(psk, method, path, timestamp, nonceHex)
	expectedBytes, _ := hex.DecodeString(expectedHex)
	providedBytes, err := hex.DecodeString(authHex)
	if err != nil || !hmac.Equal(expectedBytes, providedBytes) {
		return errors.New("invalid X-Relay-Auth HMAC signature")
	}
	return nil
}

// HKDFSHA256 implements RFC 5869 Extract + Expand for a 32-byte output key.
func HKDFSHA256(ikm, salt []byte, info string) []byte {
	extract := hmac.New(sha256.New, salt)
	extract.Write(ikm)
	prk := extract.Sum(nil)

	expand := hmac.New(sha256.New, prk)
	expand.Write([]byte(info))
	expand.Write([]byte{0x01})
	return expand.Sum(nil)[:KeySize]
}

// DeriveSessionKeys derives directional (c2sKey, s2cKey) from psk, clientSalt, and serverSalt.
func DeriveSessionKeys(psk, clientSalt, serverSalt []byte) (c2sKey, s2cKey []byte, err error) {
	if len(psk) != KeySize || len(clientSalt) != SaltSize || len(serverSalt) != SaltSize {
		return nil, nil, errors.New("invalid key or salt length")
	}
	combinedSalt := make([]byte, SaltSize*2)
	copy(combinedSalt[:SaltSize], clientSalt)
	copy(combinedSalt[SaltSize:], serverSalt)
	c2sKey = HKDFSHA256(psk, combinedSalt, InfoClientToSv)
	s2cKey = HKDFSHA256(psk, combinedSalt, InfoSvToClient)
	return c2sKey, s2cKey, nil
}

// FrameCipher manages directional monotonic AES-256-GCM sealing or opening.
type FrameCipher struct {
	mu   sync.Mutex
	aead cipher.AEAD
	seq  uint64
}

func NewFrameCipher(key []byte) (*FrameCipher, error) {
	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	aead, err := cipher.NewGCM(block)
	if err != nil {
		return nil, err
	}
	return &FrameCipher{aead: aead, seq: 0}, nil
}

// Seal encrypts plaintext into [8-byte seq BE][AES-256-GCM ciphertext+tag].
func (fc *FrameCipher) Seal(plaintext []byte) ([]byte, error) {
	fc.mu.Lock()
	defer fc.mu.Unlock()
	if fc.seq == math.MaxUint64 {
		return nil, errors.New("sequence number exhausted")
	}
	seq := fc.seq
	fc.seq++

	var nonce [NonceSize]byte
	var aad [SeqHeaderSize]byte
	binary.BigEndian.PutUint64(nonce[4:], seq)
	binary.BigEndian.PutUint64(aad[:], seq)

	out := make([]byte, SeqHeaderSize, SeqHeaderSize+len(plaintext)+fc.aead.Overhead())
	copy(out, aad[:])
	return fc.aead.Seal(out, nonce[:], plaintext, aad[:]), nil
}

// Open verifies the monotonic sequence header and decrypts the AES-256-GCM frame.
func (fc *FrameCipher) Open(frame []byte) ([]byte, error) {
	fc.mu.Lock()
	defer fc.mu.Unlock()
	if len(frame) < SeqHeaderSize+fc.aead.Overhead() {
		return nil, errors.New("encrypted frame too short")
	}
	gotSeq := binary.BigEndian.Uint64(frame[:SeqHeaderSize])
	if gotSeq != fc.seq {
		return nil, fmt.Errorf("unexpected frame sequence: got %d, want %d", gotSeq, fc.seq)
	}
	fc.seq++

	var nonce [NonceSize]byte
	copy(nonce[4:], frame[:SeqHeaderSize])
	aad := frame[:SeqHeaderSize]
	plaintext, err := fc.aead.Open(nil, nonce[:], frame[SeqHeaderSize:], aad)
	if err != nil {
		return nil, fmt.Errorf("AES-256-GCM auth failed: %w", err)
	}
	return plaintext, nil
}
