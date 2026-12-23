# ZeroHop Hardened Encrypted Browser — AI Router (`AGENTS.md`)

Ultra-lean project index for AI coding agents. **Do not load full codebase files to discover architecture**—use the targeted pointers below to save context tokens.

## 1. System Summary
- **`windows-server/`** (Go -> `gecko-relay`): Multi-OS 24/7 self-healing relay service (Windows Service `.exe`, Linux `systemd` `amd64`/`arm64`, Multi-Arch Docker `ghcr.io/f021930c/gecko-relay`) listening on `127.0.0.1:8787` behind **Pangolin** or **Cloudflare Zero Trust Tunnel** (zero port-forwarding). Terminates authenticated `WSS` (`/ws/status`, `/ws/mux` with 4 MiB per-stream `WINDOW_UPDATE` flow control & 90s Ping idle refresh, legacy `/ws/tunnel`), coalesces WS frames into single `TCP_NODELAY` writes, caches DNS for 45s while enforcing LAN/loopback SSRF blocks on every dial, and runs tiered 30d/180d rotating logs + 30s `/healthz` watchdog.
- **`android-app/relay/`** (Kotlin, compiled directly by `fulguris/relay/build.gradle`): Loopback `127.0.0.1:0` SOCKS5 listener (64 KB buffers, `ATYP` DNS-leak canary, SSRF guard) bridged over `OkHttp` WebSockets (`2–3` persistent `/ws/mux` sockets round-robin scaling to `3` while video plays, 4 MiB credit flow control, adaptive `3→6` `/ws/tunnel` fallback pool, 4.5s transient streaming grace window) + inner `HKDF-SHA256` / `AES-256-GCM` + dynamic custom edge headers.
- **`fulguris/`** (Kotlin + Chromium WebView, **PRIMARY Android Browser — "ZeroHop"**): Hardened open-source **Fulguris** browser (`com.geckohardened.chromium`, `fdroid` flavor without Firebase) wired fail-closed to `android-app/relay/` via `ProxyController` (`socks5://127.0.0.1:<port>`) + Widevine L1 `RESOURCE_PROTECTED_MEDIA_ID` + `document_start` WebRTC/Timezone lock + Widevine `NotSupportedError` RMKSA auto-fallback + OTT AdBlock bypass + live DRM/Video/HTTP Audit logger + Multi-Tunnel Profiles + OTT Speed Dial + Video-Only Auto-PiP + smooth Desktop Mode (`SetMetaViewport.js`). Only `GeckoHardened-Chromium.apk` is published in GitHub Releases.
- **`android-app/app/`** (Kotlin + GeckoView, **ON HOLD / FALLBACK ONLY**): Firefox Reference Browser (`com.geckohardened.browser`) frozen at `v2.3.5` for future reference — **do not modify** unless the user explicitly asks to resume Firefox work.

## 2. Non-Negotiable Security Invariants
1. **Fail-Closed Always:** Never add `.addDirect()` to `ProxyController` and never allow `LoopbackSocks5Server` to dial directly when the WSS tunnel is disconnected (4.5s grace window applies only to transient status-ping hiccups, never on captive portal, auth errors, or prolonged disconnect).
2. **Remote DNS Only & SSRF Guard:** DNS resolves exclusively on the relay exit host; `IsBlockedIP` in `windows-server/internal/server/ssrf.go` must run on every dial even when DNS results are served from the 45s cache.
3. **Wire Parity:** Any change to handshake headers, HKDF info strings, AEAD framing, or `/ws/mux` frame types (`0x00`–`0x06`) **must** update [docs/ai/PROTOCOL_SPEC.md](docs/ai/PROTOCOL_SPEC.md), Go `windows-server/internal/server/`, and Kotlin `android-app/relay/` together. Both sides must serialize `Seal()` + `WriteBinary()`/`ws.send()` under a single lock so AEAD `seq` hits the wire in strict monotonic order.
4. **Release R8 Rule (Firefox on-hold):** Never remove `-keep class org.yaml.snakeyaml.** { *; }` from `android-app/app/proguard-rules.pro`.

