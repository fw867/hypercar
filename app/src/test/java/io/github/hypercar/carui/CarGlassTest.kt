package io.github.hypercar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarGlassTest {
    @Test fun progressDragDoesNotRequireLyricsOrArtwork() {
        val song = NowPlaying(available = true, durationMs = 180000,
            mediaDetails = MediaPlaybackDetails(canSeek = true))
        assertTrue(song.canDragProgress(false, UiLimits()))
        assertFalse(song.canDragProgress(true, UiLimits()))
        assertFalse(song.canDragProgress(false, UiLimits(true, setOf("musicLists"))))
        assertFalse(song.copy(durationMs = 0).canDragProgress(false, UiLimits()))
        assertFalse(song.copy(mediaDetails = MediaPlaybackDetails()).canDragProgress(false, UiLimits()))
    }

    @Test fun newSongWaitsOnlyWhenItStillHasOldPlaybackAnchor() {
        val previous = MediaPlaybackPositionAnchor(55_000, 10_000, 1f)
        val next = MediaPlaybackPositionAnchor(0, 12_000, 1f)
        val last = LastCardPosition()
        assertEquals(null, last.onTrackChange(previous))
        last.anchor = previous
        assertEquals(null, last.onTrackChange(next))
        val hold = requireNotNull(last.onTrackChange(previous.copy()))
        assertEquals(0L, hold.position(90_000))
        assertFalse(hold.confirmed(previous, 56_000, 90_000))
        assertTrue(hold.confirmed(next, 100, 90_000))
    }

    @Test fun seekWaitsForMatchingProgressAndHasItsOwnTimeoutIdentity() {
        val first = CardProgressHold(.75f)
        val second = CardProgressHold(.25f)
        assertTrue(first != CardProgressHold(.75f))
        assertEquals(75_000L, first.position(100_000))
        assertFalse(first.confirmed(null, 5_000, 100_000))
        assertTrue(first.confirmed(null, 75_650, 100_000))
        assertFalse(second.confirmed(null, 75_650, 100_000))
        assertTrue(second.confirmed(null, 25_000, 100_000))
        assertFalse(second.confirmed(null, 0, 0))
    }

    @Test fun coverContrastFollowsArtworkInsteadOfPhoneTheme() {
        val pixels = IntArray(196)
        for (dark in listOf(false, true)) {
            pixels.fill(0)
            assertEquals(CoverContrast(dark, dark), coverContrast(pixels, 14, 14, dark))
            pixels.fill(0xff101020.toInt())
            assertEquals(CoverContrast(true, true), coverContrast(pixels, 14, 14, dark))
            pixels.fill(-1, 98)
            assertEquals(CoverContrast(true, false), coverContrast(pixels, 14, 14, dark))
            pixels.fill(-1)
            assertEquals(CoverContrast(false, false), coverContrast(pixels, 14, 14, dark))
            pixels.fill(0xff101020.toInt(), 98)
            assertEquals(CoverContrast(false, true), coverContrast(pixels, 14, 14, dark))
        }
    }

    @Test fun coverStaysClearFromTopUntilTheFadeAboveTrackDetails() {
        for (height in listOf(180f, 225f, 260f, 320f, 420f, 720f)) {
            for (scale in listOf(1f, 1.3f, 2f)) {
                val band = coverBand(height, scale)
                if (height <= 115f + 66f * scale) {
                    assertEquals(null, band)
                    continue
                }
                requireNotNull(band)
                assertTrue(band.clearEnd >= .399f * band.titleStart)
                assertTrue(band.clearEnd < band.titleStart && band.titleStart < 1f)
                if (height * band.titleStart >= 74f) assertTrue(height * band.clearEnd >= 50f)
                assertTrue(height * (1f - band.titleStart) >= 114.9f + 66f * scale)
            }
        }
    }

    @Test fun coverFadeEasesInAndOutWithoutReversing() {
        val band = requireNotNull(coverBand(420f, 1f))
        val stops = band.stops
        assertEquals(band.clearEnd, stops.first().first, .0001f)
        assertEquals(band.titleStart, stops.last().first, .0001f)
        assertEquals(0f, stops.first().second, 0f)
        assertEquals(1f, stops.last().second, 0f)
        val steps = stops.zipWithNext { a, b ->
            assertTrue(a.first < b.first)
            b.second - a.second
        }
        assertTrue(steps.all { it > 0f })
        assertTrue(steps.first() < steps[steps.size / 2])
        assertTrue(steps.last() < steps[steps.size / 2])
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
