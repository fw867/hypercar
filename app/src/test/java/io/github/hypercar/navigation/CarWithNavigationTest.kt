package io.github.hypercar.navigation

import io.github.hypercar.carui.MapProvider
import org.junit.Assert.*
import org.junit.Test

class CarWithNavigationTest {
    @Test fun linkRetryNeedsAFreshLiveTurnOnTheSameRouteAndMap() {
        val state = CarWithNavigationState()
        val token = state.begin()
        val cue = requireNotNull(CarWithCueMapper.map(2, 2, 33, "测试路"))
        assertTrue(state.update(token, cue, 10, replaySampledAt = 9))
        assertNull(state.linkRetryCandidate(10))
        assertTrue(state.update(token, cue.copy(distanceMeters = 0), 11))
        assertNull(state.linkRetryCandidate(11))
        assertTrue(state.update(token, cue, 12))
        val first = requireNotNull(state.linkRetryCandidate(12))
        assertTrue(state.update(token, cue.copy(distanceMeters = 20), 13))
        assertEquals(first, state.linkRetryCandidate(13))
        assertFalse(state.claimLinkRetry(token + 1, first, 13))
        assertTrue(state.claimLinkRetry(token, first, 13))
        assertNull(state.linkRetryCandidate(13))
        assertTrue(state.linkRetryCurrent(first, 13))
        assertFalse(state.linkRetryCurrent(first, 5014))
        assertTrue(state.update(token, cue, 6010, startsRoute = true))
        assertFalse(state.linkRetryCurrent(first, 6010))
        val second = requireNotNull(state.linkRetryCandidate(6010))
        state.observeMap(MapProvider.BAIDU.packageName, 6011)
        assertFalse(state.linkRetryCurrent(second, 6011))
        assertFalse(state.claimLinkRetry(token, second, 6011))
        assertNull(state.linkRetryCandidate(6011))
        state.begin()
        assertFalse(state.linkRetryCurrent(second, 6012))
    }

    @Test fun lastStartupBindFailureRechecksPendingTurnWithoutSpendingAStaleClaim() {
        val route = CarWithNavigationState()
        val reader = LinkBindingState()
        val token = route.begin()
        val cue = requireNotNull(CarWithCueMapper.map(2, 2, 33, "测试路"))
        repeat(7) { reader.invalidate(reader.begin()!!) }
        val last = reader.begin()!!
        assertTrue(route.update(token, cue, 1))
        val first = requireNotNull(route.linkRetryCandidate(1))
        assertFalse(reader.offerGuidance { route.claimLinkRetry(token, first, 5002) })
        assertNull(reader.beginForGuidance())
        reader.invalidate(last)
        assertNull(reader.beginForGuidance())
        assertTrue(route.update(token, cue, 5003))
        assertEquals(first, route.linkRetryCandidate(5003))
        assertTrue(reader.offerGuidance { route.claimLinkRetry(token, first, 5003) })
        assertNotNull(reader.beginForGuidance())
        assertNull(route.linkRetryCandidate(5003))
    }

    @Test fun verifiedAppChangeRetiresOldTurnButNotLayoutOrFirstDiscovery() {
        val state = CarWithNavigationState()
        val token = state.begin()
        val cue = requireNotNull(CarWithCueMapper.map(2, 7, 100, "建设路"))
        assertTrue(state.update(token, cue, 10))
        val original = state.liveGatewayTurn(10)!!
        assertFalse(state.observeMap("amap", 11))
        val before = state.mapRevision
        assertFalse(state.observeMap("amap", 12))
        assertEquals(original, state.liveGatewayTurn(13))
        assertTrue(state.observeMap("baidu", 14))
        assertNull(state.liveGatewayTurn(15))
        assertFalse(state.update(token, cue, 16, expectedMap = before))
        assertFalse(state.update(token, cue, 17, replaySampledAt = 13))
        assertTrue(state.update(token, cue, 18))
        assertNotEquals(original.routeGeneration, state.liveGatewayTurn(19)!!.routeGeneration)
        assertTrue(state.observeMap("amap", 20))
        assertNull(state.liveGatewayTurn(21))
    }

