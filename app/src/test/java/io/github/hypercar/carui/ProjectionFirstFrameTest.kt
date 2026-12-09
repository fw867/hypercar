package io.github.hypercar.carui

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectionFirstFrameTest {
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
