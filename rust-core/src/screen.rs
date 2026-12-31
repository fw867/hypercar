//! CarPlay 主屏视频发送端（屏幕流 TCP 推流，对照 cardeck `video/VideoSender.kt`）。
//!
//! 线格式：每条消息 = 128 字节明文头 + body。头部布局（Little-Endian）：
//!  - `[0..4)`  u32LE body 长度（VideoFrame 含 16B Poly1305 tag）
//!  - `[4]`     u8 opcode：0=VideoFrame，1=VideoConfig，2=KeepAlive，5=KeepAliveWithBody
//!  - `[6]`     u8 small_param[1]：AVC config=0x04；HEVC config=0x1e且[7]=1
//!  - `[5]`     HEVC VideoFrame=0x10；HEVC config body为hvc1 sample entry包含hvcC
//!  - `[8..16)` params[0]：NTP 32.32 LE 时间戳（VideoFrame 用 pts 换算；config/keepAlive 归零）
//!  - `[16..20)` params[1] 低 4 字节 = width f32 LE；`[20..24)` = height f32 LE
//!    （两者同属 params[1]，对照 cardeck `CONFIG_WIDTH_HEIGHT_OFFSET = 16` + 偏移+4；
//!      仅 VideoConfig 写，VideoFrame/keepAlive 归零）
//!  - `[120..124)` 0.0f32；`[124..128)` body 长度 f32 LE（仅 KeepAliveWithBody）
//!  - 其余全零
//!
//! 加密（对照 cardeck `airplay/StreamFrameCipher.kt` 与 catplay ScreenFrameCodec）：
//!  - VideoConfig / KeepAlive 恒为**明文**（两种加密形态下都不密封），不消耗帧计数；
//!  - VideoFrame：ChaCha 形态 = ChaCha20-Poly1305 密封「4 字节 BE 长度前缀的 NAL 序列」，
//!    AAD = 最终写出的那 128 字节头（头只能构造一次——AAD 若与线上字节不一致，
//!    对端解密必然失败）、nonce = nonce64(帧计数)，每帧自增；
//!  - VideoFrame：AES-CTR 形态（未配对会话）= 无 tag、长度不变，密钥流跨帧连续
//!    （每帧新建流实例会导致对端解出乱码）。
//!
//! 真车实测依据（cardeck 文档事实，改头部字段前必读）：
//!  - VideoConfig 缺 Encrypted flag（0x04）或缺 (width,height) 两个 f32 时，
//!    部分真车（Audi 4851）**会话不断、触摸正常、屏全黑**——车机把后续密封帧按
//!    明文 NAL 解析，日志里看不出任何错误（DiPlay/WinPlay 只读 body 不校验头，
//!    所以测试台一直正常，真车才暴露）；
//!  - 屏幕流 keepAlive 默认每 1 秒发一帧（明文，ccNC 首包为 屏幕流打开后 200ms）——它不是视频流量的备份，而是接收端
//!    独立的存活信号；缺失时 RECORD 后约 10s 整轮会话被 reset（2026-10-19 奥迪 3315
//!    两轮实测，视频/feedback/事件通道当时全都健康）。

use crate::crypto::{chacha_seal, nonce64, Aes128CtrStream};
use crate::timing::ntp_be;
use crate::video_format::VideoCodec;
use std::time::Duration;
use std::os::fd::AsRawFd;
use tokio::io::AsyncWriteExt;
use tokio::net::tcp::OwnedWriteHalf;
use crate::video_format::FrameOrigin;
use crate::rtsp::{checked_prefix, CheckedWrite};
use std::sync::Arc;

pub(crate) mod keyframe;

