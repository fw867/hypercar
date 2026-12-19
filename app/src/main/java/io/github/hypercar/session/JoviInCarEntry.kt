package io.github.hypercar.session

import android.content.Context

/**
 * vivo Jovi InCar 的原生 CarLife+ 入口。
 *
 * Jovi 不是在自己的 Activity 里绑定车机画面：它启动 CarLife 的 [SERVICE]，并在 intent 里给出
 * 混流服务 [CAST_SERVICE]（`com.vivo.vivo_car_service.CarLifeMixingService`）。CarLife 绑定它以后，
 * 车机画面由 Jovi 的车机桌面负责，HyperCar 只需像普通 CarLife 车机一样连本机 7240。
 * 直接拉起 `com.baidu.carlife.CarlifeActivity` 不会绑定该服务，只能得到 CarLife 自己的服务页。
 *
 * 这些参数取自 Jovi InCar 7.0.0.9 / CarLife 8.8.4（273）的启动代码：
 * `ts.d0.u(connectType)` → `CarlifeConnectService`，`usb_type=12` 表示 ADB 本机回环，
 * `bindVersion` 使用 `com.vivo.car.networking` 的 versionName。
 */
internal object JoviInCarEntry {
    const val PACKAGE = "com.baidu.carlife.vivo"
    const val SERVICE = "com.baidu.carlife.service.CarlifeConnectService"
    const val HOST_PACKAGE = "com.vivo.car.networking"
    /**
     * Jovi 的 ADB 启动入口（`CarlifeAdbService`）。只有它会写入「已接入设备 = Baidu ADB」
     * （`DeviceAttachEv(connectType=4)`）并走 Jovi 的 CarLife 启动流程；没有这条流程时，
     * `CarLifeMixingService.prepareCast` 虽然也会建虚拟屏，但车机只能看到约 6–7 fps 的
     * 「请先在手机端点击同意智能车载用户协议」静态等待页，不会出现 Jovi 车机桌面。
     * 该 Service 受 `signature|privileged` 权限 `com.vivo.car.networking.CARLIFE_ADB` 保护，
     * 普通应用和 adb shell 都无法启动，需要 root（Shizuku 以 root 身份启动，或用 root 执行）。
     */
    const val ADB_BOOT_SERVICE =
        "com.vivo.car.networking/com.vivo.car.networking.base.monitor.CarlifeAdbService"
    const val CAST_SERVICE = "com.vivo.vivo_car_service.CarLifeMixingService"
    const val MANUFACTURER = "vivo"

    /** CarLife `MixConstants.CONNECT_TYPE_ADB`：通过本机端口直连，不触发蓝牙/Wi-Fi 发现。 */
    const val USB_TYPE_ADB = 12
    const val USB_TYPE = "usb_type"
    const val BIND_PACKAGE = "bindPackageName"
    const val BIND_CLASS = "bindClassName"
    const val BIND_VERSION = "bindVersion"
    const val INTENT_MANUFACTURER = "manufacturer"
    /** Jovi InCar 7.0.0.9 的版本；读取不到 host 包版本时使用。 */
    const val DEFAULT_VERSION = "7.0.0.9"

    /** Jovi 自己传入的 bindVersion 等于 com.vivo.car.networking 的 versionName；升级后跟随。 */
    fun hostVersion(context: Context): String = runCatching {
        context.packageManager.getPackageInfo(HOST_PACKAGE, 0).versionName
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: DEFAULT_VERSION

    fun extras(version: String): Map<String, String> = linkedMapOf(
        BIND_PACKAGE to HOST_PACKAGE,
        BIND_CLASS to CAST_SERVICE,
        BIND_VERSION to version,
        INTENT_MANUFACTURER to MANUFACTURER,
    )

    /** Jovi 的 ADB 启动流程：写 DeviceAttachEv 后由 Jovi 自己 bind `CarlifeConnectService`。 */
    fun adbBootCommand(): String = "am startservice -n $ADB_BOOT_SERVICE"

    /** `am startservice` 的参数；值均为单 token（包名/类名/版本号），无需 shell 转义。 */
    fun shellArguments(version: String): String =
        extras(version).entries.joinToString(" ") { (key, value) -> "--es $key $value" } +
            " --ei $USB_TYPE $USB_TYPE_ADB"
}
