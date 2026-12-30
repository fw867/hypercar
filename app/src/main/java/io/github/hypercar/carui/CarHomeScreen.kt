@file:Suppress("DEPRECATION")   // 平台 API / 旧图标名已废弃但当前无替代，统一在此抑制
package io.github.hypercar.carui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.view.KeyEvent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.zIndex
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import io.github.hypercar.R
import io.github.hypercar.navigation.AmapLinkNavigation
import io.github.hypercar.navigation.AmapNavigation
import io.github.hypercar.navigation.NavigationCue
import io.github.hypercar.navigation.withDisplayInstruction
import io.github.hypercar.core.StatusStrings
import io.github.hypercar.shizuku.ShizukuTools
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

private val White = Color(0xFFF5F5FA)
private val Muted = Color(0xFFB4B5C5)
private val CardShape = RoundedCornerShape(22.dp)
private val DockSideWidth = 88.dp
private val DockBottomHeight = 72.dp
private val LocalDockButtonSize = compositionLocalOf { 60.dp }
private val LocalDockOptions = compositionLocalOf { DockOptions() }
private val DockIconSize: Dp @Composable get() = LocalDockButtonSize.current * .8f
private val DockGlyphSize: Dp @Composable get() = LocalDockButtonSize.current * (26f / 60)
private val DockStatusIconWidth = 28.dp
private val DockStatusIconHeight = 14.dp
private val DockStatusLabelGap = 4.dp

@Composable
fun CarHomeScreen(overlays: @Composable BoxScope.() -> Unit = {}) {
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
        LaunchedEffect(drivingArrangement, safe) { CarUiCaster.cancelHomeLayoutTouches() }
        CarGlassTheme(background) { wallpaper, authoredFill ->
            val uiDensity = desktopDensity(canvasWidth, canvasHeight, base.density, safe, LocalDesktopPack.current)
            CompositionLocalProvider(LocalDensity provides Density(uiDensity, base.fontScale)) {
                CarHomeContent(safe, background, drivingArrangement, wallpaper, authoredFill)
            }
            overlays()
        }
    }
}

