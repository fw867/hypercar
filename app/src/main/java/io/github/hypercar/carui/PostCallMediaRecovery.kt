package io.github.hypercar.carui

/** One opportunity per observed call, scoped to the current capture pump. */
internal class PostCallMediaRecovery {
    enum class Phone { IN_CALL, IDLE, OTHER }
    data class Player(val packageName: String, val session: Long, val track: Long, val playbackRun: Long = 0)
    data class Scope(val capture: Long, val call: Any, val player: Player?, val signal: Long)
    class Ticket(private val scope: Scope, private val issuedAt: Long) {
        fun allows(now: Long, current: Scope): Boolean = now - issuedAt in 0..1_500 && scope == current
    }

    private var lastSignal: Long? = null
    private var inCall = false
    private var hadMediaBeforeCall = false
    private var idleSince: Long? = null
    private var previousPoll: Long? = null
    private var player: Player? = null
    private var silentSince: Long? = null
    private var silentFrames = 0
    private var audibleFrames = 0
    private var previousCallEpoch: Any? = null

    private companion object {
        const val SILENCE_MS = 2_500L
        const val SILENCE_FRAMES = 120_000 // 2.5 seconds at the fixed 48 kHz capture rate.
    }

    val awaitingMedia: Boolean get() = inCall || idleSince != null

    fun observe(now: Long, phone: Phone, playing: Player?, frames: Int, hasSignal: Boolean, callEpoch: Any): Boolean {
        val previous = previousPoll
        previousPoll = now
        if (previousCallEpoch !== callEpoch) {
            idleSince = null
            resetEvidence()
            previousCallEpoch = callEpoch
        }
        when (phone) {
            Phone.IN_CALL -> {
                if (!inCall) hadMediaBeforeCall = lastSignal?.let { now - it in 0..8_000 } == true
                inCall = true
                lastSignal = null
                idleSince = null
                resetEvidence()
                return false
            }
            Phone.OTHER -> {
                idleSince = null
                resetEvidence()
                return false
            }
            Phone.IDLE -> if (inCall) {
                idleSince = now.takeIf { hadMediaBeforeCall }
                inCall = false
            }
        }
        if (playing != null && hasSignal) lastSignal = now
        val elapsed = idleSince?.let { now - it } ?: return false
        if (elapsed >= 30_000) idleSince = null
        if (elapsed !in 1_000 until 30_000 || previous == null || now - previous !in 1..1_000 ||
            playing == null || frames == 0) {
            resetEvidence()
            return false
        }
        if (player != playing) {
            resetEvidence()
            player = playing
        }
        if (hasSignal) {
            silentSince = null
            silentFrames = 0
            audibleFrames += frames
            // A call can release a short audible tail before the capture goes silent again.
            // Retire the watch only after sustained media has actually returned.
            if (audibleFrames >= 2 * 48_000) {
                idleSince = null
                resetEvidence()
            }
            return false
        }
        audibleFrames = 0
        val start = silentSince ?: now.also { silentSince = it }
        silentFrames += frames
        if (now - start < SILENCE_MS || silentFrames < SILENCE_FRAMES) return false
        idleSince = null
        resetEvidence()
        return true
    }

    private fun resetEvidence() {
        player = null
        silentSince = null
        silentFrames = 0
        audibleFrames = 0
    }
}
