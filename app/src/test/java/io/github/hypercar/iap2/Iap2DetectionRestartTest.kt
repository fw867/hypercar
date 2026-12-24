package io.github.hypercar.iap2

import org.junit.Assert.*
import org.junit.Test

class Iap2DetectionRestartTest {
    private fun packet(control: Int, seq: Int, ack: Int, session: Int = 0, body: ByteArray = byteArrayOf()): ByteArray {
        val n = 9 + if (body.isEmpty()) 0 else body.size + 1
        val h = byteArrayOf(0xff.toByte(), 0x5a, (n shr 8).toByte(), n.toByte(), control.toByte(), seq.toByte(), ack.toByte(), session.toByte(), 0)
        h[8] = (-h.sumOf { it.toInt() and 255 }).toByte()
        return if (body.isEmpty()) h else h + body + (-body.sumOf { it.toInt() and 255 }).toByte()
    }
    private fun syn(session: Int = 10, seq: Int = 40, zeroRetryAndAck: Boolean = false, maxLength: Int = 65535) =
        packet(0x80, seq, 0, body = Iap2LinkEngine.SynchronizationPayload(4, maxLength,
            if (zeroRetryAndAck) 0 else 4000, if (zeroRetryAndAck) 0 else 1000,
            if (zeroRetryAndAck) 0 else 4, if (zeroRetryAndAck) 0 else 1,
            listOf(Iap2LinkEngine.SessionDescriptor(session, 0, 2))).encode())
    private fun normal(reliable: Boolean = false, zeroRetryAndAck: Boolean = false, window: Int = 127): Iap2LinkEngine {
        val link = Iap2LinkEngine(reliableTransport = reliable, declaredWindow = window)
        link.start(0, passive = true)
        link.feed(syn(zeroRetryAndAck = zeroRetryAndAck), 1)
        val answer = link.takeOutput()
        link.feed(packet(0x40, 40, answer[5].toInt() and 255), 2)
        link.takeOutput()
        assertEquals(Iap2LinkEngine.State.NORMAL, link.state)
        return link
    }

    @Test fun badPayloadChecksumKeepsTheNextFrameInTheSameRead() = goodFrameSurvivesBadChecksum(splitReads = false)

    @Test fun badPayloadChecksumKeepsTheNextFrameInTheNextRead() = goodFrameSurvivesBadChecksum(splitReads = true)

    @Test fun silentId6OutboundFirstPairSendsOnlyDetectAndStillWaitsForReceiverSyn() {
        val link = Iap2LinkEngine(rfcommWriteFeedback = true)
        val transport = RfcommTransport(java.io.Closeable {})
        link.start(100, passive = true, detectAfterSilenceMillis = 2_000)
        link.advanceTime(2_099)
        assertArrayEquals(byteArrayOf(), link.takeOutput())
        link.advanceTime(2_100)
        val wire = java.io.ByteArrayOutputStream()
        assertEquals(6, transport.writeOutputFrom(link, silentDetectAllowed = { true }) { wire })
        assertArrayEquals(Iap2LinkEngine.MARKER, wire.toByteArray())
        link.noteSilentDetectWritten(2_100)
        link.advanceTime(4_100)
        assertArrayEquals(byteArrayOf(), link.takeOutput())
        link.feed(syn(), 4_150)
        var reply = byteArrayOf()
        transport.writeOutput(link) { reply = it }
        assertEquals(0xc0, reply[4].toInt() and 255)
        val echoSequence = reply[5].toInt() and 255
        link.feed(packet(0x40, 40, echoSequence), 4_151,
            writtenSynAck = transport.confirmedSynchronizationAtRead(transport.synchronizationAtRead()))
        assertEquals(Iap2LinkEngine.State.NORMAL, link.state)
    }

    @Test fun firstByteSuppressesId6DetectFallbackAndOrdinaryLinksStayPassive() {
        val marker = Iap2LinkEngine.MARKER
        val link = Iap2LinkEngine()
        link.start(0, passive = true, detectAfterSilenceMillis = 2_000)
        link.feed(marker.copyOfRange(0, 1), 1_999)
        link.advanceTime(2_000)
        assertArrayEquals(byteArrayOf(), link.takeOutput())
        link.feed(marker.copyOfRange(1, marker.size), 2_001)
        assertArrayEquals(marker, link.takeOutput())

        val ordinary = Iap2LinkEngine()
        ordinary.start(0, passive = true)
        ordinary.advanceTime(2_000)
        assertArrayEquals(byteArrayOf(), ordinary.takeOutput())

        val echo = Iap2LinkEngine()
        echo.start(0, passive = true, detectAfterSilenceMillis = 2_000)
        echo.advanceTime(2_000)
        assertArrayEquals(marker, echo.takeOutput())
        echo.noteSilentDetectWritten(2_000)
        echo.feed(marker, 2_001)
        assertArrayEquals(byteArrayOf(), echo.takeOutput())
    }

