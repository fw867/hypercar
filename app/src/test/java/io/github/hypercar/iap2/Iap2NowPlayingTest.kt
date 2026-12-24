package io.github.hypercar.iap2

import org.junit.Assert.*
import org.junit.Test

// Existing subscription and timing fixtures model either a v2 file session or no file session.
internal fun Iap2NowPlayingSession.poll(now: Long, maxPayload: Int, filesSupported: Boolean,
    wifi: Iap2NowPlayingSession.QueuedOutput? = null, allowFileData: Boolean = true) =
    poll(now, maxPayload, if (filesSupported) 2 else null, wifi, allowFileData = allowFileData)

class Iap2NowPlayingTest {
    @Test fun artworkSetupRequiresEnoughPayloadForTheNegotiatedFileVersion() {
        val cover = ByteArray(258) { it.toByte() }
        for ((version, limit) in listOf(1 to 9, 2 to 11, 0 to 12, 3 to 12, null to 12)) {
            val session = subscribed { Iap2NowPlaying(artwork = cover) }
            val output = session.poll(0, limit, version)
            assertNull(artId(controls(output).single().body))
            assertTrue(files(output).isEmpty())
        }
        val session = subscribed { Iap2NowPlaying(artwork = cover) }
        val setup = session.poll(0, 10, fileTransferVersion = 1)
        val id = artId(controls(setup).single().body)!!.toByte()
        assertArrayEquals(byteArrayOf(id, 4, 0, 0, 0, 0, 0, 0, 1, 2), files(setup).single())
        assertTrue(files(session.poll(1, 10, 1)).isEmpty())
        session.fileResponse(byteArrayOf(id, 1), 2)
        val chunks = (3L..20L).flatMap { files(session.poll(it, 10, 1)) }
        assertTrue(chunks.all { it.size <= 10 })
        assertEquals(0x80, chunks.first()[1].toInt() and 255)
        assertEquals(0x40, chunks.last()[1].toInt() and 255)
        assertArrayEquals(cover, chunks.fold(byteArrayOf()) { bytes, chunk -> bytes + chunk.copyOfRange(2, chunk.size) })
    }

    @Test fun artworkIsOnlySampledAfterARequestedFieldAndNegotiatedFileSession() {
        var artworkReads = 0
        val metadata = Iap2NowPlaying(title = "track", status = 1)
        val session = Iap2NowPlayingSession({ metadata }, artworkSnapshot = {
            artworkReads++
            metadata.copy(artwork = byteArrayOf(1, 2, 3))
        })
        session.authenticated()
        session.declareReceiveSupport(setOf(0x5001))
        session.handle(Iap2Csm.Frame(0x5000, Iap2Csm.group(0, Iap2Csm.param(1, byteArrayOf()))))
        session.poll(0, 1024, true)
        assertEquals(0, artworkReads)
        session.handle(Iap2Csm.Frame(0x5000, Iap2Csm.group(0, Iap2Csm.param(26, byteArrayOf()))))
        session.poll(100, 1024, false)
        assertEquals(0, artworkReads)
        val output = session.poll(500, 1024, true)
        assertEquals(1, artworkReads)
        assertTrue(output.any { it is Iap2NowPlayingSession.Output.File })
        session.handle(Iap2Csm.Frame(0x5002, byteArrayOf()))
        session.poll(1000, 1024, true)
        assertEquals(1, artworkReads)
        session.reset()
        session.poll(2000, 1024, true)
        assertEquals(1, artworkReads)
    }
    @Test fun seekCannotReviveWhenTheSameTrackReturnsOrTheSubscriptionRestarts() {
        var sample = Iap2NowPlaying(title = "one", canSeek = true,
            details = io.github.hypercar.carui.MediaPlaybackDetails(trackRevision = 1))
        val requests = mutableListOf<() -> Boolean>()
        val session = Iap2NowPlayingSession({ sample }, requestSeek = { _, _, current -> requests += current })
        session.authenticated()
        session.handle(Iap2Csm.Frame(0x5000, byteArrayOf()))
        session.handle(Iap2Csm.Frame(0x5003, Iap2Csm.u32(0, 1000)))
        assertTrue(requests.single()())
        sample = sample.copy(title = "two", details = sample.details.copy(trackRevision = 2))
        assertFalse(requests.single()())
        sample = sample.copy(title = "one", details = sample.details.copy(trackRevision = 3))
        assertFalse(requests.single()())
        session.handle(Iap2Csm.Frame(0x5003, Iap2Csm.u32(0, 2000)))
        assertTrue(requests.last()())
        session.reset()
        session.authenticated()
        session.handle(Iap2Csm.Frame(0x5000, byteArrayOf()))
        assertFalse(requests.last()())
    }
    @Test fun remoteSeekRequiresAuthenticationSubscriptionCapabilityAndTheSameTrack() {
        var sample = Iap2NowPlaying(title = "one", durationMs = 90000, canSeek = true)
        val requests = mutableListOf<Triple<Long, Iap2NowPlayingTrack, () -> Boolean>>()
        val session = Iap2NowPlayingSession({ sample }, requestSeek = { ms, track, current ->
            requests += Triple(ms, track, current)
        })
        val seek = Iap2Csm.Frame(0x5003, Iap2Csm.u32(0, 120000))
        session.handle(seek)
        assertEquals(0, requests.size)
        session.authenticated()
        session.handle(Iap2Csm.Frame(0x5000, byteArrayOf()))
        session.handle(seek)
        assertEquals(90000L, requests.single().first)
        assertTrue(requests.single().third())
        sample = sample.copy(title = "two")
        assertFalse(requests.single().third())
        for (body in listOf(Iap2Csm.u8(0, 1), Iap2Csm.u32(0, 1) + Iap2Csm.u32(0, 2),
            Iap2Csm.u32(1, 1), Iap2Csm.u32(0, 1) + Iap2Csm.u32(1, 1))) {
            session.handle(Iap2Csm.Frame(0x5003, body))
        }
        assertEquals(1, requests.size)
        sample = sample.copy(canSeek = false)
        session.handle(seek)
        assertEquals(1, requests.size)
    }

    @Test fun seekCannotReadAnUnavailablePlayerBeforeAuthenticationOrBreakTheSession() {
        var reads = 0
        val session = Iap2NowPlayingSession({
            reads++
            error("player disconnected")
        }, requestSeek = { _, _, _ -> fail("unavailable player") })
        val seek = Iap2Csm.Frame(0x5003, Iap2Csm.u32(0, 1000))
        assertTrue(session.handle(seek))
        assertEquals(0, reads)
        session.authenticated()
        session.handle(Iap2Csm.Frame(0x5000, byteArrayOf()))
        assertTrue(session.handle(seek))
        assertEquals(1, reads)
    }
    private class WifiFiles(val live: (() -> Iap2NowPlayingTrack)? = null) : Iap2NowPlayingSession.QueuedOutput {
        val setups = mutableListOf<Pair<ByteArray, (Long) -> Unit>>()
        val setupGuards = mutableListOf<() -> Boolean>()
        val setupMetadata = mutableListOf<ByteArray>()
        val setupDiscarded = mutableListOf<() -> Unit>()
        val cancellations = mutableListOf<Pair<ByteArray, ((Long) -> Unit)?>>()
        val data = mutableListOf<ByteArray>()
        val dataGuards = mutableListOf<() -> Boolean>()
        val dataDiscarded = mutableListOf<() -> Unit>()
        val dataWritten = mutableListOf<((Long) -> Unit)?>()
        var rejectFiles = false
        var rejectMetadata = false
        data class Metadata(val body: ByteArray, val canStart: () -> Boolean, val discard: () -> Unit, val written: (Long) -> Unit)
        val metadata = mutableListOf<Metadata>()

        override fun queueMetadata(metadata: ByteArray, progressOnly: Boolean, canStart: () -> Boolean,
            onDiscarded: () -> Unit, onWritten: (Long) -> Unit): Boolean {
            if (rejectMetadata) return false
            this.metadata += Metadata(metadata, canStart, onDiscarded, onWritten)
            return true
        }

