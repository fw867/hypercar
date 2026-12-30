package io.github.hypercar.carui

import org.junit.Assert.*
import org.junit.Test

class MusicLyricsTest {
    @Test fun conceptWholeNoticeMustHaveTimingAndCannotReusePreviousMetadataWithABom() {
        val old = "[00:00]第一句\n[00:05]第二句"
        assertEquals(old, LyricNotice.conceptTimeline("\uFEFF$old "))
        assertNull(LyricNotice.conceptTimeline("普通通知"))
        assertNull(LyricNotice.conceptTimeline(old.repeat(4000)))
        val first = player.copy(packageName = KUGOU_LITE_PACKAGE)
        val next = first.copy(title = "新曲", mediaDetails = first.mediaDetails.copy(trackRevision = 2))
        val state = MusicLyrics()
        state.update(first, 100, 100, old)
        assertEquals("session_timed", state.conceptSource(100))
        assertNull(state.conceptSource(101))
        state.update(next, 200, 200)
        fun send(text: String, at: Long) {
            state.post(next, "session", notice.copy(player = next.packageName, title = next.title,
                explicit = text, posted = at), at, at)
        }
        send("\uFEFF$old ", 210)
        assertNull(state.line.value)
        assertEquals("no_usable_lyric", state.conceptSource(210))
        send("\uFEFF[00:00]新曲第一句\n[00:05]新曲第二句", 220)
        assertEquals("新曲第一句", state.line.value?.forPlayer(next))
        assertEquals("notification_timed", state.conceptSource(220))
    }

    @Test fun conceptWholeBeatsLiveLineAndSurvivesPauseOnlyOnTheSameRecording() {
        val song = player.copy(packageName = KUGOU_LITE_PACKAGE)
        val whole = "[00:00]开头\n[00:05]续唱"
        val event = notice.copy(player = song.packageName, explicit = "单句", whole = whole)
        val state = MusicLyrics()
        state.update(song, 90, 90)
        state.post(song, "session", event, 100, 100)
        assertEquals("开头", state.line.value?.forPlayer(song))
        val paused = song.copy(playing = false, lyricRevision = 1)
        state.update(paused, 200, 200)
        assertNull(state.line.value)
        val resumed = song.copy(positionMs = 5300, lyricRevision = 2)
        state.update(resumed, 300, 300)
        assertEquals("续唱", state.line.value?.forPlayer(resumed))
        val next = song.copy(title = "下一首", mediaDetails = song.mediaDetails.copy(trackRevision = 2))
        state.update(next, 400, 400)
        assertNull(state.line.value)
        state.post(next, "session", event.copy(title = next.title, posted = 410, explicit = "新歌单句"), 410, 410)
        assertEquals("新歌单句", state.line.value?.forPlayer(next))
    }

    @Test fun conceptStaleWholeDoesNotHideTheNewSongsBodyOrTicker() {
        val old = player.copy(packageName = KUGOU_LITE_PACKAGE)
        val next = old.copy(title = "新歌", mediaDetails = old.mediaDetails.copy(trackRevision = 2))
        val whole = "[00:00]上一首歌词"
        for (body in listOf(true, false)) {
            val state = MusicLyrics()
            state.update(old, 90, 90, whole)
            state.update(next, 100, 100)
            val event = notice.copy(player = next.packageName, title = next.title, whole = whole,
                explicit = null, body = if (body) "新歌正文" else "歌手", ticker = if (body) null else "新歌滚动歌词",
                posted = 110)
            state.post(next, "session", event, 110, 110)
            assertEquals(if (body) "新歌正文" else "新歌滚动歌词", state.line.value?.forPlayer(next))
            val paused = next.copy(playing = false)
            state.update(paused, 120, 120)
            state.post(paused, "session", event.copy(posted = 130), 130, 130)
            assertNull(state.line.value)
        }
    }

    @Test fun conceptAppTitledTickerDoesNotImportTheAccompanyingWholeTrack() {
        val old = player.copy(packageName = KUGOU_LITE_PACKAGE, appLabel = "酷狗概念版")
        val next = old.copy(title = "新歌", mediaDetails = old.mediaDetails.copy(trackRevision = 2))
        val whole = "[00:00]旧歌"
        for (known in listOf(true, false)) {
            val state = MusicLyrics()
            state.update(old, 90, 90, if (known) whole else null)
            state.update(next, 100, 100)
            val event = notice.copy(player = next.packageName, title = next.appLabel, whole = whole,
                dedicatedTicker = true, explicit = null, ticker = "新的实时歌词", posted = 110)
            state.post(next, "session", event.copy(token = "other"), 110, 110)
            state.post(next, "session", event.copy(title = "另一首歌"), 110, 110)
            assertNull(state.line.value)
            state.post(next, "session", event, 110, 110)
            assertEquals("新的实时歌词", state.line.value?.forPlayer(next))
            assertEquals("notification_live", state.conceptSource(110))
            state.remove(event.key, 111)
            assertNull(state.line.value)
        }
    }

