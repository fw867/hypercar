package io.github.hypercar.navigation

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.StampedLock
import kotlin.math.roundToLong

internal fun NavigationCue?.isGuiding() = this?.state == 1 || this?.state == 5

/** Actual source facts only, from a map notification or verified CarWith navigation message. */
data class NavigationCue(
    val instruction: String,
    val maneuver: Int?,
    val distanceMeters: Long?,
    val state: Int = 1,
    val nextRoad: String = "",
    val sourceName: String = "高德地图",
    val currentRoad: String = "",
    val remainingDistanceMeters: Long? = null,
    val remainingTimeSeconds: Long? = null,
    val lanes: List<NavigationLane> = emptyList(),
    val destinationToShare: NavigationDestinationShare? = null,
    val estimatedArrivalEpochSeconds: Long? = null,
    /** Locally observed route lifecycle, shared by a source's successive guidance samples. */
    val routeGeneration: Long? = null,
    /** CarLife turn data whose trip totals can be filled from a matching Link route. */
    val usesMatchedTrip: Boolean = false,
    /** Set only when HyperCar composed the instruction from a structured map maneuver. */
    @androidx.annotation.StringRes val generatedTurnLabel: Int? = null,
    val upcomingManeuver: UpcomingNavigationManeuver? = null,
    val hudSignal: HudSignal? = null,
    /** Auto may issue identical turn text at consecutive junctions. Scoped to routeGeneration. */
    val autoManeuverSequence: Int? = null,
    /** Local write guard. The native route can survive a Link replan or a window replacement. */
    val projectedHudSource: ProjectedHudSource? = null,
) {
    init {
        require(state in 0..6)
        require('\u0000' !in nextRoad && nextRoad.encodeToByteArray().size <= 512)
        require('\u0000' !in sourceName && sourceName.encodeToByteArray().size <= 64)
        require(maneuver == null || maneuver in 0..53)
        require(distanceMeters == null || distanceMeters in 0..0xffffffffL)
        require('\u0000' !in instruction && instruction.encodeToByteArray().size <= 512)
    }
}

data class ProjectedHudSource(val window: Long?, val linkEpoch: Long, val carPlus: Boolean = false)

/** Short-lived annotation for the current HUD maneuver only. */
data class HudSignal(val text: String, val observedAt: Long, @androidx.annotation.StringRes val color: Int)

data class UpcomingNavigationManeuver(
    val segmentIndex: Int,
    val maneuver: Int,
    val distanceFromPreviousMeters: Long,
    val instruction: String,
    @androidx.annotation.StringRes val generatedTurnLabel: Int,
)

internal object NavigationRouteGenerations {
    private val generation = AtomicLong()
    fun next(): Long = generation.incrementAndGet()
}

/** Orders source publication and the first write of navigation requests. */
internal object HudSourceWrites {
    private val lock = StampedLock()

    fun <T> publish(change: () -> T): T {
        val stamp = lock.writeLock()
        try {
            return change()
        } finally {
            lock.unlockWrite(stamp)
        }
    }

    fun acquireIfCurrent(check: () -> Boolean): Long = checkStamp(lock.readLock(), check)

    fun tryAcquireIfCurrent(check: () -> Boolean): Long = checkStamp(lock.tryReadLock(), check)

    private fun checkStamp(stamp: Long, check: () -> Boolean): Long {
        if (stamp == 0L) return 0L
        var current = false
        try {
            current = check()
            return if (current) stamp else 0L
        } finally {
            if (!current) lock.unlockRead(stamp)
        }
    }

    fun release(stamp: Long) = lock.unlockRead(stamp)
}

/** AMap LaneAction, not the maneuver enum. Foreground 255 means this lane is not recommended. */
data class NavigationLane(val direction: Int, val recommended: Boolean, val foregroundDirection: Int? = null)

