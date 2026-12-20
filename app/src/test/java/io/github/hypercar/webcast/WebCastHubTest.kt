package io.github.hypercar.webcast

import io.github.hypercar.settings.VideoCodec
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets

/**
 * WebCastHub 的端到端（回环）单测：真实 WebCastServer + 极简 WS 客户端 + 合成 H.264 帧。
 *
 * 覆盖两个由真实故障引出的时序约定：
 *  1. **INIT 一定先于首个媒体分片**：首帧带 SPS/PPS 时，INIT 必须在 push 之后立刻发出；
 *     静止首帧经 idle flush 吐出时不能出现「先发 0x05、漏发 0x01」（旧顺序：push 前取 init 恒为 null）。
 *  2. **静止尾帧 flush** 会把首帧吐给浏览器（不需要等第二帧），且后续 P 帧以 0x02 继续。
 */
class WebCastHubTest {
    @Volatile private var captureClock = 100L
    private val hub = WebCastHub { captureClock }

    @After
    fun tearDown() {
        hub.stop()
    }

    @Test
    fun initIsSentBeforeTheFirstKeyframeWhenTheEncoderIsIdle() {
        val port = freePort()
        startHub(port)
        val client = openWs(port)
        try {
            waitUntil("客户端应连上") { hub.clientCount == 1 }

            // 首帧（SPS+PPS+IDR）：push 只攒样本、返回 null；INIT 必须在这一步就发出。
            hub.onFrame(annexB(buildSps(), buildPps(), idrNal()), 1_000_000L, VideoCodec.H264.wireId)
            // 文本帧（新客户端接入时补发的音频档位标签）先被跳过；首个二进制帧必须是 0x01 INIT。
            assertTrue("首个二进制帧应为 0x01 INIT（旧实现会先发 0x05）",
                readUntil(client) { op, payload -> isInit(op, payload) })

            // 没有第二帧：等 Hub 的静止尾帧 flush（空闲 800ms）把首帧 IDR 吐出来。
            assertTrue("第二帧应是关键帧分片", readUntil(client) { op, payload -> isMedia(op, payload, 0x05) })

            // 之后的 P 帧（无新 IDR）：从上次 flush 结束处继续，作为非关键帧分片发送。
            hub.onFrame(annexB(pNal(1)), 2_000_000L, VideoCodec.H264.wireId)
            assertTrue("P 帧分片应为非关键帧类型", readUntil(client) { op, payload -> isMedia(op, payload, 0x02) })
        } finally {
            runCatching { client.close() }
        }
    }

    @Test
    fun initIsNotRepeatedForEveryFragment() {
        val port = freePort()
        startHub(port)
        val client = openWs(port)
        try {
            waitUntil("客户端应连上") { hub.clientCount == 1 }
            hub.onFrame(annexB(buildSps(), buildPps(), idrNal()), 1_000_000L, VideoCodec.H264.wireId)
            assertTrue("应收到 INIT", readUntil(client) { op, payload -> isInit(op, payload) })
            // 等首帧 IDR 吐出
            assertTrue("应收到关键帧分片", readUntil(client) { op, payload -> isMedia(op, payload, 0x05) })
            // 再送一帧 IDR（同一参数集）：INIT 引用相同，不应重复下发；下一帧直接是新的关键帧分片。
            // 这里严格读下一帧（不再跳过）：若错误地重发 INIT，会读到 0x01 而失败。
            hub.onFrame(annexB(idrNal()), 2_000_000L, VideoCodec.H264.wireId)
            val (op, next) = readFrame(client)
            assertEquals(WebSocketCodec.OP_BINARY, op)
            assertEquals("同一参数集不应重复 INIT，下一帧应是关键帧分片", 0x05, next[0].toInt())
        } finally {
            runCatching { client.close() }
        }
    }

