package io.github.hypercar.carui

import android.app.Notification
import android.media.session.MediaSession
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.Normalizer

internal const val NETEASE_PACKAGE = "com.netease.cloudmusic"
internal const val KUGOU_PACKAGE = "com.kugou.android"
internal const val KUGOU_LITE_PACKAGE = "com.kugou.android.lite"
internal fun retainsSessionLyrics(pkg: String?) =
    pkg == NETEASE_PACKAGE || pkg == KUGOU_PACKAGE || pkg == KUGOU_LITE_PACKAGE

internal val NowPlaying.retainSessionLyrics: Boolean
    get() = retainsSessionLyrics(packageName)

internal fun NowPlaying.lyricSeekPosition(session: Long, track: Long, fraction: Float): Long? {
    if (!available || !mediaDetails.canSeek || durationMs <= 0 || !fraction.isFinite() ||
        mediaDetails.sessionRevision != session || mediaDetails.trackRevision != track) return null
    return (fraction.coerceIn(0f, 1f).toDouble() * durationMs).toLong()
}

private fun String.conceptText() = trim().removePrefix("\uFEFF").trimStart()

// Some players publish a null key as well. Only read known timed-lyric fields.
private const val WHOLE_LYRICS = "ucar.media.metadata.LYRICS_WHOLE"
private val lyricKeys = listOf("android.media.metadata.LYRIC", WHOLE_LYRICS,
    "android.media.metadata.LYRICS", "android.media.metadata.LRC")
private val timeTag = Regex("""\[\d{1,3}:[0-5]\d(?:\.\d{1,3})?]""")
internal fun sessionLrc(field: (String) -> String?): String? {
    for (key in lyricKeys) {
        val text = field(key) ?: continue
        if (text.length in 1..65_536 && timeTag.containsMatchIn(text)) return text
    }
    return null
}

/** Local card only. Do not mix lyric ticks into the media metadata sent to the receiver. */
internal fun NowPlaying.nextLyricRevision(next: NowPlaying): Long {
    val moved = positionAnchor != null && next.positionAnchor != null &&
        positionAnchor.hasDiscontinuity(next.positionAnchor)
    return if (playing != next.playing || packageName != next.packageName ||
        mediaDetails.sessionRevision != next.mediaDetails.sessionRevision ||
        mediaDetails.trackRevision != next.mediaDetails.trackRevision || moved ||
        next.positionMs < positionMs - 1500 || next.positionMs > positionMs + 5000) lyricRevision + 1
    else lyricRevision
}

internal data class MusicLyric(
    val session: Long, val track: Long, val text: String, val revision: Long,
    val lines: List<String> = listOf("", "", text, "", ""),
    val atMs: Long? = null,
    val nextMs: Long? = null,
    val interlude: Boolean = false,
    val player: String? = null,
) {
    fun follows(previous: MusicLyric): Boolean =
        player == previous.player && session == previous.session && track == previous.track && revision == previous.revision &&
            atMs != null && atMs == previous.nextMs && !interlude

    fun forPlayer(music: NowPlaying): String? = text.takeIf {
        music.playing && (player == null || player == music.packageName) && revision == music.lyricRevision &&
            session == music.mediaDetails.sessionRevision && track == music.mediaDetails.trackRevision
    }
}

