package io.github.hypercar.shizuku

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Minimal process abstraction so [PersistentShellPool] can run on Shizuku or plain JVM `sh` in tests. */
internal interface ShellProcess {
    val stdin: OutputStream
    val stdout: InputStream
    val stderr: InputStream
    fun isAlive(): Boolean
    fun destroy()
}

/**
 * Bounded pool of long-lived `sh` sessions keyed by the current Shizuku Binder owner.
 *
 * Shizuku 13.x `RemoteProcessHolder` registers a `DeathRecipient` on the client's application Binder
 * for every `IShizukuService.newProcess()` call without ever calling `unlinkToDeath()`, leaking
 * ~8.5 KB of server heap per call until `shizuku_server` hits OOM. Reusing a small pool of
 * persistent `sh` sessions reduces `newProcess()` calls from tens of thousands per day to a few
 * per broker lifecycle while preserving stdout/stderr isolation, exact exit codes, timeouts, and
 * at-most-once admission semantics.
 */
internal class PersistentShellPool<Owner : Any>(
    private val maxIdle: Int = 4,
    private val spawn: (Owner) -> ShellProcess,
) {
    private val lock = Any()
    private var currentOwner: Owner? = null
    private val idle = ArrayDeque<PersistentShellSession>()

    fun execute(
        owner: Owner,
        command: String,
        remaining: () -> Long,
        canStart: (() -> Boolean)? = null,
        sendPermit: ((OutputStream) -> ExecResult?)? = null,
        exitGraceMs: Long = ShellDeadline.EXIT_GRACE_MS,
    ): ExecResult {
        if (canStart?.invoke() == false) return ExecResult(-1, "", "启动请求已失效")

        var attempt = 0
        while (true) {
            attempt++
            val (session, reused) = acquire(owner)
            if (canStart?.invoke() == false) {
                release(owner, session, healthy = true)
                return ExecResult(-1, "", "启动请求已失效")
            }

            // For admission-gated commands, verify the reused session is still alive BEFORE
            // committing the single-use permit, because we must never retry after admission.
            if (reused && !session.isAlive()) {
                session.close()
                if (attempt == 1) continue
                return ExecResult(-1, "", "命令执行失败：shell 会话已退出")
            }

            var budgetSec: Long? = null
            if (sendPermit != null) {
                val permitBuf = ByteArrayOutputStream(16)
                val rejected = try {
                    sendPermit(permitBuf)
                } catch (t: Throwable) {
                    // Untouched session remains clean; propagate so ShellDeadline.effect handles unconfirmed state.
                    release(owner, session, healthy = true)
                    throw t
                }
                if (rejected != null) {
                    release(owner, session, healthy = true)
                    return rejected
                }
                budgetSec = permitBuf.toByteArray().decodeToString().trim().toLongOrNull()?.takeIf { it > 0 }
                    ?: run {
                        release(owner, session, healthy = true)
                        return ExecResult(-1, "", "命令超时")
                    }
            }

            val waitMs = remaining().coerceAtLeast(0) + if (sendPermit == null) 0 else exitGraceMs
            val outcome = session.run(command, waitMs, budgetSec)
            if (outcome.reusable) {
                release(owner, session, healthy = true)
                return outcome.result
            }

            session.close()
            // Only retry once when a reused idle session died immediately on a non-admitted command.
            if (reused && sendPermit == null && outcome.retryable && attempt == 1 &&
                canStart?.invoke() != false && remaining() > 0) {
                continue
            }
            return outcome.result
        }
    }

    fun closeAll() {
        val toClose = synchronized(lock) {
            currentOwner = null
            idle.toList().also { idle.clear() }
        }
        toClose.forEach { it.close() }
    }

    internal fun idleCount(): Int = synchronized(lock) { idle.size }

    private fun acquire(owner: Owner): Pair<PersistentShellSession, Boolean> {
        val stale: List<PersistentShellSession>
        val existing: PersistentShellSession?
        synchronized(lock) {
            if (currentOwner !== owner) {
                stale = idle.toList()
                idle.clear()
                currentOwner = owner
                existing = null
            } else {
                stale = emptyList()
                existing = if (idle.isEmpty()) null else idle.removeFirst()
            }
        }
        stale.forEach { it.close() }
        if (existing != null) return existing to true
        // Spawn outside the lock so a stalled Binder call cannot block other workers.
        return PersistentShellSession(spawn(owner)) to false
    }

    private fun release(owner: Owner, session: PersistentShellSession, healthy: Boolean) {
        val keep = healthy && session.isHealthy && synchronized(lock) {
            if (currentOwner === owner && idle.size < maxIdle) {
                idle.addFirst(session)
                true
            } else {
                false
            }
        }
        if (!keep) session.close()
    }
}

