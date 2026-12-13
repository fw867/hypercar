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
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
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
internal fun CarGlassTheme(bounds: DisplayRect, content: @Composable (Bitmap?) -> Unit) {
    val receiver by CarReceiverUi.state.collectAsStateWithLifecycle()
    val dark = CarUiSettings.themeMode.isDark(receiver.effectiveUiNight, isSystemInDarkTheme())
    val context = LocalContext.current
    val selection = CarUiSettings.wallpaper
    val wallpaper = remember(context, selection, dark) { CarWallpapers.load(context, selection, dark) }
    val lights = rememberFrost(wallpaper, bounds, 64)
    HyperCarTheme(if (dark) AppThemeMode.Dark else AppThemeMode.Light) {
        GlassLightSource(lights, frosted = true) { content(wallpaper) }
    }
}

// Sample a static bitmap once, never a live projection or the text drawn on top.
@Composable
private fun rememberFrost(source: Bitmap?, bounds: DisplayRect, maxSide: Int): Shader? {
    val frost = remember(source, maxSide) {
        source?.takeUnless { it.isRecycled }?.let {
            val scale = minOf(1f, maxSide.toFloat() / maxOf(it.width, it.height))
            glassOrNull {
                Bitmap.createScaledBitmap(it, (it.width * scale).roundToInt().coerceAtLeast(1),
                    (it.height * scale).roundToInt().coerceAtLeast(1), true)
            }
        }
    }
    return remember(source, frost, bounds) {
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

internal data class CoverBand(val headerEnd: Float, val titleStart: Float) {
    val clearStart = headerEnd + (titleStart - headerEnd) * .30f
    val clearEnd = headerEnd + (titleStart - headerEnd) * .55f
}

/** Protect the fixed controls and the text rows, even on a short card or with larger fonts. */
internal fun coverBand(heightDp: Float, fontScale: Float): CoverBand? {
    val header = 50f
    // Padding, scrubber, gaps and buttons, then the title, artist and time rows.
    val title = heightDp - 115f - 66f * fontScale.coerceAtLeast(1f)
    if (title <= header + 24f) return null
    return CoverBand(header / heightDp, title / heightDp)
}

/** Fade in the cover's frost without a full-size bitmap or an offscreen mask layer. */
private fun coverFrost(frost: Shader, height: Int, band: CoverBand) = ComposeShader(
    frost,
    LinearGradient(0f, height * band.clearEnd, 0f, height * band.titleStart,
        android.graphics.Color.TRANSPARENT, android.graphics.Color.BLACK, Shader.TileMode.CLAMP),
    PorterDuff.Mode.DST_IN,
)

/** Keep a single cover sample and lens across lyric toggles. */
@Composable
internal fun MusicCardGlass(cover: Bitmap, lyrics: Boolean) {
    val dark = CarDark
    BoxWithConstraints(Modifier.fillMaxSize().graphicsLayer()) {
        val bounds = DisplayRect(0, 0, constraints.maxWidth, constraints.maxHeight)
        val lights = rememberFrost(cover, bounds, 14)
        if (lights == null && lyrics) {
            Box(Modifier.fillMaxSize().carGlass(22.dp, CarGlass.Page))
            return@BoxWithConstraints
        }
        val band = if (lyrics) null else coverBand(maxHeight.value, LocalDensity.current.fontScale)
        val frost = remember(lights, bounds.height, band) {
            lights?.let { glassOrNull { ShaderBrush(if (band == null) it else coverFrost(it, bounds.height, band)) } }
        }
        if (band != null && !cover.isRecycled) {
            Image(cover.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
        GlassLightSource(lights, frosted = false) {
            val tint = if (band != null) Color.Transparent else if (dark) Color(0xBB071121) else Color(0xBDF0F7FF)
            val rim = if (dark) Color(0x6076C4DF) else Color(0x99E2F6FF)
            val base = if (frost == null) Modifier else Modifier.background(frost)
            Box(Modifier.fillMaxSize().then(base).liquidSurface(22.dp, tint, rim, localLight = true)
                .drawWithCache {
                    val tone = if (dark) Color(0xFF081424) else Color(0xFFF0F7FF)
                    val veil = if (band == null) null else Brush.verticalGradient(
                        0f to tone.copy(alpha = .74f),
                        band.headerEnd to tone.copy(alpha = .69f),
                        band.clearStart to tone.copy(alpha = .04f),
                        band.clearEnd to tone.copy(alpha = .02f),
                        band.titleStart to tone.copy(alpha = .72f),
                        1f to tone.copy(alpha = .78f),
                    )
                    val light = Brush.linearGradient(
                        0f to Color.White.copy(alpha = if (dark) .09f else if (lyrics) .28f else .14f),
                        .38f to Color.Transparent, .74f to Color.Transparent,
                        1f to if (dark) Color(0x50091429) else Color(0x70E8F6FF),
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

internal enum class CarGlass { Dock, Page, Group, Control, Selected, Popup }

@Composable
internal fun Modifier.carGlass(radius: Dp, style: CarGlass): Modifier {
    val dark = CarDark
    val tint = when (style) {
        CarGlass.Dock -> if (dark) Color(0xA00A1326) else Color(0xA8F6FAFF)
        CarGlass.Page -> if (dark) Color(0xBC0B1426) else Color(0xB8F4F9FF)
        CarGlass.Group -> if (dark) Color(0x69324360) else Color(0x8CFFFFFF)
        CarGlass.Control -> if (dark) Color(0x98202C40) else Color(0xA8FFFFFF)
        CarGlass.Selected -> CarAccent.copy(alpha = if (dark) .22f else .13f)
        CarGlass.Popup -> if (dark) Color(0xED101C2E) else Color(0xEEF5FAFF)
    }
    val fixed = style == CarGlass.Dock || style == CarGlass.Page
    val rim = if (style == CarGlass.Selected) CarAccent.copy(alpha = .70f)
        else if (dark) Color(0x525CAFFF) else Color(0x596C97C6)
    return liquidSurface(radius, tint, rim, frosted = fixed, refract = fixed || style == CarGlass.Popup)
}

/** Outline only. Keep live map pixels and application icons unfiltered. */
@Composable
internal fun Modifier.carGlassFrame(radius: Dp, gloss: Boolean = false): Modifier {
    val shape = RoundedCornerShape(radius)
    val dark = CarDark
    val edge = remember(dark) {
        Brush.linearGradient(listOf(Color.White.copy(alpha = if (dark) .54f else .90f),
            Color(0x408EC7FF), Color(0x669FA8FF), Color(0xAAFFFFFF)))
    }
    return clip(shape).border(1.dp, edge, shape).then(if (!gloss) Modifier else Modifier.drawWithCache {
        val shine = Brush.verticalGradient(listOf(Color(0x44FFFFFF), Color.Transparent), endY = size.height * .55f)
        onDrawWithContent {
            drawContent()
            drawRect(shine)
        }
    })
}
