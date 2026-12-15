package io.github.hypercar.iap2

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

    @Volatile private var binding: Binding? = null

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

    // The engine gate serializes updates and rejects retired callbacks, including source resets.
    fun receive(owner: Long, json: String, state: NowPlaying) {
        if (json.isEmpty() || json == "[]") {
            binding = null
            return
        }
        if (!state.available || state.packageName.isBlank() || state.title.isBlank() || state.artist.isBlank()) return
        val entry = runCatching {
            val list = JSONArray(json)
            (0 until list.length()).map { list.getJSONObject(it) }.singleOrNull { it.matches(state) }
        }.getOrNull() ?: return
        val id = entry.optString("songId").takeIf { it.isNotBlank() }?.let {
            it.toLongOrNull() ?: (it.hashCode().toLong() and 0xffff_ffffL)
        }?.takeIf { it > 0 }
        val count = entry.optInt("count").takeIf { it > 0 }
        binding = Binding(owner, state.track(), entry.getLong("duration"), id, count)
    }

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
