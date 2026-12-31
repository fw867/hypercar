package io.github.hypercar.net

import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class WifiChannelHistoryTest {
    private var history = WifiChannelHistory()
    private fun begin(attempt: Long, peer: String = "car", ssid: String = "hotspot", channel: Int = 157,
                      security: Int = 2, password: String = "first-key", now: Long = attempt * 70_000) =
        history.begin(attempt, BluetoothHotspot.fromPeer(peer, ssid)!!, channel, security, password, now)

    private fun miss(attempt: Long) = history.finish(begin(attempt), true, attempt * 70_000 + 60_000)

    @Test fun onlyRawHexCasePreservesChannelHistory() {
        for (password in listOf("abcdef01".repeat(8), "ordinary-password")) {
            history = WifiChannelHistory()
            assertEquals(1, history.finish(begin(1, password = password), true, 130_000))
            val raw = password.length == 64
            assertEquals(if (raw) 2 else 1,
                history.finish(begin(2, password = password.uppercase()), true, 200_000))
            assertEquals(raw, begin(3, password = password).fullScan)
        }
    }

    @Test fun temporaryPolicyRequiresFreshBmwChannelWithoutApOrReconnect() {
        fun eligible(bmw: Boolean = true, sdk: Int = 37, channel: Int = 157, reconnect: Boolean = false,
                     learned: Boolean = false, explicit: Boolean = false) =
            WifiChannelHistory.eligible(bmw, sdk, channel, reconnect, learned, explicit)
        assertTrue(eligible())
        assertFalse(eligible(bmw = false))
        assertFalse(eligible(sdk = 33))
        assertFalse(eligible(channel = 0))
        assertFalse(eligible(reconnect = true))
        assertFalse(eligible(learned = true))
        assertFalse(eligible(explicit = true))
    }

    @Test fun twoDistinctMissesGiveOneUnrestrictedRequestAndKeepTheOriginalBudget() = runTest {
        assertEquals(1, miss(1))
        assertEquals(1, miss(1))
        assertEquals(2, miss(2))
        val trial = begin(3)
        assertTrue(trial.fullScan)
        val requests = mutableListOf<String>()
        WifiApRetry.join<String>(null, 60_000, { true }, { false }, protocolFrequency = 5785,
            preferSuccessfulAp = true, preferFullScan = trial.fullScan) { target, budget ->
            requests.add(target.source)
            assertNull(target.bssid)
            assertNull(target.frequency)
            assertNull(budget.hintCheckMillis)
            assertEquals(60_000L, budget.associationWaitMs)
            null
        }
        assertEquals(listOf("full_scan"), requests)
        assertEquals(0, history.finish(trial, false, 270_000))
        assertFalse(begin(4).fullScan)
    }

    @Test fun changedCredentialsChannelOrExpiredHistoryCannotReuseMisses() {
        val changes = listOf<() -> WifiChannelHistory.Trial>(
            { begin(3, peer = "other") }, { begin(3, ssid = "another") },
            { begin(3, channel = 149) }, { begin(3, security = 4) },
            { begin(3, password = "second-key") }, { begin(3, now = 800_000) })
        for (change in changes) {
            history = WifiChannelHistory()
            assertEquals(1, miss(1))
            assertEquals(2, miss(2))
            assertFalse(change().fullScan)
        }
    }

    @Test fun lateResultAndSuccessfulJoinCannotPrimeNextAttempt() {
        val old = begin(1)
        assertEquals(1, miss(2))
        assertNull(history.finish(old, true, 210_000))
        val next = begin(3)
        assertFalse(next.fullScan)
        assertEquals(0, history.finish(next, false, 215_000))
        assertEquals(1, miss(4))
        assertFalse(begin(5).fullScan)
    }

    @Test fun deniedOrAuthenticatedFailureVetoesBothRequestsEvenAfterOpaqueCallback() {
        for (stage in listOf("user_reject", "authentication", "association", "ip_provisioning", "delivered")) {
            history = WifiChannelHistory()
            assertEquals(1, miss(1))
            val trial = begin(2)
            trial.observe("ap_not_found")
            trial.observe(stage)
            trial.observe("unknown")
            trial.observe("ap_no_response")
            assertEquals(0, history.finish(trial, true, 200_000))
            assertEquals(1, miss(3))
            assertFalse(begin(4).fullScan)
        }
    }

    @Test fun missingOrIneligibleRoundBreaksTheStreak() {
        assertEquals(1, miss(1))
        assertEquals(1, miss(3))
        val cancelled = begin(4)
        history.skip(4)
        assertNull(history.finish(cancelled, true, 340_000))
        assertEquals(1, miss(5))
        assertFalse(begin(6).fullScan)
        assertFalse(begin(7).fullScan)
    }

    @Test fun returningToOriginalHotspotOrChannelNeedsTwoFreshMisses() {
        assertEquals(1, miss(1))
        assertEquals(2, miss(2))
        val changed = begin(3, channel = 149)
        assertFalse(changed.fullScan)
        assertEquals(1, miss(4))
        assertNull(history.finish(changed, true, 345_000))
        assertFalse(begin(5, ssid = "other").fullScan)
        assertEquals(1, miss(6))
        assertFalse(begin(7).fullScan)
    }

    @Test fun oldStartOrDenialCannotDisplaceNewTrialAndDuplicateCannotIncrement() {
        val old = begin(1)
        assertEquals(1, history.finish(old, true, 130_000))
        val next = begin(2)
        val stale = begin(1, channel = 149)
        history.skip(1)
        old.observe("user_reject")
        assertNull(history.finish(stale, true, 190_000))
        assertEquals(2, history.finish(next, true, 200_000))
        assertNull(history.finish(next, false, 200_001))
        assertTrue(begin(3).fullScan)
    }

    @Test fun opaqueEarlyFailureAndNonScanErrorsNeverCount() {
        for (stage in listOf(null, "user_reject", "authentication", "association", "ip_provisioning", "address_pending"))
            assertFalse(WifiChannelHistory.isMiss(stage, 60_000, 60_000))
        assertFalse(WifiChannelHistory.isMiss("unavailable", 100, 60_000))
        assertTrue(WifiChannelHistory.isMiss("unavailable", 59_995, 60_000))
        assertTrue(WifiChannelHistory.isMiss("timeout", 60_000, 60_000))
        assertTrue(WifiChannelHistory.isMiss("ap_not_found", 100, 60_000))
    }
}
