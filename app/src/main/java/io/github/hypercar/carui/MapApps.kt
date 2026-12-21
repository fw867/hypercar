package io.github.hypercar.carui

import android.content.Context
import android.os.SystemClock
import io.github.hypercar.R

enum class MapPresentation(val mode: Int) { CARD(2), FULLSCREEN(1) }

internal enum class AmapEntry { CAR_SPLASH, CAR_MAP, PHONE_LAUNCHER, PHONE_SPLASH }

internal fun amapStartArguments(displayId: Int, presentation: MapPresentation, entry: AmapEntry): Array<String> {
    val display = arrayOf("--display", displayId.toString())
    val pkg = "com.autonavi.minimap"
    val activity = "com.autonavi.map.activity."
    return when (entry) {
        AmapEntry.PHONE_LAUNCHER -> arrayOf("start", "--activity-single-top", "-a", "android.intent.action.MAIN",
            "-c", "android.intent.category.LAUNCHER", "-p", pkg) + display
        AmapEntry.PHONE_SPLASH -> arrayOf("start", "--activity-clear-task", "-n", "$pkg/${activity}SplashActivity") + display
        AmapEntry.CAR_SPLASH, AmapEntry.CAR_MAP -> {
            val component = if (entry == AmapEntry.CAR_SPLASH) "UcarSplashActivity" else "UcarMapActivity"
            val category = if (presentation == MapPresentation.CARD) "MAP_PREVIEW" else "UCAR"
            // Both modes use the same horizontal task with the virtual display's own metrics.
            arrayOf("start", "--activity-single-top", "-n", "$pkg/$activity$component",
                "-a", "com.ucar.intent.action.UCAR", "-c", "com.ucar.intent.category.$category",
                "--ez", "isUcarMode", "true", "--ei", "screenMode", presentation.mode.toString(),
                "--ei", "displayId", displayId.toString(), "--ez", "isUCarNaviUseVerticalScreenLayout", "false") + display
        }
    }
}

enum class MapProvider(val id: String, @androidx.annotation.StringRes val labelRes: Int, val packageName: String) {
    AMAP("amap", R.string.car_amap, "com.autonavi.minimap"),
    /** 高德车机版（Amap Auto）：横屏车机界面，不接受手机版的 UCAR 卡片/全屏协议。 */
    AMAP_AUTO("amap_auto", R.string.car_amap_auto, "com.autonavi.amapauto"),
    BAIDU("baidu", R.string.car_baidu_maps, "com.baidu.BaiduMap"),
    GOOGLE("google", R.string.car_google_maps, "com.google.android.apps.maps");

    internal val usesCarInterface: Boolean get() = this == AMAP || this == BAIDU

    /** 高德系（手机版或车机版）：用于高德结构化导航数据与布局切换判断。 */
    internal val isAmap: Boolean get() = this == AMAP || this == AMAP_AUTO

    // Amap handles its own map palette, including its native night rendering.
    internal fun needsNightShade(night: Boolean?) =
        this != AMAP && this != AMAP_AUTO && night == true

    // AMap's activity relaunches on a density change, even when Android keeps its task ID.
    internal fun projectionDensityDpi(defaultDpi: Int, canvasHeight: Int, liveDpi: Int? = null): Int {
        if (this != AMAP) return defaultDpi
        if (liveDpi != null && liveDpi > 0) return liveDpi
        // Reserve about 400 dp vertically for route selection on short screens.
        // The card's surface height changes with layout, so never use it as the reference.
        return if (canvasHeight > 0) (canvasHeight * 160L / 400).coerceIn(120L, 280L).toInt() else 280
    }

    fun carLaunchCommand(displayId: Int, presentation: MapPresentation, initial: Boolean): String {
        val activity = when (this) {
            AMAP -> return "am " + amapStartArguments(displayId, presentation,
                if (initial) AmapEntry.CAR_SPLASH else AmapEntry.CAR_MAP).joinToString(" ")
            AMAP_AUTO -> return "am start --activity-single-top -n $packageName/$AUTO_MAIN_ACTIVITY " +
                "--display $displayId"
            BAIDU -> "com.baidu.hicar.HiCarWelcomeScreen"
            GOOGLE -> return "am start --activity-single-top -a android.intent.action.MAIN " +
                "-c android.intent.category.LAUNCHER -p $packageName --display $displayId"
        }
        return "am start --activity-single-top -n $packageName/$activity " +
            "-a com.ucar.intent.action.UCAR -c com.ucar.intent.category.UCAR " +
            "--ez isUcarMode true --ei screenMode 1 --ei displayId $displayId " +
            "--ez isUCarNaviUseVerticalScreenLayout false --display $displayId"
    }

    companion object {
        /** 高德车机版主界面。 */
        internal const val AUTO_MAIN_ACTIVITY = "com.autonavi.amapauto.MainMapActivity"
    }
}

/** Only refresh an existing UCar activity on the map display. Another foreground page may own the route. */
internal fun hasResumedUcarActivity(summary: String, displayId: Int): Boolean {
    var onMapDisplay = false
    for (line in summary.lineSequence().map { it.trim() }) {
        if (line.startsWith("Display #")) {
            onMapDisplay = line.substringAfter('#').takeWhile(Char::isDigit).toIntOrNull() == displayId
        } else if (onMapDisplay && (line.startsWith("topResumedActivity=") || line.startsWith("mResumedActivity:"))) {
            if (line.contains(" com.autonavi.minimap/com.autonavi.map.activity.UcarMapActivity ")) return true
            if (line.contains(" com.autonavi.amapauto/${MapProvider.AUTO_MAIN_ACTIVITY} ")) return true
        }
    }
    return false
}

object MapApps {
    private const val NAVIGATION_PACKAGE_CHECK_MS = 1_000L
    private data class InstalledMaps(val providers: List<MapProvider>, val checkedAt: Long)
    @Volatile private var installedMaps: InstalledMaps? = null

    fun installed(context: Context): List<MapProvider> = MapProvider.entries.filter { provider ->
        runCatching { context.packageManager.getApplicationInfo(provider.packageName, 0).enabled }.getOrDefault(false)
    }.also { installedMaps = InstalledMaps(it, SystemClock.elapsedRealtime()) }

    fun resolve(preferred: MapProvider, installed: List<MapProvider>): MapProvider? {
        preferred.takeIf { it in installed }?.let { return it }
        // 高德车机版没装/被禁用时回退到手机版高德，其余退回第一个可用项。
        if (preferred == MapProvider.AMAP_AUTO && MapProvider.AMAP in installed) return MapProvider.AMAP
        return installed.firstOrNull()
    }

    fun selected(context: Context): MapProvider? = resolve(CarUiSettings.defaultMap, installed(context))

    internal fun selectedForNavigation(context: Context): MapProvider? {
        // The navigation and encoder callbacks poll this gate frequently.
        val now = SystemClock.elapsedRealtime()
        val providers = installedMaps?.takeIf { now - it.checkedAt < NAVIGATION_PACKAGE_CHECK_MS }?.providers
            ?: installed(context)
        return resolve(CarUiSettings.defaultMap, providers)
    }

    internal fun supportsAmapOutputs(context: Context): Boolean = selectedForNavigation(context) == MapProvider.AMAP

    internal fun supportsAmapOutputs(preferred: MapProvider, installed: List<MapProvider>): Boolean =
        resolve(preferred, installed) == MapProvider.AMAP

    fun fromId(id: String?): MapProvider = MapProvider.entries.firstOrNull { it.id == id } ?: MapProvider.AMAP
}
