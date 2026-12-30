package io.github.hypercar.shizuku

import android.content.Context
import android.content.Intent
import android.os.IBinder
import rikka.shizuku.Shizuku
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import android.os.Looper
import io.github.hypercar.session.AsyncLogcat as Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.RejectedExecutionException
import moe.shizuku.server.IShizukuService
import android.os.ParcelFileDescriptor
import java.io.InputStream
import java.io.OutputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Shizuku 在本机的四种状态（UI 据此给不同的下一步动作）。 */
enum class ShizukuState {
    /** 没装 Shizuku app。 */
    NotInstalled,

    /** 装了但服务没跑（需要在 Shizuku 里启动：无线调试配对 / root）。 */
    NotRunning,

    /** 服务在跑，但本应用还没被授权（可以弹授权框）。 */
    NotGranted,

    /** 已授权，`cmd wifi` 等 shell 能力可用。 */
    Ready,
}

/** 一次 shell 命令的执行结果。 */
data class ExecResult(
    val code: Int,
    val out: String,
    val err: String,
    // A dispatched command with no reliable exit cannot safely be retried.
    val unconfirmed: Boolean = false,
) {
    /** exit=0。注意：对 `cmd wifi connect-network` 而言 exit=0 **不代表已连上**（见 WifiJoiner）。 */
    val ok: Boolean get() = code == 0
}

/**
 * 把任意字符串安全地嵌进 shell 单行命令：整体用单引号包裹，内部单引号转义为 `'\''`。
 * SSID/PSK 可能含空格、`$`、`"`、中文——不转义会被 sh 拆词或做变量展开。
 */
fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

/**
 * Shizuku shell 网关：以 shell（uid 2000）身份执行命令，等同 `adb shell`。
 *
 * 激活：开发者选项 → 无线调试 → 配对 → Shizuku App 启动（免 root）。
 * 依赖 `dev.rikka.shizuku:api:13.1.5`；`newProcess` 走 `IShizukuService` binder
 * （与 cardeck `shizuku/Shizuku.kt` 同款做法）。
 *
 * **主线程守卫**：常驻只读查询和单次命令都可能阻塞在 Binder 或管道上；
 * cardeck 两次真机 ANR 的共同根因就是主线程 Shell.exec。这里检测到主线程调用时先记日志、
 * 再断言抛 [IllegalStateException]——调用方必须切到后台（如 Dispatchers.IO / Bg.run）。
 *
 * 全局授权由服务生命周期、前台刷新和敏感操作前的实时校验共同维护。
 */
object ShizukuTools {
    private const val TAG = "ShizukuTools"