    @Test fun nonPhoneAmapWindowsBlockLinkForBothHudAndClusterEvenAfterAnEarlyMatch() {
        val turn = requireNotNull(CarWithCueMapper.map(2, 7, 100, "road"))
        val link = turn.copy(routeGeneration = 42, remainingDistanceMeters = 4300, estimatedArrivalEpochSeconds = 1780)
        val observation = ClusterRouteObservation(link, 10, null, guidanceAt = 11, routeGeneration = 42)
        val system = CarPlusLinkTrip(link, 42, 10, 11, null, null)
        for (pkg in listOf(MapProvider.BAIDU.packageName, MapProvider.AMAP_AUTO.packageName, "unknown.maps")) {
            val state = CarWithNavigationState()
            val token = state.begin()
            assertTrue(state.update(token, turn, 10))
            val raw = state.liveGatewayTurn(11)
            assertEquals(4300L, state.snapshot(11, observation)?.remainingDistanceMeters)
            assertFalse(state.observeMap(pkg, 12))
            assertFalse(state.allowsAmapLink())
            assertEquals(raw, state.systemHudSnapshot(13, system))
            assertEquals(raw, state.snapshot(13, observation))
            assertEquals(raw, state.gatewaySnapshot(13))
            assertTrue(state.observeMap(MapProvider.AMAP.packageName, 14))
            assertTrue(state.allowsAmapLink())
            assertNull(state.gatewaySnapshot(15))
            state.observeMap(pkg, 16)
            state.reset(token)
            assertTrue(state.allowsAmapLink())
        }
    }

    @Test fun lateResetCannotInvalidateTheNextEnginesInstrumentBinding() {
        val state = CarWithNavigationState()
        val old = state.begin()
        assertTrue(state.accepts(old))
        val current = state.begin()
        var cleared = 0
        assertFalse(state.reset(old) { cleared++ })
        assertEquals(0, cleared)
        // A reset also retires a cruise map when there was no active guidance.
        assertFalse(state.reset(current) { cleared++ })
        assertEquals(1, cleared)
    }

    @Test fun replayKeepsItsOriginalDeadlineWhileLiveGuidanceRemainsEventDriven() {
        val state = CarWithNavigationState()
        val cue = CarWithCueMapper.map(2, 7, 35, "测试路")!!
        val token = state.begin()
        assertTrue(state.update(token, cue, 89_000, replaySampledAt = 1_000))
        assertNull(state.liveGatewayTurn(89_000))
        assertNotNull(state.snapshot(91_000))
        assertNull(state.snapshot(91_001))
        assertNull(state.ownedRouteGeneration(91_001))
        val replacement = state.begin()
        assertFalse(state.update(replacement, cue, 91_001, replaySampledAt = 1_000))
        assertNull(state.snapshot(91_001))
        assertTrue(state.update(replacement, cue, 91_001))
        assertNotNull(state.liveGatewayTurn(91_001))
        assertNotNull(state.snapshot(601_000))
    }
    @Test fun identicalGuidanceAfterStopCannotReuseThePreviousRoute() {
        val state = CarWithNavigationState()
        val token = state.begin()
        val arrow = CarWithCueMapper.map(2, 7, 35, "测试路")!!
        state.update(token, arrow, 1_000)
        val before = state.snapshot(1_000)
        state.update(token, CarWithCueMapper.map(3, null, null, ""), 1_001)
        state.update(token, arrow, 1_002)
        val after = state.snapshot(1_002)
        assertNotEquals(before, after)
        state.update(token, arrow, 1_003)
        assertEquals(after, state.snapshot(1_003))
    }

    @Test fun lossOfOneGuidanceSampleKeepsTheLastArrowAndTheRoute() {
        val state = CarWithNavigationState()
        val token = state.begin()
        val arrow = CarWithCueMapper.map(2, 7, 35, "测试路")!!
        assertTrue(state.update(token, arrow, 1_000))
        val route = state.snapshot(1_000)?.routeGeneration
        assertNotNull(route)
        assertTrue(state.update(token, null, 1_001))
        assertEquals(arrow.copy(routeGeneration = route), state.snapshot(1_001))
        assertEquals(route, state.ownedRouteGeneration(1_001))
        assertTrue(state.update(token, arrow, 1_002))
        assertEquals(route, state.snapshot(1_002)?.routeGeneration)
    }