/** Destination explicitly selected for handoff by the navigation source. */
data class NavigationDestination(
    val id: String,
    val latitude: Double,
    val longitude: Double,
    val locale: String,
    val name: String = "",
    val address: String = "",
    /** Name supplied by the navigation app authorizing this handoff. */
    val sourceName: String? = null,
) {
    init {
        require(latitude in -90.0..90.0 && longitude in -180.0..180.0)
        require(id.isNotBlank() && id.encodeToByteArray().size <= 128 && '\u0000' !in id)
        require(locale.isNotBlank() && locale.encodeToByteArray().size <= 32 && '\u0000' !in locale)
        require(name.encodeToByteArray().size <= 512 && '\u0000' !in name)
        require(address.encodeToByteArray().size <= 512 && '\u0000' !in address)
        require(sourceName == null || '\u0000' !in sourceName && sourceName.encodeToByteArray().size <= 64)
    }
}

/** Issued by an authenticated Wi-Fi iAP2 session. The caller obtains consent before authorizing. */
class NavigationDestinationTarget internal constructor() {
    private var active = true
    private var current: NavigationDestinationShare? = null
    private var cancelPendingWrite: (() -> Unit)? = null

    @Synchronized
    fun authorize(destination: NavigationDestination): NavigationDestinationShare? {
        if (!active) return null
        revokePendingWrite()
        return NavigationDestinationShare(destination).also { current = it }
    }

    @Synchronized
    internal fun isCurrent(share: NavigationDestinationShare): Boolean = active && current === share

    @Synchronized
    internal fun commitIfCurrent(
        share: NavigationDestinationShare, transportCurrent: () -> Boolean = { true }, commit: () -> Unit,
    ): Boolean {
        if (!isCurrent(share) || !transportCurrent()) return false
        commit()
        return true
    }

    @Synchronized
    internal fun canClaim(share: NavigationDestinationShare): Boolean = isCurrent(share) && !share.claimed

    @Synchronized
    internal fun reserveWrite(share: NavigationDestinationShare, cancel: () -> Unit): Boolean {
        if (!canClaim(share)) return false
        cancelPendingWrite = cancel
        return true
    }

    @Synchronized
    internal fun forgetPendingWrite(share: NavigationDestinationShare) {
        if (current === share) cancelPendingWrite = null
    }

    @Synchronized
    internal fun consumeWrittenShare(share: NavigationDestinationShare): Boolean {
        val canConfirm = canClaim(share)
        forgetPendingWrite(share)
        share.claimed = true
        return canConfirm
    }

    @Synchronized
    internal fun close() {
        revokePendingWrite()
        active = false
        current = null
    }

    private fun revokePendingWrite() {
        // Native cancellation and the non-blocking first socket write share the writer lock.
        cancelPendingWrite?.invoke()
        cancelPendingWrite = null
    }
}

class NavigationDestinationShare internal constructor(internal val destination: NavigationDestination) {
    internal var claimed = false
}

internal data class AmapNavigationNotice(
    val cue: NavigationCue? = null,
    val restrictions: Set<AmapTurnRestriction> = emptySet(),
    val warningOnly: Boolean = false,
)

/** A closure without a specific maneuver covers any turn on the same navigation notice. */
internal data class AmapTurnRestriction(val maneuver: Int?, val distanceMeters: Long?, val road: String? = null) {
    fun matches(cue: NavigationCue, sameNotification: Boolean = false): Boolean =
        cue.maneuver != null && (maneuver == null || maneuver == cue.maneuver) &&
            (distanceMeters == null || distanceMeters == cue.distanceMeters) &&
            (road == null || road == cue.nextRoad || sameNotification && cue.nextRoad.isBlank())
}

