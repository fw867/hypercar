package io.github.hypercar.session

import io.github.hypercar.session.AsyncLogQueue.Source
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class LogRecoveryTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun oldTelecomIdsStayPrivateInHistoryAndExportEvenWithJoinedRecords() {
        val dir = folder.newFolder()
        val row = "telecom query=precise result=active_pstn=TC@123 failure=missing_exit_status"
        File(dir, "hypercar-session.log").writeText("$row\n$row BT: 原始体=abcd1234\n")
        SessionLogFile(dir).use { log ->
            val rows = log.history()
            assertEquals(2, rows.size)
            assertEquals(rows, log.export())
            assertTrue(rows.all { "active_pstn=true" in it && "failure=missing_exit_status" in it })
            assertFalse(rows.any { "TC@" in it || "abcd1234" in it })
        }
    }

    @Test fun ordinaryBurstsBatchButFailureAndExportBypassTheWindow() = runTest {
        val batches = mutableListOf<List<String>>()
        val queue = AsyncLogQueue(batchDelayMs = 80, onFailure = { throw it }) { batch ->
            batches += batch.map { it.text }
        }
        backgroundScope.launch { queue.run() }
        repeat(8) {
            queue.enqueue("frame $it")
            advanceTimeBy(10)
        }
        runCurrent()
        assertEquals(listOf(8), batches.map { it.size })
        queue.enqueue("media")
        runCurrent()
        queue.enqueue("SESSION 失败")
        runCurrent()
        assertEquals(listOf("media", "SESSION 失败"), batches.last())
        repeat(32) { queue.enqueue("frame $it") }
        runCurrent()
        assertEquals(32, batches.last().size)
        queue.enqueue("last")
        queue.flush()
        assertEquals("last", batches.last().single())
        assertEquals(80L, testScheduler.currentTime)
    }

    @Test fun exportCapturesOnlyTheRequestedPrefixEvenInTheMiddleOfABatch() = runTest {
        val written = mutableListOf<String>()
        val queue = AsyncLogQueue(onFailure = { throw it }) { batch ->
            written += batch.map { it.text }
        }
        repeat(35) { queue.enqueue("before-$it") }
        val export = async(start = CoroutineStart.UNDISPATCHED) { queue.snapshot { written.toList() } }
        queue.enqueue("later")
        backgroundScope.launch { queue.run() }
        assertEquals((0 until 35).map { "before-$it" }, export.await())
        assertTrue(runCatching { queue.snapshot { throw IOException("read") } }.isFailure)
        queue.flush()
        assertEquals("later", written.last())
    }

    @Test fun pauseFloodCannotEvictFailuresAndLateCallbacksStayOutAfterResume() = runTest {
        var now = 20L
        val rows = mutableListOf<String>()
        val queue = AsyncLogQueue(clock = { now }, errorCapacity = 1, onFailure = { throw it }) { batch ->
            rows += batch.filter { it.recorded }.map { it.text }
        }
        val epoch = queue.epoch
        queue.enqueue("first failed")
        queue.setRecording(false)
        repeat(300) { queue.enqueue("private error=$it") }
        now = 40
        queue.setRecording(true)
        queue.enqueue("stale", Source.MEDIA, eventWallMs = 30)
        assertFalse(queue.enqueue("stale callback", expectedEpoch = epoch))
        queue.enqueue("new failed")
        queue.enqueue("fresh", Source.MEDIA, eventWallMs = 41)
        backgroundScope.launch { queue.run() }
        queue.flush()
        assertEquals(listOf("first failed", "new failed", "fresh"), rows)
    }

    @Test fun crashWhileDiskBlockedIncludesBothInFlightAndQueuedErrorsWithoutDuplicates() = runTest {
        val blocked = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val dir = folder.newFolder()
        SessionLogFile(dir).use { file ->
            val writer = SessionLogWriter({}, file::appendBatch) { _, _, _ -> }
            val queue = AsyncLogQueue(onFailure = { throw it }) { batch ->
                entered.complete(Unit)
                blocked.await()
                writer.write(batch)
            }
            backgroundScope.launch { queue.run() }
            queue.enqueue("in-flight failed")
            entered.await()
            queue.enqueue("SESSION 失败: queued")
            queue.setRecording(false)
            queue.enqueue("SESSION 失败: private")
            file.saveCrash(Thread.currentThread(), IllegalStateException("test"), queue.crashSnapshot().errors)
            blocked.complete(Unit)
            queue.flush()
        }
        SessionLogFile(dir).use { file ->
            file.recoverCrash()
            assertEquals(1, file.history().count { it.endsWith("in-flight failed") })
            assertEquals(1, file.history().count { it.endsWith("SESSION 失败: queued") })
            assertFalse(file.history().any { it.endsWith(": private") })
        }
    }

    @Test fun crashRecoversBacklogWhenNoNormalWriteCouldComplete() = runTest {
        val dir = folder.newFolder()
        val queue = AsyncLogQueue(errorCapacity = 2, onFailure = { throw it }) {}
        repeat(10) { queue.enqueue("error=$it failed") }
        queue.enqueue("SESSION 失败: critical")
        SessionLogFile(dir).use { file ->
            file.saveCrash(Thread.currentThread(), IOException("test"), queue.crashSnapshot().errors)
        }
        SessionLogFile(dir).use { file ->
            file.recoverCrash()
            val rows = file.history()
            assertTrue(rows.any { it.endsWith("error=0 failed") })
            assertTrue(rows.any { it.endsWith("error=9 failed") })
            assertTrue(rows.any { it.endsWith("SESSION 失败: critical") })
        }
    }

    @Test fun failedDiskKeepsFirstCauseAndFatalEvenWhenFloodedAndRetriesAtExport() {
        val dir = File(folder.root, "missing")
        SessionLogFile(dir).use { file ->
            val fatal = "stamp  SESSION 失败: critical"
            assertTrue(runCatching { file.append(listOf(fatal), listOf(fatal)) }.isFailure)
            repeat(300) { val row = "ordinary failure $it"; file.append(listOf(row), listOf(row)) }
            assertTrue(dir.mkdir())
            val rows = file.export()
            assertTrue(fatal in rows)
            assertTrue("ordinary failure 0" in rows)
            assertTrue("ordinary failure 299" in rows)
            assertEquals(rows, file.export())
        }
    }

    @Test fun partialWriteIsRolledBackBeforeAnExportRetry() {
        val dir = folder.newFolder()
        var fail = false
        SessionLogFile(dir, openAppend = { target ->
            object : FileOutputStream(target, true) {
                override fun write(b: ByteArray) {
                    if (fail) {
                        super.write(b, 0, b.size / 2)
                        throw IOException("short write")
                    }
                    super.write(b)
                }
            }
        }).use { file ->
            file.append(listOf("prefix"))
            fail = true
            val important = listOf("SESSION 失败: interrupted")
            assertTrue(runCatching { file.append(important, important) }.isFailure)
            assertEquals(listOf("prefix") + important, file.history())
            assertEquals(important, file.fallback(important))
            fail = false
            assertEquals(listOf("prefix") + important, file.export())
        }
        SessionLogFile(dir).use { assertEquals(2, it.history().size) }
    }

    @Test fun crashBetweenClearAndDiskResetCannotReimportPreviousHistory() {
        val dir = folder.newFolder()
        SessionLogFile(dir).use { file ->
            file.append(listOf("old"))
            file.saveCrash(Thread.currentThread(), IOException("new-crash"), clearId = 1)
        }
        SessionLogFile(dir).use { file ->
            file.recoverCrash()
            assertFalse("old" in file.history())
            assertTrue(file.history().first().contains("new-crash"))
        }
    }

    @Test fun clearWhileStalledRemovesOldFilesRetriesAndPendingNativeEvents() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val dir = folder.newFolder()
        var now = 10L
        SessionLogFile(dir, maxBytes = 32).use { file ->
            file.append(listOf("older".repeat(10)))
            file.append(listOf("old"))
            val writer = SessionLogWriter({}, file::appendBatch) { _, _, _ -> }
            val queue = AsyncLogQueue(clock = { now }, onFailure = { throw it }) { batch ->
                entered.complete(Unit)
                release.await()
                writer.write(batch)
            }
            backgroundScope.launch { queue.run() }
            queue.enqueue("old failed")
            entered.await()
            queue.enqueue("queued failed")
            val oldEpoch = queue.epoch
            now = 20
            queue.enqueue("ENV", Source.CLEAR)
            assertTrue(queue.crashSnapshot().errors.isEmpty())
            assertFalse(queue.enqueue("delayed", expectedEpoch = oldEpoch))
            queue.enqueue("old native", Source.MEDIA, eventWallMs = 19L)
            queue.enqueue("current")
            release.complete(Unit)
            assertEquals(listOf("ENV", "current"), queue.snapshot { file.export() }.map { it.substringAfter("  ") })
        }
        SessionLogFile(dir).use { assertFalse(it.history().any { row -> "old" in row }) }
    }

    @Test fun clearEvenDuringDiskFailureCannotResurrectRetryBufferOrOldSummaries() {
        val dir = File(folder.root, "missing")
        val store = MediaSummaryStore(File(dir, "media"))
        val diagnostics = ConnectionDiagnostics { 100L }
        val attempt = diagnostics.begin("manual", "bmw_id9")
        diagnostics.engineStarted(attempt, 3, null, 200, 4_000)
        diagnostics.mediaEvent(attempt, 3, "MEDIA-TIMELINE: 201 first_video_written socket_write")
        SessionLogFile(dir, clearSummaries = store::clear).use { file ->
            assertTrue(runCatching { file.append(listOf("old"), listOf("old")) }.isFailure)
            assertTrue(dir.mkdir())
            store.saveCurrent(diagnostics)
            assertTrue(store.previous(emptyMap()).isNotEmpty())
            diagnostics.clearLogHistory()
            file.append(listOf("new"), clearId = 1)
            store.saveCurrent(diagnostics)
            assertTrue(store.previous(emptyMap()).isEmpty())
            assertTrue(diagnostics.exportSnapshot().first.isEmpty())
            assertEquals(listOf("new"), file.export())
            diagnostics.begin("manual", "next")
            assertEquals(1, diagnostics.report().size)
        }
    }

    @Test fun exportWaitingOnWriterCannotReadOrReportAcrossClear() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val queue = AsyncLogQueue(onFailure = { throw it }) {
            entered.complete(Unit)
            release.await()
        }
        backgroundScope.launch { queue.run() }
        queue.enqueue("old")
        entered.await()
        val id = queue.clearId
        var read = false
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            queue.exportSnapshot(id) { read = true; "old" }
        }
        queue.enqueue("ENV", Source.CLEAR)
        release.complete(Unit)
        assertNull(result.await())
        assertFalse(read)
        assertFalse(queue.enqueue("late result", expectedClearId = id))
        assertEquals("new", queue.exportSnapshot(queue.clearId) { "new" })
    }

    @Test fun clearDuringReadWriteOrPublicationInvalidatesOnlyThePendingExport() = runTest {
        val queue = AsyncLogQueue(onFailure = { throw it }) {}
        backgroundScope.launch { queue.run() }
        fun clear() { queue.enqueue("ENV", Source.CLEAR) }
        assertNull(queue.exportSnapshot(queue.clearId) { clear(); "old rows" })
        val saved = mutableSetOf("previously published")
        for (phase in listOf("write", "publish", "none")) {
            val result = runCatching {
                queue.publishExport(queue.clearId,
                    write = { if (phase == "write") clear() },
                    publish = {
                        saved += phase
                        if (phase == "publish") clear()
                    },
                    discard = { saved -= phase })
            }
            assertEquals(phase == "none", result.isSuccess)
        }
        clear()
        assertEquals(setOf("previously published", "none"), saved)
    }

    @Test fun failedBatchAndInFlightBackupPreserveDistinctSameMillisecondEventsAndMultilineErrors() {
        val dir = folder.newFolder()
        val batch = listOf(1L, 2L).map { sequence ->
            AsyncLogQueue.Line("SESSION 失败: same\nsame stack", 42, 12, true, Source.CRITICAL, sequence = sequence)
        }
        SessionLogFile(dir, openAppend = { throw IOException("full") }).use { file ->
            val writer = SessionLogWriter({}, file::appendBatch) { _, _, _ -> }
            assertTrue(runCatching { writer.write(batch) }.isFailure)
            file.saveCrash(Thread.currentThread(), IOException("crash"), batch)
        }
        SessionLogFile(dir).use { file ->
            file.recoverCrash()
            file.recoverCrash()
            val rows = file.export()
            assertEquals(2, rows.count { it.endsWith("SESSION 失败: same") })
            assertEquals(2, rows.count { it == "same stack" })
            assertFalse(rows.any { '\u001e' in it })
        }
    }

    @Test fun failedRecoveryThenAnotherCrashKeepsBothReportsAndOneCopyOfEachError() {
        val dir = folder.newFolder()
        SessionLogFile(dir).use { file ->
            file.saveCrash(Thread.currentThread(), IOException("first"),
                listOf(AsyncLogQueue.Line("SESSION 失败: one", 1, 1, true, Source.CRITICAL, sequence = 1)))
        }
        SessionLogFile(dir, openAppend = { throw IOException("still full") }).use { file ->
            assertTrue(runCatching { file.recoverCrash() }.isFailure)
            file.append(listOf("second failed"), listOf("second failed"))
            file.saveCrash(Thread.currentThread(), IOException("second"))
        }
        SessionLogFile(dir).use { file ->
            file.recoverCrash()
            assertEquals(2, file.export().count { it.startsWith("!!! CRASH") })
            assertEquals(1, file.history().count { it.endsWith("SESSION 失败: one") })
            assertEquals(1, file.history().count { it == "second failed" })
        }
    }

    @Test fun failedRecoveryRetriesOnExportAndDoesNotReplayAnAppliedReset() {
        val dir = folder.newFolder()
        SessionLogFile(dir).use { file ->
            file.append(listOf("obsolete"))
            file.saveCrash(Thread.currentThread(), IOException("fatal"), clearId = 1)
            // The regular writer completes the reset after the crash snapshot was taken.
            file.append(listOf("new after reset"), clearId = 1)
        }
        var fail = true
        SessionLogFile(dir, openAppend = {
            if (fail) throw IOException("full") else FileOutputStream(it, true)
        }).use { file ->
            assertTrue(runCatching { file.recoverCrash() }.isFailure)
            fail = false
            val rows = file.export()
            assertFalse("obsolete" in rows)
            assertTrue("new after reset" in rows)
            assertEquals(1, rows.count { it.startsWith("!!! CRASH") })
            assertEquals(rows, file.export())
        }
    }

    @Test fun interruptedClearRetriedAfterRestartMustNotDeleteNewCrash() {
        val dir = folder.newFolder()
        SessionLogFile(dir, clearSummaries = { throw IOException("clear blocked") }).use { file ->
            file.append(listOf("old"))
            assertTrue(runCatching { file.append(listOf("new"), listOf("new"), 1) }.isFailure)
            file.saveCrash(Thread.currentThread(), IOException("new crash"), clearId = 1)
        }
        SessionLogFile(dir, clearSummaries = { throw IOException("blocked again") }).use { file ->
            assertTrue(runCatching { file.recoverCrash() }.isFailure)
            file.saveCrash(Thread.currentThread(), IOException("second crash"))
        }
        SessionLogFile(dir).use { file ->
            file.recoverCrash()
            assertFalse("old" in file.history())
            assertEquals(1, file.history().count { it == "new" })
            assertEquals(2, file.history().count { it.startsWith("!!! CRASH") })
        }
    }
}
