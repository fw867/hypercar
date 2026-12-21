package io.github.hypercar.carui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

enum class CarThemeMode { AUTO, LIGHT, DARK }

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
    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        homeCards = HomeCardLayout(
            musicRatio = p.getFloat("home_music_ratio", Float.NaN).takeIf { it.isFinite() },
            swapped = p.getBoolean("home_cards_swapped", false),
        )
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
    }

    internal var homeCards by mutableStateOf(HomeCardLayout())
        private set

    internal fun updateHomeCards(cards: HomeCardLayout) {
        if (cards == homeCards) return
        homeCards = cards
        prefs?.edit()?.apply {
            val ratio = cards.musicRatio
            if (ratio == null) remove("home_music_ratio") else putFloat("home_music_ratio", ratio)
            if (cards.swapped) putBoolean("home_cards_swapped", true) else remove("home_cards_swapped")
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
}