    @Test fun queuedDetectCannotWriteAfterNewPeerInputOrTargetRevocation() {
        for (readPending in listOf(false, true)) {
            val link = Iap2LinkEngine(rfcommWriteFeedback = true)
            val transport = RfcommTransport(java.io.Closeable {})
            link.start(0, passive = true, detectAfterSilenceMillis = 2_000)
            link.advanceTime(2_000)
            transport.setSocketReadPending(readPending)
            assertEquals(0, transport.writeOutputFrom(link, silentDetectAllowed = { readPending }) {
                throw AssertionError("superseded Detect reached the stream")
            })
            transport.setSocketReadPending(false)
            link.feed(Iap2LinkEngine.MARKER, 2_001)
            assertEquals(6, transport.writeOutput(link) { assertArrayEquals(Iap2LinkEngine.MARKER, it) })
        }
    }

    @Test fun preparingDetectOutputCannotOvertakeAReceiverFirstByteOrAnAcceptedWifiHead() {
        for (receiverByte in listOf(false, true)) {
            val link = Iap2LinkEngine(rfcommWriteFeedback = true)
            val transport = RfcommTransport(java.io.Closeable {})
            val wifi = io.github.hypercar.net.CtrlInvitationInbox<String, String, String> { _, _ -> }
            val receipt = checkNotNull(wifi.accept(checkNotNull(wifi.select("current"))))
            link.start(0, passive = true, detectAfterSilenceMillis = 2_000)
            link.advanceTime(2_000)
            val out = java.io.ByteArrayOutputStream()
            assertEquals(0, transport.writeOutputFrom(link, silentDetectAllowed = { !wifi.awaitingAcknowledgement }) {
                if (receiverByte) transport.setSocketReadPending(true)
                else assertTrue(wifi.beginAcknowledgement(receipt))
                out
            })
            assertEquals(0, out.size())
        }
    }

    @Test fun queuedSynAckCannotWriteAfterSwitchingAwayAndBackToTheFirstPairTarget() {
        for (changeBeforeWrite in listOf(false, true)) {
            val first = RfcommCarSelection(1, "AA:BB:CC:DD:EE:01")
            val selectedAgain = first.copy(generation = 3)
            var current = first
            val transport = RfcommTransport(java.io.Closeable {}).apply { bindFirstPairTarget { first.isCurrent(current) } }
            val link = Iap2LinkEngine(rfcommWriteFeedback = true)
            link.start(0, passive = true)
            link.feed(syn(), 1)
            if (changeBeforeWrite) current = selectedAgain
            val wire = java.io.ByteArrayOutputStream()
            assertThrows(java.io.InterruptedIOException::class.java) {
                transport.writeOutputFrom(link) {
                    current = selectedAgain
                    wire
                }
            }
            assertEquals(0, wire.size())
        }
    }

    @Test fun extendedAcknowledgementFitsThePeerPacketLimit() {
        val link = Iap2LinkEngine()
        link.start(0, passive = true)
        link.feed(syn(maxLength = 24), 1)
        val echoSequence = link.takeOutput()[5].toInt() and 255
        link.feed(packet(0x40, 40, echoSequence), 2)
        link.takeOutput()
        var response = ByteArray(0)
        for (sequence in 42..57) {
            link.feed(packet(0x40, sequence, echoSequence, 10, byteArrayOf(1)), 3)
            response = link.takeOutput()
        }
        assertArrayEquals(packet(0x60, echoSequence, 40, body = ByteArray(14) { (42 + it).toByte() }), response)
    }

    @Test fun rfcommStartsEachRetryIntervalOnlyAfterTheCorrespondingWriteReturns() {
        val link = Iap2LinkEngine(rfcommWriteFeedback = true)
        val transport = RfcommTransport(java.io.Closeable {})
        link.start(0, passive = true)
        link.feed(syn(), 1)
        var echoSequence = 0
        transport.writeOutput(link) { echoSequence = it[5].toInt() and 255 }
        link.feed(packet(0x40, 40, echoSequence), 2,
            writtenSynAck = transport.confirmedSynchronizationAtRead(transport.synchronizationAtRead()))
        assertEquals(Iap2LinkEngine.State.NORMAL, link.state)

        assertTrue(link.sendControl(byteArrayOf(1), 3))
        assertFalse(link.retryDeadlineReached(4_003))
        var wire = ByteArray(0)
        var beforeWrite = System.nanoTime() / 1_000_000
        transport.writeOutput(link) { wire = it }
        var afterWrite = System.nanoTime() / 1_000_000
        assertFalse(link.retryDeadlineReached(beforeWrite + 3_999))
        assertTrue(link.retryDeadlineReached(afterWrite + 4_000))

        link.advanceTime(afterWrite + 4_000)
        assertFalse(link.retryDeadlineReached(afterWrite + 8_000))
        beforeWrite = System.nanoTime() / 1_000_000
        transport.writeOutput(link) { assertArrayEquals(wire, it.copyOf(wire.size)) }
        afterWrite = System.nanoTime() / 1_000_000
        assertFalse(link.retryDeadlineReached(beforeWrite + 3_999))
        assertTrue(link.retryDeadlineReached(afterWrite + 4_000))
    }

