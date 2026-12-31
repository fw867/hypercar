package io.github.hypercar.navigation

import io.github.hypercar.carui.MapProvider

internal const val LINK_GUIDANCE_MAX_AGE_MS = 15_000L

// A video ticket can change while the native turn stays active. Only a cue
// that actually consumed the Link proof depends on the observed window.
internal inline fun NavigationCue.withCurrentHudProof(current: () -> Boolean): NavigationCue? =
    takeIf { projectedHudSource == null || current() }

internal fun NavigationCue.isCompleteLinkGuidance(): Boolean {
    val meters = distanceMeters ?: return false
    return isUsableInstrumentGuidance() && estimatedArrivalEpochSeconds?.let { it > 0 } == true &&
        remainingDistanceMeters?.let { it in meters..0xffff_ffffL } == true
}

// The receipt authorizes the table for a route/window. Only its lifetime can be renewed.
internal fun linkLanesFresh(now: Long, received: Long?, confirmed: Long?, maxAge: Long = LINK_GUIDANCE_MAX_AGE_MS): Boolean {
    if (received == null || received > now) return false
    return now - maxOf(received, confirmed ?: received) in 0..maxAge
}

internal data class CarPlusLinkTrip(val cue: NavigationCue, val epoch: Long, val startedAt: Long,
    val guidanceAt: Long, val lanesAt: Long?, val sameRoadJunctionChangedAt: Long?, val crossedAt: Long? = null,
    val selectedFromEpoch: Long? = null, val lanesConfirmedAt: Long? = null) {
    fun currentLanes(now: Long, start: Long, after: Long, carPlus: Boolean, maxAge: Long = LINK_GUIDANCE_MAX_AGE_MS) =
        cue.lanes.takeIf { lanesAt != null && lanesAt >= start && lanesAt > after &&
            linkLanesFresh(now, lanesAt, if (carPlus) lanesConfirmedAt else null, maxAge) }.orEmpty()
}

/** Native engine token and cue lifetime are updated under one lock. */
internal class CarWithNavigationState {
    // Structured guidance is event driven: unchanged turns stay valid until cancel/reset/close.
    private val store = NavigationCueStore(maxAgeMillis = Long.MAX_VALUE)
    private var counter = 0L
    private var token = 0L
    private var routeGeneration: Long? = null
    private var lastLinkRetryRoute: Long? = null
    private var missingSince: Long? = null
    private val guidanceMissing get() = missingSince != null
    private var replaySampledAt: Long? = null
    private var sourceAt = 0L
    private var routeStartedAt = 0L
    private val trip = CarWithHudTrip()
    // Cluster polling must neither seed nor erase the HUD-only distance match.
    private val systemTrip = CarWithHudTrip(systemHud = true)
    private var lastHudResult = ""
    private var nextHudDiagnostic = 0L
    private var lastCarPlusGap: String? = null
    private var carPlusGapAt = 0L
    private var reportedCarPlusRoute: Long? = null
    // Explicit route boundaries retire the Link path even before the first HUD poll.
    private var joinedLinkEpoch: Long? = null
    private var joinedCarRoute: Long? = null
    private var latestLinkEpoch = 0L
    private var latestLinkAt = Long.MIN_VALUE
    // A replan can retire a verified sample before the HUD reader regains
    // this monitor, even in the same millisecond as the old turn.
    private var carPlusRevision = 0L
    private var joinedAt = Long.MIN_VALUE
    // Window changes invalidate live trip/lanes and restart evidence. Neither
    // they nor a verbatim gateway replay can resurrect a disproved flag.
    private class DestinationMatch(val epoch: Long, val confirmedAt: Long) {
        var withdrawn: NavigationCue? = null
        var withdrawnAt = Long.MIN_VALUE
    }
    private var destinationMatch: DestinationMatch? = null
    private var restartEpoch: Long? = null
    private var consumedCrossing = Long.MIN_VALUE
    private var lastCarStopAt = Long.MIN_VALUE
    private var afterSourceReset = false
    private companion object { const val REPLAY_MAX_AGE_MS = 90_000L }
    enum class Transition { MISSING, RESUMED, CANCELLED, ARRIVED }
    private var mapPackage: String? = null
    private var amapWindow: Long? = null
    // Link can stay bound across engine resets. Fence both matched and standalone
    // guidance by the last transport/window boundary, using Binder receipt time.
    private var linkAfter = Long.MIN_VALUE
    private val xiaomiTrip = CarWithHudTrip()
    private var xiaomiMatchedEpoch: Long? = null
    private var retiredHudEpoch = Long.MIN_VALUE
    private var seenHudEpoch = Long.MIN_VALUE
    private var linkHudEpoch: Long? = null
    private var linkHudAt = Long.MIN_VALUE
    private var linkHudRoute: Long? = null
    private var liveTurnAt = Long.MIN_VALUE
    private var carPlusStopped = false
    @Volatile var mapRevision = 0L
        private set

