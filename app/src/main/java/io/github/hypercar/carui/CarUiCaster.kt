package io.github.hypercar.carui

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import android.view.MotionEvent
import androidx.core.content.ContextCompat
import io.github.hypercar.core.PipelineDiagnostics
import io.github.hypercar.core.RustCoreBridge
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.core.MainScreenFirstFrame
import io.github.hypercar.core.HomeStartIssue
import io.github.hypercar.settings.HardwareVideoSupport
import io.github.hypercar.settings.SettingsStore
import io.github.hypercar.settings.VideoEncodingSelection
import io.github.hypercar.settings.VideoHardwareCapabilities
import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.shizuku.ShizukuAuthorization
import io.github.hypercar.spike.SpikeCaster
import io.github.hypercar.spike.SpikeDisplay
import io.github.hypercar.spike.SpikeShell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Home draws directly to the encoder or through a shell/private presentation display.
 * Home touch events go directly to its views. The separate map display continues to use shell input.
 */
object CarUiCaster {

    private const val TAG = "HyperCar-CarUI"
    private var width = 1920
    private var height = 720
    @Volatile var plan = io.github.hypercar.settings.VideoEncodingPlan.fit(2560, 744)
        private set
    val DPI: Int get() = plan.densityDpi

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var touchListener: CastTouchListener? = null
    // A later touch on the music pane or Dock also supersedes delayed map focus recovery.
    internal val latestCarPress get() = touchListener?.lastPress

    @Volatile private var caster: SpikeCaster? = null
    @Volatile private var displayId = -1
    private var shellHomeDisplayId = -1
    @Volatile private var privateHome: LocalHomeOutput? = null
    private val directStartup = AtomicReference<HomeRenderGuard?>()
    private val themes = SessionTheme()
    internal val activeDesktop get() = themes.active
    private var privateFallbackTicket = -1L
    @Volatile private var displayService: IBinder? = null
    private var cpuLock: PowerManager.WakeLock? = null
    @Volatile private var independentFrameSink: ((ByteArray, Long, Int) -> Unit)? = null
    @Volatile private var independentPageChanged: (() -> Unit)? = null
    private val independentTouchGesture = CarTouchGesture()
    @Volatile private var independentAudioSink: ((ShortArray, Int, Int, Long) -> Unit)? = null

    @Volatile
    var running: Boolean = false
        private set
    @Volatile internal var videoEncoding: VideoEncodingSelection? = null
        private set

    val currentDisplayId: Int get() = displayId

    /** One explicit phone action. No frame listener or readback during normal projection. */
    internal suspend fun saveScreenshot(context: Context): Boolean = withContext(Dispatchers.IO) {
        val page = MapController.touchPageStamp()
        val request = MapController.stablePageRequest(page) ?: return@withContext false
        fun source() = if (page.map) MapController.fullscreenEncoder else caster
        val encoder = source() ?: return@withContext false
        val binding = encoder.videoBinding
        val surface = encoder.encoderSurface ?: return@withContext false
        val receiver = CarReceiverUi.state.value.session
        fun current() = running && encoder.isRunning && source() === encoder &&
            MapController.stablePageRequest(page) === request && encoder.videoBinding === binding &&
            encoder.encoderSurface === surface && surface.isValid && !MapController.mapPausedForLock &&
            CarReceiverUi.state.value.let { it.session == receiver && it.screenOwned != false }
        if (!current()) return@withContext false
        saveCarFrame(context.contentResolver, surface, width, height, main, ::current)
    }

    internal fun followMapDisplay(output: MapPreview.ProjectionOutput) {
        val home = privateHome as? DirectCarHome ?: return
        val display = output.display
        main.post {
            if (privateHome === home && lifecycle.isCurrent(display.ticket) &&
                displayService === display.owner && display.owner === SpikeShell.userServiceBinder &&
                MapPreview.currentProjectionOutput() === output) {
                home.followMap(display, width, height, DPI)
            }
        }
    }
    internal val usesIndependentOutput: Boolean get() = independentFrameSink != null

    private val lifecycle = SessionResourceLifecycle { ticket ->
        if (running) MapPreview.confirmProjection(ticket)
    }
    private val manualStopThrough = AtomicLong(-1L)
    internal val projectionGeneration get() = lifecycle.ticket()
    internal val splitDesktop get() = activeDesktop.pack.usesSplitLayout(usesIndependentOutput)
    internal fun ownsSplitDesktop(ticket: Long) = lifecycle.isCurrent(ticket) && splitDesktop
    internal val homeRelaunches = HomeRelaunchGate<CarHomeWindow>()
    private enum class RecoveryResult { SKIPPED, FAILED, REBUILT }
    private data class ActivitySample(
        val displayId: Int, val sampledForMs: Long, val uptime: Long, val state: String,
        val map: MapPreview.ProjectionDisplay?, val mapState: String?, val details: Boolean,
        val output: MapPreview.ProjectionOutput?, val screenCycle: Long,
    )
    private data class MapWindow(val output: MapPreview.ProjectionOutput, val screenCycle: Long,
                                 val grant: ShizukuAuthorization.Grant, val sample: MapLockRecovery.Sample) {
        fun matches(target: MapPreview.ProjectionOutput?, cycle: Long) =
            output === target && screenCycle == cycle && grant === ShizukuTools.currentGrant
    }
    private data class HomeWindow(val displayId: Int, val screenCycle: Long, val keyguard: Boolean)
    internal class EncoderFallbackExhausted(cause: Exception?) : IllegalStateException("所有主屏编码档都无法启动", cause)

    internal suspend fun start(context: Context, attempt: Long = 0, onIssue: (HomeStartIssue?) -> Unit = {},
                               current: () -> Boolean = { true }): String {
        val ticket = lifecycle.ticket()
        val reconnectAt = SystemClock.elapsedRealtime()
        return lifecycle.start(ticket, current, { stopAndParkBefore(ticket) }) create@{
            fun active() = lifecycle.isCurrent(ticket) && current()
            val app = context.applicationContext
            if (attempt <= 0 || usesIndependentOutput || running) {
                return@create try {
                    startLocked(app, ticket, attempt, reconnectAt = reconnectAt, current = ::active)
                } catch (failure: HomeStartFailure) {
                    // A live encoder change can tear down the old display before prepare fails.
                    if (active()) onIssue(failure.issue)
                    throw failure
                }
            }
            val started = SystemClock.elapsedRealtime()
            startHomeWithRecovery(::active, { ShizukuTools.verifyGrant() != null }, onIssue, { detail ->
                HyperCarRepo.log("CARUI-START: attempt=$attempt projection=$ticket elapsedMs=${SystemClock.elapsedRealtime() - started} $detail")
            }) { round ->
                try {
                    val detail = startLocked(app, ticket, attempt, initialRound = round, reconnectAt = reconnectAt, current = ::active)
                    if (active() && !running) throw HomeStartFailure(HomeStartFailure.Stage.OUTPUT, detail)
                    detail
                } catch (failure: HomeStartFailure) {
                    // Only dispose the failed local output. Never retire the shared audio host or video socket.
                    if (caster != null) stopLocked(keepAudio = true)
                    throw failure
                }
            }
        } ?: "会话已停止，取消界面启动"
    }

    @Volatile private var browserOwner: Any? = null
    internal val browserMusicActive get() = browserOwner != null && running

    internal suspend fun startBrowser(
        owner: Any, context: Context, onVideo: (ByteArray, Long, Int) -> Unit,
        onAudio: (ShortArray, Int, Int, Long) -> Unit, onPageChanged: () -> Unit, current: () -> Boolean,
    ) {
        val ticket = lifecycle.ticket()
        lifecycle.start(ticket, current, { stopLocked() }) {
            check(!running && !usesIndependentOutput)
            browserOwner = owner
            independentFrameSink = onVideo
            independentAudioSink = onAudio
            independentPageChanged = onPageChanged
            startLocked(context.applicationContext, ticket, 0) { lifecycle.isCurrent(ticket) && current() }
        }
        check(current() && browserOwner === owner && running)
    }

    internal suspend fun stopBrowser(owner: Any) {
        if (browserOwner !== owner) return
        val retired = lifecycle.retire()
        try {
            // Suspend projection only. Releasing MapPreview here would force-stop navigation.
            lifecycle.stop(retired) { stopLocked() }
        } finally {
            independentFrameSink = null
            independentPageChanged = null
            independentAudioSink = null
            browserOwner = null
            main.post { independentTouchGesture.cancelIfRetired() }
        }
    }

    suspend fun startForYadea(
        context: Context,
        onVideo: (ByteArray, Long, Int) -> Unit,
        onAudio: (ShortArray, Int, Int) -> Unit,
        onPageChanged: () -> Unit,
    ): String {
        independentPageChanged = onPageChanged
        independentFrameSink = onVideo
        independentAudioSink = { pcm, rate, channels, _ -> onAudio(pcm, rate, channels) }
        val result = start(context) { io.github.hypercar.session.HyperCarRepo.yadeaSourceOwned }
        if (!running) {
            independentFrameSink = null
            independentAudioSink = null
            independentPageChanged = null
        }
        return result
    }

    suspend fun stopForYadea() {
        val retired = lifecycle.retire()
        lifecycle.stop(retired) {
            stopLocked()
            MapPreview.release()
        }
        independentFrameSink = null
        independentAudioSink = null
        independentPageChanged = null
        main.post { independentTouchGesture.cancelIfRetired() }
    }

