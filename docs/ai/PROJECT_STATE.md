# Project State & AI Session Handoff (`PROJECT_STATE.md`)

> **Read this first** in new AI sessions alongside [../../AGENTS.md](../../AGENTS.md). Keep under 120 lines and update after completing tasks.

## 1. Current Milestone: `v2.2.0` OTT DRM Video, Background Keepalive, Linux & Docker Relay

| Component | Path | Status | Verification |
| :--- | :--- | :--- | :--- |
| **Wire Protocol Spec** | `docs/ai/PROTOCOL_SPEC.md` | Done | Shared deterministic hex vectors verified in Go & Kotlin JUnit tests |
| **Windows Relay Server & Service** | `windows-server/` | Done | `go vet`, `GOOS=windows go vet`, `go test -race ./...`, cross-compiled `gecko-relay-windows-x64.exe` |
| **Android Tunnel & Loopback SOCKS5** | `android-app/relay/` | Done | `WssAeadTunnelClient` (`reconnectIfDisconnected` handshake-storm fix), `AeadFrameCodec`, `LoopbackSocks5Server` |
| **Hardened Firefox Reference Browser** | `android-app/app/` | Done | Official Mozilla Reference Browser (`MPL-2.0`, Android Components `164.0`) + zero-Tink Android Keystore `SecureSettingsStore` + `EngineProvider` YAML/WebExtension lock + live top tunnel status bar |
| **AI Progressive-Disclosure Docs** | `AGENTS.md`, `CLAUDE.md`, `.agents/skills/*` | Done | Hierarchical rules + zero-token on-demand skills (`build-and-verify`, `leak-audit`) |

## 2. Key Fixes & Architectural Decisions in `v2.0.0`
- **Full Open-Source Firefox Browser (`MPL-2.0`):** Replaced the minimal scratch browser shell with official **Mozilla Firefox Reference Browser** (tabs tray, Private Browsing, AwesomeBar URL/search autocomplete, Reader View, Find in Page, Tracking Protection, Add-ons Manager, and `GeckoViewFetchClient`-backed downloads).
- **Fixed Cold-Restart Crash:** Replaced deprecated `androidx.security:security-crypto` (Google Tink protobuf reflection crash under R8 on second launch) with pure zero-reflection `AndroidKeyStore` `AES/GCM/NoPadding` (`SecureSettingsStore.kt`).
- **Fixed `/ws/status` Handshake EOF Loop:** `ConnectivityManager.NetworkCallback.onAvailable` now calls `tunnelClient.reconnectIfDisconnected()` instead of tearing down in-flight salt handshakes (`read client salt: EOF`).
- **Zero Non-Tunnel Leaks:** Disabled Socorro/Sentry crash reporting (`Analytics.kt`), Firebase Push, Mozilla Location Service (`LocationService.dummy()`), and external `intent://` scheme escapes (`AppRequestInterceptor.kt`).

## 3. GitHub Repository & Automated Releases
- **Repository:** `https://github.com/f021930c/gecko-hardened-browser` (Public)
- **Automated Downloads (`.github/workflows/release.yml`):** Publishes `GeckoHardened-arm64-v8a.apk` (~95 MB fast Pixel build), `GeckoHardened-android.apk` (Universal), `gecko-relay-windows-x64.exe`, and `SHA256SUMS.txt` on GitHub Releases (`v2.0.0` / `latest`).
