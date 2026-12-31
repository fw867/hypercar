package io.github.hypercar.net

/** Atomic request ownership and association delivery, independent of mutable network capabilities. */
internal class WifiRequestAssociation<O : Any, N : Any>(private var attempt: Long = 0) {
    private var callback: O? = null
    private var unavailableSignal: java.util.concurrent.atomic.AtomicBoolean? = null
    private var association: N? = null
    private var finished = false
    private var delivery = 0L
    // Losing A or delivering B invalidates publication, but the process may
    // still be bound to A. Only a successor that can own A cancels its undo.
    private var provisionalRoute: BindTarget<N>? = null
    private val monitoredLosses = mutableMapOf<N, ArrayDeque<ObservedLoss>>()

    interface MonitorLoss {
        fun confirm()
        fun retain()
        fun isCurrent(): Boolean
    }

    private inner class ObservedLoss(val observedAttempt: Long, val observedDelivery: Long, val network: N) : MonitorLoss {
        private val observedOwner = callback
        override fun isCurrent() = synchronized(this@WifiRequestAssociation) {
            callback === observedOwner && attempt == observedAttempt && delivery == observedDelivery
        }

        override fun confirm() = synchronized(this@WifiRequestAssociation) {
            if (attempt == observedAttempt && delivery == observedDelivery && association == network)
                association = null
        }

        override fun retain() = synchronized(this@WifiRequestAssociation) {
            // A redelivery or adoption can precede the older specifier onLost. Keep its
            // marker in that case. An uninterrupted, verified delivery has no loss to consume.
            if (attempt == observedAttempt && delivery == observedDelivery && association == network) {
                val pending = monitoredLosses[network]
                pending?.remove(this)
                if (pending?.isEmpty() == true) monitoredLosses.remove(network)
            }
        }
    }

    @Synchronized fun register(owner: O): Boolean {
        if (finished || callback != null) return false
        provisionalRoute = null
        callback = owner
        return true
    }
    @Synchronized fun owner(): O? = callback
    @Synchronized fun current(owner: O, expectedAttempt: Long?): Boolean =
        callback === owner && (expectedAttempt == null || attempt == expectedAttempt)
    /** Register before requestNetwork. A later registration never resets this callback's signal. */
    @Synchronized fun watchUnavailable(): () -> Boolean {
        check(callback != null && unavailableSignal == null)
        val signal = java.util.concurrent.atomic.AtomicBoolean()
        unavailableSignal = signal
        return signal::get
    }
    @Synchronized fun network(): N? = association
    @Synchronized fun networkFor(owner: O, expectedAttempt: Long? = null): N? =
        association.takeIf { current(owner, expectedAttempt) }
    data class Delivery(val attempt: Long, val sequence: Long)
    class BindTarget<N : Any>(val network: N, val delivery: Delivery?, val sequence: Long)

    /** Freeze the delivery used for verification. A previously delivered handle
     * can be lost before binding, even if Android still lists its network.
     * Only an independently verified station may replace that lost delivery. */
    fun settleForBinding(expectedAttempt: Long, candidate: N?, verifiedStation: N?,
                         unregister: (O) -> Unit): BindTarget<N>? {
        val target: BindTarget<N>?
        val detached = synchronized(this) {
            if (finished || attempt != expectedAttempt) return null
            association?.let { network ->
                return BindTarget(network, Delivery(attempt, delivery), delivery).also { provisionalRoute = it }
            }
            val old = release()
            val system = if (old != null) verifiedStation else candidate
            target = system?.let { BindTarget(it, null, delivery) }
            provisionalRoute = target
            old
        }
        detached?.let(unregister)
        return target
    }

    @Synchronized fun ownsRoute(target: BindTarget<N>, expectedAttempt: Long): Boolean =
        !finished && attempt == expectedAttempt && provisionalRoute === target

    @Synchronized fun currentTarget(target: BindTarget<N>, expectedAttempt: Long): Boolean =
        ownsRoute(target, expectedAttempt) && target.sequence == delivery &&
            (if (target.delivery == null) callback == null else association == target.network && unchangedSince(target.delivery))

    @Synchronized fun commitTarget(target: BindTarget<N>, expectedAttempt: Long, publish: (N) -> Unit): Boolean {
        if (!currentTarget(target, expectedAttempt)) return false
        publish(target.network)
        provisionalRoute = null
        return true
    }

