package io.github.hypercar.navigation

import android.os.SystemClock
import io.github.hypercar.carui.MapProvider
import io.github.hypercar.core.CarWithInstrumentMap
import io.github.hypercar.core.StatusStrings
import io.github.hypercar.session.HyperCarRepo
import org.json.JSONObject

/** Each nativeStart gets a fresh token, including retries within one Android connection attempt. */
internal object CarWithNavigation {
    private val state = CarWithNavigationState()
    private var nextLogAt = 0L
    private var loggedLinkRoute: Long? = null
    private var loggedLaneCount = 0

    fun prepareConfig(json: String): String {
        val token = HudSourceWrites.publish {
            BaiduNavigation.clearCarWith()
            CarWithInstrumentMap.invalidate()
            state.begin(SystemClock.elapsedRealtime())
        }
        return JSONObject(json).put("carwith_navigation_token", token)
            .put("carwith_navigation_enabled", HyperCarRepo.carWithHudNavigationAllowed).toString()
    }

    fun clear() = HudSourceWrites.publish {
        BaiduNavigation.clearCarWith()
        CarWithInstrumentMap.invalidate()
        state.clear()
    }

    // Called under HudSourceWrites before publishing the new instrument binding.
    fun onVerifiedMap(pkg: String, now: Long) {
        if (state.observeMap(pkg, now)) BaiduNavigation.clearCarWith()
    }

    fun receive(sourceToken: Long, json: String) {
        val mapRevision = state.mapRevision
        if (!state.accepts(sourceToken)) return
        if (json == "{\"reset\":true}") {
            val cleared = HudSourceWrites.publish {
                state.reset(sourceToken, SystemClock.elapsedRealtime()) {
                    BaiduNavigation.clearCarWith()
                    CarWithInstrumentMap.invalidate()
                }
            }
            if (cleared) HyperCarRepo.log("HUD: CarWith route=source_reset")
            return
        }
        val update = if (HyperCarRepo.carWithHudNavigationAllowed && json != "null") runCatching {
            require(json.length <= 2048)
            val n = JSONObject(json)
            val action = n.getInt("action")
            val cue = CarWithCueMapper.map(action,
                if (n.isNull("turn")) null else n.getInt("turn"),
                if (n.isNull("distance")) null else n.getLong("distance"), n.getString("road"))
            Triple(action, cue, n.optLong("replaySampledAt").takeIf { n.has("replaySampledAt") })
        }.getOrNull() else null
        var transition: CarWithNavigationState.Transition? = null
        val loggedCue = HudSourceWrites.publish {
            if (!HyperCarRepo.carWithHudNavigationAllowed) {
                state.reset(sourceToken, invalidateMap = BaiduNavigation::clearCarWith)
                return@publish null
            }
            val cue = update?.second
            val now = SystemClock.elapsedRealtime()
            if (!state.update(sourceToken, cue, now, startsRoute = update?.first == 1,
                    replaySampledAt = update?.third, expectedMap = mapRevision) { transition = it }) return@publish null
            if (HyperCarRepo.xiaomiInstrumentMapSelected)
                BaiduNavigation.carWithTurn(state.liveGatewayTurn(now), now)
            if (cue == null) return@publish null
            // A transport reset retires discovery. Only a current, live navigation event
            // may re-arm it. The observer keeps its own cadence and verifies access off-thread.
            if (cue.state == 1 && update.third == null && HyperCarRepo.xiaomiInstrumentMapSelected)
                CarWithInstrumentMap.refresh()
            if (now < nextLogAt) return@publish null
            nextLogAt = now + 10_000
            cue
        }
        transition?.let { HyperCarRepo.log("HUD: CarWith route=${it.name.lowercase()}") }
        loggedCue?.let { cue ->
            HyperCarRepo.log("HUD: CarWith结构化导航 state=${cue.state} maneuver=${cue.maneuver} distance=${cue.distanceMeters}m（不记录道路文本）")
        }
    }

    fun snapshot(forHud: Boolean = false): NavigationCue? {
        if (!HyperCarRepo.carWithHudNavigationAllowed) return null
        val now = SystemClock.elapsedRealtime()
        val useLinkTrip = HyperCarRepo.carLifeLinkTripAllowed
        val continuity = HyperCarRepo.carWithBmwHudTripContinuityAllowed
        val binding = if (HyperCarRepo.carWithInstrumentMapAllowed) CarWithInstrumentMap.current() else null
        val cue = if (forHud && binding != null && binding.ticket.source.xiaomiBaidu &&
            HyperCarRepo.xiaomiInstrumentMapSelected) {
            state.liveGatewayTurn(now)?.let { BaiduNavigation.carWithSnapshot(binding, it, now) }
        } else if ((binding != null && binding.ticket.source.mapProvider != MapProvider.AMAP) || !state.allowsAmapLink()) {
            // Both HUD and type 111 use the gateway turn. Unknown layers also
            // must not read or seed the background phone AMap matcher.
            state.gatewaySnapshot(now)
        } else if (forHud && HyperCarRepo.systemCarLifeBmwHudTripAllowed) {
            state.systemHudSnapshot(now, AmapLinkNavigation.systemHudTrip(now)) { HyperCarRepo.log(it) }
        } else if (HyperCarRepo.carPlusLinkTripAllowed) {
            val carPlus = state.carPlusSnapshot(now, AmapLinkNavigation.carPlusTrip(now, forHud), continuity,
                fallbackForHud = forHud)
            if (forHud) logLinkFallback(carPlus?.takeUnless { it.usesMatchedTrip })
            return carPlus
        } else {
            state.snapshot(now, if (useLinkTrip) AmapLinkNavigation.clusterRoute(now, forHud) else null, continuity)
        }
        return cue?.copy(usesMatchedTrip = useLinkTrip)
    }