#[derive(Clone, Copy)]
enum VideoWrite<'a> {
    Instrument { check: CheckedWrite<'a>, first_write_budget: Duration, repeat_config: bool },
    External { check: CheckedWrite<'a> },
    M2ProPreview { check: CheckedWrite<'a> },
}

#[derive(Debug)]
pub(crate) struct InstrumentFirstWriteTimeout;

impl std::fmt::Display for InstrumentFirstWriteTimeout {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter.write_str("type111 first write timed out before writing any bytes")
    }
}

impl std::error::Error for InstrumentFirstWriteTimeout {}

pub(crate) enum RecoveryAccessUnit { Sync, Parameters, Skip }

/// While recovering a discontinuity, only configuration and a live random access unit are useful.
pub(crate) fn recovery_access_unit(codec: VideoCodec, data: &[u8], origin: FrameOrigin) -> RecoveryAccessUnit {
    let nals = annexb_nals(data);
    if origin == FrameOrigin::Live && keyframe::sync_frame(codec, &nals).is_some() {
        return RecoveryAccessUnit::Sync;
    }
    let is_parameter = |nal: &&[u8]| match codec {
        VideoCodec::H264 => matches!(nal_type(nal), 7 | 8),
        VideoCodec::Hevc => matches!(crate::hevc::nal_type(nal), Some(32..=34)),
    };
    if !nals.is_empty() && nals.iter().all(is_parameter) { RecoveryAccessUnit::Parameters }
    else { RecoveryAccessUnit::Skip }
}

/** 消息头定长。 */
const HEADER_LEN: usize = 128;
/** opcode：密封视频帧。 */
const OP_FRAME: u8 = 0;
/** opcode：明文 avcC / hvc1 配置。 */
const OP_CONFIG: u8 = 1;
/** opcode：keepAlive（空 body）。 */
const OP_KEEP_ALIVE: u8 = 2;
/** opcode：keepAlive + 统计体 body（车机 /info 声明 keepAliveSendStatsAsBody 时用）。 */
const OP_KEEP_ALIVE_WITH_BODY: u8 = 5;
/** ChaCha20-Poly1305 tag 长度。 */
const TAG_SIZE: usize = 16;

/**
 * 头部位标志（catplay `ScreenFlag`）：写进 `small_param[1]`（头部偏移 6）。
 * `Encrypted = 1<<2`：视频帧是密封的；VideoConfig 里**必须**声明，否则真车黑屏
 * （见模块文档）。
 */
const SCREEN_FLAG_ENCRYPTED: u8 = 0x04;

/** 屏幕流 keepAlive 间隔（catplay `DEFAULT_KEEP_ALIVE` = 1s）。 */
pub(crate) const KEEPALIVE_INTERVAL_MS: u64 = 1_000;
pub(crate) const CCNC_FIRST_KEEPALIVE_MS: u64 = 200;
const KEEPALIVE_LATE_MS: u128 = 500;

type SharedPipeline = parking_lot::Mutex<crate::pipeline::Pipeline>;

// Called with the modes lock held, before the gate reopens. Retire partial
// CarWith pictures first, then fence completed AUs queued before this grant.
pub(crate) fn m2pro_screen_returned(pipeline: &SharedPipeline, modes: &mut crate::modes::Modes, verified_handoff: bool) -> bool {
    if !modes.screen_owned() || !modes.m2pro_transport() { return false; }
    let p = pipeline.lock();
    // Invalidate the old sender under the grant lock, including a preview already
    // written after the 300 ms timeout. The new installation owns the sync request.
    if verified_handoff && p.m2pro_verified && modes.replace_m2pro_probe() {
        start_m2pro_window(&p, modes);
        return false;
    }
    // The first picture byte commits this transport, even if the TCP tail
    // is still blocked and the complete-frame counter hasn't advanced yet.
    if p.keyframe_trace.upgrade().is_some_and(|trace| trace.picture_started()) ||
        p.main_video_writes.upgrade().is_some_and(|writes| writes.load(std::sync::atomic::Ordering::Relaxed) != 0) {
        return false;
    }
    start_m2pro_window(&p, modes);
    true
}

// Both a temporary timeout grant and a formal Untake start at fresh input.
// The caller holds modes and pipeline through the gate and permit changes.
pub(crate) fn start_m2pro_window(p: &crate::pipeline::Pipeline, modes: &mut crate::modes::Modes) {
    if let Some(hub) = p.screen_source.as_ref().and_then(|hub| hub.upgrade()) {
        hub.mark_screen_returned();
    }
    modes.m2pro_return = Some(keyframe::ReturnWindow::new(modes.screen_grant_generation(), p.screen_source.is_some()));
}

pub(crate) fn retained_screen_changed(pipeline: &SharedPipeline, control: u64, allowed: bool, grant: u64) {
    let mut p = pipeline.lock();
    if let Some(trace) = installed_trace(&p, control) {
        if allowed {
            if let Some(hub) = p.screen_source.as_ref().and_then(|hub| hub.upgrade()) {
                hub.mark_screen_returned();
            }
        }
        trace.ownership_changed(allowed, grant, p.screen_source.is_some());
        if !allowed {
            p.main_video_connection = None;
            p.video_output_mode = None;
        }
    }
}

// Keep requests from the event reader bound to the same source, sender and
// grant through ACK dispatch and the CarLife CMD cooldown.
pub(crate) fn request_return_sync(pipeline: &SharedPipeline, control: u64, reason: &'static str,
    received: Option<&keyframe::ScreenReset>) -> bool {
    request_screen_sync(pipeline, control, reason, received, None)
}

fn request_screen_sync(pipeline: &SharedPipeline, control: u64, reason: &'static str,
    received: Option<&keyframe::ScreenReset>, ui: Option<(bool, bool)>) -> bool {
    let (trace, source, permit) = {
        let p = pipeline.lock();
        let Some(trace) = installed_trace(&p, control) else {
            return received.is_some() || p.control_trace_id.is_some_and(|id| id != control);
        };
        let config = match ui {
            Some((true, _)) => Some(keyframe::ConfigRequest::Lincoln),
            Some((false, promoted)) if p.m2pro_verified => Some(keyframe::ConfigRequest::M2Pro { promoted }),
            _ => None,
        };
        match trace.screen_sync(reason, received, config) {
            keyframe::SyncAction::Ordinary(permit) => {
                // Local producers keep their original sync callback. External
                // screen requests must never enter the unconditional source queue.
                if p.screen_source.is_none() { return !permit.claim_local_request(); }
                (trace, p.screen_source.clone(), permit)
            }
            keyframe::SyncAction::Suppress => return true,
            keyframe::SyncAction::Request(permit) => (trace, p.screen_source.clone(), permit),
        }
    };
    trace.request(reason);
    if let Some(source) = source {
        if let Some(hub) = source.upgrade() { hub.request_screen_keyframe(permit); }
    } else if permit.valid() {
        crate::emit_local_keyframe();
    }
    true
}

pub(crate) fn installed_trace(p: &crate::pipeline::Pipeline, control: u64) -> Option<Arc<keyframe::Trace>> {
    p.keyframe_trace.upgrade().filter(|t| p.control_trace_id == Some(control)
        && t.control == Some(control) && p.video_tcp.as_ref().is_some_and(|tcp| tcp.connection_id == t.connection))
}

pub(crate) fn observe_request_ui(
    pipeline: &parking_lot::Mutex<crate::pipeline::Pipeline>, control: u64, lincoln: bool, promoted: bool,
    received: Option<&keyframe::ScreenReset>,
) -> bool {
    if request_screen_sync(pipeline, control, "requestUI", received, Some((lincoln, promoted))) { return false; }
    observe_receiver_keyframe_request(pipeline, control, "requestUI");
    true
}

pub(crate) fn observe_receiver_keyframe_request(
    pipeline: &parking_lot::Mutex<crate::pipeline::Pipeline>, control: u64, reason: &'static str,
) {
    if let Some(trace) = receiver_trace(pipeline, control, reason) { trace.request(reason); }
}

fn receiver_trace(
    pipeline: &parking_lot::Mutex<crate::pipeline::Pipeline>, control: u64, reason: &'static str,
) -> Option<Arc<keyframe::Trace>> {
    let (engine, trace) = {
        let p = pipeline.lock();
        let trace = installed_trace(&p, control);
        (p.generation, trace)
    };
    if trace.is_none() { crate::emit_media_trace(keyframe::now_ms(), "keyframe_request",
        &format!("engine={engine} RTSP#{control} conn=none reason={reason} status=no_current_screen")); }
    trace
}

/** VideoConfig / keepAlive 的 params[0] 恒为零（只有 VideoFrame 才写 PTS）。 */
const ZERO_TS: [u8; 8] = [0u8; 8];

/** 屏幕流帧加密方式（AirPlay `et` 的两形态；未配对会话走 AesCtr）。 */
pub enum ScreenCipher {
    /** 已配对会话：ChaCha20-Poly1305 密封（16B tag）。 */
    ChaCha([u8; 32]),
    /** 未配对会话（et=NONE 时全零会话密钥）：AES-128-CTR 流式加密，密钥流跨帧连续。 */
    AesCtr(Aes128CtrStream),
}

// One unencrypted access unit, scoped to the temporary grant and this TCP sender.
struct M2ProPreview {
    annexb: Vec<u8>,
    captured: tokio::time::Instant,
    last_pts: u64,
}

/// 屏幕流发送器：持有 TCP 写半部（由调用方 `split_owned` 后传入）与加密形态。
pub struct ScreenSender {
    instrument_map: bool,
    instrument_connection: Option<u64>,
    instrument_config_at: Option<std::time::Instant>,
    instrument_tcp_elapsed: Duration,
    last_instrument_idr: Option<tokio::time::Instant>,
    instrument_idr_gap_ms: Option<u128>,
    instrument_probe: Option<(u64, i64)>,
    w: OwnedWriteHalf,
    cipher: ScreenCipher,
    /** ChaCha 帧计数（每帧自增；AES-CTR 形态不使用但照常计数，对齐参考实现）。 */
    frame_counter: u64,
    /** Source-reported encoded size; SPS dimensions take precedence in VideoConfig. */
    width: f32,
    height: f32,
    /// Diagnostic only: the old header-only stretch request is never applied to the wire.
    display_target: Option<(u32, u32)>,
    receiver_size: Option<(u32,u32)>,
    /** 车机 /info 声明 keepAliveSendStatsAsBody 时为 true → opcode=5 + 统计体。 */
    keep_alive_with_stats: bool,
    ccnc_keep_alive: bool,
    // Only a replacement after parking, until the first picture is written.
    ccnc_resume_link: Option<u64>,
    ccnc_deferred_sync: bool,
    /** 首包从 TCP 就绪起算，之后按上一次屏幕流 keepAlive 的时刻节流。 */
    last_keep_alive: tokio::time::Instant,
    /** 累计发送帧数（对外统计）。 */
    frames: u64,
    /** 累计发送明文字节数（bytes_per_second 简化口径）。 */
    bytes: u64,
    /** 两次 keepAlive 之间的帧数/字节数（统计体用，参考实现 ScreenSenderStats 同义）。 */
    frames_since_keep_alive: u64,
    bytes_since_keep_alive: u64,
    /** 已发 keepAlive 计数（诊断用；统计体接入 bplist 后供日志输出）。 */
    keep_alive_count: u64,
    opened: tokio::time::Instant,
    first_keep_alive_ms: Option<u128>,
    last_keep_alive_write: Option<tokio::time::Instant>,
    last_interval_ms: Option<u128>,
    max_interval_ms: Option<u128>,
    keyframe_trace: Option<Arc<keyframe::Trace>>,
    // Retain the lower bound even after the first IDR. A delayed encoder
    // callback must never resurrect a picture from before the latest grant.
    return_window: Option<keyframe::ReturnWindow>,
    pub(crate) live_start: bool,
    pub(crate) aibox_grant_guard: bool,
    /** 是否已发过 VideoConfig（未发前丢弃视频帧，对齐参考实现）。 */
    config_sent: bool,
    replay_config: bool,
    written_header_size: Option<(u32, u32)>,
    viewport_revision: u64,
    /** 当前源参数集（配置变化和分包缓存；codec切换时清空）。 */
    last_sps: Option<Vec<u8>>,
    last_pps: Option<Vec<u8>>,
    /** 首帧 NAL 类型只打印一次（诊断 H.264/H.265）。 */
    logged_first_frame: bool,
    codec: VideoCodec,
    hevc_allowed: bool,
    last_vps: Option<Vec<u8>>,
    waiting_idr: bool,
    last_sync_request: Option<tokio::time::Instant>,
    ownership: Option<std::sync::Arc<std::sync::atomic::AtomicBool>>,
    resource_grant: Option<(std::sync::Arc<parking_lot::Mutex<crate::modes::Modes>>,u64)>,
    retained_lifecycle: bool,
    retained_modes: Option<std::sync::Arc<parking_lot::Mutex<crate::modes::Modes>>>,
    m2pro_transport: bool,
    m2pro_preview: Option<M2ProPreview>,
    pub(crate) carwith_startup: Option<(Arc<crate::rtsp::CarWithStartup>, u64)>,
    pub(crate) transport_monitor: Option<crate::screen_session::TransportMonitor>,
    pub(crate) first_frame_written: Option<crate::screen_session::MainFrameSignal>,
    source_frames: u64,
    ownership_skips: u64,
    sync_skips: u64,
    written_idrs: u64,
    wire_bytes: u64,
    last_source: Option<tokio::time::Instant>,
    last_write: Option<tokio::time::Instant>,
    last_owner: Option<bool>,
    tcp_diagnostics: Option<(std::sync::Arc<parking_lot::Mutex<crate::pipeline::Pipeline>>,u64)>,
    tcp_monitor: Option<crate::tcp_diagnostics::TcpMonitor>,
    feedback_writes: Option<std::sync::Arc<std::sync::atomic::AtomicU64>>,
}

impl ScreenSender {
    /// 构造。宽高强制对齐到偶数（H.264 4:2:0 要求；奇数高度会让编码器首帧进错误态）。
    pub fn new(
        w: OwnedWriteHalf,
        cipher: ScreenCipher,
        width: u32,
        height: u32,
        keep_alive_with_stats: bool,
    ) -> Self {
        let even_width = (width / 2) * 2;
        let even_height = (height / 2) * 2;
        let opened = tokio::time::Instant::now();
        Self {
            w,
            cipher,
            frame_counter: 0,
            instrument_map: false,
            instrument_config_at: None,
            instrument_connection: None, last_instrument_idr: None, instrument_idr_gap_ms: None,
            instrument_tcp_elapsed: Duration::ZERO,
            instrument_probe: None,
            width: even_width as f32,
            height: even_height as f32,
            display_target: None,
            receiver_size: None,
            keep_alive_with_stats,
            ccnc_keep_alive: false,
            ccnc_resume_link: None,
            ccnc_deferred_sync: false,
            last_keep_alive: opened,
            opened, first_keep_alive_ms: None, last_keep_alive_write: None,
            last_interval_ms: None, max_interval_ms: None, keyframe_trace: None, return_window: None, live_start: false,
            aibox_grant_guard: false,
            frames: 0,
            bytes: 0,
            frames_since_keep_alive: 0,
            bytes_since_keep_alive: 0,
            keep_alive_count: 0,
            config_sent: false, replay_config: false,
            written_header_size: None,
            viewport_revision: 0,
            last_sps: None,
            last_pps: None,
            logged_first_frame: false,
            codec: VideoCodec::H264,
            hevc_allowed: false,
            last_vps: None,
            waiting_idr: true,
            last_sync_request: None,
            ownership: None,
            resource_grant: None,
            retained_lifecycle: false,
            retained_modes: None,
            m2pro_transport: false,
            m2pro_preview: None,
            carwith_startup: None,
            transport_monitor: None,
            first_frame_written: None,
            source_frames: 0,
            ownership_skips: 0,
            sync_skips: 0,
            written_idrs: 0,
            wire_bytes: 0,
            last_source: None,
            last_write: None,
            last_owner: None,
            tcp_diagnostics: None,
            tcp_monitor: None,
            feedback_writes: None,
        }
    }

    pub(crate) fn mark_instrument_map(&mut self) { self.instrument_map = true; }

    pub(crate) fn instrument_config_at(&self) -> Option<std::time::Instant> {
        self.instrument_config_at
    }

    // Arm the existing checked config + IDR path. Never write from the showUI
    // callback or restart the socket's frame counter.
    pub(crate) fn rearm_instrument_config(&mut self) {
        if self.instrument_map && self.config_sent {
            self.replay_config = true;
            self.waiting_idr = true;
        }
    }

    pub(crate) fn set_instrument_connection(&mut self, connection: i64) {
        self.instrument_connection = Some(connection as u64);
    }

    pub(crate) fn mark_instrument_probe(&mut self, trace: u64, connection: i64) {
        self.mark_instrument_map();
        self.instrument_probe = Some((trace, connection));
    }

    pub(crate) fn connection_id(&self) -> Option<u64> {
        self.tcp_diagnostics.as_ref().map(|(_, id)| *id)
    }

    // Numeric streamConnectionID can be reused. This token lives exactly
    // as long as this sender, without keeping its socket alive.
    pub(crate) fn writer_token(&self) -> Option<std::sync::Weak<std::sync::atomic::AtomicU64>> {
        self.feedback_writes.as_ref().map(Arc::downgrade)
    }

    fn owns_video_slot(&self, p: &crate::pipeline::Pipeline, id: u64) -> bool {
        p.video_tcp.as_ref().is_some_and(|tcp| tcp.connection_id == id) &&
            (!self.aibox_grant_guard || (self.keyframe_trace.as_ref().is_some_and(|t| t.control == p.control_trace_id)
                && self.feedback_writes.as_ref().is_some_and(|w| Arc::as_ptr(w) == p.main_video_writes.as_ptr())))
    }

    // SETUP may open a socket before the pump accepts its grant. Only an installed
    // sender can service a receiver request on this engine.
    pub(crate) fn activate_keyframe_trace(&mut self) {
        if let Some((trace, id)) = &self.carwith_startup {
            trace.installed(*id, self.opened);
        }
        if let Some(monitor) = &self.transport_monitor {
            monitor.control.main_screen_installed(monitor.connection_id, self.opened);
        }
        if let (Some((pipeline, id)), Some(trace)) = (&self.tcp_diagnostics, &self.keyframe_trace) {
            let mut p = pipeline.lock();
            if p.control_trace_id == trace.control && self.owns_video_slot(&p, *id) {
                // #433: a complete parking cycle can fit between TCP open and
                // installation. After publication, retained_screen_changed
                // advances the floor under this same lock on each return.
                if self.live_start && !self.aibox_grant_guard && (!self.ccnc_keep_alive || self.return_window.is_none()) {
                    self.return_window = Some(keyframe::ReturnWindow::new(0, p.screen_source.is_some()));
                }
                p.keyframe_trace = Arc::downgrade(trace);
            }
        }
    }

    fn current_keyframe_trace(&self) -> Option<&keyframe::Trace> {
        let trace = self.keyframe_trace.as_deref()?;
        let p = self.tcp_diagnostics.as_ref()?.0.lock();
        (p.control_trace_id == trace.control
            && self.owns_video_slot(&p, trace.connection)).then_some(trace)
    }

    pub(crate) fn note_keyframe_request(&self, reason: &'static str) {
        if let Some(trace) = self.current_keyframe_trace() { trace.request(reason); }
    }

    // Check before parsing an input's parameter sets or switching the output
    // codec. The final write still checks again if ownership changes meanwhile.
    pub(crate) fn stale_for_return(&self, at: Option<tokio::time::Instant>, pts_us: u64,
        origin: FrameOrigin, codec: VideoCodec, data: &[u8]) -> bool {
        let pending = self.keyframe_trace.as_ref().and_then(|trace| trace.pending_return());
        let Some(window) = pending.or(self.return_window).or_else(|| self.m2pro_start_window()) else { return false; };
        if window.accepts(at, pts_us, origin) { return false; }
        // Standalone cached parameters can be required to decode a new bare IDR.
        // Never feed a stale picture or its bundled parameters to the converter.
        origin != FrameOrigin::Cached ||
            !matches!(recovery_access_unit(codec, data, origin), RecoveryAccessUnit::Parameters)
    }

    fn m2pro_start_window(&self) -> Option<keyframe::ReturnWindow> {
        if !self.m2pro_transport || self.written_idrs != 0 { return None; }
        let (modes, revision) = self.resource_grant.as_ref()?;
        let m = modes.lock();
        m.m2pro_return.filter(|_| m.can_write_main(*revision))
    }

    pub(crate) fn fresh_return_grant(&self, queued_at: Option<tokio::time::Instant>, pts_us: u64, origin: FrameOrigin) -> Option<u64> {
        self.keyframe_trace.as_ref()?.pending_return().or_else(|| self.m2pro_start_window())
            .filter(|window| window.accepts(queued_at, pts_us, origin)).map(|window| window.grant)
    }

    pub(crate) fn retry_return_sync(&self, grant: u64, at: Option<tokio::time::Instant>, pts_us: u64, origin: FrameOrigin) {
        let Some(trace) = self.current_keyframe_trace() else { return; };
        let (Some(control), Some((pipeline, _))) = (trace.control, &self.tcp_diagnostics) else { return; };
        let token = trace.reset_token();
        if self.fresh_return_grant(at, pts_us, origin) == Some(grant) {
            request_return_sync(pipeline, control, "await_config_idr", Some(&token));
        }
    }

    // Run on the existing one-second heartbeat. No timer can outlive this sender.
    fn retry_idle_m2pro_start(&self) {
        if self.written_idrs != 0 || !self.session_is_live() { return; }
        let Some(trace) = self.current_keyframe_trace() else { return; };
        let (Some(control), Some((pipeline, _))) = (trace.control, &self.tcp_diagnostics) else { return; };
        let Some(token) = trace.m2pro_idle_retry() else { return; };
        if !request_return_sync(pipeline, control, "await_config_idr", Some(&token)) {
            crate::emit_local_keyframe();
        }
    }

    pub(crate) fn observe_source_sync(&self, data: &[u8], pts_us: u64, codec: VideoCodec, origin: FrameOrigin, queue_age_ms: Option<u64>) {
        let cutoff = self.keyframe_trace.as_ref().map_or(0, |t| t.watermark());
        if cutoff == 0 { return; }
        if let (Some(frame), Some(trace)) = (keyframe::sync_frame(codec, &annexb_nals(data)), self.current_keyframe_trace()) {
            trace.source(cutoff, codec, frame, pts_us, origin, queue_age_ms);
        }
    }

    fn video_log(&self, message: std::fmt::Arguments<'_>) {
        let channel = if self.instrument_map { "CLUSTER" } else { "VIDEO" };
        crate::emit_log(&format!("{channel}: {message}"));
    }

    pub fn attach_diagnostics(&mut self,pipeline:std::sync::Arc<parking_lot::Mutex<crate::pipeline::Pipeline>>,connection_id:u64) {
        self.tcp_monitor.take();
        let snapshot = crate::tcp_diagnostics::TcpSnapshot::capture(self.w.as_ref().as_raw_fd(),connection_id);
        let writes = std::sync::Arc::new(std::sync::atomic::AtomicU64::new(self.frames));
        {
            let mut p = pipeline.lock();
            let trace = Arc::new(keyframe::Trace::new(p.generation, p.control_trace_id, connection_id));
            p.retire_keyframe_trace();
            self.keyframe_trace = Some(trace);
            if let Some(stats) = &p.source_cadence { stats.lock().bind(Some(connection_id)); }
            p.video_tcp = Some(snapshot);
            p.main_video_writes = std::sync::Arc::downgrade(&writes);
            if let Some(diag) = &mut p.aibox {
                diag.hint = "replacement";
                diag.feedback = None;
            }
            p.main_video_projection_trace = None;
            p.main_video_connection = None;
            p.set_screen_config_size(None);
            p.video_format = None;
            p.video_output_mode = None;
        }
        let aibox_writer = self.aibox_grant_guard.then(|| Arc::downgrade(&writes));
        self.tcp_monitor=Some(crate::tcp_diagnostics::TcpMonitor::start(self.w.as_ref().as_raw_fd(),connection_id,pipeline.clone(),aibox_writer));
        self.tcp_diagnostics=Some((pipeline,connection_id));
        self.feedback_writes=Some(writes);
    }
    fn invalidate_touch_config(&self) {
        if let Some((pipeline, id)) = &self.tcp_diagnostics {
            let mut p = pipeline.lock();
            if p.viewport_revision == self.viewport_revision &&
                self.owns_video_slot(&p, *id) {
                p.withdraw_viewport();
                p.set_screen_config_size(None);
            }
        }
    }

    fn publish_format(&mut self, sps_size: Option<(u32,u32)>, header_size: Option<(u32,u32)>) {
        self.written_header_size = header_size;
        self.invalidate_touch_config();
        if let Some((pipeline,id)) = &self.tcp_diagnostics {
            let mut p = pipeline.lock();
            if p.viewport_revision == self.viewport_revision &&
                self.owns_video_slot(&p, *id) {
                p.video_output_mode = None;
                p.video_format = sps_size.map(|(width,height)| crate::pipeline::VideoFormat {
                    width, height, codec: self.codec.as_str()
                });
            }
        }
    }

    pub(crate) fn written_header_size(&self) -> Option<(u32, u32)> { self.written_header_size }

    pub(crate) fn set_viewport_revision(&mut self, revision: u64) {
        self.viewport_revision = revision;
    }
    fn publish_main_video_ready(&self, ready: bool) {
        if let Some((pipeline, id)) = &self.tcp_diagnostics {
            let mut p = pipeline.lock();
            if self.owns_video_slot(&p, *id) {
                // A record already started on TCP has to finish. Its completion cannot
                // publish readiness for a newer grant or undo a receiver Take.
                if ready && self.keyframe_trace.as_ref().is_some_and(|t| !t.can_publish_picture()) { return; }
                p.main_video_connection = ready.then(|| crate::pipeline::MainVideoConnection {
                    id: *id, resource_grant: self.resource_grant.clone(),
                });
                if !ready { p.video_output_mode = None; }
            }
        }
    }
    fn sample_tcp(&self) {
        if let Some((pipeline,id))=&self.tcp_diagnostics {
            let snapshot=crate::tcp_diagnostics::TcpSnapshot::capture(self.w.as_ref().as_raw_fd(),*id);
            let mut p=pipeline.lock();
            if self.owns_video_slot(&p, *id) {p.video_tcp=Some(snapshot);}
        }
    }

    pub fn transport_diagnostics(&self) -> String {
        self.sample_tcp();
        self.tcp_diagnostics.as_ref().and_then(|(pipeline,id)| {
            let p = pipeline.lock();
            p.video_tcp.as_ref().filter(|_| self.owns_video_slot(&p, *id)).map(|s| s.summary())
        })
            .unwrap_or_else(||"TCP diagnostics unavailable".into())
    }

    /// Actual source size (also used by engine to detect encoder changes).
    pub fn size(&self) -> (u32, u32) {
        (self.width as u32, self.height as u32)
    }
    pub fn set_receiver_size(&mut self,size:(u32,u32)) {self.receiver_size=(size.0>=2 && size.1>=2).then_some(size);}
    pub fn receiver_size(&self)->Option<(u32,u32)> {self.receiver_size}

    /// Preserve old configuration for diagnostics, but never falsify encoded dimensions.
    pub fn set_display_target(&mut self, width: u32, height: u32) {
        self.display_target = if width >= 2 && height >= 2 {
            Some((width, height))
        } else {
            None
        };
        self.video_log(format_args!("header-only stretch suspended requested={:?}; config follows encoded SPS/source", self.display_target));
    }

    pub fn reset_source(&mut self) {
        self.m2pro_preview = None;
        if self.m2pro_transport { self.return_window = None; }
        self.video_log(format_args!("reset source {}", self.diagnostics()));
        self.publish_format(None, None);
        self.config_sent = false;
        self.replay_config = false;
        self.last_vps = None; self.last_sps = None; self.last_pps = None;
        self.waiting_idr = true; self.last_sync_request = None;
        self.logged_first_frame = false;
    }

    pub fn hevc_allowed(&self)->bool {self.hevc_allowed}
    pub fn set_hevc_allowed(&mut self, allowed: bool) {
        self.hevc_allowed = allowed;
        if !allowed && self.codec == VideoCodec::Hevc {
            self.codec = VideoCodec::H264;
            self.reset_source();
        }
    }

    pub fn set_video_codec(&mut self, codec: VideoCodec) -> std::io::Result<()> {
        if codec == VideoCodec::Hevc && !self.hevc_allowed {
            return Err(std::io::Error::new(std::io::ErrorKind::Unsupported,"HEVC was not enabled by the receiver"));
        }
        if self.codec != codec {self.codec=codec;self.reset_source();}
        Ok(())
    }

    pub fn set_ownership(&mut self, owner: std::sync::Arc<std::sync::atomic::AtomicBool>) {
        self.ownership = Some(owner);
        self.observe_owner();
    }

    pub(crate) fn replacing_m2pro_probe(&self) -> bool {
        self.m2pro_transport && self.resource_grant.as_ref().is_some_and(|(modes, old)| {
            let m = modes.lock();
            m.m2pro_replacement() && m.main_transport_generation() != *old
        })
    }

    pub(crate) fn enable_retained_lifecycle(&mut self) {
        self.retained_lifecycle = true;
    }

    pub(crate) fn is_retained_lifecycle(&self) -> bool {
        self.retained_lifecycle
    }

    // Called by the pump with the grant locked, after the old socket was dropped.
    pub(crate) fn try_resume_ccnc_video(&mut self) -> bool {
        if !self.retained_lifecycle || self.current_keyframe_trace().is_none() { return false; }
        let Some((pipeline, _)) = &self.tcp_diagnostics else { return false; };
        let Some(gate) = &self.ownership else { return false; };
        let link = pipeline.lock().wifi_id;
        // A new claim or low-speed sample can arrive while InstallIfOwned is queued.
        let Some(monitor) = &self.transport_monitor else { return false; };
        if monitor.control.without_pending_ccnc_claim(|| {
            crate::wifi_iap2::while_ccnc_parking_clear(link, || {
                gate.store(true, std::sync::atomic::Ordering::Release);
            })
        }).flatten().is_none() { return false; }
        self.ccnc_resume_link = Some(link);
        self.live_start = true;
        // The receiver's Unborrow did not reopen the old trace. Invalidate
        // queued source RESETs here, before requesting a live frame on the new one.
        if let Some(hub) = pipeline.lock().screen_source.as_ref().and_then(|hub| hub.upgrade()) {
            hub.mark_screen_returned();
        }
        true
    }

    pub(crate) fn set_retained_modes(&mut self, modes: Arc<parking_lot::Mutex<crate::modes::Modes>>, grant: u64) {
        if self.aibox_grant_guard || (self.ccnc_keep_alive && self.live_start) {
            // Capture the installation grant, not the current owner at the
            // time the encoder eventually supplies its first picture.
            let external = self.tcp_diagnostics.as_ref().is_some_and(|(p, _)| p.lock().screen_source.is_some());
            self.return_window = Some(keyframe::ReturnWindow::new(grant, external));
        }
        self.retained_modes = Some(modes);
    }

    pub fn set_resource_grant(&mut self, modes:Arc<parking_lot::Mutex<crate::modes::Modes>>, revision:u64, m2pro: bool) {
        // Do not observe here: installation validates while holding the same arbitration lock.
        self.resource_grant=Some((modes,revision));
        self.m2pro_transport = m2pro;
    }

    pub(crate) fn session_is_live(&self) -> bool {
        self.transport_monitor.as_ref().is_none_or(|monitor|
            !monitor.shutdown.requested() && monitor.control.session_is_live())
    }

    pub(crate) fn transport_for(&self, revision: u64) -> Option<crate::screen_session::GrantedTransport> {
        self.transport_monitor.as_ref().map(|monitor| crate::screen_session::GrantedTransport {
            revision, connection_id: monitor.connection_id,
        })
    }

    pub(crate) fn report_transport_failure(&self, error: &std::io::Error) {
        // Invalid codec data also returns io::Error from the frame path. Reopening
        // TCP can only help a socket write failure or its progress deadline.
        if error.raw_os_error().is_none() && !matches!(error.kind(),
            std::io::ErrorKind::TimedOut | std::io::ErrorKind::WriteZero |
            std::io::ErrorKind::BrokenPipe | std::io::ErrorKind::ConnectionReset |
            std::io::ErrorKind::ConnectionAborted | std::io::ErrorKind::NotConnected) { return; }
        if let Some(monitor) = &self.transport_monitor {
            let revision = self.resource_grant.as_ref().map(|(_, revision)| *revision)
                .or_else(|| self.retained_modes.as_ref().map(|modes| modes.lock().main_transport_generation()));
            if let Some(revision) = revision {
                monitor.failures.send_replace(self.transport_for(revision));
            }
        }
    }

    fn while_ccnc_first_clear<T>(&self, write: impl FnOnce() -> T) -> Option<T> {
        self.transport_monitor.as_ref()?.control.without_pending_ccnc_claim(|| {
            match self.ccnc_resume_link {
                Some(link) => crate::wifi_iap2::while_ccnc_parking_clear(link, write),
                None => Some(write()),
            }
        }).flatten()
    }

    // A static source may not send any deltas after the first IDR was vetoed.
    // Reuse the sender heartbeat and the same retry budget as the delta path.
    fn retry_deferred_ccnc_sync(&mut self) {
        if self.last_sync_request.is_some_and(|at| at.elapsed() < Duration::from_secs(1))
            || !self.session_is_live()
            || self.ownership.as_ref().is_some_and(|v| !v.load(std::sync::atomic::Ordering::Acquire)) {
            return;
        }
        let Some(trace) = self.current_keyframe_trace() else { return; };
        let (Some(control), Some((pipeline, _))) = (trace.control, &self.tcp_diagnostics) else { return; };
        let token = trace.reset_token();
        {
            let Some(m) = self.retained_modes.as_ref().and_then(|m| m.try_lock()) else { return; };
            if !m.main_video_allowed() || self.return_window.is_some_and(|w| !m.can_restore_screen(w.grant))
                || self.while_ccnc_first_clear(|| ()).is_none() { return; }
        }
        if !request_return_sync(pipeline, control, "await_config_idr", Some(&token)) {
            crate::emit_local_keyframe();
        }
        self.last_sync_request = Some(tokio::time::Instant::now());
    }

    fn observe_owner(&mut self) -> bool {
        let owned = self.ownership.as_ref().map(|v| v.load(std::sync::atomic::Ordering::Acquire)).unwrap_or(true)
            && self.resource_grant.as_ref().map(|(modes,revision)|modes.lock().can_write_main(*revision)).unwrap_or(true)
            && self.retained_modes.as_ref().map(|modes| modes.lock().main_video_allowed()).unwrap_or(true);
        if self.last_owner != Some(owned) {
            let was_paused = self.last_owner == Some(false);
            self.video_log(format_args!("screen gate video_allowed={owned} written_frames={} source_units={} (local arbitration; not receiver display confirmation)", self.frames, self.source_frames));
            self.last_owner = Some(owned);
            if !owned {
                self.publish_main_video_ready(false);
                self.waiting_idr = true;
            } else if was_paused && self.retained_lifecycle && self.config_sent {
                self.replay_config = true;
                self.waiting_idr = true;
            }
        }
        owned
    }

    pub fn diagnostics(&self) -> String {
        self.sample_tcp();
        let age = |t: Option<tokio::time::Instant>| t.map(|v| v.elapsed().as_millis() as i64).unwrap_or(-1);
        format!("source_units={} skipped_owner={} skipped_sync={} tcp_written_frames={} tcp_written_bytes={} payload_bytes={} written_idrs={} config={} waiting_idr={} video_allowed={:?} source_age_ms={} write_age_ms={} {} receiver_display=unknown",
            self.source_frames, self.ownership_skips, self.sync_skips, self.frames, self.wire_bytes,
            self.bytes, self.written_idrs, self.config_sent, self.waiting_idr, self.last_owner,
            age(self.last_source), age(self.last_write), self.instrument_connection.map_or_else(
                || self.keepalive_summary(), |connection| {
                    // Sample the owned type 111 socket only at progress/release, never via the main monitor.
                    let tcp = crate::tcp_diagnostics::TcpSnapshot::capture(self.w.as_ref().as_raw_fd(), connection);
                    let elapsed = self.opened.elapsed();
                    format!("{} sender_age_ms={} avg_write_fps={:.2} idr_gap_ms={} idr_age_ms={}",
                        tcp.summary(), elapsed.as_millis(), self.frames as f64 / elapsed.as_secs_f64().max(0.001),
                        self.instrument_idr_gap_ms.map_or(-1, |n| n as i128), age(self.last_instrument_idr))
                }))
    }

    fn keepalive_summary(&self) -> String {
        let mode = if self.keep_alive_with_stats { "stats" } else { "empty" };
        let ms = |value: Option<u128>| value.map_or(-1, |v| v as i128);
        format!("conn={} keepalive_mode={mode} keepalive_writes={} first_keepalive_ms={} last_interval_ms={} max_interval_ms={} keepalive_age_ms={} sender_age_ms={}",
            self.connection_id().map_or_else(|| "none".into(), |id| id.to_string()), self.keep_alive_count,
            ms(self.first_keep_alive_ms), ms(self.last_interval_ms), ms(self.max_interval_ms),
            ms(self.last_keep_alive_write.map(|at| at.elapsed().as_millis())), self.opened.elapsed().as_millis())
    }

    pub fn set_size(&mut self, width: u32, height: u32) {
        let w = (width / 2) * 2;
        let h = (height / 2) * 2;
        if w < 2 || h < 2 {
            return;
        }
        if w as f32 != self.width || h as f32 != self.height {
            self.m2pro_preview = None;
            crate::emit_log(&format!(
                "VIDEO: 编码源 {}x{} → {w}x{h} display_target={:?}",
                self.width as u32, self.height as u32, self.display_target
            ));
            self.config_sent = false;
            self.replay_config = false;
            self.waiting_idr = true;
            self.last_sync_request = None;
            self.width = w as f32;
            self.height = h as f32;
        }
    }

    /// 发送 VideoConfig（明文 avcC body）。
    ///
    /// 头部必须与 catplay `ScreenFrame::config` 一致：`small_param[1] |= Encrypted(0x04)`
    /// 声明「后续视频帧是密封的」、params[1] = (width, height) 两个 f32 LE（车机据此
    /// 建立解码器画布）、params[0] 归零（config 不带 PTS）。缺任何一项 → 真车黑屏。
    #[cfg(test)]
    pub async fn send_config(&mut self, avcc: &[u8]) -> std::io::Result<()> {
        if self.codec!=VideoCodec::H264 {return Err(std::io::Error::new(std::io::ErrorKind::InvalidInput,"AVC configuration supplied for HEVC source"));}
        let size=crate::h264::avcc_dimensions(avcc);
        self.write_config(avcc,size,None).await.map(|_| ())
    }

    // The car can take back the screen while TCP is blocked, including between
    // config and IDR. Only hold the modes lock for the nonblocking write.
    async fn write_m2pro_record(&self, bytes: &[u8], keepalive: bool, source: Option<CheckedWrite<'_>>,
        picture: Option<&keyframe::ScreenReset>)
        -> std::io::Result<bool> {
        let Some((modes, revision)) = &self.resource_grant else { return Ok(false); };
        let mut offset = 0;
        while offset < bytes.len() {
            let check = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
                let Some(m) = modes.try_lock() else { return Some(Err(std::io::ErrorKind::ResourceBusy.into())); };
                let allowed = if keepalive { m.can_open_main(*revision) } else { m.can_write_main(*revision) };
                if !allowed || !self.session_is_live() { return None; }
                if offset == 0 {
                    if let Some(trace) = self.keyframe_trace.as_ref().filter(|_| picture.is_some()) {
                        return self.write_picture_prefix(trace, picture, source, write);
                    }
                    if let Some(current) = source { return current(write); }
                }
                Some(write())
            };
            match checked_prefix(&self.w, &bytes[offset..], &check).await? {
                Some(n) => offset += n,
                None if offset == 0 => return Ok(false),
                // A partial record cannot be reused. Retire this socket and
                // let resource reconciliation perform its normal TEARDOWN.
                None => return Err(std::io::ErrorKind::ConnectionAborted.into()),
            }
        }
        Ok(true)
    }

    fn write_picture_prefix(&self, trace: &keyframe::Trace, picture: Option<&keyframe::ScreenReset>,
        source: Option<CheckedWrite<'_>>, write: &mut dyn FnMut() -> std::io::Result<usize>)
        -> Option<std::io::Result<usize>> {
        // Source/viewport lock precedes the trace lock, as in the event reader.
        let grant = self.return_window.map(|w| w.grant);
        let Some(check) = source else { return trace.try_prefix(grant, picture, write); };
        let mut revoked = false;
        let result = check(&mut || trace.try_prefix(grant, picture, write).unwrap_or_else(|| {
            revoked = true;
            Err(std::io::ErrorKind::Interrupted.into())
        }));
        if revoked { None } else { result }
    }

    async fn write_video_record(&mut self, bytes: &[u8], scope: Option<VideoWrite<'_>>,
        picture: Option<&keyframe::ScreenReset>) -> std::io::Result<bool> {
        if self.m2pro_transport {
            let check = match scope {
                Some(VideoWrite::External { check } | VideoWrite::M2ProPreview { check }) => Some(check),
                _ => None,
            };
            return self.write_m2pro_record(bytes, false, check, picture).await;
        }
        let instrument_start = matches!(scope, Some(VideoWrite::Instrument { .. })).then(std::time::Instant::now);
        let retained = self.keyframe_trace.as_ref().filter(|_| self.resource_grant.is_none());
        if self.aibox_grant_guard && retained.is_none() { return Ok(false); }
        let offset = if let Some(trace) = retained {
            let source = if let Some(VideoWrite::External { check }) = scope { Some(check) } else { None };
            let check = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
                if self.aibox_grant_guard {
                    let Some(m) = self.retained_modes.as_ref()?.try_lock() else {
                        return Some(Err(std::io::ErrorKind::ResourceBusy.into()));
                    };
                    if !m.can_restore_screen(self.return_window?.grant) || !self.session_is_live() { return None; }
                    return self.write_picture_prefix(trace, picture, source, write);
                }
                // An unapplied claim revokes this picture. Waiting here would
                // count a slow business ACK against the TCP progress timeout.
                if self.ccnc_keep_alive && self.frames == 0 {
                    let Some(m) = self.retained_modes.as_ref()?.try_lock() else {
                        return Some(Err(std::io::ErrorKind::ResourceBusy.into()));
                    };
                    if !self.session_is_live() || !m.main_video_allowed() ||
                        self.return_window.is_some_and(|w| !m.can_restore_screen(w.grant)) { return None; }
                    // Serialize only try_write with the parser, after the
                    // source and trace locks. Never interrupt a partial record.
                    let mut revoked = false;
                    let result = self.write_picture_prefix(trace, picture, source, &mut || {
                        self.while_ccnc_first_clear(&mut *write).unwrap_or_else(|| {
                            revoked = true;
                            Err(std::io::ErrorKind::Interrupted.into())
                        })
                    });
                    return if revoked { None } else { result };
                }
                self.write_picture_prefix(trace, picture, source, write)
            };
            checked_prefix(&self.w, bytes, &check).await?
        } else { match scope {
            None => {
                self.w.write_all(bytes).await?;
                return Ok(true);
            }
            Some(VideoWrite::Instrument { check, first_write_budget, .. }) => {
                tokio::time::timeout(first_write_budget, checked_prefix(&self.w, bytes, check))
                    .await.map_err(|_| std::io::Error::new(std::io::ErrorKind::TimedOut, InstrumentFirstWriteTimeout))??
            }
            Some(VideoWrite::External { check }) => checked_prefix(&self.w, bytes, check).await?,
            Some(VideoWrite::M2ProPreview { .. }) => return Ok(false),
        }};
        let Some(offset) = offset else {
            if self.ccnc_keep_alive && self.frames == 0 { self.ccnc_deferred_sync = true; }
            return Ok(false);
        };
        if offset < bytes.len() {
            // A started record must be completed even after its source is retired.
            if matches!(scope, Some(VideoWrite::Instrument { .. })) {
                let fd = self.w.as_ref().as_raw_fd();
                crate::screen_write::with_progress(self.w.write_all(&bytes[offset..]), || {
                    crate::tcp_diagnostics::TcpSnapshot::capture(fd, 0).acked_bytes
                }).await?;
            } else {
                self.w.write_all(&bytes[offset..]).await?;
            }
        }
        if let Some(start) = instrument_start { self.instrument_tcp_elapsed += start.elapsed(); }
        Ok(true)
    }

    async fn write_config(&mut self, avcc: &[u8], sps_size: Option<(u32,u32)>, scope: Option<VideoWrite<'_>>)
        -> std::io::Result<bool> {
        if let Some((trace, connection)) = self.instrument_probe {
            let (width, height) = self.size();
            if sps_size != Some((width, height)) {
                crate::emit_log(&format!("CLUSTER-PROBE: RTSP#{trace} rejected type111 config connection={connection} canvas={width}x{height} sps={sps_size:?}"));
                return Err(std::io::Error::new(std::io::ErrorKind::InvalidData, "probe SPS does not match its canvas"));
            }
        }
        let mut header = build_header(OP_CONFIG, avcc.len(), &ZERO_TS);
        header[6] = SCREEN_FLAG_ENCRYPTED;
        if self.codec == VideoCodec::Hevc {header[6]=0x1e;header[7]=1;}
        // params[1]（偏移 16）里是**两个** f32：width 在 16..20、height 在 20..24。
        // 曾把 height 写到 24..28（误当 params[2]），车机读到的画布高度成 0 → 黑屏/错缩放。
        let (display_w, display_h) = sps_size.unwrap_or_else(|| self.size());
        header[16..20].copy_from_slice(&(display_w as f32).to_le_bytes());
        header[20..24].copy_from_slice(&(display_h as f32).to_le_bytes());
        let mut wire = Vec::with_capacity(HEADER_LEN + avcc.len());
        wire.extend_from_slice(&header);
        wire.extend_from_slice(avcc);
        self.invalidate_touch_config();
        if !self.write_video_record(&wire, scope, None).await? { return Ok(false); }
        if self.instrument_map { self.instrument_config_at = Some(std::time::Instant::now()); }
        if let Some((trace, id)) = &self.carwith_startup {
            trace.written(*id, false, tokio::time::Instant::now());
        }
        self.publish_format(sps_size, Some((display_w, display_h)));
        self.config_sent = true;
        self.replay_config = false;
        self.waiting_idr = true;
        self.video_log(format_args!("config TCP written {}B codec={} header={}x{} encoder_report={}x{} sps={sps_size:?} report_matches_sps={:?} flags=0x{:02x} header_stretch=false requested_target={:?}; receiver decode/display unconfirmed",
            avcc.len(), self.codec.as_str(), display_w, display_h, self.width, self.height, sps_size.map(|s| s == self.size()), header[6], self.display_target));
        if let Some((trace, connection)) = self.instrument_probe {
            crate::emit_log(&format!("CLUSTER-PROBE: RTSP#{trace} type111 config written connection={connection} header={display_w}x{display_h} sps={sps_size:?}"));
        }
        Ok(true)
    }

    fn source_nal_type(&self,nal:&[u8])->u8 {
        match self.codec {VideoCodec::H264=>nal_type(nal),VideoCodec::Hevc=>crate::hevc::nal_type(nal).unwrap_or(255)}
    }

    async fn update_hevc_config(&mut self,nals:&[&[u8]], scope: Option<VideoWrite<'_>>)->std::io::Result<bool> {
        let get=|kind|nals.iter().copied().find(|n|crate::hevc::nal_type(n)==Some(kind));
        let (v,s,p)=(get(32),get(33),get(34));
        let changed=v.map(|n|self.last_vps.as_deref()!=Some(n)).unwrap_or(false)
            || s.map(|n|self.last_sps.as_deref()!=Some(n)).unwrap_or(false)
            || p.map(|n|self.last_pps.as_deref()!=Some(n)).unwrap_or(false);
        if changed {
            // Never combine a replacement VPS/SPS with stale dependent sets.
            if v.map(|n|self.last_vps.as_deref()!=Some(n)).unwrap_or(false) {self.last_sps=None;self.last_pps=None;}
            if s.map(|n|self.last_sps.as_deref()!=Some(n)).unwrap_or(false) {self.last_pps=None;}
            if let Some(n)=v {self.last_vps=Some(n.to_vec());}
            if let Some(n)=s {self.last_sps=Some(n.to_vec());}
            if let Some(n)=p {self.last_pps=Some(n.to_vec());}
            self.config_sent=false;self.waiting_idr=true;
        }
        if !self.config_sent {
            if let (Some(v),Some(s),Some(p))=(&self.last_vps,&self.last_sps,&self.last_pps) {
                let (config,size)=crate::hevc::build_config(v,s,p).ok_or_else(||std::io::Error::new(std::io::ErrorKind::InvalidData,"invalid or unsupported HEVC parameter sets"))?;
                return self.write_config(&config,Some(size),scope).await;
            }
        }
        Ok(true)
    }

    /// 发送一帧视频。输入 AnnexB（可能粘连 SPS/PPS/IDR/P 多 NAL）：
    ///  - 检测到 SPS/PPS 且与上次不同时，先发 VideoConfig(avcC)；
    ///  - 帧内省略 SPS/PPS（避免无线盒子固件仅检查首 NAL == 5 时漏判 IDR）；
    ///  - 将 NAL 打成一帧（4 字节 BE 长度前缀序列）按加密形态密封后
    ///    作 VideoFrame；`pts_us` 为毫秒时间戳 * 1000，换算 NTP 32.32 写进 params[0]。
    ///
    /// config 尚未发出时丢帧（对齐参考实现：车机没有 avcC 就无从解码）。
    #[cfg(test)]
    pub async fn send_video_annexb(&mut self, annexb: &[u8], pts_us: u64) -> std::io::Result<()> {
        self.send_video_annexb_from(annexb, pts_us, crate::video_format::FrameOrigin::Live).await
    }

    pub(crate) async fn send_instrument_map_while(&mut self, annexb: &[u8], pts_us: u64,
        check: CheckedWrite<'_>, first_write_budget: Duration, repeat_config: bool) -> std::io::Result<bool> {
        self.instrument_tcp_elapsed = Duration::ZERO;
        self.send_video_access_unit(annexb, pts_us, FrameOrigin::Live, None,
            Some(VideoWrite::Instrument { check, first_write_budget, repeat_config })).await
    }

    // Both VideoConfig and picture records of this access unit, from writable
    // wait through the complete record. Excludes JNI verification and encryption.
    pub(crate) fn instrument_tcp_elapsed(&self) -> Duration { self.instrument_tcp_elapsed }

    #[cfg(test)]
    pub(crate) async fn send_external_video_while(&mut self, annexb: &[u8], pts_us: u64, origin: FrameOrigin,
        check: CheckedWrite<'_>) -> std::io::Result<bool> {
        self.send_video_access_unit(annexb, pts_us, origin, Some(tokio::time::Instant::now()), Some(VideoWrite::External { check })).await
    }

    pub(crate) async fn send_main_video(&mut self, annexb: &[u8], pts_us: u64, origin: FrameOrigin,
        queued_at: Option<tokio::time::Instant>, check: Option<CheckedWrite<'_>>) -> std::io::Result<()> {
        self.send_video_access_unit(annexb, pts_us, origin, queued_at, check.map(|check| VideoWrite::External { check })).await.map(|_| ())
    }

    pub(crate) fn take_m2pro_preview(&mut self, queue: &crate::video_queue::Receiver)
        -> Option<(u64, Vec<u8>)> {
        let preview = self.m2pro_preview.as_ref()?;
        if preview.captured.elapsed() > Duration::from_secs(2) || !self.config_sent {
            self.m2pro_preview = None;
            return None;
        }
        if !self.keyframe_trace.as_ref()?.wants_m2pro_preview() || !queue.idle_for_preview() {
            return None;
        }
        let (modes, revision) = self.resource_grant.as_ref()?;
        if !modes.lock().owns_main_transport(*revision) || !self.session_is_live() { return None; }
        let preview = self.m2pro_preview.take()?;
        crate::emit_log(&format!("M2PRO: requestUI replay VideoConfig + IDR conn={:?} age_ms={} awaiting live IDR",
            self.connection_id(), preview.captured.elapsed().as_millis()));
        Some((preview.last_pts.saturating_add(1), preview.annexb))
    }

    pub(crate) async fn send_m2pro_preview(&mut self, annexb: &[u8], pts_us: u64, check: CheckedWrite<'_>)
        -> std::io::Result<bool> {
        self.send_video_access_unit(annexb, pts_us, FrameOrigin::Cached, None, Some(VideoWrite::M2ProPreview { check })).await
    }

    #[cfg(test)]
    pub async fn send_video_annexb_from(&mut self, annexb: &[u8], pts_us: u64, origin: crate::video_format::FrameOrigin) -> std::io::Result<()> {
        self.send_main_video(annexb, pts_us, origin, Some(tokio::time::Instant::now()), None).await
    }

    async fn send_video_access_unit(&mut self, annexb: &[u8], pts_us: u64, origin: FrameOrigin,
        queued_at: Option<tokio::time::Instant>, scope: Option<VideoWrite<'_>>) -> std::io::Result<bool> {
        let preview = matches!(scope, Some(VideoWrite::M2ProPreview { .. }));
        if !preview {
            self.source_frames += 1;
            self.last_source = Some(tokio::time::Instant::now());
        }
        let owned = self.observe_owner();
        // Capture before checking freshness. If Untake wins during a config
        // write, the new gate retires this token before the first picture byte.
        let first_m2pro = if owned && self.m2pro_transport && self.written_idrs == 0 && origin == FrameOrigin::Live {
            self.keyframe_trace.as_ref().map(|t| t.reset_token())
        } else { None };
        let first_window = first_m2pro.as_ref().and_then(|_| self.m2pro_start_window());
        // Untake can arrive between dequeue and this final ownership check.
        if owned && self.m2pro_transport && self.written_idrs == 0
            && self.stale_for_return(queued_at, pts_us, origin, self.codec, annexb) {
            self.sync_skips += 1;
            return Ok(false);
        }
        // Capture the grant before config/frame writes can yield. A later grant cannot
        // authorize the completion of this frame on the old stream.
        let handoff_frame = self.first_frame_written.as_ref().filter(|signal| owned && !signal.written.is_closed())
            .zip(self.connection_id()).and_then(|(signal, connection_id)| {
                let modes = signal.modes.lock();
                let revision = self.resource_grant.as_ref().map_or_else(|| modes.screen_grant_generation(), |(_, rev)| *rev);
                modes.can_write_main(revision).then_some(crate::screen_session::GrantedTransport { revision, connection_id })
            });
        // Keep the live source request outstanding for the real IDR.
        let cutoff = if preview { 0 } else { self.keyframe_trace.as_ref().map_or(0, |t| t.watermark()) };
        let nals = if owned || cutoff != 0 { annexb_nals(annexb) } else { Vec::new() };
        let sync_frame = keyframe::sync_frame(self.codec, &nals);
        if cutoff != 0 {
            if let (Some(frame), Some(trace)) = (sync_frame, self.current_keyframe_trace()) {
                trace.sender(cutoff, self.codec, frame, pts_us, origin);
            }
        }
        if !owned {
            self.ownership_skips += 1;
            self.waiting_idr = true;
            self.last_sync_request = None;
            return Ok(scope.is_none());
        }
        if nals.is_empty() {
            return Ok(true);
        }
        let returning = self.keyframe_trace.as_ref().and_then(|trace| trace.pending_return());
        if let Some(window) = returning {
            let grant = window.grant;
            if self.return_window != Some(window) {
                self.return_window = Some(window);
                self.replay_config = self.config_sent;
                self.waiting_idr = true;
                self.last_sync_request = None;
                self.video_log(format_args!("screen returned grant={grant}; awaiting VideoConfig + live IDR on current connection"));
            }
        }
        if let Some(window) = self.return_window.filter(|_| !preview) {
            if (returning.is_some() || sync_frame.is_some()) && !window.accepts(queued_at, pts_us, origin) {
                self.sync_skips += 1;
                return Ok(false);
            }
        }
        // The receiver may have lost decoder state while the original socket stayed live.
        // Hold deltas and let fresh in-band parameter sets supersede the cached ones.
        let is_idr = sync_frame.is_some();
        if self.keyframe_trace.as_ref().is_some_and(|trace| trace.take_config_request()) {
            self.replay_config = self.config_sent;
            self.waiting_idr = true;
            self.last_sync_request = Some(tokio::time::Instant::now());
            self.video_log(format_args!("requestUI awaiting VideoConfig + IDR on current connection"));
        }
        // Snapshot after consuming config. A request arriving later keeps its
        // replay flag set, so this IDR cannot consume it at the first byte.
        let picture = if is_idr && !preview {
            first_m2pro.or_else(|| self.keyframe_trace.as_ref()
                .filter(|_| origin == FrameOrigin::Live && (self.resource_grant.is_none() || self.m2pro_transport)
                    && (returning.is_some() || matches!(scope, Some(VideoWrite::External { .. }))))
                .and_then(|trace| trace.picture_token()))
        } else { None };
        if !self.logged_first_frame {
            self.logged_first_frame = true;
            let types: Vec<_> = nals.iter().take(6).map(|n| self.source_nal_type(n)).collect();
            self.video_log(format_args!("codec={} first NAL types={types:?}",self.codec.as_str()));
        }
        if self.codec == VideoCodec::Hevc {
            if nals.iter().any(|n|crate::hevc::nal_type(n).is_none()) {
                return Err(std::io::Error::new(std::io::ErrorKind::InvalidData,"invalid HEVC NAL header"));
            }
            if self.replay_config && is_idr { self.config_sent = false; }
            if !self.update_hevc_config(&nals, scope).await? { return Ok(false); }
        }
        if self.codec == VideoCodec::H264 {
        let mut sps: Option<&[u8]> = None;
        let mut pps: Option<&[u8]> = None;
        for &nal in &nals {
            match nal_type(nal) {
                7 => {
                    if sps.is_none() {
                        sps = Some(nal);
                    }
                }
                8 => {
                    if pps.is_none() {
                        pps = Some(nal);
                    }
                }
                _ => {}
            }
        }
        // A replacement SPS or PPS invalidates the entire saved pair. Wait for a
        // complete valid pair instead of replaying stale avcC on a partial update.
        if (self.replay_config || self.m2pro_preview.is_some()) &&
            (sps.is_some_and(|s| self.last_sps.as_deref() != Some(s))
            || pps.is_some_and(|p| self.last_pps.as_deref() != Some(p))) {
            self.m2pro_preview = None;
            self.config_sent = false;
            self.replay_config = false;
        }
        if let (Some(s), Some(p)) = (sps, pps) {
            let changed = self.last_sps.as_deref() != Some(s) || self.last_pps.as_deref() != Some(p);
            // Scoped to this verified live AU. A denied prefix must not arm
            // replay on a later clear frame or after a main-screen borrow.
            let repeat = is_idr && matches!(scope, Some(VideoWrite::Instrument { repeat_config: true, .. }));
            if changed || !self.config_sent || repeat {
                let avcc = build_avcc(s, p);
                if !avcc.is_empty() {
                    let size = crate::h264::avcc_dimensions(&avcc);
                    if !self.write_config(&avcc, size, scope).await? { return Ok(false); }
                    self.last_sps = Some(s.to_vec());
                    self.last_pps = Some(p.to_vec());
                }
            }
        }
        if self.replay_config && is_idr {
            if let (Some(s), Some(p)) = (&self.last_sps, &self.last_pps) {
                let avcc = build_avcc(s, p);
                if !self.write_config(&avcc, crate::h264::avcc_dimensions(&avcc), scope).await? { return Ok(false); }
            }
        }
        }
        if !self.config_sent || (self.waiting_idr && !is_idr) {
            self.sync_skips += 1;
            if self.last_sync_request.map(|t| t.elapsed() >= Duration::from_secs(1)).unwrap_or(true) {
                if self.ccnc_resume_link.is_some() || self.ccnc_deferred_sync {
                    self.ccnc_deferred_sync = true;
                    self.retry_deferred_ccnc_sync();
                    return Ok(false);
                }
                self.last_sync_request = Some(tokio::time::Instant::now());
                if self.instrument_map {
                    return Err(std::io::Error::new(std::io::ErrorKind::InvalidData, "cluster encoder lost config/IDR"));
                }
                let handled = self.tcp_diagnostics.as_ref().zip(self.keyframe_trace.as_ref().and_then(|t| t.control))
                    .is_some_and(|((pipeline, _), control)| request_return_sync(pipeline, control, "await_config_idr", None));
                if !handled {
                    self.note_keyframe_request("await_config_idr");
                    crate::emit_force_keyframe();
                }
                self.video_log(format_args!("awaiting config/IDR config={} idr={is_idr}; requested sync frame", self.config_sent));
            }
            return Ok(true);
        }
        // A Take or a second return during the configuration write invalidates this picture.
        if self.resource_grant.is_none() && self.keyframe_trace.is_some() {
            if self.keyframe_trace.as_ref().and_then(|t| t.pending_return()) != returning ||
                self.ownership.as_ref().is_some_and(|gate| !gate.load(std::sync::atomic::Ordering::Acquire)) ||
                self.retained_modes.as_ref().is_some_and(|modes| !modes.lock().main_video_allowed()) {
                return Ok(false);
            }
        }
        let resuming = self.waiting_idr;
        if self.waiting_idr {
            self.video_log(format_args!("first IDR ready pts={pts_us}us clock={}us", crate::timing::monotonic_nanos() / 1000));
        }

        let mut plain = Vec::with_capacity(annexb.len());
        for &nal in &nals {
            let kind = self.source_nal_type(nal);
            if match self.codec {VideoCodec::H264=>matches!(kind,7|8),VideoCodec::Hevc=>matches!(kind,32..=34|39|40)} {
                continue;
            }
            plain.extend_from_slice(&(nal.len() as u32).to_be_bytes());
            plain.extend_from_slice(nal);
        }
        if plain.is_empty() {
            return Ok(true);
        }

        let ntp = ntp_le_from_us(pts_us);
        // 头只能构造一次：ChaCha 的 AAD 必须是最终写出的那 128 字节
        let mut next_aes = None;
        let (header, body) = match &mut self.cipher {
            ScreenCipher::ChaCha(key) => {
                let mut header = build_header(OP_FRAME, plain.len() + TAG_SIZE, &ntp);
                if self.codec==VideoCodec::Hevc {header[5]=0x10;}
                let sealed = chacha_seal(&*key, &nonce64(self.frame_counter), &plain, &header);
                (header, sealed)
            }
            ScreenCipher::AesCtr(stream) => {
                // 无 tag、长度不变；密钥流状态跨帧连续（apply_keystream 推进内部计数器）
                let mut header = build_header(OP_FRAME, plain.len(), &ntp);
                if self.codec==VideoCodec::Hevc {header[5]=0x10;}
                let mut encrypted = plain.clone();
                if scope.is_some() || self.m2pro_transport || self.keyframe_trace.is_some() && self.resource_grant.is_none() {
                    let mut next = stream.clone();
                    next.apply_keystream(&mut encrypted);
                    next_aes = Some(next);
                } else {
                    stream.apply_keystream(&mut encrypted);
                }
                (header, encrypted)
            }
        };
        let mut wire = Vec::with_capacity(HEADER_LEN + body.len());
        wire.extend_from_slice(&header);
        wire.extend_from_slice(&body);
        if !self.write_video_record(&wire, scope, picture.as_ref()).await? {
            // A newer request may supersede this IDR before its first byte.
            // Its dependent deltas cannot be sent while waiting for that ACK.
            if picture.is_some() { self.waiting_idr = true; }
            return Ok(false);
        }
        if let (Some(trace), Some(token)) = (&self.keyframe_trace, picture.as_ref()) {
            trace.finish_picture(token);
            // Late encoder output still has to pass the original capture
            // floor after the gate opens. Do not rearm the encoder on it.
            if let Some(window) = first_window { self.return_window = Some(window); }
        }
        if let Some(next) = next_aes { self.cipher = ScreenCipher::AesCtr(next); }
        if self.ccnc_keep_alive && self.frames == 0 {
            self.ccnc_resume_link = None;
            self.ccnc_deferred_sync = false;
        }
        self.frame_counter = self.frame_counter.wrapping_add(1);
        // A delta after a repeated IDR may depend on pictures omitted by the replay.
        self.waiting_idr = preview;
        if preview { self.last_sync_request = Some(tokio::time::Instant::now()); }
        if self.m2pro_transport && (is_idr || self.m2pro_preview.is_some()) {
            // Untake can arrive during the write. Once a live picture has
            // reached the socket under the permanent grant, never rewind it.
            let temporary = self.resource_grant.as_ref().is_some_and(|(modes, revision)| {
                let modes = modes.lock();
                !modes.screen_owned() && modes.can_write_main(*revision)
            });
            if is_idr {
                let save = temporary && !preview && self.codec == VideoCodec::H264
                    && origin == FrameOrigin::Live && annexb.len() <= 4 * 1024 * 1024;
                self.m2pro_preview = save.then(|| M2ProPreview {
                    annexb: annexb.to_vec(), captured: self.last_source.unwrap(), last_pts: pts_us,
                });
            } else if !temporary && origin == FrameOrigin::Live &&
                nals.iter().any(|nal| matches!(nal_type(nal), 1..=5)) {
                self.m2pro_preview = None;
            } else if let Some(saved) = &mut self.m2pro_preview {
                saved.last_pts = saved.last_pts.max(pts_us);
            }
        }
        if resuming && is_idr {
            if let Some(trace) = &self.keyframe_trace {
                trace.recovery_written();
            }
        }

        if cutoff != 0 {
            if let (Some(frame), Some(trace)) = (sync_frame, self.current_keyframe_trace()) {
                trace.written(cutoff, self.codec, frame, pts_us, origin, wire.len());
            }
        }
        if self.frames == 0 || resuming {
            self.publish_main_video_ready(true);
        }
        self.frames = self.frames.wrapping_add(1);
        if let Some(writes) = &self.feedback_writes {
            writes.store(self.frames, std::sync::atomic::Ordering::Relaxed);
        }
        self.wire_bytes = self.wire_bytes.wrapping_add(wire.len() as u64);
        self.last_write = Some(tokio::time::Instant::now());
        if is_idr {
            self.written_idrs += 1;
            if self.written_idrs == 1 || resuming {
                if let Some((trace, id)) = &self.carwith_startup {
                    trace.written(*id, true, self.last_write.unwrap());
                }
            }
            if self.instrument_map {
                let now = self.last_write.unwrap();
                self.instrument_idr_gap_ms = self.last_instrument_idr.replace(now).map(|last| (now - last).as_millis());
            }
            if self.written_idrs == 1 || resuming {
                self.video_log(format_args!("IDR TCP written pts={pts_us}us frame={} wire={}B origin={}; receiver decode/display unconfirmed", self.frames, wire.len(), origin.as_str()));
            }
        }
        self.bytes = self.bytes.wrapping_add(plain.len() as u64);
        self.frames_since_keep_alive = self.frames_since_keep_alive.wrapping_add(1);
        self.bytes_since_keep_alive = self.bytes_since_keep_alive.wrapping_add(plain.len() as u64);
        if let (Some(signal), Some(frame)) = (&self.first_frame_written, handoff_frame) {
            signal.written.send_if_modified(|last| {
                if *last == Some(frame) { return false; }
                *last = Some(frame);
                true
            });
        }
        Ok(true)
    }

    // #401: only the first keep-alive of a new ccNC type 110 socket is delayed.
    pub(crate) fn delay_ccnc_first_keep_alive(&mut self) {
        self.ccnc_keep_alive = true;
    }

    fn keep_alive_window(&self) -> (tokio::time::Instant, u64) {
        match (self.ccnc_keep_alive, self.last_keep_alive_write) {
            (true, None) => (self.opened, CCNC_FIRST_KEEPALIVE_MS),
            // A slow TCP write must not cause a catch-up burst on ccNC.
            (true, Some(completed)) => (completed, KEEPALIVE_INTERVAL_MS),
            (false, _) => (self.last_keep_alive, KEEPALIVE_INTERVAL_MS),
        }
    }

    fn keep_alive_gap(expected_ms: u64, elapsed_ms: u128) -> bool {
        elapsed_ms >= u128::from(expected_ms) + KEEPALIVE_LATE_MS
    }

    /// 屏幕流 keepAlive（首包之后按 1s 节流，调用方在推流循环里逐帧调用即可）。
    ///
    /// 明文帧、不消耗 ChaCha 帧计数。与 UDP keepAlive / RTSP feedback 是三条相互独立的
    /// 存活信号；缺失时车机会话 ~10s 被拆（见模块文档）。stats 模式（车机 /info 声明
    /// keepAliveSendStatsAsBody）发 opcode=5，body 长度同时写进头部 params[14] 的后 4 字节
    /// （偏移 124，f32 LE），与 catplay 逐字节一致。
    pub async fn maybe_send_keep_alive(&mut self) -> std::io::Result<()> {
        self.observe_owner();
        let (start, expected_ms) = self.keep_alive_window();
        if start.elapsed() < Duration::from_millis(expected_ms) {
            return Ok(());
        }
        let window = self.last_keep_alive.elapsed().as_secs_f64().max(0.001);
        // 先把本窗口统计量取出来（下面会清零）
        let frames_in_window = self.frames_since_keep_alive;
        let bytes_in_window = self.bytes_since_keep_alive;
        self.last_keep_alive = tokio::time::Instant::now();
        self.frames_since_keep_alive = 0;
        self.bytes_since_keep_alive = 0;

        let (opcode, body): (u8, Vec<u8>) = if self.keep_alive_with_stats {
            // 字段名对照 cardeck VideoSender.buildKeepAliveFrame 的 bplist 字典；
            // 真车会解析这个 body —— 发全零占位会让严格接收端解不出字典。
            let bytes_per_second = bytes_in_window as f64 / window;
            let fps = (frames_in_window as f64 / window).round() as i64;
            let stats = crate::bplist::encode(&crate::bplist::Value::dict(vec![
                ("txUsageAvg", crate::bplist::Value::real(bytes_per_second)),
                ("encoderCurrentFPS", crate::bplist::Value::int(fps)),
                ("sentFramesAvg", crate::bplist::Value::int(frames_in_window as i64)),
                ("queuedFramesAvg", crate::bplist::Value::int(0)),
                ("lossAvg", crate::bplist::Value::real(0.0)),
            ]));
            (OP_KEEP_ALIVE_WITH_BODY, stats)
        } else {
            (OP_KEEP_ALIVE, Vec::new())
        };

        let mut header = build_header(opcode, body.len(), &ZERO_TS);
        if !body.is_empty() {
            // params[14]（偏移 8+14*8=120）：前 4 字节 0.0f，后 4 字节 body 长度 f32 LE
            header[120..124].copy_from_slice(&0.0f32.to_le_bytes());
            header[124..128].copy_from_slice(&(body.len() as f32).to_le_bytes());
        }
        let mut wire = Vec::with_capacity(HEADER_LEN + body.len());
        wire.extend_from_slice(&header);
        wire.extend_from_slice(&body);
        if self.m2pro_transport {
            if !self.write_m2pro_record(&wire, true, None, None).await? { return Ok(()); }
            self.retry_idle_m2pro_start();
        } else {
            self.w.write_all(&wire).await?;
        }
        let completed = tokio::time::Instant::now();
        if let Some(monitor) = &self.transport_monitor {
            monitor.control.main_keep_alive_written(monitor.connection_id, completed);
        }
        self.keep_alive_count = self.keep_alive_count.wrapping_add(1);
        self.last_interval_ms = self.last_keep_alive_write.replace(completed)
            .map(|previous| (completed - previous).as_millis());
        self.max_interval_ms = self.max_interval_ms.max(self.last_interval_ms);
        let first_ms = *self.first_keep_alive_ms.get_or_insert_with(|| (completed - self.opened).as_millis());
        let gap = Self::keep_alive_gap(expected_ms, self.last_interval_ms.unwrap_or(first_ms));
        if self.keep_alive_count == 1 || self.keep_alive_count % 10 == 0 || gap {
            if !self.instrument_map {
                let rtsp = self.keyframe_trace.as_ref().and_then(|t| t.control).unwrap_or(0);
                crate::emit_media_trace(keyframe::now_ms(), "screen_keepalive_write", &format!(
                    "RTSP#{rtsp} gap={gap} expected_ms={expected_ms} opcode={opcode} body_bytes={} {}",
                    body.len(), self.keepalive_summary()));
            }
            let placeholders = if self.keep_alive_with_stats { " wire_placeholders=[queuedFramesAvg=0,lossAvg=0]" } else { "" };
            self.video_log(format_args!("keepAlive written opcode={opcode} body={}B count={} window_fps={:.1} window_payload_Bps={:.0}{placeholders} {}", body.len(), self.keep_alive_count,
                frames_in_window as f64 / window, bytes_in_window as f64 / window, self.diagnostics()));
        }
        if self.ccnc_deferred_sync { self.retry_deferred_ccnc_sync(); }
        Ok(())
    }

    /// 已发送帧总数（对外统计，如英雄卡实时帧率取差值）。
    pub(crate) fn written_sync_count(&self) -> u64 { self.written_idrs }

    pub fn frames_sent(&self) -> u64 {
        self.frames
    }

    /// 累计发送字节数（契约约定的简化口径；真实速率统计后续再按 keepAlive 窗口换算）。
    pub fn bytes_per_second(&self) -> u64 {
        self.bytes
    }
}

impl Drop for ScreenSender {
    fn drop(&mut self) {
        if let Some(trace) = &self.keyframe_trace { trace.released(); }
        self.video_log(format_args!("sender released {}", self.diagnostics()));
        // Must stop descriptor sampling BEFORE Rust drops the write half and closes its fd.
        self.publish_main_video_ready(false);
        self.publish_format(None, None);
        self.tcp_monitor.take();
    }
}

/** 128 字节消息头：u32LE body 长度、opcode、NTP 32.32 LE 时间戳（params[0]），其余为零。 */
fn build_header(opcode: u8, body_len: usize, ntp_le: &[u8; 8]) -> [u8; HEADER_LEN] {
    let mut header = [0u8; HEADER_LEN];
    header[0..4].copy_from_slice(&(body_len as u32).to_le_bytes());
    header[4] = opcode;
    header[8..16].copy_from_slice(ntp_le);
    header
}

/// pts（微秒）→ NTP 32.32，按 LE 存进头部 params[0]。
///
/// 参考实现 VideoSender.buildHeader 把 NTP 64 位按小端逐字节写进 [8..16)；
/// `ntp_be` 出的是大端序，反转即得 LE 编码。
fn ntp_le_from_us(pts_us: u64) -> [u8; 8] {
    let mut be = ntp_be(pts_us.saturating_mul(1_000));
    be.reverse();
    be
}

/// 按 00 00 00 01 / 00 00 01 起始码切分 AnnexB 码流为 NAL 载荷列表（不含起始码）。
/// 无起始码时：非空输入整体视为一个 NAL（对齐参考实现 splitAnnexB）。
pub fn annexb_nals(data: &[u8]) -> Vec<&[u8]> {
    let mut starts: Vec<usize> = Vec::new();
    let mut index = 0;
    while index + 3 < data.len() {
        if data[index] == 0 && data[index + 1] == 0 {
            if data[index + 2] == 1 {
                starts.push(index);
                index += 3;
                continue;
            }
            if index + 3 < data.len() && data[index + 2] == 0 && data[index + 3] == 1 {
                starts.push(index);
                index += 4;
                continue;
            }
        }
        index += 1;
    }
    if starts.is_empty() {
        if !data.is_empty() {
            return vec![data];
        }
        return Vec::new();
    }
    let mut units = Vec::with_capacity(starts.len());
    for (unit, &start) in starts.iter().enumerate() {
        let prefix = if data[start + 2] == 1 { 3 } else { 4 };
        let body_start = start + prefix;
        let body_end = if unit + 1 < starts.len() {
            starts[unit + 1]
        } else {
            data.len()
        };
        if body_end > body_start {
            units.push(&data[body_start..body_end]);
        }
    }
    units
}

/// H.264 NAL 类型（首字节低 5 位）；空切片返回 0。
pub fn nal_type(nal: &[u8]) -> u8 {
    if nal.is_empty() {
        0
    } else {
        nal[0] & 0x1F
    }
}

/// 组 avcC 记录（语义同 VideoSender 的 avcC 组装）：
/// `1, profile, compat, level, 0xFF, 0xE1, spsLenBE, sps, 1, ppsLenBE, pps`。
/// SPS 不足 4 字节或 PPS 为空时返回空 Vec（调用方跳过 config）。
pub fn build_avcc(sps: &[u8], pps: &[u8]) -> Vec<u8> {
    if sps.len() < 4 || pps.is_empty() {
        return Vec::new();
    }
    let mut avcc = Vec::with_capacity(11 + sps.len() + pps.len());
    avcc.push(1);
    avcc.push(sps[1]); // profile
    avcc.push(sps[2]); // compat
    avcc.push(sps[3]); // level
    avcc.push(0xFF); // 6 位保留 + 2 位长度尺寸-1（4 字节）
    avcc.push(0xE1); // 3 位保留 + 5 位 SPS 数
    avcc.extend_from_slice(&(sps.len() as u16).to_be_bytes());
    avcc.extend_from_slice(sps);
    avcc.push(1);
    avcc.extend_from_slice(&(pps.len() as u16).to_be_bytes());
    avcc.extend_from_slice(pps);
    avcc
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::AsyncReadExt;

    async fn record(peer: &mut tokio::net::TcpStream, op: u8) -> ([u8; HEADER_LEN], Vec<u8>) {
        tokio::time::timeout(Duration::from_secs(1), async {
            let mut header = [0; HEADER_LEN];
            peer.read_exact(&mut header).await.unwrap();
            assert_eq!(header[4], op);
            let mut data = vec![0; u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
            peer.read_exact(&mut data).await.unwrap();
            (header, data)
        }).await.unwrap()
    }

    async fn open_main_screen(f: &mut crate::screen_resource::tests::Fixture, profile: &str)
        -> (ScreenSender, tokio::net::TcpStream, [u8; 32])
    {
        let session = Arc::get_mut(&mut f.session).unwrap();
        session.params.head_unit_profile = profile.into();
        session.params.id9_screen_bootstrap = profile != "hyundai_ccnc";
        session.params.bmw_box_bootstrap = false;
        session.owned.store(true, std::sync::atomic::Ordering::Release);
        let session = f.session.clone();
        let open = tokio::spawn(async move { session.open().await });
        let setup = crate::screen_resource::tests::read(&mut f.car).await;
        let (peer, id) = f.setup_reply(&setup).await;
        (open.await.unwrap().unwrap(), peer, crate::airplay::stream_key(&[9;32], id))
    }

    #[tokio::test]
    async fn ccnc_queued_claim_fences_install_and_first_picture_before_ownership_updates() {
        use crate::bplist::Value;
        let mut f = crate::screen_resource::tests::Fixture::new(crate::modes::Modes::initial()).await;
        let control = &f.session.control;
        control.watch_ccnc_parking();
        f.session.params.pipeline.lock().control_trace_id = Some(control.trace_id());
        let (mut sender, mut peer, _) = open_main_screen(&mut f, "hyundai_ccnc").await;
        let control = &f.session.control;
        let command = Value::dict(vec![("type", Value::str("changeModes")), ("params", Value::dict(vec![
            ("resources", Value::array(vec![Value::dict(vec![("resourceID", Value::int(1)),
                ("transferType", Value::int(3)), ("transferPriority", Value::int(500)),
                ("unborrowConstraint", Value::int(1000))])])),
        ]))]);
        f.session.owned.store(false, std::sync::atomic::Ordering::Release);
        let guard = control.queue_ccnc_claim_for_test(&command);
        assert!(!sender.try_resume_ccnc_video());
        assert!(!f.session.owned.load(std::sync::atomic::Ordering::Acquire));
        drop(guard);
        assert!(sender.try_resume_ccnc_video());
        let mut live = crate::modes::Modes::ccnc_initial(&Value::dict(vec![]), true);
        assert!(live.claim_ccnc_screen().is_some());
        live.ccnc_video_installed();
        let grant = live.screen_grant_generation();
        let modes = Arc::new(parking_lot::Mutex::new(live));
        sender.set_retained_modes(modes.clone(), grant);
        sender.activate_keyframe_trace();
        assert_eq!(sender.return_window.unwrap().grant, grant);
        let avcc = build_avcc(&[0x67,0x42,0,31], &[0x68,1]);
        assert!(sender.write_config(&avcc, None, None).await.unwrap());
        record(&mut peer, OP_CONFIG).await;
        let guard = control.queue_ccnc_claim_for_test(&command);
        // Do not park the pump waiting for a slow business ACK or consume the nonce.
        let frame = sender.send_video_access_unit(&[0,0,0,1,0x65,0x88], 1, FrameOrigin::Live,
            Some(tokio::time::Instant::now()), None);
        assert!(!tokio::time::timeout(Duration::from_secs(1), frame).await.unwrap().unwrap());
        assert_eq!(sender.frame_counter, 0);
        assert!(sender.waiting_idr);
        assert!(modes.lock().change(command.get("params").unwrap()));
        drop(guard);
        // Even before the trace changes, a retired grant cannot publish a byte.
        assert!(!sender.write_video_record(&[1], None, None).await.unwrap());
        assert!(modes.lock().change(&Value::dict(vec![("resources", Value::array(vec![
            Value::dict(vec![("resourceID", Value::int(1)), ("transferType", Value::int(4))])
        ]))])));
        assert!(modes.lock().ccnc_return().is_some());
        modes.lock().ccnc_video_installed();
        assert!(modes.lock().main_video_allowed());
        assert!(!sender.write_video_record(&[1], None, None).await.unwrap());
        assert_eq!(peer.try_read(&mut [0; 1]).unwrap_err().kind(), std::io::ErrorKind::WouldBlock);
    }

    #[tokio::test]
    async fn ccnc_reverse_and_creep_after_install_veto_config_and_first_idr_only() {
        use crate::bplist::Value;
        use crate::wifi_iap2::{tests::{OUTPUT_TEST_LOCK, set_handoff_session}, update_ccnc_wheel};
        const LINK: u64 = 2559;
        let mut f = crate::screen_resource::tests::Fixture::new(crate::modes::Modes::initial()).await;
        let control = &f.session.control;
        control.watch_ccnc_parking();
        f.session.params.pipeline.lock().control_trace_id = Some(control.trace_id());
        let (mut sender, mut peer, _) = open_main_screen(&mut f, "hyundai_ccnc").await;
        if crate::timing::monotonic_nanos() < 1_000_000 {
            tokio::time::sleep(Duration::from_millis(2)).await;
        }
        let _exclusive = OUTPUT_TEST_LOCK.lock();
        struct ClearLink;
        impl Drop for ClearLink {
            fn drop(&mut self) { set_handoff_session(0); }
        }
        let _clear = ClearLink;
        set_handoff_session(LINK);
        f.session.params.pipeline.lock().wifi_id = LINK;
        assert!(sender.try_resume_ccnc_video());
        let mut live = crate::modes::Modes::ccnc_initial(&Value::dict(vec![]), true);
        assert!(live.claim_ccnc_screen().is_some());
        live.ccnc_video_installed();
        let grant = live.screen_grant_generation();
        sender.set_retained_modes(Arc::new(parking_lot::Mutex::new(live)), grant);
        sender.activate_keyframe_trace();

        let gear = |g: u8, speed| update_ccnc_wheel(LINK, 0, g.into(), speed,
            (crate::timing::monotonic_nanos() / 1_000_000) as i64);
        let avcc = build_avcc(&[0x67,0x42,0,31], &[0x68,1]);
        gear(b'R', 0.0);
        assert!(!sender.write_config(&avcc, None, None).await.unwrap());
        assert!(sender.ccnc_deferred_sync);
        gear(b'P', 0.0);
        assert!(sender.write_config(&avcc, None, None).await.unwrap());
        record(&mut peer, OP_CONFIG).await;
        gear(b'D', 1.0);
        let idr = &[0,0,0,1,0x65,0x88];
        assert!(!sender.send_video_access_unit(idr, 1, FrameOrigin::Live,
            Some(tokio::time::Instant::now()), None).await.unwrap());
        assert_eq!(sender.frame_counter, 0);
        assert!(sender.waiting_idr);
        sender.last_sync_request = None;
        sender.retry_deferred_ccnc_sync();
        assert!(sender.last_sync_request.is_none());
        gear(b'P', 0.0);
        sender.retry_deferred_ccnc_sync();
        assert!(sender.last_sync_request.is_some());
        assert!(sender.send_video_access_unit(idr, 2, FrameOrigin::Live,
            Some(tokio::time::Instant::now()), None).await.unwrap());
        record(&mut peer, OP_FRAME).await;
        assert_eq!(sender.frame_counter, 1);
        assert!(sender.ccnc_resume_link.is_none() && !sender.ccnc_deferred_sync);
    }

    #[tokio::test]
    async fn aibox_cannot_write_an_old_picture_after_an_intervening_take_and_return() {
        let mut f = crate::screen_resource::tests::Fixture::new(crate::modes::Modes::initial()).await;
        let (mut sender, mut peer, _) = open_main_screen(&mut f, "zhiduojing_aibox").await;
        let modes = Arc::new(parking_lot::Mutex::new(crate::modes::Modes::initial()));
        let grant = modes.lock().screen_grant_generation();
        sender.set_retained_modes(modes.clone(), grant);
        sender.activate_keyframe_trace();
        assert!(sender.live_start && sender.aibox_grant_guard);
        sender.send_config(&build_avcc(&[0x67,0x42,0,31], &[0x68,1])).await.unwrap();
        record(&mut peer, OP_CONFIG).await;
        {
            let mut m = modes.lock();
            assert!(m.change(&crate::screen_resource::tests::m2pro_take()));
            crate::screen_resource::tests::m2pro_release(&mut m, &[1]);
            assert!(m.screen_owned());
            assert_ne!(m.screen_grant_generation(), grant);
        }
        // Emulate the write after encoding, bypassing the earlier dequeue check.
        assert!(!sender.write_video_record(&[1], None, None).await.unwrap());
    }

    #[tokio::test]
    async fn wireless_box_main_h264_idrs_omit_in_band_sps_pps_so_first_nal_is_idr() {
        // #367: same 8241-byte source AU and 32-byte avcC. CarPlayBox CarLifeProxy checks
        // data[4] & 0x1F == 5 on OP_FRAME to trigger EVENT_ARIPLAY_SWITCH_DISPLAY and touch.
        let sps = [0x67,0x42,0x80,0x1f,0xda,1,0,0x13,0x68,0x40,0,0,0xfa,0x40,0,0x3a,0x98,0x21];
        let pps = [0x68,0xce,0x3c];
        let mut source = [&[0,0,0,1][..], &sps, &[0,0,0,1], &pps, &[0,0,0,1,0x65]].concat();
        source.resize(8241, 0xaa);
        for profile in ["bmw_id9", "wireless_carplay_box"] {
            let mut f = crate::screen_resource::tests::Fixture::new(crate::modes::Modes::initial()).await;
            let (mut sender, mut peer, key) = open_main_screen(&mut f, profile).await;
            sender.send_video_annexb(&source, 1_500_000).await.unwrap();
            let (header, config) = record(&mut peer, OP_CONFIG).await;
            assert_eq!(header[6], 4);
            assert_eq!(config, [&[1,0x42,0x80,0x1f,255,225,0,18][..], &sps, &[1,0,3], &pps].concat());
            let (header, body) = record(&mut peer, OP_FRAME).await;
            assert_eq!(u64::from_le_bytes(header[8..16].try_into().unwrap()), 0x1_8000_0000);
            assert_eq!(header.len() + body.len(), 8356, "{profile}");
            let plain = crate::crypto::chacha_open(&key, &nonce64(0), &body, &header).unwrap();
            assert_eq!(&plain[..5], &[0,0,0x20,0x10,0x65], "{profile} OP_FRAME must start directly with IDR NAL");

            // No extra VideoConfig and no in-band SPS/PPS on deltas or subsequent IDRs.
            for (nonce, kind) in [(1, 0x41), (2, 0x65)] {
                sender.send_video_annexb(&[0,0,1,kind,9], 1_500_000 + nonce * 33_333).await.unwrap();
                let (header, body) = record(&mut peer, OP_FRAME).await;
                assert_eq!(crate::crypto::chacha_open(&key, &nonce64(nonce), &body, &header).unwrap(),
                    vec![0,0,0,2,kind,9]);
            }
        }
    }

    #[tokio::test]
    async fn wireless_box_parameter_change_emits_new_avcc_without_in_band_sps_pps() {
        let mut f = crate::screen_resource::tests::Fixture::new(crate::modes::Modes::initial()).await;
        let (mut sender, mut peer, key) = open_main_screen(&mut f, "wireless_carplay_box").await;
        sender.send_video_annexb(&[0,0,1,0x67,0x42,0,31, 0,0,1,0x68,1, 0,0,1,0x65,2], 1000).await.unwrap();
        record(&mut peer, OP_CONFIG).await;
        let (header, body) = record(&mut peer, OP_FRAME).await;
        assert_eq!(crate::crypto::chacha_open(&key, &nonce64(0), &body, &header).unwrap(), [0,0,0,2,0x65,2]);

        // Changed SPS/PPS updates OP_CONFIG and keeps OP_FRAME free of in-band parameter sets.
        sender.send_video_annexb(&[0,0,1,0x67,0x42,0,32, 0,0,1,0x68,5,
            0,0,1,0x65,7, 0,0,1,0x65,8], 4000).await.unwrap();
        let (_, config) = record(&mut peer, OP_CONFIG).await;
        assert_eq!(config, [1,0x42,0,32,255,225,0,4,0x67,0x42,0,32,1,0,2,0x68,5]);
        let (header, body) = record(&mut peer, OP_FRAME).await;
        assert_eq!(crate::crypto::chacha_open(&key, &nonce64(1), &body, &header).unwrap(),
            [0,0,0,2,0x65,7, 0,0,0,2,0x65,8]);
        sender.reset_source();
        sender.send_video_annexb(&[0,0,1,0x65,9], 5000).await.unwrap();
        assert_eq!(sender.frames_sent(), 2);
    }

    #[tokio::test]
    async fn m2pro_initial_idle_return_retries_only_the_unanswered_inherited_reset_once() {
        use crate::screen_resource::tests::{m2pro_modes, m2pro_release};
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (_peer, _) = listener.accept().await.unwrap();
        let pipeline = Arc::new(parking_lot::Mutex::new(crate::pipeline::Pipeline::new()));
        pipeline.lock().control_trace_id = Some(72);
        pipeline.lock().screen_source = Some(std::sync::Weak::new());
        let mut sender = ScreenSender::new(client.into_split().1, ScreenCipher::ChaCha([7; 32]), 1024, 522, false);
        sender.attach_diagnostics(pipeline.clone(), 47);
        sender.activate_keyframe_trace();
        let modes = Arc::new(parking_lot::Mutex::new(m2pro_modes(true)));
        sender.set_resource_grant(modes.clone(), 0, true);
        let trace = pipeline.lock().keyframe_trace.upgrade().unwrap();
        let grant = {
            let mut m = modes.lock();
            assert!(m.begin_main_setup(0));
            assert!(m.accept_m2pro_keyframe_request(std::time::Instant::now()));
            let fallback = trace.m2pro_start_token();
            assert_eq!(fallback.try_prefix(&mut || Ok(1)).unwrap().unwrap(), 1);
            m2pro_release(&mut m, &[1]);
            assert!(m2pro_screen_returned(&pipeline, &mut m, false));
            trace.m2pro_start_token()
        };
        assert!(request_return_sync(&pipeline, 72, "forceKeyFrame", Some(&grant)));
        assert!(!grant.valid());
        tokio::time::pause();
        tokio::time::advance(Duration::from_secs(1)).await;
        sender.maybe_send_keep_alive().await.unwrap();
        assert_eq!(grant.try_prefix(&mut || Ok(1)).unwrap().unwrap(), 1);
        tokio::time::advance(Duration::from_secs(2)).await;
        sender.maybe_send_keep_alive().await.unwrap();
        assert!(request_return_sync(&pipeline, 72, "forceKeyFrame", Some(&grant)));
        assert!(grant.try_prefix(&mut || panic!("repeating idle retry or late ACK")).is_none());
    }

    #[tokio::test]
    async fn m2pro_initial_untake_between_idr_prefix_and_completion_does_not_restart_sync() {
        use crate::screen_resource::tests::{m2pro_modes, m2pro_release};
        for started in [false, true] {
            let mut modes = m2pro_modes(true);
            assert!(modes.begin_main_setup(0));
            let now = std::time::Instant::now();
            assert!(modes.defer_m2pro_video(now));
            assert!(modes.resume_m2pro_video(now));
            let pipeline = parking_lot::Mutex::new(crate::pipeline::Pipeline::new());
            let trace = Arc::new(keyframe::Trace::new(1, Some(2), 3));
            pipeline.lock().keyframe_trace = Arc::downgrade(&trace);
            let token = trace.m2pro_start_token();
            let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let socket = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let (_reader, _) = listener.accept().await.unwrap();
            socket.writable().await.unwrap();
            let result = trace.try_prefix(None, Some(&token), &mut || {
                if started { socket.try_write(&[0]) } else { Err(std::io::ErrorKind::WouldBlock.into()) }
            }).unwrap();
            assert_eq!(result.ok(), started.then_some(1));
            m2pro_release(&mut modes, &[1]);
            assert_eq!(m2pro_screen_returned(&pipeline, &mut modes, false), !started);
            assert_eq!(modes.m2pro_return.is_some(), !started);
        }
    }

    #[tokio::test]
    async fn ordinary_screen_reset_expires_at_live_picture_prefix_not_config_or_replay() {
        use std::sync::atomic::{AtomicUsize, Ordering};
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let pipeline = Arc::new(parking_lot::Mutex::new(crate::pipeline::Pipeline::new()));
        pipeline.lock().control_trace_id = Some(72);
        let mut sender = ScreenSender::new(client.into_split().1, ScreenCipher::ChaCha([7; 32]), 1024, 522, false);
        sender.attach_diagnostics(pipeline.clone(), 47);
        sender.activate_keyframe_trace();
        let trace = pipeline.lock().keyframe_trace.upgrade().unwrap();
        let keyframe::SyncAction::Ordinary(reset) = trace.return_sync("forceKeyFrame", None) else { panic!() };
        let idr = [0,0,1,0x67,0x42,0,0x1f, 0,0,1,0x68,1, 0,0,1,0x65,2];
        let writes = AtomicUsize::new(0);
        let check = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
            let result = write();
            if matches!(result, Ok(n) if n > 0) {
                // Observe immediately after try_write, before the sender runs its completion.
                match writes.fetch_add(1, Ordering::Relaxed) {
                    0 | 1 => assert!(reset.valid()),
                    2 => {
                        assert!(reset.try_prefix(&mut || panic!("late RESET")).is_none());
                        assert!(matches!(trace.return_sync("forceKeyFrame", None), keyframe::SyncAction::Suppress));
                    }
                    _ => panic!("unexpected extra record"),
                }
            }
            Some(result)
        };
        assert!(sender.send_external_video_while(&idr, 1000, FrameOrigin::Cached, &check).await.unwrap());
        assert!(sender.send_external_video_while(&[0x65, 3], 2000, FrameOrigin::Live, &check).await.unwrap());
        assert_eq!(writes.load(Ordering::Relaxed), 3);
        record(&mut peer, OP_CONFIG).await;
        record(&mut peer, OP_FRAME).await;
        record(&mut peer, OP_FRAME).await;
        assert_eq!(sender.connection_id(), Some(47));
        assert!(matches!(trace.return_sync("forceKeyFrame", None), keyframe::SyncAction::Ordinary(_)));
    }

    #[tokio::test]
    async fn retained_main_return_replays_config_once_then_only_a_new_live_picture() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let pipeline = Arc::new(parking_lot::Mutex::new(crate::pipeline::Pipeline::new()));
        pipeline.lock().control_trace_id = Some(72);
        let mut sender = ScreenSender::new(client.into_split().1, ScreenCipher::ChaCha([7; 32]), 1024, 522, false);
        sender.attach_diagnostics(pipeline.clone(), 47);
        sender.activate_keyframe_trace();
        let first = [0,0,1,0x67,0x42,0,0x1f, 0,0,1,0x68,1, 0,0,1,0x65,2];
        sender.send_video_annexb(&first, 1000).await.unwrap();
        let config = record(&mut peer, OP_CONFIG).await;
        record(&mut peer, OP_FRAME).await;
        let trace = pipeline.lock().keyframe_trace.upgrade().unwrap();
        // A complete Take/Untake between frames, followed by repeated requestUI.
        assert!(pipeline.lock().main_video_connection.is_some());
        retained_screen_changed(&pipeline, 72, false, 1);
        assert!(pipeline.lock().main_video_connection.is_none());
        assert!(!observe_request_ui(&pipeline, 72, false, false, None));
        retained_screen_changed(&pipeline, 72, true, 2);
        let old_ack = trace.reset_token();
        sender.publish_main_video_ready(true); // earlier write completed late
        assert!(pipeline.lock().main_video_connection.is_none());
        let since = trace.pending_return().unwrap().since;
        assert!(request_return_sync(&pipeline, 72, "screen_return", None));
        assert!(!observe_request_ui(&pipeline, 72, false, false, None));
        sender.send_main_video(&first, 1100, FrameOrigin::Live, Some(since - Duration::from_millis(1)), None).await.unwrap();
        sender.send_video_annexb_from(&first, 1200, FrameOrigin::Cached).await.unwrap();
        sender.send_video_annexb(&[0x41, 9], 2000).await.unwrap();
        assert_eq!(sender.frames_sent(), 1);
        assert_eq!(trace.pending_with_reason("screen_return"), 1);
        assert_eq!(trace.pending_with_reason("requestUI"), 0);
        assert_eq!(trace.pending_with_reason("await_config_idr"), 0);
        sender.observe_source_sync(&[0x65, 3], 3000, VideoCodec::H264, FrameOrigin::Live, None);
        sender.send_video_annexb(&[0x65, 3], 3000).await.unwrap();
        assert_eq!(record(&mut peer, OP_CONFIG).await, config);
        let (header, cipher) = record(&mut peer, OP_FRAME).await;
        let plain = crate::crypto::chacha_open(&[7;32], &nonce64(1), &cipher, &header).unwrap();
        assert_eq!(plain, [0,0,0,2,0x65,3]);
        assert!(trace.pending_return().is_none());
        assert_eq!(pipeline.lock().main_video_connection.as_ref().unwrap().id, 47);
        assert!(!observe_request_ui(&pipeline, 72, false, false, None));
        sender.send_video_annexb(&[0x41, 4], 4000).await.unwrap();
        record(&mut peer, OP_FRAME).await;
        // A new grant supersedes the debounce even before the next requestUI.
        retained_screen_changed(&pipeline, 72, false, 3);
        retained_screen_changed(&pipeline, 72, true, 4);
        let next = trace.pending_return().unwrap();
        assert!(request_return_sync(&pipeline, 72, "screen_return", Some(&old_ack)));
        assert!(!observe_request_ui(&pipeline, 72, false, false, Some(&old_ack)));
        assert_eq!(trace.pending_with_reason("screen_return"), 0);
        let current = trace.reset_token();
        assert!(request_return_sync(&pipeline, 72, "screen_return", Some(&current)));
        assert_eq!(trace.pending_with_reason("screen_return"), 1);
        sender.send_main_video(&first, 4500, FrameOrigin::Live, Some(since), None).await.unwrap();
        assert_eq!(sender.frames_sent(), 3);
        let changed = [0,0,1,0x67,0x42,0,0x20, 0,0,1,0x68,2, 0,0,1,0x65,5];
        sender.send_video_annexb(&changed, 5000).await.unwrap();
        assert_eq!(record(&mut peer, OP_CONFIG).await.1, build_avcc(&[0x67,0x42,0,0x20], &[0x68,2]));
        record(&mut peer, OP_FRAME).await;
        assert!(!current.valid());
        // A previous encoder output can be delayed even past the first new IDR.
        sender.send_main_video(&first, 4600, FrameOrigin::Live, Some(next.since - Duration::from_millis(1)), None).await.unwrap();
        sender.send_video_annexb_from(&first, 4700, FrameOrigin::Cached).await.unwrap();
        assert_eq!(sender.connection_id(), Some(47));
        assert_eq!(sender.frame_counter, 4);
        sender.send_video_annexb(&[0x41, 6], 6000).await.unwrap();
        record(&mut peer, OP_FRAME).await;
        assert_eq!(sender.frame_counter, 5);
    }

    #[tokio::test]
    async fn lincoln_and_m2pro_request_ui_replay_config_before_bare_idr_on_same_encrypted_stream() {
        for (lincoln, m2pro) in [(false, false), (true, false), (false, true)] {
            let replay = lincoln || m2pro;
            let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let client = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let (mut peer, _) = listener.accept().await.unwrap();
            let pipeline = Arc::new(parking_lot::Mutex::new(crate::pipeline::Pipeline::new()));
            pipeline.lock().control_trace_id = Some(72);
            pipeline.lock().m2pro_verified = m2pro;
            let mut sender = ScreenSender::new(client.into_split().1, ScreenCipher::ChaCha([7; 32]), 1848, 672, true);
            sender.attach_diagnostics(pipeline.clone(), 47);
            sender.activate_keyframe_trace();
            let first = [0,0,1,0x67,0x42,0,0x1f, 0,0,1,0x68,1, 0,0,1,0x65,2];
            sender.send_video_annexb(&first, 1000).await.unwrap();
            let config = record(&mut peer, OP_CONFIG).await;
            record(&mut peer, OP_FRAME).await;
            if m2pro {
                // A request between a separate VideoConfig and its IDR belongs to
                // the same recovery, even after the sender consumed the request.
                assert!(observe_request_ui(&pipeline, 72, false, false, None));
                let newer = [0,0,1,0x67,0x42,0,0x20, 0,0,1,0x68,2];
                sender.send_video_annexb(&newer, 1100).await.unwrap();
                record(&mut peer, OP_CONFIG).await;
                assert!(!observe_request_ui(&pipeline, 72, false, false, None));
                sender.send_video_annexb(&[0x65, 1], 1200).await.unwrap();
                record(&mut peer, OP_FRAME).await;
                assert!(!observe_request_ui(&pipeline, 72, false, false, None));
                sender.send_video_annexb(&[0x65, 2], 1300).await.unwrap();
                record(&mut peer, OP_FRAME).await;
                assert_eq!(sender.connection_id(), Some(47));
                assert_eq!(sender.frame_counter, 3);
                // Allow a later independent recovery on this same transport.
                tokio::time::pause();
                tokio::time::advance(Duration::from_secs(2)).await;
                tokio::time::resume();
                sender.send_video_annexb(&first, 1400).await.unwrap();
                assert_eq!(record(&mut peer, OP_CONFIG).await, config);
                record(&mut peer, OP_FRAME).await;
            }
            observe_request_ui(&pipeline, 71, lincoln, false, None);
            observe_receiver_keyframe_request(&pipeline, 72, "forceKeyFrame");
            sender.send_video_annexb(&first, 2000).await.unwrap();
            record(&mut peer, OP_FRAME).await;
            observe_request_ui(&pipeline, 72, lincoln, false, None);
            observe_request_ui(&pipeline, 72, lincoln, false, None);
            sender.send_video_annexb(&[0x41, 9], 3000).await.unwrap();
            sender.send_video_annexb(&[0x65, 3], 4000).await.unwrap();
            if replay {
                assert_eq!(record(&mut peer, OP_CONFIG).await, config);
            } else {
                record(&mut peer, OP_FRAME).await;
            }
            let (header, cipher) = record(&mut peer, OP_FRAME).await;
            let nonce = if m2pro { 5 } else if lincoln { 2 } else { 3 };
            let plain = crate::crypto::chacha_open(&[7;32], &nonce64(nonce), &cipher, &header).unwrap();
            assert_eq!(plain, [0,0,0,2,0x65,3]);
            assert_eq!(sender.connection_id(), Some(47));
            sender.send_video_annexb(&first, 5000).await.unwrap();
            record(&mut peer, OP_FRAME).await;
            // An in-band format change must replace, not follow, the saved config.
            observe_request_ui(&pipeline, 72, lincoln, false, None);
            let changed = [0,0,1,0x67,0x42,0,0x20, 0,0,1,0x68,2, 0,0,1,0x65,4];
            sender.send_video_annexb(&changed, 6000).await.unwrap();
            assert_eq!(record(&mut peer, OP_CONFIG).await.1, build_avcc(&[0x67,0x42,0,0x20], &[0x68,2]));
            record(&mut peer, OP_FRAME).await;
            if replay {
                if m2pro {
                    tokio::time::pause();
                    tokio::time::advance(Duration::from_secs(2)).await;
                    tokio::time::resume();
                }
                observe_request_ui(&pipeline, 72, lincoln, false, None);
                sender.send_video_annexb(&[0,0,1,0x67,0x42,0,0x21, 0,0,1,0x65,5], 7000).await.unwrap();
                assert_eq!(sender.frames_sent(), if m2pro { 8 } else { 5 }, "new SPS alone cannot reuse the previous parameter sets");
                sender.send_video_annexb(&first, 8000).await.unwrap();
                assert_eq!(record(&mut peer, OP_CONFIG).await, config);
                record(&mut peer, OP_FRAME).await;
            }
        }
    }

    #[tokio::test]
    async fn screen_config_alone_cannot_enable_touch_before_the_new_picture() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (_peer, _) = listener.accept().await.unwrap();
        let mut sender = ScreenSender::new(client.into_split().1, ScreenCipher::ChaCha([7; 32]), 64, 48, false);
        let pipeline = Arc::new(parking_lot::Mutex::new(crate::pipeline::Pipeline::new()));
        sender.attach_diagnostics(pipeline.clone(), 1);
        pipeline.lock().set_screen_config_size(Some((96, 72)));
        sender.publish_format(Some((64, 48)), Some((64, 48)));
        assert!(pipeline.lock().screen_config_size.is_none(), "configuration is not a presented picture");
    }

    #[tokio::test]
    async fn old_viewport_configuration_cannot_restore_touch_after_a_round_trip() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (_peer, _) = listener.accept().await.unwrap();
        let mut sender = ScreenSender::new(client.into_split().1, ScreenCipher::ChaCha([7; 32]), 64, 48, false);
        let pipeline = Arc::new(parking_lot::Mutex::new(crate::pipeline::Pipeline::new()));
        sender.attach_diagnostics(pipeline.clone(), 1);
        sender.set_viewport_revision(1);
        pipeline.lock().viewport_revision = 3;
        let size = Some((64, 48));
        sender.publish_format(size, size);
        assert!(pipeline.lock().screen_config_size.is_none());
        assert!(pipeline.lock().video_format.is_none());
        sender.set_viewport_revision(3);
        sender.reset_source();
        assert!(!sender.config_sent);
        sender.publish_format(size, size);
        assert_eq!(sender.written_header_size(), size);
        assert!(pipeline.lock().video_format.is_some());
        assert!(pipeline.lock().screen_config_size.is_none());
    }

    #[tokio::test]
    async fn instrument_config_and_idr_each_use_the_current_write_authority() {
        use std::sync::atomic::{AtomicUsize, Ordering};
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let key = [7; 32];
        let mut sender = ScreenSender::new(client.into_split().1, ScreenCipher::ChaCha(key), 64, 48, false);
        sender.mark_instrument_map();
        sender.set_instrument_connection(336);
        let idr = [0,0,1,0x67,0x42,0,0x1e,0xf4,0,0,1,0x68,0xce,0x3c,0x80,0,0,1,0x65,0x88,0x84];
        assert!(!sender.send_instrument_map_while(&idr, 1_000, &|_| None, Duration::from_millis(750), false).await.unwrap());
        assert!(!sender.config_sent);

        let checks = AtomicUsize::new(0);
        let config_only = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
            (checks.fetch_add(1, Ordering::Relaxed) == 0).then(write)
        };
        assert!(!sender.send_instrument_map_while(&idr, 2_000, &config_only, Duration::from_millis(750), false).await.unwrap());
        assert_eq!(checks.load(Ordering::Relaxed), 2);
        assert_eq!(sender.frame_counter, 0);
        let mut header = [0; HEADER_LEN];
        peer.read_exact(&mut header).await.unwrap();
        assert_eq!(header[4], OP_CONFIG);
        let mut body = vec![0; u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
        peer.read_exact(&mut body).await.unwrap();
        assert!(tokio::time::timeout(Duration::from_millis(40), peer.read_exact(&mut header)).await.is_err());

        assert!(sender.send_instrument_map_while(&idr, 3_000, &|write| Some(write()), Duration::from_millis(750), false).await.unwrap());
        peer.read_exact(&mut header).await.unwrap();
        assert_eq!(header[4], OP_FRAME);
        body.resize(u32::from_le_bytes(header[..4].try_into().unwrap()) as usize, 0);
        peer.read_exact(&mut body).await.unwrap();
        assert!(crate::crypto::chacha_open(&key, &nonce64(0), &body, &header).is_ok());
        let report = sender.diagnostics();
        assert!(report.contains("conn=336 ") && report.contains("acked_bytes=") && report.contains("outq_bytes="));
        assert!(report.contains("idr_gap_ms=-1 "));
        let config_at = sender.instrument_config_at().unwrap();
        sender.rearm_instrument_config();
        assert!(!sender.send_instrument_map_while(&idr, 3_500, &|_| None, Duration::from_millis(750), false).await.unwrap());
        assert_eq!(sender.instrument_config_at(), Some(config_at));
        assert_eq!(sender.frame_counter, 1);
        assert!(sender.send_instrument_map_while(&idr, 4_000, &|write| Some(write()), Duration::from_millis(750), false).await.unwrap());
        for opcode in [OP_CONFIG, OP_FRAME] {
            tokio::time::timeout(Duration::from_secs(1), peer.read_exact(&mut header)).await.unwrap().unwrap();
            assert_eq!(header[4], opcode);
            body.resize(u32::from_le_bytes(header[..4].try_into().unwrap()) as usize, 0);
            peer.read_exact(&mut body).await.unwrap();
        }
        assert!(crate::crypto::chacha_open(&key, &nonce64(1), &body, &header).is_ok());
        assert!(sender.instrument_idr_gap_ms.is_some());

        // A withdrawn ID8.5 delayed refresh cannot leak into a clear frame
        // or the next normal IDR after the main screen is returned.
        let budget = Duration::from_millis(750);
        let current = |write: &mut dyn FnMut() -> std::io::Result<usize>| Some(write());
        assert!(!sender.send_instrument_map_while(&idr, 5_000, &|_| None, budget, true).await.unwrap());
        assert!(sender.send_instrument_map_while(&idr, 6_000, &current, budget, false).await.unwrap());
        checks.store(0, Ordering::Relaxed);
        assert!(!sender.send_instrument_map_while(&idr, 7_000, &config_only, budget, true).await.unwrap());
        assert_eq!(checks.load(Ordering::Relaxed), 2);
        assert!(sender.send_instrument_map_while(&idr, 8_000, &current, budget, false).await.unwrap());
        for opcode in [OP_FRAME, OP_CONFIG, OP_FRAME] {
            tokio::time::timeout(Duration::from_secs(1), peer.read_exact(&mut header)).await.unwrap().unwrap();
            assert_eq!(header[4], opcode);
            body.resize(u32::from_le_bytes(header[..4].try_into().unwrap()) as usize, 0);
            peer.read_exact(&mut body).await.unwrap();
        }
        assert!(crate::crypto::chacha_open(&key, &nonce64(3), &body, &header).is_ok());
    }

    #[tokio::test]
    async fn take_during_tcp_backpressure_rejects_previous_grant_before_first_byte() {
        use std::sync::atomic::{AtomicUsize, Ordering};
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let pipeline = Arc::new(parking_lot::Mutex::new(crate::pipeline::Pipeline::new()));
        pipeline.lock().control_trace_id = Some(72);
        let mut sender = ScreenSender::new(client.into_split().1,
            ScreenCipher::AesCtr(Aes128CtrStream::new(&[7;16], &[0;16])), 1024, 522, false);
        sender.attach_diagnostics(pipeline.clone(), 47);
        sender.activate_keyframe_trace();
        let idr = [0,0,1,0x67,0x42,0,0x1f, 0,0,1,0x68,1, 0,0,1,0x65,2];
        retained_screen_changed(&pipeline, 72, false, 1);
        retained_screen_changed(&pipeline, 72, true, 2);
        let calls = AtomicUsize::new(0);
        let check = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
            if calls.fetch_add(1, Ordering::Relaxed) == 1 {
                retained_screen_changed(&pipeline, 72, false, 3);
                retained_screen_changed(&pipeline, 72, true, 4);
                Some(Err(std::io::ErrorKind::WouldBlock.into()))
            } else { Some(write()) }
        };
        assert!(!sender.send_external_video_while(&idr, 1000, FrameOrigin::Live, &check).await.unwrap());
        let first_config = record(&mut peer, OP_CONFIG).await;
        assert_eq!(sender.frame_counter, 0);
        sender.send_video_annexb(&[0x65, 3], 2000).await.unwrap();
        assert_eq!(record(&mut peer, OP_CONFIG).await, first_config);
        let (_, mut picture) = record(&mut peer, OP_FRAME).await;
        Aes128CtrStream::new(&[7;16], &[0;16]).apply_keystream(&mut picture);
        assert_eq!(picture, [0,0,0,2,0x65,3]);
        assert_eq!(sender.connection_id(), Some(47));
    }

    #[tokio::test]
    async fn external_video_revocation_before_first_byte_preserves_aes_stream() {
        use std::sync::atomic::{AtomicUsize, Ordering};
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let key = [7; 16];
        let iv = [0; 16];
        let mut sender = ScreenSender::new(client.into_split().1,
            ScreenCipher::AesCtr(Aes128CtrStream::new(&key, &iv)), 64, 48, false);
        let idr = [0,0,1,0x67,0x42,0,0x1e,0xf4,0,0,1,0x68,0xce,0x3c,0x80,0,0,1,0x65,0x88,0x84];
        let writes = AtomicUsize::new(0);
        let blocked_config = |_: &mut dyn FnMut() -> std::io::Result<usize>| None;
        assert!(!sender.send_external_video_while(&idr, 1_000, FrameOrigin::Live, &blocked_config).await.unwrap());
        assert!(!sender.config_sent);

        let block_picture = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
            match writes.fetch_add(1, Ordering::Relaxed) {
                0 => Some(write()),
                1 => Some(Err(std::io::ErrorKind::WouldBlock.into())),
                _ => None,
            }
        };
        assert!(!sender.send_external_video_while(&idr, 2_000, FrameOrigin::Live, &block_picture).await.unwrap());
        assert_eq!(writes.load(Ordering::Relaxed), 3);
        assert_eq!(sender.frame_counter, 0);
        let mut header = [0; HEADER_LEN];
        peer.read_exact(&mut header).await.unwrap();
        assert_eq!(header[4], OP_CONFIG);
        let mut body = vec![0; u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
        peer.read_exact(&mut body).await.unwrap();
        assert!(tokio::time::timeout(Duration::from_millis(40), peer.read_u8()).await.is_err());

        assert!(sender.send_external_video_while(&idr, 3_000, FrameOrigin::Live, &|write| Some(write())).await.unwrap());
        peer.read_exact(&mut header).await.unwrap();
        assert_eq!(header[4], OP_FRAME);
        body.resize(u32::from_le_bytes(header[..4].try_into().unwrap()) as usize, 0);
        peer.read_exact(&mut body).await.unwrap();
        Aes128CtrStream::new(&key, &iv).apply_keystream(&mut body);
        assert_eq!(body, [0,0,0,3,0x65,0x88,0x84]);
    }

    #[tokio::test]
    async fn instrument_probe_rejects_a_changed_canvas_before_writing_video_config() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let mut sender = ScreenSender::new(client.into_split().1, ScreenCipher::ChaCha([7; 32]), 1920, 900, false);
        sender.mark_instrument_probe(1, 2);

        // The Xiaomi hardware encoder's visible SPS is 1920×900 after cropping.
        let mut sample = vec![0,0,0,1,0x67,0x42,0x80,0x28,0xda,0x01,0xe0,0x1c,0xfe,0x79,0xa8,0x28,0x30,0x28,0x36,0x85,0x09,0xa8];
        sample.extend_from_slice(&[0,0,1,0x68,0xce,0x3c,0x80,0,0,1,0x65,0x88,0x84]);
        let write = |write: &mut dyn FnMut() -> std::io::Result<usize>| Some(write());
        let budget = Duration::from_millis(750);
        assert!(sender.send_instrument_map_while(&sample, 1_000, &write, budget, false).await.unwrap());
        for opcode in [OP_CONFIG, OP_FRAME] {
            let mut header = [0; HEADER_LEN];
            peer.read_exact(&mut header).await.unwrap();
            assert_eq!(header[4], opcode);
            let mut body = vec![0; u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
            peer.read_exact(&mut body).await.unwrap();
            if opcode == OP_CONFIG {
                assert_eq!(f32::from_le_bytes(header[16..20].try_into().unwrap()), 1920.0);
                assert_eq!(f32::from_le_bytes(header[20..24].try_into().unwrap()), 900.0);
                assert_eq!(crate::h264::avcc_dimensions(&body), Some((1920, 900)));
            }
        }

        let changed = [0,0,1,0x67,0x42,0,0x1e,0xf4,0,0,1,0x68,0xce,0x3c,0x80,0,0,1,0x41,0x88,0x84];
        let error = sender.send_instrument_map_while(&changed, 2_000, &write, budget, false).await.unwrap_err();
        assert_eq!(error.kind(), std::io::ErrorKind::InvalidData);
        assert!(tokio::time::timeout(Duration::from_millis(40), peer.read_u8()).await.is_err());
    }

    #[tokio::test]
    async fn instrument_frame_finishes_after_its_card_is_revoked_mid_record() {
        use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client = tokio::net::TcpSocket::new_v4().unwrap();
        client.set_send_buffer_size(4096).unwrap();
        let socket = client.connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let key = [7; 32];
        let mut sender = ScreenSender::new(socket.into_split().1, ScreenCipher::ChaCha(key), 64, 48, false);
        sender.mark_instrument_map();
        let mut idr = vec![0,0,1,0x67,0x42,0,0x1e,0xf4,0,0,1,0x68,0xce,0x3c,0x80,0,0,1,0x65,0x88,0x84];
        idr.resize(512 * 1024, 0x55);
        let config_written = AtomicBool::new(false);
        let frame_prefix = AtomicUsize::new(0);
        let write_while_bound = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
            if frame_prefix.load(Ordering::Relaxed) != 0 { return None; }
            let result = write();
            if let Ok(size) = result {
                if size != 0 && config_written.swap(true, Ordering::Relaxed) {
                    frame_prefix.store(size, Ordering::Relaxed);
                }
            }
            Some(result)
        };
        let receive = async {
            let mut header = [0; HEADER_LEN];
            for opcode in [OP_CONFIG, OP_FRAME] {
                peer.read_exact(&mut header).await.unwrap();
                assert_eq!(header[4], opcode);
                let mut body = vec![0; u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
                peer.read_exact(&mut body).await.unwrap();
                if opcode == OP_FRAME {
                    let first = frame_prefix.load(Ordering::Relaxed);
                    assert!((1..HEADER_LEN + body.len()).contains(&first), "expected a partial first write");
                    let frame = crate::crypto::chacha_open(&key, &nonce64(0), &body, &header).unwrap();
                    assert_eq!(&frame[4..], *annexb_nals(&idr).last().unwrap());
                }
            }
        };
        let send = sender.send_instrument_map_while(&idr, 1_000, &write_while_bound, Duration::from_millis(750), false);
        let (sent, _) = tokio::time::timeout(Duration::from_secs(3), async { tokio::join!(send, receive) }).await.unwrap();
        assert!(sent.unwrap());
        assert!(!sender.send_instrument_map_while(&idr, 2_000, &write_while_bound, Duration::from_millis(750), false).await.unwrap());
        assert_eq!(sender.frames_sent(), 1);
    }

    #[tokio::test(start_paused = true)]
    async fn ccnc_keepalive_waits_a_full_second_after_a_slow_first_write() {
        use tokio::time::{advance, Instant};
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (_peer, _) = listener.accept().await.unwrap();
        let mut sender = ScreenSender::new(socket.into_split().1, ScreenCipher::ChaCha([0;32]), 1920, 720, false);
        sender.delay_ccnc_first_keep_alive();
        // Reproduce an 800 ms TCP stall without relying on the OS send buffer size.
        advance(Duration::from_secs(3)).await;
        let started = Instant::now();
        let (_, first_ms) = sender.keep_alive_window();
        assert!(!ScreenSender::keep_alive_gap(first_ms, 200));
        assert!(!ScreenSender::keep_alive_gap(first_ms, 699));
        assert!(ScreenSender::keep_alive_gap(first_ms, 700));
        advance(Duration::from_millis(800)).await;
        sender.maybe_send_keep_alive().await.unwrap();
        sender.last_keep_alive = started;
        let (_, next_ms) = sender.keep_alive_window();
        assert!(!ScreenSender::keep_alive_gap(next_ms, 1499));
        assert!(ScreenSender::keep_alive_gap(next_ms, 1500));
        for ms in [200, 799] {
            advance(Duration::from_millis(ms)).await;
            sender.maybe_send_keep_alive().await.unwrap();
            assert_eq!(sender.keep_alive_count, 1);
        }
        advance(Duration::from_millis(1)).await;
        sender.maybe_send_keep_alive().await.unwrap();
        assert_eq!(sender.keep_alive_count, 2);
        assert_eq!(sender.last_interval_ms, Some(1000));
    }

    #[tokio::test(start_paused = true)]
    async fn keepalive_reports_completed_intervals_for_each_body_mode() {
        for (stats, mode) in [(true, "stats"), (false, "empty")] {
            let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let socket = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let (_peer, _) = listener.accept().await.unwrap();
            let mut sender = ScreenSender::new(socket.into_split().1, ScreenCipher::ChaCha([0;32]), 640, 480, stats);
            tokio::time::advance(Duration::from_millis(1100)).await;
            sender.maybe_send_keep_alive().await.unwrap();
            tokio::time::advance(Duration::from_millis(300)).await;
            sender.maybe_send_keep_alive().await.unwrap();
            tokio::time::advance(Duration::from_millis(1700)).await;
            sender.maybe_send_keep_alive().await.unwrap();
            let report = sender.diagnostics();
            for fact in ["keepalive_writes=2", "first_keepalive_ms=1100", "last_interval_ms=2000",
                "max_interval_ms=2000", &format!("keepalive_mode={mode}")] {
                assert!(report.contains(fact), "missing {fact} in {report}");
            }
        }
    }

    #[tokio::test]
    async fn real_encoder_hevc_fixture_has_cropped_hvc1_and_authenticated_idr() {
        let csd=include_bytes!("../tests/fixtures/hevc-phone/csd0.annexb");
        let frame=include_bytes!("../tests/fixtures/hevc-phone/keyframe.annexb");
        let parameters=annexb_nals(csd);
        let get=|kind|parameters.iter().copied().find(|n|crate::hevc::nal_type(n)==Some(kind)).unwrap();
        let (expected_config,size)=crate::hevc::build_config(get(32),get(33),get(34)).unwrap();
        assert_eq!(size,(2732,794));
        assert_eq!(&expected_config[32..36],&[0x0a,0xac,0x03,0x1a]);
        assert_eq!(&expected_config[90..94],b"hvcC");
        assert_eq!(expected_config[95]&31,1); // Main profile from actual encoder SPS.
        let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client=tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer,_)=listener.accept().await.unwrap();let (_,w)=client.into_split();
        let mut sender=ScreenSender::new(w,ScreenCipher::ChaCha([0x23;32]),size.0,size.1,false);
        sender.set_hevc_allowed(true);sender.set_video_codec(VideoCodec::Hevc).unwrap();
        sender.send_video_annexb(csd,10_000).await.unwrap();
        let mut header=[0;128];peer.read_exact(&mut header).await.unwrap();
        assert_eq!(&header[4..8],&[1,0,0x1e,1]);
        assert_eq!(f32::from_le_bytes(header[16..20].try_into().unwrap()),2732.0);
        assert_eq!(f32::from_le_bytes(header[20..24].try_into().unwrap()),794.0);
        let mut config=vec![0;u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
        peer.read_exact(&mut config).await.unwrap();assert_eq!(config,expected_config);
        assert_eq!(sender.frames_sent(),0);assert_eq!(sender.frame_counter,0);
        sender.send_video_annexb(frame,20_000).await.unwrap();
        peer.read_exact(&mut header).await.unwrap();assert_eq!(&header[4..8],&[0,0x10,0,0]);
        assert_eq!(&header[8..16],&ntp_le_from_us(20_000));
        let mut encrypted=vec![0;u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];peer.read_exact(&mut encrypted).await.unwrap();
        let mut expected_frame=Vec::new();let mut has_idr=false;
        for nal in annexb_nals(frame) {
            let kind=crate::hevc::nal_type(nal).unwrap();has_idr|=kind==20;
            if !matches!(kind,32..=34|39|40) {expected_frame.extend_from_slice(&(nal.len() as u32).to_be_bytes());expected_frame.extend_from_slice(nal);}
        }
        assert!(has_idr);assert_eq!(crate::crypto::chacha_open(&[0x23;32],&nonce64(0),&encrypted,&header).unwrap(),expected_frame);
        assert_eq!(sender.frames_sent(),1);assert_eq!(sender.frame_counter,1);
    }

    #[tokio::test]
    async fn hevc_requires_agreement_and_preserves_cipher_counter_through_codec_change() {
        let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client=tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer,_)=listener.accept().await.unwrap();let (_,w)=client.into_split();
        let mut sender=ScreenSender::new(w,ScreenCipher::ChaCha([7;32]),1920,1080,false);
        assert_eq!(sender.set_video_codec(VideoCodec::Hevc).unwrap_err().kind(),std::io::ErrorKind::Unsupported);
        sender.frame_counter=9;sender.set_hevc_allowed(true);sender.set_video_codec(VideoCodec::Hevc).unwrap();
        let pack=|nals:Vec<Vec<u8>>|nals.into_iter().flat_map(|n|[vec![0,0,0,1],n].concat()).collect::<Vec<_>>();
        let sps=crate::hevc::tests::fixture_sps();
        let config=pack(vec![vec![0x40,1,12],sps,vec![0x44,1,0xc0]]);
        sender.send_video_annexb(&config,1000).await.unwrap();
        let mut h=[0;128];peer.read_exact(&mut h).await.unwrap();assert_eq!(&h[4..8],&[1,0,0x1e,1]);
        let mut body=vec![0;u32::from_le_bytes(h[..4].try_into().unwrap()) as usize];peer.read_exact(&mut body).await.unwrap();assert_eq!(&body[4..8],b"hvc1");assert_eq!(sender.frame_counter,9);
        sender.send_video_annexb(&pack(vec![vec![2,1,0x80]]),2000).await.unwrap();assert_eq!(sender.frames_sent(),0);
        sender.send_video_annexb(&pack(vec![vec![0x26,1,0x80]]),3000).await.unwrap();
        peer.read_exact(&mut h).await.unwrap();assert_eq!(h[5],0x10);
        let mut encrypted=vec![0;u32::from_le_bytes(h[..4].try_into().unwrap()) as usize];peer.read_exact(&mut encrypted).await.unwrap();
        assert_eq!(crate::crypto::chacha_open(&[7;32],&nonce64(9),&encrypted,&h).unwrap(),vec![0,0,0,3,0x26,1,0x80]);
        sender.send_video_annexb(&pack(vec![vec![0x44,1,0xc1],vec![2,1,0x80]]),4000).await.unwrap();
        assert_eq!(sender.frames_sent(),1);assert!(sender.waiting_idr);assert_eq!(sender.frame_counter,10);
        sender.set_video_codec(VideoCodec::H264).unwrap();assert_eq!(sender.frame_counter,10);assert!(!sender.config_sent);
    }

    #[tokio::test]
    async fn old_stretch_preference_never_overrides_encoded_size_even_after_source_reset() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let (_, write) = client.into_split();
        let mut sender = ScreenSender::new(write, ScreenCipher::ChaCha([7;32]), 2560, 744, true);
        let avcc = build_avcc(&[0x67,0x42,0,0x1f], &[0x68,1]);
        // Stale enabled preferences must remain safe across source size changes/new rounds.
        for (step, expected) in [(0,(2560,744)), (1,(2560,744)), (2,(1920,720)), (3,(1920,720))] {
            match step {
                1 => sender.set_display_target(2736,800),
                2 => { sender.set_size(1920,720); sender.reset_source(); },
                3 => sender.set_display_target(0,800),
                _ => {},
            }
            assert_eq!(sender.size(), if step < 2 {(2560,744)} else {(1920,720)});
            sender.send_config(&avcc).await.unwrap();
            let mut header = [0u8;HEADER_LEN];
            peer.read_exact(&mut header).await.unwrap();
            assert_eq!(f32::from_le_bytes(header[16..20].try_into().unwrap()), expected.0 as f32);
            assert_eq!(f32::from_le_bytes(header[20..24].try_into().unwrap()), expected.1 as f32);
            let mut body = vec![0;u32::from_le_bytes(header[0..4].try_into().unwrap()) as usize];
            peer.read_exact(&mut body).await.unwrap();
            assert_eq!(body,avcc); // SPS/PPS and encoded resolution are untouched.
        }
        // Even stale source metadata cannot override a parseable cropped SPS.
        let sps = [0x67,0x42,0xc0,0x28,0xda,0x01,0xe0,0x08,0x9f,0x97,0x01,0x01,0x01,0x02];
        let avcc = build_avcc(&sps, &[0x68,1]);
        sender.set_display_target(2736,800);
        sender.send_config(&avcc).await.unwrap();
        let mut header = [0u8;HEADER_LEN];
        peer.read_exact(&mut header).await.unwrap();
        assert_eq!(f32::from_le_bytes(header[16..20].try_into().unwrap()), 1920.0);
        assert_eq!(f32::from_le_bytes(header[20..24].try_into().unwrap()), 1080.0);
        let mut body = vec![0;avcc.len()];
        peer.read_exact(&mut body).await.unwrap();
        assert_eq!(body, avcc);
    }

    #[tokio::test]
    async fn fresh_stream_waits_for_config_and_idr_then_encrypts_with_actual_header() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let (_r, write) = client.into_split();
        let mut sender = ScreenSender::new(write, ScreenCipher::ChaCha([7; 32]), 1920, 560, true);
        let (written, mut first_frame) = tokio::sync::watch::channel(None);
        let modes = Arc::new(parking_lot::Mutex::new(crate::modes::Modes::initial()));
        let revision = modes.lock().screen_grant_generation();
        sender.attach_diagnostics(Arc::new(parking_lot::Mutex::new(crate::pipeline::Pipeline::new())), 7);
        sender.first_frame_written = Some(crate::screen_session::MainFrameSignal { modes, written });
        sender.send_video_annexb(&[0, 0, 0, 1, 0x41, 9], 1000).await.unwrap();
        assert_eq!(sender.frames_sent(), 0);
        assert!(!first_frame.has_changed().unwrap());
        let access_unit = [0,0,0,1,0x67,0x42,0,0x1f, 0,0,0,1,0x68,1, 0,0,0,1,0x65,2];
        sender.send_video_annexb(&access_unit, 2000).await.unwrap();
        assert!(first_frame.has_changed().unwrap());
        assert_eq!(*first_frame.borrow_and_update(), Some(crate::screen_session::GrantedTransport { revision, connection_id: 7 }));
        let mut header = [0u8; 128];
        peer.read_exact(&mut header).await.unwrap();
        assert_eq!(header[4], OP_CONFIG);
        assert_eq!(header[6], SCREEN_FLAG_ENCRYPTED);
        assert_eq!(f32::from_le_bytes(header[20..24].try_into().unwrap()), 560.0);
        let mut config = vec![0; u32::from_le_bytes(header[0..4].try_into().unwrap()) as usize];
        peer.read_exact(&mut config).await.unwrap();
        assert_eq!(config, build_avcc(&[0x67,0x42,0,0x1f], &[0x68,1]));
        peer.read_exact(&mut header).await.unwrap();
        let mut cipher = vec![0; u32::from_le_bytes(header[0..4].try_into().unwrap()) as usize];
        peer.read_exact(&mut cipher).await.unwrap();
        let plain = crate::crypto::chacha_open(&[7;32], &nonce64(0), &cipher, &header).unwrap();
        assert_eq!(plain, vec![0,0,0,2,0x65,2]);
        assert_eq!(sender.frames_sent(), 1);
        // Borrowing the screen pauses video, not its independent keepAlive.
        let owned = std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false));
        sender.set_ownership(owned.clone());
        sender.send_video_annexb(&access_unit, 3000).await.unwrap();
        assert_eq!(sender.frames_sent(), 1);
        owned.store(true, std::sync::atomic::Ordering::Release);
        sender.send_video_annexb(&[0,0,0,1,0x41,9], 4000).await.unwrap();
        assert_eq!(sender.frames_sent(), 1);
        sender.send_video_annexb(&access_unit, 5000).await.unwrap();
        assert_eq!(sender.frames_sent(), 2);
        assert!(!first_frame.has_changed().unwrap());
        assert_eq!(sender.source_frames, 5);
        assert_eq!(sender.ownership_skips, 1);
        assert_eq!(sender.sync_skips, 2);
        assert_eq!(sender.written_idrs, 2);
        assert_eq!(sender.wire_bytes, 2 * (128 + 6 + 16));
    }

    #[tokio::test]
    async fn stats_keepalive_remains_plaintext_before_any_video() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let (_, write) = client.into_split();
        let mut s = ScreenSender::new(write, ScreenCipher::ChaCha([7;32]), 1920, 560, true);
        s.last_keep_alive = tokio::time::Instant::now() - Duration::from_secs(2);
        s.maybe_send_keep_alive().await.unwrap();
        let mut header = [0;128]; peer.read_exact(&mut header).await.unwrap();
        assert_eq!(header[4], OP_KEEP_ALIVE_WITH_BODY);
        let n = u32::from_le_bytes(header[..4].try_into().unwrap()) as usize;
        assert_eq!(f32::from_le_bytes(header[124..].try_into().unwrap()), n as f32);
        let mut body = vec![0;n]; peer.read_exact(&mut body).await.unwrap();
        assert!(crate::bplist::parse(&body).unwrap().get("encoderCurrentFPS").is_some());
        assert_eq!(s.frame_counter, 0);
    }
}


