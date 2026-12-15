package io.github.hypercar.net

import org.junit.Assert.*
import org.junit.Test
import io.github.hypercar.iap2.BmwCafeReservations
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CtrlInvitationInboxTest {
    @Test fun cacheRedialRetiresFlushedAcksEvenBeforeWriterOrAddressConfirmationReturns() {
        for (writerReturned in listOf(false, true)) for (publishBeforeFailure in listOf(false, true)) {
            val delivered = mutableListOf<Any>()
            val inbox = CtrlInvitationInbox<String, String, Any> { _, value -> delivered += value }
            val epoch = inbox.select("car")!!
            val old = Any()
            val receipt = inbox.accept(epoch)!!
            assertTrue(inbox.beginAcknowledgement(receipt))
            assertTrue(receipt.finishWrite(old))
            assertFalse(receipt.finishWrite(null))
            if (writerReturned) inbox.acknowledge(receipt, "local", old)
            assertNull(inbox.pendingRoute())
            assertNull(inbox.latest.get())
            val used = inbox.acknowledgedForCleanup("car") { true }
            assertEquals(listOf(old), used)
            assertTrue(inbox.acknowledgedForCleanup("other") { true }.isEmpty())
            fun publish() {
                if (!writerReturned) inbox.acknowledge(receipt, "local", old)
                inbox.addresses(epoch, setOf("local"))
                inbox.advertise(epoch)
            }
            if (publishBeforeFailure) publish()
            used.forEach(inbox::discardUsedRoute)
            if (!publishBeforeFailure) publish()
            inbox.finishAcknowledgement(receipt)
            assertEquals(if (publishBeforeFailure) listOf(old) else emptyList<Any>(), delivered)
            assertNull(inbox.latest.get())
            assertFalse(inbox.awaitingPublication("car"))
            assertFalse(inbox.blocksAvailabilityOn("car"))
            assertEquals(0, epoch.acknowledgingCount)
        }
    }

    @Test fun oldCleanupPreservesAnUnfinishedAckAnotherPeerAndANewEpoch() {
        val inbox = CtrlInvitationInbox<String, String, Any> { _, _ -> }
        val epoch = inbox.select("car")!!
        val old = Any()
        val other = Any()
        val fresh = Any()
        val failed = inbox.accept(epoch)!!
        assertTrue(inbox.beginAcknowledgement(failed))
        assertTrue(failed.finishWrite(null))
        assertFalse(failed.finishWrite(old))
        inbox.finishAcknowledgement(failed)
        inbox.offer(inbox.accept(epoch)!!, "other", other)
        inbox.offer(inbox.accept(epoch)!!, "local", old)
        val writing = inbox.accept(epoch)!!
        assertTrue(inbox.beginAcknowledgement(writing))
        val used = inbox.acknowledgedForCleanup("car") { it !== other }
        assertEquals(listOf(old), used)
        used.forEach(inbox::discardUsedRoute)
        inbox.addresses(epoch, setOf("other", "local"))
        inbox.advertise(epoch)
        assertSame(other, inbox.latest.get())
        assertTrue(writing.finishWrite(fresh))
        inbox.acknowledge(writing, "local", fresh)
        used.forEach(inbox::discardUsedRoute)
        assertSame(fresh, inbox.latest.get())
        val next = inbox.select("car", replace = true)!!
        val nextInvite = Any()
        inbox.offer(inbox.accept(next)!!, "local", nextInvite)
        used.forEach(inbox::discardUsedRoute)
        inbox.addresses(next, setOf("local"))
        inbox.advertise(next)
        assertSame(nextInvite, inbox.latest.get())
    }

    @Test fun failedCacheHandoffRetiresOnlyTheUsedAckAcrossPublication() {
        for (published in listOf(false, true)) {
            val delivered = mutableListOf<Any>()
            val inbox = CtrlInvitationInbox<String, String, Any> { _, value -> delivered += value }
            val epoch = inbox.select("car")!!
            inbox.addresses(epoch, setOf("local"))
            fun acknowledge(value: Any) {
                val receipt = inbox.accept(epoch)!!
                assertTrue(inbox.beginAcknowledgement(receipt))
                inbox.acknowledge(receipt, "local", value)
            }
            val old = Any()
            acknowledge(old)
            assertSame(old, inbox.pendingRoute())
            if (published) inbox.advertise(epoch)
            inbox.discardUsedRoute(old)
            assertNull(inbox.pendingRoute())
            assertNull(inbox.latest.get())
            assertFalse(inbox.awaitingPublication("car"))
            val fresh = Any()
            acknowledge(fresh)
            inbox.discardUsedRoute(old)
            inbox.advertise(epoch)
            inbox.discardUsedRoute(old)
            assertSame(fresh, inbox.latest.get())
            assertEquals(if (published) listOf(old, fresh) else listOf(fresh), delivered)
        }
    }

    @Test fun availabilityWaitsForThisNetworksAckAndBoundedProofOnly() {
        var now = 0L
        val inbox = CtrlInvitationInbox<String, String, String>({ now }) { _, _ -> }
        val epoch = checkNotNull(inbox.select("car"))
        val first = checkNotNull(inbox.accept(epoch))
        assertTrue(inbox.beginAcknowledgement(first))
        assertTrue(inbox.blocksAvailabilityOn("car"))
        assertFalse(inbox.blocksAvailabilityOn("other"))
        inbox.finishAcknowledgement(first)
        assertFalse(inbox.blocksAvailabilityOn("car"))
        val second = checkNotNull(inbox.accept(epoch))
        assertTrue(inbox.beginAcknowledgement(second))
        inbox.acknowledge(second, "local", "invite")
        inbox.finishAcknowledgement(second)
        assertTrue(inbox.blocksAvailabilityOn("car"))
        now += CtrlInvitationInbox.CONFIRMATION_WAIT_MILLIS
        assertFalse(inbox.blocksAvailabilityOn("car"))
        inbox.addresses(epoch, setOf("local"))
        inbox.advertise(epoch)
        assertTrue(inbox.blocksAvailabilityOn("car"))
        val old = checkNotNull(inbox.accept(epoch))
        assertTrue(inbox.beginAcknowledgement(old))
        val next = checkNotNull(inbox.select("car", replace = true))
        assertFalse(inbox.blocksAvailabilityOn("car"))
        val fresh = checkNotNull(inbox.accept(next))
        assertTrue(inbox.beginAcknowledgement(fresh))
        inbox.finishAcknowledgement(old)
        assertTrue(inbox.blocksAvailabilityOn("car"))
        inbox.finishAcknowledgement(fresh)
        assertFalse(inbox.blocksAvailabilityOn("car"))
    }

    @Test fun acknowledgementStaysVisibleUntilTheInviteIsPublished() {
        lateinit var inbox: CtrlInvitationInbox<String, String, String>
        inbox = CtrlInvitationInbox { _, _ -> assertTrue(inbox.awaitingAcknowledgement) }
        val epoch = checkNotNull(inbox.select("wifi"))
        inbox.advertise(epoch)
        inbox.addresses(epoch, setOf("local"))
        val receipt = checkNotNull(inbox.accept(epoch))
        assertTrue(inbox.beginAcknowledgement(receipt))
        inbox.acknowledge(receipt, "local", "invite")
        assertFalse(inbox.awaitingAcknowledgement)
        assertEquals("invite", inbox.latest.get())
    }

    @Test fun handoffRequiresBothACompletedAckAndTheCurrentNetworksLocalAddress() {
        val targets = CtrlReceiverEpoch()
        var now = 100L
        val inbox = CtrlInvitationInbox<String, String, CtrlInvitation<String>>(
            clockMillis = { now }, valueIsCurrent = { it.isOn(it.network) },
        ) { _, _ -> }
        val epoch = checkNotNull(inbox.select("car wifi"))
        val ticket = checkNotNull(targets.ticket())
        fun invite(host: String) = CtrlInvitation(host, now, epoch, null) { targets.isCurrent(ticket) }
        inbox.addresses(epoch, setOf("car-local"))

        val failed = checkNotNull(inbox.accept(epoch))
        assertTrue(inbox.beginAcknowledgement(failed))
        assertNull(inbox.pendingRoute())
        inbox.finishAcknowledgement(failed)
        assertNull(inbox.pendingRoute())

        val offNetwork = checkNotNull(inbox.accept(epoch))
        assertTrue(inbox.beginAcknowledgement(offNetwork))
        inbox.acknowledge(offNetwork, "other-wifi-local", invite("192.168.0.1"))
        assertNull(inbox.pendingRoute())

        val next = invite("192.168.230.1")
        val receipt = checkNotNull(inbox.accept(epoch))
        assertTrue(inbox.beginAcknowledgement(receipt))
        assertNull(inbox.pendingRoute())
        inbox.acknowledge(receipt, "car-local", next)
        assertSame(next, inbox.pendingRoute())
        assertNull(inbox.latest.get()) // The ACK and the address proof precede advertisement.
        now += CtrlInvitationInbox.CONFIRMATION_WAIT_MILLIS
        assertNull(inbox.pendingRoute())

        val later = checkNotNull(inbox.accept(epoch))
        assertTrue(inbox.beginAcknowledgement(later))
        inbox.acknowledge(later, "car-local", invite("192.168.230.2"))
        assertNotNull(inbox.pendingRoute())
        targets.change {}
        targets.change {}
        assertNull(inbox.pendingRoute())
    }

    @Test fun credentialRevocationRejectsTheOldAckBeforeItsFirstWrite() {
        val gate = CtrlAckGate()
        val old = gate.generation()
        gate.revoke()
        assertNull(gate.write(old, { true }) { error("revoked HTTP 200") })
        assertNull(gate.write(gate.generation(), { false }) { error("lost Wi-Fi HTTP 200") })
        assertEquals(3, gate.write(gate.generation(), { true }) { 3 })
    }

    @Test fun changingTheSelectedReceiverRetiresAnUnverifiedInvitationOnTheSameWifi() {
        val targets = CtrlReceiverEpoch()
        val published = mutableListOf<String>()
        val inbox = CtrlInvitationInbox<String, String, CtrlInvitation<String>>(
            valueIsCurrent = { it.isOn(it.network) },
        ) { _, invite -> published.add(invite.host) }
        val network = checkNotNull(inbox.select("car wifi"))
        val a = checkNotNull(targets.ticket())
        val old = CtrlInvitation("old peer", 0L, network, null, proofIsCurrent = { targets.isCurrent(a) })
        val receipt = checkNotNull(inbox.accept(network))
        inbox.advertise(network)
        assertTrue(inbox.beginAcknowledgement(receipt))
        inbox.acknowledge(receipt, "local", old) // ACK written, local address confirmation pending.
        assertTrue(inbox.awaitingConfirmation)
        targets.change {
            assertNull(targets.ticket())
            assertFalse(old.isOn("car wifi"))
        }
        targets.change {} // B to A. The network and address are still the same.
        inbox.addresses(network, setOf("local"))
        assertNull(inbox.latest.get())
        assertFalse(inbox.awaitingConfirmation)

        val replacement = checkNotNull(inbox.select("car wifi", replace = true))
        val current = checkNotNull(targets.ticket())
        val fresh = CtrlInvitation("current peer", 1L, replacement, null, proofIsCurrent = { targets.isCurrent(current) })
        inbox.advertise(replacement)
        inbox.addresses(replacement, setOf("local"))
        inbox.offer(checkNotNull(inbox.accept(replacement)), "local", fresh)
        assertEquals(listOf("current peer"), published)
        assertFalse(inbox.latest.discard(old))
        assertSame(fresh, inbox.latest.get())
    }

    @Test fun anAckWaitingForPublicationCannotPublishOrExpireTheNewTargetsInvitation() {
        val targets = CtrlReceiverEpoch()
        var now = 100L
        var switchAtPublication = true
        val published = mutableListOf<CtrlInvitation<String>>()
        val inbox = CtrlInvitationInbox<String, String, CtrlInvitation<String>>(
            clockMillis = { now }, valueIsCurrent = { it.isOn(it.network) },
            publishWhileCurrent = { invite, commit ->
                if (switchAtPublication) {
                    switchAtPublication = false
                    targets.change {} // A to B, after the old ACK and address check.
                    targets.change {} // B to A, with the same network and address.
                }
                targets.runIfCurrent(checkNotNull(invite.receiverTicket), commit)
            },
        ) { _, invite -> published += invite }
        val oldEpoch = checkNotNull(inbox.select("car wifi"))
        val oldTicket = checkNotNull(targets.ticket())
        val oldInvite = CtrlInvitation("same peer", now, oldEpoch, null, receiverTicket = oldTicket) { targets.isCurrent(oldTicket) }
        val oldAck = checkNotNull(inbox.accept(oldEpoch))
        val lateAck = checkNotNull(inbox.accept(oldEpoch))
        assertTrue(inbox.beginAcknowledgement(oldAck))
        assertTrue(inbox.beginAcknowledgement(lateAck))
        inbox.advertise(oldEpoch)
        inbox.acknowledge(oldAck, "local", oldInvite)
        assertFalse(inbox.retireConnectRequests(200L))
        inbox.addresses(oldEpoch, setOf("local"))
        assertNull(inbox.latest.get())
        assertTrue(published.isEmpty())

        now = 201L
        val currentEpoch = checkNotNull(inbox.select("car wifi", receiverChanged = true))
        val ticket = checkNotNull(targets.ticket())
        val newInvite = CtrlInvitation("same peer", now, currentEpoch, null, receiverTicket = ticket) { targets.isCurrent(ticket) }
        val currentAck = checkNotNull(inbox.accept(currentEpoch))
        assertTrue(inbox.beginAcknowledgement(currentAck))
        inbox.acknowledge(lateAck, "local", oldInvite)
        inbox.finishAcknowledgement(lateAck)
        assertTrue(inbox.awaitingAcknowledgement)
        inbox.advertise(currentEpoch)
        inbox.addresses(currentEpoch, setOf("local"))
        inbox.acknowledge(currentAck, "local", newInvite)
        assertEquals(listOf(newInvite), published)
        assertSame(newInvite, inbox.latest.get())
    }
    @Test fun networkLossPublicationAndAckWriteAreSerialized() {
        val gate = CtrlAckGate()
        val listenerGeneration = gate.generation()
        val recorded = CountDownLatch(1)
        val finishPublication = CountDownLatch(1)
        val writerWaiting = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val loss = pool.submit {
                gate.publishRevocation({ true }) {
                    recorded.countDown()
                    assertTrue(finishPublication.await(2, TimeUnit.SECONDS))
                }
            }
            assertTrue(recorded.await(2, TimeUnit.SECONDS))
            val ack = pool.submit<Int?> {
                writerWaiting.countDown()
                gate.write(listenerGeneration, { true }) { error("revoked listener wrote HTTP 200") }
            }
            assertTrue(writerWaiting.await(2, TimeUnit.SECONDS))
            assertFalse(ack.isDone)
            finishPublication.countDown()
            loss.get(2, TimeUnit.SECONDS)
            assertNull(ack.get(2, TimeUnit.SECONDS))
            assertEquals(3, gate.write(gate.generation(), { true }) { 3 })
        } finally {
            finishPublication.countDown()
            pool.shutdownNow()
        }
    }
    @Test fun radioObservationRevokesAnAckOnlyWhenItInvalidatesTheCurrentProof() {
        val gate = CtrlAckGate()
        val listener = gate.generation()
        assertFalse(gate.revokeIf({ false }) { error("stale observation revoked the current proof") })
        assertEquals(1, gate.write(listener, { true }) { 1 })

        var revoked = false
        assertTrue(gate.revokeIf({ true }) { revoked = true })
        assertTrue(revoked)
        assertNull(gate.write(listener, { true }) { error("old proof wrote an ACK") })
    }

    @Test fun replacingTheListenerOnTheSameNetworkRetiresItsOpenAcknowledgement() {
        val inbox = CtrlInvitationInbox<String, String, String> { _, _ -> fail("retired invite published") }
        val old = checkNotNull(inbox.select("wifi"))
        val receipt = checkNotNull(inbox.accept(old))
        assertTrue(inbox.beginAcknowledgement(receipt))
        val replacement = checkNotNull(inbox.select("wifi", replace = true))
        assertFalse(inbox.awaitingAcknowledgement)
        assertFalse(inbox.canAcknowledge(receipt))
        assertNull(inbox.accept(old))
        inbox.acknowledge(receipt, "local", "old")
        assertTrue(inbox.beginAcknowledgement(checkNotNull(inbox.accept(replacement))))
        inbox.finishAcknowledgement(receipt)
        assertTrue(inbox.awaitingAcknowledgement)
    }
    @Test fun confirmationAfterTheRetryDeadlineCannotPublishBeforeTheNextPoll() {
        var now = 100L
        val requests = CtrlInvitationInbox<String, String, String>({ now }) { _, _ -> fail("late invitation published") }
        val epoch = requests.select("A")!!
        val receipt = requests.accept(epoch)!!
        requests.advertise(epoch)
        assertTrue(requests.beginAcknowledgement(receipt))
        requests.acknowledge(receipt, "local", "waiting")
        assertFalse(requests.retireConnectRequests(200L))
        now = 201L
        requests.addresses(epoch, setOf("local"))
        assertNull(requests.latest.get())
        assertTrue(requests.retireConnectRequests(200L))
    }

    @Test fun retryCannotDiscardAnAcknowledgedInvitationWaitingForAddressConfirmation() {
        val epoch = inbox.select("A")!!
        val receipt = inbox.accept(epoch)!!
        assertTrue(inbox.beginAcknowledgement(receipt))
        inbox.offer(receipt, "local", "confirmed after ACK")
        inbox.finishAcknowledgement(receipt)
        assertFalse(inbox.retireConnectRequests())
        inbox.advertise(epoch)
        inbox.addresses(epoch, setOf("local"))
        assertEquals("confirmed after ACK", inbox.latest.get())
    }

    @Test fun manualRetryStopsWaitingForAnAcknowledgedInvitationAtItsDeadline() {
        var now = 100L
        val requests = CtrlInvitationInbox<String, String, String>({ now }) { _, _ -> fail("old invitation published") }
        val epoch = requests.select("A")!!
        val receipt = requests.accept(epoch)!!
        assertTrue(requests.beginAcknowledgement(receipt))
        requests.offer(receipt, "local", "not confirmed")
        requests.finishAcknowledgement(receipt)
        assertFalse(requests.retireConnectRequests(200L))
        now = 200L
        assertTrue(requests.retireConnectRequests(200L))
        requests.advertise(epoch)
        requests.addresses(epoch, setOf("local"))
        assertNull(requests.latest.get())
        assertFalse(requests.beginAcknowledgement(requests.accept(epoch)!!))
    }

    @Test fun additionalRequestsCannotExtendTheRetryDeadlineWhileAnAckIsFinishing() {
        var now = 100L
        val requests = CtrlInvitationInbox<String, String, String>({ now }) { _, _ -> }
        val epoch = requests.select("A")!!
        val first = requests.accept(epoch)!!
        assertTrue(requests.beginAcknowledgement(first))
        assertFalse(requests.retireConnectRequests(200L))
        now = 200L
        assertFalse(requests.beginAcknowledgement(requests.accept(epoch)!!))
        assertTrue(requests.canAcknowledge(first))
        requests.finishAcknowledgement(first)
        assertTrue(requests.retireConnectRequests(300L))
    }

    @Test fun retryRetiresLateHeadersAndCannotTakeAnAlreadyAdmittedHttpSuccess() {
        val epoch = inbox.select("A")!!
        val admitted = inbox.accept(epoch)!!
        val late = inbox.accept(epoch)!!
        assertTrue(inbox.beginAcknowledgement(admitted))
        assertFalse(inbox.retireConnectRequests())
        inbox.select("B")
        assertFalse(inbox.canAcknowledge(admitted))
        assertFalse(inbox.retireConnectRequests())
        inbox.finishAcknowledgement(admitted)
        assertTrue(inbox.retireConnectRequests())
        assertFalse(inbox.beginAcknowledgement(late))
        assertFalse(inbox.beginAcknowledgement(inbox.accept(inbox.current!!)!!))
    }

    private val events = mutableListOf<String>()
    private val inbox = CtrlInvitationInbox<String, String, String> { _, invite -> events += invite }

    @Test fun selectedInvitationSurvivesADifferentAddressUntilItsNetworkEpochIsRetired() {
        val requests = CtrlInvitationInbox<String, String, CtrlInvitation<String>> { _, _ -> }
        val wifi = checkNotNull(requests.select("car"))
        requests.advertise(wifi)
        requests.addresses(wifi, setOf("local-v4", "local-v6"))
        val v6 = CtrlInvitation("fe80::1234%wlan0", 100, wifi, "car")
        requests.offer(checkNotNull(requests.accept(wifi)), "local-v6", v6)
        val selected = checkNotNull(requests.latest.get())
        val v4 = CtrlInvitation("192.168.5.1", 118, wifi, "car")
        requests.offer(checkNotNull(requests.accept(wifi)), "local-v4", v4)
        assertSame(v4, requests.latest.get())
        assertEquals("fe80::1234%wlan0", selected.host)
        assertTrue(selected.isOn("car"))
        requests.select(null)
        requests.select("car")
        assertFalse(selected.isOn("car"))
    }

    @Test fun lateAWithIdenticalAddressesCannotPublishOrConsumeB() {
        val a = inbox.select("A")!!
        val old = inbox.accept(a)!!
        val b = inbox.select("B")!!
        inbox.advertise(b)
        inbox.addresses(b, setOf("local"))
        val current = inbox.accept(b)!!
        inbox.offer(current, "local", "B invite")
        inbox.offer(old, "local", "A invite")
        inbox.addresses(a, setOf("local"))
        assertNull(inbox.accept(a))
        assertEquals(listOf("B invite"), events)
        assertEquals("B invite", inbox.latest.get())
    }

    @Test fun validAckPendingAddressIsDiscardedIfEpochChangesBeforeConfirmation() {
        val a = inbox.select("A")!!
        inbox.advertise(a)
        inbox.offer(inbox.accept(a)!!, "local", "ACKed on A")
        assertTrue(inbox.awaitingConfirmation)
        assertTrue(events.isEmpty())

        val b = inbox.select("B")!!
        inbox.advertise(b)
        inbox.addresses(b, setOf("local"))
        inbox.addresses(a, setOf("local"))
        assertFalse(inbox.awaitingConfirmation)
        assertNull(inbox.latest.get())
        assertTrue(events.isEmpty())
    }

    @Test fun earlyBAwaitsBothAdvertisementAndLocalAddressInEitherOrder() {
        for (linksFirst in listOf(true, false)) {
            inbox.select(null)
            val b = inbox.select("B")!!
            val received = inbox.accept(b)!!
            inbox.offer(received, "local", "early")
            inbox.addresses(b, setOf("other"))
            val previous = events.size
            if (linksFirst) inbox.addresses(b, setOf("local")) else inbox.advertise(b)
            assertNull(inbox.latest.get())
            assertTrue(inbox.awaitingConfirmation)
            if (linksFirst) inbox.advertise(b) else inbox.addresses(b, setOf("local"))
            inbox.advertise(b)
            inbox.addresses(b, setOf("local"))
            assertEquals(previous + 1, events.size)
            assertEquals("early", inbox.latest.get())
            assertFalse(inbox.awaitingConfirmation)
        }
    }

    @Test fun sameAddressReinviteCannotBeOverwrittenBySlowerRequestOrConsumedByOldCleanup() {
        val b = inbox.select("B")!!
        inbox.advertise(b)
        inbox.addresses(b, setOf("same"))
        val first = inbox.accept(b)!!
        inbox.offer(first, "same", "one")
        val slow = inbox.accept(b)!!
        inbox.offer(inbox.accept(b)!!, "same", "three")
        inbox.offer(slow, "same", "two")
        assertFalse(inbox.latest.discard("one"))
        assertEquals("three", inbox.latest.get())
        assertEquals(listOf("one", "three"), events)
        inbox.select(null)
        inbox.offer(first, "same", "late")
        assertNull(inbox.latest.get())
        assertEquals(2, events.size)
    }

    @Test fun onlyConfirmedBMayCancelTheQueuedBluetoothHandoff() {
        val slots = BmwCafeReservations<Closeable>()
        val invited = mutableListOf<String>()
        val requests = CtrlInvitationInbox<String, String, String> { epoch, value ->
            slots.retire(1, currentInvite = epoch::isCurrent)
            invited += value
        }
        val a = requests.select("A")!!
        requests.advertise(a)
        requests.addresses(a, setOf("local"))
        val lateA = requests.accept(a)!!
        val b = requests.select("B")!!
        var closes = 0
        val old = Closeable {}
        assertTrue(slots.reserve(1, old, Closeable { closes++ }) {})
        slots.exited(old)
        requests.offer(requests.accept(b)!!, "local", "B")
        requests.offer(lateA, "local", "A")
        requests.advertise(b)
        assertEquals(0, closes)
        assertTrue(invited.isEmpty())
        requests.addresses(b, setOf("local"))
        requests.addresses(b, setOf("local"))
        assertEquals(1, closes)
        assertEquals(listOf("B"), invited)
        assertEquals("B", requests.latest.get())
    }
}
