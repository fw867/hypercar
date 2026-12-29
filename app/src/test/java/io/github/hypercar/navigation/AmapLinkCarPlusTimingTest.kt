package io.github.hypercar.navigation

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AmapLinkCarPlusTimingTest {
    private val link = AmapLinkNavigationState { 2_000_000L }
    private val binding = link.begin()

    private fun send(type: Int, data: JSONObject?, now: Long, received: Long = now) =
        link.accept(binding, type, data, now, carPlus = true, receivedAt = received)

    private fun turn(path: Int = 1) = JSONObject().put("curManeuverID", 3).put("pathID", path)
        .put("curSegIdx", 0).put("nextRouteName", "测试路").put("segmentRemainDist", 284)
        .put("routeRemainDist", 3200).put("routeRemainTime", 500)

    private fun plan(length: Int, path: Int = 1) =
        JSONObject("""{"highlightRoute":$path,"info":{"$path":{"segmentInfo":[{"iconType":3,"length":$length}]}}}""")

    private fun lanes() = JSONObject("""{"laneCount":2,"backLane":[3,3],"frontLane":[255,3]}""")

    @Test fun queuedMessagesDoNotExtendTurnOrLaneLifetimeOrShiftArrival() {
        assertTrue(send(4, turn(), 4000, 1000))
        assertTrue(send(14, lanes(), 4100, 1100))
        val first = requireNotNull(link.carPlusTrip(4100, forHud = true))
        assertEquals(1000L, first.startedAt)
        assertEquals(1000L, first.guidanceAt)
        assertEquals(1100L, first.lanesAt)
        assertEquals(2, first.cue.lanes.size)
        assertEquals(2497L, first.cue.estimatedArrivalEpochSeconds)
        assertNull(link.systemHudTrip(4100))
        assertTrue(send(4, turn(), 4200, 2000))
        val second = requireNotNull(link.carPlusTrip(16101))
        assertEquals(1000L, second.startedAt)
        assertEquals(2000L, second.guidanceAt)
        assertEquals(1100L, second.lanesAt)
        assertEquals(2, second.cue.lanes.size)
        assertEquals(2, link.carPlusTrip(17000)?.cue?.lanes?.size)
        assertNull(link.carPlusTrip(17001, forHud = true))
    }

    @Test fun carPlusReceivesConfirmationAtBothDeadlinesBeforeDecodingItOneMillisecondLater() {
        assertTrue(send(4, turn(), 1000))
        assertTrue(send(14, lanes(), 1000))
        val first = requireNotNull(link.carPlusTrip(1000))
        assertTrue(send(4, turn(), 16_001, 16_000))
        val renewed = requireNotNull(link.carPlusTrip(16_001, forHud = true))
        assertEquals(first.epoch, renewed.epoch)
        assertEquals(1000L, renewed.lanesAt)
        assertEquals(16_000L, renewed.guidanceAt)
        assertEquals(first.cue.lanes, renewed.cue.lanes)
        assertEquals(2, link.carPlusTrip(31_000)?.cue?.lanes?.size)
        assertNull(link.carPlusTrip(31_001))
    }

    @Test fun queuedIncompleteTurnCannotDiscardATimelyConfirmationOrRenewLanesItself() {
        assertTrue(send(4, turn(), 1000))
        assertTrue(send(14, lanes(), 1100))
        assertTrue(send(4, turn(), 4200, 2000))
        assertEquals(2, link.carPlusTrip(17_000)?.cue?.lanes?.size)
        // Both samples arrived by the previous deadline, but the reader was busy.
        assertTrue(send(4, turn().apply { remove("routeRemainTime") }, 17_001, 16_999))
        assertTrue(requireNotNull(link.carPlusTrip(17_001)).cue.lanes.isEmpty())
        assertTrue(send(4, turn(), 17_002, 17_000))
        val current = requireNotNull(link.carPlusTrip(17_002))
        assertEquals(17_000L, current.guidanceAt)
        assertEquals(1100L, current.lanesAt)
        assertEquals(2, current.cue.lanes.size)
    }

    @Test fun oneMillisecondLateFailsEvenWhenTheOtherClockIsStillFresh() {
        for (expireLanes in listOf(true, false)) {
            val token = link.begin()
            assertTrue(link.accept(token, 4, turn(), 1000, carPlus = true))
            assertTrue(link.accept(token, 14, lanes(), if (expireLanes) 1000L else 1100L, carPlus = true))
            if (expireLanes) {
                // Keep the guidance fresh without confirming the lane table.
                val partial = turn().apply { remove("routeRemainTime") }
                assertTrue(link.accept(token, 4, partial, 15_000, carPlus = true))
            }
            assertTrue(link.accept(token, 4, turn(), 16_002, carPlus = true, receivedAt = 16_001))
            val current = requireNotNull(link.carPlusTrip(16_002))
            assertTrue(current.cue.lanes.isEmpty())
            assertNull(current.lanesAt)
        }
    }

    @Test fun confirmationThatItselfExpiredInTheQueueCannotBridgeTheGap() {
        assertTrue(send(4, turn(), 1000))
        assertTrue(send(14, lanes(), 1000))
        send(4, turn(), 31_001, 16_000)
        assertNull(link.carPlusTrip(31_001))
        // A newer turn is still fresh and lies within 15 s of the discarded sample.
        assertTrue(send(4, turn(), 31_002, 31_000))
        val current = requireNotNull(link.carPlusTrip(31_002))
        assertTrue(current.cue.lanes.isEmpty())
    }

    @Test fun queuedCarWithTurnAtTheDeadlineLeavesTheOriginalLaneExpiryIntact() {
        assertTrue(link.accept(binding, 4, turn(), 1000, xiaomiHud = true))
        assertTrue(link.accept(binding, 14, lanes(), 1000, xiaomiHud = true))
        assertEquals(2, link.systemHudTrip(16_000)?.cue?.lanes?.size)
        assertTrue(link.accept(binding, 4, turn(), 16_001, xiaomiHud = true, receivedAt = 16_000))
        val current = requireNotNull(link.systemHudTrip(16_001))
        assertEquals(16_000L, current.guidanceAt)
        assertTrue(current.cue.lanes.isEmpty())
    }

    @Test fun anonymousSegmentChangesAndInterruptedIdentityCannotCarryLanesForward() {
        fun anonymous(segment: Int) = turn().apply { remove("pathID") }.put("curSegIdx", segment)
        assertTrue(send(4, anonymous(0), 100))
        assertTrue(send(14, lanes(), 110))
        assertTrue(send(4, anonymous(0), 120))
        assertEquals(2, link.carPlusTrip(120)?.cue?.lanes?.size)
        assertTrue(send(4, anonymous(1), 130))
        assertTrue(requireNotNull(link.carPlusTrip(130)).cue.lanes.isEmpty())
        assertTrue(send(4, turn(), 200))
        assertTrue(send(14, lanes(), 210))
        assertTrue(send(4, anonymous(0), 220))
        assertFalse(send(14, lanes().put("pathID", 1), 225))
        assertTrue(send(4, turn(), 230))
        assertTrue(requireNotNull(link.carPlusTrip(230)).cue.lanes.isEmpty())
    }

    @Test fun xiaomiLanesUseTheCurrentTurnEvenWhenItsPathIsMissing() {
        fun post(type: Int, data: JSONObject, at: Long) =
            link.accept(binding, type, data, at, xiaomiHud = true)
        fun anonymous(segment: Int) = turn().apply { remove("pathID") }.put("curSegIdx", segment)
        assertTrue(post(4, turn(), 100))
        assertTrue(post(14, lanes(), 110))
        assertTrue(post(4, anonymous(0), 120))
        assertTrue(requireNotNull(link.systemHudTrip(120)).cue.lanes.isEmpty())
        assertFalse(post(14, lanes().put("pathID", 1), 125))
        assertTrue(post(14, lanes().put("curSegIdx", 0), 130))
        assertEquals(2, link.systemHudTrip(130)?.cue?.lanes?.size)
        assertTrue(post(4, anonymous(1), 140))
        assertTrue(requireNotNull(link.systemHudTrip(140)).cue.lanes.isEmpty())
        assertTrue(post(14, lanes(), 150))
        assertTrue(post(4, anonymous(2), 160))
        assertTrue(requireNotNull(link.systemHudTrip(160)).cue.lanes.isEmpty())
    }

    @Test fun blankRoadDuringApproachCannotBridgeTwoDifferentRoads() {
        for (field in listOf("curRouteName", "nextRouteName")) {
            val token = link.begin()
            fun post(type: Int, data: JSONObject, at: Long) =
                assertTrue(link.accept(token, type, data, at, carPlus = true))
            post(4, turn().put(field, "甲路"), 1000)
            post(14, lanes(), 1100)
            post(4, turn().put(field, ""), 10_000)
            assertEquals(2, link.carPlusTrip(16_101)?.cue?.lanes?.size)
            post(4, turn().put(field, "乙路"), 18_000)
            assertTrue(requireNotNull(link.carPlusTrip(18_000)).cue.lanes.isEmpty())
        }
    }

    @Test fun firstPlanAfterLiveGuidanceAndReselectionBeforeFirstTurnRetireUnprovenLanes() {
        assertTrue(send(1, JSONObject().put("highlightPathID", 2), 10))
        assertTrue(send(14, lanes(), 11))
        assertTrue(send(1, JSONObject().put("highlightPathID", 1), 12))
        assertTrue(send(4, turn(), 13))
        assertTrue(requireNotNull(link.carPlusTrip(13)).cue.lanes.isEmpty())
        assertTrue(send(14, lanes(), 14))
        assertTrue(send(4, turn(), 5000))
        assertTrue(send(2, plan(800), 5200))
        assertTrue(send(4, turn(), 5300))
        assertTrue(requireNotNull(link.carPlusTrip(5300)).cue.lanes.isEmpty())
        assertTrue(send(14, lanes(), 5400))
        assertTrue(send(2, plan(800), 5500))
        assertTrue(send(4, turn(), 10_000))
        assertEquals(2, link.carPlusTrip(21_000)?.cue?.lanes?.size)
    }

    @Test fun firstPlanCanKeepLanesFromItsOwnCallbackButNotAnEarlierCallbackInTheSameMillisecond() {
        for (order in listOf(1L, 2L)) {
            val token = link.begin()
            assertTrue(link.accept(token, 4, turn(), 100, carPlus = true, order = 1))
            assertTrue(link.accept(token, 14, lanes(), 100, carPlus = true, order = 1))
            assertTrue(link.accept(token, 2, plan(800), 100, carPlus = true, order = order))
            assertTrue(link.accept(token, 4, turn(), 10_000, carPlus = true, order = 3))
            assertEquals(if (order == 1L) 2 else 0, requireNotNull(link.carPlusTrip(16_000)).cue.lanes.size)
        }
    }

    @Test fun revisedPlanWithIdenticalTurnRetiresLanesAndRequiresAFreshSample() {
        // One callback may carry the selection, guidance and lanes at the same time.
        assertTrue(send(2, plan(800), 10))
        assertTrue(send(4, turn(), 10))
        assertTrue(send(14, lanes(), 10))
        val before = requireNotNull(link.carPlusTrip(10))
        assertTrue(send(2, plan(800), 15))
        assertEquals(before, link.carPlusTrip(15))
        assertTrue(send(2, plan(900), 20))
        assertNull(link.carPlusTrip(20))
        assertFalse(send(4, turn(), 21, 19))
        assertFalse(send(14, lanes(), 22, 19))
        assertTrue(send(4, turn(), 25, 23))
        val after = requireNotNull(link.carPlusTrip(25, forHud = true))
        assertTrue(after.epoch > before.epoch)
        assertEquals(23L, after.startedAt)
        assertEquals(23L, after.sameRoadJunctionChangedAt)
        assertTrue(after.cue.lanes.isEmpty())
        assertNull(after.lanesAt)
        assertFalse(send(2, plan(800), 26, 18))
        assertFalse(send(1, JSONObject().put("highlightPathID", 2), 27, 19))
        assertFalse(send(100, null, 28, 21))
        assertFalse(send(200, JSONObject(), 29, 22))
        assertEquals(after, link.carPlusTrip(29))
    }

    @Test fun xiaomiClusterAndHudRetireAnIdenticalJunctionAndUseReceiptTimeForTheNewPlan() {
        fun post(type: Int, data: JSONObject, received: Long) =
            link.accept(binding, type, data, received + 100, xiaomiHud = true, receivedAt = received)
        assertTrue(post(2, plan(800), 10))
        assertTrue(post(4, turn(), 11))
        assertTrue(post(14, lanes(), 12))
        val before = link.clusterRoute(112)
        assertEquals(11L, before.guidanceAt)
        assertEquals(2, before.cue?.lanes?.size)
        assertTrue(post(2, plan(900), 20))
        assertNull(link.clusterRoute(120).cue)
        assertNull(link.clusterRoute(120).guidanceAt)
        assertNull(link.systemHudTrip(120))
        assertFalse(post(14, lanes(), 21))
        assertTrue(post(4, turn(), 23))
        val after = link.clusterRoute(123)
        assertNotEquals(before.routeGeneration, after.routeGeneration)
        assertEquals(23L, after.confirmedStartedAt)
        assertEquals(23L, after.guidanceAt)
        assertEquals(23L, after.sameRoadJunctionChangedAt)
        assertEquals(23L, link.systemHudTrip(123)?.sameRoadJunctionChangedAt)
        assertTrue(requireNotNull(after.cue).lanes.isEmpty())
        assertTrue(post(100, JSONObject(), 25))
        assertEquals(25L, link.clusterRoute(125).endedAt)
    }

    @Test fun nonProjectedGuidanceKeepsItsExistingClock() {
        assertTrue(link.accept(binding, 4, turn(), 123, receivedAt = 23))
        assertEquals(123L, link.clusterRoute(123).guidanceAt)
    }

    @Test fun fragmentedReplanCanRetireOvertakingUpdatesButCannotReplaceANewerPlan() {
        for (plus in listOf(true, false)) {
            val token = link.begin()
            fun post(type: Int, data: JSONObject, order: Long, now: Long = order) =
                link.accept(token, type, data, now, carPlus = plus, xiaomiHud = !plus, receivedAt = order, order = order)
            fun trip(now: Long) = if (plus) link.carPlusTrip(now) else link.systemHudTrip(now)
            assertTrue(post(2, plan(800), 10))
            assertTrue(post(4, turn(), 11))
            val before = requireNotNull(trip(11))
            // While the new plan is fragmenting, old route updates finish first.
            assertTrue(post(4, turn(), 13))
            assertTrue(post(14, lanes(), 14))
            assertTrue(post(2, plan(900), 12, now = 15))
            assertNull(trip(15))
            assertNull(link.clusterRoute(15).cue)
            assertFalse(post(14, lanes(), 13, now = 16))
            assertTrue(post(4, turn(), 17))
            val revised = requireNotNull(trip(17))
            assertTrue(revised.epoch > before.epoch)
            assertTrue(revised.cue.lanes.isEmpty())
            assertTrue(post(2, plan(1000), 19))
            assertTrue(post(4, turn(), 20))
            assertTrue(post(14, lanes(), 21))
            val latest = requireNotNull(trip(21))
            assertFalse(post(2, plan(950), 18, now = 22))
            assertEquals(latest, trip(22))
        }
    }

    @Test fun repeatedPlanDoesNotCancelProgressAcrossTwoIdenticallyNamedTurns() {
        assertTrue(send(2, plan(800), 10))
        assertTrue(send(4, turn().put("segmentRemainDist", 9), 11))
        val initial = requireNotNull(link.carPlusTrip(11))
        assertTrue(send(2, plan(800), 12))
        assertTrue(send(4, turn().put("curSegIdx", 1).put("routeRemainDist", 3190), 13))
        val crossed = requireNotNull(link.carPlusTrip(13))
        assertEquals(initial.epoch, crossed.epoch)
        assertEquals(13L, crossed.crossedAt)
    }

    @Test fun onlyLanesForTheCurrentSegmentCanReplaceOrWithdrawItsTable() {
        for (plus in listOf(true, false)) {
            val token = link.begin()
            fun post(type: Int, data: JSONObject, at: Long) =
                link.accept(token, type, data, at, carPlus = plus, xiaomiHud = !plus)
            fun trip(at: Long) = requireNotNull(if (plus) link.carPlusTrip(at) else link.systemHudTrip(at))
            val old = lanes().put("curSegIdx", 0).put("pathID", 1)
            val fresh = lanes().put("curSegIdx", 1).put("pathID", 1)
            assertTrue(post(14, fresh, 10))
            assertTrue(post(4, turn(), 10))
            assertTrue(trip(10).cue.lanes.isEmpty())
            assertTrue(post(14, old, 11))
            assertTrue(post(4, turn().put("curSegIdx", 1), 12))
            assertTrue(trip(12).cue.lanes.isEmpty())
            assertFalse(post(14, old, 13))
            assertTrue(post(14, fresh, 14))
            assertFalse(post(14, JSONObject().put("laneCount", 0).put("curSegIdx", 0), 15))
            assertFalse(post(14, JSONObject().put("laneCount", 0).put("pathID", 0), 15))
            assertEquals(2, trip(15).cue.lanes.size)
            assertTrue(post(14, JSONObject().put("laneCount", 0).put("curSegIdx", 1), 16))
            assertTrue(trip(16).cue.lanes.isEmpty())
        }
    }

    @Test fun directPlanSelectionAndReuseRequireANewTurnAfterTheRetiredPlan() {
        for (plus in listOf(true, false)) {
            val token = link.begin()
            fun post(type: Int, data: JSONObject, order: Long, end: Long = order) =
                link.accept(token, type, data, end, carPlus = plus, xiaomiHud = !plus,
                    receivedAt = order, order = order, completedOrder = end)
            fun trip(now: Long) = if (plus) link.carPlusTrip(now) else link.systemHudTrip(now)
            // A selection can change before the first driving turn.
            assertTrue(post(2, plan(900, 3), 10))
            assertTrue(post(2, plan(800), 11))
            assertFalse(post(4, turn(3), 12))
            assertTrue(post(4, turn(), 13))
            val first = requireNotNull(trip(13))
            assertTrue(post(2, plan(700, 2), 14))
            assertTrue(post(4, turn(2), 15))
            assertTrue(post(14, lanes(), 16))
            val second = requireNotNull(trip(16))
            assertTrue(second.epoch > first.epoch)
            // A repeated old batch is not itself independent confirmation.
            assertFalse(post(2, plan(800), 17))
            assertFalse(post(4, turn(), 17))
            assertFalse(post(14, JSONObject().put("laneCount", 0), 17))
            assertEquals(second, trip(17))
            assertFalse(post(2, plan(810), 18, 20))
            assertFalse(post(4, turn(), 19, 21))
            assertTrue(post(4, turn(2), 22))
            assertFalse(post(4, turn().apply { remove("segmentRemainDist") }, 23))
            assertTrue(post(4, turn(), 24))
            val returned = requireNotNull(trip(24))
            assertTrue(returned.epoch > second.epoch)
            assertEquals(24L, returned.startedAt)
            assertTrue(returned.cue.lanes.isEmpty())
            assertFalse(post(4, turn(2), 25))
            assertTrue(post(14, lanes(), 26))
            assertEquals(2, trip(26)?.cue?.lanes?.size)
        }
    }

    @Test fun reaffirmedHighlightRetiresAnOlderCandidateWithoutStartingANewRoute() {
        for (plus in listOf(true, false)) {
            val token = link.begin()
            fun post(type: Int, data: JSONObject, order: Long) =
                link.accept(token, type, data, 100, carPlus = plus, xiaomiHud = !plus, order = order)
            fun trip() = requireNotNull(if (plus) link.carPlusTrip(100) else link.systemHudTrip(100))
            assertTrue(post(4, turn(), 1))
            assertTrue(post(2, plan(910, 2), 2))
            assertTrue(post(4, turn(2), 3))
            val selected = trip()
            assertFalse(post(2, plan(900), 4))
            assertTrue(post(1, JSONObject().put("highlightPathID", 2), 5))
            assertFalse(post(4, turn(), 6))
            assertEquals(selected, trip())
            assertTrue(post(14, lanes(), 7))
            assertEquals(2, trip().cue.lanes.size)
            assertFalse(post(2, plan(900), 8))
            assertTrue(post(4, turn(), 9))
            assertTrue(trip().epoch > selected.epoch)
        }
    }

    @Test fun candidatePlanCannotSurviveAnotherSelectionExpiryOrBindingChange() {
        for (plus in listOf(true, false)) {
            var token = link.begin()
            fun post(type: Int, data: JSONObject, at: Long) =
                link.accept(token, type, data, at, carPlus = plus, xiaomiHud = !plus, order = at)
            assertTrue(post(4, turn(), 10))
            assertTrue(post(4, turn(2), 11))
            assertFalse(post(2, plan(900), 12))
            assertTrue(post(2, plan(910, 3), 13))
            assertFalse(post(4, turn(), 14))
            assertTrue(post(4, turn(3), 15))
            assertFalse(post(2, plan(900), 16))
            assertFalse(post(4, turn(), 15_017))
            assertFalse(post(2, plan(900), 15_018))
            token = link.begin()
            assertTrue(post(2, plan(980, 3), 15_020))
            assertFalse(post(4, turn(), 15_021))
        }
    }

    @Test fun retiredRouteCannotOverwriteTheNextPlanCancelItOrRestoreWithdrawnLanes() {
        assertTrue(send(4, turn(), 10))
        assertTrue(send(1, JSONObject().put("highlightPathID", 2), 11))
        assertFalse(send(2, plan(700), 12))
        assertTrue(send(2, plan(800, 2), 13))
        assertTrue(send(4, turn(2), 14))
        assertTrue(send(14, lanes(), 15))
        assertTrue(send(14, JSONObject().put("laneCount", 0), 17))
        assertFalse(send(14, lanes(), 18, 16))
        assertFalse(send(14, lanes().put("pathID", 1), 19))
        assertFalse(send(200, JSONObject().put("pathID", 1), 20))
        assertFalse(send(2, plan(700), 21))
        val trip = requireNotNull(link.carPlusTrip(21))
        assertTrue(trip.cue.lanes.isEmpty())
        assertEquals(14L, trip.guidanceAt)
    }

    @Test fun settleWindowUsesReceiptTimeAndAnOldBindingCannotEndTheNextTrip() {
        assertTrue(send(4, turn(), 100))
        assertTrue(send(100, null, 1000, 200))
        assertFalse(send(4, turn(), 3000, 199))
        assertFalse(send(4, turn(), 3100, 2199))
        assertTrue(send(4, turn(), 3200, 2200))
        val next = link.begin()
        assertFalse(link.ownsBinding(binding))
        assertTrue(link.ownsBinding(next))
        assertTrue(link.accept(next, 4, turn(), 3300, carPlus = true))
        link.clear(binding)
        assertFalse(send(14, lanes(), 3350))
        assertFalse(send(200, JSONObject(), 3400))
        assertEquals(3300L, link.carPlusTrip(3400)?.startedAt)
    }

    @Test fun cancellingBeforeFirstTurnDoesNotLeaveAnUnfulfilledPathSelection() {
        assertTrue(send(2, plan(800), 100))
        assertTrue(send(100, null, 200))
        assertTrue(send(2, plan(900, 2), 2400))
        assertTrue(send(4, turn(2), 2400))
        assertEquals(2400L, link.carPlusTrip(2400)?.startedAt)
    }
}
