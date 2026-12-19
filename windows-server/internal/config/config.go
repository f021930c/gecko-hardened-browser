package config

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
)

// Config holds the runtime settings for gecko-relay.exe.
type Config struct {
	ListenAddr       string `json:"listen_addr"`
	RelayPSK         string `json:"relay_psk"`
	DialTimeoutSec   int    `json:"dial_timeout_sec"`
	AllowPrivateDest bool   `json:"allow_private_dest"`
	LogFile          string `json:"log_file"`
}

// DefaultPath returns config.json placed right next to gecko-relay.exe.
func DefaultPath() (string, error) {
	exe, err := os.Executable()
	if err != nil {
		return "config.json", nil
	}
	return filepath.Join(filepath.Dir(exe), "config.json"), nil
}

// LoadOrInit loads config.json from path, or creates a secure default config
// with a fresh 256-bit RelayPSK if the file does not exist yet.
func LoadOrInit(path string) (*Config, bool, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		if !errors.Is(err, os.ErrNotExist) {
			return nil, false, fmt.Errorf("read config %s: %w", path, err)
		}
		pskBytes := make([]byte, 32)
		if _, rErr := rand.Read(pskBytes); rErr != nil {
			return nil, false, fmt.Errorf("generate random PSK: %w", rErr)
		}
		cfg := &Config{
			ListenAddr:       "127.0.0.1:8787",
			RelayPSK:         hex.EncodeToString(pskBytes),
			DialTimeoutSec:   15,
			AllowPrivateDest: false,
			LogFile:          "gecko-relay.log",
		}
		raw, mErr := json.MarshalIndent(cfg, "", "  ")
		if mErr != nil {
			return nil, false, mErr
		}
		if wErr := os.WriteFile(path, append(raw, '\n'), 0o600); wErr != nil {
			return nil, false, fmt.Errorf("write initial config %s: %w", path, wErr)
		}
		return cfg, true, nil
	}

	var cfg Config
	if err := json.Unmarshal(data, &cfg); err != nil {
		return nil, false, fmt.Errorf("parse config %s: %w", path, err)
	}
	if cfg.ListenAddr == "" {
		cfg.ListenAddr = "127.0.0.1:8787"
	}
	if cfg.DialTimeoutSec <= 0 {
		cfg.DialTimeoutSec = 15
	}
	if _, err := cfg.PSKBytes(); err != nil {
		return nil, false, err
	}
	return &cfg, false, nil
}

// PSKBytes validates and decodes the 64-hex-character (32-byte) RelayPSK.
func (c *Config) PSKBytes() ([]byte, error) {
	b, err := hex.DecodeString(c.RelayPSK)
	if err != nil || len(b) != 32 {
		return nil, errors.New("relay_psk must be a 64-character hex string (32 bytes / 256 bits)")
	}
	return b, nil
}
