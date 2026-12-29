package io.github.hypercar.net

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import org.junit.Assert.*
import org.junit.Test

class AirplayDnsRecordsTest {
    private fun name(value: String): ByteArray = ByteArrayOutputStream().apply {
        value.split('.').forEach { write(it.length); write(it.toByteArray()) }; write(0)
    }.toByteArray()
    private fun rr(owner: String, type: Int, ttl: Int, body: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        val out = DataOutputStream(this); out.write(name(owner)); out.writeShort(type); out.writeShort(0x8001)
        out.writeInt(ttl); out.writeShort(body.size); out.write(body)
    }.toByteArray()
    private fun packet(answers: List<ByteArray> = emptyList(), extra: List<ByteArray> = emptyList()): ByteArray =
        ByteArrayOutputStream().apply {
            val out = DataOutputStream(this); out.writeShort(0); out.writeShort(0x8400); out.writeShort(0)
            out.writeShort(answers.size); out.writeShort(0); out.writeShort(extra.size)
            (answers + extra).forEach { out.write(it) }
        }.toByteArray()
    private val instance = "BMW._airplay._tcp.local"
    private fun pointer(ttl: Int = 120, target: String = instance) =
        rr("_airplay._tcp.local", 12, ttl, name(target))
    private fun srv(port: Int, ttl: Int = 120) = rr(instance, 33, ttl,
        byteArrayOf(0, 0, 0, 0, (port shr 8).toByte(), port.toByte()) + name("car.local"))
    private fun address(ttl: Int = 120) = rr("car.local", 1, ttl, byteArrayOf(192.toByte(), 168.toByte(), 1, 2))
    private fun AirplayDnsRecords.feed(bytes: ByteArray) = accept(bytes, bytes.size)

    @Test fun dualStackHandoffNeedsLiveRecordsFromOneAdvertisedResponder() {
        var now = 0L
        val records = AirplayDnsRecords { now }
        val ipv6 = java.net.InetAddress.getByName("fd30::1")
        fun aaaa(host: String = "car.local", ttl: Int = 120) = rr(host, 28, ttl, ipv6.address)
        fun submit(vararg answers: ByteArray, peer: String = "192.168.1.2") {
            val data = packet(answers.toList())
            records.accept(data, data.size, peer = peer)
        }
        fun proof() = records.first()?.dualStackAddresses.orEmpty()
        submit(pointer(), srv(7000), address(), aaaa("speaker.local"))
        assertTrue(proof().isEmpty())
        submit(aaaa(), peer = "192.168.1.3")
        assertEquals(2, records.first()!!.addresses.size)
        assertTrue(proof().isEmpty())
        submit(aaaa(ttl = 1))
        assertEquals(listOf("192.168.1.2", ipv6.hostAddress), proof())
        now = 1001
        assertTrue(proof().isEmpty())
        submit(aaaa())
        submit(aaaa(ttl = 0))
        assertTrue(proof().isEmpty())
        submit(aaaa())
        submit(srv(7001))
        assertTrue(proof().isEmpty())
    }

    @Test fun duplicateMulticastReplyViaScopedIpv6KeepsBothFamilies() {
        val records = AirplayDnsRecords()
        fun v6(ip: String) = rr("car.local", 28, 120, java.net.InetAddress.getByName(ip).address)
        val data = packet(listOf(pointer()), listOf(srv(7000), address(), v6("fe80::1"), v6("fd30::1")))
        for (peer in listOf("192.168.1.2", "fe80::1%wlan0")) {
            records.accept(data, data.size, scopeId = 23, peer = peer)
            val proof = records.first()!!.dualStackAddresses
            assertEquals(3, proof.size)
            assertTrue(proof.any { EndpointScope.sameAddressOnNetwork(it, "fd30::1") })
        }
        val ambiguous = packet(listOf(rr("car.local", 1, 120, byteArrayOf(10, 2, 3, 4))))
        records.accept(ambiguous, ambiguous.size, peer = "fe80::1%wlan0")
        assertTrue(records.first()!!.dualStackAddresses.isEmpty())
    }

