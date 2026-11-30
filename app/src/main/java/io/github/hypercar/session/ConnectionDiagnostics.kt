package io.github.hypercar.session

import io.github.hypercar.iap2.RfcommStamp

/** Bounded evidence journal. Tokens reject late events; a missing milestone is never inferred as success. */
class ConnectionDiagnostics(private val clockMillis: () -> Long) {
    internal data class AclWake(val peer: String, val observedAt: Long)

    private class AclEdges {
        var up: Long? = null
        var down: Long? = null
        var profileDrop = false
            private set
        val disconnected: Boolean get() = down?.let { it >= (up ?: Long.MIN_VALUE) } == true

        fun record(connected: Boolean, at: Long, profileDrop: Boolean = false) {
            if (connected) up = maxOf(up ?: Long.MIN_VALUE, at)
            else if (at >= (down ?: Long.MIN_VALUE)) {
                down = at
                this.profileDrop = profileDrop
            }
        }
    }

    private val idleAcl = linkedMapOf<String, AclEdges>()
    private val liveAcl = linkedMapOf<String, AclEdges>()

    /** Physical classic ACL edges from the manifest receiver, valid across attempt boundaries. */
    @Synchronized internal fun recordLiveAcl(peer: String, connected: Boolean, observedAt: Long) {
        val edges = liveAcl.getOrPut(peer.uppercase()) { AclEdges() }
        if (liveAcl.size > 16) liveAcl.remove(liveAcl.keys.first())
        edges.record(connected, observedAt)
    }

    @Synchronized internal fun clearLiveAcl() = liveAcl.clear()

    @Synchronized internal fun liveAclConnected(peer: String): Boolean? =
        liveAcl[peer.uppercase()]?.let { it.up != null && !it.disconnected }

    enum class Stage {
        REQUESTED, DEPENDENCIES_CHECKED, BLUETOOTH_LISTENING, IAP2_STARTED,
        IAP2_PARAMETERS, WIFI_BOUND, CTRL_REGISTERED, CTRL_INVITED, AIRPLAY_START,
        RECORD, RESOURCES_ACCEPTED, CONTROL_READY, SCREEN_SETUP, VIDEO_CHANNEL_READY,
        FIRST_VIDEO_FRAME, WAITING_INVITATION, UI_STARTED,
        BT_INBOUND_ADMITTED, CTRL_TCP_ACCEPTED, CTRL_INVITE_HEAD, CTRL_INVITE_ACK,
    }
    private data class Attempt(
        val id: Long, val source: String, val profile: String, val started: Long, val startedUptime: Long,
        val reached: LinkedHashMap<Stage, Long> = linkedMapOf(),
        val notes: LinkedHashMap<Stage, String> = linkedMapOf(),
        var outcome: String = "WAITING", var reason: String = "", var ended: Long? = null,
        var transport: Transport? = null,
        val earlyInbound: ArrayDeque<Pair<String, Long>> = ArrayDeque(),
        val acl: LinkedHashMap<String, AclEdges> = linkedMapOf(),
        var admittedAclWake: AclWake? = null,
        val ctrlReached: MutableMap<Stage, Long> = mutableMapOf(),
    )
    private data class Transport(
        val engine: Long, val peer: String?, val anchorUptime: Long, val anchorEpoch: Long,
        var rtsp: Long? = null, var opened: Long? = null, var closed: Long? = null,
        var closeReason: String? = null, var tcp: String? = null, var reentry: Long? = null,
        var lastInbound: Long? = null,
    ) {
        val mediaRecent = ArrayDeque<MediaEvent>()
        val mediaKeyEvents = linkedMapOf<String, MediaEvent>()
        val videoSavedAt = mutableMapOf<String, Long>()
        private val keyframeRequests = linkedMapOf<KeyframeRequest, MutableMap<String, MediaEvent>>()

        fun recordKeyframe(key: KeyframeRequest, event: MediaEvent): Boolean {
            val group = keyframeRequests.getOrPut(key) { mutableMapOf() }
            if (group.putIfAbsent(event.kind, event) != null) return false
            if (keyframeRequests.size > MAX_KEYFRAME_REQUESTS) {
                val oldest = keyframeRequests.minBy { (_, events) -> events.values.minOf { it.at } }.key
                keyframeRequests.remove(oldest)
                if (oldest == key) return false
            }
            return true
        }

        fun hasMediaEvents() = mediaRecent.isNotEmpty() || keyframeRequests.isNotEmpty()

        fun accepted(at: Long) {
            if (at <= (lastInbound ?: -1L)) return
            if (lastInbound != null || opened?.let { at >= it } == true) reentry = at
            lastInbound = at
        }
        fun clockAndEvent() = "diag_clock=uptime_ms anchor_uptime_ms=$anchorUptime anchor_unix_ms=$anchorEpoch " +
            "event_rtsp=${rtsp ?: "unknown"} event_open_ms=${opened ?: "unknown"} event_close_ms=${closed ?: "unknown"} " +
            "event_close=[${closeReason ?: "unknown"}]"

        fun summary() = clockAndEvent() +
            " video_tcp=[${tcp ?: "unknown"}] rfcomm_reentry_ms=${reentry ?: "unknown"}" + mediaTimeline()

        fun mediaTimeline() = if (!hasMediaEvents()) "" else
            (mediaKeyEvents.values + mediaRecent + keyframeRequests.values.flatMap { it.values })
                .distinct().sortedBy { it.at }.joinToString(" | ", prefix = " media_timeline=[", postfix = "]") {
                    "${it.at}ms ${it.kind} ${it.detail}"
                }
    }
    private data class MediaEvent(val at: Long, val kind: String, val detail: String)
    private data class KeyframeRequest(val connection: ULong, val sequence: ULong)
    private val keyframeIdentity = Regex("""\bconn=(\d+) request=(\d+)\b""")
    private val keyframeEvents = setOf("keyframe_request", "keyframe_source_sync", "keyframe_sender_sync",
        "keyframe_tcp_write", "keyframe_end")

