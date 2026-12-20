package io.github.hypercar.ui.screens

import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.hypercar.ui.components.LocalFloatingNavBarClearance
import io.github.hypercar.R
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.hypercar.core.localizedStatus
import io.github.hypercar.settings.SettingsStore
import io.github.hypercar.ui.components.CapsuleButton
import io.github.hypercar.ui.components.GlassPanel
import io.github.hypercar.ui.components.InfoRow
import io.github.hypercar.ui.components.SectionLabel
import io.github.hypercar.ui.theme.CoralError
import io.github.hypercar.ui.theme.MintGreen
import io.github.hypercar.ui.theme.TextPrimary
import io.github.hypercar.ui.theme.TextSecondary
import io.github.hypercar.update.UpdateCenter
import io.github.hypercar.update.UpdateUiState
import io.github.hypercar.update.UpdateInstaller
import io.github.hypercar.update.InstallState
import io.github.hypercar.update.UpdateDownloadService
import io.github.hypercar.ui.openUpdateBrowser

internal const val SUPPORT_EMAIL = "fw867@dotmail.com"

/**
 * 「关于」页（独立 Tab，位于诊断之后）：版本信息、作者、仓库、以及更新检查。
 *
 * 更新检查逻辑在 [UpdateCenter]，这里只负责呈现：空闲 / 检查中 / 已最新 / 有新版本 / 失败。
 * 启动时的自动检查与弹窗仍在 MainActivity（与页面无关）。
 */
@Composable
fun AboutScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val state by UpdateCenter.state.collectAsStateWithLifecycle()
    val checking = state is UpdateUiState.Checking
    var versionTaps by remember { mutableIntStateOf(0) }
    var lastVersionTap by remember { mutableLongStateOf(0L) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // ---- 品牌头 ----
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(72.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(colorResource(R.color.ic_launcher_background)),
            ) {
                // The launcher foreground includes adaptive-icon safe-area padding.
                // Enlarge only the artwork inside the badge, keeping its outer bounds clipped.
                Image(
                    painter = painterResource(R.drawable.ic_launcher_glyph),
                    contentDescription = stringResource(R.string.phone_hypercar_logo),
                    modifier = Modifier.fillMaxSize().scale(1.55f),
                )
            }
            Spacer(modifier = Modifier.width(14.dp))
            Column {
                Text(
                    text = "HyperCar",
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontFamily = FontFamily.Monospace,
                    ),
                    color = TextPrimary,
                )
                Text(
                    text = stringResource(R.string.phone_about_summary),
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                )
            }
        }

        // ---- 版本 ----
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionLabel(text = stringResource(R.string.phone_version))
            GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                InfoRow(label = stringResource(R.string.phone_installed_version_label), value = UpdateCenter.currentVersion)
                InfoRow(label = "versionCode", value = UpdateCenter.currentBuild.toString(), emphasizeClick = false) {
                    if (!SettingsStore.developerMenuVisible) {
                        val now = SystemClock.uptimeMillis()
                        if (now - lastVersionTap > 2_000L) versionTaps = 0
                        lastVersionTap = now
                        if (++versionTaps == 10) {
                            versionTaps = 0
                            SettingsStore.showDeveloperMenu()
                            Toast.makeText(context, R.string.phone_developer_mode_enabled, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                InfoRow(label = stringResource(R.string.phone_core), value = "Rust · arm64-v8a")
            }
        }

        // ---- 关于 ----
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionLabel(text = stringResource(R.string.phone_about))
            GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                InfoRow(label = stringResource(R.string.phone_author), value = "fw867")
                InfoRow(label = stringResource(R.string.phone_email), value = SUPPORT_EMAIL) {
                    try {
                        context.startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$SUPPORT_EMAIL")))
                    } catch (_: android.content.ActivityNotFoundException) {
                        context.getSystemService(ClipboardManager::class.java)
                            .setPrimaryClip(ClipData.newPlainText("Email", SUPPORT_EMAIL))
                        Toast.makeText(context, R.string.phone_email_copied, Toast.LENGTH_SHORT).show()
                    }
                }
                InfoRow(
                    label = stringResource(R.string.phone_source_repository),
                    value = "github.com/fw867/hypercar",
                    onClick = { openUrl(context, "https://github.com/fw867/hypercar") },
                )
                InfoRow(label = stringResource(R.string.phone_update_source), value = "GitHub Releases")
            }
        }

        // ---- 更新 ----
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionLabel(text = stringResource(R.string.phone_updates))
            GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp)) {
                val install by UpdateInstaller.state.collectAsStateWithLifecycle()
                val downloading = install as? InstallState.Downloading
                if (downloading != null) {
                    Text(stringResource(if (downloading.waiting) R.string.phone_update_waiting
                        else R.string.phone_update_progress, downloading.percent), color = TextSecondary)
                    CapsuleButton(text = stringResource(R.string.phone_cancel),
                        onClick = { UpdateDownloadService.cancel(context, downloading) }, filled = false)
                } else when (val s = state) {
                    is UpdateUiState.Available -> {
                        Text(
                            text = stringResource(R.string.phone_update_available_versions, s.info.version, UpdateCenter.currentVersion),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MintGreen,
                        )
                        if (s.info.notes.isNotBlank()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = s.info.notes.take(400),
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary,
                                maxLines = 6,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        CapsuleButton(
                            text = if (s.info.apkUrl != null) stringResource(R.string.phone_download_update) else stringResource(R.string.phone_open_release_page),
                            onClick = {
                                if (s.info.apkUrl != null) UpdateInstaller.download(context, s.info)
                                else openUrl(context, s.info.pageUrl)
                            },
                            modifier = Modifier.fillMaxWidth(),
                            filled = true,
                            containerColor = MintGreen,
                        )
                        if (s.info.apkUrl != null) {
                            Spacer(modifier = Modifier.height(8.dp))
                            CapsuleButton(text = stringResource(R.string.phone_update_browser),
                                onClick = { openUpdateBrowser(context, s.info) },
                                modifier = Modifier.fillMaxWidth(), filled = false)
                        }
                    }

                    is UpdateUiState.UpToDate -> Text(
                        text = stringResource(R.string.phone_up_to_date, s.latest),
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary,
                    )

                    is UpdateUiState.Failed -> Text(
                        text = stringResource(R.string.phone_update_check_failed, s.message.localizedStatus()),
                        style = MaterialTheme.typography.bodySmall,
                        color = CoralError,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )

                    UpdateUiState.Checking -> Text(
                        text = stringResource(R.string.phone_checking_for_updates),
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary,
                    )

                    UpdateUiState.Idle -> Text(
                        text = stringResource(R.string.phone_update_source_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))
                CapsuleButton(
                    text = if (checking) stringResource(R.string.phone_checking) else stringResource(R.string.phone_check_for_updates),
                    onClick = { UpdateCenter.check(context) },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !checking,
                    filled = false,
                )
            }
        }
        Spacer(modifier = Modifier.height(8.dp + LocalFloatingNavBarClearance.current))
    }
}

private fun openUrl(context: android.content.Context, url: String) {
    runCatching {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}
