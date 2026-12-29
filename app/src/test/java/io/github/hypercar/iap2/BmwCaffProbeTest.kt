package io.github.hypercar.iap2

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class BmwCaffProbeTest {
    @Test fun id6RetargetResetsTheSingleShotEvenWhenReturningToTheSameCar() {
        val rounds = Id6CaffProbeRounds(281)
        val first = checkNotNull(rounds.select(12))
        first.poll("A", 0, false)
        assertTrue(first.due("A", 3_000))
        assertSame(first, rounds.select(12))

        val next = checkNotNull(rounds.select(13))
        assertTrue(first.cancelled)
        assertFalse(next.due("B", 3_100))
        assertFalse(next.due("B", 6_099))
        assertTrue(next.due("B", 6_100))

        val returned = checkNotNull(rounds.select(14))
        assertTrue(next.cancelled)
        assertNull(rounds.select(13))
        assertFalse(returned.due("A", 6_200))
        assertTrue(returned.due("A", 9_200))
        assertTrue(rounds.close())
        assertTrue(returned.cancelled)
        assertNull(rounds.select(15))
    }

    private fun BmwCaffProbe.due(peer: String?, now: Long) = poll(peer, now, false) == BmwCaffProbe.Decision.DIAL
    private val wait = BmwCaffProbe.Decision.WAIT
    private val extended = BmwCaffProbe.Decision.ENTER_CTRL_GRACE
    private val dial = BmwCaffProbe.Decision.DIAL

    private fun readyProbe(firstPair: Boolean = false, reconnect: Boolean = false) =
        BmwCaffProbe(314, id85FirstPair = firstPair, id85Reconnect = reconnect).apply {
            assertEquals(wait, poll("BMW", 0, false))
            assertEquals(wait, poll("BMW", 2_999, false))
            assertEquals(dial, poll("BMW", 3_000, false))
        }

    @Test fun onlyUnpairedId85WithoutReceiverCredentialsCanConfirmQuickAbsence() {
        for (profile in listOf("bmw_id85", "bmw_id9", "bmw_id6", "generic"))
            for (compatibility in listOf(false, true))
                for (paired in listOf(false, true))
                    for (credential in listOf(false, true))
                        assertEquals(profile == "bmw_id85" && !compatibility && !paired && !credential,
                            BmwCaffProbe.isId85FirstPair(profile, compatibility, paired, credential))
    }

    @Test fun firstPairRechecksCacheAfterQuickAbsenceWithAnIndependentWait() {
        val probe = readyProbe(true)
        val original = probe.sdpDone
        var now = 0L
        var reads = 0
        val service = probe.resolveService(false, false, { true }, { ++reads == 2 },
            nowMs = { now }, onQuickAbsent = { assertEquals(21L, it) },
            waitForConfirmation = { latch, delay ->
                assertEquals(1_000L, delay)
                assertNotSame(original, latch)
                original.countDown()
                assertEquals(1L, latch.count)
                true
            }) {
            assertEquals(1, reads)
            now += 21
            "absent"
        }
        assertEquals(BmwCaffProbe.Service("present", "confirmation-cache"), service)
        assertEquals(2, reads)
        assertTrue(probe.recordSdp(true))
        assertTrue(probe.attach {})
        assertFalse(probe.attach {})
    }

    @Test fun confirmAtMostOnceAndOnlyDialOnCaff() {
        for (elapsed in listOf(22L, 100L, 101L)) for (second in listOf("present", "absent", "unknown", "timeout")) {
            val probe = readyProbe(true)
            var now = 0L
            var fetches = 0
            val service = probe.resolveService(false, false, { true }, { false },
                nowMs = { now }, waitForConfirmation = { _, _ -> true }) { budget ->
                assertEquals(2_500L, budget)
                now += elapsed
                if (++fetches == 1) "absent" else second
            }
            assertEquals(if (elapsed <= 100) 2 else 1, fetches)
            val canDial = elapsed <= 100 && second == "present"
            assertEquals(canDial, probe.recordSdp(service.result == "present"))
            assertEquals(canDial, probe.attach {})
            assertFalse(probe.attach {})
            assertEquals(wait, probe.poll("BMW", 60_000, false))
        }
    }

    @Test fun pairedId85AndOtherFirstResultsNeverDelayOrRepeat() {
        for (firstPair in listOf(true, false)) for (result in listOf("absent", "timeout", "present", "unknown", "not-started")) {
            if (firstPair && result == "absent") continue
            val service = readyProbe(firstPair).resolveService(false, false, { true }, { false },
                nowMs = { 0L }, onQuickAbsent = { error("unexpected confirmation") }) { result }
            assertEquals(BmwCaffProbe.Service(result, "uuid-fetch"), service)
        }
    }

    @Test fun inboundOrInvitationCancelsDelayAndSupersedesBothLateCacheAndLateSdp() {
        for (event in listOf("inbound", "invite", "offline", "cache", "fetch")) {
            val probe = readyProbe(true)
            var current = true
            var reads = 0
            var fetches = 0
            val service = probe.resolveService(false, false, { current }, {
                if (++reads == 2 && event == "cache") probe.cancel()
                !current || probe.cancelled
            }, nowMs = { 0L }, confirmOnline = { event != "offline" },
                waitForConfirmation = { latch, _ ->
                    if (event == "invite") current = false
                    if (event == "inbound") probe.cancel()
                    !latch.await(0, TimeUnit.MILLISECONDS)
                }) {
                if (++fetches == 1) "absent" else {
                    probe.cancel()
                    "present"
                }
            }
            assertEquals("cancelled", service.result)
            assertEquals(if (event in listOf("cache", "fetch")) 2 else 1, reads)
            assertEquals(if (event == "fetch") 2 else 1, fetches)
            assertFalse(probe.recordSdp(service.result == "present"))
            assertFalse(probe.attach {})
        }
    }

    @Test fun matchingDeviceBroadcastCannotAloneAuthorizeDialOrEndSecondQuery() {
        val caff = listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID)
        val probe = readyProbe(true)
        val first = checkNotNull(probe.newUuidQuery())
        assertTrue(first.arm())
        first.report(emptyList())
        val second = checkNotNull(probe.newUuidQuery())
        second.report(caff) // before fetch
        assertTrue(second.arm())
        first.report(caff) // delivered to retired receiver
        assertEquals("cancelled", first.await(1_000, { true }) { error("retired cache read") })
        second.report(caff) // old broadcast delivered to new receiver, cache still negative
        var reads = 0
        val result = second.await(2_500, { true }) {
            when (++reads) {
                1 -> { second.report(emptyList()); false }
                2 -> { second.report(caff); false }
                else -> true
            }
        }
        assertEquals("present", result)
        assertEquals(3, second.notifications)
        assertNull(probe.newUuidQuery())
        assertTrue(probe.recordSdp(true))
        assertTrue(probe.attach {})
        assertFalse(probe.promote())
        var dials = 0
        assertTrue(probe.connectId85({ true }) { dials++ })
        assertFalse(probe.connectId85({ true }) { dials++ })
        assertEquals(1, dials)
        assertTrue(probe.promote())
    }

    @Test fun singlePresentBeforeCacheWriteWakesAgainWithoutAnotherBroadcastOrFetch() {
        val probe = readyProbe(true)
        var fetches = 0
        var reads = 0
        val lookup = FutureTask {
            probe.resolveService(false, false, { true }, { false },
                nowMs = { 0L }, waitForConfirmation = { _, _ -> true }) {
                val query = checkNotNull(probe.newUuidQuery())
                if (++fetches == 1) "absent" else {
                    assertTrue(query.arm())
                    query.report(listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID))
                    val result = query.await(10_000, { true }) { ++reads == 3 }
                    assertEquals(1, query.notifications)
                    assertEquals(2, query.cacheRechecks)
                    result
                }
            }
        }
        Thread(lookup).apply { isDaemon = true; start() }
        val service = try { lookup.get(2, TimeUnit.SECONDS) } finally { lookup.cancel(true) }
        assertEquals(BmwCaffProbe.Service("present", "confirmation-fetch"), service)
        assertEquals(2, fetches)
        assertTrue(probe.recordSdp(service.result == "present"))
        assertTrue(probe.attach {})
        var dials = 0
        assertTrue(probe.connectId85({ true }) { dials++ })
        assertTrue(probe.promote())
        assertFalse(probe.connectId85({ true }) { dials++ })
        assertEquals(1, dials)
    }

    @Test fun coalescedNegativeDoesNotHidePresentAndCancellationWinsOnCacheRecheck() {
        for (inbound in listOf(true, false)) {
            val probe = readyProbe(true)
            checkNotNull(probe.newUuidQuery())
            val query = checkNotNull(probe.newUuidQuery())
            assertTrue(query.arm())
            query.report(listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID))
            query.report(emptyList())
            var current = true
            var reads = 0
            val result = query.await(2_500, { current }) {
                if (++reads == 1) false else {
                    if (inbound) probe.cancel() else current = false
                    true
                }
            }
            assertEquals(1, query.cacheRechecks)
            assertEquals("cancelled", result)
            assertFalse(probe.recordSdp(result == "present"))
            assertFalse(probe.attach {})
        }
    }

    @Test fun unverifiedCaffAndLateNegativeCannotExtendDeadlineOrStartDial() {
        for (report in listOf(emptyList(), listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID))) {
            var now = 0L
            val query = Id85UuidQuery(2) { now }
            query.report(report)
            assertTrue(query.arm())
            query.report(report)
            var reads = 0
            val result = query.await(2_500, { true }) {
                if (++reads == 1) {
                    now = 2_500L
                    query.report(report)
                }
                false
            }
            assertEquals(2, reads)
            assertEquals(1, query.notifications)
            assertEquals(if (report.isEmpty()) "absent" else "unconfirmed", result)
        }
    }

    @Test fun callbackTimeDrivesQuickConfirmationEvenWhenWorkerRunsLate() {
        var now = 0L
        val query = Id85UuidQuery(1) { now }
        query.report(listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID))
        assertTrue(query.arm())
        now = 22
        query.report(emptyList())
        now = 130
        assertEquals("absent", query.await(2_500, { true }) { false })
        assertEquals(22L, query.responseMs)
    }

    @Test fun cancelledQueryCannotWakeNextAttemptForSameCar() {
        val old = readyProbe(true)
        val first = checkNotNull(old.newUuidQuery())
        assertTrue(first.arm())
        val waiting = CountDownLatch(1)
        val result = FutureTask { first.await(10_000, { waiting.countDown(); true }) { error("cancelled") } }
        Thread(result).apply { isDaemon = true; start() }
        assertTrue(waiting.await(2, TimeUnit.SECONDS))
        old.cancel()
        assertEquals("cancelled", result.get(2, TimeUnit.SECONDS))
        val next = readyProbe(true)
        val current = checkNotNull(next.newUuidQuery())
        current.report(listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID))
        assertTrue(current.arm())
        first.report(listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID))
        assertEquals("timeout", current.await(20, { true }) { false })
        assertEquals(0, current.notifications)
        assertFalse(old.recordSdp(true))
    }

    @Test fun inboundOrInviteDuringSecondCacheVerificationDiscardsPresentAndNeverAttaches() {
        for (inbound in listOf(true, false)) {
            val probe = readyProbe(true)
            var current = true
            val result = probe.resolveService(false, false, { current }, { false },
                nowMs = { 0L }, waitForConfirmation = { _, _ -> true }) { timeout ->
                val query = checkNotNull(probe.newUuidQuery())
                if (query.round == 1) "absent" else {
                    assertTrue(query.arm())
                    query.report(listOf(Iap2Bluetooth.ACCESSORY_IAP2_UUID))
                    query.await(timeout, { current }) {
                        if (inbound) probe.cancel() else current = false
                        true
                    }
                }
            }
            assertEquals(BmwCaffProbe.Service("cancelled", "confirmation-fetch"), result)
            assertFalse(probe.recordSdp(result.result == "present"))
            assertFalse(probe.attach {})
            assertEquals(wait, probe.poll("BMW", 30_000, false))
        }
    }

    @Test fun inboundDuringFinalCheckOrPendingCtrlAckPreventsDialAndPromotion() {
        for (reconnect in listOf(true, false)) for (inbound in listOf(true, false)) {
            val probe = readyProbe(firstPair = !reconnect, reconnect = reconnect)
            if (reconnect) {
                var reads = 0
                val service = probe.resolveService(false, false, { true }, { ++reads == 2 },
                    id85KnownWifi = true) { "timeout" }
                assertEquals("uuid-cache-after-timeout", service.source)
            }
            assertTrue(probe.recordSdp(true))
            var closed = 0
            assertTrue(probe.attach { closed++ })
            val checking = CountDownLatch(1)
            val release = CountDownLatch(1)
            val result = FutureTask {
                probe.connectId85({
                    checking.countDown()
                    check(release.await(2, TimeUnit.SECONDS))
                    inbound // ctrl ACK pending makes the final eligibility check fail
                }) { fail("outbound connect after inbound or ctrl") }
            }
            Thread(result).apply { isDaemon = true; start() }
            assertTrue(checking.await(2, TimeUnit.SECONDS))
            assertFalse(probe.promote())
            assertFalse(probe.connectId85({ true }) { fail("duplicate dial") })
            if (inbound) probe.cancel()
            release.countDown()
            assertFalse(result.get(2, TimeUnit.SECONDS))
            assertFalse(probe.promote())
            probe.cancel()
            assertEquals(1, closed)
        }
    }

    @Test fun inboundDuringConnectRejectsLateSocketSuccessWithoutBlockingCancel() {
        val probe = readyProbe(true)
        assertTrue(probe.recordSdp(true))
        val closed = CountDownLatch(1)
        assertTrue(probe.attach { closed.countDown() })
        val dialing = CountDownLatch(1)
        val result = FutureTask {
            probe.connectId85({ true }) {
                dialing.countDown()
                check(closed.await(2, TimeUnit.SECONDS))
            }
        }
        Thread(result).apply { isDaemon = true; start() }
        assertTrue(dialing.await(2, TimeUnit.SECONDS))
        assertFalse(probe.promote())
        probe.cancel()
        assertFalse(result.get(2, TimeUnit.SECONDS))
        assertFalse(probe.promote())
    }

    @Test fun serviceDiagnosticsCountUnknownUuidsWithoutLoggingThem() {
        val services = listOf(java.util.UUID.fromString("0000111e-0000-1000-8000-00805f9b34fb"),
            java.util.UUID.fromString("0000110b-0000-1000-8000-00805f9b34fb"),
            Iap2Bluetooth.ACCESSORY_IAP2_UUID, java.util.UUID.randomUUID())
        assertEquals("uuid_count=4 services=[hfp, a2dp, caff]", bmwUuidSummary(services))
        assertEquals("uuid_count=unknown services=unknown", bmwUuidSummary(null))
    }

    @Test fun id6CachedCaffSkipsFetchButKeepsInboundGraceAndOneSocket() {
        val probe = readyProbe()
        val service = probe.resolveService(true, false, { true }, { true }) { error("unexpected fetch") }
        assertEquals(BmwCaffProbe.Service("present", "uuid-cache"), service)
        assertTrue(probe.recordSdp(service.result == "present"))
        assertTrue(probe.attach { })
        assertFalse(probe.attach { })
        assertEquals(wait, probe.poll(null, 4_000, false))
        assertEquals(wait, probe.poll("BMW", 15_000, false))
    }

    @Test fun id6AllowsDelayedBroadcastAndOnlyRechecksCacheOnTimeout() {
        for (result in listOf("present", "absent", "unknown", "not-started", "cancelled", "timeout")) {
            val probe = readyProbe()
            var reads = 0
            var fetches = 0
            val service = probe.resolveService(true, false, { true }, { ++reads == 2 }) { budget ->
                assertEquals(7_000L, budget)
                fetches++
                result
            }
            assertEquals(1, fetches)
            assertEquals(if (result == "timeout") 2 else 1, reads)
            assertEquals(if (result == "timeout") "uuid-cache-after-timeout" else "uuid-fetch", service.source)
            assertEquals(if (result == "timeout") "present" else result, service.result)
        }
    }

    @Test fun id6TimeoutWithoutCaffDoesNotDialOrRetry() {
        val probe = readyProbe()
        var reads = 0
        val service = probe.resolveService(true, false, { true }, { reads++; false }) { "timeout" }
        assertEquals(2, reads)
        assertEquals("timeout", service.result)
        assertFalse(probe.recordSdp(service.result == "present"))
        assertFalse(probe.attach { })
        assertEquals(wait, probe.poll("BMW", 30_000, false))
    }

    @Test fun inboundOrInviteWakesSdpAndWinsOverLateResults() {
        for (late in listOf("present", "timeout")) {
            val probe = readyProbe()
            var reads = 0
            val service = probe.resolveService(true, false, { true }, { reads++; false }) {
                probe.cancel()
                assertTrue(probe.sdpDone.await(0, TimeUnit.MILLISECONDS))
                late
            }
            assertEquals(1, reads)
            assertEquals("cancelled", service.result)
            assertFalse(probe.recordSdp(true))
            assertFalse(probe.attach { })
        }
    }

    @Test fun id6RechecksEligibilityAfterEitherCacheHit() {
        for (hit in 1..2) {
            var current = true
            var reads = 0
            val probe = readyProbe()
            val service = probe.resolveService(true, false, { current }, {
                current = ++reads != hit
                !current
            }) { "timeout" }
            assertEquals("cancelled", service.result)
            assertFalse(probe.recordSdp(service.result == "present"))
        }
    }

    @Test fun id85AndCompatibilityRetainTheirOwnCacheAndTimeoutRules() {
        val cached = readyProbe(reconnect = true).resolveService(false, false, { true }, { true }) { error("cache hit") }
        assertEquals("uuid-cache", cached.source)
        for (compatibility in listOf(false, true)) {
            var reads = 0
            val probe = readyProbe(reconnect = !compatibility)
            val service = probe.resolveService(false, compatibility, { true }, { reads++; false }) {
                assertEquals(2_500L, it)
                "timeout"
            }
            assertEquals(if (compatibility) 0 else 1, reads)
            assertEquals("timeout", service.result)
        }
    }

    @Test fun knownId85WifiCanUseLateCaffOnlyOnTimeoutWithoutASecondQueryOrDial() {
        for (result in listOf("timeout", "absent", "unknown", "not-started", "cancelled", "present")) {
            val probe = readyProbe(reconnect = true)
            var reads = 0
            var fetches = 0
            val service = probe.resolveService(false, false, { true }, { ++reads == 2 },
                id85KnownWifi = true) { budget ->
                assertEquals(2_500L, budget)
                fetches++
                result
            }
            assertEquals(1, fetches)
            assertEquals(if (result == "timeout") 2 else 1, reads)
            assertEquals(if (result == "timeout") "uuid-cache-after-timeout" else "uuid-fetch", service.source)
            val allowed = result == "timeout" || result == "present"
            assertEquals(allowed, probe.recordSdp(service.result == "present"))
            assertEquals(allowed, probe.attach {})
            assertFalse(probe.attach {})
            assertFalse(probe.promote())
            var dials = 0
            assertEquals(allowed, probe.connectId85({ true }) { dials++ })
            assertFalse(probe.connectId85({ true }) { dials++ })
            assertEquals(if (allowed) 1 else 0, dials)
            assertEquals(allowed, probe.promote())
            assertEquals(wait, probe.poll("BMW", 60_000, true))
        }
    }

    @Test fun knownId85TimeoutRequiresPositiveCacheAndCurrentTargetAfterReadingIt() {
        for (event in listOf("missing", "inbound", "invite", "network", "target")) {
            val probe = readyProbe(reconnect = true)
            var reads = 0
            var current = true
            val service = probe.resolveService(false, false, { current }, {
                if (++reads == 2) {
                    if (event == "inbound") probe.cancel()
                    if (event in listOf("invite", "network", "target")) current = false
                }
                reads == 2 && event != "missing"
            }, id85KnownWifi = true) { "timeout" }
            assertEquals(2, reads)
            assertEquals(if (event == "missing") "timeout" else "cancelled", service.result)
            assertFalse(probe.recordSdp(service.result == "present"))
            assertFalse(probe.attach {})
        }
    }

    @Test fun pairedId85RetiresOnlyTheDialSocketIfCtrlOrInboundWinsDuringConnect() {
        for (event in listOf("inbound", "ack", "revalidated")) {
            val probe = readyProbe(reconnect = true)
            val proof = io.github.hypercar.net.CtrlNetworkProof<String>()
            proof.select("car")
            assertTrue(proof.confirm("car", proof.revision(), "peer"))
            val revision = proof.revision()
            val inbox = io.github.hypercar.net.CtrlInvitationInbox<String, String, String> { _, _ -> }
            val epoch = checkNotNull(inbox.select("car"))
            var closed = 0
            var dials = 0
            assertTrue(probe.recordSdp(true))
            assertTrue(probe.attach { closed++ })
            assertFalse(probe.connectId85({
                proof.ticket("car") != null && proof.revision() == revision && !inbox.awaitingAcknowledgement
            }) {
                dials++
                assertFalse(probe.promote())
                when (event) {
                    "inbound" -> probe.cancel()
                    "ack" -> assertTrue(inbox.beginAcknowledgement(checkNotNull(inbox.accept(epoch))))
                    "revalidated" -> {
                        proof.revoke("car")
                        assertTrue(proof.confirm("car", proof.revision(), "peer"))
                    }
                }
            })
            assertFalse(probe.promote())
            assertFalse(probe.connectId85({ true }) { dials++ })
            probe.cancel()
            assertEquals(1, dials)
            assertEquals(1, closed)
        }
    }

    @Test fun id85ConnectedDialYieldsOnlyItsOwnSocketAtAdmission() {
        for (paired in listOf(false, true)) for (inbound in listOf(false, true)) {
            val probe = readyProbe(firstPair = !paired, reconnect = paired)
            val owners = RfcommConnections<java.io.Closeable>()
            var oldCloses = 0
            val outgoing = owners.register(java.io.Closeable { oldCloses++ })
            assertTrue(probe.recordSdp(true))
            assertTrue(probe.attach(outgoing::cancelSocket))
            assertTrue(probe.connectId85({ true }) {})
            val incoming = owners.register(java.io.Closeable { fail("closed the replacement") })
            val inbox = io.github.hypercar.net.CtrlInvitationInbox<String, String, String> { _, _ -> }
            val epoch = checkNotNull(inbox.select("car"))
            val arrival = if (inbound) RfcommStamp(probe.attempt, 10) else null
            if (!inbound) assertTrue(inbox.beginAcknowledgement(checkNotNull(inbox.accept(epoch))))
            assertFalse(probe.promote { arrival == null && !inbox.awaitingAcknowledgement })
            owners.admit(incoming)
            probe.cancel()
            assertFalse(probe.expireDial())
            owners.forget(outgoing)
            assertEquals(1, oldCloses)
            assertSame(incoming, owners.session.get())
            assertFalse(incoming.localStopRequested)
            assertFalse(probe.promote())
        }
    }

    @Test fun queuedId85ConnectTimeoutCannotRetireTheConnectedSocket() {
        val probe = readyProbe(reconnect = true)
        val inbound = Id85InboundGuard().apply { dialing(probe) }
        assertTrue(probe.recordSdp(true))
        assertTrue(probe.attach { fail("closed the connected dial") })
        var returned = false
        assertTrue(probe.connectId85({
            if (returned) assertFalse(probe.expireDial())
            true
        }) { returned = true })
        assertFalse(probe.expireDial())
        val older = RfcommStamp(probe.attempt - 1, 10)
        assertTrue(inbound.stale(older))
        assertFalse(inbound.stale(RfcommStamp(0, 10)))
        assertFalse(inbound.stale(RfcommStamp(probe.attempt, 10)))
        assertTrue(probe.promote { true })
        assertTrue(inbound.stale(older))
        assertFalse(probe.expireDial())
        probe.cancel()
    }

    @Test fun id85DialTimeoutAndInboundAtTheSameInstantOnlyCloseTheOutgoingSocket() {
        for (paired in listOf(false, true)) for (timeoutFirst in listOf(false, true)) {
            val probe = readyProbe(firstPair = !paired, reconnect = paired)
            val inbound = Id85InboundGuard().apply { dialing(probe) }
            val owners = RfcommConnections<java.io.Closeable>()
            var outgoingCloses = 0
            var incomingCloses = 0
            val outgoing = owners.register(java.io.Closeable { outgoingCloses++ })
            val incoming = owners.register(java.io.Closeable { incomingCloses++ })
            val cleanup = mutableListOf<() -> Unit>()
            assertTrue(probe.recordSdp(true))
            assertTrue(probe.attach {
                assertEquals(timeoutFirst, probe.dialTimedOut)
                outgoing.markLocalStop()
                cleanup.add(outgoing::cancelSocket)
            })
            val late = RfcommStamp(probe.attempt - 1, 8_000)
            assertFalse(probe.connectId85({ true }) {
                // Both accepts were stamped before the handler could take the
                // admission lock. The older one must lose even after expiry.
                if (timeoutFirst) assertTrue(probe.expireDial())
                assertTrue(inbound.stale(late))
                assertFalse(inbound.stale(RfcommStamp(probe.attempt, 8_000)))
                probe.cancel()
                owners.admit(incoming)
                if (!timeoutFirst) assertFalse(probe.expireDial())
            })
            assertFalse(probe.promote())
            assertEquals(timeoutFirst, probe.dialTimedOut)
            assertTrue(outgoing.localStopRequested)
            assertEquals(0, outgoingCloses)
            assertTrue(inbound.stale(late))
            assertFalse(inbound.stale(RfcommStamp(0, 8_000)))
            assertFalse(inbound.stale(RfcommStamp(probe.attempt + 1, 8_000)))
            cleanup.single().invoke()
            owners.forget(outgoing)
            assertEquals(1, outgoingCloses)
            assertEquals(0, incomingCloses)
            assertFalse(incoming.localStopRequested)
            assertSame(incoming, owners.current.get())
            assertSame(incoming, owners.session.get())
        }
    }

    @Test fun id85TimedOutAcceptCannotReplaceAnInboundOnlyReconnect() {
        for (paired in listOf(false, true)) {
            val probe = readyProbe(firstPair = !paired, reconnect = paired)
            var published = probe.attempt
            val guard = Id85InboundGuard { published }
            guard.dialing(probe)
            val old = RfcommStamp(published, 8_000)
            assertTrue(probe.recordSdp(true))
            assertTrue(probe.attach {})
            assertFalse(probe.connectId85({ true }) { assertTrue(probe.expireDial()) })
            // Expiry alone does not retire the car's valid simultaneous accept.
            assertFalse(guard.stale(old))
            published++
            val fresh = RfcommStamp(published, old.uptime)
            // Same clock tick, no second DIAL, and no owner yet.
            assertTrue(guard.stale(old))
            assertFalse(guard.stale(fresh))
            guard.admitted(fresh, fresh.copy(uptime = 8_010), primary = true)
            published = 0L
            assertTrue(guard.stale(old))
            assertFalse(guard.stale(fresh))
            assertTrue(guard.stale(RfcommStamp(0, 7_999)))
            assertFalse(guard.stale(RfcommStamp(0, 8_001)))
        }
    }

    @Test fun id85StandbyMayWakeANewAttemptOrReplaceAnExtraMarker() {
        val probe = readyProbe(reconnect = true)
        val guard = Id85InboundGuard().apply { dialing(probe) }
        val standby = RfcommStamp(0, 8_000)
        val successor = RfcommStamp(probe.attempt + 1, 8_010)
        guard.admitted(standby.copy(uptime = 8_005), successor, primary = false)
        assertFalse(guard.stale(standby))
        guard.admitted(standby, successor, primary = true)
        assertTrue(guard.stale(RfcommStamp(probe.attempt, 8_000)))
        assertFalse(guard.stale(RfcommStamp(0, 8_011)))
    }

    @Test fun id85OlderNumberedAcceptCannotDisplaceANewerStandbyBeforePublication() {
        val probe = readyProbe(reconnect = true)
        val guard = Id85InboundGuard().apply { dialing(probe) }
        val old = RfcommStamp(probe.attempt, 7_999)
        val standby = RfcommStamp(0, 8_000)
        guard.admitted(standby, standby.copy(uptime = 8_001), primary = true)
        assertTrue(guard.stale(old))
        assertFalse(guard.stale(standby))
        assertFalse(guard.stale(RfcommStamp(probe.attempt + 1, 8_001)))
    }

    @Test fun compatibilityAndId6DoNotRetireEarlierInboundAttempts() {
        val compatibility = BmwCaffProbe(314, inboundGraceMs = 8_000L)
        assertFalse(compatibility.due("BMW", 0))
        assertTrue(compatibility.due("BMW", 8_000))
        val id6 = checkNotNull(Id6CaffProbeRounds(314).select(1))
        assertFalse(id6.due("BMW", 0))
        assertTrue(id6.due("BMW", 3_000))
        for (probe in listOf(compatibility, id6)) {
            val inbound = Id85InboundGuard { error("unexpected ID8.5 admission check") }
            inbound.dialing(probe)
            inbound.admitted(RfcommStamp(314, 100), RfcommStamp(314, 101), primary = true)
            assertFalse(inbound.stale(RfcommStamp(1, 10)))
        }
    }

    @Test fun id85DeadlineStillClosesABlockedDialOnce() {
        val probe = readyProbe(reconnect = true)
        var closes = 0
        assertTrue(probe.recordSdp(true))
        assertTrue(probe.attach { closes++ })
        assertFalse(probe.connectId85({ true }) { assertTrue(probe.expireDial()) })
        assertFalse(probe.expireDial())
        assertFalse(probe.promote())
        assertEquals(1, closes)
    }

    @Test fun knownWifiDoesNotChangeFirstPairOrCompatibilitySdp() {
        for (compatibility in listOf(false, true)) {
            var reads = 0
            val service = readyProbe(firstPair = !compatibility).resolveService(false, compatibility,
                { true }, { ++reads == 2 }, id85KnownWifi = true) { "timeout" }
            assertEquals(if (compatibility) 0 else 1, reads)
            assertEquals("timeout", service.result)
        }
    }

    @Test fun lateExplicitId6TargetGetsItsOwnInboundWindowAndOnlyOneDial() {
        val probe = BmwCaffProbe(281)
        val bonded = setOf("FIRST", "TARGET")
        assertNull(BmwCaffProbe.target("bmw_id6", null, "FIRST", bonded, bonded))
        val peer = BmwCaffProbe.target("bmw_id6", "TARGET", "FIRST", bonded, bonded)
        assertEquals("TARGET", peer)
        assertEquals(wait, probe.poll(peer, 30_000, false))
        assertEquals(wait, probe.poll(peer, 32_999, false))
        assertEquals(dial, probe.poll(peer, 33_000, false))
        assertEquals(wait, probe.poll(peer, 60_000, false))
    }

    @Test fun compatibilityWaitsEightSecondsAndStopsAfterMissingSdp() {
        val probe = BmwCaffProbe(17, inboundGraceMs = 8_000L)
        assertEquals(wait, probe.poll("CAR", 0, false))
        assertEquals(wait, probe.poll("CAR", 7_999, false))
        assertEquals(dial, probe.poll("CAR", 8_000, false))
        assertFalse(probe.recordSdp(false))
        assertTrue(probe.finished)
        assertEquals(wait, probe.poll("CAR", 20_000, false))
    }

    @Test fun capturedCloseStaysWithDialAfterPromotion() {
        val probe = BmwCaffProbe(1)
        assertEquals(wait, probe.poll("BMW", 0, false))
        assertEquals(dial, probe.poll("BMW", BmwCaffProbe.NORMAL_GRACE_MS, false))
        assertTrue(probe.recordSdp(true))
        var closed = false
        val owners = RfcommConnections<java.io.Closeable>()
        val dialSocket = owners.register(java.io.Closeable { closed = true })
        assertTrue(probe.attach(dialSocket::cancelSocket))
        val stopOld = owners.captureClose()
        assertTrue(probe.promote())
        owners.admit(dialSocket)
        probe.cancel()
        stopOld.noteLocalStop()
        assertTrue(dialSocket.localStopRequested)
        assertFalse(closed)
        stopOld.close()
        assertTrue(closed)
    }

    @Test fun promotedCaffFirstPairReleasesTheOldOwnerWithoutRetiringAnEstablishedPeer() {
        for (established in listOf(false, true)) {
            val probe = BmwCaffProbe(1)
            val owners = RfcommConnections<java.io.Closeable>()
            val old = owners.register(java.io.Closeable {})
            val selection = RfcommCarSelection(1, "A")
            var current = selection
            assertEquals(wait, probe.poll("A", 0, false))
            assertEquals(dial, probe.poll("A", BmwCaffProbe.NORMAL_GRACE_MS, false))
            assertTrue(probe.recordSdp(true))
            assertTrue(probe.attach(old::cancelSocket))
            old.bindFirstPairTarget { selection.isCurrent(current) }
            assertTrue(probe.promote())
            owners.admit(old)
            if (established) assertTrue(owners.completeFirstPair(old.registration))

            current = RfcommCarSelection(2, "B")
            probe.cancel()
            assertFalse(old.localStopRequested)
            if (established) {
                assertNull(owners.retireSupersededFirstPair())
                assertSame(old, owners.session.get())
            } else {
                assertSame(old, owners.retireSupersededFirstPair())
                assertNull(owners.session.get())
                val replacement = owners.register(java.io.Closeable {})
                owners.admit(replacement)
                owners.forget(old)
                assertSame(replacement, owners.session.get())
            }
        }
    }

    @Test fun repeatedShortWindowsCannotRestartPreparedCtrlGrace() {
        val p = BmwCaffProbe(1)
        assertEquals(extended, p.poll("BMW", 0, true))
        assertEquals(wait, p.poll("BMW", 10_000, true))
        assertEquals(wait, p.poll(null, 11_000, true))
        assertEquals(extended, p.poll("BMW", 18_000, true))
        assertEquals(wait, p.poll("BMW", 20_999, true))
        assertFalse(p.attempted)
        assertEquals(dial, p.poll("BMW", 21_000, true))
        assertEquals(wait, p.poll("BMW", 60_000, false))
    }

    @Test fun reconnectStillGetsInboundGraceWhenCtrlBudgetIsNearlySpent() {
        val p = BmwCaffProbe(1)
        p.poll("BMW", 0, true)
        assertEquals(wait, p.poll(null, 14_000, true))
        assertEquals(wait, p.poll(null, 100_000, true))
        assertEquals(extended, p.poll("BMW", 200_000, true))
        assertEquals(wait, p.poll("BMW", 202_999, true))
        assertEquals(dial, p.poll("BMW", 203_000, true))
    }

    @Test fun preparedCtrlWhileOfflineLetsFirstClassicWindowDialAfterInboundGrace() {
        val p = BmwCaffProbe(1)
        assertEquals(wait, p.poll(null, 0, true))
        assertEquals(wait, p.poll(null, 20_000, true))
        assertFalse(p.attempted)
        assertEquals(extended, p.poll("BMW", 30_000, true))
        assertEquals(wait, p.poll("BMW", 32_999, true))
        assertEquals(dial, p.poll("BMW", 33_000, true))
    }

    @Test fun lostCtrlWhileOfflineRestartsItsPreparedGrace() {
        val p = BmwCaffProbe(1)
        p.poll(null, 0, true)
        p.poll(null, 20_000, false)
        assertEquals(extended, p.poll("BMW", 21_000, true))
        assertEquals(wait, p.poll("BMW", 24_000, true))
        assertEquals(wait, p.poll("BMW", 35_999, true))
        assertEquals(dial, p.poll("BMW", 36_000, true))
    }

    @Test fun differentCarCannotInheritPreparedCtrlGrace() {
        val p = BmwCaffProbe(1)
        p.poll("BMW1", 0, true)
        p.poll(null, 1_000, true)
        assertEquals(extended, p.poll("BMW2", 18_000, true))
        assertEquals(wait, p.poll("BMW2", 21_000, true))
        assertEquals(wait, p.poll("BMW2", 32_999, true))
        assertEquals(dial, p.poll("BMW2", 33_000, true))
    }

    @Test fun lostCtrlRestoresOrdinaryGraceAndNetworkChurnCannotStarvePersistentPeer() {
        val p = BmwCaffProbe(1)
        p.poll("BMW", 0, true)
        assertEquals(wait, p.poll("BMW", 5_000, false))
        assertEquals(wait, p.poll("BMW", 7_999, false))
        assertEquals(dial, p.poll("BMW", 8_000, false))
        val q = BmwCaffProbe(2)
        q.poll("BMW", 0, false)
        assertEquals(extended, q.poll("BMW", 2_999, true))
        assertEquals(wait, q.poll("BMW", 14_999, false))
        assertEquals(dial, q.poll("BMW", 15_000, true))
    }

    @Test fun realInviteOrInboundCancelsEvenBeforeExtendedGraceExpires() {
        val p = BmwCaffProbe(1)
        assertEquals(extended, p.poll("BMW", 0, true))
        p.cancel()
        assertEquals(wait, p.poll("BMW", 20_000, false))
        assertFalse(p.attempted)
    }
    @Test fun onlyAnAlreadyBondedId85TargetCanBeSelected() {
        val bonded = setOf("CAR", "BMW2", "HEADSET")
        val cars = setOf("CAR", "BMW2", "OLD")
        assertEquals("CAR", BmwCaffProbe.target("bmw_id85", "CAR", null, bonded, cars))
        assertEquals("BMW2", BmwCaffProbe.target("bmw_id85", null, "BMW2", bonded, cars))
        assertNull(BmwCaffProbe.target("bmw_id85", null, "HEADSET", bonded, cars))
        assertNull(BmwCaffProbe.target("bmw_id85", "OLD", null, bonded, cars))
        assertNull(BmwCaffProbe.target("bmw_id9", "CAR", null, bonded, cars))
    }

    @Test fun id6OnlyUsesAnExplicitlySelectedBondedDevice() {
        val bonded = setOf("CAR", "OTHER")
        assertEquals("CAR", BmwCaffProbe.target("bmw_id6", "car", "OTHER", bonded, setOf("CAR")))
        assertNull(BmwCaffProbe.target("bmw_id6", null, "CAR", bonded, setOf("CAR")))
        assertNull(BmwCaffProbe.target("bmw_id6", "MISSING", "CAR", bonded, setOf("CAR")))
    }
    @Test fun requiresContinuousClassicProfileAndOnlyQueriesOncePerAttempt() {
        val probe = BmwCaffProbe(4)
        assertFalse(probe.due(null, 0))
        assertFalse(probe.due("BMW", 1))
        assertFalse(probe.due(null, 2_000))
        assertFalse(probe.due("BMW", 3_000))
        assertFalse(probe.due("BMW", 5_999))
        assertTrue(probe.due("BMW", 6_000))
        assertFalse(probe.due("BMW", 20_000))
    }

    @Test fun id6ConnectTimeoutCannotRevokeTheInitialDetectAfterPromotion() {
        for (timeoutFirst in listOf(false, true)) {
            val probe = BmwCaffProbe(1)
            assertFalse(probe.due("BMW", 0))
            assertTrue(probe.due("BMW", 3_000))
            assertTrue(probe.recordSdp(true))
            var closes = 0
            assertTrue(probe.attach { closes++ })
            if (timeoutFirst) assertTrue(probe.expireDial())
            assertEquals(!timeoutFirst, probe.promote())
            assertFalse(probe.expireDial())
            assertEquals(timeoutFirst, probe.dialTimedOut)
            assertEquals(timeoutFirst, probe.cancelled)
            assertEquals(if (timeoutFirst) 1 else 0, closes)
        }
    }

    @Test fun inboundWinsDuringSdpAndDuringConnectOrHandover() {
        fun started() = BmwCaffProbe(1).also { it.due("BMW", 0); assertTrue(it.due("BMW", 3_000)) }
        val duringSdp = started()
        assertFalse(duringSdp.attach { fail() })
        duringSdp.cancel()
        assertFalse(duringSdp.recordSdp(true))
        assertFalse(duringSdp.attach { fail() })
        val absent = started()
        assertFalse(absent.recordSdp(false))
        assertFalse(absent.recordSdp(true))
        assertFalse(absent.attach { fail() })
        val connecting = started()
        var closes = 0
        assertTrue(connecting.recordSdp(true))
        assertTrue(connecting.attach { closes++ })
        assertFalse(connecting.attach { fail() })
        connecting.cancel()
        connecting.cancel()
        assertEquals(1, closes)
        assertFalse(connecting.promote())
        val connected = started()
        assertTrue(connected.recordSdp(true))
        assertTrue(connected.attach { fail("established session belongs to the existing handshake") })
        assertTrue(connected.promote())
        connected.cancel()
        assertFalse(connected.promote())
    }
}
