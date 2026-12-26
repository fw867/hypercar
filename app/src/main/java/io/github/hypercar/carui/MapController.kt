package io.github.hypercar.carui

import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import io.github.hypercar.R
import io.github.hypercar.core.MainScreenFirstFrame
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.spike.IMapCardTouchAdmission
import io.github.hypercar.spike.SpikeCaster
import io.github.hypercar.spike.SpikeShell
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Fullscreen encoding and touch routing for Amap's persistent display, shared with the home card. */
object MapController {

    private const val TAG = "CARUI-MAP"
    private var W = 1920
    private var H = 720

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val transitions = Mutex()

    private var appContext: Context? = null
    @Volatile private var homeCaster: SpikeCaster? = null
    @Volatile private var mapCaster: SpikeCaster? = null
    @Volatile private var mapOverlay: MapHomeOverlay? = null
    @Volatile private var imeDiagnostics: MapImeDiagnostics? = null
    @Volatile private var mapDisplayId = -1
    internal val fullscreenDisplayId: Int get() = if (mapActive) mapDisplayId else -1
    internal val lastFullscreenFrameAtMs: Long? get() = mapOverlay?.lastFrameAtMs
    internal val fullscreenEncoder get() = mapCaster.takeIf { fullscreenInputActive }
    // The request changes before switchingVideoSource or the visible page can change.
    internal fun stablePageRequest(page: CarTouchPage.Stamp): Any? =
        pageRequest.get().takeIf { it.fullscreen == page.map && touchPage.snapshot() == page && !switchingVideoSource }

    internal fun redrawIdleMap(current: () -> Boolean) {
        val overlay = mapOverlay ?: return
        overlay.refreshFrame { current() && fullscreenInputActive && mapOverlay === overlay }
    }

    internal suspend fun refreshLockedProjection(
        target: LockedProjectionProbe.Target, service: android.os.IBinder, probe: LockedProjectionProbe,
        current: () -> Boolean,
    ): Boolean = transitions.withLock {
        if (!current() || switchingVideoSource || target.page != touchPage.snapshot()) return@withLock false
        val encoder = target.encoder
        if (target.page.map) {
            val overlay = mapOverlay ?: return@withLock false
            val output = target.output ?: return@withLock false
            if (encoder !== fullscreenEncoder || output.mode != MapPresentation.FULLSCREEN ||
                output !== MapPreview.currentProjectionOutput() || output.display.id != fullscreenDisplayId) return@withLock false
            val dispatched = probe.claim(target, current) ?: return@withLock false
            if (!SpikeShell.refreshProjectionSurface(service, fullscreenDisplayId, overlay.inputSurface,
                    map = true, current = current)) return@withLock false
            if (!current() || !encoder.requestProjectionSync(target.binding)) return@withLock false
            overlay.refreshFrame(dispatched) { current() && fullscreenInputActive && mapOverlay === overlay && mapCaster === encoder }
        } else {
            val window = target.home ?: return@withLock false
            val surface = target.stream.surface
            if (encoder !== homeCaster || window !== CarHomeWindow.current) return@withLock false
            val reconnect = probe.reconnectHome
            val dispatched = probe.claim(target, current) ?: return@withLock false
            // A private Presentation owns its Surface locally. Only invalidate its content.
            if (reconnect) {
                val result = SpikeShell.reconnectLockedHomeSurface(service, window.displayId, surface, current)
                if (result != "OK") {
                    HyperCarRepo.log("CARUI: locked_home_rebind displayId=${window.displayId} result=$result")
                    return@withLock false
                }
            } else if (target.presentation == null) {
                if (!SpikeShell.refreshProjectionSurface(service, window.displayId, surface,
                        map = false, current = current)) return@withLock false
            } else if (!target.presentation.active) return@withLock false
            if (!current() || !encoder.requestProjectionSync(target.binding)) return@withLock false
            window.root.post {
                if (current() && window === CarHomeWindow.current && window.root.isAttachedToWindow) {
                    if (reconnect) window.root.requestLayout()
                    window.root.invalidate()
                    window.refreshFrame()
                    dispatched()
                }
            }
        }
    }

    internal suspend fun rebindVideoEngine(home: SpikeCaster, engineToken: Long,
                                          trace: MainScreenFirstFrame?, current: () -> Boolean): Boolean =
        transitions.withLock {
            if (homeCaster !== home || !current()) return@withLock false
            val overlay = mapOverlay.takeIf { mapActive }
            overlay?.stopPerformanceSampling()
            home.rebindVideoEngine(engineToken, trace)
            if (mapActive) {
                mapCaster?.rebindVideoEngine(engineToken, trace)
                overlay?.startPerformanceSampling()
                if (engineToken != 0L) overlay?.refreshFrame()
            }
            true
        }
    internal class PageRequest(val fullscreen: Boolean) {
        var wasShown = false // Written under transitions.
    }

