package io.github.hypercar.session

import io.github.hypercar.iap2.RfcommStamp
import io.github.hypercar.iap2.BluetoothStep
import io.github.hypercar.core.PipelineDiagnostics

internal enum class InstrumentEvent {
    CarPlus, CarLife, Fallback, SessionTitle, LyricsEnabled, Lyric, WifiStart, WifiWritten, BtStart, BtWritten
}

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

    internal class LiveAclConnection(val firstReportAt: Long) {
        var discoverabilityTaken = false
            private set

        // The journal holds its live-link lock while the watcher takes the assigned ticket.
        fun takeDiscoverability(takeTicket: () -> Boolean): Boolean {
            if (discoverabilityTaken || !takeTicket()) return false
            discoverabilityTaken = true
            return true
        }
    }

    private class LiveAclEdges {
        private val timestamps = AclEdges()
        var connection: LiveAclConnection? = null
            private set

        fun record(connected: Boolean, at: Long) {
            timestamps.record(connected, at)
            val lastUp = timestamps.up
            val lastDown = timestamps.down
            val active = connection
            if (lastUp == null || timestamps.disconnected) {
                connection = null
            } else if (active == null || lastDown != null && lastDown >= active.firstReportAt) {
                connection = LiveAclConnection(lastUp)
            }
        }

        fun connectionAt(at: Long): LiveAclConnection? = connection?.takeIf {
            at in it.firstReportAt..checkNotNull(timestamps.up)
        }
    }

    private val idleAcl = linkedMapOf<String, AclEdges>()
    private val liveAcl = linkedMapOf<String, LiveAclEdges>()

    /** Physical classic ACL edges from the manifest receiver, valid across attempt boundaries. */
    @Synchronized internal fun recordLiveAcl(peer: String, connected: Boolean, observedAt: Long) {
        val edges = liveAcl.getOrPut(peer.uppercase()) { LiveAclEdges() }
        if (liveAcl.size > 16) liveAcl.remove(liveAcl.keys.first())
        edges.record(connected, observedAt)
    }

    @Synchronized internal fun clearLiveAcl() = liveAcl.clear()

    @Synchronized internal fun liveAclConnected(peer: String): Boolean? =
        liveAcl[peer.uppercase()]?.let { it.connection != null }

    @Synchronized internal fun liveAclConnection(peer: String, observedAt: Long): LiveAclConnection? =
        liveAcl[peer.uppercase()]?.connectionAt(observedAt)

    @Synchronized internal fun isLiveAclConnection(peer: String, connection: LiveAclConnection): Boolean =
        liveAcl[peer.uppercase()]?.connection === connection

    @Synchronized internal fun canCaptureAclDiscoverability(peer: String, connection: LiveAclConnection): Boolean =
        isLiveAclConnection(peer, connection) && !connection.discoverabilityTaken

    @Synchronized internal fun takeAclDiscoverability(
        peer: String, connection: LiveAclConnection, takeTicket: () -> Boolean,
    ): Boolean = isLiveAclConnection(peer, connection) && connection.takeDiscoverability(takeTicket)

    enum class Stage {
        REQUESTED, DEPENDENCIES_CHECKED, BLUETOOTH_LISTENING, IAP2_STARTED,
        IAP2_PARAMETERS, WIFI_BOUND, CTRL_REGISTERED, CTRL_INVITED, AIRPLAY_START,
        RECORD, RESOURCES_ACCEPTED, CONTROL_READY, SCREEN_SETUP, VIDEO_CHANNEL_READY,
        FIRST_VIDEO_FRAME, WAITING_INVITATION, UI_STARTED,
        BT_INBOUND_ADMITTED, CTRL_TCP_ACCEPTED, CTRL_INVITE_HEAD, CTRL_INVITE_ACK,
    }
    internal enum class LinkObservation(val label: String) {
        CTRL_INVITE("live_ctrl_invite"), WIFI_RADIO("wifi_radio"), WIFI_LOST("wifi_lost"),
    }
    internal data class WifiRadioReading(val capabilities: String, val bssid: String?, val frequency: Int?, val rssi: Int?) {
        val signalBand: Int? get() = rssi?.let { Math.floorDiv(it, 10) }
    }
    internal data class RadioLog(val engine: Long, val at: Long, val detail: String)
    private data class WifiRadioSample(val networkHandle: Long, val at: Long, val reading: WifiRadioReading)
    private class StepCount(val count: Int, val lastMs: Long)
    private data class Attempt(
        val id: Long, val source: String, val profile: String, val started: Long, val startedUptime: Long,
        val reached: LinkedHashMap<Stage, Long> = linkedMapOf(),
        val notes: LinkedHashMap<Stage, String> = linkedMapOf(),
        val bluetooth: LinkedHashMap<BluetoothStep, StepCount> = linkedMapOf(),
        var outcome: String = "WAITING", var reason: String = "", var ended: Long? = null,
        var endedUptime: Long? = null,
        var transport: Transport? = null,
        var latestRadio: WifiRadioSample? = null,
        var systemCarLifeEngine: String? = null,
        val earlyInbound: ArrayDeque<Pair<String, Long>> = ArrayDeque(),
        val acl: LinkedHashMap<String, AclEdges> = linkedMapOf(),
        var admittedAclWake: AclWake? = null,
        val ctrlReached: MutableMap<Stage, Long> = mutableMapOf(),
    )
    private data class Transport(
        val engine: Long, val peer: String?, val anchorUptime: Long, val anchorEpoch: Long,
        val networkHandle: Long?,
        var rtsp: Long? = null, var opened: Long? = null, var closed: Long? = null,
        var closeReason: String? = null, var tcp: String? = null, var reentry: Long? = null,
        var lastInbound: Long? = null,
    ) {
        val instrument = IntArray(InstrumentEvent.entries.size)
        // Keep the bounded direction mask live between heartbeats. RFCOMM doesn't
        // have to take the journal monitor or format a report on the key path.
        var bmwWindow: BmwHandoffDiagnostics.KeyWindow? = null
        var bmwReport: BmwHandoffDiagnostics.Report? = null
        var bmwFinal: String? = null
        fun bmwText(): String {
            val window = bmwWindow ?: return bmwFinal.orEmpty()
            val history = window.history
            val summary = bmwReport?.render(history) ?: if (history != 0) window.unsampled(history) else return ""
            return " bmw_media=[$summary]"
        }
        fun finishBmw() {
            if (bmwWindow == null) return
            bmwFinal = bmwText()
            bmwWindow = null
            bmwReport = null
        }
        fun instrumentSummary() = if (instrument.all { it == 0 }) "" else InstrumentEvent.entries.joinToString(
            separator = " ", prefix = " instrument=[", postfix = "]") { "$it=" + instrument[it.ordinal] }
        val mediaRecent = ArrayDeque<MediaEvent>()
        val mediaKeyEvents = linkedMapOf<String, MediaEvent>()
        val firstLinkObservations = mutableMapOf<LinkObservation, MediaEvent>()
        val lastLinkObservations = mutableMapOf<LinkObservation, MediaEvent>()
        var lastRadioLog: WifiRadioSample? = null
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

        var id9Disconnect = ""
        // Capture evidence at the control-channel boundary, before late source and SETUP callbacks.
        fun recordId9End(end: MediaEvent, pipeline: PipelineDiagnostics?) {
            val rtsp = end.detail.substringBefore(' ')
            fun event(kind: String) = mediaKeyEvents[kind]?.takeIf { it.at <= end.at }
            fun stream(kind: String) = event("latest_$kind")?.takeIf { it.detail.substringBefore(' ') == rtsp }
            fun MediaEvent.round() = detail.substringAfter(" round=", "").substringBefore(' ').toLongOrNull()
            val channels = event("source_channels_ready")
            val round = channels?.round()
            val sync = round?.let { event("source_video_sync")?.round() == it }
            val offer = stream("media_setup_offer")
            val ready = stream("media_setup_ready")?.takeIf { offer == null || it.at >= offer.at }
            val setup = when {
                ready != null -> "ready"
                offer != null -> "unconfirmed"
                else -> "unknown"
            }
            fun since(event: MediaEvent?) = event?.let { "${end.at - it.at}ms" } ?: "unknown"
            id9Disconnect = " id9_disconnect=[round=${round ?: "unknown"} sync=${sync ?: "unknown"} " +
                "setup=$setup offer_to_end=${since(offer)} channels_to_end=${since(channels)} " +
                "record=${pipeline?.recordAccepted ?: "unknown"} wifi_iap2=${pipeline?.wifiIap2 ?: "unknown"} " +
                "video_written=${pipeline?.writtenFrames ?: "unknown"} ${end.detail}]"
        }

        fun summary() = clockAndEvent() + instrumentSummary() + bmwText() + id9Disconnect +
            " video_tcp=[${tcp ?: "unknown"}]" + reentrySummary() + linkTimeline() + mediaTimeline()

        fun reentrySummary() = " rfcomm_reentry_ms=${reentry ?: "unknown"}"

        fun linkTimeline() = if (firstLinkObservations.isEmpty()) "" else
            (firstLinkObservations.values + lastLinkObservations.values)
                .distinct().sortedBy { it.at }.joinToString(" | ", prefix = " link_timeline=[", postfix = "]") {
                    "${it.at}ms ${it.kind} ${it.detail}"
                }

        fun mediaTimeline() = if (!hasMediaEvents()) "" else
            (mediaKeyEvents.values + mediaRecent + keyframeRequests.values.flatMap { it.values })
                .distinct().sortedBy { it.at }.joinToString(" | ", prefix = " media_timeline=[", postfix = "]") {
                    "${it.at}ms ${it.kind} ${it.detail}"
                }
    }
    private data class MediaEvent(val at: Long, val kind: String, val detail: String) {
        val setupFormat get() = detail.substringBefore(" audioLatencyMs=").substringBefore(" controlPortPresent=")
    }
    private data class KeyframeRequest(val connection: ULong, val sequence: ULong)
    private val keyframeIdentity = Regex("""\bconn=(\d+) request=(\d+)\b""")
    private val keyframeEvents = setOf("keyframe_request", "keyframe_source_sync", "keyframe_sender_sync",
        "keyframe_tcp_write", "keyframe_end")

    private companion object {
        const val MAX_KEYFRAME_REQUESTS = 4
        const val LATE_WIFI_LOSS_MS = 2_000L
    }
    private val mediaProcess = java.util.UUID.randomUUID()
    private var serial = 0L
    private var clearedThrough = 0L

    /** Keep live protocol state, but do not republish attempts that predate a log clear. */
    @Synchronized internal fun clearLogHistory() { clearedThrough = serial }
    private val history = ArrayDeque<Attempt>()
    // RFCOMM workers must not wait for media history formatting or the journal monitor.
    // Only publish/retire, one step update and copying bounded counters use this lock.
    private val bluetoothLock = Any()
    @Volatile private var bluetoothAttempt: Attempt? = null
    private val ctrlStages = setOf(Stage.CTRL_REGISTERED, Stage.CTRL_TCP_ACCEPTED, Stage.CTRL_INVITE_HEAD,
        Stage.CTRL_INVITE_ACK, Stage.CTRL_INVITED)

    @Synchronized internal fun engineStarted(id: Long, engine: Long, peer: String?, uptime: Long, epoch: Long,
                                            networkHandle: Long? = null): RadioLog? {
        val a = history.lastOrNull()?.takeIf { it.id == id && it.ended == null } ?: return null
        val t = Transport(engine, peer, uptime, epoch, networkHandle)
        for ((address, at) in a.earlyInbound) if (address.equals(peer, true)) t.accepted(at)
        a.earlyInbound.clear()
        a.transport = t
        val baseline = a.latestRadio?.takeIf { it.networkHandle == networkHandle } ?: return null
        return recordRadio(t, baseline)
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

    /** A validated head belongs to the engine active at receipt, even if EOF wins the journal lock. */
    @Synchronized internal fun ctrlInvitationReceived(id: Long, engine: Long, networkHandle: Long, at: Long, detail: String): Boolean {
        val attempt = history.find { it.id == id } ?: return false
        val transport = attempt.transport?.takeIf { it.engine == engine && it.networkHandle == networkHandle && at >= it.anchorUptime }
            ?: return false
        if (transport.closed?.let { at > it } == true || attempt.endedUptime?.let { at > it } == true) return false
        return recordLink(transport, at, LinkObservation.CTRL_INVITE, detail)
    }

    @Synchronized internal fun wifiRadio(id: Long, networkHandle: Long, at: Long, reading: WifiRadioReading): RadioLog? {
        val attempt = history.lastOrNull()?.takeIf { it.id == id && it.ended == null } ?: return null
        val previous = attempt.latestRadio
        if (previous != null && at < previous.at) return null
        val sample = WifiRadioSample(networkHandle, at, reading)
        attempt.latestRadio = sample
        val transport = attempt.transport?.takeIf { it.networkHandle == networkHandle } ?: return null
        return recordRadio(transport, sample)
    }

    private fun recordRadio(transport: Transport, sample: WifiRadioSample): RadioLog? {
        val last = transport.lastRadioLog
        val reading = sample.reading
        val prior = last?.reading
        val bssidChanged = if (prior?.bssid != null && reading.bssid != null) !reading.bssid.equals(prior.bssid, true) else null
        if (last != null) {
            val newBssid = reading.bssid != null && prior?.bssid == null
            val newFrequency = reading.frequency != null && reading.frequency != prior?.frequency
            val signalChanged = reading.signalBand != null && reading.signalBand != prior?.signalBand && sample.at - last.at >= 2_000
            if (reading.capabilities == prior?.capabilities && !newBssid && bssidChanged != true && !newFrequency && !signalChanged) return null
        }
        val at = maxOf(sample.at, transport.anchorUptime)
        val detail = "${reading.capabilities} rssi_dbm=${reading.rssi ?: "unknown"} frequency_mhz=${reading.frequency ?: "unknown"} " +
            "bssid_changed=${bssidChanged ?: "unknown"} baseline=${last == null} sample_uptime_ms=${sample.at}"
        if (!recordLink(transport, at, LinkObservation.WIFI_RADIO, detail)) return null
        transport.lastRadioLog = sample.copy(reading = reading.copy(
            bssid = reading.bssid ?: prior?.bssid, frequency = reading.frequency ?: prior?.frequency,
            rssi = reading.rssi ?: prior?.rssi,
        ))
        return RadioLog(transport.engine, at, detail)
    }

    /** The Android callback may trail native EOF while that same network is still being torn down. */
    @Synchronized internal fun wifiLost(id: Long, networkHandle: Long, observedEngine: Long, at: Long, detail: String): Long? {
        val attempt = history.lastOrNull()?.takeIf { it.id == id } ?: return null
        val transport = attempt.transport?.takeIf { it.networkHandle == networkHandle && at >= it.anchorUptime &&
            (observedEngine == 0L || observedEngine == it.engine) } ?: return null
        val ended = attempt.ended
        if (ended != null && clockMillis() - ended !in 0..LATE_WIFI_LOSS_MS) return null
        return transport.engine.takeIf { recordLink(transport, at, LinkObservation.WIFI_LOST, detail) }
    }

    private fun recordLink(t: Transport, at: Long, kind: LinkObservation, detail: String): Boolean {
        val last = t.lastLinkObservations[kind]
        val event = MediaEvent(at, kind.label, clean(detail))
        if (last != null && at < last.at) {
            val first = t.firstLinkObservations.getValue(kind)
            if (kind == LinkObservation.WIFI_RADIO || at >= first.at) return false
            // The two Wi-Fi callbacks (or simultaneous invitations) can reach the journal out of order.
            t.firstLinkObservations[kind] = event
            return true
        }
        if (event == last) return false
        t.firstLinkObservations.putIfAbsent(kind, event)
        t.lastLinkObservations[kind] = event
        return true
    }

    @Synchronized internal fun bindBmwMedia(window: BmwHandoffDiagnostics.KeyWindow): Boolean {
        val t = history.lastOrNull()?.takeIf { it.id == window.attempt && it.ended == null }?.transport ?: return false
        if (t.engine != window.owner || window.id <= (t.bmwWindow?.id ?: 0L)) return false
        // An empty replacement row also supersedes the previous on-disk summary.
        t.bmwWindow = window
        t.bmwReport = null
        t.bmwFinal = null
        return true
    }

    @Synchronized internal fun retireBmwMedia(window: BmwHandoffDiagnostics.KeyWindow): Boolean {
        val t = history.lastOrNull()?.takeIf { it.id == window.attempt && it.ended == null }?.transport ?: return false
        if (t.bmwWindow !== window) return false
        t.bmwWindow = null
        t.bmwReport = null
        t.bmwFinal = "" // Replace the on-disk row, including on an otherwise silent receiver.
        return true
    }

    @Synchronized internal fun bmwMedia(window: BmwHandoffDiagnostics.KeyWindow, report: BmwHandoffDiagnostics.Report): Boolean {
        val t = history.lastOrNull()?.takeIf { it.id == window.attempt && it.ended == null }?.transport ?: return false
        if (t.bmwWindow !== window || t.bmwReport == report) return false
        t.bmwReport = report
        return true
    }

    @Synchronized internal fun instrumentEvent(id: Long, engine: Long, event: InstrumentEvent): Boolean {
        val t = history.lastOrNull()?.takeIf { it.id == id && it.ended == null }?.transport ?: return false
        if (t.engine != engine) return false
        val count = ++t.instrument[event.ordinal]
        // Store the first occurrence promptly. The final session save includes subsequent updates.
        return count == 1 || count % 60 == 0
    }

    @Synchronized internal fun mediaEvent(id: Long, engine: Long, line: String, pipeline: PipelineDiagnostics? = null): Boolean {
        val attempt = history.find { it.id == id } ?: return false
        val t = attempt.transport?.takeIf { it.engine == engine } ?: return false
        val parts = line.removePrefix("MEDIA-TIMELINE: ").split(' ', limit = 3)
        if (parts.size != 3) return false
        val at = parts[0].toLongOrNull()?.takeIf { it >= t.anchorUptime } ?: return false
        val kind = parts[1]
        val event = MediaEvent(at, kind, clean(parts[2]))
        // Pin the initial offer and the first usable stream separately (e.g. PCM → AAC fallback).
        if (kind == "media_setup_offer" || kind == "media_setup_ready") {
            if (history.lastOrNull()?.let { it.id == id && it.ended == null } != true ||
                id <= clearedThrough) return false
            if (attempt.profile.substringBefore(' ') == "bmw_id9") {
                if ((t.mediaKeyEvents["latest_$kind"]?.at ?: -1L) > at) return false
                if (kind == "media_setup_offer") {
                    t.mediaKeyEvents.remove("latest_media_setup_ready")
                    t.mediaKeyEvents["latest_media_setup_offer"] = event
                } else {
                    // trace_main_setup emits RTSP, type and format before latency and negotiated flags.
                    // A late reply may still belong in the timeline, but cannot confirm a different offer.
                    val offer = t.mediaKeyEvents["latest_media_setup_offer"]
                    if (offer == null || at >= offer.at && event.setupFormat == offer.setupFormat)
                        t.mediaKeyEvents["latest_media_setup_ready"] = event
                }
            } else if (t.mediaKeyEvents.containsKey(kind)) return false
        }
        if (kind in keyframeEvents) {
            keyframeIdentity.find(event.detail)?.destructured?.let { (conn, seq) ->
                val connection = conn.toULongOrNull() ?: return false
                val request = seq.toULongOrNull() ?: return false
                return t.recordKeyframe(KeyframeRequest(connection, request), event)
            }
        }
        val persist = when (kind) {
            "media_setup_offer", "media_setup_ready" -> {
                t.mediaKeyEvents.putIfAbsent(kind, event)
                true
            }
            "first_video_written", "hid_touch_in" -> {
                val first = t.mediaKeyEvents.putIfAbsent(kind, event) == null
                val firstMapped = kind == "hid_touch_in" && event.detail.endsWith("mapped=true") &&
                    t.mediaKeyEvents.putIfAbsent("first_mapped_touch", event) == null
                first || firstMapped
            }
            "source_channels_ready", "source_splash_retry",
            "source_video_packet", "source_video_sync", "source_video_reset", "source_round_end" -> {
                if (parts[2].substringBefore(' ') != "source_attempt=$id") return false
                if ((t.mediaKeyEvents[kind]?.at ?: -1L) > at) return false
                t.mediaKeyEvents[kind] = event
                true
            }
            "control_read_end", "feedback_timeout", "feedback_error" -> {
                if (kind == "control_read_end" && attempt.profile.substringBefore(' ') == "bmw_id9") {
                    if ((t.mediaKeyEvents["last_$kind"]?.at ?: -1L) > at) return false
                    t.recordId9End(event, pipeline)
                }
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
            if (attempt.id <= clearedThrough) continue
            val transport = attempt.transport?.takeIf {
                it.hasMediaEvents() || it.bmwWindow != null || it.bmwFinal != null ||
                    it.firstLinkObservations.isNotEmpty() || it.instrument.any { count -> count > 0 }
            } ?: continue
            val key = "$mediaProcess/${attempt.id}/${transport.engine}"
            put(key, "ATTEMPT#${attempt.id} process=$mediaProcess engine=${transport.engine} profile=${attempt.profile} " +
                "outcome=${attempt.outcome} ${transport.clockAndEvent()}${transport.reentrySummary()}${transport.id9Disconnect}" +
                "${transport.instrumentSummary()}${transport.bmwText()}${transport.linkTimeline()}${transport.mediaTimeline()} reason=${attempt.reason}")
        }
    }

    @Synchronized internal fun exportSnapshot() = report() to mediaSummaries()

    internal fun captureRfcommStamp(uptime: Long, publishedAttempt: Long): RfcommStamp {
        val attempt = bluetoothAttempt?.takeIf { it.id == publishedAttempt && uptime >= it.startedUptime }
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
            synchronized(bluetoothLock) { bluetoothAttempt = null }
            it.outcome = "SUPERSEDED"; it.ended = now
            it.transport?.finishBmw()
            it.endedUptime = startedUptime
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
        synchronized(bluetoothLock) { bluetoothAttempt = attempt }
        while (history.size > 8) history.removeFirst()
        return attempt.id
    }

    @Synchronized fun systemCarLifeSource(id: Long, engine: String?) {
        val attempt = history.lastOrNull()?.takeIf { it.id == id && it.ended == null } ?: return
        attempt.systemCarLifeEngine = engine?.takeIf { name ->
            name.length in 1..160 && name.all { it.isLetterOrDigit() || it == '.' || it == '_' }
        } ?: "unknown"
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

    @Synchronized fun finish(id: Long, outcome: String, reason: String, endedUptime: Long? = null) {
        val a = history.lastOrNull()?.takeIf { it.id == id && it.ended == null } ?: return
        synchronized(bluetoothLock) { bluetoothAttempt = null }
        a.outcome = clean(outcome); a.reason = clean(reason); a.ended = clockMillis()
        a.transport?.finishBmw()
        a.endedUptime = endedUptime
    }

    internal fun bluetoothStep(stamp: RfcommStamp, step: BluetoothStep) {
        if (stamp.attempt == 0L) return
        synchronized(bluetoothLock) {
            val a = bluetoothAttempt?.takeIf { it.id == stamp.attempt && stamp.uptime >= it.startedUptime } ?: return
            val count = a.bluetooth.remove(step)?.count ?: 0
            a.bluetooth[step] = StepCount(count + 1, (clockMillis() - a.started).coerceAtLeast(0))
        }
    }

    @Synchronized fun report(): List<String> = history.filter { it.id > clearedThrough }.map { a ->
        val elapsed = ((a.ended ?: clockMillis()) - a.started).coerceAtLeast(0)
        val milestones = a.reached.entries.joinToString(",") { (stage, ms) -> "$stage@${ms}ms" }
        val notes = a.notes.entries.joinToString("; ") { (stage, note) -> "$stage:$note" }
        val acl = if (a.acl.isEmpty()) "" else "acl_peers_up=${a.acl.values.count { it.up != null }} " +
            "acl_peers_down=${a.acl.values.count { it.down != null }} "
        val steps = synchronized(bluetoothLock) { a.bluetooth.toList() }
        val bluetooth = if (steps.isEmpty()) "" else steps.joinToString(",", "bluetooth_steps=[", "] ") {
            (step, seen) -> "$step=${seen.count}@${seen.lastMs}ms"
        }
        "ATTEMPT#${a.id} source=${a.source} profile=${a.profile} outcome=${a.outcome} elapsed=${elapsed}ms " +
            "record=${Stage.RECORD in a.reached} invite=${Stage.CTRL_INVITED in a.reached} " +
            "classic_iap2_started=${Stage.IAP2_STARTED in a.reached} iap2_parameters=${Stage.IAP2_PARAMETERS in a.reached} " +
            "receiver_display=unknown receiver_audio=unknown " +
            "last=${a.reached.keys.last()} milestones=[$milestones] notes=[$notes] " +
            (a.systemCarLifeEngine?.let { "video_source=system_carlife carlife_engine=$it " } ?: "") +
            acl + bluetooth + (a.transport?.let { it.summary() + " " } ?: "") + "reason=${a.reason}"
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
