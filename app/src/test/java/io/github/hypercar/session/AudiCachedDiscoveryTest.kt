package io.github.hypercar.session

import io.github.hypercar.iap2.CarPlayEndpoint
import io.github.hypercar.iap2.Iap2EndpointGeneration
import io.github.hypercar.net.AirplayServiceProbe
import io.github.hypercar.net.BluetoothHotspot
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
        markAudiSuccessWritten(4)
    }
    private val source = authenticated()
    private fun observe(at: Long, network: Int = 401, listener: Long? = 1, link: Iap2EndpointGeneration? = source,
                        profile: String = "audi_mib3", address: String? = peer) =
        discovery.observe(profile, 4, network, listener, join, address, link, at)

    @Test fun onlySameAttemptAuthenticatedPairedAudiWithAnActiveListenerCanStartTheWindow() {
        for (profile in listOf("audi_hcp3", "bmw_id85", "bmw_id9", "generic", "winplay"))
            assertNull(observe(0, profile = profile))
        assertNull(observe(0, address = null))
        assertNull(observe(0, address = "AA:BB:CC:DD:EE:02"))
        assertNull(observe(0, listener = null))
        assertNull(observe(0, link = null))
        assertNull(observe(0, link = Iap2EndpointGeneration().apply { markAudiSuccessWritten(4) }))
        assertNull(observe(0, link = authenticated().apply { markAudiSuccessWritten(3) }))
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
