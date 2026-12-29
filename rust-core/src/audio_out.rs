//! CarPlay 主音频发送端。type103 的 TCP 分帧和播放控制见 buffered 子模块。
//! 以下为实时音频（RTP over UDP + ChaCha20-Poly1305，对照 cardeck
//! `audio/AudioSender.kt` 与 `audio/AudioSyncPacket.kt`）。
//!
//! 线格式：`[12B RTP 头][ChaCha20-Poly1305 密封 PCM + 16B tag][8B 小端 nonce]`
//!  - 加密：ChaCha20-Poly1305；AAD = RTP 头字节 4..12（timestamp + SSRC 段，
//!    catplay "modern AAD"，DiPlay 接收端解密取同一范围）；
//!  - nonce(12B) = 4 字节零 + 8 字节小端计数（crate::crypto::nonce64，逐包递增，
//!    与 RTP seq/timestamp 相互独立）；尾部再附同样的 8 字节小端计数，供接收端
//!    重组 12 字节 nonce；
//!  - RTP 字段：v=2、PT=流类型（PCM 通路 100 / AAC 通路 102，catplay
//!    `payload_type = stream_type`）、seq 逐包递增、timestamp = 累计样本帧数、
//!    **SSRC=0 写死**——部分车机按 SSRC 关联 SETUP 声明的流，用随机值会被当
//!    未知流丢弃 → 无声（2026-10-17 真车实测）；
//!  - 首个音频包置 Marker 位：RECORD/FLUSH 之后的首包要打标记，接收端据此切分
//!    播放边界（参考实现同款；catplay 恒 false，但我们的会话是 RECORD 之后才加入
//!    音频流，首包标记帮接收端重新对齐）。
//!
//! 每包 352 样本帧（AirPlay 标准 SPF，catplay `MAX_FRAMES_PER_PACKET_PCM`；此前用
//! 512 在真车无声——接收端可能按固定 SPF 缓冲而丢弃与真 iPhone 不一致的包长），
//! 2 通道 16bit = 1408B 负载。
//!
//! 旁路同步包：每 1 秒发往该流的 controlPort（AudioSyncPacket，PT=84），建立
//! RTP↔NTP 锚点——接收端需要它才能算出「第 N 个样本应在什么时刻送 DAC」；缺了
//! 它车机可能照收 UDP、/feedback 的 sampleTime 一路推进，但喇叭一个样本都不出
//! （2026-10-20 实测；视频不受影响，因为每个视频帧自带呈现时间戳）。

use crate::crypto::{chacha_seal, nonce64};
mod buffered;
mod aac_worker;
#[cfg(all(test, target_os = "android"))]
pub(crate) use buffered::tests::{accept_start, control_pair, control_pair_with_player_flush_policy};
use crate::timing::ntp_be;
use std::collections::VecDeque;
use std::sync::{Arc, atomic::{AtomicU64, Ordering}};
use std::time::{Duration, Instant};
use tokio::net::{TcpStream, UdpSocket};

/** 每包样本帧数 = AirPlay 标准 SPF 352（48000/352 ≈ 136 包/秒）。 */
pub const SAMPLES_PER_PACKET: usize = 352;
/** 立体声。 */
pub const CHANNELS: usize = 2;

/** RTP 头定长（无 CSRC/扩展）。 */
const RTP_HEADER_LEN: usize = 12;
/** 包尾小端 nonce 计数长度。 */
const NONCE_TAIL_LEN: usize = 8;
/** 同步包定长（8B 头 + 8B NTP + 4B 下一包时间戳）。 */
const SYNC_PACKET_LEN: usize = 20;

enum AudioTransport {
    Realtime(UdpSocket),
    Buffered(buffered::BufferedTransport),
}

// Frozen before the mixer submits any post-key PCM. Buffered audio names
// the last old record, realtime RTP names the first packet to keep.
#[derive(Clone, Copy)]
pub(crate) struct MediaPrefix {
    grant: u64,
    seq: u32,
    ts: u32,
}

#[derive(Clone, Copy)]
struct RtpHeader {
    marker: bool,
    seq: u16,
    rtp_ts: u32,
}

#[derive(Clone, Copy)]
struct SyncHeader {
    ordinal: u64,
    rtp_ts: u32,
    ntp_nanos: u64,
}

struct AudioResumeTrace {
    label: String,
    unborrow: Arc<AtomicU64>,
    observed: u64,
    last_rtp: Option<RtpHeader>,
    last_sync: Option<SyncHeader>,
    first_rtp_pending: bool,
    first_sync_pending: bool,
    logged_sync_error: bool,
}

impl AudioResumeTrace {
    fn emit(&self, fields: std::fmt::Arguments<'_>) {
        crate::emit_log(&format!("AUDIO-RESUME: {} unborrow={} monoNs={} {fields}",
            self.label, self.observed, crate::timing::monotonic_nanos()));
    }

    fn generation(&self) -> u64 {
        self.unborrow.load(Ordering::Acquire)
    }

    fn observe_unborrow(&mut self, generation: u64, has_sync_socket: bool) {
        if generation == self.observed { return; }
        self.observed = generation;
        self.first_rtp_pending = true;
        self.first_sync_pending = has_sync_socket;
        self.logged_sync_error = false;
        if let Some(RtpHeader { marker, seq, rtp_ts }) = self.last_rtp {
            self.emit(format_args!("phase=last_before_rtp written=true marker={marker} seq={seq} rtpTimestamp={rtp_ts}"));
        } else {
            self.emit(format_args!("phase=last_before_rtp written=false"));
        }
        if let Some(SyncHeader { ordinal, rtp_ts, ntp_nanos }) = self.last_sync {
            self.emit(format_args!("phase=last_before_sync written=true syncOrdinal={ordinal} rtpTimestamp={rtp_ts} ntpMonoNs={ntp_nanos}"));
        } else {
            self.emit(format_args!("phase=last_before_sync written=false"));
        }
        if !has_sync_socket {
            self.emit(format_args!("phase=first_after_sync written=false reason=no_control_socket"));
        }
    }

    fn rtp_written(&mut self, packet: RtpHeader) {
        if std::mem::take(&mut self.first_rtp_pending) {
            let RtpHeader { marker, seq, rtp_ts } = packet;
            self.emit(format_args!("phase=first_after_rtp written=true marker={marker} seq={seq} rtpTimestamp={rtp_ts}"));
        }
        self.last_rtp = Some(packet);
    }

    fn sync_result(&mut self, packet: SyncHeader, result: &std::io::Result<usize>) {
        let SyncHeader { ordinal, rtp_ts, ntp_nanos } = packet;
        match result {
            Ok(_) => {
                if std::mem::take(&mut self.first_sync_pending) {
                    self.emit(format_args!("phase=first_after_sync written=true syncOrdinal={ordinal} rtpTimestamp={rtp_ts} ntpMonoNs={ntp_nanos}"));
                }
                self.last_sync = Some(packet);
            }
            Err(error) if self.first_sync_pending && !self.logged_sync_error => {
                self.logged_sync_error = true;
                self.emit(format_args!("phase=sync_after_unborrow_attempt written=false syncOrdinal={ordinal} errorKind={:?} osError={:?}",
                    error.kind(), error.raw_os_error()));
            }
            Err(_) => {}
        }
    }
}

#[derive(Default)]
struct UdpDropWindow {
    first_mono_ns: u64,
    last_mono_ns: u64,
    would_block: u64,
    would_block_errno: Option<i32>,
    enobufs: u64,
}

impl UdpDropWindow {
    fn record(&mut self, error: &std::io::Error, mono_ns: u64) {
        if self.would_block == 0 && self.enobufs == 0 {
            self.first_mono_ns = mono_ns;
        }
        self.last_mono_ns = mono_ns;
        if error.raw_os_error() == Some(libc::ENOBUFS) {
            self.enobufs += 1;
        } else {
            self.would_block += 1;
            self.would_block_errno = error.raw_os_error();
        }
    }
}

struct PendingPcm {
    levels: Option<Box<crate::audio_levels::PcmPacketLevels>>,
    wire: Vec<u8>,
    has_signal: bool,
    seq: u16,
    diagnostic: Option<PcmWriteFailure>,
    payload_bytes: usize,
    expires: Instant,
    ownership_generation: Option<u64>,
    cache_generation: Option<u64>,
    splice: Option<PcmSpliceFade>,
    auxiliary_samples: (usize, usize),
}

#[derive(Clone, Copy)]
struct PcmSpliceFade {
    generation: Option<u64>,
    position: usize,
}

#[derive(Clone, Copy)]
struct PcmWriteFailure {
    seq: u16,
    rtp_ts: u32,
    mono_ns: u64,
    errno: Option<i32>,
}

// The next report can also receive the outcome of one pending packet from the prior window.
const PCM_DETAIL_LIMIT: usize = 4;
struct PcmPacketOutcome {
    write: PcmWriteFailure,
    mono_ns: u64,
    reason: &'static str,
    retry_errno: Option<i32>,
}

#[derive(Default)]
struct PcmRetryWindow {
    live_blocked: u64,
    live_recovered: u64,
    new_writes: u64,
    max_new_delay_us: u128,
    saved: u64,
    replaced: u64,
    expired: u64,
    no_slack: u64,
    discarded: u64,
    sent: u64,
    failed: u64,
    last_errno: Option<i32>,
    sampled: usize,
    suppressed: u64,
    outcomes: [Option<PcmPacketOutcome>; PCM_DETAIL_LIMIT + 1],
}

impl PcmRetryWindow {
    fn sample(&mut self, rtp: RtpHeader, mono_ns: u64, errno: Option<i32>) -> Option<PcmWriteFailure> {
        if self.sampled == PCM_DETAIL_LIMIT {
            self.suppressed += 1;
            return None;
        }
        self.sampled += 1;
        Some(PcmWriteFailure { seq: rtp.seq, rtp_ts: rtp.rtp_ts, mono_ns, errno })
    }

    fn finish(&mut self, write: Option<PcmWriteFailure>, reason: &'static str, retry_errno: Option<i32>) {
        if let Some(write) = write {
            if let Some(slot) = self.outcomes.iter_mut().find(|slot| slot.is_none()) {
                *slot = Some(PcmPacketOutcome { write, mono_ns: crate::timing::monotonic_nanos(), reason, retry_errno });
            }
        }
    }
}

pub(crate) struct MediaRecoveryFade {
    generation: Option<u64>,
    frames: u32,
    position: u32,
    steady_frames: u32,
    aac_delivery: AacFadeDelivery,
}

pub(crate) struct MainAudioMix<'a> {
    pub navigation: &'a mut VecDeque<i16>,
    pub speech: Option<&'a mut VecDeque<i16>>,
    pub media_gain: f32,
    pub media_splice_gains: &'a [f32],
    // Frame offsets in this tick, including any recovered blocks.
    pub gateway_prompts: &'a [std::ops::Range<usize>],
    pub navigation_levels: Option<(&'a mut crate::audio_levels::NavigationMediaLevels, usize)>,
}

impl MainAudioMix<'_> {
    fn sample(&self, index: usize) -> i32 {
        i32::from(self.navigation.get(index).copied().unwrap_or(0)) +
            i32::from(self.speech.as_ref().and_then(|queue| queue.get(index)).copied().unwrap_or(0))
    }

    fn consume(&mut self, samples: usize) {
        self.consume_auxiliary(self.auxiliary_samples(samples));
    }

    fn auxiliary_samples(&self, limit: usize) -> (usize, usize) {
        (limit.min(self.navigation.len()), self.speech.as_ref().map_or(0, |speech| limit.min(speech.len())))
    }

    fn consume_auxiliary(&mut self, (navigation, speech): (usize, usize)) {
        self.navigation.drain(..navigation);
        if let Some(queue) = &mut self.speech {
            queue.drain(..speech);
        }
    }
}

pub(crate) fn mix_media_sample(media: i16, auxiliary: i32, gain: f32) -> i16 {
    ((media as f32 * gain) as i32 + auxiliary).clamp(i16::MIN as i32, i16::MAX as i32) as i16
}

#[derive(PartialEq, Eq)]
enum AacFadeDelivery {
    Mixing,
    Pending,
    Sent,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) struct SampleSchedule {
    nanos: u64,
    rate: u32,
    capture_nanos: Option<u64>,
    navigation_probe: Option<u64>,
}

impl SampleSchedule {
    fn new(due: Instant, rate: u32, capture_nanos: Option<u64>) -> Self {
        Self { nanos: crate::timing::monotonic_at(due), rate, capture_nanos, navigation_probe: None }
    }

    pub(super) fn advance(&mut self, frames: u32) {
        let span = u64::from(frames) * 1_000_000_000 / u64::from(self.rate);
        self.nanos += span;
        if let Some(capture) = &mut self.capture_nanos { *capture += span; }
    }
}

#[derive(Clone, Copy)]
pub(crate) struct MainAudioAnchor {
    pub rtp: u32,
    pub nanos: u64,
    pub capture_nanos: Option<u64>,
    generation: Option<u64>,
}

impl MediaRecoveryFade {
    pub(crate) fn gain(&mut self) -> f32 {
        if self.position >= self.frames { return 1.0; }
        let gain = crate::audio_pacing::media_fade_gain(self.position as usize, self.frames as usize);
        self.position += 1;
        gain
    }
}

/// CarPlay 音频发送器。
pub struct AudioOut {
    transport: AudioTransport,
    /** 同步包套接字（调用方 connect 好到车机 controlPort；车机没下发时为 None）。 */
    sync: Option<std::sync::Arc<UdpSocket>>,
    control_observer: Option<crate::audio_diagnostics::ControlObserver>,
    port_refusal: Option<tokio::sync::watch::Sender<Option<crate::audio_diagnostics::PortRefusal>>>,
    data_refusals: Option<crate::audio_diagnostics::UdpRefusals>,
    sync_refusals: Option<Arc<crate::audio_diagnostics::UdpRefusals>>,
    d4: Option<crate::audio_diagnostics::D4Trace>,
    rtp_position: Option<(Arc<crate::audio_diagnostics::RtpPosition>, tokio::sync::watch::Receiver<crate::buffered_ownership::Ownership>)>,
    #[cfg(test)]
    pub(crate) before_rtp_write: Option<Box<dyn FnOnce() + Send + Sync>>,
    #[cfg(test)]
    before_sync_write: Option<Box<dyn FnOnce() + Send + Sync>>,
    #[cfg(test)]
    before_aac_worker_admission: Option<Box<dyn FnOnce() + Send + Sync>>,
    pub(crate) pacing_id: Option<crate::audio_pacing::StreamId>,
    pub(crate) high_accuracy_timestamps: bool,
    pub(crate) io_costs: Option<crate::audio_pacing::AudioIoCosts>,
    resume_trace: Option<AudioResumeTrace>,
    media_recovery_fade: Option<MediaRecoveryFade>,
    pub(crate) scheduled_main_clock: bool,
    nbt_synced_generation: Option<u64>,
    last_feedback_resync_sample_ns: u64,
    last_feedback_resync_at: Option<Instant>,
    feedback_resync_pending: bool,
    pub(crate) realtime_flush_enabled: bool,
    pub(crate) main_playback_generation: Option<u64>,
    media_timestamp_floor: Option<u32>,
    carlink_music_floor: Option<u32>,
    realtime_flush_cut: Option<crate::realtime_flush::Cut>,
    realtime_flush_resync: Option<crate::realtime_flush::Cut>,
    expired_aac_fade_generation: Option<u64>,
    rejected_aac_splice: Option<(u64, Option<u64>)>,
    pub(crate) main_pcm_capture_nanos: Option<u64>,
    pub(crate) main_aac_probe: Option<u64>,
    pub(crate) main_buffered_prompt: bool,
    aac_prompt_end: Option<(u64, u32)>,
    pcm_packet_capture_nanos: Option<u64>,
    main_audio_anchor: Option<MainAudioAnchor>,
    /** 流密钥（pair-verify 派生，32 字节）。 */
    key: [u8; 32],
    /** RTP 序号（逐包 wrapping 递增）。 */
    seq: u16,
    /** RTP 时间戳 = 累计样本帧数。 */
    ts: u32,
    /** ChaCha nonce 计数器（逐包递增，独立于 seq/ts）。 */
    nonce: u64,
    /** RTP 负载类型（流类型，调用方按 SETUP 结果传入，PCM 通路 100）。 */
    pt: u8,
    /** 已发包数（对外统计）。 */
    packets: u64,
    pub(crate) congestion_drops: u64,
    udp_drop_window: UdpDropWindow,
    pcm_tick_due: Option<Instant>,
    pcm_tick_signal_packets: u64,
    pending_pcm: Option<PendingPcm>,
    pcm_splice_fade: Option<PcmSpliceFade>,
    pcm_retry: PcmRetryWindow,
    pcm_ownership: Option<tokio::sync::watch::Receiver<crate::buffered_ownership::Ownership>>,
    payload_bytes: u64,
    /** 同步包自己的序号（与音频 RTP 序号无关，独立递增）。 */
    sync_count: u64,
    /** 首包 Marker 待打标记（打完即清）。 */
    marker_pending: bool,
    ownership: Option<std::sync::Arc<std::sync::atomic::AtomicBool>>,
    speech_grant: Option<crate::aux_audio::SpeechOutputGrant>,
    navigation_grant: Option<crate::aux_audio::NavigationAudioGrant>,
    blocked_samples: u64,
    aac: Option<crate::aac::AacEncoder>,
    aac_worker: Option<aac_worker::AacWorker>,
    sent_pcm_levels: Option<Box<crate::audio_levels::SentPcmLevels>>,
    aac_levels: crate::audio_levels::AacLevelWindow,
    clock_diagnostics:bool,
    aac_selfcheck:Option<crate::audio_selfcheck::AacSelfCheck>,
    aac_input_ts: u32,
    pub(crate) expired_aac_frames: u64,
    pub(crate) expired_pcm_frames: u64,
    pub(crate) aac_queue_dropped_frames: u64,
    opus: Option<crate::opus_encode::OpusEncoder>,
    speech_pcm: bool,
    // Position of the next type 101 PCM sample within a 48 kHz source frame,
    // expressed in units of 1 / sample_rate. No audio is retained between prompts.
    navigation_pcm_phase: Option<u32>,
    pub(crate) navigation_eld: Option<crate::navigation_eld::NavigationEncoder>,
    aac_needs_reset: bool,
    sample_rate: u32,
}

impl AudioOut {
    /// 构造。data/sync 两个套接字都由调用方 connect 好（本类型只用 `send`）。
    pub fn new(
        data: UdpSocket,
        sync: Option<UdpSocket>,
        stream_key: [u8; 32],
        payload_type: u8,
    ) -> Self {
        Self::with_transport(AudioTransport::Realtime(data), sync, stream_key, payload_type)
    }

    fn with_transport(transport: AudioTransport, sync: Option<UdpSocket>, stream_key: [u8; 32], payload_type: u8) -> Self {
        Self {
            transport,
            sync: sync.map(std::sync::Arc::new),
            control_observer: None,
            port_refusal: None,
            data_refusals: None,
            sync_refusals: None,
            d4: None,
            rtp_position: None,
            #[cfg(test)]
            before_rtp_write: None,
            #[cfg(test)]
            before_sync_write: None,
            #[cfg(test)]
            before_aac_worker_admission: None,
            pacing_id: None,
            high_accuracy_timestamps: false,
            io_costs: None,
            resume_trace: None,
            media_recovery_fade: None,
            scheduled_main_clock: false,
            nbt_synced_generation: None,
            last_feedback_resync_sample_ns: 0,
            last_feedback_resync_at: None,
            feedback_resync_pending: false,
            realtime_flush_enabled: false,
            main_playback_generation: None,
            media_timestamp_floor: None,
            carlink_music_floor: None,
            realtime_flush_cut: None,
            realtime_flush_resync: None,
            expired_aac_fade_generation: None,
            rejected_aac_splice: None,
            main_pcm_capture_nanos: None,
            main_aac_probe: None,
            main_buffered_prompt: false,
            aac_prompt_end: None,
            pcm_packet_capture_nanos: None,
            main_audio_anchor: None,
            key: stream_key,
            seq: 0,
            ts: 0,
            nonce: 0,
            pt: payload_type,
            packets: 0,
            congestion_drops: 0,
            udp_drop_window: UdpDropWindow::default(),
            pcm_tick_due: None,
            pcm_tick_signal_packets: 0,
            pending_pcm: None,
            pcm_splice_fade: None,
            pcm_retry: Default::default(),
            pcm_ownership: None,
            payload_bytes: 0,
            sync_count: 0,
            marker_pending: true,
            ownership: None,
            speech_grant: None,
            navigation_grant: None,
            blocked_samples: 0,
            aac: None,
            aac_worker: None,
            sent_pcm_levels: None,
            aac_levels: Default::default(),
            clock_diagnostics:false,
            aac_selfcheck:None,
            aac_input_ts: 0,
            expired_aac_frames: 0,
            expired_pcm_frames: 0,
            aac_queue_dropped_frames: 0,
            opus: None,
            speech_pcm: false,
            navigation_pcm_phase: None,
            navigation_eld: None,
            aac_needs_reset: false,
            sample_rate: 48000,
        }
    }

    pub fn new_pcm(data: UdpSocket, sync: Option<UdpSocket>, key: [u8;32], rate: u32) -> Self {
        let mut output = Self::new(data, sync, key, 100);
        output.sample_rate = rate;
        output
    }

    pub(crate) fn new_call_pcm(data: UdpSocket, sync: Option<UdpSocket>, key: [u8; 32], rate: u32) -> Self {
        let mut output = Self::new_pcm(data, sync, key, rate);
        // Keep the CarPlay SSRC at zero. A new sequence space helps distinguish successive calls.
        output.seq = rand::random::<u16>() & 0x7fff;
        output
    }

    pub(crate) fn call_report_socket(&self) -> Option<Arc<UdpSocket>> {
        self.sync.clone()
    }

    pub(crate) fn send_call_sender_report(&self, ntp: u64, last_frames: u32) -> bool {
        let Some(socket) = &self.sync else { return false; };
        const CNAME: &[u8] = b"hypercar-telephony";
        let mut packet = [0; 60];
        packet[..4].copy_from_slice(&[0x80, 200, 0, 6]);
        // The sender SSRC is zero, the same as the CarPlay RTP header.
        packet[8..16].copy_from_slice(&ntp.to_be_bytes());
        packet[16..20].copy_from_slice(&self.ts.wrapping_sub(last_frames).to_be_bytes());
        packet[20..24].copy_from_slice(&(self.packets as u32).to_be_bytes());
        packet[24..28].copy_from_slice(&(self.payload_bytes as u32).to_be_bytes());
        packet[28..32].copy_from_slice(&[0x81, 202, 0, 7]);
        packet[36] = 1; // SDES CNAME, followed by the zero end item and alignment padding.
        packet[37] = CNAME.len() as u8;
        packet[38..38 + CNAME.len()].copy_from_slice(CNAME);
        socket2::SockRef::from(socket.as_ref()).send_with_flags(&packet, libc::MSG_DONTWAIT)
            .is_ok_and(|written| written == packet.len())
    }

    pub fn new_aac(data: UdpSocket, sync: Option<UdpSocket>, key: [u8;32], encoder: crate::aac::AacEncoder) -> Self {
        let mut output = Self::new(data, sync, key, 102);
        output.sample_rate = encoder.sample_rate();
        output.aac = Some(encoder);
        output
    }
    pub fn new_buffered_aac(data: TcpStream, key: [u8;32], encoder: crate::aac::AacEncoder,
        control: crate::buffered_control::BufferedControl, buffer_bytes: u32) -> Self {
        let buffered = buffered::BufferedTransport::new(data, control, buffer_bytes);
        let mut output = Self::with_transport(AudioTransport::Buffered(buffered), None, key, 103);
        output.sample_rate = encoder.sample_rate();
        output.aac = Some(encoder);
        output
    }
    #[cfg(test)]
    pub fn new_opus(data: UdpSocket, sync: Option<UdpSocket>, key: [u8;32], sample_rate:u32, samples_per_packet:usize, stream_type:u8) -> std::io::Result<Self> {
        let encoder=crate::opus_encode::OpusEncoder::new(sample_rate,samples_per_packet)?;
        let mut output=Self::new(data,sync,key,stream_type);
        output.install_opus(encoder); Ok(output)
    }
    pub(crate) fn install_opus(&mut self, encoder: crate::opus_encode::OpusEncoder) {
        self.sample_rate = encoder.sample_rate();
        self.opus = Some(encoder);
    }
    pub(crate) fn install_speech_pcm(&mut self) {
        self.sample_rate = 24_000;
        self.speech_pcm = true;
    }
    pub(crate) fn install_navigation_pcm(&mut self, rate: u32) {
        debug_assert_eq!(self.pt, 101);
        debug_assert!(matches!(rate, 48_000 | 44_100));
        self.sample_rate = rate;
        self.navigation_pcm_phase = Some(0);
    }
    pub(crate) fn set_resend_active(&self, active: bool) {
        if let Some(observer) = &self.control_observer { observer.set_resend_active(active); }
    }

    pub(crate) fn offload_aac(&mut self, ownership: &crate::buffered_ownership::BufferedOwnership) -> std::io::Result<()> {
        if let Some(encoder) = self.aac.take() {
            self.aac_input_ts = self.ts;
            self.aac_worker = Some(aac_worker::AacWorker::start(encoder, ownership.subscribe(), self.pt == 102)?);
        }
        Ok(())
    }

    #[cfg(test)]
    pub(crate) fn echo_pcm_through_aac_worker(&mut self, ownership: &crate::buffered_ownership::BufferedOwnership) {
        self.aac_worker = Some(aac_worker::AacWorker::spawn(ownership.subscribe(), |_, pcm| {
            Ok(pcm.chunks_exact(crate::aac::FRAMES * CHANNELS)
                .map(|unit| unit.iter().flat_map(|sample| sample.to_be_bytes()).collect()).collect())
        }).unwrap());
    }

    pub(crate) fn track_port_refusals(&mut self) {
        use crate::audio_diagnostics::UdpRefusals;
        let AudioTransport::Realtime(socket) = &self.transport else { return; };
        let signal = tokio::sync::watch::Sender::new(None);
        self.data_refusals = UdpRefusals::enable(socket, RTP_HEADER_LEN, signal.clone());
        self.sync_refusals = self.sync.as_ref().and_then(|socket|
            UdpRefusals::enable(socket, SYNC_PACKET_LEN, signal.clone())).map(Arc::new);
        if self.data_refusals.is_some() || self.sync_refusals.is_some() {
            self.port_refusal = Some(signal);
        }
    }

    pub(crate) fn observe_main_stream(&mut self, rtsp: u64, stream_id: i64, peer_port: u16,
        setup_accepted_at: std::time::Instant, ownership: &crate::buffered_ownership::BufferedOwnership,
        listening: Option<(UdpSocket, std::net::IpAddr)>) {
        self.pacing_id = Some(crate::audio_pacing::StreamId { rtsp, stream_id, setup_accepted_at });
        self.track_rtp_ownership(ownership);
        if self.pt == 100 && self.opus.is_none() {
            self.pcm_ownership = Some(ownership.subscribe());
        }
        let label = format!("RTSP#{rtsp} type={} streamConnectionID={stream_id} negotiatedHz={}", self.pt, self.sample_rate);
        if self.pt == 103 {
            crate::emit_log(&format!("AUDIO-RTCP: {label} observation inapplicable transport=TCP"));
            return;
        }
        if !matches!(self.pt, 100 | 102) { return; }
        self.observe_d4(rtsp, stream_id, peer_port);
        match (&self.sync, listening) {
            (Some(socket), _) => {
                self.control_observer = Some(crate::audio_diagnostics::ControlObserver::start(
                    socket.clone(), label, ownership.subscribe(), self.pt == 100, None, self.sync_refusals.clone(), false));
            }
            (None, Some((socket, peer))) => {
                self.control_observer = Some(crate::audio_diagnostics::ControlObserver::start(
                    Arc::new(socket), label, ownership.subscribe(), self.pt == 100, Some(peer), None, false));
            }
            (None, None) => {
                let reason = if peer_port == 0 { "no_control_port" } else { "socket_unavailable" };
                crate::emit_log(&format!("AUDIO-RTCP: {label} observation unavailable reason={reason} peerControlPort={peer_port}"));
            }
        }
    }

    // Called on the setup worker. Never construct a decoder/thread on the audio pump.
    pub(crate) fn enable_media_diagnostics(&mut self, enabled:bool) {
        self.clock_diagnostics=enabled && matches!(self.pt,100|102) && self.opus.is_none();
        if !self.clock_diagnostics {self.aac_selfcheck=None;return;}
        if self.pt==102 {
            if let (Some(id),Some((_,ownership)))=(self.pacing_id,self.rtp_position.as_ref()) {
                self.aac_selfcheck=crate::audio_selfcheck::AacSelfCheck::new(id.rtsp,id.stream_id,self.sample_rate,ownership.clone());
            }
        }
    }

    pub(crate) fn invalidate_media_diagnostics(&mut self) {
        if let Some(probe)=&mut self.aac_selfcheck {probe.invalidate();}
    }

    pub(crate) fn clock_scope(&self,paused:bool,source_epoch:u64)->Option<crate::audio_clock::Scope> {
        if !self.clock_diagnostics {return None;}
        let id=self.pacing_id?;let owner=self.rtp_ownership()?;
        Some(crate::audio_clock::Scope {rtsp:id.rtsp,stream:id.stream_id,kind:self.stream_type(),rate:self.sample_rate,
            generation:owner.losses,owned:owner.owned,paused,source_epoch,setup:id.setup_accepted_at})
    }

    pub(crate) fn clock_observation(&self,paused:bool,source_epoch:u64,source_frames:u64,queue:crate::audio_clock::MediaQueue)
        ->Option<(crate::audio_clock::Scope,crate::audio_clock::Snapshot)> {
        if !self.clock_diagnostics {return None;}
        let id=self.pacing_id?;let (position,ownership)=self.rtp_position.as_ref()?;
        // Publish the scope and counters under the same grant read as the RTP gate.
        let owner=ownership.borrow();
        let scope=crate::audio_clock::Scope {rtsp:id.rtsp,stream:id.stream_id,kind:self.stream_type(),rate:self.sample_rate,
            generation:owner.losses,owned:owner.owned,paused,source_epoch,setup:id.setup_accepted_at};
        let snapshot=crate::audio_clock::Snapshot {mono_ns:crate::timing::monotonic_nanos(),source_frames,queue_frames:queue.frames_for(scope),
            cursor:if self.uses_realtime_aac_worker(){self.aac_input_ts}else{self.ts},packets:self.packets,payload_bytes:self.payload_bytes,
            d4:self.d4.as_ref().map(crate::audio_diagnostics::D4Trace::totals),receiver:position.receiver_reading(owner.losses)};
        Some((scope,snapshot))
    }

    pub(crate) fn take_aac_selfcheck_report(&mut self)->Option<String> {
        self.aac_selfcheck.as_mut()?.take_report()
    }

    pub(crate) fn arm_navigation_diagnostics(&mut self, ack_ns: u64, deadline_ns: u64) {
        if let Some(probe) = &mut self.aac_selfcheck { probe.arm_navigation(ack_ns, deadline_ns); }
    }

