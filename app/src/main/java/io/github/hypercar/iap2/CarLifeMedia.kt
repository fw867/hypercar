package io.github.hypercar.iap2

import io.github.hypercar.carui.MediaPlaybackDetails
import io.github.hypercar.carui.NowPlaying
import io.github.hypercar.session.StartupRequirements
import org.json.JSONArray
import org.json.JSONObject

/** Match at receipt, never attach a previous 0x10035 to another playback instance by title alone. */
internal class CarLifeMedia {
    private data class Binding(
        val owner: Long, val track: Iap2NowPlayingTrack, val duration: Long,
        val itemId: Long?, val queueCount: Int?,
    )

    private data class Fallback(val owner: Long, val source: String, val snapshot: Iap2NowPlaying)

    @Volatile private var binding: Binding? = null
    @Volatile private var fallback: Fallback? = null

    private fun NowPlaying.track() = Iap2NowPlayingTrack(packageName, mediaDetails.itemId,
        title, artist, album, mediaDetails.sessionRevision, mediaDetails.trackRevision)

    private fun JSONObject.matches(state: NowPlaying): Boolean {
        val source = getString("source")
        // Older implementations put a numeric source id here. Only a built-in player
        // can use that form. External sessions need an exact source package match.
        if (source != state.packageName) {
            if (source.isEmpty() || !source.all { it in '0'..'9' }) return false
            if (state.packageName !in StartupRequirements.SYSTEM_MAP_PACKAGES &&
                state.packageName != StartupRequirements.CARWITH_PACKAGE &&
                state.packageName != "com.baidu.carlife.oppo") return false
        }
        if (getString("title") != state.title.trim() || getString("artist") != state.artist.trim()) return false
        val album = getString("album")
        if (album.isNotEmpty() && state.album.isNotBlank() && album != state.album.trim()) return false
        val duration = getLong("duration")
        return duration == 0L || state.durationMs <= 0 || kotlin.math.abs(duration - state.durationMs) < 1000
    }

    private fun songId(entry: JSONObject): Long? =
        entry.optString("songId").takeIf { it.isNotBlank() }?.let {
            it.toLongOrNull() ?: (it.hashCode().toLong() and 0xffff_ffffL)
        }?.takeIf { it > 0 }

    // The engine gate serializes updates and rejects retired callbacks, including source resets.
    private var playbackOwner: Long? = null
    private var playback = 0
    private var revision = 0L

    @Synchronized fun mediaStatus(owner: Long, status: Int) {
        if (status !in 0..3) return
        playbackOwner = owner
        playback = if (status == 3) 0 else status
        val current = fallback ?: return
        fallback = if (current.owner != owner || status == 0) null
            else current.copy(snapshot = current.snapshot.copy(status = playback))
    }

    @Synchronized fun receive(owner: Long, json: String, state: NowPlaying, artwork: ByteArray? = null) {
        if (json.isEmpty()) {
            playbackOwner = null
            playback = 0
        }
        if (json.isEmpty() || json == "[]") {
            binding = null
            fallback = null
            return
        }
        val entries = runCatching {
            val list = JSONArray(json)
            (0 until list.length()).map { list.getJSONObject(it) }
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return
        binding = null
        if (state.available) {
            fallback = null
            if (state.packageName.isBlank() || state.title.isBlank() || state.artist.isBlank()) return
            val entry = entries.singleOrNull { it.matches(state) } ?: return
            binding = Binding(owner, state.track(), entry.getLong("duration"), songId(entry),
                entry.optInt("count").takeIf { it > 0 })
            return
        }
        // Jovi in Car's built-in player can provide 0x10035 without publishing an Android
        // MediaSession. Only an unambiguous single-song update can supply the fallback;
        // a playlist cannot identify the current track.
        val entry = entries.singleOrNull() ?: run { fallback = null; return }
        val title = entry.optString("title").trim()
        val artist = entry.optString("artist").trim()
        if (title.isBlank() || artist.isBlank()) {
            fallback = null
            return
        }
        val source = entry.optString("source").trim()
        val id = songId(entry)
        val count = entry.optInt("count").takeIf { it > 0 }
        val album = entry.optString("album").trim()
        val previous = fallback?.takeIf { it.owner == owner && it.source == source }?.snapshot
        val duration = entry.optLong("duration").coerceAtLeast(0)
        val sameTrack = previous?.takeIf {
            it.title == title && it.artist == artist && it.album == album && it.carLifeItemId == id &&
                (duration == 0L || it.durationMs == 0L || kotlin.math.abs(it.durationMs - duration) < 1000)
        }
        // Numeric sources share an empty bundle id. Invalidate in-flight artwork even
        // when the replacement player publishes identical song ids and titles.
        if (sameTrack == null) revision++
        val snapshot = Iap2NowPlaying(
            title = title,
            artist = artist,
            album = album,
            appName = source.takeIf { it.isNotBlank() && !it.all { c -> c.isDigit() } } ?: "CarLife",
            durationMs = duration.takeIf { it > 0 } ?: sameTrack?.durationMs ?: 0L,
            status = if (owner == playbackOwner) playback else 0,
            artwork = artwork?.takeIf { bytes ->
                bytes.size in 3..Iap2NowPlayingSession.MAX_ARTWORK && bytes[0] == 0xff.toByte() &&
                    bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte()
            } ?: sameTrack?.artwork,
            appBundleId = source.takeIf { '.' in it } ?: "",
            details = MediaPlaybackDetails(itemId = id, queueCount = count, trackRevision = -revision),
            carLifeItemId = id,
        )
        fallback = Fallback(owner, source, snapshot)
    }

    @Synchronized fun clearFallback() {
        fallback = null
    }

    fun fallbackSnapshot(activeOwner: Long?): Iap2NowPlaying? =
        fallback?.takeIf { it.owner == activeOwner }?.snapshot

    fun fallbackTrack(activeOwner: Long?): Iap2NowPlayingTrack? =
        fallbackSnapshot(activeOwner)?.track()

    fun fallbackStatus(activeOwner: Long?): Int? =
        fallbackSnapshot(activeOwner)?.status

    fun enrich(activeOwner: Long?, state: NowPlaying, snapshot: Iap2NowPlaying): Iap2NowPlaying {
        val extra = binding ?: return snapshot
        if (activeOwner != extra.owner || !state.available || state.track() != extra.track ||
            (extra.duration > 0 && state.durationMs > 0 && kotlin.math.abs(extra.duration - state.durationMs) >= 1000)) return snapshot
        val details = snapshot.details
        val count = extra.queueCount?.takeIf { (details.queueIndex ?: -1) < it }
        return snapshot.copy(
            carLifeItemId = extra.itemId.takeIf { details.itemId == null },
            details = if (details.queueCount == null && count != null)
                details.copy(queueCount = count) else details,
            durationMs = if (snapshot.durationMs > 0) snapshot.durationMs else extra.duration)
    }
}
