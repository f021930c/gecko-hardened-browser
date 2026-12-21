/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.reference.browser.relay

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.geckohardened.relay.EdgeHeader
import com.geckohardened.relay.TunnelEndpointConfig
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Hardware-backed Android Keystore AES-256-GCM settings store with ZERO Google Tink / reflection dependencies.
 * Immune to R8 protobuf obfuscation crashes across cold restarts, with self-healing fallback on Keystore reset.
 */
class SecureSettingsStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)

    fun loadTunnelConfig(): TunnelEndpointConfig {
        val rawJson = readDecryptedPayload() ?: return TunnelEndpointConfig("", "", emptyList())
        return try {
            val root = JSONObject(rawJson)
            val url = root.optString("server_url", "").trim()
            val psk = root.optString("relay_psk_hex", "").trim()
            val headers = mutableListOf<EdgeHeader>()
            val arr = root.optJSONArray("edge_headers") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val name = item.optString("name", "").trim()
                val value = item.optString("value", "").trim()
                if (name.isNotEmpty()) {
                    headers.add(EdgeHeader(name, value))
                }
            }
            TunnelEndpointConfig(
                serverUrl = url,
                relayPskHex = psk,
                edgeHeaders = headers,
            )
        } catch (_: Throwable) {
            TunnelEndpointConfig("", "", emptyList())
        }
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
        val root = JSONObject()
            .put("server_url", config.serverUrl.trim())
            .put("relay_psk_hex", config.relayPskHex.trim())
            .put("edge_headers", arr)
        writeEncryptedPayload(root.toString())
    }

    fun isMatchExitTimezoneEnabled(): Boolean =
        prefs.getBoolean(KEY_MATCH_EXIT_TZ, true)

    fun setMatchExitTimezoneEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_MATCH_EXIT_TZ, enabled).apply()
    }

    private fun readDecryptedPayload(): String? {
        val ivB64 = prefs.getString(KEY_IV, null) ?: return null
        val ctB64 = prefs.getString(KEY_CIPHERTEXT, null) ?: return null
        return try {
            val iv = Base64.decode(ivB64, Base64.NO_WRAP)
            val ct = Base64.decode(ctB64, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (_: Throwable) {
            // Self-heal corrupted ciphertext or invalidated Keystore entry instead of crashing startup
            runCatching { prefs.edit().clear().apply() }
            null
        }
    }

    private fun writeEncryptedPayload(plaintext: String) {
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
            val iv = cipher.iv
            val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            prefs.edit()
                .putString(KEY_IV, Base64.encodeToString(iv, Base64.NO_WRAP))
                .putString(KEY_CIPHERTEXT, Base64.encodeToString(ct, Base64.NO_WRAP))
                .apply()
        } catch (_: Throwable) {
            // Reset Keystore alias and retry once
            runCatching {
                val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                ks.deleteEntry(KEY_ALIAS)
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
                val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
                prefs.edit()
                    .putString(KEY_IV, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
                    .putString(KEY_CIPHERTEXT, Base64.encodeToString(ct, Base64.NO_WRAP))
                    .apply()
            }
        }
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
        if (existing != null) return existing

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "geckohardened_tunnel_aes256_v2"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val PREFS_FILE = "geckohardened_keystore_prefs_v2"
        private const val KEY_IV = "aes_gcm_iv"
        private const val KEY_CIPHERTEXT = "aes_gcm_ct"
        private const val KEY_MATCH_EXIT_TZ = "match_exit_timezone"
    }
}