    pub(crate) fn finish_navigation_diagnostics(&mut self, ack_ns: u64) -> Option<&'static str> {
        self.aac_selfcheck.as_mut()?.finish_navigation(ack_ns)
    }

    pub(crate) fn navigation_feedback(&self, generation: u64) -> Option<crate::audio_clock::ReceiverReading> {
        self.rtp_position.as_ref()?.0.receiver_reading(generation)
    }

    pub(crate) fn observe_d4(&mut self, rtsp: u64, stream_id: i64, peer_port: u16) {
        self.d4 = crate::audio_diagnostics::D4Trace::start(rtsp, stream_id, self.pt, peer_port, self.sync.is_some());
    }

    pub(crate) fn feedback_source(&self) -> Option<crate::audio_diagnostics::FeedbackSource> {
        let id = self.pacing_id?;
        let (position, _) = self.rtp_position.as_ref()?;
        Some(crate::audio_diagnostics::FeedbackSource {
            target: crate::audio_diagnostics::ClockTarget { rtsp: id.rtsp, stream_id: id.stream_id,
                stream_type: self.stream_type(), rate: self.sample_rate },
            high_accuracy: self.high_accuracy_timestamps,
            position: Arc::downgrade(position),
            port_refusal: self.port_refusal.as_ref().map(|signal| signal.subscribe()),
        })
    }

    pub(crate) fn rtp_ownership(&self) -> Option<crate::buffered_ownership::Ownership> {
        let (_, ownership) = self.rtp_position.as_ref()?;
        Some(*ownership.borrow())
    }

    pub(crate) fn track_rtp_ownership(&mut self, ownership: &crate::buffered_ownership::BufferedOwnership) {
        self.rtp_position = Some((Arc::default(), ownership.subscribe()));
    }

    pub(crate) fn trace_box_sync(&self) {
        if let Some((position, _)) = &self.rtp_position {
            position.box_sync.get_or_init(Default::default);
        }
    }

    pub(crate) fn enable_nbt_media_resume(&mut self) {
        self.nbt_synced_generation = self.rtp_ownership().map(|state| {
            if !state.owned { state.losses.wrapping_sub(1) } else { state.losses }
        });
    }

    pub(crate) fn nbt_regained_at(&self, state: crate::buffered_ownership::Ownership) -> Option<Instant> {
        self.nbt_synced_generation.filter(|&synced| state.owned && synced != state.losses)?;
        state.regained_at
    }

    fn rtp_ownership_generation(&self) -> Option<u64> {
        self.rtp_ownership().filter(|state| state.owned).map(|state| state.losses)
    }

    fn record_media_rtp(&self, generation: Option<u64>, timestamp: u32) {
        if let (Some((position, _)), Some(generation)) = (&self.rtp_position, generation) {
            position.record(generation, timestamp);
        }
    }
    pub fn sample_rate(&self) -> u32 { self.sample_rate }
    pub(crate) fn observe_id9_resume(&mut self, unborrow: Arc<AtomicU64>) {
        if self.pt != 102 { return; }
        let Some(id) = self.pacing_id else { return; };
        self.resume_trace = Some(AudioResumeTrace {
            label: format!("RTSP#{} type=102 streamConnectionID={}", id.rtsp, id.stream_id),
            observed: unborrow.load(Ordering::Acquire),
            unborrow,
            last_rtp: None,
            last_sync: None,
            first_rtp_pending: false,
            first_sync_pending: false,
            logged_sync_error: false,
        });
    }
    pub fn stream_type(&self) -> i64 { self.pt as i64 }

    pub(crate) fn take_udp_drop_report(&mut self) -> Option<String> {
        let window = std::mem::take(&mut self.udp_drop_window);
        if window.would_block == 0 && window.enobufs == 0 { return None; }
        let stream = self.pacing_id.map_or_else(|| "RTSP#NA streamConnectionID=NA".to_owned(),
            |id| format!("RTSP#{} streamConnectionID={}", id.rtsp, id.stream_id));
        let anchor = crate::audio_pacing::boot_clock_anchor()
            .map_or_else(|| "NA".to_owned(), |(mono, boot)| format!("{mono},{boot}"));
        let would_block_errno = window.would_block_errno.map_or_else(|| "NA".to_owned(), |n| n.to_string());
        Some(format!(
            "AUDIO-UDP-DROP: {stream} type={} firstMonoNs={} lastMonoNs={} clockAnchorMonoBootNs={anchor} wouldBlock={} enobufs={} wouldBlockErrno={would_block_errno} enobufsErrno={} totalDrops={}",
            self.pt, window.first_mono_ns, window.last_mono_ns, window.would_block, window.enobufs,
            libc::ENOBUFS, self.congestion_drops,
        ))
    }
    pub(crate) fn take_pcm_retry_report(&mut self) -> Option<String> {
        let w = std::mem::take(&mut self.pcm_retry);
        if w.new_writes == 0 && w.discarded == 0 && w.expired == 0 && w.outcomes[0].is_none() { return None; }
        let stream = self.pacing_id.map(|id| format!("RTSP#{} streamConnectionID={}", id.rtsp, id.stream_id)).unwrap_or_default();
        let mut line = format!("AUDIO-UDP-RETRY: {stream} type=100 monoNs={} newWrites={} maxNewWriteDelayUs={} saved={} replaced={} expired={} noSlack={} discarded={} retrySent={} retryFailed={} lastRetryErrno={:?} detailSuppressed={} liveBlocked={blocked} liveRecovered={recovered}",
            crate::timing::monotonic_nanos(), w.new_writes, w.max_new_delay_us, w.saved, w.replaced, w.expired, w.no_slack, w.discarded, w.sent, w.failed, w.last_errno, w.suppressed,
            blocked = w.live_blocked, recovered = w.live_recovered);
        for detail in w.outcomes.into_iter().flatten() {
            use std::fmt::Write;
            let p = detail.write;
            let _ = write!(line, " [seq={} rtpTs={} writeMonoNs={} writeErrno={} outcome={} outcomeMonoNs={}",
                p.seq, p.rtp_ts, p.mono_ns, p.errno.map_or_else(|| "NA".into(), |n| n.to_string()), detail.reason, detail.mono_ns);
            if let Some(errno) = detail.retry_errno { let _ = write!(line, " retryErrno={errno}"); }
            line.push(']');
        }
        Some(line)
    }

    fn is_aac(&self) -> bool { matches!(self.pt, 102 | 103) && self.opus.is_none() }
    pub fn codec_name(&self) -> &'static str { if self.opus.is_some() { "OPUS" } else if self.navigation_eld.is_some() { "AAC-ELD" } else if self.is_aac() { "AAC" } else if self.pt==100 || self.navigation_pcm_phase.is_some() { "PCM" } else { "" } }
    pub fn payload_bytes_sent(&self) -> u64 {
        match &self.transport {
            AudioTransport::Buffered(link) => link.payload_bytes,
            AudioTransport::Realtime(_) => self.payload_bytes,
        }
    }
    pub fn samples_per_packet(&self) -> usize { if let Some(opus)=self.opus.as_ref() {opus.samples_per_packet()} else if self.navigation_eld.is_some() { crate::call_aac_eld::SAMPLES_PER_AU } else if self.speech_pcm { 480 } else if self.is_aac() { crate::aac::FRAMES } else { SAMPLES_PER_PACKET } }
    pub fn buffered_loss_generation(&self) -> Option<u64> {
        match &self.transport {
            AudioTransport::Realtime(_) => None,
            AudioTransport::Buffered(link) => link.generation(),
        }
    }
    pub fn buffered_failed(&self) -> bool {
        matches!(&self.transport, AudioTransport::Buffered(link) if link.failed())
    }

    /// 发送交错 PCM（48kHz 立体声 i16）。内部按 352 帧切包逐包发送，
    /// **尾部不足一包的余数不发**（由调用方留存到下一批）。
    ///
    /// 负载样本是 **16bit 大端**：CarPlay LPCM 线格式即大端，接收端收到后
    /// byteSwap 回小端喂 AudioTrack（DiPlay AndroidMediaSink 同款）；Android
    /// 采集是原生小端，漏换序实测得到「沙沙声」（cardeck 2026-10-10 真车验证）。
    /// AAC receives little-endian PCM at the encoder input; its raw output is never byte-swapped.
    pub fn set_ownership(&mut self, ownership: std::sync::Arc<std::sync::atomic::AtomicBool>) { self.ownership = Some(ownership); }

    pub(crate) fn set_speech_grant(&mut self, grant: crate::aux_audio::SpeechOutputGrant) {
        self.speech_grant = Some(grant);
    }

    pub(crate) fn set_navigation_grant(&mut self, grant: crate::aux_audio::NavigationAudioGrant) {
        self.navigation_grant = Some(grant);
    }
    pub fn owns_audio(&self) -> bool {
        self.ownership.as_ref().map(|v| v.load(std::sync::atomic::Ordering::Acquire)).unwrap_or(true)
    }

    pub(crate) fn observe_media_tick(&mut self, generation: Option<u64>, missed: bool, dropped_media: bool) {
        let dropped_before_encoding = self.pt == 102 && self.aac_worker.as_ref()
            .is_some_and(|worker| worker.take_input_drop(generation));
        let expired_aac = self.expired_aac_fade_generation.take().is_some_and(|owner| generation == Some(owner)) ||
            dropped_before_encoding;
        let missed = missed || expired_aac;
        let dropped_media = dropped_media || expired_aac;
        if self.media_recovery_fade.is_none() && !dropped_media { return; }
        if !self.owns_audio() {
            self.clear_media_recovery_fade();
            return;
        }
        if self.media_recovery_fade.as_ref().is_some_and(|fade| fade.generation != generation) {
            self.clear_media_recovery_fade();
        }
        if let Some(fade) = &mut self.media_recovery_fade {
            let rearm_frames = self.sample_rate / 20; // 50 ms of on-time mixer ticks.
            if missed {
                fade.steady_frames = 0;
            } else {
                fade.steady_frames = (fade.steady_frames + SAMPLES_PER_PACKET as u32).min(rearm_frames);
                if fade.steady_frames == rearm_frames && fade.position >= fade.frames &&
                    fade.aac_delivery != AacFadeDelivery::Pending {
                    self.clear_media_recovery_fade();
                }
            }
            return;
        }
        if dropped_media && matches!(self.pt, 100 | 102) && self.opus.is_none() {
            self.media_recovery_fade = Some(MediaRecoveryFade {
                generation, frames: crate::audio_pacing::media_fade_frames(self.sample_rate), position: 0, steady_frames: 0,
                aac_delivery: AacFadeDelivery::Mixing,
            });
        }
    }

    pub(crate) fn media_recovery_fade(&mut self) -> Option<&mut MediaRecoveryFade> {
        self.media_recovery_fade.as_mut().filter(|fade| fade.position < fade.frames)
    }

    pub(crate) fn clear_media_recovery_fade(&mut self) {
        self.media_recovery_fade = None;
        self.expired_aac_fade_generation = None;
    }

    pub(crate) fn clear_aac_media_splice(&mut self) {
        self.rejected_aac_splice = None;
        if self.pt == 102 {
            self.clear_media_recovery_fade();
            if let Some(worker) = &self.aac_worker { worker.clear_splice(); }
        }
    }

    pub(crate) fn clear_pcm_splice_fade(&mut self) {
        self.pcm_splice_fade = None;
        if let Some(packet) = &mut self.pending_pcm { packet.splice = None; }
    }

    /// Local cut only. Keep the wire clock and any independent auxiliary streams.
    pub(crate) fn retire_local_media(&mut self, auxiliary_active: bool) {
        if self.uses_realtime_pcm() {
            self.clear_media_recovery_fade();
            self.clear_pcm_splice_fade();
            if let Some(packet) = self.pending_pcm.take() {
                // Unsent auxiliary samples are still at the head of the mixer FIFO.
                self.pcm_retry.discarded += 1;
                self.pcm_retry.finish(packet.diagnostic, "media_changed", None);
            }
        } else if self.uses_realtime_aac_worker() {
            self.clear_aac_media_splice();
            // An AU already carrying a prompt can't be unmixed. During a prompt
            // retire only music AUs, without relaxing an existing feedback floor.
            self.carlink_music_floor = auxiliary_active.then_some(self.aac_input_ts);
            if !auxiliary_active { self.retire_queued_media_aac(); }
            self.aac_worker.as_mut().unwrap().retire_partial_media(self.media_timestamp_floor);
        } else if self.uses_buffered_aac_worker() {
            // A prompt starting now says nothing about the previous batch.
            // Keep only already mixed prompts on receivers that inhibit FLUSH.
            let protect = auxiliary_active && !self.suppresses_buffered_player_flush();
            self.carlink_music_floor = protect.then_some(self.aac_input_ts);
            if protect {
                self.aac_worker.as_mut().unwrap().retire_partial_media(self.media_timestamp_floor);
            } else {
                self.retire_queued_media_aac();
            }
        }
    }

    pub(crate) fn invalidate_pcm_auxiliary_retry(&mut self) {
        if self.pending_pcm.as_ref().is_some_and(|packet| packet.auxiliary_samples != (0, 0)) {
            let packet = self.pending_pcm.take().unwrap();
            self.pcm_retry.discarded += 1;
            self.pcm_retry.finish(packet.diagnostic, "auxiliary_changed", None);
            self.restore_pcm_splice(packet.splice, self.rtp_ownership_generation());
        }
    }

    pub(crate) fn confirm_realtime_flush(&mut self, cut: crate::realtime_flush::Cut) {
        if self.realtime_flush_enabled && self.pacing_id == Some(cut.stream) &&
            self.rtp_ownership_generation() == Some(cut.grant) &&
            self.main_playback_generation == Some(cut.playback_generation) {
            self.realtime_flush_resync = Some(cut);
        }
    }

    pub(crate) fn take_realtime_flush(&mut self, playback: Option<u64>) -> Option<crate::realtime_flush::Cut> {
        self.realtime_flush_cut.take().filter(|cut| playback == Some(cut.playback_generation))
    }

    pub(crate) fn suppresses_buffered_player_flush(&self) -> bool {
        matches!(&self.transport, AudioTransport::Buffered(link) if link.suppresses_player_flush())
    }

    pub(crate) fn guard_first_buffered_record(&mut self, input: &Arc<crate::aux_audio::Input>, applied: Option<Instant>) {
        if let AudioTransport::Buffered(link) = &mut self.transport {
            link.guard_first_record(input, applied);
        }
    }

    pub(crate) fn retire_queued_media_aac(&mut self) {
        // Encoder output can already be queued while the receiver has no packets.
        if !matches!(self.pt, 102 | 103) || self.media_timestamp_floor == Some(self.aac_input_ts) { return; }
        let Some(worker) = &mut self.aac_worker else { return; };
        self.media_timestamp_floor = Some(self.aac_input_ts);
        self.aac_prompt_end = None;
        if self.pt == 103 {
            // A pre-cut partial AU would pull fresh PCM below the floor. Retire
            // it in worker FIFO order without moving the input or wire clocks.
            worker.retire_partial_media(self.media_timestamp_floor);
        }
    }

    pub(crate) fn aac_prompt_pending(&self) -> bool {
        self.aac_prompt_end.is_some_and(|(grant, _)|
            self.aac_worker.as_ref().and_then(|worker| worker.generation()) == Some(grant))
    }

    pub(crate) fn media_prefix(&self) -> Option<MediaPrefix> {
        let grant = self.rtp_ownership_generation()?;
        let (seq, ts) = match &self.transport {
            AudioTransport::Buffered(link) => link.last_record(grant)?,
            AudioTransport::Realtime(_) => {
                if !self.realtime_flush_enabled || self.packets == 0 { return None; }
                let last = self.rtp_position.as_ref()?.0.read(grant)?;
                (u32::from(self.seq), last.wrapping_add(self.samples_per_packet() as u32))
            }
        };
        Some(MediaPrefix { grant, seq, ts })
    }

    pub(crate) fn flush_media_boundary(&mut self, input: &Arc<crate::aux_audio::Input>,
        playback_generation: u64, at: Instant, auxiliary_active: bool) {
        // ID9's local-only cut retires unsent old-track AUs even during a prompt.
        // Other paths keep their existing prompt protection around remote flushes.
        if auxiliary_active && !self.suppresses_buffered_player_flush() { return; }
        self.retire_queued_media_aac();
        self.flush_wire_prefix(input, playback_generation, at, None);
    }

    pub(crate) fn flush_wire_prefix(&mut self, input: &Arc<crate::aux_audio::Input>,
        playback_generation: u64, at: Instant, prefix: Option<MediaPrefix>) {
        if !self.owns_audio() || at.elapsed() > crate::realtime_flush::MAX_QUEUE_AGE { return; }
        let Some(grant) = self.rtp_ownership_generation() else { return; };
        if prefix.is_some_and(|p| p.grant != grant) { return; }
        self.realtime_flush_cut = None;
        self.realtime_flush_resync = None;
        if let AudioTransport::Buffered(link) = &self.transport {
            link.flush_media_boundary(input, playback_generation, grant, at, prefix.map(|p| (p.seq, p.ts)));
        } else {
            let Some(stream) = self.pacing_id else { return; };
            let Some(point) = prefix.or_else(|| self.media_prefix()).filter(|p| p.grant == grant) else { return; };
            input.realtime_flush.send_replace(Some(crate::realtime_flush::Cut {
                stream, grant, playback_generation, playback_boundary: true,
                seq: point.seq as u16, ts: point.ts, issued: at,
            }));
            if prefix.is_none() {
                if let Some(observer) = &self.control_observer { observer.discard_previous_media(); }
            }
        }
    }
    pub fn blocked_samples(&self) -> u64 { self.blocked_samples }

    /// Retire elapsed source time without sending late packets. Sequence and AEAD nonce
    /// count transmitted attempts only; the sample clock advances across the discontinuity.
    /// Returns whether the wire timestamp moved immediately. Offloaded AAC
    /// keeps in-flight AUs on their original clock and moves only its input cursor.
    pub(crate) fn skip_source_frames(&mut self, source_frames: u64) -> bool {
        if source_frames == 0 { return false; }
        if self.aac_worker.is_some() {
            self.aac_input_ts = self.aac_input_ts.wrapping_add(source_frames as u32);
            return false;
        }
        // Independent Opus takes 48 kHz input. Main media takes mixer frames at its RTP rate.
        let frames = if self.opus.is_some() {
            (u128::from(source_frames) * u128::from(self.sample_rate) / 48_000) as u32
        } else { source_frames as u32 };
        self.ts = self.ts.wrapping_add(frames);
        self.marker_pending=true;
        // Retain the codec's partial frame. stop/create/start here
        // can itself miss the next deadline and repeatedly starve AAC before 1024 frames.
        // Expired PCM is retired in the mix queues; no elapsed ticks enter this encoder.
        true
    }

    // Input queues are always 48 kHz stereo. At 44.1 kHz a 352-sample packet
    // consumes 383 or 384 frames. Count by samples, even when skipping late ticks.
    pub(crate) fn aux_source_frames(&self, packets: u64) -> u64 {
        let phase = u128::from(self.navigation_pcm_phase.unwrap_or(0));
        ((phase + u128::from(packets) * self.samples_per_packet() as u128 * 48_000)
            / u128::from(self.sample_rate)) as u64
    }

    pub(crate) fn take_aux_frame(&self, queue: &mut VecDeque<i16>) -> Vec<i16> {
        if queue.is_empty() { return Vec::new(); }
        let count = (self.aux_source_frames(1) as usize * CHANNELS).min(queue.len());
        let lookahead = self.navigation_pcm_phase.is_some() && self.sample_rate != 48_000;
        let mut frame = Vec::with_capacity(count + if lookahead { CHANNELS } else { 0 });
        frame.extend(queue.drain(..count));
        if lookahead {
            // Interpolate across packet boundaries, without consuming the next frame twice.
            frame.extend(queue.iter().take(CHANNELS).copied());
        }
        frame
    }

    pub(crate) fn skip_aux_packets(&mut self, packets: u64) {
        let samples = packets * self.samples_per_packet() as u64;
        if let Some(phase) = &mut self.navigation_pcm_phase {
            *phase = ((u128::from(*phase) + u128::from(samples) * 48_000) % u128::from(self.sample_rate)) as u32;
        }
        self.skip_source_frames(if self.opus.is_some() { self.aux_source_frames(packets) } else { samples });
    }

    pub(crate) async fn send_aux_pcm(&mut self, frames: &mut Vec<i16>) -> std::io::Result<()> {
        if let Some(eld) = self.navigation_eld.as_mut() {
            let au = eld.encode(frames)?;
            self.send_payload(&au, crate::call_aac_eld::SAMPLES_PER_AU as u32, None).await
        } else if let Some(phase) = &mut self.navigation_pcm_phase {
            let stereo_sum = |index: usize| {
                let start = index * CHANNELS;
                frames.get(start..start + CHANNELS).map_or(0, |pair| i64::from(pair[0]) + i64::from(pair[1]))
            };
            let rate = self.sample_rate;
            let mut payload = [0; SAMPLES_PER_PACKET * 2];
            for sample in payload.chunks_exact_mut(2) {
                let index = (*phase / rate) as usize;
                let fraction = *phase % rate;
                let sum = if fraction == 0 {
                    stereo_sum(index) / 2
                } else {
                    (stereo_sum(index) * i64::from(rate - fraction) + stereo_sum(index + 1) * i64::from(fraction))
                        / (2 * i64::from(rate))
                };
                sample.copy_from_slice(&(sum as i16).to_be_bytes());
                *phase += 48_000;
            }
            *phase %= rate;
            self.send_payload(&payload, SAMPLES_PER_PACKET as u32, None).await
        } else if self.speech_pcm {
            let samples = self.samples_per_packet();
            // Each 24 kHz mono sample covers two stereo frames from the 48 kHz mixer.
            frames.resize(samples * 4, 0);
            let payload: Vec<u8> = frames.chunks_exact(4)
                .flat_map(|pair| ((pair.iter().copied().map(i32::from).sum::<i32>() / 4) as i16).to_be_bytes())
                .collect();
            self.send_payload(&payload, samples as u32, None).await
        } else {
            frames.resize(1920, 0);
            self.send_pcm(frames).await
        }
    }

    pub async fn send_pcm(&mut self, frames: &[i16]) -> std::io::Result<()> {
        self.send_pcm_for_generation(frames, self.buffered_loss_generation()).await
    }

    pub(crate) async fn send_call_audio(&mut self, payload: &[u8], frames: u32, loss_generation: u64,
        phone_endpoint: std::os::fd::RawFd) -> std::io::Result<Option<u16>> {
        let (before, sequence) = (self.packets, self.seq);
        self.send_payload_checked(payload, frames, Some(loss_generation), Some(phone_endpoint), None, None).await?;
        Ok((self.packets != before).then_some(sequence))
    }

    pub async fn send_pcm_for_generation(&mut self, frames: &[i16], expected_generation: Option<u64>) -> std::io::Result<()> {
        let rtp_generation = self.rtp_ownership_generation();
        self.send_pcm_recovering(frames, expected_generation, None, None, rtp_generation, None).await
    }

    // Only the paced main sender has a trustworthy boundary for the next new packet.
    #[cfg(test)]
    pub(crate) async fn send_main_tick(&mut self, frames: &[i16], generation: Option<u64>,
        recover_until: Option<Instant>, due: Instant, rtp_generation: Option<u64>) -> std::io::Result<()> {
        self.send_main_tick_with_recovery(frames, generation, recover_until, due, rtp_generation, None).await
    }

    pub(crate) fn uses_realtime_pcm(&self) -> bool { self.pt == 100 && self.opus.is_none() && !self.speech_pcm }

    pub(crate) fn uses_realtime_aac_worker(&self) -> bool { self.pt == 102 && self.aac_worker.is_some() }

    pub(crate) fn observe_main_playback(&mut self, playback: Option<u64>) {
        // Local AAC recovery needs the track boundary even without remote FLUSH.
        self.main_playback_generation = playback;
        if self.uses_realtime_aac_worker() {
            self.aac_levels.select_playback(playback, self.aac_input_ts);
        }
    }

    pub(crate) fn uses_buffered_aac_worker(&self) -> bool { self.pt == 103 && self.aac_worker.is_some() }

    pub(crate) fn enable_sent_pcm_levels(&mut self) {
        self.sent_pcm_levels = Some(Box::default());
    }

    pub(crate) fn take_sent_pcm_report(&mut self) -> Option<String> {
        let levels = self.sent_pcm_levels.as_mut()?.take_report()?;
        Some(format!("AUDIO-RTP-LEVEL: RTSP#{} stream={:?} type=100 rate={} {levels} stage=sent_pcm_before_encryption receiver_audio=unknown mono_ns={}",
            self.pacing_id.map_or(0, |id| id.rtsp), self.pacing_id.map(|id| id.stream_id),
            self.sample_rate, crate::timing::monotonic_nanos()))
    }

    pub(crate) fn take_aac_level_report(&mut self) -> Option<String> {
        if !self.uses_realtime_aac_worker() { return None; }
        let generation = self.aac_worker.as_ref()?.generation()?;
        Some(format!("AAC-LEVEL: RTSP#{} stream={:?} rate={} {} rtpPacketsTotal={} rtpPayloadBytesTotal={} stage=codec_input_and_compressed_output receiver_audio=unknown mono_ns={}",
            self.pacing_id.map_or(0, |id| id.rtsp), self.pacing_id.map(|id| id.stream_id), self.sample_rate,
            self.aac_levels.take_report(generation), self.packets, self.payload_bytes, crate::timing::monotonic_nanos()))
    }

    pub(crate) fn supports_main_recovery(&self) -> bool {
        self.uses_realtime_pcm() || self.uses_realtime_aac_worker()
    }

    fn resync_realtime_audio_from_feedback(&mut self, rtp_generation: Option<u64>) {
        let is_aac = self.uses_realtime_aac_worker();
        if (!self.uses_realtime_pcm() && !is_aac) || !self.owns_audio() { return; }
        let Some(generation) = rtp_generation else { return; };
        if self.last_feedback_resync_at.is_some_and(|at| at.elapsed() < Duration::from_secs(3)) { return; }
        let Some(reading) = self.rtp_position.as_ref().and_then(|(pos, _)| pos.receiver_reading(generation)) else { return; };
        if reading.mono_ns <= self.last_feedback_resync_sample_ns { return; }
        let now_ns = crate::timing::monotonic_nanos();
        let age_ns = now_ns.saturating_sub(reading.mono_ns);
        if age_ns > 2_000_000_000 { return; }
        let elapsed_frames = (age_ns as u128 * u128::from(self.sample_rate) / 1_000_000_000) as u32;
        let receiver_now = reading.sample.wrapping_add(elapsed_frames);
        let current_ts = if is_aac { self.aac_input_ts } else { self.ts };
        let ahead = current_ts.wrapping_sub(receiver_now) as i32;
        let lag_threshold = -(self.sample_rate as i32 / 10);
        if ahead >= lag_threshold { return; }
        let target_ts = receiver_now.wrapping_add(self.sample_rate / 2);
        if is_aac {
            self.aac_input_ts = target_ts;
            self.media_timestamp_floor = Some(target_ts);
        } else {
            self.ts = target_ts;
        }
        self.marker_pending = true;
        if self.nbt_synced_generation.is_some() {
            self.nbt_synced_generation = Some(generation.wrapping_sub(1));
        } else {
            self.feedback_resync_pending = true;
        }
        self.last_feedback_resync_sample_ns = reading.mono_ns;
        self.last_feedback_resync_at = Some(Instant::now());
        crate::emit_log(&format!(
            "AUDIO-RESYNC: receiver sampleTime ahead of RTP type={} (ahead={ahead} frames, receiver_now={receiver_now}); jumping ts {current_ts} -> {target_ts}",
            self.pt
        ));
    }

    pub(crate) async fn send_main_tick_with_recovery(&mut self, frames: &[i16], generation: Option<u64>,
        recover_until: Option<Instant>, due: Instant, rtp_generation: Option<u64>,
        mix: Option<MainAudioMix<'_>>) -> std::io::Result<()> {
        self.resync_realtime_audio_from_feedback(rtp_generation);
        // The mixer has already advanced missed slots. Each frame presented here
        // consumes source time even if the grant is lost before the UDP syscall or
        // AAC admission. For AAC the wire clock follows the actual encoded AU.
        if self.nbt_synced_generation.is_some() {
            let source_ts = if self.uses_realtime_aac_worker() { self.aac_input_ts } else { self.ts };
            let next_ts = source_ts.wrapping_add((frames.len() / CHANNELS) as u32);
            let result = self.send_main_tick_inner(frames, generation, recover_until, due, rtp_generation, mix).await;
            if self.uses_realtime_aac_worker() { self.aac_input_ts = next_ts; } else { self.ts = next_ts; }
            return result;
        }
        self.send_main_tick_inner(frames, generation, recover_until, due, rtp_generation, mix).await
    }

    async fn send_main_tick_inner(&mut self, frames: &[i16], generation: Option<u64>,
        recover_until: Option<Instant>, due: Instant, rtp_generation: Option<u64>,
        mut mix: Option<MainAudioMix<'_>>) -> std::io::Result<()> {
        if !self.uses_realtime_pcm() {
            return self.send_pcm_recovering(frames, generation, recover_until, Some(due), rtp_generation, mix).await;
        }
        let previous = self.pending_pcm.take();
        self.pcm_splice_fade = self.pcm_splice_fade.filter(|fade| fade.generation == rtp_generation);
        let period = crate::audio_pacing::period(self.sample_rate);
        let now = Instant::now();
        let retry_already_closed = previous.as_ref().is_some_and(|old|
            now >= old.expires || (due + period).saturating_duration_since(now) <= Duration::from_millis(1));
        if retry_already_closed {
            // The previous datagram cannot get a retry. Fade the next live media
            // before attempting it, while keeping the live write first.
            self.restore_pcm_splice(previous.as_ref().and_then(|old| old.splice), rtp_generation);
        }
        self.pcm_tick_signal_packets = 0;
        self.pcm_tick_due = Some(due);
        let before = self.packets;
        let initial_drops = self.congestion_drops;
        let auxiliary_is_current = previous.as_ref().is_none_or(|packet| {
            let (navigation, speech) = packet.auxiliary_samples;
            if (navigation, speech) == (0, 0) { return true; }
            self.with_pcm_retry_ownership(packet.ownership_generation, || Ok(())).is_ok() &&
                mix.as_ref().is_some_and(|mix| {
                    let available = mix.auxiliary_samples(usize::MAX);
                    available.0 >= navigation && available.1 >= speech
                })
        });
        let reserve_auxiliary = auxiliary_is_current && !retry_already_closed &&
            previous.as_ref().is_some_and(|packet| packet.auxiliary_samples != (0, 0));
        let result = self.send_pcm_recovering_mixed(frames, generation, recover_until, None, rtp_generation,
            mix.as_mut(), reserve_auxiliary).await;
        self.pcm_tick_due = None;
        if let Some(old) = previous {
            let splice = old.splice;
            let mut delivered = false;
            let now = Instant::now();
            if !auxiliary_is_current {
                self.pcm_retry.discarded += 1;
                self.pcm_retry.finish(old.diagnostic, "auxiliary_changed", None);
            } else if now >= old.expires {
                self.pcm_retry.expired += 1;
                self.pcm_retry.finish(old.diagnostic, "expired", None);
            } else if self.pending_pcm.is_some() {
                self.pcm_retry.replaced += 1;
                self.pcm_retry.finish(old.diagnostic, "replaced", None);
            } else if let Some(reason) = self.pcm_discard_reason(result.is_err(), initial_drops, before) {
                self.pcm_retry.discarded += 1;
                self.pcm_retry.finish(old.diagnostic, reason, None);
            } else if let AudioTransport::Realtime(socket) = &self.transport {
                let write = self.with_pcm_retry_ownership(old.ownership_generation, || {
                    // A handover may have held the watch lock while this tick was running.
                    let now = Instant::now();
                    if now >= old.expires { return Err("expired"); }
                    if (due + period).saturating_duration_since(now) <= Duration::from_millis(1) { return Err("no_slack"); }
                    Ok(socket2::SockRef::from(socket).send_with_flags(&old.wire, libc::MSG_DONTWAIT))
                });
                match write {
                    Err(reason) => {
                        match reason {
                            "expired" => self.pcm_retry.expired += 1,
                            "no_slack" => self.pcm_retry.no_slack += 1,
                            _ => self.pcm_retry.discarded += 1,
                        }
                        self.pcm_retry.finish(old.diagnostic, reason, None);
                    }
                    Ok(Ok(_)) => {
                        delivered = true;
                        if let Some(mix) = &mut mix { mix.consume_auxiliary(old.auxiliary_samples); }
                        if let (Some(window), Some(levels)) = (&mut self.sent_pcm_levels, old.levels) {
                            window.record(old.ownership_generation, *levels);
                        }
                        self.pcm_retry.sent += 1;
                        self.pcm_retry.finish(old.diagnostic, "retry_sent", None);
                        self.packets += 1;
                        self.pcm_tick_signal_packets += u64::from(old.has_signal);
                        self.payload_bytes += old.payload_bytes as u64;
                        if let (Some(observer), Some(gen)) = (&self.control_observer, old.cache_generation) {
                            observer.remember_sent(old.seq, gen, old.wire);
                        }
                    }
                    Ok(Err(e)) => {
                        self.pcm_retry.failed += 1;
                        self.pcm_retry.last_errno = e.raw_os_error();
                        self.pcm_retry.finish(old.diagnostic, "retry_failed", e.raw_os_error());
                    }
                }
            }
            if !delivered && !retry_already_closed {
                self.restore_pcm_splice(splice, rtp_generation);
            }
        }
        result
    }

    fn restore_pcm_splice(&mut self, splice: Option<PcmSpliceFade>, generation: Option<u64>) {
        if let Some(splice) = splice.filter(|fade| fade.generation == generation && self.owns_audio()) {
            self.pcm_splice_fade = Some(PcmSpliceFade { position: 0, ..splice });
        }
    }

    fn pcm_discard_reason(&self, new_error: bool, initial_drops: u64, before: u64) -> Option<&'static str> {
        if new_error { return Some("new_write_error"); }
        if self.congestion_drops != initial_drops { return Some("new_write_congested"); }
        if self.packets == before { return Some("no_new_packet"); }
        None
    }

    fn retry_live_pcm(&self, socket: &UdpSocket, generation: Option<u64>, due: Instant, wire: &[u8]) -> Option<std::io::Result<usize>> {
        use std::os::fd::AsRawFd;
        // Wait outside the ownership lock on the dedicated pump only. Reserve
        // at least 1 ms for the next slot and recheck after a late wake.
        let cutoff = due + crate::audio_pacing::period(self.sample_rate) - Duration::from_millis(1);
        let budget = cutoff.saturating_duration_since(Instant::now()).as_millis().min(2);
        if budget == 0 { return None; }
        let mut fd = libc::pollfd { fd: socket.as_raw_fd(), events: libc::POLLOUT, revents: 0 };
        if unsafe { libc::poll(&mut fd, 1, budget as i32) } <= 0 || fd.revents != libc::POLLOUT { return None; }
        self.with_pcm_retry_ownership(generation, || {
            if Instant::now() >= cutoff { return Err("no_slack"); }
            Ok(match &self.data_refusals {
                Some(refusals) => refusals.send(socket, wire, generation),
                None => socket2::SockRef::from(socket).send_with_flags(wire, libc::MSG_DONTWAIT),
            })
        }).ok()
    }

    fn with_pcm_retry_ownership<T>(&self, generation: Option<u64>, write: impl FnOnce() -> Result<T, &'static str>) -> Result<T, &'static str> {
        let guard = self.pcm_ownership.as_ref().map(|rx| rx.borrow());
        if !self.owns_audio() { return Err("ownership_lost"); }
        if guard.as_ref().is_some_and(|state| !state.owned || generation != Some(state.losses)) {
            return Err("ownership_changed");
        }
        let result = write();
        drop(guard);
        result
    }

    pub(crate) fn tick_signal_packets(&self, mixed: &[i16], written: u64) -> u64 {
        if self.pt == 100 && self.opus.is_none() { return self.pcm_tick_signal_packets; }
        if mixed.iter().any(|s| *s != 0) { written } else { 0 }
    }

    pub(crate) async fn send_pcm_recovering(&mut self, frames: &[i16], expected_generation: Option<u64>,
        recover_until: Option<Instant>, current_due: Option<Instant>, rtp_generation: Option<u64>,
        mut mix: Option<MainAudioMix<'_>>) -> std::io::Result<()> {
        self.send_pcm_recovering_mixed(frames, expected_generation, recover_until, current_due, rtp_generation,
            mix.as_mut(), false).await
    }

    async fn send_pcm_recovering_mixed(&mut self, frames: &[i16], expected_generation: Option<u64>,
        recover_until: Option<Instant>, current_due: Option<Instant>, rtp_generation: Option<u64>,
        mut mix: Option<&mut MainAudioMix<'_>>, auxiliary_reserved: bool) -> std::io::Result<()> {
        let mut fresh = true;
        if let AudioTransport::Buffered(link) = &mut self.transport {
            let generation = link.generation().ok_or_else(buffered::closed)?;
            if link.encoder_generation_changed(generation) {
                self.aac.take();
                self.aac_needs_reset = true;
            }
            fresh = expected_generation == Some(generation);
        }
        if !fresh || !self.owns_audio() {
            self.blocked_samples = self.blocked_samples.saturating_add(frames.len() as u64);
            self.marker_pending = true;
            if self.is_aac() { self.aac.take(); self.aac_needs_reset = true; }
            if let Some(encoder)=self.opus.as_mut() { encoder.reset()?; }
            return Ok(());
        }
        if self.aac_worker.is_some() {
            #[cfg(test)]
            if let Some(handover) = self.before_aac_worker_admission.take() { handover(); }
            let admitted = self.pump_encoded_aac(frames, expected_generation, recover_until, current_due,
                rtp_generation, mix.as_deref_mut()).await?;
            if admitted {
                if let Some(mix) = &mut mix { mix.consume(frames.len().min(SAMPLES_PER_PACKET * CHANNELS)); }
            }
            return Ok(());
        }
        if let Some(encoder)=self.opus.as_mut() {
            let sample_frames=encoder.samples_per_packet() as u32;
            let encoded=encoder.encode(frames)?;
            for payload in encoded { self.send_payload(&payload, sample_frames, rtp_generation).await?; }
        } else if self.is_aac() {
            if self.aac_needs_reset {
                self.aac_needs_reset = false;
                self.aac = Some(if matches!(self.pt, 102 | 103) { crate::aac::AacEncoder::realtime(self.sample_rate)? }
                    else { crate::aac::AacEncoder::at_rate(self.sample_rate)? });
            }
            let encoder = self.aac.as_mut().ok_or_else(|| std::io::Error::other("AAC encoder stopped"))?;
            let started = self.io_costs.as_ref().map(|_| crate::timing::monotonic_nanos());
            let encoded = encoder.encode(frames);
            if let (Some(costs), Some(started)) = (&mut self.io_costs, started) {
                costs.aac.observe(crate::audio_pacing::StageSpan::since(started));
            }
            let encoded = match encoded { Ok(frames) => frames, Err(error) => { self.aac.take(); return Err(error); } };
            for payload in encoded {
                if !self.write_aac_frame(&payload, expected_generation, rtp_generation).await? { break; }
            }
        } else {
            let step = crate::audio_pacing::period(self.sample_rate);
            let current_due = self.pcm_tick_due;
            let chunks = frames.chunks_exact(SAMPLES_PER_PACKET * CHANNELS);
            let recovered = chunks.len().saturating_sub(1);
            let fade_frames = crate::audio_pacing::media_fade_frames(self.sample_rate) as usize;
            let mut gap = false;
            for (index, chunk) in chunks.enumerate() {
                let frame_offset = index * SAMPLES_PER_PACKET;
                let splice_gains = mix.as_ref().and_then(|mix| mix.media_splice_gains.get(frame_offset..))
                    .unwrap_or_default();
                let splice_gains = &splice_gains[..splice_gains.len().min(SAMPLES_PER_PACKET)];
                let expired_splice = self.pending_pcm.as_mut().filter(|packet| Instant::now() >= packet.expires)
                    .and_then(|packet| packet.splice.take());
                self.restore_pcm_splice(expired_splice, rtp_generation);
                let carried = self.pcm_splice_fade;
                let packet_splice = (splice_gains.iter().any(|&gain| gain < 1.0) ||
                    carried.is_some() && !splice_gains.is_empty())
                    .then_some(PcmSpliceFade { generation: rtp_generation, position: 0 });
                let due = current_due.map(|due| due - step * recovered.saturating_sub(index) as u32);
                let deadline = recover_until.filter(|_| index < recovered).map(|first| first + step * index as u32);
                if deadline.is_none_or(|at| Instant::now() < at) && gap {
                    if let Some(due) = due.filter(|_| self.scheduled_main_clock) {
                        let _ = self.send_main_gap_sync(due, rtp_generation).await;
                    }
                    gap = false;
                }
                if deadline.is_some_and(|at| Instant::now() >= at) {
                    self.retire_pcm_recovery(rtp_generation, mix.is_some());
                    self.restore_pcm_splice(packet_splice, rtp_generation);
                    gap = true;
                    continue;
                }
                self.pcm_tick_due = due;
                // Keep the prefix in the mixer until the saved wire packet is delivered.
                // While it can still retry, a newer datagram carries media only.
                let use_auxiliary = !auxiliary_reserved && !self.pending_pcm.as_ref().is_some_and(|packet|
                    packet.auxiliary_samples != (0, 0) && Instant::now() < packet.expires);
                let auxiliary_samples = if use_auxiliary {
                    mix.as_ref().map_or((0, 0), |mix| mix.auxiliary_samples(chunk.len()))
                } else { (0, 0) };
                let offset = (index * SAMPLES_PER_PACKET) as u64;
                self.pcm_packet_capture_nanos = self.main_pcm_capture_nanos.map(|ns| ns + offset * 1_000_000_000 / u64::from(self.sample_rate));
                let mut packet_levels = self.sent_pcm_levels.as_ref().map(|_| crate::audio_levels::PcmPacketLevels::default());
                let mut payload = Vec::with_capacity(chunk.len() * 2);
                let fade_position = self.media_recovery_fade.as_ref().map(|fade| fade.position);
                if let Some(mix) = &mut mix {
                    let mut fade = self.media_recovery_fade();
                    for (frame, media) in chunk.chunks_exact(CHANNELS).enumerate() {
                        let gain = splice_gains.get(frame).map_or(mix.media_gain, |&splice_gain| {
                            let recovery_gain = fade.as_deref_mut().map_or(1.0, MediaRecoveryFade::gain);
                            let carried_gain = carried.map(|fade| fade.position + frame).filter(|&position| position < fade_frames)
                                .map_or(1.0, |position| crate::audio_pacing::media_fade_gain(position, fade_frames));
                            mix.media_gain * recovery_gain.min(splice_gain).min(carried_gain)
                        });
                        for (lane, &media) in media.iter().enumerate() {
                            if let Some((levels, ready_media_frames)) = &mut mix.navigation_levels {
                                if index * SAMPLES_PER_PACKET + frame < *ready_media_frames {
                                    levels.observe(media, gain);
                                }
                            }
                            if let Some(levels) = &mut packet_levels {
                                levels.media_after_gain.observe([mix_media_sample(media, 0, gain)]);
                            }
                            let auxiliary = if use_auxiliary { mix.sample(frame * CHANNELS + lane) } else { 0 };
                            payload.extend_from_slice(&mix_media_sample(media, auxiliary, gain).to_be_bytes());
                        }
                    }
                } else {
                    for sample in chunk { payload.extend_from_slice(&sample.to_be_bytes()); }
                }
                let (packets, sequence) = (self.packets, self.seq);
                let replaced_splice = self.pending_pcm.as_ref().and_then(|packet| packet.splice);
                let result = self.send_payload_checked(&payload, SAMPLES_PER_PACKET as u32, rtp_generation, None, deadline, None).await;
                if matches!(result, Ok(false)) {
                    if let Some((fade, position)) = self.media_recovery_fade.as_mut().zip(fade_position) {
                        fade.position = position;
                    }
                    self.retire_pcm_recovery(rtp_generation, mix.is_some());
                    self.restore_pcm_splice(packet_splice, rtp_generation);
                    gap = true;
                    continue;
                }
                if let Some(levels) = &mut packet_levels {
                    // Read the exact big-endian payload, including clipping and any speech.
                    // With pre-mixed input we cannot attribute components separately.
                    levels.payload.observe(payload.chunks_exact(2).map(|b| i16::from_be_bytes([b[0], b[1]])));
                    if let Some(mix) = &mix {
                        levels.tts.observe(mix.navigation.iter().take(auxiliary_samples.0).copied());
                    }
                }
                let saved = if let Some(packet) = self.pending_pcm.as_mut().filter(|packet| packet.seq == sequence) {
                    packet.levels = packet_levels.take().map(Box::new);
                    packet.splice = packet_splice;
                    packet.auxiliary_samples = auxiliary_samples;
                    true
                } else { false };
                let sent = self.packets != packets;
                if sent {
                    if let (Some(window), Some(levels)) = (&mut self.sent_pcm_levels, packet_levels) {
                        window.record(rtp_generation, levels);
                    }
                }
                if let Some(mix) = &mut mix {
                    if sent { mix.consume_auxiliary(auxiliary_samples); }
                }
                if sent || saved {
                    self.pcm_splice_fade = carried.and_then(|mut fade| {
                        fade.position += splice_gains.len();
                        (fade.position < fade_frames).then_some(fade)
                    });
                } else {
                    self.restore_pcm_splice(packet_splice, rtp_generation);
                }
                if saved {
                    self.restore_pcm_splice(replaced_splice, rtp_generation);
                }
                result?;
            }
        }
        Ok(())
    }

    fn retire_pcm_recovery(&mut self, generation: Option<u64>, mixed_media: bool) {
        self.expired_pcm_frames += SAMPLES_PER_PACKET as u64;
        self.skip_source_frames(SAMPLES_PER_PACKET as u64);
        if mixed_media {
            self.observe_media_tick(generation, true, true);
        }
    }

    fn retire_aac_output(&mut self, timing: aac_worker::AacTiming, generation: u64) {
        self.expired_aac_frames += crate::aac::FRAMES as u64;
        if self.pt == 102 {
            // Attribute each AU to the binding deadline, even if both have passed.
            let recovery = timing.recover_until.is_some() && timing.deadline() == timing.recover_until;
            self.aac_levels.expired_au(generation, recovery);
            if timing.playback_generation == self.main_playback_generation {
                self.expired_aac_fade_generation = Some(generation);
            }
            self.retry_aac_output_fade(timing);
        }
    }

    fn retry_aac_output_fade(&self, timing: aac_worker::AacTiming) {
        if let Some((worker, tag)) = self.aac_worker.as_ref().zip(timing.media_fade) {
            worker.retry_splice(tag, self.main_playback_generation);
        }
    }

    async fn pump_encoded_aac(&mut self, frames: &[i16], expected_generation: Option<u64>,
        recover_until: Option<Instant>, current_due: Option<Instant>, rtp_generation: Option<u64>,
        mix: Option<&mut MainAudioMix<'_>>) -> std::io::Result<bool> {
        let Some(generation) = self.aac_worker.as_ref().unwrap().generation() else { return Ok(false); };
        // A take/return between mixing and worker admission must not relabel old PCM.
        // Once submitted, the worker also checks the original generation on both sides of encoding.
        let track_ownership = self.rtp_position.is_some();
        if track_ownership && rtp_generation != Some(generation) {
            self.blocked_samples = self.blocked_samples.saturating_add(frames.len() as u64);
            self.aac_input_ts = self.aac_input_ts.wrapping_add((frames.len() / CHANNELS) as u32);
            return Ok(false);
        }
        let scope = (generation, self.main_playback_generation);
        let retry_rejected = self.rejected_aac_splice == Some(scope);
        // Output draining can fail before this input reaches the worker.
        if self.pt == 102 {
            let marked = mix.as_ref().is_some_and(|mix| mix.media_splice_gains.contains(&0.0));
            self.rejected_aac_splice = (retry_rejected || marked).then_some(scope);
        }
        let drain_limit = self.aac_worker.as_ref().unwrap().queue_capacity();
        for _ in 0..drain_limit {
            if matches!(&self.transport, AudioTransport::Buffered(link) if link.media_boundary_pending()) { break; }
            let Some(output) = self.aac_worker.as_ref().unwrap().try_output()? else { break; };
            if output.generation != generation { continue; }
            if self.aac_worker.as_ref().unwrap().generation() != Some(generation) { return Ok(false); }
            if let Some(observation) = output.observation {
                // Only the first AU owns this call's span. A batch may span two reporting windows.
                if let Some(costs) = self.io_costs.as_mut() {
                    observation.recovery.observe_spans(output.encode_span, |span| { costs.aac.observe(span); });
                }
                self.aac_levels.observe(generation, observation, output.encode_span.duration_ns());
            }
            if let Some(payload) = output.payload? {
                let prepared_generation = output.timing.and_then(|timing| timing.rtp_generation);
                if track_ownership && prepared_generation != Some(generation) { continue; }
                if let Some(floor) = self.media_timestamp_floor {
                    let Some(timing) = output.timing else { continue; };
                    if (timing.ts.wrapping_sub(floor) as i32) < 0 {
                        // Feedback can advance the floor past an encoded splice before it
                        // reaches UDP. The worker retries only the current grant, track and epoch.
                        if self.pt == 102 { self.retry_aac_output_fade(timing); }
                        continue;
                    }
                    self.media_timestamp_floor = None;
                }
                if let Some(floor) = self.carlink_music_floor {
                    let Some(timing) = output.timing else { continue; };
                    if (timing.ts.wrapping_sub(floor) as i32) >= 0 {
                        self.carlink_music_floor = None;
                    } else if timing.auxiliary == aac_worker::AuxiliaryPcm::None {
                        continue;
                    }
                }
                let mut flush = None;
                let mut flush_resync = false;
                if let Some(timing) = output.timing {
                    let now = Instant::now();
                    if timing.deadline().is_some_and(|deadline| now >= deadline) {
                        self.retire_aac_output(timing, generation);
                        continue;
                    }
                    if self.realtime_flush_enabled &&
                        timing.playback_generation == self.main_playback_generation &&
                        prepared_generation.and_then(|generation| self.rtp_position.as_ref()?.0.read(generation))
                            .is_some_and(|last| crate::realtime_flush::severe_gap(
                                last.wrapping_add(crate::aac::FRAMES as u32), timing.ts, self.sample_rate)) {
                        flush = self.pacing_id.zip(prepared_generation).zip(timing.playback_generation)
                            .map(|((stream, grant), playback_generation)| crate::realtime_flush::Cut {
                                stream, grant, playback_generation, playback_boundary: false, seq: self.seq, ts: timing.ts, issued: now,
                            });
                    }
                    flush_resync = self.realtime_flush_resync.is_some_and(|cut| {
                        let playback = Some(cut.playback_generation);
                        prepared_generation == Some(cut.grant) && timing.playback_generation == playback &&
                            self.main_playback_generation == playback
                    });
                    if timing.ts != self.ts || flush_resync {
                        self.ts = timing.ts;
                        self.marker_pending = true;
                        if self.pt == 102 {
                            let nanos = timing.schedule.map_or_else(crate::timing::monotonic_nanos, |schedule| schedule.nanos);
                            let _ = self.send_sync_with_frames(self.ts, nanos, self.samples_per_packet() as u32, prepared_generation).await;
                        }
                    }
                }
                let packets = self.packets;
                if self.aac_worker.as_ref().unwrap().generation() != Some(generation) { return Ok(false); }
                let written = if let Some(timing) = output.timing.filter(|_| self.pt == 102) {
                    let result = self.send_payload_checked(&payload, crate::aac::FRAMES as u32,
                        prepared_generation, None, timing.deadline(), timing.schedule.map(|schedule| schedule.nanos)).await;
                    if matches!(result, Ok(false)) {
                        self.retire_aac_output(timing, generation);
                        continue;
                    }
                    result
                } else {
                    self.write_aac_frame(&payload, expected_generation, prepared_generation).await
                };
                if self.pt==102 && self.packets!=packets {
                    if let Some(probe) = &mut self.aac_selfcheck {
                        let schedule = output.timing.and_then(|timing| timing.schedule);
                        probe.offer_scheduled(generation, &payload, schedule.map(|s| s.nanos),
                            schedule.and_then(|s| s.navigation_probe));
                    }
                }
                if let Some(timing) = output.timing.filter(|_| self.pt == 102) {
                    if packets == self.packets {
                        self.retry_aac_output_fade(timing);
                    } else if timing.media_fade.is_some_and(|tag| self.aac_worker.as_ref().unwrap()
                        .is_current_fade(tag, self.main_playback_generation)) {
                        if let Some(fade) = self.media_recovery_fade.as_mut().filter(|fade| fade.aac_delivery == AacFadeDelivery::Pending) {
                            fade.aac_delivery = AacFadeDelivery::Sent;
                        }
                    }
                }
                if !written? { return Ok(false); }
                if self.aac_prompt_end.is_some_and(|(grant, end)|
                    grant != generation || (self.ts.wrapping_sub(end) as i32) >= 0) {
                    self.aac_prompt_end = None;
                }
                if packets != self.packets {
                    if flush_resync { self.realtime_flush_resync = None; }
                    self.realtime_flush_cut = flush;
                    if let Some(timing) = output.timing {
                        if let Some(schedule) = timing.schedule {
                            self.main_audio_anchor = Some(MainAudioAnchor { rtp: timing.ts, nanos: schedule.nanos,
                                capture_nanos: schedule.capture_nanos, generation: prepared_generation });
                        }
                    }
                }
                // At most one realtime AU per mixer tick even if MediaCodec
                // returns a batch. The buffered TCP stream can drain the batch.
                if self.pt == 102 { break; }
            }
        }
        if frames.is_empty() { return Ok(false); }
        // The mixer tick preceded the output drain. If it just retired an AU,
        // arm the splice before this tick's live PCM is submitted to the worker.
        if self.pt == 102 && mix.is_some() && rtp_generation == Some(generation) &&
            self.expired_aac_fade_generation == Some(generation) {
            self.observe_media_tick(rtp_generation, true, true);
        }
        let frames_count = (frames.len() / CHANNELS) as u32;
        let mut auxiliary = if self.pt == 103 && self.main_buffered_prompt {
            aac_worker::AuxiliaryPcm::Premixed
        } else { aac_worker::AuxiliaryPcm::None };
        let mut prompt_frames = if self.pt == 103 && self.main_buffered_prompt { frames_count } else { 0 };
        let mut carries_recovery_fade = false;
        let worker_mix = mix.map(|mix| {
            let current_start = frames.len().saturating_sub(SAMPLES_PER_PACKET * CHANNELS);
            let mut prompts = mix.gateway_prompts;
            if !prompts.is_empty() || !mix.navigation.is_empty() || mix.speech.as_ref().is_some_and(|speech| !speech.is_empty()) {
                auxiliary = if frames[current_start..].iter().any(|&sample| sample != 0) {
                    aac_worker::AuxiliaryPcm::Mixed
                } else { aac_worker::AuxiliaryPcm::Only };
            }
            let recovery_fade = self.media_recovery_fade.as_ref().filter(|fade| fade.position < fade.frames &&
                fade.aac_delivery == AacFadeDelivery::Mixing);
            let frames = frames.chunks_exact(CHANNELS).enumerate().map(|(index, samples)| {
                // The gateway can interleave music and TTS_DATA on MEDIA.
                // Keep speech in the worker's auxiliary lane so retiring the
                // old song still removes the adjacent music in the same AU.
                while prompts.first().is_some_and(|span| index >= span.end) { prompts = &prompts[1..]; }
                let gateway = prompts.first().is_some_and(|span| index >= span.start);
                let mut voice = (index * CHANNELS).checked_sub(current_start).map_or([0; CHANNELS], |sample|
                    std::array::from_fn(|lane| mix.sample(sample + lane)));
                if gateway {
                    for (value, &sample) in voice.iter_mut().zip(samples) {
                        *value += (sample as f32 * mix.media_gain) as i32;
                    }
                }
                if voice != [0; CHANNELS] { prompt_frames = index as u32 + 1; }
                if gateway {
                    return aac_worker::MediaFrame { gain: Some(0.0), auxiliary: voice, ..Default::default() };
                }
                let ingress_gain = mix.media_splice_gains.get(index).copied();
                let has_media = ingress_gain.is_some() || samples.iter().any(|&sample| sample != 0);
                // The worker starts the curve on the PCM that reaches a live AU.
                let splice = ingress_gain == Some(0.0);
                let retry = index == 0 && has_media && retry_rejected;
                let recovery = index == 0 && has_media && recovery_fade.is_some();
                carries_recovery_fade |= recovery;
                if let Some((levels, ready_media_frames)) = &mut mix.navigation_levels {
                    if index < *ready_media_frames {
                        let requested_recovery_gain = recovery_fade.filter(|fade| index < fade.frames as usize).map_or(1.0, |fade|
                            crate::audio_pacing::media_fade_gain(index, fade.frames as usize));
                        let gain = mix.media_gain * requested_recovery_gain.min(ingress_gain.unwrap_or(1.0));
                        for &sample in samples { levels.observe(sample, gain); }
                    }
                }
                aac_worker::MediaFrame {
                    gain: has_media.then_some(mix.media_gain),
                    ingress_fade: ingress_gain,
                    auxiliary: voice,
                    splice: splice || retry || recovery,
                }
            }).collect();
            aac_worker::MediaMix { frames, epoch: self.aac_worker.as_ref().unwrap().fade_epoch() }
        });
        let submitted_splice = worker_mix.as_ref().is_some_and(|mix| mix.frames.iter().any(|frame| frame.splice));
        let timing = aac_worker::AacTiming {
            ts: self.aac_input_ts,
            recover_until: if self.pt == 102 { recover_until } else { None },
            // Queue age is separate from the existing catch-up block deadline.
            live_until: (self.pt == 102).then(|| current_due.unwrap_or_else(Instant::now) + Duration::from_millis(100)),
            schedule: current_due.filter(|_| self.pt == 102 &&
                (self.scheduled_main_clock || self.nbt_synced_generation.is_some())).map(|due| {
                let blocks = if recover_until.is_some() {
                    aac_worker::recovered_blocks(frames.len())
                } else { 0 };
                let first = due - crate::audio_pacing::period(self.sample_rate) * blocks as u32;
                let mut schedule = SampleSchedule::new(first, self.sample_rate, self.main_pcm_capture_nanos);
                schedule.navigation_probe = self.main_aac_probe;
                schedule
            }),
            rtp_generation,
            playback_generation: self.main_playback_generation,
            auxiliary,
            media_fade: None,
        };
        let accepted = self.aac_worker.as_ref().unwrap().submit_mixed(generation, frames, timing, worker_mix)?;
        if self.pt == 102 {
            if accepted && submitted_splice { self.rejected_aac_splice = None; }
            if accepted && carries_recovery_fade {
                let fade = self.media_recovery_fade.as_mut().unwrap();
                fade.position = fade.frames;
                fade.aac_delivery = AacFadeDelivery::Pending;
            }
        }
        if accepted && prompt_frames != 0 {
            self.aac_prompt_end = Some((generation, self.aac_input_ts.wrapping_add(prompt_frames)));
        }
        self.aac_input_ts = self.aac_input_ts.wrapping_add(frames_count);
        if !accepted {
            self.aac_queue_dropped_frames = self.aac_queue_dropped_frames.saturating_add(u64::from(frames_count));
            if self.pt == 102 { self.expired_aac_fade_generation = Some(generation); }
        }
        Ok(accepted)
    }

    async fn write_aac_frame(&mut self, payload: &[u8], expected_generation: Option<u64>,
        rtp_generation: Option<u64>) -> std::io::Result<bool> {
        if let AudioTransport::Buffered(link) = &mut self.transport {
            let generation = expected_generation.ok_or_else(buffered::closed)?;
            if self.rtp_position.is_some() && rtp_generation != Some(generation) { return Ok(false); }
            if link.send(&self.key, payload, self.ts, self.sample_rate, generation).await? {
                self.record_media_rtp(rtp_generation, self.ts);
            } else if link.generation() != Some(generation) {
                self.aac.take();
                self.aac_needs_reset = true;
                return Ok(false);
            }
            // Priming can suppress a packet. The AU still occupies source time.
            self.ts = self.ts.wrapping_add(crate::aac::FRAMES as u32);
        } else {
            self.send_payload(payload, crate::aac::FRAMES as u32, rtp_generation).await?;
        }
        Ok(true)
    }

    async fn send_payload(&mut self, payload: &[u8], sample_frames: u32, rtp_generation: Option<u64>) -> std::io::Result<()> {
        self.send_payload_checked(payload, sample_frames, rtp_generation, None, None, None).await.map(|_| ())
    }

    // `Ok(false)` means the deadline expired before the UDP write attempt.
    async fn send_payload_checked(&mut self, payload: &[u8], sample_frames: u32, rtp_generation: Option<u64>,
        phone_endpoint: Option<std::os::fd::RawFd>, deadline: Option<Instant>, sample_nanos: Option<u64>) -> std::io::Result<bool> {
        let ownership_generation = self.pcm_tick_due.and_then(|_| self.pcm_ownership.as_ref().map(|rx| rx.borrow().losses));
        // Recheck ownership after encoding; a resource handover may occur concurrently.
        if !self.owns_audio() {
            self.marker_pending = true;
            if self.pt == 102 { self.aac.take(); self.aac_needs_reset = true; }
            if let Some(encoder)=self.opus.as_mut() { encoder.reset()?; }
            return Ok(true);
        }
        let nbt_resume = self.nbt_synced_generation.zip(rtp_generation).is_some_and(|(synced, current)| synced != current);
        let feedback_resync = self.feedback_resync_pending;
        let immediate_sync = nbt_resume || feedback_resync;
        let mut header = [0u8; RTP_HEADER_LEN];
        header[0] = 0x80;
        header[1] = (self.pt & 0x7f) | if self.marker_pending || immediate_sync { 0x80 } else { 0 };
        header[2..4].copy_from_slice(&self.seq.to_be_bytes());
        header[4..8].copy_from_slice(&self.ts.to_be_bytes());
        let rtp = RtpHeader { marker: header[1] & 0x80 != 0, seq: self.seq, rtp_ts: self.ts };
        let wire = seal_audio_rtp(&self.key, self.nonce, &header, payload);
        // Attempt the first nonblocking write without waiting for Tokio readiness.
        let AudioTransport::Realtime(udp) = &self.transport else {
            return Err(std::io::Error::other("UDP payload on a buffered stream"));
        };
        let generation = self.resume_trace.as_ref().map(AudioResumeTrace::generation);
        let resend_generation = self.control_observer.as_ref().and_then(|observer| observer.generation());
        #[cfg(test)]
        if let Some(before) = self.before_rtp_write.take() { before(); }
        let started = self.io_costs.as_ref().map(|_| crate::timing::monotonic_nanos());
        let mut resume_sync = None;
        let mut sent = {
            // Publish take/return and authorize this actual syscall under the same watch lock.
            let ownership = self.rtp_position.as_ref().map(|(_, rx)| rx.borrow());
            if !self.owns_audio() || ownership.as_ref().is_some_and(|state|
                !state.owned || rtp_generation != Some(state.losses)) {
                self.marker_pending = true;
                return Ok(true);
            }
            if let Some(phone_endpoint) = phone_endpoint {
                crate::call_audio::check_phone_endpoint(phone_endpoint)
                    .map_err(|reason| std::io::Error::new(std::io::ErrorKind::BrokenPipe, reason))?;
            }
            // The mixer or encoder may have met the deadline before waiting on ownership
            // or sealing RTP. Expiration here must not consume a sequence or AEAD nonce.
            if deadline.is_some_and(|at| Instant::now() >= at) { return Ok(false); }
            if immediate_sync {
                // Use the first current PCM packet or encoded AU as the new anchor.
                // The grant stays locked through both datagrams, so a stale packet
                // cannot announce a new anchor after another take or return.
                if let Some(sync) = &self.sync {
                    let nanos = sample_nanos.or_else(|| self.pcm_tick_due.map(crate::timing::monotonic_at))
                        .unwrap_or_else(crate::timing::monotonic_nanos);
                    let packet = build_sync_packet_for_frames(self.sync_count == 0, rtp.rtp_ts, nanos, sample_frames);
                    resume_sync = Some(socket2::SockRef::from(sync).send_with_flags(&packet, libc::MSG_DONTWAIT));
                }
            }
            let write = || match &self.data_refusals {
                Some(refusals) => refusals.send(udp, &wire, rtp_generation),
                None => socket2::SockRef::from(udp).send_with_flags(&wire, libc::MSG_DONTWAIT),
            };
            if let Some(grant) = &self.navigation_grant {
                let Some(result) = grant.while_valid(write) else {
                    self.marker_pending = true;
                    return Ok(true);
                };
                result
            } else if let Some(grant) = &self.speech_grant {
                let Some(result) = grant.while_valid(write) else { return Ok(true); };
                result
            } else { write() }
        };
        // Only live main PCM can spend this slot's slack. A catch-up burst,
        // NBT resume, phone or auxiliary packet must not delay the current tick.
        if let Some(due) = self.pcm_tick_due.filter(|_| deadline.is_none() && !nbt_resume &&
            self.pcm_ownership.is_some() && ownership_generation == rtp_generation &&
            phone_endpoint.is_none() && self.navigation_grant.is_none() &&
            sent.as_ref().is_err_and(|e| e.kind() == std::io::ErrorKind::WouldBlock || e.raw_os_error() == Some(libc::ENOBUFS))) {
            self.pcm_retry.live_blocked += 1;
            if let Some(retry) = self.retry_live_pcm(udp, ownership_generation, due, &wire) {
                if retry.as_ref().is_ok_and(|n| *n == wire.len()) { self.pcm_retry.live_recovered += 1; }
                sent = retry;
            }
        }
        // A rejected generation never reaches the kernel. Consume the nonce only
        // on an actual attempt, even if that attempt reports a send error.
        self.nonce = self.nonce.wrapping_add(1);
        self.seq = self.seq.wrapping_add(1);
        self.ts = self.ts.wrapping_add(sample_frames);
        if let Some(result) = &resume_sync {
            if let Some(d4) = &mut self.d4 { d4.written(result, SYNC_PACKET_LEN); }
            if result.is_ok() { self.sync_count = self.sync_count.saturating_add(1); }
        }
        if sent.as_ref().is_ok_and(|bytes| *bytes == wire.len()) {
            self.record_media_rtp(rtp_generation, rtp.rtp_ts);
            if self.uses_realtime_aac_worker() {
                if let Some(generation) = rtp_generation {
                    self.aac_levels.rtp_written(generation, rtp.rtp_ts);
                }
            }
            if feedback_resync && resume_sync.as_ref().is_none_or(|result| result.is_ok()) {
                self.feedback_resync_pending = false;
            }
            if nbt_resume && resume_sync.as_ref().is_none_or(|result| result.is_ok()) {
                self.nbt_synced_generation = rtp_generation;
                crate::emit_log(&format!("AUDIO-RESUME: NBT retained={:?} type={} generation={rtp_generation:?} rate={} rtp={} sync={}",
                    self.pacing_id.map(|stream| stream.stream_id), self.pt, self.sample_rate, rtp.rtp_ts,
                    resume_sync.is_some()));
            }
            if let Some(due) = self.pcm_tick_due.filter(|_| self.scheduled_main_clock || self.nbt_synced_generation.is_some()) {
                self.main_audio_anchor = Some(MainAudioAnchor { rtp: rtp.rtp_ts,
                    nanos: crate::timing::monotonic_at(due), capture_nanos: self.pcm_packet_capture_nanos, generation: rtp_generation });
            }
        }
        if let Some(due) = self.pcm_tick_due {
            self.pcm_retry.new_writes += 1;
            self.pcm_retry.max_new_delay_us = self.pcm_retry.max_new_delay_us.max(due.elapsed().as_micros());
        }
        if let (Some(costs), Some(started)) = (&mut self.io_costs, started) {
            costs.udp.observe(crate::audio_pacing::StageSpan::since(started));
        }
        if let Err(error) = sent {
            if error.kind() == std::io::ErrorKind::WouldBlock || error.raw_os_error() == Some(libc::ENOBUFS) {
                self.congestion_drops = self.congestion_drops.saturating_add(1);
                let mono_ns = crate::timing::monotonic_nanos();
                self.udp_drop_window.record(&error, mono_ns);
                // A failed first packet lacks a matching delivered resume anchor.
                if let Some(due) = self.pcm_tick_due.filter(|_| !nbt_resume) {
                    let expires = due + crate::audio_pacing::period(self.sample_rate) * 2;
                    let fresh = Instant::now() < expires;
                    let diagnostic = self.pcm_retry.sample(rtp, mono_ns, error.raw_os_error());
                    if fresh {
                        let pending = PendingPcm { levels: None, wire, has_signal: payload.iter().any(|b| *b != 0), seq: rtp.seq, diagnostic, payload_bytes: payload.len(), expires,
                            ownership_generation, cache_generation: resend_generation, splice: None, auxiliary_samples: (0, 0) };
                        if let Some(old) = self.pending_pcm.replace(pending) {
                            self.pcm_retry.replaced += 1;
                            self.pcm_retry.finish(old.diagnostic, "replaced", None);
                        }
                        self.pcm_retry.saved += 1;
                    } else {
                        self.pcm_retry.expired += 1;
                        self.pcm_retry.finish(diagnostic, "expired", None);
                    }
                }
                return Ok(true);
            }
            if self.pcm_tick_due.is_some() {
                let diagnostic = self.pcm_retry.sample(rtp, crate::timing::monotonic_nanos(), error.raw_os_error());
                self.pcm_retry.finish(diagnostic, "non_retryable_error", None);
            }
            return Err(error);
        }
        self.payload_bytes = self.payload_bytes.saturating_add(payload.len() as u64);
        if self.pcm_tick_due.is_some() && payload.iter().any(|b| *b != 0) {
            self.pcm_tick_signal_packets += 1;
        }
        if let (Some(observer), Some(generation)) = (&self.control_observer, resend_generation) {
            observer.remember_sent(rtp.seq, generation, wire);
        }
        if self.packets == 0 && self.pt == 102 {
            crate::emit_log(&format!("AUDIO: first AAC RTP type=102 SPF=1024 raw_bytes={}", payload.len()));
        }
        self.packets = self.packets.wrapping_add(1);
        self.marker_pending = false;
        if let (Some(trace), Some(generation)) = (&mut self.resume_trace, generation) {
            trace.observe_unborrow(generation, self.sync.is_some());
            trace.rtp_written(rtp);
        }
        Ok(true)
    }

    /// 发送 RTP↔NTP 同步包（调用方每秒调用一次；sync 套接字未配置时静默跳过）。
    ///
    /// `rtp_ts`：期望锚定的当前 RTP 时间戳；`ntp_nanos`：单调时钟纳秒——与
    /// TimingServer 应答给车机的是同一时间基，否则车机算出的锚点会整体偏移。
    pub async fn send_sync(&mut self, rtp_ts: u32, ntp_nanos: u64) -> std::io::Result<()> {
        self.send_sync_with_frames(rtp_ts, ntp_nanos, self.samples_per_packet() as u32, self.rtp_ownership().map(|state| state.losses)).await
    }

    pub(crate) async fn send_call_sync(&mut self, ntp_nanos: u64, frames: u32) -> std::io::Result<()> {
        self.send_sync_with_frames(self.ts, ntp_nanos, frames, self.rtp_ownership().map(|state| state.losses)).await
    }

    async fn send_sync_with_frames(&mut self, rtp_ts: u32, ntp_nanos: u64, frames: u32, rtp_generation: Option<u64>) -> std::io::Result<()> {
        #[cfg(test)]
        if let Some(before) = self.before_sync_write.take() { before(); }
        // D4 and RTP must authorize the original prepared grant under the same
        // ownership lock. A take/return cannot relabel an older sample schedule.
        let owner = self.rtp_position.as_ref().map(|(_, owner)| owner.borrow());
        // Ordinary periodic D4 may keep a borrowed stream's clock alive.
        // Prepared media still carries its original owned generation, so it
        // cannot cross either take or return. Preserve NBT's stricter resume rule.
        if owner.as_ref().is_some_and(|state| rtp_generation != Some(state.losses)
            || self.nbt_synced_generation.is_some_and(|synced| !state.owned || synced != state.losses)) {
            return Ok(());
        }
        // Classify an in-flight write by the generation sampled before the send.
        let generation = self.resume_trace.as_ref().map(AudioResumeTrace::generation);
        let Some(sync) = self.sync.as_ref() else {
            if let (Some(trace), Some(generation)) = (&mut self.resume_trace, generation) {
                trace.observe_unborrow(generation, false);
            }
            return Ok(()); // 车机没下发 controlPort（旧车机）：只发音频
        };
        let packet = build_sync_packet_for_frames(self.sync_count == 0, rtp_ts, ntp_nanos, frames);
        // Sync shares the audio pump with media. A full socket must not stall the next tick.
        let write = || match &self.sync_refusals {
            Some(refusals) => {
                let owned_generation = owner.as_ref().filter(|state| state.owned).map(|state| state.losses);
                refusals.send(sync, &packet, owned_generation)
            }
            None => socket2::SockRef::from(sync).send_with_flags(&packet, libc::MSG_DONTWAIT),
        };
        let result = if let Some(grant) = &self.navigation_grant {
            let Some(result) = grant.while_valid(write) else { return Ok(()); };
            result
        } else if let Some(grant) = &self.speech_grant {
            let Some(result) = grant.while_valid(write) else { return Ok(()); };
            result
        } else { write() };
        drop(owner);
        if let (Some((position, _)), Some(generation)) = (&self.rtp_position, rtp_generation) {
            if let Some(mut slot) = position.box_sync.get().and_then(|sync| sync.try_lock()) {
                *slot = Some(crate::audio_diagnostics::BoxSync { generation, rtp: rtp_ts, ntp_ns: ntp_nanos,
                    sent: result.as_ref().is_ok_and(|n| *n == packet.len()) });
            }
        }
        if let Some(d4) = &mut self.d4 { d4.written(&result, packet.len()); }
        if let (Some(trace), Some(generation)) = (&mut self.resume_trace, generation) {
            trace.observe_unborrow(generation, true);
            trace.sync_result(SyncHeader { ordinal: self.sync_count, rtp_ts, ntp_nanos }, &result);
        }
        result?;
        self.sync_count = self.sync_count.saturating_add(1);
        Ok(())
    }

    /// 便捷版：用内部当前 RTP 时间戳发同步包（引擎每秒调用）。
    pub async fn send_sync_now(&mut self, ntp_nanos: u64) -> std::io::Result<()> {
        let ts = self.ts;
        self.send_sync(ts, ntp_nanos).await
    }

    pub(crate) fn main_audio_anchor(&self) -> Option<MainAudioAnchor> {
        self.main_audio_anchor.filter(|anchor| self.owns_audio() && anchor.generation == self.rtp_ownership_generation())
    }

    pub(crate) async fn send_main_gap_sync(&mut self, due: Instant, rtp_generation: Option<u64>) -> std::io::Result<()> {
        if self.scheduled_main_clock && !self.owns_audio() { return Ok(()); }
        let nanos = if self.scheduled_main_clock { crate::timing::monotonic_at(due) } else { crate::timing::monotonic_nanos() };
        self.send_sync_with_frames(self.ts, nanos, self.samples_per_packet() as u32, rtp_generation).await
    }

    pub(crate) async fn send_main_periodic_sync(&mut self) -> std::io::Result<()> {
        if self.scheduled_main_clock && !self.owns_audio() { return Ok(()); }
        let now = crate::timing::monotonic_nanos();
        match self.main_audio_anchor() {
            Some(anchor) if now.saturating_sub(anchor.nanos) <= 1_000_000_000 => self.send_sync_with_frames(anchor.rtp, anchor.nanos, self.samples_per_packet() as u32, anchor.generation).await,
            Some(_) => Ok(()),
            None => self.send_sync_now(now).await,
        }
    }

    /// 已发送音频包数（对外统计）。
    pub fn packets_sent(&self) -> u64 {
        match &self.transport {
            AudioTransport::Buffered(link) => link.written,
            AudioTransport::Realtime(_) => self.packets,
        }
    }

    pub(crate) fn next_rtp_timestamp(&self) -> u32 { self.ts }
}

