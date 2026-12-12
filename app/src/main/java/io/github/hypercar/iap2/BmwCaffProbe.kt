package io.github.hypercar.iap2

import io.github.hypercar.headunit.HeadUnitProfiles
import java.util.concurrent.CountDownLatch

/** One opportunity per connection attempt, even when the ordinary profiles reconnect. */
internal class BmwCaffProbe(val attempt: Long, val inboundGraceMs: Long = NORMAL_GRACE_MS) {
    companion object {
        const val NORMAL_GRACE_MS = 3_000L
        const val CTRL_GRACE_MS = 15_000L
        const val DEFAULT_SDP_MS = 2_500L
        private const val ID6_SDP_MS = 7_000L

        fun target(profile: String, explicit: String?, hint: String?, bonded: Set<String>, knownBmw: Set<String>): String? {
            if (profile != HeadUnitProfiles.BMW_ID85.id && profile != HeadUnitProfiles.BMW_ID6.id) return null
            if (!explicit.isNullOrBlank()) return bonded.firstOrNull { it.equals(explicit, true) }
            if (profile == HeadUnitProfiles.BMW_ID6.id) return null
            val eligible = bonded.intersect(knownBmw)
            return eligible.firstOrNull { it.equals(hint, true) } ?: eligible.singleOrNull()
        }
    }
    private var peer: String? = null
    private var lastConnectedPeer: String? = null
    private var ctrlReadySince: Long? = null
    private var connectedSince = 0L
    @Volatile var attempted = false
        private set
    @Volatile var finished = false
        private set
    @Volatile var cancelled = false
        private set
    private var closePending: (() -> Unit)? = null
    private var advertised = false
    private var ctrlReadyLast = false
    private var ordinarySince = 0L

    enum class Decision { WAIT, ENTER_CTRL_GRACE, DIAL }

    // One fetch per probe. An inbound connection or invitation can end the wait immediately.
    internal val sdpDone = CountDownLatch(1)
    internal data class Service(val result: String, val source: String)

    internal fun resolveService(
        id6: Boolean,
        compatibility: Boolean,
        current: () -> Boolean,
        cached: () -> Boolean,
        fetch: (Long) -> String,
    ): Service {
        val id6Fallback = id6 && !compatibility
        fun active() = !finished && current()
        if (!active()) return Service("cancelled", "none")
        if (!compatibility && cached()) {
            return Service(if (active()) "present" else "cancelled", "uuid-cache")
        }
        val result = fetch(if (id6Fallback) ID6_SDP_MS else DEFAULT_SDP_MS)
        if (!active()) return Service("cancelled", "uuid-fetch")
        // A late platform cache update may outlive ACTION_UUID. Never override an explicit absence.
        if (id6Fallback && result == "timeout" && cached()) {
            return Service(if (active()) "present" else "cancelled", "uuid-cache-after-timeout")
        }
        return Service(result, "uuid-fetch")
    }

    /** The caller proves ctrlReady belongs to this attempt's target and current network.
     * Give that listener time even while classic is offline, then retain a fresh inbound
     * window before one dial. An actual invite/inbound cancels the probe separately. */
    @Synchronized fun poll(connectedPeer: String?, now: Long, ctrlReady: Boolean): Decision {
        if (finished || attempted) return Decision.WAIT
        if (peer != connectedPeer) {
            if (connectedPeer != null) {
                if (lastConnectedPeer != null && lastConnectedPeer != connectedPeer) ctrlReadySince = null
                lastConnectedPeer = connectedPeer
            }
            peer = connectedPeer
            connectedSince = now
            ordinarySince = now
            ctrlReadyLast = false
        }
        if (!ctrlReady) ctrlReadySince = null
        else if (ctrlReadySince == null) ctrlReadySince = now
        if (connectedPeer == null) return Decision.WAIT
        val enteringCtrl = ctrlReady && !ctrlReadyLast
        if (!ctrlReady && ctrlReadyLast) ordinarySince = now
        ctrlReadyLast = ctrlReady
        val windowOnline = now - connectedSince
        val ctrlGraceExpired = ctrlReadySince?.let { now - it >= CTRL_GRACE_MS } == true
        if (windowOnline < inboundGraceMs ||
                (windowOnline < CTRL_GRACE_MS && !ctrlGraceExpired &&
                    (ctrlReady || now - ordinarySince < inboundGraceMs))) {
            return if (enteringCtrl) Decision.ENTER_CTRL_GRACE else Decision.WAIT
        }
        attempted = true
        return Decision.DIAL
    }

    @Synchronized fun recordSdp(present: Boolean): Boolean {
        if (!attempted || finished || advertised) return false
        advertised = present
        finished = !present
        return present
    }

    @Synchronized fun attach(close: () -> Unit): Boolean {
        if (!advertised || finished || closePending != null) return false
        closePending = close
        return true
    }

    @Synchronized fun promote(): Boolean {
        if (finished || closePending == null) return false
        closePending = null
        finished = true
        return true
    }

    @Synchronized fun cancel() {
        cancelled = true
        finished = true
        sdpDone.countDown()
        closePending?.invoke()
        closePending = null
    }
}

/** One outbound opportunity per explicit target generation in an ID6 connection attempt. */
internal class Id6CaffProbeRounds(private val attempt: Long) {
    private var generation: Long? = null
    private var probe: BmwCaffProbe? = null
    private var closed = false

    @Synchronized fun select(selectedGeneration: Long): BmwCaffProbe? {
        if (closed || generation?.let { selectedGeneration < it } == true) return null
        if (generation != selectedGeneration) {
            probe?.cancel()
            generation = selectedGeneration
            probe = BmwCaffProbe(attempt)
        }
        return probe
    }

    @Synchronized fun close(): Boolean {
        closed = true
        val current = probe ?: return false
        current.cancel()
        return current.attempted
    }
}