    @Test fun boxKeepsOnlyLiveIpv4ProofAcrossDuplicateIpv6Announcements() {
        var now = 0L
        val box = AirplayDnsRecords(preserveDirectIpv4 = true) { now }
        val normal = AirplayDnsRecords { now }
        val peer = "192.168.50.2"
        val label = "carplay._airplay._tcp.local"
        val host = "sk_mainboard.local"
        fun boxSrv(port: Int, ttl: Int) = rr(label, 33, ttl,
            byteArrayOf(0, 0, 0, 0, (port shr 8).toByte(), port.toByte()) + name(host))
        fun announce(sender: String, ttl: Int) {
            val data = packet(listOf(pointer(ttl, label), boxSrv(5000, ttl),
                rr(host, 1, ttl, byteArrayOf(192.toByte(), 168.toByte(), 50, 1)),
                rr(host, 1, ttl, byteArrayOf(192.toByte(), 168.toByte(), 50, 2))))
            for (records in listOf(box, normal)) records.accept(data, data.size, peer = sender)
        }
        announce(peer, 1)
        now = 100
        announce("fe80::2%17", 120)
        val selected = checkNotNull(box.first())
        assertEquals(peer, selected.host)
        assertEquals("192.168.50.1", normal.first()!!.host)
        assertEquals(peer, selected.directResponder)
        assertEquals(5000, selected.port)
        assertEquals("fe80::2%17", selected.srvResponder)
        assertNull(normal.first()!!.directResponder)
        now = 1_001
        assertNull(box.first()!!.directResponder)
        announce(peer, 120)
        val conflict = packet(listOf(boxSrv(5001, 120)))
        box.accept(conflict, conflict.size, peer = peer)
        assertNull(box.first()!!.directResponder)
        announce(peer, 0)
        assertNull(box.first()?.directResponder)
    }

    @Test fun cheryIpv6RepeatDoesNotExtendTheIpv4Proof() {
        var now = 0L
        val records = AirplayDnsRecords(preserveDirectIpv4 = true, verifyByFamily = true) { now }
        val v4 = "192.168.1.2"
        val ip = java.net.InetAddress.getByName("fe80::1")
        val v6 = ip.hostAddress + "%9"
        fun announce(peer: String, ttl: Int) {
            val bytes = packet(listOf(pointer(ttl), srv(7000, ttl), address(ttl), rr("car.local", 28, ttl, ip.address)))
            records.accept(bytes, bytes.size, scopeId = 9, peer = peer)
        }
        announce(v4, 1)
        now = 20
        announce(v6, 120)
        val selected = checkNotNull(records.first())
        assertEquals(v4, selected.directResponder)
        assertEquals(v6, selected.srvResponder)
        assertEquals(setOf(v4, v6), selected.dualStackAddresses.toSet())
        assertEquals(1_000L, selected.proofExpiresAtMs)
        now = 1001
        assertNull(records.first { it.directResponder == v4 })
    }

    @Test fun cheryInterleavedFamiliesKeepTheDirectHotspotAndTheShortestProofLifetime() {
        val v4 = "192.168.1.2"
        val ip = java.net.InetAddress.getByName("fe80::1")
        val v6 = ip.hostAddress + "%9"
        for (last in listOf(v4, v6)) {
            val records = AirplayDnsRecords(preserveDirectIpv4 = true, verifyByFamily = true) { 50L }
            val other = if (last == v4) v6 else v4
            val aaaa = rr("car.local", 28, 120, ip.address)
            fun send(peer: String, vararg answers: ByteArray) {
                val data = packet(answers.toList())
                records.accept(data, data.size, scopeId = 9, peer = peer)
            }
            send(last, pointer(), address(), aaaa)
            send(other, pointer(), srv(7000), address(), aaaa)
            send(last, srv(7000, 2))
            val selected = checkNotNull(records.first())
            assertEquals(v4, selected.host)
            assertEquals(v4, selected.directResponder)
            assertEquals(last, selected.srvResponder)
            assertEquals(setOf(v4, v6), selected.dualStackAddresses.toSet())
            assertEquals(2_050L, selected.proofExpiresAtMs)
        }
    }