#[cfg(test)]
mod opus_output_tests {
    use super::*;
    use std::sync::{Arc,atomic::{AtomicBool,Ordering}};
    #[tokio::test]
    async fn navigation_pcm_downmix_resampling_and_skips_keep_the_declared_rtp_clock() {
        for rate in [48_000u32, 44_100] {
            let receiver = UdpSocket::bind("127.0.0.1:0").await.unwrap();
            let data = UdpSocket::bind("127.0.0.1:0").await.unwrap();
            data.connect(receiver.local_addr().unwrap()).await.unwrap();
            let key = [3; 32];
            let mut output = AudioOut::new(data, None, key, 101);
            output.install_navigation_pcm(rate);
            assert_eq!(output.codec_name(), "PCM");
            assert_eq!(output.samples_per_packet(), 352);
            assert_eq!(output.sample_rate(), rate);
            let mut queue = (0i16..5000).flat_map(|n| [n - 1000, n + 1000]).collect::<VecDeque<_>>();
            for (seq, slot) in [(0, 0), (1, 1), (2, 2), (3, 6)] {
                if slot == 6 {
                    queue.drain(..output.aux_source_frames(3) as usize * 2);
                    output.skip_aux_packets(3);
                }
                let mut frame = output.take_aux_frame(&mut queue);
                output.send_aux_pcm(&mut frame).await.unwrap();
                let mut packet = [0; 1024];
                let n = tokio::time::timeout(Duration::from_secs(1), receiver.recv(&mut packet)).await.unwrap().unwrap();
                assert_eq!(packet[1] & 127, 101);
                assert_eq!(packet[1] >> 7, u8::from(slot == 0 || slot == 6));
                assert_eq!(u32::from_be_bytes(packet[4..8].try_into().unwrap()), slot * 352);
                let plain = crate::crypto::chacha_open(&key, &nonce64(seq), &packet[12..n-8], &packet[4..12]).unwrap();
                assert_eq!(plain.len(), 704);
                for (index, sample) in plain.chunks_exact(2).enumerate() {
                    let expected = (slot * 352 + index as u32) * 48_000 / rate;
                    assert_eq!(i16::from_be_bytes(sample.try_into().unwrap()), expected as i16);
                }
                assert_eq!(queue.len() / 2, 5000 - ((slot + 1) * 352 * 48_000 / rate) as usize);
            }
            let remaining = 147 - 7;
            assert_eq!(5000 - queue.len() / 2 + output.aux_source_frames(remaining) as usize,
                147 * 352 * 48_000 / rate as usize);
            output.skip_aux_packets(remaining);
            assert_eq!(output.next_rtp_timestamp(), 147 * 352);
            assert_eq!(output.navigation_pcm_phase, Some(0));
        }
    }

