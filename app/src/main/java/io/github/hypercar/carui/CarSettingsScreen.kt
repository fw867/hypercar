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
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.material.icons.rounded.DirectionsCar
import androidx.compose.material.icons.rounded.Navigation
import androidx.compose.material.icons.rounded.Palette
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
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.hypercar.R
import io.github.hypercar.ui.components.GlassSwitch
import io.github.hypercar.ui.theme.LocalAppPalette

private enum class SettingsSection(val title: Int, val icon: androidx.compose.ui.graphics.vector.ImageVector) {
    MEDIA(R.string.car_settings_media, Icons.Rounded.MusicNote),
    NAVIGATION(R.string.car_navigation, Icons.Rounded.Navigation),
    APPEARANCE(R.string.car_settings_appearance, Icons.Rounded.Palette),
    DRIVER(R.string.car_driver_side, Icons.Rounded.DirectionsCar),
}

internal val LocalMenuLook = staticCompositionLocalOf<WidgetBox?> { null }
internal val LocalSettingsDock = staticCompositionLocalOf<WidgetBox?> { null }

// Sample the sidebar palette once per composition. Never replay blur or
// animated materials for every item in a scrolling settings list.
@Composable
internal fun Modifier.settingsSurface(radius: androidx.compose.ui.unit.Dp, style: CarGlass): Modifier {
    val menu = LocalMenuLook.current
    val dock = menu ?: LocalSettingsDock.current ?: return carGlass(radius, style)
    val dark = CarDark
    fun ThemeFill.tint(): Color {
        val color = (if (dark) night else colors).first()
        return color.copy(alpha = color.alpha * opacity / 100f)
    }
    val base = dock.material?.background?.tint() ?: dock.panelTint(dark)
    if (menu != null) {
        if (!remember(menu, dark) { menu.readablePage(dark) }) return carGlass(radius, style)
    } else if (base.alpha < .5f || (base.luminance() > .45f) == dark) return carGlass(radius, style)
    if (menu != null && style == CarGlass.Page) return widgetSurface(menu)
    val accent = CarAccent
    val tint = when (style) {
        CarGlass.Selected -> androidx.compose.ui.graphics.lerp(base, accent, if (menu == null) .2f else .12f)
        CarGlass.Group -> androidx.compose.ui.graphics.lerp(base, accent, .06f)
        else -> base
    }
    val shape = RoundedCornerShape(radius)
    val width = dock.material?.width ?: dock.border.toFloat()
    val edge = dock.material?.border?.tint() ?: accent.copy(alpha = .32f)
    val panel = clip(shape).background(tint)
    return if (width <= 0f) panel else panel.border(width.dp, edge, shape)
}

@Composable
private fun menuAccent(default: Color) = if (LocalMenuLook.current != null) CarAccent else default

