package io.github.hypercar.iap2

import org.junit.Assert.*
import org.junit.Test

class Iap2SynchronizationTest {
    private fun frame(control: Int, sequence: Int, acknowledgement: Int,
                      payload: ByteArray = byteArrayOf(), session: Int = 0): ByteArray {
        val length = 9 + if (payload.isEmpty()) 0 else payload.size + 1
        val header = byteArrayOf(0xff.toByte(), 0x5a, (length shr 8).toByte(), length.toByte(),
            control.toByte(), sequence.toByte(), acknowledgement.toByte(), session.toByte(), 0)
        header[8] = checksum(header)
        return if (payload.isEmpty()) header else header + payload + checksum(payload)
    }

    private fun checksum(bytes: ByteArray): Byte = (-bytes.sumOf { it.toInt() and 255 }).toByte()

    private fun offer(vararg sessions: Iap2LinkEngine.SessionDescriptor) =
        Iap2LinkEngine.SynchronizationPayload(4, 512, 4000, 1000, 4, 1, sessions.toList())

    private fun sequence(frame: ByteArray): Int = frame[5].toInt() and 255

    @Test fun rfcommControlRetainsFirstByteOrderAcrossEveryReadSplitAndSequenceGap() {
        val declaration = Iap2Csm.encode(0x1d01, Iap2Csm.u16(6, 0xb1))
        val proposal = offer(Iap2LinkEngine.SessionDescriptor(1, 0, 2))
        for (split in 1 until frame(0x40, 42, 0, declaration, 1).size) {
            val engine = Iap2LinkEngine()
            val ack = sequence(establishPassiveLink(engine, proposal))
            val older = frame(0x40, 42, ack, declaration, 1)
            val newer = frame(0x40, 41, ack, Iap2Csm.encode(0x1d01, Iap2Csm.u16(6, 0x5703)), 1)
            val start = engine.ingressOrder
            engine.feed(older.copyOf(split), 5)
            val boundary = engine.ingressOrder
            engine.feed(older.copyOfRange(split, older.size), 5)
            assertNull(engine.pollEvent())
            engine.feed(newer, 5)
            val first = engine.pollEvent() as Iap2LinkEngine.Event.Control
            val second = engine.pollEvent() as Iap2LinkEngine.Event.Control
            assertEquals(start + older.size + 1, first.ingressOrder)
            assertEquals(start + 1, second.ingressOrder)
            assertTrue(first.ingressOrder > boundary && second.ingressOrder <= boundary)
            assertArrayEquals(declaration, second.bytes)
        }
    }

    @Test fun aa01PreservesEveryBlockAcrossReadBoundaries() {
        val valid = mfi3SignedDataFixture()
        val repeated = valid.copyOf().apply { copyInto(this, 256, 384, 512) }
        for (cert in listOf(valid, repeated)) {
            val csm = Iap2Csm.encode(0xaa01, Iap2Csm.param(0, cert))
            assertEquals(617, csm.size)
            for (chunkSize in listOf(1, 127, 128, 129, 256, 627)) {
                val engine = Iap2LinkEngine()
                val proposal = offer(Iap2LinkEngine.SessionDescriptor(1, 0, 2)).copy(maxLength = 2048)
                val ack = sequence(establishPassiveLink(engine, proposal))
                val packet = frame(0x40, 41, ack, csm, 1)
                for (i in packet.indices step chunkSize) {
                    val read = packet.copyOfRange(i, minOf(i + chunkSize, packet.size))
                    engine.feed(read, 10)
                    read.fill(0)
                }
                val control = (engine.pollEvent() as Iap2LinkEngine.Event.Control).bytes
                assertArrayEquals(csm, control)
                val parser = Iap2Csm.Parser()
                val reply = (parser.offer(control.copyOfRange(0, 266)) +
                    parser.offer(control.copyOfRange(266, control.size))).single()
                assertEquals(0xaa01, reply.messageId)
                assertArrayEquals(cert, Iap2Csm.nonEmptyParameter(reply.body, 0)!!.value)
            }
        }
    }

    @Test fun lincolnBootstrapRepliesCarryTheAckAndKeepTheSameSyn() {
        val engine = Iap2LinkEngine(lincolnBootstrapAckDelay = true)
        val proposal = offer(Iap2LinkEngine.SessionDescriptor(1, 0, 2))
        val echo = establishPassiveLink(engine, proposal)
        assertArrayEquals(establishPassiveLink(Iap2LinkEngine(), proposal), echo)
        var sent = sequence(echo)
        val exchanges = listOf(0x1d01 to 0x1d02, 0xaa06 to 0xaa00, 0xaa01 to 0xaa02, 0xaa03 to 0xaa05)
        for ((index, exchange) in exchanges.withIndex()) {
            val (incoming, outgoing) = exchange
            val receive = 41 + index
            val at = 10L + 150 * index
            val payload = Iap2Csm.encode(incoming)
            engine.feed(frame(0x40, receive, sent, payload, 1), at)
            assertArrayEquals(payload, (engine.pollEvent() as Iap2LinkEngine.Event.Control).bytes)
            assertTrue("0x${incoming.toString(16)} should be confirmed in the reply", engine.takeOutput().isEmpty())
            val response = Iap2Csm.encode(outgoing)
            assertTrue(engine.sendMfiControl(response, at + 37, awaitAck = true, result = outgoing == 0xaa05))
            sent++
            assertArrayEquals(frame(0x40, sent, receive, response, 1), engine.takeOutput())
            engine.advanceTime(at + 100)
            assertTrue(engine.takeOutput().isEmpty())
        }
        engine.feed(frame(0x40, 45, sent, Iap2Csm.encode(0x1d01), 1), 700)
        assertArrayEquals(frame(0x40, sent, 45), engine.takeOutput())
    }

