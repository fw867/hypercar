package io.github.hypercar.core

import org.junit.Assert.*
import org.junit.Test

class SystemCarLifeHintTest {
    private val ready = PipelineDiagnostics(active = true, recordAccepted = true, videoChannelReady = true)
    private val connected = SessionSnapshot(connectionAttemptId = 8, link = LinkState.Connected("BMW", 0), pipeline = ready)

    @Test fun lowFrameRateOrStillImagesAloneNeverTriggerJoviHelp() {
        val video = connected.withPipeline(ready.copy(generation = 5, writtenFrames = 1))
        for (fps in listOf(0, 1, 6, 7, 30)) {
            val live = video.withMediaStats(VideoStats(fps = fps, frames = 1), AudioStats())
            assertFalse(live.showJoviHelp)
            val probe = requireNotNull(live.newJoviProbe(8))
            val waiting = live.beginJoviProbe(probe).withJoviWaiting(probe, true)
            assertTrue(waiting.showJoviHelp)
            assertFalse(waiting.showCarLifeHelp)
            assertFalse(waiting.withJoviWaiting(probe, false).showJoviHelp)
            assertEquals(live.pipeline, waiting.pipeline)
        }
        assertNull(connected.newJoviProbe(8))
    }

    @Test fun delayedJoviResultsCannotSetOrClearAnotherAttemptsHint() {
        val first = ready.copy(generation = 5, writtenFrames = 1)
        val initial = connected.withPipeline(first)
        val old = requireNotNull(initial.newJoviProbe(8))
        val hint = initial.beginJoviProbe(old).withJoviWaiting(old, true)
        assertTrue(hint.showJoviHelp)
        assertFalse(hint.copy(link = LinkState.Idle).showJoviHelp)
        assertFalse(hint.copy(link = LinkState.Connected("BMW", 1)).showJoviHelp)
        val next = hint.withPipeline(first.copy(generation = 6))
        assertFalse(next.withJoviWaiting(old, true).showJoviHelp)
        val reconnect = next.copy(connectionAttemptId = 9)
        assertNull(reconnect.newJoviProbe(8))
        val new = requireNotNull(reconnect.newJoviProbe(9))
        val fresh = reconnect.beginJoviProbe(new).withJoviWaiting(new, true)
        assertTrue(fresh.withJoviWaiting(old, false).endJoviProbe(old).showJoviHelp)
    }

    @Test fun losingTheScreenBreaksContinuityEvenWhenTheEngineIsReused() {
        val readyVideo = ready.copy(generation = 7, writtenFrames = 10)
        val live = connected.withPipeline(readyVideo)
        val old = requireNotNull(live.newJoviProbe(8))
        val hint = live.beginJoviProbe(old).withJoviWaiting(old, true)
        for (gap in listOf(readyVideo.copy(screenOwned = false), readyVideo.copy(active = false),
                readyVideo.copy(writtenFrames = 1), readyVideo.copy(rebuilds = 1),
                readyVideo.copy(videoChannelReady = false), readyVideo.copy(videoProjectionFailed = true))) {
            val restored = hint.withPipeline(gap).withPipeline(readyVideo)
            assertFalse(restored.showJoviHelp)
            assertFalse(restored.withJoviWaiting(old, true).showJoviHelp)
            val new = requireNotNull(restored.newJoviProbe(8))
            val fresh = restored.beginJoviProbe(new).withJoviWaiting(new, true)
            assertTrue(fresh.endJoviProbe(old).showJoviHelp)
        }
    }

    @Test fun onlyCurrentSystemStartupRefusalShowsTheShortcut() {
        assertFalse(connected.showCarLifeHelp)
        assertFalse(connected.withCarLifeRefusal(7, "system_carlife").showCarLifeHelp)
        assertFalse(connected.withCarLifeRefusal(8, "carwith").showCarLifeHelp)
        val waiting = connected.copy(pipeline = PipelineDiagnostics()).withCarLifeRefusal(8, "system_carlife")
        assertFalse(waiting.showCarLifeHelp)
        val live = waiting.withPipeline(ready)
        assertTrue(live.showCarLifeHelp)
        assertFalse(live.copy(connectionAttemptId = 9).showCarLifeHelp)
        assertFalse(live.copy(link = LinkState.Idle).showCarLifeHelp)
        assertFalse(live.copy(pipeline = ready.copy(screenOwned = false)).showCarLifeHelp)
    }

    @Test fun aDelayedRefusalAfterCountersResetCannotReopenTheHint() {
        val recovered = connected.withPipeline(ready.copy(sourceUnits = 1)).withPipeline(ready)
        assertFalse(recovered.withCarLifeRefusal(8, "system_carlife").showCarLifeHelp)
        val newAttempt = recovered.copy(connectionAttemptId = 9)
        assertTrue(newAttempt.withCarLifeRefusal(9, "system_carlife").showCarLifeHelp)
    }

    @Test fun aReactivatedEngineCannotInheritAnEarlierRefusal() {
        val refused = connected.withPipeline(ready.copy(generation = 4)).withCarLifeRefusal(8, "system_carlife")
        val reconnect = ready.copy(generation = 5)
        assertFalse(refused.withPipeline(reconnect).showCarLifeHelp)
        assertFalse(refused.withPipeline(ready.copy(active = false)).withPipeline(reconnect).showCarLifeHelp)
        assertTrue(refused.withPipeline(reconnect).withCarLifeRefusal(8, "system_carlife").showCarLifeHelp)
    }

    @Test fun writtenFrameHeartbeatBeforeNextPipelineSampleAlsoClearsTheWarning() {
        val waiting = connected.withCarLifeRefusal(8, "system_carlife")
        val audio = AudioStats(playing = true)
        assertTrue(waiting.withMediaStats(VideoStats(), audio).showCarLifeHelp)
        val recovered = waiting.withMediaStats(VideoStats(frames = 1), audio)
        assertFalse(recovered.showCarLifeHelp)
        assertEquals(audio, recovered.audio)
        assertEquals(1L, recovered.video.frames)
        assertFalse(recovered.withPipeline(ready).withCarLifeRefusal(8, "system_carlife").showCarLifeHelp)
    }

    @Test fun firstSourceFrameClearsHelpEvenAfterScreenRebuild() {
        val warning = connected.withCarLifeRefusal(8, "system_carlife")
        val recovered = warning.withPipeline(ready.copy(sourceUnits = 1))
        assertFalse(recovered.showCarLifeHelp)
        assertFalse(recovered.withCarLifeRefusal(8, "system_carlife").withPipeline(ready).showCarLifeHelp)
        assertFalse(warning.withPipeline(ready.copy(writtenFrames = 1)).withPipeline(ready).showCarLifeHelp)
    }
}
