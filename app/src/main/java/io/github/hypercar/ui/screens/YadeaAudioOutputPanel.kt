package io.github.hypercar.ui.screens

import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import io.github.hypercar.R
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.hypercar.ui.components.GlassPanel
import io.github.hypercar.ui.components.SectionLabel
import io.github.hypercar.ui.theme.TextSecondary
import io.github.hypercar.yadea.YadeaProjectionService
import io.github.hypercar.yadea.yadeaAudioOutputs

@Composable
internal fun YadeaAudioOutputPanel(
    sectionTitle: String,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val state by YadeaProjectionService.sessionState.collectAsStateWithLifecycle()
    val routeId by YadeaProjectionService.audioRoute.collectAsStateWithLifecycle()
    val locales = LocalConfiguration.current.locales
    var routes by remember(context, locales) { mutableStateOf(yadeaAudioOutputs(context)) }
    var menuOpen by remember { mutableStateOf(false) }

    DisposableEffect(context, locales) {
        val manager = context.getSystemService(AudioManager::class.java)
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                routes = yadeaAudioOutputs(context)
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                routes = yadeaAudioOutputs(context)
            }
        }
        manager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
        onDispose { manager.unregisterAudioDeviceCallback(callback) }
    }

    SectionLabel(text = sectionTitle)
    GlassPanel(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Text(
            stringResource(R.string.phone_yadea_connect_audio),
            color = TextSecondary,
            style = MaterialTheme.typography.bodySmall,
        )
        val routeLabel = when (val id = routeId) {
            null -> stringResource(R.string.phone_yadea_system_route)
            else -> routes.firstOrNull { it.id == id }?.label ?: stringResource(R.string.phone_yadea_output_disconnected)
        }
        Spacer(Modifier.height(8.dp))
        Box {
            SettingsSelectionRow(
                value = stringResource(R.string.phone_yadea_output_format, routeLabel),
                onClick = { menuOpen = true },
            )
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(text = { Text(stringResource(R.string.phone_yadea_system_route), style = MaterialTheme.typography.bodyMedium) }, onClick = {
                    YadeaProjectionService.setRoute(null)
                    menuOpen = false
                })
                routes.forEach { route ->
                    DropdownMenuItem(text = { Text(route.label, style = MaterialTheme.typography.bodyMedium) }, onClick = {
                        YadeaProjectionService.setRoute(route.id)
                        menuOpen = false
                    })
                }
            }
        }
        if (state.active) {
            Spacer(Modifier.height(8.dp))
            Text(state.route.resolve(context), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
        }
    }
}
