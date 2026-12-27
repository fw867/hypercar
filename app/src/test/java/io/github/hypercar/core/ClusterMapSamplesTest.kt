package io.github.hypercar.core

import org.junit.Assert.*
import org.junit.Test

class ClusterMapSamplesTest {
    @Test fun canvasFallbackIsAllowedOnlyBeforeTheGpuSubmitsToTheEncoder() {
        val samples = ClusterMapSamples()
        var fallback = 0
        val canvas = { fallback++; byteArrayOf(7) }
        assertArrayEquals(byteArrayOf(7), samples.gpuOrCanvas({ null }, canvas))
        assertArrayEquals(byteArrayOf(7), samples.gpuOrCanvas({
            samples.begin(1_000)
            samples.clear() // EGL rejected the draw before submission.
            null
        }, canvas))
        assertNull(samples.gpuOrCanvas({
            samples.begin(20_000)
            samples.await(0) // Encoding timed out after submission.
        }, canvas))
        assertNull(samples.gpuOrCanvas({
            samples.begin(40_000)
            samples.offer(byteArrayOf(1), 40_000)
            assertNotNull(samples.await(0))
            null // Navigation changed while waiting.
        }, canvas))
        assertEquals(2, fallback)
        assertArrayEquals(byteArrayOf(7), samples.gpuOrCanvas({ null }, canvas))
    }

    @Test fun lateAndDuplicateCallbacksCannotReplaceRecoveryImmediatelyAfterClear() {
        val samples = ClusterMapSamples()
        samples.begin(1_000_000)
        samples.offer(byteArrayOf(1), 30_000)
        assertArrayEquals(byteArrayOf(1), samples.await(5))
        samples.begin(2_000_000)
        assertNull(samples.await(0))

        // The clear and recovery draws can run back to back, inside the codec's 1 ms tolerance.
        samples.begin(3_000_000)
        samples.offer(byteArrayOf(0), 2_030_000)
        assertArrayEquals(byteArrayOf(0), samples.await(5))
        samples.begin(3_000_900)
        samples.offer(byteArrayOf(2), 1_030_000)
        samples.offer(byteArrayOf(0), 2_030_000)
        samples.offer(byteArrayOf(3), 2_030_900)
        assertArrayEquals(byteArrayOf(3), samples.await(5))
        assertEquals(2L, samples.discarded)
    }

    @Test fun aBurstOfLateCallbacksCannotCrowdOutTheCurrentIdrOrTheFollowingFrame() {
        val samples = ClusterMapSamples()
        samples.begin(1_000_000)
        samples.offer(byteArrayOf(1), 30_000)
        assertArrayEquals(byteArrayOf(1), samples.await(5))
        for (frame in 2L..4L) {
            samples.begin(frame * 1_000_000)
            assertNull(samples.await(0))
        }
        samples.begin(5_000_000)
        for (frame in 2L..4L) samples.offer(byteArrayOf(2), frame * 1_000_000 - 970_000)
        samples.offer(byteArrayOf(5), 4_030_000)
        samples.offer(byteArrayOf(3), 2_030_000)
        assertArrayEquals(byteArrayOf(5), samples.await(5))
        samples.begin(6_000_000)
        samples.offer(byteArrayOf(6), 5_030_000)
        assertArrayEquals(byteArrayOf(6), samples.await(5))
    }

    @Test fun lateFirstCallbackCannotCalibrateTheClockAgainstANewerDraw() {
        val samples = ClusterMapSamples()
        samples.begin(10_000)
        assertNull(samples.await(0))
        samples.begin(900_000)
        samples.offer(byteArrayOf(1), 10_000)
        samples.offer(byteArrayOf(2), 900_000)
        assertArrayEquals(byteArrayOf(2), samples.await(5))
    }

    @Test fun canceledDrawAndDuplicateCallbackNeverLeakIntoTheNextDraw() {
        val samples = ClusterMapSamples()
        samples.begin(10_000)
        samples.clear()
        samples.begin(40_000)
        samples.offer(byteArrayOf(1), 10_000)
        samples.offer(byteArrayOf(2), 40_000)
        samples.offer(byteArrayOf(3), 40_000)
        assertArrayEquals(byteArrayOf(2), samples.await(5))
        samples.begin(60_000)
        assertNull(samples.await(0))
    }
}
