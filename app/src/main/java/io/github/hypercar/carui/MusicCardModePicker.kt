package io.github.hypercar.carui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/**
 * 「音乐卡内容」选择器（2026-12-04）。
 *
 * 外观与「默认导航」保持一致：同样的 `FilterChip` + `FlowRow`、同样的最小高度 44dp。
 * 之前这里自己画了一套圆角 Box，和设置页其它选项明显不同，已统一。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MusicCardModePicker(
    textColor: Color,
    mutedColor: Color,
    accentColor: Color,
    minChipHeight: androidx.compose.ui.unit.Dp = 44.dp,
) {
    val context = LocalContext.current
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        MusicCardMode.entries.forEach { mode ->
            FilterChip(
                selected = CarUiSettings.musicCardMode == mode,
                onClick = { CarUiSettings.updateMusicCardMode(mode) },
                label = { Text(mode.label) },
                modifier = Modifier.heightIn(min = minChipHeight),
            )
        }
    }
    if (CarUiSettings.musicCardMode == MusicCardMode.PROJECTION) {
        // Music card projection is for media apps only; keep maps out of this list.
        val candidates = remember(context, CarUiSettings.projectionPackages) {
            (MusicApps.installed(context) + ShortVideoApps.installed(context) +
                ProjectionApps.installed(context, CarUiSettings.projectionPackages))
                .distinctBy { it.packageName }
                .sortedBy { it.label }
        }
        Text(
            "投屏哪个应用（选定后固定为此应用，不随正在播放的音乐切换）",
            color = mutedColor,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 8.dp),
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val current = CarUiSettings.musicCardProjectionPackage
            if (current.isNotBlank()) {
                FilterChip(
                    selected = false,
                    onClick = { CarUiSettings.updateMusicCardProjectionPackage("") },
                    label = { Text("跟随当前音乐") },
                    modifier = Modifier.heightIn(min = minChipHeight),
                )
            }
            candidates.forEach { app ->
                FilterChip(
                    selected = current == app.packageName,
                    onClick = { CarUiSettings.updateMusicCardProjectionPackage(app.packageName) },
                    label = { Text(app.label) },
                    modifier = Modifier.heightIn(min = minChipHeight),
                )
            }
        }
    }
}
