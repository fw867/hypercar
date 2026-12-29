package io.github.hypercar.iap2

import io.github.hypercar.carui.MapProvider
import io.github.hypercar.navigation.AmapLinkNavigationState
import io.github.hypercar.navigation.CarWithCueMapper
import io.github.hypercar.navigation.CarWithNavigationState
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CarPlusLinkFallbackTest {
    private val car = CarWithNavigationState()
    private val token = car.begin()
    init {
        car.reset(token)
        car.observeMap(MapProvider.AMAP.packageName, 2, 1)
    }
    private val amap = AmapLinkNavigationState { 2_000_000L }
    private val binding = amap.begin()
    private val session = RouteGuidanceSession {}.apply {
        declareReceiveSupport(true, laneGuidanceSupported = true, maneuverTextLimits = mapOf(
            2 to Iap2Messages.GuidanceTextLimits(64, 64, 64, maneuverCapacity = 8, laneGuidanceCapacity = 8)))
        handle(Iap2Csm.Frame(0x5200, Iap2Csm.u16(0, 2)))
    }

    private fun hud(now: Long) = car.projectedHudSnapshot(now, amap.carPlusTrip(now, forHud = true),
        window = 1, continuity = true, carPlus = true)

    private fun fields(frame: Iap2Csm.Frame) = Iap2Csm.parseParams(frame.body).associate { it.id to it.value }

    private fun rightTurn(meters: Int) = JSONObject().put("curManeuverID", 3).put("nextRouteName", "测试路")
        .put("segmentRemainDist", meters).put("routeRemainDist", 3200).put("routeRemainTime", 500)
        .put("pathID", 1).put("curSegIdx", 2)

    private fun rightTurnWithLanes() {
        assertTrue(amap.accept(binding, 4, rightTurn(267), 1000, carPlus = true))
        sendLanes(1100)
    }

    private fun sendLanes(now: Long, plus: Boolean = true) {
        // The HyperCar log records two lanes but omits the arrays. Use a synthetic recommendation.
        assertTrue(amap.accept(binding, 14, JSONObject("""{"laneCount":2,"backLane":[3,3],"frontLane":[255,3]}"""),
            now, carPlus = plus, xiaomiHud = !plus))
    }

    @Test fun idleNbtSubscriptionReceivesLinkLanesThenWithdrawsThemAndClearsTheRoute() {
        val idle = session.updates(10, true, hud(10)).single()
        assertEquals(0x5201, idle.messageId)
        assertArrayEquals(byteArrayOf(0), fields(idle)[1])

        rightTurnWithLanes()
        val frames = session.updates(1200, true, hud(1200))
        assertEquals(listOf(0x5204, 0x5202, 0x5201), frames.map { it.messageId })
        frames.forEach { assertArrayEquals(byteArrayOf(0, 2), fields(it)[0]) }
        val lanes = Iap2Csm.parseParams(frames.first().body).filter { it.id == 2 }
        assertEquals(listOf(0, 2), lanes.map { lane ->
            Iap2Csm.parseParams(lane.value).single { it.id == 1 }.value.single().toInt()
        })
        assertArrayEquals(byteArrayOf(2), fields(frames[1])[3])
        val status = fields(frames.last())
        assertArrayEquals(byteArrayOf(1), status[1])
        assertArrayEquals(byteArrayOf(0, 0), fields(frames.first())[1])
        assertArrayEquals(byteArrayOf(0, 0), status[0x10])
        assertArrayEquals(byteArrayOf(1), status[0x12])

        assertTrue(amap.accept(binding, 14, JSONObject().put("laneCount", 0), 2300, carPlus = true))
        val withdrawn = session.updates(2300, true, hud(2300))
        assertTrue(withdrawn.none { it.messageId == 0x5204 })
        val turnOnly = fields(withdrawn.single { it.messageId == 0x5201 })
        assertArrayEquals(byteArrayOf(1), turnOnly[1])
        assertArrayEquals(byteArrayOf(0), turnOnly[0x12])

        assertTrue(amap.accept(binding, 100, null, 3500, carPlus = true))
        val cleared = session.updates(3500, true, hud(3500)).single()
        assertEquals(0x5201, cleared.messageId)
        assertArrayEquals(byteArrayOf(0), fields(cleared)[1])
        assertTrue(session.updates(4600, true, hud(4600)).isEmpty())
    }

    @Test fun sameJunctionProgressKeepsThePublishedLaneTableUntilGuidanceExpires() {
        rightTurnWithLanes()
        assertTrue(session.updates(1200, true, hud(1200)).any { it.messageId == 0x5204 })
        assertTrue(amap.accept(binding, 4, rightTurn(180), 11_000, carPlus = true, receivedAt = 10_000))
        val progress = session.updates(16_101, true, hud(16_101))
        assertTrue(progress.none { it.messageId == 0x5204 })
        val active = fields(progress.single { it.messageId == 0x5201 })
        assertArrayEquals(byteArrayOf(0, 0), active[0x10])
        assertArrayEquals(byteArrayOf(1), active[0x12])
        val expired = fields(session.updates(25_001, true, hud(25_001)).single { it.messageId == 0x5201 })
        assertArrayEquals(byteArrayOf(0), expired[1])
        assertArrayEquals(byteArrayOf(0), expired[0x12])
    }

    @Test fun confirmationReceivedExactlyAtFifteenSecondsKeepsTheTableDespiteDecoderDelay() {
        rightTurnWithLanes()
        assertTrue(amap.accept(binding, 4, rightTurn(250), 2000, carPlus = true))
        val original = requireNotNull(hud(2100))
        assertEquals(1, session.updates(2100, true, original).count { it.messageId == 0x5204 })

        // Both the turn and the lane confirmation are exactly 15 seconds old on receipt.
        assertTrue(amap.accept(binding, 4, rightTurn(170), 17_025, carPlus = true, receivedAt = 17_000))
        val current = requireNotNull(hud(17_025))
        assertEquals(original.routeGeneration, current.routeGeneration)
        assertEquals(original.projectedHudSource, current.projectedHudSource)
        val progress = session.updates(17_025, true, current)
        assertTrue(progress.none { it.messageId == 0x5204 })
        val status = fields(progress.single { it.messageId == 0x5201 })
        assertArrayEquals(byteArrayOf(1), status[1])
        assertArrayEquals(byteArrayOf(0, 0), status[0x10])
        assertArrayEquals(byteArrayOf(1), status[0x12])
        assertEquals(original.lanes, requireNotNull(hud(32_000)).lanes)
        assertNull(hud(32_001))
    }

    @Test fun newTableRevokesQueuedStandaloneLaneWithdrawal() {
        checkQueuedLaneWithdrawal()
    }

    @Test fun xiaomiNewTableRevokesQueuedStandaloneLaneWithdrawal() {
        checkQueuedLaneWithdrawal(plus = false)
    }

    @Test fun newTableRevokesQueuedMatchedLaneWithdrawal() {
        assertTrue(car.update(token, CarWithCueMapper.map(2, 3, 267, "测试路"), 900))
        checkQueuedLaneWithdrawal()
    }

    private fun checkQueuedLaneWithdrawal(plus: Boolean = true) {
        fun current(at: Long) = if (plus) hud(at) else car.projectedHudSnapshot(at, amap.systemHudTrip(at), 1)
        assertTrue(amap.accept(binding, 4, rightTurn(267), 1000, carPlus = plus, xiaomiHud = !plus))
        sendLanes(1100, plus)
        assertTrue(session.updates(1200, true, current(1200)).any { it.messageId == 0x5204 })
        var now = 2300L
        assertTrue(amap.accept(binding, 14, JSONObject().put("laneCount", 0), now, carPlus = plus, xiaomiHud = !plus))
        val clear = session.queuedUpdates(now, true, current(now), liveCue = { true to current(now) })
            .single { it.frame.messageId == 0x5201 }
        assertArrayEquals(byteArrayOf(0), fields(clear.frame)[0x12])
        val live = requireNotNull(clear.liveSourceAllowsFirstWrite)
        assertTrue(clear.canStart())
        assertTrue(live())

        // Nothing except the lane table changes before the transport attempts its first byte.
        now = 2350L
        sendLanes(now, plus)
        assertFalse(live())
        assertFalse(clear.canStart())
        clear.onDiscarded?.invoke()
        val resumed = session.updates(now, true, current(now))
        assertTrue(resumed.none { it.messageId == 0x5204 })
        assertArrayEquals(byteArrayOf(1), fields(resumed.single { it.messageId == 0x5201 })[0x12])
    }

    @Test fun cancellationRevokesPendingLaneAndTurnBeforeFirstWrite() {
        rightTurnWithLanes()
        var now = 1200L
        val pending = session.queuedUpdates(now, true, hud(now), liveCue = { true to hud(now) })
        assertEquals(listOf(0x5204, 0x5202, 0x5201), pending.map { it.frame.messageId })
        assertTrue(pending.all { it.canStart() })
        now = 1300L
        assertTrue(amap.accept(binding, 100, null, now, carPlus = true))
        assertTrue(pending.none { it.canStart() })
    }

    @Test fun completeLinkReplacesReplayAndWindowChangeRevokesQueuedLaneTable() {
        val cached = CarWithCueMapper.map(2, 7, 18, "缓存路口")!!
        assertTrue(car.update(token, cached, 500, replaySampledAt = 400))
        rightTurnWithLanes()
        val active = requireNotNull(hud(1200))
        assertEquals(3200L, active.remainingDistanceMeters)
        val pending = session.queuedUpdates(1200, true, active, liveCue = { true to hud(1300) })
        assertEquals(listOf(0x5204, 0x5202, 0x5201), pending.map { it.frame.messageId })
        assertTrue(pending.all { it.canStart() })
        car.observeMap(MapProvider.AMAP.packageName, 1250, 2)
        assertTrue(pending.none { it.canStart() })
        assertNull(car.projectedHudOwner(1300, amap.carPlusTrip(1300), 2, carPlus = true))
    }

    @Test fun identicalTurnAndLanesOnNewWindowOrRouteCannotAuthorizeAnOldBatch() {
        assertTrue(car.update(token, CarWithCueMapper.map(2, 3, 267, "测试路"), 900))
        rightTurnWithLanes()
        val first = requireNotNull(hud(1200))
        var current = first
        val queued = session.queuedUpdates(1200, true, first, liveCue = { true to current })
        assertEquals(listOf(0x5204, 0x5202, 0x5201), queued.map { it.frame.messageId })
        assertTrue(queued.all { it.canStart() })
        val trip = requireNotNull(amap.carPlusTrip(1200))
        car.observeMap(MapProvider.AMAP.packageName, 1300, 2)
        val fresh = trip.copy(guidanceAt = 1310, lanesAt = 1320)
        current = requireNotNull(car.projectedHudSnapshot(1330, fresh, 2, carPlus = true))
        assertEquals(first.copy(projectedHudSource = current.projectedHudSource), current)
        assertTrue(queued.none { it.canStart() })
        val next = session.queuedUpdates(1331, true, current, liveCue = { true to current })
        assertEquals(listOf(0x5204, 0x5202, 0x5201), next.map { it.frame.messageId })
        assertTrue(next.all { it.canStart() })
        val rerouted = fresh.copy(epoch = fresh.epoch + 1, startedAt = 1400, guidanceAt = 1410, lanesAt = 1420)
        assertTrue(car.update(token, CarWithCueMapper.map(2, 3, 267, "测试路"), 1421))
        current = requireNotNull(car.projectedHudSnapshot(1422, rerouted, 2, carPlus = true))
        assertEquals(first.copy(projectedHudSource = current.projectedHudSource), current)
        assertTrue(next.none { it.canStart() })
    }
}
