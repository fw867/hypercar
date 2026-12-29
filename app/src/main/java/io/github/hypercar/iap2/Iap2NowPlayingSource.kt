package io.github.hypercar.iap2

import android.graphics.Bitmap
import io.github.hypercar.settings.InstrumentMusicMode
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.session.InstrumentEvent
import io.github.hypercar.carui.CarReceiverUi
import android.os.SystemClock
import io.github.hypercar.carui.MusicBridge
import io.github.hypercar.carui.NowPlaying
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

// Android can parcel a stale cover into a fresh Bitmap with a different generation.
// Keep the track identity and a fingerprint, not a bitmap or a second encoded copy.
internal class CarWithDisplayCover {
    private var previous: Key? = null
    private val retired = ArrayDeque<Key>(2)
    private data class Key(val owner: Long, val app: String, val item: Long?,
        val title: String, val artist: String, val album: String, val fingerprint: Long) {
        fun changed(next: Key) = title != next.title || artist != next.artist ||
            item != null && next.item != null && item != next.item

        fun sameAlbum(next: Key) = next.album.isNotBlank() && next.album == album && next.artist == artist

        fun conflicts(next: Key, allowSharedAlbum: Boolean) = owner == next.owner && app == next.app &&
            fingerprint == next.fingerprint && changed(next) &&
            !(allowSharedAlbum && sameAlbum(next))
    }

    fun accept(owner: Long, track: Iap2NowPlayingTrack, fingerprint: Long, withoutQueue: Boolean = false): Boolean {
        val old = previous
        val next = Key(owner, track.app, track.item, track.title, track.artist, track.album, fingerprint)
        if (old == null || old.owner != owner || old.app != next.app) {
            retired.clear()
        } else {
            // A can still arrive after a quick A → B → C. Shared album art is
            // valid on a switch, but must not replace C's own confirmed image.
            val changed = old.changed(next)
            // On a return to A we may already know A has different artwork
            // from B, even when both tracks belong to the same album.
            val known = if (changed) retired.lastOrNull { !it.changed(next) } else old
            // After A → B → A with distinct artwork on one album, neither
            // image is evidence for a new C, even if Android re-parceled it.
            val mixedReturn = withoutQueue && known == null && old.sameAlbum(next) &&
                retired.any { !it.changed(old) } &&
                retired.any { it.sameAlbum(old) && it.fingerprint != old.fingerprint }
            val share = if (known != null) known.fingerprint == fingerprint else !mixedReturn
            if (old.conflicts(next, share) || retired.any { it.conflicts(next, share) }) return false
            if (changed) {
                if (retired.size == 2) retired.removeFirst()
                retired.addLast(old)
            }
        }
        previous = next
        return true
    }
}

/** Bitmap conversion stays off both iAP2 receive loops and the main thread. */
internal object Iap2NowPlayingSource {
    internal val carLife = CarLifeMedia()
    internal fun artworkKey(state: NowPlaying) = if (state.available) Iap2NowPlayingTrack(state.packageName,
        state.mediaDetails.itemId, state.title, state.artist, state.album,
        state.mediaDetails.sessionRevision, state.mediaDetails.trackRevision) else null
    private val lock = Any()
    private var track: Iap2NowPlayingTrack? = null
    private var bitmap = java.lang.ref.WeakReference<Bitmap>(null)
    private var bitmapGeneration = 0
    private var generation = 0L
    private var encoded: ByteArray? = null
    private val displayCover = CarWithDisplayCover()
    private var encodingPending = false
    private val worker by lazy { Executors.newSingleThreadExecutor { task ->
        Thread(task, "iap2-artwork").apply { isDaemon = true }
    } }

    // Read the live session under the same monitor as JNI publication. A stale reader
    // cannot observe the old session, stall, and clear a newer fallback.
    private fun sessionState() = synchronized(carLife) {
        val selected = MusicBridge.state.value.also(carLife::playerChanged)
        carLife.displayPlayer(HyperCarRepo.projectionOwner.value, selected)
    }