    @Test fun cheryWithdrawnOrExpiredReplacementCannotReviveAnEarlierPort() {
        for (withdraw in listOf(true, false)) {
            var now = 0L
            val records = AirplayDnsRecords(preserveDirectIpv4 = true, verifyByFamily = true) { now }
            val v4 = "192.168.1.2"
            val ip = java.net.InetAddress.getByName("fe80::1")
            val v6 = ip.hostAddress + "%9"
            fun send(peer: String, port: Int, ttl: Int) {
                val data = packet(listOf(pointer(), srv(port, ttl), address(), rr("car.local", 28, 120, ip.address)))
                records.accept(data, data.size, scopeId = 9, peer = peer)
            }
            send(v4, 7000, 120)
            now = 10
            send(v6, 7100, 1)
            assertNull(records.first { it.directResponder != null })
            if (withdraw) send(v6, 7100, 0) else now = 1_011
            assertNull(records.first { it.directResponder != null })
            send(v4, 7000, 120)
            assertEquals(7000, records.first { it.directResponder == v4 }?.port)
        }
    }

    @Test fun legacyCarPlayProofFrom527RequiresCompleteAnswersEvenWhenSplit() {
        val carPlay = "CarPlay._airplay._tcp.local"
        val peer = "172.16.222.97"
        val ptr = pointer(target = carPlay)
        val service = rr(carPlay, 33, 120, byteArrayOf(0, 0, 0, 0, 0x1b, 0x58) + name("mgu.local"))
        val ip = rr("mgu.local", 1, 120, java.net.InetAddress.getByName(peer).address)
        val full = packet(listOf(ptr), listOf(service, ip))
        val records = AirplayDnsRecords(verifyByFamily = true)
        fun send(bytes: ByteArray, sender: String? = peer) = records.accept(bytes, bytes.size, peer = sender)
        fun proof() = records.first { it.directResponder != null }
        send(full.copyOf(full.size - 1))
        send(full.copyOf().also { it[2] = 0x86.toByte() }) // TC
        send(full, null)
        assertNull(proof())
        send(packet(listOf(ptr, service)))
        send(packet(listOf(ip)), "172.16.222.98")
        assertNull(proof())
        send(packet(listOf(ip)))
        send(full, "fe80::1%17")
        val result = checkNotNull(proof())
        assertEquals(peer, result.directResponder)
        assertEquals("carplay._airplay._tcp.local", result.instance)
        assertEquals("mgu.local", result.targetHost)
        assertEquals(7000, result.port)
    }

    @Test fun legacyBrowseRequiresLiveUniqueSameSenderProofPerFamily() {
        var time = 0L
        val records = AirplayDnsRecords(verifyByFamily = true) { time }
        val v4 = "192.168.1.2"
        val v6 = "fe80::42%17"
        val aaaa = rr("car.local", 28, 120, java.net.InetAddress.getByName("fe80::42").address)
        fun send(peer: String?, vararg answers: ByteArray) {
            val data = packet(answers.toList())
            records.accept(data, data.size, scopeId = 17, peer = peer)
        }
        fun proof(ip: String) = records.first {
            it.directResponder == it.host && EndpointScope.sameAddressOnNetwork(ip, it.host)
        }
        send(v4, pointer(), srv(7000), aaaa)
        assertNull(proof(v6))
        send(v6, aaaa)
        assertNull(proof(v6))
        send(v4, address(ttl = 1))
        send(v6, pointer(), srv(7000), aaaa, address())
        assertNotNull(proof(v4))
        assertNotNull(proof(v6))
        time = 1_001
        assertNull(proof(v4))
        assertNotNull(proof(v6))
        send(v6, srv(7001))
        assertNull(proof(v6))
        send(v6, pointer(0))
        assertNull(proof(v6))
    }

    @Test fun shortDuplicateDoesNotExpireLongerLivedProofOrResurrectFlushedPorts() {
        var time = 0L
        val records = AirplayDnsRecords(verifyByFamily = true) { time }
        val v4 = "192.168.1.2"
        val v6 = "fe80::42%17"
        fun announce(peer: String, ttl: Int) {
            val data = packet(listOf(pointer(ttl), srv(7000, ttl), address(ttl)))
            records.accept(data, data.size, scopeId = 17, peer = peer)
        }
        announce(v4, 120)
        time = 1_050
        announce(v6, 1)
        time += 1_001
        assertEquals(v4, records.first()?.directResponder)
        announce(v6, 60)
        time += 1_001
        val update = packet(listOf(srv(7001)))
        records.accept(update, update.size, peer = v4)
        time += 1_001
        assertEquals(7001, records.first()?.port)
        assertEquals(v4, records.first()?.directResponder)
    }