    @Test fun conceptPausedTimelineMustMatchSessionAndCanBeWithdrawn() {
        val song = player.copy(packageName = KUGOU_LITE_PACKAGE)
        val paused = song.copy(playing = false)
        val event = notice.copy(player = song.packageName, whole = "[00:00]开头", explicit = null)
        for (withdraw in listOf(false, true)) {
            val state = MusicLyrics()
            state.update(paused, 90, 90)
            state.post(paused, "other", event, 100, 100)
            state.update(song, 101, 101)
            assertNull(state.line.value)
            state.update(paused, 102, 102)
            state.post(paused, "session", event.copy(posted = 110), 110, 110)
            assertNull(state.line.value)
            if (withdraw) state.remove(event.key, 111)
            state.update(song, 120, 120)
            assertEquals(if (withdraw) null else "开头", state.line.value?.forPlayer(song))
        }
    }

    @Test fun conceptLyricsCannotFollowTheSameSongToTheStandardPlayer() {
        val lite = player.copy(packageName = "com.kugou.android.lite")
        assertTrue(lite.retainSessionLyrics && LyricNotice.supports(lite.packageName))
        val state = MusicLyrics()
        state.update(lite, 100, 100, "[00:00]概念版第一句\n[00:06]第二句")
        state.update(lite.at(7000, 200), 200, 200)
        assertEquals("第二句", state.line.value?.forPlayer(lite))
        val standard = lite.copy(packageName = KUGOU_PACKAGE)
        assertNull(state.line.value?.forPlayer(standard))
        state.update(standard, 300, 300)
        assertNull(state.line.value)
        assertFalse(state.post(lite, "session", notice.copy(player = lite.packageName, posted = 320), 320, 320))
        assertNull(state.line.value)
        assertFalse(retainsSessionLyrics("com.kugou.android.lite.fake"))
    }

    private val player = NowPlaying(playing = true, title = "歌名", artist = "歌手", album = "专辑",
        packageName = "com.tencent.qqmusic", mediaDetails = MediaPlaybackDetails(sessionRevision = 1, trackRevision = 1))
    private val notice = LyricNotice(player.packageName, "session", "key", 100, player.title, "第一句", null, null)
    private val lyrics = MusicLyrics().apply { update(player, 90, 0) }
    private fun post(event: LyricNotice = notice, music: NowPlaying = player, time: Long = event.posted) =
        lyrics.post(music, "session", event, time, time - 90)
    private fun line() = lyrics.line.value?.forPlayer(player)

    private fun NowPlaying.at(pos: Long, now: Long) = copy(positionMs = pos,
        positionAnchor = MediaPlaybackPositionAnchor(pos, now, 1f))

    @Test fun aWholeLyricFromTwoTracksAgoCannotOccupyTheNewTimeline() {
        for (pkg in listOf(NETEASE_PACKAGE, KUGOU_PACKAGE, KUGOU_LITE_PACKAGE)) {
            val state = MusicLyrics()
            fun song(revision: Long) = player.copy(packageName = pkg, title = "曲目$revision",
                mediaDetails = player.mediaDetails.copy(trackRevision = revision,
                    itemId = revision.takeIf { pkg == NETEASE_PACKAGE }))
            val first = "[00:00]第一句"
            state.update(song(1), 100, 100, first)
            state.update(song(2), 200, 200, "[00:00]第二句")
            state.update(song(3), 300, 300, first)
            assertNull(state.line.value)
            state.update(song(3), 400, 400, "[00:00]第三句")
            assertEquals("第三句", state.line.value?.forPlayer(song(3)))
            state.update(song(1).copy(mediaDetails = song(1).mediaDetails.copy(trackRevision = 4)), 500, 500, first)
            assertEquals("第一句", state.line.value?.text)
        }
    }

    @Test fun lateQueueIdKeepsTheNewRecordingAndDoesNotRelaxSeekIdentity() {
        for (pkg in listOf(NETEASE_PACKAGE, KUGOU_PACKAGE, KUGOU_LITE_PACKAGE)) {
            val state = MusicLyrics()
            val a = player.copy(packageName = pkg, mediaDetails = player.mediaDetails.copy(itemId = 1))
            val b = a.copy(title = "新歌", mediaDetails = a.mediaDetails.copy(itemId = 2, trackRevision = 2))
            val confirmed = b.copy(mediaDetails = b.mediaDetails.copy(trackRevision = 3), lyricRevision = 1)
            val whole = "[00:00]第二句"
            state.update(a, 100, 100, "[00:00]第一句", queueId = 10)
            state.update(b, 200, 200, whole, queueId = 10)
            state.update(confirmed, 300, 300, queueId = 20)
            assertEquals("第二句", state.line.value?.forPlayer(confirmed))
            assertNull(state.line.value?.forPlayer(b))
            state.update(confirmed, 400, 400, whole, queueId = 20)
            assertEquals("第二句", state.line.value?.forPlayer(confirmed))
        }
    }

