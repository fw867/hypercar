package io.github.hypercar.navigation

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CarWithHudTripTest {
    private val lanes = listOf(NavigationLane(0, false), NavigationLane(1, true, 1))
    private val laneEvent get() = JSONObject("""{"laneCount":2,"backLane":[0,1],"frontLane":[255,1]}""")

    @Test fun carPlusCanRecoverOnSameLiveLinkAfterTransportResetButNotFromReplay() {
        val car = CarWithNavigationState()
        val token = car.begin()
        val trip = CarPlusLinkTrip(link.copy(lanes = lanes), 1, 1100, 1100, 1100, null)
        car.update(token, source, 1000)
        assertEquals(lanes, car.carPlusSnapshot(1100, trip, true)!!.lanes)
        assertTrue(car.reset(token))
        car.update(token, source, 1200, replaySampledAt = 1050)
        assertNull(car.carPlusSnapshot(1300, trip.copy(guidanceAt = 1300), true)?.remainingDistanceMeters)
        car.update(token, source, 1400)
        assertNull(car.carPlusSnapshot(1400, trip, true)?.remainingDistanceMeters)
        val wrong = trip.copy(guidanceAt = 1450, cue = link.copy(nextRoad = "辅路"))
        assertNull(car.carPlusSnapshot(1450, wrong, true)?.remainingDistanceMeters)
        val live = car.carPlusSnapshot(1500, trip.copy(guidanceAt = 1500), true)!!
        assertEquals(3200L, live.remainingDistanceMeters)
        assertTrue(live.lanes.isEmpty())
        assertEquals(lanes, car.carPlusSnapshot(1550, trip.copy(guidanceAt = 1500, lanesAt = 1550), true)!!.lanes)
        for (i in 1..45) {
            val now = 1500 + i * 1000L
            car.update(token, source, now)
            assertEquals(3200L, car.carPlusSnapshot(now, trip.copy(guidanceAt = now), true)?.remainingDistanceMeters)
        }
    }

    @Test fun partialPathChangeBetweenPollsCannotUseBmwContinuity() {
        val car = CarWithNavigationState()
        val token = car.begin()
        val amap = AmapLinkNavigationState { 2_000_000 }
        val binding = amap.begin()
        car.update(token, source.copy(distanceMeters = 723), 1000)
        amap.accept(binding, 4, linkTurn(3), 1100)
        val old = amap.carPlusTrip(1100)!!
        assertEquals(3200L, car.carPlusSnapshot(1100, old, true)?.remainingDistanceMeters)
        val reroute = linkTurn(3, "新路", 100, 2).put("routeRemainDist", 2650)
        assertTrue(amap.accept(binding, 4, JSONObject(reroute.toString()).apply { remove("segmentRemainDist") }, 1200))
        assertNull(amap.carPlusTrip(1200))
        assertTrue(amap.accept(binding, 4, reroute, 1250))
        val fresh = amap.carPlusTrip(1300)!!
        assertTrue(fresh.epoch > old.epoch)
        assertNull(car.carPlusSnapshot(1300, fresh, true)?.remainingDistanceMeters)
        car.update(token, source.copy(distanceMeters = 100, nextRoad = "新路"), 1400)
        assertEquals(2650L, car.carPlusSnapshot(1400, fresh, true)?.remainingDistanceMeters)
    }

    @Test fun carPlusReplacementBeforeFirstPollRetiresEvenAnUnseenMatchingTrip() {
        val car = CarWithNavigationState()
        val token = car.begin()
        car.update(token, source, 1000, startsRoute = true)
        val old = CarPlusLinkTrip(link.copy(lanes = lanes), 1, 1100, 1100, 1100, null)
        car.update(token, source, 1400, startsRoute = true)
        assertNull(car.carPlusSnapshot(1500, old, true)?.remainingDistanceMeters)
        assertNull(car.carPlusSnapshot(1600, old.copy(guidanceAt = 1600), true)?.remainingDistanceMeters)
        val fresh = old.copy(epoch = 2, startedAt = 1700, guidanceAt = 1700, lanesAt = 1700)
        assertEquals(lanes, car.carPlusSnapshot(1700, fresh, true)!!.lanes)
    }

    @Test fun carPlusIncludesEarlyLanesOnlyFromTheMatchedJunction() {
        val car = CarWithNavigationState()
        val token = car.begin()
        val amap = AmapLinkNavigationState { 2_000_000 }
        val binding = amap.begin()
        amap.accept(binding, 4, linkTurn(), 1000)
        amap.accept(binding, 14, laneEvent, 1100)
        car.update(token, source.copy(distanceMeters = 723), 1376, startsRoute = true)
        val trip = amap.carPlusTrip(1400)!!
        assertEquals(lanes, car.carPlusSnapshot(1400, trip, true)!!.lanes)
        assertTrue(car.carPlusSnapshot(1400, trip.copy(lanesAt = 999), true)!!.lanes.isEmpty())
        amap.accept(binding, 4, linkTurn(road = "新路"), 1450)
        assertTrue(car.carPlusSnapshot(1450, amap.carPlusTrip(1450), true)!!.lanes.isEmpty())
    }
    private fun linkTurn(icon: Int = 999, road: String = "测试路", meters: Int = 723, path: Int = 1) =
        JSONObject().put("curManeuverID", icon).put("nextRouteName", road)
            .put("segmentRemainDist", meters).put("routeRemainDist", 3200).put("routeRemainTime", 500)
            .put("pathID", path).put("curSegIdx", 2)

    @Test fun carPlusJoinsUnknownLinkIconAndLanesWithoutPromotingItToAnInstrumentTurn() {
        val car = CarWithNavigationState()
        val token = car.begin()
        val amap = AmapLinkNavigationState { 2_000_000 }
        val binding = amap.begin()
        val turn = source.copy(distanceMeters = 723)
        amap.accept(binding, 4, linkTurn(), 1000)
        car.update(token, turn, 1376)
        val laneEvent = JSONObject("""{"laneCount":2,"backLane":[0,1],"frontLane":[255,1]}""")
        assertTrue(amap.accept(binding, 14, laneEvent, 1400))
        assertNull(amap.clusterRoute(1400).guidanceAt)
        assertNull(car.snapshot(1400, amap.clusterRoute(1400), true)?.remainingDistanceMeters)
        val joined = car.carPlusSnapshot(1400, amap.carPlusTrip(1400), true)!!
        assertEquals(3200L, joined.remainingDistanceMeters)
        assertEquals(2500L, joined.estimatedArrivalEpochSeconds)
        assertEquals(2, joined.maneuver)
        assertEquals(lanes, joined.lanes)
        amap.accept(binding, 14, JSONObject().put("laneCount", 0), 1500)
        assertTrue(car.carPlusSnapshot(1500, amap.carPlusTrip(1500), true)!!.lanes.isEmpty())
        amap.accept(binding, 14, laneEvent, 6500)
        assertNull(car.carPlusSnapshot(6500, amap.carPlusTrip(6500), true)?.remainingDistanceMeters)
    }

    @Test fun carPlusRequiresCurrentJunctionEvidenceAcrossRerouteRebindAndStop() {
        val car = CarWithNavigationState()
        val token = car.begin()
        val amap = AmapLinkNavigationState { 2_000_000 }
        val binding = amap.begin()
        val turn = source.copy(distanceMeters = 723)
        fun sample(at: Long) = car.carPlusSnapshot(at, amap.carPlusTrip(at), true)!!
        car.update(token, turn, 1000)
        for (invalid in listOf(linkTurn(2), linkTurn(road = ""), linkTurn(road = "辅路"),
            linkTurn(meters = 703), linkTurn().put("routeRemainTime", 0))) {
            amap.accept(binding, 4, invalid, 1100)
            assertNull(sample(1100).remainingDistanceMeters)
        }
        amap.accept(binding, 4, linkTurn(3), 1200)
        car.update(token, turn, 1300)
        amap.accept(binding, 14, JSONObject("""{"laneCount":2,"backLane":[0,1],"frontLane":[255,1]}"""), 1350)
        assertEquals(lanes, sample(1350).lanes)
        val oldPath = amap.carPlusTrip(1350)
        amap.accept(binding, 4, linkTurn(3, path = 2), 1400)
        assertNull(sample(1400).remainingDistanceMeters)
        assertTrue(sample(1400).lanes.isEmpty())
        car.update(token, turn, 1500)
        assertEquals(3200L, sample(1500).remainingDistanceMeters)
        assertNull(car.carPlusSnapshot(1501, oldPath, true)?.remainingDistanceMeters)
        val rebound = amap.begin()
        amap.accept(rebound, 4, linkTurn(3, path = 2), 1600)
        assertNull(sample(1600).remainingDistanceMeters)
        car.update(token, turn, 1700)
        assertEquals(3200L, sample(1700).remainingDistanceMeters)
        car.update(token, source.copy(state = 0), 1800)
        car.update(token, turn, 1900, startsRoute = true)
        assertNull(sample(1900).remainingDistanceMeters)
        assertFalse(amap.accept(binding, 4, linkTurn(3), 1950))
        amap.accept(rebound, 4, linkTurn(3, path = 2), 2000)
        assertNull(sample(2000).remainingDistanceMeters)
        amap.accept(rebound, 4, linkTurn(3, path = 3), 2100)
        car.update(token, turn, 2200)
        assertEquals(3200L, sample(2200).remainingDistanceMeters)
    }

    @Test fun carPlusStopBeforeTheFirstHudPollStillRetiresLinkEvenWhenRoadAndDistanceRepeat() {
        val car = CarWithNavigationState()
        val token = car.begin()
        car.update(token, source, 1000)
        car.update(token, source.copy(state = 0), 1150)
        car.update(token, source, 1200)
        val stale = CarPlusLinkTrip(link.copy(lanes = lanes), 1, 1100, 1100, 1100, null)
        assertNull(car.carPlusSnapshot(1200, stale, true)?.remainingDistanceMeters)
        assertNull(car.carPlusSnapshot(1300, stale.copy(guidanceAt = 1300), true)?.remainingDistanceMeters)
        val fresh = stale.copy(epoch = 2, startedAt = 1350, guidanceAt = 1350, lanesAt = 1350)
        assertEquals(lanes, car.carPlusSnapshot(1350, fresh, true)!!.lanes)
    }

    @Test fun carPlusContinuityNeverCarriesLanesOrAPreviewAcrossJunctions() {
        val car = CarWithNavigationState()
        val token = car.begin()
        car.update(token, source, 1000)
        val trip = CarPlusLinkTrip(link.copy(lanes = lanes), 1, 1100, 1100, 1100, null)
        assertEquals(lanes, car.carPlusSnapshot(1100, trip, true)!!.lanes)
        val ahead = trip.copy(cue = link.copy(lanes = lanes, distanceMeters = 98, remainingDistanceMeters = 3000,
            upcomingManeuver = UpcomingNavigationManeuver(1, 6, 75, "环岛", 0)),
            guidanceAt = 1200, sameRoadJunctionChangedAt = 1200)
        val interim = car.carPlusSnapshot(1200, ahead, true)!!
        assertEquals(3000L, interim.remainingDistanceMeters)
        assertTrue(interim.lanes.isEmpty())
        assertNull(interim.upcomingManeuver)
    }

    private val source = NavigationCue("右转 测试路", 2, 23, nextRoad = "测试路", sourceName = "CarWith", routeGeneration = 10)
    private val link = source.copy(sourceName = "高德地图", routeGeneration = 20,
        estimatedArrivalEpochSeconds = 2_000_000, remainingDistanceMeters = 3200, remainingTimeSeconds = 500)

    @Test fun previewRequiresTheSameJunctionEvenWhenTripContinuityStillApplies() {
        val join = CarWithHudTrip()
        val preview = UpcomingNavigationManeuver(1, 6, 75, "环岛", 0)
        val previewLink = link.copy(upcomingManeuver = preview)
        assertEquals(preview, join.enrich(source, 1000, 1000, previewLink, 1100, 1100, 1000, true).upcomingManeuver)
        val advanced = previewLink.copy(maneuver = 1, remainingDistanceMeters = 3100)
        val continuous = join.enrich(source, 1000, 1000, advanced, 2000, 2000, 1000, true)
        assertEquals(3100L, continuous.remainingDistanceMeters)
        assertNull(continuous.upcomingManeuver)
    }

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

    @Test fun bmwRouteContinuityUsesFreshTotalsAcrossAsynchronousJunctionChanges() {
        val car = CarWithNavigationState()
        val token = car.begin()
        fun observation(cue: NavigationCue, at: Long, junctionAt: Long? = null) =
            ClusterRouteObservation(cue, startedAt = 1100, endedAt = null, guidanceAt = at,
                routeGeneration = 20, sameRoadJunctionChangedAt = junctionAt)
        car.update(token, source, 1000)
        assertEquals(3200L, car.snapshot(1100, observation(link, 1100), true)?.remainingDistanceMeters)

        val ahead = link.copy(distanceMeters = 85, remainingDistanceMeters = 3100,
            currentRoad = "下一路段", estimatedArrivalEpochSeconds = 2_000_010)
        val first = car.snapshot(2000, observation(ahead, 2000, 2000), true)!!
        assertEquals(23L, first.distanceMeters)
        assertEquals(3100L, first.remainingDistanceMeters)
        assertEquals(2_000_010L, first.estimatedArrivalEpochSeconds)
        assertEquals(source.currentRoad, first.currentRoad)

        car.update(token, source.copy(maneuver = 1, nextRoad = "新路口", distanceMeters = 51), 2100)
        val second = car.snapshot(24000, observation(ahead.copy(remainingDistanceMeters = 2800), 24000), true)!!
        assertEquals(1, second.maneuver)
        assertEquals(51L, second.distanceMeters)
        assertEquals(2800L, second.remainingDistanceMeters)
        assertNull(car.snapshot(32000, observation(ahead.copy(remainingDistanceMeters = 2700), 32000), true)
            ?.remainingDistanceMeters)
    }

    @Test fun bmwRouteContinuityRequiresAConfirmedRouteAndRejectsReplacementOrUnreliableTotals() {
        val advanced = link.copy(maneuver = 1, distanceMeters = 85, remainingDistanceMeters = 3100)
        for ((sample, binding, now) in listOf(
            Triple(advanced.copy(routeGeneration = 21), 1100L, 2100L),
            Triple(advanced, 2000L, 2100L),
            Triple(advanced.copy(remainingDistanceMeters = 3300), 1100L, 2100L),
            Triple(advanced.copy(remainingDistanceMeters = 22), 1100L, 2100L),
            Triple(advanced.copy(state = 0), 1100L, 2100L),
            Triple(advanced, 1100L, 8000L),
        )) {
            val join = CarWithHudTrip()
            assertEquals(source, join.enrich(source, 1000, 1000, sample, 2000, now, binding, true))
            assertEquals(3200L, join.enrich(source, 1000, 1000, link, 1100, 1100, 1100, true).remainingDistanceMeters)
            assertEquals(source, join.enrich(source, 1000, 1000, sample, 2000, now, binding, true))
            assertEquals(source, join.enrich(source, 1000, 1000, advanced, now + 100, now + 100, 1100, true))
        }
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
