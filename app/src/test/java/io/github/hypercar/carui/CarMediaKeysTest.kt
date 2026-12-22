package io.github.hypercar.carui

import android.media.session.PlaybackState
import android.view.KeyEvent
import org.junit.Assert.*
import org.junit.Test

class CarMediaKeysTest {
    @Test fun deferredIap2MirrorsKeepPressTimeAndCannotRetargetAfterASwitch() {
        val edges = CarMediaKeys.SkipEdges<Unit>()
        fun key(ms: Long, source: String) = edges.duplicate(0xB5, CarMediaKeys.Receipt(3, 4, ms, 5), source, Unit)
        assertFalse(key(1000, "airplay"))
        assertFalse(key(1080, "airplay"))
        // Authentication completed at 1160, but the first mirror arrived at 1010.
        val time = CarMediaKeys.trackTimeMs(510_000_000L, 500_000_000L, 660_000_000L, 1160)
        assertEquals(1010L, time)
        assertTrue(key(checkNotNull(time), "wifi-iap2"))
        assertTrue(key(1090, "wifi-iap2"))
        assertFalse(key(1100, "wifi-iap2"))
        assertNull(CarMediaKeys.trackTimeMs(510_000_000L, 520_000_000L, 660_000_000L, 1160))
        assertNull(CarMediaKeys.trackTimeMs(510_000_000L, 500_000_000L, 1_510_000_000L, 2010))
    }

    @Test fun mirroredToggleAcrossTransportsDoesNotSwallowRapidRealPresses() {
        val edge = CarMediaKeys.ToggleEdges()
        val first = CarMediaKeys.Receipt(2, 3, 100, 0)
        assertFalse(edge.duplicate(7, first, "airplay"))
        assertTrue(edge.duplicate(7, first.copy(timeMs = 90, engine = 7), "bluetooth-iap2"))
        assertTrue(edge.duplicate(7, first.copy(timeMs = 280), "wifi-iap2"))
        assertFalse(edge.duplicate(7, first.copy(timeMs = 281), "airplay"))
        assertFalse(edge.duplicate(7, first.copy(timeMs = 291), "airplay"))
        assertFalse(edge.duplicate(8, first.copy(timeMs = 300), "wifi-iap2"))
        assertFalse(edge.duplicate(8, first.copy(timeMs = 310, generation = 4), "airplay"))
        assertFalse(edge.duplicate(8, first.copy(timeMs = 491, generation = 4), "wifi-iap2"))
        edge.reset()
        assertFalse(edge.duplicate(8, first.copy(timeMs = 492, generation = 4), "airplay"))
    }

    @Test fun queuedKeysTrackPlayerSelectionAndConnectedOwner() {
        val receipt = CarMediaKeys.Receipt(2, 3, 100, 7)
        assertFalse(receipt.matches(2, 4))
        assertFalse(receipt.matches(3, 3))
        assertTrue(receipt.matches(2, 3))
        assertFalse(receipt.acceptsOwner(0))
        assertFalse(receipt.acceptsOwner(8))
        assertTrue(receipt.acceptsOwner(7))
        assertTrue(receipt.copy(engine = 0).acceptsOwner(7))
    }

    @Test fun staleControllerIsNotTheSelectedResumeTarget() {
        assertFalse(CarMediaKeys.resumeTargetMatches(null, "", null, null))
        assertFalse(CarMediaKeys.resumeTargetMatches("old", "new", "old", "old"))
        assertFalse(CarMediaKeys.resumeTargetMatches("old", "", "new", "old"))
        assertFalse(CarMediaKeys.resumeTargetMatches("old", "", null, "new"))
        assertTrue(CarMediaKeys.resumeTargetMatches("new", "", "new", "old"))
        assertTrue(CarMediaKeys.resumeTargetMatches("current", "", null, null))
    }

    @Test fun rejectedDeferredPlayCannotFallBackToAnotherPlayer() {
        for (usage in listOf(0xB0, 0xB9, 0xCD)) for (throws in listOf(false, true)) {
            assertEquals("selected-session-rejected", CarMediaKeys.dispatch(usage,
                { if (throws) error("session retired") else false },
                { fail("must not resume another player") }, selectedOnly = true))
        }
    }

    @Test fun combinedKeyUsesExplicitPlayerActionsOnlyWhenSupported() {
        val both = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE
        for (toggle in listOf(0xCD, 0xE2)) {
            assertTrue(CarMediaKeys.isToggle(toggle))
            assertTrue(CarMediaKeys.playbackKey(toggle))
            assertEquals(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, CarMediaKeys.keyCode(toggle))
            assertEquals(0xB1, CarMediaKeys.resolve(toggle, PlaybackState.STATE_PLAYING, both))
            for (state in listOf(PlaybackState.STATE_PAUSED, PlaybackState.STATE_STOPPED)) {
                assertEquals(0xB0, CarMediaKeys.resolve(toggle, state, both))
            }
            for (state in listOf(null, PlaybackState.STATE_BUFFERING, PlaybackState.STATE_NONE, PlaybackState.STATE_ERROR))
                assertEquals(0xCD, CarMediaKeys.resolve(toggle, state, both))
            assertEquals(0xCD, CarMediaKeys.resolve(toggle, PlaybackState.STATE_PLAYING, PlaybackState.ACTION_PLAY))
            assertEquals(0xCD, CarMediaKeys.resolve(toggle, PlaybackState.STATE_PAUSED, PlaybackState.ACTION_PLAY_PAUSE))
        }
    }

