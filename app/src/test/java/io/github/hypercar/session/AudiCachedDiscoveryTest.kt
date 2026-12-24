package io.github.hypercar.session

import io.github.hypercar.iap2.CarPlayEndpoint
import io.github.hypercar.iap2.Iap2EndpointGeneration
import io.github.hypercar.net.AirplayServiceProbe
import io.github.hypercar.net.BluetoothHotspot
import io.github.hypercar.net.CtrlInvitation
import io.github.hypercar.net.CtrlInvitationInbox
import java.security.KeyPairGenerator
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.*
import org.junit.Test

class AudiCachedDiscoveryTest {
    private val audi = AudiBoundDiscovery<Int>()
    private val discovery = audi.cached
    private val losses = WifiLossSnapshots<Int>(4)
    private val peer = "AA:BB:CC:DD:EE:01"
    private val join = CarHotspotReconnect.CachedJoin(peer, CarHotspotReconnect.Credentials("MMI", "password", 2))
    private val key = KeyPairGenerator.getInstance("EC").generateKeyPair().public
    private fun authenticated() = Iap2EndpointGeneration(8).apply {
        confirmMfi(key)
        markDiscoverySuccessWritten(4)
    }
    private val source = authenticated()
    private fun observe(at: Long, network: Int = 401, listener: Long? = 1, link: Iap2EndpointGeneration? = source,
                        profile: String = "audi_mib3", address: String? = peer) =
        discovery.observe(profile, 4, network, listener, join, address, link, at)

    private val chery = io.github.hypercar.headunit.HeadUnitProfiles.CHERY_H3_ID
    private fun live(link: Iap2EndpointGeneration = source, network: Int = 401) =
        LegacyWifiAirplayFallback.Binding(network, CarPlayEndpoint("Cloudrive", "password", 0, null, null, null,
            emptyList(), null, bluetoothHotspot = BluetoothHotspot.fromPeer(peer, "Cloudrive"),
            sourceGeneration = link, legacyWifiConfiguration = true), 7)

    @Test fun cheryRouteVerificationDoesNotHoldPublicationLocksOrCommitAnOldReport() {
        val fallback = LegacyWifiAirplayFallback<Int>()
        val ctrl = Any()
        val inbox = Any()
        val original = live().credentials.copy(airPlayPort = 7100)
        val replacement = original.copy()
        var latest = original
        var queries = 0
        var commits = 0
        assertTrue(fallback.admitVerifiedRedial(ctrl, inbox, { latest }, verify = {
            assertFalse(Thread.holdsLock(ctrl) || Thread.holdsLock(inbox))
            queries++
            latest = replacement
            true
        }) {
            assertTrue(Thread.holdsLock(ctrl) && Thread.holdsLock(inbox))
            assertSame(replacement, it)
            commits++
            true
        })
        assertEquals(2, queries)
        assertEquals(1, commits)
        assertFalse(fallback.admitVerifiedRedial(ctrl, inbox, { latest }, verify = {
            latest = replacement.copy(airPlayPort = 7200)
            it.airPlayPort == 7100
        }) { fail("changed port admitted"); true })
        assertFalse(fallback.admitVerifiedRedial(ctrl, inbox, { latest }, verify = {
            latest = latest.copy()
            true
        }) { fail("unstable report admitted"); true })
    }

