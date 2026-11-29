package io.github.hypercar.navigation

/** Native engine token and cue lifetime are updated under one lock. */
internal class CarWithNavigationState {
    // Structured guidance is event driven: unchanged turns stay valid until cancel/reset/close.
    private val store = NavigationCueStore(maxAgeMillis = Long.MAX_VALUE)
    private var counter = 0L
    private var token = 0L
    private var routeGeneration: Long? = null
    private var guidanceMissing = false
    private var replaySampledAt: Long? = null
    private companion object { const val REPLAY_MAX_AGE_MS = 90_000L }
    enum class Transition { MISSING, RESUMED, CANCELLED, ARRIVED }
    @Synchronized fun begin(): Long { token = ++counter; clearRoute(); return token }
    @Synchronized fun accepts(sourceToken: Long): Boolean = sourceToken != 0L && sourceToken == token
    @Synchronized fun update(sourceToken: Long, cue: NavigationCue?, now: Long, startsRoute: Boolean = false,
        replaySampledAt: Long? = null,
        transition: (Transition) -> Unit = {}): Boolean {
        if (!accepts(sourceToken)) return false
        if (replaySampledAt != null && (cue == null || replaySampledAt !in (now - REPLAY_MAX_AGE_MS)..now)) return false
        when {
            cue == null -> {
                if (routeGeneration != null && !guidanceMissing) {
                    guidanceMissing = true
                    transition(Transition.MISSING)
                }
            }
            cue.state == 0 || cue.state == 2 -> {
                if (routeGeneration != null) transition(if (cue.state == 2) Transition.ARRIVED else Transition.CANCELLED)
                clearRoute()
            }
            else -> {
                if (startsRoute || routeGeneration == null) routeGeneration = NavigationRouteGenerations.next()
                if (guidanceMissing) transition(Transition.RESUMED)
                guidanceMissing = false
                val sampledAt = replaySampledAt ?: now
                if (store.put(store.generation(), "carwith", cue.copy(routeGeneration = routeGeneration), sampledAt))
                    this.replaySampledAt = replaySampledAt
            }
        }
        return true
    }
    @Synchronized fun reset(sourceToken: Long): Boolean {
        if (!accepts(sourceToken)) return false
        val hadRoute = routeGeneration != null
        clearRoute()
        return hadRoute
    }
    @Synchronized fun clear() { token = 0; clearRoute() }
    private fun clearRoute() { routeGeneration = null; guidanceMissing = false; replaySampledAt = null; store.clear() }
    private fun replayCurrent(now: Long) = replaySampledAt?.let { it in (now - REPLAY_MAX_AGE_MS)..now } != false
    @Synchronized fun ownedRouteGeneration(now: Long): Long? = routeGeneration.takeIf { replayCurrent(now) }

    @Synchronized fun snapshot(now: Long): NavigationCue? = if (replayCurrent(now)) store.snapshot(now) else null

}
