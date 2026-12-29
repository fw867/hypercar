@file:Suppress("DEPRECATION")   // 平台 API / 旧图标名已废弃但当前无替代，统一在此抑制
package io.github.hypercar.ui.screens

import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.hypercar.R
import io.github.hypercar.core.localizedStatus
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.unit.dp
import io.github.hypercar.headunit.displayText
import kotlinx.coroutines.launch
import io.github.hypercar.headunit.ElectricVehicleProfile
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.headunit.Hcp3Trial
import io.github.hypercar.headunit.profileLanguage
import io.github.hypercar.settings.PairedReceiver
import io.github.hypercar.settings.SettingsRevision
import io.github.hypercar.settings.SettingsStore
import io.github.hypercar.settings.ProjectionTarget
import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.ui.components.AdaptiveChoiceGroup
import io.github.hypercar.ui.components.CarBrandBadge
import io.github.hypercar.ui.components.CapsuleButton
import io.github.hypercar.ui.components.GlassPanel
import io.github.hypercar.ui.components.SectionLabel
import io.github.hypercar.ui.theme.AmberWarning
import io.github.hypercar.ui.theme.ElectricCyan
import io.github.hypercar.ui.theme.StrokeGlass
import io.github.hypercar.ui.theme.SurfaceInset
import io.github.hypercar.ui.theme.TextPrimary
import io.github.hypercar.ui.theme.TextSecondary

/* ---------- 目标车机 ---------- */

@Composable
internal fun TargetCarSection() {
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
internal fun ResetPairingSection() {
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
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.phone_clear_all_pairing_identities), style = MaterialTheme.typography.titleSmall, color = AmberWarning)
                Text(
                    stringResource(R.string.phone_reset_pairing_hint),
                    style = MaterialTheme.typography.bodySmall, color = TextSecondary,
                )
            }
            Spacer(Modifier.width(12.dp))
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


/* ---------- 开关组 ---------- */

@Composable
internal fun AutoConnectSection(startup: io.github.hypercar.session.StartupReadiness) {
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
            if (SettingsStore.projectionTarget == ProjectionTarget.CarPlay) {
                SwitchRow(
                    title = stringResource(R.string.phone_silent_launch),
                    subtitle = stringResource(R.string.phone_silent_launch_hint),
                    checked = autoConnect && SettingsStore.silentLaunch,
                    enabled = autoConnect,
                    onCheckedChange = HyperCarRepo::setSilentLaunch,
                )
                HorizontalDivider(color = StrokeGlass.copy(alpha = 0.5f))
            }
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
internal fun HeadUnitSection(target: ProjectionTarget, connected: Boolean, onOpenPicker: () -> Unit) {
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
                selection.blockReason(context) ?: if (current?.id == HeadUnitProfiles.LINCOLN_ZEPHYR_INBOUND_ID &&
                    SettingsStore.corsairA2dp) stringResource(R.string.phone_corsair_a2dp_active) else profileText?.notes.orEmpty())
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
            AdaptiveChoiceGroup(
                title = stringResource(R.string.profile_audi_mhi2q_rate),
                hint = stringResource(R.string.profile_audi_mhi2q_rate_hint),
                options = listOf(15 to "15 FPS", 30 to "30 FPS"),
                selected = fps, enabled = { !connected },
                onSelect = {
                    if (it != fps && !HyperCarRepo.hasCurrentSession) {
                        SettingsStore.mhi2qClusterFps = it
                        SettingsRevision.bump()
                    }
                },
            )
        }
        if (target == ProjectionTarget.CarPlay && selection.profile?.id == HeadUnitProfiles.LINCOLN_ZEPHYR_INBOUND_ID) {
            val a2dp = SettingsStore.corsairA2dp
            SwitchRow(
                title = stringResource(R.string.phone_corsair_a2dp),
                subtitle = stringResource(R.string.phone_corsair_a2dp_hint),
                checked = a2dp, enabled = !connected,
                onCheckedChange = {
                    if (it != a2dp && !HyperCarRepo.hasCurrentSession) {
                        SettingsStore.corsairA2dp = it
                        SettingsRevision.bump()
                        HyperCarRepo.startAutomaticListening(context)
                    }
                },
            )
        }
        if (target == ProjectionTarget.CarPlay && selection.profile?.id == HeadUnitProfiles.AUDI_HCP3_ID) {
            val trial = SettingsStore.hcp3Trial
            AdaptiveChoiceGroup(
                hint = stringResource(R.string.profile_hcp3_trials),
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
            )
        }
        if (connected) {
            Text(stringResource(R.string.phone_disconnect_to_change_profile), color = TextSecondary,
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
        }
    }
}
