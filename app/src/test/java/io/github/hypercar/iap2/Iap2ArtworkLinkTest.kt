package io.github.hypercar.iap2

import org.junit.Assert.*
import org.junit.Test

class Iap2ArtworkLinkTest {
    private fun packet(control:Int,seq:Int,ack:Int,session:Int=0,body:ByteArray=byteArrayOf()):ByteArray {
        val n=9+if(body.isEmpty())0 else body.size+1
        val h=byteArrayOf(0xff.toByte(),0x5a,(n shr 8).toByte(),n.toByte(),control.toByte(),seq.toByte(),ack.toByte(),session.toByte(),0)
        h[8]=(-h.sumOf { it.toInt() and 255 }).toByte()
        return if(body.isEmpty())h else h+body+(-body.sumOf { it.toInt() and 255 }).toByte()
    }
    private fun normal(fileId:Int?=37, fileVersion: Int = 2):Iap2LinkEngine {
        val engine=Iap2LinkEngine()
        engine.start(0,passive=true)
        val sessions=mutableListOf(Iap2LinkEngine.SessionDescriptor(1,0,2))
        fileId?.let { sessions+=Iap2LinkEngine.SessionDescriptor(it,1,fileVersion) }
        val sync=Iap2LinkEngine.SynchronizationPayload(4,128,4000,1000,4,1,sessions).encode()
        engine.feed(packet(0x80,40,0,body=sync),1)
        val answer=engine.takeOutput()
        engine.feed(packet(0x40,40,answer[5].toInt() and 255),2)
        engine.takeOutput()
        assertEquals(Iap2LinkEngine.State.NORMAL,engine.state)
        return engine
    }
    @Test fun fileDataUsesNegotiatedSessionAndDoesNotBecomeCsm() {
        val engine=normal()
        val data=byteArrayOf(7,4,1)
        assertTrue(engine.sendFileTransfer(data,3))
        val output=engine.takeOutput()
        assertEquals(37,output[7].toInt())
        assertArrayEquals(data,output.copyOfRange(9,output.size-1))
        engine.feed(packet(0x40,41,output[5].toInt() and 255,37,byteArrayOf(7,1)),4)
        val event=engine.pollEvent() as Iap2LinkEngine.Event.FileTransfer
        assertArrayEquals(byteArrayOf(7,1),event.bytes)
        assertNull(engine.pollEvent())
    }
    @Test fun missingOrInvalidFileSessionNeverFabricatesDefaultTwelve() {
        for(id in listOf(null,0,256)) {
            val engine=normal(id)
            assertNull(engine.fileTransferSession)
            assertFalse(engine.sendFileTransfer(byteArrayOf(1,4),3))
            assertFalse(engine.isDead)
        }
    }
    @Test fun bluetoothAcceptsVersionOneOnThePeerIdAndIgnoresUnknownFileVersions() {
        val engine = normal(fileId = 191, fileVersion = 1)
        val setup = byteArrayOf(0x80.toByte(), 4, 0, 0, 0, 0, 0, 0, 0, 3)
        assertTrue(engine.sendFileTransfer(setup, 3))
        val output = engine.takeOutput()
        assertEquals(191, output[7].toInt() and 255)
        engine.feed(packet(0x40, 41, output[5].toInt() and 255, 191, byteArrayOf(setup[0], 1)), 4)
        val start = engine.pollEvent() as Iap2LinkEngine.Event.FileTransfer
        assertArrayEquals(byteArrayOf(setup[0], 1), start.bytes)
        for (version in listOf(0, 3, 255)) {
            assertFalse(normal(fileVersion = version).sendFileTransfer(setup, 3))
        }
    }
    @Test fun oversizeArtworkPacketIsRejectedWithoutKillingControl() {
        val engine=normal()
        assertFalse(engine.sendFileTransfer(ByteArray(119),3))
        assertTrue(engine.sendControl(Iap2Csm.encode(0x4e09),4))
        assertEquals(1,engine.takeOutput()[7].toInt())
        assertFalse(engine.isDead)
    }
    @Test fun artworkRetryKeepsItsSessionAndExhaustionDoesNotKillCarplay() {
        val engine=normal()
        assertTrue(engine.sendFileTransfer(byteArrayOf(1,4),3))
        engine.takeOutput()
        engine.advanceTime(4004)
        val retry=engine.takeOutput()
        assertEquals(37,retry[7].toInt())
        engine.advanceTime(8005)
        engine.takeOutput()
        assertFalse(engine.isDead)
        // Dropping an optional retry must not fabricate a peer ACK.
        assertEquals(1,engine.outstandingPackets)
        assertTrue(engine.sendControl(Iap2Csm.encode(0x5001),8006))
        assertEquals(1,engine.takeOutput()[7].toInt())
    }

