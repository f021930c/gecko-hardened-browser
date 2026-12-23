# Relay Server Rules (`windows-server/AGENTS.md`)

Scoped instructions for `windows-server/` (Windows `.exe`, Linux `amd64`/`arm64`, and Multi-Arch Docker).

## Key Constraints
1. **Cross-Platform Compilation:** Keep Windows-only `golang.org/x/sys/windows/svc` calls isolated inside `*_windows.go` (with `*_linux.go` / `*_other.go` stubs) so `go test -race ./...` runs natively on macOS/Linux alongside cross-OS `go vet` and `go build`.
2. **Local-Only Default Bind:** Default `listen_addr` in `config.json` must remain `127.0.0.1:8787` (designed to sit behind local `cloudflared` or Pangolin `newt`, never exposed directly on `0.0.0.0` unless the user explicitly edits `config.json`).
3. **SSRF Protection + 45s DNS Cache (`internal/server/ssrf.go`):** `ResolveAndDial` caches DNS lookups for 45s (capped at 1024 entries, evicts & retries on dial failure) and **must** run `IsBlockedIP` on every IP (cached or fresh) to block loopback (`127/8`, `::1`), RFC 1918 (`10/8`, `172.16/12`, `192.168/16`), link-local/metadata (`169.254/16`, `fe80::/10`), CGNAT (`100.64/10`), ULA (`fc00::/7`), and unspecified/multicast IPs.
4. **Protocol Sync & `/ws/mux` Streaming (`internal/server/mux.go`, `internal/ws/ws.go`):**
   - Follow [../docs/ai/PROTOCOL_SPEC.md](../docs/ai/PROTOCOL_SPEC.md) verbatim for `X-Relay-*` HMAC headers, 32-byte salt exchange, HKDF labels (`gecko-relay-v1-c2s` / `gecko-relay-v1-s2c`), `[8B seq][AES-256-GCM]` frames, and `/ws/mux` frame types (`0x00`–`0x06`).
   - Always keep `sendCipher.Seal(...)` + `conn.WriteBinary(...)` under the same `sendMu` lock on `/ws/mux` so AEAD sequence numbers hit the wire in order.
   - Keep `ws.Conn.writeFrame` coalesced into a single `c.raw.Write(...)` with `TCP_NODELAY`, and keep `conn.SetReadIdleTimeout(90s)` refreshed on every incoming frame (including RFC 6455 Ping/Pong) so download-only video streams never time out.
   - Keep `/ws/mux` 4 MiB per-stream `WINDOW_UPDATE` (`0x06`) flow control active so fast CDN downloads never overflow client receive buffers.
   - Keep `/ws/tunnel` intact for backward compatibility with older clients.
5. **Seamless Upgrades (`service_windows.go`, `service_linux.go`):** Installing a new binary must: disarm recovery + stop old `GeckoRelayService`, terminate lingering `gecko-relay*.exe` (Toolhelp32), replace `C:\ProgramData\GeckoRelay\gecko-relay.exe` (rename-to-`.old` fallback), keep existing `config.json` PSK, and `UpdateConfig` from `s.Config()` with `ServiceType = SERVICE_WIN32_OWN_PROCESS` + `BinaryPathName` (else delete & recreate). Never pass a zero-valued `mgr.Config` to `UpdateConfig` (causes `ERROR_INVALID_PARAMETER`).
6. **Version Bump:** Update `ServerVersion` in `internal/server/handler.go` for every release.
