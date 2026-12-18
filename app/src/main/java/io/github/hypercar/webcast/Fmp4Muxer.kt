package io.github.hypercar.webcast

import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * 把编码器输出的 Annex-B H.264 帧封装成浏览器 MSE 能播的 fragmented MP4。
 *
 * 为什么不用 MediaMuxer：MediaMuxer 只能落普通 MP4 文件、依赖 Android 框架，
 * 也没法按「关键帧切分片」的节奏实时吐数据；浏览器 MSE 需要的是
 * init segment（ftyp+moov）+ 一串以关键帧开头的 moof+mdat。
 * 这里做成纯 Kotlin/JVM 实现：既能直接在 JVM 上单测，也不会把编码线程
 * 绑到 Android 生命周期上。
 *
 * 帧的生命周期（分片边界 = 关键帧 或 攒片超时）：
 * ```
 * push(SPS/PPS/IDR) -> 缓存参数集，开第一个分片，不输出
 * push(P) ...       -> 追加到当前分片；同一片攒到 maxFragmentHoldMs 后，等下一帧到达时封片
 * push(IDR)         -> 用这个 IDR 的 PTS 给上一片收尾并输出，再开新分片
 * flush()           -> 输出最后剩下的分片（不知道下一帧 PTS，最后一段用上一帧间隔近似）
 * ```
 * 关键点：**封片永远等下一帧到达再决定**，因为只有下一帧的 PTS 才能给上一片最后一帧
 * 算出精确时长——这样分片之间时间轴严格连续（不重叠、不留空隙），最后一段不会靠猜。
 * 2026-12-15 之前只在下一个 IDR 封片（1s 一片、每片 100–900KB），弱网下 TCP 突发大、
 * 音频小帧被大帧头阻塞；现在同一 GOP 内按 [maxFragmentHoldMs] 切小片（约 150–300ms），
 * 分片可以从 P 帧开始（MSE 是连续流，只要从开头连续 append 就能播），
 * 丢片后的恢复逻辑由 WebCastHub / WebCastServer 负责（等下一个 IDR）。
 * maxFragmentHoldMs <= 0 时保持旧行为（只在关键帧封片）。
 *
 * 所有方法都加 @Synchronized：push/flush 跑在编码线程，而 initSegment()
 * 会在新客户端连上时被 WebSocket 线程读取，必须避免读到半套参数集。
 */
