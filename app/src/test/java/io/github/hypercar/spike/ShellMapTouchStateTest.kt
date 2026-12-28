package io.github.hypercar.spike

import android.view.MotionEvent
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class ShellMapTouchStateTest {
    @Test fun sampledUpRemainsBusyThroughSubmissionAndCannotBeReplayedAfterLostReply() {
        val state = ShellMapTouchState<Any>()
        val old = Any()
        val next = Any()
        val surface = Any()
        assertTrue(state.dispatch(old, 1, MotionEvent.ACTION_DOWN, { true }, surface) { true })
        var calls = 0
        val failure = runCatching {
            state.dispatch(old, 1, MotionEvent.ACTION_UP, { true }, surface, finish = true) {
                assertTrue(state.busy)
                val competing = FutureTask<Boolean> {
                    state.dispatch(next, 2, MotionEvent.ACTION_DOWN, { true }, surface) { error("overtook UP") }
                }
                Thread(competing).start()
                assertFalse(competing.get(2, TimeUnit.SECONDS))
                calls++
                error("reply lost")
            }
        }
        assertEquals("reply lost", failure.exceptionOrNull()?.message)
        assertFalse(state.busy)
        assertTrue(state.dispatch(next, 2, MotionEvent.ACTION_DOWN, { true }, surface) { true })
        assertFalse(state.dispatch(old, 1, MotionEvent.ACTION_UP, { true }, surface, finish = true) { calls++; true })
        assertTrue(state.busy)
        assertFalse(state.dispatch(next, 2, MotionEvent.ACTION_UP, { false }, surface, finish = true) { calls++; true })
        assertEquals(1, calls)
        assertFalse(state.busy)
    }

    @Test fun mapTouchAndFocusRefuseThePhoneAnotherPanelAndMissingIsolation() {
        assertFalse(mapTouchTarget(0, 0, "hypercar-map-amap"))
        assertFalse(mapTouchTarget(8, 0, "hypercar-map-amap"))
        assertFalse(mapTouchTarget(8, 8, "hypercar-media-card"))
        assertTrue(mapTouchTarget(8, 8, "hypercar-map-baidu"))
        val trusted = 1 shl 7
        val ownFocus = 1 shl 11
        assertFalse(mapFocusDisplay(0, 0, trusted or ownFocus))
        assertFalse(mapFocusDisplay(8, 9, trusted or ownFocus))
        assertFalse(mapFocusDisplay(8, 8, trusted))
        assertFalse(mapFocusDisplay(8, 8, ownFocus))
        assertTrue(mapFocusDisplay(8, 8, trusted or ownFocus))
    }

    @Test fun noRetryEvenWhenDownResultIsUncertainAndNoFocusRepairMidGesture() {
        val state = ShellMapTouchState<Any>()
        val first = Any()
        val second = Any()
        var attempts = 0
        fun down(owner: Any) = state.dispatch(owner, 9, MotionEvent.ACTION_DOWN, { true }) {
            attempts++
            owner === second
        }
        assertFalse(down(first))
        assertFalse(down(first))
        assertFalse(state.busy)
        assertTrue(down(second))
        assertTrue(state.busy)
        assertFalse(down(second))
        assertTrue(state.dispatch(second, 9, MotionEvent.ACTION_UP, { true }) { true })
        assertFalse(state.busy)
        assertFalse(down(second))
        assertFalse(state.dispatch(second, 9, MotionEvent.ACTION_UP, { true }) { error("duplicate UP") })
        assertEquals(2, attempts)
    }

    @Test fun oldQueuedUpCannotEndTheReplacementGesture() {
        val state = ShellMapTouchState<Any>()
        val old = Any()
        val replacement = Any()
        val sent = mutableListOf<Int>()
        fun send(owner: Any, action: Int, current: Boolean) =
            state.dispatch(owner, 10L, action, { current }) { sent += action; true }

        assertTrue(send(old, MotionEvent.ACTION_DOWN, true))
        assertFalse(send(old, MotionEvent.ACTION_UP, false))
        assertTrue(send(old, MotionEvent.ACTION_CANCEL, false))
        assertTrue(send(replacement, MotionEvent.ACTION_DOWN, true))
        assertFalse(send(old, MotionEvent.ACTION_DOWN, true))
        assertFalse(send(old, MotionEvent.ACTION_CANCEL, false))
        assertFalse(send(old, MotionEvent.ACTION_UP, true))
        assertTrue(send(replacement, MotionEvent.ACTION_UP, true))
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL,
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), sent)
    }

    @Test fun uncertainUpAllowsOnlyOneCancelAndDoesNotBlockTheNextGesture() {
        val state = ShellMapTouchState<Any>()
        val first = Any()
        assertTrue(state.dispatch(first, 1, MotionEvent.ACTION_DOWN, { true }) { true })
        assertFalse(state.dispatch(first, 1, MotionEvent.ACTION_UP, { true }) { false })
        assertFalse(state.dispatch(first, 1, MotionEvent.ACTION_UP, { true }) { error("second UP") })
        val failed = runCatching {
            state.dispatch(first, 1, MotionEvent.ACTION_CANCEL, { false }) { error("lost result") }
        }
        assertTrue(failed.isFailure)
        assertFalse(state.busy)
        assertFalse(state.dispatch(first, 1, MotionEvent.ACTION_CANCEL, { true }) { error("second CANCEL") })
        assertTrue(state.dispatch(Any(), 1, MotionEvent.ACTION_DOWN, { true }) { true })
    }

    @Test fun failedDownDoesNotAuthorizeQueuedMoveOrUp() {
        val state = ShellMapTouchState<Any>()
        val owner = Any()
        assertFalse(state.dispatch(owner, 5L, MotionEvent.ACTION_DOWN, { true }) { false })
        assertFalse(state.dispatch(owner, 5L, MotionEvent.ACTION_MOVE, { true }) { error("unexpected move") })
        assertFalse(state.dispatch(owner, 5L, MotionEvent.ACTION_UP, { true }) { error("unexpected up") })
    }

    @Test fun android14HomeCannotBeConfusedWithAnAppOrMapEvenIfAllThreeAreOn() {
        for (media in listOf(true, false)) {
            assertFalse(projectionTouchTarget(494, 494, "hypercar-d1", media))
            assertFalse(projectionTouchTarget(496, 0, "hypercar-media-card", media))
            assertFalse(projectionTouchTarget(0, 0, "hypercar-map-amap", media))
            assertEquals(media, projectionTouchTarget(496, 496, "hypercar-media-card", media))
            assertEquals(!media, projectionTouchTarget(495, 495, "hypercar-map-amap", media))
        }
        assertTrue(mapFocusDisplay(495, 495, 0xb88))
        assertFalse(mapFocusDisplay(495, 495, 0x188))
        assertEquals(2, projectionTouchMode(MotionEvent.ACTION_UP, true))
        assertEquals(1, projectionTouchMode(MotionEvent.ACTION_UP, false))
        assertEquals(1, projectionTouchMode(MotionEvent.ACTION_DOWN, true))
        assertEquals(0, projectionTouchMode(MotionEvent.ACTION_MOVE, true))
    }

    @Test fun changingSurfaceRetiresOldUpAndCancelOnTheSameDisplay() {
        for (edge in listOf(MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_MOVE)) {
            val state = ShellMapTouchState<Any>()
            val old = Any()
            val fresh = Any()
            val replacement = Any()
            assertTrue(state.dispatch(old, 10, MotionEvent.ACTION_DOWN, { true }, Any()) { true })
            assertFalse(state.dispatch(old, 10, edge, { true }, replacement) { error("stale event") })
            assertFalse(state.busy)
            assertTrue(state.dispatch(fresh, 10, MotionEvent.ACTION_DOWN, { true }, replacement) { true })
            assertFalse(state.dispatch(old, 10, MotionEvent.ACTION_CANCEL, { true }, replacement) { error("old cancel") })
            assertTrue(state.dispatch(fresh, 10, MotionEvent.ACTION_UP, { true }, replacement) { true })
            assertFalse(state.dispatch(fresh, 10, MotionEvent.ACTION_UP, { true }, replacement) { error("double up") })
        }
    }
}
