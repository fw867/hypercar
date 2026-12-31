package io.github.hypercar.net

import org.junit.Assert.*
import org.junit.Test

class RawKeyHandoffTest {
    private val previous = Any()
    private val next = Any()
    private val handoff = RawKeyHandoff<Any, Long>()

    @Test fun liveReplacementRechecksTheListenerEvenBeforeSubmissionButDeduplicatesOnlySubmissions() {
        for (phase in listOf("permission", "scan", "submitted")) {
            val pending = RawKeyHandoff<Any, Long>()
            if (phase != "permission") pending.stage(previous, 71L, next)
            if (phase == "submitted") pending.noteSubmitted(next)
            var remembered = 0
            var checked = 0
            pending.rejectReplacement(previous, 71L, current = { true }, live = { it == 71L },
                retire = { fail("live request") }, remember = { remembered++ }, recheckCtrl = { checked++ })
            assertTrue(phase, pending.preservedRequest)
            assertEquals(phase, if (phase == "submitted") 1 else 0, remembered)
            assertEquals(phase, 1, checked)
        }
    }

    @Test fun lostNonProvisionalLeaseCannotSuppressAnotherJoin() {
        handoff.stage(previous, 71L, next)
        handoff.noteSubmitted(next)
        assertTrue(handoff.previousIntact(previous, 71L))
        var retired = 0
        handoff.rejectReplacement(previous, 71L, current = { true }, live = { false },
            retire = { retired++ }, remember = { fail("dead route remembered") }, recheckCtrl = { fail("dead route published") })
        assertEquals(1, retired)
        assertFalse(handoff.preservedRequest)
    }

    @Test fun staleCheckCannotRetireOrRepublishANewerOwner() {
        for (valid in listOf(false, true)) {
            var current = true
            handoff.stage(previous, 71L, next)
            handoff.noteSubmitted(next)
            handoff.rejectReplacement(previous, 71L, current = { current }, live = { current = false; valid },
                retire = { fail("retired successor") }, remember = { fail("suppressed successor") },
                recheckCtrl = { fail("renewed stale listener") })
            assertFalse(handoff.preservedRequest)
            handoff.discard { assertSame(next, it) }
        }
    }

    @Test fun lossDuringCtrlRecheckCannotBeRememberedAsAUsableRequest() {
        handoff.stage(previous, 71L, next)
        handoff.noteSubmitted(next)
        var lost = false
        var retired = 0
        handoff.rejectReplacement(previous, 71L, current = { true }, live = { !lost },
            retire = { retired++ }, remember = { fail("late loss suppressed retry") },
            recheckCtrl = { lost = true })
        assertEquals(1, retired)
        assertFalse(handoff.preservedRequest)
    }

    @Test fun sameNetworkFailureOrExpiredRequestDoesNotImplyPreservation() {
        // No replacement was rejected on the bindReuse path.
        assertFalse(handoff.preservedRequest)
        handoff.rejectReplacement(null, null, current = { true }, live = { error("expired binding") },
            retire = { fail("already released") }, remember = { fail("already released") },
            recheckCtrl = { fail("already released") })
        assertFalse(handoff.preservedRequest)
    }

    @Test fun redactedApUsesOnlyTheCandidateDeliveryEvenOnAReusedNetwork() {
        val oldAp = "12:34:56:78:90:aa"
        val newAp = "12:34:56:78:90:bb"
        val association = WifiRequestAssociation<Any, Long>()
        assertTrue(association.register(next))
        fun matches(network: Long, visible: String?, expected: String): Boolean {
            val owner = handoff.apOwner(previous, network) { request, n -> request === next && association.owns(n) }
            val exact = when (owner) { previous -> oldAp; next -> newAp; else -> null }
            return CarWifiApMemory.matchesAdvertised(expected, visible, exact)
        }
        assertTrue(matches(71L, null, oldAp))
        handoff.stage(previous, 71L, next)
        assertFalse(matches(71L, null, oldAp))
        assertTrue(association.available(next, 71L))
        assertTrue(matches(71L, "02:00:00:00:00:00", newAp))
        assertFalse(matches(71L, oldAp, newAp))
        assertFalse(matches(72L, null, newAp))
        association.lost(next, 71L)
        assertFalse(matches(71L, null, newAp))
        assertTrue(association.available(next, 72L))
        assertTrue(matches(72L, null, newAp))
    }

