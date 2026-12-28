package io.github.hypercar.core

import io.github.hypercar.carui.MapProvider
import io.github.hypercar.navigation.ClusterNavigationRoute
import io.github.hypercar.navigation.ClusterRouteObservation
import io.github.hypercar.navigation.NavigationCue
import org.junit.Assert.*
import org.junit.Test

class ClusterMapVideoStateTest {
    private val idle = ClusterNavigationRoute.Status(0, false, null)
    private val turn = NavigationCue("右转", maneuver = 2, distanceMeters = 230)

    @Test fun carWithBaiduClearsThePreviousAmapPanelAndTurnWithoutChangingWriteGuards() {
        val state = ClusterMapVideoState()
        val active = state.observe(ClusterNavigationRoute.Status(1, true, turn), true, true, false)
        assertTrue(active.routeActive)
        assertNotNull(active.cue)
        val baidu = active.forCarWithWindow(contentWindow = true)
        assertEquals(active.copy(routeActive = false, cue = null), baidu)
        assertSame(active, active.forCarWithWindow(contentWindow = false))
        assertSame(baidu, baidu.forCarWithWindow(contentWindow = true))
    }

    @Test fun autoAndPhoneUseIndependentRouteHistoryButKeepTheSameStreamRound() {
        val state = ClusterMapVideoState()
        val phone = state.routesFor(8)
        val auto = state.routesFor(8, MapProvider.AMAP_AUTO)
        val cue = turn.copy(routeGeneration = 12)
        val navigating = state.observe(auto.autoRoute.update(cue), true, true, false)
        assertEquals(cue, navigating.cue)
        assertSame(auto, state.routesFor(8, MapProvider.AMAP_AUTO))
        val fallback = state.routesFor(8)
        assertNotSame(phone, fallback)
        val empty = ClusterRouteObservation(null, null, null)
        val cruising = state.observe(fallback.self.update(100, empty, empty), true, true, false)
        assertEquals(navigating.packedStatus, cruising.packedStatus)
        assertNull(cruising.cue)
        assertFalse(cruising.routeActive)
        assertNotEquals(navigating.sceneRevision, cruising.sceneRevision)
        assertNotSame(auto, state.routesFor(9, MapProvider.AMAP_AUTO))
    }

    @Test fun baiduShowsCruiseWithoutNotificationsAndNeverInheritsAmapGuidance() {
        val state = ClusterMapVideoState()
        val absent = ClusterRouteObservation(null, null, null)
        val link = ClusterRouteObservation(turn, 100L, null)
        val amap = state.routesFor(8, MapProvider.AMAP)
        val before = state.observe(amap.self.update(200, link, absent), true, true, false)
        assertEquals(turn, before.cue)
        val baidu = state.routesFor(8, MapProvider.BAIDU)
        val cruise = state.observe(baidu.baidu.update(null), true, true, false)
        assertTrue(cruise.ready)
        assertNull(cruise.cue)
        assertFalse(cruise.routeActive)
        assertTrue(cruise.revision > before.revision && cruise.sceneRevision > before.sceneRevision)
        assertEquals(before.packedStatus, cruise.packedStatus)
        val left = turn.copy(instruction = "左转", maneuver = 1, routeGeneration = 1)
        val guiding = state.observe(baidu.baidu.update(left), true, true, false)
        assertEquals(left, guiding.cue)
        assertTrue(guiding.ready && guiding.routeActive)
        val replanned = state.observe(baidu.baidu.update(left.copy(routeGeneration = 2)), true, true, false)
        assertTrue(replanned.sceneRevision > guiding.sceneRevision)
        assertTrue(replanned.revision > guiding.revision)
        val expired = state.observe(baidu.baidu.update(null), true, true, false)
        assertFalse(expired.routeActive)
        assertNull(expired.cue)
        assertEquals(guiding.packedStatus, expired.packedStatus)
        assertSame(baidu, state.routesFor(8, MapProvider.BAIDU))
        val back = state.routesFor(8, MapProvider.AMAP)
        assertNotSame(amap, back)
        val restored = state.observe(back.self.update(600, absent, absent), true, true, false)
        assertTrue(restored.ready && !restored.routeActive)
        assertNull(restored.cue)
        assertTrue(restored.revision > guiding.revision)
    }

