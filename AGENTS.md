# GeckoView Hardened Encrypted Browser — AI Router (`AGENTS.md`)

Ultra-lean project index for AI coding agents. **Do not load full codebase files to discover architecture**—use the targeted pointers below to save context tokens.

## 1. System Summary
- **`windows-server/`** (Go -> `gecko-relay.exe`): Dual-mode console app & native Windows Service listening on `127.0.0.1:8787` behind **Pangolin** or **Cloudflare Zero Trust Tunnel** (zero port-forwarding). Terminates authenticated `WSS` (`/ws/status`, `/ws/tunnel`), unwraps inner `AES-256-GCM` frames, enforces LAN/loopback SSRF blocks, and resolves DNS + dials TCP on Windows.
- **`android-app/relay/`** (Kotlin): Loopback `127.0.0.1:0` SOCKS5 listener (per-boot random RFC 1929 auth + `ATYP` DNS-leak canary) bridged over `OkHttp` WebSockets + inner `HKDF-SHA256` / `AES-256-GCM` + dynamic custom edge headers (Pangolin / Cloudflare Service Tokens).
- **`android-app/app/`** (Kotlin + GeckoView): Hardened browser enforcing fail-closed startup (`Relay bind -> 0600 geckoview-config.yaml -> GeckoRuntime.create -> built-in proxy-guard WebExtension -> GeckoSession`), URL/header settings UI, live status pill, and non-Gecko intent/download locks.

## 2. Non-Negotiable Security Invariants
1. **Fail-Closed Always:** Never set `network.proxy.failover_direct` to `true`, never return `{ type: "direct" }` in `proxy-guard`, and never allow `LoopbackSocks5Server` to dial directly when the WSS tunnel is disconnected.
2. **Remote DNS Only:** `network.proxy.socks_remote_dns: true` and `network.trr.mode: 5` (DoH explicitly disabled so DNS resolves exclusively on the Windows exit host).
3. **Wire Parity:** Any change to handshake headers, HKDF info strings, or AEAD framing **must** update [docs/ai/PROTOCOL_SPEC.md](docs/ai/PROTOCOL_SPEC.md), Go `windows-server/internal/crypto`, and Kotlin `android-app/relay` together.
4. **Release R8 Rule:** Never remove `-keep class org.yaml.snakeyaml.** { *; }` from `android-app/app/proguard-rules.pro` (`GeckoRuntime` needs `SnakeYAML` to parse `configFilePath` in release builds).
5. **Cross-App Loopback Auth:** `127.0.0.1` is shared across Android apps; `LoopbackSocks5Server` must always require per-boot ephemeral RFC 1929 credentials pushed to `proxy-guard`.

## 3. Progressive-Disclosure Docs (Read Only What Your Task Needs)
- **Current status, decisions & next tasks:** [docs/ai/PROJECT_STATE.md](docs/ai/PROJECT_STATE.md) *(read first when resuming work; update before ending session)*
- **Byte-level WSS + HKDF + AES-256-GCM wire spec:** [docs/ai/PROTOCOL_SPEC.md](docs/ai/PROTOCOL_SPEC.md)
- **Working in `windows-server/`:** automatically governed by [windows-server/AGENTS.md](windows-server/AGENTS.md)
- **Working in `android-app/`:** automatically governed by [android-app/AGENTS.md](android-app/AGENTS.md)
- **On-demand runbooks (`.agents/skills/`):**
  - `build-and-verify`: Cross-compile `gecko-relay.exe`, run Go tests, and build/check Android Gradle modules.
  - `leak-audit`: Audit Gecko `prefs`, WebExtension blocks, SOCKS5 `ATYP` canary, and Android intent/download locks.

## 4. Fast Commands
- **Test & cross-compile Windows `.exe`:** `cd windows-server && go test ./... && GOOS=windows GOARCH=amd64 go build -o dist/gecko-relay.exe ./cmd/gecko-relay`
- **Build Android debug APK (requires JDK 17+ & Android SDK):** `cd android-app && ./gradlew assembleDebug testDebugUnitTest`