    @Test
    fun secondClientJoinRequestsKeyframeAndResetsAudioStateWhileSourceIsIdle() {
        val joined = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val keyframeRequests = java.util.concurrent.atomic.AtomicInteger(0)
        val port = freePort()
        startHub(port, listener = object : WebCastServer.Listener {
            override fun onFirstClient() = Unit
            override fun onLastClient() = Unit
            override fun onText(json: String) = Unit
            override fun onClientJoined(continued: Boolean) { joined.add(continued) }
        })
        hub.onNeedsKeyframe = { keyframeRequests.incrementAndGet() }
        hub.setAudioMode(BrowserAudioEncoder.AudioMode.OPUS_96)
        val first = openWs(port)
        try {
            waitUntil("客户端1应连上") { hub.clientCount == 1 }
            // 首帧 + 静止尾帧：让首个客户端拿到 INIT 与 0x05；此后源端停帧（全屏地图静止场景）
            hub.onFrame(annexB(buildSps(), buildPps(), idrNal()), 1_000_000L, VideoCodec.H264.wireId)
            assertTrue("客户端1应收到 INIT", readUntil(first) { op, p -> isInit(op, p) })
            assertTrue("客户端1应收到首帧关键帧分片", readUntil(first) { op, p -> isMedia(op, p, 0x05) })
            assertEquals("首个客户端接入/首帧不需要额外请求 IDR", 0, keyframeRequests.get())

            // 浏览器在页面上点了静音；此时新窗口接管 → 新页面默认未静音、能力以新浏览器为准
            hub.setAudioSuspended(true, 0)
            val second = openWs(port)
            try {
                waitUntil("客户端2应接管") { hub.clientCount == 1 }
                waitUntil("新客户端接管应触发一次 IDR 请求（即使没有新帧）") { keyframeRequests.get() == 1 }
                waitUntil("新客户端接入应复位静音状态") { !hub.isAudioSuspended }
                assertEquals("onClientJoined 应报告首个(false)与接管(true)", listOf(false, true), joined.toList())
                // 新客户端先收到 INIT，再收到音频档位文本；此时无需任何新视频帧
                assertTrue("新客户端应先收到 INIT", readUntil(second) { op, p -> isInit(op, p) })
                assertTrue("新客户端应补发当前音频档位", readUntil(second) { op, p -> isAudioLabel(op, p) })
                // 编码器响应请求后出一帧 IDR：新客户端应收到 0x05
                hub.onFrame(annexB(idrNal()), 2_000_000L, VideoCodec.H264.wireId)
                assertTrue("新客户端应收到 0x05 关键帧分片", readUntil(second) { op, p -> isMedia(op, p, 0x05) })
            } finally {
                runCatching { second.close() }
            }
        } finally {
            runCatching { first.close() }
            hub.onNeedsKeyframe = null
        }
    }

    @Test
    fun newClientKeyframeRequestsAreBoundedByMinimumGap() {
        val keyframeRequests = java.util.concurrent.atomic.AtomicInteger(0)
        val joins = java.util.concurrent.atomic.AtomicInteger(0)
        var fakeNow = 1_000_000L
        hub.keyframeClockMs = { fakeNow }
        val port = freePort()
        startHub(port, listener = object : WebCastServer.Listener {
            override fun onFirstClient() = Unit
            override fun onLastClient() = Unit
            override fun onText(json: String) = Unit
            override fun onClientJoined(continued: Boolean) { joins.incrementAndGet() }
        })
        hub.onNeedsKeyframe = { keyframeRequests.incrementAndGet() }
        val sockets = ArrayList<Socket>()
        try {
            val c1 = openWs(port).also { sockets.add(it) }
            waitUntil("客户端1应连上") { hub.clientCount == 1 }
            waitUntil("首个客户端注册回调应已执行") { joins.get() == 1 }
            hub.onFrame(annexB(buildSps(), buildPps(), idrNal()), 1_000_000L, VideoCodec.H264.wireId)
            assertTrue("应收到 INIT", readUntil(c1) { op, p -> isInit(op, p) })
            // 等首帧 IDR 被静止尾帧 flush 吐完，确保后续没有 pending 帧/定时 flush 干扰计数
            assertTrue("首帧 IDR 应被静止尾帧 flush 吐出（避免 flusher 干扰后续计数）",
                readUntil(c1) { op, p -> isMedia(op, p, 0x05) })
            assertEquals(0, keyframeRequests.get())

            // 第一次接管：fakeNow 距上次（0）很远 → 立即放行
            val c2 = openWs(port).also { sockets.add(it) }
            waitUntil("客户端2应注册") { joins.get() == 2 }
            waitUntil("接管客户端应触发 IDR 请求") { keyframeRequests.get() == 1 }
            waitUntil("客户端2应接管") { hub.clientCount == 1 }

            // 0.5s 内再次接管（假时钟只过了 100ms）：被最小间隔挡住，不得继续强制大 IDR（防重连风暴）
            fakeNow += 100
            val c3 = openWs(port).also { sockets.add(it) }
            waitUntil("客户端3应注册") { joins.get() == 3 }
            waitUntil("客户端3应接管") { hub.clientCount == 1 }
            assertEquals("最小间隔内的接管不应再次请求 IDR", 1, keyframeRequests.get())

            // 假时钟推进到最小间隔之后：新的接管重新放行
            fakeNow += 500
            val c4 = openWs(port).also { sockets.add(it) }
            waitUntil("客户端4应注册") { joins.get() == 4 }
            waitUntil("超过最小间隔后的接管应再次触发 IDR") { keyframeRequests.get() == 2 }
            waitUntil("客户端4应接管") { hub.clientCount == 1 }
        } finally {
            sockets.forEach { runCatching { it.close() } }
            hub.onNeedsKeyframe = null
            hub.keyframeClockMs = { System.currentTimeMillis() }
        }
    }