internal data class LyricNotice(
    val player: String, val token: Any?, val key: String, val posted: Long,
    val title: String, val explicit: String?, val ticker: String?, val body: String?,
    val dedicatedTicker: Boolean = false, val whole: String? = null,
) {
    companion object {
        private val players = setOf("com.tencent.qqmusic", NETEASE_PACKAGE, KUGOU_PACKAGE, KUGOU_LITE_PACKAGE, "cn.kuwo.player")
        private val fields = setOf("currentlyric", "lyric", "lyrics", "lrc", "syncedlyrics",
            "synced_lyrics", "unsyncedlyrics", "unsynced_lyrics")
        fun supports(pkg: String) = pkg in players
        fun lyricKey(key: String) = key.substringAfterLast('.').substringAfterLast(':').lowercase() in fields

        // Accept the whole-track field if Concept includes it in a notification. Never
        // promote plain text in that field to an unverified live lyric.
        fun conceptTimeline(text: String?): String? = text?.takeIf { it.length in 1..65_536 }
            ?.conceptText()
            ?.takeIf { it.startsWith('[') && timeTag.containsMatchIn(it) }

        @Suppress("DEPRECATION")
        fun read(sbn: StatusBarNotification): LyricNotice? {
            if (!supports(sbn.packageName)) return null
            val notification = sbn.notification
            val extras = notification.extras ?: return null
            val token = extras.getParcelable<MediaSession.Token>(Notification.EXTRA_MEDIA_SESSION)
            if (token == null && extras.containsKey(Notification.EXTRA_MEDIA_SESSION)) return null
            fun field(key: String, limit: Int = 256) =
                extras.getCharSequence(key)?.takeIf { it.length in 1..limit }?.toString()?.trim()
            val explicit = extras.keySet().filterNotNull().firstNotNullOfOrNull {
                if (lyricKey(it)) field(it, 65_536)?.takeIf(String::isNotEmpty) else null
            }
            // Keep both candidates until the track and session have been verified.
            val whole = if (sbn.packageName == KUGOU_LITE_PACKAGE && token != null)
                conceptTimeline(field(WHOLE_LYRICS, 65_536)) else null
            // Some players publish a separate ongoing status-bar lyric without a MediaSession.
            val lyricFlag = notification.flags and (0x01000000 or 0x02000000) != 0
            val media = sbn.isOngoing || notification.flags and Notification.FLAG_FOREGROUND_SERVICE != 0
            if (!media && !lyricFlag && explicit == null && whole == null) return null
            val ticker = notification.tickerText?.takeIf { (lyricFlag || media) && it.length in 1..256 }?.toString()
            return LyricNotice(sbn.packageName, token, sbn.key, sbn.postTime, field(Notification.EXTRA_TITLE).orEmpty(),
                explicit, ticker, if (media && !lyricFlag) field(Notification.EXTRA_TEXT) else null, lyricFlag, whole)
        }
    }
}

/** Called on the music thread. postTime orders Android notifications, elapsed time expires lines. */
internal class MusicLyrics {
    private val current = MutableStateFlow<MusicLyric?>(null)
    val line = current.asStateFlow()
    private var session = -1L
    private var track = -1L
    private var revision = 0L
    private var playing = false
    private var since = 0L
    private var latest = 0L
    private var liveKey: String? = null
    private var livePosted = 0L
    private var timedKey: String? = null
    private var timedPosted = 0L
    private var early: LyricNotice? = null
    private var expires = 0L
    private var position = 0L
    private var timed: java.util.NavigableMap<Long, String>? = null
    private var lastLrc: String? = null

    private data class Owner(val player: String, val title: String, val artist: String, val id: Long?,
                             val album: String?, val duration: Long?, val queueId: Long?) {
        // MediaSession can deliver a new song with the previous queue index.
        // Only a stable recording ID can override a conflicting queue ID for lyrics.
        fun completes(old: Owner, allowQueueUpdate: Boolean): Boolean =
            this != old && player == old.player && title.isNotBlank() && title == old.title &&
                artist == old.artist && (id != null || artist.isNotBlank()) &&
                (old.id == null || id == old.id) && (old.album == null || album == old.album) &&
                (old.duration == null || duration == old.duration) &&
                (old.queueId == null || queueId == old.queueId ||
                    allowQueueUpdate && id != null && id == old.id)
    }
    private var previousOwner: Owner? = null
    private var mediaText: String? = null
    private var mediaOwner: Owner? = null
    // Remember a few recent WHOLE fields across rapid skips, within this session only.
    private val recentOwners = linkedMapOf<String, Owner>()
    private var mediaTimed: java.util.NavigableMap<Long, String>? = null
    // UCar may replace WHOLE with LINE in the very next callback. Retain only this
    // track's parsed timeline, independently of the current line and playback clock.
    private var retained: java.util.NavigableMap<Long, String>? = null
    private var previousAnchor: MediaPlaybackPositionAnchor? = null
    private var waitingForPosition = false
    private var resetAt: Long? = null
    private var holdUntil = 0L
    private var reportedTrack = -1L
    private var reportedSource: String? = null

