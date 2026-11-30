package io.github.hypercar.core

import io.github.hypercar.navigation.ClusterNavigationRoute
import io.github.hypercar.navigation.NavigationCue
import org.junit.Assert.*
import org.junit.Test

class ClusterMapVideoStateTest {
    private val idle = ClusterNavigationRoute.Status(0, false, null)
    private val turn = NavigationCue("右转", maneuver = 2, distanceMeters = 230)

    @Test fun theSameMapStreamCoversCruisingGuidanceAndCruisingAgain() {
        val state = ClusterMapVideoState()
        val cruise = state.observe(idle, allowed = true, bound = true, blocked = false)
        val guiding = state.observe(ClusterNavigationRoute.Status(1, true, turn),
            allowed = true, bound = true, blocked = false)
        val ended = state.observe(ClusterNavigationRoute.Status(2, false, null),
            allowed = true, bound = true, blocked = false)

        assertTrue(cruise.ready && guiding.ready && ended.ready)
        assertEquals(cruise.packedStatus, guiding.packedStatus)
        assertEquals(cruise.packedStatus, ended.packedStatus)
        assertNull(cruise.cue)
        assertEquals(turn, guiding.cue)
        assertNull(ended.cue)
        assertTrue(ended.revision > guiding.revision && guiding.revision > cruise.revision)
    }

    @Test fun mapsRequireABoundAllowedSourceButDoNotRequireUsableGuidance() {
        val state = ClusterMapVideoState()
        val route = ClusterNavigationRoute.Status(1, true, null)
        assertFalse(state.observe(route, allowed = true, bound = false, blocked = false).ready)
        assertFalse(state.observe(route, allowed = true, bound = true, blocked = true).ready)
        assertFalse(state.observe(route, allowed = false, bound = true, blocked = false).ready)
        val map = state.observe(route, allowed = true, bound = true, blocked = false)
        assertTrue(map.ready)
        assertNull(map.cue)
    }
}