    @Test fun conceptRejectsStaleNotificationTimelinesAcrossQueueChangesInBothDirections() {
        val first = player.copy(packageName = KUGOU_LITE_PACKAGE)
        val next = first.copy(mediaDetails = first.mediaDetails.copy(trackRevision = 2))
        val old = "[00:00]原录音\n[00:06]原录音第二行"
        val fresh = "[00:00]新录音\n[00:06]新录音第二行"
        for (fromNotice in listOf(false, true)) {
            val state = MusicLyrics()
            fun send(song: NowPlaying, text: String, at: Long) {
                state.post(song, "session", notice.copy(player = song.packageName, explicit = text,
                    posted = at), at, at)
            }
            state.update(first, 100, 100, old.takeUnless { fromNotice }, queueId = 10)
            if (fromNotice) send(first, old, 110)
            assertEquals("原录音", state.line.value?.forPlayer(first))
            state.update(next, 200, 200, old.takeIf { fromNotice }, queueId = 20)
            send(next, old, 210)
            assertNull(state.line.value)
            send(next, fresh, 220)
            assertEquals("新录音", state.line.value?.forPlayer(next))
            send(next, old, 230)
            assertEquals("新录音", state.line.value?.forPlayer(next))
        }
    }

    @Test fun queueChangeAloneCannotTransferAnonymousLyrics() {
        val a = player.copy(packageName = KUGOU_PACKAGE)
        val b = a.copy(mediaDetails = a.mediaDetails.copy(trackRevision = 2))
        lyrics.update(a, 100, 100, "[00:00]旧版", queueId = 10)
        lyrics.update(b, 200, 200, "[00:00]旧版", queueId = 20)
        assertNull(lyrics.line.value)
    }

    @Test fun repeatedTimeTagsWorkAtBothPositionsAndKeepBlankBreaks() {
        val doc = "[00:00][01:00.25]副歌\n[00:02][01:02]过渡\n[00:03][01:03]\n[01:06]尾声"
        fun at(ms: Long): String? {
            lyrics.update(player.copy(positionMs = ms), 100, 100, doc)
            return line()
        }
        assertEquals("副歌", at(0))
        assertEquals("过渡", at(3_000))
        assertTrue(lyrics.line.value!!.interlude)
        assertEquals("过渡", at(60_249))
        assertEquals("副歌", at(60_250))
        assertFalse(lyrics.line.value!!.interlude)
        assertEquals(listOf("副歌", "过渡", "副歌", "过渡", "尾声"), lyrics.line.value?.lines)
        assertEquals("过渡", at(63_000))
        assertTrue(lyrics.line.value!!.interlude)
    }

    @Test fun lateMetadataAndQueueIdKeepTheSameRecordingButNotAConflictingOne() {
        for (pkg in listOf(NETEASE_PACKAGE, KUGOU_PACKAGE, KUGOU_LITE_PACKAGE)) {
            val state = MusicLyrics()
            val a = player.copy(packageName = pkg, album = "",
                mediaDetails = player.mediaDetails.copy(itemId = 18))
            state.update(a.at(30000, 100), 100, 100, "[00:30]中段")
            val b = a.copy(album = "专辑", durationMs = 90000,
                mediaDetails = a.mediaDetails.copy(trackRevision = 2))
            state.update(b.at(30100, 200), 200, 200)
            assertEquals("中段", state.line.value?.forPlayer(b))
            val c = b.copy(mediaDetails = b.mediaDetails.copy(trackRevision = 3))
            state.update(c.at(30200, 300), 300, 300, queueId = 1)
            assertEquals("中段", state.line.value?.forPlayer(c))
            val other = c.copy(mediaDetails = c.mediaDetails.copy(trackRevision = 4, itemId = 19))
            state.update(other.at(0, 400), 400, 400, queueId = 2)
            state.update(other.at(30000, 30400), 30400, 30400, queueId = 2)
            assertNull(state.line.value)
        }
    }

    @Test fun onlyNeteaseUcarNumericAliasesShareThePlaybackIdentity() {
        assertEquals("123", playbackMediaId(NETEASE_PACKAGE, "other_id__123"))
        assertEquals("123", playbackMediaId(NETEASE_PACKAGE, "123"))
        assertNotEquals("123", playbackMediaId(NETEASE_PACKAGE, "other_id__124"))
        for (id in listOf("other_id__", "other_id__123x", "prefix__123")) {
            assertEquals(id, playbackMediaId(NETEASE_PACKAGE, id))
        }
        assertEquals("other_id__123", playbackMediaId(KUGOU_PACKAGE, "other_id__123"))
        assertNull(playbackMediaId(NETEASE_PACKAGE, null))
    }

    @Test fun aResetBeforeMetadataNeverFlashesTheOldOpeningOrDelaysTheNewSong() {
        for (pkg in listOf(KUGOU_PACKAGE, NETEASE_PACKAGE, player.packageName)) {
            val state = MusicLyrics()
            val a = player.copy(packageName = pkg)
            val first = "[00:00]旧开头\n[00:30]旧中段"
            state.update(a.at(30000, 100), 100, 100, first)
            val reset = a.at(0, 150).copy(lyricRevision = 1)
            state.update(reset, 150, 150, first)
            assertNull(state.line.value)
            state.advance(reset, 220)
            assertNull(state.line.value)
            val b = reset.at(100, 250).copy(title = "新歌", lyricRevision = 2,
                mediaDetails = a.mediaDetails.copy(trackRevision = 2))
            state.update(b, 250, 250, "[00:00]新开头")
            assertEquals("新开头", state.line.value?.forPlayer(b))
        }
    }