@Composable
fun CarSettingsPage(
    modifier: Modifier, musicListsAllowed: Boolean, players: List<MusicApps.Entry>,
    candidates: List<MusicApps.Entry>, onBack: () -> Unit,
) {
    var section by remember { mutableStateOf(SettingsSection.MEDIA) }
    androidx.activity.compose.BackHandler(onBack = onBack)
    BoxWithConstraints(modifier.fillMaxSize().settingsSurface(22.dp, CarGlass.Page).padding(10.dp)) {
        val compact = maxWidth < 480.dp
        val menuWidth = if (compact) 76.dp else (maxWidth * .25f).coerceIn(144.dp, 212.dp)
        Row(Modifier.fillMaxSize()) {
            Column(Modifier.width(menuWidth).fillMaxHeight()) {
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable(onClick = onBack)
                        .heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = if (compact) Arrangement.Center else Arrangement.Start,
                ) {
                    if (!compact) Spacer(Modifier.width(10.dp))
                    Icon(Icons.Rounded.ArrowBack, carString(R.string.car_back), tint = CarInk, modifier = Modifier.size(28.dp))
                    if (!compact) {
                        Spacer(Modifier.width(10.dp))
                        Text(carString(R.string.car_settings), color = CarInk, fontSize = 21.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                SettingsMenu(section, compact) { section = it }
            }
            VerticalDivider(Modifier.padding(horizontal = if (compact) 6.dp else 12.dp, vertical = 6.dp),
                color = CarMuted.copy(alpha = .20f))
            key(section) {
                Column(
                    Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    when (section) {
                        SettingsSection.MEDIA -> MediaSettings(musicListsAllowed, players, candidates)
                        SettingsSection.NAVIGATION -> NavigationSettings()
                        SettingsSection.APPEARANCE -> AppearanceSettings()
                        SettingsSection.DRIVER -> DriverSettings()
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsMenu(section: SettingsSection, compact: Boolean, select: (SettingsSection) -> Unit) {
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).selectableGroup(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        SettingsSection.entries.forEach { item ->
            val selected = section == item
            val shape = if (selected) Modifier.settingsSurface(14.dp, CarGlass.Selected) else Modifier
            val tab = Modifier.fillMaxWidth().then(shape).clip(RoundedCornerShape(14.dp))
                .selectable(selected, role = Role.Tab) { select(item) }
                .heightIn(min = 52.dp)
            val label = carString(item.title)
            val color = if (selected) CarAccent else CarInk
            val weight = if (selected) FontWeight.SemiBold else FontWeight.Medium
            if (compact) {
                Column(tab.padding(vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(item.icon, null, tint = color, modifier = Modifier.size(22.dp))
                    Text(label, color = color, fontSize = 13.sp, fontWeight = weight,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                }
            } else {
                Row(tab.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(item.icon, null, tint = if (selected) CarAccent else CarMuted, modifier = Modifier.size(24.dp))
                    Spacer(Modifier.width(10.dp))
                    Text(label, color = color, fontSize = 17.sp, fontWeight = weight)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DriverSettings() {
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
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NavigationSettings() {
    val maps = MapApps.installed(androidx.compose.ui.platform.LocalContext.current)
    val selectedMap = MapApps.resolve(CarUiSettings.defaultMap, maps)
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
        if (selectedMap == MapProvider.AMAP_AUTO) {
            Text(carString(R.string.car_amap_auto_hint), color = CarMuted, fontSize = 12.sp)
        } else if (selectedMap == MapProvider.BAIDU) {
            Text(carString(R.string.car_baidu_maps_hint), color = CarMuted, fontSize = 12.sp)
        }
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
}

@Composable
private fun MediaSettings(musicListsAllowed: Boolean, players: List<MusicApps.Entry>, candidates: List<MusicApps.Entry>) {
    SettingsGroup(carString(R.string.car_music)) {
        SettingSwitch(
            title = carString(R.string.car_autoplay),
            subtitle = carString(R.string.car_autoplay_hint),
            checked = CarUiSettings.autoPlayOnConnect,
            onCheckedChange = { CarUiSettings.updateAutoPlayOnConnect(it) },
        )
        HorizontalDivider(color = CarMuted.copy(alpha = .18f))
        if (musicListsAllowed) {
            DefaultMusicPicker(players)
            HorizontalDivider(color = CarMuted.copy(alpha = .18f))
        }
        val audio = CarUiSettings.videoAudio
        var confirmAudio by remember { mutableStateOf(false) }
        SettingSwitch(
            title = carString(R.string.car_video_audio),
            subtitle = carString(R.string.car_video_audio_hint),
            checked = audio.enabled,
            onCheckedChange = {
                if (it && audio == VideoAudioPreference.UNCONFIRMED) confirmAudio = true
                else CarUiSettings.updateVideoAudio(it)
            },
        )
        // Keep confirmation inside the projected display, including on small head units.
        if (confirmAudio && audio == VideoAudioPreference.UNCONFIRMED) {
            Text(carString(R.string.car_video_audio_disclaimer), color = CarInk, fontSize = 16.sp)
            Text(carString(R.string.car_video_audio_terms), color = CarInk, fontSize = 14.sp)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { confirmAudio = false }) { Text(carString(R.string.car_cancel), color = CarInk) }
                Button(onClick = {
                    confirmAudio = false
                    CarUiSettings.updateVideoAudio(true, agreed = true)
                }) { Text(carString(R.string.car_video_audio_agree)) }
            }
        }
    }
    if (musicListsAllowed) SettingsGroup(carString(R.string.car_music_card_mode)) {
        MusicCardModePicker(mutedColor = CarMuted, candidates = candidates)
    }
}

@Composable
private fun DefaultMusicPicker(installed: List<MusicApps.Entry>) {
    var musicPicker by remember { mutableStateOf(false) }
    MusicDefaultRow(
        installed = installed,
        current = CarUiSettings.defaultMusicPackage,
        expanded = musicPicker,
        onToggle = { musicPicker = !musicPicker },
    )
    if (musicPicker) {
        Spacer(Modifier.height(8.dp))
        installed.forEach { app ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable {
                        CarUiSettings.updateDefaultMusicPackage(app.packageName)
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
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppearanceSettings() {
    SettingsGroup(carString(R.string.car_desktop_style)) {
        val current = CarUiSettings.nextDesktop
        Text(carString(R.string.theme_reconnect), color = CarMuted, fontSize = 14.sp)
        FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val shelf by ThemeLibrary.shelf.collectAsState()
            shelf.installed.values.filterNot { it.pack.legacy }.forEach { installed ->
                val pack = installed.pack
                val label = when {
                    pack.id == pack.style.id -> carString(pack.style.label)
                    pack.id == "classic_split" && installed.source == ThemeSource.BUNDLED -> carString(R.string.theme_classic_split)
                    else -> pack.name
                }
                AppearanceButton(label, Icons.Rounded.Palette,
                    current.matches(pack), Modifier.widthIn(min = 124.dp).weight(1f)) {
                    CarUiSettings.applyTheme(installed)
                }
            }
        }
        if (!current.fixed) {
            Spacer(Modifier.height(8.dp))
            SettingSwitch(
                title = carString(R.string.car_nav_music_card),
                subtitle = carString(R.string.car_nav_music_card_hint),
                checked = CarUiSettings.navigationMusicCard,
                onCheckedChange = CarUiSettings::updateNavigationMusicCard,
            )
        }
    }
    SettingsGroup(carString(R.string.car_theme)) {
        Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            AppearanceButton(carString(R.string.car_light), Icons.Rounded.LightMode, CarUiSettings.themeMode == CarThemeMode.LIGHT,
                Modifier.weight(1f)) { CarUiSettings.updateThemeMode(CarThemeMode.LIGHT) }
            AppearanceButton(carString(R.string.car_dark), Icons.Rounded.DarkMode, CarUiSettings.themeMode == CarThemeMode.DARK,
                Modifier.weight(1f)) { CarUiSettings.updateThemeMode(CarThemeMode.DARK) }
            AppearanceButton(carString(R.string.car_auto), Icons.Rounded.DarkMode, CarUiSettings.themeMode == CarThemeMode.AUTO,
                Modifier.weight(1f)) { CarUiSettings.updateThemeMode(CarThemeMode.AUTO) }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            carString(R.string.car_theme_hint),
            color = CarMuted, fontSize = 12.sp,
        )
    }
    SettingsGroup(carString(R.string.car_wallpaper)) {
        if (LocalDesktopPack.current?.wallpaper != null || CarUiCaster.activeDesktop.photo != null)
            Text(carString(R.string.theme_wallpaper_active), color = CarMuted, fontSize = 13.sp)
        else WallpaperPicker()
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
                            color = if (selected) menuAccent(Color(0xFF2F80ED)) else CarMuted.copy(alpha = .25f),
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
                                .clip(CircleShape).background(menuAccent(Color(0xFF2F80ED))),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(Icons.Rounded.Check, carString(R.string.car_selected),
                                tint = if (LocalMenuLook.current != null && CarDark) Color.Black else Color.White,
                                modifier = Modifier.size(18.dp))
                        }
                    }
                }
                Spacer(Modifier.height(5.dp))
                Text(
                    carString(wallpaper.labelRes),
                    color = if (selected) menuAccent(Color(0xFF2F80ED)) else CarMuted,
                    fontSize = 12.sp,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun SettingsGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().settingsSurface(16.dp, CarGlass.Group).padding(14.dp)) {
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
        val base = LocalAppPalette.current
        val style = LocalDesktopStyle.current
        val look = LocalMenuLook.current
        val accent = CarAccent
        val palette = remember(base, style, look, accent) {
            if (look != null) base.copy(accent = accent, onAccent = if (base.dark) Color.Black else Color.White)
            else if (style == DesktopStyle.LIQUID) base else style.palette(base.dark).let {
                base.copy(accent = it.accent, onAccent = it.background, secondaryText = it.muted)
            }
        }
        CompositionLocalProvider(LocalAppPalette provides palette) { GlassSwitch(checked, onCheckedChange) }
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
        Icon(Icons.Rounded.MusicNote, null, tint = menuAccent(Color(0xFF8B6CFF)), modifier = Modifier.size(28.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(carString(R.string.car_default_music), color = CarInk, fontSize = 16.sp)
            Text(label, color = CarMuted, fontSize = 12.sp)
        }
        Text(if (expanded) carString(R.string.car_collapse) else carString(R.string.car_choose), color = CarAccent, fontSize = 13.sp)
    }
}

@Composable
private fun AppearanceButton(
    text: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Row(
        modifier
            .heightIn(min = 48.dp)
            .settingsSurface(12.dp, if (selected) CarGlass.Selected else CarGlass.Control)
            .selectable(selected, role = Role.RadioButton, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, tint = if (selected) CarAccent else CarMuted, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(6.dp))
        Text(text, color = if (selected) CarAccent else CarInk, fontSize = 14.sp)
    }
}
