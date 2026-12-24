package io.github.hypercar.iap2

import io.github.hypercar.carui.MediaPlaybackDetails
import io.github.hypercar.carui.NowPlaying
import org.junit.Assert.*
import io.github.hypercar.settings.InstrumentMusicMode
import org.junit.Test

class CarLifeMediaTest {
    private val media = CarLifeMedia()
    private val track = NowPlaying(available = true, packageName = "com.baidu.carlife", title = "Song",
        artist = "Artist", album = "Album", durationMs = 123456,
        mediaDetails = MediaPlaybackDetails(sessionRevision = 5, trackRevision = 15))
    private val entry = """{"source":"123","title":"Song","artist":"Artist","album":"Album","duration":123000,"songId":"777","count":9}"""
    private val packet = "[$entry]"

    @Test fun carPlusOnlyFallbackExpiresAndRejectsAmbiguousOrStaleSongs() {
        var now = 0L
        val source = CarLifeMedia { now }
        val empty = NowPlaying()
        source.receive(4, packet, empty)
        assertNull(source.fallback(4, empty))
        source.receive(4, packet, empty, carPlus = true)
        val sample = requireNotNull(source.fallback(4, empty))
        assertEquals("Song", sample.title)
        assertEquals("Artist", sample.artist)
        assertEquals(0, sample.status)
        assertFalse(sample.canSeek)
        assertNull(source.fallback(5, empty))
        assertNull(source.fallback(4, track))
        now = 123000
        assertNull(source.fallback(4, empty))
        for (reset in listOf("", "[]", "[$entry,$entry]", "invalid")) {
            source.receive(4, packet, empty, carPlus = true)
            source.receive(4, reset, empty, carPlus = true)
            assertNull(source.fallback(4, empty))
        }
    }

    @Test fun carPlusOnlyFillsTheSameUntitledSessionAndCannotReappearAfterTakeover() {
        val blank = track.copy(title = "", playbackStatus = 1)
        val matching = packet.replace("\"123\"", "\"com.baidu.carlife\"")
        media.receive(4, matching, blank, carPlus = true)
        media.playerChanged(blank)
        assertEquals("Song", media.fallback(4, blank)?.title)
        assertEquals(1, media.fallback(4, blank)?.status)
        for (other in listOf(track, blank.copy(packageName = "other"), NowPlaying(),
            blank.copy(mediaDetails = blank.mediaDetails.copy(trackRevision = 16)),
            blank.copy(mediaDetails = blank.mediaDetails.copy(sessionRevision = 6)))) {
            media.receive(4, matching, blank, carPlus = true)
            assertNotNull(media.fallback(4, blank))
            media.playerChanged(other)
            assertNull(media.fallback(4, blank))
        }
        for (wrong in listOf(blank.copy(packageName = "other"), blank.copy(artist = "other"),
            blank.copy(durationMs = 222000))) {
            media.receive(4, matching, wrong, carPlus = true)
            assertNull(media.fallback(4, wrong))
        }
    }

    @Test fun carPlusStatusRequiresRealMediaAndReplayCannotExtendExpiry() {
        var time = 10L
        val source = CarLifeMedia { time }
        val empty = NowPlaying()
        source.receive(4, packet, empty, carPlus = true)
        source.mediaStatus(4, 1)
        assertEquals(1, source.fallback(4, empty)?.status)
        source.mediaStatus(4, 2)
        assertEquals(2, source.fallback(4, empty)?.status)
        time += 122999
        source.receive(4, packet, empty, carPlus = true)
        assertNotNull(source.fallback(4, empty))
        time++
        assertNull(source.fallback(4, empty))
        source.receive(5, packet, empty, carPlus = true)
        source.mediaStatus(4, 0)
        assertEquals(0, source.fallback(5, empty)?.status)
        source.mediaStatus(5, 0)
        assertNull(source.fallback(5, empty))
        source.receive(5, packet, empty, carPlus = true)
        source.clearFallback()
        assertNull(source.fallback(5, empty))
    }

    @Test fun expiredCarPlusReplayCannotResurrectButNewTrackOrSessionCan() {
        var time = 0L
        val source = CarLifeMedia { time }
        val none = NowPlaying()
        source.receive(4, packet, none, carPlus = true)
        source.mediaStatus(4, 1)
        val first = source.fallback(4, none)!!
        time = 123001
        source.mediaStatus(4, 1)
        source.receive(4, packet, none, carPlus = true)
        assertNull(source.fallback(4, none))
        source.mediaStatus(4, 2)
        source.mediaStatus(4, 1)
        assertNull(source.fallback(4, none))
        source.receive(4, packet, none, carPlus = true)
        val replay = source.fallback(4, none)!!
        assertNotEquals(first.track(), replay.track())
        source.receive(4, packet.replace("123000", "150000"), none, carPlus = true)
        assertNotEquals(replay.track(), source.fallback(4, none)!!.track())
        source.playerChanged(track)
        assertNull(source.fallback(4, none))
        source.receive(4, packet, track, carPlus = true)
        val plain = Iap2NowPlaying()
        assertNotEquals(plain, source.enrich(4, track, plain))
        source.playerChanged(none)
        source.playerChanged(track)
        assertEquals(plain, source.enrich(4, track, plain))
        source.receive(5, packet, none, carPlus = true)
        assertNotEquals(first.track(), source.fallback(5, none)!!.track())
    }

