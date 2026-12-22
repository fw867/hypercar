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
    // A worker dials synchronously. Cancel only the exact transport it registered,
    // never a later socket found by looking up the same Bluetooth address.
    private class Dial(val link: Link, val registration: Long, val cancel: () -> Unit)
    private var pending: Dial? = null
    // The per-device rate limit survives a brief ACL flap. A stale failure cannot extend it.
    private val retryAfter = mutableMapOf<String, Long>()

    @Synchronized fun signal(
        address: String, selection: RfcommCarSelection, event: Event, now: Long, sessionActive: Boolean = false,
    ): Boolean {
        val key = address.uppercase(Locale.ROOT)
        if (!CarTargetPolicy.acceptsIncoming(selection.target, key)) return false
        if (sessionActive && key !in disconnected && key !in links) return false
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
        links.remove(key)?.let { cancelPending(it) }
    }

    @Synchronized fun reset() {
        retire()
        links.clear()
        disconnected.clear()
        retryAfter.clear()
    }

    // Called after the last potentially blocking lookup and diagnostic, before connect().
    // cancel must only mark the captured transport and schedule its close.
    @Synchronized fun beginDial(link: Link, registration: Long, now: Long, cancel: () -> Unit): Boolean {
        if (pending != null || !current(link, link.selection) || !link.eligible || now < link.due) return false
        pending = Dial(link, registration, cancel)
        return true
    }

    private fun cancelPending(link: Link) {
        val dial = pending?.takeIf { it.link === link } ?: return
        pending = null
        dial.cancel()
    }

    @Synchronized fun releaseDial(link: Link, registration: Long) {
        if (pending?.link === link && pending?.registration == registration) pending = null
    }

    // Inbound retirement and publication of the outbound session are mutually exclusive.
    @Synchronized fun claimDial(link: Link, registration: Long): Boolean {
        if (pending?.link !== link || pending?.registration != registration) return false
        pending = null
        retire()
        return true
    }

    // The RFCOMM listener can beat both the ACL broadcast and the cold-start scan.
    // Remember that this ACL already supplied a session until a real disconnect.
    @Synchronized fun inbound(address: String?, selection: RfcommCarSelection?) {
        if (selection == null || address == null || !CarTargetPolicy.acceptsIncoming(selection.target, address)) return
        val key = address.uppercase(Locale.ROOT)
        val previous = links[key]
        if (previous != null && !previous.selection.isCurrent(selection)) return
        if (key !in disconnected && previous == null) links[key] = Link(key, selection, 0L)
        retire()
    }

    @Synchronized fun retire() {
        for (link in links.values) {
            link.failures = ATTEMPTS
            link.eligible = false
            link.needsCheck = false
            cancelPending(link)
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
