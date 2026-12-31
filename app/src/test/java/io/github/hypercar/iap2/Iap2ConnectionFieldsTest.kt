package io.github.hypercar.iap2

import org.junit.Assert.*
import org.junit.Test

class Iap2ConnectionFieldsTest {
    @Test fun caseOnlyRawReportsShareRecoveryHistoryButOrdinaryPasswordsStayDistinct() {
        val history = Iap2WifiCredentialHistory().forReceiver("10:11:22:33:44:55")
        val key = "0123456789abcdef".repeat(4)
        val ap = Iap2Messages.WifiConfiguration("fixture", key.uppercase(), 6, 2)
        history.remember(ap)
        val repeated = ap.copy(passphrase = key, securityType = 0, securityTypeDeclared = false)
        assertEquals(2, history.resolveLegacy(repeated)?.securityType)
        history.retireRecoveryCredential("fixture", key.uppercase(), 2)
        assertTrue(history.isRetiredRecoveryCredential("fixture", key, 3))
        assertNull(history.resolveLegacy(repeated))
        history.retireRecoveryCredential("fixture", "ordinary-password", 2)
        assertFalse(history.isRetiredRecoveryCredential("fixture", "ORDINARY-PASSWORD", 2))
    }

    @Test fun rawHexCaseIsStableAcrossBothStartLayoutsAndLegacyReports() {
        val key = "abcdef0123456789".repeat(4)
        val legacy = Iap2Csm.string(1, "fixture") + Iap2Csm.string(2, key.uppercase()) +
            Iap2Csm.string(2, key) + Iap2Csm.u8(3, 2) + Iap2Csm.u8(4, 6)
        val first = requireNotNull(Iap2Messages.parseWifiConfiguration(legacy))
        assertEquals(key, first.passphrase)
        val alternate = Iap2Csm.param(0, byteArrayOf(2, 3, 4, 5, 6, 7)) + legacy
        for (fields in listOf(standard(password = key.uppercase(), security = 3) + Iap2Csm.string(1, key), alternate)) {
            val ap = requireNotNull(Iap2Messages.parseStartSession(Iap2Csm.group(1, fields))?.wirelessAp)
            assertEquals(key, ap.passphrase)
            assertTrue(first.matchesCredentials(ap))
        }
        assertNull(Iap2Messages.parseWifiConfiguration(legacy + Iap2Csm.string(2, "1".repeat(64))))
        assertNull(Iap2Messages.parseWifiConfiguration(Iap2Csm.string(1, "fixture") +
            Iap2Csm.string(2, key.take(63)) + Iap2Csm.string(2, key.take(63).uppercase()) + Iap2Csm.u8(3, 2)))
    }

    @Test fun wifiCredentialsRequireACompleteConsistentReport() {
        val ssid = Iap2Csm.string(1, "known-ap")
        val password = Iap2Csm.string(2, "known-pass")
        val security = Iap2Csm.u8(3, 2)
        val valid = ssid + password + security
        assertNotNull(Iap2Messages.parseWifiConfiguration(valid + password))
        assertNull(Iap2Messages.parseWifiConfiguration(valid + byteArrayOf(0)))
        assertNull(Iap2Messages.parseWifiConfiguration(valid + Iap2Csm.string(1, "other-ap")))
        assertNull(Iap2Messages.parseWifiConfiguration(valid + Iap2Csm.string(2, "other-pass")))
        assertNull(Iap2Messages.parseWifiConfiguration(valid + Iap2Csm.u8(3, 4)))
        assertNull(Iap2Messages.parseWifiConfiguration(valid + Iap2Csm.u16(4, 6)))
        assertNull(Iap2Messages.parseWifiConfiguration(ssid))
        assertEquals("", Iap2Messages.parseWifiConfiguration(ssid + Iap2Csm.string(2, ""))?.passphrase)
        assertEquals("", Iap2Messages.parseWifiConfiguration(ssid + Iap2Csm.u8(3, 0))?.passphrase)
        assertNull(Iap2Messages.parseWifiConfiguration(ssid + security))
    }

