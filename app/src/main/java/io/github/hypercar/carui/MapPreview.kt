package io.github.hypercar.carui

import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.IBinder
import android.os.SystemClock
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import io.github.hypercar.R
import io.github.hypercar.core.CodecSurfaceBridge
import io.github.hypercar.core.MainScreenFirstFrame
import io.github.hypercar.navigation.AmapAutoNavigation
import io.github.hypercar.navigation.UcarMapAppearance
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.spike.IMapCardTouchAdmission
import io.github.hypercar.spike.InstrumentMapCapture
import io.github.hypercar.spike.MapCompat
import io.github.hypercar.spike.SpikeShell
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private typealias CardTarget = MapCardTargets.Target<SurfaceTexture>

/** The map card and fullscreen output share one navigation task. */
object MapPreview {
    private var appContext: android.content.Context? = null
    private val providerState = MutableStateFlow<MapProvider?>(null)
    internal val projectedProvider: StateFlow<MapProvider?> = providerState
    private var activeProvider: MapProvider?
        get() = providerState.value
        set(value) { providerState.value = value }
    fun init(context: android.content.Context) { appContext = context.applicationContext }
    private var compatProvider: MapProvider? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inputProbeErrors = CoroutineExceptionHandler { _, error ->
        HyperCarRepo.log("MAP-INPUT: probe unavailable ${error.javaClass.simpleName}")
    }
    private val lock = Mutex()
    private val _status = MutableStateFlow<CarUiText?>(CarUiText(R.string.car_map_loading))
    internal val status: StateFlow<CarUiText?> = _status
    private val _keyboardFrozen = MutableStateFlow<ProjectionOutput?>(null)
    internal val keyboardFrozen: StateFlow<ProjectionOutput?> = _keyboardFrozen
    private val _cardRetry = MutableStateFlow<RetainedCardRetry<ProjectionOutput>?>(null)
    internal val cardRetry: StateFlow<Any?> = _cardRetry
    @Volatile private var activeCardRetry: Any? = null

    private fun clearCardRetry() {
        activeCardRetry = null
        _cardRetry.value = null
    }
    // Publish the projection ticket and map display as one snapshot for synchronous retirement.
    // Recreating a display gets a new identity even if Android reuses the numeric ID.
    internal class ProjectionDisplay(val ticket: Long, val id: Int, val dpi: Int? = null, val owner: IBinder? = null,
                                     val isolated: Boolean = false) {
        // The card may change before the cold launch returns. Offer retry on the next live card.
        var pendingAmapRetry = false
        var needsLaunchCheck = false
        // Retirement is synchronous but detaching the surface can queue behind startup.
        private val disconnected = java.util.concurrent.atomic.AtomicLong(-1L)
        fun noteDisconnect(through: Long, at: Long) {
            if (ticket <= through && id > 0) disconnected.compareAndSet(-1L, at)
        }
        fun disconnectedAtOr(now: Long) = disconnected.get().takeIf { it >= 0 } ?: now

        inline fun reserveClock(sameService: Boolean, release: (Int) -> Unit): Int? {
            if (id <= 0) return null
            if (isolated && sameService) return id
            release(id)
            return null
        }

        // A failed layout request can leave the activity in either layout. Only the original
        // display instance can retain the live UCar task, even if Android recycled its ID.
        fun retainsAmapTask(current: ProjectionDisplay, provider: MapProvider?, native: Boolean) =
            this === current && id > 0 && native && provider == MapProvider.AMAP

        // Only a rejected/skipped launch proves the new display is empty.
        // A lost reply, including a cancelled Auto confirmation, may hide a live task.
        suspend fun discardEmptyLaunch(
            current: () -> ProjectionDisplay,
            mayHaveTask: Boolean,
            tasks: suspend () -> List<MediaTaskWindow.Task>?,
            discard: () -> Unit,
        ): Boolean {
            if (id <= 0 || this !== current()) return false
            val snapshot = if (mayHaveTask) tasks() else emptyList()
            if (this !== current()) return false
            needsLaunchCheck = snapshot == null
            if (snapshot == null || snapshot.any { it.displayId == id }) return false
            discard()
            return true
        }

        fun update(surface: Surface?, width: Int = 0, height: Int = 0, dpi: Int = 0) =
            if (id > 0 && owner != null) SpikeShell.updateDisplaySurface(id, surface, width, height, dpi, owner)
            else "ERR display missing"

        fun release() {
            if (id > 0 && owner != null) SpikeShell.releaseDisplay(id, owner)
        }

        companion object {
            // A recycled display ID proves nothing about the old display's density.
            // On reuse the shell owns the metrics. On creation we know the requested DPI.
            fun fromShell(ticket: Long, result: String, createdDpi: Int? = null, owner: IBinder? = null): ProjectionDisplay {
                val id = result.takeIf { it.startsWith("OK id=") }?.substringAfter("OK id=")
                    ?.substringBefore(' ')?.toIntOrNull()?.takeIf { it > 0 } ?: return ProjectionDisplay(ticket, -1)
                val density = createdDpi ?: Regex("""(?:^|\s)dpi=(\d+)(?=\s|$)""")
                    .find(result)?.groupValues?.get(1)?.toIntOrNull()
                return ProjectionDisplay(ticket, id, density?.takeIf { it > 0 }, owner,
                    isolated = SpikeShell.hasHomeDisplayIsolation(result))
            }
        }

    }
    internal class ProjectionOutput(val display: ProjectionDisplay, val mode: MapPresentation,
                                    val attachedAt: Long, val alwaysUnlocked: Boolean,
                                    val deferredCardLayout: Boolean = false,
                                    val cardFirstFrame: CardFirstFrame? = null,
                                    val surfaceRebind: MapCardSurfaceRebind? = null,
                                    val backdrop: MapBackdropSource? = null) {
        val sampleToken = Any()
        val inputWatch = MapInputWatch()
        fun completedDeferredLayout(next: ProjectionOutput?) =
            mode == MapPresentation.CARD && deferredCardLayout && next != null && next.display === display &&
                next.mode == MapPresentation.CARD && !next.deferredCardLayout && next.attachedAt >= attachedAt
    }

    internal class CardFirstFrame(val trace: MainScreenFirstFrame, val routeStartedAtMs: Long, val deferred: Boolean) {
        private val evidence = MapCardFirstFrameEvidence(routeStartedAtMs)

        fun attached(id: Int) = report(evidence.attached(id))
        fun frame(atMs: Long) = report(evidence.frame(atMs))
        fun timeout(nowMs: Long) = report(evidence.timeout(nowMs))

        private fun report(event: MapCardFirstFrameEvidence.Observation?) {
            event ?: return
            trace.log("map_card_frame", "mapDisplay=${event.displayId} routeStartedUptimeMs=$routeStartedAtMs deferredLayout=$deferred " +
                "firstSurfaceUptimeMs=${event.atMs ?: "unknown"} result=${event.result}")
        }
    }

    @Volatile private var mapDisplay = ProjectionDisplay(-1, -1)
    private val mapEngineOwner = MutableStateFlow<Long?>(null)
    @Volatile private var attachedOutput: ProjectionOutput? = null
        set(value) {
            field = value
            // A lock repair or engine handoff can supersede the original queued follow.
            if (value?.mode == MapPresentation.CARD) CarUiCaster.followMapDisplay(value)
        }
    private var retainedForCardRebind: ProjectionDisplay? = null
    private var displayAlwaysUnlocked = false
    private var displayId: Int
        get() = mapDisplay.id
        set(value) { mapDisplay = ProjectionDisplay(mapDisplay.ticket, value) }
    internal val currentDisplayId: Int get() = displayId
    internal fun ownsAutoDisplay(display: ProjectionDisplay) = display.id > 0 && mapDisplay === display &&
        activeProvider == MapProvider.AMAP_AUTO
    internal fun ownsUcarDisplay(display: ProjectionDisplay, baidu: BaiduMapAccess?) =
        display.id > 0 && mapDisplay === display && activeProvider?.acceptsUcarNight(carMode, baidu) == true
    private var parkedMapCheck: Job? = null
    @Volatile private var parked: ParkedAmap? = null
    private var amapSplashGuard: Job? = null
    private var cardSurface: Surface? = null
    private var cardDisplaySurface: Surface? = null
    @Volatile private var cardBridge: CodecSurfaceBridge? = null
    @Volatile private var fullscreenGpuBridge: CodecSurfaceBridge? = null
    private val instrumentMap = InstrumentMapSource()
    private var fullscreen = false
    private var baiduTaskCheck: Job? = null
    private val cards = MapCardTargets<SurfaceTexture>(instrumentMap) {
        if (!fullscreen) stopBaiduTaskCheck()
    }
    private val visibleTarget get() = cards.visible
    private val target get() = cards.routed
    @Volatile private var stopped = true
    @Volatile private var carMode = false
    // Layout last applied to the activity. ProjectionOutput.mode tracks the actual surface.
    private var presentation: MapPresentation? = null
    private val cardTrace = MapCardFirstFrameTrace<MainScreenFirstFrame>()
    private val cardInput = MapCardInputState()

    internal fun currentInstrumentMap(): InstrumentMapSource.Binding? = instrumentMap.current?.takeIf {
        it.displayId == displayId && it.provider == activeProvider && it.provider == HyperCarRepo.selfInstrumentProvider &&
            (it.presentation != MapPresentation.CARD || target?.current() == true) &&
            (it.provider == MapProvider.AMAP || ownsMapEngine()) && it.authorized
    }
    internal fun pauseInstrumentMapForLock(paused: Boolean) {
        instrumentMap.setPausedForLock(paused)
        if (!paused && instrumentMap.current?.provider == MapProvider.BAIDU) {
            MusicNotificationListener.refreshBaiduNavigation()
        }
    }

    internal fun diagnosticDisplay(): ProjectionDisplay? = mapDisplay.takeIf { it.id > 0 }
    internal fun noteDisconnect(ticket: Long) = mapDisplay.noteDisconnect(ticket, SystemClock.elapsedRealtime())
    internal fun diagnosticMapPackage(): String? = activeProvider?.packageName
    internal fun currentProjectionOutput(): ProjectionOutput? = attachedOutput?.takeIf {
        it.display === mapDisplay && (it.mode == MapPresentation.FULLSCREEN || visibleTarget?.let { card -> card === target && card.current() } == true)
    }
    internal fun visibleRecoveryCard(): Any? = visibleTarget?.takeIf { it === target }

    // Never detach to null, resize, restart UCar or retire the shared instrument texture.
    // An in-progress layout transition always wins over this optional repair.
    internal fun redrawAmap(output: ProjectionOutput, current: () -> Boolean): String {
        val input = output.backdrop?.takeIf { it.repairable }?.input ?: return "no_source"
        val service = output.display.owner ?: return "no_owner"
        if (!lock.tryLock()) return "busy"
        try {
            fun admitted() = !stopped && carMode && activeProvider == MapProvider.AMAP &&
                output === currentProjectionOutput() && input.isValid && current()
            if (!admitted()) return "stale"
            return SpikeShell.reconnectAmapSurface(service, output.display.id, input, ::admitted)
        } finally {
            lock.unlock()
        }
    }

    internal fun lastCardFrameAtMs(): Long? = visibleTarget?.takeIf { it === target }
        ?.lastFrameAtMs?.takeIf { it > 0L }

    internal fun onCardFrame(texture: SurfaceTexture) {
        val card = cards.frameTarget(texture) ?: return
        val output = attachedOutput
        val frames = card.frames
        val now = SystemClock.uptimeMillis()
        if (!frames.record(now) { texture.timestamp } || card.frames !== frames || cards.frameTarget(texture) !== card) return
        frames.probe?.frame(now)
        if (output != null && output === attachedOutput) dismissRetryAfterFrame(card, now, output)
    }

    private fun dismissRetryAfterFrame(card: CardTarget, atMs: Long, output: ProjectionOutput? = currentProjectionOutput()) {
        val retry = _cardRetry.value ?: return
        if (!retry.claimLateFrame(output, atMs)) return
        scope.launch {
            lock.withLock {
                if (target === card && visibleTarget === card && _cardRetry.value === retry &&
                    retry.matches(currentProjectionOutput(), atMs)) {
                    mapDisplay.pendingAmapRetry = false
                    _status.value = null
                    clearCardRetry()
                }
            }
        }
    }

