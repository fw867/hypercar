package io.github.hypercar.carui

import android.content.Context
import android.content.SharedPreferences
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

/** The old divider and the new theme use the same fraction of available pane width. */
internal object DesktopPreferences {
    private const val LEGACY_IMMERSIVE = "immersive_desktop"
    private const val STYLE = "desktop_style"
    private const val ACTIVE = "active_theme_v1"
    private const val RATIO = "home_music_ratio"
    private const val REMOVAL = "pending_theme_removal"
    private const val FALLBACK_NOTICE = "legacy_theme_fallback"

    fun takeFallbackNotice(p: SharedPreferences): Boolean {
        if (!p.contains(FALLBACK_NOTICE)) return false
        p.edit().remove(FALLBACK_NOTICE).apply()
        return true
    }

    // ThemeLibrary serializes removals. Persist intent before changing the other
    // preferences file, so a crash on either side of its commit is distinguishable.
    fun prepareRemoval(p: SharedPreferences, id: String): String {
        val token = "$id:${java.util.UUID.randomUUID()}"
        check(p.edit().putString(REMOVAL, token).commit())
        return token
    }

    fun finishRemoval(p: SharedPreferences, selectedId: String?, token: String): Boolean {
        // An older completion must not consume the recovery marker for a reinstall.
        if (p.getString(REMOVAL, null) != token) return false
        val reset = token.substringBefore(':') == selectedId
        val edit = p.edit().remove(REMOVAL)
        if (reset) edit.remove(LEGACY_IMMERSIVE).putString(STYLE, DesktopStyle.LIQUID.id).remove(ACTIVE)
        edit.apply()
        return reset
    }

    fun ratio(p: SharedPreferences) = runCatching { p.getFloat(RATIO, Float.NaN) }.getOrNull()
        ?.takeIf { it > 0f && it < 1f }

    fun saveRatio(p: SharedPreferences, ratio: Float?) {
        val edit = p.edit()
        if (ratio == null) edit.remove(RATIO) else {
            // A first drag on Browser/Yadea is not evidence of a pre-theme install.
            if (!p.contains(STYLE) && !p.contains(ACTIVE) && !p.contains(LEGACY_IMMERSIVE)) {
                edit.putString(STYLE, DesktopStyle.LIQUID.id)
            }
            edit.putFloat(RATIO, ratio)
        }
        edit.apply()
    }

    fun load(p: SharedPreferences, committedRemoval: () -> String? = { null }, readBuiltin: (String) -> ByteArray): DesktopSelection {
        val photo = p.getString("desktop_photo", null)
        val hasSwitch = p.contains(LEGACY_IMMERSIVE)
        // A theme with no widgets may still carry its own wallpaper and colours.
        // Even a theme from an unsupported format must keep its original bytes.
        val selected = p.contains(ACTIVE) || p.contains(STYLE)
        val raw = p.getString(ACTIVE, null)?.toByteArray()
        val saved = raw?.let { runCatching { ThemeFormat.savedSelection(it) }.getOrNull() }
        val pack = saved?.pack
        p.getString(REMOVAL, null)?.let { pending ->
            // Only startup can discard an uncommitted intent. Avoid loading the
            // download preferences on normal starts or for a different selection.
            val removed = saved?.id?.takeIf { it == pending.substringBefore(':') && committedRemoval() == pending }
            if (finishRemoval(p, removed, pending)) return DesktopSelection(photo = photo)
        }
        // Resolve the removal journal first. Never replace an unknown future format,
        // or treat a downloaded theme as a bundled asset based on an arbitrary path.
        if (saved != null && pack == null) {
            val builtin = saved.id.takeIf { it in bundledIds }

            val id = builtin ?: "classic_split"
            val fresh = InstalledTheme.bundled(readBuiltin(id))
            require(!fresh.pack.legacy && fresh.pack.id == id && (builtin != null || fresh.pack.classicSplit))
            val edit = p.edit().remove(LEGACY_IMMERSIVE).putString(STYLE, fresh.pack.style.id).putString(ACTIVE, fresh.json)
            if (builtin == null) edit.putString(FALLBACK_NOTICE, id) else edit.remove(FALLBACK_NOTICE)
            edit.apply()
            return DesktopSelection(fresh.pack.style, fresh.pack, photo)
        }
        if (!selected) {
            // Builds predating the layout switch could only save a divider width.
            val classic = if (hasSwitch) !p.getBoolean(LEGACY_IMMERSIVE, true) else ratio(p) != null
            if (classic) {
                val theme = InstalledTheme.bundled(readBuiltin("classic_split"))
                require(!theme.pack.legacy && theme.pack.id == "classic_split" && theme.pack.classicSplit)
                save(p, theme.pack.style, theme.json)
                return DesktopSelection(theme.pack.style, theme.pack, photo)
            }
            // Remember an explicit immersive choice even if an older divider is
            // still present. The next start must not infer classic from it.
            if (hasSwitch) save(p, DesktopStyle.LIQUID, null)
            return DesktopSelection(photo = photo)
        }
        if (hasSwitch) p.edit().remove(LEGACY_IMMERSIVE).apply()
        return DesktopSelection(pack?.style ?: DesktopStyle.fromId(p.getString(STYLE, null)), pack, photo)
    }

