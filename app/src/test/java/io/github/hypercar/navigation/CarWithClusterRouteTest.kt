package io.github.hypercar.navigation

import org.junit.Assert.*
import org.junit.Test

class CarWithClusterRouteTest {
    private val turn = NavigationCue("右转", 2, 23, sourceName = "CarWith", routeGeneration = 41)

    @Test fun carWithStartAndCancelRetireInstrumentFrames() {
        val route = CarWithClusterRoute()
        val active = route.update(turn)
        assertTrue(active.active)
        assertEquals(turn, active.cue)
        val stopped = route.update(null)
        assertFalse(stopped.active)
        assertNull(stopped.cue)
        assertNotEquals(active.round, stopped.round)
        assertEquals(stopped, route.update(null))
    }

    @Test fun unchangedTurnRemainsInSameRoundAndNewRouteCannotReuseIt() {
        val route = CarWithClusterRoute()
        val first = route.update(turn)
        assertEquals(first.round, route.update(turn.copy(distanceMeters = 12)).round)
        val next = route.update(turn.copy(routeGeneration = 42))
        assertTrue(next.active)
        assertNotEquals(first.round, next.round)
    }

    @Test fun missingArrowCannotMakePixelsReadyButRetainsRouteForReplanning() {
        val route = CarWithClusterRoute()
        val first = route.update(turn)
        val unknown = route.update(turn.copy(maneuver = null))
        assertTrue(unknown.active)
        assertFalse(checkNotNull(unknown.cue).isUsableInstrumentGuidance())
        assertEquals(first.round, unknown.round)
        val replanning = route.update(turn.copy(state = 5, maneuver = null))
        assertTrue(replanning.active)
        assertEquals(first.round, replanning.round)
    }

    @Test fun unownedAndTerminalGuidanceNeverStartsAnInstrumentRoute() {
        val route = CarWithClusterRoute()
        assertFalse(route.update(turn.copy(routeGeneration = null)).active)
        assertFalse(route.update(turn.copy(state = 0)).active)
        assertFalse(route.update(turn.copy(state = 2)).active)
    }
}
