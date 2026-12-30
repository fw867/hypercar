package io.github.hypercar.iap2

import io.github.hypercar.core.HudGuidanceStatus
import io.github.hypercar.navigation.AmapAutoNavigationState
import io.github.hypercar.navigation.BaiduGuidance
import io.github.hypercar.navigation.BaiduRoute
import io.github.hypercar.navigation.HudSignal
import io.github.hypercar.navigation.AmapTrafficSignal
import io.github.hypercar.R
import io.github.hypercar.navigation.NavigationCue
import io.github.hypercar.navigation.NavigationLane
import io.github.hypercar.navigation.UpcomingNavigationManeuver
import org.junit.Assert.*
import org.junit.Test

class RouteGuidanceSessionTest {
    @Test fun hft1StatusOnlyWithdrawalCannotHideATripWhoseEtaJustArrived() {
        val session = RouteGuidanceSession(hft1 = true) {}
        session.declareReceiveSupport(true, maneuverTextLimits = mapOf(
            7 to Iap2Messages.GuidanceTextLimits(null, null, null, maneuverCapacity = 0)))
        session.handle(start(7))
        var live = cue.copy(estimatedArrivalEpochSeconds = null)
        val pending = session.queuedUpdates(0, true, live, liveCue = { true to live }).single()
        assertArrayEquals(byteArrayOf(0), fields(pending.frame)[1])
        assertTrue(pending.canStart())
        live = cue
        assertFalse(pending.liveSourceAllowsFirstWrite!!.invoke())
        session.refreshLaneSource(true, live)
        assertFalse(pending.canStart())
        pending.onDiscarded!!.invoke()
        assertArrayEquals(byteArrayOf(1), fields(session.updates(1, true, live).single())[1])
    }

    @Test fun hft1StatusOnlySubscriptionCannotActivateJunctionOnlyGuidance() {
        val session = RouteGuidanceSession(hft1 = true) {}
        session.declareReceiveSupport(true, maneuverTextLimits = mapOf(
            7 to Iap2Messages.GuidanceTextLimits(null, null, null, maneuverCapacity = 0)))
        session.handle(start(7))
        val partial = cue.copy(remainingDistanceMeters = null, estimatedArrivalEpochSeconds = null)
        assertArrayEquals(byteArrayOf(0), fields(session.updates(0, true, partial).single())[1])
        assertEquals(HudGuidanceStatus.WAIT_TRIP, session.hudStatus)
        session.handle(start(8))
        val packets = session.updates(1000, true, partial)
        assertEquals(1, packets.count { it.messageId == 0x5202 })
        assertArrayEquals(byteArrayOf(1), fields(packets.last())[1])
    }

    @Test fun hft1CanPublishOnlyTheKnownJunctionWithoutInventingTripFields() {
        val turn = cue.copy(maneuver = 50, distanceMeters = 33, nextRoad = "测试路",
            estimatedArrivalEpochSeconds = null, remainingDistanceMeters = null, routeGeneration = 7)
        val session = RouteGuidanceSession(hft1 = true) {}
        assertTrue(session.updates(0, true, turn).isEmpty())
        session.handle(start(7))
        val packets = session.updates(1000, true, turn)
        assertEquals(listOf(0x5202, 0x5201), packets.map { it.messageId })
        assertArrayEquals(byteArrayOf(50), fields(packets.first())[3])
        assertEquals("测试路", fields(packets.first()).getValue(4).dropLast(1).toByteArray().decodeToString())
        val status = fields(packets.last())
        assertArrayEquals(byteArrayOf(1), status[1])
        assertArrayEquals(Iap2Csm.u32Bytes(33), status[10])
        assertTrue((5..9).none { it in status })
        val complete = turn.copy(estimatedArrivalEpochSeconds = 2_000_000, remainingDistanceMeters = 3500)
        val upgraded = session.updates(2000, true, complete).single { it.messageId == 0x5201 }
        assertArrayEquals(Iap2Csm.u32Bytes(3500), fields(upgraded)[7])
        // Losing totals clears the receiver cache before resuming junction-only guidance.
        assertArrayEquals(byteArrayOf(0), fields(session.updates(3000, true, turn).single())[1])
        assertEquals(listOf(0x5202, 0x5201), session.updates(4000, true, turn).map { it.messageId })
        assertArrayEquals(byteArrayOf(0), fields(session.updates(5000, true, null).single())[1])
    }

    @Test fun hft1PartialGuidanceNeedsARealTurnAndCannotSurviveRouteRetirement() {
        val turn = cue.copy(remainingDistanceMeters = null, estimatedArrivalEpochSeconds = null, routeGeneration = 7)
        for (bad in listOf(turn.copy(maneuver = null), turn.copy(distanceMeters = null),
                turn.copy(distanceMeters = 0), turn.copy(instruction = ""))) {
            val session = RouteGuidanceSession(hft1 = true) {}
            session.handle(start(7))
            assertArrayEquals(byteArrayOf(0), fields(session.updates(0, true, bad).single())[1])
        }
        val session = RouteGuidanceSession(hft1 = true) {}
        session.declareReceiveSupport(true, maneuverSupported = false)
        session.handle(start(7))
        assertArrayEquals(byteArrayOf(0), fields(session.updates(0, true, turn).single())[1])
        session.declareReceiveSupport(true, maneuverSupported = true)
        var live = turn
        val queued = session.queuedUpdates(1000, true, turn, liveCue = { true to live })
        assertEquals(2, queued.size)
        live = turn.copy(routeGeneration = 8)
        assertTrue(queued.none { it.liveSourceAllowsFirstWrite!!.invoke() })
    }

    @Test fun invalidPreviewDistanceCannotWrapOrHideThePrimaryRoad() {
        for (meters in listOf(-3L, 0x1_0000_0000L)) {
            val session = RouteGuidanceSession(ccnc = true) {}
            session.declareReceiveSupport(true, maneuverTextLimits = mapOf(
                42 to Iap2Messages.GuidanceTextLimits(null, null, 10, maneuverCapacity = 2)))
            session.handle(start(42))
            val live = cue.copy(instruction = "右转 御窑路", nextRoad = "御窑路",
                generatedTurnLabel = R.string.car_turn_right,
                upcomingManeuver = UpcomingNavigationManeuver(1, 6, meters, "环岛", 0))
            val pending = session.queuedUpdates(0, true, live, liveCue = { true to live })
            assertEquals(listOf(0x5202, 0x5201), pending.map { it.frame.messageId })
            assertTrue(pending.all { it.canStart() })
            assertEquals("御窑路", label(pending.first().frame))
            assertArrayEquals(byteArrayOf(0, 0), fields(pending.last().frame)[0x0d])
        }
    }

    @Test fun ccncRoundsOnlyTheKilometerLabelLeavingRawMetersAndUnitsIntact() {
        fun status(ccnc: Boolean, meters: Long) = fields(RouteGuidanceSession(ccnc = ccnc) {}
            .also { it.handle(start(42)) }
            .updates(0, true, cue.copy(remainingDistanceMeters = meters, distanceMeters = 1234))
            .single { it.messageId == 0x5201 })
        for ((meters, expected) in listOf(4791L to "4.8", 4750L to "4.8", 4749L to "4.7",
            1000L to "1", 999L to "999")) {
            val trip = status(true, meters)
            assertArrayEquals(Iap2Csm.u32Bytes(meters), trip[7])
            assertEquals(expected, trip.getValue(8).dropLast(1).toByteArray().decodeToString())
            assertArrayEquals(if (meters >= 1000) byteArrayOf(0) else byteArrayOf(2), trip[9])
            assertArrayEquals(Iap2Csm.u32Bytes(1234), trip[10])
            assertEquals("1.2", trip.getValue(11).dropLast(1).toByteArray().decodeToString())
        }
        assertEquals("4.791", status(false, 4791).getValue(8).dropLast(1).toByteArray().decodeToString())
    }

    @Test fun ccncUsesRoadBesideTurnArrowAndPreservesUnsignedTripDistance() {
        val turn = cue.copy(instruction = "右转 御窑路", nextRoad = "御窑路",
            generatedTurnLabel = R.string.car_turn_right, remainingDistanceMeters = 136000L)
        fun publish(ccnc: Boolean, value: NavigationCue) = RouteGuidanceSession(ccnc = ccnc) {}
            .also { it.handle(start(42)) }.updates(0, true, value)
        val frames = publish(true, turn)
        val arrow = frames.single { it.messageId == 0x5202 }
        assertEquals("御窑路", label(arrow))
        assertArrayEquals(byteArrayOf(2), fields(arrow)[3])
        val trip = fields(frames.single { it.messageId == 0x5201 })
        assertArrayEquals(byteArrayOf(0, 2, 0x13, 0x40), trip[7])
        assertEquals("136", trip.getValue(8).dropLast(1).toByteArray().decodeToString())
        assertEquals(turn.instruction, label(publish(false, turn).first()))
        assertEquals(turn.instruction, label(publish(true, turn.copy(generatedTurnLabel = null)).first()))
        val invalid = publish(true, turn.copy(remainingDistanceMeters = -3L))
        assertFalse(fields(invalid.single { it.messageId == 0x5201 }).containsKey(7))
    }

