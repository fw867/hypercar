package io.github.hypercar.carui

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.StampedLock

/** Texture callbacks run on the UI thread. The map worker installs and retires outputs under its mutex. */
internal class MapCardTargets<T : Any>(private val instrument: InstrumentMapSource) {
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

    class Target<T : Any>(val texture: T, val width: Int, val height: Int) {
        @Volatile var frames = Frames()
        val lastFrameAtMs get() = frames.lastAtMs
        val firstFrame get() = frames.probe
    }

    @Volatile var visible: Target<T>? = null
        private set
    @Volatile var routed: Target<T>? = null
        private set

    fun show(texture: T, width: Int, height: Int, resize: Boolean): Target<T>? {
        val current = visible
        if (width <= 0 || height <= 0 || resize && current?.texture !== texture) return null
        if (current != null && current.texture === texture && current.width == width && current.height == height) return null
        val next = Target(texture, width, height)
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
        if (visible !== next) return false
        routed = next
        return true
    }

    fun retire(texture: T): Boolean {
        if (routed?.texture !== texture) return false
        routed = null
        return true
    }

    fun frameTarget(texture: T): Target<T>? =
        visible?.takeIf { it === routed && it.texture === texture }

    fun readyForTouch(texture: T, width: Int, height: Int): Boolean {
        val current = frameTarget(texture) ?: return false
        return current.lastFrameAtMs > 0 &&
            current.width == width && current.height == height
    }
}

/** One immutable input binding per card surface handoff; a gesture never retargets mid-stream. */
internal class MapCardInputState {
    class Binding(val source: Any, val displayId: Int, val width: Int, val height: Int,
                  val autoControls: AutoCardHitTest? = null) {
        fun scaleFrom(viewWidth: Int, viewHeight: Int): Pair<Float, Float> {
            require(viewWidth > 0 && viewHeight > 0)
            return width.toFloat() / viewWidth to height.toFloat() / viewHeight
        }
    }

    @Volatile var current: Binding? = null
        private set

    fun bind(source: Any, displayId: Int, width: Int, height: Int, autoDpi: Int? = null) {
        require(displayId > 0 && width > 0 && height > 0)
        val controls = autoDpi?.takeIf { it > 0 }?.let { AutoCardHitTest(width, height, it) }
        current = Binding(source, displayId, width, height, controls)
    }

    fun acquire(source: Any): Binding? = current?.takeIf { it.source === source }
    fun accepts(binding: Binding): Boolean = current === binding
    fun accepts(binding: Binding, down: CarTouchPage.Stamp, currentPage: CarTouchPage.Stamp): Boolean =
        !down.map && down == currentPage && accepts(binding)

    fun clear() { current = null }

}

/** Publishes the routed AMap display independently of card touch input. */
internal class InstrumentMapSource {
    class Binding(val displayId: Int, val width: Int, val height: Int, val presentation: MapPresentation) {
        val generation = nextGeneration.incrementAndGet()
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
             nativeAmap: Boolean, cardVisible: () -> Boolean) = update {
        val binding = if (displayId > 0 && width > 0 && height > 0 && nativeAmap &&
            (presentation == MapPresentation.FULLSCREEN || cardVisible())
        ) Binding(displayId, width, height, presentation) else null
        fullscreenOutput = binding?.takeIf { presentation == MapPresentation.FULLSCREEN }
        binding
    }

    // Serialize the visibility change with card publication and the first video write.
    fun cardVisibilityChanged(change: () -> Boolean) = update { binding ->
        if (change() && binding?.presentation == MapPresentation.CARD) null else binding
    }

    fun setFullscreenLayoutReady(ready: Boolean) = update { current ->
        val output = fullscreenOutput ?: return@update current
        if (ready) Binding(output.displayId, output.width, output.height, MapPresentation.FULLSCREEN) else null
    }

    fun clear() = update {
        fullscreenOutput = null
        null
    }

    /** The display and layout may survive a switch to a different native engine. */
    fun renewProjection() = update { binding ->
        binding?.let { Binding(it.displayId, it.width, it.height, it.presentation) }
    }

    fun setPausedForLock(paused: Boolean) = update { binding ->
        if (pausedForLock == paused) return@update binding
        pausedForLock = paused
        if (paused) binding else binding?.let { Binding(it.displayId, it.width, it.height, it.presentation) }
    }

    fun tryAcquire(expected: Binding): Long {
        val stamp = lock.tryReadLock()
        if (stamp == 0L || current === expected) return stamp
        lock.unlockRead(stamp)
        return 0L
    }

    fun release(stamp: Long) = lock.unlockRead(stamp)

    private companion object {
        val nextGeneration = AtomicLong()
    }
}

/** Once a finger has dragged or a second pointer joined, lifting cannot become a card click. */
internal class MapCardTap(private val slop: Int, private val longPressMs: Int) {
    private var x = 0f
    private var y = 0f
    private var eligible = false

    fun down(x: Float, y: Float) {
        this.x = x
        this.y = y
        eligible = true
    }

    fun observe(x: Float, y: Float, pointers: Int) {
        val dx = x - this.x
        val dy = y - this.y
        if (pointers != 1 || dx * dx + dy * dy > slop.toFloat() * slop) eligible = false
    }

    fun isTap(durationMs: Long) = eligible && durationMs in 0 until longPressMs.toLong()
}
