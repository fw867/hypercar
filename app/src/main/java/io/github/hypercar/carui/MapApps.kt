package io.github.hypercar.carui

import android.content.Context
import android.os.SystemClock
import io.github.hypercar.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class MapPresentation(val mode: Int) {
    CARD(2), FULLSCREEN(1);

    // The desktop still uses the card GPU bridge and input coordinates. Only
    // the phone AMap activity needs full UCar controls instead of MAP_PREVIEW.
    internal fun nativeLayout(provider: MapProvider, immersive: Boolean): MapPresentation =
        if (immersive && provider == MapProvider.AMAP) FULLSCREEN else this
}

internal enum class AmapEntry { CAR_SPLASH, CAR_MAP, PHONE_LAUNCHER, PHONE_SPLASH }

// A failed Auto launch must not reset compatibility flags or clear a live phone navigation task.
internal fun phoneFallbackEntry(preferred: MapProvider) =
    if (preferred == MapProvider.AMAP_AUTO) AmapEntry.PHONE_LAUNCHER else AmapEntry.PHONE_SPLASH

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
    BAIDU("baidu", R.string.car_baidu_maps, "com.baidu.BaiduMap"),
    GOOGLE("google", R.string.car_google_maps, "com.google.android.apps.maps"),
    AMAP_AUTO("amap_auto", R.string.car_amap_auto, "com.autonavi.amapauto"),
    // Append new providers: installed() preserves declaration order for fallback.
    YANDEX("yandex", R.string.car_yandex_navi, "ru.yandex.yandexnavi");

    internal val supportsAmapOutputs: Boolean get() = this == AMAP || this == AMAP_AUTO
    internal val supportsInstrumentMap: Boolean get() = supportsAmapOutputs || this == BAIDU
    internal fun instrumentSource(nativeLayout: Boolean) = this == AMAP_AUTO || supportsInstrumentMap && nativeLayout
    internal val usesCarInterface: Boolean get() = this == AMAP || this == BAIDU

    // Both UCar activities use the native palette. Baidu's welcome screen can
    // succeed on the wrong display, so wait for this attachment's task check.
    internal fun acceptsUcarNight(nativeLayout: Boolean, baidu: BaiduMapAccess?) = nativeLayout && when (this) {
        AMAP -> baidu == null
        BAIDU -> baidu?.confirmed == true && baidu.current()
        else -> false
    }

    internal fun needsNightShade(night: Boolean?) =
        !usesCarInterface && this != AMAP_AUTO && night == true

    // AMap's activity relaunches on a density change, even when Android keeps its task ID.
    internal fun projectionDensityDpi(defaultDpi: Int, canvasHeight: Int, liveDpi: Int? = null): Int {
        if (this != AMAP) return defaultDpi
        if (liveDpi != null && liveDpi > 0) return liveDpi
        // Reserve about 400 dp vertically for route selection on short screens.
        // The card's surface height changes with layout, so never use it as the reference.
        return if (canvasHeight > 0) (canvasHeight * 160L / 400).coerceIn(120L, 280L).toInt() else 280
    }

    internal fun resumeCommand(displayId: Int, presentation: MapPresentation, native: Boolean): String =
        if (native || !usesCarInterface) carLaunchCommand(displayId, presentation, initial = false)
        else "am start --activity-single-top -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p $packageName --display $displayId"

    fun carLaunchCommand(displayId: Int, presentation: MapPresentation, initial: Boolean): String {
        val activity = when (this) {
            AMAP -> return "am " + amapStartArguments(displayId, presentation,
                if (initial) AmapEntry.CAR_SPLASH else AmapEntry.CAR_MAP).joinToString(" ")
            AMAP_AUTO -> return "am start --activity-single-top -n $packageName/$AUTO_MAIN_ACTIVITY " +
                "--display $displayId"
            BAIDU -> "com.baidu.hicar.HiCarWelcomeScreen"
            GOOGLE -> return "am start --activity-single-top -a android.intent.action.MAIN " +
                "-c android.intent.category.LAUNCHER -p $packageName --display $displayId"
            YANDEX -> return "am start --activity-single-top -n $packageName/$YANDEX_MAIN_ACTIVITY " +
                "--display $displayId"
        }
        return "am start --activity-single-top -n $packageName/$activity " +
            "-a com.ucar.intent.action.UCAR -c com.ucar.intent.category.UCAR " +
            "--ez isUcarMode true --ei screenMode 1 --ei displayId $displayId " +
            "--ez isUCarNaviUseVerticalScreenLayout false --display $displayId"
    }

    companion object {
        /** 高德车机版主界面。 */
        internal const val AUTO_MAIN_ACTIVITY = "com.autonavi.amapauto.MainMapActivity"
        internal const val BAIDU_MAP_ACTIVITY = "com.baidu.hicar.HiCarMapsActivity"
        /** Yandex 导航主界面（其 LAUNCHER filter 不含 CATEGORY_DEFAULT，需显式组件启动）。 */
        internal const val YANDEX_MAIN_ACTIVITY = "ru.yandex.yandexnavi.core.NavigatorActivity"
    }
}

