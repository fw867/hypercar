package io.github.hypercar.carui

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.SystemClock
import android.view.PixelCopy
import android.view.Surface
import io.github.hypercar.spike.SpikeCaster
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull

/** Read the encoder input, not the phone screen or the Activity's pre-composition buffer. */
internal class LockedProjectionProbe(private val worker: CoroutineScope, private val handler: Handler) {
    data class Target(
        val page: CarTouchPage.Stamp,
        val pageRequest: Any,
        val encoder: SpikeCaster,
        val home: CarHomeWindow?,
        val output: MapPreview.ProjectionOutput?,
        val presentation: CarHomePresentation?,
        val binding: io.github.hypercar.spike.VideoFrameAdmission.Binding = encoder.videoBinding,
    )
    private val check = LockedFrameCheck()
    private var pending: Deferred<Boolean?>? = null
    private var sampled: Target? = null
    var sampledAt = 0L
        private set
    private var reported: String? = null

    fun clear() {
        pending?.cancel()
        pending = null
        check.resetEvidence()
        sampled = null
        reported = null
    }

    fun claim(target: Target, current: () -> Boolean) = check.claim(SystemClock.uptimeMillis(), target, current)

    // Never wait for a graphics fence on the lifecycle, UI or encoder threads.
    suspend fun poll(target: Target, width: Int, height: Int, log: (String) -> Unit,
                     current: () -> Boolean): Boolean {
        val now = SystemClock.uptimeMillis()
        if (target != sampled) clear()
        val previous = pending
        if (previous != null) {
            if (!previous.isCompleted) return false
            pending = null
            if (target == sampled && now - sampledAt <= 1_500) {
                val black = previous.await()
                if (!current()) {
                    clear()
                    return false
                }
                val state = black?.toString() ?: "unknown"
                if (state != reported) {
                    log("event=locked_pixels map=${target.page.map} black=$state")
                    reported = state
                }
                if (check.observe(now, target, black)) return true
            } else clear()
        }
        val surface = target.encoder.encoderSurface?.takeIf { it.isValid } ?: return false
        sampled = target
        val draw = if (target.page.map) MapController.lastFullscreenFrameAtMs else target.home?.lastPulseDrawMs
        if (!check.due(now, target.page.screenCycle, target, target.encoder.encodedFrameCount, draw ?: 0L)) return false
        sampledAt = now
        // Exclude the fullscreen map's overlaid edge controls.
        val crop = if (target.page.map) Rect(width / 8, height / 8, width - width / 8, height - height / 8) else null
        pending = worker.async { if (current()) read(surface, crop) else null }
        return false
    }

    private suspend fun read(surface: Surface, crop: Rect?): Boolean? {
        val result = CompletableDeferred<Boolean?>()
        val image = Bitmap.createBitmap(48, 24, Bitmap.Config.ARGB_8888)
        try {
            PixelCopy.request(surface, crop, image, { code ->
                try {
                    val pixels = if (code == PixelCopy.SUCCESS) IntArray(48 * 24).also {
                        image.getPixels(it, 0, 48, 0, 0, 48, 24)
                    } else null
                    result.complete(pixels?.let { LockedFrameCheck.blackPixels(it) })
                } finally { image.recycle() }
            }, handler)
        } catch (_: RuntimeException) {
            image.recycle()
            return null
        }
        // PixelCopy owns the bitmap until its callback, even if our source has retired.
        return withTimeoutOrNull(750) { result.await() }
    }
}