    // Called on the music thread only. No lyric, title, session token or media ID in logs.
    fun conceptSource(now: Long): String? {
        if (previousOwner?.player != KUGOU_LITE_PACKAGE) return null
        val source = when {
            !playing -> "paused"
            waitingForPosition -> "waiting_position"
            mediaTimed != null -> "session_timed"
            liveKey != null && now < expires -> "notification_live"
            timed != null -> "notification_timed"
            early != null -> "waiting_metadata"
            else -> "no_usable_lyric"
        }
        if (track == reportedTrack && reportedSource == source) return null
        reportedTrack = track
        reportedSource = source
        return source
    }

    fun clear() {
        reportedSource = null
        recentOwners.clear()
        mediaText = null
        mediaOwner = null
        retained = null
        previousAnchor = null
        previousOwner = null
        resetLines()
    }

    private fun resetLines(keepTimed: Boolean = false) {
        waitingForPosition = false
        resetAt = null
        holdUntil = 0L
        mediaTimed = null
        playing = false
        liveKey = null
        early = null
        expires = 0L
        if (!keepTimed) {
            timedKey = null
            timed = null
            lastLrc = null
        }
        current.value = null
    }

    private fun readTimeline(music: NowPlaying, owner: Owner, lrc: String): java.util.NavigableMap<Long, String>? {
        // A player may attach the previous LRC to new metadata. Kugou can omit
        // MEDIA_ID even for different recordings with the same title and artist.
        if (music.retainSessionLyrics) {
            val known = recentOwners[lrc]
            if (known != null && known != owner && !owner.completes(known, allowQueueUpdate = true)) return null
        } else if (mediaText == lrc && mediaOwner != owner) return null
        val parsed = parse(lrc, music) ?: return null
        if (music.retainSessionLyrics) {
            recentOwners.remove(lrc)
            recentOwners[lrc] = owner
            if (recentOwners.size > 8) recentOwners.remove(recentOwners.keys.first())
        }
        mediaText = lrc
        mediaOwner = owner
        return parsed
    }