    @Test fun rfcommRespectsThePeerWindowWhileAdvertisingItsOwnReceiveCapacity() {
        for (zeroRetry in listOf(false, true)) {
            val link = normal(zeroRetryAndAck = zeroRetry)
            repeat(5) { link.sendControl(byteArrayOf(it.toByte()), 4) }
            assertEquals(4, link.outstandingPackets)
            link.takeOutput()
            link.feed(packet(0x40, 40, 101), 5)
            assertTrue(link.takeOutput().isNotEmpty())
        }
    }

    @Test fun controlsQueuedDuringNegotiationRespectTheFirstPeerWindow() {
        val link = Iap2LinkEngine(declaredWindow = 127)
        link.start(0, passive = true)
        link.feed(syn(), 1)
        val echoSequence = link.takeOutput()[5].toInt() and 255
        repeat(7) { link.sendControl(byteArrayOf(it.toByte()), 2) }
        link.feed(packet(0x40, 40, echoSequence), 3)
        assertEquals(4, link.outstandingPackets)
        link.feed(packet(0x40, 40, (echoSequence + 4) and 255), 4)
        assertEquals(3, link.outstandingPackets)
    }

    @Test fun fullWindowWithoutRetryablePacketsClosesWithinABoundedTime() {
        val link = normal()
        repeat(4) { link.sendControl(byteArrayOf(it.toByte()), 3, awaitAck = false) }
        link.takeOutput()
        link.advanceTime(60_000)
        assertFalse(link.isDead)

        link.sendControl(byteArrayOf(99), 60_001)
        assertEquals(0, link.takeOutput().size)
        link.advanceTime(120_001)
        assertTrue(link.isDead)
        assertTrue(link.pollEvent() is Iap2LinkEngine.Event.Dead)
    }

    @Test fun cumulativeAckUnblocksTheFullWindowAndCancelsItsDeadline() {
        val link = normal()
        repeat(4) { link.sendControl(byteArrayOf(it.toByte()), 3, awaitAck = false) }
        val sent = link.takeOutput()
        val finalSequence = sent[sent.size - 6].toInt() and 255
        link.sendControl(byteArrayOf(99), 4)
        assertEquals(0, link.takeOutput().size)
        link.feed(packet(0x40, 40, finalSequence), 5)
        val resumed = link.takeOutput()
        assertEquals(99, resumed[9].toInt())
        link.feed(packet(0x40, 40, resumed[5].toInt() and 255), 6)
        link.advanceTime(60_000)
        assertFalse(link.isDead)
    }

    @Test fun corruptFrameCannotBeAcknowledgedByALaterFrame() {
        val link = normal()
        val first = packet(0x40, 41, 100, 10, byteArrayOf(1))
        val second = packet(0x40, 42, 100, 10, byteArrayOf(2))
        link.feed(first.copyOf().apply { this[lastIndex]++ } + second, 3)
        assertNull(link.pollEvent())
        val eak = link.takeOutput()
        assertEquals(0x60, eak[4].toInt() and 255)
        assertEquals(40, eak[6].toInt() and 255)
        assertEquals(42, eak[9].toInt() and 255)
        link.feed(first, 4)
        assertArrayEquals(byteArrayOf(1), (link.pollEvent() as Iap2LinkEngine.Event.Control).bytes)
        assertArrayEquals(byteArrayOf(2), (link.pollEvent() as Iap2LinkEngine.Event.Control).bytes)
        assertEquals(42, link.takeOutput()[6].toInt() and 255)
    }

    private fun goodFrameSurvivesBadChecksum(splitReads: Boolean) {
        for (reliable in listOf(false, true)) {
            val link = normal(reliable)
            val body = Iap2Csm.encode(0x4e09)
            val valid = packet(0x40, 41, 101, 10, body)
            val invalid = valid.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
            if (splitReads) {
                link.feed(invalid, 3)
                link.feed(valid, 4)
            } else {
                link.feed(invalid + valid, 3)
            }
            assertArrayEquals(body, (link.pollEvent() as? Iap2LinkEngine.Event.Control)?.bytes)
            assertNull(link.pollEvent())
        }
    }

    @Test fun authenticationOutputRemainsProtectedAcrossWindowWaitAndRetransmit() {
        val link = normal(window = 1)
        val result = Iap2Csm.encode(0xaa05)
        link.sendControl(Iap2Csm.encode(0x4300), 3)
        val first = link.takeOutput()
        link.sendMfiControl(result, 4, awaitAck = true, result = true)
        assertEquals(1, link.queuedControlPackets)
        assertFalse(link.outputContainsMfi)
        link.feed(packet(0x40, 40, first[5].toInt() and 255), 5)
        assertTrue(link.outputContainsMfi)
        val sent = link.takeOutput()
        assertArrayEquals(result, sent.copyOfRange(9, sent.size - 1))
        assertFalse(link.outputContainsMfi)
        link.advanceTime(4006)
        assertTrue(link.outputContainsMfi)
        assertTrue(link.takeOutput().size >= sent.size)
        assertFalse(link.outputContainsMfi)
    }

