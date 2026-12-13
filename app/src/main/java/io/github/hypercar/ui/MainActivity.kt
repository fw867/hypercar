@file:Suppress("DEPRECATION")   // 平台 API / 旧图标名已废弃但当前无替代，统一在此抑制
package io.github.hypercar.ui

import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.hypercar.R
import io.github.hypercar.bluetooth.ReconnectDiscoverability
import io.github.hypercar.bluetooth.SystemDiscoverabilityPrompt
import io.github.hypercar.bluetooth.SystemDiscoverabilityRequest
import io.github.hypercar.core.LinkState
import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.headunit.displayText
import io.github.hypercar.core.SessionSnapshot
import io.github.hypercar.perm.AppPermissions
import io.github.hypercar.perm.PermGroup
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.session.StartupRequirements
import io.github.hypercar.settings.SettingsRevision
import io.github.hypercar.settings.SettingsStore
import io.github.hypercar.settings.ProjectionTarget
import io.github.hypercar.yadea.YadeaProjectionService
import java.lang.ref.WeakReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.hypercar.ui.screens.AboutScreen
import io.github.hypercar.ui.screens.DiagnosticsScreen
import io.github.hypercar.ui.screens.HomeScreen
import io.github.hypercar.ui.screens.SettingsScreen
import io.github.hypercar.ui.theme.AmberWarning
import io.github.hypercar.ui.theme.CoralError
import io.github.hypercar.ui.theme.DeepSpace
import io.github.hypercar.ui.theme.ElectricCyan
import io.github.hypercar.ui.theme.HyperCarBackground
import io.github.hypercar.ui.theme.HyperCarTheme
import io.github.hypercar.ui.theme.MintGreen
import io.github.hypercar.ui.components.GlassLighting
import io.github.hypercar.ui.components.LiquidGlassNavBar
import io.github.hypercar.ui.components.LiquidGlassNavItem
import io.github.hypercar.ui.components.LocalFloatingNavBarClearance
import io.github.hypercar.ui.theme.SurfaceInset
import io.github.hypercar.update.UpdateCenter
import io.github.hypercar.update.UpdateUiState
import io.github.hypercar.ui.theme.TextPrimary
import kotlinx.coroutines.delay
import io.github.hypercar.ui.theme.TextSecondary

/** 单 Activity：底部三 Tab（主页 / 设置 / 诊断），state-based 切换，无需 navigation-compose。 */
class MainActivity : ComponentActivity() {
    internal companion object {
        const val ACTION_SHOW_PROJECTION = "io.github.hypercar.SHOW_PROJECTION"
    }

