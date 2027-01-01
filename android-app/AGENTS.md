# Android Hardened Browser Rules (`android-app/AGENTS.md`)

Scoped instructions for `fulguris/` (**PRIMARY ZeroHop Chromium browser**), `android-app/relay/` (shared `:relay` module), and `android-app/app/` (**ON HOLD Firefox fallback**).

## Primary Browser: `fulguris/` — ZeroHop (`com.geckohardened.chromium`, `fdroid` flavor)
- **Shared `:relay` Source:** `fulguris/relay/build.gradle` compiles `../../android-app/relay/src/main/kotlin` directly (zero code duplication). Always test `:relay` via `./android-app/gradlew -p android-app :relay:testDebugUnitTest`.
- **Fail-Closed Proxy (`App.kt` + `ChromiumRelayController.kt`):** Arms `ProxyController.setProxyOverride("socks5://127.0.0.1:<port>")` (no `.addDirect()`) before any WebView loads. `LoopbackSocks5Server` uses 64 KB buffers, `TCP_NODELAY`, SSRF blocklist, and `ATYP` DNS-leak canary.
- **Multiplexed Streaming (`WssAeadTunnelClient.kt`):**
  - Uses 2–3 persistent `/ws/mux` AEAD WebSockets (round-robin, scaling to 3 when `setVideoStreamingActive(true)`) with `sendLock` wrapping `sendCipher.seal()` + `ws.send()` together, `Channel.UNLIMITED` per-stream receive channel bounded by the server's 4 MiB credit window (`MUX_FRAME_WINDOW = 0x06` replenished every 1 MiB consumed), and automatic fallback to the adaptive `3→6` pre-warmed `/ws/tunnel` pool on older servers (`404`/`405`/`501`).
  - Uses 12s OkHttp Ping keepalive, 10s `/ws/status` pings, 4.5s transient streaming grace window, and 150ms fast retry.
- **Widevine DRM, `document_start` Hardening & Audit (`WebViewEx.kt`, `WebPageChromeClient.kt`, `WebPageClient.kt`, `ChromiumDialogs.kt`):**
  - `WebPageChromeClient.onPermissionRequest` auto-grants `RESOURCE_PROTECTED_MEDIA_ID`.
  - `WebViewEx.installDocumentStartHardening()` uses `WebViewCompat.addDocumentStartJavaScript(this, script, setOf("*"))` to lock `RTCPeerConnection` (disabled), `Intl.DateTimeFormat`, `Date.getTimezoneOffset()`, `Date.toString()`/`toTimeString()` to exit host timezone, hook `__zeroHopMedia` playback detection, capture live DRM/Video/Fetch/XHR errors into `ChromiumDebugLog`, and auto-fallback on `com.widevine.alpha` `NotSupportedError` (`distinctiveIdentifier: "optional"` → relaxed robustness).
  - `WebPageClient.shouldInterceptRequest` blocks localhost/RFC1918 SSRF and exempts OTT domains (`hotstar.com`, `hotstarext.com`, `jiocinema.com`, `jio.com`, `sonyliv.com`, `zee5.com`, `fancode.com`) from AdBlock.
  - `SetMetaViewport.js` deduplicates `resize`/`load` listeners, anchors width to `screen.width`, and ignores height-only resizes; `WebPageClient.applyDesktopModeIfNeeded` only flips `useWideViewPort` on change; `WebBrowserActivity.hideActionBar` keeps toolbar height locked in Desktop Mode (eliminates Desktop Mode scroll-zoom jitter).
- **UI & Media Features:** Dark-mode OTT Speed Dial (`homepage.html`, `default_bookmarks.dat` + `bookmarks_ott_v290` cleanup in `App.kt`), encrypted Multi-Tunnel Profiles (`AndroidKeyStore` AES-GCM, auto-reconnects last active profile), and Video-Only Auto-PiP (`WebBrowserActivity.kt`, `FLAG_KEEP_SCREEN_ON`, inline video PiP isolation, Rewind 10s / Play-Pause / Forward 10s `RemoteAction`s).
- **In-Place Updates:** `fulguris/app/build.gradle` signs `slionsFullFdroidRelease` with `signingConfigs.ciRelease` (`ANDROID_KEYSTORE_*`), `applicationId = "com.geckohardened.chromium"`, time-based `versionCode`, bumped `versionName`.

## On Hold / Fallback Browser: `android-app/app/` (Firefox Reference Browser `MPL-2.0`)
- **DO NOT MODIFY `android-app/app/`** unless explicitly asked — frozen at `v2.3.5` as fallback (GeckoView hit upstream `getStatusForPolicy` / Hotstar Disney DRM limitation). Keep `org.yaml.snakeyaml.**` in `proguard-rules.pro` and multi-process guard in `BrowserApplication.onCreate()`.