    // A single packet window forces the ACK in the peer's CANCEL/PAUSE to be
    // the very event freeing the next queued DATA packet.
    private inner class RfcommCover {
        val engine = Iap2LinkEngine(rfcommWriteFeedback = true, rfcommHudWriteFeedback = true)
        val wire = RfcommTransport(java.io.Closeable {})
        val image = ByteArray(257) { it.toByte() }
        var now = System.nanoTime() / 1_000_000
        var state = Iap2NowPlaying(title = "one", artwork = image)
        val media = Iap2NowPlayingSession({ state })
        val output = RfcommMediaOutput(engine, Any(), { true }, { state.track() }, { state.status })
        var peer = 40
        var last = 0
        var file = 0.toByte()

        init {
            engine.start(now, passive = true)
            val sessions = listOf(Iap2LinkEngine.SessionDescriptor(1,0,2), Iap2LinkEngine.SessionDescriptor(37,1,2))
            val sync = Iap2LinkEngine.SynchronizationPayload(1,128,4000,1000,4,1,sessions).encode()
            engine.feed(packet(0x80, peer, 0, body = sync), now)
            last = take().single()[5].toInt() and 255
            engine.feed(packet(0x40, peer, last), now, wire.confirmedSynchronizationAtRead(wire.synchronizationAtRead()))
            take()
            assertEquals(Iap2LinkEngine.State.NORMAL, engine.state)
            media.authenticated()
            media.handle(Iap2Csm.Frame(0x5000, byteArrayOf()))
        }

        fun take() = buildList {
            wire.writeOutput(engine) { addAll(WifiIap2Framing.split(it)) }
        }

        fun flush(): List<ByteArray> {
            engine.discardUnstartedBulkControl()
            engine.flushBulkControl(now, 8)
            return take().also { frames -> frames.forEach {
                if (it.size > 9) {
                    assertEquals((last + 1) and 255, it[5].toInt() and 255)
                    last = it[5].toInt() and 255
                }
            } }
        }

        fun tick() {
            assertTrue(media.poll(now, 118, 2, output).isEmpty())
        }

        fun reply(command: Int) {
            val control = command >= 0x5000
            val body = when (command) {
                0x5000 -> Iap2Csm.encode(command, Iap2Csm.group(0, Iap2Csm.param(1, byteArrayOf())))
                0x5002 -> Iap2Csm.encode(command)
                else -> byteArrayOf(file, command.toByte())
            }
            now = maxOf(now + 1, System.nanoTime() / 1_000_000)
            engine.feed(packet(0x40, ++peer, last, if (control) 1 else 37, body), now)
            assertTrue("ACK must not release optional bytes before application dispatch", take().all { it.size == 9 })
            when (val event = engine.pollEvent()) {
                is Iap2LinkEngine.Event.Control -> media.handle(Iap2Csm.Parser().offer(event.bytes).single())
                is Iap2LinkEngine.Event.FileTransfer -> media.fileResponse(event.bytes, now, event.receivedAtMillis)
                else -> fail("missing peer reply")
            }
        }

        fun ack() {
            engine.feed(packet(0x40, peer, last), ++now)
            assertTrue(take().all { it.size == 9 })
        }

        fun start(): ByteArray {
            tick()
            val info = flush().single()
            assertEquals(1, info[7].toInt())
            ack()
            val setup = flush().single()
            assertEquals(4, setup[10].toInt())
            file = setup[9]
            reply(1)
            tick()
            return flush().single().also { assertEquals(0x80, it[10].toInt() and 255) }
        }
    }

    @Test fun rfcommCancellationOrUnsubscriptionCannotReleaseQueuedImageBytesOnTheSameAck() {
        for (command in listOf(2, 6, 0x5002, 0x5000)) with(RfcommCover()) {
            start()
            reply(command)
            tick()
            val after = flush()
            assertTrue(after.none { it[7].toInt() == 37 && it[10].toInt() != 2 })
            assertFalse(media.hasFileWork)
        }
    }

    @Test fun rfcommPauseResumesExactlyAfterLastSocketWriteEvenWhenEndIsQueued() {
        with(RfcommCover()) {
            fun content(bytes: ByteArray) = bytes.copyOfRange(11, bytes.lastIndex)
            val first = content(start())
            ack()
            tick()
            val second = content(flush().single())
            reply(3)
            tick()
            assertTrue(flush().isEmpty())
            tick()
            assertEquals(3, flush().single()[10].toInt())
            reply(1)
            tick()
            val end = flush().single()
            assertEquals(0x40, end[10].toInt())
            assertArrayEquals(image, first + second + content(end))
            reply(5)
            assertFalse(media.hasFileWork)
        }
    }

