@file:Suppress("DEPRECATION")   // 平台 API / 旧图标名已废弃但当前无替代，统一在此抑制
package io.github.hypercar.ui.screens

import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.hypercar.ui.components.LocalFloatingNavBarClearance
import io.github.hypercar.R
import io.github.hypercar.core.localizedStatus
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import io.github.hypercar.ui.components.GlassSwitch
import androidx.compose.material3.Text
import androidx.compose.runtime.key
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.hypercar.carui.CarUiSettings
import io.github.hypercar.headunit.ElectricVehicleProfile
import io.github.hypercar.settings.SettingsRevision
import io.github.hypercar.settings.SettingsStore
import io.github.hypercar.settings.ProjectionTarget
import io.github.hypercar.ui.components.AdaptiveChoiceGroup
import io.github.hypercar.ui.components.GlassPanel
import io.github.hypercar.ui.components.SectionLabel
import io.github.hypercar.ui.theme.ElectricCyan
import io.github.hypercar.ui.theme.StrokeGlass
import io.github.hypercar.ui.theme.TextPrimary
import io.github.hypercar.ui.theme.TextSecondary
import io.github.hypercar.update.UpdateCenter

private enum class SettingsPage(@androidx.annotation.StringRes val title: Int) {
    Main(R.string.phone_settings),
    Car(R.string.phone_my_head_unit),
    ElectricVehicle(R.string.phone_electric_vehicles),
    HeadUnitPicker(R.string.phone_choose_a_head_unit_profile),
    Display(R.string.phone_display_and_sound),
    CarUi(R.string.phone_car_ui),
    Permissions(R.string.phone_permissions_and_background),
    Advanced(R.string.phone_advanced_settings),
    Appearance(R.string.phone_appearance),
    Developer(R.string.phone_developer_menu);

    val parent: SettingsPage get() = when (this) {
        ElectricVehicle -> HeadUnitPicker
        HeadUnitPicker -> Car
        else -> Main
    }
}

