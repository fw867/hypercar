package io.github.hypercar.session

import io.github.hypercar.headunit.HeadUnitProfiles
import io.github.hypercar.iap2.CarPlayEndpoint
import io.github.hypercar.iap2.Iap2EndpointGeneration
import io.github.hypercar.net.AirplayServiceProbe
import io.github.hypercar.net.BluetoothHotspot
import io.github.hypercar.net.CtrlInvitation
import io.github.hypercar.net.CtrlInvitationInbox
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest
import java.net.Inet4Address
import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test

class LegacyWifiAirplayFallbackTest {
    private val credentials = CarPlayEndpoint(
        "BMW99093 CarPlay", "test-password", 0, null, null, null, emptyList(), null,
        bluetoothHotspot = BluetoothHotspot.fromPeer("14:61:02:00:00:01", "BMW99093 CarPlay"),
        sourceGeneration = Iap2EndpointGeneration(),
        legacyWifiConfiguration = true,
    )

    @Test fun onlyOnLinkHostsCountAndDhcpFillsJustTheMissingIpv4Family() {
        val v6 = InetAddress.getByName("fe80::1")
        val v4 = InetAddress.getByName("172.16.222.97") as Inet4Address
        val dhcp = InetAddress.getByName("172.16.222.99") as Inet4Address
        val resolvers = listOf("0.0.0.0", "::", "127.0.0.1", "224.0.0.251", "8.8.8.8").map(InetAddress::getByName)
        fun known(extra: List<InetAddress>, server: Inet4Address?) =
            LegacyWifiAirplayFallback.hotspotHosts(listOf(v6), resolvers + extra, server) { it != "8.8.8.8" }
        assertEquals(setOf(v6.hostAddress), known(emptyList(), null))
        assertEquals(setOf(v6.hostAddress, dhcp.hostAddress), known(emptyList(), dhcp))
        assertEquals(setOf(v6.hostAddress, v4.hostAddress), known(listOf(v4), dhcp))
    }

    @Test fun ipv6GatewayDoesNotMaskTheCarPlayIpv4SenderFrom527() {
        val host = "172.16.222.97"
        val service = AirplayServiceProbe.Endpoint(host, 7000, "carplay._airplay._tcp.local", null,
            "mgu.local", listOf(host, "172.16.222.98"), directResponder = host)
        val known = setOf("fe80::1%wlan0")
        for (profile in listOf("bmw_id85", "bmw_id9", "bmw_id6", "generic")) {
            val policy = LegacyWifiAirplayFallback.ResponderPolicy.forProfile(profile)
            fun select(candidate: AirplayServiceProbe.Endpoint) =
                LegacyWifiAirplayFallback.endpoint(credentials, candidate, known, policy)
            val selected = checkNotNull(select(service)) { profile }
            assertEquals(listOf(host), selected.ipAddresses)
            assertEquals(7000, selected.airPlayPort)
            assertNull(selected.verifiedAirplayEndpoint("another", 22) { true })
            assertNull(selected.verifiedAirplayEndpoint(credentials.ssid, 22) { false })
            assertNotNull(selected.verifiedAirplayEndpoint(credentials.ssid, 22) { it == host })
            assertNull(selected.verifiedAirplayEndpoint(credentials.ssid, 23) { true })
            assertNull(select(service.copy(directResponder = null)))
            assertNull(select(service.copy(host = "172.16.222.98")))
            assertNull(select(service.copy(addresses = listOf("172.16.222.98"))))
            assertNull(select(service.copy(targetHost = "")))
            assertNull(select(service.copy(port = 0)))
            assertNull(select(service.copy(instance = "speaker._airplay._tcp.local")))
            assertNull(LegacyWifiAirplayFallback.endpoint(credentials, service, known + "172.16.222.99", policy))
        }
    }

