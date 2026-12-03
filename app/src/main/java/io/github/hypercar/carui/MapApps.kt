package io.github.hypercar.carui

import android.content.Context
import android.os.SystemClock

enum class MapPresentation(val mode: Int) { CARD(2), FULLSCREEN(1) }

enum class MapProvider(val id: String, val label: String, val packageName: String) {
    AMAP("amap", "高德地图", "com.autonavi.minimap"),
    BAIDU("baidu", "百度地图", "com.baidu.BaiduMap"),
    GOOGLE("google", "Google 地图", "com.google.android.apps.maps");

    internal val usesCarInterface: Boolean get() = this != GOOGLE

    fun carLaunchCommand(displayId: Int, presentation: MapPresentation, initial: Boolean): String {
        val activity = when (this) {
            AMAP -> "com.autonavi.map.activity." + if (initial) "UcarSplashActivity" else "UcarMapActivity"
            BAIDU -> "com.baidu.hicar.HiCarWelcomeScreen"
            GOOGLE -> return "am start --activity-single-top -a android.intent.action.MAIN " +
                "-c android.intent.category.LAUNCHER -p $packageName --display $displayId"
        }
        // CarWith uses the native preview contract, not a crop of the full map scene.
        val category = if (this == AMAP && presentation == MapPresentation.CARD) "MAP_PREVIEW" else "UCAR"
        val mode = if (this == AMAP) presentation.mode else 1
        // Amap reads this option only in loadMainMap(), not when screenMode changes.
        // Our card and full-screen share one activity, so both must initialize horizontal
        // navigation. A portrait preview option would leak into full-screen and enlarge/crop UI.
        return "am start --activity-single-top -n $packageName/$activity " +
            "-a com.ucar.intent.action.UCAR -c com.ucar.intent.category.$category " +
            "--ez isUcarMode true --ei screenMode $mode --ei displayId $displayId " +
            "--ez isUCarNaviUseVerticalScreenLayout false --display $displayId"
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
        }
    }
    return false
}

object MapApps {
    internal const val INSTALL_HINT = "请在手机安装高德地图、百度地图或 Google 地图"
    private const val NAVIGATION_PACKAGE_CHECK_MS = 1_000L
    private data class InstalledMaps(val providers: List<MapProvider>, val checkedAt: Long)
    @Volatile private var installedMaps: InstalledMaps? = null

    fun installed(context: Context): List<MapProvider> = MapProvider.entries.filter { provider ->
        runCatching { context.packageManager.getApplicationInfo(provider.packageName, 0).enabled }.getOrDefault(false)
    }.also { installedMaps = InstalledMaps(it, SystemClock.elapsedRealtime()) }

    fun resolve(preferred: MapProvider, installed: List<MapProvider>): MapProvider? =
        preferred.takeIf { it in installed } ?: installed.firstOrNull()

    fun selected(context: Context): MapProvider? = resolve(CarUiSettings.defaultMap, installed(context))

    internal fun supportsAmapOutputs(context: Context): Boolean {
        // The navigation and encoder callbacks poll this gate frequently.
        val now = SystemClock.elapsedRealtime()
        val providers = installedMaps?.takeIf { now - it.checkedAt < NAVIGATION_PACKAGE_CHECK_MS }?.providers
            ?: installed(context)
        return supportsAmapOutputs(CarUiSettings.defaultMap, providers)
    }

    internal fun supportsAmapOutputs(preferred: MapProvider, installed: List<MapProvider>): Boolean =
        resolve(preferred, installed) == MapProvider.AMAP

    fun fromId(id: String?): MapProvider = MapProvider.entries.firstOrNull { it.id == id } ?: MapProvider.AMAP
}
