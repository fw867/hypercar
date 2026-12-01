package io.github.hypercar.net

import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.CancellationException

class WifiHandoffLeaseTest {
    private class Network {
        var state = WifiHandoffLease.SavedNetwork(7, "home", true)
        var owned = true
        var allowDisconnect = true
        var loseOwnerOnRead = false
        var changeNetworkOnRead = false
        var scanFailure = false
        val events = mutableListOf<String>()
        fun run(lease: WifiHandoffLease, target: String = "car", concurrentSta: Boolean? = false) = lease.recover(target,
            concurrentSta = concurrentSta,
            owned = { owned }, current = {
                state.also {
                    if (loseOwnerOnRead) owned = false
                    if (changeNetworkOnRead) state = state.copy(id = 8, ssid = "other")
                }
            },
            isCurrent = { old -> state.id == old.id && state.ssid == old.ssid },
            disconnect = { events += "disconnect"; allowDisconnect },
            scan = { events += "scan"; if (scanFailure) throw CancellationException("cancelled") },
        )
    }
    @Test fun concurrentOrUnknownStationCapabilityKeepsPrimaryWifi() {
        for (concurrentSta in listOf(true, null)) {
            val network = Network()
            assertFalse(network.run(WifiHandoffLease(), concurrentSta = concurrentSta))
            assertTrue(network.events.isEmpty())
        }
    }
    @Test fun duplicatedRomConfigurationsResolveOnlyWhenAllIdentityAndAutojoinValuesAgree() {
        val home=WifiHandoffLease.SavedNetwork(7,"home",true)
        assertEquals(home,WifiHandoffLease.currentSavedNetwork(7,"home",listOf(home,home.copy())))
        assertNull(WifiHandoffLease.currentSavedNetwork(7,"home",listOf(home,home.copy(autojoin=false))))
        assertEquals(home,WifiHandoffLease.currentSavedNetwork(7,"home",listOf(home,home.copy(ssid="other"))))
        assertNull(WifiHandoffLease.currentSavedNetwork(7,"home",listOf(home.copy(id=8))))
    }

    @Test fun oneHandoffOnlyDisconnectsAndScansWithoutChangingPreferences() {
        val n=Network(); val lease=WifiHandoffLease()
        assertTrue(n.run(lease))
        assertFalse(n.run(lease))
        assertEquals(listOf("disconnect","scan"), n.events)
        lease.close();lease.close()
        assertEquals(listOf("disconnect","scan"),n.events)
    }
    @Test fun foreignRequestsCurrentCarAndCancelledLeasesNeverDisconnectAnything() {
        val n=Network();val lease=WifiHandoffLease()
        n.owned=false; assertFalse(n.run(lease));assertTrue(n.events.isEmpty())
        n.owned=true;assertFalse(n.run(lease,"home"));assertTrue(n.events.isEmpty())
        lease.close();assertFalse(n.run(lease));assertTrue(n.events.isEmpty())
    }
    @Test fun ownershipOrCurrentApChangesPreventAnyDisconnect() {
        for (changeNetwork in listOf(false,true)) {
            val n=Network();val lease=WifiHandoffLease()
            n.loseOwnerOnRead=!changeNetwork;n.changeNetworkOnRead=changeNetwork
            assertFalse(n.run(lease))
            assertTrue(n.events.isEmpty())
            assertFalse(n.run(lease))
        }
    }
    @Test fun rejectedDisconnectAndCancelledScanLeaveNothingToRestore() {
        val rejected=Network().apply { allowDisconnect=false }
        assertFalse(rejected.run(WifiHandoffLease()))
        assertEquals(listOf("disconnect"),rejected.events)
        val cancelled=Network().apply { scanFailure=true }
        try { cancelled.run(WifiHandoffLease());fail("must propagate cancellation") }
        catch (_: CancellationException) { }
        assertEquals(listOf("disconnect","scan"),cancelled.events)
    }
    @Test fun userDisabledAutojoinIsNeverEnabledByCleanup() {
        val n=Network().apply { state=state.copy(autojoin=false) };val lease=WifiHandoffLease()
        assertTrue(n.run(lease));lease.close()
        assertEquals(listOf("disconnect","scan"),n.events)
    }
}
