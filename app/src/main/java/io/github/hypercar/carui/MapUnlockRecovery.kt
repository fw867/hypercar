package io.github.hypercar.carui

/** The selected page request and the actual visible card, both by identity. */
internal data class MapRecoveryTarget(val pageRequest: Any, val card: Any)

/** One bounded recovery sequence for an unlocked phone with a paused map. */
internal class MapUnlockRecovery {
    enum class Action { REATTACH, RESUME_TASK, OFFER_RETRY }

    private var next: Action? = Action.REATTACH
    private var dueAt: Long? = null
    private var observedScreenCycle = 0L
    private var observedTarget: MapRecoveryTarget? = null
    private var wasOff = false
    private var waitingForWindow = false

    fun observePower(now: Long, off: Boolean, on: Boolean) {
        if (off) wasOff = true
        if (wasOff && on) {
            wasOff = false
            dueAt = now + FRAME_GRACE_MS
        }
    }

    fun next(now: Long, unlocked: Boolean, paused: Boolean, visible: Boolean, ready: Boolean,
             screenCycle: Long = 0, target: MapRecoveryTarget? = null, frameAt: Long? = null): Action? {
        if (screenCycle != observedScreenCycle || target != observedTarget || !unlocked || !paused) {
            observedScreenCycle = screenCycle
            observedTarget = target
            next = Action.REATTACH
            waitingForWindow = false
            dueAt = null
        }
        if (!unlocked || !paused) return null
        if (!visible) {
            dueAt = null
            return null
        }
        val due = dueAt ?: (now + FRAME_GRACE_MS).also { dueAt = it }
        if (ready || now < due || next == null) return null
        // Allow one extra window probe when frames arrive before the window dump.
        // If visibility remains unknown, offer a retry instead of detaching a live card.
        if (frameAt != null && now - frameAt < FRAME_GRACE_MS && next != Action.OFFER_RETRY) {
            if (!waitingForWindow) {
                waitingForWindow = true
                dueAt = now + FRAME_GRACE_MS
                return null
            }
            next = Action.OFFER_RETRY
        }
        return next
    }

    fun finished(action: Action, now: Long) {
        check(action == next)
        waitingForWindow = false
        next = Action.entries.getOrNull(action.ordinal + 1)
        dueAt = now + FRAME_GRACE_MS
    }

    fun retryNow(now: Long) {
        waitingForWindow = false
        next = Action.REATTACH
        dueAt = now
    }

    private companion object { const val FRAME_GRACE_MS = 3_000L }
}