    fun update(music: NowPlaying, wall: Long, now: Long, lrc: String? = null,
               qishui: java.util.NavigableMap<Long, String>? = null, queueId: Long? = null) {
        val details = music.mediaDetails
        if (session != details.sessionRevision || previousOwner?.player != music.packageName) clear()
        val oldOwner = previousOwner
        val owner = Owner(music.packageName, music.title, music.artist, details.itemId,
            music.album.takeIf { it.isNotBlank() }, music.durationMs.takeIf { music.retainSessionLyrics && it > 0 }, queueId)
        val enrichment = oldOwner != null && owner.completes(oldOwner, music.retainSessionLyrics)
        val changed = track != details.trackRevision && !enrichment
        previousOwner = owner
        if (changed || !music.retainSessionLyrics) retained = null
        if (enrichment && mediaOwner == oldOwner) {
            mediaOwner = owner
            if (retained != null) mediaText?.let { recentOwners[it] = owner }
        }
        if (music.retainSessionLyrics && retained == null && lrc != null && music.title.isNotBlank()) {
            // Canonicalize the notification and metadata keys alike, otherwise
            // a BOM alone could make the previous recording look new.
            val text = if (music.packageName == KUGOU_LITE_PACKAGE) lrc.conceptText() else lrc
            retained = readTimeline(music, owner, text)
        }
        val previous = previousAnchor
        val anchor = music.positionAnchor
        // getPlaybackState() can extrapolate the old song to "now" on every query.
        // A fresh timestamp on that same timeline is not a position reset.
        val continuous = previous != null && anchor != null &&
            kotlin.math.abs(previous.positionAt(anchor.updatedAtMs, 0) - anchor.positionMs) <= 200L
        previousAnchor = anchor
        val confirmedNewClock = waitingForPosition && anchor != null && !continuous
        if (confirmedNewClock) waitingForPosition = false
        if (!music.playing || session != details.sessionRevision || changed || !playing) {
            val beforeMetadata = early?.takeIf {
                playing && music.playing && session == details.sessionRevision && changed &&
                    wall - it.posted in 0..2_000L && normalize(it.title) == normalize(music.title)
            }
            val resetFirst = resetAt?.let { now - it in 0..2_000L } == true
            // Concept may publish a timed notification only once. Pause clears
            // the displayed line but does not invalidate the same recording.
            resetLines(keepTimed = music.packageName == KUGOU_LITE_PACKAGE && !changed &&
                session == details.sessionRevision && (oldOwner == owner || enrichment))
            // Elapsed time cannot make an extrapolated old clock belong to a new song.
            waitingForPosition = changed && !oldOwner?.title.isNullOrBlank() && continuous &&
                !resetFirst && music.positionMs > 1_500L
            session = details.sessionRevision
            playing = music.playing
            since = wall
            latest = wall - 1
            if (beforeMetadata != null) installTimed(beforeMetadata, music)
        } else if (!confirmedNewClock && previous != null && anchor != null && !continuous) {
            // A reset to the opening can be either a seek or the first callback of a skip.
            // Keep the timeline for a seek, but do not flash its opening during the handoff.
            resetAt = now.takeIf { anchor.updatedAtMs >= previous.updatedAtMs && anchor.positionMs in 0..500L &&
                previous.positionAt(anchor.updatedAtMs, 0) - anchor.positionMs > 1_500L }
            holdUntil = if (resetAt != null) now + RESET_HOLD_MS else 0L
        }
        track = details.trackRevision
        if (now >= holdUntil) holdUntil = 0L
        if (revision != music.lyricRevision) {
            revision = music.lyricRevision
            since = wall
            expires = 0L
            liveKey = null
            if (resetAt == null && !enrichment) early = null
        }
        if (early?.let { wall - it.posted > 2_000 } == true) early = null
        if (music.positionMs < position - 1500 || music.positionMs > position + 5000) expires = 0L
        position = music.positionMs
        if (music.retainSessionLyrics) {
            mediaTimed = retained.takeIf { playing && !waitingForPosition }
        } else if (playing && !waitingForPosition && music.packageName == QISHUI_PACKAGE) {
            mediaTimed = qishui
        } else if (playing && !waitingForPosition && lrc != null && music.title.isNotBlank()) {
            if (mediaText != lrc || mediaTimed == null) {
                mediaTimed = readTimeline(music, owner, lrc)
            }
        } else mediaTimed = null
        if (mediaTimed != null) {
            liveKey = null
            expires = 0L
        }
        if (now >= expires) showTimedLine()
    }

    // Between regular one-second ticks, schedule only actual line changes.
    fun advance(music: NowPlaying, now: Long): Long? {
        val anchor = music.positionAnchor ?: return null
        if (!playing || !music.playing || waitingForPosition || now < expires || anchor.speed <= 0 ||
            previousOwner?.player != music.packageName ||
            session != music.mediaDetails.sessionRevision || track != music.mediaDetails.trackRevision ||
            revision != music.lyricRevision) return null
        if (now < holdUntil) return holdUntil - now
        holdUntil = 0L
        val entries = mediaTimed ?: timed ?: return null
        position = anchor.positionAt(now, music.durationMs)
        showTimedLine()
        val at = entries.higherKey(position) ?: return null
        if (music.durationMs > 0 && at > music.durationMs) return null
        return kotlin.math.ceil((at - position) / anchor.speed.toDouble()).toLong().takeIf { it in 1..1000 }
    }

    fun remove(id: String, posted: Long) {
        if (early?.let { it.key == id && posted >= it.posted } == true) early = null
        if (timedKey == id && posted >= timedPosted) {
            timedKey = null
            timed = null
            lastLrc = null
            if (expires == 0L) showTimedLine()
        }
        if (liveKey == id && posted >= livePosted) {
            liveKey = null
            expires = 0L
            showTimedLine()
        }
    }