    @Test fun autoCountdownCannotReplaceAPrimaryTurnOrSurviveAnIdenticalTurnOnANewRoute() {
        val auto = AmapAutoNavigationState()
        fun guide(at: Long, icon: Int, total: Int) = auto.receive(at, 10000, mapOf(
            "KEY_TYPE" to 10001, "TYPE" to 0, "NEW_ICON" to icon, "CUR_SEG_NUM" to 1,
            "ROUTE_ALL_DIS" to total, "ROUTE_REMAIN_DIS" to 1600, "ROUTE_REMAIN_TIME" to 120,
            "SEG_REMAIN_DIS" to 74, "NEXT_ROAD_NAME" to "甲路")::get)
        fun light(at: Long) = auto.receive(at, 10000, mapOf(
            "KEY_TYPE" to 60073, "trafficLightStatus" to 1, "redLightCountDownSeconds" to 30)::get)
        val session = RouteGuidanceSession {}
        session.handle(start(42))
        guide(0, 3, 2000)
        light(1)
        val first = session.updates(2, true, auto.snapshot(2, true))
        assertEquals(listOf(0x5202, 0x5201), first.map { it.messageId })
        assertEquals("右转 甲路", label(first.first()))
        var live = auto.snapshot(3, true)
        val delayed = session.queuedUpdates(3, true, live, liveCue = { true to live }).single()
        assertEquals("右转 甲路 · 红灯30秒", label(delayed.frame))
        auto.receive(4, 10000, mapOf("KEY_TYPE" to 12103, "EXTRA_NAVI_REROUTE_RESULT" to true)::get)
        live = auto.snapshot(4, true)
        assertFalse(delayed.liveSourceAllowsFirstWrite!!.invoke())
        guide(5, 3, 2000)
        light(6)
        assertNull(auto.snapshot(6, true)?.hudSignal)
        guide(2005, 3, 2000)
        light(2006)
        live = auto.snapshot(2006, true)
        assertEquals("红灯30秒", live?.hudSignal?.text)
        assertFalse(delayed.liveSourceAllowsFirstWrite.invoke())
        val replacement = session.updates(2006, true, live)
        assertEquals("右转 甲路", label(replacement.first()))
        guide(2007, 2, 2000)
        val turn = session.updates(2007, true, auto.snapshot(2007, true))
        assertEquals(listOf(0x5202, 0x5201), turn.map { it.messageId })
        assertEquals("左转 甲路", label(turn.first()))
        assertFalse(delayed.canStart())
        val left = checkNotNull(auto.snapshot(2008, true))
        assertTrue(session.updates(2008, true, left.copy(distanceMeters = 70)).isEmpty())
        val phone = left.copy(sourceName = "高德地图", routeGeneration = 9876, autoManeuverSequence = null)
        assertEquals(listOf(0x5202, 0x5201), session.updates(2009, true, phone).map { it.messageId })
    }

    @Test fun writtenGreenIsReplacedByRedEvenInsideTheCountdownThrottle() {
        val session = RouteGuidanceSession {}
        session.handle(start(42))
        fun signal(color: Int, seconds: Int, now: Long) = cue.copy(
            hudSignal = AmapTrafficSignal.Reading(color, seconds, now, 0).display(now, 30, null)!!)
        session.updates(0, true, cue)
        fun description(now: Long, color: Int, seconds: Int): String {
            val frame = session.updates(now, true, signal(color, seconds, now)).single()
            assertEquals(0x5202, frame.messageId)
            return label(frame)
        }
        assertEquals("${cue.instruction} · 绿灯1秒", description(900, R.string.hud_signal_green, 1))
        assertEquals("${cue.instruction} · 红灯30秒", description(1000, R.string.hud_signal_red, 30))
        assertTrue(session.updates(1900, true, signal(R.string.hud_signal_red, 29, 1900)).isEmpty())
        assertEquals("${cue.instruction} · 红灯29秒", description(2000, R.string.hud_signal_red, 29))
        assertEquals(cue.instruction, label(session.updates(2001, true, cue).single()))
    }

    private fun label(frame: Iap2Csm.Frame) = fields(frame).getValue(2).dropLast(1).toByteArray().decodeToString()

    @Test fun signalUpdatesOnlyTheCurrentDescriptionAndNeverTruncatesSeconds() {
        val session = RouteGuidanceSession {}
        val text = "${cue.instruction} · 红灯23秒"
        val bytes = text.encodeToByteArray().size
        session.declareReceiveSupport(true, maneuverTextLimits = mapOf(
            42 to Iap2Messages.GuidanceTextLimits(null, null, bytes + 1, maneuverCapacity = 2),
            43 to Iap2Messages.GuidanceTextLimits(null, null, bytes),
        ))
        session.handle(start(42))
        session.handle(start(43))
        val turn = cue.copy(routeGeneration = 10, upcomingManeuver = UpcomingNavigationManeuver(1, 6, 75, "环岛", 0))
        val signal = turn.copy(hudSignal = HudSignal("红灯23秒", 0, R.string.hud_signal_red))
        val first = session.updates(0, true, signal).filter { it.messageId == 0x5202 }
        assertEquals(listOf(turn.instruction, "环岛", turn.instruction), first.map(::label))
        fun onlyDescription(now: Long, live: NavigationCue): String {
            val frame = session.updates(now, true, live).single()
            assertEquals(0x5202, frame.messageId)
            val data = fields(frame)
            assertEquals(42, data.getValue(0).last().toInt())
            assertArrayEquals(byteArrayOf(0, 0), data[1])
            assertArrayEquals(byteArrayOf(2), data[3])
            return label(frame)
        }
        assertEquals(text, onlyDescription(10, signal))
        val tick = signal.copy(hudSignal = HudSignal("红灯22秒", 1000, R.string.hud_signal_red))
        assertTrue(session.updates(1000, true, tick).isEmpty())
        assertEquals("${turn.instruction} · 红灯22秒", onlyDescription(1010, tick))
        assertEquals(turn.instruction, onlyDescription(1050, turn))
        assertTrue(session.updates(1051, true, turn).isEmpty())
    }

    @Test fun countdownCannotRevokeQueuedPrimaryOrStatusEvenOnNarrowReceivers() {
        for (limit in listOf(16, 120)) for (matched in listOf(false, true)) {
            val session = RouteGuidanceSession {}
            session.declareReceiveSupport(true, maneuverTextLimits = mapOf(
                42 to Iap2Messages.GuidanceTextLimits(null, null, limit)))
            session.handle(start(42))
            val turn = cue.copy(instruction = "右转 新路", usesMatchedTrip = matched, routeGeneration = 1)
            var live = turn
            val queued = session.queuedUpdates(0, true, live, liveCue = { true to live })
            assertEquals(listOf(0x5202, 0x5201), queued.map { it.frame.messageId })
            for (light in listOf(HudSignal("绿灯1秒", 10, R.string.hud_signal_green),
                HudSignal("红灯30秒", 20, R.string.hud_signal_red), null)) {
                live = turn.copy(hudSignal = light)
                session.refreshLaneSource(true, live)
                assertTrue(queued.all { it.canStart() && it.liveSourceAllowsFirstWrite!!.invoke() })
            }
        }
    }

    @Test fun signalHideDoesNotDelayTheNextTurnOrSendStatusOnNarrowReceivers() {
        for (limit in listOf(16, 120)) for (matched in listOf(false, true)) {
            val session = RouteGuidanceSession {}
            session.declareReceiveSupport(true, maneuverTextLimits = mapOf(
                42 to Iap2Messages.GuidanceTextLimits(null, null, limit)))
            session.handle(start(42))
            val turn = cue.copy(instruction = "右转 新路", usesMatchedTrip = matched, routeGeneration = 1)
            val signal = turn.copy(hudSignal = HudSignal("绿灯5秒", 1000, R.string.hud_signal_green))
            session.updates(0, true, turn)
            val expected = if (limit == 16) emptyList() else listOf(0x5202)
            assertEquals(expected, session.updates(1000, true, signal).map { it.messageId })
            assertEquals(expected, session.updates(1500, true, turn).map { it.messageId })
            val left = turn.copy(instruction = "左转 南路", maneuver = 1, nextRoad = "南路")
            val frames = session.updates(1600, true, left)
            assertEquals(listOf(0x5202, 0x5201), frames.map { it.messageId })
            assertEquals(left.instruction, label(frames.first()))
        }
    }

    @Test fun queuedCountdownCannotStartAfterHideOrPhaseChangeOrUndoANewTurn() {
        val session = RouteGuidanceSession {}
        session.handle(start(42))
        var live = cue.copy(hudSignal = HudSignal("绿灯1秒", 0, R.string.hud_signal_green))
        session.updates(0, true, live)
        fun queued(now: Long) = session.queuedUpdates(now, true, live, liveCue = { true to live }).single()
        val green = queued(1)
        assertTrue(green.canStart())
        live = cue.copy(hudSignal = HudSignal("红灯30秒", 2, R.string.hud_signal_red))
        assertFalse(green.liveSourceAllowsFirstWrite!!.invoke())
        green.onDiscarded!!.invoke()
        val red = queued(3)
        live = cue
        assertFalse(red.canStart())
        red.onDiscarded!!.invoke()
        assertTrue(session.updates(10, true, live).isEmpty())
        live = cue.copy(hudSignal = HudSignal("红灯29秒", 1000, R.string.hud_signal_red))
        val late = queued(1001)
        live = cue.copy(instruction = "左转", maneuver = 1)
        assertFalse(late.canStart())
        assertEquals(listOf(0x5202, 0x5201), session.updates(1010, true, live).map { it.messageId })
        late.onWritten!!.invoke()
        assertTrue(session.updates(1011, true, live).isEmpty())
        assertEquals(listOf(0x5201), session.updates(2010, true, live.copy(distanceMeters = 42)).map { it.messageId })
    }

