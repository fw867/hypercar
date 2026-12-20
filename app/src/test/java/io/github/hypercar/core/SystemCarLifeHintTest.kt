package io.github.hypercar.core

import org.junit.Assert.*
import org.junit.Test

class SystemCarLifeHintTest {
    private val ready = PipelineDiagnostics(active = true, recordAccepted = true, videoChannelReady = true)
    private val connected = SessionSnapshot(connectionAttemptId = 8, link = LinkState.Connected("BMW", 0), pipeline = ready)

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
