package io.github.hypercar.session

import io.github.hypercar.net.PhoneIdentitySnapshot
import io.github.hypercar.settings.PhoneMacSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CadillacHandoffTest {
    private val receiver = "AA:BB:CC:00:00:01"
    private val phone = "12:34:56:78:90:AB"

    private fun eligible(profile: String = "gm_cadillac", peer: String? = receiver.lowercase(),
                         identity: String? = "Cadillac myCadillac General Motors",
                         source: PhoneMacSource = PhoneMacSource.HISTORY, controller: String? = phone.lowercase(),
                         device: String = phone, idle: Boolean = true) =
        CadillacHandoff.eligible(profile, receiver, peer, identity,
            PhoneIdentitySnapshot.Identity(device, 1L, source = source), controller, idle)

    @Test fun requiresCurrentCadillacPeerAndIdlePhone() {
        assertTrue(eligible())
        assertFalse(eligible(profile = "bmw_id85"))
        assertFalse(eligible(profile = "generic"))
        assertFalse(eligible(peer = null))
        assertFalse(eligible(peer = "AA:BB:CC:00:00:02"))
        assertFalse(eligible(identity = "WinPlay"))
        assertFalse(eligible(identity = null))
        assertFalse(eligible(idle = false))
    }

    @Test fun onlyUseTheBluetoothTransportIdentity() {
        assertTrue(eligible(source = PhoneMacSource.HARDWARE, controller = null))
        assertTrue(eligible(source = PhoneMacSource.EXPLICIT, controller = null))
        assertFalse(eligible(controller = null))
        assertFalse(eligible(source = PhoneMacSource.GENERATED))
        assertFalse(eligible(source = PhoneMacSource.EXPLICIT, controller = receiver))
        assertFalse(eligible(device = receiver, controller = receiver))
        assertFalse(eligible(device = "02:00:00:00:00:00", controller = "02:00:00:00:00:00"))
    }
}
