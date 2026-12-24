package io.github.hypercar.iap2

import java.io.Closeable
import org.junit.Assert.*
import org.junit.Test

class Id9U12IdentificationTest {
    private val peer = "00:11:22:33:44:55"
    private val model = Iap2Csm.string(1, "IDC23-U12-BMW-26-11")

    @Test fun onlyTheCurrentPeerAttemptAndLinkCanSelectRecordFirst() {
        val transport = RfcommTransport(Closeable {})
        transport.sessionSteps(null, RfcommStamp(7, 0), { true }) { _, _ -> }
        val original = transport.endpointSource
        val valid = Iap2Messages.parseIdentification(model)
        original.identifyId9(peer, valid)
        assertTrue(transport.confirmsId9U12(peer, 7))
        assertFalse(transport.confirmsId9U12(null, 7))
        assertFalse(transport.confirmsId9U12("other", 7))
        assertFalse(transport.confirmsId9U12(peer, 8))
        transport.restartEndpointSource()
        original.identifyId9(peer, valid)
        assertFalse(transport.confirmsId9U12(peer, 7))
        transport.endpointSource.identifyId9(peer, valid)
        assertTrue(transport.confirmsId9U12(peer, 7))
        transport.revokeEndpointPublication()
        assertFalse(transport.confirmsId9U12(peer, 7))
    }

    @Test fun reidentificationNeverUsesNameOrAmbiguousModel() {
        val link = Iap2EndpointGeneration()
        for (body in listOf(model + model, model + byteArrayOf(1), Iap2Csm.string(0, Iap2Messages.ID9_U12_MODEL),
            Iap2Csm.string(1, "IDC23-U12-BMW-26-10"), Iap2Csm.string(1, "IDC23-U12-BMW-26-11A"))) {
            link.identifyId9(peer, Iap2Messages.parseIdentification(model))
            assertTrue(link.confirmsId9U12(peer))
            link.identifyId9(peer, Iap2Messages.parseIdentification(body))
            assertFalse(link.confirmsId9U12(peer))
        }
    }
}
