package io.github.hypercar.ui.screens

import android.content.Intent
import android.provider.Settings
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.hypercar.ui.components.LocalFloatingNavBarClearance
import io.github.hypercar.R
import io.github.hypercar.core.localizedStatus
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.hypercar.core.LinkState
import io.github.hypercar.core.HomeStartIssue
import io.github.hypercar.core.SessionSnapshot
import io.github.hypercar.headunit.displayText
import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.headunit.ReceiverCompatibility
import io.github.hypercar.iap2.Iap2Peer
import io.github.hypercar.perm.PermGroup
import io.github.hypercar.perm.PermissionSummary
import io.github.hypercar.settings.SettingsStore
import io.github.hypercar.settings.SettingsRevision
import io.github.hypercar.settings.VideoHardwareCapabilities
import io.github.hypercar.settings.VideoPerformance
import io.github.hypercar.settings.VideoCodecPolicy
import io.github.hypercar.settings.VideoEncodingPlan
import io.github.hypercar.settings.VideoReceiverTarget
import io.github.hypercar.session.CarWithSourceProvider
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.session.PairingEvidence
import io.github.hypercar.session.StartupReadiness
import io.github.hypercar.ui.components.GlassPanel
import io.github.hypercar.ui.components.CapsuleButton
import io.github.hypercar.ui.components.PermissionChecklistCard
import io.github.hypercar.ui.components.StatGrid
import io.github.hypercar.ui.components.StatusHeroCard
import io.github.hypercar.ui.components.ConnectionStageCard
import io.github.hypercar.ui.theme.TextPrimary
import io.github.hypercar.ui.theme.TextSecondary
import io.github.hypercar.ui.theme.AmberWarning
import io.github.hypercar.ui.theme.MintGreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 首页：英雄大卡 + 统计芯片 + 最近日志预览（最近 5 行，等宽小字，自动滚到底部）。
 * 横屏（BoxWithConstraints）切换为双栏：左英雄卡 + 芯片，右日志。
 */
