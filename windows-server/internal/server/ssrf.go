package server

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"strconv"
	"strings"
	"sync"
	"time"
)

var cgnatPrefix = netip.MustParsePrefix("100.64.0.0/10")

const (
	dnsCacheTTL        = 45 * time.Second
	dnsCacheMaxEntries = 1024
)

type dnsCacheEntry struct {
	ips       []net.IP
	expiresAt time.Time
}

type hostDNSCache struct {
	mu      sync.RWMutex
	entries map[string]dnsCacheEntry
}

var globalDNSCache = &hostDNSCache{
	entries: make(map[string]dnsCacheEntry),
}

func (c *hostDNSCache) get(host string) ([]net.IP, bool) {
	now := time.Now()
	c.mu.RLock()
	entry, ok := c.entries[host]
	c.mu.RUnlock()
	if !ok || now.After(entry.expiresAt) {
		return nil, false
	}
	return entry.ips, true
}

func (c *hostDNSCache) set(host string, ips []net.IP) {
	now := time.Now()
	copied := make([]net.IP, len(ips))
	copy(copied, ips)

	c.mu.Lock()
	if len(c.entries) >= dnsCacheMaxEntries {
		for k, v := range c.entries {
			if now.After(v.expiresAt) {
				delete(c.entries, k)
			}
		}
		if len(c.entries) >= dnsCacheMaxEntries {
			c.entries = make(map[string]dnsCacheEntry)
		}
	}
	c.entries[host] = dnsCacheEntry{
		ips:       copied,
		expiresAt: now.Add(dnsCacheTTL),
	}
	c.mu.Unlock()
}

func (c *hostDNSCache) evict(host string) {
	c.mu.Lock()
	delete(c.entries, host)
	c.mu.Unlock()
}

// IsBlockedIP returns true if ip is loopback, private RFC1918/ULA, link-local,
// CGNAT (100.64/10, e.g. Tailscale/Pangolin Newt internal subnets), multicast, or unspecified.
func IsBlockedIP(ip net.IP) bool {
	addr, ok := netip.AddrFromSlice(ip)
	if !ok {
		return true
	}
	addr = addr.Unmap()
	if !addr.IsValid() ||
		addr.IsUnspecified() ||
		addr.IsLoopback() ||
		addr.IsPrivate() ||
		addr.IsLinkLocalUnicast() ||
		addr.IsLinkLocalMulticast() ||
		addr.IsMulticast() {
		return true
	}
	if addr.Is4() && cgnatPrefix.Contains(addr) {
		return true
	}
	return false
}

// ResolveAndDial resolves host on the relay server (with a 45s DNS cache) and refuses
// to dial any local/LAN IP unless allowPrivate is explicitly enabled in config.json.
func ResolveAndDial(ctx context.Context, host string, port uint16, timeout time.Duration, allowPrivate bool) (net.Conn, uint8, error) {
	trimmed := strings.TrimSpace(host)
	if trimmed == "" {
		return nil, 0x04, errors.New("empty target host")
	}
	if !allowPrivate && strings.EqualFold(trimmed, "localhost") {
		return nil, 0x02, errors.New("loopback hostname blocked by SSRF guard")
	}

	// Fast path for IP literals (still checked by SSRF policy below)
	if literalIP := net.ParseIP(trimmed); literalIP != nil {
		return dialCheckedIPs(ctx, trimmed, port, timeout, allowPrivate, []net.IP{literalIP})
	}

	cacheKey := strings.ToLower(trimmed)
	if cachedIPs, ok := globalDNSCache.get(cacheKey); ok {
		conn, status, err := dialCheckedIPs(ctx, trimmed, port, timeout, allowPrivate, cachedIPs)
		if err == nil || status == 0x02 {
			return conn, status, err
		}
		// Cached IP failed to connect (e.g. CDN IP rotated mid-TTL); evict and retry fresh lookup
		globalDNSCache.evict(cacheKey)
	}

	resolveCtx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()

	ips, err := net.DefaultResolver.LookupIP(resolveCtx, "ip", trimmed)
	if err != nil || len(ips) == 0 {
		return nil, 0x04, fmt.Errorf("DNS lookup failed for %s: %w", trimmed, err)
	}
	globalDNSCache.set(cacheKey, ips)

	return dialCheckedIPs(ctx, trimmed, port, timeout, allowPrivate, ips)
}

func dialCheckedIPs(ctx context.Context, host string, port uint16, timeout time.Duration, allowPrivate bool, ips []net.IP) (net.Conn, uint8, error) {
	allowedIPs := make([]net.IP, 0, len(ips))
	for _, ip := range ips {
		if !allowPrivate && IsBlockedIP(ip) {
			return nil, 0x02, fmt.Errorf("resolved IP %s for %s blocked by SSRF policy", ip.String(), host)
		}
		allowedIPs = append(allowedIPs, ip)
	}

	dialer := &net.Dialer{Timeout: timeout, KeepAlive: 30 * time.Second}
	var lastErr error
	for _, ip := range allowedIPs {
		target := net.JoinHostPort(ip.String(), strconv.Itoa(int(port)))
		conn, dErr := dialer.DialContext(ctx, "tcp", target)
		if dErr == nil {
			if tcpConn, ok := conn.(*net.TCPConn); ok {
				_ = tcpConn.SetNoDelay(true)
				_ = tcpConn.SetReadBuffer(1 << 20)
				_ = tcpConn.SetWriteBuffer(1 << 20)
			}
			return conn, 0x00, nil
		}
		lastErr = dErr
	}
	return nil, 0x01, fmt.Errorf("dial failed for %s:%d: %w", host, port, lastErr)
}