internal object AmapNotificationParser {
    internal const val DISTANCE = """(?<amount>\d+(?:\.\d+)?)\s*(?<unit>公里|千米|米|kilomet(?:er|re)s?|met(?:er|re)s?|miles?|mi|feet|foot|ft|km|m)(?![a-z])"""
    private val distance = Regex("""^(?:in\s+)?${DISTANCE}\s*(?:后|後)?\s*[,，:：]?\s*(?<action>.+)$""", RegexOption.IGNORE_CASE)
    private val chineseAheadDistance = Regex("""^(?:请在前方|在前方|前方)\s*${DISTANCE}\s*(?:处|后)\s*[,，:：]?\s*(?<action>.+)$""")
    private val distanceAfter = Regex("""^(?<action>.+?)\s+in\s+${DISTANCE}[.!]?$""", RegexOption.IGNORE_CASE)
    private val actions = listOf(
        "向左后方转弯" to 47, "向右后方转弯" to 48,
        "向左前方行驶" to 49, "向右前方行驶" to 50,
        "靠左行驶" to 13, "靠右行驶" to 14,
        "左转" to 1, "右转" to 2, "直行" to 3, "掉头" to 4,
    )
    // Accept a complete instruction, or a turn followed by a road destination.
    // A leading turn word can also describe a lane closure rather than a maneuver.
    private val chineseRoadSuffix = Regex("""[，,]?\s*(?:进入|驶入|转入|驶向)\s*([^，,。；;！？!?\s][^，,。；;！？!?]*)""")
    private val chineseRoadWarning = Regex(
        """(?:道路|车道|路段)(?:已|临时)?封闭|(?:临时|暂时)封闭(?:道路|路段|车道)|(?:暂未|尚未)开放|施工封闭|封闭(?:通行|中|施工|[）)]|$)|封路|禁止(?:车辆|机动车)?通行|禁止驶入|无法通行|(?:此路|道路)不通|临时管制|交通管制|请勿(?:通行|驶入|进入)"""
    )
    private val chineseStandaloneClosure = Regex(
        """(?:前方|当前)?(?:(?:道路|车道|路段)(?:(?:已|临时)?封闭|(?:暂未|尚未)开放)|(?:临时|暂时)封闭(?:道路|路段|车道)|此路不通|(?:道路|路段)?禁止(?:车辆|机动车)?通行)(?:[，,]\s*请绕行)?[。！]?"""
    )
    private val chineseNamedClosure = Regex(
        """(?:前方|当前)?\s*([^，,。；;！？!?]{1,80}?(?:大道|路|街|巷|桥|隧道))(?:[（(，,]\s*)?(?:道路|路段)?(?:(?:已|临时)?封闭|(?:暂未|尚未)开放)[）)]?"""
    )
    private val genericRoads = setOf("前方道路", "当前道路", "道路", "路段", "车道")
    private val chineseWarningSeparator = Regex("""[（(，,]\s*$""")
    private val chineseNegation = "(?:禁止|严禁|请勿|不得|不允许|不能)\\s*"
    private val chineseProhibitions = actions.associate { (word, maneuver) -> maneuver to Regex(chineseNegation + word) }
    private val chineseCompoundTurn = Regex("""(?:后请|随后|接着|后立刻)(?:立即)?(?:左转|右转|直行|掉头)""")
    private val chineseRerouting = Regex(
        """(?:已偏航[，,]\s*)?(?:正在重新规划路线|重新规划路线中|路线重新规划中)(?:[，,]\s*请稍候)?"""
    )
    private val chineseEnded = Regex("""(?:(?:本次)?导航(?:已)?(?:结束|取消)|已(?:结束|取消)导航)""")
    private val chineseConditionalOrPromotional = Regex(
        """(?:请确认|请核实)(?:道路)?(?:是否|能否)|(?:查看|领取|享受|往返)(?:[\p{IsHan}]{0,6})优惠|仅限[^，,。；;！？!?]{1,12}通行"""
    )
    private val chineseLines = Regex("""\R+""")
    private val englishActions = mapOf(
        "turn left" to 1, "turn right" to 2, "continue straight" to 3, "go straight" to 3,
        "make a u-turn" to 4, "make a u turn" to 4, "keep left" to 13, "keep right" to 14,
        "turn sharply left" to 47, "turn sharply right" to 48, "turn sharp left" to 47, "turn sharp right" to 48,
        "bear left" to 49, "bear right" to 50, "turn slightly left" to 49, "turn slightly right" to 50,
    )
    private val englishTurn = Regex(
        "^(" + englishActions.keys.joinToString("|", transform = Regex::escape) + ")(?:\\s+onto\\s+(.+)|[.!])?$",
        RegexOption.IGNORE_CASE,
    )

