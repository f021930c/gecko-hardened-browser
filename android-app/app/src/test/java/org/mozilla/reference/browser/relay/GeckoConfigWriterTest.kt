/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.reference.browser.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.yaml.snakeyaml.Yaml

class GeckoConfigWriterTest {

    @Test
    fun generatesValidSnakeYamlWithAllHardeningInvariants() {
        val yamlText = GeckoConfigWriter.serializeYaml(54321)
        val parsed = Yaml().load<Map<String, Any>>(yamlText)
        assertTrue(parsed.containsKey("prefs"))

        @Suppress("UNCHECKED_CAST")
        val prefs = parsed["prefs"] as Map<String, Any>

        assertEquals(1, prefs["network.proxy.type"])
        assertEquals("127.0.0.1", prefs["network.proxy.socks"])
        assertEquals(54321, prefs["network.proxy.socks_port"])
        assertEquals(5, prefs["network.proxy.socks_version"])
        assertEquals(true, prefs["network.proxy.socks_remote_dns"])
        assertEquals(false, prefs["network.proxy.failover_direct"])
        assertEquals("", prefs["network.proxy.no_proxies_on"])

        assertEquals(5, prefs["network.trr.mode"])
        assertEquals(true, prefs["network.dns.disablePrefetch"])
        assertEquals(false, prefs["network.http.http3.enabled"])
        assertEquals(false, prefs["network.http.altsvc.enabled"])
        assertEquals(false, prefs["media.peerconnection.enabled"])
        assertEquals(true, prefs["media.eme.enabled"])
        assertEquals(false, prefs["media.eme.require-app-approval"])
        assertEquals(true, prefs["media.mediadrm-widevinecdm.visible"])
        assertEquals(true, prefs["media.mediadrm-widevinecdm.allow-insecure"])
        assertEquals(false, prefs["media.eme.hdcp-policy-check.enabled"])
        assertEquals(false, prefs["media.eme.hevc.enabled"])
        assertEquals(false, prefs["media.hevc.enabled"])
        assertEquals(0, prefs["media.autoplay.default"])
        assertEquals(false, prefs["network.captive-portal-service.enabled"])
        assertEquals(false, prefs["network.connectivity-service.enabled"])
    }
}
