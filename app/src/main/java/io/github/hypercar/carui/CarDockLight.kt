package io.github.hypercar.carui

import android.animation.ValueAnimator
import android.os.SystemClock
import android.view.ViewTreeObserver
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.math.PI
import kotlin.math.sin

internal val DayDockTint = Color(0x94C0DFF6)
internal val DayDockAccent = Color(0xFF10419C)

internal fun dockBatteryColor(level: Int, charging: Boolean, dark: Boolean): Color = when {
    !charging && level <= 15 -> if (dark) Color(0xFFEF4444) else Color(0xFF88061B)
    !charging && level <= 40 -> if (dark) Color(0xFFF59E0B) else Color(0xFF682E00)
    else -> if (dark) Color(0xFF34D399) else Color(0xFF004833)
}

// Across the short axis: sunlit lip, clear face, then the deeper blue return edge.
// Keep the face light enough for the clock even over the darkest part of a wallpaper.
internal val DayDockFace = arrayOf(
    0f to Color(0xF5FFFFFF),
    .028f to Color(0x804878A1),
    .072f to Color(0x85D0F9FF),
    .155f to Color(0x82FFFFFF),
    .36f to Color(0x43FFFFFF),
    .68f to Color(0x40F5FFFF),
    .91f to Color(0x3AC1E2F8),
    .95f to Color(0x80376590),
    .975f to Color(0xA490EAFF),
    1f to Color(0xEBFFFFFF),
)

/** Static optics stay with the wallpaper, outside the moving lights' display list.
 * The existing liquidSurface clip follows the receiver's actual corner radius. */
internal fun Modifier.dayDockCrystal(radius: Dp): Modifier = drawWithCache {
    val depth = size.minDimension
    if (depth <= 0f) return@drawWithCache onDrawBehind {}
    val horizontal = size.width > size.height
    fun point(along: Float, across: Float) =
        if (horizontal) Offset(along, across) else Offset(across, along)
    val cross = point(0f, depth)
    val face = Brush.linearGradient(*DayDockFace, start = Offset.Zero, end = cross)
    // Project the opposite corner onto the gradient axis for a consistent angle
    // on both the side rail and an ultra-wide bottom dock.
    val slope = .7f
    val travel = (size.maxDimension + depth * slope) / (1f + slope * slope)
    val sky = Brush.linearGradient(
        0f to Color(0x30FFFFFF), .18f to Color(0x00FFFFFF),
        .32f to Color(0x16FFFFFF), .335f to Color(0x60FFFFFF),
        .48f to Color(0x00FFFFFF), .71f to Color(0x00FFFFFF),
        .87f to Color(0x38F1FFFF), 1f to Color(0x00FFFFFF),
        start = Offset.Zero, end = point(travel, travel * slope),
    )
    val rim = Brush.linearGradient(
        0f to Color.White, .31f to Color(0x4FFFFFFF), .61f to Color(0x265B99B4),
        .9f to Color(0xE3F8FFFF), 1f to Color.White, start = Offset.Zero, end = cross,
    )
    val r = minOf(radius.toPx(), depth / 2f)
    val inset = minOf(3.dp.toPx(), r * .22f)
    val inner = Size(size.width - 2 * inset, size.height - 2 * inset)
    val line = Stroke(minOf(1.3.dp.toPx(), inset))
    val bevel = Stroke(inset * 2f)
    val corner = CornerRadius(r - inset)
    val origin = Offset(inset, inset)
    onDrawBehind {
        drawRect(face)
        drawRect(sky)
        drawRoundRect(Color(0x30305C84), origin, inner, corner, style = bevel)
        drawRoundRect(rim, origin, inner, corner, style = line)
    }
}

/** Slow down on idle heartbeat frames. Never jump across time spent off screen. */
internal class DockLightClock {
    private var previous: Long? = null
    private var elapsed = 0L

    fun advance(now: Long, active: Boolean): Float {
        val last = previous
        if (!active || last == null) {
            previous = if (active) now else null
        } else if (now - last >= 64L) {
            elapsed = (elapsed + minOf(now - last, 120L)) % 16_000L
            previous = now
        }
        return elapsed / 16_000f
    }
}

@Composable
internal fun rememberCarLightPhase(): FloatState {
    val view = LocalView.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val phase = remember { mutableFloatStateOf(0f) }
    // Sample existing projection draws instead of starting an infinite frame loop.
    DisposableEffect(view, lifecycle) {
        val observer = view.viewTreeObserver
        val clock = DockLightClock()
        val listener = ViewTreeObserver.OnPreDrawListener {
            val active = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                view.isShown && ValueAnimator.areAnimatorsEnabled() &&
                CarReceiverUi.state.value.screenOwned != false && !MapController.mapActive
            phase.floatValue = clock.advance(SystemClock.uptimeMillis(), active)
            true
        }
        observer.addOnPreDrawListener(listener)
        onDispose {
            if (observer.isAlive) observer.removeOnPreDrawListener(listener)
        }
    }

    return phase
}

@Composable
internal fun Modifier.dockLight(horizontal: Boolean, phase: FloatState): Modifier {
    val dark = CarDark
    // The enclosing glass clips the light. Keep the wallpaper and icons in separate
    // display lists so that only the changing edge lighting has to be recorded.
    return graphicsLayer().drawWithCache {
        val length = if (horizontal) size.width else size.height
        val width = if (horizontal) size.height else size.width
        if (length <= 0f || width <= 0f) return@drawWithCache onDrawBehind {}
        val cross = if (horizontal) Offset(0f, width) else Offset(width, 0f)
        val shadow = Color(0x85000410)
        val highlight = Color(0x66C5E8FF)
        val bevel = if (!dark) null else Brush.linearGradient(
            0f to highlight, .035f to shadow, .15f to Color.Transparent,
            .81f to Color.Transparent, .96f to shadow, 1f to highlight,
            start = Offset.Zero, end = cross,
        )
        val radius = length * .38f
        fun glow(color: Color) = Brush.radialGradient(
            0f to color, .52f to color.copy(alpha = color.alpha * .54f),
            1f to color.copy(alpha = 0f), center = Offset.Zero, radius = radius,
        )
        val blue = glow(if (dark) Color(0xA237C7FF) else Color(0xA339CFF4))
        val iceBlue = glow(if (dark) Color(0x8068D5FF) else Color(0x994BB9EE))
        val gleam = glow(Color.White.copy(alpha = if (dark) .86f else .98f))
        val spread = width * if (dark) .54f else .32f
        val glint = if (dark) 5.dp.toPx() else width * .095f
        fun DrawScope.edge(position: Float, side: Float, brush: Brush) {
            val center = if (horizontal) Offset(position * length, side) else Offset(side, position * length)
            fun DrawScope.spot(light: Brush, depth: Float) {
                val ratio = depth / radius
                scale(if (horizontal) 1f else ratio, if (horizontal) ratio else 1f, Offset.Zero) {
                    drawCircle(light, radius, Offset.Zero)
                }
            }
            translate(center.x, center.y) {
                spot(brush, spread)
                spot(gleam, glint)
            }
        }
        onDrawBehind {
            val angle = phase.floatValue * (2 * PI)
            if (bevel != null) drawRect(bevel)
            edge(.5f + .39f * sin(angle - .9).toFloat(), 0f, blue)
            edge(.5f - .39f * sin(angle - .3).toFloat(), width, iceBlue)
        }
    }.graphicsLayer()
}
