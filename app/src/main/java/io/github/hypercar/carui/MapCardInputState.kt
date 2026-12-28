package io.github.hypercar.carui

import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.StampedLock

/** A cold UCar task and its phone fallback share the same display across divider changes.
 * Only an explicit failure may trigger the fallback. A missing reply can mean UCar is live. */
internal enum class SplitAmapStart { UCAR, PHONE, RETIRED, UNCONFIRMED, REJECTED }

internal fun amapStartRejected(reply: String) =
    reply.startsWith("ERR map activity exit=") || reply == "ERR ActivityManager unavailable"

// Only a known cold phone task can use the clear-task splash and orientation overrides.
// A visible map on this display needs no new activity at all.
internal fun splitAmapPhoneEntry(preferred: MapProvider, displayId: Int,
                                tasks: List<MediaTaskWindow.Task>?, navigating: Boolean): AmapEntry? = when {
    tasks != null && MapApps.hasMapTask(tasks, displayId, MapProvider.AMAP) -> null
    navigating || tasks == null || tasks.any { it.involves(MapProvider.AMAP.packageName) } -> AmapEntry.PHONE_LAUNCHER
    else -> phoneFallbackEntry(preferred)
}

internal suspend fun finishSplitAmapStart(
    ucar: String,
    ownsLaunch: () -> Boolean,
    confirmTask: suspend () -> Boolean,
    preparePhone: suspend () -> AmapEntry?,
    startPhone: (AmapEntry, () -> Boolean) -> String,
): SplitAmapStart {
    suspend fun confirm(entry: SplitAmapStart): SplitAmapStart {
        if (!ownsLaunch()) return SplitAmapStart.RETIRED
        val confirmed = try {
            confirmTask()
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            false // A failed task lookup cannot authorize releasing the display or another launch.
        }
        return when {
            !ownsLaunch() -> SplitAmapStart.RETIRED
            confirmed -> entry
            else -> SplitAmapStart.UNCONFIRMED
        }
    }
    // A successful reply or a task already on this display survives retirement
    // of its requesting pane. Neither result authorizes publishing to that pane.
    if (ucar.startsWith("OK")) return SplitAmapStart.UCAR
    if (!ownsLaunch() || ucar.startsWith("SKIP")) return SplitAmapStart.RETIRED
    if (!amapStartRejected(ucar)) return confirm(SplitAmapStart.UCAR)
    val entry = preparePhone()
    if (entry == null) return SplitAmapStart.PHONE
    if (!ownsLaunch()) return SplitAmapStart.RETIRED
    val reply = startPhone(entry, ownsLaunch)
    return when {
        reply.startsWith("OK") -> SplitAmapStart.PHONE
        reply.startsWith("SKIP") -> SplitAmapStart.RETIRED
        amapStartRejected(reply) -> SplitAmapStart.REJECTED
        else -> confirm(SplitAmapStart.PHONE)
    }
}

