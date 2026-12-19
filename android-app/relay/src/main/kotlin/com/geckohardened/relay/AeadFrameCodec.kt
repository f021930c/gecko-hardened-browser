package com.geckohardened.relay

import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Byte-for-byte implementation of docs/ai/PROTOCOL_SPEC.md matching Go windows-server/internal/crypto/aead.go.
 */
object AeadProtocol {
    const val SALT_SIZE = 32
    const val KEY_SIZE = 32
    const val NONCE_SIZE = 12
    const val SEQ_HEADER_SIZE = 8
    const val GCM_TAG_BITS = 128
    const val GCM_TAG_BYTES = 16
    const val INFO_C2S = "gecko-relay-v1-c2s"
    const val INFO_S2C = "gecko-relay-v1-s2c"

    fun computeUpgradeHmac(
        psk: ByteArray,
        method: String,
        path: String,
        timestamp: String,
        nonceHex: String,
    ): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(psk, "HmacSHA256"))
        val msg = "$method\n$path\n$timestamp\n$nonceHex".toByteArray(Charsets.UTF_8)
        return TunnelEndpointConfig.bytesToHex(mac.doFinal(msg))
    }

    /**
     * RFC 5869 HKDF-SHA256 Extract + Expand for a 32-byte key.
     */
    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: String): ByteArray {
        val extractMac = Mac.getInstance("HmacSHA256")
        extractMac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = extractMac.doFinal(ikm)

        val expandMac = Mac.getInstance("HmacSHA256")
        expandMac.init(SecretKeySpec(prk, "HmacSHA256"))
        expandMac.update(info.toByteArray(Charsets.UTF_8))
        expandMac.update(0x01.toByte())
        return expandMac.doFinal().copyOf(KEY_SIZE)
    }

    data class SessionKeys(
        val clientToServerKey: ByteArray,
        val serverToClientKey: ByteArray,
    )

    fun deriveSessionKeys(psk: ByteArray, clientSalt: ByteArray, serverSalt: ByteArray): SessionKeys {
        require(psk.size == KEY_SIZE && clientSalt.size == SALT_SIZE && serverSalt.size == SALT_SIZE) {
            "Invalid PSK or salt size"
        }
        val combinedSalt = ByteArray(SALT_SIZE * 2)
        System.arraycopy(clientSalt, 0, combinedSalt, 0, SALT_SIZE)
        System.arraycopy(serverSalt, 0, combinedSalt, SALT_SIZE, SALT_SIZE)
        return SessionKeys(
            clientToServerKey = hkdfSha256(psk, combinedSalt, INFO_C2S),
            serverToClientKey = hkdfSha256(psk, combinedSalt, INFO_S2C),
        )
    }
}

/**
 * Directional monotonic AES-256-GCM frame sealer/opener.
 * Wire layout: [8-byte seq big-endian][AES-256-GCM ciphertext + 16-byte tag], AAD = 8-byte seq.
 */
class FrameCipher(keyBytes: ByteArray) {
    private val keySpec = SecretKeySpec(keyBytes, "AES")
    private val lock = Any()
    private var seq: Long = 0L // treated as unsigned uint64

    fun seal(plaintext: ByteArray, offset: Int = 0, length: Int = plaintext.size): ByteArray {
        synchronized(lock) {
            check(seq != -1L) { "FrameCipher sequence exhausted" }
            val currentSeq = seq
            seq += 1L

            val aad = ByteArray(AeadProtocol.SEQ_HEADER_SIZE)
            ByteBuffer.wrap(aad).putLong(currentSeq)

            val nonce = ByteArray(AeadProtocol.NONCE_SIZE)
            System.arraycopy(aad, 0, nonce, 4, AeadProtocol.SEQ_HEADER_SIZE)

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(AeadProtocol.GCM_TAG_BITS, nonce))
            cipher.updateAAD(aad)

            val out = ByteArray(AeadProtocol.SEQ_HEADER_SIZE + length + AeadProtocol.GCM_TAG_BYTES)
            System.arraycopy(aad, 0, out, 0, AeadProtocol.SEQ_HEADER_SIZE)
            val written = cipher.doFinal(plaintext, offset, length, out, AeadProtocol.SEQ_HEADER_SIZE)
            return if (AeadProtocol.SEQ_HEADER_SIZE + written == out.size) {
                out
            } else {
                out.copyOf(AeadProtocol.SEQ_HEADER_SIZE + written)
            }
        }
    }

    fun open(frame: ByteArray): ByteArray {
        synchronized(lock) {
            require(frame.size >= AeadProtocol.SEQ_HEADER_SIZE + AeadProtocol.GCM_TAG_BYTES) {
                "Encrypted frame too short (${frame.size} bytes)"
            }
            val gotSeq = ByteBuffer.wrap(frame, 0, AeadProtocol.SEQ_HEADER_SIZE).long
            if (gotSeq != seq) {
                throw SecurityException("Unexpected AEAD sequence: got ${java.lang.Long.toUnsignedString(gotSeq)}, expected ${java.lang.Long.toUnsignedString(seq)}")
            }
            seq += 1L

            val aad = frame.copyOfRange(0, AeadProtocol.SEQ_HEADER_SIZE)
            val nonce = ByteArray(AeadProtocol.NONCE_SIZE)
            System.arraycopy(aad, 0, nonce, 4, AeadProtocol.SEQ_HEADER_SIZE)

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(AeadProtocol.GCM_TAG_BITS, nonce))
            cipher.updateAAD(aad)
            return cipher.doFinal(frame, AeadProtocol.SEQ_HEADER_SIZE, frame.size - AeadProtocol.SEQ_HEADER_SIZE)
        }
    }
}
