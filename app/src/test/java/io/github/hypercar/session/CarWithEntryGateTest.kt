package io.github.hypercar.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CarWithEntryGateTest {
    @Test fun instrumentMapIsBoundToTheAuthorizedAttemptAndNotItsSuccessor() {
        val gate = CarWithEntryGate {}
        val owner = "com.baidu.carlife.vivo"
        gate.begin(10, mapOwner = owner)
        assertEquals(owner, gate.mapOwner(10, enabled = true))
        assertNull(gate.mapOwner(10, enabled = false))
        gate.begin(11, CarWithSourceProvider.Xiaomi)
        assertNull(gate.mapOwner(10, enabled = true))
        assertNull(gate.mapOwner(11, enabled = true))
        gate.begin(12, CarWithSourceProvider.Xiaomi, "com.miui.carlink")
        gate.retire(11)
        assertEquals("com.miui.carlink", gate.mapOwner(12, enabled = true))
        assertNull(gate.mapOwner(12, enabled = false))
        gate.retire(12)
        assertNull(gate.mapOwner(12, enabled = true))
    }

    @Test fun lossDuringNegotiationCannotRestoreAnEarlierMapGrant() {
        val gate = CarWithEntryGate {}
        val broker = Any()
        val owner = "com.baidu.carlife.vivo"
        gate.begin(1, mapOwner = owner)
        val first = requireNotNull(gate.mapAccess(1, true) { broker })
        assertSame(first, gate.mapAccess(1, true) { broker })
        assertNull(gate.mapAccess(1, true) { null })
        val restored = requireNotNull(gate.mapAccess(1, true) { broker })
        assertNotSame(first, restored)
        assertNotSame(restored, gate.mapAccess(1, true) { Any() })
        assertNull(gate.mapAccess(1, false) { broker })
        gate.begin(2, mapOwner = owner)
        val next = requireNotNull(gate.mapAccess(2, true) { broker })
        assertNull(gate.mapAccess(1, false) { null })
        assertSame(next, gate.mapAccess(2, true) { broker })
        gate.begin(3)
        assertNull(gate.mapAccess(3, true) { broker })
    }

    @Test fun timeoutRegrantAndBrokerRestartRecoverTheSameAttemptWithFreshAccess() {
        var broker = Any()
        var now = 0L
        var slow = true
        val auth = io.github.hypercar.shizuku.ShizukuAuthorization(java.util.concurrent.Executor { it.run() },
            { broker }, { if (slow) now += 500_000_000L; true }, nanoTime = { now })
        val gate = CarWithEntryGate {}
        gate.begin(1, mapOwner = CarLifeSourcePolicy.instrumentMapCandidate("carwith", CarWithSourceProvider.Xiaomi, null, true))
        fun verify() = auth.verifyGrant()?.let { grant ->
            gate.mapAccess(1, true, grant.revision) { grant.binder.takeIf { grant === auth.currentGrant } }
        }
        assertNull(verify())
        now += 500_000_000L
        slow = false
        val first = requireNotNull(verify())
        assertSame(first, verify())
        slow = true
        assertNull(verify())
        assertNull(auth.currentGrant)
        now += 500_000_000L
        slow = false
        val restored = requireNotNull(verify())
        assertNotSame(first, restored)
        broker = Any()
        assertNull(auth.currentGrant)
        val restarted = requireNotNull(verify())
        assertNotSame(restored, restarted)
        assertSame(broker, restarted.broker)
        assertNull(gate.mapAccess(1, true, restored.permissionRevision) { restored.broker })
        assertSame(restarted, verify())
    }

    @Test fun lateArrivalWithOldRevisionCannotClearTheReboundMap() {
        val gate = CarWithEntryGate {}
        val broker = Any()
        gate.begin(1, mapOwner = "com.miui.carlink")
        val old = requireNotNull(gate.mapAccess(1, true, 3) { broker })
        val live = requireNotNull(gate.mapAccess(1, true, 4) { broker })
        assertNotSame(old, live)
        assertNull(gate.mapAccess(1, true, 3) { null })
        assertNull(gate.mapAccess(1, true, 3) { broker })
        assertSame(live, gate.cachedMapAccess(1, true, 4, broker))
        assertSame(live, gate.mapAccess(1, true, 4) { broker })
    }

    @Test fun latePermissionChecksCannotChangeTheRestoredGrant() {
        val gate = CarWithEntryGate {}
        val broker = Any()
        gate.begin(1, mapOwner = "com.baidu.carlife.vivo")
        val first = requireNotNull(gate.mapAccess(1, true) { broker })
        lateinit var restored: CarWithEntryGate.MapAccess
        fun delayedResult(): Any? {
            assertNull(gate.mapAccess(1, true) { null })
            restored = requireNotNull(gate.mapAccess(1, true) { broker })
            return null
        }
        assertNull(gate.mapAccess(1, true) { delayedResult() })
        assertNotSame(first, restored)
        assertSame(restored, gate.mapAccess(1, true) { broker })
    }

    @Test fun initialOfferAndObserverMayConfirmTheSameGrantInEitherOrder() {
        val gate = CarWithEntryGate {}
        val broker = Any()
        gate.begin(1, mapOwner = "com.miui.carlink")
        lateinit var observed: CarWithEntryGate.MapAccess
        val offer = gate.mapAccess(1, true) {
            observed = requireNotNull(gate.mapAccess(1, true) { broker })
            broker
        }
        assertSame(observed, offer)
        gate.begin(2, mapOwner = "com.miui.carlink")
        assertNull(gate.mapAccess(2, true) {
            gate.mapAccess(2, true) { null }
            observed = requireNotNull(gate.mapAccess(2, true) { broker })
            broker
        })
        assertSame(observed, gate.cachedMapAccess(2, true, 0, broker))
    }

    @Test fun overlappingSuccessfulChecksKeepTheSameGrantButNeverBridgeARevocation() {
        val gate = CarWithEntryGate {}
        val broker = Any()
        gate.begin(1, mapOwner = "com.miui.carlink")
        val current = requireNotNull(gate.mapAccess(1, true) { broker })
        assertSame(current, gate.mapAccess(1, true) {
            assertSame(current, gate.mapAccess(1, true) { broker })
            broker
        })
        assertNull(gate.mapAccess(1, true) {
            gate.mapAccess(1, true) { null }
            assertNotSame(current, gate.mapAccess(1, true) { broker })
            broker
        })
        assertNotSame(current, gate.cachedMapAccess(1, true, 0, broker))
    }

    @Test fun localReadsNeverPollShizukuOrReviveGrantsAfterAPermissionRequest() {
        val gate = CarWithEntryGate {}
        val broker = Any()
        gate.begin(1, mapOwner = "com.miui.carlink")
        var calls = 0
        val first = requireNotNull(gate.mapAccess(1, true, 1) { calls++; broker })
        repeat(10000) { assertSame(first, gate.cachedMapAccess(1, true, 1, broker)) }
        assertEquals(1, calls)
        assertNull(gate.cachedMapAccess(1, true, 1, Any()))
        assertNull(gate.cachedMapAccess(1, true, 2, broker))
        val fresh = requireNotNull(gate.mapAccess(1, true, 2) { broker })
        assertNotSame(first, fresh)
        assertNull(gate.mapAccess(1, true, 2) {
            gate.mapAccess(1, true, 2) { null }
            broker
        })
        assertNull(gate.cachedMapAccess(1, true, 2, broker))
        assertNull(gate.mapAccess(1, false) { error("disabled map must not call Shizuku") })
    }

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
