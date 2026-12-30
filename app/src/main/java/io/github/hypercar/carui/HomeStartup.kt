package io.github.hypercar.carui

import io.github.hypercar.core.HomeStartIssue
import io.github.hypercar.core.LinkState
import io.github.hypercar.core.SessionSnapshot
import io.github.hypercar.spike.CALLBACK_TIMEOUT
import io.github.hypercar.spike.SHARED_REUSED
import kotlinx.coroutines.delay

/** A late recording can miss the entire home launch. Report only current, in-memory facts. */
internal fun SessionSnapshot.homeRecordingSummary(
    attempt: Long, engine: Long, running: Boolean, displayId: Int,
): String? {
    if (!logRecording || attempt <= 0 || engine <= 0 || connectionAttemptId != attempt ||
        link !is LinkState.Connected) return null
    val output = when {
        !running -> "inactive"
        displayId == DirectCarHome.OUTPUT_ID -> "direct"
        displayId > 0 -> "virtual"
        else -> "unknown"
    }
    val video = if (pipeline.active) {
        "generation=${pipeline.generation} owned=${pipeline.screenOwned} ready=${pipeline.videoChannelReady} " +
            "sourceUnits=${pipeline.sourceUnits} written=${pipeline.writtenFrames}"
    } else "pipeline=inactive"
    return "CARUI-START: attempt=$attempt engine=$engine stage=recording_enabled shizuku=$shizukuReady " +
        "issue=${homeStartIssue?.name ?: "none"} output=$output $video"
}

internal class HomeStartFailure(val stage: Stage, detail: String) : IllegalStateException(detail) {
    enum class Stage { BIND, PREPARE, DISPLAY, UNCONFIRMED, OUTPUT }
    val issue get() = if (stage == Stage.BIND) HomeStartIssue.SHELL else HomeStartIssue.DISPLAY

    val retryable get() = when (stage) {
        Stage.BIND -> message == CALLBACK_TIMEOUT
        Stage.PREPARE, Stage.DISPLAY -> true
        Stage.UNCONFIRMED, Stage.OUTPUT -> false
    }
}

// A shared binder can die between connect() releasing its mutex and reading the owner.
// Only this fast path skipped an actual bind. Never repeat a timed-out RPC here.
internal suspend fun <T : Any> bindHomeService(
    reuse: Boolean, current: () -> Boolean, owner: () -> T?, connect: suspend (Boolean) -> String,
): Pair<String, T?> {
    val status = connect(reuse)
    val bound = owner()
    if (bound != null || !reuse || status != SHARED_REUSED || !current()) return status to bound
    return connect(false) to owner()
}

/** One budget for the initial CarPlay desktop, including transitions from bind to display failure.
 * The caller owns the lifecycle ticket throughout. Never retry a transport or an audio operation. */
internal suspend fun startHomeWithRecovery(
    current: () -> Boolean,
    verify: () -> Boolean,
    notify: (HomeStartIssue?) -> Unit,
    log: (String) -> Unit,
    launch: suspend (round: Int) -> String,
): String? {
    var round = 1
    while (current()) {
        try {
            val result = launch(round)
            if (!current()) return null
            if (round > 1) log("stage=recovered round=$round")
            notify(null)
            return result
        } catch (failure: HomeStartFailure) {
            if (!current()) return null
            val wait = when {
                !failure.retryable -> 0L
                round == 1 -> 800L
                round == 2 -> 2_000L
                else -> 0L
            }
            log("stage=${failure.stage} round=$round retryMs=$wait reason=${failure.message}")
            if (wait == 0L) {
                notify(failure.issue)
                throw failure
            }
            notify(HomeStartIssue.RETRYING)
            delay(wait)
            if (!current()) return null
            val authorized = verify()
            if (!current()) return null
            if (!authorized) {
                log("stage=grant_unavailable round=$round")
                notify(HomeStartIssue.SHELL)
                throw failure
            }
            round++
        }
    }
    return null
}