    @Test fun noTogglePauseResumesOnlyFromPausedWithPlayAction() {
        val both = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE
        assertTrue(CarMediaKeys.playbackKey(CarMediaKeys.PAUSE_NO_TOGGLE))
        assertEquals(KeyEvent.KEYCODE_MEDIA_PAUSE, CarMediaKeys.keyCode(CarMediaKeys.PAUSE_NO_TOGGLE))
        assertEquals(0xB0, CarMediaKeys.resolve(CarMediaKeys.PAUSE_NO_TOGGLE, PlaybackState.STATE_PAUSED, PlaybackState.ACTION_PLAY))
        assertTrue(CarMediaKeys.requestsPlayback(CarMediaKeys.PAUSE_NO_TOGGLE, PlaybackState.STATE_PAUSED))
        assertTrue(CarMediaKeys.canDeferResume(CarMediaKeys.PAUSE_NO_TOGGLE, PlaybackState.STATE_PAUSED, 500))
        assertFalse(CarMediaKeys.canDeferResume(CarMediaKeys.PAUSE_NO_TOGGLE, PlaybackState.STATE_PAUSED, 1000))
        assertEquals(CarMediaKeys.PAUSE_NO_TOGGLE, CarMediaKeys.resolve(CarMediaKeys.PAUSE_NO_TOGGLE, PlaybackState.STATE_PAUSED, PlaybackState.ACTION_PAUSE))
        assertEquals(0xCD, CarMediaKeys.resolve(CarMediaKeys.PAUSE_NO_TOGGLE, PlaybackState.STATE_PAUSED, PlaybackState.ACTION_PLAY_PAUSE))
        for (state in listOf(null, PlaybackState.STATE_PLAYING, PlaybackState.STATE_STOPPED, PlaybackState.STATE_BUFFERING, PlaybackState.STATE_NONE)) {
            assertEquals(CarMediaKeys.PAUSE_NO_TOGGLE, CarMediaKeys.resolve(CarMediaKeys.PAUSE_NO_TOGGLE, state, both))
            assertFalse(CarMediaKeys.requestsPlayback(CarMediaKeys.PAUSE_NO_TOGGLE, state))
            assertFalse(CarMediaKeys.canDeferResume(CarMediaKeys.PAUSE_NO_TOGGLE, state, 0))
        }
    }

    @Test fun noTogglePauseWithoutSelectedSessionFallsBackToSystemPlayPause() {
        val resolved = CarMediaKeys.resolve(CarMediaKeys.PAUSE_NO_TOGGLE, null, 0L, hasSession = false)
        assertEquals(0xCD, resolved)
        assertFalse(CarMediaKeys.requestsPlayback(resolved, null))
        var systemKey = 0
        assertEquals("system-active-session", CarMediaKeys.dispatch(resolved, { false }, { systemKey = it }))
        assertEquals(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, systemKey)
        // Explicit discrete 0xB1 never turns into a toggle even when no session is attached.
        assertEquals(0xB1, CarMediaKeys.resolve(0xB1, null, 0L, hasSession = false))
    }

    @Test fun discreteCommandsAreNeverInvertedAndToggleDispatchesOnce() {
        for (state in listOf(null, PlaybackState.STATE_PLAYING, PlaybackState.STATE_PAUSED)) {
            for (usage in listOf(0xB0, 0xB1, 0xB9, 0xB7, 0xB5, 0xB6))
                assertEquals(usage, CarMediaKeys.resolve(usage, state, -1L))
        }
        val resume = CarMediaKeys.resolve(0xCD, PlaybackState.STATE_PAUSED, PlaybackState.ACTION_PLAY)
        val keys = mutableListOf<Int>()
        CarMediaKeys.dispatch(resume, { keys.add(it) }, { fail("duplicate system dispatch") })
        assertEquals(listOf(KeyEvent.KEYCODE_MEDIA_PLAY), keys)
        CarMediaKeys.dispatch(resume, { false }, { keys.add(it) })
        assertEquals(listOf(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PLAY), keys)
    }

    @Test fun onlyBriefResumeOfAPausedPlayerCanWaitForRecord() {
        for (usage in listOf(0xCD, 0xB0, 0xB9)) {
            assertTrue(CarMediaKeys.canDeferResume(usage, PlaybackState.STATE_PAUSED, 999))
            assertFalse(CarMediaKeys.canDeferResume(usage, PlaybackState.STATE_PAUSED, 1000))
            assertFalse(CarMediaKeys.canDeferResume(usage, PlaybackState.STATE_PAUSED, -1))
            for (state in listOf(null, PlaybackState.STATE_STOPPED, PlaybackState.STATE_PLAYING))
                assertFalse(CarMediaKeys.canDeferResume(usage, state, 0))
        }
        for (usage in listOf(0xB1, 0xB5, 0xB6, 0xB7, 0xCF))
            assertFalse(CarMediaKeys.canDeferResume(usage, PlaybackState.STATE_PAUSED, 0))
    }