    private companion object {
        const val MAX_KEYFRAME_REQUESTS = 4
    }
    private val mediaProcess = java.util.UUID.randomUUID()
    private var serial = 0L
    private val history = ArrayDeque<Attempt>()
    private val ctrlStages = setOf(Stage.CTRL_REGISTERED, Stage.CTRL_TCP_ACCEPTED, Stage.CTRL_INVITE_HEAD,
        Stage.CTRL_INVITE_ACK, Stage.CTRL_INVITED)

    @Synchronized fun engineStarted(id: Long, engine: Long, peer: String?, uptime: Long, epoch: Long) {
        val a = history.lastOrNull()?.takeIf { it.id == id && it.ended == null } ?: return
        val t = Transport(engine, peer, uptime, epoch)
        for ((address, at) in a.earlyInbound) if (address.equals(peer, true)) t.accepted(at)
        a.earlyInbound.clear()
        a.transport = t
    }

    @Synchronized fun eventChannel(id: Long, engine: Long, rtsp: Long, at: Long, cause: String, tcp: String) {
        // Teardown can finish after a new invitation. Enrich only the original engine's row.
        val t = history.find { it.id == id }?.transport?.takeIf { it.engine == engine } ?: return
        if (t.closed != null || (t.rtsp != null && t.rtsp != rtsp)) return
        t.rtsp = rtsp
        if (cause == "open") t.opened = at else {
            t.closed = at
            t.closeReason = clean(cause)
            if (tcp.isNotEmpty()) t.tcp = tcp
        }
    }

    @Synchronized internal fun mediaEvent(id: Long, engine: Long, line: String): Boolean {
        val t = history.find { it.id == id }?.transport?.takeIf { it.engine == engine } ?: return false
        val parts = line.removePrefix("MEDIA-TIMELINE: ").split(' ', limit = 3)
        if (parts.size != 3) return false
        val at = parts[0].toLongOrNull()?.takeIf { it >= t.anchorUptime } ?: return false
        val kind = parts[1]
        val event = MediaEvent(at, kind, clean(parts[2]))
        if (kind in keyframeEvents) {
            keyframeIdentity.find(event.detail)?.destructured?.let { (conn, seq) ->
                val connection = conn.toULongOrNull() ?: return false
                val request = seq.toULongOrNull() ?: return false
                return t.recordKeyframe(KeyframeRequest(connection, request), event)
            }
        }
        val persist = when (kind) {
            "first_video_written", "hid_touch_in" -> {
                val first = t.mediaKeyEvents.putIfAbsent(kind, event) == null
                val firstMapped = kind == "hid_touch_in" && event.detail.endsWith("mapped=true") &&
                    t.mediaKeyEvents.putIfAbsent("first_mapped_touch", event) == null
                first || firstMapped
            }
            "feedback_timeout", "feedback_error" -> {
                t.mediaKeyEvents.putIfAbsent("first_$kind", event)
                t.mediaKeyEvents["last_$kind"] = event
                true
            }
            "feedback_queued" -> if (event.detail.endsWith("afterTimeout=true") || " afterRejection=true " in event.detail) {
                t.mediaKeyEvents["last_feedback_retry"] = event
                true
            } else t.mediaKeyEvents.putIfAbsent("first_feedback_queued", event) == null
            "feedback_ok" -> t.mediaKeyEvents.putIfAbsent("first_feedback_ok", event) == null
            "screen_keepalive_write", "keyframe_request", "video_write_slow", "video_write_end" -> {
                if ((t.mediaKeyEvents[kind]?.at ?: -1L) > at) return false
                t.mediaKeyEvents[kind] = event
                val saved = t.videoSavedAt[kind]
                (saved == null || at - saved >= 10_000).also { if (it) t.videoSavedAt[kind] = at }
            }
            else -> return false
        }
        t.mediaRecent.addLast(event)
        if (t.mediaRecent.size > 12) t.mediaRecent.removeFirst()
        return persist
    }