    @Test fun selfReportedRouteRequiresFreshCredentialsAndDoesNotEnableDedicatedDiscovery() {
        val host = "172.16.222.97"
        val service = AirplayServiceProbe.Endpoint(host, 7000, "carplay._airplay._tcp.local", null,
            "mgu.local", directResponder = host)
        val reasons = mutableListOf<String>()
        fun select(profile: String, ip: String = host, source: CarPlayEndpoint = credentials) =
            LegacyWifiAirplayFallback.endpoint(source, service.copy(host = ip, addresses = listOf(ip), directResponder = ip),
                emptySet(), LegacyWifiAirplayFallback.ResponderPolicy.forProfile(profile)) { reasons += it }
        for (profile in listOf(HeadUnitProfiles.AUDI_MIB3.id, HeadUnitProfiles.CHERY_H3_ID)) {
            assertNull(select(profile))
            assertEquals("no_hotspot_match", reasons.last())
        }
        for (invalid in listOf("::", "0.0.0.0", "::1", "127.0.0.1", "224.0.0.251", "ff02::fb",
            "255.255.255.255", "receiver.local", "::ffff:172.16.222.97", "fe80::42")) {
            assertNull(invalid, select("generic", invalid))
        }
        assertNull(select("generic", source = credentials.copy(legacyWifiConfiguration = false)))
        assertNull(select("generic", source = credentials.copy(sourceGeneration = null)))
        assertNotNull(select("generic"))
        assertEquals("verified_sender", reasons.last())
        checkNotNull(credentials.sourceGeneration).retire()
        assertNull(select("generic"))
        assertEquals("stale_credentials", reasons.last())
    }

    @Test fun ipv4HostDoesNotMaskAnIndependentlyProvenIpv6Responder() {
        val policy = LegacyWifiAirplayFallback.ResponderPolicy.forProfile("generic")
        val v6 = "fe80::42%17"
        val service = AirplayServiceProbe.Endpoint(v6, 7010, "carplay._airplay._tcp.local", null,
            "car.local", listOf(v6, "fe80::43%17"), directResponder = v6)
        val known = setOf("172.16.222.97")
        fun select(hosts: Set<String>, endpoint: AirplayServiceProbe.Endpoint = service) =
            LegacyWifiAirplayFallback.endpoint(credentials, endpoint, hosts, policy)
        assertEquals(listOf(v6), select(known)?.ipAddresses)
        assertNull(select(known + "fe80::99"))
        assertNull(select(known, service.copy(directResponder = "fe80::42%18")))
        assertNull(select(known, service.copy(directResponder = null)))
    }

    @Test fun onlyBoxMayUseProvenResponderDifferentFromGatewayAndDns() {
        val peer = "192.168.50.2"
        val service = AirplayServiceProbe.Endpoint(peer, 5000, "carplay._airplay._tcp.local.", null,
            "sk_mainboard.local", listOf(peer, "192.168.50.3"), directResponder = peer)
        val known = setOf("192.168.50.1", "192.168.50.254")
        fun select(profile: String, hosts: Set<String>, candidate: AirplayServiceProbe.Endpoint = service) =
            LegacyWifiAirplayFallback.endpoint(credentials, candidate, hosts,
                LegacyWifiAirplayFallback.ResponderPolicy.forProfile(profile))
        for (profile in listOf("bmw_id85", "bmw_id9", "bmw_id6", "audi_mib3", "generic")) {
            assertNull(select(profile, known))
            assertEquals(5000, select(profile, setOf(peer))?.airPlayPort)
        }
        val box = HeadUnitProfiles.WIRELESS_BOX_ID
        val aibox = HeadUnitProfiles.ZHIDUOJING_AIBOX_ID
        for (hosts in listOf(known, emptySet())) {
            assertEquals(5000, select(aibox, hosts)?.airPlayPort)
            assertNull(select(aibox, hosts, service.copy(directResponder = null)))
            assertNull(select(aibox, hosts, service.copy(directResponder = "192.168.50.3")))
            val chosen = checkNotNull(select(box, hosts))
            assertEquals(listOf(peer), chosen.ipAddresses)
            assertEquals(5000, chosen.airPlayPort)
            assertSame(credentials.sourceGeneration, chosen.sourceGeneration)
            assertTrue(chosen.requiresBoundAirplayRoute)
            assertNull(chosen.verifiedAirplayEndpoint("other", 21) { true })
            assertNull(chosen.verifiedAirplayEndpoint(credentials.ssid, 21) { false })
            assertNotNull(chosen.verifiedAirplayEndpoint(credentials.ssid, 21) { it == peer })
            assertNull(chosen.verifiedAirplayEndpoint(credentials.ssid, 22) { true })
            assertNull(select(box, hosts, service.copy(directResponder = null)))
            assertNull(select(box, hosts, service.copy(directResponder = "192.168.50.3")))
            assertNull(select(box, hosts, service.copy(instance = "Speaker._airplay._tcp.local")))
            assertNull(select(box, hosts, service.copy(port = 0)))
            assertEquals(7191, select(box, hosts, service.copy(port = 7191))?.airPlayPort)
        }
        assertEquals(5000, select(box, setOf(peer), service.copy(directResponder = null))?.airPlayPort)
        val selected = checkNotNull(select(box, known))
        checkNotNull(credentials.sourceGeneration).retire()
        assertNull(selected.verifiedAirplayEndpoint(credentials.ssid, 21) { true })
    }

