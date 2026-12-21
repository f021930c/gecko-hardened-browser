package config

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
)

// Config holds the runtime settings for gecko-relay across Windows, Linux, and Docker.
type Config struct {
	ListenAddr             string `json:"listen_addr"`
	RelayPSK               string `json:"relay_psk"`
	DialTimeoutSec         int    `json:"dial_timeout_sec"`
	AllowPrivateDest       bool   `json:"allow_private_dest"`
	LogDir                 string `json:"log_dir"`
	LogRetentionDays       int    `json:"log_retention_days"`
	ImportantRetentionDays int    `json:"important_retention_days"`
	Timezone               string `json:"timezone,omitempty"`
}

// DefaultPath returns config.json placed right next to the gecko-relay binary (or GECKO_RELAY_CONFIG env).
func DefaultPath() (string, error) {
	if envPath := strings.TrimSpace(os.Getenv("GECKO_RELAY_CONFIG")); envPath != "" {
		return envPath, nil
	}
	exe, err := os.Executable()
	if err != nil {
		return "config.json", nil
	}
	return filepath.Join(filepath.Dir(exe), "config.json"), nil
}

// LoadOrInit loads config.json from path, or creates a secure default config
// with a fresh 256-bit RelayPSK (honoring RELAY_PSK / LISTEN_ADDR / RELAY_TIMEZONE env overrides for Docker).
func LoadOrInit(path string) (*Config, bool, error) {
	data, err := os.ReadFile(path)
	created := false
	var cfg Config

	if err != nil {
		if !errors.Is(err, os.ErrNotExist) {
			return nil, false, fmt.Errorf("read config %s: %w", path, err)
		}
		pskHex := strings.TrimSpace(os.Getenv("RELAY_PSK"))
		if pskHex == "" {
			pskBytes := make([]byte, 32)
			if _, rErr := rand.Read(pskBytes); rErr != nil {
				return nil, false, fmt.Errorf("generate random PSK: %w", rErr)
			}
			pskHex = hex.EncodeToString(pskBytes)
		}
		listenAddr := strings.TrimSpace(os.Getenv("LISTEN_ADDR"))
		if listenAddr == "" {
			listenAddr = "127.0.0.1:8787"
		}
		cfg = Config{
			ListenAddr:             listenAddr,
			RelayPSK:               pskHex,
			DialTimeoutSec:         15,
			AllowPrivateDest:       false,
			LogDir:                 "logs",
			LogRetentionDays:       30,
			ImportantRetentionDays: 180,
			Timezone:               strings.TrimSpace(os.Getenv("RELAY_TIMEZONE")),
		}
		if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
			return nil, false, err
		}
		raw, mErr := json.MarshalIndent(&cfg, "", "  ")
		if mErr != nil {
			return nil, false, mErr
		}
		if wErr := os.WriteFile(path, append(raw, '\n'), 0o600); wErr != nil {
			return nil, false, fmt.Errorf("write initial config %s: %w", path, wErr)
		}
		created = true
	} else {
		if err := json.Unmarshal(data, &cfg); err != nil {
			return nil, false, fmt.Errorf("parse config %s: %w", path, err)
		}
	}

	// Apply environment variable overrides if provided (useful in Docker Compose)
	if envListen := strings.TrimSpace(os.Getenv("LISTEN_ADDR")); envListen != "" {
		cfg.ListenAddr = envListen
	}
	if envPSK := strings.TrimSpace(os.Getenv("RELAY_PSK")); envPSK != "" {
		cfg.RelayPSK = envPSK
	}
	if envTZ := strings.TrimSpace(os.Getenv("RELAY_TIMEZONE")); envTZ != "" {
		cfg.Timezone = envTZ
	}

	if cfg.ListenAddr == "" {
		cfg.ListenAddr = "127.0.0.1:8787"
	}
	if cfg.DialTimeoutSec <= 0 {
		cfg.DialTimeoutSec = 15
	}
	if cfg.LogDir == "" {
		cfg.LogDir = "logs"
	}
	if cfg.LogRetentionDays <= 0 {
		cfg.LogRetentionDays = 30
	}
	if cfg.ImportantRetentionDays <= 0 {
		cfg.ImportantRetentionDays = 180
	}
	if _, err := cfg.PSKBytes(); err != nil {
		return nil, false, err
	}
	return &cfg, created, nil
}

// PSKBytes validates and decodes the 64-hex-character (32-byte) RelayPSK.
func (c *Config) PSKBytes() ([]byte, error) {
	b, err := hex.DecodeString(strings.TrimSpace(c.RelayPSK))
	if err != nil || len(b) != 32 {
		return nil, errors.New("relay_psk must be a 64-character hex string (32 bytes / 256 bits)")
	}
	return b, nil
}