    @Test fun legacyAndStartSessionSecurityUseDifferentWireValues() {
        val legacy = Iap2Csm.string(1, "known-ap") + Iap2Csm.string(2, "known-pass")
        assertNotNull(Iap2Messages.parseWifiConfiguration(legacy + Iap2Csm.u8(3, 2)))
        for (reserved in 3..4) assertNull(Iap2Messages.parseWifiConfiguration(legacy + Iap2Csm.u8(3, reserved)))
        assertNull(Iap2Messages.parseStartSession(Iap2Csm.group(1, standard(security = 1))))
        assertEquals(4, Iap2Messages.parseStartSession(Iap2Csm.group(1, standard(security = 4)))?.wirelessAp?.securityType)
    }
    private fun params(body:ByteArray)=Iap2Csm.parseParams(body)
    private fun standard(ssid:String="fixture",password:String="fixture-pass",channel:Int=6,security:Int=2)=
        Iap2Csm.string(0,ssid)+Iap2Csm.string(1,password)+Iap2Csm.u8(2,channel)+Iap2Csm.string(3,"192.168.77.1")+Iap2Csm.u8(4,security)
    @Test fun standardApKeepsIpLikeCredentialsAndLowChannelSeparateFromSecurity() {
        val ap=Iap2Messages.parseWirelessAp(params(standard("192.168.2.8","a:b:c:d:e",1,2)))!!
        assertEquals("192.168.2.8",ap.ssid);assertEquals("a:b:c:d:e",ap.passphrase)
        assertEquals(1,ap.channel);assertEquals(2,ap.securityType)
        val ep=Iap2Messages.parseStartSession(Iap2Csm.param(1,standard("192.168.2.8","192.168.7.9")))!!
        assertEquals(listOf("192.168.77.1"),ep.ipAddresses)
    }
    @Test fun wifiConfigurationLayoutDoesNotMistakeLowChannelForSecurity() {
        for(channel in 1..4) for(password in listOf("fixture-pass","")) {
            val ap=Iap2Messages.parseWirelessAp(params(Iap2Csm.param(0,byteArrayOf(2,3,4,5,6,7))+
                Iap2Csm.string(1,"fixture")+Iap2Csm.string(2,password)+Iap2Csm.u8(3,2)+Iap2Csm.u8(4,channel)))!!
            assertEquals(channel,ap.channel);assertEquals(2,ap.securityType);assertEquals(password,ap.passphrase)
        }
    }
    @Test fun incompleteBinaryGroupsDoNotBecomePhantomOrOpenNetworks() {
        for(body in listOf(Iap2Csm.u8(2,6)+Iap2Csm.string(3,"192.168.77.1"),
                Iap2Csm.string(0,"fixture"),Iap2Csm.param(0,byteArrayOf(0xff.toByte(),0))+Iap2Csm.string(1,"password")))
            assertNull(Iap2Messages.parseWirelessAp(params(body)))
        assertNotNull(Iap2Messages.parseWirelessAp(params(standard(password="",security=0))))
    }
    @Test fun ssidLimitIsUtf8BytesRatherThanCharacterCount() {
        assertNotNull(Iap2Messages.parseWirelessAp(params(standard(ssid="字".repeat(10)))))
        assertNull(Iap2Messages.parseWirelessAp(params(standard(ssid="字".repeat(11)))))
    }
    @Test fun startSessionRecordsAuthFlagsButDoesNotTreatUuidAsPublicKey() {
        val key="ab".repeat(32)
        for(value in listOf(key,key+"suffix")) {
            val ep=Iap2Messages.parseStartSession(Iap2Csm.string(4,value)+Iap2Csm.string(6,"sdk-fixture")+Iap2Csm.u8(8,1))!!
            assertEquals(key,ep.publicKeyHex);assertEquals("sdk-fixture",ep.sdkVersion);assertEquals(true,ep.mutualAuth)
        }
        assertNull(Iap2Messages.parseStartSession(Iap2Csm.string(4,"11111111-2222-3333-4444-555555555555"))!!.publicKeyHex)
        assertNull(Iap2Messages.parseStartSession(byteArrayOf())!!.mutualAuth)
        assertEquals(false,Iap2Messages.parseStartSession(Iap2Csm.u8(8,0))!!.mutualAuth)
        assertEquals(0,Iap2Messages.parseStartSession(Iap2Csm.u32(2,65536))!!.airPlayPort)
    }

