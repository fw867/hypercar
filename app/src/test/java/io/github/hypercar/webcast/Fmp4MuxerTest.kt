package io.github.hypercar.webcast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * Fmp4Muxer 的单测。
 *
 * 测试数据全部在这里按 H.264 语法手工构造（SPS 用位串拼、再去掉 emulation
 * prevention 字节），不依赖任何真实视频文件。
 */
class Fmp4MuxerTest {

    @Test fun initSegmentCarriesFtypMoovAndAvcC() {
        val muxer = Fmp4Muxer(1280, 720)

        // 还没见到 SPS/PPS 时不能给 init。
        assertNull(muxer.initSegment())

        // 第一帧同时带参数集和 IDR：缓存参数集并开第一个分片，但没有上一个分片可输出。
        assertNull(muxer.push(annexB(buildSps(), buildPps(), idrNal()), 0L))

        val init = muxer.initSegment()
        assertNotNull(init)
        init!!
        // ftyp 必须是第一个 box，MSE 靠它识别文件类型。
        assertEquals("ftyp", String(init, 4, 4, Charsets.US_ASCII))
        assertTrue(init.containsAscii("moov"))
        assertTrue(init.containsAscii("avc1"))
        assertTrue(init.containsAscii("avcC"))
        assertTrue(init.containsAscii("mdhd"))
    }

    @Test fun mediaFragmentIsEmittedOnlyWhenTheNextKeyframeArrives() {
        val muxer = Fmp4Muxer(1280, 720)
        assertNull(muxer.push(annexB(buildSps(), buildPps(), idrNal()), 0L))
        assertNotNull(muxer.initSegment())

        // 同一 GOP 内的 P 帧只积累，不输出分片。
        assertNull(muxer.push(annexB(pNal(1)), 33_333L))
        assertNull(muxer.push(annexB(pNal(2)), 66_666L))

        // 第二个 IDR 出现时，上一个 GOP 才被封成 moof+mdat 输出。
        val fragment = muxer.push(annexB(idrNal()), 99_999L)
        assertNotNull(fragment)
        fragment!!
        assertEquals("moof", String(fragment, 4, 4, Charsets.US_ASCII))
        assertTrue(fragment.containsAscii("mdat"))
        assertTrue(fragment.containsAscii("moof"))
        assertTrue(fragment.containsAscii("traf"))
        assertTrue(fragment.containsAscii("tfhd"))
        assertTrue(fragment.containsAscii("tfdt"))
        assertTrue(fragment.containsAscii("trun"))
        // 媒体分片里不应重复 init 的 box。
        assertFalse(fragment.containsAscii("ftyp"))
        assertFalse(fragment.containsAscii("avcC"))

        // 最后剩下的分片由 flush 输出，且重复调用是幂等的。
        val tail = muxer.flush()
        assertNotNull(tail)
        assertTrue(tail!!.containsAscii("moof"))
        assertTrue(tail.containsAscii("mdat"))
        assertNull(muxer.flush())
    }

    @Test fun codecStringUsesSpsProfileCompatibilityAndLevel() {
        val muxer = Fmp4Muxer(1280, 720)
        assertNull(muxer.codecString())

        muxer.push(annexB(buildSps(profile = 0x42, constraints = 0xE0, level = 0x1F), buildPps(), idrNal()), 0L)
        assertEquals("avc1.42E01F", muxer.codecString())
    }

    @Test fun irregularTimestampsDoNotCrashAndStillProduceFragment() {
        val muxer = Fmp4Muxer(1280, 720)
        assertNull(muxer.push(annexB(buildSps(), buildPps(), idrNal()), 1_234_567L))

        // 分数/重复/回退的 PTS 都塞进同一个分片：时长计算必须有兜底而不能崩。
        assertNull(muxer.push(annexB(pNal(1)), 1_267_901L))
        assertNull(muxer.push(annexB(pNal(2)), 1_300_000L))
        assertNull(muxer.push(annexB(pNal(3)), 1_300_000L)) // 与上一帧重复
        assertNull(muxer.push(annexB(pNal(4)), 1_100_000L)) // 时间回退

        val fragment = muxer.push(annexB(idrNal()), 1_433_333L)
        assertNotNull(fragment)
        assertTrue(fragment!!.containsAscii("moof"))
        assertTrue(fragment.containsAscii("mdat"))
    }

