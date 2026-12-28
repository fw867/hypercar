package io.github.hypercar.carui

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.ComposeShader
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.hypercar.settings.AppThemeMode
import io.github.hypercar.ui.components.GlassLightSource
import io.github.hypercar.ui.components.glassOrNull
import io.github.hypercar.ui.components.liquidSurface
import io.github.hypercar.ui.theme.HyperCarTheme
import kotlin.math.roundToInt

/** Match the wallpaper's centred ContentScale.Crop in root pixels, including viewArea offsets. */
internal fun wallpaperCrop(sourceWidth: Int, sourceHeight: Int, bounds: DisplayRect): DisplayRect {
    val scale = maxOf(bounds.width.toFloat() / sourceWidth, bounds.height.toFloat() / sourceHeight)
    val w = (sourceWidth * scale).roundToInt()
    val h = (sourceHeight * scale).roundToInt()
    return DisplayRect(bounds.x + ((bounds.width - w) / 2f).roundToInt(),
        bounds.y + ((bounds.height - h) / 2f).roundToInt(), w, h)
}

@Composable
internal fun CarGlassTheme(bounds: DisplayRect, content: @Composable (Bitmap?, Boolean) -> Unit) {
    val receiver by CarReceiverUi.state.collectAsStateWithLifecycle()
    val dark = CarUiSettings.themeMode.isDark(receiver.effectiveUiNight, isSystemInDarkTheme())
    val context = LocalContext.current
    val desktop = remember { CarUiCaster.activeDesktop }
    LaunchedEffect(desktop) {
        PersonalWallpaper.prune(context.applicationContext)
        ThemeLibrary.prune(context.applicationContext)
    }
    val displayPack = remember(desktop.pack) { desktop.pack?.forRendering() }
    val layer = displayPack?.wallpaper?.layer(dark)
    val selection = CarUiSettings.wallpaper
    val custom = desktop.photo != null || layer != null
    var background by remember(desktop, bounds, selection, dark) {
        mutableStateOf((if (custom) null else CarWallpapers.cached(selection, dark)) to false)
    }
    LaunchedEffect(context, desktop, bounds, selection, dark) {
        if (background.first == null) background = withContext(Dispatchers.IO) {
            val photo = desktop.photo?.let { runCatching { PersonalWallpaper.load(context, it) }.getOrNull() }
            if (photo != null) return@withContext photo to false
            val themed = layer?.let { runCatching { it.bitmap(context, emptyMap(), dark, bounds.width, bounds.height, 2048) }.getOrNull() }
            if (themed != null) themed to (layer?.fill != null)
            else CarWallpapers.load(context, selection, dark) to false
        }
    }
    val (wallpaper, authoredFill) = background
    val lights = rememberFrost(wallpaper, bounds, remember(wallpaper) { glassSample(wallpaper, 64) })
    HyperCarTheme(if (dark) AppThemeMode.Dark else AppThemeMode.Light) {
        CompositionLocalProvider(LocalDesktopStyle provides desktop.style,
            LocalPanelPhase provides rememberCarLightPhase(),
            LocalDesktopPack provides displayPack) {
            GlassLightSource(lights, frosted = true) { content(wallpaper, authoredFill) }
        }
    }
}

// Sample a static bitmap once, never a live projection or the text drawn on top.
private fun glassSample(source: Bitmap?, maxSide: Int): Bitmap? =
    source?.takeUnless { it.isRecycled }?.let {
        val scale = minOf(1f, maxSide.toFloat() / maxOf(it.width, it.height))
        glassOrNull {
            Bitmap.createScaledBitmap(it, (it.width * scale).roundToInt().coerceAtLeast(1),
                (it.height * scale).roundToInt().coerceAtLeast(1), true)
        }
    }

// Some players mutate a Bitmap in place. Refresh the image, tint and shader together,
// even when createScaledBitmap returns the original small bitmap.
private class MusicCardArtwork(val cover: Bitmap) {
    val image = cover.asImageBitmap()
    val sample = glassSample(cover, 14)
}

