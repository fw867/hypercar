package io.github.hypercar.iap2

import io.github.hypercar.navigation.HudSourceWrites
import io.github.hypercar.net.PhoneIdentitySnapshot
import java.io.Closeable
import java.io.IOException
import java.io.InterruptedIOException
import java.io.OutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** One lifetime from pending dial or admission through the last channel callback. */
internal class RfcommTransport<S : Closeable>(
    val socket: S,
    private val onSocketClosed: (RfcommTransport<S>) -> Unit = {},
) : Closeable {
    companion object {
        private const val HUD_FIRST_BYTE_TIMEOUT_MILLIS = 1_000L
        private const val RETRY_READ_GRACE_MILLIS = 20L
        private val hudWriteWatchdog = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "iap2-rfcomm-hud-watchdog").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
        private val registrations = AtomicLong()
        val lastRegistration: Long get() = registrations.get()
    }

    internal val registration = registrations.incrementAndGet()
    // The reader may start before its channel is published. Fence the socket
    // itself, including a read that has not acquired the link engine lock yet.
    @Volatile var readerIngressOrder = 0L
        private set
    @Volatile var trackIngressBoundary = 0L
        private set
    fun noteRead(count: Int) { readerIngressOrder += count }
    fun markTrackBoundary() { trackIngressBoundary = readerIngressOrder }

    @Volatile private var admittedAttempt = 0L
    @Volatile var trackObserver: ((String) -> Iap2TrackKeys?)? = null
    fun trackKeys(peer: String?, attempt: Long): Iap2TrackKeys? {
        val owner = admittedAttempt.takeIf { it != 0L } ?: standbyDiscoveryAttempt.get()
        if (attempt <= 0L || attempt != owner || peer.isNullOrBlank()) return null
        val observer = trackObserver ?: return null
        val source = endpointSource
        return observer(peer)?.takeIf {
            trackObserver === observer && source.isCurrent && endpointSource === source && io.get().end == null
        }
    }
    internal fun confirmsId9U12(peer: String?, attempt: Long): Boolean {
        val source = endpointSource
        val owner = admittedAttempt.takeIf { it != 0L } ?: standbyDiscoveryAttempt.get()
        return attempt > 0 && attempt == owner && source.confirmsId9U12(peer) &&
            endpointSource === source && io.get().end == null
    }
    internal var discoveryAttempt = 0L
    internal var allowStandbyDiscovery = false
    private val standbyDiscoveryAttempt = java.util.concurrent.atomic.AtomicLong()
    // Optional ownership check for queued endpoints, including DETECT successors.
    @Volatile private var endpointOwner: (() -> Boolean)? = null
    fun bindEndpointOwner(current: () -> Boolean) { endpointOwner = current }
    // DETECT restarts authentication on the same socket, not the AirPlay re-pair budget.
    private val pairingRecovery = AtomicBoolean()
    fun endpointGeneration() = Iap2EndpointGeneration(registration, pairingRecovery = pairingRecovery,
        publisher = { !endpointPublicationRevoked },
        current = { !localStopRequested && firstPairTargetIsCurrent && endpointOwner?.invoke() != false },
        firstPairCurrent = { firstPairTargetIsCurrent })
    // ctrl may arrive before any endpoint is published. Snapshot the same
    // logical link as the control reader, even across DETECT on this socket.
    @Volatile var endpointSource = endpointGeneration()
        private set
    fun restartEndpointSource() {
        endpointSource.retire()
        endpointSource = endpointGeneration()
    }
    @Volatile private var firstPairTarget: (() -> Boolean)? = null
    fun bindFirstPairTarget(isCurrent: () -> Boolean) { firstPairTarget = isCurrent }
    val firstPairPending: Boolean get() = firstPairTarget != null
    val firstPairTargetIsCurrent: Boolean get() = firstPairTarget?.invoke() != false
    fun completeFirstPair(): Boolean {
        val target = firstPairTarget ?: return false
        if (!target() || localStopRequested || endedByIo) return false
        firstPairTarget = null
        return true
    }
    fun requireFirstPairTarget() {
        if (!firstPairTargetIsCurrent) throw InterruptedIOException("RFCOMM 目标已切换")
    }
    @Volatile private var endpointPublicationRevoked = false
    fun revokeEndpointPublication() { endpointPublicationRevoked = true }
    @Volatile var socketClosed = false
        private set

    private enum class End { STOPPING, LOCAL, IO }
    private enum class GuardedAdmission { ADMITTED, READ_PENDING, REVOKED }
    private data class IoState(
        val end: End? = null, val writeCommitted: Boolean = false, val readPending: Boolean = false,
        val failure: String? = null,
    )
    private val io = AtomicReference(IoState())

    // A paired receiver can complete the handshake before it wakes the app.
    // Keep only the four session milestones, scoped to this exact socket.
    private class StandbySteps(
        val arrival: RfcommStamp, val peer: String, val current: () -> Boolean,
        val record: (RfcommStamp, BluetoothStep) -> Unit,
    ) {
        private val pending = linkedSetOf<BluetoothStep>()
        private var claimed = false
        private var owner: RfcommStamp? = null

        @Synchronized fun observe(step: BluetoothStep) {
            if (!current()) return
            val stamp = owner
            if (stamp != null) record(stamp, step) else if (!claimed) pending.add(step)
        }

        @Synchronized fun claim(stamp: RfcommStamp, target: String?, adopted: () -> Unit) {
            if (claimed || stamp.attempt == 0L) return
            claimed = true
            if (current() && arrival.isForCarSelection(stamp.carSelection) &&
                io.github.hypercar.bluetooth.CarTargetPolicy.acceptsIncoming(target, peer)) {
                owner = stamp
                adopted()
                // The journal timestamps these at adoption, not at the original wire time.
                if (pending.isNotEmpty()) record(stamp, BluetoothStep.STANDBY_REPLAY)
                pending.forEach { record(stamp, it) }
            }
            pending.clear()
        }
    }

    @Volatile private var standbySteps: StandbySteps? = null

    fun prepareStandbySteps(arrival: RfcommStamp, peer: String, current: () -> Boolean,
                            record: (RfcommStamp, BluetoothStep) -> Unit) {
        if (arrival.attempt == 0L) {
            standbySteps = StandbySteps(arrival, peer, { current() && io.get().end == null }, record)
        }
    }

    fun claimStandbySteps(stamp: RfcommStamp, target: String?) {
        standbySteps?.claim(stamp, target) { standbyDiscoveryAttempt.compareAndSet(0L, stamp.attempt) }
    }

    fun sessionSteps(
        origin: RfcommStamp?,
        admitted: RfcommStamp,
        current: () -> Boolean,
        record: (RfcommStamp, BluetoothStep) -> Unit,
    ): (BluetoothStep) -> Unit {
        // Standby can wake a new attempt. A socket already attributed to a
        // previous attempt must never borrow the admission's new attempt ID.
        if (admitted.attempt == 0L) {
            val standby = standbySteps ?: return {}
            return standby::observe
        }
        if (origin != null && origin.attempt != 0L && origin.attempt != admitted.attempt) return {}
        admittedAttempt = admitted.attempt
        // The transport can still be the registered owner while close() is pending.
        return { step -> if (current() && io.get().end == null) record(admitted, step) }
    }

    private val closingSocket = AtomicBoolean()
    private val afterClose = AtomicReference<(() -> Unit)?>(null)
    @Volatile private var submittedSynchronization = 0L
    private var completedSynchronization = 0L
    val isCancelled: Boolean get() = io.get().end == End.LOCAL
    val endedByIo: Boolean get() = io.get().end == End.IO
    val ioFailure: String? get() = io.get().failure
    val localStopRequested: Boolean get() = when (io.get().end) {
        End.STOPPING, End.LOCAL -> true
        else -> false
    }
    @Volatile var channel: Closeable? = null
    private class MfiFailure(val bytes: ByteArray, val belongsToLink: () -> Boolean) {
        val result = CompletableFuture<Boolean>()
        var submitted = false // accessed only by the channel pacer
    }
    private val pendingMfiFailure = AtomicReference<MfiFailure?>()
    private var deferredRetryDeadline: Long? = null
    private var retryReadGraceUntil = 0L

    fun setSocketReadPending(pending: Boolean) {
        io.updateAndGet { it.copy(readPending = pending) }
    }

    /** Called by the pacer under the channel lock. Every overdue timer yields at most once. */
    fun deferRetryForPendingRead(deadline: Long?, nowMillis: Long): Boolean {
        if (deadline == null || deadline > nowMillis || !io.get().readPending) {
            deferredRetryDeadline = null
            return false
        }
        if (deferredRetryDeadline != deadline) {
            deferredRetryDeadline = deadline
            retryReadGraceUntil = nowMillis + RETRY_READ_GRACE_MILLIS
        }
        return nowMillis < retryReadGraceUntil
    }

    /** Capture at ingress. Resolve under the writer lock once any concurrent write has returned. */
    fun synchronizationAtRead(): Long = submittedSynchronization

    fun confirmedSynchronizationAtRead(ticket: Long): Long =
        if (ticket == completedSynchronization) ticket else 0L

    fun noteLocalStop() {
        if (markLocalStop()) endIo()
    }

    fun markLocalStop(): Boolean = io.updateAndGet { state ->
        if (state.end == null) state.copy(end = End.STOPPING) else state
    }.writeCommitted

    /** Serialize bookkeeping, with lock-free cancellation checked at admission. */
    @Synchronized fun <T> commitMfi(action: () -> T): T {
        if (localStopRequested || Thread.currentThread().isInterrupted) throw InterruptedIOException("MFi 已取消")
        return action()
    }

    /** Hold the stop guard for admission only. The drain may block or fail synchronously. */
    fun sendMfiControl(engine: Iap2LinkEngine, bytes: ByteArray, nowMillis: Long, awaitAck: Boolean,
                       result: Boolean, drain: () -> IOException?): Boolean {
        val accepted = try {
            // A queued AA05 may still be waiting for a transmit window. Capture its
            // logical link so a delayed write cannot authorize a DETECT successor.
            val attempt = discoveryAttempt
            val source = endpointSource
            commitMfi {
                engine.sendMfiControl(bytes, nowMillis, awaitAck, result,
                    when {
                        !result -> null
                        attempt > 0 -> ({ source.markDiscoverySuccessWritten(attempt) })
                        allowStandbyDiscovery -> ({ source.markStandbySuccessWritten(standbyDiscoveryAttempt) })
                        else -> null
                    })
            }
        } catch (cancelled: InterruptedIOException) {
            if (result) engine.mfiLog?.invoke("MFi RFCOMM cancelled id=0xaa05 before_enqueue")
            throw cancelled
        }
        drain()?.let { throw it }
        return accepted
    }

    /** The caller waits without taking the channel lock, even if a previous socket write is blocked. */
    fun sendMfiFailure(bytes: ByteArray, timeoutMillis: Long, belongsToLink: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        if (io.get().end != null || !belongsToLink()) return false
        val request = MfiFailure(bytes, belongsToLink)
        if (!pendingMfiFailure.compareAndSet(null, request)) return false
        try {
            return request.result.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
        } catch (_: TimeoutException) {
            if (request.result.complete(false) && belongsToLink()) endIo()
            return request.result.getNow(false)
        } catch (interrupted: InterruptedException) {
            request.result.complete(false)
            Thread.currentThread().interrupt()
            throw InterruptedIOException("MFi 失败通知已取消").apply { initCause(interrupted) }
        } finally {
            pendingMfiFailure.compareAndSet(request, null)
        }
    }

    /** Called under the channel lock before draining the engine's output. */
    fun queuePendingMfiFailure(engine: Iap2LinkEngine, nowMillis: Long, canSend: Boolean) {
        val request = pendingMfiFailure.get() ?: return
        if (request.result.isDone || request.submitted) return
        if (!canSend || io.get().end != null || !request.belongsToLink()) {
            request.result.complete(false)
            return
        }
        request.submitted = true
        if (!engine.sendMfiFailure(request.bytes, nowMillis) { request.result.complete(true) }) {
            request.result.complete(false)
        }
    }

    fun discardPendingMfiFailure() {
        pendingMfiFailure.get()?.result?.complete(false)
    }

    /** One writer under the channel lock. A stop may close the socket while write is blocked. */
    fun writeOutputFrom(engine: Iap2LinkEngine, silentDetectAllowed: (() -> Boolean)? = null,
                        stream: () -> OutputStream): Int =
        writeOutput(engine, silentDetectAllowed, prepare = { stream()::write })

    fun writeOutput(engine: Iap2LinkEngine, write: (ByteArray) -> Unit): Int =
        writeOutput(engine, prepare = { write })

    private fun writeOutput(engine: Iap2LinkEngine, silentDetectAllowed: (() -> Boolean)? = null,
                            prepare: () -> (ByteArray) -> Unit): Int {
        val containsMfi = engine.outputContainsMfi
        val frames = engine.pendingMfiResults()
        val synchronization = engine.pendingSynchronizationWrite()
        val writes = engine.takeSocketWrites()
        val bootstrapFrames = engine.takeBootstrapOutput()
        val guardedStart = writes.singleOrNull { it.hudFirst || it.rfcommControlFirst }
        val bytes = engine.takeOutput()
        if (bytes.isEmpty()) return 0
        requireFirstPairTarget()
        if (silentDetectAllowed != null && bytes.contentEquals(Iap2LinkEngine.MARKER)) {
            // Preparing the stream can race with the reader or a control invitation.
            if (!silentDetectAllowed() || io.get().let { it.end != null || it.readPending }) return 0
            val write = prepare()
            if (admitGuardedWrite() != GuardedAdmission.ADMITTED) return 0
            try {
                requireFirstPairTarget()
                if (!silentDetectAllowed() || io.get().let { it.end != null || it.readPending }) return 0
                write(bytes)
                return bytes.size
            } finally {
                finishWrite()
            }
        }
        val write = try {
            prepare()
        } catch (error: IOException) {
            engine.reportBootstrapWrite(bootstrapFrames, "write_failed")
            throw error
        }
        val prefixSize = guardedStart?.offset ?: bytes.size
        if (prefixSize != 0) {
            val prefix = if (prefixSize == bytes.size) bytes else bytes.copyOfRange(0, prefixSize)
            val writePrefix: () -> Unit = {
                if (synchronization != 0L) submittedSynchronization = synchronization
                write(prefix)
                if (synchronization != 0L) completedSynchronization = synchronization
            }
            // The bootstrap CSMs are ordinary control packets, all in the unguarded prefix.
            try {
                if (containsMfi) writeMfi(writePrefix) else writeInterruptibly(writePrefix)
            } catch (error: IOException) {
                val status = if (localStopRequested || Thread.currentThread().isInterrupted) "cancelled" else "write_failed"
                frames.forEach { engine.mfiLog?.invoke("MFi RFCOMM $status ${it.label}") }
                engine.reportBootstrapWrite(bootstrapFrames, status)
                throw error
            }
            if (containsMfi) {
                frames.forEach {
                    it.onWritten?.invoke()
                    engine.mfiLog?.invoke("MFi RFCOMM written ${it.label}")
                }
            }
            val writtenAt = System.nanoTime() / 1_000_000
            writes.filter { it.offset < prefixSize }.forEach { engine.socketWriteFinished(it.ticket, writtenAt) }
            engine.reportBootstrapWrite(bootstrapFrames, "written")
        }
        if (guardedStart?.rfcommControlFirst == true) {
            val packet = bytes.copyOfRange(prefixSize, bytes.size)
            val admission = if (engine.canStartRfcommGuardedWrite(guardedStart.ticket))
                admitGuardedWrite() else GuardedAdmission.REVOKED
            if (admission != GuardedAdmission.ADMITTED) {
                engine.socketWriteFinished(guardedStart.ticket, null, sourceRevoked = admission != GuardedAdmission.READ_PENDING)
                return prefixSize
            }
            try {
                if (io.get().end != null) throw InterruptedIOException("RFCOMM 已结束")
                requireFirstPairTarget()
                write(packet)
                engine.socketWriteFinished(guardedStart.ticket, System.nanoTime() / 1_000_000)
            } finally {
                finishWrite()
            }
        } else if (guardedStart != null) {
            var admission = GuardedAdmission.REVOKED
            val stamp = HudSourceWrites.acquireIfCurrent {
                if (!engine.canStartRfcommGuardedWrite(guardedStart.ticket)) return@acquireIfCurrent false
                admission = admitGuardedWrite()
                admission == GuardedAdmission.ADMITTED
            }
            if (stamp == 0L) {
                engine.socketWriteFinished(guardedStart.ticket, null, sourceRevoked = admission != GuardedAdmission.READ_PENDING)
                return prefixSize
            }
            try {
                try {
                    // The first byte orders source publication against submission. Release
                    // that lock before writing the rest of the frame to the blocking stream.
                    writeFirstHudByte {
                        requireFirstPairTarget()
                        write(byteArrayOf(bytes[prefixSize]))
                    }
                } finally {
                    HudSourceWrites.release(stamp)
                }
                if (localStopRequested) throw InterruptedIOException("RFCOMM HUD 已取消")
                write(bytes.copyOfRange(prefixSize + 1, bytes.size))
                engine.socketWriteFinished(guardedStart.ticket, System.nanoTime() / 1_000_000)
            } finally {
                finishWrite()
            }
        }
        return bytes.size
    }

    private fun admitGuardedWrite(): GuardedAdmission {
        if (io.get().end != null || Thread.currentThread().isInterrupted) return GuardedAdmission.REVOKED
        // The reader has bytes but is waiting for the channel lock held by this writer.
        if (commitWrite(yieldToReader = true)) return GuardedAdmission.ADMITTED
        val state = io.get()
        return if (state.end == null && state.readPending) GuardedAdmission.READ_PENDING else GuardedAdmission.REVOKED
    }

    private fun writeFirstHudByte(write: () -> Unit) {
        val pending = AtomicBoolean(true)
        val timeout = hudWriteWatchdog.schedule({
            // BluetoothSocket.close() aborts the blocked write from outside the channel lock.
            if (pending.compareAndSet(true, false)) endIo()
        }, HUD_FIRST_BYTE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        try {
            val writeError = try {
                write()
                null
            } catch (error: IOException) {
                error
            }
            if (!pending.compareAndSet(true, false)) {
                throw IOException("RFCOMM HUD first-byte write timed out", writeError)
            }
            writeError?.let { throw it }
        } finally {
            pending.set(false)
            timeout.cancel(false)
        }
    }

    fun writeMfi(write: () -> Unit) = writeInterruptibly(write)

    private fun writeInterruptibly(write: () -> Unit) {
        if (!commitWrite()) throw InterruptedIOException("RFCOMM 已结束")
        try {
            if (io.get().end != null) throw InterruptedIOException("RFCOMM 已结束")
            requireFirstPairTarget()
            write()
        } finally {
            finishWrite()
        }
    }

    // This CAS orders submission against cancellation without holding a lock during socket I/O.
    private fun commitWrite(yieldToReader: Boolean = false): Boolean {
        while (!Thread.currentThread().isInterrupted) {
            val state = io.get()
            if (state.end != null || state.writeCommitted || (yieldToReader && state.readPending) ||
                !firstPairTargetIsCurrent) return false
            if (io.compareAndSet(state, state.copy(writeCommitted = true))) return true
        }
        return false
    }

    private fun finishWrite() { io.updateAndGet { it.copy(writeCommitted = false) } }

    fun endIo() = finishIo(null)

    // Publish the first failure together with End.IO. Socket.close() may still
    // be blocked when the handshake worker reaches its deadline.
    fun finishIo(error: Throwable?) {
        io.updateAndGet { state ->
            when (state.end) {
                null -> state.copy(end = End.IO, failure = error?.message)
                End.STOPPING -> state.copy(end = End.LOCAL)
                else -> state
            }
        }
        discardPendingMfiFailure()
        if (socketClosed || !closingSocket.compareAndSet(false, true)) return
        try {
            if (!socketClosed && runCatching { socket.close() }.isSuccess) {
                socketClosed = true
                onSocketClosed(this)
            }
        } finally {
            closingSocket.set(false)
            notifyClosed()
        }
    }

    /** The worker may finish while a different thread is still closing its socket. */
    fun finishWhenSocketClosed(action: () -> Unit) {
        afterClose.set(action)
        notifyClosed()
    }

    private fun notifyClosed() {
        if (socketClosed) afterClose.getAndSet(null)?.invoke()
    }

    fun readFailed(error: Throwable, finishChannel: (Throwable) -> Unit) {
        finishIo(error) // The writer may hold the channel lock until this socket is closed.
        finishChannel(error)
    }

    override fun close() {
        cancelSocket()
        closeChannel()
    }

    fun cancelSocket() {
        noteLocalStop()
        endIo()
    }

    fun finish() {
        endIo()
        closeChannel()
    }

    private fun closeChannel() {
        channel?.let {
            runCatching { it.close() }
            channel = null
        }
    }
}