    @Test fun localStopBeforeAckOrRetryPreventsAnotherResultFromReachingTheSocket() {
        for (alreadySent in listOf(false, true)) {
            val link = normal(window = 1)
            val transport = RfcommTransport(java.io.Closeable {})
            val result = Iap2Csm.encode(0xaa05)
            val lines = mutableListOf<String>()
            link.mfiLog = lines::add
            if (alreadySent) {
                link.sendMfiControl(result, 3, awaitAck = true, result = true)
                transport.writeOutput(link) { assertArrayEquals(result, it.copyOfRange(9, it.size - 1)) }
                transport.noteLocalStop()
                link.advanceTime(4004)
            } else {
                link.sendControl(Iap2Csm.encode(0x4300), 3)
                val seq = link.takeOutput()[5].toInt() and 255
                link.sendMfiControl(result, 4, awaitAck = true, result = true)
                transport.noteLocalStop()
                link.feed(packet(0x40, 40, seq), 5)
            }
            assertThrows(java.io.InterruptedIOException::class.java) {
                transport.writeOutput(link) { fail("cancelled 0xaa05 reached the socket") }
            }
            assertEquals(if (alreadySent) 1 else 0, lines.count { "RFCOMM written " in it })
            assertTrue(lines.last().contains("RFCOMM cancelled id=0xaa05"))
            assertTrue(lines.last().contains("retry=${if (alreadySent) 1 else 0} "))
        }
    }

    @Test fun synchronousWriteFailureReachesCallerAfterQueueAdmission() {
        val link = normal()
        val lines = mutableListOf<String>()
        link.mfiLog = lines::add
        val transport = RfcommTransport(java.io.Closeable {})
        val error = java.io.IOException("socket write failed")
        val seen = assertThrows(java.io.IOException::class.java) {
            transport.sendMfiControl(link, Iap2Csm.encode(0xaa05), 3, true, result = true) {
                try {
                    transport.writeOutput(link) { throw error }
                    null
                } catch (failure: java.io.IOException) {
                    failure
                }
            }
        }
        assertSame(error, seen)
        assertEquals(2, lines.size)
        assertTrue(lines[0].contains("RFCOMM enqueued id=0xaa05"))
        assertTrue(lines[1].contains("RFCOMM write_failed id=0xaa05 seq=101 retry=0 "))
    }

    @Test fun discoveryNeedsTheVerifiedLinksActualSuccessWrite() {
        val key = java.security.KeyPairGenerator.getInstance("EC").generateKeyPair().public
        for (mode in listOf("ok", "reset", "failed", "other", "standby", "wrongPeer")) {
            val link = normal(window = 1)
            val transport = RfcommTransport(java.io.Closeable {})
            val standby = mode == "standby" || mode == "wrongPeer"
            if (standby) {
                transport.allowStandbyDiscovery = true
                transport.prepareStandbySteps(RfcommStamp(0, 1), "AA:BB:CC:DD:EE:01", { true }) { _, _ -> }
            } else if (mode != "other") transport.discoveryAttempt = 42
            val source = transport.endpointSource
            source.confirmMfi(key)
            link.sendControl(Iap2Csm.encode(0xaa02), 3)
            val sequence = link.takeOutput()[5].toInt() and 255
            assertTrue(transport.sendMfiControl(link, Iap2Csm.encode(0xaa05), 4, true, result = true) {
                assertEquals(0, transport.writeOutput(link) { fail("window is full") })
                null
            })
            link.feed(packet(0x40, 40, sequence), 5)
            assertFalse(source.authenticatedDiscoveryLink(42))
            if (mode == "reset") {
                transport.restartEndpointSource()
                transport.endpointSource.confirmMfi(key)
            }
            if (mode == "failed") {
                assertThrows(java.io.IOException::class.java) {
                    transport.writeOutput(link) { throw java.io.IOException("failed") }
                }
            } else transport.writeOutput(link) { assertFalse(source.authenticatedDiscoveryLink(42)) }
            if (standby) {
                assertFalse(source.authenticatedDiscoveryLink(42))
                transport.claimStandbySteps(RfcommStamp(42, 5),
                    if (mode == "wrongPeer") "AA:BB:CC:DD:EE:02" else "AA:BB:CC:DD:EE:01")
            }
            assertEquals(mode == "ok" || mode == "standby", transport.endpointSource.authenticatedDiscoveryLink(42))
            assertFalse(source.authenticatedDiscoveryLink(43))
            transport.revokeEndpointPublication()
            assertFalse(source.authenticatedDiscoveryLink(42))
        }
    }

