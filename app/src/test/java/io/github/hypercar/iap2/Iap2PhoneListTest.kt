package io.github.hypercar.iap2

import org.junit.Assert.*
import org.junit.Test

class Iap2PhoneListTest {
    private val incoming = Iap2PhoneListEntry("5550101", "Alex", type = 1, timestamp = 100, duration = 42)
    private val outgoing = Iap2PhoneListEntry("5550102", "Sam", type = 2, timestamp = 95, duration = 12)
    private val favorite = Iap2PhoneListEntry("5550103", "Chris")
    private val request = Iap2Csm.Frame(0x4170,
        Iap2Csm.group(1, Iap2Csm.param(7, byteArrayOf()) + Iap2Csm.param(8, byteArrayOf())) +
            Iap2Csm.u16(3, 1) + Iap2Csm.group(6, Iap2Csm.param(2, byteArrayOf())))

    @Test fun listRepliesContainRequestedRecordsAndCountOverEitherTransport() {
        for (wifi in listOf(false, true)) {
            val list = Iap2PhoneListSubscription(
                read = { Iap2PhoneLists(listOf(incoming, outgoing), listOf(favorite)) }, submit = Runnable::run)
            val status = Iap2StatusSubscriptions(wifi = wifi, phoneLists = list)
            assertTrue(status.handle(request))
            assertTrue(status.drain(0).isEmpty())
            status.authenticated()
            val reply = status.drain(0).single()
            assertEquals(0x4171, reply.messageId)
            val fields = Iap2Csm.parseParams(reply.body).associateBy { it.id }
            assertArrayEquals(byteArrayOf(1), fields.getValue(0).value)
            assertArrayEquals(byteArrayOf(0, 1), fields.getValue(2).value)
            assertArrayEquals(byteArrayOf(1), fields.getValue(5).value)
            assertArrayEquals(byteArrayOf(0, 1), fields.getValue(7).value)
            val recent = Iap2Csm.parseParams(fields.getValue(1).value).associateBy { it.id }
            assertEquals(incoming.number, recent.getValue(1).asStringOrNull())
            assertArrayEquals(Iap2Csm.u64Bytes(100), recent.getValue(7).value)
            assertArrayEquals(Iap2Csm.u32Bytes(42), recent.getValue(8).value)
            val favoriteFields = Iap2Csm.parseParams(fields.getValue(6).value).associateBy { it.id }
            assertEquals(favorite.name, favoriteFields.getValue(2).asStringOrNull())
            val guard = if (wifi) status.guardWifiReply(reply) else status.guardPhoneListReply(reply)
            checkNotNull(guard).onWritten?.invoke()
            assertTrue(status.drain(5_000).isEmpty())
        }
    }

    @Test fun contactsPermissionAloneDoesNotReadTheCallLog() {
        val list = Iap2PhoneListSubscription(
            read = { wanted ->
                assertEquals(setOf(IAP2_FAVORITES), wanted)
                Iap2PhoneLists(favorites = listOf(favorite))
            }, access = { setOf(IAP2_FAVORITES) }, submit = Runnable::run)
        val status = Iap2StatusSubscriptions(phoneLists = list)
        status.authenticated()
        status.handle(request)
        val fields = Iap2Csm.parseParams(status.drain(0).single().body)
        assertEquals(listOf(0, 5, 6, 7), fields.map { it.id })
        assertArrayEquals(byteArrayOf(0), fields.first().value)
    }

    @Test fun stopAndPermissionRevocationFencePreparedListReplies() {
        for (wifi in listOf(false, true)) checkStopAndPermissionRevocation(wifi)
    }

    private fun checkStopAndPermissionRevocation(wifi: Boolean) {
        var allow = true
        val queued = mutableListOf<Runnable>()
        val lists = Iap2PhoneListSubscription(
            read = { Iap2PhoneLists(listOf(incoming), null) }, access = { if (allow) setOf(1) else emptySet() },
            submit = { queued += it })
        val status = Iap2StatusSubscriptions(wifi = wifi, phoneLists = lists)
        status.authenticated()
        status.handle(request)
        assertTrue(status.drain(0).isEmpty())
        status.handle(Iap2Csm.Frame(0x4172, byteArrayOf()))
        queued.removeAt(0).run()
        assertTrue(status.drain(1).isEmpty())
        status.handle(request)
        assertTrue(status.drain(2).isEmpty())
        queued.removeAt(0).run()
        val reply = status.drain(3).single()
        val guard = checkNotNull(if (wifi) status.guardWifiReply(reply) else status.guardPhoneListReply(reply))
        assertTrue(guard.canStart())
        allow = false
        assertFalse(guard.canStart())
        guard.onDiscarded?.invoke()
        val unavailable = status.drain(4).single()
        assertEquals(listOf(0, 5), Iap2Csm.parseParams(unavailable.body).map { it.id })
        assertTrue(Iap2Csm.parseParams(unavailable.body).all { it.value.contentEquals(byteArrayOf(0)) })
    }
}
