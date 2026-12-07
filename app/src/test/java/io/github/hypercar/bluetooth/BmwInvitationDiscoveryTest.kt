package io.github.hypercar.bluetooth

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BmwInvitationDiscoveryTest {
    private val prompt: SystemDiscoverabilityPrompt = { _, _ -> }

    @Test fun eligibleAclCanOfferConfirmationWithoutWaitingThirtySeconds() = runTest {
        val discovery = BmwInvitationDiscovery()
        var acl = false
        val selection = async { discovery.awaitSelection(10, { true }, { true }, { true }, urgent = { acl }) }
        runCurrent()
        assertNull(discovery.offer.value)
        acl = true
        advanceTimeBy(501)
        val offer = requireNotNull(discovery.offer.value)
        assertTrue(offer.urgent)
        assertTrue(offer.choose(prompt))
        assertSame(prompt, selection.await())
    }

    @Test fun thirtySecondsOfInvitationWaitOffersOneForegroundChoice() = runTest {
        val discovery = BmwInvitationDiscovery()
        var waiting = false
        val selection = async { discovery.awaitSelection(7, { true }, { waiting }, { true }) }
        advanceTimeBy(40_000)
        assertNull(discovery.offer.value)
        waiting = true
        runCurrent()
        advanceTimeBy(29_999)
        assertNull(discovery.offer.value)
        advanceTimeBy(1)
        runCurrent()
        val offer = requireNotNull(discovery.offer.value)
        assertEquals(7L, offer.attempt)
        assertFalse(selection.isCompleted)
        assertTrue(offer.choose(prompt))
        assertFalse(offer.choose(prompt))
        assertSame(prompt, selection.await())
        assertNull(discovery.offer.value)
    }

    @Test fun listenerOrInvitationChangesInvalidateAnOldClick() = runTest {
        val discovery = BmwInvitationDiscovery()
        var active = true
        var ready = true
        val selection = async { discovery.awaitSelection(8, { active }, { true }, { ready }) }
        advanceTimeBy(30_000)
        runCurrent()
        val old = requireNotNull(discovery.offer.value)
        ready = false
        advanceTimeBy(501)
        assertNull(discovery.offer.value)
        old.choose(prompt)
        ready = true
        advanceTimeBy(501)
        val fresh = requireNotNull(discovery.offer.value)
        assertNotSame(old, fresh)
        active = false
        fresh.choose(prompt)
        assertNull(selection.await())
        assertNull(discovery.offer.value)
    }

    @Test fun retiringAnAttemptPreservesItsSuccessorsOffer() = runTest {
        val discovery = BmwInvitationDiscovery()
        val oldWait = async { discovery.awaitSelection(8, { true }, { true }, { true }) }
        advanceTimeBy(30_001)
        val stale = requireNotNull(discovery.offer.value)
        val nextWait = async { discovery.awaitSelection(9, { true }, { true }, { true }) }
        advanceTimeBy(30_001)
        oldWait.cancelAndJoin()
        assertFalse(stale.choose(prompt))
        val next = requireNotNull(discovery.offer.value)
        assertEquals(9L, next.attempt)
        next.choose(prompt)
        assertSame(prompt, nextWait.await())
    }
}
