package io.github.hypercar.session

/** Shared by onboarding, buttons and every manual/background connection entry. */
data class StartupReadiness(
    val source: String?,
    val missingPermissions: List<String> = emptyList(),
    val bluetoothEnabled: Boolean = true,
    val wifiEnabled: Boolean = true,
    val locationEnabled: Boolean = true,
    val shizukuReady: Boolean = false,
    val carWithInstalled: Boolean = false,
    val overlayAllowed: Boolean = false,
    val carPlusInstalled: Boolean = false,
) {
    val carWithSourceProvider: CarWithSourceProvider?
        get() = CarWithSourceProvider.detect(carWithInstalled, carPlusInstalled)

    val manualIssues: List<String> get() = buildList {
        addAll(missingPermissions)
        if (!bluetoothEnabled) add("开启手机蓝牙")
        if (!wifiEnabled) add("开启手机 Wi-Fi")
        if (!locationEnabled) add("开启系统定位服务")
        when (source) {
            "car_ui" -> if (!shizukuReady) add("安装、启动 Shizuku 并授权 HyperCar")
            "carwith" -> if (carWithSourceProvider == null) add("安装并启用系统 CarWith 或 Car+")
            // User starts the phone's own WLAN connection screen; no Xiaomi dependency.
            "system_carlife" -> Unit
            else -> add("选择车机画面来源")
        }
    }
    val automaticIssues: List<String> get() = manualIssues +
        if (overlayAllowed) emptyList() else listOf("允许悬浮窗权限，以便上车自动唤醒")
    val manualReady: Boolean get() = manualIssues.isEmpty()
    val automaticReady: Boolean get() = automaticIssues.isEmpty()
    // A short ACL/companion wake can precede delivery of the Shizuku Binder.
    // Only forward the wake; requestConnect still requires full readiness before starting.
    val waitingOnlyForShizuku: Boolean get() = source == "car_ui" && !shizukuReady &&
        copy(shizukuReady = true).automaticReady
    val canForwardWake: Boolean get() = automaticReady || waitingOnlyForShizuku

    // Keep a paired receiver's existing listener and endpoint through a permission
    // refresh. This never grants a new connection or enables the setting.
    val waitingForStandbyGrant: Boolean get() =
        if (bluetoothEnabled) waitingOnlyForShizuku else copy(bluetoothEnabled = true).waitingOnlyForShizuku

    /** The standby listener can wait for the Bluetooth adapter to turn on. */
    val automaticStandbyIssues: List<String> get() =
        if (bluetoothEnabled) automaticIssues else copy(bluetoothEnabled = true).automaticIssues
}
