package io.github.hypercar.carui

import android.content.Context
import io.github.hypercar.net.InternetRoute
import java.io.ByteArrayOutputStream
import java.util.NavigableMap
import java.util.TreeMap
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONTokener

internal const val QISHUI_PACKAGE = "com.luna.music"

@ConsistentCopyVisibility
internal data class QishuiTrack private constructor(
    val id: String, val title: String, val durationMs: Long, val session: Long, val track: Long,
) {
    companion object {
        fun from(player: NowPlaying, id: String?): QishuiTrack? {
            if (player.packageName != QISHUI_PACKAGE || id == null || id.length !in 15..20 ||
                !id.all { it in '0'..'9' } || player.title.isBlank() || player.durationMs <= 0) return null
            return QishuiTrack(id, player.title.trim(), player.durationMs,
                player.mediaDetails.sessionRevision, player.mediaDetails.trackRevision)
        }
    }
}

/** Confined to the music thread. One request per visible song, including across seeks and pauses. */
internal class QishuiLyrics(private val scope: CoroutineScope) {
    private var current: QishuiTrack? = null
    private var request: Job? = null
    private var lines: NavigableMap<Long, String>? = null

    fun clear() {
        request?.cancel()
        request = null
        current = null
        lines = null
    }

    fun select(
        song: QishuiTrack?, playing: Boolean,
        fetch: suspend (QishuiTrack) -> NavigableMap<Long, String>?,
        ready: () -> Unit,
    ): NavigableMap<Long, String>? {
        if (song != current) {
            clear()
            current = song
        }
        if (song == null || !playing) return null
        if (request == null) {
            request = scope.launch {
                val result = try {
                    fetch(song)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                } ?: return@launch
                // A blocking read can return after a close/reopen of even the same track.
                ensureActive()
                lines = result
                ready()
            }
        }
        return lines
    }
}

internal object QishuiShare {
    private const val MAX_BYTES = 1024 * 1024
    private val marker = Regex("""_ROUTER_DATA\s*=\s*(?=\{)""")

    suspend fun load(context: Context, song: QishuiTrack) = withContext(Dispatchers.IO) {
        val connection = InternetRoute.open(context,
            "https://music.douyin.com/qishui/share/track?track_id=${song.id}", 4_000, 5_000)
        try {
            connection.useCaches = false
            connection.instanceFollowRedirects = false
            if (connection.responseCode != 200 || connection.contentLengthLong > MAX_BYTES) return@withContext null
            val bytes = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (bytes.size() + n > MAX_BYTES) return@withContext null
                    bytes.write(buffer, 0, n)
                }
            }
            parse(bytes.toString("UTF-8"), song)
        } finally {
            connection.disconnect()
        }
    }

    // The share page also contains unrelated tracks and preview offsets. Only the selected
    // track's sentences use the full player clock. Keep 19-digit IDs as strings throughout.
    fun parse(html: String, song: QishuiTrack): NavigableMap<Long, String>? {
        if (html.length > MAX_BYTES) return null
        val start = marker.find(html)?.range?.last?.plus(1) ?: return null
        val root = try {
            JSONTokener(html.substring(start)).nextValue() as? JSONObject
        } catch (_: org.json.JSONException) {
            null
        }
        val page = root?.optJSONObject("loaderData")?.optJSONObject("track_page") ?: return null
        val audio = page.optJSONObject("audioWithLyricsOption") ?: return null
        val info = audio.optJSONObject("trackInfo") ?: return null
        val duration = info.optLong("duration", 0)
        if (page.optString("track_id") != song.id || audio.optString("track_id") != song.id ||
            info.optString("id") != song.id || audio.optString("trackName").trim() != song.title ||
            duration <= 0 || abs(duration - song.durationMs) > 2_000) return null
        val sentences = audio.optJSONObject("lyrics")?.optJSONArray("sentences") ?: return null
        if (sentences.length() !in 2..1024) return null
        val lines = TreeMap<Long, String>()
        for (i in 0 until sentences.length()) {
            val row = sentences.optJSONObject(i) ?: continue
            val ms = row.optLong("startMs", -1)
            val text = (row.opt("text") as? String)?.trim() ?: continue
            if (ms !in 0 until duration || text.length > 120 || text.any { it.isISOControl() } ||
                text.contains("://")) continue
            lines[ms] = text
        }
        return lines.takeIf { it.values.count(String::isNotBlank) >= 2 }
    }
}