    fun save(p: SharedPreferences, style: DesktopStyle, json: String?) {
        // Explicit selection or reset also supersedes any deferred upgrade.
        p.edit().remove(LEGACY_IMMERSIVE).remove(FALLBACK_NOTICE).putString(STYLE, style.id).putString(ACTIVE, json).apply()
    }
}

/**
 * 车机 UI 自己的偏好（与手机 App 的 SettingsStore 分开，避免车机设置污染手机侧）。
 */
object CarUiSettings {
    private const val PREFS = "car_ui_settings"
    private const val VIDEO_AUDIO = "restricted_video_audio_v1"

    private var prefs: SharedPreferences? = null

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
    var videoBottomCrop: Int by mutableStateOf(0)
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
    var navigationMusicCard by mutableStateOf(true)
        private set
    var musicCardMode: MusicCardMode by mutableStateOf(MusicCardMode.INFO)
        private set
    /** 投屏模式下指定的包名；留空仅跟随当前播放器。 */
    var musicCardProjectionPackage: String by mutableStateOf("")
        private set

    @Synchronized fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        homeMusicRatio = DesktopPreferences.ratio(p)
        nextDesktop = runCatching {
            DesktopPreferences.load(p, { ThemeLibrary.committedRemoval(context) }) {
                context.assets.open("desktops/$it.json").use { it.readThemeBytes(ThemeFormat.MAX_PACK) }
            }
        }.getOrElse {
            android.util.Log.w("HyperCar", "Classic desktop migration deferred", it)
            DesktopSelection(photo = p.getString("desktop_photo", null))
        }
        ThemeLibrary.load(context.applicationContext)
        DesktopAlbum.load(context.applicationContext)
        ThemeWeather.init(context.applicationContext)
        navigationMusicCard = p.getBoolean("navigation_music_card", true)
        defaultMap = MapApps.fromId(p.getString("default_map", MapProvider.AMAP.id))
        savedMap = defaultMap
        defaultMusicPackage = p.getString("default_music", "").orEmpty()
        autoVehicleGps = p.getBoolean("amap_auto_vehicle_gps", false)
        autoPlayOnConnect = p.getBoolean("auto_play", false)
        videoBottomCrop = p.getInt("video_bottom_crop", 0).coerceIn(0, 25)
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

    @Synchronized internal fun updateHomeMusicRatio(ratio: Float?) {
        prefs?.let { DesktopPreferences.saveRatio(it, ratio) }
        homeMusicRatio = ratio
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

    fun updateVideoBottomCrop(percent: Int) {
        videoBottomCrop = percent.coerceIn(0, 25)
        prefs?.edit()?.putInt("video_bottom_crop", videoBottomCrop)?.apply()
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

    internal fun prepareThemeRemoval(id: String): String {
        val store = synchronized(this) { checkNotNull(prefs) }
        return DesktopPreferences.prepareRemoval(store, id)
    }

    @Synchronized internal fun finishThemeRemoval(token: String) {
        if (DesktopPreferences.finishRemoval(checkNotNull(prefs), desktopPack?.id, token)) {
            nextDesktop = DesktopSelection(photo = nextDesktop.photo)
        }
    }

    @Synchronized internal fun updateDesktopStyle(style: DesktopStyle) {
        prefs?.let { DesktopPreferences.save(it, style, null) }
        nextDesktop = DesktopSelection(style, photo = nextDesktop.photo)
    }

    @Synchronized internal fun takeFallbackNotice() = prefs?.let(DesktopPreferences::takeFallbackNotice) == true

    @Synchronized internal fun applyTheme(theme: InstalledTheme): Boolean {
        if (theme.pack.legacy) return false
        // A car-side button may still be visible for a frame after removal on the phone.
        if (ThemeLibrary.shelf.value.installed[theme.pack.id] !== theme) return false
        prefs?.let { DesktopPreferences.save(it, theme.pack.style, theme.json) }
        nextDesktop = DesktopSelection(theme.pack.style, theme.pack, nextDesktop.photo)
        return true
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

    fun updateMusicCardMode(mode: MusicCardMode) {
        musicCardMode = mode
        prefs?.edit()?.putString("music_card_mode", mode.name)?.apply()
    }

    fun updateMusicCardProjectionPackage(packageName: String) {
        musicCardProjectionPackage = packageName
        prefs?.edit()?.putString("music_card_projection_package", packageName)?.apply()
    }

}
