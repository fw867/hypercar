package io.github.hypercar.ui.screens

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
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.hypercar.core.LinkState
import io.github.hypercar.core.SessionSnapshot
import io.github.hypercar.perm.PermGroup
import io.github.hypercar.perm.PermissionSummary
import io.github.hypercar.settings.SettingsStore
import io.github.hypercar.settings.SettingsRevision
import io.github.hypercar.settings.VideoHardwareCapabilities
import io.github.hypercar.settings.VideoPerformance
import io.github.hypercar.settings.VideoCodecPolicy
import io.github.hypercar.settings.VideoEncodingPlan
import io.github.hypercar.settings.VideoReceiverTarget
import io.github.hypercar.session.PairingEvidence
import io.github.hypercar.ui.components.GlassPanel
import io.github.hypercar.ui.components.PermissionChecklistCard
import io.github.hypercar.ui.components.StatGrid
import io.github.hypercar.ui.components.StatusHeroCard
import io.github.hypercar.ui.components.ConnectionStageCard
import io.github.hypercar.ui.theme.TextPrimary
import io.github.hypercar.ui.theme.TextSecondary
import io.github.hypercar.ui.theme.AmberWarning
import io.github.hypercar.ui.theme.MintGreen
import kotlinx.coroutines.Dispatchers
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
    var pairingGuideExpanded by rememberSaveable { mutableStateOf(false) }
    val autoConnect = remember(io.github.hypercar.settings.SettingsRevision.value) {
        io.github.hypercar.settings.SettingsStore.autoConnect
    }
    val selection = io.github.hypercar.headunit.HeadUnitProfiles.selection()
    val profileId = (selection.profile ?: selection.lockedProfile)?.id.orEmpty()
    val startBlockReason = (listOfNotNull(selection.blockReason) + startup.manualIssues).joinToString("；")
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
            Text("首次使用 · 完成以下设置后才能连接", color = TextPrimary,
                style = MaterialTheme.typography.titleMedium)
            Checklist()
            CarSourceSection(startup = startup, onRefreshSetup = onRefreshSetup,
                connected = snapshot.link is io.github.hypercar.core.LinkState.Connected ||
                    snapshot.link is io.github.hypercar.core.LinkState.Negotiating)
            val ctx = androidx.compose.ui.platform.LocalContext.current
            if (!startup.bluetoothEnabled || !startup.wifiEnabled) {
                io.github.hypercar.ui.components.CapsuleButton("开启蓝牙 / Wi-Fi", onClick = {
                    ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS))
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
                        link = snapshot.link,
                        connectionAttemptId = snapshot.connectionAttemptId,
                        autoConnectEnabled = autoConnect,
                        onStartClick = onStart,
                        onMakeDiscoverable = onMakeDiscoverable,
                        onStopClick = onStop,
                        onToggleAutoConnect = onToggleAutoConnect,
                        autoConnectToggleEnabled = startup.automaticReady || autoConnect,
                        profileLabel = selection.label,
                        profileId = profileId,
                    )
                    StatGrid(
                        snapshot = snapshot,
                        onOpenShizuku = onOpenShizukuSettings,
                        degradedHint = degradedChipHint(snapshot),
                    )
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
                    FirstConnectGuideCard(startup.source, snapshot, pairingGuideExpanded) { pairingGuideExpanded = !pairingGuideExpanded }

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
                    link = snapshot.link,
                    connectionAttemptId = snapshot.connectionAttemptId,
                    autoConnectEnabled = autoConnect,
                    onStartClick = onStart,
                    onMakeDiscoverable = onMakeDiscoverable,
                    onStopClick = onStop,
                    onToggleAutoConnect = onToggleAutoConnect,
                    autoConnectToggleEnabled = startup.automaticReady || autoConnect,
                    profileLabel = selection.label,
                    profileId = profileId,
                )
                // 四枚状态芯片改成 2×2：原来单行横滑，Shizuku 在窄屏上被挤出屏幕
                StatGrid(
                    snapshot = snapshot,
                    onOpenShizuku = onOpenShizukuSettings,
                    degradedHint = degradedChipHint(snapshot),
                )
                if (startup.manualReady) Checklist()
                if (snapshot.link is io.github.hypercar.core.LinkState.Connected) {
                    ConnectionStageCard(snapshot.pipeline.takeIf { it.active }
                        ?: io.github.hypercar.core.PipelineDiagnostics())
                }
                FirstConnectGuideCard(startup.source, snapshot, pairingGuideExpanded) { pairingGuideExpanded = !pairingGuideExpanded }

                Spacer(modifier = Modifier.height(8.dp))
            }
        }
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
        val profileKey = profile?.let { PairingEvidence.canvasKey(it, peer) }
        val profileDisplay = PairingEvidence.cachedDisplay(profileKey, SettingsStore::carWithDisplay)
        val recentDisplay = profileDisplay ?: if (useRecent) {
            PairingEvidence.receiverKey(peer)?.let(SettingsStore::unambiguousReceiverDisplay)
        } else null
        recentDisplay?.takeIf { it.width >= 320 && it.height >= 240 }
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
                        runCatching { VideoHardwareCapabilities.estimatePerformance(receiver.source, plan, preferred) }.getOrNull()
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
    Text("手机推流能力  ${performance?.label ?: "待评估"}", color = color, style = MaterialTheme.typography.bodySmall)
    if (receiver != null) {
        val display = buildList {
            add("${receiver.width}×${receiver.height}")
            add(receiver.maxFps?.let { "最高 $it fps" } ?: "未声明帧率上限")
            if (receiver.hevcAllowed == true) add(if (liveTarget != null) "已协商 HEVC" else "曾协商 HEVC")
        }.joinToString(" · ")
        val receiverLabel = if (useRecent) "最近连接的车机" else "车机"
        Text("$receiverLabel $display", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
        val detail = when {
            sourceStatus?.unavailable == true -> "手机性能不足，无法推流"
            sourceStatus?.encoding != null -> "按本次编码档位与车机要求预估"
            sourceStatus != null -> "自绘画面未就绪"
            else -> "按手机编解码能力与车机要求预估"
        }
        Text(detail, color = TextSecondary, style = MaterialTheme.typography.bodySmall)
    }
}