internal enum class UcarDisplayActivity { MAP, SPLASH, OTHER, NONE }

internal fun resumedUcarDisplayActivity(summary: String, displayId: Int): UcarDisplayActivity {
    var onMapDisplay = false
    var sawOther = false
    for (line in summary.lineSequence().map { it.trim() }) {
        if (line.startsWith("Display #")) {
            onMapDisplay = line.substringAfter('#').takeWhile(Char::isDigit).toIntOrNull() == displayId
        } else if (onMapDisplay && (line.startsWith("topResumedActivity=") || line.startsWith("mResumedActivity:"))) {
            if (line.contains(" com.autonavi.minimap/com.autonavi.map.activity.UcarMapActivity ")) {
                return UcarDisplayActivity.MAP
            }
            if (line.contains(" com.autonavi.minimap/com.autonavi.map.activity.UcarSplashActivity ")) {
                return UcarDisplayActivity.SPLASH
            }
            if (!line.endsWith("null")) {
                sawOther = true
            }
        }
    }
    return if (sawOther) UcarDisplayActivity.OTHER else UcarDisplayActivity.NONE
}

/** Only refresh an existing UCar activity on the map display. Another foreground page may own the route. */
internal fun hasResumedUcarActivity(summary: String, displayId: Int): Boolean =
    resumedUcarDisplayActivity(summary, displayId) == UcarDisplayActivity.MAP

/**
 * Watches a cold-started UcarSplashActivity on [displayId]. When Android's BAL blocks its
 * second-hop launch of UcarMapActivity (leaving the display empty after Splash finishes),
 * invokes [launchMap] once so the card does not stay blank.
 */
internal suspend fun guardAmapColdStart(
    displayId: Int,
    delaysMs: LongArray = longArrayOf(1_000L, 1_000L, 1_000L),
    wait: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
    stillTarget: () -> Boolean,
    readSnapshot: suspend () -> String?,
    launchMap: suspend () -> String?,
    onRecovered: (String) -> Unit = {},
    onError: (Exception) -> Unit = {},
): Boolean {
    return try {
        for (waitMs in delaysMs) {
            wait(waitMs)
            if (!stillTarget()) return false
            val summary = readSnapshot() ?: return false
            if (!stillTarget()) return false
            when (resumedUcarDisplayActivity(summary, displayId)) {
                UcarDisplayActivity.MAP, UcarDisplayActivity.OTHER -> return false
                UcarDisplayActivity.SPLASH -> continue
                UcarDisplayActivity.NONE -> {
                    val result = launchMap() ?: return false
                    onRecovered(result)
                    return true
                }
            }
        }
        false
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        onError(e)
        false
    }
}

// One instance per projection or explicit map change. An old launch can only
// update the instance it captured, even if the user selects Auto again.
internal class MapLaunchSession(retainedPhone: Boolean = false) {
    private enum class PhoneFallback { NONE, REQUESTED, BOUND }
    private val phone = androidx.compose.runtime.mutableStateOf(
        if (retainedPhone) PhoneFallback.BOUND else PhoneFallback.NONE
    )