        override fun queueSetup(metadata: ByteArray, setup: ByteArray, canStart: () -> Boolean,
            onDiscarded: () -> Unit, onWritten: (Long) -> Unit, onReferenceWritten: (Long) -> Unit): Boolean {
            setups += setup to onWritten
            setupGuards += canStart
            setupMetadata += metadata
            setupDiscarded += onDiscarded
            return true
        }

        override fun queueFile(bytes: ByteArray, onWritten: ((Long) -> Unit)?): Boolean {
            if (rejectFiles) return false
            cancellations += bytes to onWritten
            return true
        }

        override fun queueData(bytes: ByteArray, canStart: () -> Boolean, onDiscarded: () -> Unit,
            onWritten: ((Long) -> Unit)?): Boolean {
            if (rejectFiles) return false
            data += bytes
            dataGuards += canStart
            dataDiscarded += onDiscarded
            dataWritten += onWritten
            return true
        }

        override fun isCurrentTrack(track: Iap2NowPlayingTrack) = live == null || live.invoke() == track
    }

    @Test fun wifiLateMetadataAndArtworkCallbacksCannotConsumeNewlyRequestedDefaults() {
        for (cover in listOf(false, true)) for (written in listOf(false, true)) {
            val wifi = WifiFiles()
            val snapshot = Iap2NowPlaying(artwork = byteArrayOf(1))
            val session = Iap2NowPlayingSession({ snapshot })
            session.authenticated()
            val artwork = if (cover) Iap2Csm.group(0, Iap2Csm.param(26, byteArrayOf())) else byteArrayOf()
            fun start(vararg ids: Int) = session.handle(Iap2Csm.Frame(0x5000, artwork +
                Iap2Csm.group(1, *ids.map { Iap2Csm.param(it, byteArrayOf()) }.toTypedArray())))
            fun playback(body: ByteArray) = Iap2Csm.parseParams(
                Iap2Csm.parseParams(body).single { it.id == 1 }.value).map { it.id }
            start(5)
            session.poll(0, 2048, true, wifi)
            assertEquals(listOf(5), playback(if (cover) wifi.setupMetadata.single() else wifi.metadata.single().body))
            start(5, 6)
            if (cover) {
                assertFalse(wifi.setupGuards.single()())
                if (written) wifi.setups.single().second(1) else wifi.setupDiscarded.single()()
            } else {
                val old = wifi.metadata.single()
                assertFalse(old.canStart())
                if (written) old.written(1) else old.discard()
            }
            session.poll(2, 2048, true, wifi)
            if (cover && !written) {
                assertEquals(listOf(5, 6), playback(wifi.setupMetadata[1]))
                wifi.setups[1].second(3)
            } else {
                val fresh = wifi.metadata.last()
                assertEquals(listOf(5, 6), playback(fresh.body))
                fresh.written(3)
            }
            start(5, 6, 8)
            session.poll(4, 2048, true, wifi)
            assertEquals(listOf(8), playback(wifi.metadata.last().body))
        }
    }

    @Test fun trackReplacementDuringCoverRejectsQueuedLineChunksAndLateCallbacks() {
        var song = Iap2NowPlaying("same", "artist", status = 1, artwork = ByteArray(120), displayArtist = "old")
        val wifi = WifiFiles { song.track() }
        val session = subscribed { song }
        session.poll(0, 32, true, wifi)
        val old = wifi.setups.single().first[0]
        wifi.setups.single().second(1)
        session.fileResponse(byteArrayOf(old, 1), 2)
        session.poll(3, 32, true, wifi)
        wifi.dataWritten[0]!!(4)
        song = song.copy(displayArtist = "next line")
        session.poll(110, 32, true, wifi)
        val line = wifi.metadata.single()
        assertTrue(line.canStart())
        assertTrue(wifi.dataGuards[1]())
        song = song.copy(details = song.details.copy(trackRevision = 2), displayArtist = null,
            artwork = byteArrayOf(42))
        assertFalse(line.canStart())
        assertFalse(wifi.dataGuards[1]())
        line.discard()
        session.poll(220, 32, true, wifi)
        assertArrayEquals(byteArrayOf(old, 2), wifi.cancellations.single().first)
        wifi.cancellations.single().second!!(221)
        session.poll(222, 32, true, wifi)
        val fresh = wifi.setups.last().first[0]
        assertNotEquals(old, fresh)
        wifi.setups.last().second(223)
        wifi.dataWritten[1]!!(224)
        wifi.dataDiscarded[2]()
        wifi.dataDiscarded[3]()
        for (command in listOf(1, 2, 3, 5, 6)) {
            assertFalse(session.fileResponse(byteArrayOf(old, command.toByte()), 225))
        }
        session.fileResponse(byteArrayOf(fresh, 1), 226)
        session.poll(227, 32, true, wifi)
        assertTrue(wifi.dataGuards.last()())
        assertArrayEquals(byteArrayOf(fresh, 0xc0.toByte(), 42), wifi.data.last())
        assertEquals(2, wifi.setups.size)
    }

    @Test fun coverSurvivesPauseResumeAndSeekWhileQueuedOldClockIsDiscarded() {
        var song = Iap2NowPlaying("song", status = 1, artwork = ByteArray(512), lyricOwner = 5)
        val wifi = WifiFiles { song.track() }
        val session = Iap2NowPlayingSession({ song }, displayCurrent = { it.lyricRevision == song.lyricRevision })
        session.authenticated()
        session.handle(frame(0x5000))
        session.poll(0, 32, true, wifi)
        val id = wifi.setups.single().first[0]
        wifi.setups.single().second(1)
        session.fileResponse(byteArrayOf(id, 1), 2)
        session.poll(3, 32, true, wifi)
        for ((index, status) in listOf(2, 1).withIndex()) {
            song = song.copy(status = status, lyricRevision = song.lyricRevision + 1)
            val now = 200L * (index + 1)
            session.poll(now, 32, true, wifi)
            val update = wifi.metadata.last()
            assertNull(artId(update.body))
            update.written(now + 1)
        }
        session.poll(1500, 32, true, wifi)
        val clock = wifi.metadata.last()
        assertTrue(clock.canStart())
        song = song.copy(elapsedMs = 30000, lyricRevision = 3)
        assertFalse(clock.canStart())
        clock.discard()
        session.poll(1600, 32, true, wifi)
        assertArrayEquals(Iap2Csm.group(1, song.elapsedParameter()), wifi.metadata.last().body)
        assertTrue(wifi.metadata.last().canStart())
        assertTrue(wifi.dataGuards.all { it() })
        assertEquals(1, wifi.setups.size)
        assertTrue(wifi.cancellations.isEmpty())
    }

    @Test fun changingAndClearingLyricsDoesNotAdvertiseCoverAgain() {
        val wifi = WifiFiles()
        var song = Iap2NowPlaying("song", "artist", status = 1, artwork = byteArrayOf(1), displayArtist = "one")
        val session = Iap2NowPlayingSession({ song })
        session.authenticated()
        session.handle(Iap2Csm.Frame(0x5000, Iap2Csm.group(0,
            *intArrayOf(1, 12, 26).map { Iap2Csm.param(it, byteArrayOf()) }.toTypedArray())))
        session.poll(1, 2048, true, wifi)
        assertNotNull(artId(wifi.setupMetadata.single()))
        wifi.setups.single().second(2)
        for ((index, line) in listOf("two", null, "three").withIndex()) {
            song = song.copy(displayArtist = line, status = if (line == null) 2 else 1)
            val now = 200L * (index + 1)
            session.poll(now, 2048, true, wifi)
            val item = wifi.metadata[index]
            assertTrue(item.canStart())
            assertNull(artId(item.body))
            item.written(now + 1)
        }
        assertEquals(1, wifi.setups.size)
    }