internal data class SessionRunOutcome(
    val result: ExecResult,
    val reusable: Boolean,
    val retryable: Boolean = false,
)

/**
 * Single long-lived `sh` session executing each command inside an isolated `sh -c '...' </dev/null`
 * subshell and framing stdout/stderr completion with unique per-command markers.
 */
internal class PersistentShellSession(
    private val process: ShellProcess,
) {
    private val closed = AtomicBoolean(false)
    private val seq = AtomicLong(0)
    private val nonce: String = randomNonce()
    private val stdoutReader = StreamMarkerReader(process.stdout, "HyperCar-shell-out")
    private val stderrReader = StreamMarkerReader(process.stderr, "HyperCar-shell-err")

    val isHealthy: Boolean get() = !closed.get() && !stdoutReader.isClosed && !stderrReader.isClosed

    fun isAlive(): Boolean = isHealthy && runCatching { process.isAlive() }.getOrDefault(false)

    fun run(command: String, timeoutMs: Long, budgetSec: Long? = null): SessionRunOutcome {
        if (!isHealthy) {
            return SessionRunOutcome(ExecResult(-1, "", "命令执行失败：shell 会话已关闭"), reusable = false, retryable = true)
        }
        if (timeoutMs <= 0) {
            return SessionRunOutcome(ExecResult(-1, "", "命令超时"), reusable = true)
        }

        val marker = "__HC_END_${seq.incrementAndGet()}_${nonce}__"
        val script = buildScript(command, marker, budgetSec)
        val start = System.nanoTime()
        fun left() = timeoutMs - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)

        val outFuture = stdoutReader.begin(marker, parseExitCode = true)
        val errFuture = stderrReader.begin(marker, parseExitCode = false)

        try {
            process.stdin.write(script.toByteArray(Charsets.UTF_8))
            process.stdin.flush()
        } catch (e: IOException) {
            return SessionRunOutcome(
                ExecResult(-1, "", "命令执行失败：${e.message ?: "stdin 写入失败"}"),
                reusable = false,
                retryable = true,
            )
        }

        return try {
            val outWait = left()
            if (outWait <= 0) {
                return timeoutOutcome()
            }
            val outRes = outFuture.get(outWait, TimeUnit.MILLISECONDS)
            val errWait = left()
            if (errWait <= 0) {
                return timeoutOutcome(outRes.text)
            }
            val errRes = errFuture.get(errWait, TimeUnit.MILLISECONDS)
            val code = outRes.exitCode
                ?: return SessionRunOutcome(ExecResult(-1, outRes.text, "命令执行失败：无法解析退出码 ${errRes.text}".trim()), reusable = false)
            val clean = !outRes.hasTrailingBytes && !errRes.hasTrailingBytes
            SessionRunOutcome(ExecResult(code, outRes.text, errRes.text), reusable = clean)
        } catch (_: TimeoutException) {
            timeoutOutcome()
        } catch (e: ExecutionException) {
            val cause = e.cause ?: e
            val partialOut = stdoutReader.snapshotText()
            val partialErr = stderrReader.snapshotText()
            val retryable = partialOut.isEmpty() && partialErr.isEmpty() && cause is IOException
            val reason = "管道读取失败：${cause.message ?: cause.javaClass.simpleName}"
            SessionRunOutcome(
                ExecResult(-1, partialOut, "$reason $partialErr".trim()),
                reusable = false,
                retryable = retryable,
            )
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            timeoutOutcome()
        }
    }

    private fun timeoutOutcome(capturedOut: String? = null): SessionRunOutcome {
        val outText = capturedOut ?: stdoutReader.snapshotText()
        val errText = stderrReader.snapshotText()
        return SessionRunOutcome(
            ExecResult(-1, outText, "命令超时 $errText".trim()),
            reusable = false,
        )
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { process.stdin.close() }
        runCatching { process.destroy() }
        stdoutReader.close()
        stderrReader.close()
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

        internal fun buildScript(command: String, marker: String, budgetSec: Long? = null): String {
            val quoted = shellQuote(command)
            val invocation = if (budgetSec != null) {
                "timeout $budgetSec sh -c $quoted </dev/null"
            } else {
                "sh -c $quoted </dev/null"
            }
            return "$invocation\n__hc_rc=\$?\nprintf '\\n%s:%d\\n' '$marker' \"\$__hc_rc\"\nprintf '\\n%s\\n' '$marker' >&2\n"
        }
    }
}

