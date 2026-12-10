package io.github.hypercar.carui

import android.content.Context
import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.view.MotionEvent
import android.view.Surface
import io.github.hypercar.R
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.shizuku.ExecResult
import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.spike.SpikeDisplay
import io.github.hypercar.spike.SpikeShell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Projects one application task onto the full-sized pane. */
internal class MediaCardProjection(context: Context, private val packageName: String, private val dialer: String?) {
    private val app = context.applicationContext
    private val size = PhoneProjectionSize.read(context)
    val error = MutableStateFlow<Int?>(null)
    val windowViewport = MutableStateFlow<WindowViewport?>(null)
    private val shortVideo = ShortVideoApps.isSupported(packageName)
    private val customApp = packageName != dialer && !shortVideo && !MusicApps.isKnownPlayer(packageName)
    val stabilizeExpandedWindow = customApp || shortVideo

    private val input = ProjectionSurfaceInput<Request> { id, frame, downTime ->
        val event = frame.obtain(downTime, SystemClock.uptimeMillis())
        try {
            val target = display?.takeIf { it.id == id }
            runCatching { target?.owner?.touchEvent(id, event)?.startsWith("OK") == true }.getOrDefault(false)
        } finally { event.recycle() }
    }
    private val desired get() = input.desired
    private enum class CloseReason { UserDismissed, ViewDisposed }
    @Volatile private var closeReason: CloseReason? = null
    private val closed get() = closeReason != null
    private val endProjectedTask get() = closeReason == CloseReason.UserDismissed && shortVideo
    @Volatile private var attachment: Attachment? = null
    @Volatile private var display: SpikeShell.MediaCardDisplay? = null
    private val displayId get() = display?.id ?: -1
    private val changes = Mutex()
    private var displayLease: MediaCardHandoffs.Lease? = null
    private var tasksBeforeLaunch: List<MediaTaskWindow.Task>? = null
    private var window = MediaCardWindowState()
    private var weChatTabletFailed = false

    private data class Request(
        val texture: SurfaceTexture, val size: PhoneProjectionSize, val expanded: Boolean,
        val viewWidth: Int, val viewHeight: Int,
    )
    data class WindowViewport(val size: PhoneProjectionSize, val region: ProjectionRegion?, val fit: Boolean)
    private data class Attachment(
        val request: Request, val surface: Surface, val displayId: Int, val viewport: WindowViewport,
    )

    fun show(texture: SurfaceTexture, viewWidth: Int, viewHeight: Int) {
        if (closed || viewWidth <= 0 || viewHeight <= 0) return
        val viewport = size.expanded(viewWidth, viewHeight)
        val request = Request(texture, viewport, viewport.width > viewport.height, viewWidth, viewHeight)
        if (!input.replace(request)) return
        windowViewport.value = null
        error.value = null
        scope.launch {
            changes.withLock {
                if (!isCurrent(request)) return@withLock
                val surface = runCatching { Surface(texture) }.getOrNull()
                if (surface == null) {
                    if (isCurrent(request)) error.value = R.string.car_projection_create_failed
                    return@withLock
                }
                var attached = false
                try {
                    if (display?.owner?.asBinder()?.isBinderAlive == false) releaseDisplay()
                    if (displayId > 0 && customApp && request.expanded != (window.shortVideo != null)) {
                        // Changing an occupied custom-app display between window modes can restart its task.
                        releaseDisplay()
                    }
                    if (displayId > 0 && !request.expanded && !window.collapse(displayId)) {
                        HyperCarRepo.log("VIDEO-CARD: package=$packageName display=$displayId rebuilding for portrait viewport")
                        releaseDisplay()
                    }
                    if (!isCurrent(request)) return@withLock
                    val target = display
                    if (target != null) {
                        if (!isCurrent(request)) return@withLock
                        val reuseSize = if (window.weChatTablet) PhoneProjectionSize.WECHAT_TABLET else viewport
                        texture.setDefaultBufferSize(reuseSize.width, reuseSize.height)
                        val updated = runCatching { target.owner.updateDisplaySurface(
                            target.id, surface, reuseSize.width, reuseSize.height, reuseSize.dpi,
                        ).startsWith("OK") }.getOrDefault(false)
                        if (updated && (window.weChatTablet || applyWindowMode(request)) && isCurrent(request)) {
                            attachment?.surface?.release()
                            val output = WindowViewport(reuseSize, window.projectedRegion, window.weChatTablet)
                            attachment = Attachment(request, surface, target.id, output)
                            attached = true
                            markWindowReady(request, output)
                            HyperCarRepo.log("VIDEO-CARD: package=$packageName surface reattached display=$displayId size=${reuseSize.width}x${reuseSize.height} dpi=${reuseSize.dpi}")
                            return@withLock
                        }
                        releaseDisplay()
                    }
                    if (isCurrent(request)) attached = open(request, surface)
                } finally {
                    if (!attached) surface.release()
                }
            }
        }
    }

