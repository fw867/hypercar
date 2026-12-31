package io.github.hypercar.session

import io.github.hypercar.core.PipelineDiagnostics
import io.github.hypercar.iap2.Iap2TrackKeys
import io.github.hypercar.settings.PhoneMacSource
import org.junit.Assert.*
import org.junit.Test

class BmwHandoffDiagnosticsTest {
    private val waiting = PipelineDiagnostics(generation = 1, active = true, controlReady = true,
        recordAccepted = true, screenOwned = true, writtenFrames = 271, wifiIap2 = "WAIT_PEER_LONG")

    private fun evidence(discovery: Boolean = true, invited: Boolean = false,
        source: PhoneMacSource? = PhoneMacSource.GENERATED, matched: Boolean = false) =
        BmwHandoffDiagnostics(discovery, invited, source, matched, stationKnown = false)

    private val noKeys = Iap2TrackKeys()
    private val hid = PipelineDiagnostics.BmwTrackHid(3, "none", 0, 0, true)
    private fun sample(sequence: Long, air: PipelineDiagnostics.BmwTrackHid = hid,
                       phase: String = "WAIT_PEER_LONG") =
        waiting.copy(snapshotSequence = sequence, wifiIap2 = phase, bmwTrackHid =
            if (phase == "READY_TRANSPORT") air.copy(silentPeer = false, readyGeneration = air.readyGeneration ?: 0L)
            else air)

    @Test fun silentPeerAndBluetoothDeclarationAloneAreNotAWorkingTrackChannel() {
        val trace = evidence(source = PhoneMacSource.EXPLICIT)
        trace.bindWifi(3, 100)
        val declaration = Iap2TrackKeys(declared = 1)
        assertNull(trace.mediaSummary(sample(1, phase = "WAIT_PEER"), noKeys, declaration))
        assertNull(trace.mediaSummary(sample(2, hid.copy(silentPeer = false)), noKeys, declaration))
        assertFalse(trace.annotate(sample(2, hid.copy(silentPeer = false))).checkBmwBluetoothAddress)
        assertNull(trace.mediaSummary(sample(3).copy(recordAccepted = false), noKeys, declaration))
        assertNull(trace.mediaSummary(sample(4).copy(controlReady = false), noKeys, declaration))
        assertNull(trace.mediaSummary(sample(5), null, declaration))
        val report = requireNotNull(trace.mediaSummary(sample(6), noKeys, declaration))
        assertTrue(report.emit)
        assertTrue(report.summary.contains("status=handoff_gap_no_track_channel_seen"))
        assertTrue(report.summary.contains("bt_hid={declared=1,registered=0,tracks=none,edges=none}"))
        assertFalse(trace.annotate(sample(6)).checkBmwBluetoothAddress)
        assertNull(trace.mediaSummary(sample(7).copy(writtenFrames = 1000), noKeys, declaration))
        assertNull(trace.mediaSummary(sample(5, hid.copy(next = 1)), noKeys, declaration))
    }

    @Test fun registrationAndAirplayEdgesAreDistinctAndRecoveryDoesNotRequireANewScreen() {
        val trace = evidence(invited = true)
        trace.bindWifi(3, 100)
        fun status(p: PipelineDiagnostics, bt: Iap2TrackKeys? = null) =
            requireNotNull(trace.mediaSummary(p, noKeys, bt)).summary
        assertTrue(status(sample(1, hid.copy(descriptor = "unknown"))).contains("airplay_descriptor_unknown"))
        assertTrue(status(sample(2, hid.copy(descriptor = "next"))).contains("airplay_declared_no_edge"))
        val active = Iap2TrackKeys(1, 1, "both", nextAt = 99)
        assertTrue(status(sample(3), active).contains("track_registered_no_edge"))
        assertTrue(status(sample(4), active.copy(nextAt = 100)).contains("track_edge_seen"))
        val direct = hid.copy(descriptor = "unknown", previous = 1)
        assertTrue(status(sample(5, direct)).contains("airplay_edges=previous"))
        assertNull(trace.mediaSummary(sample(6, direct.copy(previous = 2)), noKeys, null))
        val ready = status(sample(7, direct, "READY_TRANSPORT").copy(screenOwned = false))
        assertTrue(ready.contains("recovered=true status=track_edge_seen"))
    }