    #[tokio::test]
    async fn opus_rtp_uses_negotiated_rate_spf_payload_type_aead_and_sync() {
        for (rate,frames,pt) in [(24000,480,100),(48000,960,101)] {
            let receiver=UdpSocket::bind("127.0.0.1:0").await.unwrap();
            let data=UdpSocket::bind("127.0.0.1:0").await.unwrap();data.connect(receiver.local_addr().unwrap()).await.unwrap();
            let sync_receiver=UdpSocket::bind("127.0.0.1:0").await.unwrap();
            let sync=UdpSocket::bind("127.0.0.1:0").await.unwrap();sync.connect(sync_receiver.local_addr().unwrap()).await.unwrap();
            let key=[9;32];let mut out=AudioOut::new_opus(data,Some(sync),key,rate,frames,pt).unwrap();
            assert_eq!(out.codec_name(),"OPUS");assert_eq!(out.sample_rate(),rate);assert_eq!(out.samples_per_packet(),frames);
            out.send_pcm(&[1000,1000].repeat(1920)).await.unwrap();
            let mut packet=[0;4096];
            for index in 0..2 {
                let n=tokio::time::timeout(std::time::Duration::from_secs(1),receiver.recv(&mut packet)).await.unwrap().unwrap();
                assert_eq!(packet[1]&127,pt);assert_eq!(packet[1]&128,if index==0 {128}else{0});
                assert_eq!(u16::from_be_bytes(packet[2..4].try_into().unwrap()),index as u16);
                assert_eq!(u32::from_be_bytes(packet[4..8].try_into().unwrap()),index*frames as u32);
                assert_eq!(&packet[8..12],&[0;4]);assert_eq!(&packet[n-8..n],&u64::from(index).to_le_bytes());
                let plain=crate::crypto::chacha_open(&key,&nonce64(u64::from(index)),&packet[12..n-8],&packet[4..12]).unwrap();
                assert_eq!(unsafe{audiopus_sys::opus_packet_get_nb_samples(plain.as_ptr(),plain.len() as i32,rate as i32)},frames as i32);
                assert_eq!(unsafe{audiopus_sys::opus_packet_get_nb_channels(plain.as_ptr())},1);
            }
            assert_eq!(out.packets_sent(),2);
            out.send_sync_now(1_000_000_000).await.unwrap();
            let n=sync_receiver.recv(&mut packet).await.unwrap();assert_eq!(n,20);
            assert_eq!(&packet[..4], &[0x90, 0xd4, 0, 4]);
            assert_eq!(u32::from_be_bytes(packet[4..8].try_into().unwrap()),frames as u32*2);
            assert_eq!(u32::from_be_bytes(packet[16..20].try_into().unwrap()),frames as u32*3);
            out.send_sync_now(2_000_000_000).await.unwrap();
            assert_eq!(sync_receiver.recv(&mut packet).await.unwrap(),20);
            assert_eq!(&packet[..4], &[0x80, 0xd4, 0, 4]);
        }
    }
    #[tokio::test]
    async fn opus_resource_loss_discards_buffered_audio_without_reusing_nonce() {
        let receiver=UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let data=UdpSocket::bind("127.0.0.1:0").await.unwrap();data.connect(receiver.local_addr().unwrap()).await.unwrap();
        let mut out=AudioOut::new_opus(data,None,[3;32],24000,480,100).unwrap();
        let owned=Arc::new(AtomicBool::new(true));out.set_ownership(owned.clone());
        out.send_pcm(&[10000,10000].repeat(960)).await.unwrap();
        let mut packet=[0;4096];receiver.recv(&mut packet).await.unwrap();
        out.send_pcm(&[10000,10000].repeat(600)).await.unwrap();
        owned.store(false,Ordering::Release);out.send_pcm(&[10000,10000].repeat(352)).await.unwrap();
        owned.store(true,Ordering::Release);out.skip_source_frames(960);
        out.send_pcm(&[0;1920]).await.unwrap();
        let n=receiver.recv(&mut packet).await.unwrap();
        assert_eq!(&packet[n-8..n],&1u64.to_le_bytes());assert_eq!(packet[1]&128,128);
        assert_eq!(u32::from_be_bytes(packet[4..8].try_into().unwrap()),960);
        let actual=crate::crypto::chacha_open(&[3;32],&nonce64(1),&packet[12..n-8],&packet[4..12]).unwrap();
        let expected=crate::opus_encode::OpusEncoder::new(24000,480).unwrap().encode(&[0;1920]).unwrap();
        assert_eq!(actual,expected[0]);assert_eq!(out.packets_sent(),2);
    }
}

pub(crate) fn seal_audio_rtp(key: &[u8;32], nonce: u64, header: &[u8; RTP_HEADER_LEN], payload: &[u8]) -> Vec<u8> {
    let sealed = chacha_seal(key, &nonce64(nonce), payload, &header[4..12]);
    let mut wire = Vec::with_capacity(RTP_HEADER_LEN + sealed.len() + NONCE_TAIL_LEN);
    wire.extend_from_slice(header);
    wire.extend_from_slice(&sealed);
    wire.extend_from_slice(&nonce.to_le_bytes());
    wire
}

/// R14G17 RTCPTimeAnnouncePacket marks the first successful send.
/// The RTCP length counts 32-bit words minus one, followed by the RTP/NTP anchors.
pub(crate) fn build_sync_packet_for_frames(first: bool, rtp_ts: u32, ntp_nanos: u64, sample_frames: u32) -> Vec<u8> {
    let mut packet = vec![0u8; SYNC_PACKET_LEN];
    packet[0] = if first { 0x90 } else { 0x80 };
    packet[1] = 0xD4;
    packet[2..4].copy_from_slice(&((SYNC_PACKET_LEN / 4 - 1) as u16).to_be_bytes());
    packet[4..8].copy_from_slice(&rtp_ts.to_be_bytes());
    packet[8..16].copy_from_slice(&ntp_be(ntp_nanos));
    let next = rtp_ts.wrapping_add(sample_frames);
    packet[16..20].copy_from_slice(&next.to_be_bytes());
    packet
}

impl Drop for AudioOut {
    fn drop(&mut self) {
        if let Some(old) = self.pending_pcm.take() {
            self.pcm_retry.discarded += 1;
            self.pcm_retry.finish(old.diagnostic, "stream_retired", None);
        }
        if let Some(report) = self.take_pcm_retry_report() { crate::emit_log(&report); }
        if let Some(report) = self.take_udp_drop_report() {
            crate::emit_log(&report);
        }
    }
}

#[cfg(test)]
mod ownership_tests {
    use super::*;

    async fn nbt_media(rate: u32, kind: u8) -> (AudioOut, UdpSocket, UdpSocket,
        crate::buffered_ownership::BufferedOwnership, Arc<AtomicBool>) {
        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let data = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        data.connect(peer.local_addr().unwrap()).await.unwrap();
        let control = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let sync = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        sync.connect(control.local_addr().unwrap()).await.unwrap();
        let owner = crate::buffered_ownership::BufferedOwnership::default();
        let gate = Arc::new(AtomicBool::new(false));
        owner.publish_with_gate(&gate, true);
        let mut sender = AudioOut::new(data, Some(sync), [7; 32], kind);
        sender.sample_rate = rate;
        sender.set_ownership(gate.clone());
        sender.observe_main_stream(9, 23, 0, Instant::now(), &owner, None);
        if kind == 102 { sender.echo_pcm_through_aac_worker(&owner); }
        sender.enable_nbt_media_resume();
        (sender, peer, control, owner, gate)
    }

    async fn receive(socket: &UdpSocket) -> Vec<u8> {
        let mut packet = vec![0; 8192];
        let n = tokio::time::timeout(Duration::from_secs(1), socket.recv(&mut packet)).await.unwrap().unwrap();
        packet.truncate(n);
        packet
    }

    fn assert_nbt_resume(packet: &[u8], sync: &[u8], sample: u32, frames: u32, seq: u16, due: Instant) {
        assert_eq!(packet[1] & 0x80, 0x80);
        assert_eq!(&packet[2..4], &seq.to_be_bytes());
        assert_eq!(&packet[4..8], &sample.to_be_bytes());
        assert_eq!(&packet[packet.len()-8..], &u64::from(seq).to_le_bytes());
        assert_eq!(sync[1], 0xd4);
        assert_eq!(&sync[4..8], &sample.to_be_bytes());
        let actual_ntp = u64::from_be_bytes(sync[8..16].try_into().unwrap());
        let expected_ntp = u64::from_be_bytes(ntp_be(crate::timing::monotonic_at(due)));
        // Converting an Instant samples both local clocks, with a small syscall skew.
        assert!(actual_ntp.abs_diff(expected_ntp) < (1u64 << 32) / 1_000);
        assert_eq!(&sync[16..20], &sample.wrapping_add(frames).to_be_bytes());
    }

    #[tokio::test]
    async fn nbt_quick_take_and_return_resyncs_only_the_current_generation() {
        let (mut sender, peer, control, owner, gate) = nbt_media(48_000, 100).await;
        let pcm = [1; SAMPLES_PER_PACKET * CHANNELS];
        let frames = SAMPLES_PER_PACKET as u32;
        sender.send_main_tick(&pcm, Some(0), None, Instant::now(), Some(0)).await.unwrap();
        assert_eq!(&receive(&peer).await[2..4], &0u16.to_be_bytes());
        // The actual write loses its grant without any mixer tick observing borrowed state.
        let handover = owner.clone();
        let handover_gate = gate.clone();
        sender.before_rtp_write = Some(Box::new(move || {
            handover.publish_with_gate(&handover_gate, false);
            handover.publish_with_gate(&handover_gate, true);
        }));
        sender.send_main_tick(&pcm, Some(0), None, Instant::now(), Some(0)).await.unwrap();
        assert_eq!(sender.packets_sent(), 1);
        assert_eq!(sender.sync_count, 0);
        assert_eq!(sender.ts, frames * 2);
        let due = Instant::now() - Duration::from_millis(20);
        sender.send_main_periodic_sync().await.unwrap();
        sender.send_main_tick(&pcm, Some(1), None, due, Some(1)).await.unwrap();
        assert_nbt_resume(&receive(&peer).await, &receive(&control).await, frames * 2, frames, 1, due);
        sender.send_main_tick(&pcm, Some(1), None, Instant::now(), Some(1)).await.unwrap();
        assert_eq!(receive(&peer).await[1] & 0x80, 0);
        assert_eq!(sender.sync_count, 1);
        assert_eq!(sender.pacing_id.unwrap().stream_id, 23);
    }

    #[tokio::test]
    async fn nbt_long_borrow_advances_negotiated_clock_without_writing_packets() {
        for rate in [44_100, 48_000] {
            let (mut sender, peer, control, owner, gate) = nbt_media(rate, 100).await;
            let pcm = [1; SAMPLES_PER_PACKET * CHANNELS];
            let frames = SAMPLES_PER_PACKET as u32;
            let started = Instant::now();
            sender.send_main_tick(&pcm, Some(0), None, started, Some(0)).await.unwrap();
            receive(&peer).await;
            owner.publish_with_gate(&gate, false);
            sender.ts = u32::MAX - frames;
            let original_sample = sender.ts;
            let elapsed = Duration::from_secs(31);
            let skipped = crate::audio_pacing::missed_source_frames(started.into(), (started + elapsed).into(), rate);
            sender.skip_source_frames(skipped);
            sender.send_main_tick(&pcm, Some(1), None, started + elapsed, None).await.unwrap();
            sender.send_main_periodic_sync().await.unwrap();
            assert_eq!((sender.seq, sender.nonce, sender.packets_sent(), sender.sync_count), (1, 1, 1, 0));
            assert!((skipped + u64::from(frames)).abs_diff(u64::from(rate) * 31) <= u64::from(frames));
            let expected = original_sample.wrapping_add(skipped as u32).wrapping_add(frames);
            assert_eq!(sender.ts, expected);
            owner.publish_with_gate(&gate, true);
            let due = started + elapsed + crate::audio_pacing::period(rate);
            sender.send_main_tick(&pcm, Some(1), None, due, Some(1)).await.unwrap();
            assert_nbt_resume(&receive(&peer).await, &receive(&control).await, expected, frames, 1, due);
        }
    }

    #[cfg(target_os = "android")]
    #[tokio::test]
    async fn new_track_retires_queued_aac_before_first_packet() {
        let input = Arc::new(crate::aux_audio::Input::default());
        for (buffered, auxiliary_active, local_only, expected_floor) in [
            (false, false, false, true), (true, false, false, true),
            (true, true, false, false), (true, true, true, true),
        ] {
            let (mut sender, _peer, _rtcp, ownership, _gate) = nbt_media(48_000, 102).await;
            let _buffered_peer = if buffered {
                let (control, _, control_peer) = control_pair_with_player_flush_policy(48_000, local_only).await;
                let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
                let data = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
                let (data_peer, _) = listener.accept().await.unwrap();
                let mut transport = buffered::BufferedTransport::new(data, control, 100_000);
                // A navigation prompt can overlap a cut after the first record is already on the wire.
                transport.written = u64::from(auxiliary_active);
                sender.transport = AudioTransport::Buffered(transport);
                sender.pt = 103;
                Some((data_peer, control_peer))
            } else { None };
            sender.realtime_flush_enabled = true;
            let old = vec![11; crate::aac::FRAMES * CHANNELS];
            let due = Instant::now();
            let grant = ownership.subscribe().borrow().losses;
            sender.send_main_tick(&old, Some(grant), None, due, Some(grant)).await.unwrap();
            assert_eq!(sender.packets_sent(), u64::from(auxiliary_active));
            let at = Instant::now();
            let generation = input.playback_boundary(at).unwrap();
            sender.flush_media_boundary(&input, generation, at, auxiliary_active);
            assert_eq!(sender.media_timestamp_floor, expected_floor.then_some(crate::aac::FRAMES as u32));
        }
    }

    #[tokio::test]
    async fn buffered_cut_retires_the_incomplete_au_before_it_can_consume_the_new_track() {
        for (id9, prompt, remote, old_prompt) in [
            (false, false, true, false), (true, true, true, true), (false, true, true, true),
            (false, false, false, false), (true, true, false, true), (false, true, false, true),
            (false, true, true, false), (false, true, false, false),
        ] {
            let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let data = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let (_peer, _) = listener.accept().await.unwrap();
            let (control, channel, _rtsp) =
                buffered::tests::control_pair_with_player_flush_policy(48_000, id9).await;
            let transport = buffered::BufferedTransport::new(data, control, 100_000);
            let mut sender = AudioOut::with_transport(AudioTransport::Buffered(transport), None, [7; 32], 103);
            sender.echo_pcm_through_aac_worker(&channel.buffered_ownership);
            let input = Arc::new(crate::aux_audio::Input::default());
            sender.main_buffered_prompt = old_prompt;
            let previous = mix_media_sample(111, if old_prompt { 700 } else { 0 }, 1.0);
            sender.send_pcm(&[previous; SAMPLES_PER_PACKET * CHANNELS]).await.unwrap();
            let at = Instant::now();
            let generation = input.playback_boundary(at).unwrap();
            if remote { sender.flush_media_boundary(&input, generation, at, prompt); }
            sender.retire_local_media(prompt);
            sender.main_buffered_prompt = false;
            let mut next = [222; crate::aac::FRAMES * CHANNELS];
            next[..CHANNELS].fill(333);
            sender.send_pcm(&next).await.unwrap();
            let (ts, pcm) = tokio::time::timeout(Duration::from_secs(2), async {
                loop {
                    if let Some(output) = sender.aac_worker.as_ref().unwrap().try_output().unwrap() {
                        if let Some(pcm) = output.payload.unwrap() {
                            break (output.timing.unwrap().ts, pcm);
                        }
                    }
                    tokio::task::yield_now().await;
                }
            }).await.unwrap();
            // The first prompt may arrive while old music is half encoded.
            // Protect only samples that actually carried a buffered prompt.
            let protect = prompt && !id9;
            let retained = if protect && old_prompt { SAMPLES_PER_PACKET } else { 0 };
            assert_eq!(ts, (SAMPLES_PER_PACKET - retained) as u32);
            assert_eq!(sender.media_timestamp_floor, (!protect).then_some(ts));
            assert_eq!(sender.carlink_music_floor, protect.then_some(SAMPLES_PER_PACKET as u32));
            assert!(pcm[..retained * CHANNELS * 2].chunks_exact(2).all(|s| s == previous.to_be_bytes()));
            let first = &pcm[retained * CHANNELS * 2..][..CHANNELS * 2];
            assert!(first.chunks_exact(2).all(|s| s == 333i16.to_be_bytes()));
            assert_eq!(sender.aac_input_ts, (SAMPLES_PER_PACKET + crate::aac::FRAMES) as u32);
        }
    }

