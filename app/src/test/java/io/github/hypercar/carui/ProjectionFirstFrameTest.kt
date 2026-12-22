package io.github.hypercar.carui

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectionFirstFrameTest {
    @Test fun lockAndUnlockBetweenTwoOnSamplesRestartsFirstFrameGrace() {
        val rebind = MapCardSurfaceRebind(10)
        rebind.observePower(100, true, 3)
        rebind.observePower(2_010, true, 5)
        assertFalse(rebind.claim(2_010, null))
        rebind.observePower(4_009, true, 5)
        assertFalse(rebind.claim(4_009, null))
        assertTrue(rebind.isDue(4_010, null))
        assertFalse(rebind.claim(4_010, 4_010))
        assertFalse(rebind.awaitingFrame(4_010))
    }

    @Test fun retainedCardWaitsForActualPowerAndFreshDrawingBeforeDetaching() {
        val rebind = MapCardSurfaceRebind(0)
        rebind.observePower(1_900, false)
        assertFalse(rebind.claim(12_000, null))
        rebind.observePower(12_000, true)
        rebind.observePower(13_000, true)
        assertFalse(rebind.claim(13_999, null))
        assertTrue(rebind.isDue(14_000, null))
        rebind.observePower(14_000, false)
        assertFalse(rebind.claim(14_000, null))
        rebind.observePower(14_100, true)
        assertFalse(rebind.claim(16_100, 14_200))
        assertTrue(rebind.claim(16_100, null))
        assertFalse(rebind.claim(20_000, null))
    }

    @Test fun retainedCardCanRebindOnlyOnceAfterItsFirstFrameDeadline() {
        val rebind = MapCardSurfaceRebind(attachedAtMs = 300)
        assertFalse(rebind.claim(2_299, null))
        assertTrue(rebind.claim(2_300, null))
        assertFalse(rebind.claim(3_000, null))
    }

    @Test fun frameArrivingWhileRebindWaitsForTheCurrentOutputCancelsIt() {
        val rebind = MapCardSurfaceRebind(attachedAtMs = 300)
        assertTrue(rebind.isDue(2_300, 299))
        assertFalse(rebind.claim(2_301, 2_301))
        assertFalse(rebind.isDue(3_000, 2_301))
    }

    @Test fun attachedSurfaceWithoutANewFrameStillNeedsRecovery() = runTest {
        assertFalse(awaitRetainedCardFrame(isCurrent = { true }, frameAtMs = { 499 }, attachedAtMs = 500))
    }

    @Test fun retainedCardWaitAcceptsAFreshFrameOnlyFromTheCurrentAttachment() = runTest {
        for (replaceCard in listOf(false, true)) {
            var current = true
            var lastFrameAt = 499L
            launch {
                delay(100)
                current = !replaceCard
                lastFrameAt = 600
            }
            assertEquals(!replaceCard, awaitRetainedCardFrame(
                isCurrent = { current }, frameAtMs = { lastFrameAt }, attachedAtMs = 500))
        }
    }

    @Test fun retryCanBeDismissedOnceByALateFrameFromItsOwnOutput() {
        val output = Any()
        val retry = RetainedCardRetry(output, frameFromMs = 1_000)
        assertFalse(retry.claimLateFrame(output, 999))
        assertFalse(retry.claimLateFrame(Any(), 2_007))
        assertFalse(retry.claimLateFrame(null, 2_007))
        assertTrue(retry.claimLateFrame(output, 2_007))
        // A tap racing the queued dismissal still sees the accepted frame before it launches anything.
        assertTrue(retry.matches(output, 2_007))
        assertFalse(retry.claimLateFrame(output, 2_008))
        assertFalse(RetainedCardRetry<Any>(null, 1_000).claimLateFrame(null, 2_007))
    }

    @Test fun slowSurfaceAttachStillAllowsTwoSecondsAndKeepsFramesDrawnDuringLayout() {
        val waiting = MapCardSurfaceRebind(routeStartedAtMs = 100, attachedAtMs = 2_500)
        assertFalse(waiting.isDue(4_499, null))
        assertTrue(waiting.isDue(4_500, null))
        assertFalse(waiting.isDue(4_500, 1_800))
    }

    @Test fun disconnectDuringDetachRestoresOnlyTheSameSurfaceAndSkipsOldSessionWork() = runTest {
        for (replacement in listOf(false, true)) {
            val original = Any()
            var current = original
            var restores = 0
            var published = false
            val job = launch {
                restoreDetachedMapCard({ current === original }) { restores++; true }
                published = true
            }
            delay(60)
            if (replacement) current = Any()
            job.cancelAndJoin()
            assertEquals(if (replacement) 0 else 1, restores)
            assertFalse(published)
        }
    }

    @Test fun failedAttachRetriesOnlyTheCurrentSurfaceAndReportsExhaustion() {
        for (retired in listOf(false, true)) {
            var calls = 0
            val result = restoreMapCardSurface(current = { !retired || calls == 0 }) {
                calls++
                false
            }
            assertEquals(if (retired) 1 else 2, calls)
            assertEquals(if (retired) MapCardSurfaceRestore.RETIRED else MapCardSurfaceRestore.FAILED, result)
        }
        var calls = 0
        assertEquals(MapCardSurfaceRestore.ATTACHED, restoreMapCardSurface(current = { true }) { ++calls == 2 })
        assertEquals(2, calls)
    }

    @Test fun deferredAttachLeavesTheReconnectTraceForTheUnlockedLayout() {
        val trace = Any()
        val routes = MapCardFirstFrameTrace<Any>()
        routes.reset(trace)
        assertEquals(trace, routes.forAttach(deferred = true))
        assertTrue(routes.attached(trace, deferred = true))
        assertNull(routes.forAttach(deferred = true))
        assertEquals(trace, routes.forAttach(deferred = false))
        assertTrue(routes.attached(trace, deferred = false))
        assertNull(routes.forAttach(deferred = false))

        val newTrace = Any()
        routes.reset(newTrace)
        assertFalse(routes.attached(trace, deferred = false))
        assertEquals(newTrace, routes.forAttach(deferred = false))
    }

    @Test fun deferredCardKeepsACallbackThatArrivesBeforeAttachReturns() {
        val deferred = MapCardFirstFrameEvidence(100)
        assertNull(deferred.frame(115))
        assertNull(deferred.timeout(2_200))
        assertEquals(MapCardFirstFrameEvidence.Observation(7, 115, "frame"), deferred.attached(7))
        val unlocked = MapCardFirstFrameEvidence(125)
        assertNull(unlocked.attached(7))
        assertNull(deferred.frame(130))
        assertEquals(MapCardFirstFrameEvidence.Observation(7, 131, "frame"), unlocked.frame(131))
    }

    @Test fun attachedCardReportsTimeoutAndThenOneLateFrame() {
        val card = MapCardFirstFrameEvidence(300)
        assertNull(card.attached(8))
        assertNull(card.timeout(2_299))
        assertEquals(MapCardFirstFrameEvidence.Observation(8, null, "frame_timeout"), card.timeout(2_300))
        assertNull(card.timeout(2_350))
        assertEquals(MapCardFirstFrameEvidence.Observation(8, 2_400, "late_frame"), card.frame(2_400))
        assertNull(card.frame(2_450))
    }
    @Test fun aDrawWithoutEncodedVideoTimesOutSoTheCallerCanKeepItsOldSource() = runTest {
        assertFalse(awaitProjectionFirstFrame(current = { true }, drawn = { true }, encoded = { false }))
    }

    @Test fun aSlowFirstFrameIsAcceptedAfterBothDrawingAndEncoding() = runTest {
        var drawn = false
        var encoded = false
        launch {
            delay(600)
            drawn = true
            delay(200)
            encoded = true
        }
        assertTrue(awaitProjectionFirstFrame(current = { true }, drawn = { drawn }, encoded = { encoded }))
    }

    @Test fun aFrameFromAWithdrawnPageRequestCannotSwitchTheStream() = runTest {
        var current = true
        var encoded = false
        launch {
            delay(100)
            current = false
            encoded = true
        }
        assertFalse(awaitProjectionFirstFrame(current = { current }, drawn = { true }, encoded = { encoded }))
    }
}
