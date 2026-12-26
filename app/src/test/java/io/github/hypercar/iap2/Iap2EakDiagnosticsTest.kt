package io.github.hypercar.iap2

import java.io.ByteArrayOutputStream
import java.io.Closeable
import org.junit.Assert.*
import org.junit.Test

class Iap2EakDiagnosticsTest {
    private fun packet(ctl: Int, seq: Int, ack: Int, session: Int = 0, body: ByteArray = byteArrayOf()): ByteArray {
        val size = if (body.isEmpty()) 9 else 10 + body.size
        val header = byteArrayOf(-1, 0x5a, 0, size.toByte(), ctl.toByte(), seq.toByte(), ack.toByte(), session.toByte(), 0)
        header[8] = (-header.sumOf { it.toInt() }).toByte()
        return if (body.isEmpty()) header else header + body + (-body.sumOf { it.toInt() }).toByte()
    }

    // Assert the same wire bytes and control deliveries with the observer absent and present.
    private fun exercise(
        noAck: Boolean = false,
        rfcomm: Boolean = false,
        check: (Iap2LinkEngine, () -> ByteArray) -> Unit,
    ): List<String> {
        val lines = mutableListOf<String>()
        for (observing in listOf(false, true)) {
            val link = Iap2LinkEngine(reliableTransport = noAck, rfcommWriteFeedback = rfcomm)
            val transport = if (rfcomm) RfcommTransport(Closeable {}) else null
            fun flush(): ByteArray {
                if (transport == null) return link.takeOutput()
                val wire = ByteArrayOutputStream()
                transport.writeOutput(link) { wire.write(it) }
                return wire.toByteArray()
            }
            if (observing) link.onLinkDiagnostic = { lines += it }
            val sync = Iap2LinkEngine.SynchronizationPayload(4, 4096, if (noAck) 0 else 4000,
                if (noAck) 0 else 1000, if (noAck) 0 else 4, if (noAck) 0 else 1,
                listOf(Iap2LinkEngine.SessionDescriptor(10, 0, 2)))
            link.start(0, passive = true)
            link.feed(packet(0x80, 40, 0, body = sync.encode()), 1)
            assertEquals(100, flush()[5].toInt())
            val written = transport?.let { it.confirmedSynchronizationAtRead(it.synchronizationAtRead()) } ?: 0L
            link.feed(packet(0x40, 40, 100), 2, writtenSynAck = written)
            assertEquals(Iap2LinkEngine.State.NORMAL, link.state)
            check(link, ::flush)
            assertEquals(Iap2LinkEngine.State.NORMAL, link.state)
        }
        return lines
    }

    @Test fun duplicateAheadOfGapPreservesFirstPayloadAndWifiZeroAckNeverSendsEak() {
        for (noAck in listOf(false, true)) {
            val lines = exercise(noAck) { link, flush ->
                repeat(18) { index ->
                    // Logging may back off, but every duplicate still follows the negotiated ACK policy.
                    val value: Byte = if (index == 0) 2 else 99
                    link.feed(packet(0x40, 42, 100, 10, byteArrayOf(value)), 3, eventChannel = true)
                    assertNull(link.pollEvent())
                    assertArrayEquals(if (noAck) byteArrayOf() else packet(0x60, 100, 40, body = byteArrayOf(42)), flush())
                }
                link.feed(packet(0x40, 41, 100, 10, byteArrayOf(1)), 4, eventChannel = false)
                assertArrayEquals(if (noAck) byteArrayOf() else packet(0x40, 100, 42), flush())
                for (value in byteArrayOf(1, 2)) {
                    assertArrayEquals(byteArrayOf(value), (link.pollEvent() as Iap2LinkEngine.Event.Control).bytes)
                }
                assertNull(link.pollEvent())

                val syn = packet(0x80, 90, 0, body = link.peerSynchronization!!.encode())
                link.feed(Iap2LinkEngine.MARKER + syn, 5)
                val ack = flush()[Iap2LinkEngine.MARKER.size + 5].toInt()
                link.feed(packet(0x40, 90, ack), 6)
                link.feed(packet(0x40, 92, ack, 10, byteArrayOf(3)), 7, eventChannel = true)
                assertArrayEquals(if (noAck) byteArrayOf() else packet(0x60, ack, 90, body = byteArrayOf(92)), flush())
            }
            assertTrue(lines.any { "reorder" in it && "depth=1" in it && "gap=1" in it })
            assertTrue(lines.any { "reorder_drain" in it && "depth=0" in it })
            val summary = lines.single { "summary reason=link_reset" in it }
            assertTrue("reorder_duplicate=17" in summary && "peak=1" in summary)
            assertEquals(!noAck, "eak_tx=18" in summary)
            assertTrue(lines.any { "reorder count=1 " in it && "seq=92" in it })
            val tx = lines.count { "eak_tx count=" in it }
            if (noAck) assertEquals(0, tx) else assertTrue(tx in 1 until 18)
        }
    }

