@file:Suppress("DEPRECATION")   // 平台 API / 旧图标名已废弃但当前无替代，统一在此抑制
package io.github.hypercar.carui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.compose.foundation.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.hypercar.R
import io.github.hypercar.navigation.AmapLinkNavigation
import io.github.hypercar.navigation.AmapNavigation
import io.github.hypercar.navigation.NavigationCue
import io.github.hypercar.navigation.withDisplayInstruction
import io.github.hypercar.core.StatusStrings
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first

private val White = Color(0xFFF5F5FA)
private val Muted = Color(0xFFB4B5C5)
private val CardShape = RoundedCornerShape(22.dp)
private val DockSideWidth = 88.dp
private val DockBottomHeight = 72.dp
private val DockButtonSize = 60.dp
private val DockIconSize = 48.dp

@Composable
fun CarHomeScreen() {
    // 以 1920x720@240dpi（Compose 1280x480dp）为设计基准；
    // 分辨率变化时整体按比例缩放，而不是让 Dock/卡片在高分屏上显得越来越小。
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val layout by CarDisplayLayout.state.collectAsStateWithLifecycle()
        val canvasWidth = constraints.maxWidth
        val canvasHeight = constraints.maxHeight
        val full = DisplayRect(0, 0, canvasWidth, canvasHeight)
        val safe = layout?.contentBounds(canvasWidth, canvasHeight) ?: full
        val background = layout?.backgroundBounds(canvasWidth, canvasHeight) ?: full
        val drivingArrangement = CarUiSettings.drivingMode.arrangement(layout)
        val base = LocalDensity.current
        val scale = minOf(maxWidth.value / 1280f, maxHeight.value / 480f).coerceIn(0.75f, 2.0f)
        LaunchedEffect(drivingArrangement) { CarUiCaster.cancelHomeLayoutTouches() }
        CompositionLocalProvider(
            LocalDensity provides Density(base.density * scale, base.fontScale),
        ) {
            CarHomeContent(safe = safe, background = background, drivingArrangement = drivingArrangement)
        }
    }
}

