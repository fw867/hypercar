package io.github.hypercar.yadea

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.log10

/** PCM16 counters confined to one playback lane. Never retain the PCM buffers. */
internal class M2ProHeadsetLevels {
    class Level {
        var samples = 0L
            private set
        var peak = 0
            private set
        private var sumSquares = 0L
        val rmsDbfs: Double?
            get() = if (sumSquares == 0L) null else
                10.0 * log10(sumSquares.toDouble() / samples / (32768.0 * 32768.0))

        fun add(data: ByteArray, offset: Int, count: Int) {
            var i = offset
            val end = offset + count
            while (i + 1 < end) {
                val value = (data[i].toInt() and 255) or (data[i + 1].toInt() shl 8)
                peak = maxOf(peak, abs(value))
                sumSquares += value * value
                i += 2
            }
            samples += count / 2
        }
    }

    class Window(val input: Level, val written: Level, val windowMs: Long)
    private var input = Level()
    private var written = Level()
    private var startMs = -1L
    private var nextReportMs = 0L

    fun dequeued(data: ByteArray, now: Long) {
        if (startMs < 0) startMs = now
        input.add(data, 0, data.size)
    }

    // AudioTrack advances position by the accepted bytes, even for a partial write.
    fun written(buffer: ByteBuffer, count: Int) {
        if (count <= 0 || !buffer.hasArray() || count > buffer.position()) return
        written.add(buffer.array(), buffer.arrayOffset() + buffer.position() - count, count)
    }

    fun reset() {
        if (startMs < 0) return
        input = Level()
        written = Level()
        startMs = -1L
    }

    fun sample(now: Long): Window? {
        if (startMs < 0 || now < nextReportMs || input.samples + written.samples == 0L) return null
        if (written.samples == 0L && now - startMs < 500) return null
        val window = Window(input, written, now - startMs)
        reset()
        startMs = now
        nextReportMs = now + 5_000
        return window
    }
}