    @Test fun cheryPendingAckAndQueuedReportAtSocketTransfer() = runBlocking {
        for (cached in listOf(true, false)) for (port in listOf(7000, 7010)) {
            val fallback = LegacyWifiAirplayFallback<Int>()
            val gate = AudiCachedDiscovery<Int>()
            val window = if (cached) gate.observe(chery, 4, 401, 1, join, peer, source, 0)!! else {
                fallback.bind(401, live().credentials, 7)
                gate.observeChery(4, fallback.binding!!, 1, peer, source, 0)!!
            }
            assertTrue(gate.admit(window, 5000, losses) { false })
            val ctrl = CtrlInvitationInbox<Int, String, CtrlInvitation<Int>> { _, _ -> }
            val epoch = ctrl.select(401)!!
            val invite = CtrlInvitation("10.0.0.1", 0, epoch, null)
            val receipt = ctrl.accept(epoch)!!
            ctrl.addresses(epoch, setOf("local"))
            val inbox = CarHotspotReconnect.EndpointInbox { false }
            val original = AirplayTarget(invite.host, 7000, 401, source)
            val stale = CarPlayEndpoint(null, null, 7000, null, null, null, listOf(invite.host), null,
                requiresBoundAirplayRoute = true, sourceGeneration = source)
            val fresh = stale.copy(airPlayPort = port)
            var closed = 0
            var adopted = false
            val result = runCatching {
                handOffControlSocket(Mutex(), Any(), closeUnclaimed = { closed++ }, checkCurrent = {
                    val snapshot = inbox.handoffReport(original, stale)
                    val pending = ctrl.pendingRoute()
                    gate.confirmHandoff(original, pending?.host, snapshot?.reportedAirplayTarget(401, pending?.host, original))
                }, prepare = { 41 }, sourceGeneration = { source },
                    claimNetwork = { losses.claimLiveNetwork(401, it) }) { _, transfer ->
                    assertTrue(ctrl.beginAcknowledgement(receipt))
                    ctrl.acknowledge(receipt, "local", invite)
                    assertTrue(inbox.offer(fresh))
                    transfer { adopted = true }
                }
            }
            if (port == original.port) {
                result.getOrThrow()
                assertTrue(adopted)
                assertEquals(0, closed)
                continue
            }
            assertEquals(1, closed)
            assertFalse(adopted)
            val changed = (result.exceptionOrNull() as AirplayPortChanged).route
            val retry = fallback.reservePortRedial(401, 7, changed, invite, authenticated = gate)!!
            assertTrue(retry.beginAuthenticated(losses, invite, fresh, listOf(invite)))
            assertFalse(retry.beginAuthenticated(losses, invite, fresh, listOf(invite)))
            assertTrue(retry.matches(fresh))
            assertFalse(retry.matches(stale))
            assertNull(fallback.reservePortRedial(401, 7, changed, invite, authenticated = gate))
        }
    }

