package io.github.hypercar.bluetooth

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DiscoverableWindowTest {
    @Test fun rejectedStartIsReportedOnlyAfterTokenCleanup() = runTest {
        val calls = mutableListOf<String>()
        val outcome = runDiscoverableWindow(
            start = { calls.add("start"); false },
            keepOpen = { error("a failed start has no window") },
            stop = { delay(10); calls.add("cleanup") },
        )
        assertEquals(listOf("start", "cleanup"), calls)
        assertEquals(DiscoverableWindowResult.START_FAILED, outcome)
    }

    @Test fun secondWindowInTheSameAttemptUsesTheRemainingRenewals() = runTest {
        val budget = DiscoverabilityRenewalBudget()
        val renewals = mutableListOf<Long>()
        fun open(keepOpen: () -> Boolean) = launch {
            runDiscoverableWindow(start = { true }, keepOpen = keepOpen,
                renew = { renewals.add(testScheduler.currentTime) }, renewalBudget = budget, stop = {})
        }

        var firstStillUseful = true
        val first = open { firstStillUseful }
        advanceTimeBy(30_000)
        firstStillUseful = false
        advanceTimeBy(1_000)
        assertTrue(first.isCompleted)
        val second = open { true }
        advanceTimeBy(105_001)
        assertTrue(second.isCompleted)
        assertEquals(listOf(25_000L, 56_000L, 81_000L), renewals)
    }

    @Test fun renewsThreeTimesAndKeepsTheFinalWindowBounded() = runTest {
        val renewals = mutableListOf<Long>()
        var stoppedAt = -1L
        val job = launch {
            runDiscoverableWindow(start = { true }, keepOpen = { true },
                renew = { renewals.add(testScheduler.currentTime) },
                stop = { stoppedAt = testScheduler.currentTime })
        }
        advanceTimeBy(105_001)
        assertTrue(job.isCompleted)
        assertEquals(listOf(25_000L, 50_000L, 75_000L), renewals)
        assertEquals(105_000L, stoppedAt)
    }

    @Test fun cancellationAlwaysFinishesTokenCleanup() = runTest {
        var started = false
        var cleaned = false
        val job = launch {
            runDiscoverableWindow(start = { started = true; true }, keepOpen = { true }, stop = {
                delay(10)
                cleaned = true
            })
        }
        runCurrent()
        assertTrue(started)
        job.cancelAndJoin()
        assertTrue(cleaned)
    }

    @Test fun failedRenewLeavesTheOriginalThirtySecondWindowIntact() = runTest {
        var renewals = 0
        var stoppedAt = -1L
        var recoveryAt = -1L
        val job = launch {
            val outcome = runDiscoverableWindow(start = { true }, keepOpen = { true },
                renew = { renewals++; false }, stop = { stoppedAt = testScheduler.currentTime })
            assertEquals(DiscoverableWindowResult.RENEWAL_FAILED, outcome)
            assertEquals(30_000L, stoppedAt)
            recoveryAt = testScheduler.currentTime
        }
        advanceTimeBy(29_999)
        assertEquals(-1L, recoveryAt)
        advanceTimeBy(2)
        assertTrue(job.isCompleted)
        assertEquals(1, renewals)
        assertEquals(30_000L, stoppedAt)
        assertEquals(stoppedAt, recoveryAt)
    }

    @Test fun cancellingImmediatelyBeforeRenewalDoesNotExtendTheWindow() = runTest {
        var ready = true
        var renewals = 0
        val job = launch {
            runDiscoverableWindow(start = { true }, keepOpen = { ready }, renew = { renewals++; true }, stop = {})
        }
        advanceTimeBy(24_999)
        ready = false
        advanceTimeBy(2)
        assertTrue(job.isCompleted)
        assertEquals(0, renewals)
    }

    @Test fun windowExpiresAfterThirtySecondsEvenWithoutSession() = runTest {
        var stoppedAt = -1L
        val job = launch {
            runDiscoverableWindow(start = { true }, keepOpen = { true }, stop = {
                stoppedAt = testScheduler.currentTime
            })
        }
        runCurrent()
        advanceTimeBy(29_999)
        assertTrue(job.isActive)
        advanceTimeBy(1)
        runCurrent()
        assertTrue(job.isCompleted)
        assertEquals(30_000L, stoppedAt)
    }

    @Test fun losingReadinessClosesWindowBeforeTimeout() = runTest {
        var ready = true
        var stopped = false
        val job = launch {
            runDiscoverableWindow(start = { true }, keepOpen = { ready }, stop = { stopped = true })
        }
        runCurrent()
        ready = false
        advanceTimeBy(250)
        runCurrent()
        assertTrue(job.isCompleted)
        assertTrue(stopped)
    }

    @Test fun cancellationDuringStartStillCleansTheToken() = runTest {
        var cleaned = false
        val job = launch {
            runDiscoverableWindow(start = { cancel(); true }, keepOpen = { true }, stop = { cleaned = true })
        }
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(cleaned)
    }
}