    fun forReconnect(retained: MapProvider?) =
        MapLaunchSession(retainedPhone = phone.value != PhoneFallback.NONE && retained == MapProvider.AMAP)

    fun resolve(preferred: MapProvider, installed: List<MapProvider>): MapProvider? {
        // Package visibility can change while the same UCar task is still guiding.
        if (preferred == MapProvider.AMAP_AUTO && (phone.value == PhoneFallback.BOUND ||
                phone.value == PhoneFallback.REQUESTED && MapProvider.AMAP in installed)) return MapProvider.AMAP
        return MapApps.resolve(preferred, installed)
    }

    fun onBound(preferred: MapProvider, actual: MapProvider) {
        if (preferred == MapProvider.AMAP_AUTO && actual == MapProvider.AMAP) phone.value = PhoneFallback.BOUND
    }

    fun fallbackToPhone(installed: List<MapProvider>, unconfirmed: Boolean = false): Boolean {
        if (unconfirmed || phone.value != PhoneFallback.NONE || MapProvider.AMAP !in installed) return false
        phone.value = PhoneFallback.REQUESTED
        return true
    }
}

object MapApps {
    private val sessions = MutableStateFlow(MapLaunchSession())
    internal val launchSessions = sessions.asStateFlow()
    internal val launchSession get() = sessions.value

    internal fun resetLaunchSession(retained: MapProvider? = null) {
        sessions.value = launchSession.forReconnect(retained)
    }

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

    fun selected(context: Context): MapProvider? = launchSession.resolve(CarUiSettings.defaultMap, installed(context))

    internal fun selectedForNavigation(context: Context): MapProvider? {
        // The navigation and encoder callbacks poll this gate frequently.
        val now = SystemClock.elapsedRealtime()
        val providers = installedMaps?.takeIf { now - it.checkedAt < NAVIGATION_PACKAGE_CHECK_MS }?.providers
            ?: installed(context)
        return launchSession.resolve(CarUiSettings.defaultMap, providers)
    }

    internal fun hasMapTask(tasks: List<MediaTaskWindow.Task>, displayId: Int, provider: MapProvider): Boolean {
        if (displayId <= 0) return false
        val visible = tasks.filter { it.displayId == displayId && it.visible }
        if (provider == MapProvider.BAIDU) {
            // HiCar's launcher, consent page and map share a package and task.
            val task = visible.singleOrNull() ?: return false
            return task.belongsTo(provider.packageName) && task.topClassName == MapProvider.BAIDU_MAP_ACTIVITY
        }
        return visible.any { it.belongsTo(provider.packageName) }
    }

    internal suspend fun confirmMapDisplay(displayId: Int, provider: MapProvider, current: () -> Boolean,
                                          snapshot: suspend () -> List<MediaTaskWindow.Task>?): Boolean {
        // HiCar can spend several seconds at its welcome screen. Its independent worker
        // can back off without blocking the card. Keep Auto's synchronous launch budget.
        val baidu = provider == MapProvider.BAIDU
        val waits = if (baidu) longArrayOf(0, 250, 250, 500, 1000, 2000, 4000) else longArrayOf(0, 250, 250, 250, 250, 250)
        for (wait in waits) {
            delay(wait)
            if (!current()) return false
            val tasks = snapshot()
            if (tasks == null && !baidu) return false
            if (tasks != null && hasMapTask(tasks, displayId, provider)) return current()
        }
        return false
    }

    internal fun supportsAmapOutputs(context: Context): Boolean = selectedForNavigation(context)?.supportsAmapOutputs == true

    internal fun supportsAmapOutputs(preferred: MapProvider, installed: List<MapProvider>): Boolean =
        resolve(preferred, installed)?.supportsAmapOutputs == true

    fun fromId(id: String?): MapProvider = MapProvider.entries.firstOrNull { it.id == id } ?: MapProvider.AMAP
}
