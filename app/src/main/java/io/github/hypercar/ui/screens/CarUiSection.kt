package io.github.hypercar.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.hypercar.R
import io.github.hypercar.carui.CarUiSettings
import io.github.hypercar.carui.MapApps
import io.github.hypercar.carui.MapProvider
import io.github.hypercar.carui.MusicApps
import io.github.hypercar.carui.MusicCardMode
import io.github.hypercar.carui.rememberMusicCardCandidates
import io.github.hypercar.ui.components.AdaptiveChoiceGroup
import io.github.hypercar.ui.components.GlassPanel
import io.github.hypercar.ui.components.SectionLabel
import io.github.hypercar.ui.theme.TextSecondary

@Composable
internal fun CarUiSection() {
    val context = LocalContext.current
    val maps = remember { MapApps.installed(context) }
    val musicApps = remember { MusicApps.installed(context) }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionLabel(text = stringResource(R.string.phone_car_ui))
        GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
            Text(stringResource(R.string.car_default_map), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            Spacer(Modifier.height(6.dp))
            if (maps.isEmpty()) {
                Text(stringResource(R.string.car_map_install), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            } else {
                AdaptiveChoiceGroup(
                    options = maps.map { it to stringResource(it.labelRes) },
                    selected = MapApps.resolve(CarUiSettings.savedMap, maps) ?: CarUiSettings.savedMap,
                    onSelect = { CarUiSettings.updateDefaultMap(it, fromPhone = true) },
                    labelStyle = MaterialTheme.typography.labelMedium,
                )
            }
            if (MapApps.resolve(CarUiSettings.savedMap, maps) == MapProvider.AMAP_AUTO) {
                Text(stringResource(R.string.car_amap_auto_hint), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            }
            if (CarUiSettings.savedMap != CarUiSettings.defaultMap) {
                Text(stringResource(R.string.phone_car_map_pending), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            }
            Spacer(Modifier.height(10.dp))
            Text(stringResource(R.string.car_default_music), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            Spacer(Modifier.height(6.dp))
            if (musicApps.isEmpty()) {
                Text(stringResource(R.string.car_no_music_apps), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            } else {
                AppChoiceRows(
                    apps = musicApps,
                    defaultLabel = stringResource(R.string.car_unset),
                    selected = CarUiSettings.defaultMusicPackage.takeIf { pkg -> musicApps.any { it.packageName == pkg } }.orEmpty(),
                    onSelect = CarUiSettings::updateDefaultMusicPackage,
                )
            }
        }

        GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
            Text(stringResource(R.string.car_music_card_mode), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            Spacer(Modifier.height(6.dp))
            AdaptiveChoiceGroup(
                options = listOf(
                    MusicCardMode.INFO to stringResource(R.string.car_music_info),
                    MusicCardMode.PROJECTION to stringResource(R.string.car_music_project),
                ),
                selected = CarUiSettings.musicCardMode,
                onSelect = CarUiSettings::updateMusicCardMode,
                labelStyle = MaterialTheme.typography.labelMedium,
            )
            if (CarUiSettings.musicCardMode == MusicCardMode.PROJECTION) {
                Spacer(Modifier.height(10.dp))
                Text(stringResource(R.string.car_music_project_hint), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                Spacer(Modifier.height(6.dp))
                AppChoiceRows(
                    apps = rememberMusicCardCandidates(musicApps),
                    defaultLabel = stringResource(R.string.car_music_follow),
                    selected = CarUiSettings.musicCardProjectionPackage,
                    onSelect = CarUiSettings::updateMusicCardProjectionPackage,
                )
            }
        }
    }
}

@Composable
private fun AppChoiceRows(
    apps: List<MusicApps.Entry>,
    defaultLabel: String,
    selected: String,
    onSelect: (String) -> Unit,
) {
    val options = listOf("" to defaultLabel) + apps.map { it.packageName to it.label }
    BoxWithConstraints {
        val columns = (maxWidth.value / (112f * LocalDensity.current.fontScale)).toInt().coerceIn(1, 4)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            // Every row shares the same package selection, including the empty default.
            options.chunked(columns).forEach { row ->
                AdaptiveChoiceGroup(
                    options = row,
                    selected = selected,
                    onSelect = onSelect,
                    labelStyle = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
}
