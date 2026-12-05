package io.github.hypercar.iap2

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class Iap2ContactFieldsTest {
    @Test fun exactContactMatchRequiresAUniqueLookupKeyAndOmitsConflictingLabels() {
        val home = Iap2ContactCandidate("account/contact-A", "555-0100", "+15550100", "Home")
        val work = home.copy(label = "Work")
        val confirmed = checkNotNull(resolveIap2Contact("+1 (555) 0100", listOf(home)))
        assertEquals("Home", confirmed.label)
        assertEquals(iap2AddressBookId(home.lookupKey), confirmed.addressBookId)
        assertFalse(confirmed.addressBookId!!.contains("account"))
        assertNull(resolveIap2Contact("0100", listOf(home)))
        assertNull(resolveIap2Contact("+15550100;1", listOf(home)))
        assertNull(resolveIap2Contact("+15550100", listOf(home, home.copy(lookupKey = "contact-B"))))
        assertEquals(confirmed.copy(label = null), resolveIap2Contact("+15550100", listOf(home, work)))
    }

    @Test fun aCallLogRowCannotInheritTheNumbersNewContactIdentity() {
        val original = "old%2Fowner"
        val url = "content://com.android.contacts/contacts/lookup/$original/37"
        val old = Iap2ContactFields(iap2AddressBookId(original), "Home")
        val reassigned = Iap2ContactFields(iap2AddressBookId("new-owner"), "Work")
        assertEquals(old, old.confirmedByCallLog(url))
        assertNull(reassigned.confirmedByCallLog(url))
        assertNull(old.confirmedByCallLog(null))
        assertNull(old.confirmedByCallLog(url.replace("com.android.contacts", "other.provider")))
        assertNull(old.confirmedByCallLog(url.replace("com.android.contacts", "10@com.android.contacts")))
        assertNull(old.confirmedByCallLog("$url?directory=123"))
    }

    @Test fun aNewCallToTheSameNumberMustGetItsOwnContactSample() = runBlocking {
        val first = Iap2CallReport(Iap2CallState.ACTIVE, "first-call", "5550100")
        val next = first.copy(id = "second-call")
        val initial = Iap2ContactFields(iap2AddressBookId("previous-contact"), "Home")
        val updated = Iap2ContactFields(iap2AddressBookId("current-contact"), "Work")
        var contact = initial
        val source = Iap2CallContacts(allowed = { true }, lookup = { contact })
        source.refresh(this, listOf(first), 0)
        yield()
        assertEquals(initial, source.enrich(listOf(first), 1).single().contact)
        assertNull(source.enrich(listOf(next), 2).single().contact)

        contact = updated
        source.refresh(this, listOf(next), 2)
        yield()
        assertEquals(updated, source.enrich(listOf(next), 3).single().contact)
        assertNull(source.enrich(listOf(first), 3).single().contact)
    }

    @Test fun callAndPhoneListUseTheirOwnContactFieldNumbersAndHonorSelectors() {
        val contact = Iap2ContactFields(iap2AddressBookId("contact-A"), "Mobile")
        val call = Iap2CallReport(Iap2CallState.RINGING, number = "5550100", contact = contact)
        val callFields = Iap2Csm.parseParams(call.wireBody(setOf(6, 7))).associateBy { it.id }
        assertEquals(contact.addressBookId, callFields.getValue(6).asStringOrNull())
        assertEquals(contact.label, callFields.getValue(7).asStringOrNull())
        assertEquals(listOf(2), Iap2Csm.parseParams(call.wireBody(setOf(2))).map { it.id })

        val row = Iap2PhoneListEntry("5550100", "Alex", contact = contact)
        val subscription = Iap2PhoneListSubscription(read = { Iap2PhoneLists(favorites = listOf(row)) }, submit = Runnable::run)
        val selectors = Iap2Csm.param(3, byteArrayOf()) + Iap2Csm.param(4, byteArrayOf())
        assertTrue(subscription.start(Iap2Csm.group(IAP2_FAVORITES, selectors)))
        val reply = checkNotNull(subscription.drain(0))
        val fields = Iap2Csm.parseParams(Iap2Csm.parseParams(reply.body).single { it.id == 6 }.value).associateBy { it.id }
        assertEquals(contact.label, fields.getValue(3).asStringOrNull())
        assertEquals(contact.addressBookId, fields.getValue(4).asStringOrNull())
    }

    @Test fun recentsCannotSendPreparedContactFieldsAfterContactsPermissionIsRevoked() {
        var contacts = true
        val detail = Iap2ContactFields(iap2AddressBookId("contact-A"), "Home")
        val row = Iap2PhoneListEntry("5550100", "Alex", contact = detail)
        val subscription = Iap2PhoneListSubscription(read = { Iap2PhoneLists(recents = listOf(row)) },
            access = { if (contacts) setOf(IAP2_RECENTS, IAP2_FAVORITES) else setOf(IAP2_RECENTS) },
            submit = Runnable::run)
        assertTrue(subscription.start(Iap2Csm.group(IAP2_RECENTS,
            Iap2Csm.param(3, byteArrayOf()) + Iap2Csm.param(4, byteArrayOf()))))
        val first = checkNotNull(subscription.drain(0))
        val guard = checkNotNull(subscription.guard(first))
        assertTrue(guard.canStart())
        contacts = false
        assertFalse(guard.canStart())
        guard.onDiscarded?.invoke()
        val replacement = checkNotNull(subscription.drain(1))
        val fields = Iap2Csm.parseParams(Iap2Csm.parseParams(replacement.body).single { it.id == 1 }.value)
        assertFalse(fields.any { it.id == 3 || it.id == 4 })
    }

    @Test fun combinedRecentsOmitContactFieldsWhenHistoricalRowsDoNotAgree() {
        val detail = Iap2ContactFields(iap2AddressBookId("new-owner"), "Mobile")
        val newest = Iap2PhoneListEntry("555-0100", "New owner", type = 1, contact = detail)
        val older = newest.copy(number = "5550100", name = "Old owner", contact = null)
        val subscription = Iap2PhoneListSubscription(
            read = { Iap2PhoneLists(recents = listOf(newest, older)) }, submit = Runnable::run)
        val selectors = Iap2Csm.param(3, byteArrayOf()) + Iap2Csm.param(4, byteArrayOf())
        assertTrue(subscription.start(Iap2Csm.group(IAP2_RECENTS, selectors)))
        val reply = checkNotNull(subscription.drain(0))
        val fields = Iap2Csm.parseParams(Iap2Csm.parseParams(reply.body).single { it.id == 1 }.value)
        assertFalse(fields.any { it.id == 3 || it.id == 4 })
        assertArrayEquals(byteArrayOf(2), fields.single { it.id == 9 }.value)
    }

    @Test fun queuedCallStateDropsContactFieldsWhenTheCurrentSampleNoLongerConfirmsThem() {
        val basic = Iap2CallReport(Iap2CallState.RINGING, id = "call", number = "5550100")
        var current = basic.copy(contact = Iap2ContactFields(iap2AddressBookId("contact-A"), "Home"))
        val now = 100L
        val subscription = Iap2StatusSubscriptions(wifi = true, detailedCalls = true, clock = { now },
            callState = { Iap2CallSample.Known(current.state, now, listOf(current)) })
        subscription.authenticated()
        val selectors = listOf(2, 4, 6, 7).fold(byteArrayOf()) { body, field ->
            body + Iap2Csm.param(field, byteArrayOf())
        }
        assertTrue(subscription.handle(Iap2Csm.Frame(0x4154, selectors)))
        val reply = subscription.drain().single()
        assertEquals(listOf(2, 4, 6, 7), Iap2Csm.parseParams(reply.body).map { it.id })
        val guard = checkNotNull(subscription.guardWifiReply(reply))
        current = basic
        assertFalse(guard.canStart())
        guard.onDiscarded?.invoke()
        assertEquals(listOf(2, 4), Iap2Csm.parseParams(subscription.drain().single().body).map { it.id })
    }
}