    // Discovery can briefly lose the window or move the same app to a new
    // display. Only a verified change of app retires the gateway's turn.
    @Synchronized fun observeMap(pkg: String, now: Long, window: Long? = null): Boolean {
        val previous = mapPackage
        mapPackage = pkg
        if (previous == pkg && amapWindow == window) return false
        amapWindow = window
        if (window != null) {
            linkAfter = now
            trip.clear()
            joinedAt = Long.MIN_VALUE
            restartEpoch = null
        }
        xiaomiTrip.clear()
        // Card/fullscreen can replace the surface without changing the gateway
        // route. Only the HUD fallback needs a sample from this new window.
        if (previous == pkg) return false
        if (previous == null) {
            // The first window may arrive after Link already matched an early turn.
            if (!allowsAmapLink()) {
                trip.clear()
                systemTrip.clear()
                joinedLinkEpoch = null
                joinedCarRoute = null
                restartEpoch = null
            }
            return false
        }
        mapRevision++
        lastCarStopAt = now
        clearRoute(sourceReset = true)
        return true
    }
    @Synchronized fun begin(now: Long = Long.MIN_VALUE): Long {
        token = ++counter
        linkAfter = now
        mapPackage = null
        amapWindow = null
        carPlusStopped = false
        clearRoute(sourceReset = true)
        return token
    }
    @Synchronized fun accepts(sourceToken: Long): Boolean = sourceToken != 0L && sourceToken == token
    @Synchronized fun update(sourceToken: Long, cue: NavigationCue?, now: Long, startsRoute: Boolean = false,
        replaySampledAt: Long? = null, expectedMap: Long = mapRevision,
        transition: (Transition) -> Unit = {}): Boolean {
        if (!accepts(sourceToken) || expectedMap != mapRevision) return false
        // Replays seed an empty transport only. Reject them before changing the route
        // generation or the store's timestamp check could leave the two out of sync.
        if (replaySampledAt != null && (cue == null || routeGeneration != null ||
                replaySampledAt <= lastCarStopAt || replaySampledAt !in (now - REPLAY_MAX_AGE_MS)..now)) return false
        when {
            cue == null -> {
                if (routeGeneration != null && !guidanceMissing) {
                    missingSince = now
                    transition(Transition.MISSING)
                }
            }
            cue.state == 0 || cue.state == 2 -> {
                lastCarStopAt = now
                carPlusStopped = true
                afterSourceReset = false
                if (routeGeneration != null || linkHudRoute != null)
                    transition(if (cue.state == 2) Transition.ARRIVED else Transition.CANCELLED)
                clearRoute()
            }
            else -> {
                val liveTurn = replaySampledAt == null && cue.hasTurn()
                if (startsRoute || routeGeneration == null) {
                    if (startsRoute && liveTurn && linkHudRoute != null) retireLinkHud()
                    restartEpoch = null
                    if (startsRoute && routeGeneration != null && liveTurn && this.replaySampledAt == null) {
                        if (!guidanceMissing && joinedCarRoute == routeGeneration && now - joinedAt in 0..5_000)
                            restartEpoch = joinedLinkEpoch
                        lastCarStopAt = now
                        afterSourceReset = false
                    }
                    routeGeneration = NavigationRouteGenerations.next()
                    routeStartedAt = now
                    trip.clear()
                    xiaomiTrip.clear()
                    xiaomiMatchedEpoch = null
                    systemTrip.clear()
                }
                if (guidanceMissing) transition(Transition.RESUMED)
                missingSince = null
                val sampledAt = replaySampledAt ?: now
                val report = cue.copy(routeGeneration = routeGeneration)
                // The gateway can keep counting down the old destination while
                // Link replans. A distance tick neither breaks the match before
                // withdrawal nor proves a new destination after it.
                val sameDestination = destinationMatch != null && liveTurn &&
                    report.maneuver == NavigationTurn.DESTINATION.wireType && store.snapshot(now)?.let {
                        it.routeGeneration == report.routeGeneration && it.maneuver == report.maneuver &&
                            it.nextRoad == report.nextRoad
                    } == true
                if (store.put(store.generation(), "carwith", report, sampledAt)) {
                    sourceAt = sampledAt
                    if (!sameDestination) destinationMatch = null
                    this.replaySampledAt = replaySampledAt
                    if (liveTurn) {
                        carPlusStopped = false
                        // A disproved flag can be replayed throughout a replan.
                        // Its new receipt time is evidence for a future match,
                        // not a reason to evict the current Link-only turn.
                        if (destinationMatch?.withdrawn == null) {
                            liveTurnAt = now
                            linkHudRoute = null
                        }
                    }
                }
            }
        }
        return true
    }
    @Synchronized fun reset(sourceToken: Long, now: Long = Long.MIN_VALUE, invalidateMap: () -> Unit = {}): Boolean {
        if (!accepts(sourceToken)) return false
        linkAfter = now
        mapPackage = null
        amapWindow = null
        mapRevision++
        invalidateMap()
        val hadRoute = routeGeneration != null || linkHudRoute != null
        clearRoute(sourceReset = true)
        return hadRoute
    }
    @Synchronized fun clear() {
        // NavigationSources.clear also tears down the Link binding. The next
        // session can use its own early guidance and lanes from the outset.
        token = 0
        mapPackage = null
        amapWindow = null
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
        destinationMatch = null
        liveTurnAt = Long.MIN_VALUE
        retireLinkHud()
        restartEpoch = null
        missingSince = null
        replaySampledAt = null
        trip.clear()
        systemTrip.clear()
        lastHudResult = ""
        nextHudDiagnostic = 0L
        lastCarPlusGap = null
        reportedCarPlusRoute = null
        store.clear()
    }
    private fun retireLinkHud() {
        // A native engine restart can keep the same Link service alive. A
        // later packet on a retired route cannot prove a new navigation.
        retiredHudEpoch = seenHudEpoch
        linkHudEpoch = null
        linkHudAt = Long.MIN_VALUE
        linkHudRoute = null
        xiaomiTrip.clear()
        xiaomiMatchedEpoch = null
    }
    private fun replayCurrent(now: Long) = replaySampledAt?.let { it in (now - REPLAY_MAX_AGE_MS)..now } != false

