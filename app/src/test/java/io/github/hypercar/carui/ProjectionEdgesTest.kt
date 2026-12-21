package io.github.hypercar.carui

import org.junit.Assert.*
import org.junit.Test

class ProjectionEdgesTest {
    private fun picture(left: Int = 0, top: Int = 0, right: Int = 0, bottom: Int = 0) =
        IntArray(128 * 72) {
            if (it % 128 in left until 128 - right && it / 128 in top until 72 - bottom) 0xff6688aa.toInt()
            else 0xff020202.toInt()
        }

    @Test fun fourBordersAreMeasuredInEncoderPixelsWithoutSavingTheImage() {
        val pixels = picture(12, 5, 10, 6)
        pixels[0] = -1
        val sample = ProjectionEdges.describe(pixels, 1024, 576)
        assertTrue(sample, sample.contains("edges=source_bands"))
        assertTrue(sample, sample.contains("ltrbPx=96,40,80,48"))
        assertTrue(ProjectionEdges.describe(picture(0, 7, 0, 7), 1024, 576).contains("ltrbPx=0,56,0,56"))
    }

    @Test fun darkOrIncompleteEvidenceDoesNotBlameTheReceiver() {
        for (pixels in listOf(null, intArrayOf(1), IntArray(128 * 72) { 0xff121212.toInt() },
            IntArray(128 * 72), picture(12, 0, 0, 0))) {
            assertTrue(ProjectionEdges.describe(pixels, 1024, 576).contains("edges=unknown"))
        }
        assertTrue(ProjectionEdges.describe(picture(), 1024, 576).contains("edges=content_at_edges"))
    }

    @Test fun pageAndEngineChangesWaitForFreshFramesAndDiscardOldResults() {
        val window = EdgeProbeWindow()
        val home = Any()
        val map = Any()
        val first = Any()
        val second = Any()
        assertFalse(window.due(0, home, first, 10))
        assertFalse(window.due(1499, home, first, 30))
        assertTrue(window.due(1500, home, first, 31))
        assertFalse(window.due(3500, home, first, 31))
        assertTrue(window.due(3501, home, first, 32))
        assertFalse(window.due(9000, home, first, 100))
        assertFalse(window.due(9100, map, first, 1))
        assertFalse(window.current(home, first))
        assertTrue(window.due(10600, map, first, 7))
        assertFalse(window.due(10800, map, second, 7))
        assertFalse(window.current(map, first))
        assertTrue(window.due(12300, map, second, 8))
        assertTrue(window.due(14300, map, second, 9))
        assertFalse(window.due(74299, map, second, 10))
        assertTrue(window.due(74300, map, second, 11))
        window.clear()
        assertFalse(window.current(map, second))
    }
}
