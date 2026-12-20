package io.github.hypercar.carui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.Color
import io.github.hypercar.ui.theme.LocalAppPalette

internal fun CarThemeMode.isDark(receiverNight: Boolean?, systemNight: Boolean) = when (this) {
    CarThemeMode.LIGHT -> false
    CarThemeMode.DARK -> true
    CarThemeMode.AUTO -> receiverNight ?: systemNight
}

internal val CarDark: Boolean
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.dark

val CarBg: Color
    @Composable @ReadOnlyComposable get() = if (CarDark) Color(0xFF05050C) else Color(0xFFE8EEF6)


internal val DayCarInk = Color(0xFF1F2A37)
val CarInk: Color
    @Composable @ReadOnlyComposable get() = if (CarDark) Color(0xFFF5F5FA) else DayCarInk

val CarMuted: Color
    @Composable @ReadOnlyComposable get() = if (CarDark) Color(0xFFB4B5C5) else Color(0xFF475973)

val CarAccent: Color
    @Composable @ReadOnlyComposable get() = if (CarDark) Color(0xFF22D3EE) else Color(0xFF2F80ED)
