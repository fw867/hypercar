package io.github.hypercar.core

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MapProjectionStatisticsTest {
    @Test fun queuedRefreshRechecksUnlockPageAndSameTokenRebindBeforeDrawing() = runBlocking {
        val stats = MapProjectionStatistics { 100L }
        val run = stats.start(7)
        val pages = io.github.hypercar.carui.CarTouchPage().apply { showMap(true) }
        var interactive = false
        fun enqueue(): () -> Boolean {
            val page = pages.snapshot()
            return { stats.acceptsRefresh(run) { !interactive && pages.snapshot() == page } }
        }
        val unlock = enqueue()
        interactive = true
        assertFalse(unlock())
        interactive = false
        val switch = enqueue()
        pages.showMap(false)
        pages.showMap(true)
        assertFalse(switch())
        val rebind = enqueue()
        assertTrue(rebind())
        val newest = stats.start(7)
        assertFalse(rebind())
        assertNull(stats.runForFrame(101, run))
        assertTrue(stats.acceptsRefresh(newest) { true })
        assertSame(newest, stats.runForFrame(102, newest))
        assertEquals(102L, withTimeout(1_000) { newest.awaitFirstFrame() })
    }

    @Test fun sourceArrivalCompositionAndEncoderSubmissionAreMeasuredSeparately() {
        val stats = MapProjectionStatistics { 1_000_000_000L }
        val run = stats.start(engineToken = 10)
        stats.runForFrame(1_000_000_000L)
        repeat(150) { stats.sourceFrame(1_001_000_000L + it * 33_000_000L) }
        stats.submissionStarted(run, 1_010_000_000L)
        stats.submitted(run, 1_010_000_000L, 1_012_000_000L, 1_015_000_000L)
        stats.submissionStarted(run, 1_060_000_000L)
        stats.submitted(run, 1_060_000_000L, 1_064_000_000L, 1_073_000_000L)
        stats.encodedFrame(run, presentationTimeUs = 1_010_000L)

        val sample = checkNotNull(stats.sample(run, 1_000_000_000L, 6_000_000_000L))
        assertEquals(30L, sample.fps(sample.sourceFrames))
        assertEquals(2L, sample.compositeFrames)
        assertEquals(1L, sample.encodedFrames)
        assertEquals(MapProjectionStatistics.Timing(3_000L, 4_000L), sample.compositeUs)
        assertEquals(MapProjectionStatistics.Timing(6_000L, 9_000L), sample.encoderSubmitUs)
    }

    @Test fun aSlowSwapCrossingAPeriodicReportStaysWithTheSameProjection() {
        val stats = MapProjectionStatistics { 1_000_000_000L }
        val run = stats.start(engineToken = 10)
        stats.runForFrame(1_000_000_000L)
        stats.submissionStarted(run, 5_990_000_000L)
        val first = checkNotNull(stats.sample(run, 1_000_000_000L, 6_000_000_000L))
        assertNull(first.encoderSubmitUs)
        stats.submitted(run, 5_990_000_000L, 5_992_000_000L, 6_020_000_000L)
        val second = checkNotNull(stats.sample(run, 6_000_000_000L, 11_000_000_000L))
        assertEquals(MapProjectionStatistics.Timing(28_000L, 28_000L), second.encoderSubmitUs)

        stats.stop()
        assertNull(stats.sample(run, 11_000_000_000L, 16_000_000_000L))
    }

    @Test fun reconnectDuringSwapCountsFirstNewOutputEvenBeforeItsSwapReturns() {
        // Run with the same token as well as a replacement token. Old callbacks may
        // be dequeued after the switch and see the replacement token on entry.
        for (newEngine in listOf(10L, 11L)) {
            var now = 1_000_000_000L
            val stats = MapProjectionStatistics { now }
            val old = stats.start(engineToken = 10)
            val oldDraw = 2_000_000_200L
            assertSame(old, stats.runForFrame(oldDraw))
            stats.submissionStarted(old, oldDraw)

            now = 2_000_000_500L // Same MediaCodec timestamp tick as the old draw.
            val next = stats.start(newEngine)
            assertNull(stats.runForFrame(oldDraw))
            stats.sourceFrame(oldDraw)
            assertFalse(stats.encodedFrame(next, oldDraw / 1_000))
            stats.submitted(old, oldDraw, 2_000_000_400L, 2_500_000_000L)
            assertNull(stats.sample(old, oldDraw, 2_500_001_000L))
            assertNull(stats.sample(next, 2_500_001_000L, 7_500_001_000L))

            val firstDraw = 2_500_001_100L
            stats.sourceFrame(firstDraw)
            assertSame(next, stats.runForFrame(firstDraw))
            stats.submissionStarted(next, firstDraw)
            assertFalse(stats.encodedFrame(next, oldDraw / 1_000))
            assertFalse(stats.encodedFrame(old, firstDraw / 1_000))
            assertTrue(stats.encodedFrame(next, firstDraw / 1_000))
            stats.submitted(next, firstDraw, firstDraw + 2_000L, firstDraw + 5_000L)

            val sample = checkNotNull(stats.sample(next, firstDraw, firstDraw + MapProjectionStatistics.WINDOW_NS))
            assertEquals(firstDraw, sample.startedAtNs)
            assertEquals(1L, sample.sourceFrames)
            assertEquals(1L, sample.compositeFrames)
            assertEquals(1L, sample.encodedFrames)
            assertEquals(MapProjectionStatistics.Timing(3L, 3L), sample.encoderSubmitUs)
        }
    }

    @Test fun consecutiveReconnectsRetireOldWorkAndKeepTheEntireFirstWindow() = runBlocking {
        var now = 1_000_000_000L
        val stats = MapProjectionStatistics { now }
        val first = stats.start(engineToken = 10)
        val firstDraw = 2_000_001_000L
        assertSame(first, stats.runForFrame(firstDraw, first))
        stats.submissionStarted(first, firstDraw)

        now = 2_000_100_000L
        val middle = stats.start(engineToken = 11)
        stats.submitted(first, firstDraw, firstDraw + 1_000, now + 200_000)
        val middleDraw = 2_001_000_000L
        assertSame(middle, stats.runForFrame(middleDraw, middle))
        stats.submissionStarted(middle, middleDraw)

        now = 2_002_000_000L
        val newest = stats.start(engineToken = 10)
        val firstNewDraw = 8_100_300_000L
        assertNull(stats.runForFrame(firstNewDraw - 2_000, first))
        assertNull(stats.runForFrame(firstNewDraw - 1_000, middle))
        assertNull(stats.sample(newest, firstNewDraw, firstNewDraw + MapProjectionStatistics.WINDOW_NS))
        stats.submitted(middle, middleDraw, middleDraw + 1_000, firstNewDraw - 100)

        stats.sourceFrame(firstNewDraw)
        assertEquals(firstNewDraw, withTimeout(1_000) { newest.awaitFirstFrame() })
        assertSame(newest, stats.runForFrame(firstNewDraw, newest))
        stats.submissionStarted(newest, firstNewDraw)
        assertFalse(stats.encodedFrame(newest, firstDraw / 1_000))
        assertFalse(stats.encodedFrame(newest, middleDraw / 1_000))
        assertFalse(stats.encodedFrame(newest, firstNewDraw / 1_000 + 100_000))
        assertTrue(stats.encodedFrame(newest, firstNewDraw / 1_000))
        assertFalse(stats.encodedFrame(newest, firstNewDraw / 1_000))
        stats.submitted(newest, firstNewDraw, firstNewDraw + 3_000, firstNewDraw + 10_000)

        val firstDeadline = firstNewDraw + MapProjectionStatistics.WINDOW_NS
        assertNull(stats.sample(first, firstDraw, firstDeadline))
        assertNull(stats.sample(middle, middleDraw, firstDeadline))
        assertNull(stats.sample(newest, firstNewDraw, firstDeadline - 1))
        val sample = checkNotNull(stats.sample(newest, firstNewDraw, firstDeadline))
        assertEquals(firstNewDraw, sample.startedAtNs)
        assertEquals(MapProjectionStatistics.WINDOW_NS, sample.elapsedNs)
        assertEquals(1L, sample.sourceFrames)
        assertEquals(1L, sample.compositeFrames)
        assertEquals(1L, sample.encodedFrames)
        assertEquals(MapProjectionStatistics.Timing(3L, 3L), sample.compositeUs)
        assertEquals(MapProjectionStatistics.Timing(7L, 7L), sample.encoderSubmitUs)
        assertNull(stats.sample(newest, firstNewDraw, firstDeadline))
    }

    @Test fun reconnectAtDeadlineAllowsOnlyTheWinningReportAndKeepsTheNextFirstFrame() {
        for (timerFirst in listOf(false, true)) {
            var now = 1_000_000_000L
            val stats = MapProjectionStatistics { now }
            val old = stats.start(engineToken = 10)
            val oldStart = now
            stats.sourceFrame(oldStart)
            stats.submissionStarted(old, oldStart)
            now = oldStart + MapProjectionStatistics.WINDOW_NS
            if (timerFirst) assertEquals(1L, stats.sample(old, oldStart, now)?.sourceFrames)

            val final = stats.finish(old)
            if (timerFirst) assertNull(final) else assertEquals(1L, final?.sourceFrames)
            assertNull(stats.finish(old))
            val new = stats.start(engineToken = 10)
            val newStart = now
            stats.sourceFrame(newStart)
            stats.submissionStarted(new, newStart)
            assertFalse(stats.encodedFrame(new, oldStart / 1_000))
            assertTrue(stats.encodedFrame(new, newStart / 1_000))
            assertNull(stats.sample(old, oldStart, now))

            val newDeadline = now + MapProjectionStatistics.WINDOW_NS
            assertNull(stats.sample(old, newStart, newDeadline))
            val report = checkNotNull(stats.sample(new, newStart, newDeadline))
            assertEquals(1L, report.sourceFrames)
            assertEquals(1L, report.encodedFrames)
            assertNull(stats.sample(new, newStart, newDeadline))
            assertNull(stats.sample(new, newStart, newDeadline + MapProjectionStatistics.WINDOW_NS))
            assertEquals(0L, stats.sample(new, newDeadline, newDeadline + MapProjectionStatistics.WINDOW_NS)?.encodedFrames)
        }
    }

    @Test fun firstPushedFrameCanBeCountedExactlyOnceInTheNextPeriod() {
        val start = 1_000_000_000L
        val stats = MapProjectionStatistics { start }
        val run = stats.start(engineToken = 10)
        stats.runForFrame(start)
        stats.submissionStarted(run, start)
        val firstDeadline = start + MapProjectionStatistics.WINDOW_NS
        assertEquals(0L, stats.sample(run, start, firstDeadline)?.encodedFrames)

        assertTrue(stats.encodedFrame(run, start / 1_000))
        assertFalse(stats.encodedFrame(run, start / 1_000))
        val second = checkNotNull(stats.sample(run, firstDeadline, firstDeadline + MapProjectionStatistics.WINDOW_NS))
        assertEquals(1L, second.encodedFrames)
    }

    @Test fun callbackBetweenSettlementAndReconnectIsReportedOnceForTheOldSession() {
        var now = 1_000_000_000L
        val stats = MapProjectionStatistics { now }
        val start = now
        val old = stats.start(engineToken = 10)
        stats.runForFrame(start)
        stats.submissionStarted(old, start)

        now = start + MapProjectionStatistics.WINDOW_NS
        assertEquals(0L, stats.sample(old, start, now)?.encodedFrames)
        assertTrue(stats.encodedFrame(old, start / 1_000))
        assertFalse(stats.encodedFrame(old, start / 1_000))
        val final = checkNotNull(stats.finish(old))
        assertEquals(now, final.startedAtNs)
        assertEquals(0L, final.elapsedNs)
        assertEquals(1L, final.encodedFrames)
        assertNull(stats.finish(old))

        val next = stats.start(engineToken = 10)
        stats.runForFrame(now)
        stats.submissionStarted(next, now)
        assertFalse(stats.encodedFrame(next, start / 1_000))
        assertTrue(stats.encodedFrame(next, now / 1_000))
        assertNull(stats.finish(old))
        val nextDeadline = now + MapProjectionStatistics.WINDOW_NS
        assertNull(stats.sample(old, now, nextDeadline))
        assertEquals(1L, stats.sample(next, now, nextDeadline)?.encodedFrames)
    }

    @Test fun retirementKeepsTheFiveSecondRequirementForTheFirstReport() {
        var now = 1_000_000_000L
        val stats = MapProjectionStatistics { now }
        val old = stats.start(engineToken = 10)
        stats.sourceFrame(now)
        now += MapProjectionStatistics.WINDOW_NS - 1
        assertNull(stats.finish(old))
        assertNull(stats.currentRun)
    }

    @Test fun completedSubmissionsDoNotEvictTheFirstPendingFrameAcrossPeriods() {
        val start = 1_000_000_000L
        val stats = MapProjectionStatistics { start }
        val run = stats.start(engineToken = 10)
        stats.runForFrame(start)
        stats.submissionStarted(run, start)

        var windowStart = start
        repeat(4) {
            repeat(300) { index ->
                val pts = windowStart + (index + 1L) * 16_000_000L
                stats.submissionStarted(run, pts)
                assertTrue(stats.encodedFrame(run, pts / 1_000))
            }
            val deadline = windowStart + MapProjectionStatistics.WINDOW_NS
            assertEquals(300L, stats.sample(run, windowStart, deadline)?.encodedFrames)
            windowStart = deadline
        }

        assertTrue(stats.encodedFrame(run, start / 1_000))
        assertFalse(stats.encodedFrame(run, start / 1_000))
        assertEquals(1L, stats.sample(run, windowStart, windowStart + MapProjectionStatistics.WINDOW_NS)?.encodedFrames)
    }

    @Test fun repeatedRetirementAndOldCallbackCannotConsumeTheReplacementFirstPts() {
        var now = 1_000_000_000L
        val stats = MapProjectionStatistics { now }
        val old = stats.start(engineToken = 10)
        stats.sourceFrame(now)
        now += MapProjectionStatistics.WINDOW_NS
        stats.submissionStarted(old, now)
        assertEquals(1L, checkNotNull(stats.finish(old)).sourceFrames)
        assertNull(stats.finish(old))
        assertFalse(stats.encodedFrame(old, now / 1_000))

        // Both the engine and the quantized PTS can coincide at the handoff.
        now += 100
        val next = stats.start(engineToken = 10)
        stats.sourceFrame(now)
        stats.submissionStarted(next, now)
        stats.submissionStarted(next, now + 100)
        assertNull(stats.finish(old))
        assertFalse(stats.encodedFrame(old, now / 1_000))
        assertTrue(stats.encodedFrame(next, now / 1_000))
        assertFalse(stats.encodedFrame(next, now / 1_000))
        assertEquals(1L, checkNotNull(stats.sample(next, now, now + MapProjectionStatistics.WINDOW_NS)).encodedFrames)
    }
}