@Composable
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
private fun CarHomeContent(
    safe: DisplayRect,
    background: DisplayRect,
    drivingArrangement: CarHomeArrangement,
    wallpaper: android.graphics.Bitmap?,
    authoredFill: Boolean,
) {
    // Capture the snapshot for this composition. An old callback must not read
    // the new session through a delegated State when checking its ownership.
    val receiver = CarReceiverUi.state.collectAsStateWithLifecycle().value
    // reset() clears limitedUI before the old home window finishes closing.
    // Never interpret that reset as permission to open a video in this window.
    val homeSession = remember { receiver.session }
    val desktop = rememberDesktopHost(safe)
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
    val cardVerticalInset = 22.dp
    val homeFooterHeight = 15.dp
    val independent = remember { CarUiCaster.usesIndependentOutput }
    val splitTheme = LocalDesktopPack.current.usesSplitLayout(independent)
    val ratio = if (splitTheme) CarUiSettings.homeMusicRatio else null
    val mapOnly = splitTheme && destination == CarUiDestination.MAPS
    val split = remember(splitTheme, safe, density.density, drivingArrangement, ratio, mapOnly) {
        if (splitTheme) SplitDesktop.layout(safe.width, safe.height, density.density, drivingArrangement, ratio, mapOnly) else null
    }
    fun bounds(rect: DisplayRect): Modifier = with(density) {
        Modifier.absoluteOffset(rect.x.toDp(), rect.y.toDp())
            .requiredSize(rect.width.toDp(), rect.height.toDp()).clipToBounds()
    }
    // HomeSplitRow subcomposes its children. Keep the player, artwork and actions
    // on the same snapshot even if another session takes over before measurement.
    val music = MusicBridge.state.collectAsStateWithLifecycle().value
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
    val locales = carStringResources().configuration.locales
    val selectedProjections = CarUiSettings.projectionPackages
    val defaultMap = CarUiSettings.defaultMap
    var weChatRaw by remember { mutableStateOf<MusicApps.Entry?>(null) }
    var musicApps by remember { mutableStateOf<List<MusicApps.Entry>>(emptyList()) }
    var videoApps by remember { mutableStateOf<List<MusicApps.Entry>>(emptyList()) }
    var customApps by remember { mutableStateOf<List<MusicApps.Entry>>(emptyList()) }
    val catalogKey = Triple(selectedProjections, defaultMap, locales)
    var appCatalogRefresh by remember { mutableIntStateOf(0) }
    var lastCatalogKey by remember { mutableStateOf<Any?>(null) }
    var lastCatalogRefresh by remember { mutableIntStateOf(-1) }
    LaunchedEffect(context, apps, catalogKey, appCatalogRefresh) {
        if (!apps && lastCatalogKey == catalogKey && lastCatalogRefresh == appCatalogRefresh) return@LaunchedEffect
        val loaded = withContext(Dispatchers.IO) {
            listOf(
                ProjectionApps.weChat(context),
                MusicApps.installed(context),
                ShortVideoApps.installed(context),
                ProjectionApps.installed(context, selectedProjections),
            )
        }
        weChatRaw = loaded[0] as MusicApps.Entry?
        @Suppress("UNCHECKED_CAST")
        musicApps = loaded[1] as List<MusicApps.Entry>
        @Suppress("UNCHECKED_CAST")
        videoApps = loaded[2] as List<MusicApps.Entry>
        @Suppress("UNCHECKED_CAST")
        customApps = loaded[3] as List<MusicApps.Entry>
        lastCatalogKey = catalogKey
        lastCatalogRefresh = appCatalogRefresh
    }
    val weChat = weChatRaw?.takeIf { limits.allowsProjection(it.packageName, dialer) }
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
    val cardMode = CarUiSettings.musicCardMode
    val fixedApp = CarUiSettings.musicCardProjectionPackage
    val musicProjectionTarget = remember(cardMode, fixedApp, music.packageName, musicApps, videoApps,
        customApps, limits, dialer) {
        musicCardTarget(cardMode, fixedApp, music.packageName, musicApps, videoApps, customApps, limits, dialer)
    }
    // Hiding a fixed video must not undo an explicit dismissal when restrictions end.
    val fixedVideo = fixedVideoCard(cardMode, fixedApp)
    val targetKey = if (fixedVideo) fixedApp else musicProjectionTarget?.packageName
    var musicInfoForced by remember(receiver.session, cardMode, fixedApp, targetKey) {
        mutableStateOf(false)
    }
    val launch = presentedSelection?.launch
    val videoAudio = CarUiSettings.videoAudio
    var previousVideo by remember(context, receiver.session, dialer, cardMode, fixedApp, launch) {
        mutableStateOf<MusicApps.Entry?>(null)
    }
    val autoApp = when {
        launch != null -> null
        fixedVideo -> receiver.automaticVideoCard(homeSession, musicInfoForced, fixedApp,
            musicProjectionTarget, previousVideo, videoAudio)
        musicInfoForced -> null
        else -> musicProjectionTarget
    }
    val autoVideo = autoApp?.takeIf { ShortVideoApps.isSupported(it.packageName) }
    if (previousVideo !== autoVideo) SideEffect { previousVideo = autoVideo }
    val activeApp = projectedApp ?: autoApp
    // Opening the same player from the Dock changes the controls, not its display or task.
    val mediaHome = LocalMediaHome.current
    val projectionOwner = remember(context, mediaHome, receiver.session, dialer, mediaProjectionKey(launch, autoApp)) {
        if (mediaHome == null || receiver.session != homeSession) null
        else activeApp?.let { MediaCardProjection(context, it.packageName, dialer, mediaHome, receiver.session) }
    }
    val currentOwner by rememberUpdatedState(projectionOwner)
    val video = activeApp?.takeIf { ShortVideoApps.isSupported(it.packageName) }
    DisposableEffect(projectionOwner) {
        onDispose {
            val current = CarReceiverUi.state.value
            if (video != null && current.retireVideoTask(receiver.session, video.packageName, autoApp != null,
                    CarUiSettings.videoAudio)) {
                projectionOwner?.dismissMusicCard()
            } else projectionOwner?.dispose()
        }
    }
    val autoProjection = projectionOwner?.takeIf { autoApp != null }
    if (autoProjection != null) DisposableEffect(autoProjection) {
        onDispose(MediaCardProjection.bindAutomatic(autoProjection))
    }
    val projection = projectionOwner?.takeIf { launch != null }
    val projectionInteractive = projection?.allowsInteraction(limits) == true &&
        (!projectionInMusicCard || !limits.musicLists)
    val restrictedVideo = projectedApp?.let { limits.restrictsVideo(it.packageName, projectionInMusicCard) } == true
    var musicPicker by remember(receiver.session) {
        mutableStateOf(destination == CarUiDestination.MUSIC && !limits.musicLists)
    }
    val menuOpen = apps || settings || about
    val homePage = !menuOpen && destination == null
    val expandedPane = projection != null && !projectionInMusicCard && homePage
    // The slot describes the card we return to. A fullscreen app never uses a theme slot.
    val slot = if (projectionOwner?.isMusicPlayer == false) DesktopSlot.APP else DesktopSlot.MUSIC
    val handle = remember(desktop, slot, safe, density.density) {
        desktop?.handle(slot, safe.width, safe.height, density.density)
    }
    val canCollapse = split == null && (desktop == null || handle != null)
    // Fixed theme slots may leave no collapsible pane, even on standard CarPlay output.
    val dockOpensFullscreen = split != null || desktop != null
    var manuallyCollapsed by remember(homeSession, canCollapse) { mutableStateOf(false) }
    val badgeEnabled = canCollapse && receiver.session == homeSession && CarUiSettings.navigationMusicCard
    val guidance = if (badgeEnabled) activeDesktopGuidance() else null
    val fold = remember(guidance) { guidance?.let { GuidanceFold() } }
    val nativeCard = projectionOwner == null && !musicPicker
    val mapVisible = receiver.showsDesktopMap(menuOpen, expandedPane)
    // Guidance can fold the native card automatically. In cruise only a user action folds it.
    if (fold != null && nativeCard && mapVisible && !manuallyCollapsed && music.hasNavigationTrack()) {
        LaunchedEffect(fold) { fold.onPlayback() }
    }
    val collapsed = fold?.collapsed(manuallyCollapsed, nativeCard) ?: manuallyCollapsed
    fun setPaneCollapsed(value: Boolean) {
        fold?.onUserAction()
        manuallyCollapsed = value && canCollapse
    }
    val host = LocalView.current
    var splitMapOpen by remember(receiver.session) { mutableStateOf<SplitMapOpen?>(null) }
    fun currentHome() = receiver.session == CarReceiverUi.state.value.session && CarHomeWindow.current?.hosts(host) == true
    if (split != null) DisposableEffect(receiver.session, split.map, mapVisible, expandedPane) {
        // Invalidate queued HID frames in the layout commit itself. A divider
        // preview only changes the local crop and must not cancel its own drag.
        if (currentHome()) CarUiCaster.cancelHomeLayoutTouches()
        onDispose { }
    } else DisposableEffect(collapsed, expandedPane, mapVisible, desktop?.slots, desktop?.pack?.horizontalDock) {
        // Retire the old page before the fullscreen request captures its input stamp.
        if (currentHome()) CarUiCaster.cancelHomeLayoutTouches()
        onDispose { }
    }
    fun ownsMusicCard() = selection === presentedSelection && projectionOwner === currentOwner &&
        CarReceiverUi.state.value.session == receiver.session
    fun selectProjection(next: MusicApps.Entry?, inMusicCard: Boolean = false) {
        if (!ownsMusicCard()) return
        val previous = selection
        if (previous?.app?.packageName == next?.packageName) {
            if (previous == null || previous.inMusicCard == inMusicCard) return
            // The recent-app shortcut can expand a custom app already running in the card.
            projection?.preparePaneHandoff()
            selection = previous.copy(inMusicCard = inMusicCard)
            return
        }
        if (projection?.isMusicPlayer == false) {
            if (fixedVideo && video != null) musicInfoForced = true
            projection.dismiss()
        }
        if (next != null && activeApp?.packageName == next.packageName && projectionOwner?.isMusicPlayer == true) {
            projectionOwner.preparePaneHandoff()
        }
        selection = next?.let { MediaProjectionSelection(MediaProjectionLaunch(it), inMusicCard) }
    }
    fun closeMusicCard() {
        if (!ownsMusicCard()) return
        if (projectedApp?.packageName == targetKey) musicInfoForced = true
        projection?.dismissMusicCard()
        selectProjection(null)
    }
    fun returnHome() {
        if (!ownsMusicCard()) return
        // Returning from settings must also preserve a manually folded card in cruise.
        if (!(apps || settings || about)) setPaneCollapsed(false)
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
    val enterMap: () -> Unit = enter@{
        if (!currentHome()) return@enter
        if (expandedPane) returnHome() else {
            CarReceiverUi.showDestination(null)
            apps = false
            settings = false
            about = false
        }
        if (!dockOpensFullscreen) {
            setPaneCollapsed(true)
        } else {
            if (limits.blockMapApp) CarReceiverUi.showDestination(CarUiDestination.MAPS)
            else {
                musicPicker = false
                splitMapOpen = SplitMapOpen(receiver.session, MapApps.launchSession, MapController.screenCycle)
            }
        }
    }
    LaunchedEffect(cardMode, fixedApp) {
        // A newly selected card preference supersedes a manual card, never a fullscreen app.
        if (projectionInMusicCard && ownsMusicCard()) selectProjection(null)
    }
    LaunchedEffect(autoProjection) {
        val active = autoProjection ?: return@LaunchedEffect
        val error = active.error.filterNotNull().first()
        if (ownsMusicCard()) {
            musicInfoForced = true
            io.github.hypercar.session.HyperCarRepo.log("VIDEO-CARD: fallback to info app=${autoApp?.packageName} error=$error")
        }
    }
    fun dismissAutoCard() {
        if (!ownsMusicCard()) return
        musicInfoForced = true
        autoProjection?.dismissMusicCard()
    }
    fun leaveVideoForMusic() {
        if (!ownsMusicCard()) return
        if (fixedVideo) dismissAutoCard()
    }
    // Music started from the phone or a hardware key bypasses the Dock and picker.
    // Observe playback runs, not metadata, position updates or navigation audio.
    val handoff = remember(projectionOwner) { video?.let { VideoMusicHandoff(music) } }
    val musicStarted = handoff?.shouldYieldToMusic(music, automatic = autoProjection != null, audio = videoAudio) == true
    if (musicStarted) SideEffect {
        if (ownsMusicCard()) {
            leaveVideoForMusic()
            selectProjection(null)
        }
    }
    val cardProjection = when {
        musicStarted -> null
        projectionInMusicCard && (projectionInteractive || restrictedVideo && videoAudio.enabled) -> projection
        else -> autoProjection
    }
    androidx.activity.compose.BackHandler {
        when {
            destination != null -> CarReceiverUi.showDestination(null)
            settings -> settings = false
            about -> about = false
            apps -> apps = false
            expandedPane -> returnHome()
            canCollapse -> setPaneCollapsed(!collapsed)
            projectedApp != null -> closeMusicCard()
            autoProjection != null -> dismissAutoCard()
        }
    }
    fun expandMusicCard() {
        if (!ownsMusicCard() || musicPicker) return
        val activeProjection = projection ?: return
        val expanded = presentedSelection?.moveToPane(inMusicCard = false, CarReceiverUi.state.value.limits, dialer) ?: return
        activeProjection.preparePaneHandoff()
        selection = expanded
    }
    fun openMusicPicker() {
        if (!currentHome() || limits.musicLists || CarReceiverUi.state.value.limits.musicLists) return
        appCatalogRefresh++
        musicPicker = true
    }
    fun selectMusicSource(app: MusicApps.Entry) {
        if (!ownsMusicCard() || CarReceiverUi.state.value.limits.musicLists) return
        leaveVideoForMusic()
        CarReceiverUi.showDestination(null)
        musicPicker = false
        selectProjection(null)
        MusicBridge.selectPackage(context, app.packageName)
    }
    fun openMediaApp(app: MusicApps.Entry, inMusicCard: Boolean = false) {
        if (!ownsMusicCard()) return
        val currentLimits = CarReceiverUi.state.value.limits
        if (currentLimits.nonMusicLists || inMusicCard && currentLimits.musicLists ||
            !currentLimits.allowsProjection(app.packageName, dialer)) return
        CarReceiverUi.showDestination(null)
        musicPicker = false
        if (ShortVideoApps.isSupported(app.packageName)) {
            MusicBridge.pauseForShortVideo()
        } else if (MusicApps.isKnownPlayer(app.packageName)) {
            leaveVideoForMusic()
            MusicBridge.selectPackage(context, app.packageName, launchOnPhone = false)
        }
        setPaneCollapsed(false)
        selectProjection(app, inMusicCard)
        apps = false
        settings = false
        about = false
    }
    val inputMode = LocalInputModeManager.current
    LaunchedEffect(projection) {
        val activeProjection = projection ?: return@LaunchedEffect
        val activeLaunch = launch ?: return@LaunchedEffect
        activeProjection.windowViewport.filterNotNull().first()
        if (selection?.launch === activeLaunch && currentOwner === activeProjection &&
            CarReceiverUi.state.value.session == receiver.session) {
            CarUiSettings.recordRecentProjection(activeLaunch.app.packageName, dockMusicPackage)
        }
    }
    LaunchedEffect(apps, settings, about, projection, musicPicker) {
        if (apps || settings || about || projection != null || musicPicker) {
            MapController.cancelPendingFullscreen()
        }
    }
    // Apply the home handoff (including retirement of queued touches) before
    // taking the page stamp that must survive until the fullscreen first frame.
    LaunchedEffect(splitMapOpen) {
        val request = splitMapOpen ?: return@LaunchedEffect
        splitMapOpen = null
        val page = MapController.touchPageStamp()
        if (dockOpensFullscreen && homePage && !expandedPane && !musicPicker && currentHome() &&
            request.accepts(CarReceiverUi.state.value, MapApps.launchSession, page)) {
            MapController.requestEnter(page)
        }
    }
    if (menuOpen && limits.nonMusicLists) SideEffect {
        apps = false
        settings = false
        about = false
    }
    LaunchedEffect(limits) {
        if (limits.musicLists) musicPicker = false
        if (limits.blockMapApp) MapController.cancelMapGesture()
        io.github.hypercar.session.HyperCarRepo.log("CARUI: limitedUI applied enabled=${limits.enabled} elements=${limits.elements}")
    }
    LaunchedEffect(limits, presentedSelection, videoAudio) {
        if (!ownsMusicCard() || CarReceiverUi.state.value.limits != limits || CarUiSettings.videoAudio != videoAudio)
            return@LaunchedEffect
        if (restrictedVideo) {
            if (!videoAudio.enabled) selectProjection(null)
        } else if (projectionInMusicCard && !projectionInteractive) selectProjection(null)
    }
    LaunchedEffect(projectingWeChat, weChat?.packageName) {
        if (projectingWeChat && weChat == null) selectProjection(null)
    }
    LaunchedEffect(receiver.route, host) {
        val request = receiver.route ?: return@LaunchedEffect
        if (CarHomeWindow.current?.hosts(host) != true || !CarReceiverUi.consumeRoute(request)) return@LaunchedEffect
        setPaneCollapsed(request.value == CarUiDestination.MAPS)
        MapController.requestExit()
        apps = false
        settings = false
        about = false
        if (request.value == CarUiDestination.MUSIC || request.value == CarUiDestination.NOW_PLAYING) {
            leaveVideoForMusic()
        }
        selectProjection(null)
        musicPicker = request.value == CarUiDestination.MUSIC && !CarReceiverUi.state.value.limits.musicLists
        io.github.hypercar.session.HyperCarRepo.log("CARUI: receiver destination=${request.value}")
    }
    LaunchedEffect(receiver.focus, receiver.route, host) {
        val request = receiver.focus ?: return@LaunchedEffect
        if (receiver.route != null) return@LaunchedEffect
        withFrameNanos { }
        val owner = CarHomeWindow.current ?: return@LaunchedEffect
        if (!owner.hosts(host) ||
            !CarReceiverUi.consumeFocus(request)) return@LaunchedEffect
        val applied = if (MapController.fullscreenInputActive) MapController.transferFocus(request.value) else {
            inputMode.requestInputMode(InputMode.Keyboard)
            owner.transferFocus(host, request.value)
        }
        io.github.hypercar.session.HyperCarRepo.log("CARUI: focus heading=${request.value.direction} applied=$applied")
    }
    val dark = CarDark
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
    // Receiver safe bounds and theme slots are physical coordinates, including in RTL locales.
    Box(Modifier.fillMaxSize().then(edgeFocus).background(Color.Black), contentAlignment = AbsoluteAlignment.TopLeft) {
      Box(bounds(background).background(CarBg)) {
        val solid = if (authoredFill) LocalDesktopPack.current?.wallpaper?.layer(dark)?.fill?.opaqueSolid(dark) else null
        if (solid != null) Box(Modifier.fillMaxSize().background(solid))
        else wallpaper?.let {
            Image(it.asImageBitmap(), carString(R.string.car_wallpaper), Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
        if (!authoredFill) Box(Modifier.fillMaxSize().background(
            if (dark) Color.Black.copy(alpha = .22f) else Color.White.copy(alpha = .10f),
        ))
      }
      val dashboard = desktop?.takeIf { mapVisible }
      val sidebar = remember(desktop, mapVisible, safe, density.density) {
          if (mapVisible) null else desktop?.pack?.sideDockLayout(safe.width, safe.height, density.density)
      }
      val dockRect = sidebar?.rail ?: dashboard?.get(DesktopSlot.DOCK)
      val dockLook = sidebar?.appearance ?: dashboard?.look(DesktopSlot.DOCK)
      val bottomDock = sidebar == null && (dashboard?.pack?.horizontalDock ?: (drivingArrangement.dockEdge == CarDockEdge.BOTTOM))
      val dockOnRight = drivingArrangement.dockEdge == CarDockEdge.RIGHT
      val dockOuterMargin = 10.dp
      val dockBottomMargin = 8.dp
      val appearance = dashboard?.look(slot)
      val compact = dashboard != null && MusicCardSpace.compact(dashboard[slot].height / density.density)
      val pane: @Composable (Modifier) -> Unit = { modifier ->
          // A reused home can serve a new receiver. Only the video guard pins the original session.
          MusicCard(receiver.session, music, musicCardApps, displayedPackage, musicLabel, musicIcon,
              modifier, musicPicker, { if (ownsMusicCard()) openMusicPicker() },
              onClosePicker = { musicPicker = false }, limits = limits,
              appearance = appearance,
              compact = compact,
              lyricsHosted = dashboard?.slots?.containsKey(DesktopSlot.LYRICS) == true &&
                  !musicPicker && !limits.musicLists && !limits.nonMusicLists,
              projectedApp = activeApp.takeIf { cardProjection != null },
              projection = cardProjection,
              autoProjected = autoProjection != null,
              onCloseProjection = { if (autoProjection != null) dismissAutoCard() else closeMusicCard() },
              onExpandProjection = ::expandMusicCard,
              onOpenApp = displayedApp?.takeIf { !limits.blockMusicApp }?.let { app ->
                  { if (ownsMusicCard()) openMediaApp(app, inMusicCard = true) }
              },
              onSelectApp = { app ->
                  if (ownsMusicCard()) {
                      if (ShortVideoApps.isSupported(app.packageName) ||
                          cardProjection?.isMusicPlayer == true && MusicApps.isKnownPlayer(app.packageName)
                      ) openMediaApp(app, inMusicCard = true)
                      else selectMusicSource(app)
                  }
              })
      }
      if (split != null) {
          // A single, persistent map owns both the desktop clock and the cluster texture.
          // Cover it with the wallpaper on secondary pages instead of recycling its view.
          Box(bounds(safe).zIndex(if (mapVisible) 0f else -1f), contentAlignment = AbsoluteAlignment.TopLeft) {
              HomeSplitRow(Modifier.inSlot(split.frame), safe.width, drivingArrangement.mapOnRight,
                  map = { modifier, interactive ->
                      MapCard(modifier.carGlassFrame(22.dp), limits.blockMapApp, interactive, themed = true,
                          onFullscreen = enterMap)
                  },
                  music = pane, visible = mapVisible, desktop = split, session = receiver.session,
                  onRatio = { if (currentHome()) CarUiSettings.updateHomeMusicRatio(it) })
          }
      } else {
          // Keep the original map texture drawing for the instrument display. In fullscreen
          // only change its stacking order, behind the wallpaper.
          Box(bounds(safe).zIndex(if (mapVisible) 0f else -1f), contentAlignment = AbsoluteAlignment.TopLeft) {
              val side = DockSideWidth + dockOuterMargin * 2
              val mapFrame = if (desktop != null) Modifier.inSlot(desktop[DesktopSlot.MAP])
                  .widgetSurface(desktop.look(DesktopSlot.MAP), frameOnly = true)
              else Modifier.fillMaxSize().absolutePadding(
                  left = if (!bottomDock && !dockOnRight) side else 0.dp,
                  right = if (dockOnRight) side else 0.dp,
                  bottom = if (bottomDock) DockBottomHeight + dockBottomMargin * 2 else 0.dp)
              val folded = collapsed || destination == CarUiDestination.MAPS
              val controls = remember(dashboard, density.density, slot, handle, folded) {
                  dashboard?.mapControls(density.density, slot, handle, folded)
              }
              MapCard(mapFrame, limits.blockMapApp, themed = desktop != null,
                  interactive = mapVisible, controls = controls,
                  viewport = dashboard?.mapViewport(slot, folded, controls),
                  onFullscreen = enterMap.takeIf { dockOpensFullscreen })
          }
      }
      Box(bounds(safe), contentAlignment = AbsoluteAlignment.TopLeft) {
        val options = dockLook?.dockOptions ?: DockOptions()
        val railHeight = with(density) { (dockRect?.height ?: 0).toDp() }
        val distributeRail = !bottomDock && options.alignment == "evenly"
        val dockPosition = when {
            dockRect != null -> Modifier.inSlot(dockRect).zIndex(3f)
            bottomDock -> Modifier
                .align(Alignment.BottomCenter)
                .padding(start = dockOuterMargin, end = dockOuterMargin, bottom = dockBottomMargin)
                .fillMaxWidth()
                .height(DockBottomHeight)
            dockOnRight -> Modifier
                .align(AbsoluteAlignment.CenterRight)
                .padding(end = dockOuterMargin, top = dockOuterMargin, bottom = dockOuterMargin)
                .width(DockSideWidth)
                .fillMaxHeight()
            else -> Modifier
                .align(AbsoluteAlignment.CenterLeft)
                .padding(start = dockOuterMargin, top = dockOuterMargin, bottom = dockOuterMargin)
                .width(DockSideWidth)
                .fillMaxHeight()
        }
        val dockSurface = if (dockLook == null) dockPosition
            .carGlass(if (bottomDock) 24.dp else 28.dp, CarGlass.Dock)
            .dockLight(horizontal = bottomDock)
        else dockPosition.widgetSurface(dockLook).shieldMap()
            .then(if (bottomDock) Modifier else Modifier.verticalScroll(rememberScrollState()).heightIn(min = railHeight))
        CompositionLocalProvider(LocalDockButtonSize provides (dockLook?.buttonSize ?: 60).dp,
            LocalDockOptions provides options) {
            DockItems(bottomDock,
                dockSurface.padding(horizontal = if (bottomDock) options.horizontalPadding.dp else 0.dp, vertical = if (bottomDock) 0.dp else 10.dp),
                placement = options.alignment,
                evenlySpaced = distributeRail,
            ) { flexibleSpace ->
              // Keep More/Home reachable even when the status and application strip overflows.
              DockLeading(bottomDock, flexibleSpace) {
                // Keep HH:mm and the full 100% indicator inside the narrowest supported rail.
                if (!bottomDock && density.fontScale > 1f) {
                    CompositionLocalProvider(LocalDensity provides Density(density.density, 1f)) {
                        CarDockStatus(horizontal = false)
                    }
                } else if (bottomDock && options.statusWidth > 0) {
                    Row(Modifier.widthIn(min = options.statusWidth.dp),
                        verticalAlignment = Alignment.CenterVertically) { CarDockStatus(horizontal = true) }
                } else CarDockStatus(horizontal = bottomDock)
                DockHairlineDivider(horizontal = bottomDock)
                DockItems(
                    horizontal = bottomDock,
                    modifier = if (!bottomDock && dockLook == null) flexibleSpace else Modifier,
                    spacing = options.iconSpacing?.dp ?: if (bottomDock) 10.dp else 0.dp,
                    evenlySpaced = !bottomDock && dockLook == null,
                    directChildren = distributeRail,
                ) {
                    // **地图/音乐用当前 App 的真实图标**（2026-10-31）：
                    // 之前是固定的「导航针 / 音符」矢量图，切到高德/百度、QQ音乐/汽水后
                    // 图标不变，看不出当前用的是谁。这里按包名取 PackageManager 图标，
                    // 取不到（未选/未安装）才退回内置矢量图。
                    // Auto can fall back to the phone app without changing the saved preference.
                    // Cache package queries only, so the current launch can update the Dock.
                    val session by MapApps.launchSessions.collectAsStateWithLifecycle()
                    val maps = remember(context, session, defaultMap) { MapApps.installed(context) }
                    val mapProvider = session.resolve(defaultMap, maps)
                    val mapIcon = remember(mapProvider?.packageName) {
                        mapProvider?.let { MusicApps.iconFor(context, it.packageName) }
                    }
                    // The immersive map is the permanent background. Only hover or live
                    // rotary focus should outline its icon, even when the pane is folded.
                    val musicActive = destination == CarUiDestination.MUSIC ||
                        destination == CarUiDestination.NOW_PLAYING ||
                        (projection != null && projection.isMusicPlayer && !projectionInMusicCard)
                    val recentActive = recentApp != null && projectedApp?.packageName == recentApp.packageName && !projectionInMusicCard
                    DockButton(Icons.Rounded.Navigation, carString(mapProvider?.labelRes ?: R.string.car_map),
                        if (CarDark) Color(0xFF12B5D2) else CarAccent,
                        bitmap = mapIcon, active = false) { enterMap() }
                    DockButton(Icons.Rounded.MusicNote, musicLabel, Color(0xFF7B51EB),
                        bitmap = musicIcon, active = musicActive) {
                        setPaneCollapsed(false)
                        leaveVideoForMusic()
                        MusicBridge.noteMusicDockClick(when {
                            limits.blockMusicApp -> "now_playing"
                            music.packageName.isNotBlank() && displayedApp != null -> "project"
                            music.packageName.isNotBlank() -> "now_playing"
                            idlePlayer != null -> "launch"
                            else -> "picker"
                        })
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
                                if (idlePlayer != null) MusicBridge.selectPackage(context, idlePlayer)
                                else openMusicPicker()
                            }
                        }
                    }
                    if (!limits.nonMusicLists) {
                        DockButton(Icons.Rounded.Apps, recentApp?.label ?: carString(R.string.car_apps), CarAccent,
                            bitmap = recentApp?.icon, active = recentActive) {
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
                    val voiceMode = io.github.hypercar.settings.SettingsStore.selfVoiceAssistantMode
                    if (voiceMode == "builtin" || voiceMode == "amap") {
                        val voiceState by io.github.hypercar.voice.VoiceAssistantController.state.collectAsStateWithLifecycle()
                        val voiceActive = voiceMode == "builtin" && voiceState.visible
                        DockAction(onClick = {
                            if (voiceMode == "amap") {
                                MapController.wakeAmapVoice(context)
                            } else {
                                io.github.hypercar.voice.VoiceAssistantController.triggerFromUi(context)
                            }
                        }) { press ->
                            val visual = press.size(DockIconSize)
                            val radius = options.iconRadius?.dp ?: 13.dp
                            Box(
                                modifier = if (!options.iconFrame) visual else if (voiceActive) {
                                    visual.carGlassFrame(radius, gloss = true).background(
                                        Brush.linearGradient(
                                            listOf(
                                                CarAccent,
                                                if (CarDark) Color(0xFF4F46E5) else Color(0xFF2563EB),
                                            ),
                                        ),
                                    )
                                } else {
                                    visual.carGlass(radius, CarGlass.Control)
                                },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Mic,
                                    contentDescription = carString(R.string.car_voice_assistant),
                                    tint = if (voiceActive && options.iconFrame) White else CarColors.dockAccent,
                                    modifier = Modifier.size(DockGlyphSize),
                                )
                            }
                        }
                    } else if (!limits.nonMusicLists) {
                        DockButton(Icons.Rounded.Settings, carString(R.string.car_settings), Color(0xFF5B5675),
                            active = settings) {
                            MapController.cancelPendingFullscreen()
                            CarReceiverUi.showDestination(null)
                            selectProjection(null)
                            settings = true
                            apps = false
                        }
                    }
                }
              }
                // 「更多应用 / 返回首页」与上方图标使用同一尺寸。
                val onHome = homePage && !expandedPane
                if (!limits.nonMusicLists || !onHome) {
                    DockHairlineDivider(horizontal = bottomDock)
                    DockAction(
                        active = apps,
                        onClick = {
                            MapController.cancelPendingFullscreen()
                            if (onHome) {
                                selectProjection(null)
                                apps = true
                            } else {
                                returnHome()
                            }
                        },
                    ) { press ->
                        Box(
                            modifier = press
                                .size(DockIconSize)
                                .then(if (!options.iconFrame) Modifier else Modifier.carGlass(
                                    options.iconRadius?.dp ?: 14.dp, if (apps) CarGlass.Selected else CarGlass.Control)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = if (onHome) Icons.Rounded.Apps else Icons.Rounded.Home,
                                contentDescription = if (onHome) carString(R.string.car_more_apps) else carString(R.string.car_return_home),
                                tint = if (apps) CarAccent else CarInk,
                                modifier = Modifier.size(DockGlyphSize),
                            )
                        }
                    }
                }
            }
        }
            // Reserve the dock edge inside the receiver's safe rectangle.
            val appMargin = if (expandedPane && projectingWeChat) 0.dp else 22.dp
            val dockInset = DockSideWidth + dockOuterMargin + if (expandedPane && projectingWeChat) 0.dp else 14.dp
            val pageFrame = if (sidebar != null) {
                val menu = menuOpen && !limits.nonMusicLists && destination == null
                Modifier.inSlot(if (menu) sidebar.menu else sidebar.page)
            } else if (dashboard != null) Modifier.fillMaxSize() else Modifier.fillMaxSize().absolutePadding(
                left = if (bottomDock || dockOnRight) appMargin else dockInset,
                right = if (!bottomDock && dockOnRight) dockInset else appMargin,
                bottom = if (bottomDock) DockBottomHeight + dockBottomMargin else 0.dp)
                .padding(vertical = if (expandedPane) 0.dp else cardVerticalInset)
            Column(pageFrame) {
                if (split != null && mapVisible || destination == CarUiDestination.MAPS && (desktop == null || canCollapse)) {
                    Spacer(Modifier.weight(1f))
                } else if (destination == CarUiDestination.PHONE) {
                    ReceiverPhonePage(Modifier.weight(1f).fillMaxWidth(), dialer, limits.blockPhoneApp, receiver.session) {
                        CarReceiverUi.showDestination(null)
                    }
                } else if (destination == CarUiDestination.MUSIC || destination == CarUiDestination.NOW_PLAYING) {
                    MusicCard(receiver.session, music, musicApps, displayedPackage, musicLabel, musicIcon, Modifier.weight(1f).fillMaxWidth(),
                        musicPicker, ::openMusicPicker, { musicPicker = false }, limits, onSelectApp = ::selectMusicSource)
                } else if (settings && !limits.nonMusicLists) {
                    val candidates = remember(musicApps, videoApps, customApps) {
                        musicCardCandidates(musicApps, videoApps, customApps)
                    }
                    CompositionLocalProvider(LocalSettingsDock provides sidebar?.appearance,
                        LocalMenuLook provides sidebar?.menuLook) {
                        CarSettingsPage(Modifier.weight(1f), !limits.musicLists, musicApps, candidates) { settings = false }
                    }
                } else if (about && !limits.nonMusicLists) {
                    CompositionLocalProvider(LocalMenuLook provides sidebar?.menuLook) {
                        CarAboutPage(Modifier.weight(1f)) { about = false }
                    }
                } else if (apps && !limits.nonMusicLists) {
                    CompositionLocalProvider(LocalMenuLook provides sidebar?.menuLook) {
                        AppsPage(Modifier.weight(1f), mediaApps,
                            onSettings = { settings = true }, onAbout = { about = true },
                            onMapSelected = { apps = false }, onMediaSelected = { openMediaApp(it) })
                    }

                } else if (expandedPane) {
                    key(projection) {
                        ProjectedMediaPanel(
                            projection, Modifier.weight(1f).fillMaxWidth().clip(CardShape),
                            interactive = projectionInteractive,
                            hideVideo = restrictedVideo || musicStarted,
                            showClose = !projectingWeChat,
                        ) {
                            if (projection.isMusicPlayer) closeMusicCard()
                            else if (ownsMusicCard()) selectProjection(null)
                        }
                    }
                } else {
                    if (dashboard != null) {
                        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = AbsoluteAlignment.TopLeft) {
                            if (!musicPicker) DesktopWidgets(dashboard, music, limits, safe)
                            if (handle != null) {
                                ImmersivePane(Modifier.fillMaxSize(), right = handle.right, collapsed = collapsed,
                                    toggle = { setPaneCollapsed(!collapsed) }, custom = handle, pane = dashboard[slot], content = pane)
                            } else pane(Modifier.inSlot(dashboard[slot]).shieldMap())
                        }
                    } else {
                        ImmersivePane(Modifier.weight(1f).fillMaxWidth(), right = !drivingArrangement.mapOnRight,
                            collapsed = collapsed, toggle = { setPaneCollapsed(!collapsed) }, content = pane)
                    }
                }
                if (!expandedPane && split != null) {
                    Row(Modifier.fillMaxWidth().height(homeFooterHeight), horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.Bottom) {
                        repeat(2) { index ->
                            Box(Modifier.padding(horizontal = 4.dp).size(5.dp).clip(CircleShape)
                                .background(if ((index == 1) == apps) CarInk else CarInk.copy(alpha = .3f)))
                        }
                    }
                }
            }
            if (music.showMusicBadge(badgeEnabled, mapVisible && !musicPicker,
                    collapsed || destination == CarUiDestination.MAPS, activeApp?.packageName) &&
                (dashboard == null || mapReadyForBadge())) {
                // Reserve the same Dock and pane margins as above, plus the collapsed handle.
                val grip = FloatingPaneBounds.GRIP_DP.dp
                key(homeSession) {
                    val badgeBounds = if (dashboard != null && handle != null) Modifier.inSlot(handle.badgeBounds).padding(12.dp)
                    else Modifier.fillMaxSize().absolutePadding(
                        left = (if (bottomDock || dockOnRight) appMargin else dockInset) +
                            if (drivingArrangement.mapOnRight) grip else 0.dp,
                        right = (if (dockOnRight) dockInset else appMargin) +
                            if (drivingArrangement.mapOnRight) 0.dp else grip,
                        top = 16.dp,
                        bottom = if (bottomDock) DockBottomHeight + dockBottomMargin * 2 + 16.dp else 16.dp,
                    )
                    NavigationMusicCard(music, badgeBounds, homeSession, close = {
                        if (ownsMusicCard()) {
                            // Disabling the badge disposes the guidance fold. Keep the map unobstructed.
                            setPaneCollapsed(true)
                            CarUiSettings.updateNavigationMusicCard(false)
                        }
                    }) {
                        if (ownsMusicCard()) {
                            CarReceiverUi.showDestination(null)
                            setPaneCollapsed(false)
                        }
                    }
                }
            }
      }
    }
}

private val DockClockFormat = DateTimeFormatter.ofPattern("HH:mm")

@Composable
private fun CarDockStatus(horizontal: Boolean) {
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
    var signal by remember { mutableStateOf(DockSignal.Unavailable) }
    LaunchedEffect(Unit) {
        while (true) {
            val grant = ShizukuTools.currentGrant
            val sample = if (grant == null) null else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val result = runCatching {
                    ShizukuTools.exec(
                        "dumpsys telephony.registry | grep -m 4 -E 'mSignalStrength|mNetworkType'", 4_000)
                }.getOrNull()
                parseDockSignal(result?.out.orEmpty())
            }
            signal = sample?.takeIf { grant === ShizukuTools.currentGrant } ?: DockSignal.Unavailable
            delay(15_000)
        }
    }
    DockStatusIndicators(horizontal, time, signal, battery, charging)
}

