package io.github.hypercar.carui

import org.junit.Assert.assertEquals
import org.junit.Test

class HomeSplitTest {
    private val split = HomeSplit(1000, 1200, 1f)

    @Test fun defaultUsesSafeWidthButSavedRatioUsesCardSpace() {
        assertEquals(300, split.musicWidth(null))
        assertEquals(500, split.musicWidth(.5f))
        assertEquals(400, HomeSplit(800, 980, 1f).musicWidth(.5f))
        assertEquals(300, split.musicWidth(Float.NaN))
    }

    @Test fun draggingTracksThePhysicalDividerOnEitherSide() {
        assertEquals(440, split.drag(300, -140f, mapOnRight = false))
        assertEquals(440, split.drag(300, 140f, mapOnRight = true))
        assertEquals(240, split.drag(300, 60f, mapOnRight = false))
        assertEquals(240, split.drag(300, -60f, mapOnRight = true))
    }

    @Test fun clampForTransportControlsAndNavigation() {
        assertEquals(180, split.drag(300, 9999f, false))
        assertEquals(700, split.drag(300, -9999f, false))
        assertEquals(360, HomeSplit(1800, 2100, 2f).musicWidth(.01f))
        assertEquals(360, HomeSplit(600, 760, 1f).musicWidth(.99f))
    }

    @Test fun narrowScreenStillLeavesBothCardsVisible() {
        val narrow = HomeSplit(300, 410, 1f)
        assertEquals(120, narrow.musicWidth(.001f))
        assertEquals(150, narrow.musicWidth(.99f))
        assertEquals(0, HomeSplit(0, 120, 1f).musicWidth(null))
    }
}