    /** One voice turn can promote only the page it observed, never a newer home request. */
    internal class VoicePage(
        private val pages: AtomicReference<PageRequest>,
        private val display: () -> MapPreview.ProjectionDisplay? = { null },
        private val blocked: () -> Boolean = { false },
        private val valid: () -> Boolean,
    ) {
        private val initial = pages.get()
        private val fullscreen = if (initial.fullscreen) initial else PageRequest(true)
        val initialDisplay = display()

        fun current(): Boolean {
            val page = pages.get()
            return (page === initial || page === fullscreen) && valid() && !blocked() &&
                (initialDisplay == null || display() === initialDisplay)
        }

        fun canTapAmap(target: MapPreview.ProjectionDisplay, provider: MapProvider?) =
            provider == MapProvider.AMAP && current() && display() === target

        // Stopping remains available under limitedUI. Never stop a replacement display,
        // even when the old page had no display or Android has reused its numeric ID.
        fun claimStop(): PageRequest? {
            if (!valid() || display() !== initialDisplay) return null
            return PageRequest(false).takeIf { pages.compareAndSet(initial, it) }
        }

        fun promote(queue: (PageRequest) -> Unit): Boolean {
            if (!current()) return false
            if (pages.get() === fullscreen) return true
            if (!pages.compareAndSet(initial, fullscreen)) return false
            queue(fullscreen)
            return true
        }

        suspend fun awaitFullscreen(active: () -> Boolean, queue: (PageRequest) -> Unit, exit: (PageRequest) -> Unit): Boolean {
            if (!promote(queue)) return false
            var ready = false
            try {
                ready = kotlinx.coroutines.withTimeoutOrNull(12_000) {
                    while (current() && !active()) kotlinx.coroutines.delay(100)
                    current() && active()
                } == true
                return ready
            } finally {
                // Never cancel a manual entry we joined, or an entry that superseded ours.
                if (!ready && fullscreen !== initial) {
                    val home = PageRequest(false)
                    if (pages.compareAndSet(fullscreen, home)) exit(home)
                }
            }
        }
    }
    private val pageRequest = AtomicReference(PageRequest(false))
    private val fullscreenRequested get() = pageRequest.get().fullscreen
    internal enum class LockState { NORMAL, LOCKED, RECOVERING, RETRY }
    private val lockState = MutableStateFlow(LockState.NORMAL)
    internal val mapLockState = lockState.asStateFlow()
    internal val mapPausedForLock get() = lockState.value != LockState.NORMAL
    private val retries = AtomicLong()
    internal val mapUnlockRetryRequest get() = retries.get()
    private var nextLockRestoreAt = 0L
    @Volatile internal var switchingVideoSource = false
        private set
    @Volatile private var resettingFullscreenLayout = false
    internal val fullscreenInputActive get() = mapActive && fullscreenRequested && !mapPausedForLock &&
        !switchingVideoSource && !resettingFullscreenLayout

    private val touchPage = CarTouchPage()
    val mapActive: Boolean get() = touchPage.snapshot().map
    private fun showMapPage(show: Boolean) {
        touchPage.showMap(show)
        CarHomeWindow.current?.updateHeartbeat()
    }
    internal fun touchPageStamp() = touchPage.snapshot()
    internal fun invalidateHomeLayoutTouch() = touchPage.invalidateHomeLayout()
    internal val screenCycle get() = touchPage.snapshot().screenCycle
    internal fun advanceScreenCycle(): Long = touchPage.advanceScreenCycle()

    internal fun recoveryTarget(): MapRecoveryTarget? =
        MapPreview.visibleRecoveryCard()?.let { MapRecoveryTarget(pageRequest.get(), it) }

    internal suspend fun rebindRetainedCard(output: MapPreview.ProjectionOutput, expected: MapRecoveryTarget,
                                            sessionCurrent: () -> Boolean, canDetach: () -> Boolean) = transitions.withLock {
        fun canStart() = sessionCurrent() && canDetach() && homeCaster != null && !mapPausedForLock &&
            !mapActive && !fullscreenRequested && recoveryTarget() == expected
        if (canStart()) MapPreview.rebindRetainedCard(output, sessionCurrent, ::canStart)
    }