@Composable
private fun DockHairlineDivider(horizontal: Boolean) {
    val options = LocalDockOptions.current
    val dark = CarDark
    val mid = if (dark) Color.White.copy(alpha = 0.22f) else Color(0xFF1E3A5F).copy(alpha = 0.18f)
    val brush = remember(dark, horizontal) {
        val stops = listOf(Color.Transparent, mid, Color.Transparent)
        if (horizontal) Brush.verticalGradient(stops) else Brush.horizontalGradient(stops)
    }
    Box(
        modifier = if (horizontal) {
            Modifier.padding(horizontal = options.dividerSpacing.dp).width(1.dp).height(options.dividerHeight.dp).background(brush)
        } else {
            Modifier.padding(vertical = 7.dp).width(44.dp).height(1.dp).background(brush)
        },
    )
}

@Composable
private fun DockStatusIndicators(horizontal: Boolean, time: String, signal: DockSignal, battery: Int, charging: Boolean) {
    val dark = CarDark
    Text(
        text = time,
        style = TextStyle(
            color = CarInk,
            fontSize = 25.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.4.sp,
            fontFeatureSettings = "tnum",
            shadow = Shadow(
                color = if (dark) Color(0x66000000) else Color(0x28FFFFFF),
                offset = Offset(0f, 1.5f),
                blurRadius = 4f,
            ),
        ),
    )
    // Centre the common two-digit readout on the launcher column. Leave room on the
    // trailing side for the third digit without shifting the icons or labels.
    val item = if (horizontal) Modifier else Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp)
    Spacer(Modifier.size(6.dp))
    NetworkIndicator(item, signal)
    Spacer(Modifier.size(6.dp))
    BatteryIndicator(item, battery, charging)
}

