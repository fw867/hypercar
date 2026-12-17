package io.github.hypercar.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class OpenAiChatClientTest {
    @Test
    fun parsesPlainTextAsSpeak() {
        assertEquals(
            LlmVoiceReply.Speak("今天晴，气温22度。"),
            OpenAiChatClient.parseReply("今天晴，气温22度。"),
        )
    }

    @Test
    fun parsesJsonActionReply() {
        val raw = """{"action":"navigate","target":"虹桥火车站","reply":"正在为您导航去虹桥火车站"}"""
        assertEquals(
            LlmVoiceReply.Action(CarVoiceIntent.Navigate("虹桥火车站"), "正在为您导航去虹桥火车站"),
            OpenAiChatClient.parseReply(raw),
        )
    }

    @Test
    fun parsesMarkdownFencedJsonAction() {
        val raw = "```json\n{\"action\":\"music_next\",\"reply\":\"好的，切下一首\"}\n```"
        assertEquals(
            LlmVoiceReply.Action(CarVoiceIntent.MusicNext, "好的，切下一首"),
            OpenAiChatClient.parseReply(raw),
        )
    }

    @Test
    fun fallsBackToSpeakOnMalformedJson() {
        val raw = "{not valid json"
        assertEquals(LlmVoiceReply.Speak(raw), OpenAiChatClient.parseReply(raw))
    }
}
