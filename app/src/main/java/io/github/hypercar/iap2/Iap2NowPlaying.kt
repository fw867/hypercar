package io.github.hypercar.iap2

import io.github.hypercar.carui.MediaPlaybackDetails
import io.github.hypercar.carui.MediaPlaybackPositionAnchor
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.math.roundToInt

internal data class Iap2NowPlayingTrack(val app: String, val item: Long?, val title: String, val artist: String, val album: String, val sessionRevision: Long = 0, val trackRevision: Long = 0)

/** Immutable snapshot; providers must return cached data without Binder or bitmap work. */
data class Iap2NowPlaying(
    val title: String = "", val artist: String = "", val album: String = "",
    val appName: String = "", val durationMs: Long = 0, val elapsedMs: Long = 0,
    val status: Int = 0, val artwork: ByteArray? = null,
    val appBundleId: String = "",
    val details: MediaPlaybackDetails = MediaPlaybackDetails(),
    val artworkPending: Boolean = false,
    val positionAnchor: MediaPlaybackPositionAnchor? = null,
    val canSeek: Boolean = false,
    // Wire-only fallback. A late CarLife identifier must not invalidate seek or artwork callbacks.
    val carLifeItemId: Long? = null,
    // Only the display fields change on lyric boundaries. Track, artwork and seek keep their identity.
    val displayTitle: String? = null,
    val displayArtist: String? = null,
    internal val fallbackOwner: Long? = null,
    internal val displayPlayerOwner: Long? = null,
    internal val lyricOwner: Long? = null,
    internal val lyricRevision: Long = 0,
) {
    internal fun track() = Iap2NowPlayingTrack(appBundleId, details.itemId, title, artist, album, details.sessionRevision, details.trackRevision)
    internal fun elapsedParameter() = Iap2Csm.u32(1, elapsedMs.coerceIn(0, 0xffff_ffffL))
    internal fun atPollTime(nowMs: Long): Iap2NowPlaying =
        if (status == 1 && positionAnchor != null) copy(elapsedMs = positionAnchor.positionAt(nowMs, durationMs)) else this

    fun body(artworkId: Int?, explicitPlayback: Boolean = false): ByteArray {
        // Bound UTF-8 fields as well as numeric values; a bad player must not exhaust CSM u16.
        fun text(id: Int, value: String) = Iap2Csm.string(id, value.replace("\u0000", "").take(192))
        fun millis(value: Long) = value.coerceIn(0, 0xffff_ffffL)
        val item = ByteArrayOutputStream().apply {
            if (explicitPlayback) (details.itemId ?: carLifeItemId)?.let { write(Iap2Csm.u64(0, it)) }
            write(text(1, displayTitle ?: title))
            write(Iap2Csm.u32(4, millis(durationMs)))
            write(text(6, album))
            if (explicitPlayback) {
                details.trackNumber?.let { write(Iap2Csm.u16(7, it)) }
                details.trackCount?.let { write(Iap2Csm.u16(8, it)) }
                details.discNumber?.let { write(Iap2Csm.u16(9, it)) }
            }
            write(text(12, displayArtist ?: artist))
            if (explicitPlayback) {
                if (details.genre.isNotBlank()) write(text(16, details.genre))
                if (details.composer.isNotBlank()) write(text(18, details.composer))
                // No remote like/ban command handler. The player may still publish its current rating.
                write(Iap2Csm.u8(21, 0))
                write(Iap2Csm.u8(22, 0))
                details.liked?.let { write(Iap2Csm.u8(23, if (it) 1 else 0)) }
            }
            artworkId?.takeIf { it in 0x80..0xff }?.let { write(Iap2Csm.u8(26, it)) }
        }
        val playback = ByteArrayOutputStream().apply {
            write(Iap2Csm.u8(0, status.coerceIn(0, 2)))
            write(elapsedParameter())
            if (explicitPlayback) {
                details.queueIndex?.let { write(Iap2Csm.u32(2, it.toLong())) }
                write(Iap2Csm.u32(3, details.queueCount?.toLong() ?: 0))
            }
            write(text(7, appName))
            if (explicitPlayback) {
                val speed = details.speed?.takeIf { it.isFinite() && it in 0f..655.35f }
                write(Iap2Csm.u16(12, speed?.let { (it * 100).roundToInt() } ?: 0))
                write(Iap2Csm.u8(13, if (canSeek) 1 else 0))
                write(Iap2Csm.u8(14, 0))
                write(text(16, appBundleId))
            }
        }
        return Iap2Csm.param(0, item.toByteArray()) + Iap2Csm.param(1, playback.toByteArray())
    }
}