    @Test fun seekToStartWithoutChangingTracksResumesAfterBriefHold() {
        val doc = "[00:00]开头\n[00:30]中段"
        lyrics.update(player.at(30000, 100), 100, 100, doc)
        val reset = player.at(0, 150).copy(lyricRevision = 1)
        lyrics.update(reset, 150, 150, doc)
        assertNull(lyrics.line.value)
        assertTrue(lyrics.advance(reset, 150)!! in 1..500)
        lyrics.advance(reset, 650)
        assertEquals("开头", lyrics.line.value?.forPlayer(reset))
    }

    @Test fun ordinaryBackSeekAndPauseDuringResetDoNotReplayPendingLyrics() {
        val doc = "[00:00]开头\n[00:01]下一句\n[00:30]中段"
        lyrics.update(player.at(30000, 100), 100, 100, doc)
        lyrics.update(player.at(1000, 200), 200, 200, doc)
        assertEquals("下一句", line())
        lyrics.update(player.at(30000, 300), 300, 300, doc)
        val reset = player.at(0, 400).copy(lyricRevision = 1)
        lyrics.update(reset, 400, 400, doc)
        lyrics.update(reset.copy(playing = false, positionAnchor = null), 410, 410)
        assertNull(lyrics.advance(reset, 800))
        assertNull(lyrics.line.value)
    }

    @Test fun timeAloneCannotConfirmAnExtrapolatedPositionOfThePreviousSong() {
        val a = player.copy(packageName = NETEASE_PACKAGE)
        lyrics.update(a.at(30000, 100), 100, 100, "[00:30]旧中段")
        val b = a.copy(title = "新歌", mediaDetails = a.mediaDetails.copy(trackRevision = 2))
        lyrics.update(b.at(30100, 200), 200, 200, "[00:00]新开头\n[00:30]新中段")
        lyrics.update(b.at(33200, 3300), 3300, 3300)
        assertNull(lyrics.line.value)
        lyrics.update(b.at(0, 3500), 3500, 3500)
        assertEquals("新开头", lyrics.line.value?.forPlayer(b))
    }

    @Test fun aSessionTimelineCannotBlockTheNextSongsEarlyNotification() {
        lyrics.update(player.at(30000, 10), 100, 10, "[00:30]旧中段")
        post(notice.copy(title = "新歌", posted = 120, explicit = "[00:00]新开头"))
        assertEquals("旧中段", line())
        val b = player.copy(title = "新歌", mediaDetails = player.mediaDetails.copy(trackRevision = 2))
        lyrics.update(b.at(30100, 110), 200, 110)
        assertNull(lyrics.line.value)
        lyrics.update(b.at(0, 140), 230, 140)
        assertEquals("新开头", lyrics.line.value?.forPlayer(b))
    }

    @Test fun earlyNotificationSurvivesAResetButNotRemovalOrAForeignSession() {
        for (mode in listOf("valid", "removed", "foreign")) {
            val state = MusicLyrics()
            val a = player.at(30000, 100)
            state.update(a, 100, 100, "[00:30]旧中段")
            val event = notice.copy(title = "下一首", posted = 130, explicit = "[00:00]下一句",
                token = if (mode == "foreign") "other" else "session")
            state.post(a, "session", event, 130, 130)
            if (mode == "removed") state.remove(event.key, event.posted)
            state.update(a.at(0, 200).copy(lyricRevision = 1), 200, 200, "[00:00]旧开头")
            val b = player.at(100, 300).copy(title = "下一首", lyricRevision = 2,
                mediaDetails = player.mediaDetails.copy(trackRevision = 2))
            state.update(b, 300, 300)
            assertEquals(if (mode == "valid") "下一句" else null, state.line.value?.forPlayer(b))
        }
    }

    @Test fun firstTitleAndLateAlbumAreNotEvidenceOfAnOldClock() {
        val empty = player.copy(title = "", album = "")
        lyrics.update(empty.at(30000, 100), 100, 100)
        val a = player.copy(album = "", mediaDetails = player.mediaDetails.copy(trackRevision = 2))
        val doc = "[00:30]中段"
        lyrics.update(a.at(30100, 200), 200, 200, doc)
        assertEquals("中段", lyrics.line.value?.forPlayer(a))
        val b = player.copy(mediaDetails = player.mediaDetails.copy(trackRevision = 3))
        lyrics.update(b.at(30200, 300), 300, 300, doc)
        assertEquals("中段", lyrics.line.value?.forPlayer(b))
    }

    @Test fun neteaseWholeCanDisappearImmediatelyAndArriveWhilePaused() {
        val song = player.copy(packageName = NETEASE_PACKAGE, durationMs = 210466)
        val lrc = """{"t":0,"c":[]}
            |[00:00.000]甲
            |[00:03.00]乙
            |[00:06]丙
            |[00:09]丁
            |[00:12]戊
            |[29:28]越界""".trimMargin()
        val whole = sessionLrc(mapOf("ucar.media.metadata.LYRICS_WHOLE" to lrc)::get)
        val single = sessionLrc(mapOf("ucar.media.metadata.LYRICS_LINE" to "其他句")::get)
        lyrics.update(song.copy(playing = false), 100, 10, whole)
        lyrics.update(song.copy(playing = false), 101, 11, single)
        assertNull(lyrics.line.value)
        val playing = song.copy(positionMs = 6500, positionAnchor = MediaPlaybackPositionAnchor(6500, 20, 1f))
        lyrics.update(playing, 110, 20, single)
        assertEquals(listOf("甲", "乙", "丙", "丁", "戊"), lyrics.line.value?.lines)
        assertEquals(500L, lyrics.advance(playing, 2020))
        lyrics.advance(playing, 2520)
        assertEquals(listOf("乙", "丙", "丁", "戊", ""), lyrics.line.value?.lines)
        lyrics.update(playing.copy(playing = false), 2700, 2610)
        assertNull(lyrics.line.value)
        lyrics.update(song.copy(positionMs = 12000, lyricRevision = 3), 2800, 2710)
        assertEquals("戊", lyrics.line.value?.text)
        lyrics.update(song.copy(positionMs = 3100, lyricRevision = 4), 2900, 2810)
        assertEquals("乙", lyrics.line.value?.text)
        lyrics.clear()
        lyrics.update(song, 3000, 2910)
        assertNull(lyrics.line.value)
    }

