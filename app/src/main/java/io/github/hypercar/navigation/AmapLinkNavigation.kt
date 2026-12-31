package io.github.hypercar.navigation

import io.github.hypercar.core.RustCoreBridge
import io.github.hypercar.core.StatusStrings
import io.github.hypercar.session.HyperCarRepo

/** Actual Link type 4 fields, verified against the installed app and a real navigation callback.
 * Maneuver IDs follow AMap's ManeuverIconID, not CarLife TurnKind or CarPlay maneuver enums. */
internal class AmapLinkNavigationState(
    private val signalStrings: StatusStrings? = null,
    private val carPlusLog: ((String) -> Unit)? = null,
    private val onCarPlusReplan: ((Long, Long) -> Unit)? = null,
    private val wallClockMillis: () -> Long = System::currentTimeMillis,
) {
    // Log fixed reasons, local epochs and bounded numeric guidance fields only.
    private val decisions = mutableMapOf<Int, MutableMap<String, Long>>()
    private var expiryLoggedFor: Long? = null
    private var refusal = "invalid"
    private fun reject(reason: String): Boolean {
        refusal = reason
        return false
    }

    private data class NotificationTakeover(
        val displacedGuidance: NavigationCue?,
        var notification: ClusterRouteObservation,
        var joined: Boolean = false,
    )
    private data class Segment(val icon: Int, val length: Long, val ends: List<AmapTrafficSignal.End>)
    private var signal: AmapTrafficSignal.Reading? = null
    private var signalEventAt = Long.MIN_VALUE
    private data class RoutePlan(val path: Long, val segments: List<Segment?>) {
        fun confirmsDestination(index: Int?, distance: Long?): Boolean {
            val last = segments.lastOrNull() ?: return false
            return index == segments.lastIndex && last.icon == 15 && distance != null && distance <= last.length
        }
    }
    private class AlternatePlan(val path: Long, val plan: RoutePlan?, val receivedAt: Long,
                                val order: Long, val completedOrder: Long) {
        fun precedes(at: Long, start: Long) = at >= receivedAt &&
            (start > completedOrder || start == 0L && completedOrder == 0L && at > receivedAt)
        fun sameBatch(at: Long, start: Long, end: Long) =
            start == order && end == completedOrder && at == receivedAt
    }
    private var alternatePlan: AlternatePlan? = null

    private var counter = 0L
    private var token = 0L
    private var cue: NavigationCue? = null
    private var rawManeuver: Int? = null
    private var updated = 0L
    private var lastExplicitRouteEnd = 0L
    private var lastRouteEnd = Long.MIN_VALUE
    private var endedRouteStartedAt: Long? = null
    private var routeStartedAt: Long? = null
    private var routeGeneration: Long? = null
    private var endedRouteGeneration: Long? = null
    private var bindingGuidanceAt: Long? = null
    private var lastUsableGuidanceAt: Long? = null
    private var sameRoadJunctionChangedAt: Long? = null
    private var lastUsableGuidance: NavigationCue? = null
    private var notificationTakeover: NotificationTakeover? = null
    private var routeHadUsableGuidance = false
    private var notificationGuidanceFloor: Long? = null
    private var stoppedByNotification = false
    private var fullGuidanceAt = 0L
    // A Link trip identifies the live path. The projected source decides whether
    // it can supplement a gateway turn or independently supply HUD guidance.
    private var carPlusEpoch = 0L
    private var projectedGuidanceEpoch: Long? = null
    private var carPlusStartedAt: Long? = null
    private var carPlusCrossedAt: Long? = null
    private var pendingCarPlusPath: Long? = null
    private var selectedFromEpoch: Long? = null
    private var pendingFromEpoch: Long? = null
    private data class CrossingOrigin(val distance: Long, val remaining: Long)
    private var beforeDirection: CrossingOrigin? = null
    private var replanning: TimedNavigationCue? = null
    // Unlike currentPath (also used for the route preview), this identity must
    // retain missing fields. A gap between two known segments breaks continuity.
    private class LaneJunction(val path: Long?, val segment: Int?, val currentRoad: String, val nextRoad: String)
    private var projectedTurn: LaneJunction? = null
    private var lanesAt: Long? = null
    private var lanesConfirmedAt: Long? = null
    private var laneRemovalDetail = ""
    private var carPlusLaneOrder: Long? = null
    private var carPlusWindowAt = Long.MIN_VALUE
    private class LaneTable(val path: Long?, val segment: Int?, val lanes: List<NavigationLane>)
    private class EarlyTable(val receivedAt: Long, val order: Long, val completedOrder: Long, val table: LaneTable)
    private var earlyTable: EarlyTable? = null
    private var firstTurnOverlap = LongRange.EMPTY
    private var lanePath: Long? = null
    private var laneSegment: Int? = null
    private var initialLanes = emptyList<NavigationLane>()
    private var routePlan: RoutePlan? = null
    private var currentPath: Long? = null
    // The cluster also consumes currentPath, including unselected packets. Its
    // last packet is not evidence of which path the HUD actually accepted.
    private val hudPaths = ProjectedHudPaths()
    private var currentSegment: Int? = null
    @Synchronized fun begin(): Long {
        decisions.clear()
        expiryLoggedFor = null
        token = ++counter
        signalEventAt = Long.MIN_VALUE
        resetBindingGuidance()
        cue = null; rawManeuver = null; clearLanes(); replanning = null
        return token
    }
    @Synchronized fun clear(source: Long? = null) {
        if (source == null || source != 0L && source == token) {
            resetBindingGuidance()
            token = 0; cue = null; rawManeuver = null; clearLanes(); replanning = null
            if (source == null) {
                routeStartedAt = null
                routeGeneration = null
                routeHadUsableGuidance = false
                notificationGuidanceFloor = null
                fullGuidanceAt = 0
                lastUsableGuidance = null
                notificationTakeover = null
            }
        }
    }
    @Synchronized fun ownsBinding(source: Long) = source != 0L && source == token

    // The same Link service can stay bound while the card and full map trade
    // places. Keep the selected path, but never renew a table from the old view.
    @Synchronized fun onCarPlusWindow(at: Long) {
        carPlusWindowAt = maxOf(carPlusWindowAt, at)
        earlyTable = null
        alternatePlan = null
    }

    @Synchronized fun accept(source: Long, type: Int, data: org.json.JSONObject?, now: Long,
                             carPlus: Boolean = false, receivedAt: Long = now, systemHud: Boolean = false,
                             xiaomiHud: Boolean = false, order: Long = 0, completedOrder: Long = order,
                             laneRenewalAfter: Long = Long.MIN_VALUE, onSelection: ((Long) -> Unit)? = null): Boolean {
        if (!ownsBinding(source)) return false
        refusal = "invalid"
        val wasGuiding = carPlusStartedAt != null && cue?.distanceMeters != null
        val previousEpoch = carPlusEpoch
        val previousLanesAt = lanesAt
        laneRemovalDetail = ""
        val accepted = applyMessage(type, data, now, carPlus, receivedAt, systemHud, xiaomiHud, order,
            completedOrder, laneRenewalAfter, onSelection)
        // Direction-only and partial turns can remove the last Link sample
        // before the plan arrives. The gateway must retire its flag now.
        val withdrawn = wasGuiding && (carPlusStartedAt == null || cue?.distanceMeters == null)
        if (accepted && carPlus && receivedAt > carPlusWindowAt &&
            (withdrawn || wasGuiding && carPlusEpoch != previousEpoch)) {
            onCarPlusReplan?.invoke(previousEpoch, now)
        }
        if (carPlus && carPlusLog != null && (type == 1 || type == 2 || type == 4 || type == 5 || type == 14 || type == 100 || type == 200)) {
            val result = when {
                !accepted -> refusal
                type == 100 || type == 200 -> "end"
                type == 14 -> if (lanesAt == null) "lanes_cleared" else "lanes_received"
                pendingCarPlusPath != null -> "await_turn"
                cue?.distanceMeters == null -> "no_distance"
                type != 4 -> "unchanged"
                guidanceExpired(now) -> "expired"
                cue?.isCompleteLinkGuidance() != true -> "incomplete"
                else -> "complete"
            }
            val lostLanes = previousLanesAt != null && lanesAt == null
            // Do not hide a rejection immediately following a successful turn.
            val outcomes = decisions.getOrPut(type) { mutableMapOf() }
            // Keep bounded buckets even for malformed or changing maneuver IDs.
            val key = when {
                lostLanes -> "lanes_removed"
                withdrawn -> "withdrawn_$result"
                accepted && type == 4 && cue?.maneuver == NavigationTurn.DESTINATION.wireType -> "destination_$result"
                accepted && type == 4 && cue?.maneuver == null -> "unmapped_$result"
                else -> result
            }
            val last = outcomes[key]
            if (last == null || now - last >= (if (withdrawn || lostLanes) 500L else 10_000L)) {
                outcomes[key] = now
                val detail = when {
                    accepted && (type == 4 || type == 5) -> " rawManeuver=$rawManeuver mapped=${cue?.maneuver}"
                    accepted && type == 14 -> {
                        val lanes = cue?.lanes ?: initialLanes
                        " lanes=${lanes.size} back/front=" + lanes.joinToString(",") {
                            "${it.direction}/${it.foregroundDirection ?: "-"}"
                        }
                    }
                    else -> ""
                }
                val removal = if (lostLanes) " lanesRemoved=true laneAgeMs=${receivedAt - requireNotNull(previousLanesAt)}$laneRemovalDetail" else ""
                carPlusLog("HUD-LINK: Car+ type=$type accepted=$accepted result=$result withdrawn=$withdrawn " +
                    "epoch=$carPlusEpoch queuedMs=${now - receivedAt}$detail$removal")
            }
        }
        return accepted
    }

    private fun applyMessage(type: Int, data: org.json.JSONObject?, now: Long, carPlus: Boolean,
                             receivedAt: Long, systemHud: Boolean, xiaomiHud: Boolean, order: Long,
                             completedOrder: Long, laneRenewalAfter: Long, onSelection: ((Long) -> Unit)?): Boolean {
        // An old packet can finish decoding after the selected route changed.
        // Reject it before it can replace the cue or advance the route epoch.
        val projectedHud = carPlus || xiaomiHud
        // Retain only decoded lanes from the very same numbered Binder callback.
        // A different callback can share the millisecond, or even reuse a transfer ID.
        val early = earlyTable?.takeIf { carPlus && it.receivedAt == receivedAt &&
            it.order == order && it.completedOrder == completedOrder }
        if (early == null || type == 4 || type == 14 || type == 1 || type == 2 || type == 100 || type == 200)
            earlyTable = null
        // A late envelope can also carry a stop or arrival. A live stop is
        // still handled immediately, before the plan has finished assembling.
        if (projectedHud && (receivedAt > now || hudPaths.interleaved(order))) return reject("order_overlap")
        // An old highlight or plan must not replace the verified window's
        // selection, even if it finishes decoding after a newer turn.
        if (carPlus && receivedAt <= carPlusWindowAt && (type == 1 || type == 2 || type == 4 || type == 5 || type == 14))
            return reject("before_window")
        // A fragmented first turn can block callbacks that started on the old
        // junction. Keep its own batch, and never suppress an explicit stop.
        if (carPlus && (type == 4 || type == 5 || type == 14) && order in firstTurnOverlap)
            return reject("first_turn_overlap")
        val delayed = projectedHud && !hudPaths.acceptsTime(receivedAt, order)
        // A large replacement plan can finish behind the old route's short
        // turn/lane updates. It may invalidate those, never a newer selection.
        if (delayed && (type != 2 || !hudPaths.canRevise(order))) return reject("stale_order")
        val candidate = alternatePlan?.takeIf { projectedHud }
        if (candidate != null) {
            if (now - candidate.receivedAt > LINK_GUIDANCE_MAX_AGE_MS) alternatePlan = null
            else if (candidate.sameBatch(receivedAt, order, completedOrder) && type != 1) {
                // Replaying an entire old plan + turn cannot confirm the plan.
                return reject("same_plan_batch")
            }
        }
        // AMap can change the highlighted route directly in type 2. A plan
        // naming a retired path could also be a late copy. Keep just one
        // candidate until a fresh turn on that path confirms the switch.
        if (projectedHud && type == 2) {
            val path = pathId(data?.opt("highlightRoute")) ?: return false
            if (!hudPaths.acceptsPlan(path)) {
                if (!delayed && now - receivedAt in 0..LINK_GUIDANCE_MAX_AGE_MS &&
                    alternatePlan?.precedes(receivedAt, order) != false) {
                    alternatePlan = AlternatePlan(path, parseRoutePlan(data), receivedAt, order, completedOrder)
                }
                return reject("unconfirmed_path")
            }
        }
        val switchingWindow = carPlus && fullGuidanceAt <= carPlusWindowAt && cue?.state == 1
        val afterEnd = carPlus && (cue?.state == 0 || cue?.state == 2)
        // Before the first new turn, neither validate against the old junction
        // nor advance the path clock past a turn that is still being assembled.
        if (carPlus && type == 14 && (afterEnd || switchingWindow || cue?.state == 1 && pendingCarPlusPath != null)) {
            if (order > 0 && completedOrder >= order && data != null) {
                val table = parseLanes(data, projectedHud = true) ?: return false
                if (table.path == null && alternatePlan != null) return reject("unconfirmed_path")
                earlyTable = EarlyTable(receivedAt, order, completedOrder, table)
                return reject("lanes_deferred_until_turn")
            }
            return reject("await_turn")
        }
        val promote = alternatePlan?.takeIf { projectedHud && type == 4 && it.precedes(receivedAt, order) &&
            pathId(data?.opt("pathID")) == it.path }
        if (projectedHud && (type == 5 || type == 14 || type == 100 || type == 200)) {
            // When a path is supplied, a late withdrawal or cancellation for a
            // retired route must not affect the selected one.
            val path = pathId(data?.opt("pathID"))
            if (type == 14 && path == null && alternatePlan != null) return false
            if (type == 14 && data?.has("pathID") == true && path == null) return false
            if (path != null && !hudPaths.belongsToRoute(path)) return reject("old_path")
        }
        val previousEpoch = carPlusEpoch
        val previousPlan = routePlan
        val previousPending = pendingCarPlusPath
        val previousPath = currentPath
        val canRenew = carPlus && carPlusLaneOrder?.let { it > laneRenewalAfter } == true
        val accepted = acceptEvent(type, data, now, receivedAt, carPlus, projectedHud, systemHud, delayed, canRenew, promote, order)
        if (accepted && type == 4 && early != null && fullGuidanceAt == receivedAt &&
            canAttachLanes(early.table, carPlus, now)) {
            installLanes(early.table, receivedAt)
            carPlusLaneOrder = order.takeIf { lanesAt != null }
        }
        if (accepted && carPlus && type == 4 && (carPlusEpoch != previousEpoch ||
                switchingWindow && fullGuidanceAt > carPlusWindowAt)) {
            firstTurnOverlap = if ((afterEnd || switchingWindow || previousPending != null && previousPath != null || promote != null) &&
                order > 0 && completedOrder > order)
                (order + 1) until completedOrder else LongRange.EMPTY
        }
        if (accepted && type == 14) carPlusLaneOrder = order.takeIf { carPlus && lanesAt != null }
        if (accepted && projectedHud && type != 12 && type != 13) {
            val selection = type == 1 || type == 2
            if (selection) {
                // A repeated highlight or identical plan can arrive in the middle of
                // a replacement. It proves neither a new selection nor a newer turn.
                // replaceRoutePlan keeps the same instance on an identical retransmission.
                if (previousPlan === routePlan && previousPending == pendingCarPlusPath) {
                    // Only a proven repeat in the very same callback can bridge
                    // [lanes, highlight/plan, turn]. Invalid or changed plans
                    // consumed the deferred table at entry and must not restore it.
                    if (early != null && (type == 1 || routePlan != null)) earlyTable = early
                    // A later explicit highlight settles an already decoded alternative.
                    // Do not advance the transport boundary for a repeated selection:
                    // an unfinished replacement can still own the queued details.
                    if (type == 1 && candidate?.precedes(receivedAt, order) == true) alternatePlan = null
                    return true
                }
                // The first plan has no baseline for detecting a reused path ID.
                // Keep lanes delivered in this very callback, not a prior one.
                if (carPlus && previousPlan == null && routePlan != null && carPlusLaneOrder != null &&
                    (carPlusLaneOrder != order || lanesAt != receivedAt)) clearLanes()
            }
            // Link can skip the selection callbacks and change pathID directly
            // on type 4. A replayed, untagged lane packet still belongs to the
            // previous path. Do not reapply the boundary after an explicit plan.
            val switchedPath = type == 4 && previousPending == null && previousPath != null && previousPath != currentPath
            val boundary = selection || promote != null || switchedPath || type == 100 || type == 200
            // A final turn on the current route can precede the first turn
            // on the reselected route. Only a real selection supersedes it.
            if (boundary) alternatePlan = null
            hudPaths.advance(receivedAt, order, boundary || carPlusEpoch != previousEpoch,
                firstFlag = carPlus && type == 4 && routePlan == null && promote == null &&
                    (previousPending != null || previousPath != currentPath) &&
                    cue?.maneuver == NavigationTurn.DESTINATION.wireType)
            if (boundary) {
                hudPaths.markBoundary(order, completedOrder)
                onSelection?.invoke(completedOrder)
            }
        }
        return accepted
    }

    private fun acceptEvent(type: Int, data: org.json.JSONObject?, now: Long, receivedAt: Long,
                            carPlus: Boolean, projectedHud: Boolean, systemHud: Boolean, delayed: Boolean,
                            canRenew: Boolean, promote: AlternatePlan?, order: Long): Boolean {
        // Neither projected source should gain freshness while waiting in the decoder queue.
        val sampleAt = if (projectedHud) receivedAt else now
        val next = when (type) {
            1 -> {
                val plannedPath = pathId(data?.opt("highlightPathID")) ?: return false
                if (plannedPath != currentPath) signalEventAt = maxOf(signalEventAt, receivedAt)
                hudPaths.select(plannedPath, receivedAt, systemHud || projectedHud)
                expectCarPlusPath(plannedPath, projectedHud)
                if (routePlan?.path != plannedPath) replaceRoutePlan(null)
                return true
            }
            2 -> {
                val plan = parseRoutePlan(data)
                val selected = plan?.path ?: if (projectedHud) pathId(data?.opt("highlightRoute")) else null
                val previous = routePlan
                // A plan can finish after the first live turn. Withdraw a provisional
                // flag immediately if the plan places that turn before the end.
                val contradictsFlag = carPlus && previous == null && plan != null && plan.path == currentPath &&
                    cue?.maneuver == NavigationTurn.DESTINATION.wireType &&
                    !plan.confirmsDestination(currentSegment, cue?.distanceMeters)
                val revised = contradictsFlag || projectedHud && previous != null && previous.path == selected && plan != previous
                // Partial segment lists can invalidate guidance but do not
                // prove a new route under a reused path ID.
                val completeRevision = revised && plan != null && plan.segments.none { it == null }
                val confirmed = completeRevision && previous?.segments?.none { it == null } == true
                // The first complete plan can disprove a flag without proving
                // continuity with a previously selected route.
                val delayedAllowed = confirmed || contradictsFlag && completeRevision &&
                    receivedAt > lastRouteEnd && now - receivedAt in 0..LINK_GUIDANCE_MAX_AGE_MS
                if (delayed && (!delayedAllowed || selected != currentPath)) return reject("unconfirmed_revision")
                if (plan != previous) signalEventAt = maxOf(signalEventAt, receivedAt)
                replaceRoutePlan(plan)
                selected?.let {
                    hudPaths.select(it, receivedAt, systemHud || projectedHud, revised)
                    expectCarPlusPath(it, projectedHud, revised, confirmedRevision = confirmed)
                }
                return selected != null
            }
            4 -> {
                // Link may deliver a final guidance sample after the end event. Keep the
                // terminal cue long enough for the iAP2 worker to publish it.
                val previousState = cue?.state
                if (stoppedByNotification && sampleAt - lastRouteEnd in 0 until END_SETTLE_MS ||
                    (previousState == 0 || previousState == 2) && sampleAt - updated in 0 until END_SETTLE_MS) return reject("end_settle")
                val info = data ?: return false
                val maneuver = integer(info.opt("curManeuverID"), 65535)?.toInt() ?: return false
                // segmentRemainDist is metres to the current segment end. routeRemainDist is NOT this distance.
                val distance = integer(info.opt("segmentRemainDist"), 0xffffffffL)
                val routeDistance = integer(info.opt("routeRemainDist"), 0xffffffffL)
                val routeRemainingSeconds = integer(info.opt("routeRemainTime"), 0xffffffffL)
                val estimatedArrival = routeRemainingSeconds?.takeIf { it > 0 }?.let { remaining ->
                    // Anchor the reported route duration to when Link supplied it.
                    val observedMillis = wallClockMillis() - (now - sampleAt)
                    if (observedMillis > 0) observedMillis / 1000 + remaining else null
                }
                val road = info.optString("nextRouteName").replace('\u0000', ' ').trim().take(100)
                val currentRoad = info.optString("curRouteName").replace('\u0000', ' ').trim().take(100)
                val path = pathId(info.opt("pathID"))
                // Only a new route selection can re-enable an earlier path on this binding.
                // Reject before touching segment, lanes, freshness or route generation.
                if (projectedHud && promote == null && !hudPaths.acceptsTurn(path, pendingCarPlusPath)) {
                    return reject(if (path == null) "missing_path" else "path_mismatch")
                }
                val segment = integer(info.opt("curSegIdx"), Int.MAX_VALUE.toLong())?.toInt()
                // Icon 15 alone (including a direction-only callback or route preview)
                // does not establish that the next junction is the destination.
                val action = if (carPlus && maneuver == 15) {
                    val plan = if (promote != null) promote.plan else routePlan?.takeIf { it.path == path }
                    if (path != null && segment != null && segment in 0..4095 &&
                        distance != null && distance in 1L..0xffff_fffeL && routeDistance == distance &&
                        estimatedArrival != null && plan?.confirmsDestination(segment, distance) != false)
                        NavigationTurn.DESTINATION else null
                } else amapManeuvers[maneuver]
                // A partial turn can withdraw the old distance on a current route,
                // but cannot establish or refresh a route by itself.
                val withdrawFlag = carPlus && maneuver == 15 && cue?.maneuver == NavigationTurn.DESTINATION.wireType
                if (distance == null && (action == null && !withdrawFlag || cue?.state != 1 || guidanceExpired(now)))
                    return reject("missing_distance")
                val guidance = NavigationCue(listOfNotNull(action?.canonical, road.takeIf { it.isNotEmpty() }).joinToString(" "),
                    action?.wireType, distance, nextRoad = road, currentRoad = currentRoad, generatedTurnLabel = action?.label,
                    remainingDistanceMeters = routeDistance, remainingTimeSeconds = routeRemainingSeconds,
                    estimatedArrivalEpochSeconds = estimatedArrival)
                if (!acceptsTakeoverGuidance(guidance, now)) return reject("notification_conflict")
                if (promote != null) {
                    if (distance == null || !guidance.isUsableInstrumentGuidance()) return reject("incomplete_alternative")
                    replaceRoutePlan(promote.plan)
                    hudPaths.select(promote.path, receivedAt, enabled = true)
                    expectCarPlusPath(promote.path, projectedHud = true, revised = true)
                }
                val previous = cue
                // The first complete turn after a changed plan is a new junction
                // even when Link recycled pathID, segment, road and distance.
                val newPlan = projectedHud && pendingCarPlusPath != null
                val segmentChanged = currentPath != null && path != null &&
                    (path != currentPath || segment != null && currentSegment != null && segment != currentSegment)
                // A partial turn also advances currentPath below. Retire the previous
                // trip now so the next complete sample must establish a new epoch.
                if (path != null && currentPath != null && path != currentPath) {
                    carPlusStartedAt = null
                }
                val origin = beforeDirection?.takeIf { rawManeuver == maneuver }
                beforeDirection = null
                if (pendingCarPlusPath != null && path != pendingCarPlusPath) {
                    carPlusStartedAt = null
                    carPlusCrossedAt = null
                } else if (distance != null && (carPlusStartedAt == null || sampleAt - fullGuidanceAt !in 0..LINK_GUIDANCE_MAX_AGE_MS)) {
                    selectedFromEpoch = pendingFromEpoch?.takeIf { path == pendingCarPlusPath }
                    pendingFromEpoch = null
                    pendingCarPlusPath = null
                    carPlusEpoch++
                    carPlusStartedAt = sampleAt
                    carPlusCrossedAt = null
                } else if (segmentChanged || distance == null) {
                    // Car+ can repeat its start message as AMap advances to the next segment.
                    // Require progress on the same path, not just a similar road name.
                    val oldRemaining = origin?.remaining ?: previous?.remainingDistanceMeters
                    val oldDistance = origin?.distance ?: previous?.distanceMeters
                    carPlusCrossedAt = sampleAt.takeIf {
                        distance != null && path != null && path == currentPath && segment != null &&
                            currentSegment?.let { old -> segment > old } == true &&
                            oldDistance != null && oldDistance in 0..15 && distance > oldDistance &&
                            oldRemaining != null && routeDistance != null && routeDistance in distance..oldRemaining &&
                            sampleAt - fullGuidanceAt in 0..5_000
                    }
                }
                if (systemHud || projectedHud) {
                    hudPaths.observe(path, receivedAt, pendingCarPlusPath, carPlusEpoch, publishSystemTrip = !carPlus)
                }
                val sameJunction = !newPlan && distance != null && previous?.state == 1 && rawManeuver == maneuver &&
                    !segmentChanged &&
                    roadsAgree(previous.nextRoad, road) && roadsAgree(previous.currentRoad, currentRoad) &&
                    previous.distanceMeters?.let {
                        val increase = distance - it
                        // A short same-road turn can follow immediately after we reach this junction.
                        val previousTotal = previous.remainingDistanceMeters
                        val progressing = routeDistance != null && previousTotal != null && routeDistance < previousTotal
                        increase < 50 && (it > 15 || increase < if (progressing) 3 else 10)
                    } != false
                // A crossing can outlive its type-4 packet until Car+ repeats START, but
                // only while subsequent samples still describe that exact segment.
                if (carPlusCrossedAt != null && !segmentChanged &&
                    (!sameJunction || path == null || segment == null || currentSegment == null ||
                        previous?.nextRoad != road || routeDistance == null ||
                        previous.remainingDistanceMeters?.let { routeDistance <= it } != true)) {
                    carPlusCrossedAt = null
                }
                if (distance != null && !sameJunction) {
                    // CarWith can still report the preceding turn with the same maneuver and road.
                    sameRoadJunctionChangedAt = sampleAt.takeIf { previous?.state == 1 && rawManeuver == maneuver &&
                        road.isNotEmpty() && road == previous.nextRoad }
                }
                val passedLight = signal?.let { distance != null && distance < it.metersToTurn } == true
                if (!sameJunction || path != currentPath || segment != currentSegment || guidanceExpired(now) || passedLight) {
                    signal = null
                    signalEventAt = maxOf(signalEventAt, receivedAt)
                }
                // A callback can wait behind a fragmented plan. Judge continuity
                // at receipt, but never let an already stale callback renew a table.
                val laneCheckAt = if (carPlus && now - sampleAt in 0..LINK_GUIDANCE_MAX_AGE_MS) sampleAt else now
                // An omitted road name must not bridge two different named roads.
                val continuing = projectedTurn?.takeIf { projectedHud && sameJunction && !guidanceExpired(laneCheckAt) &&
                    it.path == path && it.segment == segment &&
                    roadsAgree(it.currentRoad, currentRoad) && roadsAgree(it.nextRoad, road) }
                val sameLaneTurn = if (projectedHud) continuing != null else sameJunction && projectedTurn == null
                // A lane table can precede the first turn within a callback.
                // A separate lane packet received after a window switch but
                // before its first turn still describes the previous window.
                val staleInitial = carPlus && (previous == null || fullGuidanceAt <= carPlusWindowAt) &&
                    (carPlusLaneOrder != order || lanesAt != sampleAt)
                if (staleInitial || carPlus && maneuver == 15 ||
                    previous != null && !sameLaneTurn || !lanesFresh(laneCheckAt) ||
                    lanePath != null && path != lanePath || laneSegment != null && segment != laneSegment) {
                    if (carPlus && lanesAt != null && carPlusLog != null) {
                        val prior = projectedTurn
                        val reason = when {
                            staleInitial -> "before_turn"
                            newPlan -> "new_plan"
                            maneuver == 15 -> "destination"
                            distance == null -> "no_distance"
                            rawManeuver != maneuver -> "maneuver_changed"
                            prior?.path != path || lanePath != null && lanePath != path -> "path_changed"
                            prior?.segment != segment || laneSegment != null && laneSegment != segment -> "segment_changed"
                            prior != null && !roadsAgree(prior.currentRoad, currentRoad) -> "current_road_changed"
                            prior != null && !roadsAgree(prior.nextRoad, road) -> "next_road_changed"
                            guidanceExpired(laneCheckAt) -> "turn_expired"
                            !lanesFresh(laneCheckAt) -> "lanes_expired"
                            !sameJunction -> "distance_reset"
                            else -> "unconfirmed_junction"
                        }
                        laneRemovalDetail = " laneRemoval=$reason " +
                            "previousMeters=${previous?.distanceMeters} meters=$distance " +
                            "pathChanged=${prior?.path != path} segmentChanged=${prior?.segment != segment} " +
                            "currentRoadChanged=${prior != null && !roadsAgree(prior.currentRoad, currentRoad)} " +
                            "nextRoadChanged=${prior != null && !roadsAgree(prior.nextRoad, road)}"
                    }
                    clearLanes()
                } else if (canRenew && continuing != null && path != null && segment != null &&
                    guidance.isCompleteLinkGuidance()) {
                    // Car+ can send one type 14 for a long approach. A subsequent
                    // complete turn confirms it, but never changes its owner or receipt.
                    lanesConfirmedAt = sampleAt
                }
                projectedTurn = if (projectedHud) LaneJunction(path, segment,
                    currentRoad.ifEmpty { continuing?.currentRoad.orEmpty() },
                    road.ifEmpty { continuing?.nextRoad.orEmpty() }) else null
                val lanes = if (previous == null) initialLanes else previous.lanes.takeIf { lanesAt != null }.orEmpty()
                initialLanes = emptyList()
                rawManeuver = maneuver
                if (path != null && currentPath != null && path != currentPath && routePlan?.path == currentPath) {
                    replaceRoutePlan(null)
                }
                if (path != null) currentPath = path
                currentSegment = segment.takeIf { path != null }
                guidance.copy(lanes = lanes, upcomingManeuver = preview(path, segment, maneuver, distance, routeDistance))
            }
            12, 13 -> {
                if (receivedAt < signalEventAt) return false
                // A late light or withdrawal for another junction must not
                // clear the current signal or move its receipt time forward.
                if (projectedHud && data != null &&
                    (data.has("pathID") && pathId(data.opt("pathID")) != currentPath ||
                        data.has("curSegIdx") && integer(data.opt("curSegIdx"), Int.MAX_VALUE.toLong()) != currentSegment?.toLong()))
                    return false
                signalEventAt = receivedAt
                val old = signal?.takeIf { it.fresh(now) }
                signal = null
                val current = cue
                val plan = routePlan
                val index = currentSegment
                if (type == 12 && now - receivedAt in 0 until AmapTrafficSignal.MAX_AGE_MS && current?.state == 1 && current.distanceMeters != null &&
                    now - fullGuidanceAt in 0..3_000L && pendingCarPlusPath == null && replanning == null &&
                    plan != null && plan.path == currentPath && index != null &&
                    data != null && (!data.has("pathID") || pathId(data.opt("pathID")) == currentPath) &&
                    (!data.has("curSegIdx") || integer(data.opt("curSegIdx"), Int.MAX_VALUE.toLong()) == index.toLong())) {
                    val segment = plan.segments.getOrNull(index)
                    if (segment != null && segment.icon == rawManeuver && current.distanceMeters <= segment.length) {
                        signal = AmapTrafficSignal.read(data, segment.ends, current.distanceMeters, current.maneuver, receivedAt)
                            ?.takeIf { it.fresh(now) }
                    }
                }
                // A signal never advances the route lease, guidance or lane timestamps.
                return old != signal
            }
            14 -> {
                val current = cue
                if (current != null && current.state != 1) return false
                val table = parseLanes(data ?: return false, projectedHud) ?: return false
                // This also covers laneCount=0. A late withdrawal for the
                // previous segment cannot erase the next junction's lanes.
                if (projectedHud && current != null && !canAttachLanes(table, carPlus, sampleAt)) return false
                installLanes(table, sampleAt)
                // A lane event is not proof that the old distance/maneuver is still current.
                return true
            }
            5 -> {
                val current = cue?.takeIf { it.state == 1 } ?: return false
                val maneuver = integer(data?.opt("maneuverID"), 65535)?.toInt() ?: return false
                val action = amapManeuvers[maneuver]
                val unchanged = rawManeuver == maneuver
                rawManeuver = maneuver
                if (unchanged) current else {
                    signal = null
                    signalEventAt = maxOf(signalEventAt, receivedAt)
                    // A new direction can arrive before its segment info. Never reuse the old road/distance.
                    // Preserve only crossing evidence until the next type 4, never for display.
                    beforeDirection = if (current.distanceMeters != null && current.remainingDistanceMeters != null &&
                        current.distanceMeters in 0..15 && carPlusStartedAt != null)
                        CrossingOrigin(current.distanceMeters, current.remainingDistanceMeters) else null
                    carPlusCrossedAt = null
                    clearLanes()
                    current.copy(instruction = action?.canonical.orEmpty(), maneuver = action?.wireType, generatedTurnLabel = action?.label, distanceMeters = null,
                        nextRoad = "", currentRoad = "", lanes = emptyList(), upcomingManeuver = null)
                }
            }
            100, 200 -> {
                if (routeStartedAt == null && notificationTakeover?.joined == false) return false
                rawManeuver = null
                clearLanes()
                clearRoutePlan()
                val stopped = NavigationCue("", null, null, state = 0)
                when (type) {
                    100 -> cue?.takeIf { it.state == 2 } ?: stopped
                    // Link also sends type 200 on manual exit (action=0, isArrived=false).
                    else -> if (data?.optBoolean("isArrived", false) == true)
                        NavigationCue("已到达目的地", null, null, state = 2) else stopped
                }
            }
            else -> return false
        }
        val fullGuidance = type == 4 && next.distanceMeters != null
        val usableFullGuidance = fullGuidance && next.isUsableInstrumentGuidance()
        // The projected cluster and HUD must agree on both the route and the
        // receipt clock, even when parsing finishes after a window change.
        val newProjectedRoute = projectedHud && usableFullGuidance && projectedGuidanceEpoch != carPlusEpoch
        if (next.state == 1 && (routeStartedAt == null || newProjectedRoute || usableFullGuidance && !linkLeaseActive(sampleAt))) {
            routeStartedAt = sampleAt
            val joining = notificationTakeover?.takeIf { !it.joined && it.notification.guidanceWithinLease(sampleAt) }
            routeGeneration = joining?.notification?.routeGeneration ?: NavigationRouteGenerations.next()
        }
        if (usableFullGuidance) {
            // After a rebind's first usable sample, a previously cached notification
            // cannot attest to the route this binding just reported.
            if ((newProjectedRoute || bindingGuidanceAt == null) && routeHadUsableGuidance) notificationGuidanceFloor = sampleAt
            if (newProjectedRoute || lastUsableGuidanceAt?.let { sampleAt - it in 0..LINK_GUIDANCE_MAX_AGE_MS } != true) {
                bindingGuidanceAt = sampleAt
            }
            if (projectedHud) projectedGuidanceEpoch = carPlusEpoch
            lastUsableGuidanceAt = sampleAt
            lastUsableGuidance = next
            routeHadUsableGuidance = true
            notificationTakeover?.joined = true
        }
        if ((type == 100 || type == 200) && routeStartedAt != null) {
            if (sampleAt > lastExplicitRouteEnd) {
                lastExplicitRouteEnd = sampleAt
                endedRouteStartedAt = routeStartedAt
            }
            retireRoute(sampleAt, allowPathReuse = carPlus)
        } else if (projectedHud && (type == 100 || type == 200)) {
            // Cancelled during route selection, before the first complete turn.
            hudPaths.end(sampleAt, allowPathReuse = carPlus)
            resetBindingGuidance(resetHud = false)
        }
        if (type == 4) {
            if (fullGuidance) fullGuidanceAt = sampleAt
            replanning = replanning?.takeIf { it.updatedAt > now }
        } else if (next.state != 1) {
            replanning = null
        }
        stoppedByNotification = stoppedByNotification && next.state != 1
        cue = next; updated = sampleAt
        return true
    }
    @Synchronized fun routeInProgress(): Boolean? = cue?.let { it.state == 1 }
    @Synchronized fun explicitRouteEnd(): Long = lastExplicitRouteEnd

    private fun NavigationCue.forHud(now: Long): NavigationCue {
        val light = signal?.display(now, distanceMeters, signalStrings) ?: return this
        return copy(hudSignal = light)
    }

    @Synchronized fun carPlusTrip(now: Long, forHud: Boolean = false): CarPlusLinkTrip? {
        val start = carPlusStartedAt ?: return null
        if (carPlusLog != null && expiryLoggedFor != fullGuidanceAt && cue?.state == 1 &&
            now - fullGuidanceAt > LINK_GUIDANCE_MAX_AGE_MS) {
            expiryLoggedFor = fullGuidanceAt
            carPlusLog("HUD-LINK: Car+ expired_turn epoch=$carPlusEpoch ageMs=${now - fullGuidanceAt}")
        }
        val turn = snapshot(now)?.takeIf { it.state == 1 && it.distanceMeters != null } ?: return null
        return CarPlusLinkTrip(if (forHud) turn.forHud(now) else turn, carPlusEpoch, start, fullGuidanceAt,
            lanesAt, sameRoadJunctionChangedAt, carPlusCrossedAt, selectedFromEpoch, lanesConfirmedAt)
    }

    // The map binding and Link are published independently. A replan can keep
    // the same window, turn and road, and a lane withdrawal need not advance type 4.
    @Synchronized fun isCurrentCarPlusTrip(sample: CarPlusLinkTrip, now: Long): Boolean {
        if (sample.epoch != carPlusEpoch || sample.startedAt != carPlusStartedAt ||
            sample.guidanceAt != fullGuidanceAt || sample.lanesAt != lanesAt ||
            sample.lanesConfirmedAt != lanesConfirmedAt) return false
        val live = snapshot(now) ?: return false
        // Signal countdowns are added by forHud, outside the stored turn.
        return if (sample.cue.hudSignal == null) live == sample.cue else live == sample.cue.copy(hudSignal = null)
    }

    @Synchronized fun systemHudTrip(now: Long): CarPlusLinkTrip? =
        if (stoppedByNotification || guidanceExpired(now)) null
        else hudPaths.current(carPlusTrip(now, true))

    @Synchronized fun clusterRoute(now: Long, forHud: Boolean = false): ClusterRouteObservation {
        val awaitingTurn = projectedGuidanceEpoch != null && (carPlusStartedAt == null || projectedGuidanceEpoch != carPlusEpoch)
        val current = if (awaitingTurn || stoppedByNotification || guidanceExpired(now)) null else snapshot(now)
        return ClusterRouteObservation(if (forHud) current?.forHud(now) else current, bindingGuidanceAt,
            lastExplicitRouteEnd.takeIf { it != 0L }, endedRouteStartedAt = endedRouteStartedAt,
            guidanceAt = lastUsableGuidanceAt.takeUnless { awaitingTurn }, routeGeneration = routeGeneration,
            notificationGuidanceFloor = notificationGuidanceFloor, sameRoadJunctionChangedAt = sameRoadJunctionChangedAt)
    }

    @Synchronized fun observeNotification(now: Long, notification: ClusterRouteObservation) {
        val terminalAt = notification.endedAt?.takeIf { notificationEndedLinkRoute(notification) }
        val boundary = terminalAt ?: replacementAfterLostLink(now, notification)
        if (boundary == null) {
            notificationTakeover?.takeIf { !it.joined }?.let { takeover ->
                val start = takeover.notification.confirmedStartedAt ?: return@let
                val incomingStart = notification.activeStartAfter(lastRouteEnd)
                if (incomingStart != null && incomingStart >= start && usableNotificationRoute(notification)) {
                    takeover.notification = notification
                } else if (notification.endedRouteStartedAt == start && notification.endedAt != null ||
                    notification.confirmedStartedAt == start && notification.removedAt?.let { now - it >= NOTIFICATION_HANDOFF_MS } == true) {
                    takeover.notification = notification.copy(guidanceAt = null)
                }
            }
            return
        }
        val displaced = lastUsableGuidance
        retireRoute(boundary)
        if (terminalAt == null) notificationTakeover = NotificationTakeover(displaced, notification)
        rawManeuver = null
        clearLanes()
        replanning = null
        cue = if (terminalAt != null) {
            notification.cue?.takeIf { it.state == 0 || it.state == 2 } ?: NavigationCue("", null, null, state = 0)
        } else null
        updated = boundary
        stoppedByNotification = terminalAt != null
    }

    private fun retireRoute(at: Long, allowPathReuse: Boolean = false) {
        lastRouteEnd = maxOf(lastRouteEnd, at)
        routeStartedAt = null
        endedRouteGeneration = routeGeneration
        routeGeneration = null
        routeHadUsableGuidance = false
        notificationGuidanceFloor = null
        lastUsableGuidance = null
        notificationTakeover = null
        hudPaths.end(at, allowPathReuse)
        resetBindingGuidance(resetHud = false)
    }

    private fun acceptsTakeoverGuidance(guidance: NavigationCue, now: Long): Boolean {
        val takeover = notificationTakeover ?: return true
        // The notification cannot attest to a Link path ID. Match its turn,
        // distance and any explicit next road before allowing Link to take over.
        val displaced = takeover.displacedGuidance
        if (displaced != null && guidance.maneuver == displaced.maneuver &&
            guidance.nextRoad == displaced.nextRoad && guidance.currentRoad == displaced.currentRoad &&
            distancesAgree(guidance.distanceMeters, displaced.distanceMeters) &&
            (guidance.remainingDistanceMeters == null || displaced.remainingDistanceMeters == null ||
                distancesAgree(guidance.remainingDistanceMeters, displaced.remainingDistanceMeters))) return false
        if (takeover.joined || !takeover.notification.guidanceWithinLease(now)) return true
        val notification = takeover.notification.cue ?: return false
        val road = notification.nextRoad.ifBlank { notification.instruction.substringAfter("进入", "").trim() }
        return guidance.maneuver != null && guidance.maneuver == notification.maneuver &&
            distancesAgree(guidance.distanceMeters, notification.distanceMeters) &&
            (road.isEmpty() || guidance.nextRoad == road)
    }

    private fun distancesAgree(a: Long?, b: Long?): Boolean =
        a != null && b != null && kotlin.math.abs(a - b) <= maxOf(20, b / 10)

    private fun ClusterRouteObservation.guidanceWithinLease(now: Long): Boolean =
        guidanceAt?.let { now - it in 0..ROUTE_OWNERSHIP_GRACE_MS } == true

    // A highlighted path change can precede its first full guidance packet.
    // Keep late packets from the old path out of the Car+ join in that interval.
    private fun expectCarPlusPath(path: Long, projectedHud: Boolean, revised: Boolean = false,
                                  confirmedRevision: Boolean = false) {
        if (!revised && (pendingCarPlusPath == path || pendingCarPlusPath == null && path == currentPath)) return
        if (projectedHud && (revised || cue != null || pendingCarPlusPath != null)) {
            clearLanes()
            sameRoadJunctionChangedAt = null
        }
        // A changed plan can reuse pathID. Keep the previous epoch only for
        // matching a repeated Car+ START followed by another fresh turn.
        pendingFromEpoch = carPlusEpoch.takeIf { currentPath != null && (path != currentPath || confirmedRevision) }
        pendingCarPlusPath = path
        signal = null
        beforeDirection = null
        carPlusStartedAt = null
        carPlusCrossedAt = null
    }

    private class ProjectedHudPaths {
        private val retired = mutableSetOf<Long>()
        private var active: Long? = null
        private var selected: Long? = null
        private var floor = Long.MIN_VALUE
        private var lastOrder = 0L
        private var boundaryOrder = 0L
        private var firstFlagFloor: Long? = null
        private var transferStart = 0L
        private var transferEnd = 0L
        private var sampleAt: Long? = null
        private var epoch = Long.MIN_VALUE
        private var epochStart = Long.MIN_VALUE

        fun reset() {
            retired.clear()
            active = null
            selected = null
            floor = Long.MIN_VALUE
            lastOrder = 0L
            boundaryOrder = 0L
            firstFlagFloor = null
            transferStart = 0L
            transferEnd = 0L
            sampleAt = null
        }

        fun end(at: Long, allowPathReuse: Boolean) {
            // Car+ can reuse path numbers after a real stop. Keep the receipt
            // floor even then, so a queued final turn cannot restart the trip.
            if (allowPathReuse) retired.clear()
            else {
                active?.let(retired::add)
                selected?.let(retired::add)
            }
            selected = null
            active = null
            sampleAt = null
            firstFlagFloor = null
            floor = maxOf(floor, at)
        }

        // Entries in the same callback share an order. A fragmented message
        // keeps the order of its first part, including within one millisecond.
        fun acceptsTime(at: Long, order: Long) = at >= floor && order >= lastOrder
        // Keep the selection's own batch. A separate update or older plan
        // that began inside this transfer is ambiguous even if it ends later.
        fun markBoundary(start: Long, end: Long) {
            transferStart = start
            transferEnd = end
        }
        fun interleaved(order: Long) = order > transferStart && order < transferEnd
        fun canRevise(order: Long) = order < lastOrder &&
            (order > boundaryOrder || firstFlagFloor?.let { order > it && order < boundaryOrder } == true)
        fun advance(at: Long, order: Long, boundary: Boolean, firstFlag: Boolean) {
            floor = maxOf(floor, at)
            if (boundary) {
                // A first turn can overtake its own plan while it is decoding.
                // Never cross the preceding selection, stop or route.
                firstFlagFloor = lastOrder.takeIf { firstFlag }
                boundaryOrder = maxOf(boundaryOrder, order)
            }
            lastOrder = maxOf(lastOrder, order)
        }
        fun belongsToRoute(path: Long): Boolean {
            val current = selected ?: active
            return path !in retired && (current == null || current == path)
        }
        // Before the first turn, an unretired alternative may replace the
        // selection. Returning to the displaced active path needs confirmation.
        fun acceptsPlan(path: Long) = path !in retired && (selected == null || path == selected || path != active)
        fun acceptsTurn(path: Long?, pending: Long?) =
            path !in retired && (path != null || retired.isEmpty()) &&
                (selected == null || selected == path) && (pending == null || pending == path)

        fun select(path: Long, at: Long, enabled: Boolean, revised: Boolean = false) {
            if (!enabled && active == null && selected == null || at < floor && !revised) return
            if (!revised && (path == selected || selected == null && path == active)) return
            selected?.let(retired::add)
            retired.remove(path)
            selected = path
            floor = maxOf(floor, at)
            sampleAt = null
        }

        fun observe(path: Long?, at: Long, pending: Long?, generation: Long, publishSystemTrip: Boolean) {
            sampleAt = null
            if (at < floor || !acceptsTurn(path, pending)) return
            if (path != null && path != active) {
                active?.let(retired::add)
                active = path
            }
            if (epoch != generation) {
                epoch = generation
                epochStart = at
            }
            selected = null
            if (publishSystemTrip) sampleAt = at
            floor = at
        }

        fun current(trip: CarPlusLinkTrip?): CarPlusLinkTrip? {
            val at = sampleAt ?: return null
            if (trip == null || trip.epoch != epoch) return null
            if (trip.guidanceAt == at && trip.startedAt == epochStart) return trip
            // A callback can sit behind route JSON decoding. Its queue time
            // must not turn pre-replan guidance into a fresh sample.
            return trip.copy(guidanceAt = at, startedAt = epochStart)
        }
    }

    private fun resetBindingGuidance(resetHud: Boolean = true) {
        earlyTable = null
        if (resetHud) hudPaths.reset()
        firstTurnOverlap = LongRange.EMPTY
        alternatePlan = null
        projectedGuidanceEpoch = null
        selectedFromEpoch = null
        pendingFromEpoch = null
        beforeDirection = null
        pendingCarPlusPath = null
        carPlusStartedAt = null
        carPlusCrossedAt = null
        clearRoutePlan()
        bindingGuidanceAt = null
        lastUsableGuidanceAt = null
        sameRoadJunctionChangedAt = null
    }

    private fun clearRoutePlan() {
        signal = null
        replaceRoutePlan(null)
        currentPath = null
        currentSegment = null
        projectedTurn = null
    }

    private fun replaceRoutePlan(plan: RoutePlan?) {
        if (routePlan == plan) return
        routePlan = plan
        signal = null
        cue = cue?.takeIf { it.upcomingManeuver != null }?.copy(upcomingManeuver = null) ?: cue
    }

    private fun pathId(value: Any?): Long? = when (value) {
        is Int -> value.toLong()
        is Long -> value
        is String -> value.toLongOrNull()
        else -> null
    }?.takeIf { it > 0 }

    private fun parseRoutePlan(data: org.json.JSONObject?): RoutePlan? {
        val path = pathId(data?.opt("highlightRoute")) ?: return null
        val segments = data?.optJSONObject("info")?.optJSONObject(path.toString())
            ?.optJSONArray("segmentInfo") ?: return null
        if (segments.length() !in 1..4096) return null
        return RoutePlan(path, List(segments.length()) { index ->
            val item = segments.optJSONObject(index)
            val icon = integer(item?.opt("iconType"), 65535)?.toInt()
            val length = integer(item?.opt("length"), 0xffffffffL)
            if (icon != null && length != null && length > 0) Segment(icon, length, AmapTrafficSignal.endpoints(item, length)) else null
        })
    }

    private fun preview(path: Long?, index: Int?, rawIcon: Int, distance: Long?, remaining: Long?): UpcomingNavigationManeuver? {
        val plan = routePlan?.takeIf { it.path == path } ?: return null
        val current = index?.let { plan.segments.getOrNull(it) } ?: return null
        if (current.icon != rawIcon || distance == null || distance > current.length || remaining == null) return null
        val upcoming = plan.segments.getOrNull(index + 1) ?: return null
        val turn = amapManeuvers[upcoming.icon] ?: return null
        if (distance + upcoming.length > remaining) return null
        return UpcomingNavigationManeuver(index + 1, turn.wireType, upcoming.length, turn.canonical, turn.label)
    }

    private fun guidanceExpired(now: Long) = cue?.state == 1 && now - fullGuidanceAt !in 0..LINK_GUIDANCE_MAX_AGE_MS

    @Synchronized fun snapshot(now: Long): NavigationCue? {
        if (token == 0L) return null
        val current = cue ?: return null
        // Keep the old junction internally for continuity checks, never as a
        // destination for the newly selected path awaiting its first turn.
        if (pendingCarPlusPath != null && current.maneuver == NavigationTurn.DESTINATION.wireType) return null
        // An explicit stop remains authoritative over an old notification. Lost live updates clear the arrow.
        if (guidanceExpired(now)) return NavigationCue("", null, null, state = 0)
        return if (current.lanes.isNotEmpty() && !lanesFresh(now)) current.copy(lanes = emptyList()) else current
    }

    private fun usableNotificationRoute(notification: ClusterRouteObservation): Boolean =
        notification.confirmedStartedAt?.let { it > lastRouteEnd } == true &&
            notification.hasGuidanceSince(notificationGuidanceFloor)

    private fun notificationEndedLinkRoute(notification: ClusterRouteObservation): Boolean {
        val end = notification.endedAt ?: return false
        val start = notification.endedRouteStartedAt ?: return false
        val linkStart = routeStartedAt ?: return false
        return start > lastRouteEnd && notification.hasGuidanceSince(notificationGuidanceFloor, notification.endedRouteGuidanceAt ?: end) &&
            start - fullGuidanceAt <= LINK_GUIDANCE_MAX_AGE_MS && end >= linkStart && end >= fullGuidanceAt
    }

    private fun linkLeaseActive(now: Long) = routeStartedAt != null && now - fullGuidanceAt in 0..ROUTE_OWNERSHIP_GRACE_MS

    private fun replacementAfterLostLink(now: Long, notification: ClusterRouteObservation): Long? {
        if (routeStartedAt == null || snapshot(now)?.isUsableInstrumentGuidance() == true ||
            !usableNotificationRoute(notification)) return null
        return notification.previousRouteRemovedAt?.takeIf { removed ->
            removed >= fullGuidanceAt && notification.activeStartAfter(removed) != null
        }
    }

    private fun activeLinkGeneration(now: Long, notification: ClusterRouteObservation): Long? =
        routeGeneration.takeIf {
            linkLeaseActive(now) && !notificationEndedLinkRoute(notification) && replacementAfterLostLink(now, notification) == null
        }

    @Synchronized fun ownedRouteGeneration(now: Long, notification: ClusterRouteObservation): Long? =
        activeLinkGeneration(now, notification) ?: notification.routeGeneration?.takeIf {
            usableNotificationRoute(notification) && notification.guidanceWithinLease(now)
        }

    fun ownsRoute(now: Long, notification: ClusterRouteObservation): Boolean = ownedRouteGeneration(now, notification) != null

    // Read-only desktop check. HUD rendering also updates signal/replanning state, so do
    // not call hudSnapshot from the desktop poller or let an expired Link hide fresh guidance.
    @Synchronized fun desktopGuidanceActive(now: Long, notification: ClusterRouteObservation): Boolean {
        if (snapshot(now).isGuiding() && !notificationEndedLinkRoute(notification)) return true
        return notification.cue.isGuiding() && usableNotificationRoute(notification) &&
            notification.guidanceWithinLease(now)
    }

    @Synchronized fun hudSnapshot(now: Long, notification: ClusterRouteObservation): NavigationCue? {
        val fallback = notification.cue?.takeIf {
            when (it.state) {
                1, 5 -> usableNotificationRoute(notification)
                0, 2 -> notification.endedAt?.let { end ->
                    end >= lastRouteEnd && notification.hasGuidanceSince(notificationGuidanceFloor, notification.endedRouteGuidanceAt ?: end) &&
                        routeStartedAt?.let { end >= it && end >= fullGuidanceAt } != false
                } == true
                else -> false
            }
        }?.let {
            val notificationGeneration = notification.routeGeneration ?: it.routeGeneration
            val linkGeneration = if (notificationGeneration != null && (it.state == 1 || it.state == 5)) {
                activeLinkGeneration(now, notification)
            } else null
            it.copy(routeGeneration = linkGeneration ?: notificationGeneration)
        }
        val link = snapshot(now) ?: return fallback
        if (guidanceExpired(now)) return fallback ?: link.copy(routeGeneration = routeGeneration)
        if (link.state != 1) {
            return fallback?.takeIf { it.state == 1 || it.state == 5 }
                ?: link.copy(routeGeneration = endedRouteGeneration)
        }
        if (notificationEndedLinkRoute(notification)) {
            return fallback ?: NavigationCue("", null, null, state = 0, routeGeneration = routeGeneration)
        }
        // A new notification can supersede the last complete route. A partial turn or
        // lane hint cannot end replanning, even if the notification has been removed.
        val latest = replanning?.updatedAt ?: fullGuidanceAt
        val fallbackAt = notification.guidanceAt
        if (fallback?.state == 5 && fallbackAt != null && fallbackAt > latest) {
            // A replanning hint for the live Link route does not start a second route.
            signal = null
            replanning = TimedNavigationCue(fallback.copy(routeGeneration = routeGeneration ?: fallback.routeGeneration), fallbackAt)
        } else if (fallback?.state == 1 && notification.confirmedStartedAt?.let { it > latest } == true) {
            replanning = null
        }
        val currentLink = link.copy(routeGeneration = routeGeneration)
        return replanning?.cue ?: if (link.isUsableInstrumentGuidance()) currentLink.forHud(now) else fallback ?: currentLink
    }
    private fun roadsAgree(a: String, b: String) = a.isEmpty() || b.isEmpty() || a == b

    private fun lanesFresh(now: Long) = linkLanesFresh(now, lanesAt, lanesConfirmedAt)

    private fun parseLanes(info: org.json.JSONObject, projectedHud: Boolean): LaneTable? {
        val path = if (projectedHud && info.has("pathID")) {
            pathId(info.opt("pathID")) ?: return null
        } else null
        val segment = if (projectedHud && info.has("curSegIdx")) {
            integer(info.opt("curSegIdx"), Int.MAX_VALUE.toLong())?.toInt() ?: return null
        } else null
        val count = integer(info.opt("laneCount"), 16)?.toInt() ?: return null
        val back = info.optJSONArray("backLane")
        val front = info.optJSONArray("frontLane")
        if (count > 0 && (back == null || front == null || back.length() != count || front.length() != count)) {
            reject("lane_count_mismatch")
            return null
        }
        val lanes = (0 until count).map { index ->
            val direction = integer(back!!.opt(index), 255)?.toInt() ?: return null
            val selected = integer(front!!.opt(index), 255)?.toInt() ?: return null
            NavigationLane(direction, selected in 0..12, selected.takeIf { it in 0..12 })
        }
        return LaneTable(path, segment, lanes)
    }

    // The gateway can supply the arrow when a Link icon is unmapped. Validate
    // the same junction in both arrival orders. Standalone HUD still requires
    // a complete, mapped turn before it can publish any of these lanes.
    private fun canAttachLanes(table: LaneTable, carPlus: Boolean, at: Long): Boolean {
        if (pendingCarPlusPath != null) return reject("await_turn")
        if (carPlus && rawManeuver == 15) return reject("destination")
        if (cue?.distanceMeters == null) return reject("no_distance")
        if (guidanceExpired(at)) return reject("expired")
        if (table.path != null && table.path != projectedTurn?.path) return reject("path_mismatch")
        if (table.segment != null && table.segment != projectedTurn?.segment) return reject("segment_mismatch")
        return true
    }

    private fun installLanes(table: LaneTable, at: Long) {
        val current = cue
        val lanes = table.lanes
        lanesAt = at.takeIf { lanes.isNotEmpty() }
        lanesConfirmedAt = null
        lanePath = table.path.takeIf { lanes.isNotEmpty() }
        laneSegment = table.segment.takeIf { lanes.isNotEmpty() }
        if (current == null) initialLanes = lanes else cue = current.copy(lanes = lanes)
    }

    private fun clearLanes() {
        lanesAt = null
        lanesConfirmedAt = null
        carPlusLaneOrder = null
        lanePath = null
        laneSegment = null
        initialLanes = emptyList()
    }

    private fun integer(value: Any?, maximum: Long): Long? {
        if (value !is Number) return null
        val d = value.toDouble()
        return value.toLong().takeIf { d.isFinite() && d == it.toDouble() && it in 0..maximum }
    }
    private companion object {
        const val ROUTE_OWNERSHIP_GRACE_MS = 45_000L
        const val END_SETTLE_MS = 2_000L
    }
}