    // Keep the last verified app across brief card/fullscreen gaps. A missing
    // binding alone is not evidence that the user switched back to AMap.
    @Synchronized fun allowsAmapLink() = mapPackage == null || mapPackage == MapProvider.AMAP.packageName

    @Synchronized fun gatewaySnapshot(now: Long): NavigationCue? =
        if (replayCurrent(now)) destinationMatch?.withdrawn ?: store.snapshot(now) else null

    @Synchronized fun liveGatewayTurn(now: Long): NavigationCue? =
        if (replaySampledAt == null && !guidanceMissing && routeGeneration != null)
            gatewaySnapshot(now)?.takeIf { it.routeGeneration == routeGeneration } else null
    @Synchronized fun ownedRouteGeneration(now: Long): Long? = routeGeneration.takeIf { replayCurrent(now) }

    // A replay, a change of road or another distance update is not a new navigation start.
    @Synchronized fun linkRetryCandidate(now: Long): Long? {
        val route = routeGeneration ?: return null
        if (route == lastLinkRetryRoute || !linkRetryCurrent(route, now)) return null
        return route
    }

    // Commit only when the reader can actually start a bind on the main thread.
    @Synchronized fun claimLinkRetry(sourceToken: Long, route: Long, now: Long): Boolean {
        if (!accepts(sourceToken) || linkRetryCandidate(now) != route) return false
        lastLinkRetryRoute = route
        return true
    }

