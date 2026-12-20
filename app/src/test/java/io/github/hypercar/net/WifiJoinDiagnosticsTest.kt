package io.github.hypercar.net

import android.net.wifi.SupplicantState
import io.github.hypercar.net.WifiJoinDiagnostics.StationProgress
import org.junit.Assert.assertEquals
import org.junit.Test

class WifiJoinDiagnosticsTest {
    @Test fun emptyCacheIsNotEvidenceOfMissingHotspot() {
        assertEquals("unknown", WifiJoinDiagnostics.targetVisibility(0, false))
        assertEquals("false", WifiJoinDiagnostics.targetVisibility(1, false))
        assertEquals("true", WifiJoinDiagnostics.targetVisibility(1, true))
    }

    @Test fun opaqueCallbackCannotBeReportedAsUserRejectionOrMissingDialog() {
        fun summary(stage: String?, delivered: Boolean = false) =
            WifiJoinDiagnostics.authorizationSummary(true, delivered, true, stage)
        assertEquals("result=unavailable approval=unknown approval_ui=unobservable", summary(null))
        assertEquals("result=user_reject approval=rejected approval_ui=unobservable", summary("user_reject"))
        assertEquals("result=network_delivered approval=unknown approval_ui=unobservable", summary("user_reject", true))
        for (stage in listOf("authentication", "ap_not_found", "ip_provisioning"))
            assertEquals("result=$stage approval=unknown approval_ui=unobservable", summary(stage))
    }

    @Test fun lossClassificationUsesObservedReleaseOrderAndSingleStationEvidence() {
        val completed = SupplicantState.COMPLETED
        val disconnected = SupplicantState.DISCONNECTED
        fun classify(releaseFirst: Boolean = false, singleSta: Boolean = true, before: Boolean = true,
            match: String = "false", state: SupplicantState = completed, handleVisible: Boolean = false) =
            WifiJoinDiagnostics.lossCategory(releaseFirst, singleSta, before, match, state, handleVisible)

        assertEquals("app_release", classify(releaseFirst = true))
        assertEquals("system_wifi_switch", classify())
        assertEquals("hotspot_link_disconnected", classify(match = "unknown", state = disconnected))
        assertEquals("undetermined", classify(singleSta = false))
        assertEquals("undetermined", classify(before = false))
        assertEquals("undetermined", classify(handleVisible = true))
        assertEquals("undetermined", classify(match = "unknown"))
    }

    @Test fun redactedStationIsUnknownEvenWhenAnotherNetworkIsConnected() {
        for (name in listOf(null, "", "<unknown ssid>")) {
            assertEquals("unknown", WifiJoinDiagnostics.ssidMatch(name, "Car"))
        }
        assertEquals("false", WifiJoinDiagnostics.ssidMatch("\"Phone hotspot\"", "Car"))
        assertEquals("true", WifiJoinDiagnostics.ssidMatch("\"Car\"", "Car"))
    }

    @Test fun ambiguousStationCanProbeNetworkHandlesWithoutClaimingAssociation() {
        assertEquals(true, StationProgress.ACTIVE.mayVerifyNetwork)
        assertEquals(true, StationProgress.UNKNOWN.mayVerifyNetwork)
        assertEquals(false, StationProgress.IDLE.mayVerifyNetwork)
    }

    @Test fun frameworkCodesKeepSelectionAssociationAndIpFailuresSeparate() {
        val reasons = listOf("unknown", "association", "authentication", "ip_provisioning",
            "ap_not_found", "ap_no_response", "user_reject")
        for ((code, reason) in reasons.withIndex()) {
            assertEquals(reason, WifiJoinDiagnostics.failureReason(code))
        }
        assertEquals("unknown", WifiJoinDiagnostics.failureReason(31))
    }

    @Test fun stationProgressKeepsTheExactRequestDuringAssociationOrWhenProgressIsUnobservable() {
        for (state in listOf(SupplicantState.AUTHENTICATING, SupplicantState.ASSOCIATING,
            SupplicantState.ASSOCIATED, SupplicantState.FOUR_WAY_HANDSHAKE, SupplicantState.GROUP_HANDSHAKE)) {
            assertEquals(StationProgress.ACTIVE, WifiJoinDiagnostics.stationProgress("true", state, false))
            assertEquals(StationProgress.ACTIVE, WifiJoinDiagnostics.stationProgress("unknown", state, false))
        }
        assertEquals(StationProgress.ACTIVE, WifiJoinDiagnostics.stationProgress("true", SupplicantState.COMPLETED, false))
        assertEquals(StationProgress.IDLE, WifiJoinDiagnostics.stationProgress("false", SupplicantState.COMPLETED, false))
        assertEquals(StationProgress.IDLE, WifiJoinDiagnostics.stationProgress("unknown", SupplicantState.SCANNING, false))
        assertEquals(StationProgress.COMPLETED_HIDDEN, WifiJoinDiagnostics.stationProgress("unknown", SupplicantState.COMPLETED, false))
        assertEquals(StationProgress.UNKNOWN, WifiJoinDiagnostics.stationProgress("false", SupplicantState.COMPLETED, true))
    }

    @Test fun hiddenCompletedProtectsOnlyTheRequestAndNeverProvesTheTarget() {
        for (multi in listOf(true, false, null)) {
            val hidden = WifiJoinDiagnostics.stationProgress("unknown", SupplicantState.COMPLETED, multi)
            assertEquals(StationProgress.COMPLETED_HIDDEN, hidden)
            assertEquals(true, hidden.protectBmwRequest)
            assertEquals(true, hidden.mayVerifyNetwork)
            assertEquals(true, hidden.ambiguous)
            assertEquals(false, WifiJoinDiagnostics.stationProgress("false", SupplicantState.COMPLETED, multi).protectBmwRequest)
            assertEquals(false, WifiJoinDiagnostics.stationProgress("unknown", null, multi).protectBmwRequest)
        }
    }

    @Test fun locationHelpRequiresMissingAccessAndNeverMasksAnExplicitFailure() {
        val hint = WifiJoinDiagnostics.visibilityHint(false, true, false)
        assertEquals(CarWifiFailure.SSID_HIDDEN.message, hint)
        assertEquals(CarWifiFailure.LOCATION_DISABLED.message, WifiJoinDiagnostics.visibilityHint(true, false, false))
        assertEquals(null, WifiJoinDiagnostics.visibilityHint(true, true, false))
        assertEquals(null, WifiJoinDiagnostics.visibilityHint(false, true, true))
        assertEquals(null, WifiJoinDiagnostics.visibilityHint(null, null, false))
        assertEquals(hint, SpecifierJoinFailure.describe(60_000, 60_000, true, true, "unknown", hint))
        for (stage in listOf("authentication", "user_reject", "ap_not_found", "ip_provisioning")) {
            assertEquals(SpecifierJoinFailure.reported(stage),
                SpecifierJoinFailure.describe(60_000, 60_000, true, true, stage, hint))
        }
    }
}
