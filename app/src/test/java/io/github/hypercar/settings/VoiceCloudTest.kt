package io.github.hypercar.settings

import org.junit.Assert.*
import org.junit.Test

class VoiceCloudTest {
    @Test fun credentialsOnlyFollowSameOriginEdits() {
        val original = "https://api.example.org/v1"
        assertEquals("key", voiceKeyForUrl(original, "https://API.example.org:443/v2", "key"))
        for (url in listOf("http://api.example.org", "https://api.example.org:8443",
            "https://other.example.org", "https://a@api.example.org", "", "https://")) {
            assertEquals("", voiceKeyForUrl(original, url, "key"))
        }
    }

    @Test fun legacyAsrSettingsNeverBorrowKeysForAnotherHost() {
        val llm = VoiceEndpoint("https://a.test", "secret", "chat")
        val asr = VoiceEndpoint("https://b.test", "", "speech")
        assertEquals("", asr.withFallback(llm).key)
        assertEquals("secret", VoiceEndpoint("", "", "speech").withFallback(llm).key)
        assertEquals("secret", VoiceEndpoint("https://a.test/v1", "", "speech").withFallback(llm).key)
        assertEquals("", VoiceEndpoint("", "orphan", "speech").withFallback(VoiceEndpoint(llm.url, "", "chat")).key)
    }
}