    /**
     * 分辨率在会话中途变化（编码器重建/降档）时，init 必须跟着变。
     *
     * 真实事故：`initCache` 曾经永不清空，于是换了 SPS 之后 Hub 仍拿到旧 init、判定「没变化」
     * 不重发，浏览器按旧 avcC 解码新流 → 花屏/黑屏，只有重连才能恢复。
     */
    @Test fun initSegmentIsRebuiltWhenTheParameterSetsChange() {
        val muxer = Fmp4Muxer()
        muxer.push(annexB(buildSps(widthInMbs = 80), buildPps(), idrNal()), 0L)
        val first = muxer.initSegment()
        assertNotNull(first)

        // 同一个 init 应被缓存（引用相同，Hub 靠引用比较判断是否要重发）
        assertSame(first, muxer.initSegment())

        // 换成 640x360 的 SPS，init 必须重新生成且内容不同
        muxer.push(annexB(buildSps(widthInMbs = 40, heightInMapUnits = 23), buildPps(), idrNal()), 40_000L)
        val second = muxer.initSegment()
        assertNotNull(second)
        assertFalse("换了 SPS 之后 init 不能还是旧的", first!!.contentEquals(second!!))
        assertSame("新 init 也应被缓存", second, muxer.initSegment())
    }

    /**
     * `flush()` 必须能把还没等到下一个关键帧的样本封成一片。
     *
     * Hub 靠这条路径把延迟压在 250ms 以内；没有它，GOP 多长延迟就多长。
     */
    @Test fun flushEmitsThePendingGopWithoutWaitingForTheNextKeyframe() {
        val muxer = Fmp4Muxer()
        muxer.push(annexB(buildSps(), buildPps(), idrNal()), 0L)
        assertNull("刚送 keyframe，还没有待输出分片", muxer.push(annexB(pNal(1)), 33_000L))
        assertNull(muxer.push(annexB(pNal(2)), 66_000L))
        val flushed = muxer.flush()
        assertNotNull("flush 应输出当前 GOP", flushed)
        assertTrue("分片里应有 mdat", flushed!!.containsAscii("mdat"))
        assertNull("重复 flush 不应再输出", muxer.flush())
    }

    /**
     * 2026-12-15：同一 GOP 内按 hold 切小片，时间轴严格连续。
     *
     * 旧行为只在 IDR 封片 → 1s 一片（弱网 TCP 突发大、音频被头阻塞）。新行为：攒到 hold 后，
     * 等**下一帧**到达、用它的 PTS 给上一片最后一帧精确定时长再封片；分片可以从 P 帧开始，
     * trun 的 sample_flags 要如实标成非同步样本（否则浏览器会当成随机访问点）。
     */
    @Test fun holdSplitsGopIntoSmallFragmentsWithExactDurations() {
        val muxer = Fmp4Muxer(1280, 720, maxFragmentHoldMs = 100)
        assertNull(muxer.push(annexB(buildSps(), buildPps(), idrNal()), 0L))
        assertNull("未到 hold 不封片", muxer.push(annexB(pNal(1)), 50_000L))

        // 到达 100ms：上一片（IDR@0 + P@50）用当前 PTS 精确收尾 → 2 个 50ms 样本
        val first = muxer.push(annexB(pNal(2)), 100_000L)
        assertNotNull("到达 hold 应封片", first)
        assertTrue("IDR 起头的分片应标记为关键帧分片", muxer.lastFragmentStartsWithKeyFrame)
        val s1 = trunSamples(first!!)
        assertEquals(2, s1.size)
        assertEquals(4500L, s1[0][0]) // 0→50ms @90kHz
        assertEquals(4500L, s1[1][0]) // 50→100ms（下一帧 PTS 给出精确时长）
        assertEquals(0x0200_0000L, s1[0][2]) // 首样本：同步
        assertEquals(0x0101_0000L, s1[1][2]) // 其余：非同步
        assertEquals(0L, tfdtOf(first))

        // 下一片以 P 帧开头：等下一个 IDR 来封片；lastFragmentStartsWithKeyFrame 必须为 false
        val second = muxer.push(annexB(idrNal()), 200_000L)
        assertNotNull(second)
        assertFalse("P 帧起头的分片不能标成关键帧分片", muxer.lastFragmentStartsWithKeyFrame)
        val s2 = trunSamples(second!!)
        assertEquals(1, s2.size)
        assertEquals(9000L, s2[0][0]) // p@100ms → IDR@200ms：100ms
        assertEquals(0x0101_0000L, s2[0][2])
        assertEquals(9000L, tfdtOf(second)) // 时间轴连续：上一片结束于 9000

        // 最后一片（IDR@200）在 flush 时输出；时长退回默认值
        val tail = muxer.flush()
        assertNotNull(tail)
        assertTrue("IDR 起头", muxer.lastFragmentStartsWithKeyFrame)
        val s3 = trunSamples(tail!!)
        assertEquals(1, s3.size)
        assertEquals(0x0200_0000L, s3[0][2])
        assertEquals(18000L, tfdtOf(tail))
    }

