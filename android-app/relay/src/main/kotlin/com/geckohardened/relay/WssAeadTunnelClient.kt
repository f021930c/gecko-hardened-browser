package com.geckohardened.relay

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

private const val MUX_FRAME_DATA: Byte = 0x00
private const val MUX_FRAME_OPEN: Byte = 0x01
private const val MUX_FRAME_OPEN_REPLY: Byte = 0x02
private const val MUX_FRAME_EOF: Byte = 0x03
private const val MUX_FRAME_RESET: Byte = 0x04
private const val MUX_FRAME_PING: Byte = 0x05
private const val MUX_FRAME_WINDOW: Byte = 0x06
private const val MUX_HEADER_SIZE = 5
private const val MUX_WINDOW_UPDATE_THRESHOLD = 2 * 1024 * 1024 // 2 MiB credit replenish (8 MiB server window)

/**
 * Bidirectional encrypted TCP stream carried over either a multiplexed /ws/mux socket
 * or a dedicated /ws/tunnel WebSocket (automatic fallback for older servers).
 */
interface TunnelStream : Closeable {
    fun sendData(buf: ByteArray, offset: Int = 0, len: Int = buf.size)
    suspend fun receiveDataChunk(): ByteArray?
    fun sendEof()
}

/**
 * Single-channel ordered encrypted WebSocket stream over /ws/tunnel — eliminates any race
 * between the connect-reply frame (seq=0) and immediate server data frames (seq>=1).
 */
internal class DirectTunnelStream(
    private val webSocket: WebSocket,
    private val sendCipher: FrameCipher,
    private val recvCipher: FrameCipher,
    private val rawFrames: Channel<ByteArray>,
) : TunnelStream {
    private val closed = AtomicBoolean(false)

    override fun sendData(buf: ByteArray, offset: Int, len: Int) {
        if (len <= 0 || closed.get()) return
        val plain = ByteArray(1 + len)
        plain[0] = 0x00 // Data frame
        System.arraycopy(buf, offset, plain, 1, len)
        val encrypted = sendCipher.seal(plain)
        if (!webSocket.send(encrypted.toByteString())) {
            throw IOException("WebSocket send queue full or closed")
        }
    }

    override suspend fun receiveDataChunk(): ByteArray? {
        while (true) {
            val rawResult = rawFrames.receiveCatching()
            if (rawResult.isClosed) {
                val cause = rawResult.exceptionOrNull()
                if (cause != null) throw cause
                return null
            }
            val raw = rawResult.getOrNull() ?: return null
            val plain = try {
                recvCipher.open(raw)
            } catch (e: Exception) {
                runCatching { webSocket.close(1008, "AEAD error") }
                throw e
            }
            if (plain.isEmpty()) continue
            when (plain[0].toInt() and 0xFF) {
                0x00 -> {
                    if (plain.size > 1) {
                        return plain.copyOfRange(1, plain.size)
                    }
                }
                0x01 -> return null // Clean remote TCP EOF
                else -> throw IOException("Unknown inner frame type ${plain[0]}")
            }
        }
    }

    override fun sendEof() {
        if (closed.get()) return
        runCatching {
            val eofEnc = sendCipher.seal(byteArrayOf(0x01))
            webSocket.send(eofEnc.toByteString())
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            rawFrames.close()
            runCatching { webSocket.close(1000, "stream closed") }
        }
    }
}

/**
 * Persistent AEAD WebSocket connection to /ws/mux carrying many concurrent streams.
 * sendLock serializes seal() + ws.send() so AEAD sequence numbers hit the wire in order.
 */
