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
    val label = generatedTurnLabel ?: return this
    val turn = strings.getString(label)
    val text = if (nextRoad.isEmpty()) turn else strings.getString(R.string.car_turn_and_road, turn, nextRoad)
    return if (instruction == text) this else copy(instruction = text)
}

internal fun NavigationCue.clusterBannerText(strings: StatusStrings): String =
    listOfNotNull(distanceMeters?.let { strings.getString(R.string.car_distance_meters, it) },
        withDisplayInstruction(strings).instruction).joinToString("  ")
