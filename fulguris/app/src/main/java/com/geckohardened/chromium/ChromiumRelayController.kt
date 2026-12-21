package com.geckohardened.chromium

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.geckohardened.relay.EdgeHeader
import com.geckohardened.relay.LoopbackCredentials
import com.geckohardened.relay.LoopbackSocks5Server
import com.geckohardened.relay.TunnelEndpointConfig
import com.geckohardened.relay.TunnelState
import com.geckohardened.relay.WssAeadTunnelClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.KeyStore
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

object ChromiumDebugLog {
    private const val MAX = 150
    private val lock = Any()
    private val entries = ArrayDeque<Entry>(MAX)
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    data class Entry(val ts: String, val cat: String, val isErr: Boolean, val msg: String) {
        fun format(): String = "$ts [$cat] $msg"
    }

    fun record(cat: String, msg: String, isErr: Boolean = false) {
        val clean = msg.replace('\n', ' ').trim().take(360)
        if (clean.isEmpty()) return
        synchronized(lock) {
            if (entries.size >= MAX) entries.removeFirst()
            entries.addLast(Entry(fmt.format(Date()), cat.uppercase(Locale.US), isErr, clean))
        }
    }

    fun count(): Int = synchronized(lock) { entries.size }
    fun errorCount(): Int = synchronized(lock) { entries.count { it.isErr } }
    fun clear() = synchronized(lock) { entries.clear() }
    fun dumpAll(): String = synchronized(lock) {
        if (entries.isEmpty()) "(No debug events yet)" else entries.joinToString("\n") { it.format() }
    }
    fun dumpErrorsOnly(): String = synchronized(lock) {
        val errs = entries.filter { it.isErr }
        if (errs.isEmpty()) "(No errors captured yet)" else errs.joinToString("\n") { it.format() }
    }
}

class ChromiumSettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("chromium_relay_cfg", Context.MODE_PRIVATE)

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val out = ByteBuffer.allocate(1 + cipher.iv.size + ct.size)
            .put(cipher.iv.size.toByte())
            .put(cipher.iv)
            .put(ct)
            .array()
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    private fun decrypt(b64: String): String {
        val raw = Base64.decode(b64, Base64.NO_WRAP)
        val buf = ByteBuffer.wrap(raw)
        val ivLen = buf.get().toInt() and 0xFF
        val iv = ByteArray(ivLen).also { buf.get(it) }
        val ct = ByteArray(buf.remaining()).also { buf.get(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ct), Charsets.UTF_8)
    }

    fun load(): TunnelEndpointConfig {
        val enc = prefs.getString("cfg_blob", null) ?: return TunnelEndpointConfig("", "")
        val jsonStr = runCatching { decrypt(enc) }.getOrNull() ?: return TunnelEndpointConfig("", "")
        return runCatching {
            val obj = JSONObject(jsonStr)
            val hdrs = mutableListOf<EdgeHeader>()
            obj.optJSONArray("edgeHeaders")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val n = item.optString("name", "")
                    val v = item.optString("value", "")
                    if (n.isNotBlank() && v.isNotBlank()) hdrs.add(EdgeHeader(n, v))
                }
            }
            TunnelEndpointConfig(
                serverUrl = obj.optString("serverUrl", ""),
                relayPskHex = obj.optString("relayPskHex", ""),
                edgeHeaders = hdrs,
            )
        }.getOrDefault(TunnelEndpointConfig("", ""))
    }

    fun save(config: TunnelEndpointConfig) {
        val arr = JSONArray()
        config.edgeHeaders.forEach { h ->
            arr.put(JSONObject().put("name", h.name).put("value", h.value))
        }
        val obj = JSONObject()
            .put("serverUrl", config.serverUrl)
            .put("relayPskHex", config.relayPskHex)
            .put("edgeHeaders", arr)
        prefs.edit().putString("cfg_blob", encrypt(obj.toString())).commit()
    }

    companion object {
        private const val KEY_ALIAS = "gecko_hardened_chromium_psk_v1"
    }
}

class ChromiumRelayController private constructor(private val appContext: Context) {

    val settingsStore = ChromiumSettingsStore(appContext)
    val tunnelClient = WssAeadTunnelClient()
    val socksServer = LoopbackSocks5Server(tunnelClient)
    val loopbackCreds: LoopbackCredentials = socksServer.startOnce()

    @Volatile
    var hasEverConnected: Boolean = false

    @Volatile
    var proxyOverrideArmed: Boolean = false

    @Volatile
    var exitTimezone: String = "Asia/Kolkata"

    @Volatile
    var exitOffsetMin: Int = -330

    init {
        val saved = settingsStore.load()
        tunnelClient.updateConfig(saved)
        ChromiumRelayService.sync(appContext, saved.isComplete())
        registerNetworkMonitor()
    }

    fun applyNewConfig(config: TunnelEndpointConfig) {
        settingsStore.save(config)
        tunnelClient.updateConfig(config)
        ChromiumRelayService.sync(appContext, config.isComplete())
    }

    fun observeOnMain(onState: (TunnelState) -> Unit): Job {
        return CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
            tunnelClient.state.collect { state -> onState(state) }
        }
    }

    private fun registerNetworkMonitor() {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                tunnelClient.reconnectIfDisconnected()
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val isCaptive = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
                tunnelClient.notifyCaptivePortal(isCaptive)
                if (!isCaptive) {
                    tunnelClient.reconnectIfDisconnected()
                }
            }
        })
    }

    companion object {
        @Volatile
        private var instance: ChromiumRelayController? = null

        fun get(context: Context): ChromiumRelayController {
            return instance ?: synchronized(this) {
                instance ?: ChromiumRelayController(context.applicationContext).also { instance = it }
            }
        }
    }
}
