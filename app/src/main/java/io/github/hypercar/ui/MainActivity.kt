@file:Suppress("DEPRECATION")   // 平台 API / 旧图标名已废弃但当前无替代，统一在此抑制
package io.github.hypercar.ui

import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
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
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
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
import io.github.hypercar.session.SilentLaunchAction
import io.github.hypercar.session.SilentLaunchPolicy
import io.github.hypercar.session.StartupRequirements
import io.github.hypercar.settings.SettingsRevision
import io.github.hypercar.settings.SettingsStore
import io.github.hypercar.settings.ProjectionTarget
import io.github.hypercar.yadea.YadeaProjectionService
import java.lang.ref.WeakReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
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
import io.github.hypercar.ui.theme.TextPrimary
import kotlinx.coroutines.delay
import io.github.hypercar.ui.theme.TextSecondary

/** 单 Activity：底部三 Tab（主页 / 设置 / 诊断），state-based 切换，无需 navigation-compose。 */
class MainActivity : ComponentActivity() {
    internal companion object {
        const val ACTION_SHOW_PROJECTION = "io.github.hypercar.SHOW_PROJECTION"

        private val resumedCount = java.util.concurrent.atomic.AtomicInteger(0)
        private var startedCount = 0

        /** True while a MainActivity instance is resumed (foreground). */
        val isResumed: Boolean get() = resumedCount.get() > 0
    }

    // Track the phone window independently of the projected CarHomeActivity. A permission
    // dialog or a multi-window focus change can pause an activity that is still visible.
    override fun onStart() {
        super.onStart()
        if (++startedCount == 1) HyperCarRepo.onPhoneUiVisibility(true)
    }

    override fun onStop() {
        if (--startedCount == 0 && !isChangingConfigurations) HyperCarRepo.onPhoneUiVisibility(false)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        resumedCount.incrementAndGet()
    }

    override fun onPause() {
        resumedCount.updateAndGet { (it - 1).coerceAtLeast(0) }
        super.onPause()
    }