    /** True only for subsequent lyric updates of an already identified posting. */
    fun post(music: NowPlaying, token: Any, event: LyricNotice, wall: Long, now: Long): Boolean {
        val sessionWhole = event.whole?.takeIf { music.packageName == KUGOU_LITE_PACKAGE && event.token == token }
        val paused = !playing || !music.playing
        if (paused && sessionWhole == null) return false
        if (!LyricNotice.supports(event.player) || session != music.mediaDetails.sessionRevision ||
            track != music.mediaDetails.trackRevision || event.player != music.packageName || previousOwner?.player != event.player ||
            event.token != null && event.token != token || event.posted < since || event.posted <= latest ||
            wall - event.posted !in 0L until TTL || music.title.isBlank()) return false
        val title = normalize(music.title)
        val noticeTitle = normalize(event.title)
        val appName = normalize(music.appLabel)
        val sameTitle = noticeTitle == title
        val dedicated = event.dedicatedTicker && (event.title.isBlank() ||
            noticeTitle == appName || noticeTitle in appTitles)
        val explicit = if (music.packageName == KUGOU_LITE_PACKAGE) event.explicit?.conceptText()
            else event.explicit
        val lrc = explicit?.takeIf { it.startsWith('[') && it.length <= 65_536 }
        // An app-labelled ticker identifies the player but cannot identify a recording.
        // Ignore its WHOLE even if this session has never seen that timeline before.
        val whole = sessionWhole?.takeUnless { dedicated && !sameTitle && event.title.isNotBlank() }
        if (paused && !sameTitle) return false
        if (!sameTitle && !(dedicated && explicit == null) &&
            !(event.title.isBlank() && event.token == token && (explicit != null || whole != null))) {
            // Only a titled, session-bound LRC can precede the next metadata callback.
            if ((whole != null || lrc != null) && event.token == token && event.title.isNotBlank() &&
                wall - event.posted <= 2_000 && event.posted > (early?.posted ?: 0L)) early = event
            return false
        }
        if (mediaTimed != null || (waitingForPosition && (!sameTitle || event.token != token))) return false
        val samePosting = liveKey == event.key || timedKey == event.key
        if (whole != null || lrc != null) {
            if (!sameTitle && event.token != token) return false
            if (installTimed(event, music)) {
                latest = event.posted
                if (whole != null) {
                    liveKey = null
                    expires = 0L
                }
                if (!paused && now >= expires) showTimedLine()
                return samePosting
            }
            // A rejected WHOLE may accompany a live line in the notification body or ticker.
            if (lrc != null) return false
        }
        if (paused || waitingForPosition || holdUntil != 0L) return false
        val artist = normalize(music.artist)
        val album = normalize(music.album)
        val line = sequenceOf(event.explicit, event.body, event.ticker).filterNotNull()
            .map { it.trim() }.firstOrNull { text ->
                if (!valid(text)) return@firstOrNull false
                val normalized = normalize(text)
                if (music.retainSessionLyrics && normalized.removePrefix(appName).trim().trimEnd('.', ' ') in statuses)
                    return@firstOrNull false
                normalized !in listOf(title, artist, noticeTitle, album, appName) &&
                    !(artist.isNotBlank() && normalized.contains(artist) &&
                        (normalized.contains(title) || album.isNotBlank() && normalized.contains(album)))
            }
        if (line == null) {
            if (whole != null && explicit == null) return false
            if (liveKey == event.key) {
                latest = event.posted
                liveKey = null
                expires = 0L
                showTimedLine()
            }
            return false
        }
        latest = event.posted
        livePosted = event.posted
        liveKey = event.key
        expires = now + TTL - (wall - event.posted)
        current.value = MusicLyric(session, track, line, revision, player = previousOwner?.player)
        return samePosting
    }

