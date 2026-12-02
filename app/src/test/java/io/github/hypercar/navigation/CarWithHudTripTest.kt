package io.github.hypercar.navigation

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CarWithHudTripTest {
    private val source = NavigationCue("右转 测试路", 2, 23, nextRoad = "测试路", sourceName = "CarWith", routeGeneration = 10)
    private val link = source.copy(sourceName = "高德地图", routeGeneration = 20,
        estimatedArrivalEpochSeconds = 2_000_000, remainingDistanceMeters = 3200, remainingTimeSeconds = 500)

    @Test fun matchesOnlyFreshSameTurnAndCopiesActualTripWithoutChangingCarWithIdentity() {
        val join = CarWithHudTrip()
        val result = join.enrich(source, 1000, 1000, link, 1100, 1100)
        assertEquals(3200L, result.remainingDistanceMeters)
        assertEquals(2_000_000L, result.estimatedArrivalEpochSeconds)
        assertEquals(500L, result.remainingTimeSeconds)
        assertEquals(23L, result.distanceMeters)
        assertEquals("CarWith", result.sourceName)
        assertEquals(10L, result.routeGeneration)
    }

    @Test fun liveCarWithRefreshMayFollowTheLinkSampleWithinTheSameRouteWindow() {
        assertEquals(3200L, CarWithHudTrip().enrich(source, 1200, 1000, link, 1100, 1200).remainingDistanceMeters)
    }

    @Test fun stoppedAtJunctionAndStaggeredMovingSamplesCanEstablishTrip() {
        val join = CarWithHudTrip()
        val stopped = source.copy(distanceMeters = 0)
        val near = link.copy(distanceMeters = 7)
        assertEquals(3200L, join.enrich(stopped, 1000, 1000, near, 1400, 1400).remainingDistanceMeters)
        assertEquals(3200L, join.enrich(stopped, 1000, 1000, near, 8500, 8500).remainingDistanceMeters)
        val moving = source.copy(distanceMeters = 516)
        val advanced = link.copy(distanceMeters = 507)
        assertEquals(3200L, join.enrich(moving, 9000, 1000, advanced, 9600, 9600).remainingDistanceMeters)
        assertEquals(3200L, join.enrich(moving, 9000, 1000, advanced, 15200, 15200).remainingDistanceMeters)
        assertEquals(moving, join.enrich(moving, 9000, 1000, advanced.copy(distanceMeters = 506), 15210, 15210))
        assertEquals(moving, join.enrich(moving, 16000, 1000, advanced, 16000, 16000))
        assertEquals(moving, join.enrich(moving, 17000, 1000, advanced.copy(distanceMeters = 450), 18000, 18000))
        assertEquals(stopped, join.enrich(stopped, 19000, 1000, near.copy(nextRoad = "另一路口"), 19400, 19400))
    }

    @Test fun aChangedLinkDistanceNeedsFreshCarWithEvidenceAtTheJunction() {
        val join = CarWithHudTrip()
        val stopped = source.copy(distanceMeters = 0)
        val near = link.copy(distanceMeters = 7)
        assertEquals(3200L, join.enrich(stopped, 1000, 1000, near, 1000, 1000).remainingDistanceMeters)
        assertEquals(3200L, join.enrich(stopped, 1000, 1000, near, 7000, 7000).remainingDistanceMeters)
        assertNull(join.enrich(stopped, 1000, 1000, near.copy(distanceMeters = 6), 7100, 7100).remainingDistanceMeters)
    }

    @Test fun sameRoadLinkJunctionChangeWaitsForNewCarWithGuidance() {
        val car = CarWithNavigationState()
        val carToken = car.begin()
        val amap = AmapLinkNavigationState { 2_000_000 }
        val linkToken = amap.begin()
        fun guidance(distance: Int, total: Int) = JSONObject().put("curManeuverID", 3)
            .put("nextRouteName", "测试路").put("segmentRemainDist", distance)
            .put("routeRemainDist", total).put("routeRemainTime", 20)
        car.update(carToken, source.copy(distanceMeters = 0), 1000)
        amap.accept(linkToken, 4, guidance(0, 60), 1100)
        assertEquals(60L, car.snapshot(1100, amap.clusterRoute(1100))?.remainingDistanceMeters)

        // Source callbacks can land in the same elapsedRealtime millisecond.
        car.update(carToken, source.copy(distanceMeters = 0), 1200)
        assertEquals(60L, car.snapshot(1200, amap.clusterRoute(1200))?.remainingDistanceMeters)
        amap.accept(linkToken, 4, guidance(9, 50), 1200)
        assertNull(car.snapshot(1200, amap.clusterRoute(1200))?.remainingDistanceMeters)
        amap.accept(linkToken, 4, guidance(9, 50), 1300)
        assertNull(car.snapshot(1300, amap.clusterRoute(1300))?.remainingDistanceMeters)
        car.update(carToken, source.copy(distanceMeters = 9), 1400)
        assertEquals(50L, car.snapshot(1400, amap.clusterRoute(1400))?.remainingDistanceMeters)
    }

    @Test fun rejectsOldSamplesSimilarRoadsWrongTurnsAndDifferentJunctionDistances() {
        for (other in listOf(link.copy(nextRoad = "测试路辅路"), link.copy(nextRoad = ""),
            link.copy(maneuver = 1), link.copy(distanceMeters = 29), link.copy(remainingDistanceMeters = null),
            link.copy(estimatedArrivalEpochSeconds = null), link.copy(remainingDistanceMeters = 10))) {
            assertEquals(source, CarWithHudTrip().enrich(source, 1000, 1000, other, 1100, 1100))
        }
        assertEquals(source, CarWithHudTrip().enrich(source, 1000, 1000, link, 999, 1100))
        assertEquals(source, CarWithHudTrip().enrich(source, 1000, 1000, link, 1100, 6101))
    }

    @Test fun stationaryMatchedRouteCanFollowFreshLinkButMismatchRevokesItsAssociation() {
        val join = CarWithHudTrip()
        join.enrich(source, 1000, 1000, link, 1100, 1100)
        assertEquals(3100L, join.enrich(source, 1000, 1000,
            link.copy(remainingDistanceMeters = 3100), 20000, 20000).remainingDistanceMeters)
        assertEquals(source, join.enrich(source, 1000, 1000, link.copy(nextRoad = "其它路"), 20001, 20001))
        assertEquals(source, join.enrich(source, 1000, 1000, link, 20002, 20002))
    }

    @Test fun replacingEitherRouteOrLosingLinkCannotReuseThePreviousMatch() {
        val join = CarWithHudTrip()
        join.enrich(source, 1000, 1000, link, 1100, 1100)
        val replacement = source.copy(routeGeneration = 11)
        assertEquals(replacement, join.enrich(replacement, 2000, 2000, link, 1100, 2000))
        assertEquals(3200L, join.enrich(replacement, 2000, 2000, link.copy(routeGeneration = 21), 2100, 2100).remainingDistanceMeters)
        assertEquals(replacement, join.enrich(replacement, 2000, 2000, null, null, 2200))
        assertEquals(replacement, join.enrich(replacement, 2000, 2000, link.copy(routeGeneration = 22), 20000, 20000))
        join.clear()
        assertEquals(source, join.enrich(source, 1000, 1000, link, 20000, 20000))
    }

    @Test fun newLinkBindingWithSameRouteNumberNeedsNewCarWithEvidence() {
        val join = CarWithHudTrip()
        assertEquals(3200L, join.enrich(source, 1000, 1000, link, 1100, 1100, 1000).remainingDistanceMeters)
        assertEquals(source, join.enrich(source, 1000, 1000, link, 20000, 20000, 20000))
    }

    @Test fun stateCannotEnrichAReplacementRouteFromThePreviouslyMatchedLinkSnapshot() {
        val state = CarWithNavigationState()
        val token = state.begin()
        state.update(token, source.copy(routeGeneration = null), 1000, startsRoute = true)
        val observation = ClusterRouteObservation(link, startedAt = 1100, endedAt = null,
            guidanceAt = 1100, routeGeneration = 20)
        assertEquals(3200L, state.snapshot(1100, observation)?.remainingDistanceMeters)
        state.update(token, CarWithCueMapper.map(3, null, null, ""), 1200)
        assertNull(state.snapshot(1200, observation))
        state.update(token, source.copy(routeGeneration = null), 1300, startsRoute = true)
        assertNull(state.snapshot(1300, observation)?.remainingDistanceMeters)
        state.clear()
        assertNull(state.snapshot(1400, observation))
    }
}
