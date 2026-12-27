package io.github.hypercar.core

import io.github.hypercar.carui.DisplayRect
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class ClusterPixelProbeTest {
    private val layout = ClusterMapLayout(DisplayRect(0, 0, 1920, 900), DisplayRect(514, 192, 612, 526))
    private val probe = ClusterPixelProbe()

    @Test fun positioningStripDoesNotRestrictDiagnosticsToAnEmptyBottomMargin() {
        val map = ClusterMapLayout(DisplayRect(416, 120, 1088, 480), DisplayRect(950, 584, 8, 16))
        assertNull(probe.begin(0, map))
        val first = checkNotNull(probe.begin(1_000, map))
        assertEquals(240, first.y)
        assertEquals(1088, first.width)
    }

    private fun sample(at: Long, source: Int = 0, output: Int? = 0, row: Int = source): String {
        val sample = checkNotNull(probe.begin(at, layout))
        repeat(48) { sample.source.add(0, 0, source) }
        repeat(8) { sample.sourceRow.add(0, 0, row) }
        if (output != null) {
            val rgba = ByteBuffer.allocate(sample.width * 4)
            for (x in 0 until sample.width) rgba.put(x * 4 + 3, 255.toByte())
            rgba.put(sample.width * 4 - 2, output.toByte())
            sample.finishRead(rgba, 500)
            assertNull(sample.composed)
        } else sample.finishRead(null, 500)
        return checkNotNull(probe.record(sample))
    }

    @Test fun avoidsFirstIdrAndRotatesThroughUnobscuredRowsInsideView() {
        for (geometry in listOf(layout, ClusterMapLayout(DisplayRect(30, 50, 600, 400), DisplayRect(30, 50, 600, 400)))) {
            val probe = ClusterPixelProbe()
            assertNull(probe.begin(0, geometry))
            assertNull(probe.begin(999, geometry))
            val rows = listOf(1_000L, 6_000L, 11_000L).map { at ->
                val sample = checkNotNull(probe.begin(at, geometry))
                assertNull(probe.begin(at + 4_999, geometry))
                assertEquals(geometry.view.x, sample.x)
                assertEquals(geometry.view.width, sample.width)
                assertTrue(sample.y in geometry.view.y until geometry.view.bottom)
                assertTrue(sample.y > geometry.compassY + geometry.compassRadius)
                assertTrue(sample.y < geometry.bannerTop || sample.y > geometry.bannerBottom)
                sample.y
            }
            assertEquals(3, rows.distinct().size)
        }
    }

    @Test fun stationaryNightMapWithEvenOneFaintBluePixelIsNotSolidBlack() {
        assertNull(probe.begin(0, layout))
        repeat(8) {
            val log = sample(1_000L + it * 5_000, source = 1, output = 1)
            assertTrue(log.contains("peak=1,dark=48/48") && log.contains("peak=1,dark=1920/1920"))
            assertTrue(log.contains("black_run=0 black_hint=none"))
        }
    }

    @Test fun separatesSourceAndEncoderInputAndNeverReusesFailedReadback() {
        assertNull(probe.begin(0, layout))
        assertTrue(sample(1_000).endsWith("black_hint=none"))
        assertTrue(sample(6_000).endsWith("black_hint=none"))
        assertTrue(sample(11_000, source = 45).endsWith("black_hint=none"))
        sample(16_000, source = 45)
        assertTrue(sample(21_000, source = 45).endsWith("black_hint=composed_rows"))
        val failed = sample(26_000, output = null)
        assertTrue(failed.contains("composed=[unknown]") && failed.endsWith("black_hint=none"))
        assertNull(probe.begin(55_999, layout))
        assertTrue(sample(56_000).endsWith("black_hint=none"))
    }

    @Test fun sparseNightMapOrRoundingToBlackDoesNotImplicateEitherStage() {
        assertNull(probe.begin(0, layout))
        repeat(4) { assertTrue(sample(1_000L + it * 5_000, output = 1).endsWith("black_hint=none")) }
        repeat(4) { assertTrue(sample(21_000L + it * 5_000, source = 80, row = 0).endsWith("black_hint=none")) }
        repeat(4) { assertTrue(sample(41_000L + it * 5_000, source = 1).endsWith("black_hint=none")) }
    }

    @Test fun rebindReconnectAndSlowReadInvalidatePendingSamplesButKeepReadBudget() {
        assertNull(probe.begin(0, layout))
        val old = checkNotNull(probe.begin(1_000, layout))
        old.finishRead(ByteBuffer.allocate(old.width * 4), 8_000)
        probe.reset()
        assertNull(probe.begin(2_000, layout))
        assertNull(probe.begin(30_999, layout))
        val fresh = checkNotNull(probe.begin(31_000, layout))
        assertNull(probe.record(old))
        assertNull(ClusterPixelProbe().record(fresh))
        assertNotNull(probe.record(fresh))
        assertNull(probe.record(fresh))
        assertNotNull(probe.begin(36_000, layout))
    }

    @Test fun clearSwitchAndCaptureGapsBreakTheBlackRun() {
        assertNull(probe.begin(0, layout))
        sample(1_000)
        sample(6_000)
        assertTrue(sample(11_000).endsWith("black_hint=both"))
        assertTrue(sample(21_000).endsWith("black_hint=none"))
        sample(26_000)
        probe.reset()
        assertNull(probe.begin(27_000, layout))
        assertNull(probe.begin(28_000, layout))
        assertTrue(sample(31_000).contains("black_run=1 black_hint=none"))
    }

    private fun gpuRow(at: Long, raw: Int, output: Int): String {
        val frame = checkNotNull(probe.begin(at, layout, gpu = true))
        fun row(peak: Int) = ByteBuffer.allocate(frame.width * 4).also { it.put(0, peak.toByte()) }
        frame.finishSource(row(raw), 800)
        frame.finishRead(row(output), 600)
        return checkNotNull(probe.record(frame))
    }

    @Test fun gpuAvoidsFirstAndRequestedIdrsAndSeparatesTheTwoStages() {
        assertNull(probe.begin(0, layout, gpu = true))
        assertNull(probe.begin(249, layout, gpu = true))
        assertNull(probe.begin(500, layout, gpu = true, sync = true))
        val live = gpuRow(600, 185, 135)
        assertTrue(live.contains("source_row=[meanY=0,peak=185"))
        assertTrue(live.contains("composed=[meanY=0,peak=135"))
        assertTrue(live.contains("read_us=1400"))
        assertNull(probe.begin(5_599, layout, gpu = true))
        repeat(3) { assertTrue(gpuRow(5_600L + it * 5_000, 1, 0).endsWith("black_hint=none")) }
        repeat(2) { assertTrue(gpuRow(20_600L + it * 5_000, 90, 0).endsWith("black_hint=none")) }
        assertTrue(gpuRow(30_600, 90, 0).endsWith("black_hint=composed_rows"))
        repeat(2) { assertTrue(gpuRow(35_600L + it * 5_000, 0, 0).endsWith("black_hint=none")) }
        assertTrue(gpuRow(45_600, 0, 0).endsWith("black_hint=both_rows"))
    }

    @Test fun gpuRetiredFrameAndSlowReadsDoNotLeakIntoTheNextView() {
        assertNull(probe.begin(0, layout, gpu = true))
        val retired = checkNotNull(probe.begin(250, layout, gpu = true))
        retired.finishSource(ByteBuffer.allocate(retired.width * 4), 7_500)
        retired.finishRead(ByteBuffer.allocate(retired.width * 4), 500)
        probe.reset()
        assertNull(probe.begin(1_000, layout, gpu = true))
        assertNull(probe.begin(30_249, layout, gpu = true))
        val next = checkNotNull(probe.begin(30_250, layout, gpu = true))
        retired.finishSource(null, 30_000)
        assertNull(probe.record(retired))
        next.finishSource(null, 100)
        assertTrue(checkNotNull(probe.record(next)).contains("source_row=[unknown] composed=[unknown]"))
        assertNull(probe.begin(60_249, layout, gpu = true))
        assertTrue(gpuRow(60_250, 0, 0).contains("black_run=1 black_hint=none"))
    }
}
