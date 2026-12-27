package io.github.hypercar.carui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.github.hypercar.R
import kotlin.math.roundToInt

internal data class FloatingPaneBounds(val width: Int, val grip: Int, val right: Boolean) {
    fun offset(progress: Float) = (width * progress.coerceIn(0f, 1f)).roundToInt() * if (right) 1 else -1

    companion object {
        const val GRIP_DP = 44

        fun fit(available: Int, density: Float, right: Boolean): FloatingPaneBounds {
            // Leave the map centre and vehicle arrow visible even with an app expanded.
            val grip = (GRIP_DP * density).roundToInt().coerceIn(0, available / 6)
            val limit = (available * .47f).toInt() - grip
            val preferred = (available * .31f).coerceIn(300 * density, 416 * density)
            return FloatingPaneBounds(preferred.roundToInt().coerceIn(0, limit), grip, right)
        }
    }
}

internal val LocalPaneCollapsed = compositionLocalOf { false }
internal val LocalPaneHidden = compositionLocalOf { false }

internal fun keepPaneContent(hidden: Boolean, projecting: Boolean) = projecting || !hidden

/** Move the whole pane outside its clip. Keep the app texture, task and viewport at their original size. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun ImmersivePane(
    modifier: Modifier, right: Boolean, collapsed: Boolean, toggle: () -> Unit,
    custom: PaneHandle? = null, pane: DisplayRect? = null,
    content: @Composable (Modifier) -> Unit,
) {
    val slide = animateFloatAsState(if (collapsed) 1f else 0f, tween(200), label = "desktop pane")
    val hidden by remember(collapsed) { derivedStateOf { collapsed && slide.value >= 1f } }
    val handle = remember { FocusRequester() }
    var paneFocused by remember { mutableStateOf(false) }
    LaunchedEffect(collapsed, paneFocused) {
        if (collapsed && paneFocused) handle.requestFocus()
    }
    BoxWithConstraints(modifier.clipToBounds(), contentAlignment = AbsoluteAlignment.TopLeft) {
        val density = LocalDensity.current
        val bounds = if (pane != null) FloatingPaneBounds(pane.width, 0, right)
            else FloatingPaneBounds.fit(constraints.maxWidth, density.density, right)
        val width = with(density) { bounds.width.toDp() }
        val grip = with(density) { bounds.grip.toDp() }
        val region = if (pane == null) Modifier.fillMaxSize() else Modifier.inSlot(pane)
        Box(region, contentAlignment = AbsoluteAlignment.TopLeft) {
          Box(Modifier.align(if (right) AbsoluteAlignment.CenterRight else AbsoluteAlignment.CenterLeft)
            .width(width + grip).fillMaxHeight()
            .absoluteOffset { IntOffset(bounds.offset(slide.value), 0) }) {
            // A gap between controls belongs to the panel too. Never pass it through to a map POI.
            Box(Modifier.align(if (right) AbsoluteAlignment.CenterRight else AbsoluteAlignment.CenterLeft)
                .width(width).fillMaxHeight()
                .onFocusChanged { paneFocused = it.hasFocus }
                .focusProperties { enter = { if (collapsed) FocusRequester.Cancel else FocusRequester.Default } }
                .focusGroup()
                .then(if (collapsed) Modifier.clearAndSetSemantics {}.focusProperties { canFocus = false } else Modifier)
                .pointerInput(Unit) {
                    awaitPointerEventScope { while (true) awaitPointerEvent() }
                }) {
                CompositionLocalProvider(LocalPaneCollapsed provides collapsed, LocalPaneHidden provides hidden) {
                    content(Modifier.fillMaxSize())
                }
            }
            if (custom == null) IconButton(
                onClick = toggle,
                modifier = Modifier.align(if (right) AbsoluteAlignment.CenterLeft else AbsoluteAlignment.CenterRight)
                    .focusRequester(handle).width(grip).height(72.dp).carGlass(20.dp, CarGlass.Popup),
            ) {
                Icon(if (right != collapsed) Icons.Rounded.ChevronRight else Icons.Rounded.ChevronLeft,
                    carString(if (collapsed) R.string.car_restore_window else R.string.car_collapse_window), tint = CarInk)
            }
          }
        }
        if (custom != null) {
            val target = if (collapsed) custom.closed else custom.open
            IconButton(onClick = toggle, modifier = Modifier.inSlot(target)
                .focusRequester(handle).carGlass(20.dp, CarGlass.Popup)) {
                Icon(if (right != collapsed) Icons.Rounded.ChevronRight else Icons.Rounded.ChevronLeft,
                    carString(if (collapsed) R.string.car_restore_window else R.string.car_collapse_window), tint = CarInk)
            }
        }
    }
}
