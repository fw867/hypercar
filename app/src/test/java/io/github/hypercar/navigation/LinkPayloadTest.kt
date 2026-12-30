package io.github.hypercar.navigation

import java.io.ByteArrayInputStream
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LinkPayloadTest {
    private fun begin(size: Int, count: Int = 2) = """{"type":"begin_transfer","transferId":"test","totalSize":$size,"totalChunks":$count}"""
    private fun chunk(index: Int, text: String) = JSONObject().put("type", "chunk_data").put("transferId", "test")
        .put("chunkIndex", index).put("data", Base64.getEncoder().encodeToString(text.toByteArray())).toString()
    private val end = """{"type":"end_transfer","transferId":"test","status":"success"}"""
    @Test fun fdPayloadIsNotTruncatedAtTheOld64KiBLimit() {
        val data = "x".repeat(70000)
        assertEquals(data, LinkPayload.read(ByteArrayInputStream(data.toByteArray())))
    }
    @Test fun fdMemoryUseIsBounded() {
        assertThrows(IllegalStateException::class.java) {
            LinkPayload.read(ByteArrayInputStream(ByteArray(LinkPayload.MAX_BYTES + 1)))
        }
    }
    @Test fun onlyCompleteTransferIsDeliveredAndOrderDoesNotChangePayload() {
        val p = LinkPayload()
        assertNull(p.accept(begin(4), 0))
        assertNull(p.accept(chunk(1, "cd"), 1))
        assertNull(p.accept(chunk(0, "ab"), 2))
        assertEquals(LinkPayload.Message("abcd", 0), p.accept(end, 3))
        assertNull(p.accept(end, 4))
    }
    @Test fun aLateCallbackCannotReplaceOrFinishANewerTransferWithTheSameId() {
        val p = LinkPayload()
        assertEquals(LinkPayload.Message("{}", 7), p.accept("{}", 7))
        assertNull(p.accept(begin(2, 1), 100))
        assertNull(p.accept(begin(1, 1), 80))
        assertNull(p.accept(chunk(0, "x"), 81))
        assertNull(p.accept(end, 82))
        assertNull(p.accept(chunk(0, "{}"), 101))
        assertEquals(LinkPayload.Message("{}", 100), p.accept(end, 102))
    }

    @Test fun overlappingStartsCannotRelabelOldBytesAsANewTransfer() {
        val p = LinkPayload()
        p.accept(begin(2, 1), 100, 1)
        p.accept(begin(2, 1), 100, 2)
        p.accept(chunk(0, "ab"), 101, 3)
        assertNull(p.accept(end, 102, 4))
        p.accept(begin(2, 1), 103, 5)
        p.accept(chunk(0, "cd"), 104, 6)
        assertNull(p.accept(end, 105, 7))
        fun other(raw: String) = raw.replace("test", "other")
        p.accept(other(begin(2, 1)), 106, 8)
        p.accept(other(chunk(0, "ef")), 107, 9)
        assertEquals(LinkPayload.Message("ef", 106, 8, 10), p.accept(other(end), 108, 10))
        p.accept(begin(2, 1), 10_101, 11)
        p.accept(chunk(0, "gh"), 10_102, 12)
        assertEquals(LinkPayload.Message("gh", 10_101, 11, 13), p.accept(end, 10_103, 13))
    }

    @Test fun otherSourcesKeepTheirExistingReplacementBehavior() {
        val p = LinkPayload { false }
        p.accept(begin(4, 2), 10, 1)
        p.accept(begin(2, 1), 11, 2)
        p.accept(chunk(0, "ab"), 12, 3)
        assertEquals(LinkPayload.Message("ab", 11, 2, 4), p.accept(end, 13, 4))
    }

    private class Projection(val plus: Boolean) {
        val payload = LinkPayload(carPlus = { plus })
        val nav = AmapLinkNavigationState { 2_000_000L }
        val token = nav.begin()
        var now = 120L
        fun plan(meters: Int) = JSONObject("""{"highlightRoute":1,
            "info":{"1":{"segmentInfo":[{"iconType":3,"length":$meters}]}}}""")
        fun turn(meters: Int) = JSONObject("""{"curManeuverID":3,"nextRouteName":"测试路","segmentRemainDist":$meters,
            "pathID":1,"curSegIdx":0,"routeRemainDist":3000,"routeRemainTime":500}""")
        val lanes = JSONObject("""{"pathID":1,"curSegIdx":0,"laneCount":1,"backLane":[3],"frontLane":[3]}""")
        val withdraw = JSONObject("""{"pathID":1,"curSegIdx":0,"laneCount":0}""")
        fun trip() = if (plus) nav.carPlusTrip(now) else nav.systemHudTrip(now)
        fun publish(stamp: LinkPayload.Message, type: Int, data: JSONObject?) =
            nav.accept(token, type, data, now, carPlus = plus, xiaomiHud = !plus,
                receivedAt = stamp.receivedAt, order = stamp.order, completedOrder = stamp.completedOrder,
                laneRenewalAfter = payload.laneRenewalAfter, onSelection = payload::selected)
        fun post(stamp: LinkPayload.Message, type: Int, data: JSONObject?) =
            payload.dispatch(stamp, type, data, ::publish)
        fun drain() = payload.drainReady(::publish)
        fun start() {
            val first = LinkPayload.Message("", 90, 1)
            assertTrue(post(first, 2, plan(800)))
            assertTrue(post(first, 4, turn(123)))
            assertTrue(post(first, 14, lanes))
        }
    }

    @Test fun repeatedCurrentPlanAndHighlightDoNotReleaseDetailsBehindAReplacement() {
        for (plus in listOf(true, false)) with(Projection(plus)) {
            start()
            val before = requireNotNull(trip())
            val body = plan(900).toString()
            payload.accept(begin(body.length, 1), 91, 2)
            assertFalse(post(LinkPayload.Message("", 92, 3), 4, turn(109)))
            assertTrue(post(LinkPayload.Message("", 93, 4), 1, JSONObject().put("highlightPathID", 1)))
            assertTrue(post(LinkPayload.Message("", 94, 5), 2, plan(800)))
            assertFalse(post(LinkPayload.Message("", 95, 6), 14, withdraw))
            assertFalse(post(LinkPayload.Message("", 96, 7), 4, turn(88)))
            drain()
            assertEquals(before, trip())
            payload.accept(chunk(0, body), 97, 8)
            val replacement = requireNotNull(payload.accept(end, 98, 9))
            assertTrue(post(replacement, 2, JSONObject(replacement.text)))
            drain()
            assertNull(trip())
            assertTrue(post(LinkPayload.Message("", 99, 10), 4, turn(123)))
            val live = requireNotNull(trip())
            assertTrue(live.epoch > before.epoch)
            assertTrue(live.cue.lanes.isEmpty())
        }
    }

    @Test fun oldPlanFinishingAfterOverlappingReplacementCannotRollBackTheNewRoute() {
        for (plus in listOf(true, false)) with(Projection(plus)) {
            start()
            fun other(raw: String) = raw.replace("test", "other")
            val body = plan(900).toString()
            val old = plan(800).toString()
            payload.accept(begin(body.length, 1), 91, 2)
            payload.accept(other(begin(old.length, 1)), 92, 3)
            assertFalse(post(LinkPayload.Message("", 93, 4), 4, turn(90)))
            payload.accept(chunk(0, body), 94, 5)
            val fresh = requireNotNull(payload.accept(end, 95, 6))
            assertTrue(post(fresh, 2, JSONObject(fresh.text)))
            assertTrue(post(fresh, 4, turn(123)))
            assertTrue(post(fresh, 14, lanes))
            drain()
            val before = requireNotNull(trip())
            payload.accept(other(chunk(0, old)), 96, 7)
            val late = requireNotNull(payload.accept(other(end), 97, 8))
            assertFalse(post(late, 2, JSONObject(late.text)))
            assertFalse(post(late, 14, withdraw))
            drain()
            assertEquals(before, trip())
        }
    }

    @Test fun finalEnvelopeReportsTurnsDiscardedDuringSelectionAndFailedDecode() {
        for (selected in listOf(true, false)) with(Projection(true)) {
            start()
            val reports = mutableListOf<Long>()
            payload.accept(begin(2, 1), 100, 2)
            assertFalse(post(LinkPayload.Message("", 101, 3), 4, turn(88)))
            assertFalse(post(LinkPayload.Message("", 102, 4), 14, withdraw))
            payload.trackDiscardedTurns({ reports.add(it) }) {
                if (selected) payload.selected(5) else payload.discardFrom(2, 103)
            }
            assertEquals(listOf(1L), reports)
            payload.trackDiscardedTurns({ reports.add(it) }) { payload.discardFrom(2, 104) }
            assertEquals(listOf(1L), reports)
        }
    }

    @Test fun missingEndAndOverlappingLaneShareOneHudDeadlineAndCannotContaminateARetry() {
        for (plus in listOf(true, false)) with(Projection(plus)) {
            start()
            val before = requireNotNull(trip())
            val body = plan(900).toString()
            fun other(raw: String) = raw.replace("test", "other")
            payload.accept(begin(body.length, 1), 100, 2)
            assertFalse(post(LinkPayload.Message("", 101, 3), 4, turn(88)))
            now = 1099
            payload.accept(other(begin(2, 1)), 1000, 4)
            payload.accept(chunk(0, body), 1098, 5)
            payload.accept(chunk(0, body), 1099, 6) // repeated data cannot extend the hold
            assertFalse(post(LinkPayload.Message("", 1099, 7), 14, withdraw))
            assertEquals(before, trip())
            now = 1100
            val resumed = requireNotNull(payload.accept("{}", now, 8))
            assertEquals(1L, payload.discardedTurns)
            assertTrue(post(resumed, 4, turn(115)))
            drain()
            val progress = requireNotNull(trip())
            assertEquals(115L, progress.cue.distanceMeters)
            assertEquals(1100L, progress.guidanceAt)
            assertTrue(progress.cue.lanes.single().recommended)
            assertNull(payload.accept(other(chunk(0, "{}")), 1101, 9))
            assertNull(payload.accept(other(end), 1102, 10))
            payload.accept(begin(body.length, 1), 1103, 11)
            payload.accept(chunk(0, body), 1104, 12)
            assertNull(payload.accept(end, 1105, 13))
            now = 3000
            fun retry(raw: String) = raw.replace("test", "retry")
            payload.accept(retry(begin(body.length, 1)), 2900, 14)
            assertFalse(post(LinkPayload.Message("", 2901, 15), 4, turn(75)))
            payload.accept(retry(chunk(0, body)), 2902, 16)
            val fresh = requireNotNull(payload.accept(retry(end), 2903, 17))
            assertTrue(post(fresh, 2, JSONObject(fresh.text)))
            drain()
            assertNull(trip())
            assertTrue(post(LinkPayload.Message("", 2904, 18), 4, turn(123)))
            assertTrue(requireNotNull(trip()).cue.lanes.isEmpty())
        }
    }

    @Test fun rejectingATurnDiscardsItsWholeCallbackButNotTheNextOne() {
        for (plus in listOf(true, false)) for (cause in listOf("deadline", "capacity", "size")) with(Projection(plus)) {
            start()
            val before = requireNotNull(trip())
            payload.accept(begin(2, 1), 100, 2)
            if (cause == "capacity") repeat(16) {
                assertFalse(post(LinkPayload.Message("", 110, 3L + it), 4, turn(113)))
            }
            now = if (cause == "deadline") 1100L else 120L
            val message = LinkPayload.Message(if (cause == "size") "x".repeat(65_537) else "", now,
                order = 19, completedOrder = if (cause == "deadline") 20L else 19L)
            assertFalse(post(message, 4, turn(92)))
            assertTrue(payload.rejected(message))
            val anonymous = JSONObject().put("laneCount", 0)
            assertFalse(post(message.copy(), 14, anonymous))
            assertFalse(post(message, 200, JSONObject()))
            drain()
            assertEquals(before, trip())
            val current = LinkPayload.Message("", now, 21)
            assertTrue(post(current, 4, turn(91)))
            assertTrue(post(current, 14, anonymous))
            assertEquals(91L, trip()?.cue?.distanceMeters)
            assertTrue(requireNotNull(trip()).cue.lanes.isEmpty())
        }
    }

    @Test fun failedChunkReleasesLiveTurnsButLongNonProjectedTransfersStillComplete() {
        val malformed = JSONObject(chunk(0, "{}")).put("data", "***").toString()
        val missing = JSONObject(chunk(0, "{}")).apply { remove("chunkIndex") }.toString()
        for (raw in listOf(malformed, missing, begin(2, 1))) with(Projection(true)) {
            start()
            payload.accept(begin(2, 1), 91, 2)
            assertFalse(post(LinkPayload.Message("", 92, 3), 14, withdraw))
            assertNull(payload.accept(raw, 93, 4))
            assertTrue(post(LinkPayload.Message("", 94, 5), 4, turn(110)))
            drain()
            assertTrue(requireNotNull(trip()).cue.lanes.single().recommended)
            assertNull(payload.accept(chunk(0, "{}"), 95, 6))
            assertNull(payload.accept(end, 96, 7))
        }
        val other = LinkPayload { false }
        other.accept(begin(2, 1), 90, 1)
        other.accept(chunk(0, "{}"), 8000, 2)
        assertEquals(LinkPayload.Message("{}", 90, 1, 3), other.accept(end, 9000, 3))
    }

    @Test fun lostWithdrawalStopsRenewalUntilANewLaneTableArrives() {
        for (timeout in listOf(false, true)) with(Projection(true)) {
            start()
            payload.accept(begin(2, 1), 100, 2)
            assertFalse(post(LinkPayload.Message("", 101, 3), 14, withdraw))
            if (!timeout) assertNull(payload.accept(end, 102, 4))
            now = 1100
            assertTrue(post(requireNotNull(payload.accept("{}", now, 5)), 4, turn(110)))
            assertEquals(1, trip()?.cue?.lanes?.size)
            now = 15_091
            assertTrue(requireNotNull(trip()).cue.lanes.isEmpty())
            assertTrue(post(LinkPayload.Message("", now, 6), 14, lanes))
            now = 16_000
            assertTrue(post(LinkPayload.Message("", now, 7), 4, turn(80)))
            now = 31_000
            assertEquals(1, trip()?.cue?.lanes?.size)
        }
    }

    @Test fun interleavedTurnsAndLanesCannotOvertakeOrOutliveAFragmentedReplan() {
        for (plus in listOf(true, false)) for (sameBatch in listOf(false, true)) with(Projection(plus)) {
            start()
            val original = requireNotNull(trip())
            val plan = plan(900).toString()
            val lateLane = withdraw.toString()
            fun other(raw: String) = raw.replace("test", "other")
            payload.accept(begin(plan.length, 1), 100, 2)
            assertFalse(post(LinkPayload.Message("", 100, 3), 4, turn(90)))
            assertFalse(post(LinkPayload.Message("", 100, 4), 14, withdraw))
            drain()
            assertEquals(original, trip())
            // A second transfer starts before the new plan ends but completes after it.
            payload.accept(other(begin(lateLane.length, 1)), 100, 5)
            payload.accept(chunk(0, plan), 100, 6)
            val fresh = requireNotNull(payload.accept(end, 100, 7))
            assertTrue(post(fresh, 2, JSONObject(fresh.text)))
            if (sameBatch) {
                assertTrue(post(fresh, 4, turn(123)))
                assertTrue(post(fresh, 14, lanes))
            }
            drain()
            if (!sameBatch) {
                assertNull(trip())
                assertNull(nav.clusterRoute(120).cue)
            }
            payload.accept(other(chunk(0, lateLane)), 100, 8)
            val late = requireNotNull(payload.accept(other(end), 100, 9))
            assertFalse(post(late, 14, JSONObject(late.text)))
            if (!sameBatch) {
                val live = LinkPayload.Message("", 101, 10)
                assertTrue(post(live, 4, turn(123)))
                assertTrue(post(live, 14, lanes))
            }
            val updated = requireNotNull(trip())
            assertTrue(updated.epoch > original.epoch)
            assertEquals(123L, updated.cue.distanceMeters)
            assertTrue(updated.cue.lanes.single().recommended)
        }
    }

    @Test fun oldLaneEnvelopeCannotEndAnIdenticalTurnOnTheReplacementRoute() {
        for (plus in listOf(true, false)) for (terminal in listOf(100, 200)) with(Projection(plus)) {
            start()
            fun other(raw: String) = raw.replace("test", "other")
            val replacement = plan(900).toString()
            val old = withdraw.toString()
            payload.accept(begin(replacement.length, 1), 100, 2)
            payload.accept(other(begin(old.length, 1)), 100, 3)
            payload.accept(chunk(0, replacement), 100, 4)
            val fresh = requireNotNull(payload.accept(end, 100, 5))
            assertTrue(post(fresh, 2, plan(900)))
            assertTrue(post(fresh, 4, turn(123)))
            assertTrue(post(fresh, 14, lanes))
            val current = requireNotNull(trip())
            payload.accept(other(chunk(0, old)), 101, 6)
            val late = requireNotNull(payload.accept(other(end), 102, 7))
            assertFalse(post(late, 14, withdraw))
            assertFalse(post(late, terminal, JSONObject().put("pathID", 1)))
            assertEquals(current, trip())
            assertTrue(post(LinkPayload.Message("", 110, 8), terminal, JSONObject().put("pathID", 1)))
            assertNull(trip())
        }
    }

    @Test fun duplicatePlanMayFinishAfterTheDeadlineWithoutAgingTheQueuedConfirmation() {
        for (plus in listOf(true, false)) with(Projection(plus)) {
            start() // type 4 and type 14 received at 90
            val route = requireNotNull(trip()).epoch
            val body = plan(800).toString()
            payload.accept(begin(body.length, 1), 15_000, 2)
            now = 15_090
            assertFalse(post(LinkPayload.Message("", now, 3), 4, turn(110)))
            payload.accept(chunk(0, body), 15_100, 4)
            now = 15_110
            val duplicate = requireNotNull(payload.accept(end, now, 5))
            assertTrue(post(duplicate, 2, JSONObject(duplicate.text)))
            drain()
            val live = requireNotNull(trip())
            assertEquals(route, live.epoch)
            assertEquals(15_090L, live.guidanceAt)
            assertEquals(if (plus) 1 else 0, live.cue.lanes.size)
            now = 30_091
            assertNull(trip())
        }
    }

    @Test fun carPlusRejectsReplayedLaneChunksUnderAReusedIdOnlyAcrossARealSelection() {
        for (plus in listOf(true, false)) for (withdrawn in listOf(true, false)) with(Projection(plus)) {
            start()
            var order = 1L
            fun event() = LinkPayload.Message("", now, ++order)
            fun transfer(table: JSONObject, id: String = "test"): Boolean {
                fun send(raw: String) = payload.accept(raw.replace("test", id), now, ++order)
                val body = table.toString()
                send(begin(body.length, 1))
                send(chunk(0, body))
                val message = requireNotNull(send(end))
                return post(message, 14, JSONObject(message.text))
            }
            val old = if (withdrawn) withdraw else lanes
            assertTrue(transfer(old))
            assertTrue(post(event(), 2, plan(800)))
            assertTrue(transfer(old)) // duplicate plan, still the same route
            val revised = event()
            assertTrue(post(revised, 2, plan(900)))
            assertTrue(post(revised, 4, turn(123)))
            val other = JSONObject(lanes.toString()).put("frontLane", org.json.JSONArray("[2]"))
            assertTrue(post(revised, 14, other))
            val before = requireNotNull(trip())
            assertEquals(!plus, transfer(old))
            if (plus) assertEquals(before, trip())
            assertTrue(transfer(other)) // different data on the same ID
            assertTrue(transfer(old, "another"))
            now += 10_001
            assertTrue(transfer(old)) // original ID can be reused after the transport lifetime
        }
    }

    @Test fun carPlusPathChangeInATurnAloneRetiresAnonymousLaneTransfers() {
        with(Projection(true)) {
            start()
            var order = 1L
            fun untaggedWithdrawal(): Boolean {
                fun send(raw: String) = payload.accept(raw, now, ++order)
                val body = """{"laneCount":0}"""
                send(begin(body.length, 1))
                send(chunk(0, body))
                val message = requireNotNull(send(end))
                return post(message, 14, JSONObject(message.text))
            }
            assertTrue(untaggedWithdrawal())
            val replacement = LinkPayload.Message("", now, ++order)
            assertTrue(post(replacement, 4, turn(123).put("pathID", 2)))
            assertTrue(post(replacement, 14, lanes.put("pathID", 2)))
            assertFalse(untaggedWithdrawal())
            assertTrue(requireNotNull(trip()).cue.lanes.single().recommended)
            assertTrue(post(LinkPayload.Message("", now, ++order), 14, JSONObject().put("laneCount", 0)))
            assertTrue(requireNotNull(trip()).cue.lanes.isEmpty())
        }
    }

    @Test fun identicalPlanReleasesProgressWithOriginalReceiptTimesAndStopDoesNotWait() {
        for (plus in listOf(true, false)) with(Projection(plus)) {
            start()
            val old = requireNotNull(trip())
            val body = plan(800).toString()
            payload.accept(begin(body.length, 1), 91, 2)
            assertFalse(post(LinkPayload.Message("", 92, 3), 4, turn(95)))
            assertFalse(post(LinkPayload.Message("", 93, 4), 14, lanes))
            payload.accept(chunk(0, body), 98, 5)
            val duplicate = requireNotNull(payload.accept(end, 99, 6))
            assertTrue(post(duplicate, 2, JSONObject(duplicate.text)))
            drain()
            val progress = requireNotNull(trip())
            assertEquals(old.epoch, progress.epoch)
            assertEquals(95L, progress.cue.distanceMeters)
            assertEquals(92L, progress.guidanceAt)
            assertEquals(93L, progress.lanesAt)
            payload.accept(begin(body.length, 1), 100, 7)
            assertFalse(post(LinkPayload.Message("", 101, 8), 4, turn(80)))
            assertTrue(post(LinkPayload.Message("", 102, 9), 100, null))
            assertNull(trip())
            payload.accept(chunk(0, body), 103, 10)
            assertFalse(post(requireNotNull(payload.accept(end, 104, 11)), 2, plan(800)))
            drain()
            assertNull(trip())
        }
    }

    @Test fun newerSelectionDoesNotWaitForAnOlderTransferOrLoseItsOwnQueuedTurn() {
        for (plus in listOf(true, false)) with(Projection(plus)) {
            start()
            payload.accept(begin(2, 1), 91, 2)
            assertFalse(post(LinkPayload.Message("", 92, 3), 14, withdraw))
            val replacement = LinkPayload.Message("", 93, 4)
            assertTrue(post(replacement, 2, plan(900)))
            assertTrue(post(replacement, 4, turn(114)))
            assertTrue(post(replacement, 14, lanes))
            fun other(raw: String) = raw.replace("test", "other")
            payload.accept(other(begin(2, 1)), 94, 5)
            assertFalse(post(LinkPayload.Message("", 95, 6), 4, turn(110)))
            assertNull(payload.accept(end, 96, 7)) // incomplete older transfer
            drain()
            assertEquals(114L, trip()?.cue?.distanceMeters)
            payload.accept(other(chunk(0, "{}")), 97, 8)
            assertNotNull(payload.accept(other(end), 98, 9))
            drain()
            assertEquals(110L, trip()?.cue?.distanceMeters)
            assertEquals(95L, trip()?.guidanceAt)
            now = 10_000
            assertTrue(post(LinkPayload.Message("", now, 10), 4, turn(90)))
            now = 16_000
            assertEquals(if (plus) 1 else 0, requireNotNull(trip()).cue.lanes.size)
        }
    }

    @Test fun twoRetiredTransfersCannotExcludeAnotherPlanOrPoisonItsDeadline() {
        for (plus in listOf(true, false)) with(Projection(plus)) {
            start()
            payload.accept(begin(2, 1), 91, 2)
            payload.accept(begin(2, 1).replace("test", "second"), 92, 3)
            assertFalse(post(LinkPayload.Message("", 93, 4), 14, withdraw))
            val replacement = LinkPayload.Message("", 94, 5)
            assertTrue(post(replacement, 2, plan(900)))
            assertTrue(post(replacement, 4, turn(123)))
            now = 2100
            val body = plan(1000).toString()
            fun next(raw: String) = raw.replace("test", "next")
            payload.accept(next(begin(body.length, 1)), 2000, 6)
            assertFalse(post(LinkPayload.Message("", 2001, 7), 4, turn(80)))
            payload.accept(next(chunk(0, body)), 2002, 8)
            val message = requireNotNull(payload.accept(next(end), 2003, 9))
            assertTrue(post(message, 2, JSONObject(message.text)))
            drain()
            assertNull(trip())
            assertTrue(post(LinkPayload.Message("", 2004, 10), 4, turn(123)))
            assertEquals(2004L, requireNotNull(trip()).guidanceAt)
        }
    }

    @Test fun expiredTransferCannotReplayDetailsAndOtherSourcesDoNotQueue() {
        for (projected in listOf(true, false)) {
            val payload = LinkPayload { projected }
            val orders = mutableListOf<Long>()
            val record = { stamp: LinkPayload.Message, _: Int, _: JSONObject? -> orders.add(stamp.order) }
            payload.accept(begin(2, 1), 0, 1)
            payload.dispatch(LinkPayload.Message("", 100, 2), 4, JSONObject(), record)
            assertEquals(if (projected) emptyList<Long>() else listOf(2L), orders)
            val live = requireNotNull(payload.accept("{}", 10_001, 3))
            assertTrue(payload.dispatch(live, 4, JSONObject(), record))
            payload.drainReady(record)
            assertEquals(if (projected) listOf(3L) else listOf(2L, 3L), orders)
        }
    }

    @Test fun lateLaneAndWithdrawalCannotCrossAnIdenticalReplanInTheSameMillisecond() {
        for (plus in listOf(true, false)) for (withdraw in listOf(false, true)) {
            val p = LinkPayload()
            val nav = AmapLinkNavigationState { 2_000_000L }
            val binding = nav.begin()
            val turn = JSONObject("""{"curManeuverID":3,"nextRouteName":"测试路","segmentRemainDist":123,
                "pathID":1,"curSegIdx":0,"routeRemainDist":3000,"routeRemainTime":500}""")
            fun plan(length: Int) = JSONObject("""{"highlightRoute":1,
                "info":{"1":{"segmentInfo":[{"iconType":3,"length":$length}]}}}""")
            fun lane(selection: Int) = JSONObject("""{"pathID":1,"curSegIdx":0,
                "laneCount":1,"backLane":[3],"frontLane":[$selection]}""")
            fun post(kind: Int, value: JSONObject, order: Long, at: Long, now: Long = at) =
                nav.accept(binding, kind, value, now, carPlus = plus, xiaomiHud = !plus, receivedAt = at, order = order)
            fun trip(now: Long) = requireNotNull(if (plus) nav.carPlusTrip(now) else nav.systemHudTrip(now))
            assertTrue(post(2, plan(800), 1, 90))
            assertTrue(post(4, turn, 1, 90))
            val oldEpoch = trip(91).epoch
            val old = if (withdraw) """{"laneCount":0}""" else lane(255).toString()
            p.accept(begin(old.length, 1), 100, 2)
            // A single fresh callback contains all three events and must remain valid.
            assertTrue(post(2, plan(900), 3, 100))
            assertTrue(post(4, turn, 3, 100))
            assertTrue(post(14, lane(3), 3, 100))
            val fresh = trip(101)
            assertTrue(fresh.epoch > oldEpoch)
            assertTrue(fresh.cue.lanes.single().recommended)
            p.accept(chunk(0, old), 110, 4)
            val late = requireNotNull(p.accept(end, 120, 5))
            assertEquals(2L, late.order)
            assertFalse(post(14, JSONObject(late.text), late.order, late.receivedAt, 120))
            assertEquals(fresh, trip(120))
        }
    }
    @Test fun laneTransferStartedBeforeANewTurnCannotBeDeliveredAsAFreshSample() {
        val p = LinkPayload()
        val lanes = """{"laneCount":1,"backLane":[3],"frontLane":[3]}"""
        p.accept(begin(lanes.length, 1), 10)
        p.accept(chunk(0, lanes), 21)
        val message = requireNotNull(p.accept(end, 22))
        for (plus in listOf(true, false)) {
            val nav = AmapLinkNavigationState()
            val binding = nav.begin()
            val turn = JSONObject().put("curManeuverID", 3).put("pathID", 1).put("segmentRemainDist", 123)
            assertTrue(nav.accept(binding, 4, turn, 20, carPlus = plus, xiaomiHud = !plus))
            assertFalse(nav.accept(binding, 14, JSONObject(message.text), 23, carPlus = plus,
                xiaomiHud = !plus, receivedAt = message.receivedAt))
            assertTrue(requireNotNull(nav.clusterRoute(23).cue).lanes.isEmpty())
        }
    }
    @Test fun incompleteExpiredConflictingAndOversizedTransfersNeverReachTheParser() {
        // Failed IDs are quarantined. Exercise each invalid sequence on a live transfer.
        fun partial() = LinkPayload().apply {
            accept(begin(4), 0, 1)
            accept(chunk(0, "ab"), 1, 2)
        }
        assertNull(partial().accept(end, 2, 3))
        val expired = partial()
        expired.accept(chunk(1, "cd"), 10001, 3)
        assertNull(expired.accept(end, 10002, 4))
        val conflict = partial()
        conflict.accept(chunk(0, "xy"), 2, 3)
        conflict.accept(chunk(1, "cd"), 3, 4)
        assertNull(conflict.accept(end, 4, 5))
        assertNull(LinkPayload().accept(begin(LinkPayload.MAX_BYTES + 1), 0))
    }
}
