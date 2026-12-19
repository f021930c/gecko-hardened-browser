package server

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"strconv"
	"strings"
	"time"
)

var cgnatPrefix = netip.MustParsePrefix("100.64.0.0/10")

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

// ResolveAndDial resolves host on the Windows server and refuses to dial any local/LAN IP
// unless allowPrivate is explicitly enabled in config.json.
func ResolveAndDial(ctx context.Context, host string, port uint16, timeout time.Duration, allowPrivate bool) (net.Conn, uint8, error) {
	trimmed := strings.TrimSpace(host)
	if trimmed == "" {
		return nil, 0x04, errors.New("empty target host")
	}
	if !allowPrivate && strings.EqualFold(trimmed, "localhost") {
		return nil, 0x02, errors.New("loopback hostname blocked by SSRF guard")
	}

	resolveCtx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()

	ips, err := net.DefaultResolver.LookupIP(resolveCtx, "ip", trimmed)
	if err != nil || len(ips) == 0 {
		return nil, 0x04, fmt.Errorf("DNS lookup failed for %s: %w", trimmed, err)
	}

	allowedIPs := make([]net.IP, 0, len(ips))
	for _, ip := range ips {
		if !allowPrivate && IsBlockedIP(ip) {
			return nil, 0x02, fmt.Errorf("resolved IP %s for %s blocked by SSRF policy", ip.String(), trimmed)
		}
		allowedIPs = append(allowedIPs, ip)
	}

	dialer := &net.Dialer{Timeout: timeout, KeepAlive: 30 * time.Second}
	var lastErr error
	for _, ip := range allowedIPs {
		target := net.JoinHostPort(ip.String(), strconv.Itoa(int(port)))
		conn, dErr := dialer.DialContext(ctx, "tcp", target)
		if dErr == nil {
			return conn, 0x00, nil
		}
		lastErr = dErr
	}
	return nil, 0x01, fmt.Errorf("dial failed for %s:%d: %w", trimmed, port, lastErr)
}