## 2b. Standing User Requirements (Apply Automatically — User Should Never Have To Repeat These)
1. **Android updates install in place (no uninstall):** Every release APK MUST be signed with the single permanent key from GitHub secrets `ANDROID_KEYSTORE_BASE64` / `ANDROID_KEYSTORE_PASSWORD` (alias `geckohardened`, PKCS12; owner backup at `~/.geckohardened-signing/` on the maintainer Mac, SHA-256 cert `E5:03:D8:DE:83:DD:D0:40:4F:DC:98:B1:2D:48:CB:78:6C:50:81:07:7B:6E:56:BE:08:00:11:2E:CB:87:B9:6A`). **Never** generate a keystore in CI, never change `applicationId` (`com.geckohardened.chromium`), and keep `versionCode` strictly increasing. CI must fail rather than sign with a different key.
2. **Server updates replace the old version automatically:** Running any newer `gecko-relay` binary (Windows `.exe` double-click, Linux `sudo ./gecko-relay-linux-* install`, Docker `compose pull && up -d`) must stop/kill the old service + processes, replace the binary, keep the existing `config.json`/Relay PSK, re-register the service with valid parameters, and start it — no manual uninstall ever.
3. **Every change ships as a GitHub Release:** bump versions (`ServerVersion` in `windows-server/internal/server/handler.go`, `versionName` in `fulguris/app/build.gradle`, release tag/notes + GHCR tag in `.github/workflows/release.yml`, and `docs/ai/PROJECT_STATE.md`), push, watch CI green, verify all 6 release assets + GHCR image, then give the user direct download links.
4. **Video/DRM & OTT must keep working:** Keep Widevine `RESOURCE_PROTECTED_MEDIA_ID` auto-grant, `document_start` WebRTC/Timezone lock, Widevine `NotSupportedError` RMKSA auto-fallback, OTT AdBlock bypass (`hotstar.com`, `jiocinema.com`, `sonyliv.com`, `zee5.com`, `fancode.com`), `/ws/mux` 4 MiB per-stream flow control, and 90s Ping idle refresh.
5. **Logs stay bounded:** 30-day/10 MB daily operational logs, 180-day crash/security logs, plus always-restart supervisors on every server platform.

## 3. Progressive-Disclosure Docs (Read Only What Your Task Needs)
- **Current status, decisions & next tasks:** [docs/ai/PROJECT_STATE.md](docs/ai/PROJECT_STATE.md) *(read first when resuming work; update before ending session)*
- **Byte-level WSS + `/ws/mux` + HKDF + AES-256-GCM wire spec:** [docs/ai/PROTOCOL_SPEC.md](docs/ai/PROTOCOL_SPEC.md)
- **Working in `windows-server/`:** automatically governed by [windows-server/AGENTS.md](windows-server/AGENTS.md)
- **Working in `android-app/` or `fulguris/`:** automatically governed by [android-app/AGENTS.md](android-app/AGENTS.md)
- **On-demand runbooks (`.agents/skills/`):**
  - `build-and-verify`: Cross-compile `gecko-relay`, run Go race tests, and build/check Android Gradle modules.
  - `leak-audit`: Audit WebView/Gecko guards, SOCKS5 `ATYP` canary, SSRF blocks, and Android intent/download locks.

## 4. Fast Commands
- **Test & cross-vet Go server:** `cd windows-server && go vet ./... && GOOS=windows GOARCH=amd64 go vet ./... && GOOS=linux GOARCH=amd64 go vet ./... && GOOS=linux GOARCH=arm64 go vet ./... && go test -race ./...`
- **No local JDK/SDK on maintainer Mac:** Android `:relay:testDebugUnitTest` and `fulguris: assembleSlionsFullFdroidRelease` compile/test/sign in GitHub Actions (`gh run watch <id> --exit-status`); read failures with `gh run view <id> --log-failed | grep -E "e: |FAILED|error"`.
