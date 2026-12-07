package io.github.hypercar.navigation

import androidx.annotation.StringRes
import io.github.hypercar.R
import io.github.hypercar.core.StatusStrings

/** The source's numeric turn is converted before a locale is chosen for any display. */
internal enum class NavigationTurn(val wireType: Int, val canonical: String, @StringRes val label: Int) {
    LEFT(1, "左转", R.string.car_turn_left),
    RIGHT(2, "右转", R.string.car_turn_right),
    STRAIGHT(3, "直行", R.string.car_turn_straight),
    CONTINUE(3, "顺行", R.string.car_turn_continue),
    UTURN(4, "掉头", R.string.car_turn_uturn),
    ROUNDABOUT_ENTER(6, "进入环岛", R.string.car_turn_roundabout_enter),
    ROUNDABOUT_EXIT(7, "驶出环岛", R.string.car_turn_roundabout_exit),
    ROUNDABOUT_LEFT(6, "在环岛左转", R.string.car_turn_roundabout_left),
    ROUNDABOUT_RIGHT(6, "在环岛右转", R.string.car_turn_roundabout_right),
    ROUNDABOUT_STRAIGHT(6, "在环岛直行", R.string.car_turn_roundabout_straight),
    ROUNDABOUT_UTURN(19, "在环岛掉头", R.string.car_turn_roundabout_uturn),
    START(11, "开始导航", R.string.nav_turn_start),
    DESTINATION(12, "前往目的地", R.string.nav_turn_destination),
    KEEP_LEFT(13, "靠左行驶", R.string.nav_turn_keep_left),
    KEEP_RIGHT(14, "靠右行驶", R.string.nav_turn_keep_right),
    SHARP_LEFT(47, "向左后方转弯", R.string.car_turn_sharp_left),
    SHARP_RIGHT(48, "向右后方转弯", R.string.car_turn_sharp_right),
    SLIGHT_LEFT(49, "向左前方行驶", R.string.car_turn_slight_left),
    SLIGHT_RIGHT(50, "向右前方行驶", R.string.car_turn_slight_right),
}

internal fun NavigationCue.withDisplayInstruction(strings: StatusStrings): NavigationCue {
    val text = generatedTurnLabel?.let { label ->
        val turn = strings.getString(label)
        if (nextRoad.isEmpty()) turn else strings.getString(R.string.car_turn_and_road, turn, nextRoad)
    } ?: instruction
    val preview = upcomingManeuver?.let {
        val localized = strings.getString(it.generatedTurnLabel)
        if (localized == it.instruction) it else it.copy(instruction = localized)
    }
    return if (instruction == text && upcomingManeuver == preview) this
    else copy(instruction = text, upcomingManeuver = preview)
}

internal fun NavigationCue.clusterBannerText(strings: StatusStrings): String =
    listOfNotNull(distanceMeters?.let { strings.getString(R.string.car_distance_meters, it) },
        withDisplayInstruction(strings).instruction).joinToString("  ")