    private fun installTimed(event: LyricNotice, music: NowPlaying): Boolean {
        // A stale WHOLE must neither replace the current recording nor mask a valid fallback.
        fun install(lrc: String): Boolean {
            if (lrc != lastLrc) {
                val parsed = if (music.packageName == KUGOU_LITE_PACKAGE) {
                    readTimeline(music, previousOwner ?: return false, lrc) ?: return false
                } else parse(lrc, music)
                lastLrc = lrc
                timed = parsed
            }
            timedKey = event.key
            timedPosted = event.posted
            return true
        }
        if (music.packageName == KUGOU_LITE_PACKAGE && event.token != null &&
            event.whole != null && install(event.whole)) return true
        val text = event.explicit ?: return false
        val lrc = if (music.packageName == KUGOU_LITE_PACKAGE) text.conceptText() else text
        return lrc.startsWith('[') && lrc.length <= 65_536 && install(lrc)
    }

    private fun parse(lrc: String, music: NowPlaying): java.util.NavigableMap<Long, String>? {
        val entries = java.util.TreeMap<Long, String>()
        for (row in lrc.lineSequence().take(512)) {
            val line = row.trim().removePrefix("\uFEFF")
            var tag = timestamp.matchAt(line, 0) ?: continue
            val times = mutableListOf<Long>()
            var end: Int
            do {
                val (minutes, seconds, fraction) = tag.destructured
                times += (minutes.toLong() * 60 + seconds.toLong()) * 1000 + fraction.padEnd(3, '0').toLong()
                end = tag.range.last + 1
                tag = timestamp.matchAt(line, end) ?: break
            } while (times.size < 32)
            val text = line.substring(end).trim().takeIf { valid(it) && it != music.title && it != music.artist }.orEmpty()
            for (ms in times) {
                if (music.retainSessionLyrics && music.durationMs > 0 && ms > music.durationMs) continue
                entries[ms] = text
            }
        }
        return entries.takeIf { it.values.any(String::isNotEmpty) }
    }

    private fun showTimedLine() {
        expires = 0L
        val entries = (mediaTimed ?: timed)?.takeUnless { !playing || waitingForPosition || holdUntil != 0L }
        // Blank timestamps stop the highlight. Keep the last window through a
        // break only if this same timeline actually contains a following line.
        val active = entries?.headMap(position, true)?.descendingMap()?.entries
            ?.firstOrNull { it.value.isNotBlank() }
        if (active == null) {
            current.value = null
            return
        }
        val interlude = position - active.key >= TTL || entries.floorKey(position) != active.key
        val after = entries.tailMap(active.key, false).entries.asSequence()
            .filter { it.value.isNotBlank() }.take(2).toList()
        if (interlude && after.isEmpty()) {
            current.value = null
            return
        }
        val before = entries.headMap(active.key, false).descendingMap().values.asSequence()
            .filter(String::isNotBlank).take(2).toList()
        current.value = MusicLyric(session, track, active.value, revision, listOf(
            before.getOrNull(1).orEmpty(), before.firstOrNull().orEmpty(), active.value,
            after.firstOrNull()?.value.orEmpty(), after.getOrNull(1)?.value.orEmpty()),
            atMs = active.key, nextMs = after.firstOrNull()?.key, interlude = interlude, player = previousOwner?.player)
    }

    private companion object {
        const val TTL = 20_000L
        const val RESET_HOLD_MS = 350L
        val spaces = Regex("""\s+""")
        fun normalize(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC)
            .trim().lowercase().replace(spaces, " ")
        val appTitles = setOf("qq音乐", "酷狗音乐", "酷狗概念版", "酷狗音乐概念版", "酷我音乐", "网易云音乐")
        val timestamp = Regex("""\[(\d{1,3}):([0-5]\d)(?:\.(\d{1,3}))?]""")
        val statuses = setOf("正在播放", "播放中", "暂停", "已暂停", "暂停中", "暂无歌词", "纯音乐", "点击查看歌词", "加载中",
            "歌词加载中", "暂无歌词信息", "点击播放", "播放", "上一首", "下一首", "未知歌曲", "未知歌手", "unknown", "null")
        fun valid(text: String) = text.length in 1..120 && text.none { it.isISOControl() } &&
            !text.contains("://") && !text.startsWith('{') && !text.startsWith('[') &&
            normalize(text).trimEnd('.', ' ') !in statuses
    }
}
