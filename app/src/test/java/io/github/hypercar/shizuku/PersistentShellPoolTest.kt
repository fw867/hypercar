package io.github.hypercar.shizuku

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class PersistentShellPoolTest {
    private val wifi = checkNotNull(ShellRead.parse("timeout 2 cmd wifi status"))

    /** No platform shell needed for grant, framing, deadline and concurrency tests. */
    private class Pipe : InputStream() {
        private val chunks = LinkedBlockingQueue<ByteArray>()
        fun send(value: String) { chunks.add(value.toByteArray()) }
        override fun read(): Int = error("expected bulk read")
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            val part = chunks.take()
            if (part.isEmpty()) return -1
            check(part.size <= length)
            part.copyInto(bytes, offset)
            return part.size
        }
        override fun close() { chunks.offer(ByteArray(0)) }
    }

    private class FakeShell(val value: String = "ok") : ShellProcess {
        override val stdout = Pipe()
        override val stderr = Pipe()
        val writes = AtomicInteger()
        val destroyed = AtomicInteger()
        var onWrite: () -> Unit = {}
        var alive = true
        var aliveFailure: IOException? = null
        var exitCode = 0
        override fun isAlive(): Boolean {
            aliveFailure?.let { throw it }
            return alive
        }
        var silent = false
        var trailing = false
        override val stdin = object : OutputStream() {
            override fun write(b: Int) = error("expected a whole script")
            override fun write(b: ByteArray, off: Int, len: Int) {
                val script = String(b, off, len, Charsets.UTF_8)
                val marker = checkNotNull(Regex("__HC_END_[0-9]+_[a-f0-9]+__").find(script)).value
                writes.incrementAndGet()
                onWrite()
                if (silent) return
                stdout.send("$value\n${marker.take(6)}")
                stdout.send("${marker.drop(6)}:")
                stdout.send(if (trailing) "$exitCode\nextra" else "$exitCode\n")
                stderr.send("\n$marker")
                stderr.send("\n")
            }
        }
        override fun destroy() { destroyed.incrementAndGet() }
    }

    private fun PersistentShellPool<Any>.query(owner: Any, budget: Long = 3000) =
        execute(owner, wifi, { budget }) { true }

    @Test fun onlyExplicitReadsCanUseThePool() {
        for (cmd in listOf("cmd wifi status", "timeout 2 cmd wifi status", "cmd wifi list-scan-results",
            "timeout 2 cmd wifi list-scan-results", "am stack list", "dumpsys window 'com.example.player'",
            "dumpsys input | grep -F 'name=a01b com.example.player/'",
            "set -o pipefail; timeout 1 dumpsys telephony.registry | " +
                "grep -E '^[[:space:]]*m(CallState|PreciseCallState)=' | sed -n '1,17p'")) {
            assertEquals(cmd, cmd, ShellRead.parse(cmd)?.command)
        }
        for (cmd in listOf("cmd wifi status\ncmd wifi start-scan", "cmd wifi start-scan",
            "timeout 2 cmd wifi start-scan", "cmd wifi set-wifi-enabled enabled", "cmd wifi status > file",
            "settings put global ucar_night_mode 1", "exec timeout 4 settings delete global ucar_night_mode",
            "am stack list; am start -n pkg/.Main", "dumpsys window 'com.example' &",
            "dumpsys input | grep -F 'name=abc pkg/' | other", "unrecognized")) {
            assertNull(cmd, ShellRead.parse(cmd))
        }
        for (cmd in listOf("am start -n pkg/.Main", "am task resize 5 0 0 400 200",
            "input -d 3 tap 50 50", "wm set-ignore-orientation-request -d 5 true")) {
            assertTrue(cmd, ShellDeadline.requiresAdmission(cmd))
            assertNull(cmd, ShellRead.parse(cmd))
        }
    }

    @Test(timeout = 10000) fun idleSessionIsReusedButEachCommandChecksPermission() {
        var owner: Any? = Any()
        var granted = true
        val spawned = mutableListOf<FakeShell>()
        val pool = PersistentShellPool({ owner }, { granted }) { FakeShell().also { spawned.add(it) } }
        try {
            val grant = checkNotNull(owner)
            repeat(12) { assertEquals(ExecResult(0, "ok", ""), pool.query(grant)) }
            granted = false
            assertFalse(pool.query(grant).ok)
            assertEquals(12, spawned.single().writes.get())
            assertEquals(1, spawned.single().destroyed.get())
        } finally { owner = null; pool.retireStale() }
    }

    @Test(timeout = 10000) fun sameBinderRegrantAndLateDeathNeverRetireTheReplacement() {
        val binder = Any()
        val first = ShizukuAuthorization.Grant(binder, 1)
        val second = ShizukuAuthorization.Grant(binder, 2)
        val third = ShizukuAuthorization.Grant(Any(), 3)
        var live: Any? = first
        val spawned = mutableListOf<FakeShell>()
        val cleanup = mutableListOf<Runnable>()
        val pool = PersistentShellPool({ live }, { true }, cleanup = Executor { cleanup.add(it) }) {
            FakeShell().also { spawned.add(it) }
        }
        try {
            assertTrue(pool.query(first).ok)
            live = second
            assertTrue(pool.query(second).ok)
            live = third
            assertTrue(pool.query(third).ok)
            assertEquals(2, cleanup.size)
            cleanup.asReversed().forEach { it.run() }
            cleanup.clear()
            pool.retireStale() // Old broker death callback delivered after the new query.
            assertTrue(cleanup.isEmpty())
            assertFalse(pool.query(second).ok)
            assertTrue(pool.query(third).ok)
            assertEquals(listOf(1, 1, 0), spawned.map { it.destroyed.get() })
            assertEquals(2, spawned.last().writes.get())
        } finally {
            live = null
            pool.retireStale()
            cleanup.forEach { it.run() }
        }
    }

    @Test(timeout = 10000) fun expiryDuringPermissionCheckDoesNotDispatchAndLateReadCannotPublish() {
        val grant = Any()
        var live: Any? = grant
        val expired = FakeShell()
        val shell = FakeShell("old")
        var budget = 3_000L
        var joinCurrent = true
        var expire = true
        val pool = PersistentShellPool({ live }, { if (expire) budget = 0; true }) {
            if (expire) expired else shell
        }
        try {
            assertFalse(pool.execute(grant, wifi, { budget }) { joinCurrent }.ok)
            assertEquals(0, expired.writes.get())
            assertEquals(1, expired.destroyed.get())
            expire = false
            budget = 3_000L
            shell.onWrite = { joinCurrent = false }
            val late = pool.execute(grant, wifi, { budget }) { joinCurrent }
            assertFalse(late.ok)
            assertEquals("", late.out)
            assertEquals(1, shell.writes.get())
            assertEquals(1, shell.destroyed.get())
        } finally { live = null; pool.retireStale() }
    }

    @Test(timeout = 10000) fun revokedDuringSpawnOrReadingCannotDispatchOrReturnAnOldSsid() {
        val first = Any()
        val second = Any()
        var live: Any? = first
        val duringSpawn = FakeShell()
        val duringRead = FakeShell("old")
        val pool = PersistentShellPool({ live }, { true }) { grant ->
            if (grant === first) duringSpawn.also { live = second }
            else duringRead.also { it.onWrite = { live = null } }
        }
        assertFalse(pool.query(first).ok)
        assertEquals(0, duringSpawn.writes.get())
        assertEquals(1, duringSpawn.destroyed.get())
        val reply = pool.query(second)
        assertFalse(reply.ok)
        assertEquals("", reply.out)
        assertEquals(1, duringRead.destroyed.get())
    }

    @Test(timeout = 10000) fun onlyReplaceADeadPipeBeforeWritingAndShareTheOriginalBudget() {
        var live: Any? = Any()
        val grant = checkNotNull(live)
        val count = AtomicInteger()
        val old = FakeShell()
        val next = FakeShell("fresh")
        val pool = PersistentShellPool({ live }, { true }) {
            if (count.incrementAndGet() == 1) old else next
        }
        try {
            assertTrue(pool.query(grant).ok)
            old.alive = false
            assertEquals("fresh", pool.query(grant).out)
            assertEquals(1, old.writes.get())
            assertEquals(1, next.writes.get())
            assertEquals(2, count.get())
            assertEquals(1, old.destroyed.get())
            var budget = 3_000L
            next.onWrite = { budget = 0; throw IOException("expired") }
            assertFalse(pool.execute(grant, wifi, { budget }) { true }.ok)
            assertEquals(2, count.get())
        } finally { live = null; pool.retireStale() }
    }

    @Test(timeout = 10000) fun deadBinderDuringIdleCheckReplacesOnlyTheUnwrittenPipe() {
        var live: Any? = Any()
        val grant = checkNotNull(live)
        val shells = mutableListOf<FakeShell>()
        val pool = PersistentShellPool({ live }, { true }, maxSessions = 1) {
            FakeShell("shell-${shells.size}").also { shells.add(it) }
        }
        try {
            assertEquals("shell-0", pool.query(grant).out)
            shells.single().aliveFailure = IOException("dead remote process")
            assertEquals("shell-1", pool.query(grant).out)
            assertEquals("shell-1", pool.query(grant).out)
            assertEquals(listOf(1, 2), shells.map { it.writes.get() })
            assertEquals(listOf(1, 0), shells.map { it.destroyed.get() })
        } finally { live = null; pool.retireStale() }
    }

    @Test(timeout = 10000) fun lostReplyAfterDispatchNeverReplaysEvenOnCachedPipe() {
        val grant = Any()
        val cached = FakeShell()
        val replacement = FakeShell()
        val count = AtomicInteger()
        val pool = PersistentShellPool<Any>({ grant }, { true }) {
            if (count.incrementAndGet() == 1) cached else replacement
        }
        assertTrue(pool.query(grant).ok)
        cached.onWrite = { throw IOException("disconnected") }
        assertFalse(pool.query(grant).ok)
        assertEquals(1, count.get())
        assertEquals(2, cached.writes.get())
        assertEquals(1, cached.destroyed.get())
        assertEquals(0, replacement.writes.get())
        replacement.exitCode = 124
        val expired = pool.query(grant)
        assertEquals(124, expired.code)
        assertEquals("", expired.out)
        assertEquals(2, count.get())
        assertEquals(1, replacement.writes.get())
        assertEquals(1, replacement.destroyed.get())
    }

    @Test(timeout = 10000) fun brokenStderrRetiresSessionEvenIfStdoutNeverFinishes() {
        val grant = Any()
        var live: Any? = grant
        val broken = FakeShell().apply {
            silent = true
            onWrite = { stderr.close() }
        }
        val replacement = FakeShell("new")
        val spawns = AtomicInteger()
        val pool = PersistentShellPool({ live }, { true }, maxSessions = 1) {
            if (spawns.getAndIncrement() == 0) broken else replacement
        }
        try {
            val result = pool.query(grant, 3000)
            assertFalse(result.ok)
            assertEquals("命令管道已关闭", result.err)
            assertEquals(1, broken.writes.get())
            assertEquals(1, broken.destroyed.get())
            assertEquals(0, replacement.writes.get())
            assertEquals("new", pool.query(grant).out)
        } finally { live = null; pool.retireStale() }
    }

    @Test(timeout = 10000) fun timedOutAndContaminatedPipesAreDiscardedWithoutReplay() {
        var live: Any? = Any()
        val grant = checkNotNull(live)
        val spawned = mutableListOf<FakeShell>()
        val pool = PersistentShellPool({ live }, { true }) {
            FakeShell("reply-${spawned.size}").also { it.trailing = spawned.size == 1; spawned.add(it) }
        }
        try {
            assertTrue(pool.query(grant).ok)
            spawned.single().silent = true
            assertFalse(pool.query(grant, 100).ok)
            assertEquals(1, spawned.single().destroyed.get())
            assertEquals("reply-1", pool.query(grant).out)
            assertEquals(1, spawned[1].destroyed.get())
            assertEquals("reply-2", pool.query(grant).out)
        } finally { live = null; pool.retireStale() }
    }

    @Test(timeout = 10000) fun stuckCreationAndLateReleaseCannotConsumeOrExpandTheNewPool() {
        val first = Any()
        val second = Any()
        val live = AtomicReference<Any?>(first)
        val old = FakeShell()
        val oldStarted = CountDownLatch(1)
        val finishOld = CountDownLatch(1)
        val writing = CountDownLatch(1)
        val finishNew = CountDownLatch(1)
        val created = AtomicInteger()
        val pool = PersistentShellPool(live::get, { true }, maxSessions = 1) { grant ->
            if (grant === first) {
                oldStarted.countDown()
                check(finishOld.await(6, TimeUnit.SECONDS))
                old
            } else {
                created.incrementAndGet()
                FakeShell("new").also { shell ->
                    shell.onWrite = { writing.countDown(); check(finishNew.await(6, TimeUnit.SECONDS)) }
                }
            }
        }
        val threads = Executors.newFixedThreadPool(2)
        try {
            val stale = threads.submit<ExecResult> { pool.query(first) }
            assertTrue(oldStarted.await(2, TimeUnit.SECONDS))
            live.set(second)
            val fresh = threads.submit<ExecResult> { pool.query(second) }
            assertTrue(writing.await(2, TimeUnit.SECONDS))
            finishOld.countDown()
            assertFalse(stale.get(2, TimeUnit.SECONDS).ok)
            assertEquals(0, old.writes.get())
            assertEquals(1, old.destroyed.get())
            pool.retireStale()
            assertFalse(pool.query(second, 50).ok)
            assertEquals(1, created.get())
            finishNew.countDown()
            assertEquals("new", fresh.get(2, TimeUnit.SECONDS).out)
            assertTrue(pool.query(second).ok)
            assertEquals(1, created.get())
        } finally {
            finishOld.countDown()
            finishNew.countDown()
            live.set(null)
            pool.retireStale()
            threads.shutdownNow()
        }
    }

    @Test(timeout = 10000) fun cancellationDuringPipeSetupClosesOnlyTheInFlightProcess() {
        val owner = Any()
        val live = AtomicReference<Any?>(owner)
        val lease = ShellReadLease()
        val opened = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val shell = FakeShell()
        val pool = PersistentShellPool(live::get, { true }) {
            object : ShellProcess by shell {
                override fun openPipes(current: () -> Boolean) {
                    opened.countDown()
                    check(finish.await(5, TimeUnit.SECONDS))
                    assertFalse(current())
                }
            }
        }
        val thread = Executors.newSingleThreadExecutor()
        try {
            val late = thread.submit<ExecResult> {
                pool.execute(owner, wifi, { 3000L }, lease) { true }
            }
            assertTrue(opened.await(2, TimeUnit.SECONDS))
            lease.cancel()
            assertEquals(1, shell.destroyed.get())
            finish.countDown()
            assertFalse(late.get(2, TimeUnit.SECONDS).ok)
            assertEquals(0, shell.writes.get())
            assertEquals(1, shell.destroyed.get())
        } finally {
            finish.countDown()
            thread.shutdownNow()
            live.set(null)
            pool.retireStale()
        }
    }

    @Test(timeout = 10000) fun lateCallerCancellationCannotCloseReusedSession() {
        val owner = Any()
        val live = AtomicReference<Any?>(owner)
        val first = ShellReadLease()
        val shell = FakeShell()
        val pool = PersistentShellPool(live::get, { true }, maxSessions = 1) { shell }
        try {
            assertTrue(pool.execute(owner, wifi, { 3000L }, first) { true }.ok)
            shell.onWrite = first::cancel
            assertTrue(pool.query(owner).ok)
            assertEquals(2, shell.writes.get())
            assertEquals(0, shell.destroyed.get())
        } finally {
            live.set(null)
            pool.retireStale()
        }
        assertEquals(1, shell.destroyed.get())
    }

    @Test(timeout = 10000) fun failureOpeningPipesReleasesTheProcessAndPoolSlot() {
        val owner = Any()
        val live = AtomicReference<Any?>(owner)
        val broken = FakeShell()
        val created = AtomicInteger()
        val pool = PersistentShellPool(live::get, { true }, maxSessions = 1,
            cleanup = Executor { throw java.util.concurrent.RejectedExecutionException() }) {
            if (created.incrementAndGet() == 1) object : ShellProcess by broken {
                override val stderr: InputStream get() = throw IOException("unavailable")
            } else FakeShell()
        }
        try {
            try {
                pool.query(owner)
                fail("unavailable pipe should fail setup")
            } catch (_: IOException) {
                assertEquals(1, broken.destroyed.get())
            }
            assertTrue(pool.query(owner).ok)
        } finally {
            live.set(null)
            pool.retireStale()
        }
    }

    @Test(timeout = 10000) fun cancelledWaiterLeavesAFullPoolWithoutTakingAnActiveSession() {
        val owner = Any()
        val live = AtomicReference<Any?>(owner)
        val waiting = CountDownLatch(1)
        val active = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val lease = ShellReadLease()
        val shell = FakeShell()
        shell.onWrite = { active.countDown(); check(finish.await(6, TimeUnit.SECONDS)) }
        val pool = PersistentShellPool(live::get, { true }, maxSessions = 1) { shell }
        val threads = Executors.newFixedThreadPool(2)
        try {
            val first = threads.submit<ExecResult> { pool.query(owner, 6000) }
            assertTrue(active.await(2, TimeUnit.SECONDS))
            val second = threads.submit<ExecResult> {
                pool.execute(owner, wifi, { 6000L }, lease) { waiting.countDown(); true }
            }
            assertTrue(waiting.await(2, TimeUnit.SECONDS))
            lease.cancel()
            assertFalse(second.get(2, TimeUnit.SECONDS).ok)
            assertEquals(0, shell.destroyed.get())
            assertEquals(1, shell.writes.get())
            finish.countDown()
            assertTrue(first.get(2, TimeUnit.SECONDS).ok)
        } finally {
            finish.countDown()
            live.set(null)
            pool.retireStale()
            threads.shutdownNow()
        }
    }

    @Test(timeout = 10000) fun poolBoundIncludesBlockedSpawnAndActiveReads() {
        val owner = Any()
        val live = AtomicReference<Any?>(owner)
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val count = AtomicInteger()
        val pool = PersistentShellPool(live::get, { true }, maxSessions = 2) {
            val shell = FakeShell()
            val block = { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
            if (count.incrementAndGet() == 1) block() else shell.onWrite = block
            shell
        }
        val threads = Executors.newFixedThreadPool(2)
        try {
            val queries = List(2) { threads.submit<ExecResult> { pool.query(owner) } }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertFalse(pool.query(owner, 50).ok)
            assertEquals(2, count.get())
            release.countDown()
            queries.forEach { assertTrue(it.get(3, TimeUnit.SECONDS).ok) }
            assertTrue(pool.query(owner).ok)
            assertEquals(2, count.get())
        } finally {
            release.countDown()
            threads.shutdownNow()
            live.set(null)
            pool.retireStale()
        }
    }

    // Exercise the real shell grammar on Linux CI and Git for Windows. No Android
    // services are used. The portable pipe tests above run even without a POSIX shell.
    @Test(timeout = 15000) fun realShellKeepsSubshellsIsolatedAndDrainsBothPipes() {
        val windows = File.separatorChar == '\\'
        val dir = if (windows) {
            val git = System.getenv("PATH").orEmpty().split(File.pathSeparator)
                .map { File(it, "git.exe") }.firstOrNull { it.isFile }
            val bin = git?.parentFile?.parentFile?.resolve("usr/bin")
            assumeTrue("Git Bash unavailable", bin != null && bin.resolve("sh.exe").isFile &&
                bin.resolve("timeout.exe").isFile)
            checkNotNull(bin)
        } else File("/bin")
        val sh = dir.resolve(if (windows) "sh.exe" else "sh")
        assumeTrue("POSIX shell unavailable", sh.isFile)
        // Windows can pass both Path and PATH to MSYS. Set the search order inside
        // Git Bash so the session uses GNU timeout instead of System32/timeout.exe.
        val proc = if (windows) {
            ProcessBuilder(sh.absolutePath, "-c", "export PATH=/usr/bin:\$PATH; exec /usr/bin/sh").start()
        } else ProcessBuilder(sh.absolutePath).start()
        val session = PersistentShellSession(object : ShellProcess {
            override val stdin = proc.outputStream
            override val stdout = proc.inputStream
            override val stderr = proc.errorStream
            override fun isAlive() = proc.isAlive
            override fun destroy() { proc.destroyForcibly() }
        })
        try {
            session.connect { true }
            fun execute(cmd: String) = session.run(cmd, 5000).result
            assertEquals(ExecResult(42, "out", "err"), execute("printf out; printf err >&2; exit 42"))
            assertEquals("O'Brien", execute("printf %s " + shellQuote("O'Brien")).out)
            assertEquals("", execute("cat").out)
            val both = execute("i=0; line='0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef'; " +
                "while [ \$i -lt 2048 ]; do printf '%s\\n' \"\$line\"; printf '%s\\n' \"\$line\" >&2; i=\$((i+1)); done")
            assertTrue(both.ok)
            assertTrue(both.out.length > 100_000)
            assertEquals(both.out, both.err)
            assertEquals(ExecResult(0, "after", ""), execute("exec echo after"))
        } finally { session.close() }
    }
}
