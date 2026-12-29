package io.github.hypercar.iap2

import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import io.github.hypercar.bluetooth.CarTargetPolicy
import org.junit.Assert.*
import org.junit.Test

class CcncFallbackTest {
    @Test fun onlySilentRebondSkipsPromptAndRetiredLaunchCannotPromptInSuccessor() {
        assertTrue(CcncLink.allowBondPrompt(null, null, paired = true))
        assertTrue(CcncLink.allowBondPrompt(null, null, paired = false))
        assertTrue(CcncLink.allowBondPrompt(5L, 5L, paired = false))
        assertTrue(CcncLink.allowBondPrompt(null, 5L, paired = false))
        assertFalse(CcncLink.allowBondPrompt(null, 5L, paired = true))
        assertFalse(CcncLink.allowBondPrompt(5L, 5L, paired = true))
        assertFalse(CcncLink.allowBondPrompt(5L, null, paired = true))
        assertFalse(CcncLink.allowBondPrompt(5L, 6L, paired = false))
    }

    @Test fun failedDialWithoutAnAclDoesNotSwallowTheFirstActualConnection() {
        val link = CcncLink()
        val initial = link.revision
        assertTrue(link.beginDial(initial, "AB"))
        link.finishDial(initial, connected = false)
        assertEquals(initial, link.revision) // An error alone cannot grant a retry.
        assertTrue(link.connected("ab"))
        assertFalse(link.connected("AB"))
    }

    @Test fun finishingADialPreservesObservedAclsAndNewerInboundConnections() {
        val link = CcncLink()
        val initial = link.revision
        assertTrue(link.beginDial(initial, "AB"))
        assertFalse(link.connected("ab"))
        link.finishDial(initial, connected = false)
        assertFalse(link.connected("AB"))
        link.disconnected("AB")
        assertTrue(link.beginDial(initial, "AB"))
        link.finishDial(initial, connected = true)
        assertFalse(link.connected("ab"))
        link.disconnected("AB")
        assertTrue(link.beginDial(initial, "AB"))
        val inbound = link.restart("ab")
        link.finishDial(initial, connected = false)
        assertFalse(link.connected("AB"))
        assertEquals(inbound, link.revision)
    }

    @Test fun selfAclDuringConnectAndLateDuplicateKeepSocketAndOneDialBudget() {
        val link = CcncLink()
        val budget = CcncFallback()
        val round = CcncFallback.Round(1, RfcommCarSelection(1, null), 2, 0, link.revision)
        val current = { link.revision == round.linkRevision }
        budget.remaining(round, 0)
        assertTrue(budget.claim(round, 8000, true, current))
        assertTrue(link.beginDial(round.linkRevision, "AB"))
        assertFalse(link.connected("ab"))
        assertTrue(CcncLink.preferenceCurrent(null, "ab", "AB"))
        assertTrue(CcncLink.preferenceCurrent("old", "AB", "ab"))
        assertFalse(CcncLink.preferenceCurrent(null, "other", "AB"))
        assertFalse(CcncLink.preferenceCurrent(null, "AB", null))
        assertTrue(current())
        link.disconnected("other")
        assertFalse(link.connected("AB"))
        assertEquals(0L, budget.remaining(round.copy(linkRevision = link.revision), 20_000))
        assertFalse(budget.claim(round, 20_000, true, current))
        link.disconnected("ab")
        assertTrue(current())
        assertTrue(link.connected("AB"))
        assertFalse(link.connected("ab"))
        assertFalse(current())
        val next = round.copy(linkRevision = link.revision)
        assertEquals(8000L, budget.remaining(next, 25_000))
        assertFalse(budget.claim(next, 32_999, true) { true })
        assertTrue(budget.claim(next, 33_000, true) { true })
    }

    @Test fun firstAclHonorsGraceAndInboundWinsBeforeDialOrAdmission() {
        val link = CcncLink()
        val initial = link.revision
        assertTrue(link.connected("car"))
        assertFalse(link.beginDial(initial, "car"))
        val bond = link.restart("car")
        assertFalse(link.connected("car")) // pairing refresh must survive an ACL broadcast
        assertEquals(bond, link.revision)
        assertTrue(link.beginDial(bond, "car"))
        link.restart("car") // real RFCOMM inbound even from the same address
        assertNotEquals(bond, link.revision)
        assertFalse(link.beginDial(bond, "car"))
    }

    @Test fun automaticBondAndAclRequireCarEvidenceAndExcludeHeadsets() {
        val unknown = CarTargetPolicy.Peer("aa", false)
        assertFalse(CcncLink.automaticCar(unknown))
        assertFalse(CcncLink.automaticCar(unknown.copy(deviceClass = BluetoothClass.Device.WEARABLE_WRIST_WATCH)))
        assertTrue(CcncLink.automaticCar(unknown.copy(deviceClass = BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO)))
        assertTrue(CcncLink.automaticCar(unknown.copy(knownCar = true)))
        assertTrue(CcncLink.automaticCar(unknown.copy(cachedIap2 = true)))
        assertFalse(CcncLink.automaticCar(unknown.copy(cachedIap2 = true, name = "AirPods Pro")))
        assertFalse(CcncLink.automaticCar(unknown.copy(knownCar = true, type = BluetoothDevice.DEVICE_TYPE_LE)))
    }

    @Test fun inboundAndMissingServiceWinAtDeadlineAndOnlyOneDialCanStart() {
        val budget = CcncFallback()
        val round = CcncFallback.Round(1, RfcommCarSelection(1, "car"), 2, 0, 0)
        assertEquals(8000L, budget.remaining(round, 100))
        assertFalse(budget.claim(round, 8099, true) { true })
        assertFalse(budget.claim(round, 8100, true) { false })
        assertFalse(budget.claim(round, 8100, false) { true })
        assertTrue(budget.claim(round, 8100, true) { true })
        assertFalse(budget.claim(round, 18100, true) { true })
        val next = round.copy(linkRevision = 1)
        assertEquals(8000L, budget.remaining(next, 18100))
        assertFalse(budget.claim(round, 26100, true) { true })
        assertTrue(budget.claim(next, 26100, true) { true })
    }
}
