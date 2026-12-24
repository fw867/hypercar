package io.github.hypercar.session

import org.junit.Assert.assertEquals
import org.junit.Test

class VpnBindPauseTest {
    private val pause = VpnBindPause(4, 5, "bmw_id85", 6, 7, "AA", "Car", "BB", 100)
    private fun waitMs(now: Long = 100, attempt: Long = 4, selection: Long = 5, profile: String = "bmw_id85",
                       vpn: Long? = 6, wifi: Long? = 7, peer: String? = "aa", ssid: String? = "Car", ap: String? = "bb") =
        pause.remaining(now, attempt, selection, profile, vpn, wifi, peer, ssid, ap)

    @Test fun simultaneousWakesCannotUseAClearedOrReplacedPause() {
        val replacement = VpnBindPause(4, 5, "bmw_id85", 6, 7, "AA", "Car", "BB", 200)
        assertEquals(true, pause.stillOwns(pause, 4, 4))
        assertEquals(false, pause.stillOwns(null, 4, 4))
        assertEquals(false, pause.stillOwns(replacement, 4, 4))
        assertEquals(false, pause.stillOwns(pause, 4, 5))
        assertEquals(false, pause.stillOwns(pause, 3, 4))
    }

    @Test fun stationSwitchOverridesOldLeaseAndPollsAreShared() {
        var reads = 0
        fun observe(now: Long) = pause.observe(now) { handle ->
            assertEquals(7L, handle)
            reads++
            VpnBindPause.Observation(6, if (reads == 1) 7 else 8, "Car")
        }
        fun remaining(now: Long) = pause.remaining(now, 4, 5, "bmw_id85", 6, 7, "AA", "Car", "BB", observe(now))
        assertEquals(15000L, remaining(100))
        repeat(20) { assertEquals(14501L, remaining(599)) }
        assertEquals(1, reads)
        assertEquals(0L, remaining(600))
        assertEquals(2, reads)
        assertEquals(0L, pause.remaining(600, 4, 5, "bmw_id85", 6, null, null, null, null,
            VpnBindPause.Observation(6, 7, "Other")))
    }

    @Test fun cleanupAndRepeatedWakeDoNotShortenOrExtendWindow() {
        assertEquals(15000L, waitMs())
        assertEquals(10000L, waitMs(5100, wifi = null, peer = null, ssid = null, ap = null))
        assertEquals(1L, waitMs(15099))
        assertEquals(0L, waitMs(15100))
        assertEquals(0L, waitMs(15101))
    }

    @Test fun changingNetworkTargetOrAttemptReleasesPause() {
        assertEquals(0L, waitMs(vpn = null))
        assertEquals(0L, waitMs(vpn = 8))
        assertEquals(0L, waitMs(wifi = 8))
        assertEquals(0L, waitMs(peer = "CC"))
        assertEquals(0L, waitMs(ssid = "Other"))
        assertEquals(0L, waitMs(ap = "CC"))
        assertEquals(0L, waitMs(profile = "audi_mib3"))
        assertEquals(0L, waitMs(selection = 6))
        assertEquals(0L, waitMs(attempt = 5))
    }
}