    private fun offerRetainedCardRetry(card: CardTarget, frameFromMs: Long) {
        _status.value = CarUiText(R.string.car_map_retry_needed)
        _cardRetry.value = RetainedCardRetry(currentProjectionOutput(), frameFromMs)
        // The frame can arrive just before publishing the retry or while this lock is held.
        dismissRetryAfterFrame(card, card.lastFrameAtMs)
    }

    private fun ownsMapEngine() = mapEngineOwner.value?.let { it == HyperCarRepo.projectionOwner.value } == true

    internal fun acquireInstrumentMapWrite(binding: InstrumentMapSource.Binding): Long {
        if (currentInstrumentMap() !== binding) return 0L
        return instrumentMap.tryAcquire(binding)
    }

    internal fun releaseInstrumentMapWrite(stamp: Long) = instrumentMap.release(stamp)

    /** Encoder thread. Reject pixels if the map output changed while capture was in flight. */
    internal fun clusterGpuBridge(binding: InstrumentMapSource.Binding, frameFloorNs: Long): CodecSurfaceBridge? {
        if (!binding.gpuAllowed || currentInstrumentMap() !== binding) return null
        val bridge = when (binding.presentation) {
            MapPresentation.FULLSCREEN -> fullscreenGpuBridge
            MapPresentation.CARD -> cardBridge
        }
        return bridge?.takeIf { it.hasLiveMapFrame(frameFloorNs) && currentInstrumentMap() === binding }
    }

    internal fun clusterMap(binding: InstrumentMapSource.Binding, plan: InstrumentMapCapture): android.graphics.Bitmap? {
        if (currentInstrumentMap() !== binding) return null
        val image = SpikeShell.captureInstrumentMap(binding.displayId, binding.width, binding.height, plan)
            ?: return null
        if (currentInstrumentMap() === binding) return image
        image.recycle()
        return null
    }
    internal class CardGesture(val binding: MapCardInputState.Binding, val page: CarTouchPage.Stamp) {
        private var downX = 0f
        private var downY = 0f
        @Volatile var tap = false
            private set

        // Observe the original car-screen pixels before the map transform or
        // MOVE coalescing. This only gates diagnostics, never touch delivery.
        fun trackTap(action: Int, x: Float, y: Float, pointers: Int) {
            when (action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = x
                    downY = y
                    tap = pointers == 1
                }
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP ->
                    tap = tap && pointers == 1 && kotlin.math.abs(x - downX) <= 10f && kotlin.math.abs(y - downY) <= 10f
                else -> tap = false
            }
        }

        @Volatile var retired = false
            private set
        fun retire() {
            retired = true
            cancelRetiredCardGesture()
        }

