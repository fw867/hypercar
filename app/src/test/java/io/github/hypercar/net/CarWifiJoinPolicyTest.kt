package io.github.hypercar.net

import org.junit.Assert.*
import org.junit.Test

class CarWifiJoinPolicyTest {
    @Test fun unsupportedCredentialsReportOnlyTheReasonAndKeepTheExistingLimits() {
        for (size in listOf(7, 64)) {
            val password = "q".repeat(size)
            assertNull(CarWifiJoinPolicy.security(2, password))
            assertEquals("unsupported_passphrase_length", CarWifiJoinPolicy.rejectionReason(2, password))
        }
        for (size in listOf(8, 63)) {
            assertEquals(CarWifiJoinPolicy.Security.WPA2, CarWifiJoinPolicy.security(2, "a".repeat(size)))
        }
        assertEquals("missing_passphrase", CarWifiJoinPolicy.rejectionReason(2, ""))
        assertEquals("unsupported_security", CarWifiJoinPolicy.rejectionReason(1, ""))
        assertEquals("unsupported_by_device", CarWifiJoinPolicy.rejectionReason(4, "valid-pass"))
    }

    @Test fun onlyExplicitWpa2AndTransitionAcceptRawKeys() {
        val key = "0123456789abcdef".repeat(4)
        for (declared in listOf(2, 3))
            assertEquals(CarWifiJoinPolicy.Security.WPA2, CarWifiJoinPolicy.security(declared, key))
        for (declared in listOf(null, 0)) {
            assertNull(CarWifiJoinPolicy.security(declared, key))
            assertEquals("raw_key_requires_wpa2", CarWifiJoinPolicy.rejectionReason(declared, key))
            assertEquals(CarWifiJoinPolicy.Security.WPA2, CarWifiJoinPolicy.security(declared, key.take(63)))
        }
        assertEquals(CarWifiJoinPolicy.Security.WPA3, CarWifiJoinPolicy.security(4, key.take(63)))
        assertNull(CarWifiJoinPolicy.security(4, key))
        assertEquals("raw_key_for_wpa3", CarWifiJoinPolicy.rejectionReason(4, key))
        for (declared in listOf(1, 99)) assertNull(CarWifiJoinPolicy.security(declared, key))
        for (password in listOf(key + "0", key.dropLast(1) + "g"))
            assertEquals("unsupported_passphrase_length", CarWifiJoinPolicy.rejectionReason(2, password))
    }

    @Test fun secondaryStationNeedsEvidenceThatTheShellPickerHasNotSelectedAnAp() {
        val unaided = WifiJoinDiagnostics.StationProgress.UNKNOWN
        assertFalse(CarWifiJoinPolicy.canReleaseDirectedRequest(unaided, shellArmed = false, awaitingChoice = false))
        assertFalse(CarWifiJoinPolicy.canReleaseDirectedRequest(unaided, shellArmed = true, awaitingChoice = false))
        assertTrue(CarWifiJoinPolicy.canReleaseDirectedRequest(unaided, shellArmed = true, awaitingChoice = true))
        assertFalse(CarWifiJoinPolicy.canReleaseDirectedRequest(WifiJoinDiagnostics.StationProgress.ACTIVE,
            shellArmed = true, awaitingChoice = true))
        assertTrue(CarWifiJoinPolicy.canReleaseDirectedRequest(WifiJoinDiagnostics.StationProgress.IDLE,
            shellArmed = false, awaitingChoice = false))
    }
    @Test fun earlyUnavailableMayRetryOnlyAnUndeliveredHintWithoutAnExplicitFailure() {
        assertTrue(CarWifiJoinPolicy.canRetryHint(null, timedOut = false, hintUnavailable = true))
        assertTrue(CarWifiJoinPolicy.canRetryHint("unknown", timedOut = false, hintUnavailable = true))
        assertFalse(CarWifiJoinPolicy.canRetryHint("authentication", timedOut = false, hintUnavailable = true))
        assertFalse(CarWifiJoinPolicy.canRetryHint("user_reject", timedOut = false, hintUnavailable = true))
    }

    @Test fun userRejectionAndAuthenticationFailureNeverCauseASecondPrompt() {
        for (stage in listOf("user_reject", "authentication", "ip_provisioning")) {
            assertFalse(CarWifiJoinPolicy.canRetryHint(stage, timedOut = false))
            assertFalse(CarWifiJoinPolicy.canRetryHint(stage, timedOut = true))
        }
        assertFalse(CarWifiJoinPolicy.canRetryHint(null, timedOut = false))
        assertTrue(CarWifiJoinPolicy.canRetryHint(null, timedOut = true))
        for (stage in listOf("association", "ap_not_found", "ap_no_response"))
            assertTrue(CarWifiJoinPolicy.canRetryHint(stage, timedOut = false))
    }
    @Test fun declaredSecurityControlsAuthenticationWithoutBreakingLegacyCredentials() {
        assertEquals(CarWifiJoinPolicy.Security.WPA2, CarWifiJoinPolicy.security(null, "password"))
        assertEquals(CarWifiJoinPolicy.Security.WPA2, CarWifiJoinPolicy.security(0, "password"))
        assertEquals(CarWifiJoinPolicy.Security.OPEN, CarWifiJoinPolicy.security(0, ""))
        assertEquals(CarWifiJoinPolicy.Security.WPA2, CarWifiJoinPolicy.security(2, "password"))
        assertEquals(CarWifiJoinPolicy.Security.WPA2, CarWifiJoinPolicy.security(3, "password"))
        assertEquals(CarWifiJoinPolicy.Security.WPA3, CarWifiJoinPolicy.security(4, "password"))
        for (type in listOf(1, 99, -1)) assertNull(CarWifiJoinPolicy.security(type, "password"))
        for (type in 1..4) assertNull(CarWifiJoinPolicy.security(type, ""))
    }

    @Test fun currentChannelProvidesFrequencyWithoutInventingAnApIdentity() {
        assertEquals(5785, CarWifiJoinPolicy.frequency(157))
        assertEquals(2412, CarWifiJoinPolicy.frequency(1))
        assertEquals(2484, CarWifiJoinPolicy.frequency(14))
        for (channel in listOf(null, 0, -1, 15, 999)) assertNull(CarWifiJoinPolicy.frequency(channel))
    }
}
