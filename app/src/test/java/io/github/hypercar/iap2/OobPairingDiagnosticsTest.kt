package io.github.hypercar.iap2

import org.junit.Assert.*
import org.junit.Test

class OobPairingDiagnosticsTest {
    private val lines = mutableListOf<String>()
    private val observer = OobPairingDiagnostics("bt", lines::add)

    private fun ids(field: Int, vararg ids: Int) = Iap2Csm.param(field,
        ByteArray(ids.size * 2) { if (it % 2 == 0) (ids[it / 2] ushr 8).toByte() else ids[it / 2].toByte() })

    private val full = ids(6, 0xb3, 0x5703, 0xb1) + ids(7, 0xb4, 0xb0, 0xb2, 0x4300)
    private fun identify(body: ByteArray, order: Long = 1L) =
        observer.identify(Iap2Messages.parseIdentification(body), order)
    private val info = Iap2Csm.Frame(0xb1, Iap2Csm.u16(0, 3) + Iap2Csm.u32(1, 42))

    @Test fun distinguishesBothDirectionsFromPartialEmptyAndMissingLists() {
        identify(full)
        assertTrue(lines.single().contains("capability=full"))
        assertTrue(lines.single().contains("peerTx=0x00b1,0x00b3 peerRx=0x00b0,0x00b2,0x00b4"))
        identify(ids(6, 0xb0, 0xb2, 0xb4) + ids(7, 0xb1, 0xb3))
        assertTrue("capability=partial" in lines.last())
        identify(ids(6, 0xb3) + ids(7, 0xb0))
        assertTrue("capability=partial" in lines.last())
        identify(ids(6, 0xb1, 0xb3))
        assertTrue("peerRx=unknown" in lines.last() && "capability=partial" in lines.last())
        identify(ids(7, 0xb0, 0xb2, 0xb4))
        assertTrue("peerTx=unknown" in lines.last() && "capability=partial" in lines.last())
        identify(ids(6) + ids(7, 0x4300))
        assertTrue("capability=none" in lines.last())
        assertNull(Iap2Messages.parseIdentification(ids(6)).declaresSend(0xb1))
        identify(ids(7, 0x4300))
        assertTrue("capability=unknown" in lines.last())
    }

    @Test fun invalidReidentificationRetiresPreviousDiagnosticsUntilAValidDeclaration() {
        for (bad in listOf(full + ids(6), full + byteArrayOf(0), Iap2Csm.param(6, byteArrayOf(0)),
                full + Iap2Csm.string(1, "first") + Iap2Csm.string(1, "different"))) {
            observer.reset()
            identify(full)
            observer.observe(info, "READY", 1)
            identify(bad)
            assertTrue("capability=invalid" in lines.last())
            assertTrue(observer.observe(info, "READY", 1))
            assertTrue("capability=unknown" in lines.last())
            assertTrue("declaredTx=unknown" in lines.last())
            identify(full)
            assertTrue(observer.observe(info, "READY", 1))
            assertTrue("capability=full" in lines.last())
            observer.reset()
            observer.observe(info, "READY", 1)
            assertTrue("capability=unknown" in lines.last())
        }
    }

    @Test fun identicalCapabilitySetsDoNotSuppressTheNextRoundsFirstResult() {
        val wifi = OobPairingDiagnostics("wifi", lines::add)
        wifi.identify(Iap2Messages.parseIdentification(ids(6) + ids(7)), 1)
        for (result in 0..1) {
            identify(full)
            repeat(8) { observer.observe(Iap2Csm.Frame(0xb3, Iap2Csm.u8(0, result)), "READY", 1) }
        }
        assertEquals(1, lines.count { "transport=bt capability=full" in it })
        assertEquals(listOf("0", "1"), lines.filter { "peerResult=" in it }
            .map { it.substringAfter("peerResult=").substringBefore(' ') })
        observer.reset()
        wifi.observe(info, "READY", 1)
        assertTrue("transport=wifi" in lines.last() && "capability=none" in lines.last())
    }

