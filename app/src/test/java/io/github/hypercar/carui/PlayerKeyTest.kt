package io.github.hypercar.carui

import android.view.KeyEvent
import org.junit.Assert.*
import org.junit.Test

class PlayerKeyTest {
    @Test fun trackIdentitySurvivesAnEmptyUpdateAndSnapshotBeforeCallback() {
        val a = MusicTrackText("A", "artist")
        val b = MusicTrackText("B", "artist")
        for (withId in listOf(false, true)) {
            val first = "1".takeIf { withId }
            val second = "2".takeIf { withId }
            val current = PlayerTrackBoundary()
            assertFalse(current.observe(first, a))
            assertFalse(current.observe(null, null))
            assertFalse(current.observe("", MusicTrackText("", "")))
            assertTrue(current.observe(second, b)) // refresh wins the race
            assertFalse(current.observe(second, b)) // callback catches up
            assertFalse(current.observe(null, null))
            assertFalse(current.observe(second, b))
            assertTrue(current.observe(first, a))
            assertFalse(PlayerTrackBoundary().observe(second, b)) // new registration
        }
    }

    @Test fun partialMetadataKeepsTheLastTrackIdButNeverReusesItForAnotherTitle() {
        val current = PlayerTrackBoundary()
        val title = MusicTrackText("live", "artist")
        assertFalse(current.observe("1", title))
        assertFalse(current.observe(null, title))
        assertTrue(current.observe("2", title))
        assertFalse(current.observe("2", MusicTrackText("corrected title", "artist")))
        val next = MusicTrackText("next", "artist")
        assertTrue(current.observe(null, next))
        assertFalse(current.observe("3", next))
    }

    @Test fun artistArrivingAfterTheTitleWithoutAMediaIdDoesNotCutTheSameTrackTwice() {
        val current = PlayerTrackBoundary()
        fun observe(title: String, artist: String) = current.observe(null, MusicTrackText(title, artist))
        assertFalse(observe("A", "artist"))
        assertTrue(observe("B", ""))
        assertFalse(observe("B", "singer"))
        assertFalse(observe("B", "  "))
        assertTrue(observe("B", "other singer")) // same title, two known artists
        assertFalse(observe("B", "other singer"))
        assertTrue(observe("A", ""))
        assertFalse(observe("A", "artist"))
    }

    @Test fun steeringSkipNeverRetriesAnUnknownReplyOrPublishesItAsAccepted() {
        for (usage in listOf(0xB5, 0xB6)) for (down in listOf(true, false, null)) for (up in listOf(true, false, null)) {
            val edges = mutableListOf<Int>()
            var fallback = 0
            var notices = 0
            val route = dispatchTrackSkip(usage, { code, action ->
                edges += action
                (if (action == KeyEvent.ACTION_DOWN) down else up) ?: error("lost reply for $code")
            }, { fallback++ }) { notices++ }
            val rejected = down == false && up == false
            val unknown = !rejected && down != true && up != true
            assertEquals(listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP), edges)
            assertEquals(if (rejected) 1 else 0, fallback)
            assertEquals(if (unknown) 0 else 1, notices)
            assertEquals(unknown, route == "selected-session-unconfirmed")
        }
    }

    @Test fun failedMixerNotificationDoesNotDispatchAnotherKey() {
        var fallback = 0
        var reports = 0
        repeat(2) {
            runCatching {
                dispatchTrackSkip(0xB5, { _, _ -> true }, { fallback++ }) {
                    reports++
                    error("mixer retired")
                }
            }
        }
        assertEquals(2, reports)
        assertEquals(0, fallback)
        runCatching {
            dispatchTrackSkip(0xB6, { _, _ -> false }, { error("system dispatch failed") }) { reports++ }
        }
        assertEquals(2, reports)
    }

    @Test fun appleSkipReportsOnceAfterBothEdgesAndOnlyOnConfirmedAcceptance() {
        for (down in listOf(true, false, null)) for (up in listOf(true, false, null)) {
            val key = CarMediaKeys.Receipt(1, 2, 3, 4)
            var reports = 0
            var actions = 0
            val before = System.nanoTime()
            val sent = trackSkipNotice(KeyEvent.KEYCODE_MEDIA_NEXT, key, { key }) { engine, at ->
                assertEquals(4L, engine)
                assertTrue(at in before..System.nanoTime())
                assertEquals(2, actions)
                reports++
            }
            val handled = sendPlayerKey(APPLE_MUSIC_PACKAGE, sent) { action ->
                actions++
                (if (action == KeyEvent.ACTION_DOWN) down else up) ?: error("lost Binder reply")
            }
            assertEquals(if (down == true || up == true) 1 else 0, reports)
            if (!handled) sent?.invoke() // Successful transport fallback after two explicit rejections.
            assertEquals(if (down == true || up == true || (down == false && up == false)) 1 else 0, reports)
        }
    }

    @Test fun skipDispatchIsBoundToItsPlayerSelectionAndEngine() {
        val key = CarMediaKeys.Receipt(1, 2, 3, 4)
        var reports = 0
        var current: CarMediaKeys.Receipt? = key
        fun prepare() = requireNotNull(trackSkipNotice(KeyEvent.KEYCODE_MEDIA_PREVIOUS, key, { current }) { _, _ -> reports++ })
        for (changed in listOf(null, key.copy(engine = 5), key.copy(generation = 2), key.copy(selection = 3))) {
            current = key
            val sent = prepare()
            current = changed
            sent()
        }
        assertEquals(0, reports)
        current = key.copy(timeMs = 4)
        repeat(2) { prepare().invoke() }
        assertEquals(2, reports)
        for (code in listOf(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)) {
            assertNull(trackSkipNotice(code, key, { current }) { _, _ -> fail() })
        }
        assertNull(trackSkipNotice(KeyEvent.KEYCODE_MEDIA_NEXT, key.copy(engine = 0), { current }) { _, _ -> fail() })
    }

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
