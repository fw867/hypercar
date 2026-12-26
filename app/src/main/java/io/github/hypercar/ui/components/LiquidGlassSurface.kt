package io.github.hypercar.ui.components

import android.graphics.Canvas
import android.graphics.ComposeShader
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.hypercar.ui.theme.LocalAppPalette

private fun interface Refraction {
    fun draw(canvas: Canvas, origin: Offset, size: Size, radius: Float, strength: Float)
}

private val LocalRefraction = staticCompositionLocalOf<Refraction?> { null }
private val LocalFrost = staticCompositionLocalOf<ShaderBrush?> { null }

@Composable
internal fun GlassLightSource(lights: Shader?, frosted: Boolean, content: @Composable () -> Unit) {
    val dark = LocalAppPalette.current.dark
    val hardware = LocalView.current.isHardwareAccelerated
    val refraction = remember(lights, hardware, dark) {
        if (lights != null && Build.VERSION.SDK_INT >= 33 && useGlassShaders(Build.VERSION.SDK_INT, hardware)) {
            glassOrNull { glassRefraction(lights, dark) }
        } else null
    }
    val frost = remember(lights, frosted) { if (frosted && lights != null) ShaderBrush(lights) else null }
    CompositionLocalProvider(LocalRefraction provides refraction, LocalFrost provides frost, content = content)
}

/** Share the same soft lights between the page and its glass surfaces. Never sample
 * the page's content layer here: it already contains the panels and their text. */
@Composable
internal fun GlassLighting(content: @Composable () -> Unit) {
    val dark = LocalAppPalette.current.dark
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val width = constraints.maxWidth.toFloat()
        val height = constraints.maxHeight.toFloat()
        val lights = remember(width, height, dark) {
            fun light(x: Float, y: Float, radius: Float, color: Int) = RadialGradient(
                x * width, y * height, (radius * minOf(width, height)).coerceAtLeast(1f),
                color, color and 0x00ffffff, Shader.TileMode.CLAMP,
            )
            ComposeShader(
                ComposeShader(
                    light(0.04f, 0.12f, 0.88f, if (dark) 0x38105DCC else 0x594CB7FF),
                    light(0.98f, 0.45f, 0.78f, if (dark) 0x404F34BB else 0x489A85FF),
                    PorterDuff.Mode.SRC_OVER,
                ),
                light(0.12f, 0.88f, 0.82f, if (dark) 0x2913AAAD else 0x452DDACB),
                PorterDuff.Mode.SRC_OVER,
            )
        }
        Box(Modifier.fillMaxSize().background(remember(lights) { ShaderBrush(lights) }))
        GlassLightSource(lights, frosted = false, content)
    }
}

@RequiresApi(33)
private fun glassRefraction(lights: Shader, dark: Boolean): Refraction {
    val shader = RuntimeShader(SURFACE_SHADER).apply {
        setInputShader("lights", lights)
        setFloatUniform("shineScale", if (dark) 0.50f else 1f)
    }
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    var usable = true
    // Canvas records the shader uniforms with each draw. No per-card offscreen buffer.
    return Refraction { canvas, origin, size, radius, strength ->
        if (usable) {
            usable = glassOrNull {
                shader.setFloatUniform("origin", origin.x, origin.y)
                shader.setFloatUniform("extent", size.width, size.height)
                shader.setFloatUniform("radius", radius)
                shader.setFloatUniform("strength", strength)
                paint.shader = shader
                // The centre already shows the page lighting through the tint. Shade
                // just the curved rim, especially on panels taller than the screen.
                val inset = radius * 0.32f
                paint.strokeWidth = inset * 2
                canvas.drawRoundRect(inset, inset, size.width - inset, size.height - inset,
                    radius - inset, radius - inset, paint)
            } != null
        }
    }
}

