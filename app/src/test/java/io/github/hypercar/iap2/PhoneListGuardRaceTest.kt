package io.github.hypercar.iap2

import org.junit.Assert.*
import org.junit.Test

class PhoneListGuardRaceTest {
    @Test fun statusOnlyReplyRemainsSendableButCannotOutliveItsSubscription() {
        val lists = Iap2PhoneListSubscription()
        assertTrue(lists.start(Iap2Csm.group(1, Iap2Csm.param(1, byteArrayOf()))))
        val frame = checkNotNull(lists.drain(0))
        val guard = lists.guard(frame)
        assertTrue(guard.canStart())
        assertTrue(guard.firstWriteDeadline > 0)
        lists.stop()
        assertFalse(guard.canStart())
        assertFalse(lists.guard(frame).canStart())
    }

    @Test fun revokedRfcommRecordsMustNotLoseTheirWriteGuard() = checkRace(false)
    @Test fun revokedWifiRecordsMustNotLoseTheirWriteGuard() = checkRace(true)

    private fun checkRace(wifi: Boolean) {
        var allowed = true
        val jobs = ArrayDeque<Runnable>()
        val lists = Iap2PhoneListSubscription(
            read = { Iap2PhoneLists(listOf(Iap2PhoneListEntry("5550101", "Fixture")), null) },
            access = { if (allowed) setOf(IAP2_RECENTS) else emptySet() }, submit = jobs::addLast)
        val status = Iap2StatusSubscriptions(wifi = wifi, phoneLists = lists)
        status.authenticated()
        status.handle(Iap2Csm.Frame(0x4170, Iap2Csm.group(1, Iap2Csm.param(1, byteArrayOf()))))
        assertTrue(status.drain(0).isEmpty())
        val unavailable = status.drain(1500).single()
        checkNotNull(status.guardPhoneListReply(unavailable)).onWritten?.invoke()
        jobs.removeFirst().run() // First slow query finishes after its refresh deadline.
        val records = status.drain(6000).single() // Starts a second query and returns cached records.
        assertTrue(Iap2Csm.parseParams(records.body).any { it.id == IAP2_RECENTS })
        assertEquals(1, jobs.size)
        allowed = false
        jobs.removeFirst().run() // Async completion observes revoked permission before caller obtains the guard.
        val guard = if (wifi) status.guardWifiReply(records) else status.guardPhoneListReply(records)
        assertNotNull("Missing guard makes the real caller fall back to unguarded send", guard)
        assertFalse(guard!!.canStart())
    }
}
