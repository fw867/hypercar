package io.github.hypercar.core

import io.github.hypercar.carui.MapProvider
import io.github.hypercar.navigation.CarWithClusterRoute
import io.github.hypercar.navigation.ClusterNavigationRoute
import io.github.hypercar.navigation.NavigationCue
import io.github.hypercar.navigation.isUsableInstrumentGuidance

/** Map selection belongs to the AirPlay session. Navigation changes framing and guidance in place. */
internal class ClusterMapVideoState {
    data class Observation(
        val packedStatus: Long, val revision: Long, val sceneRevision: Long, val routeActive: Boolean, val cue: NavigationCue?,
        val recoveringService: Boolean, val waitingForDisplay: Boolean,
    ) {
        val ready: Boolean get() = packedStatus and 1L != 0L

        // A CarWith turn may still refer to AMap after the visible window switches
        // to another app. Keep stream and write guards, but discard both crop hints and text.
        fun forCarWithWindow(contentWindow: Boolean): Observation =
            if (contentWindow && (routeActive || cue != null)) copy(routeActive = false, cue = null) else this

        // The active bit keeps an existing allocation alive. Only the ready bit can
        // admit a sample, SETUP or write. Never expose a stale card during recovery.
        fun nativeFields(card: Long, permissionRevision: Long?, projectedDisplay: Boolean = false,
                         contentWindow: Boolean = false): LongArray {
            // Match MapRecovery in cluster_screen.rs. A new grant can precede
            // the observer's next check. It never authorizes a write on its own.
            val recovery = when {
                // A bound CarWith or Car+ session may lose its display while switching windows.
                waitingForDisplay && projectedDisplay -> 3L
                !recoveringService -> 0L
                permissionRevision != null -> 2L
                else -> 1L
            }
            return longArrayOf(packedStatus, if (ready) card else 0L, revision, sceneRevision, recovery,
                permissionRevision ?: 0L, if (ready && card > 0 && contentWindow) 1L else 0L)
        }
    }

    private data class Scene(val routeRound: Long, val hasGuidance: Boolean)

    class Routes(val owner: Long?, val provider: MapProvider?) {
        val self = ClusterNavigationRoute()
        val carWith = CarWithClusterRoute()
        val autoRoute = CarWithClusterRoute()
        val baidu = CarWithClusterRoute()
        val imageOnly = ClusterNavigationRoute.Status(0L, false, null)
    }

    private var routes = Routes(null, null)
    private var guidance: ClusterNavigationRoute.Status? = null
    private var revision = 0L
    private var scene: Scene? = null
    private var sceneRevision = 0L

    // A disconnect can lose the route end entirely. Keep continuity through page changes
    // and brief gaps in guidance only within the same projection. Never reuse frame revisions.
    fun routesFor(owner: Long?, provider: MapProvider? = MapProvider.AMAP): Routes {
        if (routes.owner != owner || routes.provider != provider) {
            routes = Routes(owner, provider)
            guidance = null
            scene = null
            revision++
            sceneRevision++
        }
        return routes
    }

    fun observe(route: ClusterNavigationRoute.Status, allowed: Boolean, bound: Boolean, blocked: Boolean,
                gatewaySelected: Boolean = false): Observation {
        // Use the same permission snapshot for recovery and readiness: a regrant
        // between two reads must not publish even one inactive observation.
        val recoveringService = gatewaySelected && !allowed && !blocked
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
        val packedStatus = (MAP_ROUND shl 2) or (if (allowed || recoveringService) 2L else 0L) or (if (ready) 1L else 0L)
        return Observation(packedStatus, revision, sceneRevision, nextScene != null, next?.cue?.takeIf { ready },
            recoveringService, gatewaySelected && allowed && !blocked && !bound)
    }

    companion object {
        // Rust owns one selection state per AirPlay session. Layout changes still invalidate
        // the binding generation. A route change must never start a new selection round.
        const val MAP_ROUND = 1L
    }
}
