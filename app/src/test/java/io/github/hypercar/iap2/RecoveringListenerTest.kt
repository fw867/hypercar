package io.github.hypercar.iap2

import java.io.Closeable
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class RecoveringListenerTest {
    private class Resource : Closeable {
        var closed = false
        override fun close() { closed = true }
    }

    private class SdpGroup {
        val opened = mutableListOf<Int>()
        val servers = List(3) { mutableListOf<Resource>() }
        var opening: (Int) -> Unit = {}
        var accepting: (Resource) -> Resource = { Resource() }
        var withdraw: (Resource, Boolean) -> Unit = { _, _ -> }
        var failedAt: Int? = null
        val listeners = List(3) { index ->
            RecoveringListener<Resource, Resource>(
                ownerAlive = { true },
                open = {
                    opened.add(index)
                    opening(index)
                    Resource().also { servers[index].add(it) }
                },
                accept = { accepting(it) },
                onFailure = { _, _ -> fail("a retired server must not trigger listener recovery") },
                awaitRetry = { fail("unexpected retry") },
            )
        }

        init {
            listeners.forEach { checkNotNull(it.acceptNext()).close() }
            opened.clear()
        }

        fun publish(current: () -> Boolean = { true }) =
            listeners[0].refreshWithMarkers(listeners[1], listeners[2], current, withdraw) { index, _ -> failedAt = index }

        fun assertOriginalsKept() {
            assertTrue(listeners.all { it.isRegistered })
            for (group in servers) {
                assertFalse(group.first().closed)
                assertTrue(group.drop(1).all { it.closed })
            }
        }
    }

    @Test fun orderedSdpRefreshRetainsPendingAcceptsOnBothIap2Listeners() {
        for (index in listOf(0, 2)) {
            val g = SdpGroup()
            val inbound = Resource()
            g.opening = { assertTrue(g.servers.all { !it.first().closed }) }
            g.withdraw = { _, _ -> fail("must not poll a committed listener") }
            g.accepting = { server ->
                assertSame(g.servers[index].first(), server)
                assertTrue(g.publish())
                inbound
            }
            assertSame(inbound, g.listeners[index].acceptNext())
            assertFalse(inbound.closed)
            assertEquals(listOf(0, 1, 2), g.opened)
            assertTrue(g.servers.all { it.size == 2 && it.first().closed && !it.last().closed })
            g.accepting = { server ->
                assertTrue(g.servers.any { it.last() === server })
                Resource()
            }
            g.listeners.forEach {
                checkNotNull(it.acceptNext()).close()
                it.close()
            }
        }
    }

    @Test fun retiredAcceptErrorsResumeOnTheNewSdpGroupWithoutReopeningOrBackoff() {
        for (index in 0..2) {
            val g = SdpGroup()
            val old = g.servers[index].single()
            val incoming = Resource()
            g.accepting = { server ->
                if (server === old) {
                    assertTrue(g.publish())
                    throw IOException("retired")
                }
                assertSame(g.servers[index].last(), server)
                incoming
            }
            assertSame(incoming, g.listeners[index].acceptNext())
            assertEquals(listOf(0, 1, 2), g.opened)
            assertTrue(g.listeners.all { it.diagnostics.acceptFailures == 0 })
        }
    }

    @Test fun localSdpFailureAtAnyServiceRollsBackOnlyTheStagedServers() {
        for (stage in 0..2) {
            val g = SdpGroup()
            g.opening = { if (it == stage) throw IOException("duplicate uuid") }
            assertFalse(g.publish())
            assertEquals(stage, g.failedAt)
            assertEquals((0..stage).toList(), g.opened)
            g.assertOriginalsKept()
            // Exercise an actual accept on all original channels after the failure.
            for ((index, listener) in g.listeners.withIndex()) {
                val inbound = Resource()
                g.accepting = {
                    assertSame(g.servers[index].first(), it)
                    inbound
                }
                assertSame(inbound, listener.acceptNext())
                assertFalse(inbound.closed)
            }
            assertEquals((0..stage).toList(), g.opened)
        }
    }

    @Test fun withdrawingStagedIap2ChannelsCanDeliverAQueuedConnectionBeforeClose() {
        for (primary in listOf(true, false)) {
            val g = SdpGroup()
            val inbound = Resource()
            val drained = mutableListOf<Boolean>()
            var pendingCtrl = false
            g.opening = {
                if (it == 2) {
                    if (primary) throw IOException("Phone refused")
                    pendingCtrl = true
                }
            }
            var delivered: Resource? = null
            g.withdraw = { socket, cafe ->
                assertTrue(g.listeners.none { Thread.holdsLock(it) })
                assertFalse(socket.closed)
                val staged = g.servers[if (cafe) 0 else 2]
                assertEquals(2, staged.size)
                assertSame(staged.last(), socket)
                drained.add(cafe)
                if (primary == cafe) delivered = inbound
            }
            assertFalse(g.publish { !pendingCtrl })
            assertEquals(if (primary) listOf(true) else listOf(true, false), drained)
            g.assertOriginalsKept()
            assertSame(inbound, delivered)
            assertFalse(inbound.closed)
        }
    }

    @Test fun inboundCtrlOrSessionDuringAnyRegistrationPreemptsTheWholeRefresh() {
        for (event in listOf("inbound", "ctrl", "session")) for (stage in 0..2) {
            val g = SdpGroup()
            var pending: String? = null
            val gate = BmwCaffProbe.ReconnectCheck({ true }, { true }, true) { pending == "ctrl" }
            g.opening = { if (it == stage) pending = event }
            assertFalse(g.publish { gate.mayStart({ pending == "inbound" }) { pending != "session" } })
            assertNull(g.failedAt)
            assertEquals((0..stage).toList(), g.opened)
            g.assertOriginalsKept()
        }
    }

    @Test fun staleRegistrationCannotRetireTheNextRoundsListeners() {
        val g = SdpGroup()
        g.opening = { index ->
            if (index == 2) {
                g.opening = {}
                assertTrue(g.publish())
            }
        }
        assertFalse(g.publish())
        assertTrue(g.listeners.all { it.isRegistered })
        for ((index, group) in g.servers.withIndex()) {
            // The outer phone open completes after the inner publication.
            val live = if (index == 2) 1 else 2
            assertEquals(3, group.size)
            group.forEachIndexed { i, server -> assertEquals(i != live, server.closed) }
        }
    }

    @Test fun retiringAcceptDoesNotCloseOrDelayReplacement() {
        val old = Resource()
        val next = Resource()
        val incoming = Resource()
        val sockets = ArrayDeque(listOf(old, next))
        lateinit var listener: RecoveringListener<Resource, Resource>
        listener = RecoveringListener(
            ownerAlive = { true }, open = { sockets.removeFirst() },
            accept = {
                if (it === old) {
                    assertTrue(listener.refresh { true })
                    assertTrue(old.closed)
                    throw IOException("retired")
                }
                assertSame(next, it)
                incoming
            },
            onFailure = { _, _ -> fail() }, awaitRetry = { fail() },
        )
        assertSame(incoming, listener.acceptNext())
        assertFalse(next.closed)
        listener.close()
        assertTrue(next.closed)
    }

    @Test fun reportsRegistrationAndAcceptFailuresSeparately() {
        var opens = 0
        var accepts = 0
        val incoming = Resource()
        val failures = mutableListOf<RecoveringListener.FailureStage>()
        val loop = RecoveringListener(
            ownerAlive = { true },
            open = { if (++opens == 1) throw IOException("radio off") else Resource() },
            accept = { _: Resource -> if (++accepts == 1) throw IOException("stack restarted") else incoming },
            onFailure = { stage, _ -> failures += stage },
            awaitRetry = {},
        )
        loop.use {
            assertSame(incoming, it.acceptNext())
            incoming.close()
            assertEquals(listOf(RecoveringListener.FailureStage.REGISTER, RecoveringListener.FailureStage.ACCEPT), failures)
            val diagnostics = it.diagnostics
            assertEquals(2, diagnostics.registrations)
            assertEquals(1, diagnostics.registerFailures)
            assertEquals(1, diagnostics.acceptFailures)
            assertEquals(RecoveringListener.FailureStage.ACCEPT, diagnostics.lastFailure)
        }
    }

    @Test fun radioOffAtStartCanRecoverWithoutRestartingTheSession() {
        var attempts = 0
        var waits = 0
        val server = Resource()
        val incoming = Resource()
        val loop = RecoveringListener(
            ownerAlive = { true },
            open = { if (++attempts == 1) throw IOException("radio off") else server },
            accept = { _: Resource -> incoming },
            onFailure = { _, _ -> }, awaitRetry = { waits++ },
        )
        assertSame(incoming, loop.acceptNext())
        assertEquals(2, attempts)
        assertEquals(1, waits)
        assertFalse(incoming.closed)
        loop.close()
        assertTrue(server.closed)
    }

    @Test fun primaryIsPublishedBeforeStartingMarkerAndBeforeFirstAccept() {
        val events = mutableListOf<String>()
        lateinit var primary: RecoveringListener<Resource, Resource>
        primary = RecoveringListener(ownerAlive = { true }, open = { Resource() },
            onRegistered = { assertTrue(primary.isRegistered); events += "marker" },
            accept = { events += "accept"; Resource() }, onFailure = { _, _ -> }, awaitRetry = {})
        primary.acceptNext()
        primary.acceptNext()
        assertEquals(listOf("marker", "accept", "accept"), events)
        primary.close()
    }

    @Test fun failedAcceptClosesTheStaleListenerAndRegistersANewOne() {
        val stale = Resource()
        val replacement = Resource()
        val incoming = Resource()
        var opens = 0
        val loop = RecoveringListener(
            ownerAlive = { true }, open = { if (++opens == 1) stale else replacement },
            accept = { server -> if (server === stale) throw IOException("stack restarted") else incoming },
            onFailure = { _, _ -> }, awaitRetry = {},
        )
        assertSame(incoming, loop.acceptNext())
        assertTrue(stale.closed)
        assertFalse(replacement.closed)
        loop.close()
        assertTrue(replacement.closed)
    }

    @Test fun bluetoothServiceRuntimeFailureDoesNotExitTheAcceptLoop() {
        val stale = Resource()
        val replacement = Resource()
        val incoming = Resource()
        var opens = 0
        var retries = 0
        val loop = RecoveringListener(
            ownerAlive = { true },
            open = { if (++opens == 1) stale else replacement },
            accept = { server -> if (server === stale) throw IllegalStateException("Bluetooth service restarted") else incoming },
            onFailure = { _, _ -> assertTrue(stale.closed) },
            awaitRetry = { retries++ },
        )
        assertSame(incoming, loop.acceptNext())
        assertEquals(1, retries)
        assertFalse(replacement.closed)
        loop.close()
    }

    @Test fun failedPhoneMarkerReopensWhilePrimaryAndDiscoveryRemainRegistered() {
        val primary = Resource()
        val discovery = Resource()
        val stale = Resource()
        val recovered = Resource()
        var opens = 0
        var now = 0L
        val loop = RecoveringListener(
            ownerAlive = { true },
            open = {
                when (++opens) {
                    1 -> stale
                    2 -> throw IOException("registration unavailable")
                    else -> recovered
                }
            },
            accept = { server ->
                if (server === stale) throw IllegalStateException("Phone marker socket lost")
                Resource()
            },
            onFailure = { _, _ ->
                assertTrue(stale.closed)
                assertFalse(primary.closed)
                assertFalse(discovery.closed)
            },
            awaitRetry = { now += 5_000 },
            nowMillis = { now },
        )
        assertNotNull(loop.acceptNext())
        assertEquals(3, opens)
        assertEquals(1, loop.diagnostics.acceptFailures)
        assertEquals(1, loop.diagnostics.registerFailures)
        assertEquals(10_000L, loop.diagnostics.lastRecoveryMs)
        assertFalse(primary.closed)
        assertFalse(discovery.closed)
        loop.close()
    }

    @Test fun stoppingDuringRegistrationDoesNotLeakALateSocket() {
        val server = Resource()
        lateinit var loop: RecoveringListener<Resource, Resource>
        loop = RecoveringListener(
            ownerAlive = { true }, open = { loop.close(); server },
            accept = { fail("must not accept after stop"); Resource() },
            onFailure = { _, _ -> }, awaitRetry = {},
        )
        assertNull(loop.acceptNext())
        assertTrue(server.closed)
    }

    @Test fun aConnectionAcceptedAfterStopIsClosedAndNeverDelivered() {
        val server = Resource()
        val incoming = Resource()
        lateinit var loop: RecoveringListener<Resource, Resource>
        loop = RecoveringListener(
            ownerAlive = { true }, open = { server },
            accept = { loop.close(); incoming }, onFailure = { _, _ -> }, awaitRetry = {},
        )
        assertNull(loop.acceptNext())
        assertTrue(incoming.closed)
        assertTrue(server.closed)
    }

    @Test fun cancelledGenerationStopsRetryingAndDoesNotCloseAnotherGeneration() {
        var alive = true
        var attempts = 0
        val freshServer = Resource()
        val freshConnection = Resource()
        val old = RecoveringListener<Resource, Resource>(
            ownerAlive = { alive }, open = { attempts++; throw IOException("radio off") },
            accept = { Resource() }, onFailure = { _, _ -> }, awaitRetry = { alive = false },
        )
        assertNull(old.acceptNext())
        val fresh = RecoveringListener(
            ownerAlive = { true }, open = { freshServer }, accept = { _: Resource -> freshConnection },
            onFailure = { _, _ -> }, awaitRetry = {},
        )
        assertSame(freshConnection, fresh.acceptNext())
        old.close()
        assertFalse(freshServer.closed)
        assertEquals(1, attempts)
        fresh.close()
    }

    @Test fun optionalMarkerFailureAndStopLeavePrimaryListenerAvailable() {
        val primaryServer = Resource()
        val primary = RecoveringListener(
            ownerAlive = { true }, open = { primaryServer }, accept = { _: Resource -> Resource() },
            onFailure = { _, _ -> }, awaitRetry = {},
        )
        primary.acceptNext()
        var markerAlive = true
        val marker = RecoveringListener<Resource, Resource>(
            ownerAlive = { markerAlive }, open = { throw IOException("marker unavailable") },
            accept = { fail("failed marker must not deliver a connection"); Resource() },
            onFailure = { _, _ -> }, awaitRetry = { markerAlive = false },
        )
        assertNull(marker.acceptNext())
        marker.close()
        assertTrue(primary.isRegistered)
        assertFalse(primaryServer.closed)
        assertNotNull(primary.acceptNext())
        primary.close()
        assertTrue(primaryServer.closed)
    }

    @Test fun refreshReportsOpenFailureAndKeepsOriginalListenerRegistered() {
        val original = Resource()
        var opens = 0
        val listener = RecoveringListener(
            ownerAlive = { true },
            open = { if (++opens == 1) original else throw IOException("duplicate uuid") },
            accept = { _: Resource -> Resource() },
            onFailure = { _, _ -> },
            awaitRetry = {},
        )
        listener.acceptNext()
        var captured: IOException? = null
        assertFalse(listener.refresh({ true }) { captured = it })
        assertEquals("duplicate uuid", captured?.message)
        assertTrue(listener.isRegistered)
        assertFalse(original.closed)
        listener.close()
        assertTrue(original.closed)
    }
}