    fun receiveMedia(owner: Long, json: String, artwork: ByteArray?, carPlus: Boolean = false) {
        val carWith = !carPlus && HyperCarRepo.xiaomiInstrumentMapSelected
        synchronized(carLife) {
            carLife.receive(owner, json, MusicBridge.state.value, artwork, carPlus, carWith)
        }
    }

    internal fun display(sample: Iap2NowPlaying, mode: InstrumentMusicMode, line: String?): Iap2NowPlaying {
        if (line.isNullOrBlank() || sample.title.isBlank() || sample.status != 1) return sample
        return when (mode) {
            InstrumentMusicMode.Standard -> sample
            InstrumentMusicMode.Lyrics -> sample.copy(displayTitle = line, displayArtist = sample.title)
            InstrumentMusicMode.Mixed -> sample.copy(displayArtist = line)
        }
    }

    // A queued restoration of plain metadata can also expire before the next lyric is written.
    internal fun matchesDisplay(sample: Iap2NowPlaying, state: NowPlaying, mode: InstrumentMusicMode,
                                line: String?): Boolean {
        if (sample.track() != artworkKey(state) || sample.lyricRevision != state.lyricRevision ||
            state.playbackStatus != sample.status ||
            (sample.status == 2 && sample.elapsedMs != state.positionMs)) return false
        val expected = display(sample.copy(displayTitle = null, displayArtist = null), mode, line)
        return sample.displayTitle == expected.displayTitle && sample.displayArtist == expected.displayArtist
    }

    private fun currentLine(state: NowPlaying) = if (CarReceiverUi.state.value.limits.musicLists) null
        else MusicBridge.lyric.value?.takeUnless { it.interlude }?.forPlayer(state)

    internal fun displayCurrent(sample: Iap2NowPlaying): Boolean {
        sample.displayPlayerOwner?.let { owner ->
            val live = sessionState()
            return live.displayOnlyOwner == owner && sample.track() == artworkKey(live) &&
                sample.status == live.playbackStatus && HyperCarRepo.projectionOwner.value == owner
        }
        sample.fallbackOwner?.let { owner ->
            if (HyperCarRepo.projectionOwner.value != owner) return false
            val live = carLife.fallback(owner, sessionState()) ?: return false
            return live.track() == sample.track() && live.status == sample.status
        }
        val owner = sample.lyricOwner ?: return true
        if (HyperCarRepo.projectionOwner.value != owner || !MusicBridge.ownsInstrumentLyrics(owner)) return false
        val state = MusicBridge.state.value
        return matchesDisplay(sample, state, HyperCarRepo.instrumentMusicMode, currentLine(state))
    }

    private fun fallback(state: NowPlaying): Iap2NowPlaying? {
        val owner = HyperCarRepo.projectionOwner.value
        carLife.fallback(owner, state)?.let {
            HyperCarRepo.noteInstrument(owner, InstrumentEvent.Fallback)
            return it
        }
        return if (state.available) null else carLife.fallbackSnapshot(owner)
    }

    internal fun liveTrack(): Iap2NowPlayingTrack {
        val state = sessionState()
        val owner = HyperCarRepo.projectionOwner.value
        carLife.fallback(owner, state)?.track()?.let { return it }
        if (state.available) {
            artworkKey(state)?.let { return it }
            return Iap2NowPlayingTrack("", null, "", "", "")
        }
        carLife.fallbackTrack(owner)?.let { return it }
        return Iap2NowPlayingTrack("", null, "", "", "")
    }

    internal fun liveStatus(): Int {
        val state = sessionState()
        val owner = HyperCarRepo.projectionOwner.value
        return carLife.fallback(owner, state)?.status
            ?: if (state.available) state.playbackStatus else carLife.fallbackStatus(owner) ?: 0
    }

    /** Metadata-only receivers never start bitmap conversion or touch the artwork cache. */
    fun metadataSnapshot(): Iap2NowPlaying {
        val state = sessionState()
        fallback(state)?.let { return it.copy(artwork = null) }
        return fromState(state, null, state.artworkPending)
    }

