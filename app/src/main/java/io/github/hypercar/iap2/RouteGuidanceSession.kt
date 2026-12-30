package io.github.hypercar.iap2

import io.github.hypercar.core.HudGuidanceStatus
import io.github.hypercar.navigation.HudSignal
import io.github.hypercar.navigation.NavigationCue
import io.github.hypercar.navigation.NavigationLane
import io.github.hypercar.navigation.ProjectedHudSource
import io.github.hypercar.navigation.UpcomingNavigationManeuver
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.BitSet

/** One AirPlay session, including iAP2 reauthentication and component resubscriptions. */
internal class HudReplayHistory {
    private var latestRoute = 0L
    private val messages = BitSet()

    private fun index(component: Int, messageId: Int, maneuverIndex: Int): Int = component * 4 + when (messageId) {
        0x5202 -> if (maneuverIndex == 0) 0 else 3
        0x5201 -> 1
        0x5204 -> 2
        else -> error("Unexpected HUD replay message $messageId")
    }

    fun mayReplay(route: Long, component: Int, messageId: Int, maneuverIndex: Int = 0): Boolean =
        route > latestRoute || route == latestRoute && !messages[index(component, messageId, maneuverIndex)]

    fun record(route: Long, component: Int, messageId: Int, maneuverIndex: Int = 0) {
        if (route > latestRoute) {
            latestRoute = route
            messages.clear()
        }
        if (route == latestRoute) messages.set(index(component, messageId, maneuverIndex))
    }
}