    @Test fun onlyTheLostProvisionalOwnerCanLeaveAnEmptySlotForTheCandidate() {
        handoff.stage(previous, 71L, next)
        assertFalse(handoff.lostProvisional(Any(), 71L))
        assertFalse(handoff.lostProvisional(previous, 73L))
        assertFalse(handoff.current(null, null))
        assertTrue(handoff.lostProvisional(previous, 71L))
        assertFalse(handoff.lostProvisional(previous, 71L))
        assertFalse(handoff.previousIntact(null, null))
        assertTrue(handoff.current(null, 71L))
        assertTrue(handoff.current(null, null))
        assertFalse(handoff.current(Any(), 71L))
        assertFalse(handoff.current(null, 73L))
        assertNull(handoff.commit(next))
        assertFalse(handoff.current(null, null))
        handoff.discard { fail("late cleanup withdrew the committed request") }
    }

    @Test fun rollbackVerifiesTheActualRouteBeforeRetryingOrReleasing() {
        for (first in listOf("refused", "threw", "changed_despite_error", "false_success")) {
            var process: Long? = 71L
            var restores = 0
            val binding = RawKeyBinding<Long>({ process }, { requested ->
                assertEquals(71L, requested)
                if (++restores == 1) when (first) {
                    "threw" -> throw IllegalStateException()
                    "changed_despite_error" -> { process = requested; false }
                    "false_success" -> true
                    else -> false
                } else { process = requested; true }
            }, { assertEquals("restored", it) })
            assertEquals(CarWifiFailure.UNVERIFIED_NETWORK, binding.bind(72L, { process = 72L; null },
                { true }, { fail("the old route was recovered") }) { false })
            assertEquals(if (first == "changed_despite_error") 1 else 2, restores)
            assertEquals(71L, process)
        }
    }

    @Test fun persistentRollbackFailureRetiresTheClaimAndOnlyDetachesTheCandidate() {
        for (acceptDetach in listOf(true, false)) {
            var process: Long? = 71L
            var invalidations = 0
            val calls = mutableListOf<Long?>()
            val binding = RawKeyBinding<Long>({ process }, {
                calls.add(it)
                if (it == null && acceptDetach) { process = null; true } else false
            }, { assertEquals(if (acceptDetach) "candidate_detached" else "rollback_failed", it) })
            binding.bind(72L, { process = 72L; null }, { true }, { invalidations++ }) { false }
            assertEquals(listOf(71L, 71L, null), calls)
            assertEquals(1, invalidations)
            assertEquals(if (acceptDetach) null else 72L, process)
        }
    }

    @Test fun rollbackRetryCannotUnbindANewSessionEvenIfItsHandleMatches() {
        for (successor in listOf(72L, 73L)) {
            var current = true
            var process: Long? = 71L
            var restores = 0
            val binding = RawKeyBinding<Long>({ process }, {
                restores++
                current = false
                process = successor
                false
            }, { assertEquals("owner_changed", it) })
            binding.bind(72L, { process = 72L; null }, { current }, { fail("retired new owner") }) { false }
            assertEquals(1, restores)
            assertEquals(successor, process)
        }
    }

    @Test fun rejectedBindLeavesTheExistingOwnerAndBindingAlone() {
        handoff.stage(previous, 71L, next)
        val binding = RawKeyBinding<Long>({ 71L }, { error("nothing to roll back") }, { fail(it) })
        assertEquals(CarWifiFailure.BIND_REFUSED, binding.bind(72L, { CarWifiFailure.BIND_REFUSED }, { true }) {
            error("cannot commit a refusal")
        })
        assertTrue(handoff.current(previous, 71L))
        handoff.discard { assertSame(next, it) }
    }

    @Test fun exceptionAfterRouteChangeRestoresOnlyTheOriginalOwnersBinding() {
        for (reconnected in listOf(false, true)) {
            var current = true
            var process: Long? = 71L
            val binding = RawKeyBinding<Long>({ process }, { process = it; true }, {})
            val failure = binding.bind(72L, {
                process = 72L
                current = !reconnected
                CarWifiFailure.BIND_EXCEPTION
            }, { current }) { error("exception must not publish") }
            assertEquals(if (reconnected) CarWifiFailure.UNVERIFIED_NETWORK else CarWifiFailure.BIND_EXCEPTION, failure)
            assertEquals(if (reconnected) 72L else 71L, process)
        }
    }

    @Test fun failureAfterAnotherRouteTakesOverCannotEnterBindRecovery() {
        for (cause in listOf(CarWifiFailure.BIND_EXCEPTION, CarWifiFailure.BIND_REFUSED)) {
            var process: Long? = 71L
            var withdrawn = 0
            val binding = RawKeyBinding<Long>({ process }, { error("cannot touch the successor") },
                { assertEquals("binding_changed", it) })
            val failure = binding.bind(72L, { process = 73L; cause }, { true }, { withdrawn++ }) {
                error("failed bind cannot publish")
            }
            assertEquals(CarWifiFailure.UNVERIFIED_NETWORK, failure)
            assertEquals(1, withdrawn)
            assertEquals(73L, process)
        }
    }

