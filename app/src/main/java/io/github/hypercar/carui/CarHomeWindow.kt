package io.github.hypercar.carui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import android.view.FocusFinder
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.Window
import android.widget.FrameLayout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import io.github.hypercar.session.HyperCarRepo

internal val LocalDockFocusVisible = compositionLocalOf { false }
internal val LocalMediaHome = compositionLocalOf<CarHomeWindow?> { null }

/** The same home content and input handling for an Activity or an app-owned Presentation. */
internal class CarHomeWindow(val context: Context, private val window: Window?, val displayId: Int) {
    val projectionGeneration = CarUiCaster.projectionGeneration
    private var downTime = 0L
    private var touchLogs = 0
    private var showDockFocus by mutableStateOf(false)
    private val hideDockFocus = Runnable { showDockFocus = false }
    var dispatchHeading = 0
        private set

    private val focusAnchor = View(context).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        isFocusable = false
    }
    private var pulseLight = false
    @Volatile var lastPulseDrawMs = 0L
        private set
    private val pulsePixel = object : View(context) {
        private val paint = Paint()

        override fun onDraw(canvas: Canvas) {
            // A changed pixel submits a buffer even when the Compose content is static.
            paint.color = if (pulseLight) 0x01FFFFFF else 0x01000000
            canvas.drawRect(0f, 0f, 1f, 1f, paint)
            lastPulseDrawMs = SystemClock.uptimeMillis()
        }
    }.apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
    private val heartbeat = object : Runnable {
        override fun run() {
            if (current !== this@CarHomeWindow || !root.isAttachedToWindow || MapController.mapActive) return
            refreshFrame()
            root.postDelayed(this, IDLE_FRAME_INTERVAL_MS)
        }
    }
    private val content = ComposeView(context).apply {
        if (displayId == DirectCarHome.OUTPUT_ID) {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        }
        setContent {
            ProvideCarStringResources {
                CompositionLocalProvider(LocalDockFocusVisible provides showDockFocus,
                    LocalMediaHome provides this@CarHomeWindow) {
                    CarHomeScreen {
                        CarSpeechPanel(Modifier.align(Alignment.TopCenter).fillMaxWidth(0.54f).padding(top = 16.dp))
                        CarHomeCallPopup(this@CarHomeWindow, Modifier.fillMaxSize())
                    }
                }
            }
        }
    }
    val root: FrameLayout = object : FrameLayout(context) {
        // Android may consume the first navigation key when leaving touch mode,
        // before dispatchKeyEvent can see it.
        private val modeListener = ViewTreeObserver.OnTouchModeChangeListener { touch ->
            if (current === this@CarHomeWindow) setDockFocusHint(!touch)
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            viewTreeObserver.addOnTouchModeChangeListener(modeListener)
        }

        override fun onDetachedFromWindow() {
            viewTreeObserver.removeOnTouchModeChangeListener(modeListener)
            setDockFocusHint(false)
            super.onDetachedFromWindow()
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            // Receiver touches can bypass Android's input-mode change. Hide only the
            // indication, leaving focus ownership and rotary traversal untouched.
            if (event.actionMasked == MotionEvent.ACTION_DOWN) setDockFocusHint(false)
            return super.dispatchTouchEvent(event)
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            val previous = dispatchHeading
            dispatchHeading = focusHeading(event)
            if (dispatchHeading != 0) setDockFocusHint(true)
            return try { super.dispatchKeyEvent(event) } finally { dispatchHeading = previous }
        }
    }.apply {
        addView(content, FrameLayout.LayoutParams(-1, -1))
        addView(focusAnchor, FrameLayout.LayoutParams(1, 1))
        addView(pulsePixel, FrameLayout.LayoutParams(1, 1))
    }

    // Input and expiry run on the window thread. One timeout per home window,
    // restarted by every rotary step even if the focused button hasn't changed.
    private fun setDockFocusHint(visible: Boolean) {
        root.removeCallbacks(hideDockFocus)
        showDockFocus = visible
        if (visible) root.postDelayed(hideDockFocus, DOCK_FOCUS_TIMEOUT_MS)
    }

    fun publish() {
        current = this
        updateHeartbeat()
    }

    fun updateHeartbeat() {
        root.post {
            root.removeCallbacks(heartbeat)
            heartbeat.run()
        }
    }

    fun refreshFrame() {
        if (current !== this || !root.isAttachedToWindow || MapController.mapActive) return
        pulseLight = !pulseLight
        pulsePixel.postInvalidateOnAnimation()
    }

    fun close() {
        if (current === this) current = null
        root.removeCallbacks(heartbeat)
        setDockFocusHint(false)
        downTime = 0L
        content.disposeComposition()
    }

    fun hosts(view: View) = current === this && displayId == CarUiCaster.currentDisplayId &&
        view.isAttachedToWindow && view.rootView === root.rootView

    fun ownsCallPopup() = current === this && displayId == CarUiCaster.currentDisplayId && root.isAttachedToWindow &&
        !MapController.mapActive && CarReceiverUi.state.value.screenOwned != false

    fun transferFocus(host: View, request: ReceiverFocus): Boolean {
        if (host.width <= 0 || host.height <= 0 || !host.isAttachedToWindow) return false
        setDockFocusHint(true)
        val box = request.onCanvas(host.width, host.height)
        // Start the Compose focus search at the receiver's rectangle even if Compose already has focus.
        focusAnchor.isFocusableInTouchMode = true
        return try {
            focusAnchor.requestFocus() && host.requestFocus(request.direction, Rect(box.x, box.y, box.right, box.bottom))
        } finally {
            focusAnchor.isFocusableInTouchMode = false
            focusAnchor.isFocusable = false
        }
    }

    fun dispatchCarTouch(frame: CarTouchFrame) {
        if (!root.isAttachedToWindow) return
        val now = SystemClock.uptimeMillis()
        if (frame.masked == MotionEvent.ACTION_DOWN) downTime = now
        if (downTime == 0L) return
        val event = frame.obtain(downTime, now)
        if (touchLogs++ < 12) HyperCarRepo.log("CARUI: dispatch(${frame.action} ${frame.x},${frame.y}) display=$displayId")
        try {
            runCatching {
                val decor = window?.decorView ?: root
                decor.dispatchTouchEvent(event)
                decor.postInvalidateOnAnimation()
                if (frame.masked == MotionEvent.ACTION_DOWN || frame.masked == MotionEvent.ACTION_UP) refreshFrame()
            }
        } finally {
            event.recycle()
            if (frame.masked == MotionEvent.ACTION_UP || frame.masked == MotionEvent.ACTION_CANCEL) downTime = 0L
        }
    }

    fun dispatchConsoleKey(key: CarConsoleKey) {
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, key.keyCode, 0, key.metaState)
        val up = KeyEvent.changeAction(down, KeyEvent.ACTION_UP)
        val heading = focusHeading(down)
        if (heading != 0) setDockFocusHint(true)
        val previous = dispatchHeading
        dispatchHeading = heading
        try {
            val handled = window?.superDispatchKeyEvent(down) ?: root.dispatchKeyEvent(down)
            window?.superDispatchKeyEvent(up) ?: root.dispatchKeyEvent(up)
            if (!handled) ReceiverFocus.directionForHeading(heading)?.let { direction ->
                FocusFinder.getInstance().findNextFocus(root, root.findFocus(), direction)?.requestFocus(direction)
            }
        } finally { dispatchHeading = previous }
        refreshFrame()
    }

    private fun focusHeading(event: KeyEvent): Int =
        if (event.action == KeyEvent.ACTION_DOWN) when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> 1
            KeyEvent.KEYCODE_DPAD_DOWN -> 2
            KeyEvent.KEYCODE_DPAD_LEFT -> 4
            KeyEvent.KEYCODE_DPAD_RIGHT -> 8
            KeyEvent.KEYCODE_TAB -> if (event.isShiftPressed) 32 else 16
            else -> 0
        } else 0

    companion object {
        private const val DOCK_FOCUS_TIMEOUT_MS = 5_000L
        private const val IDLE_FRAME_INTERVAL_MS = 500L
        @Volatile var current: CarHomeWindow? = null
            private set

    }
}
