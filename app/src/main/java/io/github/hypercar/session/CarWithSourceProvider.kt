package io.github.hypercar.session

/**
 * 手机自带车联的本地 CarLife 入口。HyperCar 用普通/Shizuku intent 打开它，
 * 再由 Rust CarLife 接收端主动拨本机端口。
 *
 * [systemEngine] 表示入口背后是原版百度 CarLife+ 引擎（vivo Jovi InCar）：
 * 需要按系统 CarLife+ 的 SystemAuto 方言（先 4.1 加密，再 3.0/3.2 明文）协商，
 * 画布预热也沿用系统来源的手动分辨率规则，而不是小米 CarWith 的 4.1 加密流程。
 * [service] 为真时 [entryName] 是 Service 类名（Jovi InCar 要启动 CarLife 连接服务，
 * 由它绑定 vivo 的混流服务；详见 [JoviInCarEntry]）。
 */
enum class CarWithSourceProvider(
    val label: String,
    val packageName: String,
    val entryName: String,
    val systemEngine: Boolean = false,
    val service: Boolean = false,
) {
    Xiaomi("CarWith", StartupRequirements.CARWITH_PACKAGE, "com.miui.carlink.castfwk.usb.CarlifeAdbActivity"),
    Oppo("Car+", "com.oplus.ocar", "com.oplus.ocar.CarlifeActivity"),
    Jovi("Jovi InCar", JoviInCarEntry.PACKAGE, JoviInCarEntry.SERVICE, systemEngine = true, service = true);

    internal val component: String get() = "$packageName/$entryName"

    internal companion object {
        fun detect(xiaomiEnabled: Boolean, oppoEnabled: Boolean, joviEnabled: Boolean = false): CarWithSourceProvider? = when {
            xiaomiEnabled -> Xiaomi
            oppoEnabled -> Oppo
            joviEnabled -> Jovi
            else -> null
        }
    }
}