    @Synchronized private fun logLinkFallback(cue: NavigationCue?) {
        val route = cue?.routeGeneration
        val lanes = cue?.lanes?.size ?: 0
        if (route == loggedLinkRoute && (route == null || lanes == loggedLaneCount)) return
        loggedLinkRoute = route
        loggedLaneCount = lanes
        HyperCarRepo.log(if (route == null) "HUD: Car+ Link fallback ended"
            else "HUD: Car+ Link fallback route=$route lanes=$lanes")
    }

    fun ownedRouteGeneration(): Long? {
        val now = SystemClock.elapsedRealtime()
        return state.ownedRouteGeneration(now, if (HyperCarRepo.carPlusLinkTripAllowed && state.allowsAmapLink())
            AmapLinkNavigation.carPlusTrip(now) else null)
    }
}

internal object CarWithCueMapper {
    // CarLife TurnKind and CP maneuver types are DIFFERENT enums. Unknowns have no arrow.
    private val turns = mapOf(
        1 to NavigationTurn.STRAIGHT, 2 to NavigationTurn.SLIGHT_RIGHT, 3 to NavigationTurn.RIGHT,
        4 to NavigationTurn.SHARP_RIGHT, 5 to NavigationTurn.UTURN, 6 to NavigationTurn.SHARP_LEFT,
        7 to NavigationTurn.LEFT, 8 to NavigationTurn.SLIGHT_LEFT,
        9 to NavigationTurn.ROUNDABOUT_ENTER, 10 to NavigationTurn.ROUNDABOUT_EXIT,
        11 to NavigationTurn.KEEP_LEFT, 12 to NavigationTurn.KEEP_RIGHT,
        23 to NavigationTurn.START, 24 to NavigationTurn.DESTINATION,
    )

    fun map(action: Int, turn: Int?, distance: Long?, road: String): NavigationCue? {
        if (action !in 1..3 || turn != null && turn !in 0..255 ||
            distance != null && distance !in 0..Int.MAX_VALUE.toLong() || road.encodeToByteArray().size > 512) return null
        // Action 3 means stop/hide, which may be cancellation rather than arrival.
        if (action == 3) return NavigationCue("", null, null, state = 0, sourceName = "CarWith")
        if (turn == null) return null
        val mapped = turns[turn]
        val nextRoad = road.replace('\u0000', ' ').trim().take(100)
        val instruction = listOfNotNull(mapped?.canonical, nextRoad.takeIf(String::isNotEmpty)).joinToString(" ")
        return NavigationCue(instruction, mapped?.wireType, distance,
            nextRoad = nextRoad, sourceName = "CarWith", generatedTurnLabel = mapped?.label)
    }
}

internal object NavigationSources {
    // A debug test drive never owns the projected map or a live route.
    internal val preview = java.util.concurrent.atomic.AtomicReference<((Long) -> NavigationCue?)?>()

    fun snapshot(): NavigationCue? {
        // Local map guidance must survive when a receiver has no HUD subscription/support.
        if (!HyperCarRepo.hudNavigationAllowed) return null
        val simulation = if (io.github.hypercar.BuildConfig.DEBUG) preview.get() else null
        val live = when {
            HyperCarRepo.carWithHudNavigationAllowed -> CarWithNavigation.snapshot(forHud = true)
            HyperCarRepo.googleHudNavigationAllowed -> GoogleNavigation.snapshot()
            HyperCarRepo.baiduHudNavigationAllowed -> BaiduNavigation.snapshot()
            HyperCarRepo.autoMapNavigationAllowed -> AmapAutoNavigation.snapshot(forHud = true)
            HyperCarRepo.mapNavigationAllowed -> {
                val now = SystemClock.elapsedRealtime()
                AmapLinkNavigation.hudSnapshot(now, AmapNavigation.clusterRoute(now))
            }
            else -> null
        }
        val cue = if (simulation == null) live else {
            val simulated = if (live == null && ownedRouteGeneration() == null)
                simulation(SystemClock.elapsedRealtime()) else null
            if (simulated == null) preview.compareAndSet(simulation, null)
            live ?: simulated
        } ?: return null
        val resources = HyperCarRepo.applicationResources ?: return cue
        return cue.withDisplayInstruction(StatusStrings(resources::getString))
    }

    fun ownedRouteGeneration(): Long? {
        if (!HyperCarRepo.hudNavigationAllowed) return null
        if (HyperCarRepo.googleHudNavigationAllowed) return null
        val now = SystemClock.elapsedRealtime()
        if (HyperCarRepo.carWithHudNavigationAllowed) return CarWithNavigation.ownedRouteGeneration()
        if (HyperCarRepo.baiduHudNavigationAllowed) return BaiduNavigation.ownedRouteGeneration(now)
        if (HyperCarRepo.autoMapNavigationAllowed) return AmapAutoNavigation.snapshot(now)?.routeGeneration
        if (!HyperCarRepo.mapNavigationAllowed) return null
        return AmapLinkNavigation.ownedRouteGeneration(now, AmapNavigation.clusterRoute(now))
    }

    fun clear() {
        if (io.github.hypercar.BuildConfig.DEBUG) HudSourceWrites.publish { preview.set(null) }
        AmapAutoNavigation.stop()
        UcarMapAppearance.stop()
        AmapNavigation.clear()
        GoogleNavigation.clear()
        BaiduNavigation.clear()
        AmapLinkNavigation.clear()
        CarWithNavigation.clear()
        AmapLinkProbe.stop()
    }
}
