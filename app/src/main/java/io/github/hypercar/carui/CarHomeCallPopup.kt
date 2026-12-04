package io.github.hypercar.carui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.hypercar.R

@Composable
internal fun CarHomeCallPopup(home: CarHomeWindow, modifier: Modifier = Modifier) {
    val updates = remember(home) { CarCallPopup.updates(home.context) }
    val initial = remember(home) { CarCallPopup.current(home.context) }
    val current by updates.collectAsState(initial = initial)
    val popup = current ?: return
    val layout by CarDisplayLayout.state.collectAsState()
    val firstAction = remember { FocusRequester() }
    BoxWithConstraints(modifier) {
        val density = LocalDensity.current
        val bounds = layout?.contentBounds(constraints.maxWidth, constraints.maxHeight)
        val width = bounds?.let { with(density) { it.width.toDp() } } ?: maxWidth
        val x = bounds?.let { with(density) { it.x.toDp() } } ?: 0.dp
        val y = bounds?.let { with(density) { it.y.toDp() } } ?: 0.dp
        Box(Modifier.offset(x, y).widthIn(max = width).fillMaxWidth().padding(top = 14.dp),
            contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 360.dp).fillMaxWidth(0.92f)
                    .background(Color(0xFF171B24), RoundedCornerShape(20.dp))
                    .pointerInput(Unit) { detectTapGestures { } }
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(carString(popup.titleRes), color = Color(0xFFD6DFEF), style = MaterialTheme.typography.titleMedium)
                Text(popup.number ?: carString(R.string.car_number_hidden), color = Color.White, style = MaterialTheme.typography.headlineSmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    for (action in popup.actions) {
                        key(popup, action) {
                            Button(
                                onClick = { popup.dispatch(home.context, action, home::ownsCallPopup) },
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp).then(
                                    if (popup.actions.first() == action) Modifier.focusRequester(firstAction) else Modifier,
                                ),
                                colors = ButtonDefaults.buttonColors(containerColor = Color(action.color),
                                    contentColor = Color.White),
                            ) { Text(carString(action.labelRes)) }
                        }
                    }
                }
            }
        }
    }
    if (popup.actions.isNotEmpty()) LaunchedEffect(popup) { firstAction.requestFocus() }
}
