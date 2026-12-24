@file:Suppress("DEPRECATION")   // 平台 API / 旧图标名已废弃但当前无替代，统一在此抑制
package io.github.hypercar.ui.screens

import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.hypercar.ui.components.LocalFloatingNavBarClearance
import io.github.hypercar.R
import io.github.hypercar.core.localizedStatus
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.Icons
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.TextButton
import io.github.hypercar.ui.components.GlassSwitch
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.key
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.unit.dp
import io.github.hypercar.headunit.displayText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.hypercar.carui.CarUiSettings
import io.github.hypercar.headunit.ElectricVehicleProfile
import io.github.hypercar.perm.AppPermissions
import io.github.hypercar.perm.PermGroup
import io.github.hypercar.session.CarLifeShortcutHost
import io.github.hypercar.session.CarWithSourceProvider
import io.github.hypercar.session.CarLifeSourcePolicy
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.session.PairingEvidence
import io.github.hypercar.session.JoviCarLifeShortcut
import io.github.hypercar.session.StartupRequirements
import io.github.hypercar.session.HonorCarLifeShortcut
import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.headunit.Hcp3Trial
import io.github.hypercar.headunit.profileLanguage
import io.github.hypercar.settings.PairedReceiver
import io.github.hypercar.settings.PhoneMacSource
import io.github.hypercar.settings.SettingsRevision
import io.github.hypercar.settings.SettingsStore
import io.github.hypercar.settings.InstrumentMusicMode
import io.github.hypercar.settings.FillAction
import io.github.hypercar.settings.HardwareVideoSupport
import io.github.hypercar.settings.VideoHardwareCapabilities
import io.github.hypercar.settings.fillAction
import io.github.hypercar.settings.ProjectionTarget
import io.github.hypercar.shizuku.ShizukuState
import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.ui.components.AdaptiveChoiceGroup
import io.github.hypercar.ui.components.CarBrandBadge
import io.github.hypercar.ui.components.CapsuleButton
import io.github.hypercar.ui.components.GlassPanel
import io.github.hypercar.ui.components.InfoRow
import io.github.hypercar.ui.components.SectionLabel
import io.github.hypercar.ui.theme.AmberWarning
import io.github.hypercar.ui.theme.CoralError
import io.github.hypercar.ui.theme.ElectricCyan
import io.github.hypercar.ui.theme.MintGreen
import io.github.hypercar.ui.theme.StrokeGlass
import io.github.hypercar.ui.theme.SurfaceInset
import io.github.hypercar.ui.theme.TextPrimary
import io.github.hypercar.ui.theme.TextSecondary
import io.github.hypercar.update.UpdateCenter

/**
 * 分辨率预设（**兜底用**）。实际分辨率以车机 `/info` 回报为准，手机回报实际
 * 编码尺寸后还会再覆盖一次；只有两者都拿不到时才落到这里。宽度均为偶数。
 */