    fun parse(texts: List<String>, ongoing: Boolean): NavigationCue? = parseNotice(texts, ongoing).cue

    fun parseNotice(texts: List<String>, ongoing: Boolean, postedEpochSeconds: Long? = null): AmapNavigationNotice {
        if (!ongoing) return AmapNavigationNotice()
        var chineseTurn: NavigationCue? = null
        var conflictingTurns = false
        val blockedTurns = mutableSetOf<AmapTurnRestriction>()
        val restrictions = mutableSetOf<AmapTurnRestriction>()
        var chineseStatus: NavigationCue? = null
        var conflictingStatus = false
        var englishCue: NavigationCue? = null
        for (raw in texts) {
            val text = raw.replace('\u0000', ' ').trim()
            val statusText = text.trimEnd('。', '！', '…', '.', '!')
            val state = when {
                statusText == "已到达目的地" || statusText == "您已到达目的地" -> 2
                chineseRerouting.matches(statusText) -> 5
                chineseEnded.matches(statusText) -> 0
                else -> null
            }
            if (state != null) {
                if (chineseStatus?.state?.let { it != state } == true) conflictingStatus = true
                chineseStatus = NavigationCue(text, null, null, state)
                continue
            }
            val singleLine = text.replace(chineseLines, " ")
            val match = distance.matchEntire(singleLine) ?: chineseAheadDistance.matchEntire(singleLine)
                ?: distanceAfter.matchEntire(singleLine)
            val action = match?.groups?.get("action")?.value ?: singleLine
            val chinese = action.trim().trimEnd('。', '！', '!', '.').trimEnd()
            val reportedDistance = match?.let(::distanceMeters)
            if (match != null && reportedDistance == null) continue
            if (chineseStandaloneClosure.matches(chinese)) {
                restrictions += AmapTurnRestriction(null, reportedDistance)
                continue
            }
            val turn = actions.firstOrNull { (word, _) -> chinese.startsWith(word) }
            if (turn != null) {
                val (word, maneuver) = turn
                val suffixWithWarning = chinese.substring(word.length).trim()
                val clauses = suffixWithWarning.trimStart('，', ',', ' ')
                val separator = clauses.indexOfFirst { it in "，,。；;（(" }
                val closedRoad = if (separator >= 0) namedClosureRoad(clauses.substring(separator + 1).trim()) else null
                val suffix = if (closedRoad == null) suffixWithWarning else clauses.substring(0, separator).trimEnd()
                val roadWarning = chineseRoadWarning.find(suffix)
                val prohibited = chineseProhibitions.mapNotNull { (direction, pattern) ->
                    pattern.find(suffix)?.let { direction to it.range.first }
                }
                val waiver = listOfNotNull(roadWarning?.range?.first, prohibited.minOfOrNull { it.second }).minOrNull()
                val destination = if (waiver == null) suffix else {
                    val prefix = suffix.substring(0, waiver).trimEnd().replace(chineseWarningSeparator, "").trimEnd()
                    chineseRoadSuffix.matchAt(prefix, 0)?.groupValues?.get(0)
                        ?.trimEnd()?.removeSuffix("后")?.trimEnd() ?: prefix.removeSuffix("后").trimEnd()
                }
                val road = chineseRoadSuffix.matchEntire(destination)?.groupValues?.get(1)?.trim()
                    ?.takeUnless { it in genericRoads }
                if (closedRoad != null) {
                    restrictions += AmapTurnRestriction(null, reportedDistance, closedRoad)
                    if (road == null || road == closedRoad) continue
                }
                val turnRestriction = AmapTurnRestriction(maneuver, reportedDistance, road)
                if (roadWarning != null || chineseConditionalOrPromotional.containsMatchIn(suffix)) {
                    blockedTurns += turnRestriction
                    if (roadWarning != null) restrictions += turnRestriction
                    continue
                }
                restrictions += prohibited.map { AmapTurnRestriction(it.first, reportedDistance, road) }
                if (prohibited.any { it.first == maneuver } || chineseCompoundTurn.containsMatchIn(suffix) ||
                    match != null && (text.length > 128 || text != singleLine)) {
                    blockedTurns += turnRestriction
                    continue
                }
                if (match == null || destination.isNotEmpty() && road == null) continue
                val meters = reportedDistance ?: continue
                val previous = chineseTurn
                if (previous != null && (previous.maneuver != maneuver || previous.distanceMeters != meters ||
                        previous.nextRoad.isNotEmpty() && road != null && previous.nextRoad != road)) conflictingTurns = true
                if (previous == null || previous.nextRoad.isEmpty() && road != null) {
                    val instruction = if (waiver == null && closedRoad == null) action else word + destination
                    chineseTurn = NavigationCue(instruction, maneuver, meters, nextRoad = road.orEmpty())
                }
                continue
            }
            val closedRoad = namedClosureRoad(chinese)
            if (closedRoad != null) {
                restrictions += AmapTurnRestriction(null, reportedDistance, closedRoad)
                continue
            }
            // A separate field may say “请勿右转” without repeating the maneuver distance.
            val warning = chinese.removePrefix("前方").removePrefix("路口").trimStart()
            val prohibited = chineseProhibitions.filterValues { it.find(warning)?.range?.first == 0 }.keys
            restrictions += prohibited.map { AmapTurnRestriction(it, reportedDistance) }
            if (englishCue == null) englishCue = parseEnglish(text.take(128))
        }
        val cue = when {
            conflictingStatus -> null
            chineseStatus != null -> chineseStatus
            conflictingTurns -> null
            else -> (chineseTurn ?: englishCue)?.takeUnless { guidance ->
                blockedTurns.any { it.matches(guidance, sameNotification = true) } ||
                    restrictions.any { it.matches(guidance, sameNotification = true) }
            }
        }
        val warningOnly = restrictions.isNotEmpty() && chineseTurn == null && chineseStatus == null && englishCue == null
        return AmapNavigationNotice(
            if (cue != null && postedEpochSeconds != null) NotificationTrip.amap(cue, texts, postedEpochSeconds) else cue,
            restrictions, warningOnly,
        )
    }