    @Test fun mfiFailureWaitsForAWindowSlotAndOnlyCompletesAfterSocketWrite() {
        val link = normal(window = 1)
        val transport = RfcommTransport(java.io.Closeable {})
        link.sendControl(Iap2Csm.encode(0xaa02), 3)
        val sequence = link.takeOutput()[5].toInt() and 255
        val failure = Iap2Csm.encode(0xaa04)
        val written = java.util.concurrent.CountDownLatch(1)

        assertTrue(link.sendMfiFailure(failure, 4, written::countDown))
        assertEquals(0, transport.writeOutput(link) { fail("window is full") })
        assertEquals(1L, written.count)
        link.feed(packet(0x40, 40, sequence), 5)
        assertEquals(1L, written.count)
        transport.writeOutput(link) { wire ->
            assertArrayEquals(failure, wire.copyOfRange(9, wire.lastIndex))
            assertEquals(1L, written.count)
        }
        assertEquals(0L, written.count)
    }

    @Test fun resetAndFailedSocketWriteCannotConfirmMfiFailure() {
        val failure = Iap2Csm.encode(0xaa04)
        val written = java.util.concurrent.CountDownLatch(1)
        val link = normal()
        val transport = RfcommTransport(java.io.Closeable {})
        assertTrue(link.sendMfiFailure(failure, 3, written::countDown))
        assertThrows(java.io.IOException::class.java) {
            transport.writeOutput(link) { throw java.io.IOException("write failed") }
        }
        assertEquals(1L, written.count)
        assertTrue(link.sendMfiFailure(failure, 4, written::countDown))
        link.feed(syn(seq = 90), 5)
        transport.writeOutput(link) { echo -> assertEquals(0xc0, echo[4].toInt() and 255) }
        assertEquals(1L, written.count)
    }

    @Test fun delayedFragmentAndRetryAreReportedOnlyAfterTheirWritesReturn() {
        val link = normal(window = 1)
        val transport = RfcommTransport(java.io.Closeable {})
        val lines = mutableListOf<String>()
        link.mfiLog = lines::add
        link.sendControl(byteArrayOf(1), 3)
        val firstSeq = link.takeOutput()[5].toInt() and 255
        link.sendMfiControl(byteArrayOf(0), 4, true, result = true) // A continuation fragment has no CSM header.
        assertEquals(0, transport.writeOutput(link) { fail("window still full") })
        assertEquals(1, lines.size)
        link.feed(packet(0x40, 40, firstSeq), 5)
        transport.writeOutput(link) { assertEquals(1, lines.size) }
        assertTrue(lines.last().contains("RFCOMM written id=0xaa05 seq=102 retry=0 fragment_bytes=1"))
        link.advanceTime(4006)
        transport.writeOutput(link) { assertEquals(2, lines.size) }
        assertTrue(lines.last().contains("RFCOMM written id=0xaa05 seq=102 retry=1 fragment_bytes=1"))
    }

    @Test fun resetAndEofDiscardQueuedAndBufferedFragmentsWithoutReportingAWireWrite() {
        for (eof in listOf(false, true)) {
            val link = normal(window = 1)
            val lines = mutableListOf<String>()
            link.mfiLog = lines::add
            repeat(2) { link.sendMfiControl(byteArrayOf(0), 3, true, result = true) }
            if (eof) link.feedEof() else link.feed(Iap2LinkEngine.MARKER, 4)
            val reason = if (eof) "link_ended" else "link_reset"
            assertEquals(2, lines.count { "discarded id=0xaa05" in it && "reason=$reason" in it })
            assertTrue(lines.any { "seq=unassigned" in it })
            assertTrue(lines.any { "seq=101" in it })
            assertFalse(lines.any { "RFCOMM written" in it })
        }
    }

    @Test fun zeroAckSuppressionIsWifiOnlyAndNewSynReplacesThePolicy() {
        for (reliable in listOf(false, true)) {
            val link = normal(reliable, zeroRetryAndAck = true)
            val data = Iap2Csm.encode(0x1234)
            link.feed(packet(0x40, 41, 100, 10, data), 3)
            assertArrayEquals(data, (link.pollEvent() as Iap2LinkEngine.Event.Control).bytes)
            assertEquals(reliable, link.takeOutput().isEmpty())

            // Renegotiate on the same transport. The preceding zero-ACK policy must expire.
            link.feed(Iap2LinkEngine.MARKER + syn(seq = 90), 4)
            val output = link.takeOutput()
            assertArrayEquals(Iap2LinkEngine.MARKER, output.copyOfRange(0, 6))
            val sync = output.copyOfRange(6, output.size)
            link.feed(packet(0x40, 90, sync[5].toInt() and 255), 5)
            link.takeOutput()
            link.feed(packet(0x40, 91, sync[5].toInt() and 255, 10, data), 6)
            assertArrayEquals(data, (link.pollEvent() as Iap2LinkEngine.Event.Control).bytes)
            val ack = link.takeOutput()
            assertEquals(9, ack.size)
            assertEquals(91, ack[6].toInt() and 255)
        }
    }

