package io.github.hypercar.iap2

import io.github.hypercar.carui.MediaPlaybackDetails
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

internal data class Iap2NowPlayingTrack(val app: String, val item: Long?, val title: String, val artist: String, val album: String)

/** Immutable snapshot; providers must return cached data without Binder or bitmap work. */
data class Iap2NowPlaying(
    val title: String = "", val artist: String = "", val album: String = "",
    val appName: String = "", val durationMs: Long = 0, val elapsedMs: Long = 0,
    val status: Int = 0, val artwork: ByteArray? = null,
    val appBundleId: String = "",
    val details: MediaPlaybackDetails = MediaPlaybackDetails(),
    val artworkPending: Boolean = false,
) {
    internal fun track() = Iap2NowPlayingTrack(appBundleId, details.itemId, title, artist, album)

    fun body(artworkId: Int?, explicitPlayback: Boolean = false): ByteArray {
        // Bound UTF-8 fields as well as numeric values; a bad player must not exhaust CSM u16.
        fun text(id: Int, value: String) = Iap2Csm.string(id, value.replace("\u0000", "").take(192))
        fun millis(value: Long) = value.coerceIn(0, 0xffff_ffffL)
        val item = ByteArrayOutputStream().apply {
            if (explicitPlayback) details.itemId?.let { write(Iap2Csm.u64(0, it)) }
            write(text(1, title))
            write(Iap2Csm.u32(4, millis(durationMs)))
            write(text(6, album))
            if (explicitPlayback) {
                details.trackNumber?.let { write(Iap2Csm.u16(7, it)) }
                details.trackCount?.let { write(Iap2Csm.u16(8, it)) }
                details.discNumber?.let { write(Iap2Csm.u16(9, it)) }
            }
            write(text(12, artist))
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
            write(Iap2Csm.u32(1, millis(elapsedMs)))
            if (explicitPlayback) {
                details.queueIndex?.let { write(Iap2Csm.u32(2, it.toLong())) }
                write(Iap2Csm.u32(3, details.queueCount?.toLong() ?: 0))
            }
            write(text(7, appName))
            if (explicitPlayback) {
                val speed = details.speed?.takeIf { it.isFinite() && it in 0f..655.35f }
                write(Iap2Csm.u16(12, speed?.let { (it * 100).roundToInt() } ?: 0))
                write(Iap2Csm.u8(13, 0))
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
) {
    interface WifiFiles {
        fun queueMetadata(metadata: ByteArray, canStart: () -> Boolean,
            onDiscarded: () -> Unit, onWritten: () -> Unit): Boolean
        fun queueSetup(metadata: ByteArray, setup: ByteArray, canStart: () -> Boolean,
            onDiscarded: () -> Unit, onWritten: (Long) -> Unit): Boolean
        fun queueFile(bytes: ByteArray, onWritten: ((Long) -> Unit)? = null): Boolean
        fun queueData(bytes: ByteArray, canStart: () -> Boolean, onDiscarded: () -> Unit,
            onWritten: ((Long) -> Unit)?): Boolean
        fun isCurrentTrack(track: Iap2NowPlayingTrack): Boolean
    }

    sealed class Output {
        class Control(val body: ByteArray) : Output()
        class File(val bytes: ByteArray) : Output()
    }
    private var authenticated = false
    private var subscribed = false
    @Volatile private var subscriptionGeneration = 0L
    // An empty legacy Start requests the compatibility snapshot; explicit groups select fields.
    private var requested: Map<Int, Set<Int>>? = null
    private var force = false
    private var nextPoll = 0L
    private var lastSample: Iap2NowPlaying? = null
    private var lastBody: ByteArray? = null
    // One initial snapshot per authenticated link, not per repeated Start/STOP.
    private var firstUpdateSent = false
    private var lastProgressAt = 0L
    // Device -> accessory uses the high half; xiap2 starts at 0x80 and wraps after 0xff.
    private var nextArtworkId = 0x80
    private var artwork: ByteArray? = null
    @Volatile private var artworkId: Int? = null
    @Volatile private var pending: Transfer? = null
    private var cancelId: Int? = null
    private var cancellationWriting: Any? = null
    private var metadataWriting: Any? = null
    private var wifiTrack: Iap2NowPlayingTrack? = null
    private var retriedArtwork: ByteArray? = null
    private var diagnostics = 0
    private var artworkInitializationAttempted = false
    private var publishedRealArtwork = false
    private var artworkClearAttempted = false
    private class Transfer(val id: Int, val bytes: ByteArray, var deadline: Long?, val wifi: Boolean) {
        @Volatile var stopped = false
        var setupWritten = !wifi
        var writeDeadline: Long? = null
        var started = false
        var offset = 0
        var endSent = false
        var finalWritten = false
    }
    val hasFileWork: Boolean get() = pending != null || cancelId != null
    val awaitingSetupWrite: Boolean get() = pending?.setupWritten == false
    val awaitingFileWrite: Boolean get() = pending?.let { it.wifi && !it.finalWritten } == true
    fun authenticated() { authenticated = true }
    fun restartLink() { val wasAuthenticated = authenticated; reset(); authenticated = wasAuthenticated }
    fun reset() {
        authenticated = false; subscribed = false; requested = null; force = false; nextPoll = 0
        lastBody = null; lastSample = null; pending = null; cancelId = null; artwork = null; artworkId = null
        cancellationWriting = null; wifiTrack = null; retriedArtwork = null
        subscriptionGeneration++; metadataWriting = null
        firstUpdateSent = false
        artworkInitializationAttempted = false
        publishedRealArtwork = false; artworkClearAttempted = false
        // Preserve the allocation cursor across link resynchronization on the same transport.
    }
    fun handle(frame: Iap2Csm.Frame): Boolean = when (frame.messageId) {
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
            }
            true
        }
        Iap2MessageIds.STOP_NOW_PLAYING_UPDATES -> {
            subscriptionGeneration++
            subscribed = false; lastBody = null; lastSample = null
            withdrawArtwork()
            true
        }
        else -> false
    }
    private fun cancelPending() { pending?.let { cancelId = it.id }; pending = null }
    private fun withdrawArtwork() {
        if (awaitingSetupWrite) pending?.stopped = true else cancelPending()
        artwork = null; artworkId = null; artworkClearAttempted = false
    }
    private fun queueWifiCancellation(wifi: WifiFiles): Boolean {
        if (cancellationWriting != null) return true
        val id = cancelId ?: return false
        val ticket = Any()
        cancellationWriting = ticket
        if (wifi.queueFile(byteArrayOf(id.toByte(), 2)) {
                if (cancellationWriting === ticket) cancellationWriting = null
            }) {
            cancelId = null
        } else cancellationWriting = null
        return cancelId != null || cancellationWriting != null
    }

    private fun expirePending(now: Long): Boolean {
        val transfer = pending ?: return false
        val deadline = transfer.deadline ?: transfer.writeDeadline ?: return false
        if (now < deadline) return false
        note("artwork ${if (transfer.writeDeadline != null) "socket write" else "response"} timeout; retain media metadata")
        cancelPending(); artworkId = null; force = subscribed
        if (transfer.wifi && transfer.bytes.isNotEmpty() && retriedArtwork !== transfer.bytes) {
            retriedArtwork = transfer.bytes
            artwork = null
        }
        return true
    }
    fun fileResponse(bytes: ByteArray, now: Long) {
        if (!authenticated || bytes.size != 2) return
        val transfer = pending ?: return
        if (!transfer.setupWritten) return
        if ((bytes[0].toInt() and 255) != transfer.id) return
        // Inbound events precede poll(): a late START/complete cannot revive or accept
        // an expired transfer, even when the periodic timeout check has not run yet.
        if (expirePending(now)) return
        when (bytes[1].toInt() and 255) {
            1 -> if (!transfer.started) {
                transfer.started = true
                transfer.deadline = (now + FILE_REPLY_WAIT_MS).takeUnless { transfer.wifi }
                if (transfer.wifi) transfer.writeDeadline = now + FILE_WRITE_WAIT_MS
                note("artwork START id=0x${transfer.id.toString(16)} bytes=${transfer.bytes.size}")
            }
            5 -> if (!transfer.wifi || transfer.finalWritten) {
                note("artwork accepted id=${transfer.id}"); pending = null
            }
            2, 3, 6 -> { note("artwork declined/cancelled id=${transfer.id}"); pending = null; artworkId = null; force = subscribed }
        }
    }
    fun poll(now: Long, maxPayload: Int, filesSupported: Boolean, wifi: WifiFiles? = null): List<Output> {
        if (!authenticated) return emptyList()
        val out = mutableListOf<Output>()
        expirePending(now)
        if (wifi != null && (queueWifiCancellation(wifi) || awaitingSetupWrite || metadataWriting != null)) return out
        if (subscribed && (force || now >= nextPoll)) {
            // Observe track changes, paused seeks and completed JPEG work promptly.
            // Playing progress retains its independent five-second wire cadence below.
            nextPoll = now + 100
            val np = try { snapshot() } catch (error: Exception) {
                note("snapshot unavailable: ${error.javaClass.simpleName}"); return out
            }
            val track = np.track()
            val subscription = subscriptionGeneration
            if (wifi != null && wifiTrack != track) {
                wifiTrack = track
                retriedArtwork = null
                artwork = null
                artworkId = null
                artworkClearAttempted = false
                cancelPending()
                force = true
                if (queueWifiCancellation(wifi)) return out
            }
            val canTransfer = wants(0,26) && filesSupported && maxPayload >= 12
            val realArt = np.artwork?.takeIf { canTransfer && it.isNotEmpty() && it.size <= MAX_ARTWORK }
            val initialize = initializeArtworkWithEmptyFile && !artworkInitializationAttempted && canTransfer
            val clear = wifi != null && canTransfer && realArt == null && !np.artworkPending &&
                publishedRealArtwork && !artworkClearAttempted
            // Finish the one-time empty handshake before publishing the latest JPEG. Metadata
            // remains live; STOP, timeout and rejection still release the pending transfer.
            val keepEmpty = canTransfer && (pending?.bytes === EMPTY_ARTWORK ||
                (artwork === EMPTY_ARTWORK && realArt == null))
            val nextArt = if (initialize || keepEmpty || clear) EMPTY_ARTWORK else realArt
            var setup: Output.File? = null
            var queuedSetup = false
            val previousArtwork = artwork
            if (nextArt !== previousArtwork) {
                cancelPending()
                artwork = null
                artworkId = null
                if (wifi != null && queueWifiCancellation(wifi)) {
                    force = true
                    return out
                }
                if (nextArt != null) {
                    val id = nextArtworkId
                    // SETUP: transfer ID, command, u64 size, u16 artwork type (big endian).
                    val bytes = byteArrayOf(id.toByte(), 4) + ByteArray(8) { i ->
                        (nextArt.size.toLong() ushr (56 - 8 * i)).toByte()
                    } + byteArrayOf(0, 2)
                    val transfer = Transfer(id, nextArt, (now + FILE_REPLY_WAIT_MS).takeIf { wifi == null }, wifi != null)
                    if (wifi != null) {
                        val first = firstUpdateSent
                        val body = select(np.body(id, explicitPlayback = requested != null), includeInitialDefaults = !first)
                        pending = transfer
                        queuedSetup = wifi.queueSetup(body, bytes,
                            canStart = { pending === transfer && !transfer.stopped &&
                                subscriptionGeneration == subscription && wifi.isCurrentTrack(track) },
                            onDiscarded = {
                                if (pending === transfer) {
                                    pending = null; artwork = null; artworkId = null
                                    if (initialize) artworkInitializationAttempted = false
                                    if (clear) artworkClearAttempted = false
                                    firstUpdateSent = first
                                    force = subscribed
                                }
                            },
                            onWritten = {
                                if (pending === transfer) {
                                    transfer.setupWritten = true
                                    transfer.deadline = it + FILE_REPLY_WAIT_MS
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
                    if (wifi == null || queuedSetup) {
                        if (initialize) artworkInitializationAttempted = true
                        if (clear) artworkClearAttempted = true
                        nextArtworkId = if (id == 0xff) 0x80 else id + 1
                        artwork = nextArt
                        artworkId = id
                        pending = transfer
                        if (wifi == null) setup = Output.File(bytes)
                    }
                }
            }
            val artworkChanged = artwork !== previousArtwork
            val progressDue = wants(1,1) && np.status == 1 && now - lastProgressAt >= 5_000
            // Paused position changes are seeks, not the playing clock. Compare wire values
            // before replacing lastSample, without changing the normal metadata deduplication.
            val pausedSeek = wants(1,1) && np.status == 2 && lastSample?.let {
                it.elapsedMs.coerceIn(0, 0xffff_ffffL) != np.elapsedMs.coerceIn(0, 0xffff_ffffL)
            } == true
            if (force || progressDue || artworkChanged || np != lastSample) {
                val content = select(np.copy(elapsedMs = 0).body(artworkId, explicitPlayback = requested != null))
                if (force || progressDue || pausedSeek || !content.contentEquals(lastBody)) {
                    val referencedArtwork = artworkId
                    val body = select(np.body(referencedArtwork, explicitPlayback = requested != null),
                        includeInitialDefaults = !firstUpdateSent)
                    fun commitUpdate() {
                        if (body.isNotEmpty()) firstUpdateSent = true
                        if (subscriptionGeneration == subscription) {
                            lastSample = np
                            // Excluding first-only defaults keeps ordinary polling deduplication stable.
                            lastBody = content
                            lastProgressAt = now
                            force = false
                        }
                        note("update status=${np.status} artwork=${referencedArtwork != null}; text omitted")
                    }
                    if (wifi == null || queuedSetup || body.isEmpty()) {
                        if (wifi == null && body.isNotEmpty()) out += Output.Control(body)
                        commitUpdate()
                    } else {
                        val ticket = Any()
                        metadataWriting = ticket
                        if (!wifi.queueMetadata(body,
                                canStart = { subscriptionGeneration == subscription &&
                                    artworkId == referencedArtwork && wifi.isCurrentTrack(track) },
                                onDiscarded = {
                                    if (metadataWriting === ticket) {
                                        metadataWriting = null; force = subscribed
                                    }
                                },
                                onWritten = {
                                    if (metadataWriting === ticket) {
                                        metadataWriting = null; commitUpdate()
                                    }
                                })) {
                            metadataWriting = null
                            force = true
                        }
                    }
                } else lastSample = np
            }
            if (wifi == null) cancelId?.let { out += Output.File(byteArrayOf(it.toByte(), 2)); cancelId = null }
            setup?.let {
                out += it
                note("artwork SETUP id=0x${artworkId!!.toString(16)} bytes=${nextArt!!.size} type=0x0002; awaiting START")
            }
        }
        if (wifi == null) cancelId?.let { out += Output.File(byteArrayOf(it.toByte(), 2)); cancelId = null }
        val transfer = pending
        if (transfer != null && transfer.started && !transfer.endSent) {
            fun sendFile(bytes: ByteArray, final: Boolean): Boolean {
                if (wifi == null) {
                    out += Output.File(bytes)
                    return true
                }
                val track = checkNotNull(wifiTrack)
                return wifi.queueData(bytes, canStart = { pending === transfer && !transfer.stopped && wifi.isCurrentTrack(track) },
                    onDiscarded = {
                        if (pending === transfer) {
                            cancelPending(); artwork = null; artworkId = null; force = subscribed
                        }
                    },
                    onWritten = { writtenAt ->
                        if (pending === transfer) {
                            if (final) {
                                transfer.finalWritten = true
                                transfer.writeDeadline = null
                                transfer.deadline = writtenAt + FILE_REPLY_WAIT_MS
                                if (transfer.bytes.isEmpty()) publishedRealArtwork = false
                            } else transfer.writeDeadline = writtenAt + FILE_WRITE_WAIT_MS
                        }
                    })
            }
            if (transfer.bytes.isEmpty()) {
                if (!sendFile(byteArrayOf(transfer.id.toByte(), 0xc0.toByte()), final = true)) return out
                transfer.endSent = true
                if (wifi == null) transfer.deadline = now + FILE_REPLY_WAIT_MS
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
                        transfer.bytes.copyOfRange(start, end), final = end == transfer.bytes.size)) return out
                transfer.offset = end
                transfer.endSent = end == transfer.bytes.size
                if (wifi == null) transfer.deadline = now + FILE_REPLY_WAIT_MS
            }
        }
        return out
    }
    private fun wants(group: Int, field: Int): Boolean = requested?.let { field in it[group].orEmpty() } ?: true
    private fun select(body: ByteArray, includeInitialDefaults: Boolean = false): ByteArray {
        if (requested == null) return body
        return Iap2Csm.parseParams(body).fold(byteArrayOf()) { selected, group ->
            val actual = Iap2Csm.parseParams(group.value)
            val present = actual.map { it.id }.toSet()
            val defaults = if (includeInitialDefaults) initialDefaults[group.id].orEmpty()
                .filter { it.id !in present } else emptyList()
            val fields = (actual + defaults).filter { wants(group.id, it.id) }
            if (fields.isEmpty()) selected else selected + Iap2Csm.param(group.id,
                fields.fold(byteArrayOf()) { bytes, field -> bytes + Iap2Csm.param(field.id, field.value) })
        }
    }
    private fun note(message: String) { if (diagnostics++ < 64) log("IAP2-NOWPLAYING: $message") }
    companion object {
        private val EMPTY_ARTWORK = byteArrayOf()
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
