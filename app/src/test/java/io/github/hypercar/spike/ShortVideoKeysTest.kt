package io.github.hypercar.spike

import android.media.session.PlaybackState
import android.view.MotionEvent
import io.github.hypercar.carui.CarMediaKeys
import io.github.hypercar.carui.ShortVideoKeys
import io.github.hypercar.carui.VideoPanel
import io.github.hypercar.core.LinkState
import io.github.hypercar.core.PipelineDiagnostics
import io.github.hypercar.core.SessionSnapshot
import io.github.hypercar.session.CarWithSourceProvider
import org.junit.Assert.*
import org.junit.Test

class ShortVideoKeysTest {
    private val app = "com.ss.android.ugc.aweme"
    private val other = "com.smile.gifmaker"
    private val music = "com.netease.cloudmusic"
    private val car = CarWithSourceProvider.Oppo.packageName
    private val xiaomi = CarWithSourceProvider.Xiaomi.packageName
    private val screen = VideoDisplay(7, "virtual:7", 1200, 720, car, 10100, "Car+")
    private val system = screen.copy(owner = "", uid = 1000)
    private val uid = mapOf(app to 10101, other to 10102, car to 10100, xiaomi to 10110, music to 10111)

    private fun focus(id: Int = 7, pkg: String = app, token: String = "abc") =
        listOf("  Display: mDisplayId=$id (organized)", "  mCurrentFocus=Window{$token u0 $pkg/.Player}")
    private fun window(id: Int = 7, pkg: String = app, token: String = "abc", owner: Int = uid.getValue(pkg)) =
        listOf(" Window #0 Window{$token u0 $pkg/.Player}:", "   mDisplayId=$id mSession=x",
            " mOwnerUid=$owner showForAllUsers=true package=$pkg appop=NONE",
            " mHasSurface=true isReadyForDisplay()=true mWindowRemovalAllowed=false",
            " Frames: parent=[0,0][1200,720] frame=[200,20][800,700] last=[0,0][0,0]",
            " isOnScreen=true", " isVisible=true")
    private fun read(host: String = car, displays: List<VideoDisplay> = listOf(screen),
        focus: List<String> = focus(), windows: List<String> = window(), panel: String = "") =
        shortVideoFocus(host, panel, displays, focus, windows, uid::get)
    private fun target() = read() as VideoFocus.Target
    private fun normal() = read(focus = focus(pkg = music), windows = window(pkg = music)) as VideoFocus.Music

    @Test fun onlySelfSkipsCanUseTheAttachedPanel() {
        val panel = VideoPanel(app, 7, null) { true }
        val detach = ShortVideoKeys.attach(panel)
        try {
            for (source in listOf("car_ui", "carwith", "system_carlife", "browser", "yadea")) {
                for (key in listOf(0xB5, 0xB6)) {
                    assertNull(ShortVideoKeys.target(key, source, false))
                    assertSame(if (source == "car_ui") panel else null, ShortVideoKeys.target(key, source, true))
                }
                for (key in listOf(0xCD, 0xB0, 0xB1, 0xB3, 0xB4, 0xCF, 0x100CF, 0xB0020, 0xB0026))
                    assertNull(ShortVideoKeys.target(key, source, true))
            }
        } finally {
            detach()
        }
        assertNull(ShortVideoKeys.target(0xB5, "car_ui", true))
    }

    @Test fun phoneAndNonVideoForegroundDoNotQualify() {
        val playing = read(focus = focus(0) + focus(7, music), windows = window(0) + window(7, music))
        assertTrue((playing as VideoFocus.Music).phoneVideo)
        assertEquals("selected-music", dispatchShortVideo(playing, { true }, { playing },
            { _, _ -> error("phone session") }, { error("phone swipe") }))
        assertSame(VideoFocus.Blocked, read(displays = listOf(screen.copy(id = 0)), focus = focus(0), windows = window(0)))
        assertSame(VideoFocus.Blocked, read(displays = listOf(screen.copy(uid = 10333))))
        assertSame(VideoFocus.Blocked, read(xiaomi))
        assertTrue(read(xiaomi, listOf(screen.copy(owner = xiaomi, uid = 10110))) is VideoFocus.Target)
        assertFalse((read(windows = window() + window(0, token = "aaa")) as VideoFocus.Target).exclusive)
    }

