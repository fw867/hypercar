package io.github.hypercar.carui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.AudioAttributes
import android.media.Rating
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.provider.Settings
import android.service.notification.NotificationListenerService
import androidx.core.app.NotificationManagerCompat
import io.github.hypercar.core.RustCoreBridge
import io.github.hypercar.iap2.CarLifeMedia
import io.github.hypercar.iap2.Iap2NowPlayingSource
import io.github.hypercar.session.HyperCarRepo
import io.github.hypercar.session.EngineCallbackGate
import io.github.hypercar.shizuku.ExecResult
import io.github.hypercar.shizuku.ShellDispatchCancelled
import io.github.hypercar.shizuku.ShizukuTools
import io.github.hypercar.spike.SpikeShell
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking

internal const val APPLE_MUSIC_PACKAGE = "com.apple.android.music"

// Only two explicit rejections allow a transport fallback. A lost reply
// cannot tell us whether the player already processed that edge.
private enum class KeyReply { ACCEPTED, REJECTED, UNKNOWN }

private fun sendKeyEdges(send: (Int) -> Boolean): KeyReply {
    val down = runCatching { send(KeyEvent.ACTION_DOWN) }.getOrNull()
    val up = runCatching { send(KeyEvent.ACTION_UP) }.getOrNull()
    return when {
        down == true || up == true -> KeyReply.ACCEPTED
        down == false && up == false -> KeyReply.REJECTED
        else -> KeyReply.UNKNOWN
    }
}

internal fun sendPlayerKey(pkg: String, accepted: (() -> Unit)? = null, send: (Int) -> Boolean): Boolean {
    if (pkg != APPLE_MUSIC_PACKAGE) return false
    val reply = sendKeyEdges(send)
    if (reply == KeyReply.ACCEPTED) accepted?.invoke()
    return reply != KeyReply.REJECTED
}

// Only for discrete next/previous presses. Publish outside dispatch's session
// callback so a failed audio notification can never cause a second key.
internal fun dispatchTrackSkip(usage: Int, session: (Int, Int) -> Boolean, system: (Int) -> Unit,
                               accepted: (() -> Unit)?): String {
    if (usage != 0xB5 && usage != 0xB6) return "unsupported"
    var uncertain = false
    val route = CarMediaKeys.dispatch(usage, session = { code ->
        val reply = sendKeyEdges { action -> session(code, action) }
        uncertain = reply == KeyReply.UNKNOWN
        reply != KeyReply.REJECTED
    }, system = system)
    if (uncertain) return "selected-session-unconfirmed"
    accepted?.invoke()
    return route
}

private fun MediaController.sendCardKey(code: Int, accepted: (() -> Unit)?): Boolean {
    val now = SystemClock.uptimeMillis()
    return sendPlayerKey(packageName, accepted) { action ->
        dispatchMediaButtonEvent(KeyEvent(now, now, action, code, 0))
    }
}

// Stamp before the Binder call so a player callback arriving during dispatch
// can supersede the command. Only a completed dispatch may publish the stamp.
internal fun trackSkipNotice(code: Int, key: CarMediaKeys.Receipt, current: () -> CarMediaKeys.Receipt?,
                             publish: (Long, Long) -> Unit): (() -> Unit)? {
    if (key.engine == 0L || key.video != null ||
        (code != KeyEvent.KEYCODE_MEDIA_NEXT && code != KeyEvent.KEYCODE_MEDIA_PREVIOUS)) return null
    val dispatchedNs = System.nanoTime()
    return {
        val live = current()
        if (live != null && key.engine == live.engine && key.matches(live.generation, live.selection)) {
            publish(key.engine, dispatchedNs)
        }
    }
}

// One registration owns one identity. A player can clear metadata between two
// songs, and a same-token refresh can discover the next song before its callback.
internal class PlayerTrackBoundary {
    private var id: String? = null
    private var text: MusicTrackText? = null

    fun observe(mediaId: String?, track: MusicTrackText?): Boolean {
        val newId = mediaId?.takeIf(String::isNotBlank)
        val newText = track?.takeIf { it.title.isNotBlank() }
        val previous = text
        // A title and its artist can arrive in separate updates. A missing
        // artist conveys no change and must not erase a known one.
        val changed = if (id != null && newId != null) id != newId
            else previous != null && newText != null && (previous.title != newText.title ||
                previous.artist.isNotBlank() && newText.artist.isNotBlank() && previous.artist != newText.artist)
        if (changed || newId != null) id = newId
        if (changed || newText != null && (previous?.title != newText.title || newText.artist.isNotBlank())) text = newText
        return changed
    }
}

private fun PlayerTrackBoundary.observeMetadata(pkg: String, value: MediaMetadata?): Boolean =
    value != null && observe(playbackMediaId(pkg, value.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)),
        musicTrackText(value::getString))

// A home can outlive its receiver session, and a player can outlive both.
internal data class MusicCardOwner(val home: Long, val session: Long) {
    fun matches(currentHome: Long, player: Long) = home == currentHome && session == player
}

internal class AppleCardSeeks {
    private val revision = java.util.concurrent.atomic.AtomicLong()
    fun advance() = revision.incrementAndGet()

    // Only the latest release can leave the queue. The shell rechecks the same
    // predicate after reading live metadata, immediately before seekTo().
    fun dispatch(ticket: Long, current: () -> Boolean,
                 shell: (admit: () -> Boolean) -> Boolean?, direct: (admit: () -> Boolean) -> Unit) {
        val claimed = ticket + 1
        if (!revision.compareAndSet(ticket, claimed)) return
        fun admit() = revision.get() == claimed && current()
        try {
            if (admit() && shell(::admit) == null && admit()) direct(::admit)
        } finally {
            // A lost Binder reply can outlive the caller. Never retire a newer drag.
            revision.compareAndSet(claimed, claimed + 1)
        }
    }
}

internal class ReceiverPauseTarget<P, K>(val player: P, val token: K, val generation: Long, val switchRevision: Long) {
    val playingSinceNs = System.nanoTime()
    fun activeIn(sessions: List<P>, tokenOf: (P) -> K): P? = sessions.firstOrNull { tokenOf(it) == token }
    fun matches(selected: K?, generation: Long, switchRevision: Long) =
        token == selected && this.generation == generation && this.switchRevision == switchRevision
}

internal object SamsungTrackKey {
    // Identity also fences a resume and pause at the same clock tick.
    class PlaybackEdge(val state: Int?, val sinceNs: Long) {
        fun accepts(current: PlaybackEdge, receivedNs: Long, nowNs: Long): Boolean =
            current === this && receivedNs >= sinceNs && nowNs - receivedNs in 0L until 1_000_000_000L
    }

    fun action(usage: Int): Long = when (usage) {
        0xb5 -> PlaybackState.ACTION_SKIP_TO_NEXT
        0xb6 -> PlaybackState.ACTION_SKIP_TO_PREVIOUS
        else -> 0L
    }

    // During player handoff the old session can disappear before its replacement
    // publishes PLAYING. Do not reinterpret that gap as an idle native player.
    fun idleFallback(states: List<Int?>, sinceNs: Long, receivedNs: Long): Boolean =
        (sinceNs == Long.MIN_VALUE || receivedNs - sinceNs >= 1_000_000_000L) && states.all {
            it == PlaybackState.STATE_PAUSED || it == PlaybackState.STATE_STOPPED || it == PlaybackState.STATE_NONE
        }

    fun <T> reject(target: T, playing: List<T>, localMusic: Boolean, action: Long, supported: Long): String? = when {
        playing.distinct().singleOrNull() != target -> "no-unique-active-target"
        !localMusic -> "not-local-music"
        action == 0L || supported and action == 0L -> "unsupported"
        else -> null
    }
}

internal class VoiceMusicResume(private val paused: CarMediaKeys.Receipt, private val command: Long) {
    fun matches(current: CarMediaKeys.Receipt, latestCommand: Long) =
        command == latestCommand && paused.engine == current.engine &&
            paused.matches(current.generation, current.selection)
}

private fun MediaController.isPlayingPhoneMusic(context: Context, preferred: String?): Boolean =
    playbackState?.state == PlaybackState.STATE_PLAYING && isLocalMusic(context, preferred)

private fun MediaController.isLocalMusic(context: Context?, preferred: String?): Boolean {
    if (ShortVideoApps.isSupported(packageName)) return false
    val info = playbackInfo ?: return false
    if (info.playbackType != MediaController.PlaybackInfo.PLAYBACK_TYPE_LOCAL) return false
    return packageName == preferred || MusicApps.isKnownPlayer(packageName) ||
        info.audioAttributes.contentType == AudioAttributes.CONTENT_TYPE_MUSIC ||
        runCatching { context?.packageManager?.getApplicationInfo(packageName, 0)?.category }.getOrNull() == ApplicationInfo.CATEGORY_AUDIO
}

private fun playerLabel(context: Context?, pkg: String): String = runCatching {
    val pm = context?.packageManager ?: return@runCatching pkg
    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString().ifBlank { pkg }
}.getOrDefault(pkg)

internal fun <T : Any, K> shortVideoPauseTargets(
    active: List<T>?, selected: T?, tokenOf: (T) -> K, isActiveMusic: (T) -> Boolean,
): List<T> {
    // A newly playing session can appear before the controller callback. Never
    // retarget an old pause, even when only one player is currently audible.
    if (selected == null) return emptyList()
    val token = tokenOf(selected)
    val target = if (active == null) selected else active.firstOrNull { tokenOf(it) == token }
    return listOfNotNull(target?.takeIf(isActiveMusic))
}

internal fun supersedesMusicResume(selected: String, pending: String?, autoPlayPending: Boolean) =
    autoPlayPending || pending != null && pending != selected

internal data class ConnectMedia(val pkg: String, val projection: Boolean)

// Only the card host can launch a projected app. A former music session must
// never be the fallback for an unavailable projection or an empty follow target.
internal fun connectMedia(mode: MusicCardMode, fixed: String, current: String?,
    defaultPlayer: String, preferred: String?, saved: String?): ConnectMedia? {
    val projected = mode == MusicCardMode.PROJECTION
    val target = if (projected) fixed.ifBlank { current.orEmpty() }
        else defaultPlayer.ifBlank { preferred ?: saved ?: current.orEmpty() }
    return target.takeIf { it.isNotBlank() }?.let { ConnectMedia(it, projected) }
}

internal fun needsConnectPlay(state: Int?) = state != PlaybackState.STATE_PLAYING &&
    state != PlaybackState.STATE_BUFFERING && state != PlaybackState.STATE_CONNECTING

/** Capture the selection before queuing work. A user transport command supersedes autoplay. */
internal class MusicLaunchRequest(
    private val owner: Long, private val selection: Long, private val browser: Any?,
    private val autoCommand: Long? = null,
) {
    val automatic get() = autoCommand != null
    fun matches(engine: Long, revision: Long, scope: Any?, command: Long, taken: Boolean): Boolean =
        owner == engine && selection == revision && browser === scope &&
            (autoCommand == null || owner != 0L && !taken && autoCommand == command)
}

// The package lock must outlive the receipt, even when the request itself was cancelled.
internal suspend fun musicStartResult(pkg: String, execute: suspend () -> ExecResult): Result<ExecResult> {
    val result = runCatching { execute() }
    val error = result.exceptionOrNull()
    if (result.getOrNull()?.unconfirmed == true || error is ShellDispatchCancelled) {
        MusicApps.noteUnconfirmedLaunch(pkg)
    }
    if (error is ShellDispatchCancelled) throw error.cancellation
    if (error is CancellationException) throw error
    return result
}

// A failed pre-dispatch check can be retried. A lost receipt cannot. Looking up the
// player can suspend, so a reconnect or a change of player must invalidate that lookup.
internal suspend fun canRetryMusicLaunch(result: ExecResult?, current: () -> Boolean, running: suspend () -> Boolean) =
    result != null && !result.ok && !result.unconfirmed && current() && !running() && current()

// Browsing a projected player is not a request to stop the current song.
internal fun pausePreviousPlayer(launchOnPhone: Boolean, automatic: Boolean, state: Int?) =
    (launchOnPhone || automatic) && canPausePlayback(state)

internal fun <T> projectedMusicTarget(
    sessions: List<T>, projected: String, current: String?, name: (T) -> String, playing: (T) -> Boolean,
    sameSession: (T) -> Boolean = { name(it) == current },
): T? = sessions.firstOrNull { name(it) == projected && sameSession(it) && playing(it) }
    ?: sessions.firstOrNull { name(it) == projected && playing(it) }
    ?: sessions.firstOrNull { sameSession(it) && playing(it) }
    ?: sessions.firstOrNull { name(it) == current && playing(it) }
    ?: sessions.firstOrNull(playing)
    ?: sessions.firstOrNull(sameSession)
    ?: sessions.firstOrNull { name(it) == current }

internal fun canPausePlayback(state: Int?) = state == PlaybackState.STATE_PLAYING ||
    state == PlaybackState.STATE_BUFFERING || state == PlaybackState.STATE_CONNECTING

internal class ProjectedPlayback<Token : Any>(
    private val taskId: Int, private val reusedTask: Boolean, private val before: Set<Token>,
) {
    @Volatile private var observed: Token? = null
    val needsObservation get() = observed == null

    fun observe(currentTaskId: Int, tokens: List<Token>) {
        if (currentTaskId != taskId) return
        val token = tokens.singleOrNull() ?: return
        if (observed == null && (before.isEmpty() || reusedTask && before == setOf(token))) observed = token
    }

    fun pauseToken(currentTaskId: Int?, tokens: List<Token>): Token? {
        if (currentTaskId != taskId) return null
        return observed?.takeIf { tokens.singleOrNull() == it }
    }
}

/**
 * 音乐卡片的数据源：NotificationListenerService 权限 + MediaSessionManager.getActiveSessions。
 *
 * 为什么两条都要：
 *  - `getActiveSessions` 需要「通知使用权」的 listener 组件授权，否则 SecurityException；
 *  - 第三方播放器（QQ音乐/汽水/网易云）通过 MediaSession 暴露 metadata 与 transport 控制，
 *    这是标准接口，不需要各家私有 SDK。
 *
 * 歌词单独由 MusicLyrics 处理，不改写标准 MediaSession 元数据。
 */
data class NowPlaying(
    val available: Boolean = false,
    val packageName: String = "",
    val appLabel: String = "",
    val title: String = "",
    val artist: String = "",
    val albumArt: Bitmap? = null,
    val playing: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val reason: String = "",
    val liked: Boolean = false,
    val canLike: Boolean = false,
    val album: String = "",
    val playbackStatus: Int = 0,
    val mediaDetails: MediaPlaybackDetails = MediaPlaybackDetails(),
    val artworkPending: Boolean = false,
    // PlaybackState timestamps use elapsedRealtime.
    val positionAnchor: MediaPlaybackPositionAnchor? = null,
    internal val playbackRun: Long = 0,
    internal val lyricRevision: Long = 0,
    internal val artworkGeneration: Int = albumArt?.generationId ?: 0,
    // iAP2 status 2 also covers buffering/connecting. Only a real pause can be stale.
    internal val paused: Boolean = false,
    internal val displayOnlyOwner: Long? = null,
    internal val displayWithoutQueue: Boolean = false,
)

/** Position and rate at a timestamp from the consumer's monotonic clock. */
data class MediaPlaybackPositionAnchor(val positionMs: Long, val updatedAtMs: Long, val speed: Float) {
    internal fun positionAt(nowMs: Long, durationMs: Long): Long {
        val elapsedMs = (nowMs.toDouble() - updatedAtMs).coerceAtLeast(0.0)
        val projectedMs = (positionMs + elapsedMs * speed).toLong()
        return projectedMs.coerceIn(0L, if (durationMs > 0) durationMs else Long.MAX_VALUE)
    }

    internal fun hasDiscontinuity(next: MediaPlaybackPositionAnchor): Boolean =
        next.updatedAtMs > updatedAtMs &&
            kotlin.math.abs(next.positionMs.toDouble() - positionAt(next.updatedAtMs, 0)) > 1_500

    internal inline fun reportDiscontinuity(next: MediaPlaybackPositionAnchor, report: (restart: Boolean) -> Unit) {
        if (hasDiscontinuity(next)) report(next.positionMs in 0L..1_500L)
    }
}

/** PlaybackState and metadata callbacks have independent delivery times on the same token. */
internal class PlayerPlaybackBoundary(initialUpdateMs: Long?, initial: MediaPlaybackPositionAnchor?, nowMs: Long) {
    private var latestMs = initialUpdateMs?.takeIf { it in 1..nowMs } ?: 0L
    private var trackSinceMs = 0L
    private var anchor = initial?.takeIf { it.updatedAtMs in 1..nowMs }

    fun trackChanged(nowMs: Long) {
        trackSinceMs = nowMs
        anchor = null
    }

    fun accept(state: Int?, updatedMs: Long?, receivedMs: Long, position: MediaPlaybackPositionAnchor?,
               report: (restart: Boolean) -> Unit): Boolean {
        // Position timestamps may be equal across PAUSED and PLAYING, or omitted.
        if (updatedMs != null && updatedMs in 1..receivedMs) {
            if (updatedMs < latestMs) return false
            latestMs = updatedMs
        }
        // Pre-change positions can still carry a valid state transition, but
        // they cannot establish the new song's first position.
        if (position != null && position.updatedAtMs in trackSinceMs..receivedMs) {
            anchor?.reportDiscontinuity(position, report)
            anchor = position
        } else when (state) {
            PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING, PlaybackState.STATE_SKIPPING_TO_NEXT,
            PlaybackState.STATE_SKIPPING_TO_PREVIOUS, PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM -> Unit
            else -> anchor = null
        }
        return true
    }
}