/** Texture callbacks run on the UI thread. The map worker installs and retires outputs under its mutex. */
internal class MapCardTargets<T : Any>(
    private val instrument: InstrumentMapSource,
    private val onCardRetired: () -> Unit = {},
) {
    // The same TextureView may outlive a route, a temporary detach, or the whole video engine.
    // Keep callbacks already running confined to their original frame record.
    class Frames(val probe: MapPreview.CardFirstFrame? = null, private val fromNs: Long = 0L,
                 previousMs: Long = 0L) {
        @Volatile var lastAtMs = previousMs
            private set
        private var awaitingBuffer = fromNs > 0L

        // CodecSurfaceBridge stamps the EGL output with System.nanoTime(). Only read the
        // timestamp until the first fresh buffer. A direct ROM surface has no such contract.
        inline fun record(nowMs: Long, timestamp: () -> Long): Boolean {
            if (awaitingBuffer && timestamp() < fromNs) return false
            awaitingBuffer = false
            lastAtMs = nowMs
            return true
        }
    }

    class Target<T : Any>(val texture: T, val width: Int, val height: Int,
                          private val desktopSession: MapLaunchSession? = null) {
        fun current() = desktopSession == null || desktopSession === MapApps.launchSession
        fun belongsTo(session: MapLaunchSession) = desktopSession === session
        @Volatile var frames = Frames()
        val lastFrameAtMs get() = frames.lastAtMs
        val firstFrame get() = frames.probe
    }

    @Volatile var visible: Target<T>? = null
        private set
    @Volatile var routed: Target<T>? = null
        private set

    fun show(texture: T, width: Int, height: Int, resize: Boolean, desktopSession: MapLaunchSession? = null): Target<T>? {
        val current = visible
        if (width <= 0 || height <= 0 || resize && current?.texture !== texture) return null
        if (current != null && current.texture === texture && current.width == width && current.height == height) return null
        val next = Target(texture, width, height, desktopSession)
        if (!next.current()) return null
        instrument.cardVisibilityChanged {
            visible = next
            true
        }
        return next
    }

    fun hide(texture: T) {
        if (visible?.texture !== texture) return
        instrument.cardVisibilityChanged {
            visible = null
            true
        }
    }

    fun install(next: Target<T>): Boolean {
        if (visible !== next || !next.current()) return false
        // The old texture can be replaced without a detach, including during a
        // deferred lock-screen layout. Retire its observer before closing the bridge.
        if (routed != null && routed !== next) onCardRetired()
        routed = next
        return true
    }

    fun retire(texture: T): Boolean {
        if (routed?.texture !== texture) return false
        onCardRetired()
        routed = null
        return true
    }

    // During a split resize the old view can already be detached when the
    // shell admits the launch. Only the worker holding the route lock may
    // finish starting the task. Never use this check for pixels or input.
    fun ownsSplitLaunch(card: Target<T>, session: MapLaunchSession): Boolean =
        routed === card && card.belongsTo(session) && session === MapApps.launchSession &&
            visible?.belongsTo(session) != false

    fun outputVisibility(layout: MapPresentation): () -> Boolean {
        if (layout == MapPresentation.FULLSCREEN) return { true }
        val card = routed
        return { card != null && visible === card && routed === card && card.current() }
    }

    fun frameTarget(texture: T): Target<T>? =
        visible?.takeIf { it === routed && it.texture === texture && it.current() }

    fun readyForTouch(texture: T, width: Int, height: Int): Boolean {
        val current = frameTarget(texture) ?: return false
        return current.lastFrameAtMs > 0 &&
            current.width == width && current.height == height
    }
}

/** One immutable input binding per card surface handoff; a gesture never retargets mid-stream. */
internal class MapCardInputState {
    class Binding(val source: Any, val displayId: Int, val width: Int, val height: Int) {
        fun scaleFrom(viewWidth: Int, viewHeight: Int): Pair<Float, Float> {
            require(viewWidth > 0 && viewHeight > 0)
            return width.toFloat() / viewWidth to height.toFloat() / viewHeight
        }
    }

    @Volatile var current: Binding? = null
        private set

    fun bind(source: Any, displayId: Int, width: Int, height: Int) {
        require(displayId > 0 && width > 0 && height > 0)
        current = Binding(source, displayId, width, height)
    }

    fun acquire(source: Any): Binding? = current?.takeIf { it.source === source }
    fun accepts(binding: Binding): Boolean = current === binding
    fun accepts(binding: Binding, down: CarTouchPage.Stamp, currentPage: CarTouchPage.Stamp): Boolean =
        !down.map && down == currentPage && accepts(binding)

    fun clear() { current = null }

}

/** Only share a texture once the map task is confirmed on this output. */
internal class MapTaskAccess(val current: () -> Boolean) {
    val boundAtMillis = System.currentTimeMillis()
    @Volatile var confirmed = false
        private set

    fun confirm() {
        if (current()) confirmed = true
    }

    // Scoped to this attachment. A lost/replaced task invalidates its texture,
    // not the map display or the UID-filtered still-frame fallback.
    @Volatile var frameFloorNs = Long.MIN_VALUE
        private set
    private var lastTask: Int? = null
    private var lastQuery = Long.MIN_VALUE

