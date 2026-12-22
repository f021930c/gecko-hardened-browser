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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.KeyStore
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class TunnelProfile(
    val id: String,
    val name: String,
    val config: TunnelEndpointConfig,
)

data class TunnelStoreState(
    val activeId: String,
    val profiles: List<TunnelProfile>,
) {
    fun activeProfile(): TunnelProfile? =
        profiles.firstOrNull { it.id == activeId } ?: profiles.firstOrNull()
}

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

    fun loadStoreState(): TunnelStoreState {
        // 1. Check multi-profile store first
        val multiEnc = prefs.getString("profiles_blob", null)
        if (multiEnc != null) {
            val jsonStr = runCatching { decrypt(multiEnc) }.getOrNull()
            if (jsonStr != null) {
                val parsed = runCatching {
                    val root = JSONObject(jsonStr)
                    val activeId = root.optString("activeId", "")
                    val arr = root.optJSONArray("profiles") ?: JSONArray()
                    val list = mutableListOf<TunnelProfile>()
                    for (i in 0 until arr.length()) {
                        val p = arr.optJSONObject(i) ?: continue
                        val hdrs = mutableListOf<EdgeHeader>()
                        p.optJSONArray("edgeHeaders")?.let { hArr ->
                            for (j in 0 until hArr.length()) {
                                val item = hArr.optJSONObject(j) ?: continue
                                val n = item.optString("name", "")
                                val v = item.optString("value", "")
                                if (n.isNotBlank() && v.isNotBlank()) hdrs.add(EdgeHeader(n, v))
                            }
                        }
                        list.add(
                            TunnelProfile(
                                id = p.optString("id", UUID.randomUUID().toString()),
                                name = p.optString("name", "Tunnel ${i + 1}"),
                                config = TunnelEndpointConfig(
                                    serverUrl = p.optString("serverUrl", ""),
                                    relayPskHex = p.optString("relayPskHex", ""),
                                    edgeHeaders = hdrs,
                                ),
                            ),
                        )
                    }
                    TunnelStoreState(activeId, list)
                }.getOrNull()
                if (parsed != null) return parsed
            }
        }

        // 2. Auto-migrate legacy single-tunnel config if present
        val legacy = loadLegacySingle()
        if (legacy.isComplete()) {
            val p = TunnelProfile(id = "default", name = "Default Tunnel", config = legacy)
            val state = TunnelStoreState(activeId = p.id, profiles = listOf(p))
            saveStoreState(state)
            return state
        }
        return TunnelStoreState(activeId = "", profiles = emptyList())
    }

    fun saveStoreState(state: TunnelStoreState) {
        val arr = JSONArray()
        state.profiles.forEach { p ->
            val hdrArr = JSONArray()
            p.config.edgeHeaders.forEach { h ->
                hdrArr.put(JSONObject().put("name", h.name).put("value", h.value))
            }
            arr.put(
                JSONObject()
                    .put("id", p.id)
                    .put("name", p.name)
                    .put("serverUrl", p.config.serverUrl)
                    .put("relayPskHex", p.config.relayPskHex)
                    .put("edgeHeaders", hdrArr),
            )
        }
        val root = JSONObject()
            .put("activeId", state.activeId)
            .put("profiles", arr)
        prefs.edit().putString("profiles_blob", encrypt(root.toString())).commit()
    }

    private fun loadLegacySingle(): TunnelEndpointConfig {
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

    @Volatile
    var activeProfileName: String = ""

    @Volatile
    var isVideoPlaying: Boolean = false
        private set

    private val videoPlayingFlow = MutableStateFlow(false)

    init {
        val state = settingsStore.loadStoreState()
        val active = state.activeProfile()
        if (active != null) {
            activeProfileName = active.name
            tunnelClient.updateConfig(active.config)
            ChromiumRelayService.sync(appContext, active.config.isComplete())
        } else {
            ChromiumRelayService.sync(appContext, false)
        }
        registerNetworkMonitor()
    }

    fun selectProfile(profileId: String) {
        val st = settingsStore.loadStoreState()
        val target = st.profiles.firstOrNull { it.id == profileId } ?: return
        settingsStore.saveStoreState(st.copy(activeId = target.id))
        activeProfileName = target.name
        tunnelClient.updateConfig(target.config)
        ChromiumRelayService.sync(appContext, target.config.isComplete())
    }

    fun upsertProfile(profile: TunnelProfile, activate: Boolean = true) {
        val st = settingsStore.loadStoreState()
        val next = st.profiles.toMutableList()
        val idx = next.indexOfFirst { it.id == profile.id }
        if (idx >= 0) next[idx] = profile else next.add(profile)
        val nextActiveId = if (activate || st.activeId.isBlank()) profile.id else st.activeId
        settingsStore.saveStoreState(TunnelStoreState(nextActiveId, next))
        if (nextActiveId == profile.id) {
            activeProfileName = profile.name
            tunnelClient.updateConfig(profile.config)
            ChromiumRelayService.sync(appContext, profile.config.isComplete())
        }
    }

    fun deleteProfile(profileId: String) {
        val st = settingsStore.loadStoreState()
        val next = st.profiles.filterNot { it.id == profileId }
        val nextActive = if (st.activeId == profileId) next.firstOrNull()?.id.orEmpty() else st.activeId
        settingsStore.saveStoreState(TunnelStoreState(nextActive, next))
        val active = next.firstOrNull { it.id == nextActive }
        if (active != null) {
            activeProfileName = active.name
            tunnelClient.updateConfig(active.config)
            ChromiumRelayService.sync(appContext, active.config.isComplete())
        } else {
            activeProfileName = ""
            tunnelClient.updateConfig(TunnelEndpointConfig("", ""))
            ChromiumRelayService.sync(appContext, false)
        }
    }

    fun observeOnMain(onState: (TunnelState) -> Unit): Job {
        return CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
            tunnelClient.state.collect { state -> onState(state) }
        }
    }

    fun setVideoPlaying(playing: Boolean) {
        isVideoPlaying = playing
        videoPlayingFlow.value = playing
        tunnelClient.setVideoStreamingActive(playing)
    }

    fun observeVideoPlayingOnMain(onChanged: (Boolean) -> Unit): Job {
        return CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
            videoPlayingFlow.collect { playing -> onChanged(playing) }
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
