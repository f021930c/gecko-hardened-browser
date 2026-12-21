/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.reference.browser.relay

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.ContextThemeWrapper
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.geckohardened.relay.TunnelState
import org.mozilla.reference.browser.ext.components

object DiagnosticsDialog {

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    private fun copyToClipboard(context: Context, label: String, text: String, toastMsg: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text))
            Toast.makeText(context, toastMsg, Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(context, "Clipboard unavailable", Toast.LENGTH_SHORT).show()
        }
    }

    private fun buildAuditReport(context: Context): String {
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
                    "• Server Host: ${state.serverHostname} (v${state.serverVersion})\n" +
                    "• Remote Exit IP: ${state.exitIp}\n" +
                    "• Exit Timezone: ${state.serverTimezone.ifBlank { "default" }}\n" +
                    "• Server Active Streams: ${state.remoteActiveStreams}"
            is TunnelState.Connecting ->
                "CONNECTING (attempt ${state.attempt}) to ${state.serverUrl}"
            is TunnelState.Blocked ->
                "BLOCKED (Fail-Closed): ${state.reason}"
            is TunnelState.Unconfigured ->
                "UNCONFIGURED (Fail-Closed)"
        }

        return buildString {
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
            appendLine("• Captured Debug Events: ${RelayDebugLog.count()} (${RelayDebugLog.errorCount()} errors)")
            appendLine()
            appendLine(MediaDrmProbe.report().trimEnd())
            appendLine()
            appendLine("=== Recent Page / DRM / Video Errors ===")
            append(RelayDebugLog.dumpErrorsOnly().lines().takeLast(12).joinToString("\n"))
        }
    }

    private fun readNativeMediaLogcat(): String {
        return runCatching {
            val proc = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "time", "-t", "250"))
            val allLines = proc.inputStream.bufferedReader().use { it.readLines() }
            val regex = Regex(
                "MediaDrm|MediaCodec|CodecProxy|Widevine|EME|GeckoMedia|RemoteDataDecoder|CryptoException|Surface|FATAL|SIGSEGV|ProcessConstruct|GeckoSession|Crash",
                RegexOption.IGNORE_CASE,
            )
            val filtered = allLines.filter { regex.containsMatchIn(it) }.takeLast(45)
            if (filtered.isEmpty()) {
                "(No native MediaDrm/MediaCodec/Gecko crash lines in recent logcat)"
            } else {
                filtered.joinToString("\n")
            }
        }.getOrElse { "(logcat unavailable: ${it.message})" }
    }

    private fun makeActionButton(context: Context, label: String, colorHex: String, onClick: () -> Unit): Button {
        return Button(context).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.parseColor(colorHex))
            textSize = 12.5f
            setBackgroundColor(Color.parseColor("#1E293B"))
            setPadding(dp(context, 10), dp(context, 8), dp(context, 10), dp(context, 8))
            setOnClickListener { onClick() }
        }
    }

    private fun makeButtonRow(context: Context, vararg buttons: Button): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            val pad = dp(context, 4)
            setPadding(0, pad, 0, pad)
            buttons.forEachIndexed { idx, btn ->
                val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                if (idx > 0) lp.marginStart = dp(context, 6)
                addView(btn, lp)
            }
        }
    }

    fun show(context: Context) {
        val relay = RelayController.get(context)
        val report = buildAuditReport(context)
        val darkCtx = ContextThemeWrapper(
            context,
            androidx.appcompat.R.style.Theme_AppCompat_Dialog_Alert,
        )

        val root = LinearLayout(darkCtx).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(darkCtx, 14)
            setPadding(pad, dp(darkCtx, 8), pad, dp(darkCtx, 8))
            setBackgroundColor(Color.parseColor("#111827"))
        }

        val textView = TextView(darkCtx).apply {
            text = report
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(darkCtx, 10), dp(darkCtx, 10), dp(darkCtx, 10), dp(darkCtx, 10))
            setBackgroundColor(Color.parseColor("#0B101B"))
        }
        val scroll = ScrollView(darkCtx).apply {
            addView(textView)
        }
        val scrollLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(darkCtx, 280),
        ).apply { bottomMargin = dp(darkCtx, 10) }
        root.addView(scroll, scrollLp)

        var dialog: AlertDialog? = null

        val btnCopyAudit = makeActionButton(darkCtx, "Copy Errors Only", "#38BDF8") {
            val errPayload = buildString {
                appendLine("=== Errors (${RelayDebugLog.errorCount()}) ===")
                appendLine(RelayDebugLog.dumpErrorsOnly())
            }
            copyToClipboard(context, "GeckoHardened Errors", errPayload, "Copied ${RelayDebugLog.errorCount()} errors to clipboard")
        }
        val btnCopyAll = makeActionButton(darkCtx, "Copy All Debug", "#34D399") {
            val combined = buildString {
                appendLine(report)
                appendLine()
                appendLine("=== Captured DRM / Video / HTTP / Tunnel Debug Log ===")
                appendLine(RelayDebugLog.dumpAll())
                appendLine()
                appendLine("=== Native Android MediaDrm / MediaCodec / Crash Log ===")
                append(readNativeMediaLogcat())
            }
            copyToClipboard(context, "GeckoHardened Full Debug", combined, "Copied Audit + Errors + Native Log")
        }
        val btnDebug = makeActionButton(darkCtx, "Debug & Errors (${RelayDebugLog.errorCount()})", "#FBBF24") {
            dialog?.dismiss()
            showDebugConsole(context, report)
        }
        val btnTests = makeActionButton(darkCtx, "Test Tabs…", "#C084FC") {
            showTestTabs(context, darkCtx)
        }

        root.addView(makeButtonRow(darkCtx, btnCopyAudit, btnCopyAll))
        root.addView(makeButtonRow(darkCtx, btnDebug, btnTests))

        dialog = AlertDialog.Builder(darkCtx)
            .setTitle("Hardening & Leak Telemetry")
            .setView(root)
            .setPositiveButton("Close", null)
            .setNegativeButton("Reconnect") { _, _ ->
                RelayDebugLog.record("TUNNEL", "Manual reconnect requested by user", false)
                relay.tunnelClient.reconnectNow()
            }
            .create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.parseColor("#111827")))
        dialog.show()
    }

    private fun showDebugConsole(context: Context, auditSummary: String) {
        val darkCtx = ContextThemeWrapper(
            context,
            androidx.appcompat.R.style.Theme_AppCompat_Dialog_Alert,
        )
        var errorsOnly = false

        val root = LinearLayout(darkCtx).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(darkCtx, 14)
            setPadding(pad, dp(darkCtx, 8), pad, dp(darkCtx, 8))
            setBackgroundColor(Color.parseColor("#111827"))
        }

        val logView = TextView(darkCtx).apply {
            text = RelayDebugLog.dumpAll()
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(darkCtx, 10), dp(darkCtx, 10), dp(darkCtx, 10), dp(darkCtx, 10))
            setBackgroundColor(Color.parseColor("#0B101B"))
        }
        val scroll = ScrollView(darkCtx).apply {
            addView(logView)
        }
        val scrollLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(darkCtx, 310),
        ).apply { bottomMargin = dp(darkCtx, 10) }
        root.addView(scroll, scrollLp)

        fun refreshView() {
            logView.text = if (errorsOnly) RelayDebugLog.dumpErrorsOnly() else RelayDebugLog.dumpAll()
        }

        lateinit var btnFilter: Button
        btnFilter = makeActionButton(darkCtx, "Show: Errors Only", "#FBBF24") {
            errorsOnly = !errorsOnly
            btnFilter.text = if (errorsOnly) "Show: All Events" else "Show: Errors Only"
            refreshView()
        }
        val btnClear = makeActionButton(darkCtx, "Clear Log", "#F87171") {
            RelayDebugLog.clear()
            refreshView()
            Toast.makeText(context, "Debug log cleared", Toast.LENGTH_SHORT).show()
        }
        val btnCopyErrors = makeActionButton(darkCtx, "Copy Errors", "#38BDF8") {
            val payload = buildString {
                appendLine("=== Errors (${RelayDebugLog.errorCount()}) ===")
                appendLine(RelayDebugLog.dumpErrorsOnly())
                appendLine()
                append(auditSummary)
            }
            copyToClipboard(context, "GeckoHardened Errors", payload, "Copied errors to clipboard")
        }
        val btnCopyFull = makeActionButton(darkCtx, "Copy Full Log", "#34D399") {
            val payload = buildString {
                appendLine("=== Full Debug Log (${RelayDebugLog.count()}) ===")
                appendLine(RelayDebugLog.dumpAll())
                appendLine()
                appendLine("=== Native Android MediaDrm / MediaCodec / Crash Log ===")
                appendLine(readNativeMediaLogcat())
                appendLine()
                append(auditSummary)
            }
            copyToClipboard(context, "GeckoHardened Full Log", payload, "Copied full debug + native log")
        }

        root.addView(makeButtonRow(darkCtx, btnCopyErrors, btnCopyFull))
        root.addView(makeButtonRow(darkCtx, btnFilter, btnClear))

        val dialog = AlertDialog.Builder(darkCtx)
            .setTitle("DRM, Video & Network Debug Log")
            .setView(root)
            .setPositiveButton("Close", null)
            .setNeutralButton("Back to Audit") { _, _ -> show(context) }
            .create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.parseColor("#111827")))
        dialog.show()
    }

    private fun showTestTabs(context: Context, darkCtx: ContextThemeWrapper) {
        val testPages = arrayOf(
            "DRM Test: Bitmovin Widevine" to "https://bitmovin.com/demos/drm",
            "DRM Test: Shaka Player Demo" to "https://shaka-player-demo.appspot.com/demo/",
            "Leak Check: IP & DNS (ipleak.net)" to "https://ipleak.net/",
            "Exit Trace: Cloudflare Trace" to "https://www.cloudflare.com/cdn-cgi/trace",
            "WebRTC Check: BrowserLeaks" to "https://browserleaks.com/webrtc",
        )
        val sub = AlertDialog.Builder(darkCtx)
            .setTitle("In-Browser Debug & Leak Tests")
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
}
