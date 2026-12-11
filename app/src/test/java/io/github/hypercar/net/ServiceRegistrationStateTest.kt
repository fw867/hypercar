package io.github.hypercar.net

import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test

class ServiceRegistrationStateTest {
    @Test fun requestSubmissionIsNotBroadcastReadiness() {
        val state = ServiceRegistrationState()
        val token = state.begin()
        assertTrue(state.pending)
        assertFalse(state.ready)
        assertTrue(state.registered(token))
        assertTrue(state.ready)
        assertFalse(state.pending)
    }

    @Test fun lateCallbacksCannotChangeNewNetworkRegistration() {
        val state = ServiceRegistrationState()
        val old = state.begin()
        state.invalidate()
        val current = state.begin()
        assertFalse(state.registered(old))
        assertFalse(state.failed(old))
        assertTrue(state.pending)
        assertTrue(state.registered(current))
        assertFalse(state.failed(old))
        assertTrue(state.ready)
    }

    @Test fun successAfterStopCannotResurrectAdvertisement() {
        val state = ServiceRegistrationState()
        val token = state.begin()
        state.invalidate()
        assertFalse(state.registered(token))
        assertFalse(state.ready)
    }

    @Test fun delayedCleanupCanOnlyInvalidateTheRegistrationItCaptured() {
        val state = ServiceRegistrationState()
        val oldA = state.begin()
        assertTrue(state.registered(oldA))
        assertTrue(state.invalidateIfCurrent(oldA))
        val b = state.begin()
        assertTrue(state.invalidateIfCurrent(b))
        val currentA = state.begin()
        assertFalse(state.invalidateIfCurrent(oldA))
        assertTrue(state.pending)
        assertTrue(state.registered(currentA))
        assertFalse(state.invalidateIfCurrent(b))
        assertTrue(state.ready)
    }

    @Test fun delayedProofCleanupWithdrawsTheCurrentInvalidRegistrationAndKeepsAValidReplacement() {
        val state = ServiceRegistrationState()
        val network = CtrlNetworkProof<String>()
        network.select("car wifi")
        assertTrue(network.confirm("car wifi", network.revision(), "A"))
        var proof = checkNotNull(network.ticket("car wifi"))
        val monitor = Any()
        val work = ArrayDeque<Runnable>()
        val withdrawals = mutableListOf<Long>()
        fun enqueueCleanup() = enqueueCtrlRegistrationWithdrawal(Executor { work.addLast(it) }, monitor, state,
            shouldWithdraw = { !network.isCurrent(proof) },
            unregister = { token ->
                assertTrue(Thread.holdsLock(monitor))
                assertTrue(state.invalidateIfCurrent(token))
                withdrawals += token
            })

        val original = state.begin()
        assertTrue(state.registered(original))
        enqueueCleanup()
        // The address/name refresh replaced the NSD token but still used A's proof.
        state.invalidate()
        val refreshed = state.begin()
        assertTrue(state.registered(refreshed))
        network.revokeObservation("car wifi")
        work.removeFirst().run()
        assertEquals(listOf(refreshed), withdrawals)
        assertFalse(state.ready)

        enqueueCleanup()
        assertTrue(network.confirm("car wifi", network.revision(), "A"))
        proof = checkNotNull(network.ticket("car wifi"))
        val authenticated = state.begin()
        assertTrue(state.registered(authenticated))
        work.removeFirst().run()
        assertEquals(listOf(refreshed), withdrawals)
        assertEquals(authenticated, state.currentGeneration)
        assertTrue(state.ready)
    }

    @Test fun failureCannotBeFollowedBySuccessForTheSameRequest() {
        val state = ServiceRegistrationState()
        val token = state.begin()
        assertTrue(state.failed(token))
        assertFalse(state.registered(token))
        val retry = state.begin()
        assertTrue(state.registered(retry))
    }
    @Test fun healthyRegistrationSurvivesAclEdgesAndLongInviteWait() {
        val state = ServiceRegistrationState()
        val token = state.begin()
        assertTrue(state.registered(token))
        // Replay short ACL connect/disconnect windows and periodic 30s polls from Nov 14.
        for (age in listOf(834L, 6_952L, 11_264L, 30_000L, 60_000L, 240_000L, 600_000L)) {
            assertTrue(state.canReuse(sameIdentity = true, ageMillis = age, pendingTimeoutMillis = 10_000))
            assertEquals(token, state.currentGeneration)
            assertTrue(state.ready)
        }
    }

    @Test fun pendingProbeSurvivesAclButTimeoutFailureAndIdentityChangeAllowRepair() {
        val state = ServiceRegistrationState()
        val old = state.begin()
        assertTrue(state.canReuse(true, 0, 10_000))
        assertTrue(state.canReuse(true, 9_999, 10_000))
        assertFalse(state.canReuse(true, 10_000, 10_000))
        assertFalse(state.canReuse(false, 1, 10_000))
        assertTrue(state.registered(old))
        assertFalse(state.canReuse(false, 1, 10_000))
        assertTrue(state.failed(old))
        assertFalse(state.canReuse(true, 1, 10_000))
        val replacement = state.begin()
        assertFalse(state.registered(old))
        assertTrue(state.registered(replacement))
        state.invalidate()
        assertFalse(state.canReuse(true, 1, 10_000))
    }

}