internal class MuxConnection(
    private val ws: WebSocket,
    private val sendCipher: FrameCipher,
    private val onDead: (MuxConnection) -> Unit,
) {
    internal class StreamState {
        val openReply = CompletableDeferred<ByteArray>()
        // Bounded to ~4 MiB by server-side per-stream credit window (MUX_FRAME_WINDOW),
        // so video segments never overflow or trigger spurious RESETs.
        val incoming = Channel<ByteArray>(capacity = Channel.UNLIMITED)
    }

    private val sendLock = Any()
    private val nextStreamId = AtomicInteger(1)
    private val alive = AtomicBoolean(true)
    private val streams = ConcurrentHashMap<Int, StreamState>()

    fun isAlive(): Boolean = alive.get()

    internal fun dispatchDecryptedFrame(plain: ByteArray) {
        if (plain.size < MUX_HEADER_SIZE) return
        val streamId = ((plain[0].toInt() and 0xFF) shl 24) or
            ((plain[1].toInt() and 0xFF) shl 16) or
            ((plain[2].toInt() and 0xFF) shl 8) or
            (plain[3].toInt() and 0xFF)
        val frameType = plain[4]

        when (frameType) {
            MUX_FRAME_PING -> return
            MUX_FRAME_OPEN_REPLY -> {
                val payload = if (plain.size > MUX_HEADER_SIZE) {
                    plain.copyOfRange(MUX_HEADER_SIZE, plain.size)
                } else {
                    ByteArray(0)
                }
                streams[streamId]?.openReply?.complete(payload)
            }
            MUX_FRAME_DATA -> {
                val st = streams[streamId] ?: return
                if (plain.size > MUX_HEADER_SIZE) {
                    val chunk = plain.copyOfRange(MUX_HEADER_SIZE, plain.size)
                    st.incoming.trySend(chunk)
                }
            }
            MUX_FRAME_EOF -> {
                val st = streams.remove(streamId)
                st?.incoming?.close()
            }
            MUX_FRAME_RESET -> {
                val st = streams.remove(streamId) ?: return
                val err = IOException("Stream reset by remote relay")
                st.openReply.completeExceptionally(err)
                st.incoming.close(err)
            }
        }
    }

    internal fun sendFrame(
        streamId: Int,
        frameType: Byte,
        payload: ByteArray? = null,
        offset: Int = 0,
        len: Int = 0,
    ) {
        if (!alive.get()) throw IOException("Mux WebSocket closed")
        val plain = ByteArray(MUX_HEADER_SIZE + len)
        plain[0] = (streamId ushr 24).toByte()
        plain[1] = (streamId ushr 16).toByte()
        plain[2] = (streamId ushr 8).toByte()
        plain[3] = streamId.toByte()
        plain[4] = frameType
        if (payload != null && len > 0) {
            System.arraycopy(payload, offset, plain, MUX_HEADER_SIZE, len)
        }
        synchronized(sendLock) {
            if (!alive.get()) throw IOException("Mux WebSocket closed")
            val encrypted = sendCipher.seal(plain)
            if (!ws.send(encrypted.toByteString())) {
                fail(IOException("Mux WebSocket send queue full or closed"))
                throw IOException("Mux WebSocket send queue full or closed")
            }
        }
    }

    suspend fun openStream(hostBytes: ByteArray, targetPort: Int): TunnelStream {
        if (!alive.get()) throw IOException("Mux WebSocket closed")
        var sid = nextStreamId.getAndIncrement() and 0x7FFFFFFF
        if (sid == 0) sid = nextStreamId.getAndIncrement() and 0x7FFFFFFF

        val st = StreamState()
        streams[sid] = st

        try {
            val req = ByteArray(2 + hostBytes.size + 2)
            req[0] = 0x01 // TCP CONNECT
            req[1] = hostBytes.size.toByte()
            System.arraycopy(hostBytes, 0, req, 2, hostBytes.size)
            ByteBuffer.wrap(req, 2 + hostBytes.size, 2).putShort(targetPort.toShort())

            sendFrame(sid, MUX_FRAME_OPEN, req, 0, req.size)

            val repPlain = withTimeout(20_000L) { st.openReply.await() }
            if (repPlain.size < 3) {
                throw IOException("Malformed mux connect reply")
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
            return MuxTunnelStream(this, sid, st.incoming)
        } catch (e: Exception) {
            streams.remove(sid)
            st.incoming.close()
            if (e !is RemoteDialRejectedException && alive.get()) {
                runCatching { sendFrame(sid, MUX_FRAME_RESET) }
            }
            throw e
        }
    }

    internal fun removeStream(streamId: Int) {
        streams.remove(streamId)
    }

    internal fun fail(cause: Throwable) {
        if (!alive.compareAndSet(true, false)) return
        val err = cause as? IOException ?: IOException(cause.message ?: "Mux closed", cause)
        val keys = streams.keys.toList()
        for (k in keys) {
            streams.remove(k)?.let { st ->
                st.openReply.completeExceptionally(err)
                st.incoming.close(err)
            }
        }
        runCatching { ws.close(1000, "mux closed") }
        onDead(this)
    }

    fun closeQuietly() {
        fail(IOException("Mux connection closed"))
    }
}

internal class MuxTunnelStream(
    private val mux: MuxConnection,
    private val streamId: Int,
    private val incoming: Channel<ByteArray>,
) : TunnelStream {
    private val closed = AtomicBoolean(false)
    private val eofSent = AtomicBoolean(false)
    private var consumedBytes = 0

    override fun sendData(buf: ByteArray, offset: Int, len: Int) {
        if (len <= 0 || closed.get()) return
        var pos = offset
        var remaining = len
        while (remaining > 0) {
            val chunk = minOf(remaining, 64 * 1024)
            mux.sendFrame(streamId, MUX_FRAME_DATA, buf, pos, chunk)
            pos += chunk
            remaining -= chunk
        }
    }

    override suspend fun receiveDataChunk(): ByteArray? {
        val res = incoming.receiveCatching()
        if (res.isClosed) {
            val cause = res.exceptionOrNull()
            if (cause != null) throw cause
            return null
        }
        val chunk = res.getOrNull() ?: return null
        consumedBytes += chunk.size
        if (consumedBytes >= MUX_WINDOW_UPDATE_THRESHOLD && !closed.get() && mux.isAlive()) {
            val delta = consumedBytes
            consumedBytes = 0
            val winBuf = ByteArray(4)
            winBuf[0] = (delta ushr 24).toByte()
            winBuf[1] = (delta ushr 16).toByte()
            winBuf[2] = (delta ushr 8).toByte()
            winBuf[3] = delta.toByte()
            runCatching { mux.sendFrame(streamId, MUX_FRAME_WINDOW, winBuf, 0, 4) }
        }
        return chunk
    }

    override fun sendEof() {
        if (closed.get()) return
        if (eofSent.compareAndSet(false, true)) {
            runCatching { mux.sendFrame(streamId, MUX_FRAME_EOF) }
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            mux.removeStream(streamId)
            incoming.close()
            if (!eofSent.get() && mux.isAlive()) {
                runCatching { mux.sendFrame(streamId, MUX_FRAME_RESET) }
            }
        }
    }
}

class WssAeadTunnelClient {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val rng = SecureRandom()

    private val okHttp = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .pingInterval(12, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .socketFactory(object : javax.net.SocketFactory() {
            private val delegate = getDefault()
            private fun tune(s: java.net.Socket): java.net.Socket {
                runCatching {
                    s.tcpNoDelay = true
                    s.receiveBufferSize = 1024 * 1024
                    s.sendBufferSize = 1024 * 1024
                }
                return s
            }
            override fun createSocket() = tune(delegate.createSocket())
            override fun createSocket(host: String?, port: Int) = tune(delegate.createSocket(host, port))
            override fun createSocket(host: String?, port: Int, localHost: java.net.InetAddress?, localPort: Int) =
                tune(delegate.createSocket(host, port, localHost, localPort))
            override fun createSocket(host: java.net.InetAddress?, port: Int) = tune(delegate.createSocket(host, port))
            override fun createSocket(address: java.net.InetAddress?, port: Int, localAddress: java.net.InetAddress?, localPort: Int) =
                tune(delegate.createSocket(address, port, localAddress, localPort))
        })
        .build()

    private class PreparedTunnel(
        val ws: WebSocket,
        val sendCipher: FrameCipher,
        val recvCipher: FrameCipher,
        val rawFrames: Channel<ByteArray>,
        val createdAtMs: Long,
    ) {
        fun closeQuietly() {
            rawFrames.close()
            runCatching { ws.close(1000, "pool evicted") }
        }
    }

    // Persistent /ws/mux pool (6 sockets idle, 8 while video plays) so high-RTT international
    // links get 6-8 independent TCP congestion windows for crisp 1080p/4K streaming.
    private val muxConnections = CopyOnWriteArrayList<MuxConnection>()
    private val muxRoundRobin = AtomicInteger(0)
    private val muxDialMutex = Mutex()
    private val muxSupported = AtomicBoolean(true)

    // Pre-warmed /ws/tunnel fallback pool (3 sockets idle, 6 while video plays).
    private val tunnelPool = ConcurrentLinkedDeque<PreparedTunnel>()
    private val videoStreamingActive = AtomicBoolean(false)
    private val lastConnectedAtMs = AtomicLong(0L)
    private val fatalBlockActive = AtomicBoolean(false)

    private val _state = MutableStateFlow<TunnelState>(TunnelState.Unconfigured)
    val state: StateFlow<TunnelState> = _state.asStateFlow()

    @Volatile
    private var activeConfig: TunnelEndpointConfig? = null

    @Volatile
    private var captivePortalDetected: Boolean = false

    private var statusLoopJob: Job? = null
    private var activeStatusWs: WebSocket? = null

    private fun targetMuxCount(): Int = if (videoStreamingActive.get()) 8 else 6
    private fun targetTunnelPoolSize(): Int = if (videoStreamingActive.get()) 8 else 4

    fun currentConfig(): TunnelEndpointConfig? = activeConfig

    fun muxStatusSummary(): String {
        val aliveMux = muxConnections.count { it.isAlive() }
        return if (muxSupported.get()) {
            "/ws/mux ($aliveMux/${targetMuxCount()} sockets, 8MiB window)"
        } else {
            "/ws/tunnel fallback (${tunnelPool.size}/${targetTunnelPoolSize()} pooled)"
        }
    }

    fun setVideoStreamingActive(active: Boolean) {
        val prev = videoStreamingActive.getAndSet(active)
        if (active && !prev) {
            val cfg = activeConfig
            if (cfg != null && isReadyForTraffic()) {
                warmPoolsAsync(cfg)
            }
        }
    }

    fun isReadyForTraffic(): Boolean {
        val cfg = activeConfig ?: return false
        if (!cfg.isComplete() || captivePortalDetected || fatalBlockActive.get()) return false
        if (_state.value is TunnelState.Connected) return true
        // 4.5s grace window during transient status-ping / mobile handoffs so active video chunks don't abort
        val lastOk = lastConnectedAtMs.get()
        return lastOk > 0L && (System.currentTimeMillis() - lastOk) <= 4_500L
    }

    private fun clearAllPools() {
        val muxSnapshot = muxConnections.toList()
        muxConnections.clear()
        muxSnapshot.forEach { it.closeQuietly() }

        while (true) {
            val item = tunnelPool.pollFirst() ?: break
            item.closeQuietly()
        }
    }

    private fun warmPoolsAsync(cfg: TunnelEndpointConfig) {
        scope.launch {
            if (!cfg.isComplete() || captivePortalDetected || fatalBlockActive.get()) return@launch
            if (muxSupported.get()) {
                ensureMuxPool(cfg)
            }
            if (!muxSupported.get()) {
                warmTunnelPool(cfg)
            }
        }
    }

    private suspend fun ensureMuxPool(cfg: TunnelEndpointConfig) {
        muxDialMutex.withLock {
            if (activeConfig != cfg || captivePortalDetected || fatalBlockActive.get() || !muxSupported.get()) {
                return
            }
            muxConnections.removeAll { !it.isAlive() }
            val desired = targetMuxCount()
            while (muxConnections.size < desired && activeConfig == cfg && !captivePortalDetected && muxSupported.get()) {
                try {
                    val conn = dialMuxConnection(cfg)
                    if (activeConfig != cfg || captivePortalDetected) {
                        conn.closeQuietly()
                        break
                    }
                    muxConnections.add(conn)
                } catch (e: TunnelHttpException) {
                    if (e.httpCode == 404 || e.httpCode == 405 || e.httpCode == 501) {
                        // Older relay server without /ws/mux — gracefully fall back to /ws/tunnel
                        muxSupported.set(false)
                    }
                    break
                } catch (_: Exception) {
                    break
                }
            }
        }
    }

    private suspend fun warmTunnelPool(cfg: TunnelEndpointConfig) {
        val desired = targetTunnelPoolSize()
        while (tunnelPool.size < desired && activeConfig == cfg && !captivePortalDetected && !fatalBlockActive.get()) {
            val prep = runCatching { dialPreparedTunnel(cfg) }.getOrNull() ?: break
            if (activeConfig != cfg || captivePortalDetected) {
                prep.closeQuietly()
                break
            }
            tunnelPool.addLast(prep)
        }
    }

    fun notifyCaptivePortal(isCaptive: Boolean) {
        val changed = (captivePortalDetected != isCaptive)
        captivePortalDetected = isCaptive
        if (isCaptive) {
            fatalBlockActive.set(true)
            clearAllPools()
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
        clearAllPools()
        muxSupported.set(true)
        fatalBlockActive.set(false)
        lastConnectedAtMs.set(0L)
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
                    fatalBlockActive.set(true)
                    clearAllPools()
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
                val backoffMs = if (attempt == 1) {
                    150L // Instant 150ms fast-reconnect on transient mobile network handoff
                } else {
                    minOf(15_000L, 1_000L * (1L shl minOf(attempt - 2, 4)))
                }
                attempt++
                delay(backoffMs)
            }
        }
    }

    private suspend fun runStatusSession(cfg: TunnelEndpointConfig) {
        val psk = cfg.pskBytes()
        val request = buildAuthenticatedRequest(cfg, psk, "/ws/status")
        val rawFrames = Channel<ByteArray>(capacity = 32)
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

                val encPong = withTimeout(35_000L) { rawFrames.receive() }
                val pongJson = JSONObject(String(recvCipher.open(encPong), Charsets.UTF_8))
                val rtt = maxOf(1L, System.currentTimeMillis() - pongJson.optLong("client_time_ms", sentAt))
                val tzName = pongJson.optString("timezone", "").trim()
                val tzOffset = if (pongJson.has("tz_offset_min")) pongJson.optInt("tz_offset_min") else null

                lastConnectedAtMs.set(System.currentTimeMillis())
                fatalBlockActive.set(false)
                _state.value = TunnelState.Connected(
                    serverUrl = cfg.serverUrl,
                    rttMs = rtt,
                    exitIp = pongJson.optString("exit_ip", "unknown"),
                    serverHostname = pongJson.optString("hostname", "gecko-relay"),
                    serverVersion = pongJson.optString("server_version", "2.11.0"),
                    remoteActiveStreams = pongJson.optLong("active_streams", 0L),
                    serverTimezone = tzName,
                    serverTzOffsetMin = tzOffset,
                )
                warmPoolsAsync(cfg)

                delay(10_000L)
            }
        } finally {
            runCatching { ws.close(1000, "closing status loop") }
        }
    }

    private suspend fun dialMuxConnection(cfg: TunnelEndpointConfig): MuxConnection {
        val psk = cfg.pskBytes()
        val request = buildAuthenticatedRequest(cfg, psk, "/ws/mux")

        val openSignal = CompletableDeferred<Unit>()
        val saltSignal = CompletableDeferred<ByteArray>()
        val recvCipherRef = AtomicReference<FrameCipher?>(null)
        val muxConnRef = AtomicReference<MuxConnection?>(null)

        val ws = okHttp.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    openSignal.complete(Unit)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val raw = bytes.toByteArray()
                    val cipher = recvCipherRef.get()
                    if (cipher == null) {
                        saltSignal.complete(raw)
                        return
                    }
                    val plain = try {
                        cipher.open(raw)
                    } catch (e: Exception) {
                        runCatching { webSocket.close(1008, "AEAD error") }
                        muxConnRef.get()?.fail(e)
                        return
                    }
                    muxConnRef.get()?.dispatchDecryptedFrame(plain)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                    val err = IOException("Server closed /ws/mux ($code $reason)")
                    openSignal.completeExceptionally(err)
                    saltSignal.completeExceptionally(err)
                    muxConnRef.get()?.fail(err)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val err = classifyFailure(t, response)
                    openSignal.completeExceptionally(err)
                    saltSignal.completeExceptionally(err)
                    muxConnRef.get()?.fail(err)
                }
            },
        )

        try {
            withTimeout(15_000L) { openSignal.await() }

            val clientSalt = ByteArray(AeadProtocol.SALT_SIZE).also { rng.nextBytes(it) }
            if (!ws.send(clientSalt.toByteString())) {
                throw IOException("Failed sending client salt on /ws/mux")
            }
            val serverSalt = withTimeout(10_000L) { saltSignal.await() }
            if (serverSalt.size != AeadProtocol.SALT_SIZE) {
                throw SecurityException("Invalid server salt length (${serverSalt.size})")
            }

            val keys = AeadProtocol.deriveSessionKeys(psk, clientSalt, serverSalt)
            val sendCipher = FrameCipher(keys.clientToServerKey)
            val conn = MuxConnection(
                ws = ws,
                sendCipher = sendCipher,
                onDead = { dead -> muxConnections.remove(dead) },
            )
            muxConnRef.set(conn)
            recvCipherRef.set(FrameCipher(keys.serverToClientKey))
            return conn
        } catch (e: Exception) {
            runCatching { ws.close(1000, "mux handshake failed") }
            throw e
        }
    }

    private suspend fun dialPreparedTunnel(cfg: TunnelEndpointConfig): PreparedTunnel {
        val psk = cfg.pskBytes()
        val request = buildAuthenticatedRequest(cfg, psk, "/ws/tunnel")

        val rawFrames = Channel<ByteArray>(capacity = Channel.UNLIMITED)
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
                    rawFrames.close()
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val err = classifyFailure(t, response)
                    openSignal.close(err)
                    rawFrames.close(err)
                }
            },
        )

        try {
            withTimeout(15_000L) { openSignal.receive() }

            val clientSalt = ByteArray(AeadProtocol.SALT_SIZE).also { rng.nextBytes(it) }
            if (!ws.send(clientSalt.toByteString())) {
                throw IOException("Failed sending client salt")
            }
            val serverSalt = withTimeout(10_000L) { rawFrames.receive() }
            if (serverSalt.size != AeadProtocol.SALT_SIZE) {
                throw SecurityException("Invalid server salt length (${serverSalt.size})")
            }

            val keys = AeadProtocol.deriveSessionKeys(psk, clientSalt, serverSalt)
            return PreparedTunnel(
                ws = ws,
                sendCipher = FrameCipher(keys.clientToServerKey),
                recvCipher = FrameCipher(keys.serverToClientKey),
                rawFrames = rawFrames,
                createdAtMs = System.currentTimeMillis(),
            )
        } catch (e: Exception) {
            rawFrames.close()
            runCatching { ws.close(1000, "handshake failed") }
            throw e
        }
    }

    private fun pickAliveMuxConnection(): MuxConnection? {
        val snapshot = muxConnections.filter { it.isAlive() }
        if (snapshot.isEmpty()) return null
        val idx = (muxRoundRobin.getAndIncrement() and 0x7FFFFFFF) % snapshot.size
        return snapshot[idx]
    }

    /**
     * Opens an authenticated, end-to-end AES-256-GCM encrypted TCP stream.
     * Prefers the 2-3 socket persistent /ws/mux pool (0-ms stream startup, no HoL stall);
     * automatically falls back to the adaptive pre-warmed /ws/tunnel pool on older servers.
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

        // 1. Fast path: persistent /ws/mux pool (2-3 round-robin AEAD WebSockets)
        if (muxSupported.get()) {
            var muxConn = pickAliveMuxConnection()
            if (muxConn == null) {
                ensureMuxPool(cfg)
                muxConn = pickAliveMuxConnection()
            } else if (muxConnections.size < targetMuxCount()) {
                warmPoolsAsync(cfg)
            }
            if (muxConn != null) {
                try {
                    return muxConn.openStream(hostBytes, targetPort)
                } catch (e: RemoteDialRejectedException) {
                    throw e
                } catch (_: Exception) {
                    // Stale mux socket: replace in background and fall through cleanly
                    muxConn.closeQuietly()
                    warmPoolsAsync(cfg)
                }
            }
        }

        // 2. Fallback path: adaptive pre-warmed /ws/tunnel pool (3 idle / 6 while streaming)
        return openDirectTunnelStream(cfg, hostBytes, targetPort)
    }

    private suspend fun openDirectTunnelStream(
        cfg: TunnelEndpointConfig,
        hostBytes: ByteArray,
        targetPort: Int,
    ): TunnelStream {
        var prep: PreparedTunnel? = null
        val now = System.currentTimeMillis()
        while (true) {
            val candidate = tunnelPool.pollFirst() ?: break
            if (!candidate.rawFrames.isClosedForReceive && (now - candidate.createdAtMs) <= 18_000L) {
                prep = candidate
                break
            } else {
                candidate.closeQuietly()
            }
        }
        if (prep == null) {
            prep = dialPreparedTunnel(cfg)
        }
        warmPoolsAsync(cfg)

        val ws = prep.ws
        val sendCipher = prep.sendCipher
        val recvCipher = prep.recvCipher
        val rawFrames = prep.rawFrames

        try {
            // Send encrypted Connect Request (seq = 0)
            val reqPlain = ByteArray(2 + hostBytes.size + 2)
            reqPlain[0] = 0x01 // TCP CONNECT
            reqPlain[1] = hostBytes.size.toByte()
            System.arraycopy(hostBytes, 0, reqPlain, 2, hostBytes.size)
            ByteBuffer.wrap(reqPlain, 2 + hostBytes.size, 2).putShort(targetPort.toShort())

            if (!ws.send(sendCipher.seal(reqPlain).toByteString())) {
                throw IOException("Failed sending encrypted connect request")
            }

            // Read encrypted Server Connect Reply (seq = 0)
            val encReply = withTimeout(20_000L) { rawFrames.receive() }
            val repPlain = recvCipher.open(encReply)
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

            return DirectTunnelStream(ws, sendCipher, recvCipher, rawFrames)
        } catch (e: Exception) {
            rawFrames.close()
            runCatching { ws.close(1000, "stream setup failed") }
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
