package io.github.hypercar.core

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.SystemClock
import io.github.hypercar.carui.DisplayRect
import io.github.hypercar.carui.CarUiCaster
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
import io.github.hypercar.settings.InstrumentCrop
import io.github.hypercar.settings.SettingsStore
import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.spike.InstrumentMapCapture
import io.github.hypercar.spike.CarPlusFrameMemory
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
        val cropRegion: InstrumentCrop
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
        override val cropRegion = InstrumentCrop.select(binding.presentation == MapPresentation.FULLSCREEN)
        val phoneUCarDpi = binding.phoneUCarDpi
        val splitCard = binding.presentation == MapPresentation.CARD && CarUiCaster.splitDesktop
        override val generation get() = binding.generation
        override val width get() = binding.width
        override val height get() = binding.height
        override val hasGuidancePanel get() = binding.hasGuidancePanel
        override val frameFloorNs get() = maxOf(binding.access?.frameFloorNs ?: Long.MIN_VALUE,
            if (binding.provider == MapProvider.BAIDU) BaiduNavigation.frameFloorNs(binding) else Long.MIN_VALUE)
        override fun isCurrent() = MapPreview.currentInstrumentMap() === binding
        override fun verifySample() = !binding.provider.needsMapTaskCheck ||
            isCurrent() && ShizukuTools.verifyGrant() != null && isCurrent()
        fun verifyGpuTask(): Boolean {
            if (!binding.provider.needsMapTaskCheck) return true
            val access = binding.access ?: return false
            if (!binding.gpuAllowed || !isCurrent()) return false
            val started = System.nanoTime()
            val task = SpikeShell.currentInstrumentTask(binding.displayId, binding.provider.id)
            return isCurrent() && access.verifyTask(task, started, System.nanoTime())
        }
        override fun gpuBridge() = if (verifyGpuTask()) MapPreview.clusterGpuBridge(binding, frameFloorNs) else null
        override fun snapshot(plan: InstrumentMapCapture) = MapPreview.clusterMap(binding, plan)
        override fun acquireWrite() = MapPreview.acquireInstrumentMapWrite(binding)
        override fun releaseWrite(stamp: Long) = MapPreview.releaseInstrumentMapWrite(stamp)
    }

    private class CarWithMap(private val binding: CarWithInstrumentMap.Binding) : MapInput {
        val provider = binding.ticket.source.mapProvider
        val baidu = binding.ticket.source.xiaomiBaidu
        val contentWindow = binding.ticket.source.let { it.contentWindow || it.systemMapWindow }
        val baiduMapDpi = binding.ticket.source.baiduMapDpi
        override val cropRegion get() = binding.cropRegion
        val xiaomi = binding.ticket.source.boundXiaomiWindow
        val fastAmap get() = binding.ticket.source.fastAmapCapture
        val carPlus get() = binding.ticket.source.boundCarPlusMap
        @Volatile private var memory: CarPlusFrameMemory? = null
        private var captureReleased = false
        fun releaseCapture() {
            synchronized(this) {
                captureReleased = true
                memory.also { memory = null }
            }?.close()
        }
        val carPlusDpi get() = binding.ticket.source.carPlusDpi
        fun forEncoder() = CarWithInstrumentMap.forEncoder(binding)?.let(::CarWithMap)
        fun verifyWrite() = CarWithInstrumentMap.verifyWrite(binding)
        override val generation get() = binding.generation
        override val width get() = binding.ticket.source.width
        override val height get() = binding.ticket.source.height
        override val hasGuidancePanel get() = binding.ticket.source.xiaomiParent
        override fun isCurrent() = CarWithInstrumentMap.isCurrent(binding)
        override fun snapshot(plan: InstrumentMapCapture) = CarWithInstrumentMap.snapshot(binding, plan)
        fun captureCarPlus(plan: InstrumentMapCapture, onWindowLost: () -> Unit): Bitmap? {
            // Readiness and legacy full-source checks remain one-shot. Native
            // captures are serialized and own their slot only until rebind/close.
            val slot = if (!plan.fillBackground) null else memory ?: synchronized(this) {
                // A late sampler must not recreate the retired window's slot.
                if (captureReleased) return null
                memory ?: CarPlusFrameMemory {
                    android.os.SharedMemory.create("hypercar-carplus-map", it)
                }.also { memory = it }
            }
            return CarWithInstrumentMap.snapshot(binding, plan, slot, onWindowLost)
        }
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
                provider == MapProvider.AMAP -> routes.self.update(now, AmapLinkNavigation.clusterRoute(now), AmapNavigation.clusterRoute(now))
                else -> routes.imageOnly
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
                projectedDisplay = map.waitingForDisplay && HyperCarRepo.projectedInstrumentMapSelected,
                contentWindow = card is CarWithMap && card.contentWindow)
        }

        internal fun hasMapImage(cardGeneration: Long, w: Int, h: Int): Boolean {
            val card = currentMap()?.takeIf { it.generation == cardGeneration } ?: return false
            if (!card.verifySample() || !observeMap(bound = card.isCurrent()).ready) return false
            if (card.gpuBridge() != null) return true
            // This readiness check uses the bounded legacy buffer, not the actual output size.
            val image = card.legacySnapshot(w.coerceIn(64, InstrumentMapCapture.LEGACY_WIDTH),
                h.coerceIn(48, InstrumentMapCapture.LEGACY_HEIGHT)) ?: return false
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
            if (provider?.needsMapTaskCheck == true) {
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
            val safe = DisplayRect(x, y, sw, sh)
            if (round != ClusterMapVideoState.MAP_ROUND || fps !in 1..30 ||
                clusterViewport(w, h, safe) == null || !available(w, h)) return null
            val source = currentMap()?.takeIf { it.generation == cardGeneration } ?: return null
            val card = if (source is CarWithMap) source.forEncoder() ?: return null else source
            val encoder = ClusterMapEncoder(w, h, safe, fps, card)
            return try {
                encoder.caster.startEncoder()
                encoder
            } catch (error: Exception) { encoder.close(); throw error }
        }
    }

    private data class Frame(val source: MapInput, val cue: NavigationCue?, val map: Bitmap, val placement: ClusterMapLayout.Placement,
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
    private val overlays = ClusterGuidance()
    private val performance = ClusterMapPerformance()
    private var gpuFrames = 0L
    private var lastGpuSeq = -1L
    private var lastGpuOverlayVersion = -1L
    private var lastGpuCardGen = -1L
    private var lastGpuLayout: ClusterMapLayout? = null
    private var lastGpuNight = false
    private var lastGpuWidth = 0
    private var lastGpuHeight = 0
    private var lastGpuGuidance = -1L
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    @Volatile private var card = card
    @Volatile private var closed = false
    @Volatile private var layout = ClusterMapLayout(requireNotNull(clusterViewport(width, height, initialSafe)), initialSafe)
    private data class CaptureLog(val card: Long, val view: DisplayRect, val safe: DisplayRect,
                                  val width: Int, val height: Int, val nativeCrop: Boolean, val cropLeft: Int,
                                  val cropTop: Int, val scene: Long, val gpu: Boolean = false, val cropSteps: Int = 0)
    private var lastCaptureLog: CaptureLog? = null
    private val pixels = ClusterPixelProbe()
    private var lastGrid = 0
    private var gridChangedAt = 0L
    private var lastGridCheckedAt = 0L
    private var captureMisses = 0L
    private var codecTimeouts = 0L

    private var uiNight: Boolean? = null
    private var mapNight = false

    // Rust serializes presentation and capture on the stream's sampling path.
    fun setPresentation(x: Int, y: Int, w: Int, h: Int, uiMode: Int, mapMode: Int,
                        backgroundX: Int, backgroundY: Int, backgroundWidth: Int, backgroundHeight: Int) {
        val safe = DisplayRect(x, y, w, h)
        val background = if (backgroundWidth == 0 && backgroundHeight == 0) null
            else DisplayRect(backgroundX, backgroundY, backgroundWidth, backgroundHeight)
        val view = requireNotNull(clusterViewport(width, height, safe, background))
        if (layout.view != view || layout.safe != safe) layout = ClusterMapLayout(view, safe)
        uiNight = when (uiMode) { 0 -> false; 1 -> true; else -> null }
        if (mapNight != (mapMode == 1)) pixels.reset()
        mapNight = mapMode == 1
    }

    // The Rust sampler rebinds between writes. Both bindings must use the same source's write lock.
    fun rebindCard(generation: Long): Boolean {
        val next = currentMap() ?: return false
        if (next.generation != generation || next.javaClass != card.javaClass || !next.isCurrent()) return false
        pixels.reset()
        val previous = card
        card = next
        (previous as? CarWithMap)?.releaseCapture()
        return true
    }

    fun isCardCurrent(): Boolean = card.isCurrent()

    // rebindCard only accepts the same source class for this encoder's lifetime.
    fun needsCardVerification(): Boolean = card is CarWithMap

    // A different map layer can be rebound without replacing this encoder.
    fun contentWindowRequired(): Boolean = (card as? CarWithMap)?.contentWindow == true

    fun isCarWithAmap(): Boolean = (card as? CarWithMap)?.fastAmap == true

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

    private fun ucarInset(source: MapInput, active: Boolean): Float {
        if (!HyperCarRepo.bmwId85InstrumentSession) return 0f
        return when {
            source is SelfMap -> layout.phoneUCarInset(source.width, source.height, source.phoneUCarDpi, active, source.splitCard)
            source is CarWithMap && source.carPlus -> layout.carPlusInset(source.width, source.height, source.carPlusDpi, active)
            else -> 0f
        }
    }

    private fun beginProbe(capture: CaptureLog, sync: Boolean): ClusterPixelProbe.Sample? {
        val enabled = HyperCarRepo.instrumentPixelDiagnostics
        if (!enabled || lastCaptureLog != capture) pixels.reset()
        if (!enabled) return null
        return pixels.begin(SystemClock.elapsedRealtime(), layout, gpu = capture.gpu, sync = sync)
    }

    private fun logProbe(probe: ClusterPixelProbe.Sample?, source: MapInput, guidance: Long, size: Int) {
        if (probe == null || !HyperCarRepo.instrumentPixelDiagnostics) return
        pixels.record(probe)?.let { report ->
            HyperCarRepo.log("CLUSTER-PIXELS: card=${source.generation} scene=${lastCaptureLog?.scene} night=$mapNight " +
                "guidance=$guidance encoded=${size}B gpu=${probe.gpu} $report")
        }
    }

    private fun snapshot(sync: Boolean): Frame? {
        val source = card
        val observation = mapSample(source) ?: return null
        val projected = source as? CarWithMap
        val baidu = projected?.baidu == true
        val before = observation.forCarWithWindow(projected != null && projected.provider != MapProvider.AMAP)
        performance.source(source.generation, before.sceneRevision)
        val areaWidth = layout.view.width
        val areaHeight = layout.view.height
        val beganAt = SystemClock.elapsedRealtime()
        val carPlus = source is CarWithMap && source.carPlus
        val alignProjected = (carPlus || projected?.xiaomi == true) &&
            source.width > source.height && HyperCarRepo.bmwId85InstrumentSession
        val region = source.cropRegion
        val steps = SettingsStore.instrumentCrop(region)
        val calibrated = alignProjected && projected?.xiaomi == true && layout.safe.width < layout.view.width
        val fullscreenGuidance = !calibrated && source.hasGuidancePanel && before.routeActive
        val guiding = if (baidu) observation.routeActive && BaiduNavigation.carWithGuiding else before.routeActive
        val inset = if (calibrated)
            layout.carWithInset(source.width, source.height, region, projected.provider, projected.baiduMapDpi, guiding)
        else ucarInset(source, before.routeActive)
        val plan = layout.capture(source.width, source.height, fullscreenGuidance, before.routeActive, inset, steps) ?: return null
        val traceAmap = source is CarWithMap && source.fastAmap
        val start = if (traceAmap) System.nanoTime() else 0L
        var windowLost = false
        val native = if (projected != null && carPlus) projected.captureCarPlus(plan) { windowLost = true }
            else source.snapshot(plan)
        if (traceAmap) performance.amapSnapshot(false, System.nanoTime() - start, native != null, carPlus)
        // A concurrent discovery may protect a renewed ticket from retirement.
        // An explicit mismatch still invalidates this attempt, including a full-size retry.
        val fallback = if (native == null && !windowLost && source.isCurrent()) plan.fallback(source.width, source.height) else null
        val map = native ?: fallback?.let {
            val retryAt = if (traceAmap) System.nanoTime() else 0L
            val image = source.snapshot(it)
            if (traceAmap) performance.amapSnapshot(true, System.nanoTime() - retryAt, image != null, carPlus)
            image
        } ?: return null
        if (mapSample(source)?.revision == before.revision) {
            // Only the legacy capture contains the full display. Never crop the native sample twice.
            val fallbackArea = fallback?.visibleCrop(map.width, map.height)
            val crop = fallbackArea?.let {
                Rect(it.x, it.y, it.right, it.bottom)
            }
            val capture = CaptureLog(source.generation, layout.view, layout.safe, map.width, map.height,
                native != null, crop?.left ?: plan.left, crop?.top ?: plan.top, before.sceneRevision, cropSteps = steps)
            val probe = beginProbe(capture, sync)
            observeGrid(map, crop, lastCaptureLog != capture, probe)
            val placement = layout.placement(plan, source.width, source.height, fullscreenGuidance, before.routeActive, inset,
                alignProjected = alignProjected, trimSteps = steps)
            if (lastCaptureLog != capture) {
                lastCaptureLog = capture
                val alignment = if (alignProjected) {
                    val adjusted = layout.trimmedInset(source.width, source.width - plan.width, fullscreenGuidance, inset, steps)
                    val detail = if (carPlus) "carPlusDpi=${source.carPlusDpi ?: "unknown"}"
                        else "guiding=$guiding markerRatio=${.5f + adjusted / (2f * source.width)}"
                    " $detail " + layout.projectedAlignment(plan, source.width, adjusted, placement, map.width, map.height, fallbackArea)
                } else ""
                HyperCarRepo.log("CLUSTER: map sample card=${capture.card} area=${areaWidth}x$areaHeight " +
                    "sample=${map.width}x${map.height} nativeCrop=${capture.nativeCrop} " +
                    "source=${source.width}x${source.height} crop=(${plan.left},${plan.top},${plan.width},${plan.height}) " +
                    "fallbackCrop=${crop?.toShortString() ?: "none"} zoom=${placement.zoom} ucarInset=$inset fullscreenGuidance=$fullscreenGuidance routeActive=${before.routeActive} " +
                    "overlayAllowed=${layout.showGuidanceOverlay} bannerTop=${layout.bannerTop.toInt()} bannerHeight=${layout.bannerHeight.toInt()} " +
                    "elapsed=${SystemClock.elapsedRealtime() - beganAt}ms region=$region trimPct=${steps / 2f}$alignment")
            }
            return Frame(source, before.cue, map, placement, crop, before.revision, probe)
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

    private fun prepareOverlay(cue: NavigationCue?, options: Int) {
        val resources = HyperCarRepo.applicationResources
        if (!layout.showGuidanceOverlay || cue == null || resources == null) {
            overlays.update(null)
            return
        }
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
        overlays.update(ClusterGuidanceKey(layout, text, eta, compassDeg, uiNight))
    }

    private fun renderSampleViaGpu(
        source: MapInput,
        before: ClusterMapVideoState.Observation,
        sync: Boolean,
        options: Int,
        timeout: Long,
    ): ByteArray? {
        val captureAt = System.nanoTime()
        val gpu = source.gpuBridge() ?: return null
        val floor = source.frameFloorNs
        performance.capture(System.nanoTime() - captureAt, viaGpu = true)
        val outSurface = caster.encoderSurface?.takeIf { it.isValid } ?: return null
        var composeAt = System.nanoTime()
        var prepNs = 0L
        val bounds = layout.view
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
        prepareOverlay(currentObs.cue, options)
        if (!sync && lastGpuSeq >= 0L &&
            lastCaptureLog?.cropSteps == SettingsStore.instrumentCrop(source.cropRegion) &&
            gpu.mapFrameSeq() == lastGpuSeq &&
            overlays.revision == lastGpuOverlayVersion &&
            source.generation == lastGpuCardGen &&
            layout === lastGpuLayout && mapNight == lastGpuNight &&
            source.width == lastGpuWidth && source.height == lastGpuHeight &&
            currentObs.revision == lastGpuGuidance
        ) {
            // Keep intentional waits out of capture and composition latency.
            val waitAt = System.nanoTime()
            prepNs = waitAt - composeAt
            gpu.awaitNextMapFrame(lastGpuSeq, 450L)
            composeAt = System.nanoTime()
            performance.mapWait(composeAt - waitAt)
            currentObs = mapSample(source) ?: return null
            performance.source(source.generation, currentObs.sceneRevision)
            if (!gpu.hasLiveMapFrame(source.frameFloorNs)) return null
            prepareOverlay(currentObs.cue, options)
        }
        // A route may start or end while waiting for an otherwise static map.
        val steps = SettingsStore.instrumentCrop(source.cropRegion)
        val fullscreenGuidance = source.hasGuidancePanel && currentObs.routeActive
        val inset = ucarInset(source, currentObs.routeActive)
        val plan = layout.capture(source.width, source.height, fullscreenGuidance, currentObs.routeActive, inset, steps) ?: return null
        val placement = layout.placement(plan, source.width, source.height, fullscreenGuidance, currentObs.routeActive, inset,
            trimSteps = steps)
        val scale = placement.scale
        val visW = bounds.width / scale
        val visH = bounds.height / scale
        val visLeft = plan.left + (plan.width - visW) * 0.5f - placement.offsetX / scale
        val visTop = plan.top + (plan.height - visH) * 0.5f - placement.offsetY / scale
        val u0 = (visLeft / source.width).coerceIn(0f, 1f)
        val u1 = ((visLeft + visW) / source.width).coerceIn(0f, 1f)
        val v0 = (visTop / source.height).coerceIn(0f, 1f)
        val v1 = ((visTop + visH) / source.height).coerceIn(0f, 1f)
        val frameSeq = gpu.mapFrameSeq()
        val capture = CaptureLog(source.generation, bounds, layout.safe, plan.width, plan.height,
            nativeCrop = true, cropLeft = plan.left, cropTop = plan.top, scene = currentObs.sceneRevision, gpu = true, cropSteps = steps)
        val probe = beginProbe(capture, sync)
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
            banner = overlays.banner,
            compass = overlays.compass,
            performance = performance,
            clusterMapNight = mapNight,
            frameFloorNs = source.frameFloorNs,
            probe = probe,
        )
        performance.compose(prepNs + (System.nanoTime() - composeAt))
        if (!drawn) {
            samples.clear()
            gpu.detachClusterSurface(outSurface)
            if (boundGpuBridge === gpu) boundGpuBridge = null
            lastGpuSeq = -1L
            return null
        }
        val bytes = awaitEncoded(timeout) ?: return null
        if (source is SelfMap && (!source.verifyGpuTask() || floor != source.frameFloorNs)) return null
        if (!source.verifySample() || mapSample(source)?.revision != currentObs.revision) return null
        lastSampleGuidance = currentObs.revision
        lastGpuSeq = frameSeq
        lastGpuOverlayVersion = overlays.revision
        lastGpuCardGen = source.generation
        lastGpuLayout = layout
        lastGpuNight = mapNight
        lastGpuWidth = source.width
        lastGpuHeight = source.height
        lastGpuGuidance = currentObs.revision
        gpuFrames++
        if (lastCaptureLog != capture) {
            lastCaptureLog = capture
            HyperCarRepo.log("CLUSTER: gpu zero-copy card=${capture.card} area=${bounds.width}x${bounds.height} " +
                "source=${source.width}x${source.height} crop=(${plan.left},${plan.top},${plan.width},${plan.height}) " +
                "visible=($visLeft,$visTop,$visW,$visH) zoom=${placement.zoom} ucarInset=$inset safe=${layout.safe} " +
                "fullscreenGuidance=$fullscreenGuidance routeActive=${currentObs.routeActive} overlayAllowed=${layout.showGuidanceOverlay} " +
                "region=${source.cropRegion} trimPct=${steps / 2f}")
        }
        logProbe(probe, source, currentObs.revision, bytes.size)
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
        val placement = frame.placement
        val scale = placement.canvasScale(layout.view, mapWidth, mapHeight)
        val centerX = bounds.centerX() + placement.offsetX
        val centerY = bounds.centerY() + placement.offsetY
        val halfWidth = mapWidth * scale / 2f
        val halfHeight = mapHeight * scale / 2f
        frame.probe?.let { probe ->
            // Invert the same placement used by drawBitmap, including legacy full-display captures.
            val y = ((probe.y + 0.5f - centerY + halfHeight) / scale).toInt().coerceIn(0, mapHeight - 1)
            for (i in 1..8) {
                val x = ((bounds.width() * (i / 9f - 0.5f) - placement.offsetX + halfWidth) / scale).toInt().coerceIn(0, mapWidth - 1)
                val pixel = map.getPixel((frame.crop?.left ?: 0) + x, (frame.crop?.top ?: 0) + y)
                probe.sourceRow.add(Color.red(pixel), Color.green(pixel), Color.blue(pixel))
            }
        }
        val mapClip = canvas.save()
        canvas.clipRect(bounds)
        paint.color = Color.WHITE
        canvas.drawBitmap(map, frame.crop, RectF(centerX - halfWidth, centerY - halfHeight,
            centerX + halfWidth, centerY + halfHeight), paint)
        if (mapNight) canvas.drawARGB(clusterMapShade(mapNight), 0, 0, 0)
        canvas.restoreToCount(mapClip)
        prepareOverlay(frame.cue, options)
        overlays.banner?.drawOn(canvas)
        overlays.compass?.drawOn(canvas)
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

    fun nextSample(sync: Boolean, options: Int): ByteArray? {
        val bytes = renderSample(sync, options and ClusterIdrProbe.DIAGNOSE.inv(), 700) ?: return null
        if (sync && options and ClusterIdrProbe.DIAGNOSE != 0 && HyperCarRepo.instrumentPixelDiagnostics) {
            val source = card
            val view = layout
            if (source is CarWithMap && source.carPlus) {
                ClusterIdrProbe.offer(bytes, width, height, view.safe, source.generation, lastSampleGuidance) {
                    !closed && card === source && layout === view && source.isCurrent()
                }
            }
        }
        return bytes
    }

    fun lastSampleGuidance(): Long = lastSampleGuidance

    private fun awaitEncoded(timeout: Long): ByteArray? {
        val start = System.nanoTime()
        val bytes = samples.await(timeout)
        performance.codec(System.nanoTime() - start)
        if (bytes == null) codecTimeouts++
        return bytes
    }

    private fun renderSample(sync: Boolean, options: Int, timeout: Long): ByteArray? {
        performance.begin(SystemClock.elapsedRealtime())
        val bytes = sampleMap(sync, options, timeout)
        val now = SystemClock.elapsedRealtime()
        performance.finish(now, bytes != null)?.let { report ->
            val gpu = boundGpuBridge != null
            val gridAge = if (gpu || bytes == null || gridChangedAt == 0L) -1L else now - gridChangedAt
            // Rust CLUSTER-PERF and CLUSTER-FEEDBACK use CLOCK_MONOTONIC, excluding deep sleep.
            HyperCarRepo.log("CLUSTER: source progress monoMs=${System.nanoTime() / 1_000_000} grid_unchanged_ms=$gridAge " +
                "gpu_frames=$gpuFrames capture_misses=$captureMisses codec_timeouts=$codecTimeouts " +
                "discarded_callbacks=${samples.discarded} $report")
        }
        return bytes
    }

    private fun sampleMap(sync: Boolean, options: Int, timeout: Long): ByteArray? {
        val source = card
        if (!source.verifySample()) return null
        val before = mapSample(source)
        if (before != null) {
            performance.source(source.generation, before.sceneRevision)
            if (options and SHOW_ETA != 0) BaiduNavigation.requestTrip(before.cue)
            return samples.gpuOrCanvas(
                gpu = { renderSampleViaGpu(source, before, sync, options, timeout) },
                canvas = { sampleCanvas(sync, options, timeout) },
            )
        }
        return null
    }

    private fun sampleCanvas(sync: Boolean, options: Int, timeout: Long): ByteArray? {
        val captureAt = System.nanoTime()
        val next = snapshot(sync)
        performance.capture(System.nanoTime() - captureAt)
        if (next == null) {
            captureMisses++
            pixels.reset()
            return null
        }
        val composeAt = System.nanoTime()
        try {
            if (sync) caster.requestSyncFrame()
            if (!paintFrame(next, options)) return null
        } finally {
            next.map.recycle()
            performance.compose(System.nanoTime() - composeAt)
        }
        val bytes = awaitEncoded(timeout) ?: return null
        if (!next.source.verifySample() || mapSample(next.source)?.revision != next.guidance) return null
        logProbe(next.probe, next.source, next.guidance, bytes.size)
        lastSampleGuidance = next.guidance
        return bytes
    }

    override fun close() {
        closed = true
        (card as? CarWithMap)?.releaseCapture()
        val outSurface = caster.encoderSurface
        if (outSurface != null) {
            boundGpuBridge?.detachClusterSurface(outSurface)
        }
        boundGpuBridge = null
        overlays.close()
        try { bridge?.close() } finally { caster.stop() }
        bridge = null
        samples.clear()
    }
}
