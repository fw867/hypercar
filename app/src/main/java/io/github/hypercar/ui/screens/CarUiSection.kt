package io.github.hypercar.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.hypercar.R
import io.github.hypercar.carui.CarThemeMode
import io.github.hypercar.carui.CarUiSettings
import io.github.hypercar.carui.MapApps
import io.github.hypercar.carui.MapProvider
import io.github.hypercar.carui.MusicApps
import io.github.hypercar.carui.MusicCardMode
import io.github.hypercar.carui.MusicCardModePicker
import io.github.hypercar.ui.components.AdaptiveChoiceGroup
import io.github.hypercar.ui.components.GlassPanel
import io.github.hypercar.ui.components.SectionLabel
import io.github.hypercar.ui.theme.StrokeGlass
import io.github.hypercar.ui.theme.TextPrimary
import io.github.hypercar.ui.theme.TextSecondary

/**
 * 「车机界面」设置页（手机侧）：界面相关偏好的统一入口。
 *
 * 默认导航/默认音乐、音乐卡内容、行驶中限制。
 * 外观沿用手机侧设置 GlassPanel + AdaptiveChoiceGroup + SwitchRow。
 */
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
                    selected = CarUiSettings.defaultMap,
                    onSelect = { CarUiSettings.updateDefaultMap(it) },
                    labelStyle = MaterialTheme.typography.labelMedium,
                )
            }
            Spacer(Modifier.height(10.dp))
            Text(stringResource(R.string.car_music), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            Spacer(Modifier.height(6.dp))
            if (musicApps.isEmpty()) {
                Text(stringResource(R.string.car_no_music_apps), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            } else {
                AdaptiveChoiceGroup(
                    options = musicApps.map { it.packageName to it.label },
                    selected = CarUiSettings.defaultMusicPackage.ifBlank { musicApps.first().packageName },
                    onSelect = { CarUiSettings.updateDefaultMusicPackage(it) },
                    labelStyle = MaterialTheme.typography.labelMedium,
                )
            }
        }

        GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
            Text(stringResource(R.string.car_music_card_mode), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            Spacer(Modifier.height(6.dp))
            MusicCardModePicker(textColor = TextPrimary, mutedColor = TextSecondary, accentColor = TextPrimary)
        }

        GlassPanel(contentPadding = PaddingValues(horizontal = 20.dp, vertical = 6.dp)) {
            var confirmDrivingOff by remember { mutableStateOf(false) }
            SwitchRow(
                title = stringResource(R.string.car_driving_restrictions),
                subtitle = stringResource(R.string.car_driving_restrictions_hint),
                checked = CarUiSettings.drivingRestrictions,
                onCheckedChange = { checked ->
                    if (checked) CarUiSettings.updateDrivingRestrictions(true) else confirmDrivingOff = true
                },
            )
            if (confirmDrivingOff) {
                AlertDialog(
                    onDismissRequest = { confirmDrivingOff = false },
                    title = { Text(stringResource(R.string.phone_driving_restrictions_confirm_title)) },
                    text = { Text(stringResource(R.string.phone_driving_restrictions_confirm_body)) },
                    confirmButton = {
                        TextButton(onClick = {
                            CarUiSettings.updateDrivingRestrictions(false)
                            confirmDrivingOff = false
                        }) { Text(stringResource(R.string.phone_driving_restrictions_confirm_off)) }
                    },
                    dismissButton = {
                        TextButton(onClick = { confirmDrivingOff = false }) {
                            Text(stringResource(R.string.phone_driving_restrictions_keep))
                        }
                    },
                )
            }
        }
    }

}
