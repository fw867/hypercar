package io.github.hypercar.shizuku

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ShizukuAuthorizationTest {
    @Test fun installGrantRevokeRegrantAndServiceDeathShareOneState() {
        var binder: Any? = null
        var allowed = false
        var queries = 0
        val auth = ShizukuAuthorization(Executor { it.run() }, { binder }, { queries++; allowed })
        auth.recordInstallation(false)
        assertEquals(ShizukuState.NotInstalled, auth.state.value)
        assertFalse(auth.verify())
        auth.recordInstallation(true)
        assertEquals(ShizukuState.NotRunning, auth.state.value)
        binder = Any()
        assertFalse(auth.verify())
        assertEquals(ShizukuState.NotGranted, auth.state.value)
        allowed = true
        assertTrue(auth.verify())
        val first = auth.revision
        repeat(500) { assertSame(binder, auth.grantedBroker) }
        assertEquals(2, queries)
        allowed = false
        assertFalse(auth.verify())
        assertNull(auth.grantedBroker)
        allowed = true
        assertTrue(auth.verify())
        assertTrue(auth.revision > first)
        binder = null
        assertNull(auth.grantedBroker)
        auth.invalidate()
        assertEquals(ShizukuState.NotRunning, auth.state.value)
    }

    @Test fun obsoleteGrantOrDenialCannotReplaceFreshResultEvenOnSameBroker() {
        for (replace in listOf(true, false)) for (allowed in listOf(true, false)) {
            val jobs = java.util.concurrent.LinkedBlockingQueue<Runnable>()
            var binder = Any()
            var reply = allowed
            val auth = ShizukuAuthorization(Executor { jobs.add(it) }, { binder }, { reply }, 3000)
            val callers = Executors.newFixedThreadPool(2)
            try {
                val old = callers.submit<Boolean> { auth.verify() }
                val slow = jobs.poll(1, TimeUnit.SECONDS)!!
                if (replace) binder = Any() else auth.invalidate()
                val fresh = callers.submit<Boolean> { auth.verify() }
                jobs.poll(1, TimeUnit.SECONDS)!!.run()
                assertEquals(allowed, fresh.get(1, TimeUnit.SECONDS))
                val revision = auth.revision
                reply = !allowed
                slow.run()
                assertFalse(old.get(1, TimeUnit.SECONDS))
                assertEquals(allowed, auth.grantedBroker != null)
                assertEquals(revision, auth.revision)
            } finally { callers.shutdownNow() }
        }
    }

    @Test fun lateDialogAndDeathCallbacksCannotInvalidateTheNextGrant() {
        var binder = Any()
        var allowed = false
        val auth = ShizukuAuthorization(Executor { it.run() }, { binder }, { allowed })
        assertFalse(auth.verify())
        val old = auth.beginRequest(auth.revision)!!
        val active = auth.beginRequest(auth.revision)!!
        assertNotEquals(old, active)
        assertFalse(auth.finishRequest(old))
        assertTrue(auth.finishRequest(active))
        allowed = true
        val first = requireNotNull(auth.verifyGrant())
        assertFalse(auth.finishRequest(active))
        assertSame(first, auth.verifyGrant())
        allowed = false
        assertFalse(auth.verify())
        val previousBroker = auth.beginRequest(auth.revision)!!
        binder = Any()
        allowed = true
        val replacement = requireNotNull(auth.verifyGrant())
        assertFalse(auth.syncBroker()) // delayed death callback for the previous Binder
        assertFalse(auth.finishRequest(previousBroker))
        assertSame(replacement, auth.currentGrant)
        assertNotSame(first, replacement)
    }

    @Test fun returnedFromSettingsBeforeDialogCallbackPreservesAlreadyVerifiedGrant() {
        var allowed = false
        val auth = ShizukuAuthorization(Executor { it.run() }, { this }, { allowed })
        assertFalse(auth.verify())
        val code = auth.beginRequest(auth.revision)!!
        allowed = true
        auth.refresh()
        val live = requireNotNull(auth.currentGrant)
        assertFalse(auth.finishRequest(code))
        assertSame(live, auth.currentGrant)
        allowed = false
        assertFalse(auth.verify())
        allowed = true
        assertNotSame(live, auth.verifyGrant())
    }

    @Test fun wakeCanWaitForTheLastRetryButCannotAuthorizeItself() = runTest {
        var now = 0L
        var slow = true
        val auth = ShizukuAuthorization(Executor { it.run() }, { this }, {
            if (slow) now += TimeUnit.SECONDS.toNanos(1)
            true
        }, nanoTime = { now })
        assertFalse(auth.verify())
        val wake = async { auth.awaitWakeGrant() }
        delay(2_900)
        assertFalse(wake.isCompleted)
        slow = false
        now += TimeUnit.SECONDS.toNanos(1)
        val live = requireNotNull(auth.verifyGrant())
        delay(1)
        assertTrue(wake.isCompleted)
        wake.await()
        assertSame(live, auth.currentGrant)
        auth.invalidate()
        val denied = async { auth.awaitWakeGrant() }
        delay(1_601)
        assertTrue(denied.isCompleted)
        denied.await()
        assertNull(auth.currentGrant)
    }

    @Test fun brokerRestartJustBeforeWakeTimeoutKeepsTheOriginalWake() = runTest {
        var binder = Any()
        var now = 0L
        var slow = true
        val auth = ShizukuAuthorization(Executor { it.run() }, { binder }, {
            if (slow) now += TimeUnit.SECONDS.toNanos(1)
            true
        }, nanoTime = { now })
        assertFalse(auth.verify())
        val old = requireNotNull(auth.claimRetry())
        val wake = async { auth.awaitWakeGrant() }
        delay(1_599)
        binder = Any()
        assertTrue(auth.syncBroker())
        delay(100)
        assertFalse(wake.isCompleted)
        assertFalse(auth.retry(old))
        slow = false
        val replacement = requireNotNull(auth.verifyGrant())
        delay(1)
        assertTrue(wake.isCompleted)
        wake.await()
        assertSame(replacement, auth.currentGrant)
    }

    @Test fun blockedRetryCannotPublishAcrossDialogOrBrokerReplacement() {
        for (restart in listOf(false, true)) for (obsolete in listOf(false, true)) {
            val workers = Executors.newFixedThreadPool(2)
            val caller = Executors.newSingleThreadExecutor()
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val done = CountDownLatch(1)
            var binder = Any()
            var now = 0L
            var attempts = 0
            var allowed = false
            val auth = ShizukuAuthorization(Executor { task ->
                val ordinal = ++attempts
                workers.execute { task.run(); if (ordinal == 3) done.countDown() }
            }, { binder }, {
                when (attempts) {
                    2 -> { now += TimeUnit.SECONDS.toNanos(5); true }
                    3 -> { started.countDown(); release.await(4, TimeUnit.SECONDS); obsolete }
                    else -> allowed
                }
            }, 3000, { now })
            try {
                assertFalse(auth.verify())
                val code = requireNotNull(auth.beginRequest(auth.revision))
                assertFalse(auth.verify())
                val owner = requireNotNull(auth.claimRetry())
                now += TimeUnit.SECONDS.toNanos(1)
                val late = caller.submit<Boolean> { auth.retry(owner) }
                assertTrue(started.await(1, TimeUnit.SECONDS))
                if (restart) binder = Any()
                assertEquals(!restart, auth.finishRequest(code))
                assertFalse(late.get(1, TimeUnit.SECONDS))
                allowed = true
                val fresh = requireNotNull(auth.verifyGrant())
                auth.releaseRetry(owner)
                release.countDown()
                assertTrue(done.await(1, TimeUnit.SECONDS))
                assertFalse(auth.finishRequest(code))
                assertSame(fresh, auth.currentGrant)
                assertEquals(ShizukuState.Ready, auth.state.value)
                assertFalse(auth.retryNeeded())
            } finally { release.countDown(); workers.shutdownNow(); caller.shutdownNow() }
        }
    }

    @Test fun oldRetryCannotProbeOrCancelTheNextBrokersRecovery() {
        var binder = Any()
        var now = 0L
        var queries = 0
        var timeout = true
        val auth = ShizukuAuthorization(Executor { it.run() }, { binder }, {
            queries++
            if (timeout) now += TimeUnit.SECONDS.toNanos(1)
            true
        }, nanoTime = { now })
        assertFalse(auth.verify())
        val old = requireNotNull(auth.claimRetry())
        assertNull(auth.claimRetry())
        binder = Any()
        assertFalse(auth.verify())
        val fresh = requireNotNull(auth.claimRetry())
        now += TimeUnit.SECONDS.toNanos(1)
        timeout = false
        assertFalse(auth.retry(old))
        auth.releaseRetry(old)
        assertEquals(2, queries)
        assertNull(auth.claimRetry())
        assertFalse(auth.retry(fresh))
        val recovered = requireNotNull(auth.currentGrant)
        assertSame(binder, recovered.binder)
        assertFalse(auth.retry(fresh))
        assertSame(recovered, auth.currentGrant)
        assertEquals(3, queries)
    }

    @Test fun timeoutCanRecoverOnSameBinderBeforeOldWorkerReturns() {
        for (oldReply in listOf(true, false)) {
            val worker = Executors.newFixedThreadPool(2)
            val release = CountDownLatch(1)
            val started = CountDownLatch(1)
            val finished = CountDownLatch(1)
            val queries = java.util.concurrent.atomic.AtomicInteger()
            var now = 0L
            var submitted = 0
            val auth = ShizukuAuthorization(Executor { task ->
                val ordinal = ++submitted
                worker.execute {
                    task.run()
                    if (ordinal == 2) finished.countDown()
                }
            }, { this }, {
                if (queries.incrementAndGet() == 2) {
                    started.countDown()
                    release.await(3, TimeUnit.SECONDS)
                    oldReply
                } else true
            }, timeoutMs = 150, nanoTime = { now })
            try {
                val first = requireNotNull(auth.verifyGrant())
                assertFalse(auth.verify())
                assertTrue(started.await(1, TimeUnit.SECONDS))
                assertTrue(auth.retryNeeded())
                assertNull(auth.currentGrant)
                repeat(50) { assertFalse(auth.verify()) }
                assertEquals(2, queries.get())
                now += TimeUnit.SECONDS.toNanos(1)
                val recovered = requireNotNull(auth.verifyGrant())
                assertNotSame(first, recovered)
                assertFalse(auth.retryNeeded())
                release.countDown()
                assertTrue(finished.await(1, TimeUnit.SECONDS))
                assertSame(recovered, auth.currentGrant)
                assertSame(recovered, auth.verifyGrant())
            } finally { release.countDown(); worker.shutdownNow() }
        }
    }

    @Test fun timeoutDoesNotQueueMoreChecksOrPublishLateGrant() {
        val jobs = mutableListOf<Runnable>()
        var now = 0L
        val auth = ShizukuAuthorization(Executor { jobs.add(it) }, { this }, { true }, 30, { now })
        assertFalse(auth.verify())
        repeat(50) { assertFalse(auth.verify()) }
        assertEquals(1, jobs.size)
        jobs.single().run()
        assertNull(auth.grantedBroker)
        now += TimeUnit.SECONDS.toNanos(1)
        assertFalse(auth.verify())
        assertEquals(2, jobs.size)
    }

    @Test fun concurrentReadersShareOneInFlightCheck() {
        val worker = Executors.newSingleThreadExecutor()
        val callers = Executors.newFixedThreadPool(2)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val queries = java.util.concurrent.atomic.AtomicInteger()
        val secondReader = CountDownLatch(1)
        val auth = ShizukuAuthorization(worker, { if (started.count == 0L) secondReader.countDown(); this }, {
            queries.incrementAndGet()
            started.countDown()
            release.await(2, TimeUnit.SECONDS)
        }, 3000)
        try {
            val first = callers.submit<Boolean> { auth.verify() }
            assertTrue(started.await(1, TimeUnit.SECONDS))
            val second = callers.submit<Boolean> { auth.verify() }
            assertTrue(secondReader.await(1, TimeUnit.SECONDS))
            release.countDown()
            assertTrue(first.get(1, TimeUnit.SECONDS))
            assertTrue(second.get(1, TimeUnit.SECONDS))
            assertEquals(1, queries.get())
        } finally {
            release.countDown()
            callers.shutdownNow()
            worker.shutdownNow()
        }
    }
}
