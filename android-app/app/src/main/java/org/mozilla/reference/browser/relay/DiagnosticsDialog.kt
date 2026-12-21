/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.reference.browser.relay

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.ContextThemeWrapper
import androidx.appcompat.app.AlertDialog
import com.geckohardened.relay.TunnelState
import org.mozilla.reference.browser.ext.components

object DiagnosticsDialog {

    fun show(context: Context) {
        val relay = RelayController.get(context)
        val state = relay.tunnelClient.state.value
        val snap = relay.socksServer.telemetry.snapshot(relay.loopbackCreds.port)
        val guardArmed = relay.proxyGuardReady.isCompleted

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
            appendLine("• Local SOCKS5 Bind: 127.0.0.1:${snap.boundLoopbackPort}")
            appendLine("• SSRF Guard Armed: $guardArmed")
            appendLine("• Remote-DNS Streams (ATYP=DOMAIN): ${snap.domainConnectCount}")
            appendLine("• DNS Leak Canary: $dnsCanaryStatus")
            appendLine("• Local Active Streams: ${snap.activeLocalStreams}")
            appendLine("• Last Stream: ${snap.lastStreamEvent}")
            appendLine("• Blocked Localhost/LAN SSRF: ${snap.blockedLocalTargetCount}")
            appendLine("• Fail-Closed Rejections: ${snap.failClosedRejectCount}")
            appendLine()
            append(MediaDrmProbe.report())
        }

        val testPages = arrayOf(
            "Open IP & DNS Leak Check (ipleak.net)" to "https://ipleak.net/",
            "Open Cloudflare Trace (Exit IP / HTTPv)" to "https://www.cloudflare.com/cdn-cgi/trace",
            "Open WebRTC Surface Check (browserleaks)" to "https://browserleaks.com/webrtc",
            "Open DRM / Widevine Playback Test (Bitmovin)" to "https://bitmovin.com/demos/drm",
        )

        val darkCtx = ContextThemeWrapper(
            context,
            androidx.appcompat.R.style.Theme_AppCompat_Dialog_Alert,
        )

        val dialog = AlertDialog.Builder(darkCtx)
            .setTitle("Hardening & Leak Telemetry")
            .setMessage(report)
            .setPositiveButton("Close", null)
            .setNeutralButton("Run Leak Tabs…") { _, _ ->
                val sub = AlertDialog.Builder(darkCtx)
                    .setTitle("In-Browser Leak Verification")
                    .setItems(testPages.map { it.first }.toTypedArray()) { _, which ->
                        context.components.useCases.tabsUseCases.addTab(
                            url = testPages[which].second,
                            selectTab = true,
                        )
                    }
                    .create()
                sub.window?.setBackgroundDrawable(ColorDrawable(Color.parseColor("#111827")))
                sub.show()
            }
            .setNegativeButton("Reconnect") { _, _ ->
                relay.tunnelClient.reconnectNow()
            }
            .create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.parseColor("#111827")))
        dialog.show()
    }
}
