package io.github.hypercar.core

import io.github.hypercar.navigation.CarWithClusterRoute
import io.github.hypercar.navigation.ClusterNavigationRoute
import io.github.hypercar.navigation.NavigationCue
import io.github.hypercar.navigation.isUsableInstrumentGuidance

/** Map selection belongs to the AirPlay session. Navigation changes framing and guidance in place. */
internal class ClusterMapVideoState {
    data class Observation(
        val packedStatus: Long, val revision: Long, val sceneRevision: Long, val routeActive: Boolean, val cue: NavigationCue?,
    ) {
        val ready: Boolean get() = packedStatus and 1L != 0L
    }

    private data class Scene(val routeRound: Long, val hasGuidance: Boolean)

    class Routes(val owner: Long?) {
        val self = ClusterNavigationRoute()
        val carWith = CarWithClusterRoute()
    }

    private var routes = Routes(null)
    private var guidance: ClusterNavigationRoute.Status? = null
    private var revision = 0L
    private var scene: Scene? = null
    private var sceneRevision = 0L

    // A disconnect can lose the route end entirely. Keep continuity through page changes
    // and brief gaps in guidance only within the same projection. Never reuse frame revisions.
    fun routesFor(owner: Long?): Routes {
        if (routes.owner != owner) {
            routes = Routes(owner)
            guidance = null
            scene = null
            revision++
            sceneRevision++
        }
        return routes
    }

    fun observe(route: ClusterNavigationRoute.Status, allowed: Boolean, bound: Boolean, blocked: Boolean): Observation {
        val ready = allowed && bound && !blocked
        val next = route.takeIf { allowed && !blocked && it.active && it.cue?.isUsableInstrumentGuidance() == true }
        val nextScene = route.takeIf { allowed && !blocked && it.active }?.let { Scene(it.round, next != null) }
        val sceneChanged = scene != nextScene
        if (sceneChanged) {
            scene = nextScene
            sceneRevision++
        }
        if (next != guidance || sceneChanged) {
            guidance = next
            revision++
        }
        val packedStatus = (MAP_ROUND shl 2) or (if (allowed) 2L else 0L) or (if (ready) 1L else 0L)
        return Observation(packedStatus, revision, sceneRevision, nextScene != null, next?.cue?.takeIf { ready })
    }

    companion object {
        // Rust owns one selection state per AirPlay session. Layout changes still invalidate
        // the binding generation. A route change must never start a new selection round.
        const val MAP_ROUND = 1L
    }
}
