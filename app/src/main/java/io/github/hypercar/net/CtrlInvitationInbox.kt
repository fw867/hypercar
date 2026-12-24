package io.github.hypercar.net

internal class CtrlInvitation<N : Any>(
    val host: String,
    val receivedAtMillis: Long,
    private val epoch: CtrlInvitationInbox.Epoch<N>,
    val receiverId: String?,
    val verifiedReceiver: String? = null,
    internal val receiverTicket: Long? = null,
    private val proofIsCurrent: () -> Boolean = { true },
) {
    val network: N get() = epoch.network
    fun isOn(network: N?): Boolean = epoch.isCurrent && epoch.network == network && proofIsCurrent()
}

/** The advertiser serializes network changes and publication on the same monitor. */
internal class CtrlInvitationInbox<N : Any, A : Any, V : Any>(
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    private val valueIsCurrent: (V) -> Boolean = { true },
    private val publishWhileCurrent: (V, () -> Unit) -> Unit = { _, commit -> commit() },
    private val expireUnconfirmed: Boolean = false,
    private val publish: (Epoch<N>, V) -> Unit,
) {
    companion object { const val CONFIRMATION_WAIT_MILLIS = 2_000L }
    class Epoch<N>(val network: N) {
        @Volatile var isCurrent = true
            internal set
        @Volatile internal var acknowledgingCount = 0
        @Volatile internal var proofDeadline = Long.MIN_VALUE
    }
    class Receipt<N, V : Any>(val epoch: Epoch<N>, val sequence: Long) {
        private var writeFinished = false
        @Volatile var flushed: V? = null
            private set

        // The timeout and successful flush compete here, before the writer
        // can re-enter the advertiser monitor. No socket I/O under this lock.
        @Synchronized fun finishWrite(value: V?): Boolean {
            if (writeFinished) return false
            flushed = value
            writeFinished = true
            return true
        }
    }
    private class Candidate<V>(val sequence: Long, val value: V, val expiresAt: Long)

    val latest = PendingInvitation<V>()
    @Volatile var current: Epoch<N>? = null
        private set
    private var advertised = false
    private var localAddresses = emptySet<A>()
    private var sequence = 0L
    private var published = 0L
    class RedialBoundary<N, V : Any>(val epoch: Epoch<N>, val through: Long, val matches: (V) -> Boolean)
    private var retiredBatch: RedialBoundary<N, V>? = null

    // Capture at dial admission, including accepted requests still parsing or writing their ACK.
    fun redialBoundary(network: N, matches: (V) -> Boolean): RedialBoundary<N, V>? =
        current?.takeIf { it.network == network }?.let { RedialBoundary(it, sequence, matches) }

    fun retireBatch(batch: RedialBoundary<N, V>) {
        if (current !== batch.epoch || (retiredBatch?.through ?: -1L) > batch.through) return
        retiredBatch = batch
        if (published <= batch.through) latest.get()?.takeIf(batch.matches)?.let(latest::discard)
        waiting.entries.removeAll { it.value.sequence <= batch.through && batch.matches(it.value.value) }
        awaitingConfirmation = waiting.isNotEmpty()
    }

    private val waiting = mutableMapOf<A, Candidate<V>>()
    private val acknowledging = mutableSetOf<Receipt<N, V>>()
    private var connectRequestsRetired = false
    private var retryConfirmationDeadline = Long.MAX_VALUE
    @Volatile var awaitingConfirmation: Boolean = false
        private set
    @Volatile var awaitingAcknowledgement: Boolean = false
        private set

    fun select(network: N?, replace: Boolean = false, receiverChanged: Boolean = false): Epoch<N>? {
        if (!replace && !receiverChanged && current?.network == network) return current
        retiredBatch = null
        current?.isCurrent = false
        current = network?.let { Epoch(it) }
        advertised = false
        localAddresses = emptySet()
        waiting.clear()
        if (replace || receiverChanged) {
            acknowledging.clear()
            awaitingAcknowledgement = false
        }
        if (receiverChanged) {
            connectRequestsRetired = false
            retryConfirmationDeadline = Long.MAX_VALUE
        }
        awaitingConfirmation = false
        latest.set(null)
        return current
    }

    fun accept(listener: Epoch<N>): Receipt<N, V>? =
        if (current === listener) Receipt(listener, ++sequence) else null

    fun beginAcknowledgement(receipt: Receipt<N, V>): Boolean =
        !connectRequestsRetired && clockMillis() < retryConfirmationDeadline &&
            current === receipt.epoch && acknowledging.add(receipt).also {
                if (it) {
                    receipt.epoch.acknowledgingCount++
                    awaitingAcknowledgement = true
                }
            }

    fun finishAcknowledgement(receipt: Receipt<N, V>) {
        if (acknowledging.remove(receipt)) receipt.epoch.acknowledgingCount--
        awaitingAcknowledgement = acknowledging.isNotEmpty()
    }

    fun acknowledge(receipt: Receipt<N, V>, local: A, value: V) {
        if (!acknowledging.remove(receipt)) return
        // Lock-free readers must always see the ACK, the pending proof, or the published invite.
        try {
            offer(receipt, local, value)
        } finally {
            receipt.epoch.acknowledgingCount--
            awaitingAcknowledgement = acknowledging.isNotEmpty()
        }
    }

    /** Called from the RFCOMM writer without acquiring the advertiser monitor.
     * A pending ACK can defer a probe, but cannot supply an AirPlay endpoint. */
    fun blocksAvailabilityOn(network: N): Boolean {
        val epoch = current?.takeIf { it.network == network } ?: return false
        val blocked = epoch.acknowledgingCount > 0 ||
            (awaitingConfirmation && clockMillis() < epoch.proofDeadline) ||
            latest.get()?.let(valueIsCurrent) == true
        return blocked && epoch.isCurrent
    }

    fun canAcknowledge(receipt: Receipt<N, V>): Boolean =
        !connectRequestsRetired && current === receipt.epoch && receipt in acknowledging

    /** Called under the advertiser monitor, even when no more address callbacks arrive. */
    fun awaitingPublication(network: N): Boolean {
        val epoch = current?.takeIf { it.network == network } ?: return false
        if (expireUnconfirmed && awaitingConfirmation) expireConfirmation()
        return awaitingConfirmation || acknowledging.any { it.epoch === epoch && it.sequence > published }
    }

    /** Only a completed ACK with an address proved for this epoch can influence socket reuse. */
    fun pendingRoute(): V? {
        val now = clockMillis()
        return localAddresses.asSequence().mapNotNull(waiting::get)
            .filter { it.sequence > published && now < minOf(it.expiresAt, retryConfirmationDeadline) && valueIsCurrent(it.value) }
            .maxByOrNull { it.sequence }?.value
    }

    /** For retiring an attempted cache redial only. An ACK awaiting local address
     * proof cannot supply a dial target or override a connected socket. */
    fun acknowledgedForCleanup(network: N, matches: (V) -> Boolean): List<V> {
        val epoch = current?.takeIf { it.network == network } ?: return emptyList()
        return buildList {
            latest.get()?.let { add(it) }
            waiting.values.forEach { add(it.value) }
            acknowledging.forEach { if (it.epoch === epoch) it.flushed?.let { value -> add(value) } }
        }.filter { valueIsCurrent(it) && matches(it) }
    }

    /** An ACK may have moved from the writer to pending proof or publication
     * while the socket was connecting. Remove only the captured object. */
    fun discardUsedRoute(expected: V) {
        latest.discard(expected)
        acknowledging.firstOrNull { it.flushed === expected }?.let(::finishAcknowledgement)
        waiting.entries.removeAll { it.value.value === expected }
        awaitingConfirmation = waiting.isNotEmpty()
    }

    fun retireConnectRequests(confirmationDeadline: Long = Long.MAX_VALUE): Boolean {
        retryConfirmationDeadline = minOf(retryConfirmationDeadline, confirmationDeadline)
        if (acknowledging.isNotEmpty()) return false
        expireConfirmation()
        if (awaitingConfirmation) return false
        connectRequestsRetired = true
        return true
    }

    fun keepConnectRequests() {
        if (retryConfirmationDeadline != Long.MAX_VALUE) expireConfirmation()
        retryConfirmationDeadline = Long.MAX_VALUE
    }

    fun offer(receipt: Receipt<N, V>, local: A, value: V) {
        if (connectRequestsRetired || current !== receipt.epoch || receipt.sequence <= published || !valueIsCurrent(value)) return
        val retired = retiredBatch
        if (retired != null && receipt.sequence <= retired.through && retired.matches(value)) return
        val previous = waiting[local]
        if (previous != null && previous.sequence >= receipt.sequence) return
        val deadline = clockMillis() + CONFIRMATION_WAIT_MILLIS
        receipt.epoch.proofDeadline = deadline
        awaitingConfirmation = true
        waiting[local] = Candidate(receipt.sequence, value, deadline)
        flush(receipt.epoch)
    }

    fun advertise(epoch: Epoch<N>) {
        if (current !== epoch) return
        advertised = true
        flush(epoch)
    }

    fun addresses(epoch: Epoch<N>, addresses: Set<A>) {
        if (current !== epoch) return
        localAddresses = addresses
        flush(epoch)
    }

    private fun flush(epoch: Epoch<N>) {
        if (expireUnconfirmed || retryConfirmationDeadline != Long.MAX_VALUE) expireConfirmation()
        else waiting.entries.removeAll { !valueIsCurrent(it.value.value) }
        awaitingConfirmation = waiting.isNotEmpty()
        if (!advertised) return
        val next = localAddresses.mapNotNull(waiting::get).maxByOrNull { it.sequence } ?: return
        publishWhileCurrent(next.value) {
            if (!valueIsCurrent(next.value)) return@publishWhileCurrent
            published = next.sequence
            waiting.entries.removeAll { it.value.sequence <= published }
            latest.set(next.value)
            awaitingConfirmation = waiting.isNotEmpty()
            publish(epoch, next.value)
        }
        waiting.entries.removeAll { !valueIsCurrent(it.value.value) }
        awaitingConfirmation = waiting.isNotEmpty()
    }

    private fun expireConfirmation() {
        val now = clockMillis()
        waiting.entries.removeAll { now >= minOf(it.value.expiresAt, retryConfirmationDeadline) || !valueIsCurrent(it.value.value) }
        awaitingConfirmation = waiting.isNotEmpty()
    }
}
