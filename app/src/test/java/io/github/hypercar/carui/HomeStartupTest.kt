package io.github.hypercar.carui

import io.github.hypercar.carui.HomeStartFailure.Stage
import io.github.hypercar.core.HomeStartIssue
import io.github.hypercar.core.LinkState
import io.github.hypercar.core.PipelineDiagnostics
import io.github.hypercar.core.SessionSnapshot
import io.github.hypercar.spike.CALLBACK_TIMEOUT
import io.github.hypercar.spike.awaitUserServiceBinding
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HomeStartupTest {
    @Test fun lateRecordingDistinguishesNoSourceFromNoTcpFramesWithoutInferringACrash() {
        val connection = LinkState.Connected("private-car", 42)
        val session = SessionSnapshot(connectionAttemptId = 7, link = connection, shizukuReady = true,
            pipeline = PipelineDiagnostics(active = true, videoChannelReady = true, screenOwned = true))
            .withHomeStartIssue(7, connection, HomeStartIssue.SHELL)
        val summary = session.homeRecordingSummary(7, 3, false, -1)!!
        assertTrue("shizuku=true issue=SHELL output=inactive" in summary)
        assertTrue("owned=true ready=true sourceUnits=0 written=0" in summary)
        assertFalse("private-car" in summary)
        val next = session.copy(link = connection.copy(sinceMillis = 43),
            pipeline = session.pipeline.copy(sourceUnits = 12))
        val live = next.homeRecordingSummary(7, 4, true, 13)!!
        assertTrue("issue=none output=virtual" in live)
        assertTrue("sourceUnits=12 written=0" in live)
        assertTrue("output=direct" in next.homeRecordingSummary(7, 4, true, DirectCarHome.OUTPUT_ID)!!)
        assertNull(session.homeRecordingSummary(8, 3, true, 13))
        assertNull(session.copy(logRecording = false).homeRecordingSummary(7, 3, true, 13))
        assertNull(session.copy(link = LinkState.Idle).homeRecordingSummary(7, 3, true, 13))
    }

    @Test fun onlyLostSharedOwnerGetsOneImmediateBindWhileCurrent() = runTest {
        for ((status, live, hasOwner) in listOf(
            Triple("shared_reused", true, false), Triple("shared_reused", false, false),
            Triple("shared_reused", true, true), Triple(CALLBACK_TIMEOUT, true, false),
        )) {
            val calls = mutableListOf<Boolean>()
            val (result, owner) = bindHomeService(true, { live }, { if (hasOwner || calls.size == 2) 1 else null }) {
                calls.add(it)
                if (it) status else "connected"
            }
            val rebound = live && !hasOwner && status == "shared_reused"
            assertEquals(if (rebound) listOf(true, false) else listOf(true), calls)
            assertEquals(if (rebound) "connected" else status, result)
            assertEquals(rebound || hasOwner, owner != null)
        }
        assertEquals(HomeStartIssue.DISPLAY, HomeStartFailure(Stage.PREPARE, "rebuild").issue)
    }

    @Test fun missingCallbackThenDisplayFailureRecoversWithinOneSession() = runTest {
        val rounds = mutableListOf<Long>()
        val issues = mutableListOf<HomeStartIssue?>()
        val old = CompletableDeferred<String>()
        val lifecycle = SessionResourceLifecycle()
        val ticket = lifecycle.ticket()
        var verified = 0
        var starts = 0
        val result = lifecycle.start(ticket, { true }, {}) {
            startHomeWithRecovery({ lifecycle.isCurrent(ticket) }, { verified++; true }, issues::add, {}) { round ->
                rounds.add(testScheduler.currentTime)
                if (round == 1) {
                    val reason = awaitUserServiceBinding(CompletableDeferred(true), old, 12_000)
                    throw HomeStartFailure(Stage.BIND, reason)
                }
                if (round == 2) {
                    old.complete("connected")
                    throw HomeStartFailure(Stage.DISPLAY, "attach failed")
                }
                starts++
                "ready"
            }
        }
        assertEquals("ready", result)
        assertEquals(listOf(0L, 12_800L, 14_800L), rounds)
        assertEquals(2, verified)
        assertEquals(1, starts)
        assertEquals(listOf(HomeStartIssue.RETRYING, HomeStartIssue.RETRYING, null), issues)
    }

    @Test fun onlyMissingCallbackOrConfirmedDisplayFailureCanRetry() = runTest {
        for ((stage, reason) in listOf(
            Stage.BIND to "绑定超时 stage=request", Stage.BIND to "绑定超时 stage=host",
            Stage.BIND to "绑定超时 stage=publish", Stage.BIND to "Shizuku 未运行",
            Stage.UNCONFIRMED to "dispatch=unconfirmed", Stage.BIND to CALLBACK_TIMEOUT,
            Stage.OUTPUT to "no input surface",
            Stage.PREPARE to "display owner changed", Stage.DISPLAY to "create failed",
        )) {
            var calls = 0
            val issues = mutableListOf<HomeStartIssue?>()
            val failure = HomeStartFailure(stage, reason)
            val result = runCatching {
                startHomeWithRecovery({ true }, { true }, issues::add, {}) {
                    calls++
                    throw failure
                }
            }
            assertSame(failure, result.exceptionOrNull())
            val retry = reason == CALLBACK_TIMEOUT || stage == Stage.PREPARE || stage == Stage.DISPLAY
            assertEquals(if (retry) 3 else 1, calls)
            assertEquals(if (stage == Stage.BIND) HomeStartIssue.SHELL else HomeStartIssue.DISPLAY, issues.last())
        }
    }

    @Test fun callbackJustBeforeDeadlineStartsOnceWithoutRecheckingGrant() = runTest {
        val callback = CompletableDeferred<String>()
        val delivery = async { delay(11_999); callback.complete("connected") }
        val issues = mutableListOf<HomeStartIssue?>()
        val result = startHomeWithRecovery({ true }, { error("unexpected grant check") }, issues::add, {}) {
            assertEquals(1, it)
            awaitUserServiceBinding(CompletableDeferred(true), callback, 12_000)
        }
        delivery.await()
        assertEquals("connected", result)
        assertEquals(listOf(null), issues)
    }

    @Test fun retirementInsideSecondLaunchCannotReportRecovery() = runTest {
        val issues = mutableListOf<HomeStartIssue?>()
        var active = true
        val result = startHomeWithRecovery({ active }, { true }, issues::add, {}) {
            if (it == 1) throw HomeStartFailure(Stage.BIND, CALLBACK_TIMEOUT)
            active = false
            "late success"
        }
        assertNull(result)
        assertEquals(listOf(HomeStartIssue.RETRYING), issues)
    }

    @Test fun cancellationDuringBackoffOrGrantCheckCannotRestartOrPublish() = runTest {
        for (cancelInCheck in listOf(false, true)) {
            var active = true
            val issues = mutableListOf<HomeStartIssue?>()
            val result = async {
                startHomeWithRecovery({ active }, { active = false; true }, issues::add, {}) {
                    assertEquals(1, it)
                    throw HomeStartFailure(Stage.BIND, CALLBACK_TIMEOUT)
                }
            }
            delay(799)
            if (!cancelInCheck) active = false
            assertNull(result.await())
            assertEquals(listOf(HomeStartIssue.RETRYING), issues)
        }
    }

    @Test fun authorizationLostDuringBackoffStopsBeforeBinding() = runTest {
        val issues = mutableListOf<HomeStartIssue?>()
        val result = runCatching {
            startHomeWithRecovery({ true }, { false }, issues::add, {}) {
                assertEquals(1, it)
                throw HomeStartFailure(Stage.BIND, CALLBACK_TIMEOUT)
            }
        }
        assertTrue(result.exceptionOrNull() is HomeStartFailure)
        assertEquals(listOf(HomeStartIssue.RETRYING, HomeStartIssue.SHELL), issues)
    }

    @Test fun newConnectionInSameAttemptRejectsOldNoticeAndOldSuccess() {
        val original = LinkState.Connected("BMW", 1)
        val fresh = original.copy(sinceMillis = 2)
        val waiting = SessionSnapshot(connectionAttemptId = 7, link = original)
            .withHomeStartIssue(7, original, HomeStartIssue.RETRYING)
        assertEquals(HomeStartIssue.RETRYING, waiting.homeStartIssue)
        assertNull(waiting.clearVideoAssessment().homeStartIssue)
        assertNull(waiting.copy(link = LinkState.Idle).homeStartIssue)
        assertNull(waiting.copy(connectionAttemptId = 8).homeStartIssue)
        val next = waiting.copy(link = fresh)
        assertNull(next.homeStartIssue)
        assertSame(next, next.withHomeStartIssue(7, original, HomeStartIssue.SHELL))
        assertSame(next, next.withHomeStartIssue(6, fresh, HomeStartIssue.SHELL))
        val failed = next.withHomeStartIssue(7, fresh, HomeStartIssue.DISPLAY)
        assertSame(failed, failed.withHomeStartIssue(7, original, null))
        assertNull(failed.withHomeStartIssue(7, fresh, null).homeStartIssue)
    }
}