    /** 主线程调用 exec 的累计次数（诊断用；出现即说明有新代码走了 UI 线程）。 */
    @Volatile
    var mainThreadViolations: Int = 0
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val wifiReader = WifiShellReader(CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(2)))
    private val authorization = ShizukuAuthorization(
        // A replaced broker can recover even if the previous process is stuck in IPC.
        java.util.concurrent.ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS,
            java.util.concurrent.ArrayBlockingQueue(1), java.util.concurrent.ThreadFactory { Thread(it, "Shizuku-grant") }
        ).apply { allowCoreThreadTimeOut(true) },
        { Shizuku.getBinder()?.takeIf { it.isBinderAlive } },
        { IShizukuService.Stub.asInterface(it as IBinder).checkSelfPermission() },
    )
    val status = authorization.state
    internal val grantFlow = authorization.grantFlow
    val isReady get() = authorization.grantedBroker != null
    internal val currentGrant get() = authorization.currentGrant
    private val shellPool = PersistentShellPool<ShizukuAuthorization.Grant>(
        current = { currentGrant },
        verify = { verifyGrant() === it },
        cleanup = java.util.concurrent.Executor { task -> scope.launch { task.run() } },
    ) { grant ->
        val service = IShizukuService.Stub.asInterface(grant.binder as IBinder)
        ShizukuShellProcess(service.newProcess(arrayOf("sh"), null, null))
    }

    fun init(app: android.app.Application) {
        // Also covers revocation/regrant on one Binder. A delayed collector always
        // consults the live grant, so it cannot retire a newly authorized session.
        scope.launch { grantFlow.collect { shellPool.retireStale() } }
        // A single process listener never retains a screen or delivers an old
        // dialog result to another request. The broker, not grantResult, decides.
        Shizuku.addRequestPermissionResultListener { code, _ ->
            if (authorization.finishRequest(code)) refresh(app)
        }
        Shizuku.addBinderReceivedListenerSticky { refresh(app) }
        Shizuku.addBinderDeadListener {
            if (authorization.syncBroker()) refresh(app)
        }
        refresh(app)
    }

    fun refresh(context: Context) {
        val app = context.applicationContext
        scope.launch {
            if (Shizuku.getBinder()?.isBinderAlive != true) {
                authorization.recordInstallation(isInstalled(app))
                return@launch
            }
            // A foreground refresh must observe a change made while a previous
            // transaction was running, even when the broker itself is unchanged.
            authorization.refresh()
            scheduleRetry()
        }
    }

    private fun scheduleRetry() {
        val owner = authorization.claimRetry() ?: return
        scope.launch {
            try {
                for (wait in listOf(350L, 750L, 1500L)) {
                    kotlinx.coroutines.delay(wait)
                    if (!authorization.retry(owner)) break
                }
            } finally { authorization.releaseRetry(owner) }
        }
    }

    internal suspend fun awaitWakeGrant() = authorization.awaitWakeGrant()

    suspend fun verifyReady(): Boolean {
        val verified = withContext(Dispatchers.IO) { verifyGrant() }
        return verified != null && verified === currentGrant
    }

    // JNI admission, capture and write checks run on workers, never in Compose.
    internal fun verifyGrant(): ShizukuAuthorization.Grant? =
        authorization.verifyGrant().also { if (it == null) scheduleRetry() }

    private const val SHIZUKU_PKG = "moe.shizuku.privileged.api"

    /** Shizuku app 是否已安装（manifest 里有 `<queries>`，Android 11+ 才能查到）。 */
    @Suppress("DEPRECATION")
    fun isInstalled(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo(SHIZUKU_PKG, 0)
        true
    }.getOrDefault(false)

    /** 打开 Shizuku app 主界面（未运行/未安装时引导用户去处理）。 */
    fun openShizukuApp(context: Context): Boolean = runCatching {
        val intent = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PKG)
            ?: return false
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)

    /** GitHub 最新正式发布页，随上游更新而变化，不固定 APK 版本。 */
    fun openShizukuSite(context: Context) {
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://github.com/RikkaApps/Shizuku/releases/latest"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    fun requestPermissionIfNeeded() {
        val revision = authorization.revision
        scope.launch {
            if (verifyGrant() != null) return@launch
            val code = authorization.beginRequest(revision) ?: return@launch
            try {
                Shizuku.requestPermission(code)
            } catch (_: Throwable) {
                if (authorization.finishRequest(code)) verifyGrant()
            }
        }
    }

    /**
     * 以 shell 身份执行单行命令（调用方自行拼好；参数一律用 [shellQuote] 转义）。
     *
     * 阻塞实现跑在有界线程池；**必须在后台上下文调用**——在主线程上下文调用会
     * 记日志并抛 [IllegalStateException]（见类注释的 ANR 教训）。
     *
     * @param timeoutMs 包含排队、Binder 和管道的调用预算。超时后由原工作线程负责清理。
     */
    suspend fun exec(command: String, timeoutMs: Long = 8_000, canStart: (() -> Boolean)? = null): ExecResult {
        assertNotMainThread(command)
        if (ShellDeadline.requiresAdmission(command)) {
            return execEffect(command, timeoutMs, canStart, trackLaunch = false)
        }
        val read = ShellRead.parse(command)
        if (read != null) {
            val grant = currentGrant ?: return ExecResult(-1, "", "Shizuku 未就绪")
            val result = ShellDeadline.read(timeoutMs) { remaining, active, lease ->
                shellPool.execute(grant, read, remaining, lease) { active() && canStart?.invoke() != false && active() }
            }
            return if (currentGrant === grant) result else ExecResult(-1, "", "Shizuku 授权已变更")
        }
        return ShellDeadline.run(timeoutMs) { remaining, active ->
            doExec(command, timeoutMs, { active() && canStart?.invoke() != false && active() }, remaining)
        }
    }

    /** The launch owner must record a possible cold start before releasing its package lock. */
    internal suspend fun execLaunch(command: String, timeoutMs: Long, canStart: () -> Boolean): ExecResult {
        assertNotMainThread(command)
        require(command.startsWith("am start "))
        val grant = currentGrant ?: return ExecResult(-1, "", "Shizuku 未就绪")
        return execEffect(command, timeoutMs, { canStart() && currentGrant === grant }, trackLaunch = true)
    }

    private suspend fun execEffect(command: String, timeoutMs: Long, canStart: (() -> Boolean)?, trackLaunch: Boolean) =
        ShellDeadline.effect(timeoutMs, canStart, trackLaunch) { remaining, sendPermit ->
            doExec(command, timeoutMs, remaining = remaining, sendPermit = sendPermit)
        }

    /** A timed-out caller must not race a still-running settings put/delete with another write. */
    internal suspend fun mutateSetting(command: String, current: () -> Boolean): ShellMutation {
        assertNotMainThread(command)
        return ShellDeadline.mutate(2_000) { admit ->
            // Bound the child independently. Do not destroy the shell at the caller's deadline
            // while its settings child could still be running.
            doExec("exec timeout 4 $command", 6_000, { current() && admit() })
        }
    }

    /** Only read-only Wi-Fi queries may continue on the worker after a join is cancelled. */
    internal suspend fun readWifi(scanResults: Boolean = false, current: () -> Boolean): String? {
        val grant = currentGrant ?: return null
        val command = if (scanResults) "timeout 2 cmd wifi list-scan-results" else "timeout 2 cmd wifi status"
        fun valid() = currentGrant === grant && current()
        val read = checkNotNull(ShellRead.parse(command))
        val started = System.nanoTime()
        fun remaining() = 3_000L - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        return wifiReader.read(3_000L, ::valid) {
            ShellDeadline.read(remaining()) { _, active, lease ->
                shellPool.execute(grant, read, ::remaining, lease) { active() && valid() && active() }
            }
        }
    }

    /** 主线程守卫：记录并断言，绝不放行到进程等待。 */
    private fun assertNotMainThread(command: String) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            mainThreadViolations++
            Log.e(TAG, "主线程调用 shell（第 $mainThreadViolations 次）cmd=${command.take(80)}——必须切到后台线程")
            throw IllegalStateException("ShizukuTools.exec 禁止主线程调用（cmd=${command.take(60)}）")
        }
    }

    /** Called on the dedicated MAC worker. Bound the shell child as well as the caller's wait. */
    internal fun readBluetoothAddress(): ExecResult {
        val command = "timeout 2 content query --uri content://settings/secure/bluetooth_address"
        assertNotMainThread(command)
        return doExec(command, 2_000)
    }

    // Single-use path. In particular, mutateSetting's canStart consumes its only
    // admission ticket. Never pass it to the pool's repeatable validity checks.
    private fun doExec(command: String, timeoutMs: Long, canStart: (() -> Boolean)? = null,
                       remaining: () -> Long = { timeoutMs }, sendPermit: ((OutputStream) -> ExecResult?)? = null): ExecResult {
        val binder = rikka.shizuku.Shizuku.getBinder()
            ?: return ExecResult(-1, "", "Shizuku 未连接")
        return try {
            val service = IShizukuService.Stub.asInterface(binder)
            if (canStart?.invoke() == false) return ExecResult(-1, "", "启动请求已失效")
            // newProcess and getOutputStream can both stall in Binder. The child waits
            // for a permit on stdin, so a late Binder return cannot start a retired app.
            val script = if (sendPermit == null) command else ShellDeadline.prepare(command)
            val process = service.newProcess(arrayOf("sh", "-c", script), null, null)
            if (sendPermit != null) {
                var sent = false
                try {
                    ParcelFileDescriptor.AutoCloseOutputStream(process.outputStream).use { input ->
                        sendPermit(input)?.let { return it }
                        sent = true
                    }
                } finally {
                    if (!sent) runCatching { process.destroy() }
                }
            }
            collectShellOutput(remaining().coerceAtLeast(0) + if (sendPermit == null) 0 else ShellDeadline.EXIT_GRACE_MS,
                stdout = { ParcelFileDescriptor.AutoCloseInputStream(process.inputStream) },
                stderr = { ParcelFileDescriptor.AutoCloseInputStream(process.errorStream) },
                waitExit = { ms ->
                    if (process.waitForTimeout(ms, TimeUnit.MILLISECONDS.toString())) process.exitValue() else null
                },
                destroy = { process.destroy() },
            )
        } catch (t: Throwable) {
            ExecResult(-1, "", "命令执行失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    private class ShizukuShellProcess(private val remote: moe.shizuku.server.IRemoteProcess) : ShellProcess {
        @Volatile override lateinit var stdin: OutputStream
        @Volatile override lateinit var stdout: InputStream
        @Volatile override lateinit var stderr: InputStream

        override fun openPipes(current: () -> Boolean) {
            check(current())
            stdin = ParcelFileDescriptor.AutoCloseOutputStream(remote.outputStream)
            check(current())
            stdout = ParcelFileDescriptor.AutoCloseInputStream(remote.inputStream)
            check(current())
            stderr = ParcelFileDescriptor.AutoCloseInputStream(remote.errorStream)
        }

        override fun isAlive(): Boolean = remote.alive()

        override fun destroy() {
            runCatching { remote.destroy() }
        }
    }
}

internal class ShellDispatchCancelled(val cancellation: CancellationException) :
    CancellationException("Launch cancelled after dispatch") {
    init { initCause(cancellation) }
}

internal sealed interface ShellMutation {
    object NotStarted : ShellMutation
    object Succeeded : ShellMutation
    class Uncertain(val finished: Deferred<Unit>) : ShellMutation
}

// Binder transactions cannot reliably be interrupted. Never wait for a stuck transaction or
// its cleanup in the caller's coroutine, nor allow a backlog to create unbounded workers.
internal object ShellDeadline {
    private fun workers(name: String) = ThreadPoolExecutor(8, 8, 30, TimeUnit.SECONDS, ArrayBlockingQueue(32),
        java.util.concurrent.ThreadFactory { task -> Thread(task, name).apply { isDaemon = true } }
    ).apply { allowCoreThreadTimeOut(true) }

    // A blocked broker and readers waiting for a lease must not starve one-shot
    // commands (including map appearance changes). Both queues remain bounded.
    private val commandWorkers = workers("HyperCar-shell")
    private val readWorkers = workers("HyperCar-shell-read")

    fun requiresAdmission(command: String) = command.startsWith("am ") && command != "am stack list" ||
        command.startsWith("wm set-") || command.startsWith("input ")

    // The child's timeout is rounded up to whole seconds for Android toybox. Leave
    // room for it to terminate before the owner releases its task/display lock.
    const val EXIT_GRACE_MS = 1_500L
    fun prepare(command: String): String {
        // Run shell operators inside timeout, keeping simple am/wm/input invocations direct.
        val target = if (command.any { it in ";&|<>\n`\$()" }) "sh -c ${shellQuote(command)}" else command
        return "read -r -t 15 budget || exit 125\nexec timeout \"\$budget\" $target"
    }
    fun permit(remaining: Long) = if (remaining <= 0) null else "${(remaining + 999) / 1000}\n".toByteArray()

    fun writePermit(input: OutputStream, remaining: () -> Long, current: () -> Boolean,
                    admit: () -> Boolean): ExecResult? {
        // A display/owner check can block in Binder. Do not give that time back to the child.
        if (!current()) return ExecResult(-1, "", "启动请求已失效")
        val bytes = permit(remaining()) ?: return ExecResult(-1, "", "命令超时")
        // Only the write (with potentially unknown delivery) may follow the single admission.
        if (!admit()) return ExecResult(-1, "", "启动请求已失效")
        input.write(bytes)
        return null
    }

    suspend fun effect(timeoutMs: Long, current: (() -> Boolean)?, trackLaunch: Boolean = false,
                       block: (() -> Long, (OutputStream) -> ExecResult?) -> ExecResult): ExecResult {
        val started = System.nanoTime()
        val open = AtomicBoolean(true)
        val finished = CompletableDeferred<Unit>()
        // Close admission atomically even when cancellation races the permit write.
        suspend fun closeAdmission(): Boolean {
            if (open.compareAndSet(true, false)) return false
            if (!finished.isCompleted) {
                withContext(NonCancellable) {
                    val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                    withTimeoutOrNull(timeoutMs - elapsed + EXIT_GRACE_MS) { finished.await() }
                }
            }
            return true
        }
        val result = try {
            run(timeoutMs) { remaining, active ->
                try {
                    block(remaining) { input ->
                        writePermit(input, remaining, { active() && current?.invoke() != false }) {
                            active() && open.compareAndSet(true, false)
                        }
                    }
                } finally { finished.complete(Unit) }
            }
        } catch (e: Throwable) {
            if (closeAdmission() && trackLaunch && e is CancellationException) throw ShellDispatchCancelled(e)
            throw e
        }
        val dispatched = closeAdmission()
        return if (dispatched && (result.code < 0 || result.code == 124 || result.code >= 128))
            result.copy(unconfirmed = true) else result
    }

    suspend fun mutate(timeoutMs: Long, block: (() -> Boolean) -> ExecResult): ShellMutation {
        // Admission and timeout compete for one ticket immediately before newProcess.
        val available = AtomicBoolean(true)
        val finished = CompletableDeferred<Unit>()
        val result = run(timeoutMs) { _, active ->
            try {
                block { active() && available.compareAndSet(true, false) }
            } finally {
                finished.complete(Unit)
            }
        }
        return when {
            available.compareAndSet(true, false) -> ShellMutation.NotStarted
            result.ok && result.err.isBlank() -> ShellMutation.Succeeded
            else -> ShellMutation.Uncertain(finished)
        }
    }

    suspend fun read(timeoutMs: Long, block: (() -> Long, () -> Boolean, ShellReadLease) -> ExecResult): ExecResult {
        val lease = ShellReadLease()
        return try {
            runOn(readWorkers, timeoutMs) { remaining, active -> block(remaining, active, lease) }
        } finally {
            // A cancelled caller cannot wait for a stuck Binder or pipe to return.
            lease.cancel()
        }
    }

    suspend fun run(timeoutMs: Long, block: (() -> Long, () -> Boolean) -> ExecResult) =
        runOn(commandWorkers, timeoutMs, block)

    private suspend fun runOn(workers: ThreadPoolExecutor, timeoutMs: Long,
                              block: (() -> Long, () -> Boolean) -> ExecResult): ExecResult {
        val started = System.nanoTime()
        fun left() = timeoutMs - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        val timeout = ExecResult(-1, "", "命令超时")
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<ExecResult> { reply ->
                fun active() = reply.isActive && left() > 0
                val task = Runnable {
                    if (!active()) return@Runnable
                    val result = try { block(::left, ::active) } catch (e: Exception) {
                        ExecResult(-1, "", "命令执行失败：${e.message}")
                    }
                    reply.resume(if (active()) result else timeout)
                }
                try {
                    workers.execute(task)
                    reply.invokeOnCancellation { workers.remove(task) }
                } catch (_: RejectedExecutionException) {
                    reply.resume(ExecResult(-1, "", "命令队列已满"))
                }
            }
        } ?: timeout
    }
}