    @Test fun cheryFailedRedialPreservesNewActivationAndRejectsLateAck() {
        for (beforeCleanup in listOf(false, true)) for (oldPublished in listOf(false, true)) {
            val ctrl = CtrlInvitationInbox<Int, String, CtrlInvitation<Int>> { _, _ -> }
            val epoch = ctrl.select(401)!!
            ctrl.addresses(epoch, setOf("local"))
            ctrl.advertise(epoch)
            val host = "10.0.0.1"
            val old = CtrlInvitation(host, 1, epoch, null)
            val next = CtrlInvitation(host, 1, epoch, null)
            val receipt = ctrl.accept(epoch)!!
            assertTrue(ctrl.beginAcknowledgement(receipt))
            fun finishOld() {
                assertTrue(receipt.finishWrite(old))
                ctrl.acknowledge(receipt, "local", old)
            }
            val gate = AudiCachedDiscovery<Int>()
            val window = gate.observe(chery, 4, 401, 1, join, peer, source, 0)!!
            assertTrue(gate.admit(window, 5000, losses) { false })
            val route = AirplayTarget(host, 7010, 401, source)
            val used = CarPlayEndpoint(null, null, 7010, null, null, null, listOf(host), null,
                requiresBoundAirplayRoute = true, sourceGeneration = source)
            val fresh = used.copy()
            val reports = CarHotspotReconnect.EndpointInbox { false }
            val latest = java.util.concurrent.atomic.AtomicReference<CarPlayEndpoint?>(used)
            assertTrue(reports.offer(used))
            val fallback = LegacyWifiAirplayFallback<Int>()
            val retry = fallback.reservePortRedial(401, 7, route, null, authenticated = gate)!!
            assertTrue(retry.beginAuthenticated(losses, null, used, ctrl.acknowledgedForCleanup(401) { true },
                ctrl.redialBoundary(401) { it.host == host }))
            if (oldPublished) finishOld()
            fun activate() {
                ctrl.offer(ctrl.accept(epoch)!!, "local", next)
                assertTrue(reports.offer(fresh))
                latest.set(fresh)
            }
            if (beforeCleanup) activate()
            assertTrue(retry.retireAuthenticated(losses) {
                ctrl.retireBatch(retry.ctrlBoundary!!)
                reports.consumeCacheReports(used, route, latest)
            })
            if (!oldPublished) finishOld()
            assertNotSame(old, ctrl.latest.get())
            if (!beforeCleanup) activate()
            assertSame(next, ctrl.latest.get())
            assertSame(fresh, latest.get())
            assertTrue(retry.matches(used.copy(), used))
            assertTrue(retry.matches(route, null))
            assertFalse(retry.matches(fresh.copy(), reports.poll()))
            assertTrue(retry.matches(route, null)) // a fresh report does not reopen the ordinary retry loop
            assertNull(reports.poll())
            val first = retry.successor(fresh, losses)!!
            val second = retry.successor(fresh, losses)!!
            var dials = 0
            fun connect(candidate: LegacyWifiAirplayFallback.PortRedial<Int>) =
                fallback.admitSuccessor(retry, candidate, fresh) {
                    candidate.beginAuthenticated(losses, next, fresh, listOf(next),
                        ctrl.redialBoundary(401) { it.host == host }).also { if (it) dials++ }
                }
            assertTrue(connect(first))
            assertFalse(connect(second))
            assertEquals(1, dials)
            assertSame(first, fallback.attemptedPortRedial(401, 7))
            assertFalse(retry.retireAuthenticated(losses) { fail("old cleanup") })
            assertTrue(first.retireAuthenticated(losses) {
                ctrl.retireBatch(first.ctrlBoundary!!)
                reports.consumeCacheReports(fresh, route, latest)
            })
            assertNull(ctrl.latest.get())
            assertNull(latest.get())
            assertNull(first.successor(fresh, losses))
            assertNotNull(first.successor(fresh.copy(), losses))
            val replacement = ctrl.select(401, replace = true)!!
            ctrl.addresses(replacement, setOf("local"))
            ctrl.advertise(replacement)
            val current = CtrlInvitation(host, 1, replacement, null)
            ctrl.offer(ctrl.accept(replacement)!!, "local", current)
            ctrl.retireBatch(retry.ctrlBoundary!!)
            assertSame(current, ctrl.latest.get())
        }
    }

    @Test fun cheryRedialCleanupRequiresOriginalLinkAndNetworkOwner() {
        for (reset in listOf("bluetooth", "loss", "replacement")) {
            val link = authenticated()
            val gate = AudiCachedDiscovery<Int>()
            val network = WifiLossSnapshots<Int>(4)
            val window = gate.observe(chery, 4, 401, 1, join, peer, link, 0)!!
            assertTrue(gate.admit(window, 5000, network) { false })
            val route = AirplayTarget("10.0.0.1", 7010, 401, link)
            val report = CarPlayEndpoint(null, null, 7010, null, null, null, listOf(route.host), null,
                requiresBoundAirplayRoute = true, sourceGeneration = link)
            val retry = LegacyWifiAirplayFallback<Int>().reservePortRedial(401, 7, route, null, authenticated = gate)!!
            assertTrue(retry.beginAuthenticated(network, null, report, emptyList()))
            if (reset == "bluetooth") link.retire()
            if (reset == "loss") network.observeNetworkLoss(401)
            val current = if (reset == "replacement") WifiLossSnapshots<Int>(4) else network
            assertFalse(retry.retireAuthenticated(current) { fail("stale cleanup") })
            assertNull(retry.successor(report.copy(), current))
        }
    }

