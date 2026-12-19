package crypto

import (
	"bytes"
	"encoding/hex"
	"testing"
)

func TestDeterministicProtocolVectors(t *testing.T) {
	psk, _ := hex.DecodeString("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f")
	clientSalt := bytes.Repeat([]byte{0xAA}, SaltSize)
	serverSalt := bytes.Repeat([]byte{0x55}, SaltSize)

	hmacHex := ComputeUpgradeHMAC(psk, "GET", "/ws/status", "1734633000", "0123456789abcdef0123456789abcdef")
	t.Logf("VECTOR_UPGRADE_HMAC=%s", hmacHex)

	if err := VerifyUpgradeHeaders(psk, "GET", "/ws/status", "1734633000", "0123456789abcdef0123456789abcdef", hmacHex, 1734633050); err != nil {
		t.Fatalf("VerifyUpgradeHeaders failed: %v", err)
	}
	if err := VerifyUpgradeHeaders(psk, "GET", "/ws/status", "1734633000", "0123456789abcdef0123456789abcdef", hmacHex, 1734633999); err == nil {
		t.Fatal("expected skew rejection")
	}

	c2s, s2c, err := DeriveSessionKeys(psk, clientSalt, serverSalt)
	if err != nil {
		t.Fatalf("DeriveSessionKeys: %v", err)
	}
	if bytes.Equal(c2s, s2c) {
		t.Fatal("c2s and s2c keys must differ")
	}
	t.Logf("VECTOR_C2S_KEY=%s", hex.EncodeToString(c2s))
	t.Logf("VECTOR_S2C_KEY=%s", hex.EncodeToString(s2c))

	sealC2S, err := NewFrameCipher(c2s)
	if err != nil {
		t.Fatal(err)
	}
	openC2S, err := NewFrameCipher(c2s)
	if err != nil {
		t.Fatal(err)
	}

	f0, err := sealC2S.Seal([]byte("hello-gecko-0"))
	if err != nil {
		t.Fatal(err)
	}
	f1, err := sealC2S.Seal([]byte("hello-gecko-1"))
	if err != nil {
		t.Fatal(err)
	}
	t.Logf("VECTOR_FRAME0=%s", hex.EncodeToString(f0))
	t.Logf("VECTOR_FRAME1=%s", hex.EncodeToString(f1))

	// Out-of-order frame must fail immediately
	if _, err := openC2S.Open(f1); err == nil {
		t.Fatal("expected out-of-order sequence error")
	}

	// Fresh receiver opens f0 then f1 cleanly
	openC2S2, _ := NewFrameCipher(c2s)
	p0, err := openC2S2.Open(f0)
	if err != nil || string(p0) != "hello-gecko-0" {
		t.Fatalf("open f0 failed: %v %q", err, string(p0))
	}
	p1, err := openC2S2.Open(f1)
	if err != nil || string(p1) != "hello-gecko-1" {
		t.Fatalf("open f1 failed: %v %q", err, string(p1))
	}
}
