<div align="center">

<img src="docs/assets/hero-banner.svg" alt="GeckoHardened — Encrypted GeckoView Android Browser & Windows Relay Service" width="100%" />

<br />

[![Build & Publish Downloads](../../actions/workflows/release.yml/badge.svg)](../../actions/workflows/release.yml)
![Transport](https://img.shields.io/badge/Transport-WSS_%2B_AES--256--GCM-22c55e?style=flat-square)
![Ingress](https://img.shields.io/badge/Zero_Port--Forwarding-Pangolin_%7C_Cloudflare_ZT-38bdf8?style=flat-square)
![Engine](https://img.shields.io/badge/Engine-Mozilla_GeckoView_Hardened-6366f1?style=flat-square)

### Full-featured **Mozilla Firefox Reference Browser (`MPL-2.0`)** hardened to run fail-closed through a zero-port-forwarding **24/7 Self-Healing Relay Server (Windows, Linux & Docker)** over **Pangolin** or **Cloudflare Zero Trust**.

---

## ⬇️ Quick Downloads

| Platform | Package | Direct Download / Pull | Requirements |
| :--- | :--- | :---: | :--- |
| 🤖 **Android (Pixel / ARM64)** | **GeckoHardened Firefox (`arm64-v8a`) — Recommended**<br/><sub>Full Firefox tabs, Widevine DRM video, background keepalive & live tunnel bar</sub> | [![Download ARM64 APK](https://img.shields.io/badge/Download-.APK_(ARM64_Recommended)-22C55E?style=for-the-badge&logo=firefox-browser&logoColor=white)](../../releases/latest/download/GeckoHardened-arm64-v8a.apk) | Pixel 6+ & modern 64-bit Android 8.0+ |
| 🤖 **Android (Universal)** | **GeckoHardened Firefox (Universal APK)**<br/><sub>Includes `arm64-v8a`, `armeabi-v7a`, and `x86_64`</sub> | [![Download Universal APK](https://img.shields.io/badge/Download-.APK_(Universal)-15803D?style=for-the-badge&logo=android&logoColor=white)](../../releases/latest/download/GeckoHardened-android.apk) | Any Android 8.0+ device or emulator |
| 🪟 **Windows Service** | **Relay Executable & Auto-Start Service**<br/><sub>Double-click to install 24/7 `GeckoRelayService` + 30d/180d rotating logs</sub> | [![Download Windows EXE](https://img.shields.io/badge/Download-.EXE_(Windows_x64)-0078D4?style=for-the-badge&logo=windows&logoColor=white)](../../releases/latest/download/gecko-relay-windows-x64.exe) | Windows 10 / 11 / Server (64-bit) |
| 🐧 **Linux (x86_64)** | **Standalone Binary & `systemd` Service**<br/><sub>`sudo ./gecko-relay-linux-amd64 install` for 24/7 `systemd` auto-restart</sub> | [![Download Linux x64](https://img.shields.io/badge/Download-Linux_x86__64-FCC624?style=for-the-badge&logo=linux&logoColor=black)](../../releases/latest/download/gecko-relay-linux-amd64) | Ubuntu / Debian / Proxmox / RHEL (x64) |
| 🐧 **Linux (ARM64)** | **Standalone ARM64 Binary & `systemd` Service**<br/><sub>For Raspberry Pi, Oracle Cloud ARM, or ARM64 servers</sub> | [![Download Linux ARM64](https://img.shields.io/badge/Download-Linux_ARM64-F59E0B?style=for-the-badge&logo=linux&logoColor=black)](../../releases/latest/download/gecko-relay-linux-arm64) | Linux `aarch64` / `arm64` |
| 🐳 **Docker (Multi-Arch)** | **Self-Healing Container (`amd64` + `arm64`)**<br/><sub>`docker pull ghcr.io/f021930c/gecko-relay:latest`</sub> | [![Download Compose](https://img.shields.io/badge/Download-docker--compose.yml-2496ED?style=for-the-badge&logo=docker&logoColor=white)](../../releases/latest/download/docker-compose.yml) | Docker / Docker Compose |
| 🔐 **Checksums** | **Release Notes & `SHA256SUMS.txt`** | [![View Latest Release](https://img.shields.io/badge/Releases-All_Assets_%26_SHA256-334155?style=for-the-badge&logo=github&logoColor=white)](../../releases/latest) | Direct 1-tap download (no login required) |

</div>

---

## 🏗️ How It Works (Zero Port-Forwarding + End-to-End Encrypted)

Even though **Pangolin (Traefik + Newt)** and **Cloudflare Zero Trust Tunnels** terminate outer `HTTPS`/`WSS` at their edge, GeckoHardened wraps every inner WebSocket frame in **HKDF-SHA256 + AES-256-GCM** derived from your private 256-bit `Relay PSK`—so **neither Cloudflare nor your Pangolin proxy host can see which domains you visit**.

```mermaid
flowchart LR
    subgraph Phone["Android Phone (GeckoHardened APK)"]
        GV["Hardened GeckoView\n(YAML prefs + proxy-guard)"]
        Pill["Live Status Pill\n(Connected • RTT • Exit IP)"]
        Socks["127.0.0.1:<port> SOCKS5\n(Per-Boot RFC 1929 Auth)"]
        WSS["OkHttp WSS + AES-256-GCM\n(+ Edge Auth Token Headers)"]
        GV -->|"ATYP=0x03\nRemote DNS"| Socks --> WSS
        Pill <-->|"/ws/status"| WSS
    end

    subgraph Tunnel["Zero-Trust Edge (No Port-Forwarding)"]
        Edge["Pangolin (Traefik/Newt)\nOR Cloudflare Tunnel"]
    end

    subgraph PC["Windows PC"]
        Connector["newt / cloudflared"]
        WinSvc["gecko-relay.exe\n(Windows Service)\n127.0.0.1:8787"]
        Web(("Internet\n(Windows DNS + TCP)"))
        Connector -->|"ws://127.0.0.1:8787"| WinSvc --> Web
    end

    WSS ==>|"wss://your-url/ws/..."| Edge ==> Connector
```

---

## 🚀 3-Minute Setup Guide

### Step 1 — Start the 24/7 Relay Server (Windows, Linux, or Docker)

#### Option A: Windows (Double-Click 24/7 Background Service)
1. Download **[`gecko-relay-windows-x64.exe`](../../releases/latest/download/gecko-relay-windows-x64.exe)** and **double-click it** (click **Yes** on the UAC prompt).
2. It automatically installs to `C:\ProgramData\GeckoRelay\`, migrates any existing `config.json` & PSK, and starts **`GeckoRelayService`** with **Automatic Boot Startup**, **2s Always-Restart Recovery**, a **30s `/healthz` self-watchdog**, and **tiered rotating logs** (`30 days` for daily 10 MB operational logs; `180 days` for crash & security logs).

#### Option B: Linux (`systemd` 24/7 Auto-Restart Service)
```bash
curl -fLO https://github.com/f021930c/gecko-hardened-browser/releases/latest/download/gecko-relay-linux-amd64
chmod +x gecko-relay-linux-amd64
sudo ./gecko-relay-linux-amd64 install
```
- Installs `/usr/local/bin/gecko-relay`, `/etc/gecko-relay/config.json`, `/var/log/gecko-relay/` (30d/180d retention), and enables `gecko-relay.service` (`Restart=always`, `RestartSec=2`, `StartLimitIntervalSec=0`) + prints your **64-char `Relay PSK`**.

#### Option C: Docker / Docker Compose (Multi-Arch `amd64` + `arm64`)
```bash
curl -fLO https://github.com/f021930c/gecko-hardened-browser/releases/latest/download/docker-compose.yml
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

### Step 3 — Configure the Android App & Verify Zero Leaks
1. Install **[`GeckoHardened-android.apk`](../../releases/latest/download/GeckoHardened-android.apk)** on your phone and open **GeckoHardened**.
2. Notice the browser starts **locked fail-closed** until your tunnel connects. Tap **Tunnel** (or the top status pill):
   - **Pangolin / Cloudflare Tunnel URL:** `https://relay.yourdomain.com`
   - **Relay PSK:** Paste the 64-character hex PSK from Step 1.
   - **Edge Auth Token Headers:** Tap **`+ Pangolin Token`**, **`+ CF Service Token`**, **`+ Bearer`**, or **`+ Custom Header`** and enter your token header(s).
   - Tap **Save & Connect**.
3. Once the status pill turns **🟢 `Connected • <RTT> ms • Exit <Windows IP>`**, browse normally!
4. Tap **Audit** in the top bar anytime to inspect live leak canaries (`ATYP=DOMAIN` vs `Raw IP == 0`) and launch built-in IP, DNS, and WebRTC checks inside the app.

---

## 🛡️ Hardening & Leak-Prevention Matrix

| Threat / Escape Vector | How GeckoHardened Closes It |
| :--- | :--- |
| **Proxy Drop / Disconnect** | `network.proxy.failover_direct = false` + `proxy-guard` `failoverTimeout = 0` + `LoopbackSocks5Server` fail-closed gate + full-screen UI lock when `/ws/status` drops. |
| **Local ISP DNS Leaks** | `network.proxy.socks_remote_dns = true` + live `ATYP != 0x03` DNS-leak canary counter in the Android Audit sheet. |
| **DoH / TRR Resolver Mismatch** | `network.trr.mode = 5` (explicitly off by choice) so Gecko never sends DNS to Cloudflare/ISP resolvers behind your back—100% resolves on Windows. |
| **UDP / HTTP/3 (QUIC) Bypass** | `network.http.http3.enabled = false`, `network.http.altsvc.enabled = false`, and SOCKS5 `UDP ASSOCIATE` rejected (`0x07`). |
| **WebRTC / STUN / ICE Leaks** | `media.peerconnection.enabled = false` + `ice.no_host = true` + `ice.proxy_only_if_behind_proxy = true`. |
| **Cross-App Android `127.0.0.1` Hijack** | Per-boot random 128-bit RFC 1929 SOCKS5 credentials generated in memory and pushed privately to `proxy-guard` over GeckoView native messaging. |
| **Web-Page Localhost / LAN Port Scans** | Blocked in **3 places**: `proxy-guard` WebExtension, Android `LoopbackSocks5Server`, and Windows `ssrf.go` (`127/8`, RFC 1918, `169.254/16`, `100.64/10`, `::1`, `fc00::/7`). |
| **Android `Intent` & `DownloadManager` Escapes** | `NavigationDelegate` blocks `intent://`, `market://`, `mailto:`, `tel:`; downloads stream directly from GeckoView's proxied `WebResponse.body` into app storage. |
| **Hotel / Airport Captive Portals** | Fails closed on `NET_CAPABILITY_CAPTIVE_PORTAL`; offers an explicit button launching Android's isolated OS Captive Portal Login sandbox without exposing browser cookies/tabs. |

---

## 🤖 AI-First Token-Saving Documentation

This repository uses progressive-disclosure AI context files so coding agents spend minimal tokens and preserve all security invariants:
- **[`AGENTS.md`](AGENTS.md)** (`CLAUDE.md` compatible) — Ultra-lean architecture router & non-negotiable invariants.
- **[`docs/ai/PROJECT_STATE.md`](docs/ai/PROJECT_STATE.md)** — Living milestone & session handoff log.
- **[`docs/ai/PROTOCOL_SPEC.md`](docs/ai/PROTOCOL_SPEC.md)** — Byte-level `WSS` + `HKDF-SHA256` + `AES-256-GCM` contract shared between Go and Kotlin.
- **[`.agents/skills/`](.agents/skills/)** — On-demand runbooks (`build-and-verify`, `leak-audit`).
