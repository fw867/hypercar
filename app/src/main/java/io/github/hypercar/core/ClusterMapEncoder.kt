package io.github.hypercar.core

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import io.github.hypercar.carui.DisplayRect
import io.github.hypercar.carui.InstrumentMapSource
import io.github.hypercar.carui.MapController
import io.github.hypercar.carui.MapPresentation
import io.github.hypercar.carui.MapPreview
import io.github.hypercar.carui.MapProvider
import io.github.hypercar.carui.CarReceiverUi
import io.github.hypercar.iap2.WifiIap2Bridge
import io.github.hypercar.navigation.AmapAutoNavigation
import io.github.hypercar.navigation.AmapLinkNavigation
import io.github.hypercar.navigation.AmapNavigation
import io.github.hypercar.navigation.BaiduNavigation
import io.github.hypercar.navigation.CarWithNavigation
import io.github.hypercar.navigation.NavigationCue
import io.github.hypercar.navigation.clusterBannerText
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.spike.InstrumentMapCapture
import io.github.hypercar.spike.SpikeCaster
import io.github.hypercar.spike.SpikeShell
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Dedicated type-111 AVC producer. Only verified native map displays supply pixels. */
class ClusterMapEncoder private constructor(
    private val width: Int, private val height: Int, initialSafe: DisplayRect, fps: Int,
    card: MapInput,
) : AutoCloseable {
    private interface MapInput {
        val generation: Long
        val width: Int
        val height: Int
        val hasGuidancePanel: Boolean
        val frameFloorNs: Long get() = Long.MIN_VALUE
        fun isCurrent(): Boolean
        fun verifySample(): Boolean = true
        fun gpuBridge(): CodecSurfaceBridge? = null
        fun snapshot(plan: InstrumentMapCapture): Bitmap?
        fun legacySnapshot(w: Int, h: Int) =
            InstrumentMapCapture.plan(width, height, w, h, fillBackground = false)?.let(::snapshot)
        fun acquireWrite(): Long
        fun releaseWrite(stamp: Long)
    }

    private class SelfMap(private val binding: InstrumentMapSource.Binding) : MapInput {
        override val generation get() = binding.generation
        override val width get() = binding.width
        override val height get() = binding.height
        override val hasGuidancePanel get() = binding.hasGuidancePanel
        override val frameFloorNs get() = if (binding.provider == MapProvider.BAIDU)
            BaiduNavigation.frameFloorNs(binding) else Long.MIN_VALUE
        override fun isCurrent() = MapPreview.currentInstrumentMap() === binding
        override fun verifySample() = binding.provider != MapProvider.BAIDU ||
            isCurrent() && ShizukuTools.verifyGrant() != null && isCurrent()
        override fun gpuBridge() = MapPreview.clusterGpuBridge(binding, frameFloorNs)
        override fun snapshot(plan: InstrumentMapCapture) = MapPreview.clusterMap(binding, plan)
        override fun acquireWrite() = MapPreview.acquireInstrumentMapWrite(binding)
        override fun releaseWrite(stamp: Long) = MapPreview.releaseInstrumentMapWrite(stamp)
    }

    private class CarWithMap(private val binding: CarWithInstrumentMap.Binding) : MapInput {
        val baidu get() = binding.ticket.source.xiaomiBaidu
        fun forEncoder() = CarWithInstrumentMap.forEncoder(binding)?.let(::CarWithMap)
        fun verifyWrite() = CarWithInstrumentMap.verifyWrite(binding)
        override val generation get() = binding.generation
        override val width get() = binding.ticket.source.width
        override val height get() = binding.ticket.source.height
        override val hasGuidancePanel get() = binding.ticket.source.xiaomiParent
        override fun isCurrent() = CarWithInstrumentMap.isCurrent(binding)
        override fun snapshot(plan: InstrumentMapCapture) = CarWithInstrumentMap.snapshot(binding, plan)
        override fun acquireWrite() = CarWithInstrumentMap.acquireWrite(binding)
        override fun releaseWrite(stamp: Long) = CarWithInstrumentMap.releaseWrite(stamp)
    }

    companion object {
        private val videoState = ClusterMapVideoState()
        // Keep these bits in sync with map_url_options in cluster_screen.rs.
        private const val COMPASS_USER = 0b0001
        private const val SHOW_ETA = 0b0010
        private val etaFormat = DateTimeFormatter.ofPattern("HH:mm")

        private fun observeMap(bound: Boolean) = synchronized(videoState) {
            val provider = HyperCarRepo.selfInstrumentProvider
            val routes = videoState.routesFor(HyperCarRepo.projectionOwner.value, provider)
            val now = SystemClock.elapsedRealtime()
            val gateway = HyperCarRepo.carWithInstrumentMapAllowed
            val route = when {
                gateway -> routes.carWith.update(CarWithNavigation.snapshot())
                provider == MapProvider.BAIDU -> routes.baidu.update(BaiduNavigation.snapshot(now))
                provider == MapProvider.AMAP_AUTO -> routes.autoRoute.update(AmapAutoNavigation.snapshot(now))
                else -> routes.self.update(now, AmapLinkNavigation.clusterRoute(now), AmapNavigation.clusterRoute(now))
            }
            val allowed = HyperCarRepo.instrumentMapAllowed && (!gateway || SpikeShell.mapServiceBinder != null)
            videoState.observe(route, allowed, bound, CarReceiverUi.state.value.limits.blockMapApp, gateway)
        }

        private fun currentMap(): MapInput? = when {
            HyperCarRepo.selfInstrumentMapAllowed -> MapPreview.currentInstrumentMap()?.let(::SelfMap)
            HyperCarRepo.carWithInstrumentMapAllowed -> CarWithInstrumentMap.current()?.let(::CarWithMap)
            else -> null
        }

        internal fun foregroundEntry(): Long {
            if (CarReceiverUi.state.value.limits.blockMapApp) return 0
            if (HyperCarRepo.carWithInstrumentMapAllowed) return CarWithInstrumentMap.foregroundEntry * 2
            if (!HyperCarRepo.selfInstrumentMapAllowed) return 0
            val page = MapController.touchPageStamp()
            val binding = MapPreview.currentInstrumentMap() ?: return 0
            return if (page.map && MapController.fullscreenInputActive && binding.presentation == MapPresentation.FULLSCREEN &&
                binding.displayId == MapController.fullscreenDisplayId && page == MapController.touchPageStamp())
                page.revision * 2 + 1 else 0
        }

        internal fun mapObservation(): LongArray {
            val card = currentMap()
            val map = observeMap(card?.isCurrent() == true)
            val revision = if (HyperCarRepo.carWithInstrumentMapAllowed) ShizukuTools.currentGrant?.revision else null
            return map.nativeFields(card?.generation ?: 0L, revision,
                xiaomiDisplay = map.waitingForDisplay && HyperCarRepo.xiaomiInstrumentMapSelected)
        }

        internal fun hasMapImage(cardGeneration: Long, w: Int, h: Int): Boolean {
            val card = currentMap()?.takeIf { it.generation == cardGeneration } ?: return false
            if (!card.verifySample() || !observeMap(bound = card.isCurrent()).ready) return false
            if (card.gpuBridge() != null) return true
            val image = card.legacySnapshot(w, h) ?: return false
            image.recycle()
            return observeMap(bound = card.isCurrent()).ready
        }

        internal fun permitFrame(round: Long, requireReady: Boolean, revision: Long): Boolean {
            val map = observeMap(currentMap() != null)
            return round == ClusterMapVideoState.MAP_ROUND && map.revision == revision &&
                map.ready == requireReady
        }

        // Codec enumeration can block. Do not advertise an offer from a retired grant.
        private inline fun canOfferMap(checkCodec: () -> Boolean): Boolean {
            val provider = HyperCarRepo.selfInstrumentProvider
            if (provider == MapProvider.BAIDU) {
                val grant = ShizukuTools.verifyGrant() ?: return false
                return checkCodec() && HyperCarRepo.selfInstrumentProvider == provider &&
                    ShizukuTools.verifyGrant() === grant
            }
            if (provider != null) return checkCodec()
            val access = HyperCarRepo.verifyInstrumentMapAccess() ?: return false
            return checkCodec() && HyperCarRepo.verifyInstrumentMapAccess() === access
        }

        internal fun capable(): Boolean = canOfferMap {
            runCatching {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { codec ->
                    codec.isEncoder && codec.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) } &&
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface in codec.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).colorFormats
                }
            }.getOrDefault(false)
        }

        internal fun available(width: Int, height: Int): Boolean = canOfferMap {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            }
            runCatching { MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format) != null }.getOrDefault(false)
        }

        internal fun open(w: Int, h: Int, x: Int, y: Int, sw: Int, sh: Int, fps: Int, round: Long, cardGeneration: Long): ClusterMapEncoder? {
            if (round != ClusterMapVideoState.MAP_ROUND || fps !in 1..30 || !available(w, h) ||
                sw < 64 || sh < 48 || x < 0 || y < 0 || x + sw > w || y + sh > h) return null
            val source = currentMap()?.takeIf { it.generation == cardGeneration } ?: return null
            val card = if (source is CarWithMap) source.forEncoder() ?: return null else source
            val safe = DisplayRect(x, y, sw, sh)
            val encoder = ClusterMapEncoder(w, h, safe, fps, card)
            return try {
                encoder.caster.startEncoder()
                encoder
            } catch (error: Exception) { encoder.close(); throw error }
        }
    }

    private data class Frame(val source: MapInput, val cue: NavigationCue?, val map: Bitmap,
                             val crop: Rect?, val guidance: Long, val probe: ClusterPixelProbe.Sample?)
    private val samples = ClusterMapSamples()
    private var lastSampleGuidance = 0L
    private val caster = SpikeCaster(
        width, height, fps = fps,
        bitrate = when {
            fps >= 20 -> 2_800_000
            fps > 5 -> 2_000_000
            else -> 1_200_000
        },
        tag = "CLUSTER",
        independentOutput = { bytes, pts, _ -> samples.offer(bytes, pts) },
    )
    private var bridge: CodecSurfaceBridge? = null
    @Volatile private var boundGpuBridge: CodecSurfaceBridge? = null
    private data class OverlayKey(val safe: DisplayRect, val text: String, val eta: String?, val compassDeg: Int?, val uiNight: Boolean?)
    private var overlayBitmap: Bitmap? = null
    private var overlayCanvas: android.graphics.Canvas? = null
    private var lastOverlayKey: OverlayKey? = null
    private var overlayVersion = 0L
    private var gpuFrames = 0L
    private var lastGpuSeq = -1L
    private var lastGpuOverlayVersion = -1L
    private var lastGpuCardGen = -1L
    private var lastGpuView: DisplayRect? = null
    private var lastGpuSourceSize: Pair<Int, Int>? = null
    private var lastGpuGuidance = -1L
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val compassPath = Path()
    @Volatile private var card = card
    private var layout = ClusterMapLayout(initialSafe, initialSafe)
    private data class CaptureLog(val card: Long, val view: DisplayRect, val safe: DisplayRect,
                                  val width: Int, val height: Int, val nativeCrop: Boolean, val cropLeft: Int,
                                  val scene: Long)
    private var lastCaptureLog: CaptureLog? = null
    private val pixels = ClusterPixelProbe()
    private var lastGrid = 0
    private var gridChangedAt = 0L
    private var lastGridCheckedAt = 0L
    private var lastProgressAt = 0L
    private var captureMisses = 0L
    private var codecTimeouts = 0L

    private var uiNight: Boolean? = null
    private var mapNight = false

    // Rust serializes presentation and capture on the stream's sampling path.
    fun setPresentation(x: Int, y: Int, w: Int, h: Int, uiMode: Int, mapMode: Int,
                        backgroundX: Int, backgroundY: Int, backgroundWidth: Int, backgroundHeight: Int) {
        require(w in 64..width && h in 48..height && x in 0..width - w && y in 0..height - h)
        val safe = DisplayRect(x, y, w, h)
        val view = if (backgroundWidth == 0 && backgroundHeight == 0) {
            safe
        } else {
            require(backgroundWidth in w..width && backgroundHeight in h..height &&
                backgroundX in 0..minOf(x, width - backgroundWidth) &&
                backgroundY in 0..minOf(y, height - backgroundHeight) &&
                x + w <= backgroundX + backgroundWidth && y + h <= backgroundY + backgroundHeight)
            DisplayRect(backgroundX, backgroundY, backgroundWidth, backgroundHeight)
        }
        layout = ClusterMapLayout(view, safe)
        uiNight = when (uiMode) { 0 -> false; 1 -> true; else -> null }
        if (mapNight != (mapMode == 1)) pixels.reset()
        mapNight = mapMode == 1
    }

    private val panelColor get() = if (uiNight == false) 0xEAF4F7F9.toInt() else 0xEA10232B.toInt()
    private val labelColor get() = if (uiNight == false) 0xFF13242C.toInt() else Color.WHITE

    // The Rust sampler rebinds between writes. Both bindings must use the same source's write lock.
    fun rebindCard(generation: Long): Boolean {
        val next = currentMap() ?: return false
        if (next.generation != generation || next.javaClass != card.javaClass || !next.isCurrent()) return false
        pixels.reset()
        card = next
        return true
    }

    fun isCardCurrent(): Boolean = card.isCurrent()

    // rebindCard only accepts the same source class for this encoder's lifetime.
    fun needsCardVerification(): Boolean = card is CarWithMap

    // Card rebinding can switch between AMap and Baidu without replacing this encoder.
    fun baiduWindowRequired(): Boolean = (card as? CarWithMap)?.baidu == true

    fun verifyCardWrite(): Boolean {
        val source = card as? CarWithMap ?: return false
        return source.verifyWrite() && card === source
    }

    fun acquireCardWrite(): Long = card.acquireWrite()

    fun releaseCardWrite(stamp: Long) = card.releaseWrite(stamp)

    private fun mapSample(source: MapInput = card) =
        if (card === source && source.isCurrent()) observeMap(bound = true).takeIf { it.ready } else null

    // Observe only the visible base map, before rendering any changing turn or ETA text.
    // A static grid is diagnostic only. It must never suppress a stationary map.
    private fun observeGrid(map: Bitmap, crop: Rect?, changedSource: Boolean, probe: ClusterPixelProbe.Sample?) {
        val now = SystemClock.elapsedRealtime()
        if (probe == null && !changedSource && lastGridCheckedAt != 0L && now - lastGridCheckedAt < 1_000L) return
        lastGridCheckedAt = now
        val left = crop?.left ?: 0
        val top = crop?.top ?: 0
        val w = crop?.width() ?: map.width
        val h = crop?.height() ?: map.height
        var grid = 1
        for (y in 1..6) for (x in 1..8) {
            val pixel = map.getPixel(left + x * w / 9, top + y * h / 7)
            grid = 31 * grid + pixel
            probe?.source?.add(Color.red(pixel), Color.green(pixel), Color.blue(pixel))
        }
        if (changedSource || grid != lastGrid) gridChangedAt = now
        lastGrid = grid
    }

    private fun snapshot(): Frame? {
        val source = card
        val before = mapSample(source) ?: return null
        val areaWidth = layout.view.width
        val areaHeight = layout.view.height
        val fullscreenGuidance = source.hasGuidancePanel && before.routeActive
        val beganAt = SystemClock.elapsedRealtime()
        val plan = layout.capture(source.width, source.height, fullscreenGuidance) ?: return null
        val native = source.snapshot(plan)
        val fallback = if (native == null && source.isCurrent()) plan.fallback(source.width, source.height) else null
        val map = native ?: fallback?.let(source::snapshot) ?: return null
        if (mapSample(source)?.revision == before.revision) {
            // Only the legacy capture contains the full display. Never crop the native sample twice.
            val crop = fallback?.visibleCrop(map.width, map.height)?.let {
                Rect(it.x, it.y, it.right, it.bottom)
            }
            val capture = CaptureLog(source.generation, layout.view, layout.safe, map.width, map.height,
                native != null, crop?.left ?: plan.left, before.sceneRevision)
            val enabled = source is CarWithMap && HyperCarRepo.instrumentPixelDiagnostics
            if (!enabled || lastCaptureLog != capture) pixels.reset()
            val probe = if (enabled) pixels.begin(SystemClock.elapsedRealtime(), layout) else null
            observeGrid(map, crop, lastCaptureLog != capture, probe)
            if (lastCaptureLog != capture) {
                lastCaptureLog = capture
                HyperCarRepo.log("CLUSTER: map sample card=${capture.card} area=${areaWidth}x$areaHeight " +
                    "sample=${map.width}x${map.height} nativeCrop=${capture.nativeCrop} " +
                    "source=${source.width}x${source.height} crop=(${plan.left},${plan.top},${plan.width},${plan.height}) " +
                    "fallbackCrop=${crop?.toShortString() ?: "none"} fullscreenGuidance=$fullscreenGuidance routeActive=${before.routeActive} " +
                    "bannerTop=${layout.bannerTop.toInt()} bannerHeight=${layout.bannerHeight.toInt()} " +
                    "elapsed=${SystemClock.elapsedRealtime() - beganAt}ms")
            }
            // The CarWith turn and AMap Link trip can outlive the switch to a Baidu
            // window. Only its pixels have been verified, never overlay that old trip.
            val cue = before.cue.takeUnless { source is CarWithMap && source.baidu }
            return Frame(source, cue, map, crop, before.revision, probe)
        }
        map.recycle()
        return null
    }

    private fun ensureCanvasBridge(): CodecSurfaceBridge {
        val outSurface = checkNotNull(caster.encoderSurface)
        boundGpuBridge?.let {
            it.detachClusterSurface(outSurface)
            boundGpuBridge = null
        }
        return bridge ?: CodecSurfaceBridge(outSurface, width, height, width, height).also { bridge = it }
    }

    private fun prepareOverlay(cue: NavigationCue?, options: Int): Pair<Bitmap?, Long> {
        if (cue == null) return null to 0L
        val resources = HyperCarRepo.applicationResources ?: return null to 0L
        val eta = cue.estimatedArrivalEpochSeconds?.takeIf { it > 0 && options and SHOW_ETA != 0 }?.let {
            runCatching { Instant.ofEpochSecond(it).atZone(ZoneId.systemDefault()).format(etaFormat) }.getOrNull()
        }
        val text = cue.clusterBannerText(StatusStrings(resources::getString))
        val compassDeg = if (options and COMPASS_USER != 0) {
            val fix = WifiIap2Bridge.vehicleLocation.value
            fix?.bearingDegrees?.takeIf {
                System.nanoTime() / 1_000_000 - fix.receivedAtMillis in 0L until 10_000L
            }?.let { ((it.toInt() % 360 + 360) % 360) / 2 * 2 }
        } else null
        val key = OverlayKey(layout.safe, text, eta, compassDeg, uiNight)
        val bmp = overlayBitmap ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
            overlayBitmap = it
            overlayCanvas = android.graphics.Canvas(it)
        }
        if (lastOverlayKey != key) {
            bmp.eraseColor(Color.TRANSPARENT)
            val canvas = checkNotNull(overlayCanvas)
            val save = canvas.save()
            val safe = layout.safe.toRectF()
            canvas.clipRect(safe)
            paint.color = panelColor
            val banner = layout.bannerHeight
            canvas.drawRect(safe.left, layout.bannerTop, safe.right, layout.bannerBottom, paint)
            paint.color = labelColor
            val fit = layout.fitBanner(text, eta) { value, size ->
                paint.textSize = size
                paint.measureText(value)
            }
            paint.textSize = fit.size
            val baseline = layout.bannerTop + banner * 0.5f - (paint.ascent() + paint.descent()) / 2
            val label = TextUtils.ellipsize(text, paint, fit.labelWidth, TextUtils.TruncateAt.END)
            canvas.drawText(label.toString(), safe.left + fit.padding, baseline, paint)
            if (eta != null) canvas.drawText(eta, fit.etaX, baseline, paint)
            if (compassDeg != null) drawCompass(canvas, safe, compassDeg.toFloat())
            canvas.restoreToCount(save)
            lastOverlayKey = key
            overlayVersion++
        }
        return bmp to overlayVersion
    }

    private fun renderSampleViaGpu(
        source: MapInput,
        before: ClusterMapVideoState.Observation,
        sync: Boolean,
        options: Int,
        timeout: Long,
    ): ByteArray? {
        val gpu = source.gpuBridge() ?: return null
        val outSurface = caster.encoderSurface?.takeIf { it.isValid } ?: return null
        val fullscreenGuidance = source.hasGuidancePanel && before.routeActive
        val plan = layout.capture(source.width, source.height, fullscreenGuidance) ?: return null
        val bounds = layout.view
        val scale = maxOf(bounds.width.toFloat() / plan.width, bounds.height.toFloat() / plan.height)
        val visW = bounds.width / scale
        val visH = bounds.height / scale
        val visLeft = plan.left + (plan.width - visW) * 0.5f
        val visTop = plan.top + (plan.height - visH) * 0.5f
        val u0 = (visLeft / source.width).coerceIn(0f, 1f)
        val u1 = ((visLeft + visW) / source.width).coerceIn(0f, 1f)
        val v0 = (visTop / source.height).coerceIn(0f, 1f)
        val v1 = ((visTop + visH) / source.height).coerceIn(0f, 1f)
        // Release any fallback Canvas EGLSurface before attaching the shared map EGLContext to outSurface.
        bridge?.let {
            it.close()
            bridge = null
        }
        if (boundGpuBridge !== gpu) {
            boundGpuBridge?.detachClusterSurface(outSurface)
            boundGpuBridge = gpu
            lastGpuSeq = -1L
        }
        var currentObs = before
        var (overlayBmp, ovVer) = prepareOverlay(currentObs.cue, options)
        val sourceSize = source.width to source.height
        if (!sync && lastGpuSeq >= 0L &&
            gpu.mapFrameSeq() == lastGpuSeq &&
            ovVer == lastGpuOverlayVersion &&
            source.generation == lastGpuCardGen &&
            bounds == lastGpuView &&
            sourceSize == lastGpuSourceSize &&
            currentObs.revision == lastGpuGuidance
        ) {
            // Static map: sleep until a new map OES frame arrives, capped at ~2fps keepalive.
            gpu.awaitNextMapFrame(lastGpuSeq, 450L)
            currentObs = mapSample(source) ?: return null
            if (!gpu.hasLiveMapFrame(source.frameFloorNs)) return null
            val refreshed = prepareOverlay(currentObs.cue, options)
            overlayBmp = refreshed.first
            ovVer = refreshed.second
        }
        val frameSeq = gpu.mapFrameSeq()
        if (sync) caster.requestSyncFrame()
        val pts = System.nanoTime() / 1000
        samples.begin(pts)
        val drawn = gpu.renderClusterFrame(
            output = outSurface,
            ptsUs = pts,
            targetWidth = width,
            targetHeight = height,
            viewX = bounds.x,
            viewY = bounds.y,
            viewW = bounds.width,
            viewH = bounds.height,
            cropU0 = u0,
            cropV0 = v0,
            cropU1 = u1,
            cropV1 = v1,
            overlay = overlayBmp,
            overlayVersion = ovVer,
            clusterMapNight = mapNight,
            frameFloorNs = source.frameFloorNs,
        )
        if (!drawn) {
            samples.clear()
            gpu.detachClusterSurface(outSurface)
            if (boundGpuBridge === gpu) boundGpuBridge = null
            lastGpuSeq = -1L
            return null
        }
        val bytes = samples.await(timeout) ?: run { codecTimeouts++; return null }
        if (mapSample(source)?.revision != currentObs.revision) return null
        lastSampleGuidance = currentObs.revision
        lastGpuSeq = frameSeq
        lastGpuOverlayVersion = ovVer
        lastGpuCardGen = source.generation
        lastGpuView = bounds
        lastGpuSourceSize = sourceSize
        lastGpuGuidance = currentObs.revision
        gpuFrames++
        val capture = CaptureLog(source.generation, layout.view, layout.safe, plan.width, plan.height,
            nativeCrop = true, cropLeft = plan.left, scene = currentObs.sceneRevision)
        if (lastCaptureLog != capture) {
            lastCaptureLog = capture
            HyperCarRepo.log("CLUSTER: gpu zero-copy card=${capture.card} area=${bounds.width}x${bounds.height} " +
                "source=${source.width}x${source.height} crop=(${plan.left},${plan.top},${plan.width},${plan.height}) " +
                "fullscreenGuidance=$fullscreenGuidance routeActive=${currentObs.routeActive}")
        }
        return bytes
    }

    private fun paintFrame(frame: Frame?, options: Int = 0): Boolean {
        val compositor = ensureCanvasBridge()
        val pts = System.nanoTime() / 1000
        samples.begin(pts)
        val drawn = compositor.renderFreshCanvas(pts, frame?.probe) { canvas ->
            canvas.drawColor(Color.BLACK)
            if (frame != null) drawMap(canvas, frame, options)
        }
        if (!drawn) samples.clear()
        return drawn
    }

    private fun DisplayRect.toRectF() = RectF(x.toFloat(), y.toFloat(), right.toFloat(), bottom.toFloat())

    private fun drawMap(canvas: android.graphics.Canvas, frame: Frame, options: Int) {
        val map = frame.map
        val bounds = layout.view.toRectF()
        val mapWidth = frame.crop?.width() ?: map.width
        val mapHeight = frame.crop?.height() ?: map.height
        val scale = maxOf(bounds.width() / mapWidth, bounds.height() / mapHeight)
        val halfWidth = mapWidth * scale / 2f
        val halfHeight = mapHeight * scale / 2f
        frame.probe?.let { probe ->
            // Invert the same centered crop used by drawBitmap, including legacy full-display captures.
            val y = ((probe.y + 0.5f - bounds.centerY() + halfHeight) / scale).toInt().coerceIn(0, mapHeight - 1)
            for (i in 1..8) {
                val x = ((bounds.width() * (i / 9f - 0.5f) + halfWidth) / scale).toInt().coerceIn(0, mapWidth - 1)
                val pixel = map.getPixel((frame.crop?.left ?: 0) + x, (frame.crop?.top ?: 0) + y)
                probe.sourceRow.add(Color.red(pixel), Color.green(pixel), Color.blue(pixel))
            }
        }
        val mapClip = canvas.save()
        canvas.clipRect(bounds)
        paint.color = Color.WHITE
        canvas.drawBitmap(map, frame.crop, RectF(bounds.centerX() - halfWidth, bounds.centerY() - halfHeight,
            bounds.centerX() + halfWidth, bounds.centerY() + halfHeight), paint)
        if (mapNight) canvas.drawARGB(clusterMapShade(mapNight), 0, 0, 0)
        canvas.restoreToCount(mapClip)
        val cue = frame.cue ?: return
        val safe = layout.safe.toRectF()
        canvas.clipRect(safe)
        paint.color = panelColor
        val banner = layout.bannerHeight
        canvas.drawRect(safe.left, layout.bannerTop, safe.right, layout.bannerBottom, paint)
        paint.color = labelColor
        val eta = cue.estimatedArrivalEpochSeconds?.takeIf { it > 0 && options and SHOW_ETA != 0 }?.let {
            runCatching { Instant.ofEpochSecond(it).atZone(ZoneId.systemDefault()).format(etaFormat) }.getOrNull()
        }
        val resources = HyperCarRepo.applicationResources ?: return
        val text = cue.clusterBannerText(StatusStrings(resources::getString))
        val fit = layout.fitBanner(text, eta) { value, size ->
            paint.textSize = size
            paint.measureText(value)
        }
        paint.textSize = fit.size
        val baseline = layout.bannerTop + banner * 0.5f - (paint.ascent() + paint.descent()) / 2
        val label = TextUtils.ellipsize(text, paint, fit.labelWidth, TextUtils.TruncateAt.END)
        canvas.drawText(label.toString(), safe.left + fit.padding, baseline, paint)
        if (eta != null) canvas.drawText(eta, fit.etaX, baseline, paint)
        // The source supplies map pixels, not a reliable speed limit. For the compass,
        // use only a fresh course from the current iAP2 link.
        if (options and COMPASS_USER != 0) {
            val fix = WifiIap2Bridge.vehicleLocation.value
            val course = fix?.bearingDegrees?.takeIf {
                System.nanoTime() / 1_000_000 - fix.receivedAtMillis in 0L until 10_000L
            }
            if (course != null) drawCompass(canvas, safe, course.toFloat())
        }
    }

    private fun drawCompass(canvas: android.graphics.Canvas, safe: RectF, course: Float) {
        val radius = layout.compassRadius
        val x = safe.right - radius * 1.25f
        val y = layout.compassY
        paint.color = panelColor
        canvas.drawCircle(x, y, radius, paint)
        paint.color = labelColor
        canvas.save()
        canvas.rotate(course, x, y)
        compassPath.reset()
        compassPath.moveTo(x, y - radius * 0.63f)
        compassPath.lineTo(x + radius * 0.38f, y + radius * 0.39f)
        compassPath.lineTo(x, y + radius * 0.18f)
        compassPath.lineTo(x - radius * 0.38f, y + radius * 0.39f)
        compassPath.close()
        canvas.drawPath(compassPath, paint)
        canvas.restore()
    }

    fun firstSample(options: Int): ByteArray? = renderSample(false, options, 1000)

    fun clearSample(requireReady: Boolean): ByteArray? {
        pixels.reset()
        fun permitted() = HyperCarRepo.instrumentMapAllowed && card.verifySample() && isCardCurrent() &&
            (mapSample() != null) == requireReady
        if (!permitted()) return null
        caster.requestSyncFrame()
        if (!paintFrame(null)) return null
        return samples.await(700)?.takeIf { permitted() }
    }

    fun nextSample(sync: Boolean, options: Int): ByteArray? = renderSample(sync, options, 700)

    fun lastSampleGuidance(): Long = lastSampleGuidance

    private fun renderSample(sync: Boolean, options: Int, timeout: Long): ByteArray? {
        val source = card
        if (!source.verifySample()) return null
        val before = mapSample(source)
        val now = SystemClock.elapsedRealtime()
        if (lastProgressAt == 0L) lastProgressAt = now
        if (before != null) {
            if (options and SHOW_ETA != 0) BaiduNavigation.requestTrip(before.cue)
            val gpuBytes = renderSampleViaGpu(source, before, sync, options, timeout)
            if (gpuBytes != null) {
                if (now - lastProgressAt >= 15_000L) {
                    lastProgressAt = now
                    HyperCarRepo.log("CLUSTER: source progress card=${card.generation} mode=gpu_zero_copy " +
                        "gpu_frames=$gpuFrames capture_misses=$captureMisses codec_timeouts=$codecTimeouts discarded_callbacks=${samples.discarded}")
                }
                return gpuBytes.takeIf { source.verifySample() }
            }
        }
        val next = snapshot()
        if (next == null) {
            captureMisses++
            pixels.reset()
        }
        if (now - lastProgressAt >= 15_000L) {
            lastProgressAt = now
            val gridAge = if (next == null) -1L else now - gridChangedAt
            HyperCarRepo.log("CLUSTER: source progress card=${card.generation} grid_unchanged_ms=$gridAge " +
                "gpu_frames=$gpuFrames capture_misses=$captureMisses codec_timeouts=$codecTimeouts discarded_callbacks=${samples.discarded}")
        }
        if (next == null) return null
        try {
            if (sync) caster.requestSyncFrame()
            if (!paintFrame(next, options)) return null
        } finally { next.map.recycle() }
        val bytes = samples.await(timeout) ?: run { codecTimeouts++; return null }
        if (!next.source.verifySample() || mapSample(next.source)?.revision != next.guidance) return null
        if (next.probe != null && HyperCarRepo.instrumentPixelDiagnostics) {
            pixels.record(next.probe)?.let { report ->
                HyperCarRepo.log("CLUSTER-PIXELS: card=${next.source.generation} scene=${lastCaptureLog?.scene} night=$mapNight " +
                    "guidance=${next.guidance} encoded=${bytes.size}B $report")
            }
        }
        lastSampleGuidance = next.guidance
        return bytes
    }

    override fun close() {
        val outSurface = caster.encoderSurface
        if (outSurface != null) {
            boundGpuBridge?.detachClusterSurface(outSurface)
        }
        boundGpuBridge = null
        overlayBitmap?.recycle()
        overlayBitmap = null
        overlayCanvas = null
        lastOverlayKey = null
        try { bridge?.close() } finally { caster.stop() }
        bridge = null
        samples.clear()
    }
}