private data class StreamReadResult(
    val text: String,
    val exitCode: Int?,
    val hasTrailingBytes: Boolean,
)

/**
 * Long-lived single-thread reader for one pipe (stdout or stderr) of a [PersistentShellSession].
 * Scans incrementally in O(N) time for `\n<marker>:<rc>\n` (stdout) or `\n<marker>\n` (stderr).
 */
private class StreamMarkerReader(
    private val stream: InputStream,
    threadName: String,
) {
    private class Request(
        val marker: String,
        val parseExitCode: Boolean,
        val future: CompletableFuture<StreamReadResult> = CompletableFuture(),
    )

    private val queue = LinkedBlockingQueue<Request>()
    private val closed = AtomicBoolean(false)
    private val accLock = Any()
    private var acc = ByteArray(DEFAULT_CAPACITY)
    private var accLen = 0
    @Volatile private var activeRequest: Request? = null

    val isClosed: Boolean get() = closed.get()

    private val worker = Thread({ readLoop() }, threadName).apply {
        isDaemon = true
        start()
    }

    fun begin(marker: String, parseExitCode: Boolean): CompletableFuture<StreamReadResult> {
        val req = Request(marker, parseExitCode)
        if (closed.get()) {
            req.future.completeExceptionally(IOException("stream closed"))
            return req.future
        }
        queue.put(req)
        return req.future
    }

    fun snapshotText(): String = synchronized(accLock) {
        if (accLen == 0) "" else String(acc, 0, accLen, Charsets.UTF_8).trim()
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { stream.close() }
        worker.interrupt()
        activeRequest?.future?.completeExceptionally(IOException("stream closed"))
        while (true) {
            val queued = queue.poll() ?: break
            queued.future.completeExceptionally(IOException("stream closed"))
        }
    }

    private fun readLoop() {
        val chunk = ByteArray(READ_CHUNK_SIZE)
        try {
            while (!closed.get()) {
                val req = try {
                    queue.take()
                } catch (_: InterruptedException) {
                    break
                }
                activeRequest = req
                try {
                    val result = readUntilMarker(req, chunk)
                    req.future.complete(result)
                } catch (e: Throwable) {
                    req.future.completeExceptionally(e)
                    closed.set(true)
                    break
                } finally {
                    activeRequest = null
                }
            }
        } finally {
            closed.set(true)
            runCatching { stream.close() }
            while (true) {
                val queued = queue.poll() ?: break
                queued.future.completeExceptionally(IOException("stream closed"))
            }
        }
    }

    private fun readUntilMarker(req: Request, chunk: ByteArray): StreamReadResult {
        val needle = if (req.parseExitCode) {
            "\n${req.marker}:".toByteArray(Charsets.UTF_8)
        } else {
            "\n${req.marker}\n".toByteArray(Charsets.UTF_8)
        }
        synchronized(accLock) {
            if (acc.size > MAX_RETAINED_CAPACITY) {
                acc = ByteArray(DEFAULT_CAPACITY)
            }
            accLen = 0
        }
        var searchFrom = 0

        while (true) {
            val n = stream.read(chunk)
            if (n < 0) throw IOException("EOF before command marker")
            if (n == 0) continue

            val matched = synchronized(accLock) {
                appendLocked(chunk, n)
                val idx = indexOfBytes(acc, accLen, needle, searchFrom)
                if (idx < 0) {
                    searchFrom = (accLen - (needle.size - 1)).coerceAtLeast(0)
                    null
                } else if (req.parseExitCode) {
                    val codeStart = idx + needle.size
                    val nlIdx = indexOfByte(acc, accLen, '\n'.code.toByte(), codeStart)
                    if (nlIdx < 0) {
                        searchFrom = idx
                        null
                    } else {
                        val text = String(acc, 0, idx, Charsets.UTF_8).trim()
                        val code = String(acc, codeStart, nlIdx - codeStart, Charsets.UTF_8).trim().toIntOrNull()
                        val trailing = accLen > nlIdx + 1
                        accLen = 0
                        StreamReadResult(text, code, trailing)
                    }
                } else {
                    val text = String(acc, 0, idx, Charsets.UTF_8).trim()
                    val trailing = accLen > idx + needle.size
                    accLen = 0
                    StreamReadResult(text, null, trailing)
                }
            }
            if (matched != null) return matched
        }
    }

    private fun appendLocked(src: ByteArray, count: Int) {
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