@Composable
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
private fun CarHomeContent(safe: DisplayRect, background: DisplayRect, drivingArrangement: CarHomeArrangement) {
    val receiver by CarReceiverUi.state.collectAsStateWithLifecycle()
    val focusManager = LocalFocusManager.current
    LaunchedEffect(receiver.phoneFocus) {
        if (receiver.phoneFocus == false) {
            focusManager.clearFocus(force = true)
            MapController.clearReceiverFocus()
        }
    }
    val limits = receiver.limits
    val destination = receiver.destination
    val density = LocalDensity.current
    val musicCardWidth = with(density) { (safe.width * .25f).toDp() }
    val cardVerticalInset = 22.dp
    val homeFooterHeight = 15.dp
    fun bounds(rect: DisplayRect): Modifier = with(density) {
        Modifier.absoluteOffset(rect.x.toDp(), rect.y.toDp())
            .requiredSize(rect.width.toDp(), rect.height.toDp()).clipToBounds()
    }
    val music by MusicBridge.state.collectAsStateWithLifecycle()
    val selectedPlayer by MusicBridge.preferredPlayer.collectAsStateWithLifecycle()
    var apps by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf(false) }
    var about by remember { mutableStateOf(false) }
    var selection by remember(receiver.session) { mutableStateOf<MediaProjectionSelection?>(null) }
    val presentedSelection = selection
    val projectedApp = presentedSelection?.app
    val projectionInMusicCard = presentedSelection?.inMusicCard == true
    val context = LocalContext.current
    val dialer = remember(context) { context.getSystemService(android.telecom.TelecomManager::class.java)?.defaultDialerPackage }
    val launch = presentedSelection?.launch
    val projection = remember(context, launch, dialer) {
        launch?.let {
            MediaCardProjection(context, it.app.packageName, dialer, receiverSession = receiver.session)
        }
    }
    val projectionInteractive = projection?.allowsInteraction(limits) == true &&
        (!projectionInMusicCard || !limits.musicLists)
    DisposableEffect(projection) {
        onDispose { projection?.dispose() }
    }
    fun selectProjection(next: MusicApps.Entry?, inMusicCard: Boolean = false) {
        val previous = selection
        if (previous?.app?.packageName == next?.packageName &&
            (next == null || previous?.inMusicCard == inMusicCard)) return
        if (previous?.app?.packageName != next?.packageName) projection?.dismiss()
        selection = next?.let { MediaProjectionSelection(MediaProjectionLaunch(it), inMusicCard) }
    }
    fun ownsMusicCard() = selection === presentedSelection && CarReceiverUi.state.value.session == receiver.session
    fun closeMusicCard() {
        if (!ownsMusicCard()) return
        projection?.dismissMusicCard()
        selectProjection(null)
    }
    fun returnHome() {
        if (!ownsMusicCard()) return
        CarReceiverUi.showDestination(null)
        apps = false
        settings = false
        about = false
        val card = presentedSelection?.moveToPane(inMusicCard = true, CarReceiverUi.state.value.limits, dialer)
        if (card != null) {
            projection?.preparePaneHandoff()
            selection = card
        } else selectProjection(null)
    }
    val projectingWeChat = projectedApp?.packageName == ProjectionApps.WECHAT_PACKAGE
    val enterMap: () -> Unit = {
        CarReceiverUi.showDestination(null)
        apps = false
        settings = false
        about = false
        selectProjection(null)
        if (limits.blockMapApp) CarReceiverUi.showDestination(CarUiDestination.MAPS) else MapController.requestEnter()
    }
    androidx.activity.compose.BackHandler {
        when {
            destination != null -> CarReceiverUi.showDestination(null)
            settings -> settings = false
            about -> about = false
            apps -> apps = false
            projectedApp != null && !projectionInMusicCard -> returnHome()
            projectedApp != null -> closeMusicCard()
        }
    }
    val locales = carStringResources().configuration.locales
    val weChat = remember(context, apps, locales) { ProjectionApps.weChat(context) }
        ?.takeIf { limits.allowsProjection(it.packageName, dialer) }
    var musicApps by remember(context, apps, locales) { mutableStateOf(MusicApps.installed(context)) }
    val videoApps = remember(context, apps, locales) { ShortVideoApps.installed(context) }
    val selectedProjections = CarUiSettings.projectionPackages
    val customApps = remember(context, apps, selectedProjections, CarUiSettings.defaultMap, locales) {
        ProjectionApps.installed(context, selectedProjections)
    }
    val mediaApps = remember(musicApps, weChat, videoApps, customApps, limits, dialer) {
        (musicApps + listOfNotNull(weChat) + videoApps + customApps)
            .filter { limits.allowsProjection(it.packageName, dialer) }
    }
    val idlePlayer = MusicApps.idlePlayer(musicApps.map { it.packageName }, selectedPlayer, CarUiSettings.defaultMusicPackage)
    val displayedPackage = music.packageName.ifBlank { idlePlayer.orEmpty() }
    val recentApp = ProjectionApps.recentShortcut(mediaApps, CarUiSettings.recentProjectionPackage, displayedPackage)
    val dockMusicPackage by rememberUpdatedState(displayedPackage)
    val displayedApp = musicApps.firstOrNull { it.packageName == displayedPackage }
    val musicCardApps = musicApps + videoApps.filter { limits.allowsProjection(it.packageName, dialer) }
    val musicLabel = music.appLabel.ifBlank { displayedApp?.label ?: carString(R.string.car_music) }
    val musicIcon = displayedApp?.icon ?: remember(context, displayedPackage) {
        MusicApps.iconFor(context, displayedPackage)
    }
    var musicPicker by remember(receiver.session) { mutableStateOf(destination == CarUiDestination.MUSIC) }
    fun expandMusicCard() {
        if (!ownsMusicCard() || musicPicker) return
        val activeProjection = projection ?: return
        val expanded = presentedSelection?.moveToPane(inMusicCard = false, CarReceiverUi.state.value.limits, dialer) ?: return
        activeProjection.preparePaneHandoff()
        selection = expanded
    }
    fun openMusicPicker() {
        if (limits.musicLists) return
        musicApps = MusicApps.installed(context)
        musicPicker = true
    }
    fun selectMusicSource(app: MusicApps.Entry) {
        if (CarReceiverUi.state.value.limits.musicLists) return
        CarReceiverUi.showDestination(null)
        musicPicker = false
        selectProjection(null)
        MusicBridge.selectPackage(context, app.packageName, closePrevious = false)
    }
    fun openMediaApp(app: MusicApps.Entry, inMusicCard: Boolean = false) {
        val currentLimits = CarReceiverUi.state.value.limits
        if (currentLimits.nonMusicLists || inMusicCard && currentLimits.musicLists ||
            !currentLimits.allowsProjection(app.packageName, dialer)) return
        CarReceiverUi.showDestination(null)
        musicPicker = false
        if (ShortVideoApps.isSupported(app.packageName)) {
            MusicBridge.pauseForShortVideo()
        } else if (MusicApps.isKnownPlayer(app.packageName)) {
            MusicBridge.selectPackage(context, app.packageName, launchOnPhone = false, closePrevious = false)
        }
        selectProjection(app, inMusicCard)
        apps = false
        settings = false
        about = false
    }
    val host = LocalView.current
    val inputMode = LocalInputModeManager.current
    LaunchedEffect(projection) {
        val activeProjection = projection ?: return@LaunchedEffect
        val activeLaunch = launch ?: return@LaunchedEffect
        activeProjection.windowViewport.filterNotNull().first()
        if (selection?.launch === activeLaunch && CarReceiverUi.state.value.session == receiver.session) {
            CarUiSettings.recordRecentProjection(activeLaunch.app.packageName, dockMusicPackage)
        }
    }
    LaunchedEffect(apps, settings, about, projection, musicPicker) {
        if (apps || settings || about || projection != null || musicPicker) {
            MapController.cancelPendingFullscreen()
        }
    }
    LaunchedEffect(limits) {
        if (limits.blockMapApp) MapController.cancelMapGesture()
        if (projectionInMusicCard && (limits.musicLists ||
            projectedApp?.let { !limits.allowsProjection(it.packageName, dialer) } == true)) {
            selectProjection(null)
        }
        io.github.hypercar.session.HyperCarRepo.log("CARUI: limitedUI applied enabled=${limits.enabled} elements=${limits.elements}")
    }
    LaunchedEffect(projectingWeChat, weChat?.packageName) {
        if (projectingWeChat && weChat == null) selectProjection(null)
    }
    LaunchedEffect(receiver.route, host) {
        val request = receiver.route ?: return@LaunchedEffect
        if (host.display?.displayId != CarUiCaster.currentDisplayId || !CarReceiverUi.consumeRoute(request)) return@LaunchedEffect
        MapController.requestExit()
        apps = false
        settings = false
        about = false
        selectProjection(null)
        musicPicker = request.value == CarUiDestination.MUSIC
        io.github.hypercar.session.HyperCarRepo.log("CARUI: receiver destination=${request.value}")
    }
    LaunchedEffect(receiver.focus, receiver.route, host) {
        val request = receiver.focus ?: return@LaunchedEffect
        if (receiver.route != null) return@LaunchedEffect
        withFrameNanos { }
        val owner = CarHomeWindow.current ?: return@LaunchedEffect
        if (host.display?.displayId != CarUiCaster.currentDisplayId || owner.displayId != host.display?.displayId ||
            !CarReceiverUi.consumeFocus(request)) return@LaunchedEffect
        val applied = if (MapController.fullscreenInputActive) MapController.transferFocus(request.value) else {
            inputMode.requestInputMode(InputMode.Keyboard)
            owner.transferFocus(host, request.value)
        }
        io.github.hypercar.session.HyperCarRepo.log("CARUI: focus heading=${request.value.direction} applied=$applied")
    }
    val systemDark = androidx.compose.foundation.isSystemInDarkTheme()
    val dark = when (CarUiSettings.themeMode) {
        CarThemeMode.LIGHT -> false
        CarThemeMode.DARK -> true
        CarThemeMode.AUTO -> receiver.effectiveUiNight ?: systemDark
    }
    CarThemeState.dark = dark
    val wallpaper = remember(CarUiSettings.wallpaper, dark) {
        CarWallpapers.load(context, CarUiSettings.wallpaper, dark)
    }
    val edgeFocus = if (receiver.phoneFocus == true && receiver.allowsFocusTransfer) Modifier.focusProperties {
        exit = { direction ->
            val heading = when (direction) {
                FocusDirection.Up -> 1
                FocusDirection.Down -> 2
                FocusDirection.Left -> 4
                FocusDirection.Right -> 8
                FocusDirection.Next -> 16
                FocusDirection.Previous -> 32
                else -> 0
            }
            val rect = android.graphics.Rect()
            host.getFocusedRect(rect)
            if (heading != 0 && CarHomeWindow.current?.dispatchHeading == heading &&
                !MapController.fullscreenInputActive && !rect.isEmpty &&
                CarReceiverUi.offerFocus(DisplayRect(rect.left, rect.top, rect.width(), rect.height()),
                    host.width, host.height, heading)) FocusRequester.Cancel else FocusRequester.Default
        }
    }.focusGroup() else Modifier
    Box(Modifier.fillMaxSize().then(edgeFocus).background(Color.Black)) {
      Box(bounds(background).background(CarBg)) {
        wallpaper?.let {
            Image(it.asImageBitmap(), carString(R.string.car_wallpaper), Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
        Box(Modifier.fillMaxSize().background(
            if (dark) Color.Black.copy(alpha = .22f) else Color.White.copy(alpha = .10f),
        ))
      }
      Box(bounds(safe)) {
        val bottomDock = drivingArrangement.dockEdge == CarDockEdge.BOTTOM
        val dockOnRight = drivingArrangement.dockEdge == CarDockEdge.RIGHT
        val dockWidth = with(density) { safe.width.toDp() }
        val dockShape = when {
            bottomDock -> RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
            dockOnRight -> androidx.compose.foundation.shape.AbsoluteRoundedCornerShape(topLeft = 30.dp, bottomLeft = 30.dp)
            else -> androidx.compose.foundation.shape.AbsoluteRoundedCornerShape(topRight = 30.dp, bottomRight = 30.dp)
        }
        val dockPosition = when {
            bottomDock -> Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(DockBottomHeight)
            dockOnRight -> Modifier.align(AbsoluteAlignment.CenterRight).width(DockSideWidth).fillMaxHeight()
            else -> Modifier.align(AbsoluteAlignment.CenterLeft).width(DockSideWidth).fillMaxHeight()
        }
            // **Dock 玻璃底板**（2026-10-31）：以前 Dock 直接浮在地图上，没有承托。
            // 参考 CarWith 的磨砂玻璃观感——Compose 做不到"背景模糊"（需要系统级 backdrop），
            // 所以用三层叠加模拟：半透明渐变底 + 细描边高光 + 圆角裁切，
            // 地图在下面移动时能透出来，视觉上就是一块玻璃条。
            DockItems(bottomDock,
                dockPosition
                    .clip(dockShape)
                    .background(
                        Brush.verticalGradient(
                            if (CarThemeState.dark) listOf(
                                Color.White.copy(alpha = .12f), Color.White.copy(alpha = .05f))
                            else listOf(
                                Color.White.copy(alpha = .58f), Color.White.copy(alpha = .30f))
                        )
                    )
                    .border(
                        width = 1.dp,
                        color = if (CarThemeState.dark) Color.White.copy(alpha = .14f)
                        else Color.White.copy(alpha = .70f),
                        shape = dockShape,
                    )
                    .padding(horizontal = if (bottomDock) 12.dp else 0.dp, vertical = if (bottomDock) 0.dp else 12.dp)
                    .then(if (bottomDock && dockWidth < 520.dp)
                        Modifier.horizontalScroll(rememberScrollState()) else Modifier),
            ) { flexibleSpace ->
                CarDockStatus()
                Spacer(Modifier.size(16.dp))
                DockItems(bottomDock, spacing = 10.dp) {
                    // **地图/音乐用当前 App 的真实图标**（2026-10-31）：
                    // 之前是固定的「导航针 / 音符」矢量图，切到高德/百度、QQ音乐/汽水后
                    // 图标不变，看不出当前用的是谁。这里按包名取 PackageManager 图标，
                    // 取不到（未选/未安装）才退回内置矢量图。
                    val mapProvider = MapApps.selected(context)
                    val mapIcon = remember(mapProvider?.packageName) {
                        mapProvider?.let { MusicApps.iconFor(context, it.packageName) }
                    }
                    DockButton(Icons.Rounded.Navigation, carString(mapProvider?.labelRes ?: R.string.car_map),
                        if (CarThemeState.dark) Color(0xFF12B5D2) else CarAccent,
                        bitmap = mapIcon) { enterMap() }
                    DockButton(Icons.Rounded.MusicNote, musicLabel, Color(0xFF7B51EB),
                        bitmap = musicIcon) {
                        MapController.cancelPendingFullscreen()
                        CarReceiverUi.showDestination(null)
                        apps = false
                        settings = false
                        about = false
                        when {
                            limits.blockMusicApp -> {
                                selectProjection(null)
                                musicPicker = false
                                CarReceiverUi.showDestination(CarUiDestination.NOW_PLAYING)
                            }
                            music.packageName.isNotBlank() && displayedApp != null -> openMediaApp(displayedApp, inMusicCard = true)
                            music.packageName.isNotBlank() -> {
                                selectProjection(null)
                                musicPicker = false
                                CarReceiverUi.showDestination(CarUiDestination.NOW_PLAYING)
                            }
                            else -> {
                                selectProjection(null)
                                if (idlePlayer != null) MusicBridge.selectPackage(context, idlePlayer, closePrevious = false)
                                else openMusicPicker()
                            }
                        }
                    }
                    if (!limits.nonMusicLists) {
                        DockButton(Icons.Rounded.Apps, recentApp?.label ?: carString(R.string.car_apps), CarAccent,
                            bitmap = recentApp?.icon) {
                            if (recentApp != null) {
                                openMediaApp(recentApp)
                            } else {
                                CarReceiverUi.showDestination(null)
                                selectProjection(null)
                                settings = false
                                about = false
                                apps = true
                            }
                        }
                    }
                    if (!limits.nonMusicLists) DockButton(Icons.Rounded.Settings, carString(R.string.car_settings), Color(0xFF5B5675)) {
                        MapController.cancelPendingFullscreen()
                        CarReceiverUi.showDestination(null)
                        selectProjection(null)
                        settings = true
                        apps = false
                    }
                }
                Spacer(flexibleSpace)
                // **底部「更多应用 / 返回首页」移进 Dock 列**（2026-10-31）：
                // 之前是外面单独一个 BottomStart 的 Box，和 Dock 列的中轴对不齐（偏右约 10dp）。
                // 放进同一列后由 CenterHorizontally 统一对齐。
                val onHome = !apps && !settings && !about && (projection == null || projectionInMusicCard) && destination == null
                if (!limits.nonMusicLists || !onHome) Box(
                    Modifier
                        .size(DockButtonSize)
                        .clip(RoundedCornerShape(22.dp))
                        .clickable {
                            MapController.cancelPendingFullscreen()
                            if (onHome) {
                                selectProjection(null)
                                apps = true
                            } else {
                                returnHome()
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(if (onHome) Icons.Rounded.Apps else Icons.Rounded.Home,
                        if (onHome) carString(R.string.car_more_apps) else carString(R.string.car_return_home), tint = CarInk,
                        modifier = Modifier.size(32.dp))
                }
            }
            // Reserve the dock edge inside the receiver's safe rectangle.
            val expandedPane = projection != null && !projectionInMusicCard && !apps && !settings && !about
            val appMargin = if (expandedPane && projectingWeChat) 0.dp else 22.dp
            val dockInset = DockSideWidth + if (expandedPane && projectingWeChat) 0.dp else 16.dp
            Column(Modifier.fillMaxSize().absolutePadding(
                left = if (bottomDock || dockOnRight) appMargin else dockInset,
                right = if (!bottomDock && dockOnRight) dockInset else appMargin,
                bottom = if (bottomDock) DockBottomHeight else 0.dp)
                .padding(vertical = if (expandedPane) 0.dp else cardVerticalInset)) {
                if (destination == CarUiDestination.MAPS) {
                    MapCard(Modifier.weight(1f).fillMaxWidth(), limits.blockMapApp)
                } else if (destination == CarUiDestination.PHONE) {
                    ReceiverPhonePage(Modifier.weight(1f).fillMaxWidth(), dialer, limits.blockPhoneApp) { CarReceiverUi.showDestination(null) }
                } else if (destination == CarUiDestination.MUSIC || destination == CarUiDestination.NOW_PLAYING) {
                    MusicCard(music, musicApps, displayedPackage, musicLabel, musicIcon, Modifier.weight(1f).fillMaxWidth(),
                        musicPicker, ::openMusicPicker, { musicPicker = false }, limits, onSelectApp = ::selectMusicSource)
                } else if (settings && !limits.nonMusicLists) {
                    CarSettingsPage(Modifier.weight(1f), musicListsAllowed = !limits.musicLists) { settings = false }
                } else if (about && !limits.nonMusicLists) {
                    CarAboutPage(Modifier.weight(1f)) { about = false }
                } else if (apps && !limits.nonMusicLists) {
                    AppsPage(Modifier.weight(1f), mediaApps,
                        onSettings = { settings = true }, onAbout = { about = true },
                        onMapSelected = { apps = false }, onMediaSelected = { openMediaApp(it) })
                } else if (expandedPane) {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        key(projection) {
                            ProjectedMediaPanel(
                                projection, Modifier.fillMaxSize().clip(CardShape), interactive = projectionInteractive,
                                showClose = !projectingWeChat,
                            ) {
                                if (projection.isMusicPlayer) closeMusicCard()
                                else if (ownsMusicCard()) selectProjection(null)
                            }
                        }
                    }
                } else {
                    val contentDirection = LocalLayoutDirection.current
                    val cardOrder = if (drivingArrangement.mapOnRight) LayoutDirection.Rtl else LayoutDirection.Ltr
                    // Keep both card compositions and their surfaces at the same slots when changing sides.
                    CompositionLocalProvider(LocalLayoutDirection provides cardOrder) {
                        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                            CompositionLocalProvider(LocalLayoutDirection provides contentDirection) {
                                MapCard(Modifier.weight(1f).fillMaxHeight(), limits.blockMapApp)
                                MusicCard(music, musicCardApps, displayedPackage, musicLabel, musicIcon,
                                    Modifier.width(musicCardWidth).fillMaxHeight(), musicPicker, ::openMusicPicker,
                                    onClosePicker = { musicPicker = false }, limits = limits,
                                    projectedApp = projectedApp.takeIf { projectionInMusicCard && projectionInteractive },
                                    projection = projection.takeIf { projectionInMusicCard && projectionInteractive },
                                    onCloseProjection = ::closeMusicCard,
                                    onExpandProjection = ::expandMusicCard,
                                    onOpenApp = displayedApp?.takeIf { !limits.blockMusicApp }?.let { app ->
                                        { if (ownsMusicCard()) openMediaApp(app, inMusicCard = true) }
                                    },
                                    onSelectApp = { app ->
                                        if (ownsMusicCard()) {
                                            if (ShortVideoApps.isSupported(app.packageName)) openMediaApp(app, inMusicCard = true)
                                            else selectMusicSource(app)
                                        }
                                    })
                            }
                        }
                    }
                }
                if (!expandedPane) {
                    Row(Modifier.fillMaxWidth().height(homeFooterHeight), horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.Bottom) {
                        repeat(2) { index ->
                            Box(Modifier.padding(horizontal = 4.dp).size(5.dp).clip(CircleShape)
                                .background(if ((index == 1) == apps) CarInk else CarInk.copy(alpha = .3f)))
                        }
                    }
                }
            }
      }
    }
}

private val DockClockFormat = DateTimeFormatter.ofPattern("HH:mm")

@Composable
private fun CarDockStatus() {
    val context = LocalContext.current.applicationContext
    var time by remember { mutableStateOf(LocalTime.now().format(DockClockFormat)) }
    var battery by remember { mutableIntStateOf(0) }
    var charging by remember { mutableStateOf(false) }
    DisposableEffect(context) {
        fun updateBattery(intent: Intent) {
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            battery = (intent.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / scale).coerceIn(0, 100)
            charging = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_BATTERY_CHANGED) updateBattery(intent)
                else time = LocalTime.now().format(DockClockFormat)
            }
        }
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED).apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            ?.takeIf { it.action == Intent.ACTION_BATTERY_CHANGED }
            ?.let(::updateBattery)
        onDispose { context.unregisterReceiver(receiver) }
    }
    // **蜂窝信号**（2026-10-31）：Dock 顶部只显示「信号柱 + 制式(4G/5G)」，不显示 Wi-Fi。
    // 电平与制式都靠 Shizuku 读 telephony.registry，避开 READ_PHONE_STATE 权限。
    var cellLevel by remember { mutableIntStateOf(0) }      // 0..4
    var cellKnown by remember { mutableStateOf(false) }
    var cellLabel by remember { mutableStateOf("") }        // 5G / 4G / 3G / 2G
    LaunchedEffect(Unit) {
        while (true) {
            if (io.github.hypercar.shizuku.ShizukuTools.isReady) {
                // **必须切到 IO 线程**：ShizukuTools.exec 有主线程保护，在 Compose 的
                // LaunchedEffect（Main）里直接调会被拒绝（日志："调用 shell（第 N 次）…
                // ——必须切到后台线程"），于是信号永远读不到、指示器不显示（2026-10-31）。
                val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching {
                        io.github.hypercar.shizuku.ShizukuTools.exec(
                            "dumpsys telephony.registry | grep -m1 mSignalStrength; " +
                            "dumpsys telephony.registry | grep -m1 mNetworkType", 4_000)
                    }.getOrNull()
                }
                val raw = r?.out.orEmpty()
                if (raw.isNotBlank()) {
                    // MIUI 用 miuiLevel，AOSP 用 level；两者都试
                    val m = Regex("miuiLevel = (\\d+)").find(raw)
                        ?: Regex("level = (\\d+)").find(raw)
                    m?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
                        cellLevel = it.coerceIn(0, 4); cellKnown = true
                    }
                    // 制式 → 显示文本（mNetworkType=NR / LTE / HSPA / GSM …）
                    Regex("mNetworkType=([A-Z_]+)").find(raw)?.groupValues?.getOrNull(1)?.let { rat ->
                        cellLabel = when (rat) {
                            "NR" -> "5G"
                            "LTE" -> "4G"
                            "HSPAP", "HSPA", "HSDPA", "HSUPA", "UMTS", "TD_SCDMA", "EVDO" -> "3G"
                            "EDGE", "GPRS", "GSM", "CDMA" -> "2G"
                            else -> ""
                        }
                    }
                }
            }
            delay(15_000)
        }
    }
    Text(time, color = CarInk, fontSize = 25.sp, fontWeight = FontWeight.Medium)
    Spacer(Modifier.size(6.dp))
    NetworkIndicator(cellLevel = cellLevel, cellKnown = cellKnown, label = cellLabel)
    Spacer(Modifier.size(6.dp))
    BatteryIndicator(battery, charging)
}