    #[tokio::test]
    async fn carlink_boundary_discards_pending_pcm_but_keeps_unsent_navigation_on_the_original_clock() {
        use std::os::fd::OwnedFd;
        use std::os::unix::net::UnixDatagram;
        let (tx, rx) = UnixDatagram::pair().unwrap();
        tx.set_nonblocking(true).unwrap();
        rx.set_nonblocking(true).unwrap();
        let mut wire = [0; 2048];
        while tx.send(&wire).is_ok() {}
        let fd: OwnedFd = tx.into();
        let mut sender = AudioOut::new_pcm(UdpSocket::from_std(fd.into()).unwrap(), None, [7; 32], 48_000);
        let mut navigation = VecDeque::from([700; SAMPLES_PER_PACKET * CHANNELS]);
        let due = Instant::now() + Duration::from_secs(1);
        for value in [1000, 2000] {
            sender.send_main_tick_with_recovery(&[value; SAMPLES_PER_PACKET * CHANNELS], None, None, due, None,
                Some(MainAudioMix { navigation: &mut navigation, speech: None, media_gain: 1.0,
                    gateway_prompts: &[], media_splice_gains: &[1.0; SAMPLES_PER_PACKET], navigation_levels: None })).await.unwrap();
            if value == 1000 {
                assert!(sender.pending_pcm.is_some());
                sender.retire_local_media(true);
                while rx.recv(&mut wire).is_ok() {}
            }
        }
        assert_eq!((sender.packets_sent(), sender.pcm_retry.discarded), (1, 1));
        assert!(navigation.is_empty());
        let n = rx.recv(&mut wire).unwrap();
        assert_eq!(&wire[4..8], &(SAMPLES_PER_PACKET as u32).to_be_bytes());
        let pcm = crate::crypto::chacha_open(&[7; 32], &nonce64(1), &wire[12..n-8], &wire[4..12]).unwrap();
        assert_eq!(&pcm[..2], &2700i16.to_be_bytes());
        assert!(rx.recv(&mut wire).is_err());
    }

    #[tokio::test]
    async fn carlink_boundary_retires_delayed_aac_without_retiming_the_next_song() {
        for (old_frames, auxiliary_active, old_prompt) in [(crate::aac::FRAMES, false, false),
            (crate::aac::FRAMES, true, false), (SAMPLES_PER_PACKET, false, false), (SAMPLES_PER_PACKET, false, true)] {
            let (mut sender, peer, _control, _owner, _gate) = nbt_media(48_000, 102).await;
            let due = Instant::now() + Duration::from_secs(1);
            let mut navigation = VecDeque::from([700; SAMPLES_PER_PACKET * CHANNELS]);
            let mix = old_prompt.then_some(MainAudioMix { navigation: &mut navigation, speech: None,
                media_gain: 1.0, gateway_prompts: &[], media_splice_gains: &[], navigation_levels: None });
            sender.send_main_tick_with_recovery(&vec![111; old_frames * CHANNELS], Some(0), None, due, Some(0), mix).await.unwrap();
            sender.retire_local_media(auxiliary_active);
            // A second cut before new input cannot revive an already retired partial prompt.
            if old_prompt { sender.retire_local_media(true); }
            assert_eq!((sender.aac_input_ts, sender.seq, sender.nonce), (old_frames as u32, 0, 0));
            sender.send_main_tick(&[222; crate::aac::FRAMES * CHANNELS], Some(0), None, due, Some(0)).await.unwrap();
            tokio::time::timeout(Duration::from_secs(1), async {
                while sender.packets_sent() == 0 {
                    tokio::task::yield_now().await;
                    sender.send_main_tick(&[], Some(0), None, due, Some(0)).await.unwrap();
                }
            }).await.unwrap();
            let wire = receive(&peer).await;
            assert_eq!(&wire[4..8], &(old_frames as u32).to_be_bytes());
            let pcm = crate::crypto::chacha_open(&[7; 32], &nonce64(0), &wire[12..wire.len()-8], &wire[4..12]).unwrap();
            assert!(pcm.chunks_exact(2).all(|sample| sample == 222i16.to_be_bytes()));
        }
    }

    #[tokio::test]
    async fn gateway_speech_survives_a_track_cut_in_a_partial_realtime_aac_unit() {
        let (mut sender, peer, _control, _owner, _gate) = nbt_media(48_000, 102).await;
        let due = Instant::now() + Duration::from_secs(1);
        let mut navigation = VecDeque::new();
        let mut old = [111; SAMPLES_PER_PACKET * CHANNELS];
        old[40 * CHANNELS..80 * CHANNELS].fill(700);
        sender.send_main_tick_with_recovery(&old, Some(0), None, due, Some(0),
            Some(MainAudioMix { navigation: &mut navigation, speech: None, media_gain: 1.0,
                gateway_prompts: &[40..80], media_splice_gains: &[], navigation_levels: None })).await.unwrap();
        assert!(sender.aac_prompt_pending());
        sender.retire_local_media(sender.aac_prompt_pending());
        sender.send_main_tick(&[222; crate::aac::FRAMES * CHANNELS], Some(0), None, due, Some(0)).await.unwrap();
        tokio::time::timeout(Duration::from_secs(1), async {
            while sender.packets_sent() == 0 {
                tokio::task::yield_now().await;
                sender.send_main_tick(&[], Some(0), None, due, Some(0)).await.unwrap();
            }
        }).await.unwrap();
        assert!(!sender.aac_prompt_pending());
        let wire = receive(&peer).await;
        assert_eq!(&wire[4..8], &0u32.to_be_bytes());
        let pcm = crate::crypto::chacha_open(&[7; 32], &nonce64(0), &wire[12..wire.len()-8], &wire[4..12]).unwrap();
        for (i, sample) in pcm.chunks_exact(2).enumerate() {
            let frame = i / CHANNELS;
            let expected: i16 = if frame >= SAMPLES_PER_PACKET { 222 } else if (40..80).contains(&frame) { 700 } else { 0 };
            assert_eq!(sample, expected.to_be_bytes());
        }
    }

    #[tokio::test]
    async fn carlink_boundary_keeps_live_navigation_in_partial_aac_but_discards_its_old_music() {
        let (mut sender, peer, _control, _owner, _gate) = nbt_media(48_000, 102).await;
        let due = Instant::now() + Duration::from_secs(1);
        let mut navigation = VecDeque::from([700; SAMPLES_PER_PACKET * CHANNELS]);
        let mut fading = [0.25; SAMPLES_PER_PACKET];
        fading[SAMPLES_PER_PACKET - 1] = 0.0;
        sender.send_main_tick_with_recovery(&[111; SAMPLES_PER_PACKET * CHANNELS], Some(0), None, due, Some(0),
            Some(MainAudioMix { navigation: &mut navigation, speech: None, media_gain: 0.5,
                gateway_prompts: &[], media_splice_gains: &fading, navigation_levels: None })).await.unwrap();
        assert!(navigation.is_empty());
        sender.retire_local_media(true);
        sender.send_main_tick(&[222; crate::aac::FRAMES * CHANNELS], Some(0), None, due, Some(0)).await.unwrap();
        tokio::time::timeout(Duration::from_secs(1), async {
            while sender.packets_sent() == 0 {
                tokio::task::yield_now().await;
                sender.send_main_tick(&[], Some(0), None, due, Some(0)).await.unwrap();
            }
        }).await.unwrap();
        let wire = receive(&peer).await;
        assert_eq!(&wire[4..8], &0u32.to_be_bytes());
        let pcm = crate::crypto::chacha_open(&[7; 32], &nonce64(0), &wire[12..wire.len()-8], &wire[4..12]).unwrap();
        let (prompt, music) = pcm.split_at(SAMPLES_PER_PACKET * CHANNELS * 2);
        assert!(prompt.chunks_exact(2).all(|sample| sample == 700i16.to_be_bytes()));
        assert!(music.chunks_exact(2).all(|sample| sample == 222i16.to_be_bytes()));
    }

    #[tokio::test]
    async fn nbt_aac_partial_frame_does_not_cross_ownership_and_syncs_to_first_new_au() {
        let (mut sender, peer, control, owner, gate) = nbt_media(44_100, 102).await;
        let frames = SAMPLES_PER_PACKET as u32;
        let before_borrow = [11; SAMPLES_PER_PACKET * CHANNELS];
        sender.send_main_tick(&before_borrow, Some(0), None, Instant::now(), Some(0)).await.unwrap();
        // Wait for the worker to accept the partial old frame before changing its grant.
        tokio::time::timeout(Duration::from_secs(1), async {
            while sender.aac_worker.as_ref().unwrap().try_output().unwrap().is_none() {
                tokio::task::yield_now().await;
            }
        }).await.unwrap();
        owner.publish_with_gate(&gate, false);
        sender.send_main_tick(&before_borrow, Some(1), None, Instant::now(), None).await.unwrap();
        assert_eq!(sender.aac_input_ts, frames * 2);
        assert_eq!((sender.seq, sender.nonce, sender.packets_sent(), sender.sync_count), (0, 0, 0, 0));
        owner.publish_with_gate(&gate, true);
        let due = Instant::now() - Duration::from_millis(20);
        let block = crate::audio_pacing::period(44_100);
        let pcm = [22; SAMPLES_PER_PACKET * CHANNELS];
        for slot in 0..3 {
            sender.send_main_tick(&pcm, Some(1), None, due + block * slot, Some(1)).await.unwrap();
        }
        tokio::time::timeout(Duration::from_secs(1), async {
            while sender.packets_sent() == 0 {
                sender.send_main_tick(&[], Some(1), None, Instant::now(), Some(1)).await.unwrap();
                tokio::task::yield_now().await;
            }
        }).await.unwrap();
        let packet = receive(&peer).await;
        let sync = receive(&control).await;
        assert_nbt_resume(&packet, &sync, frames * 2, crate::aac::FRAMES as u32, 0, due);
        let raw = crate::crypto::chacha_open(&[7; 32], &nonce64(0), &packet[12..packet.len()-8], &packet[4..12]).unwrap();
        assert_eq!(raw, 22i16.to_be_bytes().repeat(crate::aac::FRAMES * CHANNELS));
        assert_eq!(sender.sync_count, 1);
    }

    #[tokio::test]
    async fn periodic_main_sync_keeps_the_successful_pcm_sample_schedule() {
        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let data = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        data.connect(peer.local_addr().unwrap()).await.unwrap();
        let control = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let sync = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        sync.connect(control.local_addr().unwrap()).await.unwrap();
        let mut sender = AudioOut::new_pcm(data, Some(sync), [7; 32], 48_000);
        sender.scheduled_main_clock = true;
        sender.skip_source_frames(3 * SAMPLES_PER_PACKET as u64);
        let due = Instant::now() - Duration::from_millis(30);
        sender.send_main_tick(&[1; SAMPLES_PER_PACKET * CHANNELS], None, None, due, None).await.unwrap();
        let anchor = sender.main_audio_anchor().unwrap();
        assert_eq!(anchor.rtp, 1056);
        assert!(crate::timing::monotonic_at(due).abs_diff(anchor.nanos) < 1_000_000);
        sender.send_main_periodic_sync().await.unwrap();
        let mut packet = [0; SYNC_PACKET_LEN];
        control.recv(&mut packet).await.unwrap();
        assert_eq!(&packet[4..8], &1056u32.to_be_bytes());
        assert_eq!(&packet[8..16], &ntp_be(anchor.nanos));
    }

    #[tokio::test]
    async fn pcm_multi_block_catch_up_keeps_rtp_spacing_and_the_current_packet() {
        let spf = SAMPLES_PER_PACKET as u32;
        let step = crate::audio_pacing::period(48_000);
        for expired in [false, true] {
            let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
            let data = UdpSocket::bind("127.0.0.1:0").await.unwrap();
            data.connect(peer.local_addr().unwrap()).await.unwrap();
            let mut sender = AudioOut::new_pcm(data, None, [7; 32], 48_000);
            let mut samples = Vec::new();
            for sample in 1i16..=4 { samples.extend(vec![sample; SAMPLES_PER_PACKET * CHANNELS]); }
            let now = Instant::now();
            let due = if expired { now - Duration::from_millis(70) } else { now };
            let first_deadline = due - step * 3 + crate::audio_pacing::RECOVERY_DEADLINE;
            sender.skip_source_frames(2 * u64::from(spf));
            sender.send_main_tick(&samples, None, Some(first_deadline), due, None).await.unwrap();
            assert_eq!(sender.expired_pcm_frames, if expired { 3 * u64::from(spf) } else { 0 });
            let blocks = if expired { 3..4 } else { 0..4 };
            assert_eq!(sender.packets_sent(), blocks.len() as u64);
            let mut wire = [0; 2048];
            for (seq, block) in blocks.enumerate() {
                let n = tokio::time::timeout(Duration::from_secs(1), peer.recv(&mut wire)).await.unwrap().unwrap();
                assert_eq!(u16::from_be_bytes(wire[2..4].try_into().unwrap()), seq as u16);
                assert_eq!(u32::from_be_bytes(wire[4..8].try_into().unwrap()), (2 + block) * spf);
                let nonce = nonce64(seq as u64);
                let pcm = crate::crypto::chacha_open(&[7; 32], &nonce, &wire[12..n-8], &wire[4..12]).unwrap();
                assert_eq!(&pcm[..2], &((block + 1) as i16).to_be_bytes());
            }
        }
    }

    #[tokio::test]
    async fn pcm_rechecks_the_deadline_at_udp_write_across_consecutive_late_ticks() {
        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let data = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        data.connect(peer.local_addr().unwrap()).await.unwrap();
        let mut audio = AudioOut::new_pcm(data, None, [7; 32], 48_000);
        let mut samples = vec![1; SAMPLES_PER_PACKET * CHANNELS * 2];
        samples[SAMPLES_PER_PACKET * CHANNELS..].fill(2);
        let mut wire = [0; 2048];
        for seq in 0u16..2 {
            let due = Instant::now();
            let deadline = due + Duration::from_millis(50);
            audio.before_rtp_write = Some(Box::new(move || {
                std::thread::sleep(deadline.saturating_duration_since(Instant::now()) + Duration::from_millis(1))
            }));
            audio.send_main_tick(&samples, None, Some(deadline), due, None).await.unwrap();
            let n = tokio::time::timeout(Duration::from_secs(1), peer.recv(&mut wire)).await.unwrap().unwrap();
            assert_eq!(u16::from_be_bytes(wire[2..4].try_into().unwrap()), seq);
            assert_eq!(u32::from_be_bytes(wire[4..8].try_into().unwrap()),
                (u32::from(seq) * 2 + 1) * SAMPLES_PER_PACKET as u32);
            let payload = crate::crypto::chacha_open(&[7; 32], &nonce64(u64::from(seq)),
                &wire[12..n-8], &wire[4..12]).unwrap();
            assert_eq!(&payload[..2], &2i16.to_be_bytes());
        }
        assert_eq!(audio.expired_pcm_frames, 2 * SAMPLES_PER_PACKET as u64);
    }

    #[tokio::test]
    async fn realtime_aac_silent_media_keeps_the_navigation_tail_when_music_resumes() {
        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let udp = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        udp.connect(peer.local_addr().unwrap()).await.unwrap();
        let ownership = crate::buffered_ownership::BufferedOwnership::default();
        ownership.publish(true);
        let (submit, submitted) = std::sync::mpsc::channel();
        let mut sender = AudioOut::new(udp, None, [7; 32], 102);
        sender.aac_worker = Some(aac_worker::AacWorker::spawn(ownership.subscribe(), move |_, pcm| {
            if !pcm.is_empty() { submit.send(pcm.to_vec()).unwrap(); }
            Ok(pcm.chunks_exact(crate::aac::FRAMES * CHANNELS).map(|_| vec![42]).collect())
        }).unwrap());
        let samples = SAMPLES_PER_PACKET * CHANNELS;
        let now = Instant::now();
        let mut navigation = VecDeque::from(vec![1000; samples]);
        sender.send_main_tick_with_recovery(&vec![0; samples], None, None, now, None,
            Some(MainAudioMix { navigation: &mut navigation, speech: None, media_gain: 1.0, gateway_prompts: &[], media_splice_gains: &[], navigation_levels: None })).await.unwrap();
        assert!(navigation.is_empty());
        sender.main_playback_generation = Some(2);
        sender.skip_source_frames(5 * SAMPLES_PER_PACKET as u64);
        sender.send_main_tick(&vec![500; samples], None, None, now, None).await.unwrap();
        let unit = submitted.recv_timeout(Duration::from_secs(1)).unwrap();
        assert_eq!(unit.len(), crate::aac::FRAMES * CHANNELS);
        assert!(unit[..samples].iter().all(|&sample| sample == 1000));
        assert!(unit[samples..].iter().all(|&sample| sample == 0));
        assert_eq!(sender.aac_input_ts, 7 * SAMPLES_PER_PACKET as u32);
    }

    #[tokio::test]
    async fn realtime_aac_full_encoder_queue_preserves_unadmitted_auxiliary() {
        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let udp = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        udp.connect(peer.local_addr().unwrap()).await.unwrap();
        let ownership = crate::buffered_ownership::BufferedOwnership::default();
        ownership.publish(true);
        let (entered, started) = std::sync::mpsc::channel();
        let (release, waiting) = std::sync::mpsc::channel();
        let mut first = true;
        let mut sender = AudioOut::new(udp, None, [7; 32], 102);
        sender.aac_worker = Some(aac_worker::AacWorker::spawn(ownership.subscribe(), move |_, _| {
            if std::mem::take(&mut first) {
                entered.send(()).unwrap();
                waiting.recv_timeout(Duration::from_secs(5)).unwrap();
            }
            Ok(Vec::new())
        }).unwrap());
        let media = [5; SAMPLES_PER_PACKET * CHANNELS];
        sender.send_main_tick(&media, None, None, Instant::now(), None).await.unwrap();
        started.recv_timeout(Duration::from_secs(2)).unwrap();
        for _ in 0..aac_worker::QUEUED_BLOCKS {
            sender.send_main_tick(&media, None, None, Instant::now(), None).await.unwrap();
        }
        let mut navigation = VecDeque::from(vec![1000; media.len()]);
        let mut speech = VecDeque::from(vec![2000; media.len()]);
        let previous_ts = sender.aac_input_ts;
        sender.send_main_tick_with_recovery(&media, None, None, Instant::now(), None,
            Some(MainAudioMix { navigation: &mut navigation, speech: Some(&mut speech),
                media_gain: 1.0, gateway_prompts: &[], media_splice_gains: &[], navigation_levels: None })).await.unwrap();
        assert_eq!(navigation.len(), media.len());
        assert_eq!(speech.len(), media.len());
        assert_eq!(sender.aac_queue_dropped_frames, SAMPLES_PER_PACKET as u64);
        assert_eq!(sender.expired_aac_frames, 0);
        assert_eq!(sender.aac_input_ts, previous_ts.wrapping_add(SAMPLES_PER_PACKET as u32));
        release.send(()).unwrap();
    }

    #[tokio::test]
    async fn realtime_aac_replays_a_splice_from_the_first_unadmitted_block() {
        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        socket.connect(peer.local_addr().unwrap()).await.unwrap();
        let ownership = crate::buffered_ownership::BufferedOwnership::default();
        ownership.publish(true);
        let (encode_started, started) = std::sync::mpsc::channel();
        let (release, blocked) = std::sync::mpsc::channel();
        let (encoded, units) = std::sync::mpsc::channel();
        let mut first = true;
        let mut sender = AudioOut::new(socket, None, [7; 32], 102);
        sender.aac_worker = Some(aac_worker::AacWorker::spawn(ownership.subscribe(), move |_, pcm| {
            if std::mem::take(&mut first) {
                encode_started.send(()).unwrap();
                blocked.recv_timeout(Duration::from_secs(2)).unwrap();
            }
            if !pcm.is_empty() { encoded.send(pcm.to_vec()).unwrap(); }
            Ok(Vec::new())
        }).unwrap());
        let pcm = [1000; crate::aac::FRAMES * CHANNELS];
        let due = Instant::now() + Duration::from_secs(2);
        sender.send_main_tick(&pcm, None, None, due, None).await.unwrap();
        started.recv_timeout(Duration::from_secs(1)).unwrap();
        for _ in 0..aac_worker::QUEUED_BLOCKS {
            sender.send_main_tick(&pcm, None, None, due, None).await.unwrap();
        }
        let mut navigation = VecDeque::from(vec![700; SAMPLES_PER_PACKET * CHANNELS]);
        let mut marked = [1.0; crate::aac::FRAMES];
        marked[400] = 0.0;
        sender.send_main_tick_with_recovery(&pcm, None, None, due, None,
            Some(MainAudioMix { navigation: &mut navigation, speech: None, media_gain: 1.0,
                gateway_prompts: &[], media_splice_gains: &marked, navigation_levels: None })).await.unwrap();
        assert_eq!(navigation.len(), SAMPLES_PER_PACKET * CHANNELS);
        assert_eq!(sender.aac_queue_dropped_frames, crate::aac::FRAMES as u64);
        release.send(()).unwrap();
        let worker = sender.aac_worker.as_ref().unwrap();
        for _ in 0..=aac_worker::QUEUED_BLOCKS {
            assert_eq!(units.recv_timeout(Duration::from_secs(1)).unwrap(), pcm);
            tokio::time::timeout(Duration::from_secs(1), async {
                while worker.try_output().unwrap().is_none() { tokio::task::yield_now().await; }
            }).await.unwrap();
        }
        marked.fill(1.0);
        sender.send_main_tick_with_recovery(&pcm, None, None, due, None,
            Some(MainAudioMix { navigation: &mut navigation, speech: None, media_gain: 1.0,
                gateway_prompts: &[], media_splice_gains: &marked, navigation_levels: None })).await.unwrap();
        assert!(navigation.is_empty());
        let survived = units.recv_timeout(Duration::from_secs(1)).unwrap();
        assert_eq!(&survived[..CHANNELS], &[0, 0]);
        assert_eq!(survived[120 * CHANNELS], 500);
        assert_eq!(survived[240 * CHANNELS], 1000);
        assert_eq!(survived[(crate::aac::FRAMES - SAMPLES_PER_PACKET) * CHANNELS], 1700);
    }

    #[tokio::test]
    async fn realtime_aac_replays_a_splice_when_the_faded_access_unit_expires() {
        let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        socket.connect(peer.local_addr().unwrap()).await.unwrap();
        let ownership = crate::buffered_ownership::BufferedOwnership::default();
        ownership.publish(true);
        let mut sender = AudioOut::new(socket, None, [7; 32], 102);
        sender.echo_pcm_through_aac_worker(&ownership);
        let pcm = [1000; crate::aac::FRAMES * CHANNELS];
        let mut marked = [1.0; crate::aac::FRAMES];
        marked[100] = 0.0;
        let mut navigation = VecDeque::new();
        let now = Instant::now();
        sender.send_main_tick_with_recovery(&pcm, None, Some(now), now, None,
            Some(MainAudioMix { navigation: &mut navigation, speech: None, media_gain: 1.0,
                gateway_prompts: &[], media_splice_gains: &marked, navigation_levels: None })).await.unwrap();
        tokio::time::timeout(Duration::from_secs(1), async {
            while sender.expired_aac_frames == 0 {
                tokio::task::yield_now().await;
                sender.send_main_tick(&[], None, None, now, None).await.unwrap();
            }
        }).await.unwrap();
        assert_eq!(sender.packets_sent(), 0);
        marked.fill(1.0);
        let now = Instant::now();
        sender.send_main_tick_with_recovery(&pcm, None, None, now, None,
            Some(MainAudioMix { navigation: &mut navigation, speech: None, media_gain: 1.0,
                gateway_prompts: &[], media_splice_gains: &marked, navigation_levels: None })).await.unwrap();
        let mut wire = [0; 8192];
        let bytes = tokio::time::timeout(Duration::from_secs(1), async {
            while sender.packets_sent() == 0 {
                tokio::task::yield_now().await;
                sender.send_main_tick(&[], None, None, now, None).await.unwrap();
            }
            peer.recv(&mut wire).await.unwrap()
        }).await.unwrap();
        assert_eq!(u32::from_be_bytes(wire[4..8].try_into().unwrap()), crate::aac::FRAMES as u32);
        let payload = crate::crypto::chacha_open(&[7; 32], &nonce64(0), &wire[12..bytes-8], &wire[4..12]).unwrap();
        assert_eq!(&payload[..4], &[0, 0, 0, 0]);
        assert_eq!(&payload[120 * 4..120 * 4 + 2], &500i16.to_be_bytes());
    }

    #[tokio::test]
    async fn feedback_resync_replays_only_the_current_aac_splice_at_the_new_rtp_floor() {
        use crate::bplist::Value;
        for (playback, reset_source) in [(7, false), (8, false), (7, true)] {
            let (mut sender, peer, _control, _owner, _gate) = nbt_media(48_000, 102).await;
            sender.observe_main_playback(Some(7));
            let same_source = playback == 7 && !reset_source;
            if same_source { sender.observe_media_tick(Some(0), true, true); }
            let pcm = [1000; crate::aac::FRAMES * CHANNELS];
            let mut gains = [1.0; crate::aac::FRAMES];
            gains[0] = 0.0;
            let mut navigation = VecDeque::new();
            // Keep both AUs live: only the feedback clock should retire the first one.
            let due = Instant::now() + Duration::from_secs(5);
            sender.send_main_tick_with_recovery(&pcm, Some(0), None, due, Some(0),
                Some(MainAudioMix { navigation: &mut navigation, speech: None, media_gain: 1.0,
                    gateway_prompts: &[], media_splice_gains: &gains, navigation_levels: None })).await.unwrap();
            sender.observe_main_playback(Some(playback));
            if reset_source { sender.clear_aac_media_splice(); }
            let source = sender.feedback_source().unwrap();
            let mut feedback = crate::audio_diagnostics::FeedbackTrace::default();
            feedback.set_observation_snapshots(Some(source.snapshot(0)), Some(source.snapshot(0)));
            let stream = Value::dict(vec![("type", Value::int(102)), ("streamConnectionID", Value::int(23)),
                ("sampleTime", Value::int(48_000)), ("sr", Value::int(48_000))]);
            let body = crate::bplist::encode(&Value::dict(vec![("streams", Value::array(vec![stream]))]));
            let _ = feedback.observe(9, Some(1), &body);

            // Wait for actual worker output before submitting the replacement PCM.
            sender.io_costs = Some(Default::default());
            tokio::time::timeout(Duration::from_secs(2), async {
                while sender.io_costs.as_ref().unwrap().aac.to_string() == "NA" {
                    sender.send_main_tick(&[], Some(0), None, due, Some(0)).await.unwrap();
                    tokio::task::yield_now().await;
                }
            }).await.unwrap();
            let floor = sender.media_timestamp_floor.unwrap();
            assert_eq!((sender.packets_sent(), sender.expired_aac_frames, sender.aac_input_ts), (0, 0, floor));

            gains.fill(1.0);
            sender.send_main_tick_with_recovery(&pcm, Some(0), None, due, Some(0),
                Some(MainAudioMix { navigation: &mut navigation, speech: None, media_gain: 1.0,
                    gateway_prompts: &[], media_splice_gains: &gains, navigation_levels: None })).await.unwrap();
            tokio::time::timeout(Duration::from_secs(2), async {
                while sender.packets_sent() == 0 {
                    tokio::task::yield_now().await;
                    sender.send_main_tick(&[], Some(0), None, due, Some(0)).await.unwrap();
                }
            }).await.unwrap();
            let wire = receive(&peer).await;
            assert_eq!(&wire[4..8], &floor.to_be_bytes());
            let payload = crate::crypto::chacha_open(&[7; 32], &nonce64(0),
                &wire[12..wire.len()-8], &wire[4..12]).unwrap();
            let sample = |i: usize| i16::from_be_bytes([payload[i * 4], payload[i * 4 + 1]]);
            assert_eq!([sample(0), sample(120), sample(240)], if same_source { [0, 500, 1000] } else { [1000; 3] });
            if same_source {
                assert!(matches!(sender.media_recovery_fade.as_ref().unwrap().aac_delivery, AacFadeDelivery::Sent));
            }
        }
    }

    #[tokio::test]
    async fn realtime_aac_splice_from_expired_recovery_fades_only_the_surviving_media() {
        let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        socket.connect(peer.local_addr().unwrap()).await.unwrap();
        let ownership = crate::buffered_ownership::BufferedOwnership::default();
        ownership.publish(true);
        let mut sender = AudioOut::new(socket, None, [7; 32], 102);
        sender.echo_pcm_through_aac_worker(&ownership);
        let block = SAMPLES_PER_PACKET * CHANNELS;
        let now = Instant::now();
        let mut navigation = VecDeque::from(vec![700; block]);
        let mut speech = VecDeque::from(vec![77; block]);
        let mut splice_gains = [1.0; 2 * SAMPLES_PER_PACKET];
        splice_gains[SAMPLES_PER_PACKET - 1] = 0.0;
        // The surviving input has its own fade both during and after recovery.
        splice_gains[SAMPLES_PER_PACKET + 120] = 0.75;
        splice_gains[SAMPLES_PER_PACKET + 241] = 0.75;
        sender.send_main_tick_with_recovery(&vec![1000; 2 * block], None, Some(now), now, None,
            Some(MainAudioMix { navigation: &mut navigation, speech: Some(&mut speech), media_gain: 1.0,
                gateway_prompts: &[], media_splice_gains: &splice_gains, navigation_levels: None })).await.unwrap();
        assert!(navigation.is_empty() && speech.is_empty());
        sender.send_main_tick(&vec![1000; crate::aac::FRAMES * CHANNELS - block], None, None, now, None).await.unwrap();
        let mut wire = [0; 8192];
        let bytes = tokio::time::timeout(Duration::from_secs(1), async {
            while sender.packets_sent() == 0 {
                tokio::task::yield_now().await;
                sender.send_main_tick(&[], None, None, now, None).await.unwrap();
            }
            peer.recv(&mut wire).await.unwrap()
        }).await.unwrap();
        assert_eq!(u32::from_be_bytes(wire[4..8].try_into().unwrap()), SAMPLES_PER_PACKET as u32);
        let payload = crate::crypto::chacha_open(&[7; 32], &nonce64(0), &wire[12..bytes-8], &wire[4..12]).unwrap();
        let sample = |frame: usize, lane: usize| {
            let offset = (frame * CHANNELS + lane) * 2;
            i16::from_be_bytes(payload[offset..offset + 2].try_into().unwrap())
        };
        for lane in 0..CHANNELS {
            assert_eq!(sample(0, lane), 777);
            assert_eq!(sample(120, lane), 1277);
            assert_eq!(sample(240, lane), 1777);
            assert_eq!(sample(241, lane), 1527);
            assert_eq!(sample(SAMPLES_PER_PACKET, lane), 1000);
        }
    }