@Composable
fun HomeScreen(
    startup: io.github.hypercar.session.StartupReadiness,
    onRefreshSetup: () -> Unit,
    snapshot: SessionSnapshot,
    onStart: () -> Unit,
    onMakeDiscoverable: (() -> Unit)?,
    onStop: () -> Unit,
    onToggleAutoConnect: (Boolean) -> Unit,
    onToggleSilentLaunch: (Boolean) -> Unit,
    onRequestDegradedPermission: () -> Unit,
    permissions: PermissionSummary,
    locationServiceOn: Boolean,
    onRequestPermission: (PermGroup) -> Unit,
    onRequestAllPermissions: () -> Unit,
    onOpenOverlay: () -> Unit,
    onBatteryOptimization: () -> Unit,
    onAutostart: () -> Unit,
    onOpenShizukuSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var pairingGuideExpanded by rememberSaveable { mutableStateOf(false) }
    val revision = SettingsRevision.value
    val autoConnect = remember(revision) { SettingsStore.autoConnect }
    val selection = remember(revision) { HeadUnitProfiles.selection() }
    LocalConfiguration.current
    val profileLabel = selection.displayLabel(context)
    val badgeKey = (selection.profile ?: selection.lockedProfile)?.badgeKey.orEmpty()
    val startBlockReason = (listOfNotNull(selection.blockReason(context)) + startup.manualIssues.map { it.localizedStatus(context) }).joinToString(stringResource(R.string.phone_issue_separator))
    // 权限检查卡在两种布局里共用
    @Composable
    fun Checklist() {
        val ctx = androidx.compose.ui.platform.LocalContext.current
        PermissionChecklistCard(
            summary = permissions,
            selfDrawn = startup.source == "car_ui",
            locationServiceOn = locationServiceOn,
            onRequest = onRequestPermission,
            onRequestAll = onRequestAllPermissions,
            onOpenOverlay = onOpenOverlay,
            onBattery = onBatteryOptimization,
            onAutostart = onAutostart,
            onNotificationAccess = {
                io.github.hypercar.carui.MusicBridge.openAccessSettings(ctx)
            },
        )
    }
    @Composable
    fun Setup() {
        if (!startup.manualReady) {
            Text(stringResource(R.string.phone_first_setup_title), color = TextPrimary,
                style = MaterialTheme.typography.titleMedium)
            Checklist()
            CarSourceSection(startup = startup, onRefreshSetup = onRefreshSetup,
                connected = snapshot.link is io.github.hypercar.core.LinkState.Connected ||
                    snapshot.link is io.github.hypercar.core.LinkState.Negotiating)
            for ((label, action) in startup.radioSettingsEntries()) {
                CapsuleButton(stringResource(label), onClick = {
                    runCatching { context.startActivity(Intent(action)) }
                        .recoverCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS)) }
                }, modifier = Modifier.fillMaxWidth(), filled = false)
            }
        }
    }
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val landscape = maxWidth > maxHeight
        if (landscape) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Setup()
                    StatusHeroCard(
                        startEnabled = startup.manualReady && selection.profile != null,
                        startBlockReason = startBlockReason,
                        link = snapshot.homeLink,
                        connectionAttemptId = snapshot.connectionAttemptId,
                        autoConnectEnabled = autoConnect,
                        onStartClick = onStart,
                        onMakeDiscoverable = onMakeDiscoverable,
                        onStopClick = onStop,
                        onToggleAutoConnect = onToggleAutoConnect,
                        autoConnectToggleEnabled = startup.automaticReady || autoConnect,
                        profileLabel = profileLabel,
                        badgeKey = badgeKey,
                    )
                    SilentLaunchCard(onToggleSilentLaunch)
                    ProjectionHelpCard(snapshot)
                    ReceiverPairingRecoveryCard(snapshot, onStop)
                    StatGrid(
                        snapshot = snapshot,
                        onOpenShizuku = onOpenShizukuSettings,
                        degradedHint = degradedChipHint(snapshot, startup),
                    )
                    Spacer(modifier = Modifier.height(LocalFloatingNavBarClearance.current))
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    if (startup.manualReady) Checklist()
                    if (snapshot.link is io.github.hypercar.core.LinkState.Connected) {
                        ConnectionStageCard(snapshot.pipeline.takeIf { it.active }
                            ?: io.github.hypercar.core.PipelineDiagnostics())
                    }
                    FirstConnectGuideCard(startup, snapshot, pairingGuideExpanded) { pairingGuideExpanded = !pairingGuideExpanded }
                    Spacer(modifier = Modifier.height(LocalFloatingNavBarClearance.current))
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Setup()
                // 第一张卡：实时步骤（Negotiating 时显示 link.step）
                StatusHeroCard(
                    startEnabled = startup.manualReady && selection.profile != null,
                    startBlockReason = startBlockReason,
                    link = snapshot.homeLink,
                    connectionAttemptId = snapshot.connectionAttemptId,
                    autoConnectEnabled = autoConnect,
                    onStartClick = onStart,
                    onMakeDiscoverable = onMakeDiscoverable,
                    onStopClick = onStop,
                    onToggleAutoConnect = onToggleAutoConnect,
                    autoConnectToggleEnabled = startup.automaticReady || autoConnect,
                    profileLabel = profileLabel,
                    badgeKey = badgeKey,
                )
                SilentLaunchCard(onToggleSilentLaunch)
                ProjectionHelpCard(snapshot)
                ReceiverPairingRecoveryCard(snapshot, onStop)
                // 四枚状态芯片改成 2×2：原来单行横滑，Shizuku 在窄屏上被挤出屏幕
                StatGrid(
                    snapshot = snapshot,
                    onOpenShizuku = onOpenShizukuSettings,
                    degradedHint = degradedChipHint(snapshot, startup),
                )
                if (startup.manualReady) Checklist()
                if (snapshot.link is io.github.hypercar.core.LinkState.Connected) {
                    ConnectionStageCard(snapshot.pipeline.takeIf { it.active }
                        ?: io.github.hypercar.core.PipelineDiagnostics())
                }
                FirstConnectGuideCard(startup, snapshot, pairingGuideExpanded) { pairingGuideExpanded = !pairingGuideExpanded }

                Spacer(modifier = Modifier.height(8.dp + LocalFloatingNavBarClearance.current))
            }
        }
    }
}

@Composable
private fun SilentLaunchCard(onToggle: (Boolean) -> Unit) {
    val enabled = remember(SettingsRevision.value) { SettingsStore.silentLaunch }
    GlassPanel(modifier = Modifier.fillMaxWidth()) {
        SwitchRow(
            title = stringResource(R.string.phone_silent_launch),
            subtitle = stringResource(R.string.phone_silent_launch_hint),
            checked = enabled,
            onCheckedChange = onToggle,
        )
    }
}