    @Test fun oldWifiSessionAndOldBluetoothPressCannotColorANewHandoff() {
        val trace = evidence()
        assertNull(trace.mediaSummary(sample(1), noKeys, null))
        assertTrue(trace.bindWifi(3, 100))
        assertTrue(trace.mediaSummary(sample(2, hid.copy(next = 1)), noKeys, null)!!.summary.contains("track_edge_seen"))
        var boundaries = 0
        assertTrue(trace.bindWifi(4, 200) { boundaries++ })
        assertFalse(trace.bindWifi(3, 150) { boundaries++ })
        assertFalse(trace.bindWifi(4, 210) { boundaries++ })
        assertEquals(1, boundaries)
        assertNull(trace.mediaSummary(sample(20, hid.copy(next = 2)), noKeys, null))
        assertFalse(trace.annotate(sample(20)).checkBmwBluetoothAddress)
        val retired = trace.annotate(sample(21, hid.copy(next = 1), "READY_TRANSPORT"))
        assertEquals("WAIT_SESSION", retired.wifiIap2)
        assertNull(retired.bmwTrackHid)
        assertTrue(trace.annotate(sample(3, hid.copy(wifiId = 4))).checkBmwBluetoothAddress)
        val current = sample(3, hid.copy(wifiId = 4), "FAILED")
        val failed = trace.mediaSummary(current, null, Iap2TrackKeys(previousAt = 199))!!.summary
        assertTrue(failed.contains("wifi_phase=FAILED"))
        assertTrue(failed.contains("session_track_seen=false"))
        assertTrue(failed.contains("wifi_hid={unobserved}"))
    }

    @Test fun repeatedBluetoothReentryCannotExhaustTheRecoveryAndFirstEdgeReports() {
        val trace = evidence()
        trace.bindWifi(3, 100)
        val events = (1L..40L).map {
            trace.mediaSummary(sample(it), noKeys, if (it % 2 == 0L) null else Iap2TrackKeys(1))!!
        }
        assertEquals(10, events.count { it.emit })
        val live = sample(41, phase = "READY_TRANSPORT")
        assertTrue(trace.mediaSummary(live, noKeys, null)!!.emit)
        val press = Iap2TrackKeys(1, 1, "both", previousAt = 500)
        val report = trace.mediaSummary(live.copy(snapshotSequence = 42), press, null)!!
        assertTrue(report.emit)
        assertTrue(report.summary.contains("wifi_hid={declared=1,registered=1,tracks=both,edges=previous}"))
        assertNull(trace.mediaSummary(live.copy(snapshotSequence = 43), press.copy(previousAt = 550), null))
        val stopped = trace.mediaSummary(sample(44, phase = "STOPPED"), press, null)!!
        assertTrue(stopped.emit)
        assertTrue(stopped.summary.contains("wifi_hid={unobserved}"))
        assertTrue(stopped.summary.contains("status=track_edge_seen_earlier"))
        assertNull(trace.mediaSummary(sample(45, phase = "STOPPED"), null, null))
        val bt = press.copy(nextAt = 560)
        assertTrue(trace.mediaSummary(sample(46, phase = "LINK"), null, press)!!.emit)
        assertTrue(trace.mediaSummary(sample(47, phase = "LINK"), null, bt)!!.emit)
        assertFalse(trace.mediaSummary(sample(48, phase = "LINK"), null, null)!!.emit)
        assertFalse(trace.mediaSummary(sample(49, phase = "LINK"), null, bt)!!.emit)
        assertTrue(trace.mediaSummary(live.copy(snapshotSequence = 50), bt, null)!!.emit)
        val failure = sample(51, phase = "FAILED")
        assertTrue(trace.mediaSummary(failure, null, null)!!.emit)
        assertFalse(trace.mediaSummary(failure.copy(snapshotSequence = 52), null, noKeys)!!.emit)
        assertTrue(trace.bindWifi(4, 200))
        val replacement = sample(53, hid.copy(wifiId = 4))
        for (seq in 53L..64L) trace.mediaSummary(replacement.copy(snapshotSequence = seq), noKeys,
            if (seq % 2 == 0L) null else noKeys)
        assertTrue(trace.mediaSummary(replacement.copy(snapshotSequence = 65, wifiIap2 = "FAILED"), null, null)!!.emit)
    }