    @Test fun queuedLyricIsRecheckedBeforeMetadataAndArtworkWrites() {
        for (cover in listOf(false, true)) {
            val wifi = WifiFiles()
            var valid = true
            var writes = 0
            val song = Iap2NowPlaying("song", "artist", status = 1, artwork = byteArrayOf(1), displayTitle = "line")
            val session = Iap2NowPlayingSession({ song }, onWrittenUpdate = { writes++ }, displayCurrent = { valid })
            session.authenticated()
            val fields = if (cover) intArrayOf(1, 26) else intArrayOf(1)
            session.handle(Iap2Csm.Frame(0x5000, Iap2Csm.group(0,
                *fields.map { Iap2Csm.param(it, byteArrayOf()) }.toTypedArray())))
            session.poll(1, 2048, true, wifi)
            val guard = if (cover) wifi.setupGuards.single() else wifi.metadata.single().canStart
            assertTrue(guard())
            valid = false
            assertFalse(guard())
            if (cover) wifi.setupDiscarded.single()() else wifi.metadata.single().discard()
            assertEquals(0, writes)
            valid = true
            session.poll(501, 2048, true, wifi)
            if (cover) wifi.setups.last().second(502) else wifi.metadata.last().written(502)
            assertEquals(1, writes)
        }
    }

    @Test fun instrumentCountsWrittenUpdatesAndRespectsSubscribedFields() {
        val wifi = WifiFiles()
        var starts = 0
        var writes = 0
        var sample = Iap2NowPlaying("song", "artist", status = 1)
        val session = Iap2NowPlayingSession({ sample }, onStart = { starts++ }, onWrittenUpdate = { writes++ })
        session.authenticated()
        session.poll(0, 2048, true, wifi)
        assertTrue(wifi.metadata.isEmpty())
        session.handle(Iap2Csm.Frame(0x5000, Iap2Csm.group(0, Iap2Csm.param(1, byteArrayOf()))))
        assertEquals(1, starts)
        session.poll(1, 2048, true, wifi)
        assertEquals(0, writes)
        wifi.metadata.single().written(2)
        assertEquals(1, writes)
        sample = sample.copy(displayTitle = "line", displayArtist = "song")
        session.poll(500, 2048, true, wifi)
        assertEquals(2, wifi.metadata.size)
        assertArrayEquals(Iap2Csm.group(0, Iap2Csm.string(1, "line")), wifi.metadata.last().body)
        wifi.metadata.last().written(501)
        assertEquals(2, writes)
    }

    @Test fun wifiTextRetriesAdmissionAndQueuedTextCannotOutliveItsSubscription() {
        val wifi = WifiFiles()
        val session = subscribed { Iap2NowPlaying(title = "same track", status = 1) }
        wifi.rejectMetadata = true
        session.poll(0, 2048, true, wifi)
        assertTrue(wifi.metadata.isEmpty())
        wifi.rejectMetadata = false
        session.poll(1, 2048, true, wifi)
        val previous = wifi.metadata.single()
        assertTrue(previous.canStart())
        session.handle(Iap2Csm.Frame(0x5000, byteArrayOf(0,8,0,1,0,4,0,0)))
        assertFalse(previous.canStart())
        previous.discard()
        session.poll(2, 2048, true, wifi)
        val current = wifi.metadata.last()
        assertEquals(listOf(1), Iap2Csm.parseParams(current.body).map { it.id })
        assertTrue(current.canStart())
        session.handle(frame(0x5002))
        assertFalse(current.canStart())
    }

    @Test fun withdrawnArtworkFieldInvalidatesAQueuedSetupBeforeItsFirstWrite() {
        val wifi = WifiFiles()
        val session = subscribed { Iap2NowPlaying(title = "same track", artwork = byteArrayOf(1)) }
        session.poll(0, 2048, true, wifi)
        assertTrue(wifi.setupGuards.single()())
        session.handle(Iap2Csm.Frame(0x5000, byteArrayOf(0,8,0,0,0,4,0,1)))
        assertFalse(wifi.setupGuards.single()())
    }

    @Test fun missingCoverAfterARealCoverCreatesOneExplicitEmptyTransferWithANewId() {
        val wifi = WifiFiles()
        var state = Iap2NowPlaying(title = "covered", artwork = byteArrayOf(1))
        val session = subscribed { state }
        session.poll(0, 2048, true, wifi)
        val first = wifi.setups.single()
        first.second(1)
        session.fileResponse(byteArrayOf(first.first[0], 1), 2)
        session.poll(3, 2048, true, wifi)
        wifi.dataWritten.single()?.invoke(3)
        session.fileResponse(byteArrayOf(first.first[0], 5), 4)
        state = state.copy(title = "uncovered", artwork = null, artworkPending = true)
        session.poll(100, 2048, true, wifi)
        assertEquals(1, wifi.setups.size)
        wifi.metadata.single().written(100)
        state = state.copy(artworkPending = false)
        session.poll(200, 2048, true, wifi)
        val (empty, wroteSetup) = wifi.setups.last()
        assertEquals(2, wifi.setups.size)
        assertNotEquals(first.first[0], empty[0])
        assertEquals(empty[0].toInt() and 255, artId(wifi.setupMetadata.last()))
        assertArrayEquals(byteArrayOf(empty[0], 4, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2), empty)
        wroteSetup(201)
        session.fileResponse(byteArrayOf(empty[0], 1), 202)
        session.poll(203, 2048, true, wifi)
        assertArrayEquals(byteArrayOf(empty[0], 0xc0.toByte()), wifi.data.last())
        wifi.dataWritten.last()?.invoke(204)
        session.fileResponse(byteArrayOf(empty[0], 5), 205)
        session.poll(1_000, 2048, true, wifi)
        assertEquals(2, wifi.setups.size)
    }

    @Test fun finalChunkHasIndependentWriteAndSuccessDeadlines() {
        val wifi = WifiFiles()
        val state = Iap2NowPlaying(title = "cover", artwork = byteArrayOf(1))
        val session = subscribed { state }
        session.poll(0, 2048, true, wifi)
        val (setup, wroteSetup) = wifi.setups.single()
        wroteSetup(1)
        session.fileResponse(byteArrayOf(setup[0], 1), 2)
        session.poll(3, 2048, true, wifi)
        session.poll(6_000, 2048, true, wifi)
        assertTrue(wifi.cancellations.isEmpty())
        wifi.dataWritten.single()!!.invoke(6_001)
        session.fileResponse(byteArrayOf(setup[0], 5), 10_999)
        assertFalse(session.hasFileWork)
    }

    @Test fun wifiArtworkPauseRevokesUnwrittenDataAndResumesAtTheWrittenOffset() {
        val cover = ByteArray(95) { it.toByte() }
        val wifi = WifiFiles()
        val session = subscribed { Iap2NowPlaying(title = "cover", artwork = cover) }
        session.poll(0, 32, true, wifi)
        val (setup, wroteSetup) = wifi.setups.single()
        val id = setup[0]
        wroteSetup(1)
        session.fileResponse(byteArrayOf(id, 1), 2)
        session.poll(3, 32, true, wifi)
        wifi.dataWritten[0]!!.invoke(3)
        session.fileResponse(byteArrayOf(id, 3), 4)
        assertFalse(wifi.dataGuards[1]())
        wifi.dataDiscarded[1]()
        session.poll(4, 32, true, wifi)
        assertArrayEquals(byteArrayOf(id, 3), wifi.data[2])
        session.fileResponse(byteArrayOf(id, 1), 5)
        session.poll(5, 32, true, wifi)
        assertEquals(3, wifi.data.size)
        wifi.dataWritten[2]!!.invoke(5)
        session.poll(6, 32, true, wifi)
        assertArrayEquals(byteArrayOf(id, 0) + cover.copyOfRange(30, 60), wifi.data[3])
        assertEquals(1, wifi.setups.size)
    }

    @Test fun wifiControlGapResumesAfterTheLastChunkThatActuallyFinished() {
        val cover = ByteArray(95) { it.toByte() }
        val wifi = WifiFiles()
        val session = subscribed { Iap2NowPlaying(title = "cover", artwork = cover) }
        session.poll(0, 32, true, wifi)
        val (setup, written) = wifi.setups.single()
        written(1)
        session.fileResponse(byteArrayOf(setup[0], 1), 2)
        session.poll(3, 32, true, wifi)
        assertTrue(wifi.dataGuards[0]())
        session.holdQueuedFileData()
        assertFalse(wifi.dataGuards[1]())
        wifi.dataDiscarded[1]()
        wifi.dataWritten[0]!!.invoke(4)
        session.poll(5, 32, true, wifi, allowFileData = false)
        assertEquals(2, wifi.data.size)
        session.poll(6, 32, true, wifi)
        assertArrayEquals(byteArrayOf(setup[0], 0) + cover.copyOfRange(30, 60), wifi.data[2])
        assertTrue(wifi.cancellations.isEmpty())
    }

