# Project State & AI Session Handoff (`PROJECT_STATE.md`)

> **Read this first** in new AI sessions alongside [../../AGENTS.md](../../AGENTS.md). Keep under 120 lines and update after completing tasks.

## 1. Current Milestone: `v1.0.1` Pixel 6 Multi-Process & Android 15 Insets Fix

| Component | Path | Status | Verification |
| :--- | :--- | :--- | :--- |
| **Wire Protocol Spec** | `docs/ai/PROTOCOL_SPEC.md` | Done | Shared deterministic hex vectors verified in Go & mirrored in Kotlin JUnit tests |
| **Windows Relay Server & Service** | `windows-server/` (`dist/gecko-relay.exe`) | Done | `go vet`, `GOOS=windows go vet`, `go test -race ./...`, cross-compiled `windows/amd64` `.exe` (`1d306dc9...`) |
| **Android Tunnel & Loopback SOCKS5** | `android-app/relay/` | Done | `WssAeadTunnelClient`, `AeadFrameCodec`, `LoopbackSocks5Server`, `AeadFrameCodecTest` written |
| **Hardened GeckoView Browser App** | `android-app/app/` | Done | Fail-closed boot sequencer, `0600` YAML prefs, `proxy-guard` WebExtension (`node --check` passed), URL + multi-header UI, live status pill, leak audit dialog |
| **AI Progressive-Disclosure Docs** | `AGENTS.md`, `CLAUDE.md`, `.agents/skills/*` | Done | Hierarchical rules + zero-token on-demand skills (`build-and-verify`, `leak-audit`) |

## 2. Key Architectural Decisions Locked In
- **Zero Port-Forwarding Transport:** Outer `wss://` (compatible with **Pangolin / Traefik + Newt** and **Cloudflare Zero Trust Tunnel**) + inner **HKDF-SHA256 + AES-256-GCM** per-frame encryption so edge TLS terminators never see target domains or payloads.
- **Flexible Edge Token Headers:** Native `OkHttpClient` attaches arbitrary user-configured headers (`P-Access-Token`, `CF-Access-Client-Id` / `Secret`, `Authorization`, etc.) on WebSocket HTTP Upgrade requests, stored in Android `EncryptedSharedPreferences`.
- **Dual-Layer GeckoView Enforcement:**
  1. `GeckoRuntimeSettings.Builder().configFilePath(yamlAbsolutePath)` sets 33 hardened `prefs` (remote SOCKS5 DNS, `failover_direct=false`, `trr.mode=5`, `http3.enabled=false`, `peerconnection.enabled=false`, captive-portal/telemetry disabled) + `proguard-rules.pro` keeps `org.yaml.snakeyaml.**`.
  2. Built-in `proxy-guard@geckohardened.internal` WebExtension blocks startup race requests, blocks `localhost`/LAN SSRF from web content, and injects per-boot random RFC 1929 SOCKS5 credentials so other Android apps sharing `127.0.0.1` cannot hijack the relay.
- **Non-Gecko Escape Locks:** External Android schemes (`intent://`, `market://`, `mailto:`, `tel:`) denied in `NavigationDelegate`; external downloads streamed from GeckoView's proxied `WebResponse.body` rather than Android's unproxied `DownloadManager`.

## 3. GitHub Repository & Automated Releases
- **Repository:** `https://github.com/f021930c/gecko-hardened-browser` (Private)
- **Automated Downloads (`.github/workflows/release.yml`):** Every push to `main` or `v*` tag runs Go race-detector tests + cross-compiles `gecko-relay-windows-x64.exe`, runs Kotlin JUnit protocol/YAML tests + builds signed `GeckoHardened-android.apk` (GeckoView `135.0.20250216192613`, JDK 17, Gradle 8.10.2), and publishes both binaries + `SHA256SUMS.txt` to GitHub Releases.
- **Potential Future Enhancements (On User Request Only):**
  - Multiplex multiple TCP streams over a small pool of persistent `/ws/tunnel` WebSockets (`yamux`/stream-ID framing) to reduce HTTP Upgrade RTT on heavy pages.
  - Multi-tab management UI or QR-code import from `gecko-relay.exe show-config` into the Android settings dialog.
