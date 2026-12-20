package io.github.hypercar.webcast

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

// 说明：本文件是「浏览器投屏」的零依赖 HTTP + WebSocket 服务器。
// 为什么手写：HyperCar 不引入 Ktor/NanoHTTPD，而 Android 上没有 com.sun.net.httpserver，
// 所以只能用 java.net.ServerSocket 自己解析 HTTP 与 RFC 6455 帧。整个文件只用 java.*，
// 方便在本地 JVM 单测里直接跑（不需要 Robolectric / 真机）。

private const val WS_PATH = "/ws"

/** WebSocket 单条消息（含所有分片拼起来之后）的上限：1 MiB，超限直接断开该客户端。 */
private const val MAX_MESSAGE_BYTES = 1 shl 20

/**
 * 浏览器投屏的视频分片积压上限（片）。
 *
 * 2026-12-15 之前这里是 60，且因为分片恒以关键帧开头（`!keyframe` 分支永远进不去）实际从不触发，
 * 实测队列涨到 176 片、恢复后一次性灌出，把链路再次压垮。现在分片按 150ms 攒（约 150–300ms 一片），
 * 8 片约 1.5–2.5 秒：超过就丢掉积压的旧视频、只留最新，并要求后续从关键帧开始。
 */
private const val MEDIA_BACKLOG_LIMIT = 8

/** 音频分片积压上限（每包 20ms 时共 960ms）；超过就丢新片。 */
private const val AUDIO_BACKLOG_LIMIT = 48

/** 每个客户端的发送队列容量；只是兜底，正常情况下由 MEDIA_BACKLOG_LIMIT 先触发。 */
private const val CLIENT_QUEUE_CAPACITY = 512

/** HTTP 请求的读超时：防止半开连接一直占着处理线程。 */
private const val HTTP_SOCKET_TIMEOUT_MS = 10_000
private const val MAX_HTTP_LINE_BYTES = 8 * 1024
private const val MAX_HTTP_HEADER_BYTES = 32 * 1024
private const val MAX_HTTP_HEADER_COUNT = 64

/** 写线程空闲轮询间隔：用 poll 带超时，这样 stop() 能及时唤醒它退出。 */
private const val WRITER_POLL_TIMEOUT_MS = 500L

/** 服务端 → 浏览器的二进制帧首字节：帧类型。定义见 docs/WEB-CAST.md §2。 */
private const val VIDEO_TYPE_INIT: Byte = 0x01
/** 媒体分片（moof+mdat），从 GOP 中间开始（首样本是 P 帧）。 */
private const val VIDEO_TYPE_MEDIA: Byte = 0x02
private const val AUDIO_TYPE_FORMAT: Byte = 0x03
private const val AUDIO_TYPE_PCM: Byte = 0x04
private const val AUDIO_TYPE_RESUMED: Byte = 0x06
/** 媒体分片，以关键帧（IDR）开头。浏览器据此记录关键帧位置（seek 只跳到关键帧）。 */
private const val VIDEO_TYPE_MEDIA_KEY: Byte = 0x05

private val EMPTY_BYTES = ByteArray(0)

/**
 * 零依赖 HTTP + WebSocket 服务器（纯 JVM，不 import android.*）。
 *
 * 线程模型：
 * - accept 线程：只在 start() 后存在，负责接受 TCP 连接；
 * - 每个 HTTP 连接一个临时处理线程（请求处理完即结束）；
 * - 每个 WebSocket 客户端一个读线程 + 一个写线程，断开时全部退出；
 * - 任意线程都可以调用 sendXxx/offerMedia，通过每客户端的阻塞队列串行化发送。
 *
 * @param port 监听端口；传 0 由系统分配（可用 [boundPort] 查实际端口，测试用）。
 * @param access 非回环地址必须绑定本轮授权与 TLS。
 * @param assets 路径 → 资源内容；返回 null 表示 404。路径已去掉 query（"/"、"/app.js"、"/style.css"）。
 * @param log 日志回调；服务器内部不会抛异常给调用方（除 start() 的绑定失败）。
 */
