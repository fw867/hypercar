package io.github.hypercar.carui

import android.media.session.PlaybackState.*
import org.junit.Assert.*
import org.junit.Test

class PlaybackAudioResumeTest {
    @Test fun metadataBeforeAnOldProgressReportDoesNotTurnFreshPlaybackIntoASecondCut() {
        val positions = PlayerPlaybackBoundary(100, MediaPlaybackPositionAnchor(30_000, 100, 1f), 110)
        val cuts = mutableListOf<Boolean>()
        fun playing(position: Long, stamp: Long, received: Long) {
            assertTrue(positions.accept(STATE_PLAYING, stamp, received, MediaPlaybackPositionAnchor(position, stamp, 1f)) {
                cuts += it
            })
        }
        positions.trackChanged(200)
        playing(30_080, 180, 210) // old song progress, delivered after the new title
        playing(0, 205, 220)
        assertTrue(cuts.isEmpty())
        playing(25_000, 250, 255) // a real seek is still visible
        assertEquals(listOf(false), cuts)
    }

    @Test fun skipTransitionsKeepThePriorAnchorUntilPlaybackActuallyRestarts() {
        for (state in listOf(STATE_SKIPPING_TO_NEXT, STATE_SKIPPING_TO_PREVIOUS, STATE_SKIPPING_TO_QUEUE_ITEM)) {
            val positions = PlayerPlaybackBoundary(100, MediaPlaybackPositionAnchor(30_000, 100, 1f), 100)
            val cuts = mutableListOf<Boolean>()
            assertTrue(positions.accept(state, 110, 120, null) { fail() })
            assertTrue(positions.accept(STATE_BUFFERING, 115, 130, null) { fail() })
            assertTrue(positions.accept(STATE_PLAYING, 140, 150, MediaPlaybackPositionAnchor(0, 140, 1f)) { cuts += it })
            assertEquals(listOf(true), cuts)
        }
    }

    @Test fun delayedPauseCannotRearmAfterResumeButEqualAndMissingTimestampsRemainUsable() {
        val positions = PlayerPlaybackBoundary(100, MediaPlaybackPositionAnchor(30_000, 100, 1f), 110)
        val events = mutableListOf<String>()
        val resume = PlaybackAudioResume(STATE_PLAYING) { events += "pause" }
        fun receive(state: Int, stamp: Long): Boolean {
            val position = if (state == STATE_PLAYING && stamp > 0) MediaPlaybackPositionAnchor(0, stamp, 1f) else null
            if (!positions.accept(state, stamp, 500, position) { fail("unexpected cut") }) return false
            if (resume.onState(state)) events += "resume"
            return true
        }
        assertTrue(receive(STATE_PAUSED, 200))
        assertTrue(receive(STATE_PLAYING, 210))
        assertFalse(receive(STATE_PAUSED, 200))
        assertFalse(receive(STATE_STOPPED, 205))
        assertTrue(receive(STATE_PAUSED, 210))
        assertTrue(receive(STATE_PLAYING, 210))
        assertTrue(receive(STATE_PAUSED, 0))
        assertTrue(receive(STATE_PLAYING, 0))
        assertTrue(receive(STATE_PAUSED, 9_000)) // invalid future timestamp cannot poison this registration
        assertTrue(receive(STATE_PLAYING, 300))
        assertEquals(List(4) { listOf("pause", "resume") }.flatten(), events)
    }

    @Test fun onlyAFreshJumpBackToTheFirst1500MsIsARestartCandidate() {
        val before = MediaPlaybackPositionAnchor(30_000, 1_000, 1f)
        val restarts = mutableListOf<Boolean>()
        for (position in listOf(0L, 1_500L, 1_501L, 60_000L, 31_000L)) {
            before.reportDiscontinuity(MediaPlaybackPositionAnchor(position, 2_000, 1f)) { restarts += it }
        }
        before.reportDiscontinuity(MediaPlaybackPositionAnchor(0, 1_000, 1f)) { fail("stale restart") }
        assertEquals(listOf(true, true, false, false), restarts)
    }

    @Test fun attachingAPlayingPlayerReportsStateWithoutAUserPlayAction() {
        val observed = mutableListOf<Boolean>()
        val intent = PlaybackAudioResume(STATE_PLAYING, onPlaying = { observed += true })
        assertEquals(listOf(true), observed)
        assertFalse(intent.onState(STATE_PLAYING))
        assertEquals(listOf(true), observed)
    }
    @Test fun stopPublishesOnceAcrossPauseUpdatesAndRearmsAfterPlaying() {
        val events = mutableListOf<String>()
        val intent = PlaybackAudioResume(STATE_PLAYING) { stopped -> events.add(if (stopped) "stop" else "pause") }
        for (state in listOf(STATE_PAUSED, STATE_STOPPED, STATE_BUFFERING, STATE_PAUSED,
            STATE_PLAYING, STATE_PLAYING, STATE_STOPPED)) {
            if (intent.onState(state)) events.add("play")
        }
        assertEquals(listOf("pause", "play", "stop"), events)
    }
    @Test fun attachingAnAlreadyPlayingSessionOrRebufferingDoesNotRequestAudio() {
        val intent = PlaybackAudioResume(null)
        assertFalse(intent.onState(STATE_PLAYING))
        assertFalse(intent.onState(STATE_BUFFERING))
        assertFalse(intent.onState(STATE_PLAYING))
    }
    @Test fun pauseThenBufferThenPlayRequestsOnce() {
        val intent = PlaybackAudioResume(STATE_PLAYING)
        assertFalse(intent.onState(STATE_PAUSED))
        assertFalse(intent.onState(STATE_BUFFERING))
        assertTrue(intent.onState(STATE_PLAYING))
        assertFalse(intent.onState(STATE_PLAYING))
    }
    @Test fun sessionLossOrErrorCancelsTheResumeIntent() {
        for (state in listOf(null, STATE_ERROR)) {
            val intent = PlaybackAudioResume(STATE_PAUSED)
            assertFalse(intent.onState(state))
            assertFalse(intent.onState(STATE_PLAYING))
        }
    }
}