    @Test fun ownershipReplayRestoresBothManeuverSlotsBeforeTheirReference() {
        val session = RouteGuidanceSession {}
        session.declareReceiveSupport(true, maneuverTextLimits = mapOf(
            42 to Iap2Messages.GuidanceTextLimits(null, null, null, maneuverCapacity = 2),
        ))
        session.handle(start(42))
        val active = cue.copy(routeGeneration = 10, upcomingManeuver = UpcomingNavigationManeuver(1, 6, 75, "环岛", 0))
        session.updates(0, true, active)
        val replay = session.queuedUpdates(100, true, active, receiverConfirmed = { true })
        assertEquals(listOf(0x5202, 0x5202, 0x5201), replay.map { it.frame.messageId })
        assertArrayEquals(byteArrayOf(0, 0), fields(replay[0].frame)[1])
        assertArrayEquals(byteArrayOf(0, 1), fields(replay[1].frame)[1])
        assertArrayEquals(byteArrayOf(0, 0, 0, 1), fields(replay[2].frame)[0x0d])
        val resumed = session.queuedUpdates(200, true, active, receiverConfirmed = { true },
            replayWritten = { route, component, message, slot -> route == 10L && component == 42 && message == 0x5202 && slot == 0 })
        assertEquals(listOf(0x5202, 0x5201), resumed.map { it.frame.messageId })
        assertArrayEquals(byteArrayOf(0, 1), fields(resumed[0].frame)[1])
    }
    @Test fun secondManeuverIsWrittenBeforeTheCursorOnlyForCapableComponents() {
        val session = RouteGuidanceSession {}
        session.declareReceiveSupport(true, maneuverTextLimits = mapOf(
            42 to Iap2Messages.GuidanceTextLimits(null, null, null, maneuverCapacity = 2),
            43 to Iap2Messages.GuidanceTextLimits(null, null, null, maneuverCapacity = 1),
        ))
        for (id in 42..44) session.handle(start(id))
        val upcoming = cue.copy(upcomingManeuver = UpcomingNavigationManeuver(1, 6, 75, "环岛", 0))
        val frames = session.updates(0, true, upcoming).groupBy { fields(it).getValue(0).last().toInt() }
        val capable = frames.getValue(42)
        assertEquals(listOf(0x5202, 0x5202, 0x5201), capable.map { it.messageId })
        assertArrayEquals(byteArrayOf(0, 1), fields(capable[1])[1])
        assertArrayEquals(byteArrayOf(0, 0, 0, 75), fields(capable[1])[5])
        assertArrayEquals(byteArrayOf(0, 0, 0, 1), fields(capable.last())[0x0d])
        for (id in 43..44) {
            assertEquals(listOf(0x5202, 0x5201), frames.getValue(id).map { it.messageId })
            assertArrayEquals(byteArrayOf(0, 0), fields(frames.getValue(id).last())[0x0d])
        }
        var live = upcoming.copy(upcomingManeuver = upcoming.upcomingManeuver!!.copy(maneuver = 19))
        val pending = session.queuedUpdates(100, true, live, liveCue = { true to live })
            .filter { fields(it.frame).getValue(0).last().toInt() == 42 }
        assertEquals(listOf(0x5202, 0x5201), pending.map { it.frame.messageId })
        assertTrue(pending.all { it.canStart() })
        live = cue
        assertTrue(pending.none { it.canStart() || it.liveSourceAllowsFirstWrite?.invoke() == true })
        pending.forEach { it.onDiscarded?.invoke() }
        val clear = session.updates(200, true, live).first { fields(it).getValue(0).last().toInt() == 42 }
        assertEquals(0x5201, clear.messageId)
        assertArrayEquals(byteArrayOf(0, 0), fields(clear)[0x0d])
    }
    @Test fun receiverStorageCapacityIsAppliedPerComponent() {
        val session = RouteGuidanceSession {}
        val peer = Iap2Messages.parseIdentification(
            Iap2Csm.param(7, byteArrayOf(0x52, 1, 0x52, 2, 0x52, 4)) +
                Iap2Csm.group(30, Iap2Csm.u16(0, 42), Iap2Csm.u16(6, 0)) +
                Iap2Csm.group(30, Iap2Csm.u16(0, 43), Iap2Csm.u16(8, 0)) +
                Iap2Csm.group(30, Iap2Csm.u16(0, 44), Iap2Csm.u16(8, 1)))
        session.declareReceiveSupport(peer)
        for (id in 42..44) session.handle(start(id))
        val frames = session.updates(0, true, cue.copy(lanes = listOf(
            NavigationLane(3, true), NavigationLane(0, false))))
            .groupBy { fields(it).getValue(0).last().toInt() }
        assertEquals(listOf(0x5201), frames.getValue(42).map { it.messageId })
        assertNull(fields(frames.getValue(42).single())[0x0a])
        assertEquals(listOf(0x5202, 0x5201), frames.getValue(43).map { it.messageId })
        assertNull(fields(frames.getValue(43).last())[0x10])
        assertEquals(listOf(0x5204, 0x5202, 0x5201), frames.getValue(44).map { it.messageId })
        assertEquals(2, Iap2Csm.parseParams(frames.getValue(44).first().body).count { it.id == 2 })
    }
    @Test fun baiduManeuverRequiresMatchingTripBeforePublishingToHud() {
        val session = RouteGuidanceSession {}
        session.handle(start(42))
        val turn = BaiduGuidance.parse(listOf("300米 左转", "进入建设路"), 1_000)!!
        assertTrue(session.updates(0, true, turn).none { it.messageId == 0x5202 })
        val complete = BaiduGuidance.enrich(turn, mapOf(
            "nsdk_rg_v2_guide_panel_dist" to "300米",
            "nsdk_rg_v2_guide_panel_next_road_name" to "建设路",
            "bnav_rg_toolbox_remain_time_and_dist" to "4.3公里 13分钟",
        ), 1_000)!!
        val frames = session.updates(1_000, true, complete)
        assertEquals(listOf(0x5202, 0x5201), frames.map { it.messageId })
        assertArrayEquals(byteArrayOf(1), fields(frames.first())[3])
        val status = fields(frames.last())
        assertArrayEquals(byteArrayOf(1), status[1])
        assertEquals(4_300, java.nio.ByteBuffer.wrap(status.getValue(7)).int)
        assertEquals(1_780L, java.nio.ByteBuffer.wrap(status.getValue(5)).long)
        val stop = session.updates(2_000, true, null).single()
        assertArrayEquals(byteArrayOf(0), fields(stop)[1])
    }

    @Test fun identicalBaiduTurnAfterReplanCannotStartThePreviousHudWrite() {
        val session = RouteGuidanceSession {}
        session.handle(start(42))
        val route = BaiduRoute()
        val cue = BaiduGuidance.parse(listOf("300米 左转", "进入建设路", "4.3公里 13分钟"), 1_000)!!
        route.post("a", 100, cue, 1)
        val old = session.queuedUpdates(2, true, route.snapshot(2), liveCue = { true to route.snapshot(10) })
        assertEquals(listOf(0x5202, 0x5201), old.map { it.frame.messageId })
        assertTrue(old.all { it.canStart() })
        route.post("a", 101, BaiduGuidance.parse(listOf("正在重新规划路线"), 1_001), 3)
        route.post("a", 102, cue, 4)
        assertTrue(old.none { it.canStart() || it.liveSourceAllowsFirstWrite?.invoke() == true })
    }

    @Test fun sharedHudRequiresBothTripFieldsAndOnlyResendsDescriptionWhenNeeded() {
        val session = RouteGuidanceSession {}
        session.handle(start(42))
        val complete = cue.copy(estimatedArrivalEpochSeconds = 2_000_000, remainingDistanceMeters = 3200)
        assertTrue(session.updates(0, true, complete.copy(estimatedArrivalEpochSeconds = null))
            .none { it.messageId == 0x5202 })
        val first = session.updates(1000, true, complete)
        assertEquals(listOf(0x5202, 0x5201), first.map { it.messageId })
        assertEquals(listOf(0x5201), session.updates(2000, true, complete.copy(distanceMeters = 200)).map { it.messageId })
        val inactive = session.updates(3000, true, complete.copy(remainingDistanceMeters = null)).single()
        assertArrayEquals(byteArrayOf(0), fields(inactive)[1])
        assertEquals(listOf(0x5202, 0x5201), session.updates(4000, true, complete).map { it.messageId })
    }

    @Test fun documentedUTurnLanesAreSentWithoutAFalseJunctionAngle() {
        val events = mutableListOf<String>()
        val session = RouteGuidanceSession { events.add(it) }
        session.declareReceiveSupport(true, laneGuidanceSupported = true)
        session.handle(start(42))
        val complete = cue.copy(estimatedArrivalEpochSeconds = 2_000_000, remainingDistanceMeters = 3200,
            lanes = listOf(NavigationLane(5, true, 5), NavigationLane(8, false)))
        val packets = session.updates(0, true, complete)
        assertEquals(listOf(0x5204, 0x5202, 0x5201), packets.map { it.messageId })
        assertTrue(events.any { "lane5201[component=42 enabled=true index=0]" in it })
        val lanes = Iap2Csm.parseParams(packets[0].body).filter { it.id == 2 }
        assertArrayEquals(byteArrayOf(0xff.toByte(), 0x4c), Iap2Csm.parseParams(lanes[0].value).single { it.id == 2 }.value)
        assertArrayEquals(byteArrayOf(0, 0xb4.toByte()), Iap2Csm.parseParams(lanes[1].value).single { it.id == 2 }.value)
        assertFalse(fields(packets[1]).containsKey(0x0a))
    }
    @Test fun changingTheGeneratedInstructionLanguageKeepsTheGrantedLaneTableEvenBeforeItsFirstWrite() {
        val session = RouteGuidanceSession {}
        session.declareReceiveSupport(true, laneGuidanceSupported = true)
        session.handle(start(42))
        var live = cue.copy(generatedTurnLabel = io.github.hypercar.R.string.car_turn_right,
            lanes = listOf(NavigationLane(3, true, 3)), routeGeneration = 10)
        fun packets(now: Long) = session.queuedUpdates(now, true, live, liveCue = { true to live }, laneGrant = { 3L })
        val table = packets(0).single()
        live = live.copy(instruction = "Turn right")
        assertTrue(table.liveSourceAllowsFirstWrite!!.invoke())
        assertTrue(packets(10).isEmpty())
        assertTrue(table.canStart())
        table.commitStart?.invoke()
        table.onWritten!!.invoke()
        val english = packets(20)
        assertEquals(listOf(0x5202, 0x5201), english.map { it.frame.messageId })
        assertArrayEquals("Turn right\u0000".encodeToByteArray(), fields(english.first().frame)[2])
        live = live.copy(instruction = "右转")
        assertFalse(english.first().liveSourceAllowsFirstWrite!!.invoke())
        english.forEach { it.onDiscarded?.invoke() }
        assertEquals(listOf(0x5202, 0x5201), packets(30).map { it.frame.messageId })
    }

