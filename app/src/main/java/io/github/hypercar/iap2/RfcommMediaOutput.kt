package io.github.hypercar.iap2

/** Only the session worker may flush these packets, after consuming peer commands. */
internal class RfcommMediaOutput(
    private val engine: Iap2LinkEngine,
    private val lock: Any,
    private val active: () -> Boolean,
    private val currentTrack: () -> Iap2NowPlayingTrack,
    private val currentStatus: () -> Int,
) : Iap2NowPlayingSession.QueuedOutput {
    // Keep RFCOMM's five-second budget, without Wi-Fi's empty-file clear or timeout retry.
    override val recoverArtwork = false

    override fun isCurrentTrack(track: Iap2NowPlayingTrack) = currentTrack() == track

    override fun queueMetadata(metadata: ByteArray, progressOnly: Boolean, canStart: () -> Boolean,
        onDiscarded: () -> Unit, onWritten: (Long) -> Unit): Boolean = synchronized(lock) {
        active() && engine.queueBulkControl(Iap2Csm.encode(Iap2MessageIds.NOW_PLAYING_UPDATE, metadata),
            awaitAck = false, hudMessageId = 0,
            canStart = { canStart() && (!progressOnly || currentStatus() == 1) },
            onDiscarded = onDiscarded, onWrittenAt = onWritten,
            rfcommStopMessageId = Iap2MessageIds.STOP_NOW_PLAYING_UPDATES)
    }

    override fun queueSetup(metadata: ByteArray, setup: ByteArray, canStart: () -> Boolean,
        onDiscarded: () -> Unit, onWritten: (Long) -> Unit, onReferenceWritten: (Long) -> Unit): Boolean = synchronized(lock) {
        active() && engine.queueArtworkSetup(Iap2Csm.encode(Iap2MessageIds.NOW_PLAYING_UPDATE, metadata),
            setup, canStart, { true }, onDiscarded, onWritten, onReferenceWritten)
    }

    // A local CANCEL is independent of the current track or subscription.
    override fun queueFile(bytes: ByteArray, onWritten: ((Long) -> Unit)?) =
        queueData(bytes, { true }, {}, onWritten)

    override fun queueData(bytes: ByteArray, canStart: () -> Boolean, onDiscarded: () -> Unit,
        onWritten: ((Long) -> Unit)?): Boolean = synchronized(lock) {
        active() && engine.queueArtworkData(bytes, canStart, { true }, onDiscarded, onWritten)
    }
}
