package io.github.hypercar.spike

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import io.github.hypercar.session.AsyncLogcat as Log
import io.github.hypercar.core.RustCoreBridge
import java.io.DataInputStream
import java.io.EOFException
import java.io.FileDescriptor
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal enum class CallAudioOfferEnd {
    WITHDRAWN, IDENTITY_UNCONFIRMED, RETRY_MONO, MONO_SPENT, OTHER;

    companion object {
        fun fromStatus(status: String?): CallAudioOfferEnd {
            val endpoint = status?.substringAfter(" endpoint=", "") ?: return OTHER
            return when {
                endpoint == ShellCallAudio.OPEN_IDENTITY_UNCONFIRMED -> IDENTITY_UNCONFIRMED
                endpoint == ShellCallAudio.SAMSUNG_ROUTE_LOST_BEFORE_READY ||
                    endpoint == ShellCallAudio.SAMSUNG_START_BUDGET ||
                    endpoint == ShellCallAudio.SAMSUNG_FALLBACK_TIMEOUT -> RETRY_MONO
                endpoint.startsWith("samsung_mono_retry_") -> MONO_SPENT
                endpoint == ShellCallAudio.CONTROLLER_REVOKED ||
                    endpoint == ShellCallAudio.CALL_NO_LONGER_ELIGIBLE ||
                    endpoint.startsWith(ShellCallAudio.IDENTITY_REVOKED) ||
                    endpoint.startsWith(ShellCallAudio.IDENTITY_LOST) -> WITHDRAWN
                else -> OTHER
            }
        }
    }
}

internal class ShellCallEndpoint(private val identity: ShellCallIdentity, private val lease: String,
                                  private val lifetime: CallAudioServiceLifetime = CallAudioServiceLifetime(),
                                  private val onRetired: () -> Unit = {}) {
    private val live = AtomicBoolean(true)
    private val stateLock = Any()
    private val audioLock = Any()
    private val runningTag = Any()
    private var firstFrameWritten = false
    private var startAcknowledged = false

    fun isLive(): Boolean = live.get()

    // A blocked platform call can outlast the lease before the watchdog retires us.
    fun denialReason(fallback: String?): String? = if (identity.matchesCached(lease)) fallback
        else "${ShellCallAudio.IDENTITY_LOST}${identity.diagnosticStatus()}"

    fun <T : Any> runWhileAuthorized(startBefore: Long? = null, action: () -> T): T? = synchronized(stateLock) {
        if (live.get() && !lifetime.stopping) identity.withCurrentLease(lease, startBefore, action) else null
    }

    fun <T> runAudioWhileAuthorized(startBefore: Long? = null, action: () -> T): T? = synchronized(audioLock) {
        if (runWhileAuthorized(startBefore) { true } == true && live.get()) action() else null
    }

    fun <T : Any, R : Any> withTrack(slot: AtomicReference<T?>, startBefore: Long? = null,
                                    action: (T) -> R): R? =
        runAudioWhileAuthorized(startBefore) {
            val track = slot.get() ?: return@runAudioWhileAuthorized null
            val result = action(track)
            // Retirement can close the transport during a platform call. Do
            // not publish a late route, play or write result to the worker.
            if (slot.get() === track) runWhileAuthorized { result } else null
        }

    fun writeFirstFrame(deadline: Long, send: () -> Boolean): Boolean = runWhileAuthorized(startBefore = deadline) {
        lifetime.whileRunning {
            if (firstFrameWritten || !send()) false else {
                firstFrameWritten = true
                true
            }
        } == true
    } == true

    fun acknowledgeStart(): Boolean = runWhileAuthorized {
        lifetime.whileRunning {
            (firstFrameWritten && identity.markRunning(lease, runningTag)).also { startAcknowledged = it }
        } == true
    } == true

    fun receiveReceipt(requireStart: Boolean, receive: () -> Unit): Boolean = runWhileAuthorized {
        if (requireStart && !startAcknowledged) return@runWhileAuthorized false
        receive()
        true
    } == true

    fun retire(stopTransport: () -> Unit = {}): Boolean {
        // Cancel new admissions and wake the socket without waiting for Android audio.
        val wasLive = synchronized(stateLock) {
            live.getAndSet(false).also { if (it) stopTransport() }
        }
        if (wasLive) {
            identity.markStopped(runningTag)
            onRetired()
        }
        // An admitted native call must leave the media lock before revocation completes.
        return synchronized(audioLock) { wasLive }
    }
}

/** Linearizes the service's stop with short endpoint publication and startup operations. */
internal class CallAudioServiceLifetime {
    @Volatile var stopping = false
        private set

    @Synchronized fun startStopping(): Boolean {
        if (stopping) return false
        stopping = true
        return true
    }

    @Synchronized fun <T : Any> whileRunning(action: () -> T): T? = if (stopping) null else action()
}

/** Use separate workers for the volume write and its readback. A newer write supersedes an older read. */
internal class CallOutputRestoration(
    private val isMuted: () -> Boolean,
    private val unmute: (() -> Boolean) -> Unit,
    private val finish: (Long) -> Boolean,
    private val retryWhenMuted: Boolean = true,
    waitForMute: Boolean = false,
) {
    private class Write(val generation: Long) {
        @Volatile var verified = false
    }
    private val written = AtomicReference<Write?>(null)
    @Volatile private var waitingForMute = waitForMute

    fun write(generation: Long, authorize: () -> Boolean = { true }) {
        if (waitingForMute || written.get()?.generation == generation || !authorize()) return
        if (runCatching { unmute(authorize) }.isSuccess) written.set(Write(generation))
    }

    fun hasReadback(): Boolean = waitingForMute || written.get()?.verified == false

    fun verify(current: () -> Boolean = { true }): Boolean {
        if (!current()) return false
        if (waitingForMute) {
            if (runCatching(isMuted).getOrDefault(false) && current()) waitingForMute = false
            return false
        }
        val candidate = written.get() ?: return false
        if (candidate.verified) return true
        val muted = runCatching(isMuted).getOrNull() ?: return false
        if (!current()) return false
        if (muted) {
            if (retryWhenMuted) written.compareAndSet(candidate, null)
            return false
        }
        if (written.get() !== candidate || !finish(candidate.generation)) return false
        candidate.verified = true
        return true
    }
}

/** A Binder read may outlive its offer. Allow the next offer to verify independently. */
internal class CallOutputReadbacks(
    private val executor: Executor = Executors.newFixedThreadPool(MAX_READERS) { task ->
        Thread(task, "hypercar-call-restore-read").apply { isDaemon = true }
    },
) {
    private val readers = mutableSetOf<CallOutputRestoration>()

    @Synchronized fun hasCapacity() = readers.size < MAX_READERS

    fun check(owner: CallOutputRestoration, current: () -> Boolean, verified: () -> Unit) {
        if (!owner.hasReadback()) return
        synchronized(this) { if (!hasCapacity() || !readers.add(owner)) return }
        executor.execute {
            try {
                if (owner.verify(current) && current()) verified()
            } finally {
                synchronized(this) { readers.remove(owner) }
            }
        }
    }

    companion object { const val MAX_READERS = 2 }
}

/** Resolve the built-in handset call output, falling back when communicationDevice is unset. */
internal fun resolveHandsetCallDevice(
    mode: Int,
    communicationDeviceType: Int?,
    speakerphoneOn: Boolean,
    bluetoothScoOn: Boolean,
    externalOutputPresent: Boolean,
): Int? {
    if (mode != AudioManager.MODE_IN_CALL) return null
    if (communicationDeviceType == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ||
        communicationDeviceType == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) {
        return communicationDeviceType
    }
    if (communicationDeviceType != null) return null
    if (bluetoothScoOn || externalOutputPresent) return null
    return if (speakerphoneOn) AudioDeviceInfo.TYPE_BUILTIN_SPEAKER else AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
}