    @Test fun standaloneLaneTableDoesNotRepeatWhenOnlyTheGeneratedInstructionLanguageChanges() {
        val session = RouteGuidanceSession {}
        session.declareReceiveSupport(true, laneGuidanceSupported = true)
        session.handle(start(42))
        val turn = cue.copy(generatedTurnLabel = io.github.hypercar.R.string.car_turn_right,
            lanes = listOf(NavigationLane(3, true, 3)), routeGeneration = 10)
        assertEquals(listOf(0x5204, 0x5202, 0x5201), session.updates(0, true, turn).map { it.messageId })
        val english = turn.copy(instruction = "Turn right")
        val update = session.updates(1000, true, english)
        assertEquals(listOf(0x5202, 0x5201), update.map { it.messageId })
        assertArrayEquals("Turn right\u0000".encodeToByteArray(), fields(update.first())[2])
        assertEquals(listOf(0x5204, 0x5202, 0x5201),
            session.updates(2000, true, english.copy(routeGeneration = 11)).map { it.messageId })
    }

    @Test fun validDiPlayIdentificationDoesNotBypassSharedTripRequirement() {
        val receive = Iap2Csm.param(Iap2Messages.IDENT_RECEIVE_IDS, byteArrayOf(0x52, 1, 0x52, 2))
        val identity = Iap2Messages.parseIdentification(Iap2Csm.string(Iap2Messages.IDENT_MODEL, "DiPlay") +
            Iap2Csm.string(Iap2Messages.IDENT_MANUFACTURER, "DiPlay") + receive)
        val session = RouteGuidanceSession {}
        session.declareReceiveSupport(identity)
        session.handle(start(42))
        val partial = cue.copy(sourceName = "CarWith", estimatedArrivalEpochSeconds = null)
        assertArrayEquals(byteArrayOf(0), fields(session.updates(0, true, partial).single())[1])
        assertEquals(listOf(0x5202, 0x5201), session.updates(1000, true, cue).map { it.messageId })
    }

    @Test fun bmwCarWithHidesGuidanceUntilMatchedTripReturnsAndCannotReplayCachedActiveFields() {
        val session = RouteGuidanceSession(receiverTripCache = RouteGuidanceSession.ReceiverTripCache()) {}
        session.handle(start(1))
        val partial = cue.copy(sourceName = "小米导航来源", routeGeneration = 100, usesMatchedTrip = true,
            remainingDistanceMeters = null, estimatedArrivalEpochSeconds = null)
        val complete = partial.copy(estimatedArrivalEpochSeconds = 2_000_000,
            remainingDistanceMeters = 3200, remainingTimeSeconds = 500)
        val initial = session.updates(0, true, partial)
        assertTrue(initial.none { it.messageId == 0x5202 })
        assertTrue(initial.filter { it.messageId == 0x5201 }.all { fields(it)[1]!!.contentEquals(byteArrayOf(0)) })
        assertArrayEquals(byteArrayOf(1), fields(session.updates(1000, true, complete).last())[1])
        val inactive = session.updates(1100, true, partial).single()
        assertArrayEquals(byteArrayOf(0), fields(inactive)[1])
        val held = session.queuedUpdates(2200, true, partial, receiverConfirmed = { true })
        assertTrue(held.none { it.frame.messageId == 0x5202 })
        assertTrue(held.filter { it.frame.messageId == 0x5201 }.all {
            fields(it.frame)[1]!!.contentEquals(byteArrayOf(0))
        })
        assertArrayEquals(byteArrayOf(1), fields(session.updates(3300, true, complete).last())[1])
    }

    @Test fun completeCarWithGuidanceStillWorksOnGenericReceivers() {
        val session = RouteGuidanceSession {}
        session.handle(start(1))
        val packets = session.updates(0, true, cue.copy(sourceName = "CarWith", usesMatchedTrip = true))
        assertEquals(listOf(0x5202, 0x5201), packets.map { it.messageId })
        assertArrayEquals(byteArrayOf(1), fields(packets.last())[1])
    }

    @Test fun bmwCarWithSendsANewTurnImmediatelyWhileDistanceOnlyUpdatesStayPaced() {
        val session = RouteGuidanceSession {}
        session.handle(start(1))
        val first = cue.copy(sourceName = "CarWith", usesMatchedTrip = true, routeGeneration = 100,
            estimatedArrivalEpochSeconds = 2_000_000, remainingDistanceMeters = 2700)
        session.updates(0, true, first)
        assertTrue(session.updates(100, true, first.copy(distanceMeters = 20)).isEmpty())

        val next = first.copy(maneuver = 1, instruction = "左转", distanceMeters = 51,
            remainingDistanceMeters = 2400)
        val turn = session.updates(200, true, next)
        assertEquals(listOf(0x5202, 0x5201), turn.map { it.messageId })
        assertArrayEquals(byteArrayOf(1), fields(turn.first())[3])
        assertArrayEquals(byteArrayOf(0, 0, 0, 51), fields(turn.last())[0x0a])
        assertArrayEquals(byteArrayOf(0, 0, 9, 0x60), fields(turn.last())[0x07])
        assertTrue(session.updates(300, true, next.copy(distanceMeters = 45)).isEmpty())
    }

    @Test fun bmwInactiveKeepsMergedFieldsAcrossReauthenticationUntilTheReceiverStops() {
        val cache = RouteGuidanceSession.ReceiverTripCache()
        var session = RouteGuidanceSession(receiverTripCache = cache) {}
        session.handle(start(42))
        session.updates(0, true, cue.copy(remainingDistanceMeters = 2800))
        val partial = cue.copy(remainingDistanceMeters = null)
        val inactive = session.updates(100, true, partial).single()
        assertArrayEquals(byteArrayOf(0), fields(inactive)[1])
        assertTrue(session.updates(2000, true, partial).isEmpty())
        assertTrue(cache.components.getValue(42).trip.hasFieldsMissingFrom(RouteGuidanceSession.TripFields()))
        session = RouteGuidanceSession(receiverTripCache = cache) {}
        session.handle(start(42))
        session.handle(start(43))
        val resubscribed = session.updates(3000, true, partial).filter { it.messageId == 0x5201 }
        assertEquals(listOf(42, 43), resubscribed.map { fields(it).getValue(0).last().toInt() })
        assertTrue(resubscribed.all { fields(it)[0x07] == null && fields(it)[1]!!.contentEquals(byteArrayOf(0)) })
        session.handle(Iap2Csm.Frame(0x5203, Iap2Csm.u16(0, 42)))
        assertFalse(42 in cache.components)
        session.handle(start(42))
        val restored = session.updates(4000, true, cue).last()
        assertArrayEquals(byteArrayOf(0, 42), fields(restored)[0])
        assertArrayEquals(byteArrayOf(1), fields(restored)[1])
        assertArrayEquals(byteArrayOf(0, 0, 0x0d, 0xac.toByte()), fields(restored)[0x07])
    }

    @Test fun id85TurnAndLanesStayLiveWithoutAnAppStateClaim() {
        val session = RouteGuidanceSession {}
        session.declareReceiveSupport(true, laneGuidanceSupported = true)
        session.handle(start(42))
        val token = (1L shl 62) or 1L
        var grant: Long? = null
        val live = cue.copy(lanes = listOf(NavigationLane(3, true, 3)), routeGeneration = 10)
        fun packets(now: Long, current: NavigationCue? = live) = session.queuedUpdates(now, true, current,
            receiverConfirmed = { false }, laneGrant = { grant })
        val initial = packets(0)
        assertEquals(listOf(0x5202, 0x5201), initial.map { it.frame.messageId })
        initial.forEach { it.commitStart?.invoke() }
        grant = token
        val table = packets(100).single()
        assertEquals(0x5204, table.frame.messageId)
        assertEquals(HudLaneAuthority(10, token), table.hudLaneAuthority)
        table.commitStart?.invoke()
        table.onWritten!!.invoke()
        val turn = packets(110)
        assertEquals(listOf(0x5202, 0x5201), turn.map { it.frame.messageId })
        assertTrue(turn.all { it.hudReplay == null && it.hudLaneAuthority == HudLaneAuthority(10, token) && it.canStart() })
        assertNotNull(fields(turn.last().frame)[0x10])
        turn.forEach { it.commitStart?.invoke() }
        grant = null
        val clear = packets(2000, null).single()
        assertEquals(0x5201, clear.frame.messageId)
        assertArrayEquals(byteArrayOf(0), fields(clear.frame)[1])
    }

    @Test fun referencesWaitForTheWholeLaneTableFromTheCurrentNavigationGrant() {
        val session = RouteGuidanceSession {}
        session.declareReceiveSupport(true, laneGuidanceSupported = true)
        session.handle(start(42))
        var grant: Long? = null
        val live = cue.copy(lanes = listOf(NavigationLane(3, true, 3)), routeGeneration = 10)
        fun packets(now: Long) = session.queuedUpdates(now, true, live,
            receiverConfirmed = { grant != null }, laneGrant = { grant })
        val initial = packets(0)
        assertEquals(listOf(0x5202, 0x5201), initial.map { it.frame.messageId })
        assertTrue(initial.none { it.hudLaneAuthority != null })
        assertNull(fields(initial.last().frame)[0x10])
        initial.forEach { it.commitStart?.invoke() }
        grant = 3
        val oldTable = packets(100).single()
        assertEquals(0x5204, oldTable.frame.messageId)
        assertEquals(HudLaneAuthority(10, 3), oldTable.hudLaneAuthority)
        oldTable.commitStart?.invoke() // only the first fragment
        assertTrue(packets(110).isEmpty())
        grant = 4
        val newTable = packets(120).single()
        assertEquals(HudLaneAuthority(10, 4), newTable.hudLaneAuthority)
        oldTable.onWritten!!.invoke()
        assertTrue(packets(130).isEmpty())
        newTable.onWritten!!.invoke()
        val references = packets(140)
        assertEquals(listOf(0x5202, 0x5201), references.map { it.frame.messageId })
        assertTrue(references.all { it.hudLaneAuthority == HudLaneAuthority(10, 4) && it.canStart() })
        assertNotNull(fields(references.last().frame)[0x10])
    }

