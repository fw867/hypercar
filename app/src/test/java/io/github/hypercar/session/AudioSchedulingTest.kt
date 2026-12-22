package io.github.hypercar.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class AudioSchedulingTest {
    @Test fun stalledSchedulerDoesNotBlockMediaWriterAndOnlyKeepsLatestPeriodicSample() = runTest {
        val samples = AudioScheduling()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val latest = CompletableDeferred<String>()
        val written = mutableListOf<String>()
        val queue = AsyncLogQueue(onFailure = { throw it }) { batch ->
            batch.forEach {
                written.add(it.text)
                samples.offer(it.text)
            }
        }
        val media = MediaDiagnosticLog(queue)
        backgroundScope.launch { queue.run() }
        backgroundScope.launch {
            samples.run { line, _ ->
                if (entered.complete(Unit)) release.await() else latest.complete(line)
            }
        }
        media.offer(pacing(5))
        entered.await()
        media.offer(pacing(10))
        media.offer(pacing(15))
        media.offer(pacing(16).replace("periodic", "retired"))
        media.offer("CARWITH-CHANNEL: MEDIA")
        queue.flush()
        assertEquals(5, written.size)
        assertEquals("CARWITH-CHANNEL: MEDIA", written.last())
        release.complete(Unit)
        assertEquals(pacing(15), latest.await())
    }

    private fun pacing(sec: Long, delayMs: Long = 4, stream: Int = 1, tid: Int = 95): String {
        val end = sec * 1_000_000_000L
        return "AUDIO-PACING: RTSP#1 streamConnectionID=$stream monoNs=$end reason=periodic " +
            "max_late_us=2378464 wake=${end - delayMs * 1_000_000},$end,$tid pcmDispatch=NA"
    }

    @Test fun reportsOnlyFreshWindowPeakAndNeverCarriesCountersToANewStream() {
        val samples = AudioScheduling()
        fun sample(sec: Long, delay: Long, stream: Int = 1, tid: Int = 95) =
            samples.observe(pacing(sec, delay, stream, tid), sec * 1_000_000_000L) {
                AudioScheduling.Stats(-16, "foreground", sec * 1000000, sec * 3000000)
            }
        assertTrue(sample(5, 4)!!.contains("waitMs=NA"))
        assertNull(sample(10, 4))
        val slow = sample(15, 2356)!!
        assertTrue(slow.contains("wakeLateMs=2356"))
        assertTrue(slow.contains("waitMs=15"))
        assertTrue(slow.contains("cpuMs=5"))
        assertTrue(sample(20, 500, stream = 2)!!.contains("waitMs=NA"))
        assertTrue(sample(25, 500, stream = 2, tid = 96)!!.contains("waitMs=NA"))
    }

    @Test fun staleOrIncompleteDiagnosticsDoNotReadProcOrResetTheNextWindow() {
        val samples = AudioScheduling()
        for (line in listOf(pacing(1), pacing(8).replace("periodic", "final"), pacing(8, tid = 0),
            pacing(8).replace("wake=", "wake=NA "), pacing(9), "AUDIO: 发包")) {
            assertNull(samples.observe(line, 8_000_000_000L) { error("unexpected read") })
        }
        val unavailable = samples.observe(pacing(8), 8_000_000_000L) { AudioScheduling.Stats(null, "NA", null, null) }
        assertTrue(unavailable!!.contains("nice=NA"))
        assertTrue(unavailable.contains("waitMs=NA"))
        assertNull(samples.observe(pacing(8), 8_000_000_000L) { error("duplicate read") })
    }
}
