# Windows Relay Server Rules (`windows-server/AGENTS.md`)

Scoped instructions for `windows-server/`.

## Key Constraints
1. **Cross-Platform Compilation:** Keep Windows-only `golang.org/x/sys/windows/svc` calls isolated inside `*_windows.go` (with a tiny `*_other.go` stub) so `go test ./...` and local macOS/Linux integration runs compile natively alongside `GOOS=windows GOARCH=amd64 go build`.
2. **Local-Only Default Bind:** Default `listen_addr` in `config.json` must remain `127.0.0.1:8787` (designed to sit behind local `cloudflared` or Pangolin `newt`, never exposed directly on `0.0.0.0` unless the user explicitly edits `config.json`).
3. **SSRF Protection on Windows Host:** Before dialing any target resolved via `net.DefaultResolver`, verify every resolved IP against `internal/server/ssrf.go` (`IsBlockedIP`): block loopback (`127.0.0.0/8`, `::1`), RFC 1918 private LAN (`10/8`, `172.16/12`, `192.168/16`), link-local/cloud metadata (`169.254/16`, `fe80::/10`), Carrier-Grade NAT (`100.64/10`), unique-local IPv6 (`fc00::/7`), and unspecified/multicast IPs so malicious web pages in GeckoView cannot scan the Windows PC's local LAN or services.
4. **Protocol Sync:** Follow [../docs/ai/PROTOCOL_SPEC.md](../docs/ai/PROTOCOL_SPEC.md) verbatim for `X-Relay-*` HMAC headers, 32-byte salt exchange, HKDF labels (`gecko-relay-v1-c2s` / `gecko-relay-v1-s2c`), and `[8B seq][AES-256-GCM]` frames.
5. **Seamless Upgrades (`service_windows.go`, `service_linux.go`):** Installing a new binary must: disarm recovery + stop old `GeckoRelayService`, terminate lingering `gecko-relay*.exe` (Toolhelp32), replace `C:\ProgramData\GeckoRelay\gecko-relay.exe` (rename-to-`.old` fallback), keep existing `config.json` PSK, and `UpdateConfig` from `s.Config()` with `ServiceType = SERVICE_WIN32_OWN_PROCESS` + `BinaryPathName` (else delete & recreate). Never pass a zero-valued `mgr.Config` to `UpdateConfig` (causes "The parameter is incorrect").
6. **Version Bump:** Update `ServerVersion` in `internal/server/handler.go` for every release.