/** A soft highlight and rim remain visible even without runtime shaders. */
@Composable
internal fun Modifier.liquidSurface(
    radius: Dp,
    tint: Color,
    rim: Color,
    stroke: Dp = 1.dp,
    frosted: Boolean = false,
    refract: Boolean = true,
    localLight: Boolean = false,
    frostAlpha: Float = 1f,
    refractionStrength: Float = 1f,
    opticsOnly: Boolean = false,
): Modifier {
    val lens = if (refract) LocalRefraction.current else null
    val frost = if (frosted) LocalFrost.current else null
    val origin = remember(localLight) { mutableStateOf(if (localLight) Offset.Zero else Offset.Unspecified) }
    val sampleStep = with(LocalDensity.current) { 12.dp.toPx() }
    val dark = LocalAppPalette.current.dark
    val shape = RoundedCornerShape(radius)
    val highlight = Color.White.copy(alpha = if (dark) 0.18f else 0.76f)
    val border = remember(rim, highlight) {
        Brush.verticalGradient(listOf(highlight, rim, rim.copy(alpha = rim.alpha * 0.6f), highlight))
    }
    return clip(shape)
        .then(if (localLight || (lens == null && frost == null)) Modifier else Modifier.onGloballyPositioned {
            // Only the soft, screen-sized light field needs an origin. Small scroll
            // deltas should not invalidate every nested control on every frame.
            val position = it.positionInRoot()
            val previous = origin.value
            if (!previous.isSpecified || frost != null || (position - previous).getDistanceSquared() >= sampleStep * sampleStep) {
                origin.value = position
            }
        })
        .drawWithCache {
            val r = minOf(radius.toPx(), size.minDimension / 2f)
            val sheen = Brush.verticalGradient(
                listOf(Color.White.copy(alpha = if (dark) 0.085f else 0.22f), Color.Transparent),
                endY = (r * 1.15f).coerceAtLeast(1f),
            )
            onDrawBehind {
                if (frost != null && origin.value.isSpecified) {
                    val pos = origin.value
                    // The shader uses root coordinates. Keep the panel's local extent:
                    // drawRect's default size would subtract the root offset again.
                    withTransform({ translate(-pos.x, -pos.y) }) {
                        drawRect(frost, topLeft = pos, size = size, alpha = frostAlpha)
                    }
                }
                if (r > 0f && lens != null && origin.value.isSpecified &&
                    drawContext.canvas.nativeCanvas.isHardwareAccelerated) {
                    lens.draw(drawContext.canvas.nativeCanvas, origin.value, size, r, refractionStrength)
                }
                if (!opticsOnly) {
                    drawRect(tint)
                    drawRect(sheen)
                }
            }
        }
        .then(if (opticsOnly) Modifier else Modifier.border(stroke, border, shape))
}

@Composable
internal fun GlassSwitch(checked: Boolean, onCheckedChange: ((Boolean) -> Unit)?, enabled: Boolean = true) {
    val p = LocalAppPalette.current
    Switch(
        checked = checked,
        enabled = enabled,
        onCheckedChange = onCheckedChange,
        colors = SwitchDefaults.colors(
            checkedTrackColor = p.accent.copy(alpha = 0.82f),
            checkedBorderColor = p.accent,
            checkedThumbColor = p.onAccent,
            uncheckedTrackColor = p.secondaryText.copy(alpha = 0.18f),
            uncheckedBorderColor = p.secondaryText.copy(alpha = 0.56f),
            uncheckedThumbColor = p.secondaryText,
        ),
        thumbContent = {
            Box(Modifier.size(SwitchDefaults.IconSize).background(
                Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.52f), Color.Transparent)), CircleShape,
            ))
        },
    )
}

private const val SURFACE_SHADER = """
uniform shader lights;
uniform float2 origin;
uniform float2 extent;
uniform float radius;
uniform float shineScale;
uniform float strength;

half4 main(float2 xy) {
    float2 halfSize = extent * 0.5;
    float2 p = xy - halfSize;
    float2 q = abs(p) - (halfSize - float2(radius));
    float2 corner = max(q, float2(0.0));
    float cornerLen = length(corner);
    float d = cornerLen + min(max(q.x, q.y), 0.0) - radius;
    float dist = max(-d, 0.0);
    float edge = 1.0 - smoothstep(0.0, radius * 0.68, dist);
    float2 edgeNormal = (q.x > q.y) ? float2(sign(p.x), 0.0) : float2(0.0, sign(p.y));
    float2 normal = (cornerLen > 0.001) ? (sign(p) * corner / cornerLen) : edgeNormal;
    half4 c = lights.eval(origin + xy - normal * radius * edge * edge * 1.6 * strength);
    float keySpec = max(dot(normal, float2(-0.55, -0.84)), 0.0);
    float bounceSpec = max(dot(normal, float2(0.55, 0.84)), 0.0);
    half shine = half(shineScale * (0.08 + 0.34 * keySpec + 0.12 * bounceSpec));
    return mix(c, half4(1.0), shine) * half(edge * strength);
}
"""
