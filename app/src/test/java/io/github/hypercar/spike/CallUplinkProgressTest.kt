package io.github.hypercar.spike

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallUplinkProgressTest {
    @Test fun samsungMonoZeroWritesBackOffAndStopBeforeAnotherEligibilityCheck() {
        var time = 0L
        val budget = SamsungMonoWriteBudget { time }
        budget.beginFrame()
        for (wait in listOf(5L, 10L, 20L, 20L, 20L, 20L, 5L)) {
            assertFalse(budget.expired())
            assertEquals(wait, budget.afterWrite(0))
            time += wait
        }
        assertTrue(budget.expired())
        assertNull(budget.afterWrite(0))
    }

    @Test fun finalMonoWriteReturningAtTheDeadlineCannotAdmitTheNextReceipt() {
        var time = 300L
        val budget = SamsungMonoWriteBudget { time }
        budget.beginFrame()
        assertEquals(5L, budget.afterWrite(0))
        time += 99
        assertEquals(0L, budget.afterWrite(2))
        assertFalse(budget.expired())
        time++ // The last non-blocking platform call returned one millisecond later.
        assertNull(budget.afterWrite(318))
        assertTrue(budget.expired())
    }

    @Test fun samsungMonoPartialProgressKeepsDeadlineAndNextFrameGetsItsOwnBudget() {
        var time = 500L
        val budget = SamsungMonoWriteBudget { time }
        budget.beginFrame()
        time += 300L // No zero write yet.
        assertFalse(budget.expired())
        assertEquals(5L, budget.afterWrite(0))
        time += 99L // Partial progress or a slow route query.
        assertFalse(budget.expired())
        assertEquals(1L, budget.afterWrite(0))
        time++
        assertTrue(budget.expired())
        budget.beginFrame()
        assertFalse(budget.expired())
        assertEquals(5L, budget.afterWrite(0))
        time += 101L
        assertTrue(budget.expired())
        assertFalse(SamsungMonoWriteBudget { time }.expired())
    }

    @Test fun monoCountsOnlyAcceptedBytesAndExcludesRemainingPrimeFromPlayback() {
        var head = 960
        var reads = 0
        val lines = mutableListOf<String>()
        val progress = CallUplinkProgress(2, initialHead = 320, primedFrames = 1_932,
            readHead = { reads++; head }, log = { lines += it })
        progress.record(0, 0)
        progress.record(128, 10)
        assertTrue(lines.single().contains("event=first_write written_bytes=128 written_frames=64"))
        assertTrue(lines.single().contains("zero_writes=1 playback_head_frames=960 data_delta_frames=0"))
        progress.record(512, 11)
        repeat(49) { progress.record(640, 30L + it * 20L) }
        progress.idle(1_009)
        assertEquals(1, reads)
        head = 1_932 + 15_200
        progress.idle(1_010)
        assertTrue(lines.last().contains("written_bytes=32000 written_frames=16000 delta_bytes=31872"))
        assertTrue(lines.last().contains("window_ms=1000 "))
        assertTrue(lines.last().endsWith("data_delta_frames=15200"))
        progress.idle(11_009)
        assertEquals(2, reads)
        progress.idle(11_010)
        assertTrue(lines.last().startsWith("event=no_write "))
        assertTrue(lines.last().endsWith("data_delta_frames=0"))
        assertEquals(3, reads)
    }

    @Test fun blockedMusicTrackStillReportsTheFirstSuccessfulStereoWriteImmediately() {
        val lines = mutableListOf<String>()
        val progress = CallUplinkProgress(4, initialHead = -5,
            readHead = { if (lines.isEmpty()) -5 else 3 }, log = { lines += it })
        repeat(201) { progress.record(0, it * 5L) }
        assertTrue(lines.single().startsWith("event=write_blocked "))
        assertTrue(lines.single().contains("zero_writes=201 "))
        progress.record(32, 1_005)
        assertTrue(lines.last().contains("event=first_write written_bytes=32 written_frames=8"))
        assertTrue(lines.last().endsWith("data_delta_frames=8"))
        progress.record(32, 2_005)
        assertTrue(lines.last().contains("delta_bytes=32 window_ms=1000 "))
        assertTrue(lines.last().endsWith("data_delta_frames=0"))
    }

    @Test fun unreadablePositionIsUnknownAndNeitherDiagnosticCallbackCanStopTheWriter() {
        val lines = mutableListOf<String>()
        var reads = 0
        val progress = CallUplinkProgress(2, initialHead = 0, readHead = {
            if (++reads == 1) error("closed")
            160
        }, log = {
            lines += it
            if (lines.size == 1) error("retired")
        })
        progress.record(320, 0)
        assertTrue(lines.single().endsWith("playback_head_frames=unknown data_delta_frames=unknown"))
        progress.record(320, 1_000)
        assertTrue(lines.last().contains("delta_bytes=320 "))
        assertTrue(lines.last().endsWith("playback_head_frames=160 data_delta_frames=unknown"))
    }
}