@Composable
private fun DockItems(horizontal: Boolean, modifier: Modifier = Modifier, spacing: Dp = 0.dp,
    content: @Composable (Modifier) -> Unit) {
    if (horizontal) {
        Row(modifier, horizontalArrangement = Arrangement.spacedBy(spacing),
            verticalAlignment = Alignment.CenterVertically) { content(Modifier.weight(1f)) }
    } else {
        Column(modifier, verticalArrangement = Arrangement.spacedBy(spacing),
            horizontalAlignment = Alignment.CenterHorizontally) { content(Modifier.weight(1f)) }
    }
}

@Composable
private fun BatteryIndicator(level: Int, charging: Boolean) {
    val pct = level.coerceIn(0, 100)
    val color = when {
        charging -> Color(0xFF34D399)
        pct <= 15 -> Color(0xFFEF4444)
        pct <= 40 -> Color(0xFFF59E0B)
        else -> Color(0xFF34D399)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.width(38.dp).height(18.dp)) {
            val cap = 3f
            val bodyW = size.width - cap - 1f
            val bodyH = size.height
            val corner = androidx.compose.ui.geometry.CornerRadius(4f)
            drawRoundRect(color.copy(alpha = .16f),
                size = androidx.compose.ui.geometry.Size(bodyW, bodyH), cornerRadius = corner)
            drawRoundRect(color,
                size = androidx.compose.ui.geometry.Size(bodyW, bodyH), cornerRadius = corner,
                style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2f))
            val pad = 3.5f
            val fillW = (bodyW - pad * 2) * pct / 100f
            if (fillW > 0f) {
                drawRoundRect(color.copy(alpha = .78f),
                    topLeft = androidx.compose.ui.geometry.Offset(pad, pad),
                    size = androidx.compose.ui.geometry.Size(fillW, bodyH - pad * 2),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(2f))
            }
            drawRoundRect(color,
                topLeft = androidx.compose.ui.geometry.Offset(bodyW + 1f, bodyH * .3f),
                size = androidx.compose.ui.geometry.Size(cap, bodyH * .4f),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(1f))
        }
        Spacer(Modifier.width(6.dp))
        Text("$pct%", color = CarInk, fontSize = 12.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun DockButton(
    icon: ImageVector,
    label: String,
    color: Color,
    /** 当前 App 的图标（2026-10-31）；为 null 时退回内置矢量图标。 */
    bitmap: android.graphics.Bitmap? = null,
    onClick: () -> Unit,
) {
    val visualShape = RoundedCornerShape(13.dp)
    Box(
        modifier = Modifier.size(DockButtonSize).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(bitmap.asImageBitmap(), label,
                modifier = Modifier.size(DockIconSize).clip(visualShape),
                contentScale = ContentScale.Crop)
        } else {
            Box(
                modifier = Modifier.size(DockIconSize).clip(visualShape).background(color),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, label, tint = White, modifier = Modifier.size(26.dp))
            }
        }
    }
}

