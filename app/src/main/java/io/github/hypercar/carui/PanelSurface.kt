package io.github.hypercar.carui

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Shader
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.dp
import io.github.hypercar.ui.components.liquidSurface
import kotlin.math.*

internal val LocalPanelPhase = staticCompositionLocalOf<FloatState> { mutableFloatStateOf(0f) }

private fun axis(size: Size, angle: Int): Pair<Offset, Offset> {
    val a = Math.toRadians(angle.toDouble())
    val dir = Offset(cos(a).toFloat(), sin(a).toFloat())
    val span = dir * ((abs(dir.x) * size.width + abs(dir.y) * size.height) * .5f)
    val middle = Offset(size.width / 2, size.height / 2)
    return (middle - span) to (middle + span)
}

internal fun ThemeFill.brush(size: Size, dark: Boolean): Brush {
    val palette = (if (dark) night else colors).map { it.copy(alpha = it.alpha * opacity / 100f) }
    return when (type) {
        "solid" -> SolidColor(palette.first())
        "radial" -> Brush.radialGradient(palette, Offset(size.width * centerX / 100, size.height * centerY / 100),
            (size.maxDimension * radius / 100).coerceAtLeast(1f))
        else -> {
            val (a, b) = axis(size, angle)
            Brush.linearGradient(palette, a, b)
        }
    }
}

// Two tiny immutable tiles. No per-frame noise generation or framebuffer readback.
private fun grain(stripes: Boolean): Brush {
    val random = kotlin.random.Random(7)
    val pixels = IntArray(64 * 64)
    for (i in pixels.indices) {
        pixels[i] = if (stripes && i % 64 != 0) pixels[i - 1] else
            (random.nextInt(22) shl 24) or (if (random.nextBoolean()) 0xffffff else 0)
    }
    val bitmap = Bitmap.createBitmap(pixels, 64, 64, Bitmap.Config.ARGB_8888)
    return ShaderBrush(BitmapShader(bitmap, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT))
}
private val fine by lazy { grain(false) }
private val stripes by lazy { grain(true) }

/** Created in drawWithCache on the head unit. The phone preview uses the same fills and rim. */
internal class PanelPaint(private val spec: PanelMaterial, private val area: Size, dark: Boolean,
    radius: Int, unit: Float) {
    private val corner = CornerRadius(min(radius * unit, area.minDimension / 2))
    private val background = spec.background.brush(area, dark)
    private val border = spec.border?.brush(area, dark)
    private val edge = Stroke(spec.width * unit * 2)
    private val sheen = if (spec.highlight > 0) {
        val (a, b) = axis(area, spec.angle)
        Brush.linearGradient(listOf(Color.White.copy(alpha = spec.highlight), Color.Transparent), a, b)
    } else null
    private val glow = if (spec.glow != null) List(4) { Stroke(spec.glowRadius * unit * (it + 1) / 2) } else emptyList()
    private val shadow = if (spec.shadow > 0) List(3) { Stroke(spec.shadow * unit * (it + 1) / 1.5f) } else emptyList()
    private val sweep = if (spec.motion == "sweep") Brush.linearGradient(
        listOf(Color.Transparent, Color.White.copy(.13f), Color.Transparent),
        Offset.Zero, Offset(area.width * .38f, area.height * .08f)) else null

    fun behind(scope: DrawScope, phase: Float = 0f) = with(scope) {
        drawRoundRect(background, size = area, cornerRadius = corner)
        val t = (phase * spec.speed) % 1f
        val pulse = if (spec.motion == "pulse") (.5 - .5 * cos(t * 2 * PI)).toFloat() else 1f
        sheen?.let { drawRoundRect(it, size = area, cornerRadius = corner, alpha = pulse) }
        if (spec.motion == "pulse" && sheen == null)
            drawRoundRect(Color.White, size = area, cornerRadius = corner, alpha = pulse * .12f)
        when (spec.texture) {
            "grain" -> drawRoundRect(fine, size = area, cornerRadius = corner)
            "brushed" -> drawRoundRect(stripes, size = area, cornerRadius = corner)
        }
        if (sweep != null) translate(left = area.width * (t * 2 - .65f)) { drawRect(sweep, size = area) }
        for (stroke in shadow) drawRoundRect(Color.Black, size = area, cornerRadius = corner, style = stroke, alpha = .055f)
        if (spec.glow != null) for (stroke in glow)
            drawRoundRect(spec.glow, size = area, cornerRadius = corner, style = stroke, alpha = .11f)
    }

    fun rim(scope: DrawScope) {
        if (border != null && spec.width > 0f)
            scope.drawRoundRect(border, size = area, cornerRadius = corner, style = edge)
    }
}

@Composable
internal fun Modifier.materialSurface(spec: PanelMaterial, radius: Int, frameOnly: Boolean): Modifier {
    val dark = CarDark
    val phase = LocalPanelPhase.current
    val surface = if (!frameOnly && (spec.blur > 0 || spec.refraction > 0f))
        liquidSurface(radius.dp, Color.Transparent, Color.Transparent, frosted = spec.blur > 0,
            refract = spec.refraction > 0f, frostAlpha = spec.blur / 32f, refractionStrength = spec.refraction,
            opticsOnly = true)
    else clip(RoundedCornerShape(radius.dp))
    return surface.drawWithCache {
        val paint = if (size.isEmpty()) null else PanelPaint(spec, size, dark, radius, density)
        onDrawWithContent {
            if (!frameOnly) paint?.behind(this, if (spec.motion == null) 0f else phase.floatValue)
            drawContent()
            paint?.rim(this)
        }
    }
}
