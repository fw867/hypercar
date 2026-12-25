package io.github.hypercar.shizuku

import android.content.Context
import android.content.Intent
import android.os.IBinder
import rikka.shizuku.Shizuku
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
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
 * **主线程守卫**：每条 exec 都是 `newProcess` + 进程等待，正常 ~100ms、超时上限可达数秒；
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

    fun init(app: android.app.Application) {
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
        return ShellDeadline.run(timeoutMs) { remaining, active ->
            doExec(command, timeoutMs, { active() && canStart?.invoke() != false && active() }, remaining)
        }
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
        return wifiReader.read(3_000L, ::valid) { doExec(command, 3_000L, ::valid) }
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

    private fun doExec(command: String, timeoutMs: Long, canStart: (() -> Boolean)? = null,
                       remaining: () -> Long = { timeoutMs }): ExecResult {
        val binder = rikka.shizuku.Shizuku.getBinder()
            ?: return ExecResult(-1, "", "Shizuku 未连接")
        return try {
            val service = IShizukuService.Stub.asInterface(binder)
            if (canStart?.invoke() == false) return ExecResult(-1, "", "启动请求已失效")
            val process = service.newProcess(arrayOf("sh", "-c", command), null, null)
            collectShellOutput(remaining().coerceAtLeast(0),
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
}

internal sealed interface ShellMutation {
    object NotStarted : ShellMutation
    object Succeeded : ShellMutation
    class Uncertain(val finished: Deferred<Unit>) : ShellMutation
}

// Binder transactions cannot reliably be interrupted. Never wait for a stuck transaction or
// its cleanup in the caller's coroutine, nor allow a backlog to create unbounded workers.
internal object ShellDeadline {
    private val workers = ThreadPoolExecutor(8, 8, 30, TimeUnit.SECONDS, ArrayBlockingQueue(32),
        java.util.concurrent.ThreadFactory { task -> Thread(task, "HyperCar-shell").apply { isDaemon = true } }
    ).apply { allowCoreThreadTimeOut(true) }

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

    suspend fun run(timeoutMs: Long, block: (() -> Long, () -> Boolean) -> ExecResult): ExecResult {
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
