package io.github.hypercar.ui.screens

import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.hypercar.R
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import io.github.hypercar.ui.components.GlassSwitch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.hypercar.core.localizedStatus
import io.github.hypercar.ui.components.AdaptiveChoiceGroup
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.settings.ProjectionTarget
import io.github.hypercar.settings.SettingsRevision
import io.github.hypercar.settings.SettingsStore
import io.github.hypercar.ui.components.CapsuleButton
import io.github.hypercar.ui.components.GlassPanel
import io.github.hypercar.ui.components.SectionLabel
import io.github.hypercar.ui.theme.TextSecondary
import io.github.hypercar.yadea.YadeaConnectionMode
import io.github.hypercar.yadea.YadeaInstrumentNetwork
import io.github.hypercar.yadea.YadeaProjectionService
import kotlinx.coroutines.launch

@Composable
internal fun ElectricVehicleSettings(selected: Boolean, connected: Boolean) {
    ProjectionTargetControl(ProjectionTarget.Yadea, selected, connected)
    InstrumentNetworkSection(connected)
    YadeaDisplayAndAudioSection()
}

@Composable
private fun ProjectionTargetControl(target: ProjectionTarget, selected: Boolean, connected: Boolean) {
    val context = LocalContext.current
    SectionLabel(target.label.localizedStatus())
    GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
        when {
            selected -> Text(stringResource(R.string.phone_current_projection_target), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
            connected -> Text(stringResource(R.string.phone_disconnect_to_change_target), color = TextSecondary,
                style = MaterialTheme.typography.bodySmall)
            else -> CapsuleButton(
                stringResource(R.string.phone_use, target.label.localizedStatus()),
                onClick = { HyperCarRepo.setProjectionTarget(context, target) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun InstrumentNetworkSection(connected: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var address by rememberSaveable { mutableStateOf(SettingsStore.yadea.instrumentIp) }
    val mode = remember(SettingsRevision.value) { SettingsStore.yadea.connectionMode }
    val currentAddress = address.trim()
    var pinging by remember { mutableStateOf(false) }
    var pingResult by remember { mutableStateOf<Pair<String, String>?>(null) }
    SectionLabel(text = stringResource(R.string.phone_yadea_dashboard_network))
    GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
        AdaptiveChoiceGroup(
            options = YadeaConnectionMode.entries.map { it to it.label.localizedStatus() },
            selected = mode,
            enabled = { !connected },
            onSelect = {
                SettingsStore.yadea.connectionMode = it
                SettingsRevision.bump()
            },
        )
        if (mode == YadeaConnectionMode.Manual) {
            OutlinedTextField(
                value = address,
                onValueChange = { input ->
                    address = input
                    SettingsStore.yadea.instrumentIp = input.trim()
                    SettingsRevision.bump()
                },
                enabled = !connected,
                singleLine = true,
                label = { Text(stringResource(R.string.phone_dashboard_ip_address)) },
                isError = address.isNotBlank() && !YadeaProjectionService.isValidInstrumentIp(address),
                supportingText = { Text(stringResource(R.string.phone_dashboard_wifi_hint)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                modifier = Modifier.fillMaxWidth(),
            )
            TextButton(
                enabled = !connected && !pinging && YadeaProjectionService.isValidInstrumentIp(currentAddress),
                onClick = {
                    pinging = true
                    pingResult = null
                    scope.launch {
                        try {
                            pingResult = currentAddress to YadeaInstrumentNetwork.check(context, currentAddress)
                        } finally {
                            pinging = false
                        }
                    }
                },
            ) { Text(if (pinging) stringResource(R.string.phone_pinging) else stringResource(R.string.phone_ping_dashboard)) }
            pingResult?.takeIf { it.first == currentAddress }?.second?.let { result ->
                Text(result.localizedStatus(), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
            }
        } else if (mode == YadeaConnectionMode.P2p) {
            Text(stringResource(R.string.phone_dashboard_p2p_hint), color = TextSecondary,
                style = MaterialTheme.typography.bodySmall)
        } else {
            Text(stringResource(R.string.phone_yadea_scan_ap_hint), color = TextSecondary,
                style = MaterialTheme.typography.bodySmall)
        }
        if (mode != YadeaConnectionMode.Manual) {
            val filter = remember(SettingsRevision.value) { SettingsStore.yadea.filterInstrumentNames }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.phone_yadea_filter_names))
                    Text(
                        stringResource(R.string.phone_yadea_filter_names_hint),
                        color = TextSecondary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                GlassSwitch(
                    checked = filter,
                    enabled = !connected,
                    onCheckedChange = {
                        SettingsStore.yadea.filterInstrumentNames = it
                        SettingsRevision.bump()
                    },
                )
            }
        }
    }
}

@Composable
private fun YadeaDisplayAndAudioSection() {
    val state by YadeaProjectionService.sessionState.collectAsStateWithLifecycle()
    YadeaAudioOutputPanel(sectionTitle = stringResource(R.string.phone_yadea_media_audio))
    SectionLabel(text = stringResource(R.string.phone_yadea_display_parameters))
    GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
        val display = state.display
        Text(if (display == null) stringResource(R.string.phone_dashboard_display_negotiation)
            else stringResource(R.string.phone_display_details, display.width, display.height, display.fps,
                stringResource(if (display.negotiated) R.string.phone_confirmed_by_dashboard else R.string.phone_local_fallback)),
            color = TextSecondary, style = MaterialTheme.typography.bodySmall)
    }
}
