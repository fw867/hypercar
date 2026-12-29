package io.github.hypercar.iap2

import io.github.hypercar.navigation.AmapLinkNavigationState
import io.github.hypercar.navigation.CarWithNavigationState
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CarPlusLinkFallbackTest {
    private val car = CarWithNavigationState().apply { reset(begin(now = 1), now = 2) }
    private val amap = AmapLinkNavigationState { 2_000_000L }
    private val binding = amap.begin()
    private val session = RouteGuidanceSession {}.apply {
        declareReceiveSupport(true, laneGuidanceSupported = true, maneuverTextLimits = mapOf(
            2 to Iap2Messages.GuidanceTextLimits(64, 64, 64, maneuverCapacity = 8, laneGuidanceCapacity = 8)))
        handle(Iap2Csm.Frame(0x5200, Iap2Csm.u16(0, 2)))
    }

    private fun hud(now: Long) = car.carPlusSnapshot(now, amap.carPlusTrip(now, forHud = true),
        allowRouteContinuity = true, fallbackForHud = true)

    private fun fields(frame: Iap2Csm.Frame) = Iap2Csm.parseParams(frame.body).associate { it.id to it.value }

    private fun rightTurnWithLanes() {
        assertTrue(amap.accept(binding, 4, JSONObject().put("curManeuverID", 3).put("nextRouteName", "测试路")
            .put("segmentRemainDist", 267).put("routeRemainDist", 3200).put("routeRemainTime", 500)
            .put("pathID", 1).put("curSegIdx", 2), 1000, carPlus = true))
        // The HyperCar log records two lanes but omits the arrays. Use a synthetic recommendation.
        assertTrue(amap.accept(binding, 14, JSONObject("""{"laneCount":2,"backLane":[3,3],"frontLane":[255,3]}"""),
            1100, carPlus = true))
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
}