    @Test fun statusStartedBeforeDetectRetainsOptionalFieldsWithoutACompletionTicket() {
        val cache = RouteGuidanceSession.ReceiverTripCache()
        val first = RouteGuidanceSession(receiverTripCache = cache) {}
        first.handle(start(42))
        first.queuedUpdates(0, true, cue.copy(remainingDistanceMeters = 2800)).last()
            .retainHudFieldsOnRetirement!!.invoke()
        val second = RouteGuidanceSession(receiverTripCache = cache) {}
        second.handle(start(42))
        val inactive = second.updates(1000, true, cue.copy(remainingDistanceMeters = null)).single()
        assertArrayEquals(byteArrayOf(0), fields(inactive)[1])
    }

    @Test fun ownershipReplayWritesLanesBeforeReferencesAndRemembersEachActualWrite() {
        val session = RouteGuidanceSession {}
        session.declareReceiveSupport(true, laneGuidanceSupported = true)
        session.handle(start(42))
        val live = cue.copy(lanes = listOf(NavigationLane(3, true, 3)), routeGeneration = 10)
        var confirmed = false
        fun packets(now: Long) = session.queuedUpdates(now, true, live, receiverConfirmed = { confirmed })
        val ordered = listOf(0x5204, 0x5202, 0x5201)
        val initial = packets(0)
        assertEquals(ordered, initial.map { it.frame.messageId })
        initial.forEach { it.commitStart?.invoke() }
        confirmed = true
        val replay = packets(100)
        assertEquals(ordered, replay.map { it.frame.messageId })
        assertTrue(replay.all { it.hudReplay != null && it.canStart() })
        replay.first().commitStart?.invoke()
        confirmed = false
        assertTrue(replay.drop(1).none { it.canStart() })
        confirmed = true
        val rest = packets(200)
        assertEquals(ordered.drop(1), rest.map { it.frame.messageId })
        rest.forEach { it.commitStart?.invoke() }
        assertTrue(packets(300).isEmpty())
    }

    @Test fun queuedStatusChecksTheActualDistancesAtFirstWrite() {
        val session = RouteGuidanceSession {}
        session.handle(start(42))
        var live = cue.copy(distanceMeters = 1020, remainingDistanceMeters = 2800)
        val status = session.queuedUpdates(0, true, live, liveCue = { true to live }).last()
        assertTrue(status.canStart())
        live = live.copy(distanceMeters = 980)
        assertFalse(status.liveSourceAllowsFirstWrite!!.invoke())
        live = live.copy(distanceMeters = 1020, remainingDistanceMeters = 2700)
        assertFalse(status.liveSourceAllowsFirstWrite!!.invoke())
    }

    @Test fun aWrittenStatusStillRequiresAClearAfterReplacingItsSubscription() {
        val session = RouteGuidanceSession {}
        session.handle(start(42))
        val started = session.queuedUpdates(0, true, cue).last()
        session.handle(start(42))
        started.commitStart!!.invoke()
        val reset = session.queuedUpdates(1, true, cue.copy(distanceMeters = null)).single()
        assertEquals(0x5201, reset.frame.messageId)
        assertArrayEquals(byteArrayOf(0), fields(reset.frame)[1])
    }

    @Test fun reauthenticationRetriesOnlyTheReplayThatDidNotStartWriting() {
        val live = cue.copy(routeGeneration = 10)
        val written = mutableSetOf<Int>()
        var session = RouteGuidanceSession {}
        fun packets(now: Long) = session.queuedUpdates(now, true, live, receiverConfirmed = { it == 10L },
            replayWritten = { route, component, message, index -> route == 10L && component == 42 && index == 0 && message in written })
        session.handle(start(42))
        packets(0).forEach { it.commitStart?.invoke() }
        assertEquals(listOf(0x5202, 0x5201), packets(100).map { it.frame.messageId })

        // The socket wrote the maneuver, but reauthentication discarded Kotlin's completion.
        written.add(0x5202)
        session = RouteGuidanceSession {}
        session.handle(start(42))
        packets(200).forEach { it.commitStart?.invoke() }
        assertEquals(0x5201, packets(300).single().frame.messageId)
        written.add(0x5201)
        assertTrue(packets(400).isEmpty())
    }

    @Test fun renewedSubscriptionDoesNotReplayTheSameConfirmedRouteTwice() {
        val history = HudReplayHistory()
        var session = RouteGuidanceSession(history) {}
        val live = cue.copy(routeGeneration = 10)
        fun send(now: Long): List<Int> = session.queuedUpdates(now, true, live, receiverConfirmed = { it == 10L })
            .map { it.commitStart?.invoke(); it.frame.messageId }
        session.handle(start(42))
        assertEquals(listOf(0x5202, 0x5201), send(0))
        assertEquals(listOf(0x5202, 0x5201), send(100))
        session.handle(Iap2Csm.Frame(0x5203, Iap2Csm.u16(0, 42)))
        session.handle(start(42))
        assertEquals(listOf(0x5202, 0x5201), send(200))
        assertTrue(send(300).isEmpty())
        session = RouteGuidanceSession(history) {}
        session.handle(start(42))
        assertEquals(listOf(0x5202, 0x5201), send(400))
        assertTrue(send(500).isEmpty())
    }
    @Test fun receiverConfirmationReplaysTheCurrentWrittenTurnOnce() {
        val session = RouteGuidanceSession {}
        session.handle(start(42))
        var live = cue.copy(routeGeneration = 10)
        var confirmed: Long? = null
        fun packets(now: Long) = session.queuedUpdates(now, true, live, liveCue = { true to live },
            receiverConfirmed = { it == confirmed })
        fun write(packets: List<Iap2QueuedControl>) {
            assertEquals(listOf(0x5202, 0x5201), packets.map { it.frame.messageId })
            packets.forEach { assertTrue(it.canStart()); it.commitStart?.invoke() }
        }

        write(packets(0))
        confirmed = 11
        assertTrue(packets(100).isEmpty())
        confirmed = 10
        val withdrawn = packets(200)
        confirmed = null
        assertTrue(withdrawn.none { it.canStart() || it.liveSourceAllowsFirstWrite?.invoke() == true })
        withdrawn.forEach { it.onDiscarded?.invoke() }
        confirmed = 10
        write(packets(300))
        assertTrue(packets(400).isEmpty())

        live = live.copy(routeGeneration = 11)
        write(packets(1_400))
        assertTrue(packets(1_500).isEmpty())
        confirmed = 11
        write(packets(1_600))
        assertTrue(packets(1_700).isEmpty())
    }
    @Test fun replanningPreservesTripCacheUntilActiveGuidanceReturns() {
        val session = RouteGuidanceSession {}
        session.handle(start(42))
        val full = cue.copy(routeGeneration = 10, estimatedArrivalEpochSeconds = 1_800_000_000,
            remainingTimeSeconds = 90, remainingDistanceMeters = 1250)
        session.updates(0, true, full)

        val replanning = full.copy(state = 5, maneuver = null)
        assertArrayEquals(byteArrayOf(5), fields(session.updates(100, true, replanning).single())[1])
        assertTrue(session.updates(1_200, true, replanning).isEmpty())
        val resumed = full.copy(estimatedArrivalEpochSeconds = null)
        assertArrayEquals(byteArrayOf(0), fields(session.updates(1_201, true, resumed).single())[1])
        assertTrue(session.updates(1_202, true, resumed).isEmpty())
        val status = session.updates(2_201, true, full).last()
        assertArrayEquals(byteArrayOf(1), fields(status)[1])
        assertNotNull(fields(status)[5])
    }

    @Test fun clearsCachedTripFieldsOnAllComponentsBeforePublishingNewSource() {
        val session = RouteGuidanceSession {}
        session.handle(Iap2Csm.Frame(0x5200, Iap2Csm.u16(0, 42) + Iap2Csm.u16(0, 43)))
        val link = cue.copy(estimatedArrivalEpochSeconds = 1_800_000_000, remainingTimeSeconds = 90, remainingDistanceMeters = 1250)
        session.updates(0, true, link)
        val notification = cue.copy(sourceName = "Notification")
        val resets = session.queuedUpdates(500, true, notification)
        assertEquals(listOf(0x5201, 0x5201), resets.map { it.frame.messageId })
        assertEquals(listOf(42, 43), resets.map { Iap2Csm.parseParams(it.frame.body).first().asU16List().single() })
        assertTrue(resets.all { fields(it.frame).getValue(1).single() == 0.toByte() })
        assertTrue(resets[0].commitStart!!.invoke())
        session.declareReceiveSupport(true)
        assertFalse(resets[1].canStart())
        val remainingReset = session.queuedUpdates(501, true, notification).single()
        assertArrayEquals(byteArrayOf(0, 43), fields(remainingReset.frame)[0])
        assertTrue(remainingReset.commitStart!!.invoke())
        val refreshed = session.updates(502, true, notification)
        assertEquals(listOf(0x5202, 0x5201, 0x5202, 0x5201), refreshed.map { it.messageId })
        assertTrue(refreshed.filter { it.messageId == 0x5201 }.all { frame ->
            fields(frame).getValue(1).single() == 1.toByte() && 5 in fields(frame) && 7 in fields(frame) && 6 !in fields(frame)
        })
    }

