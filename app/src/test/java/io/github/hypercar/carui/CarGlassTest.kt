package io.github.hypercar.carui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarGlassTest {
    @Test fun activeMapSamplesLightMoreSlowlyAndStillPausesWhenHidden() {
        val clock = DockLightClock()
        fun sample(time: Long, active: Boolean = true) = clock.advance(time, active, mapActive = true)
        assertEquals(0f, sample(0), 0f)
        assertEquals(0f, sample(119), 0f)
        assertEquals(120f / 16000, sample(120), 0f)
        assertEquals(120f / 16000, sample(240, false), 0f)
        assertEquals(120f / 16000, sample(5000), 0f)
        assertEquals(240f / 16000, sample(5120), 0f)
    }

    @Test fun signalUsesThePrimaryRadioBeforeLookingForVendorOrAndroidLevels() {
        val dump = "mSignalStrength=SignalStrength:{mCdma=CellSignalStrengthCdma: level=0," +
            "mLte=CellSignalStrengthLte: level=4,mNr=CellSignalStrengthNr:{miuiLevel = 2 level=1}"
        assertEquals(DockSignal(4, "4G"), parseDockSignal("$dump,primary=CellSignalStrengthLte}\nmNetworkType=LTE"))
        assertEquals(DockSignal(2, "5G"), parseDockSignal("$dump,primary=CellSignalStrengthNr}\nmNetworkType=NR"))
        assertEquals(DockSignal(2, "5G"), parseDockSignal("$dump,primary=CellSignalStrengthNr}\nmNetworkType=UNKNOWN"))
        assertEquals(DockSignal(4, "4G"), parseDockSignal("$dump,primary=CellSignalStrengthLte}"))
        assertEquals(DockSignal(4, "4G"), parseDockSignal("$dump}\nmNetworkType=LTE_CA"))
        assertEquals(DockSignal.Unavailable, parseDockSignal("$dump}\nmNetworkType=UNKNOWN"))
        assertEquals(DockSignal.Unavailable, parseDockSignal("$dump,primary=CellSignalStrengthGsm}\nmNetworkType=GSM"))
        assertEquals(DockSignal.Unavailable, parseDockSignal(dump.replace("level=4", "invalid") + "}\nmNetworkType=LTE"))
    }

    @Test fun dockSignalDoesNotBorrowAnotherSimsLabel() {
        val second = "mSignalStrength=miuiLevel=4\nmNetworkType=NR"
        assertEquals(DockSignal(2, "?"), parseDockSignal("mSignalStrength=level=2\n$second"))
        assertEquals(DockSignal(0, "?"), parseDockSignal("mSignalStrength=unknown\n$second"))
    }

    @Test fun dockSignalReplacesBothFieldsEvenWhenTheNetworkTypeDisappears() {
        val samples = listOf(
            "mSignalStrength=miuiLevel = 4 level = 1\nmNetworkType=NR",
            "mSignalStrength=level=3\nmNetworkType=LTE_CA",
            "mSignalStrength=level=2\nmNetworkType=HSPA",
            "mSignalStrength=level=1\nmNetworkType=EDGE",
            "mSignalStrength=level=2",
            "mSignalStrength=level=0\nmNetworkType=NR",
            "mNetworkType=LTE", "", "mSignalStrength=level=3\nmNetworkType=UNKNOWN",
        )
        assertEquals(listOf(DockSignal(4, "5G"), DockSignal(3, "4G"), DockSignal(2, "3G"),
            DockSignal(1, "2G"), DockSignal(2, "?"), DockSignal(0, ""),
            DockSignal(0, "?"), DockSignal(0, "?"), DockSignal(3, "?")),
            samples.map(::parseDockSignal))
    }

    @Test fun daylightDockKeepsInkReadableWithoutHidingTheWallpaper() {
        val face = DayDockFace.filter { it.first in 0.07f..0.92f }
        assertTrue(face.first().first <= .09f && face.last().first >= .91f)
        val symbols = listOf(DayDockAccent, dockBatteryColor(15, false, false),
            dockBatteryColor(40, false, false), dockBatteryColor(100, false, false))
        for ((position, shine) in face) {
            val dark = shine.compositeOver(DayDockTint.compositeOver(Color.Black))
            val light = shine.compositeOver(DayDockTint.compositeOver(Color.White))
            fun contrast(ink: Color) = (dark.luminance() + .05f) / (ink.luminance() + .05f)
            assertTrue("Ink contrast at $position", contrast(DayCarInk) >= 4.5f)
            for (symbol in symbols) assertTrue("Icon contrast at $position", contrast(symbol) >= 3f)
            assertTrue("Translucency at $position", light.luminance() - dark.luminance() > .2f)
        }
    }

    @Test fun dockBatteryUsesCurrentThemeAndChargingOverridesLowLevel() {
        assertEquals(Color(0xFFEF4444), dockBatteryColor(15, false, true))
        assertEquals(Color(0xFFF59E0B), dockBatteryColor(16, false, true))
        assertEquals(Color(0xFF34D399), dockBatteryColor(41, false, true))
        for (dark in listOf(false, true, false)) {
            assertEquals(dockBatteryColor(100, false, dark), dockBatteryColor(5, true, dark))
            assertTrue(dockBatteryColor(15, false, dark) != dockBatteryColor(16, false, dark))
            assertTrue(dockBatteryColor(40, false, dark) != dockBatteryColor(41, false, dark))
        }
    }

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