/** A verified, temporary mute over the existing handset route and volume. */
internal class LocalCallMute(
    private val elapsed: () -> Long,
    private val handsetRoute: () -> Boolean,
    private val isMuted: () -> Boolean,
    private val setMuted: (Boolean) -> Unit,
    private val trace: (String) -> Unit = {},
    private val persist: (CallOutputJournal.State) -> Boolean = { true },
    private val renewRecoveryScope: () -> Boolean = { true },
    private val authorizeRestore: (Boolean) -> (() -> Boolean)? = { { true } },
    private val dispatchAccess: () -> CallMuteAccess = { CallMuteAccess.READY },
    private val commitDispatch: (stillAuthorized: () -> Boolean) -> Boolean = { it() },
    private val cancelUndispatched: () -> Unit = { persist(CallOutputJournal.State.CLEAR) },
    private val handsetDevice: () -> Int? = { if (handsetRoute()) AudioDeviceInfo.TYPE_BUILTIN_EARPIECE else null },
    private val describeNonHandset: () -> String? = { null },
    private val readVolumeReduction: (Int) -> CallVolumeReduction? = { null },
    private val reduceVolume: ((CallVolumeReduction, () -> Boolean) -> Unit)? = null,
    private val isVolumeReduced: ((CallVolumeReduction) -> Boolean)? = null,
    private val restoreVolume: ((CallVolumeReduction, () -> Boolean) -> Unit)? = null,
    private val persistVolume: ((CallOutputJournal.State, CallVolumeReduction?) -> Boolean)? = null,
    private val renewVolumeScope: ((CallVolumeReduction?) -> Boolean)? = null,
) {
    // Serialize disk updates for this owner independently of watchdog and platform writes.
    private val journalLock = Any()
    private var ownsMute = false
    private var suppressed = false
    private var retiring = false
    private var restoreRequested = false
    private var muteInFlight = false
    private var muteUnconfirmed = false
    private var muteGeneration = 0L
    private var loggedRestoreFailure = false
    private var streamMuteUnsupported = false
    private var lastSkipTrace: String? = null
    @Volatile private var activeVolume: CallVolumeReduction? = null
    private var until = 0L
    private var compatibility = false
    private var compatibilitySuppressed = false
    private var rtcpConfirmed = false
    private data class Receipt(val deadline: Long, val device: Int? = null)
    private var pending: Receipt? = null
    private var loggedReceipt = false
    private var reservedUntil = 0L
    private var nextRouteCheck = 0L
    private var nextScopeRenewal = 0L
    private var uncertainUntil = 0L
    private var restoreUntil: Long? = null
    val restoration = CallOutputRestoration(
        isMuted = { activeVolume?.let { checkNotNull(isVolumeReduced).invoke(it) } ?: isMuted() },
        unmute = { current -> activeVolume?.let { checkNotNull(restoreVolume).invoke(it, current) } ?: setMuted(false) },
        finish = ::finishRestore,
    )

    private fun persistState(state: CallOutputJournal.State, volume: CallVolumeReduction? = activeVolume): Boolean =
        persistVolume?.invoke(state, volume) ?: persist(state)

    private fun renewScope(volume: CallVolumeReduction? = activeVolume): Boolean =
        renewVolumeScope?.invoke(volume) ?: renewRecoveryScope()

    private fun traceSkip(reason: String) {
        val emit = synchronized(this) {
            if (lastSkipTrace == reason) false else {
                lastSkipTrace = reason
                true
            }
        }
        if (emit) trace(reason)
    }

    // Rust tags missing-controlPort receipts with the high bit. Only reserve
    // an already confirmed mute, never initiate one on the audio thread.
    @Synchronized fun receiveReceipt(raw: Long) {
        if (retiring || suppressed || restoreRequested) return
        val now = elapsed()
        val deadline = raw and Long.MAX_VALUE
        val compat = raw < 0
        if (deadline <= now || deadline - now > (if (compat) 350L else LEASE_MS)) {
            traceSkip(if (deadline <= now) "local_output skip_receipt_expired_on_arrival"
                else "local_output skip_receipt_out_of_range")
            return
        }
        if (compat && (rtcpConfirmed || compatibilitySuppressed)) return
        if (!compat) rtcpConfirmed = true
        compatibility = compat
        if (compat && ownsMute && !muteInFlight && !muteUnconfirmed) {
            if (now > maxOf(until, reservedUntil)) {
                expire()
                return
            }
            // At most two watchdog ticks for the worker to recheck the route
            // and identity. Repeated arrivals cannot slide this bound forward.
            reservedUntil = maxOf(reservedUntil, minOf(deadline, until + 100))
        }
        enqueue(Receipt(deadline))
    }

    // Keep the original monotonic deadline, even across a refresh or a volume fallback.
    // A delayed decision must never displace a fresher receipt from the audio reader.
    private fun enqueue(receipt: Receipt) {
        if (receipt.deadline > (pending?.deadline ?: 0L)) pending = receipt
    }

    fun confirmPending(authorize: () -> CallMuteAccess) {
        val receipt = synchronized(this) {
            val next = pending ?: return
            pending = null
            if (!loggedReceipt) {
                loggedReceipt = true
                trace("local_output receipt compat=$compatibility remaining_ms=${next.deadline - elapsed()}")
            }
            next
        }
        try {
            confirm(receipt, authorize)
        } finally {
            synchronized(this) { if (pending == null) reservedUntil = 0L }
        }
    }

    fun confirm(validUntil: Long, authorize: () -> CallMuteAccess) = confirm(Receipt(validUntil), authorize)

    private fun confirm(receipt: Receipt, authorize: () -> CallMuteAccess) {
        val validUntil = receipt.deadline
        // Binder reads may return after the watchdog has already restored this mute.
        val (observedGeneration, heldVolume, useVolumeFallback) = synchronized(this) {
            if (retiring || restoreRequested || suppressed) return
            Triple(muteGeneration, activeVolume, streamMuteUnsupported)
        }
        // Only an undispatched receipt for this live call may wait for the next watchdog tick.
        // Neither the reservation for an existing mute nor the receipt itself is renewed here.
        fun readyOrDefer(access: CallMuteAccess, device: Int? = receipt.device): Boolean {
            val now = elapsed()
            if (validUntil <= now || validUntil - now > LEASE_MS) {
                traceSkip("local_output skip_receipt_expired")
                return false
            }
            if (access == CallMuteAccess.READY) return true
            if (access == CallMuteAccess.REFRESHING) {
                // The first check can precede the route read. Pin the receipt on
                // the mute worker so it cannot migrate to another handset route.
                val pinned = device ?: currentHandsetDevice() ?: return false
                synchronized(this) {
                    if (retiring || restoreRequested || suppressed || muteGeneration != observedGeneration ||
                        elapsed() >= validUntil) return false
                    enqueue(Receipt(validUntil, pinned))
                }
                traceSkip("local_output receipt_deferred identity_refresh")
            } else traceSkip("local_output skip_endpoint_revoked")
            return false
        }
        if (!readyOrDefer(authorize())) return
        val device = currentHandsetDevice()
        if (device == null || (heldVolume != null && device != heldVolume.device) ||
            (receipt.device != null && device != receipt.device)) {
            if (synchronized(this) { ownsMute }) requestRestore()
            else if (device != null) traceSkip("local_output skip_route_changed")
            else traceSkip(runCatching(describeNonHandset).getOrNull() ?: "local_output skip_not_handset")
            return
        }
        expire()
        val muted = if (heldVolume != null) {
            runCatching { checkNotNull(isVolumeReduced).invoke(heldVolume) }.getOrNull()
        } else if (useVolumeFallback) {
            false
        } else {
            runCatching(isMuted).getOrNull()
        }
        // The call or socket can change during the volume read. Recheck the
        // live endpoint outside the watchdog lock before extending a lease.
        if (muted == null) traceSkip("local_output skip_mute_readback_unavailable")
        if (muted == true && !readyOrDefer(runCatching(authorize).getOrDefault(CallMuteAccess.REVOKED), device)) return
        val ownedGeneration = synchronized(this) {
            if (compatibility) expire()
            if (muteGeneration != observedGeneration || retiring || restoreRequested || suppressed) return
            if (ownsMute) {
                if (muted == false) {
                    suppressed = true
                    if (muteUnconfirmed) restoreRequested = true
                    trace("local_output mute_superseded")
                } else if (muted == true && elapsed() < validUntil) {
                    until = maxOf(until, validUntil)
                    if (muteUnconfirmed || elapsed() < nextScopeRenewal) return
                    nextScopeRenewal = elapsed() + 1_000
                } else return
                muteGeneration
            } else {
                if (muted != false) {
                    suppressed = muted == true
                    if (muted == true) traceSkip("local_output skip_already_muted")
                    return
                }
                null
            }
        }
        if (ownedGeneration != null) {
            synchronized(journalLock) {
                synchronized(this) {
                    if (!ownsMute || muteGeneration != ownedGeneration || muteUnconfirmed) return
                    if (muted == true && restoreRequested) return
                }
                if (muted == true) {
                    if (!renewScope(heldVolume)) failOpen()
                } else {
                    val cleared = persistState(CallOutputJournal.State.CLEAR, null)
                    synchronized(this) {
                        if (muteGeneration == ownedGeneration && ownsMute) {
                            if (cleared) {
                                ownsMute = false
                                activeVolume = null
                            } else restoreRequested = true
                        }
                    }
                }
            }
            return
        }
        val currentDevice = currentHandsetDevice()
        if (currentDevice == null || currentDevice != device) {
            traceSkip("local_output skip_route_changed")
            return
        }
        if (!readyOrDefer(runCatching(authorize).getOrDefault(CallMuteAccess.REVOKED), currentDevice)) return
        val candidateVolume = if (useVolumeFallback) {
            val reducer = reduceVolume
            if (reducer == null || restoreVolume == null || isVolumeReduced == null) {
                synchronized(this) { suppressed = true }
                traceSkip("local_output mute_rejected_by_platform")
                return
            }
            val reduction = runCatching { readVolumeReduction(currentDevice) }.getOrNull()
            if (reduction == null) {
                synchronized(this) { suppressed = true }
                traceSkip("local_output volume_fallback_unavailable device=$currentDevice")
                return
            }
            reduction
        } else null
        synchronized(journalLock) {
            synchronized(this) { if (retiring || restoreRequested || ownsMute || suppressed) return }
            if (!persistState(CallOutputJournal.State.MUTE_UNCONFIRMED, candidateVolume)) return
            // The Android route query can block. Run it after all journal I/O and outside the
            // watchdog monitor, then fence cancellation, cached identity and time at dispatch.
            val latestDevice = currentHandsetDevice()
            val routeMatches = latestDevice == currentDevice
            var access = CallMuteAccess.READY
            val dispatched = synchronized(this) {
                var dispatchTime = 0L
                val committed = routeMatches && commitDispatch {
                    access = if (!retiring && !restoreRequested) dispatchAccess() else CallMuteAccess.REVOKED
                    dispatchTime = elapsed()
                    access == CallMuteAccess.READY && dispatchTime < validUntil
                }
                if (committed) {
                    ownsMute = true
                    activeVolume = candidateVolume
                    muteInFlight = true
                    muteGeneration++
                    until = validUntil
                    nextRouteCheck = dispatchTime + ROUTE_CHECK_MS
                    nextScopeRenewal = dispatchTime + 1_000
                    uncertainUntil = dispatchTime + CallOutputRecoveryScope.WINDOW_MS
                    true
                } else false
            }
            if (!dispatched) {
                cancelUndispatched()
                if (!routeMatches) traceSkip("local_output skip_route_changed")
                else if (readyOrDefer(access, currentDevice)) traceSkip("local_output skip_journal_commit_failed")
                return
            }
        }
        val applied = runCatching {
            if (candidateVolume != null) {
                checkNotNull(reduceVolume).invoke(candidateVolume) {
                    synchronized(this) {
                        !retiring && !restoreRequested && dispatchAccess() == CallMuteAccess.READY && elapsed() < validUntil
                    }
                }
            } else setMuted(true)
        }.isSuccess
        synchronized(journalLock) {
            synchronized(this) {
                muteUnconfirmed = !applied
                // An early compensation may precede the actual platform write.
                if (applied && restoreRequested) restoreUntil = null
                muteInFlight = false
                muteGeneration++
            }
            if (applied && !persistState(CallOutputJournal.State.RESTORE, candidateVolume)) {
                failOpen()
                return
            }
        }
        // A dispatched write may have taken effect even when Binder threw. Never replay it.
        val postWriteAccess = if (!applied && (candidateVolume != null || reduceVolume == null)) null else authorize()
        if (postWriteAccess != CallMuteAccess.READY || elapsed() >= validUntil) {
            traceSkip("local_output restore_after_dispatch applied=$applied access=$postWriteAccess expired=${elapsed() >= validUntil}")
            requestRestore()
            return
        }
        if (candidateVolume != null) {
            val verified = runCatching { isVolumeReduced?.invoke(candidateVolume) == true }.getOrDefault(false) &&
                currentHandsetDevice() == candidateVolume.device
            if (verified) {
                trace("local_output volume_reduced device=${candidateVolume.device} from=${candidateVolume.original} to=${candidateVolume.minimum}")
            } else {
                synchronized(this) { suppressed = true }
                trace("local_output volume_fallback_rejected device=${candidateVolume.device}")
                requestRestore()
            }
            return
        }
        // A thrown Binder call may have applied the mute. Only an explicit unmuted
        // readback permits us to discard that record and try a volume reduction.
        val readback = runCatching(isMuted).getOrNull()
        if (applied && readback == true && currentHandsetDevice() != null) {
            trace("local_output muted")
        } else if (reduceVolume != null && readback == false && currentHandsetDevice() == currentDevice) {
            var cleared = false
            synchronized(journalLock) {
                val active = synchronized(this) { ownsMute && !restoreRequested && activeVolume == null }
                if (active) {
                    cleared = persistState(CallOutputJournal.State.CLEAR, null)
                    synchronized(this) {
                        if (cleared && ownsMute && activeVolume == null) {
                            ownsMute = false
                            muteUnconfirmed = false
                            streamMuteUnsupported = true
                            muteGeneration++
                            enqueue(Receipt(validUntil, currentDevice))
                        }
                    }
                }
            }
            if (cleared) {
                trace("local_output mute_rejected_by_platform fallback=volume")
            } else {
                failOpen()
            }
        } else {
            traceSkip(if (readback == null || !applied) "local_output mute_write_unconfirmed"
                else "local_output mute_rejected_by_platform")
            requestRestore()
        }
    }

    @Synchronized fun expire() {
        if (ownsMute && elapsed() >= maxOf(until, reservedUntil)) {
            restoreRequested = true
            if (compatibility) {
                compatibilitySuppressed = true
                pending = null
            }
        }
    }

    @Synchronized private fun failOpen() {
        suppressed = true
        if (ownsMute) restoreRequested = true
        trace("local_output recovery journal write failed")
    }

    fun checkRoute() {
        val heldVolume = synchronized(this) {
            val now = elapsed()
            if (!ownsMute || restoreRequested || now < nextRouteCheck) return
            nextRouteCheck = now + ROUTE_CHECK_MS
            activeVolume
        }
        val current = currentHandsetDevice()
        if (current == null || (heldVolume != null && current != heldVolume.device)) requestRestore()
    }

    @Synchronized fun requestRestore(retire: Boolean = false) {
        if (retire) retiring = true
        pending = null
        reservedUntil = 0L
        if (ownsMute) restoreRequested = true
    }

    @Synchronized fun needsRestore(): Boolean {
        if (!ownsMute || !restoreRequested) return false
        val now = elapsed()
        val deadline = restoreUntil ?: (now + CallOutputRecoveryScope.WINDOW_MS).also { restoreUntil = it }
        return now < deadline && (!muteUnconfirmed || now < uncertainUntil)
    }

    @Synchronized fun tracksRestore() = needsRestore() || muteInFlight && restoreRequested

    fun writeRestore() {
        val generation = synchronized(this) {
            if (!ownsMute) return
            restoreRequested = true
            if (!needsRestore()) return
            muteGeneration
        }
        // Resolve Telecom once per attempt. Recheck the captured call and generation after
        // blocking volume reads without holding this monitor or repeating a Telecom dump.
        val current by lazy {
            val confirmed = synchronized(this) { !muteInFlight && !muteUnconfirmed }
            runCatching { authorizeRestore(confirmed) }.getOrNull()
        }
        restoration.write(generation) {
            current?.invoke() == true && synchronized(this) {
                generation == muteGeneration && needsRestore()
            }
        }
    }

    private fun finishRestore(generation: Long): Boolean = synchronized(journalLock) {
        // An earlier unmute readback cannot settle a write whose mute was still in flight.
        val current = synchronized(this) {
            if (!ownsMute) return true
            !muteInFlight && !muteUnconfirmed && muteGeneration == generation
        }
        val cleared = current && persistState(CallOutputJournal.State.CLEAR, null)
        synchronized(this) {
            if (cleared && muteGeneration == generation) {
                val restoredVolume = activeVolume
                muteGeneration++
                ownsMute = false
                activeVolume = null
                restoreRequested = false
                restoreUntil = null
                loggedRestoreFailure = false
                trace(restoredVolume?.let { "local_output volume_restored device=${it.device} to=${it.original}" }
                    ?: "local_output restored")
            } else if (!loggedRestoreFailure) {
                loggedRestoreFailure = true
                trace("local_output restore_unconfirmed")
            }
            !ownsMute
        }
    }

    private fun currentHandsetDevice() = runCatching(handsetDevice).getOrNull()

    companion object {
        const val LEASE_MS = 650L
        private const val ROUTE_CHECK_MS = 100L
    }
}

/** Keeps a failed restore alive after an offer closes and serializes it with the next mute. */
internal class CallOutputMuteWatchdog {
    private var watching: LocalCallMute? = null
    private var pendingRestore: LocalCallMute? = null

