package io.github.hypercar.spike

import android.view.MotionEvent
import org.junit.Assert.*
import org.junit.Test

class ShellMapTouchStateTest {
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
}