    @Test fun familyBrowseExcludesWithdrawnAddressesAndPortsEvenForHotspotMatches() {
        for (goodbye in listOf(srv(7000, 0), address(0))) {
            val records = AirplayDnsRecords(verifyByFamily = true)
            records.feed(packet(listOf(pointer(), srv(7000), address())))
            records.feed(packet(listOf(goodbye)))
            assertNull(records.first())
            records.feed(packet(listOf(srv(7000), address())))
            assertEquals(7000, records.first()?.port)
        }
    }

    @Test fun legacyProofCannotUseAnotherScopeAnUnattributedPacketOrAnExpiredRecord() {
        val aaaa = rr("car.local", 28, 120, java.net.InetAddress.getByName("fe80::42").address)
        for (peer in listOf(null, "fe80::42%18", "fe80::43%17")) {
            val records = AirplayDnsRecords(verifyByFamily = true)
            val bytes = packet(listOf(pointer(), srv(7000), aaaa))
            records.accept(bytes, bytes.size, scopeId = 17, peer = peer)
            assertNull(records.first { it.directResponder != null })
        }
        for (goodbye in listOf(pointer(0), srv(7000, 0), address(0))) {
            val records = AirplayDnsRecords(verifyByFamily = true)
            val bytes = packet(listOf(pointer(), srv(7000), address()))
            records.accept(bytes, bytes.size, peer = "192.168.1.2")
            assertNotNull(records.first()?.directResponder)
            val bye = packet(listOf(goodbye))
            records.accept(bye, bye.size, peer = "192.168.1.2")
            assertNull(records.first { it.directResponder != null })
        }
    }

    @Test fun directResponderRequiresLiveListingServiceAndAddressFromSameHost() {
        val records = AirplayDnsRecords()
        fun submit(rr: ByteArray, peer: String = "192.168.1.2") {
            val bytes = packet(listOf(rr))
            records.accept(bytes, bytes.size, peer = peer)
        }
        submit(srv(7000))
        submit(address())
        assertNull(records.first()!!.directResponder)
        submit(pointer(), "192.168.1.3")
        assertNull(records.first()!!.directResponder)
        submit(pointer())
        assertEquals("192.168.1.2", records.first()!!.directResponder)
        submit(srv(7010), "192.168.1.3")
        assertNull(records.first()!!.directResponder)
        submit(srv(7010))
        submit(address(0))
        assertNull(records.first()?.directResponder)
    }

    @Test fun aRejectedSpeakerDoesNotHideTheNextSoftwareReceiver() {
        val records = AirplayDnsRecords()
        records.feed(packet(listOf(srv(7000)), listOf(address())))
        val winplay = "WinPlay._airplay._tcp.local"
        records.feed(packet(listOf(rr(winplay,33,120,byteArrayOf(0,0,0,0,0x42,0x68) + name("pc.local"))),
            listOf(rr("pc.local",1,120,byteArrayOf(192.toByte(),168.toByte(),1,206.toByte())))))
        val result = records.first { it.instance.startsWith("winplay.") }!!
        assertEquals("192.168.1.206",result.host)
        assertEquals(17000,result.port)
        assertNull(records.first { it.instance.startsWith("diplay.") })
    }

    @Test fun resolvesSrvTargetAfterSixBytePrefixAndAdditionalAddress() {
        val records = AirplayDnsRecords()
        records.feed(packet(listOf(srv(17000)), listOf(address())))
        val endpoint = records.first()!!
        assertEquals("192.168.1.2", endpoint.host); assertEquals(17000, endpoint.port)
        assertEquals(instance.lowercase(), endpoint.instance)
    }

    @Test fun splitRepliesPortReplacementGoodbyeAndExpiry() {
        var time = 0L; val records = AirplayDnsRecords { time }
        records.feed(packet(extra = listOf(address()))); assertNull(records.first())
        records.feed(packet(listOf(srv(7000, 1)))); assertEquals(7000, records.first()!!.port)
        records.feed(packet(listOf(srv(17000, 1)))); assertEquals(17000, records.first()!!.port)
        records.feed(packet(listOf(srv(17000, 0)))); time = 1000; assertNull(records.first())
        records.feed(packet(listOf(srv(17000, 1)))); time = 2000; assertNull(records.first())
    }

