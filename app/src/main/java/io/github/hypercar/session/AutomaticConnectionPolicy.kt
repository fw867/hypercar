package io.github.hypercar.session

/** 自动模式只决定待机监听/重连，不限制手动会话。 */
object AutomaticConnectionPolicy {
    enum class Standby { LISTENING, MANUAL_PAUSE, COOLDOWN }

    fun standby(manualPause: Boolean, cooldown: Boolean) = when {
        manualPause -> Standby.MANUAL_PAUSE
        cooldown -> Standby.COOLDOWN
        else -> Standby.LISTENING
    }

    // Use explicit commands. A delayed tap must not toggle the new state or stop a projection.
    fun acceptsStandbyAction(enabled: Boolean, sessionActive: Boolean, shown: Standby, current: Standby) =
        enabled && !sessionActive && shown == current

    enum class IdleAction { KEEP_SESSION, START_LISTENING, KEEP_IDENTITY, STOP_LISTENING }
    fun modeChanged(enabled: Boolean, sessionActive: Boolean, paused: Boolean = false): IdleAction = when {
        sessionActive -> IdleAction.KEEP_SESSION
        enabled && paused -> IdleAction.KEEP_IDENTITY
        enabled -> IdleAction.START_LISTENING
        else -> IdleAction.STOP_LISTENING
    }
    fun keepIdentityAfterStop(autoConnect: Boolean, paused: Boolean): Boolean = autoConnect && paused
    fun mayStart(manual: Boolean, autoConnect: Boolean, paused: Boolean = false): Boolean = manual || (autoConnect && !paused)
    fun keepListeningAfterStop(autoConnect: Boolean, paused: Boolean = false): Boolean = autoConnect && !paused
}
