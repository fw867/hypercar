package io.github.hypercar.session

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Engine starts within one connection attempt need distinct callback owners. */
internal class EngineCallbackGate {
    private var serial = 0L
    @Volatile private var owner = 0L
    // Separate from deliver(): some general callbacks wait for work on the music thread.
    private val audioLock = Any()
    private var nativeMedia = false
    private val activeProjection = MutableStateFlow<Long?>(null)
    val projectionOwner = activeProjection.asStateFlow()
    private var projectionPermitted = false
    private var headset: java.io.Closeable? = null

    fun bindHeadset(expected: Long, player: java.io.Closeable): Boolean = synchronized(audioLock) {
        if (activeProjection.value != expected || headset != null) return false
        headset = player
        true
    }

    private fun clearProjection() {
        activeProjection.value = null
        headset?.close()
        headset = null
    }
    @Volatile private var take: AudioTake? = null
    fun nativeMediaActive(): Boolean = synchronized(audioLock) {
        nativeMedia && activeProjection.value == owner && owner != 0L
    }

    @Synchronized fun begin(nativeMedia: Boolean = false): Long = synchronized(audioLock) {
        take = null
        clearProjection()
        this.nativeMedia = nativeMedia
        projectionPermitted = true
        (++serial).also { owner = it }
    }
    @Synchronized fun current(): Long = owner
    fun diagnosticOwner(): Long = owner
    @Synchronized fun retireIfCurrent(expected: Long, onRetired: () -> Unit) {
        if (!isCurrent(expected)) return
        retire()
        onRetired()
    }
    @Synchronized fun retire() = synchronized(audioLock) {
        take = null
        projectionPermitted = false
        clearProjection()
        owner = 0
    }
    // A posted music-thread action can check its generation while deliver() is awaiting that thread.
    fun isCurrent(expected: Long): Boolean = expected != 0L && owner == expected

    // An iAP2 registration can be retired while a hard key waits in either
    // gateway queue. The transport check may also span an engine replacement.
    fun trackRegistration(current: () -> Boolean): java.util.function.BooleanSupplier {
        val expected = owner
        return java.util.function.BooleanSupplier { isCurrent(expected) && current() && isCurrent(expected) }
    }

    fun receiverAudioTake(engine: Long, taken: Boolean): AudioTake? = synchronized(audioLock) {
        if (!isCurrent(engine) || (taken && take != null)) return null
        (if (taken) AudioTake() else null).also { take = it }
    }

    /** Ordered with Take receipt, even before its music-thread callback runs. */
    fun requestPlayback(engine: Long, automaticResume: Boolean = false, enqueue: () -> Boolean): Boolean = synchronized(audioLock) {
        if (!isCurrent(engine) || (automaticResume && take != null) || !enqueue()) return false
        take?.supersedePause()
        true
    }

    fun notifyMediaPlayback(engine: Long, enqueue: () -> Boolean): Boolean = synchronized(audioLock) {
        isCurrent(engine) && enqueue()
    }

    fun endConnection(markEnded: () -> Boolean): Boolean = synchronized(audioLock) {
        markEnded().also { ended ->
            if (ended) {
                take = null
                projectionPermitted = false
                clearProjection()
            }
        }
    }

    fun setProjection(expected: Long, active: Boolean) = synchronized(audioLock) {
        if (projectionPermitted && isCurrent(expected)) {
            if (active) activeProjection.value = expected else clearProjection()
        }
    }

    inner class AudioTake internal constructor() {
        private var pausePending = true
        fun isCurrent() = take === this

        internal fun supersedePause() { pausePending = false }

        /** Release, engine replacement and the final targeted Binder dispatch are ordered here. */
        fun dispatch(valid: () -> Boolean, pause: () -> Unit): Boolean = synchronized(audioLock) {
            if (!isCurrent() || !pausePending || !valid()) return false
            pausePending = false
            pause()
            true
        }
    }
    @Synchronized fun deliver(expected: Long, action: () -> Unit): Boolean {
        if (!isCurrent(expected)) return false
        action()
        return true
    }
}