    @Test fun bluetoothArtworkPauseRetainsTheTransferUntilItResumes() {
        val cover = ByteArray(25) { it.toByte() }
        val session = subscribed { Iap2NowPlaying(title = "cover", artwork = cover) }
        val id = files(session.poll(0, 12, true)).single()[0]
        session.fileResponse(byteArrayOf(id, 1), 1)
        assertEquals(2, files(session.poll(2, 12, true)).size)
        session.fileResponse(byteArrayOf(id, 3), 3)
        assertArrayEquals(byteArrayOf(id, 3), files(session.poll(3, 12, true)).single())
        assertTrue(files(session.poll(4, 12, true)).isEmpty())
        session.fileResponse(byteArrayOf(id, 1), 5)
        assertArrayEquals(byteArrayOf(id, 0x40) + cover.copyOfRange(20, 25), files(session.poll(5, 12, true)).single())
    }

    @Test fun duplicateArtworkPauseDoesNotExtendItsResumeDeadline() {
        val cover = ByteArray(25)
        val session = subscribed { Iap2NowPlaying(title = "cover", artwork = cover) }
        val id = files(session.poll(0, 12, true)).single()[0]
        session.fileResponse(byteArrayOf(id, 1), 1)
        session.poll(2, 12, true)
        session.fileResponse(byteArrayOf(id, 3), 3)
        session.poll(3, 12, true)
        session.fileResponse(byteArrayOf(id, 3), 5_002)
        assertTrue(files(session.poll(5_002, 12, true)).isEmpty())
        assertArrayEquals(byteArrayOf(id, 2), files(session.poll(5_003, 12, true)).single())
        assertFalse(session.hasFileWork)
    }

    @Test fun wifiArtworkResumeDeadlineStartsWhenPauseAcknowledgementIsWritten() {
        val cover = ByteArray(95)
        val wifi = WifiFiles()
        val session = subscribed { Iap2NowPlaying(title = "cover", artwork = cover) }
        session.poll(0, 32, true, wifi)
        val (setup, wroteSetup) = wifi.setups.single()
        val id = setup[0]
        wroteSetup(1)
        session.fileResponse(byteArrayOf(id, 1), 2)
        session.poll(3, 32, true, wifi)
        wifi.dataWritten[0]!!.invoke(3)
        session.fileResponse(byteArrayOf(id, 3), 4)
        wifi.dataDiscarded[1]()
        session.poll(4, 32, true, wifi)
        assertArrayEquals(byteArrayOf(id, 3), wifi.data[2])
        session.poll(6_000, 32, true, wifi)
        assertTrue(wifi.cancellations.isEmpty())
        wifi.dataWritten[2]!!.invoke(6_001)
        session.fileResponse(byteArrayOf(id, 1), 11_000)
        session.poll(11_000, 32, true, wifi)
        assertEquals(5, wifi.data.size)
    }

    @Test fun withdrawingNowPlayingCancelsUnstartedPauseAndRejectsACompletedOldPauseCallback() {
        for (started in listOf(false, true)) {
            val cover = ByteArray(95)
            val wifi = WifiFiles()
            val session = Iap2NowPlayingSession({ Iap2NowPlaying(title = "cover", artwork = cover) })
            session.declareReceiveSupport(setOf(0x5001))
            session.authenticated()
            session.handle(frame(0x5000))
            session.poll(0, 32, true, wifi)
            val (setup, wroteSetup) = wifi.setups.single()
            val id = setup[0]
            wroteSetup(1)
            session.fileResponse(byteArrayOf(id, 1), 2)
            session.poll(3, 32, true, wifi)
            wifi.dataWritten[0]!!.invoke(3)
            session.fileResponse(byteArrayOf(id, 3), 4)
            wifi.dataDiscarded[1]()
            session.poll(4, 32, true, wifi)
            assertArrayEquals(byteArrayOf(id, 3), wifi.data.getOrNull(2))
            assertTrue(wifi.dataGuards[2]())

            session.declareReceiveSupport(setOf(0x4e09))
            assertFalse(wifi.dataGuards[2]())
            if (started) wifi.dataWritten[2]!!.invoke(5) else wifi.dataDiscarded[2]()
            session.poll(5, 32, true, wifi)
            val (cancel, wroteCancel) = wifi.cancellations.single()
            assertArrayEquals(byteArrayOf(id, 2), cancel)
            wroteCancel!!.invoke(6)
            session.fileResponse(byteArrayOf(id, 1), 7)
            session.poll(7, 32, true, wifi)
            assertEquals(3, wifi.data.size)
            assertFalse(session.hasFileWork)
        }
    }

    @Test fun cancelArrivingDuringTheFinalWriteIsHonoredEvenIfProcessedAfterCompletion() {
        val wifi = WifiFiles()
        val cover = byteArrayOf(1)
        val session = subscribed { Iap2NowPlaying(title = "cover", artwork = cover) }
        session.poll(0, 32, true, wifi)
        val (setup, wroteSetup) = wifi.setups.single()
        val id = setup[0]
        wroteSetup(1)
        session.fileResponse(byteArrayOf(id, 1), 2)
        session.poll(3, 32, true, wifi)
        wifi.dataWritten.single()!!.invoke(10)
        session.fileResponse(byteArrayOf(id, 5), now = 11, arrivedAt = 9)
        assertTrue(session.hasFileWork)
        session.fileResponse(byteArrayOf(id, 2), now = 12, arrivedAt = 9)
        assertFalse(session.hasFileWork)
        session.poll(5_011, 32, true, wifi)
        assertTrue(wifi.cancellations.isEmpty())
    }

    @Test fun wifiArtworkTimeoutStartsAtSetupWriteAndRetriesSameImageOnceAfterCancelWrites() {
        val wifi = WifiFiles()
        val state = Iap2NowPlaying(title = "cover", artwork = byteArrayOf(7, 8))
        val session = Iap2NowPlayingSession({ state })
        session.authenticated()
        session.handle(Iap2Csm.Frame(0x5000, byteArrayOf()))
        session.poll(0, 2048, true, wifi)
        session.poll(6_000, 2048, true, wifi)
        assertEquals(1, wifi.setups.size)
        assertTrue(wifi.cancellations.isEmpty())
        val first = wifi.setups.single()
        first.second(6_000)
        wifi.rejectFiles = true
        session.poll(11_001, 2048, true, wifi)
        assertTrue(wifi.cancellations.isEmpty())
        wifi.rejectFiles = false
        session.poll(11_002, 2048, true, wifi)
        assertArrayEquals(byteArrayOf(first.first[0], 2), wifi.cancellations.single().first)
        session.poll(11_200, 2048, true, wifi)
        assertEquals(1, wifi.setups.size)
        wifi.cancellations.single().second!!.invoke(11_200)
        session.poll(11_201, 2048, true, wifi)
        val retry = wifi.setups.last()
        assertEquals(2, wifi.setups.size)
        assertNotEquals(first.first[0], retry.first[0])
        retry.second(11_201)
        session.poll(16_202, 2048, true, wifi)
        wifi.cancellations.last().second!!.invoke(16_202)
        session.poll(16_403, 2048, true, wifi)
        assertEquals(2, wifi.setups.size)
    }

    @Test fun wifiArtworkDataRetriesAtTheSameOffsetWhenAdmissionFails() {
        val wifi = WifiFiles()
        val session = Iap2NowPlayingSession({ Iap2NowPlaying(title = "cover", artwork = byteArrayOf(7, 8)) })
        session.authenticated()
        session.handle(Iap2Csm.Frame(0x5000, byteArrayOf()))
        session.poll(0, 2048, true, wifi)
        val setup = wifi.setups.single()
        setup.second(1)
        session.fileResponse(byteArrayOf(setup.first[0], 1), 2)
        wifi.rejectFiles = true
        session.poll(3, 2048, true, wifi)
        assertTrue(wifi.data.isEmpty())
        wifi.rejectFiles = false
        session.poll(4, 2048, true, wifi)
        assertArrayEquals(byteArrayOf(setup.first[0], 0xc0.toByte(), 7, 8), wifi.data.single())
    }

