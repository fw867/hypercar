package io.github.hypercar.carui

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Process
import io.github.hypercar.BuildConfig
import kotlinx.coroutines.CancellationException

/** One instance per mount. Start/stop are serialized by SessionResourceLifecycle on IO. */
internal class HomeRenderGuard(
    private val build: String,
    private val pid: Int,
    private val now: () -> Long,
    private val read: () -> String?,
    private val write: (String?) -> Unit,
    private val lastExit: (Int) -> Exit?,
    private val log: (String) -> Unit,
) {
    enum class Mode { EXTERNAL, DISPLAY, DIRECT }
    data class Exit(val pid: Int, val at: Long, val reason: Int, val status: Int)

    private val fallback = "$build:shell"
    private var armedAt: Long? = null
    private var stableOutput: Any? = null
    private var stableSince = 0L

    fun select(sdk: Int, independent: Boolean, forced: Boolean): Mode {
        if (independent) return Mode.EXTERNAL
        if (sdk <= 34) return display("legacy_sdk")
        if (forced) return display("session_recovery")
        val record = evidence("read") { read() } ?: return Mode.DIRECT
        if (record == fallback) return display("previous_direct_failure")
        val parts = record.split(':')
        val owner = parts.getOrNull(1)?.toIntOrNull()
        val started = parts.getOrNull(2)?.toLongOrNull()
        val mapPhase = parts.size == 4 && parts[3] == "map"
        // A live process cannot have exited during its own previous connection. An older
        // incarnation of the same PID can have a crash inside the clock rollback tolerance.
        if ((parts.size == 3 || mapPhase) && parts[0] == build && owner != null && owner > 0 &&
            owner != pid && started != null && started > 0) {
            val exit = evidence("exit_history") { lastExit(owner) }
            val age = exit?.let { it.at - started }
            val limit = if (mapPhase) MAP_STABLE_MS else MAX_EXIT_DELAY_MS
            if (exit != null && exit.pid == owner && age != null &&
                age in -CLOCK_ROLLBACK_MS..limit && exit.crashed()) {
                save(fallback)
                return display("direct_crash reason=${exit.reason} status=${exit.status} mapPhase=$mapPhase elapsedMs=$age")
            }
            log("ignoring unfinished direct start exit=${exit?.reason} elapsedMs=$age")
        }
        save(null)
        return Mode.DIRECT
    }

    private inline fun <T> evidence(step: String, action: () -> T): T? = try {
        action()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: RuntimeException) {
        log("$step unavailable ${error.javaClass.simpleName}")
        null
    }

    private fun save(state: String?) = evidence("write") { write(state) }

    private fun display(reason: String): Mode {
        log("independent display reason=$reason")
        return Mode.DISPLAY
    }

    private fun Exit.crashed() = when (reason) {
        ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE -> true
        ApplicationExitInfo.REASON_SIGNALED -> status == 6 || status == 11 // SIGABRT / SIGSEGV, never SIGKILL
        else -> false
    }

    suspend fun startDirect(uptimeMs: Long, start: suspend () -> Boolean): Boolean {
        // Native aborts never run finally. A leftover marker alone is not proof of a crash.
        save("$build:$pid:${now()}")
        var next: String? = null
        try {
            val accepted = start()
            // The first encoded home frame can precede the map TextureView by seconds.
            if (accepted) armedAt = uptimeMs
            return accepted
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // WindowlessWindowManager can post a failing relayout after setView has thrown.
            if (error is SecurityException && error.message?.contains("INTERNAL_SYSTEM_WINDOW") == true) {
                next = fallback
            }
            log("direct home unavailable persistent=${next != null} $error")
            return false
        } finally {
            if (armedAt == null) save(next)
        }
    }

    /** Called by the existing projection monitor. A stationary map may only draw once.
     * Return true when the monitor can drop this guard. */
    @Synchronized
    fun observeMap(uptimeMs: Long, output: Any?, attachedAt: Long?, frameAt: Long?): Boolean {
        val start = armedAt ?: return true
        // The exit lookup window bounds crash attribution, not how long a map can take to launch.
        // Waiting alone never renews it. Ignore timestamps from another mount or a racing sample.
        if (output == null || attachedAt == null || frameAt == null || attachedAt < start ||
            frameAt !in attachedAt..uptimeMs) {
            stableOutput = null
            return false
        }
        if (stableOutput !== output) {
            stableOutput = output
            stableSince = uptimeMs
            if (uptimeMs - start > MAX_EXIT_DELAY_MS - MAP_STABLE_MS) {
                save("$build:$pid:${now()}:map")
                log("late map frame elapsedMs=${uptimeMs - start} protectionMs=$MAP_STABLE_MS")
            }
            return false
        }
        if (uptimeMs - stableSince < MAP_STABLE_MS) return false
        finish()
        log("direct startup complete mapStable=true elapsedMs=${uptimeMs - start}")
        return true
    }

    // Serialize the write with stop, even when rebuilding inside the same projection ticket.
    @Synchronized
    fun finish() {
        if (armedAt == null) return
        armedAt = null
        stableOutput = null
        save(null)
    }

    companion object {
        private const val MAP_STABLE_MS = 5_000L
        private const val CLOCK_ROLLBACK_MS = 5_000L
        private const val MAX_EXIT_DELAY_MS = 15_000L

        fun create(context: Context, log: (String) -> Unit): HomeRenderGuard {
            val prefs by lazy { context.getSharedPreferences("direct-home-start", Context.MODE_PRIVATE) }
            return HomeRenderGuard(
                "${BuildConfig.VERSION_CODE}-${Build.FINGERPRINT.hashCode()}",
                Process.myPid(), System::currentTimeMillis,
                read = { prefs.getString("state", null) },
                write = { state ->
                    if (!prefs.edit().putString("state", state).commit()) log("startup marker write failed")
                },
                lastExit = { pid ->
                    context.getSystemService(ActivityManager::class.java)
                        ?.getHistoricalProcessExitReasons(context.packageName, pid, 1)?.firstOrNull()
                        ?.takeIf { it.processName == Application.getProcessName() }
                        ?.let { Exit(it.pid, it.timestamp, it.reason, it.status) }
                }, log = log,
            )
        }
    }
}
