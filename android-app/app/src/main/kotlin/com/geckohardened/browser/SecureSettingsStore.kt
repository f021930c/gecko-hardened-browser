package com.geckohardened.browser

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.geckohardened.relay.EdgeHeader
import com.geckohardened.relay.TunnelEndpointConfig
import org.json.JSONArray
import org.json.JSONObject

/**
 * Stores the user's Pangolin / Cloudflare Tunnel URL, 256-bit Relay PSK,
 * and custom edge authentication headers inside Android Keystore-backed EncryptedSharedPreferences.
 * Includes self-healing recovery if Android Keystore invalidates stale keys across APK reinstalls.
 */
class SecureSettingsStore(context: Context) {
    private val prefs: SharedPreferences = openOrRecoverEncryptedPrefs(context.applicationContext)

    fun loadTunnelConfig(): TunnelEndpointConfig {
        val url = prefs.getString(KEY_SERVER_URL, "") ?: ""
        val psk = prefs.getString(KEY_RELAY_PSK, "") ?: ""
        val rawHeaders = prefs.getString(KEY_EDGE_HEADERS_JSON, "[]") ?: "[]"

        val headers = mutableListOf<EdgeHeader>()
        runCatching {
            val arr = JSONArray(rawHeaders)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val name = obj.optString("name", "").trim()
                val value = obj.optString("value", "").trim()
                if (name.isNotEmpty()) {
                    headers.add(EdgeHeader(name, value))
                }
            }
        }
        return TunnelEndpointConfig(
            serverUrl = url,
            relayPskHex = psk,
            edgeHeaders = headers,
        )
    }

    fun saveTunnelConfig(config: TunnelEndpointConfig) {
        val arr = JSONArray()
        for (h in config.edgeHeaders) {
            if (h.name.isNotBlank()) {
                arr.put(
                    JSONObject()
                        .put("name", h.name.trim())
                        .put("value", h.value.trim()),
                )
            }
        }
        prefs.edit()
            .putString(KEY_SERVER_URL, config.serverUrl.trim())
            .putString(KEY_RELAY_PSK, config.relayPskHex.trim())
            .putString(KEY_EDGE_HEADERS_JSON, arr.toString())
            .apply()
    }

    companion object {
        private const val PREFS_FILE = "gecko_hardened_tunnel_prefs"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_RELAY_PSK = "relay_psk_hex"
        private const val KEY_EDGE_HEADERS_JSON = "edge_headers_json"

        private fun openOrRecoverEncryptedPrefs(ctx: Context): SharedPreferences {
            return try {
                createEncryptedPrefs(ctx)
            } catch (_: Exception) {
                runCatching { ctx.deleteSharedPreferences(PREFS_FILE) }
                createEncryptedPrefs(ctx)
            }
        }

        private fun createEncryptedPrefs(ctx: Context): SharedPreferences {
            val masterKey = MasterKey.Builder(ctx)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            return EncryptedSharedPreferences.create(
                ctx,
                PREFS_FILE,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        }
    }
}