    @Test fun rfcommStopOrTrackChangeWithdrawsSetupEvenAfterMetadataHasStarted() {
        for (command in listOf(0x5000, 0x5002, 2, 6, 0)) with(RfcommCover()) {
            tick()
            val reference = flush().single()
            assertEquals(1, reference[7].toInt())
            val csm = Iap2Csm.Parser().offer(reference.copyOfRange(9, reference.lastIndex)).single()
            val item = Iap2Csm.parseParams(csm.body).single { it.id == 0 }
            file = Iap2Csm.parseParams(item.value).single { it.id == 26 }.value.single()
            if (command != 0) reply(command) else {
                state = state.copy(title = "two")
                ack()
            }
            assertTrue(flush().isEmpty())
            assertFalse(media.hasFileWork)
        }
    }

    @Test fun rfcommEarlyFileCommandsCannotCancelAnUnannouncedIdOrStartBeforeSetup() {
        with(RfcommCover()) {
            tick()
            file = 0x80.toByte()
            assertFalse(media.fileResponse(byteArrayOf(file, 2), now))
            assertEquals(1, flush().single()[7].toInt())
            reply(1)
            assertEquals(4, flush().single()[10].toInt())
            ack()
            tick()
            assertTrue(flush().isEmpty())
            reply(1)
            tick()
            assertEquals(0x80, flush().single()[10].toInt() and 255)
        }
    }

    @Test fun rfcommDeclinedSetupDoesNotRepeatFirstOnlyFieldsAlreadyWritten() {
        with(RfcommCover()) {
            fun fields(packet: ByteArray): List<Iap2Csm.Param> {
                val csm = Iap2Csm.Parser().offer(packet.copyOfRange(9, packet.lastIndex)).single()
                return Iap2Csm.parseParams(Iap2Csm.parseParams(csm.body).single { it.id == 0 }.value)
            }
            media.handle(Iap2Csm.Frame(0x5000, Iap2Csm.group(0, Iap2Csm.param(1, byteArrayOf()),
                Iap2Csm.param(26, byteArrayOf()), Iap2Csm.param(27, byteArrayOf()))))
            tick()
            val first = fields(flush().single())
            assertTrue(first.any { it.id == 27 })
            file = first.single { it.id == 26 }.value.single()
            reply(2)
            tick()
            assertEquals(listOf(1), fields(flush().single()).map { it.id })
        }
    }

    @Test fun rfcommOrderedPowerUpdateWinsTheWindowOverUnstartedArtwork() {
        with(RfcommCover()) {
            start()
            assertTrue(engine.queueBulkControl(Iap2Csm.encode(0xae01, Iap2Csm.u8(4, 1)),
                false, 0, { true }, ordered = true, rfcommStopMessageId = 0xae02))
            ack()
            val power = flush().single()
            assertEquals(1, power[7].toInt())
            assertEquals(0xae01, Iap2Csm.Parser().offer(power.copyOfRange(9, power.lastIndex)).single().messageId)
            reply(2)
            assertTrue(flush().isEmpty())
        }
    }

    @Test fun rfcommRejectedChunkDoesNotConsumeAnyOfItsOffset() {
        with(RfcommCover()) {
            tick()
            flush()
            ack()
            file = flush().single()[9]
            reply(1)
            // Fill seven of eight backlog slots behind another outstanding packet.
            repeat(8) { assertTrue(engine.sendControl(Iap2Csm.encode(0x4e09), now)) }
            last = take().single()[5].toInt() and 255
            assertEquals(7, engine.queuedControlPackets)
            tick()
            assertEquals(8, engine.queuedControlPackets)
            repeat(7) {
                engine.feed(packet(0x40, peer, last), ++now)
                last = take().single()[5].toInt() and 255
            }
            ack()
            val content = java.io.ByteArrayOutputStream()
            repeat(3) {
                val data = flush().single()
                content.write(data, 11, data.size - 12)
                ack()
                tick()
            }
            assertArrayEquals(image, content.toByteArray())
        }
    }

    @Test fun rfcommStoppedMetadataCannotStartAfterWindowReopens() {
        with(RfcommCover()) {
            assertTrue(engine.sendControl(Iap2Csm.encode(0x4e09), now))
            last = take().single()[5].toInt() and 255
            tick()
            assertTrue(flush().isEmpty())
            reply(0x5002)
            assertTrue(flush().isEmpty())
            assertFalse(media.hasFileWork)
            assertTrue(engine.sendControl(Iap2Csm.encode(0x4e09), now))
            assertEquals((last + 1) and 255, take().single()[5].toInt() and 255)
        }
    }
}
