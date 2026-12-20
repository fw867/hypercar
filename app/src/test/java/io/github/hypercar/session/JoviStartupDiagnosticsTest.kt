package io.github.hypercar.session

import io.github.hypercar.core.LinkState
import io.github.hypercar.core.PipelineDiagnostics
import io.github.hypercar.core.SessionSnapshot
import io.github.hypercar.core.VideoStats
import io.github.hypercar.session.JoviStartupDiagnostics.Desktop
import io.github.hypercar.shizuku.ExecResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class JoviStartupDiagnosticsTest {
    private val probe = JoviStartupDiagnostics
    private val engine = JoviCarLifeShortcut.ENGINE_PACKAGE
    private val launcher = "Window{ab u0 com.vivo.carlauncher/.activity.CarLauncherActivity}"
    private val info = """mBaseDisplayInfo=DisplayInfo{displayId 42, state ON, type VIRTUAL, uniqueId "virtual:test", owner $engine (uid 10123)}"""
    private val empty = """
        before 10123 223
        mixing=1
        mDisplayId=0
        mHasContent=true
        mDisplayId=42
        mIsEnabled=true
        mIsInTransition=false
        mHasContent=false
        $info
        mDisplayId=42
        Display: mDisplayId=0
        mCurrentFocus=$launcher
        mImeWindow=null  Display: mDisplayId=42
        mCurrentFocus=null
        mFocusedApp=null
        mObscuringWindow=null
        Display: mDisplayId=74
        mCurrentFocus=$launcher
        after 10123 223
    """.trimIndent()
    private fun parse(text: String) = probe.parse(ExecResult(0, text, ""), 10123)

    @Test fun onlyUniqueVivoSystemEngineQualifies() {
        val host = CarLifeShortcutHost.Jovi
        assertTrue(probe.candidate(true, host, listOf(engine)))
        assertFalse(probe.candidate(false, host, listOf(engine)))
        assertFalse(probe.candidate(true, null, listOf(engine)))
        assertFalse(probe.candidate(true, CarLifeShortcutHost.Honor, listOf(engine)))
        assertFalse(probe.candidate(true, host, listOf(HonorCarLifeShortcut.ENGINE)))
        assertFalse(probe.candidate(true, host, listOf(engine, HonorCarLifeShortcut.BAIDU)))
        assertFalse(probe.candidate(true, host, emptyList()))
    }

    @Test fun twoEmptySamplesMustBeFromTheSameSocketAndDisplay() {
        val sample = requireNotNull(parse(empty))
        assertEquals(Desktop.Empty, sample.desktop)
        assertFalse(probe.waiting(null, sample))
        assertTrue(probe.waiting(sample, parse(empty)))
        assertFalse(probe.waiting(sample, parse(empty.replace("223", "224"))))
        assertFalse(probe.waiting(sample, parse(empty.replace("42", "90002"))))
        assertFalse(probe.waiting(sample, parse(empty.replace("virtual:test", "virtual:next"))))
        assertFalse(probe.waiting(sample, null))
    }

    private val pipeline = PipelineDiagnostics(generation = 3, active = true, recordAccepted = true,
        videoChannelReady = true, writtenFrames = 1)
    private val connected = SessionSnapshot(connectionAttemptId = 8, link = LinkState.Connected("Car", 0),
        pipeline = pipeline, video = VideoStats(fps = 0, frames = 1))

    @Test fun focusLossWithContentOrDuringTransitionCannotTriggerHelp() = runTest {
        for (row in listOf(
            empty.replace("mHasContent=false", "mHasContent=true"),
            empty.replace("mHasContent=false", ""),
            empty.replace("mIsEnabled=true", "mIsEnabled=false"),
            empty.replace("mIsInTransition=false", "mIsInTransition=true"),
            empty.replace("state ON", "state OFF"),
            empty.replace("mDisplayId=42", "mDisplayId=44"),
            empty.replace("mFocusedApp=null", "mFocusedApp=ActivityRecord{ab u0 music/.Player}"),
        )) {
            val states = MutableStateFlow(connected)
            val samples = listOf(empty, row, empty, empty).iterator()
            probe.monitor(8, 10123, states, { true }, { assertFalse(states.value.showJoviHelp) }) {
                ExecResult(0, samples.next(), "")
            }
            assertTrue(samples.hasNext())
            assertFalse(states.value.showJoviHelp)
        }
    }

    @Test fun recoveryClearsAnExistingWarningAndEndsTheMonitor() = runTest {
        for (recovery in listOf(
            empty.replace("mCurrentFocus=null", "mCurrentFocus=$launcher"),
            empty.replace("mHasContent=false", "mHasContent=true"),
            empty.replace("mFocusedApp=null", "mFocusedApp=ActivityRecord{ab u0 maps/.Navigation}"),
            "DUMP TIMEOUT",
        )) {
            val states = MutableStateFlow(connected)
            val samples = listOf(empty, empty, recovery).iterator()
            val hints = mutableListOf<Boolean>()
            probe.monitor(8, 10123, states, { true }, { hints.add(states.value.showJoviHelp) }) {
                ExecResult(0, samples.next(), "")
            }
            assertEquals(listOf(false, true, false), hints)
            assertFalse(states.value.showJoviHelp)
        }
    }

    @Test fun lateDumpAndCleanupCannotTouchNewScreenAfterAQuickReturn() = runTest {
        val states = MutableStateFlow(connected)
        val reading = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var count = 0
        val job = launch {
            probe.monitor(8, 10123, states, { true }, { assertFalse(states.value.showJoviHelp) }) { valid ->
                if (++count == 2) {
                    reading.complete(Unit)
                    finish.await()
                    assertFalse(valid())
                }
                ExecResult(0, empty, "")
            }
        }
        reading.await()
        val resumed = states.value.withPipeline(pipeline.copy(screenOwned = false)).withPipeline(pipeline)
        val next = requireNotNull(resumed.newJoviProbe(8))
        states.value = resumed.beginJoviProbe(next).withJoviWaiting(next, true)
        finish.complete(Unit)
        job.join()
        assertTrue(states.value.showJoviHelp)
    }

    @Test fun launcherOrAnotherAppOnTheProjectedDisplayClearsTheHint() {
        val sample = parse(empty)
        val launched = parse(empty.replace("mCurrentFocus=null", "mCurrentFocus=$launcher"))
        assertEquals(Desktop.Launcher, launched?.desktop)
        assertFalse(probe.waiting(sample, launched))
        assertEquals(Desktop.Launcher, parse(empty.replace("mFocusedApp=null",
            "mFocusedApp=ActivityRecord{ab u0 com.vivo.carlauncher/com.vivo.carlauncher.activity.CarLauncherActivity t19}"))?.desktop)
        val map = parse(empty.replace("mObscuringWindow=null", "mObscuringWindow=Window{ab u0 maps/.Main}"))
        assertEquals(Desktop.OtherApp, map?.desktop)
        assertFalse(probe.waiting(sample, map))
    }

    @Test fun incompleteOrConflictingEvidenceIsNeverAPlaceholder() {
        val sample = parse(empty)
        for (bad in listOf(
            empty.replace("mixing=1", ""), empty.replace("mCurrentFocus=null", ""),
            empty.replace("mFocusedApp=null", ""), empty.replace("mObscuringWindow=null", ""),
            empty.replace("after 10123 223", "after 10123 224"),
            empty.replace("before 10123", "before 10001"), empty.replace("uid 10123", "uid 10002"),
            empty.replace("VIRTUAL", "INTERNAL"), empty.replace(engine, "com.baidu.carlife"),
            empty.replace("displayId 42", "displayId 0"), empty + "\n" + info.replace("42", "99"),
            empty + "\nbefore 10123 223", empty + "\nDUMP TIMEOUT"
        )) assertFalse(bad, probe.waiting(sample, parse(bad)))
        assertNull(probe.parse(ExecResult(1, empty, ""), 10123))
        assertNull(probe.parse(ExecResult(0, empty, "permission denied"), 10123))
    }
}
