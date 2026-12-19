package com.geckohardened.browser

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Process
import android.provider.Settings
import android.util.Log
import com.geckohardened.relay.LoopbackCredentials
import com.geckohardened.relay.LoopbackSocks5Server
import com.geckohardened.relay.WssAeadTunnelClient
import kotlinx.coroutines.CompletableDeferred
import org.json.JSONObject
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.WebExtension
import java.io.File

/**
 * Enforces the strict 4-stage fail-closed startup invariant ONLY in the main UI process:
 * 0. Guard against GeckoView child processes (:tab0..:tab39, :gpu, :socket, :utility, :media)
 * 1. Start LoopbackSocks5Server on 127.0.0.1:0 -> obtain (boundPort, user, pass)
 * 2. Write 0600 geckoview-config.yaml with boundPort and hardened Gecko prefs
 * 3. Create GeckoRuntime singleton with configFilePath(yamlAbsolutePath) & no crash reporter
 * 4. Install built-in proxy-guard WebExtension & wait for native port ACK before any page loads
 */
class BrowserApplication : Application() {

    lateinit var settingsStore: SecureSettingsStore
        private set

    lateinit var tunnelClient: WssAeadTunnelClient
        private set

    lateinit var socksServer: LoopbackSocks5Server
        private set

    lateinit var loopbackCreds: LoopbackCredentials
        private set

    lateinit var geckoRuntime: GeckoRuntime
        private set

    val proxyGuardReady = CompletableDeferred<Unit>()

    @Volatile
    private var captiveNetwork: Network? = null

    override fun onCreate() {
        super.onCreate()

        // CRITICAL GECKOVIEW MULTI-PROCESS INVARIANT:
        // ~2s after startup, GeckoRuntime spawns child service processes (:tab0..:tab39, :gpu,
        // :socket, :utility, :media). Android runs Application.onCreate() in EVERY child process.
        // Calling GeckoRuntime.create() inside a Gecko child process aborts native GeckoThread
        // and fork-bombs child processes, force-closing the app after a few seconds!
        if (!isMainBrowserProcess()) {
            return
        }

        installLocalCrashRecorder()

        settingsStore = SecureSettingsStore(this)
        tunnelClient = WssAeadTunnelClient()
        socksServer = LoopbackSocks5Server(tunnelClient)

        // Stage 1: Bind authenticated 127.0.0.1:0 SOCKS5 relay for the process lifetime
        loopbackCreds = socksServer.startOnce()

        // Stage 2: Write owner-only POSIX geckoview-config.yaml
        val yamlPath = GeckoConfigWriter.writeToInternalStorage(filesDir, loopbackCreds.port)

        // Stage 3: Initialize GeckoRuntime singleton (zero crash reporter, zero remote debug)
        val runtimeSettings = GeckoRuntimeSettings.Builder()
            .configFilePath(yamlPath)
            .aboutConfigEnabled(false)
            .remoteDebuggingEnabled(false)
            .consoleOutput(false)
            .javaScriptEnabled(true)
            .build()

        geckoRuntime = GeckoRuntime.create(this, runtimeSettings)

        // Stage 4: Install & arm built-in proxy-guard WebExtension before any session navigates
        installProxyGuardExtension()

        // Stage 5: Load saved tunnel URL + PSK + Pangolin/Cloudflare headers and connect
        val savedCfg = settingsStore.loadTunnelConfig()
        tunnelClient.updateConfig(savedCfg)

        // Stage 6: Watch network handoffs & captive-portal flags
        registerNetworkMonitor()
    }

    private fun isMainBrowserProcess(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            if (Process.isIsolated()) return false
            val procName = getProcessName()
            return procName == packageName
        }
        // Fallback for API 26-27
        val uidAppId = Process.myUid() % 100_000
        if (uidAppId in 90_000..99_999) return false
        val cmdlineProc = runCatching {
            val raw = File("/proc/self/cmdline").readBytes()
            val len = raw.indexOfFirst { it == 0.toByte() }.let { if (it == -1) raw.size else it }
            String(raw, 0, len, Charsets.UTF_8).trim()
        }.getOrNull()
        if (!cmdlineProc.isNullOrEmpty()) {
            return cmdlineProc == packageName
        }
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val myPid = Process.myPid()
        val matched = am?.runningAppProcesses?.firstOrNull { it.pid == myPid }?.processName
        return matched == null || matched == packageName
    }

    private fun installLocalCrashRecorder() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                File(filesDir, LAST_CRASH_FILE).writeText(
                    "Thread: ${thread.name}\nTime: ${System.currentTimeMillis()}\n" +
                        Log.getStackTraceString(throwable),
                    Charsets.UTF_8,
                )
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    fun readLastCrashLog(): String? {
        val f = File(filesDir, LAST_CRASH_FILE)
        return if (f.exists()) runCatching { f.readText() }.getOrNull() else null
    }

    private fun installProxyGuardExtension() {
        val messageDelegate = object : WebExtension.MessageDelegate {
            override fun onConnect(port: WebExtension.Port) {
                port.setDelegate(
                    object : WebExtension.PortDelegate {
                        override fun onPortMessage(message: Any, port: WebExtension.Port) {
                            val obj = message as? JSONObject ?: return
                            when (obj.optString("type")) {
                                "request_proxy_config" -> pushCredentialsToExtension(port)
                                "proxy_guard_ready" -> {
                                    proxyGuardReady.complete(Unit)
                                }
                            }
                        }
                    },
                )
                pushCredentialsToExtension(port)
            }
        }

        geckoRuntime.webExtensionController
            .ensureBuiltIn(PROXY_GUARD_URI, PROXY_GUARD_ID)
            .accept(
                { extension ->
                    if (extension != null) {
                        extension.setMessageDelegate(messageDelegate, "proxy_config")
                    }
                },
                { err ->
                    Log.e(TAG, "CRITICAL: Failed to load built-in proxy-guard extension", err)
                },
            )
    }

    private fun pushCredentialsToExtension(port: WebExtension.Port) {
        val payload = JSONObject()
            .put("port", loopbackCreds.port)
            .put("username", loopbackCreds.username)
            .put("password", loopbackCreds.password)
        port.postMessage(payload)
    }

    private fun registerNetworkMonitor() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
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
                        captiveNetwork = if (isCaptive) network else null
                        tunnelClient.notifyCaptivePortal(isCaptive)
                    }

                    override fun onAvailable(network: Network) {
                        if (tunnelClient.currentConfig()?.isComplete() == true) {
                            tunnelClient.reconnectNow()
                        }
                    }
                },
            )
        }
    }

    /**
     * Opens Android's system Wi-Fi settings panel so hotel/airport Wi-Fi captive portals
     * can be unlocked via Android's isolated OS portal flow without exposing GeckoView tabs.
     */
    fun launchIsolatedSystemCaptivePortalLogin(): Boolean {
        return runCatching {
            val intent = Intent(Settings.ACTION_WIFI_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            true
        }.getOrDefault(false)
    }

    companion object {
        private const val TAG = "GeckoHardenedApp"
        private const val PROXY_GUARD_URI = "resource://android/assets/extensions/proxy-guard/"
        private const val PROXY_GUARD_ID = "proxy-guard@geckohardened.internal"
        private const val LAST_CRASH_FILE = "last_crash.txt"
    }
}