    private val projectionHomeRequest = mutableIntStateOf(0)
    private var launchConnectPending by mutableStateOf(false)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (SilentLaunchPolicy.shouldArmOnNewIntent(intent.action, SettingsStore.silentLaunch)) {
            launchConnectPending = true
        }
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
        if (!SilentLaunchPolicy.allowsSystemDiscoverabilityPrompt(SettingsStore.silentLaunch) ||
            !request.stillWaiting() || isFinishing
        ) {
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
        launchConnectPending = SilentLaunchPolicy.shouldArmOnCreate(
            hasSavedInstanceState = savedInstanceState != null,
            intentAction = intent.action,
            silentLaunchEnabled = SettingsStore.silentLaunch,
        )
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
            if (SilentLaunchPolicy.allowsSystemDiscoverabilityPrompt(SettingsStore.silentLaunch)) {
                host.get()?.requestDiscoverability(stillWaiting, request)
            }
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
                    launchConnectPending = launchConnectPending,
                    consumeLaunchConnect = { launchConnectPending = false },
                    onToggleSilentLaunch = { enabled ->
                        SettingsStore.silentLaunch = enabled
                        launchConnectPending = enabled
                    },
                    projectionHomeRequest = projectionHomeRequest.intValue,
                    onStart = {
                        launchConnectPending = false
                        val prompt = systemPrompt.takeIf {
                            SilentLaunchPolicy.allowsSystemDiscoverabilityPrompt(SettingsStore.silentLaunch)
                        }
                        HyperCarRepo.connect(applicationContext, prompt)
                    },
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
private fun <T> collectSessionSlice(select: (SessionSnapshot) -> T): androidx.compose.runtime.State<T> {
    // Seed once on entry. Filter frequent pipeline and log updates before they
    // reach Compose, and resume from the current snapshot with the lifecycle.
    val snapshots = HyperCarRepo.snapshots
    val initial = remember(select) { select(snapshots.value) }
    val changes = remember(select) { snapshots.map { select(it) }.distinctUntilChanged() }
    return changes.collectAsStateWithLifecycle(initialValue = initial)
}

@Composable
private fun MainContent(
    launchConnectPending: Boolean,
    consumeLaunchConnect: () -> Unit,
    onToggleSilentLaunch: (Boolean) -> Unit,
    projectionHomeRequest: Int,
    onStart: () -> Unit,
    systemPrompt: SystemDiscoverabilityPrompt,
) {
    val context = LocalContext.current
    LocalConfiguration.current // The activity handles locale changes without recreation.
    val rawCarLink by collectSessionSlice { it.link }
    val connected = rawCarLink as? LinkState.Connected
    val profileId = connected?.fallbackProfileId
    val nameProfile = remember(profileId, SettingsRevision.value) {
        if (profileId == null) null else HeadUnitProfiles.selection().let {
            (it.profile ?: it.lockedProfile)?.takeIf { profile -> profile.id == profileId }
        }
    }
    val carLink = if (connected != null && nameProfile != null) {
        connected.copy(carName = nameProfile.displayText(context).label)
    } else rawCarLink
    val dashboardState by YadeaProjectionService.sessionState.collectAsStateWithLifecycle()
    val yadea = when (val link = dashboardState.link) {
        is LinkState.Connected -> dashboardState.copy(link = link.copy(carName = stringResource(R.string.status_yadea)))
        else -> dashboardState
    }
    val target = remember(SettingsRevision.value) { SettingsStore.projectionTarget }
    val showingYadea = target == ProjectionTarget.Yadea || yadea.active
    val browser by io.github.hypercar.webcast.BrowserProjectionService.state.collectAsStateWithLifecycle()
    val showingBrowser = target == ProjectionTarget.Browser || browser.run != null
    val currentLink = when {
        showingBrowser -> browser.link
        showingYadea -> yadea.link
        else -> carLink
    }
    val projectionBusy = currentLink is LinkState.Connected || currentLink is LinkState.Negotiating ||
        currentLink is LinkState.Stopping
    var tabIndex by rememberSaveable { mutableIntStateOf(0) }
    val tabStateHolder = rememberSaveableStateHolder()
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
    LaunchedEffect(shizukuState) {
        if (!startup.manualReady) {
            val next = withContext(Dispatchers.IO) { StartupRequirements.read(context) }
            if (next != startup) startup = next
        }
    }
    LaunchedEffect(lifecycleOwner, permVersion, SettingsRevision.value, shizukuState) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                val next = withContext(Dispatchers.IO) { StartupRequirements.read(context) }
                if (next != startup) startup = next
                delay(if (next.manualReady) 5_000L else 2_000L)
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

    var initialPermissionsDone by remember { mutableStateOf(AppPermissions.wasPrompted(context)) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        initialPermissionsDone = true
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
            !showingBrowser && !showingYadea && SettingsStore.carSourceSelected && SettingsStore.carSource == "car_ui")
        if (all.isEmpty()) {
            initialPermissionsDone = true
            return@LaunchedEffect
        }
        delay(300)
        permissionLauncher.launch(all)
    }

    // 仅消费一次桌面或自动指令启动请求，支持息屏锁屏下后台建链，避免权限返回或手动断开后误重连。
    LaunchedEffect(
        launchConnectPending, initialPermissionsDone,
        showingBrowser, showingYadea, projectionBusy, current, startup.manualReady,
    ) {
        when (
            SilentLaunchPolicy.evaluate(
                pending = launchConnectPending,
                initialPermissionsDone = initialPermissionsDone,
                showingBrowser = showingBrowser,
                showingYadea = showingYadea,
                projectionBusy = projectionBusy,
                onHomeTab = current == AppTab.Home,
                manualReady = startup.manualReady,
                hasSelectedProfile = HeadUnitProfiles.selection().profile != null,
            )
        ) {
            SilentLaunchAction.WAIT -> Unit
            SilentLaunchAction.CONSUME_ONLY -> consumeLaunchConnect()
            SilentLaunchAction.CONNECT -> {
                consumeLaunchConnect()
                onStart()
            }
        }
    }

    fun requestGroup(group: PermGroup) {
        val perms = AppPermissions.perms(group)
        if (perms.isNotEmpty()) permissionLauncher.launch(perms)
    }

    UpdateDialogs()

    val homeTitle = stringResource(AppTab.Home.title)
    val settingsTitle = stringResource(AppTab.Settings.title)
    val diagnosticsTitle = stringResource(AppTab.Diagnostics.title)
    val aboutTitle = stringResource(AppTab.About.title)
    val navItems = remember(homeTitle, settingsTitle, diagnosticsTitle, aboutTitle) {
        listOf(
            LiquidGlassNavItem(label = homeTitle, icon = AppTab.Home.icon),
            LiquidGlassNavItem(label = settingsTitle, icon = AppTab.Settings.icon),
            LiquidGlassNavItem(label = diagnosticsTitle, icon = AppTab.Diagnostics.icon),
            LiquidGlassNavItem(label = aboutTitle, icon = AppTab.About.icon),
        )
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
                                tabStateHolder.SaveableStateProvider(tab.name) {
                                    when (tab) {
                                        AppTab.Home -> if (showingBrowser) {
                                            io.github.hypercar.webcast.BrowserHome(browser)
                                        } else if (showingYadea) {
                                            io.github.hypercar.ui.screens.YadeaHomeScreen(startup, yadea)
                                        } else CarHomeTab(
                                            startup = startup,
                                            onRefreshSetup = { permVersion++ },
                                            onStart = onStart,
                                            onToggleSilentLaunch = onToggleSilentLaunch,
                                            systemPrompt = systemPrompt,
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

                                        AppTab.Diagnostics -> DiagnosticsTab()

                                        AppTab.About -> AboutScreen()
                                    }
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

@Composable
private fun CarHomeTab(
    startup: io.github.hypercar.session.StartupReadiness,
    onRefreshSetup: () -> Unit,
    onStart: () -> Unit,
    onToggleSilentLaunch: (Boolean) -> Unit,
    systemPrompt: SystemDiscoverabilityPrompt,
    onRequestDegradedPermission: () -> Unit,
    permissions: io.github.hypercar.perm.PermissionSummary,
    locationServiceOn: Boolean,
    onRequestPermission: (PermGroup) -> Unit,
    onRequestAllPermissions: () -> Unit,
    onOpenOverlay: () -> Unit,
    onBatteryOptimization: () -> Unit,
    onAutostart: () -> Unit,
    onOpenShizukuSettings: () -> Unit,
) {
    val context = LocalContext.current
    val session by HyperCarRepo.snapshots.collectAsStateWithLifecycle()
    val connected = session.link as? LinkState.Connected
    val profileId = connected?.fallbackProfileId
    val silentLaunch = remember(SettingsRevision.value) { SettingsStore.silentLaunch }
    val nameProfile = remember(profileId, SettingsRevision.value) {
        if (profileId == null) null else HeadUnitProfiles.selection().let {
            (it.profile ?: it.lockedProfile)?.takeIf { profile -> profile.id == profileId }
        }
    }
    val snapshot = if (connected != null && nameProfile != null) {
        session.copy(link = connected.copy(carName = nameProfile.displayText(context).label))
    } else session
    val discoveryOffer by ReconnectDiscoverability.bmwInvitationOffer.collectAsStateWithLifecycle()
    val visibleConnectionAttempt = snapshot.connectionAttemptId
    HomeScreen(
        startup = startup,
        onRefreshSetup = onRefreshSetup,
        snapshot = snapshot,
        onStart = onStart,
        onMakeDiscoverable = discoveryOffer?.takeIf {
            SilentLaunchPolicy.allowsSystemDiscoverabilityPrompt(silentLaunch) &&
                it.attempt == visibleConnectionAttempt
        }
            ?.let { offer -> { offer.choose(systemPrompt) } },
        onStop = { HyperCarRepo.disconnect(visibleConnectionAttempt) },
        onToggleAutoConnect = { HyperCarRepo.setAutoConnect(context, it) },
        onToggleSilentLaunch = onToggleSilentLaunch,
        onRequestDegradedPermission = onRequestDegradedPermission,
        permissions = permissions,
        locationServiceOn = locationServiceOn,
        onRequestPermission = onRequestPermission,
        onRequestAllPermissions = onRequestAllPermissions,
        onOpenOverlay = onOpenOverlay,
        onBatteryOptimization = onBatteryOptimization,
        onAutostart = onAutostart,
        onOpenShizukuSettings = onOpenShizukuSettings,
    )
}

private data class DiagnosticsSnapshotSlice(
    val recentLogs: List<String>,
    val lastLogId: Long,
    val logRecording: Boolean,
    val lastExportPath: String?,
)

@Composable
private fun DiagnosticsTab() {
    val slice by collectSessionSlice {
        DiagnosticsSnapshotSlice(it.recentLogs, it.lastLogId, it.logRecording, it.lastExportPath)
    }
    DiagnosticsScreen(
        logs = slice.recentLogs,
        lastLogId = slice.lastLogId,
        recording = slice.logRecording,
        lastExportPath = slice.lastExportPath,
        onToggleRecording = { HyperCarRepo.setLogRecording(it) },
        onClearLogs = { HyperCarRepo.clearLogs() },
        onExport = { HyperCarRepo.exportLogs() },
    )
}

/**
 * 顶部窄条：连接态色点 + HyperCar 字标 + 车名缩写。
 */
@Composable
private fun StatusStrip(link: LinkState, modifier: Modifier = Modifier) {
    val dotColor = when (link) {
        is LinkState.Connected -> MintGreen
        is LinkState.Negotiating -> if (link.mfiRejected) CoralError else ElectricCyan
        is LinkState.Failed -> CoralError
        is LinkState.Stopping -> AmberWarning
        is LinkState.Idle -> TextSecondary
    }
    val carAbbreviation = (link as? LinkState.Connected)?.carName
        ?.uppercase()
        ?.take(4)
        ?: when (link) {
            is LinkState.Negotiating -> stringResource(if (link.mfiRejected) R.string.phone_mfi_failed else R.string.phone_negotiating)
            is LinkState.Failed -> stringResource(R.string.phone_connection_failed)
            is LinkState.Stopping -> stringResource(R.string.phone_disconnecting_status)
            else -> stringResource(R.string.phone_standby)
        }

    val dark = io.github.hypercar.ui.theme.LocalAppPalette.current.dark
    val bgBase = DeepSpace
    val stripBrush = remember(bgBase, dark) {
        Brush.verticalGradient(
            listOf(
                bgBase.copy(alpha = if (dark) 0.58f else 0.72f),
                bgBase.copy(alpha = if (dark) 0.12f else 0.18f),
            ),
        )
    }
    val hairline = if (dark) Color.White.copy(alpha = 0.09f) else Color(0x16182946)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(stripBrush)
            .drawBehind {
                drawLine(
                    color = hairline,
                    start = Offset(0f, size.height - 0.5.dp.toPx()),
                    end = Offset(size.width, size.height - 0.5.dp.toPx()),
                    strokeWidth = 0.5.dp.toPx(),
                )
            }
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


