package com.geckohardened.browser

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

        // Proxy & fail-closed kill-switch invariants
        assertEquals(1, prefs["network.proxy.type"])
        assertEquals("127.0.0.1", prefs["network.proxy.socks"])
        assertEquals(54321, prefs["network.proxy.socks_port"])
        assertEquals(5, prefs["network.proxy.socks_version"])
        assertEquals(true, prefs["network.proxy.socks_remote_dns"])
        assertEquals(false, prefs["network.proxy.failover_direct"])
        assertEquals("", prefs["network.proxy.no_proxies_on"])

        // DoH / TRR off by choice (exit DNS authority)
        assertEquals(5, prefs["network.trr.mode"])
        assertEquals(true, prefs["network.dns.disablePrefetch"])

        // Kill UDP HTTP/3 (QUIC) & WebRTC leaks
        assertEquals(false, prefs["network.http.http3.enabled"])
        assertEquals(false, prefs["network.http.altsvc.enabled"])
        assertEquals(false, prefs["media.peerconnection.enabled"])

        // Silence background captive-portal & connectivity pings
        assertEquals(false, prefs["network.captive-portal-service.enabled"])
        assertEquals(false, prefs["network.connectivity-service.enabled"])
    }
}