        val admission by lazy(LazyThreadSafetyMode.NONE) {
            MapTouch(binding.displayId, page) { acceptsCardGesture(this) }
        }
    }
    private data class CardTouch(val gesture: CardGesture, val event: MotionEvent)
    // A new detent replaces an unsent one instead of replaying a backlog on the next page.
    private val wheelZoom = Channel<WheelZoom>(Channel.CONFLATED)

    private fun acceptsZoom(zoom: WheelZoom): Boolean {
        return zoom.matches(HyperCarRepo.mhi2qZoomAttempt, currentInstrumentMap(), MapController.stablePageRequest(zoom.page)) &&
            io.github.hypercar.core.RustCoreBridge.nativeMhi2qZoomCurrent(zoom.token) &&
            !MapController.mapPausedForLock && !CarReceiverUi.state.value.limits.blockMapApp &&
            SystemClock.uptimeMillis() - zoom.at in 0..450
    }

    internal fun queueMhi2qZoom(direction: Int, attempt: Long, token: Long): Boolean {
        if (direction !in 0..1) return false
        val page = MapController.touchPageStamp()
        val zoom = WheelZoom(currentInstrumentMap() ?: return false, page, MapController.stablePageRequest(page) ?: return false,
            direction, SystemClock.uptimeMillis(), attempt, token)
        // A delayed producer must not replace a newer session's pending detent.
        return synchronized(wheelZoom) { acceptsZoom(zoom) && wheelZoom.trySend(zoom).isSuccess }
    }

    private val cardTouches = Channel<CardTouch>(Channel.UNLIMITED)
    private val queuedTouches = java.util.concurrent.atomic.AtomicInteger()
    private var injectedTouch: CardTouch? = null

    init {
        scope.launch {
            for (zoom in wheelZoom) {
                try {
                    fun applyZoom() = acceptsZoom(zoom) && SystemClock.uptimeMillis() - zoom.at <= 150 &&
                        Mhi2qZoom.run(zoom.map, zoom.direction) { acceptsZoom(zoom) }
                    val sent = if (zoom.page.map) MapController.zoomWhenIdle(::applyZoom)
                        else lock.withLock { injectedTouch == null && queuedTouches.get() == 0 && applyZoom() }
                    HyperCarRepo.log("MHI2Q: zoom direction=${zoom.direction} display=${zoom.map.displayId} sent=$sent")
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    throw cancel
                } catch (e: Exception) {
                    HyperCarRepo.log("MHI2Q: zoom failed ${e.javaClass.simpleName}")
                }
            }
        }
        // One reader preserves DOWN/MOVE/UP ordering; the same mutex serializes input with
        // display resize, fullscreen handoff and disconnect, all off the UI thread.
        scope.launch {
            for (packet in cardTouches) {
                try {
                    lock.withLock {
                        val gesture = packet.gesture
                        if (!acceptsCardGesture(gesture)) {
                            if (injectedTouch?.gesture == gesture) cancelInjectedTouch()
                            return@withLock
                        }
                        if (CarReceiverUi.state.value.limits.blockMapApp) {
                            cancelInjectedTouch()
                            return@withLock
                        }
                        val action = packet.event.actionMasked
                        if (action == MotionEvent.ACTION_CANCEL) {
                            if (injectedTouch?.gesture === gesture) cancelInjectedTouch()
                            return@withLock
                        }
                        if (action == MotionEvent.ACTION_DOWN) {
                            if (!gesture.admission.claimDown()) return@withLock
                            cancelInjectedTouch()
                        } else if (injectedTouch?.gesture != gesture) return@withLock
                        val binding = gesture.binding
                        if (!acceptsCardGesture(gesture)) {
                            if (injectedTouch?.gesture == gesture) cancelInjectedTouch()
                            return@withLock
                        }
                        val result = gesture.admission.send(packet.event, gesture.tap)
                        if (result.startsWith("OK")) {
                            injectedTouch?.event?.recycle()
                            val remaining = when (action) {
                                MotionEvent.ACTION_UP -> null
                                MotionEvent.ACTION_POINTER_UP -> {
                                    val (width, height) = binding.width to binding.height
                                    CarTouchFrame.fromView(packet.event, width, height, width, height)
                                        ?.cancelAfter()?.obtain(packet.event.downTime, packet.event.eventTime)
                                }
                                else -> MotionEvent.obtainNoHistory(packet.event)
                            }
                            injectedTouch = remaining?.let { CardTouch(gesture, it) }
                            if (!acceptsCardGesture(gesture)) cancelInjectedTouch()
                        } else {
                            cancelInjectedTouch()
                        }
                    }
                } catch (error: Exception) {
                    HyperCarRepo.log("MAP-CARD-TOUCH: ${error.message}")
                } finally {
                    packet.event.recycle()
                    queuedTouches.decrementAndGet()
                }
            }
        }
    }

    // Bind on DOWN, not when a delayed packet reaches the input worker. A new gesture retires
    // old diagnostics, but does not cancel that gesture's still-queued UP.
    internal class MapTouch(private val id: Int, private val page: CarTouchPage.Stamp,
                            private val admitted: () -> Boolean) : IMapCardTouchAdmission.Stub() {
        private val output = currentProjectionOutput()?.takeIf {
            id > 0 && it.display.id == id && (it.mode == MapPresentation.FULLSCREEN) == page.map
        }
        private val provider = activeProvider
        private val grant = ShizukuTools.currentGrant
        private val session = MapApps.launchSession
        private val request = MapController.stablePageRequest(page)
        private val engine = mapEngineOwner.value
        private val independent = CarUiCaster.usesIndependentOutput
        private val press = CarUiCaster.latestCarPress
        private val receiver = CarReceiverUi.state.value
        private val sequence = output?.inputWatch?.begin(page.screenCycle) ?: 0L
        private var downResult = "missing"
        private var downCost = 0L
        private var downClaimed = false

        // Called on the gesture's serial worker, before cancelling any previous stream.
        // The app owns this flag even if the shell loses its Binder proxy after a failed RPC.
        fun claimDown(): Boolean {
            if (downClaimed) return false
            downClaimed = true
            return isCurrent()
        }

        // Called with the shell's display lock held. Never wait on the map mutex or call the shell here.
        override fun isCurrent() = !stopped && output != null && output === currentProjectionOutput() &&
            provider != null && provider == activeProvider && session === MapApps.launchSession &&
            output.display.ticket == CarUiCaster.projectionGeneration && request != null &&
            MapController.stablePageRequest(page) === request &&
            independent == CarUiCaster.usesIndependentOutput &&
            (independent || engine == mapEngineOwner.value && engine == HyperCarRepo.projectionOwner.value &&
                CarReceiverUi.state.value.screenOwned != false) &&
            grant != null && grant === ShizukuTools.currentGrant && admitted()

        fun send(event: MotionEvent, tap: Boolean = false, ime: MapImeDiagnostics? = null): String {
            val target = output ?: return "ERR map detached"
            val action = event.actionMasked
            val start = if (action == MotionEvent.ACTION_MOVE) 0L else SystemClock.uptimeMillis()
            val result = SpikeShell.touchMapCard(id, event, this, target.display.owner)
            if (action == MotionEvent.ACTION_CANCEL || independent) return result
            val ok = result == "OK"
            if (ok && action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_DOWN) return result
            val elapsed = if (start == 0L) -1L else SystemClock.uptimeMillis() - start
            val status = when {
                ok -> "accepted"
                result == "ERR map input rejected" -> "rejected"
                result == "ERR map input retired" -> "retired"
                result == "ERR map display mismatch" || result == "ERR map target" -> "invalid_display"
                result == "ERR display owner changed" -> "owner_changed"
                else -> "unconfirmed"
            }
            if (action == MotionEvent.ACTION_DOWN) {
                downResult = status
                downCost = elapsed
                if (ok) return result
            }
            val now = SystemClock.uptimeMillis()
            if (target.inputWatch.logEdge(now, ok)) {
                HyperCarRepo.log("MAP-TOUCH: ${target.mode} display=$id cycle=${page.screenCycle} seq=$sequence " +
                    "down=$downResult downMs=$downCost action=$action result=$status injectMs=$elapsed")
            }
            if (status != "retired") inspect(target, ok && tap, ime)
            return result
        }

        private fun inspect(target: ProjectionOutput, tap: Boolean, ime: MapImeDiagnostics?) {
            val origin = press ?: return
            if (engine == null || request == null) return
            val app = appContext ?: return
            val map = provider ?: return
            val owner = target.display.owner ?: return
            val watch = target.inputWatch
            scope.launch(inputProbeErrors) {
                fun valid() = isActive && watch.current(sequence) && origin === CarUiCaster.latestCarPress && isCurrent() &&
                    receiver.permitsMapFocus(CarReceiverUi.state.value)
                if (!valid()) return@launch
                if (!app.mapInputLocked()) {
                    if (tap) ime?.tap()
                    return@launch
                }
                // Keyguard and Binder checks can stall. Check the output and press again afterwards.
                fun current() = valid() && app.mapInputLocked() && SpikeShell.userServiceBinder === owner &&
                    origin() && valid()
                delay(600)
                if (!current() || !watch.probe(sequence, SystemClock.uptimeMillis())) return@launch
                val label = "MAP-INPUT: locked ${map.id} ${target.mode} display=$id seq=$sequence"
                suspend fun sample(): Pair<LockedMapInput, MapFocusDeadline>? {
                    val result = ShizukuTools.exec(LockedMapInput.probe(id, map), 2_500, ::current)
                    // Include post-probe Binder checks and logging in the evidence lifetime.
                    val deadline = MapFocusDeadline(SystemClock.elapsedRealtime())
                    if (!current()) return null
                    if (!result.ok) {
                        HyperCarRepo.log("$label probeFailed=${result.code}")
                        return null
                    }
                    val snapshot = LockedMapInput.parse(id, map, result.out)
                    HyperCarRepo.log("$label ${snapshot.summary}")
                    return snapshot to deadline
                }
                val first = sample()?.first ?: return@launch
                if (tap && !page.map && first.keyboardOnMap && current()) {
                    _keyboardFrozen.value = target
                    try { delay(3_000) } finally { _keyboardFrozen.compareAndSet(target, null) }
                }
                if (!first.lostFocus) return@launch
                delay(350)
                if (!current()) return@launch
                val (second, deadline) = sample() ?: return@launch
                val task = first.confirmedTask(second) ?: return@launch
                if (!deadline.permits(SystemClock::elapsedRealtime, ::current) ||
                    !watch.recover(sequence, SystemClock.uptimeMillis())) return@launch
                val restored = SpikeShell.restoreMapFocus(owner, id, task, deadline.issued) {
                    deadline.permits(SystemClock::elapsedRealtime, ::current)
                }
                if (!current()) return@launch
                HyperCarRepo.log("$label focus=$restored")
                if (restored == "requested") {
                    delay(500)
                    if (current()) sample() // Observe once. Never retry the focus request or replay the gesture.
                }
            }
        }
    }

    internal fun acquireCardTouch(texture: SurfaceTexture, width: Int, height: Int): CardGesture? {
        if (!cards.readyForTouch(texture, width, height)) return null
        val page = MapController.touchPageStamp()
        return cardInput.acquire(texture)?.takeUnless { page.map || MapController.mapPausedForLock }
            ?.let { CardGesture(it, page) }?.takeIf { it.admission.isCurrent() }
    }

    private fun acceptsCardGesture(gesture: CardGesture): Boolean =
        !gesture.retired && !MapController.mapPausedForLock && !CarReceiverUi.state.value.limits.blockMapApp &&
            visibleTarget?.let { it === target && it.current() && it.texture === gesture.binding.source } == true &&
            cardInput.accepts(gesture.binding, gesture.page, MapController.touchPageStamp())

    internal fun cancelRetiredCardGesture() {
        scope.launch {
            lock.withLock {
                if (injectedTouch?.gesture?.let(::acceptsCardGesture) == false) cancelInjectedTouch()
            }
        }
    }

    internal fun forwardCardTouch(gesture: CardGesture, event: MotionEvent, w: Int, h: Int) {
        if (!acceptsCardGesture(gesture) || w <= 0 || h <= 0) return
        gesture.trackTap(event.actionMasked, event.rawX, event.rawY, event.pointerCount)
        // Skip excess intermediate moves if the shell is briefly slow; never drop gesture edges.
        if (event.actionMasked == MotionEvent.ACTION_MOVE && queuedTouches.get() >= 32) return
        val copy = MotionEvent.obtainNoHistory(event)
        val (sx, sy) = gesture.binding.scaleFrom(w, h)
        copy.transform(Matrix().apply { setScale(sx, sy) })
        queuedTouches.incrementAndGet()
        if (!cardTouches.trySend(CardTouch(gesture, copy)).isSuccess) {
            queuedTouches.decrementAndGet()
            copy.recycle()
        }
    }

    /** Called under lock before the target changes, retaining CANCEL rather than converting it to UP. */
    private fun cancelInjectedTouch() {
        val active = injectedTouch ?: return
        injectedTouch = null
        try {
            active.event.action = MotionEvent.ACTION_CANCEL
            active.gesture.admission.send(active.event)
        } finally { active.event.recycle() }
    }

    private fun clearCardInput() {
        cardInput.clear()
        runCatching { cancelInjectedTouch() }
            .onFailure { HyperCarRepo.log("MAP-CARD-TOUCH: 取消手势失败 ${it.message}") }
    }

    private fun stopBaiduTaskCheck() {
        baiduTaskCheck?.cancel()
        baiduTaskCheck = null
    }

    private fun clearMapOutputs() {
        _keyboardFrozen.value = null
        stopBaiduTaskCheck()
        attachedOutput = null
        target?.let { it.frames = MapCardTargets.Frames(previousMs = it.lastFrameAtMs) }
        instrumentMap.clear()
        clearCardInput()
    }

    private fun bindMapOutputs(nextPresentation: MapPresentation, w: Int, h: Int, baiduOwner: IBinder?) {
        val card = target
        if (nextPresentation == MapPresentation.CARD && card != null && !stopped && !fullscreen) {
            cardInput.bind(card.texture, displayId, w, h)
        }
        val provider = activeProvider.takeUnless { stopped }
        val visible = cards.outputVisibility(nextPresentation)
        if (provider == MapProvider.BAIDU) {
            if (carMode && baiduOwner != null) bindBaiduMap(baiduOwner, nextPresentation, w, h, visible)
        } else {
            instrumentMap.bind(displayId, w, h, nextPresentation, carMode, provider,
                appLayout = presentation ?: nextPresentation, displayDpi = mapDisplay.dpi, cardVisible = visible)
        }
    }

    // The HiCar launcher can report success on another display. Keep this check off
    // the main screen's launch path. UID-filtered readback has its own window checks.
    private fun bindBaiduMap(shell: IBinder, layout: MapPresentation, w: Int, h: Int, visible: () -> Boolean) {
        stopBaiduTaskCheck()
        val display = mapDisplay.takeIf { it.id > 0 } ?: return
        val session = MapApps.launchSession
        val bridge = if (layout == MapPresentation.CARD) cardBridge else fullscreenGpuBridge
        baiduTaskCheck = scope.launch {
            val attachment = currentCoroutineContext().job
            // A quick reconnect can retain the task, display and Binder. Ownership
            // must still be confirmed again even if the previous query is in flight.
            combine(mapEngineOwner, ShizukuTools.grantFlow, ::Pair).collectLatest { (owner, grant) ->
                if (owner == null || grant == null) return@collectLatest
                val access = BaiduMapAccess {
                    attachment.isActive && visible() && owner == mapEngineOwner.value && owner == HyperCarRepo.projectionOwner.value &&
                        mapDisplay === display && session === MapApps.launchSession &&
                        grant === ShizukuTools.currentGrant && shell === SpikeShell.userServiceBinder
                }
                lock.withLock {
                    currentCoroutineContext().ensureActive()
                    if (!access.current()) return@collectLatest
                    // The display RPC may have accepted an old producer's last frame
                    // between pre-switch retirement and the actual surface handoff.
                    bridge?.requireAttachedMapFrame()
                    instrumentMap.bind(display.id, w, h, layout, true, MapProvider.BAIDU, access, cardVisible = visible)
                }
                try {
                    val verified = confirmMapDisplay(display.id, MapProvider.BAIDU, access.current)
                    currentCoroutineContext().ensureActive()
                    if (!access.current()) return@collectLatest
                    if (verified) access.confirm()
                    val status = if (access.confirmed) "confirmed" else "unconfirmed"
                    HyperCarRepo.log("BAIDU-MAP: display=${display.id} layout=$layout task=$status")
                    if (!access.confirmed) return@collectLatest
                    // Night mode also applies with the instrument map disabled or paused.
                    appContext?.let { UcarMapAppearance.bind(it, display, session, access) }
                    if (instrumentMap.current?.baidu === access) MusicNotificationListener.refreshBaiduNavigation()
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    HyperCarRepo.log("BAIDU-MAP: display=${display.id} layout=$layout task=error ${e.javaClass.simpleName}")
                }
            }
        }
    }

    private fun displayName(provider: MapProvider) = "hypercar-map-${provider.id}"

    /** A quick reconnect can keep both virtual displays and skip prepareProjection entirely. */
    internal suspend fun rebindProjection(context: android.content.Context, current: () -> Boolean) = lock.withLock {
        val owner = HyperCarRepo.projectionOwner.value ?: return@withLock
        if (!current() || stopped) return@withLock
        if (activeProvider == MapProvider.AMAP_AUTO && displayId > 0) {
            if (owner != mapEngineOwner.value) {
                cardBridge?.retireClusterSource()
                fullscreenGpuBridge?.retireClusterSource()
                instrumentMap.renewProjection()
            }
            if (!current() || owner != HyperCarRepo.projectionOwner.value) return@withLock
            AmapAutoNavigation.bind(context, mapDisplay, MapApps.launchSession, owner)
        }
        if (owner != mapEngineOwner.value && current() && owner == HyperCarRepo.projectionOwner.value) {
            // A fast engine handoff can reuse both the display and the TextureView. Retire
            // observations and pending UI from the old engine without disturbing a live map.
            val retrying = _cardRetry.value != null || activeCardRetry != null
            if (retrying) _status.value = null
            clearCardRetry()
            cardTrace.reset(null)
            target?.let { it.frames = newCardFrames(previousMs = it.lastFrameAtMs) }
            attachedOutput = currentProjectionOutput()?.let { old ->
                val now = SystemClock.uptimeMillis()
                val pending = retrying || old.surfaceRebind?.awaitingFrame(lastCardFrameAtMs()) == true
                ProjectionOutput(old.display, old.mode, now, old.alwaysUnlocked, old.deferredCardLayout,
                    surfaceRebind = if (pending) MapCardSurfaceRebind(now) else null,
                    backdrop = old.backdrop)
            }
        }
        if (!current() || owner != HyperCarRepo.projectionOwner.value) return@withLock
        // Expose the new owner only after old sample tickets have been invalidated.
        if (owner != mapEngineOwner.value && (activeProvider == MapProvider.BAIDU || activeProvider == MapProvider.AMAP)) {
            instrumentMap.renewProjection()
        }
        mapEngineOwner.value = owner
    }

    // Reserve only a display, never a map task or instrument binding. Its first
    // real surface still goes through the normal cold launch and validation.
    private class ReservedDisplay(val token: ProjectionDisplay, val provider: MapProvider,
                                  val owner: IBinder, val id: Int, val result: String)
    private var reserved: ReservedDisplay? = null

    private fun discardReservation() {
        val pending = reserved ?: return
        reserved = null
        SpikeShell.releaseReservedDisplay(pending.id, pending.owner)
    }

    internal suspend fun desktopClockDisplay(ticket: Long, owner: IBinder): Int? = lock.withLock {
        if (ticket != mapDisplay.ticket || SpikeShell.userServiceBinder !== owner) return@withLock null
        discardReservation()
        if (displayId > 0) return@withLock displayId.takeIf { mapDisplay.owner === owner && mapDisplay.isolated }
        val provider = appContext?.let { MapApps.selected(it) } ?: return@withLock null
        val plan = CarUiCaster.plan
        val dpi = provider.projectionDensityDpi(plan.densityDpi, plan.height)
        val safe = CarDisplayLayout.contentBounds(plan.width, plan.height)
        val pack = CarUiCaster.activeDesktop.pack
        val density = desktopDensity(plan.width, plan.height, plan.densityDpi / 160f, safe, pack)
        val rect = if (pack?.classicSplit == true) {
            SplitDesktop.layout(safe.width, safe.height, density,
                CarUiSettings.drivingMode.arrangement(CarDisplayLayout.state.value), CarUiSettings.homeMusicRatio)?.map
        } else pack?.resolve(safe.width, safe.height, density)?.get(DesktopSlot.MAP)
        val (w, h) = rect?.let { MapCanvas().resolve(it.width, it.height) } ?: (plan.width to plan.height)
        val result = SpikeShell.createDisplay(null, w, h, dpi, 0, displayName(provider), owner)
        val created = ProjectionDisplay.fromShell(ticket, result)
        val id = created.reserveClock(SpikeShell.userServiceBinder === owner) {
            SpikeShell.releaseReservedDisplay(it, owner)
        } ?: return@withLock null
        reserved = ReservedDisplay(mapDisplay, provider, owner, id, result)
        id
    }

    private fun attachReserved(provider: MapProvider, output: Surface, w: Int, h: Int, dpi: Int, service: IBinder): String? {
        val pending = reserved ?: return null
        if (pending.token === mapDisplay && pending.provider == provider && pending.owner === service &&
            SpikeShell.updateDisplaySurface(pending.id, output, w, h, dpi, pending.owner).startsWith("OK") &&
            SpikeShell.userServiceBinder === pending.owner) {
            reserved = null
            return pending.result
        }
        discardReservation()
        return null
    }

    /** Called under the projection lifecycle lock, before creating the new home display. */
    internal suspend fun prepareProjection(ticket: Long, trace: MainScreenFirstFrame?, service: IBinder,
                                           reconnectAt: Long, manualThrough: Long) {
        val pending = lock.withLock {
            // A queued manual stop may have lost the lifecycle lock to this start.
            val prior = mapDisplay
            if (stopped && prior.id > 0 && prior.ticket < ticket && prior.ticket <= manualThrough &&
                activeProvider == MapProvider.AMAP && parked?.manual != true) {
                parked = ParkedAmap(prior, SystemClock.elapsedRealtime(), manual = true)
            }
            parked
        }
        if (pending != null) pending.beforePrepare(reconnectAt, manualThrough) {
            expireParkedMap(pending, lastAttempt = true)
        }
        prepareOutput(ticket, trace, service)
    }

    private suspend fun prepareOutput(ticket: Long, trace: MainScreenFirstFrame?, service: IBinder) = lock.withLock {
        discardReservation()
        val owner = HyperCarRepo.projectionOwner.value
        AmapAutoNavigation.stop()
        UcarMapAppearance.stop()
        CarUiSettings.applySavedMap()
        // A retained phone task may still be guiding after an Auto launch failed.
        MapApps.resetLaunchSession(activeProvider?.takeIf { displayId > 0 })
        amapSplashGuard?.cancel()
        clearCardRetry()
        clearMapOutputs()
        mapEngineOwner.value = owner
        val provider = appContext?.let { MapApps.selected(it) }
        if (activeProvider != null && activeProvider != provider) {
            releaseMapTask(terminateProvider = !(activeProvider == MapProvider.AMAP && provider == MapProvider.AMAP_AUTO))
        }
        val result = SpikeShell.prepareProjection(provider?.let(::displayName).orEmpty(), service)
        if (!result.startsWith("OK")) throw HomeStartFailure(HomeStartFailure.Stage.PREPARE, result)
        val prepared = ProjectionDisplay.fromShell(ticket, result, owner = service)
        val retainedId = prepared.id
        if (retainedId <= 0) MapApps.resetLaunchSession()
        if (service !== mapDisplay.owner || retainedId != displayId || provider == MapProvider.AMAP &&
            prepared.dpi != null && mapDisplay.dpi != null && prepared.dpi != mapDisplay.dpi) {
            presentation = null
            carMode = retainedId > 0 && provider?.usesCarInterface == true
        } else if (retainedId > 0) {
            prepared.pendingAmapRetry = mapDisplay.pendingAmapRetry
            prepared.needsLaunchCheck = mapDisplay.needsLaunchCheck
        }
        displayAlwaysUnlocked = SpikeShell.usedAlwaysUnlockedDisplayFlag(result)
        // Keep the original timer until the new home really starts. Expiry and startup
        // are serialized by SessionResourceLifecycle, including failed startup cleanup.
        if (provider != MapProvider.AMAP || parked?.transfer(mapDisplay, prepared) != true) cancelParkedMap()
        mapDisplay = prepared
        retainedForCardRebind = mapDisplay.takeIf { retainedId > 0 && provider == MapProvider.AMAP }
        activeProvider = provider.takeIf { displayId > 0 }
        cardTrace.reset(trace)
        trace?.log("prepare_map", "provider=${provider?.id ?: "none"} retainedMapDisplay=$retainedId presentation=$presentation")
        HyperCarRepo.log("CARUI-PREVIEW: 重连复用检查 $result presentation=$presentation carMode=$carMode")
    }

    private fun releaseCardBridgeAndSurface(
        bridge: CodecSurfaceBridge?,
        displaySurface: Surface?,
        surface: Surface?,
    ) {
        if (bridge != null) {
            runCatching { bridge.close() }
            runCatching { displaySurface?.release() }
        } else {
            runCatching { surface?.release() }
        }
    }

    internal fun attach(texture: SurfaceTexture, w: Int, h: Int, desktopSession: MapLaunchSession, resize: Boolean = false) {
        val card = cards.show(texture, w, h, resize, desktopSession) ?: return
        scope.launch {
            lock.withLock {
                val sameTexture = target?.texture === texture
                if (!cards.install(card)) return@withLock
                if (!fullscreen) attachedOutput = null
                val previousBridge = cardBridge
                val previousDisplaySurface = cardDisplaySurface
                val previousSurface = cardSurface
                clearCardRetry()
                clearCardInput()
                // A real in-place TextureView resize must disconnect its old EGL producer
                // before binding again. Distinct textures can hand off without that gap.
                if (sameTexture) {
                    cardBridge = null
                    cardDisplaySurface = null
                    cardSurface = null
                    releaseCardBridgeAndSurface(previousBridge, previousDisplaySurface, previousSurface)
                }
                texture.setDefaultBufferSize(w, h)
                val outSurface = Surface(texture)
                val nextBridge = runCatching {
                    CodecSurfaceBridge(
                        output = outSurface,
                        sw = w,
                        sh = h,
                        tw = w,
                        th = h,
                        projectionFps = 60,
                        projectionFailure = { error ->
                            HyperCarRepo.log("CARUI-PREVIEW: 卡片 GPU 转发异常 ${error.message}")
                        },
                    )
                }.getOrNull()
                if (nextBridge != null) {
                    cardBridge = nextBridge
                    cardDisplaySurface = outSurface
                    cardSurface = nextBridge.input
                } else {
                    cardBridge = null
                    cardDisplaySurface = null
                    cardSurface = outSurface
                }
                try {
                    if (!fullscreen && !stopped) {
                        routeCard(cardSurface!!, deferLayout = MapController.mapPausedForLock)
                    }
                } finally {
                    if (!sameTexture) releaseCardBridgeAndSurface(previousBridge, previousDisplaySurface, previousSurface)
                }
            }
        }
    }

    fun detach(texture: SurfaceTexture) {
        cards.hide(texture)
        scope.launch {
            lock.withLock {
                if (cards.retire(texture)) {
                    clearCardRetry()
                    clearCardInput()
                    if (!fullscreen && displayId > 0) {
                        // Keep the task/navigation alive while the applications page hides the card.
                        mapDisplay.update(null)
                    }
                    val oldBridge = cardBridge
                    val oldDisplaySurface = cardDisplaySurface
                    val oldSurface = cardSurface
                    cardBridge = null
                    cardDisplaySurface = null
                    cardSurface = null
                    releaseCardBridgeAndSurface(oldBridge, oldDisplaySurface, oldSurface)
                }
                texture.release()
            }
        }
    }

    internal suspend fun showFullscreen(
        surface: Surface,
        w: Int,
        h: Int,
        canStart: (() -> Boolean)? = null,
        gpuBridge: CodecSurfaceBridge? = null,
    ): Int = lock.withLock {
        checkMap(!stopped) { CarUiText(R.string.car_map_session_stopped) }
        checkMap(canStart?.invoke() != false) { CarUiText(R.string.car_map_recovery_cancelled) }
        fullscreen = true
        fullscreenGpuBridge = gpuBridge
        route(surface, w, h, MapPresentation.FULLSCREEN, canStart = canStart)
    }

    internal suspend fun supportsLayoutReset(id: Int) = lock.withLock { canResetLayout(id) }

    private fun canResetLayout(id: Int) = id > 0 && displayId == id && !stopped && fullscreen &&
        carMode && activeProvider == MapProvider.AMAP

    private fun applyAmapLayout(id: Int, layout: MapPresentation, canStart: () -> Boolean): Boolean =
        SpikeShell.startAmapActivity(id, layout, AmapEntry.CAR_MAP, canStart).startsWith("OK")

    internal suspend fun resetFullscreenLayout(id: Int, current: () -> Boolean, sameOutput: () -> Boolean): String = lock.withLock {
        if (!canResetLayout(id) || !current()) return@withLock "已跳过：地图输出已切换"
        val snapshot = ShizukuTools.exec(
            "dumpsys activity activities | grep -E '^(Display #|[[:space:]]*(topResumedActivity=|mResumedActivity:))'", 4000, current)
        if (!snapshot.ok || !hasResumedUcarActivity(snapshot.out, id)) return@withLock "已跳过：未确认当前高德车联窗口"
        if (!current()) return@withLock "已跳过：地图输出已切换"

        // UCar only notifies layout listeners when its mode changes. Keep the encoder, display
        // metrics and map task throughout. Restore full mode even if preview delivery was ambiguous.
        instrumentMap.setFullscreenLayoutReady(false)
        presentation = null
        val previewApplied = applyAmapLayout(id, MapPresentation.CARD, canStart = current)
        // If lock changed during delivery, undo the preview command only on the same active fullscreen output.
        fun canRestore() = canResetLayout(id) && sameOutput()
        fun restore(): Boolean {
            if (!canRestore()) return false
            fullscreenGpuBridge?.beginMapAttachment()
            return applyAmapLayout(id, MapPresentation.FULLSCREEN, canStart = ::canRestore)
        }
        val restored = restore() || restore()
        presentation = if (restored) MapPresentation.FULLSCREEN else null
        instrumentMap.setFullscreenLayoutReady(restored)
        "高德原生布局 preview=$previewApplied fullscreen=$restored"
    }

    suspend fun resumePreview() {
        // While stopped no surface can launch a task. Do the slow task/window queries
        // before taking the preview lock, and consume the proof only on this first bind.
        val retained = lock.withLock {
            retainedForCardRebind?.takeIf {
                stopped && carMode && !it.pendingAmapRetry && !MapController.mapPausedForLock &&
                    presentation == MapPresentation.CARD.nativeLayout(MapProvider.AMAP)
            }
        }
        val empty = retained?.takeIf { display ->
            inspectAmapDisplay(display.id, checkEmpty = true, current = {
                stopped && mapDisplay === display && display.owner === SpikeShell.userServiceBinder &&
                    display.ticket == CarUiCaster.projectionGeneration
            }) == AmapOccupant.EMPTY
        }
        attachPreview(empty)
    }

    private suspend fun attachPreview(empty: ProjectionDisplay?): Unit = lock.withLock {
        clearMapOutputs()
        stopped = false
        fullscreen = false
        fullscreenGpuBridge = null
        val output = cardSurface?.takeIf { visibleTarget?.let { card -> card === target } == true && it.isValid }
        if (output != null) {
            routeCard(output, deferLayout = MapController.mapPausedForLock, verifiedEmpty = empty)
        } else if (displayId > 0) {
            mapDisplay.update(null)
        }
    }

    internal suspend fun restoreCardAfterUnlock(expected: ProjectionOutput, current: () -> Boolean): Boolean = lock.withLock {
        if (stopped || fullscreen || !current()) return@withLock false
        val card = target?.takeIf { it === visibleTarget } ?: return@withLock false
        val output = cardSurface?.takeIf { it.isValid } ?: return@withLock false
        val attached = currentProjectionOutput()?.takeIf { it === expected } ?: return@withLock false
        if (!attached.deferredCardLayout) return@withLock true
        if (!routeCard(output, deferLayout = false, canStart = current) && card === visibleTarget) {
            routeCard(output, deferLayout = true)
        }
        // This handoff can change the map's layout or buffer size. Observe its own window and frame before exposing it.
        false
    }

    internal suspend fun rebindRetainedCard(output: ProjectionOutput, sessionCurrent: () -> Boolean,
                                            canStart: () -> Boolean) = lock.withLock {
        val rebind = output.surfaceRebind ?: return@withLock
        val card = target ?: return@withLock
        val surface = cardSurface?.takeIf { it.isValid } ?: return@withLock
        val binder = SpikeShell.userServiceBinder ?: return@withLock
        fun sameOutput() = !stopped && !fullscreen && currentProjectionOutput() === output &&
            target === card && visibleTarget === card && cardSurface === surface
        fun ownsOutput() = sessionCurrent() && sameOutput()
        // Only the physical attachment owns the rollback. The session can retire during the delay.
        fun canAttach() = sameOutput() && surface.isValid && SpikeShell.userServiceBinder === binder
        if (!ownsOutput() || !canStart()) return@withLock

        val id = output.display.id
        val detail = "projection=${output.display.ticket} mapDisplay=$id texture=${System.identityHashCode(card.texture)}"
        fun reportUnavailable(reason: String, frameFromMs: Long = SystemClock.uptimeMillis()) {
            if (!ownsOutput()) return
            offerRetainedCardRetry(card, frameFromMs)
            HyperCarRepo.log("CARUI-PREVIEW: reconnect_first_frame unavailable $detail result=$reason")
        }
        if (!canAttach()) {
            reportUnavailable("attachment_unavailable")
            return@withLock
        }
        // Detaching can itself switch the display OFF. Check ON before detach only.
        val detached = SpikeShell.detachMapSurface(binder, id) {
            canStart() && canAttach() && rebind.isDue(SystemClock.uptimeMillis(), card.lastFrameAtMs)
        }
        if (detached == "stale") return@withLock
        rebind.claim(SystemClock.uptimeMillis(), card.lastFrameAtMs)
        HyperCarRepo.log("CARUI-PREVIEW: reconnect_first_frame detach $detail result=$detached")
        if (!detached.startsWith("OK")) {
            reportUnavailable(detached)
            return@withLock
        }
        var attachedAt = 0L
        val restored = restoreDetachedMapCard(::canAttach) {
            attachedAt = SystemClock.uptimeMillis()
            card.frames = newCardFrames()
            val result = SpikeShell.updateProjectionSurface(binder, id, surface)
            HyperCarRepo.log("CARUI-PREVIEW: reconnect_first_frame attach $detail result=$result")
            result.startsWith("OK")
        }
        if (restored != MapCardSurfaceRestore.ATTACHED) {
            reportUnavailable(restored.toString())
            return@withLock
        }
        if (attachedAt > 0L && ownsOutput()) scope.launch {
            if (awaitRetainedCardFrame(::ownsOutput, { card.lastFrameAtMs }, attachedAt)) return@launch
            // A retained Surface can be valid while its activity has already gone away.
            // Inspect off-lock, and give UCar one singleTop resume before offering a rebuild.
            fun missing() = !rebind.activityRequested && ownsOutput() && canAttach() && output.display.owner === binder &&
                card.lastFrameAtMs < attachedAt && activeProvider == MapProvider.AMAP && carMode &&
                activeCardRetry == null && _cardRetry.value == null
            val occupant = inspectAmapDisplay(id, checkEmpty = true, ::missing)
            val resumed = lock.withLock {
                val action = amapRecovery(occupant, manual = false, current = missing() && canStart(),
                    frameArrived = card.lastFrameAtMs >= attachedAt, ucar = carMode)
                HyperCarRepo.log("CARUI-PREVIEW: reconnect_first_frame $detail occupant=$occupant action=$action")
                action == AmapRecovery.WAIT || action == AmapRecovery.RESUME &&
                    resumeAmapTask(id, MapPresentation.FULLSCREEN) { missing() && canStart() }
            }
            if (resumed && awaitRetainedCardFrame(::ownsOutput, { card.lastFrameAtMs }, attachedAt)) return@launch
            lock.withLock {
                if (card.lastFrameAtMs < attachedAt && activeCardRetry == null && _cardRetry.value == null)
                    reportUnavailable("reattached_without_frame", attachedAt)
            }
        }
    }

    internal suspend fun retryRetainedCard(expected: Any, allowed: () -> Boolean) {
        val original = mapDisplay
        val retry = _cardRetry.value ?: return
        if (retry !== expected || !allowed()) return
        val occupant = inspectAmapDisplay(original.id, checkEmpty = true, current = {
            mapDisplay === original && original.owner === SpikeShell.userServiceBinder &&
                original.ticket == CarUiCaster.projectionGeneration && _cardRetry.value === retry && allowed() &&
                !retry.matches(currentProjectionOutput(), lastCardFrameAtMs() ?: 0L)
        })
        applyCardRetry(expected, allowed, original, occupant)
    }

    private suspend fun applyCardRetry(expected: Any, allowed: () -> Boolean, original: ProjectionDisplay,
                                       occupant: AmapOccupant): Unit = lock.withLock {
        if (mapDisplay !== original) return@withLock
        val card = target ?: return@withLock
        val surface = cardSurface ?: return@withLock
        fun ownsCard() = target === card && visibleTarget === card && cardSurface === surface && !stopped && !fullscreen
        val retry = _cardRetry.value ?: return@withLock
        if (retry !== expected || !ownsCard() || !surface.isValid || !allowed()) return@withLock
        mapDisplay.pendingAmapRetry = false
        if (retry.matches(currentProjectionOutput(), card.lastFrameAtMs)) {
            _status.value = null
            clearCardRetry()
            return@withLock
        }
        activeCardRetry = expected
        _cardRetry.value = null
        _status.value = CarUiText(R.string.car_map_opening, CarUiText(MapProvider.AMAP.labelRes))
        val engine = mapEngineOwner.value
        fun current() = activeCardRetry === expected && ownsCard() && surface.isValid && allowed() &&
            original.ticket == CarUiCaster.projectionGeneration && engine == HyperCarRepo.projectionOwner.value &&
            mapEngineOwner.value == engine && activeProvider == MapProvider.AMAP
        var requestedAt = retry.frameFromMs
        fun finish(drawn: Boolean) {
            if (activeCardRetry !== expected) return
            activeCardRetry = null
            if (!ownsCard()) return
            if (drawn && allowed()) {
                _status.value = null
            } else {
                offerRetainedCardRetry(card, requestedAt)
            }
            HyperCarRepo.log("CARUI-PREVIEW: retry_complete display=$displayId previous=${original.id} frame=$drawn")
        }
        try {
            if (!SpikeShell.isConnected()) {
                val context = checkNotNull(appContext)
                val result = SpikeShell.connect(context)
                checkMap(SpikeShell.isConnected(), result) { CarUiText(R.string.car_map_shizuku_failed) }
            }
            val service = SpikeShell.userServiceBinder
            fun missing() = current() && mapDisplay === original && original.owner === service &&
                service != null && SpikeShell.userServiceBinder === service &&
                !retry.matches(currentProjectionOutput(), card.lastFrameAtMs)
            var requestActivity = true
            val wasUcar = carMode
            if (original.id > 0) {
                val arrived = retry.matches(currentProjectionOutput(), card.lastFrameAtMs)
                // A split launch with a missing reply may have been classified as phone fallback.
                // Never move a launcher task from the physical screen to resolve this ambiguity.
                val action = amapRecovery(occupant, manual = true, current = missing(), frameArrived = arrived,
                    ucar = wasUcar || occupant.ucar || occupant == AmapOccupant.EMPTY)
                HyperCarRepo.log("CARUI-PREVIEW: retry display=${original.id} occupant=$occupant action=$action lateFrame=$arrived")
                if (action == AmapRecovery.KEEP) {
                    finish(arrived || retry.matches(currentProjectionOutput(), card.lastFrameAtMs))
                    return@withLock
                }
                requestActivity = action != AmapRecovery.WAIT
                if (action == AmapRecovery.REBUILD) {
                    if (!missing()) {
                        finish(retry.matches(currentProjectionOutput(), card.lastFrameAtMs))
                        return@withLock
                    }
                    val released = SpikeShell.closeUcarDisplay(original.id, checkNotNull(service), retiring = false,
                        finishUcar = false, lastAttempt = true, current = ::missing)
                    check(released.startsWith("OK")) { released }
                    clearMapOutputs()
                    cardBridge?.beginMapAttachment()
                    displayId = -1
                    presentation = null
                }
                // The replacement must never launch or clear a phone task.
                carMode = true
            }
            if (wasUcar && original.id > 0 && currentProjectionOutput()?.display === original) {
                // Do not clear the input, cluster binding or frame floor on a live output.
                // A single late frame can be the only draw of a stationary map.
                if (missing()) {
                    val attached = original.update(surface)
                    HyperCarRepo.log("CARUI-PREVIEW: retry reattach display=${original.id} resume=$requestActivity result=$attached")
                    if (!attached.startsWith("OK")) {
                        finish(retry.matches(currentProjectionOutput(), card.lastFrameAtMs))
                        return@withLock
                    }
                    if (requestActivity && missing())
                        resumeAmapTask(original.id, MapPresentation.FULLSCREEN, ::missing)
                }
            } else {
                requestedAt = SystemClock.uptimeMillis()
                route(surface, card.width, card.height, MapPresentation.CARD,
                    canStart = { current() && service != null && service === SpikeShell.userServiceBinder },
                    recoveringProvider = MapProvider.AMAP, resumeRetainedCard = true, requestActivity = requestActivity)
            }
            val output = currentProjectionOutput()
            scope.launch {
                val drawn = awaitRetainedCardFrame(
                    isCurrent = { output != null && current() && currentProjectionOutput() === output },
                    frameAtMs = { card.lastFrameAtMs }, attachedAtMs = requestedAt,
                )
                lock.withLock {
                    finish(output != null && currentProjectionOutput() === output &&
                        (drawn || card.lastFrameAtMs >= requestedAt))
                }
            }
        } catch (cancelled: CancellationException) {
            finish(false)
            throw cancelled
        } catch (error: Exception) {
            HyperCarRepo.log("CARUI-PREVIEW: reconnect_first_frame retry failed ${error.message}")
            finish(false)
        }
    }

    // Null leaves this step available when evidence changed while waiting for the preview lock.
    internal suspend fun recoverCardAfterUnlock(action: MapUnlockRecovery.Action, current: () -> Boolean,
                                               canStart: () -> Boolean): Boolean? = lock.withLock {
        if (!current() || !canStart()) return@withLock null
        val binder = SpikeShell.userServiceBinder ?: return@withLock null
        val card = target?.takeIf { it === visibleTarget } ?: return@withLock false
        val output = cardSurface?.takeIf { it.isValid } ?: return@withLock false
        val provider = activeProvider ?: return@withLock false
        val projection = mapDisplay.ticket
        fun sameCard() = !stopped && !fullscreen && card === visibleTarget && card.current() && mapDisplay.ticket == projection &&
            cardSurface === output && SpikeShell.userServiceBinder === binder
        fun canRun() = sameCard() && current()
        fun recordRestoredOutput(beganAt: Long) {
            // The surface is live even if the session was cancelled during the Binder call.
            if (!canRun() && card.firstFrame != null) card.frames = newCardFrames(previousMs = card.lastFrameAtMs)
            recordDeferredCardOutput(beganAt, card.firstFrame)
        }
        if (!canRun()) return@withLock false
        val id = displayId
        if (action == MapUnlockRecovery.Action.REATTACH) {
            val state = appContext?.getSystemService(android.hardware.display.DisplayManager::class.java)
                ?.getDisplay(id)?.state
            if (id <= 0 || state != android.view.Display.STATE_ON || !canRun()) {
                HyperCarRepo.log("CARUI-PREVIEW: skip_unlock_detach displayId=$id state=$state")
                return@withLock false
            }
        }
        if (!canRun() || !canStart()) return@withLock null
        when (action) {
            MapUnlockRecovery.Action.REATTACH -> {
                val display = mapDisplay
                val detached = SpikeShell.detachMapSurface(binder, id) {
                    canRun() && canStart() && mapDisplay === display && output.isValid
                }
                if (detached == "stale") return@withLock null
                if (!detached.startsWith("OK")) return@withLock false
                restoreDetachedMapCard({ sameCard() && mapDisplay === display && output.isValid }, ::clearMapOutputs) {
                    val beganAt = SystemClock.uptimeMillis()
                    if (canRun()) armCardFrame(card, beganAt, deferred = true) else card.frames = newCardFrames()
                    val ok = SpikeShell.updateProjectionSurface(binder, id, output).startsWith("OK")
                    if (ok && sameCard() && mapDisplay === display) recordRestoredOutput(beganAt)
                    ok
                }
                currentProjectionOutput() != null
            }
            MapUnlockRecovery.Action.RESUME_TASK -> {
                val beganAt = SystemClock.uptimeMillis()
                val probe = if (id > 0) armCardFrame(card, beganAt, deferred = true) else null
                val attached = if (id > 0) SpikeShell.updateProjectionSurface(binder, id, output) else "missing"
                if (!canRun()) {
                    if (sameCard() && attached.startsWith("OK")) recordRestoredOutput(beganAt)
                    return@withLock false
                }
                if (attached.contains("missing")) {
                    displayId = -1
                    presentation = null
                    return@withLock runCatching {
                        route(output, card.width, card.height, MapPresentation.CARD, canStart = ::canRun, recoveringProvider = provider)
                    }.onFailure { if (it is CancellationException) throw it }.isSuccess
                }
                if (!attached.startsWith("OK")) return@withLock false
                if (sameCard()) publishCardFrame(probe, reused = true)
                if (card.lastFrameAtMs >= beganAt) {
                    recordDeferredCardOutput(beganAt, probe)
                    return@withLock true
                }
                val layout = presentation ?: MapPresentation.CARD.nativeLayout(provider)
                val restarted = if (provider == MapProvider.AMAP) {
                    resumeAmapTask(id, layout, ::canRun)
                } else {
                    val result = ShizukuTools.exec(provider.resumeCommand(id, layout, carMode), 3_000, ::canRun)
                    result.ok && !result.err.contains("Error") && !result.out.contains("Error")
                }
                if (sameCard()) recordRestoredOutput(beganAt)
                restarted
            }
            MapUnlockRecovery.Action.OFFER_RETRY -> false
        }
    }

    private fun resumeAmapTask(id: Int, layout: MapPresentation, current: () -> Boolean): Boolean {
        val entry = if (carMode) AmapEntry.CAR_MAP else AmapEntry.PHONE_LAUNCHER
        val result = SpikeShell.startAmapActivity(id, layout, entry, current)
        HyperCarRepo.log("CARUI-PREVIEW: resume display=$id entry=$entry layout=$layout result=${result.substringBefore(' ')}")
        return result.startsWith("OK")
    }

    private fun newCardFrames(probe: CardFirstFrame? = null, previousMs: Long = 0L) =
        MapCardTargets.Frames(probe, if (cardBridge != null) System.nanoTime() else 0L, previousMs)

    private fun armCardFrame(card: CardTarget, beganAt: Long, deferred: Boolean): CardFirstFrame? =
        cardTrace.forAttach(deferred)?.let { CardFirstFrame(it, beganAt, deferred) }.also { card.frames = newCardFrames(it) }

    private fun publishCardFrame(probe: CardFirstFrame?, reused: Boolean) {
        val card = target
        if (probe == null || card !== visibleTarget || card?.firstFrame !== probe ||
            !cardTrace.attached(probe.trace, probe.deferred)) return
        probe.trace.log("map_card_attached", "mapDisplay=$displayId reused=$reused deferredLayout=${probe.deferred}")
        probe.attached(displayId)
    }

    private fun recordDeferredCardOutput(beganAt: Long, probe: CardFirstFrame?) {
        attachedOutput = ProjectionOutput(mapDisplay, MapPresentation.CARD, beganAt, displayAlwaysUnlocked,
            deferredCardLayout = true, cardFirstFrame = probe)
        publishCardFrame(probe, reused = true)
    }

    private suspend fun routeCard(output: Surface, deferLayout: Boolean, canStart: (() -> Boolean)? = null,
                                  verifiedEmpty: ProjectionDisplay? = null): Boolean {
        val card = target ?: return false
        val retained = mapDisplay
        val split = CarUiCaster.splitDesktop
        fun current() = target === card && visibleTarget === card && card.current() && !stopped && !fullscreen &&
            (!split || CarUiCaster.ownsSplitDesktop(retained.ticket)) &&
            canStart?.invoke() != false
        if (!current()) return false
        if (deferLayout) {
            // Keep the navigation task and its native layout. While covered, the card
            // surface is used only to detect that the map can draw again after unlock.
            if (displayId <= 0) return false
            attachedOutput = null
            val beganAt = SystemClock.uptimeMillis()
            val probe = armCardFrame(card, beganAt, deferred = true)
            val attached = mapDisplay.update(output)
            if (!attached.startsWith("OK")) {
                HyperCarRepo.log("CARUI-PREVIEW: 锁屏期间暂无法接回地图画面 $attached")
                return false
            }
            if (current()) recordDeferredCardOutput(beganAt, probe)
            return current()
        }
        return runCatching {
            route(output, card.width, card.height, MapPresentation.CARD, canStart = ::current,
                splitLaunch = split && canStart == null, verifiedEmpty = verifiedEmpty)
        }.onFailure {
            if (it is CancellationException) throw it
            if (!current()) return@onFailure
            if (MapController.mapPausedForLock) HyperCarRepo.log("CARUI-PREVIEW: 解锁后切换地图卡片失败 ${it.message}")
            else if (retained.retainsAmapTask(mapDisplay, activeProvider, carMode)) {
                // A failed card resize must not release the virtual display hosting a live navigation task.
                offerRetainedCardRetry(card, SystemClock.uptimeMillis())
                HyperCarRepo.log("CARUI-PREVIEW: 卡片重绑失败，保留高德任务 display=$displayId ${it.message}")
            } else failed(it)
        }.getOrDefault(-1) > 0
    }

    suspend fun suspendProjection() = lock.withLock {
        discardReservation()
        AmapAutoNavigation.stop()
        UcarMapAppearance.stop()
        amapSplashGuard?.cancel()
        clearMapOutputs()
        clearCardRetry()
        retainedForCardRebind = null
        cardTrace.reset(null)
        stopped = true
        fullscreen = false
        try {
            if (displayId > 0) {
                val result = mapDisplay.update(null)
                HyperCarRepo.log("CARUI-PREVIEW: 断开投屏，保留地图/导航 display=$displayId $result")
            }
        } finally {
            MapDiagnostics.stop()
            io.github.hypercar.navigation.AmapLinkProbe.stop()
            // The TextureView owns its SurfaceTexture until its destruction callback.
            val oldBridge = cardBridge
            val oldDisplaySurface = cardDisplaySurface
            val oldSurface = cardSurface
            cardBridge = null
            cardDisplaySurface = null
            cardSurface = null
            fullscreenGpuBridge = null
            releaseCardBridgeAndSurface(oldBridge, oldDisplaySurface, oldSurface)
            target?.let { cards.retire(it.texture) }
        }
    }

    // All parked timer changes run under the projection lifecycle mutex. Do not
    // suspend between accepting the session and cancelling this display's timer.
    internal fun confirmProjection(ticket: Long) {
        if (!stopped && mapDisplay.ticket == ticket && CarUiCaster.projectionGeneration == ticket)
            cancelParkedMap()
    }

    private fun cancelParkedMap() {
        parkedMapCheck?.cancel()
        parkedMapCheck = null
        parked = null
    }

    /** Under the lifecycle lock. Never block the preview mutex on dumpsys. */
    private suspend fun expireParkedMap(pending: ParkedAmap, lastAttempt: Boolean): Boolean {
        val display = pending.display
        val service = display.owner ?: return true
        fun current() = parked === pending && activeProvider == MapProvider.AMAP &&
            pending.due(SystemClock.elapsedRealtime(), mapDisplay, stopped, SpikeShell.userServiceBinder === service)
        if (!current()) return true
        // The actual task is authoritative even if a cold launch reply never reached the app.
        val state = inspectAmapDisplay(display.id, checkEmpty = false, ::current)
        if (!current()) return true
        if (state == AmapOccupant.UNKNOWN && !lastAttempt) {
            HyperCarRepo.log("CARUI-PREVIEW: retire display=${display.id} task unconfirmed, rechecking")
            return false
        }
        // Never broadcast KEY_TYPE=10010 to the whole app. A phone route can be active too.
        val result = SpikeShell.closeUcarDisplay(display.id, service, retiring = true,
            finishUcar = state.ucar, lastAttempt = lastAttempt, current = ::current)
        HyperCarRepo.log("CARUI-PREVIEW: retire display=${display.id} occupant=$state result=$result")
        if (!result.startsWith("OK")) return false
        lock.withLock {
            if (parked === pending && mapDisplay === display && stopped) {
                displayId = -1
                presentation = null
                carMode = false
                activeProvider = null
                parked = null
            }
        }
        return true
    }

    /** Failed reconnects do not buy another grace period. A manual stop takes precedence. */
    internal suspend fun parkAfterProjection(retired: Long, manualThrough: Long,
                                             lifecycle: SessionResourceLifecycle) = lock.withLock {
        val display = mapDisplay
        val manual = display.ticket <= manualThrough
        if (!stopped || display.id <= 0 || display.ticket >= retired || activeProvider != MapProvider.AMAP) return@withLock
        if (!manual && parked?.display === display && parkedMapCheck?.isActive == true) return@withLock
        val now = SystemClock.elapsedRealtime()
        val pending = parked?.takeIf { !manual && it.display === display } ?: ParkedAmap(display, now, manual)
        cancelParkedMap()
        parked = pending
        val wait = (pending.deadline - now).coerceAtLeast(0)
        HyperCarRepo.log("CARUI-PREVIEW: park display=${display.id} ticket=${display.ticket} manual=$manual ucar=$carMode graceMs=$wait")
        parkedMapCheck = scope.launch {
            delay(wait)
            repeat(3) { attempt ->
                if (attempt > 0) delay(1_000L)
                val done = lifecycle.serializeMapExpiry {
                    expireParkedMap(pending, lastAttempt = attempt == 2)
                }
                if (done) return@launch
            }
        }
    }

    suspend fun release() = lock.withLock {
        discardReservation()
        MapApps.resetLaunchSession()
        cancelParkedMap()
        stopped = true
        fullscreen = false
        releaseMapTask()
    }

    private suspend fun discardFailedDisplay(created: ProjectionDisplay, mayHaveTask: Boolean): Boolean {
        val service = created.owner ?: return false
        fun stillOwned() = mapDisplay === created && SpikeShell.userServiceBinder === service
        return created.discardEmptyLaunch({ mapDisplay }, mayHaveTask, tasks = {
            try {
                MediaTaskWindow.snapshot { ShizukuTools.exec(it, 2_000, ::stillOwned) }.takeIf { stillOwned() }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                null
            }
        }) {
            // No task was published. Only the creating service can retire this display.
            displayId = -1
            presentation = null
            carMode = false
            SpikeShell.releaseReservedDisplay(created.id, service)
        }
    }

    private suspend fun route(output: Surface, w: Int, h: Int, nextPresentation: MapPresentation,
                              canStart: (() -> Boolean)? = null,
                              recoveringProvider: MapProvider? = null, resumeRetainedCard: Boolean = false,
                              splitLaunch: Boolean = false, requestActivity: Boolean = true,
                              verifiedEmpty: ProjectionDisplay? = null): Int {
        checkMap(canStart?.invoke() != false) { CarUiText(R.string.car_map_recovery_cancelled) }
        clearMapOutputs()
        val beganAt = SystemClock.uptimeMillis()
        val context = appContext ?: throw CarUiTextError(CarUiText(R.string.car_map_uninitialized), null)
        val session = MapApps.launchSession
        val preferred = CarUiSettings.defaultMap
        val provider = session.resolve(preferred, MapApps.installed(context))
            ?: throw CarUiTextError(CarUiText(R.string.car_map_install), context)
        checkMap(session === MapApps.launchSession && canStart?.invoke() != false) { CarUiText(R.string.car_map_recovery_cancelled) }
        val layout = nextPresentation.nativeLayout(provider)
        val canvas = CarUiCaster.plan
        val mapDpi = provider.projectionDensityDpi(canvas.densityDpi, canvas.height, mapDisplay.dpi.takeIf { activeProvider == provider })
        checkMap(recoveringProvider == null || recoveringProvider == provider && activeProvider == provider) { CarUiText(R.string.car_map_source_changed) }
        if (activeProvider != null && activeProvider != provider) {
            releaseMapTask(terminateProvider = !(activeProvider == MapProvider.AMAP && provider == MapProvider.AMAP_AUTO))
        }
        activeProvider = provider
        val card = target?.takeIf { nextPresentation == MapPresentation.CARD && it === visibleTarget }
        val probe = card?.let { armCardFrame(it, beganAt, deferred = false) }
        // Pin the UserService before the attachment RPC. A replacement can reuse a display ID.
        fun baiduOwner() = if (provider == MapProvider.BAIDU) SpikeShell.userServiceBinder else null
        fun publishOutput(reused: Boolean, activityRequested: Boolean = false) {
            session.onBound(preferred, provider)
            if (provider == MapProvider.AMAP_AUTO) AmapAutoNavigation.bind(context, mapDisplay, session, mapEngineOwner.value)
            else if (provider == MapProvider.AMAP && carMode) UcarMapAppearance.bind(context, mapDisplay, session)
            val surfaceRebind = if (reused && !resumeRetainedCard && card != null && mapDisplay === retainedForCardRebind) {
                MapCardSurfaceRebind(attachedAtMs = SystemClock.uptimeMillis(), routeStartedAtMs = beganAt,
                    activityRequested = activityRequested)
            } else null
            retainedForCardRebind = null
            if (!resumeRetainedCard) clearCardRetry()
            attachedOutput = ProjectionOutput(mapDisplay, nextPresentation, beganAt, displayAlwaysUnlocked,
                cardFirstFrame = probe, surfaceRebind = surfaceRebind,
                backdrop = MapBackdropSource(provider, provider.canRepairBackdrop(carMode, w, h), output,
                    cardDisplaySurface.takeIf { nextPresentation == MapPresentation.CARD }))
            publishCardFrame(probe, reused)
            if (mapDisplay.pendingAmapRetry && card != null && currentProjectionOutput() != null) {
                offerRetainedCardRetry(card, beganAt)
            }
        }
        HyperCarRepo.log("MAP-SCENE: request provider=${provider.id} display=$displayId from=$presentation to=$layout output=$nextPresentation size=${w}x$h dpi=$mapDpi canvas=${canvas.width}x${canvas.height} carMode=$carMode fullscreen=$fullscreen")
        // An unavailable task query at disconnect cannot prove that the launch
        // failed. Recheck on the next attachment, never on the frame path.
        if (mapDisplay.needsLaunchCheck && !resumeRetainedCard) discardFailedDisplay(mapDisplay, mayHaveTask = true)
        fun cardDrew() = card != null && card.lastFrameAtMs >= beganAt
        val reopenEmpty = verifiedEmpty != null && verifiedEmpty === mapDisplay && verifiedEmpty === retainedForCardRebind &&
            verifiedEmpty.owner === SpikeShell.userServiceBinder && verifiedEmpty.ticket == CarUiCaster.projectionGeneration &&
            provider == MapProvider.AMAP && carMode && presentation == layout && !mapDisplay.pendingAmapRetry && !cardDrew()
        if (reopenEmpty) HyperCarRepo.log("CARUI-PREVIEW: reuse display=$displayId occupant=EMPTY reopen=true")
        checkMap(canStart?.invoke() != false) { CarUiText(R.string.car_map_recovery_cancelled) }
        if (displayId > 0) {
            val destination = if (nextPresentation == MapPresentation.CARD) cardBridge else fullscreenGpuBridge
            val changeLayout = requestActivity && carMode && provider == MapProvider.AMAP && (presentation != layout || reopenEmpty)
            if (provider == MapProvider.BAIDU) {
                cardBridge?.retireClusterSource()
                if (nextPresentation == MapPresentation.FULLSCREEN) fullscreenGpuBridge?.retireClusterSource()
            } else if (provider.supportsAmapOutputs && (!changeLayout || reopenEmpty || resumeRetainedCard)) {
                destination?.beginMapAttachment()
            }
            val owner = baiduOwner()
            val update = mapDisplay.update(output, w, h, mapDpi)
            if (update.contains("missing")) {
                HyperCarRepo.log("CARUI-PREVIEW: 地图屏失效，重建输出且不强停地图 $update")
                displayId = -1
                presentation = null
            } else {
                check(update.startsWith("OK")) { update }
                if (changeLayout) {
                    fun restored() = (reopenEmpty || resumeRetainedCard) && cardDrew()
                    // An interrupted command may already have reached the existing task.
                    presentation = null
                    val display = mapDisplay
                    // The resize can still render the previous UCar layout. Arm
                    // before its replacement, not after the only frame has arrived.
                    if (!reopenEmpty && !resumeRetainedCard) destination?.beginMapAttachment()
                    checkMap(restored() || applyAmapLayout(display.id, layout) {
                        !restored() && display === mapDisplay && display.owner === SpikeShell.userServiceBinder &&
                            activeProvider == provider && session === MapApps.launchSession && canStart?.invoke() != false
                    } || restored()) { CarUiText(R.string.car_map_layout_error) }
                }
                presentation = layout
                checkMap(canStart?.invoke() != false) { CarUiText(R.string.car_map_recovery_cancelled) }
                bindMapOutputs(nextPresentation, w, h, owner)
                publishOutput(reused = true, activityRequested = changeLayout)
                // Applying the layout already starts CAR_MAP on the retained display.
                if (resumeRetainedCard && requestActivity && !changeLayout && !cardDrew()) {
                    val id = displayId
                    checkMap(resumeAmapTask(id, layout) {
                        displayId == id && activeProvider == provider && canStart?.invoke() != false && !cardDrew()
                    } || cardDrew()) { CarUiText(R.string.car_map_restore_task_failed) }
                } else if (_cardRetry.value == null) _status.value = null
                MapDiagnostics.start(context, provider, displayId, nextPresentation, carMode)
                if (provider == MapProvider.AMAP) runCatching {
                    io.github.hypercar.navigation.AmapLinkProbe.start(context, mapStarted = true)
                }
                HyperCarRepo.log("CARUI-PREVIEW: 复用地图任务 $update presentation=$presentation")
                return displayId
            }
        }
        _status.value = CarUiText(R.string.car_map_opening, CarUiText(provider.labelRes))
        if (!SpikeShell.isConnected()) {
            val binding = SpikeShell.connect(context)
            checkMap(SpikeShell.isConnected(), binding) { CarUiText(R.string.car_map_shizuku_failed) }
        }
        checkMap(canStart?.invoke() != false) { CarUiText(R.string.car_map_recovery_cancelled) }
        // Auto-cruise belongs to the map app's own projection settings.
        val newDpi = provider.projectionDensityDpi(canvas.densityDpi, canvas.height)
        if (provider == MapProvider.AMAP_AUTO || preferred == MapProvider.AMAP_AUTO || provider == MapProvider.BAIDU) {
            // Auto can fail after drawing into the same surface the phone fallback will reuse.
            cardBridge?.retireClusterSource()
            fullscreenGpuBridge?.retireClusterSource()
        }
        val owner = baiduOwner()
        val service = checkNotNull(SpikeShell.userServiceBinder)
        val ticket = mapDisplay.ticket
        val result = attachReserved(provider, output, w, h, newDpi, service)
            ?: SpikeShell.createDisplay(output, w, h, newDpi, 0, displayName(provider), service)
        val created = ProjectionDisplay.fromShell(ticket, result, createdDpi = newDpi, owner = service)
        mapDisplay = created
        checkMap(displayId > 0, result) { CarUiText(R.string.car_map_create_failed) }
        displayAlwaysUnlocked = SpikeShell.usedAlwaysUnlockedDisplayFlag(result)
        val id = displayId
        // A new pane size retires the texture, not the display's cold launch.
        // Rechecking the texture during Auto task confirmation would tear down
        // a valid task, or leave an empty display if am start was never sent.
        fun sameSession() = session === MapApps.launchSession && (!splitLaunch ||
            card != null && cards.ownsSplitLaunch(card, session) && CarUiCaster.ownsSplitDesktop(ticket) &&
                service === SpikeShell.userServiceBinder && preferred == CarUiSettings.defaultMap)
        fun ownsLaunch() = mapDisplay === created && activeProvider == provider && sameSession() &&
            (splitLaunch || canStart?.invoke() != false)
        fun current() = mapDisplay === created && activeProvider == provider && sameSession() && canStart?.invoke() != false
        var mayHaveTask = false
        fun startAmap(entry: AmapEntry, admission: () -> Boolean): String {
            val reply = SpikeShell.startAmapActivity(id, layout, entry, admission)
            mayHaveTask = !reply.startsWith("SKIP") && !amapStartRejected(reply)
            return reply
        }
        suspend fun retireFailedLaunch(): Int {
            val discarded = discardFailedDisplay(created, mayHaveTask)
            if (splitLaunch && discarded) activeProvider = null
            if (!discarded && mapDisplay === created && provider == MapProvider.AMAP) created.pendingAmapRetry = true
            HyperCarRepo.log("CARUI-PREVIEW: retired map launch provider=${provider.id} display=$id discarded=$discarded")
            return -1
        }
        var autoLaunchUnconfirmed = false
        val launch = if (provider == MapProvider.AMAP) {
            val entry = when {
                recoveringProvider == null -> AmapEntry.CAR_SPLASH
                carMode -> AmapEntry.CAR_MAP
                else -> AmapEntry.PHONE_LAUNCHER
            }
            startAmap(entry, ::ownsLaunch)
        } else {
            val command = if (recoveringProvider == null) provider.carLaunchCommand(id, nextPresentation, true)
                else provider.resumeCommand(id, nextPresentation, carMode)
            try {
                val result = ShizukuTools.exec(command, if (recoveringProvider == null) 12_000 else 3_000, ::ownsLaunch)
                // A lost shell reply can still leave Auto running on this display.
                // Verify it without launching a second map over an uncertain start.
                autoLaunchUnconfirmed = provider == MapProvider.AMAP_AUTO && result.unconfirmed
                mayHaveTask = result.unconfirmed || result.ok && !result.err.contains("Error") && !result.out.contains("Error")
                when {
                    autoLaunchUnconfirmed && confirmMapDisplay(id, provider, ::ownsLaunch) -> "OK"
                    splitLaunch && result.code < 0 && !result.unconfirmed && !ownsLaunch() -> "SKIP retired map launch"
                    !result.ok || result.err.contains("Error") || result.out.contains("Error") ->
                        "ERR ${result.err.ifBlank { result.out }}"
                    provider == MapProvider.AMAP_AUTO && !confirmMapDisplay(id, provider, ::ownsLaunch) ->
                        "ERR Auto task not found on display=$id"
                    else -> "OK"
                }
            } catch (e: Exception) {
                if (e is CancellationException || provider != MapProvider.AMAP_AUTO) throw e
                "ERR Auto launch ${e.javaClass.simpleName}"
            }
        }
        val started = launch.startsWith("OK")
        if (launch.startsWith("SKIP")) {
            // ActivityManager was never called. Never reuse an empty display or
            // treat a retired Auto admission as evidence to switch to phone AMap.
            val recoveringUcar = resumeRetainedCard && carMode
            retireFailedLaunch()
            if (recoveringUcar && displayId <= 0) carMode = true
            throw CarUiTextError(CarUiText(R.string.car_map_recovery_cancelled), context)
        }
        if (!started && provider == MapProvider.AMAP_AUTO) {
            if (splitLaunch && !sameSession()) return retireFailedLaunch()
            releaseMapTask(terminateProvider = false)
            val installed = MapApps.installed(context)
            checkMap(sameSession() && (splitLaunch || canStart?.invoke() != false)) {
                CarUiText(R.string.car_map_recovery_cancelled)
            }
            checkMap(session.fallbackToPhone(installed, unconfirmed = autoLaunchUnconfirmed), launch) {
                CarUiText(R.string.car_map_launch_check, CarUiText(provider.labelRes))
            }
            HyperCarRepo.log("CARUI-PREVIEW: 高德车机版启动失败，本次投屏回退手机版高德")
            // The next pane inherits the fallback decision. Do not retry Auto
            // or create the replacement on a retired texture.
            if (splitLaunch && canStart?.invoke() == false) return -1
            // A replacement phone display needs the normal UCar entry, even during Auto recovery.
            return route(output, w, h, nextPresentation, {
                sameSession() && canStart?.invoke() != false
            }, splitLaunch = splitLaunch)
        }
        suspend fun preparePhone(entry: AmapEntry) {
            HyperCarRepo.log("CARUI-PREVIEW: 车联入口不可用，回退手机地图 $launch")
            // Native Ucar activities already support landscape. Compat changes kill the app,
            // so only the portrait-locked phone fallback needs them, once before its launch.
            if (entry == AmapEntry.PHONE_SPLASH && compatProvider != provider) {
                compatProvider = provider
                HyperCarRepo.log("CARUI-PREVIEW: ${MapCompat.enable(provider.packageName)}")
            }
        }
        val splitStart = if (splitLaunch && provider == MapProvider.AMAP && recoveringProvider == null) {
            finishSplitAmapStart(launch, ::ownsLaunch,
                confirmTask = { confirmMapDisplay(id, provider, ::ownsLaunch) },
                preparePhone = {
                    val tasks = try {
                        MediaTaskWindow.snapshot { ShizukuTools.exec(it, 2_000, ::ownsLaunch) }
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                        null
                    }
                    val entry = splitAmapPhoneEntry(preferred, id, tasks,
                        navigating = MusicNotificationListener.hasNavigationNotification(provider) == true)
                    if (entry != null && ownsLaunch()) preparePhone(entry)
                    entry
                },
                startPhone = ::startAmap)
        } else null
        if (splitStart == SplitAmapStart.RETIRED) return retireFailedLaunch()
        if (started || splitStart == SplitAmapStart.UCAR) {
            carMode = provider.usesCarInterface && (recoveringProvider == null || carMode)
            presentation = layout
            // The splash guard follows the activity even if only the card changed.
            if (provider == MapProvider.AMAP && carMode && recoveringProvider == null && ownsLaunch()) {
                watchAmapColdStart(mapDisplay, session, layout, splitLaunch)
            }
        } else if (splitStart != null) {
            carMode = false
            presentation = layout
            if (splitStart != SplitAmapStart.PHONE) {
                mapDisplay.pendingAmapRetry = true
                HyperCarRepo.log("CARUI-PREVIEW: 分栏地图启动待重试 display=$id result=$splitStart")
            }
        }
        if (splitLaunch) {
            // A divider drag retires only the surface. Leave a started task for
            // the new card, but never let it reuse a known empty display.
            if (!started && splitStart == null) {
                val result = retireFailedLaunch()
                if (sameSession() && canStart?.invoke() != false) {
                    _status.value = CarUiText(R.string.car_map_launch_check, CarUiText(provider.labelRes))
                }
                return result
            }
            if (!current()) return if (started || splitStart == SplitAmapStart.UCAR ||
                splitStart == SplitAmapStart.PHONE || sameSession()) id else retireFailedLaunch()
        } else checkMap(current()) { CarUiText(R.string.car_map_recovery_cancelled) }
        if (!started && splitStart == null) {
            checkMap(recoveringProvider == null) { CarUiText(R.string.car_map_restore_task_failed) }
            checkMap(provider == MapProvider.AMAP, launch) { CarUiText(R.string.car_map_launch_check, CarUiText(provider.labelRes)) }
            val entry = phoneFallbackEntry(preferred)
            preparePhone(entry)
            checkMap(current()) { CarUiText(R.string.car_map_recovery_cancelled) }
            val fallback = SpikeShell.startAmapActivity(id, layout, entry, ::current)
            checkMap(fallback.startsWith("OK"), fallback) { CarUiText(R.string.car_map_launch_failed, CarUiText(provider.labelRes)) }
            carMode = false
            presentation = layout
            checkMap(current()) { CarUiText(R.string.car_map_recovery_cancelled) }
        }
        MapDiagnostics.start(context, provider, displayId, nextPresentation, carMode)
        if (provider == MapProvider.AMAP) runCatching {
            io.github.hypercar.navigation.AmapLinkProbe.start(context, mapStarted = true)
        }
        if (splitLaunch && !current()) return id
        bindMapOutputs(nextPresentation, w, h, owner)
        publishOutput(reused = false)
        HyperCarRepo.log("CARUI-PREVIEW: ${context.getString(provider.labelRes)}初次启动 display=$displayId carMode=$carMode ${w}x$h dpi=$newDpi presentation=$presentation")
        if (provider.usesCarInterface) HyperCarRepo.log("CARUI-PREVIEW: 自动巡航跟随${context.getString(provider.labelRes)}原生设置")
        if (!resumeRetainedCard && _cardRetry.value == null) _status.value = null
        return displayId
    }

    private fun watchAmapColdStart(
        targetDisplay: ProjectionDisplay,
        session: MapLaunchSession,
        layout: MapPresentation,
        splitLaunch: Boolean,
    ) {
        amapSplashGuard?.cancel()
        val id = targetDisplay.id
        fun stillTarget() = mapDisplay === targetDisplay && !stopped &&
            activeProvider == MapProvider.AMAP && carMode && session === MapApps.launchSession &&
            presentation == layout && (!splitLaunch || CarUiCaster.ownsSplitDesktop(targetDisplay.ticket))
        amapSplashGuard = scope.launch {
            // UcarSplashActivity finishes right after launching UcarMapActivity. When Android's BAL
            // blocks that second hop (e.g. appSwitchState=0 right after Home), the display is left empty.
            guardAmapColdStart(
                displayId = id,
                stillTarget = ::stillTarget,
                readSnapshot = {
                    ShizukuTools.exec(
                        "dumpsys activity activities | grep -E '^(Display #|[[:space:]]*(topResumedActivity=|mResumedActivity:))'",
                        2_500,
                        ::stillTarget,
                    ).takeIf { it.ok }?.out
                },
                launchMap = {
                    lock.withLock {
                        if (!stillTarget()) return@withLock null
                        SpikeShell.startAmapActivity(id, layout, AmapEntry.CAR_MAP, ::stillTarget)
                    }
                },
                onRecovered = { recovery ->
                    HyperCarRepo.log("CARUI-PREVIEW: 高德冷启动 Splash 跳转未落地，直接拉起 UcarMapActivity display=$id layout=$layout result=$recovery")
                },
                onError = { e ->
                    HyperCarRepo.log("CARUI-PREVIEW: 高德冷启动兜底检测异常 display=$id ${e.javaClass.simpleName}: ${e.message}")
                },
            )
        }
    }

    // Single-task launchers can report success while keeping the activity on another display.
    private suspend fun confirmMapDisplay(id: Int, provider: MapProvider, current: () -> Boolean) =
        MapApps.confirmMapDisplay(id, provider, current) {
            MediaTaskWindow.snapshot { ShizukuTools.exec(it, 2_000, current) }
        }

    private suspend fun releaseMapTask(terminateProvider: Boolean = true) {
        AmapAutoNavigation.stop()
        UcarMapAppearance.stop()
        amapSplashGuard?.cancel()
        clearMapOutputs()
        clearCardRetry()
        MapDiagnostics.stop()
        io.github.hypercar.navigation.AmapLinkProbe.stop()
        mapDisplay.release()
        if (activeProvider == MapProvider.BAIDU) {
            cardBridge?.retireClusterSource()
            fullscreenGpuBridge?.retireClusterSource()
        }
        displayId = -1
        carMode = false
        presentation = null
        if (terminateProvider) {
            activeProvider?.takeIf { it == MapProvider.BAIDU }?.let { provider ->
                ShizukuTools.exec("am force-stop ${provider.packageName}", 5000)
            }
            compatProvider?.let { MapCompat.disable(it.packageName) }
            compatProvider = null
        }
        activeProvider = null
    }

    private inline fun checkMap(condition: Boolean, diagnostic: String? = null, message: () -> CarUiText) {
        if (!condition) throw CarUiTextError(message(), appContext, diagnostic)
    }

    private suspend fun failed(error: Throwable) {
        if (error is CancellationException) throw error
        // A projection failure does not authorize ending the user's navigation.
        runCatching { releaseMapTask(terminateProvider = false) }
        _status.value = error.asCarUiText(R.string.car_map_retry_needed)
        HyperCarRepo.log("CARUI-PREVIEW: ${error.message}")
    }
}

