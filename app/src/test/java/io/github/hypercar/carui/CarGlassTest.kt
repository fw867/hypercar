package io.github.hypercar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarGlassTest {
    @Test fun coverKeepsClearPixelsBetweenHeaderAndControlsOnlyWhenSpaceAllows() {
        for (height in listOf(260f, 320f, 420f, 720f)) {
            for (scale in listOf(1f, 1.3f, 2f)) {
                val band = coverBand(height, scale)
                if (height < 189f + 66f * scale) {
                    assertEquals(null, band)
                    continue
                }
                requireNotNull(band)
                assertTrue(band.headerEnd < band.clearStart && band.clearStart < band.clearEnd)
                assertTrue(band.clearEnd < band.titleStart && band.titleStart < 1f)
                assertTrue(height * band.headerEnd >= 49.9f)
                assertTrue(height * (1f - band.titleStart) >= 114.9f + 66f * scale)
            }
        }
    }

    @Test fun dockLightCoalescesFastFramesAndLimitsIdleMovement() {
        val clock = DockLightClock()
        assertEquals(0f, clock.advance(1000, true), 0f)
        assertEquals(0f, clock.advance(1016, true), 0f)
        assertEquals(0f, clock.advance(1048, true), 0f)
        assertEquals(64f / 16000, clock.advance(1064, true), 0f)
        assertEquals(184f / 16000, clock.advance(1564, true), 0f)
    }

    @Test fun dockLightFreezesWhenHiddenAndWrapsAfterOneCycle() {
        val clock = DockLightClock()
        for (frame in 0..159) clock.advance(frame * 100L, true)
        val last = 15900f / 16000
        assertEquals(last, clock.advance(16000, false), 0f)
        assertEquals(last, clock.advance(67000, false), 0f)
        assertEquals(last, clock.advance(68000, true), 0f)
        assertEquals(0f, clock.advance(68100, true), 0f)
    }

    @Test fun manualAppearanceWinsOverReceiverAndPhone() {
        for (receiver in listOf(true, false, null)) {
            for (phone in listOf(true, false)) {
                assertFalse(CarThemeMode.LIGHT.isDark(receiver, phone))
                assertTrue(CarThemeMode.DARK.isDark(receiver, phone))
            }
        }
    }

    @Test fun autoUsesUiThenLegacyThenSystemAndIgnoresMapOnlyUpdates() {
        val auto = CarThemeMode.AUTO
        val ui = ReceiverUiState(uiNight = false, mapNight = true, legacyNight = true)
        assertFalse(auto.isDark(ui.effectiveUiNight, true))
        assertTrue(auto.isDark(ui.copy(uiNight = null).effectiveUiNight, false))
        val mapOnly = ReceiverUiState(mapNight = true)
        assertFalse(auto.isDark(mapOnly.effectiveUiNight, false))
        assertTrue(auto.isDark(mapOnly.effectiveUiNight, true))
    }

    @Test fun switchingToAutoImmediatelyUsesCurrentReceiverAppearance() {
        val receiver = ReceiverUiStore()
        receiver.handle("uiAppearanceUpdate", """{"night":false}""")
        assertTrue(CarThemeMode.DARK.isDark(receiver.state.value.effectiveUiNight, true))
        assertFalse(CarThemeMode.AUTO.isDark(receiver.state.value.effectiveUiNight, true))
        receiver.handle("uiAppearanceUpdate", """{"night":true}""")
        assertTrue(CarThemeMode.AUTO.isDark(receiver.state.value.effectiveUiNight, false))
    }

    @Test fun frostTracksCentredWallpaperWhenViewAreaMovesOrChangesAspect() {
        assertEquals(DisplayRect(0, -149, 2928, 1098), wallpaperCrop(1920, 720, DisplayRect(0, 0, 2928, 800)))
        assertEquals(DisplayRect(-140, 20, 1920, 720), wallpaperCrop(1920, 720, DisplayRect(100, 20, 1440, 720)))
        val inset = DisplayRect(41, 22, 1280, 480)
        assertEquals(inset, wallpaperCrop(1920, 720, inset))
    }
}
