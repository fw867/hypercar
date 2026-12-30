package io.github.hypercar.shizuku

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/** Only these complete, foreground, read-only commands may share pipes. */
internal class ShellRead private constructor(val command: String) {
    companion object {
        private val window = Regex("""dumpsys window '[a-zA-Z0-9_.]+'""")
        private val input = Regex("""dumpsys input \| grep -F 'name=[a-fA-F0-9]+ [a-zA-Z0-9_.]+/'""")
        private val fixed = setOf(
            "cmd wifi status", "timeout 2 cmd wifi status",
            "cmd wifi list-scan-results", "timeout 2 cmd wifi list-scan-results",
            "am stack list", "timeout 2 dumpsys window windows", "timeout 2 dumpsys activity -a activities",
            "dumpsys activity activities | grep -E '^(Display #|[[:space:]]*(topResumedActivity=|mResumedActivity:))'",
            "set -o pipefail; timeout 1 dumpsys telephony.registry | " +
                "grep -E '^[[:space:]]*m(CallState|PreciseCallState)=' | sed -n '1,17p'",
        )

        fun parse(command: String): ShellRead? =
            if (command in fixed || window.matches(command) || input.matches(command)) ShellRead(command) else null
    }
}

internal interface ShellProcess {
    val stdin: OutputStream
    val stdout: InputStream
    val stderr: InputStream
    fun openPipes(current: () -> Boolean) {}
    fun closePipes() {
        runCatching { stdin.close() }
        runCatching { stdout.close() }
        runCatching { stderr.close() }
    }
    fun isAlive(): Boolean
    fun destroy()
}

/** One caller's cancellation can only close its own lease, never the next borrower. */
internal class ShellReadLease {
    @Volatile var cancelled = false
        private set
    private var held: PersistentShellSession? = null

    @Synchronized fun attach(session: PersistentShellSession): Boolean {
        if (cancelled) return false
        held = session
        return true
    }

    @Synchronized fun detach(): Boolean {
        held = null
        return !cancelled
    }

    fun cancel() {
        val session = synchronized(this) {
            cancelled = true
            held.also { held = null }
        }
        session?.close()
    }
}

/**
 * Adapted from HyperCar #642. An owner is one continuous authorization grant, not just a Binder.
 * One slot per in-flight query, including shell creation. Never do process IPC under lock.
 */
internal class PersistentShellPool<Owner : Any>(
    private val current: () -> Owner?,
    private val verify: (Owner) -> Boolean,
    private val maxSessions: Int = 4,
    private val cleanup: Executor = Executor { it.run() },
    private val spawn: (Owner) -> ShellProcess,
) {
    init { require(maxSessions > 0) }

    private class Group<Owner : Any>(val owner: Owner, limit: Int) {
        val slots = Semaphore(limit, true)
        val sessions = mutableSetOf<PersistentShellSession>()
        val idle = ArrayDeque<PersistentShellSession>()
    }

    private val lock = Any()
    @Volatile private var active: Group<Owner>? = null

    // A delayed death notification must consult the live grant. Detach the old group
    // before cleanup, including any permits held by a still-blocked newProcess call.
    private fun groupFor(request: Owner?): Group<Owner>? {
        var retired: Group<Owner>? = null
        val group = synchronized(lock) {
            val live = current()
            if (active?.owner !== live) {
                retired = active
                active = null
            }
            if (request == null || live !== request) null
            else active ?: Group(request, maxSessions).also { active = it }
        }
        retired?.let { old ->
            // Wake old waiters. Each returns its permit only to this retired group.
            old.slots.release()
            old.sessions.forEach { it.close() }
        }
        return group
    }

    fun retireStale() { groupFor(null) }

    fun execute(owner: Owner, read: ShellRead, remaining: () -> Long,
                lease: ShellReadLease = ShellReadLease(), canRead: () -> Boolean): ExecResult {
        fun rejected() = ExecResult(-1, "", if (remaining() <= 0) "命令超时" else "查询请求已失效")
        if (lease.cancelled || remaining() <= 0 || current() !== owner || !canRead()) return rejected()
        val group = groupFor(owner) ?: return rejected()
        fun valid() = !lease.cancelled && active === group && remaining() > 0 && current() === owner
        fun stillCurrent() = valid() && canRead() && valid()
        // A cancelled waiter must give its worker back even when every slot is
        // stuck in Binder. Use the original deadline, including time spent queued.
        val waitStart = System.nanoTime()
        val budget = remaining()
        while (true) {
            if (!valid()) return rejected()
            val left = minOf(remaining(), budget - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - waitStart))
            if (left <= 0) return ExecResult(-1, "", "命令超时")
            if (group.slots.tryAcquire(minOf(left, 100L), TimeUnit.MILLISECONDS)) break
        }
        var session: PersistentShellSession? = null
        var reusable = false
        try {
            // Cancellation while waiting for a slot must not create a remote process.
            if (!stillCurrent()) return rejected()
            val cached = synchronized(lock) { if (active === group) group.idle.pollFirst() else null }
            session = cached
            if (cached != null && !lease.attach(cached)) return rejected()
            // Only replace a known dead shell BEFORE writing. Broken pipes, EOF and
            // missing markers cannot prove whether the command already ran.
            if (cached != null && !cached.isAlive()) {
                synchronized(lock) { if (active === group) group.sessions.remove(cached) }
                cached.close()
                session = null
                if (!lease.detach()) return rejected()
            }
            val leased = session ?: run {
                if (!stillCurrent()) return rejected()
                val created = PersistentShellSession(spawn(owner), cleanup)
                session = created
                synchronized(lock) { if (active === group) group.sessions.add(created) }
                if (!lease.attach(created) || !valid()) return rejected()
                created.connect(::valid)
                created
            }
            // Permission IPC may finish after a regrant on exactly the same Binder.
            if (!valid() || !verify(owner) || !valid()) return rejected()
            val outcome = leased.run(read.command, remaining(), ::stillCurrent)
            if (!stillCurrent()) return rejected()
            reusable = outcome.reusable
            return outcome.result
        } finally {
            try {
                val completed = lease.detach()
                session?.let { leased ->
                    val keep = synchronized(lock) {
                        if (active !== group) false
                        else if (completed && reusable && current() === owner) {
                            group.idle.addFirst(leased)
                            true
                        } else {
                            group.sessions.remove(leased)
                            false
                        }
                    }
                    if (!keep) leased.close()
                }
            } finally {
                group.slots.release()
            }
        }
    }
}

