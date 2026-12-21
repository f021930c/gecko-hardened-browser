/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.reference.browser.relay

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.provider.Settings
import android.util.Log
import com.geckohardened.relay.LoopbackCredentials
import com.geckohardened.relay.LoopbackSocks5Server
import com.geckohardened.relay.WssAeadTunnelClient
import kotlinx.coroutines.CompletableDeferred
import org.json.JSONObject
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.WebExtension

/**
 * Process-wide coordinator bridging Mozilla Reference Browser's GeckoRuntime to our
 * authenticated 127.0.0.1 SOCKS5 loopback relay and WSS + AES-256-GCM Windows server tunnel.
 */
class RelayController private constructor(private val appContext: Context) {

    val settingsStore = SecureSettingsStore(appContext)
    val tunnelClient = WssAeadTunnelClient()
    val socksServer = LoopbackSocks5Server(tunnelClient)
    val loopbackCreds: LoopbackCredentials = socksServer.startOnce()
    val proxyGuardReady = CompletableDeferred<Unit>()

    @Volatile
    var hasEverConnected: Boolean = false

    @Volatile
    private var yamlConfigPath: String? = null

    @Volatile
    private var extensionPort: WebExtension.Port? = null

    @Volatile
    private var latestExitTimezone: String = ""

    @Volatile
    private var latestExitOffsetMin: Int? = null

    init {
        val saved = settingsStore.loadTunnelConfig()
        tunnelClient.updateConfig(saved)
        RelayForegroundService.syncWithConfig(appContext, saved.isComplete())
        registerNetworkMonitor()
    }

    fun applyNewConfig(config: com.geckohardened.relay.TunnelEndpointConfig) {
        settingsStore.saveTunnelConfig(config)
        tunnelClient.updateConfig(config)
        RelayForegroundService.syncWithConfig(appContext, config.isComplete())
    }

    @Synchronized
    fun prepareGeckoConfigFile(): String {
        val existing = yamlConfigPath
        if (existing != null) return existing
        val written = GeckoConfigWriter.writeToInternalStorage(appContext.filesDir, loopbackCreds.port)
        yamlConfigPath = written
        return written
    }

    fun attachProxyGuardExtension(runtime: GeckoRuntime) {
        val messageDelegate = object : WebExtension.MessageDelegate {
            override fun onConnect(port: WebExtension.Port) {
                extensionPort = port
                port.setDelegate(
                    object : WebExtension.PortDelegate {
                        override fun onPortMessage(message: Any, port: WebExtension.Port) {
                            val obj = message as? JSONObject ?: return
                            when (obj.optString("type")) {
                                "request_proxy_config" -> {
                                    pushCredentials(port)
                                    pushCurrentTimezonePolicy()
                                }
                                "proxy_guard_ready" -> {
                                    proxyGuardReady.complete(Unit)
                                    pushCurrentTimezonePolicy()
                                }
                                "debug_event" -> {
                                    RelayDebugLog.record(
                                        category = obj.optString("category", "DBG"),
                                        message = obj.optString("message", ""),
                                        isError = obj.optBoolean("is_error", false),
                                    )
                                }
                            }
                        }

                        override fun onDisconnect(port: WebExtension.Port) {
                            if (extensionPort === port) {
                                extensionPort = null
                            }
                        }
                    },
                )
                pushCredentials(port)
                pushCurrentTimezonePolicy()
            }
        }

        runtime.webExtensionController
            .ensureBuiltIn(PROXY_GUARD_URI, PROXY_GUARD_ID)
            .accept(
                { extension ->
                    if (extension != null) {
                        extension.setMessageDelegate(messageDelegate, "proxy_config")
                        runtime.webExtensionController.setAllowedInPrivateBrowsing(extension, true)
                    }
                    proxyGuardReady.complete(Unit)
                },
                { err ->
                    Log.e(TAG, "Failed to install built-in proxy-guard extension", err)
                    proxyGuardReady.complete(Unit)
                },
            )
    }

    fun syncExitTimezoneToExtension(timezone: String, offsetMin: Int?) {
        latestExitTimezone = timezone
        latestExitOffsetMin = offsetMin
        pushCurrentTimezonePolicy()
    }

    fun pushCurrentTimezonePolicy() {
        val port = extensionPort ?: return
        val enabled = settingsStore.isMatchExitTimezoneEnabled() && latestExitTimezone.isNotBlank()
        val msg = JSONObject()
            .put("type", "timezone_sync")
            .put("enabled", enabled)
            .put("timezone", latestExitTimezone)
        if (latestExitOffsetMin != null) {
            msg.put("offsetMin", latestExitOffsetMin!!)
        }
        runCatching { port.postMessage(msg) }
    }

    private fun pushCredentials(port: WebExtension.Port) {
        val payload = JSONObject()
            .put("port", loopbackCreds.port)
            .put("username", loopbackCreds.username)
            .put("password", loopbackCreds.password)
        port.postMessage(payload)
    }

    private fun registerNetworkMonitor() {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        runCatching {
            cm.registerDefaultNetworkCallback(
                object : ConnectivityManager.NetworkCallback() {
                    override fun onCapabilitiesChanged(
                        network: Network,
                        networkCapabilities: NetworkCapabilities,
                    ) {
                        val isCaptive = networkCapabilities.hasCapability(
                            NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL,
                        )
                        tunnelClient.notifyCaptivePortal(isCaptive)
                    }

                    override fun onAvailable(network: Network) {
                        // Crucial: only reconnect if disconnected/blocked; never abort an active handshake!
                        tunnelClient.reconnectIfDisconnected()
                    }
                },
            )
        }
    }

    fun launchSystemWifiSettings(): Boolean {
        return runCatching {
            val intent = Intent(Settings.ACTION_WIFI_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    companion object {
        private const val TAG = "GeckoHardenedRelay"
        private const val PROXY_GUARD_URI = "resource://android/assets/extensions/proxy-guard/"
        private const val PROXY_GUARD_ID = "proxy-guard@geckohardened.internal"

        @Volatile
        private var instance: RelayController? = null

        fun get(context: Context): RelayController {
            return instance ?: synchronized(this) {
                instance ?: RelayController(context.applicationContext).also { instance = it }
            }
        }
    }
}
