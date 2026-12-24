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
    private var encodingPending = false
    private val worker by lazy { Executors.newSingleThreadExecutor { task ->
        Thread(task, "iap2-artwork").apply { isDaemon = true }
    } }

    // Read the live session under the same monitor as JNI publication. A stale reader
    // cannot observe the old session, stall, and clear a newer fallback.
    private fun sessionState() = synchronized(carLife) {
        MusicBridge.state.value.also(carLife::playerChanged)
    }

    fun receiveMedia(owner: Long, json: String, artwork: ByteArray?, carPlus: Boolean = false) = synchronized(carLife) {
        carLife.receive(owner, json, MusicBridge.state.value, artwork, carPlus)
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
        sample.carPlusOwner?.let { owner ->
            if (HyperCarRepo.projectionOwner.value != owner) return false
            val live = carLife.fallback(owner, MusicBridge.state.value) ?: return false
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
        return carLife.fallbackSnapshot(owner)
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
        if (state.available) {
            return state.playbackStatus
        }
        val owner = HyperCarRepo.projectionOwner.value
        return carLife.fallback(owner, state)?.status ?: carLife.fallbackStatus(owner) ?: 0
    }

    /** Metadata-only receivers never start bitmap conversion or touch the artwork cache. */
    fun metadataSnapshot(): Iap2NowPlaying {
        val state = sessionState()
        if (!state.available) return fallback(state)?.copy(artwork = null) ?: Iap2NowPlaying()
        return fromState(state, null, state.artworkPending)
    }

    @Synchronized fun snapshot(): Iap2NowPlaying {
        val state = sessionState()
        if (!state.available) {
            synchronized(lock) {
                if (track != null || encodingPending) generation++
                track = null
                bitmap = java.lang.ref.WeakReference(null)
                bitmapGeneration = 0
                encoded = null
                encodingPending = false
            }
            return fallback(state) ?: Iap2NowPlaying()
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
                if (image != null) worker.execute {
                    if (synchronized(lock) { generation != ticket }) return@execute
                    val result = runCatching { encode(image) }.getOrNull()
                    synchronized(lock) {
                        if (generation == ticket) {
                            if (!encoded.contentEquals(result)) encoded = result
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
        carLife.fallback(owner, state)?.let {
            HyperCarRepo.noteInstrument(owner, InstrumentEvent.Fallback)
            return it
        }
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
