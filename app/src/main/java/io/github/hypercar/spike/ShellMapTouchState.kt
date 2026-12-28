package io.github.hypercar.spike

import android.view.MotionEvent

internal fun mapTouchTarget(id: Int, actual: Int, name: String) =
    actual == id && lockedProjectionTarget(id, name, map = true)

/** Display flags actually granted, not VirtualDisplay creation flags. */
internal fun mapFocusDisplay(id: Int, actual: Int, flags: Int): Boolean {
    val required = (1 shl 7) or (1 shl 11) // Display.FLAG_TRUSTED | FLAG_OWN_FOCUS
    return id > 0 && actual == id && flags and required == required
}

/** One Android pointer stream per map display. Called with the display lock held. */
internal class ShellMapTouchState<T : Any> {
    private var owner: T? = null
    private var downAt: Long = 0
    // A delayed DOWN can arrive after another gesture has already started. Do not retain
    // remote admissions (and their app-side views) once all callers have released them.
    private val consumed = java.util.WeakHashMap<T, Unit>()
    private var upAttempted = false
    val busy get() = owner != null

    fun dispatch(gesture: T, downTime: Long, action: Int, current: () -> Boolean, send: () -> Boolean): Boolean {
        if (action == MotionEvent.ACTION_DOWN) {
            if (consumed.put(gesture, Unit) != null || !sendIfMapCardLayoutCurrent(current, send)) return false
            owner = gesture
            downAt = downTime
            upAttempted = false
            return true
        }
        if (owner != gesture || downAt != downTime) return false
        // Only this stream can cancel itself. Consume BEFORE the RPC, even if its result is lost.
        if (action == MotionEvent.ACTION_CANCEL) {
            owner = null
            return send()
        }
        if (upAttempted) return false
        if (action == MotionEvent.ACTION_UP) upAttempted = true
        val sent = sendIfMapCardLayoutCurrent(current, send)
        if (upAttempted && sent) owner = null
        return sent
    }
}
