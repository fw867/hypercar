package io.github.hypercar.yadea

/** Only the session that entered self-draw startup may stop the shared caster. */
internal class YadeaSelfDrawLease {
    private var started = false

    suspend fun <T> start(owner: Long, startCaster: suspend () -> T): T {
        check(owner != 0L && !started)
        started = true
        return startCaster()
    }

    suspend fun close(stopCaster: suspend () -> Unit) {
        if (!started) return
        started = false
        stopCaster()
    }
}