    @Synchronized fun linkRetryCurrent(route: Long, now: Long): Boolean {
        if (routeGeneration != route || !allowsAmapLink() || now - sourceAt !in 0L..5_000L) return false
        val turn = liveGatewayTurn(now) ?: return false
        return turn.hasTurn() && (turn.distanceMeters ?: 0L) > 0L
    }

    private fun NavigationCue.hasTurn() = isUsableInstrumentGuidance() && distanceMeters != null

    private fun NavigationCue.matchedHud(link: CarPlusLinkTrip?, carPlus: Boolean) = copy(usesMatchedTrip = true,
        hudSignal = hudSignal?.takeIf { it.observedAt > linkAfter },
        projectedHudSource = if (remainingDistanceMeters != null && link != null)
            ProjectedHudSource(amapWindow, link.epoch, carPlus) else null)

    // A Link-only route needs the same grant for lane publication on both
    // providers, even if the resource poll runs before the HUD reader.
    // Do not run the native turn matcher (or consume its crossing) on this poll.
    fun projectedHudOwner(now: Long, sample: CarPlusLinkTrip?, window: Long?, carPlus: Boolean,
        current: () -> Boolean = { true }, log: (String) -> Unit = {}): Long? {
        val revision: Long
        val cue = synchronized(this) {
            if (!allowsAmapLink()) return ownedRouteGeneration(now)
            if (liveGatewayTurn(now)?.hasTurn() == true) return routeGeneration
            if (carPlus && canRecheckDestination(sample)) return null
            revision = carPlusRevision
            selectProjectedHud(now, sample, window, continuity = false, carPlus = carPlus, log = log, reportGap = false)
        }
        val verified = cue?.withCurrentHudProof(current) ?: return null
        if (verified.projectedHudSource?.carPlus == true) synchronized(this) {
            if (revision != carPlusRevision || window != amapWindow || verified.routeGeneration != linkHudRoute) return null
        }
        return verified.routeGeneration
    }

    private fun carPlusGap(reason: String, sample: CarPlusLinkTrip?, now: Long, log: (String) -> Unit) {
        if (sample == null && linkHudRoute == null && lastCarPlusGap == null) return
        if (lastCarPlusGap != null && now - carPlusGapAt < (if (reason == lastCarPlusGap) 10_000L else 500L)) return
        lastCarPlusGap = reason
        carPlusGapAt = now
        log("HUD-LINK: Car+ fallback=waiting reason=$reason epoch=${sample?.epoch} ageMs=${sample?.let { now - it.guidanceAt }}")
    }