    @Test fun cheryPendingPortChangeCannotCrossNetworkOrBluetoothReset() {
        for (reset in listOf(true, false)) {
            val link = authenticated()
            val gate = AudiCachedDiscovery<Int>()
            val network = WifiLossSnapshots<Int>(4)
            val window = gate.observe(chery, 4, 401, 1, join, peer, link, 0)!!
            assertTrue(gate.admit(window, 5000, network) { false })
            val fallback = LegacyWifiAirplayFallback<Int>()
            val changed = AirplayTarget("10.0.0.1", 7010, 401, link)
            val report = CarPlayEndpoint(null, null, 7010, null, null, null, listOf(changed.host), null,
                requiresBoundAirplayRoute = true, sourceGeneration = link)
            assertNull(fallback.reservePortRedial(402, 7, changed, null, authenticated = gate))
            val retry = fallback.reservePortRedial(401, 7, changed, null, authenticated = gate)!!
            if (reset) link.retire() else network.observeNetworkLoss(401)
            assertFalse(retry.beginAuthenticated(network, null, report, emptyList()))
            assertFalse(retry.attempted)
        }
    }

    @Test fun cheryLiveServiceMustBelongToTheAuthenticatedHotspot() {
        val window = discovery.observeChery(4, live(), 1, peer, source, 0)!!
        val ip = "192.168.1.1"
        val service = AirplayServiceProbe.Endpoint(ip, 7001, "Cloudrive._airplay._tcp.local.", null,
            directResponder = ip, srvResponder = ip)
        fun select(e: AirplayServiceProbe.Endpoint) = window.endpoint(e, setOf(ip))
        val selected = select(service)!!
        assertEquals(7001, selected.airPlayPort)
        assertSame(source, selected.sourceGeneration)
        assertEquals("Cloudrive", selected.ssid)
        assertNull(select(service.copy(srvResponder = "192.168.1.2")))
        assertNull(select(service.copy(instance = "Cloudrive._carplay-ctrl._tcp.local.")))
        assertNull(select(service.copy(directResponder = null)))
        assertNull(select(service.copy(port = 0)))
    }

    @Test fun cheryInterruptedBrowseThenBluetoothResetAndNetworkSwitchRestartTheWindow() {
        val binding = live()
        val window = discovery.observeChery(4, binding, 1, peer, source, 0)!!
        assertFalse(discovery.ready(window, 4999))
        val ctrl = CtrlInvitationInbox<Int, String, String> { _, _ -> }
        val ack = ctrl.accept(ctrl.select(401)!!)!!
        assertTrue(ctrl.beginAcknowledgement(ack))
        assertFalse(discovery.admit(window, 5000, losses) { ctrl.blocksAvailabilityOn(401) })
        ctrl.finishAcknowledgement(ack)
        assertSame(window, discovery.observeChery(4, binding, 1, peer, source, 5010))
        assertTrue(discovery.ready(window, 5010))
        source.retire()
        val next = authenticated()
        assertNull(discovery.observeChery(4, binding, 1, peer, next, 5020))
        val newLink = discovery.observeChery(4, live(next), 1, peer, next, 5030)!!
        assertFalse(discovery.admit(window, 10030, losses) { false })
        val newNetwork = discovery.observeChery(4, live(next, 402), 2, peer, next, 10030)!!
        assertFalse(discovery.admit(newLink, 10030, losses) { false })
        assertFalse(discovery.admit(newNetwork, 15029, losses) { false })
        assertTrue(discovery.admit(newNetwork, 15030, losses) { false })
        assertFalse(discovery.admit(newNetwork, 15031, losses) { false })
        assertFalse(discovery.cacheDialed)
        assertNull(observe(16000, profile = chery, link = next))
    }

    @Test fun cheryLiveAndCacheCompeteForOnlyOneDialAndQueued4301Wins() {
        val cached = observe(0, profile = chery)!!
        val binding = live()
        val window = discovery.observeChery(4, binding, 1, peer, source, 5000)!!
        assertFalse(discovery.admit(cached, 5000, losses) { false })
        val inbox = CarHotspotReconnect.EndpointInbox { false }
        val report = binding.credentials.copy(ipAddresses = listOf("10.0.0.1"), airPlayPort = 7100)
        assertTrue(inbox.offer(report))
        assertFalse(discovery.admit(window, 10000, losses) { inbox.hasPendingActivation() })
        assertSame(report, inbox.poll())
        losses.observeNetworkLoss(401)
        assertFalse(discovery.admit(window, 10001, losses) { false })
        val replacement = observe(11000, network = 402, profile = chery)!!
        assertTrue(discovery.admit(replacement, 16000, losses) { false })
        assertNull(discovery.observeChery(4, binding, 1, peer, source, 18000))
    }

