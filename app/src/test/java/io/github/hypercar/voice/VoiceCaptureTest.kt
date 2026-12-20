package io.github.hypercar.voice

import io.github.hypercar.carui.CarMediaKeys
import io.github.hypercar.carui.VoiceMusicResume
import org.junit.Assert.*
import org.junit.Test

class VoiceCaptureTest {
    @Test fun onlyResumeThePausedPlayerBeforeAnotherControlOrReceiverTake() {
        val paused = CarMediaKeys.Receipt(5, 9, 10, 12)
        val resume = VoiceMusicResume(paused, 3)
        assertTrue(resume.matches(paused.copy(timeMs = 100), 3))
        assertFalse(resume.matches(paused.copy(selection = 11), 3))
        assertFalse(resume.matches(paused.copy(generation = 6), 3))
        assertFalse(resume.matches(paused.copy(engine = 13), 3))
        assertFalse(resume.matches(paused, 4))
        assertFalse(CarVoiceIntent.MusicPause.allowsMusicResume())
        assertFalse(CarVoiceIntent.CallNumber("123").allowsMusicResume())
        assertFalse(CarVoiceIntent.AnswerCall.allowsMusicResume())
        assertTrue(CarVoiceIntent.NavigateHome.allowsMusicResume())
        assertTrue(CarVoiceIntent.MusicNext.allowsMusicResume())
    }

    @Test fun cancelledCaptureRejectsFirstPcmFallbackAndLateEndAfterRestart() {
        val capture = VoiceCapture()
        val first = capture.begin(7)
        assertTrue(capture.accepts(7, first))
        capture.clear()
        assertFalse(capture.accepts(7, first))
        assertFalse(capture.accepts(7, 0L))
        val next = capture.begin(7)
        assertFalse(capture.accepts(7, first))
        assertFalse(capture.accepts(8, next))
        assertTrue(capture.accepts(7, next))
    }

    @Test fun shortAudioReleasesFocusOnceAndDoesNotStartRecognition() {
        val releases = mutableListOf<Boolean>()
        assertTrue(VoiceAssistantController.finishShortRecording(3999) { releases.add(it) })
        assertFalse(VoiceAssistantController.finishShortRecording(4000) { releases.add(it) })
        assertEquals(listOf(true), releases)
    }

    @Test fun cancelledRecognitionCannotPublishTranscriptOrExecuteAnAction() = kotlinx.coroutines.runBlocking {
        for (boundary in listOf("VOICE-ASR: start", "VOICE-ASR: ok")) {
            var current = true
            val calls = mutableListOf<String>()
            VoiceAssistantController.executeUtteranceTurn(
                samples16k = ShortArray(5000),
                isCurrent = { current },
                transcribe = {
                    calls.add("transcribe")
                    Result.success("播放音乐")
                },
                executeIntent = { calls.add("intent"); VoiceActionResult(true, "ok") },
                askLlm = { calls.add("request"); null },
                synthesizeTts = { calls.add("speech"); null },
                playTts = { calls.add("playback") },
                releaseFocus = { calls.add("release") },
                scheduleDismiss = { calls.add("dismiss") },
                showError = { calls.add("error") },
                log = {
                    if (it.startsWith(boundary)) {
                        current = false
                        VoiceAssistantController.cancel()
                    }
                },
            )
            assertFalse(current)
            assertEquals(if (boundary.endsWith("ok")) listOf("transcribe") else emptyList(), calls)
            assertEquals(VoiceUiState(), VoiceAssistantController.state.value)
        }
    }

    @Test fun oldReplyCannotStartWriteOrStopAfterNewReplyOnSameEngine() {
        val events = mutableListOf<String>()
        fun reply() = VoiceReplyPlayback(
            owner = 7L,
            startAudio = { owner, _, _ -> events.add("start:$owner") },
            pushAudio = { _, chunk, _, _ -> events.add("write:" + chunk.single()) },
            stopAudio = { owner -> events.add("stop:$owner") },
        )
        val pending = reply()
        pending.close()
        val old = reply()
        assertTrue(old.start(16000, 1))
        old.close()
        val next = reply()
        assertTrue(next.start(16000, 1))
        assertFalse(pending.start(16000, 1))
        assertFalse(old.push(shortArrayOf(1), 16000, 1))
        old.close()
        assertTrue(next.push(shortArrayOf(2), 16000, 1))
        next.close()
        assertEquals(listOf("start:7", "stop:7", "start:7", "write:2", "stop:7"), events)
    }
}