    @Test fun scanFallbackClampsAtTrackBoundariesWithoutOverflow() {
        assertEquals(15_000L, CarMediaKeys.scanPosition(10_000, 30_000, 0xb3))
        assertEquals(0L, CarMediaKeys.scanPosition(4_000, 30_000, 0xb4))
        assertEquals(30_000L, CarMediaKeys.scanPosition(29_000, 30_000, 0xb3))
        assertEquals(Long.MAX_VALUE, CarMediaKeys.scanPosition(Long.MAX_VALUE - 1, Long.MAX_VALUE, 0xb3))
    }
    @Test fun boxB9RequestsPlaybackAndNeverStopsThePlayer() {
        assertEquals(KeyEvent.KEYCODE_MEDIA_PLAY, CarMediaKeys.keyCode(0xB9))
        assertTrue(CarMediaKeys.requestsPlayback(0xB9, PlaybackState.STATE_PAUSED))
        assertTrue(CarMediaKeys.requestsPlayback(0xB9, null))
        assertEquals(KeyEvent.KEYCODE_MEDIA_STOP, CarMediaKeys.keyCode(0xB7))
        var delivered = 0
        assertEquals("selected-session", CarMediaKeys.dispatch(0xB9, { delivered = it; true }, { fail("duplicate dispatch") }))
        assertEquals(KeyEvent.KEYCODE_MEDIA_PLAY, delivered)
    }
    @Test fun onlyExplicitPlayOrAKnownResumeToggleClaimsAudio() {
        assertTrue(CarMediaKeys.requestsPlayback(0xB0, PlaybackState.STATE_PLAYING))
        assertTrue(CarMediaKeys.requestsPlayback(0xCD, PlaybackState.STATE_PAUSED))
        assertTrue(CarMediaKeys.requestsPlayback(0xCD, PlaybackState.STATE_STOPPED))
        assertFalse(CarMediaKeys.requestsPlayback(0xCD, null))
        for (usage in listOf(0xCD, 0xB1, 0xB5, 0xB6))
            assertFalse(CarMediaKeys.requestsPlayback(usage, PlaybackState.STATE_PLAYING))
    }
    @Test fun consoleControlsMoveFocusWithoutDispatchingPlayerCommands() {
        assertEquals(KeyEvent.KEYCODE_BACK, CarConsoleKey.fromInput(0x30001)?.keyCode)
        assertEquals(KeyEvent.KEYCODE_DPAD_CENTER, CarConsoleKey.fromInput(0x30002)?.keyCode)
        assertEquals(KeyEvent.KEYCODE_DPAD_LEFT, CarConsoleKey.fromInput(0x30003)?.keyCode)
        assertEquals(KeyEvent.KEYCODE_TAB, CarConsoleKey.fromInput(0x30008)?.keyCode)
        assertEquals(KeyEvent.META_SHIFT_ON, CarConsoleKey.fromInput(0x30007)?.metaState)
        assertEquals(0, CarConsoleKey.fromInput(0x30008)?.metaState)
        assertNull(CarConsoleKey.fromInput(0xb5))
        assertNull(CarConsoleKey.fromInput(0xb6))
        for (input in 0x30001..0x30008) assertEquals(0, CarMediaKeys.keyCode(input))
    }
    @Test fun consumerUsagesMapToAndroidMediaControls() {
        assertEquals(KeyEvent.KEYCODE_MEDIA_NEXT, CarMediaKeys.keyCode(0xB5))
        assertEquals(KeyEvent.KEYCODE_MEDIA_PREVIOUS, CarMediaKeys.keyCode(0xB6))
        assertEquals(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, CarMediaKeys.keyCode(0xCD))
        assertEquals(0, CarMediaKeys.keyCode(4))
    }
    @Test fun selectedSessionConsumesKeyWithoutDoubleDispatch() {
        var selected=0
        assertEquals("selected-session", CarMediaKeys.dispatch(0xB5, { selected=it; true }, { fail("duplicate system dispatch") }))
        assertEquals(KeyEvent.KEYCODE_MEDIA_NEXT,selected)
    }
    @Test fun missingRejectingOrFailedSessionFallsBackToSystem() {
        for (throws in listOf(false,true)) {
            var delivered=0
            assertEquals("system-active-session",CarMediaKeys.dispatch(0xB6,{ if(throws) error("dead session") else false },{delivered=it}))
            assertEquals(KeyEvent.KEYCODE_MEDIA_PREVIOUS,delivered)
        }
    }
    @Test fun unknownReportDoesNotReachAnyPlayer() {
        assertEquals("unsupported",CarMediaKeys.dispatch(4,{fail("unexpected session"); false},{fail("unexpected system")}))
    }
}
