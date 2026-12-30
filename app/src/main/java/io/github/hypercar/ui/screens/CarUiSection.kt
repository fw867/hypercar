package io.github.hypercar.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.hypercar.R
import io.github.hypercar.carui.CarUiSettings
import io.github.hypercar.carui.CarUiCaster
import io.github.hypercar.carui.MapApps
import io.github.hypercar.carui.MapProvider
import io.github.hypercar.carui.MusicApps
import io.github.hypercar.carui.MusicCardMode
import io.github.hypercar.carui.VideoAudioPreference
import io.github.hypercar.carui.rememberMusicCardCandidates
import io.github.hypercar.ui.components.AdaptiveChoiceGroup
import io.github.hypercar.ui.components.GlassPanel
import io.github.hypercar.ui.components.SectionLabel
import io.github.hypercar.ui.components.liquidSurface
import io.github.hypercar.ui.theme.StrokeGlass
import io.github.hypercar.ui.theme.SurfaceInset
import io.github.hypercar.ui.theme.TextPrimary
import io.github.hypercar.ui.theme.TextSecondary

@Composable
internal fun CarUiSection() {
    val context = LocalContext.current
    val loadedMaps by produceState<List<MapProvider>?>(null, context) {
        value = withContext(Dispatchers.IO) { MapApps.installed(context) }
    }
    val loadedMusicApps by produceState<List<MusicApps.Entry>?>(null, context) {
        value = withContext(Dispatchers.IO) { MusicApps.installed(context) }
    }
    val maps = loadedMaps.orEmpty()
    val selectedMap = MapApps.resolve(CarUiSettings.savedMap, maps)
    val musicApps = loadedMusicApps.orEmpty()
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
            DesktopThemeStore()
            PersonalWallpaperPicker()
            CarScreenshotButton()
            if (CarUiSettings.desktopPack?.widgets?.containsKey(io.github.hypercar.carui.DesktopSlot.WEATHER) == true) {
                Spacer(Modifier.height(8.dp))
                WeatherSettings()
            }
            if (CarUiSettings.desktopPack?.widgets?.containsKey(io.github.hypercar.carui.DesktopSlot.ALBUM) == true) {
                Spacer(Modifier.height(8.dp))
                AlbumPicker()
            }
            if (!CarUiSettings.nextDesktop.fixed) {
                Spacer(Modifier.height(8.dp))
                SwitchRow(
                    title = stringResource(R.string.car_nav_music_card),
                    subtitle = stringResource(R.string.car_nav_music_card_hint),
                    checked = CarUiSettings.navigationMusicCard,
                    onCheckedChange = CarUiSettings::updateNavigationMusicCard,
                )
            }
        }
        SectionLabel(text = stringResource(R.string.phone_default_apps))
        GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
            Text(stringResource(R.string.car_default_map), style = MaterialTheme.typography.titleSmall, color = TextPrimary)
            Spacer(Modifier.height(8.dp))
            if (loadedMaps == null) {
                Text(stringResource(R.string.phone_loading_installed_apps), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            } else if (maps.isEmpty()) {
                Text(stringResource(R.string.car_map_install), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            } else {
                AdaptiveChoiceGroup(
                    hint = when (selectedMap) {
                        MapProvider.AMAP_AUTO -> stringResource(R.string.car_amap_auto_hint)
                        MapProvider.BAIDU -> stringResource(R.string.car_baidu_maps_hint)
                        else -> null
                    },
                    options = maps.map { it to stringResource(it.labelRes) },
                    selected = selectedMap ?: CarUiSettings.savedMap,
                    onSelect = { CarUiSettings.updateDefaultMap(it, fromPhone = true) },
                )
            }
            if (selectedMap == MapProvider.AMAP_AUTO) {
                SwitchRow(
                    title = stringResource(R.string.phone_amap_auto_gps),
                    subtitle = stringResource(R.string.phone_amap_auto_gps_hint),
                    checked = CarUiSettings.autoVehicleGps,
                    onCheckedChange = CarUiSettings::updateAutoVehicleGps,
                )
            }
            if (CarUiSettings.savedMap != CarUiSettings.defaultMap) {
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.phone_car_map_pending), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            }
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.car_default_music), style = MaterialTheme.typography.titleSmall, color = TextPrimary)
            Spacer(Modifier.height(8.dp))
            if (loadedMusicApps == null) {
                Text(stringResource(R.string.phone_loading_installed_apps), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            } else if (musicApps.isEmpty()) {
                Text(stringResource(R.string.car_no_music_apps), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            } else {
                var choosingMusic by rememberSaveable { mutableStateOf(false) }
                val selected = CarUiSettings.defaultMusicPackage
                val unset = stringResource(R.string.car_unset)
                SelectedAppRow(musicApps, selected, unset) { choosingMusic = true }
                if (choosingMusic) {
                    AppSelectionDialog(
                        title = stringResource(R.string.car_default_music),
                        apps = musicApps,
                        defaultLabel = unset,
                        selected = selected,
                        onDismiss = { choosingMusic = false },
                        onSelect = { pkg ->
                            if (pkg != selected) CarUiSettings.updateDefaultMusicPackage(pkg)
                            choosingMusic = false
                        },
                    )
                }
            }
            SwitchRow(
                title = stringResource(R.string.car_autoplay),
                subtitle = stringResource(R.string.car_autoplay_hint),
                checked = CarUiSettings.autoPlayOnConnect,
                onCheckedChange = CarUiSettings::updateAutoPlayOnConnect,
            )
            val crop = CarUiSettings.videoBottomCrop
            var cropDraft by remember(crop) { mutableStateOf(crop.toFloat()) }
            Column(Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.car_video_crop, cropDraft.toInt()),
                    style = MaterialTheme.typography.titleSmall, color = TextPrimary)
                androidx.compose.material3.Slider(value = cropDraft, valueRange = 0f..25f, steps = 24,
                    onValueChange = { cropDraft = kotlin.math.round(it) },
                    onValueChangeFinished = { CarUiSettings.updateVideoBottomCrop(cropDraft.toInt()) })
                Text(stringResource(R.string.car_video_crop_hint),
                    style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            }
            val audio = CarUiSettings.videoAudio
            var confirmAudio by rememberSaveable { mutableStateOf(false) }
            SwitchRow(
                title = stringResource(R.string.car_video_audio),
                subtitle = stringResource(R.string.car_video_audio_hint),
                checked = audio.enabled,
                onCheckedChange = {
                    if (it && audio == VideoAudioPreference.UNCONFIRMED) confirmAudio = true
                    else CarUiSettings.updateVideoAudio(it)
                },
            )
            if (confirmAudio && audio == VideoAudioPreference.UNCONFIRMED) {
                AlertDialog(
                    onDismissRequest = { confirmAudio = false },
                    title = { Text(stringResource(R.string.car_video_audio_disclaimer)) },
                    text = { Text(stringResource(R.string.car_video_audio_terms)) },
                    confirmButton = {
                        TextButton(onClick = {
                            confirmAudio = false
                            CarUiSettings.updateVideoAudio(true, agreed = true)
                        }) { Text(stringResource(R.string.car_video_audio_agree)) }
                    },
                    dismissButton = {
                        TextButton(onClick = { confirmAudio = false }) { Text(stringResource(R.string.phone_cancel)) }
                    },
                )
            }
        }

        SectionLabel(text = stringResource(R.string.car_music_card_mode))
        GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
            MusicCardSettings(musicApps)
        }
    }
}