internal data class SessionRunOutcome(val result: ExecResult, val reusable: Boolean = false)

/** One command at a time, with independent drains for both Shizuku pipes. */
internal class PersistentShellSession(
    private val process: ShellProcess,
    private val cleanup: Executor = Executor { it.run() },
) {
    private val closed = AtomicBoolean(false)
    private val readers = Executors.newFixedThreadPool(2) { action ->
        Thread(action, "HyperCar-shell-pipe").apply { isDaemon = true }
    }
    private lateinit var stdout: StreamMarkerReader
    private lateinit var stderr: StreamMarkerReader
    private val nonce by lazy(LazyThreadSafetyMode.NONE) { randomNonce() }
    private var sequence = 0L

    // Register the lease before any Binder call to open a pipe. If a descriptor
    // arrives after close(), release it locally without another remote destroy.
    fun connect(current: () -> Boolean) {
        try {
            process.openPipes { !closed.get() && current() }
            stdout = StreamMarkerReader(process.stdout)
            stderr = StreamMarkerReader(process.stderr)
        } finally {
            if (closed.get()) process.closePipes()
        }
    }

    // A dead Binder can throw instead of reporting an exited child. This check is
    // only made on checkout, before a command can have reached the old process.
    fun isAlive(): Boolean {
        if (closed.get()) return false
        return try {
            process.isAlive()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    fun run(command: String, timeoutMs: Long, current: () -> Boolean = { true }): SessionRunOutcome {
        fun timeout() = SessionRunOutcome(ExecResult(-1, "", "命令超时"))
        fun broken() = SessionRunOutcome(ExecResult(-1, "", "命令管道已关闭"))
        if (timeoutMs <= 0) return timeout()
        if (closed.get()) return broken()
        val start = System.nanoTime()
        fun left() = timeoutMs - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        val drains = ExecutorCompletionService<StreamReadResult>(readers)
        fun next(): Future<StreamReadResult> {
            val done = drains.poll(left().coerceAtLeast(0L), TimeUnit.MILLISECONDS) ?: throw TimeoutException()
            // shutdownNow can cancel the queue wrapper before the drain itself runs.
            if (!done.isDone) throw CancellationException()
            return done
        }
        val marker = "__HC_END_${++sequence}_${nonce}__"
        return try {
            val out = drains.submit { stdout.readUntilMarker(marker, true) }
            drains.submit { stderr.readUntilMarker(marker, false) }
            val budget = left().takeIf { it > 0 } ?: return timeout()
            // No child reads the session's stdin. Bound it even if the parent is killed.
            val script = "timeout ${(budget + 999) / 1000} sh -c ${shellQuote(command)} </dev/null\n" +
                "__hc_rc=\$?\nprintf '\\n%s:%d\\n' '$marker' \"\$__hc_rc\"\nprintf '\\n%s\\n' '$marker' >&2\n"
            val bytes = script.toByteArray(Charsets.UTF_8)
            if (!current()) return broken()
            if (left() <= 0 || closed.get()) return timeout()
            process.stdin.write(bytes)
            process.stdin.flush()
            // Fail on either broken drain immediately. Waiting for stdout first
            // can strand a writer blocked on a full or abandoned stderr pipe.
            val first = next()
            val firstResult = first.get()
            val secondResult = next().get()
            val result = if (first === out) firstResult else secondResult
            val errors = if (first === out) secondResult else firstResult
            val code = result.exitCode ?: return broken()
            if (left() <= 0 || closed.get()) return timeout()
            // A partial dumpsys/Wi-Fi reply may look valid even when timeout killed the child.
            if (code == 124 || code >= 128) {
                return SessionRunOutcome(ExecResult(code, "", errors.text.ifBlank { "命令超时或被中止" }))
            }
            SessionRunOutcome(ExecResult(code, result.text, errors.text),
                reusable = !result.hasTrailingBytes && !errors.hasTrailingBytes)
        } catch (_: TimeoutException) {
            timeout()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            timeout()
        } catch (_: IOException) {
            broken()
        } catch (_: RejectedExecutionException) {
            // A permission change closed the session before both drains started.
            broken()
        } catch (_: CancellationException) {
            broken()
        } catch (e: ExecutionException) {
            if (e.cause is IOException) broken() else SessionRunOutcome(ExecResult(-1, "", "命令输出异常"))
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        readers.shutdownNow().forEach { (it as? Future<*>)?.cancel(false) }
        process.closePipes()
        val destroy = Runnable { runCatching { process.destroy() } }
        try {
            cleanup.execute(destroy)
        } catch (_: RejectedExecutionException) {
            destroy.run()
        }
    }

    companion object {
        private val random = SecureRandom()

        private fun randomNonce(): String {
            val bytes = ByteArray(8)
            random.nextBytes(bytes)
            val hex = StringBuilder(16)
            for (b in bytes) {
                hex.append(Character.forDigit((b.toInt() shr 4) and 0xF, 16))
                hex.append(Character.forDigit(b.toInt() and 0xF, 16))
            }
            return hex.toString()
        }
    }
}

private data class StreamReadResult(
    val text: String,
    val exitCode: Int?,
    val hasTrailingBytes: Boolean,
)

private class StreamMarkerReader(private val stream: InputStream) {
    private var acc = ByteArray(DEFAULT_CAPACITY)
    private val chunk = ByteArray(READ_CHUNK_SIZE)
    private var accLen = 0

    fun readUntilMarker(marker: String, parseExitCode: Boolean): StreamReadResult {
        try {
            return read(marker, parseExitCode)
        } finally {
            accLen = 0
            if (acc.size > MAX_RETAINED_CAPACITY) acc = ByteArray(DEFAULT_CAPACITY)
        }
    }

    private fun read(marker: String, parseExitCode: Boolean): StreamReadResult {
        val needle = if (parseExitCode) {
            "\n${marker}:".toByteArray(Charsets.UTF_8)
        } else {
            "\n${marker}\n".toByteArray(Charsets.UTF_8)
        }
        var searchFrom = 0

        while (true) {
            val n = stream.read(chunk)
            if (n <= 0) throw IOException("No data before command marker")
            check(n <= MAX_OUTPUT - accLen) { "Shell output too large" }
            append(chunk, n)
            val idx = indexOfBytes(acc, accLen, needle, searchFrom)
            if (idx < 0) {
                searchFrom = (accLen - (needle.size - 1)).coerceAtLeast(0)
                continue
            }
            val end = idx + needle.size
            if (!parseExitCode) return StreamReadResult(String(acc, 0, idx, Charsets.UTF_8).trim(), null, accLen > end)
            val nl = indexOfByte(acc, accLen, '\n'.code.toByte(), end)
            if (nl < 0) {
                searchFrom = idx
                continue
            }
            val code = String(acc, end, nl - end, Charsets.UTF_8).toIntOrNull()?.takeIf { it in 0..255 }
            return StreamReadResult(String(acc, 0, idx, Charsets.UTF_8).trim(), code, accLen > nl + 1)
        }
    }

    private fun append(src: ByteArray, count: Int) {
        val needed = accLen + count
        if (needed > acc.size) {
            var next = acc.size * 2
            while (next < needed) next *= 2
            acc = acc.copyOf(next)
        }
        System.arraycopy(src, 0, acc, accLen, count)
        accLen = needed
    }

    companion object {
        private const val MAX_OUTPUT = 4 * 1024 * 1024
        private const val DEFAULT_CAPACITY = 8 * 1024
        private const val MAX_RETAINED_CAPACITY = 64 * 1024
        private const val READ_CHUNK_SIZE = 4 * 1024

        private fun indexOfByte(haystack: ByteArray, len: Int, target: Byte, from: Int): Int {
            for (i in from until len) {
                if (haystack[i] == target) return i
            }
            return -1
        }

        private fun indexOfBytes(haystack: ByteArray, len: Int, needle: ByteArray, from: Int): Int {
            val nLen = needle.size
            if (nLen == 0) return from
            val maxStart = len - nLen
            if (maxStart < from) return -1
            val first = needle[0]
            var i = from
            while (i <= maxStart) {
                if (haystack[i] == first) {
                    var j = 1
                    while (j < nLen && haystack[i + j] == needle[j]) j++
                    if (j == nLen) return i
                }
                i++
            }
            return -1
        }
    }
}
