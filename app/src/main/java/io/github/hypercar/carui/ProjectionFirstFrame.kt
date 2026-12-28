package io.github.hypercar.carui

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

private const val FIRST_FRAME_TIMEOUT_MS = 2_000L

/** One recovery attempt for the first card output of a retained map display. */
internal class MapCardSurfaceRebind(
    private val attachedAtMs: Long,
    private val routeStartedAtMs: Long = attachedAtMs,
    val activityRequested: Boolean = false,
) {
    @Volatile private var attempted = false

    private var cycle: Long? = null
    private var waitingForPower = false
    private var readyAtMs = attachedAtMs

    // A retained display may spend the entire first-frame interval OFF. Give the existing
    // surface its full drawing interval once power actually returns.
    @Synchronized fun observePower(nowMs: Long, on: Boolean, screenCycle: Long = 0L) {
        // The screen can lock and unlock between polls without an observable OFF sample.
        if (on && (waitingForPower || cycle != null && cycle != screenCycle)) readyAtMs = nowMs
        cycle = screenCycle
        waitingForPower = !on
    }

    fun awaitingFrame(lastFrameAtMs: Long?): Boolean = lastFrameAtMs == null || lastFrameAtMs < routeStartedAtMs

    @Synchronized fun isDue(nowMs: Long, lastFrameAtMs: Long?): Boolean =
        !attempted && !waitingForPower && nowMs - readyAtMs >= FIRST_FRAME_TIMEOUT_MS && awaitingFrame(lastFrameAtMs)

    @Synchronized fun claim(nowMs: Long, lastFrameAtMs: Long?): Boolean {
        if (!isDue(nowMs, lastFrameAtMs)) return false
        attempted = true
        return true
    }
}

internal enum class MapCardSurfaceRestore { ATTACHED, RETIRED, FAILED }

/** A late frame can dismiss only the retry belonging to its attachment. */
internal class RetainedCardRetry<T : Any>(private val output: T?, val frameFromMs: Long) {
    private val claimed = AtomicBoolean(false)

    fun matches(candidate: T?, atMs: Long): Boolean = output != null && candidate === output && atMs >= frameFromMs

    fun claimLateFrame(candidate: T?, atMs: Long): Boolean = matches(candidate, atMs) && claimed.compareAndSet(false, true)
}

/** Hold the page and preview locks until the detached surface is restored, even on disconnect.
 * The caller checks the physical attachment here and checks the session separately before reporting. */
internal suspend fun restoreDetachedMapCard(sameSurface: () -> Boolean, detached: () -> Unit = {},
                                            attach: () -> Boolean): MapCardSurfaceRestore {
    val result: MapCardSurfaceRestore
    try {
        detached()
        delay(120)
    } finally {
        result = restoreMapCardSurface(sameSurface, attach)
    }
    return result
}

/** Give a failed attach one retry without detaching the map display again. */
internal fun restoreMapCardSurface(current: () -> Boolean, attach: () -> Boolean): MapCardSurfaceRestore {
    repeat(2) {
        if (!current()) return MapCardSurfaceRestore.RETIRED
        if (attach()) return MapCardSurfaceRestore.ATTACHED
    }
    return MapCardSurfaceRestore.FAILED
}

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
): Boolean = withTimeoutOrNull(FIRST_FRAME_TIMEOUT_MS) {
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
        if (timeoutReported || firstAtMs != null || nowMs - startedAtMs < FIRST_FRAME_TIMEOUT_MS) return null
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

internal suspend fun awaitRetainedCardFrame(
    isCurrent: () -> Boolean,
    frameAtMs: () -> Long,
    attachedAtMs: Long,
): Boolean = awaitProjectionFirstFrame(isCurrent, drawn = { frameAtMs() >= attachedAtMs }, encoded = { true })
