package io.github.hypercar.carui

import android.media.MediaMetadata.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicTrackTextTest {
    @Test fun artworkCannotCrossSessionTrackOrEmbeddedImageChanges() {
        val requests = ArtworkRequests()
        val song = ArtworkOwner(1, 10, listOf("content://cover"), false)
        assertTrue(requests.bind(song))
        val initial = requests.revision
        assertFalse(requests.bind(song.copy()))
        assertTrue(requests.accepts(initial))
        for (next in listOf(song.copy(session = 2), song.copy(track = 11), song.copy(embedded = true),
            song.copy(uris = emptyList()), null)) {
            val pending = requests.revision
            assertTrue(requests.bind(next))
            assertFalse(requests.accepts(pending))
            if (next == null || next.embedded) assertFalse(requests.accepts(requests.revision))
            assertTrue(requests.bind(song))
            assertFalse(requests.accepts(pending))
            assertTrue(requests.accepts(requests.revision))
        }
    }

    @Test fun notificationArtRequiresMatchingTitleArtistAndAnyPublishedToken() {
        val track = MusicTrackText("同名歌", "歌手")
        assertTrue(track.matchesArtwork(" 同名歌 ", "歌手 - 专辑", 1, 1))
        assertTrue(track.matchesArtwork("同名歌", "歌手", 1, null))
        assertFalse(track.matchesArtwork("", "歌手", 1, 1))
        assertFalse(track.matchesArtwork("同名歌", "歌手甲", 1, 1))
        assertFalse(track.matchesArtwork("同名歌", "歌手", 1, 2))
        assertFalse(track.matchesArtwork("上一首", "歌手", 1, 1))
        assertFalse(track.copy(title = "").matchesArtwork("", "歌手", 1, 1))
    }

    @Test fun positionDiscontinuityNeedsFreshTimestampAndSkipsOrdinaryProgress() {
        val prior = MediaPlaybackPositionAnchor(10_000, 1_000, 2f)
        assertFalse(prior.hasDiscontinuity(MediaPlaybackPositionAnchor(12_050, 2_000, 2f)))
        assertFalse(prior.hasDiscontinuity(MediaPlaybackPositionAnchor(80_000, 1_000, 2f)))
        assertTrue(prior.hasDiscontinuity(MediaPlaybackPositionAnchor(30_000, 2_000, 2f)))
        assertTrue(prior.hasDiscontinuity(MediaPlaybackPositionAnchor(4_000, 2_000, 2f)))
    }

    @Test fun displayOnlySessionSuppliesCardText() {
        val fields = mapOf(
            METADATA_KEY_TITLE to " ", METADATA_KEY_ARTIST to "",
            METADATA_KEY_DISPLAY_TITLE to "晴天", METADATA_KEY_DISPLAY_SUBTITLE to "周杰伦",
        )
        assertEquals(MusicTrackText("晴天", "周杰伦"), musicTrackText(fields::get))
    }

    @Test fun trackTagsTakePrecedenceOverDisplayText() {
        val fields = mapOf(
            METADATA_KEY_TITLE to "曲名", METADATA_KEY_ARTIST to "歌手",
            METADATA_KEY_DISPLAY_TITLE to "显示标题", METADATA_KEY_DISPLAY_SUBTITLE to "显示副标题",
            METADATA_KEY_ALBUM_ARTIST to "专辑艺人",
        )
        assertEquals(MusicTrackText("曲名", "歌手"), musicTrackText(fields::get))
        assertEquals("专辑艺人", musicTrackText((fields - METADATA_KEY_ARTIST)::get).artist)
    }
}