    @Test fun cheryCachedJoinRequiresMatchingLiveAuthenticationAndOnlyDialsOnce() {
        assertNull(observe(0, profile = chery, link = Iap2EndpointGeneration().apply { confirmMfi(key) }))
        assertNull(observe(10, profile = chery, address = null))
        val w = observe(200, profile = chery)!!
        assertFalse(discovery.admit(w, 5199, losses) { false })
        assertFalse(discovery.admit(w, 5200, losses) { true })
        assertTrue(discovery.admit(w, 5201, losses) { false })
        assertFalse(discovery.admit(w, 5202, losses) { false })
        assertNull(observe(9000, profile = chery))
    }

    @Test fun onlySameAttemptAuthenticatedPairedAudiWithAnActiveListenerCanStartTheWindow() {
        for (profile in listOf("audi_hcp3", "bmw_id85", "bmw_id9", "generic", "winplay"))
            assertNull(observe(0, profile = profile))
        assertNull(observe(0, address = null))
        assertNull(observe(0, address = "AA:BB:CC:DD:EE:02"))
        assertNull(observe(0, listener = null))
        assertNull(observe(0, link = null))
        assertNull(observe(0, link = Iap2EndpointGeneration().apply { markDiscoverySuccessWritten(4) }))
        assertNull(observe(0, link = authenticated().apply { markDiscoverySuccessWritten(3) }))
        val window = observe(1_000)!!
        assertSame(window, observe(5_999))
        assertFalse(discovery.ready(window, 5_999))
        assertTrue(discovery.ready(window, 6_000))
    }

    @Test fun delayedResultCannotCrossNetworkListenerOrDetectRestart() {
        val first = observe(0)!!
        val next = observe(5_000, 402)!!
        assertFalse(discovery.admit(first, 5_100, losses) { false })
        val replacement = observe(10_000, 402, listener = 2)!!
        assertFalse(discovery.allows(next) { false })
        source.retire()
        assertFalse(discovery.admit(replacement, 15_000, losses) { false })
        val newLink = observe(15_000, 402, 2, authenticated())!!
        assertFalse(discovery.ready(newLink, 19_999))
        assertTrue(discovery.ready(newLink, 20_000))
    }

    @Test fun invitationOrReportWinsUntilAdmissionThenMatchingHandoffReusesTheSocket() {
        val window = observe(0)!!
        assertFalse(discovery.admit(window, 4_999, losses) { false })
        assertFalse(discovery.admit(window, 5_000, losses) { true })
        assertFalse(discovery.allows(window) { true })
        assertTrue(discovery.admit(window, 5_001, losses) { false })
        assertTrue(discovery.allows(window) { true })
        val route = AirplayTarget("10.0.0.1", 7100, 401, source)
        assertTrue(route.sameRoute(discovery.confirmHandoff(route, route.host, route)))
        assertThrows(AirplayEndpointChanged::class.java) { discovery.confirmHandoff(route, "10.0.0.2", null) }
        assertThrows(AirplayPortChanged::class.java) { discovery.confirmHandoff(route, route.host, route.copy(port = 7200)) }
        assertFalse(discovery.admit(window, 5_002, losses) { false })
        assertNull(observe(12_000, network = 402, link = authenticated()))
        // A later AP-only report cannot reopen the three-probe path after the cached dial.
        val report = CarPlayEndpoint("MMI", "password", 0, null, null, null, emptyList(), null,
            bluetoothHotspot = BluetoothHotspot.fromPeer(peer, "MMI"), sourceGeneration = source)
        assertFalse(audi.mayProbe(audi.bind("audi_mib3", 401, report)!!))
    }

