/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.reference.browser

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.util.AttributeSet
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.geckohardened.relay.TunnelState
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import mozilla.components.browser.state.action.SearchAction
import mozilla.components.browser.state.state.WebExtensionState
import mozilla.components.browser.state.state.selectedOrDefaultSearchEngine
import mozilla.components.concept.engine.EngineView
import mozilla.components.feature.intent.ext.EXTRA_SESSION_ID
import mozilla.components.lib.crash.Crash
import mozilla.components.support.base.feature.ActivityResultHandler
import mozilla.components.support.base.feature.UserInteractionHandler
import mozilla.components.support.base.log.logger.Logger
import mozilla.components.support.ktx.android.view.setSystemBarsBackground
import mozilla.components.support.ktx.android.view.setupPersistentInsets
import mozilla.components.support.utils.SafeIntent
import mozilla.components.support.webextensions.WebExtensionPopupObserver
import org.mozilla.reference.browser.addons.WebExtensionActionPopupActivity
import org.mozilla.reference.browser.browser.BrowserFragment
import org.mozilla.reference.browser.browser.CrashIntegration
import org.mozilla.reference.browser.ext.components
import org.mozilla.reference.browser.relay.DiagnosticsDialog
import org.mozilla.reference.browser.relay.RelayController
import org.mozilla.reference.browser.relay.RelayDebugLog
import org.mozilla.reference.browser.relay.TunnelSettingsDialog

/** Activity that holds the [BrowserFragment] and live Encrypted Relay status header. */
open class BrowserActivity : AppCompatActivity() {
    private lateinit var crashIntegration: CrashIntegration

    private val sessionId: String?
        get() = SafeIntent(intent).getStringExtra(EXTRA_SESSION_ID)

    private val webExtensionPopupObserver by lazy {
        WebExtensionPopupObserver(components.core.store, ::openPopup)
    }

    open fun createBrowserFragment(sessionId: String?): Fragment = BrowserFragment.create(sessionId)

    override fun onCreate(savedInstanceState: Bundle?) {
        setContentView(R.layout.activity_browser)
        super.onCreate(savedInstanceState)

        val barBg = Color.parseColor("#101726")
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(barBg),
            navigationBarStyle = SystemBarStyle.dark(barBg),
        )
        window.setupPersistentInsets()
        window.setSystemBarsBackground(statusBarColor = barBg, navigationBarColor = barBg)

        setupRelayHeaderAndOverlay()