    @Test fun clearingMissingTripFieldsIsWithdrawnWhenFullGuidanceReturnsFirst() {
        val session = RouteGuidanceSession {}
        session.handle(start(42))
        val link = cue.copy(estimatedArrivalEpochSeconds = 1_800_000_000, remainingTimeSeconds = 90, remainingDistanceMeters = 1250)
        session.updates(0, true, link)
        var live = cue
        val reset = session.queuedUpdates(500, true, live, liveCue = { true to live }).single()
        assertArrayEquals(byteArrayOf(0), fields(reset.frame)[1])
        live = link
        assertFalse(reset.liveSourceAllowsFirstWrite!!.invoke())
    }

    @Test fun aQueuedStatusCannotWriteTripFieldsThatTheLatestSampleWithdrew() {
        val session = RouteGuidanceSession {}
        session.handle(start(42))
        val link = cue.copy(routeGeneration = 10, estimatedArrivalEpochSeconds = 1_800_000_000,
            remainingTimeSeconds = 90, remainingDistanceMeters = 1250)
        var live = link
        session.updates(0, true, link)
        val waiting = session.queuedUpdates(10_000, true, link, liveCue = { true to live }).single()
        assertEquals(0x5201, waiting.frame.messageId)
        assertTrue(waiting.canStart())

        live = link.copy(estimatedArrivalEpochSeconds = null)
        assertFalse(waiting.liveSourceAllowsFirstWrite!!.invoke())
        session.refreshLaneSource(true, live)
        assertFalse(waiting.canStart())
        waiting.onDiscarded!!.invoke()
        val reset = session.queuedUpdates(10_001, true, live).single()
        assertArrayEquals(byteArrayOf(0), fields(reset.frame)[1])
    }

    @Test fun withdrawingTheSegmentDistanceRevokesTheQueuedValueAndClearsTheReceiverCache() {
        val session = RouteGuidanceSession {}
        session.handle(start(42))
        val withDistance = cue.copy(distanceMeters = 80, routeGeneration = 10)
        var live = withDistance
        session.updates(0, true, withDistance)
        val waiting = session.queuedUpdates(10_000, true, withDistance, liveCue = { true to live }).single()
        assertArrayEquals(byteArrayOf(0, 0, 0, 80), fields(waiting.frame)[0x0a])

        live = withDistance.copy(distanceMeters = null)
        assertFalse(waiting.liveSourceAllowsFirstWrite!!.invoke())
        waiting.onDiscarded!!.invoke()
        val reset = session.updates(10_001, true, live).single()
        assertArrayEquals(byteArrayOf(0), fields(reset)[1])
        val replacement = session.updates(10_002, true, live).last()
        assertArrayEquals(byteArrayOf(1), fields(replacement)[1])
        assertNull(fields(replacement)[0x0a])
    }

    @Test fun sameArrowOnTheNextRouteCannotAuthorizeAnOlderFirstWrite() {
        val session = RouteGuidanceSession {}
        session.handle(start(42))
        var live = cue.copy(routeGeneration = 10)
        val pending = session.queuedUpdates(1000, true, live, liveCue = { true to live })
        assertTrue(pending.all { it.canStart() })
        live = live.copy(routeGeneration = 11)
        assertTrue(pending.none { it.liveSourceAllowsFirstWrite!!.invoke() })
    }

    @Test fun discardedManeuverCannotLeaveAnOrphanedStatusReference() {
        val session = RouteGuidanceSession {}
        session.handle(start(42))
        val pending = session.queuedUpdates(1000, true, cue)
        assertEquals(listOf(0x5202, 0x5201), pending.map { it.frame.messageId })
        pending[0].onDiscarded!!.invoke()
        assertFalse(pending[1].canStart())
        val refreshed = session.updates(1001, true, cue)
        assertEquals(listOf(0x5202, 0x5201), refreshed.map { it.messageId })
    }

    @Test fun stoppingNavigationRevokesUnstartedArrowAndClearsPublishedStateImmediately() {
        val session = RouteGuidanceSession {}
        session.handle(start(42))
        session.updates(0, true, cue)
        val pending = session.queuedUpdates(1000, true, cue.copy(distanceMeters = 200))
        assertEquals(listOf(0x5201), pending.map { it.frame.messageId })
        session.refreshLaneSource(false, null)
        assertTrue(pending.none { it.canStart() })
        val clearing = session.updates(1001, false, null).single()
        assertEquals(0x5201, clearing.messageId)
        assertArrayEquals(byteArrayOf(0), fields(clearing)[1])
        assertTrue(session.updates(12_000, false, null).isEmpty())
    }

    @Test fun distanceProgressRevokesTheOldStatusButKeepsTheCurrentManeuver() {
        val session = RouteGuidanceSession {}
        session.handle(start(42))
        session.refreshLaneSource(true, cue)
        val pending = session.queuedUpdates(1000, true, cue)
        session.refreshLaneSource(true, cue.copy(distanceMeters = 200))
        assertTrue(pending.first { it.frame.messageId == 0x5202 }.canStart())
        assertFalse(pending.first { it.frame.messageId == 0x5201 }.canStart())
        session.refreshLaneSource(true, cue.copy(maneuver = 1, instruction = "左转"))
        assertTrue(pending.none { it.canStart() })
    }

    @Test fun notificationRoadTextAloneRevokesTheQueuedManeuver() {
        val session = RouteGuidanceSession {}
        session.handle(start(42))
        var live = NavigationCue("右转进入甲路", 2, 200, remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000, routeGeneration = 12)
        val queued = session.queuedUpdates(1_000, true, live, liveCue = { true to live })
        assertEquals(listOf(0x5202, 0x5201), queued.map { it.frame.messageId })
        live = live.copy(instruction = "右转进入乙路")
        assertTrue(queued.none { it.liveSourceAllowsFirstWrite!!.invoke() })
        session.refreshLaneSource(true, live)
        assertTrue(queued.none { it.canStart() })
    }

    @Test fun remainingDistanceTextAndUnitDescribeOnlyTheFullRouteDistance() {
        val session = RouteGuidanceSession {}
        session.handle(start(42))
        val short = fields(session.updates(0, true, cue.copy(remainingDistanceMeters = 850)).last())
        assertArrayEquals("850\u0000".encodeToByteArray(), short[0x08])
        assertArrayEquals(byteArrayOf(2), short[0x09])
        val long = fields(session.updates(1000, true, cue.copy(remainingDistanceMeters = 1250)).last())
        assertArrayEquals("1.25\u0000".encodeToByteArray(), long[0x08])
        assertArrayEquals(byteArrayOf(0), long[0x09])
        val nextTurnOnly = cue.copy(remainingDistanceMeters = null)
        val clearing = fields(session.updates(2000, true, nextTurnOnly).single())
        assertArrayEquals(byteArrayOf(0), clearing[1])
        assertFalse(clearing.keys.any { it in 0x05..0x0c })
        assertTrue(session.updates(3000, true, nextTurnOnly).isEmpty())
    }

    @Test fun declaredLaneGuidancePrecedesReferencesAndClearsOnWithdrawal() {
        val session = RouteGuidanceSession {}
        session.declareReceiveSupport(true, laneGuidanceSupported = true)
        session.handle(start(42))
        val cue = NavigationCue("左转", 1, 100, remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000, lanes = listOf(
            NavigationLane(2, true, 1),
            NavigationLane(0, false),
        ))
        val frames = session.updates(0, true, cue)
        assertEquals(listOf(0x5204, 0x5202, 0x5201), frames.map { it.messageId })
        val lanes = Iap2Csm.parseParams(frames[0].body)
        assertEquals(listOf(0, 1, 2, 2), lanes.map { it.id })
        assertEquals(listOf(Iap2Csm.Param(0, byteArrayOf(0, 0)), Iap2Csm.Param(1, byteArrayOf(2)),
            Iap2Csm.Param(2, byteArrayOf(0, 0)), Iap2Csm.Param(2, byteArrayOf(-1, -90)),
            Iap2Csm.Param(3, byteArrayOf(-1, -90))), Iap2Csm.parseParams(lanes[2].value))
        assertFalse(fields(frames[1]).containsKey(0x0a))
        assertArrayEquals(byteArrayOf(0, 0), fields(frames[2])[0x10])
        assertArrayEquals(byteArrayOf(0, 1), fields(frames[2])[0x11])
        assertArrayEquals(byteArrayOf(1), fields(frames[2])[0x12])
        assertEquals(listOf(0x5201), session.updates(10_000, true, cue).map { it.messageId })
        val cleared = session.updates(11_000, true, cue.copy(lanes = cue.lanes + NavigationLane(23, false)))
        assertTrue(cleared.none { it.messageId == 0x5204 })
        assertFalse(fields(cleared.first()).containsKey(0x0a))
        assertArrayEquals(byteArrayOf(0, 0), fields(cleared.last())[0x11])
        assertArrayEquals(byteArrayOf(0), fields(cleared.last())[0x12])
        session.declareReceiveSupport(true)
        assertEquals(listOf(0x5202, 0x5201), session.updates(12_000, true, cue).map { it.messageId })
    }

