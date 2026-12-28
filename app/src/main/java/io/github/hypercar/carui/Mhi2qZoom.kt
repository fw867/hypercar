package io.github.hypercar.carui

import android.os.SystemClock
import android.view.MotionEvent
import io.github.hypercar.spike.IMapCardTouchAdmission
import io.github.hypercar.spike.SpikeShell

internal class WheelZoom(val map: InstrumentMapSource.Binding, val page: CarTouchPage.Stamp,
                         private val request: Any, val direction: Int, val at: Long,
                         private val attempt: Long, val token: Long) {
    fun matches(activeAttempt: Long, binding: InstrumentMapSource.Binding?, stableRequest: Any?): Boolean =
        attempt != 0L && attempt == activeAttempt && map.displayId > 0 && map.provider.supportsAmapOutputs && map === binding &&
            request === stableRequest && page.map == (map.presentation == MapPresentation.FULLSCREEN)
}

/** One bounded pinch on the existing AMap virtual display, never on display 0. */
internal object Mhi2qZoom {
    private const val SECOND = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT

    fun frames(width: Int, height: Int, direction: Int): List<CarTouchFrame> {
        if (width < 160 || height < 120 || direction !in 0..1) return emptyList()
        val y = height / 2
        val center = width / 2
        val outer = minOf(width / 4, height / 3)
        val inner = outer / 2
        fun radius(i: Int) = inner + (outer - inner) * (if (direction == 0) i else 5 - i) / 5
        fun point(r: Int) = intArrayOf(0, center - r, y)
        fun pair(r: Int) = point(r) + intArrayOf(1, center + r, y)
        fun frame(action: Int, points: IntArray) = checkNotNull(CarTouchFrame.fromNative(action, points))
        return buildList {
            add(frame(MotionEvent.ACTION_DOWN, point(radius(0))))
            add(frame(MotionEvent.ACTION_POINTER_DOWN or SECOND, pair(radius(0))))
            for (step in 1..5) add(frame(MotionEvent.ACTION_MOVE, pair(radius(step))))
            add(frame(MotionEvent.ACTION_POINTER_UP or SECOND, pair(radius(5))))
            add(frame(MotionEvent.ACTION_UP, point(radius(5))))
        }
    }

    // Called on the corresponding serial touch worker. A retired admission can
    // cancel only its own stream in ShellMapTouchState.
    fun run(binding: InstrumentMapSource.Binding, direction: Int, valid: () -> Boolean): Boolean {
        if (binding.displayId <= 0 || !valid()) return false
        val owner = MapPreview.currentProjectionOutput()?.display?.takeIf { it.id == binding.displayId }?.owner ?: return false
        val frames = frames(binding.width, binding.height, direction)
        if (frames.isEmpty()) return false
        val admission = object : IMapCardTouchAdmission.Stub() {
            override fun isCurrent() = valid()
        }
        val start = SystemClock.uptimeMillis()
        fun send(frame: CarTouchFrame): Boolean {
            val event = frame.obtain(start, SystemClock.uptimeMillis())
            return try { SpikeShell.touchMapCard(binding.displayId, event, admission, owner) == "OK" }
            finally { event.recycle() }
        }
        var cancel: CarTouchFrame? = null
        try {
            for (frame in frames) {
                if (frame.masked == MotionEvent.ACTION_MOVE) SystemClock.sleep(12)
                if (!valid() || SystemClock.uptimeMillis() - start > 350 || !send(frame)) return false
                cancel = frame.cancelAfter()
            }
            return true
        } finally {
            cancel?.let { send(it) }
        }
    }
}
