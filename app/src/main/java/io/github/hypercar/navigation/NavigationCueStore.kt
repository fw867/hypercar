package io.github.hypercar.navigation

internal data class TimedNavigationCue(val cue: NavigationCue, val updatedAt: Long)

internal data class AmapNotificationScope(val groupKey: String, val channelId: String)

/** A removed notification or a late callback from a previous session cannot revive an old arrow. */
internal class NavigationCueStore(private val maxAgeMillis: Long = 90_000L) {
    private data class Entry(
        val key: String, val sample: TimedNavigationCue, val routeGeneration: Long?, val notificationPostTime: Long?,
        val scope: AmapNotificationScope?,
    )
    private data class PostedRestriction(
        val key: String, val scope: AmapNotificationScope?, val postTime: Long, val updatedAt: Long,
        val rule: AmapTurnRestriction,
    )
    private data class NotificationGuidance(val cue: NavigationCue, val furthestDistance: Long?) {
        fun sameTurn(other: NavigationCue): Boolean =
            cue.maneuver == other.maneuver && cue.instruction == other.instruction && cue.nextRoad == other.nextRoad

        fun startsFarther(other: NavigationCue): Boolean {
            val before = furthestDistance ?: return false
            val after = other.distanceMeters ?: return false
            return after - before >= maxOf(100, before / 2)
        }

        fun coversDistance(other: NavigationCue): Boolean =
            furthestDistance?.let { limit -> other.distanceMeters?.let { it <= limit } } == true
    }
    private data class RetiredNotification(
        val postTime: Long, val removed: Boolean, val endedGuidance: NotificationGuidance? = null,
    )
    private var generation = 0L
    private var entry: Entry? = null
    private var disconnectedEntry: Entry? = null
    private var lastExplicitRouteEnd = 0L
    private var routeStartedAt: Long? = null
    private var routeUpdatedAt = Long.MIN_VALUE
    private var notificationPostTime = Long.MIN_VALUE
    private var guidanceKey: String? = null
    private var confirmedStartedAt: Long? = null
    private var guidanceGeneration: Long? = null
    private var endedRouteStartedAt: Long? = null
    private var endedRouteGuidanceAt: Long? = null
    private var currentRouteObserved = false
    private var removedAt: Long? = null
    private var previousRouteRemovedAt: Long? = null
    private var notificationGuidance: NotificationGuidance? = null
    private var previousNotificationGuidance: NotificationGuidance? = null
    private val retiredNotificationKeys = LinkedHashMap<String, RetiredNotification>()
    private val postedRestrictions = mutableSetOf<PostedRestriction>()

    @Synchronized fun generation(): Long = generation

    @Synchronized fun applyAmapNotice(
        generation: Long, key: String, postTime: Long, updatedAt: Long, now: Long,
        notice: AmapNavigationNotice, fromActiveSnapshot: Boolean, scope: AmapNotificationScope? = null,
    ): Boolean {
        if (generation != this.generation || now - updatedAt !in 0..maxAgeMillis) return false
        postedRestrictions.removeAll { now - it.updatedAt > maxAgeMillis }
        if (key !in retiredNotificationKeys) {
            for (rule in notice.restrictions) postedRestrictions += PostedRestriction(key, scope, postTime, updatedAt, rule)
        }
        // An active-notification snapshot is read newest first. Retain the warning's
        // post time across reconnects even when Android has already removed it.
        if (entry?.let(::isProhibited) == true) entry = null
        if (disconnectedEntry?.let(::isProhibited) == true) disconnectedEntry = null
        val cue = notice.cue
        if (cue == null) {
            // Warning-only posts invalidate matching arrows above. They do not replace
            // an earlier turn on the same key when the warning refers to another junction.
            if (!notice.warningOnly) {
                hideSample(key, postTime)
                return false
            }
            val retained = disconnectedEntry?.takeIf { fromActiveSnapshot && it.key == key && it.scope == scope }
            val retainedPostTime = retained?.notificationPostTime ?: return false
            return postTime >= retainedPostTime &&
                restoreActiveNotification(generation, key, retained.sample.cue, retainedPostTime, now, scope)
        }
        if (isProhibited(cue, key, scope, postTime)) return false
        return fromActiveSnapshot && restoreActiveNotification(generation, key, cue, postTime, now, scope) ||
            put(generation, key, cue, updatedAt, postTime, scope)
    }

