# Project State & AI Session Handoff (`PROJECT_STATE.md`)

> **Read this first** in new AI sessions alongside [../../AGENTS.md](../../AGENTS.md). Keep under 120 lines and update after completing tasks.

## 1. Current Milestone: `v2.3.1` One-Tap Copy Audit & Live DRM/Video/HTTP Debug Console

| Component | Path | Status | Verification |
| :--- | :--- | :--- | :--- |
| **Wire Protocol Spec** | `docs/ai/PROTOCOL_SPEC.md` | Done | Shared deterministic hex vectors verified in Go & Kotlin JUnit tests |
| **Multi-OS Relay Server & Service** | `windows-server/` | Done | Windows Service `.exe`, Linux `systemd` (`amd64`/`arm64`), Multi-Arch Docker (`ghcr.io/f021930c/gecko-relay`), 30d/180d tiered logs, 30s `/healthz` self-watchdog |
| **Android Tunnel & Loopback SOCKS5** | `android-app/relay/` | Done | `WssAeadTunnelClient` (35s pong window, 300ms fast retry, exit timezone sync), `AeadFrameCodec`, `LoopbackSocks5Server` |
| **Hardened Firefox Reference Browser** | `android-app/app/` | Done | Mozilla Reference Browser (`MPL-2.0`, AC `164.0`) + `RelayForegroundService` Wi-Fi keepalive + Widevine EME DRM + address-bar search + high-contrast dark dialogs |
| **AI Progressive-Disclosure Docs** | `AGENTS.md`, `CLAUDE.md`, `.agents/skills/*` | Done | Hierarchical rules + zero-token on-demand skills (`build-and-verify`, `leak-audit`) |

## 2. Key Fixes & Architectural Decisions (`v2.0.0` – `v2.3.1`)
- **One-Tap Copy Audit & Live Debug Console (`v2.3.1`):** Added `RelayDebugLog` ring buffer + `proxy-guard` live capture of EME/Widevine (`requestMediaKeySystemAccess`, `getStatusForPolicy`, `encrypted`), `<video>` errors/stalls/playing, HTTP `>=400`/network errors, uncaught JS errors, and tunnel blocks, surfaced in `DiagnosticsDialog` with selectable text, **Copy Audit**, **Copy Errors**, **Copy Full Log**, **Clear Log**, and Shaka Player + Bitmovin test tabs.
- **In-Place APK Updates (`v2.3.0`):** CI previously ran `keytool -genkeypair` every build (new signature each release → Android refused updates). Now a permanent PKCS12 key (secrets `ANDROID_KEYSTORE_BASE64`/`ANDROID_KEYSTORE_PASSWORD`, alias `geckohardened`, backup `~/.geckohardened-signing/`) signs every APK; CI fails if secrets are missing. Users uninstall once when moving from ≤v2.2.1 to v2.3.0, never again.
- **Premium DRM (`v2.3.0`):** Added CBCS, HDCP policy check, encrypted HEVC/AV1/VP9, MediaCodec prefs + `MediaDrmProbe` (Audit dialog). Open issue: JioHotstar Disney/Universal titles (Loki, Minions, Migration) buffered on v2.2.x while local shows played — awaiting user's Audit DRM report from v2.3.0 to confirm Widevine L1/HDCP and whether studio titles play now.
- **Seamless Windows Upgrader & Android Settings/Add-ons Layout Fix (`v2.2.1`):** Fixed Windows `s.UpdateConfig` `ERROR_INVALID_PARAMETER` by reading `s.Config()` + passing `SERVICE_WIN32_OWN_PROCESS` + Toolhelp32 termination of old `gecko-relay*.exe` processes + atomic `.old` rename fallback (`service_windows.go`); moved `BrowserActivity` tunnel header/overlay into dedicated `activity_browser.xml` so `SettingsActivity`, `AddonsActivity`, and `SyncedTabsActivity` (`activity_main.xml`) never display `failClosedOverlay`.
- **OTT Series & Movies Playback (`v2.2.0`):** Enabled Widevine EME DRM (`media.eme.enabled: true`, `media.mediadrm-widevinecdm.visible: true`, `SitePermissionsRules.mediaKeySystemAccess = ALLOWED`), seamless autoplay, OTT-friendly tracking protection (`CRYPTOMINING` + `FINGERPRINTING`), fullscreen header auto-hide, and automatic exit-server timezone sync (`proxy-guard` `document_start` aligning `Intl.DateTimeFormat` & `Date.getTimezoneOffset` to the relay host).
- **Android Background Keepalive & Zero Auto-Refresh (`v2.2.0`):** Added `RelayForegroundService` (`dataSync` + `WIFI_MODE_FULL_LOW_LATENCY`) so switching apps on Android 15/16 never freezes the WSS socket, and removed `sessionUseCases.reload` on reconnect so active tabs/videos never refresh.
- **Address-Bar Search & Dark-Mode Dialogs (`v2.2.0`):** Dispatched `SearchAction.RefreshSearchEnginesAction` on startup and tunnel connect, added direct Google search fallback in `ToolbarIntegration.kt`, and styled `TunnelSettingsDialog` / `DiagnosticsDialog` with explicit `#111827` / `#FFFFFF` high-contrast dark surfaces.
- **24/7 Self-Healing Multi-OS Servers & Tiered Logs (`v2.2.0`):** Added Linux `systemd` auto-installer (`service_linux.go`), multi-arch Alpine Docker image (`Dockerfile` + `docker-compose.yml`), 30s `/healthz` self-watchdog + panic recovery (`main.go`), and dual-tier log retention (`internal/logging/rotator.go`: 30 days / 10 MB daily operational logs; 180 days / 50 MB monthly crash & security logs).
- **Full Open-Source Firefox Browser (`v2.0.0`–`v2.1.0`):** Official Mozilla Reference Browser (`MPL-2.0`), zero-reflection `AndroidKeyStore` `SecureSettingsStore.kt`, loopback `0x00` SOCKS5 compatibility with Gecko `nsSOCKSIOLayer`, and zero non-tunnel leaks.

## 3. GitHub Repository & Automated Releases
- **Repository:** `https://github.com/f021930c/gecko-hardened-browser` (Public)
- **Automated Downloads (`.github/workflows/release.yml`):** Publishes `GeckoHardened-arm64-v8a.apk`, `GeckoHardened-android.apk`, `gecko-relay-windows-x64.exe`, `gecko-relay-linux-amd64`, `gecko-relay-linux-arm64`, `docker-compose.yml`, `SHA256SUMS.txt`, and `ghcr.io/f021930c/gecko-relay:latest` (`v2.3.1` / `latest`).
