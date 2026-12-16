package io.github.hypercar.spike

import io.github.hypercar.spike.MapShellRecovery.Lane
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class MapShellRecoveryTest {
    @Test fun onlyConsecutiveMissingCallbacksRebuildAndBackoffIsBounded() {
        val state = MapShellRecovery()
        val access = Any()
        var now = 0L
        for ((index, wait) in listOf(1000L, 2000L, 4000L, 8000L, 15000L, 15000L).withIndex()) {
            assertEquals(if (index < 4) Lane.SHARED else Lane.MAP, state.begin(access, now))
            assertEquals(wait, state.failed(access, now, callbackTimeout = index != 1))
            now += wait
            assertNull(state.begin(access, now - 1))
        }
        state.ready(access)
        assertEquals(Lane.SHARED, state.begin(access, now - 1))
    }

    @Test fun regrantRestartsImmediatelyAndOldCompletionCannotChangeNewRetry() {
        val state = MapShellRecovery()
        val old = Any()
        val fresh = Any()
        state.begin(old, 0)
        state.failed(old, 0, true)
        assertEquals(Lane.SHARED, state.begin(fresh, 1))
        assertEquals(1000L, state.failed(fresh, 2, true))
        state.ready(old)
        assertEquals(0L, state.failed(old, 3, true))
        assertNull(state.begin(fresh, 1001))
        assertEquals(Lane.SHARED, state.begin(fresh, 1002))
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun onlyMissingMapCallbacksUseTheShortWindow() = runTest {
        val request = CompletableDeferred(true)
        val result = CompletableDeferred<String>()
        val signal = CompletableDeferred<Unit>()
        val shared = async { awaitUserServiceBinding(request, result, 12_000) }
        assertEquals(CALLBACK_TIMEOUT, awaitUserServiceBinding(request, result, 12_000, mapCallback = signal))
        assertEquals(4000L, testScheduler.currentTime)
        val next = async { awaitUserServiceBinding(request, result, 12_000, mapCallback = signal) }
        delay(3999)
        signal.complete(Unit)
        delay(1000)
        result.complete("connected")
        assertEquals("connected", next.await())
        assertEquals("connected", shared.await())
    }

    @Test fun hostAndPublishTimeoutDoNotCountAsMissingCallback() = runTest {
        val attempt = UserServiceBinding()
        attempt.finished.complete(true)
        val pending = CompletableDeferred<String>()
        suspend fun result() = awaitUserServiceBinding(attempt.finished, pending, 12_000, attempt::stage)
        assertEquals(CALLBACK_TIMEOUT, result())
        attempt.callbackReceived.complete(Unit)
        assertTrue(result().endsWith("stage=host"))
        attempt.hostChecked = true
        assertTrue(result().endsWith("stage=publish"))
    }

    @Test fun lateMapCallbackCannotAttachAndFreshBindingWorks() = runTest {
        val request = CompletableDeferred(true)
        val callback = CompletableDeferred<String?>()
        val timedOut = awaitMapHost(request, callback, { true }) { error("late attach") }
        assertNull(timedOut.host)
        assertTrue(timedOut.diagnostic.contains("stage=callback reason=timeout"))
        val next = CompletableDeferred<String?>()
        val fresh = async { awaitMapHost(request, next, { true }) { it } }
        callback.complete("old")
        next.complete("new")
        assertEquals("new", fresh.await().host)
    }

    @Test fun sharedServiceOrGrantChangePreventsIsolatedPublication() = runTest {
        val request = CompletableDeferred(true)
        val callback = CompletableDeferred<String?>("shell")
        assertNull(awaitMapHost(request, callback, { false }) { error("stale attach") }.host)
        var current = true
        val result = awaitMapHost(request, callback, { current }) {
            delay(10)
            current = false
            it
        }
        assertNull(result.host)
        assertTrue(result.diagnostic.contains("stage=host reason=expired"))
    }
}
