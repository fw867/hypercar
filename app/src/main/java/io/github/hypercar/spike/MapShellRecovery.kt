package io.github.hypercar.spike

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withTimeoutOrNull

/** Serialized by the map restore worker. Access identity includes the session and grant revision. */
internal class MapShellRecovery {
    enum class Lane { SHARED, MAP }

    private var owner: Any? = null
    private var failures = 0
    private var missedCallbacks = 0
    private var retryAt = 0L

    @Synchronized fun begin(access: Any, now: Long): Lane? {
        if (owner !== access) {
            owner = access
            failures = 0
            missedCallbacks = 0
            retryAt = 0
        }
        if (now < retryAt) return null
        return if (missedCallbacks >= 2) Lane.MAP else Lane.SHARED
    }

    @Synchronized fun failed(access: Any, now: Long, callbackTimeout: Boolean): Long {
        if (owner !== access) return 0
        // Once the shared record looks stale, reuse one separate map identity until recovery.
        if (missedCallbacks < 2) missedCallbacks = if (callbackTimeout) missedCallbacks + 1 else 0
        val delay = (1000L shl failures).coerceAtMost(15_000L)
        failures = (failures + 1).coerceAtMost(4)
        retryAt = now + delay
        return delay
    }

    @Synchronized fun ready(access: Any) {
        if (owner === access) owner = null
    }
}

internal data class MapHostResult<T>(val host: T?, val diagnostic: String)

/** Neither a late registration nor an attachment that spans a grant change can publish a host. */
internal suspend fun <B : Any, T : Any> awaitMapHost(
    request: Deferred<Boolean>, callback: Deferred<B?>, current: () -> Boolean,
    attach: suspend (B) -> T?,
): MapHostResult<T> {
    var stage = "request"
    fun failed(reason: String) = MapHostResult<T>(null, "map_bind_failed stage=$stage reason=$reason")
    return withTimeoutOrNull(12_000) {
        if (!request.await()) return@withTimeoutOrNull failed("rejected")
        stage = "callback"
        val binder = callback.await() ?: return@withTimeoutOrNull failed("died")
        if (!current()) return@withTimeoutOrNull failed("expired")
        stage = "host"
        val host = attach(binder) ?: return@withTimeoutOrNull failed("host_unavailable")
        if (current()) MapHostResult(host, "connected") else failed("expired")
    } ?: failed("timeout")
}
