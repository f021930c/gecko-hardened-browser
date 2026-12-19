package server

import (
	"context"
	"io"
	"net/http"
	"strings"
	"sync"
	"time"
)

// ExitIPTracker caches the Windows machine's public exit IP so /ws/status
// can display it in the Android connection pill without blocking handshakes.
type ExitIPTracker struct {
	mu      sync.RWMutex
	exitIP  string
	updated time.Time
}

func NewExitIPTracker() *ExitIPTracker {
	t := &ExitIPTracker{exitIP: "detecting..."}
	go t.refreshLoop()
	return t
}

func (t *ExitIPTracker) Current() string {
	t.mu.RLock()
	defer t.mu.RUnlock()
	return t.exitIP
}

func (t *ExitIPTracker) refreshLoop() {
	t.refreshOnce()
	ticker := time.NewTicker(5 * time.Minute)
	defer ticker.Stop()
	for range ticker.C {
		t.refreshOnce()
	}
}

func (t *ExitIPTracker) refreshOnce() {
	endpoints := []string{
		"https://api.ipify.org",
		"https://icanhazip.com",
	}
	client := &http.Client{Timeout: 5 * time.Second}
	for _, url := range endpoints {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
		if err != nil {
			cancel()
			continue
		}
		resp, err := client.Do(req)
		if err != nil {
			cancel()
			continue
		}
		body, rErr := io.ReadAll(io.LimitReader(resp.Body, 64))
		_ = resp.Body.Close()
		cancel()
		if rErr == nil && resp.StatusCode == http.StatusOK {
			ip := strings.TrimSpace(string(body))
			if ip != "" {
				t.mu.Lock()
				t.exitIP = ip
				t.updated = time.Now()
				t.mu.Unlock()
				return
			}
		}
	}
}
