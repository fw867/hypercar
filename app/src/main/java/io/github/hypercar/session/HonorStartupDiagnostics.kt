package io.github.hypercar.session

import android.content.Context
import io.github.hypercar.carui.forDisplayLines
import io.github.hypercar.core.LinkState
import io.github.hypercar.core.RustCoreBridge
import io.github.hypercar.core.SessionSnapshot
import io.github.hypercar.shizuku.ExecResult
import io.github.hypercar.shizuku.ShizukuTools
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.withTimeoutOrNull

// Keep the boundary outside the observer. A platform regex/linkage failure can
// occur on the very first reference, before observe() even starts.
internal suspend fun guardHonorStartup(report: (Throwable) -> Unit, observe: suspend () -> Unit) {
    try {
        observe()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        report(error)
    } catch (error: LinkageError) {
        report(error)
    }
}

/** A decoded sync picture may still be the system splash. Never use FPS or pixel stability as evidence. */
internal object HonorStartupDiagnostics {
    private const val ENGINE = HonorCarLifeShortcut.ENGINE
    private val host = honorCarLifePage.packageName
    private val packages = setOf(ENGINE, host)
    private val component = Regex("""ActivityRecord\{[a-fA-F0-9]+ (u\d+) ([\w.]+)/([\w.]+)(?: t\d+)?\}""")
    // Android ICU rejects an unescaped closing brace even when the JVM accepts it.
    private val window = Regex("""Window\{([a-fA-F0-9]+) (u\d+) ([^{}]+)\}""")
    private val displayId = Regex("""\bdisplayId (\d+)\b""")
    private val realSize = Regex("""(?:^|,\s*)real\s+([1-9]\d{1,4})\s*x\s*([1-9]\d{1,4})(?:,|$)""")
    private val uniqueId = Regex("""\buniqueId "([^"]+)"""")
    private val command = """
        cmdOwner() { awk '$2 ~ /:1C48$/ && $4 == "01" {print tag, $8, $10}' tag="$1" /proc/net/tcp /proc/net/tcp6; }
        cmdOwner before
        dumpsys -t 2 display | grep -E 'DUMP TIMEOUT|^[[:space:]]*m(DisplayId|IsEnabled|IsInTransition|HasContent)=|mBaseDisplayInfo=.*(com[.]baidu[.]carlife[.]honor|com[.]hihonor[.]auto)'
        dumpsys -t 2 window displays | grep -E 'DUMP TIMEOUT|Display: mDisplayId=|mCurrentFocus=|mFocusedApp=|mObscuringWindow='
        cmdOwner after
    """.trimIndent()

    data class Sample(val socket: Long, val display: Int, val identity: String, val windowId: String,
                      val kind: String, val activity: String?)

    fun parse(result: ExecResult, engineUid: Int, hostUid: Int?,
              onSize: (Int, Int) -> Unit = { _, _ -> }, reason: (String) -> Unit = {}): Sample? {
        fun skip(why: String): Sample? { reason(why); return null }
        if (!result.ok || result.err.isNotBlank() || "DUMP TIMEOUT" in result.out) return skip("query_failed")
        val lines = result.out.lines().map(String::trim)
        fun socket(tag: String) = lines.singleOrNull { it.startsWith("$tag ") }
            ?.substringAfter("$tag $engineUid ", "")?.toLongOrNull()?.takeIf { it > 0 }
        val inode = socket("before") ?: return skip("no_engine_socket")
        if (socket("after") != inode) return skip("socket_changed")
        val info = lines.singleOrNull { it.startsWith("mBaseDisplayInfo=DisplayInfo{") &&
            "type VIRTUAL" in it && ("owner $ENGINE " in it || "owner $host " in it) } ?: return skip("ambiguous_display")
        if ("owner $ENGINE (uid $engineUid)" !in info &&
            (hostUid == null || "owner $host (uid $hostUid)" !in info)) return skip("owner_mismatch")
        val id = displayId.find(info)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 } ?: return skip("invalid_display")
        val identity = uniqueId.find(info)?.groupValues?.get(1) ?: return skip("missing_identity")
        val before = lines.subList(0, lines.indexOf(info))
        val fields = before.takeLastWhile { !it.startsWith("mDisplayId=") }
        fun state(key: String) = fields.singleOrNull { it.startsWith("$key=") }?.substringAfter('=')
        if (before.lastOrNull { it.startsWith("mDisplayId=") } != "mDisplayId=$id" ||
            "state ON," !in info || state("mIsEnabled") != "true" || state("mIsInTransition") != "false" ||
            state("mHasContent") != "true") return skip("display_not_ready")

        // Reuse the owner-verified query even on a normal desktop. Never log the raw display record.
        realSize.find(info)?.destructured?.let { (w, h) -> onSize(w.toInt(), h.toInt()) }

        val windows = mutableListOf<String>()
        if (!forDisplayLines(lines.asSequence(), id) { windows.add(it.trim()) }) return skip("window_timeout")
        fun field(key: String) = windows.singleOrNull { it.startsWith("$key=") }?.substringAfter('=')
        val opaque = field("mObscuringWindow") ?: return skip("unknown_window")
        val focus = field("mCurrentFocus") ?: return skip("unknown_focus")
        if (focus != "null" && focus != opaque) return skip("focus_changed")
        val (windowId, user, title) = window.matchEntire(opaque)?.destructured ?: return skip("no_opaque_window")
        val app = field("mFocusedApp") ?: return skip("unknown_app")
        val activity = component.matchEntire(app)?.groupValues?.takeIf { (_, appUser, pkg, name) ->
            appUser == user && pkg in packages && (name.startsWith('.') || name.startsWith("$pkg."))
        }
        val kind = if (title.startsWith("Splash Screen ")) {
            val pkg = title.removePrefix("Splash Screen ")
            if (pkg !in packages || app != "null" && activity?.get(2) != pkg) return skip("other_app")
            "system_splash"
        } else {
            val (_, _, pkg, name) = activity ?: return skip("other_app")
            if (title != "$pkg/$name") return skip("activity_changed")
            val simpleName = name.substringAfterLast('.')
            if (simpleName != "SplashActivity" && simpleName != "SplashScreenActivity")
                return skip("desktop activity=${simpleName.take(64)}")
            "splash_activity"
        }
        // Keep the record identity: the same component can restart behind a retained splash window.
        return Sample(inode, id, identity, windowId, kind, activity?.get(0))
    }

