package io.github.hypercar.yadea

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.log10

/** PCM16 counters confined to one playback lane. Never retain the PCM buffers. */
internal class M2ProHeadsetLevels {
    // Compare non-silent 20 ms blocks across packet/write and report boundaries.
    // Keep only short-lived fingerprints. A match is evidence of identical PCM, not a diagnosis.
    class Repeats {
        private val history = LongArray(500)
        private var cursor = 0
        private var blockSamples = 0
        private var hash = 1L
        private var audible = false
        private var run = 0
        private var lag = 0
        var size = 1920

        fun accept(value: Int, level: Level) {
            hash = hash * 1000003L + value
            audible = audible || value != 0
            if (++blockSamples < size) return
            val key = if (audible && hash != 0L) hash else 0L
            var distance = 0
            if (key != 0L) {
                level.activeBlocks++
                for (i in 1..history.size) {
                    if (history[(cursor + history.size - i) % history.size] == key) {
                        distance = i
                        break
                    }
                }
            }
            history[cursor] = key
            cursor = (cursor + 1) % history.size
            run = if (distance == 0) 0 else if (distance == lag) run + 1 else 1
            lag = distance
            if (run > 0) level.matchedBlocks++
            if (run > level.longestRun) {
                level.longestRun = run
                level.lagBlocks = lag
            }
            blockSamples = 0
            hash = 1L
            audible = false
        }
    }

    class Level {
        var activeBlocks = 0
        var matchedBlocks = 0
        var longestRun = 0
        var lagBlocks = 0
        var samples = 0L
            private set
        var peak = 0
            private set
        private var sumSquares = 0L
        val rmsDbfs: Double?
            get() = if (sumSquares == 0L) null else
                10.0 * log10(sumSquares.toDouble() / samples / (32768.0 * 32768.0))

        fun add(data: ByteArray, offset: Int, count: Int, repeats: Repeats) {
            var i = offset
            val end = offset + count
            while (i + 1 < end) {
                val value = (data[i].toInt() and 255) or (data[i + 1].toInt() shl 8)
                repeats.accept(value, this)
                peak = maxOf(peak, abs(value))
                sumSquares += value * value
                i += 2
            }
            samples += count / 2
        }
    }

    class Window(val input: Level, val written: Level, val windowMs: Long)
    private var sourceHistory = Repeats()
    private var trackHistory = Repeats()
    private var input = Level()
    private var written = Level()
    private var startMs = -1L
    private var nextReportMs = 0L

    fun dequeued(data: ByteArray, now: Long, rate: Int = 48000, channels: Int = 2) {
        val size = (rate / 50).coerceAtLeast(1) * channels
        if (size != sourceHistory.size) {
            reset()
            sourceHistory.size = size
            trackHistory.size = size
        }
        if (startMs < 0) startMs = now
        input.add(data, 0, data.size, sourceHistory)
    }

    // AudioTrack advances position by the accepted bytes, even for a partial write.
    fun written(buffer: ByteBuffer, count: Int) {
        if (count <= 0 || !buffer.hasArray() || count > buffer.position()) return
        written.add(buffer.array(), buffer.arrayOffset() + buffer.position() - count, count, trackHistory)
    }

    fun reset() {
        if (startMs < 0) return
        sourceHistory = Repeats()
        trackHistory = Repeats()
        input = Level()
        written = Level()
        startMs = -1L
    }

    fun sample(now: Long): Window? {
        if (startMs < 0 || now < nextReportMs || input.samples + written.samples == 0L) return null
        if (written.samples == 0L && now - startMs < 500) return null
        val window = Window(input, written, now - startMs)
        input = Level()
        written = Level()
        startMs = now
        nextReportMs = now + 5_000
        return window
    }
}