internal class WebCastServer(
    private val port: Int,
    private val assets: (String) -> ByteArray?,
    private val log: (String) -> Unit = {},
    private val access: BrowserAccess? = null,
    private val tls: BrowserTls? = null,
) {
    private val host = access?.host ?: "127.0.0.1"
    init {
        require(access == null || access.port == port)
        require(host == "127.0.0.1" || tls != null)
    }
    private val handoff = Any()
    @Volatile private var active: Client? = null
    private val deadlines = java.util.concurrent.ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "WebCast-deadlines").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    /** 生命周期/输入回调。方法都在服务器内部线程上调用，实现方不要做长阻塞。 */
    interface Listener {
        /** 第一个客户端连上（0→1）。兼容入口：未覆盖 [onClientJoined] 的监听者仍会收到它。 */
        fun onFirstClient()

        /**
         * 新客户端注册**之前**（在 `replayInit` 入队 INIT 之前）回调。
         *
         * 用于让上层先把合成时间轴归零：若等到 [onClientJoined] 才 reset，`replayInit` 之后、回调之前
         * 编码线程可能发出旧时间轴的关键帧分片，新客户端会先收到旧大 `tfdt` 再收到归零后的片。
         */
        fun onClientJoining() = Unit

        /**
         * **任意**客户端注册成功：首个客户端（`continued=false`）与接管/刷新/宽限期重连
         * （`continued=true`，旧连接随后会被关闭）都会回调。
         *
         * 为什么必须覆盖它：会话已在运行时（20s 拆除宽限期内刷新/第二个窗口接管），
         * 新客户端会被置为等关键帧，而旧实现只在 0→1 时回调 `onFirstClient`，源端静止
         * （全屏地图停稳）时没有任何新帧可触发 IDR 请求 → 新页面永久停在等待首帧。
         * 默认实现把首个客户端转发给 [onFirstClient]，保持旧监听者兼容。
         */
        fun onClientJoined(continued: Boolean) {
            if (!continued) onFirstClient()
        }

        /** 最后一个客户端断开（Hub 在这里停编码器省电）。 */
        fun onLastClient()

        /** 浏览器发来的文本帧（触摸/按键/ping 的 JSON）。 */
        fun onText(json: String)
    }

    private val clientsLock = Any()

    // 用 ArrayList + 显式锁而不是 CopyOnWriteArrayList：需要「0→1 / 1→0」的原子判定来做回调。
    private val clients = ArrayList<Client>()

    // 已经 accept、但还没结束的 HTTP socket（WebSocket 升级后移交给 Client 管理，会从这里移除）。
    private val openSockets: MutableSet<Socket> =
        Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())

    private val droppedCounter = AtomicLong(0L)
    private val cutCounter = AtomicLong(0L)
    private val writeStallCounter = AtomicLong(0L)
    private val clientSeq = AtomicLong(0L)

    @Volatile private var listener: Listener? = null
    @Volatile private var running = false
    @Volatile private var stopping = false
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null

    /** 最近一次的 INIT（ftyp+moov）。新客户端连上时先补发它，避免等下一次编码器重启。 */
    @Volatile private var lastInit: ByteArray? = null

    /** 实际监听端口；未启动时返回 -1。 */
    val boundPort: Int
        get() = serverSocket?.localPort ?: -1

    /** 当前 WebSocket 客户端数量。 */
    val clientCount: Int
        get() = synchronized(clientsLock) { clients.size }

    /** 累计丢弃的帧数量（视频/音频/切流/兜底淘汰，背压诊断用）。 */
    val droppedFrames: Long
        get() = droppedCounter.get()

    /**
     * 累计「队列积压切流」次数（链路停顿信号，自适应用）。
     *
     * 不能拿 droppedFrames 当链路信号：新客户端连入/INIT 变化时处于 awaitingKeyframe，
     * 期间丢弃的非关键帧分片也会计入 droppedFrames，会在每次页面连接时误触发降码率。
     */
    val cutEvents: Long
        get() = cutCounter.get()

    /** 累计「单次写阻塞 ≥200ms」事件数（链路停顿信号，自适应用）。 */
    val writeStallEvents: Long
        get() = writeStallCounter.get()

    /** 当前所有客户端发送队列里的帧数（诊断用）。 */
    fun queuedFrames(): Int = synchronized(clientsLock) { clients.sumOf { it.queuedFrameCount() } }

    /** 设置回调监听器。允许先 start() 再 setListener。 */
    fun setListener(listener: Listener) {
        this.listener = listener
    }

    /**
     * 绑定端口并开始 accept。
     *
     * @throws IOException 端口被占用 / 无权限绑定时抛出（由调用方决定是否提示用户改端口）。
     */
    @Synchronized
    fun start() {
        if (running) {
            log("服务已在运行，忽略重复 start()")
            return
        }
        val socket = tls?.factory?.createServerSocket()?.apply {
            val secure = this as javax.net.ssl.SSLServerSocket
            secure.enabledProtocols = secure.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
        } ?: ServerSocket()
        try {
            socket.reuseAddress = true
            // backlog 给小一点：车机场景最多几个浏览器，50 足够，也能挡住连接风暴。
            socket.bind(InetSocketAddress(host, port), 50)
        } catch (e: IOException) {
            runCatching { socket.close() }
            log("绑定 $host:$port 失败: ${e.message}")
            throw e
        }
        serverSocket = socket
        running = true
        stopping = false
        acceptThread = Thread({ acceptLoop(socket) }, "WebCastServer-accept").apply {
            isDaemon = true
            start()
        }
        log("HTTP/WS 服务已监听 $host:${socket.localPort}")
    }

    /**
     * 停止服务：关监听 socket + 断开所有客户端。
     *
     * 注意：显式 stop() 不触发 [Listener.onLastClient]——这是调用方主动拆机，
     * 回调留给「浏览器自己断开」的路径，避免 Hub 在已经关停的过程中被回调二次启动编码器。
     */
    @Synchronized
    fun stop() {
        if (!running) return
        // 与 registerClient 用同一把 clientsLock 完成「关闭入口 + 快照客户端」：
        // 否则 WS 升级线程可能在 running 检查之后、clients 清理之前把新客户端加进来（泄漏 socket/线程）。
        val closing: List<Client>
        synchronized(clientsLock) {
            running = false
            // stopping 先置位：接下来客户端清理时不要回调 onLastClient。
            stopping = true
            closing = ArrayList(clients)
        }
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.let { thread ->
            thread.interrupt()
            runCatching { thread.join(1_000) }
        }
        acceptThread = null

        // 未升级的 HTTP 连接可能还卡在读取上，先关掉这些 socket 释放线程。
        for (socket in openSockets.toList()) closeQuietly(socket)
        openSockets.clear()
        deadlines.shutdown()
        active = null

        // 关所有 WebSocket 客户端；close() 会关 socket、清队列、让读写线程退出。
        for (client in closing) client.close()
        synchronized(clientsLock) { clients.clear() }
        log("HTTP/WS 服务已停止")
    }

    /**
     * 广播 INIT 段（framebuffer init = ftyp+moov）。
     *
     * 会同时记住这份 INIT：之后新连上的客户端会立刻补发，不需要等编码器重建。
     * 对已经收到过「完全相同 INIT」的客户端会跳过，避免 Hub 在 onFirstClient 里再发一次
     * 造成 MSE 重复 append init 段。
     */
    fun sendVideoInit(payload: ByteArray) {
        if (payload.isEmpty()) {
            log("忽略空的 INIT 段")
            return
        }
        // 必须复制：调用方的缓冲区可能在下一帧被复用/覆盖。
        val init = payload.copyOf()
        lastInit = init
        val snapshot = clientSnapshot()
        var sent = 0
        for (client in snapshot) {
            if (client.offerInit(init)) sent++
        }
        log("INIT ${init.size}B 已发送给 $sent/${snapshot.size} 个客户端")
    }

    /** 广播媒体分片（moof+mdat），按关键帧起始标成 0x05。不做丢帧策略——需要背压保护请用 offerMedia。 */
    fun sendVideoMedia(payload: ByteArray) {
        broadcastMedia(payload, keyframe = true, applyBackpressure = false)
    }

    /**
     * 带背压的媒体帧广播（Hub 的推荐入口）。
     *
     * 每个客户端独立判断（2026-12-15 改为「切流」策略）：
     *  - 处于「等关键帧」（新连入 / INIT 变化 / 上次切流）时，只接受关键帧分片；
     *  - 队列里视频分片积压 ≥ [MEDIA_BACKLOG_LIMIT]（约 1.5–2.5s，分片 150–300ms）时，
     *    把已积压的视频全部丢弃、只留最新，随后等下一个关键帧——而不是保留十几秒旧数据
     *    在链路恢复后一次性灌出（旧数据到浏览器也会被 seek 跳过，等于白传且二次拥塞）。
     * 被丢弃的帧计入 [droppedFrames]；Hub 通过 [needsKeyframe] 触发编码器立即出 IDR。
     */
    fun offerMedia(payload: ByteArray, keyframe: Boolean) {
        broadcastMedia(payload, keyframe, applyBackpressure = true)
    }

    /** 是否有客户端在「等关键帧」：新连入、INIT 变化、或切流丢积压之后（Hub 据此请求编码器出 IDR）。 */
    fun needsKeyframe(): Boolean = clientSnapshot().any { it.isAwaitingKeyframe }

    /** 广播一条文本帧（JSON），例如 pong / 状态通知。 */
    fun sendText(json: String) {
        if (json.isEmpty()) return
        val payload = json.toByteArray(StandardCharsets.UTF_8)
        if (payload.size > MAX_MESSAGE_BYTES) {
            log("文本消息 ${payload.size}B 超过 1MiB 上限，已丢弃")
            return
        }
        val frame = OutFrame(WebSocketCodec.OP_TEXT, EMPTY_BYTES, payload)
        for (client in clientSnapshot()) client.enqueue(frame)
    }

    // ------------------------------------------------------------------------------------
    // accept / HTTP
    // ------------------------------------------------------------------------------------

    private fun acceptLoop(socket: ServerSocket) {
        while (running) {
            val accepted = try {
                socket.accept()
            } catch (e: IOException) {
                // stop() 关闭监听 socket 时这里必然抛异常；running=false 表示正常退出。
                if (running) log("accept 失败: ${e.message}")
                break
            }
            if (openSockets.size >= 12) {
                closeQuietly(accepted)
                continue
            }
            openSockets.add(accepted)
            // stop() 恰好把 running 置 false 时，accept 可能刚返回：这里补一刀，别把连接漏到 shutdown 之后。
            if (!running) {
                openSockets.remove(accepted)
                closeQuietly(accepted)
                break
            }
            val expiry = deadlines.schedule({
                if (openSockets.remove(accepted)) closeQuietly(accepted)
            }, 12, TimeUnit.SECONDS)
            val handler = Thread({
                try {
                    handleHttpConnection(accepted)
                } catch (t: Throwable) {
                    // 单个连接出错不能影响 accept 线程，也不能把异常抛到线程外。
                    log("HTTP 连接处理异常: ${t.message}")
                    closeQuietly(accepted)
                } finally {
                    expiry.cancel(false)
                    openSockets.remove(accepted)
                }
            }, "WebCastServer-http").apply { isDaemon = true }
            handler.start()
        }
    }

    private fun handleHttpConnection(socket: Socket) {
        socket.tcpNoDelay = true
        socket.soTimeout = HTTP_SOCKET_TIMEOUT_MS
        val input = BufferedInputStream(socket.getInputStream(), 8 * 1024)
        val output = BufferedOutputStream(socket.getOutputStream(), 16 * 1024)
        var upgraded = false
        try {
            val request = try {
                readHttpRequest(input)
            } catch (e: IOException) {
                // 请求行/头非法：返回 400 比直接断开更利于排查。
                log("非法 HTTP 请求: ${e.message}")
                runCatching { writeResponse(output, 400, "Bad Request", "Bad Request") }
                return
            } ?: return // 对端什么都没发就断了

            // 与 stop() 竞争时（本连接在 shutdown 前一刻被 accept），直接回 503 并断开，
            // 避免 stop() 已经清理完 client 列表后这条连接又注册进来变成「泄漏的客户端」。
            if (!running) {
                runCatching { writeResponse(output, 503, "Service Unavailable", "Server stopping") }
                return
            }

            if (access != null && request.headers["host"] != access.authority) {
                writeResponse(output, 403, "Forbidden", "Invalid Host")
                return
            }
            if (request.method != "GET") {
                runCatching {
                    writeResponse(
                        output, 405, "Method Not Allowed", "Method Not Allowed",
                        mapOf("Allow" to "GET"),
                    )
                }
                return
            }
            if (request.path == WS_PATH) {
                upgraded = upgradeToWebSocket(socket, input, output, request)
                return
            }
            if (request.path == "/auth") {
                // 预检 PIN：页面提交后先问这里，错了能立刻提示，不用等 WS 三次失败。
                val token = access?.authenticate(request.headers["x-cast-pin"].orEmpty())
                if (token != null) {
                    writeResponse(output, 200, "OK", token)
                } else {
                    writeResponse(output, 403, "Forbidden", "bad pin")
                }
                return
            }
            serveAsset(output, request.path)
        } catch (e: SocketTimeoutException) {
            log("HTTP 请求读取超时")
        } catch (e: IOException) {
            log("HTTP 连接读写异常: ${e.message}")
        } finally {
            // 升级成功的 socket 已交给 Client 管理，这里绝不能关。
            if (!upgraded) closeQuietly(socket)
        }
    }

    private class HttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        /** URL 里 `?` 之后的部分（不含 `?`），鉴权参数从这儿取。 */
    )

    /**
     * 解析一个最小可用的 HTTP/1.x 请求（只支持 GET）。
     *
     * 注意：这里逐字节读取并复用同一个 BufferedInputStream，保证升级 WebSocket 后
     * 已经缓冲在流里的帧数据不会丢。
     */
    private fun readHttpRequest(input: InputStream): HttpRequest? {
        val requestLine = readHttpLine(input, MAX_HTTP_LINE_BYTES)
        if (requestLine.isNullOrBlank()) return null

        val parts = requestLine.trim().split(Regex("\\s+"))
        if (parts.size < 2) throw IOException("请求行字段不足")
        val method = parts[0].uppercase()
        var target = parts[1]

        val headers = HashMap<String, String>()
        var headerBytes = requestLine.length + 2
        var headerCount = 0
        while (true) {
            val line = readHttpLine(input, MAX_HTTP_LINE_BYTES) ?: throw IOException("请求头不完整")
            if (line.isEmpty()) break
            headerBytes += line.length + 2
            if (headerBytes > MAX_HTTP_HEADER_BYTES) throw IOException("请求头超过 $MAX_HTTP_HEADER_BYTES 字节")
            headerCount++
            if (headerCount > MAX_HTTP_HEADER_COUNT) throw IOException("请求头数量超过上限")
            val colon = line.indexOf(':')
            if (colon <= 0) continue // 非法头行直接忽略，不要太严格
            val name = line.substring(0, colon).trim().lowercase()
            val value = line.substring(colon + 1).trim()
            // 同名头合并（Sec-WebSocket-Protocol 之类可能重复），逗号是 RFC 允许的分隔符。
            headers[name] = headers[name]?.let { "$it,$value" } ?: value
        }

        // 兼容代理发来的 absolute-form：GET http://host:port/path HTTP/1.1
        if (target.startsWith("http://", ignoreCase = true) || target.startsWith("https://", ignoreCase = true)) {
            val schemeEnd = target.indexOf("://") + 3
            val slash = target.indexOf('/', schemeEnd)
            target = if (slash >= 0) target.substring(slash) else "/"
        }
        val path = target.substringBefore('?').substringBefore('#').ifEmpty { "/" }
        if (!path.startsWith("/")) throw IOException("非法的请求路径: $path")
        return HttpRequest(method, path, headers)
    }

    /** 读一行 ASCII（以 \n 结尾，去掉可选 \r）；EOF 在行首返回 null。 */
    private fun readHttpLine(input: InputStream, limit: Int): String? {
        val buffer = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b < 0) {
                if (buffer.size() == 0) return null
                throw EOFException("HTTP 行在读取途中结束")
            }
            if (b == '\n'.code) {
                val bytes = buffer.toByteArray()
                val length = if (bytes.isNotEmpty() && bytes[bytes.size - 1] == '\r'.code.toByte()) {
                    bytes.size - 1
                } else {
                    bytes.size
                }
                return String(bytes, 0, length, StandardCharsets.ISO_8859_1)
            }
            buffer.write(b)
            if (buffer.size() > limit) throw IOException("HTTP 行超过 $limit 字节")
        }
    }

    private fun serveAsset(output: OutputStream, path: String) {
        if (path == "/health") {
            writeResponse(output, 200, "OK", "ok", contentType = "text/plain; charset=utf-8")
            return
        }
        val body = try {
            assets(path)
        } catch (t: Throwable) {
            // 资源读取是外部回调（Android 侧读 assets），异常时回 500 而不是断连接。
            log("assets(\"$path\") 回调异常: ${t.message}")
            null
        }
        if (body == null) {
            writeResponse(output, 404, "Not Found", "Not Found")
            return
        }
        writeResponse(output, 200, "OK", body, contentTypeFor(path))
    }

    private fun contentTypeFor(path: String): String = when {
        path == "/" || path.endsWith(".html") -> "text/html; charset=utf-8"
        path.endsWith(".js") -> "application/javascript"
        path.endsWith(".css") -> "text/css"
        else -> "application/octet-stream"
    }

    /** 写一个自带 Content-Length、并声明 Connection: close 的完整响应后由调用方关连接。 */
    private fun writeResponse(
        output: OutputStream,
        status: Int,
        reason: String,
        body: ByteArray,
        contentType: String = "text/plain; charset=utf-8",
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        val header = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            // no-store：app.js/index.html 迭代频繁，避免车机浏览器用旧缓存。
            append("X-Frame-Options: DENY\r\nReferrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n")
            for ((name, value) in extraHeaders) {
                append(name).append(": ").append(value).append("\r\n")
            }
            append("\r\n")
        }
        output.write(header.toByteArray(StandardCharsets.ISO_8859_1))
        output.write(body)
        output.flush()
    }

    /** 字符串包体重载（错误页/健康检查等纯文本响应）。 */
    private fun writeResponse(
        output: OutputStream,
        status: Int,
        reason: String,
        body: String,
        extraHeaders: Map<String, String> = emptyMap(),
        contentType: String = "text/plain; charset=utf-8",
    ) {
        writeResponse(output, status, reason, body.toByteArray(StandardCharsets.UTF_8), contentType, extraHeaders)
    }

    // ------------------------------------------------------------------------------------
    // WebSocket 升级
    // ------------------------------------------------------------------------------------

    private fun upgradeToWebSocket(
        socket: Socket,
        input: InputStream,
        output: OutputStream,
        request: HttpRequest,
    ): Boolean {
        if (!running) {
            writeResponse(output, 503, "Service Unavailable", "Server stopping")
            return false
        }
        val protocol = request.headers["sec-websocket-protocol"]
        if (access != null && !access.accepts(request.headers["origin"], protocol)) {
            // 明确回 403：浏览器页面上能据此提示"PIN 不对"，而不是干等。
            writeResponse(output, 403, "Forbidden", "PIN required or wrong")
            log("拒绝未通过鉴权的 WebSocket 连接")
            return false
        }
        val upgrade = request.headers["upgrade"]?.lowercase()
        if (upgrade == null || "websocket" !in upgrade) {
            writeResponse(output, 400, "Bad Request", "Expected Upgrade: websocket")
            return false
        }
        val version = request.headers["sec-websocket-version"]?.trim()
        if (version != null && version != "13") {
            writeResponse(
                output, 426, "Upgrade Required", "Only WebSocket version 13 is supported",
                extraHeaders = mapOf("Sec-WebSocket-Version" to "13"),
            )
            return false
        }
        val key = request.headers["sec-websocket-key"]?.trim()
        if (key.isNullOrEmpty() || !isValidWebSocketKey(key)) {
            writeResponse(output, 400, "Bad Request", "Missing or invalid Sec-WebSocket-Key")
            return false
        }
        val response = buildString {
            append("HTTP/1.1 101 Switching Protocols\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            if (access != null) append("Sec-WebSocket-Protocol: $protocol\r\n")
            append("Sec-WebSocket-Accept: ").append(WebSocketCodec.computeAcceptKey(key)).append("\r\n")
            append("\r\n")
        }
        output.write(response.toByteArray(StandardCharsets.ISO_8859_1))
        output.flush()

        // 升级之后进入 WebSocket 长连接：不能再用 HTTP 的读超时。
        socket.soTimeout = 30_000
        val client = Client(socket, input, output, clientSeq.incrementAndGet())
        if (!registerClient(client)) {
            // stop() 在本连接升级完成的同时发生：101 已写出，直接关 socket 让浏览器重连。
            log("服务正在停止，丢弃刚升级完成的连接")
            return false
        }
        client.start()
        return true
    }

    /** Sec-WebSocket-Key 必须是 base64 编码的 16 字节随机数（RFC 6455 §4.2.1）。 */
    private fun isValidWebSocketKey(key: String): Boolean = try {
        Base64.getDecoder().decode(key).size == 16
    } catch (e: IllegalArgumentException) {
        false
    }

    // ------------------------------------------------------------------------------------
    // 客户端集合
    // ------------------------------------------------------------------------------------

    private fun clientSnapshot(): List<Client> = synchronized(clientsLock) { ArrayList(clients) }

    // Serialize input with the ownership switch. Never wait for the previous socket's writer.
    private fun registerClient(client: Client): Boolean = synchronized(handoff) {
        if (!running) return false
        val previous = active
        active = null
        if (previous != null) {
            synchronized(clientsLock) { clients.remove(previous) }
            previous.retire()
        }
        notifyListener { it.onClientJoining() }
        synchronized(clientsLock) {
            if (!running) return false
            lastInit?.let { client.replayInit(it) }
            // WebCastHub sends this client its own format before the first audio packet.
            clients.add(client)
            active = client
        }
        notifyListener { it.onClientJoined(previous != null) }
        true
    }

    private fun unregisterClient(client: Client) = synchronized(handoff) {
        synchronized(clientsLock) { clients.remove(client) }
        if (active === client) {
            active = null
            if (!stopping) notifyListener { it.onLastClient() }
        }
    }

    private fun notifyListener(block: (Listener) -> Unit) {
        val current = listener ?: return
        try {
            block(current)
        } catch (t: Throwable) {
            // 回调是 Hub 的代码，抛异常不能连累服务器线程。
            log("Listener 回调异常: ${t.message}")
        }
    }

    fun discardQueuedAudio() {
        for (client in clientSnapshot()) client.discardQueued(2)
    }

    /**
     * 广播音频格式（0x03）：9 字节 `codecId(1) | sampleRate(4 BE) | channels(4 BE)`。
     *
     * 用固定小头而不是 JSON，是为了让浏览器在音频线程上零解析开销地配置 AudioContext。
     */
    fun sendAudioFormat(codecId: Int, sampleRate: Int, channels: Int, resume: Int = 0) {
        // 9 字节：codecId(1) | sampleRate(4 BE) | channels(4 BE)
        // codecId: 0=裸 PCM(int16 LE) 3=连续 Opus
        // Optional big-endian resume number after the original 9-byte header.
        val header = ByteArray(if (resume > 0) 13 else 9)
        if (resume > 0) java.nio.ByteBuffer.wrap(header).putInt(9, resume)
        header[0] = codecId.toByte()
        header[1] = (sampleRate ushr 24).toByte()
        header[2] = (sampleRate ushr 16).toByte()
        header[3] = (sampleRate ushr 8).toByte()
        header[4] = sampleRate.toByte()
        header[5] = (channels ushr 24).toByte()
        header[6] = (channels ushr 16).toByte()
        header[7] = (channels ushr 8).toByte()
        header[8] = channels.toByte()
        val frame = OutFrame(WebSocketCodec.OP_BINARY, byteArrayOf(AUDIO_TYPE_FORMAT), header)
        for (client in clientSnapshot()) client.enqueue(frame)
    }

    /**
     * 广播音频。初始流为 0x04，恢复后为 0x06 + 4 字节大端恢复序号 + PCM 或 Opus。
     *
     * 音频队列积压 ≥ `AUDIO_BACKLOG_LIMIT`（48 片）时丢新片，避免延迟越堆越大；
     * 视频队列积压达 `MEDIA_BACKLOG_LIMIT` 时由 [Client.offerMedia] 清理积压视频，不打断音频。
     */
    fun offerAudio(payload: ByteArray, resume: Int = 0) {
        if (payload.isEmpty()) return
        val prefix = if (resume == 0) byteArrayOf(AUDIO_TYPE_PCM) else byteArrayOf(
            AUDIO_TYPE_RESUMED, (resume ushr 24).toByte(), (resume ushr 16).toByte(),
            (resume ushr 8).toByte(), resume.toByte())
        val frame = OutFrame(WebSocketCodec.OP_BINARY, prefix, payload.copyOf())
        for (client in clientSnapshot()) client.offerAudio(frame)
    }

    private fun broadcastMedia(payload: ByteArray, keyframe: Boolean, applyBackpressure: Boolean) {
        if (payload.isEmpty()) return
        // 只复制一次，所有客户端共享这份不可变数据；调用方的编码缓冲区可能被复用。
        val copy = payload.copyOf()
        // 分片是否从关键帧开始要告诉浏览器：它只在关键帧处 seek，丢片后也能据此判断要不要请求 IDR。
        val type = if (keyframe) VIDEO_TYPE_MEDIA_KEY else VIDEO_TYPE_MEDIA
        val frame = OutFrame(WebSocketCodec.OP_BINARY, byteArrayOf(type), copy)
        for (client in clientSnapshot()) {
            if (applyBackpressure) client.offerMedia(frame, keyframe) else client.enqueue(frame)
        }
    }

    // ------------------------------------------------------------------------------------
    // 单个 WebSocket 客户端
    // ------------------------------------------------------------------------------------

    private class OutFrame(
        val opcode: Int,
        /** 二进制帧的首字节类型（INIT/MEDIA）；文本帧为空。 */
        val prefix: ByteArray,
        val payload: ByteArray,
    )

    /**
     * inner class：需要访问外层的 log / droppedCounter / unregisterClient。
     *
     * 每个客户端有独立的发送队列，写线程串行消费，保证多线程 sendVideoMedia 不会把帧写乱；
     * 读线程只负责解析浏览器发来的帧并回调 Listener。
     */
    private inner class Client(
        private val socket: Socket,
        private val input: InputStream,
        private val output: OutputStream,
        val id: Long,
    ) {
        private val queue = LinkedBlockingQueue<OutFrame>(CLIENT_QUEUE_CAPACITY)
        private val messageReader = WebSocketMessageReader(8192)

        @Volatile private var closed = false

        // 发送侧统计（诊断：区分「网络/客户端收得慢（写阻塞）」与「浏览器解码慢（写很快）」）
        private val sentFrames = AtomicLong(0L)
        private val sentBytes = AtomicLong(0L)
        private val writeBlockTotalMs = AtomicLong(0L)
        private val writeBlockMaxMs = AtomicLong(0L)
        private val writeSlowCount = AtomicLong(0L)
        private val lastWriteAt = AtomicLong(0L)
        @Volatile private var lastStatsLogAt = 0L
        @Volatile private var lastSlowLogAt = 0L
        // 队列里当前积压的音视频帧数（INIT/文本不计）；切流、兜底淘汰、写线程消费时同步维护。
        private val queuedVideo = AtomicInteger(0)
        private val queuedAudio = AtomicInteger(0)
        private var videoDrops = 0L
        private var audioDrops = 0L
        private var cutEvents = 0L

        fun queuedFrameCount(): Int = queue.size

        /** 已经发给该客户端的 INIT（用于去重，避免重复 append init 段）。 */
        @Volatile private var receivedInit: ByteArray? = null

        private val writeThread = Thread({ writeLoop() }, "WebCastServer-ws-writer-$id").apply {
            isDaemon = true
        }
        private val readThread = Thread({ readLoop() }, "WebCastServer-ws-reader-$id").apply {
            isDaemon = true
        }

        fun start() {
            writeThread.start()
            readThread.start()
        }

        /** 新连接补发 INIT；在 add 到 clients 之前调用，保证它是队列里的第一帧。 */
        fun replayInit(init: ByteArray) {
            receivedInit = init
            // 新客户端从半路接入：MSE 要从关键帧才能解码，先只喂关键帧（Hub 会立刻请求编码器出 IDR）。
            awaitingKeyframe = true
            queue.offer(OutFrame(WebSocketCodec.OP_BINARY, byteArrayOf(VIDEO_TYPE_INIT), init))
        }

        /** 广播 INIT：完全相同则跳过。返回是否真的入队。 */
        fun offerInit(init: ByteArray): Boolean {
            if (closed) return false
            val previous = receivedInit
            if (previous != null && previous.contentEquals(init)) return false
            receivedInit = init
            // INIT 变化（SPS/分辨率变化）后客户端会重建 MSE，同样要等下一个关键帧。
            awaitingKeyframe = true
            return enqueue(OutFrame(WebSocketCodec.OP_BINARY, byteArrayOf(VIDEO_TYPE_INIT), init))
        }

        /**
         * 是否在等下一个关键帧。
         *
         * 为什么必须等：分片现在可能从 GOP 中间开始（150ms 攒片），一旦丢掉其中一片，
         * 后面的分片就缺参考帧 —— 浏览器会**花屏/整块 UI 不刷新**，直到下一个 IDR 才恢复。
         * 所以丢掉积压 / 新连入 / INIT 变化后都进入「等关键帧」状态，期间不再喂非关键帧分片。
         */
        @Volatile private var awaitingKeyframe = false
        val isAwaitingKeyframe: Boolean get() = awaitingKeyframe

        /** 带背压的媒体帧入队。返回 false 表示被丢弃（已计入 droppedFrames）。 */
        fun offerMedia(frame: OutFrame, keyframe: Boolean): Boolean {
            if (closed) return false
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastStatsLogAt >= 5_000L) {
                lastStatsLogAt = nowMs
                val lastWrite = lastWriteAt.get()
                log("发送统计 #$id 队列=${queue.size}(视频${queuedVideo.get()} 音频${queuedAudio.get()}) " +
                    "已发=${sentFrames.get()}帧/${sentBytes.get() / 1024}KB " +
                    "写阻塞=累计${writeBlockTotalMs.get()}ms/最大${writeBlockMaxMs.get()}ms/慢写${writeSlowCount.get()}次 " +
                    "丢弃=视频${videoDrops}/音频${audioDrops} 切流=${cutEvents} " +
                    "距上次写=${if (lastWrite > 0) nowMs - lastWrite else -1}ms")
            }
            if (awaitingKeyframe && !keyframe) {
                droppedCounter.incrementAndGet()
                videoDrops++
                return false
            }
            if (queuedVideo.get() >= MEDIA_BACKLOG_LIMIT) {
                // 链路/客户端收得慢：队列已积压 >1.5–2.5 秒的旧视频。全部切掉、只让最新分片通过，
                // 并要求后续从关键帧开始（等下一个 IDR）。旧数据到浏览器也是被 seek 跳过，留它只会二次拥塞。
                val before = queuedVideo.get()
                val dropped = discardQueued(1)
                cutEvents++
                cutCounter.incrementAndGet()
                awaitingKeyframe = true
                log("客户端 #$id 视频积压 $before 片 → 切流丢弃 $dropped 帧，等下一个关键帧（切流累计 $cutEvents）")
            }
            if (awaitingKeyframe && !keyframe) {
                droppedCounter.incrementAndGet()
                videoDrops++
                return false
            }
            if (keyframe) {
                if (awaitingKeyframe) log("客户端 #$id 等到了关键帧，恢复发送")
                awaitingKeyframe = false
            }
            return enqueue(frame)
        }

        /** 音频入队：积压太多就丢新片，避免越积越旧。 */
        fun offerAudio(frame: OutFrame): Boolean {
            if (closed) return false
            if (queuedAudio.get() >= AUDIO_BACKLOG_LIMIT) {
                droppedCounter.incrementAndGet()
                audioDrops++
                return false
            }
            return enqueue(frame)
        }

        /** 0=其他（INIT/文本/控制），1=视频媒体分片，2=音频分片。 */
        private fun mediaKind(frame: OutFrame): Int {
            if (frame.prefix.isEmpty()) return 0
            return when (frame.prefix[0]) {
                VIDEO_TYPE_MEDIA, VIDEO_TYPE_MEDIA_KEY -> 1
                AUDIO_TYPE_PCM, AUDIO_TYPE_RESUMED -> 2
                else -> 0
            }
        }

        private fun countQueued(frame: OutFrame, delta: Int) {
            when (mediaKind(frame)) {
                1 -> queuedVideo.addAndGet(delta)
                2 -> queuedAudio.addAndGet(delta)
            }
        }

        private fun noteDropped(frame: OutFrame) {
            when (mediaKind(frame)) {
                1 -> videoDrops++
                2 -> audioDrops++
            }
        }

        // Never pull format/control frames out and re-enqueue them behind a
        // concurrent audio packet. The writer may already own a polled frame.
        fun discardQueued(kind: Int): Int {
            var dropped = 0
            for (frame in queue) {
                if (mediaKind(frame) == kind && queue.remove(frame)) {
                    countQueued(frame, -1)
                    noteDropped(frame)
                    dropped++
                }
            }
            if (dropped > 0) droppedCounter.addAndGet(dropped.toLong())
            return dropped
        }

        fun enqueue(frame: OutFrame): Boolean {
            if (closed || terminal != null) return false
            if (queue.offer(frame)) {
                countQueued(frame, 1)
                return true
            }
            // 队列满（几乎只会是 INIT/文本撑爆）：丢最旧的一帧腾位置。
            // 最旧的通常是过期的视频帧，丢掉比阻塞编码线程更划算。
            val evicted = queue.poll()
            if (evicted != null) {
                countQueued(evicted, -1)
                noteDropped(evicted)
                droppedCounter.incrementAndGet()
            }
            val added = queue.offer(frame)
            if (added) countQueued(frame, 1)
            return added
        }

        @Volatile private var terminal: OutFrame? = null

        fun retire() {
            val notice = OutFrame(WebSocketCodec.OP_TEXT, EMPTY_BYTES, "{\"t\":\"replaced\"}".toByteArray())
            terminal = notice
            queue.clear()
            queue.offer(notice)
            deadlines.schedule({ close() }, 750, TimeUnit.MILLISECONDS)
        }

        fun close() {
            if (closed) return
            closed = true
            queue.clear()
            queuedVideo.set(0)
            queuedAudio.set(0)
            closeQuietly(socket)
            // 先从 clients 移除，再让线程退出；这样 onLastClient 只会触发一次。
            unregisterClient(this)
            if (Thread.currentThread() !== writeThread) writeThread.interrupt()
            if (Thread.currentThread() !== readThread) readThread.interrupt()
        }

        private fun writeLoop() {
            try {
                while (!closed) {
                    // poll 带超时：stop()/close() 会 interrupt，能及时醒来。
                    val frame = queue.poll(WRITER_POLL_TIMEOUT_MS, TimeUnit.MILLISECONDS) ?: continue
                    if (frame !== terminal && terminal != null) continue
                    countQueued(frame, -1)
                    writeFrame(frame)
                    if (frame === terminal || frame.opcode == WebSocketCodec.OP_CLOSE) {
                        // 先把 close 帧写出去（flush 已在 writeFrame 里），再收尾。
                        close()
                        return
                    }
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                if (!closed) log("客户端 #$id 写失败: ${e.message}")
                close()
            }
        }

        private fun writeFrame(frame: OutFrame) {
            val length = frame.prefix.size + frame.payload.size
            val started = System.nanoTime()
            // 分三次写（头 / 类型前缀 / 载荷）而不是拼成一个大数组：视频帧可能几十 KB，
            // 避免每个客户端每帧都多一次整块内存拷贝。
            output.write(WebSocketCodec.encodeHeader(frame.opcode, length, fin = true))
            if (frame.prefix.isNotEmpty()) output.write(frame.prefix)
            output.write(frame.payload)
            output.flush()
            val ms = (System.nanoTime() - started) / 1_000_000L
            sentFrames.incrementAndGet()
            sentBytes.addAndGet(length.toLong())
            writeBlockTotalMs.addAndGet(ms)
            writeBlockMaxMs.updateAndGet { maxOf(it, ms) }
            lastWriteAt.set(System.currentTimeMillis())
            if (ms >= 200L) {
                writeSlowCount.incrementAndGet()
                writeStallCounter.incrementAndGet()
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastSlowLogAt >= 1_000L) {
                    lastSlowLogAt = nowMs
                    log("客户端 #$id 写阻塞 ${ms}ms（${length}B，队列 ${queue.size}）—— 对端收得慢/网络卡")
                }
            }
        }

        private fun readLoop() {
            var gracefulClose = false
            try {
                while (!closed) {
                    val message = messageReader.readMessage(input) ?: break
                    when (message.opcode) {
                        WebSocketCodec.OP_TEXT -> {
                            val json = String(message.payload, StandardCharsets.UTF_8)
                            synchronized(handoff) {
                                if (running && !closed && active === this) notifyListener { it.onText(json) }
                            }
                        }
                        WebSocketCodec.OP_BINARY -> log("忽略客户端 #$id 的二进制帧（${message.payload.size}B）")
                        WebSocketCodec.OP_PING -> enqueue(
                            OutFrame(WebSocketCodec.OP_PONG, EMPTY_BYTES, message.payload),
                        )
                        WebSocketCodec.OP_PONG -> Unit // 服务端没有主动 ping，忽略即可
                        WebSocketCodec.OP_CLOSE -> {
                            // 回一个 close 帧；写线程发完 close 会负责关 socket（先 flush 再断）。
                            enqueue(OutFrame(WebSocketCodec.OP_CLOSE, EMPTY_BYTES, message.payload))
                            gracefulClose = true
                            break
                        }
                        else -> {
                            log("客户端 #$id 发来未知 opcode ${message.opcode}，断开")
                            break
                        }
                    }
                }
            } catch (e: WebSocketProtocolException) {
                log("客户端 #$id WebSocket 协议错误: ${e.message}")
            } catch (e: IOException) {
                if (!closed) log("客户端 #$id 读取结束: ${e.message}")
            } catch (t: Throwable) {
                if (!closed) log("客户端 #$id 处理异常: ${t.message}")
            } finally {
                if (gracefulClose && !closed) {
                    // 给写线程最多 1 秒把 close 帧 flush 出去；超时就直接断。
                    runCatching { writeThread.join(1_000) }
                }
                close()
            }
        }
    }
}