@Composable
private fun ProjectionHelpCard(snapshot: SessionSnapshot) {
    val issue = snapshot.homeStartIssue
    if (issue != null) {
        val retrying = issue == HomeStartIssue.RETRYING
        GlassPanel(modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(if (retrying) R.string.phone_home_retrying else R.string.phone_home_unavailable),
                style = MaterialTheme.typography.titleMedium,
                color = if (retrying) AmberWarning else MaterialTheme.colorScheme.error)
            val detail = when (issue) {
                HomeStartIssue.RETRYING -> R.string.phone_home_retry_detail
                HomeStartIssue.SHELL -> R.string.phone_home_shell_detail
                HomeStartIssue.DISPLAY -> R.string.phone_home_display_detail
            }
            Text(stringResource(detail), style = MaterialTheme.typography.bodySmall,
                color = TextSecondary, modifier = Modifier.padding(top = 8.dp))
        }
        return
    }
    val jovi = snapshot.showJoviHelp
    if (!jovi && !snapshot.showCarLifeHelp) return
    GlassPanel(modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(if (jovi) R.string.phone_jovi_waiting_desktop else R.string.phone_carlife_waiting_video),
            style = MaterialTheme.typography.titleMedium,
            color = AmberWarning)
        Text(stringResource(if (jovi) R.string.phone_jovi_check_desktop else R.string.phone_carlife_wireless_instructions),
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary, modifier = Modifier.padding(vertical = 8.dp))
        SystemCarLifeSettingsShortcut(enabled = true, showFallback = true, filled = false, showJoviGuide = true)
    }
}

@Composable
private fun ReceiverPairingRecoveryCard(snapshot: SessionSnapshot, onStop: () -> Unit) {
    val scope = rememberCoroutineScope()
    val recovery = snapshot.receiverPairingRecovery ?: return
    if (recovery.attempt != snapshot.connectionAttemptId || snapshot.link is LinkState.Connected) return
    val context = LocalContext.current
    val canReset = snapshot.canResetPairing(recovery)
    var confirm by remember(recovery) { mutableStateOf(false) }
    var resetting by remember(recovery) { mutableStateOf(false) }
    val name = recovery.name ?: recovery.receiver ?: stringResource(R.string.phone_unnamed_device)
    GlassPanel(modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.phone_pairing_proof_failed), style = MaterialTheme.typography.titleMedium,
            color = AmberWarning)
        val detail = when {
            recovery.receiver == null -> stringResource(R.string.phone_pairing_recovery_unknown)
            canReset -> stringResource(R.string.phone_pairing_recovery_ready, name)
            else -> stringResource(R.string.phone_pairing_recovery_stop_first, name)
        }
        Text(detail, style = MaterialTheme.typography.bodySmall, color = TextSecondary,
            modifier = Modifier.padding(top = 6.dp))
        if (recovery.receiver != null && (canReset || snapshot.link is LinkState.Negotiating)) {
            CapsuleButton(
                text = stringResource(if (canReset) R.string.phone_reset_head_unit_pairing else R.string.phone_stop),
                onClick = { if (canReset) confirm = true else onStop() },
                enabled = !resetting,
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                filled = false,
            )
        }
    }
    if (confirm && canReset) {
        ResetPairingDialog(targetName = name, onDismiss = { confirm = false }, onConfirm = {
            confirm = false
            resetting = true
            scope.launch {
                try {
                    val result = HyperCarRepo.resetPairingFromFailure(recovery)
                    android.widget.Toast.makeText(context, result.localizedStatus(context), android.widget.Toast.LENGTH_LONG).show()
                } finally { resetting = false }
            }
        })
    }
}

