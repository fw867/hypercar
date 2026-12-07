package io.github.hypercar.net

import java.io.IOException
import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test

class EndpointScopeTest {
    @Test fun localProbesCannotCountAsCarPlayCtrlPeers() {
        for (local in listOf("127.0.0.1", "127.0.0.2", "::1", "::ffff:127.0.0.1", "0.0.0.0", "::")) {
            assertFalse(local, EndpointScope.isRemoteCtrlPeer(InetAddress.getByName(local)))
        }
        assertFalse(EndpointScope.isRemoteCtrlPeer(null))
        assertTrue(EndpointScope.isRemoteCtrlPeer(InetAddress.getByName("172.16.224.1")))
        assertTrue(EndpointScope.isRemoteCtrlPeer(InetAddress.getByName("fe80::1")))
    }

    @Test fun invitationsKeepNumericIpv6ScopeRatherThanFallingThroughToAnotherAirplayDevice() {
        for (host in listOf("192.168.1.206", "fe80::dcf9:473e:5524:40f8%wlan0", "2001:db8::1", "::ffff:192.168.1.206"))
            assertEquals(host, EndpointScope.invitationHost(host))
        assertEquals("fe80::1%wlan0", EndpointScope.onNetwork(EndpointScope.invitationHost("fe80::1")!!, "wlan0"))
        for (host in listOf(null, "", "?", "receiver.local", "999.1.1.1", "fe80::1%", "192.168.1.206%wlan0"))
            assertNull(EndpointScope.invitationHost(host))
    }

    @Test fun allLinkLocalPrefixVariantsUseTheSessionInterface() {
        for (prefix in listOf("fe80", "fe81", "fe9f", "fea1", "febf", "FE80")) {
            assertEquals("$prefix::123%wlan1", EndpointScope.onNetwork("$prefix::123", "wlan1"))
        }
    }
    @Test fun explicitScopeIpv4AndGlobalIpv6ArePreserved() {
        assertEquals("fe80::1%wlan2", EndpointScope.onNetwork("fe80::1%wlan2", "wlan0"))
        assertEquals("192.168.1.1", EndpointScope.onNetwork("192.168.1.1", null))
        assertEquals("2001:db8::1", EndpointScope.onNetwork("2001:db8::1", null))
        assertEquals("fec0::1", EndpointScope.onNetwork("fec0::1", null))
    }

    @Test fun comparisonOnOneNetworkAcceptsNamedAndNumericScopeForTheSamePeer() {
        assertTrue(EndpointScope.sameAddressOnNetwork("fe80::1%wlan1", "FE80::1%17"))
        assertTrue(EndpointScope.sameAddressOnNetwork("fe80:0:0:0:0:0:0:1%wlan1", "fe80::1"))
        assertTrue(EndpointScope.sameAddressOnNetwork("::ffff:192.168.1.206", "192.168.1.206"))
        assertTrue(EndpointScope.sameAddressOnNetwork("192.168.001.020", "192.168.1.20"))
        assertFalse(EndpointScope.sameAddressOnNetwork("fe80::1%wlan1", "fe80::2%17"))
        assertFalse(EndpointScope.sameAddressOnNetwork("fe80:::1", "fe80:::1"))
        assertFalse(EndpointScope.sameAddressOnNetwork("receiver.local", "receiver.local"))
    }
    @Test(expected = IOException::class) fun missingScopeCannotFallThroughToAnotherNetwork() {
        EndpointScope.onNetwork("fe80::1", null)
    }
}