private fun closeQuietly(socket: Socket) {
    runCatching { socket.close() }
}

// ----------------------------------------------------------------------------------------
// WebSocket 编解码（RFC 6455），独立成 public object 方便单测直接测纯逻辑
// ----------------------------------------------------------------------------------------

/**
 * WebSocket 帧编解码工具。
 *
 * 只实现 v1 需要的部分：文本/二进制/ping/pong/close、7bit/16bit/64bit 长度、
 * 分片拼接（continuation）。服务端发帧不加掩码；客户端发来的帧必须带掩码。
 */
object WebSocketCodec {
    const val OP_CONTINUATION = 0x0
    const val OP_TEXT = 0x1
    const val OP_BINARY = 0x2
    const val OP_CLOSE = 0x8
    const val OP_PING = 0x9
    const val OP_PONG = 0xA

    /** RFC 6455 规定的握手魔术字符串。 */
    const val HANDSHAKE_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

    private val DEFAULT_CLIENT_MASK = byteArrayOf(0x37, 0xFA.toByte(), 0x21, 0x3D)

    /**
     * 计算 `Sec-WebSocket-Accept` = base64(sha1(key + GUID))。
     *
     * @param clientKey 浏览器请求头里的 `Sec-WebSocket-Key` 原文（base64 字符串）。
     */
    fun computeAcceptKey(clientKey: String): String {
        val digest = MessageDigest.getInstance("SHA-1")
        val sha1 = digest.digest((clientKey + HANDSHAKE_GUID).toByteArray(StandardCharsets.ISO_8859_1))
        return Base64.getEncoder().encodeToString(sha1)
    }

