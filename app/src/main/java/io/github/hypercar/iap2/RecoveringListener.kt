package io.github.hypercar.iap2

import java.io.Closeable
import java.io.IOException

/** 每轮启动单独持有资源；旧轮次的关闭不会碰到新轮次的监听 socket。 */
internal class RecoveringListener<S : Closeable, C : Closeable>(
    private val ownerAlive: () -> Boolean,
    private val open: () -> S,
    private val accept: (S) -> C,
    private val onFailure: (FailureStage, IOException) -> Unit,
    private val awaitRetry: () -> Unit,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    private val onRegistered: () -> Unit = {},
) : Closeable {
    enum class FailureStage { REGISTER, ACCEPT }

    data class Diagnostics(
        val registrations: Int = 0,
        val registerFailures: Int = 0,
        val acceptFailures: Int = 0,
        val lastFailure: FailureStage? = null,
        val lastRecoveryMs: Long? = null,
    )

    // Only the accept worker updates these counters. Readers get one immutable snapshot.
    @Volatile var diagnostics = Diagnostics()
        private set
    private var failedSince: Long? = null
    @Volatile private var stopped = false
    @Volatile private var socket: S? = null
    val isRegistered: Boolean get() = active() && socket != null
    private fun active() = !stopped && ownerAlive()

    // Serialize publication only. Opening, accepting and retiring sockets can all block.
    @Synchronized private fun replace(expected: S?, next: S?): Boolean {
        if (socket !== expected || stopped) return false
        socket = next
        return true
    }

    /** Publish the replacement before retiring the socket blocked in accept(). */
    fun refresh(current: () -> Boolean): Boolean = refresh(current) {}

    fun refresh(current: () -> Boolean, onError: (IOException) -> Unit): Boolean {
        val old = socket ?: return false
        if (!active() || !current()) return false
        val next = try { socketOperation(open) } catch (error: IOException) {
            onError(error)
            return false
        }
        if (!active() || !current() || !replace(old, next)) {
            runCatching { next.close() }
            return false
        }
        runCatching { old.close() }
        return active() && socket === next
    }

    /**
     * Keep all three accept workers live until the ordered replacement is complete.
     * The lock order is always primary, discovery, phone. The final current check
     * must only sample state, without taking the admission or marker monitor.
     */
    fun refreshWithMarkers(
        discovery: RecoveringListener<S, C>,
        phone: RecoveringListener<S, C>,
        current: () -> Boolean,
        onWithdraw: (server: S, primary: Boolean) -> Unit,
        onError: (Int, IOException) -> Unit,
    ): Boolean {
        val group = listOf(this, discovery, phone)
        val old = group.map { it.socket ?: return false }
        val next = ArrayList<S>(group.size)
        fun unchanged() = group.indices.all { group[it].active() && group[it].socket === old[it] }
        var committed = false
        try {
            for ((index, listener) in group.withIndex()) {
                if (!unchanged() || !current()) return false
                try {
                    next.add(socketOperation(listener.open))
                } catch (error: IOException) {
                    onError(index, error)
                    return false
                }
            }
            synchronized(this) {
                synchronized(discovery) {
                    synchronized(phone) {
                        if (!current() || !unchanged()) return false
                        for (index in group.indices) group[index].socket = next[index]
                        committed = true
                    }
                }
            }
            return true
        } finally {
            try {
                // open() already exposed these channels to the peer. Only an
                // uncommitted server has no accept worker to deliver a queued
                // connection. Discovery never carries iAP2.
                if (!committed) {
                    next.getOrNull(0)?.let { onWithdraw(it, true) }
                    next.getOrNull(2)?.let { onWithdraw(it, false) }
                }
            } finally {
                // A successful accept on a retiring server still belongs to its worker.
                (if (committed) old else next).forEach { runCatching { it.close() } }
            }
        }
    }

    fun acceptNext(): C? {
        while (active()) {
            var accepting: S? = null
            var stage = FailureStage.REGISTER
            try {
                val listener = socket ?: socketOperation(open).let { created ->
                    if (!active()) { runCatching { created.close() }; return null }
                    if (replace(null, created)) {
                        if (!active()) { close(); return null }
                        diagnostics = diagnostics.copy(
                            registrations = diagnostics.registrations + 1,
                            lastRecoveryMs = failedSince?.let { nowMillis() - it },
                        )
                        failedSince = null
                        onRegistered()
                    } else runCatching { created.close() }
                    socket
                } ?: continue
                if (!active()) { close(); return null }
                accepting = listener
                stage = FailureStage.ACCEPT
                val connection = socketOperation { accept(listener) }
                if (!active()) { runCatching { connection.close() }; close(); return null }
                return connection
            } catch (error: IOException) {
                // A retired accept must never close its replacement or delay it by a retry.
                if (accepting != null && !replace(accepting, null)) continue
                accepting?.let { runCatching { it.close() } }
                if (!active()) return null
                if (failedSince == null) failedSince = nowMillis()
                diagnostics = when (stage) {
                    FailureStage.REGISTER -> diagnostics.copy(registerFailures = diagnostics.registerFailures + 1, lastFailure = stage)
                    FailureStage.ACCEPT -> diagnostics.copy(acceptFailures = diagnostics.acceptFailures + 1, lastFailure = stage)
                }
                onFailure(stage, error)
                awaitRetry()
            }
        }
        close()
        return null
    }

    private inline fun <T> socketOperation(operation: () -> T): T = try {
        operation()
    } catch (error: RuntimeException) {
        throw IOException("蓝牙监听 socket 操作失败：${error.javaClass.simpleName}", error)
    }

    override fun close() {
        val old = synchronized(this) {
            stopped = true
            socket.also { socket = null }
        }
        old?.let { runCatching { it.close() } }
    }
}
