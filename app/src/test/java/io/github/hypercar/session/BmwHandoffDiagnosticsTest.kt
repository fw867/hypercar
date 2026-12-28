package io.github.hypercar.session

import io.github.hypercar.core.PipelineDiagnostics
import io.github.hypercar.settings.PhoneMacSource
import org.junit.Assert.*
import org.junit.Test

class BmwHandoffDiagnosticsTest {
    private val waiting = PipelineDiagnostics(generation = 1, active = true, controlReady = true,
        recordAccepted = true, screenOwned = true, writtenFrames = 271, wifiIap2 = "WAIT_PEER_LONG")

    private fun evidence(discovery: Boolean = true, invited: Boolean = false,
        source: PhoneMacSource? = PhoneMacSource.GENERATED, matched: Boolean = false) =
        BmwHandoffDiagnostics(discovery, invited, source, matched, stationKnown = false)

    @Test fun videoAndScreenChangesAreNotWifiAuthenticationOrAReclaimTrigger() {
        val trace = evidence()
        assertEquals(waiting.copy(checkBmwBluetoothAddress = true), trace.annotate(waiting))
        val taken = waiting.copy(screenOwned = false, videoStream = "WAIT_OWNERSHIP", writtenFrames = 322)
        assertEquals(taken.copy(checkBmwBluetoothAddress = true), trace.annotate(taken))
        assertTrue(trace.summary(trace.annotate(taken)).contains("screen_phone=false tcp_frames=322"))
    }

    @Test fun noHintForInvitedCachedOrVerifiedConnectionsOrAfterWifiRecovery() {
        for (other in listOf(evidence(discovery = false), evidence(invited = true), evidence(matched = true),
                evidence(source = PhoneMacSource.HARDWARE), evidence(source = PhoneMacSource.EXPLICIT),
                evidence(source = null))) assertSame(waiting, other.annotate(waiting))
        val trace = evidence()
        for (p in listOf(waiting.copy(active = false), waiting.copy(recordAccepted = false),
                waiting.copy(controlReady = false), waiting.copy(wifiIap2 = "WAIT_PEER"),
                waiting.copy(wifiIap2 = "CHALLENGE"), waiting.copy(wifiIap2 = "READY_TRANSPORT"))) {
            assertSame(p, trace.annotate(p))
        }
    }
}