// A session ending can remove the artwork, transport controls and expand button
// in one pass. Keep the first layout child stable instead of moving a keyed group
// in front of those siblings (Compose 1.7 can then remove an invalid node).
@Composable
internal fun BoxScope.MusicCardBackdrop(
    cover: Bitmap?, generation: Int, lyrics: Boolean, themeDark: Boolean,
): CoverContrast {
    // A player can recycle a cached cover without publishing a new generation.
    val liveCover = cover?.takeUnless { it.isRecycled }
    val artwork = remember(liveCover, generation) { liveCover?.let(::MusicCardArtwork) }
    val contrast = rememberCoverContrast(artwork, themeDark)
    Box(Modifier.matchParentSize()) {
        if (artwork != null) MusicCardGlass(artwork, lyrics, if (lyrics) themeDark else contrast.detailsDark)
    }
    return contrast
}

@Composable
private fun rememberFrost(source: Bitmap?, bounds: DisplayRect, frost: Bitmap?, identity: Any? = source): Shader? {
    return remember(identity, frost, bounds) {
        if (source == null || frost == null || bounds.width <= 0 || bounds.height <= 0) null else glassOrNull {
            val crop = wallpaperCrop(source.width, source.height, bounds)
            BitmapShader(frost, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                if (Build.VERSION.SDK_INT >= 33) setFilterMode(BitmapShader.FILTER_MODE_LINEAR)
                setLocalMatrix(Matrix().apply {
                    setRectToRect(RectF(0f, 0f, frost.width.toFloat(), frost.height.toFloat()),
                        RectF(crop.x.toFloat(), crop.y.toFloat(), crop.right.toFloat(), crop.bottom.toFloat()),
                        Matrix.ScaleToFit.FILL)
                })
            }
        }
    }
}

internal data class CoverContrast(val headerDark: Boolean, val detailsDark: Boolean)

// Only read the cached 14px sample. Ignore transparent areas and fall back to the
// car theme when no usable pixels are available.
internal fun coverContrast(pixels: IntArray, width: Int, height: Int, dark: Boolean): CoverContrast {
    fun regionDark(rows: IntRange, columns: IntRange): Boolean {
        var brightness = 0
        var count = 0
        for (y in rows) for (x in columns) {
            val pixel = pixels[y * width + x]
            if (pixel ushr 24 < 128) continue
            brightness += 54 * (pixel ushr 16 and 255) + 183 * (pixel ushr 8 and 255) + 19 * (pixel and 255)
            count++
        }
        return if (count == 0) dark else brightness < count * 256 * 128
    }
    return CoverContrast(
        regionDark(0..height / 6, 0..width / 2),
        regionDark(height / 2 until height, 0 until width),
    )
}

@Composable
private fun rememberCoverContrast(artwork: MusicCardArtwork?, dark: Boolean): CoverContrast = remember(artwork, dark) {
    artwork?.sample?.let {
        glassOrNull {
            val w = it.width
            val h = it.height
            val pixels = IntArray(w * h)
            val readable = if (it.config == Bitmap.Config.HARDWARE) it.copy(Bitmap.Config.ARGB_8888, false) else it
            readable.getPixels(pixels, 0, w, 0, 0, w, h)
            coverContrast(pixels, w, h, dark)
        }
    } ?: CoverContrast(dark, dark)
}

internal data class CoverBand(val clearEnd: Float, val titleStart: Float) {
    // Sample the same smoothstep curve for both shaders, once per layout.
    val stops = List(17) { i ->
        val t = i / 16f
        (clearEnd + (titleStart - clearEnd) * t) to (t * t * (3f - 2f * t))
    }
}

/** Keep the cover clear from the top edge. Short cards compress only the fade. */
internal fun coverBand(heightDp: Float, fontScale: Float): CoverBand? {
    // Padding, scrubber, gaps and buttons, then the title, artist and time rows.
    val title = heightDp - 115f - 66f * fontScale.coerceAtLeast(1f)
    if (title <= 0f) return null
    val fade = ((title - 50f) * .65f).coerceIn(title * .30f, title * .60f)
    return CoverBand((title - fade) / heightDp, title / heightDp)
}