    @Test fun lateWindowRecoveryRequiresReadyBaiduBinding() {
        val state = ClusterMapVideoState()
        val live = state.observe(idle, true, true, false, true)
        assertEquals(0L, live.nativeFields(1, 7)[6])
        assertEquals(1L, live.nativeFields(1, 7, contentWindow = true)[6])
        assertEquals(0L, live.nativeFields(0, 7, contentWindow = true)[6])
        val missing = state.observe(idle, true, false, false, true)
        assertEquals(0L, missing.nativeFields(1, 7, true, true)[6])
        assertEquals(3L, missing.nativeFields(1, 7, true, true)[4])
    }

    @Test fun onlyAnActiveUnboundCarWithOrCarPlusMapGetsTheExtendedDisplayWait() {
        val state = ClusterMapVideoState()
        val missing = state.observe(idle, allowed = true, bound = false, blocked = false, gatewaySelected = true)
        val waiting = missing.nativeFields(11, 7, projectedDisplay = true)
        assertEquals(3L, waiting[4])
        assertEquals(0L, waiting[1])
        assertEquals(0L, missing.nativeFields(11, 7)[4])
        val recovered = state.observe(idle, true, true, false, true).nativeFields(12, 7, true)
        assertEquals(12L, recovered[1])
        assertEquals(0L, recovered[4])
        assertEquals(0L, state.observe(idle, true, false, true, true).nativeFields(0, 7, true)[4])
        assertEquals(1L, state.observe(idle, false, false, false, true).nativeFields(0, null, true)[4])
    }

    @Test fun serviceRecoveryKeepsTheRoundButNeverAdvertisesOldPixelsAsReady() {
        val state = ClusterMapVideoState()
        val live = state.observe(idle, allowed = true, bound = true, blocked = false)
        val first = live.nativeFields(11, 7L)
        for (bound in listOf(true, false)) {
            val snapshot = state.observe(idle, allowed = false, bound = bound, blocked = false,
                gatewaySelected = true)
            val waiting = snapshot.nativeFields(11, null)
            assertEquals(first[0] shr 2, waiting[0] shr 2)
            assertEquals(2L, waiting[0] and 3L)
            assertEquals(0L, waiting[1])
            assertEquals(1L, waiting[4])
            assertEquals(0L, waiting[5])
            val binding = snapshot.nativeFields(11, 8L)
            assertEquals(8L, binding[5])
            assertEquals(2L, binding[4])
            assertArrayEquals(waiting.copyOf(4), binding.copyOf(4))
            assertEquals(1L, snapshot.nativeFields(11, null)[4])
            val replacement = snapshot.nativeFields(11, 9L)
            assertEquals(9L, replacement[5])
            assertEquals(0L, replacement[1])
        }
        val disabled = state.observe(idle, allowed = false, bound = false, blocked = false).nativeFields(0, null)
        val blocked = state.observe(idle, allowed = false, bound = true, blocked = true, gatewaySelected = true)
        assertFalse(blocked.ready || blocked.recoveringService)
        val missing = state.observe(idle, allowed = true, bound = false, blocked = false, gatewaySelected = true)
        assertFalse(missing.ready || missing.recoveringService)
        assertEquals(0L, disabled[0] and 3L)
        assertEquals(0L, disabled[4])
        val restored = state.observe(idle, allowed = true, bound = true, blocked = false).nativeFields(12, 9L)
        assertEquals(9L, restored[5])
        assertEquals(first[0], restored[0])
        assertEquals(3L, restored[0] and 3L)
        assertEquals(12L, restored[1])
        assertEquals(0L, restored[4])
    }