    @Test fun phoneFocusAheadOfVisibilityOnlyAllowsTargetedRoutes() {
        val both = read(focus = focus(0, token = "123") + focus()) as VideoFocus.Target
        assertFalse(both.exclusive)
        assertEquals("swipe", dispatchShortVideo(both, { true }, { both },
            { _, exclusive -> exclusive }, { it.display.id == 7 }))
        val phone = read(focus = focus(0) + focus(7, music), windows = window(7, music))
        assertEquals("selected-music", dispatchShortVideo(phone, { true }, { phone },
            { _, _ -> error("session") }, { error("swipe") }))
        assertEquals("unconfirmed", dispatchShortVideo(normal(), { true }, { phone },
            { _, _ -> error("session") }, { error("swipe") }))
    }

    @Test fun unfocusedLauncherNeedsVisibleHostAndNoVideo() {
        val launcher = window(pkg = car)
        val none = listOf("Display: mDisplayId=7", " mCurrentFocus=null")
        assertTrue(read(focus = none, windows = launcher) is VideoFocus.Music)
        assertSame(VideoFocus.Blocked, read(focus = emptyList(), windows = launcher))
        assertSame(VideoFocus.Blocked, read(focus = none, windows = launcher + window(token = "fff")))
        assertSame(VideoFocus.Blocked, read(focus = none, windows = window(0, car)))
    }

    @Test fun anonymousCarPlusRequiresHostOnSameScreenAndUniqueTarget() {
        val host = window(7, car, "ffe")
        val extra = system.copy(id = 8, identity = "virtual:8")
        val screens = listOf(extra, system)
        assertSame(VideoFocus.Blocked, read(displays = screens, windows = window() + window(8, car)))
        assertSame(VideoFocus.Blocked, read(displays = screens, windows = window() + window(7, car, "ffe", 10888)))
        val second = window(8, car, "def")
        for (launcher in listOf(focus(8, car, "def"), listOf("Display: mDisplayId=8", " mCurrentFocus=null"))) {
            assertSame(VideoFocus.Blocked, read(displays = screens, focus = focus() + launcher, windows = window() + second))
            assertSame(VideoFocus.Blocked, read(displays = screens.reversed(), focus = focus() + launcher, windows = second))
        }
        val selected = read(displays = screens, windows = window() + host) as VideoFocus.Target
        assertEquals("ffe", selected.hostToken)
        assertEquals(7, selected.display.id)
        assertSame(VideoFocus.Blocked, read(displays = screens, focus = focus() + focus(8, other, "def"),
            windows = window() + host + window(8, other, "def") + window(8, car, "eea")))
    }

    @Test fun selfPanelMustMatchRealVisibleWindow() {
        assertTrue(read("", panel = app) is VideoFocus.Target)
        assertSame(VideoFocus.Blocked, read("", panel = other))
        assertSame(VideoFocus.Blocked, read("", panel = app, focus = focus(0)))
        for (bad in listOf(window(0), window(token = "eee"), window(owner = 10109), window() + "DUMP TIMEOUT",
            window().dropLast(1), window() + " mObscured=true", window().map { it.replace("[800,700]", "[1800,700]") })) {
            assertSame(VideoFocus.Blocked, read(windows = bad))
        }
    }

    @Test fun reclaimedOrUnstartedProjectionCannotControlVideo() {
        val pipeline = PipelineDiagnostics(active = true, recordAccepted = true,
            videoChannelReady = true, screenOwned = true, writtenFrames = 3, videoStream = "READY")
        val session = SessionSnapshot(connectionAttemptId = 8, pipeline = pipeline, link = LinkState.Connected("car", 1))
        assertTrue(session.hasProjectedVideo(8))
        assertFalse(session.hasProjectedVideo(7))
        assertFalse(session.copy(link = LinkState.Idle).hasProjectedVideo(8))
        assertFalse(session.copy(pipeline = pipeline.copy(screenOwned = false)).hasProjectedVideo(8))
        assertFalse(session.copy(pipeline = pipeline.copy(writtenFrames = 0)).hasProjectedVideo(8))
    }