private class MapTextureView(context: android.content.Context) : TextureView(context) {
    lateinit var cancelTouches: () -> Unit
}

/**
 * Only custom layouts need a viewport. Android dispatches touch through the child's
 * inverse matrix, including multi-touch and excluding unused letterbox margins.
 * The cluster samples upstream of this transform, from the original EGL texture.
 */
private class MapViewport(val map: MapTextureView) : android.widget.FrameLayout(map.context) {
    private val canvas = MapCanvas()
    var viewport: DisplayRect? = null
        set(value) {
            if (field == value) return
            map.cancelTouches()
            field = value
            requestLayout()
        }
    init {
        addView(map)
        map.pivotX = 0f
        map.pivotY = 0f
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        val (sourceW, sourceH) = canvas.resolve(w, h)
        map.measure(MeasureSpec.makeMeasureSpec(sourceW, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(sourceH, MeasureSpec.EXACTLY))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        if (changed) map.cancelTouches()
        val bounds = DisplayRect(0, 0, r - l, b - t)
        val fit = MapFit.inside(map.measuredWidth, map.measuredHeight, viewport?.intersect(bounds) ?: bounds)
        map.layout(fit.x, fit.y, fit.x + map.measuredWidth, fit.y + map.measuredHeight)
        map.scaleX = fit.scale
        map.scaleY = fit.scale
    }
}

@Composable
internal fun MapPreviewView(modifier: Modifier, themed: Boolean, interactive: Boolean,
    desktopSession: MapLaunchSession, viewport: DisplayRect? = null) {
    val description = carString(R.string.car_navigation)
    AndroidView(modifier = modifier, factory = { context ->
        MapPreview.init(context)
        val map = MapTextureView(context).apply {
            isOpaque = false
            var gesture: MapPreview.CardGesture? = null
            cancelTouches = {
                gesture?.retire()
                gesture = null
                parent?.requestDisallowInterceptTouchEvent(false)
            }
            // Map controls, taps, pinch and drag all belong to the map app.
            // A gesture without a fresh DOWN on this texture cannot be resumed.
            setOnTouchListener { view, event ->
                val action = event.actionMasked
                if (action == MotionEvent.ACTION_DOWN) {
                    gesture?.retire()
                    gesture = surfaceTexture?.let { MapPreview.acquireCardTouch(it, width, height) }
                    if (gesture != null) view.parent?.requestDisallowInterceptTouchEvent(true)
                }
                gesture?.let { MapPreview.forwardCardTouch(it, event, width, height) }
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    gesture = null
                    view.parent?.requestDisallowInterceptTouchEvent(false)
                }
                true
            }
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                    MapPreview.attach(texture, width, height, desktopSession)
                }
                override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
                    MapPreview.attach(texture, width, height, desktopSession, resize = true)
                }
                override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                    cancelTouches()
                    MapPreview.detach(texture)
                    return false
                }
                override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = MapPreview.onCardFrame(texture)
            }
        }
        if (themed) MapViewport(map) else map
    }, update = { host ->
        if (host is MapViewport) host.viewport = viewport
        val map = if (host is MapViewport) host.map else host as MapTextureView
        // A cancelled divider drag can leave the same texture in place.
        if (map.isEnabled && !interactive) map.cancelTouches()
        map.isEnabled = interactive
        map.contentDescription = description
    })
}
