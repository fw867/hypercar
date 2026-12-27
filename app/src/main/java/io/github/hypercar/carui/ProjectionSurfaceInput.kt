package io.github.hypercar.carui

import android.view.MotionEvent

/** Coalesce only rapid reversals. A first open and the first pane change stay immediate. */
internal class ProjectionPaneChanges {
    private var card: Boolean? = null
    private var lastChange: Long? = null

    fun settleMillis(inCard: Boolean, now: Long): Long {
        val previous = card
        card = inCard
        if (previous == null) return 0
        val recent = lastChange
        if (previous != inCard) lastChange = now
        return if (recent != null && now - recent in 0L..650L) 520L else 0L
    }
}

/** TextureView lifecycle and input callbacks are ordered on the main thread. */
internal class ProjectionSurfaceInput<T : Any>(
    private val active: () -> Boolean = { true },
    private val send: (displayId: Int, frame: CarTouchFrame, downTime: Long) -> Boolean,
) {
    @Volatile var desired: T? = null
        private set
    @Volatile private var revision = 0L
    private var gesture: T? = null
    private var displayId = -1
    private var downAt = 0L
    private var cancelFrame: CarTouchFrame? = null

    fun replace(request: T?): Boolean {
        if (request != null && !active()) return false
        if (desired == request) return false
        cancel()
        revision++
        desired = request
        return true
    }

    fun hide(): Long {
        replace(null)
        return revision
    }

    fun stillHidden(at: Long) = desired == null && revision == at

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
    private class Hold(var expected: Boolean = false, var retained: Boolean = false)
    private val pending = java.util.IdentityHashMap<T, Hold>()
    private var updating: T? = null
    private var producer: T? = null

    @Synchronized fun beginUpdate(texture: T) {
        updating = texture
    }

    @Synchronized fun endUpdate(texture: T) {
        if (updating !== texture) return
        updating = null
        // A stale request can exit before publishing an error or detaching the display.
        // Only finish(keep) transfers ownership, including during a launch handoff.
        if (producer != null && producer !== texture && pending.remove(texture)?.retained == true) release(texture)
    }

    @Synchronized fun prepareIfUpdating(texture: T) {
        if (updating === texture) prepare(texture)
    }

    @Synchronized fun prepare(texture: T) {
        pending.getOrPut(texture) { Hold() }.expected = true
    }

    // Keep a retired TextureView alive until the outstanding binder call and
    // detach finish. This alone does not imply another pane is being mounted.
    @Synchronized fun holdForHide(texture: T): Boolean = pending.getOrPut(texture) { Hold() }.expected

    @Synchronized fun canObserve(texture: T, replacement: T?): Boolean =
        texture === replacement || pending[texture]?.let { it.expected || replacement != null } == true

    @Synchronized fun isPending(texture: T): Boolean = pending.containsKey(texture)

    @Synchronized fun retainOnDestroy(texture: T): Boolean {
        val hold = pending[texture] ?: return false
        hold.retained = true
        return true
    }

    @Synchronized fun finish(keep: T? = null) {
        producer = keep
        val entries = pending.entries.iterator()
        while (entries.hasNext()) {
            val entry = entries.next()
            val texture = entry.key
            if (texture === keep) continue
            val retained = entry.value.retained
            entries.remove()
            if (retained) release(texture)
        }
    }
}
