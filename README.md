<div align="center">

<img src="docs/assets/hero-banner.svg" alt="ZeroHop — Hardened Encrypted Android Browser & Multi-OS Relay Service" width="100%" />

<br />

[![Build & Publish Downloads](../../actions/workflows/release.yml/badge.svg)](../../actions/workflows/release.yml)
![Transport](https://img.shields.io/badge/Transport-WSS_Mux_%2B_AES--256--GCM-22c55e?style=flat-square)
![Ingress](https://img.shields.io/badge/Zero_Port--Forwarding-Pangolin_%7C_Cloudflare_ZT-38bdf8?style=flat-square)
![Engine](https://img.shields.io/badge/Engine-ZeroHop_Chromium_(Fulguris)-6366f1?style=flat-square)

### **ZeroHop** — Hardened, fail-closed **Chromium Android Browser** (`Fulguris` `fdroid`, zero Firebase) paired with a zero-port-forwarding **24/7 Self-Healing Relay Server (Windows, Linux & Docker)** over **Pangolin** or **Cloudflare Zero Trust**.

</div>

---

## ⬇️ Quick Downloads (Latest Release)

| Platform | Package | Direct Download / Pull | Requirements |
| :--- | :--- | :---: | :--- |
| 🤖 **Android Client** | **Zero Hop (`Zero-Hop-Android.apk`)**<br/><sub>Full tabs, Desktop Mode, OTT Speed Dial, Multi-Tunnel Profiles, Video-Only Auto-PiP, Widevine L1 DRM & `/ws/mux` streaming</sub> | [![Download Android APK](https://img.shields.io/badge/Download-.APK_(Android)-22C55E?style=for-the-badge&logo=android&logoColor=white)](../../releases/latest/download/Zero-Hop-Android.apk) | Android 8.0+ (installs in place on updates) |
| 📺 **Google TV / Android TV** | **Zero Hop TV (`Zero-Hop-GoogleTV.apk`)**<br/><sub>Auto-Desktop Mode, D-pad on-screen Mouse cursor + `Mouse ●` toggle, TV remote focus highlights & built-in encrypted tunnel</sub> | [![Download Google TV APK](https://img.shields.io/badge/Download-.APK_(Google_TV)-10B981?style=for-the-badge&logo=android&logoColor=white)](../../releases/latest/download/Zero-Hop-GoogleTV.apk) | Google TV / Android TV (remote-only friendly) |
| 💻 **Windows Client** | **Zero Hop (`Zero-Hop-windows-x64.exe`)**<br/><sub>Windowless single-app encrypted browser (no CMD window, embedded icon, built-in Settings & OTT Speed Dial)</sub> | [![Download Windows Client](https://img.shields.io/badge/Download-.EXE_(Windows)-16A34A?style=for-the-badge&logo=windows&logoColor=white)](../../releases/latest/download/Zero-Hop-windows-x64.exe) | Windows 10 / 11 (64-bit) |
| 🍎 **macOS (Apple Silicon)** | **Zero Hop (`M1 / M2 / M3 / M4+`)**<br/><sub>Drag-to-Applications `.dmg` (`arm64`) with native icon & single-window encrypted browser</sub> | [![Download macOS Apple Silicon](https://img.shields.io/badge/Download-.DMG_(Apple_Silicon)-0F172A?style=for-the-badge&logo=apple&logoColor=white)](../../releases/latest/download/Zero-Hop-macOS-AppleSilicon.dmg) | macOS 11+ (Apple Silicon) |
| 🍎 **macOS (Intel)** | **Zero Hop (Older Intel Macs)**<br/><sub>Drag-to-Applications `.dmg` (`x64`) with native icon & single-window encrypted browser</sub> | [![Download macOS Intel](https://img.shields.io/badge/Download-.DMG_(Intel_Mac)-334155?style=for-the-badge&logo=apple&logoColor=white)](../../releases/latest/download/Zero-Hop-macOS-Intel.dmg) | macOS 11+ (Intel x86_64) |
| 🪟 **Windows Service** | **Relay Executable & Auto-Start Service**<br/><sub>Double-click to install/auto-upgrade 24/7 `GeckoRelayService` + 30d/180d rotating logs</sub> | [![Download Windows EXE](https://img.shields.io/badge/Download-.EXE_(Windows_x64)-0078D4?style=for-the-badge&logo=windows&logoColor=white)](../../releases/latest/download/gecko-relay-windows-x64.exe) | Windows 10 / 11 / Server (64-bit) |
| 🐧 **Linux (x86_64)** | **Standalone Binary & `systemd` Service**<br/><sub>`sudo ./gecko-relay-linux-amd64 install` for 24/7 `systemd` auto-restart</sub> | [![Download Linux x64](https://img.shields.io/badge/Download-Linux_x86__64-FCC624?style=for-the-badge&logo=linux&logoColor=black)](../../releases/latest/download/gecko-relay-linux-amd64) | Ubuntu / Debian / Proxmox / RHEL (x64) |
| 🐧 **Linux (ARM64)** | **Standalone ARM64 Binary & `systemd` Service**<br/><sub>For Raspberry Pi, Oracle Cloud ARM, or ARM64 servers</sub> | [![Download Linux ARM64](https://img.shields.io/badge/Download-Linux_ARM64-F59E0B?style=for-the-badge&logo=linux&logoColor=black)](../../releases/latest/download/gecko-relay-linux-arm64) | Linux `aarch64` / `arm64` |
| 🐳 **Docker (Multi-Arch)** | **Self-Healing Container (`amd64` + `arm64`)**<br/><sub>`docker pull ghcr.io/f021930c/gecko-relay:latest`</sub> | [![Download Compose](https://img.shields.io/badge/Download-docker--compose.yml-2496ED?style=for-the-badge&logo=docker&logoColor=white)](../../releases/latest/download/docker-compose.yml) | Docker / Docker Compose |
| 🔐 **Checksums** | **Release Notes & `SHA256SUMS.txt`** | [![View Latest Release](https://img.shields.io/badge/Releases-All_Assets_%26_SHA256-334155?style=for-the-badge&logo=github&logoColor=white)](../../releases/latest) | Direct 1-tap download (no login required) |

---

## 🏗️ How It Works (Zero Port-Forwarding + End-to-End Encrypted)

Even though **Pangolin (Traefik + Newt)** and **Cloudflare Zero Trust Tunnels** terminate outer `HTTPS`/`WSS` at their edge, ZeroHop wraps every inner WebSocket frame in **HKDF-SHA256 + AES-256-GCM** derived from your private 256-bit `Relay PSK` — so **neither Cloudflare nor your Pangolin proxy host can see which domains you visit**.

```mermaid
flowchart LR
    subgraph Phone["Android Phone (ZeroHop APK)"]
        WV["Hardened Chromium WebView\n(Fulguris + document_start Guards\n+ Widevine L1 + Auto-PiP)"]
        Pill["Live Status Pill & Multi-Tunnel Switcher\n(Connected • RTT • Exit IP)"]
        Socks["127.0.0.1:<port> SOCKS5\n(64KB Buffers + ATYP Canary)"]
        WSS["OkHttp WSS + AES-256-GCM\n(2-3 Persistent /ws/mux Pool\n+ 4MiB Flow Control)"]
        WV -->|"ProxyController\nsocks5:// (Remote DNS)"| Socks --> WSS
        Pill <-->|"/ws/status"| WSS
    end

    subgraph Tunnel["Zero-Trust Edge (No Port-Forwarding)"]
        Edge["Pangolin (Traefik/Newt)\nOR Cloudflare Tunnel"]
    end

    subgraph Server["Relay Host (Windows / Linux / Docker)"]
        Connector["newt / cloudflared"]
        Relay["gecko-relay\n127.0.0.1:8787\n(/ws/mux + 45s DNS Cache + SSRF Guard)"]
        Web(("Internet\n(Exit Host DNS + TCP)"))
        Connector -->|"ws://127.0.0.1:8787"| Relay --> Web
    end

    WSS ==>|"wss://your-url/ws/..."| Edge ==> Connector
```

---

## 🚀 3-Minute Setup Guide

### Step 1 — Start the 24/7 Relay Server (Windows, Linux, or Docker)

#### Option A: Windows (Double-Click 24/7 Background Service)
1. Download **[`gecko-relay-windows-x64.exe`](../../releases/latest/download/gecko-relay-windows-x64.exe)** and **double-click it** (click **Yes** on the UAC prompt).
2. It automatically stops any older version, installs/upgrades `C:\ProgramData\GeckoRelay\`, keeps your existing `config.json` & PSK, and starts **`GeckoRelayService`** with **Automatic Boot Startup**, **2s Always-Restart Recovery**, a **30s `/healthz` self-watchdog**, and **tiered rotating logs** (`30 days` for daily 10 MB operational logs; `180 days` for crash & security logs).

#### Option B: Linux (`systemd` 24/7 Auto-Restart Service)
```bash
curl -fLO https://github.com/f021930c/zero-hop/releases/latest/download/gecko-relay-linux-amd64
chmod +x gecko-relay-linux-amd64
sudo ./gecko-relay-linux-amd64 install
```
- Installs `/usr/local/bin/gecko-relay`, `/etc/gecko-relay/config.json`, `/var/log/gecko-relay/` (30d/180d retention), and enables `gecko-relay.service` (`Restart=always`, `RestartSec=2`, `StartLimitIntervalSec=0`) + prints your **64-char `Relay PSK`**.

#### Option C: Docker / Docker Compose (Multi-Arch `amd64` + `arm64`)
```bash
curl -fLO https://github.com/f021930c/zero-hop/releases/latest/download/docker-compose.yml
docker compose up -d
docker logs gecko-relay
```
- Uses `restart: always` + built-in 20s `HEALTHCHECK` (`gecko-relay -healthcheck`) + capped container JSON logs + persistent `./gecko-relay-data/` (`config.json` & 30d/180d `logs/`).

---

### Step 2 — Point Pangolin or Cloudflare Zero Trust to `127.0.0.1:8787`
- **Using Pangolin (`newt`):**
  - Expose an HTTPS resource (e.g. `https://relay.yourdomain.com`) forwarding to **`127.0.0.1:8787`**.
  - Protect it with any token/header rule you prefer (e.g. `P-Access-Token` or `Authorization`) and copy the header name + value.
- **Using Cloudflare Zero Trust (`cloudflared`):**
  - Point a Public Hostname (e.g. `https://relay.yourdomain.com`) to **`http://localhost:8787`**.
  - If using Cloudflare Access, attach a **Service Auth** policy with a **Service Token** (`CF-Access-Client-Id` & `CF-Access-Client-Secret`).

---

### Step 3 — Configure ZeroHop on Android
1. Install **[`Zero-Hop-Android.apk`](../../releases/latest/download/Zero-Hop-Android.apk)** on your phone and open **Zero Hop**. *(Future updates install cleanly in place without uninstalling.)*
2. Tap **Tunnel** in the top bar → **`+ Add Tunnel`**:
   - **Profile Name:** e.g. `Home PC` (you can save multiple profiles; ZeroHop remembers and auto-reconnects to the last active tunnel on restart).
   - **Tunnel HTTPS URL:** `https://relay.yourdomain.com`
   - **Relay PSK:** Paste the 64-character hex PSK from Step 1.
   - **Edge Token Headers (optional):** `Header-Name: value` (one per line).
   - Tap **Save & Connect**.
3. Once the status pill turns **🟢 `Connected • <RTT> ms • Exit <IP>`**, browse or tap any OTT Speed Dial shortcut (**JioHotstar**, **SonyLIV**, **FanCode**, **ZEE5**).
4. Tap **Audit** anytime to inspect live leak canaries (`ATYP=DOMAIN` vs `Raw IP == 0`), active `/ws/mux` transport status, Widevine L1 status, and live DRM/Video/HTTP error logs.

---

## ✨ Streaming & Browser Features
- **Multiplexed `/ws/mux` Streaming Engine:** Carries concurrent video segments over **2–3 persistent AEAD WebSockets** (scaling to 3 while video plays) with **4 MiB per-stream credit flow control (`WINDOW_UPDATE`)**, **90s Ping idle refresh**, **single-write `TCP_NODELAY` WebSocket frames**, and a **45-second server-side DNS cache** (automatic `/ws/tunnel` fallback on older servers).
- **OTT & Widevine L1 DRM Ready:** Auto-grants `RESOURCE_PROTECTED_MEDIA_ID`, includes Android WebView Widevine `NotSupportedError` auto-fallback (`distinctiveIdentifier: "optional"`), exempts OTT domains from AdBlock, and locks `Asia/Kolkata` (exit host timezone) + WebRTC blocking at true `document_start`.
- **Video-Only Auto-PiP & Fullscreen Polish:** 1-tap **PiP** button + automatic Picture-in-Picture when going Home *only* while a `<video>` is actively playing, with Rewind 10s / Play-Pause / Forward 10s controls and `FLAG_KEEP_SCREEN_ON`.
- **Smooth Desktop Mode & Multi-Tunnel Profiles:** Zero scroll-zoom jitter in Desktop Mode, encrypted multi-profile tunnel switcher (`AndroidKeyStore`), and clean dark-mode OTT Speed Dial.

---

## 🛡️ Hardening & Leak-Prevention Matrix

| Threat / Escape Vector | How ZeroHop Closes It |
| :--- | :--- |
| **Proxy Drop / Disconnect** | `ProxyController.setProxyOverride("socks5://127.0.0.1:<port>")` with **no direct fallback** + `LoopbackSocks5Server` fail-closed gate (4.5s transient handoff grace window; immediate block on auth/captive-portal/prolonged disconnect). |
| **Local ISP DNS Leaks** | Chromium routes hostnames via SOCKS5 `ATYP=0x03` (`DOMAINNAME`) + live Raw-IP leak canary counter in the **Audit** sheet (`0 = 100% remote DNS`). |
| **UDP / HTTP/3 (QUIC) Bypass** | `ProxyController` disables direct QUIC; SOCKS5 `UDP ASSOCIATE` rejected (`0x07`). |
| **WebRTC / Timezone Leaks** | `WebViewCompat.addDocumentStartJavaScript` disables `RTCPeerConnection` and locks `Intl.DateTimeFormat`, `Date.getTimezoneOffset()`, and `Date.toString()` to the exit server's timezone **before** any page script or iframe runs. |
| **Web-Page Localhost / LAN Port Scans** | Blocked in **3 places**: WebView `shouldInterceptRequest`, Android `LoopbackSocks5Server`, and server `ssrf.go` (`127/8`, RFC 1918, `169.254/16`, `100.64/10`, `::1`, `fc00::/7`) — enforced on every dial even when DNS is cached. |
| **Hotel / Airport Captive Portals** | Fails closed on `NET_CAPABILITY_CAPTIVE_PORTAL`, blocking all tunnel traffic until Wi-Fi login completes. |

---

## 🤖 AI-First Token-Saving Documentation

This repository uses progressive-disclosure AI context files so coding agents spend minimal tokens and preserve all security invariants:
- **[`AGENTS.md`](AGENTS.md)** — Ultra-lean architecture router & standing user requirements.
- **[`docs/ai/PROJECT_STATE.md`](docs/ai/PROJECT_STATE.md)** — Living milestone & session handoff log.
- **[`docs/ai/PROTOCOL_SPEC.md`](docs/ai/PROTOCOL_SPEC.md)** — Byte-level `WSS` (`/ws/status`, `/ws/tunnel`, `/ws/mux` + `WINDOW_UPDATE`) + `HKDF-SHA256` + `AES-256-GCM` contract shared between Go and Kotlin.
- **[`windows-server/AGENTS.md`](windows-server/AGENTS.md)** & **[`android-app/AGENTS.md`](android-app/AGENTS.md)** — Scoped module rules.
- **[`.agents/skills/`](.agents/skills/)** — On-demand runbooks (`build-and-verify`, `leak-audit`).