// AMap AutoSDK ManeuverIconID -> CP maneuver type. Unknowns intentionally have no arrow.
internal val amapManeuvers = mapOf(
    2 to NavigationTurn.LEFT, 3 to NavigationTurn.RIGHT, 4 to NavigationTurn.SLIGHT_LEFT,
    5 to NavigationTurn.SLIGHT_RIGHT, 6 to NavigationTurn.SHARP_LEFT, 7 to NavigationTurn.SHARP_RIGHT,
    8 to NavigationTurn.UTURN, 9 to NavigationTurn.STRAIGHT, 11 to NavigationTurn.ROUNDABOUT_ENTER,
    12 to NavigationTurn.ROUNDABOUT_EXIT,
    19 to NavigationTurn.UTURN, 20 to NavigationTurn.CONTINUE,
    17 to NavigationTurn.ROUNDABOUT_ENTER, 18 to NavigationTurn.ROUNDABOUT_EXIT,
    21 to NavigationTurn.ROUNDABOUT_LEFT, 22 to NavigationTurn.ROUNDABOUT_RIGHT,
    23 to NavigationTurn.ROUNDABOUT_STRAIGHT, 24 to NavigationTurn.ROUNDABOUT_UTURN,
    25 to NavigationTurn.ROUNDABOUT_LEFT, 26 to NavigationTurn.ROUNDABOUT_RIGHT,
    27 to NavigationTurn.ROUNDABOUT_STRAIGHT, 28 to NavigationTurn.ROUNDABOUT_UTURN,
)