    @Test fun lincolnBootstrapAckUsesTheEarlierDeadlineAndRearmsOnlyForANewLink() {
        val engine = Iap2LinkEngine(lincolnBootstrapAckDelay = true)
        val proposal = offer(Iap2LinkEngine.SessionDescriptor(1, 0, 2)).copy(acknowledgementTimeoutMillis = 50)
        val sent = sequence(establishPassiveLink(engine, proposal))
        val certificate = Iap2Csm.encode(0xaa01)
        engine.feed(frame(0x40, 41, sent, certificate, 1), 10)
        assertTrue(engine.takeOutput().isEmpty())
        assertEquals(60L, engine.nextDeadlineMillis())
        engine.advanceTime(59)
        assertTrue(engine.takeOutput().isEmpty())
        engine.advanceTime(60)
        assertArrayEquals(frame(0x40, sent, 41), engine.takeOutput())

        engine.feed(frame(0x40, 42, sent, certificate, 1), 65)
        assertTrue(engine.takeOutput().isEmpty())
        engine.feed(frame(0x80, 70, 0, proposal.encode()), 80)
        val next = sequence(engine.takeOutput())
        engine.feed(frame(0x40, 70, next), 81)
        engine.advanceTime(115)
        assertTrue(engine.takeOutput().isEmpty())
        engine.feed(frame(0x40, 71, next, certificate, 1), 120)
        assertTrue(engine.takeOutput().isEmpty())
        assertEquals(170L, engine.nextDeadlineMillis())
        engine.advanceTime(170)
        assertArrayEquals(frame(0x40, next, 71), engine.takeOutput())
    }

    @Test fun lincolnBootstrapKeepsImmediateDuplicateGapAndOtherProfileAcks() {
        val proposal = offer(Iap2LinkEngine.SessionDescriptor(1, 0, 2))
        val certificate = Iap2Csm.encode(0xaa01)
        val normal = Iap2LinkEngine()
        val normalSeq = sequence(establishPassiveLink(normal, proposal))
        normal.feed(frame(0x40, 41, normalSeq, certificate, 1), 10)
        assertArrayEquals(frame(0x40, normalSeq, 41), normal.takeOutput())

        val engine = Iap2LinkEngine(lincolnBootstrapAckDelay = true)
        val seq = sequence(establishPassiveLink(engine, proposal))
        engine.feed(frame(0x40, 41, seq, certificate, 1), 10)
        assertTrue(engine.takeOutput().isEmpty())
        engine.feed(frame(0x40, 41, seq, certificate, 1), 11)
        assertArrayEquals(frame(0x40, seq, 41), engine.takeOutput())
        engine.feed(frame(0x40, 43, seq, certificate, 1), 12)
        assertArrayEquals(frame(0x60, seq, 41, byteArrayOf(43)), engine.takeOutput())
        engine.feed(frame(0x40, 42, seq, certificate, 1), 13)
        assertArrayEquals(frame(0x40, seq, 43), engine.takeOutput())
    }