    @Test fun bothEmptyHandshakeTimeoutsReleaseRealCoverAndIgnoreLateOldReplies() {
        for (started in listOf(false,true)) {
            var state=Iap2NowPlaying(artwork=byteArrayOf(7,8))
            val session=initializing { state }
            session.poll(0,2048,true)
            if (started) {
                session.fileResponse(byteArrayOf(0x80.toByte(),1),1)
                assertArrayEquals(byteArrayOf(0x80.toByte(),0xc0.toByte()),files(session.poll(2,2048,true)).single())
            }
            val expired=session.poll(5002,2048,true)
            assertArrayEquals(byteArrayOf(0x80.toByte(),2),files(expired).first())
            assertEquals(0x81,artId(controls(expired).single().body))
            for (command in listOf(1,5)) session.fileResponse(byteArrayOf(0x80.toByte(),command.toByte()),5003)
            assertTrue(session.hasFileWork)
            assertTrue(session.poll(5004,2048,true).isEmpty())
            session.fileResponse(byteArrayOf(0x81.toByte(),1),5005)
            assertArrayEquals(byteArrayOf(0x81.toByte(),0xc0.toByte(),7,8),files(session.poll(5006,2048,true)).single())
            session.fileResponse(byteArrayOf(0x81.toByte(),5),5007)
            assertFalse(session.hasFileWork)
            state=state.copy(artwork=byteArrayOf(9))
            assertEquals(0x82,artId(controls(session.poll(5200,2048,true)).single().body))
        }
    }

    @Test fun stopBeforeOrAfterEmptyStartDoesNotRestartInitializationWithinSameAuthentication() {
        for (started in listOf(false,true)) {
            val session=initializing { Iap2NowPlaying(artwork=byteArrayOf(4)) }
            session.poll(0,2048,true)
            if (started) {
                session.fileResponse(byteArrayOf(0x80.toByte(),1),1)
                session.poll(2,2048,true)
            }
            session.handle(frame(0x5002))
            assertArrayEquals(byteArrayOf(0x80.toByte(),2),files(session.poll(3,2048,true)).single())
            for (command in listOf(1,5)) session.fileResponse(byteArrayOf(0x80.toByte(),command.toByte()),4)
            assertTrue(session.poll(6000,2048,true).isEmpty())
            session.handle(frame(0x5000))
            val out=session.poll(6001,2048,true)
            assertArrayEquals(byteArrayOf(0x81.toByte(),4,0,0,0,0,0,0,0,1,0,2),files(out).single())
        }
    }

    @Test fun reauthenticationCreatesOneNewEmptyTransactionWithDistinctId() {
        val session=initializing()
        session.poll(0,2048,true)
        session.reset()
        for (command in listOf(1,5)) session.fileResponse(byteArrayOf(0x80.toByte(),command.toByte()),1)
        assertTrue(session.poll(2,2048,true).isEmpty())
        session.authenticated()
        assertTrue(session.poll(3,2048,true).isEmpty()) // A fresh subscription is still required.
        session.handle(frame(0x5000))
        assertEquals(0x81,artId(controls(session.poll(4,2048,true)).single().body))
        for (command in listOf(1,5)) session.fileResponse(byteArrayOf(0x80.toByte(),command.toByte()),5)
        assertTrue(session.poll(6,2048,true).isEmpty())
        assertTrue(session.hasFileWork)
        session.handle(frame(0x5000))
        assertTrue(files(session.poll(7,2048,true)).isEmpty())
        session.fileResponse(byteArrayOf(0x81.toByte(),1),8)
        assertArrayEquals(byteArrayOf(0x81.toByte(),0xc0.toByte()),files(session.poll(9,2048,true)).single())
    }

    private fun initializing(provider: () -> Iap2NowPlaying = { Iap2NowPlaying() }) =
        Iap2NowPlayingSession(provider, initializeArtworkWithEmptyFile = true).also {
            it.authenticated(); it.handle(frame(0x5000))
        }

    @Test fun emptyInitializationKeepsMetadataLiveAndThenTransfersLatestRealArtwork() {
        var state = Iap2NowPlaying(title="first", status=1, artwork=byteArrayOf(1))
        val session = initializing { state }
        val first = session.poll(0,2048,true)
        assertTrue(first.first() is Iap2NowPlayingSession.Output.Control)
        assertArrayEquals(state.body(0x80), controls(first).single().body) // Other fields unchanged.
        assertArrayEquals(byteArrayOf(0x80.toByte(),4,0,0,0,0,0,0,0,0,0,2),files(first).single())
        state = state.copy(title="latest", artwork=byteArrayOf(2,3))
        val changed = session.poll(100,2048,true)
        assertArrayEquals(state.body(0x80), controls(changed).single().body)
        assertTrue(files(changed).isEmpty())
        session.handle(frame(0x5000)) // Repeated subscription cannot restart the empty transaction.
        assertTrue(files(session.poll(101,2048,true)).isEmpty())
        session.fileResponse(byteArrayOf(0x81.toByte(),1),102)
        assertTrue(files(session.poll(103,2048,true)).isEmpty())
        session.fileResponse(byteArrayOf(0x80.toByte(),1),104)
        assertArrayEquals(byteArrayOf(0x80.toByte(),0xc0.toByte()),files(session.poll(105,2048,true)).single())
        session.fileResponse(byteArrayOf(0x80.toByte(),1),106)
        assertTrue(files(session.poll(107,2048,true)).isEmpty())
        session.fileResponse(byteArrayOf(0x80.toByte(),5),108)
        val real = session.poll(201,2048,true)
        assertEquals(0x81,artId(controls(real).single().body))
        assertArrayEquals(byteArrayOf(0x81.toByte(),4,0,0,0,0,0,0,0,2,0,2),files(real).single())
        session.fileResponse(byteArrayOf(0x80.toByte(),5),202)
        assertTrue(session.hasFileWork)
        session.fileResponse(byteArrayOf(0x81.toByte(),1),203)
        assertArrayEquals(byteArrayOf(0x81.toByte(),0xc0.toByte(),2,3),files(session.poll(204,2048,true)).single())
    }

    @Test fun emptyInitializationCompletesWithoutAnImageAndDoesNotRepeat() {
        var state = Iap2NowPlaying()
        val session = initializing { state }
        session.poll(0,2048,true)
        session.fileResponse(byteArrayOf(0x80.toByte(),1),1)
        assertArrayEquals(byteArrayOf(0x80.toByte(),0xc0.toByte()), files(session.poll(2,2048,true)).single())
        session.fileResponse(byteArrayOf(0x80.toByte(),5),3)
        assertFalse(session.hasFileWork)
        assertTrue(session.poll(6000,2048,true).isEmpty())
        state = state.copy(artwork=byteArrayOf(7))
        val real = session.poll(6100,2048,true)
        assertEquals(0x81,artId(controls(real).single().body))
        assertEquals(1,files(real).single()[9].toInt())
    }

    @Test fun emptyInitializationRequiresAuthenticationArtworkSubscriptionAndFileCapacity() {
        val session = Iap2NowPlayingSession(initializeArtworkWithEmptyFile=true)
        session.handle(frame(0x5000))
        assertTrue(session.poll(0,2048,true).isEmpty())
        session.authenticated()
        for ((time,capacity,supported) in listOf(Triple(1L,2048,false),Triple(101L,11,true))) {
            val out=session.poll(time,capacity,supported)
            assertTrue(files(out).isEmpty())
            controls(out).forEach { assertNull(artId(it.body)) }
        }
        session.handle(Iap2Csm.Frame(0x5000,Iap2Csm.group(0,Iap2Csm.param(1,byteArrayOf()))))
        assertTrue(files(session.poll(202,2048,true)).isEmpty())
        session.handle(Iap2Csm.Frame(0x5000,Iap2Csm.group(0,Iap2Csm.param(26,byteArrayOf()))))
        val out=session.poll(203,2048,true)
        assertArrayEquals(Iap2Csm.group(0,Iap2Csm.u8(26,0x80)),controls(out).single().body)
        assertEquals(0,files(out).single()[9].toInt())
    }