    @Test fun disposedPanelCannotRemoveReplacement() {
        val old = VideoPanel(app, 7, null) { true }
        val fresh = VideoPanel(app, 7, null) { true }
        val dispose = ShortVideoKeys.attach(old)
        val release = ShortVideoKeys.attach(fresh)
        val since = ShortVideoKeys.panelChangedNs
        try {
            dispose()
            assertEquals(since, ShortVideoKeys.panelChangedNs)
            assertSame(fresh, ShortVideoKeys.panel)
            assertNotSame(old.token, fresh.token)
        } finally { release() }
        assertNull(ShortVideoKeys.panel)
    }

    @Test fun previousAttachmentOfTheSamePanelCannotClearANewKeyTarget() {
        val panel = VideoPanel(app, 7, null) { true }
        val old = ShortVideoKeys.attach(panel)
        val release = ShortVideoKeys.attach(panel)
        try {
            old()
            assertSame(panel, ShortVideoKeys.panel)
            val start = ShortVideoKeys.panelChangedNs
            assertNull(CarMediaKeys.trackTimeMs(start - 1L, start, start + 1L, 200L))
        } finally { release() }
        assertNull(ShortVideoKeys.panel)
    }

    @Test fun sessionMustPlayAndSupportCorrectDirection() {
        val next = PlaybackState.ACTION_SKIP_TO_NEXT
        assertTrue(ShortVideoKeys.supportsSkip(true, PlaybackState.STATE_PLAYING, next))
        assertFalse(ShortVideoKeys.supportsSkip(false, PlaybackState.STATE_PLAYING, next))
        assertFalse(ShortVideoKeys.supportsSkip(true, PlaybackState.STATE_PAUSED, next))
        assertTrue(ShortVideoKeys.supportsSkip(false, PlaybackState.STATE_PLAYING, PlaybackState.ACTION_SKIP_TO_PREVIOUS))
    }

    @Test fun onlyOneRouteEverCommits() {
        val video = target()
        var swipes = 0
        fun route(result: VideoFocus, supported: Boolean) = dispatchShortVideo(result, { true }, { result },
            { pkg, exclusive -> assertEquals(app, pkg); exclusive && supported }, { swipes++; true })
        assertEquals("music", route(normal(), true))
        assertEquals("unconfirmed", route(VideoFocus.Blocked, true))
        assertEquals("session", route(video, true))
        assertEquals(0, swipes)
        assertEquals("swipe", route(video, false))
        assertEquals("swipe", route(video.copy(exclusive = false), true))
        assertEquals(2, swipes)
    }

    @Test fun staleProofNeverFallsThroughToMusicOrSwipe() {
        val video = target()
        for (changed in listOf(normal(), video.copy(token = "cde"), video.copy(pkg = other),
            video.copy(display = screen.copy(identity = "replacement")), video.copy(hostToken = "aac"))) {
            assertEquals("unconfirmed", dispatchShortVideo(video, { true }, { changed },
                { _, _ -> true }, { error("old swipe") }))
        }
        var active = true
        assertEquals("unconfirmed", dispatchShortVideo(video, { active }, { video },
            { _, _ -> active = false; false }, { error("retired session") }))
    }

    @Test fun swipeUsesVisibleFrameAndCancelsWhenSessionChanges() {
        val video = target()
        assertEquals(500f, video.x)
        for (next in listOf(true, false)) {
            val events = mutableListOf<Pair<Int, Float>>()
            fun send(action: Int, y: Float) = events.add(action to y)
            assertTrue(runVideoSwipe(video, next, { true }, {}, ::send, { true }, { true }))
            assertEquals(MotionEvent.ACTION_DOWN to if (next) 530f else 190f, events.first())
            assertEquals(MotionEvent.ACTION_UP to if (next) 190f else 530f, events.last())
            events.clear()
            assertFalse(runVideoSwipe(video, next, { events.size < 3 }, {}, ::send, { true }, { true }))
            assertEquals(MotionEvent.ACTION_CANCEL, events.last().first)
            assertFalse(events.any { it.first == MotionEvent.ACTION_UP })
        }
    }

