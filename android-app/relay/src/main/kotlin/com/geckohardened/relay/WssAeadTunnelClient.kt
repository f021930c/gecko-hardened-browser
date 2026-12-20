package com.geckohardened.relay

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.net.URI
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class TunnelStream internal constructor(
    private val webSocket: WebSocket,
    private val sendCipher: FrameCipher,
    internal val incomingChunks: Channel<ByteArray>,
) : Closeable {
    private val closed = AtomicBoolean(false)

    fun sendData(buf: ByteArray, offset: Int = 0, len: Int = buf.size) {
        if (len <= 0 || closed.get()) return
        val plain = ByteArray(1 + len)
        plain[0] = 0x00 // Data frame
        System.arraycopy(buf, offset, plain, 1, len)
        val encrypted = sendCipher.seal(plain)
        if (!webSocket.send(encrypted.toByteString())) {
            throw IOException("WebSocket send queue full or closed")
        }
    }

    fun sendEof() {
        if (closed.get()) return
        runCatching {
            val eofEnc = sendCipher.seal(byteArrayOf(0x01))
            webSocket.send(eofEnc.toByteString())
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            incomingChunks.close()
            runCatching { webSocket.close(1000, "stream closed") }
        }
    }
}

class WssAeadTunnelClient {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val rng = SecureRandom()