    @Test fun ingressCanRevokeQueuedSilenceAndReadyBeforeWorkerGenerationChanges() {
        var silent = true
        var ready = false
        val trace = BmwHandoffDiagnostics(true, false, PhoneMacSource.GENERATED, false, false,
            readyCurrent = { id, generation -> ready && id == 3L && generation == 0L },
            stillSilent = { id -> silent && id == 3L })
        trace.bindWifi(3, 100)
        assertNotNull(trace.mediaSummary(sample(1), noKeys, null))
        silent = false
        assertFalse(trace.annotate(sample(2)).checkBmwBluetoothAddress)
        assertEquals("LINK", trace.annotate(sample(2)).wifiIap2)
        val stale = Iap2TrackKeys(1, 1, "next", nextAt = 101)
        val waiting = trace.mediaSummary(sample(2), stale, null)!!.summary
        assertTrue(waiting.contains("wifi_phase=NEGOTIATING"))
        assertNull(trace.mediaSummary(sample(3, phase = "READY_TRANSPORT"), stale, null))
        ready = true
        val live = trace.mediaSummary(sample(4, phase = "READY_TRANSPORT"), noKeys, null)!!.summary
        assertTrue(live.contains("recovered=true status=no_track_channel_seen"))
        ready = false
        val delayed = trace.annotate(sample(5, phase = "READY_TRANSPORT"))
        assertEquals("LINK", delayed.wifiIap2)
        assertNull(requireNotNull(delayed.bmwTrackHid).readyGeneration)
        val reset = trace.mediaSummary(sample(5, phase = "READY_TRANSPORT"), stale, null)!!.summary
        assertTrue(reset.contains("wifi_phase=NEGOTIATING"))
        assertTrue(reset.contains("wifi_hid={unobserved}"))
        assertTrue(reset.contains("session_track_seen=false"))
    }

    @Test fun keyBeforeFirstHeartbeatSurvivesImmediateResetAsHistoryOnly() {
        val trace = evidence()
        trace.bindWifi(3, 100)
        val window = requireNotNull(trace.window)
        assertFalse(window.observe(true, Iap2TrackKeys(nextAt = 99)))
        assertTrue(window.observe(true, Iap2TrackKeys(nextAt = 101)))
        assertFalse(window.observe(true, Iap2TrackKeys(nextAt = 102)))
        val report = trace.mediaSummary(sample(1, phase = "LINK"), null, null)!!.summary
        assertTrue(report.contains("status=track_edge_seen_earlier"))
        assertTrue(report.contains("wifi_hid={unobserved}"))
        assertTrue(report.contains("wifi_seen=next bt_seen=none"))
    }

    @Test fun delayedReadyRequiresTheSameTransportGenerationAndClearsStaleRegistration() {
        val trace = evidence()
        trace.bindWifi(3, 100)
        val old = Iap2TrackKeys(1, 1, "both", nextAt = 110)
        val replacement = Iap2TrackKeys(generation = 1)
        val waiting = trace.mediaSummary(sample(1), old, null)!!.summary
        assertTrue(waiting.contains("wifi_hid={unobserved}"))
        assertTrue(waiting.contains("session_track_seen=false"))
        val stale = sample(2, phase = "READY_TRANSPORT")
        val crossing = trace.mediaSummary(stale, replacement, null)!!.summary
        assertTrue(crossing.contains("wifi_phase=NEGOTIATING"))
        assertFalse(crossing.contains("recovered=true"))
        val ready = sample(3, hid.copy(readyGeneration = 1), "READY_TRANSPORT")
        assertNull(trace.mediaSummary(ready, old, null))
        val current = trace.mediaSummary(ready.copy(snapshotSequence = 4), replacement, null)!!.summary
        assertTrue(current.contains("recovered=true status=no_track_channel_seen"))
        assertTrue(current.contains("wifi_generation=1"))
        assertTrue(current.contains("session_track_seen=false"))
        val reset = trace.mediaSummary(sample(5, phase = "LINK"), old, null)!!.summary
        assertTrue(reset.contains("wifi_hid={unobserved}"))
        assertTrue(reset.contains("wifi_seen=none"))
        assertNull(trace.mediaSummary(ready, old, null))
        val failed = trace.mediaSummary(sample(6, phase = "FAILED"), old, null)!!.summary
        assertTrue(failed.contains("status=handoff_gap_no_track_channel_seen"))
        assertTrue(failed.contains("wifi_hid={unobserved}"))
    }

