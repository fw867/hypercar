package io.github.hypercar.navigation

import io.github.hypercar.R
import org.junit.Assert.*
import org.junit.Test

class AmapAutoNavigationStateTest {
    private val state = AmapAutoNavigationState()
    private val packet = mapOf<String, Any>(
        "KEY_TYPE" to 10001, "TYPE" to 0, "NEW_ICON" to 3, "ICON" to 3,
        "CUR_ROAD_NAME" to "甲路", "NEXT_ROAD_NAME" to "乙路", "CUR_SEG_NUM" to 7,
        "SEG_REMAIN_DIS" to 84, "ROUTE_REMAIN_DIS" to 31615, "ROUTE_REMAIN_TIME" to 2875,
    )
    private fun guide(now: Long, vararg overrides: Pair<String, Any>) {
        val values = packet + overrides
        state.receive(now, 10000 + now / 1000, values::get)
    }
    private fun light(now: Long, color: Int, seconds: Int) {
        state.receive(now, 0, mapOf("KEY_TYPE" to 60073, "trafficLightStatus" to color,
            "redLightCountDownSeconds" to seconds, "greenLightLastSecond" to 3)::get)
    }

    @Test fun duplicateSamplesDoNotChangeTheRouteOrUseTripLengthForTurnDistance() {
        guide(995)
        val cue = checkNotNull(state.snapshot(995))
        assertEquals(2, cue.maneuver)
        assertEquals("右转 乙路", cue.instruction)
        assertEquals("甲路", cue.currentRoad)
        assertEquals(84L, cue.distanceMeters)
        assertEquals(31615L, cue.remainingDistanceMeters)
        assertEquals(12875L, cue.estimatedArrivalEpochSeconds)
        guide(1002)
        assertEquals(cue, state.snapshot(1003))
        guide(2000, "NEW_ICON" to 21, "ICON" to 11)
        assertEquals(NavigationTurn.ROUNDABOUT_LEFT.label, state.snapshot(2000)?.generatedTurnLabel)
        assertEquals(cue.routeGeneration, state.generation)
        guide(3000, "NEW_ICON" to 0, "ICON" to 2)
        assertEquals(1, state.snapshot(3000)?.maneuver)
        guide(4000, "NEW_ICON" to 999)
        assertNull(state.snapshot(4000)?.maneuver)
    }

    @Test fun lightIsOnlyAHudAnnotationAndNeverRefreshesTheGuide() {
        light(50, 1, 14)
        assertNull(state.snapshot(50, true))
        guide(100)
        val base = state.snapshot(100)
        light(110, 1, 14)
        assertEquals("红灯14秒", state.snapshot(110, true)?.hudSignal?.text)
        assertEquals(base, state.snapshot(110))
        guide(120)
        assertEquals("红灯13秒", state.snapshot(1110, true)?.hudSignal?.text)
        light(1200, 4, 30)
        assertEquals("绿灯30秒", state.snapshot(1200, true)?.hudSignal?.text)
        assertEquals(R.string.hud_signal_green, state.snapshot(1200, true)?.hudSignal?.color)
        assertEquals(base, state.snapshot(3200, true))
        light(6119, 1, 7)
        assertNull(state.snapshot(6120, true))
        state.expire(6120)
        assertNull(state.generation)
    }

    @Test fun invalidOrDistantSignalsAndTurnChangesPreserveOnlyTheCurrentManeuver() {
        guide(0, "SEG_REMAIN_DIS" to 234)
        light(1, 1, 9)
        assertNull(state.snapshot(2, true)?.hudSignal)
        guide(10)
        for ((status, seconds) in listOf(0 to 9, 7 to 1, 4 to 0, 1 to 301)) {
            light(11, 1, 8)
            light(12, status, seconds)
            assertNull(state.snapshot(12, true)?.hudSignal)
            assertEquals(2, state.snapshot(12, true)?.maneuver)
        }
        light(15, 4, 17)
        guide(16, "CUR_SEG_NUM" to 8)
        assertNull(state.snapshot(16, true)?.hudSignal)
        light(17, 4, 17)
        assertNull(state.snapshot(17, true)?.hudSignal)
        guide(18, "NEW_ICON" to 2)
        assertNull(state.snapshot(18, true)?.hudSignal)
    }

    @Test fun queuedLampAfterAdjacentJunctionCannotReplaceTheNextArrowOrDelayFreshLights() {
        guide(100, "SEG_REMAIN_DIS" to 5)
        val route = state.generation
        light(130, 1, 22)
        assertNotNull(state.snapshot(131, true)?.hudSignal)
        fun next(at: Long) = guide(at, "CUR_SEG_NUM" to 8, "SEG_REMAIN_DIS" to 105,
            "CUR_ROAD_NAME" to "乙路", "NEXT_ROAD_NAME" to "丙路")
        next(200)
        light(230, 1, 22)
        val current = checkNotNull(state.snapshot(231, true))
        assertEquals(route, current.routeGeneration)
        assertEquals("右转 丙路", current.instruction)
        assertNull(current.hudSignal)
        next(1_000)
        light(2_199, 1, 20)
        assertNull(state.snapshot(2_199, true)?.hudSignal)
        light(2_200, 4, 13)
        assertEquals("绿灯13秒", state.snapshot(2_200, true)?.hudSignal?.text)
    }

