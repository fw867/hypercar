package io.github.hypercar.bluetooth

import kotlinx.coroutines.CompletableDeferred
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

    @Test fun firstPairingOrShellFailureCanOfferAnImmediateNonUrgentChoice() = runTest {
        val discovery = BmwInvitationDiscovery()
        var requesting = false
        val selection = async {
            discovery.awaitSelection(10, { true }, { true }, { requesting }, immediate = { requesting })
        }
        runCurrent()
        assertNull(discovery.offer.value)
        requesting = true
        advanceTimeBy(501)
        val offer = requireNotNull(discovery.offer.value)
        assertFalse(offer.urgent)
        assertTrue(offer.choose(prompt))
        assertSame(prompt, selection.await())
        assertNull(discovery.offer.value)
    }

    @Test fun anExplicitUnbondedTargetCanOfferFirstPairingDiscovery() {
        val car = "AA:BB:CC:DD:EE:01"
        var bonded = false
        fun preparation() = ReconnectDiscoverability.preparationKey(
            "bmw_id6", manual = true, car, listening = true, connectionAllowed = true, emptySet(),
        ) { if (bonded) "BMW" else null }

        assertTrue(firstPairingDiscoverabilityReady(true, false, true, ::preparation))
        assertFalse(firstPairingDiscoverabilityReady(false, false, true, ::preparation))
        assertFalse(firstPairingDiscoverabilityReady(true, true, true, ::preparation))
        assertFalse(firstPairingDiscoverabilityReady(true, false, false, ::preparation))
        bonded = true
        assertFalse(firstPairingDiscoverabilityReady(true, false, true, ::preparation))
    }

    @Test fun clickSurvivesUntilATransientReservationIsReleased() = runTest {
        val reservation = DiscoverabilityReservation()
        val discovery = BmwInvitationDiscovery(reservation)
        val selection = async { discovery.awaitSelection(10, { true }, { true }, { true }, immediate = { true }) }
        runCurrent()
        val offer = requireNotNull(discovery.offer.value)
        assertTrue(reservation.acquire())
        assertTrue(offer.choose(prompt))
        runCurrent()
        assertFalse(selection.isCompleted)

        reservation.release()
        assertSame(prompt, selection.await())
        assertEquals(DiscoverabilityReservation.Phase.RESERVED, reservation.phase)
        assertNull(discovery.offer.value)
    }

    @Test fun deferredClickCannotReserveForAReplacedAttempt() = runTest {
        val reservation = DiscoverabilityReservation()
        val discovery = BmwInvitationDiscovery(reservation)
        var attempt = 10L
        val selection = async { discovery.awaitSelection(10, { attempt == 10L }, { true }, { true }, immediate = { true }) }
        runCurrent()
        assertTrue(reservation.acquire())
        assertTrue(requireNotNull(discovery.offer.value).choose(prompt))
        runCurrent()
        assertFalse(selection.isCompleted)

        attempt = 11L
        reservation.release()
        assertNull(selection.await())
        assertEquals(DiscoverabilityReservation.Phase.IDLE, reservation.phase)
        assertNull(discovery.offer.value)
    }

    @Test fun changedUrgencyReplacesADeferredClickWithinTheSameAttempt() = runTest {
        val reservation = DiscoverabilityReservation()
        val discovery = BmwInvitationDiscovery(reservation)
        var urgent = false
        val selection = async {
            discovery.awaitSelection(10, { true }, { true }, { true }, urgent = { urgent }, immediate = { true })
        }
        runCurrent()
        val oldOffer = requireNotNull(discovery.offer.value)
        assertTrue(reservation.acquire())
        assertTrue(oldOffer.choose(prompt))
        runCurrent()

        urgent = true
        reservation.release()
        advanceTimeBy(501)
        val currentOffer = requireNotNull(discovery.offer.value)
        assertNotSame(oldOffer, currentOffer)
        assertTrue(currentOffer.urgent)
        assertFalse(selection.isCompleted)
        val newPrompt: SystemDiscoverabilityPrompt = { _, _ -> }
        assertTrue(currentOffer.choose(newPrompt))
        assertSame(newPrompt, selection.await())
    }

    @Test fun anotherWindowDiscardsTheDeferredClickAndReoffersWhenItCloses() = runTest {
        val reservation = DiscoverabilityReservation()
        val discovery = BmwInvitationDiscovery(reservation)
        val selection = async { discovery.awaitSelection(10, { true }, { true }, { true }, immediate = { true }) }
        runCurrent()
        val oldOffer = requireNotNull(discovery.offer.value)
        assertTrue(reservation.acquire())
        assertTrue(oldOffer.choose(prompt))
        runCurrent()

        reservation.start()
        advanceTimeBy(501)
        assertNull(discovery.offer.value)
        reservation.release()
        advanceTimeBy(501)
        val currentOffer = requireNotNull(discovery.offer.value)
        assertNotSame(oldOffer, currentOffer)
        assertFalse(selection.isCompleted)
        val newPrompt: SystemDiscoverabilityPrompt = { _, _ -> }
        assertTrue(currentOffer.choose(newPrompt))
        assertSame(newPrompt, selection.await())
    }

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

    @Test fun losingTheSelectedAclBeforeLaunchRestoresTheNormalOffer() = runTest {
        val reservation = DiscoverabilityReservation()
        val discovery = BmwInvitationDiscovery(reservation)
        var acl: Any? = Any()
        val permissionResult = CompletableDeferred<Unit>()
        var confirmations = 0
        val selecting = async {
            discovery.offerWindow(10, { true }, { true }, { true }, urgent = { acl }) { _, stillEligible ->
                permissionResult.await()
                val launched = stillEligible()
                if (launched) confirmations++
                reservation.release()
                launched
            }
        }
        runCurrent()
        val aclOffer = requireNotNull(discovery.offer.value)
        assertTrue(aclOffer.urgent)
        assertTrue(aclOffer.choose(prompt))
        runCurrent()
        assertEquals(DiscoverabilityReservation.Phase.RESERVED, reservation.phase)

        acl = null
        permissionResult.complete(Unit)
        runCurrent()
        assertEquals(0, confirmations)
        val normalOffer = requireNotNull(discovery.offer.value)
        assertFalse(normalOffer.urgent)
        assertTrue(normalOffer.choose(prompt))
        selecting.await()
        assertEquals(1, confirmations)
    }

    @Test fun aDifferentEligibleAclCannotLaunchTheOriginalUrgentTap() = runTest {
        val reservation = DiscoverabilityReservation()
        val discovery = BmwInvitationDiscovery(reservation)
        var acl = Any()
        val permissionResult = CompletableDeferred<Unit>()
        var confirmations = 0
        val selecting = async {
            discovery.offerWindow(10, { true }, { true }, { true }, urgent = { acl }) { _, stillEligible ->
                permissionResult.await()
                val launched = stillEligible()
                if (launched) confirmations++
                reservation.release()
                launched
            }
        }
        runCurrent()
        val oldOffer = requireNotNull(discovery.offer.value)
        assertTrue(oldOffer.choose(prompt))
        runCurrent()
        assertEquals(DiscoverabilityReservation.Phase.RESERVED, reservation.phase)

        acl = Any()
        permissionResult.complete(Unit)
        runCurrent()
        assertEquals(0, confirmations)
        val newOffer = requireNotNull(discovery.offer.value)
        assertNotSame(oldOffer, newOffer)
        assertTrue(newOffer.urgent)
        assertTrue(newOffer.choose(prompt))
        selecting.await()
        assertEquals(1, confirmations)
    }

    @Test fun aSecondPhysicalAclGetsItsOwnOfferAfterTheFirstIsDeclined() = runTest {
        val reservation = DiscoverabilityReservation()
        val discovery = BmwInvitationDiscovery(reservation)
        var current = true
        var acl: Any? = Any()
        var prompts = 0
        val selecting = async {
            discovery.offerWindow(10, { current }, { acl != null }, { true },
                urgent = { acl }, opportunity = { acl }) { _, stillEligible ->
                assertTrue(stillEligible())
                prompts++
                reservation.release()
                true
            }
        }
        runCurrent()
        val first = requireNotNull(discovery.offer.value)
        assertTrue(first.choose(prompt))
        advanceTimeBy(1_000)
        assertEquals(1, prompts)
        assertNull(discovery.offer.value)

        acl = null
        advanceTimeBy(1_000)
        assertNull(discovery.offer.value)
        acl = Any()
        advanceTimeBy(501)
        val second = requireNotNull(discovery.offer.value)
        assertNotSame(first, second)
        assertTrue(second.choose(prompt))
        advanceTimeBy(1_000)
        assertEquals(2, prompts)
        assertNull(discovery.offer.value)

        current = false
        selecting.await()
    }

    @Test fun renewalConfirmationKeepsPublishingForTheNextPhysicalAcl() = runTest {
        for (granted in listOf(false, true)) {
            val reservation = DiscoverabilityReservation()
            val discovery = BmwInvitationDiscovery(reservation)
            val firstAcl = Any()
            val nextAcl = Any()
            var recovery: Any? = null
            var urgent: Any? = null
            var current = true
            var prompts = 0
            val selecting = async {
                discovery.offerWindow(10, { current }, { true }, { true }, urgent = { urgent ?: recovery },
                    opportunity = { null }) { _, stillEligible ->
                    assertTrue(stillEligible())
                    if (prompts++ == 0 && granted) reservation.start() else reservation.release()
                    true
                }
            }
            runCurrent()
            recovery = firstAcl
            advanceTimeBy(501)
            val recoveryOffer = requireNotNull(discovery.offer.value)
            assertTrue(recoveryOffer.urgent)
            assertTrue(recoveryOffer.choose(prompt))
            advanceTimeBy(1_000)
            assertEquals(1, prompts)
            assertNull(discovery.offer.value)

            // The same physical link still qualifies after either result, but its prompt is consumed.
            advanceTimeBy(1_000)
            assertNull(discovery.offer.value)

            recovery = null
            urgent = nextAcl
            if (granted) {
                advanceTimeBy(1_000)
                assertNull(discovery.offer.value)
                reservation.release()
            }
            advanceTimeBy(501)
            val nextOffer = requireNotNull(discovery.offer.value)
            assertTrue(nextOffer.urgent)
            assertTrue(nextOffer.choose(prompt))
            advanceTimeBy(1_000)
            assertEquals(2, prompts)

            current = false
            selecting.await()
        }
    }

    @Test fun obsoleteNonAclShellFailureCannotAuthorizeTheSelectedConfirmation() = runTest {
        val reservation = DiscoverabilityReservation()
        val discovery = BmwInvitationDiscovery(reservation)
        var shellFailure: Any? = Any()
        val permissionResult = CompletableDeferred<Unit>()
        var confirmations = 0
        val selecting = async {
            discovery.offerWindow(10, { true }, { true }, { true },
                immediate = { shellFailure != null }, opportunity = { shellFailure }) { _, stillEligible ->
                permissionResult.await()
                val launched = stillEligible()
                if (launched) confirmations++
                reservation.release()
                launched
            }
        }
        runCurrent()
        val shellOffer = requireNotNull(discovery.offer.value)
        assertFalse(shellOffer.urgent)
        assertTrue(shellOffer.choose(prompt))
        runCurrent()

        shellFailure = null
        permissionResult.complete(Unit)
        runCurrent()
        assertEquals(0, confirmations)
        val normalOffer = requireNotNull(discovery.offer.value)
        assertNotSame(shellOffer, normalOffer)
        assertTrue(normalOffer.choose(prompt))
        runCurrent()
        assertEquals(1, confirmations)
        selecting.cancelAndJoin()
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

    private suspend fun BmwInvitationDiscovery.awaitSelection(
        attempt: Long,
        current: () -> Boolean,
        waiting: () -> Boolean,
        ready: () -> Boolean,
        urgent: () -> Boolean = { false },
        immediate: () -> Boolean = { false },
    ): SystemDiscoverabilityPrompt? {
        var selected: SystemDiscoverabilityPrompt? = null
        offerWindow(attempt, current, waiting, ready, { true.takeIf { urgent() } }, immediate) { prompt, _ ->
            selected = prompt
            true
        }
        return selected
    }
}
