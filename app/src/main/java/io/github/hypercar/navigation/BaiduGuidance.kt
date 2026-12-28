package io.github.hypercar.navigation

/** The Xiaomi local notification channel also carries unrelated Baidu messages. */
internal object BaiduGuidance {
    private const val DRIVE = "com.baidu.baidumap.mipush.carguide"
    private val distance = Regex(AmapNotificationParser.DISTANCE, RegexOption.IGNORE_CASE)
    private val finalMinute = Regex("""(${AmapNotificationParser.DISTANCE})\s+小于1分钟""")
    private val road = Regex("""(?:进入|驶入|转入|驶向)\s*(.{1,72})|([\p{IsHan}A-Za-z0-9·-]{1,64}(?:路|街|巷|桥|隧道|大道|高速))""")
    private val politeTurn = Regex("""^((?:${AmapNotificationParser.DISTANCE}\s*后?\s*)?)请(?=直行|掉头|左转|右转)""")
    private val replan = Regex("""(?:已?偏航[，,]?\s*)?(?:正在)?(?:为您)?重新规划(?:路线|路径)?(?:中)?[.…。]*""")

    fun driving(channel: String?, extra: String?, ongoingNavigation: Boolean) =
        channel == DRIVE || extra == DRIVE || (ongoingNavigation && extra.isNullOrBlank())

    private fun roadName(text: String): String? = road.matchEntire(text.trim())?.let {
        it.groupValues[1].ifEmpty { it.groupValues[2] }.trim().ifEmpty { null }
    }

    fun parse(texts: List<String>, posted: Long): NavigationCue? {
        if (texts.any { it.length > 512 || '\u0000' in it }) return null
        val lines = texts.flatMap { it.lines() }.map(String::trim).filter(String::isNotEmpty).distinct()
            .map { if (replan.matches(it)) "正在重新规划路线" else it.replaceFirst(politeTurn, "$1") }
        if (lines.isEmpty() || lines.any { it.length > 128 }) return null
        val segments = lines.filter { distance.matches(it.removeSuffix("后")) }
        if (segments.size > 1) return null
        val normalized = if (segments.isEmpty()) lines else lines + lines.map { "${segments.single()} $it" }
        val cue = AmapNotificationParser.parse(normalized, true)?.copy(sourceName = "百度地图") ?: return null
        if (cue.state != 1) return cue
        if (cue.maneuver == null || cue.distanceMeters == null) return null
        val roads = lines.filterNot { distance.containsMatchIn(it) }.mapNotNull(::roadName)
            .plus(cue.nextRoad).filter(String::isNotBlank).distinct()
        if (roads.size > 1) return null
        return NotificationTrip.baidu(cue.copy(nextRoad = roads.singleOrNull().orEmpty()), lines, posted)
    }

    // The bottom bar is trip-wide. Require a second signal from the turn panel in
    // this same window before pairing it with an asynchronously posted maneuver.
    fun enrich(cue: NavigationCue, fields: Map<String, String>, epochSeconds: Long,
               requireRoad: Boolean = false): NavigationCue? {
        val segment = cue.distanceMeters ?: return null
        if (cue.state != 1 || cue.maneuver == null) return null
        val prefix = "nsdk_rg_v2_guide_panel_"
        if (fields.keys.any { it.startsWith(prefix) } && fields.keys.any { it.startsWith("bnav_rg_sg_") }) return null
        val dist = fields[prefix + "dist"] ?: fields["bnav_rg_sg_after_meters_info"] ?: return null
        val unit = fields[prefix + "dist_unit"] ?: fields["bnav_rg_sg_after_label_info"].orEmpty()
        val value = dist.removeSuffix("后").trim()
        val measured = distance.matchEntire(value) ?: distance.matchEntire(value + unit.removeSuffix("后").trim())
            ?: return null
        val meters = AmapNotificationParser.distanceMeters(measured) ?: return null
        if (kotlin.math.abs(meters - segment) > minOf(30L, segment / 10L)) return null
        val target = fields[prefix + "next_road_name"] ?: fields["bnav_rg_sg_go_where_info"]
            ?: fields[prefix + "road_name"]
        val name = target?.let { roadName(it) ?: it.trim() }
        val direction = fields[prefix + "turn_icon"]?.let {
            AmapNotificationParser.parse(listOf("${meters}米 ${it.removePrefix("请")}"), true)?.maneuver
        }
        if (direction != null && direction != cue.maneuver) return null
        if (requireRoad && (cue.nextRoad.isBlank() || name != cue.nextRoad)) return null
        if (!name.isNullOrBlank() && cue.nextRoad.isNotBlank() && name != cue.nextRoad) return null
        if (direction == null && (cue.nextRoad.isBlank() || name != cue.nextRoad)) return null
        val total = fields["bnav_rg_toolbox_remain_time_and_dist"] ?: return null
        // “小于1分钟” is not a duration. Accept only the actual arrival minute
        // on the same panel, including midnight, without inventing a second count.
        finalMinute.matchEntire(total)?.let { match ->
            val remaining = AmapNotificationParser.distanceMeters(match) ?: return null
            if (remaining < segment || epochSeconds <= 0) return null
            val clock = fields["bnav_rg_toolbox_arrive_time"] ?: return null
            val now = java.time.Instant.ofEpochSecond(epochSeconds).atZone(java.time.ZoneId.systemDefault())
            val minute = now.withSecond(0)
            val arrival = listOf(minute, minute.plusMinutes(1)).singleOrNull {
                val day = if (it.toLocalDate() == now.toLocalDate()) "" else "明天"
                clock == "${day}${it.toLocalTime()}到达"
            } ?: return null
            return cue.copy(remainingDistanceMeters = remaining, estimatedArrivalEpochSeconds = arrival.toEpochSecond())
        }
        return NotificationTrip.baidu(cue, listOf(total), epochSeconds).takeIf { it.remainingTimeSeconds != null }
    }
}

