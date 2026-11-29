package io.github.hypercar.iap2

import org.junit.Assert.*
import org.junit.Test

class Iap2CallControlTest {
    @Test fun ordinaryPhonePermissionsEnableDialButDoNotAuthorizeOngoingCallControl() {
        val access = Iap2CallAccess(phoneState = true, callPhone = true, manageOngoingCalls = false)
        assertTrue(access.allows(Iap2CallCommand.Dial("5550100")))
        assertFalse(access.allows(Iap2CallCommand.Accept(null, endAndAccept = false)))
        assertFalse(access.allows(Iap2CallCommand.End(null)))
        assertFalse(access.allows(Iap2CallCommand.Hold(null, held = true)))
        assertFalse(access.allows(Iap2CallCommand.Mute(true)))
        assertFalse(access.allows(Iap2CallCommand.Swap))
    }

    @Test fun telecomAuthorizationEnablesOngoingCallControlWithoutCallPhone() {
        val access = Iap2CallAccess(phoneState = true, callPhone = false, manageOngoingCalls = true)
        assertTrue(access.allows(Iap2CallCommand.Accept(null, endAndAccept = false)))
        assertFalse(access.allows(Iap2CallCommand.Dial("5550100")))
        val revoked = access.copy(phoneState = false)
        assertFalse(revoked.allows(Iap2CallCommand.Accept(null, endAndAccept = false)))
        assertFalse(revoked.copy(callPhone = true).allows(Iap2CallCommand.Dial("5550100")))
    }

    @Test fun callActionsPreserveTargetAndRejectAmbiguousPayloads() {
        val id = "901608cb-cc88-48e5-8081-306be0094912"
        val target = Iap2Csm.string(1, id)
        val end = Iap2Csm.u8(0, 0)
        assertEquals(Iap2CallCommand.End(id), Iap2CallCommand.parse(0x415c, end + target))
        assertNull(Iap2CallCommand.parse(0x415c, end + target + target))
        assertNull(Iap2CallCommand.parse(0x415c, end + target + byteArrayOf(0)))
        assertNull(Iap2CallCommand.parse(0x415c, Iap2Csm.u8(0, 1) + target))
        assertEquals(Iap2CallCommand.Accept(null, true), Iap2CallCommand.parse(0x415b, Iap2Csm.u8(0, 1)))
        assertEquals(Iap2CallCommand.Mute(false), Iap2CallCommand.parse(0x4160, Iap2Csm.u8(0, 0)))
        assertNull(Iap2CallCommand.parse(0x4160, byteArrayOf()))
    }

    @Test fun replacementReportsOldCallEndedEvenWhenNewCallHasSameState() {
        val old = Iap2CallReport(Iap2CallState.ACTIVE, id = "old")
        val new = old.copy(id = "new")
        assertEquals(old.copy(state = Iap2CallState.DISCONNECTED),
            nextIap2CallReport(listOf(new), mapOf(old.id to old), false))
        assertEquals(new, nextIap2CallReport(listOf(new), emptyMap(), false))
        assertNull(nextIap2CallReport(listOf(new), mapOf(new.id to new), false))
        assertEquals(listOf(2, 4), Iap2Csm.parseParams(new.wireBody(setOf(0, 2, 4))).map { it.id })
    }

    @Test fun wifiReplyRechecksCallIdentityAndSubscriptionAtFirstWrite() {
        var time = 1000L
        val old = Iap2CallReport(Iap2CallState.ACTIVE, "old")
        val replacement = old.copy(id = "new")
        var calls = listOf(old)
        val subscriptions = Iap2StatusSubscriptions(
            wifi = true, clock = { time }, detailedCalls = true,
            callState = { Iap2CallSample.Known(Iap2CallState.ACTIVE, time, calls) },
        )
        subscriptions.authenticated()
        subscriptions.handle(Iap2Csm.Frame(0x4154, Iap2Csm.param(2, byteArrayOf()) + Iap2Csm.param(4, byteArrayOf())))
        val oldReply = subscriptions.guardWifiReply(subscriptions.drain().single())!!
        assertTrue(oldReply.canStart())
        calls = listOf(replacement)
        time++
        assertFalse(oldReply.canStart())
        oldReply.onDiscarded?.invoke()
        val newReply = subscriptions.guardWifiReply(subscriptions.drain().single())!!
        assertEquals("new", Iap2Csm.parseParams(newReply.frame.body).last().asStringOrNull())
        subscriptions.handle(Iap2Csm.Frame(0x4156, byteArrayOf()))
        assertFalse(newReply.canStart())
        assertTrue(subscriptions.drain().isEmpty())
    }

    @Test fun holdAndSwapAvailabilityFollowCurrentTelecomCapabilities() {
        val active = Iap2CallReport(Iap2CallState.ACTIVE, "active", canHold = true)
        val held = Iap2CallReport(Iap2CallState.HELD, "held", canHold = true)
        assertEquals(emptyMap<Int, Boolean>(), Iap2CommunicationsSource.availableCallActions(null))
        assertEquals(mapOf(14 to false, 15 to false, 17 to true),
            Iap2CommunicationsSource.availableCallActions(listOf(active)))
        assertEquals(mapOf(14 to false, 15 to true, 17 to false),
            Iap2CommunicationsSource.availableCallActions(listOf(active, held)))
        assertEquals(false,
            Iap2CommunicationsSource.availableCallActions(listOf(active, held.copy(canHold = false)))[15])
    }

    @Test fun wifiCallDiagnosticOnlyReportsAnActuallyWrittenUpdate() {
        val time = 1000L
        val written = mutableListOf<Iap2CallState>()
        val subscriptions = Iap2StatusSubscriptions(
            wifi = true, clock = { time },
            callState = { Iap2CallSample.Known(Iap2CallState.RINGING, time) },
            onWifiCallWritten = { written += it },
        )
        subscriptions.authenticated()
        subscriptions.handle(Iap2Csm.Frame(0x4154, byteArrayOf()))
        val discarded = subscriptions.guardWifiReply(subscriptions.drain().single())!!
        discarded.onDiscarded?.invoke()
        assertTrue(written.isEmpty())
        val sent = subscriptions.guardWifiReply(subscriptions.drain().single())!!
        assertTrue(written.isEmpty())
        sent.onWritten?.invoke()
        assertEquals(listOf(Iap2CallState.RINGING), written)
    }
}
