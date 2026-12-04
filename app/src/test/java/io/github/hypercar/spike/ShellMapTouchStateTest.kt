package io.github.hypercar.spike

import android.view.MotionEvent
import org.junit.Assert.*
import org.junit.Test

class ShellMapTouchStateTest {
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
        assertFalse(send(old, MotionEvent.ACTION_CANCEL, false))
        assertFalse(send(old, MotionEvent.ACTION_UP, true))
        assertTrue(send(replacement, MotionEvent.ACTION_UP, true))
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL,
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), sent)
    }

    @Test fun failedDownDoesNotAuthorizeQueuedMoveOrUp() {
        val state = ShellMapTouchState<Any>()
        val owner = Any()
        assertFalse(state.dispatch(owner, 5L, MotionEvent.ACTION_DOWN, { true }) { false })
        assertFalse(state.dispatch(owner, 5L, MotionEvent.ACTION_MOVE, { true }) { error("unexpected move") })
        assertFalse(state.dispatch(owner, 5L, MotionEvent.ACTION_UP, { true }) { error("unexpected up") })
    }
}
