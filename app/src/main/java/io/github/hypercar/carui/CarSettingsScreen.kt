@file:Suppress("DEPRECATION")   // 平台 API / 旧图标名已废弃但当前无替代，统一在此抑制
package io.github.hypercar.carui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.hypercar.R
import io.github.hypercar.ui.components.GlassSwitch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CarSettingsPage(modifier: Modifier = Modifier, musicListsAllowed: Boolean = true, onBack: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val installed = remember(context, carStringResources().configuration.locales) { MusicApps.installed(context) }
    val maps = MapApps.installed(context)
    val selectedMap = MapApps.resolve(CarUiSettings.defaultMap, maps)
    var musicPicker by remember { mutableStateOf(false) }

    Column(
        modifier
            .fillMaxWidth()
            .carGlass(22.dp, CarGlass.Page)
            .verticalScroll(rememberScrollState())
            .padding(26.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack, modifier = Modifier.size(46.dp)) {
                Icon(Icons.Rounded.ArrowBack, carString(R.string.car_back), tint = CarInk, modifier = Modifier.size(31.dp))
            }
            Spacer(Modifier.width(8.dp))
            Text(carString(R.string.car_settings), color = CarInk, fontSize = 27.sp, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.height(18.dp))

        SettingsGroup(carString(R.string.car_driver_side)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CarDrivingMode.entries.forEach { mode ->
                    FilterChip(
                        selected = mode == CarUiSettings.drivingMode,
                        onClick = { CarUiSettings.updateDrivingMode(mode) },
                        label = { Text(carString(mode.labelRes), fontSize = 16.sp) },
                        modifier = Modifier.heightIn(min = 48.dp),
                    )
                }
            }
            Text(carString(R.string.car_driver_side_hint), color = CarMuted, fontSize = 12.sp)
        }

        Spacer(Modifier.height(14.dp))
        SettingsGroup(carString(R.string.car_navigation)) {
            Text(carString(R.string.car_default_map), color = CarInk, fontSize = 16.sp)
            Spacer(Modifier.height(8.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                maps.forEach { provider ->
                    FilterChip(
                        selected = provider == selectedMap,
                        onClick = { CarUiSettings.updateDefaultMap(provider) },
                        label = { Text(carString(provider.labelRes), fontSize = 16.sp) },
                        modifier = Modifier.heightIn(min = 48.dp),
                    )
                }
            }
            Text(
                when (maps.size) {
                    0 -> carString(R.string.car_map_install)
                    1 -> carString(R.string.car_current_map, carString(maps.first().labelRes))
                    else -> carString(R.string.car_switch_map_hint)
                }, color = CarMuted, fontSize = 12.sp,
            )
            if (selectedMap?.usesCarInterface == true) {
                Spacer(Modifier.height(8.dp))
                HorizontalDivider(color = CarMuted.copy(alpha = .18f))
                Spacer(Modifier.height(12.dp))
                Text(carString(R.string.car_cruise_mode), color = CarInk, fontSize = 16.sp)
                Spacer(Modifier.height(6.dp))
                Text(
                    carString(R.string.car_cruise_mode_hint),
                    color = CarMuted, fontSize = 14.sp,
                )
            }
        }

        Spacer(Modifier.height(14.dp))
        SettingsGroup(carString(R.string.car_music_card_mode)) {
            MusicCardModePicker(textColor = CarInk, mutedColor = CarMuted, accentColor = CarAccent)
        }
        Spacer(Modifier.height(14.dp))
        SettingsGroup(carString(R.string.car_driving_restrictions)) {
            var confirmDrivingOff by remember { mutableStateOf(false) }
            SettingSwitch(
                title = carString(R.string.car_driving_restrictions),
                subtitle = carString(R.string.car_driving_restrictions_hint),
                checked = CarUiSettings.drivingRestrictions,
                onCheckedChange = { checked ->
                    if (checked) CarUiSettings.updateDrivingRestrictions(true) else confirmDrivingOff = true
                },
            )
            if (confirmDrivingOff) {
                AlertDialog(
                    onDismissRequest = { confirmDrivingOff = false },
                    title = { Text(carString(R.string.phone_driving_restrictions_confirm_title)) },
                    text = { Text(carString(R.string.phone_driving_restrictions_confirm_body)) },
                    confirmButton = {
                        TextButton(onClick = {
                            CarUiSettings.updateDrivingRestrictions(false)
                            confirmDrivingOff = false
                        }) { Text(carString(R.string.phone_driving_restrictions_confirm_off)) }
                    },
                    dismissButton = {
                        TextButton(onClick = { confirmDrivingOff = false }) {
                            Text(carString(R.string.phone_driving_restrictions_keep))
                        }
                    },
                )
            }
        }
        Spacer(Modifier.height(14.dp))
        SettingsGroup(carString(R.string.car_music)) {
            if (musicListsAllowed) MusicDefaultRow(
                installed = installed,
                current = CarUiSettings.defaultMusicPackage,
                expanded = musicPicker,
                onToggle = { musicPicker = !musicPicker },
            )
            if (musicPicker && musicListsAllowed) {
                Spacer(Modifier.height(8.dp))
                installed.forEach { app ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable {
                                CarUiSettings.updateDefaultMusicPackage(app.packageName)
                                MusicBridge.setDefaultPackage(app.packageName)
                                musicPicker = false
                            }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (app.icon != null) {
                            Image(app.icon.asImageBitmap(), null, Modifier.size(32.dp).clip(CircleShape),
                                contentScale = ContentScale.Crop)
                        } else {
                            Icon(Icons.Rounded.MusicNote, null, tint = CarInk, modifier = Modifier.size(26.dp))
                        }
                        Spacer(Modifier.width(12.dp))
                        Text(app.label, color = CarInk, fontSize = 15.sp, modifier = Modifier.weight(1f))
                        if (app.packageName == CarUiSettings.defaultMusicPackage) {
                            Icon(Icons.Rounded.Check, carString(R.string.car_current_default), tint = CarAccent, modifier = Modifier.size(22.dp))
                        }
                    }
                }
                if (installed.isEmpty()) {
                    Text(carString(R.string.car_no_music_apps), color = CarMuted, fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
                }
            }
            HorizontalDivider(color = CarMuted.copy(alpha = .18f))
            SettingSwitch(
                title = carString(R.string.car_autoplay),
                subtitle = carString(R.string.car_autoplay_hint),
                checked = CarUiSettings.autoPlayOnConnect,
                onCheckedChange = { CarUiSettings.updateAutoPlayOnConnect(it) },
            )
        }

        Spacer(Modifier.height(14.dp))
        SettingsGroup(carString(R.string.car_theme)) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ThemeButton(carString(R.string.car_light), Icons.Rounded.LightMode, CarUiSettings.themeMode == CarThemeMode.LIGHT,
                    Modifier.weight(1f)) { CarUiSettings.updateThemeMode(CarThemeMode.LIGHT) }
                ThemeButton(carString(R.string.car_dark), Icons.Rounded.DarkMode, CarUiSettings.themeMode == CarThemeMode.DARK,
                    Modifier.weight(1f)) { CarUiSettings.updateThemeMode(CarThemeMode.DARK) }
                ThemeButton(carString(R.string.car_auto), Icons.Rounded.DarkMode, CarUiSettings.themeMode == CarThemeMode.AUTO,
                    Modifier.weight(1f)) { CarUiSettings.updateThemeMode(CarThemeMode.AUTO) }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                carString(R.string.car_theme_hint),
                color = CarMuted, fontSize = 12.sp,
            )
        }
        Spacer(Modifier.height(14.dp))
        SettingsGroup(carString(R.string.car_wallpaper)) {
            WallpaperPicker()
        }
        Spacer(Modifier.height(6.dp))
    }
}

