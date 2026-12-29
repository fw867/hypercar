package io.github.hypercar.iap2

import io.github.hypercar.carui.MediaPlaybackDetails
import io.github.hypercar.carui.MusicApps
import io.github.hypercar.carui.NowPlaying
import io.github.hypercar.session.StartupRequirements
import org.json.JSONArray
import org.json.JSONObject

/** Match at receipt, never attach a previous 0x10035 to another playback instance by title alone. */
internal class CarLifeMedia(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L }) {
    private data class Binding(
        val owner: Long, val track: Iap2NowPlayingTrack, val duration: Long,
        val itemId: Long?, val queueCount: Int?,
    )

    private data class Fallback(val owner: Long, val source: String, val snapshot: Iap2NowPlaying,
        val paused: Iap2NowPlayingTrack? = null, val received: Long = 0, val expires: Long = 0,
        val confirmed: Boolean = false, val awaitingChange: Iap2NowPlayingTrack? = null,
        val confirmedByQueue: Boolean = false) {
        // Xiaomi can have no MediaSession at all. The nullable paused track
        // identifies the displaced player, not the transport.
        val carWith get() = snapshot.fallbackOwner != null
    }
    private data class CarPlusFallback(val owner: Long, val expires: Long, val sample: Iap2NowPlaying,
                                       val player: Iap2NowPlayingTrack?, val source: String) {
        fun matches(state: NowPlaying): Boolean {
            if (!state.available) return player == null
            return player == Iap2NowPlayingSource.artworkKey(state) &&
                (sample.durationMs <= 0 || state.durationMs <= 0 ||
                    kotlin.math.abs(sample.durationMs - state.durationMs) < 1000)
        }
    }

    @Volatile private var binding: Binding? = null
    @Volatile private var fallback: Fallback? = null
    @Volatile private var carPlusFallback: CarPlusFallback? = null
    private val carWithCover = CarWithDisplayCover()

    // A MEDIA edge only permits looking for a real player. It is never itself a track.
    // New identities fence late session queries across pause/resume and source resets.
    class Playing internal constructor(val owner: Long)
    @Volatile private var playing: Playing? = null
    fun playing(owner: Long) = playing?.takeIf { it.owner == owner }
    private data class DisplayPlayer(val edge: Playing, val value: NowPlaying, val until: Long)
    private var displayPlayer: DisplayPlayer? = null
    // Never re-advertise a superseded paused player's cover between two tracks.
    // Retain only its identity, not the bitmap or any previous display metadata.
    private var superseded: Pair<Long, Iap2NowPlayingTrack>? = null

    @Synchronized fun setDisplayPlayer(edge: Playing, selected: NowPlaying, value: NowPlaying?,
        queueChanged: Boolean = false) {
        if (edge !== playing || !selected.paused) return
        val waiting = fallback?.takeIf { it.owner == edge.owner && it.awaitingChange != null }
        displayPlayer = value?.takeIf { it.displayOnlyOwner == edge.owner && it.available &&
            it.playing && it.playbackStatus == 1 && it.title.isNotBlank() }?.let {
            // A fresh session wins. CMD can lead the queue callback by one turn.
            fallback = waiting?.takeIf { song -> song.awaitingChange == it.track() &&
                nowMs() - song.received in 0..5_000L }
            superseded = edge.owner to selected.track()
            DisplayPlayer(edge, it, nowMs() + 10_000)
        }
        if (displayPlayer == null && waiting != null) {
            // A pause, a failed lookup or losing the observer does not confirm a skip.
            fallback = waiting.takeIf { queueChanged && nowMs() - it.received in 0..5_000L }
                ?.copy(awaitingChange = null, confirmedByQueue = true)
        } else if (displayPlayer == null && queueChanged &&
            fallback?.let { it.owner == edge.owner && it.confirmedByQueue } == true) {
            // The one CMD update that led the observer only belongs to the
            // first skip. Never replay it on a second skip or a return to A.
            fallback = null
        }
    }