    // #656: a retry of the local CarLife channels can put the first picture past 25 s.
    // ID9 can start negotiation without the screen. Once granted, never follow a return.
    internal suspend fun firstOwnedVideo(attempt: Long, snapshots: StateFlow<SessionSnapshot>): SessionSnapshot? =
        withTimeoutOrNull(45_000) {
            var connection: LinkState.Connected? = null
            var generation: Long? = null
            var owned = false
            snapshots.takeWhile { state ->
                if (state.connectionAttemptId != attempt) return@takeWhile false
                if (connection != null && state.link !== connection) return@takeWhile false
                when (val link = state.link) {
                    is LinkState.Connected -> connection = link
                    is LinkState.Negotiating -> Unit
                    else -> return@takeWhile false
                }
                val p = state.pipeline
                if (!p.active) return@takeWhile generation == null
                if (generation == null) generation = p.generation
                if (p.screenOwned == true) owned = true
                else if (owned || p.writtenFrames > 0) return@takeWhile false
                p.generation == generation && p.rebuilds == 0L &&
                    p.activationFailure == null && !p.videoProjectionFailed
            }.firstOrNull { it.hasProjectedVideo(attempt) && it.pipeline.screenOwned == true }
        }

    @Suppress("DEPRECATION")
    suspend fun observe(context: Context, attempt: Long, snapshots: StateFlow<SessionSnapshot>,
                        current: () -> Boolean, log: (String) -> Unit) {
        fun report(detail: String) {
            if (current()) log("CARLIFE-HONOR: attempt=$attempt $detail")
        }
        fun ticket(request: Long) = RustCoreBridge.nativeHonorSplash(attempt, request)
        val start = firstOwnedVideo(attempt, snapshots) ?: return report("startup=unknown reason=no_owned_video")
        if (!current()) return
        // Pin the socket round before package manager calls can outlive the original projection.
        val round = ticket(0).takeIf { it > 0 }
            ?: return report("startup=unknown reason=no_current_video_round")
        val grant = ShizukuTools.currentGrant ?: return report("startup=unknown reason=no_shizuku")
        val engineUid = context.packageManager.getApplicationInfo(ENGINE, 0).uid
        val hostUid = runCatching { context.packageManager.getApplicationInfo(host, 0).uid }.getOrNull()
        withTimeoutOrNull(13_000) {
            monitor(start, round, { snapshots.value }, { current() && grant === ShizukuTools.currentGrant },
                ::ticket, ::report) { valid ->
                val result = ShizukuTools.exec(command, 5_000, valid)
                parse(result, engineUid, hostUid, onSize = { w, h ->
                    if (valid()) report("virtualDisplay=${w}x$h")
                }) { if (valid()) report("startup=unknown reason=$it") }
            }
        } ?: report("startup=unknown reason=deadline")
    }

    internal suspend fun monitor(
        start: SessionSnapshot, round: Long, snapshot: () -> SessionSnapshot, current: () -> Boolean,
        ticket: (Long) -> Long, report: (String) -> Unit, read: suspend (() -> Boolean) -> Sample?,
    ) {
        fun valid(): Boolean {
            val now = snapshot()
            return current() && now.link === start.link && now.pipeline.generation == start.pipeline.generation &&
                now.pipeline.rebuilds == 0L && now.pipeline.writtenFrames >= start.pipeline.writtenFrames &&
                now.hasProjectedVideo(start.connectionAttemptId) && now.pipeline.screenOwned == true && ticket(0) == round
        }
        if (round <= 0 || !valid()) return
        var first: Sample? = null
        repeat(3) { index ->
            delay(if (index == 0) 1_000L else 3_000L)
            if (!valid()) return
            val sample = read(::valid)
            currentCoroutineContext().ensureActive()
            if (!valid()) return
            if (sample == null) return report("startup=no_confirmed_splash sample=${index+1} retry=false")
            if (index > 0 && first != sample) return report("startup=window_changed retry=false")
            first = sample
            report("startup=${sample.kind} display=${sample.display} sample=${index+1}")
        }
        if (valid()) report("startup=persistent_splash local_channel_retry=${ticket(round) == round}")
    }
}
