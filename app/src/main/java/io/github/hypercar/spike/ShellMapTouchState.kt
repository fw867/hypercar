package io.github.hypercar.spike

import android.view.MotionEvent

/** One Android pointer stream per map display. Called with the display lock held. */
internal class ShellMapTouchState<T : Any> {
    private var owner: T? = null
    private var downAt: Long = 0

    fun dispatch(gesture: T, downTime: Long, action: Int, current: () -> Boolean, send: () -> Boolean): Boolean {
        if (action != MotionEvent.ACTION_DOWN && (owner != gesture || downAt != downTime)) return false
        // A retired gesture can cancel its own stream, even after the app withdrew admission.
        val sent = if (action == MotionEvent.ACTION_CANCEL) send() else sendIfMapCardLayoutCurrent(current, send)
        when (action) {
            MotionEvent.ACTION_DOWN -> if (sent) {
                owner = gesture
                downAt = downTime
            }
            MotionEvent.ACTION_UP -> if (sent) owner = null
            MotionEvent.ACTION_CANCEL -> owner = null
        }
        return sent
    }
}
