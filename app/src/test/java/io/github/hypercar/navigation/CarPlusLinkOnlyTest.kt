package io.github.hypercar.navigation

import io.github.hypercar.carui.MapProvider
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CarPlusLinkOnlyTest {
    private val car = CarWithNavigationState()
    private val token = car.begin()
    private var window = 1L
    init { car.observeMap(MapProvider.AMAP.packageName, 500, window) }
    private val amap = AmapLinkNavigationState { 2_000_000L }
    private val binding = amap.begin()
    private val right = JSONObject().put("curManeuverID", 3).put("nextRouteName", "测试路")
        .put("segmentRemainDist", 286).put("routeRemainDist", 3200).put("routeRemainTime", 500)
        .put("pathID", 1).put("curSegIdx", 2)
    private val lanes = JSONObject("""{"laneCount":2,"backLane":[3,3],"frontLane":[255,3]}""")

    private fun link(now: Long) = amap.carPlusTrip(now, forHud = true)
    private fun hud(now: Long, sample: CarPlusLinkTrip? = link(now)) =
        car.projectedHudSnapshot(now, sample, window, continuity = true, carPlus = true)
    private fun owner(now: Long) = car.projectedHudOwner(now, link(now), window, carPlus = true)
    private fun plan(length: Int) = JSONObject("""{"highlightRoute":1,"info":{"1":{"segmentInfo":[
        {"iconType":3,"length":600},{"iconType":3,"length":400},{"iconType":3,"length":$length}]}}}""")

    @Test fun destinationIsARealTurnUntilTheRouteEndsAndUnknownIconsStayUnmapped() {
        val events = mutableListOf<String>()
        val source = AmapLinkNavigationState(carPlusLog = { events.add(it) }) { 2_000_000L }
        val id = source.begin()
        fun read(at: Long) = car.projectedHudSnapshot(at, source.carPlusTrip(at), window, carPlus = true)
        assertTrue(source.accept(id, 4, right, 1000, carPlus = true))
        assertTrue(source.accept(id, 14, lanes, 1010, carPlus = true))
        assertEquals(2, requireNotNull(read(1020)).lanes.size)
        val finalLeg = right.put("curSegIdx", 3).put("curManeuverID", 15).put("segmentRemainDist", 219)
            .put("routeRemainDist", 219).put("nextRouteName", "")
        assertTrue(source.accept(id, 4, finalLeg, 1200, carPlus = true))
        val flag = requireNotNull(read(1210))
        assertEquals(NavigationTurn.DESTINATION.wireType, flag.maneuver)
        assertEquals(219L, flag.distanceMeters)
        assertTrue(flag.lanes.isEmpty())
        assertFalse(source.accept(id, 14, lanes, 1220, carPlus = true))
        assertTrue(requireNotNull(read(1230)).lanes.isEmpty())
        assertTrue(source.accept(id, 4, finalLeg.put("curManeuverID", 999), 1300, carPlus = true))
        assertNull(source.snapshot(1310)?.maneuver)
        assertTrue(events.any { "rawManeuver=15 mapped=12" in it })
        assertTrue(events.any { "rawManeuver=999 mapped=null" in it })
        assertTrue(events.any { "lanes=2 back/front=3/-,3/3" in it })
        assertFalse(events.any { "测试路" in it })
    }

    @Test fun directionOnlyIntermediateAndContradictoryPlansDoNotRaiseDestinationFlag() {
        assertTrue(amap.accept(binding, 4, right, 1000, carPlus = true))
        assertTrue(amap.accept(binding, 5, JSONObject().put("maneuverID", 15), 1010, carPlus = true))
        assertNull(amap.snapshot(1010)?.maneuver)
        val flag = right.put("curManeuverID", 15)
        assertTrue(amap.accept(binding, 4, flag, 1020, carPlus = true))
        assertNull(amap.snapshot(1020)?.maneuver)
        assertTrue(amap.accept(binding, 2, plan(600), 1030, carPlus = true))
        flag.put("routeRemainDist", 286)
        assertTrue(amap.accept(binding, 4, flag, 1040, carPlus = true))
        assertNull(amap.snapshot(1040)?.maneuver)
        val finalPlan = plan(600)
        finalPlan.getJSONObject("info").getJSONObject("1").getJSONArray("segmentInfo")
            .getJSONObject(2).put("iconType", 15)
        assertTrue(amap.accept(binding, 2, finalPlan, 1050, carPlus = true))
        assertTrue(amap.accept(binding, 4, flag, 1060, carPlus = true))
        assertEquals(NavigationTurn.DESTINATION.wireType, hud(1060)?.maneuver)
        assertTrue(amap.accept(binding, 100, null, 1070, carPlus = true))
        assertNull(hud(1070))
    }

    @Test fun aPartialDestinationWithdrawsTheFlagAndCannotBorrowThePreviousTrip() {
        val flag = right.put("curManeuverID", 15).put("routeRemainDist", 286)
        assertTrue(amap.accept(binding, 4, flag, 1000, carPlus = true))
        val old = requireNotNull(link(1000))
        assertEquals(NavigationTurn.DESTINATION.wireType, hud(1000)?.maneuver)
        flag.remove("segmentRemainDist")
        assertTrue(amap.accept(binding, 4, flag, 1100, carPlus = true))
        assertFalse(amap.isCurrentCarPlusTrip(old, 1100))
        assertNull(amap.snapshot(1100)?.maneuver)
        assertNull(hud(1100))
        assertTrue(amap.accept(binding, 4, flag.put("segmentRemainDist", 286), 1200, carPlus = true))
        assertEquals(NavigationTurn.DESTINATION.wireType, hud(1200)?.maneuver)
    }

    @Test fun gatewayDestinationCannotReuseContradictoryLinkTotalsWithMatchingRoadAndDistance() {
        val native = requireNotNull(CarWithCueMapper.map(2, 24, 286, "测试路"))
        assertTrue(car.update(token, native, 900))
        val flag = right.put("curManeuverID", 15).put("routeRemainDist", 286)
        assertTrue(amap.accept(binding, 4, flag, 1000, carPlus = true))
        assertEquals(286L, hud(1000)?.remainingDistanceMeters)
        assertTrue(amap.accept(binding, 4, flag.put("routeRemainDist", 3200), 1100, carPlus = true))
        val withdrawn = requireNotNull(hud(1100))
        assertNull(withdrawn.remainingDistanceMeters)
        assertNull(withdrawn.maneuver)
        assertNull(car.carPlusSnapshot(1101, link(1101), true, window)?.maneuver)
        assertTrue(car.update(token, native, 1200))
        assertTrue(amap.accept(binding, 4, flag.put("routeRemainDist", 286), 1210, carPlus = true))
        assertEquals(NavigationTurn.DESTINATION.wireType, hud(1210)?.maneuver)
        assertEquals(286L, hud(1210)?.remainingDistanceMeters)
    }

    @Test fun latePlanCanWithdrawAFlagBeforeTheNextGuidanceSample() {
        val flag = right.put("curManeuverID", 15).put("routeRemainDist", 286)
        assertTrue(amap.accept(binding, 4, flag, 1000, carPlus = true))
        val sample = requireNotNull(link(1000))
        assertEquals(NavigationTurn.DESTINATION.wireType, hud(1000)?.maneuver)
        assertTrue(amap.accept(binding, 2, plan(600), 1010, carPlus = true))
        assertFalse(amap.isCurrentCarPlusTrip(sample, 1010))
        assertNull(amap.snapshot(1010))
        assertNull(hud(1010))
        assertTrue(amap.accept(binding, 4, flag.put("curManeuverID", 3), 1020, carPlus = true))
        assertEquals(NavigationTurn.RIGHT.wireType, hud(1020)?.maneuver)
    }

    @Test fun firstTurnCanOnlyInheritAnonymousLanesFromTheSameCallback() {
        for (order in listOf(2L, 3L)) {
            val id = amap.begin()
            assertTrue(amap.accept(id, 2, plan(600), 900, carPlus = true, order = 1))
            assertTrue(amap.accept(id, 14, lanes, 1000, carPlus = true, order = 2))
            assertTrue(amap.accept(id, 4, right, 1000, carPlus = true, order = order))
            assertEquals(if (order == 2L) 2 else 0, requireNotNull(link(1000)).cue.lanes.size)
        }
    }

    @Test fun fragmentsOverlappingTheFirstReplannedTurnCannotRestoreOldLanesOrFlag() {
        fun post(type: Int, data: JSONObject?, start: Long, end: Long = start) =
            amap.accept(binding, type, data, 1000 + end, carPlus = true,
                receivedAt = 1000 + start, order = start, completedOrder = end)
        assertTrue(post(2, plan(600), 1))
        // Cold start has no previous route. Lanes delivered while the first
        // guidance is assembling still belong to that first junction.
        assertTrue(post(4, right, 2, 4))
        assertTrue(post(14, lanes, 3, 5))
        val prior = requireNotNull(hud(1005))
        assertEquals(2, prior.lanes.size)
        assertTrue(post(2, plan(700), 6))
        assertNull(hud(1006))
        assertTrue(post(4, right, 7, 11))
        assertFalse(post(14, lanes, 8, 12))
        assertFalse(post(5, JSONObject().put("maneuverID", 15), 9, 13))
        val oldFlag = JSONObject(right.toString()).put("curManeuverID", 15).put("routeRemainDist", 286)
        assertFalse(post(4, oldFlag, 10, 14))
        val live = requireNotNull(hud(1014))
        assertNotEquals(prior.routeGeneration, live.routeGeneration)
        assertEquals(prior.maneuver, live.maneuver)
        assertTrue(live.lanes.isEmpty())
        assertTrue(post(14, lanes, 15))
        assertEquals(2, requireNotNull(hud(1015)).lanes.size)
        assertTrue(post(2, plan(800), 16))
        assertTrue(post(4, right, 17, 20))
        assertTrue(post(14, lanes, 17, 20))
        assertEquals(2, requireNotNull(hud(1020)).lanes.size)
        assertTrue(post(100, null, 18, 21))
        assertNull(hud(1021))
    }

    @Test fun linkChangesDuringWindowProofInvalidateOldLanesEvenWithIdenticalTurn() {
        assertTrue(amap.accept(binding, 2, plan(600), 900, carPlus = true))
        assertTrue(amap.accept(binding, 4, right, 1000, carPlus = true))
        assertTrue(amap.accept(binding, 14, lanes, 1010, carPlus = true))
        val old = requireNotNull(link(1020))
        assertTrue(amap.isCurrentCarPlusTrip(old, 1020))
        assertNull(car.projectedHudSnapshot(1020, old, window, carPlus = true, current = {
            assertTrue(amap.accept(binding, 2, plan(700), 1021, carPlus = true))
            assertTrue(amap.accept(binding, 4, right, 1022, carPlus = true))
            amap.isCurrentCarPlusTrip(old, 1022)
        }))
        assertTrue(requireNotNull(hud(1023)).lanes.isEmpty())
        assertTrue(amap.accept(binding, 14, lanes, 1030, carPlus = true))
        val fresh = requireNotNull(link(1030))
        assertTrue(amap.isCurrentCarPlusTrip(fresh, 1030))
        assertTrue(amap.accept(binding, 14, JSONObject().put("laneCount", 0), 1030, carPlus = true))
        assertFalse(amap.isCurrentCarPlusTrip(fresh, 1030))
        assertTrue(requireNotNull(hud(1031)).lanes.isEmpty())
    }

    @Test fun replanReportsWithdrawalRejectedTurnAndRecoveryWithoutRouteText() {
        val events = mutableListOf<String>()
        val source = AmapLinkNavigationState(carPlusLog = { events.add(it) }) { 2_000_000L }
        val id = source.begin()
        fun read(now: Long) = car.projectedHudSnapshot(now, source.carPlusTrip(now), window,
            carPlus = true) { events.add(it) }
        assertTrue(source.accept(id, 4, right, 1000, carPlus = true))
        val first = requireNotNull(read(1010))
        assertTrue(source.accept(id, 1, JSONObject().put("highlightPathID", 2), 2000, carPlus = true))
        assertNull(read(2010))
        assertFalse(source.accept(id, 4, right, 2100, carPlus = true))
        assertNull(read(2110))
        val next = right.put("pathID", 2).put("routeRemainTime", 0)
        assertTrue(source.accept(id, 4, next, 3000, carPlus = true))
        assertNull(read(3010))
        assertTrue(source.accept(id, 4, next.put("routeRemainTime", 300), 4000, carPlus = true))
        assertNotEquals(first.routeGeneration, requireNotNull(read(4010)).routeGeneration)
        assertTrue(events.any { "result=await_turn withdrawn=true" in it })
        assertTrue(events.any { "result=path_mismatch" in it })
        assertEquals(1, events.count { "reason=no_live_sample" in it })
        assertTrue(events.any { "reason=missing_eta" in it })
        assertTrue(events.any { "fallback=resumed" in it })
        assertNotNull(read(4000 + LINK_GUIDANCE_MAX_AGE_MS))
        assertNull(read(4001 + LINK_GUIDANCE_MAX_AGE_MS))
        assertNull(read(4010 + LINK_GUIDANCE_MAX_AGE_MS))
        assertEquals(1, events.count { "expired_turn" in it })
        assertFalse(events.any { "测试路" in it || "pathID" in it })
    }

    @Test fun ownerPollCannotConsumeGapThrottleOrRejectAnEarlierHudRead() {
        val events = mutableListOf<String>()
        assertTrue(amap.accept(binding, 4, right, 1000, carPlus = true))
        val sample = requireNotNull(link(1010))
        assertNotNull(hud(1010, sample))
        assertNull(car.projectedHudOwner(1050, sample, null, carPlus = true) { events.add(it) })
        assertTrue(events.isEmpty())
        assertNotNull(car.projectedHudSnapshot(1040, sample, window, carPlus = true) { events.add(it) })
        assertFalse(events.any { "fallback=resumed" in it })
        assertNull(car.projectedHudSnapshot(1060, sample, null, carPlus = true) { events.add(it) })
        assertNull(car.projectedHudSnapshot(1061, sample, null, carPlus = true) { events.add(it) })
        assertEquals(1, events.count { "fallback=waiting reason=window_changed" in it })
    }

    @Test fun onlyVerifiedHudReadConsumesRecoveryAfterAWindowGap() {
        val events = mutableListOf<String>()
        fun read(now: Long, verified: Boolean) = car.projectedHudSnapshot(now, link(now), window,
            carPlus = true, current = { verified }) { events.add(it) }
        assertTrue(amap.accept(binding, 4, right, 1000, carPlus = true))
        assertTrue(amap.accept(binding, 14, lanes, 1005, carPlus = true))
        assertNotNull(read(1010, true))
        car.observeMap(MapProvider.AMAP.packageName, 1100, ++window)
        assertNull(read(1110, true))
        assertTrue(amap.accept(binding, 4, right, 1200, carPlus = true))
        assertNull(read(1210, false))
        assertNotNull(car.projectedHudOwner(1220, link(1220), window, carPlus = true) { events.add(it) })
        assertFalse(events.any { "fallback=resumed" in it })
        assertNotNull(read(1230, true))
        assertNotNull(read(1240, true))
        assertEquals(1, events.count { "fallback=resumed after=before_window" in it })
        assertTrue(events.any { "laneState=before_window lanes=0" in it })
        assertTrue(amap.accept(binding, 14, lanes, 1300, carPlus = true))
        assertEquals(2, requireNotNull(read(1310, true)).lanes.size)
    }

    @Test fun repeatedGatewayStartAfterSamePathReplanWaitsForFreshTurnAndLanes() {
        val native = requireNotNull(CarWithCueMapper.map(1, 3, 286, "测试路"))
        assertTrue(car.update(token, native, 900, startsRoute = true))
        assertTrue(amap.accept(binding, 2, plan(800), 950, carPlus = true))
        assertTrue(amap.accept(binding, 4, right, 1000, carPlus = true))
        assertTrue(amap.accept(binding, 14, lanes, 1010, carPlus = true))
        val previous = requireNotNull(hud(1011))
        assertEquals(2, previous.lanes.size)
        assertTrue(amap.accept(binding, 2, plan(900), 1100, carPlus = true))
        val rerouted = right.put("routeRemainDist", 4200)
        assertTrue(amap.accept(binding, 4, rerouted, 1120, carPlus = true))
        assertNull(hud(1121)?.remainingDistanceMeters)
        assertTrue(car.update(token, native, 1130, startsRoute = true))
        assertNull(hud(1131)?.remainingDistanceMeters)
        assertTrue(amap.accept(binding, 4, rerouted, 1140, carPlus = true))
        val next = requireNotNull(hud(1141))
        assertNotEquals(previous.routeGeneration, next.routeGeneration)
        assertEquals(4200L, next.remainingDistanceMeters)
        assertTrue(next.lanes.isEmpty())
        assertFalse(amap.accept(binding, 14, lanes, 1142, carPlus = true, receivedAt = 1099))
        assertTrue(amap.accept(binding, 14, lanes, 1143, carPlus = true))
        assertEquals(2, requireNotNull(hud(1144)).lanes.size)
    }

    @Test fun matchedTurnCannotCarryTripOrLanesAcrossWindowRenewal() {
        val native = requireNotNull(CarWithCueMapper.map(2, 3, 286, "测试路"))
        assertTrue(car.update(token, native, 900))
        assertTrue(amap.accept(binding, 4, right, 1000, carPlus = true))
        assertTrue(amap.accept(binding, 14, lanes, 1010, carPlus = true))
        val first = requireNotNull(hud(1020))
        assertEquals(2, first.lanes.size)
        val old = link(1020)
        car.observeMap(MapProvider.AMAP.packageName, 1100, ++window)
        assertNull(hud(1101)?.remainingDistanceMeters)
        assertNull(car.carPlusSnapshot(1101, old, true, window)?.remainingDistanceMeters)
        assertEquals(native.maneuver, hud(1101)?.maneuver)
        assertEquals(first.routeGeneration, owner(1101))
        assertTrue(amap.accept(binding, 4, right, 1200, carPlus = true))
        assertEquals(3200L, hud(1201)?.remainingDistanceMeters)
        assertTrue(requireNotNull(hud(1201)).lanes.isEmpty())
        assertNull(car.carPlusSnapshot(1201, link(1201), true, window - 1)?.remainingDistanceMeters)
        assertTrue(amap.accept(binding, 14, lanes, 1210, carPlus = true))
        assertEquals(2, requireNotNull(hud(1211)).lanes.size)
    }

    @Test fun earlyMatchWindowCannotCrossResetEvenIfTheOldGatewayNeverSentATurn() {
        assertTrue(amap.accept(binding, 4, right, 1000, carPlus = true))
        assertTrue(amap.accept(binding, 14, lanes, 1010, carPlus = true))
        assertEquals(2, requireNotNull(hud(1020)).lanes.size)
        assertTrue(car.reset(token, 1100))
        val native = requireNotNull(CarWithCueMapper.map(2, 3, 286, "测试路"))
        assertTrue(car.update(token, native, 1120))
        fun beforeDiscovery(at: Long) = car.projectedHudSnapshot(at, link(at), null, carPlus = true)
        assertNull(beforeDiscovery(1130)?.remainingDistanceMeters)
        assertTrue(amap.accept(binding, 4, right, 1200, carPlus = true))
        val live = requireNotNull(beforeDiscovery(1201))
        assertEquals(3200L, live.remainingDistanceMeters)
        assertTrue(live.lanes.isEmpty())
        val replacement = car.begin(1250)
        assertFalse(car.reset(token, 1300))
        assertTrue(car.update(replacement, native, 1260))
        assertNull(beforeDiscovery(1261)?.remainingDistanceMeters)
        assertTrue(amap.accept(binding, 4, right, 1270, carPlus = true))
        assertEquals(3200L, beforeDiscovery(1271)?.remainingDistanceMeters)
    }

    @Test fun phoneLinkCannotStartOrOwnHudWithoutAnAttestedCurrentWindow() {
        car.reset(token)
        assertTrue(amap.accept(binding, 4, right, 1000, carPlus = true))
        assertNull(car.projectedHudSnapshot(1001, link(1001), null, carPlus = true))
        assertNull(car.projectedHudOwner(1001, link(1001), null, carPlus = true))
        car.observeMap(MapProvider.AMAP.packageName, 1002, window)
        assertTrue(amap.accept(binding, 4, right, 1004, carPlus = true, receivedAt = 1002))
        assertNull(hud(1005))
        assertTrue(amap.accept(binding, 4, right, 1010, carPlus = true))
        assertNotNull(hud(1011))
        assertNull(car.projectedHudOwner(1011, link(1011), null, carPlus = true))
        car.observeMap(MapProvider.AMAP.packageName, 1020, ++window)
        assertNull(car.projectedHudSnapshot(1021, link(1021), window - 1, carPlus = true))
        assertNull(owner(1021))
        assertTrue(amap.accept(binding, 4, right, 1030, carPlus = true))
        assertEquals(hud(1031)!!.routeGeneration, owner(1032))
    }

    @Test fun placeholderStartsAndMissingDistanceCannotBlockACompleteLinkTurn() {
        val placeholder = CarWithCueMapper.map(1, 0, 0, "")!!
        val partial = CarWithCueMapper.map(2, 7, null, "不完整")!!
        assertTrue(amap.accept(binding, 4, right, 1000, carPlus = true))
        assertTrue(car.update(token, placeholder, 1001, startsRoute = true))
        assertTrue(car.update(token, placeholder, 1002, startsRoute = true))
        val first = requireNotNull(hud(1003))
        assertFalse(first.usesMatchedTrip)
        assertEquals(286L, first.distanceMeters)
        assertTrue(car.update(token, partial, 1004))
        assertEquals(first.routeGeneration, owner(1005))
        assertEquals(first, hud(1005))
        val native = CarWithCueMapper.map(2, 7, 0, "当前路口")!!
        assertTrue(car.update(token, native, 1010))
        assertEquals(0L, hud(1011)?.distanceMeters)
        assertNotEquals(first.routeGeneration, owner(1011))
        assertTrue(car.update(token, placeholder, 1012))
        assertNull(owner(1013))
        assertNull(hud(1013))
        assertTrue(amap.accept(binding, 4, right, 1014, carPlus = true))
        assertNotEquals(first.routeGeneration, requireNotNull(hud(1015)).routeGeneration)
    }

    @Test fun onlyCarPlusHudSeesLinkAndBothConsumersAgreeOnTheRoute() {
        assertTrue(amap.accept(binding, 4, right, 1000, carPlus = true))
        val grant = owner(1001)
        assertNotNull(grant)
        assertEquals(grant, hud(1002)?.routeGeneration)
        assertFalse(hud(1002)!!.usesMatchedTrip)
        assertTrue(hud(1002)!!.lanes.isEmpty())
        assertTrue(amap.accept(binding, 14, lanes, 1100, carPlus = true))
        assertEquals(grant, hud(1101)?.routeGeneration)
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
        assertTrue(car.observeMap(MapProvider.BAIDU.packageName, 1100))
        assertNull(hud(1101))
        assertNull(owner(1101))
        assertTrue(car.observeMap(MapProvider.AMAP.packageName, 1200, ++window))
        assertNull(hud(1201))
        val next = amap.begin()
        assertTrue(amap.accept(next, 4, right, 1300, carPlus = true))
        val current = hud(1301)!!
        assertNotEquals(previous, current.routeGeneration)
        assertTrue(current.lanes.isEmpty())
        assertTrue(car.observeMap(MapProvider.BAIDU.packageName, 1400))
        assertNull(hud(1401))
        assertNull(owner(1401))
    }

    @Test fun firstAttachAndReattachRequireFreshGuidanceAndFreshLanes() {
        assertFalse(car.reset(token))
        car.observeMap(MapProvider.AMAP.packageName, 800, ++window)
        assertTrue(amap.accept(binding, 4, right, 1000, carPlus = true))
        assertTrue(amap.accept(binding, 14, lanes, 1001, carPlus = true))
        assertTrue(amap.accept(binding, 4, right, 10_000, carPlus = true))
        val previous = requireNotNull(hud(16_100))
        assertEquals(2, previous.lanes.size)
        assertTrue(car.reset(token, 16_200))
        assertNull(hud(16_201))
        assertNull(owner(16_201))
        car.observeMap(MapProvider.AMAP.packageName, 16_300, ++window)
        assertNull(hud(16_301))
        assertTrue(amap.accept(binding, 4, right, 16_400, carPlus = true))
        val sample = requireNotNull(link(16_401))
        assertEquals(1001L, sample.lanesAt)
        assertEquals(2, sample.cue.lanes.size)
        val current = requireNotNull(hud(16_401, sample))
        assertNotEquals(previous.routeGeneration, current.routeGeneration)
        assertTrue(current.lanes.isEmpty())
        assertTrue(amap.accept(binding, 14, lanes, 16_500, carPlus = true))
        assertEquals(2, hud(16_501)!!.lanes.size)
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
        assertEquals(native.routeGeneration, owner(1201))
        car.update(token, null, 1300)
        assertEquals(native.routeGeneration, hud(1301)?.routeGeneration)
        car.update(token, CarWithCueMapper.map(3, null, null, ""), 1400)
        car.reset(token)
        car.observeMap(MapProvider.AMAP.packageName, 1450, ++window)
        amap.accept(binding, 4, right, 1500, carPlus = true)
        assertNull(hud(1501))
        assertNull(owner(1501))
    }

    @Test fun unexpiredReplayYieldsImmediatelyToFreshLinkAndCannotReturnAfterPathLoss() {
        val cached = CarWithCueMapper.map(2, 7, 35, "缓存路口")!!
        assertTrue(car.update(token, cached, 1100, replaySampledAt = 1000))
        val old = hud(1101)!!
        assertEquals(cached.maneuver, old.maneuver)
        assertEquals(old.routeGeneration, owner(1101))
        assertTrue(amap.accept(binding, 4, right, 1200, carPlus = true))
        val fresh = hud(1201)!!
        assertFalse(fresh.usesMatchedTrip)
        assertNotEquals(old.routeGeneration, fresh.routeGeneration)
        assertEquals(fresh.routeGeneration, owner(1202))
        assertTrue(amap.accept(binding, 100, null, 1300, carPlus = true))
        assertNull(hud(1301))
        assertNull(owner(1301))
        assertTrue(car.update(token, cached, 1400))
        assertTrue(hud(1401)!!.usesMatchedTrip)
    }

    @Test fun firstNativeStopBlocksLaterLinkSamplesUntilANewConnection() {
        assertTrue(car.update(token, CarWithCueMapper.map(3, null, null, ""), 800))
        assertTrue(amap.accept(binding, 4, right, 1000, carPlus = true))
        assertNull(hud(1001))
        assertNull(owner(1001))
        val currentToken = car.begin()
        assertFalse(car.reset(token))
        assertFalse(car.reset(currentToken))
        car.observeMap(MapProvider.AMAP.packageName, 1102, ++window)
        assertTrue(amap.accept(binding, 4, right, 1200, carPlus = true))
        assertNotNull(hud(1201))
    }

    @Test fun completeSameJunctionTurnRenewsStandaloneLanesFromReceiptTime() {
        assertTrue(amap.accept(binding, 4, right, 1000, carPlus = true))
        assertTrue(amap.accept(binding, 14, lanes, 1100, carPlus = true))
        val route = hud(1101)!!.routeGeneration
        assertTrue(amap.accept(binding, 4, right.put("segmentRemainDist", 200), 11_000,
            carPlus = true, receivedAt = 10_000))
        val sample = requireNotNull(link(25_000))
        assertEquals(1100L, sample.lanesAt)
        assertEquals(10_000L, sample.guidanceAt)
        val turn = requireNotNull(hud(25_000, sample))
        assertEquals(route, turn.routeGeneration)
        assertEquals(200L, turn.distanceMeters)
        assertEquals(listOf(false, true), turn.lanes.map { it.recommended })
        assertNull(hud(25_001))
        assertNull(owner(25_001))
    }

    @Test fun sameJunctionConfirmationCannotMoveLanesIntoANewWindow() {
        assertTrue(amap.accept(binding, 4, right, 1000, carPlus = true))
        assertTrue(amap.accept(binding, 14, lanes, 1100, carPlus = true))
        assertEquals(2, hud(1100)!!.lanes.size)
        car.observeMap(MapProvider.AMAP.packageName, 1100, ++window)
        assertTrue(amap.accept(binding, 4, right, 10_000, carPlus = true))
        val sample = requireNotNull(link(16_101))
        assertEquals(2, sample.cue.lanes.size)
        assertTrue(requireNotNull(hud(16_101, sample)).lanes.isEmpty())
        assertTrue(amap.accept(binding, 14, lanes, 16_200, carPlus = true))
        assertEquals(2, hud(16_201)!!.lanes.size)
    }

    @Test fun confirmationCannotMoveAnEarlierLanePacketPastTheTripStart() {
        assertTrue(amap.accept(binding, 14, lanes, 900, carPlus = true))
        assertTrue(amap.accept(binding, 4, right, 1000, carPlus = true))
        assertTrue(amap.accept(binding, 4, right, 2000, carPlus = true))
        assertTrue(requireNotNull(hud(2001)).lanes.isEmpty())
    }

    @Test fun revisedPlanCannotRestoreRenewedLanesOnAnIdenticalStandaloneTurn() {
        assertTrue(amap.accept(binding, 2, plan(800), 900, carPlus = true))
        assertTrue(amap.accept(binding, 4, right, 1000, carPlus = true))
        assertTrue(amap.accept(binding, 14, lanes, 1000, carPlus = true))
        assertTrue(amap.accept(binding, 4, right, 10_000, carPlus = true))
        val old = requireNotNull(link(16_100))
        val previous = requireNotNull(hud(16_100, old))
        assertEquals(2, previous.lanes.size)
        assertTrue(amap.accept(binding, 2, plan(900), 16_200, carPlus = true))
        assertNull(hud(16_201))
        assertTrue(amap.accept(binding, 4, right, 16_300, carPlus = true))
        val next = requireNotNull(hud(16_301))
        assertNotEquals(previous.routeGeneration, next.routeGeneration)
        assertTrue(next.lanes.isEmpty())
        assertNull(hud(16_302, old))
        assertTrue(amap.accept(binding, 4, right, 16_400, carPlus = true))
        assertTrue(requireNotNull(hud(16_401)).lanes.isEmpty())
    }

    @Test fun onlyLinkConsumersRequireTheOriginalHudWindowToStillBeCurrent() {
        for (plus in listOf(true, false)) {
            val state = CarWithNavigationState()
            val source = state.begin()
            state.observeMap(MapProvider.AMAP.packageName, 500, 1)
            val binding = amap.begin()
            assertTrue(amap.accept(binding, 4, right, 1000, carPlus = plus, xiaomiHud = !plus))
            val sample = if (plus) amap.carPlusTrip(1000) else amap.systemHudTrip(1000)
            fun current(active: Boolean) = state.projectedHudOwner(1001, sample, 1, plus, current = { active })
            assertNull(current(false))
            val fallback = requireNotNull(state.projectedHudSnapshot(1001, sample, 1, carPlus = plus))
            assertEquals(fallback.routeGeneration, current(true))
            assertNull(fallback.withCurrentHudProof { false })
            val gateway = requireNotNull(CarWithCueMapper.map(1, 3, 290, "测试路"))
            assertTrue(state.update(source, gateway, 1001, startsRoute = true))
            val own = requireNotNull(state.ownedRouteGeneration(1001))
            assertEquals(own, current(false))
            state.observeMap(MapProvider.AMAP.packageName, 1002, 2)
            val native = state.projectedHudSnapshot(1003, null, 1, carPlus = plus)
            assertEquals(own, native?.withCurrentHudProof { false }?.routeGeneration)
            assertEquals(290L, native?.distanceMeters)
            assertNull(native?.remainingDistanceMeters)
        }
    }

    @Test fun carWithStandaloneLanesStillExpireFiveSecondsAfterType14() {
        fun carWithHud(now: Long) = car.projectedHudSnapshot(now, amap.systemHudTrip(now), window)
        assertTrue(amap.accept(binding, 4, right, 1000, xiaomiHud = true))
        assertTrue(amap.accept(binding, 14, lanes, 1100, xiaomiHud = true))
        assertTrue(amap.accept(binding, 4, right, 5500, xiaomiHud = true))
        assertEquals(2, carWithHud(6100)!!.lanes.size)
        val owner = car.projectedHudOwner(6100, amap.systemHudTrip(6100), window, carPlus = false)
        assertEquals(carWithHud(6100)!!.routeGeneration, owner)
        assertNull(car.projectedHudOwner(6100, amap.systemHudTrip(6100), null, carPlus = false))
        assertEquals(2, amap.systemHudTrip(6101)!!.cue.lanes.size)
        assertTrue(requireNotNull(carWithHud(6101)).lanes.isEmpty())
        assertNull(car.projectedHudOwner(10_501, amap.systemHudTrip(10_501), window, carPlus = false))
        assertTrue(amap.accept(binding, 4, right, 14_000, xiaomiHud = true))
        assertTrue(requireNotNull(amap.systemHudTrip(16_101)).cue.lanes.isEmpty())
        assertTrue(requireNotNull(carWithHud(16_101)).lanes.isEmpty())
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
        assertNull(car.projectedHudOwner(16_001, sample, window, carPlus = true))
        assertNull(hud(16_001, sample))
    }

    @Test fun turningAndReroutingWithdrawThePreviousLanesAndRejectLateSnapshots() {
        amap.accept(binding, 4, right, 1000, carPlus = true)
        amap.accept(binding, 14, lanes, 1001, carPlus = true)
        val old = link(1002)!!
        val previous = hud(1002)!!.routeGeneration
        amap.accept(binding, 5, JSONObject().put("maneuverID", 2), 1200, carPlus = true)
        assertNull(hud(1201))
        amap.accept(binding, 1, JSONObject().put("highlightPathID", 2), 1300, carPlus = true)
        assertNull(hud(1301))
        assertTrue(amap.accept(binding, 4, right.put("pathID", 2), 1400, carPlus = true))
        val changed = hud(1401)!!
        assertNotEquals(previous, changed.routeGeneration)
        assertTrue(changed.lanes.isEmpty())
        assertNull(hud(1402, old))
        assertEquals(changed.routeGeneration, owner(1403))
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
        assertNull(owner(1301))
        car.reset(token)
        assertNull(hud(1400, current))
        car.begin()
        car.observeMap(MapProvider.AMAP.packageName, 1500, ++window)
        assertNull(hud(1501, current))
        car.clear()
        assertNull(hud(1502, current))
    }
}
