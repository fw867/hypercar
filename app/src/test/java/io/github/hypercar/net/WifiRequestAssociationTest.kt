package io.github.hypercar.net

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class WifiRequestAssociationTest {
    @Test fun monitorInstalledWhileBindingSurvivesSpecifierLossCannotClaimARedelivery() {
        val request = WifiRequestAssociation<Any, Int>(1)
        val owner = Any()
        request.register(owner)
        request.available(owner, 7)
        val loss = requireNotNull(request.lostDelivery(owner, 7))
        assertNull(request.deliveryOf(7))
        val watched = requireNotNull(request.monitorDelivery())
        assertEquals(loss, watched)
        assertTrue(request.monitorLost(1, 7, watched)!!.isCurrent())
        request.available(owner, 7)
        assertNull(request.monitorLost(1, 7, watched))
        assertTrue(request.owns(7))
        assertEquals(request.monitorDelivery(), request.lostDelivery(owner, 7))
    }

    @Test fun replacingAnUndeliveredRegistrationAlsoRetiresItsMonitor() {
        val request = WifiRequestAssociation<Any, Int>(1)
        assertNull(request.monitorDelivery())
        val owner = Any()
        request.register(owner)
        val watched = requireNotNull(request.monitorDelivery())
        assertSame(owner, request.release())
        request.register(Any())
        assertNull(request.monitorLost(1, 7, watched))
    }

    @Test fun retiredMonitorCannotAttachItsFirstLossToANewerDelivery() {
        for (next in listOf(7, 8)) {
            val request = WifiRequestAssociation<Any, Int>(1)
            val owner = Any()
            request.register(owner)
            request.available(owner, 7)
            val watched = requireNotNull(request.deliveryOf(7))
            request.lostDelivery(owner, 7)
            request.available(owner, next)
            assertNull(request.monitorLost(1, 7, watched))
            assertTrue(request.owns(next))
            val current = requireNotNull(request.deliveryOf(next))
            request.monitorLost(1, next, current)!!.confirm()
            assertEquals(current, request.lostDelivery(owner, next))
        }
    }

    @Test fun specifierFirstStillGuardsTheMonitorsDeferredCleanupAndDoesNotEatTheNextLoss() {
        for (next in listOf(7, 8)) {
            val request = WifiRequestAssociation<Any, Int>(1)
            val owner = Any()
            assertTrue(request.register(owner))
            assertTrue(request.available(owner, 7))
            val first = request.lostDelivery(owner, 7)!!
            val monitor = request.monitorLost(1, 7)!!
            assertTrue(monitor.isCurrent())
            assertTrue(request.available(owner, next))
            assertFalse(request.ownsLoss(owner, first))
            assertFalse(monitor.isCurrent())
            monitor.confirm()
            assertTrue(request.owns(next))
            val genuine = request.monitorLost(1, next)!!
            genuine.confirm()
            val second = request.lostDelivery(owner, next)!!
            assertTrue(genuine.isCurrent())
            assertTrue(request.ownsLoss(owner, second))
        }
    }

    @Test fun queuedLossOfEitherKindCannotRetireARedeliveryDuringBindingRollback() {
        for (replacement in listOf(7, 8)) for (monitorFirst in listOf(false, true)) {
            val request = WifiRequestAssociation<Any, Int>(1)
            val owner = Any()
            assertTrue(request.register(owner))
            assertTrue(request.available(owner, 7))
            val monitor = request.monitorLost(1, 7)!!
            if (monitorFirst) monitor.confirm()
            val loss = request.lostDelivery(owner, 7, boundFallback = true)!!
            assertTrue(monitor.isCurrent())
            assertTrue(request.ownsLoss(owner, loss))

            // Both callbacks are queued behind the candidate's binding and rollback.
            assertTrue(request.available(owner, replacement))
            assertFalse(monitor.isCurrent())
            assertFalse(request.ownsLoss(owner, loss))
            monitor.confirm()
            assertEquals(replacement, request.finish(keepConnected = true) { fail("withdrew new callback") })
            assertTrue(request.owns(replacement))
            val latest = request.lostDelivery(owner, replacement)!!
            assertTrue(request.ownsLoss(owner, latest))
            assertFalse(request.ownsLoss(owner, loss))
            assertNull(request.finish(keepConnected = true) { assertSame(owner, it) })
            assertFalse(request.ownsLoss(owner, latest))
        }
    }

    @Test fun lossCannotFollowARegistrationReplacedBeforeItsFirstDelivery() {
        val request = WifiRequestAssociation<Any, Int>(1)
        val old = Any()
        request.register(old)
        request.available(old, 7)
        val monitor = request.monitorLost(1, 7)!!
        val loss = request.lostDelivery(old, 7)!!
        assertSame(old, request.cancelPending(old))
        assertTrue(request.register(Any()))
        assertFalse(monitor.isCurrent())
        assertFalse(request.ownsLoss(old, loss))
        assertFalse(request.unchangedSince(loss))
        assertNull(request.monitorLost(1, 7, loss))
    }

    @Test fun pendingLossCheckCannotFollowACachedRequestIntoANewConnection() {
        val request = WifiRequestAssociation<Any, Int>(10)
        val owner = Any()
        request.register(owner)
        request.available(owner, 7)
        val monitor = request.monitorLost(10, 7)!!
        assertTrue(request.adopt(7, 11) { true })
        assertFalse(monitor.isCurrent())
        monitor.confirm()
        assertNull(request.lostDelivery(owner, 7, boundFallback = true))
        assertTrue(request.owns(7))
    }

    @Test fun adoptedCallbackCannotBeRetiredByOldTimeoutOrCredentialCleanup() {
        val state = WifiRequestAssociation<Any, Int>(1)
        val owner = Any()
        assertTrue(state.register(owner))
        assertTrue(state.available(owner, 7))
        assertTrue(state.adopt(7, 2) { true })
        assertNull(state.settlePending(owner, 1) { fail("retired adopted callback") })
        assertNull(state.finish(false, 1) { fail("old credential cleanup") })
        assertNull(state.networkFor(owner, 1))
        assertEquals(7, state.networkFor(owner, 2))
        assertTrue(state.owns(7))
        assertEquals(2L, state.lost(owner, 7))
        assertNull(state.cancelPending(owner, 1))
        assertTrue(state.available(owner, 8))
        assertEquals(8, state.networkFor(owner))
    }

    @Test fun timeoutThatWinsDetachesOnlyItsOwnRegistration() {
        val state = WifiRequestAssociation<Any, Int>(1)
        val old = Any()
        val fresh = Any()
        assertTrue(state.register(old))
        var releases = 0
        assertNull(state.settlePending(old, 1) {
            assertSame(old, it)
            releases++
            assertTrue(state.register(fresh))
            assertTrue(state.available(fresh, 8))
        })
        assertFalse(state.available(old, 7))
        assertNull(state.settlePending(old, 1) { releases++ })
        assertEquals(1, releases)
        assertEquals(8, state.networkFor(fresh))
    }

    @Test fun observingAMonitorLossKeepsTheSpecifierRequestUntilConfirmation() {
        val state = WifiRequestAssociation<Any, Int>(1)
        val callback = Any()
        state.register(callback)
        state.available(callback, 7)
        state.monitorLost(1, 7)
        assertEquals(7, state.finish(keepConnected = true) { fail("withdrew a still-delivered request") })
    }

    @Test fun retainingAnUninterruptedDeliveryPreservesTheAdoptersRealSpecifierLoss() {
        val state = WifiRequestAssociation<Any, Int>(1)
        val callback = Any()
        state.register(callback)
        state.available(callback, 7)
        state.monitorLost(1, 7)!!.retain()
        assertTrue(state.adopt(7, 2) { true })
        assertEquals(2L, state.lost(callback, 7))
        assertNull(state.network())
    }

    @Test fun deferredMonitorCannotClearARedeliveryOrAttributeItsOldSpecifierLossToTheSuccessor() {
        for (replacement in listOf(7, 8)) for (retain in listOf(false, true)) {
            val state = WifiRequestAssociation<Any, Int>(1)
            val callback = Any()
            state.register(callback)
            state.available(callback, 7)
            val old = state.monitorLost(1, 7)!!
            state.available(callback, replacement)
            if (retain) old.retain() else old.confirm()
            assertTrue(state.owns(replacement))
            assertNull(state.lost(callback, 7, boundFallback = true))
            assertTrue(state.owns(replacement))
            assertEquals(1L, state.lost(callback, replacement))
        }
    }

    @Test fun monitorRetentionCannotRestoreAnAssociationAlreadyLostByTheSpecifier() {
        val state = WifiRequestAssociation<Any, Int>(1)
        val callback = Any()
        state.register(callback)
        state.available(callback, 7)
        val monitor = state.monitorLost(1, 7)!!
        assertEquals(1L, state.lost(callback, 7))
        monitor.retain()
        assertNull(state.finish(keepConnected = true) {})
    }

    @Test fun anUnresolvedObservationCannotClearTheAdoptersLeaseOrConsumeItsOwnLoss() {
        for (retain in listOf(false, true)) {
            val state = WifiRequestAssociation<Any, Int>(1)
            val callback = Any()
            state.register(callback)
            state.available(callback, 7)
            val old = state.monitorLost(1, 7)!!
            assertTrue(state.adopt(7, 2) { true })
            if (retain) old.retain() else old.confirm()
            assertTrue(state.owns(7))
            assertNull(state.lost(callback, 7))
            assertTrue(state.owns(7))
            assertEquals(2L, state.lost(callback, 7))
        }
    }

    @Test fun eitherAndroidLossCallbackMakesTheLostHandleIneligibleForAdoption() {
        for (monitorFirst in listOf(true, false)) {
            val state = WifiRequestAssociation<Any, Int>(1)
            val callback = Any()
            state.register(callback)
            state.available(callback, 7)
            if (monitorFirst) state.monitorLost(1, 7)!!.confirm()
            else assertEquals(1L, state.lost(callback, 7))
            assertFalse(state.adopt(7, 2) { true })
            assertNull(state.finish(keepConnected = true) {})
            assertNull(state.lost(callback, 7, boundFallback = true))
        }
    }

    @Test fun adoptionTransfersFutureLossesOnlyAfterTheLeaseIsClaimed() {
        val state = WifiRequestAssociation<Any, Int>(1)
        val callback = Any()
        state.register(callback)
        state.available(callback, 7)
        assertFalse(state.adopt(7, 2) { false })
        assertEquals(1L, state.lost(callback, 7))
        state.available(callback, 8)
        assertTrue(state.adopt(8, 2) { true })
        state.monitorLost(1, 8) // retired monitor arriving after the transfer
        assertNull(state.lost(callback, 7, boundFallback = true))
        assertTrue(state.owns(8))
        assertEquals(2L, state.lost(callback, 8))
    }

    @Test fun delayedRequestLossCannotUseAnOldBindingAfterTheSuccessorLosesItsOwnNetwork() {
        val state = WifiRequestAssociation<Any, Int>(1)
        val callback = Any()
        state.register(callback)
        state.available(callback, 7)
        state.monitorLost(1, 7)!!.confirm()
        state.available(callback, 8)
        assertTrue(state.adopt(8, 2) { true })
        state.monitorLost(2, 8)!!.confirm()
        assertNull(state.lost(callback, 7, boundFallback = true))
        assertEquals(2L, state.lost(callback, 8))
    }

    @Test fun queuedMonitorLossesOnARedeliveredHandleKeepBothRequestCallbacksInOrder() {
        val state = WifiRequestAssociation<Any, Int>(1)
        val callback = Any()
        state.register(callback)
        state.available(callback, 7)
        state.monitorLost(1, 7)!!.confirm()
        state.available(callback, 7)
        assertTrue(state.adopt(7, 2) { true })
        state.monitorLost(2, 7)!!.confirm()
        assertNull(state.lost(callback, 7))
        assertEquals(2L, state.lost(callback, 7))
    }

    @Test fun cleanupKeepsDeliveryAfterTheCallersLastSnapshot() {
        val state = WifiRequestAssociation<Any, Int>()
        val owner = Any()
        assertTrue(state.register(owner))
        assertNull(state.network())
        state.available(owner, 7)
        repeat(3) { assertEquals(7, state.finish(keepConnected = true) { fail("withdrew the car hotspot") }) }
        assertNotNull(state.lost(owner, 7))
        state.available(owner, 8) // delayed cleanup for network 7 runs after its replacement arrives
        assertEquals(8, state.finish(keepConnected = true) { fail("withdrew replacement") })
        val detached = mutableListOf<Any?>()
        assertNull(state.finish(keepConnected = false, detached::add))
        assertEquals(listOf(owner), detached)
    }

    @Test fun cleanupBeforeDeliveryWithdrawsPendingAndPreventsLateRegistration() {
        val state = WifiRequestAssociation<Any, Int>()
        val owner = Any()
        assertTrue(state.register(owner))
        state.finish(keepConnected = true) { assertSame(owner, it) }
        assertFalse(state.available(owner, 8))
        assertFalse(state.register(Any()))
        val scanning = WifiRequestAssociation<Any, Int>()
        scanning.finish(keepConnected = true) { assertNull(it) }
        assertFalse(scanning.register(owner))
    }
    @Test fun unavailableCannotEraseAnAlreadyDeliveredAssociationDuringCleanup() {
        val state = WifiRequestAssociation<Any, Int>()
        val owner = Any()
        state.register(owner)
        state.available(owner, 7)
        assertFalse(state.unavailable(owner))
        assertNull(state.cancelPending(owner))
        assertTrue(state.owns(7))
    }
    @Test fun availableBeforeWaitSignalSurvivesCancellationAndCapabilityGapsUntilActualLoss() {
        val state = WifiRequestAssociation<Any, Any>()
        val owner = Any(); val network = Any()
        state.register(owner)
        assertTrue(state.available(owner, network))
        // The independent wait latch/result may still be unset here. Cleanup must use
        // the association registry, never that later signal or a capabilities snapshot.
        assertNull(state.cancelPending(owner)) // Caller must not unregister this request.
        assertTrue(state.owns(network))
        assertNotNull(state.lost(owner, network))
        assertFalse(state.owns(network))
        assertSame(owner, state.release())
        assertNull(state.release())
    }

    @Test fun concurrentDeliveryAndCancellationNeverLeaveAnUnownedAssociation() =
        raceDelivery { state, owner -> state.cancelPending(owner) }

    @Test fun concurrentDeadlineAndDeliveryAgreeOnTheRetainedHandle() =
        raceDelivery { state, owner ->
            var detached: Any? = null
            val retained = state.settlePending(owner, 0) { detached = it }
            assertSame(retained, state.network())
            detached
        }

    private fun raceDelivery(cancel: (WifiRequestAssociation<Any, Any>, Any) -> Any?) {
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(300) {
                val state = WifiRequestAssociation<Any, Any>()
                val owner = Any(); val network = Any(); val start = CountDownLatch(1)
                state.register(owner)
                val delivery = pool.submit<Boolean> { start.await(); state.available(owner, network) }
                val cancellation = pool.submit<Any?> { start.await(); cancel(state, owner) }
                start.countDown()
                val accepted = delivery.get(2, TimeUnit.SECONDS)
                val unregister = cancellation.get(2, TimeUnit.SECONDS)
                if (accepted) {
                    assertNull(unregister)
                    assertSame(network, state.network())
                    assertSame(owner, state.owner())
                } else {
                    assertSame(owner, unregister)
                    assertNull(state.network())
                    assertNull(state.owner())
                }
            }
        } finally { pool.shutdownNow() }
    }

    @Test fun oldCallbacksCannotReplaceOrClearANewerRequest() {
        val state = WifiRequestAssociation<Any, Any>()
        val old = Any(); val current = Any(); val network = Any()
        state.register(old); state.release(); state.register(current)
        assertFalse(state.available(old, Any()))
        assertTrue(state.available(current, network))
        assertFalse(state.unavailable(old))
        assertNull(state.lost(old, network))
        assertNull(state.cancelPending(old))
        assertTrue(state.owns(network))
    }

    @Test fun lossOfOldBoundNetworkCannotClearNewAssociationOnTheSameRequest() {
        val state = WifiRequestAssociation<Any, Any>()
        val owner = Any(); val old = Any(); val current = Any()
        state.register(owner)
        state.available(owner, old)
        state.available(owner, current)
        assertNull(state.lost(owner, old, boundFallback = true))
        assertNull(state.cancelPending(owner))
        assertTrue(state.owns(current))
    }
}
