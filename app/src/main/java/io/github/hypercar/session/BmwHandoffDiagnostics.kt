package io.github.hypercar.session

import io.github.hypercar.core.PipelineDiagnostics
import io.github.hypercar.iap2.Iap2TrackKeys
import io.github.hypercar.settings.PhoneMacSource
import java.util.concurrent.atomic.AtomicInteger

/** Per control socket. Only the owning engine's callbacks update the diagnostic history. */
internal class BmwHandoffDiagnostics(
    private val discovery: Boolean,
    private val invited: Boolean,
    private val source: PhoneMacSource?,
    private val matched: Boolean,
    private val stationKnown: Boolean,
    private val readyCurrent: (Long, Long) -> Boolean = { _, _ -> true },
    private val stillSilent: (Long) -> Boolean = { true },
) {
    // The transport can close between two pipeline heartbeats. Keep directions,
    // never a registration or an action, for exactly this Wi-Fi session.
    class KeyWindow(val id: Long, val started: Long, val attempt: Long, val owner: Long, val peer: String?) {
        private val directions = AtomicInteger()
        val history get() = directions.get()
        fun observe(wifi: Boolean, keys: Iap2TrackKeys?): Boolean {
            val bits = keys?.maskSince(started) ?: return false
            val mask = if (wifi) bits else bits shl 2
            if (history and mask == mask) return false
            return directions.getAndUpdate { it or mask } and mask != mask
        }
        fun unsampled(history: Int): String {
            return "wifi_id=$id wifi_phase=UNSAMPLED status=track_edge_seen_earlier " +
                "wifi_hid={unobserved} bt_hid={unobserved} " + historyText(history)
        }
    }
    var window: KeyWindow? = null
        private set
    private var latestWifiId = 0L
    private var lastSequence = -1L
    private var last: Observation? = null
    private var hadGap = false
    private var reportedRecovery = false
    private var reportedFailure = false
    private var reportedStop = false
    private var reportedDirections = 0
    private var changes = 0

    fun bindWifi(id: Long, now: Long? = null, attempt: Long = 0, owner: Long = 0, peer: String? = null,
                 enabled: Boolean = true, markBluetoothIngress: () -> Unit = {}): Boolean {
        if (id <= latestWifiId) return false
        latestWifiId = id
        if (!enabled) {
            // A replacement receiver may have been identified as a desktop only
            // by /info. Keep its ID fence without opening a diagnostic window.
            window = null
            last = null
            return true
        }
        // Mark queued fragments before opening the timestamp window. Duplicate
        // starts must not advance the cutoff for the live Bluetooth socket.
        markBluetoothIngress()
        window = KeyWindow(id, now ?: System.nanoTime(), attempt, owner, peer)
        lastSequence = -1L
        last = null
        hadGap = false
        reportedRecovery = false
        reportedFailure = false
        reportedStop = false
        reportedDirections = 0
        changes = 0
        return true
    }

    private data class Registration(val declared: Int, val registered: Int, val tracks: String, val edges: String) {
        override fun toString() = "declared=$declared,registered=$registered,tracks=$tracks,edges=$edges"
    }
    private fun Iap2TrackKeys.registration(started: Long) = Registration(declared, registered, tracks, observedSince(started))
    private data class Observation(val phase: String, val wifiGeneration: Long?, val airplay: String, val airplayEdges: String,
                                   val wifi: Registration?, val bt: Registration?, val history: Int)
    private companion object {
        fun historyText(mask: Int) = "session_track_seen=${mask != 0} wifi_seen=${Iap2TrackKeys.directions(mask)} " +
            "bt_seen=${Iap2TrackKeys.directions(mask ushr 2)}"
    }

    data class Report(val emit: Boolean, private val header: String, private val status: String,
                      private val detail: String, private val history: Int) {
        val summary get() = render(history)
        // A final key may arrive after the last heartbeat. Merge only its direction,
        // never a claim about which HID registration was still live at disconnect.
        fun render(latest: Int): String {
            val combined = history or latest
            val label = if (combined != history && status != "track_edge_seen") "track_edge_seen_earlier" else status
            return "$header status=$label $detail " + historyText(combined)
        }
    }

    /** Report only transitions. No inference from user actions, Now Playing, or general HID traffic. */
    fun mediaSummary(p: PipelineDiagnostics, wifi: Iap2TrackKeys?, bt: Iap2TrackKeys?): Report? {
        val hid = p.bmwTrackHid ?: return null
        val current = window ?: return null
        if (hid.wifiId != current.id || !p.active || !p.controlReady || !p.recordAccepted ||
            p.snapshotSequence <= lastSequence) return null
        lastSequence = p.snapshotSequence
        // A worker can be ahead of a queued pipeline snapshot on the same Wi-Fi id.
        // Never pair its new StartHID with the previous transport's READY (or vice versa).
        val liveWifi = wifi?.takeIf {
            p.wifiIap2 == "READY_TRANSPORT" && hid.readyGeneration == it.generation &&
                readyCurrent(current.id, it.generation)
        }
        if (p.wifiIap2 == "WAIT_SESSION") return null
        current.observe(true, liveWifi)
        current.observe(false, bt)
        // Two bits each for Wi-Fi, Bluetooth and AirPlay. Read both iAP2
        // directions together so an edge racing this snapshot stays reportable.
        val air = (if (hid.next > 0) 1 else 0) or (if (hid.previous > 0) 2 else 0)
        val history = current.history or (air shl 4)
        val phase = when (p.wifiIap2) {
            "WAIT_PEER_LONG" -> if (hid.silentPeer && wifi?.generation == 0L && stillSilent(current.id)) p.wifiIap2 else null
            "READY_TRANSPORT" -> if (liveWifi != null) p.wifiIap2 else null
            "FAILED" -> p.wifiIap2
            "STOPPED" -> if (last != null || history != 0) p.wifiIap2 else return null
            else -> null
        } ?: if (last != null || history != 0) "NEGOTIATING" else return null
        val airEdges = Iap2TrackKeys.directions(air)
        val observation = Observation(phase, liveWifi?.generation, hid.descriptor, airEdges,
            liveWifi?.registration(current.started), bt?.registration(current.started), history)
        if (observation == last) return null
        val received = airEdges != "none" || observation.wifi?.let { it.edges != "none" } == true ||
            observation.bt?.let { it.edges != "none" } == true
        val ready = phase == "READY_TRANSPORT"
        val recovered = ready && hadGap
        // Only the first edge of each direction matters. Repeated RFCOMM re-entry
        // cannot consume the opportunity to record recovery or the first key.
        val emit = changes < 10 || recovered && !reportedRecovery || (history and reportedDirections.inv()) != 0 ||
            phase == "FAILED" && !reportedFailure || phase == "STOPPED" && !reportedStop
        last = observation
        changes++
        hadGap = hadGap || phase == "WAIT_PEER_LONG" || phase == "FAILED"
        reportedRecovery = reportedRecovery || recovered
        reportedFailure = reportedFailure || phase == "FAILED"
        reportedStop = reportedStop || phase == "STOPPED"
        reportedDirections = reportedDirections or history
        val status = when {
            received -> "track_edge_seen"
            history != 0 -> "track_edge_seen_earlier"
            (liveWifi != null && liveWifi.tracks != "none") || (bt != null && bt.tracks != "none") -> "track_registered_no_edge"
            hid.descriptor == "unknown" -> "airplay_descriptor_unknown"
            hid.descriptor != "none" -> "airplay_declared_no_edge"
            phase == "NEGOTIATING" -> "negotiating"
            phase == "STOPPED" -> "transport_stopped"
            !ready -> "handoff_gap_no_track_channel_seen"
            else -> "no_track_channel_seen"
        }
        return Report(emit, "wifi_id=${current.id} wifi_phase=$phase recovered=$recovered", status,
            "wifi_generation=${observation.wifiGeneration ?: "unobserved"} " +
            "airplay=${hid.descriptor} airplay_edges=$airEdges wifi_hid={${observation.wifi ?: "unobserved"}} " +
            "bt_hid={${observation.bt ?: "unobserved"}} $origin", history)
    }

    fun annotate(p: PipelineDiagnostics): PipelineDiagnostics {
        // A queued snapshot can reach the dashboard after the native reader has
        // already accepted a new handshake. Do not expose a retired READY or
        // suggest a missing first byte once ingress has started.
        val current = window
        val hid = p.bmwTrackHid
        // Desktop snapshots have no BMW HID. A late tagged snapshot still
        // belongs to the retired receiver even when no new window is armed.
        if (current == null && hid == null) return p
        if (hid == null || hid.wifiId != current?.id) {
            return p.copy(wifiIap2 = "WAIT_SESSION", bmwTrackHid = null, checkBmwBluetoothAddress = false)
        }
        val stale = when (p.wifiIap2) {
            "READY_TRANSPORT" -> hid.readyGeneration == null || !readyCurrent(hid.wifiId, hid.readyGeneration)
            "WAIT_PEER_LONG" -> !hid.silentPeer || !stillSilent(hid.wifiId)
            else -> false
        }
        if (stale) return p.copy(wifiIap2 = "LINK", checkBmwBluetoothAddress = false,
            bmwTrackHid = hid.copy(silentPeer = false, readyGeneration = null))
        // A 200 for disableBluetooth and even live type 110 video do not establish Wi-Fi iAP2.
        if (!discovery || invited || source != PhoneMacSource.GENERATED || matched ||
            !p.active || !p.recordAccepted || !p.controlReady || p.wifiIap2 != "WAIT_PEER_LONG") return p
        return p.copy(checkBmwBluetoothAddress = true)
    }

    private val origin =
        "discovery=$discovery invited=$invited identity=${source ?: "unknown"} controller_match_evidence=$matched " +
            "station_known=$stationKnown"

    fun summary(p: PipelineDiagnostics): String =
        "$origin wifi_phase=${p.wifiIap2} screen_phone=${p.screenOwned} " +
            "tcp_frames=${p.writtenFrames} check_bt_address=${p.checkBmwBluetoothAddress}"
}
