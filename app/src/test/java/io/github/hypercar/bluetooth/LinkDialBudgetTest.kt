package io.github.hypercar.bluetooth

import io.github.hypercar.bluetooth.LinkDialBudget.Event
import io.github.hypercar.iap2.RfcommCarSelection
import org.junit.Assert.*
import org.junit.Test

class LinkDialBudgetTest {
    private val car = "AA:BB:CC:DD:EE:01"
    private val other = "AA:BB:CC:DD:EE:02"
    private val auto = RfcommCarSelection(1, null)
    private val links = LinkDialBudget()

    private fun connected(now: Long = 0, selection: RfcommCarSelection = auto): LinkDialBudget.Link {
        assertTrue(links.signal(car, selection, Event.CONNECTED, now))
        val link = checkNotNull(links.nextCheck())
        assertTrue(links.confirm(link, selection))
        return link
    }

    @Test fun disconnectAtGraceBoundaryAndReconnectStartNewWait() {
        val old = connected()
        assertNull(links.ready(auto, 7999))
        assertSame(old, links.ready(auto, 8000))
        links.disconnect(car.lowercase())
        assertFalse(links.current(old, auto))
        assertNull(links.ready(auto, 8000))
        assertFalse(links.signal(car, auto, Event.BONDED, 8000))
        assertFalse(links.signal(car, auto, Event.SEED, 8000))
        val next = connected(8100)
        assertNull(links.failed(old, 8300))
        assertFalse(links.confirm(old, auto))
        assertNull(links.ready(auto, 16099))
        assertSame(next, links.ready(auto, 16100))
    }

    @Test fun earlyAclBeforeBondAndTransientSdpMissCanRecover() {
        assertTrue(links.signal(car, auto, Event.CONNECTED, 0))
        val link = checkNotNull(links.nextCheck())
        assertFalse(CarTargetPolicy.linkedDialCandidate(null, car, bonded = false, hasIap2 = true))
        links.invalidate(link)
        assertTrue(links.signal(car, auto, Event.BONDED, 1500))
        assertSame(link, links.nextCheck())
        // SDP timed out. A later UUID must allow a fresh check on the same ACL.
        assertNull(links.ready(auto, 9000))
        assertTrue(links.signal(car, auto, Event.SERVICE, 9100))
        assertSame(link, links.nextCheck())
        assertTrue(links.confirm(link, auto))
        assertSame(link, links.ready(auto, 9100))
        assertFalse(links.signal(car, auto, Event.SERVICE, 9200))
    }

    @Test fun lateUuidCannotStartDialOrReopenDisconnectedLink() {
        assertFalse(links.signal(car, auto, Event.SERVICE, 0))
        links.signal(car, auto, Event.CONNECTED, 100)
        val pending = checkNotNull(links.nextCheck())
        links.disconnect(car)
        assertFalse(links.signal(car, auto, Event.SERVICE, 200))
        assertFalse(links.confirm(pending, auto))
        assertNull(links.nextCheck())
        assertNull(links.ready(auto, 10000))
    }

    @Test fun targetChangeInvalidatesDialAndSdpEvenOnSameAddress() {
        val old = connected()
        val explicit = RfcommCarSelection(2, other)
        assertFalse(links.current(old, explicit))
        assertNull(links.ready(explicit, 8000))
        links.reset()
        assertFalse(links.signal(car, explicit, Event.CONNECTED, 10))
        assertTrue(links.signal(other, explicit, Event.BONDED, 20))
        val current = checkNotNull(links.nextCheck())
        assertTrue(links.confirm(current, explicit))
        assertFalse(links.confirm(old, auto))
        assertSame(current, links.ready(explicit, 8020))
        assertNull(links.ready(explicit.copy(generation = 3), 8020))
    }

    @Test fun retryDeadlineSurvivesEarlyWakeAndStopsAfterThreeFailures() {
        val link = connected()
        for (attempt in 1..3) {
            val now = 8000L + (attempt - 1) * 10000L
            assertNull(links.ready(auto, now - 1))
            assertSame(link, links.ready(auto, now))
            assertEquals(3 - attempt, links.failed(link, now))
            for (event in Event.entries) assertFalse(links.signal(car.lowercase(), auto, event, now + 1))
            if (attempt < 3) assertEquals(9999L, links.waitMillis(auto, now + 1))
        }
        assertNull(links.ready(auto, 90000))
        assertFalse(links.signal(car, auto, Event.CONNECTED, 91000))
        links.disconnect(car)
        val newLink = connected(92000)
        assertSame(newLink, links.ready(auto, 100000))
    }