    /** 编码一个完整的服务端帧（不加掩码）。测试与 ping/pong 用。 */
    fun encodeFrame(opcode: Int, payload: ByteArray, fin: Boolean = true): ByteArray {
        val header = encodeHeader(opcode, payload.size, fin)
        val frame = ByteArray(header.size + payload.size)
        header.copyInto(frame, 0)
        payload.copyInto(frame, header.size)
        return frame
    }

    /**
     * 只编码帧头（2/4/10 字节），不包含掩码位。
     *
     * 服务端写视频帧时把「头 / 类型前缀 / 载荷」分三次 write，避免整帧拷贝。
     */
    fun encodeHeader(opcode: Int, payloadLength: Int, fin: Boolean = true): ByteArray {
        require(opcode in 0x0..0xF) { "非法 opcode: $opcode" }
        require(payloadLength >= 0) { "载荷长度不能为负: $payloadLength" }
        val first = (if (fin) 0x80 else 0x00) or (opcode and 0x0F)
        return when {
            payloadLength <= 125 -> byteArrayOf(first.toByte(), payloadLength.toByte())
            payloadLength <= 0xFFFF -> byteArrayOf(
                first.toByte(),
                126,
                (payloadLength ushr 8).toByte(),
                (payloadLength and 0xFF).toByte(),
            )
            else -> {
                val header = ByteArray(10)
                header[0] = first.toByte()
                header[1] = 127
                val length = payloadLength.toLong()
                for (i in 0 until 8) {
                    header[2 + i] = (length ushr (8 * (7 - i))).toByte()
                }
                header
            }
        }
    }

