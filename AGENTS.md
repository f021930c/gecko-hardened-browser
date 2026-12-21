# GeckoView Hardened Encrypted Browser — AI Router (`AGENTS.md`)

Ultra-lean project index for AI coding agents. **Do not load full codebase files to discover architecture**—use the targeted pointers below to save context tokens.

## 1. System Summary
- **`windows-server/`** (Go -> `gecko-relay.exe`): Dual-mode console app & native Windows Service listening on `127.0.0.1:8787` behind **Pangolin** or **Cloudflare Zero Trust Tunnel** (zero port-forwarding). Terminates authenticated `WSS` (`/ws/status`, `/ws/tunnel`), unwraps inner `AES-256-GCM` frames, enforces LAN/loopback SSRF blocks, and resolves DNS + dials TCP on Windows.
- **`android-app/relay/`** (Kotlin): Loopback `127.0.0.1:0` SOCKS5 listener (per-boot random RFC 1929 auth + `ATYP` DNS-leak canary) bridged over `OkHttp` WebSockets + inner `HKDF-SHA256` / `AES-256-GCM` + dynamic custom edge headers (Pangolin / Cloudflare Service Tokens).
- **`fulguris/`** (Kotlin + Chromium WebView, **PRIMARY Android Browser**): Hardened open-source **Fulguris** browser (`com.geckohardened.chromium`, `fdroid` flavor without Firebase) wired fail-closed to `android-app/relay/` via `ProxyController` (`socks5://127.0.0.1:<port>`) + Widevine `RESOURCE_PROTECTED_MEDIA_ID` + WebRTC/SSRF/Timezone guards. Only `GeckoHardened-Chromium.apk` is published in GitHub Releases.
- **`android-app/app/`** (Kotlin + GeckoView, **ON HOLD / FALLBACK ONLY**): Firefox Reference Browser (`com.geckohardened.browser`) kept in repo for future reference — **do not modify** unless the user explicitly asks to resume Firefox work.

## 2. Non-Negotiable Security Invariants
1. **Fail-Closed Always:** Never set `network.proxy.failover_direct` to `true`, never return `{ type: "direct" }` in `proxy-guard`, and never allow `LoopbackSocks5Server` to dial directly when the WSS tunnel is disconnected.
2. **Remote DNS Only:** `network.proxy.socks_remote_dns: true` and `network.trr.mode: 5` (DoH explicitly disabled so DNS resolves exclusively on the Windows exit host).
3. **Wire Parity:** Any change to handshake headers, HKDF info strings, or AEAD framing **must** update [docs/ai/PROTOCOL_SPEC.md](docs/ai/PROTOCOL_SPEC.md), Go `windows-server/internal/crypto`, and Kotlin `android-app/relay` together.
4. **Release R8 Rule:** Never remove `-keep class org.yaml.snakeyaml.** { *; }` from `android-app/app/proguard-rules.pro` (`GeckoRuntime` needs `SnakeYAML` to parse `configFilePath` in release builds).
5. **Cross-App Loopback Auth:** `127.0.0.1` is shared across Android apps; `LoopbackSocks5Server` must always require per-boot ephemeral RFC 1929 credentials pushed to `proxy-guard`.

## 2b. Standing User Requirements (Apply Automatically — User Should Never Have To Repeat These)
1. **Android updates install in place (no uninstall):** Every release APK MUST be signed with the single permanent key from GitHub secrets `ANDROID_KEYSTORE_BASE64` / `ANDROID_KEYSTORE_PASSWORD` (alias `geckohardened`, PKCS12; owner backup at `~/.geckohardened-signing/` on the maintainer Mac, SHA-256 cert `E5:03:D8:DE:83:DD:D0:40:4F:DC:98:B1:2D:48:CB:78:6C:50:81:07:7B:6E:56:BE:08:00:11:2E:CB:87:B9:6A`). **Never** generate a keystore in CI, never change `applicationId` (`com.geckohardened.chromium` for Chromium, `com.geckohardened.browser` for Firefox), and keep `versionCode` strictly increasing. CI must fail rather than sign with a different key.
2. **Server updates replace the old version automatically:** Running any newer `gecko-relay` binary (Windows `.exe` double-click, Linux `sudo ./gecko-relay-linux-* install`, Docker `compose pull && up -d`) must stop/kill the old service + processes, replace the binary, keep the existing `config.json`/Relay PSK, re-register the service with valid parameters, and start it — no manual uninstall ever.
3. **Every change ships as a GitHub Release:** bump versions (`ServerVersion` in `windows-server/internal/server/handler.go`, release tag/notes + GHCR tag in `.github/workflows/release.yml`), push, watch CI green, verify all 7 assets, then give the user direct download links.
4. **Video/DRM must keep working:** keep `media.eme.enabled=true`, `media.eme.require-app-approval=false`, autoplay, `android:hardwareAccelerated="true"`, and `SitePermissionsRules` media grants — let stock GeckoView handle Android MediaDrm/MediaCodec (do NOT add desktop `gmp-widevinecdm`, `hdcp-policy-check`, or `android-media-codec.preferred` overrides). Test OTT (JioHotstar, SonyLIV, ZEE5, FanCode) + Shaka DRM when touching media, tracking-protection, or `proxy-guard`.
5. **Logs stay bounded:** 30-day/10 MB daily operational logs, 180-day crash/security logs, plus always-restart supervisors on every server platform.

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
- **No local JDK/SDK on maintainer Mac:** Android compile/test/sign happens in GitHub Actions (`gh run watch <id> --exit-status`); read failures with `gh run view <id> --log-failed | grep -E "e: |FAILED|error"`.