    @Test fun compressedNamesResolveAndMalformedPacketsDoNotPublishPartialState() {
        val records = AirplayDnsRecords()
        // Target name points to owner at byte 12. It need only be a legal name for this parser.
        val sr = rr(instance, 33, 120, byteArrayOf(0, 0, 0, 0, 0x1b, 0x58, 0xc0.toByte(), 12))
        val a = rr(instance, 1, 120, byteArrayOf(10, 0, 0, 2))
        records.feed(packet(listOf(sr), listOf(a))); assertEquals("10.0.0.2", records.first()!!.host)
        val broken = AirplayDnsRecords(); val valid = packet(listOf(srv(17000)), listOf(address()))
        broken.feed(valid.copyOf(valid.size - 1)); assertNull(broken.first())
        broken.feed(ByteArray(5)); assertNull(broken.first())
        // Self-referencing compressed owner is bounded and discarded.
        broken.feed(byteArrayOf(0,0,0x84.toByte(),0,0,0,0,1,0,0,0,0,0xc0.toByte(),12) + ByteArray(12))
        assertNull(broken.first())
    }
    @Test fun everyAddressOfOneInstanceGetsAChanceAndGoodbyeRemovesOnlyItsAddress() {
        var time = 0L; val records = AirplayDnsRecords { time }
        val second = rr("car.local", 1, 120, byteArrayOf(10,0,0,3))
        records.feed(packet(listOf(srv(7000)), listOf(address(), second)))
        assertEquals("192.168.1.2", records.first { it.host == "192.168.1.2" }?.host)
        assertEquals("10.0.0.3", records.first { it.host == "10.0.0.3" }?.host)
        assertEquals(listOf("10.0.0.3", "192.168.1.2"), records.first { it.host == "10.0.0.3" }?.addresses)
        records.feed(packet(listOf(rr("car.local",1,0,byteArrayOf(10,0,0,3)))))
        time = 1000
        assertEquals("192.168.1.2", records.first()?.host)
    }

    @Test fun aaaaOnlyReceiverResolvesWithoutInternetDns() {
        val records = AirplayDnsRecords()
        val ipv6 = byteArrayOf(0x20,1,0xd.toByte(),0xb8.toByte(),0,0,0,0,0,0,0,0,0,0,0,1)
        records.feed(packet(listOf(srv(7000)), listOf(rr("car.local",28,120,ipv6))))
        assertEquals("2001:db8:0:0:0:0:0:1", records.first()?.host)
    }

    @Test fun cacheFlushReplacesPreviousAddressSetButKeepsAllSiblingsInPacket() {
        var time = 0L; val records = AirplayDnsRecords { time }
        records.feed(packet(listOf(srv(7000)), listOf(address())))
        time = 1001
        records.feed(packet(listOf(rr("car.local",1,120,byteArrayOf(10,0,0,2)),
            rr("car.local",1,120,byteArrayOf(10,0,0,3)))))
        time = 2001
        assertNull(records.first { it.host == "192.168.1.2" })
        assertNotNull(records.first { it.host == "10.0.0.2" })
        assertNotNull(records.first { it.host == "10.0.0.3" })
    }

    @Test fun ptrDiscoveryActivelyResolvesServiceTxtAndThenBothHostFamilies() {
        val records = AirplayDnsRecords()
        records.feed(packet(listOf(rr("_airplay._tcp.local",12,120,name(instance)))))
        assertTrue(records.pendingQuestions().contains(AirplayDnsRecords.Question(instance.lowercase(),33)))
        assertTrue(records.pendingQuestions().contains(AirplayDnsRecords.Question(instance.lowercase(),16)))
        records.feed(packet(listOf(srv(7000))))
        assertTrue(records.pendingQuestions().contains(AirplayDnsRecords.Question("car.local",1)))
        assertTrue(records.pendingQuestions().contains(AirplayDnsRecords.Question("car.local",28)))
        records.feed(packet(listOf(rr("_airplay._tcp.local",12,0,name(instance)))))
        assertTrue(records.pendingQuestions().contains(AirplayDnsRecords.Question("car.local", 1)))
    }