private val FpsOptions = listOf(30, 60)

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
            labelStyle = MaterialTheme.typography.labelMedium,
        )
        Spacer(Modifier.height(12.dp))
        Text(stringResource(R.string.phone_theme_takes_effect), color = TextSecondary,
            style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(6.dp))
        Text(stringResource(R.string.phone_phone_theme_hint), color = TextSecondary,
            style = MaterialTheme.typography.bodySmall)
    }
    GlassPanel(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
        val dark = io.github.hypercar.ui.theme.LocalAppPalette.current.dark
        Text(stringResource(if (dark) R.string.phone_current_theme_dark else R.string.phone_current_theme_light),
            color = TextPrimary, style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(6.dp))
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
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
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

/* ---------- Shizuku ---------- */

/**
 * Shizuku 入口。
 *
 * 之前只有一个**只读**状态芯片（`StatChips.ShizukuChip`），而 `requestPermissionIfNeeded`
 * 从未被调用——用户看到"未启用 Shizuku"却没有任何地方可以授权。这里按四种状态给出
 * 对应的下一步动作：安装 → 打开 → 授权 → 已就绪。
 */
@Composable
private fun ShizukuSection() {
    val context = LocalContext.current
    val state by ShizukuTools.status.collectAsStateWithLifecycle()

    val (statusText, statusColor) = when (state) {
        ShizukuState.Ready -> stringResource(R.string.phone_shizuku_ready) to MintGreen
        ShizukuState.NotGranted -> stringResource(R.string.phone_running_authorization_required) to AmberWarning
        ShizukuState.NotRunning -> stringResource(R.string.phone_installed_stopped) to AmberWarning
        ShizukuState.NotInstalled -> stringResource(R.string.phone_not_installed) to TextSecondary
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionLabel(text = stringResource(R.string.phone_shizuku_authorization))
        GlassPanel(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(statusColor),
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = state.label(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextPrimary,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelSmall,
                    color = statusColor,
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = state.hint(),
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(12.dp))

            when (state) {
                ShizukuState.NotInstalled -> CapsuleButton(
                    text = stringResource(R.string.phone_install_shizuku),
                    onClick = { ShizukuTools.openShizukuSite(context) },
                    modifier = Modifier.fillMaxWidth(),
                    filled = true,
                )

                ShizukuState.NotRunning -> CapsuleButton(
                    text = stringResource(R.string.phone_start_shizuku_service),
                    onClick = {
                        if (!ShizukuTools.openShizukuApp(context)) {
                            ShizukuTools.openShizukuSite(context)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    filled = true,
                )

                ShizukuState.NotGranted -> CapsuleButton(
                    text = stringResource(R.string.phone_request_authorization),
                    onClick = {
                        ShizukuTools.requestPermissionIfNeeded()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    filled = true,
                )

                ShizukuState.Ready -> CapsuleButton(
                    text = stringResource(R.string.phone_refresh),
                    onClick = {
                        ShizukuTools.refresh(context)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    filled = false,
                )
            }


        }
    }
}

@Composable
private fun ShizukuState.label(): String = when (this) {
    ShizukuState.Ready -> stringResource(R.string.phone_shizuku_authorized)
    ShizukuState.NotGranted -> stringResource(R.string.phone_shizuku_service_running)
    ShizukuState.NotRunning -> stringResource(R.string.phone_shizuku_installed_service_stopped)
    ShizukuState.NotInstalled -> stringResource(R.string.phone_shizuku_not_detected)
}

@Composable
private fun ShizukuState.hint(): String = when (this) {
    ShizukuState.Ready -> stringResource(R.string.phone_shizuku_authorized_hint)
    ShizukuState.NotGranted ->
        stringResource(R.string.phone_shizuku_request_hint)
    ShizukuState.NotRunning ->
        stringResource(R.string.phone_shizuku_start_hint)
    ShizukuState.NotInstalled ->
        stringResource(R.string.phone_shizuku_install_hint)
}

/* ---------- 设备身份（蓝牙 MAC） ---------- */

/**
 * 本机蓝牙 MAC：免 Shizuku 的手动入口。
 *
 * Android 6.0+ 应用层拿不到本机蓝牙地址，读 `settings/secure` 又要 Shizuku/root。
 * 部分接收端会核对 iAP2、mDNS 上报的身份与蓝牙配对地址。
 * 未收到车机邀请时，可填写本机真实蓝牙地址后重新连接。
 */
@Composable
private fun IdentitySection() {
    var dialogVisible by remember { mutableStateOf(false) }
    val version = SettingsRevision.value
    val saved = remember(version) { SettingsStore.savedPhoneMac.selection() }
    val pseudo = remember(version) { SettingsStore.stableDeviceId }
    val id85 = remember(version) { HeadUnitProfiles.current().id == HeadUnitProfiles.BMW_ID85.id }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionLabel(text = stringResource(R.string.phone_device_identity_bluetooth_mac))
        GlassPanel(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = saved.address ?: stringResource(R.string.phone_automatic),
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontFamily = FontFamily.Monospace,
                        ),
                        color = if (saved.address != null) ElectricCyan else TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = when {
                            saved.address == null -> stringResource(R.string.phone_fallback_identifier, pseudo)
                            saved.source == PhoneMacSource.EXPLICIT -> stringResource(R.string.phone_manually_specified_address)
                            saved.source == PhoneMacSource.HISTORY -> stringResource(R.string.phone_previously_saved_address)
                            else -> stringResource(R.string.phone_automatically_saved_default_address)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                CapsuleButton(
                    text = stringResource(R.string.phone_enter_address),
                    onClick = { dialogVisible = true },
                    modifier = Modifier.height(44.dp),
                    filled = false,
                    contentColor = ElectricCyan,
                    borderColor = ElectricCyan.copy(alpha = 0.6f),
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = if (id85) stringResource(R.string.phone_automatic_address_reconnect_hint)
                    else stringResource(R.string.phone_automatic_address_hint),
                style = MaterialTheme.typography.labelSmall,
                color = TextSecondary.copy(alpha = 0.75f),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }

    if (dialogVisible) {
        ManualBtMacDialog(
            initial = saved.address.orEmpty(),
            onDismiss = { dialogVisible = false },
            onCleared = {
                SettingsStore.manualBtMac = null
                HyperCarRepo.refreshSystemState()
                dialogVisible = false
            },
            onSaved = { value ->
                SettingsStore.manualBtMac = value
                HyperCarRepo.refreshSystemState()
                dialogVisible = false
            },
        )
    }
}

/** 手动填写本机蓝牙 MAC（格式校验后才允许保存）。 */
@Composable
private fun ManualBtMacDialog(
    initial: String,
    onDismiss: () -> Unit,
    onCleared: () -> Unit,
    onSaved: (String) -> Unit,
) {
    var text by rememberSaveable { mutableStateOf(initial) }
    val trimmed = text.trim()
    val valid = io.github.hypercar.net.PhoneIdentitySnapshot.normalize(trimmed) != null

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(io.github.hypercar.ui.theme.ScrimDeepSpace)
                .pointerInput(Unit) { detectTapGestures { onDismiss() } }
                .padding(20.dp)
                .navigationBarsPadding(),
            contentAlignment = Alignment.Center,
        ) {
            GlassPanel(
                modifier = Modifier
                    .fillMaxWidth()
                    .pointerInput(Unit) { detectTapGestures { } },
                contentPadding = PaddingValues(20.dp),
            ) {
                Text(
                    text = stringResource(R.string.phone_phone_bluetooth_mac),
                    style = MaterialTheme.typography.titleLarge,
                    color = TextPrimary,
                )
                Text(
                    text = stringResource(R.string.phone_phone_mac_instructions,
                        "adb shell settings get secure bluetooth_address\n"),
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                    modifier = Modifier.padding(top = 6.dp, bottom = 16.dp),
                )
                DialogTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = stringResource(R.string.phone_phone_mac_example),
                    keyboardType = KeyboardType.Ascii,
                )
                if (trimmed.isNotEmpty() && !valid) {
                    Text(
                        text = stringResource(R.string.phone_invalid_mac_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = CoralError,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
                Spacer(modifier = Modifier.height(18.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CapsuleButton(
                        text = stringResource(R.string.phone_clear),
                        onClick = onCleared,
                        modifier = Modifier.height(44.dp),
                        filled = false,
                        contentColor = AmberWarning,
                        borderColor = AmberWarning.copy(alpha = 0.5f),
                    )
                    Spacer(modifier = Modifier.weight(1f))
                    CapsuleButton(
                        text = stringResource(R.string.phone_cancel),
                        onClick = onDismiss,
                        modifier = Modifier.height(44.dp),
                        filled = false,
                        contentColor = TextSecondary,
                        borderColor = StrokeGlass,
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    CapsuleButton(
                        text = stringResource(R.string.phone_save),
                        onClick = { onSaved(trimmed) },
                        modifier = Modifier.height(44.dp),
                        enabled = valid,
                        filled = true,
                    )
                }
            }
        }
    }
}

/* ---------- 权限与系统设置 ---------- */

/**
 * 设置页的权限入口（与首页的「权限检查」卡互补）：
 * 首页卡片在必需项齐备后会隐藏/可收起，这里**常驻**，方便随时回来复查或改系统开关。
 */
@Composable
private fun PermissionSettingsSection() {
    val context = LocalContext.current
    var version by remember { mutableIntStateOf(0) }
    val summary = remember(version) { AppPermissions.summary(context) }
    val missing = remember(version) { AppPermissions.missingRequired(context) }

    // 从系统设置页返回后自动刷新状态
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) version++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { version++ }
    val carCallAccess = remember(version) { io.github.hypercar.iap2.Iap2InCallService.access(context) }
    val missingPhonePermissions = buildList {
        if (!carCallAccess.phoneState) add(Manifest.permission.READ_PHONE_STATE)
        if (!carCallAccess.callPhone) add(Manifest.permission.CALL_PHONE)
    }
    val missingPhoneListPermissions = remember(context, version) {
        listOf(Manifest.permission.READ_CONTACTS, Manifest.permission.READ_CALL_LOG).filter {
            context.checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED
        }
    }

    val essentialsOk = missing.isEmpty()
    val missingNames = buildList {
        if (!summary.nearby) add(stringResource(R.string.phone_nearby_devices))
        if (summary.locationRequired && !summary.location) add(stringResource(R.string.phone_location))
        if (summary.notificationRequired && !summary.notification) add(stringResource(R.string.phone_notifications))
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionLabel(text = stringResource(R.string.phone_permissions_and_system_settings))
        GlassPanel(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (essentialsOk) stringResource(R.string.phone_required_permissions_granted) else stringResource(R.string.phone_missing_required_permissions, missingNames.size),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (essentialsOk) MintGreen else AmberWarning,
                    )
                    Text(
                        text = if (essentialsOk) {
                            stringResource(R.string.phone_nearby_notification_granted)
                        } else {
                            stringResource(R.string.phone_missing_permissions_message, missingNames.joinToString(stringResource(R.string.phone_list_separator)))
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = stringResource(R.string.phone_refresh),
                    style = MaterialTheme.typography.labelMedium,
                    color = ElectricCyan,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { version++ }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                )
            }

            if (!essentialsOk) {
                Spacer(modifier = Modifier.height(10.dp))
                CapsuleButton(
                    text = stringResource(R.string.phone_grant_missing_permissions),
                    onClick = {
                        val all = missing.flatMap { AppPermissions.perms(it).toList() }.distinct()
                        if (all.isNotEmpty()) launcher.launch(all.toTypedArray())
                    },
                    modifier = Modifier.fillMaxWidth(),
                    filled = true,
                )
            }

            Spacer(modifier = Modifier.height(6.dp))
            HorizontalDivider(color = StrokeGlass.copy(alpha = 0.5f))

            if (!summary.locationRequired) {
                val locationOff = remember(version) { AppPermissions.systemLocationEnabled(context) == false }
                var requested by remember { mutableStateOf(false) }
                InfoRow(
                    label = stringResource(R.string.phone_wifi_precise_location),
                    value = stringResource(when {
                        !summary.location && !requested -> R.string.phone_request_permission
                        !summary.location -> R.string.phone_open_settings
                        locationOff -> R.string.phone_wifi_enable_location
                        else -> R.string.phone_granted
                    }),
                    onClick = {
                        when {
                            !summary.location && !requested -> {
                                requested = true
                                launcher.launch(AppPermissions.perms(PermGroup.Location))
                            }
                            summary.location && locationOff -> AppPermissions.openLocationSettings(context)
                            else -> AppPermissions.openAppDetails(context)
                        }
                    },
                )
                Text(
                    text = stringResource(R.string.phone_wifi_precise_location_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                )
            }
            InfoRow(
                label = stringResource(R.string.phone_autostart),
                value = when (summary.autostart) {
                    true -> stringResource(R.string.phone_allowed)
                    false -> stringResource(R.string.phone_blocked)
                    null -> stringResource(R.string.phone_open_settings)
                },
                onClick = {
                    if (!AppPermissions.openAutostartSettings(context)) {
                        AppPermissions.openAppDetails(context)
                    }
                },
            )
            InfoRow(
                label = stringResource(R.string.phone_battery_optimization_exemption),
                value = if (summary.batteryWhitelisted) stringResource(R.string.phone_exempt) else stringResource(R.string.phone_open_settings),
                onClick = { AppPermissions.requestIgnoreBatteryOptimizations(context) },
            )
            InfoRow(
                label = stringResource(R.string.phone_overlay_system_setting),
                value = if (summary.overlay) stringResource(R.string.phone_allowed) else stringResource(R.string.phone_open_settings),
                onClick = { AppPermissions.openOverlaySettings(context) },
            )
            InfoRow(
                label = stringResource(R.string.phone_music_card_notification_access),
                value = if (io.github.hypercar.carui.MusicBridge.hasAccess(context)) stringResource(R.string.phone_granted) else stringResource(R.string.phone_open_settings),
                onClick = { io.github.hypercar.carui.MusicBridge.openAccessSettings(context) },
            )
            InfoRow(
                label = stringResource(R.string.phone_phone_state),
                value = when {
                    !carCallAccess.phoneState -> stringResource(R.string.phone_request_permission)
                    !carCallAccess.callPhone -> stringResource(R.string.phone_grant_dialing_permission)
                    carCallAccess.canManage -> stringResource(R.string.phone_granted_system_call_controls_available)
                    else -> stringResource(R.string.phone_granted_system_call_controls_unavailable)
                },
                onClick = {
                    if (missingPhonePermissions.isEmpty()) AppPermissions.openAppDetails(context)
                    else launcher.launch(missingPhonePermissions.toTypedArray())
                },
            )
            InfoRow(
                label = stringResource(R.string.phone_microphone),
                value = if (summary.microphone) stringResource(R.string.phone_granted) else stringResource(R.string.phone_request_permission),
                onClick = {
                    if (summary.microphone) AppPermissions.openAppDetails(context)
                    else launcher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                },
            )
            InfoRow(
                label = stringResource(R.string.phone_car_lists),
                value = stringResource(when (missingPhoneListPermissions.size) {
                    0 -> R.string.phone_granted
                    1 -> R.string.phone_car_lists_partial
                    else -> R.string.phone_request_permission
                }),
                onClick = {
                    if (missingPhoneListPermissions.isEmpty()) AppPermissions.openAppDetails(context)
                    else launcher.launch(missingPhoneListPermissions.toTypedArray())
                },
            )
            InfoRow(
                label = stringResource(R.string.phone_system_permission_settings),
                value = stringResource(R.string.phone_open),
                onClick = { AppPermissions.openAppDetails(context) },
            )

            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.phone_system_settings_state_hint),
                style = MaterialTheme.typography.labelSmall,
                color = TextSecondary.copy(alpha = 0.75f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/* ---------- 目标车机 ---------- */

@Composable
private fun TargetCarSection() {
    val revision = io.github.hypercar.settings.SettingsRevision.value
    val targetMac = SettingsStore.targetCarMac
    var expanded by rememberSaveable { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val selectCar = rememberCarSelection()
    val scope = rememberCoroutineScope()
    var pendingClear by remember { mutableStateOf<Pair<String, String>?>(null) }
    var clearing by remember { mutableStateOf(false) }
    val enhanced = remember(expanded, revision) {
        io.github.hypercar.autowake.CarCompanionWake.associatedAddresses(context)
    }
    // 已配对设备（下拉候选）。BLUETOOTH_CONNECT 未授予时给空表，
    // 保留未指定目标和历史记录，不执行主动扫描。
    val bonded = remember(expanded) {
        runCatching {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                emptyList<PairedReceiver>()
            } else {
                BluetoothAdapter.getDefaultAdapter()
                    ?.bondedDevices
                    ?.map { PairedReceiver(it.address, it.name.orEmpty()) }
                    .orEmpty()
            }
        }.getOrDefault(emptyList())
    }

    // Keep saved CarPlay receivers visible even if their system Bluetooth bond was removed.
    val language = remember(context, LocalConfiguration.current) { context.profileLanguage() }
    val candidates = remember(bonded, revision, language) {
        val catalog = HeadUnitProfiles.catalog()
        val history = SettingsStore.pairedCars.mapNotNull(PairedReceiver::fromRecord)
        (bonded.filter { it.deviceName != null } + history + bonded)
            .distinctBy { it.mac.uppercase(java.util.Locale.ROOT) }.map { receiver ->
                val label = receiver.displayName { id ->
                    val selection = catalog.select(id)
                    (selection.profile ?: selection.lockedProfile)?.displayText(language)?.label
                }
                receiver to label
            }.sortedBy { it.second }
    }
    val targetName = SettingsStore.targetCarName ?: candidates.firstOrNull { (receiver, _) ->
        receiver.mac.equals(targetMac, true) && receiver.fallbackProfileId != null
    }?.second ?: targetMac ?: stringResource(R.string.phone_no_head_unit_selected)

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionLabel(text = stringResource(R.string.phone_target_head_unit))
        GlassPanel(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Box {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { expanded = true }
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = targetName,
                            style = MaterialTheme.typography.titleMedium,
                            color = if (targetMac == null) TextSecondary else TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = stringResource(R.string.phone_choose_target_for_discovery),
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary,
                        )
                    }
                    Text(
                        text = "▾",
                        style = MaterialTheme.typography.titleMedium,
                        color = ElectricCyan,
                    )
                }
                DropdownMenu(
                    expanded = expanded,
                    onDismissRequest = { expanded = false },
                    modifier = Modifier.width(352.dp),
                    shape = RoundedCornerShape(14.dp),
                    containerColor = SurfaceInset,
                    border = androidx.compose.foundation.BorderStroke(1.dp, StrokeGlass),
                ) {
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(
                                    text = stringResource(R.string.phone_any_head_unit),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (targetMac == null) ElectricCyan else TextPrimary,
                                )
                                Text(
                                    text = stringResource(R.string.phone_any_head_unit_hint),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TextSecondary,
                                )
                            }
                        },
                        onClick = {
                            selectCar(null, null)
                            expanded = false
                        },
                    )
                    if (candidates.isNotEmpty()) {
                        HorizontalDivider(color = StrokeGlass)
                        candidates.forEach { (receiver, name) ->
                            val mac = receiver.mac
                            val pairedAt = SettingsStore.pairedCarAt(mac)
                            val paired = SettingsStore.isCarPaired(mac)
                            DropdownMenuItem(
                                text = {
                                    Column {
                                        Text(
                                            text = name.ifBlank { stringResource(R.string.phone_unnamed_device) },
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = if (mac.equals(targetMac, ignoreCase = true)) ElectricCyan else TextPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            if (paired) {
                                                TargetCarBadge(if (pairedAt != null) stringResource(R.string.phone_paired_age_prefix, agoText(pairedAt)) else stringResource(R.string.phone_paired))
                                            }
                                            if (enhanced.any { it.equals(mac, ignoreCase = true) }) {
                                                if (paired) Spacer(modifier = Modifier.width(6.dp))
                                                TargetCarBadge(stringResource(R.string.phone_enhanced_discovery))
                                            }
                                        }
                                        Text(
                                            text = mac,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = TextSecondary,
                                        )
                                    }
                                },
                                onClick = {
                                    expanded = false
                                    selectCar(mac, receiver.deviceName)
                                },
                                trailingIcon = if (paired) ({
                                    TextButton(
                                        enabled = !clearing,
                                        onClick = {
                                            expanded = false
                                            pendingClear = mac to name
                                        },
                                    ) {
                                        Text(stringResource(R.string.phone_clear_pairing), color = AmberWarning, style = MaterialTheme.typography.labelMedium)
                                    }
                                }) else null,
                            )
                        }
                    }
                }
            }
        }
    }

    val pending = pendingClear
    if (pending != null) {
        ResetPairingDialog(
            targetName = pending.second.ifBlank { stringResource(R.string.phone_unnamed_device) },
            onDismiss = { pendingClear = null },
            onConfirm = {
                pendingClear = null
                clearing = true
                scope.launch {
                    try {
                        val result = HyperCarRepo.resetPairingIdentity(pending.first)
                        android.widget.Toast.makeText(context, result.localizedStatus(context), android.widget.Toast.LENGTH_LONG).show()
                    } finally { clearing = false }
                }
            },
        )
    }

}

@Composable
private fun ResetPairingSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var resetConfirm by remember { mutableStateOf(false) }
    var resetting by remember { mutableStateOf(false) }
    GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                .clickable(enabled = !resetting) { resetConfirm = true }.padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.phone_clear_all_pairing_identities), style = MaterialTheme.typography.titleSmall, color = AmberWarning)
                Text(
                    stringResource(R.string.phone_reset_pairing_hint),
                    style = MaterialTheme.typography.bodySmall, color = TextSecondary,
                )
            }
            Text("›", style = MaterialTheme.typography.titleLarge, color = AmberWarning)
        }
    }
    if (resetConfirm) {
        ResetPairingDialog(
            onDismiss = { resetConfirm = false },
            onConfirm = {
                resetConfirm = false
                resetting = true
                scope.launch {
                    try {
                        val result = HyperCarRepo.resetAllPairingIdentities()
                        android.widget.Toast.makeText(context, result.localizedStatus(context), android.widget.Toast.LENGTH_LONG).show()
                    } finally { resetting = false }
                }
            },
        )
    }
}