/** One projected Baidu task. The route survives a layout change, a window read never does. */
internal class BaiduRoute(private val boundAtMillis: Long = Long.MIN_VALUE, private val clock: () -> Long = System::nanoTime) {
    class Request(val cue: NavigationCue)
    private var activeKey: String? = null
    private var newestPost = Long.MIN_VALUE
    private val retired = linkedSetOf<String>()
    private var notice: TimedNavigationCue? = null
    @Volatile private var request: Request? = null
    val needsTrip get() = request != null
    private var attempts = 0
    private var trip: TimedNavigationCue? = null
    @Volatile var frameFloorNs = Long.MIN_VALUE
        private set

    private fun live(now: Long) = notice?.takeIf { now - it.updatedAt in 0..MAX_AGE_MS }?.cue

    @Synchronized fun post(key: String, postTime: Long, cue: NavigationCue?, at: Long): Request? {
        if (postTime < boundAtMillis || postTime < newestPost || key in retired) return null
        val sameKey = key == activeKey
        val previous = if (sameKey) live(at) else null
        // A cancel or replan may replace a turn within the same wall-clock millisecond.
        if (postTime == newestPost && (!sameKey || previous == null || cue?.state == 1 ||
                previous.state != 1 && previous.state != 5 || previous.state == 5 && cue?.state == 5)) return null
        if (!sameKey) activeKey?.let { old ->
            retired.add(old)
            if (retired.size > 16) retired.remove(retired.first())
        }
        activeKey = key
        newestPost = postTime
        val continuing = previous?.state == 1 && cue?.state == 1
        val generation = when {
            continuing || previous?.state == 5 && cue?.state == 5 -> previous?.routeGeneration
            cue?.state == 1 || cue?.state == 5 -> NavigationRouteGenerations.next()
            else -> previous?.routeGeneration
        }
        val stamped = cue?.copy(routeGeneration = generation)
        // A late map buffer from the last route can outlive the HUD arrow. Do not
        // retire the texture on routine distance changes or a static map.
        if (notice != null && (generation != notice?.cue?.routeGeneration || stamped?.state != notice?.cue?.state)) {
            frameFloorNs = clock()
        }
        notice = stamped?.let { TimedNavigationCue(it, at) }
        // Carry a fresh total only for a closely spaced distance update of this same junction.
        if (!continuing || stamped == null || stamped.nextRoad.isBlank() ||
            previous.nextRoad != stamped.nextRoad || previous.maneuver != stamped.maneuver ||
            previous.instruction != stamped.instruction || stamped.remainingDistanceMeters != null ||
            (stamped.distanceMeters ?: Long.MAX_VALUE) > (previous.distanceMeters ?: 0)) trip = null
        return prepare(stamped)
    }

    private fun prepare(cue: NavigationCue?): Request? {
        attempts = 0
        request = cue?.takeIf { it.state == 1 && it.remainingDistanceMeters == null }?.let(::Request)
        return request
    }

    @Synchronized fun rebind() {
        trip = null
        prepare(notice?.cue)
    }

    @Synchronized fun remove(key: String, postTime: Long) {
        if (key != activeKey || postTime < newestPost) return
        newestPost = postTime
        discard()
    }

    @Synchronized fun reconcile(keys: Set<String>) {
        if (activeKey !in keys) discard()
    }

    private fun discard() {
        if (notice != null) frameFloorNs = clock()
        notice = null
        rebind()
    }

    @Synchronized fun pending(now: Long) = request?.takeIf { live(now) === it.cue }

    @Synchronized fun claim(generation: Long, now: Long): Request? {
        val ticket = pending(now) ?: return null
        if (ticket.cue.routeGeneration != generation || attempts >= 3) return null
        attempts++
        return ticket
    }

    @Synchronized fun complete(ticket: Request, result: NavigationCue?, now: Long): Boolean {
        if (pending(now) !== ticket) return false
        trip = result?.let { TimedNavigationCue(it, now) }
        if (result != null || attempts >= 3) request = null
        return true
    }

    @Synchronized fun snapshot(now: Long): NavigationCue? {
        val cue = live(now) ?: return null
        val total = trip?.takeIf { request == null || now - it.updatedAt in 0..TRIP_HOLD_MS }?.cue ?: return cue
        return cue.copy(remainingDistanceMeters = total.remainingDistanceMeters,
            remainingTimeSeconds = total.remainingTimeSeconds,
            estimatedArrivalEpochSeconds = total.estimatedArrivalEpochSeconds)
    }

    companion object {
        const val MAX_AGE_MS = 30_000L
        private const val TRIP_HOLD_MS = 5_000L
    }
}