    @Test
    fun sourceSwitchDropsNonIdrBeforeMuxerSoTimelineHasNoGap() {
        val port = freePort()
        startHub(port)
        val client = openWs(port)
        try {
            waitUntil("客户端应连上") { hub.clientCount == 1 }
            // 首帧 IDR（0x05，tfdt 0）+ 静止尾帧 flush 后，再喂两帧 P：P1 留在 pending，P2 触发封片 P1。
            hub.onFrame(annexB(buildSps(), buildPps(), idrNal()), 1_000_000L, VideoCodec.H264.wireId)
            assertTrue("应收到 INIT", readUntil(client) { op, p -> isInit(op, p) })
            assertTrue("应收到首帧关键帧分片", readUntil(client) { op, p -> isMedia(op, p, 0x05) })
            hub.onFrame(annexB(pNal(1)), 1_200_000L, VideoCodec.H264.wireId)
            hub.onFrame(annexB(pNal(2)), 1_400_000L, VideoCodec.H264.wireId)
            assertTrue("应收到 P1 所在分片（0x02）", readUntil(client) { op, p -> isMedia(op, p, 0x02) })

            // 视频源切换：新源先出一帧 P（应被 Hub 在进 muxer 前丢掉），随后才出 IDR。
            hub.awaitKeyframe("进入全屏地图")
            hub.onFrame(annexB(pNal(3)), 1_600_000L, VideoCodec.H264.wireId)
            hub.onFrame(annexB(idrNal()), 2_000_000L, VideoCodec.H264.wireId)
            // 先收到的是旧 P2 被封出的 0x02（只此一片，不能有 P3 多出的 0x02），然后是 IDR 的 0x05。
            assertTrue("应收到旧 P2 的 0x02 分片", readUntil(client) { op, p -> isMedia(op, p, 0x02) })
            val payload = readMediaPayload(client, 0x05)
            assertTrue("源切换后应收到新 IDR 的 0x05 分片", payload != null)
            // 时间轴无空洞：P1 分片（P1@1.2→P2@1.4，200ms）tfdt=3000；旧 P2 分片（1.4→2.0=600ms）tfdt=21000；
            // 新 IDR 分片紧接其后 tfdt=75000；被丢的 P3 若进过 muxer 会额外推进 200ms（tfdt 会变成 93000）。
            assertEquals("源切换后新 IDR 的 tfdt 不应包含被丢 P3 的 200ms", 75_000L, tfdtOf(payload!!))
        } finally {
            runCatching { client.close() }
        }
    }

    @Test
    fun rapidMuteResumeMarksTheFirstFreshPacketAndRefreshResetsItsNumber() {
        val port = freePort()
        startHub(port)
        hub.setAudioMode(BrowserAudioEncoder.AudioMode.PCM)
        openWs(port).use { first ->
            waitUntil("client ready") { hub.clientCount == 1 }
            fun audio(value: Short, time: Long = captureClock) = hub.onAudio(shortArrayOf(value, 0), 48_000, 2, time)
            audio(1)
            assertEquals(9, readMediaPayload(first, 3)!!.size)
            assertEquals(1, readMediaPayload(first, 4)!!.first().toInt())
            for (resume in 1..3) {
                hub.setAudioSuspended(true, resume - 1)
                audio(99)
                hub.setAudioSuspended(false, resume - 1)
                assertTrue(hub.isAudioSuspended)
                captureClock += 100
                hub.setAudioSuspended(false, resume)
                hub.setAudioSuspended(true, resume - 1)
                assertFalse(hub.isAudioSuspended)
                audio(98, captureClock - 1)
                audio(2)
                // 入站时异步补发的音频档位文本可能穿插到这里，首个二进制帧仍必须是本轮格式。
                assertTrue(readUntil(first) { opcode, format ->
                    if (opcode == WebSocketCodec.OP_TEXT) return@readUntil false
                    assertEquals(WebSocketCodec.OP_BINARY, opcode)
                    assertEquals(3, format.first().toInt())
                    assertEquals(14, format.size)
                    assertEquals(resume, java.nio.ByteBuffer.wrap(format).getInt(10))
                    true
                })
                val packet = java.nio.ByteBuffer.wrap(readMediaPayload(first, 6)!!)
                assertEquals(resume, packet.int)
                assertEquals(2, packet.get().toInt())
            }
            hub.setAudioSuspended(true, 3)
            captureClock += 100
            openWs(port).use { second ->
                waitUntil("new browser") { !hub.isAudioSuspended && hub.clientCount == 1 }
                audio(97, captureClock - 1)
                audio(3)
                assertEquals(9, readMediaPayload(second, 3)!!.size)
                assertEquals(3, readMediaPayload(second, 4)!!.first().toInt())
            }
        }
    }