    // Neither fallback writes to the gateway store or instrument video overlay.
    // The caller supplies a ticket only for the active provider's verified AMap window.
    fun projectedHudSnapshot(now: Long, sample: CarPlusLinkTrip?, window: Long?,
        continuity: Boolean = false, carPlus: Boolean = false, current: () -> Boolean = { true },
        log: (String) -> Unit = {}): NavigationCue? {
        val gatewayReport: NavigationCue?
        val recheck: Boolean
        val revision: Long
        val candidate = synchronized(this) {
            revision = carPlusRevision
            recheck = carPlus && canRecheckDestination(sample)
            if (recheck) {
                // Only the HUD reader can reverse a withdrawal. Defer even
                // running the mutable matcher until the window proof succeeds.
                if (window != amapWindow || sample == null || sample.guidanceAt <= linkAfter ||
                    !allowsAmapLink() || guidanceMissing) return null
                val report = store.snapshot(now) ?: return null
                gatewayReport = report
                return@synchronized report.copy(projectedHudSource = ProjectedHudSource(window, sample.epoch, carPlus = true))
            }
            val selected = selectProjectedHud(now, sample, window, continuity, carPlus, log, reportGap = true)
                ?: return null
            gatewayReport = if (carPlus && selected.usesMatchedTrip && selected.projectedHudSource != null)
                liveGatewayTurn(now) else null
            selected
        }
        val cue = candidate.withCurrentHudProof(current) ?: return null
        val proof = cue.projectedHudSource
        // The window check can run outside this monitor. A lane-owner poll or
        // a candidate rejected by the window check must not consume recovery.
        if (carPlus && proof?.carPlus == true) synchronized(this) {
            if (revision != carPlusRevision || proof.window != amapWindow) return null
            if (recheck) {
                if (store.snapshot(now) !== gatewayReport || !canRecheckDestination(sample) || guidanceMissing ||
                    !allowsAmapLink() || sample == null || sample.guidanceAt <= linkAfter) return null
                return linkedSnapshot(now, sample, continuity, trip, verifiedDestination = gatewayReport)
                    ?.matchedHud(sample, carPlus = true)
            }
            // Each accepted native update has its own immutable report, even
            // for two turns on the same road in one elapsedRealtime tick.
            if (cue.usesMatchedTrip) return cue.takeIf {
                it.routeGeneration == routeGeneration && gatewayReport != null && liveGatewayTurn(now) === gatewayReport
            }
            if (proof.linkEpoch != linkHudEpoch ||
                cue.routeGeneration != linkHudRoute || sample?.guidanceAt != linkHudAt ||
                lastCarPlusGap != null && now < carPlusGapAt) return null
            if (reportedCarPlusRoute != linkHudRoute) {
                reportedCarPlusRoute = linkHudRoute
                log("HUD: Car+ source=amap_link reason=no_valid_gateway_turn " +
                    "window=verified route=$linkHudRoute lanes=${cue.lanes.size}")
            }
            if (lastCarPlusGap != null) {
                val received = sample?.lanesAt
                val laneState = when {
                    cue.lanes.isNotEmpty() -> "current"
                    received == null -> "missing"
                    received <= linkAfter -> "before_window"
                    else -> "not_current"
                }
                log("HUD-LINK: Car+ fallback=resumed after=$lastCarPlusGap epoch=${proof.linkEpoch} " +
                    "laneState=$laneState lanes=${cue.lanes.size}")
                lastCarPlusGap = null
            }
        }
        return cue
    }