internal object AmapLinkNavigation {
    private val state = AmapLinkNavigationState(signalStrings = StatusStrings { id, args ->
        HyperCarRepo.applicationResources?.getString(id, *args).orEmpty()
    }, carPlusLog = { HyperCarRepo.log(it) }, onCarPlusReplan = { epoch, at ->
        CarWithNavigation.onCarPlusReplan(epoch, at)
    })
    fun begin() = HudSourceWrites.publish { state.begin() }
    fun onCarPlusWindow(at: Long) = state.onCarPlusWindow(at)
    fun clear(token: Long) = HudSourceWrites.publish { state.clear(token) }
    fun clear() = HudSourceWrites.publish { state.clear() }
    fun accept(token: Long, type: Int, data: org.json.JSONObject?, now: Long, completedAt: Long,
        message: LinkPayload.Message, payload: LinkPayload) =
        HudSourceWrites.publish {
            // A retired reader can finish decoding after rebind. It must not
            // observe notifications or alter the replacement binding's route.
            if (!state.ownsBinding(token)) return@publish false
            val carPlus = HyperCarRepo.carPlusLinkTripAllowed
            val xiaomi = HyperCarRepo.xiaomiInstrumentMapSelected
            val receivedAt = if (carPlus || xiaomi) message.receivedAt else completedAt
            if (type == 12 || type == 13) return@publish state.accept(token, type, data, now,
                carPlus = carPlus, receivedAt = receivedAt, xiaomiHud = xiaomi,
                order = message.order, completedOrder = message.completedOrder)
            if ((type == 4 || type == 100 || type == 200) && HyperCarRepo.mapNavigationAllowed && HyperCarRepo.hudNavigationAllowed) {
                state.observeNotification(now, AmapNavigation.clusterRoute(now))
            }
            val previousEnd = state.explicitRouteEnd()
            val previousRoute = state.ownedRouteGeneration(now, AmapNavigation.clusterRoute(now))
            // Both consumers need the path selection and original receipt time, even
            // when route parsing finishes after the projected window has changed.
            val accepted = state.accept(token, type, data, now, carPlus = carPlus,
                receivedAt = receivedAt, systemHud = HyperCarRepo.systemCarLifeBmwHudTripAllowed,
                xiaomiHud = xiaomi, order = message.order, completedOrder = message.completedOrder,
                laneRenewalAfter = payload.laneRenewalAfter, onSelection = payload::selected)
            if (accepted && HyperCarRepo.mapNavigationAllowed) {
                val route = state.ownedRouteGeneration(now, AmapNavigation.clusterRoute(now))
                if (route != null && route != previousRoute) RustCoreBridge.nativeBeginNavigationRoute()
                if (route == null && state.explicitRouteEnd() > previousEnd) RustCoreBridge.nativeEndNavigationRoute()
            }
            accepted
        }
    // The notification producer calls this while publishing the accepted notification.
    fun observeNotification(now: Long, notification: ClusterRouteObservation) = state.observeNotification(now, notification)
    fun routeInProgress(): Boolean? = state.routeInProgress()
    fun systemHudTrip(now: Long) = state.systemHudTrip(now)
    fun clusterRoute(now: Long, forHud: Boolean = false) = state.clusterRoute(now, forHud)
    fun carPlusTrip(now: Long, forHud: Boolean = false) = state.carPlusTrip(now, forHud)
    fun isCurrentCarPlusTrip(sample: CarPlusLinkTrip, now: Long) = state.isCurrentCarPlusTrip(sample, now)
    fun snapshot(): NavigationCue? = state.snapshot(android.os.SystemClock.elapsedRealtime())
    fun ownedRouteGeneration(now: Long, notification: ClusterRouteObservation) = state.ownedRouteGeneration(now, notification)
    fun ownsRoute(now: Long, notification: ClusterRouteObservation) = state.ownsRoute(now, notification)
    fun desktopGuidanceActive(now: Long) = state.desktopGuidanceActive(now, AmapNavigation.clusterRoute(now))
    fun hudSnapshot(now: Long, notification: ClusterRouteObservation) = state.hudSnapshot(now, notification)
}
