package io.github.hypercar.iap2

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class BmwCaffProbeTest {
    @Test fun id6RetargetResetsTheSingleShotEvenWhenReturningToTheSameCar() {
        val rounds = Id6CaffProbeRounds(281)
        val first = checkNotNull(rounds.select(12))
        first.poll("A", 0, false)
        assertTrue(first.due("A", 3_000))
        assertSame(first, rounds.select(12))

        val next = checkNotNull(rounds.select(13))
        assertTrue(first.cancelled)
        assertFalse(next.due("B", 3_100))
        assertFalse(next.due("B", 6_099))
        assertTrue(next.due("B", 6_100))

        val returned = checkNotNull(rounds.select(14))
        assertTrue(next.cancelled)
        assertNull(rounds.select(13))
        assertFalse(returned.due("A", 6_200))
        assertTrue(returned.due("A", 9_200))
        assertTrue(rounds.close())
        assertTrue(returned.cancelled)
        assertNull(rounds.select(15))
    }

    private fun BmwCaffProbe.due(peer: String?, now: Long) = poll(peer, now, false) == BmwCaffProbe.Decision.DIAL
    private val wait = BmwCaffProbe.Decision.WAIT
    private val extended = BmwCaffProbe.Decision.ENTER_CTRL_GRACE
    private val dial = BmwCaffProbe.Decision.DIAL

    private fun readyProbe() = BmwCaffProbe(314).apply {
        assertEquals(wait, poll("BMW", 0, false))
        assertEquals(wait, poll("BMW", 2_999, false))
        assertEquals(dial, poll("BMW", 3_000, false))
    }

    @Test fun id6CachedCaffSkipsFetchButKeepsInboundGraceAndOneSocket() {
        val probe = readyProbe()
        val service = probe.resolveService(true, false, { true }, { true }) { error("unexpected fetch") }
        assertEquals(BmwCaffProbe.Service("present", "uuid-cache"), service)
        assertTrue(probe.recordSdp(service.result == "present"))
        assertTrue(probe.attach { })
        assertFalse(probe.attach { })
        assertEquals(wait, probe.poll(null, 4_000, false))
        assertEquals(wait, probe.poll("BMW", 15_000, false))
    }

    @Test fun id6AllowsDelayedBroadcastAndOnlyRechecksCacheOnTimeout() {
        for (result in listOf("present", "absent", "unknown", "not-started", "cancelled", "timeout")) {
            val probe = readyProbe()
            var reads = 0
            var fetches = 0
            val service = probe.resolveService(true, false, { true }, { ++reads == 2 }) { budget ->
                assertEquals(7_000L, budget)
                fetches++
                result
            }
            assertEquals(1, fetches)
            assertEquals(if (result == "timeout") 2 else 1, reads)
            assertEquals(if (result == "timeout") "uuid-cache-after-timeout" else "uuid-fetch", service.source)
            assertEquals(if (result == "timeout") "present" else result, service.result)
        }
    }

    @Test fun id6TimeoutWithoutCaffDoesNotDialOrRetry() {
        val probe = readyProbe()
        var reads = 0
        val service = probe.resolveService(true, false, { true }, { reads++; false }) { "timeout" }
        assertEquals(2, reads)
        assertEquals("timeout", service.result)
        assertFalse(probe.recordSdp(service.result == "present"))
        assertFalse(probe.attach { })
        assertEquals(wait, probe.poll("BMW", 30_000, false))
    }

    @Test fun inboundOrInviteWakesSdpAndWinsOverLateResults() {
        for (late in listOf("present", "timeout")) {
            val probe = readyProbe()
            var reads = 0
            val service = probe.resolveService(true, false, { true }, { reads++; false }) {
                probe.cancel()
                assertTrue(probe.sdpDone.await(0, TimeUnit.MILLISECONDS))
                late
            }
            assertEquals(1, reads)
            assertEquals("cancelled", service.result)
            assertFalse(probe.recordSdp(true))
            assertFalse(probe.attach { })
        }
    }

    @Test fun id6RechecksEligibilityAfterEitherCacheHit() {
        for (hit in 1..2) {
            var current = true
            var reads = 0
            val probe = readyProbe()
            val service = probe.resolveService(true, false, { current }, {
                current = ++reads != hit
                !current
            }) { "timeout" }
            assertEquals("cancelled", service.result)
            assertFalse(probe.recordSdp(service.result == "present"))
        }
    }

    @Test fun id85AndCompatibilityRetainTheirOwnCacheAndTimeoutRules() {
        val cached = readyProbe().resolveService(false, false, { true }, { true }) { error("cache hit") }
        assertEquals("uuid-cache", cached.source)
        for (compatibility in listOf(false, true)) {
            var reads = 0
            val service = readyProbe().resolveService(false, compatibility, { true }, { reads++; false }) {
                assertEquals(2_500L, it)
                "timeout"
            }
            assertEquals(if (compatibility) 0 else 1, reads)
            assertEquals("timeout", service.result)
        }
    }

    @Test fun lateExplicitId6TargetGetsItsOwnInboundWindowAndOnlyOneDial() {
        val probe = BmwCaffProbe(281)
        val bonded = setOf("FIRST", "TARGET")
        assertNull(BmwCaffProbe.target("bmw_id6", null, "FIRST", bonded, bonded))
        val peer = BmwCaffProbe.target("bmw_id6", "TARGET", "FIRST", bonded, bonded)
        assertEquals("TARGET", peer)
        assertEquals(wait, probe.poll(peer, 30_000, false))
        assertEquals(wait, probe.poll(peer, 32_999, false))
        assertEquals(dial, probe.poll(peer, 33_000, false))
        assertEquals(wait, probe.poll(peer, 60_000, false))
    }

    @Test fun compatibilityWaitsEightSecondsAndStopsAfterMissingSdp() {
        val probe = BmwCaffProbe(17, inboundGraceMs = 8_000L)
        assertEquals(wait, probe.poll("CAR", 0, false))
        assertEquals(wait, probe.poll("CAR", 7_999, false))
        assertEquals(dial, probe.poll("CAR", 8_000, false))
        assertFalse(probe.recordSdp(false))
        assertTrue(probe.finished)
        assertEquals(wait, probe.poll("CAR", 20_000, false))
    }

    @Test fun capturedCloseStaysWithDialAfterPromotion() {
        val probe = BmwCaffProbe(1)
        assertEquals(wait, probe.poll("BMW", 0, false))
        assertEquals(dial, probe.poll("BMW", BmwCaffProbe.NORMAL_GRACE_MS, false))
        assertTrue(probe.recordSdp(true))
        var closed = false
        val owners = RfcommConnections<java.io.Closeable>()
        val dialSocket = owners.register(java.io.Closeable { closed = true })
        assertTrue(probe.attach(dialSocket::cancelSocket))
        val stopOld = owners.captureClose()
        assertTrue(probe.promote())
        owners.admit(dialSocket)
        probe.cancel()
        stopOld.noteLocalStop()
        assertTrue(dialSocket.localStopRequested)
        assertFalse(closed)
        stopOld.close()
        assertTrue(closed)
    }

    @Test fun promotedCaffFirstPairReleasesTheOldOwnerWithoutRetiringAnEstablishedPeer() {
        for (established in listOf(false, true)) {
            val probe = BmwCaffProbe(1)
            val owners = RfcommConnections<java.io.Closeable>()
            val old = owners.register(java.io.Closeable {})
            val selection = RfcommCarSelection(1, "A")
            var current = selection
            assertEquals(wait, probe.poll("A", 0, false))
            assertEquals(dial, probe.poll("A", BmwCaffProbe.NORMAL_GRACE_MS, false))
            assertTrue(probe.recordSdp(true))
            assertTrue(probe.attach(old::cancelSocket))
            old.bindFirstPairTarget { selection.isCurrent(current) }
            assertTrue(probe.promote())
            owners.admit(old)
            if (established) assertTrue(owners.completeFirstPair(old.registration))

            current = RfcommCarSelection(2, "B")
            probe.cancel()
            assertFalse(old.localStopRequested)
            if (established) {
                assertNull(owners.retireSupersededFirstPair())
                assertSame(old, owners.session.get())
            } else {
                assertSame(old, owners.retireSupersededFirstPair())
                assertNull(owners.session.get())
                val replacement = owners.register(java.io.Closeable {})
                owners.admit(replacement)
                owners.forget(old)
                assertSame(replacement, owners.session.get())
            }
        }
    }

    @Test fun repeatedShortWindowsCannotRestartPreparedCtrlGrace() {
        val p = BmwCaffProbe(1)
        assertEquals(extended, p.poll("BMW", 0, true))
        assertEquals(wait, p.poll("BMW", 10_000, true))
        assertEquals(wait, p.poll(null, 11_000, true))
        assertEquals(extended, p.poll("BMW", 18_000, true))
        assertEquals(wait, p.poll("BMW", 20_999, true))
        assertFalse(p.attempted)
        assertEquals(dial, p.poll("BMW", 21_000, true))
        assertEquals(wait, p.poll("BMW", 60_000, false))
    }

    @Test fun reconnectStillGetsInboundGraceWhenCtrlBudgetIsNearlySpent() {
        val p = BmwCaffProbe(1)
        p.poll("BMW", 0, true)
        assertEquals(wait, p.poll(null, 14_000, true))
        assertEquals(wait, p.poll(null, 100_000, true))
        assertEquals(extended, p.poll("BMW", 200_000, true))
        assertEquals(wait, p.poll("BMW", 202_999, true))
        assertEquals(dial, p.poll("BMW", 203_000, true))
    }

    @Test fun preparedCtrlWhileOfflineLetsFirstClassicWindowDialAfterInboundGrace() {
        val p = BmwCaffProbe(1)
        assertEquals(wait, p.poll(null, 0, true))
        assertEquals(wait, p.poll(null, 20_000, true))
        assertFalse(p.attempted)
        assertEquals(extended, p.poll("BMW", 30_000, true))
        assertEquals(wait, p.poll("BMW", 32_999, true))
        assertEquals(dial, p.poll("BMW", 33_000, true))
    }

    @Test fun lostCtrlWhileOfflineRestartsItsPreparedGrace() {
        val p = BmwCaffProbe(1)
        p.poll(null, 0, true)
        p.poll(null, 20_000, false)
        assertEquals(extended, p.poll("BMW", 21_000, true))
        assertEquals(wait, p.poll("BMW", 24_000, true))
        assertEquals(wait, p.poll("BMW", 35_999, true))
        assertEquals(dial, p.poll("BMW", 36_000, true))
    }

    @Test fun differentCarCannotInheritPreparedCtrlGrace() {
        val p = BmwCaffProbe(1)
        p.poll("BMW1", 0, true)
        p.poll(null, 1_000, true)
        assertEquals(extended, p.poll("BMW2", 18_000, true))
        assertEquals(wait, p.poll("BMW2", 21_000, true))
        assertEquals(wait, p.poll("BMW2", 32_999, true))
        assertEquals(dial, p.poll("BMW2", 33_000, true))
    }

    @Test fun lostCtrlRestoresOrdinaryGraceAndNetworkChurnCannotStarvePersistentPeer() {
        val p = BmwCaffProbe(1)
        p.poll("BMW", 0, true)
        assertEquals(wait, p.poll("BMW", 5_000, false))
        assertEquals(wait, p.poll("BMW", 7_999, false))
        assertEquals(dial, p.poll("BMW", 8_000, false))
        val q = BmwCaffProbe(2)
        q.poll("BMW", 0, false)
        assertEquals(extended, q.poll("BMW", 2_999, true))
        assertEquals(wait, q.poll("BMW", 14_999, false))
        assertEquals(dial, q.poll("BMW", 15_000, true))
    }

    @Test fun realInviteOrInboundCancelsEvenBeforeExtendedGraceExpires() {
        val p = BmwCaffProbe(1)
        assertEquals(extended, p.poll("BMW", 0, true))
        p.cancel()
        assertEquals(wait, p.poll("BMW", 20_000, false))
        assertFalse(p.attempted)
    }
    @Test fun onlyAnAlreadyBondedId85TargetCanBeSelected() {
        val bonded = setOf("CAR", "BMW2", "HEADSET")
        val cars = setOf("CAR", "BMW2", "OLD")
        assertEquals("CAR", BmwCaffProbe.target("bmw_id85", "CAR", null, bonded, cars))
        assertEquals("BMW2", BmwCaffProbe.target("bmw_id85", null, "BMW2", bonded, cars))
        assertNull(BmwCaffProbe.target("bmw_id85", null, "HEADSET", bonded, cars))
        assertNull(BmwCaffProbe.target("bmw_id85", "OLD", null, bonded, cars))
        assertNull(BmwCaffProbe.target("bmw_id9", "CAR", null, bonded, cars))
    }

    @Test fun id6OnlyUsesAnExplicitlySelectedBondedDevice() {
        val bonded = setOf("CAR", "OTHER")
        assertEquals("CAR", BmwCaffProbe.target("bmw_id6", "car", "OTHER", bonded, setOf("CAR")))
        assertNull(BmwCaffProbe.target("bmw_id6", null, "CAR", bonded, setOf("CAR")))
        assertNull(BmwCaffProbe.target("bmw_id6", "MISSING", "CAR", bonded, setOf("CAR")))
    }
    @Test fun requiresContinuousClassicProfileAndOnlyQueriesOncePerAttempt() {
        val probe = BmwCaffProbe(4)
        assertFalse(probe.due(null, 0))
        assertFalse(probe.due("BMW", 1))
        assertFalse(probe.due(null, 2_000))
        assertFalse(probe.due("BMW", 3_000))
        assertFalse(probe.due("BMW", 5_999))
        assertTrue(probe.due("BMW", 6_000))
        assertFalse(probe.due("BMW", 20_000))
    }

    @Test fun inboundWinsDuringSdpAndDuringConnectOrHandover() {
        fun started() = BmwCaffProbe(1).also { it.due("BMW", 0); assertTrue(it.due("BMW", 3_000)) }
        val duringSdp = started()
        assertFalse(duringSdp.attach { fail() })
        duringSdp.cancel()
        assertFalse(duringSdp.recordSdp(true))
        assertFalse(duringSdp.attach { fail() })
        val absent = started()
        assertFalse(absent.recordSdp(false))
        assertFalse(absent.recordSdp(true))
        assertFalse(absent.attach { fail() })
        val connecting = started()
        var closes = 0
        assertTrue(connecting.recordSdp(true))
        assertTrue(connecting.attach { closes++ })
        assertFalse(connecting.attach { fail() })
        connecting.cancel()
        connecting.cancel()
        assertEquals(1, closes)
        assertFalse(connecting.promote())
        val connected = started()
        assertTrue(connected.recordSdp(true))
        assertTrue(connected.attach { fail("established session belongs to the existing handshake") })
        assertTrue(connected.promote())
        connected.cancel()
        assertFalse(connected.promote())
    }
}
