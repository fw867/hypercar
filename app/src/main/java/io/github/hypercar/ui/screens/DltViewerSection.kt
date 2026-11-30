package io.github.hypercar.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.ui.components.CapsuleButton
import io.github.hypercar.ui.components.GlassPanel
import io.github.hypercar.ui.components.SectionLabel
import io.github.hypercar.ui.theme.TextSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun DltViewerSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val capture = HyperCarRepo.dltViewer
    val status by capture.status.collectAsStateWithLifecycle()
    var exporting by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) scope.launch {
            exporting = true
            try {
                result = withContext(Dispatchers.IO) {
                    runCatching {
                        val bytes = capture.export()
                        require(bytes.isNotEmpty()) { "暂无可导出的 DLT 记录" }
                        checkNotNull(context.contentResolver.openOutputStream(uri)) { "无法打开目标文件" }
                            .use { it.write(bytes) }
                        "已导出 ${bytes.size} 字节"
                    }.getOrElse { "导出失败 · ${it.message ?: it.javaClass.simpleName}" }
                }
            } finally {
                exporting = false
            }
        }
    }
    DisposableEffect(capture, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) capture.stop()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            capture.stop()
        }
    }

    SectionLabel("DLT Viewer")
    GlassPanel(contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Text("监听车机 DLT 组播")
                Switch(checked = status.active, enabled = !exporting, onCheckedChange = { enabled ->
                    result = null
                    if (enabled && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                        HyperCarRepo.startDltViewer(context)
                    } else {
                        capture.stop()
                    }
                })
            }
            Text(status.message)
            Text("UDP ${status.packets} 包 · DLT ${status.messages} 条" +
                " · 不支持或截断 ${status.unsupported} 包 · 超出容量 ${status.omitted} 条",
                color = TextSecondary, style = MaterialTheme.typography.bodySmall)
            Text("使用下方连接实验按钮打点。停止后可导出，开始新一轮会清空上轮记录。",
                color = TextSecondary, style = MaterialTheme.typography.bodySmall)
            if (status.markersOnly) Text("组播监听已结束，下方打点仍会加入本轮记录。",
                color = TextSecondary, style = MaterialTheme.typography.bodySmall)
            CapsuleButton("导出原始 .dlt", enabled = !status.active && !exporting && status.bytes > 0,
                onClick = { save.launch("hypercar-${System.currentTimeMillis()}.dlt") })
            result?.let { Text(it, color = TextSecondary, style = MaterialTheme.typography.bodySmall) }
        }
    }
}
