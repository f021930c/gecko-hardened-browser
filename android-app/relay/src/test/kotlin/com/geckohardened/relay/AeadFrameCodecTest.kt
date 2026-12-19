package com.geckohardened.relay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AeadFrameCodecTest {

    /**
     * Exact deterministic byte-level parity test against Go windows-server/internal/crypto/aead_test.go.
     */
    @Test
    fun matchesGoServerProtocolVectors() {
        val psk = TunnelEndpointConfig.hexToBytes(
            "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
        )
        val clientSalt = ByteArray(32) { 0xAA.toByte() }
        val serverSalt = ByteArray(32) { 0x55.toByte() }

        val hmac = AeadProtocol.computeUpgradeHmac(
            psk = psk,
            method = "GET",
            path = "/ws/status",
            timestamp = "1734633000",
            nonceHex = "0123456789abcdef0123456789abcdef",
        )
        assertEquals(
            "9ebed1a6a1dfc3e0c3b0db21cbaf3e40609dbb281d06e850877d13cdeacb7aa3",
            hmac,
        )

        val keys = AeadProtocol.deriveSessionKeys(psk, clientSalt, serverSalt)
        assertEquals(
            "fa73254a15db0a11a98cf279da319fed5966c9b322f457e6f4999c39b9ceb632",
            TunnelEndpointConfig.bytesToHex(keys.clientToServerKey),
        )
        assertEquals(
            "669062510b6a9362bf0f962bedc3287910ece471ae316b5d47c0ab8b402391f4",
            TunnelEndpointConfig.bytesToHex(keys.serverToClientKey),
        )

        // Decrypt exact frames sealed by Go server test!
        val goFrame0 = TunnelEndpointConfig.hexToBytes(
            "00000000000000002dfd018e3fb7ba568a9b7cf08bc09916aae4b20bbb199b2152c82d4502"
        )
        val goFrame1 = TunnelEndpointConfig.hexToBytes(
            "0000000000000001746692977c801babafadfc7ea60c32f516de8fbee84ea916038e9917b6"
        )
        val opener = FrameCipher(keys.clientToServerKey)
        assertArrayEquals("hello-gecko-0".toByteArray(), opener.open(goFrame0))
        assertArrayEquals("hello-gecko-1".toByteArray(), opener.open(goFrame1))
    }

    @Test
    fun blocksLocalTargetsWithoutTriggeringDns() {
        assertTrue(LoopbackSocks5Server.isForbiddenLocalTarget("localhost"))
        assertTrue(LoopbackSocks5Server.isForbiddenLocalTarget("127.0.0.1"))
        assertTrue(LoopbackSocks5Server.isForbiddenLocalTarget("192.168.1.1"))
        assertTrue(LoopbackSocks5Server.isForbiddenLocalTarget("10.0.0.5"))
        assertTrue(LoopbackSocks5Server.isForbiddenLocalTarget("100.64.0.1"))
        assertTrue(LoopbackSocks5Server.isForbiddenLocalTarget("[::1]"))
        assertFalse(LoopbackSocks5Server.isForbiddenLocalTarget("example.com"))
        assertFalse(LoopbackSocks5Server.isForbiddenLocalTarget("1.1.1.1"))
    }
}