/** Owned by ONE authenticated iAP2 worker, not by the Android callback thread. */
internal class RouteGuidanceSession(
    private val history: HudReplayHistory = HudReplayHistory(),
    private val receiverTripCache: ReceiverTripCache? = null,
    private val includeJunctionGeometry: Boolean = false,
    private val ccnc: Boolean = false,
    private val hft1: Boolean = false,
    private val log: (String) -> Unit,
) {
    private class Subscription(val source: Boolean, val support: Boolean) {
        @Volatile var active = true
        // A late write for the previous subscription must not satisfy a new start.
        var needsInitialStatus = true
        var lanePending: LanePublication? = null
        var laneWritten: LanePublication? = null
        @Volatile var maneuverWritten: WrittenManeuver? = null
        @Volatile var previewWritten: Pair<Long, UpcomingNavigationManeuver>? = null
    }
    private val subscribers = linkedMapOf<Int, Subscription>()
    private var previous: NavigationCue? = null
    private var published = false
    private val publishedComponents = mutableSetOf<Int>()
    private val publishedCurrentRoad = mutableSetOf<Int>()
    private val publishedLaneGuidance = mutableSetOf<Int>()
    private val publishedTrip = receiverTripCache ?: ReceiverTripCache()
    private val publishedActiveGuidance = mutableMapOf<Int, Guidance>()
    private var previousEnabled = false
    private var nextUpdate = 0L
    private var nextHeartbeat = 0L
    private var dirty = false
    private var diagnostic: String? = null
    var hudStatus: HudGuidanceStatus? = null
        private set
    private var receiveSupport: Boolean? = null
    private var currentRoadLimits = emptyMap<Int, Int>()
    private var maneuverTextLimits = emptyMap<Int, Iap2Messages.GuidanceTextLimits>()
    private var laneGuidanceSupported = false
    private var maneuverSupported = true
    private var declarationVersion = 0L
    private var laneSource: LaneSource? = null
    private var guidance: Guidance? = null
    private var sampledInstruction: String? = null
    private var sampledSignal: String? = null
    private var sampledPreview: UpcomingNavigationManeuver? = null
    private var guidanceVersion = 0L
    private var sampledTrip = TripFields()

    fun declareReceiveSupport(peer: Iap2Messages.Identification) {
        val ids = peer.declaredReceiveIds
        declareReceiveSupport(peer.acceptsRouteGuidance, peer.guidanceTextLimits.mapNotNull { (component, limits) ->
            limits.currentRoad?.let { component to it }
        }.toMap(),
            laneGuidanceSupported = ids?.containsAll(listOf(0x5201, 0x5202, 0x5204)) == true,
            maneuverSupported = ids?.contains(0x5202) != false,
            maneuverTextLimits = peer.guidanceTextLimits)
    }

    fun declareReceiveSupport(
        supported: Boolean?,
        roadLimits: Map<Int, Int> = emptyMap(),
        laneGuidanceSupported: Boolean = false,
        maneuverSupported: Boolean = true,
        maneuverTextLimits: Map<Int, Iap2Messages.GuidanceTextLimits> = emptyMap(),
    ) {
        val lanesChanged = this.laneGuidanceSupported != laneGuidanceSupported
        val maneuversChanged = this.maneuverSupported != maneuverSupported
        if (receiveSupport == supported && currentRoadLimits == roadLimits && !lanesChanged && !maneuversChanged &&
            this.maneuverTextLimits == maneuverTextLimits) return
        declarationVersion++
        // Freshly permitted consumers need the maneuver again before any reference.
        dirty = true
        nextUpdate = 0
        receiveSupport = supported
        currentRoadLimits = roadLimits
        this.laneGuidanceSupported = laneGuidanceSupported
        this.maneuverSupported = maneuverSupported
        this.maneuverTextLimits = maneuverTextLimits
        if (ccnc) {
            for ((id, limits) in maneuverTextLimits.entries.take(8)) {
                log("HUD: ccNC component=$id instruction_limit=${limits.instruction} next_road_limit=${limits.nextRoad} current_road_limit=${roadLimits[id]}")
            }
        }
        log("HUD: 0x1d01 receive_52xx=${supported?.toString() ?: "unknown"} receive_5204=$laneGuidanceSupported")
    }

    private fun concat(vararg parts: ByteArray): ByteArray = parts.fold(byteArrayOf()) { a, b -> a + b }

    fun handle(frame: Iap2Csm.Frame, onRevoked: (() -> Unit)? = null): Boolean {
        if (frame.messageId != 0x5200 && frame.messageId != 0x5203) return false
        val params = Iap2Csm.parseParams(frame.body)
        val components = if (frame.messageId == 0x5203 && frame.body.isEmpty()) {
            // A receiver-wide STOP also retires fields kept across reauthentication on this link.
            subscribers.keys + publishedTrip.components.keys
        } else {
            val componentFields = params.filter { it.id == 0 }
            if (params.sumOf { it.value.size + Iap2Csm.PARAM_HEADER_BYTES } != frame.body.size ||
                componentFields.isEmpty() || componentFields.any { it.value.size != 2 }) {
                log("HUD: invalid subscription id=0x${frame.messageId.toString(16)} bytes=${frame.body.size}")
                return true
            }
            componentFields.mapTo(linkedSetOf()) { it.asU16List().single() }
        }
        if (frame.messageId == 0x5203) {
            for (component in components) {
                subscribers.remove(component)?.active = false
                publishedComponents.remove(component)
                publishedCurrentRoad.remove(component)
                publishedLaneGuidance.remove(component)
                publishedTrip.components.remove(component)
                publishedActiveGuidance.remove(component)
            }
            onRevoked?.invoke()
            components.forEach { log("HUD: unsubscribe component=$it") }
        } else {
            val source = params.any { it.id == 1 && it.value.isEmpty() }
            val support = params.any { it.id == 2 && it.value.isEmpty() }
            val subscribed = mutableListOf<Int>()
            for (component in components) {
                if (component !in subscribers && subscribers.size >= 4) continue
                publishedTrip.components.getOrPut(component) { ReceiverTripCache.Component() }
                subscribers.put(component, Subscription(source, support))?.active = false
                dirty = true
                nextUpdate = 0
                subscribed += component
            }
            onRevoked?.invoke()
            subscribed.forEach { log("HUD: subscribe component=$it source=$source support=$support") }
        }
        return true
    }

    private data class LaneSource(val lanes: List<NavigationLane>, val maneuver: Int, val road: String, val nextRoad: String)
    private data class LanePublication(
        val authority: HudLaneAuthority?, val source: LaneSource, val turn: Guidance, val declaration: Long,
    )
    private data class ManeuverPublication(
        val guidanceVersion: Long, val instruction: String, val declaration: Long, val lanes: LanePublication?,
    )

    private data class WrittenManeuver(
        val base: ManeuverPublication, val signal: HudSignal? = null, val nextSignalAt: Long = 0L,
    )

    private fun signalDescription(instruction: String, signal: String?, limit: Int): String? {
        if (signal.isNullOrBlank() || instruction.isBlank()) return null
        // Leave room for the NUL. Never cut the turn or publish a partial countdown.
        return "$instruction · $signal".takeIf { it.encodeToByteArray().size < minOf(limit, 513) }
    }

    private data class Guidance(val state: Int, val source: String, val routeGeneration: Long?,
                                val maneuver: Int?, val road: String, val nextRoad: String,
                                val generatedTurnLabel: Int?, val sourceInstruction: String?, val autoSequence: Int?,
                                val projected: ProjectedHudSource?) {
        val active: Boolean get() = state == 1 || state == 5
    }

    private fun routeGuidance(cue: NavigationCue?) =
        cue?.let { turn ->
            // A generated instruction has a stable turn label. Free-form map instructions can
            // carry a real change of maneuver even when the other fields stay the same.
            Guidance(turn.state, turn.sourceName, turn.routeGeneration, turn.maneuver, turn.currentRoad, turn.nextRoad,
                turn.generatedTurnLabel, if (turn.generatedTurnLabel == null) turn.instruction else null,
                turn.autoManeuverSequence, turn.projectedHudSource)
        }

    private fun missingTrip(cue: NavigationCue?): Boolean = cue?.state == 1 &&
        (cue.estimatedArrivalEpochSeconds?.let { it > 0 } != true ||
            cue.remainingDistanceMeters?.let { it in 0..0xffff_ffffL } != true)

    // HFT1 can be offered a real junction even when the gateway has no trip totals.
    // Keep the junction distance in 0x0a only. Never infer arrival or route distance.
    private fun waitingForTrip(cue: NavigationCue?): Boolean = missingTrip(cue) &&
        !(hft1 && maneuverSupported && cue?.maneuver != null && cue.instruction.isNotBlank() &&
            (cue.distanceMeters ?: 0L) > 0L)

    private fun hudCue(cue: NavigationCue?): NavigationCue? = if (waitingForTrip(cue)) {
        // MGU22 retains optional fields after state zero. Keep guidance inactive while
        // its real trip metadata is unavailable, rather than reactivating cached totals.
        cue!!.copy(state = 0, maneuver = null, distanceMeters = null, instruction = "",
            nextRoad = "", currentRoad = "", estimatedArrivalEpochSeconds = null,
            remainingDistanceMeters = null, remainingTimeSeconds = null, lanes = emptyList(), upcomingManeuver = null, hudSignal = null)
    } else cue

    internal class ReceiverTripCache {
        internal class Component(
            var trip: TripFields = TripFields(),
            var active: Boolean = false,
            var inactiveSentForMissingFields: Boolean = false,
        )
        internal val components = mutableMapOf<Int, Component>()
    }

    internal data class TripFields(
        val eta: Boolean = false, val time: Boolean = false, val distance: Long? = null, val segment: Long? = null,
    ) {
        fun hasFieldsMissingFrom(other: TripFields): Boolean =
            (eta && !other.eta) || (time && !other.time) || (distance != null && other.distance == null) ||
                (segment != null && other.segment == null)

        fun matchesCurrent(other: TripFields): Boolean =
            distance == other.distance && segment == other.segment && !hasFieldsMissingFrom(other)

        // The receiver merges optional fields. Omitting a field from a packet does not erase it.
        fun appliedAfter(previous: TripFields?) = TripFields(
            eta || previous?.eta == true, time || previous?.time == true,
            distance ?: previous?.distance, segment ?: previous?.segment,
        )
    }

    private fun segmentDistance(cue: NavigationCue?): Long? =
        cue?.takeIf { it.state == 1 && it.maneuver != null && maneuverSupported }?.distanceMeters

    private fun previewFor(cue: NavigationCue?) =
        cue?.takeIf { it.state == 1 && it.maneuver != null }?.upcomingManeuver
            ?.takeIf { it.distanceFromPreviousMeters in 0..0xffff_ffffL && it.maneuver in 0..53 }

    private fun acceptsManeuver(component: Int) = maneuverTextLimits[component]?.maneuverCapacity != 0

    private fun acceptsLanes(component: Int) =
        acceptsManeuver(component) && maneuverTextLimits[component]?.laneGuidanceCapacity != 0

    private fun acceptsPreview(component: Int) =
        maneuverSupported && (maneuverTextLimits[component]?.maneuverCapacity ?: 0) >= 2

    private fun TripFields.forComponent(component: Int) =
        if (acceptsManeuver(component)) this else copy(segment = null)

    private fun distanceFields(first: Int, meters: Long): List<ByteArray> {
        // MGU22 display units are separate from the text: 0 = kilometers, 2 = meters.
        val kilometers = meters >= 1000
        // ccNC can display 4.8 km but renders a three-decimal value as 47xx km
        // (#607). Keep the binary distance exact, including for the next maneuver.
        val text = if (kilometers) {
            val km = BigDecimal.valueOf(meters, 3)
            (if (ccnc) km.setScale(1, RoundingMode.HALF_UP) else km).stripTrailingZeros().toPlainString()
        } else meters.toString()
        return listOf(Iap2Csm.u32(first, meters), Iap2Csm.string(first + 1, text),
            Iap2Csm.u8(first + 2, if (kilometers) 0 else 2))
    }

    private fun tripFields(cue: NavigationCue?): TripFields {
        val current = cue?.takeIf { it.state == 1 } ?: return TripFields()
        return TripFields(current.estimatedArrivalEpochSeconds?.let { it > 0 } == true,
            current.remainingTimeSeconds?.let { it >= 0 } == true,
            current.remainingDistanceMeters?.takeIf { it in 0..0xffff_ffffL }, segmentDistance(current))
    }

    private fun laneGuidance(cue: NavigationCue?): LaneSource? {
        val active = cue?.takeIf { it.state == 1 && it.lanes.isNotEmpty() } ?: return null
        return active.maneuver?.let { LaneSource(active.lanes, it, active.currentRoad, active.nextRoad) }
    }

    fun refreshLaneSource(enabled: Boolean, cue: NavigationCue?) {
        val current = hudCue(cue).takeIf { enabled }
        sampledInstruction = current?.instruction
        sampledSignal = current?.hudSignal?.text
        sampledTrip = tripFields(current)
        val preview = previewFor(current)
        if (sampledPreview != preview) {
            sampledPreview = preview
            dirty = true
            nextUpdate = 0
        }
        val currentGuidance = routeGuidance(current)
        if (currentGuidance != guidance) {
            val previousGuidance = guidance
            val newCarLifeTurn = current?.usesMatchedTrip == true &&
                currentGuidance?.state == 1 && currentGuidance.maneuver != null &&
                (previousGuidance == null || currentGuidance.maneuver != previousGuidance.maneuver ||
                    currentGuidance.nextRoad != previousGuidance.nextRoad ||
                    currentGuidance.routeGeneration != previousGuidance.routeGeneration)
            // A signal-only write stays supplemental. A new Auto junction or a switch to/from
            // the phone must replace the previous arrow immediately, even on the same road.
            val autoTurnChanged = previousGuidance?.autoSequence != currentGuidance?.autoSequence ||
                currentGuidance?.autoSequence != null && currentGuidance.routeGeneration != previousGuidance?.routeGeneration
            val projectedChanged = currentGuidance?.projected != null &&
                currentGuidance.projected != previousGuidance?.projected
            if (newCarLifeTurn || autoTurnChanged || projectedChanged || previousGuidance?.active == true &&
                (currentGuidance?.active != true || currentGuidance.state == 5 && previousGuidance.state != 5)) nextUpdate = 0
            guidanceVersion++
            guidance = currentGuidance
            dirty = true
        }
        val newSource = laneGuidance(current)
        if (newSource != laneSource) {
            if (laneSource != null && publishedLaneGuidance.isNotEmpty()) nextUpdate = 0
            laneSource = newSource
        }
    }

    fun updates(now: Long, enabled: Boolean, cue: NavigationCue?): List<Iap2Csm.Frame> {
        return queuedUpdates(now, enabled, cue).map { message ->
            message.commitStart?.invoke()
            message.onWritten?.invoke()
            message.frame
        }
    }

    fun queuedUpdates(
        now: Long, enabled: Boolean, cue: NavigationCue?,
        liveCue: (() -> Pair<Boolean, NavigationCue?>)? = null,
        receiverConfirmed: ((Long) -> Boolean)? = null,
        replayWritten: ((Long, Int, Int, Int) -> Boolean)? = null,
        laneGrant: ((Long) -> Long?)? = null,
    ): List<Iap2QueuedControl> {
        refreshLaneSource(enabled, cue)
        val status = when {
            receiveSupport == false -> "blocked_by_receive_declaration"
            !enabled -> "disabled"
            subscribers.isEmpty() && cue?.state == 1 -> "source_ready_wait_subscription"
            subscribers.isEmpty() -> "wait_source_and_subscription"
            cue == null -> "subscribed_wait_source"
            waitingForTrip(cue) || (missingTrip(cue) && subscribers.keys.none(::acceptsManeuver)) ->
                "subscribed_wait_trip_metadata"
            missingTrip(cue) -> "hft1_turn_without_full_trip"
            cue.state != 1 -> "subscribed_no_active_route"
            cue.maneuver == null -> "subscribed_unknown_maneuver"
            else -> "source_and_subscription_ready"
        }
        val sourceStatus = if (enabled && cue?.state == 1 && subscribers.isNotEmpty()) {
            val fields = tripFields(cue)
            "$status eta_present=${fields.eta} total_distance_present=${fields.distance != null}"
        } else status
        if (diagnostic != sourceStatus) {
            diagnostic = sourceStatus
            hudStatus = when (status) {
                "disabled" -> null
                "blocked_by_receive_declaration" -> HudGuidanceStatus.NOT_DECLARED
                "source_ready_wait_subscription", "wait_source_and_subscription" -> HudGuidanceStatus.WAIT_SUBSCRIPTION
                "subscribed_wait_trip_metadata" -> HudGuidanceStatus.WAIT_TRIP
                "source_and_subscription_ready", "hft1_turn_without_full_trip" -> HudGuidanceStatus.READY
                else -> HudGuidanceStatus.WAIT_SOURCE
            }
            log("HUD: status=$sourceStatus subscribers=${subscribers.size}; source readiness is separate from vehicle subscription and display")
        }
        if (receiveSupport == false) return emptyList()
        if (subscribers.isEmpty()) { published = false; previous = null; publishedComponents.clear(); return emptyList() }
        if (enabled) io.github.hypercar.navigation.BaiduNavigation.requestTrip(cue, hud = true)
        val current = hudCue(cue).takeIf { enabled }
        // Box 0x6317c..0x6323c stores the subscription without inventing an initial
        // navigation state. Still clear a route once when a previously published source ends.
        if (current == null && publishedComponents.isEmpty() && subscribers.values.none { it.needsInitialStatus } &&
            (receiverTripCache == null || subscribers.keys.none { publishedTrip.components.getValue(it).active })) return emptyList()
        // When scope/source disappears send one no-route update to clear the old arrow.
        // Signal ticks and expiry must not consume the normal turn/status update budget.
        val baseCue = if (current?.hudSignal != null) current.copy(hudSignal = null) else current
        val unchanged = !dirty && published && baseCue == previous && enabled == previousEnabled
        val heartbeat = unchanged && current?.state == 1 && now >= nextHeartbeat
        // Replanning preserves the trip cache until active guidance can validate its fields.
        val tripResets = if (current?.state == 1) subscribers.keys.filterTo(mutableSetOf()) {
            val cache = publishedTrip.components.getValue(it)
            !cache.inactiveSentForMissingFields && cache.trip.hasFieldsMissingFrom(sampledTrip.forComponent(it))
        } else emptySet()
        val sourceHasManeuver = current?.state == 1 && current.maneuver != null && maneuverSupported
        val proposedLanes = if (laneGuidanceSupported && sourceHasManeuver) {
            laneGroups(current!!.lanes, current.maneuver)
        } else null
        val currentRoute = current?.routeGeneration?.takeIf { sourceHasManeuver }
        val proposedPublication = if (proposedLanes != null) {
            val source = laneSource
            val turn = guidance
            val authority = currentRoute?.let { route -> laneGrant?.invoke(route)?.let { HudLaneAuthority(route, it) } }
            if (source != null && turn != null && (laneGrant == null || authority != null))
                LanePublication(authority, source, turn, declarationVersion)
            else null
        } else null
        val pendingReplay = if (currentRoute != null && guidance != null && receiverConfirmed != null &&
            publishedActiveGuidance.containsValue(guidance) && receiverConfirmed(currentRoute)) {
            buildMap {
                for ((component, published) in publishedActiveGuidance) {
                    if (published != guidance || component in tripResets || !acceptsManeuver(component)) continue
                    val messages = buildList {
                        if (proposedPublication != null && laneGrant == null && acceptsLanes(component)) add(0x5204 to 0)
                        add(0x5202 to 0)
                        if (sampledPreview != null && acceptsPreview(component)) add(0x5202 to 1)
                        add(0x5201 to 0)
                    }
                    val pending = messages.filter { (id, slot) ->
                        history.mayReplay(currentRoute, component, id, slot) &&
                            replayWritten?.invoke(currentRoute, component, id, slot) != true
                    }
                    if (pending.isNotEmpty()) put(component, pending)
                }
            }
        } else emptyMap()
        val needsInactive = tripResets.any { publishedTrip.components.getValue(it).active }
        val replayOnly = !needsInactive && (now < nextUpdate ||
            (unchanged && (!heartbeat || pendingReplay.isNotEmpty())))
        val needsLaneWrite = proposedPublication?.authority != null && subscribers.any { (component, subscription) ->
            acceptsLanes(component) && component !in tripResets && subscription.lanePending != proposedPublication &&
                (subscription.laneWritten != proposedPublication || subscription.lanePending != null)
        }
        // Only decorate an already delivered maneuver on an otherwise idle poll.
        val signalOnly = replayOnly && pendingReplay.isEmpty() && !needsLaneWrite
        if (signalOnly && (!sourceHasManeuver || dirty || tripResets.isNotEmpty() ||
                sampledSignal == null && subscribers.values.none { it.maneuverWritten?.signal != null })) return emptyList()
        val frames = mutableListOf<Iap2QueuedControl>()
        val version = declarationVersion
        val routeVersion = guidanceVersion
        val route = guidance
        val source = laneSource
        var laneStatus = ""
        for ((component, subscription) in subscribers) {
            val hasManeuver = sourceHasManeuver && acceptsManeuver(component)
            val preview = sampledPreview.takeIf { hasManeuver && acceptsPreview(component) }
            val previewPublication = preview?.let { routeVersion to it }
            val lanePublication = proposedPublication.takeIf { acceptsLanes(component) }
            val laneGroups = proposedLanes.takeIf { lanePublication != null }
            val trip = sampledTrip.forComponent(component)
            val cache = publishedTrip.components.getValue(component)
            if (current == null && component !in publishedComponents && !subscription.needsInitialStatus &&
                (receiverTripCache == null || !cache.active)) continue
            val replay = pendingReplay[component].orEmpty()
            val replayPrimary = (0x5202 to 0) in replay
            val replayPreview = (0x5202 to 1) in replay
            val replayStatus = (0x5201 to 0) in replay
            val replayLanes = (0x5204 to 0) in replay
            val needsLane = lanePublication?.authority != null &&
                (subscription.laneWritten != lanePublication || subscription.lanePending != null)
            if (signalOnly) {
                if (!hasManeuver || component !in publishedComponents) continue
            } else if (replayOnly && replay.isEmpty() && !needsLane) continue
            var batchCurrent = true
            fun add(
                id: Int, body: ByteArray, referencesLanes: Boolean, reset: TripFields? = null,
                requiredTrip: TripFields? = null, supplemental: Boolean = false,
                laneCurrent: () -> Boolean = { true }, onWritten: (() -> Unit)? = null,
                onLaneDiscarded: (() -> Unit)? = null,
                retainHudFieldsOnRetirement: (() -> Unit)? = null, checksPreview: Boolean = false, maneuverIndex: Int = 0,
                commitStart: (() -> Boolean)? = null,
            ) {
                val replayFrame = if (supplemental) HudReplayFrame(checkNotNull(currentRoute), component, maneuverIndex) else null
                fun canReplay() = replayFrame == null || receiverConfirmed?.invoke(replayFrame.route) == true
                fun tripStillCurrent(latest: TripFields): Boolean {
                    val required = requiredTrip ?: return true
                    // An HFT1 status-only component is inactive without totals. An ETA
                    // arriving on the same turn can activate it without changing distance.
                    if (hft1 && !hasManeuver && current?.state == 1 && required.distance != null &&
                        required.eta != latest.eta) return false
                    return required.matchesCurrent(latest)
                }
                val sourceCurrent = liveCue?.let { lookup ->
                    {
                        val (liveEnabled, liveCue) = lookup()
                        val live = hudCue(liveCue).takeIf { liveEnabled }
                        val liveTrip = tripFields(live).forComponent(component)
                        liveEnabled == enabled && route == routeGuidance(live) &&
                            (id != 0x5202 || current?.instruction == live?.instruction) &&
                            (!signalOnly || current?.hudSignal?.text == live?.hudSignal?.text) &&
                            (!checksPreview || preview == previewFor(live)) &&
                            canReplay() &&
                            (!referencesLanes || source == laneGuidance(live)) &&
                            (reset == null || reset.hasFieldsMissingFrom(liveTrip)) &&
                            tripStillCurrent(liveTrip) &&
                            // The native writer can still hold a ticket after STOP + START with the same cue.
                            subscription.active
                    }
                }
                frames += Iap2QueuedControl(Iap2Csm.Frame(id, body), canStart = {
                    batchCurrent && subscription.active && version == declarationVersion && routeVersion == guidanceVersion &&
                        (id != 0x5202 || current?.instruction == sampledInstruction) &&
                        (!signalOnly || current?.hudSignal?.text == sampledSignal) &&
                        (!checksPreview || preview == sampledPreview) &&
                        (sourceCurrent != null || canReplay()) &&
                        (reset == null || cache.active && reset.hasFieldsMissingFrom(sampledTrip.forComponent(component))) &&
                        (requiredTrip == null || tripStillCurrent(sampledTrip.forComponent(component))) &&
                        (!referencesLanes || source == laneSource) && laneCurrent() && (sourceCurrent?.invoke() != false)
                }, commitStart = {
                    if (replayFrame != null) history.record(replayFrame.route, component, id, maneuverIndex)
                    commitStart?.invoke() ?: true
                }, onDiscarded = {
                    onLaneDiscarded?.invoke()
                    if (!signalOnly && batchCurrent && subscription.active && replayFrame == null) {
                        dirty = true
                        nextUpdate = 0
                    }
                    // If a description never started, the following status must not reference it.
                    batchCurrent = false
                }, onWritten = onWritten, liveSourceAllowsFirstWrite = sourceCurrent, hudReplay = replayFrame,
                    hudLaneAuthority = lanePublication?.authority?.takeIf { referencesLanes },
                    retainHudFieldsOnRetirement = retainHudFieldsOnRetirement)
            }
            if (component in tripResets) {
                if (!cache.active) continue
                // MGU22 state zero hides guidance. The receiver retains optional fields
                // until it stops/starts its subscription (carplay 0x453068 / 0x45364c).
                // After this update, keep the cache and let the next valid turn through
                // even if its source has no replacement for the missing trip fields.
                val fields = mutableListOf(Iap2Csm.u16(0, component), Iap2Csm.u8(1, 0),
                    Iap2Csm.u16(0x0e, 0), Iap2Csm.param(0x0d, byteArrayOf()))
                if (component in publishedLaneGuidance) {
                    fields += Iap2Csm.u16(0x11, 0)
                    fields += Iap2Csm.u8(0x12, 0)
                }
                add(0x5201, concat(*fields.toTypedArray()), referencesLanes = false, reset = cache.trip) {
                    if (publishedTrip.components[component] === cache) {
                        if (receiverTripCache == null) cache.trip = TripFields()
                        else cache.inactiveSentForMissingFields = true
                        cache.active = false
                        publishedComponents.remove(component)
                        if (receiverTripCache == null) publishedCurrentRoad.remove(component)
                        publishedLaneGuidance.remove(component)
                        subscription.laneWritten = null
                        subscription.maneuverWritten = null
                        subscription.previewWritten = null
                        publishedActiveGuidance.remove(component)
                        dirty = true
                        nextUpdate = 0
                    }
                    true
                }
                continue
            }
            if (receiverTripCache == null && tripResets.isNotEmpty()) continue
            if (needsLane && laneGroups != null) {
                if (subscription.lanePending != lanePublication) {
                    subscription.lanePending = lanePublication
                    add(0x5204, concat(Iap2Csm.u16(0, component), Iap2Csm.u16(1, 0), *laneGroups), referencesLanes = true,
                        laneCurrent = { subscription.lanePending === lanePublication },
                        onWritten = {
                            if (subscription.active && subscription.lanePending === lanePublication) {
                                subscription.lanePending = null
                                subscription.laneWritten = lanePublication
                                dirty = true
                                nextUpdate = 0
                            }
                        }, onLaneDiscarded = {
                            if (subscription.lanePending === lanePublication) subscription.lanePending = null
                        })
                }
                continue
            }
            if (laneGrant == null && laneGroups != null && (replayLanes ||
                    !replayOnly && subscription.laneWritten != lanePublication)) {
                add(0x5204, concat(Iap2Csm.u16(0, component), Iap2Csm.u16(1, 0), *laneGroups),
                    referencesLanes = true, supplemental = replayLanes) {
                    subscription.laneWritten = lanePublication
                    true
                }
            }
            val laneReferencesCurrent = {
                lanePublication?.authority == null || subscription.lanePending == null && subscription.laneWritten == lanePublication
            }
            val maneuver = current?.takeIf { hasManeuver }?.let {
                ManeuverPublication(routeVersion, it.instruction, version, lanePublication)
            }
            val written = subscription.maneuverWritten
            if (maneuver != null && (signalOnly || (!replayOnly && maneuver != written?.base) || replayPrimary)) {
                val limits = maneuverTextLimits[component]
                // ccNC draws its own left/right arrow next to a narrow description (#581).
                // Keep the original publication identity for replay and late-write checks.
                val instruction = if (ccnc && current?.generatedTurnLabel != null &&
                    (current.maneuver == 1 || current.maneuver == 2) && current.nextRoad.isNotBlank()
                ) current.nextRoad else maneuver.instruction
                val description = if (signalOnly) {
                    if (written == null || maneuver != written.base) continue
                    val decorated = signalDescription(instruction, sampledSignal, limits?.instruction ?: 513)
                    if (decorated == null && written.signal == null) continue
                    // Throttle countdown ticks only. A different light color supersedes the written one.
                    if (decorated != null && written.signal?.color == current.hudSignal?.color &&
                        (sampledSignal == written.signal?.text || now < written.nextSignalAt)) continue
                    decorated
                } else null
                add(0x5202, concat(
                    Iap2Csm.u16(0, component), Iap2Csm.u16(1, 0),
                    textField(2, description ?: instruction, limits?.instruction ?: 513, allowEmpty = true) ?: byteArrayOf(),
                    Iap2Csm.u8(3, current!!.maneuver!!),
                    textField(4, current.nextRoad, limits?.nextRoad ?: 513) ?: byteArrayOf(),
                    maneuverGeometryFields(current.maneuver!!),
                    ), referencesLanes = laneGroups != null, supplemental = replayPrimary,
                    checksPreview = signalOnly && acceptsPreview(component),
                    laneCurrent = { laneReferencesCurrent() && (!signalOnly || subscription.maneuverWritten === written) },
                    onWritten = {
                        if (subscription.active && (!signalOnly || subscription.maneuverWritten === written)) {
                            subscription.maneuverWritten = if (description != null) {
                                WrittenManeuver(maneuver, current.hudSignal, now + 1_000)
                            } else WrittenManeuver(maneuver)
                        }
                    })
            }
            if (signalOnly) continue
            if (preview != null && (replayPreview || !replayOnly && previewPublication != subscription.previewWritten)) {
                val limits = maneuverTextLimits[component]
                val previewFields = listOfNotNull(
                    Iap2Csm.u16(0, component), Iap2Csm.u16(1, 1),
                    textField(2, preview.instruction, limits?.instruction ?: 513, allowEmpty = true),
                    Iap2Csm.u8(3, preview.maneuver),
                ) + distanceFields(5, preview.distanceFromPreviousMeters) + listOf(maneuverGeometryFields(preview.maneuver))
                add(0x5202, concat(*previewFields.toTypedArray()), referencesLanes = false, supplemental = replayPreview,
                    checksPreview = true, maneuverIndex = 1, onWritten = {
                        if (subscription.active) subscription.previewWritten = previewPublication
                    })
            }
            if (replayOnly && !replayStatus) continue
            // A status-only component cannot display a junction. Do not activate it
            // with an empty guidance payload just because another component can.
            val statusCue = current?.takeUnless { !hasManeuver && missingTrip(it) }
            val fields = mutableListOf(Iap2Csm.u16(0, component), Iap2Csm.u8(1, statusCue?.state ?: 0))
            var carriesRoad = false
            if (statusCue?.state == 1) {
                val road = currentRoadLimits[component]?.let { textField(0x03, statusCue.currentRoad, minOf(it, 512)) }
                if (road != null) {
                    fields += road
                    carriesRoad = true
                } else if (component in publishedCurrentRoad) {
                    // Clear the earlier value once even if a new identification withdrew the limit.
                    fields += Iap2Csm.string(0x03, "")
                }
                statusCue.estimatedArrivalEpochSeconds?.takeIf { it > 0 }?.let { fields += Iap2Csm.u64(0x05, it) }
                statusCue.remainingTimeSeconds?.takeIf { it >= 0 }?.let { fields += Iap2Csm.u64(0x06, it) }
                statusCue.remainingDistanceMeters?.takeIf { it in 0..0xffff_ffffL }?.let { meters ->
                    fields += distanceFields(0x07, meters)
                }
            }
            // Index zero is the current maneuver; slot one is written before its reference.
            fields += Iap2Csm.u16(0x0e, if (preview != null) 2 else if (hasManeuver) 1 else 0)
            fields += Iap2Csm.param(0x0d, when {
                preview != null -> byteArrayOf(0, 0, 0, 1)
                hasManeuver -> byteArrayOf(0, 0)
                else -> byteArrayOf()
            })
            trip.segment?.let { fields += distanceFields(0x0a, it) }
            if (laneGroups != null || component in publishedLaneGuidance) {
                if (laneGroups != null) fields += Iap2Csm.u16(0x10, 0)
                fields += Iap2Csm.u16(0x11, if (laneGroups != null) 1 else 0)
                fields += Iap2Csm.u8(0x12, if (laneGroups != null) 1 else 0)
                if (laneStatus.length < 256) {
                    laneStatus += " lane5201[component=$component enabled=${laneGroups != null} index=${if (laneGroups != null) "0" else "-"}]"
                }
            }
            if (subscription.source) fields += Iap2Csm.string(0x13, current?.sourceName ?: "HyperCar")
            if (subscription.support) fields += Iap2Csm.u8(0x14, if (enabled) 1 else 0)
            val retainTrip: (() -> Unit)? = if (receiverTripCache != null && statusCue?.state == 1) ({
                if (publishedTrip.components[component] === cache) {
                    cache.trip = trip.appliedAfter(cache.trip)
                    cache.active = true
                }
            }) else null
            // A queued projected withdrawal is stale if the same turn regained lanes
            // before byte one. Check the empty source too, without requiring a grant.
            val withdrawsProjectedLanes = current?.projectedHudSource != null &&
                source == null && component in publishedLaneGuidance
            add(0x5201, concat(*fields.toTypedArray()), referencesLanes = laneGroups != null || withdrawsProjectedLanes, requiredTrip = trip,
                supplemental = replayStatus, laneCurrent = laneReferencesCurrent,
                checksPreview = acceptsPreview(component),
                retainHudFieldsOnRetirement = retainTrip) {
                // A committed initial status satisfies the receiver subscription watchdog.
                // It must not consume the normal update budget: the first real cue after a
                // subscription still needs an immediate, unpaced publication.
                subscription.needsInitialStatus = false
                if (current == null && subscription.active) nextUpdate = 0
                // Once byte one won the write gate, a subscription replacement cannot
                // undo the receiver's component cache update.
                if (publishedTrip.components[component] !== cache) return@add true
                if (current == null) publishedComponents.remove(component) else publishedComponents.add(component)
                when (statusCue?.state) {
                    null, 0 -> {
                        if (receiverTripCache == null) cache.trip = TripFields()
                        else cache.inactiveSentForMissingFields = true
                        cache.active = false
                    }
                    1 -> {
                        if (!cache.trip.hasFieldsMissingFrom(trip)) cache.inactiveSentForMissingFields = false
                        cache.trip = trip.appliedAfter(cache.trip)
                        cache.active = true
                    }
                    5 -> cache.active = true
                }
                if (laneGroups == null) publishedLaneGuidance.remove(component) else publishedLaneGuidance.add(component)
                // Replanning retains the last road until an active update can replace or clear it.
                if (carriesRoad) publishedCurrentRoad.add(component)
                else if (statusCue?.state == 1 || receiverTripCache == null && statusCue?.state != 5) publishedCurrentRoad.remove(component)
                if (subscribers[component] !== subscription) return@add true
                if (!hasManeuver) subscription.maneuverWritten = null
                if (preview == null) subscription.previewWritten = null
                if (laneGroups == null) subscription.laneWritten = null
                if (statusCue?.state == 1 && statusCue.routeGeneration != null && route != null) {
                    publishedActiveGuidance[component] = route
                    if (replayStatus) {
                        log("HUD: replay started component=$component route=${statusCue.routeGeneration} reason=receiver_ownership")
                    }
                } else if (statusCue?.state != 5) publishedActiveGuidance.remove(component)
                true
            }
        }
        if (signalOnly && frames.isNotEmpty()) log("HUD: queued signal description updates=${frames.size}")
        if (needsInactive || replayOnly) return frames
        val tripDistances = if (ccnc || cue?.usesMatchedTrip == true) {
            " segment_m=${sampledTrip.segment} route_remaining_m=${sampledTrip.distance}"
        } else ""
        val previewStatus = sampledPreview?.let { " preview=${it.maneuver} preview_components=${subscribers.keys.filter(::acceptsPreview)}" }.orEmpty()
        log("HUD: QUEUED components=${subscribers.keys} state=${current?.state ?: 0} maneuver=${current?.maneuver} frames=${frames.size} heartbeat=$heartbeat$tripDistances$previewStatus$laneStatus; awaiting vehicle display validation")
        previous = baseCue
        previousEnabled = enabled
        published = current != null
        dirty = false
        nextUpdate = now + 1000
        nextHeartbeat = now + 10_000
        return frames
    }

    private fun laneGroups(lanes: List<NavigationLane>, maneuver: Int?): Array<ByteArray>? {
        // Preserve the source order and the complete cross-section. An unknown lane cannot be dropped.
        if (lanes.size !in 1..16) return null
        val selected = lanes.count { it.recommended }
        val maneuverAngle = when (maneuver) {
            1 -> -90
            2 -> 90
            3 -> 0
            else -> null
        }
        return lanes.mapIndexed { index, lane ->
            val angles = laneAngles(lane.direction) ?: return null
            val status = when {
                !lane.recommended -> 0
                selected == 1 -> 2
                else -> 1
            }
            val foreground = lane.foregroundDirection?.let(::laneAngles).orEmpty().intersect(angles.toSet())
            val highlighted = foreground.singleOrNull() ?: maneuverAngle?.takeIf { it in foreground }
            val fields = mutableListOf(Iap2Csm.u16(0, index), Iap2Csm.u8(1, status))
            angles.forEach { fields += Iap2Csm.s16(2, it) }
            if (lane.recommended && highlighted != null) fields += Iap2Csm.s16(3, highlighted)
            Iap2Csm.group(2, *fields.toTypedArray())
        }.toTypedArray()
    }

    // AMap LaneAction to signed iAP2 degrees.
    private fun laneAngles(direction: Int): List<Int>? = when (direction) {
        0 -> listOf(0)
        1 -> listOf(-90)
        2 -> listOf(0, -90)
        3 -> listOf(90)
        4 -> listOf(0, 90)
        5 -> listOf(-180)
        6 -> listOf(-90, 90)
        7 -> listOf(0, -90, 90)
        8 -> listOf(180)
        9 -> listOf(0, -180)
        10 -> listOf(0, 180)
        11 -> listOf(-90, -180)
        12 -> listOf(90, 180)
        16 -> listOf(0, -90, -180)
        else -> null
    }

    private fun maneuverGeometryFields(maneuver: Int): ByteArray {
        if (!includeJunctionGeometry) return byteArrayOf()
        val roundabout = maneuver == 6 || maneuver == 7 || maneuver == 17 || maneuver == 18 || maneuver in 28..46
        val exitAngle = when (maneuver) {
            1 -> -90
            2 -> 90
            3, 5 -> 0
            4 -> -180
            13, 49 -> -45
            14, 50 -> 45
            47 -> -135
            48 -> 135
            else -> null
        }
        val fields = mutableListOf(
            Iap2Csm.u8(8, 0), // DrivingSide: 0 = right-hand traffic
            Iap2Csm.u8(9, if (roundabout) 1 else 0), // JunctionType: 0 = single intersection, 1 = roundabout
        )
        if (!roundabout && exitAngle != null) {
            if (exitAngle != 0) fields += Iap2Csm.s16(10, 0)
            fields += Iap2Csm.s16(10, exitAngle)
            fields += Iap2Csm.s16(11, exitAngle)
        }
        return concat(*fields.toTypedArray())
    }

    private fun textField(id: Int, text: String, limit: Int, allowEmpty: Boolean = false): ByteArray? {
        if (limit <= 0) return null
        val utf8 = text.replace('\u0000', ' ').trim().encodeToByteArray()
        // Bound the whole C string, including its NUL, without splitting a UTF-8 character.
        var end = minOf(utf8.size, minOf(limit, 513) - 1)
        while (end in 1 until utf8.size && utf8[end].toInt() and 0xc0 == 0x80) end--
        return if (end == 0 && !allowEmpty) null else Iap2Csm.param(id, utf8.copyOf(end + 1).also { it[end] = 0 })
    }
}