    @Test
    fun muteStateIsResetByHubStartAndStop() {
        hub.stop()
        hub.setAudioSuspended(true, 0)
        hub.stop()
        assertFalse("stop() 应清除静音状态", hub.isAudioSuspended)
        hub.setAudioSuspended(true, 0)
        startHub(freePort())
        assertFalse("start() 应清除上一会话的静音状态", hub.isAudioSuspended)
        hub.setAudioSuspended(true, 0)
        hub.stop()
        assertFalse("stop() 应清除静音状态", hub.isAudioSuspended)
    }

    @Test
    fun newClientGetsFreshTimelineSoMseDoesNotWaitBehindBuffered() {
        val port = freePort()
        startHub(port)
        val first = openWs(port)
        try {
            waitUntil("客户端1应连上") { hub.clientCount == 1 }
            // 先把旧时间轴推起来：首帧 IDR（0x05）+ 多片 P 帧（每 200ms 一帧，150ms hold → 每帧封片）
            hub.onFrame(annexB(buildSps(), buildPps(), idrNal()), 1_000_000L, VideoCodec.H264.wireId)
            assertTrue("应收到 INIT", readUntil(first) { op, p -> isInit(op, p) })
            assertTrue("应收到首帧关键帧分片", readUntil(first) { op, p -> isMedia(op, p, 0x05) })
            var pts = 1_200_000L
            repeat(6) { index ->
                hub.onFrame(annexB(pNal(index + 1)), pts, VideoCodec.H264.wireId)
                pts += 200_000L
            }
            Thread.sleep(120)

            // 第二个客户端接管（刷新/新窗口）：同一编码器的后续 IDR（无 SPS/PPS 也合法）应从新时间轴 0 起算。
            val second = openWs(port)
            try {
                waitUntil("客户端2应接管") { hub.clientCount == 1 }
                assertTrue("客户端2应收到 replayInit", readUntil(second) { op, p -> isInit(op, p) })
                // reset 后先来一帧 P（新纪元里还没有 IDR）：必须被 muxer 丢弃，不能推进 tfdt。
                hub.onFrame(annexB(pNal(9)), pts + 50_000L, VideoCodec.H264.wireId)
                hub.onFrame(annexB(idrNal()), pts + 100_000L, VideoCodec.H264.wireId)
                val payload = readMediaPayload(second, 0x05)
                assertTrue("新客户端应收到 0x05 关键帧分片", payload != null)
                assertEquals(
                    "新客户端的时间轴必须从 0 开始（否则 MSE currentTime=0 会卡在 buffered 之前数秒）",
                    0L,
                    tfdtOf(payload!!),
                )
            } finally {
                runCatching { second.close() }
            }
        } finally {
            runCatching { first.close() }
        }
    }

    // ---- helpers ----------------------------------------------------------

    private fun startHub(port: Int, listener: WebCastServer.Listener? = null) {
        hub.start(
            port = port,
            assets = { null },
            listener = listener ?: object : WebCastServer.Listener {
                override fun onFirstClient() = Unit
                override fun onLastClient() = Unit
                override fun onText(json: String) = Unit
            },
            log = {},
        )
    }

