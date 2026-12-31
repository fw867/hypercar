package io.github.hypercar.session

import io.github.hypercar.iap2.RfcommStamp
import io.github.hypercar.iap2.RfcommTransport
import io.github.hypercar.iap2.BluetoothStep
import io.github.hypercar.iap2.Iap2TrackKeys
import io.github.hypercar.session.ConnectionDiagnostics.Stage
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class ConnectionDiagnosticsTest {
    @Test fun bmwMediaSnapshotFollowsTheEngineAndSurvivesLogRollover() {
        val journal = ConnectionDiagnostics { 1_000L }
        val id = journal.begin("manual", "bmw_id85")
        journal.engineStarted(id, 10, null, 1_000, 5_000)
        fun window(wifi: Long, owner: Long = 10, attempt: Long = id) =
            BmwHandoffDiagnostics.KeyWindow(wifi, 100, attempt, owner, null)
        val first = window(3)
        val waiting = BmwHandoffDiagnostics.Report(true, "wifi_id=3 wifi_phase=WAIT_PEER_LONG",
            "handoff_gap_no_track_channel_seen", "wifi_hid={unobserved}", 0)
        assertTrue(journal.bindBmwMedia(first))
        assertTrue(journal.bmwMedia(first, waiting))
        assertFalse(journal.bmwMedia(first, waiting))
        assertTrue(journal.mediaSummaries().values.single().contains("bmw_media=[wifi_id=3"))
        val ready = BmwHandoffDiagnostics.Report(true, "wifi_id=3 wifi_phase=READY_TRANSPORT",
            "no_track_channel_seen", "wifi_generation=1", 0)
        assertTrue(journal.bmwMedia(first, ready))
        assertFalse(journal.report().single().contains("WAIT_PEER_LONG"))
        assertTrue(first.observe(true, Iap2TrackKeys(nextAt = 101)))
        assertTrue(journal.mediaSummaries().values.single().contains("status=track_edge_seen_earlier"))
        assertTrue(journal.report().single().contains("wifi_seen=next"))
        val second = window(4)
        assertTrue(journal.bindBmwMedia(second))
        assertFalse(journal.retireBmwMedia(first))
        assertFalse(journal.bindBmwMedia(first))
        assertFalse(journal.bindBmwMedia(window(4)))
        assertFalse(journal.bmwMedia(first, waiting))
        first.observe(false, Iap2TrackKeys(previousAt = 102))
        second.observe(true, Iap2TrackKeys(nextAt = 103))
        assertTrue(journal.retireBmwMedia(second))
        assertFalse(journal.bmwMedia(second, ready))
        assertFalse(journal.report().single().contains("bmw_media="))
        assertFalse(journal.mediaSummaries().values.single().contains("bmw_media="))
        journal.engineStarted(id, 11, null, 2_000, 6_000)
        assertFalse(journal.bmwMedia(second, ready))
        assertFalse(journal.bindBmwMedia(window(5, 10)))
        assertFalse(journal.bindBmwMedia(window(5, 11, id - 1)))
        val latest = window(5, 11)
        assertTrue(journal.bindBmwMedia(latest))
        // The first key and the disconnect can both precede the next heartbeat.
        assertTrue(latest.observe(false, Iap2TrackKeys(previousAt = 103)))
        journal.finish(id, "ended", "disconnect")
        val frozen = journal.mediaSummaries().values.single()
        assertTrue(frozen.contains("bmw_media=[wifi_id=5 wifi_phase=UNSAMPLED"))
        assertTrue(frozen.contains("wifi_seen=none bt_seen=previous"))
        latest.observe(true, Iap2TrackKeys(nextAt = 104))
        assertFalse(journal.bmwMedia(latest, ready))
        assertEquals(frozen, journal.mediaSummaries().values.single())
        assertTrue(journal.report().single().contains("wifi_seen=none bt_seen=previous"))
    }

    @Test fun id9WifiVerificationRequiresAnActiveStreamAndPreservesOtherProfileRules() {
        for (id in listOf("bmw_id9", "bmw_id85", "bmw_id6", "generic", null)) {
            val tracked = id == "bmw_id9" || id == "bmw_id85"
            assertEquals(tracked, BmwWifiLossPolicy.tracksFeedback(id))
            assertEquals(tracked, BmwWifiLossPolicy.verify(id, true, false, true))
            assertEquals(id == "bmw_id9", BmwWifiLossPolicy.verify(id, true, true, false))
            assertFalse(BmwWifiLossPolicy.verify(id, false, true, false))
            assertFalse(BmwWifiLossPolicy.verify(id, true, false, false))
        }
    }

    @Test fun sourceDiagnosticsKeepOnlyMatchingAttemptAndEngineAcrossFeedbackRollovers() {
        val journal = ConnectionDiagnostics { 1_000L }
        val id = journal.begin("manual", "bmw_id9")
        journal.systemCarLifeSource(id, "com.samsung.android.carlink")
        journal.systemCarLifeSource(id - 1, "wrong")
        journal.engineStarted(id, 10, null, 1_000, 5_000, 42L)
        assertNull(journal.wifiLost(id, 43L, 10, 1002L, "wrong"))
        assertEquals(10L, journal.wifiLost(id, 42L, 10, 1003L, "source=specifier"))
        fun event(at: Int, kind: String, detail: String, engine: Long = 10) =
            journal.mediaEvent(id, engine, "MEDIA-TIMELINE: $at $kind $detail")
        assertFalse(event(1001, "source_video_packet", "source_attempt=${id}0 wrong"))
        assertFalse(event(1002, "source_video_sync", "source_attempt=$id wrong", 9))
        for (kind in listOf("source_video_packet", "source_video_reset", "source_video_sync", "source_round_end")) {
            assertTrue(event(1005, kind, "source_attempt=$id round=2"))
            assertFalse(event(1004, kind, "source_attempt=$id wrong"))
        }
        assertTrue(event(1007, "control_read_end", "RTSP#1 reason=peer_eof"))
        repeat(20) { event(1020 + it, "feedback_ok", "status=200") }
        val summary = journal.report().single()
        assertTrue(summary.contains("carlife_engine=com.samsung.android.carlink"))
        assertTrue(summary.contains("source=specifier"))
        assertFalse(summary.contains("wrong"))
        assertTrue(summary.contains("source_video_sync source_attempt=$id round=2"))
        assertTrue(summary.contains("source_video_reset source_attempt=$id round=2"))
        assertTrue(summary.contains("control_read_end RTSP#1 reason=peer_eof"))
    }

    @Test fun instrumentCountersIgnoreRetiredEnginesAndRespectClear() {
        val journal = ConnectionDiagnostics { 100L }
        val id = journal.begin("carwith", "toyota_wildlander")
        journal.engineStarted(id, 42, null, 100, 1000)
        assertFalse(journal.instrumentEvent(id, 41, InstrumentEvent.BtStart))
        assertTrue(journal.instrumentEvent(id, 42, InstrumentEvent.WifiStart))
        repeat(20) { journal.instrumentEvent(id, 42, InstrumentEvent.WifiWritten) }
        assertTrue(journal.mediaSummaries().values.single().contains("WifiStart=1 WifiWritten=20 BtStart=0"))
        journal.clearLogHistory()
        assertTrue(journal.mediaSummaries().isEmpty())
    }

    @Test fun standbyHandshakeAcrossPublicationIsCountedOnceAtEveryBoundary() {
        val steps = listOf(BluetoothStep.HANDSHAKE_START, BluetoothStep.FIRST_RX,
            BluetoothStep.FIRST_TX, BluetoothStep.HANDSHAKE_COMPLETE)
        for (split in 0..steps.size) {
            val journal = ConnectionDiagnostics { 100L }
            val socket = RfcommTransport(java.io.Closeable {})
            val arrival = RfcommStamp(0, 80, 7)
            socket.prepareStandbySteps(arrival, "AA", { true }, journal::bluetoothStep)
            val observe = socket.sessionSteps(arrival, RfcommStamp(0, 90), { true }, journal::bluetoothStep)
            steps.take(split).forEach(observe)
            val id = journal.begin("standby-iap2", "bmw_id85")
            val claim = RfcommStamp(id, 100, 7)
            socket.claimStandbySteps(claim, "aa")
            socket.claimStandbySteps(claim, "AA")
            steps.drop(split).forEach(observe)
            val line = journal.report().single()
            assertEquals(split > 0, line.contains("STANDBY_REPLAY=1"))
            steps.forEach { assertTrue("split=$split $line", line.contains("$it=1@0ms")) }
            val next = journal.begin("manual-retry", "bmw_id85")
            socket.claimStandbySteps(RfcommStamp(next, 100, 7), "AA")
            steps.forEach(observe)
            assertFalse(journal.report().last().contains("bluetooth_steps="))
        }
    }

    @Test fun concurrentStandbyFirstPacketAndClaimNeverLoseOrDoubleRecordThePacket() {
        repeat(32) {
            val journal = ConnectionDiagnostics { 100L }
            val socket = RfcommTransport(java.io.Closeable {})
            val arrival = RfcommStamp(0, 80, 7)
            socket.prepareStandbySteps(arrival, "AA", { true }, journal::bluetoothStep)
            val observe = socket.sessionSteps(arrival, RfcommStamp(0, 90), { true }, journal::bluetoothStep)
            val stamp = RfcommStamp(journal.begin("standby-iap2", "bmw_id85"), 100, 7)
            val start = CountDownLatch(1)
            val reader = thread(isDaemon = true) {
                start.await()
                observe(BluetoothStep.FIRST_RX)
            }
            start.countDown()
            socket.claimStandbySteps(stamp, "AA")
            reader.join(2000)
            assertFalse(reader.isAlive)
            assertTrue(journal.report().single().contains("FIRST_RX=1@0ms"))
        }
    }

    @Test fun standbyCannotPassATargetChangeReplacementOrSocketClose() {
        for (reason in listOf("target", "selection", "owner", "close")) {
            val journal = ConnectionDiagnostics { 100L }
            val socket = RfcommTransport(java.io.Closeable {})
            val arrival = RfcommStamp(0, 80, 7)
            var owner = true
            socket.prepareStandbySteps(arrival, "AA", { owner }, journal::bluetoothStep)
            val observe = socket.sessionSteps(arrival, RfcommStamp(0, 90), { owner }, journal::bluetoothStep)
            observe(BluetoothStep.FIRST_RX)
            if (reason == "close") socket.endIo()
            if (reason == "owner") owner = false
            val stamp = RfcommStamp(journal.begin("manual", "citroen_generic"), 100, 7)
            socket.claimStandbySteps(if (reason == "selection") stamp.copy(carSelection = 8) else stamp,
                if (reason == "target") "BB" else "AA")
            socket.claimStandbySteps(stamp, "AA")
            observe(BluetoothStep.HANDSHAKE_COMPLETE)
            assertFalse(reason, journal.report().single().contains("bluetooth_steps="))
        }
    }

    @Test fun delayedAdmissionAndDelayedCallbacksCannotBorrowTheNextAttempt() {
        val journal = ConnectionDiagnostics { 100L }
        val old = journal.captureRfcommStamp(100, journal.begin("manual", "citroen_generic"))
        val socket = RfcommTransport(java.io.Closeable {})
        val late = socket.sessionSteps(old, old, { true }, journal::bluetoothStep)
        val next = journal.captureRfcommStamp(100, journal.begin("retry", "citroen_generic"))
        val delayedAdmission = socket.sessionSteps(old, next, { true }, journal::bluetoothStep)
        val steps = listOf(BluetoothStep.HANDSHAKE_START, BluetoothStep.FIRST_TX,
            BluetoothStep.FIRST_RX, BluetoothStep.HANDSHAKE_COMPLETE)
        steps.forEach(late)
        steps.forEach(delayedAdmission)
        assertTrue(journal.report().none { "bluetooth_steps=" in it })

        // An unassigned standby socket can legitimately wake a paired receiver.
        val standby = RfcommTransport(java.io.Closeable {})
        val fresh = standby.sessionSteps(RfcommStamp(0, 90), next, { true }, journal::bluetoothStep)
        steps.forEach(fresh)
        val summary = journal.report().last()
        steps.forEach { assertTrue(summary.contains("$it=1@0ms")) }
    }

    @Test fun replacedOrClosingSocketCannotReportFirstIoOrHandshakeDuringTakeover() {
        val journal = ConnectionDiagnostics { 100L }
        val stamp = journal.captureRfcommStamp(100, journal.begin("manual", "bmw_id85"))
        var owner = true
        val old = RfcommTransport(java.io.Closeable {})
        val callback = old.sessionSteps(stamp, stamp, { owner }, journal::bluetoothStep)
        owner = false
        callback(BluetoothStep.FIRST_RX)
        callback(BluetoothStep.HANDSHAKE_COMPLETE)
        val closing = RfcommTransport(java.io.Closeable {})
        val inFlight = closing.sessionSteps(stamp, stamp, { true }, journal::bluetoothStep)
        closing.endIo()
        inFlight(BluetoothStep.FIRST_TX)
        inFlight(BluetoothStep.HANDSHAKE_COMPLETE)
        val current = RfcommTransport(java.io.Closeable {})
        val fresh = current.sessionSteps(stamp, stamp, { true }, journal::bluetoothStep)
        fresh(BluetoothStep.FIRST_RX)
        fresh(BluetoothStep.HANDSHAKE_COMPLETE)
        assertTrue(journal.report().single().contains("bluetooth_steps=[FIRST_RX=1@0ms,HANDSHAKE_COMPLETE=1@0ms]"))
    }

    @Test fun exportingTheJournalCannotHoldUpDialOrFirstPacketDiagnostics() {
        val journal = ConnectionDiagnostics { 20L }
        val id = journal.begin("manual", "citroen_generic")
        val done = CountDownLatch(1)
        // exportSnapshot holds this monitor while formatting the entire history.
        val worker = synchronized(journal) {
            val writer = thread(isDaemon = true) {
                val stamp = journal.captureRfcommStamp(20, id)
                journal.bluetoothStep(stamp, BluetoothStep.RFCOMM_CONNECT)
                journal.bluetoothStep(stamp, BluetoothStep.FIRST_RX)
                done.countDown()
            }
            assertTrue("Bluetooth blocked on export", done.await(2, TimeUnit.SECONDS))
            writer
        }
        worker.join()
        assertTrue(journal.report().single().contains("RFCOMM_CONNECT=1@0ms,FIRST_RX=1@0ms"))
    }

    @Test fun replacingAnAttemptAtTheSameUptimeRetiresItsPendingBluetoothEvents() {
        val journal = ConnectionDiagnostics { 100L }
        val id = journal.begin("manual", "citroen_generic")
        val old = journal.captureRfcommStamp(100, id)
        journal.bluetoothStep(old, BluetoothStep.RFCOMM_CONNECT)
        val next = journal.begin("manual", "citroen_generic")
        journal.bluetoothStep(old, BluetoothStep.FIRST_RX)
        journal.bluetoothStep(old, BluetoothStep.RFCOMM_CONNECTED)
        val fresh = journal.captureRfcommStamp(100, next)
        journal.bluetoothStep(fresh, BluetoothStep.FIRST_TX)
        val (a, b) = journal.report()
        assertTrue(a.contains("bluetooth_steps=[RFCOMM_CONNECT=1@0ms]"))
        assertTrue(b.contains("bluetooth_steps=[FIRST_TX=1@0ms]"))
        journal.finish(next, "STOPPED", "user")
        assertEquals(0L, journal.captureRfcommStamp(100, next).attempt)
    }

    @Test fun inboundAndOutboundObservationsAreCountedAcrossConcurrentSnapshots() {
        val journal = ConnectionDiagnostics { 100L }
        val stamp = RfcommStamp(journal.begin("manual", "citroen_generic"), 100)
        val start = CountDownLatch(1)
        val workers = listOf(BluetoothStep.INBOUND, BluetoothStep.RFCOMM_CONNECT).map { step ->
            thread(isDaemon = true) {
                start.await()
                repeat(500) { journal.bluetoothStep(stamp, step) }
            }
        }
        start.countDown()
        repeat(50) { journal.exportSnapshot() }
        workers.forEach { it.join(2_000); assertFalse(it.isAlive) }
        val line = journal.report().single()
        assertTrue(line.contains("INBOUND=500@0ms"))
        assertTrue(line.contains("RFCOMM_CONNECT=500@0ms"))
    }

    @Test fun bluetoothEvidenceSurvivesWithoutDetailedLogsAndDoesNotInventAHandshake() {
        var now = 100L
        val journal = ConnectionDiagnostics { now }
        val id = journal.begin("manual", "citroen_generic")
        journal.mark(id, Stage.BLUETOOTH_LISTENING)
        val stamp = journal.captureRfcommStamp(now, id)
        journal.bluetoothStep(stamp, BluetoothStep.AUTO)
        journal.bluetoothStep(stamp, BluetoothStep.SDP_TIMEOUT)
        now = 120
        repeat(30) { journal.bluetoothStep(stamp, BluetoothStep.NO_CANDIDATE) }
        journal.bluetoothStep(stamp, BluetoothStep.RFCOMM_CONNECT)
        journal.bluetoothStep(stamp, BluetoothStep.CONNECT_FAILED)
        journal.finish(id, "STOPPED", "user")
        val line = journal.exportSnapshot().first.single()
        assertTrue(line.contains("SDP_TIMEOUT=1@0ms"))
        assertTrue(line.contains("NO_CANDIDATE=30@20ms"))
        assertTrue(line.contains("CONNECT_FAILED=1@20ms"))
        assertTrue(line.contains("last=BLUETOOTH_LISTENING"))
        assertTrue(line.contains("classic_iap2_started=false"))
        assertFalse(line.contains("RFCOMM_CONNECTED"))
    }

    @Test fun lateBluetoothObservationsCannotRewriteAClosedOrNewAttempt() {
        val journal = ConnectionDiagnostics { 20L }
        val old = journal.begin("manual", "citroen_generic")
        val stamp = RfcommStamp(old, 20L)
        journal.finish(old, "STOPPED", "user")
        journal.bluetoothStep(stamp, BluetoothStep.CONNECT_FAILED)
        val next = journal.begin("manual", "citroen_generic")
        journal.bluetoothStep(stamp, BluetoothStep.RFCOMM_CONNECTED)
        journal.bluetoothStep(RfcommStamp(next, 19L), BluetoothStep.SDP_TIMEOUT)
        journal.bluetoothStep(RfcommStamp(next, 20L), BluetoothStep.SELECTED_BONDED)
        val (previous, current) = journal.report()
        assertFalse(previous.contains("bluetooth_steps="))
        assertTrue(current.contains("bluetooth_steps=[SELECTED_BONDED=1@0ms]"))
        assertFalse(current.contains("RFCOMM_CONNECTED"))
        assertFalse(current.contains("SDP_TIMEOUT"))
    }

    @Test fun socketAndFirstWriteDoNotImplyIncomingBytesOrCompletedHandshake() {
        val journal = ConnectionDiagnostics { 100L }
        val id = journal.begin("manual", "citroen_generic")
        val stamp = RfcommStamp(id, 100)
        journal.recordAcl("00:11:22:33:44:55", true, 100)
        journal.recordAcl("00:11:22:33:44:55", false, 100)
        for (step in listOf(BluetoothStep.RFCOMM_CONNECTED, BluetoothStep.HANDSHAKE_START, BluetoothStep.FIRST_TX)) {
            journal.bluetoothStep(stamp, step)
        }
        val line = journal.report().single()
        assertTrue(line.contains("acl_peers_up=1 acl_peers_down=1"))
        assertFalse(line.contains("00:11:22:33:44:55"))
        assertTrue(line.contains("FIRST_TX=1@0ms"))
        assertFalse(line.contains("FIRST_RX"))
        assertFalse(line.contains("HANDSHAKE_COMPLETE"))
        assertTrue(line.contains("iap2_parameters=false"))
    }

    @Test fun aDiscoverabilityFallbackRequiresTheSamePhysicalAclEdge() {
        val journal = ConnectionDiagnostics { 100L }
        journal.recordLiveAcl("AA", true, 90)
        journal.recordLiveAcl("BB", true, 91)
        val first = requireNotNull(journal.liveAclConnection("aa", 90))
        assertTrue(journal.isLiveAclConnection("AA", first))

        journal.recordLiveAcl("AA", false, 101)
        assertFalse(journal.isLiveAclConnection("AA", first))
        journal.recordLiveAcl("AA", true, 102)
        val second = requireNotNull(journal.liveAclConnection("AA", 102))
        assertNotSame(first, second)
        assertFalse(journal.isLiveAclConnection("AA", first))
        assertNull(journal.liveAclConnection("AA", 90))

        journal.clearLiveAcl()
        journal.recordLiveAcl("AA", true, 102)
        assertFalse(journal.isLiveAclConnection("AA", second))
    }

    @Test fun duplicateConnectReportsAuthorizeEitherTimestampAfterEligibilityChanges() {
        val journal = ConnectionDiagnostics { 100L }
        journal.recordLiveAcl("AA", true, 90)
        // The earlier report might have been received before discoverability was eligible.
        journal.recordLiveAcl("AA", true, 94)
        val fromDuplicate = requireNotNull(journal.liveAclConnection("AA", 94))
        assertSame(fromDuplicate, journal.liveAclConnection("AA", 90))
        journal.recordLiveAcl("AA", true, 99)
        assertTrue(journal.isLiveAclConnection("AA", fromDuplicate))
        assertSame(fromDuplicate, journal.liveAclConnection("AA", 99))
    }

    @Test fun delayedReportsForAnOlderAclCannotReplaceTheReconnectedLink() {
        val journal = ConnectionDiagnostics { 100L }
        journal.recordLiveAcl("AA", true, 90)
        val first = requireNotNull(journal.liveAclConnection("AA", 90))
        journal.recordLiveAcl("AA", false, 95)
        journal.recordLiveAcl("AA", true, 96)
        val reconnected = requireNotNull(journal.liveAclConnection("AA", 96))
        journal.recordLiveAcl("AA", true, 93)
        journal.recordLiveAcl("AA", false, 94)

        assertTrue(journal.isLiveAclConnection("AA", reconnected))
        assertFalse(journal.isLiveAclConnection("AA", first))
        assertNull(journal.liveAclConnection("AA", 93))
    }

    @Test fun anUnclaimedPhysicalAclCanReturnAfterAnotherPeerDisplacesItsTicket() {
        val journal = ConnectionDiagnostics { 0L }
        journal.recordLiveAcl("AA", true, 100L)
        val first = checkNotNull(journal.liveAclConnection("AA", 100L))
        assertTrue(journal.canCaptureAclDiscoverability("AA", first))

        journal.recordLiveAcl("BB", true, 200L)
        val replacement = checkNotNull(journal.liveAclConnection("BB", 200L))
        assertTrue(journal.canCaptureAclDiscoverability("BB", replacement))
        journal.recordLiveAcl("AA", true, 500L)
        val returned = checkNotNull(journal.liveAclConnection("AA", 500L))
        assertSame(first, returned)
        assertTrue(journal.canCaptureAclDiscoverability("AA", returned))
        val ticket = AclDiscoverabilityTicket("AA", returned.firstReportAt, null, "bmw_id85", 1)
        assertTrue(ticket.isFresh(10_099L, null, "bmw_id85", 1))
        assertFalse(ticket.isFresh(10_100L, null, "bmw_id85", 1))
        assertFalse(journal.takeAclDiscoverability("AA", returned) { ticket.take(42) })
        assertTrue(journal.canCaptureAclDiscoverability("AA", returned))
        ticket.assign(42)
        assertTrue(journal.takeAclDiscoverability("AA", returned) { ticket.take(42) })
    }

    @Test fun duplicateConnectedAfterTheFirstWindowCannotClaimDiscoverabilityAgain() {
        val journal = ConnectionDiagnostics { 0L }
        journal.recordLiveAcl("AA", true, 100L)
        val first = checkNotNull(journal.liveAclConnection("AA", 100L))
        val ticket = AclDiscoverabilityTicket("AA", first.firstReportAt, null, "bmw_id85", 1)
        ticket.assign(42)
        assertTrue(journal.takeAclDiscoverability("AA", first) { ticket.take(42) })

        journal.recordLiveAcl("AA", true, 35_100L)
        val duplicate = checkNotNull(journal.liveAclConnection("AA", 35_100L))
        assertSame(first, duplicate)
        assertEquals(100L, duplicate.firstReportAt)
        assertFalse(journal.canCaptureAclDiscoverability("AA", duplicate))
        assertFalse(journal.takeAclDiscoverability("AA", duplicate) { error("Link already claimed") })

        journal.recordLiveAcl("AA", false, 36_000L)
        journal.recordLiveAcl("AA", true, 40_000L)
        val reconnect = checkNotNull(journal.liveAclConnection("AA", 40_000L))
        assertFalse(journal.isLiveAclConnection("AA", first))
        assertFalse(journal.takeAclDiscoverability("AA", first) { error("Link was replaced") })
        assertTrue(journal.canCaptureAclDiscoverability("AA", reconnect))
        val newTicket = AclDiscoverabilityTicket("AA", reconnect.firstReportAt, null, "bmw_id85", 1)
        newTicket.assign(42)
        assertTrue(journal.takeAclDiscoverability("AA", reconnect) { newTicket.take(42) })
    }

    @Test fun liveAclSurvivesManualAttemptsUntilThePeerDisconnectsOrBluetoothResets() {
        val journal = ConnectionDiagnostics { 100L }
        journal.recordLiveAcl("AA", true, 90L)
        journal.recordLiveAcl("BB", true, 91L)
        val manual = journal.begin("manual", "bmw_id6")
        assertEquals("本轮尚未观察到车机 ACL 连入", journal.aclObservation(manual, "AA"))
        assertEquals(true, journal.liveAclConnected("aa"))
        journal.finish(manual, "stopped", "")
        assertNull(journal.connectedAclPeer(journal.begin("manual", "bmw_id6")))
        assertEquals(true, journal.liveAclConnected("AA"))

        journal.recordLiveAcl("AA", false, 101L)
        journal.recordLiveAcl("AA", true, 99L)
        assertEquals(false, journal.liveAclConnected("AA"))
        assertEquals(true, journal.liveAclConnected("BB"))

        journal.clearLiveAcl()
        assertNull(journal.liveAclConnected("AA"))
        assertNull(journal.liveAclConnected("BB"))
    }

    @Test fun hotspotSelectionCanUseAnAclArrivingDuringTheRoundOnlyWhileItIsUnambiguous() {
        val journal = ConnectionDiagnostics { 100L }
        val attempt = journal.begin("manual", "bmw_id85")
        journal.recordAcl("AA", true, 101)
        assertEquals("AA", journal.connectedAclPeer(attempt))
        assertNull(journal.currentAclWakePeer(attempt))
        journal.recordAcl("BB", true, 102)
        assertNull(journal.connectedAclPeer(attempt))
        journal.recordAcl("AA", false, 103)
        assertEquals("BB", journal.connectedAclPeer(attempt))
        journal.finish(attempt, "done", "")
        assertNull(journal.connectedAclPeer(attempt))
        assertNull(journal.connectedAclPeer(journal.begin("manual", "bmw_id85")))
    }

    @Test fun inboundWaitUsesOnlyTheLatestAclObservationFromThisAttempt() {
        var now = 1_000L
        val journal = ConnectionDiagnostics { now }
        val peer = "AA"
        val first = journal.begin("manual", "bmw_id85")
        assertEquals("本轮尚未观察到车机 ACL 连入", journal.aclObservation(first))
        assertEquals(first, journal.recordAcl(peer, true, 1_001L))
        assertEquals("本轮最近观察到车机 ACL 连入", journal.aclObservation(first))
        journal.recordAcl(peer, false, 1_010L)
        journal.recordAcl(peer, true, 1_005L)
        assertEquals("本轮最近观察到车机 ACL 断开", journal.aclObservation(first))
        journal.recordAcl(peer, true, 1_010L)
        assertEquals("本轮最近观察到车机 ACL 断开", journal.aclObservation(first))
        journal.recordAcl(peer, true, 1_020L)
        assertEquals("本轮最近观察到车机 ACL 连入", journal.aclObservation(first))
        now = 1_040L
        val next = journal.begin("manual", "bmw_id85")
        assertNull(journal.recordAcl(peer, true, 1_030L))
        assertEquals("本轮尚未观察到车机 ACL 连入", journal.aclObservation(next))
    }

    @Test fun aclEventsFromAnotherCarCannotReplaceTheSelectedCarsStatus() {
        val journal = ConnectionDiagnostics { 1_000L }
        val attempt = journal.begin("manual", "bmw_id85")
        journal.recordAcl("AA", true, 1_010L)
        journal.recordAcl("BB", false, 1_020L)
        assertEquals("AA", journal.connectedAclPeer(attempt))
        assertEquals("本轮最近观察到车机 ACL 连入", journal.aclObservation(attempt, "aa"))
        assertEquals("本轮最近观察到车机 ACL 断开", journal.aclObservation(attempt, "BB"))
        assertEquals("本轮尚未观察到车机 ACL 连入", journal.aclObservation(attempt, "CC"))
        assertEquals("本轮观察到多台车机的 ACL，当前对端尚未确认", journal.aclObservation(attempt))
        journal.finish(attempt, "done", "")
        assertNull(journal.connectedAclPeer(attempt))
    }

    @Test fun profileDropIsRecordedWithoutEndingTheAttempt() {
        val journal = ConnectionDiagnostics { 1_000L }
        val attempt = journal.begin("manual", "bmw_id85")
        journal.recordAcl("AA", true, 1_010L)
        assertEquals(attempt, journal.recordAcl("AA", false, 1_020L, profileDrop = true))
        assertEquals("本轮最近观察到车机 ACL 断开（应用主动降级）", journal.aclObservation(attempt, "AA"))
    }

    @Test fun videoRecoverySurvivesFeedbackRolloverAndRoutineEventsLimitPersistence() {
        val journal = ConnectionDiagnostics { 1_000L }
        val attempt = journal.begin("manual", "bmw_id85")
        journal.engineStarted(attempt, 2, null, 1_000, 5_000)
        fun event(at: Long, kind: String) = journal.mediaEvent(attempt, 2,
            "MEDIA-TIMELINE: $at $kind conn=42")
        for (kind in listOf("screen_keepalive_write", "video_write_slow", "video_write_end")) {
            assertTrue(kind, event(1001, kind))
            assertFalse(kind, event(1002, kind))
        }
        repeat(20) { event(2000L + it, "feedback_ok") }
        val summary = journal.mediaSummaries().values.single()
        assertTrue(summary.contains("1002ms video_write_end conn=42"))
    }

    @Test fun firstMediaOfferAndAcceptedFallbackSurviveFeedbackRolloverOnlyInTheirEngine() {
        val journal = ConnectionDiagnostics { 1_000L }
        val attempt = journal.begin("manual", "denso_outback")
        journal.engineStarted(attempt, 2, null, 1_000, 5_000)
        fun setup(kind: String, codec: String, engine: Long = 2) = journal.mediaEvent(attempt, engine,
            "MEDIA-TIMELINE: 1002 media_setup_$kind codec=$codec audioLatencyMs=135 latencySource=receiver")
        assertFalse(setup("offer", "stale", 1))
        assertTrue(setup("offer", "Pcm"))
        assertFalse(setup("offer", "Aac"))
        assertTrue(setup("ready", "Aac"))
        assertFalse(setup("ready", "later"))
        repeat(32) { journal.mediaEvent(attempt, 2, "MEDIA-TIMELINE: ${1100 + it} feedback_ok ok") }
        val summary = journal.mediaSummaries().values.single()
        assertTrue(summary, summary.contains("media_setup_offer codec=Pcm"))
        assertTrue(summary, summary.contains("media_setup_ready codec=Aac audioLatencyMs=135 latencySource=receiver"))
        journal.engineStarted(attempt, 3, null, 2_000, 6_000)
        assertFalse(setup("ready", "late"))
        assertTrue(journal.mediaSummaries().isEmpty())
        journal.clearLogHistory()
        assertFalse(journal.mediaEvent(attempt, 3, "MEDIA-TIMELINE: 2001 media_setup_offer codec=Pcm"))
    }

    @Test fun overlappingRequestsAndRepeatedNumbersOnNewScreenSurviveFeedbackRollover() {
        val journal = ConnectionDiagnostics { 1_000L }
        val attempt = journal.begin("manual", "bmw_id85")
        journal.engineStarted(attempt, 2, null, 1_000, 5_000)
        fun event(at: Long, kind: String, details: String) = journal.mediaEvent(attempt, 2,
            "MEDIA-TIMELINE: $at $kind $details")
        val old = "conn=42 request=1"
        val next = "conn=43 request=1"
        event(1001, "keyframe_request", old)
        event(1002, "keyframe_source_sync", old)
        event(1004, "keyframe_tcp_write", old)
        event(1003, "keyframe_sender_sync", old)
        event(1005, "keyframe_request", next)
        event(1006, "keyframe_request", "conn=43 request=2")
        event(1007, "keyframe_source_sync", next)
        repeat(20) { event(2000L + it, "feedback_ok", "status=200") }
        val summary = journal.mediaSummaries().values.single()
        for (stage in listOf("request", "source_sync", "sender_sync", "tcp_write")) {
            assertTrue(summary, summary.contains("keyframe_$stage $old"))
        }
        assertTrue(summary.contains("keyframe_request $next"))
        assertTrue(summary.contains("keyframe_source_sync $next"))
        assertFalse(summary.contains("keyframe_tcp_write $next"))

        event(2100, "keyframe_request", "conn=44 request=1")
        event(2101, "keyframe_request", "conn=44 request=2")
        val capped = journal.mediaSummaries().values.single()
        assertFalse(capped.contains(old))
        assertTrue(capped.contains("keyframe_request $next"))
        assertTrue(capped.contains("keyframe_request conn=44 request=2"))
    }

    @Test fun id9EofCorrelatesOnlyCurrentSourceRoundAndSetup() {
        fun report(profile: String): String {
            val journal = ConnectionDiagnostics { 1_000L }
            val id = journal.begin("reconnect", "$profile remote=false activation=true outbound=true profileGuard=false")
            journal.engineStarted(id, 10, null, 1_000, 5_000)
            fun event(at: Int, detail: String, engine: Long = 10) =
                journal.mediaEvent(id, engine, "MEDIA-TIMELINE: $at $detail")
            event(1001, "source_channels_ready source_attempt=$id round=1")
            event(1002, "source_video_sync source_attempt=$id round=1")
            event(1003, "source_channels_ready source_attempt=$id round=2")
            event(1004, "source_video_sync source_attempt=${id+1} round=2")
            event(1010, "media_setup_offer RTSP#7 type=103")
            event(1015, "media_setup_ready RTSP#7 type=103", 11)
            event(1027, "control_read_end RTSP#7 reason=eof")
            event(1030, "source_video_sync source_attempt=$id round=2")
            return journal.report().single()
        }
        val summary = report("bmw_id9")
        assertTrue(summary, summary.contains("id9_disconnect=[round=2 sync=false setup=unconfirmed offer_to_end=17ms"))
        assertFalse(report("bmw_id85").contains("id9_disconnect="))
        assertFalse(report("bmw_id9_other").contains("id9_disconnect="))
    }

    @Test fun id9LateReadyCannotConfirmOrDisplaceTheCurrentFormat() {
        fun summary(confirmed: Boolean): String {
            val journal = ConnectionDiagnostics { 1_000L }
            val id = journal.begin("manual", "bmw_id9")
            journal.engineStarted(id, 12, null, 1_000, 5_000)
            fun event(at: Long, detail: String) =
                journal.mediaEvent(id, 12, "MEDIA-TIMELINE: $at $detail")
            event(1001, "media_setup_offer RTSP#5 type=100 codec=Pcm controlPortPresent=false")
            event(1002, "media_setup_offer RTSP#5 type=103 codec=Aac controlPortPresent=false")
            if (confirmed) event(1003, "media_setup_ready RTSP#5 type=103 codec=Aac controlPortPresent=true")
            event(1004, "media_setup_ready RTSP#5 type=100 codec=Pcm controlPortPresent=true")
            if (confirmed) event(1005, "media_setup_ready RTSP#4 type=103 codec=Aac controlPortPresent=true")
            event(1006, "control_read_end RTSP#5 reason=peer_eof")
            return journal.mediaSummaries().values.single()
        }
        assertTrue("setup=unconfirmed offer_to_end=4ms" in summary(false))
        assertTrue("setup=ready offer_to_end=4ms" in summary(true))
    }

    @Test fun id9ClosesWithTheLastOfferForTheSameTransportAndAStablePipelineSample() {
        val journal = ConnectionDiagnostics { 1_000L }
        val id = journal.begin("manual", "bmw_id9 remote=false")
        journal.engineStarted(id, 12, null, 1_000, 5_000)
        fun event(at: Long, detail: String) = journal.mediaEvent(id, 12,
            "MEDIA-TIMELINE: $at $detail", io.github.hypercar.core.PipelineDiagnostics(recordAccepted = true,
                wifiIap2 = "READY_TRANSPORT", writtenFrames = 19))
        event(1001, "source_channels_ready source_attempt=$id round=3")
        event(1002, "source_video_sync source_attempt=$id round=3")
        event(1003, "media_setup_offer RTSP#5 type=100")
        event(1020, "media_setup_offer RTSP#5 type=103")
        event(1021, "media_setup_ready RTSP#5 type=103")
        event(1022, "control_read_end RTSP#5 reason=peer_eof")
        event(1020, "control_read_end RTSP#6 reason=stale")
        val text = journal.mediaSummaries().values.single()
        assertTrue(text, "round=3 sync=true setup=ready offer_to_end=2ms" in text)
        assertTrue(text, "record=true wifi_iap2=READY_TRANSPORT video_written=19" in text)
        assertTrue(text, "media_setup_offer RTSP#5 type=100" in text)
        journal.engineStarted(id, 13, null, 1_030, 5_030)
        assertFalse(event(1031, "control_read_end RTSP#5 reason=peer_eof"))
        assertFalse(journal.report().single().contains("id9_disconnect"))
    }

    @Test fun mediaSummaryKeepsFirstFrameTouchAndFeedbackFailuresWhenRecentEntriesRollOver() {
        val journal = ConnectionDiagnostics { 1_000L }
        val first = journal.begin("manual", "bmw_id9")
        journal.engineStarted(first, 10, null, 1_000, 5_000)
        fun event(at: Int, detail: String, engine: Long = 10) =
            journal.mediaEvent(first, engine, "MEDIA-TIMELINE: $at $detail")
        event(1_002, "hid_touch_in RTSP#3 bytes=6 mapped=false")
        event(1_001, "first_video_written socket_write")
        event(1_003, "feedback_timeout RTSP#2 CSeq=20")
        event(1_004, "feedback_error RTSP#2 CSeq=21 control_closed")
        event(1_005, "feedback_error WRONG_ENGINE", 11)
        for (n in 1..20) event(1_010 + n, "feedback_ok RTSP#2 CSeq=${21 + n} status=200")
        val line = journal.report().single()
        assertTrue(line.indexOf("1001ms first_video_written") in 0 until line.indexOf("1002ms hid_touch_in"))
        assertTrue(line.contains("1003ms feedback_timeout RTSP#2 CSeq=20"))
        assertTrue(line.contains("1004ms feedback_error RTSP#2 CSeq=21"))
        assertTrue(line.contains("feedback_ok RTSP#2 CSeq=41"))
        assertFalse(line.contains("feedback_ok RTSP#2 CSeq=23"))
        assertFalse(line.contains("WRONG_ENGINE"))
        val next = journal.begin("manual", "other")
        journal.engineStarted(next, 11, null, 2_000, 6_000)
        assertFalse(journal.report().last().contains("media_timeline"))
    }

    @Test fun aclTriggerKeepsPreAttemptTimeAndDelayedForwardCannotOverwriteNewerEdge() {
        var now = 80L
        val journal = ConnectionDiagnostics { now }
        val wake = ConnectionDiagnostics.AclWake("AA", now)
        assertNull(journal.recordAcl("AA", true, now))
        now = 100L
        val attempt = journal.begin("acl", "bmw_id85", aclWake = wake)
        assertEquals(wake.peer, journal.currentAclWakePeer(attempt))
        now = 140L
        journal.recordAcl("AA", false, now)
        now = 150L
        journal.recordAcl("AA", true, now)
        assertNull(journal.recordAcl("AA", true, wake.observedAt))
        assertNull(journal.currentAclWakePeer(attempt))
        assertEquals("本轮最近观察到车机 ACL 连入", journal.aclObservation(attempt, "AA"))
    }

    @Test fun missedAclWakeCannotBeReplayedAfterAnotherAttemptStartsAndEnds() {
        var now = 80L
        val journal = ConnectionDiagnostics { now }
        val wake = ConnectionDiagnostics.AclWake("AA", now)
        journal.recordAcl("AA", true, now)
        now = 100L
        val manual = journal.begin("manual", "bmw_id85")
        now = 110L
        journal.recordAcl("AA", true, now)
        now = 120L
        journal.finish(manual, "STOPPED", "manual retry")
        assertNull(journal.recordAcl("AA", true, 115L))
        now = 130L
        val next = journal.begin("acl", "bmw_id85", aclWake = wake)
        assertEquals("本轮尚未观察到车机 ACL 连入", journal.aclObservation(next, "AA"))
    }

    @Test fun idleWakeRequiresMatchingPeerAndTheLatestStillConnectedEdge() {
        var now = 80L
        val journal = ConnectionDiagnostics { now }
        val stale = ConnectionDiagnostics.AclWake("AA", now)
        journal.recordAcl("AA", true, now)
        journal.recordAcl("AA", false, 85L)
        journal.recordAcl("BB", true, 80L)
        now = 100L
        val next = journal.begin("acl", "bmw_id85", aclWake = stale)
        assertEquals("本轮尚未观察到车机 ACL 连入", journal.aclObservation(next))
        assertNull(journal.currentAclWakePeer(next))
    }

    @Test fun cacheCanOnlyUseTheAdmittedWakeWhileItStillDescribesThisAttempt() {
        var now = 80L
        val journal = ConnectionDiagnostics { now }
        val first = "10:11:12:13:14:15"
        val second = "20:21:22:23:24:25"
        val wake = ConnectionDiagnostics.AclWake(first, now)
        journal.recordAcl(first, true, now)
        now = 100L
        val attempt = journal.begin("acl", "bmw_id85", aclWake = wake)
        assertEquals(first, journal.currentAclWakePeer(attempt))
        journal.recordAcl(second, true, 105L)
        assertNull(journal.currentAclWakePeer(attempt))
        journal.recordAcl(second, false, 110L)
        journal.recordAcl(first, false, 111L)
        assertNull(journal.currentAclWakePeer(attempt))
        journal.recordAcl(first, true, 120L)
        assertNull(journal.currentAclWakePeer(attempt))
        now = 130L
        val next = journal.begin("manual", "bmw_id85", aclWake = wake)
        assertNull(journal.currentAclWakePeer(next))
        assertNull(journal.currentAclWakePeer(attempt))
    }

    @Test fun aDelayedDisconnectCanRetireAnInheritedWakeWithoutReplayingOtherOldEdges() {
        var now = 100L
        val journal = ConnectionDiagnostics { now }
        val peer = "10:11:12:13:14:15"
        val wake = ConnectionDiagnostics.AclWake(peer, now)
        journal.recordAcl(peer, true, now)
        now = 120L
        val attempt = journal.begin("acl", "bmw_id85", aclWake = wake)
        assertNull(journal.recordAcl("20:21:22:23:24:25", false, 110L))
        assertNull(journal.recordAcl(peer, false, 99L))
        assertEquals(peer, journal.currentAclWakePeer(attempt))
        journal.recordAcl(peer, false, 110L)
        assertNull(journal.currentAclWakePeer(attempt))
        assertNull(journal.recordAcl(peer, true, 115L))
        assertNull(journal.currentAclWakePeer(attempt))
    }

    @Test fun lateTeardownEnrichesOnlyFinishedRowAndKeepsLastSampleWhenSocketAlreadyRetired() {
        val journal = ConnectionDiagnostics { 0L }
        val first = journal.begin("manual", "bmw_id85")
        journal.engineStarted(first, 7, "AA", 90, 1500)
        journal.eventChannel(first, 7, 20, 100, "open", "")
        journal.videoSample(first, 7, "sampled_ms=150 rtt_us=4500")
        journal.finish(first, "STOPPED", "user")
        val next = journal.begin("retry", "bmw_id85")
        journal.engineStarted(next, 8, "AA", 190, 1600)
        journal.eventChannel(first, 7, 20, 200, "local_close", "")
        journal.videoSample(next, 7, "stale_tcp")
        val (old, fresh) = journal.report()
        assertTrue(old.contains("event_close=[local_close]") && old.contains("reason=user"))
        assertTrue(old.contains("sampled_ms=150"))
        assertTrue(fresh.contains("video_tcp=[unknown]") && fresh.contains("event_close=[unknown]"))
    }

    @Test fun firstInboundIsNotReentryAndPreAirplayRepeatBelongsOnlyToThisAttemptAndPeer() {
        val journal = ConnectionDiagnostics { 0L }
        val id = journal.begin("retry", "bmw_id85", 100)
        journal.rfcommAccepted(id, "AA", 98)
        journal.rfcommAccepted(id, "AA", 120)
        journal.rfcommAccepted(id, "BB", 125)
        journal.rfcommAccepted(id, "AA", 135)
        journal.engineStarted(id, 1, "AA", 150, 9000)
        assertTrue(journal.report().single().contains("rfcomm_reentry_ms=135"))
        journal.engineStarted(id, 2, "AA", 220, 9070)
        journal.rfcommAccepted(id, "AA", 215)
        journal.rfcommAccepted(id, "AA", 225)
        assertTrue(journal.report().single().contains("rfcomm_reentry_ms=unknown"))
    }

    @Test fun disconnectEvidenceIsScopedToAttemptEnginePeerAndFirstClose() {
        val journal = ConnectionDiagnostics { 0L }
        val first = journal.begin("manual", "bmw_id85")
        journal.engineStarted(first, 7, "AA", 90, 1500)
        journal.eventChannel(first, 7, 20, 100, "open", "")
        journal.rfcommAccepted(first, "BB", 130)
        journal.rfcommAccepted(first, "aa", 99)
        assertTrue(journal.report().single().contains("rfcomm_reentry_ms=unknown"))
        journal.rfcommAccepted(first, "aa", 140)
        journal.rfcommAccepted(first, "AA", 130)
        journal.eventChannel(first, 7, 20, 155, "peer_eof", "sampled_ms=150 rtt_us=4500")
        journal.finish(first, "STOPPED", "事件通道关闭")
        val second = journal.begin("retry", "bmw_id85")
        journal.engineStarted(second, 8, "AA", 90, 1500)
        journal.eventChannel(first, 7, 20, 180, "local_close", "")
        journal.eventChannel(second, 7, 20, 180, "local_close", "")
        val (old, fresh) = journal.report()
        for (field in listOf("event_rtsp=20","event_close_ms=155","peer_eof","sampled_ms=150","rfcomm_reentry_ms=140"))
            assertTrue(old, old.contains(field))
        assertFalse(fresh.contains("peer_eof"))
        journal.engineStarted(second, 9, "AA", 90, 1500)
        journal.eventChannel(second, 8, 21, 200, "read_error", "")
        assertTrue(journal.report().last().contains("event_rtsp=unknown"))
    }

    @Test fun linkObservationsKeepFirstAndLatestEdgesOnTheOwningEngine() {
        val journal = ConnectionDiagnostics { 0L }
        val active = journal.begin("manual", "bmw_id85")
        journal.engineStarted(active, 7, "AA", 100, 1_500, networkHandle = 31)
        journal.eventChannel(active, 7, 20, 110, "open", "")
        journal.rfcommAccepted(active, "AA", 140)
        val radio = ConnectionDiagnostics.WifiRadioReading("baseline", null, 5_220, -69)

        assertFalse(journal.ctrlInvitationReceived(active, 8, 31, 120, "wrong-engine"))
        assertFalse(journal.ctrlInvitationReceived(active, 7, 31, 99, "too-early"))
        val firstRadio = checkNotNull(journal.wifiRadio(active, 31, 130, radio))
        assertTrue(journal.ctrlInvitationReceived(active, 7, 31, 145, "same-network"))
        val samples = List(12) { i -> checkNotNull(journal.wifiRadio(active, 31, 146L + i, radio.copy(capabilities = "sample-$i"))) }
        val lastRadio = samples.last()
        assertNull(journal.wifiRadio(active, 31, 149, radio.copy(capabilities = "stale-callback")))
        journal.eventChannel(active, 7, 20, 160, "peer_eof", "")
        assertEquals(7L, journal.wifiLost(active, 31, 7, 161, "network-monitor"))
        journal.finish(active, "STOPPED", "事件通道关闭", endedUptime = 162)
        val next = journal.begin("retry", "bmw_id85")
        journal.engineStarted(next, 8, "AA", 175, 1_600, networkHandle = 31)
        assertFalse(journal.ctrlInvitationReceived(active, 7, 31, 180, "old-attempt"))

        val timeline = "link_timeline=[130ms wifi_radio ${firstRadio.detail} | 145ms live_ctrl_invite same-network | " +
            "157ms wifi_radio ${lastRadio.detail} | 161ms wifi_lost network-monitor]"
        assertTrue(journal.report().first().contains(timeline))
        assertTrue(journal.report().first().contains("event_close_ms=160"))
        val saved = journal.mediaSummaries().values.single()
        assertTrue(saved.contains(timeline))
        assertTrue(saved.contains("rfcomm_reentry_ms=140"))
        assertFalse(journal.report().last().contains("link_timeline="))
    }

    @Test fun wifiBaselineReceivedBeforeTheEngineIsSeededOnlyOnTheSameNetwork() {
        val journal = ConnectionDiagnostics { 0L }
        val attempt = journal.begin("manual", "bmw_id85")
        val reading = ConnectionDiagnostics.WifiRadioReading("validated=false", "11:22:33:44:55:66", 5_220, -69)
        assertNull(journal.wifiRadio(attempt, 31, 95, reading))
        assertNull(journal.engineStarted(attempt, 7, "AA", 100, 1_500, networkHandle = 32))
        val baseline = checkNotNull(journal.engineStarted(attempt, 8, "AA", 140, 1_540, networkHandle = 31))
        assertEquals(8L, baseline.engine)
        assertEquals(140L, baseline.at)
        assertTrue(baseline.detail.contains("sample_uptime_ms=95"))
        assertTrue(baseline.detail.contains("rssi_dbm=-69 frequency_mhz=5220"))
        assertFalse(journal.report().last().contains(reading.bssid!!))
        assertNull(journal.wifiRadio(attempt, 31, 150, reading))
        val roam = checkNotNull(journal.wifiRadio(attempt, 31, 160, reading.copy(bssid = "11:22:33:44:55:77")))
        assertTrue(roam.detail.contains("bssid_changed=true"))
    }

    @Test fun lateWifiLossEnrichesTheStoppedEngineWithinItsOwnNetworkAndAttempt() {
        var now = 100L
        val journal = ConnectionDiagnostics { now }
        val attempt = journal.begin("manual", "bmw_id85")
        journal.engineStarted(attempt, 7, "AA", 10, 1_500, networkHandle = 31)
        journal.eventChannel(attempt, 7, 1, 20, "peer_eof", "")
        now = 115
        journal.finish(attempt, "STOPPED", "EOF")
        now = 125
        assertNull(journal.wifiLost(attempt, 32, 7, 26, "other network"))
        assertNull(journal.wifiLost(attempt, 31, 8, 26, "other engine"))
        assertEquals(7L, journal.wifiLost(attempt, 31, 0, 26, "source=session_monitor"))
        assertTrue(journal.mediaSummaries().values.single().contains("26ms wifi_lost source=session_monitor"))
        now = 5_000
        assertNull(journal.wifiLost(attempt, 31, 0, 30, "too late"))
        val next = journal.begin("retry", "bmw_id85")
        journal.engineStarted(next, 8, "AA", 31, 1_800, networkHandle = 31)
        assertNull(journal.wifiLost(attempt, 31, 0, 36, "previous attempt"))
        assertFalse(journal.report().last().contains("wifi_lost"))
    }

    @Test fun liveCtrlHeadKeepsItsReceiptTimeEvenWhenTheEngineClosesBeforeItIsLogged() {
        val journal = ConnectionDiagnostics { 100L }
        val attempt = journal.begin("manual", "bmw_id85")
        journal.engineStarted(attempt, 7, "AA", 10, 1_500, networkHandle = 31)
        journal.eventChannel(attempt, 7, 1, 30, "peer_eof", "")
        journal.finish(attempt, "STOPPED", "EOF", endedUptime = 31)
        val next = journal.begin("retry", "bmw_id85", startedUptime = 40)
        journal.engineStarted(next, 8, "AA", 41, 1_531, networkHandle = 31)

        assertFalse(journal.ctrlInvitationReceived(attempt, 7, 32, 29, "other network"))
        assertFalse(journal.ctrlInvitationReceived(attempt, 8, 31, 29, "other engine"))
        assertFalse(journal.ctrlInvitationReceived(attempt, 7, 31, 31, "after EOF"))
        assertTrue(journal.ctrlInvitationReceived(attempt, 7, 31, 29, "phase=head_received"))
        assertTrue(journal.mediaSummaries().values.single().contains("29ms live_ctrl_invite phase=head_received"))
        assertFalse(journal.report().last().contains("live_ctrl_invite"))
    }

    @Test fun wifiLossKeepsTheOnLostTimeInsteadOfTheLaterJournalWriteTime() {
        var now = 101L
        val journal = ConnectionDiagnostics { now }
        val attempt = journal.begin("manual", "bmw_id85")
        journal.engineStarted(attempt, 7, "AA", 10, 1_500, networkHandle = 31)
        val receivedUptime = 19L
        journal.eventChannel(attempt, 7, 1, 20, "peer_eof", "")
        journal.finish(attempt, "STOPPED", "EOF")
        assertEquals(7L, journal.wifiLost(attempt, 31, 7, 25, "source=session_monitor"))
        now = 180
        assertEquals(7L, journal.wifiLost(attempt, 31, 7, receivedUptime, "source=specifier"))
        val row = journal.mediaSummaries().values.single()
        assertTrue(row.contains("event_close_ms=20"))
        assertTrue(row.contains("19ms wifi_lost source=specifier | 25ms wifi_lost source=session_monitor"))
    }

    @Test fun recordAcceptedButResourceDeclarationClosedIsNotStreaming() {
        var now = 0L
        val journal = ConnectionDiagnostics { now }
        val id = journal.begin("manual", "bmw")
        journal.mark(id, Stage.RECORD)
        now = 4
        journal.mark(id, Stage.WAITING_INVITATION, "control EOF after RECORD")
        val waiting = journal.report().single()
        assertTrue(waiting.contains("record=true invite=false"))
        assertTrue(waiting.contains("outcome=WAITING_INVITATION"))
        assertFalse(waiting.contains("RESOURCES_ACCEPTED@"))
        journal.mark(id, Stage.CTRL_INVITED)
        journal.mark(id, Stage.RESOURCES_ACCEPTED)
        journal.mark(id, Stage.CONTROL_READY)
        assertTrue(journal.report().single().contains("outcome=CONTROL_READY"))
        journal.mark(id, Stage.FIRST_VIDEO_FRAME)
        assertTrue(journal.report().single().contains("outcome=VIDEO_WRITING"))
        journal.mark(id, Stage.CONTROL_READY)
        assertTrue(journal.report().single().contains("outcome=VIDEO_WRITING"))
        assertTrue(journal.report().single().contains("receiver_display=unknown"))
    }

    @Test fun registeredAndRepeatedInvitesDoNotClaimRecordOrRestartAttempt() {
        var now = 100L
        val journal = ConnectionDiagnostics { now }
        val id = journal.begin("known-wifi", "bmw activation=true")
        now += 20; journal.mark(id, Stage.CTRL_REGISTERED)
        now += 10; journal.mark(id, Stage.CTRL_INVITED)
        now += 10; journal.mark(id, Stage.CTRL_INVITED)
        val report = journal.report().single()
        assertTrue(report.contains("outcome=WAITING"))
        assertTrue(report.contains("record=false invite=true"))
        assertTrue(report.contains("CTRL_INVITED@30ms"))
        assertEquals(1, Regex("CTRL_INVITED@").findAll(report).count())
    }

    @Test fun tcpHeadAndAckDoNotImplyInvitationAndStaleCallbacksDoNotFillNewRound() {
        var now = 100L
        val journal = ConnectionDiagnostics { now }
        val old = journal.begin("known-wifi", "bmw_id85", 90)
        now += 5; journal.rfcommAccepted(old, "AA", 91)
        now += 5; journal.mark(old, Stage.CTRL_TCP_ACCEPTED)
        now += 5; journal.mark(old, Stage.CTRL_INVITE_HEAD)
        now += 5; journal.mark(old, Stage.CTRL_INVITE_ACK)
        val active = journal.begin("retry", "bmw_id85", 112)
        journal.mark(old, Stage.CTRL_INVITED)
        journal.rfcommAccepted(active, "AA", 91)
        val (first, second) = journal.report()
        assertTrue(first, first.contains("BT_INBOUND_ADMITTED@5ms,CTRL_TCP_ACCEPTED@10ms,CTRL_INVITE_HEAD@15ms,CTRL_INVITE_ACK@20ms"))
        assertTrue(first.contains("invite=false"))
        assertTrue(second.contains("milestones=[REQUESTED@0ms]"))
    }

    @Test fun admissionAcrossWarmRestartRecordsTheNewStageWithoutBorrowingAnOldAccept() {
        var now = 100L
        val journal = ConnectionDiagnostics { now }
        val old = journal.begin("manual", "bmw_id85", 100)
        val accepted = journal.captureRfcommStamp(110, old)
        now = 120L
        val next = journal.begin("manual-retry", "bmw_id85", 120)
        assertEquals(RfcommStamp(0, 119), journal.captureRfcommStamp(119, next))
        assertEquals(RfcommStamp(0, 121), journal.captureRfcommStamp(121, old))
        now = 125L
        val admitted = journal.captureRfcommStamp(125, next)
        journal.rfcommAdmitted("AA", accepted, admitted)
        assertEquals(old, accepted.attempt)
        assertEquals(110L, accepted.uptime)
        assertEquals(next, admitted.attempt)
        journal.engineStarted(next, 42, "AA", 130, 1_000)
        val line = journal.report().last()
        assertTrue(line.contains("BT_INBOUND_ADMITTED@5ms"))
        assertTrue(line.contains("rfcomm_reentry_ms=unknown"))
    }

    @Test fun waitingForCtrlTcpTracksOnlyTheCurrentListenerAndAttempt() {
        val journal = ConnectionDiagnostics { 0L }
        val id = journal.begin("manual", "bmw_id85")
        assertFalse(journal.isWaitingForCtrlTcp(id))

        journal.mark(id, Stage.CTRL_REGISTERED, "36037")
        assertTrue(journal.isWaitingForCtrlTcp(id))
        journal.mark(id, Stage.CTRL_TCP_ACCEPTED)
        assertFalse(journal.isWaitingForCtrlTcp(id))

        journal.newCtrlEpoch(id)
        assertFalse(journal.isWaitingForCtrlTcp(id))
        journal.mark(id, Stage.CTRL_REGISTERED, "38919")
        assertTrue(journal.isWaitingForCtrlTcp(id))
        journal.finish(id, "STOPPED", "user")
        assertFalse(journal.isWaitingForCtrlTcp(id))
    }

    @Test fun staleCallbacksAndDuplicateFinishCannotChangeNewRound() {
        var now = 0L
        val j = ConnectionDiagnostics { now }
        val old = j.begin("manual", "bmw")
        now = 50
        val active = j.begin("retry", "bmw")
        j.mark(old, Stage.RECORD)
        j.finish(old, "FAILED", "late EOF")
        j.mark(active, Stage.RECORD)
        j.finish(active, "STOPPED", "user")
        j.mark(active, Stage.CTRL_INVITED)
        j.finish(active, "FAILED", "duplicate EOF")
        assertTrue(j.report().first().contains("outcome=SUPERSEDED"))
        assertTrue(j.report().last().contains("outcome=STOPPED"))
        assertTrue(j.report().last().contains("record=true invite=false"))
        assertFalse(j.report().last().contains("duplicate EOF"))
    }

    @Test fun recordIsActiveUntilARealStopAndHistoryIsBounded() {
        var now = 1L
        val j = ConnectionDiagnostics { now }
        repeat(12) { now++; j.begin("manual", "bmw") }
        assertEquals(8, j.report().size)
        j.mark(12, Stage.RECORD)
        assertTrue(j.report().last().contains("outcome=ACTIVATING"))
        now += 10
        j.finish(12, "STOPPED", "user\nstop")
        val report = j.report().last()
        now += 1000
        assertEquals(report, j.report().last())
        assertFalse(report.contains('\n'))
    }
}