data class MediaPlaybackDetails(
    val itemId: Long? = null,
    val trackNumber: Int? = null,
    val trackCount: Int? = null,
    val discNumber: Int? = null,
    val genre: String = "",
    val composer: String = "",
    val liked: Boolean? = null,
    val queueIndex: Int? = null,
    val queueCount: Int? = null,
    val speed: Float? = null,
    val canSeek: Boolean = false,
    val sessionRevision: Long = 0,
    val trackRevision: Long = 0,
)

/** Keep all outstanding pause requests across A → B → C, including when B has no session yet. */
internal class BrowserMusicScope<K : Any>(
    val owner: Any, var savedPreference: String?, val savedManualPause: Boolean,
) {
    var chosen: String? = null
        private set
    var pausing: Map<K, String> = emptyMap()
        private set

    fun select(target: String, previous: K?, previousPackage: String?) {
        chosen = target
        val pending = pausing.filterValues { it != target }.toMutableMap()
        if (previous != null && previousPackage != null && previousPackage != target) {
            pending[previous] = previousPackage
        }
        pausing = pending
    }

    fun confirmed(active: Set<K>) {
        if (pausing.isNotEmpty()) pausing = pausing.filterKeys { it in active }
    }
}

/** An explicit browser pick must not fall back to the paused player while the new app starts. */
internal fun <T> browserMusicPlayer(
    players: List<T>, pending: String?, current: String?, preferred: String?,
    packageOf: (T) -> String, playing: (T) -> Boolean, titled: (T) -> Boolean,
): T? {
    if (pending != null) {
        val matches = players.filter { packageOf(it) == pending }
        return matches.firstOrNull(playing) ?: matches.firstOrNull()
    }
    return players.firstOrNull(playing)
        ?: players.firstOrNull { packageOf(it) == current }
        ?: players.firstOrNull { packageOf(it) == preferred }
        ?: if (preferred == null && current == null) players.firstOrNull(titled) else null
}

internal fun observeMediaSessions(carListening: Boolean, browserActive: Boolean) =
    carListening || browserActive

internal fun useMusicSessionFallback(source: String?, access: Boolean, attached: Boolean) =
    source == "car_ui" && access && !attached

internal fun <T> carWithDisplayPlayer(
    players: List<T>, playing: (T) -> Boolean, music: (T) -> Boolean,
): T? = players.singleOrNull(playing)?.takeIf(music)

// LatestMusicQuery delivers only its current ticket on the main thread. Only
// a usable reply earns the normal five-second interval within the ten-second TTL.
internal class CarWithDisplayPoll {
    private var startedAt: Long? = null
    private var completed = false

    fun begin(now: Long, force: Boolean = false, awaitingReturn: Boolean = false): Boolean {
        val age = startedAt?.let { now - it }
        // An exception or stalled Binder call may deliver no callback at all.
        if (!force && age != null && (age <= 2_000 || completed && !awaitingReturn && age < 5_000)) return false
        startedAt = now
        completed = false
        return true
    }

    fun accept(now: Long, current: Boolean): Boolean {
        val start = startedAt ?: return false
        completed = current && now - start in 0..2_000L
        if (!completed) retry()
        return completed
    }

    fun retry() { startedAt = null }
}

/** Android delivers active queue IDs, metadata and artwork independently.
 * Keep recording identities and bitmap generations, never the bitmaps. */
internal class CarWithDisplayTracks(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L }) {
    data class Song(val id: String?, val text: MusicTrackText, val album: String, val durationMs: Long) {
        fun differsFrom(other: Song) = text != other.text || id != null && other.id != null && id != other.id

        // A player can fill in the album and duration after it has published the
        // title. Keep that title visible during the new Binder read only when
        // the recording is identified and no known field is being replaced.
        fun completes(other: Song) = id != null && id == other.id && matchesAnnouncement(other)

        // A skip to a different title can be confirmed without a media ID.
        // Do not relax sameRecording() when proving a return to the old title.
        fun matchesAnnouncement(other: Song) = text == other.text && (other.id == null || id == other.id) &&
            (other.album.isBlank() || album == other.album) &&
            (other.durationMs == 0L || durationMs == other.durationMs)

        fun sameRecording(other: Song) = this == other || completes(other)
    }
    data class Accepted(val revision: Long, val allowArtwork: Boolean, val withoutQueue: Boolean)

    private var revision = 0L
    private var queue: Long? = null
    private var queueCallbackAt: Long? = null
    private var song: Song? = null
    private var songQueue: Long? = null
    private var returnedAt: Long? = null
    private var waitingForSong = false
    private var pendingSong: Song? = null
    private var pendingSince = 0L
    private var repeatedSong = false
    private var originalReadAt: Long? = null
    private var earlyMetadataAt: Long? = null
    private data class Cover(val song: Song, val generation: Int)
    private val covers = ArrayDeque<Cover>(3)
    private val rejectedCovers = ArrayDeque<Cover>(2)
    private val cover get() = covers.lastOrNull()?.generation ?: 0
    private var previousCover = 0
    private var playing = true

    private fun inReturnWindow(now: Long) = returnedAt?.let { now - it in 0..2_000L } == true
    val confirmedReturn: Boolean get() = playing && !waitingForSong && inReturnWindow(nowMs())

    val awaitingReturnRead: Boolean get() =
        playing && queue == null && pendingSong != null && (confirmedReturn || repeatedSong || originalReadAt != null)

    fun changedQueue(queueId: Long?) = queueId != null && queue != null && queueId != queue

    // Ignore progress callbacks. A pause followed immediately by PLAYING must
    // still invalidate a read started before either callback.
    fun playback(active: Boolean, queueId: Long?): Boolean {
        if (changedQueue(queueId)) queueCallbackAt = nowMs()
        return updatePlayback(active, queueId)
    }

    private fun updatePlayback(active: Boolean, queueId: Long?, observedAt: Long? = null): Boolean {
        val moved = changedQueue(queueId)
        if (queueId != null) queue = queueId
        if (moved) {
            val now = observedAt ?: nowMs()
            returnedAt = if (queueId == songQueue) now else null
            waitingForSong = song != null && earlyMetadataAt?.let { now - it in 0..2_000L } != true
            if (!waitingForSong && song != null) songQueue = queueId
        }
        if (!active || moved) {
            earlyMetadataAt = null
            originalReadAt = null
            repeatedSong = false
            if (!active && queue == null) returnedAt = null
        }
        if (!moved && playing == active) return false
        playing = active
        revision++
        return true
    }

    fun metadataChanged(next: Song?): Boolean {
        // A duplicate of the previous callback cannot cancel an announced skip.
        val prior = song
        if (next != null && prior != null) {
            if (next.sameRecording(prior)) {
                repeatedSong = pendingSong != null
                return false
            }
            if (next.differsFrom(prior)) {
                // Several skips can arrive before a Binder query catches up. A
                // duplicate B after A → B → A must not revoke the return hint.
                val pending = pendingSong
                if (pending == null || pending.differsFrom(next)) {
                    pendingSince = nowMs()
                    pendingSong = next
                    repeatedSong = false
                    originalReadAt = null
                } else if (next.id != null) {
                    // A partial repeat may omit the ID, but cannot revoke a known one.
                    pendingSong = next
                }
                // Keep a verified return visible until the fresh read confirms
                // a real skip. The observer still requests that read immediately.
                if (queue == null && confirmedReturn) return false
            }
        }
        revision++
        return true
    }

    // A skipped recording can be observed only once, in a discarded Binder read.
    // Its bitmap can still be attached to the title that follows.
    private fun rememberRejectedCover(next: Song, generation: Int) {
        if (generation == 0 || covers.any { it.generation == generation } ||
            rejectedCovers.any { it.generation == generation }) return
        if (rejectedCovers.size == 2) rejectedCovers.removeFirst()
        rejectedCovers.addLast(Cover(next, generation))
    }

    fun accept(queueId: Long?, next: Song, generation: Int): Accepted? {
        if (!playing) return null
        val now = nowMs()
        val moved = changedQueue(queueId)
        val prior = song
        val changed = prior != null && next.differsFrom(prior)
        val expected = pendingSong
        // PlaybackState and metadata are separate Binder reads. A previous
        // queue ID must not roll back a newer callback and consume its song.
        if (moved && queueCallbackAt?.let { now - it in 0..2_000L } == true) {
            if (changed && (expected == null || next.differsFrom(expected))) rememberRejectedCover(next, generation)
            return null
        }
        // A → B → A can complete before a single read of B.
        val original = prior != null && next.sameRecording(prior)
        val withoutQueue = queueId == null && queue == null
        if (!withoutQueue && !waitingForSong && !inReturnWindow(now)) returnedAt = null
        val returned = if (withoutQueue) inReturnWindow(now)
            else queueId != null && queueId == songQueue && (moved || returnedAt != null)
        if (returned && moved) updatePlayback(true, queueId, now)
        val pendingFresh = now - pendingSince in 0..2_000L
        val confirmedSkip = withoutQueue && changed && expected != null && next.matchesAnnouncement(expected)
        val conflictsWithReturn = inReturnWindow(now) && !(returned && original) && !confirmedSkip
        // A duplicate callback for A cannot veto a new C announced after
        // the return was confirmed, even if the read finishes past the deadline.
        val repeatConflict = withoutQueue && repeatedSong && pendingFresh && !original &&
            !(confirmedSkip && inReturnWindow(pendingSince))
        if (conflictsWithReturn || repeatConflict) {
            if (changed) rememberRejectedCover(next, generation)
            return null
        }
        // A → B → A → C can report either A's or B's generation alongside C.
        // Keep only identities, so returning to B can still reuse its own art.
        val foreignCover = generation != 0 &&
            covers.any { it.generation == generation && next.differsFrom(it.song) }
        fun blockedCover() = foreignCover || generation == previousCover ||
            rejectedCovers.any { it.generation == generation }
        // A rejected bitmap must not clear an already restored image.
        if (returned && original && !waitingForSong && inReturnWindow(now) &&
            generation != 0 && blockedCover()) return null
        // A partial or missing callback cannot confirm a return on its own.
        // With no queue ID, require two matching reads separated by the guard
        // interval if we never got a complete callback for the original song.
        if (withoutQueue && expected != null && original && originalReadAt == null) originalReadAt = now
        // After a confirmed return, the next callback may lead the Binder
        // snapshot. Reading A again must not consume the pending skip to C.
        if (withoutQueue && returned && expected != null && original) return null
        val repeatedRead = withoutQueue && originalReadAt?.let { now - it > 2_000L } == true
        val replay = original && (returned || (repeatedSong || repeatedRead) && !waitingForSong && !moved &&
            queueId == songQueue && now - pendingSince > 2_000L)
        // Seeing a song other than the old one isn't enough when the latest
        // callback already named the next song.
        if (!replay && pendingFresh && expected != null &&
            (next.differsFrom(expected) || expected.id != null && next.id == null)) {
            if (changed && next.differsFrom(expected)) rememberRejectedCover(next, generation)
            return null
        }
        if (moved && !returned) updatePlayback(true, queueId, now)
        if ((waitingForSong || expected != null) && !changed && !replay) return null
        // The new recording can precede its queue callback. Duplicate metadata
        // and progress must neither discard nor extend that short allowance.
        if (changed) {
            earlyMetadataAt = if (!waitingForSong && !moved && queue != null && queueId == queue) now else null
            // B may have published no art. The last generation then still
            // belongs to A and is valid again when the player returns to A.
            previousCover = if (covers.lastOrNull()?.song?.let(next::sameRecording) == true) 0 else cover
            rejectedCovers.removeAll { next.matchesAnnouncement(it.song) }
        }
        if (queueId != null) queue = queueId
        if (queueId != null || !original) songQueue = queueId
        waitingForSong = false
        pendingSong = null
        repeatedSong = false
        originalReadAt = null
        // The first confirmed A can still be followed by a read pairing A's
        // queue with B's title. Keep the original deadline, never extend it.
        if (withoutQueue && (replay && !returned || confirmedSkip)) returnedAt = now
        else if (!replay) returnedAt = null
        if (!original) revision++
        song = next
        val allow = generation != 0 && !blockedCover()
        if (allow && (cover != generation || covers.lastOrNull()?.song != next)) {
            covers.removeAll { it.generation == generation || next.sameRecording(it.song) }
            if (covers.size == 3) covers.removeFirst()
            covers.addLast(Cover(next, generation))
        }
        return Accepted(revision, allow, withoutQueue)
    }
}

internal fun musicSessionPreference(handoff: Boolean, current: String?, chosen: String?,
    default: String, saved: String?): String? =
    if (handoff) current else chosen ?: default.takeIf { it.isNotBlank() } ?: saved

internal data class MusicDockClick(val attempt: Long, val engine: Long, val at: Long) {
    fun ageMs(currentAttempt: Long, currentEngine: Long, now: Long): Long? =
        (now - at).takeIf { attempt == currentAttempt && engine == currentEngine && it in 0L..10_000L }
}

