package io.github.hypercar.navigation

/** Adapts the structured CarWith route lifecycle to the independent instrument stream. */
internal class CarWithClusterRoute {
    private var generation: Long? = null
    private var round = 0L

    fun update(cue: NavigationCue?): ClusterNavigationRoute.Status {
        val current = cue?.takeIf { it.state == 1 || it.state == 5 }
            ?.takeIf { it.routeGeneration != null }
        if (current?.routeGeneration != generation) {
            generation = current?.routeGeneration
            round++
        }
        return ClusterNavigationRoute.Status(round, current != null, current)
    }
}
