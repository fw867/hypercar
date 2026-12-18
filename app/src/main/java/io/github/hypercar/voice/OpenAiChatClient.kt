package io.github.hypercar.voice

import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal sealed interface LlmVoiceReply {
    data class Speak(val text: String) : LlmVoiceReply
    data class Action(val intent: CarVoiceIntent, val speakText: String? = null) : LlmVoiceReply
}

/**
 * OpenAI 兼容 Chat Completions 客户端（仅使用 JDK HttpURLConnection + org.json）。
 * 支持纯口语问答回复，也支持把复杂车载口语表达映射回本地导航/音乐/电话动作。
 */
internal object OpenAiChatClient {

    private const val SYSTEM_PROMPT = """你是运行在车载中控屏上的语音助手。请严格遵守：
1. 回复必须简短、自然、适合驾驶时语音播报，一般不超过两句话，不要使用 Markdown 符号、列表符号或表情。
2. 如果用户意图是导航、音乐控制或打电话，请只返回一行 JSON（不要加代码块标记）：
   - 导航：{"action":"navigate","target":"目的地名称","reply":"好的，正在导航到目的地名称"}
   - 取消导航：{"action":"stop_navigation","reply":"好的，已退出导航"}
   - 播放/继续音乐：{"action":"music_play","reply":"好的，继续播放"}
   - 暂停音乐：{"action":"music_pause","reply":"好的，已暂停"}
   - 下一首：{"action":"music_next","reply":"好的，下一首"}
   - 上一首：{"action":"music_prev","reply":"好的，上一首"}
   - 搜歌播放：{"action":"music_search","target":"歌名或歌手","reply":"好的，为你播放歌名或歌手"}
   - 打电话：{"action":"call_contact","target":"联系人或号码","reply":"好的，正在呼叫联系人"}
3. 其他百科、天气思路、闲聊等直接用简短中文口语回答即可。"""

    fun normalizeChatUrl(baseUrl: String): String {
        val trimmed = baseUrl.trim().trimEnd('/')
        return when {
            trimmed.endsWith("/chat/completions") -> trimmed
            trimmed.endsWith("/v1") -> "$trimmed/chat/completions"
            else -> "$trimmed/v1/chat/completions"
        }
    }

    internal fun isLocalEndpoint(baseUrl: String): Boolean {
        val trimmed = baseUrl.trim().lowercase()
        return trimmed.contains("localhost") ||
            trimmed.contains("127.0.0.1") ||
            trimmed.contains("192.168.") ||
            trimmed.contains("10.")
    }

    suspend fun ask(
        baseUrl: String,
        apiKey: String,
        model: String,
        userText: String,
        log: (String) -> Unit = io.github.hypercar.session.HyperCarRepo::log,
    ): LlmVoiceReply =
        withContext(Dispatchers.IO) {
            if (baseUrl.isBlank() || model.isBlank() || (apiKey.isBlank() && !isLocalEndpoint(baseUrl))) {
                throw VoiceConfigException("未完整配置 LLM 参数")
            }
            val endpoint = normalizeChatUrl(baseUrl)
            val payload = JSONObject().apply {
                put("model", model.trim())
                put("temperature", 0.3)
                put("max_tokens", 512)
                if (baseUrl.lowercase().contains("xiaomimimo.com")) {
                    put("thinking", JSONObject().put("type", "disabled"))
                }
                put("messages", JSONArray().apply {
                    put(JSONObject().put("role", "system").put("content", SYSTEM_PROMPT))
                    put(JSONObject().put("role", "user").put("content", userText))
                })
            }.toString()
            val startedAt = System.nanoTime()

            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8_000
                readTimeout = 20_000
                doOutput = true
                if (apiKey.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${apiKey.trim()}")
                }
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            try {
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                val elapsedMs = ((System.nanoTime() - startedAt) / 1_000_000L).coerceAtLeast(0L)
                log(
                    "VOICE-LLM: endpoint=${OpenAiCompatibleAsr.sanitizeEndpointForLog(endpoint)} model=${model.trim()} http=$code elapsedMs=$elapsedMs",
                )
                if (code !in 200..299) {
                    throw VoiceServiceException("LLM 请求失败 HTTP $code", httpCode = code, elapsedMs = elapsedMs)
                }
                val json = runCatching { JSONObject(body) }.getOrElse {
                    throw VoiceServiceException("LLM 响应解析失败 HTTP $code", httpCode = code, elapsedMs = elapsedMs)
                }
                val content = json
                    .optJSONArray("choices")
                    ?.optJSONObject(0)
                    ?.optJSONObject("message")
                    ?.optString("content", "")
                    .orEmpty()
                    .trim()
                parseReply(content)
            } finally {
                conn.disconnect()
            }
        }

    suspend fun testConnection(baseUrl: String, apiKey: String, model: String): Result<String> = runCatching {
        when (val reply = ask(baseUrl, apiKey, model, "请回复：连接正常")) {
            is LlmVoiceReply.Speak -> reply.text.ifBlank { "连接正常" }
            is LlmVoiceReply.Action -> reply.speakText ?: "连接正常"
        }
    }

    internal fun parseReply(raw: String): LlmVoiceReply {
        val text = raw.trim()
            .removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        if (text.startsWith("{") && text.endsWith("}")) {
            val json = runCatching { JSONObject(text) }.getOrNull()
            if (json != null) {
                val action = json.optString("action").trim()
                val target = json.optString("target").trim()
                val reply = json.optString("reply").trim().ifBlank { null }
                val intent: CarVoiceIntent? = when (action) {
                    "navigate" -> target.takeIf { it.isNotBlank() }?.let { CarVoiceIntent.Navigate(it) }
                    "stop_navigation" -> CarVoiceIntent.StopNavigation
                    "music_play" -> CarVoiceIntent.MusicPlay
                    "music_pause" -> CarVoiceIntent.MusicPause
                    "music_next" -> CarVoiceIntent.MusicNext
                    "music_prev" -> CarVoiceIntent.MusicPrevious
                    "music_search" -> target.takeIf { it.isNotBlank() }?.let { CarVoiceIntent.MusicSearch(it) }
                    "call_contact" -> target.takeIf { it.isNotBlank() }?.let {
                        val digits = it.filter { c -> c.isDigit() || c == '+' }
                        if (digits.length >= 3 && digits.length == it.replace(" ", "").replace("-", "").length) {
                            CarVoiceIntent.CallNumber(digits)
                        } else CarVoiceIntent.CallContact(it)
                    }
                    else -> null
                }
                if (intent != null) return LlmVoiceReply.Action(intent, reply)
            }
        }
        return LlmVoiceReply.Speak(cleanForSpeech(text))
    }

    private fun cleanForSpeech(text: String): String = text
        .replace(Regex("[*#`~>]"), "")
        .replace(Regex("\\s+"), " ")
        .trim()
        .take(220)
}
