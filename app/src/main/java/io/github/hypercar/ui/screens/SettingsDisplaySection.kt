@file:Suppress("DEPRECATION")   // 平台 API / 旧图标名已废弃但当前无替代，统一在此抑制
package io.github.hypercar.ui.screens

import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.hypercar.R
import io.github.hypercar.core.CarWithInstrumentMap
import io.github.hypercar.carui.MapPresentation
import io.github.hypercar.carui.MapPreview
import io.github.hypercar.settings.InstrumentCrop
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.key
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.hypercar.session.CarLifeShortcutHost
import io.github.hypercar.session.CarWithSourceProvider
import io.github.hypercar.session.CarLifeSourcePolicy
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.session.PairingEvidence
import io.github.hypercar.session.JoviCarLifeShortcut
import io.github.hypercar.session.StartupRequirements
import io.github.hypercar.session.HonorCarLifeShortcut
import io.github.hypercar.headunit.HeadUnitProfiles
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
import io.github.hypercar.ui.components.CapsuleButton
import io.github.hypercar.ui.components.GlassPanel
import io.github.hypercar.ui.components.SectionLabel
import io.github.hypercar.ui.theme.AmberWarning
import io.github.hypercar.ui.theme.ElectricCyan
import io.github.hypercar.ui.theme.StrokeGlass
import io.github.hypercar.ui.theme.TextPrimary
import io.github.hypercar.ui.theme.TextSecondary

/**
 * 分辨率预设（**兜底用**）。实际分辨率以车机 `/info` 回报为准，手机回报实际
 * 编码尺寸后还会再覆盖一次；只有两者都拿不到时才落到这里。宽度均为偶数。
 */
private val FpsOptions = listOf(30, 60)


/* ---------- 分辨率 / 帧率 ---------- */

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ResolutionSection() {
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
            AdaptiveChoiceGroup(
                title = stringResource(R.string.phone_video_codec_next_connection),
                hint = stringResource(R.string.phone_hevc_fallback_hint),
                options = listOf("h264" to "H.264", "hevc" to stringResource(R.string.phone_prefer_hevc)),
                selected = videoCodec,
                onSelect = { videoCodec = it; SettingsStore.videoCodec = it },
            )

        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FpsSegment(fps: Int, onFpsChanged: (Int) -> Unit) {
    AdaptiveChoiceGroup(
        title = stringResource(R.string.phone_frame_rate),
        hint = stringResource(R.string.phone_frame_rate_hint),
        options = FpsOptions.map { it to "$it fps" },
        selected = fps,
        onSelect = onFpsChanged,
    )
}

@Composable
internal fun ScreenResourceSection() {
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

internal fun audioFormatHint(codec: String): Int = when (codec) {
    "pcm" -> R.string.phone_audio_format_pcm_hint
    "aac" -> R.string.phone_audio_format_aac_hint
    else -> R.string.phone_audio_format_auto_hint
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AudioSection() {
    var ringtone by remember { mutableStateOf(SettingsStore.carRingtone) }
    var codec by rememberSaveable { mutableStateOf(SettingsStore.audioCodec) }
    var independentNavigationAudio by rememberSaveable { mutableStateOf(SettingsStore.independentNavigationAudio) }
    GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)) {
        AdaptiveChoiceGroup(
            title = stringResource(R.string.phone_audio_format),
            hint = stringResource(audioFormatHint(codec)),
            options = listOf(
                "auto" to stringResource(R.string.phone_automatic),
                "pcm" to stringResource(R.string.phone_prefer_pcm),
                "aac" to stringResource(R.string.phone_prefer_aac),
            ),
            selected = codec,
            onSelect = { codec = it; SettingsStore.audioCodec = it },
        )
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
                    hint = when {
                        connected -> stringResource(R.string.phone_disconnect_to_switch_projection_sources)
                        current == "system_carlife" -> stringResource(R.string.phone_carlife_wireless_instructions)
                        current == "carwith" && carWithLabel != null -> stringResource(R.string.phone_carwith_scaling_hint, carWithLabel)
                        current == "carwith" -> stringResource(R.string.phone_carwith_unavailable)
                        !shizukuReadyForSwitches -> stringResource(R.string.phone_hypercar_authorization_needed)
                        else -> stringResource(R.string.phone_hypercar_display_hint)
                    },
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
                )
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
            Spacer(Modifier.height(4.dp))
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
                Spacer(Modifier.height(4.dp))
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
            Spacer(Modifier.height(4.dp))
            Text(stringResource(R.string.phone_carlife_source_instructions),
                color = TextSecondary, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(8.dp))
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
private fun InstrumentCropSettings(source: String) {
    var expanded by remember(source) { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }) {
        Text(stringResource(R.string.phone_cluster_crop), color = ElectricCyan)
    }
    if (!expanded) return
    var region by remember(source) {
        val current = when {
            source == "car_ui" -> InstrumentCrop.select(MapPreview.currentInstrumentMap()?.presentation != MapPresentation.CARD)
            HyperCarRepo.carWithInstrumentMapAllowed -> CarWithInstrumentMap.current()?.cropRegion
            else -> null
        }
        mutableStateOf(current ?: InstrumentCrop.Full)
    }
    var steps by remember(region) { mutableStateOf(SettingsStore.instrumentCrop(region)) }
    fun adjust(next: Int) {
        SettingsStore.setInstrumentCrop(region, next)
        steps = SettingsStore.instrumentCrop(region)
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AdaptiveChoiceGroup(
            options = listOf(InstrumentCrop.Card to stringResource(R.string.phone_cluster_card),
                InstrumentCrop.Full to stringResource(R.string.phone_cluster_full)),
            selected = region, onSelect = { region = it },
            hint = stringResource(R.string.phone_cluster_crop_hint),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { adjust(steps - 1) }, enabled = steps > -InstrumentCrop.LIMIT) {
                Text(stringResource(R.string.phone_cluster_left))
            }
            Text(stringResource(R.string.phone_cluster_percent, steps / 2f), color = TextPrimary,
                style = MaterialTheme.typography.titleSmall)
            TextButton(onClick = { adjust(steps + 1) }, enabled = steps < InstrumentCrop.LIMIT) {
                Text(stringResource(R.string.phone_cluster_right))
            }
        }
        TextButton(onClick = { adjust(0) }, enabled = steps != 0, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.phone_cluster_reset))
        }
    }
}

