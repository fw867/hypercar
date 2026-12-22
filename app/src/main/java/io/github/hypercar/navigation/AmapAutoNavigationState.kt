package io.github.hypercar.navigation

import io.github.hypercar.R
import io.github.hypercar.core.StatusStrings

/** One confirmed Auto display. Never combine Auto broadcasts with Link or notification data. */
internal class AmapAutoNavigationState {
    private data class Guide(
        val cue: NavigationCue, val segment: Int?, val icon: Int, val at: Long, val total: Long?,
        val light: AmapTrafficSignal.Reading? = null,
        val awaitingRerouteGuide: Boolean = false,
    )

    @Volatile private var guide: Guide? = null
    // A light must never advance the guide clock, even when callbacks are reordered.
    private var lastGuideEvent = Long.MIN_VALUE
    private var lastLightEvent = Long.MIN_VALUE
    private var acceptLightAt = Long.MIN_VALUE
    val generation get() = guide?.cue?.routeGeneration
    val lastGuideAt get() = guide?.at

    fun snapshot(now: Long, forHud: Boolean = false, strings: StatusStrings? = null): NavigationCue? {
        val current = guide?.takeIf { now - it.at in 0 until GUIDE_TTL } ?: return null
        val signal = if (forHud) current.light?.display(now, current.cue.distanceMeters, strings) else null
        return if (signal != null) current.cue.copy(hudSignal = signal) else current.cue
    }

    fun expire(now: Long) {
        val current = guide ?: return
        if (now - current.at >= GUIDE_TTL) {
            lastGuideEvent = current.at + GUIDE_TTL
            guide = null
        }
    }

    /** Only read the named scalar fields. In particular, do not copy POIs or coordinates. */
    fun receive(now: Long, epochSeconds: Long, field: (String) -> Any?) {
        fun number(name: String) = field(name) as? Int
        fun value(name: String) = number(name)?.takeIf { it >= 0 }?.toLong()
        fun road(name: String) = (field(name) as? String)?.takeIf { it.length <= 120 && '\u0000' !in it }?.trim().orEmpty()
        val previous = guide
        if (now < lastGuideEvent) return
        when (number("KEY_TYPE")) {
            12103 -> {
                // Auto can recalculate the exact same first segment, including its length.
                // Keep the arrow until the first complete replacement guide or the original TTL.
                if (previous == null || now - previous.at >= GUIDE_TTL || field("EXTRA_NAVI_REROUTE_RESULT") != true) return
                lastGuideEvent = now
                acceptLightAt = now + AmapTrafficSignal.MAX_AGE_MS
                guide = previous.copy(light = null, awaitingRerouteGuide = true)
            }
            10001 -> {
                when (number("TYPE")) {
                    2 -> { // cruise
                        lastGuideEvent = now
                        if (previous != null) acceptLightAt = now + AmapTrafficSignal.MAX_AGE_MS
                        guide = null
                        return
                    }
                    0, 1 -> Unit
                    else -> return
                }
                val icon = number("NEW_ICON")?.takeIf { it > 0 } ?: number("ICON") ?: return
                val distance = value("SEG_REMAIN_DIS") ?: return
                val remaining = value("ROUTE_REMAIN_DIS") ?: return
                val seconds = value("ROUTE_REMAIN_TIME") ?: return
                if (distance > remaining || seconds > 31_536_000L) return
                val segment = number("CUR_SEG_NUM")?.takeIf { it >= 0 }
                val total = value("ROUTE_ALL_DIS")?.takeIf { it > 0 }
                val old = previous?.takeIf {
                    !it.awaitingRerouteGuide && now - it.at < GUIDE_TTL &&
                        (total == null || it.total == null || total == it.total) &&
                        (segment == null || it.segment == null || segment >= it.segment)
                }
                val id = old?.cue?.routeGeneration ?: NavigationRouteGenerations.next()
                val turn = if (icon == 15) NavigationTurn.DESTINATION else amapManeuvers[icon]
                val next = road("NEXT_ROAD_NAME")
                val sameTurn = old != null && old.segment == segment && old.icon == icon && old.cue.nextRoad == next
                // 60073 has no junction ID. Drain queued lights on a new segment
                // even if both turns have the same name. An icon refinement on
                // the same segment must not restart an existing reroute wait.
                val distanceReset = old != null && distance > (old.cue.distanceMeters ?: 0) + 15
                if (previous != null && (old == null || old.segment != segment ||
                    old.cue.nextRoad != next || distanceReset || !sameTurn && now >= acceptLightAt)) {
                    acceptLightAt = now + AmapTrafficSignal.MAX_AGE_MS
                }
                val sequence = old?.cue?.autoManeuverSequence ?: 0
                val cue = NavigationCue(
                    instruction = listOfNotNull(turn?.canonical, next.takeIf(String::isNotEmpty)).joinToString(" "),
                    maneuver = turn?.wireType, generatedTurnLabel = turn?.label, distanceMeters = distance,
                    currentRoad = road("CUR_ROAD_NAME"), nextRoad = next, sourceName = "高德地图车机版",
                    remainingDistanceMeters = remaining, remainingTimeSeconds = seconds,
                    estimatedArrivalEpochSeconds = when {
                        seconds == 0L -> null
                        old?.cue?.remainingTimeSeconds == seconds && now - old.at < 250 ->
                            old.cue.estimatedArrivalEpochSeconds
                        else -> epochSeconds + seconds
                    },
                    routeGeneration = id, autoManeuverSequence = if (sameTurn) sequence else sequence + 1,
                )
                // Auto 9.5 emits pairs of guide packets. Preserve the lamp across those, never across junctions.
                val light = old?.light?.takeIf {
                    sameTurn && old.cue.currentRoad == cue.currentRoad &&
                        !distanceReset && it.fresh(now)
                }
                lastGuideEvent = now
                guide = Guide(cue, segment, icon, now, total ?: old?.total, light)
            }
            60073 -> {
                val active = previous ?: return
                if (active.awaitingRerouteGuide || now < acceptLightAt || now < lastLightEvent) return
                lastLightEvent = now
                // The navigation broadcast reports the countdown in this field for BOTH phases.
                // greenLightLastSecond is not the remaining time. Do not interpret cruise arrays.
                val color = when (number("trafficLightStatus")) {
                    1 -> R.string.hud_signal_red
                    4 -> R.string.hud_signal_green
                    else -> null
                }
                val seconds = number("redLightCountDownSeconds")
                val light = if (color != null && seconds != null && seconds in 1..300 &&
                    now - active.at < AmapTrafficSignal.MAX_AGE_MS && active.cue.maneuver != null &&
                    active.cue.distanceMeters in 0L..120L && field("clearLights") != true &&
                    field("EXTRA_CLEAR_LIGHTS") != true && field("lightsData") == null
                ) AmapTrafficSignal.Reading(color, seconds, now, 0) else null
                guide = active.copy(light = light)
            }
        }
    }

    companion object {
        const val GUIDE_TTL = 6_000L
    }
}
