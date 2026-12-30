package io.github.hypercar.shizuku

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class PersistentShellPoolTest {

    private class LocalShProcess(
        private val proc: Process = ProcessBuilder("/bin/sh").start(),
    ) : ShellProcess {
        val destroyed = AtomicBoolean(false)
        override val stdin: OutputStream = proc.outputStream
        override val stdout: InputStream = proc.inputStream
        override val stderr: InputStream = proc.errorStream
        override fun isAlive(): Boolean = proc.isAlive
        override fun destroy() {
            destroyed.set(true)
            proc.destroyForcibly()
            runCatching { stdin.close() }
            runCatching { stdout.close() }
            runCatching { stderr.close() }
        }
        fun killExternally() {
            proc.destroyForcibly()
            proc.waitFor()
        }
    }

    @Test(timeout = 10000)
    fun reusesSingleShellProcessAcrossSequentialAndSubshellIsolatedCommands() {
        val spawns = AtomicInteger(0)
        val pool = PersistentShellPool<String>(maxIdle = 2) {
            spawns.incrementAndGet()
            LocalShProcess()
        }
        try {
            val owner = "binder-1"
            assertEquals(ExecResult(0, "hello", ""), pool.execute(owner, "echo hello", { 3_000 }))
            assertEquals(ExecResult(0, "no-newline", ""), pool.execute(owner, "printf 'no-newline'", { 3_000 }))
            assertEquals(ExecResult(0, "", ""), pool.execute(owner, "true", { 3_000 }))
            assertEquals(ExecResult(42, "out-msg", "err-msg"), pool.execute(owner, "echo out-msg; echo err-msg >&2; exit 42", { 3_000 }))
            // Single quotes, spaces, and newlines inside commands.
            val quoted = "printf '%s' " + shellQuote("O'Brien\nline2")
            assertEquals(ExecResult(0, "O'Brien\nline2", ""), pool.execute(owner, quoted, { 3_000 }))
            // `exec` inside a command must only replace the `sh -c` child, never the persistent shell.
            assertEquals(ExecResult(0, "after-exec", ""), pool.execute(owner, "exec echo after-exec", { 3_000 }))
            // `cat` reading stdin must see EOF (</dev/null) and never consume the persistent shell's stdin.
            assertEquals(ExecResult(0, "", ""), pool.execute(owner, "cat", { 3_000 }))
            // Subsequent command proves the persistent shell is still healthy and clean.
            assertEquals(ExecResult(0, "still-alive", ""), pool.execute(owner, "echo still-alive", { 3_000 }))

            assertEquals(1, spawns.get())
            assertEquals(1, pool.idleCount())
        } finally {
            pool.closeAll()
        }
    }

    @Test(timeout = 10000)
    fun drainsLargeStdoutAndStderrConcurrentlyWithoutDeadlock() {
        val spawns = AtomicInteger(0)
        val pool = PersistentShellPool<String>(maxIdle = 2) {
            spawns.incrementAndGet()
            LocalShProcess()
        }
        try {
            val owner = "binder-1"
            // Generate ~128 KB on both stdout and stderr (well above typical 64 KB OS pipe buffers).
            val cmd = "i=0; line='0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef'; " +
                "while [ \$i -lt 2048 ]; do printf '%s\\n' \"\$line\"; printf '%s\\n' \"\$line\" >&2; i=\$((i+1)); done"
            val result = pool.execute(owner, cmd, { 5_000 })
            assertTrue("expected exit 0, got $result", result.ok)
            assertTrue("stdout length ${result.out.length}", result.out.length > 100_000)
            assertTrue("stderr length ${result.err.length}", result.err.length > 100_000)

            // Session remains reusable after large output.
            assertEquals(ExecResult(0, "ok", ""), pool.execute(owner, "echo ok", { 3_000 }))
            assertEquals(1, spawns.get())
        } finally {
            pool.closeAll()
        }
    }

    @Test(timeout = 10000)
    fun timeoutDestroysPoisonedSessionAndNextCommandRunsCleanly() {
        val spawned = mutableListOf<LocalShProcess>()
        val pool = PersistentShellPool<String>(maxIdle = 2) {
            LocalShProcess().also { spawned.add(it) }
        }
        try {
            val owner = "binder-1"
            assertEquals(ExecResult(0, "first", ""), pool.execute(owner, "echo first", { 3_000 }))
            val timedOut = pool.execute(owner, "echo partial; sleep 5", { 200 })
            assertFalse(timedOut.ok)
            assertTrue(timedOut.err.contains("命令超时"))
            assertTrue(spawned[0].destroyed.get())
            assertEquals(0, pool.idleCount())

            // Next command spawns a clean replacement shell with no leaked output.
            assertEquals(ExecResult(0, "clean", ""), pool.execute(owner, "echo clean", { 3_000 }))
            assertEquals(2, spawned.size)
            assertEquals(1, pool.idleCount())
        } finally {
            pool.closeAll()
        }
    }

    @Test(timeout = 10000)
    fun deadIdleSessionIsReplacedAutomatically() {
        val spawned = mutableListOf<LocalShProcess>()
        val pool = PersistentShellPool<String>(maxIdle = 2) {
            LocalShProcess().also { spawned.add(it) }
        }
        try {
            val owner = "binder-1"
            assertEquals(ExecResult(0, "warm", ""), pool.execute(owner, "echo warm", { 3_000 }))
            assertEquals(1, spawned.size)

            spawned[0].killExternally()
            assertEquals(ExecResult(0, "recovered", ""), pool.execute(owner, "echo recovered", { 3_000 }))
            assertEquals(2, spawned.size)
            assertEquals(1, pool.idleCount())
        } finally {
            pool.closeAll()
        }
    }

    @Test(timeout = 10000)
    fun ownerReplacementAndCloseAllDestroyStaleSessions() {
        val spawned = mutableListOf<LocalShProcess>()
        val pool = PersistentShellPool<String>(maxIdle = 2) {
            LocalShProcess().also { spawned.add(it) }
        }
        try {
            assertEquals(ExecResult(0, "a", ""), pool.execute("binder-1", "echo a", { 3_000 }))
            assertEquals(1, pool.idleCount())

            assertEquals(ExecResult(0, "b", ""), pool.execute("binder-2", "echo b", { 3_000 }))
            assertTrue(spawned[0].destroyed.get())
            assertEquals(2, spawned.size)
            assertEquals(1, pool.idleCount())

            pool.closeAll()
            assertTrue(spawned[1].destroyed.get())
            assertEquals(0, pool.idleCount())
        } finally {
            pool.closeAll()
        }
    }

    @Test(timeout = 10000)
    fun admissionRejectionLeavesSessionCleanAndPostAdmissionFailureNeverRetries() {
        val writes = AtomicInteger(0)
        val spawns = AtomicInteger(0)
        val failWrite = AtomicBoolean(false)

        fun fakeProcess(): ShellProcess = object : ShellProcess {
            override val stdin: OutputStream = object : OutputStream() {
                override fun write(b: Int) {
                    writes.incrementAndGet()
                    if (failWrite.get()) throw IOException("broken pipe")
                }
                override fun write(b: ByteArray, off: Int, len: Int) {
                    writes.incrementAndGet()
                    if (failWrite.get()) throw IOException("broken pipe")
                }
            }
            override val stdout: InputStream = ByteArrayInputStream(ByteArray(0))
            override val stderr: InputStream = ByteArrayInputStream(ByteArray(0))
            override fun isAlive(): Boolean = true
            override fun destroy() {}
        }

        val pool = PersistentShellPool<String>(maxIdle = 2) {
            spawns.incrementAndGet()
            fakeProcess()
        }
        try {
            val owner = "binder-1"
            val rejected = pool.execute(
                owner = owner,
                command = "am start -n pkg/.Main",
                remaining = { 2_000 },
                sendPermit = { ExecResult(-1, "", "启动请求已失效") },
            )
            assertFalse(rejected.ok)
            assertEquals("启动请求已失效", rejected.err)
            assertEquals(0, writes.get())
            assertEquals(1, spawns.get())
            assertEquals(1, pool.idleCount())

            // Once sendPermit admits (returns null), an IO failure must NOT retry the admitted command.
            failWrite.set(true)
            var permits = 0
            val failed = pool.execute(
                owner = owner,
                command = "am start -n pkg/.Main",
                remaining = { 2_000 },
                sendPermit = { out ->
                    permits++
                    out.write("2\n".toByteArray())
                    null
                },
            )
            assertFalse(failed.ok)
            assertEquals(1, permits)
            assertEquals(1, spawns.get())
            assertEquals(0, pool.idleCount())
        } finally {
            pool.closeAll()
        }
    }

    @Test
    fun buildScriptWrapsNormalAndAdmittedCommandsCorrectly() {
        val normal = PersistentShellSession.buildScript("cmd wifi status", "__M1__", budgetSec = null)
        assertTrue(normal.startsWith("sh -c 'cmd wifi status' </dev/null\n"))
        assertTrue(normal.contains("printf '\\n%s:%d\\n' '__M1__' \"\$__hc_rc\"\n"))
        assertTrue(normal.contains("printf '\\n%s\\n' '__M1__' >&2\n"))

        val admitted = PersistentShellSession.buildScript("am start -n 'pkg/.Main'", "__M2__", budgetSec = 3)
        assertTrue(admitted.startsWith("timeout 3 sh -c 'am start -n '\\''pkg/.Main'\\''' </dev/null\n"))
    }

    @Test(timeout = 10000)
    fun concurrentCallsRespectMaxIdleCap() {
        val pool = PersistentShellPool<String>(maxIdle = 2) { LocalShProcess() }
        val exec = Executors.newFixedThreadPool(6)
        try {
            val tasks = (1..6).map { idx ->
                Callable {
                    pool.execute("binder-1", "sleep 0.05; echo worker-$idx", { 3_000 })
                }
            }
            val results = exec.invokeAll(tasks).map { it.get() }
            results.forEachIndexed { i, r ->
                assertEquals(ExecResult(0, "worker-${i + 1}", ""), r)
            }
            assertTrue("idleCount=${pool.idleCount()} should be <= 2", pool.idleCount() in 1..2)
        } finally {
            exec.shutdownNow()
            pool.closeAll()
        }
    }
}
