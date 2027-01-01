package com.geckohardened.chromium

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaDrm
import android.text.InputType
import android.view.ContextThemeWrapper
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.geckohardened.relay.EdgeHeader
import com.geckohardened.relay.TunnelEndpointConfig
import com.geckohardened.relay.TunnelState
import java.util.UUID

object ChromiumDialogs {

    private val WIDEVINE_UUID = UUID.fromString("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed")

    private fun dp(context: Context, v: Int): Int = (v * context.resources.displayMetrics.density).toInt()

    private fun copy(context: Context, label: String, text: String, toast: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(context, toast, Toast.LENGTH_SHORT).show()
    }

    private fun readClipboard(context: Context): String {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return ""
        val clip = cm.primaryClip ?: return ""
        if (clip.itemCount <= 0) return ""
        return clip.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
    }

    fun showTunnelSettings(context: Context) {
        val relay = ChromiumRelayController.get(context)
        val storeState = relay.settingsStore.loadStoreState()
        if (storeState.profiles.isEmpty()) {
            showProfileEditor(context, existing = null)
            return
        }

        val darkCtx = ContextThemeWrapper(context, androidx.appcompat.R.style.Theme_AppCompat_Dialog_Alert)
        val active = storeState.activeProfile()
        val items = storeState.profiles.map { p ->
            val mark = if (p.id == active?.id) "● [Active] " else "○ "
            val host = p.config.serverUrl.removePrefix("https://").removePrefix("http://").take(34)
            "$mark${p.name} ($host)"
        }.toTypedArray()

        val dlg = AlertDialog.Builder(darkCtx)
            .setTitle("ZeroHop Tunnels (Tap to Switch)")
            .setItems(items) { _, idx ->
                val chosen = storeState.profiles[idx]
                relay.selectProfile(chosen.id)
                Toast.makeText(context, "Switched to ${chosen.name}", Toast.LENGTH_SHORT).show()
            }
            .setPositiveButton("+ Add Tunnel") { _, _ ->
                showProfileEditor(context, existing = null)
            }
            .setNeutralButton("Edit Active") { _, _ ->
                showProfileEditor(context, existing = active)
            }
            .setNegativeButton("Close", null)
            .create()
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.parseColor("#111827")))
        dlg.show()
    }

    private fun showProfileEditor(context: Context, existing: TunnelProfile?) {
        val relay = ChromiumRelayController.get(context)
        val cur = existing?.config ?: TunnelEndpointConfig("", "")
        val darkCtx = ContextThemeWrapper(context, androidx.appcompat.R.style.Theme_AppCompat_Dialog_Alert)

        val root = LinearLayout(darkCtx).apply {
            orientation = LinearLayout.VERTICAL
            val p = dp(darkCtx, 16)
            setPadding(p, p, p, p)
            setBackgroundColor(Color.parseColor("#111827"))
        }

        fun makeInput(hintText: String, value: String, password: Boolean = false): EditText = EditText(darkCtx).apply {
            hint = hintText
            setText(value)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#94A3B8"))
            setBackgroundColor(Color.parseColor("#1E293B"))
            val p = dp(darkCtx, 10)
            setPadding(p, p, p, p)
            textSize = 13.5f
            if (password) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }

        fun makeLabel(text: String): TextView = TextView(darkCtx).apply {
            this.text = text
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 12f
            setPadding(0, dp(darkCtx, 10), 0, dp(darkCtx, 4))
        }

        fun makePasteBtn(label: String, onPaste: (String) -> Unit): Button = Button(darkCtx).apply {
            text = label
            isAllCaps = false
            isFocusable = true
            setTextColor(Color.parseColor("#38BDF8"))
            setBackgroundResource(fulguris.R.drawable.tv_focus_pill)
            textSize = 12.5f
            val ph = dp(darkCtx, 12)
            val pv = dp(darkCtx, 8)
            setPadding(ph, pv, ph, pv)
            minHeight = dp(darkCtx, 40)
            minWidth = 0
            setOnClickListener {
                val clip = readClipboard(context)
                if (clip.isBlank()) {
                    Toast.makeText(context, "Clipboard is empty", Toast.LENGTH_SHORT).show()
                } else {
                    onPaste(clip)
                }
            }
        }

        fun makeRowWithPaste(input: EditText, pasteLabel: String, onPaste: (String) -> Unit): LinearLayout =
            LinearLayout(darkCtx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                addView(input, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(
                    makePasteBtn(pasteLabel, onPaste),
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { marginStart = dp(darkCtx, 8) },
                )
            }

        val etName = makeInput("e.g. Goa Home PC / Linux VPS", existing?.name ?: "Home Server")
        val etUrl = makeInput("https://browser.example.com", cur.serverUrl)
        val etPsk = makeInput("64-hex Relay PSK", cur.relayPskHex, password = true)
        val hdrText = cur.edgeHeaders.joinToString("\n") { "${it.name}: ${it.value}" }
        val etHeaders = makeInput("Header-Name: value (one per line)", hdrText).apply {
            minLines = 2
            isSingleLine = false
        }

        // One-tap smart Paste All button (ideal for Google TV remote users pasting URL + 64-hex PSK)
        val btnSmartPaste = makePasteBtn("Paste URL & PSK from Clipboard") { clip ->
            val urlMatch = Regex("https?://\\S+", RegexOption.IGNORE_CASE).find(clip)?.value
            val pskMatch = Regex("\\b[0-9a-fA-F]{64}\\b").find(clip)?.value
            var filled = 0
            if (urlMatch != null) {
                etUrl.setText(urlMatch.trimEnd(',', ';', ')'))
                filled++
            }
            if (pskMatch != null) {
                etPsk.setText(pskMatch.lowercase())
                filled++
            }
            if (filled == 0) {
                if (clip.startsWith("http", ignoreCase = true)) {
                    etUrl.setText(clip)
                    Toast.makeText(context, "Pasted URL", Toast.LENGTH_SHORT).show()
                } else {
                    etPsk.setText(clip)
                    Toast.makeText(context, "Pasted into PSK", Toast.LENGTH_SHORT).show()
                }
            } else {
                Toast.makeText(context, "Auto-filled $filled field(s) from clipboard", Toast.LENGTH_SHORT).show()
            }
        }
        root.addView(
            btnSmartPaste,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(darkCtx, 6) },
        )

        root.addView(makeLabel("Tunnel Profile Name"))
        root.addView(etName)
        root.addView(makeLabel("Tunnel HTTPS URL"))
        root.addView(makeRowWithPaste(etUrl, "Paste") { clip ->
            etUrl.setText(clip)
            Toast.makeText(context, "Pasted URL", Toast.LENGTH_SHORT).show()
        })
        root.addView(makeLabel("Relay PSK (64 hex chars)"))
        root.addView(makeRowWithPaste(etPsk, "Paste") { clip ->
            val psk = Regex("\\b[0-9a-fA-F]{64}\\b").find(clip)?.value ?: clip
            etPsk.setText(psk.trim())
            Toast.makeText(context, "Pasted PSK (${psk.trim().length} chars)", Toast.LENGTH_SHORT).show()
        })
        root.addView(makeLabel("Edge Token Headers (optional)"))
        root.addView(makeRowWithPaste(etHeaders, "Paste") { clip ->
            etHeaders.setText(clip)
            Toast.makeText(context, "Pasted headers", Toast.LENGTH_SHORT).show()
        })

        val builder = AlertDialog.Builder(darkCtx)
            .setTitle(if (existing == null) "Add Zero Hop Tunnel" else "Edit ${existing.name}")
            .setView(ScrollView(darkCtx).apply { addView(root) })
            .setPositiveButton("Save & Connect") { _, _ ->
                val headers = mutableListOf<EdgeHeader>()
                etHeaders.text.toString().lines().forEach { line ->
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        val k = line.substring(0, idx).trim()
                        val v = line.substring(idx + 1).trim()
                        if (k.isNotEmpty() && v.isNotEmpty()) headers.add(EdgeHeader(k, v))
                    }
                }
                val profile = TunnelProfile(
                    id = existing?.id ?: UUID.randomUUID().toString(),
                    name = etName.text.toString().trim().ifBlank { "Tunnel" },
                    config = TunnelEndpointConfig(
                        serverUrl = etUrl.text.toString().trim(),
                        relayPskHex = etPsk.text.toString().trim(),
                        edgeHeaders = headers,
                    ),
                )
                relay.upsertProfile(profile, activate = true)
            }
            .setNegativeButton("Cancel", null)

        if (existing != null) {
            builder.setNeutralButton("Delete") { _, _ ->
                relay.deleteProfile(existing.id)
                Toast.makeText(context, "Deleted ${existing.name}", Toast.LENGTH_SHORT).show()
            }
        }
        val dlg = builder.create()
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.parseColor("#111827")))
        dlg.show()
    }

    private fun widevineReport(): String = buildString {
        appendLine("=== Widevine DRM (Chromium WebView) ===")
        val supported = runCatching { MediaDrm.isCryptoSchemeSupported(WIDEVINE_UUID) }.getOrDefault(false)
        if (!supported) {
            appendLine("• Widevine: NOT SUPPORTED")
            return@buildString
        }
        val drm = runCatching { MediaDrm(WIDEVINE_UUID) }.getOrNull()
        if (drm != null) {
            try {
                fun p(k: String) = runCatching { drm.getPropertyString(k) }.getOrDefault("?")
                appendLine("• Security Level: ${p("securityLevel")}")
                appendLine("• HDCP: ${p("hdcpLevel")} (max ${p("maxHdcpLevel")})")
                appendLine("• CDM Version: ${p("version")}")
            } finally {
                runCatching { drm.close() }
            }
        }
        val secure = mutableSetOf<String>()
        runCatching {
            MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.filter { !it.isEncoder }.forEach { info ->
                info.supportedTypes.forEach { mime ->
                    if (mime.startsWith("video/") &&
                        runCatching { info.getCapabilitiesForType(mime) }.getOrNull()
                            ?.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback) == true
                    ) {
                        secure += mime.removePrefix("video/")
                    }
                }
            }
        }
        appendLine("• Secure HW Decoders: " + if (secure.isEmpty()) "none" else secure.sorted().joinToString())
    }

    private fun readNativeLogcat(): String = runCatching {
        val proc = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "time", "-t", "200"))
        val regex = Regex("MediaDrm|MediaCodec|Widevine|EME|chromium|CryptoException|FATAL|Crash", RegexOption.IGNORE_CASE)
        val lines = proc.inputStream.bufferedReader().use { it.readLines() }.filter { regex.containsMatchIn(it) }.takeLast(35)
        if (lines.isEmpty()) "(No native MediaDrm/MediaCodec lines)" else lines.joinToString("\n")
    }.getOrElse { "(logcat unavailable: ${it.message})" }

    fun showAudit(context: Context, onLoadUrl: (String) -> Unit) {
        val relay = ChromiumRelayController.get(context)
        val state = relay.tunnelClient.state.value
        val snap = relay.socksServer.telemetry.snapshot(relay.loopbackCreds.port)
        val darkCtx = ContextThemeWrapper(context, androidx.appcompat.R.style.Theme_AppCompat_Dialog_Alert)

        val statusStr = when (state) {
            is TunnelState.Connected ->
                "CONNECTED (${state.rttMs} ms) • Exit ${state.exitIp} • ${state.serverHostname}"
            is TunnelState.Connecting ->
                "CONNECTING (attempt ${state.attempt})"
            is TunnelState.Blocked ->
                "BLOCKED: ${state.reason}"
            is TunnelState.Unconfigured ->
                "UNCONFIGURED"
        }

        val report = buildString {
            appendLine("=== Chromium Hardened Tunnel ===")
            appendLine("• Status: $statusStr")
            appendLine("• Transport: ${relay.tunnelClient.muxStatusSummary()}")
            appendLine("• WebView Proxy Override Armed: ${relay.proxyOverrideArmed} (socks5://127.0.0.1:${snap.boundLoopbackPort})")
            appendLine("• Remote-DNS Streams (ATYP=DOMAIN): ${snap.domainConnectCount}")
            appendLine("• Raw-IP Canary: ${snap.rawIpConnectCount} (0 = 100% remote DNS)")
            appendLine("• Last Stream: ${snap.lastStreamEvent}")
            appendLine("• Fail-Closed Rejections: ${snap.failClosedRejectCount}")
            appendLine()
            appendLine(widevineReport().trimEnd())
            appendLine()
            appendLine("=== Recent Errors (${ChromiumDebugLog.errorCount()}) ===")
            append(ChromiumDebugLog.dumpErrorsOnly().lines().takeLast(12).joinToString("\n"))
        }

        val root = LinearLayout(darkCtx).apply {
            orientation = LinearLayout.VERTICAL
            val p = dp(darkCtx, 14)
            setPadding(p, dp(darkCtx, 8), p, dp(darkCtx, 8))
            setBackgroundColor(Color.parseColor("#111827"))
        }

        val tv = TextView(darkCtx).apply {
            text = report
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            val p = dp(darkCtx, 10)
            setPadding(p, p, p, p)
            setBackgroundColor(Color.parseColor("#0B101B"))
        }
        root.addView(
            ScrollView(darkCtx).apply { addView(tv) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(darkCtx, 280)).apply {
                bottomMargin = dp(darkCtx, 10)
            },
        )

        fun btn(label: String, color: String, onClick: () -> Unit) = Button(darkCtx).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.parseColor(color))
            setBackgroundColor(Color.parseColor("#1E293B"))
            textSize = 12.5f
            setOnClickListener { onClick() }
        }

        val row1 = LinearLayout(darkCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(
                btn("Copy Errors Only", "#38BDF8") {
                    copy(context, "Chromium Errors", ChromiumDebugLog.dumpErrorsOnly(), "Copied errors")
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(
                btn("Copy All Debug", "#34D399") {
                    val full = "$report\n\n=== Events (${ChromiumDebugLog.count()}) ===\n${ChromiumDebugLog.dumpAll()}\n\n=== Native Logcat ===\n${readNativeLogcat()}"
                    copy(context, "Chromium Debug", full, "Copied full debug")
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(darkCtx, 6)
                },
            )
        }

        val row2 = LinearLayout(darkCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(darkCtx, 6), 0, 0)
            addView(
                btn("Clear Log", "#F87171") {
                    ChromiumDebugLog.clear()
                    Toast.makeText(context, "Cleared", Toast.LENGTH_SHORT).show()
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(
                btn("Test Tabs…", "#C084FC") {
                    val pages = arrayOf(
                        "JioHotstar" to "https://www.hotstar.com/in",
                        "IP & DNS Leak (ipleak.net)" to "https://ipleak.net/",
                        "Cloudflare Trace" to "https://www.cloudflare.com/cdn-cgi/trace",
                        "DRM Test (Bitmovin)" to "https://bitmovin.com/demos/drm",
                    )
                    val sub = AlertDialog.Builder(darkCtx)
                        .setTitle("Test Pages")
                        .setItems(pages.map { it.first }.toTypedArray()) { _, i -> onLoadUrl(pages[i].second) }
                        .create()
                    sub.window?.setBackgroundDrawable(ColorDrawable(Color.parseColor("#111827")))
                    sub.show()
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(darkCtx, 6)
                },
            )
        }

        root.addView(row1)
        root.addView(row2)

        val dlg = AlertDialog.Builder(darkCtx)
            .setTitle("Chromium Hardening Audit")
            .setView(root)
            .setPositiveButton("Close", null)
            .setNegativeButton("Reconnect") { _, _ -> relay.tunnelClient.reconnectNow() }
            .create()
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.parseColor("#111827")))
        dlg.show()
    }
}
