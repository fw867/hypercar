package io.github.hypercar.carui

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.media.session.MediaSession
import android.os.SystemClock
import android.view.Display
import android.view.MotionEvent
import android.view.Surface
import io.github.hypercar.R
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.shizuku.ExecResult
import io.github.hypercar.shizuku.ShellDispatchCancelled
import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.spike.SpikeDisplay
import io.github.hypercar.spike.SpikeShell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Projects one application task into the chosen car UI pane. */
internal class MediaCardProjection(
    context: Context, private val packageName: String, private val dialer: String?,
    private val home: CarHomeWindow, private val receiverSession: Long,
) {
    private val app = context.applicationContext
    private val displays = app.getSystemService(DisplayManager::class.java)
    private val generation = home.projectionGeneration
    // Accessed under changes, shared by launch, window confirmation and both pane sizes.
    private var power = ProjectionPowerRecovery()
    private val size = PhoneProjectionSize.read(context)
    private val tabletSize = PhoneProjectionSize.WECHAT_TABLET.forApp(packageName, size.dpi, card = false)
    val error = MutableStateFlow<Int?>(null)
    val windowViewport = MutableStateFlow<WindowViewport?>(null)
    private val shortVideo = ShortVideoApps.isSupported(packageName)
    val isMusicPlayer = MusicApps.isKnownPlayer(packageName)
    private val customApp = packageName != dialer && !shortVideo && !isMusicPlayer
    val stabilizeExpandedWindow = customApp || shortVideo
    private val views = ProjectionViewBindings<SurfaceTexture>(::hide)
    private val surfaceHandoff = ProjectionSurfaceHandoff<SurfaceTexture>(SurfaceTexture::release)
    private val paneChanges = ProjectionPaneChanges()
    private val paneSizes = MusicPaneSizes(packageName)
    val waitForPlayerBounds = isMusicPlayer || shortVideo

    private val independentInput = CarUiCaster.usesIndependentOutput
    private val inputWatch = MapInputWatch()
    private val touchQueue = ProjectionTouchQueue(scope)
    private val input = ProjectionSurfaceInput<Request>(active = ::sessionCurrent, send = ::sendTouch)

    private fun sendTouch(id: Int, frame: CarTouchFrame, downTime: Long): Boolean {
        if (!independentInput) return touchQueue.enqueue(frame, downTime) { beginTouch(id) }
        // Browser/Yadea don't receive the CarPlay press generation.
        val event = frame.obtain(downTime, SystemClock.uptimeMillis())
        return try {
            val target = display?.takeIf { it.id == id && id > 0 && CarUiCaster.usesIndependentOutput }
            runCatching { target?.owner?.touchEvent(id, event)?.startsWith("OK") == true }.getOrDefault(false)
        } finally { event.recycle() }
    }

    private fun beginTouch(id: Int): ProjectionTouch? {
        val target = display?.takeIf { it.id == id && id > 0 } ?: return null
        val view = attachment?.takeIf { it.displayId == id } ?: return null
        val request = view.request
        val visible = request.pane.admission(CarReceiverUi.state.value) ?: return null
        val page = MapController.touchPageStamp()
        val layout = MapController.stablePageRequest(page) ?: return null
        val grant = ShizukuTools.currentGrant ?: return null
        val press = CarUiCaster.latestCarPress
        val pkg = ProjectionInputTarget.media(packageName) ?: return null
        val owner = target.owner.asBinder()
        // Captured on DOWN. Binder admission must not take the pane mutex or call the service.
        return ProjectionTouch(app, owner, id, pkg, if (request.inMusicCard) "CARD" else "FULLSCREEN",
            page, inputWatch, lastFrame = { request.pane.lastFrameAt }) {
            val receiver = CarReceiverUi.state.value
            visible.current(receiver) && !CarUiCaster.usesIndependentOutput && CarUiCaster.running &&
                CarHomeWindow.current === home && home.displayId == CarUiCaster.currentDisplayId &&
                attachment === view && display === target && windowViewport.value === view.viewport &&
                view.surface.isValid && !request.texture.isReleased && error.value == null &&
                isCurrent(request) && !videoRestricted(request) && !surfaceHandoff.isPending(request.texture) &&
                MapController.stablePageRequest(page) === layout && ShizukuTools.currentGrant === grant &&
                receiver.allowsMediaPower(receiverSession, page, packageName, dialer, request.inMusicCard) &&
                press?.invoke() != false
        }.takeIf { it.isCurrent() }
    }

    private val desired get() = input.desired
    private enum class CloseReason { UserDismissed, MusicCardDismissed, ViewDisposed }
    @Volatile private var closeReason: CloseReason? = null
    @Volatile private var usedMusicCard = false
    private val closed get() = closeReason != null
    @Volatile private var attachment: Attachment? = null
    @Volatile private var display: SpikeShell.MediaCardDisplay? = null
    private val displayId get() = display?.id ?: -1
    private val changes = Mutex()
    private var displayLease: MediaCardHandoffs.Lease? = null
    private var tasksBeforeLaunch: List<MediaTaskWindow.Task>? = null
    @Volatile private var projectedPlayback: ProjectedPlayback<MediaSession.Token>? = null
    @Volatile private var playbackObservation: Job? = null
    private var window = MediaCardWindowState()
    private var weChatTabletFailed = false
    private val launchGuard = ProjectionLaunchGuard()

    private data class Request(
        val texture: SurfaceTexture, val size: PhoneProjectionSize, val expanded: Boolean,
        val viewWidth: Int, val viewHeight: Int, val inMusicCard: Boolean, val pane: MediaPaneVisibility,
    ) {
        // Accessed only under changes. A rejected mode must not trigger repeated changes.
        var fitAttempted = false
        var ownershipChecks = 0
        // An OFF sample is valid only for the visibility, page and grant that observed it.
        var blockedWhile: (() -> Boolean)? = null
        val powerBlocked get() = blockedWhile?.invoke() == true
        var lastPowerState: Int? = null
        var lastCycle = -1L
        var lastAdmission: MediaPaneVisibility.Admission? = null
        var firstFrameSeen = false
        var followUpAt = 0L
    }
    // Each attachment publishes its own mapping, including two successive surfaces of equal size.
    class WindowViewport(
        val size: PhoneProjectionSize, val region: ProjectionRegion?, private val fit: Boolean,
        val watchRegion: Boolean = false, private val bottomCrop: Int = 0,
        private val viewWidth: Int? = null, private val viewHeight: Int? = null,
    ) {
        // Keep measured task bounds intact for ownership and resize checks. Only
        // rendering and inverse touch mapping use the same trimmed source.
        val visibleRegion = if (bottomCrop == 0) region else {
            val source = region ?: ProjectionRegion(0, 0, size.width, size.height)
            source.copy(bottom = source.bottom - source.height * bottomCrop.coerceIn(0, 25) / 100)
        }
        fun withRegion(region: ProjectionRegion?) =
            WindowViewport(size, region, fit, watchRegion, bottomCrop, viewWidth, viewHeight)

        fun mapping(width: Int, height: Int): WindowMapping? {
            // Layout can run before Compose retires the previous pane's measured bounds.
            if (width <= 0 || height <= 0 || viewWidth != null && width != viewWidth ||
                viewHeight != null && height != viewHeight) return null
            return WindowMapping(this, width, height)
        }

        // Keep the original destination. Fitting the shortened source again would
        // replace the cropped gesture bar with two black bands. Render and touch
        // both map the trimmed source into this same unchanged rectangle.
        fun fitRegion(width: Int, height: Int): ProjectionRegion? = if (fit ||
            region != null && (region.width != size.width || region.height != size.height)) {
            val source = region?.let { size.copy(width = it.width, height = it.height) } ?: size
            source.fitRegion(width, height)
        } else null
    }
    // The texture and its touch listener share this exact layout until the next resize.
    class WindowMapping(val viewport: WindowViewport, val width: Int, val height: Int) {
        val target = viewport.fitRegion(width, height)
        val source = viewport.visibleRegion
        private val sx = (target?.width ?: width).toFloat() / (source?.width ?: viewport.size.width)
        private val sy = (target?.height ?: height).toFloat() / (source?.height ?: viewport.size.height)
        val scaleX = sx * viewport.size.width / width
        val scaleY = sy * viewport.size.height / height
        val offsetX = (target?.left ?: 0) - sx * (source?.left ?: 0)
        val offsetY = (target?.top ?: 0) - sy * (source?.top ?: 0)
    }
    private data class Attachment(
        val request: Request, val surface: Surface, val displayId: Int, val viewport: WindowViewport,
    )

    fun bindVideoKeys(viewport: WindowViewport?, interactive: Boolean): () -> Unit {
        if (!shortVideo) return {}
        val target = display
        val view = attachment
        return ShortVideoKeys.attach(VideoPanel(packageName, target?.id ?: -1, target?.owner) {
            interactive && target != null && target.id > 0 && display === target &&
                view != null && view.displayId == target.id && attachment === view &&
                isCurrent(view.request) && !videoRestricted(view.request) &&
                viewport === view.viewport && windowViewport.value === viewport
        })
    }

    fun bindView() = views.bind()

    fun preparePaneHandoff() {
        val current = desired?.takeIf(::isCurrent) ?: return
        if (attachment?.request === current) surfaceHandoff.prepare(current.texture)
        else surfaceHandoff.prepareIfUpdating(current.texture)
    }

    fun retainTextureOnDestroy(texture: SurfaceTexture) = surfaceHandoff.retainOnDestroy(texture)

    private suspend fun reportFailure(request: Request, message: Int, valid: () -> Boolean = { true }) {
        // Serialize with show/hide so an old failure cannot replace a new pane's state.
        withContext(Dispatchers.Main.immediate) {
            if (isCurrent(request) && valid()) error.value = message
        }
    }

    fun show(texture: SurfaceTexture, viewWidth: Int, viewHeight: Int, musicCardDensity: Float?,
             pane: MediaPaneVisibility): Boolean {
        if (closed || viewWidth <= 0 || viewHeight <= 0) return false
        val inMusicCard = musicCardDensity != null
        val viewport = paneSizes.resolve(size.forPane(packageName, viewWidth, viewHeight, musicCardDensity), inMusicCard)
        val request = Request(texture, viewport, !inMusicCard && viewport.width > viewport.height,
            viewWidth, viewHeight, inMusicCard, pane)
        if (!input.replace(request)) return false
        val settleMs = paneChanges.settleMillis(inMusicCard, SystemClock.uptimeMillis())
        if (inMusicCard) usedMusicCard = true
        windowViewport.value = null
        error.value = null
        scope.launch {
            if (settleMs > 0) delay(settleMs)
            if (!isCurrent(request)) return@launch
            changes.withLock {
                if (!isCurrent(request)) return@withLock
                val surface = runCatching { Surface(texture) }.getOrNull()
                if (surface == null) {
                    if (isCurrent(request)) detachSurface()
                    reportFailure(request, R.string.car_projection_create_failed)
                    return@withLock
                }
                var attached = false
                try {
                    if (display?.owner?.asBinder()?.isBinderAlive == false) releaseDisplay()
                    val reusePlayerMode = window.reusePlayerMode(isMusicPlayer, inMusicCard, viewport)
                    val compact = display
                    val collapseFailed = compact != null && !request.expanded && !reusePlayerMode &&
                        !window.collapse(compact.id, windowShell(request, compact))
                    if (!isCurrent(request)) return@withLock
                    if (collapseFailed) HyperCarRepo.log("VIDEO-CARD: package=$packageName display=$displayId fitting existing window after collapse failed")
                    val target = display
                    if (target != null) {
                        surfaceHandoff.beginUpdate(texture)
                        if (!isCurrent(request)) return@withLock
                        // Keep the task and display during the handoff, while sizing the new surface to its pane.
                        val reuseSize = if (request.expanded && window.weChatTablet) tabletSize else viewport
                        texture.setDefaultBufferSize(reuseSize.width, reuseSize.height)
                        val updated = runCatching { target.owner.updateDisplaySurface(
                            target.id, surface, reuseSize.width, reuseSize.height, reuseSize.dpi,
                        ).startsWith("OK") }.getOrDefault(false)
                        if (updated) {
                            window.notePane(inMusicCard, reuseSize)
                            surfaceHandoff.finish(keep = texture)
                            checkPower(request, target, surface, "reattach")
                            if (!isCurrent(request)) return@withLock
                            window.projectedRegion = null
                            val landscapeReady = !collapseFailed && applyWindowMode(request)
                            if (!isCurrent(request)) return@withLock
                            // If the app refuses the new bounds, fit the existing window and keep playback alive.
                            val output = outputViewport(request, target, reuseSize, fitWindow = !landscapeReady,
                                checkExpandedBounds = true, reusePlayerMode = reusePlayerMode)
                            if (isCurrent(request)) {
                                attachment?.surface?.release()
                                attachment = Attachment(request, surface, target.id, output)
                                attached = true
                                markWindowReady(request, target, output)
                                HyperCarRepo.log("VIDEO-CARD: package=$packageName surface reattached display=$displayId " +
                                    "size=${reuseSize.width}x${reuseSize.height} dpi=${reuseSize.dpi} musicCard=${request.inMusicCard} region=${output.region}")
                                return@withLock
                            }
                        }
                        if (!isCurrent(request)) return@withLock
                        surfaceHandoff.endUpdate(texture)
                        releaseDisplay()
                    }
                    if (isCurrent(request)) attached = open(request, surface)
                } finally {
                    surfaceHandoff.endUpdate(texture)
                    if (display == null) surfaceHandoff.finish()
                    if (!attached) surface.release()
                }
            }
        }
        return true
    }

    private suspend fun open(request: Request, surface: Surface): Boolean {
        if (launchGuard.blocked) {
            reportFailure(request, R.string.car_projection_app_failed)
            return false
        }
        if (packageName == ProjectionApps.WECHAT_PACKAGE && request.expanded && !weChatTabletFailed) {
            if (tryOpen(request, surface, weChatTablet = true)) return true
            if (!isCurrent(request) || error.value != null || surfaceHandoff.isPending(request.texture)) return false
            if (launchGuard.blocked) {
                // The tablet start may still publish a task. Do not launch a second copy.
                reportFailure(request, R.string.car_projection_app_failed)
                return false
            }
            weChatTabletFailed = true
            HyperCarRepo.log("VIDEO-CARD: package=$packageName tablet layout unavailable; retrying landscape")
        }
        return tryOpen(request, surface, weChatTablet = false)
    }

    private suspend fun tryOpen(request: Request, surface: Surface, weChatTablet: Boolean): Boolean {
        while (isCurrent(request)) {
            val lease = handoffs.tryAcquire(packageName)
            if (lease != null) {
                try {
                    return MusicApps.withLaunchLock(packageName) {
                        isCurrent(request) && open(request, surface, lease, weChatTablet)
                    }
                } finally {
                    // Failures before display creation have no owner or cleanup to wait for.
                    if (lease.ownerAlive == null) handoffs.finish(packageName, lease)
                }
            }
            delay(250)
        }
        return false
    }

    private suspend fun open(
        request: Request, surface: Surface, lease: MediaCardHandoffs.Lease, weChatTablet: Boolean,
    ): Boolean {
        val viewport = if (weChatTablet) tabletSize else request.size
        val component = runCatching { ProjectionApps.launcherComponent(app, packageName) }.getOrNull()
        if (component == null) {
            if (!weChatTablet) reportFailure(request, R.string.car_projection_launch_failed)
            return false
        }
        SpikeShell.connect(app)
        if (!isCurrent(request)) return false
        val previous = runCatching { MediaTaskWindow.snapshot() }.getOrNull() ?: run {
            if (!weChatTablet) reportFailure(request, R.string.car_projection_task_failed)
            return false
        }
        val previousTokens = if (isMusicPlayer) null else MusicBridge.projectedTokens(app, packageName)?.toSet()
        if (!isCurrent(request)) return false
        surfaceHandoff.beginUpdate(request.texture)
        if (!isCurrent(request)) return false
        request.texture.setDefaultBufferSize(viewport.width, viewport.height)
        // Leave Android's task migration enabled if the display owner dies or cleanup cannot run.
        val created = SpikeShell.createMediaCardDisplay(surface, viewport.width, viewport.height, viewport.dpi).getOrElse {
            if (!weChatTablet) reportFailure(request, R.string.car_projection_shizuku_failed)
            HyperCarRepo.log("VIDEO-CARD: display failed package=$packageName result=${it.message?.take(120)}")
            return false
        }
        val id = created.id
        lease.ownerAlive = { created.owner.asBinder().isBinderAlive }
        lease.retireIfHidden = {
            if (!closed && desired == null && changes.tryLock()) {
                scope.launch {
                    try {
                        if (desired == null && displayLease === lease) releaseDisplay()
                    } finally { changes.unlock() }
                }
            }
        }
        displayLease = lease
        display = created
        power = ProjectionPowerRecovery()
        surfaceHandoff.finish(keep = request.texture)
        window.notePane(request.inMusicCard, viewport)
        tasksBeforeLaunch = previous
        window.weChatTablet = weChatTablet
        var launched = false
        var taskConfirmed = false
        // The owner and launch lock survive a pane change. Keep observing the
        // original display, but only issue a start/move for a live view.
        fun handingOff(includeHidden: Boolean = false): Boolean {
            val next = desired
            if (next === request || closed || !sessionCurrent() || display !== created ||
                !created.owner.asBinder().isBinderAlive) return false
            // A picker may cover a launch already sent to ActivityManager.
            // Finish read-only checks so a later show can reuse a confirmed task.
            if (includeHidden && next == null) return surfaceHandoff.isPending(request.texture)
            return surfaceHandoff.canObserve(request.texture, next?.texture)
        }
        try {
            fun active() = isCurrent(request) && display === created && created.owner.asBinder().isBinderAlive
            fun confirming() = active() || handingOff(includeHidden = true)
            fun canLaunch(): Boolean {
                val limits = CarReceiverUi.state.value.limits
                return active() && !surfaceHandoff.isPending(request.texture) &&
                    allowsInteraction(limits) && !(request.inMusicCard && limits.musicLists)
            }
            suspend fun readyToLaunch(phase: String): Boolean {
                if (!canLaunch()) return false
                checkPower(request, created, surface, phase)
                if (request.powerBlocked && canLaunch()) {
                    // Some display groups publish ON asynchronously after accepting the
                    // request. Re-read once before abandoning the still-empty display.
                    delay(150)
                    checkPower(request, created, surface, phase)
                }
                if (!canLaunch()) return false
                if (!request.powerBlocked) return true
                reportFailure(request, R.string.car_projection_create_failed) { request.powerBlocked }
                return false
            }
            if (!readyToLaunch("created")) return false
            if (stabilizeExpandedWindow && request.expanded && !prepareExpandedWindow(request)) return false
            if (!canLaunch()) return false
            suspend fun launchApp(): SpikeDisplay.LaunchResult {
                if (isMusicPlayer && !MusicApps.canColdStart(packageName)) {
                    return SpikeDisplay.LaunchResult(false, "previous launch pending")
                }
                val result = try {
                    SpikeDisplay.amStartLauncherOnDisplay(
                        id, component.flattenToShortString(), window.customFreeform,
                        newFullscreenTask = weChatTablet, retry = !isMusicPlayer,
                        canStart = ::canLaunch,
                    )
                } catch (e: ShellDispatchCancelled) {
                    launchGuard.onTimeout()
                    if (isMusicPlayer) MusicApps.noteUnconfirmedLaunch(packageName)
                    throw e.cancellation
                }
                if (isMusicPlayer && result.unconfirmed) MusicApps.noteUnconfirmedLaunch(packageName)
                return result
            }
            var windowUsable = true
            suspend fun confirmApp(): Boolean {
                val confirmed = MediaTaskWindow.confirmLaunch(id, packageName, stillOpen = ::confirming,
                    player = isMusicPlayer, recoverPower = {
                        active() && checkPower(request, created, surface, "confirm")
                    }) {
                    if (!active()) return@confirmLaunch
                    if (weChatTablet) {
                        // The second pane can depend on a chat selection in the first window.
                        windowUsable = MediaTaskWindow.awaitUsableTabletWindow(id, packageName, viewport, ::active)
                    } else if (!customApp) windowUsable = applyWindowMode(request)
                }
                if (confirmed && customApp && !weChatTablet && active()) windowUsable = applyWindowMode(request)
                return confirmed
            }
            val reuse = if (isMusicPlayer) {
                val idle = MusicBridge.liveIdleDisplay(app)
                val fresh = MediaTaskWindow.snapshot { ShizukuTools.exec(it, 2_000, ::confirming) }
                val before = MediaTaskWindow.reusableMusicTask(previous, packageName, id, idle)
                val after = fresh?.let { MediaTaskWindow.reusableMusicTask(it, packageName, id, idle) }
                val coldStart = fresh != null && previous.none { it.involves(packageName) } &&
                    fresh.none { it.involves(packageName) }
                if (!canLaunch()) return false
                if (!coldStart && (before == null || !MediaTaskWindow.sameMusicTask(before, after))) {
                    reportFailure(request, R.string.car_projection_task_failed)
                    HyperCarRepo.log("VIDEO-CARD: package=$packageName skip ambiguous or changed player task")
                    return false
                }
                before
            } else null
            // Window preparation and the task snapshot can straddle a lock/unlock.
            if (!readyToLaunch("launch")) return false
            var result = if (reuse == null) launchApp() else {
                val moved = runCatching {
                    ShizukuTools.exec("am display move-stack ${reuse.rootId} $id", 3_000, ::canLaunch)
                }.getOrNull()
                val ok = moved?.ok == true && !moved.err.contains("Error") && !moved.out.contains("Error")
                SpikeDisplay.LaunchResult(ok, "reuse task=${reuse.id} display=${reuse.displayId}→$id moved=$ok",
                    unconfirmed = moved?.unconfirmed == true)
            }
            // ActivityManager can accept a move/start even when the shell result is lost.
            // Confirm the task instead of issuing another launcher intent.
            var confirmed = (result.ok || result.unconfirmed || isMusicPlayer) && confirming() && confirmApp()
            if (confirmed && reuse != null) {
                val tasks = MediaTaskWindow.snapshot { ShizukuTools.exec(it, 2_000, ::confirming) }
                confirmed = tasks?.let { MediaTaskWindow.exclusiveProjectedTask(it, id, packageName) }?.id == reuse.id
            }
            if (window.customFreeform && result.ok && !request.powerBlocked && !(confirmed && windowUsable) &&
                MediaTaskWindow.canRetryExitedApp(packageName, ::active) && readyToLaunch("retry")
            ) {
                HyperCarRepo.log("VIDEO-CARD: package=$packageName display=$id retry after task exit")
                result = launchApp()
                confirmed = (result.ok || result.unconfirmed) && confirming() && confirmApp()
            }
            // A retired resize may have failed even though the original launch succeeded.
            // Only the successor can size the window or publish a viewport for its texture.
            taskConfirmed = confirmed
            launchGuard.onResult(confirmed, result.ok, result.unconfirmed, handingOff())
            if (isMusicPlayer && result.ok && !confirmed && !active()) MusicApps.noteUnconfirmedLaunch(packageName)
            val output = if (confirmed && windowUsable && active()) outputViewport(request, created, viewport) else null
            if (confirmed && previousTokens != null && confirming()) {
                val current = MediaTaskWindow.snapshot { ShizukuTools.exec(it, 2_000, ::confirming) }
                val task = current?.let { MediaTaskWindow.exclusiveProjectedTask(it, id, packageName) }
                if (task != null && confirming()) {
                    val reused = previous.filter { it.involves(packageName) }.singleOrNull()
                        ?.let { it.id == task.id && it.belongsTo(packageName) } == true
                    projectedPlayback = ProjectedPlayback(task.id, reused, previousTokens).also { playback ->
                        MusicBridge.projectedTokens(app, packageName)?.let { playback.observe(task.id, it) }
                    }
                }
            }
            if (output != null && active()) {
                attachment = Attachment(request, surface, id, output)
                launched = true
                markWindowReady(request, created, output)
            } else if (request.powerBlocked) {
                reportFailure(request, R.string.car_projection_create_failed) { request.powerBlocked }
            } else if (!weChatTablet && isCurrent(request)) {
                reportFailure(request, when {
                    confirmed && customApp -> R.string.car_projection_landscape_failed
                    result.ok -> R.string.car_projection_app_closed
                    else -> R.string.car_projection_app_failed
                }) { error.value == null } // A failed power retry may have already reported the cause.
            }
            HyperCarRepo.log("VIDEO-CARD: package=$packageName display=$id size=${viewport.width}x${viewport.height} dpi=${viewport.dpi} tablet=$weChatTablet ready=$launched " +
                "taskConfirmed=$taskConfirmed handoff=${!launched && taskConfirmed && handingOff()} region=${output?.region} result=${result.detail.take(300)}")
            return launched
        } finally {
            if (!launched && !(taskConfirmed && handingOff(includeHidden = true))) releaseDisplay()
        }
    }

    private fun hide(texture: SurfaceTexture) {
        if (closed || desired?.texture !== texture) return
        val expected = surfaceHandoff.holdForHide(texture)
        val hiddenAt = input.hide()
        windowViewport.value = null
        scope.launch {
            // Keep the producer through an explicit pane switch, but bound the
            // wait if a menu or a receiver restriction prevents the next show.
            if (expected) delay(650)
            changes.withLock {
                if (closed || !input.stillHidden(hiddenAt)) return@withLock
                launchGuard.onHidden()
                detachSurface()
            }
        }
    }

    // Protected by changes. The actual producer may be newer than attachment
    // if the view left during the first launch or a window resize.
    private fun detachSurface() {
        display?.let { target ->
            runCatching { target.owner.updateDisplaySurface(target.id, null, 0, 0, 0) }
        }
        val old = attachment
        attachment = null
        old?.surface?.release()
        surfaceHandoff.finish()
    }

    fun dismiss() = close(CloseReason.UserDismissed)

    fun dismissMusicCard() = close(CloseReason.MusicCardDismissed)

    fun dispose() = close(CloseReason.ViewDisposed)

    private fun close(reason: CloseReason) {
        if (closed) return
        closeReason = reason
        input.replace(null)
        windowViewport.value = null
        scope.launch { changes.withLock { releaseDisplay() } }
    }

    fun touch(texture: SurfaceTexture, event: MotionEvent, applied: WindowMapping) {
        val display = attachment?.takeIf { isCurrent(it.request) && it.request.texture === texture } ?: return
        if (!allowsInteraction(CarReceiverUi.state.value.limits) || videoRestricted(display.request)) {
            cancelTouch()
            return
        }
        val viewport = display.viewport
        if (applied.viewport !== viewport || windowViewport.value !== viewport ||
            applied.width != display.request.viewWidth || applied.height != display.request.viewHeight) return
        val fitted = applied.target
        if (fitted != null && (event.actionMasked == MotionEvent.ACTION_DOWN ||
                event.actionMasked == MotionEvent.ACTION_POINTER_DOWN)) {
            val index = event.actionIndex
            if (index !in 0 until event.pointerCount || !fitted.contains(event.getX(index), event.getY(index))) {
                cancelTouch()
                return
            }
        }
        val frame = CarTouchFrame.fromView(event, applied.width, applied.height, viewport.size.width, viewport.size.height,
            applied.source, fitted) ?: return
        if (input.touch(display.request, display.displayId, frame, event.downTime) && frame.masked == MotionEvent.ACTION_UP) {
            observeProjectedPlayback(display)
        }
    }

    @Synchronized
    private fun observeProjectedPlayback(view: Attachment, opening: Boolean = false) {
        if (!isCurrent(view.request) || attachment?.request !== view.request) return
        val playback = projectedPlayback?.takeIf { it.needsObservation } ?: return
        if (opening) playbackObservation?.cancel() else if (playbackObservation?.isActive == true) return
        playbackObservation = scope.launch {
            // Autoplay can publish a session after the first frame without any touch.
            // Do not hold the surface handoff mutex while waiting on the shell.
            fun active() = isCurrent(view.request) && projectedPlayback === playback &&
                attachment?.request === view.request && displayId == view.displayId && playback.needsObservation
            repeat(if (opening) 2 else 1) { attempt ->
                delay(if (attempt == 0) 350L else 1_000L)
                if (!active()) return@launch
                val token = MusicBridge.projectedTokens(app, packageName)?.singleOrNull() ?: return@repeat
                val tasks = MediaTaskWindow.snapshot { ShizukuTools.exec(it, 2_000, ::active) } ?: return@repeat
                val task = MediaTaskWindow.exclusiveProjectedTask(tasks, view.displayId, packageName) ?: return@launch
                val tokens = MusicBridge.projectedTokens(app, packageName) ?: return@repeat
                if (active() && tokens.singleOrNull() == token) playback.observe(task.id, tokens)
            }
        }
    }

    fun readyViewport(texture: SurfaceTexture?, viewport: WindowViewport?): WindowViewport? {
        val current = attachment ?: return null
        return viewport?.takeIf { current.viewport === it && windowViewport.value === it &&
            current.request.texture === texture && isCurrent(current.request) }
    }

    fun allowsInteraction(limits: UiLimits) = limits.allowsProjection(packageName, dialer)

    private fun videoRestricted(request: Request) = shortVideo &&
        CarReceiverUi.state.value.limits.restrictsVideo(packageName, request.inMusicCard)

    fun cancelTouch() = input.cancel()

    private fun sessionCurrent() = generation == CarUiCaster.projectionGeneration &&
        CarReceiverUi.state.value.session == receiverSession

    /** Only an observed OFF → ON transition warrants another window poll. Never infer power
     * from a quiet TextureView: e.g. paused playback or a static album cover. */
    private suspend fun checkPower(request: Request, target: SpikeShell.MediaCardDisplay,
                                   surface: Surface, phase: String): Boolean {
        val pane = request.pane
        request.blockedWhile = null
        val admission = pane.admission(CarReceiverUi.state.value) ?: return false
        val page = MapController.touchPageStamp()
        val pageRequest = MapController.stablePageRequest(page) ?: return false
        val grant = ShizukuTools.currentGrant ?: return false
        fun current(): Boolean {
            val receiver = CarReceiverUi.state.value
            return admission.current(receiver) && display === target && desired === request &&
                !closed && error.value == null && generation == CarUiCaster.projectionGeneration &&
                CarHomeWindow.current === home && home.displayId == CarUiCaster.currentDisplayId &&
                CarUiCaster.running && MapController.stablePageRequest(page) === pageRequest &&
                receiver.allowsMediaPower(receiverSession, page, packageName, dialer, request.inMusicCard) &&
                !surfaceHandoff.isPending(request.texture) && !request.texture.isReleased && surface.isValid &&
                ShizukuTools.currentGrant === grant && SpikeShell.userServiceBinder === target.owner.asBinder()
        }
        if (target.id <= 0 || !current()) return false
        fun state() = runCatching {
            displays?.getDisplay(target.id)?.takeIf {
                it.isValid && it.displayId == target.id && it.name == SpikeShell.MEDIA_CARD_DISPLAY_NAME
            }?.state
        }.getOrNull()
        val before = state()
        val result = if (before == Display.STATE_OFF) {
            power.restoreIfOff(target.id, page.screenCycle, ::state, ::current) {
                SpikeShell.restoreMediaDisplayPower(target, ::current)
            }
        } else null
        val after = if (before == Display.STATE_OFF) state() else before
        if (!current()) return false
        if (after == Display.STATE_OFF) request.blockedWhile = ::current
        val last = pane.lastFrameAt
        // One post-recovery observation distinguishes an accepted power request from new
        // texture output. A quiet app is diagnostic only, never a reason to restart a task.
        val now = SystemClock.uptimeMillis()
        val changed = request.lastCycle != page.screenCycle ||
            request.lastAdmission?.current(CarReceiverUi.state.value) != true
        val followUp = !changed && request.followUpAt != 0L && now >= request.followUpAt
        if (changed || followUp) request.followUpAt = 0L
        if (result != null) request.followUpAt = now + 1_000L
        if (result != null || changed || request.lastPowerState != after ||
            request.firstFrameSeen != (last >= 0) || followUp) {
            request.lastCycle = page.screenCycle
            request.lastAdmission = admission
            request.lastPowerState = after
            request.firstFrameSeen = last >= 0
            val age = if (last < 0) -1L else (now - last).coerceAtLeast(0L)
            HyperCarRepo.log("VIDEO-CARD: event=projection_power role=app package=$packageName " +
                "display=${target.id} card=${request.inMusicCard} phase=$phase cycle=${page.screenCycle} session=$receiverSession " +
                "before=$before after=$after frameAgeMs=$age followUp=$followUp ${result.orEmpty()}")
        }
        return before == Display.STATE_OFF && after == Display.STATE_ON
    }

    private fun isCurrent(request: Request): Boolean {
        if (closed || desired !== request) return false
        val receiver = CarReceiverUi.state.value
        if (receiver.session != receiverSession || generation != CarUiCaster.projectionGeneration) return false
        return receiver.limits.keepMediaSurface(packageName, dialer, request.inMusicCard, CarUiSettings.videoAudio)
    }

    private fun windowShell(request: Request, target: SpikeShell.MediaCardDisplay): suspend (String) -> ExecResult =
        { command -> ShizukuTools.exec(command, 2_000) {
            isCurrent(request) && display === target && target.owner.asBinder().isBinderAlive
        } }

    private suspend fun fitPlayer(
        request: Request, target: SpikeShell.MediaCardDisplay, region: ProjectionRegion,
    ): ProjectionRegion? {
        if (!(isMusicPlayer || shortVideo) || request.fitAttempted ||
            !region.hasPlayerSideBars(request.size)) return region
        fun current() = isCurrent(request) && display === target && target.owner.asBinder().isBinderAlive &&
            !videoRestricted(request)
        if (!current()) return region
        if (++request.ownershipChecks > 2) return region
        withContext(Dispatchers.Main.immediate) {
            if (current()) {
                input.cancel()
                windowViewport.value = null
            }
        }
        return window.fitPlayerCard(target.id, packageName, request.size, region, ::current,
            onOwned = { request.fitAttempted = true })
    }

    private suspend fun outputViewport(
        request: Request, target: SpikeShell.MediaCardDisplay, size: PhoneProjectionSize,
        fitWindow: Boolean = false, checkExpandedBounds: Boolean = false, reusePlayerMode: Boolean = false,
    ): WindowViewport {
        // expanded controls landscape windowing mode. Portrait and square video
        // panes can still have scaled input bounds after leaving a card.
        val measureWindow = request.inMusicCard || fitWindow || shortVideo ||
            (checkExpandedBounds || isMusicPlayer) && request.expanded &&
            !window.weChatTablet && window.projectedRegion == null
        fun current() = isCurrent(request) && display === target && target.owner.asBinder().isBinderAlive
        suspend fun resizeOwnedPlayer(): ProjectionRegion? {
            request.ownershipChecks++
            return window.fitPlayerCard(target.id, packageName, size, null, ::current,
                onOwned = { request.fitAttempted = true })
        }
        val resized = if (reusePlayerMode) resizeOwnedPlayer() else null
        val measured = resized ?: if (measureWindow) {
            val old = attachment?.viewport?.takeIf { it.size.width != size.width || it.size.height != size.height }?.region
            MediaTaskWindow.projectedAppRegion(target.id, packageName, size, ::current,
                retiredRegion = old, resizingPlayer = (isMusicPlayer || shortVideo) && (checkExpandedBounds || request.expanded),
                previousSize = window.oppositeSize(request.inMusicCard).takeIf { isMusicPlayer || shortVideo })
        } else null
        // A stale expanded frame may be larger than the new display and fail measurement.
        val fitted = if (reusePlayerMode && !request.fitAttempted && current()) {
            resizeOwnedPlayer() ?: measured
        } else measured?.let { fitPlayer(request, target, it) }
        return WindowViewport(size, fitted ?: window.projectedRegion,
            fit = window.weChatTablet || request.inMusicCard || fitWindow, watchRegion = measureWindow,
            bottomCrop = if (shortVideo) CarUiSettings.videoBottomCrop else 0,
            viewWidth = request.viewWidth, viewHeight = request.viewHeight)
    }

    private suspend fun markWindowReady(request: Request, target: SpikeShell.MediaCardDisplay, viewport: WindowViewport) {
        fun attached() = !closed && sessionCurrent() && desired === request && display === target &&
            attachment?.request === request && target.owner.asBinder().isBinderAlive
        fun active() = attached() && isCurrent(request)
        if (!attached()) return
        val surface = attachment?.surface ?: return
        if (shortVideo && active()) attachment?.let { observeProjectedPlayback(it, opening = true) }
        scope.launch {
            // A temporary restriction may vanish before Compose disposes this view.
            // Stop only when the producer retires, skip power checks while hidden.
            while (attached()) {
                delay(500)
                if (request.pane.token == null || !active() || !changes.tryLock()) continue
                try {
                    if (active()) checkPower(request, target, surface, "visible")
                } finally {
                    changes.unlock()
                }
            }
        }
        if (!active()) return
        val playerPane = waitForPlayerBounds && viewport.watchRegion
        val previous = window.oppositeSize(request.inMusicCard).takeIf { playerPane }
        val allowDefault = !playerPane || window.acceptInput(viewport.size, viewport.region)
        suspend fun publishInitial() {
            withContext(Dispatchers.Main.immediate) {
                if (active() && attachment?.viewport === viewport) windowViewport.value = viewport
            }
        }
        // A very early Home can win before we ever measured the first window.
        // Keep the new view non-interactive during discovery even on that first handoff.
        if (allowDefault && (previous == null || viewport.region != null)) publishInitial()
        if (!viewport.watchRegion || !active()) return
        scope.launch {
            // If task publication lagged behind window measurement, even an unchanged
            // letterbox needs one more check after the launch settles.
            val initial = viewport.region.takeUnless { request.ownershipChecks == 1 && !request.fitAttempted }
            MediaTaskWindow.watchProjectedAppRegion(target.id, packageName, viewport.size, initial, ::active,
                previousSize = previous,
                onMissingInput = {
                    changes.withLock {
                        // A resize can arrive long after the initial viewport. Never restore
                        // its old crop or guess a 1:1 mapping after observing scaled input.
                        if (!active() || playerPane && !window.acceptInput(viewport.size, null)) return@withLock
                        withContext(Dispatchers.Main.immediate) {
                            val current = attachment
                            if (current != null && active() && windowViewport.value == null) {
                                val logical = current.viewport.withRegion(null)
                                attachment = current.copy(viewport = logical)
                                windowViewport.value = logical
                            }
                        }
                    }
                },
                onRetiredBounds = { task, bounds ->
                    changes.withLock {
                        fun current() = active() && window.needsFullscreenReset && !videoRestricted(request)
                        val sent = MediaTaskWindow.restorePaneBounds(target.id, packageName, viewport.size,
                            task, bounds, ::current) { cmd -> ShizukuTools.exec(cmd, 2_000, ::current) }
                        if (sent) {
                            withContext(Dispatchers.Main.immediate) {
                                if (active()) {
                                    input.cancel()
                                    windowViewport.value = null
                                }
                            }
                            HyperCarRepo.log("VIDEO-CARD: display=${target.id} task=$task requested resize after late bounds=$bounds")
                        }
                        sent
                    }
                },
                onChange = { region ->
                    changes.withLock {
                        if (!active()) return@withLock region
                        val fitted = fitPlayer(request, target, region) ?: return@withLock null
                        if (playerPane && active()) window.acceptInput(viewport.size, fitted)
                        withContext(Dispatchers.Main.immediate) {
                            val current = attachment
                            if (current != null && active()) {
                                // An ongoing gesture still uses the old coordinate transform.
                                input.cancel()
                                val next = current.viewport.withRegion(fitted)
                                attachment = current.copy(viewport = next)
                                windowViewport.value = next
                            }
                        }
                        fitted
                    }
                })
        }
    }

    private suspend fun prepareExpandedWindow(request: Request): Boolean {
        val target = display ?: return false
        fun current() = isCurrent(request) && display === target && target.owner.asBinder().isBinderAlive
        val exec: suspend (String) -> ExecResult = { ShizukuTools.exec(it, 2_000, ::current) }
        val prepared = MediaTaskWindow.prepareExpandedShortVideo(target.id, exec)
        window.shortVideo = prepared
        // The launcher still requests fullscreen; judge the result by its actual window.
        if (window.weChatTablet) return current()
        if (customApp && prepared.ready && current()) {
            window.needsFullscreenReset = true
            window.customFreeform = MediaTaskWindow.freeform(target.id, exec)
            if (!window.customFreeform && !window.resetFullscreen(target.id, exec)) {
                if (current()) reportFailure(request, R.string.car_projection_landscape_failed)
                return false
            }
        }
        HyperCarRepo.log("VIDEO-CARD: package=$packageName display=${target.id} landscapePreparation=${prepared.ready} freeform=${window.customFreeform}")
        return current()
    }

    private suspend fun applyWindowMode(request: Request): Boolean {
        if (!isCurrent(request) || !request.expanded) return true
        if (stabilizeExpandedWindow && window.shortVideo == null && !prepareExpandedWindow(request)) return false
        if (!isCurrent(request)) return false
        if (window.weChatTablet) return true
        if (customApp) {
            val target = display ?: return false
            val viewport = request.size
            val current = { isCurrent(request) && display === target && target.owner.asBinder().isBinderAlive }
            val ready = if (window.customFreeform) {
                window.projectedRegion = MediaTaskWindow.resizeExpandedApp(
                    target.id, packageName, viewport.width, viewport.height, current,
                )
                window.projectedRegion != null
            } else MediaTaskWindow.awaitLandscapeFullscreen(target.id, packageName, viewport.width, viewport.height, current)
            HyperCarRepo.log("VIDEO-CARD: package=$packageName display=${target.id} landscapeWindow=$ready " +
                "freeform=${window.customFreeform} region=${window.projectedRegion}")
            return ready
        }
        if (shortVideo && window.shortVideo?.ready != true) return true
        val target = display ?: return false
        fun current() = isCurrent(request) && display === target && target.owner.asBinder().isBinderAlive
        val exec = windowShell(request, target)
        val viewport = request.size
        window.needsFullscreenReset = true
        val expanded = runCatching {
            MediaTaskWindow.expand(target.id, packageName, viewport.width, viewport.height, ::current, exec)
        }.getOrDefault(false)
        if (!current()) return false
        val usable = expanded || window.resetFullscreen(target.id, exec)
        HyperCarRepo.log("VIDEO-CARD: package=$packageName display=$displayId expandedWindow=$expanded")
        return usable || !stabilizeExpandedWindow
    }

    private suspend fun releaseDisplay() {
        // A view can be hidden and then disposed before its delayed show ever
        // takes the lock. In that case there is no display to release its hold.
        val target = display ?: return surfaceHandoff.finish()
        val lease = checkNotNull(displayLease)
        lease.retireIfHidden = null
        val previous = tasksBeforeLaunch
        val playback = projectedPlayback
        val fullscreen = window.needsFullscreenReset
        val pkg = packageName
        val closeMusicCard = closeReason == CloseReason.MusicCardDismissed ||
            closeReason == CloseReason.UserDismissed && usedMusicCard
        val policy = MediaReleasePolicy(isMusicPlayer, closeMusicCard)
        val finishCardTasks = policy.finishCardTasks
        val closeTasks = closeReason == CloseReason.UserDismissed && shortVideo && !closeMusicCard
        val orientation = window.shortVideo?.restoreIgnoreOrientation?.takeUnless { closeTasks || finishCardTasks }
        val systemReturn = isMusicPlayer && fullscreen && target.movesToPrimary
        val moveTasksBeforeReset = window.customFreeform || closeMusicCard && !systemReturn
        val expectedDestinations = mutableMapOf<Int, Int?>()
        val guard = MediaTaskWindow.ReleaseGuard()
        val shell: suspend (String) -> ExecResult = { command ->
            ShizukuTools.exec(command, 2_000) { target.owner.asBinder().isBinderAlive }
        }
        var pauseChecked = false
        val cleanup = MediaCardRelease(
            ownerAlive = { target.owner.asBinder().isBinderAlive },
            restore = {
                if (finishCardTasks && playback != null && !pauseChecked && sessionCurrent()) {
                    pauseChecked = true
                    val tasks = MediaTaskWindow.snapshot(shell)
                    val task = tasks?.let { MediaTaskWindow.exclusiveProjectedTask(it, target.id, pkg, requireVisible = false) }
                    if (task != null) {
                        MusicBridge.pauseProjectedPlayback(app, pkg, task.id, playback) {
                            sessionCurrent() && target.owner.asBinder().isBinderAlive
                        }
                    }
                }
                MediaTaskWindow.restoreBeforeRelease(
                    target.id, pkg, previous, fullscreen, orientation, closeTasks, expectedDestinations,
                    reportWindow = { HyperCarRepo.log("VIDEO-CARD: package=$pkg window restore: $it") },
                    moveTasksBeforeReset = moveTasksBeforeReset,
                    systemReturn = systemReturn,
                    keepNewTasksOnDisplay = policy.keepNewTasks, guard = guard, exec = shell,
                )
            },
            release = {
                val released = if (finishCardTasks) MediaTaskWindow.closeMusicCard(target.id, pkg, previous,
                    closeOnRemoval = { target.owner.closeMediaCardDisplay(target.id) },
                    releaseDisplay = { target.owner.releaseDisplayById(target.id) },
                    report = { HyperCarRepo.log("VIDEO-CARD: package=$pkg display=${target.id} close $it") },
                    guard = guard, exec = shell,
                ) else target.owner.releaseDisplayById(target.id).startsWith("OK")
                if (released) HyperCarRepo.log("VIDEO-CARD: package=$pkg display=${target.id} released")
                released
            },
        )
        display = null
        displayLease = null
        tasksBeforeLaunch = null
        playbackObservation?.cancel()
        playbackObservation = null
        projectedPlayback = null
        window = MediaCardWindowState()
        val surface = attachment?.surface
        attachment = null
        try {
            if (!handoffs.cleanUp(pkg, lease, cleanup::attempt)) {
                HyperCarRepo.log("VIDEO-CARD: package=$pkg display=${target.id} cleanup pending")
                scope.launch {
                    var retryMs = 500L
                    do {
                        delay(retryMs)
                        retryMs = (retryMs * 2).coerceAtMost(10_000L)
                    } while (!handoffs.cleanUp(pkg, lease, cleanup::attempt))
                    HyperCarRepo.log("VIDEO-CARD: package=$pkg display=${target.id} cleanup finished")
                }
            }
        } finally {
            surface?.release()
            surfaceHandoff.finish()
        }
    }

    companion object {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val handoffs = MediaCardHandoffs()
        private val automatic = java.util.concurrent.atomic.AtomicReference<MediaCardProjection?>()
        internal fun bindAutomatic(owner: MediaCardProjection): () -> Unit {
            automatic.set(owner)
            return { automatic.compareAndSet(owner, null) }
        }

        internal fun automaticReady(pkg: String): Boolean {
            val owner = automatic.get() ?: return false
            val receiver = CarReceiverUi.state.value
            return owner.packageName == pkg && receiver.session == owner.receiverSession &&
                owner.windowViewport.value != null && owner.sessionCurrent() && receiver.screenOwned != false &&
                !receiver.limits.musicLists && receiver.limits.allowsProjection(pkg, owner.dialer)
        }
        internal fun ownsPlayer(pkg: String) = handoffs.owns(pkg)
    }
}

