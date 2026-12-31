package io.github.hypercar.net

import android.net.ConnectivityManager
import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test

class CarWifiPolicyTest {
    @Test fun preferDedicatedLanOnlyForSameVerifiedApAndUniqueReadyLink() {
        val ap = "12:34:56:78:90:ab"
        fun choose(handles: List<Int>, secondAp: String?, local: Set<Int> = setOf(2)) =
            CarWifiPolicy.preferLocal(handles, { if (it == 1) ap else secondAp }, { it in local })
        assertEquals(2, choose(listOf(1, 2), ap.uppercase()))
        assertEquals(2, choose(listOf(2, 1), ap))
        assertEquals(1, choose(listOf(1), null))
        assertNull(choose(listOf(1, 2), null))
        assertNull(choose(listOf(1, 2), "12:34:56:78:90:ac"))
        assertNull(choose(listOf(1, 2), ap, setOf(1, 2)))
        assertNull(choose(listOf(1, 2), ap, emptySet()))
    }

    @Test fun redactedLocalLinkRequiresConsistentEvidenceFromTheSameRequest() {
        val ap = "12:34:56:78:90:ab"
        assertEquals(ap, CarWifiPolicy.verifiedAp("CAR", "<unknown ssid>", "02:00:00:00:00:00", null, ap))
        assertEquals(ap, CarWifiPolicy.verifiedAp("CAR", "CAR", ap, "CAR", ap.uppercase()))
        assertNull(CarWifiPolicy.verifiedAp("CAR", "OTHER", ap, "CAR", ap))
        assertNull(CarWifiPolicy.verifiedAp("CAR", "CAR", ap, "OTHER", ap))
        assertNull(CarWifiPolicy.verifiedAp("CAR", null, "12:34:56:78:90:ac", null, ap))
        assertNull(CarWifiPolicy.verifiedAp("CAR", null, null, null, null))
    }

    @Test fun warnsOnlyForPersistentDefaultAndNeverForProcessBindingAlone() {
        val route = CarDefaultRoute(411, 411, 411, wifi = true, vpn = false, internet = true,
            validated = false, dnsCount = 0, gateway = false, cellularValidated = true)
        val check = CarDefaultRouteCheck()
        assertFalse(check.persistent(0, route))
        assertFalse(check.persistent(4_999, route))
        assertTrue(check.persistent(5_000, route))
        for (safe in listOf(null, route.copy(defaultNetwork = 400), route.copy(internet = false),
                route.copy(validated = true, gateway = true), route.copy(vpn = true), route.copy(wifi = false),
                route.copy(gateway = true, dnsCount = 1))) {
            assertFalse(check.persistent(6_000, safe))
            assertFalse(check.persistent(7_000, route))
        }
        assertFalse(CarDefaultRouteCheck().persistent(30_000, route))
    }

    @Test fun validatedCarDefaultNeedsBothMissingRoutesAndWorkingCellularForFiveSeconds() {
        val route = CarDefaultRoute(153, 153, 153, wifi = true, vpn = false, internet = true,
            validated = true, dnsCount = 0, gateway = false, cellularValidated = true)
        val check = CarDefaultRouteCheck()
        assertFalse(check.persistent(0, route.copy(validated = false)))
        assertFalse(check.persistent(5_000, route))
        assertFalse(check.persistent(9_999, route))
        assertTrue(check.persistent(10_000, route))
        assertFalse(check.persistent(10_001, null))
        assertFalse(check.persistent(10_002, route))
        for (safe in listOf(route.copy(defaultNetwork = 154), route.copy(vpn = true), route.copy(internet = false),
            route.copy(cellularValidated = false), route.copy(gateway = true), route.copy(dnsCount = 1))) {
            assertFalse(safe.suspect)
        }
        assertFalse(check.persistent(15_000, route.copy(carNetwork = 154, defaultNetwork = 154, processNetwork = 154)))
        assertFalse(check.persistent(20_000, route.copy(dnsCount = 1)))
        assertFalse(check.persistent(25_000, route))
    }

    @Test fun knownCarHotspotsRequestSsidVisibilityAcrossProfilesAndBmwKeepsItsApProof() {
        val include = ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO
        assertEquals(include, CarDefaultRouteCheck("Car").callbackFlags(bmwRecovery = false))
        for (unknown in listOf(null, "", "<unknown ssid>")) {
            val check = CarDefaultRouteCheck(unknown)
            assertEquals(0, check.callbackFlags(bmwRecovery = false))
            assertEquals(include, check.callbackFlags(bmwRecovery = true))
        }
    }

