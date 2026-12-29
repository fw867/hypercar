package io.github.hypercar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicAppsSelectionTest {
    private val huawei = "com.huawei.music"
    private val qq = "com.tencent.qqmusic"

    @Test fun onlyOneVerifiedPlayingSessionCanSupplyCarWithDisplayMetadata() {
        val candidates = listOf(huawei, qq, "remote")
        fun read(vararg active: String) =
            carWithDisplayPlayer(candidates, { it in active }, MusicApps::isKnownPlayer)
        assertEquals(qq, read(qq))
        assertEquals(huawei, read(huawei))
        assertNull(read())
        assertNull(read(qq, huawei))
        assertNull(read("remote"))
        assertNull(read(qq, "remote"))
    }

    private val first = CarWithDisplayTracks.Song("one", MusicTrackText("First", "Artist"), "Album", 120_000)

    @Test fun droppedDisplayKeepaliveRetriesBeforeTheTenSecondPlayerExpiry() {
        val poll = CarWithDisplayPoll()
        assertTrue(poll.begin(0))
        assertTrue(poll.accept(20, current = true))
        assertFalse(poll.begin(4_999))
        assertTrue(poll.begin(5_000))
        assertFalse(poll.accept(5_020, current = false))
        assertTrue(poll.begin(6_000))
        assertTrue(poll.accept(6_050, current = true))
        assertFalse(poll.begin(10_999))
        assertTrue(poll.begin(11_000))
        assertFalse(poll.accept(13_001, current = true))
        assertTrue(poll.begin(14_000))
    }

    @Test fun displayReadDoesNotSupersedeAPendingQueryUntilItsDeadline() {
        val poll = CarWithDisplayPoll()
        assertTrue(poll.begin(0))
        assertFalse(poll.begin(2_000, awaitingReturn = true))
        assertTrue(poll.begin(2_001)) // latest Binder read failed without delivering a callback
        assertTrue(poll.accept(4_001, current = true))
        assertTrue(poll.begin(4_002, awaitingReturn = true))
        assertTrue(poll.begin(4_003, force = true))
        assertTrue(poll.accept(4_004, current = true))
        poll.retry()
        assertTrue(poll.begin(5_000))
    }

    @Test fun fillingKnownSongFieldsKeepsTheTitleButCannotConfirmASkip() {
        val tracks = CarWithDisplayTracks()
        val titleOnly = first.copy(album = "", durationMs = 0)
        val initial = requireNotNull(tracks.accept(10, titleOnly, 5))
        val withAlbum = first.copy(durationMs = 0)
        assertFalse(tracks.metadataChanged(withAlbum))
        assertEquals(initial, tracks.accept(10, withAlbum, 5))
        assertFalse(tracks.metadataChanged(first))
        assertEquals(initial, tracks.accept(10, first, 5))
        assertTrue(tracks.metadataChanged(first.copy(album = "Different")))
        assertTrue(tracks.metadataChanged(first.copy(id = "two")))
        assertNull(tracks.accept(10, first, 5))

        val skipping = CarWithDisplayTracks()
        skipping.accept(10, titleOnly, 5)
        assertTrue(skipping.playback(true, 20))
        assertFalse(skipping.metadataChanged(first))
        assertNull(skipping.accept(20, first, 5))
        assertFalse(requireNotNull(skipping.accept(20, first.copy(id = "two"), 5)).allowArtwork)

        val unknown = CarWithDisplayTracks()
        unknown.accept(10, titleOnly.copy(id = null), 5)
        assertTrue(unknown.metadataChanged(first.copy(id = null)))
    }

    @Test fun queueChangeHidesTheOldRecordingUntilMetadataCatchesUp() {
        val tracks = CarWithDisplayTracks()
        val prior = requireNotNull(tracks.accept(10, first, 5))
        assertTrue(prior.allowArtwork)
        assertFalse(tracks.playback(true, 10))
        assertTrue(tracks.playback(true, 20))
        assertNull(tracks.accept(20, first, 5))
        assertNull(tracks.accept(20, first, 6))
        assertNull(tracks.accept(null, first.copy(id = null), 0))
        val sameTitle = first.copy(id = "two")
        val changed = requireNotNull(tracks.accept(20, sameTitle, 5))
        assertTrue(changed.revision > prior.revision)
        assertFalse(changed.allowArtwork)
        val fresh = requireNotNull(tracks.accept(20, sameTitle, 7))
        assertTrue(fresh.allowArtwork)
        assertEquals(changed.revision, fresh.revision)
    }

    @Test fun rapidSkipsCannotPublishTheIntermediateBinderReadOrItsCover() {
        var now = 10L
        val tracks = CarWithDisplayTracks { now }
        tracks.accept(10, first, 5)
        val second = first.copy(id = "two", text = MusicTrackText("Second", "Artist"))
        val third = second.copy(id = "three")
        assertTrue(tracks.metadataChanged(second))
        assertTrue(tracks.metadataChanged(third))
        assertTrue(tracks.metadataChanged(third.copy(id = null)))
        assertTrue(tracks.playback(true, 30))
        assertNull(tracks.accept(20, third, 6)) // older queue with the new title
        assertNull(tracks.accept(30, first, 5))
        assertNull(tracks.accept(30, second, 6))
        assertNull(tracks.accept(30, second.copy(id = null), 6))
        now += 50
        assertFalse(requireNotNull(tracks.accept(30, third, 5)).allowArtwork)
        assertTrue(requireNotNull(tracks.accept(30, third, 7)).allowArtwork)
        assertNull(tracks.accept(20, second, 6))
        assertTrue(requireNotNull(tracks.accept(30, third, 7)).allowArtwork)
    }

    @Test fun skipCannotReuseTheCoverOfARejectedIntermediateRead() {
        val second = first.copy(id = "two")
        val third = first.copy(id = "three")
        for (queue in listOf(null, 30L)) {
            val tracks = CarWithDisplayTracks { 100L }
            tracks.accept(queue?.let { 10L }, first, 5)
            tracks.metadataChanged(second)
            tracks.metadataChanged(third)
            tracks.playback(true, queue)
            assertNull(tracks.accept(queue, second, 6))
            assertFalse(requireNotNull(tracks.accept(queue, third, 6)).allowArtwork)
            assertTrue(requireNotNull(tracks.accept(queue, third, 7)).allowArtwork)
            tracks.metadataChanged(second)
            val back = queue?.let { 20L }
            tracks.playback(true, back)
            assertTrue(requireNotNull(tracks.accept(back, second, 6)).allowArtwork)
        }
    }

    @Test fun queueIdDoesNotMakeTheCoverFromTwoSongsAgoCurrent() {
        val tracks = CarWithDisplayTracks { 100L }
        val second = first.copy(id = "two")
        val third = first.copy(id = "three")
        tracks.accept(10, first, 5)
        tracks.playback(true, 20)
        assertTrue(requireNotNull(tracks.accept(20, second, 6)).allowArtwork)
        tracks.playback(true, 30)
        assertFalse(requireNotNull(tracks.accept(30, third, 5)).allowArtwork)
        assertTrue(requireNotNull(tracks.accept(30, third, 7)).allowArtwork)
        tracks.playback(true, 10)
        assertTrue(requireNotNull(tracks.accept(10, first, 5)).allowArtwork)
    }

    @Test fun staleQueueReadWithoutAMetadataCallbackCannotLendItsCover() {
        val tracks = CarWithDisplayTracks { 100L }
        val second = first.copy(id = "two")
        val third = first.copy(id = "three")
        tracks.accept(10, first, 5)
        tracks.playback(true, 30)
        assertNull(tracks.accept(20, second, 6))
        assertFalse(requireNotNull(tracks.accept(30, third, 6)).allowArtwork)
        assertTrue(requireNotNull(tracks.accept(30, third, 7)).allowArtwork)
    }

    @Test fun stalledMetadataCallbacksDoNotBlockAFreshPollOrReviveTheOriginalSong() {
        var now = 0L
        val tracks = CarWithDisplayTracks { now }
        tracks.accept(10, first, 5)
        val second = first.copy(id = "two")
        val third = first.copy(id = "three")
        assertTrue(tracks.metadataChanged(second))
        now = 2_000
        assertTrue(tracks.metadataChanged(second))
        assertNull(tracks.accept(30, third, 6))
        now++
        assertNull(tracks.accept(30, first, 5))
        assertTrue(requireNotNull(tracks.accept(30, third, 7)).allowArtwork)
    }

    @Test fun returningToOriginalQueueBeforeTheIntermediateReadRequiresTheOriginalRecording() {
        for (metadataFirst in listOf(false, true)) {
            val tracks = CarWithDisplayTracks { 100L }
            val initial = requireNotNull(tracks.accept(10, first, 5))
            assertEquals(initial, tracks.accept(null, first, 5))
            val second = first.copy(id = "two")
            assertTrue(tracks.playback(true, 20))
            assertTrue(tracks.metadataChanged(second))
            if (metadataFirst) assertFalse(tracks.metadataChanged(first))
            assertNull(tracks.accept(20, first, 5))
            assertNull(tracks.accept(10, first, 5))
            assertTrue(tracks.playback(true, 10))
            if (!metadataFirst) assertFalse(tracks.metadataChanged(first))
            assertNull(tracks.accept(20, second, 6))
            assertNull(tracks.accept(null, second, 6))
            assertNull(tracks.accept(10, second, 6))
            assertNull(tracks.accept(10, first.copy(id = null), 5))
            assertFalse(tracks.confirmedReturn)
            assertFalse(requireNotNull(tracks.accept(10, first, 6)).allowArtwork)
            val restored = requireNotNull(tracks.accept(10, first, 5))
            assertTrue(restored.revision > initial.revision)
            assertTrue(restored.allowArtwork)
            assertNull(tracks.accept(10, first, 6)) // late B artwork cannot blank the restored A
            assertNull(tracks.accept(20, second, 6))
            assertNull(tracks.accept(10, second, 6))
            assertTrue(tracks.confirmedReturn)
            assertEquals(restored, tracks.accept(10, first, 5))
            assertTrue(tracks.playback(true, 20))
            assertFalse(tracks.confirmedReturn)
            assertTrue(requireNotNull(tracks.accept(20, second, 6)).allowArtwork)
        }
    }

    @Test fun repeatWithoutQueueRequiresBothOriginalCallbackAndFreshPollAfterTheGrace() {
        for (queue in listOf(null, 10L)) {
            var now = 0L
            val tracks = CarWithDisplayTracks { now }
            tracks.accept(queue, first, 5)
            assertTrue(tracks.metadataChanged(first.copy(id = "two")))
            now = 2_001
            assertNull(tracks.accept(queue, first, 5))
            assertFalse(tracks.metadataChanged(first))
            assertTrue(requireNotNull(tracks.accept(queue, first, 5)).allowArtwork)
        }
    }

    @Test fun queueLessReturnSurvivesLateIntermediateCallbacksAndArtwork() {
        var now = 0L
        val tracks = CarWithDisplayTracks { now }
        val initial = requireNotNull(tracks.accept(null, first, 5))
        val second = first.copy(id = "two", text = MusicTrackText("Second", "Artist"))
        val third = second.copy(id = "three")
        assertTrue(tracks.metadataChanged(second))
        assertTrue(tracks.metadataChanged(third))
        assertFalse(tracks.metadataChanged(first))
        now = 1_900
        tracks.metadataChanged(third)
        assertNull(tracks.accept(null, third, 7))
        assertTrue(tracks.awaitingReturnRead)
        now = 2_000
        assertNull(tracks.accept(null, first, 5))
        now++
        val returned = requireNotNull(tracks.accept(null, first, 7))
        assertFalse(returned.allowArtwork)
        assertTrue(returned.revision > initial.revision)
        assertFalse(tracks.awaitingReturnRead)
        assertTrue(tracks.confirmedReturn)
        assertNull(tracks.accept(null, second, 6))
        val restored = requireNotNull(tracks.accept(null, first, 5))
        assertTrue(restored.allowArtwork)
        assertEquals(returned.revision, restored.revision)
        assertNull(tracks.accept(null, first, 7))
        assertNull(tracks.accept(null, first, 6))
        assertEquals(restored, tracks.accept(null, first, 5))
        now += 2_001
        assertFalse(tracks.confirmedReturn)
    }

    @Test fun queueLessPartialOrMissingCallbackNeedsTwoIndependentReadsOfTheOriginal() {
        for (partial in listOf(true, false)) {
            var now = 0L
            val tracks = CarWithDisplayTracks { now }
            tracks.accept(null, first, 5)
            tracks.metadataChanged(first.copy(id = "two"))
            if (partial) tracks.metadataChanged(first.copy(id = null, album = ""))
            now = 2_100
            assertNull(tracks.accept(null, first, 5))
            assertTrue(tracks.awaitingReturnRead)
            now += 2_000
            assertNull(tracks.accept(null, first, 5))
            now++
            assertTrue(requireNotNull(tracks.accept(null, first, 5)).allowArtwork)
            assertFalse(tracks.awaitingReturnRead)
        }
    }

    @Test fun queueLessRealSkipAfterReturnNeedsMatchingFreshMetadata() {
        var now = 0L
        val tracks = CarWithDisplayTracks { now }
        val a = first.copy(id = null)
        val b = a.copy(text = MusicTrackText("Second", "Artist"))
        tracks.accept(null, a, 5)
        tracks.metadataChanged(b)
        assertFalse(requireNotNull(tracks.accept(null, b, 0)).allowArtwork)
        tracks.metadataChanged(a)
        assertTrue(requireNotNull(tracks.accept(null, a, 5)).allowArtwork)
        now = 500
        assertNull(tracks.accept(null, b, 6))
        assertTrue(tracks.confirmedReturn)
        tracks.metadataChanged(b)
        val fresh = requireNotNull(tracks.accept(null, b, 6))
        assertTrue(fresh.allowArtwork)
        assertNull(tracks.accept(null, a, 5))
        assertTrue(tracks.playback(false, null))
        assertFalse(tracks.confirmedReturn)
        assertNull(tracks.accept(null, b, 6))
    }

    @Test fun queueLessSkipImmediatelyAfterReturnSurvivesAnOldReadAndDuplicateCallback() {
        for (lateCallback in listOf(false, true)) for (skipAt in listOf(100L, 1_999L)) {
            var now = 0L
            val tracks = CarWithDisplayTracks { now }
            val a = first.copy(id = null)
            val b = a.copy(text = MusicTrackText("Second", "Artist"))
            val c = a.copy(text = MusicTrackText("Third", "Artist"))
            tracks.accept(null, a, 5)
            tracks.metadataChanged(b)
            tracks.accept(null, b, 6)
            tracks.metadataChanged(a)
            val returned = requireNotNull(tracks.accept(null, a, 5))

            now = skipAt
            tracks.metadataChanged(c)
            if (lateCallback) tracks.metadataChanged(a)
            assertNull(tracks.accept(null, a, 5))
            assertTrue(tracks.awaitingReturnRead)
            now += 1_000  // The fresh read may cross the return deadline.
            val current = requireNotNull(tracks.accept(null, c, 7))
            assertTrue(current.revision > returned.revision)
            assertTrue(current.allowArtwork)
            assertFalse(tracks.awaitingReturnRead)
            assertNull(tracks.accept(null, a, 5))
            assertEquals(current, tracks.accept(null, c, 7))
        }
    }

    @Test fun queueLessConfirmedSkipMayFillMissingFieldsButCannotReuseEitherEarlierCover() {
        val tracks = CarWithDisplayTracks { 100L }
        val a = first.copy(id = null)
        val b = a.copy(text = MusicTrackText("Second", "Artist"))
        val c = a.copy(text = MusicTrackText("Third", "Artist"))
        tracks.accept(null, a, 5)
        tracks.metadataChanged(b)
        tracks.accept(null, b, 6)
        tracks.metadataChanged(a)
        tracks.accept(null, a, 5)
        tracks.metadataChanged(c.copy(album = "", durationMs = 0))
        val title = requireNotNull(tracks.accept(null, c, 6))
        assertFalse(title.allowArtwork)
        assertNull(tracks.accept(null, c, 5))
        val current = requireNotNull(tracks.accept(null, c, 7))
        assertEquals(title.revision, current.revision)
        assertTrue(current.allowArtwork)
        assertNull(tracks.accept(null, c, 6))
        tracks.metadataChanged(b)
        assertTrue(requireNotNull(tracks.accept(null, b, 6)).allowArtwork)
    }

    @Test fun queueLessUnpublishedIntermediateArtworkDoesNotFollowTheNextSkip() {
        var now = 0L
        val tracks = CarWithDisplayTracks { now }
        val a = first.copy(id = null)
        val b = a.copy(text = MusicTrackText("Second", "Artist"))
        val c = a.copy(text = MusicTrackText("Third", "Artist"))
        tracks.accept(null, a, 5)
        tracks.metadataChanged(b)
        tracks.metadataChanged(a)
        assertNull(tracks.accept(null, b, 6))
        now = 2_001
        assertTrue(requireNotNull(tracks.accept(null, a, 5)).allowArtwork)
        tracks.metadataChanged(c)
        assertFalse(requireNotNull(tracks.accept(null, c, 6)).allowArtwork)
        assertTrue(requireNotNull(tracks.accept(null, c, 7)).allowArtwork)
        assertNull(tracks.accept(null, c, 6))
        tracks.metadataChanged(b)
        assertTrue(requireNotNull(tracks.accept(null, b, 6)).allowArtwork)
    }

    @Test fun returningAfterUnillustratedSkipsRestoresTheOriginalGenerationEvenWhenArtArrivesLate() {
        val tracks = CarWithDisplayTracks { 100L }
        tracks.accept(10, first, 5)
        val second = first.copy(id = "two")
        val third = first.copy(id = "three")
        tracks.playback(true, 20)
        assertFalse(requireNotNull(tracks.accept(20, second, 0)).allowArtwork)
        tracks.playback(true, 30)
        assertFalse(requireNotNull(tracks.accept(30, third, 5)).allowArtwork)
        tracks.playback(true, 10)
        tracks.metadataChanged(first)
        val title = requireNotNull(tracks.accept(10, first, 0))
        assertFalse(title.allowArtwork)
        assertNull(tracks.accept(30, third, 6))
        val restored = requireNotNull(tracks.accept(10, first, 5))
        assertEquals(title.revision, restored.revision)
        assertTrue(restored.allowArtwork)
    }

    @Test fun anEarlyIntermediateRecordingFollowsItsOwnQueueBeforeReturning() {
        val tracks = CarWithDisplayTracks { 100L }
        tracks.accept(10, first, 5)
        val next = first.copy(id = "two")
        tracks.metadataChanged(next)
        requireNotNull(tracks.accept(10, next, 6))
        tracks.playback(true, 20)
        tracks.playback(true, 10)
        tracks.metadataChanged(first)
        assertFalse(requireNotNull(tracks.accept(10, first, 6)).allowArtwork)
        assertTrue(requireNotNull(tracks.accept(10, first, 5)).allowArtwork)
    }

    @Test fun newMetadataMayArriveBeforeTheQueueMoves() {
        var now = 0L
        val tracks = CarWithDisplayTracks { now }
        val prior = requireNotNull(tracks.accept(10, first, 5))
        val next = first.copy(text = MusicTrackText("Second", "Artist"), id = null)
        assertTrue(tracks.metadataChanged(next))
        assertFalse(tracks.metadataChanged(first))
        assertNull(tracks.accept(10, first, 5))
        val early = requireNotNull(tracks.accept(10, next, 6))
        assertTrue(early.revision > prior.revision)
        now = 300
        assertFalse(tracks.playback(true, 10))
        assertFalse(tracks.metadataChanged(next))
        assertEquals(early, tracks.accept(10, next, 7))
        assertTrue(tracks.playback(true, 20))
        val current = requireNotNull(tracks.accept(20, next, 6))
        assertTrue(current.allowArtwork)
        assertTrue(current.revision > early.revision)
        assertNull(tracks.accept(30, next, 6))
    }

    @Test fun repeatedReportsDoNotAuthorizeAnotherSkipWithStaleMetadata() {
        var now = 0L
        val tracks = CarWithDisplayTracks { now }
        tracks.accept(10, first, 5)
        val second = first.copy(id = "two", text = MusicTrackText("Second", "Artist"))
        tracks.accept(10, second, 7)
        now = 1_500
        tracks.accept(10, second, 8)
        now = 2_001
        assertTrue(tracks.playback(true, 20))
        assertNull(tracks.accept(20, second, 8))
    }

    @Test fun aMissingCoverCannotBringBackAnEarlierRecordingOnTheNextSkip() {
        val tracks = CarWithDisplayTracks()
        tracks.accept(10, first, 5)
        val second = first.copy(id = "two", text = MusicTrackText("Second", "Artist"))
        assertFalse(requireNotNull(tracks.accept(20, second, 0)).allowArtwork)
        val third = second.copy(id = "three", text = MusicTrackText("Third", "Artist"))
        assertFalse(requireNotNull(tracks.accept(30, third, 5)).allowArtwork)
        assertTrue(requireNotNull(tracks.accept(30, third, 9)).allowArtwork)
    }

    @Test fun progressAndDuplicateMetadataPreserveTheTrackButPauseFencesAQuickResume() {
        val tracks = CarWithDisplayTracks()
        val prior = requireNotNull(tracks.accept(10, first, 5))
        assertFalse(tracks.playback(true, 10))
        assertFalse(tracks.metadataChanged(first))
        assertEquals(prior, tracks.accept(10, first, 6))
        assertTrue(tracks.playback(false, null))
        assertNull(tracks.accept(10, first, 5))
        assertFalse(tracks.playback(false, null))
        assertTrue(tracks.playback(true, 10))
        val resumed = requireNotNull(tracks.accept(10, first, 6))
        assertTrue(resumed.revision > prior.revision)
        assertTrue(tracks.playback(false, null))
        assertTrue(tracks.playback(true, 20))
        assertNull(tracks.accept(20, first, 6))
    }

    @Test fun yandexMusicIsRecognizedAsKnownMusicPlayer() {
        assertTrue(MusicApps.isKnownPlayer("ru.yandex.music"))
    }

    @Test fun soleInstalledPlayerIsShownBeforeMediaSessionStarts() {
        assertEquals(huawei, MusicApps.idlePlayer(listOf(huawei), null, "uninstalled.player"))
    }

    @Test fun selectedPlayerWinsOverDefaultAndUninstalledSelectionFallsBack() {
        assertEquals(huawei, MusicApps.idlePlayer(listOf(huawei, qq), huawei, qq))
        assertEquals(qq, MusicApps.idlePlayer(listOf(huawei, qq), "uninstalled.player", qq))
    }

    @Test fun unspecifiedMultiplePlayersRequireAChoice() {
        assertNull(MusicApps.idlePlayer(listOf(huawei, qq), null, ""))
        assertNull(MusicApps.idlePlayer(emptyList(), huawei, huawei))
    }
}