@Composable
private fun CarScreenshotButton() {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    TextButton(enabled = !saving, onClick = {
        saving = true
        scope.launch {
            val saved = try {
                CarUiCaster.saveScreenshot(context)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            } finally {
                saving = false
            }
            android.widget.Toast.makeText(context, if (saved) R.string.car_screenshot_saved
                else R.string.car_screenshot_failed, android.widget.Toast.LENGTH_LONG).show()
        }
    }) { Text(stringResource(R.string.car_screenshot)) }
}

@Composable
private fun MusicCardSettings(musicApps: List<MusicApps.Entry>) {
    var choosingApp by rememberSaveable { mutableStateOf(false) }
    AdaptiveChoiceGroup(
        options = listOf(
            MusicCardMode.INFO to stringResource(R.string.car_music_info),
            MusicCardMode.PROJECTION to stringResource(R.string.car_music_project),
        ),
        selected = CarUiSettings.musicCardMode,
        onSelect = { mode ->
            if (mode == MusicCardMode.PROJECTION) choosingApp = true
            else CarUiSettings.updateMusicCardMode(mode)
        },
    )
    val projecting = CarUiSettings.musicCardMode == MusicCardMode.PROJECTION
    if (!projecting && !choosingApp) return

    val apps = rememberMusicCardCandidates(musicApps)
    val selected = CarUiSettings.musicCardProjectionPackage
    val follow = stringResource(R.string.car_music_follow)
    if (projecting) {
        Spacer(Modifier.height(8.dp))
        SelectedAppRow(apps, selected, follow) { choosingApp = true }
    }
    if (choosingApp) {
        AppSelectionDialog(
            title = stringResource(R.string.car_music_project),
            hint = stringResource(R.string.car_music_project_hint),
            apps = apps,
            defaultLabel = follow,
            selected = selected,
            onDismiss = { choosingApp = false },
            onSelect = { pkg ->
                // Resolve the target before enabling projection so the old app never starts.
                if (pkg != selected) CarUiSettings.updateMusicCardProjectionPackage(pkg)
                if (!projecting) CarUiSettings.updateMusicCardMode(MusicCardMode.PROJECTION)
                choosingApp = false
            },
        )
    }
}

