package io.github.hypercar.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MapCompositeCadenceTest {
    @Test fun baiduReplanHidesPreviousTextureWithoutStoppingTheMainProjection() {
        val source = ClusterSourceFrame()
        val start = 1_000_000_000L
        val replan = start + 500_000_000L
        source.retire(start, requireTimestamp = true)
        source.latched(replan - 10, replan + 10)
        assertTrue(source.ready)
        assertFalse(source.readySince(replan))
        source.latched(replan + 50_000_000L, replan + 70_000_000L)
        assertFalse(source.readySince(replan))
        source.latched(replan + 60_000_000L, replan + 90_000_000L)
        assertTrue(source.readySince(replan))
        source.latched(replan - 20, replan + 120_000_000L)
        assertFalse(source.readySince(replan))
        assertTrue(source.readySince(Long.MIN_VALUE))
    }

    @Test fun baiduAttachmentRequiresFreshMonotonicPixelsEvenIfOldCallbacksArriveLate() {
        val source = ClusterSourceFrame()
        repeat(8) { cycle ->
            val before = 1_000_000_000L * (cycle + 1)
            source.retire(before)
            source.latched(before + 10, before + 20) // old frame during the attachment RPC
            assertTrue(source.ready)
            val attached = before + 100
            source.retire(attached, requireTimestamp = true)
            assertFalse(source.ready)
            source.latched(0, attached + 1)
            assertFalse(source.ready)
            source.latched(attached + 50_000_000L, attached + 100_000_000L)
            assertFalse(source.ready)
            source.latched(attached + 100_000_000L, attached + 1)
            assertFalse(source.ready)
            source.latched(attached + 100_000_000L, attached + 90_000_000L)
            assertTrue(source.ready)
            source.latched(attached + 100_000_000L, attached + 500_000_000L)
            assertTrue(source.ready)
            source.latched(attached - 1, attached + 600_000_000L)
            assertFalse(source.ready)
        }
        source.retire(9_000_000_000L)
        source.latched(0, 9_000_000_001L)
        assertTrue(source.ready)
    }

    @Test fun unseenDelayedBufferCannotBecomeFreshByAgingPastTheClockTolerance() {
        val source = ClusterSourceFrame()
        source.latched(1_990_000_000L, 1_995_000_000L)
        source.retire(3_000_000_000L)
        source.latched(2_000_000_000L, 3_010_000_000L)
        assertFalse(source.ready)
        source.latched(3_000_000_000L, 4_010_000_000L)
        assertFalse(source.ready)
        source.latched(3_010_000_000L, 4_020_000_000L)
        assertTrue(source.ready)
    }

    @Test fun phoneFallbackRequiresFreshPixelsEvenIfAnAutoCallbackWasQueued() {
        val source = ClusterSourceFrame()
        assertTrue(source.ready)
        source.retire(200)
        source.latched(220, 190) // predicted presentation of the old display
        assertFalse(source.ready)
        source.latched(190, 210) // callback delivered after fallback
        assertFalse(source.ready)
        source.latched(201, 220)
        assertTrue(source.ready)
        source.retire(250)
        source.latched(0, 250)
        assertFalse(source.ready)
        source.latched(0, 251)
        assertTrue(source.ready)
    }

    @Test fun returningToAnOldCardCannotReuseItsTextureOrAnOldPendingCallback() {
        val source = ClusterSourceFrame()
        source.latched(100, 110)
        source.retire(2_000_000_000L)
        source.latched(100, 2_000_000_010L) // a previous card, idle for more than one second
        assertFalse(source.ready)
        source.latched(2_000_000_030L, 2_000_000_040L)
        assertTrue(source.ready)
        source.retire(3_000_000_000L)
        source.latched(3_000_000_020L, 2_999_999_999L)
        assertFalse(source.ready)
        source.latched(3_000_000_021L, 3_000_000_022L)
        assertTrue(source.ready)
    }

    @Test fun rapidReattachmentDoesNotLetAnOldCallbackConsumeTheOnlyFreshBuffer() {
        val source = ClusterSourceFrame()
        source.latched(100, 105)
        repeat(10) { cycle ->
            val switch = 1000L * (cycle + 1)
            source.retire(switch - 100)
            source.retire(switch)
            // A deferred draw was scheduled before reattachment. The latest buffer
            // already belongs to the new producer and has its own callback.
            source.latched(switch + 10, switch - 1)
            assertFalse(source.ready)
            source.latched(switch + 10, switch + 12)
            assertTrue(source.ready)
        }
    }

    @Test fun firstFrameRunsImmediatelyAndPacingUsesTheEncoderRate() {
        val thirty = MapCompositeCadence(30)
        val sixty = MapCompositeCadence(60)
        assertEquals(0L, thirty.waitNs(100))
        thirty.presented(100)
        sixty.presented(100)
        assertEquals(33_333_334L, thirty.waitNs(100))
        assertEquals(16_666_667L, sixty.waitNs(100))
        assertEquals(0L, thirty.waitNs(33_333_434))
    }

    @Test fun deliveryJitterKeepsTheRegularCadenceAndSkipsMissedSlots() {
        val cadence = MapCompositeCadence(25)
        cadence.presented(0)
        cadence.presented(41_000_000)
        assertEquals(39_000_000L, cadence.waitNs(41_000_000))
        cadence.presented(125_000_000)
        assertEquals(40_000_000L, cadence.waitNs(125_000_000))
    }

    @Test fun interactiveFrameStartsANewIntervalInsteadOfFollowingWithABurst() {
        val cadence = MapCompositeCadence(25)
        cadence.presented(0)
        cadence.presented(36_000_000, immediate = true)
        assertEquals(36_000_000L, cadence.waitNs(40_000_000))
        assertEquals(0L, cadence.waitNs(76_000_000))
    }

    @Test fun queuedPreTouchBufferDoesNotConsumeTheInteractiveFrame() {
        val priority = MapTouchFramePriority()
        priority.request(2_000_000_000L)
        assertTrue(priority.isPending(2_003_000_000L, 2_004_000_000L))
        priority.onPresented(1_995_000_000L, 2_003_000_000L, 2_004_000_000L)
        assertTrue(priority.isPending(2_012_000_000L, 2_013_000_000L))
        priority.onPresented(2_010_000_000L, 2_012_000_000L, 2_013_000_000L)
        assertFalse(priority.isPending(2_020_000_000L, 2_021_000_000L))
    }

    @Test fun releaseSupersedesAnEarlierRequestAndUntimedFramesUseArrival() {
        val priority = MapTouchFramePriority()
        priority.request(2_000_000_000L)
        priority.request(2_040_000_000L)
        priority.request(2_020_000_000L)
        assertFalse(priority.isPending(2_039_000_000L, 2_041_000_000L))
        priority.onPresented(0L, 2_039_000_000L, 2_041_000_000L)
        assertTrue(priority.isPending(2_045_000_000L, 2_046_000_000L))
        priority.onPresented(0L, 2_045_000_000L, 2_046_000_000L)
        assertFalse(priority.isPending(2_050_000_000L, 2_051_000_000L))
    }

    @Test fun idleAndRetiredProjectionDoNotCarryPriorTouchPriority() {
        val priority = MapTouchFramePriority()
        priority.request(2_000_000_000L)
        assertFalse(priority.isPending(2_500_000_000L, 2_501_000_000L))
        priority.request(2_550_000_000L)
        priority.clear()
        assertFalse(priority.isPending(2_560_000_000L, 2_561_000_000L))
    }
}