    // Called under this monitor by both the owner's poll and the HUD reader.
    private fun selectProjectedHud(now: Long, sample: CarPlusLinkTrip?, window: Long?,
        continuity: Boolean, carPlus: Boolean, log: (String) -> Unit, reportGap: Boolean): NavigationCue? {
        if (token == 0L || !allowsAmapLink()) return null
        // Ownership can be polled while a HUD reader is verifying its window outside this lock.
        val reportCarPlusGap = carPlus && reportGap
        val gateway = gatewaySnapshot(now)
        val validGateway = replaySampledAt == null && !guidanceMissing && gateway?.hasTurn() == true
        // Keep a single missing gateway update tolerable. Once Link has actually
        // replaced it, never resurrect that old arrow on a path/window gap.
        val retained = gateway?.takeIf { validGateway || linkHudRoute == null && it.hasTurn() }
            ?.copy(usesMatchedTrip = true)
        if (reportCarPlusGap && validGateway) lastCarPlusGap = null
        if (window != amapWindow) {
            if (reportCarPlusGap && retained == null) carPlusGap(if (sample == null) "no_live_sample" else "window_changed", sample, now, log)
            return if (window == null || validGateway) retained else null
        }
        if (carPlus && carPlusStopped) {
            if (reportCarPlusGap) carPlusGap("gateway_stopped", sample, now, log)
            return null
        }
        if (carPlus && validGateway) {
            return carPlusSnapshot(now, sample, continuity, window)?.matchedHud(sample, carPlus = true)
        }
        if (!validGateway && (window == null || mapPackage != MapProvider.AMAP.packageName)) {
            if (reportCarPlusGap && retained == null) carPlusGap(if (sample == null) "no_live_sample" else "unverified_window", sample, now, log)
            return retained
        }
        // Car+ can reattach its transport while the same UCar route continues.
        // It still needs a new complete callback after the new window is confirmed.
        val maxAge = if (carPlus) LINK_GUIDANCE_MAX_AGE_MS else 5_000L
        val link = sample?.takeIf { (validGateway || carPlus || it.epoch > retiredHudEpoch) &&
            it.guidanceAt > linkAfter &&
            it.startedAt > lastCarStopAt && now - it.guidanceAt in 0..maxAge &&
            (!validGateway || it.guidanceAt >= routeStartedAt) &&
            it.epoch >= seenHudEpoch && it.guidanceAt >= linkHudAt &&
            (!carPlus || it.epoch > latestLinkEpoch || it.epoch == latestLinkEpoch && it.guidanceAt >= latestLinkAt) }
        if (link == null) {
            if (!carPlus) xiaomiTrip.clear()
            else if (reportCarPlusGap && retained == null) carPlusGap(when {
                sample == null -> "no_live_sample"
                sample.guidanceAt <= linkAfter -> "before_window"
                sample.startedAt <= lastCarStopAt -> "before_stop"
                now - sample.guidanceAt !in 0..maxAge -> "expired"
                else -> "old_sample"
            }, sample, now, log)
            return retained
        }
        // Also fence a trip previously used only for ETA. Losing the gateway
        // on reconnect must not turn that trip into standalone guidance.
        seenHudEpoch = link.epoch
        linkHudAt = link.guidanceAt
        if (validGateway) {
            if (xiaomiMatchedEpoch != null && xiaomiMatchedEpoch != link.epoch && sourceAt < link.startedAt) {
                xiaomiTrip.clear()
                return retained
            }
            val enriched = xiaomiTrip.enrich(requireNotNull(gateway), sourceAt, routeStartedAt,
                link.cue.copy(routeGeneration = link.epoch), link.guidanceAt, now, link.startedAt,
                allowRouteContinuity = continuity,
                canMatchJunction = link.sameRoadJunctionChangedAt?.let { sourceAt > it } != false)
            if (enriched.remainingDistanceMeters != null) xiaomiMatchedEpoch = link.epoch
            return enriched.matchedHud(link, carPlus = false)
        }
        // A non-null placeholder can replace a live turn without setting missingSince.
        // It must not bring back the previous Link arrow while waiting for new guidance.
        if (link.guidanceAt <= liveTurnAt || missingSince?.let { link.guidanceAt <= it } == true) {
            if (reportCarPlusGap && retained == null) carPlusGap("before_gateway", link, now, log)
            return retained
        }
        if (carPlus) {
            latestLinkEpoch = link.epoch
            latestLinkAt = link.guidanceAt
        }
        val turn = link.cue
        if (!turn.isCompleteLinkGuidance()) {
            if (reportCarPlusGap && retained == null) carPlusGap(when {
                !turn.isUsableInstrumentGuidance() -> "invalid_turn"
                (turn.estimatedArrivalEpochSeconds ?: 0L) <= 0L -> "missing_eta"
                else -> "invalid_remaining"
            }, link, now, log)
            return retained
        }
        val lanes = link.currentLanes(now, link.startedAt, linkAfter, carPlus, maxAge)
        if (linkHudRoute == null || linkHudEpoch != link.epoch) {
            linkHudEpoch = link.epoch
            linkHudRoute = NavigationRouteGenerations.next()
            if (!carPlus) log("HUD: CarWith source=amap_link reason=no_valid_gateway_turn " +
                "window=verified route=$linkHudRoute lanes=${lanes.size}")
        }
        return turn.copy(routeGeneration = linkHudRoute, upcomingManeuver = null,
            projectedHudSource = ProjectedHudSource(window, link.epoch, carPlus),
            lanes = lanes,
            hudSignal = turn.hudSignal?.takeIf { it.observedAt > linkAfter && it.observedAt >= link.startedAt })
    }

    @Synchronized fun carPlusSnapshot(now: Long, link: CarPlusLinkTrip?, allowRouteContinuity: Boolean,
        window: Long? = amapWindow): NavigationCue? {
        if (window != amapWindow || link != null && link.guidanceAt <= linkAfter) return gatewaySnapshot(now)
        return linkedSnapshot(now, link, allowRouteContinuity, trip)
    }

    // A repeated gateway flag needs a fresh matching Link turn to become
    // visible again. A different native report already reset destinationMatch.
    private fun canRecheckDestination(link: CarPlusLinkTrip?): Boolean {
        val match = destinationMatch ?: return false
        return match.withdrawn != null && sourceAt > match.withdrawnAt &&
            link != null && link.epoch >= match.epoch && link.guidanceAt >= sourceAt &&
            link.cue.maneuver == NavigationTurn.DESTINATION.wireType
    }

