package io.github.hypercar.session

import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import io.github.hypercar.perm.AppPermissions
import io.github.hypercar.perm.PermGroup
import io.github.hypercar.settings.SettingsStore
import io.github.hypercar.shizuku.ShizukuTools

object StartupRequirements {
    const val CARWITH_PACKAGE = "com.miui.carlink"
    internal val SYSTEM_CARLIFE_PACKAGES = listOf("com.samsung.android.carlink",
        "com.samsung.android.smartcarlink", "com.baidu.carlife.samsung", HonorCarLifeShortcut.ENGINE,
        HonorCarLifeShortcut.BAIDU, JoviCarLifeShortcut.ENGINE_PACKAGE)

    // Capture discovery is independent of which package provides the settings shortcut.
    internal val SYSTEM_MAP_PACKAGES = SYSTEM_CARLIFE_PACKAGES + "com.baidu.carlife.xiaomi"

    @Suppress("DEPRECATION")
    internal fun systemMapPackage(context: Context): String? = SYSTEM_MAP_PACKAGES.singleOrNull {
        runCatching { context.packageManager.getApplicationInfo(it, 0).enabled }.getOrDefault(false)
    }

    @Suppress("DEPRECATION")
    fun systemCarLifePackage(context: Context): String? = SYSTEM_CARLIFE_PACKAGES.firstOrNull {
        runCatching { context.packageManager.getApplicationInfo(it,0).enabled }.getOrDefault(false)
    }

    /** Explicit user action only: never call from the source dialer/reconnect callback. */
    fun openSystemCarLife(context: Context): Boolean {
        val pkg=systemCarLifePackage(context) ?: return false
        if (pkg == JoviCarLifeShortcut.ENGINE_PACKAGE) return false
        if (pkg == samsungCarLifePage.packageName) {
            val opened=runCatching {
                context.startActivity(android.content.Intent().setClassName(pkg,
                    requireNotNull(samsungCarLifePage.activityName))
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            }.getOrDefault(false)
            HyperCarRepo.log("SYSTEM-CARLIFE: user_entry=samsung_wireless submitted=$opened")
            if (opened) return true
        }
        val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        val submitted = runCatching { context.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
        if (CarLifeSourcePolicy.samsungAudioDiagnostics("system_carlife", android.os.Build.MANUFACTURER)) {
            HyperCarRepo.log("SYSTEM-CARLIFE: user_entry=launcher submitted=$submitted")
        }
        return submitted
    }

    internal fun launcher(context: Context, pkg: String) = runCatching {
        context.packageManager.getLaunchIntentForPackage(pkg)?.takeIf { it.component?.packageName == pkg }
    }.getOrNull()

    internal fun openLauncher(context: Context, pkg: String): Boolean {
        val intent = launcher(context, pkg) ?: return false
        return runCatching { context.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
    }

    internal fun carWithSourceProvider(context: Context): CarWithSourceProvider? =
        CarWithSourceProvider.entries.firstOrNull { canLaunchCarWith(context, it) }

    @Suppress("DEPRECATION")
    internal fun canLaunchCarWith(context: Context, provider: CarWithSourceProvider): Boolean = runCatching {
        val component = ComponentName(provider.packageName, provider.activityName)
        val info = context.packageManager.getActivityInfo(component, 0)
        val permission = info.permission
        info.applicationInfo.enabled && info.enabled && info.exported &&
            (permission.isNullOrEmpty() || context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED)
    }.getOrDefault(false)

    internal fun bluetoothEnabled(context: Context): Boolean = runCatching {
        context.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true
    }.getOrDefault(false)

    fun read(context: Context): StartupReadiness = StartupReadiness(
        source = SettingsStore.carSource.takeIf { SettingsStore.carSourceSelected },
        missingPermissions = AppPermissions.missingRequired(context).map {
            when (it) {
                PermGroup.Nearby -> "授予附近设备权限（蓝牙与 Wi-Fi）"
                PermGroup.Location -> "授予定位权限"
                PermGroup.Notification -> "允许通知权限"
                PermGroup.Microphone -> "授予麦克风权限"
                PermGroup.PhoneState -> "授予电话状态权限"
            }
        },
        bluetoothEnabled = bluetoothEnabled(context),
        wifiEnabled = runCatching {
            context.applicationContext.getSystemService(WifiManager::class.java)?.isWifiEnabled == true
        }.getOrDefault(false),
        locationEnabled = AppPermissions.isLocationServiceOn(context),
        shizukuReady = ShizukuTools.isReady,
        carWithInstalled = canLaunchCarWith(context, CarWithSourceProvider.Xiaomi),
        overlayAllowed = AppPermissions.hasOverlay(context),
        carPlusInstalled = canLaunchCarWith(context, CarWithSourceProvider.Oppo),
    )
}