    @Test fun queuedDisplayRejectsOldLineAndOldRestorationAfterResumeOrSeek() {
        val source = Iap2NowPlayingSource
        val playing = track.copy(playing = true, playbackStatus = 1, lyricRevision = 7)
        val sample = Iap2NowPlaying(track.title, track.artist, track.album, status = 1,
            appBundleId = track.packageName, details = track.mediaDetails, lyricOwner = 4, lyricRevision = 7)
        for (mode in listOf(InstrumentMusicMode.Lyrics, InstrumentMusicMode.Mixed)) {
            val line = source.display(sample, mode, "first")
            assertTrue(source.matchesDisplay(line, playing, mode, "first"))
            assertFalse(source.matchesDisplay(line, playing, mode, "second"))
            assertFalse(source.matchesDisplay(line, playing, mode, null))
            assertFalse(source.matchesDisplay(line, playing.copy(lyricRevision = 8), mode, "first"))
            assertFalse(source.matchesDisplay(line, playing.copy(title = "changed"), mode, "first"))
            val paused = playing.copy(playing = false, playbackStatus = 2, lyricRevision = 8)
            val plain = sample.copy(status = 2, lyricRevision = 8)
            assertTrue(source.matchesDisplay(plain, paused, mode, null))
            assertFalse(source.matchesDisplay(plain, paused.copy(positionMs = 500), mode, null))
            assertFalse(source.matchesDisplay(plain, playing.copy(lyricRevision = 9), mode, "first"))
            assertFalse(source.matchesDisplay(sample, playing, mode, "first"))
        }
    }

    @Test fun carPlusRejectsLateDurationChangeAndRetiredCleanup() {
        val blank = track.copy(title = "", durationMs = 0)
        val matching = packet.replace("\"123\"", "\"com.baidu.carlife\"")
        media.receive(4, matching, blank, carPlus = true)
        assertNotNull(media.fallback(4, blank))
        val changed = blank.copy(durationMs = 130000)
        assertNull(media.fallback(4, changed))
        media.playerChanged(changed)
        assertNull(media.fallback(4, blank))
        media.mediaStatus(4, 1)
        media.retire(4)
        media.receive(5, packet, NowPlaying(), carPlus = true)
        val fresh = media.fallback(5, NowPlaying())!!
        assertEquals(0, fresh.status)
        media.mediaStatus(5, 1)
        media.retire(4)
        assertEquals(1, media.fallback(5, NowPlaying())!!.status)
        media.receive(5, packet.replace("\"123\"", "\"456\""), NowPlaying(), carPlus = true)
        assertNotEquals(fresh.track(), media.fallback(5, NowPlaying())!!.track())
    }

    @Test fun lyricsOnlyChangeDisplayFieldsWhilePlaying() {
        val original = Iap2NowPlaying("Song", "Artist", status = 1, canSeek = true)
        val source = Iap2NowPlayingSource
        val lyrics = source.display(original, InstrumentMusicMode.Lyrics, "line")
        val mixed = source.display(original, InstrumentMusicMode.Mixed, "line")
        assertEquals(original.track(), lyrics.track())
        assertEquals(original.track(), mixed.track())
        assertArrayEquals(original.copy(title = "line", artist = "Song").body(null), lyrics.body(null))
        assertArrayEquals(original.copy(artist = "line").body(null), mixed.body(null))
        assertSame(original, source.display(original, InstrumentMusicMode.Standard, "line"))
        assertSame(original, source.display(original, InstrumentMusicMode.Lyrics, null))
        val paused = original.copy(status = 2)
        assertSame(paused, source.display(paused, InstrumentMusicMode.Mixed, "line"))
    }

    @Test fun artworkKeyIsStableAcrossPositionChangesButNotReplayedTracksOrRecreatedPlayers() {
        val first = Iap2NowPlayingSource.artworkKey(track)
        assertEquals(first, Iap2NowPlayingSource.artworkKey(track.copy(positionMs = 4000, playing = true)))
        for (details in listOf(track.mediaDetails.copy(sessionRevision = 6), track.mediaDetails.copy(trackRevision = 16))) {
            assertNotEquals(first, Iap2NowPlayingSource.artworkKey(track.copy(mediaDetails = details)))
        }
        assertNull(Iap2NowPlayingSource.artworkKey(track.copy(available = false)))
    }