    @Test fun fragmentedDetectRestartsBluetoothAndWifiWithoutOldRetries() {
        for (reliable in listOf(false, true)) for (cut in 1..5) {
            val link = normal(reliable)
            var restarts = 0
            link.onLinkRestart = { restarts++ }
            repeat(8) { link.sendControl(Iap2Csm.encode(0x4300), 3) }
            if (reliable) assertTrue(link.queuedControlPackets > 0)
            link.takeOutput()
            link.feed(Iap2LinkEngine.MARKER.copyOfRange(0, cut), 4)
            assertEquals(Iap2LinkEngine.State.NORMAL, link.state)
            assertTrue(link.takeOutput().isEmpty())
            link.feed(Iap2LinkEngine.MARKER.copyOfRange(cut, 6), 5)
            assertEquals(1, restarts)
            assertEquals(Iap2LinkEngine.State.NEGOTIATING, link.state)
            assertNull(link.peerSynchronization)
            assertEquals(0, link.outstandingPackets)
            assertEquals(0, link.queuedControlPackets)
            assertArrayEquals(Iap2LinkEngine.MARKER, link.takeOutput())
            link.advanceTime(50_000)
            assertTrue(link.takeOutput().isEmpty()) // No old CSM retry or proactive SYN.
            assertFalse(link.isDead)
        }
    }

    @Test fun sameReadDetectAndSynAdoptNewSessionAndDeliver4301() {
        val link = normal(true)
        link.sendControl(Iap2Csm.encode(0x4e0c), 3) // Old unconsumed output must disappear.
        link.feed(Iap2LinkEngine.MARKER + syn(session = 1, seq = 90), 4)
        val reply = link.takeOutput()
        assertArrayEquals(Iap2LinkEngine.MARKER, reply.copyOfRange(0, 6))
        val synAck = reply.copyOfRange(6, reply.size)
        assertEquals(0xc0, synAck[4].toInt() and 255)
        link.feed(packet(0x40, 90, synAck[5].toInt() and 255), 5)
        val csm = Iap2Csm.encode(0x4301)
        link.feed(packet(0x40, 91, synAck[5].toInt() and 255, 1, csm), 6)
        assertEquals(Iap2LinkEngine.State.NORMAL, link.state)
        assertArrayEquals(csm, (link.pollEvent() as Iap2LinkEngine.Event.Control).bytes)
        link.sendControl(Iap2Csm.encode(0x4e09), 7)
        val output = link.takeOutput()
        assertEquals(1, output[7].toInt()) // New control session, not stale session 10.
    }

    @Test fun newRfcommSynRestartsAnEstablishedLinkWithoutDetect() {
        val link = normal()
        var restarts = 0
        link.onLinkRestart = { restarts++ }
        link.feed(syn(), 3) // Duplicate from the original handshake.
        assertEquals(0, restarts)
        assertTrue(link.takeOutput().isEmpty())
        link.sendControl(Iap2Csm.encode(0x4e09), 4)
        link.feed(syn(session = 1, seq = 90), 5)
        assertEquals(1, restarts)
        assertEquals(Iap2LinkEngine.State.NEGOTIATING, link.state)
        val echo = link.takeOutput()
        assertEquals(0xc0, echo[4].toInt() and 255)
        assertEquals(0, link.outstandingPackets)
        val control = Iap2Csm.encode(0x1d01)
        link.feed(packet(0x40, 91, echo[5].toInt() and 255, 1, control), 6)
        assertEquals(Iap2LinkEngine.State.NORMAL, link.state)
        assertArrayEquals(control, (link.pollEvent() as Iap2LinkEngine.Event.Control).bytes)
    }

    @Test fun rfcommDetectDoesNotReuseThePreviousSynAckSequence() {
        val link = normal()
        link.feed(Iap2LinkEngine.MARKER + syn(seq = 90), 3)
        val echo = link.takeOutput()[Iap2LinkEngine.MARKER.size + 5].toInt() and 255
        assertNotEquals(100, echo)
        link.feed(packet(0x40, 90, 100), 4)
        assertEquals(Iap2LinkEngine.State.NEGOTIATING, link.state)
        link.feed(packet(0x40, 90, echo), 5)
        assertEquals(Iap2LinkEngine.State.NORMAL, link.state)
    }

    @Test fun aRetiredProductiveEndpointNoLongerBlocksReplacementRfcomm() {
        val admission = Iap2RfcommEndpointState()
        val oldGeneration = Iap2EndpointGeneration()
        val endpoint = CarPlayEndpoint("car", "password", 0, null, null, null, emptyList(), null,
            sourceGeneration = oldGeneration)
        admission.accepted(endpoint)
        assertTrue(admission.hasCurrentEndpoint)
        oldGeneration.retire()
        assertFalse(admission.hasCurrentEndpoint)
        admission.accepted(endpoint)
        assertFalse(admission.hasCurrentEndpoint)

        val newGeneration = Iap2EndpointGeneration()
        admission.accepted(endpoint.copy(ssid = null, sourceGeneration = newGeneration))
        assertFalse(admission.hasCurrentEndpoint)
        admission.accepted(endpoint.copy(sourceGeneration = newGeneration))
        admission.accepted(endpoint)
        assertTrue(admission.hasCurrentEndpoint)
    }

