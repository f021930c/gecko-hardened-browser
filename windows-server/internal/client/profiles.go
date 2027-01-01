package client

import (
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
)

type EdgeHeader struct {
	Name  string `json:"name"`
	Value string `json:"value"`
}

type TunnelProfile struct {
	ID          string       `json:"id"`
	Name        string       `json:"name"`
	ServerURL   string       `json:"server_url"`
	RelayPSK    string       `json:"relay_psk"`
	EdgeHeaders []EdgeHeader `json:"edge_headers,omitempty"`
}

func (p TunnelProfile) IsComplete() bool {
	if strings.TrimSpace(p.ServerURL) == "" {
		return false
	}
	b, err := hex.DecodeString(strings.TrimSpace(p.RelayPSK))
	return err == nil && len(b) == 32
}

func (p TunnelProfile) PSKBytes() ([]byte, error) {
	b, err := hex.DecodeString(strings.TrimSpace(p.RelayPSK))
	if err != nil || len(b) != 32 {
		return nil, errors.New("relay_psk must be 64 hex characters (32 bytes)")
	}
	return b, nil
}

func (p TunnelProfile) BuildWSURL(endpointPath string) (wsURL string, exactPath string, err error) {
	raw := strings.TrimSpace(p.ServerURL)
	if !strings.Contains(raw, "://") {
		raw = "https://" + raw
	}
	u, err := url.Parse(raw)
	if err != nil {
		return "", "", err
	}
	switch strings.ToLower(u.Scheme) {
	case "https", "wss":
		u.Scheme = "wss"
	case "http", "ws":
		host := strings.ToLower(u.Hostname())
		if host != "127.0.0.1" && host != "localhost" && host != "::1" {
			return "", "", errors.New("insecure http:// tunnel URL only allowed for loopback tests; use https://")
		}
		u.Scheme = "ws"
	default:
		return "", "", errors.New("unsupported URL scheme: " + u.Scheme)
	}
	basePath := strings.TrimRight(u.Path, "/")
	u.Path = basePath + endpointPath
	u.RawPath = ""
	u.RawQuery = ""
	u.Fragment = ""
	exact := u.EscapedPath()
	if exact == "" {
		exact = endpointPath
	}
	return u.String(), exact, nil
}

type ProfileStoreState struct {
	ActiveID string          `json:"active_id"`
	Profiles []TunnelProfile `json:"profiles"`
}

func (s ProfileStoreState) ActiveProfile() *TunnelProfile {
	for i := range s.Profiles {
		if s.Profiles[i].ID == s.ActiveID {
			cp := s.Profiles[i]
			return &cp
		}
	}
	if len(s.Profiles) > 0 {
		cp := s.Profiles[0]
		return &cp
	}
	return nil
}

type ProfileStore struct {
	mu   sync.Mutex
	path string
}

func DefaultConfigDir() string {
	dir, err := os.UserConfigDir()
	if err != nil || dir == "" {
		home, _ := os.UserHomeDir()
		dir = filepath.Join(home, ".config")
	}
	return filepath.Join(dir, "ZeroHop")
}

func NewProfileStore(dir string) *ProfileStore {
	if dir == "" {
		dir = DefaultConfigDir()
	}
	_ = os.MkdirAll(dir, 0o700)
	return &ProfileStore{path: filepath.Join(dir, "profiles.json")}
}

func (s *ProfileStore) Load() ProfileStoreState {
	s.mu.Lock()
	defer s.mu.Unlock()
	b, err := os.ReadFile(s.path)
	if err != nil {
		return ProfileStoreState{}
	}
	var st ProfileStoreState
	if err := json.Unmarshal(b, &st); err != nil {
		return ProfileStoreState{}
	}
	return st
}

func (s *ProfileStore) Save(st ProfileStoreState) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := os.MkdirAll(filepath.Dir(s.path), 0o700); err != nil {
		return err
	}
	b, err := json.MarshalIndent(st, "", "  ")
	if err != nil {
		return err
	}
	return os.WriteFile(s.path, b, 0o600)
}
