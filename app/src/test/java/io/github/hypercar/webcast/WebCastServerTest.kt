package io.github.hypercar.webcast

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.nio.charset.StandardCharsets

/**
 * WebCastServer 的纯逻辑单测：握手 key、帧编码、帧解码、分片拼接。
 *
 * 只有最后一个用例起真实的本地回环端口（车机/CI 上都能跑），其余全部是纯内存测试，
 * 避免端口占用和超时导致的假失败。
 */
class WebCastServerTest {
    // -------------------------------------------------------------------------------------
    // 1. 握手：RFC 6455 §1.3 的标准样例
    // -------------------------------------------------------------------------------------

    @Test
    fun acceptKeyMatchesRfc6455Sample() {
        // key 是浏览器随机生成的 base64(16 字节 nonce)
        val accept = WebSocketCodec.computeAcceptKey("dGhlIHNhbXBsZSBub25jZQ==")
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", accept)
    }

    // -------------------------------------------------------------------------------------
    // 2. 服务端帧编码（不加掩码）：7bit / 16bit / 64bit 三种长度
    // -------------------------------------------------------------------------------------

    @Test
    fun encodesSmallFrameWith7BitLength() {
        val payload = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05)
        val frame = WebSocketCodec.encodeFrame(WebSocketCodec.OP_BINARY, payload)
        // 0x80 = FIN，0x2 = binary；0x05 = 长度 5；服务端帧不带掩码位
        assertArrayEquals(byteArrayOf(0x82.toByte(), 0x05, 0x01, 0x02, 0x03, 0x04, 0x05), frame)
    }

    @Test
    fun encodes16BitLengthForPayloadOver125Bytes() {
        val payload = ByteArray(200) { it.toByte() }
        val frame = WebSocketCodec.encodeFrame(WebSocketCodec.OP_BINARY, payload)
        assertEquals(0x82.toByte(), frame[0])
        assertEquals(126.toByte(), frame[1])
        // 200 = 0x00C8，大端
        assertEquals(0x00, frame[2].toInt() and 0xFF)
        assertEquals(0xC8, frame[3].toInt() and 0xFF)
        assertEquals(4 + 200, frame.size)
        assertArrayEquals(payload, frame.copyOfRange(4, frame.size))
    }

    @Test
    fun encodes64BitLengthForPayloadOver65535Bytes() {
        val payload = ByteArray(70_000) // 70_000 = 0x00011170
        val frame = WebSocketCodec.encodeFrame(WebSocketCodec.OP_BINARY, payload)
        assertEquals(0x82.toByte(), frame[0])
        assertEquals(127.toByte(), frame[1])
        var declared = 0L
        for (i in 2 until 10) declared = (declared shl 8) or (frame[i].toLong() and 0xFF)
        assertEquals(70_000L, declared)
        assertEquals(10 + 70_000, frame.size)
    }

    // -------------------------------------------------------------------------------------
    // 3. 客户端帧解码：必须解掩码
    // -------------------------------------------------------------------------------------

    @Test
    fun decodesMaskedClientFrame() {
        val mask = byteArrayOf(0x37, 0xFA.toByte(), 0x21, 0x3D)
        val frame = WebSocketCodec.encodeMaskedFrame(
            WebSocketCodec.OP_TEXT,
            "hello".toByteArray(StandardCharsets.UTF_8),
            fin = true,
            mask = mask,
        )
        // 载荷确实被掩码了：第 7 个字节（2 字节头 + 4 字节掩码之后的第一个载荷字节）不等于 'h'
        assertNotEquals('h'.code, frame[6].toInt() and 0xFF)

        val message = WebSocketMessageReader().readMessage(ByteArrayInputStream(frame))
        assertEquals(WebSocketCodec.OP_TEXT, message!!.opcode)
        assertEquals("hello", String(message.payload, StandardCharsets.UTF_8))
    }

    @Test
    fun unmaskedClientFrameIsRejected() {
        // 服务端按 RFC 要求必须拒绝没有掩码的客户端帧
        val frame = WebSocketCodec.encodeFrame(WebSocketCodec.OP_TEXT, "hi".toByteArray())
        assertThrows(WebSocketProtocolException::class.java) {
            WebSocketMessageReader().readMessage(ByteArrayInputStream(frame))
        }
    }

    @Test
    fun cleanEofReturnsNullInsteadOfThrowing() {
        assertNull(WebSocketMessageReader().readMessage(ByteArrayInputStream(ByteArray(0))))
    }

    // -------------------------------------------------------------------------------------
    // 4. 分片拼接（continuation 帧）
    // -------------------------------------------------------------------------------------

    @Test
    fun reassemblesFragmentedMessage() {
        val frames = ByteArrayOutputStream()
        frames.write(WebSocketCodec.encodeMaskedFrame(WebSocketCodec.OP_TEXT, "Hel".toByteArray(), fin = false))
        frames.write(WebSocketCodec.encodeMaskedFrame(WebSocketCodec.OP_CONTINUATION, "lo, ".toByteArray(), fin = false))
        frames.write(WebSocketCodec.encodeMaskedFrame(WebSocketCodec.OP_CONTINUATION, "world!".toByteArray(), fin = true))

        val message = WebSocketMessageReader().readMessage(ByteArrayInputStream(frames.toByteArray()))
        assertEquals(WebSocketCodec.OP_TEXT, message!!.opcode)
        assertEquals("Hello, world!", String(message.payload, StandardCharsets.UTF_8))
    }

    @Test
    fun controlFrameIsSurfacedWhileFragmenting() {
        // ping 可以插在分片消息中间，必须原样交给调用方，同时不影响已累积的分片
        val frames = ByteArrayOutputStream()
        frames.write(WebSocketCodec.encodeMaskedFrame(WebSocketCodec.OP_TEXT, "Hel".toByteArray(), fin = false))
        frames.write(WebSocketCodec.encodeMaskedFrame(WebSocketCodec.OP_PING, "p".toByteArray()))
        frames.write(WebSocketCodec.encodeMaskedFrame(WebSocketCodec.OP_CONTINUATION, "lo".toByteArray(), fin = true))

        val reader = WebSocketMessageReader()
        val input = ByteArrayInputStream(frames.toByteArray())
        val ping = reader.readMessage(input)
        assertEquals(WebSocketCodec.OP_PING, ping!!.opcode)
        assertEquals("p", String(ping.payload, StandardCharsets.UTF_8))

        val message = reader.readMessage(input)
        assertEquals(WebSocketCodec.OP_TEXT, message!!.opcode)
        assertEquals("Hello", String(message.payload, StandardCharsets.UTF_8))
    }

    // -------------------------------------------------------------------------------------
    // 5. 1 MiB 上限：超限必须报协议错误（服务器据此断开该客户端）
    // -------------------------------------------------------------------------------------

    @Test
    fun oversizedMessageIsRejectedBeforeReadingPayload() {
        val tooLong = (1 shl 20) + 1
        val header = WebSocketCodec.encodeHeader(WebSocketCodec.OP_BINARY, tooLong).copyOf()
        header[1] = (header[1].toInt() or 0x80).toByte() // 声明掩码
        // 只给头 + 4 字节掩码，不真的分配/传输 1MiB 载荷：长度校验发生在读掩码之前
        val bytes = header + byteArrayOf(0x01, 0x02, 0x03, 0x04)
        assertThrows(WebSocketProtocolException::class.java) {
            WebSocketMessageReader(1 shl 20).readMessage(ByteArrayInputStream(bytes))
        }
    }

    // -------------------------------------------------------------------------------------
    // 5b. 单客户端策略 / PIN 鉴权 / 音频帧（回环，真实 socket）
    // -------------------------------------------------------------------------------------

    /** 起一个本地 server，返回 (server, port)。 */
    private fun startLoopback(
        access: BrowserAccess? = null,
        log: (String) -> Unit = {},
        listener: WebCastServer.Listener? = null,
    ): Pair<WebCastServer, Int> {
        val server = WebCastServer(
            port = access?.port ?: 0,
            assets = { null },
            log = log,
            access = access,
        )
        listener?.let { server.setListener(it) }
        server.start()
        return server to server.boundPort
    }

    /** 极简 WebSocket 客户端：完成握手后返回 socket（读时按服务端不掩码的帧解析）。 */
    private fun openWs(port: Int): Socket {
        val socket = Socket("127.0.0.1", port).apply { soTimeout = 5_000 }
        val request = "GET /ws HTTP/1.1\r\n" +
            "Host: 127.0.0.1:$port\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n" +
            "Sec-WebSocket-Version: 13\r\n\r\n"
        socket.getOutputStream().apply {
            write(request.toByteArray(StandardCharsets.ISO_8859_1)); flush()
        }
        // 读完 101 响应头（以空行结束）
        val input = socket.getInputStream()
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val b = input.read()
            if (b < 0) break
            head.append(b.toChar())
        }
        assertTrue("未收到 101 升级响应: $head", head.startsWith("HTTP/1.1 101"))
        return socket
    }

    /** 读一个服务端帧：返回 (opcode, payload)。 */
    private fun readServerFrame(socket: Socket): Pair<Int, ByteArray> {
        val input = socket.getInputStream()
        val b0 = input.read()
        val b1 = input.read()
        require(b0 >= 0 && b1 >= 0) { "连接已关闭" }
        val opcode = b0 and 0x0F
        var length = b1 and 0x7F
        if (length == 126) {
            length = (input.read() shl 8) or input.read()
        } else if (length == 127) {
            var value = 0L
            repeat(8) { value = (value shl 8) or input.read().toLong() }
            length = value.toInt()
        }
        val payload = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(payload, read, length - read)
            if (n < 0) break
            read += n
        }
        return opcode to payload
    }

    @Test
    fun rejectsWebSocketWhenPinIsWrong() {
        val access = BrowserAccess("127.0.0.1", java.net.ServerSocket(0).use { it.localPort })
        val (server, port) = startLoopback(access)
        try {
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 5_000
                val request = "GET /ws HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n" +
                    "Upgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n"
                socket.getOutputStream().apply {
                    write(request.toByteArray(StandardCharsets.ISO_8859_1)); flush()
                }
                val response = socket.getInputStream().readBytes().toString(StandardCharsets.ISO_8859_1)
                assertTrue("应回 403，实际: $response", response.startsWith("HTTP/1.1 403"))
            }
            // 带上正确 pin 就能升级
            openWs(port, access.authenticate(access.pin)!!).use { waitUntil { server.clientCount == 1 } }
        } finally {
            server.stop()
        }
    }

    private fun openWs(port: Int, token: String): Socket {
        val socket = Socket("127.0.0.1", port).apply { soTimeout = 5_000 }
        val request = "GET /ws HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nOrigin: https://127.0.0.1:$port\r\nSec-WebSocket-Protocol: cast.$token\r\n" +
            "Upgrade: websocket\r\nConnection: Upgrade\r\n" +
            "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n"
        socket.getOutputStream().apply {
            write(request.toByteArray(StandardCharsets.ISO_8859_1)); flush()
        }
        val input = socket.getInputStream()
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val b = input.read()
            if (b < 0) break
            head.append(b.toChar())
        }
        assertTrue("带 PIN 仍未升级: $head", head.startsWith("HTTP/1.1 101"))
        return socket
    }

    @Test
    fun authEndpointValidatesThePin() {
        val access = BrowserAccess("127.0.0.1", java.net.ServerSocket(0).use { it.localPort })
        val (server, port) = startLoopback(access)
        try {
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 5_000
                val req = "GET /auth HTTP/1.1\r\nX-Cast-Pin: ${access.pin}\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n"
                socket.getOutputStream().apply { write(req.toByteArray(StandardCharsets.ISO_8859_1)); flush() }
                val resp = socket.getInputStream().readBytes().toString(StandardCharsets.ISO_8859_1)
                assertTrue("正确 PIN 应回 200: $resp", resp.startsWith("HTTP/1.1 200"))
            }
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 5_000
                val req = "GET /auth?pin=${access.pin} HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n"
                socket.getOutputStream().apply { write(req.toByteArray(StandardCharsets.ISO_8859_1)); flush() }
                val resp = socket.getInputStream().readBytes().toString(StandardCharsets.ISO_8859_1)
                assertTrue("缺 PIN 应回 403: $resp", resp.startsWith("HTTP/1.1 403"))
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun secondClientTakesOverTheFirstAndJoinsAreReported() {
        // 任意客户端注册都要通知 listener（含接管）；新客户端 replayInit 后进入等关键帧。
        val joined = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val (server, port) = startLoopback(listener = object : WebCastServer.Listener {
            override fun onFirstClient() = Unit
            override fun onClientJoined(continued: Boolean) { joined.add(continued) }
            override fun onLastClient() = Unit
            override fun onText(json: String) = Unit
        })
        try {
            val first = openWs(port)
            waitUntil { server.clientCount == 1 }
            // 先有一份 INIT（会话已建立）：之后接管的客户端会 replayInit → awaitingKeyframe
            server.sendVideoInit(byteArrayOf(1, 2, 3, 4))
            val (initOp, initPayload) = readServerFrame(first)
            assertEquals(WebSocketCodec.OP_BINARY, initOp)
            assertEquals(0x01, initPayload[0].toInt())
            assertEquals("首个客户端应收到 onClientJoined(false)", listOf(false), joined.toList())

            val second = openWs(port)
            try {
                // 旧连接应收到 replaced 文本后断开
                val (opcode, payload) = readServerFrame(first)
                assertEquals(WebSocketCodec.OP_TEXT, opcode)
                assertTrue("旧客户端应收到 replaced: ${String(payload)}", String(payload).contains("replaced"))
                waitUntil { server.clientCount == 1 }

                assertEquals("接管的新客户端应收到 onClientJoined(true)", listOf(false, true), joined.toList())
                assertTrue("新客户端 replayInit 后应在等关键帧", server.needsKeyframe())
                // 新客户端第一帧应是 INIT
                val (newOp, newInit) = readServerFrame(second)
                assertEquals(WebSocketCodec.OP_BINARY, newOp)
                assertEquals("新客户端第一帧应是 INIT（replayInit）", 0x01, newInit[0].toInt())
            } finally {
                runCatching { second.close() }
                runCatching { first.close() }
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun audioFormatFrameCarriesRateAndChannels() {
        val (server, port) = startLoopback()
        try {
            val client = openWs(port)
            try {
                waitUntil { server.clientCount == 1 }
                server.sendAudioFormat(BrowserAudioEncoder.AudioMode.OPUS_96.codecId, 48_000, 2)
                val (opcode, payload) = readServerFrame(client)
                assertEquals(WebSocketCodec.OP_BINARY, opcode)
                assertEquals(10, payload.size) // 1 字节类型 + 9 字节头（codecId + rate + channels）
                assertEquals(0x03, payload[0].toInt())
                assertEquals(3, payload[1].toInt())
                val rate = ((payload[2].toInt() and 0xFF) shl 24) or ((payload[3].toInt() and 0xFF) shl 16) or
                    ((payload[4].toInt() and 0xFF) shl 8) or (payload[5].toInt() and 0xFF)
                val channels = ((payload[6].toInt() and 0xFF) shl 24) or ((payload[7].toInt() and 0xFF) shl 16) or
                    ((payload[8].toInt() and 0xFF) shl 8) or (payload[9].toInt() and 0xFF)
                assertEquals(48_000, rate)
                assertEquals(2, channels)
            } finally {
                runCatching { client.close() }
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun audioPcmFrameUsesTypeNibbleFour() {
        val (server, port) = startLoopback()
        try {
            val client = openWs(port)
            try {
                waitUntil { server.clientCount == 1 }
                server.offerAudio(byteArrayOf(1, 2, 3, 4))
                val (opcode, payload) = readServerFrame(client)
                assertEquals(WebSocketCodec.OP_BINARY, opcode)
                assertEquals(0x04, payload[0].toInt())
                assertEquals(5, payload.size)
            } finally {
                runCatching { client.close() }
            }
        } finally {
            server.stop()
        }
    }

    // -------------------------------------------------------------------------------------
    // 5c. 关键帧标记 / 切流（2026-12-15）
    // -------------------------------------------------------------------------------------

    @Test
    fun mediaFrameTypeTellsWhetherFragmentStartsAtKeyframe() {
        val (server, port) = startLoopback()
        try {
            val client = openWs(port)
            try {
                waitUntil { server.clientCount == 1 }
                // 新客户端：没有 INIT 时不会等关键帧；先验证 0x05/0x02 两种类型字节
                server.offerMedia(byteArrayOf(7, 7, 7), keyframe = true)
                val (op1, p1) = readServerFrame(client)
                assertEquals(WebSocketCodec.OP_BINARY, op1)
                assertEquals(0x05, p1[0].toInt())
                assertEquals(4, p1.size)

                server.offerMedia(byteArrayOf(8, 8), keyframe = false)
                val (op2, p2) = readServerFrame(client)
                assertEquals(WebSocketCodec.OP_BINARY, op2)
                assertEquals(0x02, p2[0].toInt())
                assertEquals(3, p2.size)
            } finally {
                runCatching { client.close() }
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun newClientWaitsForKeyframeBeforeFirstVideoFragment() {
        val (server, port) = startLoopback()
        try {
            // 先有 INIT：之后连入的客户端走 replayInit → 必须先等一个关键帧
            server.sendVideoInit(byteArrayOf(1, 2, 3, 4))
            val client = openWs(port)
            try {
                waitUntil { server.clientCount == 1 }
                assertTrue("新连入客户端应在等关键帧", server.needsKeyframe())

                server.offerMedia(byteArrayOf(9, 9), keyframe = false)
                waitUntil { server.droppedFrames >= 1L }
                // 新客户端等关键帧期间的丢帧不是「链路积压切流」：不能当链路停顿信号（否则每次连接都误降码率）
                assertEquals("等关键帧丢帧不应计入 cutEvents", 0L, server.cutEvents)

                server.offerMedia(byteArrayOf(7, 7), keyframe = true)
                waitUntil { !server.needsKeyframe() }

                val (_, initFrame) = readServerFrame(client)
                assertEquals("第一帧应是 INIT", 0x01, initFrame[0].toInt())
                val (_, mediaFrame) = readServerFrame(client)
                assertEquals("第二帧应是关键帧分片（非关键帧被丢弃）", 0x05, mediaFrame[0].toInt())
                assertEquals(3, mediaFrame.size)
            } finally {
                runCatching { client.close() }
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun slowClientCutsBacklogAndWaitsForKeyframe() {
        val logs = java.util.concurrent.CopyOnWriteArrayList<String>()
        val (server, port) = startLoopback(log = { logs.add(it) })
        try {
            val client = openWs(port)
            try {
                waitUntil { server.clientCount == 1 }
                // 客户端不读：写线程被内核缓冲堵住 → 队列积压；超过上限后应整批切掉旧数据并等关键帧
                val payload = ByteArray(128 * 1024) { 0x5A }
                var offered = 0
                val deadline = System.currentTimeMillis() + 6_000
                while (System.currentTimeMillis() < deadline && !server.needsKeyframe() && offered < 240) {
                    server.offerMedia(payload, keyframe = false)
                    offered++
                    Thread.sleep(5)
                }
                assertTrue("应先正常接受若干分片（offered=$offered）", offered > 0)
                assertTrue("积压超过上限后应进入等关键帧（offered=$offered）", server.needsKeyframe())
                assertTrue("切流应丢弃旧帧（dropped=${server.droppedFrames}）", server.droppedFrames > 0)
                assertTrue("应记录切流日志", logs.any { it.contains("切流") })

                // 关键帧到达后恢复发送
                server.offerMedia(byteArrayOf(7, 7), keyframe = true)
                waitUntil { !server.needsKeyframe() }

                // 读掉积压（可能有 1 帧在途的旧分片），直到读到 0x05 关键帧分片
                var sawKey = false
                val readDeadline = System.currentTimeMillis() + 6_000
                while (System.currentTimeMillis() < readDeadline && !sawKey) {
                    val (opcode, frame) = readServerFrame(client)
                    if (opcode == WebSocketCodec.OP_BINARY && frame.isNotEmpty() && frame[0].toInt() == 0x05) {
                        sawKey = true
                    }
                }
                assertTrue("切流恢复后应收到 0x05 关键帧分片", sawKey)
                assertTrue("队列积压切流应计入 cutEvents（自适应链路信号）", server.cutEvents >= 1L)
            } finally {
                runCatching { client.close() }
            }
        } finally {
            server.stop()
        }
    }

    private fun waitUntil(timeoutMs: Long = 3_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        assertTrue("等待超时", condition())
    }

    // -------------------------------------------------------------------------------------
    // 6. 唯一的本地回环测试：GET /health 应返回 200 + "ok"
    // -------------------------------------------------------------------------------------

    @Test
    fun servesHealthOverLoopbackHttp() {
        val server = WebCastServer(
            port = 0, // 0 = 系统分配端口，避免 CI/本机端口冲突
            assets = { null }, // /health 不走 assets
            log = {},
        )
        server.start()
        try {
            val port = server.boundPort
            assertTrue("未拿到监听端口: $port", port > 0)
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 5_000
                val request = "GET /health HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n"
                socket.getOutputStream().apply {
                    write(request.toByteArray(StandardCharsets.ISO_8859_1))
                    flush()
                }
                val response = socket.getInputStream().readBytes().toString(StandardCharsets.ISO_8859_1)
                assertTrue("状态行不是 200: $response", response.startsWith("HTTP/1.1 200"))
                assertTrue("缺少 Content-Length: $response", response.contains("Content-Length: 2"))
                assertTrue("响应体不是 ok: $response", response.endsWith("\r\n\r\nok"))
            }
        } finally {
            server.stop()
        }
        assertEquals(0, server.clientCount)
    }
}