class Fmp4Muxer(
    /** 编码器声明的宽高；SPS 解析失败时作为兜底，正常情况下以 SPS 为准。 */
    private val fallbackWidth: Int = 0,
    private val fallbackHeight: Int = 0,
    /**
     * 同一分片最多攒多久（毫秒）。0 = 旧行为：只在关键帧处封片。
     * 详见类注释：到点后等下一帧到达、用它的 PTS 精确收尾再封片。
     */
    maxFragmentHoldMs: Long = 0L,
) {
    private val maxFragmentHoldUs: Long = maxFragmentHoldMs.coerceAtLeast(0L) * 1000L
    private companion object {
        /** 设计文档 §4 固定 90kHz 时基，和 MPEG-TS/RTP 的习惯一致。 */
        const val TIMESCALE = 90_000

        /** PTS 差算不出（单帧分片、PTS 重复/回退）时的兜底，约等于 30fps。 */
        const val DEFAULT_SAMPLE_DURATION = 3_000

        /**
         * 静止尾帧（flush）最后一段的最长时长：250ms。
         *
         * 合成时间轴已保证下一片紧接上一片末尾、不留 buffered 缺口；若把 800ms 空闲写进样本时长，
         * 静止后第一次点击要等这 800ms 尾帧播完才切到新画面（浏览器不会触发追赶 seek）。
         * 取短时长后，HTML5 `<video>` 播到 buffered.end 会自然停在最后一帧，新分片的 tfdt 紧贴当前
         * currentTime，点击响应没有额外滞后。
         */
        const val TAIL_MAX_DURATION_US = 250_000L

        /**
         * 任一样本时长的硬上限：1 秒。
         *
         * 合成时间轴只关心「相对时长」；正常低帧率（2fps）帧间隔 500ms 不会被截断，但进程被
         * 冻结/系统休眠后下一帧的 PTS 可能跳到数小时之后 —— 若把这种异常间隔写进时间轴，
         * 下一片 tfdt 会跳到很远的未来（MSE 巨大 gap → 长时间黑屏/触发 seek）。异常间隔按上限截断。
         */
        const val MAX_SAMPLE_DURATION_US = 1_000_000L

        const val TRACK_ID = 1

        const val NAL_TYPE_IDR = 5
        const val NAL_TYPE_SPS = 7
        const val NAL_TYPE_PPS = 8

        /** 这几个 profile 的 SPS 在宽高之前多了 chroma_format 等字段，必须先跳过。 */
        val HIGH_PROFILES = intArrayOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)

        val VIDEO_HANDLER_NAME = "VideoHandler\u0000".toByteArray(Charsets.US_ASCII)
        val MDAT = "mdat".toByteArray(Charsets.US_ASCII)
    }

    // 参数集原样缓存（含 NAL 头），avcC 里要写的就是这串字节。
    private var spsNal: ByteArray? = null
    private var ppsNal: ByteArray? = null

    // SPS 头部字段单独存一份，供 codecString() 使用；宽高解析失败也不影响它们。
    private var spsProfile = -1
    private var spsCompat = -1
    private var spsLevel = -1
    private var spsWidth = 0
    private var spsHeight = 0

    private var initCache: ByteArray? = null

    private val pending = ArrayList<Sample>()

    /**
     * 合成时间轴：下一片的起点（90kHz）。每片起点 = 上一片结束，片内样本按真实 PTS 差排。
     *
     * 不用编码器绝对 PTS 当 tfdt：否则「静止尾帧定时 flush」后下一帧的真实 PTS 会在
     * MSE 时间轴上留下空隙（buffered 变两段 → 浏览器卡在缺口）；合成时间轴永远连续。
     */
    private var nextBaseTimescale: Long = 0L
    private var nextSequenceNumber = 1

    /**
     * 最近一次 push 时的单调时钟（微秒，与 `pendingIdleUs(nowUs)` 的 nowUs 同源）。
     *
     * 不能拿编码器媒体 PTS 与 `System.nanoTime()` 相减：不同 SoC 的 `presentationTimeUs`
     * 不保证同纪元（可能含休眠时长或从 0 起算），否则静止尾帧 flush 会永久失效或把时长算成
     * 开机时长。因此空闲时间只用「入队时的 nowUs」与「查询时的 nowUs」相减。
     */
    private var lastPushAtUs: Long = 0L

    /**
     * 是否已经见过关键帧并开始输出。
     *
     * 只在「流还没开始」时丢弃非关键帧；静止尾帧 flush / flush() 之后 pending 会清空，
     * 但流已经开始，后续 P 帧必须继续接收（否则要等下一个自然 GOP，低帧率下可达 10–20s）。
     */
    private var streamStarted = false
    @Volatile private var lastFragmentKeyFrame = false

    /** 合成时间轴当前末尾（90kHz）；只给单测断言「异常 PTS 不会把时间轴推飞」。 */
    internal val nextTimelinePositionForTest: Long
        @Synchronized get() = nextBaseTimescale

    /** 已经攒够 SPS/PPS 时返回 ftyp+moov 的 init segment，否则 null。 */
    @Synchronized
    fun initSegment(): ByteArray? {
        val sps = spsNal ?: return null
        val pps = ppsNal ?: return null
        initCache?.let { return it }
        val segment = try {
            buildInitSegment(sps, pps)
        } catch (e: Exception) {
            // 参数集本身可疑时先别给浏览器 init，等下一组 SPS/PPS 覆盖后再生成。
            return null
        }
        initCache = segment
        return segment
    }

    /**
     * 送入一帧 Annex-B 数据。
     *
     * @param nowUs 入队时刻的单调时钟（微秒），只用于「静止尾帧」空闲判定；默认与 [ptsUs] 相同，
     *   方便纯单元测试；`WebCastHub` 传入 `System.nanoTime() / 1000L`。
     * @return 本帧触发封口的上一个分片（moof+mdat）；还在攒当前 GOP 时返回 null。
     */
    @Synchronized
    fun push(frame: ByteArray, ptsUs: Long, nowUs: Long = ptsUs): ByteArray? = try {
        lastPushAtUs = nowUs
        consumeFrame(frame, ptsUs)
    } catch (e: Exception) {
        // 编码器偶发截断/半包帧不应打断整条投屏链路，本帧丢弃即可。
        null
    }

    /**
     * 新客户端接入：丢弃待输出样本并把合成时间轴归零（保留 SPS/PPS/init 缓存）。
     *
     * 新页面的 MSE currentTime 从 0 开始；若继续沿用旧时间轴（运行中的会话可能已到几十~几百秒），
     * 新页面会卡在 buffered 之前数秒（2026-12-16 实测 98s 时间轴导致 4s 冻结/seek）。
     * reset 后 `streamStarted=false`：P 帧一律丢弃，直到下一个 IDR；首个交付分片必为关键帧且 tfdt=0。
     * 编码器在每个关键帧前都带 SPS/PPS，因此只需保留缓存、无需重新发 INIT。
     */
    @Synchronized
    fun resetTimeline() {
        pending.clear()
        nextBaseTimescale = 0L
        // 关键：新纪元只接受关键帧。否则 reset 后先到的 P 帧会进入 pending（streamStarted 若仍为 true），
        // 新 IDR 到达时先封出被服务端丢掉的 P 片并推进 tfdt，首个交付的 0x05 分片就不是从 0 起算。
        streamStarted = false
        lastFragmentKeyFrame = false
    }

    /** 把当前攒着的样本封成一个分片输出；没有待输出样本时返回 null。 */
    @Synchronized
    fun flush(): ByteArray? = try {
        val segment = if (pending.isEmpty()) null else buildFragment()
        pending.clear()
        segment
    } catch (e: Exception) {
        pending.clear()
        null
    }

    /**
     * 距最后一帧入队已空闲多久（微秒）；没有待输出样本时返回 -1。
     *
     * 只用与 [push] 的 `nowUs` 同源时钟相减（见 [lastPushAtUs]），不碰媒体 PTS。
     */
    @Synchronized
    fun pendingIdleUs(nowUs: Long): Long = if (pending.isEmpty()) -1L else (nowUs - lastPushAtUs).coerceAtLeast(0L)

    /**
     * 静止尾帧 flush：超过 idle 没有新帧时把 pending 吐出（编码器真正停帧时画面不会停在倒数第二帧）。
     *
     * 最后一段时长取 `min(上一帧间隔, 250ms)`（单帧分片退回默认 33ms），不把空闲时长写进时间轴；
     * 下一片从本片结束处继续（合成时间轴），无 MSE 缺口，静止后首次点击能立刻出画面。
     */
    @Synchronized
    fun flushIdle(): ByteArray? = try {
        val segment = if (pending.isEmpty()) null else buildFragment()
        pending.clear()
        segment
    } catch (e: Exception) {
        pending.clear()
        null
    }

    /**
     * 最近一次输出的媒体分片是否以关键帧开头。
     *
     * 2026-12-15 起同一 GOP 内会按 hold 切小片，因此分片**不一定**从关键帧开始；
     * WebCastHub 会据此决定给分片的类型字节（0x02 普通 / 0x05 关键帧）以及
     * 服务端的「丢片后等关键帧」恢复逻辑。
     */
    val lastFragmentStartsWithKeyFrame: Boolean
        get() = lastFragmentKeyFrame

    /** 给 MSE 的 mime 用的 codec 串，例如 `avc1.42E01F`；参数集还没到时返回 null。 */
    @Synchronized
    fun codecString(): String? {
        if (spsNal == null || spsProfile < 0) return null
        // MSE 要求 profile/compatibility/level 各两位十六进制且大写。
        return String.format(Locale.US, "avc1.%02X%02X%02X", spsProfile, spsCompat, spsLevel)
    }

    private fun consumeFrame(frame: ByteArray, ptsUs: Long): ByteArray? {
        val nals = splitAnnexB(frame)
        if (nals.isEmpty()) return null

        var keyframe = false
        var hasVcl = false
        val sample = ByteArrayOutputStream(frame.size + nals.size * 4)
        for (nal in nals) {
            if (nal.isEmpty()) continue
            when (nal[0].toInt() and 0x1F) {
                NAL_TYPE_SPS -> {
                    // 分辨率/档次变了必须让旧的 init 失效：MSE 一旦用旧 avcC 初始化，
                    // 后续分片会被按错误的 SPS 解码（花屏或整段黑屏），而 Hub 只在
                    // init 变化时才重发，所以缓存不失效等于永远发不出去。
                    val previous = spsNal
                    parseSps(nal)
                    if (previous == null || !previous.contentEquals(spsNal)) initCache = null
                }
                NAL_TYPE_PPS -> {
                    val changed = ppsNal == null || !ppsNal.contentEquals(nal)
                    ppsNal = nal.copyOf()
                    if (changed) initCache = null
                }
                NAL_TYPE_IDR -> {
                    keyframe = true
                    hasVcl = true
                    appendNalWithLength(sample, nal)
                }
                1, 2, 3, 4 -> {
                    hasVcl = true
                    appendNalWithLength(sample, nal)
                }
                // SEI/AUD 跟着样本走：浏览器播放时无害，丢掉反而可能丢色彩信息。
                6, 9 -> appendNalWithLength(sample, nal)
            }
        }
        if (!hasVcl) return null
        val data = sample.toByteArray()

        // 封片判定用当前帧的 PTS：它同时是「上一片最后一帧的精确时长」和「下一片的起点」。
        val holdReached = maxFragmentHoldUs > 0L && pending.isNotEmpty() &&
            ptsUs - pending.first().ptsUs >= maxFragmentHoldUs
        if (pending.isNotEmpty() && (keyframe || holdReached)) {
            val finished = buildFragment(nextPtsUs = ptsUs)
            pending.clear()
            addSample(data, ptsUs, keyframe)
            return finished
        }
        if (pending.isEmpty() && !keyframe && !streamStarted) {
            // 还没见过关键帧：P 帧缺少参考帧，无法独立解码，丢弃（与旧行为一致）。
            // 分片中途（pending 非空）或已经 flush 过（流已开始）的 P 帧照常追加：
            // MSE 是连续流，分片可以从 P 帧开始。
            return null
        }
        if (keyframe) streamStarted = true
        addSample(data, ptsUs, keyframe)
        return null
    }

    private fun addSample(data: ByteArray, ptsUs: Long, keyframe: Boolean) {
        pending.add(Sample(data, ptsUs, keyframe))
    }

    /** mp4 的样本是 4 字节大端长度前缀 + NAL 本体（由 avcC 的 lengthSizeMinusOne=3 约定）。 */
    private fun appendNalWithLength(out: ByteArrayOutputStream, nal: ByteArray) {
        writeU32(out, nal.size)
        out.write(nal, 0, nal.size)
    }

    /**
     * 把 [pending] 封成一个 fMP4 分片。
     *
     * [nextPtsUs]：已经到达的「下一帧」PTS（封片由下一帧触发时传入），用来给本片最后一段算精确时长，
     * 异常大间隔按 [MAX_SAMPLE_DURATION_US] 截断；没有下一帧（flushIdle()/flush()/停止）时最后一段取
     * `min(上一帧间隔, 250ms)`（见 [TAIL_MAX_DURATION_US]）。片内相邻样本的 PTS 差同样按 1s 上限截断。
     */
    private fun buildFragment(nextPtsUs: Long = -1L): ByteArray? {
        // 没有参数集时 init 都发不出去，此时的分片浏览器也播不了，直接丢弃。
        if (spsNal == null || ppsNal == null) return null
        if (pending.isEmpty()) return null

        lastFragmentKeyFrame = pending.first().keyframe
        val count = pending.size
        val durations = IntArray(count) { index ->
            if (index < count - 1) {
                val deltaUs = (pending[index + 1].ptsUs - pending[index].ptsUs)
                    .coerceIn(0L, MAX_SAMPLE_DURATION_US)
                sampleDuration(usToTimescale(deltaUs))
            } else {
                val prevDelta = if (count >= 2) pending[count - 1].ptsUs - pending[count - 2].ptsUs else 0L
                val lastDeltaUs = when {
                    nextPtsUs > pending[index].ptsUs ->
                        minOf(nextPtsUs - pending[index].ptsUs, MAX_SAMPLE_DURATION_US)
                    prevDelta > 0L -> minOf(prevDelta, TAIL_MAX_DURATION_US)
                    else -> 0L
                }
                if (lastDeltaUs > 0L) sampleDuration(usToTimescale(lastDeltaUs)) else DEFAULT_SAMPLE_DURATION
            }
        }
        // 合成时间轴：本片起点 = 上一片结束；时长已做上限保护，nextBaseTimescale 不会因异常 PTS 跳秒。
        val baseTime = nextBaseTimescale
        nextBaseTimescale = baseTime + durations.sumOf { it.toLong() }
        val sizes = IntArray(count) { pending[it].data.size }
        var payloadSize = 0
        for (size in sizes) payloadSize += size

        val moof = buildMoof(baseTime, durations, sizes, firstKey = pending.first().keyframe)
        val out = ByteArrayOutputStream(moof.size + 8 + payloadSize)
        out.write(moof, 0, moof.size)
        // mdat 头：普通 box，不需要 fullbox。
        writeU32(out, 8 + payloadSize)
        out.write(MDAT, 0, MDAT.size)
        for (sample in pending) out.write(sample.data, 0, sample.data.size)
        nextSequenceNumber++
        return out.toByteArray()
    }

    /** 微秒差 → 90kHz（与旧实现一致的四舍五入；非正数返回 0）。 */
    private fun usToTimescale(deltaUs: Long): Long = if (deltaUs <= 0L) 0L else (deltaUs * 9 + 50) / 100

    private fun sampleDuration(deltaTimescale: Long): Int =
        if (deltaTimescale > 0) deltaTimescale.coerceAtMost(Int.MAX_VALUE.toLong()).toInt() else DEFAULT_SAMPLE_DURATION

    // ---- SPS 解析 ----------------------------------------------------------

    private fun parseSps(nal: ByteArray) {
        // NAL 头之后固定三个字节；即使后面 RBSP 解析失败，codec 串也能先拼出来。
        if (nal.size < 4) return
        val profile = nal[1].toInt() and 0xFF
        val compat = nal[2].toInt() and 0xFF
        val level = nal[3].toInt() and 0xFF
        val raw = nal.copyOf()

        var width = 0
        var height = 0
        try {
            val rbsp = unescapeRbsp(nal, 1)
            if (rbsp.size > 3) {
                val reader = BitReader(rbsp, 3)
                // H.264 SPS 在 profile/compat/level 三个字节之后的第一个字段是
                // seq_parameter_set_id。漏读它会让后面所有字段错位：本机编码器（High profile）
                // 的 SPS 恰好错位后重新对齐，只留下 chroma_format_idc 被读成 0，
                // 于是 crop 单位算错（1080 被算成 1084）；换个 SPS 位型就会整段错乱。
                reader.ue() // seq_parameter_set_id
                var chromaFormatIdc = 1
                if (profile in HIGH_PROFILES) {
                    chromaFormatIdc = reader.ue().toInt()
                    if (chromaFormatIdc == 3) reader.u1() // separate_colour_plane_flag
                    reader.ue() // bit_depth_luma_minus8
                    reader.ue() // bit_depth_chroma_minus8
                    reader.u1() // qpprime_y_zero_transform_bypass_flag
                    if (reader.u1() == 1) {
                        // scaling matrix 的表项数量由 chroma_format_idc 决定，不跳过会错位。
                        val matrixCount = if (chromaFormatIdc == 3) 12 else 8
                        for (index in 0 until matrixCount) {
                            if (reader.u1() == 1) skipScalingList(reader, if (index < 6) 16 else 64)
                        }
                    }
                }
                reader.ue() // log2_max_frame_num_minus4
                when (reader.ue().toInt()) {
                    0 -> reader.ue() // log2_max_pic_order_cnt_lsb_minus4
                    1 -> {
                        reader.u1() // delta_pic_order_always_zero_flag
                        reader.se() // offset_for_non_ref_pic
                        reader.se() // offset_for_top_to_bottom_field
                        val cycle = reader.ue().toInt()
                        for (i in 0 until cycle) reader.se()
                    }
                }
                reader.ue() // max_num_ref_frames
                reader.u1() // gaps_in_frame_num_value_allowed_flag
                val widthInMbs = reader.ue().toInt() + 1
                val heightInMapUnits = reader.ue().toInt() + 1
                val frameMbsOnly = reader.u1() == 1
                if (!frameMbsOnly) reader.u1() // mb_adaptive_frame_field_flag
                reader.u1() // direct_8x8_inference_flag
                var cropLeft = 0
                var cropRight = 0
                var cropTop = 0
                var cropBottom = 0
                if (reader.u1() == 1) {
                    cropLeft = reader.ue().toInt()
                    cropRight = reader.ue().toInt()
                    cropTop = reader.ue().toInt()
                    cropBottom = reader.ue().toInt()
                }
                val subWidthC = if (chromaFormatIdc == 1 || chromaFormatIdc == 2) 2 else 1
                val subHeightC = if (chromaFormatIdc == 1) 2 else 1
                val cropUnitX = subWidthC
                val cropUnitY = subHeightC * (if (frameMbsOnly) 1 else 2)
                width = widthInMbs * 16 - (cropLeft + cropRight) * cropUnitX
                height = (if (frameMbsOnly) 1 else 2) * heightInMapUnits * 16 - (cropTop + cropBottom) * cropUnitY
            }
        } catch (e: Exception) {
            // 宽高取不到就回退到构造参数；参数集原字节仍然可写进 avcC。
            width = 0
            height = 0
        }

        spsProfile = profile
        spsCompat = compat
        spsLevel = level
        spsWidth = if (width > 0) width else 0
        spsHeight = if (height > 0) height else 0
        spsNal = raw
    }

    private fun skipScalingList(reader: BitReader, size: Int) {
        var lastScale = 8
        var nextScale = 8
        for (i in 0 until size) {
            if (nextScale != 0) {
                val delta = reader.se().toInt()
                nextScale = (lastScale + delta + 256) % 256
            }
            if (nextScale != 0) lastScale = nextScale
        }
    }

    /** 去掉 EBSP 里的 00 00 03 emulation prevention 字节，还原成 RBSP。 */
    private fun unescapeRbsp(nal: ByteArray, from: Int): ByteArray {
        val out = ByteArray(nal.size - from)
        var length = 0
        var zeros = 0
        for (i in from until nal.size) {
            val value = nal[i].toInt() and 0xFF
            if (zeros >= 2 && value == 0x03) {
                zeros = 0
                continue
            }
            out[length++] = nal[i]
            zeros = if (value == 0) zeros + 1 else 0
        }
        return if (length == out.size) out else out.copyOf(length)
    }

    private fun splitAnnexB(data: ByteArray): List<ByteArray> {
        val nals = ArrayList<ByteArray>(2)
        var sawStartCode = false
        var payloadStart = -1
        var i = 0
        while (i < data.size) {
            val codeLength = startCodeLength(data, i)
            if (codeLength > 0) {
                sawStartCode = true
                if (payloadStart >= 0 && i > payloadStart) {
                    nals.add(data.copyOfRange(payloadStart, i))
                }
                payloadStart = i + codeLength
                i += codeLength
            } else {
                i++
            }
        }
        if (payloadStart in 0 until data.size) nals.add(data.copyOfRange(payloadStart, data.size))
        // 完全没有起始码时宽容地当成一个裸 NAL，交给后面的类型判断决定要不要。
        return if (!sawStartCode && data.isNotEmpty()) listOf(data.copyOf()) else nals
    }

    /** 先匹配 4 字节起始码，避免把它的前导 0 算进上一个 NAL。 */
    private fun startCodeLength(data: ByteArray, index: Int): Int {
        if (index + 4 <= data.size &&
            data[index].toInt() == 0 && data[index + 1].toInt() == 0 &&
            data[index + 2].toInt() == 0 && data[index + 3].toInt() == 1
        ) {
            return 4
        }
        if (index + 3 <= data.size &&
            data[index].toInt() == 0 && data[index + 1].toInt() == 0 &&
            data[index + 2].toInt() == 1
        ) {
            return 3
        }
        return 0
    }

    // ---- moov 组装 ---------------------------------------------------------

    private fun buildInitSegment(sps: ByteArray, pps: ByteArray): ByteArray {
        val width = resolveWidth()
        val height = resolveHeight()
        return concat(buildFtyp(), buildMoov(sps, pps, width, height))
    }

    private fun resolveWidth(): Int = spsWidth.takeIf { it > 0 } ?: fallbackWidth.takeIf { it > 0 } ?: 1280
    private fun resolveHeight(): Int = spsHeight.takeIf { it > 0 } ?: fallbackHeight.takeIf { it > 0 } ?: 720

    private fun buildFtyp(): ByteArray {
        val body = Buf()
        body.fourcc("isom") // major_brand
        body.u32(0x0000_0200) // minor_version
        body.fourcc("isom")
        body.fourcc("iso5")
        body.fourcc("mp41")
        return box("ftyp", body.bytes())
    }

    private fun buildMoov(sps: ByteArray, pps: ByteArray, width: Int, height: Int): ByteArray {
        val mdia = box(
            "mdia",
            concat(buildMdhd(), buildHdlr(), buildMinf(sps, pps, width, height)),
        )
        val trak = box("trak", concat(buildTkhd(width, height), mdia))
        // 没有 mvex/trex 时部分 MP4 解析器不认「这是分片 MP4」，
        // Chrome 的 MSE 可能直接拒绝 moov；补一个空 trex 最稳。
        val mvex = box("mvex", buildTrex())
        return box("moov", concat(buildMvhd(), trak, mvex))
    }

    private fun buildMvhd(): ByteArray {
        val body = Buf()
        body.u32(0) // creation_time
        body.u32(0) // modification_time
        body.u32(TIMESCALE)
        body.u32(0) // duration：分片模式下由 tfdt/trun 决定，mvhd 里留 0
        body.u32(0x0001_0000) // rate 1.0
        body.u16(0x0100) // volume 1.0
        body.u16(0)
        body.u32(0)
        body.u32(0) // reserved[2]
        body.writeMatrix()
        body.zeros(24) // pre_defined[6]
        body.u32(2) // next_track_ID
        return fullBox("mvhd", 0, 0, body.bytes())
    }

    private fun buildTkhd(width: Int, height: Int): ByteArray {
        val body = Buf()
        body.u32(0) // creation_time
        body.u32(0) // modification_time
        body.u32(TRACK_ID)
        body.u32(0) // reserved
        body.u32(0) // duration
        body.u32(0)
        body.u32(0) // reserved[2]
        body.u16(0) // layer
        body.u16(0) // alternate_group
        body.u16(0) // volume（视频轨固定 0）
        body.u16(0) // reserved
        body.writeMatrix()
        body.u32(width shl 16) // 16.16 定点
        body.u32(height shl 16)
        // flags: enabled | in_movie | in_preview
        return fullBox("tkhd", 0, 0x7, body.bytes())
    }

    private fun buildMdhd(): ByteArray {
        val body = Buf()
        body.u32(0) // creation_time
        body.u32(0) // modification_time
        body.u32(TIMESCALE)
        body.u32(0) // duration
        body.u16(0x55C4) // language = 'und'（三个 5bit 字母）
        body.u16(0) // pre_defined
        return fullBox("mdhd", 0, 0, body.bytes())
    }

    private fun buildHdlr(): ByteArray {
        val body = Buf()
        body.u32(0) // pre_defined
        body.fourcc("vide")
        body.u32(0)
        body.u32(0)
        body.u32(0) // reserved[3]
        body.raw(VIDEO_HANDLER_NAME)
        return fullBox("hdlr", 0, 0, body.bytes())
    }

    private fun buildMinf(sps: ByteArray, pps: ByteArray, width: Int, height: Int): ByteArray {
        val vmhd = fullBox("vmhd", 0, 1, Buf().apply { zeros(8) }.bytes())
        val url = fullBox("url ", 0, 1, ByteArray(0)) // flags=1: 数据就在本文件里
        val dref = fullBox("dref", 0, 0, Buf().apply {
            u32(1)
            raw(url)
        }.bytes())
        val dinf = box("dinf", dref)

        // 空表：样本大小/时长/偏移全部由每个分片的 trun 描述，init 里不需要内容。
        val stts = fullBox("stts", 0, 0, Buf().apply { u32(0) }.bytes())
        val stsc = fullBox("stsc", 0, 0, Buf().apply { u32(0) }.bytes())
        val stsz = fullBox("stsz", 0, 0, Buf().apply {
            u32(0) // sample_size
            u32(0) // sample_count
        }.bytes())
        val stco = fullBox("stco", 0, 0, Buf().apply { u32(0) }.bytes())
        val stbl = box("stbl", concat(buildStsd(sps, pps, width, height), stts, stsc, stsz, stco))

        return box("minf", concat(vmhd, dinf, stbl))
    }

    private fun buildStsd(sps: ByteArray, pps: ByteArray, width: Int, height: Int): ByteArray {
        val entry = Buf()
        entry.zeros(6) // reserved
        entry.u16(1) // data_reference_index
        entry.u16(0) // pre_defined
        entry.u16(0) // reserved
        entry.zeros(12) // pre_defined[3]
        entry.u16(width)
        entry.u16(height)
        entry.u32(0x0048_0000) // horizresolution 72dpi
        entry.u32(0x0048_0000) // vertresolution 72dpi
        entry.u32(0) // reserved
        entry.u16(1) // frame_count
        entry.zeros(32) // compressorname
        entry.u16(0x0018) // depth
        entry.u16(0xFFFF) // pre_defined = -1
        entry.raw(buildAvcC(sps, pps))

        val body = Buf()
        body.u32(1) // entry_count
        body.raw(box("avc1", entry.bytes()))
        return fullBox("stsd", 0, 0, body.bytes())
    }

    private fun buildAvcC(sps: ByteArray, pps: ByteArray): ByteArray {
        val body = Buf()
        body.u8(1) // configurationVersion
        body.u8(sps[1].toInt() and 0xFF) // AVCProfileIndication
        body.u8(sps[2].toInt() and 0xFF) // profile_compatibility
        body.u8(sps[3].toInt() and 0xFF) // AVCLevelIndication
        body.u8(0xFF) // lengthSizeMinusOne = 3 -> 样本里用 4 字节长度前缀
        body.u8(0xE1) // numOfSequenceParameterSets = 1
        body.u16(sps.size)
        body.raw(sps)
        body.u8(1) // numOfPictureParameterSets
        body.u16(pps.size)
        body.raw(pps)
        return box("avcC", body.bytes())
    }

    private fun buildTrex(): ByteArray {
        val body = Buf()
        body.u32(TRACK_ID)
        body.u32(1) // default_sample_description_index
        body.u32(0) // default_sample_duration
        body.u32(0) // default_sample_size
        body.u32(0) // default_sample_flags
        return fullBox("trex", 0, 0, body.bytes())
    }

    // ---- moof 组装 ---------------------------------------------------------

    private fun buildMoof(baseTime: Long, durations: IntArray, sizes: IntArray, firstKey: Boolean): ByteArray {
        // data_offset 依赖 moof 自身大小（其中又包含 trun），先按 0 拼一次量尺寸再重拼。
        val probe = assembleMoofWithoutDataOffset(baseTime, durations, sizes, firstKey)
        val dataOffset = probe.size + 8 // mdat 的 8 字节 box 头
        return assembleMoof(baseTime, durations, sizes, dataOffset, firstKey)
    }

    private fun assembleMoofWithoutDataOffset(
        baseTime: Long,
        durations: IntArray,
        sizes: IntArray,
        firstKey: Boolean,
    ): ByteArray = assembleMoof(baseTime, durations, sizes, 0, firstKey)

    private fun assembleMoof(
        baseTime: Long,
        durations: IntArray,
        sizes: IntArray,
        dataOffset: Int,
        firstKey: Boolean,
    ): ByteArray {
        val body = Buf()
        body.raw(buildMfhd())
        body.raw(buildTraf(baseTime, durations, sizes, dataOffset, firstKey))
        return box("moof", body.bytes())
    }

    private fun buildMfhd(): ByteArray =
        fullBox("mfhd", 0, 0, Buf().apply { u32(nextSequenceNumber) }.bytes())

    private fun buildTraf(
        baseTime: Long,
        durations: IntArray,
        sizes: IntArray,
        dataOffset: Int,
        firstKey: Boolean,
    ): ByteArray {
        val body = Buf()
        body.raw(buildTfhd())
        body.raw(buildTfdt(baseTime))
        body.raw(buildTrun(durations, sizes, dataOffset, firstKey))
        return box("traf", body.bytes())
    }

    private fun buildTfhd(): ByteArray {
        val body = Buf()
        body.u32(TRACK_ID)
        body.u32(DEFAULT_SAMPLE_DURATION) // default_sample_duration（trun 里仍会逐样本给出）
        // flags: default-base-is-moof(0x020000) | default_sample_duration(0x000008)
        return fullBox("tfhd", 0, 0x020000 or 0x000008, body.bytes())
    }

    private fun buildTfdt(baseTime: Long): ByteArray =
        // version 1 用 64 位 baseMediaDecodeTime，长时间投屏不会在 ~6.6 小时处回绕。
        fullBox("tfdt", 1, 0, Buf().apply { u64(baseTime) }.bytes())

    private fun buildTrun(durations: IntArray, sizes: IntArray, dataOffset: Int, firstKey: Boolean): ByteArray {
        val body = Buf()
        body.u32(durations.size) // sample_count
        body.u32(dataOffset)
        for (i in durations.indices) {
            body.u32(durations[i])
            body.u32(sizes[i])
            // sample_flags：分片首样本是不是同步样本由分片实际起点决定（关键帧分片 = 同步；
            // 攒片超时切出的 P 帧起始分片 = 非同步），其余样本都是依赖前帧的非同步样本。
            body.u32(if (i == 0 && firstKey) 0x0200_0000 else 0x0101_0000)
        }
        // flags: data-offset | sample-duration | sample-size | sample-flags
        return fullBox("trun", 0, 0x000001 or 0x000100 or 0x000200 or 0x000400, body.bytes())
    }

    // ---- 通用 box 工具 -----------------------------------------------------

    private fun box(type: String, body: ByteArray): ByteArray {
        val buf = Buf(8 + body.size)
        buf.u32(8 + body.size)
        buf.fourcc(type)
        buf.raw(body)
        return buf.bytes()
    }

    private fun fullBox(type: String, version: Int, flags: Int, body: ByteArray): ByteArray {
        val buf = Buf(12 + body.size)
        buf.u32(12 + body.size)
        buf.fourcc(type)
        buf.u32((version shl 24) or (flags and 0x00FF_FFFF))
        buf.raw(body)
        return buf.bytes()
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        var total = 0
        for (part in parts) total += part.size
        val out = ByteArrayOutputStream(total)
        for (part in parts) out.write(part, 0, part.size)
        return out.toByteArray()
    }

    private fun writeU32(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    /** 9 个 16.16/2.30 定点数组成的变换矩阵，单位矩阵 + 正常缩放。 */
    private fun Buf.writeMatrix() {
        u32(0x0001_0000); u32(0); u32(0)
        u32(0); u32(0x0001_0000); u32(0)
        u32(0); u32(0); u32(0x4000_0000)
    }

    /** 大端写 box 的极简缓冲，避免每个 box 手算下标。 */
    private class Buf(initialSize: Int = 256) {
        private val out = ByteArrayOutputStream(initialSize)

        fun u8(value: Int) {
            out.write(value and 0xFF)
        }

        fun u16(value: Int) {
            u8(value ushr 8)
            u8(value)
        }

        fun u32(value: Int) {
            u8(value ushr 24)
            u8(value ushr 16)
            u8(value ushr 8)
            u8(value)
        }

        fun u64(value: Long) {
            u32((value ushr 32).toInt())
            u32(value.toInt())
        }

        fun fourcc(value: String) {
            val bytes = value.toByteArray(Charsets.US_ASCII)
            require(bytes.size == 4) { "fourcc 必须是 4 字节: $value" }
            raw(bytes)
        }

        fun raw(bytes: ByteArray) {
            out.write(bytes, 0, bytes.size)
        }

        fun zeros(count: Int) {
            repeat(count) { u8(0) }
        }

        fun size(): Int = out.size()

        fun bytes(): ByteArray = out.toByteArray()
    }

    /** 按位读取 RBSP；遇到越界直接抛异常，由 parseSps 的 try/catch 兜住。 */
    private class BitReader(private val data: ByteArray, private var byteIndex: Int) {
        private var bitIndex = 0

        fun u1(): Int {
            if (byteIndex >= data.size) throw IndexOutOfBoundsException("SPS 数据不足")
            val bit = (data[byteIndex].toInt() ushr (7 - bitIndex)) and 1
            bitIndex++
            if (bitIndex == 8) {
                bitIndex = 0
                byteIndex++
            }
            return bit
        }

        fun u(count: Int): Long {
            var value = 0L
            repeat(count) { value = (value shl 1) or u1().toLong() }
            return value
        }

        /** Exp-Golomb 无符号数 ue(v)。 */
        fun ue(): Long {
            var leadingZeros = 0
            while (u1() == 0) {
                leadingZeros++
                if (leadingZeros > 31) throw IllegalArgumentException("ue(v) 过长")
            }
            if (leadingZeros == 0) return 0
            return (1L shl leadingZeros) - 1 + u(leadingZeros)
        }

        /** Exp-Golomb 有符号数 se(v)。 */
        fun se(): Long {
            val value = ue()
            return if (value and 1L == 1L) (value + 1) / 2 else -(value / 2)
        }
    }

    private class Sample(val data: ByteArray, val ptsUs: Long, val keyframe: Boolean)
}