    @Test fun legacyDiscoveryDefersToPendingCtrlAckAtGraceAndDialBoundariesAndSpendsOneAttempt() {
        val inbox = CtrlInvitationInbox<Int, String, String> { _, _ -> }
        val epoch = checkNotNull(inbox.select(21))
        val discovery = LegacyWifiAirplayFallback<Int>()
        discovery.bind(21, credentials, 1)
        val binding = checkNotNull(discovery.binding)
        discovery.observeListener(binding, 1, 0)
        fun pending() = inbox.blocksAvailabilityOn(21)
        val first = checkNotNull(inbox.accept(epoch))
        assertTrue(inbox.beginAcknowledgement(first))
        assertFalse(discovery.beginBrowse(binding, 5_000, pending()))
        inbox.finishAcknowledgement(first)
        assertTrue(discovery.beginBrowse(binding, 5_001, pending()))
        val dial = LegacyWifiAirplayFallback.Dial()
        val second = checkNotNull(inbox.accept(epoch))
        assertTrue(inbox.beginAcknowledgement(second))
        assertFalse(dial.begin(::pending))
        inbox.finishAcknowledgement(second)
        assertTrue(dial.begin(::pending))
        assertFalse(dial.begin(::pending))
        assertFalse(discovery.beginBrowse(binding, 10_000, pending()))
    }

    @Test fun noGatewayAcceptsOnlyProvenCarPlayResponderAndOnlyWhenEnabled() {
        val host = "172.16.222.97"
        val service = AirplayServiceProbe.Endpoint(host, 7000, "CarPlay._airplay._tcp.local", null,
            "car.local", listOf("172.16.222.98", host), directResponder = host)
        fun select(candidate: AirplayServiceProbe.Endpoint, known: Set<String> = emptySet()) =
            LegacyWifiAirplayFallback.endpoint(credentials, candidate, known,
                LegacyWifiAirplayFallback.ResponderPolicy.forProfile("bmw_id85"))
        assertNull(LegacyWifiAirplayFallback.endpoint(credentials, service, emptySet()))
        assertNull(select(service.copy(directResponder = null)))
        assertNull(select(service.copy(instance = "Speaker._airplay._tcp.local")))
        assertNull(select(service, setOf("172.16.222.99")))
        val selected = requireNotNull(select(service))
        assertEquals(listOf(host), selected.ipAddresses)
        assertTrue(selected.requiresBoundAirplayRoute)
    }

