package io.github.hypercar.session

import android.content.Context
import android.os.PowerManager

internal class CarPlayScreenWake(
    private val interactive: () -> Boolean,
    private val requestWake: () -> Unit,
    private val onFailure: (Exception) -> Unit = {},
) {
    private var lastOwner = 0L

    // EngineCallbackGate serializes accepted callbacks and assigns increasing owners.
    // Consume even a skipped wake: later screen grants must not wake a sleeping phone.
    fun onConnected(owner: Long, enabled: Boolean) {
        if (owner <= lastOwner) return
        lastOwner = owner
        if (!enabled) return
        try {
            if (!interactive()) requestWake()
        } catch (e: RuntimeException) {
            onFailure(e)
        }
    }

    companion object {
        @Suppress("DEPRECATION") // Background connection: no Activity to call setTurnScreenOn on.
        fun forPhone(context: () -> Context?, log: (String) -> Unit): CarPlayScreenWake {
            val power by lazy { checkNotNull(context()?.getSystemService(PowerManager::class.java)) }
            return CarPlayScreenWake(
                interactive = { power.isInteractive },
                requestWake = {
                    // A bounded pulse only. Leave keyguard and the system sleep timeout alone.
                    power.newWakeLock(
                        PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                        "HyperCar:CarPlayConnect",
                    ).acquire(1_000L)
                    log("SCREEN-WAKE: 已请求点亮手机屏幕")
                },
                onFailure = { log("SCREEN-WAKE: 请求失败（${it.javaClass.simpleName}）") },
            )
        }
    }
}