    /**
     * 编码一个「客户端 → 服务端」的带掩码帧（模拟浏览器，主要给单测用）。
     *
     * @param mask 4 字节掩码；默认值固定，方便断言。
     */
    fun encodeMaskedFrame(
        opcode: Int,
        payload: ByteArray,
        fin: Boolean = true,
        mask: ByteArray = DEFAULT_CLIENT_MASK,
    ): ByteArray {
        require(mask.size == 4) { "掩码必须是 4 字节" }
        val header = encodeHeader(opcode, payload.size, fin)
        val frame = ByteArray(header.size + 4 + payload.size)
        header.copyInto(frame, 0)
        // 把 MASK 位置 1（header[1] 的高位）。
        frame[1] = (frame[1].toInt() or 0x80).toByte()
        mask.copyInto(frame, header.size)
        for (i in payload.indices) {
            frame[header.size + 4 + i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
        }
        return frame
    }
}

/** 一条完整的 WebSocket 消息（分片已经拼好）。 */
class WebSocketMessage(val opcode: Int, val payload: ByteArray)

/** WebSocket 协议错误：调用方（服务器）据此断开该客户端。 */
class WebSocketProtocolException(message: String) : IOException(message)

/**
 * 有状态的帧读取器：负责解码 **客户端 → 服务端** 的帧并拼接分片。
 *
 * 为什么有状态：分片消息可能跨多次 readMessage 调用（比如 ping 帧可能插在分片中间），
 * 累积缓冲区必须跟着同一个连接走。每个客户端持有一个实例，实例本身不需要线程安全
 * （只被该客户端的读线程使用）。
 */
class WebSocketMessageReader(private val maxMessageBytes: Int = MAX_MESSAGE_BYTES) {
    private var fragmentOpcode = -1
    private val fragments = ByteArrayOutputStream()

