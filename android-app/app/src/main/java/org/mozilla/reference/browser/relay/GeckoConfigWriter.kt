/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.reference.browser.relay

import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.Yaml
import java.io.File

/**
 * Generates an owner-only (0600) geckoview-config.yaml in private internal storage
 * before EngineProvider creates GeckoRuntime.
 */
object GeckoConfigWriter {
    private const val CONFIG_FILENAME = "geckoview-config.yaml"

    fun buildHardenedPrefsMap(loopbackSocksPort: Int): Map<String, Any> {
        require(loopbackSocksPort in 1..65535) {
            "Invalid loopback SOCKS5 port: $loopbackSocksPort"
        }
        return linkedMapOf(
            // 1. Core SOCKS5 Proxy & Fail-Closed Routing
            "network.proxy.type" to 1,
            "network.proxy.socks" to "127.0.0.1",
            "network.proxy.socks_port" to loopbackSocksPort,
            "network.proxy.socks_version" to 5,
            "network.proxy.socks_remote_dns" to true,
            "network.proxy.failover_direct" to false,
            "network.proxy.no_proxies_on" to "",
            "network.proxy.allow_hijacking_localhost" to true,
            "network.proxy.share_proxy_settings" to false,

            // 2. DNS, DoH / TRR & Speculative Connection Lockdown
            "network.trr.mode" to 5,
            "network.trr.uri" to "",
            "network.trr.bootstrapAddr" to "",
            "network.dns.disablePrefetch" to true,
            "network.dns.disablePrefetchFromHTTPS" to true,
            "network.predictor.enabled" to false,
            "network.predictor.enable-prefetch" to false,
            "network.prefetch-next" to false,
            "network.http.speculative-parallel-limit" to 0,

            // 3. Disable HTTP/3 (QUIC) & Alt-Svc UDP Upgrades
            "network.http.http3.enabled" to false,
            "network.http.altsvc.enabled" to false,
            "network.http.altsvc.oe" to false,

            // 4. Kill WebRTC / STUN / ICE / mDNS Leaks
            "media.peerconnection.enabled" to false,
            "media.peerconnection.ice.default_address_only" to true,
            "media.peerconnection.ice.no_host" to true,
            "media.peerconnection.ice.proxy_only_if_behind_proxy" to true,

            // 5. Enable Widevine DRM (EME), Hardware Video Decoding & Seamless OTT Autoplay
            "media.eme.enabled" to true,
            "media.eme.require-app-approval" to false,
            "media.mediadrm-widevinecdm.visible" to true,
            "media.gmp-widevinecdm.visible" to true,
            "media.gmp-widevinecdm.enabled" to true,
            "media.hardware-video-decoding.enabled" to true,
            "media.navigator.mediacapabilities.enabled" to true,
            "media.autoplay.default" to 0,
            "media.autoplay.blocking_policy" to 0,

            // 5b. Widevine DRM compatibility on Android L1 devices (e.g. Pixel 6):
            // - allow-insecure=true is REQUIRED so SW_SECURE_DECODE (L3) streams do not fail MediaCodec ProcessConstruct
            // - hdcp-policy-check=false because GeckoView/Fennec does not implement getStatusForPolicy (throws NotSupportedError)
            // - eme.hevc / hevc=false so OTT players stay on stable AVC1/H.264 instead of switching into broken encrypted HEVC
            "media.eme.encrypted-media-encryption-scheme.enabled" to true,
            "media.eme.hdcp-policy-check.enabled" to false,
            "media.eme.hevc.enabled" to false,
            "media.eme.vp9-in-mp4.enabled" to true,
            "media.hevc.enabled" to false,
            "media.av1.enabled" to true,
            "media.mediasource.enabled" to true,
            "media.mediasource.mp4.enabled" to true,
            "media.mediasource.webm.enabled" to true,
            "media.android-media-codec.enabled" to true,
            "media.android-media-codec.preferred" to true,
            "media.mediadrm-widevinecdm.allow-insecure" to true,

            // 6. Silence Gecko Background "Phone-Home" & Captive-Portal Probes
            "network.captive-portal-service.enabled" to false,
            "network.connectivity-service.enabled" to false,
            "datareporting.healthreport.uploadEnabled" to false,
            "datareporting.policy.dataSubmissionEnabled" to false,
            "toolkit.telemetry.enabled" to false,
            "toolkit.telemetry.unified" to false,
            "toolkit.telemetry.archive.enabled" to false,
            "app.shield.optoutstudies.enabled" to false,
            "browser.discovery.enabled" to false,
            "browser.safebrowsing.malware.enabled" to false,
            "browser.safebrowsing.phishing.enabled" to false,
            "browser.safebrowsing.downloads.enabled" to false,
            "browser.region.network.url" to "",
            "geo.enabled" to false,
            "geo.provider.network.url" to "",
            "dom.push.enabled" to false,
            "dom.push.connection.enabled" to false,
        )
    }

    fun serializeYaml(loopbackSocksPort: Int): String {
        val options = DumperOptions().apply {
            defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
            isPrettyFlow = true
        }
        val root = linkedMapOf<String, Any>(
            "prefs" to buildHardenedPrefsMap(loopbackSocksPort),
        )
        return Yaml(options).dump(root)
    }

    fun writeToInternalStorage(filesDir: File, loopbackSocksPort: Int): String {
        if (!filesDir.exists()) {
            filesDir.mkdirs()
        }
        val configFile = File(filesDir, CONFIG_FILENAME)
        configFile.writeText(serializeYaml(loopbackSocksPort), Charsets.UTF_8)
        configFile.setReadable(false, false)
        configFile.setReadable(true, true)
        configFile.setWritable(false, false)
        configFile.setWritable(true, true)
        configFile.setExecutable(false, false)
        return configFile.absolutePath
    }
}
