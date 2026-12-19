package com.geckohardened.relay

import java.net.URI

/**
 * Arbitrary HTTP header attached to WebSocket Upgrade requests for Pangolin
 * or Cloudflare Zero Trust (e.g., CF-Access-Client-Id, P-Access-Token, Authorization).
 */
data class EdgeHeader(
    val name: String,
    val value: String,
)

data class TunnelEndpointConfig(
    val serverUrl: String,
    val relayPskHex: String,
    val edgeHeaders: List<EdgeHeader> = emptyList(),
    val allowCleartextLoopbackTest: Boolean = false,
) {
    fun isComplete(): Boolean =
        serverUrl.isNotBlank() && isValidHexPsk(relayPskHex)

    fun pskBytes(): ByteArray {
        val clean = relayPskHex.trim()
        require(isValidHexPsk(clean)) {
            "Relay PSK must be a 64-character hex string (256-bit key)"
        }
        return hexToBytes(clean)
    }

    /**
     * Normalizes https://... -> wss://... (or http://127.0.0.1 -> ws://127.0.0.1 when testing)
     * and appends the requested endpoint path (/ws/status or /ws/tunnel).
     */
    fun buildWebSocketUrl(endpointPath: String): String {
        val raw = serverUrl.trim().trimEnd('/')
        require(raw.isNotEmpty()) { "Server URL is empty" }
        val withScheme = if ("://" in raw) raw else "https://$raw"
        val uri = URI(withScheme)
        val scheme = (uri.scheme ?: "").lowercase()
        val host = (uri.host ?: "").lowercase()

        val wsScheme = when (scheme) {
            "https", "wss" -> "wss"
            "http", "ws" -> {
                val isLoopback = host == "127.0.0.1" || host == "localhost" || host == "10.0.2.2"
                require(allowCleartextLoopbackTest && isLoopback) {
                    "Cleartext ws:// is forbidden outside local loopback testing; use https:// or wss://"
                }
                "ws"
            }
            else -> throw IllegalArgumentException("Unsupported URL scheme: $scheme")
        }

        val portPart = if (uri.port != -1) ":${uri.port}" else ""
        val basePath = (uri.rawPath ?: "").trimEnd('/')
        val cleanEndpoint = "/" + endpointPath.trimStart('/')
        return "$wsScheme://${uri.host}$portPart$basePath$cleanEndpoint"
    }

    /**
     * OkHttp processes WebSocket requests via http:// or https:// URLs internally.
     */
    fun buildOkHttpUpgradeUrl(endpointPath: String): String {
        val wsUrl = buildWebSocketUrl(endpointPath)
        return when {
            wsUrl.startsWith("wss://") -> "https://" + wsUrl.removePrefix("wss://")
            wsUrl.startsWith("ws://") -> "http://" + wsUrl.removePrefix("ws://")
            else -> wsUrl
        }
    }

    companion object {
        fun isValidHexPsk(hex: String): Boolean {
            val s = hex.trim()
            if (s.length != 64) return false
            return s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        }

        fun hexToBytes(hex: String): ByteArray {
            val clean = hex.trim()
            require(clean.length % 2 == 0) { "Odd hex string length" }
            return ByteArray(clean.length / 2) { i ->
                val hi = Character.digit(clean[i * 2], 16)
                val lo = Character.digit(clean[i * 2 + 1], 16)
                require(hi >= 0 && lo >= 0) { "Invalid hex character" }
                ((hi shl 4) or lo).toByte()
            }
        }

        fun bytesToHex(bytes: ByteArray): String {
            val chars = "0123456789abcdef"
            val out = CharArray(bytes.size * 2)
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                out[i * 2] = chars[v ushr 4]
                out[i * 2 + 1] = chars[v and 0x0F]
            }
            return String(out)
        }
    }
}