@Composable
private fun PhoneVideoPerformance(source: String?, snapshot: SessionSnapshot, profile: String?) {
    val selected = SettingsStore.targetCarMac
    val useRecent = selected.isNullOrBlank()
    val peer = PairingEvidence.assessmentReceiver(selected, SettingsStore.pairedCars)
    val live = source?.let(snapshot::receiverTargetFor)
    val liveTarget = live?.takeIf { peer != null && peer.equals(it.peer, ignoreCase = true) &&
        (!useRecent || snapshot.link is LinkState.Connected) }
    val receiver = liveTarget ?: if (source != null && peer != null) {
        SettingsStore.assessmentDisplay(profile, peer, useRecent)
            ?.let { VideoReceiverTarget(source, it.width, it.height, it.maxFps, peer, it.hevcAllowed) }
    } else null
    val sourceStatus = snapshot.videoSourceStatusFor(source, peer)
    val performance = when {
        receiver == null -> null
        sourceStatus != null -> sourceStatus.performance(receiver)
        else -> {
            val plan = receiver.applyTo(VideoEncodingPlan.fit(receiver.width, receiver.height, SettingsStore.videoFps))
            val preferred = VideoCodecPolicy.preferred(SettingsStore.videoCodec, receiver.hevcAllowed == true)
            key(receiver, plan, preferred) {
                produceState<VideoPerformance?>(initialValue = null) {
                    value = withContext(Dispatchers.IO) {
                        runCatching {
                            val forceFill = io.github.hypercar.session.CarLifeSourcePolicy.isGateway(receiver.source) &&
                                SettingsStore.projectionForceFill
                            VideoHardwareCapabilities.forProjection(forceFill).estimatePerformance(receiver.source, plan, preferred)
                        }.getOrNull()
                    }
                }.value
            }
        }
    }
    val color = when (performance) {
        VideoPerformance.SMOOTH -> MintGreen
        VideoPerformance.STUTTER_WHILE_INTERACTING -> AmberWarning
        VideoPerformance.VERY_CHOPPY, VideoPerformance.CANNOT_START -> MaterialTheme.colorScheme.error
        null -> TextSecondary
    }
    Text(stringResource(R.string.phone_phone_streaming_capability, performance?.label?.localizedStatus() ?: stringResource(R.string.phone_awaiting_assessment)), color = color, style = MaterialTheme.typography.bodySmall)
    if (receiver != null) {
        val display = buildList {
            add("${receiver.width}×${receiver.height}")
            add(receiver.maxFps?.let { stringResource(R.string.phone_max_fps, it) } ?: stringResource(R.string.phone_no_frame_rate_limit_reported))
            if (receiver.hevcAllowed == true) add(if (liveTarget != null) stringResource(R.string.phone_hevc_negotiated) else stringResource(R.string.phone_previously_negotiated_hevc))
        }.joinToString(" · ")
        val receiverLabel = if (useRecent) stringResource(R.string.phone_last_connected_head_unit) else stringResource(R.string.phone_head_unit)
        Text("$receiverLabel $display", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
        val detail = when {
            sourceStatus?.unavailable == true -> stringResource(R.string.phone_the_phone_cannot_sustain_streaming)
            sourceStatus?.encoding != null -> stringResource(R.string.phone_performance_encoder_estimate)
            sourceStatus != null -> stringResource(R.string.phone_performance_source_pending)
            else -> stringResource(R.string.phone_performance_hardware_estimate)
        }
        Text(detail, color = TextSecondary, style = MaterialTheme.typography.bodySmall)
    }
}

/**
 * Shizuku 芯片上的降级模式提示（原首页下方那张大卡的内容）。
 *
 * 只留一句最要紧的：还差什么动作。null = 不需要提示（Shizuku 已启用）。
 */
internal fun StartupReadiness.radioSettingsEntries(): List<Pair<Int, String>> = buildList {
    if (!bluetoothEnabled) add(R.string.phone_open_bluetooth_settings to Settings.ACTION_BLUETOOTH_SETTINGS)
    if (!wifiEnabled) add(R.string.phone_open_wifi_settings to Settings.ACTION_WIFI_SETTINGS)
}

@Composable
private fun degradedChipHint(snapshot: SessionSnapshot, startup: StartupReadiness): String? = when {
    snapshot.shizukuReady -> null
    io.github.hypercar.settings.SettingsStore.systemCarLifeMode -> stringResource(R.string.phone_carlife_projection_works_without_shizuku)
    io.github.hypercar.settings.SettingsStore.carWithMode -> startup.carWithSourceProvider?.let {
        stringResource(R.string.phone_carwith_works_without_shizuku, it.label)
    }
    else -> stringResource(R.string.phone_hypercar_requires_shizuku)
}


@Composable
private fun FirstConnectGuideCard(startup: StartupReadiness, snapshot: SessionSnapshot, expanded: Boolean, onToggleGuide: () -> Unit) {
    val context = LocalContext.current
    val revision = SettingsRevision.value
    val headUnit = remember(revision) { HeadUnitProfiles.selection().profile }
    val showBmwReconnectHelp = headUnit?.id == HeadUnitProfiles.BMW_ID85.id
    LocalConfiguration.current
    val headUnitText = headUnit?.displayText(context)
    val connected = snapshot.link is LinkState.Connected
    GlassPanel(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 14.dp),
    ) {
        // 车机档案：品牌/型号决定这套协议按谁的习惯跑，引导里必须点名，
        // 否则用户不知道自己选的对不对（设置里可改）。
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.phone_streaming_assessment_and_connection_guide),
                style = MaterialTheme.typography.titleSmall,
                color = TextPrimary,
                modifier = Modifier.weight(1f),
            )
            if (headUnitText != null) {
                Text(
                    text = stringResource(R.string.phone_head_unit_summary, headUnitText.label),
                    style = MaterialTheme.typography.labelSmall,
                    color = io.github.hypercar.ui.theme.ElectricCyan,
                    textAlign = TextAlign.End,
                    modifier = Modifier.weight(1f).padding(start = 8.dp),
                )
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        val identified by Iap2Peer.identifiedModel.collectAsStateWithLifecycle()
        val target = remember(revision) { SettingsStore.targetCarMac }
        val model = identified?.takeIf { target.isNullOrBlank() || it.peer.equals(target, true) }
        if (ReceiverCompatibility.suggestBmwId6(headUnit?.id, model?.name)) {
            Text(stringResource(R.string.phone_bmw_nbt_profile_hint),
                style = MaterialTheme.typography.bodySmall, color = AmberWarning)
            Spacer(modifier = Modifier.height(8.dp))
        }
        key(revision) { PhoneVideoPerformance(startup.source, snapshot, headUnit?.protocolProfileId) }
        if (connected) return@GlassPanel
        Spacer(modifier = Modifier.height(4.dp))
        TextButton(onClick = onToggleGuide, contentPadding = PaddingValues(end = 12.dp)) {
            val label = when {
                expanded -> R.string.phone_hide_connection_steps
                showBmwReconnectHelp -> R.string.phone_show_pairing_and_reconnect_steps
                else -> R.string.phone_show_first_time_connection_steps
            }
            Text(stringResource(label))
        }
        if (expanded) FirstConnectSteps(startup, headUnitText?.pairingHint, showBmwReconnectHelp)
    }
}