    @Test fun idleFlushEmitsStaticTailFrameAndKeepsTimelineContinuous() {
        val muxer = Fmp4Muxer(1280, 720, maxFragmentHoldMs = 150)
        // 媒体 PTS（1s）与入队时钟（7s）刻意不同源：空闲判定只能用 nowUs - lastPushAtUs。
        assertNull(muxer.push(annexB(buildSps(), buildPps(), idrNal()), 1_000_000L, nowUs = 7_000_000L))
        assertEquals("刚收到帧：空闲 0ms", 0L, muxer.pendingIdleUs(7_000_000L))
        assertEquals("等待 500ms", 500_000L, muxer.pendingIdleUs(7_500_000L))
        // 若误用媒体 PTS 相减会得到「7s 空闲」；同源时钟下它仍是 0。
        assertEquals(0L, muxer.pendingIdleUs(6_999_999L))

        // 编码器停帧：idle flush 吐出尾帧；最后一段时长取默认 33ms（单帧，prevDelta=0），
        // 不把空闲时长写进合成时间轴 → 静止后第一次点击不会被 800ms 尾帧拖住。
        val tail = muxer.flushIdle()
        assertNotNull("静止尾帧必须被 flush", tail)
        val t = trunSamples(tail!!)
        assertEquals(1, t.size)
        assertEquals(3_000L, t[0][0]) // DEFAULT_SAMPLE_DURATION
        assertEquals(0L, tfdtOf(tail))
        assertEquals(-1L, muxer.pendingIdleUs(8_000_000L))

        // 之后的 P 帧从上一片结束处（3000 @90kHz）继续（合成时间轴），不产生 MSE 空隙：
        // P@2.0s 单独成片（hold 到 2.3s 时用当前 PTS 收尾），tfdt = 3000
        assertNull(muxer.push(annexB(pNal(1)), 2_000_000L, nowUs = 8_000_000L))
        assertNull(muxer.push(annexB(pNal(2)), 2_100_000L, nowUs = 8_100_000L))
        val next = muxer.push(annexB(pNal(3)), 2_300_000L, nowUs = 8_300_000L)
        assertNotNull(next)
        val s = trunSamples(next!!)
        assertEquals(2, s.size)
        assertEquals(9000L, s[0][0]) // P@2.0 → P@2.1
        assertEquals(18000L, s[1][0]) // P@2.1 → P@2.3（下一帧 PTS）
        assertEquals(3_000L, tfdtOf(next))
        assertFalse("P 帧起头的分片不是关键帧分片", muxer.lastFragmentStartsWithKeyFrame)
    }

    @Test fun idleTailDurationIsCappedAt250msAndIdleUsesPushClock() {
        // hold 放宽到 1s，让两帧停在同一 pending 里，验证「多帧尾片」的时长上限。
        val muxer = Fmp4Muxer(1280, 720, maxFragmentHoldMs = 1000)
        assertNull(muxer.push(annexB(buildSps(), buildPps(), idrNal()), 0L, nowUs = 5_000_000L))
        assertNull(muxer.push(annexB(pNal(1)), 400_000L, nowUs = 5_400_000L))
        // 空闲按入队时钟算：lastPushAtUs=5.4s → 600ms，而不是 6.0s - 0.4s(媒体 PTS)。
        assertEquals(600_000L, muxer.pendingIdleUs(6_000_000L))

        val tail = muxer.flushIdle()
        assertNotNull(tail)
        val t = trunSamples(tail!!)
        assertEquals(2, t.size)
        assertEquals(36_000L, t[0][0]) // IDR@0 → P@400ms
        assertEquals(22_500L, t[1][0]) // 上一帧间隔 400ms 被截到 250ms 上限
        assertEquals(0L, tfdtOf(tail))

        // 下一片从 36000+22500=58500 继续；P@1.5 / P@1.7 在 hold=1s 内攒着，P@2.6 触发封片。
        assertNull(muxer.push(annexB(pNal(2)), 1_500_000L, nowUs = 6_000_000L))
        assertNull(muxer.push(annexB(pNal(3)), 1_700_000L, nowUs = 6_200_000L))
        val next = muxer.push(annexB(pNal(4)), 2_600_000L, nowUs = 7_100_000L)
        assertNotNull(next)
        val s = trunSamples(next!!)
        assertEquals(58_500L, tfdtOf(next))
        assertEquals(2, s.size)
        assertEquals(18_000L, s[0][0]) // 1.5 → 1.7
        assertEquals(81_000L, s[1][0]) // 1.7 → 2.6（下一帧 PTS，正常精确收尾）
    }