    @Test fun refusalThatActuallySwitchedRoutesMustRestoreTheOriginalBinding() {
        var process: Long? = 71L
        val binding = RawKeyBinding<Long>({ process }, { process = it; true }, { assertEquals("restored", it) })
        val failure = binding.bind(72L, { process = 72L; CarWifiFailure.BIND_REFUSED }, { true }) {
            error("refused bind cannot publish")
        }
        assertEquals(CarWifiFailure.BIND_REFUSED, failure)
        assertEquals(71L, process)
    }

    @Test fun firstReadbackOfAnotherRouteBlocksRollbackEvenIfTargetIsImmediatelyReused() {
        var reads = 0
        val binding = RawKeyBinding<Long>({ when (++reads) { 1 -> 71L; 2 -> 73L; else -> 72L } },
            { error("cannot unbind a reused handle") }, { assertEquals("binding_changed", it) })
        val result = binding.bind(72L, { null }, { true }) { error("cannot publish") }
        assertEquals(CarWifiFailure.UNVERIFIED_NETWORK, result)
        assertEquals(2, reads)
    }

    @Test fun staleSuccessfulBindRestoresOnlyItsOwnChange() {
        for (target in listOf(71L, 72L)) {
            var process: Long? = 71L
            var restores = 0
            handoff.stage(previous, 71L, next)
            val binding = RawKeyBinding<Long>({ process }, { process = it; restores++; true }, {})
            val failure = binding.bind(target, { process = target; null }, { handoff.current(previous, 71L) }) { false }
            assertEquals(CarWifiFailure.UNVERIFIED_NETWORK, failure)
            assertEquals(71L, process)
            assertEquals(if (target == 71L) 0 else 1, restores)
            assertTrue(handoff.current(previous, process))
            handoff.discard { assertSame(next, it) }
        }
    }

    @Test fun newerBindingWinsEvenWhenRevalidationFails() {
        var process: Long? = null
        val binding = RawKeyBinding<Long>({ process }, { error("new owner must survive") }, {})
        assertEquals(CarWifiFailure.UNVERIFIED_NETWORK, binding.bind(72L, { process = 72L; null }, { true }) {
            process = 73L
            false
        })
        assertEquals(73L, process)
    }

    @Test fun reconnectAdoptingSameHandleDuringLastReadMustNotBeUnbound() {
        var owner = previous
        var reads = 0
        var reason = ""
        val binding = RawKeyBinding<Long>({
            if (++reads == 3) owner = next
            if (reads == 1) null else 72L
        }, { error("new owner must survive") }, { reason = it })
        assertEquals(CarWifiFailure.UNVERIFIED_NETWORK, binding.bind(72L, { null }, { owner === previous }) { false })
        assertEquals("owner_changed", reason)
    }

    @Test fun retiredAttemptCanNeitherStartNorPublishABinding() {
        for (initiallyCurrent in listOf(false, true)) {
            var current = initiallyCurrent
            var applied = false
            val binding = RawKeyBinding<Long>({ if (applied) 72L else 71L }, { error("stale restore") }, {})
            val failure = binding.bind(72L, { applied = true; current = false; null }, { current }) {
                error("stale publish")
            }
            assertEquals(CarWifiFailure.UNVERIFIED_NETWORK, failure)
            assertEquals(initiallyCurrent, applied)
        }
    }

    @Test fun failedOrCancelledJoinOnlyWithdrawsItsOwnCandidate() {
        val released = mutableListOf<Any>()
        handoff.stage(previous, 71L, next)
        handoff.noteSubmitted(previous)
        assertFalse(handoff.submitted)
        handoff.noteSubmitted(next)
        assertTrue(handoff.submitted)
        assertTrue(handoff.current(previous, 71L))
        assertFalse(handoff.current(previous, 72L))
        assertFalse(handoff.current(Any(), 71L))
        handoff.discard { released.add(it) }
        handoff.discard { released.add(it) }
        assertEquals(listOf(next), released)
        assertFalse(handoff.submitted)
        assertFalse(handoff.current(previous, 71L))
    }

    @Test fun afterBindingOnlyPreviousOwnerCanBeRetired() {
        handoff.stage(previous, 71L, next)
        assertSame(previous, handoff.commit(next))
        handoff.discard { fail("new network must survive cleanup") }
        assertNull(handoff.candidate)
    }
}
