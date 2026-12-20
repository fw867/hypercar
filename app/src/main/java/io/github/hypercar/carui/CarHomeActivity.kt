package io.github.hypercar.carui

import android.hardware.display.DisplayManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.spike.SpikeDisplay

/** Shell-launched home on receivers whose display has an independent group or lock policy. */
class CarHomeActivity : ComponentActivity() {
    private var home: CarHomeWindow? = null
    private var expectedDisplayId = -1
    private var displayListener: DisplayManager.DisplayListener? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = display?.displayId ?: 0
        val recovery = if (intent.hasExtra(SpikeDisplay.HOME_RECOVERY)) {
            val serial = intent.getLongExtra(SpikeDisplay.HOME_RECOVERY, 0)
            CarUiCaster.homeRelaunches.claim(serial, id) ?: run {
                // A retired command must not remove another instance's task.
                finish()
                return
            }
        } else null
        // Reject a launch or task migration onto the phone's physical display.
        if (id <= 0 || id != CarUiCaster.currentDisplayId) {
            HyperCarRepo.log("CARUI: CarHomeActivity 不在本次投屏副屏 display=$id → 结束")
            if (recovery == null) finishAndRemoveTask() else finish()
            return
        }
        expectedDisplayId = id
        setShowWhenLocked(true)
        getSystemService(DisplayManager::class.java)?.let { manager ->
            val listener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) = Unit
                override fun onDisplayChanged(displayId: Int) = Unit
                override fun onDisplayRemoved(displayId: Int) {
                    if (displayId == expectedDisplayId) {
                        HyperCarRepo.log("CARUI: 虚显 $displayId 已移除 → 结束车机界面")
                        runOnUiThread { finishProjection() }
                    }
                }
            }
            manager.registerDisplayListener(listener, null)
            displayListener = listener
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val mounted = CarHomeWindow(this, window, id)
        home = mounted
        setContentView(mounted.root)
        if (recovery == null) {
            mounted.publish()
        } else {
            if (isFinishing || !CarUiCaster.homeRelaunches.publish(
                    recovery, display?.displayId ?: 0, mounted, CarHomeWindow::publish)) {
                setShowWhenLocked(false)
                finish()
                return
            }
            intent.removeExtra(SpikeDisplay.HOME_RECOVERY)
        }
        HyperCarRepo.log("CARUI: CarHomeActivity onCreate display=$id mode=${display?.mode?.physicalWidth}x${display?.mode?.physicalHeight}")
    }

    private fun finishProjection() {
        setShowWhenLocked(false)
        if (home != null && CarHomeWindow.current === home) finishAndRemoveTask() else finish()
    }

    private fun checkProjectionDisplay() {
        if (!isFinishing && (display?.displayId != expectedDisplayId || expectedDisplayId != CarUiCaster.currentDisplayId)) {
            finishProjection()
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        checkProjectionDisplay()
    }

    override fun onResume() {
        super.onResume()
        checkProjectionDisplay()
        if (isFinishing) return
        HyperCarRepo.log("CARUI: onResume display=${display?.displayId}")
        MusicBridge.refresh()
    }

    override fun onDestroy() {
        home?.close()
        home = null
        displayListener?.let { listener ->
            runCatching { getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(listener) }
        }
        displayListener = null
        HyperCarRepo.log("CARUI: CarHomeActivity onDestroy display=${display?.displayId}")
        super.onDestroy()
    }
}
