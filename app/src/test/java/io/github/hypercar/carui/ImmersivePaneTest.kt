package io.github.hypercar.carui

import android.graphics.HardwareRenderer
import androidx.compose.ui.geometry.Offset
import org.junit.Assert.*
import org.junit.Test

class ImmersivePaneTest {
    @Test fun clockReservationRejectsUnisolatedAndRetiredDisplaysBeforePublication() {
        val released = mutableListOf<Int>()
        fun reserve(result: String, current: Boolean = true) =
            MapPreview.ProjectionDisplay.fromShell(7, result).reserveClock(current) { released += it }

        assertNull(reserve("ERR create failed"))
        assertNull(reserve("OK id=0 flags=0x5c4b"))
        assertNull(reserve("OK id=11 flags=0x444b rejected=[0x5c4b=denied]"))
        assertNull(reserve("OK id=12 flags=0x5c4b", current = false))
        assertNull(reserve("OK id=13", current = false))
        assertEquals(14, reserve("OK id=14 flags=0x5c4b"))
        assertEquals(listOf(11, 12, 13), released)
    }

    @Test fun rendererOnlyConfirmsSubmittedFramesAndFatalFlagsWinOverDrops() {
        val dropped = HardwareRenderer.SYNC_FRAME_DROPPED
        val redraw = HardwareRenderer.SYNC_REDRAW_REQUESTED
        assertEquals(HomeDrawResult.DROPPED, homeDrawResult(dropped))
        assertEquals(HomeDrawResult.DROPPED, homeDrawResult(dropped or redraw))
        assertEquals(HomeDrawResult.SUBMITTED, homeDrawResult(HardwareRenderer.SYNC_OK))
        assertEquals(HomeDrawResult.SUBMITTED, homeDrawResult(redraw))
        for (lost in listOf(HardwareRenderer.SYNC_CONTEXT_IS_STOPPED, HardwareRenderer.SYNC_LOST_SURFACE_REWARD_IF_FOUND)) {
            assertEquals(HomeDrawResult.LOST, homeDrawResult(lost))
            assertEquals(HomeDrawResult.LOST, homeDrawResult(lost or redraw or dropped))
        }
    }

    @Test fun lockedDirectHomeRequiresItsCurrentPoweredMapClock() {
        var powered = true
        fun ready(clock: Int?, map: Int?) = LockedFrameCheck.directReady(clock, map) {
            assertEquals(95, it)
            powered
        }
        assertTrue(ready(95, 95))
        assertFalse(ready(null, 95))
        assertFalse(ready(94, 95))
        assertFalse(ready(95, null))
        assertFalse(ready(0, 0))
        assertFalse(ready(-2, -2))
        powered = false
        assertFalse(ready(95, 95))
    }

    @Test fun retainedClockRequiresTheOriginalCreationFlags() {
        fun retained(flags: String) = MapPreview.ProjectionDisplay.fromShell(8,
            "OK id=95 ${flags}width=2552 height=800 dpi=240")
        val screen = retained("flags=0x5c4b ")
        assertEquals(95, screen.id)
        assertEquals(240, screen.dpi)
        assertTrue(screen.isolated)
        assertTrue(retained("flags=0x4c4b ").isolated)
        assertFalse(retained("flags=0x444b ").isolated)
        assertFalse(retained("").isolated)
    }

    @Test fun failedUcarLayoutChangeRetainsOnlyTheOriginalTask() {
        val original = MapPreview.ProjectionDisplay(8, 95)
        assertTrue(original.retainsAmapTask(original, MapProvider.AMAP, true))
        assertFalse(original.retainsAmapTask(MapPreview.ProjectionDisplay(9, 95), MapProvider.AMAP, true))
        assertFalse(original.retainsAmapTask(MapPreview.ProjectionDisplay(8, 96), MapProvider.AMAP, true))
        assertFalse(original.retainsAmapTask(original, MapProvider.AMAP_AUTO, true))
        assertFalse(original.retainsAmapTask(original, MapProvider.AMAP, false))
        val missing = MapPreview.ProjectionDisplay(8, -1)
        assertFalse(missing.retainsAmapTask(missing, MapProvider.AMAP, true))
    }

    @Test fun hiddenNativePaneDropsWorkWithoutDetachingAppTextures() {
        assertTrue(keepPaneContent(hidden = false, projecting = false))
        assertFalse(keepPaneContent(hidden = true, projecting = false))
        assertTrue(keepPaneContent(hidden = true, projecting = true))
        assertTrue(keepPaneContent(hidden = false, projecting = true))
    }