    #[tokio::test]
    async fn realtime_aac_catch_up_writes_multiple_aus_at_their_original_rtp_positions() {
        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let data = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        data.connect(peer.local_addr().unwrap()).await.unwrap();
        let owner = crate::buffered_ownership::BufferedOwnership::default();
        owner.publish(true);
        let mut audio = AudioOut::new(data, None, [7; 32], 102);
        audio.scheduled_main_clock = true;
        audio.aac_worker = Some(aac_worker::AacWorker::spawn(owner.subscribe(), |_, pcm| {
            Ok(pcm.chunks_exact(crate::aac::FRAMES * CHANNELS)
                .map(|au| au[0].to_be_bytes().to_vec()).collect())
        }).unwrap());
        let spf = SAMPLES_PER_PACKET as u32;
        let step = crate::audio_pacing::period(48_000);
        let due = Instant::now();
        let mut samples = Vec::new();
        for sample in 1i16..=6 { samples.extend(vec![sample; SAMPLES_PER_PACKET * CHANNELS]); }
        audio.skip_source_frames(u64::from(spf * 2));
        audio.send_main_tick(&samples, None, Some(due + Duration::from_secs(1)), due, None).await.unwrap();
        tokio::time::timeout(Duration::from_secs(1), async {
            while audio.packets_sent() < 2 {
                tokio::task::yield_now().await;
                audio.send_main_tick(&[], None, None, due, None).await.unwrap();
            }
        }).await.unwrap();
        let mut wire = [0; 128];
        for (seq, first_sample) in [1i16, 3].into_iter().enumerate() {
            let n = peer.recv(&mut wire).await.unwrap();
            assert_eq!(u16::from_be_bytes(wire[2..4].try_into().unwrap()), seq as u16);
            assert_eq!(u32::from_be_bytes(wire[4..8].try_into().unwrap()), 2 * spf + (seq * crate::aac::FRAMES) as u32);
            let payload = crate::crypto::chacha_open(&[7; 32], &nonce64(seq as u64),
                &wire[12..n-8], &wire[4..12]).unwrap();
            assert_eq!(payload, first_sample.to_be_bytes());
        }
        let first_due = crate::timing::monotonic_at(due - step * 5);
        let second_due = first_due + crate::aac::FRAMES as u64 * 1_000_000_000 / 48_000;
        assert!(audio.main_audio_anchor().unwrap().nanos.abs_diff(second_due) < 1_000);
    }

    #[tokio::test]
    async fn realtime_aac_discards_an_old_normal_block_after_expired_catch_up() {
        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let data = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        data.connect(peer.local_addr().unwrap()).await.unwrap();
        let owner = crate::buffered_ownership::BufferedOwnership::default();
        owner.publish(true);
        let mut audio = AudioOut::new(data, None, [7; 32], 102);
        audio.aac_worker = Some(aac_worker::AacWorker::spawn(owner.subscribe(), |_, pcm| {
            Ok(pcm.chunks_exact(crate::aac::FRAMES * CHANNELS)
                .map(|au| au[0].to_be_bytes().to_vec()).collect())
        }).unwrap());
        let frames = crate::aac::FRAMES;
        let now = Instant::now();
        let old_due = now - Duration::from_secs(1);
        for (value, deadline, due) in [(11, Some(now), old_due), (22, None, old_due), (33, None, now)] {
            audio.send_main_tick(&vec![value; frames * CHANNELS], None, deadline, due, None).await.unwrap();
        }
        let mut wire = [0; 128];
        let n = tokio::time::timeout(Duration::from_secs(1), async {
            while audio.packets_sent() == 0 {
                tokio::task::yield_now().await;
                audio.send_main_tick(&[], None, None, now, None).await.unwrap();
            }
            peer.recv(&mut wire).await.unwrap()
        }).await.unwrap();
        let payload = crate::crypto::chacha_open(&[7; 32], &nonce64(0), &wire[12..n-8], &wire[4..12]).unwrap();
        assert_eq!(payload, 33i16.to_be_bytes(), "ordinary stale audio must not play after an expired catch-up unit");
        assert_eq!(u32::from_be_bytes(wire[4..8].try_into().unwrap()), (frames * 2) as u32);
        assert_ne!(wire[1] & 0x80, 0);
    }

    #[tokio::test]
    async fn aac_expired_after_encoding_arms_fade_for_the_next_media_mix() {
        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let data = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        data.connect(peer.local_addr().unwrap()).await.unwrap();
        let ownership = crate::buffered_ownership::BufferedOwnership::default();
        ownership.publish(true);
        let mut audio = AudioOut::new(data, None, [7; 32], 102);
        audio.aac_worker = Some(aac_worker::AacWorker::spawn(ownership.subscribe(), |_, pcm| {
            Ok(pcm.chunks_exact(crate::aac::FRAMES * CHANNELS)
                .map(|au| au[0].to_be_bytes().to_vec()).collect())
        }).unwrap());
        let frames = crate::aac::FRAMES;
        let now = Instant::now();
        audio.send_main_tick(&vec![11; frames * CHANNELS], None, Some(now), now, None).await.unwrap();
        audio.send_main_tick(&vec![22; frames * CHANNELS], None, None, now, None).await.unwrap();
        tokio::time::timeout(Duration::from_secs(1), async {
            while audio.packets_sent() == 0 {
                tokio::task::yield_now().await;
                audio.send_main_tick(&[], None, None, now, None).await.unwrap();
            }
        }).await.unwrap();
        assert_eq!(audio.expired_aac_frames, frames as u64);
        assert_eq!(audio.packets_sent(), 1);
        let mut wire = [0; 128];
        let n = peer.recv(&mut wire).await.unwrap();
        assert_eq!(u32::from_be_bytes(wire[4..8].try_into().unwrap()), frames as u32);
        assert_ne!(wire[1] & 0x80, 0);
        let payload = crate::crypto::chacha_open(&[7; 32], &nonce64(0), &wire[12..n-8], &wire[4..12]).unwrap();
        assert_eq!(payload, 22i16.to_be_bytes());
        assert!(audio.media_recovery_fade().is_none());
        audio.observe_media_tick(Some(0), false, false);
        assert_eq!(audio.media_recovery_fade().unwrap().gain(), 0.0);
    }

    #[tokio::test]
    async fn local_aac_recovery_honors_track_changes_even_without_remote_flush() {
        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let data = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        data.connect(peer.local_addr().unwrap()).await.unwrap();
        let owner = crate::buffered_ownership::BufferedOwnership::default();
        owner.publish(true);
        let (codec, calls) = std::sync::mpsc::channel();
        let mut audio = AudioOut::new(data, None, [7; 32], 102);
        audio.track_rtp_ownership(&owner);
        audio.aac_worker = Some(aac_worker::AacWorker::spawn_with_drain(owner.subscribe(), move |_, restart, pcm| {
            codec.send((restart, pcm[0])).unwrap();
            Ok(if restart { vec![vec![22]] } else { vec![] })
        }, || panic!("attempted to drain an earlier track")).unwrap());
        assert!(!audio.realtime_flush_enabled);
        let timeout = Duration::from_secs(2);
        let old = Instant::now();
        audio.observe_main_playback(Some(6));
        audio.send_main_tick(&[11; crate::aac::FRAMES * CHANNELS], Some(0), None, old, Some(0)).await.unwrap();
        assert_eq!(calls.recv_timeout(timeout).unwrap(), (false, 11));
        tokio::time::sleep_until((old + Duration::from_millis(100)).into()).await;
        audio.observe_main_playback(Some(7));
        audio.send_main_tick(&[22; crate::aac::FRAMES * CHANNELS], Some(0), None, Instant::now(), Some(0)).await.unwrap();
        assert_eq!(calls.recv_timeout(timeout).unwrap(), (true, 22));
        tokio::time::timeout(timeout, async {
            while audio.packets_sent() == 0 {
                tokio::task::yield_now().await;
                audio.send_main_tick(&[], Some(0), None, Instant::now(), Some(0)).await.unwrap();
            }
        }).await.unwrap();
        let wire = receive(&peer).await;
        assert_eq!(&wire[4..8], &(crate::aac::FRAMES as u32).to_be_bytes());
        assert!(audio.take_realtime_flush(Some(7)).is_none());
    }

    #[tokio::test]
    async fn realtime_aac_drained_batch_writes_one_live_au_per_tick_and_reports_its_span_once() {
        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let data = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        data.connect(peer.local_addr().unwrap()).await.unwrap();
        let owner = crate::buffered_ownership::BufferedOwnership::default();
        owner.publish(true);
        let (encoded, calls) = std::sync::mpsc::channel();
        let worker = aac_worker::AacWorker::spawn_with_drain(owner.subscribe(), move |_, restart, pcm| {
            assert!(!restart);
            encoded.send(pcm[0]).unwrap();
            Ok(Vec::new())
        }, || Ok(vec![vec![1], vec![2], vec![3]])).unwrap();
        let frames = crate::aac::FRAMES as u32;
        let first_deadline = Instant::now() + Duration::from_millis(100);
        let fresh = first_deadline + Duration::from_secs(5);
        for n in 1i16..=4 {
            if n == 4 { tokio::time::sleep_until(first_deadline.into()).await; }
            let timing = aac_worker::AacTiming {
                ts: (n as u32 - 1) * frames, recover_until: None,
                live_until: Some(if n == 1 { first_deadline } else { fresh }),
                schedule: None, rtp_generation: Some(0), playback_generation: Some(7),
                auxiliary: aac_worker::AuxiliaryPcm::None, media_fade: None,
            };
            assert!(worker.submit(0, &[n; crate::aac::FRAMES * CHANNELS], timing).unwrap());
        }
        // The retry of input 4 can enter the codec only after the entire drained batch is queued.
        for n in 1i16..=4 { assert_eq!(calls.recv_timeout(Duration::from_secs(2)).unwrap(), n); }
        // Exclude the three earlier empty calls so only the drain can set the first peak.
        for _ in 0..3 { assert!(worker.try_output().unwrap().unwrap().payload.unwrap().is_none()); }
        let mut audio = AudioOut::new(data, None, [7; 32], 102);
        audio.track_rtp_ownership(&owner);
        audio.aac_worker = Some(worker);
        audio.observe_main_playback(Some(7));
        for seq in 0..2u16 {
            audio.io_costs = Some(Default::default());
            audio.send_main_tick(&[], Some(0), None, Instant::now(), Some(0)).await.unwrap();
            assert_eq!(audio.packets_sent(), u64::from(seq) + 1);
            let wire = receive(&peer).await;
            assert_eq!(&wire[2..4], &seq.to_be_bytes());
            assert_eq!(&wire[4..8], &((u32::from(seq) + 1) * frames).to_be_bytes());
            let payload = crate::crypto::chacha_open(&[7; 32], &nonce64(u64::from(seq)),
                &wire[12..wire.len() - 8], &wire[4..12]).unwrap();
            assert_eq!(payload, [seq as u8 + 2]);
            let peak = audio.io_costs.take().unwrap().aac.to_string();
            let report = audio.take_aac_level_report().unwrap();
            if seq == 0 {
                assert_ne!(peak, "NA");
                assert!(report.contains("producedAu=3 producedBytes=3"), "{report}");
                assert!(report.contains("preResetProbes=1 preResetDrainedAu=3"), "{report}");
                assert!(report.contains("expiredLiveFrames=1024"), "{report}");
            } else {
                assert_eq!(peak, "NA");
                assert!(report.contains("producedAu=0 producedBytes=0"), "{report}");
                assert!(report.contains("preResetProbes=0 preResetDrainedAu=0"), "{report}");
                assert!(report.contains("expiredLiveFrames=0"), "{report}");
            }
        }
        audio.send_main_tick(&[], Some(0), None, Instant::now(), Some(0)).await.unwrap();
        assert_eq!(audio.packets_sent(), 2);
        assert!(tokio::time::timeout(Duration::from_millis(20), peer.recv(&mut [0; 128])).await.is_err());
    }

    #[tokio::test]
    async fn expiry_during_output_drain_marks_the_current_mix_only_for_its_track() {
        for playback in [6, 7] {
            let (mut audio, _peer, _rtcp, _owner, _gate) = nbt_media(48_000, 102).await;
            audio.observe_main_playback(Some(7));
            audio.observe_media_tick(Some(0), false, false);
            let now = Instant::now();
            audio.retire_aac_output(aac_worker::AacTiming {
                ts: 0, recover_until: Some(now), live_until: Some(now), schedule: None, rtp_generation: Some(0),
                playback_generation: Some(playback), auxiliary: aac_worker::AuxiliaryPcm::None, media_fade: None,
            }, 0);
            let mut nav = VecDeque::new();
            let mut mix = MainAudioMix { navigation: &mut nav, speech: None, media_gain: 1.0,
                gateway_prompts: &[], media_splice_gains: &[1.0; SAMPLES_PER_PACKET], navigation_levels: None };
            assert!(audio.pump_encoded_aac(&[1000; SAMPLES_PER_PACKET * CHANNELS], Some(0),
                None, Some(now), Some(0), Some(&mut mix)).await.unwrap());
            assert_eq!(audio.media_recovery_fade.as_ref().is_some_and(|fade|
                fade.aac_delivery == AacFadeDelivery::Pending), playback == 7);
            assert!(audio.expired_aac_fade_generation.is_none());
        }
    }

    #[tokio::test]
    async fn realtime_aac_expiry_counts_each_au_once_by_its_earliest_deadline() {
        let (mut audio, _peer, _rtcp, _owner, _gate) = nbt_media(48_000, 102).await;
        let now = Instant::now();
        let earlier = now - Duration::from_millis(1);
        for (recover_until, live_until) in [(Some(earlier), now), (Some(now), earlier), (None, now)] {
            audio.retire_aac_output(aac_worker::AacTiming {
                ts: 0, recover_until, live_until: Some(live_until), schedule: None, rtp_generation: Some(0),
                playback_generation: None, auxiliary: aac_worker::AuxiliaryPcm::None, media_fade: None,
            }, 0);
        }
        let report = audio.take_aac_level_report().unwrap();
        assert!(report.contains("expiredRecoveryFrames=1024 expiredLiveFrames=2048"), "{report}");
        assert_eq!(audio.expired_aac_frames, 3072);
        assert!(audio.take_aac_level_report().unwrap().contains("expiredRecoveryFrames=0 expiredLiveFrames=0"));
    }

    #[tokio::test]
    async fn realtime_aac_rechecks_the_original_deadline_at_udp_write() {
        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let data = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        data.connect(peer.local_addr().unwrap()).await.unwrap();
        let ownership = crate::buffered_ownership::BufferedOwnership::default();
        ownership.publish(true);
        let mut audio = AudioOut::new(data, None, [7; 32], 102);
        audio.aac_worker = Some(aac_worker::AacWorker::spawn(ownership.subscribe(), |_, pcm| {
            Ok(pcm.chunks_exact(crate::aac::FRAMES * CHANNELS)
                .map(|unit| unit[0].to_be_bytes().to_vec()).collect())
        }).unwrap());
        let frames = crate::aac::FRAMES;
        let due = Instant::now();
        let deadline = due + crate::audio_pacing::RECOVERY_DEADLINE;
        audio.before_rtp_write = Some(Box::new(move || {
            std::thread::sleep(deadline.saturating_duration_since(Instant::now()) + Duration::from_millis(1));
        }));
        audio.send_main_tick(&[11; crate::aac::FRAMES * CHANNELS], None, Some(deadline), due, None).await.unwrap();
        tokio::time::timeout(Duration::from_secs(1), async {
            while audio.expired_aac_frames == 0 && audio.packets_sent() == 0 {
                tokio::task::yield_now().await;
                audio.send_main_tick(&[], None, None, due, None).await.unwrap();
            }
        }).await.unwrap();
        assert!(audio.before_rtp_write.is_none(), "the AU must have reached the last write guard");
        assert_eq!(audio.expired_aac_frames, frames as u64);
        assert_eq!(audio.packets_sent(), 0);
        assert!(audio.take_aac_level_report().unwrap().contains("expiredRecoveryFrames=1024 expiredLiveFrames=0"));

        let now = Instant::now();
        audio.send_main_tick(&[22; crate::aac::FRAMES * CHANNELS], None, None, now, None).await.unwrap();
        let mut wire = [0; 128];
        let n = tokio::time::timeout(Duration::from_secs(1), async {
            while audio.packets_sent() == 0 {
                tokio::task::yield_now().await;
                audio.send_main_tick(&[], None, None, now, None).await.unwrap();
            }
            peer.recv(&mut wire).await.unwrap()
        }).await.unwrap();
        assert_eq!(u16::from_be_bytes(wire[2..4].try_into().unwrap()), 0);
        assert_eq!(u32::from_be_bytes(wire[4..8].try_into().unwrap()), frames as u32);
        assert_eq!(crate::crypto::chacha_open(&[7; 32], &nonce64(0), &wire[12..n-8], &wire[4..12]).unwrap(), 22i16.to_be_bytes());
    }

    #[tokio::test]
    async fn aac_fade_is_retried_until_a_faded_access_unit_is_sent() {
        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let data = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        data.connect(peer.local_addr().unwrap()).await.unwrap();
        let ownership = crate::buffered_ownership::BufferedOwnership::default();
        ownership.publish(true);
        let mut audio = AudioOut::new(data, None, [7; 32], 102);
        audio.echo_pcm_through_aac_worker(&ownership);
        let mut navigation = VecDeque::new();
        let pcm = [1000; crate::aac::FRAMES * CHANNELS];
        let gains = [1.0; crate::aac::FRAMES];
        for (attempt, expired) in [true, true, false].into_iter().enumerate() {
            audio.observe_media_tick(Some(0), attempt == 0, attempt == 0);
            let old = audio.expired_aac_frames;
            let now = Instant::now();
            let deadline = expired.then_some(now);
            audio.send_main_tick_with_recovery(&pcm, None, deadline, now, None,
                Some(MainAudioMix { navigation: &mut navigation, speech: None, media_gain: 1.0,
                    gateway_prompts: &[], media_splice_gains: &gains, navigation_levels: None })).await.unwrap();
            tokio::time::timeout(Duration::from_secs(1), async {
                while audio.expired_aac_frames == old && audio.packets_sent() == 0 {
                    tokio::task::yield_now().await;
                    audio.send_main_tick(&[], None, None, now, None).await.unwrap();
                }
            }).await.unwrap();
        }
        assert_eq!(audio.packets_sent(), 1);
        let mut wire = [0; 8192];
        let bytes = peer.recv(&mut wire).await.unwrap();
        let payload = crate::crypto::chacha_open(&[7; 32], &nonce64(0), &wire[12..bytes-8], &wire[4..12]).unwrap();
        assert_eq!(&payload[..4], &[0; 4]);
        audio.expired_aac_fade_generation = Some(0);
        audio.observe_media_tick(Some(0), false, false);
        assert!(audio.media_recovery_fade().is_none(), "an audible fade must not be repeated within the same gap");
    }

    #[tokio::test]
    async fn confirmed_skip_flushes_only_the_old_rtp_prefix_on_the_same_grant() {
        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        socket.connect(peer.local_addr().unwrap()).await.unwrap();
        let mut sender = AudioOut::new(socket, None, [7; 32], 100);
        let owner = crate::buffered_ownership::BufferedOwnership::default();
        owner.publish(true);
        sender.observe_main_stream(1, 2, 0, Instant::now(), &owner, None);
        sender.realtime_flush_enabled = true;
        let grant = sender.rtp_ownership_generation();
        sender.send_payload(&[1], SAMPLES_PER_PACKET as u32, grant).await.unwrap();
        let prefix = sender.media_prefix().unwrap();
        let keep = (sender.seq, sender.ts);
        sender.send_payload(&[2], SAMPLES_PER_PACKET as u32, grant).await.unwrap();
        let current = (sender.seq, sender.ts);
        let input = Arc::new(crate::aux_audio::Input::default());
        let mut requests = input.realtime_flush.subscribe();
        let at = Instant::now();
        let generation = input.playback_boundary(at).unwrap();
        sender.flush_wire_prefix(&input, generation, at, Some(prefix));
        let flush = (*requests.borrow_and_update()).unwrap();
        assert_eq!((flush.seq, flush.ts), keep);
        assert_eq!((sender.seq, sender.ts), current);
        owner.publish(false);
        owner.publish(true);
        sender.flush_wire_prefix(&input, generation, at, Some(prefix));
        assert!(!requests.has_changed().unwrap());
    }

    #[tokio::test]
    async fn realtime_flush_cut_is_discarded_when_playback_changes_before_publication() {
        let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let mut audio = AudioOut::new(socket, None, [7; 32], 102);
        let playback = crate::aux_audio::Input::default();
        let playback_generation = playback.flush_playback_generation().unwrap();
        let rebuild_generation = playback.playing_generation();
        let now = Instant::now();
        let cut = crate::realtime_flush::Cut {
            playback_boundary: false,
            stream: crate::audio_pacing::StreamId { rtsp: 1, stream_id: 2, setup_accepted_at: now },
            grant: 0, playback_generation, seq: 1, ts: 9600, issued: now,
        };
        audio.realtime_flush_cut = Some(cut);
        playback.media_restart();
        let current = playback.flush_playback_generation().unwrap();
        assert_ne!(current, playback_generation);
        assert_eq!(playback.playing_generation(), rebuild_generation);
        assert!(audio.take_realtime_flush(Some(current)).is_none());

        let fresh = crate::realtime_flush::Cut { playback_generation: current, ..cut };
        audio.realtime_flush_cut = Some(fresh);
        assert_eq!(audio.take_realtime_flush(Some(current)), Some(fresh));
    }

    #[tokio::test]
    async fn realtime_flush_uses_the_first_packet_written_after_a_failed_recovery_write() {
        use std::{os::{fd::OwnedFd, unix::net::UnixDatagram}, io::ErrorKind};
        let (socket, peer) = UnixDatagram::pair().unwrap();
        socket.set_nonblocking(true).unwrap();
        peer.set_nonblocking(true).unwrap();
        let filler = socket.try_clone().unwrap();
        let fd: OwnedFd = socket.into();
        let socket = UdpSocket::from_std(std::net::UdpSocket::from(fd)).unwrap();
        let mut audio = AudioOut::new(socket, None, [7; 32], 102);
        let owner = crate::buffered_ownership::BufferedOwnership::default();
        owner.publish(true);
        audio.track_rtp_ownership(&owner);
        audio.aac_worker = Some(aac_worker::AacWorker::spawn(owner.subscribe(), |_, _| Ok(vec![vec![1]])).unwrap());
        audio.pacing_id = Some(crate::audio_pacing::StreamId { rtsp: 1, stream_id: 2, setup_accepted_at: Instant::now() });
        audio.realtime_flush_enabled = true;
        audio.main_playback_generation = Some(7);
        audio.observe_main_playback(Some(7));
        audio.send_payload(&[1], crate::aac::FRAMES as u32, Some(0)).await.unwrap();
        audio.aac_input_ts = audio.ts;
        let mut wire = [0; 2048];
        peer.recv(&mut wire).unwrap();
        while filler.send(&wire).is_ok() {}

        audio.skip_source_frames(9600);
        let pcm = [1; crate::aac::FRAMES * CHANNELS];
        audio.send_main_tick(&pcm, None, None, Instant::now(), Some(0)).await.unwrap();
        tokio::time::timeout(Duration::from_secs(1), async {
            while audio.congestion_drops == 0 {
                tokio::task::yield_now().await;
                audio.send_main_tick(&[], None, None, Instant::now(), Some(0)).await.unwrap();
            }
        }).await.unwrap();
        assert!(audio.take_realtime_flush(Some(7)).is_none());
        assert!(audio.take_aac_level_report().unwrap().contains("rtpGapEvents=0"));
        while let Ok(_) = peer.recv(&mut wire) {}
        assert_eq!(peer.recv(&mut wire).unwrap_err().kind(), ErrorKind::WouldBlock);

        audio.send_main_tick(&pcm, None, None, Instant::now(), Some(0)).await.unwrap();
        tokio::time::timeout(Duration::from_secs(1), async {
            while audio.packets_sent() < 2 {
                tokio::task::yield_now().await;
                audio.send_main_tick(&[], None, None, Instant::now(), Some(0)).await.unwrap();
            }
        }).await.unwrap();
        let cut = audio.take_realtime_flush(Some(7)).unwrap();
        assert_eq!((cut.seq, cut.ts), (2, 9600 + 2 * crate::aac::FRAMES as u32));
        let report = audio.take_aac_level_report().unwrap();
        assert!(report.contains("rtpGapEvents=1 rtpGapFrames=10624 rtpGapMaxFrames=10624"), "{report}");
    }

    #[tokio::test]
    async fn pcm_catch_up_expiring_at_send_fades_only_the_retained_media() {
        let now = Instant::now();
        for expired in [true, false] {
            let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
            let data = UdpSocket::bind("127.0.0.1:0").await.unwrap();
            data.connect(peer.local_addr().unwrap()).await.unwrap();
            let mut audio = AudioOut::new(data, None, [7; 32], 100);
            let samples = SAMPLES_PER_PACKET * CHANNELS;
            let mut navigation = VecDeque::from(vec![700; samples]);
            navigation.extend(std::iter::repeat_n(100, samples));
            let mut speech = VecDeque::from(vec![77; samples]);
            speech.extend(std::iter::repeat_n(23, samples));
            let deadline = if expired { now } else { now + Duration::from_secs(1) };
            audio.send_main_tick_with_recovery(&[1000; SAMPLES_PER_PACKET * CHANNELS * 2], None,
                Some(deadline), now, None, Some(MainAudioMix { navigation: &mut navigation, speech: Some(&mut speech),
                    media_gain: 0.5, gateway_prompts: &[], media_splice_gains: &[1.0; SAMPLES_PER_PACKET * 2],
                    navigation_levels: None })).await.unwrap();
            let mut wire = [0; 2048];
            let n = peer.recv(&mut wire).await.unwrap();
            let payload = crate::crypto::chacha_open(&[7; 32], &nonce64(0), &wire[12..n-8], &wire[4..12]).unwrap();
            let sample = |i: usize| i16::from_be_bytes(payload[i * 2..i * 2 + 2].try_into().unwrap());
            assert_eq!(sample(0), if expired { 777 } else { 1277 });
            assert_eq!(sample((SAMPLES_PER_PACKET - 1) * CHANNELS), 1277);
            assert_eq!(audio.packets_sent(), if expired { 1 } else { 2 });
            let expected_ts = if expired { SAMPLES_PER_PACKET as u32 } else { 0 };
            assert_eq!(u32::from_be_bytes(wire[4..8].try_into().unwrap()), expected_ts);
            assert_eq!(navigation.len(), if expired { samples } else { 0 });
            assert_eq!(speech.len(), navigation.len());
            if expired {
                // A second late tick must send the remaining samples in order.
                audio.send_main_tick_with_recovery(&[0; 2 * SAMPLES_PER_PACKET * CHANNELS], None,
                    Some(now), now, None, Some(MainAudioMix { navigation: &mut navigation, speech: Some(&mut speech),
                        media_gain: 0.5, gateway_prompts: &[], media_splice_gains: &[], navigation_levels: None })).await.unwrap();
                let n = peer.recv(&mut wire).await.unwrap();
                let payload = crate::crypto::chacha_open(&[7; 32], &nonce64(1), &wire[12..n-8], &wire[4..12]).unwrap();
                assert!(payload.chunks_exact(2).all(|sample| sample == 123i16.to_be_bytes()));
                assert_eq!(u32::from_be_bytes(wire[4..8].try_into().unwrap()), 3 * SAMPLES_PER_PACKET as u32);
                assert!(navigation.is_empty() && speech.is_empty());
                assert_eq!(audio.expired_pcm_frames, 2 * SAMPLES_PER_PACKET as u64);
            }
        }
    }

    #[tokio::test]
    async fn pcm_recovery_retries_a_splice_from_an_expired_packet() {
        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let data = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        data.connect(peer.local_addr().unwrap()).await.unwrap();
        let mut audio = AudioOut::new(data, None, [7; 32], 100);
        audio.observe_media_tick(None, true, true);
        let fade = audio.media_recovery_fade().unwrap();
        for _ in 0..SAMPLES_PER_PACKET { fade.gain(); }
        assert!(audio.media_recovery_fade().is_none());

        let mut navigation = VecDeque::from(vec![700; SAMPLES_PER_PACKET * CHANNELS]);
        let mut splice_gains = [1.0; SAMPLES_PER_PACKET * 2];
        splice_gains[SAMPLES_PER_PACKET - 1] = 0.0;
        let now = Instant::now();
        audio.send_main_tick_with_recovery(&[1000; SAMPLES_PER_PACKET * CHANNELS * 2], None, Some(now), now, None,
            Some(MainAudioMix { navigation: &mut navigation, speech: None, media_gain: 1.0,
                gateway_prompts: &[], media_splice_gains: &splice_gains, navigation_levels: None })).await.unwrap();
        let mut wire = [0; 2048];
        let n = peer.recv(&mut wire).await.unwrap();
        let payload = crate::crypto::chacha_open(&[7; 32], &nonce64(0), &wire[12..n - 8], &wire[4..12]).unwrap();
        let sample = |index: usize| i16::from_be_bytes(payload[index * 2..index * 2 + 2].try_into().unwrap());
        assert_eq!(sample(0), 700);
        assert_eq!(sample(120 * CHANNELS), 1200);
        assert_eq!(sample(240 * CHANNELS), 1700);
        assert!(navigation.is_empty());
        assert_eq!(audio.expired_pcm_frames, SAMPLES_PER_PACKET as u64);
    }

    #[tokio::test]
    async fn media_recovery_fade_is_scoped_to_realtime_media_and_current_ownership() {
        for (stream_type, rate) in [(100, 48_000), (102, 44_100), (103, 48_000), (101, 48_000)] {
            let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
            let mut output = AudioOut::new(socket, None, [0; 32], stream_type);
            output.sample_rate = rate;
            output.observe_media_tick(Some(1), true, true);
            if !matches!(stream_type, 100 | 102) {
                assert!(output.media_recovery_fade().is_none());
                continue;
            }
            let fade = output.media_recovery_fade().unwrap();
            let frames = rate * 5 / 1000;
            assert_eq!(fade.gain(), 0.0);
            let mut previous = 0.0;
            for _ in 1..frames {
                let gain = fade.gain();
                assert!(gain > previous && gain < 1.0);
                previous = gain;
            }
            assert!(output.media_recovery_fade().is_none());
            output.observe_media_tick(Some(1), true, true);
            assert!(output.media_recovery_fade().is_none());
            output.clear_media_recovery_fade();
            output.observe_media_tick(Some(1), true, true);
            output.observe_media_tick(Some(2), false, false);
            assert!(output.media_recovery_fade().is_none());
        }
    }
    use super::buffered::tests::{accept_start, control_pair};
    use std::sync::{Arc, atomic::{AtomicBool, Ordering}};

    #[tokio::test]
    async fn buffered_aac_queue_full_preserves_pending_packet_timestamps() {
        use std::{sync::mpsc, time::Duration};
        use tokio::{io::AsyncReadExt, net::TcpListener, time::timeout};

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let data = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut receiver, _) = listener.accept().await.unwrap();
        let (control, channel, peer) = control_pair(48000).await;
        let control_peer = tokio::spawn(accept_start(peer));
        let transport = buffered::BufferedTransport::new(data, control, 100_000);
        let mut sender = AudioOut::with_transport(AudioTransport::Buffered(transport), None, [7; 32], 103);
        let (started, begun) = mpsc::channel();
        let (release, blocked) = mpsc::channel();
        let mut first = true;
        sender.aac_worker = Some(aac_worker::AacWorker::spawn(channel.buffered_ownership.subscribe(), move |_, pcm| {
            if std::mem::take(&mut first) {
                started.send(()).unwrap();
                blocked.recv_timeout(Duration::from_secs(5)).unwrap();
            }
            Ok(pcm.chunks_exact(crate::aac::FRAMES * CHANNELS).map(|_| vec![42]).collect())
        }).unwrap());