    @Test fun abnormalNextFrameGapIsClampedSoTimelineNeverJumpsByHours() {
        val muxer = Fmp4Muxer(1280, 720, maxFragmentHoldMs = 100)
        val hour = 3_600_000_000L
        assertNull(muxer.push(annexB(buildSps(), buildPps(), idrNal()), 0L, nowUs = 1_000_000L))
        assertNull(muxer.push(annexB(pNal(1)), 50_000L, nowUs = 1_050_000L))
        // 进程被冻结 3 小时后下一帧才来（trigger 封片）：尾样本时长必须被截断到 1s 上限。
        val hugePts = 3 * hour
        val clamped = muxer.push(annexB(pNal(2)), hugePts, nowUs = hugePts)
        assertNotNull(clamped)
        val s = trunSamples(clamped!!)
        assertEquals(2, s.size)
        assertEquals(4500L, s[0][0]) // 50ms 正常间隔保留
        assertEquals(90_000L, s[1][0]) // 异常 3h 间隔被截到 1s 上限
        assertEquals(0L, tfdtOf(clamped))
        assertEquals(94_500L, muxer.nextTimelinePositionForTest)

        // 后续时间轴紧贴 94.5ms 继续，不会跳到数小时后：
        assertNull(muxer.push(annexB(pNal(3)), hugePts + 50_000L, nowUs = hugePts + 50_000L))
        val next = muxer.push(annexB(pNal(4)), hugePts + 100_000L, nowUs = hugePts + 100_000L)
        assertNotNull(next)
        assertEquals(94_500L, tfdtOf(next!!))
        val s2 = trunSamples(next)
        assertEquals(4500L, s2[0][0])
        assertEquals(4500L, s2[1][0])
    }

    @Test fun abnormalIntraFragmentPtsGapIsAlsoClamped() {
        // hold 设成 4 小时：让「IDR + 3 小时后的 P 帧」留在同一 pending 里，覆盖片内异常 PTS 差；
        // 第 4 帧（再 2 小时后）触发封片，尾样本同样被截到 1s 上限。
        val hour = 3_600_000_000L
        val muxer = Fmp4Muxer(1280, 720, maxFragmentHoldMs = 4 * 3_600_000L)
        val base = 5 * hour
        assertNull(muxer.push(annexB(buildSps(), buildPps(), idrNal()), base, nowUs = base))
        assertNull(muxer.push(annexB(pNal(1)), base + 3 * hour, nowUs = base + 3 * hour))
        assertNull(muxer.push(annexB(pNal(2)), base + 3 * hour + 50_000L, nowUs = base + 3 * hour + 50_000L))
        val frag = muxer.push(annexB(pNal(3)), base + 5 * hour, nowUs = base + 5 * hour)
        assertNotNull(frag)
        val s = trunSamples(frag!!)
        assertEquals(3, s.size)
        assertEquals(90_000L, s[0][0]) // 片内 3h PTS 差 → 截到 1s
        assertEquals(4500L, s[1][0]) // 下一帧 PTS 只差 50ms，保持精确
        assertEquals(90_000L, s[2][0]) // 下一帧 PTS 差 2h → 截到 1s
        assertEquals(0L, tfdtOf(frag))
        assertEquals(184_500L, muxer.nextTimelinePositionForTest)
    }

    // ---- 分片解析小工具（只覆盖本测试构造的 moof 布局） ----------------------

    private fun asciiIndexOf(fragment: ByteArray, text: String): Int =
        String(fragment, Charsets.ISO_8859_1).indexOf(text)

