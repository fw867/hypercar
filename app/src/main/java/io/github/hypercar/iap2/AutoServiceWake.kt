package io.github.hypercar.iap2

/** One automatic candidate scan, including its no-candidate wait. A UUID is
 * only a wake hint. The normal scan still checks bond, class and service. */
internal class AutoServiceWake(private val wake: () -> Unit) {
    private var probing: String? = null
    private var positiveDuringProbe = false
    private var hint: String? = null
    private var closed = false

    @Synchronized fun begin(address: String) {
        probing = address
        positiveDuringProbe = false
    }

    @Synchronized fun report(address: String) {
        if (closed || hint != null) return
        if (probing.equals(address, true)) {
            // Let the active SDP receiver finish. Interrupting it can discard
            // its positive result before Android updates the UUID cache.
            positiveDuringProbe = true
        } else {
            hint = address
            wake()
        }
    }

    @Synchronized fun finish(found: Boolean) {
        val address = probing ?: return
        probing = null
        if (!found && positiveDuringProbe) report(address)
    }

    @Synchronized fun bonded(address: String) {
        if (!closed && hint == null && !probing.equals(address, true)) wake()
    }

    @Synchronized fun close(): String? {
        closed = true
        return hint
    }

    // Only the idle worker waits for cache publication. New ACL/selection
    // events interrupt the wait. No callback starts SDP or dials a socket.
    fun awaitCache(current: () -> Boolean, cached: () -> Boolean, interrupted: (Long) -> Boolean) {
        for (ms in listOf(50L, 100L, 150L)) {
            if (!current() || cached() || interrupted(ms)) return
        }
    }
}
