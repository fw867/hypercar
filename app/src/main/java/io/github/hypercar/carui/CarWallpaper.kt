package io.github.hypercar.carui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import io.github.hypercar.R

/** CarLife 内置的三套壁纸；每套都有白天/暗夜两张。 */
enum class CarWallpaper(
    val id: String,
    @androidx.annotation.StringRes val labelRes: Int,
    val dayAsset: String,
    val nightAsset: String,
) {
    GUANGYING(
        "guangying",
        R.string.car_wallpaper_light_space,
        "wallpapers/guangying_day.webp",
        "wallpapers/guangying_night.webp",
    ),
    LIUSHA(
        "liusha",
        R.string.car_wallpaper_starry_sands,
        "wallpapers/liusha_day.webp",
        "wallpapers/liusha_night.webp",
    ),
    DEFAULT(
        "default",
        R.string.car_wallpaper_default,
        "wallpapers/default_day.webp",
        "wallpapers/default_night.webp",
    ),
}

object CarWallpapers {
    private val cache = object : LinkedHashMap<String, Bitmap>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?): Boolean = size > 2
    }

    private fun assetKey(wallpaper: CarWallpaper, dark: Boolean): String =
        if (dark) wallpaper.nightAsset else wallpaper.dayAsset

    @Synchronized
    fun cached(wallpaper: CarWallpaper, dark: Boolean): Bitmap? =
        cache[assetKey(wallpaper, dark)]?.takeUnless { it.isRecycled }

    fun load(context: Context, wallpaper: CarWallpaper, dark: Boolean): Bitmap? {
        cached(wallpaper, dark)?.let { return it }
        val asset = assetKey(wallpaper, dark)
        val decoded = runCatching {
            context.assets.open(asset).use { BitmapFactory.decodeStream(it) }
        }.getOrNull() ?: return null
        synchronized(this) {
            cache[asset] = decoded
        }
        return decoded
    }

    fun fromId(id: String?): CarWallpaper =
        CarWallpaper.entries.firstOrNull { it.id == id } ?: CarWallpaper.GUANGYING
}
