package io.github.hypercar.iap2

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test

class Iap2ServiceResultTest {
    @Test fun lastProbeTimeoutAndPositiveBroadcastWakeTheIdleWorkerInEitherOrder() {
        for (beforeTimeout in listOf(false, true)) {
            var wakes = 0
            val scan = AutoServiceWake { wakes++ }
            scan.begin("AA")
            if (beforeTimeout) scan.report("aa")
            assertEquals(0, wakes)
            scan.finish(false)
            if (!beforeTimeout) scan.report("AA")
            scan.report("AA")
            assertEquals(1, wakes)
            assertEquals("AA", scan.close())
            scan.report("BB")
            assertEquals(1, wakes)
        }
    }

    @Test fun successfulProbeIsNotInterruptedAndRetiredScansCannotWakeTheNextRound() {
        var wakes = 0
        val scan = AutoServiceWake { wakes++ }
        scan.begin("AA")
        scan.bonded("AA")
        scan.report("AA")
        scan.finish(true)
        assertNull(scan.close())
        scan.bonded("BB")
        scan.report("AA")
        assertEquals(0, wakes)
        val next = AutoServiceWake { wakes++ }
        next.begin("AA")
        next.report("BB")
        assertEquals(1, wakes)
        next.finish(false)
        assertEquals("BB", next.close())
    }

    @Test fun automaticPairingCanWakeAnIdleScanWithoutProvidingServiceEvidence() {
        var wakes = 0
        val scan = AutoServiceWake { wakes++ }
        scan.bonded("BB")
        assertEquals(1, wakes)
        assertNull(scan.close())
    }

    @Test fun idleUuidWakeRechecksTheCacheWithoutTrustingBroadcastOrBlockingAcl() {
        var wakes = 0
        val scan = AutoServiceWake { wakes++ }
        scan.report("AA")
        assertEquals(1, wakes)
        assertEquals("AA", scan.close())
        var elapsed = 0L
        scan.awaitCache({ true }, { elapsed >= 100L }) { elapsed += it; false }
        assertEquals(150L, elapsed)
        elapsed = 0
        scan.awaitCache({ true }, { false }) { elapsed += it; false }
        assertEquals(300L, elapsed)
        scan.awaitCache({ false }, { error("retired scan") }) { error("retired scan") }
        scan.awaitCache({ true }, { false }) { elapsed += it; true }
        assertEquals(350L, elapsed)
    }

    @Test fun blockingSelectedProbeDoesNotHoldTheDialWorkerOrPublishAfterEarlyRetry() {
        val diagnostics = SelectedServiceDiagnostics()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val result = AtomicReference<String?>("unfinished")
        val caller = Thread.currentThread()
        val thread = AtomicReference<Thread>()
        diagnostics.schedule(2500, { 0 }, { true }) { valid ->
            thread.set(Thread.currentThread())
            result.set(SelectedServiceDiagnostics.inspect(false, valid, { null }) {
                started.countDown()
                release.await(3, TimeUnit.SECONDS)
                "present"
            })
            finished.countDown()
        }
        try {
            assertTrue(started.await(2, TimeUnit.SECONDS))
            assertNotSame(caller, thread.get())
            diagnostics.cancel()
        } finally {
            release.countDown()
        }
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        assertNull(result.get())
    }

    @Test fun lateDiagnosticCannotIssueFetchAcrossDeadlineOrReplacement() {
        val diagnostics = SelectedServiceDiagnostics()
        var now = 0L
        val jobs = mutableListOf<Runnable>()
        val executor = java.util.concurrent.Executor { jobs.add(it) }
        diagnostics.schedule(2500, { now }, { true }, executor) { fail("old check") }
        diagnostics.schedule(2500, { now }, { true }, executor) { valid ->
            assertNull(SelectedServiceDiagnostics.inspect(false, valid,
                { now = 2500; null }) { error("late SDP") })
        }
        jobs.forEach { it.run() }
        assertEquals(2500L, now)
        diagnostics.schedule(2500, { now }, { true }, executor) { fail("expired check") }
        jobs.last().run()
    }

    @Test fun selectedServiceCheckRunsOncePerFailedRoundAndNeverForAuto() {
        val diagnostics = SelectedServiceDiagnostics()
        val selected = RfcommCarSelection(4, "Tucson")
        assertFalse(diagnostics.claim(1, 2, selected.copy(target = null)))
        assertTrue(diagnostics.claim(1, 2, selected))
        assertFalse(diagnostics.claim(1, 2, selected))
        assertTrue(diagnostics.claim(1, 2, selected.copy(generation = 6)))
        assertTrue(diagnostics.claim(1, 3, selected.copy(generation = 6)))
        assertTrue(diagnostics.claim(2, 3, selected.copy(generation = 6)))
    }

    @Test fun diagnosticsNeverFetchForKnownCarOrCachedCaff() {
        val reconnect = SelectedServiceDiagnostics.inspect(true, { true }, { null }) { error("reconnect") }
        assertTrue(reconnect!!.contains("fetch=reconnect_cache_only"))
        val hit = SelectedServiceDiagnostics.inspect(false, { true },
            { listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID) }) { error("cache hit") }
        assertTrue(hit!!.contains("services=[caff]"))
    }

    @Test fun diagnosticTimeoutIsDistinctFromAbsenceAndReportsLateCache() {
        var fetched = false
        val result = SelectedServiceDiagnostics.inspect(false, { true }, {
            if (fetched) listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID) else emptyList()
        }) { fetched = true; "timeout" }
        assertTrue(result!!.contains("cache_before=false fetch=timeout cache_after=true"))
        assertFalse(result.contains("absent"))
    }

    @Test fun targetChangeDuringSelectedSdpDropsResult() {
        var current = true
        assertNull(SelectedServiceDiagnostics.inspect(false, { current }, { null }) {
            current = false
            "present"
        })
    }

    @Test fun freshUuidResultDoesNotDependOnTheAndroidCacheCatchingUp() {
        assertTrue(Iap2Bluetooth.ServiceResult.fromProbe(4, "present", cached = false, checkedAt = 100).available)
        assertTrue(Iap2Bluetooth.ServiceResult.fromProbe(4, "timeout", cached = true, checkedAt = 100).available)
        assertFalse(Iap2Bluetooth.ServiceResult.fromProbe(4, "absent", cached = false, checkedAt = 100).available)
    }

    @Test fun aTemporaryFailureExpiresAndTargetChangesInvalidateBothResults() {
        val missed = Iap2Bluetooth.ServiceResult.fromProbe(4, "timeout", cached = false, checkedAt = 100)
        val found = Iap2Bluetooth.ServiceResult.fromProbe(4, "present", cached = false, checkedAt = 100)
        assertTrue(missed.canReuse(4, 10_099))
        assertFalse(missed.canReuse(4, 10_100))
        assertTrue(found.canReuse(4, 10_100))
        assertFalse(missed.canReuse(5, 101))
        assertFalse(found.canReuse(5, 101))
    }
}
