package io.github.hypercar.carui

import android.content.Context
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.view.FocusFinder
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.Window
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.ui.theme.HyperCarTheme

/** The same home content and input handling for an Activity or an app-owned Presentation. */
internal class CarHomeWindow(val context: Context, private val window: Window, val displayId: Int) {
    private var downTime = 0L
    private var touchLogs = 0
    var dispatchHeading = 0
        private set

    private val focusAnchor = View(context).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        isFocusable = false
    }
    private val content = ComposeView(context).apply {
        setContent {
            HyperCarTheme {
                Box(Modifier.fillMaxSize()) {
                    CarHomeScreen()
                    CarSpeechPanel(Modifier.align(Alignment.TopCenter).fillMaxWidth(0.8f).padding(top = 16.dp))
                    CarHomeCallPopup(this@CarHomeWindow, Modifier.fillMaxSize())
                }
            }
        }
    }
    val root: FrameLayout = object : FrameLayout(context) {
        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            val previous = dispatchHeading
            dispatchHeading = focusHeading(event)
            return try { super.dispatchKeyEvent(event) } finally { dispatchHeading = previous }
        }
    }.apply {
        addView(content, FrameLayout.LayoutParams(-1, -1))
        addView(focusAnchor, FrameLayout.LayoutParams(1, 1))
    }

    fun publish() { current = this }

    fun close() {
        if (current === this) current = null
        downTime = 0L
        content.disposeComposition()
    }

    fun ownsCallPopup() = current === this && displayId == CarUiCaster.currentDisplayId && root.isAttachedToWindow &&
        !MapController.mapActive && CarReceiverUi.state.value.screenOwned != false

    fun transferFocus(host: View, request: ReceiverFocus): Boolean {
        if (host.width <= 0 || host.height <= 0 || !host.isAttachedToWindow) return false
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
                window.decorView.dispatchTouchEvent(event)
                window.decorView.postInvalidateOnAnimation()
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
        val previous = dispatchHeading
        dispatchHeading = heading
        try {
            val handled = window.superDispatchKeyEvent(down)
            window.superDispatchKeyEvent(up)
            if (!handled) ReceiverFocus.directionForHeading(heading)?.let { direction ->
                FocusFinder.getInstance().findNextFocus(root, root.findFocus(), direction)?.requestFocus(direction)
            }
        } finally { dispatchHeading = previous }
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
        @Volatile var current: CarHomeWindow? = null
            private set

        fun dispatchYadeaTouch(action: Int, x: Int, y: Int): Boolean {
            val home = current?.takeIf { it.displayId == CarUiCaster.currentDisplayId } ?: return false
            val frame = CarTouchFrame.fromNative(action, intArrayOf(0, x, y)) ?: return false
            fun dispatch() {
                if (current === home && home.displayId == CarUiCaster.currentDisplayId && home.root.isAttachedToWindow) {
                    home.dispatchCarTouch(frame)
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) dispatch() else home.root.post(::dispatch)
            return true
        }
    }
}
