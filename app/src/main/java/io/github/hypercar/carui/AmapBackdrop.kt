package io.github.hypercar.carui

import io.github.hypercar.navigation.NavigationCue
import io.github.hypercar.iap2.Iap2VehicleLocation

internal data class AmapProgress(val route: Long, val meters: Long)

/** The home encoder includes the dock, so its black-frame check cannot see a black map card.
 * Let one recorded screen-off sample run after the display settles, even if the previous
 * page just sampled. Do not sample faster on normal frames, drags or layout changes. */
internal class MapBackdropCadence {
    enum class Sample { PERIODIC, LOCKED_CARD }

    private var next = 0L
    private var lockedCardCycle: Long? = null
    private var settleAt: Long? = null

    fun due(now: Long, recordedLock: Long?): Sample? {
        if (recordedLock == null) {
            settleAt = null
        } else if (lockedCardCycle != recordedLock) {
            lockedCardCycle = recordedLock
            settleAt = now + 400
        }
        if (now < (settleAt ?: next)) return null
        val sample = if (settleAt == null) Sample.PERIODIC else Sample.LOCKED_CARD
        settleAt = null
        next = now + 3_000
        return sample
    }
}

internal fun MapProvider.canRepairBackdrop(carMode: Boolean, width: Int, height: Int) =
    this == MapProvider.AMAP && carMode && width > height

internal class AmapVehicleMotion {
    @Volatile private var observed = false

    // Reuse the existing iAP2 feed. Losing GNSS (e.g. in a tunnel) is not a map fault.
    fun permits(fix: Iap2VehicleLocation?, now: Long): Boolean {
        if (fix == null) return !observed
        observed = true
        return now - fix.receivedAtMillis in 0..3_000L && fix.fixQuality in 1..5 &&
            fix.speedMetersPerSecond?.let { it in 1.0..100.0 } != false
    }
}

internal fun amapProgress(cue: NavigationCue?, generation: Long?, updated: Long?, now: Long, night: Boolean): AmapProgress? {
    if (night || cue?.state != 1 || generation == null || updated == null || now - updated !in 0..8_000L) return null
    fun tunnel(text: String) = "隧道" in text || text.contains("tunnel", ignoreCase = true)
    if (tunnel(cue.currentRoad) || tunnel(cue.nextRoad) || tunnel(cue.instruction)) return null
    return AmapProgress(generation, cue.distanceMeters?.takeIf { it in 1..500_000L } ?: return null)
}

internal class AmapBackdrop {
    private var last: Evidence? = null
    private var retryAt = 0L
    private var repairedRoute: Long? = null
    private data class Evidence(val at: Long, val owner: Any, val frame: Long, val progress: AmapProgress,
                                val shade: Int, val count: Int, val initial: Long)

    fun reset() { last = null }
    // Only called for a known pre-dispatch rejection. Ambiguous binder failures keep the budget spent.
    fun skipped() {
        reset()
        repairedRoute = null
        retryAt = 0L
    }

    // Only count new source buffers and a descending approach to the same turn.
    fun observe(now: Long, owner: Any, frame: Long, progress: AmapProgress, shade: Int?): Boolean {
        if (shade == null || now < retryAt || repairedRoute == progress.route) {
            reset()
            return false
        }
        val previous = last?.takeIf {
            it.owner === owner && progress.route == it.progress.route && frame > it.frame &&
                now - it.at in 2_500..5_000L && it.progress.meters - progress.meters in 1..220L &&
                kotlin.math.abs(it.shade - shade) <= 3
        }
        val next = Evidence(now, owner, frame, progress, shade, (previous?.count ?: 0) + 1,
            previous?.initial ?: progress.meters)
        last = next
        if (next.count < 4 || next.initial - progress.meters < 30) return false
        reset()
        retryAt = now + 60_000
        repairedRoute = progress.route
        return true
    }

    companion object {
        const val WIDTH = 128
        const val HEIGHT = 72
        fun describe(pixels: IntArray?) = when {
            pixels == null || pixels.size != WIDTH * HEIGHT -> "unknown"
            LockedFrameCheck.blackPixels(pixels) == true -> "black"
            flatShade(pixels) != null -> "flat"
            else -> "other"
        }

        fun agree(source: Int?, composite: Int?): Int? =
            source?.takeIf { composite != null && kotlin.math.abs(composite - it) <= 12 }

        /** Spatial evidence only. A flat patch by itself cannot identify a broken map. */
        fun flatShade(pixels: IntArray?): Int? {
            if (pixels == null || pixels.size != WIDTH * HEIGHT) return null
            var low = 255
            var high = 0
            // Below the turn panel also cover the compact layout's centered marker.
            for (y in 16..55) for (x in (if (y >= 46) 60 else 71)..113) {
                val p = pixels[y * WIDTH + x]
                if (p ushr 24 != 255) return null
                val r = p shr 16 and 255
                val g = p shr 8 and 255
                val b = p and 255
                if (minOf(r, g, b) < 178 || maxOf(r, g, b) - minOf(r, g, b) > 18) return null
                val luma = (r + 2 * g + b) / 4
                low = minOf(low, luma)
                high = maxOf(high, luma)
                if (high - low > 7) return null
            }
            return (low + high) / 2
        }

        fun classify(pixels: IntArray?): Int? {
            if (pixels == null) return null
            val shade = flatShade(pixels) ?: return null
            var dark = 0
            var green = 0
            for (y in 3..29) for (x in 2..51) {
                val p = pixels[y * WIDTH + x]
                if (p ushr 24 != 255) return null
                val r = p shr 16 and 255
                val g = p shr 8 and 255
                val b = p and 255
                if (maxOf(r, g, b) < 105) dark++
                if (g > 90 && g - r > 40 && g - b > 10) green++
            }
            return shade.takeIf { dark >= 65 && green >= 8 }
        }
    }
}
