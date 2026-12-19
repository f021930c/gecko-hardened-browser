---
name: leak-audit
description: >-
  Use this skill whenever modifying GeckoView preferences, the built-in
  proxy-guard WebExtension, LoopbackSocks5Server, or Android NavigationDelegate
  and download handlers to verify zero IP, DNS, WebRTC, UDP/QUIC, or OS leaks.
---

# GeckoView & Android Leak-Audit Checklist

Run through every item below before approving changes to `android-app/`:

1. **Boot Sequence Invariant (`BrowserApplication.kt`):**
   - `LoopbackSocks5Server.start()` completes **before** `GeckoConfigWriter.write(...)`.
   - `GeckoConfigWriter` writes `geckoview-config.yaml` with owner-only `0600` permissions and passes `file.absolutePath` (POSIX path, never `file://`) to `GeckoRuntimeSettings.Builder().configFilePath(...)`.
   - `proxy-guard` built-in extension receives `(port, username, password)` and sends its `ready` ACK **before** `GeckoSession` loads any external URL.
2. **Gecko `prefs` Hardening (`GeckoConfigWriter.kt`):**
   - `network.proxy.type == 1`, `network.proxy.socks == "127.0.0.1"`, `network.proxy.socks_version == 5`
   - `network.proxy.socks_remote_dns == true`, `network.proxy.failover_direct == false`, `network.proxy.no_proxies_on == ""`
   - `network.trr.mode == 5` (DoH off so exit DNS matches Windows server)
   - `network.http.http3.enabled == false`, `network.http.altsvc.enabled == false`
   - `media.peerconnection.enabled == false`
   - `network.captive-portal-service.enabled == false`, `network.connectivity-service.enabled == false`
3. **WebExtension Guard (`assets/extensions/proxy-guard/background.js`):**
   - Cancels all requests while `proxyConfig === null`.
   - Blocks web content requests targeting `localhost`, `127.0.0.0/8`, `[::1]`, `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`, and `169.254.0.0/16`.
   - Never returns `{ type: "direct" }`.
4. **Loopback Cross-App Isolation (`LoopbackSocks5Server.kt`):**
   - Rejects SOCKS5 method `0x00` (`NO AUTH`); mandates `0x02` (`USERNAME/PASSWORD`) with per-boot random credentials.
   - Rejects `BIND` (`0x02`) and `UDP ASSOCIATE` (`0x03`).
   - Increments `rawIpConnectCount` canary whenever `ATYP != 0x03` (`DOMAINNAME`).
5. **Android Non-Gecko Escape Locks (`HardenedSessionFactory.kt`):**
   - `onLoadRequest` blocks `intent:`, `market:`, `mailto:`, `tel:`, and unknown custom schemes.
   - External downloads stream via proxied tunnel rather than Android `DownloadManager`.
   - Zero analytics/crash reporting SDKs in `build.gradle.kts`, and no `.crashHandler(...)` on `GeckoRuntimeSettings`.
