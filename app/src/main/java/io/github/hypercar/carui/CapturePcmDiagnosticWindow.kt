package io.github.hypercar.carui

/** A capture pipe can outlive the projection engine that receives its PCM. */
internal class CapturePcmDiagnosticWindow(private var startBootMs: Long) {
    data class Scope(val attempt: Long, val engine: Long, val source: String, val startedMonoNs: Long)
    data class Report(val scope: Scope?, val startBootMs: Long, val samples: Long, val nonzero: Long, val peak: Int, val rms: Int)

    private var scope: Scope? = null
    private var samples = 0L
    private var nonzero = 0L
    private var peak = 0
    private var squares = 0.0

    fun observe(before: Scope?, after: Scope?, captureNanos: Long, nowBootMs: Long,
                blockSamples: Int, blockNonzero: Int, blockPeak: Int, blockSquares: Double): Report? {
        if (scope != after) {
            scope = after
            reset(nowBootMs)
        }
        if (before != after || (after != null && captureNanos in 1 until after.startedMonoNs)) return null

        samples += blockSamples
        nonzero += blockNonzero
        peak = maxOf(peak, blockPeak)
        squares += blockSquares
        if (nowBootMs - startBootMs < 5_000) return null
        val report = Report(scope, startBootMs, samples, nonzero, peak, kotlin.math.sqrt(squares / samples.coerceAtLeast(1)).toInt())
        reset(nowBootMs)
        return report
    }

    private fun reset(nowBootMs: Long) {
        startBootMs = nowBootMs
        samples = 0L
        nonzero = 0L
        peak = 0
        squares = 0.0
    }
}