    @Test fun emptyInitializationTimeoutOrRejectionDoesNotBlockRealArtworkOrRetryEmpty() {
        for (rejection in listOf(false,true)) {
            val session=initializing { Iap2NowPlaying(title="keep",artwork=byteArrayOf(4)) }
            session.poll(0,2048,true)
            if (rejection) session.fileResponse(byteArrayOf(0x80.toByte(),6),1)
            val out=session.poll(5000,2048,true)
            assertEquals(0x81,artId(controls(out).single().body))
            val packets=files(out)
            if (!rejection) assertArrayEquals(byteArrayOf(0x80.toByte(),2),packets.first())
            assertArrayEquals(byteArrayOf(0x81.toByte(),4,0,0,0,0,0,0,0,1,0,2),packets.last())
            session.fileResponse(byteArrayOf(0x80.toByte(),1),5001)
            assertTrue(files(session.poll(5002,2048,true)).isEmpty())
        }
    }

    @Test fun stoppingCancelsEmptyInitializationAndNewAuthenticationUsesFreshId() {
        val session=initializing()
        session.poll(0,2048,true)
        session.handle(frame(0x5002))
        assertArrayEquals(byteArrayOf(0x80.toByte(),2),files(session.poll(1,2048,true)).single())
        session.fileResponse(byteArrayOf(0x80.toByte(),1),2)
        assertTrue(session.poll(3,2048,true).isEmpty())
        session.handle(frame(0x5000))
        assertTrue(files(session.poll(4,2048,true)).isEmpty()) // Only once per authenticated link.
        session.reset();session.authenticated();session.handle(frame(0x5000))
        val fresh=session.poll(5,2048,true)
        assertEquals(0x81,artId(controls(fresh).single().body))
        session.fileResponse(byteArrayOf(0x80.toByte(),1),6)
        assertTrue(files(session.poll(7,2048,true)).isEmpty())
        assertTrue(session.hasFileWork)
    }

    @Test fun bmwExplicitSubscriptionUsesPlayerMetadataAndFixedPointSpeed() {
        val details = io.github.hypercar.carui.MediaPlaybackDetails(itemId = 0x0102030405060708,
            trackNumber = 4, trackCount = 15, discNumber = 2, genre = "Jazz", composer = "A",
            liked = true, queueIndex = 3, queueCount = 8, speed = 1.25f)
        val session = Iap2NowPlayingSession({ Iap2NowPlaying(details = details) })
        session.authenticated()
        fun group(id: Int, vararg ids: Int) = Iap2Csm.group(id, *ids.map { Iap2Csm.param(it, byteArrayOf()) }.toTypedArray())
        session.handle(Iap2Csm.Frame(0x5000, group(0, 0, 7, 8, 9, 10, 16, 18, 21, 22, 23, 24, 27) +
            group(1, 2, 3, 12) + group(2, 0, 1, 6)))
        val expected = Iap2Csm.group(0, Iap2Csm.u64(0, 0x0102030405060708), Iap2Csm.u16(7, 4),
            Iap2Csm.u16(8, 15), Iap2Csm.u16(9, 2), Iap2Csm.string(16, "Jazz"), Iap2Csm.string(18, "A"),
            Iap2Csm.u8(21, 0), Iap2Csm.u8(22, 0), Iap2Csm.u8(23, 1),
            Iap2Csm.u16(10, 0), Iap2Csm.u8(24, 0), Iap2Csm.u16(27, 0)) +
            Iap2Csm.group(1, Iap2Csm.u32(2, 3), Iap2Csm.u32(3, 8), Iap2Csm.u16(12, 125))
        assertArrayEquals(expected, controls(session.poll(0, 2048, true)).single().body)
    }
    @Test fun explicitSpeedReportsUnknownWhenPlayerProvidesNoSpeed() {
        val session = Iap2NowPlayingSession({ Iap2NowPlaying(status = 2) })
        session.authenticated()
        session.handle(Iap2Csm.Frame(0x5000, Iap2Csm.group(1, Iap2Csm.param(12, byteArrayOf()))))
        assertArrayEquals(Iap2Csm.group(1, Iap2Csm.u16(12, 0)), controls(session.poll(0, 2048, false)).single().body)
    }
    @Test fun explicitPlaybackCapabilitiesAndBundleUseOnlyRequestedRealFields() {
        val logs = mutableListOf<String>()
        var state = Iap2NowPlaying(title="private-title", appBundleId="com.example.player")
        val session = Iap2NowPlayingSession({ state }, logs::add)
        session.authenticated()
        session.handle(Iap2Csm.Frame(0x5000, Iap2Csm.param(1,
            Iap2Csm.param(13, byteArrayOf()) + Iap2Csm.param(14, byteArrayOf()) +
                Iap2Csm.param(16, byteArrayOf()) + Iap2Csm.param(99, byteArrayOf()))))
        fun playback(now: Long) = Iap2Csm.parseParams(Iap2Csm.parseParams(
            controls(session.poll(now,2048,true)).single().body).single().value).associateBy { it.id }
        val fields = playback(0)
        assertEquals(setOf(13,14,16), fields.keys)
        assertArrayEquals(byteArrayOf(0), fields.getValue(13).value)
        assertArrayEquals(byteArrayOf(0), fields.getValue(14).value)
        assertEquals("com.example.player", fields.getValue(16).asStringOrNull())
        assertTrue(logs.any { "unsupported" in it && "99" in it })
        assertFalse(logs.any { "private-title" in it || "com.example.player" in it })
        state = state.copy(appBundleId="com.example.other")
        assertEquals("com.example.other", playback(1500).getValue(16).asStringOrNull())
    }

    @Test fun newPlaybackFieldsStayAbsentFromLegacyAndUnrequestedSubscriptions() {
        val state = Iap2NowPlaying(appBundleId="com.example.player")
        fun fields(session: Iap2NowPlayingSession) = Iap2Csm.parseParams(Iap2Csm.parseParams(
            controls(session.poll(0,2048,true)).single().body).first { it.id == 1 }.value).map { it.id }
        assertEquals(listOf(0,1,7), fields(subscribed { state }))
        val explicit = Iap2NowPlayingSession({ state }).also { it.authenticated() }
        explicit.handle(Iap2Csm.Frame(0x5000, Iap2Csm.param(1, Iap2Csm.param(0,byteArrayOf()))))
        assertEquals(listOf(0), fields(explicit))
        val unknown = Iap2NowPlayingSession({ state }).also { it.authenticated() }
        unknown.handle(Iap2Csm.Frame(0x5000, Iap2Csm.param(1, Iap2Csm.param(99,byteArrayOf()))))
        assertTrue(unknown.poll(0,2048,true).isEmpty())
    }

    @Test fun explicitSubscriptionEmitsOnlyRequestedSupportedFields() {
        val session = Iap2NowPlayingSession({ Iap2NowPlaying(title="track", artist="artist", status=1) })
        session.authenticated()
        // Independent wire fixture: group 0/title and group 1/status; both request flags are empty.
        session.handle(Iap2Csm.Frame(0x5000, byteArrayOf(0,8,0,0,0,4,0,1,0,8,0,1,0,4,0,0)))
        val groups = Iap2Csm.parseParams(controls(session.poll(0,2048,true)).single().body)
        assertEquals(listOf(0,1), groups.map { it.id })
        assertEquals(listOf(1), Iap2Csm.parseParams(groups[0].value).map { it.id })
        assertEquals(listOf(0), Iap2Csm.parseParams(groups[1].value).map { it.id })
        assertTrue(session.poll(6000,2048,true).isEmpty()) // No elapsed-time subscription.
    }

    @Test fun subscriptionWithoutArtworkDoesNotStartFileTransfer() {
        val session = Iap2NowPlayingSession({ Iap2NowPlaying(title="track", artwork=byteArrayOf(1,2,3)) })
        session.authenticated()
        session.handle(Iap2Csm.Frame(0x5000, byteArrayOf(0,8,0,0,0,4,0,1)))
        val output = session.poll(0,2048,true)
        assertNull(artId(controls(output).single().body))
        assertTrue(files(output).isEmpty())
        assertFalse(session.hasFileWork)
    }

