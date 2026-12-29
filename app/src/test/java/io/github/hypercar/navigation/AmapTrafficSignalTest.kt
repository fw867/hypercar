package io.github.hypercar.navigation

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AmapTrafficSignalTest {
    private val link = AmapLinkNavigationState { 2_000_000L }
    private val token = link.begin()
    private val empty = ClusterRouteObservation(null, null, null)
    private val plan = JSONObject("""{"highlightRoute":101,"info":{"101":{"segmentInfo":[
        {"length":300,"iconType":2,"linkInfo":[
          {"lon":[120,120.002],"lat":[30,30],"length":220},
          {"lon":[120.002,120.003],"lat":[30,30],"length":80}]},
        {"length":500,"iconType":2,"linkInfo":[{"lon":[120.003,120.008],"lat":[30,30],"length":500}]}
    ]}}}""")
    private fun update(time: Long, distance: Int, index: Int = 0) {
        val data = JSONObject("""{"curManeuverID":2,"pathID":101,"curSegIdx":$index,"segmentRemainDist":$distance,
            "routeRemainDist":${distance + 500},"routeRemainTime":90,"nextRouteName":"新路"}""")
        assertTrue(link.accept(token, 4, data, time))
    }
    private fun start(distance: Int = 50) {
        assertTrue(link.accept(token, 2, plan, 90))
        update(100, distance)
    }
    private fun light(x: String = "120.003", action: Int = 1, status: Int = 2, seconds: Int = 23, show: Int = 2) =
        """{"pos":{"lon":$x,"lat":30},"remainDis":2593,"statusInfos":[
          {"status":$status,"remainTime":$seconds,"mainAction":$action,"showType":$show}]}"""
    private fun lights(vararg values: String) =
        JSONObject("""{"commonInfos":[${values.joinToString(",")}]}""")
    private fun hud(now: Long) = link.hudSnapshot(now, empty)
    private fun label(now: Long) = hud(now)?.hudSignal?.text

    @Test fun projectedLateSignalOrWithdrawalCannotClearTheCurrentJunction() {
        start()
        for (plus in listOf(true, false)) {
            fun post(type: Int, data: JSONObject, at: Long) =
                link.accept(token, type, data, at, carPlus = plus, xiaomiHud = !plus)
            val at = if (plus) 200L else 300L
            assertTrue(post(12, lights(light()), at))
            val current = requireNotNull(label(at))
            assertFalse(post(13, JSONObject().put("pathID", 100), at + 1))
            assertFalse(post(12, lights(light()).put("curSegIdx", 1), at + 2))
            assertEquals(current, label(at + 3))
            assertTrue(post(13, JSONObject().put("pathID", 101).put("curSegIdx", 0), at + 4))
            assertNull(label(at + 5))
        }
    }

    @Test fun currentPhaseUsesArrivalClockAndNeverExtendsGuidanceOrChangesTheMap() {
        start()
        val map = link.clusterRoute(100)
        assertTrue(link.accept(token, 12, lights(light()), 700, receivedAt = 200))
        assertEquals("红灯23秒", label(1199))
        assertEquals("红灯22秒", label(1200))
        assertNull(label(2200))
        assertEquals(map, link.clusterRoute(1300))
        assertNull(link.snapshot(1300)?.hudSignal)
        assertEquals(100L, link.clusterRoute(2200).guidanceAt)
        assertFalse(link.accept(token, 12, lights(light()), 15_099))
        assertEquals(0, hud(15_101)?.state)
    }

    @Test fun nearestThroughLightIsIndependentOfArrayOrderAndFutureTurn() {
        start(115)
        val straight = light("120.002", 8, 4, 9)
        for (list in listOf(lights(light(), straight), lights(straight, light()))) {
            link.accept(token, 12, list, 200)
            assertEquals("直行绿灯9秒", label(200))
        }
        link.accept(token, 12, lights(light(), light("120.002", 1)), 220)
        assertNull(label(220))
        link.accept(token, 12, lights(straight), 230)
        update(300, 70)
        assertNull(label(300))
        update(302, 81)
        assertNull(label(303))
        update(305, 70)
        link.accept(token, 12, lights(straight, light(status = 8, seconds = 1)), 310)
        assertEquals("黄灯1秒", label(310))
        assertNull(label(1310))
    }

    @Test fun rejectsUnknownAmbiguousOrStalePhasesAndHonorsHide() {
        start()
        for (invalid in listOf(lights(light(status = 9)), lights(light(action = 2)), lights(light(seconds = 0)),
            lights(light(show = 1)), lights(light("120.004")), lights(light(), light(status = 4)),
            lights(light()).put("pathID", 102), lights(light()).put("curSegIdx", 1), JSONObject())) {
            link.accept(token, 12, lights(light()), 210)
            link.accept(token, 12, invalid, 210)
            assertNull(label(210))
        }
        link.accept(token, 12, lights(light()), 300)
        assertTrue(link.accept(token, 13, null, 310))
        assertFalse(link.accept(token, 12, lights(light()), 315, receivedAt = 305))
        assertNull(label(316))
        assertFalse(link.accept(token, 12, lights(light()), 2500, receivedAt = 350))
    }

    @Test fun singleSegmentRejectsDelayedExpiredSecondsAndOldPlanCallbacks() {
        plan.getJSONObject("info").getJSONObject("101").getJSONArray("segmentInfo").remove(1)
        start()
        assertNull(hud(100)?.upcomingManeuver)
        assertFalse(link.accept(token, 12, lights(light(seconds = 1)), 1200, receivedAt = 200))
        assertTrue(link.accept(token, 12, lights(light()), 1300))
        assertEquals("红灯23秒", label(1300))
        link.accept(token, 2, null, 1400)
        link.accept(token, 2, plan, 1450)
        assertFalse(link.accept(token, 12, lights(light()), 1500, receivedAt = 1350))
        assertNull(label(1500))
    }

    @Test fun crossingRerouteStopAndRebindRetireThePreviousSignal() {
        start()
        link.accept(token, 12, lights(light()), 130)
        update(150, 50, 1)
        assertNull(label(151))
        assertFalse(link.accept(token, 12, lights(light()), 160))
        assertTrue(link.accept(token, 12, lights(light("120.008")), 170))
        link.accept(token, 1, JSONObject().put("highlightPathID", 102), 180)
        assertNull(label(181))
        assertFalse(link.accept(token, 12, lights(light("120.008")), 182))
        link.accept(token, 100, null, 190)
        assertNull(label(190))
        val next = link.begin()
        assertNotEquals(token, next)
        assertFalse(link.accept(token, 12, lights(light()), 3000))
        assertNull(label(3000))
    }

    @Test fun carWithRequiresTheSameJunctionNotJustContinuityOfTripTotals() {
        start()
        link.accept(token, 12, lights(light()), 140)
        val car = CarWithHudTrip()
        val turn = NavigationCue("左转 新路", 1, 50, nextRoad = "新路", routeGeneration = 42)
        val route = link.clusterRoute(150, forHud = true)
        val joined = route.cue!!.copy(routeGeneration = route.routeGeneration)
        fun enrich(cue: NavigationCue, at: Long) = car.enrich(cue, at, 90, joined, 100, 150, 1, true)
        assertEquals("红灯23秒", enrich(turn, 110).hudSignal?.text)
        val continuity = enrich(turn.copy(nextRoad = "不同路口"), 145)
        assertNotNull(continuity.remainingDistanceMeters)
        assertNull(continuity.hudSignal)
    }
}