    @Test fun repeatedGroupsAndAddressFieldsKeepAllAddressesAndCompleteCredentials() {
        val body = Iap2Csm.group(1, standard(), Iap2Csm.string(3, "fe80::7")) +
            Iap2Csm.group(1, Iap2Csm.string(3, "192.168.77.2")) +
            Iap2Csm.string(7, "192.168.77.3") + Iap2Csm.string(7, "fe80::8")
        val endpoint = requireNotNull(Iap2Messages.parseStartSession(body))
        assertEquals("fixture", endpoint.wirelessAp?.ssid)
        assertEquals("fixture-pass", endpoint.wirelessAp?.passphrase)
        assertEquals(listOf("192.168.77.1", "192.168.77.2", "192.168.77.3", "fe80::7", "fe80::8"), endpoint.ipAddresses)
    }

    @Test fun separateIncompleteWirelessGroupsCannotManufactureCredentials() {
        val body = Iap2Csm.group(1, Iap2Csm.string(0, "fixture")) +
            Iap2Csm.group(1, Iap2Csm.string(1, "fixture-pass"), Iap2Csm.string(3, "192.168.77.2"))
        val endpoint = requireNotNull(Iap2Messages.parseStartSession(body))
        assertNull(endpoint.wirelessAp)
        assertEquals(listOf("192.168.77.2"), endpoint.ipAddresses)
    }

    @Test fun conflictingSingletonsAndDisagreeingApGroupsRejectEndpoint() {
        val group = Iap2Csm.group(1, standard())
        val identifier = Iap2Csm.string(3, "receiver")
        val port = Iap2Csm.u32(2, 7000)
        assertNotNull(Iap2Messages.parseStartSession(group + group + identifier + identifier + port + port))
        for (body in listOf(
            group + identifier + Iap2Csm.string(3, "other"),
            group + port + Iap2Csm.u32(2, 7200),
            group + Iap2Csm.string(4, "ab".repeat(32)) + Iap2Csm.string(4, "cd".repeat(32)),
            group + Iap2Csm.group(1, standard(password = "other")),
            group + Iap2Csm.group(1, Iap2Csm.string(0, "other"), Iap2Csm.string(3, "192.168.88.1")),
            Iap2Csm.group(1, standard(), Iap2Csm.string(0, "other")),
            Iap2Csm.group(1, standard(), Iap2Csm.u8(4, 3)),
        )) {
            assertNull(Iap2Messages.parseStartSession(body))
        }
    }

    @Test fun partialStandardGroupCannotLendAddressesWithDifferentChannelOrSecurity() {
        val complete = Iap2Csm.group(1, standard(channel = 36))
        val address = Iap2Csm.string(3, "192.168.77.2")
        val matching = Iap2Csm.group(1, Iap2Csm.string(0, "fixture"), Iap2Csm.u8(2, 36), Iap2Csm.u8(4, 2), address)
        assertEquals(listOf("192.168.77.1", "192.168.77.2"),
            requireNotNull(Iap2Messages.parseStartSession(complete + matching)).ipAddresses)
        assertNull(Iap2Messages.parseStartSession(complete + Iap2Csm.group(1, Iap2Csm.u8(2, 149), address)))
        assertNull(Iap2Messages.parseStartSession(complete + Iap2Csm.group(1, Iap2Csm.u8(4, 0), address)))
    }