// A child can fill either pipe before exiting, or inherit a pipe and keep it open after sh exits.
internal fun collectShellOutput(
    timeoutMs: Long, stdout: () -> InputStream, stderr: () -> InputStream,
    waitExit: (Long) -> Int?, destroy: () -> Unit,
): ExecResult {
    val start = System.nanoTime()
    fun left() = timeoutMs - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
    class Drain(open: () -> InputStream) {
        val bytes = ByteArrayOutputStream()
        val stream = AtomicReference<InputStream?>()
        val failure = AtomicReference<Exception?>()
        val thread = kotlin.concurrent.thread(isDaemon = true, name = "HyperCar-shell-pipe") {
            try {
                open().use {
                    stream.set(it)
                    if (!Thread.currentThread().isInterrupted) it.copyTo(bytes)
                }
            } catch (e: Exception) { failure.set(e) }
        }
        fun await(): Boolean {
            val ms = left()
            if (ms > 0) thread.join(ms) // join(0) would wait forever.
            return !thread.isAlive && failure.get() == null
        }
        fun close() {
            thread.interrupt()
            runCatching { stream.get()?.close() }
        }
        fun text() = bytes.toByteArray().decodeToString().trim()
    }
    val out = Drain(stdout)
    val err = Drain(stderr)
    var complete = false
    try {
        val code = left().takeIf { it > 0 }?.let(waitExit)
        complete = code != null && out.await() && err.await()
        if (!complete) {
            val reason = (out.failure.get() ?: err.failure.get())?.let { "管道读取失败：${it.message}" } ?: "命令超时"
            return ExecResult(-1, out.text(), "$reason ${err.text()}".trim())
        }
        return ExecResult(requireNotNull(code), out.text(), err.text())
    } finally {
        if (!complete) {
            runCatching { destroy() }
            out.close()
            err.close()
        }
    }
}