    @Test fun explicitSubscriptionOnlyAddsMissingWireFieldsAndKeepsArtworkAndSeekIdentity() {
        media.receive(4, packet, track)
        val original = Iap2NowPlaying(title = track.title, artist = track.artist, album = track.album,
            appBundleId = track.packageName, details = track.mediaDetails, durationMs = track.durationMs)
        val supplemented = media.enrich(4, track, original)
        assertEquals(original.track(), supplemented.track())
        assertArrayEquals(original.body(null), supplemented.body(null))
        val session = Iap2NowPlayingSession({ supplemented })
        session.authenticated()
        val request = Iap2Csm.group(0, Iap2Csm.param(0, byteArrayOf())) +
            Iap2Csm.group(1, Iap2Csm.param(3, byteArrayOf()))
        session.handle(Iap2Csm.Frame(0x5000, request))
        val sent = session.poll(0, 2048, true).filterIsInstance<Iap2NowPlayingSession.Output.Control>().single()
        assertArrayEquals(Iap2Csm.group(0, Iap2Csm.u64(0, 777)) + Iap2Csm.group(1, Iap2Csm.u32(3, 9)), sent.body)
        val known = original.copy(details = original.details.copy(itemId = 22, queueCount = 7))
        assertArrayEquals(known.body(null, true), media.enrich(4, track, known).body(null, true))
    }

    @Test fun replayPlayerSwitchAndNewEngineCannotReuseAnEarlierBinding() {
        val np = Iap2NowPlaying()
        media.receive(4, packet, track)
        assertNotEquals(np, media.enrich(4, track.copy(playing = false, positionMs = 58), np))
        assertEquals(np, media.enrich(null, track, np))
        assertEquals(np, media.enrich(5, track, np))
        assertEquals(np, media.enrich(4, track.copy(packageName = "another"), np))
        assertEquals(np, media.enrich(4, track.copy(mediaDetails = track.mediaDetails.copy(trackRevision = 17)), np))
        assertEquals(np, media.enrich(4, track.copy(mediaDetails = track.mediaDetails.copy(sessionRevision = 6)), np))
        media.receive(4, "", track)
        assertEquals(np, media.enrich(4, track, np))
    }

    @Test fun staleSongsAmbiguousListsAndOtherPlayersCannotSupplyQueueOrId() {
        val np = Iap2NowPlaying()
        val another = entry.replace("Song", "Other")
        media.receive(4, "[$another,$entry]", track)
        assertNotEquals(np, media.enrich(4, track, np))
        listOf("[$another]", "[$entry,$entry]", packet.replace("Artist", "Album-Artist"),
            packet.replace("Album", "Another"), packet.replace("123000", "130000"),
            packet.replace("123\"", "another.player\""), "[]", "{}").forEach {
            val clean = CarLifeMedia()
            clean.receive(4, it, track)
            assertEquals(it, np, clean.enrich(4, track, np))
        }
        val qq = track.copy(packageName = "com.tencent.qqmusic")
        media.receive(5, packet, qq)
        assertEquals(np, media.enrich(5, qq, np))
        media.receive(5, packet.replace("123\"", "com.tencent.qqmusic\""), qq)
        assertNotEquals(np, media.enrich(5, qq, np))
    }

    @Test fun carlifeMetadataWithoutMediaSessionFeedsStandaloneNowPlaying() {
        val noSession = NowPlaying()
        media.receive(4, packet, noSession)
        assertEquals(0, media.fallbackStatus(4))
        media.mediaStatus(4, 1)
        val snapshot = requireNotNull(media.fallbackSnapshot(4))
        assertEquals("Song", snapshot.title)
        assertEquals("Artist", snapshot.artist)
        assertEquals("Album", snapshot.album)
        assertEquals(123000L, snapshot.durationMs)
        assertEquals(777L, snapshot.carLifeItemId)
        assertEquals(9, snapshot.details.queueCount)
        assertEquals(1, snapshot.status)
        assertEquals("CarLife", snapshot.appName)
        assertNull(media.fallbackSnapshot(5))
        assertNull(media.fallbackSnapshot(null))
        assertNull(media.fallbackTrack(5))
        assertEquals(1, media.fallbackStatus(4))
        media.receive(4, packet.replace("Artist", " "), noSession)
        assertNull(media.fallbackSnapshot(4))
        media.receive(4, packet, noSession)
        assertNotNull(media.fallbackSnapshot(4))
        media.clearFallback()
        assertNull(media.fallbackSnapshot(4))
        media.receive(4, "", noSession)
        assertNull(media.fallbackSnapshot(4))
        media.receive(4, "[$entry,$entry]", noSession)
        assertNull(media.fallbackSnapshot(4))
        media.receive(4, packet, track)
        assertNull(media.fallbackSnapshot(4))
    }

