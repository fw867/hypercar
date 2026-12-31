package io.github.hypercar.net

import java.security.MessageDigest

/** Temporary first-pair hint only. Never save credentials or replace the verified AP history. */
internal class WifiChannelHistory {
    companion object {
        private const val WINDOW_MS = 10 * 60_000L

        fun eligible(bmwPolicy: Boolean, sdk: Int, channel: Int, reconnect: Boolean,
                     learned: Boolean, explicitAp: Boolean): Boolean =
            bmwPolicy && sdk >= 34 && !reconnect && !learned && !explicitAp &&
                CarWifiJoinPolicy.frequency(channel) != null

        fun isMiss(stage: String?, elapsed: Long, budget: Long): Boolean = when (stage) {
            "ap_not_found", "ap_no_response" -> true
            "timeout", "unavailable" -> elapsed >= budget - 1_000L
            else -> false
        }
    }

    class Trial(val attempt: Long, val fullScan: Boolean) {
        // A channel request and its fallback have separate listeners. A late denial
        // from either must veto this trial even if a subsequent status is opaque.
        private var veto = false
        @Synchronized fun observe(stage: String) {
            when (stage) {
                "user_reject", "authentication", "association", "ip_provisioning", "delivered" -> veto = true
            }
        }
        @Synchronized fun qualifies() = !veto && !fullScan
    }
    private var key: ByteArray? = null
    private var active: Trial? = null
    private var misses = 0
    private var lastAttempt: Long? = null
    private var latestAttempt = Long.MIN_VALUE
    private var lastMissAt = 0L

    @Synchronized fun skip(attempt: Long) {
        if (attempt < latestAttempt) return
        latestAttempt = attempt
        active = null
        key = null
        misses = 0
        lastAttempt = null
    }

    @Synchronized fun begin(attempt: Long, hotspot: BluetoothHotspot, channel: Int, security: Int?,
                            password: String, now: Long): Trial {
        if (attempt < latestAttempt) return Trial(attempt, false)
        latestAttempt = attempt
        val digest = MessageDigest.getInstance("SHA-256")
        for (part in listOf(hotspot.peer.uppercase(), hotspot.ssid, channel.toString(), security.toString(),
                RawWpaKey.canonical(password))) {
            val bytes = part.toByteArray()
            digest.update(bytes.size.toByte())
            digest.update(bytes)
        }
        val next = digest.digest()
        // A cancelled join or intervening attempt without an eligible request breaks the streak.
        val previous = lastAttempt
        if (!next.contentEquals(key) || now - lastMissAt !in 0 until WINDOW_MS ||
            previous != null && attempt != previous && attempt != previous + 1) {
            misses = 0
            lastAttempt = null
        }
        key = next
        return Trial(attempt, misses >= 2 && attempt != lastAttempt).also { active = it }
    }

    @Synchronized fun finish(trial: Trial, failedBoth: Boolean, now: Long): Int? {
        if (active !== trial) return null
        active = null
        if (!failedBoth || !trial.qualifies()) {
            misses = 0
        } else if (trial.attempt != lastAttempt) {
            misses++
            lastMissAt = now
        }
        lastAttempt = trial.attempt
        return misses
    }
}
