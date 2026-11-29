package io.github.hypercar.iap2

import org.junit.Assert.*
import org.junit.Test

class Iap2SynchronizationTest {
    private fun frame(control: Int, sequence: Int, acknowledgement: Int, payload: ByteArray = byteArrayOf()): ByteArray {
        val length = 9 + if (payload.isEmpty()) 0 else payload.size + 1
        val header = byteArrayOf(0xff.toByte(), 0x5a, (length shr 8).toByte(), length.toByte(),
            control.toByte(), sequence.toByte(), acknowledgement.toByte(), 0, 0)
        header[8] = checksum(header)
        return if (payload.isEmpty()) header else header + payload + checksum(payload)
    }

    private fun checksum(bytes: ByteArray): Byte = (-bytes.sumOf { it.toInt() and 255 }).toByte()

    private fun offer(vararg sessions: Iap2LinkEngine.SessionDescriptor) =
        Iap2LinkEngine.SynchronizationPayload(4, 512, 4000, 1000, 4, 1, sessions.toList())

    private fun sequence(frame: ByteArray): Int = frame[5].toInt() and 255

    @Test fun onlyTheSameOfferReplaysAndChangedTableNeedsItsOwnWrittenEcho() {
        val engine = Iap2LinkEngine(reliableTransport = true, socketWriteFeedback = true)
        engine.start(0, passive = true)
        val firstOffer = offer(Iap2LinkEngine.SessionDescriptor(1, 0, 2))
        val firstSyn = frame(0x80, 40, 0, firstOffer.encode())
        engine.feed(firstSyn, 1)
        val firstEcho = engine.takeOutput()
        val firstTicket = engine.takeSocketWrites().single().ticket
        engine.feed(firstSyn, 2)
        assertArrayEquals(firstEcho, engine.takeOutput())
        assertEquals(firstTicket, engine.takeSocketWrites().single().ticket)

        val newOffer = offer(Iap2LinkEngine.SessionDescriptor(10, 0, 1), Iap2LinkEngine.SessionDescriptor(2, 1, 2))
        engine.feed(frame(0x80, 40, 0, newOffer.encode()), 3)
        val newEcho = engine.takeOutput()
        val newTicket = engine.takeSocketWrites().single().ticket
        assertNotEquals(sequence(firstEcho), sequence(newEcho))
        assertNotEquals(firstTicket, newTicket)
        assertEquals(newOffer.sessions, Iap2LinkEngine.SynchronizationPayload.decode(newEcho.copyOfRange(9, newEcho.lastIndex))?.sessions)

        engine.feed(frame(0x40, 40, sequence(firstEcho)), 4, firstTicket)
        engine.feed(frame(0x40, 40, sequence(newEcho)), 5, firstTicket)
        engine.feed(frame(0x40, 40, sequence(firstEcho)), 6, newTicket)
        val splitAck = frame(0x40, 40, sequence(newEcho))
        engine.feed(splitAck.copyOfRange(0, 4), 7, firstTicket)
        engine.feed(splitAck.copyOfRange(4, splitAck.size), 8, newTicket)
        assertEquals(Iap2LinkEngine.State.NEGOTIATING, engine.state)
        engine.feed(frame(0x40, 40, sequence(newEcho)), 9, newTicket)
        assertEquals(Iap2LinkEngine.State.NORMAL, engine.state)
        assertEquals(1, engine.controlSessionVersion)
        assertEquals(2, engine.fileTransferSession)
        assertTrue(engine.sendControl(Iap2Csm.encode(0x1d00), 10))
        assertEquals(10, engine.takeOutput()[7].toInt() and 255)
    }

    @Test fun incompleteAndConflictingSessionTablesAreIgnoredWithoutReplacingValidOffer() {
        val engine = Iap2LinkEngine(reliableTransport = true, socketWriteFeedback = true)
        engine.start(0, passive = true)
        val control = Iap2LinkEngine.SessionDescriptor(1, 0, 2)
        val valid = offer(control).encode()
        val invalidOffers = listOf(
            valid + byteArrayOf(3),
            offer(control, Iap2LinkEngine.SessionDescriptor(1, 1, 2)).encode(),
            offer(control, Iap2LinkEngine.SessionDescriptor(3, 0, 1)).encode(),
        )
        for (invalid in invalidOffers) {
            assertNull(Iap2LinkEngine.SynchronizationPayload.decode(invalid))
            engine.feed(frame(0x80, 39, 0, invalid), 1)
            assertTrue(engine.takeOutput().isEmpty())
        }
        engine.feed(frame(0x80, 40, 0, valid), 2)
        val echo = engine.takeOutput()
        val ticket = engine.takeSocketWrites().single().ticket
        engine.feed(frame(0xc0, 40, sequence(echo), invalidOffers.first()), 3, ticket)
        assertEquals(Iap2LinkEngine.State.NEGOTIATING, engine.state)
        assertTrue(engine.takeOutput().isEmpty())
        engine.feed(frame(0x40, 40, sequence(echo)), 4, ticket)
        assertEquals(Iap2LinkEngine.State.NORMAL, engine.state)
    }

    @Test fun rfcommAlsoRequiresTheWriteToFinishBeforeTheFirstAck() {
        val engine = Iap2LinkEngine(rfcommSynchronizationWriteFeedback = true)
        val transport = RfcommTransport(java.io.Closeable {})
        engine.start(0, passive = true)
        val proposal = offer(Iap2LinkEngine.SessionDescriptor(10, 0, 2)).encode()
        engine.feed(frame(0x80, 40, 0, proposal), 1)
        val ticket = engine.pendingSynchronizationWrite()
        assertNotEquals(0L, ticket)
        var echo: ByteArray? = null
        transport.writeOutput(engine) { echo = it }
        val ack = frame(0x40, 40, sequence(checkNotNull(echo)))
        engine.feed(ack, 2)
        assertEquals(Iap2LinkEngine.State.NEGOTIATING, engine.state)
        engine.feed(ack, 3, ticket)
        assertEquals(Iap2LinkEngine.State.NORMAL, engine.state)
    }
}
