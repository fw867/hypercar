package io.github.hypercar.navigation

internal data class CarPlusLinkTrip(val cue: NavigationCue, val epoch: Long, val startedAt: Long,
    val guidanceAt: Long, val lanesAt: Long?, val sameRoadJunctionChangedAt: Long?)

/** Native engine token and cue lifetime are updated under one lock. */
internal class CarWithNavigationState {
    // Structured guidance is event driven: unchanged turns stay valid until cancel/reset/close.
    private val store = NavigationCueStore(maxAgeMillis = Long.MAX_VALUE)
    private var counter = 0L
    private var token = 0L
    private var routeGeneration: Long? = null
    private var guidanceMissing = false
    private var replaySampledAt: Long? = null
    private var sourceAt = 0L
    private var routeStartedAt = 0L
    private val trip = CarWithHudTrip()
    // Explicit route boundaries retire the Link path even before the first HUD poll.
    private var joinedLinkEpoch: Long? = null
    private var joinedCarRoute: Long? = null
    private var latestLinkEpoch = 0L
    private var lastCarStopAt = Long.MIN_VALUE
    private var afterSourceReset = false
    private companion object { const val REPLAY_MAX_AGE_MS = 90_000L }
    enum class Transition { MISSING, RESUMED, CANCELLED, ARRIVED }
    @Synchronized fun begin(): Long { token = ++counter; clearRoute(sourceReset = true); return token }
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
                lastCarStopAt = now
                afterSourceReset = false
                if (routeGeneration != null) transition(if (cue.state == 2) Transition.ARRIVED else Transition.CANCELLED)
                clearRoute()
            }
            else -> {
                if (startsRoute || routeGeneration == null) {
                    if (startsRoute && routeGeneration != null && replaySampledAt == null && this.replaySampledAt == null) {
                        lastCarStopAt = now
                        afterSourceReset = false
                    }
                    routeGeneration = NavigationRouteGenerations.next()
                    routeStartedAt = now
                    trip.clear()
                }
                if (guidanceMissing) transition(Transition.RESUMED)
                guidanceMissing = false
                val sampledAt = replaySampledAt ?: now
                sourceAt = sampledAt
                if (store.put(store.generation(), "carwith", cue.copy(routeGeneration = routeGeneration), sampledAt))
                    this.replaySampledAt = replaySampledAt
            }
        }
        return true
    }
    @Synchronized fun reset(sourceToken: Long): Boolean {
        if (!accepts(sourceToken)) return false
        val hadRoute = routeGeneration != null
        clearRoute(sourceReset = true)
        return hadRoute
    }
    @Synchronized fun clear() {
        // NavigationSources.clear also tears down the Link binding. The next
        // session can use its own early guidance and lanes from the outset.
        token = 0
        afterSourceReset = false
        clearRoute()
    }
    private fun clearRoute(sourceReset: Boolean = false) {
        // A transport reset need not restart AMap. Require a fresh pair of
        // matching turns, without permanently blacklisting the live Link path.
        if (sourceReset && routeGeneration != null) {
            afterSourceReset = true
            joinedLinkEpoch = null
            joinedCarRoute = null
        }
        routeGeneration = null
        guidanceMissing = false
        replaySampledAt = null
        trip.clear()
        store.clear()
    }
    private fun replayCurrent(now: Long) = replaySampledAt?.let { it in (now - REPLAY_MAX_AGE_MS)..now } != false
    @Synchronized fun ownedRouteGeneration(now: Long): Long? = routeGeneration.takeIf { replayCurrent(now) }

    @Synchronized fun carPlusSnapshot(now: Long, link: CarPlusLinkTrip?, allowRouteContinuity: Boolean): NavigationCue? {
        val cue = if (replayCurrent(now)) store.snapshot(now) else null
        // A caller can have captured a Link snapshot just before a path/binding switch.
        // Ignore it without revoking the new junction's continuity.
        if (link != null) {
            if (link.epoch < latestLinkEpoch) return cue
            latestLinkEpoch = link.epoch
        }
        val sameLink = link != null && joinedLinkEpoch == link.epoch
        if (cue == null || link == null || replaySampledAt != null || link.startedAt <= lastCarStopAt ||
            afterSourceReset && link.guidanceAt <= routeStartedAt ||
            sameLink && joinedCarRoute != routeGeneration ||
            !sameLink && joinedCarRoute == routeGeneration && sourceAt < link.startedAt) {
            trip.clear()
            return cue
        }
        val laneFloor = if (!afterSourceReset && routeStartedAt - link.startedAt in 0..CAR_PLUS_EARLY_MS)
            link.startedAt else routeStartedAt
        val turn = link.cue.copy(routeGeneration = link.epoch,
            lanes = link.cue.lanes.takeIf { link.lanesAt != null && link.lanesAt >= laneFloor }.orEmpty())
        val joined = trip.enrich(cue, sourceAt, routeStartedAt, turn, link.guidanceAt, now, link.startedAt,
            allowRouteContinuity, canMatchJunction = link.sameRoadJunctionChangedAt?.let { sourceAt > it } != false,
            carPlus = true)
        if (joined.remainingDistanceMeters != null) {
            joinedLinkEpoch = link.epoch
            joinedCarRoute = routeGeneration
        }
        return joined
    }

    @Synchronized fun snapshot(now: Long, link: ClusterRouteObservation? = null,
        allowRouteContinuity: Boolean = false): NavigationCue? {
        val cue = if (replayCurrent(now)) store.snapshot(now) else null
        if (cue == null) { trip.clear(); return null }
        return trip.enrich(cue, sourceAt, routeStartedAt,
            link?.cue?.copy(routeGeneration = link.routeGeneration), link?.guidanceAt, now, link?.confirmedStartedAt,
            allowRouteContinuity = allowRouteContinuity,
            canMatchJunction = link?.sameRoadJunctionChangedAt?.let { sourceAt > it } != false)
    }

}
