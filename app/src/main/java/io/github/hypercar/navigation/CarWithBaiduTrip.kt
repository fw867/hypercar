package io.github.hypercar.navigation

import kotlin.math.abs

/** The protocol owns the turn. A notification has no display identity, so
 * even a matching notification needs an independent live window proof. */
internal class CarWithBaiduTrip {
    class Read(val window: Any, val cue: NavigationCue, val notice: NavigationCue?, val at: Long)
    private var turn: NavigationCue? = null
    private var turnAt = 0L
    private var window: Any? = null
    private var key: String? = null
    private var postedAt = 0L
    private var notice: TimedNavigationCue? = null
    private var pending: Read? = null
    private var total: TimedNavigationCue? = null
    private var nextRead = 0L
    private var attempts = 0
    @Volatile var active = false
        private set
    // The CarWith start message can have zero metres and no maneuver while
    // Baidu is already showing its navigation panel. This never authorizes HUD text.
    @Volatile var guiding = false
        private set

    private fun invalidate() {
        pending = null
        total = null
        notice = null
        attempts = 0
    }

    @Synchronized fun update(cue: NavigationCue?, now: Long, wall: Long) {
        guiding = cue?.routeGeneration != null && (cue.state == 1 || cue.state == 5)
        val live = cue?.takeIf { it.routeGeneration != null && it.state == 1 && it.maneuver != null &&
            it.nextRoad.isNotBlank() && (it.distanceMeters ?: 0) > 0 }
        val old = turn
        if (live == null || old == null || old.routeGeneration != live.routeGeneration ||
            old.maneuver != live.maneuver || old.nextRoad != live.nextRoad ||
            (live.distanceMeters ?: 0) > (old.distanceMeters ?: 0) || now - turnAt !in 0..BaiduRoute.MAX_AGE_MS) {
            invalidate()
            postedAt = wall
            key = null
            window = null
            nextRead = if (live == null || old?.routeGeneration != live.routeGeneration) 0L
                else minOf(nextRead, now + 1_000L)
        } else if (live.distanceMeters != old.distanceMeters) {
            attempts = 0
        }
        turn = live
        active = live != null
        turnAt = now
    }

    private fun bind(owner: Any) {
        if (window !== owner) {
            invalidate()
            key = null
            window = owner
        }
    }

    private fun matches(sample: NavigationCue, live: NavigationCue): Boolean {
        val distance = live.distanceMeters ?: return false
        return sample.state == 1 && sample.maneuver == live.maneuver && sample.nextRoad == live.nextRoad &&
            abs((sample.distanceMeters ?: return false) - distance) <= minOf(30L, distance / 10)
    }

    private fun completeTrip(sample: NavigationCue, live: NavigationCue) =
        matches(sample, live) && (sample.remainingDistanceMeters ?: -1) >= (live.distanceMeters ?: Long.MAX_VALUE) &&
            (sample.estimatedArrivalEpochSeconds ?: 0) > 0

    @Synchronized fun post(owner: Any, id: String, whenMs: Long, sample: NavigationCue?, now: Long, wall: Long,
                           boundAtMillis: Long) {
        val live = turn ?: return
        if (whenMs <= boundAtMillis || whenMs <= postedAt || wall - whenMs !in 0..5_000L) return
        if (sample != null && sample.state != 1) {
            update(null, now, wall)
            return
        }
        if (sample == null || !completeTrip(sample, live)) {
            if (key == id) remove(id, whenMs)
            return
        }
        bind(owner)
        // A proved notification must supersede a window read started earlier too.
        pending = null
        postedAt = whenMs
        key = id
        attempts = 0
        notice = TimedNavigationCue(sample, now - (wall - whenMs))
    }

    @Synchronized fun remove(id: String, whenMs: Long) {
        if (id != key || whenMs < postedAt) return
        postedAt = whenMs
        dropNotices()
    }

    @Synchronized fun dropNotices() {
        if (key == null) return
        key = null
        invalidate()
    }

    @Synchronized fun claim(owner: Any, generation: Long, now: Long): Read? {
        val live = turn ?: return null
        if (generation != live.routeGeneration || now - turnAt !in 0..BaiduRoute.MAX_AGE_MS) return null
        bind(owner)
        if (now < nextRead || attempts >= 3) return null
        val candidate = notice?.takeIf { now - it.updatedAt in 0..5_000L && completeTrip(it.cue, live) }?.cue
        attempts++
        nextRead = now + 2_000L
        return Read(owner, live, candidate, now).also { pending = it }
    }

    @Synchronized fun current(read: Read) = pending === read && window === read.window

    @Synchronized fun finish(read: Read, result: NavigationCue?, now: Long): Boolean {
        if (!current(read)) return false
        pending = null
        val live = turn ?: return false
        if (now - read.at !in 0..1_500L || result == null || !completeTrip(result, live)) return false
        total = TimedNavigationCue(result, now)
        attempts = 0
        nextRead = now + 5_000L
        return true
    }

    @Synchronized fun enrich(owner: Any, cue: NavigationCue, now: Long): NavigationCue {
        if (window !== owner || cue != turn) return cue
        val sample = total?.takeIf { now - it.updatedAt in 0..8_000L }?.cue ?: return cue
        return cue.copy(remainingDistanceMeters = sample.remainingDistanceMeters,
            remainingTimeSeconds = sample.remainingTimeSeconds,
            estimatedArrivalEpochSeconds = sample.estimatedArrivalEpochSeconds, usesMatchedTrip = true)
    }
}
