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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.math.PI
import kotlin.math.sin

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
        val shadow = if (dark) Color(0x85000410) else Color(0x543058A0)
        val highlight = if (dark) Color(0x66C5E8FF) else Color.White
        val bevel = Brush.linearGradient(
            0f to highlight, .035f to shadow, .15f to Color.Transparent,
            .81f to Color.Transparent, .96f to shadow, 1f to highlight,
            start = Offset.Zero, end = cross,
        )
        val radius = length * .38f
        fun glow(color: Color) = Brush.radialGradient(
            0f to color, .52f to color.copy(alpha = color.alpha * .54f),
            1f to color.copy(alpha = 0f), center = Offset.Zero, radius = radius,
        )
        val blue = glow(if (dark) Color(0xA237C7FF) else Color(0x9518BFFF))
        val iceBlue = glow(if (dark) Color(0x8068D5FF) else Color(0x7555C9FF))
        val gleam = glow(Color.White.copy(alpha = if (dark) .86f else .98f))
        fun DrawScope.edge(position: Float, side: Float, brush: Brush) {
            val center = if (horizontal) Offset(position * length, side) else Offset(side, position * length)
            fun DrawScope.spot(light: Brush, depth: Float) {
                val ratio = depth / radius
                scale(if (horizontal) 1f else ratio, if (horizontal) ratio else 1f, Offset.Zero) {
                    drawCircle(light, radius, Offset.Zero)
                }
            }
            translate(center.x, center.y) {
                spot(brush, width * .54f)
                spot(gleam, 5.dp.toPx())
            }
        }
        onDrawBehind {
            val angle = phase.floatValue * (2 * PI)
            drawRect(bevel)
            edge(.5f + .39f * sin(angle - .9).toFloat(), 0f, blue)
            edge(.5f - .39f * sin(angle - .3).toFloat(), width, iceBlue)
        }
    }.graphicsLayer()
}