@Composable
private fun DockLeading(horizontal: Boolean, space: Modifier, content: @Composable () -> Unit) {
    if (horizontal) Row(space.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
        content()
    } else content()
}

@Composable
private fun DockItems(
    horizontal: Boolean,
    modifier: Modifier = Modifier,
    spacing: Dp = 0.dp,
    evenlySpaced: Boolean = false,
    placement: String = "start",
    directChildren: Boolean = false,
    content: @Composable (Modifier) -> Unit,
) {
    // Scrollable rails have unbounded height. Keep each button measurable even
    // when the combined content is taller than the available viewport.
    if (directChildren) return content(Modifier)
    if (horizontal) {
        Row(
            modifier,
            horizontalArrangement = if (evenlySpaced) Arrangement.SpaceEvenly else Arrangement.spacedBy(spacing),
            verticalAlignment = Alignment.CenterVertically,
        ) { content(Modifier.weight(1f)) }
    } else {
        Column(
            modifier,
            verticalArrangement = if (evenlySpaced) Arrangement.SpaceEvenly else Arrangement.spacedBy(spacing,
                when (placement) {
                    "center" -> Alignment.CenterVertically
                    "end" -> Alignment.Bottom
                    else -> Alignment.Top
                }),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) { content(Modifier.weight(1f)) }
    }
}