    private val projectionHomeRequest = mutableIntStateOf(0)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == ACTION_SHOW_PROJECTION) projectionHomeRequest.intValue++
    }

    private enum class DiscoverabilityPhase { PERMISSION, READY, DIALOG }
    private class DiscoverabilityRequest(val stillWaiting: () -> Boolean, val state: SystemDiscoverabilityRequest) {
        var phase = DiscoverabilityPhase.PERMISSION
    }

    private var pendingDiscoverability: DiscoverabilityRequest? = null
    private val discoverabilityLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        pendingDiscoverability?.takeIf { it.phase == DiscoverabilityPhase.DIALOG }
            ?.let { finishDiscoverability(it, result.resultCode.coerceAtLeast(0)) }
    }
    private val advertisePermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val request = pendingDiscoverability?.takeIf { it.phase == DiscoverabilityPhase.PERMISSION }
            ?: return@registerForActivityResult
        if (!granted) finishDiscoverability(request, 0)
        else {
            request.phase = DiscoverabilityPhase.READY
            launchDiscoverabilityWhenResumed(request)
        }
    }

    private fun launchDiscoverabilityWhenResumed(request: DiscoverabilityRequest) {
        lifecycleScope.launch {
            lifecycle.withResumed {
                if (pendingDiscoverability === request && request.phase == DiscoverabilityPhase.READY) {
                    launchDiscoverability(request)
                }
            }
        }
    }

    private fun finishDiscoverability(request: DiscoverabilityRequest, seconds: Int?) {
        if (pendingDiscoverability !== request) return
        pendingDiscoverability = null
        request.state.finish(seconds)
    }

    private fun launchDiscoverability(request: DiscoverabilityRequest) {
        if (!request.stillWaiting() || isFinishing) {
            finishDiscoverability(request, null)
            return
        }
        request.phase = DiscoverabilityPhase.DIALOG
        runCatching {
            discoverabilityLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, request.state.durationSeconds))
            request.state.notePromptLaunched()
        }.onFailure {
            HyperCarRepo.log("BT-DISCOVERY: 系统可发现确认无法启动：${it.javaClass.simpleName}")
            finishDiscoverability(request, null)
        }
    }

    private suspend fun requestDiscoverability(stillWaiting: () -> Boolean, state: SystemDiscoverabilityRequest) =
        withContext(Dispatchers.Main.immediate) {
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || isFinishing ||
                pendingDiscoverability != null || !stillWaiting() || !state.takeOwnership()) return@withContext
            val request = DiscoverabilityRequest(stillWaiting, state)
            pendingDiscoverability = request
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED) {
                launchDiscoverability(request)
            } else {
                runCatching {
                    advertisePermissionLauncher.launch(Manifest.permission.BLUETOOTH_ADVERTISE)
                    request.state.notePromptLaunched()
                }
                    .onFailure { finishDiscoverability(request, null) }
            }
        }

    @Suppress("DEPRECATION")
    override fun onRetainCustomNonConfigurationInstance(): Any? = pendingDiscoverability

    override fun onDestroy() {
        if (!isChangingConfigurations) pendingDiscoverability?.let { finishDiscoverability(it, null) }
        pendingDiscoverability = null
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action == ACTION_SHOW_PROJECTION && savedInstanceState == null) projectionHomeRequest.intValue++
        // ActivityResultRegistry restores the in-flight result with these same launchers.
        pendingDiscoverability = lastCustomNonConfigurationInstance as? DiscoverabilityRequest
        pendingDiscoverability?.takeIf { it.phase == DiscoverabilityPhase.READY }?.let(::launchDiscoverabilityWhenResumed)
        // 沉浸式：edge-to-edge + 透明状态栏，深空背景直铺到系统栏后面
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        val host = WeakReference(this)
        val systemPrompt: SystemDiscoverabilityPrompt = { stillWaiting, request ->
            host.get()?.requestDiscoverability(stillWaiting, request)
        }
        setContent {
            val themeMode = remember(SettingsRevision.value) { SettingsStore.appThemeMode }
            HyperCarTheme(mode = themeMode) {
                val dark = io.github.hypercar.ui.theme.LocalAppPalette.current.dark
                SideEffect {
                    window.statusBarColor = android.graphics.Color.TRANSPARENT
                    window.navigationBarColor = android.graphics.Color.TRANSPARENT
                    WindowInsetsControllerCompat(window, window.decorView).apply {
                        isAppearanceLightStatusBars = !dark
                        isAppearanceLightNavigationBars = !dark
                    }
                }
                MainContent(
                    projectionHomeRequest = projectionHomeRequest.intValue,
                    onStart = { HyperCarRepo.connect(applicationContext, systemPrompt) },
                    systemPrompt = systemPrompt,
                )
            }
        }
    }
}

private enum class AppTab(@androidx.annotation.StringRes val title: Int, val icon: ImageVector) {
    Home(R.string.phone_home, Icons.Rounded.Home),
    Settings(R.string.phone_settings, Icons.Rounded.Settings),
    Diagnostics(R.string.phone_diagnostics, Icons.Rounded.BugReport),
    About(R.string.phone_about, Icons.Rounded.Info),
}

