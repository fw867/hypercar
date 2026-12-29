package io.github.hypercar.navigation

import io.github.hypercar.carui.MapProvider
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CarWithHudTripTest {
    @Test fun xiaomiHudWithoutGatewayUsesOnlyFreshGuidanceFromTheVerifiedAmapWindow() {
        val car = CarWithNavigationState()
        val token = car.begin()
        val amap = AmapLinkNavigationState { 2_000_000 }
        val binding = amap.begin()
        val logs = mutableListOf<String>()
        fun hud(now: Long) = car.projectedHudSnapshot(now, amap.systemHudTrip(now), 1) { logs.add(it) }
        val packet = linkTurn(3, meters = 170)
        assertTrue(amap.accept(binding, 4, packet, 900, xiaomiHud = true))
        assertNull(hud(900))
        car.observeMap(MapProvider.AMAP.packageName, 1000, 1)
        assertTrue(amap.accept(binding, 4, packet, 1100, receivedAt = 990, xiaomiHud = true))
        assertNull(hud(1100))
        assertTrue(amap.accept(binding, 4, packet, 1200, xiaomiHud = true))
        val first = requireNotNull(hud(1200))
        assertEquals(170L, first.distanceMeters)
        assertEquals(3200L, first.remainingDistanceMeters)
        assertEquals(2500L, first.estimatedArrivalEpochSeconds)
        assertNotNull(first.maneuver)
        assertNotNull(first.routeGeneration)
        assertNull(car.ownedRouteGeneration(1200))
        assertNull(car.snapshot(1200, amap.clusterRoute(1200)))
        assertFalse(car.observeMap(MapProvider.AMAP.packageName, 1250, 1))
        assertEquals(first, hud(1300))
        assertEquals(1, logs.size)
        assertNull(hud(6201))
        assertTrue(car.update(token, CarWithCueMapper.map(2, 0, 0, ""), 6300))
        assertTrue(amap.accept(binding, 4, packet, 6400, xiaomiHud = true))
        assertNotNull(hud(6400))
        assertTrue(car.update(token, CarWithCueMapper.map(2, 7, 55, "新路"), 6450))
        assertEquals(55L, hud(6500)?.distanceMeters)
        assertEquals(55L, car.gatewaySnapshot(6500)?.distanceMeters)
        assertTrue(amap.accept(binding, 4, packet, 6510, xiaomiHud = true))
        assertEquals(55L, hud(6510)?.distanceMeters)
        assertTrue(car.update(token, null, 6520))
        assertEquals(55L, hud(6520)?.distanceMeters)
        assertTrue(amap.accept(binding, 4, packet, 6530, xiaomiHud = true))
        assertNotEquals(first.routeGeneration, requireNotNull(hud(6530)).routeGeneration)
        assertTrue(car.update(token, CarWithCueMapper.map(3, null, null, ""), 6600))
        assertTrue(amap.accept(binding, 4, packet, 6700, xiaomiHud = true))
        assertNull(hud(6700))
    }

    @Test fun xiaomiLinkHudRetiresOldPathsWindowsAndSessionsEvenWithIdenticalTurns() {
        val car = CarWithNavigationState()
        val token = car.begin()
        car.observeMap(MapProvider.AMAP.packageName, 10, 1)
        val amap = AmapLinkNavigationState { 2_000_000 }
        val binding = amap.begin()
        fun hud(now: Long) = car.projectedHudSnapshot(now, amap.systemHudTrip(now), 1)
        fun send(path: Int, at: Long) {
            assertTrue(amap.accept(binding, 4, linkTurn(3, path = path), at, xiaomiHud = true))
        }
        send(1, 100)
        val old = requireNotNull(amap.systemHudTrip(100))
        val before = requireNotNull(hud(100))
        assertTrue(amap.accept(binding, 1, JSONObject().put("highlightPathID", 2), 110, xiaomiHud = true))
        assertNull(hud(110))
        assertFalse(amap.accept(binding, 4, linkTurn(3, path = 1), 120, xiaomiHud = true))
        assertNull(hud(120))
        send(2, 130)
        val after = requireNotNull(hud(130))
        assertNotEquals(before.routeGeneration, after.routeGeneration)
        assertNull(car.projectedHudSnapshot(131, old, 1))
        assertTrue(amap.accept(binding, 200, JSONObject(), 140, xiaomiHud = true))
        assertNull(hud(140))
        assertTrue(car.observeMap(MapProvider.BAIDU.packageName, 150))
        assertNull(car.projectedHudSnapshot(151, old, 1))
        assertTrue(car.observeMap(MapProvider.AMAP_AUTO.packageName, 160))
        assertNull(car.projectedHudSnapshot(161, old, 1))
        assertTrue(car.observeMap(MapProvider.AMAP.packageName, 170, 2))
        assertNull(car.projectedHudSnapshot(171, old.copy(guidanceAt = 171), 2))
        car.reset(token)
        assertNull(car.projectedHudSnapshot(180, old, 2))
        car.begin()
        car.observeMap(MapProvider.AMAP.packageName, 190, 3)
        assertFalse(car.reset(token))
        assertNull(car.projectedHudSnapshot(191, old, 3))
        assertNotNull(car.projectedHudSnapshot(201, old.copy(epoch = 4, startedAt = 200, guidanceAt = 201), 3))
        car.clear()
        assertNull(car.projectedHudSnapshot(202, old, 3))
    }

    @Test fun xiaomiLinkHudDoesNotInventMissingOrInconsistentTripFields() {
        val car = CarWithNavigationState()
        car.begin()
        car.observeMap(MapProvider.AMAP.packageName, 1, 1)
        val turn = NavigationCue("左转", 1, 170, remainingDistanceMeters = 3000, estimatedArrivalEpochSeconds = 2000)
        for (bad in listOf(turn.copy(maneuver = null), turn.copy(distanceMeters = null), turn.copy(state = 0),
            turn.copy(estimatedArrivalEpochSeconds = null), turn.copy(remainingDistanceMeters = null),
            turn.copy(remainingDistanceMeters = 169))) {
            assertNull(car.projectedHudSnapshot(21, CarPlusLinkTrip(bad, 1, 10, 20, null, null), 1))
        }
    }

    @Test fun xiaomiHudWindowReplacementRequiresNewGuidanceAndResetRetiresTheLiveLinkEpoch() {
        val car = CarWithNavigationState()
        val token = car.begin()
        val pkg = MapProvider.AMAP.packageName
        val turn = source.copy(remainingDistanceMeters = 3000, estimatedArrivalEpochSeconds = 2500)
        val link = CarPlusLinkTrip(turn, 7, 10, 20, null, null)
        car.observeMap(pkg, 12, 1)
        assertNull(car.projectedHudSnapshot(20, link, null))
        val first = requireNotNull(car.projectedHudSnapshot(20, link, 1))
        assertFalse(car.observeMap(pkg, 25, 2))
        assertNull(car.projectedHudSnapshot(26, link, 2))
        assertNull(car.projectedHudSnapshot(27, link.copy(guidanceAt = 27), 1))
        val fresh = link.copy(guidanceAt = 28)
        assertEquals(ProjectedHudSource(1, 7), first.projectedHudSource)
        assertEquals(first.copy(projectedHudSource = ProjectedHudSource(2, 7)),
            car.projectedHudSnapshot(28, fresh, 2))
        assertNull(car.projectedHudSnapshot(29, link.copy(guidanceAt = 27), 2))
        car.reset(token)
        car.observeMap(pkg, 30, 3)
        assertNull(car.projectedHudSnapshot(31, link.copy(guidanceAt = 31), 3))
        val next = link.copy(epoch = 8, startedAt = 32, guidanceAt = 32)
        assertNotNull(car.projectedHudSnapshot(32, next, 3))
        car.begin()
        car.observeMap(pkg, 33, 4)
        assertNull(car.projectedHudSnapshot(34, next.copy(guidanceAt = 34), 4))
        assertNull(car.ownedRouteGeneration(34))
        val gateway = car.begin()
        car.observeMap(pkg, 35, 5)
        car.update(gateway, source, 36)
        val matched = link.copy(epoch = 9, startedAt = 37, guidanceAt = 37)
        assertEquals(3000L, car.projectedHudSnapshot(37, matched, 5)?.remainingDistanceMeters)
        car.reset(gateway)
        car.observeMap(pkg, 38, 6)
        assertNull(car.projectedHudSnapshot(39, matched.copy(guidanceAt = 39), 6))
    }

    @Test fun xiaomiNewWindowDoesNotReuseThePreviousTrafficSignalOnAFreshTurn() {
        val car = CarWithNavigationState()
        val token = car.begin(10)
        car.observeMap(MapProvider.AMAP.packageName, 20, 1)
        car.update(token, source, 30)
        val turn = source.copy(remainingDistanceMeters = 3000, estimatedArrivalEpochSeconds = 2500,
            hudSignal = HudSignal("5", 45, 1))
        val first = CarPlusLinkTrip(turn, 1, 40, 40, null, null)
        assertNotNull(car.projectedHudSnapshot(46, first, 1)?.hudSignal)
        car.observeMap(MapProvider.AMAP.packageName, 50, 2)
        val current = first.copy(guidanceAt = 60)
        val refreshed = requireNotNull(car.projectedHudSnapshot(61, current, 2))
        assertEquals(3000L, refreshed.remainingDistanceMeters)
        assertNull(refreshed.hudSignal)
        val light = HudSignal("4", 62, 1)
        assertEquals(light, car.projectedHudSnapshot(63, current.copy(cue = turn.copy(hudSignal = light)), 2)?.hudSignal)
    }

    @Test fun xiaomiGatewayNeedsNewEvidenceAfterLinkRebindWithAnIdenticalJunction() {
        val car = CarWithNavigationState()
        val token = car.begin(10)
        car.observeMap(MapProvider.AMAP.packageName, 20, 1)
        car.update(token, source, 30)
        val turn = source.copy(remainingDistanceMeters = 3000, estimatedArrivalEpochSeconds = 2500)
        val first = CarPlusLinkTrip(turn, 1, 40, 40, null, null)
        assertEquals(3000L, car.projectedHudSnapshot(40, first, 1)?.remainingDistanceMeters)
        val replacement = first.copy(epoch = 2, startedAt = 50, guidanceAt = 50,
            cue = turn.copy(remainingDistanceMeters = 8000))
        assertNull(car.projectedHudSnapshot(51, replacement, 1)?.remainingDistanceMeters)
        assertTrue(car.update(token, source, 52))
        assertEquals(8000L, car.projectedHudSnapshot(53, replacement, 1)?.remainingDistanceMeters)
        assertNull(car.projectedHudSnapshot(54, first, 1)?.remainingDistanceMeters)
        assertEquals(8000L, car.projectedHudSnapshot(55, replacement, 1)?.remainingDistanceMeters)
    }

    @Test fun xiaomiHudRerouteCannotEnrichFromRetiredPathOrRestoreSupersededGateway() {
        val car = CarWithNavigationState()
        val token = car.begin()
        car.observeMap(MapProvider.AMAP.packageName, 10, 1)
        val amap = AmapLinkNavigationState { 2_000_000 }
        val binding = amap.begin()
        fun hud(at: Long) = car.projectedHudSnapshot(at, amap.systemHudTrip(at), 1)
        fun turn(path: Int, at: Long, receipt: Long = at) = amap.accept(binding, 4,
            linkTurn(3, meters = 23, path = path).put("routeRemainDist", 3000 + path),
            at, receivedAt = receipt, xiaomiHud = true)
        car.update(token, source, 20)
        assertTrue(turn(1, 21))
        assertEquals(3001L, hud(21)?.remainingDistanceMeters)
        amap.accept(binding, 2, JSONObject().put("highlightRoute", 2), 22, xiaomiHud = true)
        assertNull(hud(22)?.remainingDistanceMeters)
        assertEquals(23L, hud(22)?.distanceMeters)
        assertFalse(turn(1, 23))
        assertTrue(turn(2, 24))
        car.update(token, source, 25)
        assertEquals(3002L, hud(25)?.remainingDistanceMeters)
        car.update(token, null, 26)
        assertTrue(turn(2, 27))
        val active = requireNotNull(hud(27))
        assertFalse(turn(1, 28))
        assertFalse(turn(2, 29, 23))
        assertFalse(amap.accept(binding, 200, JSONObject(), 30, receivedAt = 22, xiaomiHud = true))
        assertEquals(active, hud(30))
        amap.accept(binding, 1, JSONObject().put("highlightPathID", 3), 31, xiaomiHud = true)
        assertNull(hud(31))
        assertTrue(turn(3, 32))
        assertNotEquals(active.routeGeneration, requireNotNull(hud(32)).routeGeneration)
        assertTrue(amap.accept(binding, 200, JSONObject(), 33, xiaomiHud = true))
        assertNull(hud(33))
        assertEquals(23L, car.gatewaySnapshot(33)?.distanceMeters)
    }

    @Test fun xiaomiSamePathReplanWaitsForNewTurnAndRejectsLatePlanOrEnd() {
        val amap = AmapLinkNavigationState { 2_000_000 }
        val binding = amap.begin()
        fun plan(length: Int, at: Long, received: Long = at) = amap.accept(binding, 2,
            JSONObject("""{"highlightRoute":1,"info":{"1":{"segmentInfo":[{"iconType":3,"length":$length}]}}}"""),
            at, receivedAt = received, xiaomiHud = true)
        fun turn(at: Long, received: Long = at) = amap.accept(binding, 4, linkTurn(3), at,
            receivedAt = received, xiaomiHud = true)
        assertTrue(plan(800, 10))
        assertTrue(turn(20))
        val before = requireNotNull(amap.systemHudTrip(20))
        assertTrue(plan(800, 25))
        assertEquals(before, amap.systemHudTrip(25))
        assertTrue(plan(900, 30))
        assertNull(amap.systemHudTrip(30))
        assertFalse(turn(31, 29))
        assertTrue(turn(32))
        val after = requireNotNull(amap.systemHudTrip(32))
        assertTrue(after.epoch > before.epoch)
        assertFalse(plan(800, 33, 28))
        assertFalse(amap.accept(binding, 100, null, 34, receivedAt = 29, xiaomiHud = true))
        assertEquals(after, amap.systemHudTrip(34))
    }

    @Test fun systemHudStepSkewIsBoundedAndNeverPromotesRoundedToExact() {
        val turn = source.copy(distanceMeters = 6400)
        fun sample(distance: Long) = link.copy(distanceMeters = distance, remainingDistanceMeters = 21000 + distance,
            currentRoad = "link-only", upcomingManeuver = UpcomingNavigationManeuver(1, 6, 75, "环岛", 0))
        for (sourceFirst in listOf(false, true)) {
            val trip = CarWithHudTrip(true)
            val initial = sample(if (sourceFirst) 6410 else 6365)
            for (now in listOf(1000L, 1050L)) {
                val joined = trip.enrich(turn, 1000, 900, initial, 1000, now, 900, true)
                assertEquals(initial.remainingDistanceMeters, joined.remainingDistanceMeters)
                assertNull(joined.upcomingManeuver)
                assertEquals("rounded", trip.result)
            }
            val next = turn.copy(distanceMeters = 6300)
            val between = if (sourceFirst) trip.enrich(next, 2000, 900, initial, 1000, 2000, 900, true)
                else trip.enrich(turn, 1000, 900, sample(6290), 2000, 2000, 900, true)
            assertEquals(if (sourceFirst) 27410L else 27290L, between.remainingDistanceMeters)
            assertEquals("continuity", trip.result)
            assertNull(between.upcomingManeuver)
            val after = trip.enrich(next, 2050, 900, sample(6280), 2050, 2050, 900, true)
            assertEquals(27280L, after.remainingDistanceMeters)
        }
    }

    @Test fun queuedFirstLinkPacketCannotBecomeANewRouteOnSecondPoll() {
        val car = CarWithNavigationState()
        val token = car.begin()
        val amap = AmapLinkNavigationState { 2_000_000 }
        val binding = amap.begin()
        val turn = source.copy(distanceMeters = 6400)
        val packet = linkTurn(3, meters = 6365).put("routeRemainDist", 27000)
        car.update(token, turn, 900)
        car.update(token, turn, 1100, startsRoute = true)
        assertTrue(amap.accept(binding, 4, packet, 1150, receivedAt = 1050, systemHud = true))
        assertNull(car.systemHudSnapshot(1150, amap.systemHudTrip(1150))?.remainingDistanceMeters)
        assertTrue(amap.accept(binding, 4, packet, 1200, systemHud = true))
        assertEquals(1050L, amap.systemHudTrip(1200)?.startedAt)
        assertNull(car.systemHudSnapshot(1200, amap.systemHudTrip(1200))?.remainingDistanceMeters)
        assertTrue(amap.accept(binding, 4, packet.put("pathID", 2).put("routeRemainDist", 31000),
            1300, systemHud = true))
        car.update(token, turn, 1310)
        assertEquals(31000L, car.systemHudSnapshot(1310, amap.systemHudTrip(1310))?.remainingDistanceMeters)
    }

    @Test fun unselectedPacketCannotHideRetiredPathOrReviveQueuedTotals() {
        val car = CarWithNavigationState()
        val token = car.begin()
        val amap = AmapLinkNavigationState { 2_000_000 }
        val binding = amap.begin()
        val turn = source.copy(distanceMeters = 6400)
        fun report(path: Int, now: Long, received: Long = now): Long? {
            val total = 27000 + path
            assertTrue(amap.accept(binding, 4, linkTurn(3, meters = 6365, path = path)
                .put("routeRemainDist", total), now, systemHud = true, receivedAt = received))
            assertEquals(total.toLong(), amap.clusterRoute(now).cue?.remainingDistanceMeters)
            car.update(token, turn, now + 1)
            return car.systemHudSnapshot(now + 1, amap.systemHudTrip(now + 1))?.remainingDistanceMeters
        }
        car.update(token, turn, 1000)
        assertEquals(27001L, report(1, 1010))
        car.update(token, turn, 1100, startsRoute = true)
        amap.accept(binding, 1, JSONObject().put("highlightPathID", 2), 1110, systemHud = true)
        assertNull(report(3, 1120))
        assertNull(report(2, 1130, 1090))
        assertEquals(27002L, report(2, 1140))
        assertNull(report(1, 1150))
        assertEquals(27002L, report(2, 1160))
        amap.accept(binding, 100, null, 1200)
        assertNull(report(2, 3300))
        amap.accept(binding, 1, JSONObject().put("highlightPathID", 2), 3400, systemHud = true)
        assertEquals(27002L, report(2, 3500))
    }

    @Test fun systemHudKeepsLiveTripAcrossHundredMeterStepsWithoutChangingClusterMatching() {
        val car = CarWithNavigationState()
        val token = car.begin()
        val amap = AmapLinkNavigationState { 2_000_000 }
        val binding = amap.begin()
        val logs = mutableListOf<String>()
        for ((index, meters) in listOf(6444, 6420, 6380, 6365, 6340, 6310, 6280).withIndex()) {
            val now = 1000L + 1000 * index
            if (index == 0 || index == 5)
                car.update(token, source.copy(distanceMeters = if (index == 0) 6400 else 6300), now)
            val total = 21000L + meters
            assertTrue(amap.accept(binding, 4, linkTurn(3, meters = meters)
                .put("routeRemainDist", total), now, systemHud = true))
            val cluster = car.snapshot(now, amap.clusterRoute(now))
            if (index == 0 || index == 3) assertNull(cluster?.remainingDistanceMeters)
            val hud = car.systemHudSnapshot(now, amap.systemHudTrip(now)) { logs.add(it) }!!
            assertEquals(total, hud.remainingDistanceMeters)
            assertEquals(2500L, hud.estimatedArrivalEpochSeconds)
            assertEquals(if (index < 5) 6400L else 6300L, hud.distanceMeters)
            assertEquals(source.maneuver, hud.maneuver)
        }
        assertTrue(logs.any { "match=rounded" in it && "delta_m=35" in it })
        assertTrue(logs.any { "match=continuity" in it })
        assertTrue(logs.none { source.nextRoad in it })
    }

    @Test fun systemHudRequiresFreshMatchingTurnAndCannotBorrowOtherJunctionDetails() {
        val turn = source.copy(distanceMeters = 6400)
        val coarse = link.copy(distanceMeters = 6350, remainingDistanceMeters = 27000,
            currentRoad = "private", upcomingManeuver = UpcomingNavigationManeuver(1, 6, 75, "环岛", 0))
        fun join(a: NavigationCue, b: NavigationCue, now: Long = 1000) =
            CarWithHudTrip(true).enrich(a, 1000, 900, b, 1000, now, 900, true)
        assertEquals(27000L, join(turn, coarse).remainingDistanceMeters)
        assertNull(join(turn, coarse).upcomingManeuver)
        assertEquals(turn.currentRoad, join(turn, coarse).currentRoad)
        assertNull(join(turn, coarse.copy(distanceMeters = 6349)).remainingDistanceMeters)
        assertNull(join(turn, coarse.copy(nextRoad = "other")).remainingDistanceMeters)
        assertNull(join(turn, coarse.copy(maneuver = 1)).remainingDistanceMeters)
        assertNull(join(turn, coarse, 6001).remainingDistanceMeters)
        assertNull(join(turn.copy(distanceMeters = 600), coarse.copy(distanceMeters = 565)).remainingDistanceMeters)
        assertNull(CarWithHudTrip().enrich(turn, 1000, 900, coarse, 1000, 1000, 900, true).remainingDistanceMeters)
    }

    @Test fun systemHudContinuityRequiresLiveNonIncreasingTotalsAndSameBinding() {
        val turn = source.copy(distanceMeters = 6400)
        val first = link.copy(distanceMeters = 6365, remainingDistanceMeters = 27000)
        val later = first.copy(distanceMeters = 6310, remainingDistanceMeters = 26945)
        fun follow(next: NavigationCue = later, now: Long = 2000, at: Long = now, start: Long = 950): Long? {
            val trip = CarWithHudTrip(true)
            assertNotNull(trip.enrich(turn, 1000, 900, first, 1000, 1000, 950, true).remainingDistanceMeters)
            return trip.enrich(turn, 1000, 900, next, at, now, start, true).remainingDistanceMeters
        }
        assertEquals(26945L, follow())
        assertNull(follow(later.copy(remainingDistanceMeters = 27001)))
        assertNull(follow(later.copy(routeGeneration = 21)))
        assertNull(follow(later.copy(distanceMeters = 6299)))
        assertNull(follow(later.copy(nextRoad = "other")))
        assertNull(follow(start = 1050))
        assertNull(follow(now = 7001, at = 2000))
        assertNull(follow(now = 31001))
    }

    @Test fun systemHudReplanningAndStopRetireSameRoadTotals() {
        val car = CarWithNavigationState()
        val token = car.begin()
        val amap = AmapLinkNavigationState { 2_000_000 }
        val binding = amap.begin()
        val turn = source.copy(distanceMeters = 6400)
        fun report(path: Int, time: Long, total: Int) {
            assertTrue(amap.accept(binding, 4, linkTurn(3, meters = 6365, path = path)
                .put("routeRemainDist", total), time, systemHud = true))
        }
        fun hud(at: Long) = car.systemHudSnapshot(at, amap.systemHudTrip(at))?.remainingDistanceMeters
        car.update(token, turn, 1000, startsRoute = true)
        report(1, 1010, 27000)
        assertEquals(27000L, hud(1020))
        val old = amap.systemHudTrip(1020)
        car.update(token, turn, 1100, startsRoute = true)
        report(1, 1110, 26980)
        assertNull(hud(1110))
        amap.accept(binding, 1, JSONObject().put("highlightPathID", 2), 1120)
        assertNull(hud(1120))
        report(2, 1130, 31000)
        car.update(token, turn, 1140)
        assertEquals(31000L, hud(1140))
        assertNull(car.systemHudSnapshot(1150, old)?.remainingDistanceMeters)
        report(1, 1160, 26900)
        assertNull(hud(1160))
        car.update(token, turn.copy(state = 0), 1170)
        assertNull(hud(1170))
        car.update(token, turn, 1180, startsRoute = true)
        assertNull(car.systemHudSnapshot(1190, old)?.remainingDistanceMeters)
    }

    @Test fun announcedRerouteCanArriveBeforeOrAfterRepeatedStart() {
        for (offset in listOf(-10L, 0L, 10L)) {
            val car = CarWithNavigationState()
            val token = car.begin()
            val amap = AmapLinkNavigationState { 2_000_000 }
            val binding = amap.begin()
            car.update(token, source.copy(distanceMeters = 723), 1000)
            amap.accept(binding, 4, linkTurn(3), 1100, true)
            assertEquals(3200L, car.carPlusSnapshot(1100, amap.carPlusTrip(1100), true)?.remainingDistanceMeters)
            amap.accept(binding, 1, JSONObject().put("highlightPathID", 2), 1150, true)
            val next = source.copy(nextRoad = "新路", distanceMeters = 420)
            if (offset < 0) car.update(token, next, 1300 + offset, startsRoute = true)
            val turn = linkTurn(3, "新路", 420, 2).put("routeRemainDist", 4200)
            amap.accept(binding, 4, turn, 1300, true)
            if (offset >= 0) car.update(token, next, 1300 + offset, startsRoute = true)
            for (i in 1..10) {
                val now = 1320L + (i - 1) * 1000
                amap.accept(binding, 4, turn.put("routeRemainDist", 4200 - i), now, true)
                car.update(token, next, now + 5)
                val joined = car.carPlusSnapshot(now + 10, amap.carPlusTrip(now + 10), true)!!
                assertEquals(4200L - i, joined.remainingDistanceMeters)
                assertNotNull(joined.estimatedArrivalEpochSeconds)
            }
            car.update(token, next.copy(state = 0), 11000)
            car.update(token, next, 11010, startsRoute = true)
            amap.accept(binding, 4, turn, 11020, true)
            assertNull(car.carPlusSnapshot(11030, amap.carPlusTrip(11030), true)?.remainingDistanceMeters)
        }
    }

    @Test fun supersededSelectionsAndAnonymousPacketsCannotOverrideActivePath() {
        val amap = AmapLinkNavigationState { 2_000_000 }
        val b = amap.begin()
        fun select(path: Int, at: Long) = amap.accept(b, 1, JSONObject().put("highlightPathID", path), at, true)
        select(1, 990)
        assertFalse(amap.accept(b, 4, linkTurn(3, path = 9), 995, true))
        assertTrue(amap.accept(b, 4, linkTurn(3), 1000, true))
        select(3, 1100)
        select(2, 1150)
        assertTrue(amap.accept(b, 4, linkTurn(3, path = 2).put("routeRemainDist", 4200), 1200, true))
        val live = amap.carPlusTrip(1200)!!
        for (path in listOf(3, 1, 0, null)) {
            val old = linkTurn(3).put("routeRemainDist", 3194).put("pathID", path)
            assertFalse(amap.accept(b, 4, old, 1300, true))
            assertEquals(live, amap.carPlusTrip(1300))
        }
        assertTrue(amap.accept(b, 4, linkTurn(3, path = 2), 1400, true))
        select(3, 1500)
        assertTrue(amap.accept(b, 4, linkTurn(3, path = 3), 1600, true))
        val anonymous = linkTurn(3).apply { remove("pathID") }
        assertTrue(amap.accept(amap.begin(), 4, anonymous, 1700, true))
    }

    @Test fun lateOldPathCannotReplaceAnAlreadyMatchedRerouteOnASharedRoad() {
        for (announced in listOf(false, true)) {
            val car = CarWithNavigationState()
            val token = car.begin()
            val amap = AmapLinkNavigationState { 2_000_000 }
            val binding = amap.begin()
            fun guidance(path: Int, at: Long, meters: Int, total: Int) =
                amap.accept(binding, 4, linkTurn(3, meters = meters, path = path)
                    .put("routeRemainDist", total).put("routeRemainTime", total / 10), at, carPlus = true)
            car.update(token, source.copy(distanceMeters = 725), 1000)
            guidance(1, 1100, 725, 3200)
            assertEquals(3200L, car.carPlusSnapshot(1100, amap.carPlusTrip(1100), true)?.remainingDistanceMeters)
            if (announced) amap.accept(binding, 1, JSONObject().put("highlightPathID", 2), 1150)
            car.update(token, source.copy(distanceMeters = 721), 1200, startsRoute = true)
            guidance(2, 1300, 721, 4200)
            car.update(token, source.copy(distanceMeters = 721), 1310)
            val current = amap.carPlusTrip(1320)!!
            assertEquals(4200L, car.carPlusSnapshot(1320, current, true)?.remainingDistanceMeters)
            assertFalse(guidance(1, 1350, 719, 3194))
            car.update(token, source.copy(distanceMeters = 719), 1360)
            val joined = car.carPlusSnapshot(1370, amap.carPlusTrip(1370), true)!!
            assertEquals(4200L, joined.remainingDistanceMeters)
            assertEquals(2420L, joined.estimatedArrivalEpochSeconds)
            assertEquals(current, amap.carPlusTrip(1370))
            amap.accept(binding, 1, JSONObject().put("highlightPathID", 1), 1400)
            assertTrue(guidance(1, 1450, 710, 3100))
            assertEquals(3100L, amap.carPlusTrip(1450)?.cue?.remainingDistanceMeters)
        }
    }

    @Test fun retiredPathsBelongOnlyToOneCarPlusBinding() {
        for (carPlus in listOf(false, true)) {
            val amap = AmapLinkNavigationState { 2_000_000 }
            val binding = amap.begin()
            for (path in 1..3) assertTrue(amap.accept(binding, 4, linkTurn(3, path = path), 1000L + path, carPlus))
            assertEquals(!carPlus, amap.accept(binding, 4, linkTurn(3, path = 1), 1100, carPlus))
            assertTrue(amap.accept(amap.begin(), 4, linkTurn(3, path = 1), 1200, carPlus))
        }
    }

    @Test fun directionOnlyEvidenceExpiresAndCannotConfirmAnotherPathOrManeuver() {
        for (change in listOf("stale", "differentPath", "differentAction", "sameSegment", "longerTrip")) {
            val amap = AmapLinkNavigationState { 2_000_000 }
            val binding = amap.begin()
            amap.accept(binding, 4, linkTurn(3, meters = 0), 1100, carPlus = true)
            amap.accept(binding, 5, JSONObject().put("maneuverID", 2), 1140, carPlus = true)
            val turn = linkTurn(2, "下一路", 715).put("curSegIdx", 3)
            when (change) {
                "differentPath" -> turn.put("pathID", 2)
                "differentAction" -> turn.put("curManeuverID", 7)
                "sameSegment" -> turn.put("curSegIdx", 2)
                "longerTrip" -> turn.put("routeRemainDist", 3300)
            }
            val now = if (change == "stale") 6200L else 1180L
            assertTrue(amap.accept(binding, 4, turn, now, carPlus = true))
            assertNull(change, amap.carPlusTrip(now)?.crossedAt)
        }
    }

    @Test fun directionBeforeSegmentStillConfirmsCrossingWithoutReusingOldTurn() {
        for (linkFirst in listOf(false, true)) {
            val car = CarWithNavigationState()
            val token = car.begin()
            val amap = AmapLinkNavigationState { 2_000_000 }
            val binding = amap.begin()
            car.update(token, source.copy(distanceMeters = 0), 1000)
            amap.accept(binding, 4, linkTurn(3, meters = 0), 1100)
            amap.accept(binding, 14, laneEvent, 1101)
            assertEquals(lanes, car.carPlusSnapshot(1101, amap.carPlusTrip(1101), false)?.lanes)
            amap.accept(binding, 5, JSONObject().put("maneuverID", 2), 1140)
            assertNull(amap.carPlusTrip(1140))
            val next = CarWithCueMapper.map(1, 7, 715, "下一路")!!
            if (!linkFirst) car.update(token, next, 1150, startsRoute = true)
            val turn = linkTurn(2, "下一路", 715).put("curSegIdx", 3).put("routeRemainDist", 3199)
            amap.accept(binding, 4, turn, 1180)
            if (linkFirst) car.update(token, next, 1200, startsRoute = true)
            val joined = car.carPlusSnapshot(1210, amap.carPlusTrip(1210), false)!!
            assertEquals(3199L, joined.remainingDistanceMeters)
            assertTrue(joined.lanes.isEmpty())
            assertEquals("下一路", joined.nextRoad)
            assertEquals(2500L, joined.estimatedArrivalEpochSeconds)
        }
    }

    @Test fun rerouteBeforeTheCrossingCannotBeConfirmedByLateOldPathUpdates() {
        val car = CarWithNavigationState()
        val token = car.begin()
        val amap = AmapLinkNavigationState { 2_000_000 }
        val binding = amap.begin()
        car.update(token, source.copy(distanceMeters = 0), 1000)
        amap.accept(binding, 4, linkTurn(3, meters = 0), 1100)
        val previous = amap.carPlusTrip(1100)!!
        assertNotNull(car.carPlusSnapshot(1100, previous, true)?.remainingDistanceMeters)
        amap.accept(binding, 1, JSONObject().put("highlightPathID", 2), 1150)
        assertNull(amap.carPlusTrip(1150))
        val next = source.copy(distanceMeters = 715)
        car.update(token, next, 1200, startsRoute = true)
        val turn = linkTurn(3, meters = 715).put("curSegIdx", 3)
        amap.accept(binding, 4, turn, 1210)
        assertNull(car.carPlusSnapshot(1210, amap.carPlusTrip(1210), true)?.remainingDistanceMeters)
        amap.accept(binding, 4, turn.put("pathID", 2).put("routeRemainDist", 4200), 1300)
        val current = amap.carPlusTrip(1300)!!
        assertTrue(current.epoch > previous.epoch)
        // The old and new paths have identical turn, distance and road. Only a
        // new Car+ sample after the path change can identify the correct one.
        assertNull(car.carPlusSnapshot(1300, current, true)?.remainingDistanceMeters)
        car.update(token, next, 1305)
        assertEquals(4200L, car.carPlusSnapshot(1305, current, true)?.remainingDistanceMeters)
        assertNull(car.carPlusSnapshot(1310, previous, true)?.remainingDistanceMeters)
    }

    @Test fun lateReplayCannotChangeLiveRouteOrReopenAfterCancel() {
        val car = CarWithNavigationState()
        val token = car.begin()
        car.update(token, source, 1000)
        val trip = CarPlusLinkTrip(link, 1, 1100, 1100, null, null)
        val live = car.carPlusSnapshot(1100, trip, true)!!
        assertNotNull(live.remainingDistanceMeters)
        assertFalse(car.update(token, source.copy(nextRoad = "旧路"), 1200, startsRoute = true, replaySampledAt = 900))
        assertEquals(live.routeGeneration, car.ownedRouteGeneration(1200))
        assertEquals(live, car.carPlusSnapshot(1200, trip, true))
        car.update(token, source.copy(state = 0), 1300)
        assertFalse(car.update(token, source, 1350, startsRoute = true, replaySampledAt = 1250))
        assertNull(car.ownedRouteGeneration(1350))
    }

    @Test fun oldCrossingIsRetiredOnConflictingLinkEvidenceEvenBeforeTheNextPoll() {
        for (change in listOf("path", "distance", "road", "plan", "direction", "missingSegment")) {
            val car = CarWithNavigationState()
            val token = car.begin()
            val amap = AmapLinkNavigationState { 2_000_000 }
            val binding = amap.begin()
            car.update(token, source.copy(distanceMeters = 0), 1000)
            amap.accept(binding, 4, linkTurn(3, meters = 0), 1100)
            assertNotNull(car.carPlusSnapshot(1100, amap.carPlusTrip(1100), true)?.remainingDistanceMeters)
            val next = linkTurn(3, "下一路", 715).put("curSegIdx", 3).put("routeRemainDist", 3100)
            amap.accept(binding, 4, next, 1190)
            assertNotNull(amap.carPlusTrip(1190)?.crossedAt)
            when (change) {
                "path" -> next.put("pathID", 2)
                "distance" -> next.put("routeRemainDist", 4200)
                "road" -> next.put("nextRouteName", "其它路")
                "plan" -> amap.accept(binding, 1, JSONObject().put("highlightPathID", 2), 1200)
                "direction" -> amap.accept(binding, 5, JSONObject().put("maneuverID", 2), 1200)
                "missingSegment" -> next.remove("curSegIdx")
            }
            amap.accept(binding, 4, next, 1210)
            car.update(token, source.copy(distanceMeters = 715, nextRoad = next.getString("nextRouteName")), 1230, startsRoute = true)
            assertNull(change, car.carPlusSnapshot(1230, amap.carPlusTrip(1230), true)?.remainingDistanceMeters)
        }
    }

    @Test fun carPlusRepeatedStartAtJunctionRejoinsOnlyTheNewTurnOnTheSamePath() {
        for (linkFirst in listOf(true, false)) {
            val car = CarWithNavigationState()
            val token = car.begin()
            val amap = AmapLinkNavigationState { 2_000_000 }
            val binding = amap.begin()
            car.update(token, source.copy(distanceMeters = 0), 1000)
            amap.accept(binding, 4, linkTurn(3, meters = 0).put("routeRemainDist", 1178), 1100)
            amap.accept(binding, 14, laneEvent, 1120)
            val old = amap.carPlusTrip(1120)!!
            assertEquals(lanes, car.carPlusSnapshot(1120, old, true)!!.lanes)
            val next = source.copy(distanceMeters = 715, nextRoad = "下一路")
            val guidance = linkTurn(3, "下一路", 715).put("curSegIdx", 3).put("routeRemainDist", 1177)
            if (linkFirst) amap.accept(binding, 4, guidance, 1190)
            car.update(token, next, 1200, startsRoute = true)
            assertNull(car.carPlusSnapshot(1201, old, true)?.remainingDistanceMeters)
            if (!linkFirst) amap.accept(binding, 4, guidance, 1210)
            val current = amap.carPlusTrip(1220)!!
            assertNull(car.carPlusSnapshot(1220, current.copy(cue = current.cue.copy(nextRoad = "其它路")), true)?.remainingDistanceMeters)
            val joined = car.carPlusSnapshot(1230, current, true)!!
            assertEquals(1177L, joined.remainingDistanceMeters)
            assertTrue(joined.lanes.isEmpty())
            assertNull(car.carPlusSnapshot(1231, old, true)?.remainingDistanceMeters)
            assertEquals(1177L, car.carPlusSnapshot(1250, current, true)?.remainingDistanceMeters)
            amap.accept(binding, 4, guidance.put("routeRemainDist", 1170), 2200)
            assertEquals(1170L, car.carPlusSnapshot(2200, amap.carPlusTrip(2200), true)?.remainingDistanceMeters)
            car.update(token, source.copy(state = 0), 2250)
            car.update(token, next, 2300, startsRoute = true)
            assertNull(car.carPlusSnapshot(2300, amap.carPlusTrip(2300), true)?.remainingDistanceMeters)
        }
    }

    @Test fun repeatedStartCannotReuseTheSameCrossingOrAnOldEpochOnTheNextRoute() {
        val car = CarWithNavigationState()
        val token = car.begin()
        val amap = AmapLinkNavigationState { 2_000_000 }
        val binding = amap.begin()
        car.update(token, source.copy(distanceMeters = 0), 1000)
        amap.accept(binding, 4, linkTurn(3, meters = 0), 1100)
        assertNotNull(car.carPlusSnapshot(1100, amap.carPlusTrip(1100), true)?.remainingDistanceMeters)
        val next = source.copy(distanceMeters = 715, nextRoad = "下一路")
        car.update(token, next, 1150)
        amap.accept(binding, 4, linkTurn(3, "下一路", 715).put("curSegIdx", 3), 1180)
        val current = amap.carPlusTrip(1180)
        car.update(token, next, 1200, startsRoute = true)
        assertEquals(3200L, car.carPlusSnapshot(1210, current, true)?.remainingDistanceMeters)
        car.update(token, next, 1250, startsRoute = true)
        assertNull(car.carPlusSnapshot(1260, current, true)?.remainingDistanceMeters)
        assertNull(car.carPlusSnapshot(1300, current!!.copy(guidanceAt = 1290), true)?.remainingDistanceMeters)
    }

    @Test fun carPlusRepeatedStartDoesNotReviveUnchangedOrReplannedJunction() {
        for ((path, segment, remaining) in listOf(Triple(1, 2, 3199), Triple(2, 3, 3199), Triple(1, 3, 4000))) {
            val car = CarWithNavigationState()
            val token = car.begin()
            val amap = AmapLinkNavigationState { 2_000_000 }
            val binding = amap.begin()
            car.update(token, source.copy(distanceMeters = 0), 1000)
            amap.accept(binding, 4, linkTurn(3, meters = 0), 1100)
            assertEquals(3200L, car.carPlusSnapshot(1100, amap.carPlusTrip(1100), true)?.remainingDistanceMeters)
            amap.accept(binding, 4, linkTurn(3, meters = 715, path = path).put("curSegIdx", segment)
                .put("routeRemainDist", remaining), 1190)
            car.update(token, source.copy(distanceMeters = 715), 1200, startsRoute = true)
            assertNull(car.carPlusSnapshot(1200, amap.carPlusTrip(1200), true)?.remainingDistanceMeters)
        }
    }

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

    @Test fun lateLinkNeverReplacesCurrentTurnOrRestartsCancelledGatewayGuidance() {
        for (path in listOf("generic", "system", "carPlus")) {
            val car = CarWithNavigationState()
            val token = car.begin()
            fun poll(now: Long, start: Long = 1100): NavigationCue? {
                val trip = CarPlusLinkTrip(link, start, start, now, null, null)
                return when (path) {
                    "system" -> car.systemHudSnapshot(now, trip)
                    "carPlus" -> car.carPlusSnapshot(now, trip, true)
                    else -> car.snapshot(now, ClusterRouteObservation(link, start, null,
                        guidanceAt = now, routeGeneration = start), true)
                }
            }
            assertNull(poll(1100))
            car.update(token, source.copy(maneuver = 7), 1110)
            assertEquals(7, poll(1120)?.maneuver)
            assertNull(poll(1120)?.remainingDistanceMeters)
            car.update(token, source.copy(nextRoad = "新路"), 1130)
            assertEquals("新路", poll(1140)?.nextRoad)
            car.update(token, source.copy(state = 0), 1150)
            assertNull(poll(1160))
            car.update(token, source, 1200, startsRoute = true)
            assertNull(poll(1210)?.remainingDistanceMeters)
            assertEquals(3200L, poll(1250, 1240)?.remainingDistanceMeters)
            car.reset(token)
            car.update(token, source, 1300, replaySampledAt = 1270)
            assertNull(poll(1310, 1240)?.remainingDistanceMeters)
        }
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
