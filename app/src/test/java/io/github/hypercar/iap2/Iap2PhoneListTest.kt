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

    @Test fun resubscriptionReadsImmediatelyEvenWhenPreviousQueryHasNotReturned() {
        for (stop in listOf(true, false)) {
            var access = setOf(1)
            val tasks = mutableListOf<Runnable>()
            val lists = Iap2PhoneListSubscription(
                read = { ids -> if (1 in ids) Iap2PhoneLists(listOf(incoming), null) else Iap2PhoneLists(null, listOf(favorite)) },
                access = { access }, submit = tasks::add)
            assertTrue(lists.start(request.body))
            assertNull(lists.drain(0))
            if (stop) lists.stop()
            access = setOf(6)
            if (stop) assertTrue(lists.start(request.body))
            assertNull(lists.drain(1))
            assertEquals(2, tasks.size)
            tasks[1].run()
            tasks[0].run()
            val fields = Iap2Csm.parseParams(checkNotNull(lists.drain(2)).body)
            assertEquals(1, fields.single { it.id == 5 }.value.single().toInt())
            assertFalse(fields.any { it.id == 1 })
            assertEquals(2, tasks.size)
        }
    }

    @Test fun aRevokedReplyCannotBecomeValidAgainWhenPermissionsReturn() {
        var granted = true
        val lists = Iap2PhoneListSubscription(
            read = { Iap2PhoneLists(listOf(incoming), listOf(favorite)) },
            access = { if (granted) setOf(1, 6) else emptySet() }, submit = Runnable::run)
        val status = Iap2StatusSubscriptions(phoneLists = lists)
        status.authenticated(); status.handle(request)
        val reply = status.drain(0).single()
        val guard = checkNotNull(status.guardPhoneListReply(reply))
        assertTrue(guard.canStart())
        granted = false
        assertFalse(guard.canStart())
        granted = true
        assertFalse(guard.canStart())
        assertFalse(checkNotNull(guard.liveSourceAllowsFirstWrite).invoke())
        val fresh = status.drain(1).single()
        assertNotSame(reply, fresh)
        assertTrue(checkNotNull(status.guardPhoneListReply(fresh)).canStart())
    }

    @Test fun lateQueryCompletionDoesNotClearTheReplacementReadOrPublishOldRows() {
        val tasks = mutableListOf<Runnable>()
        lateinit var lists: Iap2PhoneListSubscription
        var first = true
        lists = Iap2PhoneListSubscription(read = {
            if (first) {
                first = false
                lists.stop()
                lists.start(request.body)
                lists.drain(1)
                Iap2PhoneLists(listOf(incoming), null)
            } else Iap2PhoneLists(listOf(outgoing), null)
        }, access = { setOf(1) }, submit = tasks::add)
        lists.start(request.body)
        assertNull(lists.drain(0))
        tasks.removeAt(0).run()
        assertEquals(1, tasks.size)
        assertNull(lists.drain(2))
        tasks.removeAt(0).run()
        val fresh = Iap2Csm.parseParams(checkNotNull(lists.drain(3)).body).single { it.id == 1 }
        assertEquals(outgoing.number, Iap2Csm.parseParams(fresh.value).single { it.id == 1 }.asStringOrNull())
    }

    @Test fun anOldReadCannotReturnAfterAnObservedPermissionRevocationAndGrant() {
        var granted = true
        val tasks = mutableListOf<Runnable>()
        var reads = 0
        val lists = Iap2PhoneListSubscription(
            read = { reads++; Iap2PhoneLists(listOf(outgoing), null) },
            access = { if (granted) setOf(1) else emptySet() }, submit = tasks::add)
        val status = Iap2StatusSubscriptions(phoneLists = lists)
        status.authenticated(); status.handle(request)
        assertTrue(status.drain(0).isEmpty())
        granted = false
        val unavailable = status.drain(1).single()
        checkNotNull(status.guardPhoneListReply(unavailable)).onWritten?.invoke()
        granted = true
        tasks.removeAt(0).run()
        assertEquals("A revoked task must not begin a contact query", 0, reads)
        assertTrue(status.drain(2).isEmpty())
        assertEquals(1, tasks.size)
        tasks.removeAt(0).run()
        val reply = status.drain(3).single()
        val recent = Iap2Csm.parseParams(reply.body).first { it.id == 1 }
        assertEquals(outgoing.number, Iap2Csm.parseParams(recent.value).first { it.id == 1 }.asStringOrNull())
    }

    @Test fun replacingTheReceiverPermanentlyRevokesItsPreparedRecords() {
        var publishing = true
        val peer = Iap2EndpointGeneration(publisher = { publishing })
        val lists = Iap2PhoneListSubscription(
            read = { Iap2PhoneLists(listOf(incoming), listOf(favorite)) },
            access = { if (peer.canPublish) setOf(1, 6) else emptySet() }, submit = Runnable::run)
        val status = Iap2StatusSubscriptions(phoneLists = lists)
        status.authenticated(); status.handle(request)
        val guard = checkNotNull(status.guardPhoneListReply(status.drain(0).single()))
        publishing = false // The old socket can still be alive while its publication lease is revoked.
        assertFalse(guard.canStart())
        publishing = true
        assertFalse(guard.canStart())
    }

    @Test fun revokingContactsDropsPreparedLabelsAndFavoritesButKeepsAuthorizedRecents() {
        var granted = setOf(1, 6)
        val row = incoming.copy(contact = Iap2ContactFields("contact-id", "mobile"))
        val lists = Iap2PhoneListSubscription(read = { Iap2PhoneLists(listOf(row), listOf(favorite)) },
            access = { granted }, submit = Runnable::run)
        val status = Iap2StatusSubscriptions(phoneLists = lists)
        status.authenticated()
        status.handle(Iap2Csm.Frame(0x4170, Iap2Csm.group(1, Iap2Csm.param(3, byteArrayOf()) +
            Iap2Csm.param(4, byteArrayOf())) + Iap2Csm.group(6, Iap2Csm.param(2, byteArrayOf()))))
        val old = status.drain(0).single()
        assertTrue(Iap2Csm.parseParams(Iap2Csm.parseParams(old.body).first { it.id == 1 }.value).any { it.id == 4 })
        val guard = checkNotNull(status.guardPhoneListReply(old))
        granted = setOf(1)
        assertFalse(guard.canStart())
        val fresh = status.drain(1).single()
        val fields = Iap2Csm.parseParams(fresh.body)
        assertArrayEquals(byteArrayOf(1), fields.first { it.id == 0 }.value)
        assertArrayEquals(byteArrayOf(0), fields.first { it.id == 5 }.value)
        val recent = Iap2Csm.parseParams(fields.first { it.id == 1 }.value)
        assertEquals(incoming.number, recent.first { it.id == 1 }.asStringOrNull())
        assertTrue(recent.none { it.id == 3 || it.id == 4 })
        guard.onDiscarded?.invoke() // Late cleanup of old bytes must not revoke the fresh reply.
        assertTrue(checkNotNull(status.guardPhoneListReply(fresh)).canStart())
    }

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

    @Test fun losingTheReceiverWhileReadingCannotExposeListsOrReplayThemToANewReceiver() {
        var trusted = true
        val tasks = mutableListOf<Runnable>()
        val list = Iap2PhoneListSubscription(
            read = { Iap2PhoneLists(listOf(incoming), listOf(favorite)) },
            access = { if (trusted) setOf(IAP2_RECENTS, IAP2_FAVORITES) else emptySet() },
            submit = tasks::add)
        val status = Iap2StatusSubscriptions(phoneLists = list)
        status.authenticated()
        status.handle(request)
        assertTrue(status.drain(0).isEmpty())
        trusted = false
        tasks.removeAt(0).run()
        val unavailable = status.drain(1).single()
        assertEquals(listOf(0, 5), Iap2Csm.parseParams(unavailable.body).map { it.id })
        assertTrue(Iap2Csm.parseParams(unavailable.body).all { it.value.contentEquals(byteArrayOf(0)) })
        checkNotNull(status.guardPhoneListReply(unavailable)).onWritten?.invoke()
        status.restartLink()
        trusted = true
        assertTrue(status.drain(2).isEmpty()) // A new receiver still needs its own 0x4170.
        status.handle(request)
        assertTrue(status.drain(3).isEmpty())
        tasks.removeAt(0).run()
        assertEquals(0x4171, status.drain(4).single().messageId)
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