    @Test fun givesCtrlAnInvitationWindowAndSpendsOnlyOneBrowsePerAttempt() {
        val fallback = LegacyWifiAirplayFallback<Int>()
        fallback.bind(21, credentials, carSelection = 1)
        val binding = checkNotNull(fallback.binding)
        assertFalse(fallback.beginBrowse(binding, 12_000L, invitationPending = false))
        fallback.observeListener(binding, generation = 1, now = 13_000L)
        assertFalse(fallback.beginBrowse(binding, 17_999L, invitationPending = false))
        assertFalse(fallback.beginBrowse(binding, 18_000L, invitationPending = true))
        assertTrue(fallback.beginBrowse(binding, 18_001L, invitationPending = false))
        assertFalse(fallback.beginBrowse(binding, 18_002L, invitationPending = false))
        fallback.bind(22, credentials, carSelection = 1)
        assertFalse(fallback.isCurrent(binding))
        assertNull(fallback.binding)
        assertTrue(fallback.ownsDiscoveryWindow)
    }

    @Test fun rebindOrRetiredBluetoothGenerationInvalidatesTheCandidate() {
        val fallback = LegacyWifiAirplayFallback<Int>()
        fallback.bind(21, credentials, carSelection = 1)
        val first = checkNotNull(fallback.binding)
        fallback.bind(21, credentials, carSelection = 1)
        assertSame(first, fallback.binding)
        fallback.bind(22, credentials, carSelection = 1)
        assertFalse(fallback.beginBrowse(first, 9_000L, invitationPending = false))
        val second = checkNotNull(fallback.binding)
        credentials.sourceGeneration!!.retire()
        assertFalse(fallback.isCurrent(second))
        assertFalse(fallback.beginBrowse(second, 9_000L, invitationPending = false))
    }

    @Test fun identicalCredentialsFromNewLinkNeedFreshBindingBeforeTheFirstBrowse() {
        val fallback = LegacyWifiAirplayFallback<Int>()
        fallback.bind(21, credentials, carSelection = 1)
        val previous = checkNotNull(fallback.binding)
        assertFalse(fallback.needsBinding(21, credentials, carSelection = 1))
        credentials.sourceGeneration!!.retire()
        val refreshed = credentials.copy(sourceGeneration = Iap2EndpointGeneration())
        assertTrue(fallback.needsBinding(21, refreshed, carSelection = 1))
        assertFalse(fallback.beginBrowse(previous, 6_000L, invitationPending = false))

        fallback.bind(21, refreshed, carSelection = 1)
        val current = checkNotNull(fallback.binding)
        assertSame(refreshed.sourceGeneration, current.credentials.sourceGeneration)
        fallback.observeListener(current, generation = 1, now = 3_000L)
        assertFalse(fallback.beginBrowse(current, 7_999L, invitationPending = false))
        assertTrue(fallback.beginBrowse(current, 8_000L, invitationPending = false))
        assertFalse(fallback.needsBinding(21, refreshed.copy(sourceGeneration = Iap2EndpointGeneration()), carSelection = 1))
    }

    @Test fun onlyFreshlyBoundBluetoothCredentialsWithoutAnEndpointArmDiscovery() {
        for (ineligible in listOf(credentials.copy(sourceGeneration = null), credentials.copy(bluetoothHotspot = null),
            credentials.copy(passphrase = null), credentials.copy(airPlayPort = 7000),
            credentials.copy(ipAddresses = listOf("172.16.224.1")), credentials.copy(fromInvite = true),
            credentials.copy(proactive = true), credentials.copy(legacyWifiConfiguration = false))) {
            val fallback = LegacyWifiAirplayFallback<Int>()
            fallback.bind(21, ineligible, carSelection = 1)
            assertNull(fallback.binding)
            assertFalse(fallback.ownsDiscoveryWindow)
        }
    }

    @Test fun reAdvertisedListenerStartsAFreshInvitationWindow() {
        val fallback = LegacyWifiAirplayFallback<Int>()
        fallback.bind(21, credentials, carSelection = 1)
        val binding = checkNotNull(fallback.binding)
        fallback.observeListener(binding, generation = 1, now = 100L)
        fallback.observeListener(binding, generation = 2, now = 4_000L)
        fallback.observeListener(binding, generation = 2, now = 4_500L)
        assertFalse(fallback.beginBrowse(binding, 5_100L, invitationPending = false))
        assertTrue(fallback.beginBrowse(binding, 9_000L, invitationPending = false))
    }

