package io.github.hypercar.navigation

import org.junit.Assert.*
import org.junit.Test

class CarWithBaiduTripTest {
    private val card = Any()
    private val turn = requireNotNull(CarWithCueMapper.map(2, 7, 300, "建设路")).copy(routeGeneration = 7)
    private val posted = requireNotNull(BaiduGuidance.parse(listOf("300米 左转", "进入建设路", "4.3公里 13分钟"), 1000))
    private val state = CarWithBaiduTrip().apply { update(turn, 100, 1000) }

    @Test fun zeroMetreStartOnlyChangesFramingUntilARealTurnArrives() {
        val start = turn.copy(maneuver = null, distanceMeters = 0L)
        state.update(start, 101, 1001)
        assertTrue(state.guiding)
        assertFalse(state.active)
        assertNull(state.claim(card, 7, 102))
        state.update(null, 103, 1003)
        assertFalse(state.guiding)
        state.update(turn.copy(routeGeneration = null), 104, 1004)
        assertFalse(state.guiding)
    }

    @Test fun matchingNotificationStillRequiresVerifiedWindowAndOnlySuppliesTripFields() {
        state.post(card, "a", 1001, posted, 101, 1001, boundAtMillis = 900)
        val read = requireNotNull(state.claim(card, 7, 101))
        assertEquals(posted, read.notice)
        assertEquals(turn, state.enrich(card, turn, 101))
        assertTrue(state.finish(read, read.notice, 102))
        assertEquals(turn.copy(remainingDistanceMeters = 4300, remainingTimeSeconds = 780,
            estimatedArrivalEpochSeconds = 1780, usesMatchedTrip = true), state.enrich(card, turn, 103))
        assertEquals(turn, state.enrich(Any(), turn, 103))
        assertEquals(turn, state.enrich(card, turn, 8103))
        state.remove("a", 1001)
        assertEquals(turn, state.enrich(card, turn, 104))
    }

    @Test fun newTurnDropsOldTotalsAndShortensTheSuccessfulReadCooldown() {
        val read = requireNotNull(state.claim(card, 7, 100))
        assertTrue(state.finish(read, posted, 101))
        state.update(turn.copy(distanceMeters = 295), 150, 1050)
        assertNull(state.claim(card, 7, 151))
        val next = turn.copy(nextRoad = "next", distanceMeters = 180L)
        state.update(next, 200, 1100)
        assertEquals(next, state.enrich(card, next, 201))
        assertNull(state.claim(card, 7, 1199))
        val fresh = requireNotNull(state.claim(card, 7, 1200))
        assertNull(fresh.notice)
        assertFalse(state.finish(fresh, posted, 1201))
    }

    @Test fun oldOrAmbiguousNoticeCannotBeUsedEvenWithTheSameRoad() {
        state.post(card, "a", 999, posted, 110, 1010, boundAtMillis = 900)
        state.post(card, "a", 1001, posted.copy(maneuver = 2), 110, 1010, boundAtMillis = 900)
        state.post(card, "a", 1002, posted.copy(distanceMeters = 331), 110, 1010, boundAtMillis = 900)
        state.post(card, "a", 1003, posted.copy(nextRoad = "其它路"), 110, 1010, boundAtMillis = 900)
        assertNull(requireNotNull(state.claim(card, 7, 111)).notice)
        assertNull(state.claim(card, 7, 112))
    }

    @Test fun replanRestartAndDistanceJumpInvalidateOutstandingReads() {
        val read = requireNotNull(state.claim(card, 7, 100))
        state.post(card, "a", 1020, posted.copy(state = 5), 120, 1020, boundAtMillis = 900)
        assertFalse(state.finish(read, posted, 122))
        val next = turn.copy(routeGeneration = 8)
        state.update(next, 2000, 2900)
        state.post(card, "a", 2899, posted, 2001, 2901, boundAtMillis = 900)
        assertNull(state.claim(card, 7, 2101))
        val replacement = requireNotNull(state.claim(card, 8, 2101))
        assertNull(replacement.notice)
        state.update(next.copy(distanceMeters = 301), 2200, 3100)
        assertFalse(state.finish(replacement, posted, 2201))
        val last = requireNotNull(state.claim(card, 8, 4200))
        state.update(null, 4201, 5101)
        assertFalse(state.finish(last, posted, 4202))
        assertNull(state.claim(card, 8, 7000))
    }

    @Test fun fullScreenRebindAndTimeoutRejectOldResultsAndBoundRetries() {
        val old = requireNotNull(state.claim(card, 7, 100))
        val full = Any()
        val first = requireNotNull(state.claim(full, 7, 2100))
        assertFalse(state.finish(old, posted, 2101))
        assertTrue(state.current(first))
        assertFalse(state.finish(first, posted, 3601))
        repeat(2) {
            val now = 4100L + it * 2000
            assertFalse(state.finish(requireNotNull(state.claim(full, 7, now)), null, now + 1))
        }
        assertNull(state.claim(full, 7, 8200))
        assertNotNull(state.claim(card, 7, 8200))
    }

    @Test fun delayedPostsCannotCrossCardBoundariesOrRetireTheNewRead() {
        state.post(card, "old", 1001, posted, 101, 1001, 900)
        val full = Any()
        state.post(full, "old", 1099, posted, 201, 1101, 1100)
        state.post(full, "old", 1100, posted.copy(state = 5), 202, 1102, 1100)
        val read = requireNotNull(state.claim(full, 7, 203))
        assertNull(read.notice)
        state.remove("old", 1101)
        assertTrue(state.finish(read, posted, 204))
        assertNull(state.enrich(card, turn, 205).remainingDistanceMeters)
        assertEquals(4300L, state.enrich(full, turn, 205).remainingDistanceMeters)
    }

    @Test fun newerMatchingNoticeSupersedesThePendingWindowResult() {
        val old = requireNotNull(state.claim(card, 7, 100))
        state.post(card, "current", 1010, posted, 110, 1010, 900)
        assertFalse(state.finish(old, posted.copy(remainingDistanceMeters = 9900), 111))
        val read = requireNotNull(state.claim(card, 7, 2100))
        assertTrue(state.finish(read, read.notice, 2101))
        assertEquals(4300L, state.enrich(card, turn, 2102).remainingDistanceMeters)
    }

    @Test fun reconnectWithIdenticalTurnDoesNotInheritOldCooldownOrTrip() {
        val old = requireNotNull(state.claim(card, 7, 100))
        state.update(null, 110, 1010)
        val next = turn.copy(routeGeneration = 8)
        state.update(next, 111, 1011)
        state.post(card, "old", 1010, posted, 112, 1012, 900)
        val fresh = requireNotNull(state.claim(card, 8, 112))
        assertNull(fresh.notice)
        assertFalse(state.finish(old, posted, 113))
        assertTrue(state.current(fresh))
        assertNull(state.enrich(card, next, 114).remainingDistanceMeters)
    }
}
