package io.github.hypercar.webcast

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.hypercar.R
import io.github.hypercar.core.LinkState
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.settings.ProjectionTarget
import io.github.hypercar.shizuku.ShizukuState
import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.ui.components.CapsuleButton
import io.github.hypercar.ui.components.GlassPanel
import io.github.hypercar.ui.components.LocalFloatingNavBarClearance
import io.github.hypercar.ui.theme.TextPrimary
import io.github.hypercar.ui.theme.TextSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun BrowserHome(state: BrowserState) {
    val context = LocalContext.current
    val authorization by ShizukuTools.status.collectAsStateWithLifecycle()
    var scan by remember { mutableIntStateOf(0) }
    var hosts by remember { mutableStateOf(emptyList<String>()) }
    var selected by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(state.run, scan) {
        if (state.run == null) {
            hosts = withContext(Dispatchers.IO) { runCatching { BrowserAccess.addresses() }.getOrDefault(emptyList()) }
            if (selected !in hosts) selected = hosts.firstOrNull()
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(stringResource(R.string.browser_title), color = TextPrimary, style = MaterialTheme.typography.headlineMedium)
        GlassPanel(contentPadding = PaddingValues(20.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                if (state.run != null) {
                    if (state.address.isNotEmpty()) {
                        Text(stringResource(if (state.link is LinkState.Connected) R.string.browser_live else R.string.browser_waiting),
                            color = TextSecondary)
                        Text(state.address, color = TextPrimary, style = MaterialTheme.typography.titleLarge)
                        Text("PIN   ${state.pin}", color = TextPrimary, style = MaterialTheme.typography.headlineMedium)
                        Text(stringResource(R.string.browser_verify), color = TextSecondary)
                        Text(state.fingerprint, color = TextPrimary, style = MaterialTheme.typography.bodySmall)
                    }
                    CapsuleButton(stringResource(R.string.browser_stop),
                        onClick = { BrowserProjectionService.stop(context, state.run) },
                        enabled = state.link != LinkState.Stopping, modifier = Modifier.fillMaxWidth())
                } else {
                    Text(stringResource(R.string.browser_help), color = TextSecondary)
                    if (authorization != ShizukuState.Ready) {
                        TextButton(onClick = {
                            ShizukuTools.refresh(context)
                            ShizukuTools.requestPermissionIfNeeded()
                        }) { Text(stringResource(R.string.browser_permission)) }
                    } else state.error?.let { Text(stringResource(it), color = TextPrimary) }
                    if (hosts.isEmpty()) Text(stringResource(R.string.browser_network), color = TextSecondary)
                    hosts.forEach { host ->
                        CapsuleButton(host, { selected = host }, Modifier.fillMaxWidth(), filled = selected == host)
                    }
                    TextButton(onClick = { scan++ }) { Text(stringResource(R.string.browser_refresh)) }
                    CapsuleButton(stringResource(R.string.browser_begin),
                        onClick = { selected?.let { BrowserProjectionService.start(context, it) } },
                        enabled = selected != null && authorization == ShizukuState.Ready, modifier = Modifier.fillMaxWidth())
                    CapsuleButton(stringResource(R.string.browser_leave),
                        onClick = { HyperCarRepo.setProjectionTarget(context, ProjectionTarget.CarPlay) },
                        modifier = Modifier.fillMaxWidth(), filled = false)
                }
            }
        }
        Text(stringResource(R.string.browser_timeout), color = TextSecondary, style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(LocalFloatingNavBarClearance.current))
    }
}
