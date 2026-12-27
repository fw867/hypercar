package io.github.hypercar.autowake

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProjectionHeartbeatTest {
    private var epoch: Long? = 1
    private var time = 0L
    private var suspendMs = 0L
    private val lines = mutableListOf<Pair<Long, String>>()
    private fun session(engine: Long) = ProjectionHeartbeat.Session(
        engine, { epoch }, { line, id -> lines += id to line },
        clock = { ProjectionHeartbeat.Clock(time, time - suspendMs) },
    )

    @Test fun exactThresholdIsRecordedOnceEvenIfTheJobIsImmediatelyCancelled() = runTest {
        val heartbeat = session(7)
        val job = launch(start = CoroutineStart.UNDISPATCHED) { heartbeat.main.watch { true } }
        time = 1_199
        advanceTimeBy(500)
        runCurrent()
        assertTrue(lines.isEmpty())
        time += 1_200
        advanceTimeBy(500)
        runCurrent()
        job.cancelAndJoin()
        val line = lines.single().second
        assertTrue("engine=7 scheduler=main" in line && "phase=observed" in line)
        assertTrue("elapsed_gap_ms=1200" in line && "suspend_ms=0" in line)
    }

    @Test fun cancelDuringDelayRecordsUnobservedTailWithoutAnotherTick() = runTest {
        val heartbeat = session(8)
        val job = launch(start = CoroutineStart.UNDISPATCHED) { heartbeat.worker.watch { true } }
        time = 2_250
        suspendMs = 1_750
        job.cancelAndJoin()
        val line = lines.single().second
        assertTrue("engine=8 scheduler=worker" in line && "phase=tail" in line)
        assertTrue("elapsed_gap_ms=2250 uptime_gap_ms=500 suspend_ms=1750" in line)
    }

    @Test fun retirementClosesBothMonitorsBeforeDelayedJobsResume() = runTest {
        val old = session(9)
        val jobs = listOf(old.main, old.worker).map {
            launch(start = CoroutineStart.UNDISPATCHED) { it.watch { false } }
        }
        time = 2_250
        old.finish()
        assertEquals(2, lines.size)
        val replacement = session(10)
        time += 5_000
        jobs.forEach { it.cancelAndJoin() }
        old.finish()
        replacement.main.sample(ending = false)
        assertEquals(3, lines.size)
        assertTrue(lines.take(2).all { "engine=9 " in it.second && "phase=tail elapsed_ms=2250 " in it.second })
        assertTrue("engine=10 scheduler=main" in lines.last().second)
    }

    @Test fun powerQueriesFollowTheImmutableGapAndNeverRunForTheTail() {
        val order = mutableListOf<String>()
        val heartbeat = ProjectionHeartbeat.Session(9, { epoch }, { _, _ -> order += "gap" },
            onObserved = { session, scheduler, at, id -> order += "${session.engine} $scheduler $at $id" },
            clock = { ProjectionHeartbeat.Clock(time, time) })
        time = 2_241
        heartbeat.main.sample(ending = false)
        heartbeat.finish()
        assertEquals(listOf("gap", "9 main 2241 1", "gap"), order)
    }

    @Test fun gapsCannotSpanClearPauseOrResume() {
        val heartbeat = session(11)
        for (next in listOf(2L, null, 4L)) {
            time += 2_000
            epoch = next
            heartbeat.main.sample(ending = false)
        }
        assertTrue(lines.isEmpty())
        time += 1_500
        heartbeat.finish()
        assertEquals(4L, lines.single().first)
        assertTrue("elapsed_gap_ms=1500" in lines.single().second)
    }

    @Test fun keeperHeadHandlesUnsignedWrapStopsAndNewLogOrProjectionBaselines() {
        val checks = session(7).diagnostics
        assertTrue("keeperDeltaFrames=NA" in checks.progress(1, 10, -10))
        assertTrue("keeperDeltaFrames=14 keeperIntervalMs=20" in checks.progress(1, 30, 4))
        assertTrue("keeperDeltaFrames=0" in checks.progress(1, 60, 4))
        assertTrue("keeperDeltaFrames=NA" in checks.progress(1, 80, 1))
        assertTrue("keeperDeltaFrames=NA keeperIntervalMs=NA" in checks.progress(2, 90, 8))
        assertTrue("keeperDeltaFrames=NA" in session(8).diagnostics.progress(2, 105, 12))
    }

    @Test fun gapEnrichmentIsCoalescedAndStaleProbesCannotPublishAcrossReconnectOrClear() = runTest {
        val checks = session(7).diagnostics
        val seen = mutableListOf<String>()
        val emitted = mutableListOf<String>()
        var live = true
        backgroundScope.launch {
            checks.collect({ live && it == epoch }, { event ->
                seen += event.reason
                if (event.reason == "foreground") epoch = 2
                if (event.reason == "worker") live = false
                event.reason
            }, { text, _ -> emitted += text })
        }
        fun send(reason: String, at: Long, id: Long? = epoch) {
            checks.request(reason, at, id)
            runCurrent()
        }
        send("background", 1)
        send("main", 2000)
        send("worker", 2020)
        send("foreground", 2100)
        send("background", 2200, 1)
        send("main", 2250, null)
        send("worker", 2300)
        send("main", 4000)
        assertEquals(listOf("background", "main", "foreground", "worker"), seen)
        assertEquals(listOf("background", "main"), emitted)
    }

    @Test fun unavailableDiagnosticDoesNotCancelSubsequentProjectionChecks() = runTest {
        val checks = session(7).diagnostics
        val emitted = mutableListOf<String>()
        backgroundScope.launch {
            checks.collect({ true }, {
                if (it.reason == "foreground") throw SecurityException()
                it.reason
            }, { line, _ -> emitted += line })
        }
        checks.request("foreground", 10, 1)
        runCurrent()
        checks.request("background", 20, 1)
        runCurrent()
        assertEquals(listOf("background"), emitted)
    }
}
