package io.github.hypercar.iap2

import android.graphics.Bitmap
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
        MusicBridge.state.value.also { if (it.available) carLife.clearFallback() }
    }

    fun receiveMedia(owner: Long, json: String, artwork: ByteArray?) = synchronized(carLife) {
        carLife.receive(owner, json, MusicBridge.state.value, artwork)
    }

    private fun fallback(): Iap2NowPlaying? =
        carLife.fallbackSnapshot(io.github.hypercar.session.HyperCarRepo.projectionOwner.value)

    internal fun liveTrack(): Iap2NowPlayingTrack {
        val state = sessionState()
        if (state.available) {
            artworkKey(state)?.let { return it }
            return Iap2NowPlayingTrack("", null, "", "", "")
        }
        carLife.fallbackTrack(io.github.hypercar.session.HyperCarRepo.projectionOwner.value)?.let { return it }
        return Iap2NowPlayingTrack("", null, "", "", "")
    }

    internal fun liveStatus(): Int {
        val state = sessionState()
        if (state.available) {
            return state.playbackStatus
        }
        return carLife.fallbackStatus(io.github.hypercar.session.HyperCarRepo.projectionOwner.value) ?: 0
    }

    /** Metadata-only receivers never start bitmap conversion or touch the artwork cache. */
    fun metadataSnapshot(): Iap2NowPlaying {
        val state = sessionState()
        if (!state.available) return fallback()?.copy(artwork = null) ?: Iap2NowPlaying()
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
            return fallback() ?: Iap2NowPlaying()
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
        return carLife.enrich(io.github.hypercar.session.HyperCarRepo.projectionOwner.value, state, nowPlaying)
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
