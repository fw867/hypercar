package io.github.hypercar.carui

import android.media.session.PlaybackState
import org.junit.Assert.*
import org.junit.Test

class SamsungTrackKeyTest {
    @Test fun idleDeadlineUsesReceiptButTicketExpiresBeforeTheFirstByte() {
        val paused = SamsungTrackKey.PlaybackEdge(PlaybackState.STATE_PAUSED, 100)
        val boundary = 1_000_000_100L
        val states = listOf(PlaybackState.STATE_PAUSED)
        assertFalse(SamsungTrackKey.idleFallback(states, paused.sinceNs, boundary - 1))
        assertTrue(SamsungTrackKey.idleFallback(states, paused.sinceNs, boundary))
        assertTrue(paused.accepts(paused, boundary, boundary + 999_999_999))
        assertFalse(paused.accepts(paused, boundary, boundary + 1_000_000_000))
        val resumed = SamsungTrackKey.PlaybackEdge(PlaybackState.STATE_PLAYING, boundary)
        assertFalse(paused.accepts(resumed, boundary, boundary))
        assertFalse(resumed.accepts(resumed, boundary - 1, boundary))
        assertTrue(resumed.accepts(resumed, boundary, boundary))
        val pausedAgain = SamsungTrackKey.PlaybackEdge(PlaybackState.STATE_PAUSED, boundary)
        assertFalse(paused.accepts(pausedAgain, boundary, boundary))
        assertFalse(resumed.accepts(pausedAgain, boundary, boundary))
    }

    @Test fun nativeFallbackOnlyForStableIdleWithoutPendingPlayback() {
        val idle = listOf(PlaybackState.STATE_STOPPED, PlaybackState.STATE_PAUSED)
        assertTrue(SamsungTrackKey.idleFallback(emptyList(), Long.MIN_VALUE, 5))
        assertTrue(SamsungTrackKey.idleFallback(idle, 100, 1_000_000_100))
        assertFalse(SamsungTrackKey.idleFallback(idle, 100, 1_000_000_099))
        assertFalse(SamsungTrackKey.idleFallback(emptyList(), 200, 100))
        for (state in listOf(null, PlaybackState.STATE_BUFFERING, PlaybackState.STATE_PLAYING,
            PlaybackState.STATE_CONNECTING, PlaybackState.STATE_SKIPPING_TO_NEXT)) {
            assertFalse(SamsungTrackKey.idleFallback(idle + state, Long.MIN_VALUE, 5))
        }
    }

    @Test fun directionsRequireTheirOwnActionsAndNeverClaimToggleOrPhone() {
        val next = SamsungTrackKey.action(0xb5)
        val previous = SamsungTrackKey.action(0xb6)
        assertEquals(PlaybackState.ACTION_SKIP_TO_NEXT, next)
        assertEquals(PlaybackState.ACTION_SKIP_TO_PREVIOUS, previous)
        for (usage in listOf(0xcd, 0xb0020, 0xcf)) assertEquals(0L, SamsungTrackKey.action(usage))
        assertNull(SamsungTrackKey.reject("A", listOf("A"), true, next, next))
        assertNull(SamsungTrackKey.reject("A", listOf("A"), true, previous, previous))
        assertEquals("unsupported", SamsungTrackKey.reject("A", listOf("A"), true, previous, next))
    }

    @Test fun rejectsPausedReplacedAmbiguousRemoteOrVideoPlayer() {
        val next = SamsungTrackKey.action(0xb5)
        for (active in listOf(emptyList(), listOf("B"), listOf("A", "B"))) {
            assertNotNull(SamsungTrackKey.reject("A", active, true, next, next))
        }
        assertNotNull(SamsungTrackKey.reject("A", listOf("A"), false, next, next))
    }
}
