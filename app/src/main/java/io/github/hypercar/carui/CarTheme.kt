package io.github.hypercar.carui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.hypercar.R
import io.github.hypercar.ui.theme.LocalAppPalette

internal fun CarThemeMode.isDark(receiverNight: Boolean?, systemNight: Boolean) = when (this) {
    CarThemeMode.LIGHT -> false
    CarThemeMode.DARK -> true
    CarThemeMode.AUTO -> receiverNight ?: systemNight
}

internal val CarDark: Boolean
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.dark

internal val DayCarInk = Color(0xFF1F2A37)

internal data class DesktopPalette(
    val background: Color, val ink: Color, val muted: Color, val accent: Color,
    val panel: Color, val dock: Color, val dockAccent: Color = accent,
)

/** Base palettes. The host resolves layout and owns displays, night policy and tasks. */
internal enum class DesktopStyle(
    val id: String, val label: Int, val description: Int,
    val day: DesktopPalette, val night: DesktopPalette,
) {
    LIQUID("liquid", R.string.car_style_liquid, R.string.car_style_liquid_hint,
        DesktopPalette(Color(0xFFE8EEF6), DayCarInk, Color(0xFF475973), Color(0xFF2F80ED),
            Color(0xB8F4F9FF), DayDockTint, DayDockAccent),
        DesktopPalette(Color(0xFF05050C), Color(0xFFF5F5FA), Color(0xFFB4B5C5), Color(0xFF22D3EE),
            Color(0xBC0B1426), Color(0xA00A1326))),
    CRYSTAL("crystal", R.string.car_style_crystal, R.string.car_style_crystal_hint,
        DesktopPalette(Color(0xFFEDEBFF), Color(0xFF201D3C), Color(0xFF494264), Color(0xFF4831A5),
            Color(0xDBF1EFFF), Color(0xD9F3F1FF)),
        DesktopPalette(Color(0xFF100C23), Color(0xFFF8F7FF), Color(0xFFCDC8E9), Color(0xFFC8BAFF),
            Color(0xE41A1631), Color(0xE216142D))),
    MINIMAL("minimal", R.string.car_style_minimal, R.string.car_style_minimal_hint,
        DesktopPalette(Color(0xFFE8F1EC), Color(0xFF0C2C29), Color(0xFF355551), Color(0xFF006453),
            Color(0xE8F7FFFB), Color(0xE1F5FFFA)),
        DesktopPalette(Color(0xFF071411), Color(0xFFF1FFFB), Color(0xFFB7D6CD), Color(0xFF70E9CC),
            Color(0xE90B211E), Color(0xE80C201E)));

    fun palette(dark: Boolean) = if (dark) night else day
    fun radius(base: Dp): Dp = when (this) {
        LIQUID -> base
        CRYSTAL -> base * 1.25f
        MINIMAL -> base.coerceAtMost(12.dp)
    }

    companion object {
        fun fromId(id: String?) = entries.firstOrNull { it.id == id } ?: LIQUID
    }
}

internal val LocalDesktopStyle = compositionLocalOf { DesktopStyle.LIQUID }
internal val LocalDesktopPack = compositionLocalOf<DesktopPack?> { null }
internal val CarColors: DesktopPalette
    @Composable @ReadOnlyComposable get() = LocalDesktopPack.current?.palette(CarDark) ?: LocalDesktopStyle.current.palette(CarDark)

val CarBg: Color
    @Composable @ReadOnlyComposable get() = CarColors.background

val CarInk: Color
    @Composable @ReadOnlyComposable get() = CarColors.ink

val CarMuted: Color
    @Composable @ReadOnlyComposable get() = CarColors.muted

val CarAccent: Color
    @Composable @ReadOnlyComposable get() = CarColors.accent
