package com.geckohardened.chromium

import android.annotation.SuppressLint
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.geckohardened.relay.TunnelState
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.ByteArrayInputStream

class ChromiumBrowserActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var urlInput: EditText
    private lateinit var fullscreenContainer: FrameLayout
    private lateinit var topHeader: View
    private lateinit var bottomBar: View
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var desktopMode = false
    private var pendingUrl: String? = null

    inner class DebugBridge {
        @JavascriptInterface
        fun log(cat: String, msg: String, isErr: Boolean) {
            ChromiumDebugLog.record(cat, msg, isErr)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_chromium)

        val barBg = Color.parseColor("#101726")
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(barBg),
            navigationBarStyle = SystemBarStyle.dark(barBg),
        )
        val rootView = findViewById<View>(android.R.id.content)
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(sys.left, sys.top, sys.right, sys.bottom)
            insets
        }

        topHeader = findViewById(R.id.topTunnelHeader)
        bottomBar = findViewById(R.id.bottomBar)
        fullscreenContainer = findViewById(R.id.fullscreenContainer)
        urlInput = findViewById(R.id.urlInput)
        webView = findViewById(R.id.webView)

        val relay = ChromiumRelayController.get(this)

        // Configure WebView hardened settings & Widevine DRM support
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            setGeolocationEnabled(false)
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
        }
        webView.addJavascriptInterface(DebugBridge(), "__geckoChromiumDbg")

        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_JAVASCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(
                webView,
                buildDocumentStartGuardScript(relay),
                setOf("http://*/*", "https://*/*"),
            )
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val u = request?.url ?: return true
                val scheme = u.scheme?.lowercase() ?: ""
                if (scheme != "http" && scheme != "https") {
                    ChromiumDebugLog.record("GUARD", "Blocked external scheme: $u", true)
                    return true
                }
                return false
            }

            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val u = request?.url ?: return null
                if (isForbiddenLocalHost(u.host ?: "")) {
                    ChromiumDebugLog.record("SSRF", "Blocked local host: ${u.host}", true)
                    return WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                }
                return null
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!url.isNullOrBlank() && !urlInput.hasFocus()) {
                    urlInput.setText(url)
                }
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (request != null) {
                    ChromiumDebugLog.record("HTTP", "ERR ${error?.description} ${request.url}", true)
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                val allow = request.resources.filter {
                    it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID
                }.toTypedArray()
                if (allow.isNotEmpty()) {
                    ChromiumDebugLog.record("DRM", "Granted PROTECTED_MEDIA_ID for ${request.origin}", false)
                    request.grant(allow)
                } else {
                    request.deny()
                }
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view == null) return
                customView = view
                customViewCallback = callback
                fullscreenContainer.removeAllViews()
                fullscreenContainer.addView(view)
                fullscreenContainer.visibility = View.VISIBLE
                topHeader.visibility = View.GONE
                bottomBar.visibility = View.GONE
            }

            override fun onHideCustomView() {
                fullscreenContainer.removeAllViews()
                fullscreenContainer.visibility = View.GONE
                customView = null
                customViewCallback?.onCustomViewHidden()
                customViewCallback = null
                topHeader.visibility = View.VISIBLE
                bottomBar.visibility = View.VISIBLE
            }
        }

        setupControls(relay)
        armFailClosedProxy(relay)
        observeTunnelState(relay)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (customView != null) {
                    webView.webChromeClient?.onHideCustomView()
                } else if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun armFailClosedProxy(relay: ChromiumRelayController) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            ChromiumDebugLog.record("PROXY", "WebView PROXY_OVERRIDE unsupported on this device", true)
            return
        }
        val proxyConfig = ProxyConfig.Builder()
            .addProxyRule("socks5://127.0.0.1:${relay.loopbackCreds.port}")
            .build()
        ProxyController.getInstance().setProxyOverride(
            proxyConfig,
            ContextCompat.getMainExecutor(this),
        ) {
            relay.proxyOverrideArmed = true
            ChromiumDebugLog.record("PROXY", "Fail-closed socks5://127.0.0.1:${relay.loopbackCreds.port} armed", false)
            pendingUrl?.let { u ->
                pendingUrl = null
                webView.loadUrl(u)
            }
        }
    }

    private fun loadUserQuery(raw: String) {
        val q = raw.trim()
        if (q.isEmpty()) return
        val target = when {
            q.startsWith("http://", ignoreCase = true) || q.startsWith("https://", ignoreCase = true) -> q
            !q.contains(' ') && q.contains('.') -> "https://$q"
            else -> "https://www.google.com/search?q=${Uri.encode(q)}"
        }
        val relay = ChromiumRelayController.get(this)
        if (!relay.proxyOverrideArmed) {
            pendingUrl = target
            return
        }
        webView.loadUrl(target)
    }

    private fun setupControls(relay: ChromiumRelayController) {
        urlInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                loadUserQuery(urlInput.text.toString())
                urlInput.clearFocus()
                true
            } else {
                false
            }
        }
        findViewById<Button>(R.id.btnBack).setOnClickListener {
            if (webView.canGoBack()) webView.goBack()
        }
        findViewById<Button>(R.id.btnReload).setOnClickListener {
            webView.reload()
        }
        val btnDesktop = findViewById<Button>(R.id.btnDesktop)
        btnDesktop.setOnClickListener {
            desktopMode = !desktopMode
            btnDesktop.text = if (desktopMode) "PC:ON" else "PC:OFF"
            btnDesktop.setTextColor(Color.parseColor(if (desktopMode) "#38BDF8" else "#94A3B8"))
            webView.settings.userAgentString = if (desktopMode) {
                "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"
            } else {
                null
            }
            webView.reload()
        }
        findViewById<View>(R.id.statusPill).setOnClickListener { ChromiumDialogs.showTunnelSettings(this) }
        findViewById<Button>(R.id.btnTunnel).setOnClickListener { ChromiumDialogs.showTunnelSettings(this) }
        findViewById<Button>(R.id.btnConfigureOverlay).setOnClickListener { ChromiumDialogs.showTunnelSettings(this) }
        findViewById<Button>(R.id.btnAudit).setOnClickListener {
            ChromiumDialogs.showAudit(this) { url -> loadUserQuery(url) }
        }
    }

    private fun observeTunnelState(relay: ChromiumRelayController) {
        val dot = findViewById<View>(R.id.statusDot)
        val txt = findViewById<TextView>(R.id.statusText)
        val overlay = findViewById<View>(R.id.failClosedOverlay)
        val overlayTitle = findViewById<TextView>(R.id.overlayTitle)
        val overlaySub = findViewById<TextView>(R.id.overlaySubtitle)

        lifecycleScope.launch {
            relay.tunnelClient.state.collectLatest { state ->
                when (state) {
                    is TunnelState.Unconfigured -> {
                        relay.hasEverConnected = false
                        dot.setBackgroundColor(Color.parseColor("#EF4444"))
                        txt.text = "Unconfigured — Tap Tunnel"
                        overlay.visibility = View.VISIBLE
                        overlayTitle.text = "Configure Encrypted Relay"
                        overlaySub.text = "Enter your Pangolin/Cloudflare URL and 64-hex Relay PSK."
                    }
                    is TunnelState.Connecting -> {
                        dot.setBackgroundColor(Color.parseColor("#F59E0B"))
                        txt.text = "Connecting (${state.attempt})…"
                        if (!relay.hasEverConnected) {
                            overlay.visibility = View.VISIBLE
                            overlayTitle.text = "Connecting to Encrypted Relay…"
                            overlaySub.text = state.serverUrl
                        } else {
                            overlay.visibility = View.GONE
                        }
                    }
                    is TunnelState.Connected -> {
                        relay.hasEverConnected = true
                        if (state.serverTimezone.isNotBlank()) {
                            relay.exitTimezone = state.serverTimezone
                            state.serverTzOffsetMin?.let { relay.exitOffsetMin = it }
                        }
                        dot.setBackgroundColor(Color.parseColor("#22C55E"))
                        txt.text = "Connected • ${state.rttMs} ms • ${state.exitIp}"
                        overlay.visibility = View.GONE
                        if (webView.url.isNullOrBlank()) {
                            loadUserQuery("https://www.google.com")
                        }
                    }
                    is TunnelState.Blocked -> {
                        ChromiumDebugLog.record("TUNNEL", "Blocked: ${state.reason}", true)
                        dot.setBackgroundColor(Color.parseColor("#EF4444"))
                        txt.text = state.httpCode?.let { "Blocked ($it)" } ?: "Reconnecting…"
                        if (!relay.hasEverConnected || state.httpCode != null || state.isCaptivePortal) {
                            overlay.visibility = View.VISIBLE
                            overlayTitle.text = "Tunnel Blocked (Fail-Closed)"
                            overlaySub.text = state.reason
                        } else {
                            overlay.visibility = View.GONE
                        }
                    }
                }
            }
        }
    }

    private fun buildDocumentStartGuardScript(relay: ChromiumRelayController): String {
        val tz = relay.exitTimezone.ifBlank { "Asia/Kolkata" }
        val offset = relay.exitOffsetMin
        return """
            (function() {
              try {
                // 1. Block WebRTC IP/STUN leaks
                ["RTCPeerConnection", "webkitRTCPeerConnection", "mozRTCPeerConnection"].forEach(function(k) {
                  if (k in window) {
                    Object.defineProperty(window, k, {
                      value: function() { throw new Error("WebRTC disabled for leak protection"); },
                      configurable: false
                    });
                  }
                });
                // 2. Sync browser timezone to exit relay
                var TARGET_TZ = "$tz";
                var TARGET_OFF = $offset;
                var OrigDTF = Intl.DateTimeFormat;
                function PatchedDTF(locales, options) {
                  var opts = Object.assign({}, options || {});
                  if (!opts.timeZone) opts.timeZone = TARGET_TZ;
                  return new OrigDTF(locales, opts);
                }
                PatchedDTF.prototype = OrigDTF.prototype;
                PatchedDTF.supportedLocalesOf = OrigDTF.supportedLocalesOf.bind(OrigDTF);
                Intl.DateTimeFormat = PatchedDTF;
                Date.prototype.getTimezoneOffset = function() { return TARGET_OFF; };
                // 3. Capture JS / DRM / Video errors
                var dbg = function(cat, msg, err) {
                  try { window.__geckoChromiumDbg && window.__geckoChromiumDbg.log(cat, location.hostname + ": " + msg, !!err); } catch (_) {}
                };
                window.addEventListener("error", function(e) {
                  if (e && e.message) dbg("JS", e.message, true);
                }, true);
                document.addEventListener("error", function(e) {
                  var el = e && e.target;
                  if (el && el.tagName === "VIDEO" && el.error) {
                    dbg("VIDEO", "ERR " + el.error.code + ": " + (el.error.message || ""), true);
                  }
                }, true);
                document.addEventListener("playing", function(e) {
                  var el = e && e.target;
                  if (el && el.tagName === "VIDEO") dbg("VIDEO", "playing " + el.videoWidth + "x" + el.videoHeight, false);
                }, true);
              } catch (_) {}
            })();
        """.trimIndent()
    }

    private fun isForbiddenLocalHost(host: String): Boolean {
        val h = host.trim().lowercase().removePrefix("[").removeSuffix("]")
        if (h == "localhost" || h.endsWith(".localhost") || h == "::1" || h == "0.0.0.0") return true
        val parts = h.split('.')
        if (parts.size == 4 && parts.all { it.toIntOrNull() != null }) {
            val a = parts[0].toInt()
            val b = parts[1].toInt()
            if (a == 127 || a == 10 || a == 0) return true
            if (a == 169 && b == 254) return true
            if (a == 192 && b == 168) return true
            if (a == 172 && b in 16..31) return true
            if (a == 100 && b in 64..127) return true
        }
        return h.startsWith("fe80:") || h.startsWith("fc") || h.startsWith("fd")
    }
}