@Composable
private fun TargetCarBadge(text: String) {
    Text(text = text, style = MaterialTheme.typography.labelSmall, color = ElectricCyan,
        maxLines = 1,
        modifier = Modifier.background(ElectricCyan.copy(alpha = 0.14f), RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 1.dp),
    )
}

/** 「重置配对身份」确认弹窗：写清会删什么、以及车机端也要删。 */
@Composable
internal fun ResetPairingDialog(
    targetName: String? = null,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(io.github.hypercar.ui.theme.ScrimDeepSpace)
                .pointerInput(Unit) { detectTapGestures { onDismiss() } }
                .padding(20.dp)
                .navigationBarsPadding(),
            contentAlignment = Alignment.Center,
        ) {
            GlassPanel(
                modifier = Modifier
                    .fillMaxWidth()
                    .pointerInput(Unit) { detectTapGestures { } },
                contentPadding = PaddingValues(20.dp),
            ) {
                Text(
                    text = if (targetName == null) stringResource(R.string.phone_clear_all_pairing_identities) else stringResource(R.string.phone_reset_head_unit_pairing),
                    style = MaterialTheme.typography.titleLarge,
                    color = TextPrimary,
                )
                Text(
                    text = if (targetName == null) {
                        stringResource(R.string.phone_reset_all_warning)
                    } else stringResource(R.string.phone_reset_single_warning, targetName),
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                    modifier = Modifier.padding(top = 6.dp),
                )
                Spacer(modifier = Modifier.height(20.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Spacer(modifier = Modifier.weight(1f))
                    CapsuleButton(
                        text = stringResource(R.string.phone_cancel),
                        onClick = onDismiss,
                        modifier = Modifier.height(44.dp),
                        filled = false,
                        contentColor = TextSecondary,
                        borderColor = StrokeGlass,
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    CapsuleButton(
                        text = if (targetName == null) stringResource(R.string.phone_clear_all) else stringResource(R.string.phone_clear_this_head_unit),
                        onClick = onConfirm,
                        modifier = Modifier.height(44.dp),
                        filled = true,
                        contentColor = io.github.hypercar.ui.theme.InkBlack,
                        borderColor = AmberWarning,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DialogTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    keyboardType: KeyboardType,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, style = MaterialTheme.typography.labelSmall) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        shape = RoundedCornerShape(14.dp),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = SurfaceInset,
            unfocusedContainerColor = SurfaceInset,
            focusedTextColor = TextPrimary,
            unfocusedTextColor = TextPrimary,
            cursorColor = ElectricCyan,
            focusedLabelColor = ElectricCyan,
            unfocusedLabelColor = TextSecondary,
            focusedIndicatorColor = ElectricCyan,
            unfocusedIndicatorColor = StrokeGlass,
        ),
        modifier = Modifier.fillMaxWidth(),
    )
}

/* ---------- 分辨率 / 帧率 ---------- */

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ResolutionSection() {
    var widthText by rememberSaveable { mutableStateOf(SettingsStore.videoWidth.toString()) }
    var heightText by rememberSaveable { mutableStateOf(SettingsStore.videoHeight.toString()) }
    var fps by rememberSaveable { mutableStateOf(SettingsStore.videoFps) }
    var videoCodec by rememberSaveable { mutableStateOf(SettingsStore.videoCodec) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionLabel(text = stringResource(R.string.phone_resolution_and_frame_rate))
        GlassPanel(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
        ) {
            Text(
                text = stringResource(R.string.phone_fallback_resolution_hint),
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary,
            )
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = widthText,
                    onValueChange = { s ->
                        widthText = s.filter { it.isDigit() }.take(5)
                        widthText.toIntOrNull()?.let { if (it >= 320) SettingsStore.videoWidth = it }
                    },
                    label = { Text(stringResource(R.string.phone_width), style = MaterialTheme.typography.labelMedium) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = heightText,
                    onValueChange = { s ->
                        heightText = s.filter { it.isDigit() }.take(5)
                        heightText.toIntOrNull()?.let { if (it >= 240) SettingsStore.videoHeight = it }
                    },
                    label = { Text(stringResource(R.string.phone_height), style = MaterialTheme.typography.labelMedium) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = {
                        SettingsStore.videoWidth = SettingsStore.DEFAULT_VIDEO_WIDTH
                        SettingsStore.videoHeight = SettingsStore.DEFAULT_VIDEO_HEIGHT
                        widthText = SettingsStore.DEFAULT_VIDEO_WIDTH.toString()
                        heightText = SettingsStore.DEFAULT_VIDEO_HEIGHT.toString()
                    },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                ) {
                    Text(stringResource(R.string.phone_restore_defaults), style = MaterialTheme.typography.labelMedium)
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
            FpsSegment(fps) { selected ->
                fps = selected
                SettingsStore.videoFps = selected
            }
            Spacer(modifier = Modifier.height(12.dp))
            Text(stringResource(R.string.phone_video_codec_next_connection), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            AdaptiveChoiceGroup(
                options = listOf("h264" to "H.264", "hevc" to stringResource(R.string.phone_prefer_hevc)),
                selected = videoCodec,
                onSelect = { videoCodec = it; SettingsStore.videoCodec = it },
                labelStyle = MaterialTheme.typography.labelMedium,
            )
            Text(stringResource(R.string.phone_hevc_fallback_hint),
                style = MaterialTheme.typography.bodySmall, color = TextSecondary)

        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FpsSegment(fps: Int, onFpsChanged: (Int) -> Unit) {
    Text(
        text = stringResource(R.string.phone_frame_rate),
        style = MaterialTheme.typography.bodySmall,
        color = TextSecondary,
    )
    Spacer(modifier = Modifier.height(8.dp))
    AdaptiveChoiceGroup(
        options = FpsOptions.map { it to "$it fps" },
        selected = fps,
        onSelect = onFpsChanged,
        labelStyle = MaterialTheme.typography.labelMedium,
    )
    Text(
        text = stringResource(R.string.phone_frame_rate_hint),
        style = MaterialTheme.typography.bodySmall,
        color = TextSecondary,
    )
}

/* ---------- 开关组 ---------- */

@Composable
private fun AutoConnectSection(startup: io.github.hypercar.session.StartupReadiness) {
    val context = LocalContext.current
    val revision = SettingsRevision.value
    val scope = rememberCoroutineScope()
    var autoConnect by remember(revision) { mutableStateOf(SettingsStore.autoConnect) }
    val profile = remember(revision) { HeadUnitProfiles.selection().profile }
    val target = SettingsStore.targetCarMac
    val supportsCompatibility = profile?.offersCompatibilityCaff == true
    val compatibilityEnabled = supportsCompatibility && SettingsStore.compatibilityCaffEnabled(target)
    GlassPanel(contentPadding = PaddingValues(horizontal = 20.dp, vertical = 6.dp)) {
            SwitchRow(
                title = stringResource(R.string.phone_auto_connect_setting),
                subtitle = if (autoConnect && SettingsStore.standbyPaused) stringResource(R.string.notification_standby_paused)
                    else if (startup.automaticReady) stringResource(R.string.phone_auto_connect_ready)
                    else stringResource(R.string.phone_complete_first,
                        startup.automaticIssues.joinToString(stringResource(R.string.phone_issue_separator)) { it.localizedStatus(context) }),
                checked = autoConnect,
                enabled = startup.automaticReady || autoConnect,
                onCheckedChange = {
                    scope.launch {
                        if (it && startup.source == "car_ui" && !ShizukuTools.verifyReady()) return@launch
                        if (it && startup.source != SettingsStore.carSource) return@launch
                        HyperCarRepo.setAutoConnect(context, it)
                        autoConnect = SettingsStore.autoConnect
                    }
                },
            )
            HorizontalDivider(color = StrokeGlass.copy(alpha = 0.5f))
            SwitchRow(
                title = stringResource(R.string.phone_compatibility_caff),
                subtitle = stringResource(if (supportsCompatibility && target == null) R.string.phone_compatibility_caff_choose_car
                    else R.string.phone_compatibility_caff_hint),
                checked = compatibilityEnabled,
                enabled = supportsCompatibility && target != null,
                onCheckedChange = { enabled ->
                    if (target != null) {
                        SettingsStore.setCompatibilityCaffEnabled(target, enabled)
                        HyperCarRepo.startAutomaticListening(context)
                    }
                },
            )
            Text(stringResource(R.string.phone_compatibility_caff_scope),
                color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(bottom = 8.dp))
    }
}

@Composable
private fun ScreenResourceSection() {
    var resourceLifecycle by rememberSaveable { mutableStateOf(SettingsStore.screenResourceLifecycle) }
    val profileLifecycle = remember(io.github.hypercar.settings.SettingsRevision.value) {
        io.github.hypercar.headunit.HeadUnitProfiles.current().useScreenResourceLifecycle
    }
    if (!profileLifecycle) {
        GlassPanel(contentPadding = PaddingValues(horizontal = 20.dp, vertical = 6.dp)) {
            SwitchRow(
                title = stringResource(R.string.phone_screen_ownership_setting),
                subtitle = stringResource(R.string.phone_screen_ownership_hint),
                checked = resourceLifecycle,
                onCheckedChange = {
                    SettingsStore.screenResourceLifecycle = it
                    resourceLifecycle = SettingsStore.screenResourceLifecycle
                    HyperCarRepo.log("SCREEN-LIFECYCLE: 实验开关=${if (it) "开" else "关"}，下次连接生效")
                },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AudioSection() {
    var ringtone by remember { mutableStateOf(SettingsStore.carRingtone) }
    var codec by rememberSaveable { mutableStateOf(SettingsStore.audioCodec) }
    var independentNavigationAudio by rememberSaveable { mutableStateOf(SettingsStore.independentNavigationAudio) }
    GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)) {
        Text(stringResource(R.string.phone_audio_format), style = MaterialTheme.typography.bodySmall, color = TextSecondary)
        Spacer(Modifier.height(8.dp))
        AdaptiveChoiceGroup(
            options = listOf("auto" to stringResource(R.string.phone_automatic), "pcm" to "PCM", "aac" to stringResource(R.string.phone_prefer_aac)),
            selected = codec,
            onSelect = { codec = it; SettingsStore.audioCodec = it },
            labelStyle = MaterialTheme.typography.labelMedium,
        )
        Text(stringResource(R.string.phone_audio_format_hint),
            style = MaterialTheme.typography.bodySmall, color = TextSecondary,
            modifier = Modifier.padding(vertical = 10.dp))
        SwitchRow(
            title = stringResource(R.string.phone_separate_navigation_audio_channel),
            subtitle = stringResource(R.string.phone_navigation_audio_hint),
            checked = independentNavigationAudio,
            onCheckedChange = {
                SettingsStore.independentNavigationAudio = it
                independentNavigationAudio = it
            },
        )
        SwitchRow(
            title = stringResource(R.string.phone_car_ringtone),
            subtitle = stringResource(R.string.phone_car_ringtone_hint),
            checked = ringtone,
            onCheckedChange = {
                SettingsStore.carRingtone = it
                ringtone = it
            },
        )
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

/** 「3 分钟前」这类相对时间；用于远程车型列表的更新时间提示。 */
@Composable
private fun agoText(atMillis: Long): String {
    val minutes = (System.currentTimeMillis() - atMillis) / 60_000
    return when {
        minutes < 1 -> stringResource(R.string.phone_just_now)
        minutes < 60 -> stringResource(R.string.phone_minutes_ago, minutes)
        minutes < 60 * 24 -> stringResource(R.string.phone_hours_ago, minutes / 60)
        else -> stringResource(R.string.phone_days_ago, minutes / (60 * 24))
    }
}

/* ---------- 车机档案（品牌/型号） ---------- */

private data class ProfileSummary(val badge: String, val label: String, val model: String, val description: String)

@Composable
private fun HeadUnitSection(target: ProjectionTarget, connected: Boolean, onOpenPicker: () -> Unit) {
    val context = LocalContext.current
    val selection = remember(SettingsRevision.value) { io.github.hypercar.headunit.HeadUnitProfiles.selection() }
    val current = selection.profile ?: selection.lockedProfile
    LocalConfiguration.current
    val (badge, label, model, description) = when (target) {
        ProjectionTarget.Browser -> ProfileSummary(io.github.hypercar.headunit.HeadUnitPicker.BROWSER_BADGE,
            stringResource(R.string.browser_title), stringResource(R.string.browser_model),
            stringResource(R.string.browser_intro))
        ProjectionTarget.Yadea -> ProfileSummary(ElectricVehicleProfile.Yadea.id,
            stringResource(R.string.phone_yadea_profile_title), stringResource(R.string.phone_electric_vehicle_dashboard),
            stringResource(R.string.phone_yadea_profile_description))
        ProjectionTarget.CarPlay -> {
            val profileText = current?.displayText(context)
            ProfileSummary(current?.badgeKey.orEmpty(), selection.displayLabel(context), profileText?.model.orEmpty(),
                selection.blockReason(context) ?: profileText?.notes.orEmpty())
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionLabel(text = stringResource(R.string.phone_head_unit_profile))
        GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(enabled = !connected, onClick = onOpenPicker)
                    .padding(vertical = 16.dp, horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CarBrandBadge(badge, label, size = 48.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(label, color = TextPrimary, style = MaterialTheme.typography.titleMedium)
                    model.takeIf { it.isNotBlank() }?.let {
                        Text(it, color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                    }
                    if (description.isNotBlank()) {
                        Text(description, style = MaterialTheme.typography.bodySmall,
                            color = if (target != ProjectionTarget.CarPlay || selection.blockReason == null) TextSecondary else AmberWarning)
                    }
                }
                Text("›", color = if (connected) TextSecondary else ElectricCyan,
                    style = MaterialTheme.typography.titleLarge)
            }
        }
        if (target == ProjectionTarget.CarPlay && selection.profile?.id == HeadUnitProfiles.AUDI_MHI2Q_ID) {
            val fps = SettingsStore.mhi2qClusterFps
            Text(stringResource(R.string.profile_audi_mhi2q_rate), style = MaterialTheme.typography.bodyMedium)
            AdaptiveChoiceGroup(
                options = listOf(15 to "15 FPS", 30 to "30 FPS"),
                selected = fps, enabled = { !connected },
                onSelect = {
                    if (it != fps && !HyperCarRepo.hasCurrentSession) {
                        SettingsStore.mhi2qClusterFps = it
                        SettingsRevision.bump()
                    }
                },
            )
            Text(stringResource(R.string.profile_audi_mhi2q_rate_hint),
                style = MaterialTheme.typography.bodySmall, color = TextSecondary)
        }
        if (target == ProjectionTarget.CarPlay && selection.profile?.id == HeadUnitProfiles.AUDI_HCP3_ID) {
            val trial = SettingsStore.hcp3Trial
            AdaptiveChoiceGroup(
                options = listOf(
                    Hcp3Trial.NO_EA to stringResource(R.string.profile_hcp3_no_ea),
                    Hcp3Trial.KEEP_AUDIO to stringResource(R.string.profile_hcp3_keep_audio),
                    Hcp3Trial.AUTO to stringResource(R.string.profile_hcp3_auto),
                ),
                selected = trial, enabled = { !connected },
                onSelect = {
                    if (it != trial && !HyperCarRepo.hasCurrentSession) {
                        SettingsStore.hcp3Trial = it
                        SettingsRevision.bump()
                        HyperCarRepo.startAutomaticListening(context)
                    }
                },
                labelStyle = MaterialTheme.typography.labelMedium,
            )
            Text(stringResource(R.string.profile_hcp3_trials), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
        }
        if (connected) {
            Text(stringResource(R.string.phone_disconnect_to_change_profile), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
fun CarSourceSection(
    startup: io.github.hypercar.session.StartupReadiness,
    onRefreshSetup: () -> Unit,
    connected: Boolean = false,
    title: String = stringResource(R.string.phone_2_choose_the_projection_source),
    compact: Boolean = false,
) {
    val ctx = LocalContext.current
    val current = startup.source
    val carWithProvider = startup.carWithSourceProvider
    val carWithLabel = carWithProvider?.label
    val shizukuState by ShizukuTools.status.collectAsStateWithLifecycle()
    val shizukuReadyForSwitches = shizukuState == ShizukuState.Ready
    val scope = rememberCoroutineScope()
    val connectedNow by androidx.compose.runtime.rememberUpdatedState(connected)
    fun selectSource(source: String) = scope.launch {
        if (connectedNow || source == "car_ui" && !ShizukuTools.verifyReady()) return@launch
        if (connectedNow || HyperCarRepo.hasCurrentSession || current != SettingsStore.carSource.takeIf { SettingsStore.carSourceSelected } ||
            source == "car_ui" && !ShizukuTools.isReady) return@launch
        if (source == "carwith" && StartupRequirements.carWithSourceProvider(ctx) == null) return@launch
        if (source != current) HyperCarRepo.clearVideoAssessment()
        SettingsStore.carSource = source
        io.github.hypercar.settings.SettingsRevision.bump()
        HyperCarRepo.log("STARTUP: 画面来源=$source，重新检查启动条件")
        onRefreshSetup()
    }
    if (compact) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionLabel(text = title)
            GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                AdaptiveChoiceGroup(
                    options = buildList {
                        add("car_ui" to stringResource(R.string.phone_hypercar_interface))
                        if (carWithLabel != null) add("carwith" to carWithLabel)
                        add("system_carlife" to "CarLife+")
                    },
                    selected = current,
                    onSelect = { selectSource(it) },
                    enabled = { source -> !connected && when (source) {
                        "car_ui" -> shizukuReadyForSwitches
                        else -> true
                    } },
                    labelStyle = MaterialTheme.typography.labelMedium,
                )
                Spacer(Modifier.height(8.dp))
                Text(when {
                    connected -> stringResource(R.string.phone_disconnect_to_switch_projection_sources)
                    current == "system_carlife" -> stringResource(R.string.phone_carlife_wireless_instructions)
                    current == "carwith" && carWithLabel != null -> stringResource(R.string.phone_carwith_scaling_hint, carWithLabel)
                    current == "carwith" -> stringResource(R.string.phone_carwith_unavailable)
                    !shizukuReadyForSwitches -> stringResource(R.string.phone_hypercar_authorization_needed)
                    else -> stringResource(R.string.phone_hypercar_display_hint)
                }, color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                if (current == "carwith" && carWithProvider == CarWithSourceProvider.Xiaomi) {
                    CarWithSettingsShortcut()
                }
                if (current == "system_carlife") {
                    SystemCarLifeSettingsShortcut(!connected, showJoviGuide = true)
                }
                if (current == "system_carlife" || current == "carwith" && carWithLabel != null) {
                    ProjectionFillSwitch(current, connected)
                    InstrumentMapSwitch(current, connected, shizukuState)
                }
                if (current == "car_ui" || current == "system_carlife" || current == "carwith" && carWithProvider != null) {
                    ProjectionControlSwitches(current, connected, shizukuReadyForSwitches, carWithProvider)
                }
            }
        }
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionLabel(text = title)
        GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp)) {
            if (connected) {
                Text(stringResource(R.string.phone_disconnect_to_change_source), color = AmberWarning,
                    style = MaterialTheme.typography.bodySmall)
            }
            Text(stringResource(R.string.phone_hypercar_head_unit_interface), color = TextPrimary, style = MaterialTheme.typography.titleSmall)
            Text(if (compact) stringResource(R.string.phone_hypercar_source_summary)
                else stringResource(R.string.phone_hypercar_source_details),
                color = TextSecondary, style = MaterialTheme.typography.bodySmall)
            if (current == "car_ui") {
                ProjectionControlSwitches(current, connected, shizukuReadyForSwitches)
            }
            Spacer(Modifier.height(8.dp))
            if (shizukuReadyForSwitches) {
                CapsuleButton(if (current == "car_ui") stringResource(R.string.phone_hypercar_interface_selected) else stringResource(R.string.phone_select_hypercar_interface),
                    onClick = { selectSource("car_ui") }, enabled = !connected,
                    modifier = Modifier.fillMaxWidth(), filled = current == "car_ui")
            } else {
                Text(when (shizukuState) {
                    ShizukuState.NotInstalled -> stringResource(R.string.phone_shizuku_setup_steps)
                    ShizukuState.NotRunning -> stringResource(R.string.phone_shizuku_start_instructions)
                    ShizukuState.NotGranted -> stringResource(R.string.phone_shizuku_grant_instructions)
                    ShizukuState.Ready -> stringResource(R.string.phone_authorized_refreshing_status)
                }, color = AmberWarning, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                CapsuleButton(when (shizukuState) {
                    ShizukuState.NotInstalled -> stringResource(R.string.phone_download_shizuku)
                    ShizukuState.NotRunning -> stringResource(R.string.phone_open_shizuku)
                    ShizukuState.NotGranted -> stringResource(R.string.phone_request_shizuku_authorization)
                    ShizukuState.Ready -> stringResource(R.string.phone_check_authorization_again)
                }, onClick = {
                    when (shizukuState) {
                        ShizukuState.NotInstalled -> ShizukuTools.openShizukuSite(ctx)
                        ShizukuState.NotRunning -> ShizukuTools.openShizukuApp(ctx)
                        ShizukuState.NotGranted -> ShizukuTools.requestPermissionIfNeeded()
                        ShizukuState.Ready -> onRefreshSetup()
                    }
                }, modifier = Modifier.fillMaxWidth(), enabled = !connected)
            }
            Spacer(Modifier.height(16.dp))
            HorizontalDivider(color = StrokeGlass.copy(alpha = 0.5f))
            Spacer(Modifier.height(16.dp))
            if (carWithLabel != null) {
                Text(stringResource(R.string.phone_carwith_mode, carWithLabel), color = TextPrimary, style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.phone_carwith_available_hint, carWithLabel), color = TextSecondary,
                    style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                CapsuleButton(if (current == "carwith") stringResource(R.string.phone_carwith_selected, carWithLabel)
                    else stringResource(R.string.phone_select_carwith, carWithLabel),
                    onClick = { selectSource("carwith") }, enabled = !connected,
                    modifier = Modifier.fillMaxWidth(), filled = current == "carwith")
                if (carWithProvider == CarWithSourceProvider.Xiaomi) CarWithSettingsShortcut()
                if (current == "carwith") {
                    ProjectionFillSwitch(current, connected)
                    InstrumentMapSwitch(current, connected, shizukuState)
                    ProjectionControlSwitches(current, connected, shizukuReadyForSwitches, carWithProvider)
                }
            } else if (current == "carwith") {
                Text(stringResource(R.string.phone_carwith_unavailable), color = AmberWarning,
                    style = MaterialTheme.typography.bodySmall)
            }
            if (carWithLabel != null || current == "carwith") {
                Spacer(Modifier.height(16.dp))
                HorizontalDivider(color = StrokeGlass.copy(alpha = 0.5f))
                Spacer(Modifier.height(16.dp))
            }
            Text(stringResource(R.string.phone_phone_carlife), color = TextPrimary, style = MaterialTheme.typography.titleSmall)
            Text(stringResource(R.string.phone_carlife_source_instructions),
                color = TextSecondary, style = MaterialTheme.typography.bodySmall)
            CapsuleButton(if (current == "system_carlife") stringResource(R.string.phone_carlife_selected) else stringResource(R.string.phone_select_carlife),
                onClick = { selectSource("system_carlife") }, enabled = !connected,
                modifier = Modifier.fillMaxWidth(), filled = current == "system_carlife")
            SystemCarLifeSettingsShortcut(!connected, showJoviGuide = true)
            if (current == "system_carlife") {
                ProjectionFillSwitch(current, connected)
                InstrumentMapSwitch(current, connected, shizukuState)
                ProjectionControlSwitches(current, connected, shizukuReadyForSwitches)
            }
            if (!compact) {
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.phone_authorization_refresh_hint), color = TextSecondary,
                    style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

internal class ShizukuSwitchState(saved: Boolean, connected: Boolean, shizukuReady: Boolean) {
    // Keep the user's opt-in across a temporary service stop without showing it as active.
    val checked = saved && shizukuReady
    val enabled = !connected && shizukuReady

    fun canChange(readyNow: Boolean, connectedNow: Boolean = false, sameSource: Boolean = true) =
        enabled && readyNow && !connectedNow && sameSource
}

internal fun instrumentMapHint(system: Boolean, connected: Boolean, permission: ShizukuState): Int = when (permission) {
    ShizukuState.NotInstalled -> R.string.phone_instrument_map_install_shizuku
    ShizukuState.NotRunning -> R.string.phone_instrument_map_start_shizuku
    ShizukuState.NotGranted -> R.string.phone_instrument_map_authorize_shizuku
    ShizukuState.Ready -> when {
        connected -> R.string.phone_instrument_map_disconnect
        system -> R.string.phone_system_instrument_map_hint
        else -> R.string.phone_instrument_map_hint
    }
}

@Composable
private fun ProjectionFillSwitch(source: String, connected: Boolean) {
    val revision = SettingsRevision.value
    var confirming by remember(source, connected, revision) { mutableStateOf(false) }
    fun change(enable: Boolean, confirmed: Boolean = false) {
        when (fillAction(source, SettingsStore.carSource, connected || HyperCarRepo.hasCurrentSession, enable, confirmed)) {
            FillAction.IGNORE -> return
            FillAction.CONFIRM -> confirming = true
            FillAction.ENABLE, FillAction.DISABLE -> {
                SettingsStore.projectionForceFill = enable
                SettingsRevision.bump()
            }
        }
    }
    SwitchRow(
        title = stringResource(R.string.phone_projection_force_fill),
        subtitle = stringResource(R.string.phone_projection_force_fill_hint),
        checked = remember(revision) { SettingsStore.projectionForceFill },
        enabled = !connected,
        onCheckedChange = { change(it) },
    )
    if (!confirming) return
    val support by produceState<HardwareVideoSupport?>(null, source, revision) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val selected = SettingsStore.targetCarMac
                val peer = PairingEvidence.assessmentReceiver(selected, SettingsStore.pairedCars)
                val display = peer?.let {
                    SettingsStore.assessmentDisplay(HeadUnitProfiles.selection().profile?.protocolProfileId,
                        it, selected.isNullOrBlank())
                }
                VideoHardwareCapabilities().projectionFillSupport(source, display)
            }.getOrDefault(HardwareVideoSupport.UNKNOWN)
        }
    }
    val warning = when (support) {
        null -> R.string.phone_checking
        HardwareVideoSupport.UNSUPPORTED -> R.string.phone_projection_fill_insufficient
        HardwareVideoSupport.UNGUARANTEED -> R.string.phone_projection_fill_limited
        HardwareVideoSupport.UNKNOWN -> R.string.phone_projection_fill_unknown
        HardwareVideoSupport.GUARANTEED -> R.string.phone_projection_fill_warning
    }
    AlertDialog(
        onDismissRequest = { confirming = false },
        title = { Text(stringResource(R.string.phone_projection_force_fill)) },
        text = { Text(stringResource(warning)) },
        confirmButton = {
            TextButton(enabled = support != null, onClick = {
                confirming = false
                change(true, confirmed = true)
            }) { Text(stringResource(R.string.phone_projection_fill_confirm)) }
        },
        dismissButton = {
            TextButton(onClick = { confirming = false }) { Text(stringResource(R.string.phone_cancel)) }
        },
    )
}

@Composable
private fun InstrumentMapSwitch(source: String, connected: Boolean, shizukuState: ShizukuState) {
    val shizukuReady = shizukuState == ShizukuState.Ready
    val scope = rememberCoroutineScope()
    val connectedNow by androidx.compose.runtime.rememberUpdatedState(connected)
    val system = source == "system_carlife"
    val saved = remember(source, SettingsRevision.value) {
        if (system) SettingsStore.systemCarLifeInstrumentMap else SettingsStore.carWithInstrumentMap
    }
    val state = ShizukuSwitchState(saved, connected, shizukuReady)
    SwitchRow(
        title = stringResource(R.string.phone_instrument_map),
        subtitle = stringResource(instrumentMapHint(system, connected, shizukuState)),
        dimDisabledSubtitle = false,
        checked = state.checked,
        enabled = state.enabled,
        onCheckedChange = {
            scope.launch {
                if (!state.canChange(ShizukuTools.verifyReady(), connectedNow || HyperCarRepo.hasCurrentSession,
                        source == SettingsStore.carSource)) return@launch
                if (system) SettingsStore.systemCarLifeInstrumentMap = it else SettingsStore.carWithInstrumentMap = it
                SettingsRevision.bump()
            }
        },
    )
}

@Composable
private fun InstrumentMusicOptions(connected: Boolean) {
    val saved = remember(SettingsRevision.value) { SettingsStore.instrumentMusicMode }
    Text(stringResource(R.string.phone_instrument_music), color = TextPrimary, style = MaterialTheme.typography.titleSmall)
    AdaptiveChoiceGroup(
        options = listOf(
            InstrumentMusicMode.Standard to stringResource(R.string.phone_instrument_standard),
            InstrumentMusicMode.Lyrics to stringResource(R.string.phone_instrument_lyrics),
            InstrumentMusicMode.Mixed to stringResource(R.string.phone_instrument_mixed),
        ),
        selected = saved, enabled = { !connected },
        onSelect = {
            if (it != saved && !HyperCarRepo.hasCurrentSession && SettingsStore.projectionTarget == ProjectionTarget.CarPlay) {
                SettingsStore.instrumentMusicMode = it
                SettingsRevision.bump()
            }
        },
    )
    Text(stringResource(R.string.phone_instrument_music_hint), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun ProjectionControlSwitches(source: String, connected: Boolean, shizukuReady: Boolean,
                            provider: CarWithSourceProvider? = null) {
    val scope = rememberCoroutineScope()
    val connectedNow by androidx.compose.runtime.rememberUpdatedState(connected)
    if (SettingsStore.projectionTarget == ProjectionTarget.CarPlay) InstrumentMusicOptions(connected)
    val self = source == "car_ui"
    if (self) {
        val saved = remember(SettingsRevision.value) { SettingsStore.shortVideoKeys }
        SwitchRow(
            title = stringResource(R.string.phone_short_video_keys),
            subtitle = stringResource(R.string.phone_short_video_keys_hint),
            dimDisabledSubtitle = false,
            checked = saved,
            enabled = !connected && (saved || shizukuReady),
            onCheckedChange = { enable ->
                scope.launch {
                    if (enable && !ShizukuTools.verifyReady()) return@launch
                    if (connectedNow || HyperCarRepo.hasCurrentSession || source != SettingsStore.carSource) return@launch
                    SettingsStore.shortVideoKeys = enable
                    SettingsRevision.bump()
                }
            },
        )
    }
    val carPlus = source == "carwith" && provider == CarWithSourceProvider.Oppo
    val xiaomi = source == "carwith" && provider == CarWithSourceProvider.Xiaomi
    val profile = remember(SettingsRevision.value) { HeadUnitProfiles.selection().profile?.id }
    if ((carPlus || xiaomi) && profile == null) return
    var saved by remember(source, provider, profile) {
        mutableStateOf(when {
            self -> SettingsStore.selfCallAudio
            carPlus -> SettingsStore.carPlusCallAudio(checkNotNull(profile))
            xiaomi -> SettingsStore.xiaomiCallAudio(checkNotNull(profile))
            source == "carwith" -> true
            else -> SettingsStore.systemCarLifeCallAudio
        })
    }
    val state = ShizukuSwitchState(saved, connected, shizukuReady)
    if (source != "carwith" || carPlus || xiaomi) SwitchRow(
        title = stringResource(when {
            self -> R.string.phone_hypercar_calls
            carPlus -> R.string.phone_carplus_calls
            xiaomi -> R.string.phone_xiaomi_calls
            else -> R.string.phone_carlife_calls_experimental
        }),
        subtitle = stringResource(when {
            !shizukuReady -> R.string.phone_calls_require_shizuku
            self -> R.string.phone_hypercar_calls_hint
            carPlus || xiaomi -> R.string.phone_carplus_calls_hint
            else -> R.string.phone_carlife_calls_hint
        }),
        checked = state.checked,
        onCheckedChange = {
            // The service may stop between the last readiness refresh and this tap.
            scope.launch {
                if (!state.canChange(ShizukuTools.verifyReady(), connectedNow || HyperCarRepo.hasCurrentSession,
                        source == SettingsStore.carSource)) return@launch
                when {
                    self -> SettingsStore.selfCallAudio = it
                    carPlus || xiaomi -> {
                        if (profile == null || profile != HeadUnitProfiles.selection().profile?.id) return@launch
                        if (xiaomi) SettingsStore.setXiaomiCallAudio(profile, it)
                        else SettingsStore.setCarPlusCallAudio(profile, it)
                    }
                    else -> SettingsStore.systemCarLifeCallAudio = it
                }
                saved = it
            }
        },
        enabled = state.enabled,
    )
    if (!saved || profile == null) return
    val key = CarLifeSourcePolicy.callMuteKey(profile, source, provider)
    var compat by remember(key) { mutableStateOf(SettingsStore.callMuteCompat(key)) }
    SwitchRow(
        title = stringResource(R.string.phone_call_mute_compat),
        subtitle = stringResource(if (shizukuReady) R.string.phone_call_mute_compat_hint
            else R.string.phone_calls_require_shizuku),
        checked = compat && shizukuReady,
        enabled = state.enabled,
        onCheckedChange = { value ->
            scope.launch {
                if (!state.canChange(ShizukuTools.verifyReady(), connectedNow || HyperCarRepo.hasCurrentSession,
                        source == SettingsStore.carSource) || !saved || profile != HeadUnitProfiles.selection().profile?.id) return@launch
                SettingsStore.setCallMuteCompat(key, value)
                compat = value
            }
        },
    )
}

@Composable
internal fun SystemCarLifeSettingsShortcut(enabled: Boolean, showFallback: Boolean = false, filled: Boolean = true,
                                           showJoviGuide: Boolean = false) {
    val context = LocalContext.current
    val host = remember(context) { CarLifeShortcutHost.detect(context) }
    if (host == null && !showFallback && StartupRequirements.systemCarLifePackage(context) == null) return
    var manualHint by rememberSaveable { mutableStateOf<Int?>(null) }
    val label = when (host) {
        CarLifeShortcutHost.Jovi -> R.string.phone_open_jovi_wireless
        CarLifeShortcutHost.Honor -> R.string.phone_open_honor_wireless
        null -> R.string.phone_open_vehicle_connectivity
    }
    if (showJoviGuide && host == CarLifeShortcutHost.Jovi) {
        Text(stringResource(R.string.phone_jovi_bluetooth_help), color = TextSecondary,
            style = MaterialTheme.typography.bodySmall)
    }
    CapsuleButton(stringResource(label), onClick = {
        val hint = when (host) {
            CarLifeShortcutHost.Jovi -> when (JoviCarLifeShortcut.open(context).also {
                if (showJoviGuide) HyperCarRepo.log("SYSTEM-CARLIFE: user_entry=jovi page=${it ?: "manual"}")
            }) {
                JoviCarLifeShortcut.Page.Wireless -> null
                JoviCarLifeShortcut.Page.Settings -> R.string.phone_jovi_wireless_instructions
                null -> {
                    manualHint = R.string.phone_jovi_wireless_manually
                    null
                }
            }
            CarLifeShortcutHost.Honor -> {
                val route = HonorCarLifeShortcut.open(context)
                HyperCarRepo.log("SYSTEM-CARLIFE: user_entry=honor opened=${route != null} " +
                    "route=${route?.let { it.activityName ?: it.action } ?: "manual"}")
                if (route != null) R.string.phone_honor_wireless_instructions
                else {
                    manualHint = R.string.phone_honor_wireless_manually
                    null
                }
            }
            null -> if (StartupRequirements.openSystemCarLife(context)) null
                else R.string.phone_open_wireless_carlife_manually
        }
        if (hint != null) {
            android.widget.Toast.makeText(context, hint, android.widget.Toast.LENGTH_LONG).show()
        }
    }, enabled = enabled, modifier = Modifier.fillMaxWidth(), filled = filled)
    // An installed APK does not identify the CMD listener. Never switch engines automatically.
    if (host == CarLifeShortcutHost.Honor && remember(context) {
            StartupRequirements.launcher(context, HonorCarLifeShortcut.BAIDU) != null
        }) {
        CapsuleButton(stringResource(R.string.phone_open_baidu_carlife), onClick = {
            val opened = StartupRequirements.openLauncher(context, HonorCarLifeShortcut.BAIDU)
            HyperCarRepo.log("SYSTEM-CARLIFE: user_entry=baidu opened=$opened")
            if (!opened) manualHint = R.string.phone_open_wireless_carlife_manually
        }, enabled = enabled, modifier = Modifier.fillMaxWidth(), filled = false)
    }
    manualHint?.let { hint ->
        AlertDialog(
            onDismissRequest = { manualHint = null },
            title = { Text(stringResource(R.string.phone_wireless_carlife_manual_title)) },
            text = { Text(stringResource(hint)) },
            confirmButton = {
                TextButton(onClick = { manualHint = null }) { Text(stringResource(R.string.phone_done)) }
            },
        )
    }
}

@Composable
internal fun CarWithSettingsShortcut() {
    val ctx = LocalContext.current
    TextButton(onClick = {
        val intent = android.content.Intent().setClassName(
            io.github.hypercar.session.StartupRequirements.CARWITH_PACKAGE,
            "com.carwith.launcher.settings.phone.UCarScreenSettingsActivity",
        )
        try {
            ctx.startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            android.widget.Toast.makeText(ctx, ctx.getString(R.string.phone_carwith_shortcut_unavailable),
                android.widget.Toast.LENGTH_LONG).show()
        } catch (_: SecurityException) {
            android.widget.Toast.makeText(ctx, ctx.getString(R.string.phone_carwith_shortcut_blocked),
                android.widget.Toast.LENGTH_LONG).show()
        }
    }) {
        Text(stringResource(R.string.phone_open_carwith_settings), color = ElectricCyan)
    }
}