        let block = [1; crate::aac::FRAMES * CHANNELS];
        sender.send_pcm(&block).await.unwrap();
        begun.recv_timeout(Duration::from_secs(2)).unwrap();
        for _ in 0..aac_worker::QUEUED_BLOCKS {
            sender.send_pcm(&block).await.unwrap();
        }
        sender.send_pcm(&block).await.unwrap();
        assert_eq!(sender.aac_queue_dropped_frames, crate::aac::FRAMES as u64);
        assert_eq!(sender.ts, 0);
        release.send(()).unwrap();

        let queued = aac_worker::QUEUED_BLOCKS + 1;
        timeout(Duration::from_secs(2), async {
            while sender.packets_sent() < queued as u64 {
                sender.send_pcm(&[]).await.unwrap();
                tokio::time::sleep(Duration::from_millis(1)).await;
            }
            sender.send_pcm(&block).await.unwrap();
            while sender.packets_sent() < (queued + 1) as u64 {
                sender.send_pcm(&[]).await.unwrap();
                tokio::time::sleep(Duration::from_millis(1)).await;
            }
            for index in (0..queued).chain(std::iter::once(queued + 1)) {
                let len = receiver.read_u16().await.unwrap();
                let mut record = vec![0; usize::from(len) - 2];
                receiver.read_exact(&mut record).await.unwrap();
                let ts = u32::from_be_bytes(record[4..8].try_into().unwrap());
                assert_eq!(ts, (index * crate::aac::FRAMES) as u32);
            }
            control_peer.await.unwrap();
        }).await.unwrap();
    }

    #[tokio::test]
    async fn missed_pcm_time_is_skipped_without_sending_or_reusing_nonce() {
        let receiver=UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let socket=UdpSocket::bind("127.0.0.1:0").await.unwrap();
        socket.connect(receiver.local_addr().unwrap()).await.unwrap();
        let mut sender=AudioOut::new(socket,None,[3;32],100);
        let pcm=vec![100;704];
        let mut packet=[0;2048];
        sender.send_pcm(&pcm).await.unwrap();
        receiver.recv(&mut packet).await.unwrap();
        sender.skip_source_frames(352*13);
        assert_eq!(sender.packets_sent(),1);
        sender.send_pcm(&pcm).await.unwrap();
        let n=receiver.recv(&mut packet).await.unwrap();
        assert_eq!(u16::from_be_bytes(packet[2..4].try_into().unwrap()),1);
        assert_eq!(u32::from_be_bytes(packet[4..8].try_into().unwrap()),4928);
        assert_eq!(packet[1]&0x80,0x80);
        assert_eq!(&packet[n-8..n],&1u64.to_le_bytes());
        assert!(crate::crypto::chacha_open(&[3;32],&nonce64(1),&packet[12..n-8],&packet[4..12]).is_ok());
        assert_eq!(sender.packets_sent(),2);
    }

    #[test]
    fn missed_aac441_mix_frames_advance_rtp_in_the_negotiated_clock() {
        let runtime=tokio::runtime::Builder::new_current_thread().enable_all().build().unwrap();
        runtime.block_on(async {
            let socket=UdpSocket::bind("127.0.0.1:0").await.unwrap();
            let mut sender=AudioOut::new(socket,None,[0;32],102);
            sender.sample_rate=44100;
            sender.ts=u32::MAX-100;
            for _ in 0..10 { sender.skip_source_frames(352); }
            assert_eq!(sender.ts,(u32::MAX-100).wrapping_add(3520));
            assert_eq!(sender.seq,0);
            assert_eq!(sender.nonce,0);
            assert!(sender.marker_pending);
        });
    }
    #[tokio::test]
    async fn pcm_recovers_only_fresh_block_without_changing_its_rtp_timestamp() {
        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        socket.connect(peer.local_addr().unwrap()).await.unwrap();
        let mut out = AudioOut::new_pcm(socket, None, [1; 32], 48000);
        let pcm = [42; SAMPLES_PER_PACKET * CHANNELS * 2];
        let now = std::time::Instant::now();
        out.send_pcm_recovering(&pcm, None, Some(now + std::time::Duration::from_secs(1)), None, None, None).await.unwrap();
        out.send_pcm_recovering(&pcm, None, Some(now), None, None, None).await.unwrap();
        let mut buf = [0; 2048];
        for (seq, expected) in [0u32, 352, 1056].into_iter().enumerate() {
            let size = tokio::time::timeout(std::time::Duration::from_secs(1), peer.recv(&mut buf)).await.unwrap().unwrap();
            assert!(size >= 12);
            assert_eq!(u16::from_be_bytes(buf[2..4].try_into().unwrap()), seq as u16);
            assert_eq!(u32::from_be_bytes(buf[4..8].try_into().unwrap()), expected);
        }
        assert_eq!(out.packets_sent(), 3);
        assert_eq!(out.expired_pcm_frames, 352);
    }

    #[tokio::test]
    async fn aac_d5_replays_cached_encrypted_rtp_in_order_across_sequence_wrap() {
        use crate::buffered_ownership::BufferedOwnership;
        let data_peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let control_peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let data = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let sync = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let control_addr = sync.local_addr().unwrap();
        data.connect(data_peer.local_addr().unwrap()).await.unwrap();
        sync.connect(control_peer.local_addr().unwrap()).await.unwrap();
        let ownership = BufferedOwnership::default();
        ownership.publish(true);
        let mut audio = AudioOut::new(data, Some(sync), [7; 32], 102);
        audio.seq = u16::MAX;
        audio.observe_main_stream(9, 23, control_peer.local_addr().unwrap().port(), std::time::Instant::now(), &ownership, None);
        audio.set_resend_active(true);

        let mut packet = [0u8; 256];
        let mut originals = Vec::new();
        for payload in [&[1, 2, 3][..], &[4, 5, 6, 7][..]] {
            audio.send_payload(payload, 1024, Some(0)).await.unwrap();
            let n = data_peer.recv(&mut packet).await.unwrap();
            originals.push(packet[..n].to_vec());
        }
        control_peer.send_to(&[0x80, 0xd5, 0, 1, 0xff, 0xff, 0, 3], control_addr).await.unwrap();
        for original in &originals {
            let (n, source) = tokio::time::timeout(std::time::Duration::from_secs(1),
                control_peer.recv_from(&mut packet)).await.unwrap().unwrap();
            assert_eq!(source, control_addr);
            assert_eq!(&packet[..2], &[0x80, 0xd6]);
            assert_eq!(&packet[2..4], &(original.len() as u16).to_le_bytes());
            assert_eq!(&packet[4..n], original);
        }
        assert_eq!((audio.seq, audio.ts, audio.nonce, audio.packets_sent()), (1, 2048, 2, 2));
        let n = tokio::time::timeout(std::time::Duration::from_secs(1), control_peer.recv(&mut packet)).await.unwrap().unwrap();
        assert_eq!(&packet[..n], &[0x80, 0xd6, 4, 0, 0, 1, 0, 0]);

        ownership.publish(false);
        ownership.publish(true);
        control_peer.send_to(&[0x80, 0xd5, 0, 1, 0xff, 0xff, 0, 1], control_addr).await.unwrap();
        let n = tokio::time::timeout(std::time::Duration::from_secs(1), control_peer.recv(&mut packet)).await.unwrap().unwrap();
        assert_eq!(&packet[..n], &[0x80, 0xd6, 4, 0, 0xff, 0xff, 0, 0]);
    }

    #[tokio::test]
    async fn aac_rtp_preserves_raw_payload_and_advances_1024_with_unique_nonces() {
        let receiver=UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let socket=UdpSocket::bind("127.0.0.1:0").await.unwrap();
        socket.connect(receiver.local_addr().unwrap()).await.unwrap();
        let key=[3u8;32];
        let mut sender=AudioOut::new(socket,None,key,102);
        let payload=[0x21,0x10,0x56,0xab];
        let mut packet=[0u8;2048];
        for i in 0..2u32 {
            sender.send_payload(&payload,1024,None).await.unwrap();
            let n=receiver.recv(&mut packet).await.unwrap();
            assert_eq!(packet[1]&0x7f,102);
            assert_eq!(packet[1]&0x80,if i==0 {0x80} else {0});
            assert_eq!(u32::from_be_bytes(packet[4..8].try_into().unwrap()),i*1024);
            assert_eq!(&packet[n-8..n],&(i as u64).to_le_bytes());
            assert_eq!(crate::crypto::chacha_open(&key,&nonce64(i as u64),&packet[12..n-8],&packet[4..12]).unwrap(),payload);
        }
        let sync=build_sync_packet_for_frames(true,1024,123456,1024);
        assert_eq!(u32::from_be_bytes(sync[16..20].try_into().unwrap()),2048);
    }
    #[cfg(target_os="android")]
    #[tokio::test]
    async fn repeated_late_ticks_preserve_aac_encoder_and_still_emit_audio() {
        let receiver=UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let socket=UdpSocket::bind("127.0.0.1:0").await.unwrap();
        socket.connect(receiver.local_addr().unwrap()).await.unwrap();
        let mut sender=AudioOut::new_aac(socket,None,[4;32],crate::aac::AacEncoder::at_rate(44100).unwrap());
        sender.send_pcm(&vec![1200;704]).await.unwrap();
        assert_eq!(sender.packets_sent(),0);
        sender.skip_source_frames(352);
        assert!(sender.aac.is_some(),"recovery must not synchronously destroy/recreate the codec on every late tick");
        assert_eq!(sender.ts,352);
        assert!(sender.marker_pending);
        for _ in 0..60 {
            sender.send_pcm(&vec![0;704]).await.unwrap();
            sender.skip_source_frames(352);
            tokio::time::sleep(std::time::Duration::from_millis(3)).await;
        }
        assert!(sender.packets_sent()>=12,"AAC output must make progress despite repeated late worker ticks");
        assert!(sender.packets_sent()<=22);
    }
    #[cfg(target_os="android")]
    #[tokio::test]
    async fn aac441_sender_encodes_negotiated_mix_and_keeps_rtp_sample_clock() {
        let receiver=UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let socket=UdpSocket::bind("127.0.0.1:0").await.unwrap();
        socket.connect(receiver.local_addr().unwrap()).await.unwrap();
        let key=[7;32];
        let mut sender=AudioOut::new_aac(socket,None,key,crate::aac::AacEncoder::at_rate(44100).unwrap());
        let pcm=vec![500;882]; // 441 negotiated frames / 10 ms.
        for _ in 0..100 {
            sender.send_pcm(&pcm).await.unwrap();
            tokio::time::sleep(std::time::Duration::from_millis(10)).await;
        }
        assert_eq!(sender.sample_rate(),44100);
        assert!((39..=44).contains(&sender.packets_sent()),"{} packets for 1s of source audio",sender.packets_sent());
        let mut packet=[0;2048];
        for index in 0..sender.packets_sent() {
            let n=tokio::time::timeout(std::time::Duration::from_secs(1),receiver.recv(&mut packet)).await.unwrap().unwrap();
            assert_eq!(packet[1]&0x7f,102);
            assert_eq!(u32::from_be_bytes(packet[4..8].try_into().unwrap()),index as u32*1024);
            assert!(!crate::crypto::chacha_open(&key,&nonce64(index),&packet[12..n-8],&packet[4..12]).unwrap().is_empty());
        }
    }
    #[cfg(target_os="android")]
    #[tokio::test]
    async fn aac_owner_loss_discards_encoder_and_buffered_audio() {
        let receiver=UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let socket=UdpSocket::bind("127.0.0.1:0").await.unwrap();
        socket.connect(receiver.local_addr().unwrap()).await.unwrap();
        let owner=Arc::new(AtomicBool::new(true));
        let mut sender=AudioOut::new_aac(socket,None,[0;32],crate::aac::AacEncoder::at_rate(44100).unwrap());
        sender.set_ownership(owner.clone());
        sender.send_pcm(&vec![500;704]).await.unwrap(); // Fractional AAC frame must not survive handover.
        owner.store(false,Ordering::Release);
        sender.send_pcm(&vec![500;704]).await.unwrap();
        assert!(sender.aac.is_none()); assert_eq!(sender.packets_sent(),0);
        owner.store(true,Ordering::Release);
        sender.send_pcm(&vec![0;704]).await.unwrap();
        assert!(sender.aac.is_some()); assert_eq!(sender.packets_sent(),0);
        assert_eq!(sender.aac.as_ref().unwrap().sample_rate(),44100);
        assert!(sender.marker_pending);
    }
    #[tokio::test]
    async fn pcm_sync_and_d5_use_the_same_control_socket() {
        let receiver = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let peer = receiver.local_addr().unwrap();
        let data = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let sync = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        data.connect(peer).await.unwrap();
        sync.connect(peer).await.unwrap();
        let sync_local = sync.local_addr().unwrap();
        let mut audio = AudioOut::new_pcm(data, Some(sync), [0; 32], 48000);
        let ownership = crate::buffered_ownership::BufferedOwnership::default();
        ownership.publish(true);
        audio.observe_main_stream(9, 23, peer.port(), std::time::Instant::now(), &ownership, None);
        audio.set_resend_active(true);
        assert!(audio.control_observer.is_some());
        assert!(audio.pacing_id.is_some());
        audio.send_sync_now(1_000_000_000).await.unwrap();
        let mut packet = [0; 64];
        let (len, source) = receiver.recv_from(&mut packet).await.unwrap();
        assert!(len > 2);
        assert_eq!(packet[1] & 0x7f, 84);
        assert_eq!(source, sync_local);
        audio.send_pcm(&[23; SAMPLES_PER_PACKET * CHANNELS]).await.unwrap();
        let mut media = [0u8; 1600];
        let len = tokio::time::timeout(std::time::Duration::from_secs(1), receiver.recv(&mut media)).await.unwrap().unwrap();
        let seq = [media[2], media[3]];
        receiver.send_to(&[0x80, 0xd5, 0, 1, seq[0], seq[1], 0, 1], sync_local).await.unwrap();
        let mut resent = [0u8; 1600];
        let (n, from) = tokio::time::timeout(std::time::Duration::from_secs(1), receiver.recv_from(&mut resent)).await.unwrap().unwrap();
        assert_eq!(from, sync_local);
        assert_eq!(&resent[..4], &[0x80, 0xd6, len as u8, (len >> 8) as u8]);
        assert_eq!(&resent[4..n], &media[..len]);
    }

    #[tokio::test]
    async fn call_udp_drops_buffered_pcm_if_shell_retires_before_the_write() {
        use std::{net::Shutdown, os::{fd::AsRawFd, unix::net::UnixStream}};

        let receiver = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let sender = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        sender.connect(receiver.local_addr().unwrap()).await.unwrap();
        let (phone, shell) = UnixStream::pair().unwrap();
        let mut audio = AudioOut::new_pcm(sender, None, [0; 32], 48000);

        let phone_endpoint = phone.as_raw_fd();
        audio.send_call_audio(&[6; 64], 352, 0, phone_endpoint).await.unwrap();
        let mut wire = [0; 256];
        tokio::time::timeout(Duration::from_secs(1), receiver.recv(&mut wire)).await.unwrap().unwrap();
        audio.before_rtp_write = Some(Box::new(move || shell.shutdown(Shutdown::Both).unwrap()));
        let original_nonce = audio.nonce;
        let result = audio.send_call_audio(&[42; 64], 352, 0, phone_endpoint).await;
        assert_eq!(result.unwrap_err().kind(), std::io::ErrorKind::BrokenPipe);
        assert!(tokio::time::timeout(Duration::from_millis(20), receiver.recv(&mut wire)).await.is_err());
        assert_eq!(audio.nonce, original_nonce);
    }

    #[tokio::test]
    async fn clock_diagnostics_are_optional_and_preserve_pcm_and_aac_sender_cursors() {
        for kind in [100,102] {
            let data=UdpSocket::bind("127.0.0.1:0").await.unwrap();
            let owner=crate::buffered_ownership::BufferedOwnership::default();owner.publish(true);
            let mut audio=AudioOut::new(data,None,[7;32],kind);
            audio.pacing_id=Some(crate::audio_pacing::StreamId {rtsp:7,stream_id:42,setup_accepted_at:Instant::now()});
            audio.track_rtp_ownership(&owner);
            if kind==102 {audio.echo_pcm_through_aac_worker(&owner);}
            let queue = crate::audio_clock::MediaQueue { generation: Some(0), rate: audio.sample_rate(), frames: 99 };
            assert!(audio.clock_observation(false,0,0,queue).is_none());
            audio.enable_media_diagnostics(true);
            audio.ts=1024;audio.aac_input_ts=2048;audio.packets=7;audio.payload_bytes=1234;
            let (scope,snapshot)=audio.clock_observation(false,2,1000,queue).unwrap();
            assert_eq!((scope.rtsp,scope.stream,scope.kind,scope.generation,scope.source_epoch),(7,42,kind.into(),0,2));
            assert_eq!(snapshot.cursor,if kind==100 {1024}else{2048});
            assert_eq!((snapshot.source_frames,snapshot.queue_frames,snapshot.packets,snapshot.payload_bytes),(1000,99,7,1234));
            assert_eq!((audio.ts,audio.aac_input_ts,audio.packets),(1024,2048,7));
            owner.publish(false);owner.publish(true);
            let (next,snapshot)=audio.clock_observation(false,2,1000,queue).unwrap();
            assert_eq!(next.generation,1);
            assert_eq!(snapshot.queue_frames,0);
            assert_ne!(scope,next);
            audio.enable_media_diagnostics(false);
            assert!(audio.clock_observation(false,2,1000,queue).is_none());assert!(audio.aac_selfcheck.is_none());
        }
        let mut nav=AudioOut::new(UdpSocket::bind("127.0.0.1:0").await.unwrap(),None,[7;32],101);
        nav.enable_media_diagnostics(true);assert!(!nav.clock_diagnostics);assert!(nav.aac_selfcheck.is_none());
        let mut buffered=AudioOut::new(UdpSocket::bind("127.0.0.1:0").await.unwrap(),None,[7;32],103);
        buffered.enable_media_diagnostics(true);assert!(!buffered.clock_diagnostics);assert!(buffered.aac_selfcheck.is_none());
    }

    #[tokio::test]
    async fn realtime_sync_rejects_old_clock_after_take_and_return() {
        use crate::buffered_ownership::BufferedOwnership;
        for kind in [100, 102] {
            for gap in [false, true] {
                let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
                let data = UdpSocket::bind("127.0.0.1:0").await.unwrap();
                data.connect(peer.local_addr().unwrap()).await.unwrap();
                let sync = UdpSocket::bind("127.0.0.1:0").await.unwrap();
                sync.connect(peer.local_addr().unwrap()).await.unwrap();
                let ownership = BufferedOwnership::default();
                let gate = Arc::new(AtomicBool::new(false));
                ownership.publish_with_gate(&gate, true);
                let mut audio = AudioOut::new(data, Some(sync), [7; 32], kind);
                audio.set_ownership(gate.clone());
                audio.track_rtp_ownership(&ownership);
                audio.scheduled_main_clock = true;
                let change = ownership.clone();
                audio.before_sync_write = Some(Box::new(move || {
                    change.publish_with_gate(&gate, false);
                    change.publish_with_gate(&gate, true);
                }));
                if gap { audio.send_main_gap_sync(Instant::now(), Some(0)).await.unwrap(); }
                else { audio.send_sync_now(1_000_000_000).await.unwrap(); }
                let mut wire = [0; 128];
                assert!(tokio::time::timeout(Duration::from_millis(25), peer.recv(&mut wire)).await.is_err(),
                    "an old grant must not publish D4 after take/return, type={kind} gap={gap}");
                assert_eq!(audio.sync_count, 0);
                audio.ts = 4096;
                audio.send_sync_now(2_000_000_000).await.unwrap();
                let len = tokio::time::timeout(Duration::from_secs(1), peer.recv(&mut wire)).await.unwrap().unwrap();
                assert_eq!(len, SYNC_PACKET_LEN);
                assert_eq!(&wire[4..8], &4096u32.to_be_bytes());
                assert_eq!(&wire[8..16], &ntp_be(2_000_000_000));
                assert_eq!(&wire[16..20], &4096u32.wrapping_add(audio.samples_per_packet() as u32).to_be_bytes());
                assert_eq!(audio.sync_count, 1);
            }
        }
    }

    #[tokio::test]
    async fn realtime_aac_jump_sync_rejects_old_au_and_recovers_with_new_grant() {
        use crate::buffered_ownership::BufferedOwnership;
        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let data = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        data.connect(peer.local_addr().unwrap()).await.unwrap();
        let control = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let sync = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        sync.connect(control.local_addr().unwrap()).await.unwrap();
        let ownership = BufferedOwnership::default();
        let gate = Arc::new(AtomicBool::new(false));
        ownership.publish_with_gate(&gate, true);
        let mut audio = AudioOut::new(data, Some(sync), [7; 32], 102);
        audio.set_ownership(gate.clone());
        audio.track_rtp_ownership(&ownership);
        audio.aac_worker = Some(aac_worker::AacWorker::spawn(ownership.subscribe(), |_, pcm| {
            Ok(pcm.chunks_exact(crate::aac::FRAMES * CHANNELS)
                .map(|frame| frame[0].to_be_bytes().to_vec()).collect())
        }).unwrap());
        audio.aac_input_ts = 4096;
        let handover = ownership.clone();
        audio.before_sync_write = Some(Box::new(move || {
            handover.publish_with_gate(&gate, false);
            handover.publish_with_gate(&gate, true);
        }));
        let due = Instant::now();
        audio.send_main_tick(&vec![11; crate::aac::FRAMES * CHANNELS], None, None, due, Some(0)).await.unwrap();
        tokio::time::timeout(Duration::from_secs(1), async {
            while audio.before_sync_write.is_some() {
                tokio::task::yield_now().await;
                audio.send_main_tick(&[], None, None, due, Some(0)).await.unwrap();
            }
        }).await.unwrap();
        let mut wire = [0; 128];
        assert!(tokio::time::timeout(Duration::from_millis(25), control.recv(&mut wire)).await.is_err());
        assert!(tokio::time::timeout(Duration::from_millis(25), peer.recv(&mut wire)).await.is_err());
        assert_eq!((audio.sync_count, audio.packets_sent(), audio.nonce), (0, 0, 0));
        let expected_ts = audio.aac_input_ts;
        audio.send_main_tick(&vec![22; crate::aac::FRAMES * CHANNELS], None, None, Instant::now(), Some(1)).await.unwrap();
        tokio::time::timeout(Duration::from_secs(1), async {
            while audio.packets_sent() == 0 {
                tokio::task::yield_now().await;
                audio.send_main_tick(&[], None, None, Instant::now(), Some(1)).await.unwrap();
            }
        }).await.unwrap();
        control.recv(&mut wire).await.unwrap();
        assert_eq!(&wire[4..8], &expected_ts.to_be_bytes());
        peer.recv(&mut wire).await.unwrap();
        assert_eq!(&wire[4..8], &expected_ts.to_be_bytes());
        assert_eq!((audio.sync_count, audio.packets_sent()), (1, 1));
    }

    #[tokio::test]
    async fn realtime_udp_rejects_pcm_and_aac_prepared_before_take_and_return() {
        use crate::{audio_diagnostics::FeedbackTrace, bplist::{self, Value}, buffered_ownership::BufferedOwnership};

        for (kind, samples_per_packet, before_worker) in [
            (100, SAMPLES_PER_PACKET, false), (102, crate::aac::FRAMES, false), (102, crate::aac::FRAMES, true),
        ] {
            let data_peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
            let data = UdpSocket::bind("127.0.0.1:0").await.unwrap();
            data.connect(data_peer.local_addr().unwrap()).await.unwrap();
            let ownership = BufferedOwnership::default();
            let gate = Arc::new(AtomicBool::new(false));
            ownership.publish_with_gate(&gate, true);
            let mut audio = AudioOut::new(data, None, [7; 32], kind);
            audio.set_ownership(gate.clone());
            audio.observe_main_stream(9, 23, 0, Instant::now(), &ownership, None);
            if kind == 102 {
                audio.aac_worker = Some(aac_worker::AacWorker::spawn(ownership.subscribe(), |_, pcm| {
                    Ok(pcm.chunks_exact(crate::aac::FRAMES * CHANNELS)
                        .map(|frame| frame[0].to_be_bytes().to_vec()).collect())
                }).unwrap());
            }

            let handover = ownership.clone();
            let change_owner = Some(Box::new(move || {
                handover.publish_with_gate(&gate, false);
                handover.publish_with_gate(&gate, true);
            }) as Box<dyn FnOnce() + Send + Sync>);
            if before_worker { audio.before_aac_worker_admission = change_owner; }
            else { audio.before_rtp_write = change_owner; }
            let feedback = |audio: &AudioOut| {
                let source = audio.feedback_source().unwrap();
                let snapshot = source.snapshot(1);
                let mut trace = FeedbackTrace::default();
                trace.set_observation_snapshots(Some(snapshot), Some(source.snapshot(1)));
                let body = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
                    ("type", Value::int(i64::from(kind))), ("streamConnectionID", Value::int(23)), ("sampleTime", Value::int(0)),
                ])]))]));
                trace.observe(9, Some(1), &body).unwrap()
            };

            let stale = vec![11i16; samples_per_packet * CHANNELS];
            let fresh = vec![22i16; samples_per_packet * CHANNELS];
            audio.send_main_tick(&stale, None, None, Instant::now(), Some(0)).await.unwrap();
            tokio::time::timeout(Duration::from_secs(1), async {
                while audio.before_rtp_write.is_some() {
                    tokio::task::yield_now().await;
                    audio.send_main_tick(&[], None, None, Instant::now(), Some(0)).await.unwrap();
                }
            }).await.unwrap();
            assert_eq!(audio.rtp_ownership_generation(), Some(1));
            let mut wire = [0; 2048];
            assert!(tokio::time::timeout(Duration::from_millis(10), data_peer.recv(&mut wire)).await.is_err(),
                "stale type {kind} reached UDP (before_worker={before_worker})");
            assert!(!feedback(&audio).contains("writtenRtpBeforeQueue="));

            audio.send_main_tick(&fresh, None, None, Instant::now(), Some(1)).await.unwrap();
            let n = tokio::time::timeout(Duration::from_secs(1), async {
                while audio.packets_sent() == 0 {
                    tokio::task::yield_now().await;
                    audio.send_main_tick(&[], None, None, Instant::now(), Some(1)).await.unwrap();
                }
                data_peer.recv(&mut wire).await.unwrap()
            }).await.unwrap();
            assert_eq!(u16::from_be_bytes(wire[2..4].try_into().unwrap()), 0);
            let nonce = u64::from_le_bytes(wire[n-8..n].try_into().unwrap());
            assert_eq!(nonce, 0);
            let raw = crate::crypto::chacha_open(&[7; 32], &nonce64(nonce), &wire[12..n-8], &wire[4..12]).unwrap();
            let expected = 22i16.to_be_bytes().repeat(if kind == 100 { fresh.len() } else { 1 });
            assert_eq!(raw, expected, "first type {kind} packet must contain only fresh PCM");
            let written = u32::from_be_bytes(wire[4..8].try_into().unwrap());
            assert!(feedback(&audio).contains(&format!("writtenRtpBeforeQueue={written} ")));
        }
    }

    #[tokio::test]
    async fn buffered_tcp_rejects_pcm_prepared_before_take_and_return_at_worker_admission() {
        use crate::{audio_diagnostics::FeedbackTrace, bplist::{self, Value}};
        use tokio::{io::AsyncReadExt, net::TcpListener};

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let data = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut car, _) = listener.accept().await.unwrap();
        let (control, channel, _control_peer) = buffered::tests::control_pair(48000).await;
        let owner = channel.buffered_ownership.clone();
        let mut audio = AudioOut::with_transport(
            AudioTransport::Buffered(buffered::BufferedTransport::new(data, control, 100_000)),
            None, [7; 32], 103);
        audio.observe_main_stream(23, 70, 0, Instant::now(), &owner, None);
        audio.aac_worker = Some(aac_worker::AacWorker::spawn(owner.subscribe(), |_, pcm| {
            Ok(pcm.chunks_exact(crate::aac::FRAMES * CHANNELS).map(|frame| frame[0].to_be_bytes().to_vec()).collect())
        }).unwrap());
        let handover = owner.clone();
        audio.before_aac_worker_admission = Some(Box::new(move || {
            handover.publish(false);
            handover.publish(true);
        }));
        let feedback = |audio: &AudioOut| {
            let source = audio.feedback_source().unwrap();
            let mut trace = FeedbackTrace::default();
            trace.set_observation_snapshots(Some(source.snapshot(1)), Some(source.snapshot(1)));
            let body = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
                ("type", Value::int(103)), ("streamConnectionID", Value::int(70)), ("sampleTime", Value::int(0)),
            ])]))]));
            trace.observe(23, Some(1), &body).unwrap()
        };

        let stale = vec![11i16; crate::aac::FRAMES * CHANNELS];
        let fresh = vec![22i16; crate::aac::FRAMES * CHANNELS];
        // Ownership rolls over after the transport check, just before AAC admission.
        audio.send_main_tick(&stale, Some(0), None, Instant::now(), Some(0)).await.unwrap();
        assert_eq!(audio.buffered_loss_generation(), Some(1));
        // Let the control observer adopt generation 1 before draining the
        // queued AAC output. With no previous TCP write there is no flush to acknowledge.
        tokio::time::sleep(Duration::from_millis(1)).await;
        audio.send_main_tick(&fresh, Some(1), None, Instant::now(), Some(1)).await.unwrap();
        let record = tokio::time::timeout(Duration::from_secs(1), async {
            while audio.packets_sent() == 0 {
                audio.send_main_tick(&[], Some(1), None, Instant::now(), Some(1)).await.unwrap();
                tokio::task::yield_now().await;
            }
            assert_eq!(car.read_u16().await.unwrap(), 40);
            let mut record = [0; 38];
            car.read_exact(&mut record).await.unwrap();
            record
        }).await.unwrap();
        assert_eq!(&record[30..38], &0u64.to_le_bytes());
        let raw = crate::crypto::chacha_open(&[7; 32], &nonce64(0), &record[12..30], &record[4..12]).unwrap();
        assert_eq!(raw, 22i16.to_be_bytes(), "first TCP record must contain only fresh PCM");
        let written = u32::from_be_bytes(record[4..8].try_into().unwrap());
        assert!(feedback(&audio).contains(&format!("writtenRtpBeforeQueue={written} ")));
    }

    #[tokio::test]
    async fn id9_resume_tracks_actual_rtp_and_sync_writes_on_the_same_stream() {
        use std::sync::atomic::AtomicU64;
        let receiver = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let sync_receiver = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let sync = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        socket.connect(receiver.local_addr().unwrap()).await.unwrap();
        sync.connect(sync_receiver.local_addr().unwrap()).await.unwrap();
        let owner = Arc::new(AtomicBool::new(true));
        let ownership = crate::buffered_ownership::BufferedOwnership::default();
        ownership.publish_with_gate(&owner, true);
        let unborrow = Arc::new(AtomicU64::new(0));
        let mut audio = AudioOut::new(socket, Some(sync), [0; 32], 102);
        audio.set_ownership(owner.clone());
        audio.observe_main_stream(9, 23, 1, std::time::Instant::now(), &ownership, None);
        assert!(audio.control_observer.is_some());
        audio.observe_id9_resume(unborrow.clone());
        audio.seq = u16::MAX - 1;
        audio.send_payload(&[1; 8], 1024, Some(0)).await.unwrap();
        audio.send_payload(&[2; 8], 1024, Some(0)).await.unwrap();
        ownership.publish_with_gate(&owner, false);
        audio.send_payload(&[3; 8], 1024, Some(0)).await.unwrap();
        audio.send_sync_now(1_000_000_000).await.unwrap();
        unborrow.store(1, Ordering::Release);
        ownership.publish_with_gate(&owner, true);
        audio.send_sync_now(2_000_000_000).await.unwrap();
        let trace = audio.resume_trace.as_ref().unwrap();
        assert!(trace.first_rtp_pending);
        assert!(!trace.first_sync_pending);
        assert_eq!((trace.last_rtp.unwrap().marker, trace.last_rtp.unwrap().seq, trace.last_rtp.unwrap().rtp_ts), (false, u16::MAX, 1024));
        audio.send_payload(&[4; 8], 1024, Some(1)).await.unwrap();
        let trace = audio.resume_trace.as_ref().unwrap();
        assert!(!trace.first_rtp_pending);
        assert_eq!((trace.last_rtp.unwrap().marker, trace.last_rtp.unwrap().seq, trace.last_rtp.unwrap().rtp_ts), (true, 0, 2048));
        let mut wire = [0; 256];
        let timeout = std::time::Duration::from_secs(1);
        for _ in 0..3 { tokio::time::timeout(timeout, receiver.recv(&mut wire)).await.unwrap().unwrap(); }
        assert_eq!(&wire[..8], &[0x80, 0xe6, 0, 0, 0, 0, 8, 0]);
        for ntp in [1_000_000_000, 2_000_000_000] {
            assert_eq!(tokio::time::timeout(timeout, sync_receiver.recv(&mut wire)).await.unwrap().unwrap(), SYNC_PACKET_LEN);
            assert_eq!(&wire[8..16], &ntp_be(ntp));
        }
        let new_socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let mut replacement = AudioOut::new(new_socket, None, [0; 32], 102);
        replacement.observe_main_stream(9, 24, 0, std::time::Instant::now(), &Default::default(), None);
        replacement.observe_id9_resume(unborrow.clone());
        replacement.send_sync_now(3_000_000_000).await.unwrap();
        assert!(!replacement.resume_trace.as_ref().unwrap().first_rtp_pending);
        unborrow.store(2, Ordering::Release);
        replacement.send_sync_now(4_000_000_000).await.unwrap();
        let replacement_trace = replacement.resume_trace.as_ref().unwrap();
        assert!(replacement_trace.first_rtp_pending);
        assert!(!replacement_trace.first_sync_pending);
        assert!(replacement_trace.last_sync.is_none());
    }

    #[tokio::test]
    async fn muted_owner_sends_no_udp_and_a_new_grant_resumes_with_marker() {
        let receiver = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        socket.connect(receiver.local_addr().unwrap()).await.unwrap();
        let owner = Arc::new(AtomicBool::new(false));
        let mut audio = AudioOut::new(socket, None, [0u8;32], 100);
        audio.set_ownership(owner.clone());
        let samples = vec![100i16; SAMPLES_PER_PACKET * CHANNELS];
        audio.send_pcm(&samples).await.unwrap();
        assert_eq!(audio.packets_sent(), 0);
        assert_eq!(audio.payload_bytes_sent(),0);
        assert_eq!(audio.blocked_samples(), samples.len() as u64);
        let mut packet = [0u8;2048];
        assert!(tokio::time::timeout(std::time::Duration::from_millis(20), receiver.recv(&mut packet)).await.is_err());
        owner.store(true, Ordering::Release);
        audio.send_pcm(&samples).await.unwrap();
        tokio::time::timeout(std::time::Duration::from_secs(1), receiver.recv(&mut packet)).await.unwrap().unwrap();
        assert_eq!(audio.packets_sent(), 1);
        assert_eq!(audio.codec_name(),"PCM");
        assert_eq!(audio.payload_bytes_sent(),(samples.len()*2) as u64);
        assert_ne!(packet[1] & 0x80, 0);
    }

    #[tokio::test]
    async fn pcm_diagnostics_bound_new_samples_without_losing_the_previous_window_outcome() {
        let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let mut out = AudioOut::new_pcm(socket, None, [0; 32], 48000);
        let mut rtp = RtpHeader { seq: u16::MAX, rtp_ts: 123, marker: false };
        out.pcm_retry.new_writes = 1;
        let carry = out.pcm_retry.sample(rtp, 100, Some(libc::ENOBUFS));
        out.take_pcm_retry_report().unwrap();
        out.pcm_retry.finish(carry, "expired", None);
        for i in 0..12 {
            rtp.seq = i;
            rtp.rtp_ts = 475 + u32::from(i) * 352;
            let sampled = out.pcm_retry.sample(rtp, 200 + u64::from(i), Some(libc::ENOBUFS));
            out.pcm_retry.finish(sampled, "no_slack", None);
        }
        let report = out.take_pcm_retry_report().unwrap();
        assert_eq!(report.matches("outcomeMonoNs=").count(), PCM_DETAIL_LIMIT + 1);
        assert!(report.contains("detailSuppressed=8"));
        assert!(report.contains(&format!("seq=65535 rtpTs=123 writeMonoNs=100 writeErrno={} outcome=expired", libc::ENOBUFS)));
        assert!(report.contains("seq=0 rtpTs=475"));
        assert!(out.take_pcm_retry_report().is_none());
    }

    #[tokio::test]
    async fn pcm_retry_uses_each_slot_after_a_late_wake() {
        use std::os::fd::OwnedFd;
        use std::os::unix::net::UnixDatagram;
        let (tx, _rx) = UnixDatagram::pair().unwrap();
        tx.set_nonblocking(true).unwrap();
        while tx.send(&[0; 2048]).is_ok() {}
        let fd: OwnedFd = tx.into();
        let rate = 44100;
        let mut audio = AudioOut::new_pcm(UdpSocket::from_std(fd.into()).unwrap(), None, [4;32], rate);
        let period = crate::audio_pacing::period(rate);
        let now = Instant::now();
        let scheduled = now - period * 2;
        let current = crate::audio_pacing::current_pcm_due(scheduled, 704, rate);
        assert_eq!(current, now);
        let samples = [1; SAMPLES_PER_PACKET * CHANNELS * 2];
        audio.send_main_tick(&samples[..samples.len()/2], None, None, current, None).await.unwrap();
        assert_eq!(audio.pending_pcm.take().unwrap().expires, now + period * 2);
        audio.send_main_tick(&samples, None, Some(now + Duration::from_secs(1)), current, None).await.unwrap();
        assert_eq!(audio.pending_pcm.take().unwrap().expires, now + period * 2);
        assert!(audio.pcm_retry.max_new_delay_us >= period.as_micros());
    }

    #[tokio::test]
    async fn pcm_retry_serializes_generation_change_with_write() {
        use std::sync::mpsc;
        let ownership = crate::buffered_ownership::BufferedOwnership::default();
        let gate = Arc::new(AtomicBool::new(false));
        ownership.publish_with_gate(&gate, true);
        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        socket.connect(peer.local_addr().unwrap()).await.unwrap();
        let mut audio = AudioOut::new_pcm(socket, None, [0;32], 48000);
        audio.pcm_ownership = Some(ownership.subscribe());
        audio.set_ownership(gate.clone());
        let (start, wait) = mpsc::channel();
        let (entered, attempting) = mpsc::channel();
        let (done, finished) = mpsc::channel();
        let writer_gate = gate.clone();
        let writer = std::thread::spawn(move || {
            wait.recv().unwrap();
            entered.send(()).unwrap();
            ownership.publish_with_gate(&writer_gate, false);
            assert!(!writer_gate.load(Ordering::Acquire));
            ownership.publish_with_gate(&writer_gate, true);
            done.send(()).unwrap();
        });
        let AudioTransport::Realtime(socket) = &audio.transport else { unreachable!() };
        let wire = [1, 2, 3, 4];
        audio.with_pcm_retry_ownership(Some(0), || {
            start.send(()).unwrap();
            attempting.recv().unwrap();
            assert_eq!(finished.recv_timeout(Duration::from_millis(20)), Err(mpsc::RecvTimeoutError::Timeout));
            assert!(gate.load(Ordering::Acquire), "the production gate changed during an in-flight write");
            assert_eq!(socket2::SockRef::from(socket).send_with_flags(&wire, libc::MSG_DONTWAIT).unwrap(), wire.len());
            Ok(())
        }).unwrap();
        writer.join().unwrap();
        assert!(audio.with_pcm_retry_ownership::<()>(Some(0), || panic!("stale write")).is_err());
        let mut received = [0; 4];
        let size = tokio::time::timeout(Duration::from_secs(1), peer.recv(&mut received)).await.unwrap().unwrap();
        assert_eq!(&received[..size], &wire);
    }

    #[tokio::test]
    async fn live_pcm_retries_the_same_wire_only_with_slack_and_current_grant() {
        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        socket.connect(peer.local_addr().unwrap()).await.unwrap();
        let ownership = crate::buffered_ownership::BufferedOwnership::default();
        ownership.publish(true);
        let mut out = AudioOut::new_pcm(socket, None, [7; 32], 48000);
        out.pcm_ownership = Some(ownership.subscribe());
        let AudioTransport::Realtime(socket) = &out.transport else { unreachable!() };
        let wire = [19; 1444];
        let late = Instant::now() - crate::audio_pacing::period(48000);
        assert!(out.retry_live_pcm(socket, Some(0), late, &wire).is_none());
        ownership.publish(false);
        ownership.publish(true);
        assert!(out.retry_live_pcm(socket, Some(0), Instant::now(), &wire).is_none());
        assert_eq!(out.retry_live_pcm(socket, Some(1), Instant::now(), &wire).unwrap().unwrap(), wire.len());
        let mut buf = [0; 1500];
        let n = peer.recv(&mut buf).await.unwrap();
        assert_eq!(&buf[..n], wire.as_slice());
        assert!(peer.try_recv(&mut buf).is_err());
    }

    #[tokio::test]
    async fn pcm_retry_writes_new_first_then_only_the_latest_original_datagram() {
        use std::os::fd::OwnedFd;
        use std::os::unix::net::UnixDatagram;
        use std::time::Instant;
        let (tx, rx) = UnixDatagram::pair().unwrap();
        tx.set_nonblocking(true).unwrap();
        rx.set_nonblocking(true).unwrap();
        while tx.send(&[0; 2048]).is_ok() {}
        let fd: OwnedFd = tx.into();
        let mut audio = AudioOut::new_pcm(UdpSocket::from_std(fd.into()).unwrap(), None, [7; 32], 48000);
        let samples = [42; SAMPLES_PER_PACKET * CHANNELS];
        for _ in 0..2 {
            audio.send_main_tick(&samples, None, None, Instant::now(), None).await.unwrap();
        }
        let mut buf = [0; 2048];
        while rx.recv(&mut buf).is_ok() {}
        let silence = [0; SAMPLES_PER_PACKET * CHANNELS];
        audio.send_main_tick(&silence, None, None, Instant::now(), None).await.unwrap();
        let size = rx.recv(&mut buf).unwrap();
        assert_eq!(&buf[2..4], &2u16.to_be_bytes());
        assert_eq!(rx.recv(&mut buf).unwrap(), size);
        let mut header = [0u8; RTP_HEADER_LEN];
        header[..4].copy_from_slice(&[0x80, 0x80 | 100, 0, 1]);
        header[4..8].copy_from_slice(&352u32.to_be_bytes());
        let pcm = 42i16.to_be_bytes().repeat(samples.len());
        let sealed = chacha_seal(&[7;32], &nonce64(1), &pcm, &header[4..]);
        assert_eq!(&buf[..size], [header.as_slice(), &sealed, &1u64.to_le_bytes()].concat());
        assert!(rx.recv(&mut buf).is_err());
        assert_eq!(audio.packets_sent(), 2);
        assert_eq!(audio.tick_signal_packets(&silence, 2), 1);
        let report = audio.take_pcm_retry_report().unwrap();
        assert!(report.contains("seq=0 rtpTs=0") && report.contains("outcome=replaced"), "{report}");
        assert!(report.contains("seq=1 rtpTs=352") && report.contains("outcome=retry_sent"), "{report}");
        assert!(report.contains(&format!("writeErrno={}", libc::EAGAIN)), "{report}");
        // Reverse the contents: the new packet is audible, the retried one silent.
        let AudioTransport::Realtime(sock) = &audio.transport else { unreachable!() };
        while socket2::SockRef::from(sock).send_with_flags(&buf, libc::MSG_DONTWAIT).is_ok() {}
        audio.send_main_tick(&silence, None, None, Instant::now(), None).await.unwrap();
        while rx.recv(&mut buf).is_ok() {}
        audio.send_main_tick(&samples, None, None, Instant::now(), None).await.unwrap();
        assert_eq!(audio.packets_sent(), 4);
        assert_eq!(audio.tick_signal_packets(&samples, 2), 1);
    }

    #[tokio::test]
    async fn pcm_retry_kernel_rejection_is_final() {
        use std::os::fd::OwnedFd;
        use std::os::unix::net::UnixDatagram;
        let (tx, rx) = UnixDatagram::pair().unwrap();
        tx.set_nonblocking(true).unwrap();
        rx.set_nonblocking(true).unwrap();
        let mut buf = [0; RTP_HEADER_LEN + SAMPLES_PER_PACKET * CHANNELS * 2 + 16 + NONCE_TAIL_LEN];
        while tx.send(&buf).is_ok() {}
        let fd: OwnedFd = tx.into();
        let mut audio = AudioOut::new_pcm(UdpSocket::from_std(fd.into()).unwrap(), None, [1; 32], 48000);
        let samples = [0; SAMPLES_PER_PACKET * CHANNELS];
        audio.send_main_tick(&samples, None, None, Instant::now(), None).await.unwrap();
        assert_eq!(audio.pcm_retry.saved, 1);
        let _ = audio.take_pcm_retry_report(); // The outcome belongs to the next report.
        // Make space for exactly the new datagram. Its predecessor must not get another turn.
        rx.recv(&mut buf).unwrap();
        audio.send_main_tick(&samples, None, None, Instant::now(), None).await.unwrap();
        assert_eq!((audio.packets_sent(), audio.pcm_retry.failed), (1, 1));
        let report = audio.take_pcm_retry_report().unwrap();
        assert!(report.contains("seq=0 rtpTs=0") && report.contains("outcome=retry_failed"), "{report}");
        assert!(report.contains(&format!("retryErrno={}", libc::EAGAIN)), "{report}");
        assert!(audio.pending_pcm.is_none());
        while rx.recv(&mut buf).is_ok() {}
        audio.send_main_tick(&samples, None, None, Instant::now(), None).await.unwrap();
        assert_eq!((audio.packets_sent(), audio.pcm_retry.sent), (2, 0));
    }

    #[tokio::test]
    async fn sent_pcm_levels_separate_ducked_media_tts_and_clipped_payload() {
        let rx = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let tx = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        tx.connect(rx.local_addr().unwrap()).await.unwrap();
        let mut audio = AudioOut::new_pcm(tx, None, [7; 32], 48000);
        let media = [20000; SAMPLES_PER_PACKET * CHANNELS];
        audio.send_main_tick(&media, None, None, Instant::now(), None).await.unwrap();
        assert!(audio.take_sent_pcm_report().is_none());
        audio.enable_sent_pcm_levels();
        let mut navigation = VecDeque::from([25000, -10000]);
        audio.send_main_tick_with_recovery(&media, None, None, Instant::now(), None, Some(MainAudioMix {
            navigation: &mut navigation, speech: None, media_gain: 0.5,
            gateway_prompts: &[], media_splice_gains: &[], navigation_levels: None,
        })).await.unwrap();
        let report = audio.take_sent_pcm_report().unwrap();
        assert!(report.contains("packets=1 ") && report.contains("mediaAfterGainPeak=10000 "), "{report}");
        assert!(report.contains("ttsSamples=2 ttsNonzero=2 ttsPeak=25000 "), "{report}");
        assert!(report.contains(&format!("payloadSamples={} payloadNonzero={} payloadPeak=32767 ", media.len(), media.len() - 1)), "{report}");
        assert!(audio.take_sent_pcm_report().is_none());
    }

    #[tokio::test]
    async fn saved_pcm_consumes_auxiliary_only_after_retry_delivery() {
        use std::os::{fd::OwnedFd, unix::net::UnixDatagram};
        for expires in [false, true] {
            let (tx, rx) = UnixDatagram::pair().unwrap();
            tx.set_nonblocking(true).unwrap();
            rx.set_nonblocking(true).unwrap();
            let mut wire = [0; 2048];
            while tx.send(&wire).is_ok() {}
            let fd: OwnedFd = tx.into();
            let mut audio = AudioOut::new_pcm(UdpSocket::from_std(fd.into()).unwrap(), None, [7; 32], 48_000);
            let pcm = [1000; SAMPLES_PER_PACKET * CHANNELS];
            audio.enable_sent_pcm_levels();
            let mut navigation = VecDeque::from([700; SAMPLES_PER_PACKET * CHANNELS]);
            let mut speech = VecDeque::from([77; SAMPLES_PER_PACKET * CHANNELS]);
            let due = Instant::now() + Duration::from_secs(1);
            for save in [true, false] {
                if !save {
                    if expires { audio.pending_pcm.as_mut().unwrap().expires = Instant::now(); }
                    while rx.recv(&mut wire).is_ok() {}
                }
                audio.send_main_tick_with_recovery(&pcm, None, None, due, None, Some(MainAudioMix {
                    navigation: &mut navigation, speech: Some(&mut speech), media_gain: 1.0,
                    gateway_prompts: &[], media_splice_gains: &[], navigation_levels: None,
                })).await.unwrap();
                if save { assert!(audio.take_sent_pcm_report().is_none()); }
                let pending = if save { pcm.len() } else { 0 };
                assert_eq!((navigation.len(), speech.len()), (pending, pending));
            }
            let report = audio.take_sent_pcm_report().unwrap();
            let packets = if expires { 1 } else { 2 };
            assert!(report.contains(&format!("packets={packets} mediaAfterGainSamples={} ", pcm.len() * packets)), "{report}");
            assert!(report.contains(&format!("ttsSamples={} ttsNonzero={} ttsPeak=700 ", pcm.len(), pcm.len())), "{report}");
            assert!(report.contains("payloadPeak=1777 "), "{report}");
            let first_sample = |wire: &mut [u8], nonce| {
                let size = rx.recv(wire).unwrap();
                let pcm = crate::crypto::chacha_open(&[7; 32], &nonce64(nonce), &wire[12..size - 8], &wire[4..12]).unwrap();
                i16::from_be_bytes(pcm[..2].try_into().unwrap())
            };
            assert_eq!(first_sample(&mut wire, 1), if expires { 1777 } else { 1000 });
            if !expires { assert_eq!(first_sample(&mut wire, 0), 1777); }
            assert!(rx.recv(&mut wire).is_err());
        }
    }

    #[tokio::test]
    async fn unsaved_live_pcm_keeps_navigation_and_speech_for_next_packet() {
        use std::os::{fd::OwnedFd, unix::net::UnixDatagram};
        let (tx, rx) = UnixDatagram::pair().unwrap();
        tx.set_nonblocking(true).unwrap();
        rx.set_nonblocking(true).unwrap();
        let mut wire = [0; 2048];
        while tx.send(&wire).is_ok() {}
        let fd: OwnedFd = tx.into();
        let mut audio = AudioOut::new_pcm(UdpSocket::from_std(fd.into()).unwrap(), None, [7; 32], 48_000);
        let media = [1000; SAMPLES_PER_PACKET * CHANNELS];
        let mut navigation = VecDeque::from([700; SAMPLES_PER_PACKET * CHANNELS]);
        let mut speech = VecDeque::from([77; SAMPLES_PER_PACKET * CHANNELS]);
        for stale in [true, false] {
            if !stale { while rx.recv(&mut wire).is_ok() {} }
            let due = Instant::now() - Duration::from_millis(if stale { 25 } else { 0 });
            audio.send_main_tick_with_recovery(&media, None, None, due, None, Some(MainAudioMix {
                navigation: &mut navigation, speech: Some(&mut speech), media_gain: 1.0,
                gateway_prompts: &[], media_splice_gains: &[], navigation_levels: None,
            })).await.unwrap();
            let expected = if stale { media.len() } else { 0 };
            assert_eq!((navigation.len(), speech.len()), (expected, expected));
            assert_eq!(audio.packets_sent(), u64::from(!stale));
            assert!(audio.pending_pcm.is_none());
        }
        let len = rx.recv(&mut wire).unwrap();
        let payload = crate::crypto::chacha_open(&[7; 32], &nonce64(1), &wire[12..len - 8], &wire[4..12]).unwrap();
        assert_eq!(i16::from_be_bytes(payload[..2].try_into().unwrap()), 1777);
    }

    #[tokio::test]
    async fn pcm_splice_survives_unsaved_expired_and_replaced_datagrams() {
        use std::os::fd::OwnedFd;
        use std::os::unix::net::UnixDatagram;

        for (failure, deferred, saved, replace) in [
            ("outside retry", false, false, false),
            ("outside retry during catch-up", true, false, false),
            ("expired", false, true, false),
            ("replaced", false, true, true),
        ] {
            let (tx, rx) = UnixDatagram::pair().unwrap();
            tx.set_nonblocking(true).unwrap();
            rx.set_nonblocking(true).unwrap();
            let mut wire = [0; 2048];
            while tx.send(&wire).is_ok() {}
            let fd: OwnedFd = tx.into();
            let mut audio = AudioOut::new_pcm(UdpSocket::from_std(fd.into()).unwrap(), None, [7; 32], 48_000);
            let samples = [1000; SAMPLES_PER_PACKET * CHANNELS];
            let mut navigation = VecDeque::new();
            let mut speech = VecDeque::new();
            let mut gains = [1.0; SAMPLES_PER_PACKET * 2];
            gains[30] = 0.0;
            let failed_frames = if deferred { SAMPLES_PER_PACKET * 2 } else { SAMPLES_PER_PACKET };
            let failed_samples = vec![1000; failed_frames * CHANNELS];
            let now = Instant::now();
            let due = if saved { now + Duration::from_secs(1) } else { now - Duration::from_millis(20) };
            let deadline = deferred.then(|| due - crate::audio_pacing::period(48_000) + Duration::from_millis(60));
            audio.send_main_tick_with_recovery(&failed_samples, None, deadline, due, None,
                Some(MainAudioMix { navigation: &mut navigation, speech: Some(&mut speech),
                    media_gain: 1.0, gateway_prompts: &[], media_splice_gains: &gains[..failed_frames], navigation_levels: None })).await.unwrap();
            assert_eq!(audio.pending_pcm.is_some(), saved, "{failure}");
            assert_eq!(audio.congestion_drops, if deferred { 2 } else { 1 }, "{failure}");
            if replace {
                audio.send_main_tick(&samples, None, None, due, None).await.unwrap();
                assert_eq!(audio.pcm_retry.replaced, 1);
            } else if let Some(packet) = &mut audio.pending_pcm {
                packet.expires = now;
            }
            while rx.recv(&mut wire).is_ok() {}

            navigation.extend(std::iter::repeat_n(700, samples.len()));
            speech.extend(std::iter::repeat_n(77, samples.len()));
            audio.send_main_tick_with_recovery(&samples, None, None, Instant::now(), None,
                Some(MainAudioMix { navigation: &mut navigation, speech: Some(&mut speech),
                    media_gain: 1.0, gateway_prompts: &[], media_splice_gains: &[1.0; SAMPLES_PER_PACKET], navigation_levels: None })).await.unwrap();

            let size = rx.recv(&mut wire).unwrap();
            let seq = 1 + u16::from(deferred || replace);
            assert_eq!(&wire[2..4], &seq.to_be_bytes(), "{failure}");
            assert_eq!(&wire[4..8], &(u32::from(seq) * SAMPLES_PER_PACKET as u32).to_be_bytes(), "{failure}");
            let payload = crate::crypto::chacha_open(&[7; 32], &nonce64(u64::from(seq)), &wire[12..size - 8], &wire[4..12]).unwrap();
            let sample = |frame: usize| {
                let index = frame * CHANNELS * 2;
                i16::from_be_bytes(payload[index..index + 2].try_into().unwrap())
            };
            assert_eq!(sample(0), 777, "{failure}");
            assert_eq!(sample(120), 1277, "{failure}");
            assert_eq!(sample(240), 1777, "{failure}");
        }
    }

    #[tokio::test]
    async fn pcm_splice_sent_on_retry_is_not_repeated_on_live_media() {
        use std::os::fd::OwnedFd;
        use std::os::unix::net::UnixDatagram;

        let (tx, rx) = UnixDatagram::pair().unwrap();
        tx.set_nonblocking(true).unwrap();
        rx.set_nonblocking(true).unwrap();
        let mut wire = [0; 2048];
        while tx.send(&wire).is_ok() {}
        let fd: OwnedFd = tx.into();
        let mut audio = AudioOut::new_pcm(UdpSocket::from_std(fd.into()).unwrap(), None, [7; 32], 48_000);
        let mut navigation = VecDeque::new();
        let samples = [1000; SAMPLES_PER_PACKET * CHANNELS];
        let due = Instant::now() + Duration::from_secs(1);
        let mut splice = [1.0; SAMPLES_PER_PACKET];
        splice[30] = 0.0;
        audio.send_main_tick_with_recovery(&samples, None, None, due, None,
            Some(MainAudioMix { navigation: &mut navigation, speech: None,
                media_gain: 1.0, gateway_prompts: &[], media_splice_gains: &splice, navigation_levels: None })).await.unwrap();
        while rx.recv(&mut wire).is_ok() {}

        for seq in [1u16, 0, 2] {
            if seq != 0 {
                audio.send_main_tick_with_recovery(&samples, None, None, due, None,
                    Some(MainAudioMix { navigation: &mut navigation, speech: None,
                        media_gain: 1.0, gateway_prompts: &[], media_splice_gains: &[1.0; SAMPLES_PER_PACKET],
                        navigation_levels: None })).await.unwrap();
            }
            let size = rx.recv(&mut wire).unwrap();
            assert_eq!(&wire[2..4], &seq.to_be_bytes());
            let pcm = crate::crypto::chacha_open(&[7; 32], &nonce64(u64::from(seq)), &wire[12..size - 8], &wire[4..12]).unwrap();
            assert_eq!(&pcm[..2], &1000i16.to_be_bytes());
            let offset = 30 * CHANNELS * 2;
            let expected = if seq == 0 { 0i16 } else { 1000i16 };
            assert_eq!(&pcm[offset..offset + 2], &expected.to_be_bytes());
        }
    }

    #[tokio::test]
    async fn pcm_retry_expires_skips_without_slack_and_dies_on_handover() {
        use std::time::{Duration, Instant};
        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        socket.connect(peer.local_addr().unwrap()).await.unwrap();
        let ownership = crate::buffered_ownership::BufferedOwnership::default();
        ownership.publish(true);
        let mut out = AudioOut::new_pcm(socket, None, [0; 32], 48000);
        out.pcm_ownership = Some(ownership.subscribe());
        let samples = [0; SAMPLES_PER_PACKET * CHANNELS];
        for case in 0..3 {
            let now = Instant::now();
            out.pending_pcm = Some(PendingPcm { levels: None, wire: vec![42], has_signal: false, seq: 7, diagnostic: None, payload_bytes: 1,
                expires: if case == 0 { now } else { now + Duration::from_secs(1) },
                ownership_generation: Some(0), cache_generation: None, splice: None, auxiliary_samples: (0, 0) });
            if case == 2 { ownership.publish(false); ownership.publish(true); }
            let due = if case == 1 { now - crate::audio_pacing::period(48000) } else { now };
            out.send_main_tick(&samples, None, None, due, None).await.unwrap();
            assert!(out.pending_pcm.is_none());
        }
        assert_eq!((out.pcm_retry.expired, out.pcm_retry.no_slack, out.pcm_retry.discarded), (1, 1, 1));
        assert_eq!(out.packets_sent(), 3);
        let report = out.take_pcm_retry_report().unwrap();
        assert!(report.contains("newWrites=3") && report.contains("retrySent=0"));
        assert!(out.take_pcm_retry_report().is_none());
    }

    #[tokio::test]
    async fn full_audio_socket_drops_one_tick_and_resumes_with_the_correct_clock() {
        use std::os::fd::OwnedFd;
        use std::os::unix::net::UnixDatagram;
        use std::{io::ErrorKind, time::Duration};

        // A connected datagram pair gives reproducible kernel backpressure without Wi-Fi loss.
        let (tx, rx) = UnixDatagram::pair().unwrap();
        tx.set_nonblocking(true).unwrap();
        rx.set_nonblocking(true).unwrap();
        while tx.send(&[0; 2048]).is_ok() {}
        let fd: OwnedFd = tx.into();
        let socket = UdpSocket::from_std(std::net::UdpSocket::from(fd)).unwrap();
        let mut sender = AudioOut::new(socket, None, [7; 32], 102);
        tokio::time::timeout(Duration::from_millis(100), sender.send_payload(&[42; 64], 1024, None))
            .await.expect("an unwritable data port must not hold the audio pump").unwrap();
        assert_eq!((sender.packets_sent(), sender.payload_bytes_sent()), (0, 0));
        assert_eq!(sender.congestion_drops, 1);
        let diagnostic = sender.take_udp_drop_report().expect("record the kernel rejection");
        assert!(diagnostic.contains("wouldBlock=1 enobufs=0"));
        assert!(diagnostic.contains(&format!("wouldBlockErrno={}", libc::EAGAIN)));
        assert!(sender.take_udp_drop_report().is_none());
        let mut wire = [0; 2048];
        loop {
            match rx.recv(&mut wire) {
                Ok(_) => continue,
                Err(e) if e.kind() == ErrorKind::WouldBlock => break,
                Err(e) => panic!("{e}"),
            }
        }
        sender.send_payload(&[43; 64], 1024, None).await.unwrap();
        let n = rx.recv(&mut wire).unwrap();
        assert_eq!(u16::from_be_bytes(wire[2..4].try_into().unwrap()), 1);
        assert_eq!(u32::from_be_bytes(wire[4..8].try_into().unwrap()), 1024);
        assert_eq!(u64::from_le_bytes(wire[n-8..n].try_into().unwrap()), 1);
        assert_ne!(wire[1] & 0x80, 0);
        assert_eq!((sender.packets_sent(), sender.payload_bytes_sent()), (1, 64));
    }

    #[test]
    fn udp_drop_report_keeps_enobufs_separate_from_would_block() {
        let mut drops = UdpDropWindow::default();
        drops.record(&std::io::Error::from_raw_os_error(libc::ENOBUFS), 12);
        drops.record(&std::io::Error::from_raw_os_error(libc::EAGAIN), 14);
        drops.record(&std::io::Error::from_raw_os_error(libc::ENOBUFS), 20);
        assert_eq!((drops.would_block, drops.enobufs), (1, 2));
        assert_eq!((drops.first_mono_ns, drops.last_mono_ns), (12, 20));
    }

    #[tokio::test]
    async fn measured_audio_bytes_exclude_rtp_crypto_overhead_and_failed_writes() {
        let receiver=UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let socket=UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let mut audio=AudioOut::new(socket,None,[0;32],102);
        assert_eq!(audio.codec_name(),"AAC");
        let payload=[1u8;32];
        assert!(audio.send_payload(&payload,1024,None).await.is_err());
        assert_eq!(audio.payload_bytes_sent(),0);
        let AudioTransport::Realtime(udp) = &audio.transport else { panic!("expected UDP"); };
        udp.connect(receiver.local_addr().unwrap()).await.unwrap();
        audio.send_payload(&payload,1024,None).await.unwrap();
        let mut packet=[0u8;128];
        let received=receiver.recv(&mut packet).await.unwrap();
        assert_eq!(received,payload.len()+12+16+8);
        assert_eq!(audio.payload_bytes_sent(),32);
        assert_eq!(audio.packets_sent(),1);
    }
}
