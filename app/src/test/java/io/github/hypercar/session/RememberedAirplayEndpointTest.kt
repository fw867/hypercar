package io.github.hypercar.session

import io.github.hypercar.iap2.CarPlayEndpoint
import io.github.hypercar.iap2.Iap2EndpointGeneration
import io.github.hypercar.net.CtrlInvitation
import io.github.hypercar.net.CtrlInvitationInbox
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class RememberedAirplayEndpointTest {
    @Test fun expiredCacheLeavesTheListenerAliveForFreshActivationAtTheSameAddress() = runTest {
        val target = AirplayTarget("192.168.1.1", 7000)
        val remembered = HyperCarRepo.SelectedEndpoint.remembered("car", target.host, target.port)
        assertFalse(remembered.endpoint.proactive) // The first cache attempt needs no invitation.
        var elapsed = 0L
        val invalidated = mutableListOf<AirplayTarget>()
        var invited = false
        val connector = AirplayEndpointConnector(
            current = { true }, now = { elapsed },
            open = { if (invited) 42 else null }, close = {},
            invalidate = { invalidated += it }, updates = { emptyList() },
            discover = { emptyList() }, pause = { elapsed += 400 },
        )
        assertNull(connector.connect(listOf(target), 8_000, fromCache = remembered.fromCache))
        assertEquals(listOf(target), invalidated)
        assertTrue(remembered.waitAfterDialFailure)
        // A real report on the same host/port is not the failed cache entry.
        val report = HyperCarRepo.SelectedEndpoint(remembered.endpoint)
        assertFalse(report.waitAfterDialFailure)
        assertTrue(HyperCarRepo.SelectedEndpoint(report.endpoint.copy(proactive = true)).waitAfterDialFailure)
        invited = true
        assertEquals(42, connector.connect(listOf(target), 8_000)?.socket)
    }

    @Test fun invitationAtCacheRefusalUsesTheLiveProfilePortAndItsOwnWindow() = runTest {
        val cached = AirplayTarget("192.168.1.1", 17000)
        for (host in listOf(cached.host, "192.168.1.2")) {
            val invitations = CtrlInvitationInbox<String, String, CtrlInvitation<String>> { _, _ -> }
            val epoch = checkNotNull(invitations.select("wifi"))
            invitations.addresses(epoch, setOf("local"))
            invitations.advertise(epoch)
            val ack = checkNotNull(invitations.accept(epoch))
            assertTrue(invitations.beginAcknowledgement(ack))
            val hints = AirplayEndpointHints(cached.port)
            val opened = mutableListOf<AirplayTarget>()
            var now = 0L
            val connector = AirplayEndpointConnector<Int>(current = { true }, now = { now }, open = {
                opened += it
                if (opened.size == 1) {
                    now = 7_999
                    invitations.acknowledge(ack, "local", CtrlInvitation(host, now, epoch, null))
                    null
                } else {
                    now += 100
                    42
                }
            }, close = { fail("live socket should have its own window") }, invalidate = {}, updates = {
                val live = invitations.latest.get()?.takeIf { it.isOn("wifi") }
                listOfNotNull(live?.let { hints.invitation(it, it.host) })
            }, discover = { error("fresh invitation must preempt discovery") }, pause = { error("unexpected retry") })
            assertNull(connector.connect(listOf(cached), 8_000, fromCache = true))
            assertEquals(listOf(cached), opened)
            val invite = checkNotNull(invitations.latest.get())
            val live = AirplayEndpointHints(7000).invited(invite.host)
            assertEquals(42, connector.connect(listOf(live), 8_000)?.socket)
            assertEquals(listOf(cached, AirplayTarget(host, 7000)), opened)
        }
    }

    @Test fun latestQueued4301WinsWhenTheCacheDialExpires() = runTest {
        val cached = AirplayTarget("192.168.1.1", 7000)
        val inbox = CarHotspotReconnect.EndpointInbox { false }
        val source = Iap2EndpointGeneration()
        val late = AtomicReference<CarPlayEndpoint?>()
        val opened = mutableListOf<Int>()
        var now = 0L
        fun publish(port: Int) {
            val report = CarPlayEndpoint("car", null, port, null, null, null, listOf(cached.host), null,
                sourceGeneration = source)
            assertTrue(inbox.offer(report))
            late.set(report)
        }
        fun connector(cache: Boolean) = AirplayEndpointConnector<Int>(current = { true }, now = { now }, open = {
            opened += it.port
            if (cache) {
                publish(7100)
                publish(7200)
                now = 8_000
                null
            } else 42
        }, close = { fail("unexpected close") }, invalidate = {}, updates = {
            val report = late.reportForAirplayDial(cache)
            listOfNotNull(report?.let { AirplayTarget(it.ipAddresses.single(), it.airPlayPort, null, it.sourceGeneration) })
        }, discover = { error("unexpected discovery") }, pause = { error("unexpected retry") })
        assertNull(connector(true).connect(listOf(cached), 8_000, fromCache = true))
        val first = checkNotNull(inbox.receive(100))
        assertEquals(7100, first.airPlayPort)
        val initial = cached.copy(port = first.airPlayPort, sourceGeneration = first.sourceGeneration)
        assertEquals(42, connector(false).connect(listOf(initial), 8_000)?.socket)
        assertEquals(listOf(7000, 7200), opened)
    }

    @Test fun invitationDuringDiscoveryKeepsTheVerifiedSrvPortAndIgnoresRetiredReports() = runTest {
        val cached = AirplayTarget("192.168.1.1", 17000)
        val confirmed = cached.copy(port = 7100, verifiedNetworkHandle = 11L)
        val retired = cached.copy(port = 7200, sourceGeneration = Iap2EndpointGeneration().also { it.retire() })
        val hints = AirplayEndpointHints(cached.port)
        val opened = mutableListOf<AirplayTarget>()
        var invitation: Any? = null
        val connector = AirplayEndpointConnector<Int>(current = { true }, now = { 0L },
            open = { target -> opened += target; 42.takeIf { target == confirmed } }, close = { fail("unexpected close") },
            invalidate = {}, updates = {
                listOfNotNull(retired, invitation?.let { hints.invitation(it, cached.host) })
            }, discover = {
                invitation = Any()
                listOf(hints.advertised(confirmed))
            }, pause = { error("unexpected retry") }, networkHandle = 11L)
        assertEquals(42, connector.connect(listOf(cached), 8_000, fromCache = true)?.socket)
        assertEquals(listOf(cached, confirmed), opened)
    }

    @Test fun matchingReportReusesTheConnectedCacheSocketButChangedPortRetiresIt() = runTest {
        val cached = AirplayTarget("192.168.1.1", 7000)
        for (port in listOf(7000, 7100)) {
            val live = cached.copy(port = port, sourceGeneration = Iap2EndpointGeneration())
            val closed = mutableListOf<Int>()
            var opens = 0
            val connector = AirplayEndpointConnector(current = { true }, now = { if (opens == 0) 0L else 8_000L }, open = {
                opens++
                41
            }, close = { fd: Int -> closed += fd }, invalidate = {},
                updates = { connected ->
                    if (opens == 0) emptyList() else {
                        assertEquals(cached, connected)
                        listOf(live)
                    }
                },
                discover = { error("unexpected discovery") }, pause = { error("unexpected retry") })
            val result = runCatching { connector.connect(listOf(cached), 8_000, fromCache = true) }
            assertEquals(1, opens)
            if (port == cached.port) {
                val connected = result.getOrThrow()
                assertEquals(live, connected?.target)
                assertEquals(41, connected?.socket)
                assertTrue(closed.isEmpty())
            } else {
                assertEquals(live, (result.exceptionOrNull() as AirplayPortChanged).route)
                assertEquals(listOf(41), closed)
            }
        }
    }

    @Test fun cacheHandoffCombinesCtrlAckAndDualStackReportAtNativeTransfer() = runTest {
        val cached = AirplayTarget("192.168.1.1", 17000)
        for (published in listOf(false, true)) for (port in listOf(cached.port, 7100)) {
            val source = Iap2EndpointGeneration()
            val report = HyperCarRepo.SelectedEndpoint.remembered(null, cached.host, port).endpoint.copy(
                ipAddresses = listOf("fe80::1%wlan0", cached.host), sourceGeneration = source,
                requiresBoundAirplayRoute = true, airplayRouteBinding = io.github.hypercar.iap2.AirplayRouteBinding())
                .verifiedAirplayEndpoint(null, 21) { true }!!
            val confirmed = AirplayTarget(report.hostMatchingAirplayRoute(cached.copy(port = port))!!, port, 21, source)
            val invitations = CtrlInvitationInbox<Long, String, CtrlInvitation<Long>> { _, _ -> }
            val epoch = invitations.select(21)!!
            invitations.addresses(epoch, setOf("local"))
            val invite = CtrlInvitation(cached.host, 1, epoch, null)
            val ack = invitations.accept(epoch)!!
            assertTrue(invitations.beginAcknowledgement(ack))
            val events = mutableListOf("dial:17000")
            var target = cached
            var latest: AirplayTarget? = null
            fun ctrl() = invitations.pendingRoute() ?: invitations.latest.get()
            val handoff = runCatching {
                handOffControlSocket(Mutex(), Any(), closeUnclaimed = { events += "close:41" },
                    checkCurrent = { target = target.confirmAirplayHandoff(ctrl()?.host, latest) },
                    prepare = { 41 }, sourceGeneration = { target.sourceGeneration }) { fd, transfer ->
                    invitations.acknowledge(ack, "local", invite)
                    if (published) invitations.advertise(epoch)
                    assertSame(invite, ctrl())
                    latest = confirmed
                    transfer { events += "adopt:$fd" }
                }
            }
            if (port == cached.port) {
                handoff.getOrThrow()
                assertEquals(confirmed, target)
                assertEquals(listOf("dial:17000", "adopt:41"), events)
                continue
            }
            val changed = (handoff.exceptionOrNull() as AirplayPortChanged).route
            val discovery = LegacyWifiAirplayFallback<Long>()
            assertNull(discovery.reservePortRedial(21, 1, changed, invite)) // no legacy hotspot
            val retry = discovery.reservePortRedial(21, 1, changed, ctrl(), fromCache = true)!!
            assertFalse(retry.confirms(confirmed.copy(sourceGeneration = Iap2EndpointGeneration())))
            assertFalse(retry.confirms(confirmed.copy(verifiedNetworkHandle = 22)))
            assertFalse(retry.begin(invite, report.copy(airPlayPort = cached.port)))
            val connector = AirplayEndpointConnector<Int>(current = { retry.confirms(latest) }, now = { 0L },
                open = { route ->
                    assertTrue(retry.begin(ctrl(), report))
                    events += "dial:${route.port}"
                    null
                }, close = { fail() }, invalidate = {}, updates = { error("no retry window") },
                discover = { error("no discovery") }, pause = { error("no backoff") }, networkHandle = 21)
            assertNull(connector.connectOnce(retry.route))
            invitations.advertise(epoch)
            val attempted = discovery.attemptedPortRedial(21, 1)!!
            assertSame(invitations.latest.get(), attempted.invitation)
            assertSame(report, attempted.cacheReport)
            assertFalse(attempted.begin(invite, report))
            assertNull(discovery.reservePortRedial(21, 1, changed, invite, fromCache = true))
            assertEquals(listOf("dial:17000", "close:41", "dial:7100"), events)
            assertNull(discovery.attemptedPortRedial(22, 1))
            assertNull(discovery.attemptedPortRedial(21, 2))
            source.retire()
            assertFalse(retry.confirms(confirmed))
            assertNull(discovery.attemptedPortRedial(21, 1))
        }
    }

    @Test fun refusedReplacementKeepsNewCtrlAndSamePortReportArrivingOnEitherSideOfCleanup() = runTest {
        for (beforeCleanup in listOf(false, true)) {
            val host = "192.168.1.1"
            val generation = Iap2EndpointGeneration()
            val route = AirplayTarget(host, 7100, 21, generation)
            val used = CarPlayEndpoint(null, null, route.port, null, null, null, listOf(host), null,
                sourceGeneration = generation)
            val fresh = used.copy() // equal fields, different incoming message
            val reports = CarHotspotReconnect.EndpointInbox { false }
            val latest = AtomicReference<CarPlayEndpoint?>(used)
            assertTrue(reports.offer(used))
            val published = mutableListOf<CtrlInvitation<Long>>()
            val ctrl = CtrlInvitationInbox<Long, String, CtrlInvitation<Long>> { _, invite -> published += invite }
            val epoch = ctrl.select(21)!!
            val oldInvite = CtrlInvitation(host, 1, epoch, null)
            val newInvite = CtrlInvitation(host, 1, epoch, null)
            val oldReceipt = ctrl.accept(epoch)!!
            assertTrue(ctrl.beginAcknowledgement(oldReceipt))
            assertTrue(oldReceipt.finishWrite(oldInvite))
            assertNull(ctrl.pendingRoute())
            val retry = LegacyWifiAirplayFallback<Long>().reservePortRedial(21, 1, route, null, fromCache = true)!!
            fun receiveNew() {
                val newReceipt = ctrl.accept(epoch)!!
                assertTrue(ctrl.beginAcknowledgement(newReceipt))
                assertTrue(newReceipt.finishWrite(newInvite))
                ctrl.acknowledge(newReceipt, "local", newInvite)
                assertTrue(reports.offer(fresh))
                latest.set(fresh)
            }
            val connector = AirplayEndpointConnector<Int>(current = { true }, now = { 0L },
                open = {
                    assertTrue(retry.begin(null, latest.get(), ctrl.acknowledgedForCleanup(21) { it.host == host }))
                    assertNull(retry.invitation) // no address proof, ACK only counts for cleanup
                    if (beforeCleanup) receiveNew()
                    null
                }, close = { fail() }, invalidate = {}, updates = { error("unexpected retry") },
                discover = { error("unexpected discovery") }, pause = { error("unexpected pause") })
            assertNull(connector.connectOnce(route))
            fun cleanup() {
                retry.cacheAcks.forEach(ctrl::discardUsedRoute)
                reports.consumeCacheReports(retry.cacheReport!!, retry.route, latest)
            }
            cleanup()
            if (!beforeCleanup) {
                assertNull(latest.get())
                receiveNew()
            }
            ctrl.acknowledge(oldReceipt, "local", oldInvite)
            ctrl.addresses(epoch, setOf("local"))
            ctrl.advertise(epoch)
            cleanup()
            assertEquals(listOf(newInvite), published)
            assertSame(newInvite, ctrl.latest.get())
            assertSame(fresh, latest.reportForAirplayDial(fromCache = false))
            assertSame(fresh, reports.poll())
            assertNull(reports.poll())
        }
    }

    @Test fun failedCacheRedialDrainsOnlyItsAddressBatchAndPreservesANewReportAndCredentials() {
        val source = Iap2EndpointGeneration()
        val host = "192.168.1.1"
        fun report(port: Int) = CarPlayEndpoint(null, null, port, null, null, null, listOf(host), null,
            requiresBoundAirplayRoute = true, sourceGeneration = source)
        val inbox = CarHotspotReconnect.EndpointInbox { it.passphrase != null }
        val previous = report(7000)
        val credentials = report(7000).copy(ssid = "car", passphrase = "test-password")
        val other = report(7000).copy(ipAddresses = listOf("192.168.1.2"))
        val used = report(7100)
        // A later 0x5703 can reuse the 0x4301 network binding, including its port.
        val next = used.copy(legacyWifiConfiguration = true)
        listOf(previous, credentials, other, used, next).forEach { assertTrue(inbox.offer(it)) }
        val verified = used.verifiedAirplayEndpoint(null, 21) { true }!!
        val route = AirplayTarget(host, 7100, 21, source)
        val retry = LegacyWifiAirplayFallback<Long>().reservePortRedial(21, 1, route, null, fromCache = true)!!
        assertEquals(21L, verified.verifiedAirplayNetworkHandle)
        assertTrue(retry.begin(null, used))
        val latest = AtomicReference<CarPlayEndpoint?>(next)
        inbox.consumeCacheReports(used, route, latest)
        inbox.consumeCacheReports(used, route, latest)
        assertSame(next, latest.get())
        val retained = inbox.poll()!!
        assertEquals(0, retained.airPlayPort)
        assertTrue(retained.ipAddresses.isEmpty())
        assertEquals(credentials.ssid, retained.ssid)
        assertEquals(credentials.passphrase, retained.passphrase)
        assertSame(other, inbox.poll())
        assertSame(next, inbox.poll())
        assertFalse(retry.matches(next))
        assertFalse(retry.matches(route, null))
        assertNull(inbox.poll())
    }

    @Test fun cacheFailureUsesTheExactAdmittedReportEvenWhenBindingsAreShared() {
        val generation = Iap2EndpointGeneration()
        val route = AirplayTarget("192.168.1.1", 7100, 21, generation)
        val address = CarPlayEndpoint(null, null, route.port, null, null, null, listOf(route.host), null,
            requiresBoundAirplayRoute = true, sourceGeneration = generation)
        val used = address.copy(ssid = "car", passphrase = "pass", legacyWifiConfiguration = true)
        val inbox = CarHotspotReconnect.EndpointInbox { it.passphrase != null }
        assertTrue(inbox.offer(address))
        assertTrue(inbox.offer(used))
        assertNotNull(used.verifiedAirplayEndpoint("car", 21) { true })
        val fresh = address.copy()
        assertTrue(inbox.offer(fresh))
        val latest = AtomicReference<CarPlayEndpoint?>(fresh)
        inbox.consumeCacheReports(used, route, latest)
        assertSame(fresh, latest.get())
        val credentials = inbox.poll()!!
        assertEquals("pass", credentials.passphrase)
        assertEquals(0, credentials.airPlayPort)
        assertTrue(credentials.ipAddresses.isEmpty())
        assertSame(fresh, inbox.poll())
        assertNull(inbox.poll())
    }

    @Test fun onlyEndpointsIndependentOfTheCurrentNetworkCanBePersistedForDialing() {
        val bound = AirplayTarget("172.16.222.97", 7200, verifiedNetworkHandle = 11L)
        assertNull(RememberedAirplayEndpoint.format(bound, "car"))
        assertNull(RememberedAirplayEndpoint.parse("172.16.222.97:7200|car", "car"))

        val ordinary = AirplayTarget("172.16.222.97", 7300)
        val saved = checkNotNull(RememberedAirplayEndpoint.format(ordinary, "car"))
        assertEquals("172.16.222.97" to 7300, RememberedAirplayEndpoint.parse(saved, "car"))
    }

    @Test fun desktopReceiverDoesNotTrustAFormerPeerAtTheSameLanSsid() {
        val speakerNow = checkNotNull(RememberedAirplayEndpoint.format(AirplayTarget("192.168.1.253", 7000), "YK"))
        assertNull(RememberedAirplayEndpoint.parse(speakerNow, "YK", desktopReceiver = true))
        assertEquals("192.168.1.253" to 7000,
            RememberedAirplayEndpoint.parse(speakerNow, "YK", desktopReceiver = false))
    }

    @Test fun rememberedEndpointMustBelongToExactNetworkAndBeValidIpv4Port() {
        assertEquals("172.16.222.97" to 7000,
            RememberedAirplayEndpoint.parse(checkNotNull(RememberedAirplayEndpoint.format(AirplayTarget("172.16.222.97", 7000), "car")), "car"))
        for (value in listOf("172.16.222.97:7000|home", "172.16.222.97:7000|",
                "fe80::1:7000|car", "999.1.1.1:7000|car", "1.2.3.4:0|car", "1.2.3.4:65536|car").map { "v2;$it" }) {
            assertNull(value, RememberedAirplayEndpoint.parse(value, "car"))
        }
        assertNull(RememberedAirplayEndpoint.parse("1.2.3.4:7000|car", null))
    }
}