    @Test fun missingGuidanceDoesNotEndTheRouteAndAResetEndsItImmediately() {
        val state = CarWithNavigationState()
        val token = state.begin()
        val arrow = CarWithCueMapper.map(2, 7, 35, "测试路")!!
        state.update(token, arrow, 1_000)
        val route = state.ownedRouteGeneration(1_000)
        state.update(token, null, 2_000)
        state.update(token, null, 46_999)
        assertEquals(route, state.ownedRouteGeneration(47_001))
        assertEquals(arrow.copy(routeGeneration = route), state.snapshot(47_001))
        state.update(token, arrow, 48_000)
        assertEquals(route, state.ownedRouteGeneration(48_000))
        state.update(token, null, 48_001)
        state.reset(token)
        assertNull(state.ownedRouteGeneration(48_002))
        assertNull(state.snapshot(48_002))
    }

    @Test fun carLifeTurnIsTranslatedAndRoadAndMetersArePreserved() {
        val cue = CarWithCueMapper.map(2, 5, 35, "测试路")!!
        assertEquals(4, cue.maneuver) // CarLife 5 is U-turn; CP 5 is follow-road.
        assertEquals(35L, cue.distanceMeters)
        assertEquals("测试路", cue.nextRoad)
        assertEquals("CarWith", cue.sourceName) // protocol doesn't identify which map app
        assertEquals(1, CarWithCueMapper.map(1, 7, 100, "")!!.maneuver)
        assertEquals(2, CarWithCueMapper.map(2, 3, 100, "")!!.maneuver)
    }
    @Test fun cancellationIsNotArrivalAndUnknownTurnsDoNotInventArrows() {
        val stop = CarWithCueMapper.map(3, null, null, "")!!
        assertEquals(0, stop.state); assertNull(stop.maneuver)
        assertNull(CarWithCueMapper.map(2, 99, 50, "路名")!!.maneuver)
        assertNull(CarWithCueMapper.map(2, null, 50, "路名"))
    }
    @Test fun rejectsBadActionsDistancesAndOversizedRoad() {
        assertNull(CarWithCueMapper.map(4, 7, 5, ""))
        assertNull(CarWithCueMapper.map(2, 7, -1, ""))
        assertNull(CarWithCueMapper.map(2, 7, Long.MAX_VALUE, ""))
        assertNull(CarWithCueMapper.map(2, 999, 5, ""))
        assertNull(CarWithCueMapper.map(2, 7, 5, "路".repeat(200)))
    }
    @Test fun nativeRetriesRejectLateCallbacksAndResetClearsTheArrow() {
        val state = CarWithNavigationState()
        val cue = CarWithCueMapper.map(2, 5, 35, "测试路")!!
        val old = state.begin(); assertTrue(state.update(old, cue, 1000))
        val fresh = state.begin(); assertNull(state.snapshot(1000))
        assertFalse(state.update(old, cue, 1001))
        assertTrue(state.update(fresh, cue, 1001))
        assertEquals(cue, state.snapshot(1001)?.copy(routeGeneration = null))
        assertTrue(state.update(fresh, null, 1002)); assertEquals(cue, state.snapshot(1002)?.copy(routeGeneration = null))
        assertTrue(state.update(fresh, cue, 1003))
        state.clear(); assertFalse(state.update(fresh, cue, 1004))
    }
    @Test fun unchangedStructuredCueSurvivesAStoplightAndExplicitStopClearsIt() {
        val s = CarWithNavigationState(); val token = s.begin()
        val cue = CarWithCueMapper.map(2, 5, 35, "测试路")!!
        s.update(token, cue, 1000); assertEquals(cue, s.snapshot(601_000)?.copy(routeGeneration = null))
        s.update(token, cue, 100_000)
        s.update(token, CarWithCueMapper.map(3, null, null, ""), 100_001)
        assertNull(s.snapshot(100_001))
    }
}