    fun update(active: LocalCallMute?): LocalCallMute? {
        if (pendingRestore?.tracksRestore() == false) pendingRestore = null
        if (watching !== active) {
            watching?.let { previous ->
                previous.requestRestore(retire = true)
                if (previous.tracksRestore()) pendingRestore = previous
            }
            watching = active
        }
        active?.expire()
        return pendingRestore ?: active?.takeIf(LocalCallMute::tracksRestore)
    }
}

/** The app owns the file. Only the Shizuku process holding this descriptor's lock may change volume. */
internal class CallOutputJournal(
    bootCount: Int,
    private val readAt: (Long, ByteArray) -> Int,
    private val writeAt: (Long, ByteArray) -> Int,
    private val sync: () -> Unit,
    private val mapSelector: () -> ByteBuffer,
    private val elapsed: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    enum class State { CLEAR, RESTORE, MUTE_UNCONFIRMED }
    data class Record(val state: State, val scope: CallOutputRecoveryScope?)

    private val boot = bootCount.toLong() + 1
    private val confirmed = (1L shl 32) + boot
    private var writer: Any? = null
    private data class Previous(val selector: Byte, val writer: Any?, val committed: Byte, val mapping: ByteBuffer)
    private var beforeDispatch: Previous? = null
    private data class RollbackRetry(val failures: Int, val due: Long)
    @Volatile private var rollback: RollbackRetry? = null

    @Synchronized fun arm(owner: Any, scope: CallOutputRecoveryScope?): Boolean = runCatching {
        check(beforeDispatch == null && rollback == null)
        stage(State.MUTE_UNCONFIRMED, checkNotNull(scope)) { previous, next ->
            val mapping = mapSelector()
            val prepared = Previous(previous, writer, next, mapping)
            mapping.put(0, previous) // Fault in the writable selector before the dispatch fence.
            select((next + PREPARED_OFFSET).toByte())
            beforeDispatch = prepared
            writer = owner
        }
    }.isSuccess

    @Synchronized fun commitArm(owner: Any, stillAuthorized: () -> Boolean = { true }, recheck: Boolean = false): Boolean {
        val prepared = beforeDispatch ?: return false
        // Revalidate after acquiring the journal monitor. This callback only
        // polls the socket and reads cached state, never a Telecom Binder call.
        if (writer !== owner || rollback != null || !stillAuthorized()) return false
        // Dispatch starts at this shared byte store. A new shell sees either the original
        // record or the complete unconfirmed write, including when the Binder reply is lost.
        prepared.mapping.put(0, prepared.committed)
        // If the endpoint retired during publication, leave the previous slot
        // available to abortArm. No platform mute has been dispatched yet.
        if (recheck && !stillAuthorized()) return false
        beforeDispatch = null
        return true
    }

    @Synchronized fun abortArm(owner: Any): Boolean {
        val previous = beforeDispatch ?: return false
        if (writer !== owner) return false
        val restored = runCatching {
            select(previous.selector)
            writer = previous.writer
            beforeDispatch = null
        }.isSuccess
        rollback = if (restored) null else {
            val failures = minOf((rollback?.failures ?: 0) + 1, MAX_ROLLBACK_FAILURES)
            val delay = 250L shl minOf(3, failures - 1)
            RollbackRetry(failures, elapsed() + delay)
        }
        return restored
    }

    fun watchRollback(activeOffer: Boolean): Boolean =
        rollback?.let { activeOffer || it.failures < MAX_ROLLBACK_FAILURES } == true

    fun rollbackDue() = rollback?.let { elapsed() >= it.due } == true

    @Synchronized fun retryRollback() {
        if (rollbackDue()) writer?.let(::abortArm)
    }

    @Synchronized fun persistFor(owner: Any, state: State, scope: CallOutputRecoveryScope? = null): Boolean =
        beforeDispatch == null && rollback == null && writer === owner && runCatching {
            publish(state, scope)
        }.isSuccess

    @Synchronized fun current(): Record = decode(records(selected()))

    // Each slot contains the current record followed by the most recently superseded record.
    // Legacy files stored the two 24-byte records first, then their optional 4-byte PIDs.
    private fun records(selector: Byte, preparingWrite: Boolean = false): ByteArray {
        val slot = slot(selector)
        val bytes = ByteArray(SLOT_SIZE)
        if (slot != null) {
            val count = readAt(slotOffset(slot), bytes)
            if (count == SLOT_SIZE) {
                if (selector.toInt() == SELECT_A + PREPARED_OFFSET || selector.toInt() == SELECT_B + PREPARED_OFFSET) {
                    // No dispatch was committed. The archive holds the exact displaced record,
                    // including a clear record; recovery never acts on the staged candidate.
                    bytes.copyInto(bytes, 0, RECORD_SIZE, SLOT_SIZE)
                    bytes.fill(0, RECORD_SIZE)
                }
                return bytes
            }
            // A damaged legacy header may happen to start with a selector byte.
            // If its slot does not exist, the header supplies no recognized boot marker.
            check(count == 0)
        }
        val count = readAt(0L, bytes)
        // Extending a short legacy file to store its first slot fills the gap with zeroes.
        // Strip an incomplete scope or PID first so that padding cannot turn it into evidence.
        val partialField = when (count) {
            in 9..23 -> 8
            in 33..47 -> 32
            in 49..51 -> 48
            in 53..55 -> 52
            else -> count
        }
        if (partialField < count) {
            bytes.fill(0, partialField, count)
            if (preparingWrite) {
                val zeros = ByteArray(count - partialField)
                check(writeAt(partialField.toLong(), zeros) == zeros.size)
            }
        }
        val migrated = ByteArray(SLOT_SIZE)
        bytes.copyInto(migrated, 0, 0, 24)
        bytes.copyInto(migrated, RECORD_SIZE, 24, 48)
        if (count >= 52) bytes.copyInto(migrated, 24, 48, 52)
        if (count >= 56) bytes.copyInto(migrated, RECORD_SIZE + 24, 52, 56)
        return migrated
    }

    private fun decode(bytes: ByteArray): Record {
        val fields = ByteBuffer.wrap(bytes)
        val marker = fields.long
        val change = decodeVolume(marker)
        val state = when (marker) {
            confirmed -> State.RESTORE
            boot, -boot -> State.MUTE_UNCONFIRMED // Older versions used +boot before dispatch.
            else -> when {
                change == null -> State.CLEAR
                marker ushr 52 and 15L == 1L -> State.RESTORE
                else -> State.MUTE_UNCONFIRMED
            }
        }
        val callNumber = fields.long
        val expiresAt = fields.long
        val pid = fields.int.takeIf { it > 1 }
        val scope = if (state != State.CLEAR && callNumber >= 0 && expiresAt > 0)
            CallOutputRecoveryScope(callNumber, expiresAt, pid, change) else null
        return Record(state, scope)
    }

    private fun selected(): Byte {
        val selector = ByteArray(1)
        readAt(0L, selector) // Empty files use the same zero prefix as a legacy clear marker.
        return selector[0]
    }

    private fun slot(selector: Byte): Int? = when (selector.toInt()) {
        SELECT_A, SELECT_A + PREPARED_OFFSET -> 0
        SELECT_B, SELECT_B + PREPARED_OFFSET -> 1
        else -> null // Legacy marker or an incomplete header.
    }

    private fun slotOffset(slot: Int) = (LEGACY_SIZE + slot * SLOT_SIZE).toLong()

    private fun select(selector: Byte) {
        check(writeAt(0L, byteArrayOf(selector)) == 1)
    }

    private fun publish(state: State, scope: CallOutputRecoveryScope?) =
        stage(state, scope) { _, next -> select(next) }

    private fun stage(state: State, scope: CallOutputRecoveryScope?, finish: (Byte, Byte) -> Unit) {
        require(state == State.CLEAR || scope != null)
        val volume = scope?.volume
        val marker = when (state) {
            State.CLEAR -> 0L
            State.RESTORE -> volume?.let { encodeVolume(state, it) } ?: confirmed
            State.MUTE_UNCONFIRMED -> volume?.let { encodeVolume(state, it) } ?: -boot
        }
        val previous = selected()
        val next = if (slot(previous) == 0) 1 else 0
        val bytes = records(previous, preparingWrite = true)
        if (state == State.MUTE_UNCONFIRMED)
            bytes.copyInto(bytes, RECORD_SIZE, 0, RECORD_SIZE)
        ByteBuffer.wrap(bytes).putLong(marker).putLong(scope?.callNumber ?: 0L)
            .putLong(scope?.expiresAt ?: 0L).putInt(scope?.telecomPid ?: 0)
        check(writeAt(slotOffset(next), bytes) == bytes.size)
        sync()
        finish(previous, (if (next == 0) SELECT_A else SELECT_B).toByte())
    }

    private fun encodeVolume(state: State, change: CallVolumeReduction): Long {
        val flag = if (state == State.RESTORE) 1L else 2L
        val header = VOLUME_TAG or (flag shl 20) or (change.device.toLong() shl 16) or
            (change.original.toLong() shl 8) or change.minimum.toLong()
        return (header shl 32) or (boot and 0xffffffffL)
    }

    private fun decodeVolume(marker: Long): CallVolumeReduction? {
        if (marker and 0xffffffffL != boot) return null
        val header = marker ushr 32
        if (header and 0xff000000L != VOLUME_TAG || (header ushr 20 and 15L) !in 1L..2L) return null
        return runCatching {
            CallVolumeReduction((header ushr 16 and 15L).toInt(), (header ushr 8 and 255L).toInt(), (header and 255L).toInt())
        }.getOrNull()
    }

    private companion object {
        const val VOLUME_TAG = 0x56000000L
        const val LEGACY_SIZE = 56 // Active and archived legacy records, including both Telecom PIDs.
        const val RECORD_SIZE = 28
        const val SLOT_SIZE = 2 * RECORD_SIZE
        const val SELECT_A = 0x41
        const val SELECT_B = 0x42
        const val PREPARED_OFFSET = 2
        const val MAX_ROLLBACK_FAILURES = 5
    }

    fun recover(isMuted: () -> Boolean, retryWhenMuted: Boolean = true, unmute: () -> Unit) = CallOutputRestoration(
        isMuted, { unmute() }, finish = {
        // The old process may have died after AudioService accepted the mute. Keep watching
        // that write for this boot unless its completion was recorded before the handoff.
        synchronized(this) {
            writer == null && runCatching {
                check(current().state == State.RESTORE)
                publish(State.CLEAR, null)
            }.isSuccess
        }
    }, retryWhenMuted = retryWhenMuted, waitForMute = current().state == State.MUTE_UNCONFIRMED)
}

internal data class CallOutputRecoveryScope(val callNumber: Long, val expiresAt: Long, val telecomPid: Int? = null,
                                           val volume: CallVolumeReduction? = null) {
    fun remaining(now: Long) = now >= 0 && expiresAt > now && expiresAt - now <= WINDOW_MS
    fun atWriteCompletion(now: Long) = if (telecomPid != null)
        copy(expiresAt = now + WINDOW_MS) else this
    fun allows(now: Long, currentCall: Long?, confirmed: Boolean = false, currentPid: Int? = null): Boolean {
        if (telecomPid != null && currentPid != telecomPid) return false
        if (currentCall == callNumber) return remaining(now) || confirmed && telecomPid != null && now >= expiresAt
        return confirmed && currentCall == ShellCallIdentity.NO_RECOVERY_CALL && remaining(now)
    }

    companion object {
        const val WINDOW_MS = 6_000L
    }
}

// #180 and #532: Samsung PSTN tracks may need the start threshold filled before play().
internal fun shouldPrefillCallUplinkBeforePlay(manufacturer: String): Boolean =
    manufacturer.equals("samsung", ignoreCase = true)

internal fun callUplinkPrimeFrames(rate: Int, startThresholdFrames: Int?, bufferFrames: Int?): Int {
    val period = rate / 50
    val startupBudgetFrames = rate * 300 / 1_000
    val capacity = bufferFrames?.takeIf { it > 0 } ?: period
    return maxOf(period, startThresholdFrames ?: 0).coerceAtMost(minOf(capacity, startupBudgetFrames))
}

// A non-blocking prefill can accept only part of the silence. Never replay it or wait for space.
internal inline fun writeUplinkPrimeTail(total: Int, prefilled: Int, write: (Int, Int) -> Int?): Int? =
    if (prefilled == total) 0 else write(prefilled, total - prefilled)

internal fun confirmedCallUplink(routedType: Int?) = routedType == AudioDeviceInfo.TYPE_TELEPHONY

// Query once on rejection/loss, outside the polling loop and normal PCM path. compileSdk is 35.
private fun AudioTrack.routeFailureDetails(): String {
    val types = callUplinkRoutedTypes(Build.VERSION.SDK_INT) {
        val routes = AudioTrack::class.java.getMethod("getRoutedDevices").invoke(this) as List<*>
        // Closing the endpoint can race the diagnostic. A released track has no useful snapshot.
        check(state == AudioTrack.STATE_INITIALIZED)
        routes.map { (it as AudioDeviceInfo).type }
    }
    return " routed_types=$types"
}

