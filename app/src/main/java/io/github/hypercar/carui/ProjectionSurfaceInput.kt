package io.github.hypercar.carui

import android.view.MotionEvent

/** TextureView lifecycle and input callbacks are ordered on the main thread. */
internal class ProjectionSurfaceInput<T : Any>(
    private val active: () -> Boolean = { true },
    private val send: (displayId: Int, frame: CarTouchFrame, downTime: Long) -> Boolean,
) {
    @Volatile var desired: T? = null
        private set
    private var gesture: T? = null
    private var displayId = -1
    private var downAt = 0L
    private var cancelFrame: CarTouchFrame? = null

    fun replace(request: T?): Boolean {
        if (request != null && !active()) return false
        if (desired == request) return false
        cancel()
        desired = request
        return true
    }

    fun touch(request: T, id: Int, frame: CarTouchFrame, downTime: Long): Boolean {
        if (desired !== request || !active()) return false
        if (frame.masked == MotionEvent.ACTION_DOWN) {
            cancel()
            gesture = request
            displayId = id
            downAt = downTime
        } else if (gesture !== request || displayId != id || downAt != downTime) return false
        if (!send(id, frame, downTime)) {
            if (frame.masked == MotionEvent.ACTION_CANCEL) {
                gesture = null
                cancelFrame = null
            } else {
                cancel()
            }
            return false
        }
        cancelFrame = frame.cancelAfter()
        if (cancelFrame == null) gesture = null
        return true
    }

    fun cancel() {
        if (gesture == null) return
        gesture = null
        cancelFrame?.let { send(displayId, it, downAt) }
        cancelFrame = null
    }
}

/** Only the most recently mounted view can submit surface callbacks on the main thread. */
internal class ProjectionViewBindings<T : Any>(private val onDetach: (T) -> Unit) {
    private var current: Binding? = null

    fun bind(): Binding {
        current?.release()
        return Binding().also { current = it }
    }

    inner class Binding {
        private var attached: T? = null

        fun attach(texture: T): Boolean {
            if (current !== this) return false
            if (attached !== texture) {
                attached?.let(onDetach)
                attached = texture
            }
            return true
        }

        fun owns(texture: T): Boolean = current === this && attached === texture

        fun detach(texture: T) {
            if (!owns(texture)) return
            attached = null
            onDetach(texture)
        }

        fun release() {
            if (current !== this) return
            current = null
            val retired = attached
            attached = null
            retired?.let(onDetach)
        }
    }
}

/** Keeps the virtual display active between the destruction and creation of the two views. */
internal class ProjectionSurfaceHandoff<T : Any>(private val release: (T) -> Unit) {
    // A→B→C can retire B while the binder is still switching A to B.
    // Only the attached and the in-flight producer can be prepared by the owner.
    private val pending = java.util.IdentityHashMap<T, Boolean>()

    @Synchronized fun prepare(texture: T) {
        if (!pending.containsKey(texture)) pending[texture] = false
    }

    @Synchronized fun isPending(texture: T): Boolean = pending.containsKey(texture)

    @Synchronized fun retainOnDestroy(texture: T): Boolean {
        if (!isPending(texture)) return false
        pending[texture] = true
        return true
    }

    @Synchronized fun finish(keep: T? = null) {
        val entries = pending.entries.iterator()
        while (entries.hasNext()) {
            val entry = entries.next()
            val texture = entry.key
            if (texture === keep) continue
            val retained = entry.value
            entries.remove()
            if (retained) release(texture)
        }
    }
}
