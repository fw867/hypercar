package io.github.hypercar.spike

internal class WechatStartGate {
    enum class Action { WAIT, OPEN, STOP }
    var startedAt = -1L
        private set
    var session: Int? = null
        private set
    private var duplexAt = -1L

    fun check(now: Long, recorder: Int?, playing: Boolean): Action {
        if (recorder == null || recorder <= 0) return if (startedAt < 0) Action.WAIT else Action.STOP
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

// A recorder number can be reused after a stop. Compare the lifetime, not just its number.
// Only the newest pending recording may start after the worker releases both policies.
internal class WechatRecordingGate {
    class Recording(val session: Int, val port: Int?)
    @Volatile private var current: Recording? = null
    private var worker: Recording? = null
    private var closed = false

    @Synchronized fun close() {
        closed = true
        current = null
    }

    // Callback snapshots may predate a later, already observed recording. Use the
    // live snapshot for selection. Without a port, a stop is a lifetime boundary
    // even when Android has already recycled the session number.
    @Synchronized fun observe(session: Int?, port: Int? = null, stopped: Boolean = false): Recording? {
        if (closed) return null
        if (session == current?.session && port == current?.port && !(stopped && port == null)) return null
        current = session?.takeIf { it > 0 }?.let { Recording(it, port) }
        if (worker != null) return null
        worker = current
        return worker
    }

    fun owns(recording: Recording) = current === recording

    fun matches(recording: Recording, session: Int?, port: Int?) =
        recording.session == session && recording.port == port && owns(recording)

    @Synchronized fun released(recording: Recording): Recording? {
        if (worker !== recording) return null
        worker = current?.takeUnless { it === recording }
        return worker
    }
}
