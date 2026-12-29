package io.github.hypercar.session

import android.content.Intent

internal enum class SilentLaunchAction {
    WAIT,
    CONSUME_ONLY,
    CONNECT,
}

/**
 * 无感模式（打开应用自动启动连接并跳过系统蓝牙可发现确认框）的启动判定策略。
 *
 * 设计约束：
 *  - 默认关闭，不影响首次蓝牙配对时车机搜索手机的系统确认流程；
 *  - 每次 `ACTION_MAIN` 启动只消费一次，避免屏幕旋转、权限页返回或手动断开后误重连；
 *  - 不依赖 `RESUMED` 门控：手机息屏锁屏状态下由系统「自动指令」拉起应用时，仍可触发后台会话建链；
 *  - 浏览器投屏、雅迪仪表投屏、已有活动会话或不在主页标签页时仅消费标记，不发起连接。
 */
internal object SilentLaunchPolicy {
    fun shouldArmOnCreate(
        hasSavedInstanceState: Boolean,
        intentAction: String?,
        silentLaunchEnabled: Boolean,
    ): Boolean = !hasSavedInstanceState && intentAction == Intent.ACTION_MAIN && silentLaunchEnabled

    fun shouldArmOnNewIntent(
        intentAction: String?,
        silentLaunchEnabled: Boolean,
    ): Boolean = intentAction == Intent.ACTION_MAIN && silentLaunchEnabled

    fun allowsSystemDiscoverabilityPrompt(silentLaunchEnabled: Boolean): Boolean = !silentLaunchEnabled

    fun evaluate(
        pending: Boolean,
        initialPermissionsDone: Boolean,
        showingBrowser: Boolean,
        showingYadea: Boolean,
        projectionBusy: Boolean,
        onHomeTab: Boolean,
        manualReady: Boolean,
        hasSelectedProfile: Boolean,
    ): SilentLaunchAction {
        if (!pending || !initialPermissionsDone) return SilentLaunchAction.WAIT
        if (showingBrowser || showingYadea || projectionBusy || !onHomeTab) {
            return SilentLaunchAction.CONSUME_ONLY
        }
        if (!manualReady) return SilentLaunchAction.WAIT
        return if (hasSelectedProfile) SilentLaunchAction.CONNECT else SilentLaunchAction.CONSUME_ONLY
    }
}
