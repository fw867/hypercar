package io.github.hypercar.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** Network callbacks and address/capability publication need not arrive together. */
internal object VerifiedWifiWait {
    const val ASSOCIATED_ADDRESS_WAIT_MS = 12_000L
    enum class CallbackWait { SIGNAL, SYSTEM_NETWORK, TIMEOUT, HINT_EXPIRED, SUPERSEDED }
    private class ReplacedRequest : CancellationException("Wi-Fi request replaced")

    fun addressBudget(remainingMs: Long, associated: Boolean): Long =
        remainingMs.coerceIn(0L, if (associated) ASSOCIATED_ADDRESS_WAIT_MS else 3_000L)

    suspend fun awaitCallback(
        waitMs: Long,
        now: () -> Long,
        credentialsCurrent: () -> Boolean,
        poll: suspend (Long) -> Boolean,
        hintCheckMillis: Long? = null,
        keepHint: suspend () -> Boolean = { true },
        lateDeliveryGraceMs: () -> Long = { 0 },
        recheckHintOnExpiry: Boolean = false,
        useVerifiedSystemNetwork: suspend () -> Boolean = { false },
        onWaiting: () -> Unit = {},
    ): CallbackWait {
        val deadline = now() + waitMs
        var checkpoint = hintCheckMillis?.takeIf { it < deadline }
        var hintExpiry: Long? = null
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!credentialsCurrent()) return CallbackWait.SUPERSEDED
            val time = now()
            if (hintExpiry?.let { time >= it } == true) {
                if (!recheckHintOnExpiry || time >= deadline || !keepHint()) return CallbackWait.HINT_EXPIRED
                hintExpiry = null
                continue
            }
            if (time >= deadline) return CallbackWait.TIMEOUT
            val check = checkpoint
            if (check != null && time >= check) {
                checkpoint = null
                if (!keepHint()) hintExpiry = minOf(deadline, now() + lateDeliveryGraceMs())
                continue
            }
            if (poll(minOf(200L, (check ?: hintExpiry ?: deadline) - time))) {
                return if (credentialsCurrent()) CallbackWait.SIGNAL else CallbackWait.SUPERSEDED
            }
            onWaiting()
            if (now() < minOf(deadline, hintExpiry ?: deadline) && useVerifiedSystemNetwork()) {
                currentCoroutineContext().ensureActive()
                return if (credentialsCurrent()) CallbackWait.SYSTEM_NETWORK else CallbackWait.SUPERSEDED
            }
        }
    }

    /** Detach only a pending request. A callback that wins the detach keeps its address budget. */
    suspend fun <T> afterHint(
        deadline: Long,
        now: () -> Long,
        current: () -> Boolean,
        associated: () -> Boolean,
        detachPending: () -> Boolean,
        probe: suspend () -> T?,
    ): T? {
        await(0, now, current, probe)?.let { return it }
        if (!associated() && detachPending()) return null
        if (!associated()) return null
        return await(addressBudget(deadline - now(), associated = true), now, current, probe)
    }

    suspend fun <T> await(
        waitMs: Long,
        now: () -> Long,
        current: () -> Boolean,
        probe: suspend () -> T?,
    ): T? {
        val started = now()
        suspend fun checkedProbe(): T? {
            currentCoroutineContext().ensureActive()
            if (!current()) throw ReplacedRequest()
            val value = probe()
            currentCoroutineContext().ensureActive()
            if (!current()) throw ReplacedRequest()
            return value
        }
        if (waitMs <= 0) return checkedProbe() // final non-waiting check at the system deadline
        return withTimeoutOrNull(waitMs) {
            var value = checkedProbe()
            while (value == null && now() - started < waitMs) {
                delay(minOf(200L, waitMs - (now() - started)))
                value = checkedProbe()
            }
            value
        }
    }

    /** A handed-off association keeps the original request's deadline. */
    suspend fun <T> awaitRetained(
        deadline: Long,
        now: () -> Long,
        current: () -> Boolean,
        probe: suspend () -> T?,
    ): T? = try {
        await(addressBudget(deadline - now(), associated = true), now, current, probe)
    } catch (_: ReplacedRequest) {
        null
    }
}
