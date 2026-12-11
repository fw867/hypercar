package io.github.hypercar.net

import java.io.Closeable
import java.io.IOException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import org.junit.Assert.*
import org.junit.Test

class SessionSocketLeaseTest {
    @Test fun nativeTerminalWhileAndroidLossIsPendingKeepsTheLossEvidence() {
        val lease = SessionSocketLease("car")
        assertTrue(lease.beginWifiLossCheck())
        assertTrue(lease.beginWifiLossCheck())
        lease.finishWifiLossCheck()
        lease.noteTransportEnded()
        lease.finishWifiLossCheck()
        assertTrue(lease.endedDuringWifiLossCheck)
        assertFalse(lease.beginWifiLossCheck())
        val healthy = SessionSocketLease("car")
        assertTrue(healthy.beginWifiLossCheck())
        healthy.finishWifiLossCheck()
        healthy.noteTransportEnded()
        assertFalse(healthy.endedDuringWifiLossCheck)
    }

    @Test fun graceWaitAllowsTheNativeFeedbackRetryButStopsOnActualRouteLoss() = kotlinx.coroutines.test.runTest {
        val lease = SessionSocketLease("car")
        var active = true
        var route = true
        val lateReply = async { lease.verifyWifiLoss(100, { active }, { route }) }
        delay(5_000)
        assertFalse(lateReply.isCompleted)
        lease.noteFeedbackReply(105)
        assertEquals(SessionSocketLease.WifiLossResult.KEEP, lateReply.await())
        route = false
        assertEquals(SessionSocketLease.WifiLossResult.ROUTE_LOST, lease.verifyWifiLoss(100, { active }, { route }))
        route = true
        assertEquals(SessionSocketLease.WifiLossResult.NO_REPLY, lease.verifyWifiLoss(105, { active }, { route }))
        active = false
        assertEquals(SessionSocketLease.WifiLossResult.STALE, lease.verifyWifiLoss(105, { active }, { error("obsolete") }))
    }
    @Test fun onlyPostLossFeedbackOnTheLiveSocketLeaseCanPreserveItsRoute() {
        val lease = SessionSocketLease("old network")
        lease.noteFeedbackReply(100)
        assertFalse(lease.hasFeedbackAfter(100))
        lease.noteFeedbackReply(105)
        lease.noteFeedbackReply(99) // Older queued diagnostics can arrive later.
        assertTrue(lease.hasFeedbackAfter(100))
        assertFalse(SessionSocketLease("new network").hasFeedbackAfter(100))
        lease.noteTransportEnded()
        assertFalse(lease.hasFeedbackAfter(100))
        lease.noteFeedbackReply(110)
        assertFalse(lease.hasFeedbackAfter(100))
    }
    @Test fun anEndedAirPlayLeaseCanOnlyReleaseItsActualRfcommOwner() {
        val old = SessionSocketLease("car", 12)
        old.bindRfcomm(13)
        assertFalse(old.endedWithRfcomm(13))
        old.noteTransportEnded()
        old.bindRfcomm(14)
        assertFalse(old.endedWithRfcomm(12))
        assertTrue(old.endedWithRfcomm(13))
        assertFalse(old.endedWithRfcomm(14))
        assertFalse(SessionSocketLease("car").apply { noteTransportEnded() }.endedWithRfcomm(14))
    }

    @Test fun terminalObservationReleasesInboundBeforeCleanupWithoutChangingAnotherLease() {
        val old = SessionSocketLease("car")
        val replacement = SessionSocketLease("car")
        old.noteTransportEnded()
        assertFalse(old.blocksBluetoothInbound)
        assertTrue(old.isActive)
        assertTrue(replacement.blocksBluetoothInbound)
    }
    @Test fun invalidatedLeaseStopsOwningAirplayEvenWhileTheReferenceIsRetained() {
        val lease = SessionSocketLease("car")
        assertTrue(lease.isActive)
        lease.invalidate()
        assertFalse(lease.isActive)
    }

    @Test fun aRetiredFirstPairRouteReleasesInboundAndCannotHandOffAnAlreadyConnectingSocket() {
        val retiring = SessionSocketLease("car")
        val connected = SessionSocketLease("car", 2)
        var selected = true
        retiring.bindRfcomm(1) { selected }
        assertTrue(retiring.blocksBluetoothInbound)
        val socket = FakeSocket()
        assertThrows(IOException::class.java) {
            retiring.open({ socket }, { _, _ -> }, { selected = false }, { fail("retired socket reached the engine") })
        }
        assertTrue(socket.closed)
        assertFalse(retiring.blocksBluetoothInbound)
        assertFalse(retiring.isActive)
        assertTrue(connected.blocksBluetoothInbound)
    }

    private class FakeSocket : Closeable {
        var closed = false
        override fun close() { closed = true }
    }

    @Test fun bindPrecedesConnectAndKeepsCapturedNetwork() {
        var selected = "car"
        val lease = SessionSocketLease(selected)
        val socket = FakeSocket()
        val steps = mutableListOf<String>()
        selected = "cellular"
        val fd = lease.open({ socket }, { network, _ -> steps += "bind:$network" },
            { steps += "connect" }, { steps += "handoff"; 42 })
        assertEquals("cellular", selected)
        assertEquals(listOf("bind:car", "connect", "handoff"), steps)
        assertEquals(42, fd)
        assertTrue(socket.closed)
    }

    @Test fun bindingFailureClosesSocketWithoutConnectingOrFallingBack() {
        val lease = SessionSocketLease("lost-car")
        val socket = FakeSocket()
        var connected = false
        assertThrows(IOException::class.java) {
            lease.open({ socket }, { _, _ -> throw IOException("network gone") },
                { connected = true }, { fail("must not hand off") })
        }
        assertFalse(connected)
        assertTrue(socket.closed)
    }

    @Test fun connectionFailureClosesSocket() {
        val socket = FakeSocket()
        assertThrows(IOException::class.java) {
            SessionSocketLease("car").open({ socket }, { _, _ -> },
                { throw IOException("connect failed") }, { fail("must not hand off") })
        }
        assertTrue(socket.closed)
    }

    @Test fun cancellationDuringConnectRejectsHandoffAndLeavesNextSessionUsable() {
        val old = SessionSocketLease("old")
        val next = SessionSocketLease("new")
        val socket = FakeSocket()
        assertThrows(IOException::class.java) {
            old.open({ socket }, { _, _ -> }, { old.invalidate() }, { fail("stale fd") })
        }
        assertTrue(socket.closed)
        assertEquals("new", next.open({ FakeSocket() }, { _, _ -> }, {}, { next.network }))
    }

    @Test fun cancelledLeaseDoesNotCreateAnySocket() {
        val lease = SessionSocketLease("car")
        lease.invalidate()
        assertThrows(IOException::class.java) {
            lease.open({ fail("must not create"); FakeSocket() }, { _, _ -> }, {}, {})
        }
    }

    @Test fun failedHandoffClosesSocket() {
        val socket = FakeSocket()
        assertThrows(IOException::class.java) {
            SessionSocketLease("car").open({ socket }, { _, _ -> }, {}, { throw IOException("export failed") })
        }
        assertTrue(socket.closed)
    }
}
