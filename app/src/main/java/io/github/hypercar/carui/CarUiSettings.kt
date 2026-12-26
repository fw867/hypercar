package io.github.hypercar.carui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class CarThemeMode { AUTO, LIGHT, DARK }

/** 音乐卡内容：信息卡（媒体会话）还是投屏某个 App 的原生界面。 */
enum class MusicCardMode {
    INFO, PROJECTION;

    companion object {
        fun fromPreference(value: String?) = entries.firstOrNull { it.name == value } ?: INFO
    }
}

/**
 * 车机 UI 自己的偏好（与手机 App 的 SettingsStore 分开，避免车机设置污染手机侧）。
 */
object CarUiSettings {
    private const val PREFS = "car_ui_settings"
    private const val IMMERSIVE_DESKTOP = "immersive_desktop"
    private const val DESKTOP_STYLE = "desktop_style"
    private const val DEFAULT_IMMERSIVE_DESKTOP = true
    private const val VIDEO_AUDIO = "restricted_video_audio_v1"

    private var prefs: android.content.SharedPreferences? = null

    var defaultMap: MapProvider by mutableStateOf(MapProvider.AMAP)
        private set
    // Phone settings can change while the car is actively guiding.
    var savedMap: MapProvider by mutableStateOf(MapProvider.AMAP)
        private set
    var defaultMusicPackage: String by mutableStateOf("")
        private set
    var autoVehicleGps by mutableStateOf(false)
        private set
    var autoPlayOnConnect: Boolean by mutableStateOf(false)
        private set
    internal var videoAudio by mutableStateOf(VideoAudioPreference.UNCONFIRMED)
        private set
    var projectionPackages: Set<String> by mutableStateOf(emptySet())
        private set
    internal var recentProjectionPackage: String by mutableStateOf("")
        private set
    var themeMode: CarThemeMode by mutableStateOf(CarThemeMode.AUTO)
        private set
    internal var nextDesktop by mutableStateOf(DesktopSelection())
        private set
    internal val desktopStyle get() = nextDesktop.style
    internal val desktopPack get() = nextDesktop.pack
    private val _themeModeFlow = MutableStateFlow(CarThemeMode.AUTO)
    internal val themeModeFlow = _themeModeFlow.asStateFlow()
    internal var drivingMode: CarDrivingMode by mutableStateOf(CarDrivingMode.AUTO)
        private set
    var wallpaper: CarWallpaper by mutableStateOf(CarWallpaper.GUANGYING)
        private set
    var immersiveDesktop by mutableStateOf(DEFAULT_IMMERSIVE_DESKTOP)
        private set
    var navigationMusicCard by mutableStateOf(true)
        private set
    var musicCardMode: MusicCardMode by mutableStateOf(MusicCardMode.INFO)
        private set
    /** 投屏模式下指定的包名；空 = 跟随当前/默认音乐 App。 */
    var musicCardProjectionPackage: String by mutableStateOf("")
        private set

    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        immersiveDesktop = p.getBoolean(IMMERSIVE_DESKTOP, DEFAULT_IMMERSIVE_DESKTOP)
        val pack = runCatching { p.getString("active_theme_v1", null)?.let { ThemeFormat.parse(it.toByteArray()) } }.getOrNull()
        nextDesktop = DesktopSelection(pack?.style ?: DesktopStyle.fromId(p.getString(DESKTOP_STYLE, null)), pack,
            p.getString("desktop_photo", null))
        ThemeLibrary.load(context.applicationContext)
        DesktopAlbum.load(context.applicationContext)
        ThemeWeather.init(context.applicationContext)
        navigationMusicCard = p.getBoolean("navigation_music_card", true)
        homeMusicRatio = p.getFloat("home_music_ratio", Float.NaN).takeIf { it.isFinite() }
        defaultMap = MapApps.fromId(p.getString("default_map", MapProvider.AMAP.id))
        savedMap = defaultMap
        defaultMusicPackage = p.getString("default_music", "").orEmpty()
        autoVehicleGps = p.getBoolean("amap_auto_vehicle_gps", false)
        autoPlayOnConnect = p.getBoolean("auto_play", false)
        videoAudio = VideoAudioPreference.saved(if (p.contains(VIDEO_AUDIO)) p.getBoolean(VIDEO_AUDIO, false) else null)
        projectionPackages = ProjectionApps.eligiblePackages(
            p.getStringSet("projection_packages", emptySet()).orEmpty(), context.packageName,
        ).toSet()
        recentProjectionPackage = p.getString("recent_projection_package", "").orEmpty()
        themeMode = runCatching {
            CarThemeMode.valueOf(p.getString("theme_mode", CarThemeMode.AUTO.name)!!)
        }.getOrDefault(CarThemeMode.AUTO)
        _themeModeFlow.value = themeMode
        drivingMode = CarDrivingMode.fromPreference(p.getString("driving_mode", null))
        wallpaper = CarWallpapers.fromId(p.getString("wallpaper", CarWallpaper.GUANGYING.id))
        musicCardMode = MusicCardMode.fromPreference(p.getString("music_card_mode", null))
        musicCardProjectionPackage = p.getString("music_card_projection_package", "").orEmpty()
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