    @Test fun recoveryDuringSamplingOrBeforeMainDispatchInvalidatesThePendingWarning() {
        val route = CarDefaultRoute(12, 12, 12, wifi = true, vpn = false, internet = true,
            validated = true, dnsCount = 0, gateway = false, cellularValidated = true)
        val check = CarDefaultRouteCheck("Car")
        val first = check.revision
        assertFalse(check.persistent(0, route, first))
        check.capabilitiesChanged(false, "Car") // RSSI-only change
        assertTrue(check.persistent(5_000, route, first))
        assertTrue(check.canNotify(first, 5_000, 5_010))
        assertFalse(check.canNotify(first, 5_000, 6_001))
        check.invalidate() // DNS or gateway recovered before the toast was delivered.
        assertFalse(check.canNotify(first, 5_000, 5_020))
        assertFalse(check.persistent(5_025, route, first))
        assertFalse(check.persistent(10_025, route))
        check.capabilitiesChanged(true, "Car")
        assertFalse(check.persistent(15_025, route))
        assertFalse(check.persistent(20_025, route.copy(processNetwork = 13)))
        assertFalse(check.persistent(25_025, route))
        assertTrue(check.persistent(30_025, route))
    }

    @Test fun pendingLossAndSameHandleRedeliveryRequireANewObservationWindow() {
        val route = CarDefaultRoute(12, 12, 12, wifi = true, vpn = false, internet = true,
            validated = true, dnsCount = 0, gateway = false, cellularValidated = true)
        val check = CarDefaultRouteCheck("Car")
        val first = check.revision
        assertFalse(check.persistent(0, route))
        assertTrue(check.persistent(5_000, route))
        check.invalidate() // onLost, before delayed link verification
        assertFalse(check.canNotify(first, 5_000, 5_001))
        assertFalse(check.persistent(5_100, route))
        check.invalidate() // onAvailable for the same Network
        assertFalse(check.persistent(10_100, route))
        assertFalse(check.persistent(15_099, route))
        assertTrue(check.persistent(15_100, route))
    }

    @Test fun sameHandleSwitchToAnotherHotspotCannotInheritTheCarWarning() {
        val route = CarDefaultRoute(12, 12, 12, wifi = true, vpn = false, internet = true,
            validated = false, dnsCount = 0, gateway = false, cellularValidated = true)
        val check = CarDefaultRouteCheck("Car")
        val first = check.revision
        assertFalse(check.persistent(0, route))
        check.capabilitiesChanged(false, CarWifiPolicy.visibleSsid("\"Home\""))
        assertFalse(check.persistent(5_000, route, first))
        assertFalse(check.persistent(10_000, route))
        check.capabilitiesChanged(false, CarWifiPolicy.visibleSsid("<unknown ssid>"))
        assertFalse(check.persistent(15_000, route))
        check.capabilitiesChanged(false, CarWifiPolicy.visibleSsid("\"Car\""))
        assertFalse(check.persistent(20_000, route))
        assertTrue(check.persistent(25_000, route))
    }

    @Test fun handoffDistinguishesActualNetworkNamesFromTheAndroidUnknownSsid() {
        assertEquals("UnknownHome", CarWifiPolicy.handoffSourceSsid("\"UnknownHome\"", "Car"))
        assertEquals("<unknown ssid>", CarWifiPolicy.handoffSourceSsid("\"<unknown ssid>\"", "Car"))
        assertNull(CarWifiPolicy.handoffSourceSsid("<unknown ssid>", "Car"))
        assertNull(CarWifiPolicy.handoffSourceSsid("\"UnknownHome\"", "UnknownHome"))
        assertNull(CarWifiPolicy.handoffSourceSsid("\"\"", "Car"))
    }

    @Test fun aVisibleStationSsidDuringAuthenticationIsJoiningEvidence() {
        val state = android.net.wifi.SupplicantState.FOUR_WAY_HANDSHAKE
        assertEquals("Car AP", CarWifiPolicy.joiningStationSsid("\"Car AP\"", state))
        assertEquals("Car AP", CarWifiPolicy.joiningStationSsid("Car AP", android.net.wifi.SupplicantState.AUTHENTICATING))
        assertNull(CarWifiPolicy.joiningStationSsid("<unknown ssid>", state))
        assertNull(CarWifiPolicy.joiningStationSsid("\"Car AP\"", android.net.wifi.SupplicantState.SCANNING))
        assertNull(CarWifiPolicy.joiningStationSsid("\"Car AP\"", android.net.wifi.SupplicantState.DISCONNECTED))
    }

    @Test fun authenticatingStationCannotIdentifyTheCurrentlyConnectedNetwork() {
        assertNull(CarWifiPolicy.connectedStationSsid("\"Car AP\"", android.net.wifi.SupplicantState.AUTHENTICATING))
        assertEquals("Car AP", CarWifiPolicy.connectedStationSsid("\"Car AP\"", android.net.wifi.SupplicantState.COMPLETED))
    }

    @Test fun usableCarWifiAddressesExcludePlaceholdersButKeepIpv6LinkLocal() {
        for (value in listOf("0.0.0.0", "127.0.0.1", "169.254.1.2", "224.0.0.251", "::", "::1", "ff02::fb")) {
            assertFalse(value, CarWifiPolicy.isUsableAddress(InetAddress.getByName(value)))
        }
        for (value in listOf("192.168.4.2", "fe80::12", "fd00::12")) {
            assertTrue(value, CarWifiPolicy.isUsableAddress(InetAddress.getByName(value)))
        }
    }

