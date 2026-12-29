package io.github.hypercar.iap2

import io.github.hypercar.headunit.HeadUnitProfiles
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Record only service categories. An ACTION_UUID broadcast may itself reflect Android's cache. */
internal fun bmwUuidSummary(uuids: List<UUID>?): String {
    if (uuids == null) return "uuid_count=unknown services=unknown"
    val services = uuids.mapNotNull {
        when (it) {
            Iap2Bluetooth.ACCESSORY_IAP2_UUID -> "caff"
            Iap2Bluetooth.IPHONE_IAP2_UUID -> "cafe"
            CarPlayBluetoothMarker.Service.PHONE.uuid -> "phone"
            CarPlayBluetoothMarker.Service.DISCOVERY.uuid -> "discovery"
            else -> when (it.toString().removeSuffix("-0000-1000-8000-00805f9b34fb")) {
                "0000111e", "0000111f" -> "hfp"
                "0000110a", "0000110b", "0000110d" -> "a2dp"
                else -> null
            }
        }
    }.distinct()
    return "uuid_count=${uuids.size} services=$services"
}

/**
 * ACTION_UUID has no request ID. The receiver only wakes the IO worker. A positive
 * result requires the target's current cache, and a late negative must not consume
 * the first-pair confirmation window. Paired reconnect also requires a positive
 * report from this query and does not retain it across negative notifications.
 */
internal class Id85UuidQuery(
    val round: Int,
    val mode: Mode = Mode.FIRST_PAIR,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    enum class Mode { FIRST_PAIR, ONLINE, OFFLINE }
    val requireReport get() = mode != Mode.FIRST_PAIR
    private data class Notification(val uuids: List<UUID>?, val elapsed: Long)
    private val pending = ArrayBlockingQueue<Notification>(1)
    private var started: Long? = null
    val armed: Boolean @Synchronized get() = started != null
    @Volatile var invalidated = false
        private set
    @Volatile var confirmed = false
        private set
    @Volatile private var closed = false
    @Volatile private var sawCaff = false
    var cacheRechecks = 0
        private set
    var lastUuids: List<UUID>? = null
        private set
    var responseMs: Long? = null
        private set
    var notifications = 0
        private set

    @Synchronized fun arm(): Boolean {
        if (closed || started != null) return false
        started = nowMs()
        return true
    }

    @Synchronized fun report(uuids: List<UUID>?) {
        val start = started ?: return
        if (closed) return
        val caff = uuids?.contains(Iap2Bluetooth.ACCESSORY_IAP2_UUID) == true
        if (requireReport || caff) sawCaff = caff
        pending.clear()
        pending.offer(Notification(uuids, nowMs() - start))
    }

    // Audio can come back even after the UUID receiver closed, while a socket
    // is being prepared. Invalidate only this result, never an admitted dial.
    @Synchronized fun classicResumed() {
        if (mode == Mode.OFFLINE) invalidate()
    }

    @Synchronized fun invalidate() {
        invalidated = true
        close()
    }

    @Synchronized fun close() {
        if (closed) return
        closed = true
        pending.clear()
        pending.offer(Notification(null, 0))
    }

    fun await(timeoutMs: Long, current: () -> Boolean, cached: () -> Boolean): String {
        val deadline = (started ?: return "not-started") + timeoutMs
        var result = "timeout"
        var retryMs = 50L
        while (!closed && current()) {
            val remaining = deadline - nowMs()
            // A single ACTION_UUID may precede the cache write. Wait interruptibly
            // for either another broadcast or a cache check, never restart SDP.
            val waitMs = if (sawCaff) minOf(remaining, retryMs) else remaining
            val event = when {
                waitMs > 0 -> pending.poll(waitMs, TimeUnit.MILLISECONDS)
                requireReport -> pending.poll()
                else -> null
            }
            if (closed || !current()) return "cancelled"
            if (event != null) {
                if (requireReport && event.elapsed !in 0..timeoutMs) return "timeout"
                notifications++
                lastUuids = event.uuids
                responseMs = event.elapsed
            } else if (sawCaff) {
                cacheRechecks++
                retryMs = minOf(250L, retryMs * 2)
            }
            // Neither a pre-fetch cache hit nor a cache update without this
            // target's post-arm CAFF report establishes a reachable service.
            val present = (!requireReport || lastUuids?.contains(Iap2Bluetooth.ACCESSORY_IAP2_UUID) == true) && cached()
            if (closed || !current()) return "cancelled"
            // A newer report can arrive during the cache IPC. Read after the
            // entire clear/offer pair, never in the middle of replacing it.
            if (requireReport) {
                val stable = synchronized(this) {
                    val latest = !closed && pending.isEmpty()
                    if (latest && present) {
                        confirmed = true
                        close()
                    }
                    latest
                }
                if (!stable) continue
            }
            if (present) return "present"
            if (event == null) {
                if (waitMs < remaining) continue
                return result
            }
            result = when {
                sawCaff -> "unconfirmed"
                event.uuids == null -> "unknown"
                else -> "absent"
            }
            if (round == 1 && result == "absent" && event.elapsed in 0..BmwCaffProbe.QUICK_ABSENT_MS)
                return result
        }
        return "cancelled"
    }
}