        components.notificationsDelegate.bindToActivity(this)

        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction().apply {
                replace(R.id.container, createBrowserFragment(sessionId))
                commit()
            }
        }

        crashIntegration =
            CrashIntegration(this, components.analytics.crashReporter) { crash ->
                onNonFatalCrash(crash)
            }
        lifecycle.addObserver(crashIntegration)

        NotificationManager.checkAndNotifyPolicy(this)
        lifecycle.addObserver(webExtensionPopupObserver)

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    supportFragmentManager.fragments.forEach {
                        if (it is UserInteractionHandler && it.onBackPressed()) {
                            return
                        }
                    }
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            },
        )
    }

    private fun setupRelayHeaderAndOverlay() {
        val relay = RelayController.get(this)
        val statusPill = findViewById<View>(R.id.statusPill)
        val statusDot = findViewById<View>(R.id.statusDot)
        val statusText = findViewById<TextView>(R.id.statusText)
        val btnAudit = findViewById<Button>(R.id.btnAudit)
        val btnTunnel = findViewById<Button>(R.id.btnTunnel)
        val captiveBanner = findViewById<View>(R.id.captivePortalBanner)
        val btnWifiLogin = findViewById<Button>(R.id.btnWifiLogin)
        val overlay = findViewById<View>(R.id.failClosedOverlay)
        val overlayTitle = findViewById<TextView>(R.id.overlayTitle)
        val overlaySubtitle = findViewById<TextView>(R.id.overlaySubtitle)
        val btnConfigureOverlay = findViewById<Button>(R.id.btnConfigureOverlay)

        val openTunnelSettings = View.OnClickListener {
            TunnelSettingsDialog.show(this)
        }
        statusPill.setOnClickListener(openTunnelSettings)
        btnTunnel.setOnClickListener(openTunnelSettings)
        btnConfigureOverlay.setOnClickListener(openTunnelSettings)

        btnAudit.setOnClickListener {
            DiagnosticsDialog.show(this)
        }
        btnWifiLogin.setOnClickListener {
            relay.launchSystemWifiSettings()
        }

        lifecycleScope.launch {
            relay.tunnelClient.state.collectLatest { state ->
                when (state) {
                    is TunnelState.Unconfigured -> {
                        relay.hasEverConnected = false
                        statusDot.setBackgroundColor(Color.parseColor("#EF4444"))
                        statusText.text = "Unconfigured — Tap to set Tunnel URL"
                        captiveBanner.visibility = View.GONE
                        overlay.visibility = View.VISIBLE
                        overlayTitle.text = "Configure Your Encrypted Relay"
                        overlaySubtitle.text =
                            "Enter your Pangolin or Cloudflare Zero Trust URL, 64-hex Relay PSK, and optional token header. Firefox tabs remain locked fail-closed until connected."
                    }

                    is TunnelState.Connecting -> {
                        statusDot.setBackgroundColor(Color.parseColor("#F59E0B"))
                        statusText.text = "Connecting (attempt ${state.attempt})…"
                        captiveBanner.visibility = View.GONE
                        // Do not cover an already-open tab/video during brief background->foreground heartbeats;
                        // LoopbackSocks5Server still blocks new sockets fail-closed underneath.
                        if (!relay.hasEverConnected) {
                            overlay.visibility = View.VISIBLE
                            overlayTitle.text = "Connecting to Encrypted Relay…"
                            overlaySubtitle.text =
                                "Establishing WSS + inner AES-256-GCM tunnel with ${state.serverUrl}"
                        } else {
                            overlay.visibility = View.GONE
                        }
                    }

                    is TunnelState.Connected -> {
                        relay.hasEverConnected = true
                        statusDot.setBackgroundColor(Color.parseColor("#22C55E"))
                        statusText.text = "Connected • ${state.rttMs} ms • Exit ${state.exitIp}"
                        captiveBanner.visibility = View.GONE
                        overlay.visibility = View.GONE
                        // Push server timezone to built-in extension for streaming DRM/geo consistency,
                        // and NEVER auto-reload the user's active tab or video!
                        relay.syncExitTimezoneToExtension(state.serverTimezone, state.serverTzOffsetMin)
                        if (components.core.store.state.search.selectedOrDefaultSearchEngine == null) {
                            components.core.store.dispatch(SearchAction.RefreshSearchEnginesAction)
                        }
                    }

                    is TunnelState.Blocked -> {
                        RelayDebugLog.record(
                            "TUNNEL",
                            "Blocked${state.httpCode?.let { " HTTP $it" } ?: ""}: ${state.reason}",
                            isError = true,
                        )
                        statusDot.setBackgroundColor(Color.parseColor("#EF4444"))
                        statusText.text =
                            state.httpCode?.let { "Blocked (HTTP $it)" } ?: "Reconnecting (Fail-Closed)…"
                        captiveBanner.visibility =
                            if (state.isCaptivePortal) View.VISIBLE else View.GONE
                        // Show blocking overlay only on fatal HTTP auth/gateway errors, captive portals,
                        // or if never connected yet — never interrupt an active page on transient mobile handoffs.
                        if (!relay.hasEverConnected || state.httpCode != null || state.isCaptivePortal) {
                            overlay.visibility = View.VISIBLE
                            overlayTitle.text = "Tunnel Blocked (Fail-Closed)"
                            overlaySubtitle.text = state.reason
                        } else {
                            overlay.visibility = View.GONE
                        }
                    }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        Logger.info(
            "Activity onActivityResult received with " +
                "requestCode: $requestCode, resultCode: $resultCode, data: $data",
        )

        supportFragmentManager.fragments.forEach {
            if (it is ActivityResultHandler && it.onActivityResult(requestCode, data, resultCode)) {
                return
            }
        }

        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onDestroy() {
        super.onDestroy()
        components.notificationsDelegate.unBindActivity(this)
    }

    override fun onUserLeaveHint() {
        supportFragmentManager.fragments.forEach {
            if (it is UserInteractionHandler && it.onHomePressed()) {
                return
            }
        }

        super.onUserLeaveHint()
    }

    override fun onCreateView(
        parent: View?,
        name: String,
        context: Context,
        attrs: AttributeSet,
    ): View? =
        when (name) {
            EngineView::class.java.name -> {
                components.core.engine.createView(context, attrs).asView()
            }

            else -> {
                super.onCreateView(parent, name, context, attrs)
            }
        }

    private fun onNonFatalCrash(crash: Crash) {
        Snackbar.make(findViewById(android.R.id.content), R.string.crash_report_non_fatal_message, Snackbar.LENGTH_LONG)
            .show()
    }

    private fun openPopup(webExtensionState: WebExtensionState) {
        val intent = Intent(this, WebExtensionActionPopupActivity::class.java)
        intent.putExtra("web_extension_id", webExtensionState.id)
        intent.putExtra("web_extension_name", webExtensionState.name)
        intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
        startActivity(intent)
    }
}
