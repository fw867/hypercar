package io.github.hypercar.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class AudioSchedulingTest {
    @Test fun stallAtPeriodicBoundarySurvivesRetirementWithoutSamplingANewProcessState() = runTest {
        val written = mutableListOf<String>()
        val samples = AudioScheduling { _, _ -> false }
        val queue = AsyncLogQueue(onFailure = { throw it }) { batch ->
            batch.forEach {
                written.add(it.text)
                samples.offer(it.text)
            }
        }
        val media = MediaDiagnosticLog(queue)
        val owner = AudioScheduling.Origin(2, 5, "carwith")
        backgroundScope.launch { queue.run() }
        backgroundScope.launch { samples.run { _, _ -> error("old engine queried live thread state") } }
        owner.forward(media, pacing(5, 2241) + " windowStartMonoNs=1 pumpTid=95 pumpNice=-16 pumpCpuUs=10", 5000)
        owner.forward(media, pacing(6, 3).replace("periodic", "retired") +
            " windowStartMonoNs=5000000000 pumpTid=95 pumpNice=-16 pumpCpuUs=20", 6000)
        queue.flush()
        val snapshots = written.filter { it.startsWith("AUDIO-SCHED:") }
        assertEquals(2, snapshots.size)
        assertTrue(snapshots[0].contains("reason=periodic") && snapshots[0].contains("wakeLateMs=2241"))
        assertTrue(snapshots[1].contains("reason=retired") && snapshots[1].contains("wakeLateMs=3 "))
    }

    @Test fun teardownSamplesAreImmutableEvenWhenOldAndNewStreamsHaveIdenticalIds() = runTest {
        val written = mutableListOf<AsyncLogQueue.Line>()
        val log = AsyncLogQueue(onFailure = { throw it }) { written.addAll(it) }
        val media = MediaDiagnosticLog(log)
        backgroundScope.launch { log.run() }
        val old = AudioScheduling.Origin(3, 7, "carwith")
        val next = AudioScheduling.Origin(4, 8, "car_ui")
        val line = pacing(5, 2241).replace("periodic", "retired") +
            " windowStartMonoNs=2000000000 udp=2753000000,5000000000,95 pumpTid=95 pumpNice=-16 pumpCpuUs=471"
        next.forward(media, pacing(9), 9010)
        old.forward(media, line, 5010)
        next.forward(media, line.replace("pumpCpuUs=471", "pumpCpuUs=NA"), 9020)
        log.flush()
        val tails = written.filter { it.text.startsWith("AUDIO-SCHED:") }
        assertEquals(listOf(5010L, 9020L), tails.map { it.eventWallMs })
        assertTrue(tails.first().text.contains("intervalMs=3000 tid=95 nice=-16 cpuUs=471 wakeLateMs=2241 udpPeakMs=2247"))
        assertTrue(tails.first().text.endsWith("attempt=3 engine=7 source=carwith"))
        assertTrue(tails.last().text.contains("cpuUs=NA"))
        assertTrue(tails.last().text.endsWith("attempt=4 engine=8 source=car_ui"))
        assertTrue(written.first().text.endsWith("attempt=4 engine=8 source=car_ui"))
        assertEquals(3, written.count { it.text.startsWith("AUDIO-PACING:") })
    }

    @Test fun reusedTidNeverReadsProcForRetiredOrSupersededEngine() {
        var active = 1L
        val samples = AudioScheduling { attempt, engine -> attempt == 7L && engine == active }
        fun line(sec: Long, engine: Long) = pacing(sec, 1200) + " attempt=7 engine=$engine source=carwith"
        fun sample(sec: Long) = samples.observe(line(sec, active), sec * 1_000_000_000L) {
            AudioScheduling.Stats(-16, "foreground", sec * 1000000, sec * 3000000)
        }
        assertNotNull(sample(5))
        active = 2
        assertNull(samples.observe(line(6, 1), 6_000_000_000L) { error("stale engine") })
        assertNull(samples.observe(line(7, 2).replace("periodic", "retired"), 7_000_000_000L) { error("dead thread") })
        val new = sample(8)!!
        assertTrue(new.contains("cpuMs=NA waitMs=NA"))
        assertTrue(new.endsWith("attempt=7 engine=2 source=carwith"))
        assertNull(samples.observe(line(9, 2), 9_000_000_000L) {
            active = 3
            AudioScheduling.Stats(-16, "background", 9000000, 27000000)
        })
        assertTrue(sample(10)!!.contains("waitMs=NA"))
    }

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

    @Test fun eventSamplingUsesOnlyTheLatestLivePumpAndLeavesPeriodicDeltasAlone() {
        val samples = AudioScheduling { attempt, engine -> attempt == 3L && engine == 7L }
        val scope = " attempt=3 engine=7 source=carwith"
        val line = pacing(5) + scope
        val stats = AudioScheduling.Stats(-16, "foreground", 123_000_000, 700_000_000, "hypercar-audio")
        samples.offer(line, 4)
        assertNotNull(samples.observe(line, 5_000_000_000, 4) { stats })
        val text = samples.pumpState(7, 4, 7_000_000_000) {
            assertEquals(95, it)
            stats.copy(group = "background", waitNs = 1_900_000_000)
        }
        assertTrue("pump=live pumpAgeMs=2000 tid=95 nice=-16 group=background cpuTotalMs=123 waitTotalMs=1900" in text)
        val next = pacing(10, 20) + scope
        samples.offer(next, 4)
        val delta = samples.observe(next, 10_000_000_000, 4) { stats.copy(waitNs = 2_000_000_000) }
        assertTrue("waitMs=1300" in delta!!)
        samples.offer(pacing(15, tid = 0) + " pumpTid=96" + scope, 4)
        val missing = samples.pumpState(7, 4, 16_000_000_000) {
            assertEquals(96, it)
            stats.copy(waitNs = null, group = "NA")
        }
        assertTrue("schedstat=unavailable cpuset=unavailable" in missing)
    }

    @Test fun eventSamplingRejectsRetiredStaleAndReusedThreadsWithoutLeakingTaskNames() {
        var active = 7L
        val samples = AudioScheduling { _, engine -> engine == active }
        val line = pacing(5) + " attempt=3 engine=7 source=carwith"
        val stats = AudioScheduling.Stats(-16, "foreground", 1000, 2000, "hypercar-audio")
        samples.offer(line, 4)
        fun noRead(engine: Long, epoch: Long, sec: Long = 6) =
            samples.pumpState(engine, epoch, sec * 1_000_000_000) { error("stale /proc read") }
        assertEquals("pump=no_window", noRead(8, 4))
        assertEquals("pump=no_window", noRead(7, 5))
        assertTrue("pump=stale" in noRead(7, 4, 16))
        assertEquals("pump=tid_reused", samples.pumpState(7, 4, 6_000_000_000) { stats.copy(comm = "private") })
        assertEquals("pump=comm_unavailable", samples.pumpState(7, 4, 6_000_000_000) { stats.copy(comm = null) })
        assertEquals("pump=window_changed", samples.pumpState(7, 4, 6_000_000_000) {
            samples.offer(line.replace("periodic", "retired"), 4)
            stats
        })
        assertEquals("pump=retired", noRead(7, 4))
        assertNull(samples.observe(line, 5_500_000_000, 4) { error("retired periodic window") })
        active = 8
        samples.offer(line.replace("engine=7", "engine=8"), 4)
        samples.offer(line, 4)
        assertEquals("pump=window_changed", samples.pumpState(8, 4, 6_000_000_000) {
            active = 9
            stats
        })
        assertEquals("pump=no_window", noRead(8, 4))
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

    @Test fun resumingLogsStartsFreshEvenWhenStreamAndThreadsStayTheSame() {
        val samples = AudioScheduling()
        fun sample(sec: Long, epoch: Long) = samples.observe(pacing(sec), sec * 1_000_000_000L, epoch) {
            AudioScheduling.Stats(-16, "foreground", sec * 2_000_000, sec * 1_000_000)
        }
        assertTrue(sample(5, 1)!!.contains("intervalMs=NA"))
        assertNull(sample(10, 1))
        assertTrue(sample(15, 2)!!.contains("intervalMs=NA cpuMs=NA waitMs=NA"))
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

    @Test fun reportsEncoderChangesAndWindowPeaksWithIndependentCounters() {
        val samples = AudioScheduling()
        fun sample(sec: Long, peak: Long = 4, nice: Int = -16, group: String = "foreground",
                   tid: Int = 96, stream: Int = 1, late: Long = 4): String? {
            val at = sec * 1_000_000_000
            val line = pacing(sec, late, stream) + " aac=${at - peak * 1_000_000},$at,$tid udp=NA"
            return samples.observe(line, at) {
                if (it == 95) AudioScheduling.Stats(-16, "foreground", sec * 1_000_000, sec * 2_000_000)
                else AudioScheduling.Stats(nice, group, sec * 3_000_000, sec * 4_000_000)
            }
        }
        val first = sample(5)!!
        assertTrue(first.contains("aacTid=96"))
        assertTrue(first.contains("aacWaitMs=NA"))
        assertNull(sample(10))
        val slow = sample(15, peak = 20)!!
        assertTrue(slow.contains("aacPeakMs=20"))
        assertTrue(slow.contains("waitMs=10"))
        assertTrue(slow.contains("aacCpuMs=15"))
        assertTrue(slow.contains("aacWaitMs=20"))
        assertTrue(sample(20, nice = -10)!!.contains("aacNice=-10"))
        assertTrue(sample(25, nice = -10, group = "background")!!.contains("aacGroup=background"))
        assertTrue(sample(30, tid = 97)!!.contains("aacWaitMs=NA"))
        assertTrue(sample(35, tid = 97, stream = 2)!!.contains("aacWaitMs=NA"))
        assertTrue(sample(40, tid = 97, stream = 2, late = 20)!!.contains("wakeLateMs=20"))
    }

    @Test fun absentInvalidOrInlineAacDoesNotReadAnotherThreadOrPollutePumpSamples() {
        for (aac in listOf("NA", "1,2", "2,1,96", "1,6000000000,96", "1,2,0", "1,2,95")) {
            val reads = mutableListOf<Int>()
            val line = AudioScheduling().observe(pacing(5) + " aac=$aac", 5_000_000_000) {
                reads.add(it)
                AudioScheduling.Stats(-16, "foreground", null, null)
            }
            assertEquals(listOf(95), reads)
            assertTrue(line!!.contains("tid=95"))
            assertFalse(line.contains("aacTid="))
        }
    }

    @Test fun reusedEncoderTidBreaksTheBaselineAndSteadySamplingStaysRateLimited() {
        val samples = AudioScheduling()
        fun sample(sec: Long, comm: String = "hypercar-aac"): String? {
            val at = sec * 1_000_000_000
            return samples.observe(pacing(sec) + " aac=${at - 1_000_000},$at,96", at) {
                AudioScheduling.Stats(-16, "foreground", null, sec * 1_000_000, if (it == 95) "hypercar-audio" else comm)
            }
        }
        assertTrue(sample(5)!!.contains("aacTid=96"))
        for (sec in 10L..30L step 5) assertNull(sample(sec))
        assertTrue(sample(35)!!.contains("aacWaitMs=5"))
        assertNull(sample(40, "other-thread"))
        val restarted = sample(45)!!
        assertTrue(restarted.contains("waitMs=5"))
        assertTrue(restarted.contains("aacWaitMs=NA"))
    }
}