    @Synchronized internal fun mediaSummaries(): Map<String, String> = buildMap {
        for (attempt in history) {
            val transport = attempt.transport?.takeIf { it.hasMediaEvents() } ?: continue
            val key = "$mediaProcess/${attempt.id}/${transport.engine}"
            put(key, "ATTEMPT#${attempt.id} process=$mediaProcess engine=${transport.engine} profile=${attempt.profile} " +
                "outcome=${attempt.outcome} ${transport.clockAndEvent()}${transport.mediaTimeline()} reason=${attempt.reason}")
        }
    }

    @Synchronized internal fun exportSnapshot() = report() to mediaSummaries()

    @Synchronized internal fun captureRfcommStamp(uptime: Long, publishedAttempt: Long): RfcommStamp {
        val attempt = history.lastOrNull()
            ?.takeIf { it.id == publishedAttempt && it.ended == null && uptime >= it.startedUptime }
        return RfcommStamp(attempt?.id ?: 0L, uptime)
    }

    fun rfcommAccepted(id: Long, peer: String?, at: Long) =
        rfcommAdmitted(peer, RfcommStamp(id, at), RfcommStamp(id, at))

    @Synchronized internal fun rfcommAdmitted(peer: String?, accepted: RfcommStamp, admitted: RfcommStamp) {
        val a = history.lastOrNull()?.takeIf {
            it.id == admitted.attempt && it.ended == null && admitted.uptime >= it.startedUptime
        } ?: return
        if (peer == null) return
        // Standby may hand a socket across a round. Only the admission belongs to the new round.
        a.reached.putIfAbsent(Stage.BT_INBOUND_ADMITTED, (clockMillis() - a.started).coerceAtLeast(0))
        if (accepted.attempt != admitted.attempt || accepted.uptime < a.startedUptime || accepted.uptime > admitted.uptime) return
        val at = accepted.uptime
        val t = a.transport
        if (t == null) {
            a.earlyInbound.addLast(peer to at)
            if (a.earlyInbound.size > 16) a.earlyInbound.removeFirst()
        } else if (at >= t.anchorUptime && peer.equals(t.peer, true)) t.accepted(at)
    }

    @Synchronized fun videoSample(id: Long, engine: Long, sample: String) {
        val t = history.lastOrNull()?.takeIf { it.id == id && it.ended == null }?.transport ?: return
        if (t.engine == engine && t.closed == null) t.tcp = sample
    }

    @Synchronized internal fun reserveAttemptId(): Long = ++serial

    @Synchronized internal fun begin(
        source: String, profile: String, startedUptime: Long = clockMillis(), aclWake: AclWake? = null,
    ): Long {
        val now = clockMillis()
        history.lastOrNull()?.takeIf { it.ended == null }?.let {
            it.outcome = "SUPERSEDED"; it.ended = now
        }
        val attempt = Attempt(reserveAttemptId(), clean(source), clean(profile), now, startedUptime)
        // Only the original idle edge that actually opens this round may predate it.
        if (aclWake != null) {
            val peer = aclWake.peer.uppercase()
            val pending = idleAcl[peer]
            if (pending != null && pending.up == aclWake.observedAt && !pending.disconnected) {
                attempt.acl[peer] = AclEdges().also { it.record(true, aclWake.observedAt) }
                attempt.admittedAclWake = AclWake(peer, aclWake.observedAt)
            }
        }
        idleAcl.clear()
        attempt.reached[Stage.REQUESTED] = 0L
        history.addLast(attempt)
        while (history.size > 8) history.removeFirst()
        return attempt.id
    }

    @Synchronized fun mark(id: Long, stage: Stage, detail: String = "") {
        val a = history.lastOrNull()?.takeIf { it.id == id && it.ended == null } ?: return
        val elapsed = (clockMillis() - a.started).coerceAtLeast(0)
        a.reached.putIfAbsent(stage, elapsed)
        if (stage in ctrlStages) a.ctrlReached.putIfAbsent(stage, elapsed)
        if (stage == Stage.RECORD) a.outcome = "ACTIVATING"
        if (stage == Stage.CONTROL_READY && Stage.FIRST_VIDEO_FRAME !in a.reached) a.outcome = "CONTROL_READY"
        if (stage == Stage.FIRST_VIDEO_FRAME) a.outcome = "VIDEO_WRITING"
        if (stage == Stage.WAITING_INVITATION) a.outcome = "WAITING_INVITATION"
        if (detail.isNotBlank()) a.notes[stage] = clean(detail)
    }