internal class RfcommClose(
    private val mark: () -> Unit,
    val exactRegistration: Long? = null,
    private val markOnly: () -> Unit = mark,
    val close: () -> Unit,
) {
    val registrationCutoff = if (exactRegistration == null) RfcommTransport.lastRegistration else 0L
    fun noteLocalStop() = mark()
    fun markBeforeDeferredClose() = markOnly()
}

/** Admission publishes these under the Bluetooth monitor. Workers only clear their own references. */
internal class RfcommConnections<S : Closeable> {
    val session = AtomicReference<RfcommTransport<S>?>()
    val current = AtomicReference<RfcommTransport<S>?>()
    val pending = AtomicReference<RfcommTransport<S>?>()
    private val awaitingHandshake = mutableSetOf<RfcommTransport<S>>()
    private data class ReportedIdentity<S : Closeable>(val owner: RfcommTransport<S>, val receiver: String?,
        val hasEndpoint: () -> Boolean, var handedOff: Boolean = false)
    private var reportedIdentity: ReportedIdentity<S>? = null
    private var identityRevision = 0L

    /** A hardware lookup can cross teardown. Publish only the result for the owner's current round. */
    fun phoneIdentityFor(owner: RfcommTransport<S>, receiver: String?, hasEndpoint: () -> Boolean,
                         resolve: () -> PhoneIdentitySnapshot.Identity): PhoneIdentitySnapshot.Identity {
        fun checkOwner() {
            if (session.get() !== owner || owner.localStopRequested || owner.endedByIo)
                throw InterruptedIOException("RFCOMM identity owner retired")
        }
        while (true) {
            val revision = synchronized(this) { checkOwner(); identityRevision }
            val identity = try { resolve() } catch (e: CancellationException) {
                if (synchronized(this) { revision == identityRevision }) throw e
                continue
            }
            synchronized(this) {
                checkOwner()
                if (identityRevision == revision) {
                    reportedIdentity = ReportedIdentity(owner, receiver, hasEndpoint)
                    return identity
                }
            }
        }
    }