    /**
     * 读取下一条完整消息；对端正常 EOF（还没收到帧头）时返回 null。
     *
     * 控制帧（ping/pong/close）不参与分片拼接，会原样返回给调用方处理。
     */
    fun readMessage(input: InputStream): WebSocketMessage? {
        while (true) {
            val frame = readFrame(input) ?: return null
            val opcode = frame.opcode
            if (opcode >= 0x8) {
                validateControlFrame(frame)
                return WebSocketMessage(opcode, frame.payload)
            }
            when (opcode) {
                WebSocketCodec.OP_TEXT, WebSocketCodec.OP_BINARY -> {
                    if (fragmentOpcode != -1) {
                        throw WebSocketProtocolException("上一条分片消息还没结束，不能开始新消息")
                    }
                    if (frame.fin) return WebSocketMessage(opcode, frame.payload)
                    fragmentOpcode = opcode
                    fragments.reset()
                    fragments.write(frame.payload)
                }
                WebSocketCodec.OP_CONTINUATION -> {
                    if (fragmentOpcode == -1) {
                        throw WebSocketProtocolException("收到 continuation 帧但没有起始分片")
                    }
                    if (fragments.size().toLong() + frame.payload.size > maxMessageBytes) {
                        throw WebSocketProtocolException("分片消息超过 ${maxMessageBytes}B 上限")
                    }
                    fragments.write(frame.payload)
                    if (frame.fin) {
                        val assembled = fragments.toByteArray()
                        fragments.reset()
                        val op = fragmentOpcode
                        fragmentOpcode = -1
                        return WebSocketMessage(op, assembled)
                    }
                }
                else -> throw WebSocketProtocolException("未知的 opcode $opcode")
            }
        }
    }

