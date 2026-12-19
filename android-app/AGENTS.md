# Android GeckoView App Rules (`android-app/AGENTS.md`)

Scoped instructions for `android-app/` (`:relay` and `:app` modules).

## Key Constraints
1. **Strict Boot Ordering (`BrowserApplication`):**
   - Step 1: Start `LoopbackSocks5Server` on `127.0.0.1:0` -> get `(boundPort, socksUser, socksPass)`.
   - Step 2: Write `File(filesDir, "geckoview-config.yaml")` (`0600` owner-only permissions) using `boundPort`.
   - Step 3: Initialize `GeckoRuntime` singleton with `.configFilePath(yamlFile.absolutePath)` (MUST be an absolute POSIX file path, never a `file://` or `resource://` URI) and **no** crash handler.
   - Step 4: Install built-in extension `resource://android/assets/extensions/proxy-guard/` and deliver `(boundPort, socksUser, socksPass)` over native messaging (`proxy_config`) **before** allowing any `GeckoSession.loadUri(...)`.
2. **Process-Lifetime Loopback Port:** `GeckoRuntime` reads `geckoview-config.yaml` once per OS process. Never close or rebind `LoopbackSocks5Server` onto a different port while the process lives; manage upstream WSS reconnects independently inside `WssAeadTunnelClient`.
3. **Zero Unproxied Android Network Calls:**
   - Only `WssAeadTunnelClient` (connecting to the user's Pangolin / Cloudflare Tunnel WSS URL) may touch the OS network directly from inside this process (captive portal login delegates out to Android's system `Settings.ACTION_WIFI_SETTINGS`).
   - Never use `android.webkit.WebView`, `DownloadManager`, `Coil`/`Glide` direct URL loaders, Firebase/Sentry, or unhandled external `Intent.ACTION_VIEW` deep links.
4. **Protocol Sync:** `AeadFrameCodec.kt` and `WssAeadTunnelClient.kt` must match [../docs/ai/PROTOCOL_SPEC.md](../docs/ai/PROTOCOL_SPEC.md) byte-for-byte.