    @Test fun cruiseAndReconnectionStartFreshEvenIfTheOldDisplayStillReceivesPackets() {
        guide(10, "TYPE" to 1)
        val old = checkNotNull(state.generation)
        light(11, 4, 11)
        guide(12, "TYPE" to 2)
        assertNull(state.snapshot(12, true))
        guide(13)
        assertNotEquals(old, state.generation)
        assertNull(state.snapshot(13, true)?.hudSignal)
        val fresh = AmapAutoNavigationState()
        guide(14)
        light(15, 1, 25)
        assertNull(fresh.snapshot(16, true))
        fresh.receive(17, 10000, packet::get)
        state.expire(7000)
        assertNotNull(fresh.generation)
        assertNull(fresh.snapshot(18, true)?.hudSignal)
    }

    @Test fun repeatedTurnAfterRerouteDoesNotInheritTheOldLightOrRoute() {
        guide(10, "ROUTE_ALL_DIS" to 35000)
        val first = state.generation
        light(20, 1, 30)
        guide(30, "ROUTE_ALL_DIS" to 35000)
        assertEquals(first, state.generation)
        assertNotNull(state.snapshot(30, true)?.hudSignal)
        guide(40, "ROUTE_ALL_DIS" to 38000)
        assertNotEquals(first, state.generation)
        assertNull(state.snapshot(40, true)?.hudSignal)
        val next = state.generation
        light(50, 4, 8)
        guide(60, "CUR_SEG_NUM" to 0)
        assertNotEquals(next, state.generation)
        assertNull(state.snapshot(60, true)?.hudSignal)
        assertEquals(2, state.snapshot(61, true)?.maneuver)
    }

    private fun reroute(now: Long, success: Boolean) = state.receive(now, 0,
        mapOf("KEY_TYPE" to 12103, "EXTRA_NAVI_REROUTE_RESULT" to success)::get)

    @Test fun successfulRerouteSeparatesEvenIdenticalGuidesAndDoesNotInterruptTheArrow() {
        guide(0, "ROUTE_ALL_DIS" to 35000)
        light(1, 1, 29)
        val original = checkNotNull(state.snapshot(2))
        reroute(3, false)
        assertNotNull(state.snapshot(4, true)?.hudSignal)
        reroute(5, true)
        assertEquals(original, state.snapshot(6, true))
        light(7, 1, 28)
        assertNull(state.snapshot(8, true)?.hudSignal)
        guide(9, "ROUTE_ALL_DIS" to 35000)
        val route = state.generation
        assertNotEquals(original.routeGeneration, route)
        guide(10, "ROUTE_ALL_DIS" to 35000)
        assertEquals(route, state.generation)
        light(11, 1, 27)
        assertNull(state.snapshot(12, true)?.hudSignal)
        guide(100, "NEW_ICON" to 2)
        assertEquals(1, state.snapshot(101, true)?.maneuver)
        guide(2009, "NEW_ICON" to 2)
        light(2010, 4, 17)
        assertEquals("绿灯17秒", state.snapshot(2010, true)?.hudSignal?.text)
    }

    @Test fun rerouteResultDoesNotRefreshAnExpiredGuideOrAllowALampAcrossCruise() {
        guide(0)
        reroute(5900, true)
        state.expire(6000)
        assertNull(state.snapshot(6000, true))
        guide(6100)
        light(6101, 1, 20)
        assertNull(state.snapshot(6102, true)?.hudSignal)
        light(8000, 4, 20)
        assertNotNull(state.snapshot(8001, true)?.hudSignal)
        reroute(8003, true)
        guide(8004, "TYPE" to 2)
        guide(8005)
        light(8006, 4, 19)
        assertNull(state.snapshot(8007, true)?.hudSignal)
        assertEquals(2, state.snapshot(8007)?.maneuver)
    }

    @Test fun delayedLampAfterImplicitRerouteCannotBeAttachedToAnIdenticalTurn() {
        guide(0, "ROUTE_ALL_DIS" to 35000)
        light(10, 1, 29)
        guide(50, "ROUTE_ALL_DIS" to 36000)
        light(50, 1, 28)
        assertNull(state.snapshot(51, true)?.hudSignal)
        guide(1000, "ROUTE_ALL_DIS" to 36000)
        light(2049, 1, 27)
        assertNull(state.snapshot(2049, true)?.hudSignal)
        guide(2050, "ROUTE_ALL_DIS" to 36000)
        light(2050, 4, 17)
        assertEquals("绿灯17秒", state.snapshot(2050, true)?.hudSignal?.text)
    }

    @Test fun lateSignalOrCruiseCannotReinstateAReplacedLightOrOldRoute() {
        guide(100)
        light(200, 4, 12)
        light(300, 1, 25)
        light(250, 4, 11)
        assertEquals("红灯25秒", state.snapshot(310, true)?.hudSignal?.text)
        guide(400, "CUR_ROAD_NAME" to "丙路")
        assertNull(state.snapshot(400, true)?.hudSignal)
        guide(500, "TYPE" to 2)
        guide(450)
        assertNull(state.snapshot(510, true))
    }

    @Test fun partialAndUnrelatedBroadcastsCannotExtendOrReviveAnOldTrip() {
        guide(0)
        val first = state.generation
        state.receive(1000, 0, mapOf("KEY_TYPE" to 10019, "EXTRA_STATE" to 40)::get)
        guide(2000, "SEG_REMAIN_DIS" to -1)
        guide(3000, "ROUTE_REMAIN_DIS" to 4)
        guide(4000, "ROUTE_REMAIN_TIME" to "bad")
        guide(5000, "TYPE" to 99)
        assertEquals(0L, state.lastGuideAt)
        assertNull(state.snapshot(6000))
        guide(6001)
        assertNotEquals(first, state.generation)
        state.expire(6002)
        assertNotNull(state.generation)
    }
}