    private val okHttp = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // WebSockets are long-lived
        .followRedirects(false) // Crucial: surface HTTP 302 from Cloudflare Access / Pangolin SSO!
        .followSslRedirects(false)
        .pingInterval(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val _state = MutableStateFlow<TunnelState>(TunnelState.Unconfigured)
    val state: StateFlow<TunnelState> = _state.asStateFlow()

    @Volatile
    private var activeConfig: TunnelEndpointConfig? = null

    @Volatile
    private var captivePortalDetected: Boolean = false

    private var statusLoopJob: Job? = null
    private var activeStatusWs: WebSocket? = null

    fun currentConfig(): TunnelEndpointConfig? = activeConfig

    fun isReadyForTraffic(): Boolean {
        val cfg = activeConfig ?: return false
        if (!cfg.isComplete() || captivePortalDetected) return false
        return _state.value is TunnelState.Connected
    }

    fun notifyCaptivePortal(isCaptive: Boolean) {
        val changed = (captivePortalDetected != isCaptive)
        captivePortalDetected = isCaptive
        if (isCaptive) {
            statusLoopJob?.cancel()
            runCatching { activeStatusWs?.close(1000, "captive portal") }
            activeStatusWs = null
            _state.value = TunnelState.Blocked(
                reason = "Captive Portal detected on Wi-Fi — encrypted tunnel blocked (fail-closed).",
                isCaptivePortal = true,
            )
        } else if (changed && activeConfig?.isComplete() == true) {
            reconnectIfDisconnected()
        }
    }

    fun updateConfig(config: TunnelEndpointConfig?) {
        val prev = activeConfig
        activeConfig = config
        if (prev == config && (_state.value is TunnelState.Connected || _state.value is TunnelState.Connecting)) {
            return
        }
        reconnectNow()
    }

    /**
     * Triggered by Android NetworkCallback.onAvailable — never aborts an active handshake
     * or healthy Connected socket (preventing mid-handshake salt EOF storms).
     */
    @Synchronized
    fun reconnectIfDisconnected() {
        val cfg = activeConfig ?: return
        if (!cfg.isComplete() || captivePortalDetected) return
        val current = _state.value
        val jobAlive = statusLoopJob?.isActive == true
        if (jobAlive && (current is TunnelState.Connected || current is TunnelState.Connecting)) {
            return
        }
        reconnectNow()
    }

    @Synchronized
    fun reconnectNow() {
        statusLoopJob?.cancel()
        runCatching { activeStatusWs?.close(1000, "reconfiguring") }
        activeStatusWs = null

        val cfg = activeConfig
        if (cfg == null || !cfg.isComplete()) {
            _state.value = TunnelState.Unconfigured
            return
        }
        if (captivePortalDetected) {
            _state.value = TunnelState.Blocked(
                reason = "Captive Portal detected on Wi-Fi — authenticate Wi-Fi before tunneling.",
                isCaptivePortal = true,
            )
            return
        }

        statusLoopJob = scope.launch {
            var attempt = 1
            while (isActive) {
                _state.value = TunnelState.Connecting(cfg.serverUrl, attempt)
                try {
                    runStatusSession(cfg)
                    attempt = 1
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: TunnelHttpException) {
                    _state.value = TunnelState.Blocked(
                        reason = e.userMessage,
                        httpCode = e.httpCode,
                        isCaptivePortal = captivePortalDetected,
                    )
                } catch (e: Exception) {
                    _state.value = TunnelState.Blocked(
                        reason = e.message ?: "Tunnel disconnected",
                        isCaptivePortal = captivePortalDetected,
                    )
                }
                val backoffMs = minOf(15_000L, 1_000L * (1L shl minOf(attempt - 1, 4)))
                attempt++
                delay(backoffMs)
            }
        }
    }

    private suspend fun runStatusSession(cfg: TunnelEndpointConfig) {
        val psk = cfg.pskBytes()
        val request = buildAuthenticatedRequest(cfg, psk, "/ws/status")
        val rawFrames = Channel<ByteArray>(capacity = 16)
        val openSignal = Channel<Unit>(capacity = 1)

        val ws = okHttp.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    openSignal.trySend(Unit)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    rawFrames.trySend(bytes.toByteArray())
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                    rawFrames.close(IOException("Server closed status socket ($code $reason)"))
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val err = classifyFailure(t, response)
                    openSignal.close(err)
                    rawFrames.close(err)
                }
            },
        )
        activeStatusWs = ws

        try {
            withTimeout(15_000L) { openSignal.receive() }

            val clientSalt = ByteArray(AeadProtocol.SALT_SIZE).also { rng.nextBytes(it) }
            if (!ws.send(clientSalt.toByteString())) {
                throw IOException("Failed sending client salt on /ws/status")
            }
            val serverSalt = withTimeout(10_000L) { rawFrames.receive() }
            if (serverSalt.size != AeadProtocol.SALT_SIZE) {
                throw SecurityException("Invalid server salt length (${serverSalt.size})")
            }

            val keys = AeadProtocol.deriveSessionKeys(psk, clientSalt, serverSalt)
            val sendCipher = FrameCipher(keys.clientToServerKey)
            val recvCipher = FrameCipher(keys.serverToClientKey)

            while (true) {
                val sentAt = System.currentTimeMillis()
                val pingJson = JSONObject()
                    .put("type", "ping")
                    .put("client_time_ms", sentAt)
                    .toString()
                    .toByteArray(Charsets.UTF_8)

                if (!ws.send(sendCipher.seal(pingJson).toByteString())) {
                    throw IOException("Status keepalive send failed")
                }

                val encPong = withTimeout(15_000L) { rawFrames.receive() }
                val pongJson = JSONObject(String(recvCipher.open(encPong), Charsets.UTF_8))
                val rtt = maxOf(1L, System.currentTimeMillis() - pongJson.optLong("client_time_ms", sentAt))

                _state.value = TunnelState.Connected(
                    serverUrl = cfg.serverUrl,
                    rttMs = rtt,
                    exitIp = pongJson.optString("exit_ip", "unknown"),
                    serverHostname = pongJson.optString("hostname", "windows-relay"),
                    serverVersion = pongJson.optString("server_version", "1.0.0"),
                    remoteActiveStreams = pongJson.optLong("active_streams", 0L),
                )

                delay(15_000L) // Stays well inside Cloudflare Tunnel 100s & Pangolin 90s idle limits
            }
        } finally {
            runCatching { ws.close(1000, "closing status loop") }
        }
    }

    /**
     * Opens an authenticated, end-to-end AES-256-GCM encrypted TCP stream over /ws/tunnel.
     */
    suspend fun openStream(targetHost: String, targetPort: Int): TunnelStream {
        val cfg = activeConfig ?: throw IOException("Tunnel URL not configured")
        if (!isReadyForTraffic()) {
            throw IOException("Tunnel not connected — blocking stream fail-closed")
        }
        val hostBytes = targetHost.toByteArray(Charsets.UTF_8)
        require(hostBytes.isNotEmpty() && hostBytes.size <= 255) {
            "Invalid target host length (${hostBytes.size})"
        }
        require(targetPort in 1..65535) { "Invalid target port $targetPort" }

        val psk = cfg.pskBytes()
        val request = buildAuthenticatedRequest(cfg, psk, "/ws/tunnel")

        val handshakeFrames = Channel<ByteArray>(capacity = 4)
        val dataChunks = Channel<ByteArray>(capacity = 64)
        val openSignal = Channel<Unit>(capacity = 1)

        val recvCipherRef = AtomicReference<FrameCipher?>(null)
        val handshakeComplete = AtomicBoolean(false)

        val ws = okHttp.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    openSignal.trySend(Unit)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val raw = bytes.toByteArray()
                    if (!handshakeComplete.get()) {
                        handshakeFrames.trySend(raw)
                        return
                    }
                    try {
                        val cipher = recvCipherRef.get() ?: throw IOException("Missing receive cipher")
                        val plain = cipher.open(raw)
                        if (plain.isEmpty()) return
                        when (plain[0].toInt() and 0xFF) {
                            0x00 -> {
                                if (plain.size > 1) {
                                    val chunk = plain.copyOfRange(1, plain.size)
                                    val res = dataChunks.trySend(chunk)
                                    if (!res.isSuccess) {
                                        // Backpressure fallback
                                        kotlinx.coroutines.runBlocking {
                                            runCatching { dataChunks.send(chunk) }
                                        }
                                    }
                                }
                            }
                            0x01 -> {
                                dataChunks.close() // Clean remote EOF
                            }
                            else -> {
                                dataChunks.close(IOException("Unknown inner frame type ${plain[0]}"))
                            }
                        }
                    } catch (e: Exception) {
                        webSocket.close(1008, "AEAD error")
                        dataChunks.close(e)
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                    handshakeFrames.close()
                    dataChunks.close()
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val err = classifyFailure(t, response)
                    openSignal.close(err)
                    handshakeFrames.close(err)
                    dataChunks.close(err)
                }
            },
        )

        try {
            withTimeout(15_000L) { openSignal.receive() }

            // 1. 32-byte salt exchange
            val clientSalt = ByteArray(AeadProtocol.SALT_SIZE).also { rng.nextBytes(it) }
            if (!ws.send(clientSalt.toByteString())) {
                throw IOException("Failed sending client salt")
            }
            val serverSalt = withTimeout(10_000L) { handshakeFrames.receive() }
            if (serverSalt.size != AeadProtocol.SALT_SIZE) {
                throw SecurityException("Invalid server salt length")
            }

            val keys = AeadProtocol.deriveSessionKeys(psk, clientSalt, serverSalt)
            val sendCipher = FrameCipher(keys.clientToServerKey)
            val rCipher = FrameCipher(keys.serverToClientKey)
            recvCipherRef.set(rCipher)

            // 2. Send encrypted Connect Request (seq = 0)
            val reqPlain = ByteArray(2 + hostBytes.size + 2)
            reqPlain[0] = 0x01 // TCP CONNECT
            reqPlain[1] = hostBytes.size.toByte()
            System.arraycopy(hostBytes, 0, reqPlain, 2, hostBytes.size)
            ByteBuffer.wrap(reqPlain, 2 + hostBytes.size, 2).putShort(targetPort.toShort())

            if (!ws.send(sendCipher.seal(reqPlain).toByteString())) {
                throw IOException("Failed sending encrypted connect request")
            }

            // 3. Read encrypted Server Connect Reply (seq = 0)
            val encReply = withTimeout(20_000L) { handshakeFrames.receive() }
            val repPlain = rCipher.open(encReply)
            if (repPlain.size < 3) {
                throw IOException("Malformed connect reply")
            }
            val status = repPlain[0].toInt() and 0xFF
            if (status != 0x00) {
                val msgLen = ((repPlain[1].toInt() and 0xFF) shl 8) or (repPlain[2].toInt() and 0xFF)
                val errMsg = if (repPlain.size >= 3 + msgLen && msgLen > 0) {
                    String(repPlain, 3, msgLen, Charsets.UTF_8)
                } else {
                    "Remote dial rejected (code 0x${status.toString(16)})"
                }
                throw RemoteDialRejectedException(status, errMsg)
            }

            handshakeComplete.set(true)
            return TunnelStream(ws, sendCipher, dataChunks)
        } catch (e: Exception) {
            runCatching { ws.close(1000, "handshake failed") }
            throw e
        }
    }

    private fun buildAuthenticatedRequest(
        cfg: TunnelEndpointConfig,
        psk: ByteArray,
        endpointPath: String,
    ): Request {
        val upgradeUrl = cfg.buildOkHttpUpgradeUrl(endpointPath)
        val exactPath = URI(upgradeUrl).rawPath.ifEmpty { endpointPath }

        val nonceBytes = ByteArray(16).also { rng.nextBytes(it) }
        val nonceHex = TunnelEndpointConfig.bytesToHex(nonceBytes)
        val timestamp = (System.currentTimeMillis() / 1000L).toString()
        val hmacHex = AeadProtocol.computeUpgradeHmac(psk, "GET", exactPath, timestamp, nonceHex)

        val builder = Request.Builder().url(upgradeUrl)
        for (h in cfg.edgeHeaders) {
            val k = h.name.trim()
            if (k.isNotEmpty()) {
                builder.header(k, h.value.trim())
            }
        }
        builder.header("X-Relay-Timestamp", timestamp)
        builder.header("X-Relay-Nonce", nonceHex)
        builder.header("X-Relay-Auth", hmacHex)
        return builder.build()
    }

    private fun classifyFailure(t: Throwable, response: Response?): Exception {
        val code = response?.code
        if (code != null) {
            val msg = when (code) {
                301, 302, 303, 307, 308 ->
                    "Edge Auth Redirect (HTTP $code) — Cloudflare Access or Pangolin SSO intercepted request; check your token headers."
                401 ->
                    "Relay Unauthorized (HTTP 401) — check your 64-hex Relay PSK and phone clock."
                403 ->
                    "Edge Forbidden (HTTP 403) — check Pangolin / Cloudflare Access token permissions."
                502, 503, 504 ->
                    "Bad Gateway (HTTP $code) — Edge is reachable, but gecko-relay.exe on Windows is stopped or wrong local port."
                else ->
                    "Server returned HTTP $code during WebSocket upgrade."
            }
            return TunnelHttpException(code, msg, t)
        }
        return IOException(t.message ?: "Network connection to tunnel failed", t)
    }
}

class TunnelHttpException(
    val httpCode: Int,
    val userMessage: String,
    cause: Throwable? = null,
) : IOException(userMessage, cause)

class RemoteDialRejectedException(
    val statusCode: Int,
    message: String,
) : IOException(message)
