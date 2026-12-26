package io.github.hypercar.carui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import io.github.hypercar.ui.screens.DesktopPreviewLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopStyleTest {
    @Test fun previewFollowsDrivingSideAndReservesTheDockAndMapCenter() {
        for (right in listOf(false, true)) for (bottom in listOf(false, true)) {
            val edge = if (bottom) CarDockEdge.BOTTOM else if (right) CarDockEdge.RIGHT else CarDockEdge.LEFT
            for (immersive in listOf(false, true)) {
                val p = DesktopPreviewLayout(CarHomeArrangement(edge, right), immersive)
                val center = (p.mapLeft + p.mapRight) / 2
                assertEquals(bottom, p.bottom)
                assertEquals(!bottom && right, p.dockRight)
                assertTrue(p.mapLeft < p.mapRight && p.mapLeft >= 0 && p.mapRight <= 360)
                if (right) assertTrue(p.cardLeft + p.cardWidth < if (immersive) center else p.mapLeft)
                else assertTrue(p.cardLeft > if (immersive) center else p.mapRight)
            }
        }
    }

    @Test fun storedIdsAreStableAndUnknownStylesFallBackToLiquid() {
        assertSame(DesktopStyle.LIQUID, DesktopStyle.fromId(null))
        assertSame(DesktopStyle.LIQUID, DesktopStyle.fromId("retired"))
        assertSame(DesktopStyle.CRYSTAL, DesktopStyle.fromId("crystal"))
        assertSame(DesktopStyle.MINIMAL, DesktopStyle.fromId("minimal"))
        DesktopStyle.entries.forEach { assertSame(it, DesktopStyle.fromId(it.id)) }
    }

    @Test fun liquidKeepsTheOriginalDayAndNightDefaults() {
        val style = DesktopStyle.LIQUID
        assertEquals(DayDockTint, style.day.dock)
        assertEquals(DayDockAccent, style.day.dockAccent)
        assertEquals(DayCarInk, style.day.ink)
        assertEquals(Color(0xA00A1326), style.night.dock)
        assertEquals(Color(0xFF22D3EE), style.night.accent)
        assertEquals(22.dp, style.radius(22.dp))
    }

    @Test fun styleSelectionDoesNotChangeDayNightLayoutOrMediaSettings() {
        val before = CarUiSettings.desktopStyle
        fun settings() = with(CarUiSettings) {
            listOf(themeMode, immersiveDesktop, wallpaper, drivingMode, defaultMap, savedMap,
                defaultMusicPackage, musicCardMode, musicCardProjectionPackage, navigationMusicCard)
        }
        val original = settings()
        try {
            for (style in DesktopStyle.entries + DesktopStyle.LIQUID) {
                CarUiSettings.updateDesktopStyle(style)
                assertSame(style, CarUiSettings.desktopStyle)
                assertEquals(original, settings())
            }
        } finally {
            CarUiSettings.updateDesktopStyle(before)
        }
    }

    @Test fun newStylesKeepTextAndSymbolsReadableOnBrightAndDarkBackgrounds() {
        for (style in listOf(DesktopStyle.MINIMAL, DesktopStyle.CRYSTAL)) {
            for (dark in listOf(false, true)) {
                val colors = style.palette(dark)
                for (under in listOf(Color.White, Color.Black)) {
                    fun check(foreground: Color, background: Color, required: Float) {
                        val a = foreground.luminance() + .05f
                        val b = background.compositeOver(under).luminance() + .05f
                        val ratio = maxOf(a, b) / minOf(a, b)
                        assertTrue("$style dark=$dark contrast=$ratio foreground=$foreground", ratio >= required)
                    }
                    check(colors.ink, colors.dock, 4.5f)
                    check(colors.dockAccent, colors.dock, 3f)
                    check(colors.ink, colors.panel, 4.5f)
                    check(colors.muted, colors.panel, 4.5f)
                    check(colors.accent, colors.panel, 4.5f)
                }
            }
        }
    }
}