@Composable
private fun SelectedAppRow(
    apps: List<MusicApps.Entry>,
    selected: String,
    defaultLabel: String,
    onClick: () -> Unit,
) {
    val current = apps.firstOrNull { it.packageName == selected }
    val label = when {
        selected.isBlank() -> defaultLabel
        current != null -> current.label
        else -> stringResource(R.string.phone_app_currently_unavailable)
    }
    SettingsSelectionRow(value = label, onClick = onClick) {
        current?.icon?.let { Image(it.asImageBitmap(), null, Modifier.size(26.dp)) }
    }
}

@Composable
internal fun SettingsSelectionRow(
    value: String,
    onClick: () -> Unit,
    caption: String? = null,
    leading: (@Composable () -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().liquidSurface(14.dp, SurfaceInset, StrokeGlass)
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        leading?.invoke()
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (caption != null) {
                Text(caption, color = TextSecondary, style = MaterialTheme.typography.bodySmall)
            }
            Text(
                value, color = TextPrimary, style = MaterialTheme.typography.bodyMedium,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(Icons.Rounded.ArrowDropDown, contentDescription = null, tint = TextSecondary)
    }
}

@Composable
private fun AppSelectionDialog(
    title: String,
    apps: List<MusicApps.Entry>,
    defaultLabel: String,
    selected: String,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit,
    hint: String? = null,
) {
    val options = listOf("" to defaultLabel) + apps.map { it.packageName to it.label }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp).selectableGroup()) {
                if (hint != null) item { Text(hint, style = MaterialTheme.typography.bodySmall) }
                items(options, key = { it.first }) { (pkg, label) ->
                    Row(
                        Modifier.fillMaxWidth()
                            .selectable(selected == pkg, role = Role.RadioButton, onClick = { onSelect(pkg) })
                            .heightIn(min = 48.dp).padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        RadioButton(selected = selected == pkg, onClick = null)
                        Text(label, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.phone_cancel)) } },
    )
}
