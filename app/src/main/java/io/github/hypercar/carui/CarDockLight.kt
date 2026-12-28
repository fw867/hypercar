package io.github.hypercar.carui

import android.animation.ValueAnimator
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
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

internal val DayDockTint = Color(0x88E8F4FF)
internal val DayDockAccent = Color(0xFF10419C)

internal fun dockBatteryColor(level: Int, charging: Boolean, dark: Boolean): Color = when {
    !charging && level <= 15 -> if (dark) Color(0xFFEF4444) else Color(0xFF88061B)
    !charging && level <= 40 -> if (dark) Color(0xFFF59E0B) else Color(0xFF682E00)
    else -> if (dark) Color(0xFF34D399) else Color(0xFF004833)
}

// Convex transparent crystal profile across the short axis:
// bright specular lip -> glossy curved shoulder -> crystal-clear center -> luminous caustic bounce.
// No dark inset groove, so the dock reads as raised transparent crystal rather than recessed.
internal val DayDockFace = arrayOf(
    0f to Color(0xFCFFFFFF),
    .04f to Color(0xCCFFFFFF),
    .085f to Color(0x98FFFFFF),
    .18f to Color(0x62FFFFFF),
    .42f to Color(0x38FFFFFF),
    .72f to Color(0x36F7FBFF),
    .91f to Color(0x64FFFFFF),
    .965f to Color(0xB8FFFFFF),
    1f to Color(0xF5FFFFFF),
)

/** Static convex crystal optics stay with the wallpaper, outside the moving lights' display list.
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
        0f to Color(0x38FFFFFF), .18f to Color(0x00FFFFFF),
        .32f to Color(0x18FFFFFF), .34f to Color(0x68FFFFFF),
        .48f to Color(0x00FFFFFF), .71f to Color(0x00FFFFFF),
        .86f to Color(0x42FFFFFF), 1f to Color(0x00FFFFFF),
        start = Offset.Zero, end = point(travel, travel * slope),
    )
    // Bright raised crystal rim + soft convex dome highlight (replaces dark recessed bevel).
    val convexShoulder = Brush.linearGradient(
        0f to Color(0x70FFFFFF), .28f to Color(0x18FFFFFF),
        .72f to Color(0x14FFFFFF), 1f to Color(0x54FFFFFF),
        start = Offset.Zero, end = cross,
    )
    val rim = Brush.linearGradient(
        0f to Color.White, .35f to Color(0x88FFFFFF), .68f to Color(0x64FFFFFF),
        .92f to Color(0xEEFFFFFF), 1f to Color.White, start = Offset.Zero, end = cross,
    )
    val r = minOf(radius.toPx(), depth / 2f)
    val shoulderInset = minOf(2.5.dp.toPx(), r * .18f)
    val shoulderSize = Size(size.width - 2 * shoulderInset, size.height - 2 * shoulderInset)
    val shoulderStroke = Stroke(shoulderInset * 2f)
    val shoulderCorner = CornerRadius((r - shoulderInset).coerceAtLeast(0f))
    val shoulderOrigin = Offset(shoulderInset, shoulderInset)

    val rimInset = minOf(0.8.dp.toPx(), r * .1f)
    val rimSize = Size(size.width - 2 * rimInset, size.height - 2 * rimInset)
    val rimStroke = Stroke(minOf(1.4.dp.toPx(), r * .16f))
    val rimCorner = CornerRadius((r - rimInset).coerceAtLeast(0f))
    val rimOrigin = Offset(rimInset, rimInset)

    onDrawBehind {
        drawRect(face)
        drawRect(sky)
        drawRoundRect(convexShoulder, shoulderOrigin, shoulderSize, shoulderCorner, style = shoulderStroke)
        drawRoundRect(rim, rimOrigin, rimSize, rimCorner, style = rimStroke)
    }
}

/** Slow down on idle heartbeat frames. Never jump across time spent off screen. */
internal class DockLightClock {
    private var previous: Long? = null
    private var elapsed = 0L

    fun advance(now: Long, active: Boolean, mapActive: Boolean = false): Float {
        val last = previous
        if (!active || last == null) {
            previous = if (active) now else null
        } else if (now - last >= (if (mapActive) 120L else 64L)) {
            elapsed = (elapsed + minOf(now - last, 120L)) % 16_000L
            previous = now
        }
        return elapsed / 16_000f
    }
}

internal val LocalPanelPhase = staticCompositionLocalOf<CarLightPhase?> { null }