    @Test fun emptyStopRevokesOnlyThisLinkIncludingQueuedFramesAndRetainedTripFields() {
        val cache = RouteGuidanceSession.ReceiverTripCache()
        RouteGuidanceSession(receiverTripCache = cache) {}.apply {
            handle(start(41))
            updates(0, true, cue)
        }
        val session = RouteGuidanceSession(receiverTripCache = cache) {}
        val other = RouteGuidanceSession {}
        other.handle(start(42))
        session.handle(Iap2Csm.Frame(0x5200, byteArrayOf()))
        assertTrue(session.updates(1, true, cue).isEmpty())
        session.handle(start(42))
        session.handle(start(43))
        val queued = session.queuedUpdates(2, true, cue)
        assertEquals(4, queued.size)
        for (invalid in listOf(byteArrayOf(0), Iap2Csm.param(1, byteArrayOf()), Iap2Csm.u16(0, 42) + 0)) {
            session.handle(Iap2Csm.Frame(0x5203, invalid)) { fail("Malformed STOP must not revoke") }
            assertTrue(queued.all { it.canStart() })
        }
        var revoked = 0
        val stop = Iap2Csm.Frame(0x5203, byteArrayOf())
        session.handle(stop) {
            revoked++
            assertTrue(queued.none { it.canStart() })
        }
        assertEquals(1, revoked)
        assertTrue(cache.components.isEmpty())
        session.handle(stop)
        assertTrue(session.updates(3, true, cue).isEmpty())
        assertEquals(2, other.updates(3, true, cue).size)

        session.handle(start(42))
        val fresh = session.queuedUpdates(4, true, cue.copy(instruction = "左转"))
        queued.forEach { it.onDiscarded?.invoke(); it.onWritten?.invoke(); it.retainHudFieldsOnRetirement?.invoke() }
        assertTrue(queued.none { it.canStart() })
        assertEquals(listOf(0x5202, 0x5201), fresh.map { it.frame.messageId })
        assertTrue(fresh.all { it.canStart() })
        assertFalse(cache.components.getValue(42).active)
    }

    @Test fun groupedStartAndStopUseAllValidComponentIds() {
        val session = RouteGuidanceSession {}
        val cue = NavigationCue("右转", 2, 100, remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000)
        val twoComponents = Iap2Csm.u16(0, 42) + Iap2Csm.u16(0, 43)
        session.handle(Iap2Csm.Frame(0x5200, twoComponents + Iap2Csm.u16(0, 42)))
        val updates = session.updates(0, true, cue)
        assertEquals(listOf(0x5202, 0x5201, 0x5202, 0x5201), updates.map { it.messageId })
        assertEquals(listOf(42, 42, 43, 43), updates.map { Iap2Csm.parseParams(it.body).first().asU16List().single() })
        session.handle(Iap2Csm.Frame(0x5203, twoComponents + Iap2Csm.u8(0, 44)))
        assertEquals(listOf(0x5201, 0x5201), session.updates(1_000, true, cue.copy(distanceMeters = 90)).map { it.messageId })
        session.handle(Iap2Csm.Frame(0x5203, twoComponents))
        assertTrue(session.updates(20_000, true, cue).isEmpty())
    }

    @Test fun discardingAnUnstartedClearKeepsItOwedToTheComponent() {
        val session = RouteGuidanceSession {}
        session.declareReceiveSupport(true, laneGuidanceSupported = true)
        session.handle(start(42))
        val withLanes = cue.copy(lanes = listOf(NavigationLane(3, true, 3)))
        session.updates(0, true, withLanes)
        session.refreshLaneSource(true, cue)
        val clear = session.queuedUpdates(10, true, cue).last()
        assertArrayEquals(byteArrayOf(0), fields(clear.frame)[0x12])
        session.declareReceiveSupport(true, maneuverSupported = false)
        assertFalse(clear.canStart())
        val replacement = session.queuedUpdates(11, true, cue).single()
        assertTrue(replacement.canStart())
        assertArrayEquals(byteArrayOf(0), fields(replacement.frame)[0x12])
        assertTrue(replacement.commitStart!!.invoke())
        assertFalse(fields(session.updates(10_011, true, cue).single()).containsKey(0x12))
    }

    private val cue = NavigationCue("右转进入测试路", 2, 300, remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000)
    private fun start(id: Int) = Iap2Csm.Frame(0x5200, Iap2Csm.u16(0, id) + Iap2Csm.param(1, byteArrayOf()) + Iap2Csm.param(2, byteArrayOf()))
    private fun fields(f: Iap2Csm.Frame) = Iap2Csm.parseParams(f.body).associate { it.id to it.value }
    @Test fun sourceReadyIsDiagnosedWithoutFabricatingASubscription() {
        val logs = mutableListOf<String>()
        val s = RouteGuidanceSession(log = logs::add)
        assertTrue(s.updates(0, true, cue).isEmpty())
        assertTrue(logs.single().contains("source_ready_wait_subscription"))
        s.updates(1000, true, cue)
        assertEquals(1, logs.size)
        s.handle(start(42))
        assertEquals(listOf(0x5202, 0x5201), s.updates(2000, true, cue).map { it.messageId })
        assertTrue(logs.any { it.contains("source_and_subscription_ready") })
    }
    @Test fun requiresSubscriptionAndScope() {
        val s = RouteGuidanceSession {}
        assertTrue(s.updates(0, true, cue).isEmpty())
        s.handle(start(42))
        // A fresh subscription answers the receiver watchdog with an idle state=0 status
        // even while the guidance scope is disabled.
        val idle = s.updates(1, false, cue).single()
        assertEquals(0x5201, idle.messageId)
        assertArrayEquals(byteArrayOf(0), fields(idle)[1])
        assertTrue(s.updates(2000,false,cue).isEmpty())
    }
    @Test fun realComponentAndManeuverBeforeReference() {
        val s = RouteGuidanceSession {}; s.handle(start(0x1234))
        val frames = s.updates(0, true, cue)
        assertEquals(listOf(0x5202, 0x5201), frames.map { it.messageId })
        frames.forEach { assertArrayEquals(byteArrayOf(0x12, 0x34), fields(it)[0]) }
        assertArrayEquals(byteArrayOf(2), fields(frames[0])[3])
        assertArrayEquals(byteArrayOf(0, 0, 1, 0x2c), fields(frames[1])[0x0a])
        assertArrayEquals(byteArrayOf(0, 0), fields(frames[1])[0x0d])
        assertArrayEquals(byteArrayOf(0, 1), fields(frames[1])[0x0e])
        assertTrue(fields(frames[1]).containsKey(5)); assertFalse(fields(frames[0]).containsKey(8))
    }
    @Test fun clearsOnceOnCancellationAndScopeChange() {
        val s = RouteGuidanceSession {}; s.handle(start(42)); s.updates(0, true, cue)
        val clear = s.updates(1000, true, null).single()
        assertEquals(0x5201, clear.messageId)
        assertArrayEquals(byteArrayOf(0), fields(clear)[1])
        assertArrayEquals(byteArrayOf(0, 0), fields(clear)[0x0e])
        assertTrue(s.updates(2000, true, null).isEmpty())
        assertEquals(2, s.updates(3000, true, cue).size)
        assertArrayEquals(byteArrayOf(0), fields(s.updates(4000, false, cue).single())[1])
    }
    @Test fun stopAndNewGenerationDoNotReuseSubscriptions() {
        val s = RouteGuidanceSession {}; s.handle(start(42))
        s.handle(Iap2Csm.Frame(0x5203, Iap2Csm.u16(0, 42)))
        assertTrue(s.updates(0, true, cue).isEmpty())
        assertTrue(RouteGuidanceSession {}.updates(0, true, cue).isEmpty())
    }
    @Test fun rejectsMalformedAndFiltersOptionalFields() {
        val s = RouteGuidanceSession {}
        s.handle(Iap2Csm.Frame(0x5200, byteArrayOf(0, 6, 0, 0, 42)))
        assertTrue(s.updates(0, true, cue).isEmpty())
        s.handle(Iap2Csm.Frame(0x5200, Iap2Csm.u16(0, 42)))
        val f = fields(s.updates(1, true, cue).last())
        assertFalse(f.containsKey(0x13)); assertFalse(f.containsKey(0x14))
    }
    @Test fun rateLimitAndDeduplicate() {
        val s = RouteGuidanceSession {}; s.handle(start(42)); s.updates(0, true, cue)
        assertTrue(s.updates(100, true, cue.copy(distanceMeters = 200)).isEmpty())
        assertTrue(s.updates(1000, true, cue).isEmpty())
        assertEquals(listOf(0x5201), s.updates(1001, true, cue.copy(distanceMeters = 200)).map { it.messageId })
    }

    @Test fun unchangedActiveRouteSendsOnlyStatusEveryTenSecondsUntilCleared() {
        val s = RouteGuidanceSession {}
        s.handle(start(0x1234))
        val original = s.updates(0, true, cue)
        assertEquals(listOf(0x5202, 0x5201), original.map { it.messageId })
        assertTrue(s.updates(9_999, true, cue).isEmpty())
        val heartbeat = s.updates(10_000, true, cue).single()
        assertEquals(0x5201, heartbeat.messageId)
        assertArrayEquals(original.last().body, heartbeat.body)
        assertTrue(s.updates(19_999, true, cue).isEmpty())
        assertEquals(0x5201, s.updates(20_000, true, cue).single().messageId)
        val clear = s.updates(21_000, true, cue.copy(state = 0)).single()
        assertEquals(0x5201, clear.messageId)
        assertArrayEquals(byteArrayOf(0), fields(clear)[1])
        assertTrue(s.updates(31_000, true, cue.copy(state = 0)).isEmpty())
    }

    @Test fun structuredCarWithUturnReachesWireAsCpUturnWithRoadAndActualSource() {
        val s = RouteGuidanceSession {}; s.handle(start(42))
        val cue = io.github.hypercar.navigation.CarWithCueMapper.map(2, 5, 35, "test")!!
        assertArrayEquals(byteArrayOf(0), fields(s.updates(0, true, cue).single())[1])
        val frames = s.updates(1000, true, cue.copy(estimatedArrivalEpochSeconds = 2_000_000, remainingDistanceMeters = 3500))
        assertArrayEquals(byteArrayOf(4), fields(frames[0])[3])
        assertArrayEquals("test\u0000".encodeToByteArray(), fields(frames[0])[4])
        assertArrayEquals("CarWith\u0000".encodeToByteArray(), fields(frames[1])[0x13])
        assertArrayEquals(byteArrayOf(0, 0, 0, 35), fields(frames[1])[0x0a])
        assertArrayEquals(byteArrayOf(0, 0, 0x0d, 0xac.toByte()), fields(frames[1])[7]) // The matched trip total is independent of the 35m segment.
    }