    @Test fun bufferedSequencesDoNotInflateGapAndInvalidReportsNeverCountAsRetries() {
        val lines = exercise { link, flush ->
            link.feed(packet(0x40, 42, 100, 10, byteArrayOf(2)) +
                packet(0x40, 44, 100, 10, byteArrayOf(4)), 3)
            assertArrayEquals(packet(0x60, 100, 40, body = byteArrayOf(42)) +
                packet(0x60, 100, 40, body = byteArrayOf(42, 44)), flush())
            link.feed(packet(0x60, 40, 100, body = byteArrayOf(101)), 4)
            assertTrue(flush().isEmpty())
        }
        assertTrue(lines.any { "seq=44" in it && "gap=2" in it && "depth=2" in it })
        assertTrue(lines.any { "eak_ignored" in it && "reason=outside_window" in it })
        assertFalse(lines.any { "eak_retry" in it })
    }

    @Test fun duplicateOfAnEarlierSequenceDoesNotHideAnotherGapAcrossWrap() {
        val lines = mutableListOf<String>()
        val link = Iap2LinkEngine()
        link.onLinkDiagnostic = { lines += it }
        link.start(0, passive = true)
        link.feed(packet(0x80, 254, 0, body = sync()), 1)
        link.takeOutput()
        link.feed(packet(0x40, 254, 100), 2)
        for (seq in listOf(2, 0, 0)) {
            link.feed(packet(0x40, seq, 100, 10, byteArrayOf(9)), 3)
            val reported = if (seq == 2) byteArrayOf(2) else byteArrayOf(0, 2)
            assertArrayEquals(packet(0x60, 100, 254, body = reported), link.takeOutput())
        }
        // 255 and 1 are both missing even when a duplicate of 0 arrives.
        assertTrue(lines.single { it.startsWith("reorder_duplicate ") }.let { "gap=2" in it && "depth=2" in it })
    }

    private fun sync() = Iap2LinkEngine.SynchronizationPayload(4, 4096, 4000, 1000, 4, 1,
        listOf(Iap2LinkEngine.SessionDescriptor(10, 0, 2))).encode()

    private fun queueWifiRetries(link: Iap2LinkEngine, time: Long): List<Long> {
        link.feed(packet(0x80, 40, 0, body = sync()), time)
        val ack = link.takeOutput()[5].toInt() and 255
        link.feed(packet(0x40, 40, ack), time + 1, writtenSynAck = link.takeSocketWrites().single().ticket)
        repeat(4) { assertTrue(link.sendControl(byteArrayOf(it.toByte()), time + 2)) }
        link.takeOutput()
        link.takeSocketWrites().forEach { link.socketWriteFinished(it.ticket, time + 3) }
        val eak = packet(0x60, 40, ack, body = byteArrayOf((ack + 2).toByte(), (ack + 4).toByte()))
        link.feed(eak + eak, time + 4)
        assertArrayEquals(packet(0x40, ack + 1, 40, 10, byteArrayOf(0)) +
            packet(0x40, ack + 3, 40, 10, byteArrayOf(2)), link.takeOutput())
        return link.takeSocketWrites().map {
            assertTrue(it.cancellable)
            it.ticket
        }
    }

    @Test fun lateSelectiveAndCumulativeAcksCannotDecideIfRetryReachedTheSocket() {
        val lines = mutableListOf<String>()
        val withdrawals = mutableListOf<Long>()
        val link = Iap2LinkEngine(reliableTransport = true, socketWriteFeedback = true)
        link.onLinkDiagnostic = { lines += it }
        link.withdrawSocketWrite = { withdrawals += it }
        link.start(0, passive = true)
        val tickets = queueWifiRetries(link, 1)
        link.feed(packet(0x60, 40, 100, body = byteArrayOf(101, 102, 104)), 6)
        link.feed(packet(0x40, 40, 104), 7)
        assertEquals(tickets, withdrawals)
        assertFalse(lines.any { "eak_retry_written" in it || "eak_retry_not_written" in it })
        // The second write had started before the ACK. Completion order need not match queue order.
        link.socketWriteFinished(tickets[1], 8)
        link.socketWriteFinished(tickets[0], null)
        link.socketWriteFinished(tickets[1], null)
        link.socketWriteFinished(tickets[0], 9)
        assertTrue(lines.single { it.startsWith("eak_retry_written ") }.contains("seq=103"))
        assertTrue(lines.single { it.startsWith("eak_retry_not_written ") }.contains("seq=101"))
        assertTrue(link.takeOutput().isEmpty())
        assertEquals(0, link.outstandingPackets)
    }