@Composable
private fun DockStatusItem(modifier: Modifier, label: String, labelWidth: TextUnit, icon: @Composable (Modifier) -> Unit) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        icon(Modifier.size(DockStatusIconWidth, DockStatusIconHeight))
        Spacer(Modifier.width(DockStatusLabelGap))
        // Reserve label space even at zero bars so the next item never moves.
        Text(label, modifier = Modifier.widthIn(min = with(LocalDensity.current) { labelWidth.toDp() }),
            color = CarInk, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

@Composable
private fun BatteryIndicator(modifier: Modifier, level: Int, charging: Boolean) {
    val pct = level.coerceIn(0, 100)
    val dark = CarDark
    val color = dockBatteryColor(pct, charging, dark)
    DockStatusItem(modifier, "$pct%", 34.sp) { icon ->
        Canvas(icon) {
            val unit = size.height / DockStatusIconHeight.value
            val stroke = 1.5f * unit
            val cap = 2.5f * unit
            val bodyW = size.width - cap - unit
            val bodyH = size.height
            if (bodyW <= stroke || bodyH <= stroke) return@Canvas
            // Keep the entire outline within the same height as the signal bars.
            val inset = Offset(stroke / 2, stroke / 2)
            val body = Size(bodyW - stroke, bodyH - stroke)
            val corner = CornerRadius(2.5f * unit)
            drawRoundRect(color.copy(alpha = .16f), inset, body, corner)
            drawRoundRect(color, inset, body, corner, style = Stroke(stroke))
            val pad = 2.5f * unit
            val fillW = (bodyW - pad * 2) * pct / 100f
            if (fillW > 0f) {
                drawRoundRect(if (dark) color.copy(alpha = .78f) else color,
                    topLeft = Offset(pad, pad),
                    size = Size(fillW, bodyH - pad * 2),
                    cornerRadius = CornerRadius(unit))
            }
            drawRoundRect(color,
                topLeft = Offset(size.width - cap, bodyH * .3f),
                size = Size(cap, bodyH * .4f),
                cornerRadius = CornerRadius(unit))
        }
    }
}

@Composable
private fun DockAction(
    modifier: Modifier = Modifier,
    active: Boolean = false,
    onClick: () -> Unit,
    content: @Composable (Modifier) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed = interaction.collectIsPressedAsState()
    val hasFocus by interaction.collectIsFocusedAsState()
    val focused = hasFocus && LocalDockFocusVisible.current
    val hovered by interaction.collectIsHoveredAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed.value) 0.90f else 1f,
        animationSpec = spring(dampingRatio = 0.65f, stiffness = 500f),
        label = "dock-press-scale",
    )
    val accent = CarColors.dockAccent
    val visual = Modifier.graphicsLayer {
        scaleX = pressScale
        scaleY = pressScale
    }
    Box(
        modifier = Modifier.size(LocalDockButtonSize.current).then(modifier).clickable(interactionSource = interaction,
            indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        // Keep the full touch target transparent. Show rotary focus or active ring around the icon only.
        if (focused || hovered || active) {
            Spacer(
                Modifier.size(DockIconSize + 6.dp).border(
                    width = when {
                        focused -> 2.dp
                        active -> 1.5.dp
                        else -> 1.dp
                    },
                    color = if (focused || hovered) accent else accent.copy(alpha = 0.72f),
                    shape = RoundedCornerShape(LocalDesktopStyle.current.radius(16.dp)),
                ),
            )
        }
        content(visual)
    }
}

@Composable
private fun DockButton(
    icon: ImageVector,
    label: String,
    color: Color,
    /** 当前 App 的图标（2026-10-31）；为 null 时退回内置矢量图标。 */
    bitmap: android.graphics.Bitmap? = null,
    active: Boolean = false,
    onClick: () -> Unit,
) {
    DockAction(active = active, onClick = onClick) { press ->
        val options = LocalDockOptions.current
        val radius = options.iconRadius?.dp ?: 13.dp
        val visual = press.size(DockIconSize).then(if (options.iconFrame)
            Modifier.carGlassFrame(radius, gloss = true) else Modifier.clip(RoundedCornerShape(radius)))
        if (bitmap != null) {
            Image(bitmap.asImageBitmap(), label,
                modifier = visual,
                contentScale = if (options.iconFit == "fit") ContentScale.Fit else ContentScale.Crop)
        } else {
            Box(
                modifier = visual.background(color),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, label, tint = White, modifier = Modifier.size(DockGlyphSize))
            }
        }
    }
}

// The user can drag the mini player anywhere in the free area, including onto
// the retry action. Temporarily yield that area without changing the saved position.
@Composable
private fun mapReadyForBadge(): Boolean {
    val retry by MapPreview.cardRetry.collectAsStateWithLifecycle()
    val lockState by MapController.mapLockState.collectAsStateWithLifecycle()
    return retry == null && lockState != MapController.LockState.RETRY
}

