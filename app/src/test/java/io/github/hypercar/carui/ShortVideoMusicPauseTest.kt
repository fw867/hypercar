package io.github.hypercar.carui

import android.media.session.PlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShortVideoMusicPauseTest {
    private data class Session(val token: Int, val activeLocalMusic: Boolean)

    @Test fun switchingPlayersPausesSessionsThatCanStillStartAudiblePlayback() {
        assertTrue(canPausePlayback(PlaybackState.STATE_PLAYING))
        assertTrue(canPausePlayback(PlaybackState.STATE_BUFFERING))
        assertTrue(canPausePlayback(PlaybackState.STATE_CONNECTING))
        assertFalse(canPausePlayback(PlaybackState.STATE_PAUSED))
        assertFalse(canPausePlayback(PlaybackState.STATE_STOPPED))
        assertFalse(canPausePlayback(null))
    }

    @Test fun pausesOtherPlayingSessionsWhenTheSelectedPlayerIsPaused() {
        val selected = Session(1, false)
        val playing = Session(2, true)
        val video = Session(3, false)
        assertEquals(listOf(playing), shortVideoPauseTargets(
            listOf(selected, playing, video, playing.copy()), selected, Session::token, Session::activeLocalMusic,
        ))
    }

    @Test fun retainsSelectedPlayerAsFallbackWhenSessionLookupFails() {
        val selected = Session(1, true)
        assertEquals(listOf(selected), shortVideoPauseTargets(
            emptyList(), selected, Session::token, Session::activeLocalMusic,
        ))
    }

    @Test fun pausesOnlyTheTokenObservedOnTheReusedProjectedTask() {
        val projected = ProjectedPlayback(42, reusedTask = true, before = setOf(1))
        projected.observe(42, listOf(1))
        assertEquals(1, projected.pauseToken(42, listOf(1)))
        assertNull(projected.pauseToken(null, listOf(1)))
        assertNull(projected.pauseToken(99, listOf(1)))
        assertNull(projected.pauseToken(42, listOf(1, 2)))
        projected.observe(42, listOf(2))
        assertNull(projected.pauseToken(42, listOf(2)))
    }

    @Test fun independentPhoneSessionIsNotClaimedByANewProjectedTask() {
        val projected = ProjectedPlayback(42, reusedTask = false, before = setOf(1))
        projected.observe(42, listOf(1))
        assertNull(projected.pauseToken(42, listOf(1)))
        projected.observe(42, listOf(2))
        assertNull(projected.pauseToken(42, listOf(2)))
    }

    @Test fun latePlaybackRequiresAnObservationOnTheStillOwnedTask() {
        val projected = ProjectedPlayback<Int>(42, reusedTask = false, before = emptySet())
        projected.observe(42, listOf(2, 3))
        projected.observe(99, listOf(2))
        assertNull(projected.pauseToken(42, listOf(2)))
        projected.observe(42, listOf(2))
        assertEquals(2, projected.pauseToken(42, listOf(2)))
    }
}