/** One subscription and artwork transaction per authenticated transport. No extra worker threads. */
internal class Iap2NowPlayingSession(
    private val snapshot: () -> Iap2NowPlaying = { Iap2NowPlaying() },
    private val log: (String) -> Unit = {},
    private val initializeArtworkWithEmptyFile: Boolean = false,
    private val requestSeek: (Long, Iap2NowPlayingTrack, () -> Boolean) -> Unit = { _, _, _ -> },
    private val artworkSnapshot: () -> Iap2NowPlaying = snapshot,
    private val onStart: () -> Unit = {},
    private val onWrittenUpdate: () -> Unit = {},
    private val displayCurrent: (Iap2NowPlaying) -> Boolean = { true },
) {
    interface QueuedOutput {
        val recoverArtwork: Boolean get() = true
        fun queueMetadata(metadata: ByteArray, progressOnly: Boolean, canStart: () -> Boolean,
            onDiscarded: () -> Unit, onWritten: (Long) -> Unit): Boolean
        fun queueSetup(metadata: ByteArray, setup: ByteArray, canStart: () -> Boolean,
            onDiscarded: () -> Unit, onWritten: (Long) -> Unit, onReferenceWritten: (Long) -> Unit): Boolean
        fun queueFile(bytes: ByteArray, onWritten: ((Long) -> Unit)? = null): Boolean
        fun queueData(bytes: ByteArray, canStart: () -> Boolean, onDiscarded: () -> Unit,
            onWritten: ((Long) -> Unit)?): Boolean
        fun isCurrentTrack(track: Iap2NowPlayingTrack): Boolean
    }

    sealed class Output {
        class Control(val body: ByteArray) : Output()
        class File(val bytes: ByteArray) : Output()
    }
    @Volatile private var authenticated = false
    @Volatile private var subscribed = false
    private enum class ReceivePolicy { UNDECLARED, ADVERTISED, FIRST_SNAPSHOT_ONLY, WITHDRAWN }
    private var receivePolicy = ReceivePolicy.UNDECLARED
    @Volatile private var subscriptionGeneration = 0L
    // An empty legacy Start requests the compatibility snapshot; explicit groups select fields.
    private var requested: Map<Int, Set<Int>>? = null
    private var force = false
    private var nextPoll = 0L
    private var lastSample: Iap2NowPlaying? = null
    private var lastBody: ByteArray? = null
    // The incomplete-declaration exception is link-wide. A later explicit mask can
    // still introduce fields that have never appeared on this authenticated link.
    private var firstUpdateSent = false
    private val unreportedDefaults = initialDefaults.toMutableMap()
    private var lastProgressAt = 0L
    // Device -> accessory uses the high half; xiap2 starts at 0x80 and wraps after 0xff.
    private var nextArtworkId = 0x80
    private var artwork: ByteArray? = null
    @Volatile private var artworkId: Int? = null
    @Volatile private var pending: Transfer? = null
    private var cancelId: Int? = null
    private var cancellationWriting: Any? = null
    private var metadataWriting: Any? = null
    private var queuedTrack: Iap2NowPlayingTrack? = null
    private var retriedArtwork: ByteArray? = null
    private var diagnostics = 0
    private var artworkInitializationAttempted = false
    private var publishedRealArtwork = false
    private var artworkClearAttempted = false
    private class Transfer(val id: Int, val bytes: ByteArray, var deadline: Long?, val queued: Boolean,
        val recovery: Boolean) {
        @Volatile var stopped = false
        @Volatile var dataGeneration = 0L
        var referenceWrittenAt: Long? = null
        var setupWrittenAt: Long? = null
        val setupWritten get() = !queued || setupWrittenAt != null
        val writeWaitMs get() = if (recovery) FILE_WRITE_WAIT_MS else FILE_REPLY_WAIT_MS
        var writeDeadline: Long? = null
        var started = false
        var paused = false
        var pauseReplyPending = false
        var pauseReplyWriting = false
        var rewindUnwrittenData = false
        var queuedChunks = 0
        var offset = 0
        var writtenOffset = 0
        var endSent = false
        var finalWrittenAt: Long? = null
        val finalWritten get() = finalWrittenAt != null
    }
    val hasFileWork: Boolean get() = pending != null || cancelId != null
    val metadataUpdatesActive: Boolean get() = authenticated && subscribed &&
        receivePolicy != ReceivePolicy.WITHDRAWN &&
        (receivePolicy != ReceivePolicy.FIRST_SNAPSHOT_ONLY || !firstUpdateSent)
    val awaitingSetupWrite: Boolean get() = pending?.setupWritten == false
    val awaitingFileWrite: Boolean get() = pending?.let { it.queued && !it.finalWritten } == true
    fun authenticated() { authenticated = true }
    fun declareReceiveSupport(ids: Set<Int>?) {
        if (ids == null) return
        val previous = receivePolicy
        receivePolicy = when {
            Iap2MessageIds.NOW_PLAYING_UPDATE in ids -> ReceivePolicy.ADVERTISED
            // xiap2 answers the first explicit Start even for an incomplete initial list.
            // Once support or an active subscription is withdrawn, it needs a fresh declaration.
            ids.isNotEmpty() && !subscribed && !firstUpdateSent &&
                previous in setOf(ReceivePolicy.UNDECLARED, ReceivePolicy.FIRST_SNAPSHOT_ONLY) -> ReceivePolicy.FIRST_SNAPSHOT_ONLY
            else -> ReceivePolicy.WITHDRAWN
        }
        if (previous == receivePolicy || (previous == ReceivePolicy.UNDECLARED && receivePolicy == ReceivePolicy.ADVERTISED)) return
        subscriptionGeneration++
        if (receivePolicy == ReceivePolicy.WITHDRAWN) withdrawArtwork()
        force = subscribed
    }
    fun restartLink() { val wasAuthenticated = authenticated; reset(); authenticated = wasAuthenticated }
    fun reset() {
        authenticated = false; subscribed = false; requested = null; force = false; nextPoll = 0
        receivePolicy = ReceivePolicy.UNDECLARED
        lastBody = null; lastSample = null; pending = null; cancelId = null; artwork = null; artworkId = null
        cancellationWriting = null; queuedTrack = null; retriedArtwork = null
        subscriptionGeneration++; metadataWriting = null
        firstUpdateSent = false; lastProgressAt = 0L
        unreportedDefaults.putAll(initialDefaults)
        artworkInitializationAttempted = false
        publishedRealArtwork = false; artworkClearAttempted = false
        // Preserve the allocation cursor across link resynchronization on the same transport.
    }
    fun handle(frame: Iap2Csm.Frame): Boolean = when (frame.messageId) {
        0x5003 -> {
            val fields = Iap2Csm.parseParams(frame.body)
            val position = fields.singleOrNull()?.takeIf {
                it.id == 0 && it.value.size == 4 && frame.body.size == 8
            }?.value?.fold(0L) { value, byte -> (value shl 8) or (byte.toLong() and 255) }
            val sample = if (authenticated && subscribed && position != null) runCatching(snapshot).getOrNull() else null
            if (position != null && sample?.canSeek == true) {
                val generation = subscriptionGeneration
                val track = sample.track()
                val target = position.coerceAtMost(sample.durationMs.takeIf { it > 0 } ?: 0xffff_ffffL)
                requestSeek(target, track) {
                    authenticated && subscribed && generation == subscriptionGeneration &&
                        runCatching(snapshot).getOrNull()?.let { it.canSeek && it.track() == track } == true
                }
            }
            true
        }
        Iap2MessageIds.START_NOW_PLAYING_UPDATES -> {
            val groups = Iap2Csm.parseParams(frame.body)
            val fields = groups.associate { it.id to Iap2Csm.parseParams(it.value) }
            if (fields.size != groups.size || groups.sumOf { it.value.size + 4 } != frame.body.size ||
                groups.any { group -> fields.getValue(group.id).sumOf { it.value.size + 4 } != group.value.size }) {
                note("malformed Start ignored body_bytes=${frame.body.size}")
            } else {
                val next = if (frame.body.isEmpty()) null else fields.mapValues { (_, values) -> values.map { it.id }.toSet() }
                val hadArtwork = subscribed && wants(0, 26)
                if (!subscribed || next != requested) subscriptionGeneration++
                requested = next
                if (hadArtwork && !wants(0, 26)) withdrawArtwork()
                note("Start body_bytes=${frame.body.size} fields=${requested?.entries?.take(8)?.associate { it.key to it.value.sorted().take(32) } ?: "legacy-default"}; values omitted")
                val unsupported = requested?.mapValues { (group, ids) ->
                    ids - supportedFields[group].orEmpty() - initialDefaults[group].orEmpty().map { it.id }.toSet()
                }?.filterValues { it.isNotEmpty() }
                if (!unsupported.isNullOrEmpty()) note("requested unsupported fields=${unsupported.entries.take(8).associate { it.key to it.value.sorted().take(32) }}; values omitted")
                subscribed = true; force = true; nextPoll = 0
                lastSample = null
                onStart()
            }
            true
        }
        Iap2MessageIds.STOP_NOW_PLAYING_UPDATES -> {
            stopUpdates()
            true
        }
        else -> false
    }
    fun stopUpdates() {
        subscriptionGeneration++
        subscribed = false; lastBody = null; lastSample = null
        withdrawArtwork()
    }
    private fun cancelPending() { pending?.let { cancelId = it.id }; pending = null }
    private fun withdrawArtwork() {
        if (awaitingSetupWrite) pending?.stopped = true else cancelPending()
        artwork = null; artworkId = null; artworkClearAttempted = false
    }
    private fun queueCancellation(output: QueuedOutput): Boolean {
        if (cancellationWriting != null) return true
        val id = cancelId ?: return false
        val ticket = Any()
        cancellationWriting = ticket
        if (output.queueFile(byteArrayOf(id.toByte(), 2)) {
                if (cancellationWriting === ticket) cancellationWriting = null
            }) {
            cancelId = null
        } else cancellationWriting = null
        return cancelId != null || cancellationWriting != null
    }

    fun responseDeadlineReached(now: Long) = pending?.deadline?.let { now >= it } == true

    private fun expirePending(now: Long, allowResponseExpiry: Boolean = true): Boolean {
        val transfer = pending ?: return false
        if (!allowResponseExpiry && transfer.deadline != null) return false
        val deadline = transfer.deadline ?: transfer.writeDeadline ?: return false
        if (now < deadline) return false
        note("artwork ${if (transfer.writeDeadline != null) "socket write" else "response"} timeout; retain media metadata")
        cancelPending(); artworkId = null; force = subscribed
        if (transfer.recovery && transfer.bytes.isNotEmpty() && retriedArtwork !== transfer.bytes) {
            retriedArtwork = transfer.bytes
            artwork = null
        }
        return true
    }
    fun fileResponse(bytes: ByteArray, now: Long, arrivedAt: Long = now): Boolean {
        if (!authenticated || bytes.size != 2) return false
        val transfer = pending ?: return false
        if ((bytes[0].toInt() and 255) != transfer.id) return false
        val command = bytes[1].toInt() and 255
        // RFCOMM can reject the ID announced in the preceding NowPlayingUpdate
        // while the separate SETUP is still waiting for an ACK window.
        val rejectedReference = (command == 2 || command == 6) &&
            transfer.referenceWrittenAt?.let { arrivedAt >= it } == true
        if (!rejectedReference && (!transfer.setupWritten || transfer.setupWrittenAt?.let { arrivedAt < it } == true))
            return false
        // Judge peer responses on receipt, then give local writes their own deadline.
        if (expirePending(arrivedAt)) return true
        when (command) {
            1 -> if ((!transfer.started || transfer.paused) && !transfer.finalWritten) {
                transfer.started = true
                transfer.paused = false
                transfer.deadline = (now + FILE_REPLY_WAIT_MS).takeUnless { transfer.queued }
                if (transfer.queued) transfer.writeDeadline = now + transfer.writeWaitMs
                note("artwork START id=0x${transfer.id.toString(16)} bytes=${transfer.bytes.size}")
            }
            3 -> if (transfer.started && !transfer.paused && !transfer.finalWritten &&
                (transfer.queued || !transfer.endSent)) {
                transfer.paused = true
                transfer.pauseReplyPending = true
                transfer.rewindUnwrittenData = transfer.queued
                transfer.dataGeneration++
                transfer.writeDeadline = (now + transfer.writeWaitMs).takeIf { transfer.queued }
                transfer.deadline = (now + FILE_REPLY_WAIT_MS).takeUnless { transfer.queued }
                return true
            }
            5 -> if (!transfer.queued || transfer.finalWrittenAt?.let { arrivedAt >= it } == true) {
                note("artwork accepted id=${transfer.id}"); pending = null
            }
            2, 6 -> {
                note("artwork declined/cancelled id=${transfer.id}")
                pending = null; artworkId = null; force = subscribed
                return true
            }
        }
        return false
    }
    fun poll(now: Long, maxPayload: Int, fileTransferVersion: Int?, output: QueuedOutput? = null,
        allowResponseExpiry: Boolean = true, allowFileData: Boolean = true): List<Output> {
        if (!authenticated) return emptyList()
        val out = mutableListOf<Output>()
        expirePending(now, allowResponseExpiry)
        if (output != null && (queueCancellation(output) || awaitingSetupWrite || metadataWriting != null)) return out
        if (metadataUpdatesActive && (force || now >= nextPoll)) {
            // Observe track changes, paused seeks and completed JPEG work promptly.
            // Playing progress has a separate one-second send interval.
            nextPoll = now + POLL_INTERVAL_MS
            val setupSize = when (fileTransferVersion) {
                1 -> 10
                2 -> 12
                else -> 0
            }
            val canTransfer = receivePolicy != ReceivePolicy.FIRST_SNAPSHOT_ONLY && wants(0,26) && setupSize in 1..maxPayload
            val np = try { if (canTransfer) artworkSnapshot() else snapshot() } catch (error: Exception) {
                note("snapshot unavailable: ${error.javaClass.simpleName}"); return out
            }
            val track = np.track()
            val subscription = subscriptionGeneration
            if (output != null && queuedTrack != track) {
                queuedTrack = track
                retriedArtwork = null
                artwork = null
                artworkId = null
                artworkClearAttempted = false
                cancelPending()
                force = true
                if (queueCancellation(output)) return out
            }
            val realArt = np.artwork?.takeIf { canTransfer && it.isNotEmpty() && it.size <= MAX_ARTWORK }
            val initialize = initializeArtworkWithEmptyFile && !artworkInitializationAttempted && canTransfer
            val clear = output?.recoverArtwork == true && canTransfer && realArt == null && !np.artworkPending &&
                publishedRealArtwork && !artworkClearAttempted
            // Finish the one-time empty handshake before publishing the latest JPEG. Metadata
            // remains live; STOP, timeout and rejection still release the pending transfer.
            val keepEmpty = canTransfer && (pending?.bytes === EMPTY_ARTWORK ||
                (artwork === EMPTY_ARTWORK && realArt == null))
            val nextArt = if (initialize || keepEmpty || clear) EMPTY_ARTWORK else realArt
            var setup: Output.File? = null
            var queuedSetup = false
            val initializeFields = force && requested != null
            val previousArtwork = artwork
            if (nextArt !== previousArtwork) {
                cancelPending()
                artwork = null
                artworkId = null
                if (output != null && queueCancellation(output)) {
                    force = true
                    return out
                }
                if (nextArt != null) {
                    val id = nextArtworkId
                    // SETUP uses a big-endian u64 size. Only v2 appends the u16 artwork type.
                    val bytes = ByteBuffer.allocate(setupSize).apply {
                        put(id.toByte())
                        put(4)
                        putLong(nextArt.size.toLong())
                        if (fileTransferVersion == 2) putShort(2)
                    }.array()
                    val transfer = Transfer(id, nextArt, (now + FILE_REPLY_WAIT_MS).takeIf { output == null },
                        output != null, output?.recoverArtwork == true)
                    if (output != null) {
                        val body = select(np.atPollTime(now).body(id, explicitPlayback = requested != null),
                            includeInitialDefaults = initializeFields)
                        pending = transfer
                        queuedSetup = output.queueSetup(body, bytes,
                            canStart = { pending === transfer && !transfer.stopped &&
                                subscriptionGeneration == subscription && output.isCurrentTrack(track) &&
                                (transfer.referenceWrittenAt != null || displayCurrent(np)) },
                            onReferenceWritten = {
                                if (pending === transfer) {
                                    onWrittenUpdate()
                                    transfer.referenceWrittenAt = it
                                    // RFCOMM may receive CANCEL with the ACK for the reference,
                                    // before the separate file SETUP gets a send window.
                                    snapshotWritten(subscription, initializeFields)
                                    if (subscriptionGeneration == subscription) lastProgressAt = it
                                }
                            },
                            onDiscarded = {
                                if (pending === transfer && !transfer.setupWritten) {
                                    pending = null; artwork = null; artworkId = null
                                    if (initialize) artworkInitializationAttempted = false
                                    if (clear) artworkClearAttempted = false
                                    force = subscribed
                                }
                            },
                            onWritten = {
                                if (pending === transfer && !transfer.setupWritten) {
                                    transfer.setupWrittenAt = it
                                    transfer.deadline = it + FILE_REPLY_WAIT_MS
                                    // Wi-Fi commits the reference and SETUP as a single group.
                                    if (transfer.referenceWrittenAt == null) {
                                        onWrittenUpdate()
                                        snapshotWritten(subscription, initializeFields)
                                        if (subscriptionGeneration == subscription) lastProgressAt = it
                                    }
                                    if (nextArt.isNotEmpty()) {
                                        publishedRealArtwork = true
                                        artworkClearAttempted = false
                                    }
                                    if (transfer.stopped) cancelPending()
                                }
                            },
                        )
                        if (!queuedSetup) pending = null
                    }
                    if (output == null || queuedSetup) {
                        if (initialize) artworkInitializationAttempted = true
                        if (clear) artworkClearAttempted = true
                        nextArtworkId = if (id == 0xff) 0x80 else id + 1
                        artwork = nextArt
                        artworkId = id
                        pending = transfer
                        if (output == null) setup = Output.File(bytes)
                    }
                }
            }
            val artworkChanged = artwork !== previousArtwork
            val seek = np.lyricOwner != null && lastSample?.let {
                it.lyricOwner == np.lyricOwner && it.lyricRevision != np.lyricRevision && it.track() == track
            } == true
            val progressDue = wants(1,1) && np.status == 1 && (seek || now - lastProgressAt >= PROGRESS_UPDATE_MS)
            // Paused position changes are seeks, not the playing clock. Compare wire values
            // before replacing lastSample, without changing the normal metadata deduplication.
            val pausedSeek = wants(1,1) && np.status == 2 && lastSample?.let {
                it.elapsedMs.coerceIn(0, 0xffff_ffffL) != np.elapsedMs.coerceIn(0, 0xffff_ffffL)
            } == true
            if (force || progressDue || artworkChanged || np != lastSample) {
                val content = select(np.copy(elapsedMs = 0).body(artworkId, explicitPlayback = requested != null))
                val contentChanged = !content.contentEquals(lastBody)
                if (force || progressDue || pausedSeek || contentChanged) {
                    val referencedArtwork = artworkId
                    val current = np.atPollTime(now)
                    val progressOnly = progressDue && !force && !contentChanged
                    val body = if (progressOnly) {
                        // A clock update does not re-advertise the artwork transfer ID.
                        Iap2Csm.group(1, current.elapsedParameter())
                    } else {
                        // Keep full content for deduplication, but never advertise an existing
                        // transfer again just because the display line changed or cleared.
                        val reuseCover = !artworkChanged && lastSample?.let {
                            it.track() == track && (np.lyricOwner != null || it.lyricOwner != null ||
                                it.displayTitle != np.displayTitle || it.displayArtist != np.displayArtist)
                        } == true
                        select(current.body(if (reuseCover) null else referencedArtwork, explicitPlayback = requested != null),
                            includeInitialDefaults = initializeFields)
                    }
                    fun commitUpdate(writtenAt: Long) {
                        if (!queuedSetup && !progressOnly && body.isNotEmpty()) snapshotWritten(subscription, initializeFields)
                        if (subscriptionGeneration == subscription) {
                            lastSample = np
                            // Excluding first-only defaults keeps ordinary polling deduplication stable.
                            lastBody = content
                            lastProgressAt = writtenAt
                            force = false
                        }
                        note("update status=${np.status} artwork=${referencedArtwork != null}; text omitted")
                    }
                    if (output == null || queuedSetup || body.isEmpty()) {
                        if (output == null && body.isNotEmpty()) out += Output.Control(body)
                        commitUpdate(now)
                    } else {
                        val ticket = Any()
                        metadataWriting = ticket
                        if (!output.queueMetadata(body, progressOnly,
                                canStart = { subscriptionGeneration == subscription &&
                                    artworkId == referencedArtwork && output.isCurrentTrack(track) &&
                                    displayCurrent(np) },
                                onDiscarded = {
                                    if (metadataWriting === ticket) {
                                        metadataWriting = null
                                        // The next poll can project a new elapsed-only tick. A
                                        // dropped tick must not force resend of the full snapshot.
                                        if (!progressOnly) force = subscribed
                                    }
                                },
                                onWritten = { writtenAt ->
                                    if (metadataWriting === ticket) {
                                        onWrittenUpdate()
                                        metadataWriting = null; commitUpdate(writtenAt)
                                    }
                                })) {
                            metadataWriting = null
                            if (!progressOnly) force = true
                        }
                    }
                } else lastSample = np
            }
            if (output == null) cancelId?.let { out += Output.File(byteArrayOf(it.toByte(), 2)); cancelId = null }
            setup?.let {
                out += it
                note("artwork SETUP id=0x${artworkId!!.toString(16)} bytes=${nextArt!!.size} version=$fileTransferVersion; awaiting START")
            }
        }
        if (output == null) cancelId?.let { out += Output.File(byteArrayOf(it.toByte(), 2)); cancelId = null }
        val transfer = pending
        if (transfer?.pauseReplyPending == true && !transfer.pauseReplyWriting && transfer.queuedChunks == 0) {
            val pause = byteArrayOf(transfer.id.toByte(), 3)
            transfer.pauseReplyPending = false
            if (output == null) {
                out += Output.File(pause)
            } else {
                val generation = transfer.dataGeneration
                val track = checkNotNull(queuedTrack)
                transfer.pauseReplyWriting = true
                val accepted = output.queueData(pause,
                    canStart = { pending === transfer && !transfer.stopped && output.isCurrentTrack(track) },
                    onDiscarded = {
                        transfer.pauseReplyWriting = false
                        if (pending === transfer) transfer.pauseReplyPending = true
                    },
                    onWritten = { writtenAt ->
                        transfer.pauseReplyWriting = false
                        if (pending === transfer && transfer.paused && !transfer.finalWritten &&
                            transfer.dataGeneration == generation) {
                            transfer.writeDeadline = null
                            transfer.deadline = writtenAt + FILE_REPLY_WAIT_MS
                        }
                    })
                if (!accepted) {
                    transfer.pauseReplyWriting = false
                    transfer.pauseReplyPending = true
                }
            }
        }
        if (transfer?.rewindUnwrittenData == true && transfer.queuedChunks == 0) {
            // Settled chunks stay sent even if their write completed after PAUSE ingress.
            transfer.offset = transfer.writtenOffset
            transfer.endSent = transfer.finalWritten
            transfer.rewindUnwrittenData = false
        }
        if (allowFileData && transfer != null && transfer.started && !transfer.paused && !transfer.pauseReplyPending &&
            !transfer.pauseReplyWriting && !transfer.rewindUnwrittenData && !transfer.endSent) {
            fun sendFile(bytes: ByteArray, end: Int, final: Boolean): Boolean {
                if (output == null) {
                    out += Output.File(bytes)
                    return true
                }
                val track = checkNotNull(queuedTrack)
                val generation = transfer.dataGeneration
                transfer.queuedChunks++
                val accepted = output.queueData(bytes, canStart = { pending === transfer && !transfer.stopped &&
                    transfer.dataGeneration == generation && output.isCurrentTrack(track) },
                    onDiscarded = {
                        transfer.queuedChunks--
                        if (pending === transfer && transfer.dataGeneration == generation) {
                            cancelPending(); artwork = null; artworkId = null; force = subscribed
                        }
                    },
                    onWritten = { writtenAt ->
                        transfer.queuedChunks--
                        if (pending === transfer) {
                            transfer.writtenOffset = end
                            if (final) {
                                transfer.finalWrittenAt = writtenAt
                                transfer.writeDeadline = null
                                transfer.deadline = writtenAt + FILE_REPLY_WAIT_MS
                                if (transfer.bytes.isEmpty()) publishedRealArtwork = false
                            } else if (!transfer.paused) transfer.writeDeadline = writtenAt + transfer.writeWaitMs
                        }
                    })
                if (!accepted) transfer.queuedChunks--
                return accepted
            }
            if (transfer.bytes.isEmpty()) {
                if (!sendFile(byteArrayOf(transfer.id.toByte(), 0xc0.toByte()), end = 0, final = true)) return out
                transfer.endSent = true
                if (output == null) transfer.deadline = now + FILE_REPLY_WAIT_MS
                note("artwork empty END id=0x${transfer.id.toString(16)}; awaiting completion")
                return out
            }
            val chunkSize = minOf(2_000, maxPayload - 2)
            if (chunkSize <= 0) { cancelPending(); return out }
            // Bound each turn so large artwork never monopolises auth/HID/HUD/ACK handling.
            repeat(2) {
                val start = transfer.offset
                if (start >= transfer.bytes.size) return@repeat
                val end = minOf(start + chunkSize, transfer.bytes.size)
                val command = (if (start == 0) 0x80 else 0) or (if (end == transfer.bytes.size) 0x40 else 0)
                if (!sendFile(byteArrayOf(transfer.id.toByte(), command.toByte()) +
                        transfer.bytes.copyOfRange(start, end), end, final = end == transfer.bytes.size)) return out
                transfer.offset = end
                transfer.endSent = end == transfer.bytes.size
                if (output == null) transfer.deadline = now + FILE_REPLY_WAIT_MS
            }
        }
        return out
    }
    fun holdQueuedFileData() {
        val transfer = pending ?: return
        if (transfer.queuedChunks == 0 || transfer.paused) return
        // Invalidate unstarted chunks. In-flight writes report their committed offsets
        // before poll resumes this transfer or processes the peer's cancellation.
        transfer.dataGeneration++
        transfer.rewindUnwrittenData = true
    }
    private fun snapshotWritten(subscription: Long, initializeFields: Boolean) {
        // A real write consumes the link-wide exception even when the mask changed
        // in flight. Only the current mask may mark its individual fields delivered.
        firstUpdateSent = true
        if (!initializeFields || subscriptionGeneration != subscription) return
        for ((group, fields) in unreportedDefaults) {
            val selected = requested?.get(group) ?: continue
            // A real value also initializes the field. Never replace it later with zero.
            if (fields.any { it.id in selected }) unreportedDefaults[group] = fields.filterNot { it.id in selected }
        }
    }
    private fun wants(group: Int, field: Int): Boolean = requested?.let { field in it[group].orEmpty() } ?: true
    private fun select(body: ByteArray, includeInitialDefaults: Boolean = false): ByteArray {
        if (requested == null) return body
        return Iap2Csm.parseParams(body).fold(byteArrayOf()) { selected, group ->
            val actual = Iap2Csm.parseParams(group.value)
            val present = actual.map { it.id }.toSet()
            val defaults = if (includeInitialDefaults) unreportedDefaults[group.id].orEmpty()
                .filter { it.id !in present } else emptyList()
            val fields = (actual + defaults).filter { wants(group.id, it.id) }
            if (fields.isEmpty()) selected else selected + Iap2Csm.param(group.id,
                fields.fold(byteArrayOf()) { bytes, field -> bytes + Iap2Csm.param(field.id, field.value) })
        }
    }
    private fun note(message: String) { if (diagnostics++ < 64) log("IAP2-NOWPLAYING: $message") }
    companion object {
        private val EMPTY_ARTWORK = byteArrayOf()
        const val POLL_INTERVAL_MS = 100L
        private const val PROGRESS_UPDATE_MS = 1_000L
        private const val FILE_REPLY_WAIT_MS = 5_000L
        private const val FILE_WRITE_WAIT_MS = 12_000L
        const val MAX_ARTWORK = 256 * 1024
        // iPhone first 5001 and xiap2 0x62924..0x62ff8 explicitly initialize these fields.
        // Sizes include only the value: empty strings are one NUL byte. Never replace real data,
        // invent an artwork/queue transfer ID, or apply defaults to an implicit legacy subscription.
        private val initialDefaults = mapOf(
            0 to mapOf(0 to 8, 7 to 2, 8 to 2, 9 to 2, 10 to 2, 16 to 1, 18 to 1,
                23 to 1, 24 to 1, 27 to 2),
            1 to mapOf(2 to 4, 4 to 4, 5 to 1, 6 to 1, 8 to 1, 9 to 1, 10 to 1, 11 to 8),
        ).mapValues { (_, sizes) -> sizes.map { (id, size) -> Iap2Csm.Param(id, ByteArray(size)) } }
        private val supportedFields = mapOf(0 to setOf(0,1,4,6,7,8,9,12,16,18,21,22,23,26),
            1 to setOf(0,1,2,3,7,12,13,14,16))
    }
}