    @Synchronized fun displayPlayer(owner: Long?, selected: NowPlaying): NowPlaying {
        val old = superseded ?: return selected
        if (old.first != owner || !selected.paused || old.second != selected.track()) return selected
        val active = displayPlayer
        if (active != null && active.edge === playing && active.edge.owner == owner &&
            nowMs() < active.until) return active.value
        return if (fallback(owner, selected) != null) selected else NowPlaying()
    }

    // 0x10035 has no playback clock. Never synthesize a playing state or seek capability.
    fun fallback(activeOwner: Long?, state: NowPlaying): Iap2NowPlaying? {
        fallback?.takeIf { it.carWith && it.owner == activeOwner && it.confirmed &&
            it.awaitingChange == null && nowMs() < it.expires &&
            (if (it.paused == null) !state.available else state.paused && it.paused == state.track())
        }?.let { return it.snapshot }
        val current = carPlusFallback ?: return null
        if (current.owner != activeOwner || nowMs() >= current.expires) return null
        if (!current.matches(state)) return null
        return if (state.available) current.sample.copy(status = state.playbackStatus) else current.sample
    }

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
        if (status != 1 || playing?.owner != owner) {
            playing = if (status == 1) Playing(owner) else null
            displayPlayer = null
        }
        playbackOwner = owner
        playback = if (status == 3) 0 else status
        carPlusFallback?.takeIf { it.owner == owner }?.let {
            // After expiry require both a fresh playback edge and fresh metadata for a replay.
            // Neither repeated PLAY nor another copy of the old title can revive the entry.
            val restarting = status == 1 && it.sample.status != 1 && nowMs() >= it.expires
            carPlusFallback = if (status == 0 || restarting) null else it.copy(sample = it.sample.copy(status = playback))
        }
        val current = fallback ?: return
        fallback = when {
            current.owner != owner || status == 0 -> null
            !current.carWith -> current.copy(snapshot = current.snapshot.copy(status = playback))
            current.awaitingChange != null && status != 1 -> null
            // CMD can lead MEDIA. Require the matching playback edge promptly and never
            // resurrect a paused song on a later INIT without fresh metadata.
            current.confirmed && (status == 3 || status == 1 && current.snapshot.status == 2) ||
                status == 2 && !current.confirmed || nowMs() >= current.expires ||
                !current.confirmed && nowMs() - current.received > 5_000 -> null
            else -> current.copy(snapshot = current.snapshot.copy(status = playback),
                confirmed = current.confirmed || status == 1).also {
                if (it.confirmed && current.paused != null) superseded = owner to current.paused
            }
        }
    }

    @Synchronized fun receive(
        owner: Long,
        json: String,
        state: NowPlaying,
        artwork: ByteArray? = null,
        carPlus: Boolean = false,
        carWith: Boolean = false,
    ) {
        val previousCarPlus = carPlusFallback
        carPlusFallback = null
        if (json.isEmpty()) {
            playbackOwner = null
            playback = 0
            playing = null
            displayPlayer = null
            superseded = null
        }
        if (json.isEmpty() || json == "[]") {
            binding = null
            fallback = null
            return
        }
        if (carPlus && (!state.available || state.title.isBlank())) {
            binding = null
            fallback = null
            val song = runCatching { JSONArray(json).takeIf { it.length() == 1 }?.getJSONObject(0) }.getOrNull() ?: return
            val title = (song.opt("title") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return
            val source = song.optString("source").trim()
            val pkg = source.takeIf { '.' in it } ?: "com.oplus.ocar"
            val duration = song.optLong("duration").coerceIn(0, 86_400_000)
            val artist = song.optString("artist").trim()
            val album = song.optString("album").trim()
            if (state.available && (state.packageName != pkg ||
                    state.artist.isNotBlank() && state.artist.trim() != artist ||
                    state.album.isNotBlank() && album.isNotBlank() && state.album.trim() != album ||
                    duration > 0 && state.durationMs > 0 && kotlin.math.abs(duration - state.durationMs) >= 1000)) return
            val player = if (state.available) state.track() else null
            val id = songId(song)
            val old = previousCarPlus?.takeIf { it.owner == owner && it.source == source && it.player == player &&
                (duration == 0L || it.sample.durationMs == 0L || kotlin.math.abs(it.sample.durationMs - duration) < 1000) &&
                it.sample.appBundleId == pkg && it.sample.carLifeItemId == id && it.sample.title == title &&
                it.sample.artist == artist && it.sample.album == album }
            if (old == null) revision++
            val sample = Iap2NowPlaying(title, artist, album, "Car+", durationMs = duration,
                fallbackOwner = owner, status = if (owner == playbackOwner) playback else 0, appBundleId = pkg, carLifeItemId = id,
                details = MediaPlaybackDetails(trackRevision = -revision))
            // Repeated reports of the same song must not keep a stale title alive indefinitely.
            val ttl = if (duration > 0) (duration - state.positionMs.coerceAtLeast(0)).coerceAtLeast(0) else 180_000L
            carPlusFallback = CarPlusFallback(owner, old?.expires ?: (nowMs() + ttl), sample, player, source)
            return
        }
        val xiaomi = carWith && !carPlus
        val paused = xiaomi && state.available && state.paused
        val previousSong = fallback
        if (xiaomi || previousSong?.carWith == true) fallback = null
        val entries = runCatching {
            val list = JSONArray(json)
            (0 until list.length()).map { list.getJSONObject(it) }
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return
        binding = null
        if (state.available) {
            fallback = null
            // A report matching the selected player enriches that session even
            // while paused. Unrelated MEDIA must not turn it into a playing song.
            if (state.packageName.isNotBlank() && state.title.isNotBlank() && state.artist.isNotBlank()) {
                entries.singleOrNull { it.matches(state) }?.let { entry ->
                    binding = Binding(owner, state.track(), entry.getLong("duration"), songId(entry),
                        entry.optInt("count").takeIf { it > 0 })
                    return
                }
            }
            if (!paused) return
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
        if (paused && (id == null || source != StartupRequirements.CARWITH_PACKAGE &&
                !MusicApps.isKnownPlayer(source) && source.toLongOrNull()?.let { it > 0 } != true)) return
        val now = if (xiaomi) nowMs() else 0L
        // Never let an unrelated CMD update take over from a live player. Keep
        // only an explicit next song from this very player until its callback.
        val active = displayPlayer?.takeIf { paused && it.edge === playing && it.edge.owner == owner &&
            now < it.until }?.value
        if (active != null && (source != active.packageName || entry.matches(active))) return
        val count = entry.optInt("count").takeIf { it > 0 }
        val album = entry.optString("album").trim()
        val selected = if (paused) state.track() else null
        // A repeat after expiry or PAUSE can precede the next PLAY. Fence the
        // old artwork and require a fresh MEDIA edge even for the same song ID.
        val prior = previousSong?.takeIf {
            it.carWith == xiaomi && it.owner == owner && it.source == source && it.paused == selected &&
                (!xiaomi || now < it.expires &&
                    (if (it.confirmed) it.snapshot.status == 1 else now - it.received in 0..5_000L))
        }
        val previous = prior?.snapshot
        val duration = entry.optLong("duration").coerceAtLeast(0)
        val sameTrack = previous?.takeIf {
            it.title == title && it.artist == artist && it.album == album && it.carLifeItemId == id &&
                (duration == 0L || it.durationMs == 0L || kotlin.math.abs(it.durationMs - duration) < 1000)
        }
        // Numeric sources share an empty bundle id. Invalidate in-flight artwork even
        // when the replacement player publishes identical song ids and titles.
        val jpeg = artwork?.takeIf { bytes ->
            bytes.size in 3..Iap2NowPlayingSession.MAX_ARTWORK && bytes[0] == 0xff.toByte() &&
                bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte()
        }
        val priorArt = sameTrack?.artwork
        val cover = when {
            jpeg == null -> priorArt
            !xiaomi -> jpeg
            jpeg.contentEquals(priorArt) -> priorArt
            // A new 0x10035 title can still carry the last recording's JPEG.
            // Check only a changed image, without decoding or retaining a second copy.
            carWithCover.accept(owner, Iap2NowPlayingTrack(source, id, title, artist, album),
                java.util.zip.CRC32().apply { update(jpeg) }.value) -> jpeg
            else -> priorArt
        }
        // SETUP and every chunk consult trackRevision before writing. A different
        // JPEG retires old chunks, while duplicates must not restart the transfer.
        if (sameTrack == null || xiaomi && cover !== priorArt) revision++
        val snapshot = Iap2NowPlaying(
            title = title,
            artist = artist,
            album = album,
            appName = source.takeIf { it.isNotBlank() && !it.all { c -> c.isDigit() } }
                ?: if (xiaomi) "CarWith" else "CarLife",
            fallbackOwner = owner.takeIf { xiaomi },
            durationMs = duration.takeIf { it > 0 } ?: sameTrack?.durationMs ?: 0L,
            status = if (owner == playbackOwner) playback else 0,
            artwork = cover,
            appBundleId = source.takeIf { '.' in it } ?: "",
            details = MediaPlaybackDetails(itemId = id, queueCount = count, trackRevision = -revision),
            carLifeItemId = id,
        )
        fallback = if (!xiaomi) Fallback(owner, source, snapshot)
        // Do not slide a live track's expiration. Before MEDIA starts, however,
        // the latest CMD sample owns the five-second confirmation window.
        else if (sameTrack != null && prior.confirmed) prior.copy(snapshot = snapshot)
        else {
            Fallback(owner, source, snapshot, selected, now,
                now + (snapshot.durationMs.takeIf { it > 0 } ?: 180_000), snapshot.status == 1, active?.track())
        }
        if (selected != null && fallback?.confirmed == true) superseded = owner to selected
    }

    @Synchronized fun retire(owner: Long) {
        if (superseded?.first == owner) superseded = null
        if (binding?.owner == owner) binding = null
        if (fallback?.owner == owner) fallback = null
        if (carPlusFallback?.owner == owner) carPlusFallback = null
        if (playbackOwner == owner) {
            playing = null
            displayPlayer = null
            playbackOwner = null
            playback = 0
        }
    }

    @Synchronized fun clearFallback() {
        superseded = null
        displayPlayer = null
        binding = null
        fallback = null
        carPlusFallback = null
    }

    @Synchronized fun playerChanged(state: NowPlaying) {
        binding?.let { if (!it.matches(state)) binding = null }
        if (superseded != null && (!state.paused || superseded?.second != state.track())) {
            displayPlayer = null
            superseded = null
        }
        fallback?.let { old ->
            if (old.paused != null) {
                if (!state.paused || old.paused != state.track()) fallback = null
            } else if (state.available) fallback = null
        }
        val current = carPlusFallback ?: return
        if (!current.matches(state)) carPlusFallback = null
    }

    fun fallbackSnapshot(activeOwner: Long?): Iap2NowPlaying? =
        fallback?.takeIf { it.owner == activeOwner && !it.carWith }?.snapshot

    fun fallbackTrack(activeOwner: Long?): Iap2NowPlayingTrack? =
        fallbackSnapshot(activeOwner)?.track()

    fun fallbackStatus(activeOwner: Long?): Int? =
        fallbackSnapshot(activeOwner)?.status

    private fun Binding.matches(state: NowPlaying) = state.available && state.track() == track &&
        (duration <= 0 || state.durationMs <= 0 || kotlin.math.abs(duration - state.durationMs) < 1000)

    fun enrich(activeOwner: Long?, state: NowPlaying, snapshot: Iap2NowPlaying): Iap2NowPlaying {
        val extra = binding ?: return snapshot
        if (activeOwner != extra.owner || !extra.matches(state)) return snapshot
        val details = snapshot.details
        val count = extra.queueCount?.takeIf { (details.queueIndex ?: -1) < it }
        return snapshot.copy(
            carLifeItemId = extra.itemId.takeIf { details.itemId == null },
            details = if (details.queueCount == null && count != null)
                details.copy(queueCount = count) else details,
            durationMs = if (snapshot.durationMs > 0) snapshot.durationMs else extra.duration)
    }
}
