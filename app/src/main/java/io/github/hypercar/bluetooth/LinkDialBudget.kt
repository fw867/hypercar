package io.github.hypercar.bluetooth

import io.github.hypercar.iap2.RfcommCarSelection
import java.util.Locale

/** Corsair only. A link object belongs to one ACL lifetime and one target selection.
 * Broadcasts invalidate it immediately, including while SDP or connect() is blocked.
 * No Bluetooth calls or waits under this lock. Times use elapsedRealtime.
 */
internal class LinkDialBudget {
    companion object {
        const val GRACE_MS = 8_000L
        const val RETRY_MS = 10_000L
        const val ATTEMPTS = 3
    }

    class Link(val address: String, val selection: RfcommCarSelection, var due: Long) {
        var needsCheck = true
        var eligible = false
        var failures = 0
    }

    enum class Event { SEED, CONNECTED, BONDED, SERVICE }

    // Keep a completed link until disconnect. Duplicate broadcasts must not restart its budget.
    private val links = linkedMapOf<String, Link>()
    private val disconnected = mutableSetOf<String>()
    private val retryAfter = mutableMapOf<String, Long>()

    @Synchronized fun signal(address: String, selection: RfcommCarSelection, event: Event, now: Long): Boolean {
        val key = address.uppercase(Locale.ROOT)
        if (!CarTargetPolicy.acceptsIncoming(selection.target, key)) return false
        if (event == Event.CONNECTED) disconnected.remove(key)
        if (key in disconnected) return false
        val existing = links[key]
        if (existing != null) {
            if (!existing.selection.isCurrent(selection) || existing.eligible ||
                existing.failures >= ATTEMPTS || existing.needsCheck || event == Event.SEED) return false
            existing.needsCheck = true
            return true
        }
        // A late UUID by itself is never evidence of an active ACL.
        if (event == Event.SERVICE) return false
        links[key] = Link(key, selection, maxOf(now + GRACE_MS, retryAfter[key] ?: 0L))
        return true
    }

    @Synchronized fun disconnect(address: String) {
        val key = address.uppercase(Locale.ROOT)
        disconnected.add(key)
        links.remove(key)
    }

    @Synchronized fun reset() {
        links.clear()
        disconnected.clear()
        retryAfter.clear()
    }

    @Synchronized fun retire() {
        for (link in links.values) {
            link.failures = ATTEMPTS
            link.eligible = false
            link.needsCheck = false
        }
    }

    @Synchronized fun nextCheck(): Link? =
        links.values.firstOrNull { it.needsCheck }?.also { it.needsCheck = false }

    @Synchronized fun current(link: Link, selection: RfcommCarSelection?): Boolean =
        links[link.address] === link && link.failures < ATTEMPTS && link.selection.isCurrent(selection)

    @Synchronized fun invalidate(link: Link) {
        if (links[link.address] === link) link.eligible = false
    }

    @Synchronized fun confirm(link: Link, selection: RfcommCarSelection?): Boolean {
        if (!current(link, selection)) return false
        link.eligible = true
        link.needsCheck = false
        return true
    }

    @Synchronized fun ready(selection: RfcommCarSelection, now: Long): Link? =
        links.values.firstOrNull { it.eligible && current(it, selection) && now >= it.due }

    @Synchronized fun waitMillis(selection: RfcommCarSelection, now: Long): Long {
        if (links.values.any { it.needsCheck }) return 0
        val next = links.values.filter { it.eligible && current(it, selection) }.minOfOrNull { it.due } ?: return 30_000L
        return (next - now).coerceIn(0L, 30_000L)
    }

    @Synchronized fun failed(link: Link, now: Long): Int? {
        if (!current(link, link.selection)) return null
        link.due = now + RETRY_MS
        retryAfter[link.address] = link.due
        link.failures++
        if (link.failures == ATTEMPTS) link.eligible = false
        return ATTEMPTS - link.failures
    }
}
