package io.github.hypercar.carui

import org.junit.Assert.*
import org.junit.Test

class LockedRepairTest {
    private val check = LockedFrameCheck()
    private val home = Any()

    @Test fun fullscreenRepairRechecksBothVirtualDisplaysWhenThePageLockIsReleased() {
        val on = mutableSetOf(7, 9)
        fun ready() = LockedFrameCheck.displaysReady(7, true, 9, on::contains)
        assertTrue(ready())
        assertFalse(check.due(0, 1, home, 0, 0))
        for (i in 1L..3) {
            assertTrue(check.due(i * 500, 1, home, i, i * 500))
            assertEquals(i == 3L, check.observe(i * 500, home, true))
        }
        on.remove(9)
        assertNull(check.claim(1_600, home, ::ready))
        on.add(9)
        assertNull(check.claim(1_700, home, ::ready))
        on.remove(7)
        assertFalse(ready())
    }

    @Test fun homeRepairDoesNotDependOnTheMapAndNeverProbesThePhone() {
        val checked = mutableListOf<Int>()
        fun ready(map: Boolean, id: Int?) = LockedFrameCheck.displaysReady(7, map, id) {
            checked.add(it)
            it == 7
        }
        assertTrue(ready(false, 9))
        assertEquals(listOf(7), checked)
        assertFalse(ready(true, null))
        assertFalse(ready(true, 0))
        assertFalse(ready(true, -1))
        assertFalse(LockedFrameCheck.displaysReady(0, false, null) { error("phone display") })
        assertTrue(checked.all { it == 7 })
    }

    private fun firstRepair(): (Long, Long) -> Unit {
        assertFalse(check.due(0, 1, home, 0, 0))
        for (i in 1L..3) {
            assertTrue(check.due(i * 500, 1, home, i, i * 500))
            assertEquals(i == 3L, check.observe(i * 500, home, true))
        }
        return checkNotNull(check.claim(1_800, home) { true })
    }

    @Test fun queuedDrawFromBeforeDispatchCannotVerifyRecovery() {
        firstRepair().invoke(1_900, 4)
        assertFalse(check.due(4_000, 1, home, 100, 1_700))
        assertTrue(check.due(4_500, 1, home, 101, 4_300))
    }

    @Test fun expiredSampleCannotClaimRecoveryAfterWaitingForThePageLock() {
        assertFalse(check.due(0, 1, home, 0, 0))
        for (i in 1L..3) {
            assertTrue(check.due(i * 500, 1, home, i, i * 500))
            assertEquals(i == 3L, check.observe(i * 500, home, true))
        }
        assertNull(check.claim(3_001, home) { true })
    }

    @Test fun onlyRepeatFailureOnSameOutputCanReconnectTheHomeSurface() {
        val dispatched = firstRepair()
        assertFalse(check.verifying)
        dispatched(2_000, 70)
        assertFalse(check.due(4_000, 1, home, 70, 3_900))
        assertFalse(check.due(4_500, 1, home, 90, 1_999))
        assertTrue(check.verifying)
        for (i in 1L..3) {
            val now = 8_500 + 500 * i
            assertTrue(check.due(now, 1, home, 200 + i, now - 50))
            assertEquals(i == 3L, check.observe(now, home, true))
        }
        assertTrue(check.reconnectHome)
        checkNotNull(check.claim(10_100, home) { true }).invoke(10_200, 250)
        assertTrue(check.due(12_200, 1, home, 300, 12_100))
        assertFalse(check.observe(12_200, home, false))
        assertFalse(check.verifying)
        assertFalse(check.reconnectHome)
    }

    @Test fun newPageOrRecoveredPictureDoesNotInheritEscalation() {
        for (switchOutput in listOf(false, true)) {
            val frames = LockedFrameCheck()
            val next = if (switchOutput) Any() else home
            assertFalse(frames.due(0, 2, home, 0, 0))
            for (i in 1L..3) {
                assertTrue(frames.due(i * 500, 2, home, i, i * 500))
                frames.observe(i * 500, home, true)
            }
            assertFalse(frames.reconnectHome)
            checkNotNull(frames.claim(1_501, home) { true }).invoke(1_600, 5)
            if (frames.due(4_000, 2, next, 100, 3_800)) frames.observe(4_000, next, false)
            assertFalse(frames.verifying)
            for (i in 1L..3) {
                val now = 9_000 + i * 500
                assertTrue(frames.due(now, 2, next, 100 + i, now))
                assertEquals(i == 3L, frames.observe(now, next, true))
            }
            assertFalse(frames.reconnectHome)
        }
    }

    @Test fun rejectedRedrawCannotEscalateOrBypassCooldownAndBudget() {
        val delayed = firstRepair()
        for (i in 1L..3) {
            val now = 3_500 + i * 500
            assertTrue(check.due(now, 1, home, 10 + i, now))
            assertFalse(check.observe(now, home, true))
        }
        delayed(5_100, 14)
        for (i in 1L..3) {
            val now = 8_500 + i * 500
            assertTrue(check.due(now, 1, home, 20 + i, now))
            assertEquals(i == 3L, check.observe(now, home, true))
        }
        assertFalse(check.verifying)
        assertFalse(check.reconnectHome)
        assertNotNull(check.claim(10_100, home) { true })
        for (i in 1L..3) {
            val now = 18_500 + i * 500
            assertTrue(check.due(now, 1, home, 30 + i, now))
            assertFalse(check.observe(now, home, true))
        }
    }

    @Test fun oldDispatchAfterClearCannotVerifyAnIdenticalOutput() {
        val old = firstRepair()
        check.resetEvidence()
        assertFalse(check.due(2_000, 1, home, 4, 2_000))
        old(2_100, 50)
        assertTrue(check.due(2_500, 1, home, 5, 2_500))
        assertFalse(check.verifying)
    }

    @Test fun replacementStreamOrSurfaceRejectsLateThirdSampleWithSameEncoder() {
        val old = LockedFrameCheck.Stream(3, 0, Any())
        assertTrue(old.matches(3, 0, old.surface))
        for (replacement in listOf(old.copy(generation = 4), old.copy(rebuilds = 1), old.copy(surface = Any()))) {
            assertFalse(old.matches(replacement.generation, replacement.rebuilds, replacement.surface))
            val samples = LockedFrameCheck()
            assertFalse(samples.due(0, 1, old, 0, 0))
            for (i in 1L..2) {
                assertTrue(samples.due(i * 500, 1, old, i, i * 500))
                assertFalse(samples.observe(i * 500, old, true))
            }
            assertTrue(samples.due(1_500, 1, old, 3, 1_500))
            assertFalse(samples.due(1_600, 1, replacement, 4, 1_600))
            assertFalse(samples.observe(1_700, old, true))
            assertTrue(samples.due(2_100, 1, replacement, 5, 2_100))
            assertFalse(samples.observe(2_100, replacement, true))
        }
    }
}
