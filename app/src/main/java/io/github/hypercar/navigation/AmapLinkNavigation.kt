package io.github.hypercar.navigation

import io.github.hypercar.core.RustCoreBridge
import io.github.hypercar.core.StatusStrings
import io.github.hypercar.session.HyperCarRepo

/** Actual Link type 4 fields, verified against the installed app and a real navigation callback.
 * Maneuver IDs follow AMap's ManeuverIconID, not CarLife TurnKind or CarPlay maneuver enums. */
internal class AmapLinkNavigationState(private val signalStrings: StatusStrings? = null, private val wallClockMillis: () -> Long = System::currentTimeMillis) {
    private data class NotificationTakeover(
        val displacedGuidance: NavigationCue?,
        var notification: ClusterRouteObservation,
        var joined: Boolean = false,
    )
    private data class Segment(val icon: Int, val length: Long, val ends: List<AmapTrafficSignal.End>)
    private var signal: AmapTrafficSignal.Reading? = null
    private var signalEventAt = Long.MIN_VALUE
    private data class RoutePlan(val path: Long, val segments: List<Segment?>)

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
    // Car+ supplies its own arrow. Its Link samples must not confer instrument ownership.
    private var carPlusEpoch = 0L
    private var carPlusStartedAt: Long? = null
    private var carPlusCrossedAt: Long? = null
    private var pendingCarPlusPath: Long? = null
    private var selectedFromEpoch: Long? = null
    private var pendingFromEpoch: Long? = null
    private val retiredCarPlusPaths = mutableSetOf<Long>()
    private data class CrossingOrigin(val distance: Long, val remaining: Long)
    private var beforeDirection: CrossingOrigin? = null
    private var replanning: TimedNavigationCue? = null
    // Only a real type 14 may satisfy a new binding's lane timestamp check.
    private var lanesAt: Long? = null
    private var lanesConfirmedAt: Long? = null
    private var initialLanes = emptyList<NavigationLane>()
    private var routePlan: RoutePlan? = null
    private var currentPath: Long? = null
    // The cluster also consumes currentPath, including unselected packets. Its
    // last packet is not evidence of which path the HUD actually accepted.
    private val systemHudPaths = SystemHudPaths()
    private var currentSegment: Int? = null
    @Synchronized fun begin(): Long {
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
    @Synchronized fun accept(source: Long, type: Int, data: org.json.JSONObject?, now: Long,
                             carPlus: Boolean = false, receivedAt: Long = now, systemHud: Boolean = false): Boolean {
        if (source == 0L || source != token) return false
        val next = when (type) {
            1 -> {
                val plannedPath = pathId(data?.opt("highlightPathID")) ?: return false
                if (plannedPath != currentPath) signalEventAt = maxOf(signalEventAt, receivedAt)
                systemHudPaths.select(plannedPath, receivedAt, systemHud)
                expectCarPlusPath(plannedPath)
                if (routePlan?.path != plannedPath) replaceRoutePlan(null)
                return true
            }
            2 -> {
                val plan = parseRoutePlan(data)
                if (plan != routePlan) signalEventAt = maxOf(signalEventAt, receivedAt)
                replaceRoutePlan(plan)
                routePlan?.path?.let {
                    systemHudPaths.select(it, receivedAt, systemHud)
                    expectCarPlusPath(it)
                }
                return routePlan != null
            }
            4 -> {
                // Link may deliver a final guidance sample after the end event. Keep the
                // terminal cue long enough for the iAP2 worker to publish it.
                val previousState = cue?.state
                if (stoppedByNotification && now - lastRouteEnd in 0 until END_SETTLE_MS ||
                    (previousState == 0 || previousState == 2) && now - updated in 0 until END_SETTLE_MS) return false
                val info = data ?: return false
                val maneuver = integer(info.opt("curManeuverID"), 65535)?.toInt() ?: return false
                // segmentRemainDist is metres to the current segment end. routeRemainDist is NOT this distance.
                val distance = integer(info.opt("segmentRemainDist"), 0xffffffffL)
                val routeDistance = integer(info.opt("routeRemainDist"), 0xffffffffL)
                val routeRemainingSeconds = integer(info.opt("routeRemainTime"), 0xffffffffL)
                val estimatedArrival = routeRemainingSeconds?.takeIf { it > 0 }?.let { remaining ->
                    // Anchor the reported route duration to when Link supplied it.
                    val observedMillis = wallClockMillis()
                    if (observedMillis > 0) observedMillis / 1000 + remaining else null
                }
                val road = info.optString("nextRouteName").replace('\u0000', ' ').trim().take(100)
                val currentRoad = info.optString("curRouteName").replace('\u0000', ' ').trim().take(100)
                val action = amapManeuvers[maneuver]
                val path = pathId(info.opt("pathID"))
                // Only a new route selection can re-enable an earlier path on this binding.
                // Reject before touching segment, lanes, freshness or route generation.
                if (carPlus) {
                    // After a reroute, an anonymous turn cannot prove which trip it belongs to.
                    if (path == null && retiredCarPlusPaths.isNotEmpty()) return false
                    if (path in retiredCarPlusPaths || pendingCarPlusPath != null && path != pendingCarPlusPath) return false
                }
                val segment = integer(info.opt("curSegIdx"), Int.MAX_VALUE.toLong())?.toInt()
                // A partial turn can withdraw the old distance on a current route,
                // but cannot establish or refresh a route by itself.
                if (distance == null && (action == null || cue?.state != 1 || guidanceExpired(now))) return false
                val guidance = NavigationCue(listOfNotNull(action?.canonical, road.takeIf { it.isNotEmpty() }).joinToString(" "),
                    action?.wireType, distance, nextRoad = road, currentRoad = currentRoad, generatedTurnLabel = action?.label,
                    remainingDistanceMeters = routeDistance, remainingTimeSeconds = routeRemainingSeconds,
                    estimatedArrivalEpochSeconds = estimatedArrival)
                if (!acceptsTakeoverGuidance(guidance, now)) return false
                val previous = cue
                val segmentChanged = currentPath != null && path != null &&
                    (path != currentPath || segment != null && currentSegment != null && segment != currentSegment)
                // A partial turn also advances currentPath below. Retire the previous
                // trip now so the next complete sample must establish a new epoch.
                if (path != null && currentPath != null && path != currentPath) {
                    if (carPlus) currentPath?.let(retiredCarPlusPaths::add)
                    carPlusStartedAt = null
                }
                val origin = beforeDirection?.takeIf { rawManeuver == maneuver }
                beforeDirection = null
                if (pendingCarPlusPath != null && path != pendingCarPlusPath) {
                    carPlusStartedAt = null
                    carPlusCrossedAt = null
                } else if (distance != null && (carPlusStartedAt == null || now - fullGuidanceAt !in 0..GUIDANCE_MAX_AGE_MS)) {
                    selectedFromEpoch = pendingFromEpoch?.takeIf { path == pendingCarPlusPath }
                    pendingFromEpoch = null
                    pendingCarPlusPath = null
                    carPlusEpoch++
                    carPlusStartedAt = now
                    carPlusCrossedAt = null
                } else if (segmentChanged || distance == null) {
                    // Car+ can repeat its start message as AMap advances to the next segment.
                    // Require progress on the same path, not just a similar road name.
                    val oldRemaining = origin?.remaining ?: previous?.remainingDistanceMeters
                    val oldDistance = origin?.distance ?: previous?.distanceMeters
                    carPlusCrossedAt = now.takeIf {
                        distance != null && path != null && path == currentPath && segment != null &&
                            currentSegment?.let { old -> segment > old } == true &&
                            oldDistance != null && oldDistance in 0..15 && distance > oldDistance &&
                            oldRemaining != null && routeDistance != null && routeDistance in distance..oldRemaining &&
                            now - fullGuidanceAt in 0..5_000
                    }
                }
                if (systemHud) systemHudPaths.observe(path, receivedAt, pendingCarPlusPath, carPlusEpoch)
                val sameJunction = distance != null && previous?.state == 1 && rawManeuver == maneuver &&
                    !segmentChanged &&
                    (previous.nextRoad.isEmpty() || road.isEmpty() || previous.nextRoad == road) &&
                    (previous.currentRoad.isEmpty() || currentRoad.isEmpty() || previous.currentRoad == currentRoad) &&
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
                    sameRoadJunctionChangedAt = now.takeIf { previous?.state == 1 && rawManeuver == maneuver &&
                        road.isNotEmpty() && road == previous.nextRoad }
                }
                val passedLight = signal?.let { distance != null && distance < it.metersToTurn } == true
                if (!sameJunction || path != currentPath || segment != currentSegment || guidanceExpired(now) || passedLight) {
                    signal = null
                    signalEventAt = maxOf(signalEventAt, receivedAt)
                }
                // Car+ may send the lane layout only once on a long approach.
                // A gap or a missing segment between two known segments breaks continuity.
                val lostSegment = carPlus && (guidanceExpired(now) || path != currentPath ||
                    path != null && segment != currentSegment)
                if (!lanesFresh(now) || previous != null && (!sameJunction || lostSegment)) {
                    clearLanes()
                } else if (carPlus && sameJunction && path != null && segment != null &&
                    guidance.isUsableInstrumentGuidance() && estimatedArrival != null &&
                    routeDistance != null && routeDistance >= distance) {
                    lanesConfirmedAt = now
                }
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
                val info = data ?: return false
                val count = integer(info.opt("laneCount"), 16)?.toInt() ?: return false
                val back = info.optJSONArray("backLane")
                val front = info.optJSONArray("frontLane")
                if (count > 0 && (back == null || front == null || back.length() != count || front.length() != count)) return false
                val lanes = (0 until count).map { index ->
                    val direction = integer(back!!.opt(index), 255)?.toInt() ?: return false
                    val selected = integer(front!!.opt(index), 255)?.toInt() ?: return false
                    NavigationLane(direction, selected in 0..12, selected.takeIf { it in 0..12 })
                }
                lanesAt = now.takeIf { lanes.isNotEmpty() }
                lanesConfirmedAt = lanesAt
                if (current == null) initialLanes = lanes else cue = current.copy(lanes = lanes)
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
        if (next.state == 1 && (routeStartedAt == null || usableFullGuidance && !linkLeaseActive(now))) {
            routeStartedAt = now
            val joining = notificationTakeover?.takeIf { !it.joined && it.notification.guidanceWithinLease(now) }
            routeGeneration = joining?.notification?.routeGeneration ?: NavigationRouteGenerations.next()
        }
        if (usableFullGuidance) {
            // After a rebind's first usable sample, a previously cached notification
            // cannot attest to the route this binding just reported.
            if (bindingGuidanceAt == null && routeHadUsableGuidance) notificationGuidanceFloor = now
            if (lastUsableGuidanceAt?.let { now - it in 0..GUIDANCE_MAX_AGE_MS } != true) {
                bindingGuidanceAt = now
            }
            lastUsableGuidanceAt = now
            lastUsableGuidance = next
            routeHadUsableGuidance = true
            notificationTakeover?.joined = true
        }
        if ((type == 100 || type == 200) && routeStartedAt != null) {
            if (now > lastExplicitRouteEnd) {
                lastExplicitRouteEnd = now
                endedRouteStartedAt = routeStartedAt
            }
            retireRoute(now)
        }
        if (type == 4) {
            if (fullGuidance) fullGuidanceAt = now
            replanning = replanning?.takeIf { it.updatedAt > now }
        } else if (next.state != 1) {
            replanning = null
        }
        stoppedByNotification = stoppedByNotification && next.state != 1
        cue = next; updated = now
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
        val turn = snapshot(now)?.takeIf { it.state == 1 && it.distanceMeters != null } ?: return null
        return CarPlusLinkTrip(if (forHud) turn.forHud(now) else turn, carPlusEpoch, start, fullGuidanceAt, lanesAt, sameRoadJunctionChangedAt, carPlusCrossedAt, selectedFromEpoch)
    }

    @Synchronized fun systemHudTrip(now: Long): CarPlusLinkTrip? =
        if (stoppedByNotification || guidanceExpired(now)) null
        else systemHudPaths.current(carPlusTrip(now, true))

    @Synchronized fun clusterRoute(now: Long, forHud: Boolean = false): ClusterRouteObservation {
        val current = if (stoppedByNotification || guidanceExpired(now)) null else snapshot(now)
        return ClusterRouteObservation(if (forHud) current?.forHud(now) else current, bindingGuidanceAt,
            lastExplicitRouteEnd.takeIf { it != 0L }, endedRouteStartedAt = endedRouteStartedAt,
            guidanceAt = lastUsableGuidanceAt, routeGeneration = routeGeneration,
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

    private fun retireRoute(at: Long) {
        lastRouteEnd = maxOf(lastRouteEnd, at)
        routeStartedAt = null
        endedRouteGeneration = routeGeneration
        routeGeneration = null
        routeHadUsableGuidance = false
        notificationGuidanceFloor = null
        lastUsableGuidance = null
        notificationTakeover = null
        systemHudPaths.end(at)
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
    private fun expectCarPlusPath(path: Long) {
        if (pendingCarPlusPath == path || pendingCarPlusPath == null && path == currentPath) return
        pendingCarPlusPath?.let(retiredCarPlusPaths::add)
        retiredCarPlusPaths.remove(path)
        pendingFromEpoch = carPlusEpoch.takeIf { currentPath != null && path != currentPath }
        pendingCarPlusPath = path
        signal = null
        beforeDirection = null
        carPlusStartedAt = null
        carPlusCrossedAt = null
    }

    private class SystemHudPaths {
        private val retired = mutableSetOf<Long>()
        private var active: Long? = null
        private var selected: Long? = null
        private var floor = Long.MIN_VALUE
        private var sampleAt: Long? = null
        private var epoch = Long.MIN_VALUE
        private var epochStart = Long.MIN_VALUE

        fun reset() {
            retired.clear()
            active = null
            selected = null
            floor = Long.MIN_VALUE
            sampleAt = null
        }

        fun end(at: Long) {
            active?.let(retired::add)
            selected?.let(retired::add)
            selected = null
            active = null
            sampleAt = null
            floor = maxOf(floor, at)
        }

        fun select(path: Long, at: Long, enabled: Boolean) {
            if (!enabled && active == null && selected == null || at < floor) return
            if (path == selected || selected == null && path == active) return
            selected?.let(retired::add)
            retired.remove(path)
            selected = path
            floor = at
            sampleAt = null
        }

        fun observe(path: Long?, at: Long, pending: Long?, generation: Long) {
            sampleAt = null
            if (at < floor || path in retired || path == null && retired.isNotEmpty() ||
                selected != null && selected != path || pending != null && pending != path) return
            if (path != null && path != active) {
                active?.let(retired::add)
                active = path
            }
            if (epoch != generation) {
                epoch = generation
                epochStart = at
            }
            selected = null
            sampleAt = at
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
        if (resetHud) systemHudPaths.reset()
        retiredCarPlusPaths.clear()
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

    private fun guidanceExpired(now: Long) = cue?.state == 1 && now - fullGuidanceAt !in 0..GUIDANCE_MAX_AGE_MS

    @Synchronized fun snapshot(now: Long): NavigationCue? {
        if (token == 0L) return null
        val current = cue ?: return null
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
            start - fullGuidanceAt <= GUIDANCE_MAX_AGE_MS && end >= linkStart && end >= fullGuidanceAt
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
    private fun lanesFresh(now: Long): Boolean = lanesConfirmedAt?.let { now - it in 0..GUIDANCE_MAX_AGE_MS } == true

    private fun clearLanes() {
        lanesAt = null
        lanesConfirmedAt = null
        initialLanes = emptyList()
    }

    private fun integer(value: Any?, maximum: Long): Long? {
        if (value !is Number) return null
        val d = value.toDouble()
        return value.toLong().takeIf { d.isFinite() && d == it.toDouble() && it in 0..maximum }
    }
    private companion object {
        const val GUIDANCE_MAX_AGE_MS = 15_000L
        const val ROUTE_OWNERSHIP_GRACE_MS = 45_000L
        const val END_SETTLE_MS = 2_000L
    }
}

// AMap AutoSDK ManeuverIconID -> CP maneuver type. Unknowns intentionally have no arrow.
internal val amapManeuvers = mapOf(
    2 to NavigationTurn.LEFT, 3 to NavigationTurn.RIGHT, 4 to NavigationTurn.SLIGHT_LEFT,
    5 to NavigationTurn.SLIGHT_RIGHT, 6 to NavigationTurn.SHARP_LEFT, 7 to NavigationTurn.SHARP_RIGHT,
    8 to NavigationTurn.UTURN, 9 to NavigationTurn.STRAIGHT, 11 to NavigationTurn.ROUNDABOUT_ENTER,
    12 to NavigationTurn.ROUNDABOUT_EXIT, 19 to NavigationTurn.UTURN, 20 to NavigationTurn.CONTINUE,
    17 to NavigationTurn.ROUNDABOUT_ENTER, 18 to NavigationTurn.ROUNDABOUT_EXIT,
    21 to NavigationTurn.ROUNDABOUT_LEFT, 22 to NavigationTurn.ROUNDABOUT_RIGHT,
    23 to NavigationTurn.ROUNDABOUT_STRAIGHT, 24 to NavigationTurn.ROUNDABOUT_UTURN,
    25 to NavigationTurn.ROUNDABOUT_LEFT, 26 to NavigationTurn.ROUNDABOUT_RIGHT,
    27 to NavigationTurn.ROUNDABOUT_STRAIGHT, 28 to NavigationTurn.ROUNDABOUT_UTURN,
)

internal object AmapLinkNavigation {
    private val state = AmapLinkNavigationState(signalStrings = StatusStrings { id, args ->
        HyperCarRepo.applicationResources?.getString(id, *args).orEmpty()
    })
    fun begin() = HudSourceWrites.publish { state.begin() }
    fun clear(token: Long) = HudSourceWrites.publish { state.clear(token) }
    fun clear() = HudSourceWrites.publish { state.clear() }
    fun accept(token: Long, type: Int, data: org.json.JSONObject?, now: Long, receivedAt: Long = now) =
        HudSourceWrites.publish {
            if (type == 12 || type == 13) return@publish state.accept(token, type, data, now, receivedAt = receivedAt)
            if ((type == 4 || type == 100 || type == 200) && HyperCarRepo.mapNavigationAllowed && HyperCarRepo.hudNavigationAllowed) {
                state.observeNotification(now, AmapNavigation.clusterRoute(now))
            }
            val previousEnd = state.explicitRouteEnd()
            val previousRoute = state.ownedRouteGeneration(now, AmapNavigation.clusterRoute(now))
            val accepted = state.accept(token, type, data, now, carPlus = HyperCarRepo.carPlusLinkTripAllowed,
                receivedAt = receivedAt, systemHud = HyperCarRepo.systemCarLifeBmwHudTripAllowed)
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
    fun snapshot(): NavigationCue? = state.snapshot(android.os.SystemClock.elapsedRealtime())
    fun ownedRouteGeneration(now: Long, notification: ClusterRouteObservation) = state.ownedRouteGeneration(now, notification)
    fun ownsRoute(now: Long, notification: ClusterRouteObservation) = state.ownsRoute(now, notification)
    fun desktopGuidanceActive(now: Long) = state.desktopGuidanceActive(now, AmapNavigation.clusterRoute(now))
    fun hudSnapshot(now: Long, notification: ClusterRouteObservation) = state.hudSnapshot(now, notification)
}