    @Synchronized fun invalidatePhoneIdentity(retired: RfcommClose?, snapshot: PhoneIdentitySnapshot,
                                              keepListening: Boolean = true) {
        identityRevision++
        val pin = reportedIdentity
        val owner = pin?.owner
        val live = owner != null && session.get() === owner && !owner.endedByIo
        // An EOF can leave an accepted endpoint in the handoff inbox for exactly one successor attempt.
        val eligible = owner != null && !owner.localStopRequested &&
            (live || !pin.handedOff && pin.hasEndpoint()) && (retired == null ||
            owner.registration > retired.registrationCutoff && owner.registration != retired.exactRegistration)
        if (keepListening && pin != null && eligible) {
            snapshot.invalidateForRfcomm(pin.receiver)
            pin.handedOff = true
            if (!live) reportedIdentity = null
        } else {
            reportedIdentity = null
            snapshot.invalidate()
        }
    }

    @Synchronized fun register(socket: S): RfcommTransport<S> =
        RfcommTransport(socket, ::removePendingHandshake).also { awaitingHandshake.add(it) }

    @Synchronized private fun removePendingHandshake(owner: RfcommTransport<S>) {
        awaitingHandshake.remove(owner)
    }

    @Synchronized fun admit(owner: RfcommTransport<S>) {
        reportedIdentity = null
        session.set(owner)
        current.set(owner)
        pending.compareAndSet(owner, null)
        awaitingHandshake.remove(owner)
    }