    @Test fun reconnectWithoutAnEndEventDropsGuidanceButChangingPagesDoesNot() {
        val state = ClusterMapVideoState()
        val absent = ClusterRouteObservation(null, null, null)
        val active = ClusterRouteObservation(turn, 1_000, null)
        fun sample(owner: Long, link: ClusterRouteObservation, bound: Boolean = true): ClusterMapVideoState.Observation {
            val route = state.routesFor(owner).self.update(2_000, link, absent)
            return state.observe(route, allowed = true, bound = bound, blocked = false)
        }

        val guiding = sample(1, active)
        val switching = sample(1, absent, bound = false)
        val rebound = sample(1, absent)
        assertTrue(guiding.routeActive && switching.routeActive && rebound.routeActive)
        assertFalse(switching.ready)
        assertTrue(rebound.ready)
        assertNull(rebound.cue)
        assertEquals(switching.sceneRevision, rebound.sceneRevision)

        // No sample at disconnect, no Link stop or notification removal before the new projection.
        val cruise = sample(2, absent)
        assertTrue(cruise.ready)
        assertFalse(cruise.routeActive)
        assertNull(cruise.cue)
        assertTrue(cruise.revision > rebound.revision && cruise.sceneRevision > rebound.sceneRevision)
        assertEquals(cruise, sample(2, absent))
    }

    @Test fun identicalFirstInstructionOnReconnectStillGetsAFreshRevision() {
        val state = ClusterMapVideoState()
        val active = ClusterRouteObservation(turn, 1_000, null)
        val absent = ClusterRouteObservation(null, null, null)
        fun sample(owner: Long) = state.observe(state.routesFor(owner).self.update(2_000, absent, active),
            allowed = true, bound = true, blocked = false)

        val previous = sample(1)
        val current = sample(2)
        assertEquals(turn, current.cue)
        assertTrue(current.revision > previous.revision && current.sceneRevision > previous.sceneRevision)
        assertEquals(current, sample(2))
    }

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

    @Test fun sceneChangesTrackCruiseAndRoutesIndependentlyOfDistanceUpdates() {
        val state = ClusterMapVideoState()
        fun observe(round: Long, active: Boolean, cue: NavigationCue?, bound: Boolean = true) =
            state.observe(ClusterNavigationRoute.Status(round, active, cue), allowed = true, bound = bound, blocked = false)

        val cruise = observe(0, false, null)
        val awaitingCue = observe(1, true, null)
        assertFalse(cruise.routeActive)
        assertTrue(awaitingCue.routeActive)
        assertTrue(awaitingCue.sceneRevision > cruise.sceneRevision)
        assertTrue(awaitingCue.revision > cruise.revision)

        val guiding = observe(1, true, turn)
        val closer = observe(1, true, turn.copy(distanceMeters = 210))
        assertTrue(guiding.sceneRevision > awaitingCue.sceneRevision)
        assertEquals(guiding.sceneRevision, closer.sceneRevision)
        assertTrue(closer.revision > guiding.revision)

        val switchingPage = observe(1, true, turn.copy(distanceMeters = 210), bound = false)
        assertFalse(switchingPage.ready)
        assertEquals(closer.sceneRevision, switchingPage.sceneRevision)
        val replanned = observe(2, true, turn)
        val missingTurn = observe(2, true, turn.copy(maneuver = null))
        assertNull(missingTurn.cue)
        assertTrue(missingTurn.routeActive)
        val ended = observe(3, false, null)
        assertFalse(ended.routeActive)
        assertTrue(replanned.sceneRevision > switchingPage.sceneRevision)
        assertTrue(ended.sceneRevision > replanned.sceneRevision)
        assertEquals(cruise.packedStatus, ended.packedStatus)
    }
}
