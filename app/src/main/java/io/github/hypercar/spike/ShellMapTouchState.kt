package io.github.hypercar.spike

import android.view.MotionEvent
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

internal fun mapTouchTarget(id: Int, actual: Int, name: String) =
    actual == id && lockedProjectionTarget(id, name, map = true)

internal fun projectionTouchTarget(id: Int, actual: Int, name: String, media: Boolean) =
    if (media) id == actual && projectionPowerTarget(id, name, media = true)
    else mapTouchTarget(id, actual, name)

internal fun projectionTouchMode(action: Int, finish: Boolean) = when {
    action == MotionEvent.ACTION_MOVE -> 0
    action == MotionEvent.ACTION_UP && finish -> 2 // WAIT_FOR_FINISH, off the display lock
    else -> 1 // WAIT_FOR_RESULT
}

/** Display flags actually granted, not VirtualDisplay creation flags. */
internal fun mapFocusDisplay(id: Int, actual: Int, flags: Int): Boolean {
    val required = (1 shl 7) or (1 shl 11) // Display.FLAG_TRUSTED | FLAG_OWN_FOCUS
    return id > 0 && actual == id && flags and required == required
}

/** One Android pointer stream per map or app display. Serialized per display. Focus recovery only reads busy. */
internal class ShellMapTouchState<T : Any> {
    private val order = ReentrantLock()
    @Volatile private var owner: T? = null
    private var downAt: Long = 0
    private var output: Any? = null
    // A delayed DOWN can arrive after another gesture has already started. Do not retain
    // remote admissions (and their app-side views) once all callers have released them.
    private val consumed = java.util.WeakHashMap<T, Unit>()
    private var upAttempted = false
    val busy get() = owner != null

    // Serialize the actual input RPC on this display only. The client may have
    // stopped waiting for a sampled UP before the Binder thread even runs.
    private inline fun serialized(block: () -> Boolean): Boolean {
        // A frozen target must not keep subsequent input workers waiting for
        // the full Android injection timeout. Never queue a click for replay.
        if (!order.tryLock(32, TimeUnit.MILLISECONDS)) return false
        return try { block() } finally { order.unlock() }
    }

    fun dispatch(gesture: T, downTime: Long, action: Int, current: () -> Boolean,
                 surface: Any? = null, finish: Boolean = false, send: () -> Boolean): Boolean = serialized {
        if (action == MotionEvent.ACTION_DOWN) {
            if (consumed.put(gesture, Unit) != null || !sendIfMapCardLayoutCurrent(current, send)) return@serialized false
            owner = gesture
            output = surface
            downAt = downTime
            upAttempted = false
            return@serialized true
        }
        if (owner != gesture || downAt != downTime) return@serialized false
        if (surface !== output) {
            owner = null
            output = null
            return@serialized false
        }
        // Only this stream can cancel itself. Consume BEFORE the RPC, even if its result is lost.
        if (action == MotionEvent.ACTION_CANCEL) {
            owner = null
            output = null
            return@serialized send()
        }
        if (upAttempted) return@serialized false
        if (action == MotionEvent.ACTION_UP) upAttempted = true
        if (upAttempted && finish) {
            // No retry on a lost finish reply. Keep busy until the RPC returns,
            // even if the caller has already moved on to another gesture.
            return@serialized try { sendIfMapCardLayoutCurrent(current, send) }
            finally { owner = null; output = null }
        }
        val sent = sendIfMapCardLayoutCurrent(current, send)
        if (upAttempted && sent) { owner = null; output = null }
        sent
    }
}
