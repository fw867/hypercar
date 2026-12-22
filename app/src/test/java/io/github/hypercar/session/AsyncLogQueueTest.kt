package io.github.hypercar.session

import io.github.hypercar.session.AsyncLogQueue.Source
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class AsyncLogQueueTest {
    @Test fun explicitErrorsGoToCrashReserveEvenWithFullNormalQueue() {
        val queue = AsyncLogQueue(capacity = 1, onFailure = { throw it }) {}
        queue.enqueue("[I] previous attempt failed")
        for (line in listOf("W/Audio: failed", "E:/logs", "D: error=42", "E=0", "NET: REJECTED=0"))
            assertFalse(line, queue.enqueue(line))
        val errors = listOf("E/Audio: lost", " [E] lost", "E stopped", "E: lost", "NET: REJECTED=1")
        errors.forEach { assertTrue(it, queue.enqueue(it)) }
        assertEquals(errors, queue.crashSnapshot().errors.map { it.text })
    }

    @Test fun zeroCountersDoNotConsumeTheErrorReserveAndLogcatTagsStayIntact() = runTest {
        val written = mutableListOf<AsyncLogQueue.Line>()
        val queue = AsyncLogQueue(onFailure = { throw it }) { written += it }
        val cause = IOException("failure")
        queue.enqueue("NAV: error=0; failed=false rejected=0")
        queue.enqueue("CARUI: 启动 ok display=43 flags=0xb88 rejected=[none] | launch=am")
        queue.enqueue("AUDIO: paused=false rejectedMediaSamples=0 owner=true")
        queue.enqueue("NAV: error=42")
        queue.enqueue("RTSP#1 /info rejected=peer_did_not_enable")
        queue.enqueue("warning", Source.ERROR, tag = "shell", throwable = cause, warning = true)
        backgroundScope.launch { queue.run() }
        queue.flush()
        assertEquals(List(3) { Source.GENERAL } + List(3) { Source.ERROR }, written.map { it.source })
        assertEquals("shell", written.last().tag)
        assertSame(cause, written.last().throwable)
    }

    @Test fun saturatedSourcesKeepSeparateErrorAndCrashBudgetsInEventOrder() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val output = mutableListOf<AsyncLogQueue.Line>()
        val queue = AsyncLogQueue(capacity = 1, diagnosticCapacity = 1, errorCapacity = 2,
            onFailure = { throw it }) { batch ->
            entered.complete(Unit)
            release.await()
            output += batch
        }
        backgroundScope.launch { queue.run() }
        queue.enqueue("blocked")
        entered.await()
        val inflight = async(start = CoroutineStart.UNDISPATCHED) { queue.flush() }
        assertFalse(inflight.isCompleted)
        for (kind in listOf(Source.GENERAL, Source.AUTH, Source.HFP, Source.MEDIA)) {
            assertTrue(queue.enqueue(kind.name, kind))
            assertFalse(queue.enqueue("overflow", kind))
        }
        assertTrue(queue.enqueue("AUTH-SETUP: failed", Source.AUTH))
        assertTrue(queue.enqueue("SESSION 失败: no link"))
        assertTrue(queue.enqueue("超时", Source.MEDIA))
        assertFalse(queue.enqueue("超时", Source.MEDIA))
        assertTrue(queue.enqueue("CRASH| panic"))
        assertTrue(queue.enqueue("IOException"))
        val exported = async(start = CoroutineStart.UNDISPATCHED) { queue.flush() }
        assertFalse(exported.isCompleted)
        release.complete(Unit)
        exported.await()
        inflight.await()
        assertEquals(listOf("blocked", "GENERAL", "AUTH", "HFP", "MEDIA", "AUTH-SETUP: failed", "SESSION 失败: no link",
            "超时", "CRASH| panic", "IOException"), output.filterNot { it.warning }.map { it.text })
        assertEquals(5, output.count { it.warning })
        assertTrue(output.any { it.text == "ERROR-LOG: 队列已满，丢弃 1 条诊断" })
    }

    @Test fun exportWaitsForEntireBacklogButNotSubsequentWrites() = runTest {
        val written = mutableListOf<String>()
        val stall = CompletableDeferred<Unit>()
        val queue = AsyncLogQueue(onFailure = { throw it }) { batch ->
            if (batch.any { it.text == "later" }) stall.await()
            written += batch.map { it.text }
        }
        repeat(96) { queue.enqueue(it.toString()) }
        val export = async(start = CoroutineStart.UNDISPATCHED) { queue.flush() }
        queue.enqueue("later")
        backgroundScope.launch { queue.run() }
        export.await()
        assertEquals((0 until 96).map { it.toString() }, written)
        stall.complete(Unit)
        queue.flush()
        assertEquals("later", written.last())
    }

    @Test fun clearDiscardsPendingRecordsAndResetsPublication() = runTest {
        val logcat = mutableListOf<String>()
        val disk = mutableListOf<String>()
        val ui = mutableListOf("old")
        val writer = SessionLogWriter({ logcat += it.text }, { lines, _, _ -> disk += lines }) { _, clear, lines ->
            if (clear) ui.clear()
            ui += lines
        }
        val queue = AsyncLogQueue(onFailure = { throw it }, write = writer::write)
        queue.enqueue("before")
        queue.setRecording(false)
        queue.enqueue("SECRET 错误")
        queue.enqueue("ENV", Source.CLEAR)
        queue.setRecording(true)
        queue.enqueue("after")
        queue.setRecording(false)
        backgroundScope.launch { queue.run() }
        queue.flush()
        assertEquals(listOf("after"), logcat)
        assertEquals(listOf("ENV", "after"), disk.map { it.substringAfter("  ") })
        assertEquals(disk.takeLast(2), ui)
    }

    @Test fun failedWriteStillPublishesAndNextBatchCanRecover() = runTest {
        val failures = mutableListOf<Exception>()
        val ui = mutableListOf<String>()
        var fail = true
        val writer = SessionLogWriter({}, { _, _, _ -> if (fail) throw IOException("disk") }) { _, _, lines -> ui += lines }
        val queue = AsyncLogQueue(onFailure = { failures += it }, write = writer::write)
        backgroundScope.launch { queue.run() }
        queue.enqueue("first")
        queue.flush()
        fail = false
        queue.enqueue("second")
        queue.flush()
        assertEquals(1, failures.size)
        assertEquals(listOf("first", "second"), ui.map { it.substringAfter("  ") })
    }

    @Test fun duplicateProtectionUsesEventTimeAndPreservesCrashStack() {
        val disk = mutableListOf<String>()
        val writer = SessionLogWriter({}, { lines, _, _ -> disk += lines }) { _, _, _ -> }
        fun line(at: Long, source: Source) = AsyncLogQueue.Line("same", at, at, true, source)
        writer.write(List(10) { line(0, Source.GENERAL) })
        assertEquals(4, disk.size)
        writer.write(listOf(line(10_000, Source.GENERAL)))
        assertTrue(disk[4].contains("已折叠 6 条"))
        writer.write(List(8) { line(10_001, Source.CRITICAL) })
        assertEquals(14, disk.size)
    }

    @Test fun unavailableDiskRetainsOnlyErrorsAndRetriesOnceWithoutLeakingPausedText() = runTest {
        val root = Files.createTempDirectory("log-retry").toFile()
        try {
            val dir = root.resolve("not-created-yet")
            SessionLogFile(dir).use { file ->
                val writer = SessionLogWriter({}, file::appendBatch) { _, _, _ -> }
                val queue = AsyncLogQueue(
                    onFailure = { assertTrue(it is IOException) }, write = writer::write)
                backgroundScope.launch { queue.run() }
                queue.enqueue("normal")
                queue.enqueue("encoder rejected")
                queue.setRecording(false)
                queue.enqueue("SESSION 失败: private")
                queue.flush()
                val expected = file.history().single()
                assertTrue(expected.endsWith("encoder rejected"))
                assertTrue(dir.mkdir())
                assertEquals(listOf(expected), file.export())
                file.append(listOf("restored"))
                file.append(listOf("next"))
                assertEquals(listOf(expected, "restored", "next"), file.history())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun crashFileSurvivesRestartAndIsImportedOnlyOnceAcrossRotation() {
        val dir = Files.createTempDirectory("session-test").toFile()
        try {
            SessionLogFile(dir, maxBytes = 10).use {
                it.append(listOf("old text"))
                it.append(listOf("last", "one"))
                assertEquals(listOf("old text", "last", "one"), it.history())
                it.saveCrash(Thread.currentThread(), IllegalStateException("test-fatal"))
            }
            SessionLogFile(dir).use {
                it.recoverCrash()
                it.recoverCrash()
                assertEquals(1, it.history().count { line -> line.startsWith("!!! CRASH") })
                assertTrue(it.history().any { line -> line.contains("test-fatal") })
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
