package io.github.hypercar.net

import java.io.Closeable
import java.io.IOException
import kotlinx.coroutines.delay

/** Captures one session's network; cancelling it never changes another session's lease. */
internal class SessionSocketLease<N>(val network: N, rfcommRegistration: Long? = null) {
    private val lock = Any()
    @Volatile private var active = true
    val isActive: Boolean get() = active && rfcommTargetCurrent
    @Volatile private var transportEnded = false
    private var lastFeedbackUptimeMs = -1L
    fun noteFeedbackReply(uptimeMs: Long) = synchronized(lock) {
        lastFeedbackUptimeMs = maxOf(lastFeedbackUptimeMs, uptimeMs)
    }
    fun hasFeedbackAfter(uptimeMs: Long): Boolean = synchronized(lock) {
        active && !transportEnded && lastFeedbackUptimeMs > uptimeMs
    }
    val blocksBluetoothInbound: Boolean get() = isActive && !transportEnded
    @Volatile var rfcommRegistration: Long? = rfcommRegistration
        private set
    @Volatile private var isRfcommTargetCurrent: () -> Boolean = { true }
    val rfcommTargetCurrent: Boolean get() = isRfcommTargetCurrent()

    fun acceptRecord(): Boolean = synchronized(lock) {
        if (!isActive || transportEnded) return false
        // RECORD established the Wi-Fi session even if Bluetooth has already reached EOF.
        isRfcommTargetCurrent = { true }
        true
    }

    private var pendingWifiLossChecks = 0
    @Volatile var endedDuringWifiLossCheck = false
        private set

    fun beginWifiLossCheck(): Boolean = synchronized(lock) {
        if (!active || transportEnded) return false
        pendingWifiLossChecks++
        true
    }
    fun finishWifiLossCheck() = synchronized(lock) { pendingWifiLossChecks-- }

    fun noteTransportEnded() = synchronized(lock) {
        transportEnded = true
        if (pendingWifiLossChecks > 0) endedDuringWifiLossCheck = true
    }

    enum class WifiLossResult { KEEP, ROUTE_LOST, NO_REPLY, STALE }

    suspend fun verifyWifiLoss(observedAt: Long, current: () -> Boolean, routeAlive: () -> Boolean): WifiLossResult {
        // Usually decided at 2.5 s. If the route survives, allow native's 1 s poll +
        // 3 s reply timeout, including its one retry, before declaring missing feedback.
        delay(2_500)
        repeat(7) { check ->
            if (!current()) return WifiLossResult.STALE
            if (!routeAlive()) return WifiLossResult.ROUTE_LOST
            if (hasFeedbackAfter(observedAt)) return WifiLossResult.KEEP
            if (check < 6) delay(1_000)
        }
        return WifiLossResult.NO_REPLY
    }

    fun endedWithRfcomm(registration: Long): Boolean = transportEnded && rfcommRegistration == registration

    fun bindRfcomm(registration: Long, targetCurrent: () -> Boolean = { true }) = synchronized(lock) {
        if (active && !transportEnded) {
            rfcommRegistration = registration
            isRfcommTargetCurrent = targetCurrent
        }
    }

    fun invalidate() = synchronized(lock) { active = false }

    private fun checkActive() {
        if (!isActive) throw IOException("session socket lease closed")
    }

    /** handoff 必须导出独立 FD；原 Java socket 成功失败都关闭（本项目 minSdk=31）。 */
    fun <S : Closeable, R> open(
        create: () -> S,
        bind: (N, S) -> Unit,
        connect: (S) -> Unit,
        handoff: (S) -> R,
    ): R {
        checkActive()
        val socket = create()
        try {
            bind(network, socket)
            checkActive()
            connect(socket)
            // Invalidation may happen while connect blocks. Never hand that socket to Rust.
            return synchronized(lock) {
                checkActive()
                handoff(socket)
            }
        } finally {
            runCatching { socket.close() }
        }
    }
}