    @Test fun malformedSubscriptionDoesNotEnableUpdatesOrReplaceAnExistingSelection() {
        val session = Iap2NowPlayingSession()
        session.authenticated()
        session.handle(Iap2Csm.Frame(0x5000, byteArrayOf(0,8,0,0,0,5,0,1)))
        assertTrue(session.poll(0,2048,true).isEmpty())
        session.handle(Iap2Csm.Frame(0x5000, byteArrayOf(0,8,0,1,0,4,0,0)))
        val first = controls(session.poll(1,2048,true)).single().body
        session.handle(Iap2Csm.Frame(0x5000, byteArrayOf(0,8,0,0,0,4,0,1,0)))
        assertTrue(session.poll(2,2048,true).isEmpty())
        assertEquals(listOf(1), Iap2Csm.parseParams(first).map { it.id })
    }

    @Test fun resubscriptionCancelsArtworkWhenItIsNoLongerRequested() {
        val session = subscribed { Iap2NowPlaying(artwork=byteArrayOf(1)) }
        val id = artId(controls(session.poll(0,2048,true)).single().body)!!
        session.handle(Iap2Csm.Frame(0x5000, byteArrayOf(0,8,0,1,0,4,0,0)))
        val output = session.poll(1,2048,true)
        assertEquals(listOf(1), Iap2Csm.parseParams(controls(output).single().body).map { it.id })
        assertArrayEquals(byteArrayOf(id.toByte(),2),files(output).single())
        assertFalse(session.hasFileWork)
    }
    private fun frame(id: Int) = Iap2Csm.Frame(id, byteArrayOf())
    private fun controls(output: List<Iap2NowPlayingSession.Output>) = output.filterIsInstance<Iap2NowPlayingSession.Output.Control>()
    private fun files(output: List<Iap2NowPlayingSession.Output>) = output.filterIsInstance<Iap2NowPlayingSession.Output.File>().map { it.bytes }
    private fun artId(body: ByteArray): Int? = Iap2Csm.parseParams(Iap2Csm.parseParams(body).first { it.id == 0 }.value)
        .firstOrNull { it.id == 26 }?.value?.single()?.toInt()?.and(255)
    private fun subscribed(provider: () -> Iap2NowPlaying): Iap2NowPlayingSession =
        Iap2NowPlayingSession(provider).also { it.authenticated(); it.handle(frame(0x5000)) }

    @Test fun wireFieldsUseAlbumSixAndSingleByteArtworkIdentifier() {
        val body = Iap2NowPlaying("歌曲", "歌手", "专辑", "播放器", 120_000, 4_000, 1).body(0x80)
        val groups = Iap2Csm.parseParams(body)
        val item = Iap2Csm.parseParams(groups.first { it.id == 0 }.value).associateBy { it.id }
        assertEquals("专辑", item.getValue(6).asStringOrNull())
        assertEquals("歌曲", item.getValue(1).asStringOrNull())
        assertEquals("歌手", item.getValue(12).asStringOrNull())
        assertArrayEquals(byteArrayOf(0x80.toByte()), item.getValue(26).value)
        assertArrayEquals(byteArrayOf(0,1,0xd4.toByte(),0xc0.toByte()), item.getValue(4).value)
        val encoded = Iap2Csm.encode(Iap2MessageIds.NOW_PLAYING_UPDATE, body)
        val decoded = Iap2Csm.Parser().offer(encoded).single()
        assertEquals(0x5001, decoded.messageId)
        assertEquals(listOf(0,1), Iap2Csm.parseParams(decoded.body).map { it.id })
        assertEquals(0x5002, Iap2MessageIds.STOP_NOW_PLAYING_UPDATES)
    }
    @Test fun stringsAndTimesAreBoundedAndNulCannotTruncateFollowingFields() {
        val body = Iap2NowPlaying("a\u0000b" + "字".repeat(40000), durationMs=-1, elapsedMs=Long.MAX_VALUE).body(null)
        assertTrue(body.size < 4000)
        val group = Iap2Csm.parseParams(body)
        val item = Iap2Csm.parseParams(group.first().value)
        assertTrue(item.first { it.id==1 }.asStringOrNull()!!.startsWith("ab"))
        assertArrayEquals(byteArrayOf(0,0,0,0), item.first { it.id==4 }.value)
        assertNull(artId(body))
        val playback = Iap2Csm.parseParams(group.last().value)
        assertArrayEquals(byteArrayOf(-1,-1,-1,-1), playback.first { it.id==1 }.value)
    }
    @Test fun earlySubscribeWaitsForAuthenticationAndEarlyStopCancelsIt() {
        val session = Iap2NowPlayingSession()
        assertTrue(session.handle(frame(0x5000)))
        assertTrue(session.poll(0, 2048, true).isEmpty())
        session.handle(frame(0x5002));session.authenticated()
        assertTrue(session.poll(1, 2048, true).isEmpty())
        session.handle(frame(0x5000))
        assertEquals(1, controls(session.poll(2, 2048, true)).size)
        assertFalse(session.handle(frame(0x5001))) // An incoming update is never a Stop.
    }
    @Test fun quickTrackChangeAndLateCoverReachAnExistingSubscriber() {
        var state = Iap2NowPlaying(title = "first", artwork = byteArrayOf(1))
        val session = subscribed { state }
        val first = artId(controls(session.poll(0, 2048, true)).single().body)!!
        state = state.copy(title = "second", artwork = null)
        val update = controls(session.poll(100, 2048, true)).single()
        assertNull(artId(update.body))
        val item = Iap2Csm.parseParams(update.body).first { it.id == 0 }
        assertEquals("second", Iap2Csm.parseParams(item.value).first { it.id == 1 }.asStringOrNull())
        state = state.copy(artwork = byteArrayOf(2))
        val second = artId(controls(session.poll(200, 2048, true)).single().body)!!
        assertNotEquals(first, second)
        session.fileResponse(byteArrayOf(first.toByte(), 1), 201)
        assertTrue(session.poll(201, 2048, true).isEmpty())
    }