    @Test fun realReconnectKeepsMinimumSpacingButGetsItsOwnBudget() {
        val link = connected()
        assertEquals(2, links.failed(link, 8500))
        links.disconnect(car)
        val next = connected(8600)
        assertNull(links.ready(auto, 18499))
        assertSame(next, links.ready(auto, 18500))
        assertEquals(2, links.failed(next, 18500))
    }

    @Test fun earlyInboundBeforeAclOrColdScanDoesNotArmAnotherDial() {
        links.inbound(car, auto)
        for (event in Event.entries) assertFalse(links.signal(car, auto, event, 1))
        assertNull(links.nextCheck())
        assertNull(links.ready(auto, 8001))
        links.disconnect(car)
        val next = connected(9000, auto.copy(generation = 2))
        links.inbound(car, auto)
        assertSame(next, links.ready(next.selection, 17000))
    }

    @Test fun inboundDuringLastLookupPreventsConnectAtEightSeconds() {
        val link = connected()
        assertFalse(links.beginDial(link, 41, 7999) { fail("early socket") })
        assertSame(link, links.ready(auto, 8000))
        // Inbound after ready(), e.g. during the final SDP/bond or diagnostic callback.
        links.inbound(car, auto)
        assertFalse(links.beginDial(link, 41, 8000) { fail("socket should not start") })
        assertNull(links.failed(link, 8000))
    }

    @Test fun inboundInterruptsBlockedConnectAndRejectsLateSuccess() {
        val link = connected()
        var closed = 0
        assertTrue(links.beginDial(link, 41, 8000) { closed++ })
        assertFalse(links.beginDial(link, 42, 8000) { fail("duplicate dial") })
        links.inbound(car, auto)
        links.inbound(car, auto)
        assertEquals(1, closed)
        assertFalse(links.claimDial(link, 41))
        assertNull(links.failed(link, 8100))
        assertNull(links.ready(auto, 18000))
    }

    @Test fun admissionDetachesThePendingCloseBeforeNewInboundOrAclLoss() {
        val link = connected()
        assertTrue(links.beginDial(link, 41, 8000) { fail("admitted socket") })
        assertFalse(links.claimDial(link, 40))
        assertTrue(links.claimDial(link, 41))
        links.retire()
        links.disconnect(car)
        assertFalse(links.claimDial(link, 41))
    }

    @Test fun oldCleanupAndRetryCannotCancelSameAddressAfterReconnect() {
        val old = connected()
        val close = mutableListOf<Long>()
        assertTrue(links.beginDial(old, 41, 8000) { close.add(41) })
        links.releaseDial(old, 41)
        assertEquals(2, links.failed(old, 8010))
        assertTrue(links.beginDial(old, 42, 18010) { close.add(42) })
        links.disconnect(car)
        assertEquals(listOf(42L), close)
        val fresh = connected(18011)
        assertNull(links.failed(old, 19000))
        assertFalse(links.beginDial(old, 43, 26011) { fail("stale retry") })
        assertNull(links.ready(auto, 26010))
        assertTrue(links.beginDial(fresh, 44, 26011) { close.add(44) })
        links.releaseDial(old, 42)
        assertFalse(links.claimDial(old, 42))
        assertTrue(links.claimDial(fresh, 44))
        assertEquals(listOf(42L), close)
    }

    @Test fun aclReconnectDuringPreviousSessionExitIsNotLost() {
        val old = connected()
        assertTrue(links.beginDial(old, 1, 8000) { fail("old owner already admitted") })
        assertTrue(links.claimDial(old, 1))
        assertFalse(links.signal(car, auto, Event.CONNECTED, 8100, sessionActive = true))
        links.disconnect(car)
        assertTrue(links.signal(car, auto, Event.CONNECTED, 8200, sessionActive = true))
        val next = checkNotNull(links.nextCheck())
        links.releaseDial(old, 1)
        assertTrue(links.confirm(next, auto))
        assertNull(links.ready(auto, 16199))
        assertSame(next, links.ready(auto, 16200))
    }

    @Test fun inboundOrActivatedSessionWinsEvenWhenDialIsReady() {
        val pending = connected()
        assertSame(pending, links.ready(auto, 8000))
        links.retire()
        assertFalse(links.current(pending, auto))
        assertNull(links.failed(pending, 8001))
        assertFalse(links.signal(car, auto, Event.BONDED, 8002))
        assertNull(links.ready(auto, 18000))
    }
}