    @Test fun onlyTheSameOfferReplaysAndChangedTableNeedsItsOwnWrittenEcho() {
        val engine = Iap2LinkEngine(reliableTransport = true, socketWriteFeedback = true)
        engine.start(0, passive = true)
        val firstOffer = offer(
            Iap2LinkEngine.SessionDescriptor(1, 0, 2),
            Iap2LinkEngine.SessionDescriptor(3, 2, 1),
        )
        val firstSyn = frame(0x80, 40, 0, firstOffer.encode())
        engine.feed(firstSyn, 1)
        val firstEcho = engine.takeOutput()
        assertEquals(firstOffer.sessions,
            Iap2LinkEngine.SynchronizationPayload.decode(firstEcho.copyOfRange(9, firstEcho.lastIndex))?.sessions)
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

    @Test fun extendedAndFlaggedSynDiagnosticsDoNotChangeTheEchoOrRestartAnEstablishedLink() {
        val control = Iap2LinkEngine.SessionDescriptor(10, 0, 2)
        val proposal = offer(control, Iap2LinkEngine.SessionDescriptor(12, 0x81, 2))
        val header = proposal.encode().copyOf(10)
        val extended = header.copyOf().apply { this[0] = 2 } +
            byteArrayOf(6, 33, 44, 55, 66, 77, 88, 1, 10, 0, 2)
        for (wifi in listOf(false, true)) {
            fun run(sink: ((String) -> Unit)?): ByteArray {
                val engine = Iap2LinkEngine(reliableTransport = wifi, id9Wifi = wifi)
                engine.onLinkDiagnostic = sink
                engine.start(0, passive = true)
                engine.feed(frame(0x80, 39, 0, extended.copyOf(10)), 1)
                engine.feed(frame(0x80, 39, 0, header + byteArrayOf(10, -128, 2)), 1)
                assertTrue(engine.takeOutput().isEmpty())
                assertNull(engine.peerSynchronization)
                val echo = establishPassiveLink(engine, proposal)
                val accepted = engine.peerSynchronization
                assertEquals(if (wifi) listOf(0) else listOf(0, 0x81), accepted!!.sessions.map { it.kind })
                engine.takeOutput()
                val candidate = frame(0x80, 41, 0, extended)
                engine.feed(candidate.copyOf(14), 3)
                engine.feed(candidate.copyOfRange(14, candidate.size), 4)
                assertSame(accepted, engine.peerSynchronization)
                assertEquals(Iap2LinkEngine.State.NORMAL, engine.state)
                assertTrue(engine.takeOutput().isEmpty())
                return echo
            }
            val logs = mutableListOf<String>()
            val baseline = run(null)
            assertArrayEquals(baseline, run { logs += it })
            assertArrayEquals(baseline, run { error("diagnostic sink unavailable") })
            assertTrue(logs.any { "structure=missing_ext_count" in it })
            assertTrue(logs.any { "reason=no_plain_control" in it && "unrel=1" in it })
            assertTrue(logs.any { "syn_flags" in it && "rawKind=129" in it && "unrel=1" in it })
            assertTrue(logs.any { "reason=unsupported_link_version" in it && "extCount=6" in it && "structure=ok" in it })
        }
    }

    @Test fun truncatedExtensionsAndMaskedKindsCannotConfirmThePendingWifiEcho() {
        val proposal = offer(Iap2LinkEngine.SessionDescriptor(175, 0, 2),
            Iap2LinkEngine.SessionDescriptor(191, 1, 2), Iap2LinkEngine.SessionDescriptor(234, 2, 1))
        fun handshake(sink: ((String) -> Unit)?): ByteArray {
            val engine = Iap2LinkEngine(reliableTransport = true, socketWriteFeedback = true,
                acceptWifiSynAckConfirmation = true, id9Wifi = true)
            engine.onLinkDiagnostic = sink
            engine.start(0, passive = true)
            engine.feed(frame(0x80, 40, 0, proposal.encode()), 1)
            val echo = engine.takeOutput()
            val ticket = engine.takeSocketWrites().single().ticket
            val reply = echo.copyOfRange(9, echo.lastIndex)
            assertEquals(proposal.sessions, Iap2LinkEngine.SynchronizationPayload.decode(reply)?.sessions)
            val extended = reply.copyOf(10).apply { this[0] = 2 } +
                byteArrayOf(6, -1, 0x55, 2, 0, -1, 0x5a, 3) + reply.copyOfRange(10, reply.size)
            fun reject(candidate: ByteArray) {
                engine.feed(frame(0xc0, 41, sequence(echo), candidate), 2, ticket)
                assertEquals(Iap2LinkEngine.State.NEGOTIATING, engine.state)
                assertTrue(engine.takeOutput().isEmpty())
                assertTrue(engine.takeSocketWrites().isEmpty())
            }
            // Valid outer checksums, correct sequence, ACK and ticket. Only the table differs.
            reject(extended.copyOf(11))
            reject(extended.copyOf(extended.lastIndex))
            for (n in 10..extended.size) reject(extended.copyOf(n))
            for (kind in 11 until reply.size step 3) {
                reject(reply.copyOf().apply { this[kind] = (this[kind].toInt() or 0x80).toByte() })
            }
            engine.feed(frame(0xc0, 41, sequence(echo), reply), 3, ticket)
            assertEquals(Iap2LinkEngine.State.NORMAL, engine.state)
            val ack = engine.takeOutput()
            assertArrayEquals(frame(0x40, sequence(echo), 41), ack)
            return echo + ack
        }
        val logs = mutableListOf<String>()
        assertArrayEquals(handshake(null), handshake { logs += it })
        assertTrue(logs.any { "structure=short_extensions" in it })
        assertTrue(logs.any { "structure=short_table" in it })
        assertTrue(logs.any { "syn_flags" in it && "rawKind=129" in it })
    }

    @Test fun incompleteAndConflictingSessionTablesAreIgnoredWithoutReplacingValidOffer() {
        val engine = Iap2LinkEngine(reliableTransport = true, socketWriteFeedback = true)
        engine.start(0, passive = true)
        val control = Iap2LinkEngine.SessionDescriptor(1, 0, 2)
        val valid = offer(control).encode()
        val invalidOffers = listOf(
            valid + byteArrayOf(3),
            offer(Iap2LinkEngine.SessionDescriptor(2, 2, 1)).encode(),
            offer(Iap2LinkEngine.SessionDescriptor(0, 0, 2)).encode(),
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

    @Test fun reservedOptionalSessionIsOmittedFromTheEcho() {
        val control = Iap2LinkEngine.SessionDescriptor(10, 0, 2)
        val engine = Iap2LinkEngine()
        engine.start(0, passive = true)
        val proposal = offer(control, Iap2LinkEngine.SessionDescriptor(0, 1, 2))
        engine.feed(frame(0x80, 40, 0, proposal.encode()), 1)
        val echo = engine.takeOutput()
        assertEquals(listOf(control),
            Iap2LinkEngine.SynchronizationPayload.decode(echo.copyOfRange(9, echo.lastIndex))?.sessions)
    }

    @Test fun wifiEchoKeepsTheEaCompatibilityDescriptorAndFiltersOtherUnsupportedSessions() {
        val control = Iap2LinkEngine.SessionDescriptor(10, 0, 2)
        val file = Iap2LinkEngine.SessionDescriptor(5, 1, 2)
        val ea = Iap2LinkEngine.SessionDescriptor(3, 2, 1)
        val proposal = offer(
            control,
            Iap2LinkEngine.SessionDescriptor(2, 1, 1),
            ea,
            Iap2LinkEngine.SessionDescriptor(4, 7, 1),
            file,
            Iap2LinkEngine.SessionDescriptor(6, 1, 2),
            Iap2LinkEngine.SessionDescriptor(7, 1, 3),
        )
        val wifi = Iap2LinkEngine(reliableTransport = true, declaredWindow = 32)
        val echo = establishPassiveLink(wifi, proposal)
        val reply = Iap2LinkEngine.SynchronizationPayload.decode(echo.copyOfRange(9, echo.lastIndex))!!
        assertEquals(listOf(control, ea, file), reply.sessions)
        assertEquals(proposal.maxOutgoing, wifi.peerReceiveWindow)
        assertEquals(32, reply.maxOutgoing)
        assertEquals(proposal.maxLength, reply.maxLength)
        assertEquals(file.id, wifi.fileTransferSession)

        val classicEcho = establishPassiveLink(Iap2LinkEngine(), proposal)
        val classicReply = Iap2LinkEngine.SynchronizationPayload.decode(
            classicEcho.copyOfRange(9, classicEcho.lastIndex),
        )!!
        assertEquals(proposal.sessions, classicReply.sessions)
    }

    @Test fun wifiNegotiatesArtworkOnlyWhenItsDescriptorFitsInTheSyncReply() {
        val control = Iap2LinkEngine.SessionDescriptor(1, 0, 2)
        for (version in 1..2) for (limit in 24..26) {
            val file = Iap2LinkEngine.SessionDescriptor(37, 1, version)
            val peer = offer(control, file).copy(maxLength = limit)
            val engine = Iap2LinkEngine(reliableTransport = true)
            val echo = establishPassiveLink(engine, peer)
            assertTrue("limit=$limit actual=${echo.size}", echo.size <= limit)
            val reply = Iap2LinkEngine.SynchronizationPayload.decode(echo.copyOfRange(9, echo.lastIndex))!!
            assertEquals(if (limit == 26) peer.sessions else listOf(control), reply.sessions)
            assertEquals(if (limit == 26) version else null, engine.fileTransferVersion)
            assertEquals(limit == 26, engine.sendFileTransfer(byteArrayOf(0x80.toByte(), 2), 3))
        }
    }

    @Test fun wifiEchoOnlyAddsEaWhenTheFullFrameFitsThePeerLimit() {
        val control = Iap2LinkEngine.SessionDescriptor(1, 0, 2)
        val file = Iap2LinkEngine.SessionDescriptor(2, 1, 2)
        val ea = Iap2LinkEngine.SessionDescriptor(3, 2, 1)
        for (limit in 26..29) {
            val peer = offer(control, file, ea).copy(maxLength = limit)
            val engine = Iap2LinkEngine(reliableTransport = true)
            val echo = establishPassiveLink(engine, peer)
            assertTrue("limit=$limit actual=${echo.size}", echo.size <= limit)
            assertEquals(if (limit == 29) peer.sessions else listOf(control, file),
                Iap2LinkEngine.SynchronizationPayload.decode(echo.copyOfRange(9, echo.lastIndex))?.sessions)
            assertEquals(file.id, engine.fileTransferSession)
        }
    }

    @Test fun wifiKeepsKnownControlVersionsAndOffersV2ForAnUnknownVersion() {
        for ((offered, accepted) in listOf(0 to 0, 1 to 1, 2 to 2, 3 to 3, 7 to 2)) {
            val wifi = Iap2LinkEngine(reliableTransport = true)
            val control = Iap2LinkEngine.SessionDescriptor(7, 0, offered)
            val echo = establishPassiveLink(wifi, offer(control))
            val reply = Iap2LinkEngine.SynchronizationPayload.decode(echo.copyOfRange(9, echo.lastIndex))!!
            assertEquals(listOf(control.copy(version = accepted)), reply.sessions)
            assertEquals(accepted, wifi.controlSessionVersion)
            assertNull(wifi.fileTransferSession)
        }
    }

    @Test fun activeWifiSynAdvertisesImplementedSessions() {
        val wifi = Iap2LinkEngine(reliableTransport = true)
        wifi.start(0)
        val output = wifi.takeOutput()
        val offset = Iap2LinkEngine.MARKER.size + Iap2LinkEngine.HEADER_BYTES
        val proposal = Iap2LinkEngine.SynchronizationPayload.decode(output.copyOfRange(offset, output.lastIndex))!!
        assertEquals(listOf(
            Iap2LinkEngine.SessionDescriptor(Iap2LinkEngine.SESSION_CONTROL, 0, 2),
            Iap2LinkEngine.SessionDescriptor(Iap2LinkEngine.SESSION_FILE_TRANSFER, 1, 2),
        ), proposal.sessions)
    }

    @Test fun wifiWithNoRetriesBoundsOnlyTheBlockedSendAndRecognizesAdvancingAcks() {
        val wifi = Iap2LinkEngine(reliableTransport = true)
        val proposal = offer(Iap2LinkEngine.SessionDescriptor(10, 0, 2)).copy(
            maxOutgoing = 1, maxRetransmissions = 0, retransmissionTimeoutMillis = 0,
        )
        establishPassiveLink(wifi, proposal)
        val message = Iap2Csm.encode(0x1d00)
        assertTrue(wifi.sendControl(message, 10))
        val firstSequence = sequence(wifi.takeOutput())
        assertNull(wifi.nextRetryDeadlineMillis())
        wifi.advanceTime(6_000)
        assertFalse(wifi.isDead)

        assertTrue(wifi.sendControl(message, 6_001))
        assertTrue(wifi.takeOutput().isEmpty())
        assertEquals(11_001L, wifi.nextRetryDeadlineMillis())
        wifi.feed(frame(0x40, 40, firstSequence + 1), 6_002)
        wifi.feed(frame(0x40, 40, firstSequence - 1), 6_003)
        assertEquals(11_001L, wifi.nextRetryDeadlineMillis())
        assertEquals(1, wifi.queuedControlPackets)
        wifi.feed(frame(0x40, 40, firstSequence), 10_999)
        assertEquals(firstSequence + 1, sequence(wifi.takeOutput()))
        assertNull(wifi.nextRetryDeadlineMillis())
        assertEquals(0, wifi.queuedControlPackets)
        wifi.advanceTime(11_001)
        assertFalse(wifi.isDead)

        assertTrue(wifi.sendControl(message, 11_002))
        wifi.feed(frame(0x40, 40, firstSequence), 16_001)
        assertEquals(16_002L, wifi.nextRetryDeadlineMillis())
        wifi.advanceTime(16_002)
        assertEquals("send window stalled without a cumulative acknowledgement",
            (wifi.pollEvent() as Iap2LinkEngine.Event.Dead).reason)
    }

    @Test fun wifiWithAllZeroRetryAndAckFieldsDoesNotWaitForSendWindowAcks() {
        val wifi = Iap2LinkEngine(reliableTransport = true)
        val proposal = offer(Iap2LinkEngine.SessionDescriptor(10, 0, 2)).copy(
            maxOutgoing = 1, maxRetransmissions = 0, retransmissionTimeoutMillis = 0,
            acknowledgementTimeoutMillis = 0, maxAcknowledgements = 0,
        )
        establishPassiveLink(wifi, proposal)
        repeat(3) { assertTrue(wifi.sendControl(Iap2Csm.encode(0x1d00), 10L + it)) }
        assertEquals(0, wifi.queuedControlPackets)
        assertNull(wifi.nextRetryDeadlineMillis())
        wifi.advanceTime(25_000)
        assertFalse(wifi.isDead)
    }

    private fun establishPassiveLink(engine: Iap2LinkEngine, proposal: Iap2LinkEngine.SynchronizationPayload): ByteArray {
        engine.start(0, passive = true)
        engine.feed(frame(0x80, 40, 0, proposal.encode()), 1)
        val echo = engine.takeOutput()
        engine.feed(frame(0x40, 40, sequence(echo)), 2)
        assertEquals(Iap2LinkEngine.State.NORMAL, engine.state)
        return echo
    }

    @Test fun syncRejectsOutOfRangePacketLengthAndWindowButKeepsZeroAckTiming() {
        val valid = offer(Iap2LinkEngine.SessionDescriptor(10, 0, 2))
        for (invalid in listOf(valid.copy(maxLength = 23), valid.copy(maxOutgoing = 0),
            valid.copy(maxOutgoing = 128))) {
            val engine = Iap2LinkEngine()
            engine.start(0, passive = true)
            engine.feed(frame(0x80, 40, 0, invalid.encode()), 1)
            assertNull(engine.peerSynchronization)
            assertTrue(engine.takeOutput().isEmpty())
        }
        val minimum = valid.copy(maxLength = 24, maxOutgoing = 1, maxRetransmissions = 0,
            retransmissionTimeoutMillis = 0, acknowledgementTimeoutMillis = 0, maxAcknowledgements = 0)
        assertEquals(minimum, Iap2LinkEngine.SynchronizationPayload.decode(minimum.encode()))
    }

    @Test fun rfcommRejectsSynAckWithoutAMatchingLocalSyn() {
        val proposal = offer(Iap2LinkEngine.SessionDescriptor(10, 0, 2)).encode()
        val passive = Iap2LinkEngine(rfcommWriteFeedback = true)
        passive.start(0, passive = true)
        passive.feed(frame(0xc0, 40, 99, proposal), 1)
        assertEquals(Iap2LinkEngine.State.NEGOTIATING, passive.state)
        assertNull(passive.peerSynchronization)

        val active = Iap2LinkEngine()
        active.start(0)
        val localSynSequence = active.takeOutput()[Iap2LinkEngine.MARKER.size + 5].toInt() and 255
        active.feed(frame(0xc0, 40, (localSynSequence - 1) and 255, proposal), 1)
        assertEquals(Iap2LinkEngine.State.NEGOTIATING, active.state)
        assertNull(active.peerSynchronization)
        active.feed(frame(0xc0, 40, localSynSequence, proposal), 2)
        assertEquals(Iap2LinkEngine.State.NORMAL, active.state)
    }

    @Test fun rfcommAlsoRequiresTheWriteToFinishBeforeTheFirstAck() {
        val engine = Iap2LinkEngine(rfcommWriteFeedback = true)
        val transport = RfcommTransport(java.io.Closeable {})
        engine.start(0, passive = true)
        val proposal = offer(Iap2LinkEngine.SessionDescriptor(10, 0, 2)).encode()
        engine.feed(frame(0x80, 40, 0, proposal), 1)
        val beforeWrite = transport.synchronizationAtRead()
        assertEquals(0L, beforeWrite)
        var echo: ByteArray? = null
        var duringWrite = 0L
        transport.writeOutput(engine) {
            echo = it
            duringWrite = transport.synchronizationAtRead()
            assertNotEquals(0L, duringWrite)
            assertEquals(0L, transport.confirmedSynchronizationAtRead(duringWrite))
        }
        val firstControl = Iap2Csm.encode(0x1d01)
        val ack = frame(0x40, 41, sequence(checkNotNull(echo)), firstControl, session = 10)
        engine.feed(ack, 2, transport.confirmedSynchronizationAtRead(beforeWrite))
        assertEquals(Iap2LinkEngine.State.NEGOTIATING, engine.state)
        engine.feed(ack, 3, transport.confirmedSynchronizationAtRead(duringWrite))
        assertEquals(Iap2LinkEngine.State.NORMAL, engine.state)
        assertArrayEquals(firstControl, (engine.pollEvent() as Iap2LinkEngine.Event.Control).bytes)
    }

    @Test fun lincolnBootstrapLogsCompletedWritesAndOnlyTheFramesCoveredByPeerAck() {
        val log = mutableListOf<String>()
        val engine = Iap2LinkEngine(rfcommWriteFeedback = true).apply { rfcommBootstrapLog = log::add }
        val transport = RfcommTransport(java.io.Closeable {})
        engine.start(0, passive = true)
        engine.feed(frame(0x80, 40, 0, offer(Iap2LinkEngine.SessionDescriptor(1, 0, 2)).encode()), 1)
        var echoSequence = 0
        transport.writeOutput(engine) { echoSequence = sequence(it) }
        engine.feed(frame(0x40, 40, echoSequence), 2, transport.synchronizationAtRead())
        assertEquals(Iap2LinkEngine.State.NORMAL, engine.state)

        assertTrue(engine.sendControl(Iap2Csm.encode(0x1d02), 3))
        assertTrue(engine.sendMfiControl(Iap2Csm.encode(0xaa00), 3, awaitAck = true))
        assertTrue(engine.sendMfiControl(Iap2Csm.encode(0xaa02, Iap2Csm.param(0, ByteArray(32))), 3, awaitAck = true))
        assertTrue(log.isEmpty())
        transport.writeOutput(engine) { assertTrue(log.isEmpty()) }
        val ids = listOf("1d02", "aa00", "aa02")
        assertEquals(3, log.size)
        for ((index, id) in ids.withIndex()) {
            val seq = (echoSequence + index + 1) and 255
            assertTrue(log[index], "written id=0x$id seq=$seq" in log[index])
        }

        val certificateAck = (echoSequence + 2) and 255
        engine.feed(frame(0x40, 40, certificateAck), 4)
        engine.feed(frame(0x40, 40, certificateAck), 5)
        assertEquals(5, log.size)
        assertTrue("ack id=0x1d02" in log[3])
        assertTrue("ack id=0xaa00" in log[4])
        engine.feed(frame(0x40, 40, (echoSequence + 3) and 255), 6)
        assertEquals(6, log.size)
        assertTrue("ack id=0xaa02" in log[5])

        assertTrue(engine.sendMfiControl(Iap2Csm.encode(0xaa00), 7, awaitAck = true))
        assertThrows(java.io.IOException::class.java) {
            transport.writeOutput(engine) { throw java.io.IOException("test socket closed") }
        }
        assertTrue("write_failed id=0xaa00" in log[6])
        engine.endBootstrapTrace("transport_ended")
        assertEquals(7, log.size)

        assertTrue(engine.sendMfiControl(Iap2Csm.encode(0xaa02, Iap2Csm.param(0, ByteArray(32))), 8, awaitAck = true))
        assertThrows(java.io.IOException::class.java) {
            transport.writeOutputFrom(engine) { throw java.io.IOException("test output unavailable") }
        }
        assertTrue(log.any { "write_failed id=0xaa02" in it })
        engine.endBootstrapTrace("transport_ended")
        assertEquals(8, log.size)
    }

    @Test fun lincolnBootstrapClearsUnconfirmedFramesWhenRfcommLinkRenegotiates() {
        val log = mutableListOf<String>()
        val engine = Iap2LinkEngine(rfcommWriteFeedback = true).apply { rfcommBootstrapLog = log::add }
        val transport = RfcommTransport(java.io.Closeable {})
        val offer = offer(Iap2LinkEngine.SessionDescriptor(1, 0, 2)).encode()
        val challenge = Iap2Csm.encode(0xaa02, Iap2Csm.param(0, ByteArray(32)))
        engine.start(0, passive = true)

        fun negotiate(peerSeq: Int, now: Long) {
            engine.feed(frame(0x80, peerSeq, 0, offer), now)
            var echoSeq = 0
            transport.writeOutput(engine) { echoSeq = sequence(it) }
            engine.feed(frame(0x40, peerSeq, echoSeq), now + 1, transport.synchronizationAtRead())
            assertEquals(Iap2LinkEngine.State.NORMAL, engine.state)
        }
        fun writeChallenge(now: Long): Int {
            assertTrue(engine.sendMfiControl(challenge, now, awaitAck = true))
            var sentSeq = 0
            transport.writeOutput(engine) { sentSeq = sequence(it) }
            return sentSeq
        }

        negotiate(40, 1)
        val retiredSeq = writeChallenge(3)
        negotiate(50, 4)
        assertTrue("ack_unconfirmed id=0xaa02 seq=$retiredSeq csm_bytes=42 reason=link_reset" in log.last())
        val activeSeq = writeChallenge(6)
        assertNotEquals(retiredSeq, activeSeq)
        engine.feed(frame(0x40, 50, retiredSeq), 7)
        assertEquals(3, log.size)
        engine.feed(frame(0x40, 50, activeSeq), 8)
        assertTrue("ack id=0xaa02 seq=$activeSeq csm_bytes=42 peer_ack=$activeSeq" in log.last())
        engine.endBootstrapTrace("transport_ended")
        assertEquals(4, log.size)
    }

    @Test fun rfcommCanNeverConfirmAFailedSynchronizationWrite() {
        val engine = Iap2LinkEngine(rfcommWriteFeedback = true)
        val transport = RfcommTransport(java.io.Closeable {})
        engine.start(0, passive = true)
        engine.feed(frame(0x80, 40, 0, offer(Iap2LinkEngine.SessionDescriptor(10, 0, 2)).encode()), 1)
        assertThrows(java.io.IOException::class.java) {
            transport.writeOutput(engine) {
                assertNotEquals(0L, transport.synchronizationAtRead())
                throw java.io.IOException("write failed")
            }
        }
        assertEquals(0L, transport.confirmedSynchronizationAtRead(transport.synchronizationAtRead()))
        assertEquals(Iap2LinkEngine.State.NEGOTIATING, engine.state)
    }

    @Test fun detectRetiresAnRfcommNegotiationEvenBeforeItsFinalAck() {
        val engine = Iap2LinkEngine(rfcommWriteFeedback = true)
        val syn = frame(0x80, 40, 0, offer(Iap2LinkEngine.SessionDescriptor(10, 0, 2)).encode())
        engine.start(0, passive = true)
        engine.feed(syn, 1)
        val oldEcho = engine.takeOutput()
        val oldTicket = engine.takeSocketWrites().single().ticket
        engine.socketWriteFinished(oldTicket, 2)

        engine.feed(Iap2LinkEngine.MARKER, 3, oldTicket)
        assertNull(engine.peerSynchronization)
        assertNull(engine.nextRetryDeadlineMillis())
        assertArrayEquals(Iap2LinkEngine.MARKER, engine.takeOutput())
        engine.feed(syn, 4, oldTicket)
        val freshEcho = engine.takeOutput()
        val freshTicket = engine.takeSocketWrites().single().ticket
        assertNotEquals(sequence(oldEcho), sequence(freshEcho))
        assertNotEquals(oldTicket, freshTicket)
        engine.socketWriteFinished(freshTicket, 5)
        engine.feed(frame(0x40, 40, sequence(oldEcho)), 6, oldTicket)
        engine.feed(frame(0x40, 40, sequence(freshEcho)), 7, oldTicket)
        assertEquals(Iap2LinkEngine.State.NEGOTIATING, engine.state)
        engine.feed(frame(0x40, 40, sequence(freshEcho)), 8, freshTicket)
        assertEquals(Iap2LinkEngine.State.NORMAL, engine.state)
    }

    @Test fun onlyLinkAckOrTheFirstInOrderControlFrameCanCompleteRfcommNegotiation() {
        val engine = Iap2LinkEngine(rfcommWriteFeedback = true)
        val offer = offer(Iap2LinkEngine.SessionDescriptor(10, 0, 2), Iap2LinkEngine.SessionDescriptor(11, 2, 1))
        engine.start(0, passive = true)
        engine.feed(frame(0x80, 40, 0, offer.encode()), 1)
        val echoSequence = sequence(engine.takeOutput())
        val ticket = engine.takeSocketWrites().single().ticket
        engine.socketWriteFinished(ticket, 2)

        val control = Iap2Csm.encode(0x1d01)
        val invalid = listOf(
            frame(0x60, 40, echoSequence, byteArrayOf(1)),
            frame(0x40, 41, echoSequence, control, session = 11),
            frame(0x40, 42, echoSequence, control, session = 10),
            frame(0x40, 40, echoSequence, session = 10),
            frame(0x40, 39, echoSequence),
        )
        for (packet in invalid) {
            engine.feed(packet, 3, ticket)
            assertEquals(Iap2LinkEngine.State.NEGOTIATING, engine.state)
            assertNull(engine.pollEvent())
        }
        engine.feed(frame(0x40, 41, echoSequence, control, session = 10), 4, ticket)
        assertEquals(Iap2LinkEngine.State.NORMAL, engine.state)
        assertArrayEquals(control, (engine.pollEvent() as Iap2LinkEngine.Event.Control).bytes)
    }

    @Test fun rfcommAdvertisesItsOwnReceiveLimitAndUsesThePeerLimitForSending() {
        val engine = Iap2LinkEngine()
        val peer = offer(Iap2LinkEngine.SessionDescriptor(10, 0, 2)).copy(maxLength = 24)
        engine.start(0, passive = true)
        engine.feed(frame(0x80, 40, 0, peer.encode()), 1)
        val echo = engine.takeOutput()
        assertEquals(65535, Iap2LinkEngine.SynchronizationPayload.decode(echo.copyOfRange(9, echo.lastIndex))?.maxLength)
        assertEquals(24, engine.peerSynchronization?.maxLength)
        engine.feed(frame(0x40, 40, sequence(echo)), 2)
        val largerThanPeerLimit = ByteArray(15)
        engine.feed(frame(0x40, 41, sequence(echo), largerThanPeerLimit, session = 10), 3)
        assertArrayEquals(largerThanPeerLimit, (engine.pollEvent() as Iap2LinkEngine.Event.Control).bytes)
        assertFalse(engine.sendControl(largerThanPeerLimit, 4))
    }

    @Test fun rfcommSkipsAnOversizedFrameWithoutConsumingItsSequenceOrPayloadMarkers() {
        val engine = Iap2LinkEngine(rfcommReceivePacketLimit = 24)
        engine.start(0, passive = true)
        engine.feed(frame(0x80, 40, 0, offer(Iap2LinkEngine.SessionDescriptor(10, 0, 2)).encode()), 1)
        val echo = engine.takeOutput()
        val echoSequence = sequence(echo)
        assertEquals(24, Iap2LinkEngine.SynchronizationPayload.decode(echo.copyOfRange(9, echo.lastIndex))?.maxLength)
        engine.feed(frame(0x40, 40, echoSequence), 2)
        val tooLarge = Iap2LinkEngine.MARKER + ByteArray(9)
        val fits = ByteArray(14)
        val oversizedFrame = frame(0x40, 41, echoSequence, tooLarge, session = 10)
        engine.feed(oversizedFrame.copyOfRange(0, 11), 3)
        engine.feed(oversizedFrame.copyOfRange(11, oversizedFrame.size) +
            frame(0x40, 41, echoSequence, fits, session = 10), 4)
        assertEquals(Iap2LinkEngine.State.NORMAL, engine.state)
        assertArrayEquals(fits, (engine.pollEvent() as Iap2LinkEngine.Event.Control).bytes)
        assertNull(engine.pollEvent())
    }

    @Test fun rfcommRetriesTheSameSynAckOnlyAfterACompletedWrite() {
        val engine = Iap2LinkEngine(rfcommWriteFeedback = true)
        engine.start(0, passive = true)
        engine.feed(frame(0x80, 40, 0, offer(Iap2LinkEngine.SessionDescriptor(10, 0, 2)).encode()), 1)
        val firstEcho = engine.takeOutput()
        val ticket = engine.takeSocketWrites().single().ticket
        engine.advanceTime(10_000)
        assertTrue(engine.takeOutput().isEmpty())

        engine.socketWriteFinished(ticket, 11_000)
        engine.advanceTime(14_999)
        assertTrue(engine.takeOutput().isEmpty())
        engine.advanceTime(15_000)
        assertArrayEquals(firstEcho, engine.takeOutput())
        assertEquals(ticket, engine.takeSocketWrites().single().ticket)

        engine.socketWriteFinished(ticket, 16_000)
        engine.feed(frame(0x40, 40, sequence(firstEcho)), 16_001, ticket)
        assertEquals(Iap2LinkEngine.State.NORMAL, engine.state)
        assertFalse(engine.retryDeadlineReached(20_000))
    }

    @Test fun rfcommNormalizesTimingFieldsWithoutChangingWifiNegotiation() {
        val proposal = offer(Iap2LinkEngine.SessionDescriptor(10, 0, 2)).copy(
            retransmissionTimeoutMillis = 1, acknowledgementTimeoutMillis = 65535,
            maxRetransmissions = 31, maxAcknowledgements = 255,
        )
        val engine = Iap2LinkEngine(rfcommWriteFeedback = true)
        engine.start(0, passive = true)
        engine.feed(frame(0x80, 40, 0, proposal.encode()), 1)
        val echo = engine.takeOutput()
        val reply = checkNotNull(Iap2LinkEngine.SynchronizationPayload.decode(echo.copyOfRange(9, echo.lastIndex)))
        assertEquals(1000, reply.retransmissionTimeoutMillis)
        assertEquals(32767, reply.acknowledgementTimeoutMillis)
        assertEquals(30, reply.maxRetransmissions)
        assertEquals(127, reply.maxAcknowledgements)
        assertEquals(reply.retransmissionTimeoutMillis, engine.peerSynchronization?.retransmissionTimeoutMillis)

        val wifi = Iap2LinkEngine(reliableTransport = true, socketWriteFeedback = true)
        val zeroAck = proposal.copy(retransmissionTimeoutMillis = 0, acknowledgementTimeoutMillis = 0,
            maxRetransmissions = 0, maxAcknowledgements = 0)
        wifi.start(0, passive = true)
        wifi.feed(frame(0x80, 40, 0, zeroAck.encode()), 1)
        val wifiEcho = wifi.takeOutput()
        assertEquals(zeroAck.copy(maxOutgoing = 127),
            Iap2LinkEngine.SynchronizationPayload.decode(wifiEcho.copyOfRange(9, wifiEcho.lastIndex)))
    }

    @Test fun rfcommRetriesOnlyTheCurrentOfferAndStopsAtTheNegotiatedLimit() {
        val engine = Iap2LinkEngine(rfcommWriteFeedback = true)
        val proposal = offer(Iap2LinkEngine.SessionDescriptor(10, 0, 2)).copy(
            retransmissionTimeoutMillis = 20, maxRetransmissions = 1,
        )
        engine.start(0, passive = true)
        engine.feed(frame(0x80, 40, 0, proposal.encode()), 1)
        val oldEcho = engine.takeOutput()
        val old = engine.takeSocketWrites().single().ticket
        engine.socketWriteFinished(old, 2)

        engine.feed(frame(0x80, 50, 0, proposal.encode()), 3)
        val currentEcho = engine.takeOutput()
        val current = engine.takeSocketWrites().single().ticket
        assertNotEquals(old, current)
        engine.socketWriteFinished(old, 4)
        engine.advanceTime(30)
        assertTrue(engine.takeOutput().isEmpty())

        engine.socketWriteFinished(current, 31)
        engine.feed(frame(0x40, 40, sequence(oldEcho)), 32, old)
        engine.advanceTime(51)
        assertArrayEquals(currentEcho, engine.takeOutput())
        assertEquals(current, engine.takeSocketWrites().single().ticket)
        engine.socketWriteFinished(current, 52)
        engine.advanceTime(72)
        assertEquals(Iap2LinkEngine.State.DEAD, engine.state)
        assertTrue(engine.takeOutput().isEmpty())
    }

    @Test fun anOverdueRetryYieldsOnceForBytesThatAreAlreadyRead() {
        val transport = RfcommTransport(java.io.Closeable {})
        val engine = Iap2LinkEngine(rfcommWriteFeedback = true)
        val proposal = offer(Iap2LinkEngine.SessionDescriptor(10, 0, 2)).copy(
            retransmissionTimeoutMillis = 20, maxRetransmissions = 1,
        )
        engine.start(0, passive = true)
        engine.feed(frame(0x80, 40, 0, proposal.encode()), 1)
        val echo = engine.takeOutput()
        val echoTicket = engine.takeSocketWrites().single().ticket
        engine.socketWriteFinished(echoTicket, 2)
        engine.feed(frame(0x40, 40, sequence(echo)), 3, echoTicket)

        assertTrue(engine.sendControl(byteArrayOf(1), 4))
        val dataSequence = sequence(engine.takeOutput())
        engine.socketWriteFinished(engine.takeSocketWrites().single().ticket, 5)
        engine.advanceTime(25)
        engine.takeOutput()
        engine.socketWriteFinished(engine.takeSocketWrites().single().ticket, 26)

        transport.setSocketReadPending(true)
        assertTrue(transport.deferRetryForPendingRead(engine.nextRetryDeadlineMillis(), 46))
        assertTrue(transport.deferRetryForPendingRead(engine.nextRetryDeadlineMillis(), 65))
        assertFalse(transport.deferRetryForPendingRead(engine.nextRetryDeadlineMillis(), 66))
        engine.feed(frame(0x40, 40, dataSequence), 65)
        transport.setSocketReadPending(false)
        assertFalse(transport.deferRetryForPendingRead(engine.nextRetryDeadlineMillis(), 66))
        engine.advanceTime(66)
        assertEquals(Iap2LinkEngine.State.NORMAL, engine.state)
        assertTrue(engine.takeOutput().isEmpty())
    }

    @Test fun checksumWithoutPayloadCannotCompleteNegotiationOrConsumeTheFirstDataSequence() {
        val engine = Iap2LinkEngine()
        engine.start(0, passive = true)
        engine.feed(frame(0x80, 40, 0, offer(Iap2LinkEngine.SessionDescriptor(10, 0, 2)).encode()), 1)
        val echoSequence = sequence(engine.takeOutput())
        val empty = (frame(0x40, 41, echoSequence, session = 10) + 0.toByte()).apply {
            this[3] = size.toByte()
            this[8] = 0
            this[8] = checksum(this)
        }
        engine.feed(empty, 2)
        assertEquals(Iap2LinkEngine.State.NEGOTIATING, engine.state)
        assertTrue(engine.takeOutput().isEmpty())
        assertNull(engine.pollEvent())

        engine.feed(frame(0x40, 40, echoSequence), 3)
        val control = Iap2Csm.encode(0x1d01)
        engine.feed(empty + frame(0x40, 41, echoSequence, control, session = 10), 4)
        assertArrayEquals(control, (engine.pollEvent() as Iap2LinkEngine.Event.Control).bytes)
        assertNull(engine.pollEvent())
    }
}
