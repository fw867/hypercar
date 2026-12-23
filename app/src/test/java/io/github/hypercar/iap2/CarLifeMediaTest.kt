package io.github.hypercar.iap2

import io.github.hypercar.carui.MediaPlaybackDetails
import io.github.hypercar.carui.NowPlaying
import org.junit.Assert.*
import org.junit.Test

class CarLifeMediaTest {
    private val media = CarLifeMedia()
    private val track = NowPlaying(available = true, packageName = "com.baidu.carlife", title = "Song",
        artist = "Artist", album = "Album", durationMs = 123456,
        mediaDetails = MediaPlaybackDetails(sessionRevision = 5, trackRevision = 15))
    private val entry = """{"source":"123","title":"Song","artist":"Artist","album":"Album","duration":123000,"songId":"777","count":9}"""
    private val packet = "[$entry]"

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