    @Test fun interruptedSelectionCanOnlyResumeWithItsOriginalCacheRequest() {
        val request = Any()
        discovery.bound(401, request, 7, join)
        val window = observe(0)!!
        val ctrl = CtrlInvitationInbox<Int, String, String> { _, _ -> }
        val epoch = ctrl.select(401)!!
        val ack = ctrl.accept(epoch)!!
        assertTrue(ctrl.beginAcknowledgement(ack))
        assertFalse(discovery.admit(window, 5_000, losses) { ctrl.blocksAvailabilityOn(401) })
        ctrl.finishAcknowledgement(ack) // failed ACK, no publication
        assertNull(discovery.joinFor(402, request, 7))
        assertNull(discovery.joinFor(401, Any(), 7))
        assertNull(discovery.joinFor(401, request, 8))
        assertSame(join, discovery.joinFor(401, request, 7))
        assertSame(window, observe(5_050))
        assertTrue(discovery.admit(window, 5_050, losses) { ctrl.blocksAvailabilityOn(401) })
    }

    @Test fun fiveSecondBoundaryGivesPriorityToAcknowledgingCtrlAndQueued4301() {
        val window = observe(0)!!
        val ctrl = CtrlInvitationInbox<Int, String, String>(clockMillis = { 5_000L }) { _, _ -> }
        val inbox = CarHotspotReconnect.EndpointInbox { false }
        fun tryDial() = discovery.admit(window, 5_000, losses) {
            ctrl.blocksAvailabilityOn(401) || inbox.hasPendingActivation()
        }
        val epoch = ctrl.select(401)!!
        ctrl.advertise(epoch)
        val ack = ctrl.accept(epoch)!!
        assertTrue(discovery.ready(window, 5_000))
        assertTrue(ctrl.beginAcknowledgement(ack))
        assertTrue(ack.finishWrite("MMI"))
        assertFalse(tryDial())
        ctrl.acknowledge(ack, "local", "MMI")
        assertFalse(tryDial()) // already replied 200, still waiting for local address proof
        val report = CarPlayEndpoint(null, null, 7100, null, null, null, listOf("10.0.0.1"), null,
            requiresBoundAirplayRoute = true, sourceGeneration = source)
        assertTrue(inbox.offer(report))
        ctrl.addresses(epoch, setOf("local"))
        assertFalse(tryDial())
        ctrl.discardUsedRoute("MMI")
        assertFalse(tryDial()) // only the queued address remains
        assertSame(report, inbox.poll())
        assertFalse(discovery.dialed)
    }

    @Test fun resetOrLossInsideFinalAdmissionCannotConsumeTheDial() {
        val window = observe(0)!!
        assertFalse(discovery.admit(window, 5_000, WifiLossSnapshots(5)) { false })
        assertFalse(discovery.admit(window, 5_000, losses) { source.retire(); false })
        val current = observe(5_001, link = authenticated())!!
        assertFalse(discovery.admit(current, 10_001, losses) { losses.observeNetworkLoss(401); false })
        val next = observe(10_002, network = 402, link = current.source)!!
        assertFalse(discovery.admit(next, 15_001, losses) { false })
        assertTrue(discovery.admit(next, 15_002, losses) { false })
    }

    @Test fun singleSocketSurvivesMatchingActivationButNotResetOrNetworkLoss() = runBlocking {
        for (event in listOf("matching", "reset", "loss")) {
            val cache = AudiCachedDiscovery<Int>()
            val link = authenticated()
            val network = WifiLossSnapshots<Int>(4)
            val window = cache.observe("audi_mib3", 4, 401, 1, join, peer, link, 0)!!
            val target = AirplayTarget("10.0.0.1", 7100, 401, link)
            var opens = 0
            var closes = 0
            val connector = AirplayEndpointConnector<Int>(
                current = {
                    if (network.observedNetworkLoss(401) || !cache.allows(window) { opens > 0 })
                        throw AirplayEndpointChanged()
                    true
                },
                now = { 5_000L },
                open = {
                    assertTrue(cache.admit(window, 5_000, network) { false })
                    opens++
                    if (event == "reset") link.retire()
                    if (event == "loss") network.observeNetworkLoss(401)
                    17
                },
                close = { closes++ }, invalidate = { error("no cache eviction") },
                updates = { error("no second dial") }, discover = { error("no scan") },
                pause = { error("no retry") }, networkHandle = 401,
            )
            val result = runCatching { connector.connectOnce(target) }
            if (event == "matching") {
                val connected = result.getOrThrow()!!
                assertEquals(17, connected.socket)
                assertTrue(connected.target.sameRoute(cache.confirmHandoff(connected.target, target.host, target)))
                assertEquals(0, closes)
            } else {
                assertTrue(result.exceptionOrNull() is AirplayEndpointChanged)
                assertEquals(1, closes)
            }
            assertEquals(1, opens)
            assertFalse(cache.admit(window, 6_000, network) { false })
        }
    }

