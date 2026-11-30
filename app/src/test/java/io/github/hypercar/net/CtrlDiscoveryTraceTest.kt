package io.github.hypercar.net

import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

class CtrlDiscoveryTraceTest {
    @Test fun connectionDiagnosticsDoNotWaitForTheLogWriter() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val writerStarted = CompletableDeferred<Unit>()
        val releaseWriter = CountDownLatch(1)
        val nextWritten = CompletableDeferred<String>()
        val trace = CtrlDiscoveryTrace(scope) { line ->
            if (line == "first") {
                writerStarted.complete(Unit)
                releaseWriter.await()
            } else {
                nextWritten.complete(line)
            }
        }

        try {
            trace.enqueue("first")
            withTimeout(2_000) { writerStarted.await() }
            val enqueued = CompletableDeferred<Unit>()
            scope.launch {
                trace.enqueue("BMW-RESUME")
                enqueued.complete(Unit)
            }
            withTimeout(2_000) { enqueued.await() }
            releaseWriter.countDown()
            assertEquals("BMW-RESUME", withTimeout(2_000) { nextWritten.await() })
        } finally {
            releaseWriter.countDown()
            scope.cancel()
        }
    }
}