    /** 读帧直到满足条件（跳过文本/其他二进制帧）；超时返回 false。 */
    private fun readUntil(socket: Socket, timeoutMs: Long = 6_000, accept: (Int, ByteArray) -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(1L).toInt()
            socket.soTimeout = remaining
            val frame = try {
                readFrame(socket)
            } catch (e: java.net.SocketTimeoutException) {
                return false
            }
            if (accept(frame.first, frame.second)) return true
        }
        return false
    }

    /** 读一个指定类型（0x02/0x05）的媒体分片，返回去掉类型字节后的 moof+mdat。 */
    private fun readMediaPayload(socket: Socket, type: Int, timeoutMs: Long = 6_000): ByteArray? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(1L).toInt()
            socket.soTimeout = remaining
            val frame = try {
                readFrame(socket)
            } catch (e: java.net.SocketTimeoutException) {
                return null
            }
            if (frame.first == WebSocketCodec.OP_BINARY && frame.second.isNotEmpty() &&
                frame.second[0].toInt() == type
            ) {
                return frame.second.copyOfRange(1, frame.second.size)
            }
        }
        return null
    }

    private fun asciiIndexOf(data: ByteArray, text: String): Int {
        val needle = text.toByteArray(StandardCharsets.US_ASCII)
        outer@ for (i in 0..data.size - needle.size) {
            for (j in needle.indices) if (data[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    private fun u32At(data: ByteArray, at: Int): Long =
        ((data[at].toLong() and 0xFF) shl 24) or ((data[at + 1].toLong() and 0xFF) shl 16) or
            ((data[at + 2].toLong() and 0xFF) shl 8) or (data[at + 3].toLong() and 0xFF)

    private fun tfdtOf(fragment: ByteArray): Long {
        val i = asciiIndexOf(fragment, "tfdt")
        assertTrue("分片里应有 tfdt", i >= 0)
        val version = fragment[i + 4].toInt() and 0xFF
        if (version == 1) return (u32At(fragment, i + 8) shl 32) or u32At(fragment, i + 12)
        return u32At(fragment, i + 8)
    }

    private fun isInit(op: Int, payload: ByteArray): Boolean =
        op == WebSocketCodec.OP_BINARY && payload.isNotEmpty() && payload[0].toInt() == 0x01

    private fun isMedia(op: Int, payload: ByteArray, type: Int): Boolean =
        op == WebSocketCodec.OP_BINARY && payload.isNotEmpty() && payload[0].toInt() == type

    private fun isAudioLabel(op: Int, payload: ByteArray): Boolean =
        op == WebSocketCodec.OP_TEXT && String(payload, StandardCharsets.UTF_8).contains("\"t\":\"audio\"")

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun openWs(port: Int): Socket {
        val socket = Socket("127.0.0.1", port).apply { soTimeout = 6_000 }
        val request = "GET /ws?pin=1 HTTP/1.1\r\n" +
            "Host: 127.0.0.1:$port\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n" +
            "Sec-WebSocket-Version: 13\r\n\r\n"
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
        assertTrue("未收到 101 升级响应: $head", head.startsWith("HTTP/1.1 101"))
        return socket
    }

    /** 读一个服务端帧：返回 (opcode, payload)。 */
    private fun readFrame(socket: Socket): Pair<Int, ByteArray> {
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

    private fun waitUntil(message: String, timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        throw AssertionError(message)
    }

    // ---- 合成 H.264（与 Fmp4MuxerTest 同一套构造，保证 muxer 能解析 SPS） ----

    private fun buildSps(): ByteArray {
        val bits = StringBuilder()
        fun ue(value: Int) {
            val binary = Integer.toBinaryString(value + 1)
            repeat(binary.length - 1) { bits.append('0') }
            bits.append(binary)
        }
        ue(0); ue(0); ue(0); ue(0); ue(1)
        bits.append('0')
        ue(79); ue(44) // 80x45 mbs → 1280x720
        bits.append('1'); bits.append('1'); bits.append('0'); bits.append('0'); bits.append('1')
        while (bits.length % 8 != 0) bits.append('0')
        val rbsp = ByteArray(bits.length / 8) { index ->
            var value = 0
            for (bit in 0 until 8) if (bits[index * 8 + bit] == '1') value = value or (1 shl (7 - bit))
            value.toByte()
        }
        val payload = byteArrayOf(0x42, 0xE0.toByte(), 0x1F) + rbsp
        return byteArrayOf(0x67) + emulationPrevent(payload)
    }

    private fun emulationPrevent(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var zeros = 0
        for (b in data) {
            if (zeros >= 2 && (b.toInt() and 0xFF) <= 3) {
                out.write(0x03)
                zeros = 0
            }
            out.write(b.toInt() and 0xFF)
            zeros = if (b.toInt() == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    private fun buildPps(): ByteArray = byteArrayOf(0x68, 0xCE.toByte(), 0x3C)
    private fun idrNal(): ByteArray = byteArrayOf(0x65, 0x88.toByte(), 0x84.toByte(), 0x21)
    private fun pNal(seed: Int): ByteArray = byteArrayOf(0x41, 0x9A.toByte(), 0x24, (0x40 + seed).toByte())

    private fun annexB(vararg nals: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (nal in nals) {
            out.write(byteArrayOf(0, 0, 0, 1), 0, 4)
            out.write(nal, 0, nal.size)
        }
        return out.toByteArray()
    }
}