    @Test fun linkLocalIpv6UsesReceivingInterfaceScope() {
        val records = AirplayDnsRecords()
        val ipv6 = ByteArray(16).apply { this[0]=0xfe.toByte(); this[1]=0x80.toByte(); this[15]=1 }
        val bytes = packet(listOf(srv(7000)),listOf(rr("car.local",28,120,ipv6)))
        records.accept(bytes, bytes.size, 7)
        assertEquals("fe80:0:0:0:0:0:0:1%7", records.first()?.host)
    }    @Test fun splitCacheFlushRepliesKeepAddressesReceivedWithinOneSecond() {
        var time = 0L; val records = AirplayDnsRecords { time }
        records.feed(packet(listOf(srv(7000)), listOf(address())))
        time = 100
        records.feed(packet(listOf(rr("car.local",1,120,byteArrayOf(10,0,0,3)))))
        assertEquals(listOf("192.168.1.2", "10.0.0.3"), records.first()?.addresses)
    }

    @Test fun goodbyeKeepsRecordForOneSecondAndAnnouncementCanRescueIt() {
        var time = 0L; val records = AirplayDnsRecords { time }
        records.feed(packet(listOf(srv(7000)),listOf(address())))
        records.feed(packet(listOf(address(0))))
        assertNotNull(records.first())
        time = 999; assertNotNull(records.first())
        records.feed(packet(listOf(address())))
        time = 1000; assertNotNull(records.first())
        records.feed(packet(listOf(address(0))))
        time = 2000; assertNull(records.first())
    }

    @Test fun ptrGoodbyeWithdrawsOnlyThatInstanceAndReappearanceResolvesTheNewPort() {
        var time = 0L
        val records = AirplayDnsRecords { time }
        val sibling = "Other._airplay._tcp.local"
        val siblingSrv = rr(sibling, 33, 120, byteArrayOf(0,0,0,0,0x1b,0x59) + name("car.local"))
        records.feed(packet(listOf(pointer(), srv(7000), pointer(target = sibling), siblingSrv, address())))
        val matchCar: (AirplayDnsRecords.Endpoint) -> Boolean = { it.instance == instance.lowercase() }
        assertEquals(7000, records.first(matchCar)?.port)

        records.feed(packet(listOf(pointer(ttl = 0))))
        assertNull(records.first(matchCar))
        assertEquals(7001, records.first()?.port)

        time = 1000
        // Reannouncement arrives before the SRV with the changed port.
        records.feed(packet(listOf(pointer())))
        assertNull(records.first(matchCar))
        assertTrue(records.pendingQuestions().contains(AirplayDnsRecords.Question(instance.lowercase(), 33)))
        records.feed(packet(listOf(srv(17000))))
        assertEquals(17000, records.first(matchCar)?.port)
    }

    @Test fun ptrRescueWithinGraceReactivatesTheCachedService() {
        var time = 0L
        val records = AirplayDnsRecords { time }
        records.feed(packet(listOf(pointer(), srv(7000), address())))
        records.feed(packet(listOf(pointer(ttl = 0))))
        assertNull(records.first())
        time = 999
        records.feed(packet(listOf(pointer())))
        time = 1000
        assertEquals(7000, records.first()?.port)
    }

    @Test fun expiredPtrDoesNotHideFreshSrvInThePacketBeforeReannouncement() {
        var time = 0L
        val records = AirplayDnsRecords { time }
        records.feed(packet(listOf(pointer(ttl = 1), srv(7000), address())))
        time = 1000
        records.feed(packet(listOf(srv(17000))))
        assertNull(records.first())
        records.feed(packet(listOf(pointer())))
        assertEquals(17000, records.first()?.port)
    }

    @Test fun newerSrvDuringGoodbyeGraceSurvivesForTheNextPtr() {
        var time = 0L
        val records = AirplayDnsRecords { time }
        records.feed(packet(listOf(pointer(), srv(7000), address())))
        time = 100
        records.feed(packet(listOf(pointer(ttl = 0))))
        time = 900
        records.feed(packet(listOf(srv(17000))))
        time = 1100
        records.feed(packet(listOf(pointer())))
        assertEquals(17000, records.first()?.port)
    }
}
