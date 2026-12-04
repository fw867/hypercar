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

    fun next(now: Long, unlocked: Boolean, paused: Boolean, visible: Boolean, ready: Boolean,
             screenCycle: Long = 0, target: MapRecoveryTarget? = null): Action? {
        if (screenCycle != observedScreenCycle || target != observedTarget || !unlocked || !paused) {
            observedScreenCycle = screenCycle
            observedTarget = target
            next = Action.REATTACH
            dueAt = null
        }
        if (!unlocked || !paused) return null
        if (!visible) {
            dueAt = null
            return null
        }
        val due = dueAt ?: (now + FRAME_GRACE_MS).also { dueAt = it }
        return next.takeIf { !ready && now >= due }
    }

    fun finished(action: Action, now: Long) {
        check(action == next)
        next = Action.entries.getOrNull(action.ordinal + 1)
        dueAt = now + FRAME_GRACE_MS
    }

    fun retryNow(now: Long) {
        next = Action.REATTACH
        dueAt = now
    }

    private companion object { const val FRAME_GRACE_MS = 3_000L }
}
