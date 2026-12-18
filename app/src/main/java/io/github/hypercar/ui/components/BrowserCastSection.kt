package io.github.hypercar.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.github.hypercar.R
import io.github.hypercar.ui.theme.AmberWarning
import io.github.hypercar.ui.theme.MintGreen
import io.github.hypercar.ui.theme.TextSecondary
import io.github.hypercar.webcast.BrowserCastController
import kotlinx.coroutines.delay

/**
 * 主界面「浏览器接收端」卡片：状态、地址、PIN 与启停按钮。
 *
 * 选中「浏览器接收端」档案时显示，并替代「等待上车 / 监听车机」卡（连接走内置 HTTP/WS 服务）。
 * 状态用 500ms 轮询而不是 Flow：控制器是普通 object，没有协程生命周期，轮询足够且不随重组重建。
 * 启停走 [BrowserCastController.startWithService] / [stopWithService]：端口占用等错误在这里展示，
 * 且只有服务监听成功后才拉起前台保活服务。
 *
 * @param startEnabled 启动前置条件是否满足（Shizuku 等）
 * @param blockReason 为什么不能启动（本地化文本；为空表示可启动）
 * @param selfDrawnSource 画面来源是否为自绘 UI；非自绘时提示「浏览器投屏固定投送自绘车机界面」
 */
@Composable
fun BrowserCastSection(
    startEnabled: Boolean = true,
    blockReason: String = "",
    selfDrawnSource: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var serving by remember { mutableStateOf(false) }
    var viewers by remember { mutableStateOf(0) }
    var sourceRunning by remember { mutableStateOf(false) }
    var urls by remember { mutableStateOf<List<String>>(emptyList()) }
    var mdnsUrl by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf("") }
    var errorText by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        while (true) {
            val nowServing = BrowserCastController.serving
            serving = nowServing
            viewers = BrowserCastController.viewers
            sourceRunning = BrowserCastController.sessionRunning
            if (nowServing) {
                // 只在运行时枚举网卡/读 PIN：闲置时不做无谓的主线程 I/O
                urls = BrowserCastController.accessUrls()
                mdnsUrl = BrowserCastController.mdnsUrl()
                pin = BrowserCastController.currentPin()
            } else {
                urls = emptyList()
                mdnsUrl = ""
                pin = ""
            }
            delay(500)
        }
    }

    GlassPanel(modifier = modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SectionLabel(stringResource(R.string.webcast_card_title))
            Spacer(modifier = Modifier.weight(1f))
            StatusDot(if (serving) MintGreen else TextSecondary)
            Text(
                text = if (serving) {
                    stringResource(R.string.webcast_card_status_running, viewers)
                } else {
                    stringResource(R.string.webcast_card_status_stopped)
                },
                style = MaterialTheme.typography.labelMedium,
                color = if (serving) MintGreen else TextSecondary,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = when {
                !serving -> stringResource(R.string.webcast_card_hint_start)
                viewers == 0 -> stringResource(R.string.webcast_card_hint_waiting)
                sourceRunning -> stringResource(R.string.webcast_card_hint_connected)
                else -> stringResource(R.string.webcast_card_hint_preparing)
            },
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary,
        )
        if (!selfDrawnSource) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.webcast_card_self_drawn_hint),
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary,
            )
        }
        if (serving && urls.isNotEmpty()) {
            Spacer(modifier = Modifier.height(10.dp))
            urls.forEach { url ->
                Text(
                    text = url,
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace,
                    color = MintGreen,
                    modifier = Modifier.padding(vertical = 2.dp),
                )
            }
            if (mdnsUrl.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.webcast_card_mdns_note, mdnsUrl),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = TextSecondary,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            if (pin.isNotEmpty()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 10.dp),
                ) {
                    Text(
                        text = stringResource(R.string.webcast_pin_label),
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextSecondary,
                        modifier = Modifier.padding(end = 12.dp),
                    )
                    Text(
                        text = pin,
                        style = MaterialTheme.typography.headlineSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MintGreen,
                    )
                }
            }
        }
        if (blockReason.isNotEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = blockReason,
                style = MaterialTheme.typography.bodySmall,
                color = AmberWarning,
            )
        }
        if (errorText.isNotEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = errorText,
                style = MaterialTheme.typography.bodySmall,
                color = AmberWarning,
            )
        }
        Spacer(modifier = Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (serving) {
                CapsuleButton(
                    text = stringResource(R.string.webcast_card_stop),
                    filled = false,
                    onClick = {
                        errorText = ""
                        runCatching { BrowserCastController.stopWithService(context) }
                            .onFailure { errorText = context.getString(R.string.webcast_error_start_failed) }
                    },
                )
            } else {
                CapsuleButton(
                    text = stringResource(R.string.webcast_card_start),
                    enabled = startEnabled,
                    onClick = {
                        errorText = ""
                        val error = runCatching { BrowserCastController.startWithService(context) }
                            .getOrElse { context.getString(R.string.webcast_error_start_failed) }
                        if (error != null) {
                            errorText = error
                        }
                    },
                )
            }
        }
    }
}
