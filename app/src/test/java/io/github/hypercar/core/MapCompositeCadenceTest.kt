package io.github.hypercar.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MapCompositeCadenceTest {
    @Test fun delayedListenerCannotReplaceTheOnlyFrameWaitingForTheNextDraw() {
        val source = ClusterSourceFrame()
        var latest = 0L
        fun notifyFrame(callback: Long): Boolean {
            if (!source.acceptsCallback(callback, latest)) return false
            latest = callback
            return true
        }
        assertTrue(notifyFrame(0L))
        val a = source.beginAttachment(100L)
        assertTrue(notifyFrame(a))
        val b = source.beginAttachment(200L)
        // A previously scheduled main draw may still run before B arrives.
        assertTrue(notifyFrame(a))
        assertTrue(notifyFrame(b))
        assertFalse(notifyFrame(a))
        source.latched(210L, 215L, latest)
        assertTrue(source.ready)
        assertFalse(notifyFrame(a))
        assertTrue(notifyFrame(b))
        val c = source.beginAttachment(300L)
        assertFalse(notifyFrame(a))
        assertTrue(notifyFrame(c))
        assertFalse(notifyFrame(b))
        source.latched(310L, 315L, latest)
        assertTrue(source.ready)
        source.retire(320L, requireTimestamp = true)
        assertFalse(notifyFrame(a))
        assertTrue(notifyFrame(c))
        source.latched(51_000_000L, 51_000_010L, latest)
        assertTrue(source.ready)
    }

    @Test fun queuedPredictedBufferCannotBeReusedAsTheOnlyFrameOfTheNewAttachment() {
        val source = ClusterSourceFrame()
        val start = 1_000_000_000L
        val queued = start + 42_000_000L
        val old = source.beginAttachment(start - 50_000_000L)
        val current = source.beginAttachment(start, queued)
        source.latched(queued, start + 1, old)
        source.confirmPending(queued, start + 85_000_000L, current)
        assertFalse(source.ready)
        // An earlier PTS than the old prediction is valid with a new buffer and listener.
        source.latched(start + 16_000_000L, start + 86_000_000L, current)
        assertTrue(source.ready)
    }

    @Test fun onlyFrameDuringAMapHandoffCanStayStaticWithoutReopeningTheOldCard() {
        val source = ClusterSourceFrame()
        var previous = 0L
        repeat(12) { index ->
            val start = 1_000_000_000L + 30_000_000L * index
            val current = source.beginAttachment(start)
            assertFalse(source.ready)
            // The previous listener may have been queued with a predicted timestamp.
            source.latched(start + 20_000_000L, start + 1L, previous)
            assertFalse(source.ready)
            source.latched(start - 1L, start + 2L, current)
            assertFalse(source.ready)
            val only = start + 16_000_000L
            source.latched(only, start + 5_000_000L, current)
            assertTrue(source.ready)
            // No second latch. A late duplicate cannot withdraw a confirmed image.
            source.confirmPending(only, start + 25_000_000L, previous)
            assertTrue(source.readySince(Long.MIN_VALUE))
            previous = current
        }
    }

    @Test fun aPendingDrawCanOnlyBeConfirmedByTheCurrentListenerForTheSameBuffer() {
        val source = ClusterSourceFrame()
        val start = 1_000_000_000L
        val old = source.beginAttachment(start - 100)
        val current = source.beginAttachment(start)
        val only = start + 10_000_000L
        source.latched(only, start - 1, old)
        source.confirmPending(only, start + 1, old)
        source.confirmPending(only + 1, start + 2, current)
        assertFalse(source.ready)
        source.confirmPending(only, start + 3, current)
        assertTrue(source.ready)

        val next = source.beginAttachment(start + 4)
        source.latched(only, start + 5, next) // pre-existing predicted buffer
        assertFalse(source.ready)
        val future = start + 100_000_000L
        source.latched(future, start + 6, next)
        source.confirmPending(future, future + 1, next)
        assertFalse(source.ready)
        source.latched(future + 10, future + 20, current)
        val replacement = source.beginAttachment(future + 21)
        source.confirmPending(future + 10, future + 22, replacement)
        assertFalse(source.ready)
        source.latched(future + 30, future + 40, replacement)
        assertTrue(source.ready)
    }

    @Test fun aReusedMapBridgeRejectsFramesCapturedDuringTheLayoutSwitch() {
        val source = ClusterSourceFrame()
        val attached = 1_000_000_000L
        source.latched(100L, 105L)
        source.retire(attached, requireTimestamp = true)
        assertFalse(source.ready)
        source.latched(attached + 50_000_000L, attached + 80_000_000L)
        assertFalse(source.ready)
        val restored = attached + 100_000_000L
        source.retire(restored, requireTimestamp = true)
        source.latched(attached + 90_000_000L, restored + 1)
        assertFalse(source.ready)
        source.latched(restored + 60_000_000L, restored + 62_000_000L)
        assertTrue(source.ready)
        source.latched(attached + 90_000_000L, restored + 100_000_000L)
        assertFalse(source.ready)
    }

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