    @Test fun navigationMusicDragIsBoundedAndRestoresRelativeToNewMapSize() {
        val area = NavigationCardTravel(800, 200, 60)
        assertEquals(Offset(740f, 200f), area.restore(null))
        assertEquals(Offset(740f, 200f), area.restore(MapButtonPosition(Float.NaN, .5f)))
        val dragged = area.move(area.restore(null), Offset(-540f, -50f))
        val saved = area.save(dragged, null)
        assertEquals(MapButtonPosition(.25f, .75f), saved)
        assertEquals(Offset(100f, 300f), NavigationCardTravel(400, 400, 50).restore(saved))
        assertEquals(Offset.Zero, area.move(dragged, Offset(-2000f, -500f)))
        assertEquals(Offset(800f, 200f), area.move(dragged, Offset(2000f, 500f)))
        assertEquals(Offset(0f, 200f), area.restore(MapButtonPosition(-2f, 3f)))
    }

    @Test fun narrowMapRetainsTheSavedAxisWhenThereIsNoRoomToDragIt() {
        val area = NavigationCardTravel(0, 100, 50)
        val saved = MapButtonPosition(.75f, .5f)
        val moved = area.move(area.restore(saved), Offset(80f, -25f))
        assertEquals(Offset(0f, 25f), moved)
        assertEquals(MapButtonPosition(.75f, .25f), area.save(moved, saved))
        assertEquals(Offset.Zero, NavigationCardTravel(0, 0, 50).restore(null))
    }

    @Test fun navigationFoldsOnlyNativeMusicAndRespectsManualExpansionAcrossTrackChanges() {
        val fold = GuidanceFold()
        assertFalse(fold.collapsed(manual = false, nativeCard = true))
        fold.onPlayback()
        assertTrue(fold.collapsed(manual = false, nativeCard = true))
        assertFalse(fold.collapsed(manual = false, nativeCard = false))
        fold.onUserAction()
        fold.onPlayback()
        assertFalse(fold.collapsed(manual = false, nativeCard = true))
        assertTrue(fold.collapsed(manual = true, nativeCard = true))
        val next = GuidanceFold()
        next.onPlayback()
        assertTrue(next.collapsed(manual = false, nativeCard = true))
        assertFalse(fold.collapsed(manual = false, nativeCard = true))
    }

    @Test fun cruiseBadgeFollowsCollapseAndPlaybackInEitherOrderWithoutGuidance() {
        val track = NowPlaying(available = true, playing = true, title = "Song", packageName = "com.tencent.qqmusic")
        val paused = track.copy(playing = false)
        fun NowPlaying.badge(folded: Boolean) = showMusicBadge(true, true, folded, null)
        assertFalse(track.badge(false))
        assertTrue(track.badge(true))
        assertFalse(paused.badge(true))
        assertTrue(track.copy(title = "Next").badge(true))
        assertFalse(track.badge(false))
        assertFalse(track.showMusicBadge(false, true, true, null))
        assertFalse(track.showMusicBadge(true, false, true, null))
    }

    @Test fun collapsedProjectionOnlyShowsThePlayingMusicApp() {
        val track = NowPlaying(available = true, playing = true, title = "Song", packageName = "com.tencent.qqmusic")
        assertTrue(track.showMusicBadge(true, true, true, track.packageName))
        assertFalse(track.showMusicBadge(true, true, true, "com.netease.cloudmusic"))
        assertFalse(track.copy(packageName = "video").showMusicBadge(true, true, true, "video"))
    }

    @Test fun navigationBadgeRequiresAPlayingTrackFromTheCurrentSession() {
        val track = NowPlaying(available = true, playing = true, title = "Song", packageName = "player")
        assertTrue(track.hasNavigationTrack())
        assertFalse(track.copy(playing = false).hasNavigationTrack())
        assertFalse(track.copy(available = false).hasNavigationTrack())
        assertFalse(track.copy(title = " ").hasNavigationTrack())
        assertFalse(track.copy(packageName = "").hasNavigationTrack())
        assertFalse(NowPlaying().hasNavigationTrack())
    }

    @Test fun lateTextureFromTheFirstPhoneMapCannotReplaceTheReturningPhoneMap() {
        val instrument = InstrumentMapSource()
        val cards = MapCardTargets<Any>(instrument)
        val old = Any()
        val first = MapApps.launchSession
        val initial = checkNotNull(cards.show(old, 2552, 800, false, first))
        assertTrue(cards.install(initial))
        initial.frames.record(50) { 0L }
        assertTrue(cards.readyForTouch(old, 2552, 800))
        MapApps.resetLaunchSession()
        assertFalse(cards.readyForTouch(old, 2552, 800))
        val auto = checkNotNull(cards.show(Any(), 2552, 800, false, MapApps.launchSession))
        MapApps.resetLaunchSession()
        assertFalse(cards.install(auto))
        val latest = checkNotNull(cards.show(Any(), 2552, 800, false, MapApps.launchSession))
        assertTrue(cards.install(latest))
        assertNull(cards.show(old, 2552, 800, false, first))
        cards.hide(old)
        assertFalse(cards.retire(old))
        assertFalse(cards.readyForTouch(latest.texture, 2552, 800))
        latest.frames.record(80) { 0L }
        assertTrue(cards.readyForTouch(latest.texture, 2552, 800))
        assertFalse(cards.readyForTouch(latest.texture, 1792, 701))
    }