    private fun isProhibited(entry: Entry): Boolean =
        entry.notificationPostTime?.let { isProhibited(entry.sample.cue, entry.key, entry.scope, it) } == true

    private fun isProhibited(cue: NavigationCue, key: String, scope: AmapNotificationScope?, postTime: Long): Boolean {
        return cue.state == 1 && postedRestrictions.any { warning ->
            val sameNotification = key == warning.key
            warning.rule.matches(cue, sameNotification) &&
                (sameNotification && postTime <= warning.postTime ||
                    scope != null && scope == warning.scope && postTime < warning.postTime)
        }
    }

    @Synchronized fun put(
        generation: Long, key: String, cue: NavigationCue, updated: Long,
        postTime: Long? = null, scope: AmapNotificationScope? = null,
    ): Boolean {
        // Notifications can replay an earlier post. A stamped cue comes from the ordered
        // CarWith worker and can legitimately follow stop/restart in the same clock tick.
        if (generation != this.generation || updated < routeUpdatedAt ||
            (updated == routeUpdatedAt && cue.routeGeneration == null && postTime == null) ||
            (postTime != null && postTime <= notificationPostTime)) return false
        val retired = retiredNotificationKeys[key]
        if (postTime != null && retired != null) {
            // Android can deliver a newer post for the outgoing key after its replacement.
            // A same-key explicit end can establish a boundary before Android removes the instance.
            val restarting = !currentRouteObserved || removalBoundary(updated) != null
            val ended = retired.endedGuidance
            val differentGuidance = ended?.let { !it.sameTurn(cue) || it.startsFarther(cue) } == true
            if (cue.state != 1 || postTime <= retired.postTime || !restarting ||
                (!retired.removed && !differentGuidance)) return false
        }
        val oldGuidance = notificationGuidance
        if (postTime != null && key == guidanceKey && cue.state == 1) {
            val outgoing = previousNotificationGuidance
            if (outgoing?.sameTurn(cue) == true && oldGuidance != null &&
                (!oldGuidance.sameTurn(cue) || outgoing.coversDistance(cue) && outgoing.startsFarther(oldGuidance.cue))) return false
        }
        if (postTime != null && retired != null) {
            retiredNotificationKeys.remove(key)
        }
        val priorGeneration = guidanceGeneration ?: entry?.routeGeneration
        when (cue.state) {
            1, 5 -> {
                val boundary = removalBoundary(updated)
                if (boundary != null) previousRouteRemovedAt = boundary
                if (routeStartedAt == null || boundary != null) routeStartedAt = updated
                val newGuidance = guidanceKey != key || boundary != null
                if (newGuidance) {
                    if (postTime != null && guidanceKey != key) {
                        guidanceKey?.let { retireNotification(it, notificationPostTime, removedAt != null) }
                    }
                    confirmedStartedAt = updated
                    guidanceGeneration = NavigationRouteGenerations.next()
                    notificationGuidance = null
                    previousNotificationGuidance = retired?.endedGuidance
                }
                if (postTime != null && cue.state == 1) {
                    val continuousTurn = !newGuidance && oldGuidance?.sameTurn(cue) == true
                    if (!newGuidance && oldGuidance != null && !continuousTurn) previousNotificationGuidance = null
                    val furthest = oldGuidance?.furthestDistance?.takeIf { continuousTurn }
                    notificationGuidance = NotificationGuidance(cue,
                        cue.distanceMeters?.let { maxOf(it, furthest ?: it) } ?: furthest)
                }
                guidanceKey = key
                removedAt = null
                currentRouteObserved = true
            }
            0, 2 -> if (routeStartedAt != null) {
                lastExplicitRouteEnd = updated
                endedRouteStartedAt = confirmedStartedAt
                endedRouteGuidanceAt = routeUpdatedAt
                if (postTime != null) {
                    val endedGuidance = notificationGuidance
                    guidanceKey?.let { retireNotification(it, notificationPostTime, removedAt != null && it != key, endedGuidance) }
                    retireNotification(key, postTime, false, endedGuidance.takeIf { key == guidanceKey })
                }
                routeStartedAt = null
                guidanceKey = null
                notificationGuidance = null
                previousNotificationGuidance = null
                confirmedStartedAt = null
                guidanceGeneration = null
                currentRouteObserved = false
                removedAt = null
            }
        }
        routeUpdatedAt = updated
        if (postTime != null) notificationPostTime = postTime
        disconnectedEntry = null
        entry = Entry(key, TimedNavigationCue(cue, updated), cue.routeGeneration ?: guidanceGeneration ?: priorGeneration, postTime, scope)
        return true
    }