    @Test fun kugouWithoutIdAndNeteaseRejectOldTimelineAcrossRapidChanges() {
        for (pkg in listOf(KUGOU_PACKAGE, NETEASE_PACKAGE, KUGOU_LITE_PACKAGE)) {
            val a = player.copy(packageName = pkg)
            val b = a.copy(title = "第二首", mediaDetails = a.mediaDetails.copy(trackRevision = 2))
            val again = a.copy(mediaDetails = a.mediaDetails.copy(trackRevision = 3))
            val first = "[00:00]第一首歌词"
            val second = "[00:00]第二首歌词"
            val state = MusicLyrics()
            state.update(a, 100, 10, first)
            state.update(b, 110, 20, first)
            assertNull(state.line.value)
            state.update(b, 120, 30, second)
            state.update(b, 121, 31, first)
            assertEquals("第二首歌词", state.line.value?.forPlayer(b))
            state.update(again, 130, 40, second)
            assertNull(state.line.value)
            state.update(again, 140, 50, first)
            state.update(again, 141, 51)
            assertEquals("第一首歌词", state.line.value?.forPlayer(again))
            assertNull(state.line.value?.forPlayer(a))
            state.update(again.copy(mediaDetails = again.mediaDetails.copy(sessionRevision = 2)), 150, 60)
            assertNull(state.line.value)
        }
    }

    @Test fun kugouSameTitleAndArtistWithoutMediaIdCannotBorrowAnotherRecording() {
        val song = player.copy(packageName = KUGOU_PACKAGE, durationMs = 184000)
        for (recording in listOf(song.copy(album = "现场版"), song.copy(durationMs = 231000))) {
            val state = MusicLyrics()
            val next = recording.copy(mediaDetails = song.mediaDetails.copy(trackRevision = 2))
            state.update(song, 100, 10, "[00:00]旧版")
            state.update(next, 110, 20, "[00:00]旧版")
            assertNull(state.line.value)
            state.update(next, 120, 30, "[00:00]新版")
            assertEquals("新版", state.line.value?.forPlayer(next))
        }
    }

    @Test fun briefWholeBeforePositionResetIsKeptButNotShownAgainstOldClock() {
        val a = player.copy(packageName = NETEASE_PACKAGE, positionMs = 50000,
            positionAnchor = MediaPlaybackPositionAnchor(50000, 10, 1f))
        val b = a.copy(title = "下一首", mediaDetails = a.mediaDetails.copy(trackRevision = 2))
        lyrics.update(a, 100, 10, "[00:50]旧句")
        lyrics.update(b, 110, 20, "[00:00]开头\n[00:50]中段")
        lyrics.update(b, 111, 21)
        assertNull(lyrics.line.value)
        lyrics.update(b.copy(positionMs = 0, positionAnchor = MediaPlaybackPositionAnchor(0, 100, 1f)), 190, 100)
        assertEquals("开头", lyrics.line.value?.forPlayer(b))
    }

    @Test fun playerStatusIsNotALyricAndLateSeekCannotMoveTheNextSong() {
        val song = player.copy(packageName = NETEASE_PACKAGE, appLabel = "网易云音乐", available = true,
            durationMs = 180000, mediaDetails = player.mediaDetails.copy(canSeek = true))
        lyrics.update(song, 90, 0)
        post(notice.copy(player = NETEASE_PACKAGE, explicit = null, ticker = "网易云音乐正在播放"), song)
        assertNull(lyrics.line.value)
        assertEquals(90000L, song.lyricSeekPosition(1, 1, .5f))
        assertNull(song.lyricSeekPosition(2, 1, .5f))
        assertNull(song.lyricSeekPosition(1, 2, .5f))
        assertNull(song.lyricSeekPosition(1, 1, Float.NaN))
        assertNull(song.copy(mediaDetails = player.mediaDetails).lyricSeekPosition(1, 1, .5f))
    }

    @Test fun playbackBoundariesInvalidateBothKindsOfLyricsButOrdinaryProgressDoesNot() {
        val a = NowPlaying(playing = true, lyricRevision = 8, positionMs = 1000,
            positionAnchor = MediaPlaybackPositionAnchor(1000, 1000, 1f))
        assertEquals(8L, a.nextLyricRevision(a.copy(positionMs = 2000,
            positionAnchor = MediaPlaybackPositionAnchor(2000, 2000, 1f))))
        for (next in listOf(a.copy(playing = false), a.copy(positionMs = 4500,
            positionAnchor = MediaPlaybackPositionAnchor(4500, 2000, 1f)),
            a.copy(mediaDetails = MediaPlaybackDetails(trackRevision = 2)),
            a.copy(mediaDetails = MediaPlaybackDetails(sessionRevision = 2)))) {
            val revision = a.nextLyricRevision(next)
            assertEquals(9L, revision)
            assertNull(MusicLyric(0, 0, "old", 8).forPlayer(next.copy(lyricRevision = revision)))
        }
    }