    /** Ordered with retirement and restricted to the socket that supplied the active AirPlay route. */
    @Synchronized fun completeFirstPair(registration: Long): Boolean =
        session.get()?.takeIf { it.registration == registration }?.completeFirstPair() == true

    /** Revoke the old producer and release admission before its blocking socket close. */
    @Synchronized fun retireSupersededFirstPair(): RfcommTransport<S>? {
        val owner = session.get()?.takeUnless { it.firstPairTargetIsCurrent } ?: return null
        owner.revokeEndpointPublication()
        owner.markLocalStop()
        forget(owner)
        return owner
    }

    @Synchronized fun captureClose(includeWaiting: Boolean = true,
                                  afterClose: (List<RfcommTransport<S>>) -> Unit = {}): RfcommClose {
        return snapshot(owners(includeWaiting), null, afterClose)
    }

    @Synchronized fun captureWifiClose(registration: Long): RfcommClose =
        snapshot(owners(includeWaiting = false).filter { it.registration == registration }, registration) {}

    private fun owners(includeWaiting: Boolean): List<RfcommTransport<S>> {
        val published = listOfNotNull(session.get(), pending.get(), current.get())
        return (if (includeWaiting) published + awaitingHandshake else published).distinct()
    }

    private fun snapshot(owners: List<RfcommTransport<S>>, exactRegistration: Long?,
                         afterClose: (List<RfcommTransport<S>>) -> Unit): RfcommClose =
        RfcommClose({ owners.filter { it.markLocalStop() }.forEach { it.endIo() } }, exactRegistration,
            markOnly = { owners.forEach { it.markLocalStop() } }) {
            for (owner in owners) {
                owner.close()
                forget(owner)
            }
            afterClose(owners)
        }

    fun forget(owner: RfcommTransport<S>) {
        session.compareAndSet(owner, null)
        pending.compareAndSet(owner, null)
        current.compareAndSet(owner, null)
    }
}