    @Synchronized fun verifyTask(task: Int, startedNs: Long, finishedNs: Long): Boolean {
        if (!confirmed || !current() || startedNs <= lastQuery) return false
        lastQuery = startedNs
        val valid = task > 0 && finishedNs - startedNs in 0..120_000_000L
        if (!valid || lastTask != null && lastTask != task) frameFloorNs = finishedNs
        lastTask = if (valid) task else 0
        return valid
    }
}

/** Publishes the routed map display independently of card touch input. */
internal class InstrumentMapSource {
    class Binding(val displayId: Int, val width: Int, val height: Int, val presentation: MapPresentation,
                  val provider: MapProvider = MapProvider.AMAP, val access: MapTaskAccess? = null,
                  private val appLayout: MapPresentation = presentation, private val displayDpi: Int? = null) {
        val generation = nextGeneration.incrementAndGet()
        val baidu get() = access.takeIf { provider == MapProvider.BAIDU }
        val authorized get() = !provider.needsMapTaskCheck || access?.current?.invoke() == true
        val gpuAllowed get() = authorized && (!provider.needsMapTaskCheck || access?.confirmed == true)
        // Only the AMap layout has a measured left-hand maneuver panel.
        val hasGuidancePanel get() = provider.supportsAmapOutputs && appLayout == MapPresentation.FULLSCREEN
        // A desktop card may run the full phone UCar UI on a smaller surface.
        val phoneUCarDpi get() = displayDpi?.takeIf { provider == MapProvider.AMAP && hasGuidancePanel && it > 0 }
        fun renewed() = Binding(displayId, width, height, presentation, provider, access, appLayout, displayDpi)
    }

    private val lock = StampedLock()
    private var fullscreenOutput: Binding? = null
    private var available: Binding? = null
    private var pausedForLock = false
    @Volatile var current: Binding? = null
        private set

    private fun update(change: (Binding?) -> Binding?) {
        val stamp = lock.writeLock()
        try {
            available = change(available)
            current = available.takeUnless { pausedForLock }
        } finally { lock.unlockWrite(stamp) }
    }

    fun bind(displayId: Int, width: Int, height: Int, presentation: MapPresentation,
             nativeLayout: Boolean, provider: MapProvider? = MapProvider.AMAP,
             access: MapTaskAccess? = null, appLayout: MapPresentation = presentation, displayDpi: Int? = null,
             cardVisible: () -> Boolean) = update {
        val binding = if (displayId > 0 && width > 0 && height > 0 &&
            provider != null && provider.instrumentSource(nativeLayout) &&
            (presentation == MapPresentation.FULLSCREEN || cardVisible())
        ) Binding(displayId, width, height, presentation, provider, access, appLayout, displayDpi).takeIf { it.authorized } else null
        fullscreenOutput = binding?.takeIf { presentation == MapPresentation.FULLSCREEN }
        binding
    }

    // Serialize the visibility change with card publication and the first video write.
    fun cardVisibilityChanged(change: () -> Boolean) = update { binding ->
        if (change() && binding?.presentation == MapPresentation.CARD) null else binding
    }

    fun setFullscreenLayoutReady(ready: Boolean) = update { current ->
        val output = fullscreenOutput ?: return@update current
        if (ready) output.renewed() else null
    }

    fun clear() = update {
        fullscreenOutput = null
        null
    }

    /** The display and layout may survive a switch to a different native engine. */
    fun renewProjection() = update { binding ->
        // Task-checked maps have a fresh query per engine. Do not carry the old query
        // ticket across a reconnect, even while temporarily hidden for lock.
        if (binding?.provider?.needsMapTaskCheck == true) {
            fullscreenOutput = null
            null
        } else binding?.renewed()
    }

    fun setPausedForLock(paused: Boolean) = update { binding ->
        if (pausedForLock == paused) return@update binding
        pausedForLock = paused
        if (paused) binding else binding?.renewed()
    }

    fun tryAcquire(expected: Binding): Long {
        val stamp = lock.tryReadLock()
        if (stamp == 0L) return 0L
        var valid = false
        try {
            valid = current === expected && expected.authorized
            return if (valid) stamp else 0L
        } finally {
            if (!valid) lock.unlockRead(stamp)
        }
    }

    fun release(stamp: Long) = lock.unlockRead(stamp)

    private companion object {
        val nextGeneration = AtomicLong()
    }
}
