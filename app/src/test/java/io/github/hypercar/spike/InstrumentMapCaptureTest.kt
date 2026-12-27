package io.github.hypercar.spike

import org.junit.Assert.*
import org.junit.Test

class InstrumentMapCaptureTest {
    @Test fun shellChecksBothOffsetsAndReproducesTheExactVerticalCrop() {
        fun capture(left: Int, top: Int) = InstrumentMapCapture.plan(1280, 960, 1920, 900, true,
            topForHeight = { top }, leftForWidth = { left })
        assertNull(capture(0, -1))
        assertNull(capture(0, 361))
        assertNull(capture(1, 0))
        assertNull(InstrumentMapCapture.plan(1280, 960, 960, 540, false, topForHeight = { 1 }))
        for (top in listOf(0, 269, 360)) {
            val plan = checkNotNull(capture(0, top))
            assertEquals(top, plan.top)
            assertEquals(1280 * 600 * 4, plan.byteCount)
        }
    }

    @Test fun shellAcceptsOnlyInBoundsCropOriginsWithoutChangingBufferSize() {
        fun capture(left: Int) = InstrumentMapCapture.plan(2736, 800, 1920, 900, true) { left }
        assertNull(capture(-1))
        assertNull(capture(1031))
        val plan = checkNotNull(capture(1030))
        assertEquals(1030, plan.left)
        assertEquals(1706 * 800 * 4, plan.byteCount)
        assertNull(InstrumentMapCapture.plan(2736, 800, 960, 540, false) { 1 })
    }

    @Test fun bmwBackgroundReadsOnlyTheVisibleNativePixelsFromTheMapCard() {
        val plan = checkNotNull(InstrumentMapCapture.plan(1956, 701, 1920, 900, fillBackground = true))
        assertEquals(listOf(230, 0, 1495, 701), listOf(plan.left, plan.top, plan.width, plan.height))
        assertEquals(1f, plan.scale, 0f)
        assertEquals(1495 * 701 * 4, plan.byteCount)
        assertTrue(plan.accepts(1495, 701))
        assertFalse(plan.accepts(1956, 701))
        assertFalse(plan.accepts(1493, 701))
    }

    @Test fun narrowerAuthorizedAreaLimitsCaptureAndCropsVerticallyWhenNeeded() {
        val plan = checkNotNull(InstrumentMapCapture.plan(1600, 1200, 800, 450, fillBackground = true))
        assertEquals(listOf(0, 150, 1600, 900), listOf(plan.left, plan.top, plan.width, plan.height))
        assertEquals(.5f, plan.scale, 0f)
        assertEquals(800 * 450 * 4, plan.byteCount)
        assertTrue(plan.accepts(800, 450))
    }

    @Test fun smallerSourceIsKeptAtNativeResolution() {
        val plan = checkNotNull(InstrumentMapCapture.plan(640, 300, 1920, 900, fillBackground = true))
        assertEquals(listOf(0, 0, 640, 300), listOf(plan.left, plan.top, plan.width, plan.height))
        assertEquals(1f, plan.scale, 0f)
        assertEquals(640 * 300 * 4, plan.byteCount)
    }

    @Test fun ordinaryInstrumentCaptureStillUsesTheFullSourceAndOriginalLimit() {
        val plan = checkNotNull(InstrumentMapCapture.plan(1956, 701, 960, 540, fillBackground = false))
        assertEquals(listOf(0, 0, 1956, 701), listOf(plan.left, plan.top, plan.width, plan.height))
        assertEquals(960 * 540 * 4, plan.byteCount)
        assertTrue(plan.accepts(960, 344))
        assertNull(InstrumentMapCapture.plan(1956, 701, 1920, 900, fillBackground = false))
    }

    @Test fun veryLargeDisplayDeclarationsKeepTheSharedBufferBounded() {
        assertNull(InstrumentMapCapture.plan(0, 701, 1920, 900, fillBackground = true))
        assertNull(InstrumentMapCapture.plan(1956, 701, Int.MAX_VALUE, 900, fillBackground = true))
        val plan = checkNotNull(InstrumentMapCapture.plan(16384, 8192, 16384, 8192, fillBackground = true))
        assertEquals(4096 * 2048 * 4, plan.byteCount)
        assertTrue(plan.accepts(4096, 2048))
    }
}