    @Test fun queuedMusicCannotRetargetAfterAnAppOrDisplaySwitch() {
        val first = normal()
        for (changed in listOf(target(), VideoFocus.Blocked,
            read(focus = focus(7, music, "cd"), windows = window(7, music, "cd")),
            read(displays = listOf(screen.copy(identity = "new")), focus = focus(pkg = music), windows = window(pkg = music)))) {
            assertEquals("unconfirmed", dispatchShortVideo(first, { true }, { changed },
                { _, _ -> error("session") }, { error("swipe") }))
        }
        assertSame(VideoFocus.Blocked, read(displays = emptyList()))
        assertSame(VideoFocus.Blocked, read(focus = emptyList(), windows = emptyList()))
        assertSame(VideoFocus.Blocked, read(focus = focus(pkg = music), windows = window()))
        assertEquals("expired", dispatchShortVideo(first, { false }, { first },
            { _, _ -> error("session") }, { error("swipe") }))
    }

    @Test fun preparedSkipRechecksTheOriginalWindowAfterTheMediaLookup() {
        val original = target()
        var window = original
        var sent = 0
        assertFalse(ShortVideoKeys.commitSkip({ true }, {
            window = original.copy(token = "other")
            true
        }, { window == original }) { sent++ })
        assertEquals(0, sent)
        var revision = 8L
        val receipt = CarMediaKeys.Receipt(1, revision, 0, 1)
        assertFalse(ShortVideoKeys.commitSkip({ receipt.matches(1, revision) }, { true }, {
            revision++
            true
        }) { sent++ })
        assertEquals(0, sent)
        assertTrue(ShortVideoKeys.commitSkip({ true }, { true }, { true }) { sent++ })
        assertEquals(1, sent)
    }

    @Test fun changedPlayerOrLostActionInvalidatesPreparedSession() {
        val next = PlaybackState.ACTION_SKIP_TO_NEXT
        val playing = PlaybackState.STATE_PLAYING
        assertTrue(ShortVideoKeys.samePlayer("old", listOf("old"), true, playing, next))
        for (tokens in listOf(null, emptyList(), listOf("new"), listOf("old", "new"))) {
            assertFalse(ShortVideoKeys.samePlayer("old", tokens, true, playing, next))
        }
        assertFalse(ShortVideoKeys.samePlayer("old", listOf("old"), true, PlaybackState.STATE_PAUSED, next))
        assertFalse(ShortVideoKeys.samePlayer("old", listOf("old"), true, playing, 0))
    }

    @Test fun crossTransportCopiesAreOneKeyButDeliberateRepeatsAndDirectionChangesSurvive() {
        val edges = CarMediaKeys.SkipEdges<Unit>()
        fun key(time: Long, source: String, direction: Int = 0xB5, engine: Long = 1) =
            edges.duplicate(direction, CarMediaKeys.Receipt(1, 1, time, engine), source, Unit)
        assertFalse(key(0, "airplay"))
        assertTrue(key(40, "wifi-iap2"))
        assertTrue(key(60, "bluetooth-iap2"))
        assertFalse(key(75, "airplay"))
        assertFalse(key(90, "wifi-iap2", 0xB6))
        assertFalse(key(100, "airplay", 0xB6, 2))
        assertFalse(key(300, "wifi-iap2", 0xB6, 2))
    }

    @Test fun lostDisplayNeverReceivesMoveCancelOrUpAfterReuse() {
        var present = true
        val actions = mutableListOf<Int>()
        assertFalse(runVideoSwipe(target(), true, { true }, { present = false },
            { action, _ -> actions.add(action) }, { present }, { true }))
        assertEquals(listOf(MotionEvent.ACTION_DOWN), actions)
        actions.clear()
        assertFalse(runVideoSwipe(target(), false, { true }, {},
            { action, _ -> actions.add(action) }, { true }, { false }))
        assertEquals(MotionEvent.ACTION_CANCEL, actions.last())
        assertFalse(MotionEvent.ACTION_UP in actions)
    }

