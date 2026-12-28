package io.github.hypercar.core

/** One per encoder. The sampler is serial, including its synchronous GL submission. */
internal class ClusterMapPerformance {
    private class Stage {
        // Room for two passes (GPU and fallback) at 30 fps. Bound storage even on a retry storm.
        private val micros = IntArray(1_024)
        private var count = 0
        private var totalNs = 0L
        private var maxNs = 0L

        fun add(ns: Long) {
            if (ns < 0) return
            micros[count % micros.size] = (ns / 1_000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            count++
            totalNs += ns
            maxNs = maxOf(maxNs, ns)
        }

        fun report(): String {
            if (count == 0) return "-"
            val size = minOf(count, micros.size)
            micros.sort(0, size)
            val p95 = micros[(size * 95 - 1) / 100]
            val summary = "${totalNs / count / 1_000}/$p95/${maxNs / 1_000}(n=$count)"
            count = 0
            totalNs = 0L
            maxNs = 0L
            return summary
        }
    }

    private val capture = Stage()
    private var amapNative: Stage? = null
    private var amapFallback: Stage? = null
    private var amapMisses = 0
    private var amapSlow = 0
    private var carPlusCapture = false
    private val mapWait = Stage()
    private val compose = Stage()
    private val codec = Stage()
    private var overlayBytes = 0L
    private var card = -1L
    private var scene = -1L
    private var mixedSource = false
    private var gpu = false
    private var canvas = false
    private var startedAt = -1L
    private var lastFinish = -1L
    private var frames = 0
    private var dropped = 0

    fun begin(nowMs: Long) {
        // Exclude parked first-frame probes and source rebinds, never a slow in-flight frame.
        if (startedAt < 0) startedAt = nowMs
        else if (lastFinish >= 0 && nowMs - lastFinish > 3_000L) startedAt += nowMs - lastFinish
    }

    fun source(generation: Long, revision: Long) {
        if (card != -1L && (card != generation || scene != revision)) mixedSource = true
        card = generation
        scene = revision
    }

    fun capture(elapsedNs: Long, viaGpu: Boolean = false) {
        if (viaGpu) gpu = true else canvas = true
        capture.add(elapsedNs)
    }
    fun mapWait(elapsedNs: Long) = mapWait.add(elapsedNs)
    fun amapSnapshot(fallback: Boolean, elapsed: Long, produced: Boolean, carPlus: Boolean = false) {
        carPlusCapture = carPlus
        val stage = if (fallback) amapFallback ?: Stage().also { amapFallback = it }
            else amapNative ?: Stage().also { amapNative = it }
        stage.add(elapsed)
        if (!produced) amapMisses++
        if (elapsed >= 200_000_000L) amapSlow++
    }
    fun compose(elapsedNs: Long) = compose.add(elapsedNs)
    fun codec(elapsedNs: Long) = codec.add(elapsedNs)
    fun uploaded(bytes: Long) {
        if (bytes > 0) overlayBytes += bytes
    }

    fun finish(nowMs: Long, produced: Boolean): String? {
        if (startedAt < 0) startedAt = nowMs
        lastFinish = nowMs
        if (produced) frames++ else dropped++
        val elapsed = nowMs - startedAt
        if (elapsed < 15_000L) return null
        val tenths = (frames * 10_000L + elapsed / 2) / elapsed
        val source = when {
            mixedSource -> "source=mixed"
            card == -1L -> "source=none"
            else -> "card=$card scene=$scene"
        }
        val mode = when {
            gpu && canvas -> "mixed"
            gpu -> "gpu_zero_copy"
            canvas -> "canvas"
            else -> "none"
        }
        val native = amapNative?.report() ?: "-"
        val fallback = amapFallback?.report() ?: "-"
        val report = "$source mode=$mode active_ms=$elapsed frames=$frames dropped=$dropped fps=${tenths / 10}.${tenths % 10} " +
            "overlay_bytes=$overlayBytes stats=avg/p95/max " +
            "capture_us=${capture.report()} map_wait_us=${mapWait.report()} " +
            "compose_us=${compose.report()} codec_wait_us=${codec.report()}" +
            if (native != "-" || fallback != "-") " ${if (carPlusCapture) "carplus" else "xiaomi"}_amap_native_us=$native fallback_us=$fallback " +
                "snapshot_misses=$amapMisses snapshot_ge200ms=$amapSlow" else ""
        amapMisses = 0
        amapSlow = 0
        startedAt = nowMs
        frames = 0
        dropped = 0
        overlayBytes = 0L
        mixedSource = false
        card = -1L
        gpu = false
        canvas = false
        return report
    }
}