    @Test fun lateMetadataChangesAndPlaybackProgressUpdateOnlyAfterSubscription() {
        var state = Iap2NowPlaying()
        val session = subscribed { state }
        assertEquals(1,controls(session.poll(0, 2048, false)).size)
        assertTrue(session.poll(1500,2048,false).isEmpty())
        state = Iap2NowPlaying(title="new",status=1)
        assertEquals(1,controls(session.poll(3000,2048,false)).size)
        state = state.copy(elapsedMs=1500)
        assertEquals(1,controls(session.poll(4500,2048,false)).size)
        assertEquals(1,controls(session.poll(9000,2048,false)).size)
        session.handle(frame(0x5002));state=state.copy(title="later")
        assertTrue(session.poll(12000,2048,false).isEmpty())
    }
    @Test fun artIsDeclaredOnlyWithUsableBytesAndNegotiatedFileSession() {
        for (data in listOf(null, byteArrayOf(), ByteArray(Iap2NowPlayingSession.MAX_ARTWORK+1))) {
            val session=subscribed { Iap2NowPlaying(artwork=data) }
            val output=session.poll(0,2048,true)
            assertNull(artId(controls(output).single().body));assertTrue(files(output).isEmpty())
        }
        val unsupported=subscribed { Iap2NowPlaying(artwork=byteArrayOf(1)) }
        assertNull(artId(controls(unsupported.poll(0,2048,false)).single().body))
        val tooSmall=subscribed { Iap2NowPlaying(artwork=byteArrayOf(1)) }
        assertNull(artId(controls(tooSmall.poll(0,11,true)).single().body))
    }
    @Test fun artworkWaitsForStartUsesNegotiatedChunksAndWaitsForSuccess() {
        val data=ByteArray(7000) { it.toByte() }
        val session=subscribed { Iap2NowPlaying(artwork=data) }
        val setup=session.poll(0,512,true)
        val id=artId(controls(setup).single().body)!!
        assertEquals(0x80, id) // Device -> accessory namespace, as in the box's 80 04 SETUP.
        assertTrue(setup.first() is Iap2NowPlayingSession.Output.Control)
        assertArrayEquals(byteArrayOf(id.toByte(),4,0,0,0,0,0,0,0x1b,0x58,0,2),files(setup).single())
        assertTrue(files(session.poll(1,512,true)).isEmpty())
        session.fileResponse(byteArrayOf((id+1).toByte(),1),2)
        assertTrue(files(session.poll(2,512,true)).isEmpty())
        session.fileResponse(byteArrayOf(id.toByte(),1),3)
        val chunks=mutableListOf<ByteArray>()
        for(t in 4L..20L) chunks+=files(session.poll(t,512,true))
        assertTrue(chunks.all { it.size<=512 })
        assertEquals(0x80,chunks.first()[1].toInt() and 255)
        assertEquals(0x40,chunks.last()[1].toInt() and 255)
        assertArrayEquals(data,chunks.fold(byteArrayOf()) { a,b->a+b.copyOfRange(2,b.size) })
        assertTrue(session.hasFileWork)
        session.fileResponse(byteArrayOf(id.toByte(),5),21)
        assertFalse(session.hasFileWork)
    }
    @Test fun singleChunkCoverIsC0AndRepeatedStartDoesNotReplayData() {
        val data=byteArrayOf(1,2,3)
        val session=subscribed { Iap2NowPlaying(artwork=data) }
        val id=artId(controls(session.poll(0,2048,true)).single().body)!!
        session.fileResponse(byteArrayOf(id.toByte(),1),1)
        assertArrayEquals(byteArrayOf(id.toByte(),0xc0.toByte(),1,2,3),files(session.poll(2,2048,true)).single())
        session.fileResponse(byteArrayOf(id.toByte(),1),3)
        assertTrue(files(session.poll(4,2048,true)).isEmpty())
    }
    @Test fun trackChangeCancelsOldCoverAndLateOldResponsesAreIgnored() {
        var state=Iap2NowPlaying(title="first",artwork=byteArrayOf(1))
        val session=subscribed { state }
        val first=artId(controls(session.poll(0,2048,true)).single().body)!!
        state=state.copy(title="next",artwork=byteArrayOf(2))
        val next=session.poll(1500,2048,true)
        val second=artId(controls(next).single().body)!!
        assertNotEquals(first,second)
        assertArrayEquals(byteArrayOf(first.toByte(),2),files(next).first())
        session.fileResponse(byteArrayOf(first.toByte(),1),1501)
        assertTrue(files(session.poll(1502,2048,true)).isEmpty())
        session.fileResponse(byteArrayOf(second.toByte(),1),1503)
        assertEquals(2,files(session.poll(1504,2048,true)).single().last().toInt())
    }
    @Test fun timeoutRemovesArtworkPromiseAndDoesNotRetryForever() {
        val data=byteArrayOf(1)
        val session=subscribed { Iap2NowPlaying(artwork=data) }
        session.poll(0,2048,true)
        val timeout=session.poll(5000,2048,true)
        assertNull(artId(controls(timeout).single().body))
        assertEquals(2,files(timeout).single()[1].toInt())
        assertFalse(session.hasFileWork)
        assertTrue(files(session.poll(10000,2048,true)).isEmpty())
    }
    @Test fun stopAndResubscribeUseFreshTransferAndResetRequiresNewAuthAndSubscription() {
        val data=byteArrayOf(1)
        val session=subscribed { Iap2NowPlaying(artwork=data) }
        val first=artId(controls(session.poll(0,2048,true)).single().body)!!
        session.handle(frame(0x5002));session.poll(1,2048,true)
        session.handle(frame(0x5000))
        val second=artId(controls(session.poll(2,2048,true)).single().body)!!
        assertNotEquals(first,second)
        session.reset();session.handle(frame(0x5000))
        assertTrue(session.poll(3,2048,true).isEmpty())
        session.authenticated()
        val third=artId(controls(session.poll(4,2048,true)).single().body)!!
        assertNotEquals(second,third)
    }
    @Test fun completedArtworkIdentifiersWrapWithinDeviceNamespace() {
        var state=Iap2NowPlaying(artwork=byteArrayOf(1))
        val session=subscribed { state }
        repeat(300) { index ->
            val now = index * 100L
            state=state.copy(artwork=byteArrayOf(index.toByte()))
            val output = session.poll(now,2048,true)
            val id = artId(controls(output).single().body)!!
            assertEquals(0x80 + index % 128, id)
            assertTrue(output.first() is Iap2NowPlayingSession.Output.Control)
            assertArrayEquals(byteArrayOf(id.toByte(),4,0,0,0,0,0,0,0,1,0,2),files(output).single())
            assertTrue(files(session.poll(now+1,2048,true)).isEmpty())
            session.fileResponse(byteArrayOf(id.toByte(),1),now+2)
            assertArrayEquals(byteArrayOf(id.toByte(),0xc0.toByte(),index.toByte()),
                files(session.poll(now+3,2048,true)).single())
            session.fileResponse(byteArrayOf(id.toByte(),5),now+4)
            assertFalse(session.hasFileWork)
        }
    }
    @Test fun wrappingAfterTrackChangesCancelsOldTransferBeforeSetupAndIgnoresItsReplies() {
        var state=Iap2NowPlaying(artwork=byteArrayOf(1))
        val session=subscribed { state }
        var previous: Int? = null
        repeat(260) { index ->
            val now = index * 100L
            state=state.copy(artwork=byteArrayOf(index.toByte()))
            val output=session.poll(now,2048,true)
            val id=artId(controls(output).single().body)!!
            assertEquals(0x80 + index % 128,id)
            val packets=files(output)
            previous?.let { old ->
                assertNotEquals(old,id)
                assertEquals(2,packets.size)
                assertArrayEquals(byteArrayOf(old.toByte(),2),packets.first())
                session.fileResponse(byteArrayOf(old.toByte(),1),now+1)
                session.fileResponse(byteArrayOf(old.toByte(),5),now+2)
                assertTrue(files(session.poll(now+3,2048,true)).isEmpty())
                assertTrue(session.hasFileWork)
            }
            assertArrayEquals(byteArrayOf(id.toByte(),4),packets.last().copyOfRange(0,2))
            previous=id
        }
    }
    @Test fun artworkBodyNeverAdvertisesAnAccessoryDirectionIdentifier() {
        for (id in listOf(0,1,127,256)) assertNull(artId(Iap2NowPlaying().body(id)))
        for (id in listOf(128,255)) assertEquals(id,artId(Iap2NowPlaying().body(id)))
    }
    @Test fun providerFailureIsRetriedWithoutResettingTheAuthenticatedLink() {
        var broken=true
        val session=subscribed { if(broken) error("fixture") else Iap2NowPlaying(title="recovered") }
        assertTrue(session.poll(0,2048,false).isEmpty())
        broken=false
        assertEquals(1,controls(session.poll(1500,2048,false)).size)
    }
    @Test fun rejectionClearsArtworkPromiseAndLeavesTextSubscriptionAlive() {
        val data=byteArrayOf(1)
        val session=subscribed { Iap2NowPlaying(title="keep",artwork=data) }
        val id=artId(controls(session.poll(0,2048,true)).single().body)!!
        session.fileResponse(byteArrayOf(id.toByte(),6),1)
        val output=session.poll(2,2048,true)
        assertNull(artId(controls(output).single().body))
        assertTrue(files(output).isEmpty())
        assertFalse(session.hasFileWork)
    }
    @Test fun bluetoothResyncDoesNotAuthenticateAnUnauthenticatedSession() {
        val session=Iap2NowPlayingSession()
        session.restartLink();session.handle(frame(0x5000))
        assertTrue(session.poll(0,2048,false).isEmpty())
        session.authenticated()
        assertEquals(1,controls(session.poll(1,2048,false)).size)
        session.restartLink()
        assertTrue(session.poll(2,2048,false).isEmpty())
        session.handle(frame(0x5000))
        assertEquals(1,controls(session.poll(3,2048,false)).size)
    }

}
