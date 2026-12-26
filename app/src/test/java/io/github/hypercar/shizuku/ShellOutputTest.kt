package io.github.hypercar.shizuku

import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ShellOutputTest {
    @Test fun onlyProjectionMutationsNeedStdinAdmission() {
        for (cmd in listOf("am force-stop maps", "am start -W -n pkg/.Main", "am compat enable 123 maps",
            "am task resize 2 0 0 1 1", "am display move-stack 42 2", "am stack remove 42",
            "wm set-display-windowing-mode -d 2 1", "input -d 2 tap 1 1")) {
            assertTrue(cmd, ShellDeadline.requiresAdmission(cmd))
            assertTrue(ShellDeadline.prepare(cmd).startsWith("read -r -t 15 budget || exit 125\n"))
        }
        for (cmd in listOf("am stack list", "dumpsys activity", "wm get-display-windowing-mode -d 2",
            "cmd wifi status", "settings get global key")) assertFalse(cmd, ShellDeadline.requiresAdmission(cmd))
        assertNull(ShellDeadline.permit(0))
        assertEquals("1\n", ShellDeadline.permit(1)?.decodeToString())
        assertEquals("2\n", ShellDeadline.permit(1500)?.decodeToString())
    }

    @Test fun compoundCommandsAndQuotedArgumentsStayInsideTheChildTimeout() {
        val start = "read -r -t 15 budget || exit 125\nexec timeout \"\$budget\" "
        val single = "am start -n 'pkg/.Main'"
        assertEquals(start + single, ShellDeadline.prepare(single))
        val uri = shellQuote("map://route?query=O'Brien Street")
        for (separator in listOf(" && ", "; ", " || ", " | ", "\n")) {
            val command = "$single -d $uri$separator" + "input -d 2 tap 1 1"
            assertEquals(start + "sh -c " + shellQuote(command), ShellDeadline.prepare(command))
        }
    }

    @Test fun permitBudgetExcludesTheFinalOwnershipCheckAndExpiryDoesNotConsumeAdmission() {
        for (afterCheck in listOf(0L, 1L, 1_001L)) {
            val stdin = ByteArrayOutputStream()
            var ms = 9_000L
            var commits = 0
            val rejected = ShellDeadline.writePermit(stdin, { ms }, { ms = afterCheck; true }) { ++commits == 1 }
            assertEquals(if (afterCheck == 0L) 0 else 1, commits)
            assertEquals(afterCheck == 0L, rejected != null)
            assertEquals(when (afterCheck) { 0L -> ""; 1L -> "1\n"; else -> "2\n" }, stdin.toString())
        }
    }

    @Test fun aLostWriteReceiptRemainsUnconfirmedAndCannotSendAnotherPermit() = kotlinx.coroutines.runBlocking {
        val stdin = ByteArrayOutputStream()
        val lost = ShellDeadline.effect(2_000, null) { _, send ->
            check(send(stdin) == null)
            check(send(stdin) != null)
            throw java.io.IOException("lost reply")
        }
        assertTrue(lost.unconfirmed)
        assertEquals(1, stdin.toString().count { it == '\n' })
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test(timeout = 10000) fun anAdmittedLaunchCannotReportLateSuccessOrWriteForTheNextWindow() = runTest {
        for (exit in listOf(0, 1)) {
            val sent = CountDownLatch(1)
            val release = CountDownLatch(1)
            val late = CompletableDeferred<Boolean>()
            val original = ByteArrayOutputStream()
            val replacement = ByteArrayOutputStream()
            val result = async {
                ShellDeadline.effect(2_000, null, trackLaunch = true) { _, send ->
                    check(send(original) == null)
                    sent.countDown()
                    release.await()
                    late.complete(send(replacement) == null)
                    ExecResult(exit, "", "")
                }
            }
            try {
                runCurrent()
                assertTrue(sent.await(2, TimeUnit.SECONDS))
                val timeout = result.await()
                assertTrue(timeout.unconfirmed)
                assertFalse(timeout.ok)
            } finally { release.countDown() }
            assertFalse(late.await())
            assertTrue(result.await().unconfirmed)
            assertEquals(1, original.toString().count { it == '\n' })
            assertEquals(0, replacement.size())
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test(timeout = 10000) fun onlyCancelledLaunchesWithAnAdmittedPermitNeedConfirmation() = runTest {
        for (admit in listOf(false, true)) {
            val sent = CountDownLatch(1)
            val release = CountDownLatch(1)
            var cancellation: Throwable? = null
            val result = async {
                try {
                    ShellDeadline.effect(2_000, null, trackLaunch = true) { _, send ->
                        if (admit) check(send(ByteArrayOutputStream()) == null)
                        sent.countDown()
                        release.await()
                        ExecResult(0, "", "")
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    cancellation = e
                    throw e
                }
            }
            try {
                runCurrent()
                assertTrue(sent.await(2, TimeUnit.SECONDS))
                result.cancel()
                result.join()
                assertNotNull(cancellation)
                assertEquals(admit, cancellation is ShellDispatchCancelled)
            } finally { release.countDown() }
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test(timeout = 5000) fun stalledProcessCannotReceivePermitAfterDeadline() = runTest {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val admitted = CompletableDeferred<Boolean>()
        val result = async {
            ShellDeadline.effect(2000, null) { _, send ->
                entered.countDown()
                release.await()
                admitted.complete(send(ByteArrayOutputStream()) == null)
                ExecResult(0, "", "")
            }
        }
        try {
            runCurrent()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertFalse(result.await().unconfirmed)
            assertEquals(2000L, testScheduler.currentTime)
        } finally { release.countDown() }
        assertFalse(admitted.await())
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test(timeout = 5000) fun aLateDisplayCheckCannotDispatchAfterTheRetryStarted() = runTest {
        val checking = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CompletableDeferred<ExecResult>()
        val first = ByteArrayOutputStream()
        val result = async {
            ShellDeadline.effect(2_000, {
                checking.countDown()
                release.await()
                true
            }) { _, send ->
                (send(first) ?: ExecResult(0, "", "")).also { finished.complete(it) }
            }
        }
        val retry = ByteArrayOutputStream()
        try {
            runCurrent()
            assertTrue(checking.await(2, TimeUnit.SECONDS))
            val timedOut = result.await()
            assertFalse(timedOut.ok)
            assertFalse(timedOut.unconfirmed)
            // Real worker threads must not race a virtual-clock timeout on the new attempt.
            val second = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                ShellDeadline.effect(2_000, null) { _, send -> send(retry) ?: ExecResult(0, "", "") }
            }
            assertTrue(second.ok)
        } finally {
            release.countDown()
        }
        assertFalse(finished.await().ok)
        assertEquals(0, first.size())
        assertEquals(1, retry.toString().count { it == '\n' })
    }

    @Test(timeout = 5000) fun cancellationCannotReleaseOwnerDuringAdmittedForceStop() = kotlinx.coroutines.runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val events = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val result = async {
            try {
                ShellDeadline.effect(2000, { true }) { _, send ->
                    check(send(ByteArrayOutputStream()) == null)
                    entered.complete(Unit)
                    release.await()
                    events.add("stop")
                    ExecResult(0, "", "")
                }
            } finally { events.add("release") }
        }
        try {
            entered.await()
            result.cancel()
            kotlinx.coroutines.yield()
            assertTrue(events.isEmpty())
        } finally { release.countDown() }
        result.join()
        assertEquals(listOf("stop", "release"), events.toList())
    }

    @Test fun admissionChecksCurrentOnceAndDistinguishesFailureFromUnconfirmedLaunch() = kotlinx.coroutines.runBlocking {
        val retired = ShellDeadline.effect(2000, { false }) { _, send ->
            checkNotNull(send(ByteArrayOutputStream()))
        }
        assertFalse(retired.unconfirmed)
        for (code in listOf(-1, 0, 1, 124, 125, 126, 127, 128, 137)) {
            var checked = 0
            val result = ShellDeadline.effect(2000, { ++checked == 1 }) { _, send ->
                check(send(ByteArrayOutputStream()) == null)
                ExecResult(code, "", "")
            }
            assertEquals(1, checked)
            assertEquals(code in listOf(-1, 124, 128, 137), result.unconfirmed)
        }
    }

    @Test(timeout = 5000) fun timedOutMutationHasAFenceOnlyAfterAdmission() = kotlinx.coroutines.runBlocking {
        val release = java.util.concurrent.CountDownLatch(1)
        try {
            val result = ShellDeadline.mutate(300) { admit ->
                check(admit())
                release.await()
                ExecResult(0, "", "")
            }
            assertTrue(result is ShellMutation.Uncertain)
            val finished = (result as ShellMutation.Uncertain).finished
            assertFalse(finished.isCompleted)
            release.countDown()
            finished.await()
        } finally { release.countDown() }
        assertSame(ShellMutation.NotStarted, ShellDeadline.mutate(1000) { ExecResult(-1, "", "offline") })
        assertSame(ShellMutation.Succeeded, ShellDeadline.mutate(1000) { admit ->
            check(admit()); ExecResult(0, "", "")
        })
    }

    @Test(timeout = 5000) fun callerDoesNotWaitForBlockedBinderAndLateStartIsRejected() = kotlinx.coroutines.runBlocking {
        val release = java.util.concurrent.CountDownLatch(1)
        val admitted = kotlinx.coroutines.CompletableDeferred<Boolean>()
        val result = try {
            ShellDeadline.run(300) { _, active ->
                release.await()
                admitted.complete(active())
                ExecResult(0, "", "")
            }
        } finally { release.countDown() }
        assertFalse(result.ok)
        assertFalse(admitted.await())
    }

    @Test fun fastBinderResultSurvivesDeadlineWrapper() = kotlinx.coroutines.runBlocking {
        val expected = ExecResult(0, "ok", "")
        assertEquals(expected, ShellDeadline.run(2000) { left, active ->
            assertTrue(active() && left() in 1L..2000L)
            expected
        })
    }

    @Test(timeout = 5000) fun drainsBothPipesWhileWaitingForExit() {
        val out = PipedInputStream(64)
        val err = PipedInputStream(64)
        val a = PipedOutputStream(out)
        val b = PipedOutputStream(err)
        val data = "x".repeat(4096)
        val result = collectShellOutput(3000, { out }, { err }, {
            a.write(data.toByteArray())
            b.write(data.toByteArray())
            a.close(); b.close(); 0
        }, { fail() })
        assertEquals(ExecResult(0, data, data), result)
    }

    @Test(timeout = 3000) fun inheritedPipeCannotHangAfterShellExit() {
        val out = PipedInputStream()
        var destroyed = false
        PipedOutputStream(out).use {
            val result = collectShellOutput(100, { out }, { "".byteInputStream() }, { 0 }, { destroyed = true })
            assertFalse(result.ok)
            assertTrue(destroyed)
        }
    }

    @Test fun timeoutCannotBecomeSuccessWhenDestroyReturnsZero() {
        var destroyed = false
        val result = collectShellOutput(500, { "".byteInputStream() }, { "".byteInputStream() }, { null }, { destroyed = true })
        assertTrue(destroyed)
        assertFalse(result.ok)
    }
}