    @Synchronized fun deliveryOf(network: N): Delivery? = if (owns(network)) Delivery(attempt, delivery) else null
    // A monitor may be installed after specifier onLost, while the process
    // binding is still being verified. Pin that delivery even in this gap.
    @Synchronized fun monitorDelivery(): Delivery? = if (callback != null) Delivery(attempt, delivery) else null
    @Synchronized fun unchangedSince(token: Delivery): Boolean =
        !finished && attempt == token.attempt && delivery == token.sequence && callback != null
    @Synchronized fun ownsLoss(owner: O, loss: Delivery): Boolean =
        callback === owner && association == null && unchangedSince(loss)
    @Synchronized fun owns(network: N): Boolean = callback != null && association == network
    @Synchronized fun available(owner: O, network: N): Boolean {
        if (callback !== owner || unavailableSignal?.get() == true) return false
        if (provisionalRoute?.network == network) provisionalRoute = null
        delivery++
        association = network
        return true
    }
    @Synchronized fun unavailable(owner: O): Boolean {
        if (callback !== owner || association != null) return false
        return unavailableSignal?.compareAndSet(false, true) ?: true
    }
    @Synchronized fun adopt(network: N, nextAttempt: Long, claimLease: () -> Boolean): Boolean {
        if (!owns(network) || !claimLease()) return false
        provisionalRoute = null
        attempt = nextAttempt
        return true
    }

    @Synchronized fun monitorLost(monitorAttempt: Long, network: N, watched: Delivery? = null): MonitorLoss? {
        if (attempt != monitorAttempt || callback == null || watched != null && !unchangedSince(watched)) return null
        // The specifier may have cleared this delivery before the monitor saw
        // the same loss. Guard deferred cleanup, but do not queue a second
        // marker for a specifier callback that already arrived.
        if (association == null) return ObservedLoss(attempt, delivery, network)
        if (association != network) return null
        val pending = monitoredLosses.getOrPut(network) { ArrayDeque() }
        return pending.lastOrNull()?.takeIf { it.observedAttempt == attempt && it.observedDelivery == delivery }
            ?: ObservedLoss(attempt, delivery, network).also(pending::addLast)
    }

    fun lost(owner: O, network: N, boundFallback: Boolean = false): Long? =
        lostDelivery(owner, network, boundFallback)?.attempt

    // Capture the delivery before yielding to the asynchronous loss verifier.
    @Synchronized fun lostDelivery(owner: O, network: N, boundFallback: Boolean = false): Delivery? {
        if (callback !== owner) return null
        val monitored = monitoredLosses[network]?.let { pending ->
            val first = pending.removeFirst()
            if (pending.isEmpty()) monitoredLosses.remove(network)
            first
        }
        if (monitored != null && (monitored.observedAttempt != attempt || monitored.observedDelivery != delivery)) return null
        if (association != network && (association != null || (!boundFallback && monitored == null))) return null
        association = null
        return Delivery(attempt, delivery)
    }
    @Synchronized fun cancelPending(owner: O, expectedAttempt: Long? = null): O? {
        if (!current(owner, expectedAttempt) || association != null) return null
        return release()
    }

    /** Settle the original wait in one decision with onAvailable and lease adoption.
     * A delivered handle belongs to the Wi-Fi lifetime, even before DHCP completes. */
    fun settlePending(owner: O, expectedAttempt: Long, unregister: (O) -> Unit): N? {
        synchronized(this) {
            if (!current(owner, expectedAttempt)) return null
            association?.let { return it }
            release()
        }
        unregister(owner)
        return null
    }
    @Synchronized fun release(): O? {
        provisionalRoute = null
        val previous = callback
        // An old delivery must not match a newly registered callback during
        // the interval before that callback's first onAvailable.
        if (previous != null) delivery++
        callback = null
        unavailableSignal = null
        association = null
        monitoredLosses.clear()
        return previous
    }

    /** Decide under the same lock as onAvailable. Run Android cleanup after releasing the lock. */
    fun finish(keepConnected: Boolean, cleanup: (O?) -> Unit): N? =
        finish(keepConnected, null, cleanup)

    fun finish(keepConnected: Boolean, expectedAttempt: Long?, cleanup: (O?) -> Unit): N? {
        val detached = synchronized(this) {
            if (expectedAttempt != null && attempt != expectedAttempt) return null
            if (keepConnected) association?.let { return it }
            finished = true
            release()
        }
        cleanup(detached)
        return null
    }
}