/** One opportunity per connection attempt, even when the ordinary profiles reconnect. */
internal class BmwCaffProbe(
    val attempt: Long,
    val inboundGraceMs: Long = NORMAL_GRACE_MS,
    val id85FirstPair: Boolean = false,
    val id85Reconnect: Boolean = false,
) {
    val id85Dial get() = id85FirstPair || id85Reconnect

    companion object {
        const val NORMAL_GRACE_MS = 3_000L
        const val CTRL_GRACE_MS = 15_000L
        const val DEFAULT_SDP_MS = 2_500L
        private const val ID6_SDP_MS = 7_000L
        const val QUICK_ABSENT_MS = 100L
        const val CONFIRM_DELAY_MS = 1_000L

        fun isId85FirstPair(profile: String, compatibility: Boolean, paired: Boolean, credential: Boolean) =
            profile == HeadUnitProfiles.BMW_ID85.id && !compatibility && !paired && !credential

        fun isPairedMgu(profile: String, compatibility: Boolean, paired: Boolean) =
            profile == HeadUnitProfiles.BMW_ID85.id && !compatibility && paired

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
    @Volatile var dialTimedOut = false
        private set
    private var closePending: (() -> Unit)? = null
    private var advertised = false
    private enum class Dial { READY, CONNECTING, VERIFYING, CONNECTED }
    private var dial = Dial.READY
    private var uuidQuery: Id85UuidQuery? = null
    private var offlineCtrl: OfflineCtrl? = null
    private var offlineReady = false
    private var onlineReady = false
    private var offlineQueried = false
    private var onlineQueried = false
    private enum class LocalSdp { NOT_REQUESTED, PENDING, CLAIMED }
    private var localSdp = LocalSdp.NOT_REQUESTED
    private var queryInProgress = false
    private var hfpOnline = false
    private var a2dpOnline = false
    private var nextOnlineCheck = 0L
    private var reconnectBlock: String? = null
    private var nextOfflineCheck = 0L
    private var ctrlReadyLast = false
    private var ordinarySince = 0L

    enum class Decision { WAIT, ENTER_CTRL_GRACE, CHECK_ONLINE, DIAL }

    data class OfflineCtrl(val peer: String, val ssid: String, val network: Long, val listener: Long,
                           val proof: Long, val acceptGeneration: Long)

    // current is safe under the Bluetooth admission lock. verify can do disk and network IO.
    class ReconnectCheck(val current: () -> Boolean, val verify: () -> Boolean, val offlineDue: Boolean,
                         private val ctrlReceiving: () -> Boolean) {
        // Selection and network checks can overlap an accept. Sample both
        // receivers again afterwards, including an invite that just finished decoding.
        fun mayStart(inboundPending: () -> Boolean, waiting: () -> Boolean) =
            !inboundPending() && !ctrlReceiving() && waiting() && !ctrlReceiving() && !inboundPending()
    }

    /** Separate from ctrlReadySince: a listener replacement must restart the offline
     * window without lengthening the existing grace for an online classic profile. */
    @Synchronized fun offlineDue(ctrl: OfflineCtrl?, now: Long): Boolean {
        if (!id85Reconnect || id85FirstPair || finished || attempted || offlineQueried || queryInProgress) return false
        if (offlineCtrl != ctrl) {
            offlineCtrl = ctrl
            nextOfflineCheck = now + CTRL_GRACE_MS
            reconnectBlock = null
        }
        offlineReady = ctrl != null && now >= nextOfflineCheck
        // Don't repeat file / Bluetooth proxy checks at the 300 ms poll rate
        // when a profile is transitioning or a route cannot be confirmed.
        if (offlineReady) nextOfflineCheck = now + NORMAL_GRACE_MS
        return offlineReady
    }

    @Synchronized fun noteReconnectBlock(reason: String): Boolean {
        if (reconnectBlock == reason) return false
        reconnectBlock = reason
        return true
    }

    @Synchronized fun startOfflineQuery(audio: Pair<Boolean, Boolean>?): Id85UuidQuery? {
        if (!offlineReady || finished || attempted || offlineQueried || queryInProgress ||
            audio == null || audio.first || audio.second) return null
        return beginReconnectQuery(Id85UuidQuery(1, Id85UuidQuery.Mode.OFFLINE), audio)
    }

    @Synchronized fun startOnlineQuery(audio: Pair<Boolean, Boolean>?,
                                       nowMs: () -> Long = { System.nanoTime() / 1_000_000L }): Id85UuidQuery? {
        if (!onlineReady || finished || attempted || onlineQueried || queryInProgress ||
            audio == null || !audio.first && !audio.second) return null
        return beginReconnectQuery(Id85UuidQuery(1, Id85UuidQuery.Mode.ONLINE, nowMs), audio)
    }

    private fun beginReconnectQuery(query: Id85UuidQuery, audio: Pair<Boolean, Boolean>): Id85UuidQuery {
        if (localSdp == LocalSdp.NOT_REQUESTED) localSdp = LocalSdp.PENDING
        uuidQuery = query
        queryInProgress = true
        hfpOnline = audio.first
        a2dpOnline = audio.second
        return query
    }

    // Shared across both audio states. Even a failed local registration must
    // not cause repeated SDP changes or spend a remote query / RFCOMM dial.
    @Synchronized fun claimLocalSdp(query: Id85UuidQuery): Boolean {
        if (!id85Reconnect || id85FirstPair || finished || attempted || localSdp != LocalSdp.PENDING ||
            !queryInProgress || uuidQuery !== query || !query.requireReport || query.armed || query.invalidated)
            return false
        localSdp = LocalSdp.CLAIMED
        return true
    }

    /** A queued accept is still inbound even if the classic audio state has
     * changed. Keep the target generation that opened the temporary listener. */
    @Synchronized fun stagedArrival(accept: RfcommStamp, selection: RfcommCarSelection?,
                                    target: String, peer: String?, admitted: RfcommStamp? = null): RfcommStamp? {
        if (localSdp != LocalSdp.CLAIMED || !queryInProgress || finished || attempted ||
            accept.attempt != attempt || !target.equals(peer, true)) return null
        if (admitted?.attempt == attempt && admitted.carSelection == selection?.generation) return null
        return accept.copy(carSelection = selection?.generation)
    }

    @Synchronized fun classicResumed(): Boolean {
        val query = uuidQuery ?: return false
        if (query.mode != Id85UuidQuery.Mode.OFFLINE || attempted || finished || query.invalidated) return false
        query.classicResumed()
        return true
    }

    // One online profile is sufficient. Losing both invalidates this SDP
    // even if the target comes back before the next Android proxy read.
    @Synchronized fun classicChanged(hfp: Boolean, connected: Boolean): Boolean {
        val query = uuidQuery ?: return false
        if (attempted || finished || query.invalidated) return false
        if (query.mode == Id85UuidQuery.Mode.OFFLINE) return connected && classicResumed()
        if (query.mode != Id85UuidQuery.Mode.ONLINE) return false
        if (hfp) hfpOnline = connected else a2dpOnline = connected
        if (hfpOnline || a2dpOnline) return false
        query.invalidate()
        return true
    }

    @Synchronized fun finishReconnectQuery(query: Id85UuidQuery) {
        if (uuidQuery !== query || !query.requireReport) return
        query.close()
        queryInProgress = false
        // Registration can be preempted before fetchUuidsWithSdp. Retain the
        // original listener deadline and throttle, but don't spend an unsent SDP.
        if (!query.armed) uuidQuery = null
        else if (query.mode == Id85UuidQuery.Mode.ONLINE) onlineQueried = true
        else offlineQueried = true
    }

    @Synchronized fun reconnectQueriesExhausted() = onlineQueried && offlineQueried

    /** The two SDP modes have independent evidence and one shared RFCOMM reservation. */
    @Synchronized fun claimReconnectDial(query: Id85UuidQuery, result: String, audio: Pair<Boolean, Boolean>?,
                                         current: () -> Boolean = { true }): Boolean {
        if (uuidQuery !== query || !query.confirmed || finished || attempted ||
            result != "present" || audio == null ||
            (audio.first || audio.second) != (query.mode == Id85UuidQuery.Mode.ONLINE) ||
            !current() || finished || query.invalidated) return false
        attempted = true
        return recordSdp(true)
    }

    @Synchronized fun newUuidQuery(): Id85UuidQuery? {
        if (!id85FirstPair || !attempted || finished || advertised) return null
        val previous = uuidQuery
        if (previous?.round == 2) return null
        previous?.close()
        return Id85UuidQuery((previous?.round ?: 0) + 1).also { uuidQuery = it }
    }

    // Cancellation wakes both the ordinary SDP wait and the first-pair delay.
    @Volatile internal var sdpDone = CountDownLatch(1)
        private set

    @Synchronized private fun beginConfirmation(): CountDownLatch? {
        if (finished) return null
        return CountDownLatch(1).also { sdpDone = it }
    }

    internal data class Service(val result: String, val source: String)

    internal fun resolveService(
        id6: Boolean,
        compatibility: Boolean,
        current: () -> Boolean,
        cached: () -> Boolean,
        nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
        confirmOnline: () -> Boolean = { true },
        onQuickAbsent: (Long) -> Unit = {},
        waitForConfirmation: (CountDownLatch, Long) -> Boolean = { latch, delay ->
            try {
                !latch.await(delay, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        },
        fetch: (Long) -> String,
    ): Service {
        val id6Fallback = id6 && !compatibility
        fun active() = !finished && current()
        if (!active()) return Service("cancelled", "none")
        if (!compatibility && cached()) {
            return Service(if (active()) "present" else "cancelled", "uuid-cache")
        }
        if (id85Dial && !active()) return Service("cancelled", "none")
        val canConfirm = id85FirstPair && !id6 && !compatibility
        val started = if (canConfirm) nowMs() else 0L
        val result = fetch(if (id6Fallback) ID6_SDP_MS else DEFAULT_SDP_MS)
        val elapsed = if (canConfirm) uuidQuery?.responseMs ?: (nowMs() - started) else 0L
        if (!active()) return Service("cancelled", "uuid-fetch")
        if (canConfirm && result == "absent" && elapsed in 0..QUICK_ABSENT_MS) {
            val latch = beginConfirmation() ?: return Service("cancelled", "uuid-fetch")
            onQuickAbsent(elapsed)
            if (!waitForConfirmation(latch, CONFIRM_DELAY_MS) || !active() || !confirmOnline() || !active())
                return Service("cancelled", "confirmation-delay")
            val hit = cached()
            if (!active()) return Service("cancelled", "confirmation-cache")
            if (hit) return Service("present", "confirmation-cache")
            val confirmed = fetch(DEFAULT_SDP_MS)
            return Service(if (active()) confirmed else "cancelled", "confirmation-fetch")
        }
        // Only ID6 accepts a late cache hit without a matching UUID broadcast.
        if (id6Fallback && result == "timeout") {
            val hit = cached()
            if (!active()) return Service("cancelled", "uuid-cache-after-timeout")
            if (hit) return Service("present", "uuid-cache-after-timeout")
        }
        return Service(result, "uuid-fetch")
    }

    /** The caller proves ctrlReady belongs to this attempt's target and current network.
     * Give that listener time even while classic is offline, then retain a fresh inbound
     * window before one dial. An actual invite/inbound cancels the probe separately. */
    @Synchronized fun poll(connectedPeer: String?, now: Long, ctrlReady: Boolean,
                           freshOnline: Boolean = false): Decision {
        if (finished || attempted || queryInProgress) return Decision.WAIT
        // A confirmed result belongs only to the poll that fetched it. A
        // subsequent poll means that its socket was never admitted.
        if (id85Reconnect && uuidQuery != null) {
            uuidQuery?.invalidate()
            uuidQuery = null
        }
        onlineReady = false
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
        if (id85Reconnect && !id85FirstPair) {
            if (onlineQueried) return Decision.WAIT
            if (freshOnline && ctrlReady) {
                if (now < nextOnlineCheck) return Decision.WAIT
                nextOnlineCheck = now + NORMAL_GRACE_MS
                onlineReady = true
                return Decision.CHECK_ONLINE
            }
            // A loss just before or during publication must not turn a verified
            // reconnect into a legacy cache-only dial on the next sample.
            if (localSdp != LocalSdp.NOT_REQUESTED) return Decision.WAIT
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

    /** Reserve once, then sample inbound/ctrl after any lock contention, immediately before connect. */
    fun connectId85(stillWaiting: () -> Boolean, beforeDial: () -> Boolean = { true },
                    connect: () -> Unit): Boolean {
        synchronized(this) {
            if (!id85Dial || finished || closePending == null || dial != Dial.READY) return false
            dial = Dial.CONNECTING
        }
        // Neither checking the target nor blocking on Bluetooth may hold up cancellation.
        if (!stillWaiting() || !beforeDial() || finished) {
            cancel()
            return false
        }
        connect()
        synchronized(this) {
            if (finished) return false
            dial = Dial.VERIFYING
        }
        // A ctrl request can still be writing its 200 response when connect returns.
        // Its asynchronous publication/cancellation need not have reached us yet.
        if (finished || !stillWaiting()) {
            cancel()
            return false
        }
        synchronized(this) {
            if (finished) return false
            dial = Dial.CONNECTED
            return true
        }
    }

    /** A queued connect timer no longer owns a socket that returned from connect(). */
    @Synchronized fun expireDial(): Boolean {
        if (finished || (id85Dial && (dial == Dial.VERIFYING || dial == Dial.CONNECTED))) return false
        // Closing the socket can wake the connect worker immediately.
        dialTimedOut = true
        cancel()
        return true
    }

    @Synchronized fun promote(id85Waiting: () -> Boolean = { true }): Boolean {
        if (finished || closePending == null || (id85Dial && dial != Dial.CONNECTED)) return false
        // The accept thread publishes its arrival before taking the admission lock.
        // An invitation may also be waiting for its 200 response, not yet published.
        if (id85Dial && (!id85Waiting() || finished)) {
            cancel()
            return false
        }
        closePending = null
        finished = true
        return true
    }

    @Synchronized fun cancel() {
        cancelled = true
        finished = true
        sdpDone.countDown()
        uuidQuery?.close()
        closePending?.invoke()
        closePending = null
    }
}

/** The listener can outlive a probe. A timeout or a successful inbound handoff
 * must not make an older accept eligible to replace the new session. */
internal class Id85InboundGuard(private val currentAttempt: () -> Long = { 0L }) {
    @Volatile private var latestAttempt = 0L
    @Volatile private var lastPrimaryAt = 0L

    // Writers hold the Bluetooth admission lock. Readers include the accept thread.
    fun dialing(probe: BmwCaffProbe) {
        if (probe.id85Dial && probe.attempted) latestAttempt = maxOf(latestAttempt, probe.attempt)
    }

    fun admitted(arrival: RfcommStamp, admitted: RfcommStamp, primary: Boolean) {
        if (latestAttempt == 0L) return
        // An inbound-only reconnect never polls another DIAL. Remember it even
        // when the published attempt returns to zero during standby.
        latestAttempt = maxOf(latestAttempt, arrival.attempt, admitted.attempt)
        if (primary) lastPrimaryAt = maxOf(lastPrimaryAt, arrival.uptime)
    }

    fun stale(arrival: RfcommStamp): Boolean {
        val floor = latestAttempt
        if (floor == 0L) return false
        // A standby accept can wake a new attempt, but cannot displace a
        // primary inbound that was accepted later and already took ownership.
        if (arrival.uptime < lastPrimaryAt) return true
        return arrival.attempt > 0L && (arrival.attempt < floor || arrival.attempt < currentAttempt())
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
