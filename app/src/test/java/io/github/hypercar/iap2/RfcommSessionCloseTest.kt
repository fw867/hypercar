package io.github.hypercar.iap2

import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.io.IOException
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class RfcommSessionCloseTest {
    @Test fun t113QueuedEndpointsExpireOnAclLossEvenBeforeAnotherSocketIsAdmitted() {
        val gate = io.github.hypercar.session.T113Reconnect()
        val profile = io.github.hypercar.headunit.HeadUnitProfiles.LANTONDA_T113_ID
        gate.stopped(profile, "app_stop", "peer")
        gate.begin(profile, true, 4, 10)
        val round = gate.outbound("peer")!!
        val old = RfcommTransport(Closeable {})
        assertTrue(round.claimOutbound(old.registration))
        old.bindEndpointOwner { round.owns(old.registration) }
        old.restartEndpointSource()
        val queued = old.endpointSource
        assertTrue(queued.canPublish)
        gate.acl("peer", false, 20) { old.registration }
        assertFalse(queued.runIfCurrent { fail("retired hotspot credentials") })
        assertFalse(queued.canPublish)
        val next = RfcommTransport(Closeable {})
        val current = gate.outbound("peer")!!
        assertTrue(current.claimOutbound(next.registration))
        next.bindEndpointOwner { current.owns(next.registration) }
        gate.credentials(4, "peer", old.registration)
        assertSame(current, gate.outbound("peer"))
        gate.credentials(4, "peer", next.registration)
        assertTrue(next.endpointSource.canPublish)
    }

    @Test fun t113ReadAtEightSecondsProtectsSocketBeforeReaderAcquiresChannelLock() {
        val round = io.github.hypercar.session.T113Reconnect.Round(1, "peer", 0)
        val guard = io.github.hypercar.session.T113Reconnect.FirstByte(round)
        val lock = Any()
        val published = CountDownLatch(1)
        val processed = CountDownLatch(1)
        val reader: Thread
        synchronized(lock) {
            assertFalse(guard.expire(8000, 0))
            reader = thread(isDaemon = true) {
                guard.received()
                published.countDown()
                synchronized(lock) { processed.countDown() }
            }
            assertTrue(published.await(2, TimeUnit.SECONDS))
            assertFalse(guard.expire(8020, 0))
            assertFalse(guard.expire(90000, 0))
            assertEquals(1L, processed.count)
        }
        reader.join(2000)
        assertEquals(0L, processed.count)
    }

    @Test fun t113InboundCanTakeOverWhileSilentOutboundCloseIsBlocked() {
        val connections = RfcommConnections<Closeable>()
        val closing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val old = connections.register(Closeable { closing.countDown(); release.await() })
        val incoming = connections.register(Closeable {})
        val round = io.github.hypercar.session.T113Reconnect.Round(1, "peer", 0)
        assertTrue(round.claimOutbound(old.registration))
        connections.admit(old)
        val guard = io.github.hypercar.session.T113Reconnect.FirstByte(round)
        assertFalse(guard.expire(8000, 0))
        val closer = thread(isDaemon = true) {
            if (guard.expire(8020, 0)) old.endIo()
            round.silent(old.registration)
            connections.forget(old)
        }
        try {
            assertTrue(closing.await(2, TimeUnit.SECONDS))
            assertTrue(round.reserveInbound(incoming.registration, old.registration))
            old.revokeEndpointPublication()
            connections.forget(old)
            connections.admit(incoming)
            assertFalse(old.endpointSource.canPublish)
        } finally {
            release.countDown()
            closer.join(2000)
        }
        assertFalse(closer.isAlive)
        assertSame(incoming, connections.session.get())
        assertTrue(round.owns(incoming.registration))
        assertTrue(incoming.endpointSource.canPublish)
        assertFalse(incoming.socketClosed)
    }

    @Test fun aDialStaysCancellableUntilItsOwnSocketIsAdmitted() {
        val connections = RfcommConnections<Closeable>()
        val dial = connections.register(Closeable {})
        connections.pending.set(dial)
        val inbound = connections.register(Closeable {})

        connections.admit(inbound)
        assertSame(dial, connections.pending.get())
        connections.forget(inbound)

        connections.admit(dial)
        assertNull(connections.pending.get())
        assertSame(dial, connections.session.get())
    }

    @Test fun firstReadFailureIsVisibleBeforeSocketCloseReturnsAndSurvivesAnotherFailure() {
        lateinit var owner: RfcommTransport<Closeable>
        var duringClose: String? = null
        owner = RfcommTransport(Closeable {
            if (owner.endedByIo && !owner.socketClosed) duringClose = owner.ioFailure
            owner.finishIo(IOException("socket closed by reader"))
        })
        owner.readFailed(IOException("EOF")) {}
        assertEquals("EOF", duringClose)
        assertEquals("EOF", owner.ioFailure)
        assertTrue(owner.socketClosed)
    }

    @Test fun finishingTheWorkerCannotReleaseHandoffWhileSocketCloseStillBlocks() {
        val closing = CountDownLatch(1)
        val allowClose = CountDownLatch(1)
        val admitted = java.util.concurrent.atomic.AtomicInteger()
        val owner = RfcommTransport(Closeable { closing.countDown(); allowClose.await() })
        val closer = thread(isDaemon = true) { owner.endIo() }
        try {
            assertTrue(closing.await(2, TimeUnit.SECONDS))
            owner.finish()
            owner.finishWhenSocketClosed { admitted.incrementAndGet() }
            assertFalse(owner.socketClosed)
            assertEquals(0, admitted.get())
        } finally {
            allowClose.countDown()
            closer.join(2_000)
        }
        assertTrue(owner.socketClosed)
        assertEquals(1, admitted.get())
    }

    @Test fun cancellationCanMarkAnOwnerDuringMfiBookkeeping() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val owner = RfcommTransport(Closeable {})
        val writer = thread(isDaemon = true) {
            owner.commitMfi {
                entered.countDown()
                release.await()
            }
        }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            thread(isDaemon = true) {
                owner.noteLocalStop()
                stopped.countDown()
            }
            assertTrue(stopped.await(1, TimeUnit.SECONDS))
            assertTrue(owner.localStopRequested)
        } finally {
            release.countDown()
            writer.join(2000)
        }
    }

    @Test fun cancellationWhilePreparingTheOutputDoesNotWriteTheFirstReply() {
        val owner = RfcommTransport(Closeable {})
        val engine = Iap2LinkEngine()
        engine.start(0, passive = true)
        engine.feed(Iap2LinkEngine.MARKER, 1)
        assertThrows(java.io.InterruptedIOException::class.java) {
            owner.writeOutputFrom(engine) {
                owner.noteLocalStop()
                object : java.io.OutputStream() {
                    override fun write(byte: Int) { fail("cancelled Detect reached the socket") }
                }
            }
        }
    }

    @Test fun cancelledHandshakeCannotReplyToAnAlreadyBufferedDetect() {
        val owner = RfcommTransport(Closeable {})
        val engine = Iap2LinkEngine()
        engine.start(0, passive = true)
        engine.feed(Iap2LinkEngine.MARKER, 1)
        owner.noteLocalStop()
        assertThrows(java.io.InterruptedIOException::class.java) {
            owner.writeOutput(engine) { fail("Detect echo reached the cancelled socket") }
        }
    }

    @Test fun stopInterruptsAnInFlightDetectReply() {
        val writing = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val owner = RfcommTransport(Closeable { closed.countDown() })
        val engine = Iap2LinkEngine()
        engine.start(0, passive = true)
        engine.feed(Iap2LinkEngine.MARKER, 1)
        val writer = thread(isDaemon = true) {
            owner.writeOutput(engine) {
                writing.countDown()
                closed.await()
            }
        }
        try {
            assertTrue(writing.await(2, TimeUnit.SECONDS))
            owner.noteLocalStop()
            assertTrue(closed.await(2, TimeUnit.SECONDS))
        } finally {
            closed.countDown()
            writer.join(2000)
        }
    }

    @Test(timeout = 4_000) fun mfiFailureDeadlineIncludesWaitingForABlockedWriter() {
        val writing = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val owner = RfcommTransport(Closeable { closed.countDown() })
        val engine = Iap2LinkEngine()
        engine.start(0, passive = true)
        engine.feed(Iap2LinkEngine.MARKER, 1)
        val channelLock = Any()
        val writer = thread(isDaemon = true) {
            synchronized(channelLock) {
                owner.writeOutput(engine) {
                    writing.countDown()
                    closed.await()
                }
            }
        }
        try {
            assertTrue(writing.await(2, TimeUnit.SECONDS))
            assertFalse(owner.sendMfiFailure(Iap2Csm.encode(0xaa04), 100) { true })
            assertTrue(owner.socketClosed)
            assertTrue(owner.endedByIo)
            assertFalse(owner.localStopRequested)
        } finally {
            closed.countDown()
            writer.join(1_000)
        }
    }

    @Test(timeout = 4_000) fun expiredMfiFailureFromRetiredGenerationLeavesTheSocketOpen() {
        val owner = RfcommTransport(Closeable {})
        val checked = CountDownLatch(1)
        val current = java.util.concurrent.atomic.AtomicBoolean(true)
        val result = java.util.concurrent.FutureTask {
            owner.sendMfiFailure(Iap2Csm.encode(0xaa04), 200) {
                val belongs = current.get()
                checked.countDown()
                belongs
            }
        }
        thread(isDaemon = true) { result.run() }
        assertTrue(checked.await(1, TimeUnit.SECONDS))
        current.set(false)
        assertFalse(result.get(2, TimeUnit.SECONDS))
        assertFalse(owner.socketClosed)
    }

    @Test fun acceptBeforeWorkerLaunchBelongsToTheStopSnapshot() {
        val closed = mutableListOf<String>()
        val owners = RfcommConnections<Closeable>()
        val old = owners.register(Closeable { closed += "old" })
        val stop = owners.captureClose()
        val fresh = owners.register(Closeable { closed += "fresh" })
        stop.noteLocalStop()
        assertTrue(old.localStopRequested)
        assertFalse(fresh.localStopRequested)
        stop.close()
        assertEquals(listOf("old"), closed)
        // Replacing an active session must leave its pending replacement available.
        owners.captureClose(includeWaiting = false).close()
        assertFalse(fresh.localStopRequested)
        owners.captureClose().close()
        assertEquals(listOf("old", "fresh"), closed)
    }

    @Test fun stoppingInterruptsAnInFlightMfiWriteAndDeniesTheNext() {
        val writing = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val owner = RfcommTransport(Closeable { closed.countDown() })
        val writer = thread(isDaemon = true) {
            owner.writeMfi {
                writing.countDown()
                closed.await()
            }
        }
        try {
            assertTrue(writing.await(3, TimeUnit.SECONDS))
            val stop = thread(isDaemon = true) { owner.noteLocalStop() }
            assertTrue(closed.await(3, TimeUnit.SECONDS))
            stop.join(3000)
            writer.join(3000)
            assertFalse(writer.isAlive)
            assertThrows(java.io.InterruptedIOException::class.java) {
                owner.writeMfi { fail("MFi reached the socket after stop") }
            }
        } finally {
            closed.countDown()
        }
    }

    @Test fun socketInterruptsWriterBeforeChannelCloseAndReferencesStayPublished() {
        val writing = CountDownLatch(1)
        val socketClosed = CountDownLatch(1)
        val lock = Any()
        val socket = Closeable { socketClosed.countDown() }
        val owner = RfcommTransport(socket)
        val connections = RfcommConnections<Closeable>()
        connections.session.set(owner)
        connections.current.set(owner)
        var observedOwnership = false
        owner.channel = Closeable {
            synchronized(lock) {
                observedOwnership = connections.session.get() === owner && connections.current.get() === owner
            }
        }
        val writer = thread(isDaemon = true) {
            synchronized(lock) {
                writing.countDown()
                socketClosed.await()
            }
        }
        val finished = CountDownLatch(1)
        try {
            assertTrue(writing.await(3, TimeUnit.SECONDS))
            thread(isDaemon = true) {
                owner.finish()
                connections.forget(owner)
                finished.countDown()
            }
            assertTrue("teardown waited for the writer before closing its socket", finished.await(3, TimeUnit.SECONDS))
            assertTrue(observedOwnership)
            assertNull(connections.session.get())
            assertNull(connections.current.get())
        } finally {
            socketClosed.countDown()
            writer.join(3000)
        }
    }

    @Test fun lateWorkerOnlyClosesItsOwnResources() {
        val closed = mutableListOf<String>()
        val oldSocket = Closeable { closed += "old socket" }
        val oldChannel = Closeable { closed += "old channel" }
        val newSocket = Closeable { closed += "new socket" }
        val newChannel = Closeable { closed += "new channel" }
        val connections = RfcommConnections<Closeable>()
        val old = RfcommTransport(oldSocket).apply { channel = oldChannel }
        val replacement = RfcommTransport(newSocket).apply { channel = newChannel }
        connections.session.set(old)
        connections.current.set(old)
        val closeOld = connections.captureClose()
        connections.session.set(replacement)
        connections.current.set(replacement)
        closeOld.close()
        connections.forget(old)

        assertEquals(listOf("old socket", "old channel"), closed)
        assertSame(replacement, connections.session.get())
        assertSame(replacement, connections.current.get())
        assertFalse(replacement.isCancelled)
    }

    @Test fun lossDuringRfcommGapLeavesLaterInboundUntouched() {
        val connections = RfcommConnections<Closeable>()
        val loss = connections.captureClose()
        val inbound = RfcommTransport(Closeable { fail("later CarPlay connection was closed") })
        connections.session.set(inbound)
        loss.close()
        assertSame(inbound, connections.session.get())
        assertFalse(inbound.localStopRequested)
    }

    @Test fun readFailureInterruptsWriterBeforeTakingChannelLock() {
        val writing = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val lock = Any()
        val owner = RfcommTransport(Closeable { closed.countDown() })
        val writer = thread(isDaemon = true) {
            synchronized(lock) {
                writing.countDown()
                closed.await()
            }
        }
        val finished = CountDownLatch(1)
        val error = IOException("RFCOMM EOF")
        try {
            assertTrue(writing.await(3, TimeUnit.SECONDS))
            thread(isDaemon = true) {
                owner.readFailed(error) { cause ->
                    synchronized(lock) {
                        if (cause === error && !owner.isCancelled) finished.countDown()
                    }
                }
            }
            assertTrue(finished.await(3, TimeUnit.SECONDS))
        } finally {
            closed.countDown()
            writer.join(3000)
        }
    }

    @Test fun capturedDialIsMarkedCancelledBeforeSocketCloseEvenIfAdmittedLater() {
        val observed = mutableListOf<Boolean>()
        lateinit var old: RfcommTransport<Closeable>
        old = RfcommTransport(Closeable { observed += old.isCancelled })
        val connections = RfcommConnections<Closeable>()
        connections.pending.set(old)
        val stop = connections.captureClose()
        connections.pending.set(null)
        connections.session.set(old)
        val next = RfcommTransport(Closeable { fail("new pending socket was closed") })
        connections.pending.set(next)
        stop.noteLocalStop()
        assertTrue(old.localStopRequested)
        assertTrue(observed.isEmpty())
        assertFalse(next.localStopRequested)
        stop.close()
        assertEquals(listOf(true), observed)
        assertNull(connections.session.get())
        assertSame(next, connections.pending.get())
    }

    @Test fun gracefulStopAttributesSubsequentEofWithoutClosingTheSocketEarly() {
        var closed = false
        val owner = RfcommTransport(Closeable { closed = true })
        owner.noteLocalStop()
        assertTrue(owner.localStopRequested)
        assertFalse(owner.isCancelled)
        assertFalse(closed)
        owner.readFailed(IOException("EOF after TEARDOWN")) {
            assertTrue(closed)
            assertTrue(owner.isCancelled)
        }
    }

    @Test fun lateLocalStopDoesNotRelabelAnEarlierPeerDisconnect() {
        val owner = RfcommTransport(Closeable {})
        owner.endIo()
        owner.close()
        assertFalse(owner.localStopRequested)
        assertFalse(owner.isCancelled)
    }
}
