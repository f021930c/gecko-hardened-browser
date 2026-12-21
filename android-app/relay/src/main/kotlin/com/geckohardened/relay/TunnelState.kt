package com.geckohardened.relay

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

sealed class TunnelState {
    data object Unconfigured : TunnelState()

    data class Connecting(
        val serverUrl: String,
        val attempt: Int = 1,
    ) : TunnelState()

    data class Connected(
        val serverUrl: String,
        val rttMs: Long,
        val exitIp: String,
        val serverHostname: String,
        val serverVersion: String,
        val remoteActiveStreams: Long,
        val serverTimezone: String = "",
        val serverTzOffsetMin: Int? = null,
    ) : TunnelState()

    data class Blocked(
        val reason: String,
        val httpCode: Int? = null,
        val isCaptivePortal: Boolean = false,
    ) : TunnelState()
}

data class RelaySnapshot(
    val boundLoopbackPort: Int,
    val domainConnectCount: Long,
    val rawIpConnectCount: Long,
    val blockedAuthCount: Long,
    val blockedLocalTargetCount: Long,
    val failClosedRejectCount: Long,
    val activeLocalStreams: Long,
    val lastStreamEvent: String,
)

class RelayTelemetry {
    val domainConnectCount = AtomicLong(0)
    val rawIpConnectCount = AtomicLong(0)
    val blockedAuthCount = AtomicLong(0)
    val blockedLocalTargetCount = AtomicLong(0)
    val failClosedRejectCount = AtomicLong(0)
    val activeLocalStreams = AtomicLong(0)
    val lastStreamEvent = AtomicReference("No stream attempts yet")

    fun snapshot(boundPort: Int): RelaySnapshot = RelaySnapshot(
        boundLoopbackPort = boundPort,
        domainConnectCount = domainConnectCount.get(),
        rawIpConnectCount = rawIpConnectCount.get(),
        blockedAuthCount = blockedAuthCount.get(),
        blockedLocalTargetCount = blockedLocalTargetCount.get(),
        failClosedRejectCount = failClosedRejectCount.get(),
        activeLocalStreams = activeLocalStreams.get(),
        lastStreamEvent = lastStreamEvent.get(),
    )
}
