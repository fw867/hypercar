package io.github.hypercar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneProjectionSizeTest {
    private val phone = PhoneProjectionSize(1200, 2600, 480)

    @Test fun expandedRegionUsesFullAvailableHeight() {
        assertEquals(480 to 1040, phone.fit(2000, 1040))
    }

    @Test fun narrowCardUsesFullAvailableWidth() {
        assertEquals(360 to 780, phone.fit(360, 1040))
    }

    @Test fun expandedDisplayMatchesItsCanvasAndExposesTabletWidth() {
        assertEquals(PhoneProjectionSize(2200, 800, 213), phone.expanded(2200, 800))
        assertEquals(PhoneProjectionSize(600, 1000, 160), phone.expanded(600, 1000))
    }

    @Test fun weChatTabletFitsAndCentersWithinWideReceiverCanvas() {
        val region = PhoneProjectionSize(3584, 1800, 400).fitRegion(2761, 800)
        assertEquals(ProjectionRegion(584, 0, 2177, 800), region)
        assertEquals(1593, region.width)
        assertEquals(800, region.height)
        assertFalse(region.contains(583f, 20f))
        assertTrue(region.contains(584f, 20f))
        assertTrue(region.contains(2176f, 799f))
        assertFalse(region.contains(2177f, 20f))
    }
}