// The first message is length-prefixed and must remain a single short capture.
// After READY, drain only already available PCM when the read took less than
// half a normal capture period. Rust owns the single backlog/drop decision.
internal inline fun readCallDownlink(
    ready: Boolean, rate: Int, frameBytes: Int, capacity: Int,
    elapsedNs: () -> Long, read: (offset: Int, size: Int, mode: Int) -> Int,
): Int {
    val start = elapsedNs()
    val count = read(0, frameBytes, AudioRecord.READ_BLOCKING)
    if (!ready || count != frameBytes || elapsedNs() - start >= frameBytes * 250_000_000L / rate) return count
    val extra = read(count, capacity - count, AudioRecord.READ_NON_BLOCKING)
    return if (extra < 0) extra else count + extra
}

/** Live PSTN downlink/extraction and uplink/injection owned by the authorized shell service. */
internal class ShellCallAudio(
    private val callIdentity: ShellCallIdentity,
    private val trace: (String) -> Unit = {},
    private val lifetime: CallAudioServiceLifetime = CallAudioServiceLifetime(),
    private val readbacks: CallOutputReadbacks = CallOutputReadbacks(),
) {
    private class UnconfirmedCallIdentity : IllegalStateException()

    private class MusicRoute(val key: String, val device: AudioDeviceInfo)

    private class Session(
        val token: Long, val offer: Long, val callId: String, val owner: IBinder, val death: IBinder.DeathRecipient,
        val socket: ParcelFileDescriptor, val record: AudioRecord, initialTrack: AudioTrack, val music: MusicRoute?,
        val samsungTarget: MusicRoute?,
        val endpoint: ShellCallEndpoint, val outputMute: LocalCallMute, val eligibility: CallEligibility?,
    ) {
        val ownedTrack = AtomicReference<AudioTrack?>(initialTrack)
        @Volatile var samsungStartup: SamsungUplink? = null
        fun route(track: AudioTrack, target: MusicRoute): TelephonyMusic.Route {
            val actual = TelephonyMusic.route(track, target.device.id)
            return if (samsungTarget != null) SamsungUplink.liveRoute(actual, track.playState == AudioTrack.PLAYSTATE_PLAYING)
                else actual
        }
        fun outcome(reason: String) = samsungStartup?.endReason(reason) ?: reason
        var primedFrames = 0 // Startup and PCM writer share a single worker.
        fun <R : Any> withTrack(startBefore: Long? = null, action: (AudioTrack) -> R) =
            endpoint.withTrack(ownedTrack, startBefore, action)

        // Only after retire() has drained authorized audio operations. A concurrent
        // close may already have taken the slot. Never inspect a released track.
        fun retiredRouteDetails() = synchronized(ownedTrack) { ownedTrack.get()?.routeFailureDetails().orEmpty() }
        fun detachTrack() = synchronized(ownedTrack) { ownedTrack.getAndSet(null) }
        val endReason = AtomicReference<String?>()
    }

    private data class ClosedOffer(val token: Long, val offer: Long, val status: String)

    @Volatile private var session: Session? = null
    private val musicDevice = TelephonyMusic.supported(Build.MANUFACTURER, Build.MODEL, Build.VERSION.SDK_INT)
    private val samsungDevice = SamsungUplink.supported(Build.MANUFACTURER, Build.VERSION.SDK_INT)
    private val musicAttempts = CallMusicAttempts()
    // Reserve room for a new call even if the previous Binder transaction is still returning.
    private val eligibilityReads = Semaphore(2)
    @Volatile private var status = "idle"
    private val closedOffers = ArrayDeque<ClosedOffer>()
    private val outputWatchdog = CallOutputMuteWatchdog()
    private val outputWatchdogRunning = AtomicBoolean(false)
    private val muteWorkInFlight = AtomicBoolean(false)
    private val inputRouteDiagnosticInFlight = AtomicBoolean(false)
    private val restoreWorkInFlight = AtomicBoolean(false)
    private val outputExecutor by lazy {
        Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "hypercar-call-output").apply { isDaemon = true }
        }
    }
    private val muteExecutor by lazy {
        Executors.newSingleThreadExecutor { task -> Thread(task, "hypercar-call-mute").apply { isDaemon = true } }
    }
    private val restoreExecutor by lazy {
        Executors.newSingleThreadExecutor { task -> Thread(task, "hypercar-call-restore").apply { isDaemon = true } }
    }
    private val journalRegistrationLock = Any()
    @Volatile private var journal: CallOutputJournal? = null
    private var journalDescriptor: ParcelFileDescriptor? = null
    @Volatile private var recoverOnConnect: CallOutputRestoration? = null
    @Volatile private var reconnectUntil = 0L
    private val stopping get() = lifetime.stopping

    fun setOutputJournal(context: Context, descriptor: ParcelFileDescriptor, bootCount: Int): Boolean =
        synchronized(journalRegistrationLock) {
            try {
                if (stopping) return@synchronized false
                if (journalDescriptor != null) return@synchronized true
                val file = descriptor.fileDescriptor
                // Map only when arming on an accepted descriptor. A staged slot guarantees a
                // nonempty file and the descriptor and its mapping live until UserService exit.
                val selector by lazy { checkNotNull(RustCoreBridge.nativeMapCallOutputSelector(descriptor.fd)) }
                val state = CallOutputJournal(bootCount,
                    readAt = { offset, bytes -> Os.pread(file, bytes, 0, bytes.size, offset) },
                    writeAt = { offset, bytes -> Os.pwrite(file, bytes, 0, bytes.size, offset) },
                    sync = { Os.fsync(file) }, mapSelector = { selector })
                val (pending, evidence) = state.current()
                val now = SystemClock.elapsedRealtime()
                val scope = evidence?.takeIf {
                    it.callNumber >= 0 && (it.remaining(now) ||
                        pending == CallOutputJournal.State.RESTORE && it.telecomPid != null && now >= it.expiresAt)
                }
                val recovery = if (pending == CallOutputJournal.State.CLEAR || scope == null) null else {
                    val volume by lazy { audioManager(context) }
                    val handset by lazy { handsetVolumeAccess(volume) }
                    val change = scope.volume
                    val issuedUnmute = AtomicBoolean(false)
                    state.recover({
                        change?.let { handset.reduced(it) }
                            ?: volume.isStreamMute(AudioManager.STREAM_VOICE_CALL)
                    }, retryWhenMuted = change != null) {
                        val confirmed = pending == CallOutputJournal.State.RESTORE
                        val authorized = checkNotNull(restoreAuthorization(scope, confirmed, volume))
                        fun current() = authorized() && recoveryWindowOpen()
                        check(current())
                        if (change != null) {
                            handset.restore(change, ::current)
                        } else {
                            check(issuedUnmute.compareAndSet(false, true))
                            setHandsetMute(volume, false)
                        }
                    }
                }
                if (lifetime.whileRunning {
                        reconnectUntil = if (recovery == null) 0 else SystemClock.elapsedRealtime() + CallOutputRecoveryScope.WINDOW_MS
                        recoverOnConnect = recovery
                        journalDescriptor = descriptor
                        journal = state
                    } == null) return@synchronized false
                if (pending == CallOutputJournal.State.MUTE_UNCONFIRMED) trace("local_output old mute write unconfirmed")
                if (pending != CallOutputJournal.State.CLEAR && scope == null)
                    trace("local_output recovery evidence lacks a current call scope; record retained")
                ensureOutputWatchdog()
                true
            } catch (error: Exception) {
                trace("local_output recovery journal unavailable ${error.javaClass.simpleName}")
                false
            } finally {
                // OFD locks belong to an open file description, so closing a redelivery is safe.
                if (journalDescriptor !== descriptor) runCatching { descriptor.close() }
            }
        }

    fun hasOutputJournal(): Boolean = !stopping && journal != null

    private fun callRecoveryScope(identity: String, pid: Int?, volume: CallVolumeReduction? = null): CallOutputRecoveryScope? = runCatching {
        val number = callIdentity.verifiedCallNumber(identity) ?: return@runCatching null
        CallOutputRecoveryScope(number, SystemClock.elapsedRealtime() + CallOutputRecoveryScope.WINDOW_MS, pid, volume)
    }.getOrNull()

    private fun recoveryWindowOpen() = SystemClock.elapsedRealtime() < reconnectUntil

    private fun persistLocalMute(
        owner: Any, scope: AtomicReference<CallOutputRecoveryScope?>,
        callId: String, telecomPid: Int?, state: CallOutputJournal.State,
        volume: CallVolumeReduction? = null,
        onSkip: (String) -> Unit = {},
    ): Boolean {
        val ledger = journal ?: run { onSkip("local_output skip_journal_unavailable"); return false }
        if (state == CallOutputJournal.State.MUTE_UNCONFIRMED) {
            if (recoverOnConnect != null || !readbacks.hasCapacity()) {
                onSkip("local_output skip_recovery_busy")
                return false
            }
            val evidence = callRecoveryScope(callId, telecomPid, volume) ?: run {
                onSkip("local_output skip_call_number_missing")
                return false
            }
            if (!ledger.arm(owner, evidence)) {
                onSkip("local_output skip_journal_arm_failed")
                return false
            }
            scope.set(evidence)
            return true
        }
        if (state == CallOutputJournal.State.CLEAR) return ledger.persistFor(owner, state)
        val completed = scope.get()?.atWriteCompletion(SystemClock.elapsedRealtime()) ?: return false
        scope.set(completed)
        return ledger.persistFor(owner, state, completed)
    }

    @Suppress("DEPRECATION")
    private fun currentHandsetDevice(manager: AudioManager): Int? {
        val commType = manager.communicationDevice?.type
        val externalOutputPresent = if (commType == null) {
            runCatching {
                manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                        it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                            it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
                }
            }.getOrDefault(true)
        } else false
        return resolveHandsetCallDevice(
            mode = manager.mode,
            communicationDeviceType = commType,
            speakerphoneOn = runCatching { manager.isSpeakerphoneOn }.getOrDefault(false),
            bluetoothScoOn = runCatching { manager.isBluetoothScoOn }.getOrDefault(false),
            externalOutputPresent = externalOutputPresent,
        )
    }

    private fun handsetVolumeAccess(manager: AudioManager): HandsetCallVolume {
        val pinned by lazy { DeviceCallVolume() }
        return HandsetCallVolume(
            activeDevice = { currentHandsetDevice(manager) },
            streamIndex = { manager.getStreamVolume(AudioManager.STREAM_VOICE_CALL) },
            setStreamIndex = { manager.setStreamVolume(AudioManager.STREAM_VOICE_CALL, it, 0) },
            deviceIndex = { pinned.index(it) },
            setDeviceIndex = { device, index -> pinned.setIndex(device, index) },
        )
    }

    private fun restoreAuthorization(scope: CallOutputRecoveryScope, confirmed: Boolean, manager: AudioManager): (() -> Boolean)? {
        val before = session
        val pid = scope.telecomPid?.let { ShellCallIdentity.recoveryTelecomPid() }
        if (scope.telecomPid != null && pid != scope.telecomPid) return null
        val call = callIdentity.checkedRecoveryCall {
            val reported = ShellCallIdentity.recoveryCallNumber() ?: return@checkedRecoveryCall null
            val expected = if (reported == ShellCallIdentity.NO_RECOVERY_CALL) AudioManager.MODE_NORMAL else AudioManager.MODE_IN_CALL
            reported.takeIf { manager.mode == expected }
        } ?: return null
        return {
            call.current() && session === before && scope.allows(SystemClock.elapsedRealtime(), call.number, confirmed, pid)
        }
    }

    fun hasActiveResources(): Boolean = session != null || outputWatchdogRunning.get() ||
        muteWorkInFlight.get() || restoreWorkInFlight.get()

    private fun ensureOutputWatchdog() {
        if (outputWatchdogRunning.compareAndSet(false, true)) outputExecutor.execute(::watchOutput)
    }

    private fun watchOutput() {
        fun liveSession() = session?.takeIf { it.endpoint.isLive() }
        val active = if (stopping) null else liveSession()
        val pending = outputWatchdog.update(active?.outputMute)
        val reconnect = recoverOnConnect?.takeIf { recoveryWindowOpen() }
        // A late volume read can only update its recovery object, and journal clears check the owner.
        // A dispatched volume write must finish before another offer can take over.
        if (reconnect == null && recoverOnConnect != null && !restoreWorkInFlight.get()) {
            recoverOnConnect = null
            trace("local_output recovery window expired; record retained")
        }
        val restoration = reconnect ?: pending?.takeIf { it.needsRestore() }?.restoration
        if (restoration != null && restoreWorkInFlight.compareAndSet(false, true)) {
            restoreExecutor.execute {
                try {
                    if (reconnect == null) pending?.writeRestore() else reconnect.write(0)
                } finally {
                    restoreWorkInFlight.set(false)
                    if (reconnect != null && !recoveryWindowOpen()) ensureOutputWatchdog()
                }
            }
        }
        if (restoration != null) {
            readbacks.check(restoration, current = {
                if (reconnect == null) pending?.needsRestore() == true
                else recoverOnConnect === reconnect && recoveryWindowOpen()
            }) {
                if (reconnect != null && recoverOnConnect === reconnect) {
                    recoverOnConnect = null
                    trace("local_output recovered after shell reconnect")
                }
            }
        }
        val rollback = journal?.takeIf { it.watchRollback(active != null) }
        if (rollback?.rollbackDue() == true && muteWorkInFlight.compareAndSet(false, true)) {
            muteExecutor.execute {
                try { rollback.retryRollback() } finally { muteWorkInFlight.set(false) }
            }
        } else if (rollback == null && recoverOnConnect == null && pending == null && active != null && !restoreWorkInFlight.get() &&
            muteWorkInFlight.compareAndSet(false, true)) {
            muteExecutor.execute {
                try {
                    active.outputMute.checkRoute()
                    active.outputMute.confirmPending {
                        if (stopping || session !== active) CallMuteAccess.REVOKED
                        else active.endpoint.runWhileAuthorized {
                            if (runCatching { socketOpen(active.socket.fileDescriptor) }.getOrDefault(false))
                                callIdentity.muteAccess(active.callId)
                            else CallMuteAccess.REVOKED
                        } ?: CallMuteAccess.REVOKED
                    }
                } finally {
                    muteWorkInFlight.set(false)
                    ensureOutputWatchdog()
                }
            }
        }
        if (pending?.needsRestore() == true || reconnect != null || active != null || rollback != null) {
            outputExecutor.schedule(::watchOutput, if (active != null) 50 else 250, TimeUnit.MILLISECONDS)
        } else {
            outputWatchdogRunning.set(false)
            if (pending?.needsRestore() == true || (!stopping && liveSession() != null) ||
                (recoverOnConnect != null && (recoveryWindowOpen() || !restoreWorkInFlight.get())) ||
                journal?.watchRollback(false) == true) ensureOutputWatchdog()
        }
    }

    fun stopForServiceExit() {
        ensureOutputWatchdog()
        session?.let { revoke(it, "shell_destroyed") }
    }

    private fun audioManager(context: Context) = AudioManager::class.java.getDeclaredConstructor(Context::class.java)
        .apply { isAccessible = true }.newInstance(PlaybackAudioContext(context))

    private fun setHandsetMute(manager: AudioManager, muted: Boolean) {
        manager.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL,
            if (muted) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, 0)
    }

    fun diagnosticStatus(): String = session?.endReason?.get() ?: status

    fun diagnosticStatus(token: Long, offer: Long): String? {
        val active = session
        if (active?.token == token && active.offer == offer) {
            active.endReason.get()?.let { return "identity=${callIdentity.diagnosticStatus()} endpoint=${active.outcome(it)}" }
        }
        return synchronized(closedOffers) {
            closedOffers.lastOrNull { it.token == token && it.offer == offer }?.status
        }
    }

    private val pstnRedirectionMode by lazy { AudioManager::class.java.getField("CALL_REDIRECT_PSTN").getInt(null) }

    private fun createDownlink(context: Context, manager: AudioManager, format: AudioFormat): AudioRecord {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return AudioManager::class.java.getMethod("getCallDownlinkExtractionAudioRecord", AudioFormat::class.java)
                .invoke(manager, format) as AudioRecord
        }
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("shell RECORD_AUDIO denied")
        }
        // AudioManager's convenience method builds the endpoint without the manager's context.
        val builder = AudioRecord.Builder().setContext(context)
            .setAudioSource(MediaRecorder.AudioSource.VOICE_DOWNLINK).setAudioFormat(format)
        AudioRecord.Builder::class.java.getMethod("setCallRedirectionMode", Int::class.javaPrimitiveType)
            .invoke(builder, pstnRedirectionMode)
        return builder.build()
    }

    private fun createUplink(context: Context, manager: AudioManager, format: AudioFormat): AudioTrack {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return AudioManager::class.java.getMethod("getCallUplinkInjectionAudioTrack", AudioFormat::class.java)
                .invoke(manager, format) as AudioTrack
        }
        val usage = AudioAttributes::class.java.getField("USAGE_CALL_ASSISTANT").getInt(null)
        val attributes = AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        AudioAttributes.Builder::class.java.getMethod("setSystemUsage", Int::class.javaPrimitiveType)
            .invoke(attributes, usage)
        val builder = AudioTrack.Builder().setContext(context)
            .setAudioAttributes(attributes.build()).setAudioFormat(format)
        AudioTrack.Builder::class.java.getMethod("setCallRedirectionMode", Int::class.javaPrimitiveType)
            .invoke(builder, pstnRedirectionMode)
        return builder.build()
    }

    private fun openTrack(context: Context, manager: AudioManager, device: AudioDeviceInfo, rate: Int,
                          music: Boolean, token: Long, offer: Long, stage: (String) -> Unit): AudioTrack {
        stage("create uplink")
        val track = if (music) TelephonyMusic.open(context) else createUplink(context, manager,
            AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
        try {
            stage("validate endpoints")
            trace("route uplink token=$token offer=$offer music=$music track_state=${track.state} " +
                "track_rate=${track.sampleRate} track_mask=0x${track.channelConfiguration.toString(16)} track_encoding=${track.audioFormat}")
            check(track.state == AudioTrack.STATE_INITIALIZED)
            if (music) {
                check(track.sampleRate == TelephonyMusic.RATE && track.channelCount == 2 &&
                    track.channelConfiguration == AudioFormat.CHANNEL_OUT_STEREO && track.audioFormat == AudioFormat.ENCODING_PCM_16BIT)
            } else check(track.sampleRate == rate && track.channelCount == 1)
            stage("prefer_telephony_uplink")
            val preferred = track.setPreferredDevice(device)
            trace("route preferred token=$token offer=$offer selected_type=${device.type} accepted=$preferred")
            check(preferred) { "telephony uplink route rejected" }
            return track
        } catch (e: Exception) {
            track.release()
            throw e
        }
    }

    private fun traceInputRoutes(manager: AudioManager, token: Long, offer: Long) {
        // A stalled AudioService inventory query must not delay a retry or retire an endpoint.
        if (!inputRouteDiagnosticInFlight.compareAndSet(false, true)) return
        Thread({
            try {
                val inputs = runCatching {
                    manager.getDevices(AudioManager.GET_DEVICES_INPUTS).map { it.type }.distinct().sorted().toString()
                }.getOrElse { "unavailable_${it.javaClass.simpleName}" }
                trace("route input_types=$inputs token=$token offer=$offer")
            } finally {
                inputRouteDiagnosticInFlight.set(false)
            }
        }, "hypercar-call-route-diagnostics").apply { isDaemon = true; start() }
    }

    @Synchronized
    fun open(context: Context, owner: IBinder, token: Long, offer: Long, callId: String, rate: Int,
             route: ICallAudioRoute): ParcelFileDescriptor? {
        if (stopping || token <= 0 || offer <= 0 || rate !in setOf(16000, 24000, 44100, 48000) || session != null) return null
        var record: AudioRecord? = null
        var track: AudioTrack? = null
        var sockets: Array<ParcelFileDescriptor>? = null
        var death: IBinder.DeathRecipient? = null
        var routeManager: AudioManager? = null
        var stage = "audio_service"
        return try {
            val shellContext = PlaybackAudioContext(context)
            val manager = audioManager(context)
            routeManager = manager
            stage = "telecom_service"
            // TelecomManager.isInEmergencyCall() returns false on IPC failure.
            // Query its service directly so a failed or missing reply closes the bridge.
            val telecomBinder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
                .invoke(null, Context.TELECOM_SERVICE) as? IBinder ?: error("telecom service unavailable")
            val telecomService = Class.forName("com.android.internal.telecom.ITelecomService\$Stub")
                .getMethod("asInterface", IBinder::class.java).invoke(null, telecomBinder)
                ?: error("telecom service unavailable")
            val emergency = Class.forName("com.android.internal.telecom.ITelecomService")
                .getMethod("isInEmergencyCall")
            fun safeCall() = manager.mode == AudioManager.MODE_IN_CALL && emergency.invoke(telecomService) == false
            stage = "check_call_mode"
            check(manager.mode == AudioManager.MODE_IN_CALL) { "regular cellular call unavailable" }
            stage = "check_call_safety"
            check(emergency.invoke(telecomService) == false) { "regular cellular call unavailable" }
            stage = "check_call_identity"
            if (!callIdentity.confirmsNewOffer(callId)) throw UnconfirmedCallIdentity()
            stage = "query_pstn_interception"
            val interceptable = AudioManager::class.java.getMethod("isPstnCallAudioInterceptable").invoke(manager) == true
            trace("route pstn token=$token offer=$offer sdk=${Build.VERSION.SDK_INT} interceptable=$interceptable " +
                "api=${if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) "AudioManager" else "Builder"}")
            stage = "pstn_unavailable"
            check(interceptable) { "cellular call audio unavailable on this device" }
            stage = "select telephony uplink"
            val outputs = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            val telephony = outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
            val rates = telephony?.sampleRates
            val rateSupported = rates != null && (rates.isEmpty() || rate in rates)
            // The mixer accepts 48 kHz even when the voice port advertises only narrowband rates.
            val musicKey = if (musicDevice) musicAttempts.candidate(callIdentity.retryKeyFor(callId)) else null
            val selection = when {
                rates == null -> "no_telephony_output"
                musicKey != null -> "music_candidate"
                !rateSupported -> "rate_not_advertised"
                else -> "eligible"
            }
            trace("route select token=$token offer=$offer requested_rate=$rate " +
                "output_types=${outputs.map { it.type }.distinct().sorted()} selected_type=${telephony?.type} " +
                "device_rates=${rates?.contentToString()} result=$selection")
            stage = selection
            checkNotNull(telephony) { "telephony output unavailable" }
            check(rateSupported || musicKey != null) { "telephony output does not support $rate" }
            fun format(mask: Int) = AudioFormat.Builder().setSampleRate(rate).setChannelMask(mask)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
            stage = "create downlink"
            val downlink = createDownlink(shellContext, manager, format(AudioFormat.CHANNEL_IN_MONO))
            record = downlink
            stage = "recheck_call_before_uplink"
            check(safeCall()) { "regular cellular call ended while opening endpoints" }
            stage = "validate endpoints"
            trace("route format token=$token offer=$offer record_state=${downlink.state} record_rate=${downlink.sampleRate} " +
                "record_mask=0x${downlink.channelConfiguration.toString(16)} record_encoding=${downlink.audioFormat} " +
                "record_buffer_frames=${downlink.bufferSizeInFrames}")
            check(downlink.state == AudioRecord.STATE_INITIALIZED && downlink.sampleRate == rate && downlink.channelCount == 1)
            fun prepare(music: Boolean) = openTrack(shellContext, manager, telephony, rate, music, token, offer) { stage = it }
            val candidate = musicKey?.let { key ->
                try {
                    prepare(true)
                } catch (e: Exception) {
                    callIdentity.withCurrentLease(callId, null) { musicAttempts.failed(key) }
                        ?: throw UnconfirmedCallIdentity()
                    trace("route music_failed token=$token offer=$offer reason=${callRouteFailure(stage, rate, e)} mono_supported=$rateSupported")
                    if (!rateSupported) throw e
                    if (!owner.isBinderAlive || !safeCall() || !callIdentity.confirmsOpen(callId)) throw UnconfirmedCallIdentity()
                    null
                }
            }
            if (samsungDevice && (!owner.isBinderAlive || !callIdentity.confirmsOpen(callId) ||
                    !runCatching { route.mayStart() }.getOrDefault(false))) throw UnconfirmedCallIdentity()
            val uplink = candidate ?: prepare(false)
            track = uplink
            val musicRoute = if (candidate != null) MusicRoute(checkNotNull(musicKey), telephony) else null
            stage = "attach endpoints"
            val pair = ParcelFileDescriptor.createSocketPair()
            sockets = pair
            val ownerDeath = IBinder.DeathRecipient {
                synchronized(this) {
                    session?.takeIf { it.socket === pair[0] }?.let { close(it, "owner_disconnected") }
                }
            }
            death = ownerDeath
            owner.linkToDeath(ownerDeath, 0)
            check(owner.isBinderAlive && safeCall())
            val telecomPid = ShellCallIdentity.recoveryTelecomPid()
            if (!callIdentity.confirmsOpen(callId)) throw UnconfirmedCallIdentity()
            // Samsung always opens the original mono track first, with its advertised rate check.
            val samsungTarget = if (samsungDevice) {
                MusicRoute(callIdentity.retryKeyFor(callId) ?: throw UnconfirmedCallIdentity(), telephony)
            } else null
            val localRecoveryScope = AtomicReference<CallOutputRecoveryScope?>()
            val journalOwner = Any()
            val handsetVolume = handsetVolumeAccess(manager)
            val lastSkipLog = AtomicReference<String?>(null)
            fun traceSkipOnce(reason: String) {
                if (lastSkipLog.getAndSet(reason) != reason) trace("$reason token=$token offer=$offer")
            }
            val endpoint = ShellCallEndpoint(callIdentity, callId, lifetime, ::ensureOutputWatchdog)
            val outputMute = LocalCallMute(
                elapsed = { System.nanoTime() / 1_000_000 },
                handsetRoute = { currentHandsetDevice(manager) != null },
                isMuted = { manager.isStreamMute(AudioManager.STREAM_VOICE_CALL) },
                setMuted = { setHandsetMute(manager, it) },
                trace = { trace("$it token=$token offer=$offer") },
                persist = { state ->
                    persistLocalMute(journalOwner, localRecoveryScope, callId, telecomPid, state, onSkip = ::traceSkipOnce)
                },
                renewRecoveryScope = {
                    val renewed = callRecoveryScope(callId, telecomPid)
                    if (renewed != null && journal?.persistFor(journalOwner, CallOutputJournal.State.RESTORE, renewed) == true) {
                        localRecoveryScope.set(renewed)
                        true
                    } else false
                },
                authorizeRestore = { confirmed ->
                    val current = session
                    if (current != null && current.callId != callId) null else
                        localRecoveryScope.get()?.let { restoreAuthorization(it, confirmed, manager) }
                            ?.takeIf { session === current }
                },
                dispatchAccess = {
                    if (runCatching { socketOpen(pair[0].fileDescriptor) }.getOrDefault(false) &&
                        !stopping && session?.endpoint === endpoint && endpoint.isLive()
                    ) callIdentity.muteAccess(callId) else CallMuteAccess.REVOKED
                },
                commitDispatch = { journal?.commitArm(journalOwner, it, recheck = samsungTarget != null) == true },
                cancelUndispatched = { journal?.abortArm(journalOwner) },
                handsetDevice = { currentHandsetDevice(manager) },
                describeNonHandset = {
                    "local_output skip_not_handset mode=${manager.mode} comm_device=${manager.communicationDevice?.type}"
                },
                readVolumeReduction = { device ->
                    val min = manager.getStreamMinVolume(AudioManager.STREAM_VOICE_CALL).coerceIn(0, 254)
                    handsetVolume.reduction(device, min).also { candidate ->
                        if (candidate == null) {
                            val cur = runCatching { manager.getStreamVolume(AudioManager.STREAM_VOICE_CALL) }.getOrNull()
                            val reason = if (cur != null && cur <= min) "volume_already_minimum" else "pinned_recovery_unavailable"
                            traceSkipOnce("local_output $reason device=$device index=$cur min=$min")
                        }
                    }
                },
                reduceVolume = handsetVolume::reduce,
                isVolumeReduced = handsetVolume::reduced,
                restoreVolume = handsetVolume::restore,
                persistVolume = { state, volume ->
                    persistLocalMute(journalOwner, localRecoveryScope, callId, telecomPid, state, volume, onSkip = ::traceSkipOnce)
                },
                renewVolumeScope = { volume ->
                    val renewed = callRecoveryScope(callId, telecomPid, volume)
                    if (renewed != null && journal?.persistFor(journalOwner, CallOutputJournal.State.RESTORE, renewed) == true) {
                        localRecoveryScope.set(renewed)
                        true
                    } else false
                },
            )
            val eligibility = if (musicDevice || samsungTarget != null) CallEligibility(SystemClock::elapsedRealtime) {
                session?.endpoint === endpoint && endpoint.isLive() && !stopping
            } else null
            val active = Session(token, offer, callId, owner, ownerDeath, pair[0], downlink, uplink, musicRoute,
                samsungTarget, endpoint, outputMute, eligibility)
            if (endpoint.runWhileAuthorized(startBefore = Long.MAX_VALUE) {
                lifetime.whileRunning { session = active } != null
            } != true) throw UnconfirmedCallIdentity()
            // close() owns these now, even if starting a worker throws.
            record = null
            track = null
            death = null
            ensureOutputWatchdog()
            status = "endpoints_ready_rate_$rate"
            if (eligibility != null) {
                Thread({
                    try {
                        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_FOREGROUND) }
                        while (eligibility.current()) {
                            // A Binder call may outlive its owner. Never accumulate blocked readers
                            // across redials or reuse the retired reader's answer.
                            if (eligibilityReads.tryAcquire()) {
                                try {
                                    if (!eligibility.poll(::safeCall)) break
                                } finally { eligibilityReads.release() }
                                eligibility.awaitNext()
                            } else SystemClock.sleep(10)
                        }
                    } catch (e: Exception) {
                        if (session === active) trace("eligibility failed token=$token offer=$offer error=${e.javaClass.simpleName}")
                    } finally {
                        eligibility.stop()
                        close(active, CALL_NO_LONGER_ELIGIBLE)
                    }
                }, "hypercar-call-eligibility").apply { isDaemon = true; start() }
            }
            val watchdog = Thread({
                var reason = CALL_NO_LONGER_ELIGIBLE
                try {
                    while (active.endpoint.isLive()) {
                        if (eligibility == null) {
                            if (!safeCall()) break
                        } else if (!eligibility.current()) {
                            trace("eligibility expired token=$token offer=$offer")
                            break
                        }
                        if (callIdentity.current(allowFallback = true) != callId) {
                            reason = "$IDENTITY_LOST${callIdentity.diagnosticStatus()}"
                            break
                        }
                        val delay = callIdentity.millisUntilRefresh()
                        SystemClock.sleep(if (eligibility == null) delay else minOf(delay, CallEligibility.POLL_MS))
                    }
                } catch (error: Exception) { reason = failureStatus("call_state", error) }
                finally { close(active, reason) }
            }, "hypercar-call-state")
            val transport = Thread({
                runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO) }
                var reason = "uplink_closed"
                try {
                    transfer(active, shellContext, rate, manager, route) {
                        val eligible = eligibility?.verify() ?: safeCall()
                        val authorized = callIdentity.matchesCached(callId)
                        if (!authorized) active.endReason.compareAndSet(null, "$IDENTITY_LOST${callIdentity.diagnosticStatus()}")
                        else if (!eligible) active.endReason.compareAndSet(null, CALL_NO_LONGER_ELIGIBLE)
                        authorized && eligible
                    }
                }
                catch (error: Exception) { reason = failureStatus("transfer", error) }
                finally { close(active, reason) }
            }, "hypercar-call-uplink")
            listOf(watchdog, transport).forEach { it.isDaemon = true; it.start() }
            Log.i("HyperCar", "CALL-AUDIO: shell endpoints ready rate=$rate")
            pair[1]
        } catch (error: Exception) {
            close(token, offer)
            death?.let { runCatching { owner.unlinkToDeath(it, 0) } }
            runCatching { record?.release() }
            runCatching { track?.release() }
            sockets?.forEach { runCatching { it.close() } }
            status = if (error is UnconfirmedCallIdentity) OPEN_IDENTITY_UNCONFIRMED
                else callRouteFailure(stage, rate, error)
            if (error !is UnconfirmedCallIdentity) {
                val cause = error.cause ?: error
                val platformFrame = cause.stackTrace.firstOrNull { it.className.startsWith("android.media.") }
                trace("route open_failed token=$token offer=$offer endpoint=$status " +
                    "platform=${platformFrame?.let { "${it.className}.${it.methodName}" } ?: "none"}")
                if (stage == "pstn_unavailable" || stage == "no_telephony_output" ||
                    stage == "rate_not_advertised" || stage.startsWith("create ") ||
                    stage == "validate endpoints" || stage == "prefer_telephony_uplink") {
                    routeManager?.let { traceInputRoutes(it, token, offer) }
                }
            }
            Log.i("HyperCar", "CALL-AUDIO: $status")
            null
        }
    }

    private fun socketOpen(fd: FileDescriptor): Boolean {
        val state = StructPollfd().apply { this.fd = fd; events = 0 }
        return Os.poll(arrayOf(state), 0) == 0 || (state.revents.toInt() and SOCKET_HANGUP) == 0
    }

    private fun releaseTrack(track: AudioTrack) {
        runCatching { track.pause() }
        runCatching { track.flush() }
        track.release()
    }

    // Only silence is written until both the single route and complete output list agree.
    // A failed eligibility/identity check must end this offer, never trigger another play().
    private fun startMusic(active: Session, music: MusicRoute, ready: () -> Boolean,
                           deadlineMs: Long = Long.MAX_VALUE): Boolean {
        val silence = ByteArray(active.withTrack { TelephonyMusic.primeBytes(it) } ?: return false)
        if (!callIdentity.confirmsStart(active.callId, authorize = { deadline ->
                active.withTrack(startBefore = deadline) { track ->
                    if (deadlineMs != Long.MAX_VALUE) check(SystemClock.elapsedRealtime() < deadlineMs)
                    track.play()
                    check(track.playState == AudioTrack.PLAYSTATE_PLAYING)
                } != null
            }, preflight = ready)) return false
        if (!ready()) return false
        val primed = active.withTrack { track ->
            if (deadlineMs != Long.MAX_VALUE) check(SystemClock.elapsedRealtime() < deadlineMs)
            track.write(silence, 0, silence.size, AudioTrack.WRITE_NON_BLOCKING)
        } ?: return false
        check(primed == silence.size)
        active.primedFrames = primed / TelephonyMusic.FRAME_BYTES
        val started = SystemClock.elapsedRealtime()
        val routeDeadline = minOf(started + 300L, deadlineMs)
        fun currentRoute() = active.withTrack { active.route(it, music) }
        var route = currentRoute() ?: return false
        while (route == TelephonyMusic.Route.PENDING && SystemClock.elapsedRealtime() < routeDeadline &&
            active.endpoint.isLive()) {
            SystemClock.sleep(10)
            route = currentRoute() ?: return false
        }
        trace("route music_start token=${active.token} offer=${active.offer} route=$route " +
            "primed_frames=${primed / TelephonyMusic.FRAME_BYTES} wait_ms=${SystemClock.elapsedRealtime() - started}")
        check(route == TelephonyMusic.Route.CONFIRMED)
        return ready()
    }

    private fun fallbackBeforeReady(active: Session, music: MusicRoute, context: Context, manager: AudioManager,
                                    rate: Int, ready: () -> Boolean): Boolean {
        return musicAttempts.replaceBeforeReady(music.key, active.endpoint, active.ownedTrack, ::releaseTrack,
            ready = { ready() && callIdentity.confirmsOpen(active.callId) }) {
            val phone = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
                it.type == AudioDeviceInfo.TYPE_TELEPHONY && it.id == music.device.id
            } ?: return@replaceBeforeReady null
            if (phone.sampleRates.let { it.isNotEmpty() && rate !in it }) return@replaceBeforeReady null
            openTrack(context, manager, phone, rate, false, active.token, active.offer) {}
        }
    }

    private fun startSamsung(active: Session, target: MusicRoute, context: Context, manager: AudioManager, rate: Int,
                             plan: SamsungUplink, bluetoothReady: () -> Boolean): SamsungUplink.Path? {
        fun current() = session === active && active.owner.isBinderAlive && plan.hasTime(SystemClock.elapsedRealtime()) &&
            active.endpoint.runWhileAuthorized { true } == true
        fun ready() = current() && bluetoothReady() && current()
        fun canReplace() = current() && callIdentity.confirmsOpen(active.callId) && ready()
        val prefix = "route samsung token=${active.token} offer=${active.offer} requested_rate=$rate"
        val path = plan.select(::current, canRetry = {
            musicAttempts.candidate(target.key) != null && ready()
        }) { step ->
            trace("$prefix step=$step remaining_ms=${plan.deadline - SystemClock.elapsedRealtime()}")
            if (step == SamsungUplink.Path.MONO) return@select startMono(active, rate, manager, ::ready, plan)
            val music = step == SamsungUplink.Path.MUSIC
            if (music && SystemClock.elapsedRealtime() >= plan.musicDeadline) {
                trace("$prefix music_skipped=reserve_mono_window")
                return@select UplinkStart.STOPPED
            }
            // Only a music track failure may fall back. Failed teardown, revoked ownership,
            // lost HFP admission or a changed telephony device must stop this offer.
            if (active.endpoint.runAudioWhileAuthorized {
                    active.ownedTrack.getAndSet(null)?.let(::releaseTrack)
                    true
                } != true) return@select UplinkStart.STOPPED
            if (!current()) return@select UplinkStart.STOPPED
            val phone = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
                it.type == AudioDeviceInfo.TYPE_TELEPHONY && it.id == target.device.id
            } ?: return@select UplinkStart.STOPPED
            if (phone.sampleRates.let { it.isNotEmpty() && rate !in it } || !canReplace()) return@select UplinkStart.STOPPED
            var musicFailed = false
            val installed = plan.openReplacement(step, active.endpoint, active.ownedTrack,
                SystemClock::elapsedRealtime, ::releaseTrack) {
                try {
                    openTrack(context, manager, phone, rate, music, active.token, active.offer) {}
                } catch (e: Exception) {
                    if (!music) throw e
                    trace("$prefix music_failed=${callRouteFailure("music_open", rate, e)}")
                    musicFailed = true
                    null
                }
            }
            if (musicFailed) return@select UplinkStart.MUSIC_FAILED
            // An unstarted candidate belongs to this endpoint even while these
            // checks block. Hangup can release it without touching a new offer.
            if (!installed || !canReplace()) return@select UplinkStart.STOPPED
            if (!music) return@select startMono(active, rate, manager, ::ready, plan)
            if (SystemClock.elapsedRealtime() >= plan.musicDeadline) return@select UplinkStart.MUSIC_FAILED
            try {
                if (startMusic(active, target, ::ready, plan.musicDeadline)) UplinkStart.CONFIRMED else UplinkStart.STOPPED
            } catch (e: Exception) {
                if (!current()) return@select UplinkStart.STOPPED
                trace("$prefix music_failed=${callRouteFailure("music_start", rate, e)}")
                UplinkStart.MUSIC_FAILED
            }
        }
        if (path == null) {
            val expired = SystemClock.elapsedRealtime() >= plan.deadline
            trace("$prefix stopped expired=$expired mono_retry_used=${plan.monoRetried}")
            if (active.endpoint.isLive()) {
                val fallback = when {
                    expired && plan.needsMonoFallback -> SAMSUNG_FALLBACK_TIMEOUT
                    expired -> SAMSUNG_START_BUDGET
                    else -> "samsung_route_unconfirmed"
                }
                recordDeniedLease(active, fallback)
                revoke(active, fallback)
            }
        } else trace("$prefix confirmed=$path")
        return path
    }

    private fun transfer(active: Session, context: Context, rate: Int, manager: AudioManager, route: ICallAudioRoute,
                         safeCall: () -> Boolean) {
        val fd = active.socket.fileDescriptor
        val input = DataInputStream(FileInputStream(fd))
        val socketState = arrayOf(StructPollfd().apply { this.fd = fd; events = 0 })
        fun transportOpen(): Boolean = Os.poll(socketState, 0) == 0 ||
            (socketState[0].revents.toInt() and SOCKET_HANGUP) == 0
        fun ownsEndpoint(): Boolean = active.endpoint.isLive() && safeCall() && transportOpen()
        // The independent worker can cover waiting for socket data. Each actual write,
        // mute receipt and startup acknowledgement below still needs a new safety read.
        fun mayRead() = active.eligibility?.let { it.current() && transportOpen() } ?: ownsEndpoint()
        // Rust sends this byte only after the active session accepts the call stream.
        check(input.read() == 1)
        val plan = active.samsungTarget?.let { target ->
            SamsungUplink(SystemClock.elapsedRealtime()) { musicAttempts.claimRecovery(target.key) }
        }
        active.samsungStartup = plan
        fun bluetoothReady(): Boolean {
            if (!ownsEndpoint()) return false
            return runCatching { route.mayStart() }.getOrDefault(false).also { allowed ->
                if (!allowed) active.endReason.compareAndSet(null, "phone_route_revoked")
            }
        }
        if (!callIdentity.confirmsAfterRouteCheck(active.callId, ::bluetoothReady, recheck = {
                plan == null || (bluetoothReady() && plan.hasTime(SystemClock.elapsedRealtime()))
            }) { deadline ->
                active.endpoint.runAudioWhileAuthorized(startBefore = deadline) { active.record.startRecording() } != null
            }) {
            return recordDeniedLease(active, OPEN_IDENTITY_UNCONFIRMED)
        }
        val music = if (plan != null) {
            val target = checkNotNull(active.samsungTarget)
            val path = startSamsung(active, target, context, manager, rate, plan, ::bluetoothReady) ?: return
            target.takeIf { path == SamsungUplink.Path.MUSIC }
        } else active.music?.takeIf { candidate ->
            try {
                if (!startMusic(active, candidate, ::bluetoothReady)) return recordDeniedLease(active, OPEN_IDENTITY_UNCONFIRMED)
                true
            } catch (e: Exception) {
                if (active.endpoint.runWhileAuthorized { true } != true) return
                trace("route music_fallback token=${active.token} offer=${active.offer} " +
                    "reason=${callRouteFailure("music_start", rate, e)}")
                if (!fallbackBeforeReady(active, candidate, context, manager, rate, ::bluetoothReady)) return
                false
            }
        }
        if (plan == null && music == null &&
            startMono(active, rate, manager, if (musicDevice) ::bluetoothReady else ::ownsEndpoint) != UplinkStart.CONFIRMED) return
        if (active.endpoint.runAudioWhileAuthorized {
                (music == null && plan == null) || active.record.recordingState == AudioRecord.RECORDSTATE_RECORDING
            } != true || (plan != null && active.endpoint.runWhileAuthorized { true } != true)) {
            if (plan != null) recordDeniedLease(active)
            return
        }
        Log.i("HyperCar", "CALL-AUDIO: shell uplink routed to telephony rate=$rate music=${music != null}")
        startDownlink(active, rate, fd, ::bluetoothReady, safeCall, plan)
        readUplink(active, rate, manager, fd, input, music, ::mayRead, ::ownsEndpoint)
    }

    private fun startMono(active: Session, rate: Int, manager: AudioManager, ownsEndpoint: () -> Boolean,
                          plan: SamsungUplink? = null): UplinkStart {
        val deadlineMs = plan?.deadline ?: Long.MAX_VALUE
        val prefillBeforePlay = shouldPrefillCallUplinkBeforePlay(Build.MANUFACTURER)
        val (startThresholdFrames, bufferFrames) = if (prefillBeforePlay) {
            active.withTrack { track ->
                runCatching { track.startThresholdInFrames }.getOrNull() to
                    runCatching { track.bufferSizeInFrames }.getOrNull()
            } ?: return UplinkStart.STOPPED
        } else null to null
        val silence = ByteArray(callUplinkPrimeFrames(rate, startThresholdFrames, bufferFrames) * 2)
        var primedBeforePlay = 0
        // Opening the recorder can consume the proof's lifetime. Confirm again before playing into the call.
        if (!callIdentity.confirmsStart(active.callId, authorize = { deadline ->
                if (prefillBeforePlay) {
                    // A streaming track may delay starting until the buffer reaches its start threshold.
                    primedBeforePlay = active.withTrack(startBefore = minOf(deadline, deadlineMs)) { track ->
                        track.write(silence, 0, silence.size, AudioTrack.WRITE_NON_BLOCKING)
                    } ?: return@confirmsStart false
                    if (primedBeforePlay < 0) {
                        active.endReason.compareAndSet(null, "uplink_prime_failed_$primedBeforePlay")
                        trace("route prefill_failed token=${active.token} offer=${active.offer} requested_rate=$rate " +
                            "write_result=$primedBeforePlay expected_bytes=${silence.size} " +
                            "start_threshold_frames=$startThresholdFrames buffer_frames=$bufferFrames")
                        error("telephony uplink prime failed: $primedBeforePlay")
                    }
                }
                active.withTrack(startBefore = minOf(deadline, deadlineMs)) { track ->
                    track.play()
                    check(active.record.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                    check(track.playState == AudioTrack.PLAYSTATE_PLAYING)
                } != null
            }, preflight = ownsEndpoint)) {
            recordDeniedLease(active, plan?.startupDenial ?: OPEN_IDENTITY_UNCONFIRMED)
            return UplinkStart.STOPPED
        }
        if (!ownsEndpoint()) return UplinkStart.STOPPED
        val afterPlay = writeUplinkPrimeTail(silence.size, primedBeforePlay) { offset, remaining ->
            active.withTrack { track ->
                track.write(silence, offset, remaining, AudioTrack.WRITE_NON_BLOCKING)
            }
        } ?: run { recordDeniedLease(active); return UplinkStart.STOPPED }
        val primed = primedBeforePlay + afterPlay.coerceAtLeast(0)
        active.primedFrames = primed / 2
        val routeStarted = SystemClock.elapsedRealtime()
        val samsung = active.samsungTarget
        var routedType: Int? = null
        var monoResult: UplinkStart? = null
        while (true) {
            if (active.withTrack { track ->
                    val primary = track.routedDevice
                    routedType = primary?.type
                    if (samsung != null) {
                        val all = runCatching { TelephonyMusic.outputs(track) }.getOrNull()
                        monoResult = SamsungUplink.monoResult(TelephonyMusic.route(primary, all, samsung.device.id),
                            routedType, all?.size, track.playState == AudioTrack.PLAYSTATE_PLAYING,
                            primed == silence.size, SystemClock.elapsedRealtime() - routeStarted)
                    }
                    true
                } != true) return UplinkStart.STOPPED
            if (samsung != null) {
                if (monoResult != null) break
                // Leave a truncated poll to the shared startup deadline, not the
                // unsupported-route path that would advance the phone rate.
                val now = SystemClock.elapsedRealtime()
                if (now >= deadlineMs) {
                    trace("route start token=${active.token} offer=${active.offer} requested_rate=$rate routed_type=$routedType " +
                        "primed_bytes=$primed expected_bytes=${silence.size} wait_ms=${now - routeStarted} truncated=true")
                    return UplinkStart.STOPPED
                }
            } else if (confirmedCallUplink(routedType) || SystemClock.elapsedRealtime() >= routeStarted + 300L) break
            SystemClock.sleep(10)
        }
        val waitMs = SystemClock.elapsedRealtime() - routeStarted
        val confirmed = if (samsung == null) confirmedCallUplink(routedType) else monoResult == UplinkStart.CONFIRMED
        val empty = monoResult == UplinkStart.EMPTY
        val prefillTrace = if (prefillBeforePlay) {
            val playbackHead = active.withTrack { runCatching { it.playbackHeadPosition.toUInt() } }
                ?.getOrNull()
            " start_threshold_frames=$startThresholdFrames buffer_frames=$bufferFrames playback_head_frames=$playbackHead"
        } else ""
        // Retire before the optional system query so diagnostics cannot hold the call bridge open.
        if (!confirmed && !empty) revoke(active, "uplink_route_rejected_type_$routedType")
        val routeDetails = when {
            confirmed -> ""
            empty -> " routed_types=[]"
            else -> active.retiredRouteDetails()
        }
        trace("route start token=${active.token} offer=${active.offer} requested_rate=$rate routed_type=$routedType " +
            "primed_bytes=$primed expected_bytes=${silence.size} wait_ms=$waitMs prefill_before_play=$prefillBeforePlay " +
            "prefill_bytes=$primedBeforePlay after_play_result=$afterPlay primed_frames=${primed / 2}$prefillTrace$routeDetails")
        if (empty) return UplinkStart.EMPTY
        if (!confirmed) {
            traceInputRoutes(manager, active.token, active.offer)
            Log.w("HyperCar", "CALL-AUDIO: shell uplink route rejected actualType=$routedType rate=$rate")
            error("telephony uplink route unavailable")
        }
        return UplinkStart.CONFIRMED
    }

    private fun startDownlink(active: Session, rate: Int, fd: FileDescriptor,
                              bluetoothReady: () -> Boolean, safeCall: () -> Boolean, plan: SamsungUplink?) {
        fun recheckRoute(): Boolean {
            val samsung = active.samsungTarget ?: return true
            val verified = active.withTrack(startBefore = Long.MAX_VALUE) { track ->
                runCatching {
                    active.route(track, samsung) == TelephonyMusic.Route.CONFIRMED
                }.getOrDefault(false)
            } ?: return false
            // Both Telecom and the track's route query can block. Check SCO last,
            // outside the audio lock, even when the old route has just disappeared.
            if (!bluetoothReady()) return false
            if (verified) return true
            val reason = if (plan?.monoRetried == true) "samsung_mono_retry_route_lost" else SAMSUNG_ROUTE_LOST_BEFORE_READY
            active.endpoint.runWhileAuthorized {
                musicAttempts.failed(samsung.key)
                active.endReason.compareAndSet(null, reason)
            }
            trace("route samsung_unconfirmed_before_ready token=${active.token} offer=${active.offer} reason=$reason")
            return false
        }
        Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO) }
            var reason = "downlink_call_no_longer_eligible"
            try {
                runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO) }
                val writable = arrayOf(StructPollfd().apply { this.fd = fd; events = OsConstants.POLLOUT.toShort() })
                val frames = if (rate >= 44100) 352 else rate / 50
                val buffer = ByteArray(rate * 160 / 1000 * 2)
                var ready = false
                while (active.endpoint.isLive()) {
                    val count = readCallDownlink(ready, rate, frames * 2, buffer.size, System::nanoTime) { offset, size, mode ->
                        active.record.read(buffer, offset, size, mode)
                    }
                    if (count <= 0 || count % 2 != 0) {
                        reason = "downlink_read_$count"
                        break
                    }
                    if (!ready) {
                        // A partial startup write never carries the trailing READY byte.
                        val startup = ByteBuffer.allocate(count + 3).putShort(count.toShort())
                            .put(buffer, 0, count).put(1).array()
                        if (!callIdentity.confirmsAfterRouteCheck(active.callId, bluetoothReady, ::recheckRoute) { deadline ->
                                active.endpoint.writeFirstFrame(deadline) {
                                    val sent = socketOpen(fd) && Os.sendto(fd, startup, 0, startup.size,
                                        MSG_DONTWAIT or MSG_NOSIGNAL, null, 0) == startup.size
                                    if (sent) active.samsungStartup = null
                                    sent
                                }
                            }) {
                            reason = OPEN_IDENTITY_UNCONFIRMED
                            if (plan != null) recordDeniedLease(active, plan.startupDenial)
                            break
                        }
                        ready = true
                        continue
                    }
                    if (!sendDownlink(active, fd, writable, buffer, count, safeCall)) break
                }
            } catch (error: Exception) {
                reason = failureStatus("downlink", error)
            } finally { close(active, reason) }
        }, "hypercar-call-downlink").apply { isDaemon = true; start() }
    }

    private fun readUplink(active: Session, rate: Int, manager: AudioManager, fd: FileDescriptor, input: DataInputStream,
                           music: MusicRoute?, mayRead: () -> Boolean, ownsEndpoint: () -> Boolean) {
        val buffer = ByteArray(0x7ffe)
        val converter = music?.let { CallMusicPcm(rate) }
        val output = converter?.let { ByteArray(it.capacity(buffer.size)) } ?: buffer
        val samsung = active.samsungTarget
        val monoBudget = if (samsung != null && music == null) SamsungMonoWriteBudget(SystemClock::elapsedRealtime) else null
        val progress = if (samsung != null) {
            fun head() = active.withTrack { runCatching { it.playbackHeadPosition } }?.getOrNull()
            CallUplinkProgress(
                frameBytes = if (music == null) 2 else TelephonyMusic.FRAME_BYTES,
                initialHead = head(), primedFrames = active.primedFrames, readHead = ::head,
                log = { message ->
                    if (session === active && active.endpoint.isLive()) {
                        trace("route samsung_progress token=${active.token} offer=${active.offer} music=${music != null} " +
                            "track_rate=${if (music == null) rate else TelephonyMusic.RATE} $message")
                    }
                },
            )
        } else null
        fun failMusic(reason: String) {
            // After READY the socket can contain receipts and partially written PCM.
            // Retire the entire offer. The existing bounded retry uses a fresh mono
            // endpoint and rechecks HFP, Telecom and media ownership from scratch.
            if (music == null || active.endpoint.runWhileAuthorized { musicAttempts.failed(music.key) } == null) return
            revoke(active, reason)
            trace("route music_retired token=${active.token} offer=${active.offer} reason=$reason retry=mono")
        }
        fun failBlockedMono() {
            // A compatibility receipt may follow this exact packet. Retire the
            // offer instead of accepting the receipt after dropping its PCM.
            if (session !== active || !active.endpoint.isLive()) return
            val reason = "samsung_mono_write_timeout"
            recordDeniedLease(active, reason)
            revoke(active, reason)
            trace("route samsung_retired token=${active.token} offer=${active.offer} reason=${active.endReason.get()}")
        }
        fun routeReady(): Boolean {
            val target = music ?: samsung ?: return true
            val verified = active.withTrack { runCatching { active.route(it, target) } } ?: run {
                if (samsung != null) recordDeniedLease(active)
                return false
            }
            if (verified.getOrNull() == TelephonyMusic.Route.CONFIRMED) return true
            val reason = verified.getOrNull() ?: "unknown"
            if (music != null) failMusic("music_route_lost_$reason") else {
                revoke(active, "samsung_mono_route_lost_$reason")
                trace("route samsung_lost token=${active.token} offer=${active.offer} route=$reason")
            }
            return false
        }
        val readable = arrayOf(StructPollfd().apply { this.fd = fd; events = OsConstants.POLLIN.toShort() })
        while (mayRead()) {
            if (Os.poll(readable, 100) == 0) {
                progress?.idle(SystemClock.elapsedRealtime())
                continue
            }
            if (!mayRead()) return
            val count = try { input.readUnsignedShort() } catch (_: EOFException) { return }
            if (count == STARTED_FRAME) {
                if (!ownsEndpoint() || !routeReady() || !active.endpoint.acknowledgeStart()) return recordDeniedLease(active)
                continue
            }
            if (count == OUTPUT_RECEIPT_FRAME) {
                val validUntil = input.readLong()
                if (ownsEndpoint() && session === active) {
                    if (!routeReady()) return
                    // A live identity may be refreshing. The worker still requires
                    // a fully verified lease before dispatching any volume change.
                    val received = active.endpoint.receiveReceipt(requireStart = samsung != null) {
                        active.outputMute.receiveReceipt(validUntil)
                    }
                    // A receipt before STARTED is simply ignored. A lease lost
                    // during the route check instead retires the whole offer.
                    if (!received && samsung != null) {
                        recordDeniedLease(active)
                        if (active.endReason.get() != null || !active.endpoint.isLive()) return
                    }
                }
                continue
            }
            check(count in 2..buffer.size && count % 2 == 0) { "invalid call microphone frame" }
            input.readFully(buffer, 0, count)
            // POLLHUP is reported even if the retired peer left unread PCM in the socket.
            if (!mayRead()) return
            var offset = 0
            val bytes = converter?.convert(buffer, count, output, manager.isMicrophoneMute) ?: count
            var stalledSince = 0L
            monoBudget?.beginFrame()
            while (offset < bytes) {
                if (monoBudget?.expired() == true) return failBlockedMono()
                if (music == null && samsung == null) {
                    if (manager.isMicrophoneMute) break
                    var routedType: Int? = null
                    if (active.withTrack { routedType = it.routedDevice?.type } == null) return
                    if (!confirmedCallUplink(routedType)) {
                        revoke(active, "uplink_route_lost_type_$routedType")
                        trace("route lost token=${active.token} offer=${active.offer} requested_rate=$rate routed_type=$routedType" +
                            active.retiredRouteDetails())
                        traceInputRoutes(manager, active.token, active.offer)
                        return
                    }
                }
                if (!ownsEndpoint()) return
                if (music != null || samsung != null) {
                    if (!routeReady()) return
                    val muted = manager.isMicrophoneMute
                    // Eligibility, routing and microphone IPC can span the deadline.
                    if (monoBudget?.expired() == true) return failBlockedMono()
                    if (muted) {
                        converter?.reset()
                        break
                    }
                    if (music != null && stalledSince != 0L && SystemClock.elapsedRealtime() - stalledSince >= 100) {
                        failMusic("music_write_timeout")
                        return
                    }
                }
                val written = try {
                    active.withTrack { track ->
                        track.write(output, offset, bytes - offset, AudioTrack.WRITE_NON_BLOCKING)
                    }
                } catch (e: Exception) {
                    if (music != null) failMusic("music_write_failed")
                    throw e
                } ?: return recordDeniedLease(active)
                if (music != null && (written < 0 || written % TelephonyMusic.FRAME_BYTES != 0)) {
                    failMusic("music_write_invalid_$written")
                    return
                }
                check(written >= 0) { "call track write=$written" }
                // Start the deadline before telemetry. A final successful write
                // that returned too late cannot authorize a following receipt.
                val retryDelay = if (monoBudget != null) {
                    monoBudget.afterWrite(written) ?: return failBlockedMono()
                } else 5L
                progress?.record(written, SystemClock.elapsedRealtime())
                if (written == 0) {
                    if (music != null && stalledSince == 0L) stalledSince = SystemClock.elapsedRealtime()
                    SystemClock.sleep(retryDelay)
                } else stalledSince = 0L
                offset += written
            }
        }
    }

    private fun recordDeniedLease(active: Session, fallback: String? = null) {
        val reason = active.endpoint.denialReason(fallback)
        if (reason != null) active.endReason.compareAndSet(null, reason)
    }

    private fun sendDownlink(active: Session, fd: FileDescriptor, writable: Array<StructPollfd>,
                             bytes: ByteArray, count: Int, safeCall: () -> Boolean): Boolean {
        var offset = 0
        while (offset < count) {
            if (!active.endpoint.isLive() || !safeCall()) return false
            val sent = active.endpoint.runWhileAuthorized {
                try {
                    Os.sendto(fd, bytes, offset, count - offset,
                        MSG_DONTWAIT or MSG_NOSIGNAL, null, 0)
                } catch (error: ErrnoException) {
                    if (error.errno != OsConstants.EAGAIN) throw error
                    0
                }
            } ?: run {
                recordDeniedLease(active)
                return false
            }
            if (sent == 0 && Os.poll(writable, 50) > 0 &&
                (writable[0].revents.toInt() and SOCKET_HANGUP) != 0
            ) return false
            offset += sent
        }
        return true
    }

    fun revoke(callId: String) {
        val active = session?.takeIf { it.callId == callId } ?: return
        revoke(active, "$IDENTITY_REVOKED${callIdentity.diagnosticStatus()}")
    }

    fun revokeOffer(token: Long, offer: Long) {
        val active = session?.takeIf { it.token == token && it.offer == offer } ?: return
        revoke(active, CONTROLLER_REVOKED)
    }

    private fun revoke(active: Session, reason: String) {
        active.endReason.compareAndSet(null, reason)
        active.eligibility?.stop()
        active.endpoint.retire {
            runCatching { Os.shutdown(active.socket.fileDescriptor, OsConstants.SHUT_RDWR) }
        }
    }

    @Synchronized
    fun close(token: Long, offer: Long) {
        session?.takeIf { it.token == token && it.offer == offer }?.let { close(it, "controller_closed") }
    }

    @Synchronized
    private fun close(active: Session, reason: String) {
        if (session !== active) return
        // A platform exception or socket close can win the race with the
        // identity watchdog. Preserve an explicit controller/route decision.
        if (active.samsungTarget != null && active.endReason.get() == null) recordDeniedLease(active)
        active.eligibility?.stop()
        active.endpoint.retire {
            runCatching { Os.shutdown(active.socket.fileDescriptor, OsConstants.SHUT_RDWR) }
        }
        status = active.outcome(active.endReason.get() ?: reason)
        val outcome = "identity=${callIdentity.diagnosticStatus()} endpoint=$status"
        synchronized(closedOffers) {
            if (closedOffers.size == 8) closedOffers.removeFirst()
            closedOffers.addLast(ClosedOffer(active.token, active.offer, outcome))
        }
        Log.i("HyperCar", "CALL-AUDIO: shell endpoints stopping token=${active.token} offer=${active.offer} $outcome")
        session = null
        runCatching { active.socket.close() }
        // Stop any MEDIA output before a potentially blocking recorder shutdown.
        if (active.music != null || active.samsungTarget != null) active.detachTrack()?.let { runCatching { releaseTrack(it) } }
        runCatching { active.record.stop() }
        active.detachTrack()?.let { runCatching { releaseTrack(it) } }
        runCatching { active.record.release() }
        runCatching { active.owner.unlinkToDeath(active.death, 0) }
    }

    private fun failureStatus(stage: String, error: Exception) =
        "${stage}_failed_${(error.cause ?: error).javaClass.simpleName}"

    companion object {
        // Linux send flags that Android's public OsConstants does not expose.
        private const val MSG_DONTWAIT = 0x40
        private const val MSG_NOSIGNAL = 0x4000
        private const val OUTPUT_RECEIPT_FRAME = 0x8000
        private const val STARTED_FRAME = 0x8001
        private val SOCKET_HANGUP = OsConstants.POLLHUP or OsConstants.POLLERR or OsConstants.POLLNVAL
        const val OPEN_IDENTITY_UNCONFIRMED = "open_identity_unconfirmed"
        const val SAMSUNG_ROUTE_LOST_BEFORE_READY = "samsung_route_lost_before_ready"
        const val SAMSUNG_START_BUDGET = "samsung_start_budget"
        const val SAMSUNG_FALLBACK_TIMEOUT = "samsung_fallback_timeout"
        const val IDENTITY_REVOKED = "identity_revoked_"
        const val IDENTITY_LOST = "identity_lost_"
        const val CONTROLLER_REVOKED = "controller_revoked"
        const val CALL_NO_LONGER_ELIGIBLE = "call_no_longer_eligible"
    }
}