@Composable
private fun MainContent(projectionHomeRequest: Int, onStart: () -> Unit, systemPrompt: SystemDiscoverabilityPrompt) {
    val context = LocalContext.current
    LocalConfiguration.current // The activity handles locale changes without recreation.
    val session by HyperCarRepo.snapshots.collectAsStateWithLifecycle()
    val connected = session.link as? LinkState.Connected
    val profileId = connected?.fallbackProfileId
    val nameProfile = remember(profileId, SettingsRevision.value) {
        if (profileId == null) null else HeadUnitProfiles.selection().let {
            (it.profile ?: it.lockedProfile)?.takeIf { profile -> profile.id == profileId }
        }
    }
    val snapshot = if (connected != null && nameProfile != null) {
        session.copy(link = connected.copy(carName = nameProfile.displayText(context).label))
    } else session
    val discoveryOffer by ReconnectDiscoverability.bmwInvitationOffer.collectAsStateWithLifecycle()
    val dashboardState by YadeaProjectionService.sessionState.collectAsStateWithLifecycle()
    val yadea = when (val link = dashboardState.link) {
        is LinkState.Connected -> dashboardState.copy(link = link.copy(carName = stringResource(R.string.status_yadea)))
        else -> dashboardState
    }
    val target = remember(SettingsRevision.value) { SettingsStore.projectionTarget }
    val showingYadea = target == ProjectionTarget.Yadea || yadea.active
    val currentLink = if (showingYadea) yadea.link else snapshot.link
    val projectionBusy = currentLink is LinkState.Connected || currentLink is LinkState.Negotiating ||
        currentLink is LinkState.Stopping
    val visibleConnectionAttempt = snapshot.connectionAttemptId
    var tabIndex by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(projectionHomeRequest) {
        if (projectionHomeRequest > 0) tabIndex = AppTab.Home.ordinal
    }
    val tabs = AppTab.entries
    val current = tabs[tabIndex.coerceIn(tabs.indices)]

    // 权限快照：permVersion 变更即重算（申请结果回来后、或从系统设置返回时）
    var permVersion by remember { mutableIntStateOf(0) }
    var resumedOnce by remember { mutableStateOf(false) }
    val permissions = remember(permVersion) { AppPermissions.summary(context) }
    val locationServiceOn = remember(permVersion) { AppPermissions.isLocationServiceOn(context) }

    // 从系统设置页返回（用户手动开权限/自启动/电池）后刷新清单
    val lifecycleOwner = LocalLifecycleOwner.current
    var startup by remember { mutableStateOf(StartupRequirements.read(context)) }
    val shizukuState by io.github.hypercar.shizuku.ShizukuTools.status.collectAsStateWithLifecycle()
    LaunchedEffect(lifecycleOwner, permVersion, SettingsRevision.value, shizukuState) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                startup = withContext(Dispatchers.IO) { StartupRequirements.read(context) }
                delay(1_000)
            }
        }
    }
    LaunchedEffect(startup) {
        HyperCarRepo.refreshSystemState()
    }
    LaunchedEffect(startup.automaticReady) {
        if (SettingsStore.autoConnect) {
            HyperCarRepo.startAutomaticListening(context)
        }
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                io.github.hypercar.shizuku.ShizukuTools.refresh(context)
                permVersion++
                resumedOnce = true
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        permVersion++
        // 降级模式的连接预检也依赖这些权限，结果回来后刷新 Repo 快照
        HyperCarRepo.onDegradedPermissionResult()
    }

    // 首启自动申请一次权限：HyperOS 对侧载应用默认拒绝通知等，
    // 不主动申请用户根本不知道要授权。必须等 Activity 真正 RESUMED 再弹，
    // 否则系统会直接丢弃请求。
    LaunchedEffect(resumedOnce) {
        if (!resumedOnce || AppPermissions.wasPrompted(context)) return@LaunchedEffect
        AppPermissions.markPrompted(context)
        val all = AppPermissions.missingForPermissionSetup(context,
            !showingYadea && SettingsStore.carSourceSelected && SettingsStore.carSource == "car_ui")
        if (all.isEmpty()) return@LaunchedEffect
        delay(300)
        permissionLauncher.launch(all)
    }

    fun requestGroup(group: PermGroup) {
        val perms = AppPermissions.perms(group)
        if (perms.isNotEmpty()) permissionLauncher.launch(perms)
    }

    // ---- 自动更新：启动时按 6 小时节流检查一次；有新版弹一次（可"稍后"）----
    val updateState by UpdateCenter.state.collectAsStateWithLifecycle()
    var updateDialogClosed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (UpdateCenter.shouldAutoCheck(context)) UpdateCenter.check(context)
    }
    val newRelease = (updateState as? UpdateUiState.Available)?.info
    if (newRelease != null && !updateDialogClosed &&
        !UpdateCenter.isDismissed(context, newRelease.tag)
    ) {
        AlertDialog(
            onDismissRequest = { updateDialogClosed = true },
            containerColor = SurfaceInset,
            title = {
                Text(
                    text = stringResource(R.string.phone_new_version_available, newRelease.version),
                    color = TextPrimary,
                )
            },
            text = {
                Text(
                    text = buildString {
                        append(stringResource(R.string.phone_installed_version, UpdateCenter.currentVersion))
                        if (newRelease.notes.isNotBlank()) {
                            append("\n\n")
                            append(newRelease.notes.take(600))
                        }
                    },
                    color = TextSecondary,
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    updateDialogClosed = true
                    val url = newRelease.apkUrl ?: newRelease.pageUrl
                    runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse(url))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                }) { Text(stringResource(R.string.phone_download), color = ElectricCyan) }
            },
            dismissButton = {
                TextButton(onClick = {
                    updateDialogClosed = true
                    UpdateCenter.dismiss(context, newRelease.tag)
                }) { Text(stringResource(R.string.phone_later), color = TextSecondary) }
            },
        )
    }

    val navItems = tabs.map { tab ->
        LiquidGlassNavItem(label = stringResource(tab.title), icon = tab.icon)
    }
    val backdropLayer = rememberGraphicsLayer()
    var backdropOriginInRoot by remember { mutableStateOf(Offset.Zero) }
    val navBarClearance = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 76.dp

    Box(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .onGloballyPositioned { coords -> backdropOriginInRoot = coords.positionInRoot() }
                .drawWithContent {
                    backdropLayer.record { this@drawWithContent.drawContent() }
                    drawLayer(backdropLayer)
                },
        ) {
            HyperCarBackground()
            GlassLighting {
                CompositionLocalProvider(LocalFloatingNavBarClearance provides navBarClearance) {
                    Scaffold(
                        containerColor = Color.Transparent,
                        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal),
                        topBar = { StatusStrip(link = currentLink) },
                    ) { innerPadding ->
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(innerPadding),
                        ) {
                            Crossfade(
                                targetState = current,
                                animationSpec = tween(300),
                                label = "tab-crossfade",
                            ) { tab ->
                                when (tab) {
                                    AppTab.Home -> if (showingYadea) {
                                        io.github.hypercar.ui.screens.YadeaHomeScreen(startup, yadea)
                                    } else HomeScreen(
                                        startup = startup,
                                        onRefreshSetup = { permVersion++ },
                                        snapshot = snapshot,
                                        onStart = onStart,
                                        onMakeDiscoverable = discoveryOffer?.takeIf { it.attempt == visibleConnectionAttempt }
                                            ?.let { offer -> { offer.choose(systemPrompt) } },
                                        onStop = { HyperCarRepo.disconnect(visibleConnectionAttempt) },
                                        onToggleAutoConnect = { HyperCarRepo.setAutoConnect(context, it) },
                                        onRequestDegradedPermission = {
                                            permissionLauncher.launch(HyperCarRepo.degradedPermissionsToRequest())
                                        },
                                        permissions = permissions,
                                        locationServiceOn = locationServiceOn,
                                        onRequestPermission = { requestGroup(it) },
                                        onRequestAllPermissions = {
                                            val all = AppPermissions.missingForPermissionSetup(context, startup.source == "car_ui")
                                            if (all.isNotEmpty()) permissionLauncher.launch(all)
                                        },
                                        onOpenOverlay = { AppPermissions.openOverlaySettings(context) },
                                        onBatteryOptimization = {
                                            AppPermissions.requestIgnoreBatteryOptimizations(context)
                                        },
                                        onAutostart = {
                                            if (!AppPermissions.openAutostartSettings(context)) {
                                                AppPermissions.openAppDetails(context)
                                            }
                                        },
                                        onOpenShizukuSettings = { tabIndex = AppTab.Settings.ordinal },
                                    )

                                    AppTab.Settings -> SettingsScreen(
                                        startup = startup,
                                        onRefreshSetup = { permVersion++ },
                                        linkConnected = projectionBusy,
                                    )

                                    AppTab.Diagnostics -> DiagnosticsScreen(
                                        logs = snapshot.recentLogs,
                                        lastLogId = snapshot.lastLogId,
                                        recording = snapshot.logRecording,
                                        lastExportPath = snapshot.lastExportPath,
                                        onToggleRecording = { HyperCarRepo.setLogRecording(it) },
                                        onClearLogs = { HyperCarRepo.clearLogs() },
                                        onExport = { HyperCarRepo.exportLogs() },
                                    )

                                    AppTab.About -> AboutScreen()
                                }
                            }
                        }
                    }
                }
            }
        }
        LiquidGlassNavBar(
            items = navItems,
            selectedIndex = tabIndex,
            onSelect = { tabIndex = it },
            backdropLayer = backdropLayer,
            backdropOriginInRoot = backdropOriginInRoot,
            projectionBusy = projectionBusy,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

/**
 * 顶部窄条：连接态色点 + HyperCar 字标 + 车名缩写。
 */
@Composable
private fun StatusStrip(link: LinkState, modifier: Modifier = Modifier) {
    val dotColor = when (link) {
        is LinkState.Connected -> MintGreen
        is LinkState.Negotiating -> ElectricCyan
        is LinkState.Failed -> CoralError
        is LinkState.Stopping -> AmberWarning
        is LinkState.Idle -> TextSecondary
    }
    val carAbbreviation = (link as? LinkState.Connected)?.carName
        ?.uppercase()
        ?.take(4)
        ?: when (link) {
            is LinkState.Negotiating -> stringResource(R.string.phone_negotiating)
            is LinkState.Failed -> stringResource(R.string.phone_connection_failed)
            is LinkState.Stopping -> stringResource(R.string.phone_disconnecting_status)
            else -> stringResource(R.string.phone_standby)
        }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(DeepSpace.copy(alpha = 0.24f))
            .windowInsetsPadding(WindowInsets.statusBars)
            .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .background(dotColor, CircleShape),
        )
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = "HyperCar",
            style = MaterialTheme.typography.titleSmall.copy(
                letterSpacing = 2.sp,
                fontFamily = FontFamily.Monospace,
            ),
            color = TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(2f),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = carAbbreviation,
            style = MaterialTheme.typography.labelSmall,
            color = TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f),
        )
    }
}