    @Test fun instrumentKeepsTheCardTextureAndFullUcarCropThroughLockAndReconnect() {
        val source = InstrumentMapSource()
        source.bind(8, 2552, 800, MapPresentation.CARD, true, appLayout = MapPresentation.FULLSCREEN, displayDpi = 280) { true }
        val old = checkNotNull(source.current)
        source.setPausedForLock(true)
        assertNull(source.current)
        source.setPausedForLock(false)
        val unlocked = checkNotNull(source.current)
        source.renewProjection()
        assertEquals(0L, source.tryAcquire(old))
        assertEquals(0L, source.tryAcquire(unlocked))
        val current = checkNotNull(source.current)
        assertEquals(MapPresentation.CARD, current.presentation)
        assertTrue(current.hasGuidancePanel)
        assertEquals(280, current.phoneUCarDpi)
        source.bind(8, 1792, 701, MapPresentation.CARD, true, displayDpi = 280) { true }
        assertFalse(checkNotNull(source.current).hasGuidancePanel)
        assertNull(checkNotNull(source.current).phoneUCarDpi)
        source.bind(8, 1920, 720, MapPresentation.FULLSCREEN, true, MapProvider.AMAP_AUTO, displayDpi = 240) { true }
        assertNull(checkNotNull(source.current).phoneUCarDpi)
        source.bind(8, 1920, 720, MapPresentation.FULLSCREEN, true, displayDpi = 192) { true }
        assertEquals(192, checkNotNull(source.current).phoneUCarDpi)
    }

    @Test fun phoneMapGetsUcarControlsOnEveryDesktopWithoutChangingTheResetCommand() {
        val output = MapPresentation.CARD
        for (provider in MapProvider.entries) {
            assertEquals(MapPresentation.FULLSCREEN, MapPresentation.FULLSCREEN.nativeLayout(provider))
            if (provider != MapProvider.AMAP) assertEquals(output, output.nativeLayout(provider))
        }
        for (initial in listOf(true, false)) {
            val full = MapProvider.AMAP.carLaunchCommand(42, output.nativeLayout(MapProvider.AMAP), initial)
            assertTrue(full.contains("com.ucar.intent.category.UCAR "))
            assertTrue(full.contains("--ei screenMode 1 "))
            val preview = MapProvider.AMAP.carLaunchCommand(42, MapPresentation.CARD, initial)
            assertTrue(preview.contains("com.ucar.intent.category.MAP_PREVIEW "))
            assertTrue(preview.contains("--ei screenMode 2 "))
        }
        assertFalse(MapGuidanceLayout.showOverlay(MapProvider.AMAP, pausedForLock = false))
        assertTrue(MapGuidanceLayout.showOverlay(MapProvider.AMAP, pausedForLock = true))
    }

    @Test fun collapseKeepsTheGripVisibleAndMovesTheWholeAppOffTheMap() {
        for (space in listOf(0, 1, 128, 320, 640, 1024, 1450, 2732, 4096)) {
            for (density in listOf(.75f, 1f, 1.5f, 1.75f, 3f)) {
                val left = FloatingPaneBounds.fit(space, density, false)
                val right = FloatingPaneBounds.fit(space, density, true)
                assertTrue(left.width >= 0 && left.width + left.grip <= space)
                assertEquals(left.width, right.width)
                assertEquals(0, left.offset(0f))
                assertEquals(-left.width, left.offset(1f))
                assertEquals(right.width, right.offset(1f))
                for (progress in listOf(-.1f, .25f, .5f, .75f, 1.1f)) {
                    assertTrue(right.offset(progress) in 0..right.width)
                    assertEquals(-left.offset(progress), right.offset(progress))
                }
            }
        }
    }

    @Test fun appAndMusicUseTheSameFrameAndLeaveTheMapCentreVisible() {
        for (available in listOf(300, 700, 1100, 2560, 3840)) {
            val pane = FloatingPaneBounds.fit(available, 1.5f, true)
            assertTrue(pane.width + pane.grip < available / 2)
            val viewport = PhoneProjectionSize.musicCard(pane.width, 700, 1.5f)
            assertTrue(viewport.width * 160 >= 360 * viewport.dpi)
            assertTrue(viewport.height * 160 >= 360 * viewport.dpi)
            assertTrue(maxOf(viewport.width, viewport.height) <= 2048)
        }
    }
}
