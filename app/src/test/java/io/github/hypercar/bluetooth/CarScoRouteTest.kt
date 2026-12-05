package io.github.hypercar.bluetooth

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarScoRouteTest {
    @Test
    fun retiredReceiverCannotReuseCachedScoOrAcceptLateCallbacks() {
        val address = "AA:BB:CC:DD:EE:FF"
        var current = true
        val connected = mutableListOf<Long>()
        val route = CarScoRoute(address, connected::add) { current }
        assertTrue(route.connected(address))
        val prior = route.snapshot()
        assertTrue(route.reportedConnected)

        current = false
        assertFalse(route.reportedConnected)
        assertFalse(route.connected(address))
        assertNull(route.reconcileObservation(prior, profileSco = true, selectedSco = null))
        assertFalse(route.mayStart(prior.generation) { false })
        assertEquals(listOf(1L), connected)
        assertFalse(CarScoRoute(address).reportedConnected)
    }

    @Test fun connectedBroadcastBlocksNewOffersEvenWithoutAProfileReading() {
        val route = CarScoRoute("AA:BB:CC:DD:EE:FF")
        val queued = route.generation
        assertFalse(route.connected("11:22:33:44:55:66"))
        assertTrue(route.mayStart(queued) { false })
        assertTrue(route.connected("aa:bb:cc:dd:ee:ff"))

        assertFalse(route.mayStart(queued) { false })
        assertFalse(route.mayStart(route.generation) { false })
        route.disconnected("11:22:33:44:55:66")
        assertFalse(route.mayStart(route.generation) { false })
        route.disconnected("aa:bb:cc:dd:ee:ff")
        assertFalse(route.mayStart(queued) { false })
        assertTrue(route.mayStart(route.generation) { false })
    }

    @Test fun classicLinkLossRejectsScoUntilTheSameCarReconnects() {
        val car = "AA:BB:CC:DD:EE:FF"
        val route = CarScoRoute(car)
        assertTrue(route.connected(car))
        val old = route.snapshot()

        route.classicLinkChanged(car, false)
        assertFalse(route.reportedConnected)
        assertNull(route.reconcileObservation(old, profileSco = true, selectedSco = null))
        assertFalse(route.connected(car))
        route.classicLinkChanged("11:22:33:44:55:66", true)
        assertEquals(false, route.reconcileObservation(route.snapshot(), profileSco = true, selectedSco = null))

        route.classicLinkChanged(car, true)
        assertTrue(route.connected(car))
        assertEquals(old.generation + 1, route.generation)
    }

    @Test fun connectedBroadcastNotifiesRevocationBeforeTheMonitorQueriesSco() {
        val receiver = "AA:BB:CC:DD:EE:FF"
        val revoked = mutableListOf<Long>()
        val route = CarScoRoute(receiver, revoked::add)
        val queued = route.generation
        assertFalse(route.connected("11:22:33:44:55:66"))
        assertTrue(revoked.isEmpty())

        route.connected(receiver)
        route.connected(receiver)
        assertTrue(revoked == listOf(queued + 1))
    }

    @Test fun profileReconnectCanClearStaleScoWithoutOverridingANewBroadcast() {
        val receiver = "AA:BB:CC:DD:EE:FF"
        val route = CarScoRoute(receiver)
        route.connected(receiver)

        assertNull(route.reconcileObservation(route.snapshot(), profileSco = false, selectedSco = null))
        assertTrue(route.reportedConnected)
        assertEquals(true, route.reconcileObservation(route.snapshot(), profileSco = false, selectedSco = true))

        val before = route.snapshot()
        route.connected(receiver)
        assertNull(route.reconcileObservation(before, profileSco = false, selectedSco = false))
        assertTrue(route.reportedConnected)
        assertEquals(false, route.reconcileObservation(route.snapshot(), profileSco = false, selectedSco = false))
        assertFalse(route.reportedConnected)
        assertTrue(route.mayStart(route.generation) { false })
    }

    @Test fun activationRechecksLiveScoAndRejectsEventsDuringTheQuery() {
        val receiver = "AA:BB:CC:DD:EE:FF"
        val route = CarScoRoute(receiver)
        val queued = route.generation
        assertFalse(route.mayStart(queued) { true })
        assertFalse(route.mayStart(queued) { false })
        route.disconnected(receiver)
        assertFalse(route.mayStart(route.generation) {
            route.connected(receiver)
            false
        })
    }

    @Test fun missedDisconnectRequiresAnActualNonCarRouteAndFreshStartCheck() {
        val receiver = "AA:BB:CC:DD:EE:FF"
        val route = CarScoRoute(receiver)
        route.connected(receiver)
        val generation = route.generation

        // An offline or failing headset proxy cannot clear the latch on its own.
        assertNull(route.reconcileObservation(route.snapshot(), profileSco = null, selectedSco = null))
        assertNull(route.reconcileObservation(route.snapshot(), profileSco = false, selectedSco = null))
        assertTrue(route.reportedConnected)
        assertEquals(true, route.reconcileObservation(route.snapshot(), profileSco = false, selectedSco = true))
        assertTrue(route.reportedConnected)
        assertEquals(true, route.reconcileObservation(route.snapshot(), profileSco = true, selectedSco = false))
        assertTrue(route.reportedConnected)

        assertEquals(false, route.reconcileObservation(route.snapshot(), profileSco = false, selectedSco = false))
        assertFalse(route.reportedConnected)
        assertFalse(route.mayStart(generation) { null })
        assertTrue(route.mayStart(generation) { false })
    }

    @Test fun actualScoDetectedWithoutBroadcastRevokesOffersAndRejectsLateRelease() {
        val revoked = mutableListOf<Long>()
        val route = CarScoRoute("AA:BB:CC:DD:EE:FF", revoked::add)
        val old = route.snapshot()
        assertEquals(true, route.reconcileObservation(old, profileSco = null, selectedSco = true))
        assertEquals(listOf(old.generation + 1), revoked)
        assertNull(route.reconcileObservation(old, profileSco = false, selectedSco = false))
        assertTrue(route.reportedConnected)
        assertFalse(route.mayStart(old.generation) { false })
    }

    @Test fun listedScoPortCanRemainAfterTheAudioRouteHasReleased() {
        assertTrue(CarScoRoute.confirmsRelease(currentNonCarRoute = true, carScoPortListed = true, bluetoothScoOn = false))
        assertFalse(CarScoRoute.confirmsRelease(currentNonCarRoute = true, carScoPortListed = true, bluetoothScoOn = null))
        assertFalse(CarScoRoute.confirmsRelease(currentNonCarRoute = true, carScoPortListed = true, bluetoothScoOn = true))
        assertFalse(CarScoRoute.confirmsRelease(currentNonCarRoute = false, carScoPortListed = false, bluetoothScoOn = false))
        assertTrue(CarScoRoute.confirmsRelease(currentNonCarRoute = true, carScoPortListed = false, bluetoothScoOn = null))
    }
}
