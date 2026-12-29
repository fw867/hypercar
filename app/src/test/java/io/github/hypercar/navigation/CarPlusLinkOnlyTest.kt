package io.github.hypercar.navigation

import io.github.hypercar.carui.MapProvider
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CarPlusLinkOnlyTest {
    private val car = CarWithNavigationState()
    private val token = car.begin(now = 500)
    private val amap = AmapLinkNavigationState { 2_000_000L }
    private val binding = amap.begin()
    private val right = JSONObject().put("curManeuverID", 3).put("nextRouteName", "测试路")
        .put("segmentRemainDist", 286).put("routeRemainDist", 3200).put("routeRemainTime", 500)
        .put("pathID", 1).put("curSegIdx", 2)
    private val lanes = JSONObject("""{"laneCount":2,"backLane":[3,3],"frontLane":[255,3]}""")

    private fun link(now: Long) = amap.carPlusTrip(now, forHud = true)
    private fun hud(now: Long, sample: CarPlusLinkTrip? = link(now)) =
        car.carPlusSnapshot(now, sample, allowRouteContinuity = true, fallbackForHud = true)

    @Test fun onlyCarPlusHudSeesLinkAndBothConsumersAgreeOnTheRoute() {
        assertTrue(amap.accept(binding, 4, right, 1000, carPlus = true))
        val owner = car.ownedRouteGeneration(1001, link(1001))
        assertNotNull(owner)
        assertEquals(owner, hud(1002)?.routeGeneration)
        assertFalse(hud(1002)!!.usesMatchedTrip)
        assertTrue(hud(1002)!!.lanes.isEmpty())
        assertTrue(amap.accept(binding, 14, lanes, 1100, carPlus = true))
        assertEquals(owner, hud(1101)?.routeGeneration)
        assertEquals(listOf(false, true), hud(1101)!!.lanes.map { it.recommended })
        assertNull(car.carPlusSnapshot(1101, link(1101), true))
        assertNull(car.systemHudSnapshot(1101, link(1101)))
        assertNull(car.snapshot(1101))
        assertNull(car.ownedRouteGeneration(1101))
    }

    @Test fun verifiedBaiduRetiresLinkGuidanceAndSwitchingBackRequiresANewTrip() {
        amap.accept(binding, 4, right, 1000, carPlus = true)
        amap.accept(binding, 14, lanes, 1001, carPlus = true)
        val previous = hud(1002)!!.routeGeneration
        // The first verified map can arrive after the first HUD poll.
        assertFalse(car.observeMap(MapProvider.BAIDU.packageName, 1100))
        assertNull(hud(1101))
        assertNull(car.ownedRouteGeneration(1101, link(1101)))
        assertTrue(car.observeMap(MapProvider.AMAP.packageName, 1200))
        assertNull(hud(1201))
        val next = amap.begin()
        assertTrue(amap.accept(next, 4, right, 1300, carPlus = true))
        val current = hud(1301)!!
        assertNotEquals(previous, current.routeGeneration)
        assertTrue(current.lanes.isEmpty())
        assertTrue(car.observeMap(MapProvider.BAIDU.packageName, 1400))
        assertNull(hud(1401))
        assertNull(car.ownedRouteGeneration(1401, link(1401)))
    }

    @Test fun firstAttachAndReattachRequireFreshGuidanceAndFreshLanes() {
        assertFalse(car.reset(token, now = 800))
        amap.accept(binding, 4, right, 1000, carPlus = true)
        amap.accept(binding, 14, lanes, 1001, carPlus = true)
        val previous = hud(1010)!!
        assertEquals(2, previous.lanes.size)
        assertTrue(car.reset(token, now = 1100))
        assertNull(hud(1101))
        assertNull(car.ownedRouteGeneration(1101, link(1101)))
        amap.accept(binding, 4, right, 1200, carPlus = true)
        val current = hud(1201)!!
        assertNotEquals(previous.routeGeneration, current.routeGeneration)
        assertTrue(current.lanes.isEmpty())
        amap.accept(binding, 14, lanes, 1300, carPlus = true)
        assertEquals(2, hud(1301)!!.lanes.size)
    }

    @Test fun nativeTurnTakesPriorityAndCancellationCannotReopenTheLinkRoute() {
        amap.accept(binding, 4, right, 1000, carPlus = true)
        amap.accept(binding, 14, lanes, 1001, carPlus = true)
        val oldRoute = hud(1100)!!.routeGeneration
        val left = CarWithCueMapper.map(1, 7, 125, "另一条路")!!
        assertTrue(car.update(token, left, 1200, startsRoute = true))
        val native = hud(1201)!!
        assertTrue(native.usesMatchedTrip)
        assertNotEquals(oldRoute, native.routeGeneration)
        assertEquals(left.maneuver, native.maneuver)
        assertTrue(native.lanes.isEmpty())
        assertEquals(native.routeGeneration, car.ownedRouteGeneration(1201, link(1201)))
        car.update(token, null, 1300)
        assertEquals(native.routeGeneration, hud(1301)?.routeGeneration)
        car.update(token, CarWithCueMapper.map(3, null, null, ""), 1400)
        car.reset(token, now = 1450)
        amap.accept(binding, 4, right, 1500, carPlus = true)
        assertNull(hud(1501))
        assertNull(car.ownedRouteGeneration(1501, link(1501)))
    }

    @Test fun expiredReplayYieldsToFreshLinkUnlessLiveCarPlusHasTakenOver() {
        val cached = CarWithCueMapper.map(2, 7, 35, "缓存路口")!!
        assertTrue(car.update(token, cached, 89_000, replaySampledAt = 1_000))
        assertTrue(amap.accept(binding, 4, right, 90_500, carPlus = true))
        val old = hud(91_000)!!
        assertEquals(cached.maneuver, old.maneuver)
        assertEquals(old.routeGeneration, car.ownedRouteGeneration(91_000, link(91_000)))
        val fresh = hud(91_001)!!
        assertFalse(fresh.usesMatchedTrip)
        assertNotEquals(old.routeGeneration, fresh.routeGeneration)
        assertEquals(fresh.routeGeneration, car.ownedRouteGeneration(91_001, link(91_001)))
        assertTrue(car.update(token, cached, 91_002))
        assertTrue(hud(91_003)!!.usesMatchedTrip)
    }

    @Test fun firstNativeStopBlocksLaterLinkSamplesUntilANewConnection() {
        assertTrue(car.update(token, CarWithCueMapper.map(3, null, null, ""), 800))
        assertTrue(amap.accept(binding, 4, right, 1000, carPlus = true))
        assertNull(hud(1001))
        assertNull(car.ownedRouteGeneration(1001, link(1001)))
        val currentToken = car.begin(now = 1100)
        assertFalse(car.reset(token, now = 1101))
        assertFalse(car.reset(currentToken, now = 1102))
        assertTrue(amap.accept(binding, 4, right, 1200, carPlus = true))
        assertNotNull(hud(1201))
    }

    @Test fun refreshedTurnCannotKeepAnOldLaneBarAlive() {
        amap.accept(binding, 4, right, 1000, carPlus = true)
        amap.accept(binding, 14, lanes, 1100, carPlus = true)
        val route = hud(1101)!!.routeGeneration
        assertTrue(amap.accept(binding, 4, right.put("segmentRemainDist", 200), 10_000, carPlus = true))
        val turn = hud(16_101)!!
        assertEquals(route, turn.routeGeneration)
        assertEquals(200L, turn.distanceMeters)
        assertTrue(turn.lanes.isEmpty())
    }

    @Test fun staleAndPartialTurnsCannotBeExtendedByLanePackets() {
        amap.accept(binding, 4, right, 1000, carPlus = true)
        val sample = link(1000)!!
        for (bad in listOf(sample.cue.copy(maneuver = null), sample.cue.copy(estimatedArrivalEpochSeconds = null),
                sample.cue.copy(remainingDistanceMeters = 100), sample.cue.copy(distanceMeters = null))) {
            assertNull(hud(1000, sample.copy(cue = bad)))
        }
        amap.accept(binding, 14, lanes, 15_900, carPlus = true)
        assertNotNull(hud(16_000))
        assertNull(hud(16_001))
        assertNull(car.ownedRouteGeneration(16_001, sample))
        assertNull(hud(16_001, sample))
    }

    @Test fun turningAndReroutingWithdrawThePreviousLanesAndRejectLateSnapshots() {
        amap.accept(binding, 4, right, 1000, carPlus = true)
        amap.accept(binding, 14, lanes, 1001, carPlus = true)
        val old = link(1002)!!
        val owner = hud(1002)!!.routeGeneration
        amap.accept(binding, 5, JSONObject().put("maneuverID", 2), 1200, carPlus = true)
        assertNull(hud(1201))
        amap.accept(binding, 1, JSONObject().put("highlightPathID", 2), 1300, carPlus = true)
        assertNull(hud(1301))
        assertTrue(amap.accept(binding, 4, right.put("pathID", 2), 1400, carPlus = true))
        val changed = hud(1401)!!
        assertNotEquals(owner, changed.routeGeneration)
        assertTrue(changed.lanes.isEmpty())
        assertNull(hud(1402, old))
        assertEquals(changed.routeGeneration, car.ownedRouteGeneration(1403, link(1403)))
    }

    @Test fun rebindArrivalAndTransportResetRetireTheOldOwner() {
        amap.accept(binding, 4, right, 1000, carPlus = true)
        val initial = hud(1001)!!.routeGeneration
        val next = amap.begin()
        assertNull(hud(1100))
        assertFalse(amap.accept(binding, 14, lanes, 1101, carPlus = true))
        amap.accept(next, 4, right, 1200, carPlus = true)
        val current = link(1201)!!
        assertNotEquals(initial, hud(1201)!!.routeGeneration)
        amap.accept(next, 200, JSONObject().put("isArrived", true), 1300, carPlus = true)
        assertNull(hud(1301))
        assertNull(car.ownedRouteGeneration(1301, link(1301)))
        car.reset(token)
        assertNull(hud(1400, current))
        car.begin(now = 1500)
        assertNull(hud(1501, current))
        car.clear()
        assertNull(hud(1502, current))
    }
}