class MusicNotificationListener : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = this
        lastDisconnectedSyncDiag = null
        if (observeMusic()) {
            MusicBridge.attach(this)
            if (shouldListen()) replayNavigation()
        }
        else pauseListening()
    }

    override fun onNotificationPosted(notification: android.service.notification.StatusBarNotification?) {
        if (connected !== this || !observeMusic()) return
        ensureAttached()
        notification?.let {
            DesktopWeather.notice(it, removed = false)
            if (!MusicBridge.onLyricNotification(this, it, removed = false))
                MusicBridge.onNotificationChanged(it.packageName)
            if (!shouldListen()) return
            if (it.packageName == WechatCalls.PACKAGE) refreshWechatCall()
            if (it.notification.category == android.app.Notification.CATEGORY_CALL ||
                runCatching { DialerCallNotification.isCallStyle(it.notification) }.getOrDefault(false) ||
                it.key == dialerCall.value?.popup?.id) refreshDialerCall()
            io.github.hypercar.navigation.AmapNavigation.posted(it)
            io.github.hypercar.navigation.GoogleNavigation.posted(this, it)
            io.github.hypercar.navigation.BaiduNavigation.posted(it)
        }
    }

    override fun onNotificationRemoved(notification: android.service.notification.StatusBarNotification?) {
        if (connected !== this || !observeMusic()) return
        ensureAttached()
        notification?.let {
            DesktopWeather.notice(it, removed = true)
            MusicBridge.onLyricNotification(this, it, removed = true)
            MusicBridge.onNotificationChanged(it.packageName)
            if (!shouldListen()) return
            if (it.packageName == WechatCalls.PACKAGE) {
                // Invalidate the displayed posting even if the replacement reused its key and timestamp.
                val old = WechatCalls.notice.value?.popup
                if (old?.id == it.key && old.notificationTime == it.postTime) WechatCalls.publish(null)
                refreshWechatCall()
            }
            if (it.key == dialerCall.value?.popup?.id) refreshDialerCall()
            io.github.hypercar.navigation.AmapNavigation.removed(it)
            io.github.hypercar.navigation.GoogleNavigation.removed(it)
            io.github.hypercar.navigation.BaiduNavigation.removed(it)
        }
    }

    private fun replayNavigation() {
        val baidu = io.github.hypercar.navigation.BaiduNavigation.display()
        runCatching { activeNotifications }.getOrNull()?.let { notices ->
            DesktopWeather.snapshot(notices)
            runCatching { io.github.hypercar.navigation.AmapNavigation.activeSnapshot(notices) }
            runCatching { io.github.hypercar.navigation.GoogleNavigation.activeSnapshot(this, notices) }
            if (baidu != null) runCatching { io.github.hypercar.navigation.BaiduNavigation.activeSnapshot(baidu, notices) }
        }
        refreshDialerCall()
        refreshWechatCall()
    }

    private fun readWechatCall() = runCatching {
        WechatCalls.select(this, activeNotifications.orEmpty())
    }.getOrNull()

    private fun refreshWechatCall() {
        val latest = readWechatCall()
        if (connected === this && shouldListen()) WechatCalls.publish(latest, this)
    }

    private fun readDialerCall() = runCatching {
        DialerCallNotification.select(this, activeNotifications.orEmpty())
    }.getOrNull()

    private fun refreshDialerCall() {
        val call = readDialerCall()
        if (connected !== this || !shouldListen()) return
        val previous = mutableDialerCall.value?.popup
        val next = call?.popup
        publishDialerCall(call)
        if (previous != next) {
            HyperCarRepo.log("CARUI-CALL: dialer=${next?.state?.name ?: "none"} " +
                "number=${next?.number != null} actions=${next?.actions.orEmpty().map { it.name }}")
        }
    }

    private fun ensureAttached() {
        if (!MusicBridge.isAttachedTo(this)) MusicBridge.attach(this)
    }

    override fun dump(fd: java.io.FileDescriptor, writer: java.io.PrintWriter, args: Array<out String>) {
        writer.println("listenerConnected=${connected === this} observing=${observeMusic()}")
        writer.println(MusicBridge.diagnostics())
    }

    override fun onDestroy() {
        disconnectNavigation()
        MusicBridge.listenerLost(this)
        super.onDestroy()
    }

    override fun onListenerDisconnected() {
        disconnectNavigation()
        MusicBridge.listenerLost(this)
        super.onListenerDisconnected()
    }

    private fun disconnectNavigation() {
        if (connected !== this) return
        connected = null
        DesktopWeather.clear()
        WechatCalls.publish(null)
        publishDialerCall(null)
        io.github.hypercar.navigation.AmapNavigation.listenerDisconnected()
        io.github.hypercar.navigation.GoogleNavigation.listenerDisconnected()
        io.github.hypercar.navigation.BaiduNavigation.clear()
    }

    companion object {
        private val main = Handler(Looper.getMainLooper())
        // Keep the system-granted listener separate from optional media work. requestUnbind
        // during an idle callback can race requestRebind and leave a bound but idle service.
        @Volatile private var connected: MusicNotificationListener? = null
        internal fun refreshBaiduNavigation() {
            val listener = connected ?: return
            val binding = io.github.hypercar.navigation.BaiduNavigation.display() ?: return
            main.post {
                if (connected !== listener || !shouldListen() ||
                    binding !== io.github.hypercar.navigation.BaiduNavigation.display()) return@post
                runCatching {
                    listener.activeNotifications?.let { io.github.hypercar.navigation.BaiduNavigation.activeSnapshot(binding, it) }
                }
            }
        }

        private var lastDisconnectedSyncDiag: String? = null
        private var lastDisconnectedSyncDiagAt = 0L
        private val mutableDialerCall = MutableStateFlow<DialerCallNotification?>(null)
        internal val dialerCall = mutableDialerCall.asStateFlow()
        @Volatile internal var callEpoch: Any = Any()
            private set

        private fun publishDialerCall(value: DialerCallNotification?) {
            if (mutableDialerCall.value != value) callEpoch = Any()
            mutableDialerCall.value = value
        }


        internal fun dispatchCall(popup: CarCallPopup, action: CarCallAction, current: () -> Boolean) {
            val listener = connected ?: return
            if (popup.wechat) {
                val expected = WechatCalls.notice.value?.takeIf { it.matches(popup) } ?: return
                fun selected() = connected === listener && shouldListen() && current() &&
                    WechatCalls.notice.value === expected && listener.readWechatCall() == expected.raw && current()
                main.post {
                    if (!selected()) return@post
                    if (popup.wechatWindowReady) WechatCalls.click(listener, popup, action, ::selected)
                    else expected.dispatchOnce {
                        val intent = expected.raw.intent(listener, action) ?: return@dispatchOnce false
                        intent.send()
                        true
                    }
                }
                return
            }
            val expected = dialerCall.value?.takeIf { it.popup == popup } ?: return
            main.post {
                if (connected !== listener || !shouldListen() || !current()) return@post
                val latest = listener.readDialerCall()
                if (latest != null && latest == expected && current()) runCatching { latest.intent(listener, action)?.send() }
            }
        }

        internal fun hasNavigationNotification(provider: MapProvider): Boolean? {
            val listener = connected ?: return null
            if (android.os.Build.VERSION.SDK_INT >= 33 &&
                listener.packageManager.checkPermission(android.Manifest.permission.POST_NOTIFICATIONS, provider.packageName) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED) return null
            val notifications = runCatching { listener.activeNotifications }.getOrNull() ?: return null
            if (connected !== listener) return null
            return notifications.any {
                it.packageName == provider.packageName && (it.isOngoing || it.notification.category == "navigation")
            }
        }

        private fun shouldListen() = HyperCarRepo.automaticConnectionAllowed ||
            HyperCarRepo.hasCurrentSession

        // Browser projection owns only the media subscription. Keep calls, navigation
        // and CarPlay audio ownership on their existing gate.
        private fun observeMusic() = observeMediaSessions(shouldListen(), CarUiCaster.browserMusicActive)

        private fun pauseListening() {
            WechatCalls.publish(null)
            publishDialerCall(null)
            MusicBridge.stopFallback()
            val listener = connected ?: return
            if (MusicBridge.isAttachedTo(listener)) {
                MusicBridge.detach("连接监听已暂停")
                HyperCarRepo.log("MUSIC: 无活动连接，暂停媒体订阅，保留系统通知绑定供下次恢复")
            }
        }

        /** Re-evaluate on delivery so rapid stop/start or switch changes cannot apply stale state. */
        fun sync(context: Context, forceLog: Boolean = false) {
            val app = context.applicationContext
            main.post {
                val component = ComponentName(app, MusicNotificationListener::class.java)
                // Migrate the local component-gating trial; use on-demand binding instead.
                runCatching {
                    if (app.packageManager.getComponentEnabledSetting(component) ==
                        android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED) {
                        app.packageManager.setComponentEnabledSetting(component,
                            android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                            android.content.pm.PackageManager.DONT_KILL_APP)
                    }
                }.onFailure { HyperCarRepo.log("MUSIC: 恢复监听组件失败 ${it.message}") }
                if (!observeMusic()) {
                    lastDisconnectedSyncDiag = null
                    pauseListening()
                } else if (connected != null) {
                    lastDisconnectedSyncDiag = null
                    connected?.ensureAttached()
                    if (shouldListen()) connected?.replayNavigation()
                } else {
                    val access = MusicBridge.hasAccess(app)
                    MusicBridge.syncFallback(app, access)
                    val now = SystemClock.elapsedRealtime()
                    if (access) {
                        val rebindResult = runCatching { requestRebind(component) }
                        rebindResult.onFailure {
                            HyperCarRepo.log("MUSIC: 恢复系统绑定失败（access=true）${it.message}")
                        }
                        if (rebindResult.isSuccess) {
                            val diag = "rebind-requested"
                            if (forceLog || lastDisconnectedSyncDiag != diag || now - lastDisconnectedSyncDiagAt >= 10_000L) {
                                lastDisconnectedSyncDiag = diag
                                lastDisconnectedSyncDiagAt = now
                                HyperCarRepo.log("MUSIC: 通知监听未连接，已请求系统重绑（access=true）")
                            }
                        }
                    } else {
                        val diag = "no-access"
                        if (forceLog || lastDisconnectedSyncDiag != diag || now - lastDisconnectedSyncDiagAt >= 10_000L) {
                            lastDisconnectedSyncDiag = diag
                            lastDisconnectedSyncDiagAt = now
                            HyperCarRepo.log("MUSIC: 通知监听未连接（access=false，未授予「通知使用权」；媒体状态与切歌将回退系统会话）")
                        }
                    }
                }
            }
        }
    }
}

object MusicBridge {

