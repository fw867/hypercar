package io.github.hypercar.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CarWithEntryGateTest {
    @Test fun fallbackRechecksAdmissionAfterTheSourceRecovers() = runBlocking {
        val gate = CarWithEntryGate {}
        gate.begin(41)
        val inShell = CompletableDeferred<Unit>()
        val shellReturned = CompletableDeferred<Unit>()
        var recovered = false
        val result = async {
            gate.launch(41, { inShell.complete(Unit); shellReturned.await(); false },
                fallback = { error("recovered source must not reopen") }, canFallback = { !recovered })
        }
        inShell.await()
        recovered = true
        shellReturned.complete(Unit)
        assertFalse(result.await())
    }
    @Test fun repeatedDisplayCallbacksLaunchOnlyOncePerConnectionAttempt() {
        val gate = CarWithEntryGate {}
        gate.begin(41)
        assertTrue(gate.claimInitialLaunch(41))
        assertFalse(gate.claimInitialLaunch(41))
        assertTrue(gate.claimReopen(41, startup = true))
        gate.retire(41)
        gate.begin(42, CarWithSourceProvider.Xiaomi)
        assertFalse(gate.claimInitialLaunch(41))
        assertTrue(gate.claimInitialLaunch(42))
    }

    @Test fun sameAttemptReopensThePinnedProviderAndRetiredAttemptCannotSeeTheNewProvider() {
        val gate = CarWithEntryGate {}
        gate.begin(41, CarWithSourceProvider.Oppo)
        assertEquals(CarWithSourceProvider.Oppo, gate.provider(41))
        assertTrue(gate.claimReopen(41, startup = true))
        assertEquals(CarWithSourceProvider.Oppo, gate.provider(41))
        gate.retire(41)
        assertNull(gate.provider(41))
        gate.begin(42, CarWithSourceProvider.Xiaomi)
        assertNull(gate.provider(41))
        assertEquals(CarWithSourceProvider.Xiaomi, gate.provider(42))
        gate.begin(43)
        assertNull(gate.provider(42))
        assertNull(gate.provider(43))
    }

    @Test fun startupRetryIsBoundedAndIndependentOfCanvasReopen() {
        val gate = CarWithEntryGate {}
        gate.begin(1)
        assertTrue(gate.claimReopen(1, startup = true))
        assertFalse(gate.claimReopen(1, startup = true))
        assertTrue(gate.claimReopen(1))
        assertFalse(gate.claimReopen(1))
        gate.retire(1)
        assertFalse(gate.claimReopen(1, startup = true))
        gate.begin(2)
        assertTrue(gate.claimReopen(2, startup = true))
        gate.begin(3)
        assertTrue(gate.claimReopen(3))
        assertTrue(gate.claimReopen(3, startup = true))
        assertFalse(gate.claimReopen(3))
        assertFalse(gate.claimReopen(3, startup = true))
        assertFalse(gate.claimReopen(2, startup = true))
    }

    @Test fun pauseDuringShizukuFailureDiscardsFallbackEvenAfterSameAddressReinvites() = runBlocking {
        for (reinvite in listOf(false, true)) {
            val stopped = mutableListOf<Long>()
            val gate = CarWithEntryGate { stopped += it }
            val inShell = CompletableDeferred<Unit>()
            val result = CompletableDeferred<Boolean>()
            val intents = mutableListOf<Long>()
            gate.begin(11)
            assertTrue(gate.claimReopen(11))
            val old = async {
                gate.launch(11, { inShell.complete(Unit); result.await() }, { intents += 11L })
            }
            inShell.await()
            gate.retire(11)
            assertEquals(listOf(11L), stopped)
            if (reinvite) gate.begin(12)
            result.complete(false)
            old.await()
            assertTrue(intents.isEmpty())
            assertFalse(gate.claimReopen(11))
            if (reinvite) {
                gate.retire(11)
                assertEquals(listOf(11L), stopped)
                assertTrue(gate.claimReopen(12))
                gate.launch(12, { false }, { intents += 12L })
                assertEquals(listOf(12L), intents)
                assertFalse(gate.claimReopen(12))
            }
        }
    }

    @Test fun mediaReattachKeepsOneReopenAndPauseBeforeDispatchSuppressesBothLaunchPaths() = runBlocking {
        val gate = CarWithEntryGate {}
        gate.begin(21)
        assertTrue(gate.claimReopen(21))
        assertFalse(gate.claimReopen(21))
        gate.retire(21)
        gate.launch(21, { error("stale Shizuku launch") }, { error("stale intent") })
        gate.begin(22)
        assertTrue(gate.claimReopen(22))
        assertTrue(gate.launch(22, { true }, { error("duplicate intent") }))
    }

    @Test fun sameAddressReinviteAfterShellSubmissionRetiresOnlyOldDialer() = runBlocking {
        val stopped = mutableListOf<Long>()
        val gate = CarWithEntryGate { stopped += it }
        gate.begin(31)
        assertTrue(gate.claimReopen(31))
        val submitted = CompletableDeferred<Unit>()
        val shellReturned = CompletableDeferred<Unit>()
        val shell = async {
            gate.launch(31, { submitted.complete(Unit); shellReturned.await(); true }, { error("duplicate intent") })
        }
        submitted.await()
        gate.retire(31)
        assertEquals(listOf(31L), stopped)
        gate.begin(32)
        shellReturned.complete(Unit)
        shell.await()
        gate.retire(31)
        assertTrue(gate.current(32))
        assertEquals(listOf(31L), stopped)
    }
}