@Composable
private fun MapCard(modifier: Modifier, limited: Boolean) {
    val receiver by CarReceiverUi.state.collectAsStateWithLifecycle()
    val status by MapPreview.status.collectAsStateWithLifecycle()
    val cardRetry by MapPreview.cardRetry.collectAsStateWithLifecycle()
    val lockState by MapController.mapLockState.collectAsStateWithLifecycle()
    val pausedForLock = lockState != MapController.LockState.NORMAL
    val guidance by produceState<NavigationCue?>(null) {
        while (true) {
            value = if (io.github.hypercar.session.HyperCarRepo.mapNavigationAllowed)
                AmapLinkNavigation.snapshot() ?: AmapNavigation.snapshot() else null
            delay(500)
        }
    }
    Box(modifier.clip(CardShape).background(Color(0xFF1B2637))) {
        // Keep the SurfaceTexture attached so a new map frame can be observed after unlock.
        MapPreviewView(Modifier.fillMaxSize(), interactive = !limited && !pausedForLock && cardRetry == null)
        if (pausedForLock) {
            Box(Modifier.fillMaxSize().background(Color(0xFF1B2637)))
        } else if (receiver.effectiveMapNight == true) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .25f)))
        }
        guidance?.takeIf { (status == null || pausedForLock) && it.state == 1 }?.let { guidance ->
            MapGuidanceOverlay(guidance, Modifier.fillMaxSize())
        }
        val message = when (lockState) {
            MapController.LockState.NORMAL -> status?.localized().orEmpty()
            MapController.LockState.LOCKED -> carString(R.string.car_map_locked)
            MapController.LockState.RECOVERING -> carString(R.string.car_map_recovering)
            MapController.LockState.RETRY -> carString(R.string.car_map_retry_needed)
        }
        if (message.isNotEmpty()) {
            Column(Modifier.align(Alignment.Center).clip(RoundedCornerShape(18.dp))
                .background(if (CarThemeState.dark) Color(0xDD10141F) else Color(0xEAF6FAFF)).padding(22.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Rounded.Navigation, null, tint = CarAccent, modifier = Modifier.size(40.dp))
                Spacer(Modifier.height(12.dp))
                Text(message, color = CarInk, fontSize = 15.sp)
                if (lockState == MapController.LockState.RETRY && !limited) {
                    TextButton(onClick = MapController::requestMapUnlockRetry) { Text(carString(R.string.car_map_retry)) }
                } else if (lockState == MapController.LockState.NORMAL && !limited) {
                    cardRetry?.let { token ->
                        TextButton(onClick = { MapController.requestRetainedCardRetry(token) }) { Text(carString(R.string.car_map_retry)) }
                    }
                }
            }
        }
    }
}