    @Synchronized fun finish(id: Long, outcome: String, reason: String) {
        val a = history.lastOrNull()?.takeIf { it.id == id && it.ended == null } ?: return
        a.outcome = clean(outcome); a.reason = clean(reason); a.ended = clockMillis()
    }

    @Synchronized fun report(): List<String> = history.map { a ->
        val elapsed = ((a.ended ?: clockMillis()) - a.started).coerceAtLeast(0)
        val milestones = a.reached.entries.joinToString(",") { (stage, ms) -> "$stage@${ms}ms" }
        val notes = a.notes.entries.joinToString("; ") { (stage, note) -> "$stage:$note" }
        "ATTEMPT#${a.id} source=${a.source} profile=${a.profile} outcome=${a.outcome} elapsed=${elapsed}ms " +
            "record=${Stage.RECORD in a.reached} invite=${Stage.CTRL_INVITED in a.reached} " +
            "classic_iap2_started=${Stage.IAP2_STARTED in a.reached} iap2_parameters=${Stage.IAP2_PARAMETERS in a.reached} " +
            "receiver_display=unknown receiver_audio=unknown " +
            "last=${a.reached.keys.last()} milestones=[$milestones] notes=[$notes] " +
            (a.transport?.let { it.summary() + " " } ?: "") + "reason=${a.reason}"
    }

    /** Called for the original broadcast, with the round bound under the same lock as begin/finish. */
    @Synchronized internal fun recordAcl(peer: String, connected: Boolean, observedAt: Long, profileDrop: Boolean = false): Long? {
        val latest = history.lastOrNull()
        val active = latest?.takeIf { it.ended == null }
        val address = peer.uppercase()
        if (latest != null && observedAt < (latest.ended ?: latest.started)) {
            // The inherited connect can predate this round. Its later disconnect still invalidates it.
            val wake = active?.admittedAclWake
            if (!connected && wake?.peer == address && observedAt >= wake.observedAt) {
                active.acl[address]?.record(false, observedAt, profileDrop)
            }
            return null
        }
        val peers = active?.acl ?: idleAcl
        val edges = peers.getOrPut(address) { AclEdges() }
        if (peers.size > 16) peers.remove(peers.keys.first())
        edges.record(connected, observedAt, profileDrop)
        return active?.id
    }

    private fun Attempt.aclFor(peer: String?): AclEdges? =
        if (peer.isNullOrBlank()) acl.values.singleOrNull() else acl[peer.uppercase()]

    private fun Attempt.onlyConnectedAcl() = acl.entries.singleOrNull { it.value.up != null && !it.value.disconnected }

    @Synchronized internal fun connectedAclPeer(id: Long): String? =
        history.lastOrNull()?.takeIf { it.id == id && it.ended == null }?.onlyConnectedAcl()?.key

    @Synchronized internal fun currentAclWakePeer(id: Long): String? {
        val attempt = history.lastOrNull()?.takeIf { it.id == id && it.ended == null } ?: return null
        val wake = attempt.admittedAclWake ?: return null
        val connected = attempt.onlyConnectedAcl() ?: return null
        return wake.peer.takeIf { connected.key == it && connected.value.up == wake.observedAt }
    }

    @Synchronized internal fun aclObservation(id: Long, peer: String? = null): String {
        val attempt = history.lastOrNull()?.takeIf { it.id == id && it.ended == null }
        val target = peer ?: attempt?.transport?.peer
        val edges = attempt?.aclFor(target)
        return when {
            edges?.disconnected == true && edges.profileDrop -> "本轮最近观察到车机 ACL 断开（应用主动降级）"
            edges?.disconnected == true -> "本轮最近观察到车机 ACL 断开"
            edges?.up != null -> "本轮最近观察到车机 ACL 连入"
            target.isNullOrBlank() && (attempt?.acl?.size ?: 0) > 1 -> "本轮观察到多台车机的 ACL，当前对端尚未确认"
            else -> "本轮尚未观察到车机 ACL 连入"
        }
    }

    /** Keep the attempt-wide report, but do not mix ctrl evidence from different listeners. */
    @Synchronized internal fun newCtrlEpoch(id: Long) {
        val a = history.lastOrNull()?.takeIf { it.id == id && it.ended == null } ?: return
        a.ctrlReached.clear()
    }

    @Synchronized internal fun isWaitingForCtrlTcp(id: Long): Boolean {
        val current = history.lastOrNull()?.takeIf { it.id == id && it.ended == null } ?: return false
        return Stage.CTRL_REGISTERED in current.ctrlReached && Stage.CTRL_TCP_ACCEPTED !in current.ctrlReached
    }

    private fun clean(value: String): String = value.replace(Regex("[\\r\\n\\t]"), " ").take(300)
}
