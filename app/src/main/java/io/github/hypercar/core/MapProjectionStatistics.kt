package io.github.hypercar.core

import kotlinx.coroutines.CompletableDeferred

/** Measures the fullscreen projection surface without waiting for GPU fences or encoder callbacks. */
internal class MapProjectionStatistics(private val clockNs: () -> Long = System::nanoTime) {
    class Run(val engineToken: Long, val startedAtNs: Long) {
        private val firstFrame = CompletableDeferred<Long>()
        suspend fun awaitFirstFrame(): Long = firstFrame.await()
        fun recordFirstFrame(atNs: Long) {
            firstFrame.complete(atNs)
        }
    }

    companion object {
        const val WINDOW_NS = 5_000_000_000L
        private const val SUBMISSION_HISTORY_SIZE = 1024
        private const val EMPTY_PTS = Long.MIN_VALUE
    }

    data class Window(
        val startedAtNs: Long,
        val elapsedNs: Long,
        val sourceFrames: Long,
        val compositeFrames: Long,
        val encodedFrames: Long,
        val compositeUs: Timing?,
        val encoderSubmitUs: Timing?,
    ) {
        fun fps(frames: Long): Long = (frames * 1_000_000_000L + elapsedNs / 2) / elapsedNs
    }

    data class Timing(val average: Long, val max: Long)

    @Volatile var currentRun: Run? = null
        private set
    private var sampledAtNs: Long? = null
    private var reportedFullWindow = false
    private var sourceFrames = 0L
    private var compositeFrames = 0L
    private var encodedFrames = 0L
    private val submissionPtsUs = LongArray(SUBMISSION_HISTORY_SIZE) { EMPTY_PTS }
    private var submissionCursor = 0
    private var pendingSubmissions = 0
    private var lastSubmissionPtsUs = EMPTY_PTS
    private var compositeTotalNs = 0L
    private var compositeMaxNs = 0L
    private var submitTotalNs = 0L
    private var submitMaxNs = 0L

    @Synchronized fun start(engineToken: Long): Run {
        val run = Run(engineToken, clockNs())
        resetWindow(null)
        reportedFullWindow = false
        submissionPtsUs.fill(EMPTY_PTS)
        submissionCursor = 0
        pendingSubmissions = 0
        lastSubmissionPtsUs = EMPTY_PTS
        currentRun = run
        return run
    }

    @Synchronized fun stop() {
        currentRun = null
    }

    @Synchronized fun finish(run: Run): Window? {
        if (currentRun !== run) return null
        currentRun = null
        val start = sampledAtNs ?: return null
        val elapsedNs = (clockNs() - start).coerceAtLeast(0)
        val hasSamples = sourceFrames > 0 || compositeFrames > 0 || encodedFrames > 0
        if (!hasSamples || (elapsedNs < WINDOW_NS && !reportedFullWindow)) return null
        return snapshot(start, elapsedNs)
    }

    @Synchronized fun sourceFrame(nowNs: Long) {
        if (observe(nowNs) != null) sourceFrames++
    }

    // Evaluate the page check on the GL worker, outside the statistics lock. runForFrame
    // then verifies the run again under lock before consuming any pending source frame.
    fun acceptsRefresh(run: Run, current: () -> Boolean) = currentRun === run && current()

    @Synchronized fun runForFrame(frameAtNs: Long, refreshRun: Run? = null): Run? {
        if (refreshRun != null && currentRun !== refreshRun) return null
        return observe(frameAtNs)
    }

    private fun observe(frameAtNs: Long): Run? {
        val run = currentRun?.takeIf { frameAtNs >= it.startedAtNs } ?: return null
        // If a retired swap still occupies the GL thread, exclude that idle interval.
        if (sampledAtNs == null) {
            sampledAtNs = frameAtNs
            run.recordFirstFrame(frameAtNs)
        }
        return run
    }

    @Synchronized fun submissionStarted(run: Run, drawAtNs: Long) {
        if (currentRun !== run) return
        val ptsUs = drawAtNs / 1_000
        // MediaCodec exposes whole microseconds and can report a PTS more than once.
        if (ptsUs <= lastSubmissionPtsUs) return
        lastSubmissionPtsUs = ptsUs
        val slot = if (pendingSubmissions == submissionPtsUs.size) {
            // Bound the tracker if the codec leaves too many submissions without outputs.
            submissionPtsUs.indices.minBy { submissionPtsUs[it] }
        } else {
            while (submissionPtsUs[submissionCursor] != EMPTY_PTS) {
                submissionCursor = (submissionCursor + 1) % submissionPtsUs.size
            }
            pendingSubmissions++
            submissionCursor
        }
        submissionPtsUs[slot] = ptsUs
        submissionCursor = (slot + 1) % submissionPtsUs.size
    }

    @Synchronized fun submitted(run: Run, drawAtNs: Long, submitAtNs: Long, finishedAtNs: Long) {
        if (currentRun !== run) return
        val compositeNs = submitAtNs - drawAtNs
        val submitNs = finishedAtNs - submitAtNs
        compositeFrames++
        compositeTotalNs += compositeNs
        compositeMaxNs = maxOf(compositeMaxNs, compositeNs)
        submitTotalNs += submitNs
        submitMaxNs = maxOf(submitMaxNs, submitNs)
    }

    @Synchronized fun encodedFrame(run: Run, presentationTimeUs: Long): Boolean {
        if (currentRun !== run || pendingSubmissions == 0 || presentationTimeUs == EMPTY_PTS) {
            return false
        }
        // A MediaCodec repeat can have a newer PTS without a new EGL submission.
        for (offset in 1..submissionPtsUs.size) {
            val slot = (submissionCursor + submissionPtsUs.size - offset) % submissionPtsUs.size
            if (submissionPtsUs[slot] != presentationTimeUs) continue
            submissionPtsUs[slot] = EMPTY_PTS
            pendingSubmissions--
            encodedFrames++
            return true
        }
        return false
    }

    @Synchronized fun sample(run: Run, windowStartNs: Long, nowNs: Long): Window? {
        val elapsedNs = nowNs - windowStartNs
        if (currentRun !== run || sampledAtNs != windowStartNs || elapsedNs < WINDOW_NS) return null
        val window = snapshot(windowStartNs, elapsedNs)
        resetWindow(nowNs)
        reportedFullWindow = true
        return window
    }

    private fun snapshot(startNs: Long, elapsedNs: Long): Window =
        Window(startNs, elapsedNs, sourceFrames, compositeFrames, encodedFrames,
            timing(compositeTotalNs, compositeMaxNs), timing(submitTotalNs, submitMaxNs))

    private fun timing(totalNs: Long, maxNs: Long): Timing? = if (compositeFrames == 0L) null
        else Timing(totalNs / compositeFrames / 1_000, maxNs / 1_000)

    private fun resetWindow(nowNs: Long?) {
        sampledAtNs = nowNs
        sourceFrames = 0L
        compositeFrames = 0L
        encodedFrames = 0L
        compositeTotalNs = 0L
        compositeMaxNs = 0L
        submitTotalNs = 0L
        submitMaxNs = 0L
    }
}