    private class RawFrame(val fin: Boolean, val opcode: Int, val payload: ByteArray)

    private fun readFrame(input: InputStream): RawFrame? {
        val first = input.read()
        if (first < 0) return null // 干净 EOF
        val second = readByteOrThrow(input, "帧头")

        val fin = (first and 0x80) != 0
        if ((first and 0x70) != 0) throw WebSocketProtocolException("不支持 RSV 扩展位")
        val opcode = first and 0x0F

        val masked = (second.toInt() and 0x80) != 0
        if (!masked) throw WebSocketProtocolException("客户端 → 服务端的帧必须带掩码")

        var length = (second.toInt() and 0x7F).toLong()
        when (length) {
            126L -> length = readUnsignedShort(input)
            127L -> length = readUnsignedLong(input)
        }
        if (length > maxMessageBytes) {
            throw WebSocketProtocolException("单帧长度 $length 超过 ${maxMessageBytes}B 上限")
        }
        val mask = readExactly(input, 4)
        val payload = readExactly(input, length.toInt())
        for (i in payload.indices) {
            payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
        }
        return RawFrame(fin, opcode, payload)
    }

    private fun validateControlFrame(frame: RawFrame) {
        if (!frame.fin) throw WebSocketProtocolException("控制帧不能分片")
        if (frame.payload.size > 125) throw WebSocketProtocolException("控制帧载荷超过 125B")
    }

    private fun readUnsignedShort(input: InputStream): Long {
        val high = readByteOrThrow(input, "16bit 长度")
        val low = readByteOrThrow(input, "16bit 长度")
        return ((high.toLong() and 0xFF) shl 8) or (low.toLong() and 0xFF)
    }

    private fun readUnsignedLong(input: InputStream): Long {
        var value = 0L
        repeat(8) {
            value = (value shl 8) or (readByteOrThrow(input, "64bit 长度").toLong() and 0xFF)
        }
        // RFC 6455 规定最高位必须为 0（长度不能为负）。
        if (value < 0) throw WebSocketProtocolException("64bit 长度最高位非法")
        return value
    }

    private fun readByteOrThrow(input: InputStream, what: String): Byte {
        val value = input.read()
        if (value < 0) throw EOFException("$what 被截断")
        return value.toByte()
    }

    private fun readExactly(input: InputStream, size: Int): ByteArray {
        val bytes = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val read = input.read(bytes, offset, size - offset)
            if (read < 0) throw EOFException("帧载荷被截断")
            offset += read
        }
        return bytes
    }
}