    @Test fun textualAndBinaryBssidProduceTheSamePartialRoute() {
        val name = Iap2Csm.string(1, "test-net")
        val address = Iap2Csm.string(5, "192.168.5.2")
        fun parse(mac: ByteArray) = checkNotNull(Iap2Messages.parseStartSession(Iap2Csm.group(1, mac, name, address)))
        val binary = parse(Iap2Csm.param(0, byteArrayOf(18, 0, 0, 0, 0, 1)))
        val text = parse(Iap2Csm.string(0, "12:00:00:00:00:01"))
        assertNull(text.wirelessAp)
        assertEquals(binary.partialWirelessAp, text.partialWirelessAp)
        assertEquals(binary.ipAddresses, text.ipAddresses)
        val macName = Iap2Csm.string(0, "12:00:00:00:00:01")
        assertNull(Iap2Messages.parseStartSession(Iap2Csm.group(1, macName, name))?.wirelessAp)
        val standard = Iap2Messages.parseStartSession(Iap2Csm.group(1, macName, name,
            Iap2Csm.u8(2, 36), Iap2Csm.string(3, "192.168.5.2")))
        assertEquals("12:00:00:00:00:01", standard?.wirelessAp?.ssid)
    }

    @Test fun partialWifiConfigurationGroupMustMatchExplicitBssid() {
        val bssid = byteArrayOf(2, 3, 4, 5, 6, 7)
        val complete = Iap2Csm.group(1, Iap2Csm.param(0, bssid), Iap2Csm.string(1, "fixture"),
            Iap2Csm.string(2, "fixture-pass"), Iap2Csm.u8(3, 2), Iap2Csm.u8(4, 1))
        val address = Iap2Csm.string(5, "192.168.77.2")
        val matching = Iap2Csm.group(1, Iap2Csm.string(0, "02:03:04:05:06:07"), Iap2Csm.u8(4, 1), address)
        val matched = requireNotNull(Iap2Messages.parseStartSession(complete + matching))
        assertEquals(listOf("192.168.77.2"), matched.ipAddresses)
        assertEquals("02:03:04:05:06:07", matched.wirelessAp?.bssid)
        val changedBssid = Iap2Csm.group(1, Iap2Csm.param(0, byteArrayOf(2, 3, 4, 5, 6, 8)), address)
        assertNull(Iap2Messages.parseStartSession(complete + changedBssid))
        assertNull(Iap2Messages.parseStartSession(complete + Iap2Csm.group(1, Iap2Csm.u8(4, 2), address)))
    }

    @Test fun omittedWirelessFieldsDoNotConflictWithExplicitValues() {
        val complete = Iap2Csm.group(1, standard(channel = 36))
        val noChannelOrSecurity = Iap2Csm.group(1, Iap2Csm.string(0, "fixture"), Iap2Csm.string(1, "fixture-pass"),
            Iap2Csm.string(3, "192.168.77.2"))
        val endpoint = requireNotNull(Iap2Messages.parseStartSession(noChannelOrSecurity + complete))
        assertEquals(36, endpoint.wirelessAp?.channel)
        assertEquals(2, endpoint.wirelessAp?.securityType)
        assertEquals(listOf("192.168.77.2", "192.168.77.1"), endpoint.ipAddresses)
    }

    @Test fun startSessionDistinguishesMissingSecurityFromAnExplicitInvalidField() {
        val standardAp = Iap2Csm.string(0, "fixture-ap") + Iap2Csm.string(1, "fixture-pass") + Iap2Csm.u8(2, 6)
        val wifiConfigAp = Iap2Csm.param(0, byteArrayOf(2, 3, 4, 5, 6, 7)) +
            Iap2Csm.string(1, "fixture-ap") + Iap2Csm.string(2, "fixture-pass") + Iap2Csm.u8(4, 6)
        for ((ap, securityField) in listOf(standardAp to 4, wifiConfigAp to 3)) {
            assertEquals(0, Iap2Messages.parseStartSession(Iap2Csm.group(1, ap))?.wirelessAp?.securityType)
            assertEquals(4, Iap2Messages.parseStartSession(Iap2Csm.group(1, ap, Iap2Csm.u8(securityField, 4)))
                ?.wirelessAp?.securityType)
            for (invalid in listOf(Iap2Csm.u8(securityField, 5), Iap2Csm.u16(securityField, 2),
                Iap2Csm.param(securityField, byteArrayOf()))) {
                assertNull(Iap2Messages.parseStartSession(Iap2Csm.group(1, ap, invalid)))
                assertNull(Iap2Messages.parseWirelessAp(params(ap + invalid)))
            }
        }
    }
}
