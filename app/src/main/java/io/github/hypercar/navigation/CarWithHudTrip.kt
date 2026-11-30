package io.github.hypercar.navigation

/** Joins real Link trip metadata to the current CarLife turn; never invents trip totals. */
internal class CarWithHudTrip {
    private data class Match(val source: Long, val link: Long, val binding: Long?)
    private var matched: Match? = null

    fun clear() { matched = null }

    fun enrich(source: NavigationCue, sourceAt: Long, routeStartedAt: Long,
        link: NavigationCue?, linkAt: Long?, now: Long, linkBinding: Long? = null): NavigationCue {
        val sourceRoute = source.routeGeneration
        val linkRoute = link?.routeGeneration
        val matchingTurn = source.state == 1 && link?.state == 1 && source.maneuver != null &&
            source.maneuver == link.maneuver && source.nextRoad.isNotBlank() && source.nextRoad == link.nextRoad &&
            source.distanceMeters != null && link.distanceMeters != null &&
            kotlin.math.abs(source.distanceMeters - link.distanceMeters) <= 5
        val fresh = linkAt != null && linkAt >= routeStartedAt && now - linkAt in 0..5000
        val complete = link?.estimatedArrivalEpochSeconds?.let { it > 0 } == true &&
            link.remainingDistanceMeters?.let { it in 0..0xffff_ffffL && it >= (link.distanceMeters ?: Long.MAX_VALUE) } == true
        if (sourceRoute == null || linkRoute == null || !matchingTurn || !fresh || !complete) {
            clear()
            return source
        }
        val match = Match(sourceRoute, linkRoute, linkBinding)
        if (matched != match) {
            clear()
            // A previous route/binding's cached turn cannot attest to a new CarWith route.
            if (sourceAt > now || now - sourceAt > 5000) return source
            matched = match
        }
        return source.copy(estimatedArrivalEpochSeconds = link!!.estimatedArrivalEpochSeconds,
            remainingDistanceMeters = link.remainingDistanceMeters, remainingTimeSeconds = link.remainingTimeSeconds,
            currentRoad = link.currentRoad)
    }
}