    @Test fun repeatedMarkerIsBoundedButPeerCanRetry() {
        val link = normal()
        var restarts = 0
        link.onLinkRestart = { restarts++ }
        link.feed(Iap2LinkEngine.MARKER, 10)
        assertArrayEquals(Iap2LinkEngine.MARKER, link.takeOutput())
        repeat(20) { link.feed(Iap2LinkEngine.MARKER, 11) }
        assertTrue(link.takeOutput().isEmpty())
        link.feed(Iap2LinkEngine.MARKER, 1010)
        assertArrayEquals(Iap2LinkEngine.MARKER, link.takeOutput())
        assertEquals(1, restarts)
    }

    @Test fun markerInsideDataAndMalformedMarkerDoNotRestart() {
        val link = normal()
        var restarts = 0
        link.onLinkRestart = { restarts++ }
        val csm = Iap2Csm.encode(0x5000, Iap2LinkEngine.MARKER)
        link.feed(packet(0x40, 41, 100, 10, csm), 3)
        assertArrayEquals(csm, (link.pollEvent() as Iap2LinkEngine.Event.Control).bytes)
        link.takeOutput()
        link.feed(byteArrayOf(0xff.toByte(), 0x55, 2, 0, 0, 0), 4)
        assertEquals(0, restarts)
        assertTrue(link.takeOutput().isEmpty())
        assertEquals(Iap2LinkEngine.State.NORMAL, link.state)
    }

    @Test fun staleAckAndControlCannotReopenLinkBeforeNewSyn() {
        val link = normal(true)
        link.feed(Iap2LinkEngine.MARKER, 3)
        link.takeOutput()
        link.feed(packet(0x40, 41, 104), 4)
        link.feed(packet(0x40, 42, 104, 10, Iap2Csm.encode(0x4301)), 5)
        assertEquals(Iap2LinkEngine.State.NEGOTIATING, link.state)
        assertEquals(0, link.outstandingPackets)
        assertNull(link.pollEvent())
        assertTrue(link.takeOutput().isEmpty())
    }

    @Test fun staleOrFutureAckDoesNotChangeAFullWifiWindow() {
        val link = normal(reliable = true)
        repeat(5) { link.sendControl(Iap2Csm.encode(0x4e09), 3) }
        val sent = WifiIap2Framing.split(link.takeOutput())
        assertEquals(4, sent.size)
        val lastSent = sent.last()[5].toInt() and 255
        for (invalid in listOf((lastSent - 5) and 255, (lastSent + 1) and 255)) {
            link.feed(packet(0x40, 40, invalid), 4)
            assertEquals(4, link.outstandingPackets)
            assertEquals(1, link.queuedControlPackets)
            assertTrue(link.takeOutput().isEmpty())
        }
        // A duplicate ACK is harmless. A real advancing ACK opens one place.
        link.feed(packet(0x40, 40, (lastSent - 4) and 255), 5)
        assertTrue(link.takeOutput().isEmpty())
        link.feed(packet(0x40, 40, (lastSent - 3) and 255), 6)
        assertEquals(0, link.queuedControlPackets)
        assertEquals(1, WifiIap2Framing.split(link.takeOutput()).size)
        assertEquals(4, link.outstandingPackets)
        val inbound = Iap2Csm.encode(0x5000)
        link.feed(packet(0x40, 41, (lastSent - 4) and 255, 10, inbound), 7)
        assertArrayEquals(inbound, (link.pollEvent() as Iap2LinkEngine.Event.Control).bytes)
        assertEquals(4, link.outstandingPackets)
    }

    @Test fun cumulativeAckDrainsBluetoothBurstInPeerWindowSizedBatches() {
        val link = normal()
        repeat(20) { link.sendControl(Iap2Csm.encode(0x4e09), 3) }
        repeat(5) { batch ->
            val frames = WifiIap2Framing.split(link.takeOutput())
            assertEquals((101 + batch * 4..104 + batch * 4).toList(), frames.map { it[5].toInt() and 255 })
            link.feed(packet(0x40, 40, 104 + batch * 4), 4L + batch)
        }
        assertEquals(0, link.outstandingPackets)
    }

    @Test fun extendedAckRetransmitsOnlyMissingPacketsAndSuppressesRepeatedReports() {
        for (reportedSequences in listOf(byteArrayOf(102, 104), byteArrayOf(104, 102), byteArrayOf(104, 102, 104))) {
            val link = normal()
            repeat(4) { link.sendControl(byteArrayOf(it.toByte()), 3) }
            link.takeOutput()
            val eak = packet(0x60, 40, 100, body = reportedSequences)
            link.feed(eak, 4)
            assertEquals(listOf(101, 103), WifiIap2Framing.split(link.takeOutput()).map { it[5].toInt() and 255 })
            link.feed(eak, 5)
            assertTrue(link.takeOutput().isEmpty())
        }
    }