    @Test fun qqWholeTrackFieldsIgnorePlainTextAndOversizedValues() {
        val text = "[ti:歌名]\r\n[00:00.00]第一句\r\n[00:01.750]第二句"
        val primary = "android.media.metadata.LYRIC"
        val backup = "ucar.media.metadata.LYRICS_WHOLE"
        assertEquals(text, sessionLrc(mapOf(primary to text)::get))
        assertEquals(text, sessionLrc(mapOf(primary to "当前句", backup to text)::get))
        assertNull(sessionLrc(mapOf(primary to text.repeat(2000))::get))
        assertNull(sessionLrc(mapOf(primary to "无时间信息")::get))
    }

    @Test fun sessionClockAdvancesAtLineBoundariesAndRepositionsAfterSeekWithoutNotification() {
        val doc = "[00:00.00]第一句\r\n[00:01.750]第二句\r\n[00:03]第三句"
        val first = player.copy(positionMs = 1000, positionAnchor = MediaPlaybackPositionAnchor(1000, 2000, 1.5f))
        lyrics.update(first, 100, 2000, doc)
        assertEquals("第一句", line())
        assertEquals(500L, lyrics.advance(first, 2000))
        // 498 ms at 1.5x advances 747 media milliseconds, exactly 3 ms short.
        assertEquals(2L, lyrics.advance(first, 2498))
        lyrics.advance(first, 2500)
        assertEquals("第二句", line())
        val pause = first.copy(playing = false, positionAnchor = null, lyricRevision = 1)
        lyrics.update(pause, 200, 3000)
        assertNull(lyrics.advance(first, 3001))
        assertNull(line())
        val sought = first.copy(positionMs = 3500, positionAnchor = MediaPlaybackPositionAnchor(3500, 4000, 1f),
            lyricRevision = 2)
        lyrics.update(sought, 300, 4000, doc)
        assertEquals("第三句", lyrics.line.value?.forPlayer(sought))
        assertNull(lyrics.advance(first, 4100))
        assertEquals("第三句", lyrics.line.value?.forPlayer(sought))
        lyrics.update(first.copy(lyricRevision = 3), 400, 4200, doc)
        assertEquals("第一句", lyrics.line.value?.text)
    }

    @Test fun qqExtrapolatedOldClockDoesNotSelectTheMiddleOfTheNextSong() {
        val a = player.copy(positionMs = 28909, positionAnchor = MediaPlaybackPositionAnchor(28909, 1000, 1f))
        lyrics.update(a, 1000, 1000, "[00:28]旧曲中段")
        val b = a.copy(title = "新歌", mediaDetails = a.mediaDetails.copy(trackRevision = 2))
        fun at(pos: Long, now: Long) {
            lyrics.update(b.copy(positionMs = pos, positionAnchor = MediaPlaybackPositionAnchor(pos, now, 1f)),
                now, now, "[00:00]开始\n[00:28]新曲中段")
        }
        at(28936, 1026)
        assertNull(lyrics.line.value)
        at(29340, 1430)
        assertNull(lyrics.line.value)
        at(4, 1661)
        assertEquals("开始", lyrics.line.value?.forPlayer(b))
    }

    @Test fun metadataMayPrecedePositionAndCarryOverAnOldLrc() {
        val doc = "[00:00.00]旧曲第一句"
        val a = player.copy(positionMs = 8000, positionAnchor = MediaPlaybackPositionAnchor(8000, 10, 1f))
        lyrics.update(a, 90, 10, doc)
        assertEquals("旧曲第一句", line())
        val b = a.copy(title = "另一首", mediaDetails = player.mediaDetails.copy(trackRevision = 2))
        lyrics.update(b, 100, 20, "[00:00]新曲开头\n[00:08]新曲中段")
        assertNull(lyrics.line.value)
        val started = b.copy(positionMs = 0, positionAnchor = MediaPlaybackPositionAnchor(0, 30, 1f))
        lyrics.update(started, 110, 30, doc)
        assertNull(lyrics.line.value)
        lyrics.update(started, 140, 60, "[00:00]新曲开头\n[00:08]新曲中段")
        assertEquals("新曲开头", lyrics.line.value?.forPlayer(started))
        assertNull(lyrics.advance(a, 110))
        lyrics.clear()
        assertNull(lyrics.advance(started, 120))
        assertNull(lyrics.line.value)
    }

    @Test fun notificationCannotReplaceSessionTimelineButWorksWhenPlayerHasNoLrc() {
        lyrics.update(player, 90, 0, "[00:00]媒体时间轴")
        post()
        lyrics.remove("key", 110)
        assertEquals("媒体时间轴", line())
        lyrics.update(player, 120, 30)
        assertNull(line())
        post(notice.copy(posted = 130))
        assertEquals("第一句", line())
    }

