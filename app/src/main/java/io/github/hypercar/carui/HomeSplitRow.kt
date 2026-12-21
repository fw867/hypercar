package io.github.hypercar.carui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.github.hypercar.R

@Composable
internal fun HomeSplitRow(
    modifier: Modifier,
    safeWidth: Int,
    defaultMapOnRight: Boolean,
    map: @Composable (Modifier, Boolean) -> Unit,
    music: @Composable (Modifier) -> Unit,
) {
    BoxWithConstraints(modifier.fillMaxWidth(), contentAlignment = AbsoluteAlignment.TopLeft) {
        val density = LocalDensity.current
        val gap = with(density) { 20.dp.roundToPx() }
        val available = (constraints.maxWidth - gap).coerceAtLeast(0)
        if (available < 2) return@BoxWithConstraints
        val split = remember(available, safeWidth, density) { HomeSplit(available, safeWidth, density.density) }
        val cards = CarUiSettings.homeCards
        val mapOnRight = cards.mapOnRight(defaultMapOnRight)
        val saved = split.musicWidth(cards.musicRatio)
        var dragWidth by remember(split, mapOnRight, saved) { mutableStateOf<Int?>(null) }
        val layout = split.layout(saved, dragWidth, mapOnRight, gap, with(density) { 48.dp.roundToPx() })

        // Keep both TextureViews at their committed sizes until release. Centre crop the
        // live content during the gesture instead of rebuilding virtual displays on each move.
        @Composable fun pane(bounds: HomeSplit.Pane, content: @Composable (Modifier) -> Unit) {
            val (x, preview, committed) = bounds
            val zoom = (preview.toFloat() / committed.coerceAtLeast(1)).coerceAtLeast(1f)
            Box(Modifier.absoluteOffset { IntOffset(x, 0) }.width(with(density) { preview.toDp() })
                .fillMaxHeight().clip(RoundedCornerShape(22.dp)), contentAlignment = Alignment.Center) {
                content(Modifier.requiredWidth(with(density) { committed.toDp() }).fillMaxHeight()
                    .graphicsLayer { scaleX = zoom; scaleY = zoom })
            }
        }
        // A resized TextureView would attach a second EGL producer to the old
        // SurfaceTexture. Only replace the map pane after committing the width.
        key(layout.map.committed, constraints.maxHeight) {
            pane(layout.map) { map(it, dragWidth == null) }
        }
        pane(layout.music, music)

        // An enlarged target only around the grip leaves the rest of both edges interactive.
        val description = carString(R.string.car_resize_cards)
        Box(Modifier.align(AbsoluteAlignment.CenterLeft)
            .absoluteOffset { IntOffset(layout.gripX, 0) }
            .size(with(density) { layout.gripWidth.toDp() }, 112.dp)
            .semantics { contentDescription = description }
            .pointerInput(split, mapOnRight, saved) {
                detectTapGestures(
                    onDoubleTap = { CarUiSettings.updateHomeCards(CarUiSettings.homeCards.swap()) },
                    onLongPress = { CarUiSettings.updateHomeCards(CarUiSettings.homeCards.reset()) },
                )
            }
            .pointerInput(split, mapOnRight, saved) {
                var dx = 0f
                detectHorizontalDragGestures(
                    onDragStart = { dx = 0f },
                    onDragCancel = { dragWidth = null },
                    onDragEnd = {
                        dragWidth?.takeIf { it != saved }?.let {
                            CarUiSettings.updateHomeCards(
                                CarUiSettings.homeCards.copy(musicRatio = it.toFloat() / available),
                            )
                        }
                        dragWidth = null
                    },
                ) { change, delta ->
                    change.consume()
                    dx += delta
                    dragWidth = split.drag(saved, dx, mapOnRight)
                }
            }, contentAlignment = Alignment.Center,
        ) {
            val active = dragWidth != null
            Box(Modifier.size(if (active) 8.dp else 5.dp, if (active) 80.dp else 60.dp)
                .background(if (active) CarAccent else CarInk.copy(alpha = .62f), CircleShape))
        }
    }
}
