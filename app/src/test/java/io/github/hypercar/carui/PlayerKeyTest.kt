package io.github.hypercar.carui

import android.view.KeyEvent
import org.junit.Assert.*
import org.junit.Test

class PlayerKeyTest {
    @Test fun retainedPlayerAcceptsOnlyTheNewReceiverAndTheDisplayedTrack() {
        val music = NowPlaying(available = true, durationMs = 120_000, mediaDetails =
            MediaPlaybackDetails(canSeek = true, sessionRevision = 7, trackRevision = 9))
        val old = MusicCardOwner(3, 7)
        val active = MusicCardOwner(4, 7)
        assertFalse(old.matches(4, 7))
        assertTrue(active.matches(4, 7))
        assertFalse(active.matches(4, 8))
        assertEquals(30_000L, music.lyricSeekPosition(active.session, 9, .25f))
        assertNull(music.lyricSeekPosition(active.session, 8, .25f))
        assertNull(music.lyricSeekPosition(6, 9, .25f))
    }

    @Test fun applePressAlwaysGetsAReleaseAndDoesNotRetryAnAcceptedPress() {
        val events = mutableListOf<Int>()
        assertTrue(sendPlayerKey(APPLE_MUSIC_PACKAGE) {
            events.add(it)
            if (it == KeyEvent.ACTION_UP) error("session closed")
            true
        })
        assertEquals(listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP), events)
    }

    @Test fun rejectedKeysAllowTransportAndQqSkipsKeysEntirely() {
        assertFalse(sendPlayerKey(APPLE_MUSIC_PACKAGE) { false })
        val events = mutableListOf<Int>()
        assertFalse(sendPlayerKey("com.tencent.qqmusic") { events.add(it) })
        assertTrue(events.isEmpty())
    }

    @Test fun lostReplyOnEitherEdgeNeverRetriesAndStillReleasesTheButton() {
        for (lost in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            val events = mutableListOf<Int>()
            val handled = sendPlayerKey(APPLE_MUSIC_PACKAGE) { action ->
                events.add(action)
                if (action == lost) error("lost reply")
                false
            }
            assertTrue(handled)
            assertEquals(listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP), events)
        }
    }

    @Test fun onlyTwoExplicitRejectionsAllowFallbackAndSeparateTapsArePreserved() {
        for (down in listOf(false, true)) for (up in listOf(false, true)) {
            var presses = 0
            var fallback = 0
            repeat(2) {
                val handled = sendPlayerKey(APPLE_MUSIC_PACKAGE) {
                    if (it == KeyEvent.ACTION_DOWN) { presses++; down } else up
                }
                if (!handled) fallback++
            }
            assertEquals(2, presses)
            assertEquals(if (down || up) 0 else 2, fallback)
        }
    }

    @Test fun onlyUnboundSeekFallsBackAndEachReleaseIsClaimedOnce() {
        val seeks = AppleCardSeeks()
        for (result in listOf(true, false, null)) {
            val ticket = seeks.advance()
            var queries = 0
            var direct = 0
            repeat(2) {
                seeks.dispatch(ticket, { true }, { queries++; result }, { direct++ })
            }
            assertEquals(1, queries)
            assertEquals(if (result == null) 1 else 0, direct)
        }
    }

    @Test fun missingShellReplyAfterSeekingDoesNotRepeatTheSeek() {
        val seeks = AppleCardSeeks()
        val ticket = seeks.advance()
        var writes = 0
        var oldAdmission: (() -> Boolean)? = null
        repeat(2) {
            runCatching {
                seeks.dispatch(ticket, { true }, { admit ->
                    oldAdmission = admit
                    writes++
                    error("reply lost")
                }, { writes++ })
            }
        }
        assertEquals(1, writes)
        assertFalse(requireNotNull(oldAdmission).invoke())
    }

    @Test fun newerDragOrRetiredPlayerRejectsQueuedAndInFlightSeek() {
        val seeks = AppleCardSeeks()
        val old = seeks.advance()
        val latest = seeks.advance()
        seeks.dispatch(old, { true }, { error("stale shell") }, { fail() })
        var newer = 0L
        seeks.dispatch(latest, { true }, { admit ->
            assertTrue(admit())
            newer = seeks.advance()
            assertFalse(admit())
            null
        }, { fail() })
        var applied = false
        seeks.dispatch(newer, { true }, { null }, { applied = it() })
        assertTrue(applied)
        var connected = true
        seeks.dispatch(seeks.advance(), { connected }, { admit ->
            connected = false
            assertFalse(admit())
            null
        }, { fail() })
    }
}