    private fun u32At(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0xFF) shl 24) or
            ((data[offset + 1].toLong() and 0xFF) shl 16) or
            ((data[offset + 2].toLong() and 0xFF) shl 8) or
            (data[offset + 3].toLong() and 0xFF)

    /** tfdt 的 baseMediaDecodeTime（90kHz）。 */
    private fun tfdtOf(fragment: ByteArray): Long {
        val i = asciiIndexOf(fragment, "tfdt")
        assertTrue("分片里应有 tfdt", i >= 0)
        val version = fragment[i + 4].toInt() and 0xFF
        if (version == 1) {
            return (u32At(fragment, i + 8) shl 32) or u32At(fragment, i + 12)
        }
        return u32At(fragment, i + 8)
    }

    /** trun 逐样本 [duration, size, sample_flags]。 */
    private fun trunSamples(fragment: ByteArray): List<LongArray> {
        val i = asciiIndexOf(fragment, "trun")
        assertTrue("分片里应有 trun", i >= 0)
        val flags = u32At(fragment, i + 4) and 0xFFFFFF
        val count = u32At(fragment, i + 8).toInt()
        var off = i + 16 // type(4) + ver/flags(4) + sample_count(4) + data_offset(4)
        val hasDuration = (flags and 0x100) != 0L
        val hasSize = (flags and 0x200) != 0L
        val hasFlags = (flags and 0x400) != 0L
        val samples = ArrayList<LongArray>(count)
        repeat(count) {
            val d = if (hasDuration) u32At(fragment, off).also { off += 4 } else 0L
            val sz = if (hasSize) u32At(fragment, off).also { off += 4 } else 0L
            val sf = if (hasFlags) u32At(fragment, off).also { off += 4 } else 0L
            samples.add(longArrayOf(d, sz, sf))
        }
        return samples
    }

    /**
     * 真实 SPS 回归（1920×1080，High profile，crop_bottom=4）。
     *
     * 之前 `parseSps` 漏读 `seq_parameter_set_id`：chroma_format_idc 被读成 0 →
     * cropUnitY 从 2 变成 1 → 1088 - 4×1 = 1084 被写进 tkhd/avc1，浏览器显示 1084。
     * 正确值：1088 - 4×2 = 1080。
     */
    @Test fun highProfileSpsWithVerticalCropReportsTheCroppedHeight() {
        val sps = hex("6764000aacb403c0113f2ca41418181b4284d4")
        val muxer = Fmp4Muxer()
        muxer.push(annexB(sps, buildPps(), idrNal()), 0L)
        val init = muxer.initSegment()
        assertNotNull(init)
        val (tw, th) = tkhdDims(init!!)
        assertEquals(1920, tw)
        assertEquals(1080, th)
        val (aw, ah) = avc1Dims(init)
        assertEquals(1920, aw)
        assertEquals(1080, ah)
    }

    @Test fun malformedInputIsIgnoredInsteadOfThrown() {
        val muxer = Fmp4Muxer(1280, 720)

        assertNull(muxer.push(ByteArray(0), 0L))
        assertNull(muxer.push(byteArrayOf(0, 0, 1), 0L)) // 只有起始码，没有 NAL
        assertNull(muxer.push(byteArrayOf(0x12, 0x34), 0L)) // 无起始码且不是视频 NAL
        assertNull(muxer.push(byteArrayOf(0x67, 0x01), 0L)) // 截断的 SPS（不足 4 字节）
        assertNull(muxer.initSegment())
    }

    // ---- 测试数据构造 ------------------------------------------------------

    /**
     * 按 H.264 语法构造一个 SPS（默认 1280x720 / baseline）。
     * 位串拼好后 packing 成字节，再对 NAL 载荷做 emulation prevention，
     * 这样也顺带覆盖 muxer 的 EBSP 去转义逻辑。
     */
    private fun buildSps(
        widthInMbs: Int = 80,
        heightInMapUnits: Int = 45,
        profile: Int = 0x42,
        constraints: Int = 0xE0,
        level: Int = 0x1F,
    ): ByteArray {
        val bits = StringBuilder()

        fun ue(value: Int) {
            val binary = Integer.toBinaryString(value + 1)
            repeat(binary.length - 1) { bits.append('0') }
            bits.append(binary)
        }

        ue(0) // seq_parameter_set_id
        ue(0) // log2_max_frame_num_minus4
        ue(0) // pic_order_cnt_type
        ue(0) // log2_max_pic_order_cnt_lsb_minus4
        ue(1) // max_num_ref_frames
        bits.append('0') // gaps_in_frame_num_value_allowed_flag
        ue(widthInMbs - 1) // pic_width_in_mbs_minus1
        ue(heightInMapUnits - 1) // pic_height_in_map_units_minus1
        bits.append('1') // frame_mbs_only_flag
        bits.append('1') // direct_8x8_inference_flag
        bits.append('0') // frame_cropping_flag
        bits.append('0') // vui_parameters_present_flag
        bits.append('1') // rbsp_stop_one_bit
        while (bits.length % 8 != 0) bits.append('0')

        val rbsp = ByteArray(bits.length / 8) { index ->
            var value = 0
            for (bit in 0 until 8) {
                if (bits[index * 8 + bit] == '1') value = value or (1 shl (7 - bit))
            }
            value.toByte()
        }
        val payload = byteArrayOf(profile.toByte(), constraints.toByte(), level.toByte()) + rbsp
        return byteArrayOf(0x67) + emulationPrevent(payload)
    }

    private fun buildPps(): ByteArray = byteArrayOf(0x68, 0xCE.toByte(), 0x3C)

    private fun idrNal(): ByteArray = byteArrayOf(0x65, 0x88.toByte(), 0x84.toByte(), 0x21)

    private fun pNal(seed: Int): ByteArray = byteArrayOf(0x41, 0x9A.toByte(), 0x24, (0x40 + seed).toByte())

    private fun annexB(vararg nals: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (nal in nals) {
            // 用 4 字节起始码，和 MediaCodec 的典型输出一致。
            out.write(byteArrayOf(0, 0, 0, 1), 0, 4)
            out.write(nal, 0, nal.size)
        }
        return out.toByteArray()
    }

    /** 在 00 00 后紧跟 00/01/02/03 时插入 0x03，避免 payload 被误认成起始码。 */
    private fun emulationPrevent(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var zeros = 0
        for (byte in data) {
            val value = byte.toInt() and 0xFF
            if (zeros >= 2 && value <= 3) {
                out.write(0x03)
                zeros = 0
            }
            out.write(value)
            zeros = if (value == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    private fun ByteArray.containsAscii(text: String): Boolean {
        val pattern = text.toByteArray(Charsets.US_ASCII)
        if (pattern.isEmpty() || size < pattern.size) return false
        outer@ for (start in 0..size - pattern.size) {
            for (offset in pattern.indices) {
                if (this[start + offset] != pattern[offset]) continue@outer
            }
            return true
        }
        return false
    }

    // ---- 从 init segment 里读容器宽高 --------------------------------------------------

    private fun hex(text: String): ByteArray =
        ByteArray(text.length / 2) { index ->
            text.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }

    private fun findAscii(data: ByteArray, text: String): Int {
        val needle = text.toByteArray(Charsets.US_ASCII)
        outer@ for (i in 0..data.size - needle.size) {
            for (j in needle.indices) {
                if (data[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun readU16(data: ByteArray, at: Int): Int =
        ((data[at].toInt() and 0xFF) shl 8) or (data[at + 1].toInt() and 0xFF)

    private fun readU32(data: ByteArray, at: Int): Int =
        ((data[at].toInt() and 0xFF) shl 24) or ((data[at + 1].toInt() and 0xFF) shl 16) or
            ((data[at + 2].toInt() and 0xFF) shl 8) or (data[at + 3].toInt() and 0xFF)

    /** tkhd 最后 8 字节是 16.16 定点的宽高。 */
    private fun tkhdDims(init: ByteArray): Pair<Int, Int> {
        val i = findAscii(init, "tkhd")
        require(i >= 4) { "init 里找不到 tkhd" }
        val boxSize = readU32(init, i - 4)
        val end = i - 4 + boxSize
        return (readU32(init, end - 8) ushr 16) to (readU32(init, end - 4) ushr 16)
    }

    /** avc1 sample entry 的宽高在类型名之后 28 字节处。 */
    private fun avc1Dims(init: ByteArray): Pair<Int, Int> {
        val i = findAscii(init, "avc1")
        require(i >= 0) { "init 里找不到 avc1" }
        return readU16(init, i + 28) to readU16(init, i + 30)
    }
}