    @Synchronized fun snapshot(): Iap2NowPlaying {
        val state = sessionState()
        val alternate = fallback(state)
        if (!state.available || alternate != null) {
            synchronized(lock) {
                if (track != null || encodingPending) generation++
                track = null
                bitmap = java.lang.ref.WeakReference(null)
                bitmapGeneration = 0
                encoded = null
                encodingPending = false
            }
            return alternate ?: Iap2NowPlaying()
        }
        return synchronized(lock) {
            val image = state.albumArt?.takeIf { !it.isRecycled }
            val nextTrack = artworkKey(state)
            val imageGeneration = runCatching { image?.generationId ?: 0 }.getOrDefault(0)
            if (track != nextTrack || bitmap.get() !== image || bitmapGeneration != imageGeneration) {
                // QQ republishes identical artwork in fresh Bitmap instances. Keep the last
                // verified JPEG for this track while checking the replacement off-thread.
                if (track != nextTrack || image == null) encoded = null
                track = nextTrack
                bitmap = java.lang.ref.WeakReference(image)
                bitmapGeneration = imageGeneration
                val ticket = ++generation
                encodingPending = image != null
                val displayOwner = state.displayOnlyOwner
                val withoutQueue = state.displayWithoutQueue
                if (image != null) worker.execute {
                    if (synchronized(lock) { generation != ticket }) return@execute
                    val result = runCatching { encode(image) }.getOrNull()
                    val fingerprint = if (displayOwner != null && result != null)
                        java.util.zip.CRC32().apply { update(result) }.value else null
                    synchronized(lock) {
                        if (generation == ticket) {
                            val accepted = displayOwner == null || fingerprint == null || nextTrack == null ||
                                displayCover.accept(displayOwner, nextTrack, fingerprint, withoutQueue)
                            if (accepted && !encoded.contentEquals(result)) encoded = result
                            encodingPending = false
                        }
                    }
                }
            }
            fromState(state, encoded, state.artworkPending || encodingPending && encoded == null)
        }
    }

    private fun fromState(state: NowPlaying, artwork: ByteArray?, pending: Boolean): Iap2NowPlaying {
        val owner = HyperCarRepo.projectionOwner.value
        if (!state.available) return Iap2NowPlaying()
        val positionAnchor = state.positionAnchor?.let {
            // Both transports poll with nanoTime. Convert from elapsedRealtime on each read
            // so the offset reflects any suspend since the player published its position.
            val offsetMs = (System.nanoTime() - SystemClock.elapsedRealtimeNanos()) / 1_000_000L
            it.copy(updatedAtMs = it.updatedAtMs + offsetMs)
        }
        val nowPlaying = Iap2NowPlaying(state.title, state.artist, state.album, state.appLabel,
            state.durationMs, state.positionMs, state.playbackStatus, artwork, appBundleId = state.packageName,
            details = state.mediaDetails, artworkPending = pending,
            positionAnchor = positionAnchor, canSeek = state.mediaDetails.canSeek)
        // This observer never owns controls or the selected player's lyric stream.
        state.displayOnlyOwner?.let { return nowPlaying.copy(displayPlayerOwner = it) }
        val sample = carLife.enrich(owner, state, nowPlaying)
        val mode = HyperCarRepo.instrumentMusicMode
        if (owner == null || mode == InstrumentMusicMode.Standard || !MusicBridge.ownsInstrumentLyrics(owner)) return sample
        val rendered = display(sample, mode, currentLine(state))
        if (rendered !== sample) HyperCarRepo.noteInstrument(owner, InstrumentEvent.Lyric)
        return rendered.copy(lyricOwner = owner, lyricRevision = state.lyricRevision)
    }
    private fun encode(image: Bitmap): ByteArray? {
        val scale = minOf(1.0, 320.0 / maxOf(image.width, image.height))
        val resized = if (scale < 1) Bitmap.createScaledBitmap(image,
            (image.width * scale).toInt().coerceAtLeast(1), (image.height * scale).toInt().coerceAtLeast(1), true) else image
        return try {
            val bytes = ByteArrayOutputStream()
            if (!resized.compress(Bitmap.CompressFormat.JPEG, 80, bytes)) null
            else bytes.toByteArray().takeIf { it.isNotEmpty() && it.size <= Iap2NowPlayingSession.MAX_ARTWORK }
        } finally { if (resized !== image) resized.recycle() }
    }
}