    @Test fun lateSplitMessagesCannotRollBackTheLastValidOrInvalidDeclaration() {
        identify(full, 11)
        identify(ids(6, 0xb1), 35)
        identify(full, 20)
        identify(byteArrayOf(1), 30)
        observer.observe(info, "READY", 34)
        assertTrue("capability=unknown" in lines.last() && "beforeIdentification=true" in lines.last())
        observer.observe(info, "READY", 35)
        assertTrue("capability=partial" in lines.last())
        identify(byteArrayOf(1), 55)
        identify(full, 54)
        observer.observe(info, "READY", 60)
        assertTrue("declaredTx=unknown" in lines.last())
        observer.reset()
        identify(full, 1)
        observer.observe(info, "READY", 1)
        assertTrue("capability=full" in lines.last())
    }

    @Test fun unsolicitedCompletionsHaveNoAssociationAndDistinctCodesSurviveRateLimiting() {
        identify(full, 1)
        observer.observe(info, "READY", 2)
        identify(full, 10)
        observer.observe(info, "READY", 11)
        fun result(code: Int, order: Long) {
            observer.observe(Iap2Csm.Frame(0xb3, Iap2Csm.u8(0, code)), "READY", order)
        }
        observer.observe(Iap2Csm.Frame(0xb3, byteArrayOf(1)), "READY", 12)
        result(0, 9)
        repeat(10) { result(0, 13) }
        repeat(10) { result(3, 14) }
        val reports = lines.filter { "rx=0x00b3" in it }
        assertEquals(4, reports.size)
        assertTrue(reports.all { "association=unverified" in it && "capability=" !in it && "declaredTx=" !in it })
        assertTrue("malformed=true" in reports[0])
        assertTrue("beforeIdentification=true" in reports[1])
        assertTrue("peerResult=0" in reports[2])
        assertTrue("peerResult=3" in reports[3])
    }

    @Test fun accessoryAndCompletionValidateOnlyNonSecretFieldsAndRequireCompleteTlvs() {
        val component = Iap2Csm.group(17, Iap2Csm.u16(0, 3), Iap2Csm.param(3, byteArrayOf(2, 11, 22, 33, 44, 55)))
        identify(full + component)
        val info = Iap2Csm.u16(0, 3) + Iap2Csm.u32(1, 123456789)
        observer.observe(Iap2Csm.Frame(0xb1, info), "MFI_EXCHANGE", 1)
        assertTrue("componentId=3 componentKnown=true" in lines.last())
        assertFalse(lines.any { "123456789" in it || "02:0B" in it || "020b16212c37" in it })
        for (body in listOf(info + byteArrayOf(0), info + Iap2Csm.u16(0, 3),
                Iap2Csm.u16(0, 3) + Iap2Csm.u8(1, 1), info + Iap2Csm.param(2, ByteArray(256)))) {
            observer.reset()
            observer.observe(Iap2Csm.Frame(0xb1, body), "READY", 1)
            assertTrue("malformed=true" in lines.last())
        }
        observer.observe(Iap2Csm.Frame(0xb3, Iap2Csm.u16(0, 0)), "READY", 1)
        assertTrue("malformed=true" in lines.last() && "peerResult=" !in lines.last())
    }

    @Test fun onlyPairingIdsAreConsumedAndPayloadNeverReachesFrameStringOrDiagnostics() {
        val marker = "private-marker".encodeToByteArray()
        assertFalse(marker.contentToString() in Iap2Csm.Param(0, marker).toString())
        val hex = marker.joinToString("") { "%02x".format(it) }
        for (id in 0xb0..0xb4) {
            val frame = Iap2Csm.Frame(id, marker)
            assertTrue(Iap2MessageIds.sensitiveBody(id))
            assertTrue("OOBBTPairing" in Iap2MessageIds.nameOf(id))
            repeat(4) { assertTrue(observer.observe(frame, "READY", 1)) }
            val text = lines.last() + frame.toString()
            assertTrue("body=redacted" in text)
            assertFalse("private-marker" in text || hex in text.lowercase() || marker.contentToString() in text)
        }
        for (id in listOf(0xaf, 0xb5, 0xaa01, 0xaa03, 0x1d01, 0x5703, 0x4301)) {
            assertFalse(observer.observe(Iap2Csm.Frame(id, marker), "READY", 1))
        }
        assertEquals(5, lines.size)
    }
}
