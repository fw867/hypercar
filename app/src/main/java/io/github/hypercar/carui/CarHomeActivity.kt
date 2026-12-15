package io.github.hypercar.carui

import android.hardware.display.DisplayManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.WindowCompat
import io.github.hypercar.session.HyperCarRepo

/** Shell-launched home on receivers whose display has an independent group or lock policy. */
class CarHomeActivity : ComponentActivity() {
    private var home: CarHomeWindow? = null
    private var expectedDisplayId = -1
    private var displayListener: DisplayManager.DisplayListener? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = display?.displayId ?: 0
        // Reject a launch or task migration onto the phone's physical display.
        if (id <= 0 || id != CarUiCaster.currentDisplayId) {
            HyperCarRepo.log("CARUI: CarHomeActivity 不在本次投屏副屏 display=$id → 结束")
            finishAndRemoveTask()
            return
        }
        expectedDisplayId = id
        // 兜底：BACK 绝不能结束首页 Activity（正常由 Compose BackHandler 处理子页；若 Compose 尚未接管/被覆盖，
        // 默认会 finish Activity → CarHomeWindow.current=null → 投屏失去首页窗口、黑屏/重连环，2026-12-16 实测）。
        // OnBackPressedDispatcher 后注册者优先，因此这个先注册的回调只在没有 Compose BackHandler 时兜底。
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                HyperCarRepo.log("CARUI: 首页 BACK 兜底（忽略，不结束首页 Activity）")
            }
        })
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
        mounted.backDispatcher = { onBackPressedDispatcher.onBackPressed() }
        home = mounted
        setContentView(mounted.root)
        mounted.publish()
        HyperCarRepo.log("CARUI: CarHomeActivity onCreate display=$id mode=${display?.mode?.physicalWidth}x${display?.mode?.physicalHeight}")
    }

    private fun finishProjection() {
        setShowWhenLocked(false)
        finishAndRemoveTask()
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

    override fun onStop() {
        super.onStop()
        HyperCarRepo.log("CARUI: CarHomeActivity onStop display=${display?.displayId} finishing=$isFinishing changing=$isChangingConfigurations")
    }

    override fun onDestroy() {
        val destroyedDisplay = expectedDisplayId
        home?.close()
        home = null
        displayListener?.let { listener ->
            runCatching { getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(listener) }
        }
        displayListener = null
        HyperCarRepo.log(
            "CARUI: CarHomeActivity onDestroy display=${display?.displayId} expected=$destroyedDisplay " +
                "finishing=$isFinishing changing=$isChangingConfigurations currentDisplay=${CarUiCaster.currentDisplayId}",
        )
        // 投屏仍在跑而首页 Activity 被销毁（系统回收/异常 finish）：通知 CarUiCaster 恢复首页窗口，避免无帧。
        if (destroyedDisplay > 0 && !isChangingConfigurations) {
            CarUiCaster.onHomeActivityDestroyed(destroyedDisplay, isFinishing)
        }
        super.onDestroy()
    }
}
