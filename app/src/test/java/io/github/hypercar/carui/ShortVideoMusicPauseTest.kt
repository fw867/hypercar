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

    @Test fun delayedPauseNeverFollowsTheOnlyNewlyPlayingSession() {
        val selected = Session(1, false)
        val playing = Session(2, true)
        val video = Session(3, false)
        fun targets(active: List<Session>, original: Session?) =
            shortVideoPauseTargets(active, original, Session::token, Session::activeLocalMusic)
        assertTrue(targets(listOf(selected, playing, video, playing.copy()), selected).isEmpty())
        assertTrue(targets(listOf(playing), selected.copy(activeLocalMusic = true)).isEmpty())
        assertTrue(targets(listOf(playing), null).isEmpty())
        assertTrue(targets(emptyList(), playing).isEmpty())
        assertEquals(listOf(playing), targets(listOf(playing.copy(), playing), playing))
    }

    @Test fun retainsSelectedPlayerAsFallbackWhenSessionLookupFails() {
        val selected = Session(1, true)
        assertEquals(listOf(selected), shortVideoPauseTargets(
            null, selected, Session::token, Session::activeLocalMusic,
        ))
    }

    @Test fun ambiguousPlaybackDoesNotPauseUnrelatedSessions() {
        val first = Session(1, true)
        val selected = Session(2, true)
        val active = listOf(first, selected)
        fun targets(current: Session?) = shortVideoPauseTargets(active, current, Session::token, Session::activeLocalMusic)
        assertEquals(listOf(selected), targets(selected))
        assertTrue(targets(null).isEmpty())
        assertTrue(targets(Session(3, true)).isEmpty())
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
