package io.github.hypercar.carui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CarUiFrameWatchdogTest {
    @Test fun zeroFrameRedrawsBeforeOneRebuildEvenIfTheReplacementStaysEmpty() {
        val watch = FirstVideoFrameWatchdog()
        val owner = Any()
        fun tick(now: Long, page: Any = owner) = watch.observe(now, page, 0, 0)
        assertEquals(FirstVideoFrameWatchdog.Action.WAIT, tick(0))
        assertEquals(FirstVideoFrameWatchdog.Action.WAIT, tick(4_999))
        assertEquals(FirstVideoFrameWatchdog.Action.REDRAW, tick(5_000))
        watch.dispatched(5_000, owner, true)
        assertFalse(watch.claim(7_999, owner))
        assertEquals(FirstVideoFrameWatchdog.Action.REBUILD, tick(8_000))
        assertFalse(watch.claim(8_000, Any()))
        assertTrue(watch.claim(8_000, owner))
        assertFalse(watch.claim(8_000, owner))
        val replacement = Any()
        for (time in listOf(9_000L, 14_000L, 20_000L, 70_000L))
            assertEquals(FirstVideoFrameWatchdog.Action.WAIT, tick(time, replacement))
    }

    @Test fun firstFrameOrChangedPageOrOfflineCancelsPendingRebuild() {
        val owner = Any()
        for ((next, source, written) in listOf(Triple(null, 0L, 0L), Triple(Any(), 0L, 0L),
                Triple(owner, 1L, 0L), Triple(owner, 0L, 1L))) {
            val watch = FirstVideoFrameWatchdog()
            watch.observe(0, owner, 0, 0)
            assertEquals(FirstVideoFrameWatchdog.Action.REDRAW, watch.observe(8_000, owner, 0, 0))
            watch.dispatched(8_000, owner, true)
            assertEquals(FirstVideoFrameWatchdog.Action.WAIT, watch.observe(11_000, next, source, written))
            assertFalse(watch.claim(11_000, owner))
            assertEquals(FirstVideoFrameWatchdog.Action.WAIT, watch.observe(11_001, owner, 0, 0))
        }
    }

    @Test fun coldStartGraceBeginsWhenMainActuallyDispatchesAndOldPostsCannotAcknowledgeANewProbe() {
        val watch = FirstVideoFrameWatchdog()
        data class Output(val generation: Int)
        val old = Output(1)
        val fresh = old.copy()
        watch.observe(0, old, 0, 0)
        assertEquals(FirstVideoFrameWatchdog.Action.REDRAW, watch.observe(5_000, old, 0, 0))
        assertEquals(FirstVideoFrameWatchdog.Action.WAIT, watch.observe(8_000, old, 0, 0))
        assertFalse(watch.claim(8_000, old))
        watch.observe(8_001, null, 0, 0)
        watch.observe(8_010, fresh, 0, 0)
        assertEquals(FirstVideoFrameWatchdog.Action.REDRAW, watch.observe(13_010, fresh, 0, 0))
        assertFalse(watch.pending(old))
        watch.dispatched(13_011, old, true)
        assertTrue(watch.pending(fresh))
        assertFalse(watch.claim(16_011, fresh))
        watch.dispatched(16_012, fresh, true)
        assertFalse(watch.claim(19_011, fresh))
        assertTrue(watch.claim(19_012, fresh))
    }

    @Test fun powerOrCodecProgressAtTheDeadlineInvalidatesTheOldOutput() {
        data class Output(val on: Boolean, val encoded: Long)
        val before = Output(false, 0)
        for (after in listOf(Output(true, 0), Output(false, 1))) {
            val watch = FirstVideoFrameWatchdog()
            watch.observe(0, before, 0, 0)
            watch.observe(5_000, before, 0, 0)
            watch.dispatched(5_000, before, true)
            assertEquals(FirstVideoFrameWatchdog.Action.WAIT, watch.observe(8_000, after, 0, 0))
            assertFalse(watch.claim(8_000, before))
            assertEquals(FirstVideoFrameWatchdog.Action.WAIT, watch.observe(12_999, after, 0, 0))
        }
    }

    @Test fun establishedStreamGetsFreshGraceAfterPowerReturns() {
        val watch = CarUiFrameWatchdog()
        watch.observe(0, true, 1, 1)
        watch.observe(1_000, true, 2, 2)
        watch.powerChanged(9_000)
        assertFalse(watch.observe(9_000, true, 2, 2))
        assertFalse(watch.observe(16_999, true, 2, 2))
        assertTrue(watch.observe(17_000, true, 2, 2))
    }

    @Test fun staticLockedMapProbesTheExistingTextureBeforeRebuild() {
        val watch = CarUiFrameWatchdog()
        val page = CarTouchPage().apply { showMap(true) }.snapshot()
        var probes = 0
        fun tick(now: Long, frames: Long) = watch.observe(now, true, frames, frames, page) { probes++ }
        assertFalse(tick(0, 0))
        assertFalse(tick(1_000, 1))
        assertFalse(tick(6_000, 1))
        assertFalse(tick(8_999, 1))
        assertEquals(1, probes)
        assertFalse(tick(9_000, 2))
        assertFalse(tick(14_000, 2))
        assertTrue(tick(17_000, 2))
        assertEquals(2, probes)
    }

    @Test fun oldPageProbeCannotExpireAgainstAnotherFullscreen() {
        val watch = CarUiFrameWatchdog()
        val pages = CarTouchPage().apply { showMap(true) }
        var probes = 0
        fun tick(now: Long) = watch.observe(now, true, 1, 1, pages.snapshot()) { probes++ }
        watch.observe(0, true, 0, 0)
        assertFalse(tick(1_000))
        assertFalse(tick(6_000))
        pages.showMap(false)
        pages.showMap(true)
        assertFalse(tick(9_000))
        assertEquals(1, probes)
        assertFalse(tick(14_000))
        assertEquals(2, probes)
        assertFalse(tick(16_999))
        pages.showMap(false)
        assertFalse(watch.observe(17_000, true, 1, 1))
        assertFalse(watch.observe(17_500, true, 2, 2))
    }

    @Test fun failedRestartRetriesTwiceAfterCooldownEvenWhenSourceIsGone() {
        val watch = CarUiFrameWatchdog()
        watch.restartFinished(10_000, rebuilt = false)
        assertFalse(watch.shouldRetry(39_999))
        assertTrue(watch.shouldRetry(40_000))
        watch.restartFinished(41_000, rebuilt = false)
        assertFalse(watch.shouldRetry(70_999))
        assertTrue(watch.shouldRetry(71_000))
        watch.restartFinished(72_000, rebuilt = false)
        assertFalse(watch.shouldRetry(200_000))
        watch.restartFinished(201_000, rebuilt = true)
        assertFalse(watch.shouldRetry(300_000))
    }
    @Test fun requiresLiveProgressBeforeDetectingAnEightSecondStall() {
        val watch = CarUiFrameWatchdog()
        assertFalse(watch.observe(0, true, 50, 50))
        assertFalse(watch.observe(10_000, true, 50, 51))
        assertFalse(watch.observe(20_000, true, 50, 51))
        assertFalse(watch.observe(21_000, true, 60, 60))
        assertFalse(watch.observe(28_999, true, 60, 60))
        assertTrue(watch.observe(29_000, true, 60, 60))
    }

    @Test fun resetsDuringOwnershipOrTcpLossAndIgnoresFramesStillBeingProduced() {
        val watch = CarUiFrameWatchdog()
        watch.observe(0, true, 0, 0)
        watch.observe(1_000, true, 10, 10)
        assertFalse(watch.observe(10_000, true, 11, 10))
        assertFalse(watch.observe(11_000, false, 11, 10))
        assertFalse(watch.observe(30_000, true, 11, 10))
        assertFalse(watch.observe(45_000, true, 11, 10))
        watch.observe(46_000, true, 12, 12)
        assertTrue(watch.observe(54_000, true, 12, 12))
    }

    @Test fun restartRequiresNewFramesAndHonorsCooldownEvenAfterPlaybackResumes() {
        val watch = CarUiFrameWatchdog()
        watch.observe(0, true, 0, 0)
        watch.observe(1_000, true, 10, 10)
        assertTrue(watch.observe(9_000, true, 10, 10))
        watch.restarted(10_000)
        assertFalse(watch.observe(30_000, true, 10, 10))
        watch.observe(31_000, true, 11, 11)
        assertFalse(watch.observe(39_999, true, 11, 11))
        assertTrue(watch.observe(40_000, true, 11, 11))
        watch.restarted(41_000)
        assertFalse(watch.observe(99_000, true, 11, 11))
    }
}
