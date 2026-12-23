package io.github.hypercar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneProjectionSizeTest {
    @Test fun identicalGeometryDoesNotConflateTwoWindowAttachments() {
        val size = PhoneProjectionSize(480, 640, 200)
        val crop = ProjectionRegion(10, 0, 470, 640)
        val retired = MediaCardProjection.WindowViewport(size, crop, fit = true)
        val fresh = MediaCardProjection.WindowViewport(size, crop, fit = true)
        val updates = kotlinx.coroutines.flow.MutableStateFlow(retired)
        updates.value = fresh
        org.junit.Assert.assertSame(fresh, updates.value)
    }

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

    @Test fun musicCardUsesItsOwnAspectRatioAndReadableDensity() {
        assertEquals(PhoneProjectionSize(450, 690, 200), phone.musicCard(450, 690))
        assertEquals(PhoneProjectionSize(270, 480, 120), phone.musicCard(180, 320))
        assertEquals(PhoneProjectionSize(720, 420, 186), phone.musicCard(720, 420))
    }

    @Test fun musicCardProjectionUsesTheCarUiDensity() {
        assertEquals(PhoneProjectionSize(450, 690, 160), musicCardProjectionViewport(450, 690, 160))
        assertEquals(PhoneProjectionSize(450, 690, 120), musicCardProjectionViewport(450, 690, 60))
        assertEquals(PhoneProjectionSize(450, 690, 640), musicCardProjectionViewport(450, 690, 900))
    }

    @Test fun musicCardFitsTheActualAppWindowAndMapsTouchesIntoThatCrop() {
        val source = PhoneProjectionSize(450, 690, 200)
        val appBounds = ProjectionRegion(45, 25, 405, 665)
        val viewport = MediaCardProjection.WindowViewport(source, appBounds, fit = true)
        val fitted = viewport.fitRegion(450, 690)!!
        assertEquals(ProjectionRegion(31, 0, 419, 690), fitted)
        assertFalse(fitted.contains(30f, 100f))
        assertEquals(225, appBounds.sourceX(225f - fitted.left, fitted.width))
        assertEquals(345, appBounds.sourceY(345f - fitted.top, fitted.height))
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
