# WSS + Inner AES-256-GCM Relay Protocol Specification (`v1`)

> **Single Source of Truth** for byte-level parity between `windows-server/internal/crypto` + `server` (Go) and `android-app/relay` (Kotlin). Never modify framing in one language without updating the other and running cross-language test vectors.

## 1. Transport & Edge Headers

- **Base URL normalization:**
  - `https://host[:port][/base]` -> `wss://host[:port][/base]`
  - `http://host[:port][/base]` -> `ws://host[:port][/base]` (permitted **only** for `127.0.0.1` / `localhost` integration tests; rejected in production mode unless `allowCleartextLoopbackTest` is enabled).
- **Endpoints:**
  - Control & Live Status WebSocket: `<wss_base>/ws/status`
  - Multiplex-free Data Stream WebSocket (1 WS per SOCKS5 TCP `CONNECT`): `<wss_base>/ws/tunnel`
- **HTTP Upgrade Authentication Headers:**
  1. **User-Configured Edge Headers** (attached verbatim for Pangolin / Cloudflare Zero Trust, e.g., `CF-Access-Client-Id`, `CF-Access-Client-Secret`, `P-Access-Token`, `Authorization`).
  2. **Origin Pre-Auth Proof (Blocks unauthorized WebSocket upgrades before crypto state allocation):**
     - `X-Relay-Timestamp`: Unix epoch seconds (ASCII decimal). Server rejects if `abs(now - ts) > 300` seconds.
     - `X-Relay-Nonce`: 16 random bytes encoded as 32 lowercase hex chars.
     - `X-Relay-Auth`: Lowercase hex of `HMAC-SHA256(key = psk_bytes, msg = "<METHOD>\n<PATH>\n<TIMESTAMP>\n<NONCE_HEX>")`
       - Example message string: `"GET\n/ws/tunnel\n1734633000\n0123456789abcdef0123456789abcdef"`
     - **PSK encoding:** `relay_psk` is a 64-character hex string representing 32 raw bytes (256 bits). Both Go and Kotlin decode the hex string into `psk_bytes` (32 bytes).
  3. **Failure HTTP Codes (Pre-Upgrade):**
     - `302` / `307`: Redirect to login (typically Cloudflare Access or Pangolin SSO intercepting missing/invalid edge token headers).
     - `401 Unauthorized`: Missing/invalid `X-Relay-Auth` or timestamp skew > 300s.
     - `502` / `503` / `504`: Edge reachable, but `gecko-relay.exe` on Windows is stopped or unreachable.

---

## 2. Per-WebSocket Session Key Derivation & AEAD Framing

Every upgraded WebSocket connection (`/ws/status` and `/ws/tunnel`) immediately performs a **1-RTT Binary Nonce Exchange** before any encrypted frames are sent:

1. **Client -> Server (Binary WS Message #1):** `client_salt` = `32` cryptographically random bytes.
2. **Server -> Client (Binary WS Message #1):** `server_salt` = `32` cryptographically random bytes.
3. **HKDF-SHA256 Key Derivation (RFC 5869):**
   - `ikm` = `psk_bytes` (32 bytes)
   - `salt` = `client_salt || server_salt` (64 bytes)
   - `c2s_key` (32 bytes) = `HKDF-Expand(HKDF-Extract(salt, ikm), info = "gecko-relay-v1-c2s", len = 32)`
   - `s2c_key` (32 bytes) = `HKDF-Expand(HKDF-Extract(salt, ikm), info = "gecko-relay-v1-s2c", len = 32)`
4. **Encrypted Binary WebSocket Frame Format (All subsequent WS messages):**
   - Cipher: **AES-256-GCM** (12-byte nonce, 16-byte authentication tag).
   - Strict monotonic sequence counter per direction (`seq` starts at `0` for the first encrypted WS frame in that direction, increments by `1` per frame; max `2^64 - 1`).
   - **12-byte GCM Nonce construction:** `[0x00, 0x00, 0x00, 0x00]` (4 zero bytes) `||` `uint64_be(seq)` (8-byte big-endian sequence number).
   - **AAD (Associated Data):** `uint64_be(seq)` (8 bytes) — prevents frame reordering, replay, or dropping!
   - **Wire payload of each Binary WebSocket message:**
     ```text
     +------------------------+-------------------------------------------+
     | seq (8 bytes, uint64BE)| AES-256-GCM(key, nonce, plaintext, aad)   |
     +------------------------+-------------------------------------------+
     ```
     *(Receiver checks `frame_seq == expected_seq`; on mismatch or GCM tag failure, closes WebSocket immediately with `1008 Policy Violation`.)*

---

## 3. `/ws/status` Plaintext JSON Messages (Inside AEAD Frames)

After the 32-byte salt exchange, all frames on `/ws/status` are UTF-8 JSON objects encrypted inside Section 2 AEAD frames:

- **Client Ping (sent immediately on connect and every 15s):**
  ```json
  { "type": "ping", "client_time_ms": 1734633000123 }
  ```
- **Server Pong / Status Snapshot:**
  ```json
  {
    "type": "pong",
    "client_time_ms": 1734633000123,
    "server_version": "2.2.0",
    "exit_ip": "203.0.113.42",
    "hostname": "WIN-DESKTOP",
    "timezone": "Asia/Kolkata",
    "tz_offset_min": -330,
    "active_streams": 4,
    "uptime_sec": 8640
  }
  ```

---

## 4. `/ws/tunnel` Plaintext Inner Stream Protocol (Inside AEAD Frames)

After the 32-byte salt exchange, `/ws/tunnel` carries a single TCP stream formatted inside AEAD frames:

1. **Client Connect Request (Encrypted Frame `seq = 0`, Client -> Server):**
   ```text
   +---------+---------------+------------------------+--------------------+
   | cmd(1B) | host_len (1B) | host (UTF-8, 1..255 B) | port (2B, uint16BE)|
   +---------+---------------+------------------------+--------------------+
   ```
   - `cmd`: `0x01` = TCP `CONNECT`.
   - `host`: Domain name (from SOCKS5 `ATYP=0x03`) or IP literal string.
2. **Server Connect Reply (Encrypted Frame `seq = 0`, Server -> Client):**
   ```text
   +------------+----------------+-----------------------------------+
   | status(1B) | msg_len (2B BE)| optional error UTF-8 (0..1024 B)  |
   +------------+----------------+-----------------------------------+
   ```
   - `status`:
     - `0x00` = Connected (data relay begins immediately)
     - `0x01` = General dial failure
     - `0x02` = Blocked by Windows SSRF / loopback / LAN policy
     - `0x04` = Remote DNS resolution failed
3. **Bidirectional Data Relay (Encrypted Frames `seq >= 1`):**
   - Plaintext inside each AEAD frame is `[frame_type (1B)] || [payload]`:
     - `0x00`: Raw TCP data chunk (`1..32768` bytes).
     - `0x01`: Clean EOF / half-close (`0` payload bytes), followed by normal WebSocket close (`1000`).