    @Test fun extendedAckCannotConfirmAPacketThatWasStillQueuedAtIngress() {
        val link = normal()
        repeat(5) { link.sendControl(byteArrayOf(it.toByte()), 3) }
        link.takeOutput()
        link.feed(packet(0x60, 40, 101, body = byteArrayOf(105)), 4)
        assertEquals(listOf(105), WifiIap2Framing.split(link.takeOutput()).map { it[5].toInt() and 255 })
    }

    @Test fun rfcommSkipsOnlyTheGapRetriesConfirmedLaterInTheSameRead() {
        val link = Iap2LinkEngine(rfcommWriteFeedback = true)
        val transport = RfcommTransport(java.io.Closeable {})
        link.start(0, passive = true)
        link.feed(syn(), 1)
        var echoSequence = 0
        transport.writeOutput(link) { echoSequence = it[5].toInt() and 255 }
        link.feed(packet(0x40, 40, echoSequence), 2,
            writtenSynAck = transport.confirmedSynchronizationAtRead(transport.synchronizationAtRead()))
        assertEquals(Iap2LinkEngine.State.NORMAL, link.state)
        val bootstrap = Iap2Csm.encode(0x4300,
            Iap2Messages.carPlayAvailability("02:00:00:00:00:01", includeWiredGroup = true))
        assertTrue(link.sendControl(bootstrap, 3))
        repeat(3) { assertTrue(link.sendControl(byteArrayOf(it.toByte()), 3)) }
        transport.writeOutput(link) {}

        link.feed(packet(0x60, 40, 100, body = byteArrayOf(102, 104)) + packet(0x40, 40, 102), 4)
        transport.writeOutput(link) { wire ->
            assertEquals(listOf(103), WifiIap2Framing.split(wire).map { it[5].toInt() and 255 })
        }
        link.feed(packet(0x40, 40, 104), 5)
        assertEquals(0, link.outstandingPackets)
        assertEquals(0, transport.writeOutput(link) { fail("an acknowledged retry reached the socket") })

        assertTrue(link.sendControl(bootstrap, 6))
        assertTrue(link.sendControl(byteArrayOf(1), 6))
        transport.writeOutput(link) {}
        link.feed(packet(0x60, 40, 104, body = byteArrayOf(106)), 7)
        assertTrue(transport.writeOutput(link) { wire ->
            assertArrayEquals(packet(0x40, 105, 40, 10, bootstrap), wire)
        } > 0)
    }

    @Test fun rfcommResetKeepsTheCloseBehaviorAndReportsItsLinkContext() {
        val link = normal()
        link.feed(packet(0x10, 41, 100), 3)
        assertEquals(Iap2LinkEngine.State.DEAD, link.state)
        val event = link.pollEvent() as Iap2LinkEngine.Event.Dead
        assertEquals("peer sent reset transport=RFCOMM state=NORMAL control=0x10 seq=41 ack=100 session=0 payload=0",
            event.reason)
    }

    @Test fun cumulativeAckAdvancesThroughSequenceWrap() {
        val link = normal(reliable = true)
        for (expected in 101..254) {
            link.sendControl(Iap2Csm.encode(0x4e09), 3)
            assertEquals(expected, link.takeOutput()[5].toInt() and 255)
            link.feed(packet(0x40, 40, expected), 3)
        }
        repeat(2) { link.sendControl(Iap2Csm.encode(0x4e09), 3) }
        val sent = WifiIap2Framing.split(link.takeOutput())
        assertEquals(listOf(255, 0), sent.map { it[5].toInt() and 255 })
        link.feed(packet(0x40, 40, 253), 4)
        assertEquals(2, link.outstandingPackets)
        link.feed(packet(0x40, 40, 0), 5)
        assertEquals(0, link.outstandingPackets)
    }

    @Test fun detectDoesNotReviveClosedLink() {
        val link = normal()
        link.feedEof()
        link.feed(Iap2LinkEngine.MARKER + syn(), 4)
        assertEquals(Iap2LinkEngine.State.DEAD, link.state)
        assertTrue(link.takeOutput().isEmpty())
    }

    @Test fun initialActiveEchoDoesNotRestartOrPingPong() {
        val link = Iap2LinkEngine()
        link.start(0)
        link.takeOutput()
        link.feed(Iap2LinkEngine.MARKER, 1)
        assertTrue(link.takeOutput().isEmpty())
        assertEquals(Iap2LinkEngine.State.NEGOTIATING, link.state)
    }

    @Test fun duplicateSynRemainsIdempotentAfterRestart() {
        val link = normal()
        link.feed(Iap2LinkEngine.MARKER + syn(), 3)
        val first = link.takeOutput().drop(6).toByteArray()
        link.feed(syn(), 4)
        assertArrayEquals(first, link.takeOutput())
    }
}
