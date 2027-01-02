package com.geckohardened.relay

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.DataInputStream
import java.io.EOFException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom

data class LoopbackCredentials(
    val port: Int,
    val username: String,
    val password: String,
)

/**
 * Process-lifetime 127.0.0.1:<ephemeral> SOCKS5 server enforcing:
 * - Strictly bound to 127.0.0.1 loopback (supports both Gecko C++ native SOCKS5 0x00 NO_AUTH
 *   from geckoview-config.yaml AND RFC 1929 0x02 Username/Password auth when offered)
 * - TCP CONNECT (0x01) only (rejects BIND & UDP ASSOCIATE)
 * - ATYP DNS-leak canary tracking (counts ATYP=0x03 DOMAINNAME vs raw IP literals)
 * - Destination localhost/LAN SSRF block
 * - Fail-closed rejection whenever WssAeadTunnelClient is not Connected
 */
class LoopbackSocks5Server(
    private val tunnelClient: WssAeadTunnelClient,
    val telemetry: RelayTelemetry = RelayTelemetry(),
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val rng = SecureRandom()

    val socksUsername: String = randomHexToken(16)
    val socksPassword: String = randomHexToken(24)

    private var serverSocket: ServerSocket? = null

    @Volatile
    var boundPort: Int = -1
        private set

    @Synchronized
    fun startOnce(): LoopbackCredentials {
        val existing = serverSocket
        if (existing != null && !existing.isClosed) {
            return LoopbackCredentials(boundPort, socksUsername, socksPassword)
        }
        val srv = ServerSocket(0, 256, InetAddress.getByName("127.0.0.1"))
        serverSocket = srv
        boundPort = srv.localPort

        scope.launch {
            while (!srv.isClosed) {
                val client = try {
                    srv.accept()
                } catch (_: Exception) {
                    if (srv.isClosed) break else continue
                }
                scope.launch {
                    runCatching { handleClient(client) }
                }
            }
        }
        return LoopbackCredentials(boundPort, socksUsername, socksPassword)
    }

    private suspend fun handleClient(socket: Socket) {
        socket.use { sock ->
            // Enforce strict loopback peer check
            if (!sock.inetAddress.isLoopbackAddress) {
                telemetry.blockedAuthCount.incrementAndGet()
                return
            }
            sock.tcpNoDelay = true
            runCatching {
                sock.receiveBufferSize = 512 * 1024
                sock.sendBufferSize = 512 * 1024
            }
            sock.soTimeout = 25_000
            val input = DataInputStream(sock.getInputStream())
            val output = sock.getOutputStream()

            // 1. SOCKS5 Method Negotiation (RFC 1928)
            // GeckoView's C++ nsSOCKSIOLayer configured via geckoview-config.yaml sends 0x00 (NO_AUTH),
            // while WebExtension proxy.onRequest sends 0x02 (RFC 1929). Support both cleanly on 127.0.0.1.
            val ver = input.readUnsignedByte()
            if (ver != 0x05) return
            val nMethods = input.readUnsignedByte()
            val methods = ByteArray(nMethods)
            input.readFully(methods)

            when {
                methods.contains(0x02.toByte()) -> {
                    output.write(byteArrayOf(0x05, 0x02))
                    output.flush()

                    val authVer = input.readUnsignedByte()
                    if (authVer != 0x01) return
                    val uLen = input.readUnsignedByte()
                    val uBytes = ByteArray(uLen).also { input.readFully(it) }
                    val pLen = input.readUnsignedByte()
                    val pBytes = ByteArray(pLen).also { input.readFully(it) }

                    val uOk = MessageDigest.isEqual(uBytes, socksUsername.toByteArray(Charsets.UTF_8))
                    val pOk = MessageDigest.isEqual(pBytes, socksPassword.toByteArray(Charsets.UTF_8))
                    if (!uOk || !pOk) {
                        telemetry.blockedAuthCount.incrementAndGet()
                        output.write(byteArrayOf(0x01, 0x01))
                        output.flush()
                        return
                    }
                    output.write(byteArrayOf(0x01, 0x00))
                    output.flush()
                }
                methods.contains(0x00.toByte()) -> {
                    output.write(byteArrayOf(0x05, 0x00))
                    output.flush()
                }
                else -> {
                    telemetry.blockedAuthCount.incrementAndGet()
                    output.write(byteArrayOf(0x05, 0xFF.toByte()))
                    output.flush()
                    return
                }
            }

            // 2. SOCKS5 Command Request
            val reqVer = input.readUnsignedByte()
            val cmd = input.readUnsignedByte()
            input.readUnsignedByte() // RSV
            val atyp = input.readUnsignedByte()
            if (reqVer != 0x05) return

            if (cmd != 0x01) {
                writeSocksReply(output, 0x07) // Reject BIND & UDP ASSOCIATE
                return
            }

            val targetHost = when (atyp) {
                0x03 -> { // DOMAINNAME (Expected when network.proxy.socks_remote_dns = true)
                    telemetry.domainConnectCount.incrementAndGet()
                    val domainLen = input.readUnsignedByte()
                    val domainBytes = ByteArray(domainLen).also { input.readFully(it) }
                    String(domainBytes, Charsets.UTF_8)
                }
                0x01 -> { // IPv4 literal — record DNS leak canary!
                    telemetry.rawIpConnectCount.incrementAndGet()
                    val ipBytes = ByteArray(4).also { input.readFully(it) }
                    InetAddress.getByAddress(ipBytes).hostAddress ?: return
                }
                0x04 -> { // IPv6 literal — record DNS leak canary!
                    telemetry.rawIpConnectCount.incrementAndGet()
                    val ipBytes = ByteArray(16).also { input.readFully(it) }
                    InetAddress.getByAddress(ipBytes).hostAddress ?: return
                }
                else -> {
                    writeSocksReply(output, 0x08)
                    return
                }
            }
            val targetPort = input.readUnsignedShort()

            // 3. Localhost / RFC 1918 SSRF Guard
            if (isForbiddenLocalTarget(targetHost)) {
                telemetry.blockedLocalTargetCount.incrementAndGet()
                writeSocksReply(output, 0x02)
                return
            }

            // 4. Fail-Closed Tunnel Gate
            if (!tunnelClient.isReadyForTraffic()) {
                telemetry.failClosedRejectCount.incrementAndGet()
                writeSocksReply(output, 0x01)
                return
            }

            val tunnelStream = try {
                tunnelClient.openStream(targetHost, targetPort)
            } catch (e: RemoteDialRejectedException) {
                telemetry.lastStreamEvent.set("Remote rejected $targetHost:$targetPort (${e.message})")
                val socksErr = when (e.statusCode) {
                    0x02 -> 0x02
                    0x04 -> 0x04
                    else -> 0x05
                }
                writeSocksReply(output, socksErr)
                return
            } catch (e: Exception) {
                telemetry.lastStreamEvent.set("Tunnel error on $targetHost:$targetPort (${e.message})")
                telemetry.failClosedRejectCount.incrementAndGet()
                writeSocksReply(output, 0x01)
                return
            }

            // 5. Connected! Remove handshake read timeout and bridge bidirectionally
            telemetry.lastStreamEvent.set("OK -> $targetHost:$targetPort")
            sock.soTimeout = 0
            runCatching { sock.tcpNoDelay = true }
            writeSocksReply(output, 0x00)

            telemetry.activeLocalStreams.incrementAndGet()
            try {
                tunnelStream.use { stream ->
                    val writerJob = scope.launch {
                        try {
                            while (true) {
                                val chunk = stream.receiveDataChunk() ?: break
                                output.write(chunk)
                                output.flush()
                            }
                            runCatching { sock.shutdownOutput() }
                        } catch (_: Exception) {
                            runCatching { sock.close() }
                        }
                    }

                    val buf = ByteArray(64 * 1024)
                    try {
                        while (true) {
                            val n = try {
                                input.read(buf)
                            } catch (_: EOFException) {
                                -1
                            }
                            if (n < 0) {
                                stream.sendEof()
                                break
                            }
                            if (n > 0) {
                                stream.sendData(buf, 0, n)
                            }
                        }
                    } catch (_: Exception) {
                        // Local socket closed
                    } finally {
                        writerJob.join()
                    }
                }
            } finally {
                telemetry.activeLocalStreams.decrementAndGet()
            }
        }
    }

    private fun writeSocksReply(out: OutputStream, rep: Int) {
        out.write(byteArrayOf(0x05, rep.toByte(), 0x00, 0x01, 0, 0, 0, 0, 0, 0))
        out.flush()
    }

    private fun randomHexToken(numBytes: Int): String {
        val b = ByteArray(numBytes).also { rng.nextBytes(it) }
        return TunnelEndpointConfig.bytesToHex(b)
    }

    companion object {
        fun isForbiddenLocalTarget(host: String): Boolean {
            val h = host.trim().lowercase().removePrefix("[").removeSuffix("]")
            if (h.isEmpty() || h == "localhost" || h.endsWith(".localhost") || h == "::1" || h == "0.0.0.0") {
                return true
            }
            val parts = h.split('.')
            if (parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }) {
                val a = parts[0].toInt()
                val b = parts[1].toInt()
                if (a == 127 || a == 10 || a == 0) return true
                if (a == 169 && b == 254) return true
                if (a == 192 && b == 168) return true
                if (a == 172 && b in 16..31) return true
                if (a == 100 && b in 64..127) return true
            }
            if (h.startsWith("fe80:") || h.startsWith("fc") || h.startsWith("fd")) {
                return true
            }
            return false
        }
    }
}