    private var downX = 0
    private var downY = 0
    private var lastX = 0
    private var lastY = 0
    private var downAt = 0L
    private var moved = false
    private var exitGesture = false
    private var suppressedGesture = false
    private var pressedCall: MapCallPopup? = null
    private var pressedCallAction: CarCallAction? = null
    private var wakingControl = false
    private var pressedOverlay: MapHomeOverlay? = null
    private var pressedControl: MapControl? = null
    private var touchLogs = 0
    private val touchExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "carui-map-touch").apply { isDaemon = true }
    }
    private val zoomDispatcher by lazy { touchExecutor.asCoroutineDispatcher() }

    internal suspend fun zoomWhenIdle(action: () -> Boolean): Boolean =
        withContext(zoomDispatcher) { injectedDownAt == null && fullscreenInputActive && action() }

    private var lastMoveInjectAt = 0L
    // Accessed only by touchExecutor, including cancellation on a receiver limit change.
    private var injectedDownAt: Long? = null
    private var injectedMoveSeen = false
    private var injectedDisplay = -1
    private var injectedCancel: CarTouchFrame? = null
    private var injectedAdmission: IMapCardTouchAdmission? = null
    private var touchAdmission: IMapCardTouchAdmission? = null

    suspend fun init(context: Context, home: SpikeCaster) = transitions.withLock {
        appContext = context.applicationContext
        MapPreview.init(context)
        homeCaster = home
        W = CarUiCaster.plan.width
        H = CarUiCaster.plan.height
        MapPreview.resumePreview()
    }

    /** Report the current page's canvas only to the engine that owns it. */
    internal suspend fun refreshVideoSize(home: SpikeCaster, engineToken: Long, current: () -> Boolean) =
        transitions.withLock {
            if (homeCaster === home && current()) {
                (mapCaster.takeIf { mapActive } ?: home).reportVideoSize(engineToken)
            }
        }

    fun requestEnter() = requestEnter(touchPage.snapshot())

    internal fun requestEnter(expectedPage: CarTouchPage.Stamp) {
        val expectedHome = homeCaster ?: return
        if (mapPausedForLock || receiverBlocksMap() || touchPage.snapshot() != expectedPage) return
        val request = PageRequest(true)
        if (pageRequest.updateAndGet { if (it.fullscreen) it else request } !== request) return
        queueEnter(expectedHome, expectedPage, request)
    }

    private fun queueEnter(expectedHome: SpikeCaster, expectedPage: CarTouchPage.Stamp, request: PageRequest,
                           allowed: () -> Boolean = { true }) {
        scope.launch {
            transitions.withLock {
                fun current() = pageRequest.get() === request && !mapPausedForLock && !receiverBlocksMap() &&
                    touchPage.snapshot() == expectedPage && homeCaster === expectedHome && allowed()
                if (current() && !mapActive) {
                    HyperCarRepo.log("CARUI-MAP: ${enter(::current)}")
                }
                if (mapActive) request.wasShown = true
                else pageRequest.compareAndSet(request, PageRequest(false))
            }
        }
    }

    fun requestExit() {
        val expectedHome = homeCaster ?: return
        val request = PageRequest(false)
        pageRequest.set(request)
        finishExitRequest(expectedHome, request)
    }

    internal enum class VoiceMapResult {
        NAVIGATION, SEARCH, SEARCH_LIMIT, UNSUPPORTED_FAVORITE, EXITED_MAP, ALREADY_HOME, STOP_SENT, FAILED
    }

    internal suspend fun navigateFromVoice(
        context: Context,
        isCurrent: () -> Boolean,
        destination: String? = null,
        homeOrWork: String? = null,
        stop: Boolean = false,
    ): VoiceMapResult {
        val appCtx = context.applicationContext
        val home = homeCaster ?: return VoiceMapResult.FAILED
        val page = VoicePage(pageRequest, MapPreview::diagnosticDisplay, ::receiverBlocksMap) {
            isCurrent() && homeCaster === home && !mapPausedForLock
        }
        val origin = touchPage.snapshot()
        val provider = MapApps.selected(appCtx) ?: return VoiceMapResult.FAILED
        if (!isCurrent() || provider == MapProvider.AMAP_AUTO) return VoiceMapResult.FAILED
        if (stop) {
            // Finish the transition on the map owner's scope even if the voice turn is cancelled.
            return scope.async {
                transitions.withLock {
                    if (touchPage.snapshot() != origin) return@withLock VoiceMapResult.FAILED
                    val request = page.claimStop() ?: return@withLock VoiceMapResult.FAILED
                    val stopSent = provider == MapProvider.AMAP &&
                        runCatching {
                            appCtx.sendBroadcast(android.content.Intent("AUTONAVI_STANDARD_BROADCAST_RECV").apply {
                                setPackage(provider.packageName)
                                putExtra("KEY_TYPE", 10010)
                            })
                        }.isSuccess
                    val wasActive = mapActive
                    if (wasActive) exit()
                    when {
                        pageRequest.get() !== request || homeCaster !== home || mapActive -> VoiceMapResult.FAILED
                        wasActive -> VoiceMapResult.EXITED_MAP
                        stopSent -> VoiceMapResult.STOP_SENT
                        else -> VoiceMapResult.ALREADY_HOME
                    }
                }
            }.await()
        }
        val query = destination?.trim().orEmpty()
        val uri = buildNavigationUri(provider, query, homeOrWork) ?: return if (provider == MapProvider.YANDEX && homeOrWork != null)
            VoiceMapResult.UNSUPPORTED_FAVORITE else VoiceMapResult.FAILED
        if (!page.current() || (mapActive && !fullscreenRequested)) return VoiceMapResult.FAILED
        fun queue(request: PageRequest) = queueEnter(home, origin, request, page::current)
        if (page.initialDisplay == null || (fullscreenRequested && !mapActive)) {
            if (!page.awaitFullscreen({ mapActive }, ::queue, { finishExitRequest(home, it) })) return VoiceMapResult.FAILED
        }
        val display = MapPreview.diagnosticDisplay() ?: return VoiceMapResult.FAILED
        val targetDisplayId = display.id
        fun current() = page.current() && MapPreview.diagnosticDisplay() === display &&
            (!mapActive || fullscreenDisplayId == targetDisplayId) && MapPreview.projectedProvider.value == provider
        if (!current() || !io.github.hypercar.shizuku.ShizukuTools.isReady) return VoiceMapResult.FAILED
        // A normal startActivity fallback can deliver the destination to the phone instead.
        val ok = run {
            val cmd = if (provider == MapProvider.AMAP) {
                val ucarUri = uri.replaceFirst("androidamap://", "amapuriucar://")
                "am start --display $targetDisplayId -a com.ucar.intent.action.UCAR " +
                    "-c com.ucar.intent.category.UCAR " +
                    "-n ${provider.packageName}/com.autonavi.map.activity.UcarSplashActivity " +
                    "--ez isUcarMode true --ei screenMode 1 --ei displayId $targetDisplayId " +
                    "--ez isUCarNaviUseVerticalScreenLayout false " +
                    "-d ${io.github.hypercar.shizuku.shellQuote(ucarUri)}"
            } else {
                "am start --display $targetDisplayId -a android.intent.action.VIEW " +
                    "-p ${provider.packageName} -d ${io.github.hypercar.shizuku.shellQuote(uri)}"
            }
            runCatching {
                suspend fun start(guard: () -> Boolean) = io.github.hypercar.shizuku.ShizukuTools.exec(cmd, canStart = guard)
                val result = if (provider == MapProvider.YANDEX) {
                    YandexSearchBudget.launch(appCtx, ::current, ::start)
                        ?: return if (current()) VoiceMapResult.SEARCH_LIMIT else VoiceMapResult.FAILED
                } else start(::current)
                result.ok && !result.err.contains("Error") && !result.out.contains("Error")
            }.getOrElse { if (it is CancellationException) throw it else false }
        } && current()
        if (ok) {
            if (!current() || !page.promote { queueEnter(home, origin, it, ::current) }) return VoiceMapResult.FAILED
            val targetKind = when {
                !homeOrWork.isNullOrBlank() -> homeOrWork
                query.isNotBlank() -> "destination"
                else -> "none"
            }
            HyperCarRepo.log("CARUI-VOICE: 地图请求已发送 provider=${provider.id} display=$targetDisplayId target=$targetKind")
        }
        return when {
            !ok -> VoiceMapResult.FAILED
            provider == MapProvider.YANDEX -> VoiceMapResult.SEARCH
            else -> VoiceMapResult.NAVIGATION
        }
    }

    @Volatile private var cachedAmapVoiceButton: Triple<Int, Int, Pair<Int, Int>>? = null

    /** Directly wake AMap's built-in voice assistant (小德) by tapping its voice button on the map virtual display. */
    fun wakeAmapVoice(context: Context) {
        if (receiverBlocksMap() || mapPausedForLock) return
        val home = homeCaster ?: return
        val session = MapApps.launchSession
        val origin = touchPage.snapshot()
        val page = VoicePage(pageRequest, MapPreview::diagnosticDisplay, ::receiverBlocksMap) {
            homeCaster === home && MapApps.launchSession === session && !mapPausedForLock
        }
        val wasFullscreen = mapActive
        scope.launch {
            if (MapApps.selected(context) != MapProvider.AMAP ||
                !page.promote { queueEnter(home, origin, it, page::current) }) return@launch
            if (!wasFullscreen) kotlinx.coroutines.delay(450)
            val display = MapPreview.diagnosticDisplay() ?: return@launch
            val targetDisplayId = display.id
            fun current() = page.canTapAmap(display, MapPreview.projectedProvider.value)
            if (!current() || !io.github.hypercar.shizuku.ShizukuTools.isReady) {
                HyperCarRepo.log("CARUI-VOICE: 唤醒小德失败 display=$targetDisplayId shizukuReady=${io.github.hypercar.shizuku.ShizukuTools.isReady}")
                return@launch
            }
            val cached = cachedAmapVoiceButton?.takeIf { it.first == W && it.second == H }?.third
            val point = cached ?: findAmapVoiceButtonViaUiDump()?.also {
                cachedAmapVoiceButton = Triple(W, H, it)
            }
            if (point != null) {
                if (!current()) return@launch
                val (cx, cy) = point
                val tapRes = SpikeShell.tap(targetDisplayId, cx, cy)
                val ok = !tapRes.startsWith("ERR")
                if (!ok) {
                    runCatching { io.github.hypercar.shizuku.ShizukuTools.exec("input -d $targetDisplayId tap $cx $cy", canStart = ::current) }
                }
                HyperCarRepo.log("CARUI-VOICE: 唤醒高德小德语音 display=$targetDisplayId tap=($cx,$cy) cached=${cached != null} res=$tapRes")
            } else {
                HyperCarRepo.log("CARUI-VOICE: 未在高德地图页面找到小德语音图标 display=$targetDisplayId")
            }
        }
    }

    private suspend fun findAmapVoiceButtonViaUiDump(): Pair<Int, Int>? {
        val dumpPath = "/data/local/tmp/hc_amap_voice.xml"
        val res = runCatching {
            io.github.hypercar.shizuku.ShizukuTools.exec(
                "uiautomator dump $dumpPath >/dev/null 2>&1 && cat $dumpPath && rm -f $dumpPath",
                timeoutMs = 5_000,
            )
        }.getOrNull() ?: return null
        val xml = res.out
        if (xml.isBlank()) return null
        return parseAmapVoiceButtonCenter(xml)
    }

    internal fun parseAmapVoiceButtonCenter(xml: String): Pair<Int, Int>? {
        val nodeRegex = Regex("<node\\s+[^>]+>")
        val boundsRegex = Regex("""bounds="\[(\d+),(\d+)]\[(\d+),(\d+)]"""")
        var fallback: Pair<Int, Int>? = null
        for (match in nodeRegex.findAll(xml)) {
            val tag = match.value
            if (!tag.contains("""package="com.autonavi.minimap"""")) continue
            val isPrimary = tag.contains("语音对话")
            val isFallback = tag.contains("语音输入")
            if (!isPrimary && !isFallback) continue
            val b = boundsRegex.find(tag) ?: continue
            val x1 = b.groupValues[1].toIntOrNull() ?: continue
            val y1 = b.groupValues[2].toIntOrNull() ?: continue
            val x2 = b.groupValues[3].toIntOrNull() ?: continue
            val y2 = b.groupValues[4].toIntOrNull() ?: continue
            val center = ((x1 + x2) / 2) to ((y1 + y2) / 2)
            if (isPrimary) return center
            if (fallback == null) fallback = center
        }
        return fallback
    }

    internal fun buildNavigationUri(provider: MapProvider, destination: String, homeOrWork: String?): String? {
        if (homeOrWork != null) {
            return when (provider) {
                MapProvider.AMAP -> {
                    val dest = if (homeOrWork == "home") "home" else "corp"
                    "androidamap://navi?sourceApplication=hypercar&poiname=${android.net.Uri.encode(if (dest == "home") "家" else "公司")}&dev=0&style=2"
                }
                MapProvider.BAIDU -> {
                    val label = if (homeOrWork == "home") "家" else "公司"
                    "baidumap://map/navi?query=${android.net.Uri.encode(label)}&src=hypercar"
                }
                MapProvider.GOOGLE -> {
                    val label = if (homeOrWork == "home") "home" else "work"
                    "google.navigation:q=${android.net.Uri.encode(label)}"
                }
                MapProvider.YANDEX, MapProvider.AMAP_AUTO -> null
            }
        }
        if (destination.isBlank()) return null
        val encoded = android.net.Uri.encode(destination)
        return when (provider) {
            MapProvider.AMAP -> "androidamap://keywordNavi?sourceApplication=hypercar&keyword=$encoded&style=2"
            MapProvider.BAIDU -> "baidumap://map/navi?query=$encoded&src=hypercar"
            MapProvider.GOOGLE -> "google.navigation:q=$encoded"
            MapProvider.YANDEX -> "yandexnavi://map_search?text=$encoded"
            MapProvider.AMAP_AUTO -> null
        }
    }

    private fun finishExitRequest(expectedHome: SpikeCaster, request: PageRequest) {
        scope.launch {
            transitions.withLock {
                if (pageRequest.get() === request && mapActive && homeCaster === expectedHome)
                    HyperCarRepo.log("CARUI-MAP: ${exit()}")
            }
        }
    }

    internal fun cancelPendingFullscreen(): Boolean {
        val expectedHome = homeCaster ?: return false
        if (mapActive && !mapPausedForLock) return false
        val exit = PageRequest(false)
        // Either invalidate the card's voice launch or cancel the entry that just won
        // promotion. Never displace an exit already in progress or consume HOME's BACK.
        val pending = pageRequest.getAndUpdate {
            if (!it.fullscreen && (mapActive || switchingVideoSource)) it else exit
        }
        if (!pending.fullscreen) return false
        finishExitRequest(expectedHome, exit)
        return true
    }

    internal fun requestMapUnlockRetry() {
        if (lockState.compareAndSet(LockState.RETRY, LockState.RECOVERING)) retries.incrementAndGet()
    }

    internal fun requestRetainedCardRetry(token: Any) {
        val home = homeCaster ?: return
        val target = recoveryTarget() ?: return
        val cycle = screenCycle
        scope.launch {
            transitions.withLock {
                fun current() = homeCaster === home && recoveryTarget() == target && screenCycle == cycle &&
                    !mapPausedForLock && !mapActive && !fullscreenRequested && !CarReceiverUi.state.value.limits.blockMapApp
                if (current()) MapPreview.retryRetainedCard(token, ::current)
            }
        }
    }

    internal fun updateMapPhoneLock(locked: Boolean, screenCycleChanged: Boolean) {
        if (locked) {
            if (!lockState.compareAndSet(LockState.RECOVERING, LockState.LOCKED)) {
                lockState.compareAndSet(LockState.RETRY, LockState.LOCKED)
            }
        } else if (!lockState.compareAndSet(LockState.LOCKED, LockState.RECOVERING) && screenCycleChanged) {
            lockState.compareAndSet(LockState.RETRY, LockState.RECOVERING)
        }
    }

    internal suspend fun recoverMapAfterUnlock(action: MapUnlockRecovery.Action, canStart: () -> Boolean,
                                              current: () -> Boolean): Boolean =
        transitions.withLock {
            if (!current() || !mapPausedForLock || mapActive || homeCaster == null || !canStart()) return@withLock false
            if (action == MapUnlockRecovery.Action.OFFER_RETRY) {
                lockState.value = LockState.RETRY
                HyperCarRepo.log("CARUI-MAP: 解锁后未确认地图窗口与画面均已恢复，保留首页并允许重试")
            } else {
                lockState.value = LockState.RECOVERING
                val result = try {
                    MapPreview.recoverCardAfterUnlock(action, current, canStart) ?: return@withLock false
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    HyperCarRepo.log("CARUI-MAP: 地图恢复操作失败 ${error.message}")
                    false
                }
                HyperCarRepo.log("CARUI-MAP: 解锁后恢复地图 action=$action result=$result")
            }
            current()
        }

    internal suspend fun updateLockFallback(blocked: Boolean, current: () -> Boolean, evidenceCurrent: () -> Boolean,
                                            locked: () -> Boolean, canRestore: () -> Boolean,
                                            expectedRecovery: MapRecoveryTarget?, expectedOutput: MapPreview.ProjectionOutput) =
        transitions.withLock {
            if (!current() || !evidenceCurrent() || homeCaster == null || mapPausedForLock == blocked) return@withLock
            if (blocked) {
                if (!locked()) return@withLock
                lockState.value = LockState.LOCKED
                MapPreview.pauseInstrumentMapForLock(true)
                nextLockRestoreAt = 0L
                CarUiCaster.cancelHomeLayoutTouches()
                CarUiCaster.cancelRetiredHomeTouches()
                cancelRetiredFullscreenTouch()
                if (mapActive) try {
                    exit()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    HyperCarRepo.log("CARUI-MAP: 锁屏切换地图卡片失败 ${error.message}")
                }
                HyperCarRepo.log("CARUI-MAP: 锁屏时暂停地图显示和触摸")
                return@withLock
            }
            val now = SystemClock.uptimeMillis()
            if (!canRestore() || expectedRecovery == null || recoveryTarget() != expectedRecovery ||
                now < nextLockRestoreAt) return@withLock
            nextLockRestoreAt = now + 2_000
            val request = pageRequest.get()
            fun mayRestoreFullscreen() = current() && canRestore() && pageRequest.get() === request &&
                CarReceiverUi.state.value.let { !it.limits.blockMapApp && it.route == null }
            if (request.wasShown && !mapActive && mayRestoreFullscreen()) {
                HyperCarRepo.log("CARUI-MAP: 恢复全屏 ${enter { mayRestoreFullscreen() && recoveryTarget() == expectedRecovery }}")
                if (!mapActive && mayRestoreFullscreen()) pageRequest.compareAndSet(request, PageRequest(false))
            }
            if (!current()) return@withLock
            if (mapActive && !mayRestoreFullscreen()) exit()
            if (!canRestore()) return@withLock
            if (!mapActive) {
                fun sameCard() = current() && canRestore() && recoveryTarget() == expectedRecovery
                if (!MapPreview.restoreCardAfterUnlock(expectedOutput, ::sameCard)) {
                    // Only failed layout attempts need backoff. A successful handoff
                    // needs a new window + frame before the 2 s freshness limit.
                    if (sameCard() && expectedOutput.completedDeferredLayout(MapPreview.currentProjectionOutput())) {
                        nextLockRestoreAt = 0L
                    }
                    return@withLock
                }
                if (!evidenceCurrent()) return@withLock
            }
            if (!current() || !canRestore() || (!mapActive && recoveryTarget() != expectedRecovery)) return@withLock
            CarUiCaster.cancelHomeLayoutTouches()
            lockState.value = LockState.NORMAL
            MapPreview.pauseInstrumentMapForLock(false)
            HyperCarRepo.log("CARUI-MAP: 地图窗口和帧已恢复 locked=${locked()}")
        }

    private suspend fun enter(current: () -> Boolean): String {
        if (mapActive) return "already active"
        val ctx = appContext ?: return "未初始化"
        val home = homeCaster ?: return "home caster 不在"
        val provider = MapApps.selected(ctx) ?: return ctx.getString(R.string.car_map_install)

        val plan = CarUiCaster.plan
        val c = SpikeCaster(width = W, height = H, fps = plan.fps, bitrate = plan.bitrate, tag = "CARUI-MAP", preferredCodec = home.actualCodec, receiverRateLimited = home.receiverRateLimited,
            independentOutput = CarUiCaster.independentOutput(),
            encoderMode = home.encoderMode, engineToken = home.videoEngineToken, projectionTimestamps = true)
        mapCaster = c
        val trace = home.firstFrameTrace?.fullscreen()
        trace?.log("switch_requested", "provider=${provider.id} canvas=${W}x$H")
        c.traceFirstFrame(trace)
        c.setPushing(false)
        switchingVideoSource = true
        var observedOverlay: MapHomeOverlay? = null
        var attachedDisplay = -1
        var reported = false
        fun report(result: String) {
            if (reported || trace == null) return
            reported = true
            trace.log("switch_result", "result=$result mapDisplay=$attachedDisplay " +
                "firstSurfaceUptimeMs=${observedOverlay?.firstFrameAtMs ?: "unknown"} " +
                "firstEncodedUptimeMs=${c.firstEncodedAtMs.takeIf { it > 0 } ?: "unknown"}")
        }
        try {
            c.startEncoder()
            val surface = c.encoderSurface ?: error("地图编码器没有 InputSurface")
            val overlay = MapHomeOverlay(ctx, c, surface, W, H, plan.fps, provider) { error ->
                HyperCarRepo.log("CARUI-MAP: 地图画面合成失败 ${error.message}")
                scope.launch { transitions.withLock { if (mapCaster === c && mapActive) exit() } }
            }
            mapOverlay = overlay
            observedOverlay = overlay
            val id = MapPreview.showFullscreen(overlay.inputSurface, W, H, canStart = current, gpuBridge = overlay.gpuBridge)
            attachedDisplay = id
            mapDisplayId = id
            pressedControl = null
            wakingControl = false
            pressedOverlay = null
            overlay.attach(MapPreview.supportsLayoutReset(id))
            val ready = awaitProjectionFirstFrame(current,
                drawn = { overlay.lastFrameAtMs != null },
                encoded = { c.encodedFrameCount > 0 })
            if (!current()) {
                report("superseded")
                cleanupFailed("全屏切换已被新的页面请求或锁屏状态取代")
                return "继续显示首页"
            }
            if (!ready) {
                report("frame_timeout")
                cleanupFailed("未等到全屏地图的编码首帧")
                return "继续显示地图卡片"
            }
            if (MapPreview.projectedProvider.value == MapProvider.AMAP) imeDiagnostics = MapImeDiagnostics(id)
            home.setPushing(false)
            home.setSuspended(true)
            CarUiCaster.independentVideoPageChanged()
            c.reportVideoSize()
            c.setPushing(true)
            overlay.startPerformanceSampling()
            c.requestSyncFrame()
            showMapPage(true)
            if (c.videoEngineToken != 0L) overlay.refreshFrame()
            report("pushing")
            CarUiCaster.cancelRetiredHomeTouches()
            val displayed = MapPreview.projectedProvider.value ?: provider
            return "ok display=$id（保留${ctx.getString(displayed.labelRes)}任务）"
        } catch (cancelled: CancellationException) {
            report("cancelled")
            observedOverlay?.stopPerformanceSampling()
            c.setPushing(false)
            observedOverlay?.retireFrames()
            // The owning lifecycle releases the surfaces if the session was cancelled mid-restore.
            throw cancelled
        } catch (e: Exception) {
            report("failed")
            cleanupFailed("全屏切换失败: ${e.message}")
            return "切换失败: ${e.message}"
        } finally {
            switchingVideoSource = false
        }
    }

    private suspend fun exit(): String {
        if (!mapActive) return "not active"
        switchingVideoSource = true
        try {
            stopImeDiagnostics()
            finishFullscreenTouch()
            // Resume the home stream before the map surface is moved or its layout command can block.
            val home = homeCaster
            val trace = home?.firstFrameTrace?.returnToHome()
            trace?.log("switch_requested", "mapDisplay=$mapDisplayId")
            if (trace != null) home.traceFirstFrame(trace)
            resumeHomeVideo()
            showMapPage(false)
            CarUiCaster.cancelRetiredHomeTouches()
            mapOverlay?.retireFrames()
            try {
                MapPreview.resumePreview()
            } finally {
                mapOverlay?.close()
                mapOverlay = null
                runCatching { mapCaster?.stop() }
                mapCaster = null
            }
        } finally {
            switchingVideoSource = false
        }
        return "ok（导航继续显示在首页卡片）"
    }

    private fun resumeHomeVideo() {
        mapDisplayId = -1
        mapOverlay?.stopPerformanceSampling()
        mapCaster?.setPushing(false)
        if (mapActive) CarUiCaster.independentVideoPageChanged()
        // Publish the home touch canvas before releasing the home encoder.
        homeCaster?.reportVideoSize()
        homeCaster?.setSuspended(false)
        homeCaster?.setPushing(true)
        homeCaster?.requestSyncFrame()
    }

    private suspend fun cleanupFailed(reason: String) {
        stopImeDiagnostics()
        HyperCarRepo.log("CARUI-MAP: $reason")
        showMapPage(false)
        finishFullscreenTouch()
        resumeHomeVideo()
        mapOverlay?.retireFrames()
        try {
            MapPreview.resumePreview()
        } finally {
            mapOverlay?.close()
            mapOverlay = null
            runCatching { mapCaster?.stop() }
            mapCaster = null
        }
    }

    fun requestKeyFrame() {
        mapCaster?.requestSyncFrame()
    }

    internal fun clearReceiverFocus() { mapOverlay?.clearFocus() }

    internal fun transferFocus(request: ReceiverFocus): Boolean = mapOverlay?.giveFocus(request) == true

    internal fun cancelMapGesture() {
        CarUiCaster.cancelRetiredHomeTouches()
        cancelRetiredFullscreenTouch()
    }

    internal fun cancelRetiredFullscreenTouch() = touchExecutor.execute {
        if (injectedAdmission?.isCurrent() == false) cancelInjectedTouch()
    }

    private fun cancelInjectedTouch() {
        val downTime = injectedDownAt ?: return
        val admission = injectedAdmission ?: return
        inject(injectedDisplay, MotionEvent.ACTION_CANCEL, 0, 0, downTime, injectedCancel, admission)
    }

    private suspend fun finishFullscreenTouch() {
        val finished = CompletableDeferred<Unit>()
        touchExecutor.execute {
            try { cancelInjectedTouch() } finally { finished.complete(Unit) }
        }
        finished.await()
    }

    internal fun overlayKey(key: CarConsoleKey): Boolean {
        val caster = mapCaster ?: return false
        val overlay = mapOverlay ?: return false
        val page = touchPage.snapshot()
        return overlay.callKey(key) { call, action ->
            dispatchCall(overlay, page, call, action) { true }
        } || overlay.key(key) { control -> requestControl(caster, control, page) }
    }

    private fun dispatchCall(
        overlay: MapHomeOverlay, page: CarTouchPage.Stamp, call: CarCallPopup, action: CarCallAction,
        grantCurrent: () -> Boolean,
    ) {
        val context = appContext ?: return
        call.dispatch(context, action) {
            fullscreenInputActive && touchPage.snapshot() == page && mapOverlay === overlay &&
                CarReceiverUi.state.value.screenOwned != false && grantCurrent()
        }
    }

    private fun requestControl(caster: SpikeCaster, action: MapControl, page: CarTouchPage.Stamp) {
        fun current() = fullscreenInputActive && mapCaster === caster && touchPage.snapshot() == page
        if (action == MapControl.HOME) {
            if (current()) requestExit()
            return
        }
        scope.launch {
            transitions.withLock {
                if (!current()) return@withLock
                val requested = pageRequest.get()
                resettingFullscreenLayout = true
                try {
                    val resetPage = touchPage.invalidateFullscreenLayout(page) ?: return@withLock
                    CarUiCaster.cancelRetiredHomeTouches()
                    finishFullscreenTouch()
                    fun sameOutput() = mapCaster === caster && pageRequest.get() === requested && mapActive && fullscreenRequested
                    fun canStart() = sameOutput() && touchPage.snapshot() == resetPage && !mapPausedForLock
                    val result = MapPreview.resetFullscreenLayout(mapDisplayId, ::canStart, ::sameOutput)
                    if (canStart()) caster.requestSyncFrame()
                    HyperCarRepo.log("CARUI-MAP: 界面复位 display=$mapDisplayId canvas=${W}x$H $result")
                } finally {
                    resettingFullscreenLayout = false
                }
            }
        }
    }

    /**
     * 高德界面实时跟手触摸：DOWN/MOVE/UP 立即异步注入 D2（mode=ASYNC），不再等松手重放。
     * 顶部下滑退出；右侧工具栏的手势由本层消费，避免同时点到地图。
     */
    internal fun onTouch(frame: CarTouchFrame, page: CarTouchPage.Stamp, grantCurrent: () -> Boolean): Boolean {
        if (!page.map || touchPage.snapshot() != page ||
            (frame.masked != MotionEvent.ACTION_CANCEL && !fullscreenInputActive)) return false
        val caster = mapCaster ?: return true
        val dId = mapDisplayId
        if (dId <= 0) return true
        val action = frame.action
        val x = frame.x
        val y = frame.y
        val masked = frame.masked
        if (masked == MotionEvent.ACTION_DOWN) {
            val request = pageRequest.get()
            touchAdmission = object : IMapCardTouchAdmission.Stub() {
                override fun isCurrent(): Boolean = fullscreenInputActive && touchPage.snapshot() == page &&
                pageRequest.get() === request && !receiverBlocksMap() && grantCurrent()
            }
        }
        val admission = touchAdmission ?: return true
        fun enqueue(injectEvent: () -> Unit) = touchExecutor.execute {
            touchPage.dispatch(page) {
                if (admission.isCurrent()) injectEvent()
                else if (injectedAdmission === admission) cancelInjectedTouch()
            }
        }
        if (masked == MotionEvent.ACTION_DOWN) {
            suppressedGesture = false
            pressedCall = mapOverlay?.shownCall?.takeIf { it.contains(x, y) }
            pressedCallAction = pressedCall?.actionAt(x, y)
        }
        pressedCall?.let { popup ->
            when (masked) {
                MotionEvent.ACTION_MOVE -> if (popup.actionAt(x, y) != pressedCallAction) pressedCallAction = null
                MotionEvent.ACTION_POINTER_DOWN -> pressedCallAction = null
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val pressed = pressedCallAction
                    pressedCall = null
                    pressedCallAction = null
                    val overlay = mapOverlay
                    if (masked == MotionEvent.ACTION_UP && overlay != null && overlay.shownCall == popup &&
                        pressed != null && popup.actionAt(x, y) == pressed) {
                        dispatchCall(overlay, page, popup.call, pressed, grantCurrent)
                    }
                }
            }
            return true
        }
        if (suppressedGesture) {
            if (masked == MotionEvent.ACTION_UP || masked == MotionEvent.ACTION_CANCEL) suppressedGesture = false
            return true
        }
        when (masked) {
            0 -> {
                downX = x
                downY = y
                lastX = x
                lastY = y
                downAt = SystemClock.uptimeMillis()
                moved = false
                exitGesture = y < 80
                pressedOverlay?.cancelDrag()
                val overlay = mapOverlay
                val input = overlay?.input
                overlay?.clearFocus()
                pressedControl = input?.visible(caster, x, y)
                wakingControl = pressedControl == null && input?.slot(caster, x, y) != null
                pressedOverlay = overlay.takeIf { pressedControl != null }
                overlay?.peek(hold = pressedControl != null)
                if (wakingControl || pressedControl != null) return true
                if (!exitGesture) {
                    val dt = downAt
                    enqueue { inject(dId, action, x, y, dt, frame, admission) }
                }
            }
            2 -> {
                lastX = x
                lastY = y
                if (kotlin.math.abs(x - downX) > 10 || kotlin.math.abs(y - downY) > 10) {
                    moved = true
                }
                if (wakingControl) return true
                if (pressedControl != null) {
                    if (moved) pressedOverlay?.move(x - downX, y - downY)
                    return true
                }
                if (exitGesture) {
                    if (y - downY > 120) {
                        exitGesture = false
                        requestExit()
                    }
                    return true
                }
                val now = SystemClock.uptimeMillis()
                if (now - lastMoveInjectAt >= 8L) {
                    lastMoveInjectAt = now
                    val dt = downAt
                    enqueue { inject(dId, action, x, y, dt, frame, admission) }
                }
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                moved = true
                if (wakingControl || pressedControl != null || exitGesture) {
                    pressedOverlay?.cancelDrag()
                    pressedOverlay = null
                    mapOverlay?.peek()
                    pressedControl = null
                    wakingControl = false
                    exitGesture = false
                    suppressedGesture = true
                    return true
                }
                val dt = downAt
                enqueue { inject(dId, action, x, y, dt, frame, admission) }
            }
            1 -> {
                mapOverlay?.peek()
                if (wakingControl) {
                    wakingControl = false
                    return true
                }
                val control = pressedControl
                if (control != null) {
                    pressedControl = null
                    val overlay = pressedOverlay
                    pressedOverlay = null
                    if (moved || kotlin.math.abs(x - downX) > 10 || kotlin.math.abs(y - downY) > 10) {
                        overlay?.move(x - downX, y - downY, save = true)
                    } else if (overlay?.input?.visible(caster, x, y) == control) {
                        requestControl(caster, control, page)
                    }
                    return true
                }
                val tapDiagnostics = imeDiagnostics.takeIf {
                    !moved && kotlin.math.abs(x - downX) <= 10 && kotlin.math.abs(y - downY) <= 10
                }
                if (exitGesture) {
                    exitGesture = false
                    if (y - downY > 120) {
                        requestExit()
                    } else {
                        val dt = downAt
                        enqueue {
                            inject(dId, 0, x, y, dt, admission = admission)
                            inject(dId, 1, x, y, dt, admission = admission)
                            tapDiagnostics?.tap()
                        }
                    }
                    return true
                }
                val dt = downAt
                enqueue {
                    inject(dId, action, x, y, dt, frame, admission)
                    tapDiagnostics?.tap()
                }
            }
            3 -> {
                if (wakingControl || pressedControl != null) {
                    pressedOverlay?.cancelDrag()
                    pressedOverlay = null
                    mapOverlay?.peek()
                    wakingControl = false
                    pressedControl = null
                    return true
                }
                exitGesture = false
                moved = false
                val dt = downAt
                touchExecutor.execute {
                    if (injectedAdmission === admission) inject(dId, action, x, y, dt, frame, admission)
                }
            }
        }
        return true
    }

    private fun receiverBlocksMap(): Boolean =
        !CarUiCaster.usesIndependentOutput && CarReceiverUi.state.value.limits.blockMapApp

    private fun inject(displayId: Int, action: Int, x: Int, y: Int, downTimeMs: Long,
                       frame: CarTouchFrame? = null, admission: IMapCardTouchAdmission) {
        val masked = action and MotionEvent.ACTION_MASK
        if ((receiverBlocksMap() || mapPausedForLock) && masked != MotionEvent.ACTION_CANCEL) return
        if (masked == MotionEvent.ACTION_DOWN) {
            if (!admission.isCurrent()) return
            cancelInjectedTouch()
        } else if (injectedAdmission !== admission || injectedDisplay != displayId || injectedDownAt != downTimeMs) return
        val prioritize = masked != MotionEvent.ACTION_CANCEL &&
            (masked != MotionEvent.ACTION_MOVE || !injectedMoveSeen)
        val overlay = if (prioritize) mapOverlay else null
        val issuedAtNs = if (overlay != null) System.nanoTime() else 0L
        val now = SystemClock.uptimeMillis()
        val event = frame?.obtain(downTimeMs, now) ?: MotionEvent.obtain(downTimeMs, now, action, x.toFloat(), y.toFloat(), 0)
        val result = try { SpikeShell.touchMapCard(displayId, event, admission) } finally { event.recycle() }
        if (masked == MotionEvent.ACTION_DOWN && result.startsWith("OK")) {
            injectedDisplay = displayId
            injectedDownAt = downTimeMs
            injectedAdmission = admission
            injectedMoveSeen = false
        } else if ((masked == MotionEvent.ACTION_UP && result.startsWith("OK")) || masked == MotionEvent.ACTION_CANCEL) {
            injectedDownAt = null
            injectedAdmission = null
        }
        if (result.startsWith("OK")) {
            injectedCancel = frame?.cancelAfter()
            if (masked == MotionEvent.ACTION_MOVE) injectedMoveSeen = true
            if (overlay != null && mapOverlay === overlay && admission.isCurrent()) {
                overlay.prioritizeAfterTouch(issuedAtNs)
            }
        }
        if (injectedDownAt == null) injectedCancel = null
        if (!result.startsWith("OK")) {
            if (masked != MotionEvent.ACTION_CANCEL && injectedAdmission === admission) cancelInjectedTouch()
            if (touchLogs++ < 12) {
                HyperCarRepo.log("CARUI-MAP: motion($action $x,$y) display=$displayId 失败: $result")
            }
        } else if (touchLogs++ < 6) {
            HyperCarRepo.log("CARUI-MAP: motion($action $x,$y) display=$displayId OK")
        }
    }

    /** Stop projection only; retain the map display, task, route and native camera. */
    suspend fun stop(claim: () -> Boolean = { true }): Boolean = transitions.withLock {
        // A page switch or map recovery can hold this lock past a frame timeout.
        if (!claim()) return@withLock false
        pageRequest.set(PageRequest(false))
        mapOverlay?.stopPerformanceSampling()
        mapCaster?.setPushing(false)
        homeCaster?.setPushing(false)
        showMapPage(false)
        finishFullscreenTouch()
        stopImeDiagnostics()
        mapOverlay?.retireFrames()
        runCatching { MapPreview.suspendProjection() }
            .onFailure { HyperCarRepo.log("CARUI-MAP: 分离地图输出失败 ${it.message}") }
        mapOverlay?.close()
        mapOverlay = null
        runCatching { mapCaster?.stop() }
        mapCaster = null
        mapDisplayId = -1
        homeCaster?.setSuspended(false)
        appContext = null
        homeCaster = null
        lockState.value = LockState.NORMAL
        MapPreview.pauseInstrumentMapForLock(false)
        nextLockRestoreAt = 0L
        true
    }

    private fun stopImeDiagnostics() {
        imeDiagnostics?.close()
        imeDiagnostics = null
    }
}
