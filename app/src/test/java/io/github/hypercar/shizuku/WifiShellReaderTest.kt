package io.github.hypercar.shizuku

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WifiShellReaderTest {
    @Test fun serviceFailureAfterTimeoutIsHandledOnTheWorker() = runTest {
        val reader = WifiShellReader(backgroundScope)
        var failed = false
        assertNull(reader.read(20, { true }) {
            withContext(NonCancellable) {
                delay(60)
                failed = true
                error("broker died after timeout")
            }
        })
        assertFalse(failed)
        delay(100)
        assertTrue(failed)
        assertEquals("new", reader.read(100, { true }) { ExecResult(0, "new", "") })
    }

    @Test fun blockedOutputDoesNotDelayJoinDeadlineOrPublishIntoNextAttempt() = runTest {
        val reader = WifiShellReader(backgroundScope)
        var finished = false
        delay(59_950)
        assertNull(withTimeoutOrNull(50) {
            reader.read(3_000, { true }) {
                withContext(NonCancellable) { delay(500); finished = true }
                ExecResult(0, "old", "")
            }
        })
        assertEquals(60_000L, testScheduler.currentTime)
        assertFalse(finished)
        assertEquals("new", reader.read(3_000, { true }) { ExecResult(0, "new", "") })
        delay(500)
        assertTrue(finished)
        assertEquals("current", reader.read(3_000, { true }) { ExecResult(0, "current", "") })
    }

    @Test fun changedGrantOrRequestAndPartialOutputCannotIdentifyTheHotspot() = runTest {
        val reader = WifiShellReader(backgroundScope)
        var owner = 1
        val old = async { reader.read(3_000, { owner == 1 }) { delay(100); ExecResult(0, "old", "") } }
        delay(20)
        owner++
        assertEquals("new", reader.read(3_000, { owner == 2 }) { ExecResult(0, "new", "") })
        assertNull(old.await())
        assertNull(reader.read(3_000, { owner == 1 }) { error("obsolete query") })
        assertNull(reader.read(3_000, { true }) { ExecResult(124, "partial", "") })
        assertNull(reader.read(3_000, { true }) { throw IllegalStateException("service disconnected") })
    }
}