// One listener for all visible effects. Static pages don't sample the clock.
internal class CarLightPhase(private val view: View, private val lifecycle: Lifecycle) {
    private val clock = DockLightClock()
    private val phase = mutableFloatStateOf(0f)
    private var users = 0
    private val listener = ViewTreeObserver.OnPreDrawListener {
        val active = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            view.isShown && ValueAnimator.areAnimatorsEnabled() &&
            CarReceiverUi.state.value.screenOwned != false && !MapController.switchingVideoSource
        val next = clock.advance(SystemClock.uptimeMillis(), active, MapController.mapActive)
        if (phase.floatValue != next) phase.floatValue = next
        true
    }

    @Composable
    fun observe(): FloatState {
        DisposableEffect(this) {
            if (users++ == 0) view.viewTreeObserver.addOnPreDrawListener(listener)
            onDispose {
                if (--users == 0) {
                    view.viewTreeObserver.takeIf { it.isAlive }?.removeOnPreDrawListener(listener)
                    clock.advance(0L, false)
                }
            }
        }
        return phase
    }
}

@Composable
internal fun rememberCarLightPhase(): CarLightPhase {
    val view = LocalView.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    return remember(view, lifecycle) { CarLightPhase(view, lifecycle) }
}

@Composable
internal fun panelLightPhase(): FloatState =
    LocalPanelPhase.current?.observe() ?: remember { mutableFloatStateOf(0f) }

@Composable
internal fun Modifier.dockLight(horizontal: Boolean): Modifier {
    if (LocalDesktopStyle.current == DesktopStyle.MINIMAL) return this
    val phase = panelLightPhase()
    val dark = CarDark
    val prism = LocalDesktopStyle.current == DesktopStyle.CRYSTAL
    // The enclosing glass clips the light. Keep the wallpaper and icons in separate
    // display lists so that only the changing edge lighting has to be recorded.
    return graphicsLayer().drawWithCache {
        val length = if (horizontal) size.width else size.height
        val width = if (horizontal) size.height else size.width
        if (length <= 0f || width <= 0f) return@drawWithCache onDrawBehind {}
        val cross = if (horizontal) Offset(0f, width) else Offset(width, 0f)
        val shadow = Color(0x85000410)
        val highlight = Color(0x66FFFFFF)
        val bevel = if (!dark) null else Brush.linearGradient(
            0f to highlight, .035f to shadow, .15f to Color.Transparent,
            .81f to Color.Transparent, .96f to shadow, 1f to highlight,
            start = Offset.Zero, end = cross,
        )
        val radius = length * .36f
        fun glow(color: Color, midStop: Float = .48f, midAlpha: Float = .50f) = Brush.radialGradient(
            0f to color,
            midStop to color.copy(alpha = color.alpha * midAlpha),
            1f to color.copy(alpha = 0f),
            center = Offset.Zero,
            radius = radius,
        )
        // Three-layer crystal refraction along each edge:
        // dark mode = pure white crystal light; light mode = subtle ice-cyan / prism-indigo dispersion + pure white core.
        val auraPrimary = glow(if (prism) Color(0x9691EFFF) else if (dark) Color(0x78FFFFFF) else Color(0x4638BDF8), midStop = .50f, midAlpha = .42f)
        val auraSecondary = glow(if (prism) Color(0xAAB9A6FF) else if (dark) Color(0x5CF2F7FF) else Color(0x3C6366F1), midStop = .50f, midAlpha = .42f)
        val caustic = glow(if (dark) Color(0xB8FFFFFF) else Color(0xD0FFFFFF), midStop = .38f, midAlpha = .56f)
        val gleam = glow(Color.White.copy(alpha = if (dark) .96f else 1f), midStop = .26f, midAlpha = .65f)
        val auraSpread = width * if (dark) .48f else .38f
        val causticSpread = width * if (dark) .19f else .17f
        val glintDepth = if (dark) 3.5.dp.toPx() else 3.5.dp.toPx()
        fun DrawScope.edge(position: Float, side: Float, aura: Brush) {
            val center = if (horizontal) Offset(position * length, side) else Offset(side, position * length)
            fun DrawScope.spot(light: Brush, depth: Float, alongScale: Float = 1f) {
                val ratio = depth / radius
                scale(
                    if (horizontal) alongScale else ratio,
                    if (horizontal) ratio else alongScale,
                    Offset.Zero,
                ) {
                    drawCircle(light, radius, Offset.Zero)
                }
            }
            translate(center.x, center.y) {
                spot(aura, auraSpread, alongScale = 1.08f)
                spot(caustic, causticSpread, alongScale = 0.78f)
                spot(gleam, glintDepth, alongScale = 0.54f)
            }
        }
        onDrawBehind {
            val angle = phase.floatValue * (2 * PI)
            if (bevel != null) drawRect(bevel)
            edge(.5f + .39f * sin(angle - .9).toFloat(), 0f, auraPrimary)
            edge(.5f - .39f * sin(angle - .3).toFloat(), width, auraSecondary)
        }
    }.graphicsLayer()
}
