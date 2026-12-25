package io.github.hypercar.shizuku

import java.io.PipedInputStream
import java.io.PipedOutputStream
import org.junit.Assert.*
import org.junit.Test

class ShellOutputTest {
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