    fun updateNavigationMusicCard(enabled: Boolean) {
        navigationMusicCard = enabled
        prefs?.edit()?.putBoolean("navigation_music_card", enabled)?.apply()
    }

    internal fun navigationMusicPosition(): MapButtonPosition? {
        val p = prefs ?: return null
        val x = p.getFloat("navigation_music_x", Float.NaN)
        val y = p.getFloat("navigation_music_y", Float.NaN)
        return if (x.isFinite() && y.isFinite()) MapButtonPosition(x, y) else null
    }

    internal fun saveNavigationMusicPosition(position: MapButtonPosition) {
        prefs?.edit()?.putFloat("navigation_music_x", position.x)?.putFloat("navigation_music_y", position.y)?.apply()
    }

    @Synchronized fun updateDefaultMap(provider: MapProvider, fromPhone: Boolean = false) {
        savedMap = provider
        prefs?.edit()?.putString("default_map", provider.id)?.apply()
        if (!fromPhone || !CarUiCaster.running && MapPreview.currentDisplayId <= 0) applySavedMap()
    }

    @Synchronized internal fun applySavedMap() {
        val provider = savedMap
        if (provider == defaultMap) return
        val samePhoneTask = provider == MapProvider.AMAP && defaultMap == MapProvider.AMAP_AUTO &&
            MapPreview.projectedProvider.value == MapProvider.AMAP && MapPreview.currentDisplayId > 0
        defaultMap = provider
        if (samePhoneTask) return
        MapApps.resetLaunchSession()
        io.github.hypercar.navigation.AmapNavigation.clear()
        io.github.hypercar.navigation.GoogleNavigation.clear()
        io.github.hypercar.navigation.BaiduNavigation.clear()
    }

    fun updateDefaultMusicPackage(packageName: String) {
        defaultMusicPackage = packageName
        MusicBridge.setDefaultPackage(packageName)
        prefs?.edit()?.putString("default_music", packageName)?.apply()
    }

    fun updateAutoVehicleGps(value: Boolean) {
        autoVehicleGps = value
        prefs?.edit()?.putBoolean("amap_auto_vehicle_gps", value)?.apply()
    }

    fun updateAutoPlayOnConnect(value: Boolean) {
        autoPlayOnConnect = value
        prefs?.edit()?.putBoolean("auto_play", value)?.apply()
    }

    internal fun updateVideoAudio(enabled: Boolean, agreed: Boolean = false) {
        val next = videoAudio.change(enabled, agreed)
        if (next == videoAudio) return
        // The key is created only after consent. A stored false keeps consent when switched off.
        prefs?.edit()?.putBoolean(VIDEO_AUDIO, next.enabled)?.apply()
        videoAudio = next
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

    internal fun updateDesktopStyle(style: DesktopStyle) {
        if (desktopStyle == style && desktopPack == null) return
        nextDesktop = DesktopSelection(style, photo = nextDesktop.photo)
        prefs?.edit()?.putString(DESKTOP_STYLE, style.id)?.remove("active_theme_v1")?.apply()
    }

    internal fun applyTheme(theme: InstalledTheme) {
        nextDesktop = DesktopSelection(theme.pack.style, theme.pack, nextDesktop.photo)
        prefs?.edit()?.putString(DESKTOP_STYLE, desktopStyle.id)?.putString("active_theme_v1", theme.json)?.apply()
    }

    // Called under the wallpaper writer mutex on IO. Publish only after durable storage,
    // and merge with the latest theme selected while the image was being decoded.
    internal suspend fun updateDesktopPhoto(name: String?) {
        val store = checkNotNull(prefs)
        if (!store.edit().putString("desktop_photo", name).commit()) {
            // SharedPreferences also changes its in-memory map on a failed commit.
            store.edit().putString("desktop_photo", nextDesktop.photo).apply()
            error("Could not save desktop photo")
        }
        withContext(NonCancellable + Dispatchers.Main.immediate) {
            synchronized(this@CarUiSettings) { nextDesktop = nextDesktop.copy(photo = name) }
        }
    }

    fun updateWallpaper(wallpaper: CarWallpaper) {
        this.wallpaper = wallpaper
        prefs?.edit()?.putString("wallpaper", wallpaper.id)?.apply()
    }

    fun updateThemeMode(mode: CarThemeMode) {
        themeMode = mode
        _themeModeFlow.value = mode
        prefs?.edit()?.putString("theme_mode", mode.name)?.apply()
    }

    internal fun updateDrivingMode(mode: CarDrivingMode) {
        if (drivingMode == mode) return
        drivingMode = mode
        prefs?.edit()?.putString("driving_mode", mode.name)?.apply()
    }

    fun updateImmersiveDesktop(enabled: Boolean) {
        immersiveDesktop = enabled
        prefs?.edit()?.putBoolean(IMMERSIVE_DESKTOP, enabled)?.apply()
    }

    fun updateMusicCardMode(mode: MusicCardMode) {
        musicCardMode = mode
        prefs?.edit()?.putString("music_card_mode", mode.name)?.apply()
    }

    fun updateMusicCardProjectionPackage(packageName: String) {
        musicCardProjectionPackage = packageName
        prefs?.edit()?.putString("music_card_projection_package", packageName)?.apply()
    }

}
