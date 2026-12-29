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

private fun PanelMaterial.sheen(area: Size): Brush {
    val (a, b) = axis(area, angle)
    return Brush.linearGradient(listOf(Color.White.copy(alpha = highlight), Color.Transparent), a, b)
}

/** Created in drawWithCache on the head unit. The phone preview uses the same fills and rim. */
internal class PanelPaint(private val spec: PanelMaterial, private val area: Size, dark: Boolean,
    radius: Int, unit: Float) {
    private val corner = CornerRadius(min(radius * unit, area.minDimension / 2))
    private val background = spec.background.brush(area, dark)
    private val border = spec.border?.brush(area, dark)
    private val edge = Stroke(spec.width * unit * 2)
    private val sheen = if (spec.highlight > 0 && spec.motion != "pulse") spec.sheen(area) else null
    private val glow = if (spec.glow != null) List(4) { Stroke(spec.glowRadius * unit * (it + 1) / 2) } else emptyList()
    private val shadow = if (spec.shadow > 0) List(3) { Stroke(spec.shadow * unit * (it + 1) / 1.5f) } else emptyList()
    fun behind(scope: DrawScope) = with(scope) {
        drawRoundRect(background, size = area, cornerRadius = corner)
        sheen?.let { drawRoundRect(it, size = area, cornerRadius = corner) }
        when (spec.texture) {
            "grain" -> drawRoundRect(fine, size = area, cornerRadius = corner)
            "brushed" -> drawRoundRect(stripes, size = area, cornerRadius = corner)
        }
        for (stroke in shadow) drawRoundRect(Color.Black, size = area, cornerRadius = corner, style = stroke, alpha = .055f)
        if (spec.glow != null) for (stroke in glow)
            drawRoundRect(spec.glow, size = area, cornerRadius = corner, style = stroke, alpha = .11f)
    }

    fun rim(scope: DrawScope) {
        if (border != null && spec.width > 0f)
            scope.drawRoundRect(border, size = area, cornerRadius = corner, style = edge)
    }
}

// A changing phase invalidates just the highlight's display list. The clipped
// background and the nested text, vector paths and controls keep their recordings.
internal data class SweepAxis(val vertical: Boolean, val length: Float, val width: Float) {
    fun offset(t: Float) = t * (length + width) - width
}

internal fun sweepAxis(w: Float, h: Float, percent: Int): SweepAxis {
    val length = max(w, h)
    return SweepAxis(h > w, length, length * percent / 100f)
}

private fun Modifier.panelMotion(spec: PanelMaterial, phase: FloatState) =
    graphicsLayer().drawWithCache {
        if (size.isEmpty()) return@drawWithCache onDrawBehind {}
        val sweep = if (spec.motion == "sweep") sweepAxis(size.width, size.height, spec.sweepWidth) else null
        val brush = when {
            sweep != null -> Brush.linearGradient(listOf(Color.Transparent, Color.White.copy(spec.sweepIntensity), Color.Transparent),
                Offset.Zero, if (sweep.vertical) Offset(0f, sweep.width) else Offset(sweep.width, 0f))
            spec.highlight > 0f -> spec.sheen(size)
            else -> SolidColor(Color.White.copy(.12f))
        }
        onDrawBehind {
            val t = (phase.floatValue * spec.speed) % 1f
            if (sweep != null) {
                val shift = sweep.offset(t)
                if (sweep.vertical) translate(top = shift) { drawRect(brush, size = Size(size.width, sweep.width)) }
                else translate(left = shift) { drawRect(brush, size = Size(sweep.width, size.height)) }
            } else {
                drawRect(brush, alpha = (.5 - .5 * cos(t * 2 * PI)).toFloat())
            }
        }
    }.graphicsLayer()

@Composable
internal fun Modifier.materialSurface(spec: PanelMaterial, radius: Int, frameOnly: Boolean): Modifier {
    val dark = CarDark
    if (frameOnly) {
        // Map/app textures own their pixels. Do not prepare glass, motion or background brushes.
        val clipped = clip(RoundedCornerShape(radius.dp))
        val rim = spec.border ?: return clipped
        if (spec.width <= 0f) return clipped
        return clipped.drawWithCache {
            if (size.isEmpty()) return@drawWithCache onDrawBehind {}
            val brush = rim.brush(size, dark)
            val stroke = Stroke(spec.width * density * 2)
            val corner = CornerRadius(min(radius * density, size.minDimension / 2))
            onDrawWithContent {
                drawContent()
                drawRoundRect(brush, cornerRadius = corner, style = stroke)
            }
        }
    }
    val surface = if (spec.blur > 0 || spec.refraction > 0f)
        liquidSurface(radius.dp, Color.Transparent, Color.Transparent, frosted = spec.blur > 0,
            refract = spec.refraction > 0f, frostAlpha = spec.blur / 32f, refractionStrength = spec.refraction,
            opticsOnly = true)
    else clip(RoundedCornerShape(radius.dp))
    val panel = surface.drawWithCache {
        val paint = if (size.isEmpty()) null else PanelPaint(spec, size, dark, radius, density)
        onDrawWithContent {
            paint?.behind(this)
            drawContent()
            paint?.rim(this)
        }
    }
    return if (spec.motion == null || spec.motion == "sweep" && spec.sweepIntensity == 0f) panel
        else panel.panelMotion(spec, panelLightPhase())
}
