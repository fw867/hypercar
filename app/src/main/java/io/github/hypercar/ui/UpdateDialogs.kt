package io.github.hypercar.ui

import android.content.Context
import android.widget.Toast
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.repeatOnLifecycle
import io.github.hypercar.R
import io.github.hypercar.ui.theme.ElectricCyan
import io.github.hypercar.ui.theme.SurfaceInset
import io.github.hypercar.ui.theme.TextPrimary
import io.github.hypercar.ui.theme.TextSecondary
import io.github.hypercar.update.InstallState
import io.github.hypercar.update.ReleaseInfo
import io.github.hypercar.update.UpdateCenter
import io.github.hypercar.update.UpdateInstaller

internal fun openUpdateBrowser(context: Context, info: ReleaseInfo) {
    for (url in listOfNotNull(info.apkUrl, info.pageUrl)) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
            return
        } catch (_: RuntimeException) {
            // Try the release page if there is no handler for a direct APK link.
        }
    }
    Toast.makeText(context, R.string.phone_update_no_browser, Toast.LENGTH_SHORT).show()
}

@Composable
internal fun UpdateDialogs() {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val lifecycle by owner.lifecycle.currentStateAsState()
    val pending by UpdateCenter.startupOffer.collectAsStateWithLifecycle()
    val install by UpdateInstaller.state.collectAsStateWithLifecycle()
    var offer by remember { mutableStateOf<ReleaseInfo?>(null) }
    LaunchedEffect(owner) {
        UpdateInstaller.restore(context.applicationContext)
        // singleTask can keep this composition alive across many foreground launches.
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            UpdateCenter.check(context, startup = true)
        }
    }
    install?.let {
        InstallDialog(it)
        return
    }
    val info = offer ?: pending?.takeIf { lifecycle == Lifecycle.State.RESUMED } ?: return
    val titles = remember(info) { info.updateTitles() }
    AlertDialog(
        // Don't consume a reminder if the Activity stops before the dialog is laid out.
        modifier = Modifier.onGloballyPositioned {
            if (offer == null && owner.lifecycle.currentState == Lifecycle.State.RESUMED &&
                UpdateInstaller.state.value == null && UpdateCenter.takeStartupOffer(context, info)) {
                offer = info
            }
        },
        onDismissRequest = { offer = null },
        containerColor = SurfaceInset,
        title = { Text(stringResource(R.string.phone_new_version_available, info.version), color = TextPrimary) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.phone_installed_version, UpdateCenter.currentVersion),
                    color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                titles.forEach { title ->
                    Text(if (titles.size > 1) "• $title" else title,
                        color = TextPrimary, style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                offer = null
                if (info.apkUrl != null) UpdateInstaller.download(context, info)
                else openUpdateBrowser(context, info)
            }) {
                Text(stringResource(if (info.apkUrl != null) R.string.phone_download_update else R.string.phone_open_release_page),
                    color = ElectricCyan)
            }
        },
        dismissButton = {
            Row {
                if (info.apkUrl != null) TextButton(onClick = {
                    offer = null
                    openUpdateBrowser(context, info)
                }) { Text(stringResource(R.string.phone_update_browser), color = ElectricCyan) }
                TextButton(onClick = { offer = null }) { Text(stringResource(R.string.phone_later), color = TextSecondary) }
            }
        },
    )
}

@Composable
private fun InstallDialog(state: InstallState) {
    val context = LocalContext.current
    if (state is InstallState.Downloading) return
    val ready = state as? InstallState.Ready
    var installError by remember(ready) { mutableStateOf(false) }
    var allowed by remember(ready) { mutableStateOf(ready != null && context.packageManager.canRequestPackageInstalls()) }
    fun install() {
        if (ready == null || UpdateInstaller.state.value !== ready) return
        runCatching {
            context.startActivity(UpdateInstaller.installIntent(context, ready))
            UpdateInstaller.close(context)
        }.onFailure { installError = true }
    }
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        allowed = context.packageManager.canRequestPackageInstalls()
        if (allowed) install()
    }
    AlertDialog(
        onDismissRequest = { UpdateInstaller.close(context) },
        containerColor = SurfaceInset,
        title = { Text("HyperCar ${state.info.version}", color = TextPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val message = when {
                    state is InstallState.Failed -> stringResource(if (state.verification)
                        R.string.phone_update_invalid else R.string.phone_update_download_failed)
                    else -> stringResource(when {
                        installError -> R.string.phone_update_install_failed
                        !allowed -> R.string.phone_update_allow_install
                        else -> R.string.phone_update_ready
                    })
                }
                Text(message, color = TextSecondary)
            }
        },
        confirmButton = {
            when (state) {
                is InstallState.Downloading -> Unit
                is InstallState.Failed -> TextButton(onClick = { UpdateInstaller.download(context, state.info) }) {
                    Text(stringResource(R.string.phone_update_retry), color = ElectricCyan)
                }
                is InstallState.Ready -> TextButton(onClick = {
                    allowed = context.packageManager.canRequestPackageInstalls()
                    if (allowed) install()
                    else runCatching {
                        settings.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
                    }.onFailure { installError = true }
                }) {
                    Text(stringResource(if (allowed) R.string.phone_update_install else R.string.phone_open_settings), color = ElectricCyan)
                }
            }
        },
        dismissButton = {
            Row {
                if (state is InstallState.Failed) TextButton(onClick = {
                    UpdateInstaller.close(context)
                    openUpdateBrowser(context, state.info)
                }) { Text(stringResource(R.string.phone_update_browser), color = ElectricCyan) }
                TextButton(onClick = { UpdateInstaller.close(context) }) {
                    Text(stringResource(if (ready != null) R.string.phone_later else R.string.phone_cancel), color = TextSecondary)
                }
            }
        },
    )
}
