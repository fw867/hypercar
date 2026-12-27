package io.github.hypercar.core

import io.github.hypercar.carui.DisplayRect
import org.junit.Assert.*
import org.junit.Test

class ClusterCompositionTest {
    private val view = DisplayRect(416, 120, 1088, 480)
    private val safe = DisplayRect(702, 192, 504, 368)

    @Test fun narrowStripOnlyPositionsTheMapInsideAValidViewport() {
        val strip = safe.copy(x = 950, width = 8)
        assertEquals(view, clusterViewport(1920, 720, strip, view))
        assertEquals(DisplayRect(0, 0, 1920, 720), clusterViewport(1920, 720, strip))
        assertEquals(safe, clusterViewport(1920, 720, safe))
        assertNull(clusterViewport(1920, 720, strip, strip))
        assertNull(clusterViewport(1920, 720, strip.copy(x = view.right - 7), view))
        assertNull(clusterViewport(1920, 720, strip.copy(x = Int.MAX_VALUE), view))
        assertNull(clusterViewport(1920, 720, strip, view.copy(y = Int.MAX_VALUE)))
        assertNull(clusterViewport(1920, 720, strip.copy(width = 7), view))
        assertNull(clusterViewport(1920, 720, strip.copy(height = 15), view))
        for (area in listOf(strip, safe.copy(height = 16), safe.copy(width = 63), safe.copy(height = 47))) {
            val layout = ClusterMapLayout(view, area)
            assertNull(layout.compassBounds())
            assertNull(layout.bannerBounds())
        }
    }

    @Test fun tilesCoverAntialiasedEdgesAndRemainInsideOffsetSafeArea() {
        for (area in listOf(safe, view, safe.copy(width = 64, height = 48), safe.copy(width = 269, height = 155))) {
            val layout = ClusterMapLayout(view, area)
            val banner = checkNotNull(layout.bannerBounds())
            val compass = checkNotNull(layout.compassBounds())
            assertEquals(banner, banner.intersect(area))
            assertEquals(compass, compass.intersect(area))
            assertNull(compass.intersect(banner))
            assertEquals(area.width, banner.width)
            assertTrue(banner.y <= layout.bannerTop && banner.bottom >= layout.bannerBottom)
            assertTrue(compass.y <= layout.compassY - layout.compassRadius)
            assertTrue(compass.bottom >= layout.compassY + layout.compassRadius)
            assertTrue(banner.width * banner.height + compass.width * compass.height < area.width * area.height / 2)
        }
    }

    @Test fun distanceEtaAndBearingInvalidateOnlyTheirOwnTile() {
        val key = ClusterGuidanceKey(ClusterMapLayout(view, safe), "50 m", "12:45", 10, false)
        assertTrue(key.bannerChanged(null))
        assertTrue(key.compassChanged(null))
        for (next in listOf(key.copy(text = "40 m"), key.copy(eta = null))) {
            assertTrue(next.bannerChanged(key))
            assertFalse(next.compassChanged(key))
        }
        for (next in listOf(key.copy(course = 12), key.copy(course = null))) {
            assertFalse(next.bannerChanged(key))
            assertTrue(next.compassChanged(key))
        }
        for (next in listOf(key.copy(night = true), key.copy(layout = ClusterMapLayout(view, safe.copy(x = 700))),
                key.copy(layout = ClusterMapLayout(view.copy(height = 440), safe)))) {
            assertTrue(next.bannerChanged(key))
            assertTrue(next.compassChanged(key))
        }
        val repeated = key.copy(layout = ClusterMapLayout(view, safe))
        assertFalse(repeated.bannerChanged(key))
        assertFalse(repeated.compassChanged(key))
    }

    @Test fun reusingTheBridgeDoesNotReuseAnotherEncodersOverlay() {
        val texture = ClusterOverlayCache()
        val first = Any()
        val second = Any()
        assertTrue(texture.needsUpload(first, 1))
        texture.uploaded(first, 1)
        assertFalse(texture.needsUpload(first, 1))
        assertTrue(texture.needsUpload(first, 2))
        assertTrue(texture.needsUpload(second, 1))
        texture.reset()
        assertTrue(texture.needsUpload(first, 1))
    }

    @Test fun onlyTheMapIsDimmedForNightInBothRenderers() {
        assertEquals(1f, clusterMapBrightness(false), 0f)
        assertEquals(0, clusterMapShade(false))
        assertEquals(.75f, clusterMapBrightness(true), .002f)
        assertEquals(64, clusterMapShade(true))
    }
}
