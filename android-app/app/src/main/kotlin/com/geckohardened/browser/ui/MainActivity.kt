package com.geckohardened.browser.ui

import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.geckohardened.browser.BrowserApplication
import com.geckohardened.browser.HardenedSessionFactory
import com.geckohardened.browser.databinding.ActivityMainBinding
import com.geckohardened.relay.TunnelState
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.mozilla.geckoview.GeckoSession
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var geckoSession: GeckoSession
    private var canGoBackInSession: Boolean = false

    private val app: BrowserApplication
        get() = application as BrowserApplication

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyEdgeToEdgeInsets()

        geckoSession = HardenedSessionFactory.create(
            runtime = app.geckoRuntime,
            downloadsDir = File(filesDir, "downloads"),
            scope = lifecycleScope,
            callbacks = object : HardenedSessionFactory.SessionCallbacks {
                override fun onUrlChanged(url: String) {
                    if (url != "about:blank") {
                        binding.urlInput.setText(url)
                    }
                }

                override fun onCanGoBackChanged(canGoBack: Boolean) {
                    canGoBackInSession = canGoBack
                }

                override fun onProgressChanged(progress: Int) {
                    binding.pageProgress.progress = progress
                    binding.pageProgress.visibility = if (progress in 1..99) View.VISIBLE else View.GONE
                }

                override fun onBlockedExternalScheme(uri: String) {
                    Toast.makeText(
                        this@MainActivity,
                        "Blocked external Android intent/scheme (Fail-Closed): $uri",
                        Toast.LENGTH_LONG,
                    ).show()
                }

                override fun onSafeDownloadSaved(file: File) {
                    Toast.makeText(
                        this@MainActivity,
                        "Saved via encrypted tunnel: ${file.name}",
                        Toast.LENGTH_LONG,
                    ).show()
                }

                override fun onDownloadFailed(reason: String) {
                    Toast.makeText(
                        this@MainActivity,
                        "Download failed: $reason",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            },
        )
        binding.geckoView.setSession(geckoSession)

        setupControls()
        observeTunnelState()
    }

    private fun applyEdgeToEdgeInsets() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        val extraTopPx = (10 * resources.displayMetrics.density).toInt()
        val extraSidePx = (12 * resources.displayMetrics.density).toInt()
        val bottomPadPx = (6 * resources.displayMetrics.density).toInt()

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, windowInsets ->
            val sysBars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            val ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime())

            // Push top toolbar below Pixel 6 camera punch-hole, clock, and battery icons
            binding.topBarContainer.setPadding(
                sysBars.left + extraSidePx,
                sysBars.top + extraTopPx,
                sysBars.right + extraSidePx,
                bottomPadPx,
            )

            // Push bottom viewport above gesture bar and on-screen keyboard
            view.setPadding(
                sysBars.left,
                0,
                sysBars.right,
                maxOf(sysBars.bottom, ime.bottom),
            )
            WindowInsetsCompat.CONSUMED
        }
    }

    private fun setupControls() {
        val openSettings = View.OnClickListener {
            TunnelSettingsDialog.show(this, app)
        }
        binding.statusPill.setOnClickListener(openSettings)
        binding.btnTunnelSettings.setOnClickListener(openSettings)
        binding.btnConfigureOverlay.setOnClickListener(openSettings)

        binding.btnDiagnostics.setOnClickListener {
            DiagnosticsDialog.show(this, app) { leakTestUrl ->
                navigateSafely(leakTestUrl)
            }
        }

        binding.btnOpenCaptivePortal.setOnClickListener {
            val launched = app.launchIsolatedSystemCaptivePortalLogin()
            if (!launched) {
                Toast.makeText(
                    this,
                    "No active OS captive portal login sheet available.",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }

        binding.btnGo.setOnClickListener {
            navigateSafely(binding.urlInput.text.toString())
        }

        binding.urlInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                navigateSafely(binding.urlInput.text.toString())
                true
            } else {
                false
            }
        }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (canGoBackInSession) {
                        geckoSession.goBack()
                    } else {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            },
        )
    }

    private fun observeTunnelState() {
        lifecycleScope.launch {
            app.tunnelClient.state.collectLatest { state ->
                renderTunnelState(state)
            }
        }
    }

    private fun renderTunnelState(state: TunnelState) {
        when (state) {
            is TunnelState.Unconfigured -> {
                binding.statusDot.setBackgroundColor(Color.parseColor("#EF4444"))
                binding.statusText.text = "Unconfigured — Tap to set Tunnel URL"
                binding.captivePortalBanner.visibility = View.GONE
                binding.failClosedOverlay.visibility = View.VISIBLE
                binding.overlayTitle.text = "Setup Your Windows Relay URL"
                binding.overlaySubtitle.text =
                    "Enter your Pangolin or Cloudflare Zero Trust URL, Relay PSK, and token header. Browser traffic remains locked fail-closed until connected."
            }

            is TunnelState.Connecting -> {
                binding.statusDot.setBackgroundColor(Color.parseColor("#F59E0B"))
                binding.statusText.text = "Connecting (attempt ${state.attempt})…"
                binding.captivePortalBanner.visibility = View.GONE
                binding.failClosedOverlay.visibility = View.VISIBLE
                binding.overlayTitle.text = "Connecting to Encrypted Relay…"
                binding.overlaySubtitle.text = "Verifying WSS + AES-256-GCM handshake with ${state.serverUrl}"
            }

            is TunnelState.Connected -> {
                binding.statusDot.setBackgroundColor(Color.parseColor("#22C55E"))
                binding.statusText.text =
                    "Connected • ${state.rttMs} ms • Exit ${state.exitIp}"
                binding.captivePortalBanner.visibility = View.GONE
                binding.failClosedOverlay.visibility = View.GONE
            }

            is TunnelState.Blocked -> {
                binding.statusDot.setBackgroundColor(Color.parseColor("#EF4444"))
                binding.statusText.text = state.httpCode?.let { "Blocked (HTTP $it)" } ?: "Disconnected (Fail-Closed)"
                binding.captivePortalBanner.visibility =
                    if (state.isCaptivePortal) View.VISIBLE else View.GONE
                binding.failClosedOverlay.visibility = View.VISIBLE
                binding.overlayTitle.text = "Tunnel Blocked (Fail-Closed)"
                binding.overlaySubtitle.text = state.reason
            }
        }
    }

    private fun navigateSafely(rawInput: String) {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return

        if (!app.tunnelClient.isReadyForTraffic()) {
            Toast.makeText(
                this,
                "Blocked (Fail-Closed): Connect to your Windows relay before browsing.",
                Toast.LENGTH_SHORT,
            ).show()
            return
        }

        val normalizedUrl = when {
            trimmed.startsWith("https://", ignoreCase = true) ||
                trimmed.startsWith("http://", ignoreCase = true) -> trimmed
            "." in trimmed && " " !in trimmed -> "https://$trimmed"
            else -> "https://duckduckgo.com/?q=${android.net.Uri.encode(trimmed)}"
        }

        lifecycleScope.launch {
            // Wait until built-in proxy-guard WebExtension has acknowledged per-boot SOCKS5 credentials
            app.proxyGuardReady.await()
            if (app.tunnelClient.isReadyForTraffic()) {
                binding.urlInput.setText(normalizedUrl)
                geckoSession.loadUri(normalizedUrl)
            }
        }
    }

    override fun onDestroy() {
        geckoSession.close()
        super.onDestroy()
    }
}
