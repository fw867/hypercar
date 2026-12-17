package io.github.hypercar.voice

import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal interface VoiceAsrEngine {
    suspend fun transcribe(pcm16kMono: ShortArray): String
    fun close() {}
}

/**
 * OpenAI 兼容云端语音转文字：
 * - 标准接口：POST `{baseUrl}/audio/transcriptions`（硅基流动、OpenAI、Groq 等）
 * - 全模态接口：POST `{baseUrl}/chat/completions` + `audio_url` Base64 WAV（小米 MiMo 等全模态模型）
 */
internal class OpenAiCompatibleAsr(
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String,
    private val language: String = "zh",
) : VoiceAsrEngine {

    override suspend fun transcribe(pcm16kMono: ShortArray): String = withContext(Dispatchers.IO) {
        require(baseUrl.isNotBlank()) { "未配置云端 ASR 接口地址" }
        require(apiKey.isNotBlank()) { "未配置云端 ASR API Key" }
        val wav = VoiceAudioOutput.encodeWav(pcm16kMono, sampleRate = 16_000, channels = 1)
        if (usesOmnimodalChatAsr(baseUrl, model)) {
            transcribeViaOmnimodalChat(wav)
        } else {
            transcribeViaMultipartEndpoint(wav)
        }
    }

    private fun transcribeViaMultipartEndpoint(wav: ByteArray): String {
        val isDeepSeek = baseUrl.lowercase().contains("deepseek.com")
        val endpoint = normalizeTranscriptionsUrl(baseUrl)
        val boundary = "----HyperCarAsr${UUID.randomUUID().toString().replace("-", "")}"

        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 8_000
            readTimeout = 20_000
            doOutput = true
            setRequestProperty("Authorization", "Bearer ${apiKey.trim()}")
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }
        try {
            DataOutputStream(conn.outputStream).use { out ->
                if (!isDeepSeek) {
                    fun field(name: String, value: String) {
                        out.writeBytes("--$boundary\r\n")
                        out.writeBytes("Content-Disposition: form-data; name=\"$name\"\r\n\r\n")
                        out.write(value.toByteArray(Charsets.UTF_8))
                        out.writeBytes("\r\n")
                    }
                    field("model", model.ifBlank { "whisper-1" })
                    if (language.isNotBlank()) field("language", language)
                    field("response_format", "json")
                }

                out.writeBytes("--$boundary\r\n")
                out.writeBytes("Content-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\n")
                out.writeBytes("Content-Type: audio/wav\r\n\r\n")
                out.write(wav)
                out.writeBytes("\r\n--$boundary--\r\n")
                out.flush()
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            io.github.hypercar.session.HyperCarRepo.log(
                "VOICE-ASR: multipart endpoint=$endpoint model=$model wavBytes=${wav.size} http=$code body=${body.take(240)}"
            )
            if (code !in 200..299) {
                throw IllegalStateException("云端 ASR 请求失败 HTTP $code: ${body.take(160)}")
            }
            return JSONObject(body).optString("text", "").trim()
        } finally {
            conn.disconnect()
        }
    }

    /** 通过 OpenAI 兼容 `/chat/completions` 的全模态音频输入完成语音转写（适用于小米 MiMo 等）。 */
    private fun transcribeViaOmnimodalChat(wav: ByteArray): String {
        val endpoint = OpenAiChatClient.normalizeChatUrl(baseUrl)
        val b64 = Base64.getEncoder().encodeToString(wav)
        val content = JSONArray().apply {
            put(JSONObject().put("type", "text").put("text", "请直接把这段语音准确转写为纯文字，不要添加任何解释、引号或额外内容。"))
            put(
                JSONObject()
                    .put("type", "audio_url")
                    .put("audio_url", JSONObject().put("url", "data:audio/wav;base64,$b64")),
            )
        }
        val payload = JSONObject().apply {
            put("model", model.ifBlank { "mimo-v2.6-flash" })
            put("temperature", 0.0)
            put("max_tokens", 512)
            if (baseUrl.lowercase().contains("xiaomimimo.com")) {
                put("thinking", JSONObject().put("type", "disabled"))
            }
            put("messages", JSONArray().apply {
                put(JSONObject().put("role", "user").put("content", content))
            })
        }.toString()

        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 8_000
            readTimeout = 20_000
            doOutput = true
            setRequestProperty("Authorization", "Bearer ${apiKey.trim()}")
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        try {
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            io.github.hypercar.session.HyperCarRepo.log(
                "VOICE-ASR: omni endpoint=$endpoint model=$model wavBytes=${wav.size} http=$code body=${body.take(240)}"
            )
            if (code !in 200..299) {
                throw IllegalStateException("云端语音识别失败 HTTP $code: ${body.take(160)}")
            }
            val msg = JSONObject(body)
                .optJSONArray("choices")
                ?.optJSONObject(0)
                ?.optJSONObject("message")
            return msg?.optString("content", "")
                .orEmpty()
                .replace(Regex("<think>[\\s\\S]*?</think>"), "")
                .trim()
                .trim('"', '“', '”')
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        internal fun usesOmnimodalChatAsr(baseUrl: String, model: String): Boolean {
            val u = baseUrl.lowercase()
            val m = model.lowercase()
            return u.contains("xiaomimimo.com") || m.startsWith("mimo-") || m.contains("omni")
        }

        fun normalizeTranscriptionsUrl(baseUrl: String): String {
            val trimmed = baseUrl.trim().trimEnd('/')
            if (trimmed.lowercase().contains("deepseek.com")) {
                return when {
                    trimmed.endsWith("/tools/asr") -> trimmed
                    trimmed.endsWith("/v1") -> "$trimmed/tools/asr"
                    else -> "$trimmed/v1/tools/asr"
                }
            }
            return when {
                trimmed.endsWith("/audio/transcriptions") -> trimmed
                trimmed.endsWith("/v1") -> "$trimmed/audio/transcriptions"
                else -> "$trimmed/v1/audio/transcriptions"
            }
        }
    }
}
