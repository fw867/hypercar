package io.github.hypercar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaPlaybackDiagnosticsTest {
    @Test
    fun delayedOldTrackAndRegressingCallbacksCannotBeStampedWithNewTrack() {
        val reports = MediaPlaybackDiagnostics.ReportAdmission()
        val oldTrack = MediaPlaybackDiagnostics.Player(3, 8, 2)
        val currentTrack = oldTrack.copy(track = 9)
        reports.select(oldTrack, expectedQueueId = 51, nowMs = 10_000)
        assertTrue(reports.accept(oldTrack, callbackQueueId = 51, updatedAtMs = 11_000, receivedAtMs = 11_100))
        reports.select(currentTrack, expectedQueueId = 52, nowMs = 12_000)

        assertFalse(reports.accept(currentTrack, callbackQueueId = 52, updatedAtMs = 11_500, receivedAtMs = 12_100))
        assertFalse(reports.accept(currentTrack, callbackQueueId = 52, updatedAtMs = 12_000, receivedAtMs = 12_100))
        assertFalse(reports.accept(oldTrack, callbackQueueId = 51, updatedAtMs = 12_100, receivedAtMs = 12_200))
        assertTrue(reports.accept(currentTrack, callbackQueueId = 52, updatedAtMs = 13_000, receivedAtMs = 13_100))
        assertFalse(reports.accept(currentTrack, callbackQueueId = 52, updatedAtMs = 12_800, receivedAtMs = 13_200))
        assertFalse(reports.accept(currentTrack, callbackQueueId = 52, updatedAtMs = 13_800, receivedAtMs = 13_200))
        assertTrue(reports.accept(currentTrack, callbackQueueId = 52, updatedAtMs = 14_000, receivedAtMs = 14_100))
    }

    @Test
    fun freshPreviousTuneCallbackCannotProveTheTrackAfterMetadataChanges() {
        val reports = MediaPlaybackDiagnostics.ReportAdmission()
        val queue = MediaPlaybackDiagnostics.QueueEvidence()
        val first = MediaPlaybackDiagnostics.Player(3, 8, 2)
        val second = first.copy(track = 9)
        queue.replace(listOf(MediaPlaybackDiagnostics.QueueEntry(51, "first"), MediaPlaybackDiagnostics.QueueEntry(52, "second")))
        reports.select(first, queue.provenId("first", first.track, 51), 10_000)
        assertFalse(reports.accept(first, 52, updatedAtMs = 11_000, receivedAtMs = 11_100))

        reports.select(second, queue.provenId("second", second.track, 52), 12_000)
        assertFalse(reports.accept(second, null, updatedAtMs = 12_900, receivedAtMs = 13_000))
        assertFalse(reports.accept(second, 51, updatedAtMs = 13_000, receivedAtMs = 13_100))
        assertTrue(reports.accept(second, 52, updatedAtMs = 12_800, receivedAtMs = 13_200))
    }

    @Test
    fun missingAmbiguousOrReassignedQueueIdsCannotProveTheMetadataItem() {
        val queue = MediaPlaybackDiagnostics.QueueEvidence()
        val reports = MediaPlaybackDiagnostics.ReportAdmission()
        val player = MediaPlaybackDiagnostics.Player(3, 8, 2)

        assertNull(queue.provenId("second", player.track, 51))
        queue.replace(listOf(MediaPlaybackDiagnostics.QueueEntry(51, "first"), MediaPlaybackDiagnostics.QueueEntry(55, "first")))
        assertNull(queue.provenId("first", player.track, 51))
        assertNull(queue.provenId(null, player.track, 51))
        queue.replace(listOf(MediaPlaybackDiagnostics.QueueEntry(51, "second"), MediaPlaybackDiagnostics.QueueEntry(52, null)))
        assertNull(queue.provenId("second", player.track, 51))
        reports.select(player, queue.provenId("second", player.track, 51), 10_000)
        assertFalse(reports.accept(player, 51, updatedAtMs = 11_000, receivedAtMs = 11_100))
        assertFalse(reports.accept(player, null, updatedAtMs = 11_000, receivedAtMs = 11_100))

        queue.replace(listOf(MediaPlaybackDiagnostics.QueueEntry(53, "second"), MediaPlaybackDiagnostics.QueueEntry(53, null)))
        assertNull(queue.provenId("second", player.track, 53))
        queue.replace(listOf(MediaPlaybackDiagnostics.QueueEntry(54, "second")))
        assertEquals(54L, queue.provenId("second", player.track, 54))
    }

    @Test
    fun aQueueIdWithAnEarlierUnknownItemCannotBeProvenByLaterMetadata() {
        val queue = MediaPlaybackDiagnostics.QueueEvidence()
        queue.replace(listOf(MediaPlaybackDiagnostics.QueueEntry(51, null)))
        queue.replace(listOf(MediaPlaybackDiagnostics.QueueEntry(51, "second")))

        assertNull(queue.provenId("second", trackRevision = 8, activeQueueId = 51))
    }

    @Test
    fun aPlaybackCallbackBeforeTheQueueCannotBeRetroactivelyAttributed() {
        val queue = MediaPlaybackDiagnostics.QueueEvidence()
        queue.observeCallback(51)
        queue.replace(listOf(MediaPlaybackDiagnostics.QueueEntry(51, "second"), MediaPlaybackDiagnostics.QueueEntry(52, "third")))

        assertNull(queue.provenId("second", trackRevision = 8, activeQueueId = 51))
        queue.observeCallback(52)
        assertEquals(52L, queue.provenId("third", trackRevision = 9, activeQueueId = 52))
    }

    @Test
    fun returningToTheSameQueueItemCannotProveANewTrackOccurrenceAcrossProjections() {
        val queue = MediaPlaybackDiagnostics.QueueEvidence()
        queue.replace(listOf(MediaPlaybackDiagnostics.QueueEntry(51, "a"), MediaPlaybackDiagnostics.QueueEntry(52, "b")))
        val firstA = MediaPlaybackDiagnostics.Player(3, 8, 2)
        val b = firstA.copy(track = 10)
        val secondA = firstA.copy(track = 11)
        val firstProjection = MediaPlaybackDiagnostics.ReportAdmission()
        firstProjection.select(firstA, queue.provenId("a", firstA.track, activeQueueId = 51), 10_000)
        assertTrue(firstProjection.accept(firstA, 51, updatedAtMs = 11_000, receivedAtMs = 11_100))

        // B's metadata can arrive before the active queue item moves from A to B.
        assertNull(queue.provenId("b", trackRevision = 9, activeQueueId = 51))
        assertEquals(52L, queue.provenId("b", b.track, activeQueueId = 52))
        val reconnected = MediaPlaybackDiagnostics.ReportAdmission()
        reconnected.select(secondA, queue.provenId("a", secondA.track, activeQueueId = 51), 15_000)
        assertFalse(reconnected.accept(secondA, 51, updatedAtMs = 16_000, receivedAtMs = 16_100))
        assertNull(queue.provenId("a", firstA.track, activeQueueId = 51))
    }

    @Test
    fun controllerEstimatesWithNewTimestampsDoNotBecomeReportedProgress() {
        val diagnostics = MediaPlaybackDiagnostics()
        val player = MediaPlaybackDiagnostics.Player(3, 8, 2)
        diagnostics.observe(10_000, player, null, 50_000,
            estimatedAnchor = MediaPlaybackPositionAnchor(2_000, 10_000, 1f))
        val later = diagnostics.observe(15_000, player.copy(track = 9), null, 3_000,
            estimatedAnchor = MediaPlaybackPositionAnchor(7_000, 15_000, 1f))

        assertNull(later.extrapolatedMs)
        assertEquals(7_000L, later.unattributedEstimateMs)
        assertNull(later.reportedDeltaMs)
    }

    @Test
    fun cachedAnchorExtrapolationIsNotReportedPlayerProgress() {
        val diagnostics = MediaPlaybackDiagnostics()
        val scope = MediaPlaybackDiagnostics.Player(3, 8, 2)
        val cached = MediaPlaybackPositionAnchor(2_000, 10_000, 1f)

        diagnostics.observe(10_000, scope, cached, 50_000)
        val sameAnchor = diagnostics.observe(15_000, scope, cached, 50_000)
        assertEquals(7_000L, sameAnchor.extrapolatedMs)
        assertNull(sameAnchor.reportedDeltaMs)

        val fresh = diagnostics.observe(20_000, scope, MediaPlaybackPositionAnchor(12_000, 20_000, 1f), 50_000)
        assertEquals(10_000L, fresh.reportedDeltaMs)
    }

    @Test
    fun newTrackSessionPlaybackRunAndUnknownPositionClearComparison() {
        val diagnostics = MediaPlaybackDiagnostics()
        val first = MediaPlaybackDiagnostics.Player(3, 8, 2)
        val newTrack = first.copy(track = 9)
        val newSession = newTrack.copy(session = 4)
        val newRun = newSession.copy(run = 3)

        diagnostics.observe(10_000, first, MediaPlaybackPositionAnchor(2_000, 10_000, 1f), 50_000)
        assertNull(diagnostics.observe(15_000, newTrack, MediaPlaybackPositionAnchor(7_000, 15_000, 1f), 50_000).reportedDeltaMs)
        assertNull(diagnostics.observe(20_000, newSession, MediaPlaybackPositionAnchor(12_000, 20_000, 1f), 50_000).reportedDeltaMs)
        assertNull(diagnostics.observe(25_000, newRun, MediaPlaybackPositionAnchor(17_000, 25_000, 1f), 50_000).reportedDeltaMs)
        val unobserved = diagnostics.observe(30_000, newRun, null, 50_000)
        assertNull(unobserved.extrapolatedMs)
        assertNull(diagnostics.observe(35_000, newRun, MediaPlaybackPositionAnchor(27_000, 35_000, 1f), 50_000).reportedDeltaMs)
    }

    @Test
    fun seekAndFutureTimestampDoNotCountAsObservedProgress() {
        val diagnostics = MediaPlaybackDiagnostics()
        val scope = MediaPlaybackDiagnostics.Player(1, 2, 3)
        diagnostics.observe(10_000, scope, MediaPlaybackPositionAnchor(2_000, 10_000, 1f), 50_000)
        val seek = diagnostics.observe(15_000, scope, MediaPlaybackPositionAnchor(12_000, 15_000, 1f), 50_000)
        assertNull(seek.reportedDeltaMs)
        val future = diagnostics.observe(20_000, scope, MediaPlaybackPositionAnchor(17_000, 20_001, 1f), 50_000)
        assertNull(future.extrapolatedMs)
        assertNull(future.reportedDeltaMs)
    }
}