    private fun namedClosureRoad(text: String): String? =
        chineseNamedClosure.matchEntire(text)?.groupValues?.get(1)?.trim()?.takeUnless { it in genericRoads }

    private fun parseEnglish(text: String): NavigationCue? {
        when (text.trimEnd('.', '…').lowercase()) {
            "you have arrived at your destination", "you've arrived at your destination", "arrived at destination" ->
                return NavigationCue(text, null, null, 2)
            "recalculating route", "rerouting" -> return NavigationCue(text, null, null, 5)
        }
        val match = distance.matchEntire(text) ?: distanceAfter.matchEntire(text) ?: return null
        val action = match.groups["action"]!!.value
        val english = englishTurn.matchEntire(action) ?: return null
        val turn = englishActions[english.groupValues[1].lowercase()] ?: return null
        val meters = distanceMeters(match) ?: return null
        return NavigationCue(action, turn, meters, nextRoad = english.groupValues[2])
    }

    internal fun distanceMeters(match: MatchResult): Long? {
        val value = match.groups["amount"]!!.value.toDoubleOrNull() ?: return null
        val scale = when (match.groups["unit"]!!.value.lowercase()) {
            "km", "公里", "千米", "kilometer", "kilometre", "kilometers", "kilometres" -> 1000.0
            "mi", "mile", "miles" -> 1609.344
            "ft", "foot", "feet" -> 0.3048
            else -> 1.0
        }
        val meters = value * scale
        if (!meters.isFinite() || meters !in 0.0..1_000_000.0) return null
        return if (scale == 1.0 || scale == 1000.0) meters.toLong() else meters.roundToLong()
    }
}