@Composable
private fun FirstConnectSteps(startup: StartupReadiness, pairingHint: String?, showBmwReconnectHelp: Boolean) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val source = startup.source
    val sourceTip = when (source) {
        "car_ui" -> stringResource(R.string.phone_guide_hypercar_source)
        "carwith" -> when (startup.carWithSourceProvider) {
            CarWithSourceProvider.Xiaomi -> stringResource(R.string.phone_guide_carwith_source)
            CarWithSourceProvider.Oppo -> stringResource(R.string.phone_guide_car_plus_source)
            null -> stringResource(R.string.phone_carwith_unavailable)
        }
        "system_carlife" -> stringResource(R.string.phone_guide_carlife_source)
        else -> stringResource(R.string.phone_guide_choose_source)
    }
    val carLifeTip = if (source == "system_carlife") {
        stringResource(R.string.phone_carlife_wireless_tip)
    } else ""
    // Older downloaded profiles can still contain the obsolete manual CarPlay selection prompt.
    val vehicleTip = pairingHint?.takeUnless { it.isBlank() || "选成 CarPlay 手机" in it }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (showBmwReconnectHelp) {
            PairingGuideStep(
                stringResource(R.string.phone_guide_bmw_reconnect_title),
                stringResource(R.string.phone_guide_bmw_reconnect),
            )
        }
        PairingGuideStep(
            stringResource(R.string.phone_guide_prepare_title),
            stringResource(R.string.phone_guide_prepare_phone, sourceTip),
        )
        PairingGuideStep(
            stringResource(R.string.phone_remove_previous_pairing_records),
            stringResource(if (showBmwReconnectHelp) R.string.phone_guide_bmw_forget_devices
                else R.string.phone_guide_forget_devices),
        )
        PairingGuideStep(
            stringResource(R.string.phone_guide_pair_title),
            stringResource(R.string.phone_guide_pair,
                vehicleTip?.let { stringResource(R.string.phone_guide_vehicle_tip, it) }.orEmpty(), carLifeTip),
        )
        PairingGuideStep(
            stringResource(R.string.phone_check_the_picture_and_sound),
            stringResource(R.string.phone_guide_verify_connection),
        )
        TextButton(
            onClick = {
                runCatching {
                    context.startActivity(android.content.Intent(
                        android.content.Intent.ACTION_VIEW,
                        android.net.Uri.parse("https://github.com/fw867/hypercar/blob/main/docs/HEADUNIT-PROFILES.md"),
                    ))
                }
            },
            contentPadding = PaddingValues(end = 12.dp),
        ) {
            Text(stringResource(R.string.phone_guide_open_profiles))
        }
    }
}

@Composable
private fun PairingGuideStep(title: String, description: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.bodySmall, color = TextPrimary, fontWeight = FontWeight.Medium)
        Text(description, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
    }
}




