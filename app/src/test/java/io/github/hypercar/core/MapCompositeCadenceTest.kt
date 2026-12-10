package io.github.hypercar.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MapCompositeCadenceTest {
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