// Closing a view never means stopping a player, even when its first task was created on the card.
internal class MediaReleasePolicy(player: Boolean, closeMusicCard: Boolean) {
    val finishCardTasks = closeMusicCard && !player
    val keepNewTasks = closeMusicCard || player
}

/** A package's next launch may snapshot tasks once the original display is released or its owner dies. */
internal class MediaCardHandoffs {
    class Lease {
        @Volatile var ownerAlive: (() -> Boolean)? = null
        @Volatile var retireIfHidden: (() -> Unit)? = null
        var cleaning = false
    }
    private val leases = mutableMapOf<String, Lease>()

    @Synchronized fun owns(packageName: String): Boolean {
        val held = leases[packageName] ?: return false
        return held.cleaning || held.ownerAlive?.invoke() != false
    }

    @Synchronized fun tryAcquire(packageName: String): Lease? {
        if (owns(packageName)) {
            leases[packageName]?.retireIfHidden?.invoke()
            return null
        }
        return Lease().also { leases[packageName] = it }
    }

    @Synchronized fun finish(packageName: String, lease: Lease) {
        if (leases[packageName] === lease) leases.remove(packageName)
    }

    suspend fun cleanUp(packageName: String, lease: Lease, attempt: suspend () -> Boolean): Boolean {
        synchronized(this) {
            if (leases[packageName] !== lease) return true
            if (lease.cleaning) return false
            lease.cleaning = true
        }
        var done = false
        try {
            done = attempt()
            return done
        } finally {
            synchronized(this) {
                lease.cleaning = false
                if (done) finish(packageName, lease)
            }
        }
    }
}

// Protected by changes. A successor must not launch again while the old start
// could be publishing its task. A lost shell reply survives even a full hide.
internal class ProjectionLaunchGuard {
    private var timedOut = false
    private var pendingHandoff = false
    val blocked get() = timedOut || pendingHandoff

    fun onTimeout() { timedOut = true }

    fun onResult(confirmed: Boolean, accepted: Boolean, unconfirmed: Boolean, handingOff: Boolean) {
        timedOut = !confirmed && unconfirmed
        pendingHandoff = !confirmed && accepted && handingOff
    }

    fun onHidden() { pendingHandoff = false }
}

/** Each retired display keeps its creating service and task snapshot until release is acknowledged. */
internal class MediaCardRelease(
    private val ownerAlive: () -> Boolean,
    private val restore: suspend () -> Boolean,
    private val release: suspend () -> Boolean,
) {
    private var restored = false

    suspend fun attempt(): Boolean {
        if (!ownerAlive()) return true
        if (!restored) restored = runCatching { restore() }.getOrDefault(false)
        if (!ownerAlive()) return true
        return restored && runCatching { release() }.getOrDefault(false)
    }
}