    private suspend fun open(request: Request, surface: Surface): Boolean {
        if (packageName == ProjectionApps.WECHAT_PACKAGE && request.expanded && !weChatTabletFailed) {
            if (tryOpen(request, surface, weChatTablet = true)) return true
            if (!isCurrent(request)) return false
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
                    return open(request, surface, lease, weChatTablet)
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
        val viewport = if (weChatTablet) PhoneProjectionSize.WECHAT_TABLET else request.size
        val component = runCatching { ProjectionApps.launcherComponent(app, packageName) }.getOrNull()
        if (component == null) {
            if (!weChatTablet && isCurrent(request)) error.value = R.string.car_projection_launch_failed
            return false
        }
        SpikeShell.connect(app)
        if (!isCurrent(request)) return false
        val previous = runCatching { MediaTaskWindow.snapshot() }.getOrNull() ?: run {
            if (!weChatTablet && isCurrent(request)) error.value = R.string.car_projection_task_failed
            return false
        }
        if (!isCurrent(request)) return false
        request.texture.setDefaultBufferSize(viewport.width, viewport.height)
        // Leave Android's task migration enabled if the display owner dies or cleanup cannot run.
        val created = SpikeShell.createMediaCardDisplay(surface, viewport.width, viewport.height, viewport.dpi).getOrElse {
            if (!weChatTablet && isCurrent(request)) error.value = R.string.car_projection_shizuku_failed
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
        tasksBeforeLaunch = previous
        window.weChatTablet = weChatTablet
        var launched = false
        try {
            if (!isCurrent(request)) return false
            if (stabilizeExpandedWindow && request.expanded && !prepareExpandedWindow(request)) return false
            if (!isCurrent(request)) return false
            fun active() = isCurrent(request) && display === created && created.owner.asBinder().isBinderAlive
            suspend fun launchApp() = SpikeDisplay.amStartLauncherOnDisplay(
                id, component.flattenToShortString(), window.customFreeform,
                newFullscreenTask = weChatTablet, canStart = ::active,
            )
            var windowUsable = true
            suspend fun confirmApp(): Boolean {
                val confirmed = MediaTaskWindow.confirmLaunch(id, packageName, stillOpen = ::active) {
                    if (weChatTablet) {
                        // The second pane can depend on a chat selection in the first window.
                        windowUsable = MediaTaskWindow.awaitUsableTabletWindow(id, packageName, viewport, ::active)
                    } else if (!customApp) windowUsable = applyWindowMode(request)
                }
                if (confirmed && customApp && !weChatTablet) windowUsable = applyWindowMode(request)
                return confirmed
            }
            var result = launchApp()
            var confirmed = result.ok && confirmApp()
            if (window.customFreeform && result.ok && !(confirmed && windowUsable) &&
                MediaTaskWindow.canRetryExitedApp(packageName, ::active)
            ) {
                HyperCarRepo.log("VIDEO-CARD: package=$packageName display=$id retry after task exit")
                result = launchApp()
                confirmed = result.ok && confirmApp()
            }
            launched = confirmed && windowUsable && active()
            if (launched) {
                val output = WindowViewport(viewport, window.projectedRegion, weChatTablet)
                attachment = Attachment(request, surface, id, output)
                markWindowReady(request, output)
            } else if (!weChatTablet && isCurrent(request)) {
                error.value = when {
                    confirmed && customApp -> R.string.car_projection_landscape_failed
                    result.ok -> R.string.car_projection_app_closed
                    else -> R.string.car_projection_app_failed
                }
            }
            HyperCarRepo.log("VIDEO-CARD: package=$packageName display=$id size=${viewport.width}x${viewport.height} dpi=${viewport.dpi} tablet=$weChatTablet ready=$launched result=${result.detail.take(300)}")
            return launched
        } finally {
            if (!launched) releaseDisplay()
        }
    }

    fun hide(texture: SurfaceTexture) {
        if (desired?.texture === texture) {
            input.replace(null)
            windowViewport.value = null
        }
        scope.launch {
            changes.withLock {
                val old = attachment?.takeIf { it.request.texture === texture } ?: return@withLock
                if (desired?.texture === texture) return@withLock
                runCatching { display?.owner?.updateDisplaySurface(old.displayId, null, 0, 0, 0) }
                attachment = null
                old.surface.release()
            }
        }
    }

    fun dismiss() = close(CloseReason.UserDismissed)

    fun dispose() = close(CloseReason.ViewDisposed)

    private fun close(reason: CloseReason) {
        if (closed) return
        closeReason = reason
        input.replace(null)
        windowViewport.value = null
        scope.launch { changes.withLock { releaseDisplay() } }
    }

    fun touch(texture: SurfaceTexture, event: MotionEvent, viewWidth: Int, viewHeight: Int) {
        val display = attachment?.takeIf { isCurrent(it.request) && it.request.texture === texture } ?: return
        if (!allowsInteraction(CarReceiverUi.state.value.limits)) {
            cancelTouch()
            return
        }
        val viewport = display.viewport
        val fitted = if (viewport.fit && viewWidth > 0 && viewHeight > 0) {
            if (windowViewport.value !== viewport) return
            viewport.size.fitRegion(viewWidth, viewHeight)
        } else null
        if (event.actionMasked == MotionEvent.ACTION_DOWN && fitted?.contains(event.x, event.y) == false) {
            cancelTouch()
            return
        }
        val frame = CarTouchFrame.fromView(event, viewWidth, viewHeight, viewport.size.width, viewport.size.height,
            viewport.region, fitted) ?: return
        input.touch(display.request, display.displayId, frame, event.downTime)
    }

    fun allowsInteraction(limits: UiLimits) = limits.allowsProjection(packageName, dialer)

    fun cancelTouch() = input.cancel()

    private fun isCurrent(request: Request) = !closed && desired === request

    private suspend fun markWindowReady(request: Request, viewport: WindowViewport) {
        withContext(Dispatchers.Main.immediate) {
            if (isCurrent(request)) {
                windowViewport.value = viewport
            }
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
                if (current()) error.value = R.string.car_projection_landscape_failed
                return false
            }
        }
        HyperCarRepo.log("VIDEO-CARD: package=$packageName display=${target.id} landscapePreparation=${prepared.ready} freeform=${window.customFreeform}")
        return current()
    }

    private suspend fun applyWindowMode(request: Request): Boolean {
        if (!isCurrent(request) || !request.expanded) return true
        if (shortVideo && window.shortVideo == null && !prepareExpandedWindow(request)) return false
        if (!isCurrent(request)) return false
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
        val viewport = request.size
        window.needsFullscreenReset = true
        val expanded = runCatching {
            MediaTaskWindow.expand(displayId, packageName, viewport.width, viewport.height)
        }.getOrDefault(false)
        val usable = expanded || window.resetFullscreen(displayId)
        HyperCarRepo.log("VIDEO-CARD: package=$packageName display=$displayId expandedWindow=$expanded")
        return usable || !stabilizeExpandedWindow
    }

    private suspend fun releaseDisplay() {
        val target = display ?: return
        val lease = checkNotNull(displayLease)
        lease.retireIfHidden = null
        val previous = tasksBeforeLaunch
        val fullscreen = window.needsFullscreenReset
        val moveTasksBeforeReset = window.customFreeform
        val closeTasks = endProjectedTask
        val orientation = window.shortVideo?.restoreIgnoreOrientation?.takeUnless { closeTasks }
        val expectedDestinations = mutableMapOf<Int, Int?>()
        val pkg = packageName
        val cleanup = MediaCardRelease(
            ownerAlive = { target.owner.asBinder().isBinderAlive },
            restore = {
                MediaTaskWindow.restoreBeforeRelease(
                    target.id, pkg, previous, fullscreen, orientation, closeTasks, expectedDestinations,
                    reportWindow = { HyperCarRepo.log("VIDEO-CARD: package=$pkg restored window differs: $it") },
                    moveTasksBeforeReset = moveTasksBeforeReset,
                ) { command ->
                    ShizukuTools.exec(command, 2_000) { target.owner.asBinder().isBinderAlive }
                }
            },
            release = { target.owner.releaseDisplayById(target.id).startsWith("OK") },
        )
        display = null
        displayLease = null
        tasksBeforeLaunch = null
        window = MediaCardWindowState()
        val surface = attachment?.surface
        attachment = null
        try {
            if (cleanup.attempt()) {
                handoffs.finish(pkg, lease)
            } else {
                HyperCarRepo.log("VIDEO-CARD: package=$pkg display=${target.id} cleanup pending")
                scope.launch {
                    var retryMs = 500L
                    do {
                        delay(retryMs)
                        retryMs = (retryMs * 2).coerceAtMost(10_000L)
                    } while (!cleanup.attempt())
                    handoffs.finish(pkg, lease)
                    HyperCarRepo.log("VIDEO-CARD: package=$pkg display=${target.id} cleanup finished")
                }
            }
        } finally { surface?.release() }
    }

    private companion object {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val handoffs = MediaCardHandoffs()
    }
}

/** A package's next launch may snapshot tasks once the original display is released or its owner dies. */
internal class MediaCardHandoffs {
    class Lease {
        @Volatile var ownerAlive: (() -> Boolean)? = null
        @Volatile var retireIfHidden: (() -> Unit)? = null
    }
    private val leases = mutableMapOf<String, Lease>()

    @Synchronized fun tryAcquire(packageName: String): Lease? {
        val held = leases[packageName]
        if (held != null && held.ownerAlive?.invoke() != false) {
            held.retireIfHidden?.invoke()
            return null
        }
        return Lease().also { leases[packageName] = it }
    }

    @Synchronized fun finish(packageName: String, lease: Lease) {
        if (leases[packageName] === lease) leases.remove(packageName)
    }
}

/** Each retired display keeps its creating service and task snapshot until release is acknowledged. */
internal class MediaCardRelease(
    private val ownerAlive: () -> Boolean,
    private val restore: suspend () -> Boolean,
    private val release: () -> Boolean,
) {
    private var restored = false

    suspend fun attempt(): Boolean {
        if (!ownerAlive()) return true
        if (!restored) restored = runCatching { restore() }.getOrDefault(false)
        return !ownerAlive() || (restored && runCatching { release() }.getOrDefault(false))
    }
}
