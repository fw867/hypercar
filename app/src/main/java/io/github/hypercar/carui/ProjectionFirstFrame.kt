package io.github.hypercar.carui

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** A deferred attach and the real card layout share the trace, with separate observations. */
internal class MapCardFirstFrameTrace<T : Any> {
    private var pending: T? = null
    private var deferredAttached = false

    fun reset(trace: T?) {
        pending = trace
        deferredAttached = false
    }

    fun forAttach(deferred: Boolean): T? = pending.takeUnless { deferred && deferredAttached }

    fun attached(trace: T, deferred: Boolean): Boolean {
        if (trace !== forAttach(deferred)) return false
        if (deferred) deferredAttached = true else reset(null)
        return true
    }
}

/** Keep the current video source until its replacement can supply an encoded frame. */
internal suspend fun awaitProjectionFirstFrame(
    current: () -> Boolean,
    drawn: () -> Boolean,
    encoded: () -> Boolean,
): Boolean = withTimeoutOrNull(2_000) {
    while (current()) {
        if (drawn() && encoded() && current()) return@withTimeoutOrNull true
        delay(25)
    }
    false
} == true

/** A TextureView callback can arrive while the surface attach call is still returning. */
internal class MapCardFirstFrameEvidence(private val startedAtMs: Long) {
    data class Observation(val displayId: Int, val atMs: Long?, val result: String)

    private var displayId: Int? = null
    private var firstAtMs: Long? = null
    private var frameReported = false
    private var timeoutReported = false

    @Synchronized fun attached(id: Int): Observation? {
        displayId = id
        return takeFrame()
    }

    @Synchronized fun frame(atMs: Long): Observation? {
        if (atMs >= startedAtMs && firstAtMs == null) firstAtMs = atMs
        return takeFrame()
    }

    @Synchronized fun timeout(nowMs: Long): Observation? {
        val id = displayId ?: return null
        if (timeoutReported || firstAtMs != null || nowMs - startedAtMs < 2_000L) return null
        timeoutReported = true
        return Observation(id, null, "frame_timeout")
    }

    private fun takeFrame(): Observation? {
        val id = displayId ?: return null
        val at = firstAtMs ?: return null
        if (frameReported) return null
        frameReported = true
        return Observation(id, at, if (timeoutReported) "late_frame" else "frame")
    }
}