    @Test fun activeRouteCarriesRemainingTimeAndDistanceWithoutChangingNextTurnDistance() {
        val s = RouteGuidanceSession {}
        val active = cue.copy(maneuver = null, currentRoad = "测试路", remainingTimeSeconds = 256, remainingDistanceMeters = 1200)
        s.handle(start(42))
        val update = fields(s.updates(0, true, active).single())
        assertArrayEquals(byteArrayOf(0, 0, 0, 0, 0, 0, 1, 0), update[0x06])
        assertArrayEquals(byteArrayOf(0, 0, 4, 0xb0.toByte()), update[0x07])
        assertFalse(update.containsKey(0x03)) // No declared road name limit.
        assertFalse(update.containsKey(0x0a)) // The route total cannot substitute for a missing maneuver.
        assertFalse(update.keys.any { it in 0x0a..0x0c })
        val maneuver = fields(s.updates(1000, true, active.copy(maneuver = cue.maneuver)).last())
        assertArrayEquals(byteArrayOf(0, 0, 1, 0x2c), maneuver[0x0a])
        assertArrayEquals("300\u0000".encodeToByteArray(), maneuver[0x0b])
        assertArrayEquals(byteArrayOf(2), maneuver[0x0c])
        val stopped = fields(s.updates(2000, true, active.copy(state = 2)).single())
        assertFalse(stopped.keys.any { it in setOf(0x03, 0x06, 0x07) || it in 0x0a..0x0c })
        val invalid = fields(s.updates(3000, true, active.copy(remainingTimeSeconds = -1, remainingDistanceMeters = 0x1_0000_0000)).single())
        assertFalse(invalid.keys.any { it in setOf(0x06, 0x07) })
    }

    @Test fun nextTurnKilometersAndTripMetersKeepSeparateTextAndUnits() {
        val s = RouteGuidanceSession {}
        s.handle(start(42))
        val update = fields(s.updates(0, true, cue.copy(distanceMeters = 1250, remainingDistanceMeters = 950)).last())
        assertArrayEquals("950\u0000".encodeToByteArray(), update[0x08])
        assertArrayEquals(byteArrayOf(2), update[0x09])
        assertArrayEquals("1.25\u0000".encodeToByteArray(), update[0x0b])
        assertArrayEquals(byteArrayOf(0), update[0x0c])
    }

    @Test fun currentRoadMatchesTheSubscribedComponentsUtf8Limit() {
        fun component(id: Int, limit: Int) = Iap2Csm.group(30,
            Iap2Csm.u16(0, id), Iap2Csm.string(1, "RouteGuidance"), Iap2Csm.u16(2, limit))
        val peer = Iap2Messages.parseIdentification(Iap2Csm.u16(7, 0x5201) +
            component(42, 8) + component(43, 11) + component(44, 8) + component(44, 12))
        assertEquals(mapOf(42 to 8, 43 to 11), peer.guidanceTextLimits.mapValues { it.value.currentRoad })
        val s = RouteGuidanceSession {}
        s.declareReceiveSupport(peer)
        for (id in 42..44) s.handle(start(id))
        val road = cue.copy(currentRoad = "东街🧭\u0000路")
        val routeUpdates = s.updates(0, true, road).filter { it.messageId == 0x5201 }.map(::fields)
        assertArrayEquals("东街\u0000".encodeToByteArray(), routeUpdates[0][0x03])
        assertArrayEquals("东街🧭\u0000".encodeToByteArray(), routeUpdates[1][0x03])
        assertFalse(routeUpdates[2].containsKey(0x03))
        val cleared = s.updates(1000, true, road.copy(state = 0))
        assertTrue(cleared.all { !fields(it).containsKey(0x03) })
    }

    @Test fun maneuverTextLimitsUseUtf8BytesForEachReceiverComponent() {
        val session = RouteGuidanceSession {}
        val peer = Iap2Messages.parseIdentification(Iap2Csm.param(Iap2Messages.IDENT_RECEIVE_IDS, byteArrayOf(0x52, 1, 0x52, 2)) +
            Iap2Csm.group(30, Iap2Csm.u16(0, 42), Iap2Csm.u16(4, 8), Iap2Csm.u16(5, 5)) +
            Iap2Csm.group(30, Iap2Csm.u16(0, 43), Iap2Csm.u16(4, 0), Iap2Csm.u16(5, 12)))
        session.declareReceiveSupport(peer)
        session.handle(start(42))
        session.handle(start(43))
        val descriptions = session.updates(0, true, cue.copy(instruction = "左转🧭", nextRoad = "东街🧭路"))
            .filter { it.messageId == 0x5202 }.map(::fields)
        assertArrayEquals("左\u0000".encodeToByteArray(), descriptions[0][2])
        assertArrayEquals("东街\u0000".encodeToByteArray(), descriptions[0][4])
        assertArrayEquals("左转🧭\u0000".encodeToByteArray(), descriptions[1][2])
        assertNull(descriptions[1][4])
    }

    @Test fun missingCurrentRoadClearsOnlyComponentsThatReceivedIt() {
        val s = RouteGuidanceSession {}
        s.declareReceiveSupport(true, mapOf(42 to 64))
        s.handle(start(42))
        s.handle(start(43))
        fun routeUpdates(now: Long, currentRoad: String) =
            s.updates(now, true, cue.copy(currentRoad = currentRoad))
                .filter { it.messageId == 0x5201 }.map(::fields)

        assertTrue(routeUpdates(0, "").none { it.containsKey(0x03) })
        val named = routeUpdates(1000, "测试路")
        assertArrayEquals("测试路\u0000".encodeToByteArray(), named[0][0x03])
        assertFalse(named[1].containsKey(0x03))

        val cleared = routeUpdates(2000, "")
        assertArrayEquals(byteArrayOf(0), cleared[0][0x03])
        assertArrayEquals(byteArrayOf(1), cleared[0][1])
        assertFalse(cleared[1].containsKey(0x03))
        assertTrue(routeUpdates(12_000, "").none { it.containsKey(0x03) })
    }

    @Test fun subscriptionWithoutSourceWaitsWithoutInventingInitialGuidance() {
        val s = RouteGuidanceSession {}; s.handle(start(42))
        // The subscription itself gets one idle 0x5201 so receivers with a post-subscribe
        // watchdog (ccNC 650ms) see a component response before any source exists.
        val idle = s.updates(0, true, null).single()
        assertEquals(0x5201, idle.messageId)
        assertArrayEquals(byteArrayOf(0), fields(idle)[1])
        assertTrue(s.updates(1000, false, null).isEmpty())
        assertTrue(s.updates(2000, false, cue).isEmpty())
        val active = s.updates(2001, true, cue)
        assertEquals(listOf(0x5202, 0x5201), active.map { it.messageId })
        assertArrayEquals(byteArrayOf(1), fields(active.last())[0x14])
        val clear = s.updates(4000, false, null).single()
        assertArrayEquals(byteArrayOf(0), fields(clear)[1])
        assertTrue(s.updates(6000, false, null).isEmpty())
    }

    @Test fun newComponentDoesNotInheritAnotherComponentsPendingClearOrClearedState() {
        val s = RouteGuidanceSession {}; s.handle(start(42)); s.updates(0, true, cue)
        s.handle(start(43))
        // The clear for 42 and the fresh-subscription idle status for 43 travel together.
        val clear = s.updates(1000, true, null)
        assertEquals(2, clear.size)
        assertArrayEquals(byteArrayOf(0,42), fields(clear[0])[0])
        assertArrayEquals(byteArrayOf(0,43), fields(clear[1])[0])
        assertTrue(clear.all { fields(it)[1]!!.contentEquals(byteArrayOf(0)) })
        s.handle(start(44))
        val fresh44 = s.updates(2000, true, null).single()
        assertArrayEquals(byteArrayOf(0,44), fields(fresh44)[0])
        s.handle(Iap2Csm.Frame(0x5203,Iap2Csm.u16(0,42)))
        s.handle(start(42))
        val resubscribed = s.updates(3000, true, null).single()
        assertArrayEquals(byteArrayOf(0,42), fields(resubscribed)[0])
        assertEquals(6, s.updates(4000, true, cue).size)
    }

    @Test fun maneuverUpdateIncludesDrivingSideJunctionTypeAndSignedExitAngle() {
        val s = RouteGuidanceSession(includeJunctionGeometry = true) {}
        s.handle(start(42))
        val left = s.updates(0, true, cue.copy(instruction = "左转", maneuver = 1)).first { it.messageId == 0x5202 }
        val leftFields = fields(left)
        assertArrayEquals(byteArrayOf(0), leftFields[8]) // DrivingSide = right-hand
        assertArrayEquals(byteArrayOf(0), leftFields[9]) // JunctionType = single intersection
        assertArrayEquals(byteArrayOf(0xff.toByte(), 0xa6.toByte()), leftFields[11]) // -90 deg
        val right = s.updates(1000, true, cue.copy(instruction = "右转", maneuver = 2)).first { it.messageId == 0x5202 }
        assertArrayEquals(byteArrayOf(0, 90), fields(right)[11]) // +90 deg
        val uturn = s.updates(2000, true, cue.copy(instruction = "掉头", maneuver = 4)).first { it.messageId == 0x5202 }
        assertArrayEquals(byteArrayOf(0xff.toByte(), 0x4c.toByte()), fields(uturn)[11]) // -180 deg
        val roundabout = s.updates(3000, true, cue.copy(instruction = "进入环岛", maneuver = 6)).first { it.messageId == 0x5202 }
        assertArrayEquals(byteArrayOf(1), fields(roundabout)[9]) // JunctionType = roundabout
        assertNull(fields(roundabout)[11])
    }
}