    private const val TAG = "HyperCar-Music"
    private val main = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow(NowPlaying())
    val state: StateFlow<NowPlaying> = _state
    internal fun ownsInstrumentLyrics(owner: Long) = owner == playbackEngine && instrumentLyrics
    private val instrumentLyrics get() = carConnected &&
        HyperCarRepo.instrumentMusicMode != io.github.hypercar.settings.InstrumentMusicMode.Standard
    private val readLyrics get() = CarUiCaster.running || instrumentLyrics
    private val lyrics = MusicLyrics()
    internal val lyric = lyrics.line
    private val qishui = QishuiLyrics(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main))
    private var qishuiViewer: Any? = null
    private var neteaseBrowser: MediaBrowser? = null

    // Connecting enables LYRICS_WHOLE on the existing session. Never select a
    // browser-provided player or subscribe to the user's library.
    internal fun watchNeteaseLyrics(session: Long): () -> Unit {
        val context = sessionContext?.applicationContext
        if (context == null || !musicDisplayConnected || !readLyrics || session != sessionGeneration ||
            controller?.packageName != NETEASE_PACKAGE) return {}
        closeNeteaseBrowser()
        val browser = runCatching {
            MediaBrowser(context, ComponentName(NETEASE_PACKAGE, "$NETEASE_PACKAGE.module.ucar.UCarService"),
                object : MediaBrowser.ConnectionCallback() {}, null)
        }.getOrNull() ?: return {}
        neteaseBrowser = browser
        runCatching { browser.connect() }.onFailure { closeNeteaseBrowser() }
        return { if (neteaseBrowser === browser) closeNeteaseBrowser() }
    }

    private fun closeNeteaseBrowser() {
        val browser = neteaseBrowser ?: return
        neteaseBrowser = null
        runCatching { browser.disconnect() }
    }

    internal fun watchQishuiLyrics(): () -> Unit {
        val owner = Any()
        qishuiViewer = owner
        refreshLyrics(_state.value)
        return {
            if (qishuiViewer === owner) {
                qishuiViewer = null
                qishui.clear()
                if (_state.value.packageName == QISHUI_PACKAGE) refreshLyrics(_state.value)
            }
        }
    }

    // An authorized MediaSession query only needs the component name. The
    // listener itself is still required for notification contents and actions.
    private var sessionContext: Context? = null
    private val service get() = sessionContext as? NotificationListenerService
    @Volatile private var lastDockClick: MusicDockClick? = null
    @Volatile private var controller: MediaController? = null
    // Main-thread snapshots. Rendering and the ticker never query a remote player.
    private data class SessionSnapshot(
        val controller: MediaController?,
        val metadata: MediaMetadata?,
        val playback: PlaybackState?,
        val ratingType: Int,
        val count: Int,
        val denied: Boolean = false,
        val queue: List<MediaPlaybackDiagnostics.QueueEntry>? = null,
        val stillPausing: Set<MediaSession.Token> = emptySet(),
    )
    private var metadata: MediaMetadata? = null
    private var playback: PlaybackState? = null
    private var queueIds: List<Long>? = null
    private var queueEvidence = MediaPlaybackDiagnostics.QueueEvidence()
    private var ratingType = Rating.RATING_NONE
    @Volatile private var sessionGeneration = 0L
    private val snapshotEpoch = MusicSnapshotEpoch()
    private val trackEpoch = MediaTrackEpoch()
    private var lastRefreshAt = 0L
    private var callback: PlayerCallback? = null
    private var callbackController: MediaController? = null
    private var callbackRegistered = false
    @Volatile internal var audioListenerSnapshot = "listener=false callback=false target=none state=null"
        private set

    private var observedSelectionRevision = -1L
    @Volatile private var playbackEdge = SamsungTrackKey.PlaybackEdge(null, Long.MIN_VALUE)
    @Volatile private var observedPlaying: ReceiverPauseTarget<MediaController, android.media.session.MediaSession.Token>? = null

    private fun recordAudioListener(event: String, force: Boolean = false) {
        val playing = controller?.takeIf { sessionContext != null && callbackRegistered && !permissionDenied &&
            playback?.state == PlaybackState.STATE_PLAYING }
        val revision = packageSwitchRevision.get()
        val previous = observedPlaying
        if (playing == null || revision != observedSelectionRevision) observedPlaying = null
        else if (previous?.player !== playing || previous.switchRevision != revision) {
            observedPlaying = ReceiverPauseTarget(playing, playing.sessionToken, sessionGeneration, revision)
        }
        if (previous !== observedPlaying || playbackEdge.state != playback?.state) {
            playbackEdge = SamsungTrackKey.PlaybackEdge(playback?.state, System.nanoTime())
        }
        val snapshot = "listener=${service != null} callback=$callbackRegistered target=${controller?.packageName ?: "none"} state=${playback?.state} denied=$permissionDenied generation=$sessionGeneration fallback=${sessionContext != null && service == null}"
        val changed = snapshot != audioListenerSnapshot
        audioListenerSnapshot = snapshot
        if (carConnected && (changed || force)) HyperCarRepo.log("AUDIO-PLAYER: $event $snapshot")
    }
    private val sessionQueries = musicQuery<SessionSnapshot>("music-session-query")
    private fun <T> musicQuery(name: String) = LatestMusicQuery<T>(
        name, { action -> main.post { action() }; Unit },
        { HyperCarRepo.log("MUSIC: $name 失败 ${it.javaClass.simpleName}: ${it.message}") },
    )
    private var sessionsListener: MediaSessionManager.OnActiveSessionsChangedListener? = null
    /** 上一次「选中」日志的 key，避免断连后 session 抖动导致刷屏（2026-10-31）。 */
    private var lastChoiceKey = ""
    /** 拉起音乐 App 用（Shizuku exec 挂起，需脱离音乐线程）。 */
    private val launchScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    private var permissionDenied = false
    private var resumePackage: String? = null
    @Volatile private var playbackEngine = 0L
    private val carConnected get() = playbackEngine != 0L
    private val musicDisplayConnected get() = carConnected || CarUiCaster.browserMusicActive
    private class ProjectionMediaDiagnostics(val attempt: Long, val engine: Long, val source: String) {
        val startedNanos = System.nanoTime()
        // The setting is immutable while connected. Keep preferences off the native HID reader.
        val videoKeys = if (source == "car_ui" && io.github.hypercar.settings.SettingsStore.shortVideoKeys)
            ShortVideoKeys.Queue() else null
        val musicEdges = CarMediaKeys.SkipEdges<Boolean>()
        val playback = MediaPlaybackDiagnostics()
        val admission = MediaPlaybackDiagnostics.ReportAdmission()
        var reported: ReportedPlayback? = null
    }
    private data class ReportedPlayback(val player: MediaPlaybackDiagnostics.Player, val state: PlaybackState)
    @Volatile private var projectionMediaDiagnostics: ProjectionMediaDiagnostics? = null
    private val progressTicker = object : Runnable {
        override fun run() {
            val projection = projectionMediaDiagnostics ?: return
            samplePlayerProgress(projection)
            main.postDelayed(this, 5_000)
        }
    }
    private var carAudioReady = false
    private var playbackPrefs: android.content.SharedPreferences? = null
    private var manualPauseRequested = false
    @Volatile private var browserScope: BrowserMusicScope<MediaSession.Token>? = null

    // Called on main while the exclusive browser lease is held. Invalidate the old
    // listener and all art/session requests before another projection can attach.
    internal fun beginBrowser(owner: Any) {
        check(browserScope == null)
        if (sessionContext != null) detach("切换至浏览器投屏")
        browserScope = BrowserMusicScope(owner, preferredPackage, manualPauseRequested)
    }

    internal fun endBrowser(owner: Any) {
        val scope = browserScope?.takeIf { it.owner === owner } ?: return
        detach("浏览器投屏已结束")
        preferredPackage = scope.savedPreference
        manualPauseRequested = scope.savedManualPause
        browserScope = null
    }

    /** 用户在音乐卡片里选定的 App。 */
    private val _preferredPlayer = MutableStateFlow<String?>(null)
    internal val preferredPlayer: StateFlow<String?> = _preferredPlayer
    private var preferredPackage: String?
        get() = _preferredPlayer.value
        set(value) { _preferredPlayer.value = value }
    private val packageSwitchRevision = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var browsingPlayer: String? = null
    @Volatile private var playerChangedNs = Long.MIN_VALUE
    private fun advanceSelection(): Long {
        browsingPlayer = null
        playerChangedNs = System.nanoTime()
        return packageSwitchRevision.incrementAndGet()
    }
    private val playbackCommand = java.util.concurrent.atomic.AtomicLong()
    private var autoPlayPending = false
    private data class PendingPlay(val media: ConnectMedia, val deadline: Long)
    private var pendingPlay: PendingPlay? = null
    @Volatile private var receiverAudioTake: (() -> Boolean)? = null

    /** A permanent receiver Take cancels pending connect autoplay, including a late audio-ready callback. */
    internal fun onReceiverAudioTake(context: Context, ticket: EngineCallbackGate.AudioTake, connected: () -> Boolean) {
        // Capture on receipt, before posting or querying Android. Never substitute a later session.
        val locked = observedPlaying
        val current = { ticket.isCurrent() && connected() }
        if (current()) playbackCommand.incrementAndGet()
        onMusicThread(wait = false) {
            if (!current()) return@onMusicThread
            receiverAudioTake = current
            autoPlayPending = false
            pendingPlay = null
            resumePackage = null
            context.getSharedPreferences("car_playback", Context.MODE_PRIVATE).edit().remove("resume_package").apply()
            if (locked == null || observedPlaying !== locked || locked.switchRevision != packageSwitchRevision.get()) {
                HyperCarRepo.log("AUDIO-PLAYER: receiverTake skipped; no confirmed playing session at Take")
                return@onMusicThread
            }
            val preferred = preferredPackage
            launchScope.launch {
                val result = runCatching {
                    val manager = context.getSystemService(MediaSessionManager::class.java)
                    val sessions = manager.getActiveSessions(ComponentName(context, MusicNotificationListener::class.java))
                    locked.activeIn(sessions) { it.sessionToken }?.isPlayingPhoneMusic(context, preferred) == true
                }
                withContext(kotlinx.coroutines.Dispatchers.Main) {
                    val outcome = when {
                        result.isFailure -> "sessions unavailable: ${result.exceptionOrNull()?.javaClass?.simpleName}"
                        result.getOrNull() != true -> "locked player inactive"
                        else -> runCatching {
                            val player = locked.player
                            if (!player.isPlayingPhoneMusic(context, preferred)) return@runCatching "target no longer playing"
                            val controls = player.transportControls
                            val sent = ticket.dispatch(valid = {
                                connected() && receiverAudioTake === current && observedPlaying === locked &&
                                    locked.matches(controller?.sessionToken, sessionGeneration, packageSwitchRevision.get())
                            }, pause = { controls.pause() })
                            if (sent) "pause dispatched target=${player.packageName}" else "stale Take or player"
                        }.getOrElse { "pause failed: ${it.javaClass.simpleName}" }
                    }
                    HyperCarRepo.log("AUDIO-PLAYER: receiverTake $outcome")
                }
            }
        }
    }

    /** Serialize MediaSession commands with metadata callbacks, before restoring the phone audio route. */
    private fun onMusicThread(wait: Boolean = true, action: () -> Unit) {
        if (Looper.myLooper() == main.looper) {
            action()
        } else {
            if (!wait) {
                main.post(action)
                return
            }
            val completed = java.util.concurrent.CountDownLatch(1)
            main.post { try { action() } finally { completed.countDown() } }
            if (!completed.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                HyperCarRepo.log("MUSIC: 等待连接播放状态处理超时")
            }
        }
    }

    internal fun noteMusicDockClick(action: String) {
        val projection = projectionMediaDiagnostics?.takeIf { it.source == "car_ui" } ?: return
        val click = MusicDockClick(projection.attempt, projection.engine, SystemClock.elapsedRealtime())
        lastDockClick = click
        HyperCarRepo.log("MUSIC-DOCK: click attempt=${click.attempt} engine=${click.engine} bootMs=${click.at} action=$action $audioListenerSnapshot")
    }

    internal fun logRecentMusicClick(attempt: Long, engine: Long, terminal: String) {
        val age = lastDockClick?.ageMs(attempt, engine, SystemClock.elapsedRealtime()) ?: return
        HyperCarRepo.log("MUSIC-DOCK: terminal=$terminal attempt=$attempt engine=$engine sinceClickMs=$age $audioListenerSnapshot")
    }

    fun onCarConnected(owner: Long, attempt: Long, source: String, stillCurrent: () -> Boolean) = onMusicThread {
        // The caller may have stopped waiting for the music thread and retired the engine.
        if (!stillCurrent()) return@onMusicThread
        val newSession = projectionMediaDiagnostics?.let { it.engine == owner && it.attempt == attempt && it.source == source } != true
        if (newSession) {
            stopDisplayObserver()
            stopFallback()
            lastDockClick = null
        }
        if (playbackEngine != owner) {
            stopMediaHold()
            if (carConnected) io.github.hypercar.iap2.Iap2NowPlayingSource.carLife.retire(playbackEngine)
            playbackEngine = owner
            controller?.let { player ->
                // A retained player token can span two car sessions. Seed the new listener
                // from the player without interpreting its initial state as a play action.
                playback = runCatching { player.playbackState }.getOrNull()
                snapshotEpoch.playbackChanged()
                // Keep the first skip after reconnect observable even if the
                // player only sends metadata when the next song starts.
                registerPlayerCallback(player, seed = runCatching { player.metadata }.getOrNull())
            }
        }
        if (_state.value.available && _state.value.title.isNotBlank()) {
            HyperCarRepo.noteInstrument(owner, io.github.hypercar.session.InstrumentEvent.SessionTitle)
        }
        if (instrumentLyrics) refreshLyrics(_state.value)
        recordAudioListener("connected", force = true)
        if (newSession) {
            projectionMediaDiagnostics = ProjectionMediaDiagnostics(attempt, owner, source).also {
                selectPlayerForDiagnostics(it)
            }
            main.removeCallbacks(progressTicker)
            main.post(progressTicker)
        }
        mediaDiagnosticCount = 0
        carAudioReady = false
        autoPlayPending = CarUiSettings.autoPlayOnConnect && receiverAudioTake?.invoke() != true
        pendingPlay = null
        val pending = pendingResume
        pendingResume = null
        pending?.run()
    }

    private fun selectedPlayerForDiagnostics(): MediaPlaybackDiagnostics.Player? {
        val music = _state.value
        if (sessionContext == null || permissionDenied || controller == null || !music.available ||
            music.mediaDetails.sessionRevision != sessionGeneration) return null
        return MediaPlaybackDiagnostics.Player(sessionGeneration, music.mediaDetails.trackRevision, music.playbackRun)
    }

    private fun selectPlayerForDiagnostics(diagnostics: ProjectionMediaDiagnostics? = projectionMediaDiagnostics) {
        val player = selectedPlayerForDiagnostics()
        val provenId = player?.let {
            queueEvidence.provenId(metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID), it.track,
                playback?.knownActiveQueueId())
        }
        if (diagnostics != null && diagnostics.admission.select(player, provenId, SystemClock.elapsedRealtime())) {
            diagnostics.reported = null
            diagnostics.playback.reset()
        }
    }

    private fun samplePlayerProgress(projection: ProjectionMediaDiagnostics) {
        val player = selectedPlayerForDiagnostics()
        val durationMs = _state.value.durationMs
        val reported = projection.reported?.takeIf { it.player == player }?.state
        val state = playback.takeIf { player != null }
        val bootMs = SystemClock.elapsedRealtime()
        // MediaController.getPlaybackState() may extrapolate the position and rewrite its timestamp in Android.
        // The callback forwards the player's state directly. Only that anchor can contribute to reportedDeltaMs.
        val progress = projection.playback.observe(bootMs, player, playingAnchor(reported), durationMs, playingAnchor(state))
        val rawPosition = reported?.position?.takeIf { it >= 0 }
        val anchorBootMs = reported?.lastPositionUpdateTime?.takeIf { it > 0 }
        val controllerSpeed = state?.playbackSpeed?.takeIf { it.isFinite() }
        HyperCarRepo.logMediaPlaybackDiagnostic(projection.attempt, projection.engine, projection.source,
            "bootMs=$bootMs listener=${service != null} callback=$callbackRegistered denied=$permissionDenied " +
                "session=${player?.session} track=${player?.track} playbackRun=${player?.run} " +
                "controllerState=${state?.state} controllerSpeed=$controllerSpeed reportedTrackProven=${reported != null} " +
                "reportedState=${reported?.state} rawPositionMs=$rawPosition " +
                "anchorBootMs=$anchorBootMs extrapolatedPositionMs=${progress.extrapolatedMs} " +
                "reportedDeltaMs=${progress.reportedDeltaMs} unattributedEstimateMs=${progress.unattributedEstimateMs} " +
                "durationMs=${durationMs.takeIf { it > 0 }}")
    }

    fun onCarAudioReady() = onMusicThread(wait = false) {
        // 诊断：把参与判断的几个开关都打出来，便于定位"自动播放没触发"（2026-10-31）
        HyperCarRepo.log("MUSIC: 音频就绪检查 carConnected=$carConnected pending=$autoPlayPending autoPlayCfg=${CarUiSettings.autoPlayOnConnect} defaultPkg=${CarUiSettings.defaultMusicPackage} resume=$resumePackage")
        if (carConnected) {
            carAudioReady = true
            if (autoPlayPending && CarUiSettings.autoPlayOnConnect) {
                val command = playbackCommand.get()
                val media = connectMedia(CarUiSettings.musicCardMode, CarUiSettings.musicCardProjectionPackage,
                    controller?.packageName, CarUiSettings.defaultMusicPackage, preferredPackage, resumePackage)
                pendingPlay = media?.let { PendingPlay(it, SystemClock.elapsedRealtime() + 15_000) }
                resumePackage = media?.pkg
                if (media == null || media.projection) {
                    // An existing projection starts itself. Only resume its own paused
                    // session after the host has confirmed the new viewport.
                    playbackPrefs?.edit()?.remove("resume_package")?.apply()
                } else {
                    val pkg = media.pkg
                    val ctx = service
                    if (ctx != null && controller?.packageName != pkg) {
                        selectPackage(ctx, pkg, launchOnPhone = false, automatic = true)
                    }
                    // **冷启动时把音乐 App 真的拉起来**（2026-10-31）：
                    // 之前只调 selectPackage()，它只是"选中偏好"，App 没在跑就没有 MediaSession，
                    // 于是 resumeAfterReconnect() 找不到会话、音乐卡片一直停在"连接你的音乐"。
                    // 这里主动启动默认音乐 App，再等它的会话出现（15s 超时）。
                    if (ctx != null && controller?.packageName != pkg) {
                        // 异步拉起（Shizuku exec 是挂起函数，不能占住音乐线程）
                        val request = MusicLaunchRequest(playbackEngine, packageSwitchRevision.get(), browserScope, command)
                        launchScope.launch {
                            val r = runCatching {
                                MusicApps.withLaunchLock(pkg) { launchMusicApp(ctx, pkg, request) }
                            }.getOrElse { if (it is CancellationException) throw it else "err" }
                            HyperCarRepo.log("MUSIC: 自动播放 → 拉起 $pkg（$r）")
                        }
                    }
                    HyperCarRepo.log("MUSIC: 音频就绪，准备自动播放 $pkg")
                }
            }
            autoPlayPending = false
            resumeAfterReconnect()
        }
    }

    /**
     * 启动指定音乐 App（2026-10-31）。
     *
     * 车机界面在虚拟屏上，App 本身多半处于后台，直接 startActivity 会被
     * Android 的后台启动限制拦掉；所以优先走 Shizuku 的 `am start`，
     * 失败再退回普通 startActivity（有前台可见性时仍可用）。
     */
    /**
     * 启动指定音乐 App（2026-10-31）。**优先把它放到一块不可见的虚显上**，
     * 和地图（D2）一样在后台跑，不再把音乐 App 拉到手机前台。
     *
     * 做法：用 ImageReader 造一个 1080×1920 的 Surface（只给虚显当输出，不读帧、不编码），
     * 交给 shell 建一块 PUBLIC 虚显，然后 `am start --display N`。
     * 虚显常驻复用，切 App 时只换 display 上的 Activity。
     */
    /**
     * **把音乐 App 拉到手机屏幕**（2026-10-31）。
     *
     * 自动播放时我们把它放在不可见虚显上（不抢前台），但用户想调整播放器/音效时必须能在手机上操作。
     * 由于 App 的 task 已经在虚拟屏上，单纯 `am start --display 0` 不一定能把 task 迁过去，
     * 所以这里做"强制重启到默认屏"：force-stop（清掉虚显上的实例）→ 普通 am start（落主屏）。
     * 下一次连接/自动播放会重新把它放回虚显。
     */
    fun openOnPhone(pkg: String) {
        if (pkg.isBlank()) return
        launchScope.launch {
            val ctx = service
            val intent = ctx?.packageManager?.getLaunchIntentForPackage(pkg)
            val comp = intent?.component
            if (io.github.hypercar.shizuku.ShizukuTools.isReady && comp != null) {
                val stopped = ShizukuTools.exec("am force-stop $pkg", 6_000)
                if (!stopped.ok) {
                    HyperCarRepo.log("MUSIC: 手机屏幕切换取消 $pkg stopExit=${stopped.code} unconfirmed=${stopped.unconfirmed}")
                    return@launch
                }
                val r = runCatching {
                    io.github.hypercar.shizuku.ShizukuTools.exec(
                        "am start -W -n ${comp.flattenToShortString()}", 8_000)
                }.getOrNull()
                HyperCarRepo.log("MUSIC: 拉到手机屏幕 $pkg（${if (r?.ok == true) "ok" else r?.err?.take(60)}）")
            } else {
                val i = intent
                if (i != null) {
                    runCatching {
                        checkNotNull(ctx).startActivity(i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                        HyperCarRepo.log("MUSIC: 拉到手机屏幕 $pkg（startActivity）")
                    }
                }
            }
        }
    }

    private suspend fun packageRunning(ctx: Context, pkg: String): Boolean {
        if (projectedSessions(ctx, pkg).orEmpty().any {
                runCatching { canPausePlayback(it.playbackState?.state) }.getOrDefault(false)
            }) return true
        if (!ShizukuTools.isReady) return false
        return runCatching {
            MediaTaskWindow.snapshot().orEmpty().any { it.visible && it.belongsTo(pkg) }
        }.getOrDefault(false)
    }

    private fun launchCurrent(request: MusicLaunchRequest, pkg: String) =
        request.matches(playbackEngine, packageSwitchRevision.get(), browserScope, playbackCommand.get(),
            receiverAudioTake?.invoke() == true) && !MediaCardProjection.ownsPlayer(pkg) &&
            (!request.automatic || CarUiSettings.autoPlayOnConnect && CarUiSettings.musicCardMode == MusicCardMode.INFO &&
                CarUiSettings.defaultMusicPackage.let { it.isBlank() || it == pkg })

    private suspend fun launchMusicApp(ctx: Context, pkg: String, request: MusicLaunchRequest): String {
        val grant = ShizukuTools.currentGrant
        fun current() = launchCurrent(request, pkg) && (grant == null || grant === ShizukuTools.currentGrant)
        suspend fun canRetry(result: ExecResult?) = canRetryMusicLaunch(result, ::current) { packageRunning(ctx, pkg) }
        if (!current()) return "cancelled"
        if (!MusicApps.canColdStart(pkg)) return "previous-launch-unconfirmed"
        if (packageRunning(ctx, pkg)) return "already-running"
        if (!current()) return "cancelled"
        val intent = runCatching { ctx.packageManager.getLaunchIntentForPackage(pkg) }.getOrNull()
            ?: return "no-launch-intent"
        val comp = intent.component
        if (comp != null && grant != null) {
            // ① 复用/新建一块不可见虚显（1080×1920：窗口越小播放器解码的封面越小、显得模糊）
            // Different players have separate launch locks but share the same idle display.
            val dId = idleCreation.withLock {
                if (!current()) return "cancelled"
                ensureIdleDisplay(ctx)
            }
            if (!current()) return "cancelled"
            if (dId > 0) {
                val reader = idleReader ?: return "cancelled"
                fun sameDisplay() = liveIdleDisplay(ctx) == dId && idleReader === reader && current()
                val r = musicStartResult(pkg) {
                    ShizukuTools.execLaunch(
                        "am start -W -n ${comp.flattenToShortString()} --display $dId", 8_000, ::sameDisplay)
                }.getOrNull()
                if (r != null && r.ok) return "display-$dId"
                if (!canRetry(r) || !sameDisplay()) return "display-start-unconfirmed"
                HyperCarRepo.log("MUSIC: 虚显 $dId 启动失败（${r?.err?.take(80)}），回退普通启动")
            }
            // ② 虚显不可用 → 退回普通 am start（会短暂跳到前台）
            val r = musicStartResult(pkg) {
                ShizukuTools.execLaunch(
                    "am start -W -n ${comp.flattenToShortString()}", 8_000, ::current)
            }.getOrNull()
            if (r != null && r.ok) return "am-start-ok(前台)"
            if (!canRetry(r)) return "start-unconfirmed"
        }
        if (!current()) return "cancelled"
        return runCatching {
            ctx.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            "activity-ok(前台)"
        }.getOrElse { "fail:${it.javaClass.simpleName}" }
    }

    @Volatile private var idleDisplayId = -1
    private const val IDLE_DISPLAY_NAME = "hypercar-music"

    internal fun liveIdleDisplay(ctx: Context): Int {
        val id = idleDisplayId
        if (id <= 0) return -1
        val display = ctx.getSystemService(android.hardware.display.DisplayManager::class.java)?.getDisplay(id)
        return if (display?.isValid == true && display.name == IDLE_DISPLAY_NAME) id else -1
    }
    private val idleCreation = Mutex()
    @Volatile private var idleReader: android.media.ImageReader? = null

    private const val MUSIC_DISPLAY_W = 1080
    private const val MUSIC_DISPLAY_H = 1920

    private suspend fun ensureIdleDisplay(ctx: Context): Int {
        val current = liveIdleDisplay(ctx)
        if (current > 0) return current
        idleDisplayId = -1
        idleReader?.close()
        idleReader = null
        val reader = runCatching {
            android.media.ImageReader.newInstance(MUSIC_DISPLAY_W, MUSIC_DISPLAY_H, android.graphics.PixelFormat.RGBA_8888, 2)
        }.getOrNull() ?: return -1
        val created = runCatching {
            io.github.hypercar.spike.SpikeShell.createDisplay(
                reader.surface, MUSIC_DISPLAY_W, MUSIC_DISPLAY_H, 160, 0, IDLE_DISPLAY_NAME)
        }.getOrNull().orEmpty()
        val id = Regex("id=(\\d+)").find(created)?.groupValues?.get(1)?.toIntOrNull() ?: -1
        if (id <= 0) {
            HyperCarRepo.log("MUSIC: 建音乐虚显失败：${created.take(120)}")
            runCatching { reader.close() }
            return -1
        }
        idleReader = reader       // 保持引用，避免 Surface 被回收
        idleDisplayId = id
        HyperCarRepo.log("MUSIC: 音乐虚显就绪 display=$id（${created.take(80)}）")
        return id
    }

    fun onCarDisconnected(owner: Long = playbackEngine) = onMusicThread {
        io.github.hypercar.iap2.Iap2NowPlayingSource.carLife.retire(owner)
        if (owner != playbackEngine) return@onMusicThread
        stopDisplayObserver()
        lastDockClick = null
        toggleEdges.reset()
        pendingResume = null
        main.removeCallbacks(lyricBoundary)
        closeNeteaseBrowser()
        qishui.clear()
        lyrics.clear()
        stopMediaHold()
        receiverAudioTake = null
        advanceSelection()
        if (!carConnected) return@onMusicThread
        playbackEngine = 0L
        projectionMediaDiagnostics = null
        main.removeCallbacks(progressTicker)
        carAudioReady = false
        autoPlayPending = false
        pendingPlay = null
        // 不要只信 controller：切 App 后它可能还指向旧的会话。断连时把所有
        // 正在播放的 MediaSession 都暂停，避免手机外放/后台继续响。
        val s = service
        val sessions = runCatching {
            s?.getSystemService(MediaSessionManager::class.java)?.getActiveSessions(
                ComponentName(s, MusicNotificationListener::class.java),
            )
        }.getOrNull().orEmpty()
        val playingStates = listOf(
            PlaybackState.STATE_PLAYING,
            PlaybackState.STATE_BUFFERING,
            PlaybackState.STATE_CONNECTING,
        )
        val playing = buildList {
            addAll(sessions.filter { it.playbackState?.state in playingStates })
            val c = controller
            if (c != null && c.playbackState?.state in playingStates && none { it.packageName == c.packageName }) {
                add(c)
            }
        }
        val target = playing.firstOrNull { it.packageName == controller?.packageName }
            ?: playing.firstOrNull()
        if (!manualPauseRequested && playing.isNotEmpty()) {
            resumePackage = target?.packageName
            playbackPrefs?.edit()?.putString("resume_package", resumePackage)?.apply()
            playing.forEach { session ->
                runCatching { session.transportControls.pause() }
                    .onFailure { HyperCarRepo.log("MUSIC: 断连暂停失败 ${it.message}") }
            }
            HyperCarRepo.log("MUSIC: 车机断开，已暂停 ${playing.joinToString { it.packageName }}")
        } else {
            resumePackage = null
            playbackPrefs?.edit()?.remove("resume_package")?.apply()
        }
        stopFallback()
    }

    private fun resumeAfterReconnect() {
        if (!carConnected || !carAudioReady || receiverAudioTake?.invoke() == true) return
        val pkg = resumePackage ?: return
        pendingPlay?.let { pending ->
            val selected = connectMedia(CarUiSettings.musicCardMode, CarUiSettings.musicCardProjectionPackage,
                controller?.packageName, CarUiSettings.defaultMusicPackage, preferredPackage, pkg)
            if (SystemClock.elapsedRealtime() > pending.deadline || !CarUiSettings.autoPlayOnConnect ||
                pending.media != selected || pending.media.pkg != pkg) {
                cancelAutoPlay()
                return
            }
        }
        if (CarUiSettings.autoPlayOnConnect && CarUiSettings.musicCardMode == MusicCardMode.PROJECTION) {
            val target = CarUiSettings.musicCardProjectionPackage.ifBlank { controller?.packageName.orEmpty() }
            if (target != pkg || !MediaCardProjection.automaticReady(pkg)) return
        }
        val s = service ?: return
        val sessions = runCatching {
            s.getSystemService(MediaSessionManager::class.java)?.getActiveSessions(
                ComponentName(s, MusicNotificationListener::class.java),
            )
        }.getOrNull().orEmpty()
        val target = sessions.firstOrNull { it.packageName == pkg } ?: return
        runCatching {
            if (needsConnectPlay(target.playbackState?.state)) target.transportControls.play()
        }.onSuccess {
            resumePackage = null
            pendingPlay = null
            playbackPrefs?.edit()?.remove("resume_package")?.apply()
            HyperCarRepo.log("MUSIC: 车机音频已就绪，恢复 $pkg")
        }.onFailure { HyperCarRepo.log("MUSIC: 恢复播放失败 ${it.message}") }
    }

    private fun registerPlayerCallback(player: MediaController, seed: MediaMetadata? = metadata) {
        unregisterPlayerCallback()
        val context = sessionContext ?: return
        snapshotEpoch.metadataChanged()
        val listener = PlayerCallback(playbackEngine, player.packageName, seed)
        callback = listener
        // Each registration gets its own Binder callback endpoint even when the token is reused.
        callbackRegistered = runCatching {
            MediaController(context, player.sessionToken).also {
                callbackController = it
                it.registerCallback(listener, main)
            }
        }.isSuccess
    }

    private fun unregisterPlayerCallback() {
        callback?.let { old -> runCatching { callbackController?.unregisterCallback(old) } }
        callback = null
        callbackController = null
        callbackRegistered = false
    }

    private class PlayerCallback(private val owner: Long, private val pkg: String, seed: MediaMetadata?) :
        MediaController.Callback() {
        // PlaybackAudioResume can synchronously report a player already playing during construction.
        private val playerGeneration = sessionGeneration
        private val tracks = PlayerTrackBoundary().also { it.observeMetadata(pkg, seed) }
        private val positions = PlayerPlaybackBoundary(playback?.lastPositionUpdateTime, playingAnchor(playback),
            SystemClock.elapsedRealtime())
        private val audioResume = PlaybackAudioResume(playback?.state,
            onPlaying = { HyperCarRepo.notifyMediaPlayback(owner, playing = true, stopped = false, player = playerGeneration) },
            onPause = { HyperCarRepo.notifyMediaPlayback(owner, playing = false, stopped = it, player = playerGeneration) },
        )
        fun observeTrack(value: MediaMetadata?) {
            if (callback !== this || owner != playbackEngine || playerGeneration != sessionGeneration) return
            if (tracks.observeMetadata(pkg, value)) {
                positions.trackChanged(SystemClock.elapsedRealtime())
                HyperCarRepo.notifyMediaBoundary(owner, trackChanged = true, player = playerGeneration, restart = false)
            }
        }
        override fun onMetadataChanged(value: MediaMetadata?) {
            if (callback !== this) return
            observeTrack(value)
            snapshotEpoch.metadataChanged()
            metadata = value
            publish()
        }
        override fun onPlaybackStateChanged(value: PlaybackState?) {
            if (callback !== this) return
            val receivedAtBootMs = SystemClock.elapsedRealtime()
            val accepted = positions.accept(value?.state, value?.lastPositionUpdateTime, receivedAtBootMs,
                playingAnchor(value)) { restart ->
                HyperCarRepo.notifyMediaBoundary(owner, trackChanged = false, player = playerGeneration, restart = restart)
            }
            if (!accepted) return
            val callbackQueueId = value?.knownActiveQueueId()
            queueEvidence.observeCallback(callbackQueueId)
            snapshotEpoch.playbackChanged()
            val resumed = audioResume.onState(value?.state)
            playback = value
            recordAudioListener("stateCallback resumeIntent=$resumed", force = resumed)
            if (resumed) requestPlaybackAudio("playerState", owner)
            if (value?.state == PlaybackState.STATE_PAUSED || value?.state == PlaybackState.STATE_STOPPED) {
                manualPauseRequested = false
            }
            publish()
            val diagnostics = projectionMediaDiagnostics ?: return
            val player = selectedPlayerForDiagnostics()
            if (value == null) diagnostics.reported = null
            else if (player != null && diagnostics.admission.accept(player, callbackQueueId,
                    value.lastPositionUpdateTime, receivedAtBootMs)) {
                diagnostics.reported = ReportedPlayback(player, value)
            }
        }
        override fun onSessionDestroyed() {
            if (callback !== this) return
            clearController()
            recordAudioListener("sessionDestroyed")
            publish()
            choose()
        }
        override fun onQueueChanged(queue: MutableList<MediaSession.QueueItem>?) {
            if (callback !== this) return
            snapshotEpoch.queueChanged()
            updateQueue(queue?.map(::musicQueueEntry))
            publish()
        }
    }

    private fun playingAnchor(state: PlaybackState?): MediaPlaybackPositionAnchor? =
        state?.takeIf { it.state == PlaybackState.STATE_PLAYING && it.position >= 0 &&
            it.lastPositionUpdateTime > 0 && it.playbackSpeed.isFinite() && it.playbackSpeed > 0f }
            ?.let { MediaPlaybackPositionAnchor(it.position, it.lastPositionUpdateTime, it.playbackSpeed) }

    private fun clearController() {
        stopDisplayObserver()
        closeNeteaseBrowser()
        qishui.clear()
        lyrics.clear()
        stopMediaHold()
        observedPlaying = null
        playerChangedNs = System.nanoTime()
        sessionGeneration++
        snapshotEpoch.sessionChanged()
        unregisterPlayerCallback()
        controller = null
        metadata = null
        playback = null
        queueIds = null
        queueEvidence = MediaPlaybackDiagnostics.QueueEvidence()
        ratingType = Rating.RATING_NONE
    }

    // Xiaomi can route music through 9240 while the preferred player stays paused.
    // This observer only supplies iAP2 metadata. Never bind it as the controller
    // for keys, auto-play, audio ownership, the self-drawn card or browser.
    private data class DisplaySnapshot(val player: MediaController, val queueId: Long?,
        val song: CarWithDisplayTracks.Song, val music: NowPlaying)

    private fun displaySong(pkg: String, md: MediaMetadata): CarWithDisplayTracks.Song? {
        val text = musicTrackText(md::getString)
        if (text.title.isBlank()) return null
        return CarWithDisplayTracks.Song(
            playbackMediaId(pkg, md.getString(MediaMetadata.METADATA_KEY_MEDIA_ID))?.takeIf { it.isNotBlank() },
            text, md.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty(),
            md.getLong(MediaMetadata.METADATA_KEY_DURATION).coerceAtLeast(0))
    }

    private val displayQueries by lazy { musicQuery<DisplaySnapshot?>("instrument-session-query") }
    private var displayTracks: Pair<MediaSession.Token, CarWithDisplayTracks>? = null
    private var displayController: MediaController? = null
    private var displayCallback: MediaController.Callback? = null
    private var displayEdge: CarLifeMedia.Playing? = null
    private val displayPoll = CarWithDisplayPoll()
    private var displayRevision = 0L
    private var lastDisplayReason = ""

    private fun displaySignal(): CarLifeMedia.Playing? {
        val projection = projectionMediaDiagnostics ?: return null
        if (projection.source != "carwith" || browserScope != null || !_state.value.paused ||
            permissionDenied || projection.engine != HyperCarRepo.projectionOwner.value ||
            !HyperCarRepo.xiaomiInstrumentMapSelected) return null
        return Iap2NowPlayingSource.carLife.playing(projection.engine)
    }

    private fun stopDisplayObserver(forgetTrack: Boolean = true) {
        if (forgetTrack) displayTracks = null else displayTracks?.second?.playback(false, null)
        val edge = displayEdge ?: return
        displayEdge = null
        displayQueries.invalidate()
        Iap2NowPlayingSource.carLife.setDisplayPlayer(edge, _state.value, null)
        displayCallback?.let { old -> runCatching { displayController?.unregisterCallback(old) } }
        displayController = null
        displayCallback = null
    }

    private fun refreshDisplayObserver(force: Boolean = false) {
        val edge = displaySignal()
        if (displayEdge !== edge) stopDisplayObserver(forgetTrack = false)
        if (edge == null) return
        val context = sessionContext ?: return
        val selected = controller?.sessionToken ?: return
        if (!displayPoll.begin(SystemClock.elapsedRealtime(), force || displayEdge !== edge,
                displayTracks?.second?.awaitingReturnRead == true)) return
        displayEdge = edge
        val track = Iap2NowPlayingSource.artworkKey(_state.value)
        val selection = packageSwitchRevision.get()
        val epoch = snapshotEpoch.capture()
        displayQueries.submit({
            val candidates = context.getSystemService(MediaSessionManager::class.java)
                ?.getActiveSessions(ComponentName(context, MusicNotificationListener::class.java)).orEmpty()
            val active = carWithDisplayPlayer(candidates, {
                it.playbackState?.state == PlaybackState.STATE_PLAYING
            }, {
                it.sessionToken != selected && it.isLocalMusic(context, null) &&
                    it.playbackInfo?.audioAttributes?.usage == AudioAttributes.USAGE_MEDIA
            }) ?: return@submit null
            val ps = active.playbackState?.takeIf { it.state == PlaybackState.STATE_PLAYING } ?: return@submit null
            val md = active.metadata ?: return@submit null
            val song = displaySong(active.packageName, md) ?: return@submit null
            val cover = listOf(MediaMetadata.METADATA_KEY_ALBUM_ART, MediaMetadata.METADATA_KEY_ART,
                MediaMetadata.METADATA_KEY_DISPLAY_ICON).firstNotNullOfOrNull { key ->
                md.getBitmap(key)?.takeUnless { it.isRecycled }
            }
            val item = song.id?.let {
                java.util.UUID.nameUUIDFromBytes("${active.packageName}\u0000$it".encodeToByteArray()).mostSignificantBits
            }
            DisplaySnapshot(active, ps.knownActiveQueueId(), song, NowPlaying(available = true, packageName = active.packageName,
                appLabel = playerLabel(context, active.packageName), title = song.text.title, artist = song.text.artist, albumArt = cover,
                album = song.album,
                playing = true, playbackStatus = 1, positionAnchor = playingAnchor(ps),
                positionMs = ps.position.coerceAtLeast(0),
                durationMs = song.durationMs,
                mediaDetails = MediaPlaybackDetails(itemId = item, speed = ps.playbackSpeed),
                displayOnlyOwner = edge.owner))
        }, { result ->
            val current = edge === displaySignal() && context === sessionContext &&
                snapshotEpoch.acceptsPlayback(epoch) && snapshotEpoch.acceptsMetadata(epoch) &&
                selected == controller?.sessionToken && selection == packageSwitchRevision.get() &&
                track == Iap2NowPlayingSource.artworkKey(_state.value)
            if (!displayPoll.accept(SystemClock.elapsedRealtime(), current)) return@submit
            if (result != null && result.player.sessionToken != displayController?.sessionToken) {
                stopDisplayObserver(forgetTrack = false)
                displayEdge = edge
                displayRevision++
                val player = result.player
                val tracks = displayTracks?.takeIf { it.first == player.sessionToken }?.second
                    ?: CarWithDisplayTracks().also { displayTracks = player.sessionToken to it }
                tracks.playback(true, result.queueId)
                tracks.accept(result.queueId, result.song, result.music.artworkGeneration)
                val observer = object : MediaController.Callback() {
                    private fun changed(clear: Boolean, queueChanged: Boolean = false) {
                        if (clear) Iap2NowPlayingSource.carLife.setDisplayPlayer(edge, _state.value, null, queueChanged)
                        refreshDisplayObserver(force = true)
                    }
                    override fun onMetadataChanged(metadata: MediaMetadata?) {
                        if (displayCallback !== this) return
                        val song = metadata?.let { runCatching { displaySong(player.packageName, it) }.getOrNull() }
                        changed(tracks.metadataChanged(song))
                    }
                    override fun onSessionDestroyed() {
                        if (displayCallback !== this) return
                        stopDisplayObserver()
                        refreshDisplayObserver(force = true)
                    }
                    override fun onPlaybackStateChanged(state: PlaybackState?) {
                        if (displayCallback !== this) return
                        val playing = state?.state == PlaybackState.STATE_PLAYING
                        val queue = state?.knownActiveQueueId()
                        val moved = playing && tracks.changedQueue(queue)
                        if (tracks.playback(playing, queue)) changed(clear = true, queueChanged = moved)
                    }
                }
                displayController = player
                displayCallback = observer
                if (runCatching { player.registerCallback(observer, main) }.isFailure) {
                    stopDisplayObserver()
                    return@submit
                }
                // A player can pause or switch tracks between discovery and subscription.
                // Only a second read fenced by this registration may reach the receiver.
                refreshDisplayObserver(force = true)
                return@submit
            }
            // Keep a paused observer subscribed for a prompt resume within this MEDIA edge.
            // No prior title or artwork can be returned while the session is ambiguous.
            val music = result?.let { sample ->
                val item = sample.music
                val tracks = displayTracks?.second ?: return@let null
                val accepted = tracks.accept(sample.queueId, sample.song, item.artworkGeneration)
                if (accepted == null) {
                    // A late, mismatched sample must not blank a verified return.
                    // Actual queue changes and pauses already clear it in the callback.
                    if (tracks.confirmedReturn) {
                        // Retry a lagging snapshot on the next existing ticker
                        // turn. Do not supersede a Binder query still in flight.
                        displayPoll.retry()
                        return@submit
                    }
                    return@let null
                }
                item.copy(albumArt = item.albumArt.takeIf { accepted.allowArtwork },
                    artworkGeneration = if (accepted.allowArtwork) item.artworkGeneration else 0,
                    displayWithoutQueue = accepted.withoutQueue,
                    mediaDetails = item.mediaDetails.copy(sessionRevision = -displayRevision, trackRevision = accepted.revision))
            }
            Iap2NowPlayingSource.carLife.setDisplayPlayer(edge, _state.value, music)
            val reason = "owner=${edge.owner} selected=paused candidate=${if (music == null) "none-or-ambiguous" else "unique-local"}"
            if (lastDisplayReason != reason) {
                lastDisplayReason = reason
                HyperCarRepo.log("IAP2-NOWPLAYING: CarWith $reason")
            }
        })
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (sessionContext == null) return
            if (controller != null) publish()
            refreshDisplayObserver()
            if ((CarUiCaster.running || service == null) && SystemClock.elapsedRealtime() - lastRefreshAt >= 5_000) choose()
            resumeAfterReconnect()
            main.postDelayed(this, 1_000)
        }
    }

    /** 当前是否有通知使用权（设置页/诊断页用它引导用户）。 */
    fun hasAccess(context: Context): Boolean = runCatching {
        NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
    }.getOrDefault(false)

    /** 跳系统「通知使用权」设置页（手机主屏，不是车机屏）。 */
    fun openAccessSettings(context: Context) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    fun selectPackage(context: Context, packageName: String, launchOnPhone: Boolean = true, automatic: Boolean = false) {
        if (packageName.isBlank()) return
        val owner = playbackEngine
        val browser = browserScope
        if (browser != null && Looper.myLooper() != main.looper) {
            main.post {
                if (browserScope === browser && playbackEngine == owner) selectPackage(context, packageName, launchOnPhone, automatic)
            }
            return
        }
        val switchRevision = advanceSelection()
        if (!automatic && (sessionContext != null && service == null ||
                supersedesMusicResume(packageName, resumePackage, autoPlayPending))) cancelAutoPlay()
        val previous = controller
        if (previous != null && previous.packageName != packageName) {
            val command = playbackCommand.get()
            val generation = sessionGeneration
            val previousState = runCatching { previous.playbackState?.state }.getOrNull() ?: playback?.state
            if (switchRevision != packageSwitchRevision.get() || playbackEngine != owner || browserScope !== browser) return
            if (controller === previous && generation == sessionGeneration && command == playbackCommand.get() &&
                pausePreviousPlayer(launchOnPhone, automatic, previousState)) {
                runCatching { previous.transportControls.pause() }.onSuccess {
                    HyperCarRepo.log("MUSIC: 已请求暂停上一个播放器 ${previous.packageName} state=$previousState")
                }
            }
        }
        if (!launchOnPhone && !automatic && browser == null) {
            // The projection owns its window, not necessarily the audio session.
            browsingPlayer = packageName
            main.post { if (packageSwitchRevision.get() == switchRevision && browserScope == null) choose() }
            return
        }
        preferredPackage = packageName
        if (browser != null) {
            browser.select(packageName, previous?.sessionToken, previous?.packageName)
            if (controller?.packageName != packageName) {
                sessionQueries.invalidate()
                clearController()
                publish()
            }
        } else {
            val prefs = playbackPrefs ?: context.getSharedPreferences("car_playback", Context.MODE_PRIVATE)
            prefs.edit().putString("preferred_package", packageName).apply()
        }
        val intent = if (launchOnPhone) context.packageManager.getLaunchIntentForPackage(packageName) else null
        if (intent != null) {
            val component = intent.component
            val request = MusicLaunchRequest(owner, switchRevision, browser)
            launchScope.launch {
                MusicApps.withLaunchLock(packageName) {
                    fun current() = launchCurrent(request, packageName)
                    if (!current() || !MusicApps.canColdStart(packageName)) return@withLaunchLock
                    if (packageRunning(context, packageName) || !current()) return@withLaunchLock
                    if (component != null && ShizukuTools.isReady) {
                        val cmd = "am start -W -n ${component.flattenToShortString()} --display 0"
                        val result = musicStartResult(packageName) { ShizukuTools.execLaunch(cmd, 4_000, ::current) }
                        if (current()) {
                            HyperCarRepo.log("MUSIC: launch app=$packageName via=shell code=${result.getOrNull()?.code} error=${result.exceptionOrNull()?.javaClass?.simpleName}")
                        }
                    } else runCatching {
                        val options = android.app.ActivityOptions.makeBasic().setLaunchDisplayId(0)
                        if (current()) context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), options.toBundle())
                    }.onFailure {
                        HyperCarRepo.log("MUSIC: 切换 $packageName 失败 ${it.message}")
                    }
                }
            }
        }
        HyperCarRepo.log("MUSIC: 切换音乐 App -> $packageName")
        main.post { if (packageSwitchRevision.get() == switchRevision && browserScope === browser) choose() }
    }

    /** 设置里改默认音乐 App：只改偏好，不立即播放。 */
    fun setDefaultPackage(packageName: String) {
        advanceSelection()
        preferredPackage = packageName.takeIf { it.isNotBlank() }
        browserScope?.savedPreference = preferredPackage
        playbackPrefs?.edit()?.putString("preferred_package", packageName)?.apply()
        main.post { choose() }
    }

    internal fun syncFallback(context: Context, access: Boolean) {
        if (!useMusicSessionFallback(projectionMediaDiagnostics?.source, access, service != null || browserScope != null)) {
            stopFallback()
        } else if (sessionContext == null) {
            bindSessions(context.applicationContext)
        }
    }

    internal fun listenerLost(listener: NotificationListenerService) {
        if (service !== listener) return
        if (useMusicSessionFallback(projectionMediaDiagnostics?.source, hasAccess(listener), browserScope != null)) {
            bindSessions(listener.applicationContext)
        } else detach()
    }

    internal fun stopFallback() {
        if (sessionContext != null && service == null) detach("媒体会话查询已结束")
    }

    fun attach(service: NotificationListenerService) = bindSessions(service)

    private fun bindSessions(context: Context) {
        if (sessionContext === context) return
        // A listener handoff replaces callbacks, not the user's current player
        // or a pending launch. A disconnect still invalidates both.
        val handoff = sessionContext != null && (service == null || context !is NotificationListenerService)
        if (sessionContext != null) detach(handoff = handoff)
        sessionContext = context
        playbackPrefs = context.getSharedPreferences("car_playback", Context.MODE_PRIVATE)
        val browser = browserScope
        if (browser == null && !handoff && pendingPlay == null) resumePackage = playbackPrefs?.getString("resume_package", null)
        preferredPackage = musicSessionPreference(handoff, preferredPackage, browser?.chosen,
            CarUiSettings.defaultMusicPackage, playbackPrefs?.getString("preferred_package", null))
        permissionDenied = false
        recordAudioListener("attached")
        val msm = context.getSystemService(MediaSessionManager::class.java)
        val component = ComponentName(context, MusicNotificationListener::class.java)
        if (sessionsListener == null && msm != null) {
            val listener = object : MediaSessionManager.OnActiveSessionsChangedListener {
                override fun onActiveSessionsChanged(list: List<MediaController>?) {
                    if (sessionsListener === this) {
                        choose(list)
                        refreshDisplayObserver(force = true)
                    }
                }
            }
            sessionsListener = listener
            runCatching {
                msm.addOnActiveSessionsChangedListener(listener, component, main)
            }.onFailure {
                HyperCarRepo.log("MUSIC: addOnActiveSessionsChangedListener 失败: ${it.message}")
            }
        }
        choose()
        main.removeCallbacks(ticker)
        main.post(ticker)
        HyperCarRepo.log(if (service == null) "MUSIC: 通知监听未连接，启用已授权的 MediaSession 查询"
            else "MUSIC: listener connected（access=${hasAccess(context)}）")
    }

    fun detach(reason: String = "通知使用权已断开", handoff: Boolean = false) {
        if (!handoff) advanceSelection()
        MusicArtwork.clear()
        main.removeCallbacks(ticker)
        sessionQueries.invalidate()
        clearController()
        val oldService = sessionContext
        sessionsListener?.let { listener ->
            runCatching { oldService?.getSystemService(MediaSessionManager::class.java)
                ?.removeOnActiveSessionsChangedListener(listener) }
        }
        sessionsListener = null
        sessionContext = null
        recordAudioListener("detached")
        publishNowPlaying(NowPlaying(reason = reason))
        HyperCarRepo.log("MUSIC: listener disconnected")
    }

    private fun choose(provided: List<MediaController>? = null) {
        val s = sessionContext ?: return
        val fallback = service == null
        lastRefreshAt = SystemClock.elapsedRealtime()
        val epoch = snapshotEpoch.capture()
        val selectionRevision = packageSwitchRevision.get()
        val browsing = browsingPlayer
        val preferred = preferredPackage
        val browser = browserScope
        val pending = browser?.pausing.orEmpty()
        val current = controller?.packageName
        val currentToken = controller?.sessionToken
        sessionQueries.submit({
            if (fallback && !hasAccess(s)) {
                return@submit SessionSnapshot(null, null, null, Rating.RATING_NONE, 0, denied = true)
            }
            val msm = s.getSystemService(MediaSessionManager::class.java)
            var denied = false
            val sessions = provided?.takeIf { browser == null } ?: runCatching {
                msm?.getActiveSessions(ComponentName(s, MusicNotificationListener::class.java))
            }.getOrElse {
                denied = it is SecurityException
                HyperCarRepo.log("MUSIC: getActiveSessions 失败: ${it.javaClass.simpleName}: ${it.message}")
                emptyList()
            }.orEmpty()
            val players = sessions.filter { player ->
                !ShortVideoApps.isSupported(player.packageName) && (!fallback || player.packageName == preferred ||
                    MusicApps.isKnownPlayer(player.packageName) || player.isLocalMusic(s, preferred))
            }
            fun titled(session: MediaController) =
                session.metadata?.let { musicTrackText(it::getString).title.isNotBlank() } == true
            val stillPausing = if (pending.isEmpty()) emptySet() else players.mapNotNull { player ->
                player.sessionToken.takeIf { it in pending && canPausePlayback(player.playbackState?.state) }
            }.toSet()
            val target = if (browser != null) {
                browserMusicPlayer(players, preferred.takeIf { stillPausing.isNotEmpty() }, current, preferred, { it.packageName },
                    { it.isPlayingPhoneMusic(s, preferred) }, ::titled)
            } else if (browsing != null) {
                val eligible = players.filter { it.sessionToken == currentToken ||
                    MusicApps.isKnownPlayer(it.packageName) || it.isLocalMusic(s, preferred) }
                val playing = eligible.filter { it.playbackState?.state == PlaybackState.STATE_PLAYING }
                projectedMusicTarget(eligible, browsing, current, { it.packageName },
                    { it in playing }, { it.sessionToken == currentToken })
                    ?: players.firstOrNull { it.packageName == preferred }
                    ?: eligible.firstOrNull(::titled)
            } else {
                players.firstOrNull { it.packageName == preferred }
                    ?: players.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING && it.metadata != null }
                    ?: players.firstOrNull(::titled)
                    ?: players.firstOrNull()
            }
            SessionSnapshot(target, target?.metadata, target?.playbackState,
                target?.ratingType ?: Rating.RATING_NONE, sessions.size, denied,
                runCatching { target?.queue?.map(::musicQueueEntry) }.getOrNull(), stillPausing)
        }, { snapshot ->
            if (sessionContext !== s || selectionRevision != packageSwitchRevision.get() ||
                browser !== browserScope) return@submit
            if (fallback && snapshot.denied) {
                detach("媒体会话访问被拒绝，请检查通知使用权")
                return@submit
            }
            if (!snapshot.denied) browser?.confirmed(snapshot.stillPausing)
            observedSelectionRevision = selectionRevision
            permissionDenied = snapshot.denied
            val target = snapshot.controller
            if (browser == null && browsing != null && browsing == browsingPlayer &&
                target?.packageName == browsing && snapshot.playback?.state == PlaybackState.STATE_PLAYING) {
                if (target.playbackState?.state != PlaybackState.STATE_PLAYING) return@submit
                browsingPlayer = null
                preferredPackage = browsing
                playbackPrefs?.edit()?.putString("preferred_package", browsing)?.apply()
            }
            // Framework creates fresh wrappers for the same token; don't replace callbacks
            // or overwrite newer callback values with a delayed discovery snapshot.
            if (target?.sessionToken != controller?.sessionToken) {
                clearController()
                controller = target
                metadata = snapshot.metadata
                playback = snapshot.playback
                updateQueue(snapshot.queue)
                ratingType = snapshot.ratingType
                if (target != null) registerPlayerCallback(target)
                val key = "${target?.packageName ?: "-"}|${snapshot.count}"
                if (CarUiCaster.running && key != lastChoiceKey) {
                    lastChoiceKey = key
                    HyperCarRepo.log("MUSIC: 选中 ${target?.packageName ?: "-"}（共 ${snapshot.count} 个会话）")
                }
            } else if (target != null) {
                // Notifications/refresh can repair a missing player callback, but a delayed
                // discovery snapshot must not replace newer metadata or playback callbacks.
                if (snapshotEpoch.acceptsMetadata(epoch)) {
                    callback?.observeTrack(snapshot.metadata)
                    metadata = snapshot.metadata
                }
                if (snapshotEpoch.acceptsPlayback(epoch)) playback = snapshot.playback
                if (snapshotEpoch.acceptsQueue(epoch)) updateQueue(snapshot.queue)
                ratingType = snapshot.ratingType
                if (!callbackRegistered) registerPlayerCallback(target)
            }
            recordAudioListener("sessionSnapshot")
            publish()
        })
    }

    internal fun onLyricNotification(listener: NotificationListenerService,
        sbn: android.service.notification.StatusBarNotification, removed: Boolean): Boolean {
        // NotificationListenerService delivers on the main thread, as do our session callbacks.
        if (service !== listener || !readLyrics) return false
        val player = controller ?: return false
        if (sbn.packageName != player.packageName) return false
        if (removed) {
            lyrics.remove(sbn.key, sbn.postTime)
            reportConceptLyrics(_state.value)
            return false
        }
        val notice = runCatching { LyricNotice.read(sbn) }.getOrNull() ?: return false
        // Avoid querying every session and invalidating a resolved cover once per lyric.
        val music = _state.value
        val handled = lyrics.post(music, player.sessionToken, notice, System.currentTimeMillis(),
            SystemClock.elapsedRealtime())
        reportConceptLyrics(music)
        return handled && music.albumArt != null
    }

    fun onNotificationChanged(packageName: String) {
        val scope = browserScope
        val revision = packageSwitchRevision.get()
        main.post {
            if (scope !== browserScope || revision != packageSwitchRevision.get()) return@post
            if (controller?.packageName == packageName || controller == null) {
                MusicArtwork.invalidate()
                choose()
            } else if (packageName == browsingPlayer ||
                CarUiCaster.browserMusicActive && MusicApps.isKnownPlayer(packageName)) {
                choose()
            }
        }
    }

    internal fun isAttachedTo(listener: NotificationListenerService): Boolean = service === listener

    internal fun diagnostics(): String = "musicAttached=${service != null} selected=${controller?.packageName} " +
        "metadata=${metadata != null} playback=${playback?.state} art=${_state.value.albumArt?.let { "${it.width}x${it.height}" }} " +
        "playing=${_state.value.playing} sessionGeneration=$sessionGeneration"

    private fun musicQueueEntry(item: MediaSession.QueueItem) =
        MediaPlaybackDiagnostics.QueueEntry(item.queueId, item.description.mediaId)

    private fun updateQueue(queue: List<MediaPlaybackDiagnostics.QueueEntry>?) {
        queueIds = queue?.map { it.queueId }
        queueEvidence.replace(queue)
    }

    private fun PlaybackState.knownActiveQueueId() =
        activeQueueItemId.takeUnless { it == MediaSession.QueueItem.UNKNOWN_ID.toLong() }

    private val lyricBoundary = object : Runnable {
        override fun run() {
            if (!readLyrics) return
            lyrics.advance(_state.value, SystemClock.elapsedRealtime())?.let { main.postDelayed(this, it) }
        }
    }

    private fun publishNowPlaying(value: NowPlaying) {
        val previous = _state.value
        val run = previous.playbackRun + if (previous.playing == value.playing) 0 else 1
        val next = value.copy(playbackRun = run, lyricRevision = previous.nextLyricRevision(value))
        if (carConnected && next.available && next.title.isNotBlank() &&
            (!previous.available || previous.title != next.title || previous.packageName != next.packageName)) {
            HyperCarRepo.noteInstrument(playbackEngine, io.github.hypercar.session.InstrumentEvent.SessionTitle)
        }
        // Publish the player and invalidate its old metadata atomically against 0x10035 receipt.
        val media = io.github.hypercar.iap2.Iap2NowPlayingSource.carLife
        synchronized(media) {
            if (previous.available && !next.available || previous.playbackStatus != 0 && next.playbackStatus == 0)
                media.clearFallback()
            else media.playerChanged(next)
            _state.value = next
        }
        refreshLyrics(next)
        selectPlayerForDiagnostics()
    }

    private fun reportConceptLyrics(music: NowPlaying) {
        if (music.packageName != KUGOU_LITE_PACKAGE || !instrumentLyrics) return
        lyrics.conceptSource(SystemClock.elapsedRealtime())?.let { source ->
            HyperCarRepo.log("MUSIC: kugou_lite instrument_lyrics=$source")
        }
    }

    private fun refreshLyrics(next: NowPlaying) {
        // A whole track can be delivered just once, even while paused.
        val readSession = if (next.retainSessionLyrics) musicDisplayConnected else next.playing
        if (instrumentLyrics && next.packageName == NETEASE_PACKAGE && neteaseBrowser == null) {
            watchNeteaseLyrics(sessionGeneration)
        }
        val lrc = if (readLyrics && readSession && LyricNotice.supports(next.packageName)) {
            metadata?.let { md -> runCatching { sessionLrc(md::getString) }.getOrNull() }
        } else null
        val context = sessionContext?.applicationContext
        val timeline = if ((qishuiViewer != null || instrumentLyrics) && next.packageName == QISHUI_PACKAGE &&
            musicDisplayConnected && readLyrics && context != null) {
            val song = QishuiTrack.from(next, metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID))
            qishui.select(song, next.playing, { QishuiShare.load(context, it) }) {
                refreshLyrics(_state.value)
            }
        } else {
            qishui.clear()
            null
        }
        main.removeCallbacks(lyricBoundary)
        lyrics.update(next, System.currentTimeMillis(), SystemClock.elapsedRealtime(), lrc, timeline,
            playback?.knownActiveQueueId())
        reportConceptLyrics(next)
        lyricBoundary.run()
    }

    private fun publish() {
        val c = controller
        if (c == null) {
            MusicArtwork.clear()
            publishNowPlaying(NowPlaying(
                reason = when {
                    permissionDenied -> "请在系统设置里授予「通知使用权」"
                    else -> "未在播放（打开 QQ音乐 / 汽水音乐 任意播放一首）"
                },
            ))
            return
        }
        val md = metadata
        val ps = playback
        val pkg = c.packageName
        val ctx = sessionContext
        val label = playerLabel(ctx, pkg)
        val track = musicTrackText { md?.getString(it) }
        val rating = md?.getRating(MediaMetadata.METADATA_KEY_USER_RATING)?.takeIf { it.isRated }
        val actions = ps?.actions ?: 0L
        val itemId = playbackMediaId(pkg, md?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID))?.takeIf { it.isNotBlank() }?.let {
            java.util.UUID.nameUUIDFromBytes("$pkg\u0000$it".encodeToByteArray()).mostSignificantBits
        }
        fun trackValue(key: String) = md?.getLong(key)?.takeIf { it in 1..65535 }?.toInt()
        val rated = when (rating?.ratingStyle) {
            Rating.RATING_HEART -> rating.hasHeart()
            Rating.RATING_THUMB_UP_DOWN -> rating.isThumbUp
            else -> null
        }
        val likeAction = favoriteAction(ps, rated)
        val liked = rated ?: likeAction?.name?.toString()?.let(FavoriteActionLabels::liked)
        val activeQueueId = ps?.knownActiveQueueId()
        val durationMs = md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        val currentTrackRevision = trackEpoch.update(listOf(pkg, itemId, track.title, track.artist,
            md?.getString(MediaMetadata.METADATA_KEY_ALBUM), activeQueueId,
            durationMs.takeIf { retainsSessionLyrics(pkg) }))
        val art = MusicArtwork.resolve(ctx, pkg, md, track, c.sessionToken, sessionGeneration,
            currentTrackRevision) { publish() }
        val nowMs = SystemClock.elapsedRealtime()
        val positionAnchor = ps?.takeIf { it.state == PlaybackState.STATE_PLAYING && it.position >= 0 &&
            it.lastPositionUpdateTime > 0 && it.playbackSpeed.isFinite() }?.let {
            MediaPlaybackPositionAnchor(it.position, it.lastPositionUpdateTime, it.playbackSpeed)
        }
        publishNowPlaying(NowPlaying(
            available = true,
            packageName = pkg,
            appLabel = label,
            title = track.title,
            artist = track.artist,

            album = md?.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty(),
            playbackStatus = when (ps?.state) {
                PlaybackState.STATE_PLAYING, PlaybackState.STATE_FAST_FORWARDING, PlaybackState.STATE_REWINDING -> 1
                PlaybackState.STATE_PAUSED, PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING -> 2
                else -> 0
            },
            albumArt = art,
            artworkPending = art == null && MusicArtwork.isResolving,
            playing = ps?.state == PlaybackState.STATE_PLAYING,
            paused = ps?.state == PlaybackState.STATE_PAUSED,
            positionMs = positionAnchor?.positionAt(nowMs, durationMs)
                ?: (ps?.position ?: 0L).coerceIn(0L, if (durationMs > 0) durationMs else Long.MAX_VALUE),
            durationMs = durationMs,
            positionAnchor = positionAnchor,
            liked = liked ?: false,
            mediaDetails = MediaPlaybackDetails(itemId = itemId,
                trackNumber = trackValue(MediaMetadata.METADATA_KEY_TRACK_NUMBER),
                trackCount = trackValue(MediaMetadata.METADATA_KEY_NUM_TRACKS),
                discNumber = trackValue(MediaMetadata.METADATA_KEY_DISC_NUMBER),
                genre = md?.getString(MediaMetadata.METADATA_KEY_GENRE).orEmpty(),
                composer = md?.getString(MediaMetadata.METADATA_KEY_COMPOSER).orEmpty(),
                liked = liked, speed = ps?.playbackSpeed, queueCount = queueIds?.size,
                canSeek = ps?.actions?.let { it and PlaybackState.ACTION_SEEK_TO != 0L } == true,
                sessionRevision = sessionGeneration, trackRevision = currentTrackRevision,
                queueIndex = activeQueueId?.let { queueIds?.indexOf(it) }?.takeIf { it >= 0 }),
            canLike = likeAction != null || (actions and PlaybackState.ACTION_SET_RATING != 0L &&
                ratingType in listOf(Rating.RATING_HEART, Rating.RATING_THUMB_UP_DOWN)),
        ))
    }

    private fun cancelAutoPlay(): Long {
        val command = playbackCommand.incrementAndGet()
        pendingResume = null
        autoPlayPending = false
        pendingPlay = null
        // Browser controls must not erase the saved CarPlay resume request.
        if (browserScope != null) return command
        // Explicit user playback controls supersede the saved automatic-resume request.
        resumePackage = null
        playbackPrefs?.edit()?.remove("resume_package")?.apply()
        return command
    }

    fun pauseForShortVideo() {
        val owner = CarReceiverUi.state.value.session
        val engine = playbackEngine
        val revision = packageSwitchRevision.get()
        val generation = sessionGeneration
        val selected = controller
        val edge = playbackEdge
        val command = playbackCommand.get()
        onMusicThread {
            fun current() = CarUiCaster.running && CarReceiverUi.state.value.session == owner &&
                playbackEngine == engine && browserScope == null && packageSwitchRevision.get() == revision &&
                sessionGeneration == generation && controller === selected && playbackEdge === edge
            if (!current() || playbackCommand.get() != command ||
                selected != null && observedSelectionRevision != revision) return@onMusicThread
            val pauseCommand = cancelAutoPlay()
            if (selected != null) {
                pauseForShortVideo(selected) { current() && playbackCommand.get() == pauseCommand }
            }
        }
    }

    private fun pauseForShortVideo(selected: MediaController, current: () -> Boolean) {
        val s = service
        val sessions = runCatching {
            s?.getSystemService(MediaSessionManager::class.java)?.getActiveSessions(
                ComponentName(s, MusicNotificationListener::class.java),
            )
        }.getOrNull()
        if (!current()) return
        val players = shortVideoPauseTargets(sessions, selected, MediaController::getSessionToken) { player ->
            val state = player.playbackState?.state ?: playback?.state.takeIf {
                player.sessionToken == selected.sessionToken
            }
            canPausePlayback(state) && player.isLocalMusic(s, preferredPackage)
        }
        for (player in players) {
            if (!current()) return
            runCatching { player.transportControls.pause() }
                .onSuccess { HyperCarRepo.log("MUSIC: 打开短视频，已请求暂停 ${player.packageName}") }
                .onFailure {
                    HyperCarRepo.log("MUSIC: 打开短视频时暂停失败 ${it.javaClass.simpleName}")
                }
        }
    }

    internal fun projectedSessions(context: Context, packageName: String): List<MediaController>? = runCatching {
        context.getSystemService(MediaSessionManager::class.java)
            ?.getActiveSessions(ComponentName(context, MusicNotificationListener::class.java))
            ?.filter { it.packageName == packageName }
            ?.distinctBy { it.sessionToken }
    }.getOrNull()

    internal fun projectedTokens(context: Context, packageName: String): List<MediaSession.Token>? =
        projectedSessions(context, packageName)?.map { it.sessionToken }

    internal fun pauseProjectedPlayback(context: Context, packageName: String, taskId: Int?,
                                        playback: ProjectedPlayback<MediaSession.Token>, current: () -> Boolean) {
        if (!current()) return
        val player = projectedSessions(context, packageName)?.singleOrNull() ?: return
        val token = playback.pauseToken(taskId, listOf(player.sessionToken)) ?: return
        runCatching {
            if (player.sessionToken == token && canPausePlayback(player.playbackState?.state) && current()) {
                player.transportControls.pause()
                HyperCarRepo.log("MUSIC: paused projected session package=$packageName task=$taskId")
            }
        }
    }

    private fun ownsCard(owner: MusicCardOwner): Boolean =
        CarUiCaster.running && owner.matches(CarReceiverUi.state.value.session, sessionGeneration) &&
            observedSelectionRevision == packageSwitchRevision.get()

    private fun skipNotice(code: Int, player: MediaController?, key: CarMediaKeys.Receipt = keyReceipt()) =
        trackSkipNotice(code, key, { if (controller === player) keyReceipt() else null }) { owner, at ->
            HyperCarRepo.notifyTrackSkip(owner, at)
        }

    internal fun cardKey(owner: MusicCardOwner, code: Int) = onMusicThread(wait = false) {
        if (!ownsCard(owner)) return@onMusicThread
        val target = controller ?: return@onMusicThread
        when (code) {
            KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                val pause = code == KeyEvent.KEYCODE_MEDIA_PAUSE
                // The displayed action may already have been fulfilled by a phone or HID key.
                if (pause != (playback?.state == PlaybackState.STATE_PLAYING)) return@onMusicThread
                cancelAutoPlay()
                manualPauseRequested = pause
                if (!pause) requestPlaybackAudio("playPause")
            }
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                if (_state.value.packageName == APPLE_MUSIC_PACKAGE) {
                    appleCardSeeks.advance()
                    stopMediaHold()
                }
            }
            else -> return@onMusicThread
        }
        runCatching {
            if (target !== controller || !ownsCard(owner)) return@runCatching
            val sent = skipNotice(code, target)
            if (target.sendCardKey(code, sent) || target !== controller || !ownsCard(owner)) return@runCatching
            val controls = target.transportControls
            when (code) {
                KeyEvent.KEYCODE_MEDIA_PLAY -> controls.play()
                KeyEvent.KEYCODE_MEDIA_PAUSE -> controls.pause()
                KeyEvent.KEYCODE_MEDIA_NEXT -> controls.skipToNext()
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> controls.skipToPrevious()
                else -> Unit
            }
            sent?.invoke()
        }.onFailure {
            HyperCarRepo.log("MUSIC: card key=$code failed=${it.javaClass.simpleName}")
        }
    }

    private fun requestPlaybackAudio(source: String, owner: Long = playbackEngine) {
        if (!carConnected) {
            HyperCarRepo.log("AUDIO-PLAYER: claim source=$source skipped=disconnected $audioListenerSnapshot")
            return
        }
        runCatching { HyperCarRepo.requestPlaybackAudio(owner) }
            .onSuccess { HyperCarRepo.log("AUDIO-PLAYER: claim source=$source queued=$it $audioListenerSnapshot") }
            .onFailure { HyperCarRepo.log("AUDIO-PLAYER: claim source=$source failed=${it.javaClass.simpleName} $audioListenerSnapshot") }
    }

    /** Only the player actually paused by this turn may be resumed. */
    internal fun pauseForVoice(): (() -> Unit)? {
        val target = observedPlaying ?: return null
        val receipt = keyReceipt()
        if (!receipt.matches(target.generation, target.switchRevision) || receiverAudioTake?.invoke() == true) return null
        val resume = VoiceMusicResume(receipt, cancelAutoPlay())
        if (observedPlaying !== target || !resume.matches(keyReceipt(), playbackCommand.get())) return null
        target.player.transportControls.pause()
        return {
            if (resume.matches(keyReceipt(), playbackCommand.get()) &&
                (receipt.engine == 0L || HyperCarRepo.requestPlaybackAudio(receipt.engine, automaticResume = true)) &&
                resume.matches(keyReceipt(), playbackCommand.get())) {
                manualPauseRequested = false
                target.player.transportControls.play()
            }
        }
    }

    fun play() {
        cancelAutoPlay()
        val c = controller ?: return
        manualPauseRequested = false
        requestPlaybackAudio("voicePlay")
        c.transportControls.play()
    }

    fun pause() {
        cancelAutoPlay()
        val c = controller ?: return
        manualPauseRequested = true
        c.transportControls.pause()
    }

    fun next() = voiceSkip(KeyEvent.KEYCODE_MEDIA_NEXT)
    fun previous() = voiceSkip(KeyEvent.KEYCODE_MEDIA_PREVIOUS)

    private fun voiceSkip(code: Int) {
        appleCardSeeks.advance()
        val key = keyReceipt()
        val player = controller ?: return
        val controls = player.transportControls
        if (player !== controller || key.engine != playbackEngine ||
            !key.matches(sessionGeneration, packageSwitchRevision.get())) return
        val sent = skipNotice(code, player, key)
        if (code == KeyEvent.KEYCODE_MEDIA_NEXT) controls.skipToNext() else controls.skipToPrevious()
        sent?.invoke()
    }

    fun playFromSearch(query: String): Boolean {
        cancelAutoPlay()
        val c = controller ?: return false
        manualPauseRequested = false
        requestPlaybackAudio("voiceSearch")
        return runCatching {
            c.transportControls.playFromSearch(query, null)
            true
        }.getOrDefault(false)
    }

    private var pendingResume: Runnable? = null
    private val toggleEdges = CarMediaKeys.ToggleEdges()

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val samsungTrackWorker by lazy { kotlinx.coroutines.Dispatchers.IO.limitedParallelism(1) }
    private val samsungTrackSequence = java.util.concurrent.atomic.AtomicLong()

    // Capture the selection before queueing. Both routes consume the same
    // single-use reservation in the original CarLife channel round.
    internal fun prepareSamsungTrack(context: Context, attempt: Long, owner: Long, usage: Int,
                                     receivedNs: Long, ticket: Long, registration: java.util.function.BooleanSupplier?,
                                     current: () -> Boolean): Runnable? {
        val action = SamsungTrackKey.action(usage)
        if (action == 0L) return null
        val session = projectionMediaDiagnostics
        val edge = playbackEdge
        val locked = observedPlaying
        val generation = sessionGeneration
        val revision = packageSwitchRevision.get()
        val tag = "MEDIA-KEY: samsung attempt=$attempt engine=$owner usage=0x${usage.toString(16)}"
        fun samePlayer() = session != null && session.source == "system_carlife" && session.attempt == attempt &&
            session.engine == owner && playbackEngine == owner && session === projectionMediaDiagnostics &&
            generation == sessionGeneration && revision == packageSwitchRevision.get()
        // The writer checks the original registration outside gateway locks.
        // Never query Android media services on that path.
        fun selected() = samePlayer() && observedPlaying === locked && session != null &&
            (locked == null || locked.generation == generation && locked.switchRevision == revision) &&
            receivedNs >= maxOf(session.startedNanos, playerChangedNs, locked?.playingSinceNs ?: Long.MIN_VALUE) &&
            edge.accepts(playbackEdge, receivedNs, System.nanoTime())
        fun stillSelected() = registration?.asBoolean != false && selected()
        fun valid() = current() && stillSelected()
        fun consume(native: Boolean) = valid() && RustCoreBridge.nativeFinishSamsungTrack(attempt, ticket,
            if (native) java.util.function.BooleanSupplier { locked == null && stillSelected() } else null)
        return Runnable {
            launchScope.launch(samsungTrackWorker) {
                val id = samsungTrackSequence.incrementAndGet()
                val target = "$tag keyId=$id player=${locked?.player?.packageName ?: "none"} generation=$generation"
                val result = runCatching {
                    if (!valid()) return@runCatching "stale"
                    val sessions = context.getSystemService(MediaSessionManager::class.java)
                        .getActiveSessions(ComponentName(context, MusicNotificationListener::class.java))
                    val states = sessions.map { it.playbackState?.state }
                    if (locked == null) {
                        if (!SamsungTrackKey.idleFallback(states, maxOf(edge.sinceNs, playerChangedNs), receivedNs) ||
                            context.getSystemService(android.media.AudioManager::class.java).isMusicActive)
                            return@runCatching "drop=player-transition"
                        return@runCatching if (consume(true)) "native=queued" else "native=retired"
                    }
                    val player = locked.player
                    if (states.any { it == PlaybackState.STATE_BUFFERING || it == PlaybackState.STATE_CONNECTING ||
                            it == PlaybackState.STATE_SKIPPING_TO_NEXT || it == PlaybackState.STATE_SKIPPING_TO_PREVIOUS ||
                            it == PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM }) return@runCatching "drop=player-transition"
                    val playing = sessions.filterIndexed { index, _ -> states[index] == PlaybackState.STATE_PLAYING }
                    val supported = player.playbackState?.actions ?: 0L
                    val reject = SamsungTrackKey.reject(locked.token, playing.map { it.sessionToken },
                        player.isPlayingPhoneMusic(context, preferredPackage), action, supported)
                    if (reject != null) return@runCatching "drop=$reject active=${playing.size} actions=$supported"
                    val controls = player.transportControls
                    val before = _state.value.mediaDetails
                    if (!consume(false) || !valid()) return@runCatching "stale"
                    val dispatchedNs = System.nanoTime()
                    if (usage == 0xb5) controls.skipToNext() else controls.skipToPrevious()
                    if (samePlayer() && current()) HyperCarRepo.notifyTrackSkip(owner, dispatchedNs)
                    // Observation only. A missing metadata update must never retry a skip.
                    launch observe@{
                        kotlinx.coroutines.delay(1200)
                        if (samsungTrackSequence.get() != id || !samePlayer() || !current()) return@observe
                        val after = _state.value.mediaDetails
                        if (before.sessionRevision == locked.generation && after.sessionRevision == locked.generation) {
                            HyperCarRepo.log("$target trackChanged=${before.trackRevision != after.trackRevision}")
                        }
                    }
                    "dispatched actions=$supported execution=unconfirmed"
                }.getOrElse { "failure=${it.javaClass.simpleName}" }
                HyperCarRepo.log("$target $result")
            }
        }
    }

    internal fun iap2Receipt(usage: Int, context: Context, receivedNanos: Long): CarMediaKeys.Receipt? {
        if (usage != 0xB5 && usage != 0xB6) return keyReceipt(usage, context)
        val session = projectionMediaDiagnostics ?: return null
        if (session.engine != playbackEngine) return null
        fun targetSince() = maxOf(session.startedNanos, playerChangedNs,
            if (session.videoKeys != null) ShortVideoKeys.panelChangedNs else Long.MIN_VALUE)
        val time = CarMediaKeys.trackTimeMs(receivedNanos, targetSince(),
            System.nanoTime(), SystemClock.elapsedRealtime()) ?: return null
        return keyReceipt(usage, context, time).takeIf {
            projectionMediaDiagnostics === session && receivedNanos >= targetSince()
        }
    }

    internal fun keyReceipt(usage: Int = 0, context: Context? = null,
                            timeMs: Long = SystemClock.elapsedRealtime()): CarMediaKeys.Receipt {
        val receipt = CarMediaKeys.Receipt(sessionGeneration, packageSwitchRevision.get(),
            timeMs, playbackEngine)
        if (context == null || usage != 0xB5 && usage != 0xB6) return receipt
        val session = projectionMediaDiagnostics ?: return receipt
        val panel = ShortVideoKeys.target(usage, session.source, session.videoKeys != null) ?: return receipt
        val request = ShortVideoKeys.Request(launchScope, session.videoKeys ?: return receipt, context, panel, usage == 0xB5,
            session.attempt, receipt.timeMs) {
            receipt.engine == playbackEngine && session === projectionMediaDiagnostics &&
                receipt.matches(sessionGeneration, packageSwitchRevision.get())
        }
        return receipt.copy(video = request)
    }
    private var mediaDiagnosticCount = 0
    private var mediaDiagnosticId = 0L
    private val mediaHold = CarMediaKeyHold()
    private var mediaHoldCalls: kotlinx.coroutines.Job? = null
    private val mediaHoldRepeat = object : Runnable {
        override fun run() {
            if (mediaHold.repeat()) main.postDelayed(this, 250L) else stopMediaHold()
        }
    }

    private fun stopMediaHold() {
        main.removeCallbacks(mediaHoldRepeat)
        mediaHoldCalls?.cancel()
        mediaHoldCalls = null
        mediaHold.stop()
    }

    private fun observeMediaHoldCalls(context: Context) {
        if (mediaHoldCalls != null) return
        // A hold must observe calls even when no self-drawn call overlay is collecting.
        val job = launchScope.launch(kotlinx.coroutines.Dispatchers.Main.immediate,
            start = kotlinx.coroutines.CoroutineStart.LAZY) {
            CarCallPopup.updates(context.applicationContext).collect { popup ->
                if (popup != null) stopMediaHold()
            }
        }
        mediaHoldCalls = job
        job.start()
    }

    // A CarWith display-only track (or a cleared display between tracks) must
    // never authorize a seek on the user's unrelated paused controller.
    private fun controlsTrack(track: io.github.hypercar.iap2.Iap2NowPlayingTrack) =
        !HyperCarRepo.xiaomiInstrumentMapSelected || !_state.value.paused ||
            track == Iap2NowPlayingSource.artworkKey(_state.value)

    internal fun onCarMediaKey(context: Context, usage: Int, source: String = "airplay",
                               receipt: CarMediaKeys.Receipt = keyReceipt(usage, context), current: () -> Boolean = { true }) {
        val receivedTrack = io.github.hypercar.iap2.Iap2NowPlayingSource.liveTrack()
        val receivedCallEpoch = CarCallPopup.epoch()
        val receivedAt = receipt.timeMs
        onMusicThread(wait = false) {
            if (!current()) return@onMusicThread
            val playbackKey = CarMediaKeys.playbackKey(usage)
            if (playbackKey && (!receipt.acceptsOwner(playbackEngine) ||
                    !receipt.matches(sessionGeneration, packageSwitchRevision.get()))) {
                HyperCarRepo.log("MEDIA-KEY: drop source=$source reason=player-changed")
                return@onMusicThread
            }
            if (CarMediaKeys.keyCode(usage) != 0) {
                if (!CarMediaKeys.isToggle(usage)) toggleEdges.reset()
                // A mirrored iAP2 toggle before RECORD cannot replace an eligible AirPlay resume.
                if (!CarMediaKeys.isToggle(usage) || carConnected || source == "airplay") pendingResume = null
            }
            if (usage == 0x100b3 || usage == 0x100b4) {
                mediaHold.release(usage and 0xffff, source)
                if (!mediaHold.active) stopMediaHold()
                return@onMusicThread
            }
            if (usage == 0xb3 || usage == 0xb4) {
                if (!controlsTrack(receivedTrack)) return@onMusicThread
                if (!carConnected || SystemClock.elapsedRealtime() - receivedAt !in 0 until 1_000 ||
                    receivedTrack != io.github.hypercar.iap2.Iap2NowPlayingSource.liveTrack() ||
                    receivedCallEpoch != CarCallPopup.epoch()) return@onMusicThread
                val phoneState = CarCellularCall.readPhoneState(context)
                if (phoneState == android.telephony.TelephonyManager.CALL_STATE_RINGING ||
                    phoneState == android.telephony.TelephonyManager.CALL_STATE_OFFHOOK) return@onMusicThread
                val player = controller
                val generation = sessionGeneration
                appleCardSeeks.advance()
                val downTime = SystemClock.uptimeMillis()
                val code = CarMediaKeys.keyCode(usage)
                val scanAction = if (usage == 0xb3) PlaybackState.ACTION_FAST_FORWARD else PlaybackState.ACTION_REWIND
                val seekFallback = player != null && playback?.actions?.let {
                    it and scanAction == 0L && it and PlaybackState.ACTION_SEEK_TO != 0L
                } == true
                var seekPosition = _state.value.positionMs
                fun scanEvent(action: Int, repeat: Int = 0) = android.view.KeyEvent(
                    downTime, SystemClock.uptimeMillis(), action, code, repeat)
                val scanRoute = CarMediaScanRoute(
                    sessionDown = { repeat -> player?.dispatchMediaButtonEvent(
                        scanEvent(android.view.KeyEvent.ACTION_DOWN, repeat)) == true },
                    sessionUp = { player?.dispatchMediaButtonEvent(scanEvent(android.view.KeyEvent.ACTION_UP)); Unit },
                    systemDown = { repeat ->
                        val audio = context.getSystemService(android.media.AudioManager::class.java)
                            ?: error("AudioManager unavailable")
                        audio.dispatchMediaKeyEvent(scanEvent(android.view.KeyEvent.ACTION_DOWN, repeat))
                    },
                    systemUp = {
                        context.getSystemService(android.media.AudioManager::class.java)
                            ?.dispatchMediaKeyEvent(scanEvent(android.view.KeyEvent.ACTION_UP))
                        Unit
                    },
                )
                mediaHold.start(usage, source, {
                    carConnected && current() && controller === player && sessionGeneration == generation &&
                        io.github.hypercar.iap2.Iap2NowPlayingSource.liveTrack() == receivedTrack &&
                        receivedCallEpoch == CarCallPopup.epoch() && CarCallPopup.current(context) == null
                }, down = { repeat ->
                    if (seekFallback) {
                        val duration = _state.value.durationMs.takeIf { it > 0 } ?: Long.MAX_VALUE
                        seekPosition = CarMediaKeys.scanPosition(seekPosition, duration, usage)
                        checkNotNull(player).transportControls.seekTo(seekPosition)
                    } else {
                        scanRoute.down(repeat)
                    }
                }, up = {
                    if (!seekFallback) scanRoute.up()
                })
                main.removeCallbacks(mediaHoldRepeat)
                if (mediaHold.active) {
                    main.postDelayed(mediaHoldRepeat, 250L)
                    observeMediaHoldCalls(context)
                } else stopMediaHold()
                return@onMusicThread
            }
            if (CarMediaKeys.keyCode(usage) != 0) stopMediaHold()
            val diagnosticId = ++mediaDiagnosticId
            val trace = mediaDiagnosticCount++ < 120
            if (trace) HyperCarRepo.log("MEDIA-KEY: rx=$diagnosticId source=$source queueMs=${SystemClock.elapsedRealtime() - receivedAt} usage=0x${usage.toString(16)} connected=$carConnected audioReady=$carAudioReady listener=${service != null} denied=$permissionDenied target=${controller?.packageName ?: "none"} state=${playback?.state} actions=${playback?.actions}")
            // The HID reader can beat RECORD's main-thread connection callback.
            // Retain only a resume for this exact paused player and AirPlay engine.
            if (receipt.engine == 0L && source == "airplay" && playbackKey && usage != 0xB1) {
                val player = controller
                fun matchesSelection() = CarMediaKeys.resumeTargetMatches(
                    player?.packageName, CarUiSettings.defaultMusicPackage, preferredPackage, resumePackage)
                if (!matchesSelection() || !CarMediaKeys.canDeferResume(usage, playback?.state, SystemClock.elapsedRealtime() - receivedAt)) {
                    if (trace) HyperCarRepo.log("MEDIA-KEY: drop=$diagnosticId reason=no-paused-player")
                    return@onMusicThread
                }
                val resume = Runnable {
                    val age = SystemClock.elapsedRealtime() - receivedAt
                    if (carConnected && current() && player === controller && matchesSelection() &&
                        receipt.matches(sessionGeneration, packageSwitchRevision.get()) &&
                        receivedCallEpoch == CarCallPopup.epoch() &&
                        receivedTrack == io.github.hypercar.iap2.Iap2NowPlayingSource.liveTrack() &&
                        CarMediaKeys.canDeferResume(usage, playback?.state, age)) {
                        dispatchConnectedKey(context, usage, source, diagnosticId, trace, receipt, deferred = true)
                    } else if (trace) HyperCarRepo.log("MEDIA-KEY: drop=$diagnosticId reason=resume-obsolete ageMs=$age")
                }
                // RECORD may have completed while this key was in either queue.
                if (carConnected) {
                    resume.run()
                    return@onMusicThread
                }
                pendingResume = resume
                if (trace) HyperCarRepo.log("MEDIA-KEY: defer=$diagnosticId reason=await-control-ready")
                main.postDelayed({
                    if (pendingResume === resume) {
                        pendingResume = null
                        if (trace) HyperCarRepo.log("MEDIA-KEY: drop=$diagnosticId reason=resume-expired")
                    }
                }, 1_000)
                return@onMusicThread
            }
            if (!carConnected || CarMediaKeys.keyCode(usage) == 0) {
                if (trace) HyperCarRepo.log("MEDIA-KEY: drop=$diagnosticId reason=${if (!carConnected) "not-connected" else "unsupported-usage"}")
                return@onMusicThread
            }
            if (usage == 0xB5 || usage == 0xB6) {
                val session = projectionMediaDiagnostics
                val request = receipt.video
                // Gateway skips belong exclusively to the native hard-key writer.
                if (session == null || session.engine != playbackEngine ||
                    io.github.hypercar.session.CarLifeSourcePolicy.nativeTrackKey(session.source, usage)) return@onMusicThread
                if (request != null || session.source == "car_ui") {
                    if (session.source != "car_ui" || receipt.engine != playbackEngine ||
                        !receipt.matches(sessionGeneration, packageSwitchRevision.get()) ||
                        SystemClock.elapsedRealtime() - receivedAt !in 0 until 1000) return@onMusicThread
                    if (request != null) {
                        if (session.videoKeys != null && request.grant != null) request.route(launchScope, receipt, source, current)
                        return@onMusicThread
                    }
                    // A panel appeared after a normal music key was received.
                    if ((session.videoKeys != null && ShortVideoKeys.panel != null) ||
                        session.musicEdges.duplicate(usage, receipt, source, false)) return@onMusicThread
                }
            }
            dispatchConnectedKey(context, usage, source, diagnosticId, trace, receipt)
        }
    }

    private fun dispatchConnectedKey(context: Context, usage: Int, source: String, diagnosticId: Long,
                                     trace: Boolean, receipt: CarMediaKeys.Receipt, deferred: Boolean = false) {
        runCatching {
            val target = controller
            val beforeMetadata = metadata
            val snapshot = if (CarMediaKeys.isToggle(usage) || usage == CarMediaKeys.PAUSE_NO_TOGGLE || deferred)
                runCatching { target?.playbackState }.getOrNull() else playback
            val beforeState = snapshot?.state
            if (deferred && beforeState != PlaybackState.STATE_PAUSED) {
                if (trace) HyperCarRepo.log("MEDIA-KEY: drop=$diagnosticId reason=resume-state-changed state=$beforeState")
                return
            }
            if (CarMediaKeys.isToggle(usage) && toggleEdges.duplicate(playbackEngine, receipt, source)) {
                if (trace) HyperCarRepo.log("MEDIA-KEY: drop=$diagnosticId source=$source reason=mirrored-toggle")
                return
            }
            cancelAutoPlay()
            val resolved = CarMediaKeys.resolve(usage, beforeState, snapshot?.actions ?: 0L, hasSession = target != null)
            if (resolved == 0xB5 || resolved == 0xB6) appleCardSeeks.advance()
            if (CarMediaKeys.requestsPlayback(resolved, beforeState)) requestPlaybackAudio("hid-0x${usage.toString(16)}")
            val generation = sessionGeneration
            val now = SystemClock.uptimeMillis()
            fun event(code: Int, action: Int) = android.view.KeyEvent(now, now, action, code, 0)
            fun systemKey(code: Int) {
                val audio = context.getSystemService(android.media.AudioManager::class.java) ?: error("AudioManager unavailable")
                audio.dispatchMediaKeyEvent(event(code, android.view.KeyEvent.ACTION_DOWN))
                audio.dispatchMediaKeyEvent(event(code, android.view.KeyEvent.ACTION_UP))
            }
            val route = if (resolved == 0xB5 || resolved == 0xB6) {
                val sent = skipNotice(CarMediaKeys.keyCode(resolved), target, receipt)
                dispatchTrackSkip(resolved, { code, action ->
                    target?.dispatchMediaButtonEvent(event(code, action)) ?: false
                }, ::systemKey, sent)
            } else CarMediaKeys.dispatch(resolved, session = { code ->
                if (target == null) false else if (resolved != usage && (resolved == 0xB0 || resolved == 0xB1)) {
                    val pause = resolved == 0xB1
                    if (pause) target.transportControls.pause() else target.transportControls.play()
                    manualPauseRequested = pause
                    true
                } else {
                    val down = target.dispatchMediaButtonEvent(event(code, android.view.KeyEvent.ACTION_DOWN))
                    val up = runCatching { target.dispatchMediaButtonEvent(event(code, android.view.KeyEvent.ACTION_UP)) }
                        .getOrDefault(false)
                    if (trace) HyperCarRepo.log("MEDIA-KEY: dispatch=$diagnosticId downAccepted=$down upAccepted=$up")
                    down || up
                }
            }, system = ::systemKey, selectedOnly = deferred || ((CarMediaKeys.isToggle(usage) || resolved != usage) && target != null))
            val owner = playbackEngine
            if (trace) main.postDelayed({
                if (carConnected && playbackEngine == owner && mediaDiagnosticId == diagnosticId) {
                    HyperCarRepo.log("MEDIA-KEY: observe=$diagnosticId after=1000ms sameSession=${sessionGeneration == generation && controller === target} metadataChanged=${metadata !== beforeMetadata} stateBefore=$beforeState stateNow=${playback?.state}; cached callbacks only, not execution confirmation")
                }
            }, 1000)
            HyperCarRepo.log("MEDIA-KEY: id=$diagnosticId source=$source usage=0x${usage.toString(16)} resolved=0x${resolved.toString(16)} before=$beforeState key=${CarMediaKeys.keyCode(resolved)} route=$route target=${target?.packageName ?: "system"}（派发不代表播放器已执行）")
        }.onFailure { HyperCarRepo.log("MEDIA-KEY: 派发失败 usage=0x${usage.toString(16)}: ${it.message}") }
    }

    private val appleCardSeeks = AppleCardSeeks()
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val appleSeekWorker by lazy { kotlinx.coroutines.Dispatchers.IO.limitedParallelism(1) }

    internal fun seekFromLyrics(owner: MusicCardOwner, track: Long, fraction: Float) = onMusicThread(wait = false) {
        if (!musicDisplayConnected || !ownsCard(owner)) return@onMusicThread
        val session = owner.session
        val position = _state.value.lyricSeekPosition(session, track, fraction) ?: return@onMusicThread
        val target = controller ?: return@onMusicThread
        if (_state.value.packageName != APPLE_MUSIC_PACKAGE) {
            runCatching { target.transportControls.seekTo(position) }
            return@onMusicThread
        }
        val song = metadata ?: return@onMusicThread
        val id = runCatching { song.getString(MediaMetadata.METADATA_KEY_MEDIA_ID) }
            .getOrElse { return@onMusicThread }
        val text = if (id.isNullOrBlank()) MusicTrackText(_state.value.title, _state.value.artist) else null
        val receipt = keyReceipt()
        val ticket = appleCardSeeks.advance()
        stopMediaHold()
        fun current(): Boolean {
            val ui = CarReceiverUi.state.value
            val now = _state.value
            return musicDisplayConnected && CarUiCaster.running && owner.matches(ui.session, sessionGeneration) &&
                !ui.limits.musicLists && playbackEngine == receipt.engine &&
                packageSwitchRevision.get() == receipt.selection && now.packageName == APPLE_MUSIC_PACKAGE &&
                now.lyricSeekPosition(session, track, fraction) == position &&
                SystemClock.elapsedRealtime() - receipt.timeMs in 0L..1500L
        }
        launchScope.launch(appleSeekWorker) {
            runCatching {
                appleCardSeeks.dispatch(ticket, ::current, shell = { admit ->
                    if (id.isNullOrBlank()) null else SpikeShell.seekAppleMusic(target.sessionToken, id, position, admit)
                }, direct = { admit ->
                    val live = target.metadata
                    if (live != null && live.getString(MediaMetadata.METADATA_KEY_MEDIA_ID) == id &&
                        (text == null || text.title.isNotBlank() && musicTrackText(live::getString) == text) &&
                        position in 0L..live.getLong(MediaMetadata.METADATA_KEY_DURATION) && admit()) {
                        target.transportControls.seekTo(position)
                    }
                })
            }.onFailure { HyperCarRepo.log("MEDIA-SEEK: Apple Music failed=${it.javaClass.simpleName}") }
        }
    }

    internal fun seekFromCar(positionMs: Long, track: io.github.hypercar.iap2.Iap2NowPlayingTrack, current: () -> Boolean) =
        onMusicThread(wait = false) {
            if (!controlsTrack(track)) return@onMusicThread
            if (!carConnected || !current() || io.github.hypercar.iap2.Iap2NowPlayingSource.liveTrack() != track ||
                playback?.actions?.let { it and PlaybackState.ACTION_SEEK_TO != 0L } != true) return@onMusicThread
            val target = controller ?: return@onMusicThread
            appleCardSeeks.advance()
            stopMediaHold()
            val duration = _state.value.durationMs.takeIf { it > 0 } ?: Long.MAX_VALUE
            runCatching { target.transportControls.seekTo(positionMs.coerceIn(0L, duration)) }
                .onFailure { HyperCarRepo.log("MEDIA-SEEK: failed ${it.javaClass.simpleName}") }
        }

    private fun favoriteAction(ps: PlaybackState?, rated: Boolean?): PlaybackState.CustomAction? =
        FavoriteActionLabels.select(ps?.customActions.orEmpty(), rated) { it.name.toString() }

    internal fun toggleFavorite(owner: MusicCardOwner, track: Long) = onMusicThread(wait = false) {
        if (!ownsCard(owner) || _state.value.mediaDetails.trackRevision != track) return@onMusicThread
        val c = controller ?: return@onMusicThread
        if (!_state.value.canLike) return@onMusicThread
        runCatching {
            val liked = _state.value.liked
            val canRate = ((playback?.actions ?: 0L) and PlaybackState.ACTION_SET_RATING) != 0L
            when {
                canRate && ratingType == Rating.RATING_HEART -> c.transportControls.setRating(Rating.newHeartRating(!liked))
                canRate && ratingType == Rating.RATING_THUMB_UP_DOWN -> c.transportControls.setRating(Rating.newThumbRating(!liked))
                else -> favoriteAction(playback, liked)?.let { c.transportControls.sendCustomAction(it.action, it.extras) }
            }
        }.onFailure { HyperCarRepo.log("MUSIC: 喜欢操作失败 ${it.message}") }
    }

    fun refresh() = choose()
}
