package io.github.hypercar.navigation

internal const val CAR_PLUS_EARLY_MS = 1_000L

/** Joins real Link trip metadata to the current CarLife turn; never invents trip totals. */
internal class CarWithHudTrip {
    private class Match(val source: NavigationCue, val sourceAt: Long, val linkRoute: Long,
                        val binding: Long?, val linkDistance: Long, val confirmedAt: Long,
                        var lastRemainingMeters: Long)
    private var matched: Match? = null
    val confirmedAt: Long get() = matched?.confirmedAt ?: Long.MIN_VALUE

    private companion object {
        const val JUNCTION_SAMPLE_MAX_AGE_MS = 5_000L
        const val ROUTE_MATCH_MAX_AGE_MS = 30_000L
    }

    fun clear() { matched = null }

    private fun sameJunctionDistance(source: Long?, sourceAt: Long, link: Long?, linkAt: Long?): Boolean {
        if (source == null || link == null || linkAt == null || source !in 0..0xffff_ffffL || link !in 0..0xffff_ffffL) return false
        val difference = kotlin.math.abs(source - link)
        if (difference <= 5 || minOf(source, link) == 0L && difference <= 10) return true
        // The two publishers sample independently. Only allow additional distance in
        // the direction of travel, with fresh samples and a bounded allowance.
        val newerIsCloser = if (sourceAt > linkAt) source < link else link < source
        val skewMillis = kotlin.math.abs(sourceAt - linkAt)
        return newerIsCloser && difference <= 5 + minOf(15L, skewMillis / 50)
    }

    fun enrich(source: NavigationCue, sourceAt: Long, routeStartedAt: Long,
        link: NavigationCue?, linkAt: Long?, now: Long, linkBinding: Long? = null,
        allowRouteContinuity: Boolean = false, canMatchJunction: Boolean = true, carPlus: Boolean = false): NavigationCue {
        val sourceRoute = source.routeGeneration
        val linkRoute = link?.routeGeneration
        val linkDistance = link?.distanceMeters
        val remaining = link?.remainingDistanceMeters
        if (source.state != 1 || sourceRoute == null || source.maneuver == null || linkRoute == null ||
            link.state != 1 || linkAt == null || now - linkAt !in 0..JUNCTION_SAMPLE_MAX_AGE_MS ||
            linkAt < routeStartedAt && !(carPlus && linkBinding != null && routeStartedAt - linkBinding in 0..CAR_PLUS_EARLY_MS) ||
            linkDistance == null || remaining == null || remaining !in linkDistance..0xffff_ffffL ||
            link.estimatedArrivalEpochSeconds?.let { it > 0 } != true) {
            clear()
            return source
        }

        val previous = matched
        val sameRoute = previous != null && previous.source.routeGeneration == sourceRoute &&
            previous.linkRoute == linkRoute && previous.binding == linkBinding
        // CarWith only emits changes. A fresh Link repeat while stopped can
        // reaffirm exactly the distance pair we already observed together.
        val repeated = sameRoute && previous.sourceAt == sourceAt &&
            previous.source == source && previous.linkDistance == linkDistance
        val compatible = source.maneuver == link.maneuver || carPlus && link.maneuver == null &&
            source.distanceMeters?.let { it in 0..0xffff_ffffL && kotlin.math.abs(it - linkDistance) <= 5 } == true
        val matchingTurn = canMatchJunction && compatible && source.nextRoad.isNotBlank() &&
            source.nextRoad == link.nextRoad && (repeated || now - sourceAt in 0..JUNCTION_SAMPLE_MAX_AGE_MS &&
                sameJunctionDistance(source.distanceMeters, sourceAt, linkDistance, linkAt))
        if (matchingTurn) {
            matched = Match(source, sourceAt, linkRoute, linkBinding, linkDistance, maxOf(sourceAt, linkAt), remaining)
        } else if (allowRouteContinuity && sameRoute && linkBinding != null &&
            now - previous.confirmedAt in 0..ROUTE_MATCH_MAX_AGE_MS &&
            source.distanceMeters?.let { remaining in it..previous.lastRemainingMeters } == true) {
            // Both streams still identify the matched route. Link contributes only fresh trip-wide fields.
            previous.lastRemainingMeters = remaining
        } else {
            clear()
            return source
        }
        return source.copy(estimatedArrivalEpochSeconds = link.estimatedArrivalEpochSeconds,
            remainingDistanceMeters = remaining, remainingTimeSeconds = link.remainingTimeSeconds,
            currentRoad = if (matchingTurn) link.currentRoad else source.currentRoad,
            hudSignal = link.hudSignal?.takeIf { matchingTurn && it.observedAt >= routeStartedAt },
            lanes = if (carPlus && matchingTurn) link.lanes else source.lanes,
            upcomingManeuver = link.upcomingManeuver?.takeIf { upcoming ->
                matchingTurn && source.distanceMeters?.let { it + upcoming.distanceFromPreviousMeters <= remaining } == true
            })
    }
}
