# Android Hardened Browser Rules (`android-app/AGENTS.md`)

Scoped instructions for `android-app/` (`:relay`, **primary `:chromium-app`**, and **on-hold `:app`**).

## Primary Browser: `:chromium-app` (`com.geckohardened.chromium`)
- **Fail-Closed Proxy:** `ChromiumBrowserActivity` arms `ProxyController.setProxyOverride("socks5://127.0.0.1:<port>")` (no `.addDirect()`) before loading any URL.
- **Widevine DRM:** `WebChromeClient.onPermissionRequest` auto-grants `RESOURCE_PROTECTED_MEDIA_ID` and `mediaPlaybackRequiresUserGesture = false`.
- **Hardening & Downloads:** Blocks non-HTTP(S) schemes (`intent://`, `market://`), blocks localhost/RFC1918 SSRF in `shouldInterceptRequest`, disables `RTCPeerConnection` + syncs exit timezone in `onPageStarted`, and routes file downloads via `java.net.Proxy(SOCKS, 127.0.0.1:<port>)` (never system `DownloadManager`).
- **In-Place Updates:** `chromium-app/build.gradle` signs `release` with `signingConfigs.ciRelease` (`ANDROID_KEYSTORE_*`), `applicationId = "com.geckohardened.chromium"`, time-based `versionCode`.

## On Hold / Fallback Browser: `:app` (Firefox Reference Browser `MPL-2.0`)
- **DO NOT MODIFY `android-app/app/`** unless explicitly asked — kept in repo as fallback (GeckoView hit upstream `getStatusForPolicy` / Hotstar Disney DRM limitation). Reference constraints below remain for whenever it is revisited:
1. **Multi-Process Guard (`BrowserApplication.onCreate()`):**
   - Check `if (!isMainProcess()) return` at line 1 of `onCreate()` BEFORE calling `RelayController`, `AppServicesInitializer`, or `GeckoRuntime` (GeckoView spawns `:tab0..:tab39`, `:gpu`, `:socket`, `:utility` child processes).
2. **Strict Boot Ordering (`RelayController` + `EngineProvider`):**
   - `RelayController.get(context).prepareGeckoConfigFile()` binds `LoopbackSocks5Server` (`127.0.0.1:0`, per-boot RFC 1929 auth) and writes `0600` `geckoview-config.yaml`.
   - `EngineProvider.getOrCreateRuntime()` passes `.configFilePath(yamlPath)`, `.aboutConfigEnabled(false)`, `.remoteDebuggingEnabled(false)`, **no** `crashHandler`, and calls `relay.attachProxyGuardExtension(created)`.
   - All Mozilla Android Components HTTP fetches (`GeckoViewFetchClient`, `DownloadService`, `BrowserIcons`, `AmoAddonsProvider`, `RustHttpConfig`) share this single hardened `GeckoRuntime`.
3. **Zero-Tink Keystore Storage & Reconnect Discipline:**
   - `SecureSettingsStore` uses direct `AndroidKeyStore` `AES/GCM/NoPadding` (never add `androidx.security:security-crypto` / Google Tink, whose R8-shrunk protobuf reflection crashes on cold restarts).
   - `NetworkCallback.onAvailable` must call `tunnelClient.reconnectIfDisconnected()` (never `reconnectNow()`), so active `/ws/status` salt handshakes aren't aborted mid-flight.
4. **R8 Keep Rules (`app/proguard-rules.pro`):**
   - Always keep `org.yaml.snakeyaml.**` and `org.mozilla.gecko.util.DebugConfig` so `assembleNightly` parses `geckoview-config.yaml`.
5. **In-Place APK Updates (never force uninstall):**
   - `nightly` builds sign ONLY via `signingConfigs.ciRelease` from the permanent PKCS12 key restored from secrets `ANDROID_KEYSTORE_BASE64`/`ANDROID_KEYSTORE_PASSWORD` (alias `geckohardened`). Never add `keytool -genkeypair` to CI, never rotate the key, never change `applicationId`, never lower `versionCode`.
6. **Layouts:** `BrowserActivity` uses `activity_browser.xml` (tunnel header + `failClosedOverlay`, default `gone`). `activity_main.xml` is a bare `@id/container` for `SettingsActivity`/`AddonsActivity`/`SyncedTabsActivity` — never put the overlay back there.
7. **OTT / DRM Video:** Keep `media.eme.enabled=true`, `media.eme.require-app-approval=false`, and autoplay in `GeckoConfigWriter.kt`, `android:hardwareAccelerated="true"` in `AndroidManifest.xml`, `SitePermissionsRules` (`mediaKeySystemAccess`, autoplay, persistent storage = ALLOWED) in `BaseBrowserFragment.kt`, and tracking protection limited to `CRYPTOMINING`+`FINGERPRINTING` in `Core.kt`. Let stock GeckoView manage Android MediaDrm/MediaCodec — **never** add `media.android-media-codec.preferred`, `media.gmp-widevinecdm.*`, `media.eme.hdcp-policy-check.enabled=true`, or `media.mediadrm-widevinecdm.allow-insecure=false`. `MediaDrmProbe.kt` + `RelayDebugLog.kt` + `DiagnosticsDialog.kt` (native `logcat` MediaDrm/MediaCodec/Crash capture) provide 1-tap Copy Audit + Errors.
8. **AC API gotchas:** `selectedOrDefaultSearchEngine` lives in `mozilla.components.browser.state.state`; `TrackingProtectionPolicy.select(trackingCategories = arrayOf(...))`.
