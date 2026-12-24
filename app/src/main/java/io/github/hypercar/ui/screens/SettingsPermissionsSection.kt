@file:Suppress("DEPRECATION")   // 平台 API / 旧图标名已废弃但当前无替代，统一在此抑制
package io.github.hypercar.ui.screens

import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.hypercar.R
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import android.Manifest
import android.content.pm.PackageManager
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.hypercar.perm.AppPermissions
import io.github.hypercar.perm.PermGroup
import io.github.hypercar.shizuku.ShizukuState
import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.ui.components.CapsuleButton
import io.github.hypercar.ui.components.GlassPanel
import io.github.hypercar.ui.components.InfoRow
import io.github.hypercar.ui.components.SectionLabel
import io.github.hypercar.ui.theme.AmberWarning
import io.github.hypercar.ui.theme.ElectricCyan
import io.github.hypercar.ui.theme.MintGreen
import io.github.hypercar.ui.theme.StrokeGlass
import io.github.hypercar.ui.theme.TextPrimary
import io.github.hypercar.ui.theme.TextSecondary

/* ---------- Shizuku ---------- */

/**
 * Shizuku 入口。
 *
 * 之前只有一个**只读**状态芯片（`StatChips.ShizukuChip`），而 `requestPermissionIfNeeded`
 * 从未被调用——用户看到"未启用 Shizuku"却没有任何地方可以授权。这里按四种状态给出
 * 对应的下一步动作：安装 → 打开 → 授权 → 已就绪。
 */
@Composable
internal fun ShizukuSection() {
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


/* ---------- 权限与系统设置 ---------- */

/**
 * 设置页的权限入口（与首页的「权限检查」卡互补）：
 * 首页卡片在必需项齐备后会隐藏/可收起，这里**常驻**，方便随时回来复查或改系统开关。
 */
@Composable
internal fun PermissionSettingsSection() {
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
