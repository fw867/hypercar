package io.github.hypercar.iap2

import io.github.hypercar.net.BluetoothHotspot
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test

class Iap2SessionGateTest {
    @Test fun hcp3StandbyRfcommCountsEvenWhenItEndsBeforeTheFirstRetry() {
        val gate = Iap2SessionGate()
        val ticket = gate.ticket()!!
        var drops = 0
        val peer = "12:34:56:78:9A:BC"
        val other = "12:34:56:78:9A:DE"
        val selection = RfcommCarSelection(3, peer)
        fun retry(round: Hcp3AudioHandoff, receiver: String = peer, attempt: Long = 7, car: Long = 3) {
            assertTrue(gate.prepareOutboundProfiles(ticket, { true }, { round.protects(attempt, car, receiver, 2) }) {
                if (it()) drops++
            })
        }
        // The standby connection already contributed to the counter at beginConnect.
        val inherited = Hcp3AudioHandoff(7, selection, activePeer = peer, standby = null, baseline = 2)
        retry(inherited)
        assertEquals(0, drops)
        // A current 0x5703 can trigger the same handoff immediately after EOF.
        val source = Iap2EndpointGeneration(42)
        val report = CarPlayEndpoint("Audi", "test-password", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = BluetoothHotspot.fromPeer(peer, "Audi"), sourceGeneration = source)
        retry(Hcp3AudioHandoff(7, selection, activePeer = null, standby = report, baseline = 2))
        assertEquals(0, drops)
        retry(inherited, receiver = other)
        retry(inherited, attempt = 8)
        retry(inherited, car = 4)
        retry(Hcp3AudioHandoff(7, selection, activePeer = other, standby = report, baseline = 2), receiver = other)
        source.retire()
        val fresh = Hcp3AudioHandoff(7, selection, activePeer = null, standby = report, baseline = 2)
        retry(fresh)
        assertEquals(5, drops)
        assertTrue(fresh.protects(7, 3, peer, 3))
    }

    @Test fun hcp3RetriesRfcommWithoutDroppingAudioAgainAfterAnEarlyHandshakeFailure() {
        val gate = Iap2SessionGate()
        val ticket = gate.ticket()!!
        var drops = 0
        fun prepare(protectAudio: Boolean) = gate.prepareOutboundProfiles(ticket,
            current = { true }, preserveAudio = { protectAudio }) { allowed ->
            if (allowed()) drops++
        }

        assertTrue(prepare(false))
        assertEquals(1, drops)
        // RFCOMM was admitted and then closed. The same round still protects HFP/A2DP.
        assertTrue(prepare(true))
        assertEquals(1, drops)
        gate.outboundPausedForWifi = true
        assertFalse(prepare(true))
    }

    @Test fun lateProfileCallbackRechecksAudioProtectionAndOutboundOwnershipIndependently() {
        val gate = Iap2SessionGate()
        val ticket = gate.ticket()!!
        var current = true
        var protectAudio = false
        val mayDial = gate.prepareOutboundProfiles(ticket, { current }, { protectAudio }) { allowed ->
            assertTrue(allowed())
            protectAudio = true
            assertFalse(allowed())
        }
        assertTrue(mayDial)

        protectAudio = false
        val superseded = gate.prepareOutboundProfiles(ticket, { current }, { protectAudio }) { allowed ->
            current = false // another RFCOMM session won while the proxy was being acquired
            assertFalse(allowed())
        }
        assertFalse(superseded)
    }

    @Test fun replacingTheTicketDuringProfileLookupCancelsBothTheDropAndDial() {
        val gate = Iap2SessionGate()
        val ticket = gate.ticket()!!
        val mayDial = gate.prepareOutboundProfiles(ticket, { true }, { false }) { allowed ->
            assertTrue(allowed())
            gate.setEnabled(false)
            gate.setEnabled(true)
            assertFalse(allowed())
        }
        assertFalse(mayDial)
    }

    @Test fun preparedInboundTicketSurvivesOpeningForHandshakeWithoutEnablingOutboundEarly() {
        val gate = Iap2SessionGate()
        val old = gate.ticket()!!
        gate.setEnabled(false)
        assertNull(gate.inboundTicket())
        gate.prepareInbound()
        val incoming = gate.inboundTicket()!!
        assertNull(gate.ticket())
        assertFalse(gate.allowsOutbound(incoming))
        assertNull(gate.admitInbound(old))
        assertTrue(gate.canHoldInbound(incoming))
        gate.setEnabled(true)
        assertEquals(incoming, gate.admitInbound(incoming))
        assertNull(gate.admitInbound(old))
    }

