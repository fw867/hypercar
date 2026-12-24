package io.github.hypercar.session

import io.github.hypercar.iap2.CarPlayEndpoint
import io.github.hypercar.iap2.Iap2EndpointGeneration
import io.github.hypercar.iap2.Iap2LinkChannel
import io.github.hypercar.net.AirplayServiceProbe
import io.github.hypercar.net.CtrlInvitation
import io.github.hypercar.net.CtrlInvitationInbox
import java.net.ServerSocket
import java.net.Socket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AirplayEndpointConnectorTest {
    @Test fun mhi2qPortlessInvitePreservesFallbackAndOpenSocket() = runTest {
        val routes = listOf(5000, 7000).map { AirplayTarget(v4, it) }
        val hints = AirplayEndpointHints(5000)
        val opened = mutableListOf<Int>()
        var clock = 0L
        val connector = AirplayEndpointConnector(current = { true }, now = { clock },
            open = { opened += it.port; it.port.takeIf { port -> port == 7000 } },
            close = { fail("closed the fallback socket") }, invalidate = {},
            updates = { connected ->
                listOfNotNull(hints.invitation(Any(), v4, connected, connected ?: routes.first()))
            }, discover = { emptyList() }, pause = { clock += 400 })
        assertEquals(7000, connector.connect(routes, 8000, oncePerRoute = true)?.socket)
        assertEquals(listOf(5000, 7000), opened)
    }

    @Test fun mhi2qDeduplicatesDiscoveryButAcceptsPortChangesAndReconnects() = runTest {
        val ports = mutableListOf<Int>()
        var clock = 0L
        val connector = AirplayEndpointConnector<Int>(current = { true }, now = { clock },
            open = { ports += it.port; null }, close = {}, invalidate = {},
            updates = { emptyList() }, discover = {
                listOf(5000,7000,7123).map { AirplayTarget(v4, it, 212) }
            }, pause = { clock += 400 }, networkHandle = 212)
        repeat(2) {
            assertNull(connector.connect(listOf(5000,7000).map { AirplayTarget(v4, it) }, 1600, oncePerRoute = true))
        }
        assertEquals(listOf(5000,7000,7123,5000,7000,7123), ports)
    }

    @Test fun otherProfilesStillRetryWhileReceiverStarts() = runTest {
        var clock = 0L
        var opens = 0
        val connector = AirplayEndpointConnector(current = { true }, now = { clock },
            open = { if (++opens == 2) 7 else null }, close = {}, invalidate = {},
            updates = { emptyList() }, discover = { emptyList() }, pause = { clock += 400 })
        assertEquals(7, connector.connect(listOf(AirplayTarget(v4, 7000)), 1600)?.socket)
        assertEquals(2, opens)
    }

    private val v4 = "10.173.189.1"
    private val v6 = "fd30:e08e:c0e1:3103::1"
    private val service = AirplayServiceProbe.Endpoint(v4, 7000, "carplay._airplay._tcp.local", null,
        "vw-infotainment.local", listOf(v4, v6), dualStackAddresses = listOf(v4, v6))

    private fun report(host: String, port: Int, source: Iap2EndpointGeneration) =
        CarPlayEndpoint(null, null, port, null, null, null, listOf(host), null,
            requiresBoundAirplayRoute = true, sourceGeneration = source)
            .verifiedAirplayEndpoint(null, 212) { true }!!

    @Test fun reportAtIpv6FailureSurvivesUntilBrowseAndNewerPortWins() {
        val source = Iap2EndpointGeneration()
        val failed = AirplayTarget(v6, 7000)
        for (host in listOf(v4, v6)) {
            val first = report(host, 7000, source)
            val pending = java.util.concurrent.atomic.AtomicReference<CarPlayEndpoint?>(first)
            assertNull(pending.reportForAirplayDial(false, v6, failed))
            assertSame(first, pending.get())
            val moved = report(host, 7100, source)
            pending.set(moved)
            if (host == v4) assertNull(pending.reportForAirplayDial(false, v6, failed))
            assertSame(moved, pending.reportForAirplayDial(false, if (host == v4) null else v6, failed))
            assertNull(pending.get())
        }
    }

    @Test fun newerIpv6PortAfterFailedIpv4PortSupersedesOldDiscovery() = runTest {
        val source = Iap2EndpointGeneration()
        val hints = AirplayEndpointHints()
        val proof = DualStackAirplayService.verified(service, 212) { true }!!
        var next: CarPlayEndpoint? = null
        var clock = 0L
        val ports = mutableListOf<Int>()
        val connector = AirplayEndpointConnector(current = { true }, now = { clock },
            open = {
                ports += it.port
                clock += 50
                if (it.port == 7100) next = report(v6, 7200, source)
                34.takeIf { _ -> it.port == 7200 }
            }, close = { fail() }, invalidate = {},
            updates = {
                val late = next?.reportedAirplayTarget(212, v6, hints.preferredRoute(it, false))
                next = null
                listOfNotNull(late?.let(hints::advertised))
            },
            discover = {
                next = report(v4, 7100, source)
                hints.retryAfterIpv6Failure(AirplayTarget(v6, 7000), v6, 212, proof)
            }, pause = { clock += 400 }, networkHandle = 212)
        assertEquals(34, connector.connect(listOf(AirplayTarget(v6, 7000)), 1600)?.socket)
        assertEquals(listOf(7000, 7100, 7200), ports)
    }

    @Test fun originalSrvAfterRefusalKeepsProofForNextIpv4PortReport() {
        val hints = AirplayEndpointHints()
        val proof = DualStackAirplayService.verified(service, 212) { true }!!
        val fallback = hints.retryAfterIpv6Failure(AirplayTarget(v6, 7000), v6, 212, proof).single()
        hints.advertised(AirplayTarget(v6, 7000, 212))
        val preferred = hints.preferredRoute(null, false)
        assertSame(fallback, preferred)
        val moved = report(v4, 7100, Iap2EndpointGeneration()).reportedAirplayTarget(212, v6, preferred)!!
        hints.advertised(moved)
        hints.advertised(AirplayTarget(v6, 7000, 212))
        assertSame(moved, hints.invitation(Any(), v6))
    }

    @Test fun newIpv6OnlyPortRefusedDoesNotRepeatOnCtrlOrOldSrv() = runTest {
        val hints = AirplayEndpointHints()
        val proof = DualStackAirplayService.verified(service, 212) { true }!!
        val source = Iap2EndpointGeneration()
        var clock = 0L
        val opened = mutableListOf<Pair<String, Int>>()
        var next: CarPlayEndpoint? = null
        val connector = AirplayEndpointConnector<Int>(current = { true }, now = { clock },
            open = { target ->
                opened += target.host to target.port
                if (opened.size == 2) next = report(v6, 7100, source)
                clock += 100
                null
            }, close = { fail() }, invalidate = {},
            updates = {
                val late = next?.reportedAirplayTarget(212, v6, hints.preferredRoute(it, false))
                next = null
                listOfNotNull(late?.let(hints::advertised) ?: hints.invitation(Any(), v6, it))
            },
            discover = {
                if (opened.size == 1) hints.retryAfterIpv6Failure(AirplayTarget(v6, 7000), v6, 212, proof)
                else listOf(hints.advertised(AirplayTarget(v6, 7000, 212)))
            }, pause = { clock += 400 }, networkHandle = 212)
        assertNull(connector.connect(listOf(AirplayTarget(v6, 7000)), 1600))
        assertEquals(listOf(v6 to 7000, v4 to 7000, v6 to 7100), opened)
    }

    @Test fun finalClaimAdoptsSamePortOrClosesOldFdBeforeSwitchingPorts() = runTest {
        for (host in listOf(v4, v6)) for (port in listOf(7000, 7100)) {
            val source = Iap2EndpointGeneration()
            val proof = DualStackAirplayService.verified(service, 212) { true }!!
            val fallback = proof.fallback(AirplayTarget(v6, 7000), v6, 212)!!
            val events = mutableListOf<String>()
            var latest: CarPlayEndpoint? = null
            var owned: AirplayTarget? = null
            suspend fun transfer(fd: Int, target: AirplayTarget) {
                var checked = target
                handOffControlSocket(Mutex(), Any(), closeUnclaimed = { events += "close $fd" },
                    checkCurrent = {
                        val late = latest?.reportedAirplayTarget(212, v6, checked.takeIf { it.dualStack != null })
                        checked = checked.confirmAirplayHandoff(v6, late)
                    }, prepare = { latest = report(host, port, source) },
                    start = { _, claim -> claim { events += "claim $fd"; owned = checked } })
            }
            try {
                transfer(31, fallback)
            } catch (change: AirplayPortChanged) {
                events += "dial ${change.route.host}:${change.route.port}"
                transfer(32, change.route)
            }
            assertEquals(if (port == 7000) listOf("claim 31") else
                listOf("close 31", "dial $host:7100", "claim 32"), events)
            assertSame(source, owned!!.sourceGeneration)
        }
    }

    @Test fun newPortReportDuringBrowseDoesNotRestartTheSameDialOnRefusal() = runTest {
        val hints = AirplayEndpointHints()
        val source = Iap2EndpointGeneration()
        val proof = DualStackAirplayService.verified(service, 212) { true }!!
        val opened = mutableListOf<Int>()
        var clock = 0L
        var next: CarPlayEndpoint? = null
        val connector = AirplayEndpointConnector<Int>(current = { true }, now = { clock },
            open = { opened += it.port; clock += 100; null }, close = { fail() }, invalidate = {},
            updates = {
                val late = next?.reportedAirplayTarget(212, v6, hints.preferredRoute(it, false))
                next = null
                listOfNotNull(late?.let(hints::advertised))
            },
            discover = {
                next = report(v4, 7100, source)
                hints.retryAfterIpv6Failure(AirplayTarget(v6, 7000), v6, 212, proof)
            }, pause = { clock += 400 }, networkHandle = 212)
        assertNull(connector.connect(listOf(AirplayTarget(v6, 7000)), 1800))
        assertEquals(listOf(7000, 7100), opened)
    }

    @Test fun duplicateCtrlAnd4301BeforeOrDuringFallbackSelectOneVerifiedRoute() = runTest {
        for (duringOpen in listOf(false, true)) for (host in listOf(v4, v6)) for (port in listOf(7000, 7100)) {
            val hints = AirplayEndpointHints()
            val source = Iap2EndpointGeneration()
            val opened = mutableListOf<Pair<String, Int>>()
            val closed = mutableListOf<Int>()
            var clock = 0L
            var update: CarPlayEndpoint? = null
            var invite = Any()
            fun simultaneous() {
                update = report(host, port, source)
                invite = Any()
            }
            val connector = AirplayEndpointConnector(current = { true }, now = { clock },
                open = { target ->
                    opened += target.host to target.port
                    clock += 100
                    if (duringOpen && opened.size == 2) simultaneous()
                    if (opened.size == 1) null else opened.size
                }, close = { closed += it }, invalidate = {},
                updates = { connected ->
                    val late = update?.reportedAirplayTarget(212, v6, hints.preferredRoute(connected, false))
                    update = null
                    val ctrl = hints.invitation(invite, v6, connected)
                    listOfNotNull(late?.let(hints::advertised) ?: ctrl)
                },
                discover = {
                    if (!duringOpen) simultaneous()
                    hints.retryAfterIpv6Failure(AirplayTarget(v6, 7000), v6, 212,
                        DualStackAirplayService.verified(service, 212) { true })
                }, pause = { clock += 400 }, networkHandle = 212)
            val result = connector.connect(listOf(AirplayTarget(v6, 7000)), 2000)!!
            val expected = buildList {
                add(v6 to 7000)
                if (duringOpen && port != 7000) add(v4 to 7000)
                add((if (port == 7000) v4 else host) to port)
            }
            assertEquals("duringOpen=$duringOpen host=$host port=$port", expected, opened)
            assertEquals(if (expected.size == 3) listOf(2) else emptyList(), closed)
            assertSame(source, result.target.sourceGeneration)
            result.target.confirmAirplayHandoff(v6, null)
            assertEquals(result.target, hints.invitation(Any(), v6, result.target))
        }
    }

    @Test fun exhaustedFallbackDoesNotRedialWhen4301AddsGenerationButAcceptsChangedPort() = runTest {
        val hints = AirplayEndpointHints()
        val source = Iap2EndpointGeneration()
        var clock = 0L
        var next: AirplayTarget? = null
        val opened = mutableListOf<Pair<String, Int>>()
        val connector = AirplayEndpointConnector(current = { true }, now = { clock },
            open = { target ->
                opened += target.host to target.port
                clock += 100
                if (opened.size == 2) next = AirplayTarget(v4, 7000, 212, source)
                3.takeIf { target.port == 7100 }
            }, close = { fail() }, invalidate = {}, updates = { listOfNotNull(next.also { next = null }) },
            discover = {
                hints.retryAfterIpv6Failure(AirplayTarget(v6, 7000), v6, 212,
                    DualStackAirplayService.verified(service, 212) { true })
            }, pause = { clock += 400; next = AirplayTarget(v4, 7100, 212, source) }, networkHandle = 212)
        assertEquals(3, connector.connect(listOf(AirplayTarget(v6, 7000)), 2000)?.socket)
        assertEquals(listOf(v6 to 7000, v4 to 7000, v4 to 7100), opened)
    }

    @Test fun ordinaryDualStackBrowseWithoutCtrlStillRetriesStartingReceiver() = runTest {
        val proof = DualStackAirplayService.verified(service, 212) { true }!!
        val opened = mutableListOf<String>()
        var clock = 0L
        val connector = AirplayEndpointConnector(current = { true }, now = { clock },
            open = { target -> opened += target.host; 46.takeIf { clock >= 400 } },
            close = { fail() }, invalidate = {}, updates = { emptyList() },
            discover = { emptyList() }, pause = { clock += 400 }, networkHandle = 212)
        val result = connector.connect(listOf(AirplayTarget(v4, 7000, 212, dualStack = proof),
            AirplayTarget(v6, 7000, 212)), 1200)
        assertEquals(listOf(v4, v6, v4), opened)
        assertEquals(46, result?.socket)
    }

    @Test fun retiredBrowseNeverRunsRouteChecksAgainstTheNextSession() = runTest {
        var active = true
        val proof = DualStackAirplayService.verified(service, 212) { true }!!
        val connector = AirplayEndpointConnector<Int>(current = { active }, now = { 0L },
            open = { null }, close = { fail() }, invalidate = {}, updates = { emptyList() },
            discover = {
                active = false
                listOf(AirplayTarget(v4, 7000, 212, dualStack = proof))
            }, pause = { fail() }, networkHandle = 212, allowTarget = { assertTrue(active); true })
        try {
            connector.connect(listOf(AirplayTarget(v6, 7000)), 8000)
            fail("must cancel")
        } catch (_: CancellationException) {}
    }

    @Test fun ctrlAckBetweenConnectAndNativeClaimCannotRetireProvenSocket() = runTest {
        val proof = DualStackAirplayService.verified(service, 212) { true }!!
        val target = AirplayTarget(v4, 7000, 212, dualStack = proof)
        val dial = AudiBoundDiscovery.Dial(target)
        assertFalse(dial.allowsCtrl(null))
        assertTrue(dial.begin(target))
        val closed = mutableListOf<Int>()
        var verifiedHost: String? = null
        val adopted = handOffControlSocket(Mutex(), Any(), closeUnclaimed = { closed += 45 },
            checkCurrent = { assertTrue(dial.allowsCtrl(verifiedHost)) },
            prepare = { verifiedHost = v6 }, start = { _, claim -> claim { 45 } })
        assertEquals(45, adopted)
        assertTrue(closed.isEmpty())
        assertFalse(dial.allowsCtrl("fd30::2"))
    }

    @Test fun ctrlWithoutPortKeepsNonDefaultVerifiedSrvIfOnlyIpv4WasQueued() {
        val proof = DualStackAirplayService.verified(service.copy(port = 7100), 212) { true }!!
        val target = AirplayTarget(v4, 7100, 212, dualStack = proof)
        val hints = AirplayEndpointHints()
        hints.advertised(target)
        assertEquals(target, hints.invitation(Any(), v6, target))
        val updated = hints.advertised(AirplayTarget(v6, 7200, 212))
        assertEquals(updated, hints.invitation(Any(), v6, target))
    }

    @Test fun failedProactiveIpv4ThenItsIpv6AliasDoNotRestartThePair() = runTest {
        val proof = DualStackAirplayService.verified(service, 212) { true }!!
        val hints = AirplayEndpointHints()
        var clock = 0L
        val opened = mutableListOf<AirplayTarget>()
        val connector = AirplayEndpointConnector<Int>(current = { true }, now = { clock },
            open = { opened += it; clock += 100; null },
            close = { fail() }, invalidate = {}, updates = { emptyList() },
            discover = { hints.retryAfterIpv6Failure(opened.last(), v6, 212, proof) },
            pause = { clock += 400 }, networkHandle = 212)
        assertNull(connector.connect(listOf(AirplayTarget(v4, 7000, 212, dualStack = proof),
            AirplayTarget(v6, 7000, 212)), 1800))
        assertEquals(listOf(v4, v6), opened.map { it.host })
    }

    @Test fun repeatedCtrlDuringRediscoveryDoesNotPreemptVerifiedIpv4Retry() = runTest {
        val hints = AirplayEndpointHints()
        var invite = Any()
        var clock = 0L
        val opened = mutableListOf<AirplayTarget>()
        val connector = AirplayEndpointConnector(current = { true }, now = { clock },
            open = { target -> opened += target; clock += 100; if (target.host == v4) 42 else null },
            close = { fail() }, invalidate = {},
            updates = { connected -> listOfNotNull(hints.invitation(invite, v6, connected)) },
            discover = {
                invite = Any()
                val proof = DualStackAirplayService.verified(service, 212) { true }
                hints.retryAfterIpv6Failure(opened.last(), v6, 212, proof)
            }, pause = { clock += 400 }, networkHandle = 212)
        val result = connector.connect(listOf(AirplayTarget(v6, 7000)), 2000)
        assertEquals(listOf(v6, v4), opened.map { it.host })
        assertEquals(42, result?.socket)
    }

    @Test fun exhaustedDualStackPairWaitsForNewPortWithoutRepeatingEitherDial() = runTest {
        val hints = AirplayEndpointHints()
        var clock = 0L
        val opened = mutableListOf<AirplayTarget>()
        var report: AirplayTarget? = null
        val connector = AirplayEndpointConnector(current = { true }, now = { clock },
            open = { target -> opened += target; clock += 100; if (target.port == 7100) 43 else null },
            close = { fail() }, invalidate = {},
            updates = { listOfNotNull(report.also { report = null }) },
            discover = {
                val proof = DualStackAirplayService.verified(service, 212) { true }
                hints.retryAfterIpv6Failure(opened.last(), v6, 212, proof)
            }, pause = { clock += 400; if (clock >= 900) report = AirplayTarget(v6, 7100, 212) },
            networkHandle = 212)
        val result = connector.connect(listOf(AirplayTarget(v6, 7000)), 2000)
        assertEquals(listOf(v6 to 7000, v4 to 7000, v6 to 7100), opened.map { it.host to it.port })
        assertEquals(43, result?.socket)
    }

    @Test fun matchingCtrlAtDeadlineKeepsAlreadyConnectedDiscoverySocket() = runTest {
        val proof = DualStackAirplayService.verified(service, 212) { true }!!
        val target = AirplayTarget(v4, 7000, 212, dualStack = proof)
        val hints = AirplayEndpointHints()
        val closed = mutableListOf<Int>()
        var clock = 0L
        val connector = AirplayEndpointConnector(current = { true }, now = { clock },
            open = { clock = 8000; 44 }, close = { closed += it }, invalidate = {},
            updates = { connected -> listOfNotNull(connected?.let { hints.invitation(Any(), v6, it) }) },
            discover = { error("unexpected query") }, pause = { fail() }, networkHandle = 212)
        assertEquals(44, connector.connect(listOf(target), 8000)?.socket)
        assertTrue(closed.isEmpty())
    }

    @Test fun pendingIpv6CtrlNeedsCompletedAckAndCurrentLocalAddress() {
        val proof = DualStackAirplayService.verified(service, 212) { true }!!
        val target = AirplayTarget(v4, 7000, 212, dualStack = proof)
        val inbox = CtrlInvitationInbox<Long, String, CtrlInvitation<Long>>(
            clockMillis = { 100L }, valueIsCurrent = { it.isOn(it.network) },
        ) { _, _ -> }
        val epoch = inbox.select(212L)!!
        inbox.addresses(epoch, setOf("local"))
        val invite = CtrlInvitation(v6, 100L, epoch, "car")
        fun matches() = inbox.pendingRoute()?.let { target.acceptsCtrlRoute(it.host, "car", it.receiverId) } == true
        for (address in listOf("unrelated", "local")) {
            val receipt = inbox.accept(epoch)!!
            assertTrue(inbox.beginAcknowledgement(receipt))
            assertFalse(matches())
            inbox.acknowledge(receipt, address, invite)
            assertEquals(address == "local", matches())
        }
        assertNull(inbox.latest.get())
        inbox.select(213L)
        assertFalse(matches())
    }

    @Test fun lateIpv6CtrlKeepsConnectedIpv4OnSameSrvThroughBothHandoffChecks() = runTest {
        val proof = DualStackAirplayService.verified(service, 212) { true }!!
        val hints = AirplayEndpointHints()
        val ipv4 = hints.advertised(AirplayTarget(v4, 7000, 212, dualStack = proof))
        val ipv6 = hints.advertised(AirplayTarget(v6, 7000, 212))
        val opened = mutableListOf<AirplayTarget>()
        var invite: Any? = null
        val connector = AirplayEndpointConnector(current = { true }, now = { 0L },
            open = { target -> opened += target; invite = Any(); 191 },
            close = { fail("closed fd $it") }, invalidate = { fail() },
            updates = { connected -> listOfNotNull(invite?.let { hints.invitation(it, v6, connected) }) },
            discover = { error("unexpected second browse") }, pause = { fail() }, networkHandle = 212)
        val connected = connector.connect(listOf(ipv4, ipv6), 8000)!!
        assertEquals(listOf(ipv4), opened)
        assertEquals(191, connected.socket)
        var current = connected.target
        var checks = 0
        val transferred = handOffControlSocket(Mutex(), Any(), closeUnclaimed = { fail() },
            checkCurrent = { checks++; current = current.confirmAirplayHandoff(v6, null) },
            prepare = { Unit }, start = { _, claim -> claim { assertEquals(ipv4, current); connected.socket } })
        assertEquals(191, transferred)
        assertEquals(2, checks)
    }

    @Test fun failedIpv6InviteRetriesVerifiedIpv4FirstWithinOriginalWindow() = runTest {
        val ipv6 = AirplayTarget(v6, 7000)
        val opened = mutableListOf<AirplayTarget>()
        var clock = 0L
        val connector = AirplayEndpointConnector(current = { true }, now = { clock },
            open = { target -> opened += target; clock += 1000; if (target.host == v4) 82 else null },
            close = { fail() }, invalidate = {}, updates = { emptyList() },
            discover = {
                val proof = DualStackAirplayService.verified(service, 212) { true }!!
                AirplayEndpointHints().retryAfterIpv6Failure(opened.last(), v6, 212, proof)
            }, pause = { clock += 400 }, networkHandle = 212)
        val result = connector.connect(listOf(ipv6), 8000)!!
        assertEquals(listOf(v6, v4), opened.map { it.host })
        assertEquals(82, result.socket)
        assertEquals(212L, result.target.verifiedNetworkHandle)
        assertTrue(result.target.confirmsDualStackInvite("fd30:e08e:c0e1:3103:0:0:0:1"))
    }

    @Test fun aliasDoesNotOverrideNetworkPortOrExplicitIap2Route() {
        val proof = DualStackAirplayService.verified(service, 212) { true }!!
        val failed = AirplayTarget(v6, 7000, 212)
        val ipv4 = proof.fallback(failed, v6, 212)!!
        assertNull(DualStackAirplayService.verified(service, 212) { it != v4 })
        assertNull(DualStackAirplayService.verified(service, 212) { it != v6 })
        assertNull(DualStackAirplayService.verified(service.copy(dualStackAddresses = emptyList()), 212) { true })
        assertNull(proof.fallback(failed.copy(port = 7001), v6, 212))
        assertNull(proof.fallback(failed.copy(verifiedNetworkHandle = 213), v6, 212))
        assertNull(proof.fallback(failed, v6, 213))
        assertNull(proof.fallback(failed, "fd30::2", 212))
        assertFalse(ipv4.copy(verifiedNetworkHandle = 213).confirmsDualStackInvite(v6))
        assertFalse(ipv4.copy(port = 7001).confirmsDualStackInvite(v6))
        assertFalse(ipv4.sameRoute(failed))
        val hints = AirplayEndpointHints()
        assertTrue(hints.retryAfterIpv6Failure(failed, v6, 212, null).isEmpty())
        assertTrue(hints.retryAfterIpv6Failure(failed, v6, 213, proof).isEmpty())
        val alternateNetwork = hints.advertised(failed.copy(verifiedNetworkHandle = 213))
        assertEquals(alternateNetwork, hints.invitation(Any(), v6, ipv4))
        assertFalse(ipv4.acceptsCtrlRoute(v6, "receiver1", "receiver2"))
        assertThrows(AirplayPortChanged::class.java) { ipv4.confirmAirplayHandoff(v6, AirplayTarget(v4, 7001)) }
        assertThrows(AirplayEndpointChanged::class.java) { ipv4.confirmAirplayHandoff("fd30::2", null) }
        assertThrows(AirplayEndpointChanged::class.java) { ipv4.confirmAirplayHandoff(v6, failed.copy(port = 7001)) }
        assertThrows(AirplayEndpointChanged::class.java) { ipv4.copy(dualStack = null).confirmAirplayHandoff(v6, null) }
    }

    @Test fun eachAddressRetainsItsExplicitSrvPortWhenInvited() {
        val hints = AirplayEndpointHints(7000)
        val ipv4 = AirplayTarget("192.0.2.4", 7001)
        val ipv6 = AirplayTarget("2001:db8::4", 7001)
        hints.advertised(ipv4)
        hints.advertised(ipv6)
        assertEquals(ipv4, hints.invitation(Any(), ipv4.host))
        assertEquals(ipv6, hints.invitation(Any(), ipv6.host))
    }

    @Test fun equivalentIpv6InvitationRetainsExplicitPortAndOriginalScope() {
        val hints = AirplayEndpointHints()
        val target = AirplayTarget("fe80::1%wlan0", 17000, 5)
        hints.advertised(target)
        assertEquals(target, hints.invitation(Any(), "fe80:0:0:0:0:0:0:1%18"))
    }

    @Test fun detectDuringConnectDoesNotHandOffOrInvalidateTheRetiredCandidate() = runTest {
        val channel = object : Iap2LinkChannel {
            override var linkGeneration = 0L
            override val isAlive = true
            override fun awaitReady(timeoutMillis: Long) = true
            override fun peerMaxControlPayload(): Int? = null
            override fun recvControl(timeoutMillis: Long): ByteArray? = null
            override fun sendControl(bytes: ByteArray, awaitAck: Boolean) = true
            override fun close() = Unit
        }
        val queued = old.copy(sourceGeneration = channel.endpointGeneration(0))
        val closed = mutableListOf<Int>()
        val invalidated = mutableListOf<AirplayTarget>()
        val connector = AirplayEndpointConnector(current = { true }, now = { 0L }, open = { target ->
            if (target == queued) {
                channel.linkGeneration++
                41
            } else 42
        }, close = { fd: Int -> closed += fd }, invalidate = { invalidated += it },
            updates = { emptyList() }, discover = { listOf(fresh) }, pause = {})
        val retained = connector.connect(listOf(queued), 8000)
        assertEquals(fresh, retained?.target)
        assertEquals(42, retained?.socket)
        assertEquals(listOf(41), closed)
        assertTrue(invalidated.isEmpty())
    }

    @Test fun sourceRetiredAtFinalOwnershipClaimClosesControlFd() = runTest {
        val source = Iap2EndpointGeneration()
        var checks = 0
        var closed = false
        var adopted = false
        val result = runCatching {
            handOffControlSocket(Mutex(), Any(), closeUnclaimed = { closed = true },
                checkCurrent = { if (++checks == 2) source.retire() }, prepare = {}, sourceGeneration = { source }) { _, transfer ->
                transfer { adopted = true }
            }
        }
        assertTrue(result.exceptionOrNull() is AirplayEndpointChanged)
        assertTrue(closed)
        assertFalse(adopted)
    }

    @Test fun wifiLossAfterTheLastCheckPreventsOwnershipClaim() = runTest {
        val losses = WifiLossSnapshots<String>(4)
        var closed = false
        var adopted = false
        val result = runCatching {
            handOffControlSocket(Mutex(), Any(), closeUnclaimed = { closed = true },
                checkCurrent = {}, prepare = {},
                sourceGeneration = { Iap2EndpointGeneration().also { losses.observeNetworkLoss("car wifi") } },
                claimNetwork = { claim -> losses.claimLiveNetwork("car wifi", claim) }) { _, transfer ->
                transfer { adopted = true }
            }
        }
        assertTrue(result.exceptionOrNull() is AirplayEndpointChanged)
        assertTrue(closed)
        assertFalse(adopted)
    }

    private val old = AirplayTarget("192.168.1.1", 7000)
    private val fresh = AirplayTarget("192.168.1.2", 17000)

    @Test fun singleDiscoveryDialDoesNotRetryOrReplaceTheVerifiedTarget() = runTest {
        val opened = mutableListOf<AirplayTarget>()
        val connector = AirplayEndpointConnector<Int>(current = { true }, now = { 0L },
            open = { target -> opened += target; null }, close = {}, invalidate = {},
            updates = { error("ordinary endpoint replacement must run outside the single dial") },
            discover = { error("single dial must not rediscover") }, pause = { error("single dial must not retry") })

        assertNull(connector.connectOnce(old))
        assertEquals(listOf(old), opened)
    }

    @Test fun singleDiscoveryDialClosesSocketWhenAnInvitationWinsDuringConnect() = runTest {
        var invitationArrived = false
        val closed = mutableListOf<Int>()
        val connector = AirplayEndpointConnector(current = {
            if (invitationArrived) throw AirplayEndpointChanged()
            true
        }, now = { 0L }, open = { invitationArrived = true; 41 }, close = { fd: Int -> closed += fd },
            invalidate = {}, updates = { emptyList() }, discover = { emptyList() }, pause = {})

        assertTrue(runCatching { connector.connectOnce(old) }.exceptionOrNull() is AirplayEndpointChanged)
        assertEquals(listOf(41), closed)
    }

    @Test fun existingIpv6InvitationWinsBeforeAnySpeakerCandidateIsOpened() = runTest {
        val hints = AirplayEndpointHints()
        val identity = Any()
        val invitedHost = "fe80::dcf9:473e:5524:40f8%wlan0"
        val speaker = AirplayTarget("192.168.1.253", 7000)
        val opened = mutableListOf<AirplayTarget>()
        val connector = AirplayEndpointConnector(current = { true }, now = { 0L },
            open = { t: AirplayTarget -> opened += t; 42 }, close = { _: Int -> }, invalidate = {},
            updates = { listOfNotNull(hints.invitation(identity, invitedHost)) },
            discover = { fail("invitation must not fall back to unrelated mDNS"); emptyList() }, pause = {})
        assertEquals(AirplayTarget(invitedHost, 7000), connector.connect(listOf(speaker), 8000)!!.target)
        assertEquals(listOf(AirplayTarget(invitedHost, 7000)), opened)
        assertNull(hints.invitation(identity, invitedHost))
        assertEquals(AirplayTarget(invitedHost, 7000), hints.invitation(Any(), invitedHost))
    }

    @Test fun softwareInvitationUsesDiscoveredPortAndLegacyDefaultIsUnchanged() {
        val host = "fe80::1%wlan0"
        assertEquals(17000,AirplayEndpointHints(17000).invitation(Any(),host)!!.port)
        assertEquals(7000,AirplayEndpointHints().invitation(Any(),host)!!.port)
    }

    @Test fun sameHostInvitationPreservesExplicitPortButChangedHostUsesFallback() {
        val hints=AirplayEndpointHints()
        assertEquals(7000,hints.invited(old.host).port)
        hints.advertised(fresh)
        assertEquals(fresh,hints.invited(fresh.host))
        assertEquals(old,hints.invited(old.host))
    }

    @Test fun connectionWindowAlsoBoundsFallbackPortList() = runTest {
        var time=0L;val opened=mutableListOf<AirplayTarget>()
        val c=AirplayEndpointConnector(current={true},now={time},
            open={t:AirplayTarget->opened+=t;time+=500;null as Int?},close={_:Int->},invalidate={},
            updates={emptyList()},discover={emptyList()},pause={time+=400})
        assertNull(c.connect(listOf(old,old.copy(port=7100),old.copy(port=17000)),800))
        assertEquals(listOf(old,old.copy(port=7100)),opened)
    }

    @Test fun refusalInvalidatesAndReconnectsToRealNewListener() = runTest {
        val deadPort = ServerSocket(0).use { it.localPort }
        ServerSocket(0).use { server ->
            val expired = AirplayTarget("127.0.0.1", deadPort)
            val live = AirplayTarget("127.0.0.1", server.localPort)
            val invalidated = mutableListOf<AirplayTarget>()
            var resolves = 0
            val c = AirplayEndpointConnector(current = { true }, now = { testScheduler.currentTime },
                open = { target: AirplayTarget -> runCatching { Socket(target.host, target.port) }.getOrNull() },
                close = { s: Socket -> s.close() }, invalidate = { invalidated += it }, updates = { emptyList() },
                discover = { resolves++; listOf(live) }, pause = { testScheduler.advanceTimeBy(400) })
            val connected = c.connect(listOf(expired), 8000)!!
            assertEquals(live, connected.target); assertEquals(listOf(expired), invalidated)
            assertEquals(1, resolves)
            server.accept().close(); connected.socket.close()
        }
    }

    @Test fun newIapEndpointPreemptsFallbackAndDiscovery() = runTest {
        val opened = mutableListOf<AirplayTarget>(); var update: AirplayTarget? = null
        val c = AirplayEndpointConnector(current = { true }, now = { 0L },
            open = { target: AirplayTarget -> opened += target; if (target == old) { update = fresh; null } else 42 },
            close = { _: Int -> }, invalidate = {},
            updates = { update?.let { update = null; listOf(it) } ?: emptyList() },
            discover = { fail("fresh iAP endpoint must bypass discovery"); emptyList() }, pause = {})
        assertEquals(fresh, c.connect(listOf(old, old.copy(port = 7100)), 8000)!!.target)
        assertEquals(listOf(old, fresh), opened)
    }

    @Test fun invitationArrivingDuringDiscoveryWinsOverMdns() = runTest {
        var update: AirplayTarget? = null
        val c = AirplayEndpointConnector(current = { true }, now = { 0L },
            open = { target: AirplayTarget -> if (target == fresh) 42 else null }, close = { _: Int -> }, invalidate = {},
            updates = { update?.let { update = null; listOf(it) } ?: emptyList() },
            discover = { update = fresh; listOf(old.copy(port = 17001)) }, pause = {})
        assertEquals(fresh, c.connect(listOf(old), 8000)!!.target)
    }

    @Test fun endpointUpdatedDuringSuccessfulConnectClosesObsoleteSocket() = runTest {
        var update: AirplayTarget? = null; val closed = mutableListOf<Int>()
        val c = AirplayEndpointConnector(current = { true }, now = { 0L },
            open = { target: AirplayTarget -> if (target == old) { update = fresh; 41 } else 42 },
            close = { fd: Int -> closed += fd }, invalidate = {},
            updates = { update?.let { update = null; listOf(it) } ?: emptyList() },
            discover = { fail("fresh target must bypass discovery"); emptyList() }, pause = {})
        val connected = c.connect(listOf(old), 8000)!!
        assertEquals(fresh, connected.target); assertEquals(42, connected.socket)
        assertEquals(listOf(41), closed)
    }

    @Test fun sameRouteReportAdoptsTheOpenSocketWithItsNewSource() = runTest {
        val source = Iap2EndpointGeneration()
        val report = old.copy(verifiedNetworkHandle = 5, sourceGeneration = source)
        var update: AirplayTarget? = null
        val opened = mutableListOf<AirplayTarget>()
        val closed = mutableListOf<Int>()
        val connector = AirplayEndpointConnector(current = { true }, now = { 0L },
            open = { target: AirplayTarget ->
                opened += target
                if (target == old) update = report
                opened.size
            }, close = { fd: Int -> closed += fd }, invalidate = {},
            updates = { update?.let { update = null; listOf(it) }.orEmpty() },
            discover = { fail("the verified route is already connected"); emptyList() }, pause = {})

        val connected = connector.connect(listOf(old), 8000)!!
        assertEquals(report, connected.target)
        assertEquals(1, connected.socket)
        assertEquals(listOf(old), opened)
        assertTrue(closed.isEmpty())
    }

    @Test fun sameHostAndPortOnAnotherVerifiedNetworkAreADifferentRoute() = runTest {
        val initial = old.copy(verifiedNetworkHandle = 5)
        val report = old.copy(verifiedNetworkHandle = 9)
        var update: AirplayTarget? = null
        val closed = mutableListOf<Int>()
        val connector = AirplayEndpointConnector(current = { true }, now = { 0L },
            open = { target: AirplayTarget -> if (target == initial) { update = report; 41 } else 42 },
            close = { fd: Int -> closed += fd }, invalidate = {},
            updates = { update?.let { update = null; listOf(it) }.orEmpty() },
            discover = { emptyList() }, pause = {})

        val connected = connector.connect(listOf(initial), 8000)!!
        assertEquals(report, connected.target)
        assertEquals(42, connected.socket)
        assertEquals(listOf(41), closed)
    }

    @Test fun aLateReportBoundToAnotherNetworkCannotReplaceAnOpenInvitationSocket() = runTest {
        val report = old.copy(verifiedNetworkHandle = 9, sourceGeneration = Iap2EndpointGeneration())
        var update: AirplayTarget? = null
        val connector = AirplayEndpointConnector(current = { true }, now = { 0L },
            open = { target: AirplayTarget ->
                assertEquals(old, target)
                update = report
                41
            }, close = { _: Int -> fail("the invitation socket belongs to the bound Network") }, invalidate = {},
            updates = { update?.let { update = null; listOf(it) }.orEmpty() },
            discover = { emptyList() }, pause = {}, networkHandle = 5)

        val connected = connector.connect(listOf(old), 8000)!!
        assertEquals(old, connected.target)
        assertEquals(41, connected.socket)
    }

    @Test fun laterBrowseFindsUpdatedPortAfterAnEmptyAndAStaleResult() = runTest {
        var time = 0L
        var queries = 0
        val updated = old.copy(port = 17000)
        val opened = mutableListOf<AirplayTarget>()
        val c = AirplayEndpointConnector(current = { true }, now = { time },
            open = { target: AirplayTarget -> opened += target; 42.takeIf { target == updated } },
            close = { _: Int -> }, invalidate = {}, updates = { emptyList() },
            discover = {
                when (++queries) {
                    1 -> emptyList()
                    2 -> listOf(old)
                    else -> listOf(updated)
                }
            }, pause = { time += 400 })
        assertEquals(updated, c.connect(listOf(old), 1200)?.target)
        assertEquals(listOf(old, old, old, updated), opened)
    }

    @Test fun timeoutBoundsRepeatedDiscoveryAndCacheInvalidation() = runTest {
        var time = 0L; var queries = 0; var invalidations = 0
        val c = AirplayEndpointConnector(current = { true }, now = { time },
            open = { _: AirplayTarget -> null as Int? }, close = { _: Int -> }, invalidate = { invalidations++ },
            updates = { emptyList() }, discover = { queries++; emptyList() }, pause = { time += 400 })
        assertNull(c.connect(listOf(old), 1200))
        assertEquals(3, queries); assertEquals(1, invalidations); assertEquals(1200L, time)
    }

    @Test fun browseReceivesOnlyTheRemainingWindowAndLateSocketIsClosed() = runTest {
        var time = 0L
        val budgets = mutableListOf<Long>()
        val closed = mutableListOf<Int>()
        val c = AirplayEndpointConnector(current = { true }, now = { time },
            open = { target: AirplayTarget ->
                time += 300
                42.takeIf { target == fresh }
            }, close = { fd: Int -> closed += fd }, invalidate = {}, updates = { emptyList() },
            discover = { remaining -> budgets += remaining; listOf(fresh) }, pause = {})
        assertNull(c.connect(listOf(old), 500))
        assertEquals(listOf(200L), budgets)
        assertEquals(listOf(42), closed)
    }

    @Test fun sessionChangeDiscardsDiscoveredEndpointAndClosesRacingSocket() = runTest {
        var current = true; var closed = false
        val c = AirplayEndpointConnector(current = { current }, now = { 0L },
            open = { _: AirplayTarget -> current = false; 42 }, close = { _: Int -> closed = true },
            invalidate = { fail("expired session must not invalidate cache") }, updates = { emptyList() },
            discover = { fail("expired session must not discover"); emptyList() }, pause = {})
        try { c.connect(listOf(old), 8000); fail("must cancel") } catch (_: CancellationException) {}
        assertTrue(closed)
        current = true
        val d = AirplayEndpointConnector(current = { current }, now = { 0L },
            open = { _: AirplayTarget -> null as Int? }, close = { _: Int -> }, invalidate = {}, updates = { emptyList() },
            discover = { current = false; listOf(fresh) }, pause = {})
        try { d.connect(listOf(old), 8000); fail("must cancel") } catch (_: CancellationException) {}
    }
}
