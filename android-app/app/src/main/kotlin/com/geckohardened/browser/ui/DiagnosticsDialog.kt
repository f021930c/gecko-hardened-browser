package com.geckohardened.browser.ui

import android.content.Context
import com.geckohardened.browser.BrowserApplication
import com.geckohardened.relay.TunnelState
import com.google.android.material.dialog.MaterialAlertDialogBuilder

object DiagnosticsDialog {

    fun show(
        context: Context,
        app: BrowserApplication,
        onRunLeakUrl: (String) -> Unit,
    ) {
        val state = app.tunnelClient.state.value
        val snap = app.socksServer.telemetry.snapshot(app.loopbackCreds.port)
        val guardArmed = app.proxyGuardReady.isCompleted

        val dnsCanaryStatus = if (snap.rawIpConnectCount == 0L) {
            "PASS (0 raw-IP requests; 100% remote DNS)"
        } else {
            "WARN (${snap.rawIpConnectCount} raw-IP requests observed)"
        }

        val stateSummary = when (state) {
            is TunnelState.Connected ->
                "CONNECTED (${state.rttMs} ms)\n" +
                    "• Windows Host: ${state.serverHostname} (v${state.serverVersion})\n" +
                    "• Remote Exit IP: ${state.exitIp}\n" +
                    "• Server Active Streams: ${state.remoteActiveStreams}"
            is TunnelState.Connecting ->
                "CONNECTING (attempt ${state.attempt}) to ${state.serverUrl}"
            is TunnelState.Blocked ->
                "BLOCKED (Fail-Closed): ${state.reason}"
            is TunnelState.Unconfigured ->
                "UNCONFIGURED (Fail-Closed)"
        }

        val report = buildString {
            appendLine("=== Tunnel Status ===")
            appendLine(stateSummary)
            appendLine()
            appendLine("=== Loopback & Leak Canaries ===")
            appendLine("• Local SOCKS5 Bind: 127.0.0.1:${snap.boundLoopbackPort} (RFC 1929 Auth)")
            appendLine("• WebExtension Guard Armed: $guardArmed")
            appendLine("• Remote-DNS Streams (ATYP=DOMAIN): ${snap.domainConnectCount}")
            appendLine("• DNS Leak Canary: $dnsCanaryStatus")
            appendLine("• Local Active Streams: ${snap.activeLocalStreams}")
            appendLine("• Blocked Unauth App Probes: ${snap.blockedAuthCount}")
            appendLine("• Blocked Localhost/LAN SSRF: ${snap.blockedLocalTargetCount}")
            appendLine("• Fail-Closed Rejections: ${snap.failClosedRejectCount}")
        }

        val testPages = arrayOf(
            "Run IP & DNS Leak Check (ipleak.net)" to "https://ipleak.net/",
            "Run Cloudflare Trace (Exit IP / HTTPv)" to "https://www.cloudflare.com/cdn-cgi/trace",
            "Run WebRTC Surface Check (browserleaks)" to "https://browserleaks.com/webrtc",
        )

        MaterialAlertDialogBuilder(context)
            .setTitle("Hardening & Leak Telemetry")
            .setMessage(report)
            .setPositiveButton("Close", null)
            .setNeutralButton("Run Leak Checks…") { _, _ ->
                MaterialAlertDialogBuilder(context)
                    .setTitle("In-Clone Leak Verification")
                    .setItems(testPages.map { it.first }.toTypedArray()) { _, which ->
                        onRunLeakUrl(testPages[which].second)
                    }
                    .show()
            }
            .setNegativeButton("Reconnect") { _, _ ->
                app.tunnelClient.reconnectNow()
            }
            .show()
    }
}