    @Test fun duplicateCompletionBeforeAckCannotEraseOrDelayTheNextRetry() {
        for (written in listOf(true, false)) {
            val lines = mutableListOf<String>()
            val link = Iap2LinkEngine(reliableTransport = true, socketWriteFeedback = true)
            link.onLinkDiagnostic = { lines += it }
            link.start(0, passive = true)
            val tickets = queueWifiRetries(link, 1)
            link.socketWriteFinished(tickets[0], if (written) 8 else null)
            link.socketWriteFinished(tickets[1], 9)
            val due = checkNotNull(link.nextRetryDeadlineMillis())
            link.socketWriteFinished(tickets[0], if (written) null else 10)
            link.socketWriteFinished(tickets[1], 11)
            assertEquals(due, link.nextRetryDeadlineMillis())
            link.advanceTime(due)
            assertArrayEquals(packet(0x40, 101, 40, 10, byteArrayOf(0)), link.takeOutput())
            val timer = link.takeSocketWrites().single().ticket
            assertFalse(timer in tickets)
            link.socketWriteFinished(tickets[0], due + 1)
            link.socketWriteFinished(timer, due + 2)
            link.feed(packet(0x40, 40, 104), due + 3)
            assertEquals(0, link.outstandingPackets)
            assertEquals(if (written) 2 else 1, lines.count { it.startsWith("eak_retry_written ") })
            assertEquals(if (written) 0 else 1, lines.count { it.startsWith("eak_retry_not_written ") })
        }
    }

    @Test fun laterTimerRetryIsNotCountedAsAnotherEakRetry() {
        val lines = mutableListOf<String>()
        val link = Iap2LinkEngine(reliableTransport = true, socketWriteFeedback = true)
        link.onLinkDiagnostic = { lines += it }
        link.start(0, passive = true)
        val tickets = queueWifiRetries(link, 1)
        link.socketWriteFinished(tickets[0], null)
        link.socketWriteFinished(tickets[1], 9)
        val due = checkNotNull(link.nextRetryDeadlineMillis())
        link.advanceTime(due)
        assertArrayEquals(packet(0x40, 101, 40, 10, byteArrayOf(0)), link.takeOutput())
        link.socketWriteFinished(link.takeSocketWrites().single().ticket, due + 1)
        link.feedEof()
        val totals = lines.last()
        assertTrue("eak_retry_queued=2" in totals && "eak_retry_written=1" in totals)
        assertTrue("eak_retry_not_written=1" in totals && "eak_retry_unknown" !in totals)
    }

    @Test fun oldTicketsCannotSettleNewDiagnosticsAfterRestart() {
        val lines = mutableListOf<String>()
        val link = Iap2LinkEngine(reliableTransport = true, socketWriteFeedback = true)
        link.onLinkDiagnostic = { lines += it }
        link.start(0, passive = true)
        val old = queueWifiRetries(link, 1)
        link.restartAfterTransportRejection(8)
        assertTrue(lines.last().contains("eak_retry_unknown=2"))
        lines.clear()
        val current = queueWifiRetries(link, 10)
        old.forEach { link.socketWriteFinished(it, 15) }
        link.socketWriteFinished(current[0], 16)
        link.feedEof()
        assertEquals(1, lines.count { it.startsWith("eak_retry_written ") })
        assertTrue(lines.last().let { "eak_retry_written=1" in it && "eak_retry_unknown=1" in it })
    }

    @Test fun repeatedEakReportsOnlyActualRetriesAndLaterAckInSameReadCancelsTheFirstGap() {
        for (rfcomm in listOf(false, true)) {
            val lines = exercise(rfcomm = rfcomm) { link, flush ->
                repeat(4) { assertTrue(link.sendControl(byteArrayOf(it.toByte()), 3)) }
                flush()
                val eak = packet(0x60, 40, 100, body = byteArrayOf(102, 104))
                link.feed(if (rfcomm) eak + packet(0x40, 40, 102) else eak, 4)
                val first = packet(0x40, 101, 40, 10, byteArrayOf(0))
                val third = packet(0x40, 103, 40, 10, byteArrayOf(2))
                assertArrayEquals(if (rfcomm) third else first + third, flush())
                link.feed(eak, 5)
                assertTrue(flush().isEmpty())
            }
            assertTrue(lines.any { "eak_rx" in it })
            val retries = lines.filter { it.startsWith("eak_retry_queued ") }
            assertEquals(if (rfcomm) 0 else 1, retries.count { "seq=101" in it })
            assertEquals(1, retries.count { "seq=103" in it })
            assertEquals(if (rfcomm) 1 else 0, lines.count { it.startsWith("eak_retry_written ") })
        }
    }
}
