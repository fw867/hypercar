package io.github.hypercar.carui

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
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
    // Only sample the built-in wallpaper. The map and media textures never enter the blur pass.
    val frost = remember(wallpaper) {
        wallpaper?.let {
            val scale = minOf(1f, 64f / maxOf(it.width, it.height))
            glassOrNull {
                Bitmap.createScaledBitmap(it, (it.width * scale).roundToInt().coerceAtLeast(1),
                    (it.height * scale).roundToInt().coerceAtLeast(1), true)
            }
        }
    }
    val lights = remember(wallpaper, frost, bounds) {
        if (wallpaper == null || frost == null || bounds.width <= 0 || bounds.height <= 0) null else glassOrNull {
            val crop = wallpaperCrop(wallpaper.width, wallpaper.height, bounds)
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
    HyperCarTheme(if (dark) AppThemeMode.Dark else AppThemeMode.Light) {
        GlassLightSource(lights, frosted = true) { content(wallpaper) }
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
