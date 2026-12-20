package io.github.hypercar.session

/** Shared by onboarding, buttons and every manual/background connection entry. */
data class StartupReadiness(
    val source: String?,
    val missingPermissions: List<String> = emptyList(),
    val bluetoothEnabled: Boolean = true,
    val wifiEnabled: Boolean = true,
    val locationEnabled: Boolean = true,
    val shizukuReady: Boolean = false,
    /** Shizuku 服务以 root 身份运行（无线调试的 shell 身份不算；Jovi 的 ADB 入口需要 root）。 */
    val shizukuRoot: Boolean = false,
    val carWithInstalled: Boolean = false,
    val overlayAllowed: Boolean = false,
    val carPlusInstalled: Boolean = false,
    val joviInstalled: Boolean = false,
) {
    val carWithSourceProvider: CarWithSourceProvider?
        get() = CarWithSourceProvider.detect(carWithInstalled, carPlusInstalled, joviInstalled)

    val manualIssues: List<String> get() = buildList {
        addAll(missingPermissions)
        if (!bluetoothEnabled) add("开启手机蓝牙")
        if (!wifiEnabled) add("开启手机 Wi-Fi")
        if (!locationEnabled) add("开启系统定位服务")
        when (source) {
            "car_ui" -> if (!shizukuReady) add("安装、启动 Shizuku 并授权 HyperCar")
            "carwith" -> when {
                carWithSourceProvider == null -> add("安装并启用系统 CarWith、Car+ 或 Jovi InCar")
                // Jovi 的 ADB 启动入口受 signature|privileged 权限保护，必须由 root 身份的 Shizuku
                // 触发 CarlifeAdbService；否则车机只能停在等待同意协议的静态页。无线调试启动的
                // Shizuku（uid 2000）同样是 Ready，但执行不了该入口，所以要连 shizukuRoot 一起判断。
                carWithSourceProvider == CarWithSourceProvider.Jovi && (!shizukuReady || !shizukuRoot) ->
                    add("用 root 启动 Shizuku 并授权 HyperCar（Jovi InCar 需要）")
            }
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