    @Test fun linkResetBetweenSamplesKeepsHistoricalEdgesWithoutClaimingCurrentRegistration() {
        val trace = evidence()
        trace.bindWifi(3, 100)
        val previous = requireNotNull(trace.window)
        previous.observe(false, Iap2TrackKeys(1, 1, "both", previousAt = 101))
        val gap = trace.mediaSummary(sample(1), noKeys, null)!!.summary
        assertTrue(gap.contains("status=track_edge_seen_earlier"))
        assertTrue(gap.contains("bt_hid={unobserved}"))
        assertTrue(gap.contains("bt_seen=previous"))
        val negotiating = trace.mediaSummary(sample(2, phase = "LINK"), noKeys, null)!!.summary
        assertTrue(negotiating.contains("wifi_phase=NEGOTIATING"))
        assertNull(trace.mediaSummary(sample(3, phase = "IDENTIFICATION"), noKeys, null))
        trace.bindWifi(4, 200)
        previous.observe(true, Iap2TrackKeys(nextAt = 201))
        val fresh = trace.mediaSummary(sample(4, hid.copy(wifiId = 4)), noKeys, null)!!.summary
        assertTrue(fresh.contains("session_track_seen=false wifi_seen=none bt_seen=none"))
    }

    @Test fun desktopReplacementCannotArmOrReviveThePreviousHandoff() {
        val trace = evidence()
        var boundaries = 0
        assertTrue(trace.bindWifi(3, 100) { boundaries++ })
        val old = requireNotNull(trace.window)
        assertTrue(trace.bindWifi(4, 200, enabled = false) { boundaries++ })
        assertNull(trace.window)
        assertFalse(trace.bindWifi(3, 300) { boundaries++ })
        assertFalse(trace.bindWifi(4, 400) { boundaries++ })
        assertEquals(1, boundaries)
        assertSame(waiting, trace.annotate(waiting))
        val late = trace.annotate(sample(2, phase = "READY_TRANSPORT"))
        assertEquals("WAIT_SESSION", late.wifiIap2)
        assertNull(late.bmwTrackHid)
        old.observe(false, Iap2TrackKeys(nextAt = 501))
        assertNull(trace.mediaSummary(sample(1), noKeys, null))
        assertTrue(trace.bindWifi(5, 500) { boundaries++ })
        assertEquals(2, boundaries)
        assertEquals(0, requireNotNull(trace.window).history)
        assertEquals("WAIT_SESSION", trace.annotate(waiting).wifiIap2)
        assertFalse(trace.annotate(waiting).checkBmwBluetoothAddress)
    }

    @Test fun videoAndScreenChangesAreNotWifiAuthenticationOrAReclaimTrigger() {
        val trace = evidence()
        trace.bindWifi(3)
        val live = sample(1)
        assertEquals(live.copy(checkBmwBluetoothAddress = true), trace.annotate(live))
        val taken = live.copy(screenOwned = false, videoStream = "WAIT_OWNERSHIP", writtenFrames = 322)
        assertEquals(taken.copy(checkBmwBluetoothAddress = true), trace.annotate(taken))
        assertTrue(trace.summary(trace.annotate(taken)).contains("screen_phone=false tcp_frames=322"))
    }

    @Test fun noHintForInvitedCachedOrVerifiedConnectionsOrAfterWifiRecovery() {
        for (other in listOf(evidence(discovery = false), evidence(invited = true), evidence(matched = true),
                evidence(source = PhoneMacSource.HARDWARE), evidence(source = PhoneMacSource.EXPLICIT),
                evidence(source = null))) {
            other.bindWifi(3)
            val p = sample(1)
            assertSame(p, other.annotate(p))
        }
        val trace = evidence()
        trace.bindWifi(3)
        for (p in listOf(sample(1).copy(active = false), sample(2).copy(recordAccepted = false),
                sample(3).copy(controlReady = false), sample(4, phase = "WAIT_PEER"),
                sample(5, phase = "CHALLENGE"), sample(6, phase = "READY_TRANSPORT"))) {
            assertSame(p, trace.annotate(p))
        }
    }
}
