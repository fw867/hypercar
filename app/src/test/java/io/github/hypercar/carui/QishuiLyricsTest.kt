package io.github.hypercar.carui

import java.util.TreeMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

class QishuiLyricsTest {
    private val player = NowPlaying(packageName = QISHUI_PACKAGE, title = "本曲", playing = true,
        durationMs = 200_044, mediaDetails = MediaPlaybackDetails(sessionRevision = 3, trackRevision = 4))
    private val id = "7676034382063372334"
    private val song = QishuiTrack.from(player, id)!!
    private fun key(track: Long, session: Long = 3, mediaId: String = id) = QishuiTrack.from(
        player.copy(mediaDetails = MediaPlaybackDetails(sessionRevision = session, trackRevision = track)), mediaId)!!
    private val html = """<script>_ROUTER_DATA = {"loaderData":{"track_page":{
        "track_id":"$id","audioWithLyricsOption":{"track_id":"$id","trackName":"本曲",
        "trackInfo":{"id":"$id","duration":200000},"offsetStart":40,"offsetDuration":60,
        "lyrics":{"sentences":[{"startMs":1000,"text":"一"},{"startMs":40413,"text":"二"},
        {"startMs":120034,"text":"三"},{"startMs":123444,"text":"四"},
        {"startMs":180000,"endMs":9007199254740991,"text":"五"}]}}}}};</script>"""

    @Test fun onlyQishuiNumericIdsAndMatchingFullTrackMetadataAreAccepted() {
        assertNull(QishuiTrack.from(player.copy(packageName = "com.tencent.qqmusic"), id))
        for (bad in listOf(null, "", "12", id + "&x", "１" + id, "0".repeat(21)))
            assertNull(QishuiTrack.from(player, bad))
        for (body in listOf("", "_ROUTER_DATA={", html.replaceFirst(id, id.dropLast(1) + "5"),
            html.replace("\"id\":\"$id\"", "\"id\":\"1\""), html.replace("本曲", "别的曲目"),
            html.replace("200000", "60000"), html.replace("startMs", "other"), html.replace("sentences", "relatedTracks")))
            assertNull(QishuiShare.parse(body, song))
    }

    @Test fun fullClockBeyondPreviewSupportsFiveLinesSeekPauseAndQqIsolation() {
        val lines = QishuiShare.parse(html, song)!!
        val lyrics = MusicLyrics()
        val current = player.copy(positionMs = 120_034, positionAnchor = MediaPlaybackPositionAnchor(120_034, 0, 1f))
        lyrics.update(current, 10, 0, qishui = lines)
        assertEquals(listOf("一", "二", "三", "四", "五"), lyrics.line.value?.lines)
        assertEquals("三", lyrics.line.value?.forPlayer(current))
        assertEquals(10L, lyrics.advance(current, 3400))
        lyrics.advance(current, 3410)
        assertEquals("四", lyrics.line.value?.text)
        lyrics.update(current.copy(playing = false), 4000, 4000, qishui = lines)
        assertNull(lyrics.line.value)
        lyrics.update(current.copy(positionMs = 40_414, positionAnchor = null), 5000, 5000, qishui = lines)
        assertEquals("二", lyrics.line.value?.text)
        val qq = player.copy(packageName = "com.tencent.qqmusic",
            mediaDetails = MediaPlaybackDetails(sessionRevision = 5, trackRevision = 6))
        lyrics.update(qq, 6000, 6000, "[00:00.00]本地歌词", lines)
        assertEquals("本地歌词", lyrics.line.value?.forPlayer(qq))
        assertNull(lyrics.line.value?.forPlayer(current))
    }

    @Test fun lateNetworkCompletionCannotReplaceNewSongOrReopenedCard() = runTest {
        val source = QishuiLyrics(this)
        val old = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        val returned = CompletableDeferred<Unit>()
        val calls = mutableListOf<String>()
        var ready = 0
        fun select(key: QishuiTrack, label: String, gate: CompletableDeferred<Unit>?, playing: Boolean = true) =
            source.select(key, playing, {
                calls.add(label)
                withContext(NonCancellable) { gate?.await() }
                TreeMap<Long, String>().apply { put(0L, label) }
            }, { ready++ })
        select(song, "A", old)
        testScheduler.runCurrent()
        select(key(5, mediaId = "7776034382063372334"), "B", second)
        testScheduler.runCurrent()
        val again = key(6)
        select(again, "return", returned)
        testScheduler.runCurrent()
        source.clear()
        select(again, "reopen", null)
        testScheduler.runCurrent()
        listOf(old, second, returned).forEach { it.complete(Unit) }
        testScheduler.runCurrent()
        assertEquals(1, ready)
        assertNull(select(again, "pause", null, playing = false))
        assertEquals("reopen", select(again, "resume", null)?.get(0L))
        assertEquals(listOf("A", "B", "return", "reopen"), calls)
    }

    @Test fun failedPageDoesNotPollEveryTickAndDisconnectDropsLateResult() = runTest {
        val source = QishuiLyrics(this)
        var attempts = 0
        repeat(5) {
            assertNull(source.select(song, true, { attempts++; throw java.io.IOException() }, { fail() }))
            testScheduler.runCurrent()
        }
        assertEquals(1, attempts)
        val gate = CompletableDeferred<Unit>()
        source.select(key(4, session = 7), true, {
            withContext(NonCancellable) { gate.await() }
            TreeMap<Long, String>()
        }, { fail() })
        testScheduler.runCurrent()
        source.clear()
        gate.complete(Unit)
        testScheduler.runCurrent()
    }
}