    internal fun independentVideoPageChanged() {
        independentPageChanged?.invoke()
    }

    internal fun independentOutput(): ((ByteArray, Long, io.github.hypercar.settings.VideoCodec) -> Unit)? =
        independentFrameSink?.let { sink ->
            { data, pts, codec -> if (sink === independentFrameSink) sink(data, pts, codec.wireId) }
        }

    internal fun yadeaCanvasSize(): Pair<Int, Int> = width to height

    /** Observe and recover the source owned by this engine. The native screen gate still controls video. */
    suspend fun monitor(context: Context, attempt: Long, engine: Long, current: () -> Boolean,
                        onVideoStatus: (VideoEncodingSelection?, Boolean) -> Unit) = coroutineScope {
        val app = context.applicationContext
        val ticket = lifecycle.ticket()
        fun active() = lifecycle.isCurrent(ticket) && current()
        suspend fun stopForRecovery(keepAudio: Boolean = false, mapStopped: Boolean = false) {
            if (active()) onVideoStatus(null, false)
            stopLocked(keepAudio, preserveAudioRecovery = true, mapStopped = mapStopped)
        }
        val power = app.getSystemService(PowerManager::class.java)
        val keyguard = app.getSystemService(KeyguardManager::class.java)
        val displays = app.getSystemService(DisplayManager::class.java)
        val events = Channel<Pair<String, Long>>(Channel.BUFFERED)
        fun recordScreenChange(): Long {
            val cycle = MapController.advanceScreenCycle()
            cancelRetiredHomeTouches()
            MapController.cancelRetiredFullscreenTouch()
            return cycle
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (!active()) return
                recordScreenChange()
                events.trySend(intent.action.orEmpty() to SystemClock.elapsedRealtime())
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        val registered = runCatching {
            ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }.onFailure { HyperCarRepo.log("CARUI-LIFECYCLE: attempt=$attempt screen receiver unavailable: ${it.message}") }.isSuccess
        var event: Pair<String, Long>? = "monitor_start" to SystemClock.elapsedRealtime()
        var previous = ""
        var pending = false
        var retryAt = 0L
        var recovery: Deferred<RecoveryResult>? = null
        var frameRecovery = false
        val watchdog = CarUiFrameWatchdog()
        val firstFrame = FirstVideoFrameWatchdog()
        data class FirstOutput(val generation: Long, val rebuilds: Long, val page: CarTouchPage.Stamp,
                               val request: Any, val binding: Any, val observed: Long, val target: Any?,
                               val displayState: Int?)
        var previousSourcePower: Int? = null
        val missingHome = MissingHomeCheck()
        val lockedFrames = LockedProjectionProbe(scope, main)
        val edgeWindow = EdgeProbeWindow()
        var edgeSample: kotlinx.coroutines.Job? = null
        val monitor = coroutineContext[kotlinx.coroutines.Job]!!
        var relaunch: kotlinx.coroutines.Job? = null
        var lastSnapshot: PipelineDiagnostics? = null
        val snapshotAt = AtomicLong()
        fun videoOnline(pipeline: PipelineDiagnostics, now: Long): Boolean =
            pipeline.active && pipeline.screenOwned == true && pipeline.videoChannelReady &&
                pipeline.videoStream == "READY" && pipeline.tcpState == 1 &&
                (pipeline.tcpSampleAgeMs ?: Long.MAX_VALUE) <= 3_000 &&
                now - snapshotAt.get() <= 3_000
        fun log(message: String) = HyperCarRepo.log(
            "CARUI-LIFECYCLE: attempt=$attempt engine=$engine elapsedMs=${SystemClock.elapsedRealtime()} " +
                "uptimeMs=${SystemClock.uptimeMillis()} $message")
        val backdrop = MapBackdropProbe(app, scope, lockedFrames, ::log)
        val activitySamples = Channel<ActivitySample>(Channel.CONFLATED)
        val mapWindow = AtomicReference<MapWindow?>()
        val homeWindow = AtomicReference<HomeWindow?>()
        // The shell dump can outlive cancellation briefly. Keep its wait out of
        // the session monitor's child jobs so it cannot delay reconnect cleanup.
        val activityDiagnostics = scope.launch {
            for (sample in activitySamples) {
                fun currentDisplay() = isActive && active() && displayId == sample.displayId
                if (!currentDisplay()) continue
                fun logVisibility(event: String, describe: (Int) -> String) {
                    log("event=$event displayId=${sample.displayId} sampledForMs=${sample.sampledForMs} ${sample.state} ${describe(sample.displayId)}")
                    val map = sample.map?.takeIf { it === MapPreview.diagnosticDisplay() } ?: return
                    log("event=$event displayRole=map displayId=${map.id} sampledForMs=${sample.sampledForMs} ${sample.mapState} ${describe(map.id)}")
                }
                if (sample.details && SettingsStore.debugLogEnabled) {
                    val configuration = SpikeShell.status()
                    if (!currentDisplay()) continue
                    log("event=display_configuration sampledForMs=${sample.sampledForMs} $configuration")
                }
                val grant = ShizukuTools.currentGrant
                val windows = ShizukuTools.exec("timeout 2 dumpsys window windows", timeoutMs = 2_500,
                    canStart = ::currentDisplay)
                val confirmedAt = SystemClock.uptimeMillis()
                if (!currentDisplay()) continue
                val map = sample.map?.takeIf { it === MapPreview.diagnosticDisplay() }
                if (windows.ok && sample.screenCycle == MapController.screenCycle) {
                    val home = ProjectedActivityDiagnostics.visibleWindow(windows.out, sample.displayId)
                    homeWindow.set(HomeWindow(sample.displayId, sample.screenCycle, home?.isKeyguard == true))
                    val output = sample.output
                    if (map != null && output != null && output === MapPreview.currentProjectionOutput() &&
                        grant != null && grant === ShizukuTools.currentGrant) {
                        val window = ProjectedActivityDiagnostics.visibleWindow(windows.out, map.id)
                        val kind = when {
                            window?.isKeyguard == true -> MapLockRecovery.Window.KEYGUARD
                            window != null && window.owner == MapPreview.diagnosticMapPackage() -> MapLockRecovery.Window.MAP
                            else -> MapLockRecovery.Window.OTHER
                        }
                        val previous = mapWindow.get()?.takeIf { it.matches(output, sample.screenCycle) }
                        val reply = MapLockRecovery.Sample(sample.uptime, kind, confirmedAt)
                        mapWindow.set(MapWindow(output, sample.screenCycle, grant, reply.following(previous?.sample)))
                    }
                }
                if (!sample.details) continue
                logVisibility("window_visibility") { id -> if (windows.ok) ProjectedActivityDiagnostics.describeWindow(windows.out, id)
                    else "topWindow=unknown queryExit=${windows.code}"
                }
                val result = ShizukuTools.exec("timeout 2 dumpsys activity -a activities", timeoutMs = 2_500,
                    canStart = ::currentDisplay)
                if (!currentDisplay()) continue
                logVisibility("activity_visibility") { id -> if (result.ok) ProjectedActivityDiagnostics.describe(result.out, id)
                    else "topActivity=unknown visibility=unknown queryExit=${result.code}"
                }
            }
        }
        var previousActivityState: String? = null
        var observedOutput: MapPreview.ProjectionOutput? = null
        var observedMap: MapPreview.ProjectionDisplay? = null
        var observedScreenCycle = 0L
        val lockRecovery = MapLockRecovery(MapController.mapPausedForLock)
        val homePower = ProjectionPowerRecovery()
        val mapPower = ProjectionPowerRecovery()
        val unlockRecovery = MapUnlockRecovery()
        var retryRequest = MapController.mapUnlockRetryRequest
        fun phoneUnlocked() = keyguard?.isKeyguardLocked == false && !keyguard.isDeviceLocked
        var nextMapWindowProbe = 0L
        var lockProbeUntil = 0L
        var previousKeyguard = false
        var previousUnlocked: Boolean? = null
        var lastLockState: String? = null
        var lastMapMode: MapPresentation? = null
        var followUpFrameAt = 0L
        fun displayState(id: Int, display: Display?): String {
            val state = when (display?.state) {
                Display.STATE_ON -> "ON"
                Display.STATE_OFF -> "OFF"
                Display.STATE_DOZE -> "DOZE"
                Display.STATE_DOZE_SUSPEND -> "DOZE_SUSPEND"
                null -> if (id > 0) "REMOVED" else "NONE"
                else -> display.state.toString()
            }
            val flags = display?.let { "0x${it.flags.toString(16)}" } ?: "unknown"
            return "displayState=$state displayFlags=$flags"
        }
        fun mapMode(map: MapPreview.ProjectionDisplay) =
            if (MapController.fullscreenDisplayId == map.id) MapPresentation.FULLSCREEN else MapPresentation.CARD
        fun mapFrameTime(mode: MapPresentation) = if (mode == MapPresentation.FULLSCREEN)
            MapController.lastFullscreenFrameAtMs else MapPreview.lastCardFrameAtMs()
        fun logMapFrame(map: MapPreview.ProjectionDisplay, reason: String, lockState: String) {
            if (map !== MapPreview.diagnosticDisplay()) return
            val mode = mapMode(map)
            val lastFrame = mapFrameTime(mode)
            val age = lastFrame?.let { (SystemClock.uptimeMillis() - it).coerceAtLeast(0) }
            log("event=map_frame displayId=${map.id} reason=$reason mode=$mode " +
                "$lockState surfaceFrameAgeMs=${age ?: "unknown"}")
        }
        try {
            while (active()) {
                recovery?.takeIf { it.isCompleted }?.let {
                    val result = it.await()
                    val now = SystemClock.elapsedRealtime()
                    pending = !frameRecovery && result != RecoveryResult.REBUILT
                    retryAt = now + 5_000
                    if (frameRecovery && result != RecoveryResult.SKIPPED) {
                        watchdog.restartFinished(now, rebuilt = result == RecoveryResult.REBUILT)
                    } else if (result == RecoveryResult.REBUILT) {
                        watchdog.restarted(now)
                    }
                    recovery = null
                }
                val mainAlive = ShizukuTools.isReady
                val userService = SpikeShell.userServiceBinder
                val id = displayId
                val direct = id == DirectCarHome.OUTPUT_ID
                val display = if (direct) null else displays?.getDisplay(id)
                val homeState = if (direct) "home=windowless" else displayState(id, display)
                val pipeline = HyperCarRepo.snapshots.value.pipeline
                val now = SystemClock.elapsedRealtime()
                if (pipeline !== lastSnapshot) {
                    if (lastSnapshot?.let { it.generation != pipeline.generation || it.rebuilds != pipeline.rebuilds } == true) {
                        watchdog.observe(now, false, pipeline.sourceUnits, pipeline.writtenFrames)
                    }
                    lastSnapshot = pipeline
                    snapshotAt.set(now)
                }
                val screenOwner = when (pipeline.screenOwned) {
                    true -> "phone"
                    false -> "receiver"
                    null -> "unknown"
                }
                val keyguardShowing = keyguard?.isKeyguardLocked == true
                val interactive = power?.isInteractive
                val lockState = "interactive=$interactive locked=${keyguard?.isDeviceLocked} keyguard=$keyguardShowing"
                val state = "$lockState shizukuMain=$mainAlive shizukuUser=${userService != null} " +
                    "displayId=$id $homeState screenOwner=$screenOwner video=${pipeline.videoStream}"
                if (event != null || state != previous) {
                    val touch = touchListener?.inputSummary ?: "touch=unbound"
                    log("event=${event?.first ?: "state_changed"} eventElapsedMs=${event?.second ?: SystemClock.elapsedRealtime()} " +
                        "$state cycle=${MapController.screenCycle} $touch")
                    previous = state
                }
                val activityState = "$lockState $homeState"
                val startup = directStartup.get()
                val map = MapPreview.diagnosticDisplay()
                val output = MapPreview.currentProjectionOutput()
                output?.cardFirstFrame?.let { probe ->
                    if (active() && output === MapPreview.currentProjectionOutput()) probe.timeout(SystemClock.uptimeMillis())
                }
                val mode = map?.let(::mapMode)
                val mapState = map?.let { "$lockState mode=$mode ${displayState(it.id, displays?.getDisplay(it.id))}" }
                val activityKey = "$id $mainAlive $activityState map=${map?.id} $mapState"
                val uptime = SystemClock.uptimeMillis()
                if (!active()) break
                if (startup != null) {
                    // Fullscreen draws through its own overlay, not the direct home's TextureView.
                    val attached = output?.takeIf {
                        it.mode == MapPresentation.CARD && !MapController.mapActive &&
                            it.display.ticket == ticket && it.display === map && userService != null &&
                            it.display.owner === userService && (privateHome as? DirectCarHome)?.clockId == it.display.id
                    }
                    val frame = attached?.let { MapPreview.lastCardFrameAtMs() }
                    if (startup === directStartup.get() && active() && output === MapPreview.currentProjectionOutput() &&
                        startup.observeMap(SystemClock.uptimeMillis(), attached, attached?.attachedAt, frame)) {
                        directStartup.compareAndSet(startup, null)
                    }
                }
                val unlocked = phoneUnlocked()
                val cycle = MapController.screenCycle
                val observedCycle = if (previousUnlocked?.let { it != unlocked } == true && cycle == observedScreenCycle) {
                    recordScreenChange()
                } else cycle
                previousUnlocked = unlocked
                val screenCycleChanged = observedCycle != observedScreenCycle
                val outputChanged = output !== observedOutput || screenCycleChanged
                if (outputChanged || map !== observedMap) {
                    val unlockedMap = unlocked && !keyguardShowing && map != null
                    lockRecovery.invalidateEvidence(
                        sameDisplayAndCycle = !screenCycleChanged && map === observedMap,
                        cardAttachedAt = output?.takeIf {
                            unlockedMap && it.display === map && it.mode == MapPresentation.CARD
                        }?.attachedAt,
                        waitingForCardSince = uptime.takeIf { unlockedMap && output == null },
                        baiduCard = output?.mode == MapPresentation.CARD && MapPreview.projectedProvider.value == MapProvider.BAIDU,
                    )
                    observedMap = map
                    observedOutput = output
                    observedScreenCycle = observedCycle
                    nextMapWindowProbe = 0L
                    if (keyguardShowing) lockProbeUntil = uptime + 3_000
                }
                if (keyguardShowing != previousKeyguard) {
                    if (keyguardShowing) lockProbeUntil = uptime + 3_000
                    nextMapWindowProbe = 0L
                    previousKeyguard = keyguardShowing
                }
                MapController.updateMapPhoneLock(!unlocked, screenCycleChanged)
                // Try the actual attached outputs before latching the lock fallback. Never power
                // a parked display, private Presentation, or a different UserService's display.
                // Some ROMs leave the virtual displays OFF after the handset has unlocked.
                val mapPowerState = map?.let { displays?.getDisplay(it.id)?.state }
                unlockRecovery.observePower(uptime, mapPowerState == Display.STATE_OFF, mapPowerState == Display.STATE_ON)
                output?.surfaceRebind?.observePower(uptime, mapPowerState == Display.STATE_ON, observedCycle)
                if (running && mainAlive && userService != null &&
                    displayService === userService && displays != null && recovery == null) {
                    fun stillCurrent() = active() && running && displayId == id && displayService === userService &&
                        MapController.screenCycle == observedCycle && ShizukuTools.isReady &&
                        SpikeShell.userServiceBinder === userService
                    fun homeCurrent() = privateHome == null && shellHomeDisplayId == id && stillCurrent()
                    fun mapCurrent() = MapPreview.currentProjectionOutput() === output && stillCurrent()
                    val homeResult = if (id > 0 && privateHome == null) homePower.restoreIfOff(id, observedCycle,
                        { displays.getDisplay(id)?.state }, ::homeCurrent) {
                        SpikeShell.restoreProjectionDisplayPower(userService, it, ::homeCurrent)
                    } else null
                    val mapResult = if (map != null && output?.display === map) mapPower.restoreIfOff(map.id, observedCycle,
                        { displays.getDisplay(map.id)?.state }, ::mapCurrent) {
                        SpikeShell.restoreProjectionDisplayPower(userService, it, ::mapCurrent)
                    } else null
                    if (homeResult != null) log("event=projection_power role=home $homeResult $lockState")
                    if (mapResult != null) log("event=projection_power role=map $mapResult $lockState")
                    // Re-sample state and window evidence after a power transition.
                    if (homeResult != null || mapResult != null || MapController.screenCycle != observedCycle) {
                        watchdog.powerChanged(SystemClock.elapsedRealtime())
                        firstFrame.observe(now, null, 0, 0)
                        continue
                    }
                }
                val mapRecoveryTarget = MapController.recoveryTarget()
                var readyToRestore = false
                fun currentWindow() = mapWindow.get()?.takeIf { it.matches(output, observedCycle) }?.sample
                fun currentFrame() = output?.let { target -> mapFrameTime(target.mode)?.takeIf { it >= target.attachedAt } }
                fun unlockedReady(): Boolean {
                    val on = map != null && displays?.getDisplay(map.id)?.state == Display.STATE_ON
                    val latest = currentWindow()
                    val frame = currentFrame()
                    return lockRecovery.unlockedReady(SystemClock.uptimeMillis(), on, frame, latest)
                }
                if (map != null && output != null && output.display === map) {
                    val displayOn = displays?.getDisplay(map.id)?.let { it.state == Display.STATE_ON }
                    val window = currentWindow()
                    val frameAt = currentFrame()
                    val blocked = lockRecovery.observe(uptime, keyguardShowing, displayOn, frameAt, window,
                        checkFrameStall = !output.alwaysUnlocked)
                    readyToRestore = !blocked && MapController.mapPausedForLock
                    if (blocked != MapController.mapPausedForLock) {
                        log("event=map_lock_transition displayId=${map.id} paused=$blocked mode=${output.mode} " +
                            "window=${window?.window} displayOn=$displayOn frameAgeMs=${frameAt?.let { uptime - it }}")
                        MapController.updateLockFallback(blocked,
                            current = { active() && displayId == id && MapPreview.diagnosticDisplay() === map },
                            evidenceCurrent = { output === MapPreview.currentProjectionOutput() &&
                                MapController.screenCycle == observedCycle && SystemClock.uptimeMillis() - uptime <= 1_000 &&
                                (blocked || if (!keyguardShowing) unlockedReady() else
                                    lockRecovery.powerRestored(SystemClock.uptimeMillis(), currentFrame(), currentWindow())) },
                            locked = { keyguard?.isKeyguardLocked == true },
                            canRestore = {
                                MapController.screenCycle == observedCycle && if (!keyguardShowing) phoneUnlocked()
                                else keyguard?.isKeyguardLocked == true && ShizukuTools.isReady &&
                                    MapPreview.diagnosticDisplay() === map && displays?.getDisplay(map.id)?.state == Display.STATE_ON &&
                                    lockRecovery.waitingForPower && currentWindow()?.window == MapLockRecovery.Window.MAP
                            },
                            expectedRecovery = mapRecoveryTarget, expectedOutput = output)
                    }
                    if (!blocked && !MapController.mapPausedForLock) {
                        lockRecovery.restored()
                    }
                }
                val requestedRetry = MapController.mapUnlockRetryRequest
                if (requestedRetry != retryRequest) {
                    retryRequest = requestedRetry
                    unlockRecovery.retryNow(uptime)
                }
                val cardFrame = MapPreview.lastCardFrameAtMs()
                val action = unlockRecovery.next(uptime, unlocked, MapController.mapPausedForLock,
                    visible = mapRecoveryTarget != null, ready = readyToRestore, screenCycle = observedCycle,
                    target = mapRecoveryTarget, frameAt = cardFrame)
                if (action != null && MapController.recoverMapAfterUnlock(action, canStart = {
                        MapPreview.currentProjectionOutput() === output && MapPreview.diagnosticDisplay() === map &&
                            map?.let { displays?.getDisplay(it.id)?.state } == mapPowerState &&
                            (action == MapUnlockRecovery.Action.OFFER_RETRY || MapPreview.lastCardFrameAtMs() == cardFrame) &&
                            !unlockedReady()
                    }) {
                        active() && (direct || id > 0) && displayId == id && MapController.screenCycle == observedCycle &&
                            phoneUnlocked() && MapController.recoveryTarget() == mapRecoveryTarget &&
                            userService != null && displayService === userService && SpikeShell.userServiceBinder === userService
                    }) {
                    unlockRecovery.finished(action, SystemClock.uptimeMillis())
                }
                if (unlocked && mapRecoveryTarget != null &&
                    output?.surfaceRebind?.isDue(uptime, MapPreview.lastCardFrameAtMs()) == true) {
                    MapController.rebindRetainedCard(output, mapRecoveryTarget,
                        sessionCurrent = { active() && displayId == id && MapController.screenCycle == observedCycle &&
                            userService != null && displayService === userService && SpikeShell.userServiceBinder === userService },
                        canDetach = {
                            val on = displays?.getDisplay(output.display.id)?.state == Display.STATE_ON
                            output.surfaceRebind.observePower(SystemClock.uptimeMillis(), on, observedCycle)
                            on && MapController.screenCycle == observedCycle && phoneUnlocked() &&
                                userService != null && displayService === userService &&
                                SpikeShell.userServiceBinder === userService && ShizukuTools.isReady
                        })
                }
                val changed = activityKey != previousActivityState
                val probeMap = output != null && uptime >= nextMapWindowProbe &&
                    (outputChanged || keyguardShowing != MapController.mapPausedForLock ||
                        (lockRecovery.waitingForPower && displays?.getDisplay(output.display.id)?.state == Display.STATE_ON))
                if (mainAlive && (direct || id > 0) && (changed || probeMap)) {
                    previousActivityState = activityKey
                    val quickly = MapController.mapLockState.value != MapController.LockState.RETRY &&
                        (!keyguardShowing || uptime <= lockProbeUntil)
                    nextMapWindowProbe = uptime + if (quickly) 1_500 else 5_000
                    activitySamples.trySend(ActivitySample(id, now, uptime, activityState, map, mapState, changed, output, observedCycle))
                }
                if (SettingsStore.debugLogEnabled && (lockState != lastLockState || mode != lastMapMode)) {
                    followUpFrameAt = 0L
                    if (lastLockState != null && map != null) {
                        logMapFrame(map, if (lockState != lastLockState) "lock_changed" else "map_mode_changed", lockState)
                        followUpFrameAt = now + 2_000
                    }
                    lastLockState = lockState
                    lastMapMode = mode
                } else if (SettingsStore.debugLogEnabled && followUpFrameAt != 0L && now >= followUpFrameAt) {
                    followUpFrameAt = 0L
                    if (map != null) logMapFrame(map, "follow_up", lockState)
                }
                val originalService = displayService
                val sourcePage = MapController.touchPageStamp()
                val pageRequest = MapController.stablePageRequest(sourcePage)
                val privateDisplayLost = privateHome?.active == false
                val homeMissing = displays != null && id > 0 && display == null
                val privateHomeUnavailable = privateHome != null && (privateDisplayLost || homeMissing)
                if (recovery == null && originalService != null &&
                    (originalService !== userService || (homeMissing && privateHome == null) ||
                        (privateHomeUnavailable && !sourcePage.map))) {
                    pending = true
                }
                val online = videoOnline(pipeline, now)
                val homeCovered = homeWindow.get()?.let { it.displayId == id && it.screenCycle == observedCycle && it.keyguard } == true
                val home = caster
                val binding = home?.videoBinding
                val mounted = CarHomeWindow.current
                val directHome = privateHome as? DirectCarHome
                fun directReady() = directHome != null && privateHome === directHome &&
                    output != null && output.display.owner === userService &&
                    output === MapPreview.currentProjectionOutput() &&
                    LockedFrameCheck.directReady(directHome.clockId, output.display.id) {
                        displays?.getDisplay(it)?.state == Display.STATE_ON
                    }
                val canRepair = running && !pending && recovery == null && online && mainAlive &&
                    home != null && userService != null && originalService === userService &&
                    (if (direct) directReady() else id > 0 && display?.state == Display.STATE_ON) && pageRequest != null &&
                    sourcePage.screenCycle == observedCycle &&
                    (!keyguardShowing || !homeCovered)
                fun samePage() = monitor.isActive && active() && running && caster === home &&
                    home?.videoBinding === binding && displayId == id &&
                    displayService === userService && SpikeShell.userServiceBinder === userService &&
                    ShizukuTools.isReady && pageRequest != null &&
                    MapController.stablePageRequest(sourcePage) === pageRequest &&
                    HyperCarRepo.snapshots.value.pipeline.screenOwned == true
                val missing = canRepair && privateHome == null && !sourcePage.map && mounted == null
                val missingOwner = if (missing) Triple(sourcePage, pageRequest, binding) else null
                if (missingHome.observe(uptime, id, missing, missingOwner) && home != null && binding != null) {
                    relaunch?.cancel()
                    relaunch = launch(Dispatchers.IO) {
                        fun inTime() = SystemClock.uptimeMillis() - uptime in 0L until 3_000L &&
                            power?.isInteractive == interactive && samePage()
                        fun eligible() = isActive && inTime() && privateHome == null && CarHomeWindow.current == null &&
                            displays?.getDisplay(id)?.state == Display.STATE_ON
                        val request = homeRelaunches.issue(id, ::eligible) ?: return@launch
                        try {
                            log("event=home_relaunch displayId=$id reason=window_missing")
                            val result = SpikeDisplay.amStartComponentOnDisplay(id, homeComponent,
                                recovery = request.serial, canStart = ::eligible)
                            while (request.mounted == null && inTime()) {
                                kotlinx.coroutines.delay(50)
                            }
                            if (!samePage()) return@launch
                            val window = request.mounted
                            val restored = window != null && window === CarHomeWindow.current
                            log("event=home_relaunch_result displayId=$id accepted=${result.ok} restored=$restored")
                            if (window != null && restored) main.post {
                                if (inTime() && window === CarHomeWindow.current && home.requestProjectionSync(binding)) {
                                    window.refreshFrame()
                                }
                            }
                        } finally { homeRelaunches.retire(request) }
                    }
                }
                val lockedEncoder = when {
                    !canRepair || interactive != false || MapController.mapPausedForLock -> null
                    sourcePage.map -> MapController.fullscreenEncoder?.takeIf {
                        output?.mode == MapPresentation.FULLSCREEN && output.display.id > 0 &&
                            displays?.getDisplay(output.display.id)?.state == Display.STATE_ON
                    }
                    mounted?.displayId == id -> home
                    else -> null
                }
                val lockedInput = lockedEncoder?.encoderSurface
                if (lockedEncoder == null || lockedInput?.isValid != true || userService == null || pageRequest == null) {
                    lockedFrames.clear()
                } else {
                    // A replacement type 110 can reuse both the encoder and its engine binding.
                    val stream = LockedFrameCheck.Stream(pipeline.generation, pipeline.rebuilds, lockedInput)
                    val target = LockedProjectionProbe.Target(sourcePage, pageRequest, lockedEncoder, mounted, output, privateHome, stream)
                    fun lockedOutputCurrent(): Boolean {
                        if (!samePage() || power?.isInteractive != false || !lockedEncoder.isRunning) return false
                        val latest = HyperCarRepo.snapshots.value.pipeline
                        return stream.matches(latest.generation, latest.rebuilds, lockedEncoder.encoderSurface) &&
                            lockedInput.isValid && videoOnline(latest, SystemClock.elapsedRealtime()) &&
                            (!sourcePage.map || MapController.fullscreenEncoder === lockedEncoder) &&
                            CarHomeWindow.current === mounted && lockedEncoder.videoBinding === target.binding &&
                            privateHome === target.presentation && output === MapPreview.currentProjectionOutput() &&
                            !MapController.mapPausedForLock
                    }
                    if (lockedFrames.poll(target, width, height, ::log, ::lockedOutputCurrent)) {
                        val sampledAt = lockedFrames.sampledAt
                        val stage = if (lockedFrames.reconnectHome) "reconnect_home" else "redraw"
                        val refreshed = MapController.refreshLockedProjection(target, userService, lockedFrames) {
                            (if (direct) directReady() else LockedFrameCheck.displaysReady(id, sourcePage.map, output?.display?.id) {
                                displays?.getDisplay(it)?.state == Display.STATE_ON
                            }) && homeWindow.get()?.let { it.displayId == id && it.screenCycle == observedCycle && it.keyguard } != true &&
                                lockedOutputCurrent() && SystemClock.uptimeMillis() - sampledAt in 0..1_500L
                        }
                        if (lockedOutputCurrent()) {
                            log("event=locked_black_recovery displayId=$id map=${sourcePage.map} stage=$stage submitted=$refreshed")
                        }
                    }
                }
                // Observe only the active encoder input. Never block the watchdog, request
                // a redraw or sample the phone display when there is no projection surface.
                val edgeEncoder = when {
                    !HyperCarRepo.logRecording || !canRepair || MapController.mapPausedForLock -> null
                    sourcePage.map -> MapController.fullscreenEncoder?.takeIf {
                        output?.mode == MapPresentation.FULLSCREEN && output.display.id > 0
                    }
                    mounted?.displayId == id || privateHome?.active == true -> home
                    else -> null
                }
                if (edgeEncoder == null || pageRequest == null) {
                    edgeWindow.clear()
                    edgeSample?.cancel()
                    edgeSample = null
                } else if (edgeSample?.isActive != true && uptime - lockedFrames.sampledAt >= 1_000) {
                    val owner = edgeEncoder.videoBinding
                    val frames = edgeEncoder.encodedFrameCount
                    if (edgeWindow.due(uptime, pageRequest, owner, frames)) {
                        val targetHome = privateHome
                        val input = edgeEncoder.encoderSurface
                        val w = width
                        val h = height
                        val sampledDisplay = if (sourcePage.map) output?.display?.id else id
                        edgeSample = scope.launch {
                            fun valid(): Boolean {
                                if (!isActive || !HyperCarRepo.logRecording || !samePage() ||
                                    edgeEncoder.videoBinding !== owner || input !== edgeEncoder.encoderSurface ||
                                    MapController.mapPausedForLock) return false
                                val latest = HyperCarRepo.snapshots.value.pipeline
                                if (latest.generation != pipeline.generation || latest.rebuilds != pipeline.rebuilds ||
                                    !videoOnline(latest, SystemClock.elapsedRealtime())) return false
                                return if (sourcePage.map) MapController.fullscreenEncoder === edgeEncoder &&
                                    output === MapPreview.currentProjectionOutput()
                                else CarHomeWindow.current === mounted && privateHome === targetHome
                            }
                            if (!valid()) return@launch
                            val pixels = input?.takeIf { it.isValid }?.let {
                                lockedFrames.readPixels(it, null, ProjectionEdges.W, ProjectionEdges.H)
                            }
                            val evidence = ProjectionEdges.describe(pixels, w, h)
                            if (valid() && SystemClock.uptimeMillis() - uptime in 0..1_500L) {
                                val page = if (sourcePage.map) "fullscreen_map" else "home"
                                log("event=encoder_edges page=$page displayId=$sampledDisplay canvas=${w}x$h " +
                                    "gen=${pipeline.generation} frames=$frames written=${pipeline.writtenFrames} " +
                                    "$evidence receiver_display=unknown")
                            }
                        }
                    }
                }
                val watchFrames = !MapController.switchingVideoSource &&
                    !(keyguardShowing && (homeCovered || privateHome == null && MapController.mapPausedForLock))
                val sourceDisplay = if (sourcePage.map) output?.display?.id else id
                fun currentPower() = sourceDisplay?.takeIf { it > 0 }?.let { displays?.getDisplay(it)?.state }
                val sourcePower = currentPower()
                if (screenCycleChanged || sourcePower != previousSourcePower) {
                    // requestDisplayPower can return well before the actual OFF -> ON transition.
                    previousSourcePower = sourcePower
                    watchdog.powerChanged(now)
                    firstFrame.observe(now, null, 0, 0)
                }
                val stalled = watchdog.observe(now, running && recovery == null && online && watchFrames,
                    pipeline.sourceUnits, pipeline.writtenFrames, sourcePage.takeIf { it.map && interactive == false }) {
                    MapController.redrawIdleMap { samePage() && power?.isInteractive == false &&
                        output === MapPreview.currentProjectionOutput() }
                }
                val encoder = if (sourcePage.map) MapController.fullscreenEncoder else home
                val videoBinding = encoder?.videoBinding
                if (canRepair && encoder != null && output?.backdrop != null &&
                    output.display.id > 0 && output.display.owner === userService && !MapController.mapPausedForLock &&
                    (output.mode == MapPresentation.FULLSCREEN) == sourcePage.map) {
                    val composite = if (sourcePage.map) encoder.encoderSurface else output.backdrop.cardComposite
                    val frame = if (sourcePage.map) MapController.lastFullscreenFrameAtMs else MapPreview.lastCardFrameAtMs()
                    backdrop.poll(uptime, sourcePage, pipeline.rebuilds, output, composite, frame, interactive == false) {
                        val latest = HyperCarRepo.snapshots.value.pipeline
                        samePage() && power?.isInteractive == interactive && !MapController.mapPausedForLock && encoder.isRunning &&
                            encoder.videoBinding === videoBinding && latest.generation == pipeline.generation &&
                            latest.rebuilds == pipeline.rebuilds && videoOnline(latest, SystemClock.elapsedRealtime()) &&
                            output === MapPreview.currentProjectionOutput() &&
                            displays?.getDisplay(output.display.id)?.state == Display.STATE_ON &&
                            (!sourcePage.map || MapController.fullscreenEncoder === encoder && encoder.encoderSurface === composite)
                    }
                }
                val observed = videoBinding?.observedFrames
                val firstOutput = if (pipeline.sourceUnits == 0L && pipeline.writtenFrames == 0L &&
                    online && watchFrames && !pending && recovery == null && pageRequest != null &&
                    observed != null && userService != null && samePage())
                    FirstOutput(pipeline.generation, pipeline.rebuilds, sourcePage, pageRequest, videoBinding,
                        observed, if (sourcePage.map) output else mounted, sourcePower) else null
                fun stillEmpty(): Boolean {
                    val latest = HyperCarRepo.snapshots.value.pipeline
                    return firstOutput != null && samePage() && encoder != null && currentPower() == firstOutput.displayState &&
                        (if (sourcePage.map) MapController.fullscreenEncoder === encoder &&
                            output === MapPreview.currentProjectionOutput() else mounted === CarHomeWindow.current) &&
                        encoder.videoBinding === videoBinding && videoBinding?.observedFrames == firstOutput.observed &&
                        videoOnline(latest, SystemClock.elapsedRealtime()) && latest.generation == firstOutput.generation &&
                        latest.rebuilds == firstOutput.rebuilds && latest.sourceUnits == 0L && latest.writtenFrames == 0L
                }
                val firstAction = if (recovery == null)
                    firstFrame.observe(now, firstOutput, pipeline.sourceUnits, pipeline.writtenFrames)
                else FirstVideoFrameWatchdog.Action.WAIT
                if (firstAction == FirstVideoFrameWatchdog.Action.REDRAW && firstOutput != null &&
                    encoder != null && videoBinding != null) {
                    log("event=first_frame_probe displayId=$id map=${sourcePage.map} $homeState encoded=${encoder.encodedFrameCount}")
                    main.post {
                        if (!firstFrame.pending(firstOutput)) return@post
                        val valid = stillEmpty() && encoder.requestProjectionSync(videoBinding)
                        if (valid) {
                            if (sourcePage.map) MapController.redrawIdleMap(::stillEmpty)
                            else if (mounted?.displayId == id && mounted === CarHomeWindow.current) {
                                mounted.root.invalidate()
                                mounted.refreshFrame()
                            }
                        }
                        firstFrame.dispatched(SystemClock.elapsedRealtime(), firstOutput, valid)
                    }
                }
                val noFirstFrame = firstAction == FirstVideoFrameWatchdog.Action.REBUILD
                val retryFrame = !running && online && watchFrames && watchdog.shouldRetry(now)
                val deferHomeRepair = privateHomeUnavailable && sourcePage.map && originalService === userService && pending
                if ((pending || stalled || noFirstFrame || retryFrame) && recovery == null && mainAlive && now >= retryAt &&
                    (pending || !missingHome.awaitingWindow(uptime)) &&
                    !MapController.switchingVideoSource && !deferHomeRepair) {
                    val stalledSource = !pending
                    frameRecovery = stalledSource
                    recovery = async {
                        var frameRestartStarted = false
                        try {
                            if (!active()) return@async RecoveryResult.SKIPPED
                            if (!ShizukuTools.isReady) {
                                return@async if (retryFrame) RecoveryResult.FAILED else RecoveryResult.SKIPPED
                            }
                            val bind = SpikeShell.connect(app)
                            if (!active()) return@async RecoveryResult.SKIPPED
                            if (SpikeShell.userServiceBinder == null) {
                                log("recovery waiting for user service bind=$bind")
                                return@async if (retryFrame) RecoveryResult.FAILED else RecoveryResult.SKIPPED
                            }
                            val result = if (stalledSource) {
                                lifecycle.start(ticket, ::active, { stopForRecovery(keepAudio = true) }) {
                                    val latest = HyperCarRepo.snapshots.value.pipeline
                                    val checkedAt = SystemClock.elapsedRealtime()
                                    if (running == retryFrame || displayId != id || !videoOnline(latest, checkedAt) ||
                                        MapController.switchingVideoSource || MapController.touchPageStamp() != sourcePage ||
                                        latest.generation != pipeline.generation ||
                                        latest.rebuilds != pipeline.rebuilds ||
                                        latest.sourceUnits != pipeline.sourceUnits) return@start null
                                    // Check again after both lifecycle and page locks. The native counters can
                                    // lag the codec callback, so pause against the captured binding and count.
                                    if (!retryFrame) {
                                        if (encoder == null || observed == null) return@start null
                                        val stopped = MapController.stop {
                                            if (!samePage() || (sourcePage.map && MapController.fullscreenEncoder !== encoder) ||
                                                (noFirstFrame && !stillEmpty())) return@stop false
                                            encoder.pauseIfSilent(videoBinding, observed) {
                                                if (currentPower() != sourcePower || !samePage()) return@pauseIfSilent false
                                                val live = HyperCarRepo.snapshots.value.pipeline
                                                val at = SystemClock.elapsedRealtime()
                                                active() && videoOnline(live, at) && live.generation == pipeline.generation &&
                                                    live.rebuilds == pipeline.rebuilds && live.sourceUnits == pipeline.sourceUnits &&
                                                    live.writtenFrames == pipeline.writtenFrames &&
                                                    (!noFirstFrame || firstOutput != null && firstFrame.claim(at, firstOutput))
                                            }.also { claimed ->
                                                if (claimed) frameRestartStarted = true
                                            }
                                        }
                                        if (!stopped) return@start null
                                    }
                                    if (privateHome != null && (!keyguardShowing || direct) && !sourcePage.map) {
                                        privateFallbackTicket = ticket
                                    }
                                    frameRestartStarted = true
                                    val reason = if (noFirstFrame) "first_frame_timeout" else "frame_stall"
                                    log("recovery rebuilding source reason=$reason retry=$retryFrame oldDisplayId=$id sourceUnits=${latest.sourceUnits} writtenFrames=${latest.writtenFrames}")
                                    stopForRecovery(keepAudio = true, mapStopped = !retryFrame)
                                    startLocked(app, ticket, attempt, keepAudio = true, current = ::active)
                                }
                            } else {
                                log("recovery rebuilding source oldDisplayId=$id")
                                lifecycle.restart(ticket, ::active, { stopForRecovery() }) {
                                    if (privateHomeUnavailable) privateFallbackTicket = ticket
                                    startLocked(app, ticket, attempt, preserveAudioRecovery = true, current = ::active)
                                }
                            }
                            val rebuilt = result != null && running
                            if (rebuilt && active()) onVideoStatus(videoEncoding, false)
                            if (active()) log("recovery rebuilt=$rebuilt displayId=$displayId result=$result")
                            when {
                                rebuilt -> RecoveryResult.REBUILT
                                frameRestartStarted || !stalledSource -> RecoveryResult.FAILED
                                else -> RecoveryResult.SKIPPED
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            if (error is EncoderFallbackExhausted && active()) onVideoStatus(null, true)
                            if (active()) log("recovery failed: ${error.message}")
                            if (frameRestartStarted || retryFrame || !stalledSource) RecoveryResult.FAILED else RecoveryResult.SKIPPED
                        }
                    }
                }
                event = withTimeoutOrNull(500) { events.receive() }
            }
        } finally {
            backdrop.close()
            edgeSample?.cancel()
            lockedFrames.clear()
            relaunch?.cancel()
            activityDiagnostics.cancel()
            activitySamples.close()
            recovery?.cancel()
            if (registered) app.unregisterReceiver(receiver)
        }
    }

    private suspend fun startLocked(
        context: Context,
        ticket: Long,
        attempt: Long,
        keepAudio: Boolean = false,
        preserveAudioRecovery: Boolean = keepAudio,
        initialRound: Int = 0,
        reconnectAt: Long = SystemClock.elapsedRealtime(),
        current: () -> Boolean,
    ): String {
        if (!current()) return "会话已停止，取消界面启动"
        val engineToken = if (independentFrameSink == null) RustCoreBridge.nativeVoiceKeyToken() else 0L
        if (!current() || (independentFrameSink == null && engineToken == 0L)) return "会话已停止，取消界面启动"
        synchronized(CarUiSettings) {
            themes.begin(ticket, CarUiSettings.nextDesktop)
        }
        val browser = browserOwner != null
        val desiredCodec = if (browser) io.github.hypercar.settings.VideoCodec.H264 else SettingsStore.preferredVideoCodec
        val configuredFps = SettingsStore.videoFps
        val requested = if (browser) io.github.hypercar.settings.VideoEncodingPlan.fit(
            1280, 720, SettingsStore.videoFps.coerceIn(1, 30)
        ) else SettingsStore.encodingPlan
        val limited = browser || SettingsStore.receiverMaxFps != null
        if (running && (caster?.preferredCodec != desiredCodec || videoEncoding?.requested != requested ||
                caster?.receiverRateLimited != limited)) {
            HyperCarRepo.log("CARUI: rebuilding home/map encoders codec=$desiredCodec target=${requested.width}x${requested.height}@${requested.fps}")
            // The encoder changes, but playback capture and its mix fallback still belong to this session.
            stopLocked(keepAudio = true)
        }
        if (running) {
            val home = checkNotNull(caster)
            val trace = MainScreenFirstFrame.home(attempt, engineToken, ticket, reuse = true)
            if (!MapController.rebindVideoEngine(home, engineToken, trace, current)) {
                return "会话已停止，取消界面启动"
            }
            if (independentFrameSink == null) MapPreview.rebindProjection(context, current)
            trace?.log("home_reused", "homeDisplay=$displayId mapActive=${MapController.mapActive} canvas=${width}x$height")
            // A new native engine also needs the touch callback again.
            if (independentFrameSink == null) {
                installTouchListener(engineToken)
                main.post {
                    if (current() && caster === home && !MapController.mapActive) CarHomeWindow.current?.refreshFrame()
                }
            }
            if (!keepAudio) CarAudioCapture.start(context, independentAudioSink)
            scope.launch {
                kotlinx.coroutines.delay(900)
                MapController.refreshVideoSize(home, engineToken, current)
            }
            return "已经在跑（display=$displayId，已重新上报 ${width}x$height）"
        }
        val trace = MainScreenFirstFrame.home(attempt, engineToken, ticket, reuse = false)
        // Resolve the shared service before allocating a codec for a cold CarPlay desktop.
        // Backoff happens outside SpikeShell's mutex; another consumer can finish binding first.
        val initialBind = if (initialRound > 0) {
            val started = SystemClock.elapsedRealtime()
            trace?.log("home_bind", "round=$initialRound")
            val grant = ShizukuTools.currentGrant
            fun eligible() = current() && (initialRound == 1 || grant != null && ShizukuTools.currentGrant === grant)
            val (status, owner) = bindHomeService(initialRound > 1, ::eligible, { SpikeShell.userServiceBinder }) { reuse ->
                SpikeShell.connect(context, reuseConnected = reuse, current = ::eligible)
            }
            if (!current()) return "首页启动已取消"
            trace?.log("home_bind_result", "round=$initialRound elapsedMs=${SystemClock.elapsedRealtime() - started} result=$status")
            if (!eligible()) throw HomeStartFailure(HomeStartFailure.Stage.BIND, "授权已变化")
            if (owner == null) throw HomeStartFailure(HomeStartFailure.Stage.BIND, status)
            status to owner
        } else null
        var lastError: Exception? = null
        var encoder = ""
        var realtimeGuaranteed = false
        for ((candidate, codec, mode, support) in requested.encoderAttempts(desiredCodec, VideoHardwareCapabilities.shared::encoderSupport)) {
            if (!current()) return "会话已停止，取消编码启动"
            val next = SpikeCaster(width = candidate.width, height = candidate.height, fps = candidate.fps,
                bitrate = candidate.bitrate, tag = TAG, preferredCodec = desiredCodec, receiverRateLimited = limited,
                independentOutput = independentOutput(),
                encoderMode = mode, engineToken = engineToken, projectionTimestamps = true)
            try {
                encoder = if (support == null) next.startEncoder() else next.startHardwareEncoder(codec, support)
            } catch (e: Exception) {
                next.stop()
                lastError = e
                HyperCarRepo.log("CARUI: encoder rejected ${candidate.width}x${candidate.height}@${candidate.fps} mode=$mode codec=$codec support=$support error=${e.message}")
                continue
            }
            caster = next
            realtimeGuaranteed = support == HardwareVideoSupport.GUARANTEED
            plan = candidate
            width = candidate.width
            height = candidate.height
            break
        }
        val c = caster ?: throw EncoderFallbackExhausted(lastError)
        c.traceFirstFrame(trace)
        HyperCarRepo.log("CARUI: requested=${requested.width}x${requested.height}@${requested.fps} stream=${width}x${height}@${plan.fps} requested_fps=${SettingsStore.videoFps} declared_max_fps=${SettingsStore.receiverMaxFps} effective_fps=${requested.fps} encoder_fps=${plan.fps} dpi=$DPI $encoder")
        HyperCarRepo.log("CARUI: theme=${activeDesktop.pack?.id ?: activeDesktop.style.id} version=${activeDesktop.pack?.version ?: 1} widgets=${activeDesktop.pack?.widgets?.size ?: 0}")
        val surface = c.encoderSurface ?: run {
            c.stop()
            caster = null
            return "编码器没有 InputSurface"
        }
        val bind = initialBind?.first ?: SpikeShell.connect(context)
        val boundService = initialBind?.second ?: SpikeShell.userServiceBinder
        if (!current() || boundService == null) {
            c.stop()
            caster = null
            return "shell 建屏取消（bind=$bind）"
        }
        // Reclaim dead encoder displays without destroying the retained navigation task.
        trace?.log("home_prepare", "round=$initialRound")
        MapPreview.init(context)
        MapPreview.prepareProjection(ticket, trace, boundService, reconnectAt, manualStopThrough.get())
        displayService = boundService
        // Choose before reserving a map clock. Browser/Yadea keep their own output transport.
        val guard = HomeRenderGuard.create(context) { detail ->
            HyperCarRepo.log("CARUI-RENDER: attempt=$attempt projection=$ticket sdk=${Build.VERSION.SDK_INT} $detail")
        }
        val mode = withContext(Dispatchers.IO) {
            guard.select(Build.VERSION.SDK_INT, independentFrameSink != null, privateFallbackTicket == ticket)
        }
        trace?.log("home_render", "mode=$mode sdk=${Build.VERSION.SDK_INT}")
        val clockDisplay = if (mode == HomeRenderGuard.Mode.DIRECT && current())
            MapPreview.desktopClockDisplay(ticket, boundService)?.let { id ->
                context.getSystemService(DisplayManager::class.java)?.getDisplay(id)
            } else null
        val direct = clockDisplay != null && current() && withContext(Dispatchers.IO) {
            guard.startDirect(SystemClock.uptimeMillis()) {
                startDirectHome(context, c, surface, clockDisplay, trace, current)
            }.also { if (it) directStartup.set(guard) }
        }
        trace?.log("home_output", "direct=$direct clockDisplay=${clockDisplay?.displayId}")
        val created = if (direct || !current()) "none" else
            SpikeShell.createDisplay(null, width, height, DPI, 0, "hypercar-d1", boundService)
        shellHomeDisplayId = if (direct) -1 else homeId(created)
        val launch = if (direct) "immersive direct" else startHomeDisplay(
            context, c, surface, created, ticket, boundService, initialRound > 0, current)
        if (launch == null) {
            trace?.log("home_attach_failed", "shellDisplay=$shellHomeDisplayId")
            if (initialRound > 0) throw HomeStartFailure(HomeStartFailure.Stage.DISPLAY, "shell 建屏失败: $created")
            stopLocked(keepAudio, preserveAudioRecovery = preserveAudioRecovery)
            return "shell 建屏失败: $created（bind=$bind）"
        }
        if (!current()) {
            trace?.log("home_cancelled", "homeDisplay=$displayId")
            stopLocked(keepAudio, preserveAudioRecovery = preserveAudioRecovery)
            return "首页启动已取消"
        }
        trace?.log("home_attached", "homeDisplay=$displayId canvas=${width}x$height")
        MapController.init(context, c)
        if (independentFrameSink == null && current()) installTouchListener(engineToken)

        // 会话期 CPU 常醒 + 虚拟屏独立显示组：锁屏/息屏后车机 UI 仍保持 60fps，
        // 这是防冻结的关键，不能再删。
        runCatching {
            cpuLock = (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hypercar:carui-cpu")
                ?.apply {
                    setReferenceCounted(false)
                    acquire(2 * 60 * 60 * 1000L)
                }
        }

        videoEncoding = VideoEncodingSelection(requested, plan, c.encoderMode, configuredFps, realtimeGuaranteed)
        running = true
        if (!keepAudio) CarAudioCapture.start(context, independentAudioSink)
        // 引擎刚起时 nativeSetVideoSize 可能落在 ENGINE 句柄安装之前；延迟补报一次
        scope.launch {
            kotlinx.coroutines.delay(900)
            MapController.refreshVideoSize(c, engineToken, current)
        }
        val msg = "启动 ok display=$displayId | ${width}x${height} | $encoder | bind=$bind | create=$created | launch=$launch"
        HyperCarRepo.log("CARUI: $msg")
        return msg
    }

    private suspend fun startDirectHome(
        context: Context, encoder: SpikeCaster, surface: android.view.Surface, clockDisplay: Display,
        trace: MainScreenFirstFrame?, current: () -> Boolean,
    ): Boolean {
        encoder.setPushing(false)
        val before = encoder.encodedFrameCount
        var mounted: DirectCarHome? = null
        var accepted = false
        try {
            withContext(Dispatchers.Main.immediate) {
                if (current()) {
                    trace?.log("direct_create", "clockDisplay=${clockDisplay.displayId}")
                    val home = DirectCarHome(surface, clockDisplay)
                    mounted = home
                    privateHome = home
                    displayId = home.displayId
                    home.mount(context.applicationContext, width, height, DPI, trace)
                    trace?.log("direct_mounted", "waiting for drawn and encoded frame")
                }
            }
            val home = mounted ?: return false
            if (!awaitProjectionFirstFrame(
                    current = { current() && home.active },
                    drawn = { home.hasDrawn },
                    encoded = { encoder.encodedFrameCount > before },
                ) || !current()) {
                trace?.log("direct_not_ready", "active=${home.active} drawn=${home.hasDrawn} encoded=${encoder.encodedFrameCount > before}")
                return false
            }
            encoder.setPushing(true)
            encoder.requestSyncFrame()
            accepted = true
            return true
        } finally {
            if (!accepted) {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    release("direct home") { mounted?.close() }
                    privateHome = null
                    displayId = -1
                }
                if (current()) HyperCarRepo.log("CARUI: direct home not ready, using display-backed desktop")
            }
        }
    }

    private suspend fun startHomeDisplay(context: Context, encoder: SpikeCaster, surface: android.view.Surface,
                                         result: String, ticket: Long, owner: IBinder, initial: Boolean,
                                         current: () -> Boolean): String? {
        var shellId = shellHomeDisplayId
        if (current() && privateFallbackTicket != ticket && !SpikeShell.hasHomeDisplayIsolation(result)) {
            encoder.setPushing(false)
            val before = encoder.encodedFrameCount
            val presentation = withContext(Dispatchers.Main.immediate) {
                if (!current()) return@withContext null
                try {
                    CarHomePresentation.open(context.applicationContext, surface, width, height, DPI).also {
                        privateHome = it
                        displayId = it.displayId
                    }
                } catch (error: Exception) {
                    HyperCarRepo.log("CARUI: 私有首页启动失败 ${error.message}")
                    null
                }
            }
            if (presentation != null) {
                val rendered = awaitProjectionFirstFrame(
                    current = { current() && presentation.active },
                    drawn = { presentation.hasDrawn },
                    encoded = { encoder.encodedFrameCount > before },
                )
                if (rendered && current() && presentation.active) {
                    if (shellId > 0 && SpikeShell.releaseDisplay(shellId, owner).startsWith("OK")) shellHomeDisplayId = -1
                    encoder.setPushing(true)
                    encoder.requestSyncFrame()
                    return "private Presentation"
                }
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    release("private home trial") { presentation.close() }
                }
                privateHome = null
                displayId = -1
                HyperCarRepo.log("CARUI: 私有首页未取得首帧，尝试原首页输出")
            }
            privateFallbackTicket = ticket
        }
        if (!current()) return null
        if (shellId <= 0 || !SpikeShell.updateDisplaySurface(shellId, surface, 0, 0, 0, owner).startsWith("OK")) {
            if (shellId > 0 && !SpikeShell.releaseDisplay(shellId, owner).startsWith("OK")) return null
            if (!current()) return null
            val replacement = SpikeShell.createDisplay(surface, width, height, DPI, 0, "hypercar-d1", owner)
            shellId = homeId(replacement)
            shellHomeDisplayId = shellId
            if (shellId <= 0) HyperCarRepo.log("CARUI: shell 首页副屏恢复失败 $replacement")
        }
        if (shellId <= 0 || !current()) return null
        displayId = shellId
        encoder.setPushing(true)
        encoder.requestSyncFrame()
        val launch = SpikeDisplay.amStartComponentOnDisplay(shellId, homeComponent) {
            current() && SpikeShell.userServiceBinder === owner
        }
        if (launch.ok) return launch.detail
        if (initial && launch.unconfirmed) throw HomeStartFailure(HomeStartFailure.Stage.UNCONFIRMED, launch.detail)
        HyperCarRepo.log("CARUI: 首页启动失败 ${launch.detail}")
        return null
    }

    private val homeComponent get() = "io.github.hypercar/" + CarHomeActivity::class.java.name

    private fun homeId(result: String): Int =
        result.takeIf { it.startsWith("OK id=") }?.removePrefix("OK id=")?.substringBefore(' ')?.toIntOrNull() ?: -1

    fun requestKeyFrame() = requestKeyFrame { true }

    internal fun requestKeyFrame(current: () -> Boolean) {
        main.post {
            if (!current()) return@post
            if (MapController.mapActive) MapController.requestKeyFrame()
            else {
                caster?.requestSyncFrame()
                CarHomeWindow.current?.refreshFrame()
            }
        }
    }

    internal fun onConsoleKey(key: CarConsoleKey) {
        val receiver = CarReceiverUi.state.value
        if (!running || (receiver.allowsFocusTransfer && receiver.phoneFocus == false)) return
        val target = if (MapController.mapActive) {
            if (key == CarConsoleKey.BACK) {
                MapController.requestExit()
                return
            }
            if (!MapController.fullscreenInputActive) return
            if (MapController.overlayKey(key) || CarReceiverUi.state.value.limits.blockMapApp) return
            MapController.fullscreenDisplayId
        } else {
            if (key == CarConsoleKey.BACK && MapController.cancelPendingFullscreen()) return
            privateHome?.let { home ->
                val expectedId = displayId
                val expectedPage = MapController.touchPageStamp()
                main.post {
                    val current = CarReceiverUi.state.value
                    if (running && privateHome === home && expectedId == displayId && !MapController.mapActive &&
                        expectedPage == MapController.touchPageStamp() &&
                        current.screenOwned != false && (!current.allowsFocusTransfer || current.phoneFocus != false)) {
                        home.dispatchConsoleKey(key)
                    }
                }
                return
            }
            displayId
        }
        if (target <= 0) return
        val result = SpikeShell.consoleKey(target, key.keyCode, key.metaState)
        if (result != "OK") HyperCarRepo.log("CARUI: console input $key display=$target $result")
    }

    /**
     * Install the input callback for the currently owned display. Lifecycle changes
     * serialize listener installation with old-display teardown.
     */
    private fun installTouchListener(engineToken: Long) {
        touchListener?.retire()
        val next = CastTouchListener(engineToken, width, height)
        touchListener = next
        RustCoreBridge.setTouchListener(next)
    }

    private class CastTouchListener(
        private val engineToken: Long,
        private val width: Int,
        private val height: Int,
    ) : RustCoreBridge.TouchListener {
        @Volatile private var retired = false
        @Volatile var lastPress: (() -> Boolean)? = null
            private set
        // Cumulative per listener. Compare screen-off/on even when the sampled HID log is silent.
        @Volatile private var currentDowns = 0L
        @Volatile private var retiredDowns = 0L
        val inputSummary get() = "touchEngine=$engineToken currentDowns=$currentDowns retiredDowns=$retiredDowns"
        private val gesture = CarTouchGesture()

        override fun onTouchFrame(engineGeneration: Long, screenGrant: Long, canvasWidth: Int, canvasHeight: Int,
                                  action: Int, pointers: IntArray) {
            if (retired || engineGeneration != engineToken) return
            val frame = CarTouchFrame.fromNative(action, pointers) ?: return
            if (frame.masked != MotionEvent.ACTION_CANCEL && (canvasWidth != width || canvasHeight != height)) return
            val page = MapController.touchPageStamp()
            val grant = CarTouchGesture.Grant(engineGeneration, screenGrant, page)
            fun grantCurrent() = !retired && RustCoreBridge.nativeTouchGrantCurrent(engineGeneration, screenGrant)
            main.post {
                if (retired) return@post
                val current = grantCurrent() && MapController.touchPageStamp() == page
                if (frame.masked == MotionEvent.ACTION_DOWN) {
                    if (current) {
                        currentDowns++
                        lastPress = ::grantCurrent
                    } else retiredDowns++
                }
                gesture.dispatch(frame, grant, current) {
                    targetForDown(page, ::grantCurrent) { CarReceiverUi.state.value.screenOwned != false }
                }
            }
        }

        fun retire() {
            retired = true
            main.post { gesture.cancel() }
        }

        fun cancelRetiredGesture() {
            if (Looper.myLooper() == Looper.getMainLooper()) gesture.cancelIfRetired()
            else main.post { gesture.cancelIfRetired() }
        }

    }

    internal fun dispatchYadeaTouch(action: Int, x: Int, y: Int, sessionCurrent: () -> Boolean): Boolean {
        val frame = CarTouchFrame.fromNative(action, intArrayOf(0, x, y)) ?: return false
        return dispatchIndependentTouch(frame, sessionCurrent)
    }

    internal fun dispatchIndependentTouch(frame: CarTouchFrame, sessionCurrent: () -> Boolean): Boolean {
        val sink = independentFrameSink ?: return false
        val ticket = lifecycle.ticket()
        val page = MapController.touchPageStamp()
        val grant = CarTouchGesture.Grant(ticket, 0, page)
        fun current() = independentFrameSink === sink && lifecycle.isCurrent(ticket) &&
            !MapController.switchingVideoSource && sessionCurrent()
        fun dispatch() {
            independentTouchGesture.dispatch(frame, grant, current() && MapController.touchPageStamp() == page) {
                targetForDown(page, ::current, ::current)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) dispatch() else main.post(::dispatch)
        return true
    }

    private fun targetForDown(
        page: CarTouchPage.Stamp, grantCurrent: () -> Boolean, screenAllowed: () -> Boolean,
    ): CarTouchGesture.Target? {
        if (!screenAllowed()) return null
        fun samePage() = MapController.touchPageStamp() == page
        if (page.map) {
            if (!MapController.fullscreenInputActive) return null
            val mapDisplay = MapController.fullscreenDisplayId.takeIf { it > 0 } ?: return null
            fun sameMap() = samePage() && MapController.fullscreenInputActive &&
                mapDisplay == MapController.fullscreenDisplayId
            return CarTouchGesture.Target(
                isCurrent = { sameMap() && screenAllowed() },
                send = { MapController.onTouch(it, page, grantCurrent) },
                cancel = { frame ->
                    if (sameMap()) MapController.onTouch(frame, page, grantCurrent)
                    else MapController.cancelRetiredFullscreenTouch()
                },
            )
        }
        val home = CarHomeWindow.current?.takeIf { it.displayId == displayId && it.root.isAttachedToWindow } ?: return null
        return CarTouchGesture.Target(
            isCurrent = {
                home === CarHomeWindow.current && samePage() && home.root.isAttachedToWindow &&
                    home.displayId == displayId && screenAllowed()
            },
            send = home::dispatchCarTouch,
        )
    }

    /** Retire the page stamp immediately, then cancel a retired gesture on the UI thread. */
    internal fun cancelHomeLayoutTouches() {
        if (!MapController.invalidateHomeLayoutTouch()) return
        cancelRetiredHomeTouches()
    }

    internal fun cancelRetiredHomeTouches() {
        touchListener?.cancelRetiredGesture()
        if (usesIndependentOutput) {
            if (Looper.myLooper() == Looper.getMainLooper()) independentTouchGesture.cancelIfRetired()
            else main.post { independentTouchGesture.cancelIfRetired() }
        }
        MapPreview.cancelRetiredCardGesture()
    }

    internal fun noteManualMapStop(ticket: Long) {
        manualStopThrough.updateAndGet { maxOf(it, ticket) }
    }

    // The next start may win the lifecycle lock before the queued stop. Arm the
    // old display's expiry before prepareProjection can transfer it to a new ticket.
    private suspend fun stopAndParkBefore(ticket: Long) {
        stopLocked()
        MapPreview.parkAfterProjection(ticket, manualStopThrough.get(), lifecycle)
    }

    /** Retire synchronously; all cleanup stays off the UI thread. */
    fun stopAsync(manualDisconnect: Boolean? = null) {
        // A new start may acquire the lifecycle lock before the queued stop. Its
        // cleanup still has to honour a manual end, but never on the new ticket.
        val ticket = lifecycle.ticket()
        MapPreview.noteDisconnect(ticket)
        if (manualDisconnect == true) noteManualMapStop(ticket)
        val retired = lifecycle.retire()
        scope.launch {
            lifecycle.stop(retired) { stopAndParkBefore(retired) }
        }
    }

    private inline fun release(resource: String, block: () -> Unit) {
        runCatching(block).onFailure { HyperCarRepo.log("CARUI: 释放 $resource 失败 ${it.message}") }
    }

    private suspend fun stopLocked(
        keepAudio: Boolean = false,
        preserveAudioRecovery: Boolean = false,
        mapStopped: Boolean = false,
    ) {
        directStartup.getAndSet(null)?.let { startup ->
            withContext(NonCancellable + Dispatchers.IO) { startup.finish() }
        }
        if (!keepAudio) release("audio") { CarAudioCapture.stop(resetRecovery = !preserveAudioRecovery) }
        if (!running && displayId < 0 && caster == null) return
        // Await surface detachment before destroying encoders; keep the map/navigation alive.
        if (!mapStopped) release("map") { MapController.stop() }
        if (touchListener != null) release("touch") {
            touchListener?.retire()
            touchListener = null
            RustCoreBridge.setTouchListener(null)
        }
        privateHome?.let { home -> release("private home") { withContext(NonCancellable + Dispatchers.Main.immediate) { home.close() } } }
        privateHome = null
        val retiringService = displayService
        if (shellHomeDisplayId > 0 && retiringService != null) release("display") {
            SpikeShell.releaseDisplay(shellHomeDisplayId, retiringService)
        }
        shellHomeDisplayId = -1
        displayId = -1
        displayService = null
        release("encoder") { caster?.stop() }
        caster = null
        running = false
        videoEncoding = null

        release("wake lock") { cpuLock?.takeIf { it.isHeld }?.release() }
        cpuLock = null
        HyperCarRepo.log("CARUI: 投屏已停止，首页显示/编码器已释放")
    }

    /** Source changes explicitly relinquish the self-drawn map instead of retaining two navigators. */
    suspend fun releaseForCarWith() {
        val retired = lifecycle.retire()
        lifecycle.stop(retired) {
            stopLocked()
            MapPreview.release()
        }
    }
}