/** Fade in the cover's frost without a full-size bitmap or an offscreen mask layer. */
private fun coverFrost(frost: Shader, height: Int, band: CoverBand) = ComposeShader(
    frost,
    LinearGradient(0f, 0f, 0f, height.toFloat(),
        IntArray(band.stops.size) { (96f * band.stops[it].second).toInt() shl 24 },
        FloatArray(band.stops.size) { band.stops[it].first }, Shader.TileMode.CLAMP),
    PorterDuff.Mode.DST_IN,
)

/** Keep a single cover sample and lens across lyric toggles. */
@Composable
private fun MusicCardGlass(artwork: MusicCardArtwork, lyrics: Boolean, dark: Boolean) {
    BoxWithConstraints(Modifier.fillMaxSize().graphicsLayer()) {
        // This subcomposition can run later, during layout.
        if (artwork.cover.isRecycled) return@BoxWithConstraints
        val bounds = DisplayRect(0, 0, constraints.maxWidth, constraints.maxHeight)
        val lights = rememberFrost(artwork.cover, bounds, artwork.sample, artwork)
        if (lights == null && lyrics) {
            Box(Modifier.fillMaxSize().carGlass(22.dp, CarGlass.Page))
            return@BoxWithConstraints
        }
        val height = maxHeight.value
        val scale = LocalDensity.current.fontScale
        val band = if (lyrics) null else remember(height, scale) { coverBand(height, scale) }
        val frost = remember(lights, bounds.height, band) {
            lights?.let { glassOrNull { ShaderBrush(if (band == null) it else coverFrost(it, bounds.height, band)) } }
        }
        if (band != null && !artwork.cover.isRecycled) {
            Image(artwork.image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
        GlassLightSource(lights, frosted = false) {
            val tint = if (band != null) Color.Transparent else if (dark) Color(0xBB071121) else Color(0xBDF0F7FF)
            val style = LocalDesktopStyle.current
            val prism = style == DesktopStyle.CRYSTAL
            val rim = if (prism) Color(0xCECBC1FF) else if (dark) Color(0x6076C4DF) else Color(0x99E2F6FF)
            val base = if (frost == null) Modifier else Modifier.background(frost)
            Box(Modifier.fillMaxSize().then(base).liquidSurface(style.radius(22.dp), tint, rim, localLight = true)
                .drawWithCache {
                    val tone = if (prism) style.palette(dark).panel else if (dark) Color(0xFF081424) else Color(0xFFF0F7FF)
                    val veil = if (band == null) null else Brush.verticalGradient(
                        *band.stops.map { (position, amount) ->
                            position to tone.copy(alpha = (if (prism) .62f else .34f) * amount)
                        }.toTypedArray(),
                        1f to tone.copy(alpha = if (prism) .82f else .44f),
                    )
                    val light = Brush.linearGradient(
                        0f to Color.White.copy(alpha = if (band != null) 0f else if (dark) .09f else .28f),
                        .38f to Color.Transparent, .74f to Color.Transparent,
                        1f to when {
                            band != null -> if (dark) Color(0x20091429) else Color(0x28E8F6FF)
                            dark -> Color(0x50091429)
                            else -> Color(0x70E8F6FF)
                        },
                    )
                    onDrawBehind {
                        if (veil != null) drawRect(veil)
                        drawRect(light)
                    }
                })
        }
    }
}

/** Two soft pools of ink spread once with the incoming line. */
internal fun Modifier.lyricWash(dark: Boolean) = drawWithCache {
    val radius = (size.width * .46f).coerceAtLeast(1f)
    val left = Offset(size.width * .42f, size.height * .56f)
    val right = Offset(size.width * .67f, size.height * .45f)
    val teal = if (dark) Color(0x426CDFEB) else Color(0x3027919D)
    val blue = if (dark) Color(0x35568DFF) else Color(0x253665BB)
    val a = Brush.radialGradient(listOf(teal, teal.copy(alpha = 0f)), left, radius)
    val b = Brush.radialGradient(listOf(blue, blue.copy(alpha = 0f)), right, radius * .65f)
    onDrawBehind {
        scale(1f, size.height * .48f / radius) {
            drawCircle(a, radius, left)
            drawCircle(b, radius * .65f, right)
        }
    }
}

internal enum class CarGlass { Dock, Page, Group, Control, Selected, Popup, MapBadge }

@Composable
internal fun Modifier.carGlass(radius: Dp, style: CarGlass): Modifier {
    val dark = CarDark
    val theme = LocalDesktopStyle.current
    val colors = CarColors
    val corner = theme.radius(radius)
    val tint = when (style) {
        CarGlass.Dock -> colors.dock
        CarGlass.Page -> colors.panel
        CarGlass.Group -> if (dark) Color(0x69324360) else Color(0x8CFFFFFF)
        CarGlass.Control -> if (dark) Color(0x98202C40) else Color(0xA8FFFFFF)
        CarGlass.Selected -> CarAccent.copy(alpha = if (dark) .22f else .13f)
        CarGlass.Popup -> if (theme != DesktopStyle.LIQUID) colors.panel.copy(alpha = .96f)
            else if (dark) Color(0xED101C2E) else Color(0xEEF5FAFF)
        CarGlass.MapBadge -> if (theme != DesktopStyle.LIQUID) colors.panel
            else if (dark) Color(0xBA101C2E) else Color(0xB8F5FAFF)
    }
    val fixed = style == CarGlass.Dock || style == CarGlass.Page
    val rim = if (style == CarGlass.Selected) CarAccent.copy(alpha = .70f)
        else if (theme != DesktopStyle.LIQUID) colors.accent.copy(alpha = .20f)
        else if (dark) Color(0x525CAFFF) else Color(0x596C97C6)
    if (theme == DesktopStyle.MINIMAL) {
        val shape = RoundedCornerShape(corner)
        return clip(shape).background(tint).border(1.dp, rim, shape)
    }
    val glass = liquidSurface(corner, tint, rim, frosted = fixed,
        refract = fixed || style == CarGlass.Popup || style == CarGlass.MapBadge)
    return when {
        theme == DesktopStyle.CRYSTAL && (fixed || style == CarGlass.MapBadge) -> glass.prismEdge(corner)
        style == CarGlass.Dock && !dark -> glass.dayDockCrystal(corner)
        else -> glass
    }
}

internal fun Modifier.prismEdge(radius: Dp): Modifier = drawWithCache {
    val edge = Brush.linearGradient(listOf(Color.White, Color(0x8494EFFF), Color(0x40A594FF),
        Color(0xC9E5DCFF), Color.White))
    val glint = Brush.linearGradient(0f to Color(0x2C93DCFF), .23f to Color.Transparent,
        .24f to Color(0x12FFFFFF), .49f to Color.Transparent, 1f to Color(0x31AC8AFF))
    val stroke = androidx.compose.ui.graphics.drawscope.Stroke(3.dp.toPx())
    val corner = androidx.compose.ui.geometry.CornerRadius(radius.toPx())
    onDrawWithContent {
        drawRect(glint)
        drawContent()
        drawRoundRect(edge, cornerRadius = corner, style = stroke)
    }
}

/** Outline only. Keep live map pixels and application icons unfiltered. */
@Composable
internal fun Modifier.carGlassFrame(radius: Dp, gloss: Boolean = false): Modifier {
    val theme = LocalDesktopStyle.current
    val shape = RoundedCornerShape(theme.radius(radius))
    if (theme == DesktopStyle.MINIMAL) return clip(shape)
    val dark = CarDark
    val edge = remember(dark) {
        Brush.linearGradient(listOf(Color.White.copy(alpha = if (dark) .60f else .94f),
            Color(0x4A8EC7FF), Color(0x6E9FA8FF), Color(0xB8FFFFFF)))
    }
    return clip(shape).border(1.dp, edge, shape).then(if (!gloss) Modifier else Modifier.drawWithCache {
        val shine = Brush.verticalGradient(
            listOf(Color.White.copy(alpha = if (dark) .28f else .38f), Color.Transparent),
            endY = size.height * .48f,
        )
        val bottomShade = Brush.verticalGradient(
            listOf(Color.Transparent, Color.Black.copy(alpha = if (dark) .20f else .08f)),
            startY = size.height * .68f,
        )
        onDrawWithContent {
            drawContent()
            drawRect(shine)
            drawRect(bottomShade)
        }
    })
}