    @Test fun interleavedCopiesArePairedOncePerSourceAndDirection() {
        val edges = CarMediaKeys.SkipEdges<Unit>()
        fun key(time: Long, source: String, direction: Int = 0xB5) =
            edges.duplicate(direction, CarMediaKeys.Receipt(1, 1, time, 8), source, Unit)
        assertFalse(key(0, "airplay"))
        assertFalse(key(20, "airplay"))
        assertFalse(key(21, "airplay", 0xB6))
        assertTrue(key(35, "wifi-iap2"))
        assertTrue(key(38, "wifi-iap2", 0xB6))
        assertTrue(key(42, "wifi-iap2"))
        assertTrue(key(50, "bluetooth-iap2"))
        assertTrue(key(54, "bluetooth-iap2"))
        assertFalse(key(56, "wifi-iap2"))
        assertTrue(key(58, "airplay"))
    }

    @Test fun fastSwitchDoesNotDeduplicateDifferentWindowsOrIndependentPresses() {
        val edges = CarMediaKeys.SkipEdges<VideoFocus.Target>()
        val original = target()
        fun key(time: Long, source: String, target: VideoFocus.Target = original) =
            edges.duplicate(0xB5, CarMediaKeys.Receipt(1, 1, time, 1), source, target)
        assertFalse(key(0, "airplay"))
        assertFalse(key(10, "wifi-iap2", original.copy(token = "bbb", pkg = other)))
        assertFalse(key(18, "bluetooth-iap2", original.copy(display = screen.copy(identity = "new"))))
        assertTrue(key(27, "wifi-iap2"))
        assertFalse(key(85, "bluetooth-iap2"))
        assertFalse(key(170, "airplay"))
        assertTrue(key(165, "wifi-iap2"))
    }

    @Test fun selectedOnlyDoesNotSendGlobalSkip() {
        for (usage in listOf(0xB5, 0xB6)) {
            var attempts = 0
            val result = CarMediaKeys.dispatch(usage, { attempts++; false }, { error("global dispatch") }, selectedOnly = true)
            assertEquals("selected-session-rejected", result)
            assertEquals(1, attempts)
        }
    }

    @Test fun aSingleDisplayLossPermanentlyRetiresTheGestureEvenIfIdReturns() {
        val actions = mutableListOf<Int>()
        var reads = 0
        assertFalse(runVideoSwipe(target(), true, { true }, {},
            { action, _ -> actions.add(action) }, { ++reads != 3 }, { true }))
        assertEquals(3, reads)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE), actions)
    }

    @Test fun focusMustStayOnTheSameProjectedWindowDuringSwipe() {
        val video = target()
        assertTrue(stillFocused(video, focus(0, other) + focus()))
        for (changed in listOf(focus(0), focus(8), focus(pkg = other), focus(token = "f12"),
            focus() + " DUMP TIMEOUT", focus() + focus())) {
            assertFalse(stillFocused(video, changed))
            val actions = mutableListOf<Int>()
            assertFalse(runVideoSwipe(video, true, { true }, {},
                { action, _ -> actions.add(action) }, { true }, { error("no up check") }) {
                stillFocused(video, changed)
            })
            assertEquals(4, actions.count { it == MotionEvent.ACTION_MOVE })
            assertEquals(MotionEvent.ACTION_CANCEL, actions.last())
            assertFalse(MotionEvent.ACTION_UP in actions)
        }
    }

    @Test fun displayReplacementDuringFocusCheckCannotReceiveEvenCancellation() {
        for (atEnd in listOf(true, false)) {
            var original = true
            val actions = mutableListOf<Int>()
            assertFalse(runVideoSwipe(target(), true, { true }, {}, { action, _ -> actions.add(action) },
                { original }, { original = false; true }, { original = atEnd; true }))
            assertEquals(MotionEvent.ACTION_MOVE, actions.last())
            assertEquals(if (atEnd) 10 else 4, actions.count { it == MotionEvent.ACTION_MOVE })
        }
    }
}