/**
 * Shizuku 芯片上的降级模式提示（原首页下方那张大卡的内容）。
 *
 * 只留一句最要紧的：还差什么动作。null = 不需要提示（Shizuku 已启用）。
 */
private fun degradedChipHint(snapshot: SessionSnapshot): String? = when {
    snapshot.shizukuReady -> null
    io.github.hypercar.settings.SettingsStore.systemCarLifeMode -> "CarLife+ 投屏无需 Shizuku"
    io.github.hypercar.settings.SettingsStore.carWithMode -> "CarWith 无需 Shizuku"
    else -> "自绘 UI 必须安装、启动并授权"
}


@Composable
private fun FirstConnectGuideCard(source: String?, snapshot: SessionSnapshot, expanded: Boolean, onToggleGuide: () -> Unit) {
    val revision = SettingsRevision.value
    val headUnit = remember(revision) { io.github.hypercar.headunit.HeadUnitProfiles.selection().profile }
    val connected = snapshot.link is LinkState.Connected
    GlassPanel(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 14.dp),
    ) {
        // 车机档案：品牌/型号决定这套协议按谁的习惯跑，引导里必须点名，
        // 否则用户不知道自己选的对不对（设置里可改）。
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "评估与连接说明",
                style = MaterialTheme.typography.titleSmall,
                color = TextPrimary,
                modifier = Modifier.weight(1f),
            )
            if (headUnit != null) {
                Text(
                    text = "车机：${headUnit.label}",
                    style = MaterialTheme.typography.labelSmall,
                    color = io.github.hypercar.ui.theme.ElectricCyan,
                    textAlign = TextAlign.End,
                    modifier = Modifier.weight(1f).padding(start = 8.dp),
                )
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        key(revision) { PhoneVideoPerformance(source, snapshot, headUnit?.protocolProfileId) }
        if (connected) return@GlassPanel
        Spacer(modifier = Modifier.height(4.dp))
        TextButton(onClick = onToggleGuide, contentPadding = PaddingValues(end = 12.dp)) {
            Text(if (expanded) "收起连接步骤" else "查看首次连接步骤")
        }
        if (expanded) FirstConnectSteps(source, headUnit?.pairingHint)
    }
}

@Composable
private fun FirstConnectSteps(source: String?, pairingHint: String?) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val sourceTip = when (source) {
        "car_ui" -> "自绘界面需要在手机上启动 Shizuku，再回 HyperCar 授权。"
        "carwith" -> "CarWith 需要支持并已启用系统 CarWith 的小米手机。" +
            "请在手机「设置 → 更多连接 → CarWith → CarLife 连接」中下载并安装 CarLife+ 插件，再开始配对。"
        "system_carlife" -> "CarLife+ 需要手机自带支持无线连接的 CarLife+ 车联功能。"
        else -> "根据手机支持情况选择自绘界面、CarWith（需小米手机）或 CarLife+，并完成首页提示的设置。"
    }
    val carLifeTip = if (source == "system_carlife") {
        "另外，在手机自带车联中打开 CarLife+ 无线连接，点开始连接并保持等待。"
    } else ""
    // Older downloaded profiles can still contain the obsolete manual CarPlay selection prompt.
    val vehicleTip = pairingHint?.takeUnless { it.isBlank() || "选成 CarPlay 手机" in it }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        PairingGuideStep(
            "① 准备手机和车机",
            "打开手机蓝牙和 Wi-Fi，按首页提示授予必需权限。在「设置 → 我的车机 → 车机档案」核对车型或车机系统。$sourceTip",
        )
        PairingGuideStep(
            "② 删除以前的配对记录",
            "如果这部手机以前和这台车配对过，请先在手机蓝牙设置中取消配对这台车，再在车机「移动设备」列表里删除这部手机。第一次配对可跳过这一步。",
        )
        PairingGuideStep(
            "③ 发起连接并确认配对",
            "开始配对前，先在 HyperCar 首页点「启动连接」，或确认「上车自动连接」已开启，让 App 等待车机连接。\n\n" +
                vehicleTip?.let { "当前车机：$it\n\n" }.orEmpty() +
                "在车机的「连接新设备」列表中选择手机名称。首次配对时，车机会自动检查手机是否支持 Apple CarPlay。按两边的提示确认配对，手机如果弹出加入车机 Wi-Fi 的请求，请允许。$carLifeTip" +
                "\n\n车机找不到手机时，如果首页显示「允许蓝牙可发现 30 秒」，点一下并确认系统提示，再从车机搜索。" +
                "如果仍找不到，打开手机「设置 → 蓝牙」并停留在该页面，让手机可被发现，再从车机重新搜索。",
        )
        PairingGuideStep(
            "④ 确认画面和声音",
            "看到「已连接」后，确认车机有投屏画面，试一下触摸和声音。\n\n" +
                "下次上车时，请在解锁车辆前确认「上车自动连接」已开启，或先在首页手动点「启动连接」。自动连接需要在「权限与后台」允许悬浮窗。",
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
            Text("查看车机档案说明")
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




