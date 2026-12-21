package io.github.hypercar.carui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

enum class CarThemeMode { AUTO, LIGHT, DARK }

/** 音乐卡内容：信息卡（媒体会话）还是投屏某个 App 的原生界面。 */
enum class MusicCardMode(val label: String) {
    INFO("信息卡"),
    PROJECTION("投屏应用"),
}

/**
 * 车机 UI 自己的偏好（与手机 App 的 SettingsStore 分开，避免车机设置污染手机侧）。
 */
object CarUiSettings {
    private const val PREFS = "car_ui_settings"

    private var prefs: android.content.SharedPreferences? = null

    var defaultMap: MapProvider by mutableStateOf(MapProvider.AMAP)
        private set
    var defaultMusicPackage: String by mutableStateOf("")
        private set
    var autoPlayOnConnect: Boolean by mutableStateOf(false)
        private set
    var projectionPackages: Set<String> by mutableStateOf(emptySet())
        private set
    internal var recentProjectionPackage: String by mutableStateOf("")
        private set
    var themeMode: CarThemeMode by mutableStateOf(CarThemeMode.AUTO)
        private set
    internal var drivingMode: CarDrivingMode by mutableStateOf(CarDrivingMode.AUTO)
        private set
    var wallpaper: CarWallpaper by mutableStateOf(CarWallpaper.GUANGYING)
        private set
    /** 音乐卡内容：信息卡 or 投屏指定 App。 */
    var musicCardMode: MusicCardMode by mutableStateOf(MusicCardMode.PROJECTION)
        private set
    /** 投屏模式下指定的包名；空 = 跟随当前/默认音乐 App。 */
    var musicCardProjectionPackage: String by mutableStateOf("")
        private set
    /** 行驶中隐藏「更多应用」等入口（= 尊重车机下发的 limitedUI），默认开。 */
    var drivingRestrictions: Boolean by mutableStateOf(true)
        private set
    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        homeMusicRatio = p.getFloat("home_music_ratio", Float.NaN).takeIf { it.isFinite() }
        defaultMap = MapApps.fromId(p.getString("default_map", MapProvider.AMAP.id))
        defaultMusicPackage = p.getString("default_music", "").orEmpty()
        autoPlayOnConnect = p.getBoolean("auto_play", false)
        projectionPackages = ProjectionApps.eligiblePackages(
            p.getStringSet("projection_packages", emptySet()).orEmpty(), context.packageName,
        ).toSet()
        recentProjectionPackage = p.getString("recent_projection_package", "").orEmpty()
        themeMode = runCatching {
            CarThemeMode.valueOf(p.getString("theme_mode", CarThemeMode.AUTO.name)!!)
        }.getOrDefault(CarThemeMode.AUTO)
        drivingMode = CarDrivingMode.fromPreference(p.getString("driving_mode", null))
        wallpaper = CarWallpapers.fromId(p.getString("wallpaper", CarWallpaper.GUANGYING.id))
        musicCardMode = runCatching {
            MusicCardMode.valueOf(p.getString("music_card_mode", MusicCardMode.PROJECTION.name)!!)
        }.getOrDefault(MusicCardMode.PROJECTION)
        musicCardProjectionPackage = p.getString("music_card_projection_package", "").orEmpty()
        drivingRestrictions = p.getBoolean("driving_restrictions", true)
    }

    internal var homeMusicRatio by mutableStateOf<Float?>(null)
        private set

    internal fun updateHomeMusicRatio(ratio: Float?) {
        homeMusicRatio = ratio
        prefs?.edit()?.apply {
            if (ratio == null) remove("home_music_ratio") else putFloat("home_music_ratio", ratio)
        }?.apply()
    }

    internal fun mapButtonPosition(): MapButtonPosition? {
        val p = prefs ?: return null
        if (!p.contains("map_buttons_x") || !p.contains("map_buttons_y")) return null
        return MapButtonPosition(p.getFloat("map_buttons_x", 0f), p.getFloat("map_buttons_y", 0f))
    }

    internal fun saveMapButtonPosition(position: MapButtonPosition) {
        prefs?.edit()?.putFloat("map_buttons_x", position.x)?.putFloat("map_buttons_y", position.y)?.apply()
    }

    fun updateDefaultMap(provider: MapProvider) {
        defaultMap = provider
        io.github.hypercar.navigation.AmapNavigation.clear()
        io.github.hypercar.navigation.GoogleNavigation.clear()
        prefs?.edit()?.putString("default_map", provider.id)?.apply()
    }

    fun updateDefaultMusicPackage(packageName: String) {
        defaultMusicPackage = packageName
        prefs?.edit()?.putString("default_music", packageName)?.apply()
    }

    fun updateAutoPlayOnConnect(value: Boolean) {
        autoPlayOnConnect = value
        prefs?.edit()?.putBoolean("auto_play", value)?.apply()
    }

    fun updateProjectionPackage(packageName: String, enabled: Boolean) {
        val selected = if (enabled) projectionPackages + packageName else projectionPackages - packageName
        projectionPackages = selected
        prefs?.edit()?.putStringSet("projection_packages", selected)?.apply()
    }

    internal fun recordRecentProjection(packageName: String, dockMusicPackage: String) {
        if (recentProjectionPackage == packageName || !ProjectionApps.canUseRecentShortcut(packageName, dockMusicPackage)) return
        recentProjectionPackage = packageName
        prefs?.edit()?.putString("recent_projection_package", packageName)?.apply()
    }

    fun updateWallpaper(wallpaper: CarWallpaper) {
        this.wallpaper = wallpaper
        prefs?.edit()?.putString("wallpaper", wallpaper.id)?.apply()
    }

    fun updateThemeMode(mode: CarThemeMode) {
        themeMode = mode
        prefs?.edit()?.putString("theme_mode", mode.name)?.apply()
    }

    internal fun updateDrivingMode(mode: CarDrivingMode) {
        if (drivingMode == mode) return
        drivingMode = mode
        prefs?.edit()?.putString("driving_mode", mode.name)?.apply()
    }

    /** 音乐卡内容：信息卡 or 投屏指定 App。 */
    fun updateMusicCardMode(mode: MusicCardMode) {
        musicCardMode = mode
        prefs?.edit()?.putString("music_card_mode", mode.name)?.apply()
    }

    /** 投屏模式下指定要投的 App；空串 = 跟随当前/默认音乐 App。 */
    fun updateMusicCardProjectionPackage(packageName: String) {
        musicCardProjectionPackage = packageName
        prefs?.edit()?.putString("music_card_projection_package", packageName)?.apply()
    }

    /** 行驶中是否隐藏「更多应用」等入口；关闭前 UI 必须二次确认。 */
    fun updateDrivingRestrictions(value: Boolean) {
        drivingRestrictions = value
        prefs?.edit()?.putBoolean("driving_restrictions", value)?.apply()
    }

}