    @Test fun cancellingPreparationNeverRevivesItsTicketOnOrdinaryStandbyStart() {
        val gate = Iap2SessionGate()
        gate.setEnabled(false)
        gate.prepareInbound()
        val abandoned = gate.inboundTicket()
        gate.setEnabled(false)
        gate.setEnabled(true)
        assertNull(gate.admitInbound(abandoned))
        assertNotNull(gate.admitInbound(gate.inboundTicket()))
    }
    @Test fun admissionKeepsTheTicketObservedAtAcceptEvenAfterListenerResumes() {
        val gate = Iap2SessionGate()
        val oldAccept = gate.ticket()
        gate.setEnabled(false)
        val pausedAccept = gate.ticket()
        gate.setEnabled(true)
        val newAccept = gate.ticket()
        assertNull(gate.admitInbound(oldAccept))
        assertNull(gate.admitInbound(pausedAccept))
        gate.outboundPausedForWifi = true
        assertEquals(newAccept, gate.admitInbound(newAccept))
    }
    @Test fun wifiHandoffLeavesCurrentAndIncomingSessionsUsableAndPausesNewDials() {
        val gate = Iap2SessionGate()
        val current = gate.ticket()!!
        gate.outboundPausedForWifi = true
        assertTrue(gate.allows(current))
        assertTrue(gate.allows(gate.ticket()!!))
        assertFalse(gate.allowsOutbound(current))
        gate.outboundPausedForWifi = false
        assertTrue(gate.allowsOutbound(current))
    }

    @Test fun pausedTicketsNeverReviveWhenManualStartOrCooldownResumes() {
        val gate = Iap2SessionGate()
        val queuedBeforeStop = gate.ticket()!!
        gate.setEnabled(false)
        assertNull(gate.ticket())
        assertFalse(gate.allows(queuedBeforeStop))
        gate.setEnabled(true)
        val manualStart = gate.ticket()!!
        assertFalse(gate.allows(queuedBeforeStop))
        assertTrue(gate.allows(manualStart))
        gate.setEnabled(true) // repeated standby update must not retire an active session
        assertTrue(gate.allows(manualStart))
    }

    @Test fun delayedInboundWorkerCannotStartAfterPauseAndResume() {
        val gate = Iap2SessionGate()
        val ticket = gate.ticket()!!
        val ready = CountDownLatch(1)
        val release = CountDownLatch(1)
        val started = AtomicBoolean(false)
        val worker = Thread { ready.countDown(); release.await(); started.set(gate.allows(ticket)) }
        worker.start(); ready.await()
        gate.setEnabled(false); gate.setEnabled(true)
        release.countDown(); worker.join(2_000)
        assertFalse(worker.isAlive)
        assertFalse(started.get())
        assertTrue(gate.allows(gate.ticket()!!))
    }

    private class Socket : Closeable { var closed = false; override fun close() { closed = true } }

    @Test fun cooldownRejectsConnectionsWithoutRemovingOrReregisteringSdpListener() {
        val gate = Iap2SessionGate()
        var opens = 0
        var server: Socket? = null
        val listener = RecoveringListener<Socket, Socket>(
            ownerAlive = { true },
            open = { Socket().also { opens++; server = it } },
            accept = { Socket() },
            onFailure = { _, error -> throw error },
            awaitRetry = {},
        )
        val first = listener.acceptNext()!!
        assertTrue(gate.allows(gate.ticket()!!)); first.close()
        gate.setEnabled(false)
        repeat(10) {
            val inbound = listener.acceptNext()!!
            assertNull(gate.ticket()) // the production admission path closes before handshake
            inbound.close()
            assertTrue(listener.isRegistered)
            assertFalse(server!!.closed)
        }
        gate.setEnabled(true)
        val resumed = listener.acceptNext()!!
        assertTrue(gate.allows(gate.ticket()!!)); resumed.close()
        assertEquals(1, opens)
        listener.close()
        assertTrue(server!!.closed)
    }
}
