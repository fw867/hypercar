package io.github.hypercar.iap2

import io.github.hypercar.session.T113Reconnect
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.ScheduledThreadPoolExecutor
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class PendingDialTimeoutTest {
    private val timer = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private val inline = Executor { it.run() }
    private fun fireDeadline() {
        // Simulate the executor dequeuing before running. A manually run future stays in the delay queue.
        val scheduled = timer.queue.single()
        check(timer.remove(scheduled))
        scheduled.run()
    }

    @After fun stopTimer() { timer.shutdownNow() }

    @Test fun socketAlreadyConnectedBeforePlatformCallReturns() {
        var connected = false
        PendingDialTimeout().connect(timer, inline, { connected }, { error("closed connected socket") }) {
            connected = true
            fireDeadline()
        }
    }

    @Test fun queuedCloseCannotRetireCompletedDial() {
        lateinit var close: Runnable
        PendingDialTimeout().connect(timer, Executor { close = it }, { false }, { error("late close") }) {
            fireDeadline()
        }
        close.run()
    }

    @Test fun inboundTakeoverAtExpiryClosesOnlyThePendingSocket() {
        val connections = RfcommConnections<Closeable>()
        var closes = 0
        val outbound = connections.register(Closeable { closes++ })
        connections.pending.set(outbound)
        val inbound = connections.register(Closeable { error("closed incoming socket") })
        val round = T113Reconnect.Round(1L, "car", 0L)
        assertTrue(round.beginDial(outbound.registration, 0L) { outbound.cancelSocket() })
        val failure = runCatching {
            PendingDialTimeout().connect(timer, inline, { false }, outbound::endIo) {
                fireDeadline()
                assertTrue(round.reserveInbound(inbound.registration, null))
                connections.admit(inbound)
                throw IOException("closed")
            }
        }.exceptionOrNull()
        assertTrue(failure is PendingDialTimeout.Expired)
        connections.forget(outbound)
        assertSame(inbound, connections.current.get())
        assertSame(inbound, connections.session.get())
        assertFalse(round.dialCurrent(outbound.registration))
        assertTrue(round.owns(inbound.registration))
        assertEquals(1, closes)
    }

    @Test fun ordinaryFailureKeepsCauseAndCancelsCleanup() {
        val original = IOException("failed")
        val failure = runCatching {
            PendingDialTimeout().connect(timer, inline, { false }, { error("unexpected abort") }) {
                throw original
            }
        }.exceptionOrNull()
        assertSame(original, failure)
        assertTrue(timer.queue.isEmpty())
    }

    @Test fun timeoutIsAnIoFailureEvenWhenConnectReturnsAndConsumesT113Budget() {
        val round = T113Reconnect.Round(1L, "car", 0L)
        for (registration in 1L..2L) {
            assertTrue(round.beginDial(registration, 0L))
            var closes = 0
            val error = runCatching {
                PendingDialTimeout().connect(timer, inline, { false }, { closes++ }) {
                    fireDeadline()
                    if (registration == 1L) throw IOException("closed")
                }
            }.exceptionOrNull()
            assertEquals(1, closes)
            assertTrue(error is PendingDialTimeout.Expired)
            round.connectFailed(registration)
            round.releaseDial(registration)
        }
        assertTrue(round.waitingInbound)
        assertFalse(round.canDial(30_000L))
    }
}
