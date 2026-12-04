package io.github.hypercar.core

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import io.github.hypercar.carui.InstrumentMapSource
import io.github.hypercar.carui.MapController
import io.github.hypercar.carui.MapPresentation
import io.github.hypercar.carui.MapPreview
import io.github.hypercar.carui.CarReceiverUi
import io.github.hypercar.iap2.WifiIap2Bridge
import io.github.hypercar.navigation.AmapLinkNavigation
import io.github.hypercar.navigation.AmapNavigation
import io.github.hypercar.navigation.ClusterNavigationRoute
import io.github.hypercar.navigation.CarWithClusterRoute
import io.github.hypercar.navigation.CarWithNavigation
import io.github.hypercar.navigation.NavigationCue
import io.github.hypercar.navigation.clusterBannerText
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.spike.SpikeCaster
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** Dedicated type-111 AVC producer. Only a verified native AMap display supplies pixels. */
class ClusterMapEncoder private constructor(
    private val width: Int, private val height: Int, private val safe: RectF, fps: Int,
    private val card: MapInput,
) : AutoCloseable {
    private interface MapInput {
        val generation: Long
        fun isCurrent(): Boolean
        fun snapshot(w: Int, h: Int): Bitmap?
        fun acquireWrite(): Long
        fun releaseWrite(stamp: Long)
    }

    private class SelfMap(private val binding: InstrumentMapSource.Binding) : MapInput {
        override val generation get() = binding.generation
        override fun isCurrent() = MapPreview.currentInstrumentMap() === binding
        override fun snapshot(w: Int, h: Int) = MapPreview.clusterMap(binding, w, h)
        override fun acquireWrite() = MapPreview.acquireInstrumentMapWrite(binding)
        override fun releaseWrite(stamp: Long) = MapPreview.releaseInstrumentMapWrite(stamp)
    }

    private class CarWithMap(private val binding: CarWithInstrumentMap.Binding) : MapInput {
        override val generation get() = binding.generation
        override fun isCurrent() = CarWithInstrumentMap.isCurrent(binding)
        override fun snapshot(w: Int, h: Int) = CarWithInstrumentMap.snapshot(binding, w, h)
        override fun acquireWrite() = CarWithInstrumentMap.acquireWrite(binding)
        override fun releaseWrite(stamp: Long) = CarWithInstrumentMap.releaseWrite(stamp)
    }

    companion object {
        private val navigationRoute = ClusterNavigationRoute()
        private val carWithRoute = CarWithClusterRoute()
        private val videoState = ClusterMapVideoState()
        // Keep these bits in sync with map_url_options in cluster_screen.rs.
        private const val COMPASS_USER = 0b0001
        private const val SHOW_ETA = 0b0010
        private val etaFormat = DateTimeFormatter.ofPattern("HH:mm")

        private fun observeMap(bound: Boolean) = synchronized(navigationRoute) {
            val now = SystemClock.elapsedRealtime()
            val route = if (HyperCarRepo.carWithInstrumentMapAllowed)
                carWithRoute.update(CarWithNavigation.snapshot())
            else navigationRoute.update(now, AmapLinkNavigation.clusterRoute(now), AmapNavigation.clusterRoute(now))
            videoState.observe(route, HyperCarRepo.instrumentMapAllowed, bound, CarReceiverUi.state.value.limits.blockMapApp)
        }

        private fun currentMap(): MapInput? = if (HyperCarRepo.carWithInstrumentMapAllowed)
            CarWithInstrumentMap.current()?.let(::CarWithMap)
        else MapPreview.currentInstrumentMap()?.let(::SelfMap)

        internal fun foregroundEntry(): Long {
            if (CarReceiverUi.state.value.limits.blockMapApp) return 0
            if (HyperCarRepo.carWithInstrumentMapAllowed) return CarWithInstrumentMap.foregroundEntry * 2
            if (!HyperCarRepo.mapNavigationAllowed) return 0
            val page = MapController.touchPageStamp()
            val binding = MapPreview.currentInstrumentMap() ?: return 0
            return if (page.map && MapController.fullscreenInputActive && binding.presentation == MapPresentation.FULLSCREEN &&
                binding.displayId == MapController.fullscreenDisplayId && page == MapController.touchPageStamp())
                page.revision * 2 + 1 else 0
        }

        internal fun mapObservation(): LongArray {
            val card = currentMap()
            val map = observeMap(card != null)
            return longArrayOf(map.packedStatus, card?.generation ?: 0L, map.revision)
        }

        internal fun hasMapImage(cardGeneration: Long, w: Int, h: Int): Boolean {
            val card = currentMap()?.takeIf { it.generation == cardGeneration } ?: return false
            if (!observeMap(bound = card.isCurrent()).ready) return false
            val image = card.snapshot(w, h) ?: return false
            image.recycle()
            return observeMap(bound = card.isCurrent()).ready
        }

        internal fun permitFrame(round: Long, requireReady: Boolean, revision: Long): Boolean {
            val map = observeMap(currentMap() != null)
            return round == ClusterMapVideoState.MAP_ROUND && map.revision == revision &&
                map.ready == requireReady
        }

        internal fun capable(): Boolean = HyperCarRepo.instrumentMapAllowed &&
            (!HyperCarRepo.carWithInstrumentMapAllowed || CarWithInstrumentMap.canOffer()) && runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { codec ->
                codec.isEncoder && codec.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) } &&
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface in codec.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).colorFormats
            }
        }.getOrDefault(false)

        internal fun available(width: Int, height: Int): Boolean {
            if (!HyperCarRepo.instrumentMapAllowed ||
                HyperCarRepo.carWithInstrumentMapAllowed && !CarWithInstrumentMap.canOffer()) return false
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            }
            return runCatching { MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format) != null }.getOrDefault(false)
        }

        internal fun open(w: Int, h: Int, x: Int, y: Int, sw: Int, sh: Int, fps: Int, round: Long, cardGeneration: Long): ClusterMapEncoder? {
            if (round != ClusterMapVideoState.MAP_ROUND || fps !in 1..2 || !available(w, h) ||
                sw < 64 || sh < 48 || x < 0 || y < 0 || x + sw > w || y + sh > h) return null
            val card = currentMap()?.takeIf { it.generation == cardGeneration } ?: return null
            val safe = RectF(x.toFloat(), y.toFloat(), (x + sw).toFloat(), (y + sh).toFloat())
            val encoder = ClusterMapEncoder(w, h, safe, fps, card)
            return try {
                encoder.caster.startEncoder()
                encoder.bridge = CodecSurfaceBridge(checkNotNull(encoder.caster.encoderSurface), w, h, w, h)
                encoder
            } catch (error: Exception) { encoder.close(); throw error }
        }
    }

    private data class Frame(val cue: NavigationCue?, val map: Bitmap, val guidance: Long)
    private data class Sample(val bytes: ByteArray, val pts: Long)
    private val samples = ArrayBlockingQueue<Sample>(2)
    private var submittedPts = 0L
    private var lastSampleGuidance = 0L
    private var codecClockOffset: Long? = null
    @Volatile private var overflow = false
    private val caster = SpikeCaster(width, height, fps = fps, bitrate = 1_200_000, tag = "CLUSTER",
        independentOutput = { bytes, pts, _ -> if (!samples.offer(Sample(bytes, pts))) overflow = true })
    private var bridge: CodecSurfaceBridge? = null
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private var uiNight: Boolean? = null
    private var mapNight = false

    // Rust serializes presentation and capture on the stream's sampling path.
    fun setPresentation(x: Int, y: Int, w: Int, h: Int, uiMode: Int, mapMode: Int) {
        require(w in 64..width && h in 48..height && x in 0..width - w && y in 0..height - h)
        safe.set(x.toFloat(), y.toFloat(), (x + w).toFloat(), (y + h).toFloat())
        uiNight = when (uiMode) { 0 -> false; 1 -> true; else -> null }
        mapNight = mapMode == 1
    }

    private val panelColor get() = if (uiNight == false) 0xEAF4F7F9.toInt() else 0xEA10232B.toInt()
    private val labelColor get() = if (uiNight == false) 0xFF13242C.toInt() else Color.WHITE

    // Every access unit belongs to the map binding that supplied the first snapshot.
    fun isCardCurrent(): Boolean = card.isCurrent()

    fun acquireCardWrite(): Long = card.acquireWrite()

    fun releaseCardWrite(stamp: Long) = card.releaseWrite(stamp)

    private fun mapSample() = if (isCardCurrent()) observeMap(bound = true).takeIf { it.ready } else null

    private fun snapshot(): Frame? {
        val before = mapSample() ?: return null
        val map = card.snapshot(safe.width().toInt(), safe.height().toInt()) ?: return null
        if (mapSample()?.revision == before.revision) {
            return Frame(before.cue, map, before.revision)
        }
        map.recycle()
        return null
    }

    private fun paintFrame(frame: Frame?, options: Int = 0) {
        val compositor = checkNotNull(bridge)
        val surface = compositor.input
        val canvas = surface.lockCanvas(null)
        try {
            canvas.drawColor(Color.BLACK)
            if (frame != null) drawMap(canvas, frame, options)
        } finally { surface.unlockCanvasAndPost(canvas) }
        submittedPts = SystemClock.elapsedRealtimeNanos() / 1000
        compositor.render(submittedPts)
    }

    private fun drawMap(canvas: android.graphics.Canvas, frame: Frame, options: Int) {
        canvas.clipRect(safe)
        val map = frame.map
        val left = safe.centerX() - map.width / 2f
        val top = safe.centerY() - map.height / 2f
        paint.color = Color.WHITE
        canvas.drawBitmap(map, null, RectF(left, top, left + map.width, top + map.height), paint)
        if (mapNight) canvas.drawARGB(64, 0, 0, 0)
        val cue = frame.cue ?: return
        paint.color = panelColor
        val banner = minOf(safe.height() * 0.36f, safe.width() * 0.22f)
        canvas.drawRect(safe.left, safe.bottom - banner, safe.right, safe.bottom, paint)
        paint.color = labelColor
        paint.textSize = banner * 0.47f
        val eta = cue.estimatedArrivalEpochSeconds?.takeIf { it > 0 && options and SHOW_ETA != 0 }?.let {
            runCatching { Instant.ofEpochSecond(it).atZone(ZoneId.systemDefault()).format(etaFormat) }.getOrNull()
        }
        val padding = banner * 0.16f
        val baseline = safe.bottom - banner * 0.5f - (paint.ascent() + paint.descent()) / 2
        val etaWidth = eta?.let { paint.measureText(it) + padding } ?: 0f
        val resources = HyperCarRepo.applicationResources ?: return
        val text = cue.clusterBannerText(StatusStrings(resources::getString))
        val label = TextUtils.ellipsize(text, paint, (safe.width() - padding * 2 - etaWidth).coerceAtLeast(0f), TextUtils.TruncateAt.END)
        canvas.drawText(label.toString(), safe.left + padding, baseline, paint)
        if (eta != null) canvas.drawText(eta, safe.right - etaWidth, baseline, paint)
        // The source supplies map pixels, not a reliable speed limit. For the compass,
        // use only a fresh course from the current iAP2 link.
        if (options and COMPASS_USER != 0) {
            val fix = WifiIap2Bridge.vehicleLocation.value
            val course = fix?.bearingDegrees?.takeIf {
                System.nanoTime() / 1_000_000 - fix.receivedAtMillis in 0L until 10_000L
            }
            if (course != null) drawCompass(canvas, banner, course.toFloat())
        }
    }

    private fun drawCompass(canvas: android.graphics.Canvas, banner: Float, course: Float) {
        val radius = banner * 0.42f
        val x = safe.right - radius * 1.25f
        val y = safe.top + radius * 1.25f
        paint.color = panelColor
        canvas.drawCircle(x, y, radius, paint)
        paint.color = labelColor
        canvas.save()
        canvas.rotate(course, x, y)
        val arrow = Path().apply {
            moveTo(x, y - radius * 0.63f)
            lineTo(x + radius * 0.38f, y + radius * 0.39f)
            lineTo(x, y + radius * 0.18f)
            lineTo(x - radius * 0.38f, y + radius * 0.39f)
            close()
        }
        canvas.drawPath(arrow, paint)
        canvas.restore()
    }

    // Only return the sample submitted by this draw. Delayed codec callbacks may arrive after a timeout.
    private fun currentSample(timeout: Long): ByteArray? {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (!overflow) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) break
            val sample = samples.poll(remaining, TimeUnit.MILLISECONDS) ?: break
            val offset = codecClockOffset ?: (sample.pts - submittedPts).also { codecClockOffset = it }
            if (kotlin.math.abs(sample.pts - offset - submittedPts) <= 1000L) return sample.bytes
        }
        return null
    }

    fun firstSample(options: Int): ByteArray? = renderSample(false, options, 1000)

    fun clearSample(requireReady: Boolean): ByteArray? {
        fun permitted() = HyperCarRepo.instrumentMapAllowed && isCardCurrent() &&
            (mapSample() != null) == requireReady
        if (!permitted()) return null
        caster.requestSyncFrame()
        paintFrame(null)
        return currentSample(700)?.takeIf { permitted() }
    }

    fun nextSample(sync: Boolean, options: Int): ByteArray? = renderSample(sync, options, 700)

    fun lastSampleGuidance(): Long = lastSampleGuidance

    private fun renderSample(sync: Boolean, options: Int, timeout: Long): ByteArray? {
        val next = snapshot() ?: return null
        try {
            if (sync) caster.requestSyncFrame()
            paintFrame(next, options)
        } finally { next.map.recycle() }
        return currentSample(timeout)?.takeIf { mapSample()?.revision == next.guidance }
            ?.also { lastSampleGuidance = next.guidance }
    }

    override fun close() {
        try { bridge?.close() } finally { caster.stop() }
        samples.clear()
    }
}