    @Test fun replacementInitKeepsNewCmdArtworkButSessionResetClearsIt() {
        val none = NowPlaying()
        val art = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 7)
        media.receive(4, packet, none)
        media.mediaStatus(4, 1)
        media.receive(4, packet.replace("Song", "Next"), none, art)
        media.mediaStatus(4, 3)
        assertEquals(0, media.fallbackStatus(4))
        assertEquals("Next", media.fallbackSnapshot(4)?.title)
        media.mediaStatus(4, 1)
        assertArrayEquals(art, media.fallbackSnapshot(4)?.artwork)
        media.receive(4, "", none)
        media.mediaStatus(5, 1)
        assertNull(media.fallbackSnapshot(5))
        media.receive(5, packet.replace("Song", "Next"), none)
        assertNull(media.fallbackSnapshot(5)?.artwork)
    }

    @Test fun carlifeArtworkIsRetainedForTheSameTrackAndClearedOnReset() {
        val noSession = NowPlaying()
        val art = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 7)
        media.receive(4, packet, noSession)
        media.receive(4, packet, noSession, art)
        assertArrayEquals(art, media.fallbackSnapshot(4)?.artwork)
        media.receive(4, packet, noSession)
        assertArrayEquals(art, media.fallbackSnapshot(4)?.artwork)
        media.receive(4, packet.replaceFirst("123", "456"), noSession)
        assertNull(media.fallbackSnapshot(4)?.artwork)
        media.receive(4, packet, noSession, art)
        assertArrayEquals(art, media.fallbackSnapshot(4)?.artwork)
        media.receive(4, packet, noSession, byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte()))
        assertArrayEquals(art, media.fallbackSnapshot(4)?.artwork)
        media.receive(4, packet, noSession, ByteArray(256 * 1024 + 1))
        assertArrayEquals(art, media.fallbackSnapshot(4)?.artwork)
        media.receive(4, packet.replace("Song", "Next"), noSession)
        assertNull(media.fallbackSnapshot(4)?.artwork)
        media.receive(4, packet, noSession, art)
        media.receive(4, "", noSession)
        assertNull(media.fallbackSnapshot(4))
    }

    @Test fun identicalTrackAcrossPlayersOrAfterTakeoverInvalidatesPendingArtwork() {
        val none = NowPlaying()
        val art = byteArrayOf(-1, -40, -1, 7)
        media.receive(4, packet, none, art)
        val original = media.fallbackTrack(4)
        media.mediaStatus(4, 2)
        media.mediaStatus(4, 1)
        assertEquals(original, media.fallbackTrack(4))
        assertArrayEquals(art, media.fallbackSnapshot(4)?.artwork)
        media.receive(4, packet.replaceFirst("123", "456"), none)
        assertNotEquals(original, media.fallbackTrack(4))
        assertNull(media.fallbackSnapshot(4)?.artwork)
        media.receive(4, packet, track)
        assertNull(media.fallbackTrack(4))
        media.receive(4, packet, none)
        assertNotEquals(original, media.fallbackTrack(4))
        assertNull(media.fallbackSnapshot(4)?.artwork)
        media.receive(4, packet, none, art)
        media.receive(4, packet.replace("123000", "130000"), none)
        assertNull(media.fallbackSnapshot(4)?.artwork)
    }

    @Test fun pauseStopResetAndPlaylistCannotLeaveStalePlayback() {
        val none = NowPlaying()
        media.mediaStatus(4, 3)
        media.receive(4, packet, none)
        assertEquals(0, media.fallbackStatus(4))
        for (status in listOf(1, 2, 1)) {
            media.mediaStatus(4, status)
            assertEquals(status, media.fallbackStatus(4))
        }
        media.receive(4, "[$entry,$entry]", none)
        assertNull(media.fallbackSnapshot(4))
        media.receive(4, packet, none)
        media.mediaStatus(4, 0)
        assertNull(media.fallbackSnapshot(4))
        media.mediaStatus(4, 1)
        media.receive(4, "", none)
        media.receive(4, packet, none)
        assertEquals(0, media.fallbackStatus(4))
        media.receive(4, packet, track)
        assertNull(media.fallbackSnapshot(4))
    }

    @Test fun missingSourceAndInconsistentQueueCannotInventPlaybackDetails() {
        val original = Iap2NowPlaying(details = track.mediaDetails.copy(queueIndex = 9))
        for (source in listOf("", "unknown")) {
            media.receive(4, packet.replace("\"123\"", "\"$source\""), track)
            assertEquals(original, media.enrich(4, track, original))
        }
        media.receive(4, packet, track)
        val supplemented = media.enrich(4, track, original)
        assertEquals(777L, supplemented.carLifeItemId)
        assertNull(supplemented.details.queueCount)
    }
}
