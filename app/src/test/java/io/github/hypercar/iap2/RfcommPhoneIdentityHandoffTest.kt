package io.github.hypercar.iap2

import io.github.hypercar.net.PhoneIdentitySnapshot
import io.github.hypercar.settings.SavedPhoneMac
import java.io.Closeable
import org.junit.Assert.*
import org.junit.Test

class RfcommPhoneIdentityHandoffTest {
    private val connections = RfcommConnections<Closeable>()
    private val snapshot = PhoneIdentitySnapshot()
    private val peer = "20:11:22:33:44:55"
    private val original = "02:11:22:33:44:55"
    private val edited = "02:AA:BB:CC:DD:EE"
    private var selected = SavedPhoneMac.Selection(original, 0)
    private fun pin(receiver: String) =
        snapshot.pinWithoutLookup(receiver, { selected }, { error("explicit setting available") }) { null }

    @Test fun successorKeepsItsReportedIdentityAcrossOldWifiLossButRetiresItOnItsOwnLoss() {
        val old = connections.register(Closeable {})
        val successor = connections.register(Closeable {})
        val loss = connections.captureWifiClose(old.registration)
        connections.admit(successor)
        pin("30:11:22:33:44:55")
        val reported = connections.phoneIdentityFor(successor, peer, { true }) { pin(peer) }
        successor.finish()
        connections.forget(successor)
        selected = SavedPhoneMac.Selection(edited, 1)
        connections.invalidatePhoneIdentity(loss, snapshot)
        assertSame(reported, pin(peer))
        assertEquals(edited, pin("30:11:22:33:44:55").address)
        connections.invalidatePhoneIdentity(connections.captureWifiClose(successor.registration), snapshot)
        assertEquals(edited, pin(peer).address)
    }

    @Test fun newSocketResolvingAcrossTeardownUsesTheNewRoundBeforeItReportsAnIdentity() {
        val loss = connections.captureClose()
        val successor = connections.register(Closeable {})
        connections.admit(successor)
        var initial = true
        val reported = connections.phoneIdentityFor(successor, peer, { false }) {
            pin(peer).also {
                if (initial) {
                    initial = false
                    selected = SavedPhoneMac.Selection(edited, 1)
                    connections.invalidatePhoneIdentity(loss, snapshot)
                }
            }
        }
        assertEquals(edited, reported.address)
        assertSame(pin(peer), reported)
    }

    @Test fun capturedLiveSocketCannotKeepItsIdentityForTheNextAttempt() {
        val owner = connections.register(Closeable {})
        connections.admit(owner)
        connections.phoneIdentityFor(owner, peer, { true }) { pin(peer) }
        selected = SavedPhoneMac.Selection(edited, 1)
        connections.invalidatePhoneIdentity(connections.captureWifiClose(owner.registration), snapshot)
        assertEquals(edited, pin(peer).address)
    }

    @Test fun eofWithoutAnAcceptedEndpointCannotCarryItsIdentityIntoWifiOnlyReconnect() {
        val old = connections.register(Closeable {})
        val successor = connections.register(Closeable {})
        connections.admit(successor)
        connections.phoneIdentityFor(successor, peer, { false }) { pin(peer) }
        successor.finish()
        connections.forget(successor)
        selected = SavedPhoneMac.Selection(edited, 1)
        connections.invalidatePhoneIdentity(connections.captureWifiClose(old.registration), snapshot)
        assertEquals(edited, pin(peer).address)
    }
}