@Composable
private fun WallpaperPicker() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val mode = CarUiSettings.themeMode
    val split = mode == CarThemeMode.AUTO
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        CarWallpaper.entries.forEach { wallpaper ->
            val selected = CarUiSettings.wallpaper == wallpaper
            val day = remember(wallpaper) { CarWallpapers.load(context, wallpaper, dark = false) }
            val night = remember(wallpaper) { CarWallpapers.load(context, wallpaper, dark = true) }
            Column(
                Modifier
                    .weight(1f)
                    .clickable { CarUiSettings.updateWallpaper(wallpaper) },
            ) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(72.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .border(
                            width = if (selected) 2.dp else 1.dp,
                            color = if (selected) Color(0xFF2F80ED) else CarMuted.copy(alpha = .25f),
                            shape = RoundedCornerShape(12.dp),
                        )
                        .background(CarMuted.copy(alpha = .12f)),
                ) {
                    if (split) {
                        // 自动模式：一张卡里同时展示白天/暗夜两半，和 CarLife 壁纸页一致。
                        Row(Modifier.fillMaxSize()) {
                            day?.let {
                                Image(it.asImageBitmap(), carString(R.string.car_wallpaper_day, carString(wallpaper.labelRes)),
                                    Modifier.weight(1f).fillMaxHeight(), contentScale = ContentScale.Crop)
                            }
                            night?.let {
                                Image(it.asImageBitmap(), carString(R.string.car_wallpaper_night, carString(wallpaper.labelRes)),
                                    Modifier.weight(1f).fillMaxHeight(), contentScale = ContentScale.Crop)
                            }
                        }
                    } else {
                        val preview = if (mode == CarThemeMode.LIGHT) day else night
                        preview?.let {
                            Image(it.asImageBitmap(), carString(wallpaper.labelRes), Modifier.fillMaxSize(),
                                contentScale = ContentScale.Crop)
                        }
                    }
                    if (selected) {
                        Box(
                            Modifier.align(Alignment.TopEnd).padding(6.dp).size(20.dp)
                                .clip(CircleShape).background(Color(0xFF2F80ED)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(Icons.Rounded.Check, carString(R.string.car_selected), tint = Color.White, modifier = Modifier.size(18.dp))
                        }
                    }
                }
                Spacer(Modifier.height(5.dp))
                Text(
                    carString(wallpaper.labelRes),
                    color = if (selected) Color(0xFF2F80ED) else CarMuted,
                    fontSize = 12.sp,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun SettingsGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().carGlass(16.dp, CarGlass.Group).padding(14.dp)) {
        Text(title, color = CarMuted, fontSize = 12.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(8.dp))
        content()
    }
}

@Composable
private fun SettingSwitch(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = CarInk, fontSize = 16.sp)
            Text(subtitle, color = CarMuted, fontSize = 12.sp)
        }
        GlassSwitch(checked, onCheckedChange)
    }
}

@Composable
private fun MusicDefaultRow(
    installed: List<MusicApps.Entry>,
    current: String,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val label = installed.firstOrNull { it.packageName == current }?.label ?: carString(R.string.car_unset)
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = onToggle)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.MusicNote, null, tint = Color(0xFF8B6CFF), modifier = Modifier.size(28.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(carString(R.string.car_default_music), color = CarInk, fontSize = 16.sp)
            Text(label, color = CarMuted, fontSize = 12.sp)
        }
        Text(if (expanded) carString(R.string.car_collapse) else carString(R.string.car_choose), color = CarAccent, fontSize = 13.sp)
    }
}

@Composable
private fun ThemeButton(
    text: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Row(
        modifier
            .height(48.dp)
            .carGlass(12.dp, if (selected) CarGlass.Selected else CarGlass.Control)
            .clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, tint = if (selected) CarAccent else CarMuted, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(6.dp))
        Text(text, color = if (selected) CarAccent else CarInk, fontSize = 14.sp)
    }
}