    @Synchronized fun onCarPlusReplan(epoch: Long, now: Long) {
        if (epoch < latestLinkEpoch || now <= linkAfter) return
        carPlusRevision++
        val match = destinationMatch ?: return
        if (epoch < match.epoch || now < match.confirmedAt) return
        if (match.withdrawn != null) {
            // A replay may be awaiting its final HUD check outside this lock.
            // It cannot prove a destination after another withdrawal.
            match.withdrawnAt = maxOf(match.withdrawnAt, now)
            return
        }
        if (epoch != match.epoch) return
        val flag = gatewaySnapshot(now) ?: return
        withdrawDestination(match, flag, now)
    }

    private fun withdrawDestination(match: DestinationMatch, flag: NavigationCue, at: Long) {
        trip.clear()
        match.withdrawnAt = at
        match.withdrawn = flag.copy(maneuver = null, instruction = "", generatedTurnLabel = null, distanceMeters = null,
            nextRoad = "", lanes = emptyList(), upcomingManeuver = null, hudSignal = null)
    }

    private fun linkedSnapshot(now: Long, link: CarPlusLinkTrip?, allowRouteContinuity: Boolean,
        matcher: CarWithHudTrip, verifiedDestination: NavigationCue? = null): NavigationCue? {
        val cue = gatewaySnapshot(now)
        if (!allowsAmapLink()) return cue
        // A caller can have captured a Link snapshot just before a path/binding switch.
        // Ignore it without revoking the new junction's continuity.
        if (link != null) {
            if (link.epoch < latestLinkEpoch || link.epoch == latestLinkEpoch && link.guidanceAt < latestLinkAt) return cue
            latestLinkEpoch = link.epoch
            latestLinkAt = link.guidanceAt
        }
        if (matcher === trip && destinationMatch?.withdrawn != null && verifiedDestination == null) return cue
        val sameLink = link != null && joinedLinkEpoch == link.epoch
        // Only a previously joined Link path can prove a repeated start was a junction.
        // The old match was cleared on start, so enrich must independently match the new turn.
        val floor = if (matcher === trip) linkAfter else Long.MIN_VALUE
        val crossing = link?.crossedAt?.takeIf {
            restartEpoch == link.epoch && it > floor && it > consumedCrossing && now - routeStartedAt in 0..2_000 &&
                it - routeStartedAt in -CAR_PLUS_EARLY_MS..CAR_PLUS_EARLY_MS && link.guidanceAt >= it
        }
        // AMap may switch paths just ahead of the repeated Car+ start. Require an
        // explicit selection from our joined trip and fresh guidance after that start.
        val previousEpoch = restartEpoch
        val rerouted = link != null && previousEpoch != null && link.selectedFromEpoch == previousEpoch &&
            link.epoch > previousEpoch && routeStartedAt - link.startedAt in 0..CAR_PLUS_EARLY_MS &&
            link.guidanceAt > routeStartedAt && sourceAt >= routeStartedAt
        val continuing = sameLink && joinedCarRoute == routeGeneration
        // The gateway can keep replaying the old destination after Link has
        // disproved it. Removing totals alone still leaves the instrument arrow.
        val destination = destinationMatch
        if (matcher === trip && cue?.maneuver == NavigationTurn.DESTINATION.wireType &&
            destination != null && joinedCarRoute == routeGeneration && link != null &&
            link.guidanceAt >= destination.confirmedAt && now - link.guidanceAt in 0..LINK_GUIDANCE_MAX_AGE_MS &&
            (link.epoch != destination.epoch || link.cue.maneuver != cue.maneuver)) {
            withdrawDestination(destination, cue, link.guidanceAt)
            return destination.withdrawn
        }
        if (cue == null || link == null || replaySampledAt != null ||
            !continuing && crossing == null && !rerouted && (link.startedAt <= lastCarStopAt || sameLink) ||
            afterSourceReset && link.guidanceAt <= routeStartedAt ||
            !sameLink && joinedCarRoute == routeGeneration && sourceAt < link.startedAt) {
            matcher.clear()
            return cue
        }
        val laneFloor = if (!afterSourceReset && routeStartedAt - link.startedAt in 0..CAR_PLUS_EARLY_MS)
            link.startedAt else routeStartedAt
        val turn = link.cue.copy(routeGeneration = link.epoch,
            lanes = link.currentLanes(now, laneFloor, floor, carPlus = matcher === trip))
        val matchStart = crossing?.let { minOf(routeStartedAt, it) } ?: routeStartedAt
        val source = verifiedDestination ?: cue
        val joined = matcher.enrich(source, sourceAt, matchStart, turn, link.guidanceAt, now, link.startedAt,
            allowRouteContinuity, canMatchJunction = link.sameRoadJunctionChangedAt?.let { sourceAt > it } != false,
            carPlus = matcher === trip)
        if (joined.remainingDistanceMeters != null) {
            if (crossing != null) {
                consumedCrossing = crossing
                if (matcher === trip) routeStartedAt = matchStart
            }
            restartEpoch = null
            joinedAt = matcher.confirmedAt
            joinedLinkEpoch = link.epoch
            joinedCarRoute = routeGeneration
            if (matcher === trip && source.maneuver == NavigationTurn.DESTINATION.wireType && joinedAt >= sourceAt &&
                (destination == null || destination.epoch != link.epoch || destination.confirmedAt != joinedAt ||
                    destination.withdrawn != null)) {
                destinationMatch = DestinationMatch(link.epoch, joinedAt)
                if (verifiedDestination != null) {
                    liveTurnAt = sourceAt
                    linkHudRoute = null
                    lastCarPlusGap = null
                }
            }
        }
        return destinationMatch?.withdrawn ?: joined
    }

