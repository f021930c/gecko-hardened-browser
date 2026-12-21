/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.reference.browser.relay

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaDrm
import java.util.UUID

/**
 * Reports the device's Widevine security level, HDCP level, and secure (DRM) hardware decoders so
 * premium-title playback failures (e.g. Disney/Marvel/Universal on JioHotstar) can be diagnosed.
 */
object MediaDrmProbe {
    private val WIDEVINE_UUID: UUID = UUID.fromString("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed")

    fun report(): String = buildString {
        appendLine("=== Widevine DRM (Premium Video) ===")
        if (!runCatching { MediaDrm.isCryptoSchemeSupported(WIDEVINE_UUID) }.getOrDefault(false)) {
            appendLine("• Widevine: NOT SUPPORTED on this device")
            return@buildString
        }
        val drm = runCatching { MediaDrm(WIDEVINE_UUID) }.getOrNull()
        if (drm == null) {
            appendLine("• Widevine: failed to open MediaDrm")
            return@buildString
        }
        try {
            fun prop(name: String) = runCatching { drm.getPropertyString(name) }.getOrDefault("?")
            val level = prop("securityLevel")
            appendLine("• Security Level: $level" + if (level == "L1") " (HD/Studio OK)" else " (SD only on most OTT)")
            appendLine("• HDCP: ${prop("hdcpLevel")} (max ${prop("maxHdcpLevel")})")
            appendLine("• CDM Version: ${prop("version")}")
        } finally {
            runCatching { drm.close() }
        }

        val secure = mutableSetOf<String>()
        runCatching {
            MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
                .filter { !it.isEncoder }
                .forEach { info ->
                    info.supportedTypes.forEach { mime ->
                        if (mime.startsWith("video/")) {
                            val caps = runCatching { info.getCapabilitiesForType(mime) }.getOrNull()
                            if (caps?.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback) == true) {
                                secure += mime.removePrefix("video/")
                            }
                        }
                    }
                }
        }
        appendLine("• Secure HW Decoders: " + if (secure.isEmpty()) "none" else secure.sorted().joinToString())
    }
}