    @Test fun returningToTheSameTargetAndNetworkDoesNotReviveAnEarlierDiscoveryBinding() {
        val fallback = LegacyWifiAirplayFallback<Int>()
        fallback.bind(21, credentials, carSelection = 1)
        val first = checkNotNull(fallback.binding)
        assertTrue(fallback.isCurrent(first, carSelection = 1))
        assertFalse(fallback.isCurrent(first, carSelection = 2))
        assertFalse(fallback.isCurrent(first, carSelection = 3))
        assertTrue(fallback.needsBinding(21, credentials, carSelection = 3))
        fallback.bind(21, credentials, carSelection = 3)
        assertFalse(fallback.isCurrent(first, carSelection = 3))
        assertTrue(fallback.isCurrent(checkNotNull(fallback.binding), carSelection = 3))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun ctrlAndIap2ActivationWinBeforeConnectAndCanReuseTheSocketAfterConnectStarts() = runTest {
        val target = AirplayTarget("192.168.230.1", 7000, verifiedNetworkHandle = 21)
        for (ctrl in listOf(true, false)) {
            for (arrivesBeforeConnect in listOf(true, false)) {
                val dial = LegacyWifiAirplayFallback.Dial()
                var ctrlPending = false
                var iap2Pending = false
                fun pending() = ctrlPending || iap2Pending
                fun activate() { if (ctrl) ctrlPending = true else iap2Pending = true }
                var opened = 0
                val connector = AirplayEndpointConnector<Int>(current = { dial.allows(::pending) }, now = { 0L },
                    open = {
                        if (arrivesBeforeConnect) activate()
                        if (!dial.begin(::pending)) null else {
                            opened++
                            activate()
                            41
                        }
                    }, close = { error("A compatible in-flight dial must keep its socket") }, invalidate = {},
                    updates = { error("Single dial cannot open a second route") }, discover = { emptyList() }, pause = {},
                    networkHandle = 21)
                assertEquals(if (arrivesBeforeConnect) null else 41, connector.connectOnce(target)?.socket)
                assertEquals(if (arrivesBeforeConnect) 0 else 1, opened)
                assertFalse(dial.begin(::pending))
            }
        }
    }

    @Test fun usesAdvertisedPortAndOnlyTheHotspotInfrastructureAddress() {
        val service = AirplayServiceProbe.Endpoint("172.16.224.50", 7010, "carplay._airplay._tcp.local",
            null, "hu-omap.local", listOf("172.16.224.50", "172.16.224.1"))
        val discovered = checkNotNull(LegacyWifiAirplayFallback.endpoint(credentials, service, setOf("172.16.224.1")))
        assertEquals(listOf("172.16.224.1"), discovered.ipAddresses)
        assertEquals(7010, discovered.airPlayPort)
        assertSame(credentials.sourceGeneration, discovered.sourceGeneration)
        assertTrue(discovered.requiresBoundAirplayRoute)
        assertNull(LegacyWifiAirplayFallback.endpoint(credentials, service, setOf("172.16.224.2")))
        assertNull(LegacyWifiAirplayFallback.endpoint(credentials, service.copy(instance = "Other._airplay._tcp.local"),
            setOf("172.16.224.1")))
        assertNull(LegacyWifiAirplayFallback.endpoint(credentials, service.copy(port = 0), setOf("172.16.224.1")))
    }

    @Test fun defaultGatewayFallbackUsesTheSameBoundRouteAndOneDialAfterAnEmptyBrowse() {
        val fallback = LegacyWifiAirplayFallback<Int>()
        fallback.bind(21, credentials, carSelection = 1)
        val binding = checkNotNull(fallback.binding)
        fallback.observeListener(binding, generation = 1, now = 1_000L)
        assertTrue(fallback.beginBrowse(binding, 6_000L, invitationPending = false))
        val gateway = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1)) as Inet4Address
        val candidate = checkNotNull(LegacyWifiAirplayFallback.gatewayEndpoint(credentials, gateway, 7000))
        assertSame(credentials.sourceGeneration, candidate.sourceGeneration)
        assertTrue(candidate.requiresBoundAirplayRoute)
        assertNull(candidate.verifiedAirplayEndpoint(credentials.ssid, 21L) { false })
        val verified = checkNotNull(candidate.verifiedAirplayEndpoint(credentials.ssid, 21L) { it == "10.0.0.1" })
        assertEquals(listOf("10.0.0.1"), verified.ipAddresses)
        assertEquals(7000, verified.airPlayPort)
        assertFalse(fallback.beginBrowse(binding, 7_000L, invitationPending = false))
        val dial = LegacyWifiAirplayFallback.Dial()
        assertFalse(dial.begin { true })
        assertTrue(dial.begin { false })
        assertFalse(dial.begin { false })
        val unspecified = InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0)) as Inet4Address
        assertNull(LegacyWifiAirplayFallback.gatewayEndpoint(credentials, unspecified, 7000))
    }

    @Test fun selectsOneVerifiedAddressFromTheSameDualStackService() {
        val ipv6 = "fe80::1%wlan0"
        val ipv4 = "172.16.224.1"
        val service = AirplayServiceProbe.Endpoint(ipv6, 7010, "carplay._airplay._tcp.local",
            null, "hu-omap.local", listOf(ipv6, ipv4, "172.16.224.30"))
        val candidate = checkNotNull(LegacyWifiAirplayFallback.endpoint(credentials, service, setOf("fe80::1", ipv4)))
        assertEquals(listOf(ipv6, ipv4), candidate.ipAddresses)
        assertEquals(listOf(ipv4), candidate.singlePreferredHost()?.ipAddresses)
        val verifiedIpv6 = candidate.verifiedAirplayEndpoint(credentials.ssid, 21L, isOnLink = { it == ipv6 })
        assertEquals(listOf(ipv6), verifiedIpv6?.singlePreferredHost()?.ipAddresses)
        assertEquals(7010, verifiedIpv6?.airPlayPort)
    }

    @Test fun lateDualStackReportCanConfirmTheExistingSocketWithoutChangingItsPortOrNetwork() {
        val ipv6 = "fe80::1%wlan0"
        val ipv4 = "192.168.230.1"
        val connected = AirplayTarget(ipv6, 7010, verifiedNetworkHandle = 21)
        val report = credentials.copy(airPlayPort = 7010, ipAddresses = listOf(ipv4, ipv6), requiresBoundAirplayRoute = true,
            airplayRouteBinding = io.github.hypercar.iap2.AirplayRouteBinding())
        val verified = checkNotNull(report.verifiedAirplayEndpoint(credentials.ssid, 21) { true })
        assertEquals(ipv4, verified.preferredAirplayHost())
        assertEquals(ipv6, verified.hostMatchingAirplayRoute(connected))
        assertNull(verified.hostMatchingAirplayRoute(connected.copy(port = 7000)))
        assertNull(verified.hostMatchingAirplayRoute(connected.copy(verifiedNetworkHandle = 22)))
        assertNull(verified.hostMatchingAirplayRoute(connected.copy(host = "fe80::1%other")))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun finalHandoffReusesOnlyTheSocketForTheResolvedAddressAndPort() = runTest {
        val host = "192.168.230.1"
        val other = "192.168.230.2"
        val source = Iap2EndpointGeneration()
        val default = AirplayTarget(host, 7000, 21)
        val advertised = default.copy(port = 7010)
        val reported = advertised.copy(sourceGeneration = source)
        data class Case(val opened: AirplayTarget, val invite: String?, val report: AirplayTarget?, val reuse: Boolean)
        val cases = listOf(
            Case(default, host, null, true),
            Case(advertised, host, null, true), // The invitation supplies an address, and the SRV port was already verified.
            Case(advertised, null, reported, true),
            Case(default, null, reported, false),
            Case(advertised, host, reported, true),
            Case(default, host, reported, false),
            Case(advertised, other, reported, false),
            Case(default, host, reported.copy(host = other), true),
        )
        for ((opened, invite, report, reuse) in cases) {
            val originalFd = 41
            var closed = 0
            var checks = 0
            val adopted = mutableListOf<Int>()
            var confirmed = opened
            val result = runCatching {
                handOffControlSocket(Mutex(), Any(), closeUnclaimed = { closed++ }, checkCurrent = {
                    if (++checks == 2) confirmed = opened.confirmAirplayHandoff(invite, report)
                }, prepare = { originalFd }, sourceGeneration = { confirmed.sourceGeneration }) { fd, transfer ->
                    transfer { adopted += fd }
                }
            }
            assertEquals(2, checks)
            if (reuse) {
                result.getOrThrow()
                assertEquals(listOf(originalFd), adopted)
                assertEquals(0, closed)
                if (report?.host == host) assertSame(source, confirmed.sourceGeneration)
            } else {
                assertTrue(result.exceptionOrNull() is AirplayEndpointChanged)
                assertTrue(adopted.isEmpty())
                assertEquals(1, closed)
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun verifiedInviteAndSimultaneousReportOnlyReplaceTheSocketOnce() = runTest {
        val host = "192.168.230.1"
        val opened = AirplayTarget(host, 7000, 21, credentials.sourceGeneration)
        for (newPort in listOf(7000, 7010)) {
            val fallback = LegacyWifiAirplayFallback<Long>()
            fallback.bind(21, credentials, carSelection = 1)
            val inbox = CtrlInvitationInbox<Long, String, CtrlInvitation<Long>>() { _, _ -> }
            val epoch = checkNotNull(inbox.select(21))
            val invite = CtrlInvitation(host, 0, epoch, null)
            val receipt = checkNotNull(inbox.accept(epoch))
            inbox.addresses(epoch, setOf("local"))
            val report = opened.copy(port = newPort)
            val closed = mutableListOf<Int>()
            val adopted = mutableListOf<Int>()
            val handoff = runCatching {
                handOffControlSocket(Mutex(), Any(), closeUnclaimed = { closed += 41 }, checkCurrent = {
                    val pending = inbox.pendingRoute() ?: inbox.latest.get()
                    opened.confirmAirplayHandoff(pending?.host, report.takeIf { pending != null })
                }, prepare = { 41 }) { fd, transfer ->
                    assertTrue(inbox.beginAcknowledgement(receipt))
                    inbox.acknowledge(receipt, "local", invite)
                    assertNull(inbox.latest.get())
                    assertSame(invite, inbox.pendingRoute())
                    transfer { adopted += fd }
                }
            }
            if (newPort == opened.port) {
                handoff.getOrThrow()
                assertEquals(listOf(41), adopted)
                assertTrue(closed.isEmpty())
                continue
            }
            val changed = handoff.exceptionOrNull() as AirplayPortChanged
            assertTrue(adopted.isEmpty())
            assertEquals(listOf(41), closed)
            val single = checkNotNull(fallback.reservePortRedial(21, 1, changed.route, inbox.pendingRoute()))
            val dials = mutableListOf<AirplayTarget>()
            val connector = AirplayEndpointConnector<Int>(current = { true }, now = { 0 }, open = { target ->
                assertEquals(listOf(41), closed)
                assertTrue(single.begin())
                dials += target
                null // The refused new port may not enter the ordinary retry loop.
            }, close = {}, invalidate = {}, updates = { error("single dial cannot retry") },
                discover = { error("single dial cannot discover again") }, pause = {})
            assertNull(connector.connectOnce(single.route))
            assertEquals(listOf(report), dials)
            assertFalse(single.begin())
            inbox.advertise(epoch)
            assertSame(invite, inbox.latest.get())
            val attempted = checkNotNull(fallback.attemptedPortRedial(21, 1))
            assertTrue(attempted.matches(report, inbox.latest.get()))
            assertTrue(attempted.matches(credentials.copy(airPlayPort = newPort, ipAddresses = listOf(host))))
            assertFalse(attempted.matches(report, CtrlInvitation(host, 1, epoch, null)))
            assertNull(fallback.attemptedPortRedial(21, 2))
            assertNull(fallback.reservePortRedial(21, 1, report, invite))
        }
    }
}
