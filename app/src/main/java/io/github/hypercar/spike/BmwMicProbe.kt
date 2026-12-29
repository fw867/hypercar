package io.github.hypercar.spike

/** Only the WeChat uplink changes. Keep the track clock running through the spoken cue. */
internal class BmwMicProbe(private val cue: ByteArray, private val log: (String) -> Unit) {
    private var cursor = 0
    private var sentPeak = 0
    private var start = -1L
    private var phase = -1
    private var next = 0L
    private var peak = 0
    private var accepted = 0
    val sendingCue get() = phase == 1

    fun write(now: Long, src: ByteArray, pos: Int, count: Int,
              send: (ByteArray, Int, Int) -> Int): Int {
        if (start < 0) start = now
        val elapsed = now - start
        val step = when {
            elapsed < 5000 -> 0
            elapsed < 8000 && cursor < cue.size -> 1
            else -> 2
        }
        if (step != phase || elapsed >= next) {
            if (phase >= 0) log("BMW-MIC phase=$phase ms=$elapsed inputPeak=$peak writtenPeak=$sentPeak cueBytes=$cursor bytes=$accepted")
            if (step != phase) log("BMW-MIC switch=$step ms=$elapsed")
            phase = step
            sentPeak = 0
            peak = 0
            accepted = 0
            next = elapsed + 1000
        }
        val n = if (sendingCue) send(cue, cursor, minOf(count, cue.size - cursor)) else send(src, pos, count)
        if (n > 0) {
            accepted += n
            for (i in pos until pos + n step 2)
                peak = maxOf(peak, kotlin.math.abs((src[i].toInt() and 255) or (src[i+1].toInt() shl 8)))
            if (sendingCue) {
                for (i in cursor until cursor + n step 2)
                    sentPeak = maxOf(sentPeak, kotlin.math.abs((cue[i].toInt() and 255) or (cue[i+1].toInt() shl 8)))
                cursor += n
                if (cursor == cue.size) log("BMW-MIC cue complete bytes=$cursor ms=$elapsed")
            } else sentPeak = peak
        }
        return n
    }
}