    @Synchronized fun remove(key: String, postTime: Long? = null, at: Long? = null) {
        if (key == guidanceKey && postTime != null && postTime >= notificationPostTime) {
            removedAt = removedAt ?: at ?: routeUpdatedAt
        }
        val retired = retiredNotificationKeys[key]
        if (postTime != null && retired != null && postTime >= retired.postTime) {
            retiredNotificationKeys[key] = retired.copy(postTime = postTime, removed = true)
        }
        hideSample(key, postTime)
    }

    private fun hideSample(key: String, postTime: Long?) {
        if (key == guidanceKey && postTime != null) notificationPostTime = maxOf(notificationPostTime, postTime)
        val disconnected = disconnectedEntry
        if (disconnected?.key == key && (postTime == null || disconnected.notificationPostTime?.let { postTime >= it } == true)) {
            disconnectedEntry = null
        }
        val sample = entry?.takeIf { it.key == key } ?: return
        if (postTime != null && sample.notificationPostTime?.let { it > postTime } == true) return
        if (postTime != null) notificationPostTime = maxOf(notificationPostTime, postTime)
        entry = null
    }

    private fun removalBoundary(updated: Long): Long? = removedAt?.takeIf { updated - it >= NOTIFICATION_HANDOFF_MS }

    private fun retireNotification(key: String, postTime: Long, removed: Boolean, endedGuidance: NotificationGuidance? = null) {
        retiredNotificationKeys.remove(key)
        retiredNotificationKeys[key] = RetiredNotification(postTime, removed, endedGuidance)
        if (retiredNotificationKeys.size > 16) retiredNotificationKeys.remove(retiredNotificationKeys.keys.first())
    }
    @Synchronized fun clear() {
        generation++
        entry = null
        disconnectedEntry = null
        currentRouteObserved = false
        removedAt = null
    }

    @Synchronized fun disconnectListener() {
        val active = entry?.takeIf { it.notificationPostTime != null && (it.sample.cue.state == 1 || it.sample.cue.state == 5) }
            ?: disconnectedEntry
        clear()
        disconnectedEntry = active
    }

    @Synchronized fun restoreActiveNotification(
        generation: Long, key: String, cue: NavigationCue, postTime: Long, now: Long, scope: AmapNotificationScope? = null,
    ): Boolean {
        val active = disconnectedEntry ?: return false
        if (generation != this.generation || active.key != key || active.notificationPostTime != postTime ||
            postTime != notificationPostTime || cue != active.sample.cue || now - active.sample.updatedAt !in 0..maxAgeMillis) return false
        entry = active.copy(scope = scope)
        disconnectedEntry = null
        currentRouteObserved = true
        return true
    }

    @Synchronized fun finishActiveSnapshot(generation: Long) {
        if (generation == this.generation) disconnectedEntry = null
    }
    @Synchronized fun explicitRouteEnd(): Long = lastExplicitRouteEnd
    @Synchronized fun clusterRoute(now: Long): ClusterRouteObservation {
        val sample = timedSnapshot(now)
        return ClusterRouteObservation(sample?.cue, routeStartedAt, lastExplicitRouteEnd.takeIf { it != 0L },
            endedRouteStartedAt = endedRouteStartedAt,
            guidanceAt = routeUpdatedAt.takeIf { sample != null || currentRouteObserved },
            confirmedStartedAt = confirmedStartedAt.takeIf { currentRouteObserved },
            routeGeneration = entry?.routeGeneration ?: guidanceGeneration.takeIf { currentRouteObserved },
            endedRouteGuidanceAt = endedRouteGuidanceAt, removedAt = removedAt,
            previousRouteRemovedAt = previousRouteRemovedAt)
    }
    @Synchronized fun timedSnapshot(now: Long): TimedNavigationCue? =
        entry?.sample?.takeIf { now - it.updatedAt in 0..maxAgeMillis }

    fun snapshot(now: Long): NavigationCue? = timedSnapshot(now)?.cue
}
