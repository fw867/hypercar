package io.github.hypercar.session

enum class CarWithSourceProvider(val label: String, val packageName: String, val activityName: String) {
    Xiaomi("CarWith", StartupRequirements.CARWITH_PACKAGE, "com.miui.carlink.castfwk.usb.CarlifeAdbActivity"),
    Oppo("Car+", "com.oplus.ocar", "com.oplus.ocar.CarlifeActivity");

    internal val component: String get() = "$packageName/$activityName"

    internal companion object {
        fun detect(xiaomiEnabled: Boolean, oppoEnabled: Boolean): CarWithSourceProvider? = when {
            xiaomiEnabled -> Xiaomi
            oppoEnabled -> Oppo
            else -> null
        }
    }
}
