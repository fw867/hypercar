package io.github.hypercar.net

import io.github.hypercar.net.WifiApSecurityEvidence.*
import org.junit.Assert.assertEquals
import org.junit.Test

class WifiApSecurityEvidenceTest {
    private val car = "02:10:20:30:40:ab"
    private val other = "02:10:20:30:40:cd"
    private val now = 60_000_000L
    private val psk = "[WPA2-PSK-CCMP-128][ESS]"
    private val sae = "[RSN-SAE-CCMP-128][ESS][MFPR]"
    private val mixed = "[WPA2-PSK-CCMP-128][RSN-PSK+SAE-CCMP-128][ESS][WPS][MFPC]"

    private fun evidence(vararg scans: Scan, expected: String? = null, at: Long = now) =
        WifiApSecurityEvidence.resolve(scans.toList(), expected, at)

    @Test fun aSingleTransitionAccessPointCanAdvertiseOneOrTwoSecurityBlocks() {
        assertEquals(MIXED, evidence(Scan(car, now, mixed)))
        assertEquals(MIXED, evidence(Scan(car, now, psk + sae)))
        assertEquals(MIXED, evidence(Scan(car, now, "[RSN-FT/PSK+FT/SAE-CCMP]")))
        assertEquals(PSK_ONLY, evidence(Scan(car, now, psk)))
        assertEquals(SAE_ONLY, evidence(Scan(car, now, sae)))
        assertEquals(SAE_ONLY, evidence(Scan(car, now, "[RSN-SAE_EXT_KEY-GCMP-256]")))
        assertEquals(MIXED, evidence(Scan(car, now, "[RSN-PSK+SAE_EXT_KEY-GCMP-256]")))
        assertEquals(UNKNOWN, evidence(Scan(car, now, "[RSN-NOTSAE_EXT_KEY-GCMP-256]")))
    }

    @Test fun associationPublishesTheRefreshedScanAndRetirementDuringReadCancelsPublication() {
        var cache = MIXED
        var seen: WifiApSecurityEvidence? = null
        WifiJoinDiagnostics.publishFailure(true, "association", { true }, { cache = PSK_ONLY }) { seen = cache }
        assertEquals(PSK_ONLY, seen)
        var current = true
        WifiJoinDiagnostics.publishFailure(true, "association", { current }, { current = false }) { error("retired") }
        for ((retry, stage) in listOf(true to "authentication", true to "user_reject", false to "association")) {
            var published = false
            WifiJoinDiagnostics.publishFailure(retry, stage, { true }, { assertEquals(true, published) }) { published = true }
        }
    }

    @Test fun separateAccessPointsCannotProveTransitionAndExactRequestsOnlyObserveTheirTarget() {
        val a = Scan(car, now - 2, psk)
        val b = Scan(other, now, sae)
        assertEquals(AMBIGUOUS, evidence(a, b))
        assertEquals(AMBIGUOUS, evidence(b, Scan(car, now, mixed)))
        assertEquals(PSK_ONLY, evidence(a, b, expected = car.uppercase()))
        assertEquals(SAE_ONLY, evidence(a, b, expected = other))
        assertEquals(UNKNOWN, evidence(b, expected = car))
        assertEquals(UNKNOWN, evidence(b, expected = "02:00:00:00:00:00"))
    }

    @Test fun newestSingleRecordWinsWithoutCombiningSecurityAcrossTime() {
        val first = Scan(car, now - 1, psk)
        val second = Scan(car.uppercase(), now, sae)
        assertEquals(SAE_ONLY, evidence(first, second))
        assertEquals(SAE_ONLY, evidence(second, first))
        assertEquals(AMBIGUOUS, evidence(second, Scan(car, now, psk)))
        assertEquals(UNKNOWN, evidence(first, Scan(car, now, null)))
    }

    @Test fun emptyAndOutOfOrderScansCannotEraseFreshContradictoryEvidence() {
        val first = listOf(Scan(car, now - 5, psk))
        val older = WifiApSecurityEvidence.merge(first, listOf(Scan(car, now - 6, mixed)), now)
        val empty = WifiApSecurityEvidence.merge(older, emptyList(), now)
        assertEquals(PSK_ONLY, WifiApSecurityEvidence.resolve(empty, car, now))
        val conflict = WifiApSecurityEvidence.merge(empty, listOf(Scan(car, now - 5, mixed)), now)
        assertEquals(AMBIGUOUS, WifiApSecurityEvidence.resolve(conflict, car, now))
        val fresh = WifiApSecurityEvidence.merge(conflict, listOf(Scan(car, now, mixed)), now)
        assertEquals(MIXED, WifiApSecurityEvidence.resolve(fresh, car, now))
    }

    @Test fun evidenceExpiresEvenWithoutAnotherScan() {
        val atLimit = Scan(car, now - 30_000_000L, mixed)
        assertEquals(MIXED, evidence(atLimit, Scan(other, now - 30_000_001L, psk)))
        assertEquals(UNKNOWN, evidence(atLimit, at = now + 1))
        assertEquals(UNKNOWN, evidence(Scan(car, now + 1, psk)))
        assertEquals(UNKNOWN, evidence(Scan(car, 0L, psk), at = 1))
    }

    @Test fun noApIdentityOrMissingCapabilitiesAreNotProofThatSaeIsUnsupported() {
        assertEquals(UNKNOWN, evidence())
        for (address in listOf(null, "02:00:00:00:00:00", "ff:ff:ff:ff:ff:ff"))
            assertEquals(UNKNOWN, evidence(Scan(address, now, psk)))
        for (flags in listOf(null, "", "[ESS][WPS][MFPC]", "[WAPI-PSK-SMS4]", "[RSN-EAP-CCMP][vendor-PSK+SAE]"))
            assertEquals(UNKNOWN, evidence(Scan(car, now, flags)))
    }
}
