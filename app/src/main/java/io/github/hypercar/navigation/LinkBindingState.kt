package io.github.hypercar.navigation

/** One reader owns its retries and invalidates callbacks from an earlier binding. */
internal class LinkBindingState {
    private var generation = 0L
    private var closed = false
    private var guidanceRetryUsed = false
    private var pendingGuidance: (() -> Boolean)? = null
    private var waitingForRetry = false
    var attempts = 0
        private set
    val retryDelayMillis: Long get() = (2000L * attempts.coerceAtLeast(1)).coerceAtMost(15_000)

    @Synchronized fun begin(): Long? {
        if (closed || attempts >= 8) return null
        waitingForRetry = false
        attempts++
        return ++generation
    }
    // Coalesce turns during an in-flight bind. On failure, revalidate the latest
    // route before spending either the route or reader allowance.
    @Synchronized fun offerGuidance(claim: () -> Boolean): Boolean {
        if (closed || guidanceRetryUsed || attempts == 0) return false
        val first = pendingGuidance == null
        pendingGuidance = claim
        return first && waitingForRetry && attempts >= 2
    }

    @Synchronized fun beginForGuidance(): Long? {
        if (closed || !waitingForRetry || attempts < 2 || guidanceRetryUsed) return null
        val claim = pendingGuidance ?: return null
        pendingGuidance = null
        if (!claim()) return null
        waitingForRetry = false
        guidanceRetryUsed = true
        return ++generation
    }
    @Synchronized fun accepts(token: Long): Boolean = !closed && generation == token
    @Synchronized fun registered(token: Long) { if (accepts(token)) mapStarted() }
    @Synchronized fun mapStarted() {
        if (closed) return
        attempts = 0
        pendingGuidance = null
        waitingForRetry = false
    }
    @Synchronized fun invalidate(token: Long) {
        if (!accepts(token)) return
        waitingForRetry = attempts > 0
        generation++
    }
    @Synchronized fun close() { closed = true; pendingGuidance = null; generation++ }
}
