package io.github.hypercar.voice

import io.github.hypercar.session.HyperCarRepo
import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceLogPrivacyTest {

    @After
    fun tearDown() {
        VoiceAssistantController.cancel()
    }

    private fun withMockServer(
        handler: (path: String, requestBody: String) -> Pair<Int, String>,
        block: suspend (baseUrl: String) -> Unit,
    ) = runBlocking {
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val running = AtomicBoolean(true)
        val worker = Thread {
            while (running.get()) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                socket.use { conn ->
                    val input = BufferedInputStream(conn.getInputStream())
                    val headerBuf = StringBuilder()
                    var prev = 0
                    var prev2 = 0
                    var prev3 = 0
                    while (true) {
                        val b = input.read()
                        if (b == -1) break
                        headerBuf.append(b.toChar())
                        if (prev3 == '\r'.code && prev2 == '\n'.code && prev == '\r'.code && b == '\n'.code) break
                        prev3 = prev2
                        prev2 = prev
                        prev = b
                    }
                    val lines = headerBuf.toString().split("\r\n")
                    val path = lines.firstOrNull()?.split(" ")?.getOrNull(1)?.substringBefore('?').orEmpty()
                    val contentLength = lines.drop(1)
                        .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                        ?.substringAfter(':')
                        ?.trim()
                        ?.toIntOrNull()
                        ?: 0
                    val bodyBytes = ByteArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = input.read(bodyBytes, read, contentLength - read)
                        if (n <= 0) break
                        read += n
                    }
                    val (status, respBody) = handler(path, String(bodyBytes, 0, read, Charsets.UTF_8))
                    val respBytes = respBody.toByteArray(Charsets.UTF_8)
                    val out = conn.getOutputStream()
                    val head = "HTTP/1.1 $status OK\r\n" +
                        "Content-Type: application/json; charset=utf-8\r\n" +
                        "Content-Length: ${respBytes.size}\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(head.toByteArray(Charsets.US_ASCII))
                    out.write(respBytes)
                    out.flush()
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            val baseUrl = "http://127.0.0.1:${server.localPort}/v1"
            block(baseUrl)
        } finally {
            running.set(false)
            runCatching { server.close() }
            worker.join(2_000)
        }
    }

    private fun sampleSpeechPcm(): ShortArray = ShortArray(4_800) { i ->
        if (i % 2 == 0) 3_000 else -3_000
    }

    @Test
    fun exportedLogsKeepStatusAndLatencyWithoutMultipartAsrTranscriptOrSecrets() {
        val sampleUtterance = "帮我导航去滨江大道88号找李雷"
        val logs = CopyOnWriteArrayList<String>()
        val errors = CopyOnWriteArrayList<String>()

        withMockServer(
            handler = { path, _ ->
                assertEquals("/v1/audio/transcriptions", path)
                200 to JSONObject().put("text", sampleUtterance).toString()
            },
        ) { baseUrl ->
            assertEquals(
                "https://api.example.com/v1/audio/transcriptions",
                OpenAiCompatibleAsr.sanitizeEndpointForLog(
                    "https://user:pass_secret@api.example.com/v1/audio/transcriptions?api_key=query_secret_999#frag",
                ),
            )
            assertEquals(
                "https://bad host/v1/audio/transcriptions",
                OpenAiCompatibleAsr.sanitizeEndpointForLog(
                    "https://user:pass_secret@bad host/v1/audio/transcriptions?api_key=query_secret_999#frag",
                ),
            )
            val asr = OpenAiCompatibleAsr(
                baseUrl = baseUrl,
                apiKey = "sk-test-secret-token",
                model = "whisper-1",
                log = logs::add,
            )
            VoiceAssistantController.executeUtteranceTurn(
                samples16k = sampleSpeechPcm(),
                isCurrent = { true },
                transcribe = { pcm -> runCatching { asr.transcribe(pcm) } },
                executeIntent = { intent ->
                    assertEquals(CarVoiceIntent.Navigate("滨江大道88号找李雷"), intent)
                    VoiceActionResult(handled = true, spokenReply = "正在导航去滨江大道88号找李雷")
                },
                askLlm = { null },
                synthesizeTts = { null },
                playTts = {},
                releaseFocus = {},
                scheduleDismiss = {},
                showError = errors::add,
                log = logs::add,
            )
        }

        val exported = HyperCarRepo.formatExportLogText(
            stamp = "20261218-134000",
            appVersion = "0.1.0.703 (10799)",
            systemSummary = "TestDevice",
            logs = logs.map { "13:40:00.000  $it" },
        )

        assertTrue("No UI error expected, got $errors", errors.isEmpty())
        assertTrue("Expected http=200 in exported log:\n$exported", exported.contains("http=200"))
        assertTrue("Expected elapsedMs= in exported log:\n$exported", exported.contains("elapsedMs="))
        assertTrue("Expected VOICE-ASR ok summary:\n$exported", exported.contains("VOICE-ASR: ok elapsedMs="))
        assertTrue("Expected local intent class name only:\n$exported", exported.contains("VOICE-INTENT: local=Navigate handled=true"))

        for (forbidden in listOf(
            sampleUtterance,
            "滨江大道88号",
            "李雷",
            "text=",
            "body=",
            "query_secret_999",
            "sk-test-secret-token",
        )) {
            assertFalse("Exported log leaked '$forbidden':\n$exported", exported.contains(forbidden))
        }
    }

    @Test
    fun exportedLogsKeepStatusAndLatencyWithoutOmnimodalTranscriptOrLlmReply() {
        val sampleUtterance = "晚上七点提醒我给王芳转账五万元"
        val sampleLlmReply = "好的，已记下晚上七点联系王芳处理五万元。"
        val logs = CopyOnWriteArrayList<String>()
        var chatCalls = 0

        withMockServer(
            handler = { path, _ ->
                assertEquals("/v1/chat/completions", path)
                chatCalls++
                val content = if (chatCalls == 1) sampleUtterance else sampleLlmReply
                val response = JSONObject().put(
                    "choices",
                    JSONArray().put(
                        JSONObject().put(
                            "message",
                            JSONObject().put("content", content),
                        ),
                    ),
                )
                200 to response.toString()
            },
        ) { baseUrl ->
            val asr = OpenAiCompatibleAsr(
                baseUrl = baseUrl,
                apiKey = "sk-omni-secret",
                model = "mimo-v2.6-flash",
                log = logs::add,
            )
            VoiceAssistantController.executeUtteranceTurn(
                samples16k = sampleSpeechPcm(),
                isCurrent = { true },
                transcribe = { pcm -> runCatching { asr.transcribe(pcm) } },
                executeIntent = { VoiceActionResult(false, "") },
                askLlm = { transcript ->
                    assertEquals(sampleUtterance, transcript)
                    runCatching {
                        OpenAiChatClient.ask(
                            baseUrl = baseUrl,
                            apiKey = "",
                            model = "mimo-v2.6-flash",
                            userText = transcript,
                            log = logs::add,
                        )
                    }
                },
                synthesizeTts = { null },
                playTts = {},
                releaseFocus = {},
                scheduleDismiss = {},
                showError = {},
                log = logs::add,
            )
        }

        val exported = HyperCarRepo.formatExportLogText(
            stamp = "20261218-134001",
            appVersion = "0.1.0.703 (10799)",
            systemSummary = "TestDevice",
            logs = logs.map { "13:40:01.000  $it" },
        )

        assertEquals(2, chatCalls)
        assertTrue("Expected omni ASR log with http=200:\n$exported", exported.contains("VOICE-ASR: omni ") && exported.contains("http=200"))
        assertTrue("Expected VOICE-LLM log with http=200:\n$exported", exported.contains("VOICE-LLM: ") && exported.contains("elapsedMs="))

        for (forbidden in listOf(
            sampleUtterance,
            sampleLlmReply,
            "王芳",
            "五万元",
            "晚上七点",
            "text=",
            "body=",
            "sk-omni-secret",
            "sk-llm-secret",
        )) {
            assertFalse("Exported log leaked '$forbidden':\n$exported", exported.contains(forbidden))
        }
    }

    @Test
    fun exportedLogsKeepHttpErrorCodesAndLatencyWithoutResponseBodiesOrJsonPayloads() {
        val leakedEcho = "原话隐私回显_门牌号302_验证码847291"
        val logs = CopyOnWriteArrayList<String>()
        val uiErrors = CopyOnWriteArrayList<String>()

        withMockServer(
            handler = { path, _ ->
                when (path) {
                    "/v1/audio/transcriptions" -> 500 to """{"error":{"message":"failed to decode: $leakedEcho"}}"""
                    "/v1/chat/completions" -> 429 to """{"error":{"message":"rate limit for $leakedEcho"}}"""
                    else -> 200 to "not-json-body:$leakedEcho"
                }
            },
        ) { baseUrl ->
            // 1. Multipart ASR HTTP 500
            val multipartAsr = OpenAiCompatibleAsr(baseUrl, "sk-err", "whisper-1", log = logs::add)
            VoiceAssistantController.executeUtteranceTurn(
                samples16k = sampleSpeechPcm(),
                isCurrent = { true },
                transcribe = { pcm -> runCatching { multipartAsr.transcribe(pcm) } },
                executeIntent = { VoiceActionResult(false, "") },
                askLlm = { null },
                synthesizeTts = { null },
                playTts = {},
                releaseFocus = {},
                scheduleDismiss = {},
                showError = uiErrors::add,
                log = logs::add,
            )

            // 2. Omnimodal ASR HTTP 429
            val omniAsr = OpenAiCompatibleAsr(baseUrl, "sk-err", "mimo-v2.6-flash", log = logs::add)
            VoiceAssistantController.executeUtteranceTurn(
                samples16k = sampleSpeechPcm(),
                isCurrent = { true },
                transcribe = { pcm -> runCatching { omniAsr.transcribe(pcm) } },
                executeIntent = { VoiceActionResult(false, "") },
                askLlm = { null },
                synthesizeTts = { null },
                playTts = {},
                releaseFocus = {},
                scheduleDismiss = {},
                showError = uiErrors::add,
                log = logs::add,
            )

            // 3. LLM HTTP 429
            VoiceAssistantController.executeUtteranceTurn(
                samples16k = sampleSpeechPcm(),
                isCurrent = { true },
                transcribe = { Result.success("今天天气怎么样") },
                executeIntent = { VoiceActionResult(false, "") },
                askLlm = { text ->
                    runCatching {
                        OpenAiChatClient.ask(baseUrl, "sk-err", "gpt-4o-mini", text, log = logs::add)
                    }
                },
                synthesizeTts = { null },
                playTts = {},
                releaseFocus = {},
                scheduleDismiss = {},
                showError = uiErrors::add,
                log = logs::add,
            )
        }

        // 4. Malformed non-JSON HTTP 200 body containing sensitive text (JSONException must not leak body)
        withMockServer(
            handler = { _, _ -> 200 to "<html>$leakedEcho</html>" },
        ) { baseUrl ->
            val malformedAsr = OpenAiCompatibleAsr(baseUrl, "sk-err", "whisper-1", log = logs::add)
            VoiceAssistantController.executeUtteranceTurn(
                samples16k = sampleSpeechPcm(),
                isCurrent = { true },
                transcribe = { pcm -> runCatching { malformedAsr.transcribe(pcm) } },
                executeIntent = { VoiceActionResult(false, "") },
                askLlm = { null },
                synthesizeTts = { null },
                playTts = {},
                releaseFocus = {},
                scheduleDismiss = {},
                showError = uiErrors::add,
                log = logs::add,
            )
        }

        val exported = HyperCarRepo.formatExportLogText(
            stamp = "20261218-134002",
            appVersion = "0.1.0.703 (10799)",
            systemSummary = "TestDevice",
            logs = logs.map { "13:40:02.000  $it" },
        )

        assertTrue("Expected http=500 in exported log:\n$exported", exported.contains("http=500"))
        assertTrue("Expected http=429 in exported log:\n$exported", exported.contains("http=429"))
        assertTrue("Expected http=200 in exported log:\n$exported", exported.contains("http=200"))
        assertTrue("Expected elapsedMs= in exported log:\n$exported", exported.contains("elapsedMs="))

        for (forbidden in listOf(leakedEcho, "门牌号302", "847291", "今天天气怎么样", "body=", "<html>")) {
            assertFalse("Exported log leaked '$forbidden':\n$exported", exported.contains(forbidden))
            assertTrue(
                "UI error message leaked '$forbidden': $uiErrors",
                uiErrors.none { it.contains(forbidden) },
            )
        }
    }
}