    @Test fun onlyTheAndroidPlaceholderIsTreatedAsRedacted() {
        assertNull(CarWifiPolicy.visibleSsid(null))
        assertNull(CarWifiPolicy.visibleSsid("<unknown ssid>"))
        assertNull(CarWifiPolicy.visibleSsid("\"\""))
        assertEquals("Car unknown edition", CarWifiPolicy.visibleSsid("\"Car unknown edition\""))
        assertEquals("<unknown ssid>", CarWifiPolicy.visibleSsid("\"<unknown ssid>\""))
        assertEquals(" Car Wi-Fi ", CarWifiPolicy.visibleSsid("\" Car Wi-Fi \""))
    }
    @Test fun repeatInvitationCanUseItsVerifiedHandleWithRedactedSsid() {
        fun failure(current: String?, sameNetwork: Boolean) = CarWifiPolicy.invitationNetworkFailure(
            knownCar = true, sameNetwork = sameNetwork, peerMatches = true, announcedSsid = null,
            currentSsid = current, hasAddress = true, routeToPeer = true, boundSsid = "car")
        assertNull(failure(null, true))
        assertEquals(CarWifiFailure.UNVERIFIED_NETWORK, failure(null, false))
        assertEquals(CarWifiFailure.AP_MISMATCH, failure("home", true))
    }
    @Test fun invitationBeforeBluetoothCredentialsReusesKnownCarWithoutInternetValidation() {
        val verified = CarWifiPolicy.invitationNetworkFailure(true, true, true, null, "car", true, true) == null
        assertTrue(verified)
        assertTrue(CarWifiPolicy.safe(internet = true, validated = false, verifiedRequest = verified))
        assertNull(CarWifiPolicy.invitationNetworkFailure(true, true, true, "car", "car", true, true))
    }

    @Test fun invitationCannotAuthorizeOtherNetworksOrOverrideDifferentHotspotInformation() {
        val unverified = CarWifiFailure.UNVERIFIED_NETWORK
        assertEquals(unverified, CarWifiPolicy.invitationNetworkFailure(false, true, true, null, "home", true, true))
        assertEquals(unverified, CarWifiPolicy.invitationNetworkFailure(true, false, true, null, "car", true, true))
        assertEquals(unverified, CarWifiPolicy.invitationNetworkFailure(true, true, false, null, "car", true, true))
        assertEquals(CarWifiFailure.AP_MISMATCH, CarWifiPolicy.invitationNetworkFailure(true, true, true, "other", "car", true, true))
        assertEquals(unverified, CarWifiPolicy.invitationNetworkFailure(true, true, true, null, null, true, true))
        assertEquals(CarWifiFailure.NO_USABLE_ADDRESS, CarWifiPolicy.invitationNetworkFailure(true, true, true, null, "car", false, true))
        assertEquals(CarWifiFailure.NO_INVITATION_ROUTE, CarWifiPolicy.invitationNetworkFailure(true, true, true, null, "car", true, false))
    }
    @Test fun pairedCarsFreshHotspotMatchesCurrentAssociationWithoutRejoining() {
        assertTrue(CarWifiPolicy.samePairedHotspot(true, true, "car", "car"))
        assertFalse(CarWifiPolicy.samePairedHotspot(true, true, "car", "home"))
        assertFalse(CarWifiPolicy.samePairedHotspot(false, true, "car", "car"))
        assertFalse(CarWifiPolicy.samePairedHotspot(true, false, "car", "car"))
        assertFalse(CarWifiPolicy.samePairedHotspot(true, true, "car", null))
        assertFalse(CarWifiPolicy.samePairedHotspot(true, true, "", ""))
        assertTrue(CarWifiPolicy.safe(internet = true, validated = false, verifiedRequest = true))
        assertFalse(CarWifiPolicy.safe(internet = true, validated = false, verifiedRequest = false))
    }
    @Test fun unvalidatedSystemInternetApCannotBypassLocalOnlyJoin() {
        assertFalse(CarWifiPolicy.safe(internet = true, validated = false))
        assertTrue(CarWifiPolicy.safe(internet = false, validated = false))
        assertTrue(CarWifiPolicy.safe(internet = true, validated = true)) // WinPlay on home Wi-Fi.
    }
    @Test fun desktopReuseRequiresFreshSoftwareIdentityMatchingSsidAndWorkingInternet() {
        assertTrue(CarWifiPolicy.canReuseDesktop(true, "home", "home", true, true))
        assertFalse(CarWifiPolicy.canReuseDesktop(false, "home", "home", true, true)) // BMW keeps strict BSSID checks.
        assertFalse(CarWifiPolicy.canReuseDesktop(true, "home", "home", true, false))
        assertFalse(CarWifiPolicy.canReuseDesktop(true, "home", "other", true, true))
        assertFalse(CarWifiPolicy.canReuseDesktop(true, "home", "home", false, true))
        assertFalse(CarWifiPolicy.canReuseDesktop(true, null, null, true, true))
    }
}