    @Synchronized fun systemHudSnapshot(now: Long, link: CarPlusLinkTrip?,
        log: ((String) -> Unit)? = null): NavigationCue? {
        if (!allowsAmapLink()) return gatewaySnapshot(now)
        val cue = linkedSnapshot(now, link, true, systemTrip) ?: return null
        val outcome = when {
            link == null -> "no_link"
            replaySampledAt != null -> "replay"
            link.epoch < latestLinkEpoch || link.guidanceAt < latestLinkAt -> "late_link"
            link.sameRoadJunctionChangedAt?.let { sourceAt <= it } == true -> "wait_new_turn"
            systemTrip.result == "unmatched" -> "route_boundary"
            else -> systemTrip.result
        }
        if (log != null && now >= nextHudDiagnostic && (lastHudResult != outcome || now >= nextHudDiagnostic + 9000)) {
            lastHudResult = outcome
            nextHudDiagnostic = now + 1000
            val gap = cue.distanceMeters?.let { a -> link?.cue?.distanceMeters?.let { b -> kotlin.math.abs(a - b) } }
            log("HUD-TRIP: system_carlife match=$outcome delta_m=$gap source_age_ms=${now - sourceAt} " +
                "link_age_ms=${link?.let { now - it.guidanceAt }} route=$routeGeneration epoch=${link?.epoch} " +
                "same_turn=${cue.maneuver == link?.cue?.maneuver} same_road=${cue.nextRoad == link?.cue?.nextRoad}")
        }
        return cue
    }

    @Synchronized fun snapshot(now: Long, link: ClusterRouteObservation? = null,
        allowRouteContinuity: Boolean = false, window: Long? = amapWindow): NavigationCue? {
        val cue = gatewaySnapshot(now)
        if (!allowsAmapLink()) return cue
        if (window != amapWindow || amapWindow != null && (link?.guidanceAt ?: Long.MIN_VALUE) <= linkAfter) return cue
        if (cue == null || replaySampledAt != null ||
            lastCarStopAt != Long.MIN_VALUE && (link?.confirmedStartedAt ?: Long.MIN_VALUE) <= lastCarStopAt ||
            afterSourceReset && (link?.guidanceAt ?: Long.MIN_VALUE) <= routeStartedAt) {
            trip.clear()
            return cue
        }
        return trip.enrich(cue, sourceAt, routeStartedAt,
            link?.cue?.copy(routeGeneration = link.routeGeneration), link?.guidanceAt, now, link?.confirmedStartedAt,
            allowRouteContinuity = allowRouteContinuity,
            canMatchJunction = link?.sameRoadJunctionChangedAt?.let { sourceAt > it } != false)
    }

}