/** Read-only overlay: map taps and drags continue to reach the native map below. */
@Composable
private fun MapGuidanceOverlay(cue: NavigationCue, modifier: Modifier) {
    val panel = Color(0xEB152131)
    BoxWithConstraints(modifier) {
        val layout = MapGuidanceLayout.forCard(maxWidth.value, maxHeight.value)
        val compact = layout.compact
        Column(Modifier.align(Alignment.TopStart).padding(start = layout.start.dp, top = layout.edge.dp, end = layout.edge.dp)
            .widthIn(max = layout.maxPanelWidth.dp)
            .clip(RoundedCornerShape(if (compact) 12.dp else 18.dp)).background(panel)
            .padding(horizontal = if (compact) 8.dp else 16.dp, vertical = if (compact) 6.dp else 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 12.dp)) {
                val arrow = when (cue.maneuver) {
                    1 -> "↰"; 2 -> "↱"; 3 -> "↑"; 4 -> "↶"
                    13, 49 -> "↖"; 14, 50 -> "↗"; 47 -> "↙"; 48 -> "↘"
                    else -> ""
                }
                if (layout.showArrow && arrow.isNotEmpty()) {
                    Text(arrow, color = White, fontSize = if (compact) 26.sp else 38.sp,
                        fontWeight = FontWeight.Bold, maxLines = 1)
                }
                Column(Modifier.weight(1f, fill = false)) {
                    cue.distanceMeters?.let { Text(formatMapDistance(it), color = White,
                        fontSize = 25.sp, fontWeight = FontWeight.Bold, maxLines = 1) }
                    val resources = carStringResources()
                    Text(cue.withDisplayInstruction(StatusStrings(resources::getString)).instruction.ifBlank { cue.nextRoad }, color = White, fontSize = 15.sp,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            if (cue.lanes.isNotEmpty()) {
                Spacer(Modifier.height(if (compact) 4.dp else 8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 4.dp)) {
                    cue.lanes.forEach { lane ->
                        val symbol = mapLaneSymbol(lane.foregroundDirection ?: lane.direction)
                        Text(symbol, color = if (lane.recommended) Color(0xFF73E8B4) else White.copy(alpha = .4f),
                            modifier = Modifier.weight(1f), maxLines = 1, softWrap = !compact,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            fontSize = when {
                                cue.lanes.size > 6 -> 12.sp
                                symbol.length > 1 -> if (compact) 14.sp else 17.sp
                                else -> if (compact) 18.sp else 23.sp
                            },
                            fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
        val trip = listOfNotNull(
            cue.currentRoad.takeIf { it.isNotBlank() },
            cue.remainingDistanceMeters?.let { carString(R.string.car_distance_remaining, formatMapDistance(it)) },
            cue.remainingTimeSeconds?.let { seconds ->
                val minutes = (seconds + 59) / 60
                if (minutes >= 60) carString(R.string.car_duration_hours_minutes, minutes / 60, minutes % 60) else carString(R.string.car_duration_minutes, minutes.coerceAtLeast(1))
            })
        if (trip.isNotEmpty()) Text(trip.joinToString(" · "), Modifier.align(Alignment.BottomCenter)
            .padding(start = 14.dp, end = 14.dp, bottom = 14.dp)
            .clip(RoundedCornerShape(14.dp)).background(panel).padding(horizontal = 16.dp, vertical = 9.dp),
            color = White, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun formatMapDistance(meters: Long): String = if (meters < 1000) carString(R.string.car_distance_meters, meters)
    else carString(R.string.car_distance_km, meters / 1000.0)

// AMap LaneAction values; unknown directions have no invented turn arrow.
private fun mapLaneSymbol(action: Int): String = when (action) {
    0 -> "↑"; 1 -> "↰"; 2 -> "↰↑"; 3 -> "↱"; 4 -> "↑↱"; 5 -> "↶"
    6 -> "↰↱"; 7 -> "↰↑↱"; 8 -> "↷"; 9 -> "↑↶"; 10 -> "↑↷"; 11 -> "↰↶"; 12 -> "↱↷"
    else -> "·"
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun MusicCard(
    music: NowPlaying,
    installed: List<MusicApps.Entry>,
    displayedPackage: String,
    appLabel: String,
    appIcon: android.graphics.Bitmap?,
    modifier: Modifier,
    picker: Boolean,
    onOpenPicker: () -> Unit,
    onClosePicker: () -> Unit,
    limits: UiLimits,
    projectedApp: MusicApps.Entry? = null,
    projection: MediaCardProjection? = null,
    onCloseProjection: () -> Unit = {},
    onExpandProjection: () -> Unit = {},
    onOpenApp: (() -> Unit)? = null,
    onSelectApp: (MusicApps.Entry) -> Unit,
) {
    val context = LocalContext.current
    val pickerButton = remember { FocusRequester() }
    val inputMode = LocalInputModeManager.current
    val closePicker = {
        onClosePicker()
        if (inputMode.inputMode == InputMode.Keyboard) pickerButton.requestFocus()
        Unit
    }
    androidx.activity.compose.BackHandler(enabled = picker && !limits.musicLists, onBack = closePicker)
    val dark = CarThemeState.dark
    val ink = if (dark) White else Color(0xFF1B1730)
    val sub = if (dark) White.copy(alpha = .65f) else Color(0xFF5F5870)
    val pickerBg = if (dark) Color(0xF21B1930) else Color(0xF7FFFFFF)
    Box(modifier.clip(CardShape).background(Brush.verticalGradient(
        if (dark) listOf(Color(0xFF484265), Color(0xFF25203A), Color(0xFF171623))
        else listOf(Color(0xFFD6E5F5), Color(0xFFF1F7FE), Color(0xFFE4EFFA))))) {
      if (projectedApp != null && projection != null) {
        Column(Modifier.fillMaxSize().background(Color.Black)) {
            Row(Modifier.fillMaxWidth().height(44.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.weight(1f).fillMaxHeight().focusRequester(pickerButton)
                        .clickable(enabled = !limits.musicLists, onClickLabel = carString(R.string.car_switch_music_source),
                            onClick = onOpenPicker)
                        .padding(start = 12.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    projectedApp.icon?.let {
                        Image(it.asImageBitmap(), null, Modifier.size(24.dp).clip(CircleShape))
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(projectedApp.label, color = White, fontSize = 13.sp, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    if (!limits.musicLists) Icon(Icons.Rounded.ExpandMore, null, tint = White, modifier = Modifier.size(18.dp))
                }
                IconButton(onClick = onExpandProjection, enabled = !picker && !limits.nonMusicLists) {
                    Icon(Icons.Rounded.OpenInFull, carString(R.string.car_expand_projected_app), tint = White,
                        modifier = Modifier.size(20.dp))
                }
                IconButton(onClick = onCloseProjection) {
                    Icon(Icons.Rounded.Close, carString(R.string.car_close_app_page), tint = White)
                }
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                // A fresh texture keeps an old-size buffer from flashing when the card is resized.
                key(projection, constraints.maxWidth, constraints.maxHeight) {
                    ProjectedMediaPanel(projection, Modifier.fillMaxSize(), interactive = !picker,
                        showClose = false, inMusicCard = true, onClose = onCloseProjection)
                }
            }
        }
      } else {
        music.albumArt?.let {
            Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
        Box(Modifier.fillMaxSize().background(if (dark) {
            // 标题以上的区域尽量透（2026-10-31 第二轮）：顶部几乎不压暗，封面原色可见；
            // 到标题附近才迅速收紧，保证文字/进度条对比度不受影响。
            Brush.verticalGradient(listOf(
                Color.Black.copy(alpha = .02f), Color.Black.copy(alpha = .12f),
                Color.Black.copy(alpha = .72f), Color.Black.copy(alpha = .85f)))
        } else {
            // CarLife 白天卡：标题以上只留极淡的雾（原来 .22/.50 仍然偏白），
            // 下方文字区保持高不透明度以维持深色文字可读。
            Brush.verticalGradient(listOf(
                Color(0xFFF2F7FD).copy(alpha = .10f), Color(0xFFF2F7FD).copy(alpha = .32f),
                Color(0xFFF2F7FD).copy(alpha = .86f), Color(0xFFF2F7FD).copy(alpha = .95f)))
        }))
        Column(Modifier.fillMaxSize().padding(18.dp)) {
            Row(
                Modifier
                    .clip(RoundedCornerShape(12.dp))
                    // 只让"图标 + 应用名"这一小段可点（原来整行/整条顶部都能点，容易误触）
                    .widthIn(max = 150.dp)
                    .focusRequester(pickerButton)
                    .clickable(enabled = !limits.musicLists, onClickLabel = carString(R.string.car_switch_music_source), onClick = onOpenPicker)
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(28.dp).clip(CircleShape).background(White.copy(alpha = .92f)),
                    contentAlignment = Alignment.Center) {
                    if (appIcon != null) {
                        Image(appIcon.asImageBitmap(), null, Modifier.fillMaxSize().clip(CircleShape),
                            contentScale = ContentScale.Crop)
                    } else {
                        Icon(Icons.Rounded.MusicNote, null, tint = Color(0xFF7461D9), modifier = Modifier.size(18.dp))
                    }
                }
                Spacer(Modifier.width(8.dp))
                Text(appLabel, color = ink.copy(alpha = .85f), fontSize = 12.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (!limits.musicLists) Icon(Icons.Rounded.ExpandMore, null, tint = ink.copy(alpha = .85f), modifier = Modifier.size(18.dp))
                if (music.playing) Icon(Icons.Rounded.GraphicEq, carString(R.string.car_playing), tint = ink, modifier = Modifier.size(22.dp))
            }
            Spacer(Modifier.weight(1f))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(music.title.ifBlank { carString(R.string.car_music_idle) }, color = ink, fontSize = 21.sp,
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(4.dp))
                    Text(music.artist.ifBlank { if (music.available) carString(R.string.car_select_track) else carString(R.string.car_connect_music) },
                        color = sub, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                PlayerButton(if (music.liked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                    if (music.liked) carString(R.string.car_unlike) else carString(R.string.car_like), 26,
                    if (music.liked) Color(0xFFE65E79) else ink,
                    enabled = music.canLike, touchSize = 44) { MusicBridge.toggleFavorite() }
            }
            Spacer(Modifier.height(16.dp))
            if (music.available) {
                val progress = if (music.durationMs > 0) (music.positionMs.toFloat() / music.durationMs).coerceIn(0f, 1f) else 0f
                Canvas(Modifier.fillMaxWidth().height(4.dp)) {
                    drawRoundRect(ink.copy(alpha = .18f), cornerRadius = androidx.compose.ui.geometry.CornerRadius(5f))
                    if (progress > 0) drawRoundRect(ink.copy(alpha = .85f),
                        size = androidx.compose.ui.geometry.Size(size.width * progress, size.height),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(5f))
                }
                Row(Modifier.fillMaxWidth().padding(top = 7.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(formatTime(music.positionMs), color = sub.copy(alpha = .7f), fontSize = 10.sp)
                    Text(formatTime(music.durationMs), color = sub.copy(alpha = .7f), fontSize = 10.sp)
                }
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically) {
                    PlayerButton(Icons.Rounded.SkipPrevious, carString(R.string.car_previous_track), 31, ink, touchSize = 44) { MusicBridge.previous() }
                    PlayerButton(if (music.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        if (music.playing) carString(R.string.car_pause) else carString(R.string.car_play), 40, ink, touchSize = 52) { MusicBridge.playPause() }
                    PlayerButton(Icons.Rounded.SkipNext, carString(R.string.car_next_track), 31, ink, touchSize = 44) { MusicBridge.next() }
                }
            } else {
                val hint = if (MusicBridge.hasAccess(context)) carString(R.string.car_play_on_phone)
                    else carString(R.string.car_grant_notification_access)
                Text(hint, color = sub, fontSize = 12.sp)
                Spacer(Modifier.height(12.dp))
                if (!limits.musicLists) TextButton(onClick = onOpenPicker) {
                    Text(carString(R.string.car_choose_app), color = ink, fontSize = 15.sp)
                }
            }
        }
        if (onOpenApp != null && !picker) {
            IconButton(onClick = onOpenApp, modifier = Modifier.align(Alignment.TopEnd).padding(8.dp).size(40.dp)
                .background(ink.copy(alpha = .1f), CircleShape)) {
                Icon(Icons.Rounded.OpenInFull, carString(R.string.car_open_in_music_card), tint = ink, modifier = Modifier.size(20.dp))
            }
        }
      }
        if (picker && !limits.musicLists) {
            val selectedPackage = projectedApp?.packageName ?: displayedPackage
            val choices = remember(installed) { installed.map { FocusRequester() } }
            LaunchedEffect(inputMode.inputMode, choices) {
                if (inputMode.inputMode == InputMode.Keyboard) {
                    val selected = installed.indexOfFirst { it.packageName == selectedPackage }
                    choices.getOrNull(selected.coerceAtLeast(0))?.requestFocus()
                }
            }
            // 直接画在卡片内，不用 Popup：D1 虚拟屏上 Popup 可能落在别的窗口，
            // 编码器只采到 Activity 这一层，切换列表就看不到。
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = .45f))
                    .clickable(onClick = closePicker),
            )
            Column(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(18.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(pickerBg)
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 8.dp),
            ) {
                Text(carString(R.string.car_switch_music_source), color = sub, fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                if (installed.isEmpty()) {
                    Text(carString(R.string.car_no_music_sources), color = sub, fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
                }
                installed.forEachIndexed { index, app ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .focusRequester(choices[index])
                            .focusProperties {
                                previous = choices[(index + choices.size - 1) % choices.size]
                                next = choices[(index + 1) % choices.size]
                                up = previous
                                down = next
                                left = FocusRequester.Cancel
                                right = FocusRequester.Cancel
                            }
                            .clickable {
                                closePicker()
                                onSelectApp(app)
                            }
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (app.icon != null) {
                            Image(app.icon.asImageBitmap(), null, Modifier.size(28.dp).clip(CircleShape),
                                contentScale = ContentScale.Crop)
                        } else {
                            Icon(if (ShortVideoApps.isSupported(app.packageName)) Icons.Rounded.PlayArrow else Icons.Rounded.MusicNote,
                                null, tint = ink, modifier = Modifier.size(24.dp))
                        }
                        Spacer(Modifier.width(12.dp))
                        Text(app.label, color = ink, fontSize = 15.sp, modifier = Modifier.weight(1f))
                        if (app.packageName == selectedPackage) {
                            Icon(Icons.Rounded.Check, carString(R.string.car_current), tint = Color(0xFF6EE7B7), modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlayerButton(
    icon: ImageVector,
    label: String,
    size: Int,
    tint: Color,
    enabled: Boolean = true,
    touchSize: Int = 58,
    click: () -> Unit,
) {
    IconButton(onClick = click, enabled = enabled, modifier = Modifier.size(touchSize.dp)) {
        Icon(icon, label, tint = if (enabled) tint else tint.copy(alpha = .3f), modifier = Modifier.size(size.dp))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppsPage(
    modifier: Modifier,
    mediaApps: List<MusicApps.Entry>,
    onSettings: () -> Unit = {},
    onAbout: () -> Unit = {},
    onMapSelected: () -> Unit = {},
    onMediaSelected: (MusicApps.Entry) -> Unit,
) {
    val context = LocalContext.current
    Box(modifier.fillMaxWidth().clip(CardShape).background(CarPanel)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(28.dp)) {
            Text(carString(R.string.car_apps), color = CarInk, fontSize = 27.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(28.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(28.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                // **顺序（2026-10-31）**：自动获取的地图 → 自动获取的音乐 → 设置 → 关于 → 返回车机
                val installedMaps = remember(context) { MapApps.installed(context) }
                val selectedMap = MapApps.selected(context)
                installedMaps.forEach { provider ->
                    key(provider.id) {
                        val icon = remember(provider.packageName) {
                            MusicApps.iconFor(context, provider.packageName)
                        }
                        AppTile(bitmap = icon, fallback = Icons.Rounded.Navigation,
                            color = if (CarThemeState.dark) Color(0xFF12B5D2) else CarAccent,
                            label = carString(provider.labelRes),
                            onClickLabel = carString(R.string.car_use_app, carString(provider.labelRes)),
                            label2 = if (provider == selectedMap) carString(R.string.car_current) else null) {
                            // Select the map and return to its interactive home card. Dock opens fullscreen.
                            CarUiSettings.updateDefaultMap(provider)
                            onMapSelected()
                        }
                    }
                }
                mediaApps.forEach { app ->
                    key(app.packageName) {
                        AppTile(bitmap = app.icon, fallback = if (MusicApps.isKnownPlayer(app.packageName))
                            Icons.Rounded.MusicNote else Icons.Rounded.PlayArrow,
                            color = CarCard, label = app.label,
                            onClickLabel = carString(R.string.car_open_app, app.label)) {
                            onMediaSelected(app)
                        }
                    }
                }
                AppTile(icon = Icons.Rounded.Settings, color = Color(0xFF5B5675),
                    label = carString(R.string.car_settings)) { onSettings() }
                val viewAreas by CarDisplayLayout.viewAreaChoices.collectAsStateWithLifecycle()
                viewAreas?.let { choices ->
                    choices.targets.forEach { index ->
                        AppTile(icon = Icons.Rounded.AspectRatio, color = Color(0xFF426B84),
                            label = carString(R.string.car_switch_view, index + 1)) {
                            io.github.hypercar.core.RustCoreBridge.nativeRequestViewArea(choices.revision, choices.uuid, index)
                        }
                    }
                }
                AppTile(icon = Icons.Rounded.Info, color = Color(0xFF2F80ED),
                    label = carString(R.string.car_about)) { onAbout() }
                AppTile(icon = Icons.Rounded.ExitToApp, color = Color(0xFF64748B),
                    label = carString(R.string.car_return_to_car)) {
                    val queued = io.github.hypercar.core.RustCoreBridge.nativeRequestHostUi()
                    io.github.hypercar.session.HyperCarRepo.log("CARUI: 返回车机请求 queued=$queued")
                    if (!queued) android.widget.Toast.makeText(context, context.applicationContext.getString(R.string.car_not_connected), android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
}

private fun formatTime(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return "%d:%02d".format(seconds / 60, seconds % 60)
}


/**
 * 蜂窝信号指示（2026-10-31）：左侧四格信号柱，右侧制式文字（5G / 4G / 3G / 2G）。
 * 不显示 Wi-Fi；读不到（无 SIM / Shizuku 未启动）时整块不画。
 */
@Composable
private fun NetworkIndicator(cellLevel: Int, cellKnown: Boolean, label: String) {
    if (!cellKnown) return
    Row(verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.width(24.dp).height(14.dp)) {
            val bars = 4
            val gap = 2f
            val barW = (size.width - gap * (bars - 1)) / bars
            for (i in 0 until bars) {
                val h = size.height * (0.32f + 0.22f * i)
                drawRoundRect(
                    color = CarInk.copy(alpha = if (i < cellLevel) .9f else .22f),
                    topLeft = Offset(i * (barW + gap), size.height - h),
                    size = androidx.compose.ui.geometry.Size(barW, h),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(1.5f),
                )
            }
        }
        if (label.isNotBlank()) {
            Spacer(Modifier.width(4.dp))
            Text(label, color = CarInk.copy(alpha = .8f), fontSize = 11.sp,
                fontWeight = FontWeight.Medium)
        }
    }
}

/**
 * 「更多应用」里的单个应用磁贴（2026-10-31）。
 *
 * 统一规格：88dp 圆角方块 + 下方文字。有系统 App 图标就整块铺满（Crop），
 * 没有就画内置矢量图标（52dp），保证所有磁贴视觉尺寸一致。
 */
@Composable
private fun AppTile(
    label: String,
    color: Color,
    icon: ImageVector? = null,
    fallback: ImageVector? = null,
    bitmap: android.graphics.Bitmap? = null,
    onClickLabel: String? = null,
    /** 小标记，例如地图的「当前」（2026-10-31）。 */
    label2: String? = null,
    onClick: () -> Unit,
) {
    Column(Modifier.width(104.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            // 有系统图标时不铺底色：Adaptive Icon 边缘透明，底色会透出来变成"外框"
            Modifier.size(88.dp).clip(RoundedCornerShape(22.dp))
                .background(if (bitmap == null) color else Color.Transparent)
                .clickable(onClickLabel = onClickLabel, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            if (bitmap != null) {
                Image(bitmap.asImageBitmap(), label, Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop)
            } else {
                Icon(icon ?: fallback ?: Icons.Rounded.MusicNote, label, tint = White,
                    modifier = Modifier.size(52.dp))
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(label, color = CarInk, fontSize = 16.sp,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (label2 != null) {
            Text(label2, color = CarAccent, fontSize = 12.sp)
        }
    }
}

/** Retained while the same app moves between the fullscreen view and the music card. */
internal class MediaProjectionLaunch(val app: MusicApps.Entry)

internal data class MediaProjectionSelection(val launch: MediaProjectionLaunch, val inMusicCard: Boolean) {
    val app get() = launch.app

    fun moveToPane(inMusicCard: Boolean, limits: UiLimits, dialer: String?): MediaProjectionSelection? =
        if (this.inMusicCard == inMusicCard || limits.musicLists || limits.nonMusicLists ||
            !limits.allowsProjection(app.packageName, dialer)) null
        else copy(inMusicCard = inMusicCard)
}

private class MediaProjectionTextureView(
    context: android.content.Context,
    projection: MediaCardProjection,
    inMusicCard: Boolean,
    onFrame: (android.graphics.SurfaceTexture?) -> Unit,
) : android.view.TextureView(context) {
    private val binding = projection.bindView()
    var appliedViewport: MediaCardProjection.WindowViewport? = null

    init {
        setOnTouchListener { _, event ->
            surfaceTexture?.takeIf(binding::owns)?.let {
                projection.touch(it, event, width, height, appliedViewport)
            }
            true
        }
        surfaceTextureListener = object : SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(texture: android.graphics.SurfaceTexture, width: Int, height: Int) {
                if (binding.attach(texture) && projection.show(texture, width, height, inMusicCard)) onFrame(null)
            }

            override fun onSurfaceTextureSizeChanged(texture: android.graphics.SurfaceTexture, width: Int, height: Int) {
                if (binding.owns(texture) && projection.show(texture, width, height, inMusicCard)) onFrame(null)
            }

            override fun onSurfaceTextureDestroyed(texture: android.graphics.SurfaceTexture): Boolean {
                if (binding.owns(texture)) {
                    binding.detach(texture)
                    onFrame(null)
                }
                return !projection.retainTextureOnDestroy(texture)
            }

            override fun onSurfaceTextureUpdated(texture: android.graphics.SurfaceTexture) {
                if (binding.owns(texture)) onFrame(texture)
            }
        }
    }

    fun release() {
        binding.release()
        appliedViewport = null
        setOnTouchListener(null)
        // Texture destruction still has to hand the old buffer over after Compose releases the view.
    }
}

@Composable
private fun ProjectedMediaPanel(
    projection: MediaCardProjection,
    modifier: Modifier,
    interactive: Boolean = true,
    showClose: Boolean = true,
    inMusicCard: Boolean = false,
    onClose: () -> Unit,
) {
    val error by projection.error.collectAsStateWithLifecycle()
    val viewport by projection.windowViewport.collectAsStateWithLifecycle()
    var updatedTexture by remember { mutableStateOf<android.graphics.SurfaceTexture?>(null) }
    val readyWindow = if (inMusicCard) projection.readyViewport(updatedTexture, viewport) else viewport
    val settlingWindow = (inMusicCard || projection.stabilizeExpandedWindow) && readyWindow == null
    Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { context ->
                MediaProjectionTextureView(context, projection, inMusicCard) { texture ->
                    if (inMusicCard) updatedTexture = texture
                }
            },
            update = {
                val interactiveNow = interactive && (!inMusicCard || readyWindow != null)
                if (it.isEnabled && !interactiveNow) projection.cancelTouch()
                it.isEnabled = interactiveNow
                val window = readyWindow
                val region = window?.region
                val transform = android.graphics.Matrix()
                if (window != null && it.width > 0 && it.height > 0) {
                    val fitted = window.fitRegion(it.width, it.height)
                    val sourceWidth = region?.width ?: window.size.width
                    val sourceHeight = region?.height ?: window.size.height
                    val drawWidth = fitted?.width ?: it.width
                    val drawHeight = fitted?.height ?: it.height
                    val sx = drawWidth.toFloat() / sourceWidth
                    val sy = drawHeight.toFloat() / sourceHeight
                    transform.setScale(sx * window.size.width / it.width, sy * window.size.height / it.height)
                    transform.postTranslate((fitted?.left ?: 0) - sx * (region?.left ?: 0),
                        (fitted?.top ?: 0) - sy * (region?.top ?: 0))
                    it.clipBounds = fitted?.let { bounds -> android.graphics.Rect(bounds.left, bounds.top, bounds.right, bounds.bottom) }
                } else it.clipBounds = null
                it.setTransform(transform)
                it.appliedViewport = window
            },
            onRelease = MediaProjectionTextureView::release,
        )
        if (settlingWindow) Box(Modifier.matchParentSize().background(Color.Black))
        if (inMusicCard && settlingWindow && error == null) {
            CircularProgressIndicator(Modifier.size(28.dp), color = White, strokeWidth = 2.dp)
        }
        error?.let { Text(carString(it), color = White, textAlign = TextAlign.Center, modifier = Modifier.padding(18.dp)) }
        if (showClose) Box(
            Modifier.align(Alignment.TopEnd).padding(10.dp).size(38.dp).clip(CircleShape)
                .background(Color(0xCC1B1930)).clickable(onClickLabel = carString(R.string.car_close_app_page), onClick = onClose),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.Close, carString(R.string.car_close), tint = White, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
private fun ReceiverPhonePage(modifier: Modifier, dialer: String?, limited: Boolean, close: () -> Unit) {
    val context = LocalContext.current
    if (dialer.isNullOrBlank() || limited) {
        Box(modifier.background(CarPanel), contentAlignment = Alignment.Center) {
            Text(if (limited) carString(R.string.car_phone_input_limited) else carString(R.string.car_no_dialer), color = CarInk)
        }
        return
    }
    val projection = remember(context, dialer) { MediaCardProjection(context, dialer, dialer) }
    DisposableEffect(projection) { onDispose { projection.dispose() } }
    ProjectedMediaPanel(projection, modifier, onClose = close)
}
