package io.github.hypercar.core

import android.opengl.GLES20
import java.nio.ByteBuffer
import kotlin.math.ceil

/** Diagnostic only. Owned by one instrument encoder on its serial sampling path. */
internal class ClusterPixelProbe {
    class Levels {
        private var count = 0
        private var dark = 0
        private var sum = 0L
        private var peak = 0

        fun add(r: Int, g: Int, b: Int) {
            val max = maxOf(r, g, b)
            peak = maxOf(peak, max)
            if (max <= 8) dark++
            sum += (77 * r + 150 * g + 29 * b) shr 8
            count++
        }

        // Even a faint colour, road or label is evidence against solid black.
        val black get() = count > 0 && peak == 0
        val visible get() = peak > 8
        override fun toString() = if (count == 0) "unknown" else
            "meanY=${sum / count},peak=$peak,dark=$dark/$count"
    }

    private var warmAt = 0L
    private var nextAt = 0L
    private var pending: Sample? = null
    private var lastAt = -1L
    private var row = 0
    private var previous = "none"
    private var consecutive = 0
    private var buffer: ByteBuffer? = null

    fun reset() {
        // Keep the readback budget even across a rebind or a change of theme.
        warmAt = 0L
        pending = null
        lastAt = -1L
        row = 0
        previous = "none"
        consecutive = 0
    }

    // Skip the startup IDR. Rotate through three rows outside the guidance panel
    // and compass, in view coordinates (EGL's origin is at the bottom).
    fun begin(now: Long, layout: ClusterMapLayout): Sample? {
        if (warmAt == 0L) {
            warmAt = now + 1_000
            return null
        }
        if (now < warmAt || now < nextAt) return null
        pending = null
        nextAt = now + 5_000
        val view = layout.view
        val top = if (layout.showGuidanceOverlay) maxOf(view.y, ceil(layout.compassY + layout.compassRadius).toInt() + 1) else view.y
        val end = if (layout.showGuidanceOverlay && layout.bannerTop > layout.compassY) layout.bannerTop.toInt() else view.bottom
        if (end - top < 4 || view.width !in 1..8192) return null
        val y = top + (end - top) * (row + 1) / 4
        row = (row + 1) % 3
        return Sample(now, view.x, y, view.width).also { pending = it }
    }

    inner class Sample(val at: Long, val x: Int, val y: Int, val width: Int) {
        val source = Levels()
        val sourceRow = Levels()
        private var raw: ByteBuffer? = null
        var composed: Levels? = null
            private set
        var readUs = 0L
            private set

        // One scanline from the actual encoder framebuffer, before swap. A failed
        // read is unknown. Never reuse bytes left in the buffer by a prior frame.
        fun readBeforeSwap(height: Int) {
            if (pending !== this || raw != null) return
            val start = System.nanoTime()
            try {
                val bytes = buffer?.takeIf { it.capacity() >= width * 4 }
                    ?: ByteBuffer.allocateDirect(width * 4).also { buffer = it }
                bytes.clear()
                GLES20.glReadPixels(x, height - 1 - y, width, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, bytes)
                if (GLES20.glGetError() == GLES20.GL_NO_ERROR) raw = bytes
            } catch (_: RuntimeException) {
                // Diagnostics must never interrupt presentation.
                raw = null
            } finally {
                finishRead(raw, (System.nanoTime() - start) / 1_000)
            }
        }

        internal fun finishRead(bytes: ByteBuffer?, elapsedUs: Long) {
            if (pending !== this) return
            raw = bytes
            readUs = elapsedUs
            if (bytes == null || elapsedUs >= 8_000) nextAt = maxOf(nextAt, at + 30_000)
        }

        // Only scan the shared buffer after the frame has been submitted and encoded.
        internal fun measure() {
            val bytes = raw ?: return
            raw = null
            val levels = Levels()
            for (i in 0 until width * 4 step 4) {
                levels.add(bytes.get(i).toInt() and 255, bytes.get(i + 1).toInt() and 255,
                    bytes.get(i + 2).toInt() and 255)
            }
            composed = levels
        }
    }

    fun record(sample: Sample): String? {
        if (pending !== sample) return null
        pending = null
        sample.measure()
        // A sparse grid alone cannot establish that the source is black. Compare
        // the same row before/after composition, and never combine different cases.
        val evidence = when {
            sample.composed?.black != true -> "none"
            sample.sourceRow.visible -> "composed_rows"
            sample.source.black && sample.sourceRow.black -> "both"
            else -> "none"
        }
        if (lastAt < 0 || sample.at - lastAt !in 1..8_000L || previous != evidence) consecutive = 0
        consecutive = if (evidence == "none") 0 else consecutive + 1
        previous = evidence
        lastAt = sample.at
        return "source=[${sample.source}] source_row=[${sample.sourceRow}] composed=[${sample.composed ?: "unknown"}] " +
            "row=${sample.y} read_us=${sample.readUs} next_ms=${nextAt - sample.at} black_run=$consecutive " +
            "black_hint=" + if (consecutive >= 3) evidence else "none"
    }
}