    @Test fun fiveLinesStayCenteredAcrossGapsSeeksAndTrackChanges() {
        val doc = "[00:00]甲\n[00:01]乙\n[00:02]\n[00:03]丙\n[00:04]丁\n[00:05]戊"
        fun window(at: Long): List<String>? {
            lyrics.update(player.copy(positionMs = at), 100, 10, doc)
            return lyrics.line.value?.lines
        }
        assertEquals(listOf("", "", "甲", "乙", "丙"), window(0))
        assertEquals(listOf("甲", "乙", "丙", "丁", "戊"), window(3200))
        assertEquals(listOf("丙", "丁", "戊", "", ""), window(5200))
        assertEquals(listOf("", "甲", "乙", "丙", "丁"), window(2400))
        assertTrue(lyrics.line.value!!.interlude)
        assertEquals(listOf("", "甲", "乙", "丙", "丁"), window(1100))
        val next = player.copy(title = "另一曲", mediaDetails = player.mediaDetails.copy(trackRevision = 2))
        lyrics.update(next, 200, 110, "[00:00]开头")
        assertEquals(listOf("", "", "开头", "", ""), lyrics.line.value?.lines)
        assertNull(line())
    }

    @Test fun longBreakKeepsTheWindowUntilTheExactNextCueButNotPastTheOutro() {
        for (breaks in listOf("", "[00:10]\n[00:35]\n")) {
            val state = MusicLyrics()
            val doc = "[00:00]甲\n[00:03]乙\n[00:06]丙\n${breaks}[01:00]丁\n[01:03]戊"
            val music = player.at(6_000, 100)
            state.update(music, 100, 100, doc)
            val sung = state.line.value!!
            assertFalse(sung.interlude)
            state.advance(music, 20_100)
            val gap = state.line.value!!
            assertTrue(gap.interlude)
            assertEquals(sung.lines, gap.lines)
            assertFalse(gap.follows(sung))
            assertEquals(1L, state.advance(music, 54_099))
            assertEquals(gap, state.line.value)
            state.advance(music, 54_100)
            val next = state.line.value!!
            assertEquals("丁", next.text)
            assertFalse(next.interlude)
            assertTrue(next.follows(gap))
            state.advance(music, 77_100)
            assertNull(state.line.value)
        }
    }

    @Test fun repeatScrollsOnceButChangingClocksAndLiveNoticesDoNotScroll() {
        val first = MusicLyric(1, 2, "重复", 3, atMs = 1000, nextMs = 3000)
        val second = first.copy(atMs = 3000, nextMs = 5000)
        assertTrue(second.follows(first))
        assertFalse(second.follows(second))
        assertFalse(second.copy(session = 2).follows(first))
        assertFalse(second.copy(track = 3).follows(first))
        assertFalse(second.copy(revision = 4).follows(first))
        assertFalse(first.follows(second))
        assertFalse(MusicLyric(1, 2, "更新", 3).follows(MusicLyric(1, 2, "实时", 3)))
    }

    @Test fun liveNoticeWithoutTimelineDoesNotInventSurroundingLines() {
        post()
        assertEquals(listOf("", "", "第一句", "", ""), lyrics.line.value?.lines)
    }

    @Test fun acceptsPrefixedLyricFieldsAndDedicatedTickersFromSupportedPlayersOnly() {
        for (key in listOf("vendor.music.synced_lyrics", "qq:LyRic", "lyric", "android.LRC", "foo.unsyncedLyrics"))
            assertTrue(key, LyricNotice.lyricKey(key))
        for (key in listOf("unrelatedLyrics", "android.text", "lyric.extra", "album")) assertFalse(LyricNotice.lyricKey(key))
        for ((pkg, name) in mapOf("com.tencent.qqmusic" to "QQ音乐", "com.netease.cloudmusic" to "网易云音乐",
            "com.kugou.android" to "酷狗音乐", KUGOU_LITE_PACKAGE to "酷狗概念版", "cn.kuwo.player" to "酷我音乐")) {
            val music = player.copy(packageName = pkg, appLabel = name)
            val source = notice.copy(player = pkg, title = name, token = null, explicit = null, ticker = "逐行显示")
            val state = MusicLyrics()
            state.update(music, 90, 0)
            state.post(music, "session", source, 100, 10)
            assertNull(state.line.value)
            state.post(music, "session", source.copy(dedicatedTicker = true), 100, 10)
            assertEquals("逐行显示", state.line.value?.forPlayer(music))
        }
        assertFalse(LyricNotice.supports("other"))
    }

    @Test fun liveTickerDoesNotEraseSyncedLyricsFromAnotherNotification() {
        post(notice.copy(explicit = "[00:00]同步第一句\n[00:20]同步第二句"))
        post(notice.copy(key = "live", posted = 110, explicit = "实时优先"))
        assertEquals("实时优先", line())
        lyrics.remove("live", 109)
        assertEquals("实时优先", line())
        lyrics.remove("live", 110)
        assertEquals("同步第一句", line())
        post(notice.copy(key = "live", posted = 120, explicit = "再来一句"))
        for (i in 1..20) lyrics.update(player.copy(positionMs = i * 1000L), 120L + i * 1000, 30L + i * 1000)
        assertEquals("同步第二句", line())
        lyrics.remove("key", 100)
        assertNull(line())
    }

