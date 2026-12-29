package io.github.hypercar.carui

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

// Private photos are never resolved by theme metadata. Store a bounded, re-encoded copy
// outside the theme library. Keep the previous file until its connection retires.
internal object PersonalWallpaper {
    private val changes = Mutex()
    private fun directory(context: Context) = File(context.noBackupFilesDir, "desktop-photo")
    private val valid = Regex("wall-[0-9]+\\.jpg")
    fun load(context: Context, name: String): Bitmap? {
        if (!valid.matches(name)) return null
        return ThemeArchive.decodePhoto(File(directory(context), name))
    }

    internal fun clean(dir: File, selected: String?, active: String?) {
        dir.listFiles()?.filter { it.isFile && valid.matches(it.name) && it.name != selected && it.name != active }
            ?.forEach { it.delete() }
    }

    private fun pruneLocked(context: Context) =
        clean(directory(context), CarUiSettings.nextDesktop.photo, CarUiCaster.activeDesktop.photo)

    suspend fun prune(context: Context) = withContext(Dispatchers.IO) {
        changes.withLock { pruneLocked(context) }
    }

    suspend fun select(context: Context, uri: Uri?) = withContext(ThemeImages.transfers) {
        changes.withLock {
            val name = uri?.let { create(context, it) }
            try {
                CarUiSettings.updateDesktopPhoto(name)
            } finally {
                pruneLocked(context)
            }
        }
    }

    private fun create(context: Context, uri: Uri): String {
        require(uri.scheme == "content")
        val data = requireNotNull(context.contentResolver.openInputStream(uri)).use { it.readThemeBytes(ThemeImages.PHOTO_BYTES) }
        val bitmap = ThemeArchive.decode(data, ThemeImages.MAX_SIDE)
        try {
            val dir = directory(context)
            dir.mkdirs()
            val file = File.createTempFile("wall-", ".jpg", dir)
            try {
                file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it)) }
                return file.name
            } catch (e: Exception) {
                file.delete()
                throw e
            }
        } finally { bitmap.recycle() }
    }
}

internal fun WallpaperLayer.bitmap(context: Context, pending: Map<String, ByteArray>, dark: Boolean,
    width: Int, height: Int, limit: Int): Bitmap {
    require(limit in 1..ThemeImages.MAX_SIDE)
    if (picture != null) return ThemeArchive.decode(pending[picture.name] ?: ThemeArchive.read(context, picture), limit, picture)
    fill?.opaqueSolid(dark)?.let { color ->
        // Solid wallpaper needs just one texel for glass sampling.
        return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply { eraseColor(color.toArgb()) }
    }
    val factor = minOf(1f, limit.toFloat() / maxOf(width, height).coerceAtLeast(1))
    val w = (width * factor).toInt().coerceAtLeast(1)
    val h = (height * factor).toInt().coerceAtLeast(1)
    val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val size = Size(w.toFloat(), h.toFloat())
    val brush = requireNotNull(fill).brush(size, dark)
    CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap.asImageBitmap()), size) {
        drawRect(brush)
    }
    return bitmap
}

internal fun ThemeFill.opaqueSolid(dark: Boolean) =
    (if (dark) night else colors).singleOrNull()?.takeIf { type == "solid" && opacity == 100 && it.alpha == 1f }

@Composable
internal fun previewWallpaper(layer: WallpaperLayer?, pending: Map<String, ByteArray>, limit: Int = 480): Bitmap? {
    val context = LocalContext.current.applicationContext
    if (layer?.picture == null) return null
    return key(layer, pending, limit) {
        produceState<Bitmap?>(null, layer, pending, limit) {
            value = withContext(ThemeImages.previews) {
                runCatching { layer.bitmap(context, pending, false, 1, 1, limit) }.getOrNull()
            }
        }.value
    }
}
