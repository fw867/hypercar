package io.github.hypercar.spike

internal class WechatStartGate {
    enum class Action { WAIT, OPEN, STOP }
    var startedAt = -1L
        private set
    var session: Int? = null
        private set
    private var duplexAt = -1L

    fun check(now: Long, recorder: Int?, playing: Boolean): Action {
        if (recorder == null) return if (startedAt < 0) Action.WAIT else Action.STOP
        if (startedAt < 0) {
            startedAt = now
            session = recorder
        }
        if (recorder != session || now - startedAt > 30_000) return Action.STOP
        if (!playing) duplexAt = -1L
        else if (duplexAt < 0) duplexAt = now
        // Leave time for policy registration, device pairing and BMW stream setup.
        return if (duplexAt >= 0 && now - duplexAt >= 200 && now - startedAt >= 650)
            Action.OPEN else Action.WAIT
    }
}
