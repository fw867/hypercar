package io.github.hypercar.spike

import io.github.hypercar.core.MapProjectionStatistics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoOutputStatisticsTest {
    @Test fun returningToParkedHomeStartsANewFrameRateAndBitrateWindow() {
        val stats = VideoOutputStatistics()
        stats.start(0L, active = true)
        assertEquals(1.0, checkNotNull(stats.record(1_000_000_000L, 1_000)).fps, 0.0)
        stats.setActive(1_000_000_000L, active = false)
        assertNull(stats.record(5_000_000_000L, 5_000))

        stats.setActive(11_000_000_000L, active = true)
        assertNull(stats.record(11_040_000_000L, 1_000))
        val resumed = checkNotNull(stats.record(12_000_000_000L, 2_000))
        assertEquals(2.0, resumed.fps, 0.0)
        assertEquals(24.0, resumed.kbps, 0.0)
        assertEquals(2_000_000_000L, stats.total(12_000_000_000L).elapsedNs)
        assertEquals(3L, stats.frames)
    }

    @Test fun fullscreenWarmupDoesNotEnterTheFirstLiveWindow() {
        val stats = VideoOutputStatistics()
        stats.start(20_000_000_000L, active = false)
        assertNull(stats.record(22_000_000_000L, 500))
        stats.setActive(23_000_000_000L, active = true)
        assertNull(stats.record(23_010_000_000L, 1_000))
        stats.setActive(23_500_000_000L, active = true)
        val live = checkNotNull(stats.record(24_000_000_000L, 1_000))
        assertEquals(2.0, live.fps, 0.0)
        assertEquals(2_000L, live.bytes)
    }

    @Test fun resumeAndEngineReuseRejectQueuedOldPresentationTimestamps() {
        val stats = VideoOutputStatistics()
        stats.start(0L, active = true)
        stats.record(2_000_000L, 4096)
        stats.setActive(3_000_000L, active = false)
        assertFalse(stats.acceptsPresentation(3_000L))
        stats.setActive(100_000_010L, active = true)
        assertFalse(stats.acceptsPresentation(100_000L))
        assertTrue(stats.acceptsPresentation(100_001L))

        stats.start(500_000_000L, active = true)
        assertFalse(stats.acceptsPresentation(499_999L))
        assertTrue(stats.acceptsPresentation(500_000L))
        assertEquals(VideoOutputStatistics.Period(1_000_000L, 0L, 0L), stats.total(501_000_000L))
    }

    @Test fun codecRepeatsCountForOutputWithoutCountingAsAnEglSubmission() {
        val start = 1_000_000_500L
        val projection = MapProjectionStatistics { start }
        val run = projection.start(engineToken = 1)
        val output = VideoOutputStatistics().apply { start(start, active = true) }
        assertEquals(run, projection.runForFrame(start))
        projection.submissionStarted(run, start)
        val initialPtsUs = start / 1_000
        val initial = projection.encodedFrame(run, initialPtsUs)
        assertTrue(initial)
        assertTrue(output.acceptsPresentation(initialPtsUs, initial))
        assertNull(output.record(start + 1_000L, 1_000))

        val repeatPtsUs = initialPtsUs + 100_000L
        val repeat = projection.encodedFrame(run, repeatPtsUs)
        assertFalse(repeat)
        assertTrue(output.acceptsPresentation(repeatPtsUs, repeat))
        val period = checkNotNull(output.record(start + 1_000_000_000L, 250))
        assertEquals(2L, period.frames)
        assertEquals(1_250L, period.bytes)
        val window = checkNotNull(projection.sample(run, start, start + MapProjectionStatistics.WINDOW_NS))
        assertEquals(1L, window.encodedFrames)
        assertFalse(output.acceptsPresentation(initialPtsUs - 1L, matchingProjectionSubmission = false))
    }
}