    @Test fun oldReportCannotReplaceAuthenticatedLinkAtNativeTransfer() = runBlocking {
        val window = observe(0)!!
        assertTrue(discovery.admit(window, 5_000, losses) { false })
        val target = AirplayTarget("10.0.0.1", 7100, 401, source)
        val stale = target.copy(sourceGeneration = Iap2EndpointGeneration(7, publisher = { false }))
        assertTrue(stale.sourceIsCurrent)
        var confirmed = target
        var closes = 0
        var adopted = false
        val result = runCatching {
            handOffControlSocket(Mutex(), Any(), closeUnclaimed = { closes++ },
                checkCurrent = { confirmed = discovery.confirmHandoff(confirmed, target.host, stale) },
                prepare = {}, sourceGeneration = {
                    source.retire() // DETECT between final route validation and the FD claim
                    confirmed.sourceGeneration
                }, claimNetwork = { losses.claimLiveNetwork(401, it) }) { _, transfer ->
                transfer { adopted = true }
            }
        }
        assertSame(source, confirmed.sourceGeneration)
        assertTrue(result.exceptionOrNull() is AirplayEndpointChanged)
        assertFalse(adopted)
        assertEquals(1, closes)
    }

    @Test fun noVerifiedResponseDoesNotStartAnotherSearchEachTick() {
        val window = observe(0)!!
        window.searched = true
        assertFalse(discovery.ready(observe(60_000)!!, 60_000))
    }

    @Test fun acceptAlternateAudiInstanceOnlyOnItsOwnHotspotAndBoundRoute() {
        val window = observe(0)!!
        val host = "10.0.0.1"
        val hosts = setOf(host)
        val service = AirplayServiceProbe.Endpoint(host, 7100, "Audi MMI._airplay._tcp.local.", null,
            addresses = listOf(host, "10.0.0.9"), directResponder = host, srvResponder = host)
        assertNull(window.endpoint(service, emptySet()))
        assertNull(window.endpoint(service, setOf("10.0.0.9")))
        assertNull(window.endpoint(service.copy(port = 0), hosts))
        assertNull(window.endpoint(service.copy(instance = "MMI._carplay-ctrl._tcp.local"), hosts))
        assertNull(window.endpoint(service.copy(srvResponder = "10.0.0.9"), hosts))
        assertNull(window.endpoint(service.copy(directResponder = null), hosts))
        val endpoint = window.endpoint(service, hosts)!!
        assertSame(source, endpoint.sourceGeneration)
        assertNull(endpoint.bluetoothHotspot)
        assertNull(endpoint.gateway)
        assertEquals(7100, endpoint.airPlayPort)
        assertEquals(listOf(host), endpoint.ipAddresses)
        assertNull(endpoint.verifiedAirplayEndpoint("MMI", 401) { true })
        assertNull(endpoint.verifiedAirplayEndpoint("home", 401, hasMatchingCredentials = true) { true })
        assertNull(endpoint.verifiedAirplayEndpoint("MMI", 401, hasMatchingCredentials = true) { false })
        assertNotNull(endpoint.verifiedAirplayEndpoint("MMI", 401, hasMatchingCredentials = true) { true })
        assertNull(endpoint.verifiedAirplayEndpoint("MMI", 402, hasMatchingCredentials = true) { true })
    }
}
