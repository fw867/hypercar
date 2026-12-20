package io.github.hypercar.settings

import java.net.URI

internal class VoiceEndpoint(val url: String, val key: String, val model: String) {
    fun withFallback(llm: VoiceEndpoint): VoiceEndpoint {
        if (url.isBlank()) return VoiceEndpoint(llm.url, llm.key, model)
        return VoiceEndpoint(url, key.ifBlank { voiceKeyForUrl(llm.url, url, llm.key) }, model)
    }
}

internal class VoiceCloud(val llm: VoiceEndpoint, val asr: VoiceEndpoint)

internal fun voiceKeyForUrl(oldUrl: String, newUrl: String, key: String): String {
    fun origin(raw: String): Triple<String, String, Int>? {
        val uri = runCatching { URI(raw.trim()).parseServerAuthority() }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        val defaultPort = when (scheme) {
            "https" -> 443
            "http" -> 80
            else -> return null
        }
        val host = uri.host?.lowercase() ?: return null
        if (uri.rawUserInfo != null || uri.port !in -1..65535) return null
        return Triple(scheme, host, if (uri.port == -1) defaultPort else uri.port)
    }
    val old = origin(oldUrl) ?: return ""
    return if (old == origin(newUrl)) key else ""
}
