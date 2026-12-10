package io.github.hypercar.carui

/** Compare player-reported anchors within one selected session, track and playback run. */
internal class MediaPlaybackDiagnostics {
    data class Player(val session: Long, val track: Long, val run: Long)
    data class Progress(val extrapolatedMs: Long?, val reportedDeltaMs: Long?, val unattributedEstimateMs: Long?)
    data class QueueEntry(val queueId: Long, val mediaId: String?)

    /** Metadata and the queue must agree independently of the playback callback's active item. */
    class QueueEvidence {
        private data class ItemHistory(val mediaId: String?, var firstTrackRevision: Long? = null)

        private var entries = emptyList<QueueEntry>()
        private val seenItems = mutableMapOf<Long, ItemHistory>()
        private val reassignedQueueIds = mutableSetOf<Long>()
        private var historyComplete = true

        fun replace(queue: List<QueueEntry>?) {
            entries = queue.orEmpty()
            for ((id, mediaId) in entries) {
                remember(id, mediaId?.takeIf { it.isNotBlank() })
            }
        }

        fun observeCallback(queueId: Long?) {
            if (queueId != null && queueId !in seenItems) remember(queueId, null)
        }

        private fun remember(queueId: Long, mediaId: String?) {
            if (!historyComplete) return
            val seen = seenItems[queueId]
            if (seen == null) seenItems[queueId] = ItemHistory(mediaId)
            else if (seen.mediaId != mediaId) reassignedQueueIds.add(queueId)
            if (seenItems.size > 4096) {
                // A long-running player may recycle IDs. Once the bounded history fills, proof is unavailable.
                historyComplete = false
                seenItems.clear()
                reassignedQueueIds.clear()
            }
        }

        fun provenId(mediaId: String?, trackRevision: Long, activeQueueId: Long?): Long? {
            if (!historyComplete || mediaId.isNullOrBlank() || activeQueueId == null || activeQueueId in reassignedQueueIds) return null
            val item = entries.singleOrNull { it.mediaId == mediaId } ?: return null
            if (item.queueId != activeQueueId || entries.count { it.queueId == activeQueueId } != 1) return null
            val seen = seenItems.getValue(activeQueueId)
            val firstTrack = seen.firstTrackRevision
            if (firstTrack == null) seen.firstTrackRevision = trackRevision
            else if (firstTrack != trackRevision) {
                // A second occurrence can reuse the same queue ID and media ID. A callback cannot tell them apart.
                reassignedQueueIds.add(activeQueueId)
                return null
            }
            return activeQueueId
        }
    }

    /** PlaybackState does not identify the media item when a player omits the active queue ID. */
    class ReportAdmission {
        private var selected: Player? = null
        private var provenQueueId: Long? = null
        private var latestReportBootMs = 0L

        fun select(player: Player?, expectedQueueId: Long?, nowMs: Long): Boolean {
            if (selected == player && provenQueueId == expectedQueueId) return false
            selected = player
            provenQueueId = expectedQueueId
            latestReportBootMs = nowMs
            return true
        }

        fun accept(player: Player, callbackQueueId: Long?, updatedAtMs: Long, receivedAtMs: Long): Boolean {
            if (selected != player || provenQueueId == null || provenQueueId != callbackQueueId ||
                updatedAtMs <= latestReportBootMs || updatedAtMs > receivedAtMs) return false
            latestReportBootMs = updatedAtMs
            return true
        }
    }

    private var previousPlayer: Player? = null
    private var previousAnchor: MediaPlaybackPositionAnchor? = null

    fun reset() {
        previousPlayer = null
        previousAnchor = null
    }

    fun observe(nowMs: Long, player: Player?, callbackAnchor: MediaPlaybackPositionAnchor?, durationMs: Long,
                estimatedAnchor: MediaPlaybackPositionAnchor? = null): Progress {
        fun MediaPlaybackPositionAnchor.valid() = player != null && positionMs >= 0 && updatedAtMs in 1..nowMs &&
            speed.isFinite() && speed > 0f
        val current = callbackAnchor?.takeIf { it.valid() }
        val previous = previousAnchor.takeIf { previousPlayer == player }
        val delta = if (current != null && previous != null && current.updatedAtMs > previous.updatedAtMs &&
            current.positionMs >= previous.positionMs && !previous.hasDiscontinuity(current)) {
            current.positionMs - previous.positionMs
        } else null
        previousPlayer = player
        previousAnchor = current
        val unattributed = estimatedAnchor?.takeIf { current == null && it.valid() }?.positionAt(nowMs, 0)
        return Progress(current?.positionAt(nowMs, durationMs), delta, unattributed)
    }
}