@Composable
private fun InstrumentMusicOptions(connected: Boolean) {
    val saved = remember(SettingsRevision.value) { SettingsStore.instrumentMusicMode }
    AdaptiveChoiceGroup(
        title = stringResource(R.string.phone_instrument_music),
        hint = stringResource(R.string.phone_instrument_music_hint),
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
}

@Composable
private fun ProjectionControlSwitches(source: String, connected: Boolean, shizukuReady: Boolean,
                            provider: CarWithSourceProvider? = null) {
    val scope = rememberCoroutineScope()
    val connectedNow by androidx.compose.runtime.rememberUpdatedState(connected)
    val self = source == "car_ui"
    if (SettingsStore.projectionTarget == ProjectionTarget.CarPlay) {
        InstrumentCropSettings(source)
        Spacer(Modifier.height(if (self) 12.dp else 2.dp))
        InstrumentMusicOptions(connected)
    }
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
    if (carPlus && saved && android.os.Build.VERSION.SDK_INT >= 36) {
        var wx by remember { mutableStateOf(SettingsStore.systemWechatAudio) }
        SwitchRow(
            title = "微信通话音频（实验）",
            subtitle = "支持微信语音和视频来电、主动拨出。需要 Shizuku，重连生效。",
            checked = wx,
            enabled = state.enabled,
            onCheckedChange = { value ->
                scope.launch {
                    if (state.canChange(ShizukuTools.verifyReady(), connectedNow || HyperCarRepo.hasCurrentSession,
                            source == SettingsStore.carSource)) {
                        SettingsStore.systemWechatAudio = value
                        wx = value
                    }
                }
            },
        )
        var bmwSpeaker by remember { mutableStateOf(SettingsStore.bmwCallSpeaker) }
        if (carPlus) {
            SwitchRow(
                title = "普通电话优先宝马出声（实验）",
                subtitle = "下次普通电话双向传输稳定后尝试关闭手机听筒和外放。若车机无声，请断开投屏并关闭本项。",
                checked = bmwSpeaker, enabled = shizukuReady && !connected,
                onCheckedChange = { SettingsStore.bmwCallSpeaker = it; bmwSpeaker = it })
        }
    }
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