/** Settings navigation changes presentation only; all writes keep their existing handlers. */
@Composable
fun SettingsScreen(
    startup: io.github.hypercar.session.StartupReadiness,
    onRefreshSetup: () -> Unit,
    modifier: Modifier = Modifier,
    linkConnected: Boolean = false,
) {
    var pageName by rememberSaveable { mutableStateOf(SettingsPage.Main.name) }
    var electricProfile by rememberSaveable { mutableStateOf(ElectricVehicleProfile.Yadea.name) }
    val pickerState = rememberSaveableStateHolder()
    val target = remember(SettingsRevision.value) { SettingsStore.projectionTarget }
    val developerMode = remember(SettingsRevision.value) { SettingsStore.developerModeEnabled }
    val developerMenuVisible = remember(SettingsRevision.value) { SettingsStore.developerMenuVisible }
    val isSelfRenderedUi = startup.source == "car_ui"
    val page = SettingsPage.entries.firstOrNull {
        it.name == pageName &&
            (it != SettingsPage.Developer || developerMenuVisible) &&
            (it != SettingsPage.CarUi || isSelfRenderedUi)
    } ?: SettingsPage.Main
    fun open(destination: SettingsPage) { pageName = destination.name }
    BackHandler(enabled = page != SettingsPage.Main && page != SettingsPage.HeadUnitPicker) { open(page.parent) }

    if (page == SettingsPage.HeadUnitPicker) {
        pickerState.SaveableStateProvider(SettingsPage.HeadUnitPicker.name) {
            HeadUnitPickerScreen(connected = linkConnected, modifier = modifier,
                onOpenElectricVehicle = {
                    electricProfile = it.name
                    open(SettingsPage.ElectricVehicle)
                }, onClose = {
                    pickerState.removeState(SettingsPage.HeadUnitPicker.name)
                    open(SettingsPage.Car)
                })
        }
        return
    }

    Column(modifier = modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (page != SettingsPage.Main) {
                TextButton(onClick = { open(page.parent) }) { Text(stringResource(R.string.phone_back), color = ElectricCyan) }
                Spacer(Modifier.width(8.dp))
            }
            Text(stringResource(page.title), color = TextPrimary, style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(vertical = 12.dp))
        }
        key(page) {
            Column(
                modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                when (page) {
                    SettingsPage.Main -> {
                        Text(stringResource(R.string.phone_choose_a_setting), color = TextSecondary,
                            style = MaterialTheme.typography.bodySmall)
                        GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
                            SettingsMenuItem(stringResource(R.string.phone_my_head_unit), stringResource(R.string.phone_car_settings_summary)) { open(SettingsPage.Car) }
                            HorizontalDivider(color = StrokeGlass.copy(alpha = 0.5f))
                            SettingsMenuItem(stringResource(R.string.phone_display_and_sound), stringResource(R.string.phone_display_settings_summary)) { open(SettingsPage.Display) }
                            if (isSelfRenderedUi) {
                                HorizontalDivider(color = StrokeGlass.copy(alpha = 0.5f))
                                SettingsMenuItem(stringResource(R.string.phone_car_ui), stringResource(R.string.phone_car_ui_summary)) { open(SettingsPage.CarUi) }
                            }
                            HorizontalDivider(color = StrokeGlass.copy(alpha = 0.5f))
                            SettingsMenuItem(stringResource(R.string.phone_appearance), stringResource(R.string.phone_appearance_settings_summary)) { open(SettingsPage.Appearance) }
                            HorizontalDivider(color = StrokeGlass.copy(alpha = 0.5f))
                            SettingsMenuItem(stringResource(R.string.phone_permissions_and_background), stringResource(R.string.phone_permission_settings_summary)) { open(SettingsPage.Permissions) }
                            HorizontalDivider(color = StrokeGlass.copy(alpha = 0.5f))
                            SettingsMenuItem(stringResource(R.string.phone_advanced_settings), stringResource(R.string.phone_advanced_settings_summary)) { open(SettingsPage.Advanced) }
                            if (developerMenuVisible) {
                                HorizontalDivider(color = StrokeGlass.copy(alpha = 0.5f))
                                SettingsMenuItem(stringResource(R.string.phone_developer_menu)) { open(SettingsPage.Developer) }
                            }
                        }
                    }
                    SettingsPage.Car -> {
                        if (target != ProjectionTarget.Browser) AutoConnectSection(startup)
                        HeadUnitSection(target = target, connected = linkConnected && target != ProjectionTarget.Yadea,
                            onOpenPicker = { open(SettingsPage.HeadUnitPicker) })
                        if (target != ProjectionTarget.Browser) TargetCarSection()
                    }
                    SettingsPage.ElectricVehicle -> when (ElectricVehicleProfile.entries.firstOrNull { it.name == electricProfile }
                        ?: ElectricVehicleProfile.Yadea) {
                        ElectricVehicleProfile.Yadea -> ElectricVehicleSettings(target == ProjectionTarget.Yadea, linkConnected)
                    }
                    SettingsPage.Display -> {
                        CarSourceSection(startup, onRefreshSetup, connected = linkConnected,
                            title = stringResource(R.string.phone_projection_source), compact = true)
                        AudioSection()
                        ResolutionSection()
                        ScreenResourceSection()
                    }
                    SettingsPage.CarUi -> {
                        var showProjectionApps by rememberSaveable { mutableStateOf(false) }
                        CarUiSection()
                        GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
                            SettingsMenuItem(
                                stringResource(R.string.phone_projection_apps),
                                stringResource(R.string.phone_selected_apps_count, CarUiSettings.projectionPackages.size),
                            ) { showProjectionApps = true }
                        }
                        if (showProjectionApps) {
                            ProjectionAppsDialog { showProjectionApps = false }
                        }
                        VoiceAssistantSettingsSection()
                    }
                    SettingsPage.Permissions -> {
                        PermissionSettingsSection()
                        ShizukuSection()
                    }
                    SettingsPage.Appearance -> AppearanceSection()
                    SettingsPage.Advanced -> {
                        val context = LocalContext.current
                        var autoCheck by remember { mutableStateOf(UpdateCenter.startupEnabled(context)) }
                        GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
                            SwitchRow(
                                title = stringResource(R.string.phone_update_on_start),
                                subtitle = stringResource(R.string.phone_update_on_start_hint),
                                checked = autoCheck,
                                onCheckedChange = {
                                    UpdateCenter.setStartupEnabled(context, it)
                                    autoCheck = it
                                },
                            )
                        }
                        IdentitySection()
                        ResetPairingSection()
                        if (developerMode) {
                            GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
                                SwitchRow(
                                    title = stringResource(R.string.phone_show_developer_menu),
                                    subtitle = stringResource(R.string.phone_show_developer_menu_hint),
                                    checked = developerMenuVisible,
                                    onCheckedChange = { SettingsStore.developerMenuVisible = it },
                                )
                            }
                        }
                    }
                    SettingsPage.Developer -> GlassPanel(contentPadding = PaddingValues(16.dp)) {
                        Text(stringResource(R.string.phone_no_developer_options), color = TextSecondary,
                            style = MaterialTheme.typography.bodyMedium)
                    }
                    SettingsPage.HeadUnitPicker -> Unit
                }
                Spacer(Modifier.height(8.dp + LocalFloatingNavBarClearance.current))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppearanceSection() {
    AppLanguageSetting()
    val mode = remember(io.github.hypercar.settings.SettingsRevision.value) { SettingsStore.appThemeMode }
    SectionLabel(stringResource(R.string.phone_theme_mode))
    GlassPanel(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        AdaptiveChoiceGroup(
            options = io.github.hypercar.settings.AppThemeMode.entries.map { it to it.label.localizedStatus() },
            selected = mode,
            onSelect = { SettingsStore.appThemeMode = it },
            hint = stringResource(R.string.phone_theme_takes_effect),
        )
        Spacer(Modifier.height(6.dp))
        Text(stringResource(R.string.phone_phone_theme_hint), color = TextSecondary,
            style = MaterialTheme.typography.bodySmall)
    }
    GlassPanel(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        val dark = io.github.hypercar.ui.theme.LocalAppPalette.current.dark
        Text(stringResource(if (dark) R.string.phone_current_theme_dark else R.string.phone_current_theme_light),
            color = TextPrimary, style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(4.dp))
        Text(stringResource(if (dark) R.string.phone_dark_theme_palette else R.string.phone_light_theme_palette), color = TextSecondary,
            style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun SettingsMenuItem(title: String, description: String? = null, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick).padding(vertical = 16.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, color = TextPrimary, style = MaterialTheme.typography.titleSmall)
            if (description != null) {
                Text(description, color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        Spacer(Modifier.width(12.dp))
        Text("›", color = ElectricCyan, style = MaterialTheme.typography.titleLarge)
    }
}


@Composable
internal fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
    dimDisabledSubtitle: Boolean = true,
) {
    // 依赖项关闭时整行置灰、不可点（例如「待机通知」依赖「上车自动连接」）
    val rowAlpha = if (enabled) 1f else 0.45f
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
            .heightIn(min = 56.dp)
            .padding(vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = TextPrimary.copy(alpha = rowAlpha),
                modifier = Modifier.weight(1f),
            )
            GlassSwitch(
                checked = checked,
                onCheckedChange = null,
                enabled = enabled,
            )
        }
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = if (dimDisabledSubtitle) TextSecondary.copy(alpha = rowAlpha) else TextSecondary,
        )
    }
}