@Composable
private fun MapCard(modifier: Modifier, limited: Boolean, interactive: Boolean, themed: Boolean,
    controls: DisplayRect? = null, viewport: DisplayRect? = null, onFullscreen: (() -> Unit)? = null) {
    val receiver by CarReceiverUi.state.collectAsStateWithLifecycle()
    val status by MapPreview.status.collectAsStateWithLifecycle()
    val provider by MapPreview.projectedProvider.collectAsStateWithLifecycle()
    val cardRetry by MapPreview.cardRetry.collectAsStateWithLifecycle()
    val lockState by MapController.mapLockState.collectAsStateWithLifecycle()
    val pausedForLock = lockState != MapController.LockState.NORMAL
    Box(modifier.background(Color(0xFF1B2637)),
        contentAlignment = AbsoluteAlignment.TopLeft) {
        // The desktop stays mounted behind Apps and Settings. Give a new map its own
        // texture and input binding, but retain both through lock and pane changes.
        val session = MapApps.launchSessions.collectAsStateWithLifecycle().value
        key(session, themed) {
            MapPreviewView(Modifier.fillMaxSize(), themed = themed,
                desktopSession = session, viewport = viewport,
                interactive = interactive && !limited && !pausedForLock && cardRetry == null)
        }
        if (pausedForLock) {
            Box(Modifier.fillMaxSize().background(Color(0xFF1B2637)))
        } else if (provider?.needsNightShade(receiver.effectiveMapNight) == true) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .25f)))
        }
        // A covered map keeps its texture and lock mask, but must not take rotary focus.
        if (!interactive) return@Box
        val overlay = if (controls == null) Modifier.fillMaxSize() else Modifier.inSlot(controls)
        if (MapGuidanceLayout.showOverlay(provider, pausedForLock)) {
            // Discard the old snapshot immediately when Auto falls back to the phone app.
            key(provider) {
                val guidance by produceState<NavigationCue?>(null) {
                    while (true) {
                        value = when {
                            provider == MapProvider.AMAP_AUTO -> io.github.hypercar.navigation.AmapAutoNavigation.snapshot()
                            io.github.hypercar.session.HyperCarRepo.mapNavigationAllowed ->
                                AmapLinkNavigation.snapshot() ?: AmapNavigation.snapshot()
                            else -> null
                        }
                        delay(500)
                    }
                }
                guidance?.takeIf { it.state == 1 }?.let {
                    MapGuidanceOverlay(it, overlay)
                }
            }
        }
        val frozen by MapPreview.keyboardFrozen.collectAsStateWithLifecycle()
        val message = when (lockState) {
            MapController.LockState.NORMAL -> status?.localized().orEmpty()
            MapController.LockState.LOCKED -> carString(R.string.car_map_locked)
            MapController.LockState.RECOVERING -> carString(R.string.car_map_recovering)
            MapController.LockState.RETRY -> carString(R.string.car_map_retry_needed)
        }
        if (onFullscreen != null && !limited && !pausedForLock && message.isEmpty() && cardRetry == null && frozen == null) {
            // Keep single tap, double-tap zoom, drag and pinch on the live map native.
            Box(overlay, contentAlignment = AbsoluteAlignment.BottomRight) {
                IconButton(onClick = onFullscreen, modifier = Modifier.padding(10.dp).size(48.dp)
                    .carGlass(14.dp, CarGlass.Popup)) {
                    Icon(Icons.Rounded.Fullscreen, carString(R.string.car_map_fullscreen), tint = CarInk)
                }
            }
        }
        if (!limited && message.isEmpty() && frozen != null && frozen === MapPreview.currentProjectionOutput()) {
            Box(overlay, contentAlignment = Alignment.TopCenter) {
                Text(carString(R.string.car_map_keyboard_frozen),
                    Modifier.padding(8.dp).carGlass(14.dp, CarGlass.Popup).padding(12.dp),
                    color = CarInk, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        if (message.isNotEmpty()) {
            Box(overlay, contentAlignment = Alignment.Center) {
                val compact = controls != null && controls.height < 210 * LocalDensity.current.density
                Column(Modifier.carGlass(18.dp, CarGlass.Popup).padding(if (compact) 12.dp else 22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    if (!compact) {
                        Icon(Icons.Rounded.Navigation, null, tint = CarAccent, modifier = Modifier.size(40.dp))
                        Spacer(Modifier.height(12.dp))
                    }
                    // Measure the action before the message, even for long translated text.
                    Text(message, if (controls == null) Modifier else Modifier.weight(1f, fill = false),
                        color = CarInk, fontSize = 15.sp,
                        overflow = TextOverflow.Ellipsis)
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

@Composable
private fun MusicCardLyrics(lyric: MusicLyric?, playing: Boolean, ink: Color) {
    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds(), contentAlignment = Alignment.Center) {
        if (lyric == null) {
            Text(carString(if (playing) R.string.car_no_lyrics else R.string.car_music_paused),
                color = ink.copy(alpha = .76f), fontSize = 16.sp, maxLines = 1)
            return@BoxWithConstraints
        }
        val density = LocalDensity.current
        val heightSp = with(density) { maxHeight.toSp().value }
        val base = (heightSp / 7.6f).coerceIn(1f, 16f)
        val large = base * 1.42f
        val style = LocalTextStyle.current
        val measurer = androidx.compose.ui.text.rememberTextMeasurer(cacheSize = 12)
        fun fittedSize(text: String, preferred: Float, minimum: Float, weight: FontWeight): Float {
            if (text.isEmpty()) return preferred
            val width = measurer.measure(text, style.copy(fontSize = preferred.sp, fontWeight = weight),
                softWrap = false, maxLines = 1).size.width
            return (preferred * constraints.maxWidth * .985f / width.coerceAtLeast(1)).coerceIn(minimum, preferred)
        }
        val highlight = fittedSize(lyric.text, large, base * 1.04f, FontWeight.Bold)
        val normal = minOf(base, highlight * .86f)
        val dark = CarDark
        val inkBrush = remember(dark) {
            Brush.horizontalGradient(if (dark) listOf(Color(0xFFBCF4FF), White, Color(0xFFD9E7FF))
                else listOf(Color(0xFF094456), Color(0xFF101B35), Color(0xFF223967)))
        }
        // Only scroll consecutive cues. A seek, new player or changed track
        // replaces the window immediately, without drawing the outgoing text.
        var previous by remember { mutableStateOf<MusicLyric>(lyric) }
        val fromBreak = remember(lyric) { previous.interlude }
        val remaining = remember(lyric) { Animatable(if (lyric.follows(previous)) 1f else 0f) }
        LaunchedEffect(lyric) {
            previous = lyric
            if (remaining.value > 0f) remaining.animateTo(0f, tween(260))
        }
        Column(Modifier.fillMaxSize()) {
            lyric.lines.forEachIndexed { index, line ->
                val current = index == 2
                val size = if (current) highlight else fittedSize(line, normal, base * .82f, FontWeight.Medium)
                val alpha = when (index) {
                    2 -> if (lyric.interlude) .80f else 1f
                    1, 3 -> .88f
                    else -> .74f
                }
                val rowWeight = if (current) 1.4f else 1f
                val initialAlpha = when (index) {
                    0, 2 -> .88f
                    1 -> if (fromBreak) .80f else 1f
                    3 -> .74f
                    else -> 0f
                }
                val tinted = current && !lyric.interlude
                Box(Modifier.fillMaxWidth().weight(rowWeight).graphicsLayer {
                    val t = remaining.value
                    // Neighbouring row centres are 1.2 ordinary rows apart at the highlight.
                    translationY = this.size.height / rowWeight * (if (index in 1..2) 1.2f else 1f) * t
                    this.alpha = alpha + (initialAlpha - alpha) * t
                    val scale = when (index) {
                        2 -> 1f - .22f * t
                        1 -> 1f + .12f * t
                        else -> 1f
                    }
                    scaleX = scale
                    scaleY = scale
                }, contentAlignment = Alignment.Center) {
                    if (tinted) {
                        Spacer(Modifier.matchParentSize().graphicsLayer {
                            scaleX = 1f - remaining.value * .48f
                        }.lyricWash(dark))
                    }
                    val lineStyle = style.copy(color = ink, fontSize = size.sp, lineHeight = (size * 1.2f).sp,
                        fontWeight = if (current) FontWeight.Bold else FontWeight.Medium,
                        textAlign = TextAlign.Center)
                    BasicText(line, style = if (tinted) lineStyle.copy(brush = inkBrush) else lineStyle,
                        maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

internal enum class ProjectedCardToolbar(val insetDp: Int) {
    NONE(0), INLINE(44), FLOATING(0);

    companion object {
        fun forApp(pkg: String, automatic: Boolean) = when {
            automatic -> NONE
            ShortVideoApps.isSupported(pkg) -> FLOATING
            else -> INLINE
        }
    }
}

@Composable
internal fun ProjectedCardFrame(
    owner: Any,
    app: MusicApps.Entry,
    automatic: Boolean,
    limits: UiLimits,
    picker: Boolean,
    pickerButton: FocusRequester,
    onOpenPicker: () -> Unit,
    onExpand: (() -> Unit)?,
    onClose: () -> Unit,
    content: @Composable (hideVideo: Boolean) -> Unit,
) = key(owner) {
    // Retire in-flight toolbar gestures with the old texture, even on a same-app reconnect.
    val toolbar = ProjectedCardToolbar.forApp(app.packageName, automatic)
    val floating = toolbar == ProjectedCardToolbar.FLOATING
    val hideVideo = limits.restrictsVideo(app.packageName, inMusicCard = true)
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        // The texture and its inverse input mapping must see the same full card, even
        // while limitedUI obscures the video and retains the audio surface.
        Box(Modifier.fillMaxSize().padding(top = toolbar.insetDp.dp)) { content(hideVideo) }
        if (toolbar == ProjectedCardToolbar.NONE) return@Box
        if (floating) {
            val shade = remember {
                Brush.verticalGradient(0f to Color(0xC4000000), .42f to Color(0x92000000), 1f to Color.Transparent)
            }
            Box(Modifier.fillMaxWidth().height(72.dp).background(shade))
        }
        Row(Modifier.fillMaxWidth().height(if (floating) 48.dp else toolbar.insetDp.dp),
            verticalAlignment = Alignment.CenterVertically) {
            // Only the controls participate in hit testing. The unoccupied title
            // space and the gradient leave the original gesture with the TextureView.
            Box(Modifier.weight(1f).padding(end = if (floating) 16.dp else 0.dp)) {
                val switchWidth = if (floating) Modifier.widthIn(min = 48.dp, max = 152.dp) else Modifier.fillMaxWidth()
                val switchLabel = if (floating) R.string.car_switch_projected_app else R.string.car_switch_music_source
                Row(
                    switchWidth.fillMaxHeight().focusRequester(pickerButton)
                        .clickable(enabled = !limits.musicLists, onClickLabel = carString(switchLabel), onClick = onOpenPicker)
                        .padding(start = 12.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    app.icon?.let {
                        Image(it.asImageBitmap(), null, Modifier.size(24.dp).clip(CircleShape))
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(app.label, color = White, fontSize = 13.sp, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    if (!limits.musicLists) Icon(Icons.Rounded.ExpandMore, null, tint = White, modifier = Modifier.size(18.dp))
                }
            }
            if (onExpand != null) IconButton(onClick = onExpand, enabled = !picker && !limits.nonMusicLists && !hideVideo) {
                Icon(Icons.Rounded.OpenInFull, carString(R.string.car_expand_projected_app), tint = White,
                    modifier = Modifier.size(20.dp))
            }
            IconButton(onClick = onClose) {
                Icon(Icons.Rounded.Close, carString(R.string.car_close_app_page), tint = White)
            }
        }
    }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun MusicCard(
    homeSession: Long,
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
    appearance: WidgetBox? = null,
    compact: Boolean = false,
    lyricsHosted: Boolean = false,
    projectedApp: MusicApps.Entry? = null,
    projection: MediaCardProjection? = null,
    autoProjected: Boolean = false,
    onCloseProjection: () -> Unit = {},
    onExpandProjection: (() -> Unit)? = null,
    onOpenApp: (() -> Unit)? = null,
    onSelectApp: (MusicApps.Entry) -> Unit,
) {
    val context = LocalContext.current
    val pickerButton = remember { FocusRequester() }
    val inputMode = LocalInputModeManager.current
    val closePicker = {
        onClosePicker()
        if (!autoProjected && inputMode.inputMode == InputMode.Keyboard) pickerButton.requestFocus()
        Unit
    }
    val collapsed = LocalPaneCollapsed.current
    androidx.activity.compose.BackHandler(enabled = !collapsed && picker && !limits.musicLists, onBack = closePicker)
    val themeDark = CarDark
    val projecting = projectedApp != null && projection != null
    var expanded by remember(displayedPackage, limits.musicLists, projecting) { mutableStateOf(false) }
    // Drop native lyric subscriptions and animations after the exit slide. Keep the
    // expanded preference above this boundary and never detach an app's TextureView.
    if (!keepPaneContent(LocalPaneHidden.current, projecting)) return
    val session = music.mediaDetails.sessionRevision
    val track = music.mediaDetails.trackRevision
    val cardOwner = remember(homeSession, session) { MusicCardOwner(homeSession, session) }
    val showLyrics = expanded && music.available && !limits.musicLists && !projecting
    val data = DesktopMedia(music)
    val cover = data.cover
    val style = LocalDesktopStyle.current
    val insetArt = LocalDesktopPack.current?.insetCover ?: (style == DesktopStyle.MINIMAL)
    val fullArt = cover.takeUnless { insetArt }
    val corner = style.radius(22.dp)
    val frame = when {
        appearance != null -> modifier.widgetSurface(appearance, frameOnly = projecting || fullArt != null)
        projecting -> modifier.clip(CardShape)
        fullArt != null -> modifier.clip(RoundedCornerShape(corner))
            .then(if (style == DesktopStyle.CRYSTAL) Modifier.prismEdge(corner) else Modifier)
        else -> modifier.carGlass(22.dp, CarGlass.Page)
    }
    Box(frame) {
      if (projectedApp != null && projection != null) {
        ProjectedCardFrame(projection, projectedApp, autoProjected, limits, picker, pickerButton, onOpenPicker,
            onExpandProjection, onCloseProjection) { hideVideo ->
            BoxWithConstraints(Modifier.fillMaxSize()) {
                // A fresh texture keeps an old-size buffer from flashing when the card is resized.
                val cardDensity = LocalDensity.current.density
                key(constraints.maxWidth, constraints.maxHeight, cardDensity) {
                    ProjectedMediaPanel(projection, Modifier.fillMaxSize(), interactive = !picker,
                        hideVideo = hideVideo, showClose = autoProjected && hideVideo,
                        musicCardDensity = cardDensity, onClose = onCloseProjection)
                }
            }
        }
      } else {
        val etched = fullArt != null && !showLyrics
        val contrast = MusicCardBackdrop(fullArt, music.artworkGeneration, showLyrics, themeDark)
        val dark = if (etched) contrast.detailsDark else themeDark
        val headerDark = if (etched) contrast.headerDark else themeDark
        val ink = if (insetArt) CarInk else if (dark) White else Color(0xFF1B1730)
        val sub = if (insetArt) CarMuted else if (dark) White.copy(alpha = .90f) else Color(0xFF39344B)
        val headerInk = if (insetArt) CarInk else if (headerDark) White else Color(0xFF1B1730)
        val trackStyle = trackTextStyle(etched, dark)
        Column(Modifier.fillMaxSize().padding(MusicCardSpace.padding(compact).dp)) {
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
                Box(Modifier.size(28.dp).clip(CircleShape)
                    .then(if (etched) Modifier else Modifier.background(White.copy(alpha = .92f))),
                    contentAlignment = Alignment.Center) {
                    if (appIcon != null) {
                        Image(appIcon.asImageBitmap(), null, Modifier.fillMaxSize().clip(CircleShape),
                            contentScale = ContentScale.Crop)
                    } else {
                        Icon(Icons.Rounded.MusicNote, null, tint = if (etched) headerInk else Color(0xFF7461D9), modifier = Modifier.size(18.dp))
                    }
                }
                Spacer(Modifier.width(8.dp))
                Text(appLabel, style = trackTextStyle(etched, headerDark), color = headerInk, fontSize = 12.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (!limits.musicLists) Icon(Icons.Rounded.ExpandMore, null, tint = headerInk.copy(alpha = .85f), modifier = Modifier.size(18.dp))
                if (music.playing) Icon(Icons.Rounded.GraphicEq, carString(R.string.car_playing), tint = headerInk, modifier = Modifier.size(22.dp))
            }
            val toggle = if (music.available && !picker && !limits.musicLists) {
                val interaction = remember { MutableInteractionSource() }
                val focused by interaction.collectIsFocusedAsState()
                val outline = if (focused && inputMode.inputMode == InputMode.Keyboard)
                    Modifier.border(1.dp, ink.copy(alpha = .55f), RoundedCornerShape(14.dp)) else Modifier
                outline.clickable(interactionSource = interaction, indication = null,
                    onClickLabel = carString(if (showLyrics) R.string.car_show_track else R.string.car_show_lyrics)
                ) { expanded = !expanded }
            } else Modifier
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f).then(toggle), contentAlignment = Alignment.BottomStart) {
                val layout = appearance?.coverLayout ?: CoverLayout()
                val inlineLyrics = layout.wantsLyrics && music.available && !limits.musicLists && !limits.nonMusicLists && !picker
                val active = if (showLyrics || inlineLyrics) {
                    if (!lyricsHosted) DesktopLyricSubscription(music)
                    val lyric by MusicBridge.lyric.collectAsStateWithLifecycle()
                    data.line(lyric)
                } else null
                if (showLyrics) {
                    if (layout.showHeader(maxHeight.value) && music.title.isNotBlank()) {
                        Column(Modifier.fillMaxSize()) {
                            Text(music.songLabel(), Modifier.fillMaxWidth().padding(bottom = 4.dp),
                                color = ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                                maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                            Box(Modifier.weight(1f)) { MusicCardLyrics(active, music.playing, ink) }
                        }
                    } else MusicCardLyrics(active, music.playing, ink)
                } else {
                    val centered = layout.centered(insetArt)

                    // Measure the area left by the app header and playback controls.
                    val requested = layout.size.takeIf { it > 0 }?.dp
                    val inlineCover = appearance != null && layout.inline(maxHeight.value)
                    val inlineSide = minOf(maxHeight, maxWidth * .4f, requested ?: (maxHeight * .82f).coerceIn(46.dp, 108.dp))
                    val placement = when {
                        !insetArt || !inlineCover || layout.vertical == "bottom" -> Arrangement.Bottom
                        layout.vertical == "top" -> Arrangement.Top
                        else -> Arrangement.Center
                    }
                    Column(Modifier.fillMaxSize(), verticalArrangement = placement) {
                        if (!inlineCover && insetArt && cover != null && !music.artworkPending) {
                            val image = remember(cover, music.artworkGeneration) { cover.asImageBitmap() }
                            Box(Modifier.fillMaxWidth().weight(1f).padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                                Image(image, null, Modifier.then(if (layout.size > 0) Modifier.sizeIn(maxWidth = layout.size.dp,
                                    maxHeight = layout.size.dp) else Modifier).aspectRatio(1f).clip(RoundedCornerShape(12.dp)),
                                    contentScale = ContentScale.Crop)
                            }
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = if (centered) Arrangement.Center else Arrangement.Start) {
                            if (inlineCover && insetArt && (layout.coverPosition == "left" || cover != null && !music.artworkPending)) {
                                Box(Modifier.size(inlineSide).clip(RoundedCornerShape(9.dp))) {
                                    if (cover != null && !music.artworkPending) {
                                        val image = remember(cover, music.artworkGeneration) { cover.asImageBitmap() }
                                        Image(image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                                    }
                                }
                                Spacer(Modifier.width(8.dp))
                            }
                            Column(Modifier.weight(1f, fill = layout.independent || !centered),
                                horizontalAlignment = if (centered) Alignment.CenterHorizontally else Alignment.Start) {
                                val title = music.title.ifBlank { carString(R.string.car_music_idle) }
                                val artist = music.artist.ifBlank {
                                    carString(if (music.available) R.string.car_select_track else R.string.car_connect_music)
                                }
                                val (first, second) = layout.trackLines(title, artist, active, music)
                                TrackLabel(first, trackStyle, ink, 21.sp, etched, dark, FontWeight.SemiBold)
                                Spacer(Modifier.height(4.dp))
                                TrackLabel(second, trackStyle, sub, 13.sp, etched, dark)
                            }

                            key(cardOwner, track) {
                                PlayerButton(if (music.liked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                                    if (music.liked) carString(R.string.car_unlike) else carString(R.string.car_like), 26,
                                    if (music.liked) Color(0xFFE65E79) else ink,
                                    enabled = music.canLike, touchSize = 44, etched = etched) {
                                    MusicBridge.toggleFavorite(cardOwner, track)
                                }
                            }
                        }
                    }
                }
            }
            if (music.available) {
                val seekable = music.canDragProgress(picker, limits)
                // Keep the pending seek across lyric toggles, but never across songs.
                val lastPosition = remember(cardOwner) { LastCardPosition() }
                var pending by remember(cardOwner, track) {
                    mutableStateOf(lastPosition.onTrackChange(music.positionAnchor))
                }
                SideEffect { lastPosition.anchor = music.positionAnchor }
                val waiting = pending?.takeUnless { it.confirmed(music.positionAnchor, music.positionMs, music.durationMs) }
                if (waiting != null) {
                    LaunchedEffect(waiting) {
                        delay(1500)
                        if (pending === waiting) pending = null
                    }
                } else if (pending != null) {
                    SideEffect { pending = null }
                }
                var drag by remember(cardOwner, track, seekable) { mutableStateOf<Float?>(null) }
                val seek = if (seekable) Modifier.pointerInput(cardOwner, track) {
                    detectHorizontalDragGestures(
                        onDragEnd = {
                            drag?.let {
                                pending = CardProgressHold(it)
                                MusicBridge.seekFromLyrics(cardOwner, track, it)
                            }
                            drag = null
                        },
                        onDragCancel = { drag = null },
                    ) { change, _ -> drag = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f) }
                } else Modifier
                val position = drag?.let { music.lyricSeekPosition(session, track, it) }
                    ?: waiting?.position(music.durationMs) ?: music.positionMs
                val progress = if (position == music.positionMs) data.progress else if (music.durationMs > 0)
                    (position.toFloat() / music.durationMs).coerceIn(0f, 1f) else 0f
                val burning = music.playing && !picker && drag == null && waiting == null &&
                    music.durationMs > 0 && progress < 1f && !insetArt
                val played = if (appearance != null) CarAccent else if (style == DesktopStyle.LIQUID) ink.copy(alpha = .85f) else style.palette(dark).accent
                // Both pages share the full-width scrub area, including the time labels.
                Column(Modifier.fillMaxWidth().then(seek)) {
                    Canvas(Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 7.dp).height(4.dp)
                        .then(if (burning) Modifier.progressEmber(progress, panelLightPhase()) else Modifier)
                        .then(if (etched) Modifier.etchedTrack() else Modifier)) {
                        drawRoundRect(ink.copy(alpha = .18f), cornerRadius = androidx.compose.ui.geometry.CornerRadius(5f))
                        if (progress > 0) drawRoundRect(played,
                            size = androidx.compose.ui.geometry.Size(size.width * progress, size.height),
                            cornerRadius = androidx.compose.ui.geometry.CornerRadius(5f))
                    }
                    // The default Material line height can be much taller than the 10sp
                    // labels. Use the same time row as the two normal-scale previews.
                    val timeStyle = if (appearance == null) trackStyle else remember(trackStyle) {
                        trackStyle.copy(lineHeight = MusicCardSpace.TIME_LINE.sp)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TrackLabel(formatTime(position), timeStyle, sub, 10.sp, etched, dark)
                        TrackLabel(formatTime(music.durationMs), timeStyle, sub, 10.sp, etched, dark)
                    }
                    Spacer(Modifier.height(10.dp))
                }
                // Dispose an in-flight press when the displayed player changes.
                key(cardOwner) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically) {
                        PlayerButton(Icons.Rounded.SkipPrevious, carString(R.string.car_previous_track), 31, ink, touchSize = 44, etched = etched) {
                            MusicBridge.cardKey(cardOwner, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                        }
                        val filled = style == DesktopStyle.CRYSTAL
                        val action = if (music.playing) KeyEvent.KEYCODE_MEDIA_PAUSE else KeyEvent.KEYCODE_MEDIA_PLAY
                        PlayerButton(if (music.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            if (music.playing) carString(R.string.car_pause) else carString(R.string.car_play),
                            if (filled) 32 else 40, if (filled) CarBg else ink, touchSize = MusicCardSpace.CONTROLS,
                            etched = etched && !filled, fill = if (filled) CarAccent else Color.Transparent) {
                            MusicBridge.cardKey(cardOwner, action)
                        }
                        PlayerButton(Icons.Rounded.SkipNext, carString(R.string.car_next_track), 31, ink, touchSize = 44, etched = etched) {
                            MusicBridge.cardKey(cardOwner, KeyEvent.KEYCODE_MEDIA_NEXT)
                        }
                    }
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
                .background(headerInk.copy(alpha = .1f), CircleShape)) {
                Icon(Icons.Rounded.OpenInFull, carString(R.string.car_open_in_music_card), tint = headerInk, modifier = Modifier.size(20.dp))
            }
        }
      }
        if (!collapsed && picker && !limits.musicLists) {
            val ink = if (themeDark) White else Color(0xFF1B1730)
            val sub = if (themeDark) White.copy(alpha = .90f) else Color(0xFF39344B)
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
                    .carGlass(18.dp, CarGlass.Popup)
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 8.dp),
            ) {
                val pickerTitle = if (projectedApp != null && ShortVideoApps.isSupported(projectedApp.packageName))
                    R.string.car_switch_projected_app else R.string.car_switch_music_source
                Text(carString(pickerTitle), color = sub, fontSize = 12.sp,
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
private fun trackTextStyle(etched: Boolean, dark: Boolean): TextStyle {
    val style = LocalTextStyle.current
    if (!etched) return style
    val density = LocalDensity.current
    return remember(style, dark, density) {
        with(density) {
            style.copy(shadow = androidx.compose.ui.graphics.Shadow(
                if (dark) Color(0xCC000000) else Color(0xE6FFFFFF),
                Offset(0f, (if (dark) -.8f else .8f).dp.toPx()), 1.dp.toPx()
            ))
        }
    }
}

@Composable
private fun TrackLabel(
    text: String, style: TextStyle, color: Color, size: TextUnit,
    etched: Boolean, dark: Boolean, weight: FontWeight? = null,
) {
    Box {
        // The style's shadow supplies one edge. Keep the opposite edge out of accessibility.
        if (etched) {
            val edge = if (size == 21.sp) .8.dp else .55.dp
            Text(text, modifier = Modifier.offset(y = if (dark) edge else -edge).clearAndSetSemantics { },
                color = if (dark) White.copy(alpha = .55f) else Color(0x80051120),
                lineHeight = style.lineHeight,
                fontSize = size, fontWeight = weight, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(text, style = style, color = color, fontSize = size, fontWeight = weight,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

internal fun NowPlaying.canDragProgress(picker: Boolean, limits: UiLimits): Boolean =
    available && !picker && !limits.musicLists && mediaDetails.canSeek && durationMs > 0

internal class LastCardPosition {
    var anchor: MediaPlaybackPositionAnchor? = null

    fun onTrackChange(current: MediaPlaybackPositionAnchor?): CardProgressHold? =
        if (current != null && current == anchor) CardProgressHold(0f, current) else null
}

// Each release owns a separate timeout, including repeated seeks to the same point.
internal class CardProgressHold(private val fraction: Float, private val old: MediaPlaybackPositionAnchor? = null) {
    fun position(duration: Long) = (fraction.toDouble() * duration.coerceAtLeast(0)).toLong()

    fun confirmed(anchor: MediaPlaybackPositionAnchor?, positionMs: Long, duration: Long): Boolean =
        if (old != null) anchor != null && anchor != old
        else duration > 0 && kotlin.math.abs(positionMs - position(duration)) <= minOf(1000L, duration / 50)
}

private fun Modifier.progressEmber(progress: Float, phase: FloatState) = graphicsLayer().drawWithCache {
    val radius = 9.dp.toPx()
    val tail = minOf(size.width * progress, 23.dp.toPx())
    val glow = Brush.radialGradient(
        0f to Color(0xFFFFE299), .34f to Color(0xEFFF8C22), 1f to Color(0x00FF5400),
        center = Offset.Zero, radius = radius,
    )
    val trail = Brush.horizontalGradient(
        0f to Color(0x00FF5500), .68f to Color(0xFFFF792C), 1f to Color(0xFFFFDC72),
        startX = -tail.coerceAtLeast(1f), endX = 0f,
    )
    onDrawWithContent {
        drawContent()
        translate(size.width * progress, size.height / 2f) {
            val t = phase.floatValue
            val pulse = .5f + .5f * kotlin.math.sin(t * 2f * kotlin.math.PI.toFloat() * 29f)
            if (tail > 0f) drawLine(trail, Offset(-tail, 0f), Offset.Zero, size.height * .76f)
            drawCircle(glow, radius, Offset.Zero, alpha = .72f + .28f * pulse)
            drawCircle(Color(0xFFFFF9D9), (1.65f + .55f * pulse).dp.toPx(), Offset.Zero)
            repeat(3) { i ->
                val age = (t * 24f + i / 3f) % 1f
                val dx = if (i == 1) 4f else -4f - i * 2f
                drawCircle(Color(0xFFFFB341), (.95f - .45f * age).dp.toPx(),
                    Offset((dx * age).dp.toPx(), (-(6f + i) * age).dp.toPx()), 1f - age)
            }
        }
    }
}

private fun Modifier.etchedTrack() = drawWithCache {
    val groove = Brush.verticalGradient(
        0f to Color(0x99051120), .4f to Color.Transparent,
        .62f to Color.Transparent, 1f to Color(0xB3FFFFFF),
    )
    onDrawWithContent {
        drawContent()
        drawRoundRect(groove, cornerRadius = androidx.compose.ui.geometry.CornerRadius(5f))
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
    etched: Boolean = false,
    fill: Color = Color.Transparent,
    click: () -> Unit,
) {
    IconButton(onClick = click, enabled = enabled, modifier = Modifier.size(touchSize.dp).background(fill, CircleShape)) {
        if (enabled && etched) {
            Icon(icon, null, tint = Color(0xA0051120), modifier = Modifier.offset(y = (-.8).dp).size(size.dp))
            Icon(icon, null, tint = Color(0xBFFFFFFF), modifier = Modifier.offset(y = .8.dp).size(size.dp))
        }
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
    Box(modifier.fillMaxWidth().settingsSurface(22.dp, CarGlass.Page)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(28.dp)) {
            Text(carString(R.string.car_apps), color = CarInk, fontSize = 27.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(28.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(28.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                // **顺序（2026-10-31）**：自动获取的地图 → 自动获取的音乐 → 设置 → 关于 → 返回车机
                val session by MapApps.launchSessions.collectAsStateWithLifecycle()
                val installedMaps = remember(context, session) { MapApps.installed(context) }
                val selectedMap = session.resolve(CarUiSettings.defaultMap, installedMaps)
                installedMaps.forEach { provider ->
                    key(provider.id) {
                        val icon = remember(provider.packageName) {
                            MusicApps.iconFor(context, provider.packageName)
                        }
                        AppTile(bitmap = icon, fallback = Icons.Rounded.Navigation,
                            color = if (CarDark) Color(0xFF12B5D2) else CarAccent,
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
                            color = Color(0xFF465575), label = app.label,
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
 * 读不到信号时显示空柱和问号，已知零格时只显示空柱。
 */
@Composable
private fun NetworkIndicator(modifier: Modifier, signal: DockSignal) {
    val ink = CarInk
    DockStatusItem(modifier, signal.label, 18.sp) { icon ->
        Canvas(icon) {
            val bars = 4
            val gap = size.width * .1f
            val barW = (size.width - gap * (bars - 1)) / bars
            for (i in 0 until bars) {
                val h = size.height * (0.32f + 0.22f * i)
                drawRoundRect(
                    color = ink.copy(alpha = if (i < signal.level) .9f else .22f),
                    topLeft = Offset(i * (barW + gap), size.height - h),
                    size = androidx.compose.ui.geometry.Size(barW, h),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(1.5f),
                )
            }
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
    val themed = LocalMenuLook.current != null
    Column(Modifier.width(104.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            // 有系统图标时不铺底色：Adaptive Icon 边缘透明，底色会透出来变成"外框"
            Modifier.size(88.dp).carGlassFrame(22.dp, gloss = true)
                .background(if (bitmap != null) Color.Transparent else if (themed) CarAccent else color)
                .clickable(onClickLabel = onClickLabel, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            if (bitmap != null) {
                Image(bitmap.asImageBitmap(), label, Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop)
            } else {
                Icon(icon ?: fallback ?: Icons.Rounded.MusicNote, label, tint = if (themed && CarDark) Color.Black else White,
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

internal fun mediaProjectionKey(launch: MediaProjectionLaunch?, autoApp: MusicApps.Entry?): Any? {
    val pkg = launch?.app?.packageName ?: return autoApp?.packageName
    return if (MusicApps.isKnownPlayer(pkg)) pkg else launch
}

internal data class MediaProjectionSelection(val launch: MediaProjectionLaunch, val inMusicCard: Boolean) {
    val app get() = launch.app

    fun moveToPane(inMusicCard: Boolean, limits: UiLimits, dialer: String?): MediaProjectionSelection? =
        if (this.inMusicCard == inMusicCard || limits.musicLists || limits.nonMusicLists ||
            !limits.allowsProjection(app.packageName, dialer)) null
        else copy(inMusicCard = inMusicCard)
}

private class MediaProjectionTextureView(
    context: android.content.Context,
    private val projection: MediaCardProjection,
    musicCardDensity: Float?,
    onFrame: (android.graphics.SurfaceTexture?) -> Unit,
) : android.view.TextureView(context) {
    private val binding = projection.bindView()
    val pane = MediaPaneVisibility()
    private var viewport: MediaCardProjection.WindowViewport? = null
    private var mapping: MediaCardProjection.WindowMapping? = null

    fun updateViewport(window: MediaCardProjection.WindowViewport?, interactive: Boolean) {
        val texture = surfaceTexture?.takeIf(binding::owns)
        val live = texture?.let { projection.readyViewport(it, window) }
        val enable = interactive && live != null
        if (isEnabled && !enable && texture != null) projection.cancelTouch()
        isEnabled = enable
        if (live === viewport) return
        viewport = live
        applyMapping()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyMapping()
    }

    private fun applyMapping() {
        val next = viewport?.mapping(width, height)
        if (isEnabled && next == null && mapping != null && surfaceTexture?.let(binding::owns) == true) {
            projection.cancelTouch()
        }
        val transform = android.graphics.Matrix()
        if (next != null) {
            transform.setScale(next.scaleX, next.scaleY)
            transform.postTranslate(next.offsetX, next.offsetY)
        }
        clipBounds = next?.target?.let { android.graphics.Rect(it.left, it.top, it.right, it.bottom) }
        setTransform(transform)
        mapping = next
    }

    init {
        setOnTouchListener { _, event ->
            val applied = mapping
            if (applied != null) surfaceTexture?.takeIf(binding::owns)?.let {
                projection.touch(it, event, applied)
            }
            true
        }
        surfaceTextureListener = object : SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(texture: android.graphics.SurfaceTexture, width: Int, height: Int) {
                if (binding.attach(texture) && projection.show(texture, width, height, musicCardDensity, pane)) {
                    pane.lastFrameAt = -1L
                    onFrame(null)
                }
            }

            override fun onSurfaceTextureSizeChanged(texture: android.graphics.SurfaceTexture, width: Int, height: Int) {
                if (binding.owns(texture) && projection.show(texture, width, height, musicCardDensity, pane)) {
                    pane.lastFrameAt = -1L
                    onFrame(null)
                }
            }

            override fun onSurfaceTextureDestroyed(texture: android.graphics.SurfaceTexture): Boolean {
                if (binding.owns(texture)) {
                    binding.detach(texture)
                    onFrame(null)
                }
                return !projection.retainTextureOnDestroy(texture)
            }

            override fun onSurfaceTextureUpdated(texture: android.graphics.SurfaceTexture) {
                if (binding.owns(texture)) {
                    pane.lastFrameAt = android.os.SystemClock.uptimeMillis()
                    onFrame(texture)
                }
            }
        }
    }

    fun release() {
        pane.show(false)
        binding.release()
        viewport = null
        mapping = null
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
    hideVideo: Boolean = false,
    musicCardDensity: Float? = null,
    onClose: () -> Unit,
) {
    val inMusicCard = musicCardDensity != null
    val error by projection.error.collectAsStateWithLifecycle()
    val viewport by projection.windowViewport.collectAsStateWithLifecycle()
    var updatedTexture by remember { mutableStateOf<android.graphics.SurfaceTexture?>(null) }
    // A shell reply may beat the first image, including when the new app is fullscreen.
    val readyWindow = projection.readyViewport(updatedTexture, viewport)
    val settlingWindow = (inMusicCard || projection.stabilizeExpandedWindow || projection.waitForPlayerBounds) &&
        readyWindow == null
    val allowInput = interactive && !hideVideo && !LocalPaneCollapsed.current
    // A retained video surface may be consuming audio only. Conversely the first frame
    // cannot be a visibility prerequisite: an OFF display might never produce one.
    val visiblePane = allowInput && !LocalPaneHidden.current && error == null
    DisposableEffect(projection, readyWindow, allowInput, error) {
        val release = projection.bindVideoKeys(readyWindow, allowInput && error == null)
        onDispose { release() }
    }
    Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { context ->
                MediaProjectionTextureView(context, projection, musicCardDensity) { texture ->
                    updatedTexture = texture
                }
            },
            update = {
                it.pane.show(visiblePane)
                val interactiveNow = allowInput && readyWindow != null && error == null
                it.updateViewport(readyWindow, interactiveNow)
            },
            onRelease = MediaProjectionTextureView::release,
        )
        if (settlingWindow) Box(Modifier.matchParentSize().background(Color.Black))
        if (inMusicCard && settlingWindow && error == null) {
            CircularProgressIndicator(Modifier.size(28.dp), color = White, strokeWidth = 2.dp)
        }
        error?.let { Text(carString(it), color = White, textAlign = TextAlign.Center, modifier = Modifier.padding(18.dp)) }
        // Keep the original TextureView consuming buffers. Replacing its surface can pause playback.
        if (hideVideo) Box(Modifier.matchParentSize().background(Color.Black), contentAlignment = Alignment.Center) {
            Text(carString(R.string.car_video_audio_hidden), color = White, textAlign = TextAlign.Center,
                modifier = Modifier.padding(16.dp))
        }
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
private fun ReceiverPhonePage(modifier: Modifier, dialer: String?, limited: Boolean, session: Long, close: () -> Unit) {
    val context = LocalContext.current
    if (dialer.isNullOrBlank() || limited) {
        Box(modifier.carGlass(22.dp, CarGlass.Page), contentAlignment = Alignment.Center) {
            Text(if (limited) carString(R.string.car_phone_input_limited) else carString(R.string.car_no_dialer), color = CarInk)
        }
        return
    }
    val home = LocalMediaHome.current ?: return
    val projection = remember(context, dialer, home, session) { MediaCardProjection(context, dialer, dialer, home, session) }
    DisposableEffect(projection) { onDispose { projection.dispose() } }
    key(projection) { ProjectedMediaPanel(projection, modifier, onClose = close) }
}
