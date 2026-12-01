package io.github.hypercar.ui.screens

import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.hypercar.ui.components.GlassPanel
import io.github.hypercar.ui.components.SectionLabel
import io.github.hypercar.ui.theme.TextPrimary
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
    var routes by remember(context) { mutableStateOf(yadeaAudioOutputs(context)) }
    var menuOpen by remember { mutableStateOf(false) }

    DisposableEffect(context) {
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
            "在 Android 蓝牙设置中连接车辆并启用媒体音频。",
            color = TextSecondary,
            style = MaterialTheme.typography.bodySmall,
        )
        val routeLabel = when (val id = routeId) {
            null -> "跟随系统"
            else -> routes.firstOrNull { it.id == id }?.label ?: "选定设备已断开"
        }
        Box {
            TextButton(onClick = { menuOpen = true }) {
                Text("音频输出 · $routeLabel", color = TextPrimary)
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(text = { Text("跟随系统") }, onClick = {
                    YadeaProjectionService.setRoute(null)
                    menuOpen = false
                })
                routes.forEach { route ->
                    DropdownMenuItem(text = { Text(route.label) }, onClick = {
                        YadeaProjectionService.setRoute(route.id)
                        menuOpen = false
                    })
                }
            }
        }
        if (state.active) {
            Text(state.route, color = TextSecondary, style = MaterialTheme.typography.bodySmall)
        }
    }
}