    @Test fun onlyCurrentSessionCanStageAnEarlyTimedTrackForNextMetadata() {
        val next = player.copy(title = " B  曲 ", mediaDetails = player.mediaDetails.copy(trackRevision = 2))
        val early = notice.copy(title = "Ｂ 曲", explicit = "[00:00]提前的整曲")
        post(early)
        assertNull(line())
        lyrics.update(next, 500, 410)
        assertEquals("提前的整曲", lyrics.line.value?.forPlayer(next))
        lyrics.update(player, 550, 460)
        post(early.copy(posted = 560))
        lyrics.update(next, 2561, 2471)
        assertNull(lyrics.line.value)
        lyrics.update(player, 2600, 2510)
        post(early.copy(posted = 2700))
        lyrics.update(next.copy(mediaDetails = next.mediaDetails.copy(sessionRevision = 2)), 2800, 2710)
        assertNull(lyrics.line.value)
    }

    @Test fun briefTitlesInsideRealLyricsAreNotFilteredAsMetadata() {
        val music = player.copy(title = "我")
        post(notice.copy(title = "我", explicit = null, ticker = "我", body = "歌手 - 我"), music)
        assertNull(line())
        post(notice.copy(title = "我", explicit = null, body = "我正在听音乐"), music)
        assertEquals("我正在听音乐", line())
    }

    @Test fun onlyCurrentPlayerCanPublishAndMetadataIsNotALyric() {
        post(notice.copy(player = "other"))
        post(notice.copy(token = "other"))
        post(notice.copy(title = "另一首"))
        post(notice.copy(explicit = null, ticker = "歌名 - 歌手", body = "歌手 · 专辑"))
        post(notice.copy(explicit = "第一句\n第二句"))
        post(notice.copy(explicit = "https://example.invalid"))
        assertNull(line())
        post(notice.copy(explicit = null, ticker = "第一句", body = "歌手"))
        assertEquals("第一句", line())
        assertEquals("歌名", player.title)
    }

    @Test fun stalePostOrRemovalCannotReplaceTheLatestLine() {
        post()
        post(notice.copy(posted = 200, explicit = "第二句"))
        lyrics.remove("key", 100)
        lyrics.remove("other", 201)
        post(notice.copy(posted = 101))
        assertEquals("第二句", line())
        lyrics.remove("key", 200)
        post(notice.copy(posted = 200))
        assertNull(line())
    }

    @Test fun pauseSeekAndTrackOrControllerReplacementDiscardTheLine() {
        post()
        val next = player.copy(mediaDetails = player.mediaDetails.copy(trackRevision = 2))
        assertNull(lyrics.line.value?.forPlayer(next))
        lyrics.update(next, 120, 30)
        post(music = next, time = 125)
        assertNull(lyrics.line.value)
        lyrics.update(player, 130, 40)
        post(time = 135)
        assertNull(line())
        post(notice.copy(posted = 140))
        assertNotNull(line())
        lyrics.update(player.copy(playing = false), 150, 60)
        assertNull(line())
        lyrics.update(player, 160, 70)
        post(notice.copy(posted = 170))
        lyrics.update(player.copy(positionMs = 30_000), 180, 90)
        assertNull(line())
        post(notice.copy(posted = 190))
        lyrics.update(player.copy(mediaDetails = player.mediaDetails.copy(sessionRevision = 3)), 200, 110)
        assertNull(lyrics.line.value)
    }

    @Test fun elapsedExpiryIsNotExtendedByLateDeliveryOrWallClockJump() {
        post(time = 110)
        lyrics.update(player, 500_000, 20_009)
        assertEquals("第一句", line())
        lyrics.update(player, 500_001, 20_010)
        assertNull(line())
        post(notice.copy(posted = 201), time = 20_201)
        assertNull(line())
    }

    @Test fun syncedLyricsFollowPositionSeekAndRemovalWithoutLeakingToAnotherSong() {
        post(notice.copy(explicit = "[ar:歌手]\n[00:01.25]第一句\n[00:03]第二句\n[00:05.123]"))
        fun seek(ms: Long) = lyrics.update(player.copy(positionMs = ms), 150, 60)
        seek(1249)
        assertNull(line())
        seek(1250)
        assertEquals("第一句", line())
        seek(4000)
        assertEquals("第二句", line())
        seek(5123)
        assertNull(line())
        seek(1800)
        assertEquals("第一句", line())
        lyrics.remove("key", 100)
        seek(4000)
        assertNull(line())
        post(notice.copy(posted = 200, explicit = "[00:02]旧曲"))
        lyrics.update(player.copy(mediaDetails = player.mediaDetails.copy(trackRevision = 2)), 210, 120)
        seek(4000)
        assertNull(line())
    }

    @Test fun explicitLineWinsOverNoiseAndUntrustedOrMismatchedEventsAreIgnored() {
        post(notice.copy(token = null, title = "另一首"))
        post(notice.copy(explicit = null, body = "加载中…", ticker = "{\"field\":1}"))
        assertNull(line())
        post(notice.copy(explicit = "第一句", ticker = "第二句"))
        assertEquals("第一句", line())
        post(notice.copy(posted = 150, token = "different", explicit = "其他会话"))
        assertEquals("第一句", line())
    }
}
