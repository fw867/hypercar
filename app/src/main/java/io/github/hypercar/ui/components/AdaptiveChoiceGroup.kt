package io.github.hypercar.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import io.github.hypercar.ui.theme.LocalAppPalette
import io.github.hypercar.ui.theme.TextPrimary
import io.github.hypercar.ui.theme.TextSecondary
import androidx.compose.ui.text.style.TextAlign

@Composable
internal fun <T> AdaptiveChoiceGroup(
    options: List<Pair<T, String>>,
    selected: T?,
    onSelect: (T) -> Unit,
    enabled: (T) -> Boolean = { true },
    title: String? = null,
    hint: String? = null,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (title != null) Text(title, style = MaterialTheme.typography.titleSmall, color = TextPrimary)
        ChoiceButtons(options, selected, onSelect, enabled)
        if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
    }
}

@Composable
private fun <T> ChoiceButtons(
    options: List<Pair<T, String>>,
    selected: T?,
    onSelect: (T) -> Unit,
    enabled: (T) -> Boolean,
) {
    // Size the row for the tallest label, including its padding and selection icon.
    val palette = LocalAppPalette.current
    val measurer = rememberTextMeasurer()
    val style = MaterialTheme.typography.labelMedium
    val reservedPx = with(LocalDensity.current) { 40.dp.roundToPx() }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Reserve the check and rounded ends for every selection so labels stay put on tap.
        val labelBudget = constraints.maxWidth / options.size.coerceAtLeast(1) - reservedPx
        val showCheck = options.all { (_, label) ->
            measurer.measure(label, style, softWrap = false).size.width <= labelBudget
        }
        SingleChoiceSegmentedButtonRow(
            Modifier.fillMaxWidth().height(IntrinsicSize.Min)
                .liquidSurface(100.dp, palette.inset.copy(alpha = 0.42f), palette.outline),
        ) {
            options.forEachIndexed { index, (value, label) ->
                SegmentedButton(
                    selected = selected == value,
                    onClick = { onSelect(value) },
                    enabled = enabled(value),
                    modifier = Modifier.fillMaxHeight(),
                    icon = { if (showCheck) SegmentedButtonDefaults.Icon(active = selected == value) },
                    colors = SegmentedButtonDefaults.colors(
                        activeContainerColor = palette.accent.copy(alpha = 0.16f),
                        activeContentColor = palette.accent,
                        activeBorderColor = palette.accent.copy(alpha = 0.48f),
                        inactiveContainerColor = Color.Transparent,
                        inactiveBorderColor = palette.outline,
                    ),
                    shape = SegmentedButtonDefaults.itemShape(index, options.size),
                    label = { Text(label, style = style, textAlign = TextAlign.Center) },
                )
            }
        }
    }
}
