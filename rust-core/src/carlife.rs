//! Local CarWith/CarLife transport. Xiaomi requires seven owned channels and an
//! authenticated CONTENT_ENCRYPTION handshake. System CarLife probes this flow
//! and public 3.0 or 3.2 in isolated rounds; package versions never determine encryption.
//! CMD/CTRL/DATA use 8-byte headers; VIDEO/MEDIA/TTS/VR use 12-byte headers.
//! CarWith DATA is port 9440. Do not mix generic CarLife assumptions with this path.

pub(crate) mod navigation;
mod media_info;
mod session;
pub(crate) use session::VoiceRoute;
mod protocol_selection;
use protocol_selection::RoundEnd;
pub(crate) mod vehicle_gps;
pub(crate) mod theme;
mod log_sampling;
mod video;
pub(crate) use video::source_dimensions_from_nals;
mod recovery;
use recovery::{ListenerWait, SyncRetry};
pub(crate) mod microphone;
pub(super) mod channel_diagnostics;
use channel_diagnostics::{ChannelEnd, RoundChannels};
mod voice_audio;

use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::future::{poll_fn, Future};
use std::task::Poll;
use std::time::Duration;

use parking_lot::Mutex;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;
use tokio::sync::{mpsc, watch, Notify};

use crate::engine::CarLifeEvent;
use crate::emit_log;

// ---------------------------------------------------------------- 端口

pub const PORT_CMD: u16 = 7240;
pub const PORT_VIDEO: u16 = 8240;
pub const PORT_MEDIA: u16 = 9240;
pub const PORT_TTS: u16 = 9241;
pub const PORT_VR: u16 = 9242;
pub const PORT_CTRL: u16 = 9340;
/// CarWith（小米 CarLife）额外开的数据通道；公版 CarLife 没有这一路。
pub const PORT_DATA: u16 = 9440;

// ---------------------------------------------------------------- CMD 消息 ID

const CMD_HU_PROTOCOL_VERSION: u32 = 0x0001_8001;
const CMD_VERSION_MATCH_STATUS: u32 = 0x0001_0002;
const CMD_HU_INFO: u32 = 0x0001_8003;
const CMD_MD_INFO: u32 = 0x0001_0004;
const CMD_VIDEO_ENCODER_INIT: u32 = 0x0001_8007;
const CMD_VIDEO_ENCODER_INIT_DONE: u32 = 0x0001_0008;
const CMD_VIDEO_ENCODER_START: u32 = 0x0001_8009;
/// HU→MD：暂停编码（断开前发，让手机正常收尾，不留在半开状态）
/// HU→MD：让手机 CarLife 进入 Home（投屏）界面。**没有这条它就一直停在自己的落地页**。
/// HU→MD：进入 Phone 界面。
/// HU→MD：进入 Map 界面。
/// HU→MD：进入 Music 界面。
/// HU→MD：把 CarLife 切回前台（AOA 场景用）。
const CMD_HU_GO_TO_FOREGROUND: u32 = 0x0001_8025;
const CMD_SCREEN_ON: u32 = 0x0001_0018;
const CMD_FOREGROUND: u32 = 0x0001_001B;
const CMD_GO_TO_DESKTOP: u32 = 0x0001_0021;
const CMD_HU_STATISTIC_INFO: u32 = 0x0001_8027;
/// 模块级控制（文档 §10.2.2）：CarlifeModuleStatusList{cnt, moduleStatus{moduleID,statusID}}
const CMD_HU_AUTHEN_REQUEST: u32 = 0x0001_8048;
const CMD_MD_AUTHEN_RESPONSE: u32 = 0x0001_0049;
const CMD_HU_AUTHEN_RESULT: u32 = 0x0001_804A;
const CMD_MD_AUTHEN_RESULT: u32 = 0x0001_004B;
const CMD_MD_FEATURE_CONFIG_REQUEST: u32 = 0x0001_0051;
const CMD_HU_FEATURE_CONFIG_RESPONSE: u32 = 0x0001_8052;
const CMD_MD_EXIT: u32 = 0x0001_0059;
// ---- CONTENT_ENCRYPTION（协商能力，不由 Android 包名/版本决定）----
const CMD_MD_RSA_KEY_REQUEST: u32 = 0x0001_006A;
const CMD_MD_AES_SEED: u32 = 0x0001_006C;
const CMD_MD_ENCRYPT_READY: u32 = 0x0001_006E;
const CMD_HU_MD_AUTH_RESULT_ACK: u32 = 0x0001_804C;
const CMD_HU_RSA_PUBLIC_KEY: u32 = 0x0001_806B;
const CMD_HU_AES_ACK: u32 = 0x0001_806D;

/// 取 protobuf 里第一个指定 field 的 length-delimited 字符串。
fn pb_first_string(payload: &[u8], want_field: u32) -> Option<String> {
    let mut i = 0usize;
    while i < payload.len() {
        let (key, n) = pb_read_varint(payload, i)?;
        i = n;
        let field = (key >> 3) as u32;
        let wire = (key & 7) as u8;
        match wire {
            0 => { let (_, n) = pb_read_varint(payload, i)?; i = n; }
            2 => {
                let (len, n) = pb_read_varint(payload, i)?;
                i = n;
                let end = i.checked_add(len as usize)?;
                if end > payload.len() { return None; }
                if field == want_field {
                    return Some(String::from_utf8_lossy(&payload[i..end]).to_string());
                }
                i = end;
            }
            1 => i = i.checked_add(8)?,
            5 => i = i.checked_add(4)?,
            _ => return None,
        }
    }
    None
}

fn pb_read_varint(buf: &[u8], mut i: usize) -> Option<(u64, usize)> {
    let mut shift = 0u32;
    let mut out = 0u64;
    while i < buf.len() && shift < 64 {
        let b = buf[i];
        out |= ((b & 0x7f) as u64) << shift;
        i += 1;
        if b & 0x80 == 0 { return Some((out, i)); }
        shift += 7;
    }
    None
}

// 媒体/视频/TTS 通道消息（12 字节头内的 service_type）
const VIDEO_DATA: u32 = 0x0002_0001;
const VIDEO_HEARTBEAT: u32 = 0x0002_0002;
const MEDIA_INIT: u32 = 0x0003_0001;
const MEDIA_STOP: u32 = 0x0003_0002;
const MEDIA_PAUSE: u32 = 0x0003_0003;
const MEDIA_RESUME: u32 = 0x0003_0004;
const MEDIA_DATA: u32 = 0x0003_0006;
const TTS_INIT: u32 = 0x0004_0001;
const TTS_STOP: u32 = 0x0004_0002;
const TTS_DATA: u32 = 0x0004_0003;

// CTRL 通道（8 字节头）
const CTRL_CAR_HARD_KEY_CODE: u32 = 0x68008;
const SELECTOR_NEXT: u64 = 6;
const SELECTOR_PREVIOUS: u64 = 7;

/// 触摸动作（CarLife 语义：0=DOWN / 1=UP / 2=MOVE，**不是** Android 的 1/2/3）。
pub const TOUCH_DOWN: u32 = 0;
pub const TOUCH_UP: u32 = 1;
pub const TOUCH_MOVE: u32 = 2;

/// 协议版本（CarLifeWirelessBox 默认 v3.2，实测 CarWith 接受）。
    const PROTOCOL_MAJOR: u32 = 4;   // mcarplay 实测：CarWith 用 4.1
    const PROTOCOL_MINOR: u32 = 1;

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum CarLifeDialect {
    #[default]
    CarWithEncrypted41,
    SystemPlain30,
    SystemPlain32,
    /// Automatic selection is resolved to a concrete dialect before a round starts.
    SystemAuto,
}

impl CarLifeDialect {
    pub(crate) fn is_system_plain(self) -> bool {
        matches!(self, Self::SystemPlain30 | Self::SystemPlain32)
    }

    fn supports_native_canvas(self) -> bool {
        matches!(self, Self::SystemPlain32 | Self::CarWithEncrypted41)
    }
}

#[derive(Clone)]
pub struct CarLifeConfig {
    pub dialect: CarLifeDialect,
    pub manufacturer: String,
    pub model: String,
    pub width: u32,
    pub height: u32,
    pub fps: u32,
    pub(crate) source_max_edge: Option<u32>,
    pub(crate) source_budget: Option<CarWithSourcePolicy>,
    pub(crate) recover_missing_first_frame: bool,
    pub(crate) cached_system_canvas: Option<SystemCanvasHint>,
    pub navigation_updates: bool,
    pub microphone: Option<Arc<crate::mic_probe::ProbeControl>>,
    pub(crate) vehicle_gps: Option<Arc<vehicle_gps::PendingLocation>>,
    pub(crate) theme: Option<theme::ThemeSource>,
    /// `HU_INFO` 里 required 的 `btaddress`（车机蓝牙 MAC）。
    pub bt_address: String,
    /// `HU_INFO` 里 required 的 `btname`（车机蓝牙名）。
    pub bt_name: String,
}

impl CarLifeConfig {
    fn source_canvas(&self, width: u32, height: u32) -> (u32, u32) {
        fit_video_canvas(width, height, self.source_max_edge.unwrap_or(2560))
    }

    fn source_fps(&self, fps: u32) -> u32 {
        if self.source_max_edge.is_some() { fps.min(30) } else { fps }
    }

    fn select_source(&self, size: (u32, u32), fps: u32, declared: bool, preserve_canvas: bool) -> (CarWithVideoMode, Option<CarWithSourceBudget>) {
        if preserve_canvas {
            let size = fit_video_canvas(size.0, size.1, 2560);
            // An explicit mode overrides the router's provisional cap. None
            // would ask it to keep using that cap.
            return ((size, fps), Some(CarWithSourceBudget { size, fps, limited: false }));
        }
        let budget = self.source_budget.as_ref().filter(|_| declared)
            .and_then(|policy| policy.select(size, fps));
        let mode = budget.map(|budget| (budget.size, budget.fps))
            .unwrap_or_else(|| (self.source_canvas(size.0, size.1), self.source_fps(fps)));
        (mode, budget)
    }

    fn publish_source_budget(&self, budget: Option<CarWithSourceBudget>) {
        if let Some(policy) = &self.source_budget { policy.publish(budget); }
    }

    fn select_native_canvas(&self, size: (u32, u32), fps: u32, budget: Option<CarWithSourceBudget>) -> Option<CarWithSourceBudget> {
        (self.dialect.supports_native_canvas() && valid_native_canvas(size) &&
            self.source_max_edge.is_none() &&
            (self.source_budget.is_none() || budget.is_some_and(|budget| !budget.limited)))
            .then_some(CarWithSourceBudget { size, fps, limited: false })
    }
}

fn valid_native_canvas((width, height): (u32, u32)) -> bool {
    // The CarWith host accepts dimensions up to 4096. The source encoder uses even pixels.
    [width, height].into_iter().all(|dimension| (2..=4096).contains(&dimension) && dimension % 2 == 0)
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum NativeCanvas {
    Idle,
    AwaitingVideo { epoch: u64, deadline: tokio::time::Instant },
    Accepted,
    Rejected,
}

impl NativeCanvas {
    fn awaiting_video(self) -> bool { matches!(self, Self::AwaitingVideo { .. }) }
}

fn matches_native_canvas(requested: (u32, u32), ack: Option<(u32, u32)>, sps: Option<(u32, u32)>) -> bool {
    ack == sps && sps.is_some_and(|size| valid_native_canvas(size) &&
        (size.0.max(size.1) <= 2560 || size.0 <= requested.0 && size.1 <= requested.1))
}

pub(crate) type CarWithVideoMode = ((u32, u32), u32);

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct CarWithSourceBudget {
    pub size: (u32, u32),
    pub fps: u32,
    pub limited: bool,
}

#[derive(Clone)]
pub(crate) struct CarWithSourcePolicy {
    resolve: Arc<dyn Fn((u32, u32), u32) -> Option<CarWithVideoMode> + Send + Sync>,
    last: Arc<Mutex<Option<(CarWithVideoMode, Option<CarWithSourceBudget>)>>>,
    selected: watch::Sender<Option<CarWithSourceBudget>>,
}

impl CarWithSourcePolicy {
    pub(crate) fn new(resolve: impl Fn((u32, u32), u32) -> Option<CarWithVideoMode> + Send + Sync + 'static) -> Self {
        Self { resolve: Arc::new(resolve), last: Arc::new(Mutex::new(None)), selected: watch::Sender::new(None) }
    }

    fn begin_session(&self) {
        // The source service survives CMD reconnects. Cache only within one
        // handshake, including when the last capability query returned None.
        *self.last.lock() = None;
        self.publish(None);
    }

    fn select(&self, size: (u32, u32), fps: u32) -> Option<CarWithSourceBudget> {
        let mut last = self.last.lock();
        if let Some((input, result)) = *last {
            if input == (size, fps) { return result; }
        }
        let result = (self.resolve)(size, fps).map(|(selected_size, selected_fps)| CarWithSourceBudget {
            size: selected_size,
            fps: selected_fps,
            limited: selected_size != fit_video_canvas(size.0, size.1, 2560) || selected_fps < fps,
        });
        *last = Some(((size, fps), result));
        result
    }

    fn publish(&self, budget: Option<CarWithSourceBudget>) {
        self.selected.send_if_modified(|previous| {
            if *previous == budget { return false; }
            *previous = budget;
            true
        });
    }

    pub(crate) fn subscribe(&self) -> watch::Receiver<Option<CarWithSourceBudget>> { self.selected.subscribe() }
}

pub(crate) fn fit_video_canvas(width: u32, height: u32, max_edge: u32) -> (u32, u32) {
    let (width, height) = if width < 2 || height < 2 { (1280, 720) } else { (width, height) };
    let divisor = u64::from(width.max(height).max(max_edge));
    let even = |px: u32| ((u64::from(px) * u64::from(max_edge) / divisor) as u32 & !1).max(2);
    (even(width), even(height))
}

#[derive(Clone)]
pub(crate) struct SystemCanvasHint {
    pub size: (u32, u32),
    pub is_current: Arc<dyn Fn() -> bool + Send + Sync>,
}

/// Authenticated seven-channel CarWith gateway with video/audio events and touch input.
struct QueuedControl {
    dialer_guard: Option<(session::DialerTicket, jni::objects::GlobalRef)>,
    track_owner: Option<(std::sync::Weak<crate::shutdown::EngineShutdown>, Option<session::IdleCheck>)>,
    bytes: Vec<u8>,
    expires: Option<std::time::Instant>,
    touch: Option<QueuedTouch>,
}

enum QueuedTouch {
    Report(crate::airplay::TouchInput, (u32, u32)),
    Release,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct ReceiverDisplay {
    pub size: (u32, u32),
    pub max_fps: Option<u32>,
    // The connection's display selection is complete, including fallback when /info has no size.
    pub confirmed: bool,
    pub preserve_source_canvas: bool,
}
impl ReceiverDisplay {
    pub fn effective_fps(&self, requested: u32) -> u32 { self.max_fps.unwrap_or(requested).min(requested) }

    pub(crate) fn update_carwith(&mut self, reported_size: (u32, u32), reported_fps: Option<u32>,
        preserve_source_canvas: bool, confirmed: bool) {
        let valid_size = reported_size.0 >= 2 && reported_size.1 >= 2;
        if valid_size && !preserve_source_canvas { self.size = reported_size; }
        // Missing dimensions leave the accepted INIT hints in place. A separately
        // reported frame-rate ceiling can still take effect on that canvas.
        if valid_size || reported_fps.is_some() || preserve_source_canvas { self.max_fps = reported_fps; }
        self.preserve_source_canvas = preserve_source_canvas;
        self.confirmed = confirmed;
    }
}
pub type DisplayRequest = tokio::sync::watch::Sender<ReceiverDisplay>;

struct ReopenRequest {
    ticket: u64,
    reason: SourceReopen,
    submitted: bool,
}

#[derive(Default)]
struct SourceEntryReopen {
    honor_splash: Option<HonorSplash>,
    honor_retried: bool,
    sequence: u64,
    request: Option<ReopenRequest>,
    startup_submitted: bool,
    manager_submitted: bool,
    native_canvas_submitted: bool,
    video: Option<watch::Receiver<VideoSync>>,
}

struct HonorSplash {
    ticket: u64,
    revision: u64,
    retry: tokio::sync::oneshot::Sender<u64>,
}

/// Retirement persists across the gaps between the timer, the JNI callback and each dial.
#[derive(Default)]
pub(crate) struct DialStop {
    retired: Mutex<bool>,
    screen_revision: std::sync::atomic::AtomicU64,
    signal: Arc<Notify>,
    wait_for_display: bool,
    initial_launch: AtomicBool,
    reused_initial_entry: AtomicBool,
    android_reopen_ack: bool,
    system_first_frame_reset: bool,
    reopen: Mutex<SourceEntryReopen>,
    diagnostic_phase: Arc<DiagnosticPhase>,
    #[cfg(test)]
    retry_probe: Option<mpsc::UnboundedSender<Duration>>,
}
impl DialStop {
    pub(crate) fn after_receiver_display() -> Self {
        Self { wait_for_display: true, ..Self::default() }
    }

    pub(crate) fn with_android_reopen_ack(self) -> Self {
        Self { android_reopen_ack: true, ..self }
    }

    // Independent of HONOR entry hints, listener polling and protocol selection.
    pub(crate) fn with_first_frame_policy(self, system: bool, profile: &str) -> Self {
        Self { system_first_frame_reset: system && profile == "bmw_id9", ..self }
    }

    pub(crate) fn with_source_attempt(self, source_attempt: u64, samsung_media: bool) -> Self {
        Self { diagnostic_phase: Arc::new(DiagnosticPhase { source_attempt, samsung_media, ..DiagnosticPhase::default() }), ..self }
    }

    pub(crate) fn initial_launch_finished(&self) {
        self.initial_launch.store(true, Ordering::Release);
    }

    pub(crate) fn needs_initial_entry(&self) -> bool {
        if self.initial_launch.load(Ordering::Acquire) || self.is_retired() { return false; }
        let ready = Self::has_ready_video(self.reopen.lock().video.as_ref());
        // Record the latest entry admission. If fallback is subsequently admitted,
        // its launch owns startup recovery instead of the reused source round.
        self.reused_initial_entry.store(ready, Ordering::Release);
        !ready
    }

    fn has_ready_video(video: Option<&watch::Receiver<VideoSync>>) -> bool {
        video.is_some_and(|sync| *sync.borrow() == VideoSync::Ready)
    }

    fn can_reopen_source(&self) -> bool {
        !self.wait_for_display || self.initial_launch.load(Ordering::Acquire)
    }

    fn queue_reopen(&self, reason: SourceReopen) -> Option<u64> {
        let mut entry = self.reopen.lock();
        if self.is_retired() || entry.request.is_some() || entry.spent(reason) ||
            Self::has_ready_video(entry.video.as_ref()) { return None; }
        entry.sequence = entry.sequence.wrapping_add(1).max(1);
        let ticket = entry.sequence;
        entry.request = Some(ReopenRequest { ticket, reason, submitted: false });
        Some(ticket)
    }

    pub(crate) fn pending_reopen_ticket(&self, startup: bool) -> Option<u64> {
        self.reopen.lock().request.as_ref().filter(|request| request.reason.is_startup() == startup)
            .map(|request| request.ticket)
    }

    fn send_reopen(&self, reason: SourceReopen, deliver: &impl Fn(bool)) {
        let Some(ticket) = self.queue_reopen(reason) else { return; };
        let startup = reason.is_startup();
        if self.android_reopen_ack {
            deliver(startup);
        } else {
            if self.submit_reopen(ticket) { deliver(startup); }
            self.finish_reopen(ticket);
        }
    }

    pub(crate) fn submit_reopen(&self, ticket: u64) -> bool {
        let mut entry = self.reopen.lock();
        if self.is_retired() || Self::has_ready_video(entry.video.as_ref()) { return false; }
        let Some(request) = entry.request.as_mut().filter(|request| request.ticket == ticket && !request.submitted)
            else { return false; };
        request.submitted = true;
        let reason = request.reason;
        entry.startup_submitted |= reason.is_startup() && reason != SourceReopen::ListenerManager;
        entry.manager_submitted |= reason == SourceReopen::ListenerManager;
        entry.native_canvas_submitted |= reason == SourceReopen::NativeCanvas;
        true
    }

    pub(crate) fn finish_reopen(&self, ticket: u64) {
        let mut entry = self.reopen.lock();
        if entry.request.as_ref().is_some_and(|request| request.ticket == ticket) { entry.request = None; }
    }

    fn startup_reopen_spent(&self) -> bool { self.reopen.lock().startup_submitted }

    fn reopen_pending(&self) -> bool { self.reopen.lock().request.is_some() }

    pub(crate) fn system_listener_refused(&self, ticket: u64) -> bool {
        let entry = self.reopen.lock();
        entry.request.as_ref().is_some_and(|r| r.ticket == ticket && r.submitted &&
            r.reason == SourceReopen::ListenerManager) && !self.is_retired() &&
            !Self::has_ready_video(entry.video.as_ref())
    }

    // A manager launch is valid only between a confirmed refusal and the next real CMD dial.
    // Revoke before polling TCP, including when a slow Android resolver is still running.
    fn begin_system_dial(&self, since: Option<tokio::time::Instant>, now: tokio::time::Instant) -> bool {
        let mut entry = self.reopen.lock();
        if entry.request.as_ref().is_some_and(|r| r.reason == SourceReopen::ListenerManager) {
            entry.request = None;
        }
        // Protocol backoff may span both deadlines. The optional UI hint
        // must not gate a confirmed reconnect.
        !entry.manager_submitted &&
            since.is_some_and(|first| now.saturating_duration_since(first) >= Duration::from_secs(8))
    }

    fn end_listener_refusal(&self) {
        let mut entry = self.reopen.lock();
        if entry.request.as_ref().is_some_and(|r| matches!(r.reason, SourceReopen::ListenerManager | SourceReopen::ListenerHint)) {
            entry.request = None;
        }
    }

    pub(crate) fn reopen_ticket_is_current(&self, ticket: u64) -> bool {
        let entry = self.reopen.lock();
        entry.request.as_ref().is_some_and(|request| request.ticket == ticket) && !self.is_retired() &&
            !Self::has_ready_video(entry.video.as_ref())
    }

    fn track_reopen_video(&self, sync: Option<&watch::Sender<VideoSync>>) {
        if self.wait_for_display {
            self.reopen.lock().video = sync.map(watch::Sender::subscribe);
        }
    }

    // The socket round, not the lifetime of the Android connection, owns this sender.
    fn arm_honor_splash(&self, honor: bool) -> Option<tokio::sync::oneshot::Receiver<u64>> {
        static NEXT: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(1);
        if !honor || !self.system_first_frame_reset { return None; }
        let mut entry = self.reopen.lock();
        if entry.honor_retried || self.is_retired() { return None; }
        let (retry, receiver) = tokio::sync::oneshot::channel();
        entry.honor_splash = Some(HonorSplash {
            ticket: NEXT.fetch_add(1, Ordering::Relaxed),
            revision: self.screen_revision.load(Ordering::Acquire),
            retry,
        });
        Some(receiver)
    }

    // Zero reads a ticket, nonzero consumes that exact ticket after Android's last window check.
    pub(crate) fn honor_splash(&self, ticket: u64) -> u64 {
        let mut entry = self.reopen.lock();
        let Some(probe) = entry.honor_splash.as_ref() else { return 0; };
        if self.is_retired() || !Self::has_ready_video(entry.video.as_ref()) ||
            self.screen_revision.load(Ordering::Acquire) != probe.revision { return 0; }
        if ticket == 0 { return probe.ticket; }
        if ticket != probe.ticket { return 0; }
        let Some(probe) = entry.honor_splash.take() else { return 0; };
        if probe.retry.send(probe.revision).is_err() { return 0; }
        entry.honor_retried = true;
        ticket
    }

    fn retire_reopen_video(&self) {
        let mut entry = self.reopen.lock();
        entry.honor_splash = None;
        if Self::has_ready_video(entry.video.as_ref()) {
            entry.request = None;
            // A cold-start refusal may have been ineligible on Android. After
            // real video, let Android recheck a new outage on the same source.
            // Its attempt gate still permits just one actual manager launch.
            entry.manager_submitted = false;
        }
        entry.video = None;
    }

    pub(crate) fn cancel(&self) {
        *self.retired.lock() = true;
        self.signal.notify_waiters();
    }
    pub(crate) fn diagnostic_phase(&self) -> Arc<DiagnosticPhase> { self.diagnostic_phase.clone() }
    fn is_retired(&self) -> bool { *self.retired.lock() }
    async fn cancelled(&self) {
        let notified = self.signal.notified();
        if !self.is_retired() { notified.await; }
    }

    async fn dial(&self, host: &str, port: u16) -> Option<std::io::Result<TcpStream>> {
        let connect = dial(host, port);
        tokio::pin!(connect);
        tokio::select! {
            biased;
            _ = self.cancelled() => None,
            result = poll_fn(|cx| {
                // A tap between select's first branch and connect's first poll must also win.
                // Hold the lock for a nonblocking poll only, never while waiting for TCP.
                let retired = self.retired.lock();
                if *retired { Poll::Ready(None) } else { connect.as_mut().poll(cx).map(Some) }
            }) => result,
        }
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum SourceReopen {
    ListenerHint,
    ListenerManager,
    NativeCanvas,
    FirstFrame,
    Handshake,
    Display,
}

impl SourceReopen {
    fn is_startup(self) -> bool { self != Self::Display }
}

impl SourceEntryReopen {
    fn spent(&self, reason: SourceReopen) -> bool {
        match reason {
            SourceReopen::ListenerManager => self.manager_submitted,
            SourceReopen::NativeCanvas => self.native_canvas_submitted,
            SourceReopen::Display => false,
            _ => self.startup_submitted,
        }
    }
}

#[derive(Default)]
struct DeferredSourceReopen(Option<SourceReopen>);

impl DeferredSourceReopen {
    fn observe_round(&mut self, video_ready: bool, requested: Option<SourceReopen>) {
        if video_ready { self.0 = None; }
        if requested.is_some() { self.0 = requested; }
    }

    fn waiting(&self) -> bool { self.0.is_some() }

    fn waiting_for_native_fallback(&self) -> bool { self.0 == Some(SourceReopen::NativeCanvas) }

    fn take_ready(&mut self, stop: &DialStop, allow_native_restart: bool) -> Option<SourceReopen> {
        if !stop.can_reopen_source() || stop.is_retired() || stop.reopen_pending() { return None; }
        if self.waiting_for_native_fallback() && !allow_native_restart {
            return None;
        }
        self.0.take().filter(|&reason| !stop.reopen.lock().spent(reason))
    }
}

/// Diagnostic metadata only. The video pump opens the gate after writing a real frame.
#[derive(Default)]
pub(crate) struct DiagnosticPhase {
    streaming: AtomicBool,
    pub(crate) source_attempt: u64,
    samsung_media: bool,
    // A prepared source can outlive the engine that first attached to it.
    pub(crate) startup: Mutex<std::sync::Weak<crate::rtsp::CarWithStartup>>,
}
impl DiagnosticPhase {
    pub(crate) fn set_streaming(&self, active: bool) {
        self.streaming.store(active, Ordering::Relaxed);
    }
    pub(crate) fn streaming(&self) -> bool {
        self.streaming.load(Ordering::Relaxed)
    }
    fn inspect_video_unit(&self, units: u64) -> bool { units == 1 || self.streaming() }
}

#[cfg(test)]
#[test]
fn carwith_preflight_logs_only_first_access_unit_until_streaming() {
    let phase = DiagnosticPhase::default();
    assert!(phase.inspect_video_unit(1));
    assert!(!phase.inspect_video_unit(2));
    assert!(!phase.inspect_video_unit(1000));
    phase.set_streaming(true);
    assert!(phase.inspect_video_unit(1001));
    phase.set_streaming(false);
    assert!(!phase.inspect_video_unit(1002));
}

// All CarWith entries share the same local ports. Each task joins its predecessor, including
// a predecessor cancelled before it got a turn, so a third attempt cannot overtake the first.
#[cfg(not(test))]
static LAST_DIALER: Mutex<Option<tokio::task::JoinHandle<()>>> = Mutex::new(None);

// Parallel loopback fixtures have independent listeners. Still serialize successive
// owners of the same seven ports, just as the fixed production ports are serialized.
#[cfg(test)]
fn test_dialer(ports: [u16; 7]) -> parking_lot::MappedMutexGuard<'static, Option<tokio::task::JoinHandle<()>>> {
    use std::collections::BTreeMap;
    static DIALERS: Mutex<BTreeMap<[u16; 7], Option<tokio::task::JoinHandle<()>>>> = Mutex::new(BTreeMap::new());
    let mut dialers = DIALERS.lock();
    dialers.retain(|_, task| task.as_ref().is_some_and(|t| !t.is_finished()));
    parking_lot::MutexGuard::map(dialers, |map| map.entry(ports).or_default())
}

// A pending main-screen recovery can expire while the CMD writer is in
// cooldown. Independent startup/resize requests must survive that cancellation.
#[derive(Default)]
struct ResetRequests {
    wake: Notify,
    pending: Mutex<Option<ResetReason>>,
}

enum ResetReason {
    Source,
    MissingFirstFrame(watch::Receiver<VideoSync>),
    Screen(crate::screen::keyframe::ScreenReset),
}

impl ResetReason {
    fn try_prefix(&self, write: &mut dyn FnMut() -> std::io::Result<usize>) -> Option<std::io::Result<usize>> {
        match self {
            Self::Source => Some(write()),
            Self::MissingFirstFrame(sync) => {
                let state = sync.borrow();
                if *state != VideoSync::Waiting { return None; }
                Some(write())
            }
            Self::Screen(permit) => permit.try_prefix(write),
        }
    }

    fn try_session_prefix(&self, session: &session::Shared, write: &mut dyn FnMut() -> std::io::Result<usize>) -> Option<std::io::Result<usize>> {
        if !matches!(self, Self::MissingFirstFrame(_)) { return self.try_prefix(write); }
        // VIDEO publishes round sync and encoder sync under this lock. Never slip a
        // RESET between the two updates, including after a socket WouldBlock.
        let Some(state) = session.try_lock() else {
            return Some(Err(std::io::ErrorKind::ResourceBusy.into()));
        };
        if !state.started { return None; }
        self.try_prefix(write)
    }

    async fn send(self, wr: &mut tokio::net::tcp::OwnedWriteHalf, session: &session::Shared) -> std::io::Result<bool> {
        let frame = build_cmd_frame(0x1800b, &[]);
        let Some(sent) = crate::rtsp::checked_prefix(wr, &frame, &|write| self.try_session_prefix(session, write)).await? else {
            return Ok(false);
        };
        // Once the CMD record has started, finish it even if the grant changes.
        wr.write_all(&frame[sent..]).await?;
        Ok(true)
    }
}

impl ResetRequests {
    fn notify_one(&self) {
        *self.pending.lock() = Some(ResetReason::Source);
        self.wake.notify_one();
    }

    fn screen(&self, permit: crate::screen::keyframe::ScreenReset) {
        let mut pending = self.pending.lock();
        if !permit.valid() || matches!(*pending, Some(ResetReason::Source)) { return; }
        *pending = Some(ResetReason::Screen(permit));
        self.wake.notify_one();
    }

    fn retire_encoder(&self) {
        // A screen grant has its own lifetime across VIDEO reconfiguration.
        let mut pending = self.pending.lock();
        if matches!(*pending, Some(ResetReason::Source)) { *pending = None; }
    }

    fn retire_screen(&self) {
        let mut pending = self.pending.lock();
        if matches!(*pending, Some(ResetReason::Screen(_))) { *pending = None; }
    }

    async fn notified(&self) -> ResetReason {
        loop {
            self.wake.notified().await;
            match self.pending.lock().take() {
                Some(ResetReason::Source) => return ResetReason::Source,
                Some(ResetReason::Screen(permit)) if permit.valid() => return ResetReason::Screen(permit),
                _ => {}
            }
        }
    }
}

pub struct CarLifeHub {
    stop: Arc<DialStop>,
    input_queue: Arc<Mutex<Vec<QueuedControl>>>,
    key_target: Arc<session::HardKeyTarget>,
    system_source: bool,
    /// 当前编码分辨率共享单元（与 AirPlay 协商/触摸换算共用）。
    encoder_size: Arc<Mutex<(u32, u32)>>,
    keyframe_request: Arc<Mutex<std::sync::Weak<ResetRequests>>>,
}

impl CarLifeHub {
    // Advance before reopening the retained sender's gate. A partial media
    // packet or NAL may still be waiting for bytes on the original socket.
    pub(crate) fn mark_screen_returned(&self) {
        self.stop.screen_revision.fetch_add(1, Ordering::Release);
    }

    /// **主动连接模式**（盒子角色）：MD（手机上的 CarLife/CarWith）在标准端口上监听，
    /// 由 HU 侧逐个拨过去。
    ///
    /// 为什么需要它：小米 CarLife 走「车辆热点 → 开始连接」时，方向是反的——
    /// 现场 2026-10-23 22:56 实测，点「开始连接」后手机 `com.baidu.carlife.xiaomi`
    /// （uid 10345）开始 **LISTEN** `7240/8240/9240/9241/9242/9340`，等车机连入；
    /// 这与参考实现 `CarLifeWirelessBox` 的 `HuRole.connect(phoneIp, port)` 一致。
    /// Android CarWith uses this active seven-channel loopback connection.
    pub fn connect(
        cfg: CarLifeConfig, md_host: String, stop: Arc<DialStop>, requested: Option<DisplayRequest>,
        reopen_source: impl Fn(bool) + Send + 'static,
    ) -> Result<(Self, mpsc::UnboundedReceiver<CarLifeEvent>), String> {
        Self::connect_to_ports(cfg, md_host, [PORT_CMD,PORT_VIDEO,PORT_MEDIA,PORT_TTS,PORT_VR,PORT_CTRL,PORT_DATA],
            stop, requested, reopen_source)
    }

    fn connect_to_ports(
        cfg: CarLifeConfig, md_host: String, ports: [u16; 7], stop: Arc<DialStop>, requested: Option<DisplayRequest>,
        reopen_source: impl Fn(bool) + Send + 'static,
    ) -> Result<(Self, mpsc::UnboundedReceiver<CarLifeEvent>), String> {
        let system_source = cfg.dialect != CarLifeDialect::CarWithEncrypted41;
        let key_target = Arc::new(session::HardKeyTarget::default());
        let round_keys = key_target.clone();
        let keyframe_request = Arc::new(Mutex::new(std::sync::Weak::new()));
        let active_resets = keyframe_request.clone();
        let (events, event_rx) = mpsc::unbounded_channel();
        // The INIT hint does not define touch bounds. Wait for VIDEO_INIT_DONE.
        let encoder_size = Arc::new(Mutex::new((0, 0)));
        let requested = requested.unwrap_or_else(|| DisplayRequest::new(ReceiverDisplay::default()));
        let queue = Arc::new(Mutex::new(Vec::<QueuedControl>::new()));
        // One synchronous bounded queue: a round retirement clears every accepted
        // input under the same lock, with no unconsumed forwarding-channel backlog.
        let input_queue=queue.clone();
        let events_task=events.clone(); let size=encoder_size.clone(); let config=cfg.clone();
        let hub_stop = stop.clone();
        #[cfg(not(test))]
        let mut last_dialer = LAST_DIALER.lock();
        #[cfg(test)]
        let mut last_dialer = test_dialer(ports);
        let previous = last_dialer.take();
        *last_dialer = Some(tokio::spawn(async move {
            if let Some(previous) = previous { let _ = previous.await; }
            if stop.wait_for_display {
                let mut display = requested.subscribe();
                tokio::select! {
                    biased;
                    _ = stop.cancelled() => return,
                    _ = display.wait_for(|value| value.confirmed) => (),
                }
            }
            let automatic=config.dialect==CarLifeDialect::SystemAuto;
            let honor_recovery = automatic && config.recover_missing_first_frame;
            let mut honor_waiting = honor_recovery;
            let mut refused_since = None;
            let mut selection=protocol_selection::Selection::new(config.dialect);
            let configured_microphone=config.microphone.clone();
            let mut config=config;
            let mut throttle=DialLogThrottle::new();
            let cold_start = tokio::time::Instant::now();
            let carwith_start = !system_source && stop.wait_for_display;
            if carwith_start {
                emit_log(&format!("CARWITH-START: stage=cmd_dial attempt={} mono_ms={}",
                    stop.diagnostic_phase.source_attempt, crate::timing::elapsed_realtime_millis()));
            }
            let mut startup_refusals = ListenerWait::default();
            let mut fallback_refusals = 0u8;
            let mut startup_reopen_requested = false;
            let mut first_round_pending = true;
            let mut can_reopen_display = true;
            let encrypted_source = config.dialect == CarLifeDialect::CarWithEncrypted41;
            let defer_native_restart = encrypted_source && stop.wait_for_display;
            let recover_startup = config.recover_missing_first_frame && encrypted_source;
            let mut startup_recovery_pending = recover_startup;
            let mut native_canvas_fallback = false;
            let mut deferred_reopen = DeferredSourceReopen::default();
            let mut round_number = 0u64;
            let mut previous_media_dialect = None;
            let mut dial_cycles = 0u64;
            let mut dial_since = cold_start;
            loop {
                config.dialect=selection.current();
                config.microphone=round_microphone(config.dialect, configured_microphone.as_ref());
                // Own all seven sockets together. A failed/closed CMD invalidates the whole round.
                if dial_cycles == 0 {
                    dial_since = tokio::time::Instant::now();
                    if carwith_start {
                        if let Some(trace) = stop.diagnostic_phase.startup.lock().upgrade() {
                            trace.dial(round_number + 1, dial_since);
                        }
                    }
                }
                dial_cycles += 1;
                let mut sockets=Vec::new();
                let mut listener_refused = false;
                for (index, port) in ports.into_iter().enumerate() {
                    if (automatic || config.dialect.is_system_plain()) && index > 0 { break; }
                    // A refusal returned late from a dial started before the deadline is not proof.
                    let confirm_manager = automatic &&
                        stop.begin_system_dial(refused_since, tokio::time::Instant::now());
                    let Some(result) = stop.dial(&md_host, port).await else { return; };
                    match result {
                        Ok(socket) => {
                            if automatic { stop.end_listener_refusal(); }
                            sockets.push(socket);
                        }
                        Err(error) => {
                            listener_refused = error.kind() == std::io::ErrorKind::ConnectionRefused;
                            if automatic && !listener_refused {
                                stop.end_listener_refusal();
                                refused_since = None;
                            }
                            if sockets.is_empty() && listener_refused {
                                selection.command_listener_unavailable();
                                if confirm_manager && !stop.reopen_pending() && stop.can_reopen_source() {
                                    emit_log("CARLIFE-HS: system CMD refused again after 8s, check reconnect eligibility");
                                    stop.send_reopen(SourceReopen::ListenerManager, &reopen_source);
                                }
                            }
                            let may_recover = automatic || startup_reopen_requested || stop.reused_initial_entry.load(Ordering::Acquire) ||
                                if recover_startup { startup_recovery_pending } else { first_round_pending };
                            if !stop.startup_reopen_spent() && !stop.reopen_pending() && !deferred_reopen.waiting() &&
                                stop.can_reopen_source() && may_recover &&
                                listener_refused {
                                if startup_refusals.hint_due(port, tokio::time::Instant::now()) {
                                    if automatic {
                                        emit_log("CARLIFE-HS: system CMD refused for at least 7s; request connection hint, keep dialing the system listener");
                                    }
                                    // The Android attempt gate submits at most one startup retry.
                                    // Keep checking until the AirPlay listener is available.
                                    if !stop.is_retired() {
                                        startup_reopen_requested = true;
                                        startup_recovery_pending = false;
                                        stop.send_reopen(if automatic { SourceReopen::ListenerHint }
                                            else { SourceReopen::Handshake }, &reopen_source);
                                    }
                                }
                            } else {
                                startup_refusals = ListenerWait::default();
                            }
                            if throttle.ready() {
                                let stage = if index == 0 { "waiting_cmd" } else { "waiting_channels" };
                                emit_log(&format!("CARWITH-HS: waiting for all seven channels; port={port} error={error} stage={stage} attempt={} round={} connected={index} cycles={dial_cycles} elapsed_ms={}",
                                    stop.diagnostic_phase.source_attempt, round_number + 1, dial_since.elapsed().as_millis()));
                            }
                            break;
                        }
                    }
                }
                if sockets.len()!=if automatic || config.dialect.is_system_plain() { 1 } else { ports.len() } {
                    let fast_cmd = ListenerWait::fast_carwith_cmd(config.dialect, carwith_start,
                        round_number, cold_start.elapsed(), sockets.len(), listener_refused);
                    drop(sockets);
                    if listener_refused && deferred_reopen.waiting_for_native_fallback() {
                        fallback_refusals = fallback_refusals.saturating_add(1);
                    } else {
                        fallback_refusals = 0;
                    }
                    // A secondary listener can appear shortly after CMD starts accepting connections.
                    const FALLBACK_REFUSALS_BEFORE_REOPEN: u8 = 3;
                    if let Some(reason) = deferred_reopen.take_ready(&stop,
                        !defer_native_restart || fallback_refusals >= FALLBACK_REFUSALS_BEFORE_REOPEN) {
                        if !prepare_local_reopen(reason, &events_task, &stop).await { return; }
                        startup_reopen_requested |= reason.is_startup();
                        stop.send_reopen(reason, &reopen_source);
                        continue;
                    }
                    let delay = if automatic && listener_refused {
                        refused_since.get_or_insert_with(tokio::time::Instant::now);
                        // Poll the local listener more promptly during cold start only.
                        // Never shorten the protocol selector's explicit backoff.
                        selection.listener_retry_delay(ListenerWait::interval(round_number, cold_start.elapsed()))
                    } else if let Some(interval) = fast_cmd {
                        let retry = selection.listener_retry_delay(interval);
                        #[cfg(test)]
                        if let Some(probe) = &stop.retry_probe { let _ = probe.send(retry); }
                        if dial_cycles == 1 {
                            emit_log(&format!("CARWITH-START: stage=cmd_refused attempt={} retry_ms={} window_ms=2000",
                                stop.diagnostic_phase.source_attempt, retry.as_millis()));
                        }
                        retry
                    } else { selection.reconnect_delay() };
                    tokio::select! { biased; _=stop.cancelled()=>return, _=tokio::time::sleep(delay)=>{} }
                    continue;
                }
                if stop.is_retired() { return; }
                if carwith_start {
                    if let Some(trace) = stop.diagnostic_phase.startup.lock().upgrade() {
                        trace.channels_ready(round_number + 1, tokio::time::Instant::now());
                    }
                }
                if let Some(since) = refused_since.take() {
                    emit_log(&format!("CARLIFE-HS: system CMD connected after {}ms waiting for listener; waiting for START and configured video", since.elapsed().as_millis()));
                }
                startup_refusals = ListenerWait::default();
                fallback_refusals = 0;
                // A CarWith listener can accept every socket and close before the Android entry finishes launching.
                if !encrypted_source { first_round_pending = false; }
                if config.dialect.is_system_plain() {
                    emit_log(&format!("CARLIFE-HS: CMD connected; start {:?} handshake and owned channel supervisors", config.dialect));
                } else {
                    emit_log(if automatic { "CARLIFE-HS: CMD connected; probe 4.1 handshake with owned channel supervisors" } else { "CARWITH-HS: all seven channels connected; start fresh 4.1 handshake" });
                }
                emit_log(&format!("CARLIFE-PROTOCOL: mode={:?} automatic={automatic}; package version is not protocol version",config.dialect));
                queue.lock().clear();
                let _ = events_task.send(CarLifeEvent::SourceReset { cache_cleared: None });
                if let Some(policy) = &config.source_budget { policy.begin_session(); }
                let mut round = session::Session::new(config.dialect);
                // System CarLife+ can negotiate the same encrypted dialect. The
                // microphone prompt handshake belongs to the explicit CarWith source.
                if !system_source && config.microphone.is_some() {
                    round.enable_mic_prepare();
                }
                round_number += 1;
                if stop.diagnostic_phase.samsung_media {
                    crate::emit_hid_log(&format!("CARWITH-MEDIA: stage=cmd_connected attempt={} round={round_number} previous={previous_media_dialect:?} protocol={:?} bootMs={}",
                        stop.diagnostic_phase.source_attempt, config.dialect, crate::timing::elapsed_realtime_millis()));
                    previous_media_dialect = Some(config.dialect);
                }
                if encrypted_source && !automatic {
                    emit_log(&format!("CARWITH-START: stage=channels_ready attempt={} round={round_number} cycles={dial_cycles} elapsed_ms={}",
                        stop.diagnostic_phase.source_attempt, dial_since.elapsed().as_millis()));
                }
                dial_cycles = 0;
                round.diagnostic_round = round_number;
                round.diagnostic_attempt = stop.diagnostic_phase.source_attempt;
                round.carwith_native_recovery = recover_startup;
                round.sync_delay = if (automatic && (honor_recovery || stop.system_first_frame_reset)) ||
                    startup_recovery_pending {
                    Some(Duration::from_secs(2))
                } else if automatic || encrypted_source {
                    Some(Duration::from_secs(5))
                } else { None };
                if honor_recovery {
                    round.voice_trace = Some(Arc::new(channel_diagnostics::VoiceMark::new(stop.diagnostic_phase.source_attempt)));
                }
                let native_canvas = (!native_canvas_fallback && config.dialect.supports_native_canvas())
                    .then(|| watch::Sender::new(NativeCanvas::Idle));
                round.native_canvas = native_canvas.clone();
                let watch_handshake = automatic || stop.wait_for_display || deferred_reopen.waiting();
                let watch_startup = automatic || deferred_reopen.waiting() || startup_recovery_pending;
                let video_sync_received = if watch_startup || can_reopen_display || stop.wait_for_display {
                    let sync = watch::Sender::new(VideoSync::Waiting);
                    round.video_sync_received = Some(sync.clone());
                    Some(sync)
                } else { None };
                stop.track_reopen_video(video_sync_received.as_ref());
                let splash = stop.arm_honor_splash(honor_recovery);
                if stop.system_first_frame_reset {
                    source_trace(&stop, "source_channels_ready", &format!("round={round_number} mode={:?}", config.dialect));
                }
                let protocol_progress = round.protocol_progress.clone();
                let video_start_written = round.video_start_written.clone();
                let state = session::Shared::new(Mutex::new(round));
                round_keys.bind(&state);
                // Never carry a pending Notify (including a cooldown request) into another CMD.
                let reset_request = Arc::new(ResetRequests::default());
                *active_resets.lock() = Arc::downgrade(&reset_request);
                let mut sockets=sockets.into_iter();
                let cmd=sockets.next().unwrap();
                let mut channels = RoundChannels::default();
                channels.number = round_number;
                let mut children=tokio::task::JoinSet::new();
                if automatic || config.dialect.is_system_plain() {
                    // Attempt the secondary lanes without making their availability a
                    // precondition for CMD. Plaintext lanes also reconnect independently.
                    let initial_barrier=Arc::new(tokio::sync::Barrier::new(7));
                    for (index, lane) in [SystemLane::Video, SystemLane::Media, SystemLane::Tts,
                        SystemLane::Vr, SystemLane::Ctrl, SystemLane::Data].into_iter().enumerate() {
                        channels.spawn(&mut children, supervise_system_lane(md_host.clone(), ports[index+1], lane,
                            config.clone(), state.clone(), events_task.clone(), queue.clone(), stop.clone(),initial_barrier.clone(), channels.clone()));
                    }
                    tokio::select! {
                        biased;
                        _=stop.cancelled()=>{children.shutdown().await;return;},
                        _=initial_barrier.wait()=>{}
                    }
                } else {
                for (stream,kind,label) in [
                    (sockets.next().unwrap(),MediaKind::Video,"VIDEO"),
                    (sockets.next().unwrap(),MediaKind::Media,"MEDIA"),
                    (sockets.next().unwrap(),MediaKind::Tts,"TTS"),
                ] {
                    channels.spawn(&mut children, handle_media_client(stream,events_task.clone(),kind,label,Some(state.clone()),stop.clone(),None,config.microphone.clone()));
                }
                let vr = sockets.next().unwrap();
                if let Some(mic) = config.microphone.clone() {
                    mic.request(false);
                    channels.spawn(&mut children, microphone::run(vr, state.clone(), mic, stop.signal.clone(), events_task.clone(), stop.diagnostic_phase()));
                } else { channels.spawn(&mut children, drain_stream(vr, state.clone(), events_task.clone(), stop.diagnostic_phase())); }
                channels.spawn(&mut children, session::control(sockets.next().unwrap(),queue.clone(),state.clone(),stop.signal.clone()));
                channels.spawn(&mut children, session::data(sockets.next().unwrap(),state.clone(),events_task.clone()));
                }
                let mut handshake_expired = false;
                let (outcome, cause) = tokio::select! {
                    biased;
                    _=stop.cancelled()=>{children.shutdown().await; return;},
                    result=session::run(cmd,events_task.clone(),size.clone(),requested.clone(),config.clone(),state.clone(),reset_request.clone(),can_reopen_display && !automatic)=>(result, RoundEnd::Command),
                    _=children.join_next()=>(Err("secondary channel ended".into()), RoundEnd::Transport),
                    Some(()) = async {
                        let revision = splash?.await.ok()?;
                        (revision == stop.screen_revision.load(Ordering::Acquire)).then_some(())
                    } => {
                        source_trace(&stop, "source_splash_retry", &format!("round={round_number}"));
                        (Err("confirmed HONOR splash; retry local channels once".into()), RoundEnd::Transport)
                    },
                    _=native_canvas_deadline(native_canvas.as_ref()) =>
                        (Err("CarWith native canvas not confirmed".into()), RoundEnd::VideoStartup),
                    _=video_start_deadline(video_start_written, video_sync_received.clone(),
                        if automatic { Duration::from_secs(8) } else { Duration::from_secs(4) }),
                        if watch_startup =>
                        (Err("VIDEO missing a sync picture after START".into()), RoundEnd::VideoStartup),
                    _=session::handshake_deadline(&protocol_progress), if watch_handshake => {
                        handshake_expired = true;
                        (Err("CarLife handshake deadline; no complete source handshake".into()), RoundEnd::Command)
                    },
                };
                // Freeze the observation before aborting siblings. Their shutdown is not the trigger.
                let first_exit = channels.first(cause);
                let lane_detail = channels.first_lane_detail();
                *active_resets.lock() = std::sync::Weak::new();
                reset_request.retire_screen();
                *size.lock() = (0, 0);
                round_keys.clear();
                children.abort_all(); while children.join_next().await.is_some() {}
                stop.retire_reopen_video();
                queue.lock().clear();
                if let Some(mic) = configured_microphone.as_ref() { mic.request(false); }
                let _ = events_task.send(CarLifeEvent::NavigationReset);
                if stop.is_retired() {return;}
                if let Err(error) = &outcome {
                    emit_log(&format!("CARWITH-HS: round closed: attempt={} round={round_number} mode={:?} first {first_exit}{lane_detail} detail={error}",
                        stop.diagnostic_phase.source_attempt, config.dialect));
                }
                let mut evidence = protocol_progress.evidence();
                evidence.video_sync = video_sync_received.as_ref().is_some_and(|sync| *sync.borrow() == VideoSync::Ready);
                if automatic && (evidence.started || cause == RoundEnd::VideoStartup) {
                    source_trace(&stop, "source_round_end", &format!(
                        "round={round_number} mode={:?} started={} sync={} exit={first_exit}",
                        config.dialect, evidence.started, evidence.video_sync));
                }
                if evidence.video_sync {
                    startup_recovery_pending = false;
                    honor_waiting = false;
                } else if honor_waiting && cause == RoundEnd::VideoStartup && stop.can_reopen_source() && !stop.startup_reopen_spent() {
                    // System CarLife owns its entry. Only tell Android to show the
                    // existing attempt-bound hint; do not restart the system app.
                    emit_log("CARLIFE-HS: HONOR no configured picture after START; retry local channels and request connection hint");
                    stop.send_reopen(SourceReopen::FirstFrame, &reopen_source);
                }
                if evidence.started {
                    first_round_pending = false;
                    emit_log(&format!("CARLIFE-PROTOCOL: START sent mode={:?} authentication={} video_sync={}",config.dialect,evidence.authentication,evidence.video_sync));
                }
                if automatic {
                    // Every owned lane has stopped. Invalidate formats and replay
                    // state before waiting for a new CMD, even in the same mode.
                    let _=events_task.send(CarLifeEvent::SourceReset {cache_cleared:None});
                } else {
                    if !config.dialect.is_system_plain() {
                        let _ = events_task.send(CarLifeEvent::VideoTransportRetired);
                    }
                    if outcome.is_err() {
                        // An encrypted round can lose its sockets without sending TTS_STOP.
                        let _ = events_task.send(CarLifeEvent::NavigationAudioReset);
                    }
                }
                let native_canvas_failed = outcome.is_err() && native_canvas.as_ref().is_some_and(|trial| {
                    let state = *trial.borrow();
                    state == NativeCanvas::Rejected || state.awaiting_video() && cause == RoundEnd::VideoStartup
                });
                // Reopening the entry or recovering its handshake says nothing about the encoder.
                // Only an attempted native canvas can consume this session's native trial.
                if native_canvas_failed {
                    native_canvas_fallback = true;
                    emit_log("CARWITH-SIZE: attempted native canvas not confirmed; use the existing size policy on the next round");
                }
                if !native_canvas_failed && selection.round_ended(evidence, cause) {
                    emit_log(&format!("CARLIFE-PROTOCOL: previous mode={:?}; next fresh round={:?}; old children and queued input retired",config.dialect,selection.current()));
                }
                let requested = if native_canvas_failed && (defer_native_restart || !stop.startup_reopen_spent()) {
                        Some(SourceReopen::NativeCanvas)
                    }
                    else if handshake_expired && stop.wait_for_display && !automatic && !deferred_reopen.waiting() &&
                        !stop.startup_reopen_spent() { Some(SourceReopen::Handshake) }
                    else if startup_recovery_pending && cause == RoundEnd::VideoStartup { Some(SourceReopen::FirstFrame) }
                    else if outcome.is_ok() { Some(SourceReopen::Display) } else { None };
                if let Some(reason) = requested {
                    startup_recovery_pending = false;
                    if reason == SourceReopen::Display { can_reopen_display = false; }
                }
                let fallback_startup_expired = deferred_reopen.waiting_for_native_fallback() &&
                    !evidence.video_sync && (handshake_expired || cause == RoundEnd::VideoStartup);
                // A replacement round can recover on its own while Android is still launching.
                // Keep the reopen request only until that round delivers usable video.
                deferred_reopen.observe_round(evidence.video_sync, requested);
                // Try the existing listener first. A stalled fallback round can spend its one entry retry.
                if let Some(reason) = deferred_reopen.take_ready(&stop, !defer_native_restart || fallback_startup_expired) {
                    if !prepare_local_reopen(reason, &events_task, &stop).await { return; }
                    startup_reopen_requested |= reason.is_startup();
                    stop.send_reopen(reason, &reopen_source);
                    continue;
                }
                if !automatic && requested.is_some() {
                    let _ = events_task.send(CarLifeEvent::SourceReset { cache_cleared: None });
                }
                tokio::select! { biased; _=stop.cancelled()=>return, _=tokio::time::sleep(selection.reconnect_delay())=>{} }
            }
        }));
        Ok((Self {stop:hub_stop,input_queue,key_target,system_source,encoder_size,keyframe_request},event_rx))
    }

    pub fn request_keyframe(&self) {
        if let Some(request) = self.keyframe_request.lock().upgrade() { request.notify_one(); }
    }

    pub(crate) fn request_screen_keyframe(&self, permit: crate::screen::keyframe::ScreenReset) {
        if let Some(request) = self.keyframe_request.lock().upgrade() { request.screen(permit); }
    }

    /// Single-point input used by the source transport probes.
    #[cfg(test)]
    pub fn inject_touch(&self, action: u32, x: u32, y: u32) {
        self.inject_touch_report(&crate::airplay::TouchInput { action, x, y, pointers: Vec::new(), mapped_size: None, grant: None });
    }

    pub(crate) fn inject_touch_report(&self, report: &crate::airplay::TouchInput) {
        let size = *self.encoder_size.lock();
        if report.action & 0xff != session::TOUCH_CANCEL && report.mapped_size.is_some_and(|mapped| mapped != size) {
            return;
        }
        let _ = self.enqueue_control(QueuedControl {
            dialer_guard: None, track_owner: None,
            bytes: Vec::new(), expires: None, touch: Some(QueuedTouch::Report(report.clone(), size)),
        });
    }

    /// A media subscriber can disappear while a finger is down; the source survives it.
    pub fn release_touch(&self) {
        let expires = Some(std::time::Instant::now() + Duration::from_secs(1));
        let _ = self.enqueue_control(QueuedControl { dialer_guard: None, track_owner: None, bytes: Vec::new(), expires, touch: Some(QueuedTouch::Release) });
    }

    fn queue_hard_key(&self, code: u64, lifetime: Duration) -> bool {
        let mut body = Vec::new();
        proto::varint(&mut body, 1, code);
        self.enqueue_control(QueuedControl {
            dialer_guard: None, track_owner: None,
            bytes: build_cmd_frame(CTRL_CAR_HARD_KEY_CODE, &body),
            expires: Some(std::time::Instant::now() + lifetime),
            touch: None,
        })
    }
    fn enqueue_control(&self, value:QueuedControl) -> bool {
        let mut queue=self.input_queue.lock();
        if self.stop.is_retired() {return false;}
        if queue.len()>=256 {queue.remove(0);}
        queue.push(value);
        true
    }

    pub(crate) fn track_key(&self, engine: &Arc<crate::shutdown::EngineShutdown>, code: u64,
        at: std::time::Instant, source: crate::media_key::skip::Source, ticket: Option<u64>,
        check: Option<session::IdleCheck>) -> &'static str {
        if self.stop.is_retired() { return "retired"; }
        self.key_target.guarded_track_key(engine, code, at, source, ticket.filter(|_| self.system_source), check,
            |expires, current| self.enqueue_track(engine, code, expires, current))
    }

    pub(crate) fn finish_samsung_track(&self, id: u64, native: Option<session::IdleCheck>) -> bool {
        self.system_source && !self.stop.is_retired() && self.key_target.finish_track(id, native.clone(),
            |engine, code, expires| self.enqueue_track(engine, code, expires, native))
    }

    fn enqueue_track(&self, engine: &Arc<crate::shutdown::EngineShutdown>, code: u64, expires: std::time::Instant, check: Option<session::IdleCheck>) -> bool {
        self.enqueue_control(QueuedControl {
            dialer_guard: None, track_owner: Some((Arc::downgrade(engine), check)),
            bytes: build_cmd_frame(CTRL_CAR_HARD_KEY_CODE, &[8, code as u8]),
            expires: Some(expires),
            touch: None,
        })
    }

    fn system_voice(&self) -> Option<&session::HardKeyTarget> {
        self.system_source.then_some(&self.key_target)
    }

    pub(crate) fn system_voice_route(&self) -> Option<VoiceRoute> {
        if self.stop.is_retired() { return None; }
        self.system_voice()?.route()
    }

    pub(crate) fn system_voice_route_at(&self, received_at: std::time::Instant) -> Option<VoiceRoute> {
        if self.stop.is_retired() { return None; }
        self.system_voice()?.route_at(received_at)
    }

    pub(crate) fn encrypted_voice_start(&self, epoch: u64) -> bool {
        let queued = self.system_voice().is_some_and(|target|
            target.encrypted_start(epoch, || self.queue_hard_key(0x21, Duration::from_secs(2))));
        crate::emit_hid_log(&format!("VOICE-KEY: System encrypted CTRL epoch={epoch} key=0x21 queued={queued}"));
        queued
    }

    pub fn system_voice_epoch(&self) -> Option<u64> {
        if self.stop.is_retired() { return None; }
        self.system_voice().and_then(|target| target.epoch())
    }

    pub fn system_voice_key_for_epoch(&self, epoch:u64, key:u64) -> bool {
        let queued = matches!(key, 0x21 | 0x22) && !self.stop.is_retired() &&
            self.system_voice().is_some_and(|target| target.queue_for_epoch(epoch,key));
        crate::emit_hid_log(&format!("VOICE-KEY: System CMD 0x68008 epoch={epoch} key=0x{key:x} queued={queued} (recognition unconfirmed)"));
        queued
    }

    /// System's current CMD connection owns these short-lived VR_START/VR_STOP requests.
    pub fn system_voice_key(&self, key: u64) -> bool {
        let queued = matches!(key, 0x21 | 0x22) && !self.stop.is_retired() &&
            self.system_voice().is_some_and(|target| target.queue(key));
        crate::emit_hid_log(&format!("VOICE-KEY: System CMD 0x68008 key=0x{key:x} queued={queued} (recognition unconfirmed)"));
        queued
    }

    pub fn voice_start(&self) {
        if self.system_voice_epoch().is_some() { let _ = self.system_voice_key(0x21); return; }
        let queued = self.queue_hard_key(0x21, Duration::from_secs(2));
        crate::emit_hid_log(&format!("VOICE-KEY: CarWith key=0x21 queued={queued} (not recognition confirmation)"));
    }

    pub(crate) fn open_idle_dialer(&self, engine: &Arc<crate::shutdown::EngineShutdown>,
        guard: jni::objects::GlobalRef, received: std::time::Instant) {
        if self.system_source || self.stop.is_retired() { return; }
        let Some(ticket) = self.key_target.dialer_ticket(engine, received) else { return; };
        let expires = ticket.expires();
        self.key_target.encrypted_start(ticket.epoch, || self.enqueue_control(QueuedControl {
            dialer_guard: Some((ticket, guard)), track_owner: None,
            bytes: build_cmd_frame(CTRL_CAR_HARD_KEY_CODE, &[8, 2]),
            expires: Some(expires), touch: None,
        }));
    }

    pub fn handle_phone_key(&self, key: u32) {
        let code = match key {
            crate::consumer_hid::PHONE_HOOK => 2,
            crate::consumer_hid::PHONE_DROP => 3,
            _ => return,
        };
        // Only the explicitly selected CarWith 4.1 source has no system voice target.
        // SystemAuto can probe that dialect too; it still must not gain phone control.
        if self.system_source {
            crate::emit_hid_log(&format!("PHONE-KEY: usage=0x{key:x} dropped source=system-carlife"));
            return;
        }
        let queued = self.queue_hard_key(code, Duration::from_secs(1));
        crate::emit_hid_log(&format!("PHONE-KEY: usage=0x{key:x} CarWith key={code} queued={queued} (execution unconfirmed)"));
    }

    pub(crate) fn is_system_source(&self) -> bool { self.system_source }

    pub fn handle_console_key(&self, key: u32) -> bool {
        use crate::consumer_hid::*;
        // CarLife CommonParams.KEYCODE_* on the phone's CTRL channel.
        let code = match key {
            CONSOLE_BACK => 14,
            CONSOLE_SELECT => 20,
            CONSOLE_LEFT => 21,
            CONSOLE_RIGHT => 22,
            CONSOLE_UP => 23,
            CONSOLE_DOWN => 24,
            CONSOLE_PREV => SELECTOR_PREVIOUS,
            CONSOLE_NEXT => SELECTOR_NEXT,
            _ => return false,
        };
        if !self.queue_hard_key(code, Duration::from_secs(1)) {
            crate::emit_hid_log("CARWITH-KEY: CTRL queue closed");
        }
        // The input belongs to this source even when its CTRL writer has closed.
        true
    }
}

impl Drop for CarLifeHub {
    fn drop(&mut self) {
        self.stop.cancel();
    }
}

#[derive(Clone, Copy)]
enum SystemLane { Video, Media, Tts, Vr, Ctrl, Data }

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum VideoSync { Waiting, Ready, Expired }

impl VideoSync {
    fn finish(&mut self, result: Self) -> bool {
        if *self != Self::Waiting { return false; }
        *self = result;
        true
    }
}

async fn video_start_deadline(start_written: Arc<Notify>, sync: Option<watch::Sender<VideoSync>>, budget: Duration) {
    let Some(sync) = sync else { return std::future::pending().await; };
    start_written.notified().await;
    let mut observed = sync.subscribe();
    let waiting = observed.wait_for(|state| *state != VideoSync::Waiting);
    // Recheck under the watch write lock even if its timeout has already fired.
    if tokio::time::timeout(budget, waiting).await.is_err() &&
        sync.send_if_modified(|state| state.finish(VideoSync::Expired)) { return; }
    std::future::pending::<()>().await;
}

async fn native_canvas_deadline(trial: Option<&watch::Sender<NativeCanvas>>) {
    let Some(trial) = trial else { return std::future::pending().await; };
    let mut observed = trial.subscribe();
    loop {
        let current = *observed.wait_for(|state| state.awaiting_video() || *state == NativeCanvas::Rejected)
            .await.expect("the trial sender is held by this task");
        let NativeCanvas::AwaitingVideo { deadline, .. } = current else { return; };
        if tokio::time::timeout_at(deadline, observed.wait_for(|state| *state != current)).await.is_err() {
            trial.send_if_modified(|state| {
                if *state != current { return false; }
                *state = NativeCanvas::Rejected;
                true
            });
        }
    }
}

async fn supervise_system_lane(host:String, port:u16, lane:SystemLane, cfg:CarLifeConfig,
    state:session::Shared, events:mpsc::UnboundedSender<CarLifeEvent>,
    queue:Arc<Mutex<Vec<QueuedControl>>>, stop:Arc<DialStop>, initial_barrier:Arc<tokio::sync::Barrier>,
    channels: RoundChannels) -> ChannelEnd {
    let progress = state.lock().protocol_progress.clone();
    let stopped = ChannelEnd::new("supervisor", "stopped");
    let mut throttle = DialLogThrottle::new();
    let mut first_attempt=true;
    loop {
        if stop.is_retired() { return stopped; }
        // Attempt the actual owned connection, never a disposable readiness probe.
        let socket = match tokio::time::timeout(Duration::from_millis(250), stop.dial(&host, port)).await {
            Ok(Some(Ok(socket))) => Some(socket),
            Ok(None) => return stopped,
            _ => None,
        };
        if first_attempt {
            first_attempt=false;
            tokio::select! { biased; _=stop.cancelled()=>return stopped, _=initial_barrier.wait()=>{} }
        }
        if let Some(socket) = socket {
            let retired_encoder = if matches!(lane, SystemLane::Video) {
                state.lock().request_reconfigure()
            } else { None };
            let exit = tokio::select! {
                biased;
                _ = stop.cancelled() => return stopped,
                end = async {
                    match lane {
                        SystemLane::Video => handle_media_client(socket,events.clone(),MediaKind::Video,"VIDEO",Some(state.clone()),stop.clone(),retired_encoder,None).await,
                        SystemLane::Media => handle_media_client(socket,events.clone(),MediaKind::Media,"MEDIA",Some(state.clone()),stop.clone(),None,cfg.microphone.clone()).await,
                        SystemLane::Tts => handle_media_client(socket,events.clone(),MediaKind::Tts,"TTS",Some(state.clone()),stop.clone(),None,None).await,
                        SystemLane::Vr => if let Some(mic)=cfg.microphone.clone() {
                            microphone::run(socket,state.clone(),mic,stop.signal.clone(),events.clone(),stop.diagnostic_phase()).await
                        } else { drain_stream(socket,state.clone(),events.clone(),stop.diagnostic_phase()).await },
                        SystemLane::Ctrl => session::control(socket,queue.clone(),state.clone(),stop.signal.clone()).await,
                        SystemLane::Data => session::data(socket,state.clone(),events.clone()).await,
                    }
                } => end
            };
            channels.lane_ended(exit);
            match lane {
                SystemLane::Video if cfg.dialect.is_system_plain() => {
                    let _ = events.send(CarLifeEvent::VideoTransportRetired);
                }
                SystemLane::Vr => {
                    if let Some(mic)=cfg.microphone.as_ref() { mic.request(false); }
                    let _=events.send(CarLifeEvent::VoiceAudioStop);
                }
                SystemLane::Media | SystemLane::Tts => { let _=events.send(CarLifeEvent::AudioStop{tts:matches!(lane,SystemLane::Tts), lane: None}); }
                _=>{}
            }
            // Before authentication, a secondary socket can be reopened without
            // losing the CMD probe. After authentication, retire the whole round.
            if cfg.dialect == CarLifeDialect::CarWithEncrypted41 &&
                progress.evidence().authentication {
                return exit;
            }
            if !stop.is_retired() && throttle.ready() {
                emit_log(&format!("CARLIFE-HS: lane closed: attempt={} round={} mode={:?} {exit} retry=lane",
                    stop.diagnostic_phase.source_attempt, channels.number, cfg.dialect));
            }
        }
        tokio::select! { biased; _=stop.cancelled()=>return stopped, _=tokio::time::sleep(Duration::from_millis(250))=>{} }
    }
}

pub(crate) async fn wait_for_canvas_reopen(events: &mpsc::UnboundedSender<CarLifeEvent>, stop: &DialStop) -> bool {
    clear_source_for_reopen(events, stop, Duration::from_secs(4)).await
}

async fn prepare_local_reopen(reason: SourceReopen, events: &mpsc::UnboundedSender<CarLifeEvent>, stop: &DialStop) -> bool {
    let ready = if reason == SourceReopen::Display { wait_for_canvas_reopen(events, stop).await }
        else { clear_source_for_reopen(events, stop, Duration::ZERO).await };
    if !ready || stop.is_retired() { return false; }
    match reason {
        SourceReopen::NativeCanvas => emit_log("CARWITH-SIZE: native canvas unconfirmed; retrying local source with the existing size policy"),
        SourceReopen::FirstFrame => emit_log("CARWITH-START: VIDEO START timed out without a configured sync picture; reopening local source once"),
        SourceReopen::Handshake => emit_log("CARWITH-START: source handshake timed out before VIDEO START; reopening local source once"),
        SourceReopen::Display | SourceReopen::ListenerHint | SourceReopen::ListenerManager => (),
    }
    true
}

async fn clear_source_for_reopen(events: &mpsc::UnboundedSender<CarLifeEvent>, stop: &DialStop, cooldown: Duration) -> bool {
    let cleared = Arc::new(Notify::new());
    if events.send(CarLifeEvent::SourceReset { cache_cleared: Some(cleared.clone()) }).is_err() { return false; }
    tokio::select! {
        biased;
        _ = stop.cancelled() => false,
        _ = async {
            cleared.notified().await;
            tokio::time::sleep(cooldown).await;
        } => true,
    }
}

fn round_microphone(
    dialect: CarLifeDialect,
    configured: Option<&Arc<crate::mic_probe::ProbeControl>>,
) -> Option<Arc<crate::mic_probe::ProbeControl>> {
    // Plaintext System CarLife (3.0/3.2) always keeps the phone microphone;
    // only encrypted 4.1 sessions may arm the car microphone and VR lane.
    (dialect == CarLifeDialect::CarWithEncrypted41).then(|| configured.cloned()).flatten()
}

/// 单调毫秒时间戳（媒体帧头用；只需相对值）。
fn now_ms() -> u32 {
    use std::time::{SystemTime, UNIX_EPOCH};
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u32)
        .unwrap_or(0)
}

/// 媒体帧（12 字节头）：`[u32 BE len][u32 BE timestamp][u32 BE type][payload]`。CarWith VIDEO 时间为 Unix 秒。
fn build_media_frame(service_type: u32, timestamp_ms: u32, payload: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(12 + payload.len());
    out.extend_from_slice(&(payload.len() as u32).to_be_bytes());
    out.extend_from_slice(&timestamp_ms.to_be_bytes());
    out.extend_from_slice(&service_type.to_be_bytes());
    out.extend_from_slice(payload);
    out
}

/// CMD/CTRL 帧（8 字节头）：`[u16 BE len][u16 reserved][u32 BE type][payload]`。
fn build_cmd_frame(service_type: u32, payload: &[u8]) -> Vec<u8> {
    let len = payload.len().min(u16::MAX as usize);
    let mut out = Vec::with_capacity(8 + len);
    out.extend_from_slice(&(len as u16).to_be_bytes());
    out.extend_from_slice(&[0u8, 0u8]);
    out.extend_from_slice(&service_type.to_be_bytes());
    out.extend_from_slice(&payload[..len]);
    out
}

/// 从缓冲切一条 CMD/CTRL 帧：返回 (service_type, payload, 消费字节数)。
fn read_cmd_frame(buf: &[u8]) -> Option<(u32, Vec<u8>, usize)> {
    let (kind, payload, consumed) = cmd_frame_parts(buf)?;
    Some((kind, payload.to_vec(), consumed))
}

fn cmd_frame_parts(buf: &[u8]) -> Option<(u32, &[u8], usize)> {
    if buf.len() < 8 {
        return None;
    }
    let len = u16::from_be_bytes([buf[0], buf[1]]) as usize;
    let service_type = u32::from_be_bytes([buf[4], buf[5], buf[6], buf[7]]);
    let total = 8 + len;
    if buf.len() < total {
        return None;
    }
    Some((service_type, &buf[8..total], total))
}

/// 媒体帧（12 字节头）：`[u32 BE len][u32 BE timestamp][u32 BE type][payload]`。CarWith VIDEO 时间为 Unix 秒。
fn read_media_frame(buf: &[u8]) -> Option<(u32, u32, Vec<u8>, usize)> {
    if buf.len() < 12 {
        return None;
    }
    let len = u32::from_be_bytes([buf[0], buf[1], buf[2], buf[3]]) as usize;
    if len > 32 * 1024 * 1024 {
        // 非法长度：无法安全重同步，整块丢弃由调用方处理
        return Some((0, 0, Vec::new(), buf.len()));
    }
    let total = 12 + len;
    if buf.len() < total {
        return None;
    }
    let ts = u32::from_be_bytes([buf[4], buf[5], buf[6], buf[7]]);
    let service_type = u32::from_be_bytes([buf[8], buf[9], buf[10], buf[11]]);
    Some((service_type, ts, buf[12..total].to_vec(), total))
}

// ---------------------------------------------------------------- protobuf 最小写入器

mod proto {
    fn put_varint(out: &mut Vec<u8>, mut value: u64) {
        loop {
            let mut b = (value & 0x7F) as u8;
            value >>= 7;
            if value != 0 {
                b |= 0x80;
            }
            out.push(b);
            if value == 0 {
                break;
            }
        }
    }

    pub fn varint(out: &mut Vec<u8>, field: u32, value: u64) {
        put_varint(out, ((field as u64) << 3) | 0);
        put_varint(out, value);
    }

    pub fn string(out: &mut Vec<u8>, field: u32, s: &str) {
        put_varint(out, ((field as u64) << 3) | 2);
        put_varint(out, s.len() as u64);
        out.extend_from_slice(s.as_bytes());
    }

    pub fn bytes(out: &mut Vec<u8>, field: u32, b: &[u8]) {
        put_varint(out, ((field as u64) << 3) | 2);
        put_varint(out, b.len() as u64);
        out.extend_from_slice(b);
    }

    pub fn boolean(out: &mut Vec<u8>, field: u32, v: bool) {
        varint(out, field, if v { 1 } else { 0 });
    }
}

async fn send_cmd(wr: &mut tokio::net::tcp::OwnedWriteHalf, ty: u32, payload: &[u8]) -> bool {
    let frame = build_cmd_frame(ty, payload);
    match wr.write_all(&frame).await {
        Ok(()) => {
            let _ = wr.flush().await;
            true
        }
        Err(e) => {
            emit_log(&format!("CARLIFE: CMD 写失败（0x{ty:08x}）: {e}"));
            false
        }
    }
}

fn proto_version_payload() -> Vec<u8> {
    let mut out = Vec::with_capacity(8);
    proto::varint(&mut out, 1, PROTOCOL_MAJOR as u64);
    proto::varint(&mut out, 2, PROTOCOL_MINOR as u64);
    out
}

fn proto_statistic_payload() -> Vec<u8> {
    // CarlifeStatisticsInfo: 1=cuid, 2=version_name, 3=version_code, 4=channel,
    // 5=connect_count, 6=connect_success_count, 7=connect_time
    let mut out = Vec::with_capacity(64);
    proto::string(&mut out, 1, "hypercar");
    proto::string(&mut out, 2, "4.0.0");
    proto::varint(&mut out, 3, 16);
    proto::string(&mut out, 4, "20352101");
    proto::varint(&mut out, 5, 0);
    proto::varint(&mut out, 6, 0);
    proto::varint(&mut out, 7, 0);
    out
}

/// `CarlifeDeviceInfo`（HU 的设备信息）——**字段必须与官方 proto 一致**。
///
/// 以前这里错得离谱：按"1=device_type(int) 2=os_type(int) 9=screen_width…"自己编了一套，
/// 而官方 proto（`apollo-DuerOS/CarLife-Vehicle-Lib/LibSource/protobuf/proto/
/// CarlifeDeviceInfoProto.proto`）是：
/// `1=os(string) 2=board 3=bootloader 4=brand 5=cpu_abi 6=cpu_abi2 7=device 8=display
///  9=fingerprint 10=hardware 11=host 12=cid 13=manufacturer 14=model 15=product
///  16=serial 17=codename 18=incremental 19=release 20=sdk 21=sdk_int(int32) 24=carlifeversion`。
/// 字段 1/2 我们发了 varint，而 proto 声明是 string——手机端按 protobuf 解析这条消息会失败。
/// `MSG_CMD_HU_INFO`(0x18003) 的 PB：`CarlifeDeviceInfo`（HU 方向只允许这几个字段）
///
/// 依据《百度 CarLife 车机手机互联方案接入详细指南 V2.1.1》10.2.2 表：
/// ```text
/// message CarlifeDeviceInfo {
///     optional string os           = 1;   // Android / QNX / Linux / Wince
///     optional string manufacturer = 13;
///     optional string model        = 14;
///     optional string release      = 19;
///     required string btaddress    = 23;  // 车机蓝牙 MAC
///     required string btname       = 24;  // 车机蓝牙名
/// }
/// ```
/// 之前这里塞的是**手机侧**的全套字段（还把 24 号当成 carlifeversion 放 "7.0.0"，
/// 那是 MD_INFO 的语义），并且缺了 required 的 btaddress —— MD 解析必然异常。
fn proto_hu_info_payload(cfg: &CarLifeConfig) -> Vec<u8> {
    let mut out = Vec::with_capacity(96);
    proto::string(&mut out, 1, "Android"); // os
    if cfg.dialect.is_system_plain() {
        // Legacy OEM parsers also inspect the Android device identity fields.
        // Do not claim an unrelated reference handset board or receiver identity.
        proto::string(&mut out,2,"unknown");
        proto::string(&mut out,3,"unknown");
        proto::string(&mut out,4,if cfg.manufacturer.is_empty(){"HyperCar"}else{&cfg.manufacturer});
        proto::string(&mut out,5,"arm64-v8a");
        proto::string(&mut out,6,"arm64-v8a");
        proto::string(&mut out,7,if cfg.model.is_empty(){"HyperCar HU"}else{&cfg.model});
        proto::string(&mut out,8,&format!("{}x{}",cfg.width,cfg.height));
    }
    proto::string(&mut out, 13, if cfg.manufacturer.is_empty() { "HyperCar" } else { &cfg.manufacturer }); // manufacturer
    proto::string(&mut out, 14, if cfg.model.is_empty() { "HyperCar HU" } else { &cfg.model }); // model
    proto::string(&mut out, 19, "14"); // release
    proto::string(&mut out, 23, &cfg.bt_address); // btaddress（required）
    proto::string(&mut out, 24, &cfg.bt_name); // btname（required）
    out
}

fn proto_authen_result_payload(ok: bool) -> Vec<u8> {
    // CarlifeAuthenResult: 1=authen_result(bool)
    let mut out = Vec::with_capacity(4);
    proto::boolean(&mut out, 1, ok);
    out
}

fn proto_encoder_info_payload(width: u32, height: u32, fps: u32) -> Vec<u8> {
    // CarlifeVideoEncoderInfo: 1=width, 2=height, 3=frameRate（均 int32）
    let mut out = Vec::with_capacity(16);
    proto::varint(&mut out, 1, width as u64);
    proto::varint(&mut out, 2, height as u64);
    proto::varint(&mut out, 3, fps as u64);
    out
}

/// `CarlifeModuleStatusList`：`1=cnt, 2=repeated{1=moduleID, 2=statusID}`。
///
/// 官方文档 §10.2.2 `MSG_CMD_MODULE_CONTROL(0x18028)`：HU 用它启/停某个模块
/// （`ModuleId{CARLIFE_PHONE=1, NAVI=2, MUSIC=3, VR=4, CONNECT=5, MIC=6, MEDIAPCM=7, EDOG=8, CRUISE=9}`），
/// status=1 表示 enable。CarLife 若把"投屏模块"当成未启用，就不会建渲染源（Qin:0 的一种可能）。
#[derive(Clone, Copy)]
enum MediaKind {
    Video,
    Media,
    Tts,
}

fn source_trace(stop: &DialStop, kind: &str, detail: &str) {
    let attempt = stop.diagnostic_phase.source_attempt;
    if attempt != 0 && !stop.is_retired() {
        crate::emit_media_trace(crate::timing::monotonic_nanos() / 1_000_000, kind,
            &format!("source_attempt={attempt} {detail}"));
    }
}

/// VIDEO/MEDIA/TTS 通道：12 字节头 + 裸数据（视频 H.264 AnnexB / 音频 PCM）。
async fn handle_media_client(
    stream: TcpStream,
    events: mpsc::UnboundedSender<CarLifeEvent>,
    kind: MediaKind,
    label: &'static str,
    encryption: Option<session::Shared>,
    stop: Arc<DialStop>,
    retired_encoder: Option<u64>,
    microphone: Option<Arc<crate::mic_probe::ProbeControl>>,
) -> ChannelEnd {
    let (mut rd, mut wr) = stream.into_split();
    let is_video = matches!(kind, MediaKind::Video);
    let diagnostic_phase = &stop.diagnostic_phase;
    let mut video_packets = video::PacketRevisions::default();
    let native_canvas = encryption.as_ref().filter(|_| is_video)
        .and_then(|state| state.lock().native_canvas.as_ref().map(watch::Sender::subscribe));
    let mut first_sync = if is_video {
        encryption.as_ref().and_then(|state| state.lock().video_sync_received.clone())
            .filter(|sync| *sync.borrow() == VideoSync::Waiting)
    } else {
        None
    };
    let mut buf: Vec<u8> = Vec::with_capacity(256 * 1024);
    let mut chunk = [0u8; 65536];
    let mut rate: u32 = 44_100;   // CarLife 音乐默认 44100Hz（实测 43~44 块/秒 × 4096B）
    let mut channels: u8 = 2;
    // 视频通道诊断：CarLife 握手全过、音频 136/s 正常，但车机上一直是待机卡片
    // （2026-10-26 00:24 现场：没有任何 VideoFrame 产出）。这里把前几次读到的东西打出来，
    // 一眼就能分清「8240 上一个字节都没有」还是「有数据但帧头解析不出来」。
    let mut diag_reads: u32 = 0;
    #[cfg(test)]
    let mut video_probe = session::VideoPacketProbe::default();
    let mut parser = video::VideoParser::default();
    let mut parser_epoch = 0;
    let mut access_units = 0u64;
    let video_round = if is_video {
        encryption.as_ref().map(|s| s.lock().diagnostic_round).unwrap_or(0)
    } else { 0 };
    let mut trace_first_packet = video_round != 0;
    let mut trace_first_sync = trace_first_packet;
    let video_since = tokio::time::Instant::now();
    // **VIDEO 心跳**：官方 HU 实现（apollo-DuerOS `ConnectionEstablishHandler` 的
    // heartBeatTask）每秒往 VIDEO 通道发一条 `MSG_VIDEO_HEARTBEAT (0x20002)`；
    // 我们之前只读不发，CarLife 可能因此认为视频通道"没人要"，编码器空转不给帧。
    // 这里按官方节奏 1s 一条（空载荷，12 字节头）。
    let mut hb = tokio::time::interval(Duration::from_secs(1));
    hb.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    let mut hb_sent: u64 = 0;
    let mut periodic = log_sampling::Repeats::default();
    let mut channel_stats = channel_diagnostics::Stats::default();
    static NEXT_AUDIO_LANE: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(1);
    let audio_lane = (!is_video).then(|| NEXT_AUDIO_LANE.fetch_add(1, std::sync::atomic::Ordering::Relaxed));
    let media_lane = audio_lane.filter(|_| matches!(kind, MediaKind::Media));
    let samsung_media = diagnostic_phase.samsung_media && media_lane.is_some();
    let media_round = if samsung_media {
        encryption.as_ref().map(|s| s.lock().diagnostic_round).unwrap_or(0)
    } else { 0 };
    let voice_trace = media_lane.and_then(|_| encryption.as_ref()?.lock().voice_trace.clone());
    let mut voice_media = channel_diagnostics::VoiceMedia::default();
    // Keep the pause on this socket, including while a new engine attaches to the source.
    // M2PRO headset replay and music catch-up exclude paused packets. Mixed
    // audio still reaches the main pump because it can carry spoken replies.
    let mut media_paused = false;
    let mut first_read_at = std::time::Instant::now();
    if let Some(lane) = audio_lane {
        channel_stats.begin_media(diagnostic_phase.source_attempt, lane, rate, channels,
            crate::timing::elapsed_realtime_millis());
    }
    let media_lane_state = |active, playback| {
        if let Some(lane) = media_lane {
            let _ = events.send(CarLifeEvent::MediaTransportState { lane, active, playback });
        }
    };
    let log_media_marker = |marker: std::fmt::Arguments<'_>| {
        if let Some(lane) = media_lane {
            crate::emit_hid_log(&format!("CARWITH-MEDIA: 9240 {marker} attempt={} lane={lane} bootMs={}",
                diagnostic_phase.source_attempt, crate::timing::elapsed_realtime_millis()));
        }
    };
    if samsung_media {
        log_media_marker(format_args!("rx=OPEN round={media_round}"));
    }
    let mut diagnostics = tokio::time::interval(Duration::from_secs(5));
    diagnostics.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);

    loop {
        let socket_read = rd.read(&mut chunk);
        #[cfg(test)]
        let socket_read = video_probe.read_until_deadline(socket_read);
        let read = tokio::select! {
            _ = diagnostics.tick(), if !is_video => {
                if diagnostic_phase.streaming() {
                    periodic.periodic(channel_stats.report(label,"periodic",buf.len()), |line| emit_log(line));
                }
                continue;
            }
            _ = hb.tick(), if is_video => {
                let timestamp = if encryption.is_some() {
                    std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap_or_default().as_secs() as u32
                } else { now_ms() };
                let frame = build_media_frame(VIDEO_HEARTBEAT, timestamp, &[]);
                if let Err(error) = wr.write_all(&frame).await {
                    emit_log(&format!("CARLIFE: VIDEO heartbeat write failed after {hb_sent} successful sends: {error}"));
                    return ChannelEnd::io(label, "heartbeatWrite", error);
                }
                hb_sent += 1;
                if log_sampling::heartbeat_sample(hb_sent) {
                    emit_log(&format!("CARLIFE: → VIDEO 心跳 #{hb_sent}（0x20002）"));
                }
                continue;
            }
            r = socket_read => r,
        };
        // All complete frames from this read share a receive timestamp. Keep the
        // original PCM enqueue timestamp separate for playback and expiry.
        let read_at = std::time::Instant::now();
        if buf.is_empty() { first_read_at = read_at; }
        let voice_read = voice_trace.as_ref().map(|trace| (trace.latest(), crate::timing::elapsed_realtime_millis()));
        match read {
            Ok(0) => {
                media_lane_state(false, 0);
                if !is_video {emit_log(&channel_stats.report(label,"eof",buf.len()));}
                let _ = events.send(CarLifeEvent::ClientLeft { video: is_video });
                return ChannelEnd::new(label, "eof");
            }
            Ok(n) => {
                if is_video {
                    video_packets.on_read(buf.is_empty(), stop.screen_revision.load(Ordering::Acquire));
                }
                #[cfg(test)]
                if is_video { video_probe.read(n); }
                if !is_video {channel_stats.rx_bytes+=n as u64;}
                if is_video && diag_reads < 5 {
                    diag_reads += 1;
                    let hex: String = chunk[..n.min(24)]
                        .iter()
                        .map(|b| format!("{b:02X}"))
                        .collect::<Vec<_>>()
                        .join(" ");
                    emit_log(&format!(
                        "CARLIFE: {label} 读到 {n}B（首次 {diag_reads} 次之一）：{hex}"
                    ));
                }
                buf.extend_from_slice(&chunk[..n])
            }
            Err(error) => {
                media_lane_state(false, 0);
                if !is_video {emit_log(&channel_stats.report(label,"ioError",buf.len()));}
                return ChannelEnd::io(label, "read", error);
            }
        }
        if buf.len() > 8 * 1024 * 1024 {
            if !is_video {channel_stats.parse_fail+=1;}
            buf.clear();
        }
        while let Some((service_type, ts_ms, payload, consumed)) = read_media_frame(&buf) {
            // Only the first frame can have started in a previous socket read.
            // A following frame, even a partial one, starts in the current read.
            let started_at = std::mem::replace(&mut first_read_at, read_at);
            let packet_revision = video_packets.next_packet();
            #[cfg(test)]
            let mut payload = payload;
            #[cfg(test)]
            if is_video {
                if let Some(state) = &encryption {
                    video_probe.packet(&buf, consumed, access_units, &state.lock());
                    if !video_probe.check_packet(service_type, &mut payload, &state.lock()) {
                        return ChannelEnd::new(label, "probeRejected");
                    }
                    if video_probe.inspect_next && !video_probe.recovery_enabled() {
                        video_probe.next_packet(&mut rd, &buf[consumed..], state).await;
                    }
                }
            }
            buf.drain(..consumed);
            if !is_video {
                channel_stats.frame(service_type);
                if service_type==0 {channel_stats.parse_fail+=1;}
            }
            let video_epoch = if let Some(state) = &encryption {
                let state = state.lock();
                if (service_type == VIDEO_DATA && (!state.started || retired_encoder == Some(state.encoder_epoch))) ||
                    (state.is_system_plain() && matches!(service_type, MEDIA_DATA | TTS_DATA) && !state.media_ready()) {
                    drop(state);
                    if samsung_media && service_type == MEDIA_DATA {
                        channel_stats.not_ready += 1;
                        if channel_stats.not_ready == 1 {
                            log_media_marker(format_args!("rx=beforeReady round={media_round} frame={} bytes={}",
                                channel_stats.frames, payload.len()));
                        }
                    }
                    continue;
                }
                state.encoder_epoch
            } else { 0 };
            // Xiaomi mixed MEDIA_DATA remains PCM; video, TTS and audio INIT use AES-ECB.
            let raw_pcm = matches!(kind, MediaKind::Media) && service_type == MEDIA_DATA;
            let payload = if let Some(state) = encryption.as_ref().filter(|_| !raw_pcm) {
                match state.lock().decrypt(&payload) {
                    Ok(bytes) => {if !is_video {channel_stats.decrypt_ok+=1;}bytes},
                    Err(error) => {
                        #[cfg(test)]
                        if is_video && video_probe.drop_first(service_type, &error, access_units) { continue; }
                        if !is_video {channel_stats.decrypt_fail+=1;emit_log(&channel_stats.report(label,"decryptFailed",buf.len()));}
                        media_lane_state(false, 0);
                        emit_log(&format!("CARWITH-HS: {label} decrypt failed: {error}"));
                        return ChannelEnd::new(label, "decryptFailed");
                    }
                }
            } else {if !is_video {channel_stats.plain+=1;}payload};
            match kind {
                MediaKind::Video => match service_type {
                    VIDEO_DATA => {
                        #[cfg(test)]
                        if video_probe.expired() { return ChannelEnd::new(label, "probeExpired"); }
                        #[cfg(test)]
                        if video_probe.recovery_enabled() && !video_probe.feed_after_reset(encryption.as_ref().unwrap()) {
                            continue;
                        }
                        if !payload.is_empty() {
                            if trace_first_packet {
                                trace_first_packet = false;
                                if !stop.is_retired() {
                                    emit_log(&format!("CARWITH-START: stage=video_packet attempt={} round={video_round} epoch={video_epoch} bytes={} channel_ms={}",
                                        stop.diagnostic_phase.source_attempt, payload.len(), video_since.elapsed().as_millis()));
                                }
                                source_trace(&stop, "source_video_packet", &format!("round={video_round} epoch={video_epoch} bytes={}", payload.len()));
                            }
                            if encryption.is_some() {
                                if parser_epoch != video_epoch {
                                    parser = video::VideoParser::default();
                                    parser_epoch = video_epoch;
                                }
                                let units = match parser.push_for_screen(&payload, packet_revision) {
                                    Ok(units) => units,
                                    Err(error) => { emit_log(&format!("CARWITH-VIDEO: {error}")); return ChannelEnd::new(label, "parseFailed"); }
                                };
                                #[cfg(test)]
                                video_probe.observe_parameters(&parser);
                                for unit in units {
                                    let video::AccessUnit { data, codec, picture_revision } = unit;
                                    if picture_revision != Some(stop.screen_revision.load(Ordering::Acquire)) { continue; }
                                    #[cfg(test)]
                                    if !video_probe.accept_unit(&data, codec).await { continue; }
                                    if let Some(trial) = &native_canvas {
                                        let status = *trial.borrow();
                                        match status {
                                            NativeCanvas::AwaitingVideo { .. } if video::is_configured_sync(codec, &data) => {
                                                if !session::accept_native_video(encryption.as_ref().unwrap(), video_epoch, codec, &data) { continue; }
                                            }
                                            NativeCanvas::AwaitingVideo { .. } | NativeCanvas::Rejected => continue,
                                            NativeCanvas::Idle | NativeCanvas::Accepted => {}
                                        }
                                    }
                                    access_units += 1;
                                    if diagnostic_phase.inspect_video_unit(access_units) {
                                        let types: Vec<_> = crate::screen::annexb_nals(&data).iter().map(|n|
                                            if codec == crate::video_format::VideoCodec::Hevc { (n[0]>>1)&63 } else { n[0]&31 }).collect();
                                        if access_units == 1 || types.iter().any(|kind| if codec == crate::video_format::VideoCodec::Hevc { matches!(kind,19..=21) } else { *kind==5 }) {
                                            emit_log(&format!("CARWITH-VIDEO: AU#{access_units} codec={} bytes={} nals={types:?} sourceUnixSeconds={ts_ms}; AirPlay PTS=monotonic",codec.as_str(),data.len()));
                                        }
                                    }
                                    let mut state = encryption.as_ref().unwrap().lock();
                                    if !state.started || state.encoder_epoch != video_epoch { continue; }
                                    // Keep the original output clock. Check the ingress grant
                                    // after stamping the AU in case a return raced parsing.
                                    let pts_us = crate::timing::monotonic_nanos() / 1000;
                                    if picture_revision != Some(stop.screen_revision.load(Ordering::Acquire)) { continue; }
                                    // Only disarm after checking both the encoder and the current screen.
                                    let configured = (trace_first_sync || first_sync.is_some() || state.encoder_sync.is_some()) &&
                                        video::is_configured_sync(codec, &data);
                                    let first = configured && first_sync.is_some();
                                    if first {
                                        let sync = first_sync.as_ref().unwrap();
                                        if !sync.send_if_modified(|state| state.finish(VideoSync::Ready)) &&
                                            *sync.borrow() == VideoSync::Expired { continue; }
                                        first_sync = None;
                                    }
                                    if configured {
                                        if let Some(sync) = state.encoder_sync.take() {
                                            sync.send_if_modified(|v| v.finish(VideoSync::Ready));
                                        }
                                    }
                                    let sent = events.send(CarLifeEvent::VideoFrameTagged {
                                        pts_us, data, codec,
                                    }).is_ok();
                                    drop(state);
                                    if trace_first_sync && configured {
                                        trace_first_sync = false;
                                        if !stop.is_retired() {
                                            emit_log(&format!("CARWITH-START: stage=configured_sync attempt={} round={video_round} epoch={video_epoch} au={access_units} codec={} queued={sent} channel_ms={}",
                                                stop.diagnostic_phase.source_attempt, codec.as_str(), video_since.elapsed().as_millis()));
                                        }
                                    }
                                    if first {
                                        source_trace(&stop, "source_video_sync", &format!(
                                            "round={video_round} epoch={video_epoch} au={access_units} codec={} queued={sent}", codec.as_str()));
                                    }
                                }
                            } else {
                                let _ = events.send(CarLifeEvent::VideoFrame {
                                    pts_us: ts_ms as u64 * 1000, data: payload,
                                });
                            }
                        }
                    }
                    VIDEO_HEARTBEAT => { /* 流级心跳，忽略 */ }
                    other => {
                        if other != 0 {
                            emit_log(&format!("CARLIFE: VIDEO 未处理 0x{other:08x}"));
                        }
                    }
                },
                MediaKind::Media | MediaKind::Tts => {
                    let tts = matches!(kind, MediaKind::Tts);
                    match service_type {
                        MEDIA_INIT | TTS_INIT => {
                            voice_media.boundary();
                            media_paused = false;
                            media_lane_state(true, 3); // initialized, wait for real PCM
                            let (r, c) = parse_audio_init(&payload);
                            if (8_000..=96_000).contains(&r) {
                                rate = r;
                            }
                            if (1..=2).contains(&c) {
                                channels = c as u8;
                            }
                            if channel_stats.has_pcm_window() {
                                emit_log(&channel_stats.report(label, "beforeInit", buf.len()));
                            }
                            let marker = match (tts, service_type) {
                                (false, TTS_INIT) => "ttsInitOnMedia",
                                (true, MEDIA_INIT) => "mediaInitOnTts",
                                _ => "init",
                            };
                            channel_stats.media_boundary(marker, rate, channels, crate::timing::elapsed_realtime_millis());
                            if !tts {
                                log_media_marker(format_args!("rx=INIT service=0x{service_type:x} frame={}", channel_stats.frames));
                            } else {
                                emit_log(&channel_stats.report(label, "init", buf.len()));
                            }
                            if events.send(CarLifeEvent::AudioInit {
                                lane: media_lane,
                                tts,
                                rate,
                                channels,
                            }).is_err() {channel_stats.event_closed+=1;}
                            emit_log(&format!(
                                "CARLIFE: {} 音频初始化 {rate}Hz {channels}ch",
                                if tts { "TTS" } else { "MEDIA" }
                            ));
                        }
                        MEDIA_STOP | TTS_STOP => {
                            voice_media.boundary();
                            media_paused = true;
                            if channel_stats.has_pcm_window() {
                                emit_log(&channel_stats.report(label, "beforeStop", buf.len()));
                            }
                            let marker = match (tts, service_type) {
                                (false, TTS_STOP) => "ttsStopOnMedia",
                                (true, MEDIA_STOP) => "mediaStopOnTts",
                                _ => "stop",
                            };
                            channel_stats.media_boundary(marker, rate, channels, crate::timing::elapsed_realtime_millis());
                            if !tts {
                                log_media_marker(format_args!("rx=STOP service=0x{service_type:x} frame={}", channel_stats.frames));
                            } else {
                                emit_log(&channel_stats.report(label, "stop", buf.len()));
                            }
                            if events.send(CarLifeEvent::AudioStop { tts, lane: media_lane }).is_err() {channel_stats.event_closed+=1;}
                        }
                        MEDIA_PAUSE | MEDIA_RESUME if !tts => {
                            voice_media.boundary();
                            let resumed = service_type == MEDIA_RESUME;
                            media_paused = !resumed;
                            let marker = if resumed { "resume" } else { "pause" };
                            if channel_stats.has_pcm_window() {
                                emit_log(&channel_stats.report(label, marker, buf.len()));
                            }
                            channel_stats.media_boundary(marker, rate, channels, crate::timing::elapsed_realtime_millis());
                            let event = if resumed { "RESUME" } else { "PAUSE" };
                            log_media_marker(format_args!("rx={event} service=0x{service_type:x} frame={}", channel_stats.frames));
                            media_lane_state(resumed, if resumed { 1 } else { 2 });
                        }
                        MEDIA_DATA | TTS_DATA => {
                            let before = channel_stats.nonzero_samples;
                            let signal = channel_stats.observe_audio_data(tts, service_type, &payload);
                            if !tts && service_type == MEDIA_DATA && !payload.is_empty() {
                                if samsung_media {
                                    if let Some(epoch) = channel_stats.take_first_media_epoch() {
                                        log_media_marker(format_args!("rx=firstPCM round={media_round} epoch={epoch} frame={} bytes={} rate={rate} channels={channels} nonzero={} paused={media_paused} beforeReady={}",
                                            channel_stats.frames, payload.len(), channel_stats.nonzero_samples > before, channel_stats.not_ready));
                                    }
                                }
                                if let Some((key, now)) = voice_read {
                                    if let Some(marker) = voice_media.observe(key, now, channel_stats.nonzero_samples > before) {
                                        log_media_marker(format_args!("{marker} paused={media_paused}"));
                                    }
                                }
                                if let Some(sink) = microphone.as_ref().and_then(|mic| mic.carwith.as_ref()) {
                                    sink.observe_media(media_lane, payload.len(), channel_stats.nonzero_samples - before);
                                }
                            }
                            if let Some(marker) = signal {
                                if tts {
                                    emit_log(&channel_stats.report(label, "firstNonSilentPCM", buf.len()));
                                } else {
                                    log_media_marker(format_args!("rx=firstNonSilentPCM after={marker} frame={} bytes={} rate={rate} channels={channels}",
                                        channel_stats.frames, payload.len()));
                                }
                            }
                            if !payload.is_empty() {
                                // **剥掉 12 字节 PCM 包头**（2026-10-27 23:56 定案）：
                                // 反编译 `PCMPackageHead` 明确 mMediaHeadLen=12/mTTSHeadLen=12，
                                // 布局 [0..4]=dataLen(BE) [4..8]=timeStamp(BE) [8..12]=type(BE)。
                                // 现场取证 `00 00 00 00 00 00 00 00 01 00 00 00` 正是 type=1 的包头；
                                // 不剥掉就会被当样本播 → 每包一次"咔"（破音）。
                                {
                                    if events.send(CarLifeEvent::AudioData {
                                        received_at: std::time::Instant::now(),
                                        media_lane: media_lane.map(|lane| crate::engine::MediaArrival {
                                            lane, started_at, at: read_at, paused: media_paused, music: service_type == MEDIA_DATA,
                                        }),
                                        tts,
                                        rate,
                                        channels,
                                        data: payload.to_vec(),
                                    }).is_ok() {channel_stats.forwarded+=1;} else {channel_stats.event_closed+=1;}
                                }
                            } else {channel_stats.empty+=1;}
                        }
                        other => {
                            let _=other;
                            channel_stats.unknown+=1;
                        }
                    }
                }
            }
        }
    }
}

fn parse_encoder_info(bytes: &[u8]) -> (u32, u32) {
    let mut width = 0u32;
    let mut height = 0u32;
    let mut i = 0usize;
    while i < bytes.len() {
        let (tag, used) = read_varint(&bytes[i..]);
        let Some(tag) = tag else { break };
        i += used;
        let field = (tag >> 3) as u32;
        let wire = (tag & 0x07) as u8;
        match wire {
            0 => {
                let (v, used) = read_varint(&bytes[i..]);
                let Some(v) = v else { break };
                i += used;
                match field {
                    1 => width = v as u32,
                    2 => height = v as u32,
                    _ => {}
                }
            }
            2 => {
                let (len, used) = read_varint(&bytes[i..]);
                let Some(len) = len else { break };
                i += used;
                i += len as usize;
            }
            5 => i += 4,
            1 => i += 8,
            _ => break,
        }
        if i > bytes.len() {
            break;
        }
    }
    (width, height)
}

/// 解析音频初始化 protobuf：优先按 CarlifeAudioStart（3=sample_rate, 4=channels），
/// 兜底按旧版 1/2 字段布局。返回 (rate, channels)；未给则 (0,0)。
fn parse_audio_init(bytes: &[u8]) -> (u32, u32) {
    let mut fields: Vec<(u32, u64)> = Vec::new();
    let mut i = 0usize;
    while i < bytes.len() {
        let (tag, used) = read_varint(&bytes[i..]);
        let Some(tag) = tag else { break };
        i += used;
        let field = (tag >> 3) as u32;
        let wire = (tag & 0x07) as u8;
        match wire {
            0 => {
                let (v, used) = read_varint(&bytes[i..]);
                let Some(v) = v else { break };
                fields.push((field, v));
                i += used;
            }
            2 => {
                let (len, used) = read_varint(&bytes[i..]);
                let Some(len) = len else { break };
                i += used;
                i += len as usize;
            }
            5 => i += 4,
            1 => i += 8,
            _ => break,
        }
        if i > bytes.len() {
            break;
        }
    }
    let get = |f: u32| fields.iter().find(|(k, _)| *k == f).map(|(_, v)| *v as u32);
    // 官方 CarlifeMusicInitProto：1=sampleRate 2=channelConfig 3=sampleFormat(16)
    let rate = get(1).filter(|r| (8_000..=96_000).contains(r)).or_else(|| get(3).filter(|r| (8_000..=96_000).contains(r))).unwrap_or(44_100);
    let raw_ch = get(2).or_else(|| get(4)).unwrap_or(2);
    let channels = match raw_ch { 1 | 4 | 16 => 1, _ => 2 };
    (rate, channels)
}

fn read_varint(bytes: &[u8]) -> (Option<u64>, usize) {
    let mut value: u64 = 0;
    let mut shift = 0u32;
    for (index, &b) in bytes.iter().enumerate() {
        value |= ((b & 0x7F) as u64) << shift;
        if b & 0x80 == 0 {
            return (Some(value), index + 1);
        }
        shift += 7;
        if shift >= 64 {
            return (None, index + 1);
        }
    }
    (None, bytes.len())
}

// ---------------------------------------------------------------- CTRL 通道

#[cfg(test)]
mod honor_splash_tests {
    use super::*;

    #[test]
    fn only_the_current_honor_id9_video_round_can_reconnect_once() {
        let stop = DialStop::after_receiver_display().with_first_frame_policy(true, "bmw_id9");
        let sync = watch::Sender::new(VideoSync::Waiting);
        stop.track_reopen_video(Some(&sync));
        assert!(stop.arm_honor_splash(false).is_none());
        let _old = stop.arm_honor_splash(true).unwrap();
        assert_eq!(stop.honor_splash(0), 0);
        sync.send_replace(VideoSync::Ready);
        let old = stop.honor_splash(0);
        assert_ne!(old, 0);
        stop.retire_reopen_video();
        stop.track_reopen_video(Some(&sync));
        let mut rx = stop.arm_honor_splash(true).unwrap();
        let token = stop.honor_splash(0);
        assert_ne!(token, old);
        assert_eq!(stop.honor_splash(old), 0);
        assert_eq!(stop.honor_splash(token), token);
        assert_eq!(stop.honor_splash(token), 0);
        assert!(rx.try_recv().is_ok());
        stop.retire_reopen_video();
        assert!(stop.arm_honor_splash(true).is_none());
    }

    #[test]
    fn screen_return_or_shutdown_invalidates_splash_evidence() {
        for (system, profile) in [(true, "bmw_id85"), (false, "bmw_id9")] {
            assert!(DialStop::after_receiver_display().with_first_frame_policy(system, profile)
                .arm_honor_splash(true).is_none());
        }
        for cancel in [true, false] {
            let stop = DialStop::after_receiver_display().with_first_frame_policy(true, "bmw_id9");
            let sync = watch::Sender::new(VideoSync::Ready);
            stop.track_reopen_video(Some(&sync));
            let _rx = stop.arm_honor_splash(true).unwrap();
            let ticket = stop.honor_splash(0);
            if cancel { stop.cancel(); } else { stop.screen_revision.fetch_add(1, Ordering::Release); }
            assert_eq!(stop.honor_splash(ticket), 0);
        }
    }
}

#[cfg(test)]
mod input_lease_tests {
    use super::*;
    use tokio::net::TcpListener;
    use crate::airplay::{TouchGrant, TouchInput};

    struct Pending(Arc<Mutex<Vec<QueuedControl>>>);
    impl Pending {
        fn try_recv(&mut self) -> Result<QueuedControl,()> {
            let mut queue=self.0.lock();
            if queue.is_empty() {Err(())}else{Ok(queue.remove(0))}
        }
    }
    fn hub() -> (Arc<CarLifeHub>, Pending) {
        let input_queue=Arc::new(Mutex::new(Vec::new()));
        let pending=Pending(input_queue.clone());
        (Arc::new(CarLifeHub {
            key_target: Default::default(), system_source: false,
            stop: Arc::new(DialStop::default()), input_queue, encoder_size: Arc::new(Mutex::new((1920, 720))),
            keyframe_request: Arc::default(),
        }), pending)
    }

    #[tokio::test(start_paused = true)]
    async fn queued_source_reset_cannot_follow_a_cmd_reconnect() {
        let (hub, _) = hub();
        let old = Arc::new(ResetRequests::default());
        *hub.keyframe_request.lock() = Arc::downgrade(&old);
        hub.request_keyframe();
        let current = Arc::new(ResetRequests::default());
        *hub.keyframe_request.lock() = Arc::downgrade(&current);
        assert!(tokio::time::timeout(Duration::from_secs(1), current.notified()).await.is_err());
        hub.request_keyframe();
        assert!(matches!(current.notified().await, ResetReason::Source));
        assert!(matches!(old.notified().await, ResetReason::Source));
    }

    #[test]
    fn mapped_carwith_touch_requires_the_acknowledged_canvas_at_enqueue() {
        let (hub, mut pending) = hub();
        let mut report = TouchInput { action: TOUCH_DOWN, x: 960, y: 280, pointers: vec![],
            mapped_size: Some((1920, 560)), grant: None };
        hub.inject_touch_report(&report);
        assert!(pending.try_recv().is_err());
        *hub.encoder_size.lock() = (0, 0);
        hub.inject_touch_report(&report);
        assert!(pending.try_recv().is_err());
        *hub.encoder_size.lock() = (1920, 560);
        hub.inject_touch_report(&report);
        assert!(matches!(pending.try_recv().unwrap().touch,
            Some(QueuedTouch::Report(TouchInput { x: 960, y: 280, .. }, (1920, 560)))));
        *hub.encoder_size.lock() = (1280, 374);
        report.action = session::TOUCH_CANCEL;
        hub.inject_touch_report(&report);
        assert!(pending.try_recv().is_ok());
    }
    #[test]
    fn round_retirement_clears_all_accepted_input_without_a_forwarding_backlog() {
        let (hub,mut pending)=hub();
        for _ in 0..300 {hub.inject_touch(TOUCH_DOWN,10,20);}
        assert_eq!(hub.input_queue.lock().len(),256);
        hub.input_queue.lock().clear();
        assert!(pending.try_recv().is_err());
        hub.voice_start();
        assert_eq!(pending.try_recv().unwrap().bytes[4..8],CTRL_CAR_HARD_KEY_CODE.to_be_bytes());
        hub.stop.cancel();
        hub.inject_touch(TOUCH_DOWN,10,20);
        assert!(pending.try_recv().is_err());
    }

    async fn read_ctrl(peer: &mut TcpStream, state: &session::Shared) -> (u32, Vec<u8>) {
        tokio::time::timeout(Duration::from_secs(1), async {
            let mut header = [0; 8];
            peer.read_exact(&mut header).await.unwrap();
            let mut body = vec![0; u16::from_be_bytes([header[0], header[1]]) as usize];
            peer.read_exact(&mut body).await.unwrap();
            let kind = u32::from_be_bytes(header[4..8].try_into().unwrap());
            (kind, state.lock().decrypt(&body).unwrap())
        }).await.unwrap()
    }

    #[tokio::test]
    async fn detaching_media_releases_finger_once_without_destroying_source() {
        let (hub, mut rx) = hub();
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let queue = Arc::new(Mutex::new(Vec::new()));
        let state = session::microphone_test_session();
        let writer = tokio::spawn(session::control(socket, queue.clone(), state.clone(), Arc::new(Notify::new())));
        let touch = |action, x, y| hub.inject_touch_report(&TouchInput { action, x, y, pointers: vec![], mapped_size: None, grant: None });
        touch(TOUCH_DOWN, 33, 44);
        touch(TOUCH_MOVE, 45, 67);
        queue.lock().extend(std::iter::from_fn(|| rx.try_recv().ok()));
        assert_eq!(read_ctrl(&mut peer, &state).await.0, 0x68002);
        assert_eq!(read_ctrl(&mut peer, &state).await.0, 0x68004);
        drop(crate::carwith_source::InputLease(hub.clone()));
        hub.release_touch();
        touch(TOUCH_UP, 0, 0);
        touch(TOUCH_DOWN, 55, 66);
        queue.lock().extend(std::iter::from_fn(|| rx.try_recv().ok()));
        assert_eq!(read_ctrl(&mut peer, &state).await, (0x68001, vec![8, 3, 16, 45, 24, 67]));
        assert_eq!(read_ctrl(&mut peer, &state).await.0, 0x68002);
        writer.abort();
    }

    #[tokio::test]
    async fn carwith_writer_discards_a_queued_click_and_cancels_a_sent_down_after_screen_return() {
        check_carwith_writer_retires_old_touch(false).await;
    }

    #[tokio::test]
    async fn carwith_writer_discards_a_queued_click_and_cancels_a_sent_down_after_viewport_change() {
        check_carwith_writer_retires_old_touch(true).await;
    }

    async fn check_carwith_writer_retires_old_touch(viewport_change: bool) {
        use crate::bplist::Value;
        let (hub, mut rx) = hub();
        let modes = Arc::new(Mutex::new(crate::modes::Modes::initial()));
        let pipeline = Arc::new(Mutex::new(crate::pipeline::Pipeline::new()));
        pipeline.lock().set_screen_config_size(Some((1920, 560)));
        let stamp = || {
            let grant = TouchGrant::new(&modes, modes.lock().screen_grant_generation());
            if viewport_change { grant.with_screen_config(&pipeline, pipeline.lock().screen_config_generation) }
            else { grant }
        };
        let handover = || {
            if viewport_change {
                let mut screen = pipeline.lock();
                screen.set_screen_config_size(None);
                screen.set_screen_config_size(Some((1920, 560)));
                return;
            }
            let mut state = modes.lock();
            let borrow = Value::dict(vec![("resources", Value::array(vec![Value::dict(vec![
                ("resourceID", Value::int(1)), ("transferType", Value::int(3)),
                ("transferPriority", Value::int(500)), ("unborrowConstraint", Value::int(100)),
            ])]))]);
            assert!(state.change(&borrow));
            assert!(!state.screen_owned());
            state.request_ui();
            assert!(state.screen_owned());
        };
        let touch = |action, x, grant: &TouchGrant| hub.inject_touch_report(&TouchInput {
            action, x, y: 100, pointers: vec![], mapped_size: None, grant: Some(grant.clone()),
        });
        let old = stamp();
        touch(TOUCH_DOWN, 20, &old);
        touch(TOUCH_UP, 20, &old);
        handover();
        let current = stamp();
        touch(TOUCH_DOWN, 40, &current);
        let queue = Arc::new(Mutex::new(std::iter::from_fn(|| rx.try_recv().ok()).collect()));
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let state = session::microphone_test_session();
        let writer = tokio::spawn(session::control(socket, queue.clone(), state.clone(), Arc::new(Notify::new())));
        assert_eq!(read_ctrl(&mut peer, &state).await, (0x68002, vec![8, 40, 16, 100]));

        touch(TOUCH_UP, 40, &current);
        handover();
        let next = stamp();
        touch(TOUCH_DOWN, 60, &next);
        touch(TOUCH_UP, 60, &next);
        queue.lock().extend(std::iter::from_fn(|| rx.try_recv().ok()));
        assert_eq!(read_ctrl(&mut peer, &state).await, (0x68001, vec![8, 3, 16, 40, 24, 100]));
        assert_eq!(read_ctrl(&mut peer, &state).await, (0x68002, vec![8, 60, 16, 100]));
        assert_eq!(read_ctrl(&mut peer, &state).await, (0x68003, vec![8, 60, 16, 100]));
        writer.abort();
    }
}

// Connection failures are throttled while CarWith has not opened its channels.
struct DialLogThrottle(std::time::Instant);

impl DialLogThrottle {
    fn new() -> Self {
        // 先减掉窗口，保证第一条失败一定打出来
        Self(std::time::Instant::now() - Duration::from_secs(10))
    }

    fn ready(&mut self) -> bool {
        if self.0.elapsed() >= Duration::from_secs(5) {
            self.0 = std::time::Instant::now();
            true
        } else {
            false
        }
    }
}

/// 拨 MD 的某个通道端口（主动连接模式用）。3s 超时，失败交给调用方重试。
async fn dial(host: &str, port: u16) -> Result<TcpStream, std::io::Error> {
    match tokio::time::timeout(Duration::from_secs(3), TcpStream::connect((host, port))).await {
        Ok(Ok(stream)) => {
            let _ = stream.set_nodelay(true);
            Ok(stream)
        }
        Ok(Err(e)) => Err(e),
        Err(_) => Err(std::io::Error::new(
            std::io::ErrorKind::TimedOut,
            "连接超时（MD 未在监听？）",
        )),
    }
}

/// VR playback remains available when car microphone capture is disabled.
async fn drain_stream(mut stream: TcpStream, state:session::Shared, events:mpsc::UnboundedSender<CarLifeEvent>,
                      diagnostic_phase: Arc<DiagnosticPhase>) -> ChannelEnd {
    let mut buf = [0u8; 2048];
    let mut receiver=voice_audio::Receiver::default();
    let mut stats=channel_diagnostics::Stats::default();
    let mut periodic=log_sampling::Repeats::default();
    let mut diagnostics=tokio::time::interval(Duration::from_secs(5));
    diagnostics.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    loop {
        tokio::select! {
            _=diagnostics.tick()=>{if diagnostic_phase.streaming() {periodic.periodic(stats.report("VR/noCapture","periodic",receiver.pending()), |line| emit_log(line));}},
            received=stream.read(&mut buf)=>match received {
                Ok(0)=>{emit_log(&stats.report("VR/noCapture","eof",receiver.pending()));return ChannelEnd::new("VR/noCapture", "eof");},
                Ok(n)=>receiver.push(&buf[..n],&mut stats,&state,&events),
                Err(error)=>{emit_log(&stats.report("VR/noCapture","ioError",receiver.pending()));return ChannelEnd::io("VR/noCapture", "read", error);},
            }
        }
    }
}


#[cfg(test)]
mod voice_downlink_tests {
    use super::*;
    #[tokio::test]
    async fn vr_without_microphone_forwards_encrypted_init_pcm_and_stop() { exercise_downlink(false).await; }
    #[tokio::test]
    async fn vr_with_microphone_forwards_reply_without_changing_capture() { exercise_downlink(true).await; }
    async fn exercise_downlink(capture:bool) {
        let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client=TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let(mut peer,_)=listener.accept().await.unwrap();
        let state=session::microphone_test_session();let(tx,mut rx)=mpsc::unbounded_channel();
        let control=Arc::new(crate::mic_probe::ProbeControl::for_carwith());
        if capture { control.arm_test(); control.request(true); }
        let generation=control.generation();
        let worker=if capture { tokio::spawn(microphone::run(client,state.clone(),control.clone(),Arc::new(Notify::new()),tx,Arc::default())) }
            else {tokio::spawn(drain_stream(client,state.clone(),tx,Arc::default()))};
        let init=state.lock().encrypt(&[8,128,125,16,1,24,16]).unwrap();
        let pcm=state.lock().encrypt(&[1,0,254,255]).unwrap();
        let wire=[build_media_frame(0x50002,0,&init),build_media_frame(0x50003,0,&pcm),build_media_frame(0x50004,0,&[])].concat();
        for bytes in wire.chunks(7) {peer.write_all(bytes).await.unwrap();}
        let first=tokio::time::timeout(Duration::from_millis(250),rx.recv()).await;
        assert!(matches!(first,Ok(Some(CarLifeEvent::VoiceAudioInit{rate:16000,channels:1,generation:id})) if id == capture.then_some(generation)),
            "assistant INIT must carry the capture observed at ingress: {first:?}");
        assert!(matches!(rx.recv().await,Some(CarLifeEvent::VoiceAudioData{rate:16000,channels:1,data}) if data==[1,0,254,255]));
        assert!(matches!(rx.recv().await,Some(CarLifeEvent::VoiceAudioStop)));
        assert_eq!(control.generation(),generation,"downstream audio cannot change microphone capture");
        peer.shutdown().await.unwrap();
        let end = tokio::time::timeout(Duration::from_secs(2),worker).await.unwrap().unwrap();
        assert_eq!(end.to_string(), if capture { "channel=VR reason=eof" } else { "channel=VR/noCapture reason=eof" });
    }
}

#[cfg(test)]
mod media_tts_downlink_tests {
    use super::*;

    #[tokio::test]
    async fn media_decrypts_init_but_preserves_raw_pcm_after_exactly_one_outer_header() {
        exercise_audio(MediaKind::Media, false, 48000, 2,
            &[8,128,247,2,16,2,24,16], 0x30001, 0x30006, 0x30002).await;
    }

    #[tokio::test]
    async fn fragmented_music_across_a_track_cut_keeps_its_first_socket_read() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let old = build_media_frame(MEDIA_DATA, 1, &[1; 32]);
        let new = build_media_frame(MEDIA_DATA, 2, &[2; 32]);
        let (tx, mut rx) = mpsc::unbounded_channel();
        peer.write_all(&old[..15]).await.unwrap();
        client.readable().await.unwrap();
        let worker = handle_media_client(client, tx, MediaKind::Media, "MEDIA",
            Some(session::microphone_test_session()), Arc::default(), None, None);
        tokio::pin!(worker);
        // Poll the real reader until it has consumed the prefix and waits
        // for more bytes. Keep the cut strictly between socket reads.
        tokio::select! {
            biased;
            _ = &mut worker => panic!("partial PCM should not end the channel"),
            _ = tokio::time::sleep(Duration::from_millis(10)) => {}
        }
        let cut = std::time::Instant::now();
        peer.write_all(&[&old[15..], new.as_slice()].concat()).await.unwrap();
        peer.shutdown().await.unwrap();
        tokio::time::timeout(Duration::from_secs(1), worker).await.unwrap();
        let arrivals: Vec<_> = std::iter::from_fn(|| rx.try_recv().ok()).filter_map(|ev| match ev {
            CarLifeEvent::AudioData { media_lane: Some(packet), .. } => Some((packet.started_at < cut, packet.at >= cut)),
            _ => None,
        }).collect();
        assert_eq!(arrivals, [(true, true), (false, true)]);
    }

    #[tokio::test]
    async fn m2pro_headset_suppresses_late_media_in_same_read_until_resume_or_init() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let state = session::microphone_test_session();
        let (tx, mut rx) = mpsc::unbounded_channel();
        let worker = tokio::spawn(handle_media_client(client, tx, MediaKind::Media, "MEDIA",
            Some(state.clone()), Arc::default(), None, None));
        let init = state.lock().encrypt(&[8,128,247,2,16,2,24,16]).unwrap();
        let empty = state.lock().encrypt(&[]).unwrap();
        let mut wire = Vec::new();
        for (index, marker) in [MEDIA_INIT, MEDIA_PAUSE, MEDIA_RESUME, MEDIA_STOP, MEDIA_INIT].into_iter().enumerate() {
            let payload: &[u8] = match marker { MEDIA_INIT => &init, MEDIA_STOP => &[], _ => &empty };
            wire.extend(build_media_frame(marker, 0, payload));
            wire.extend(build_media_frame(MEDIA_DATA, 0, &[index as u8 + 1; 4]));
        }
        peer.write_all(&wire).await.unwrap();
        let mut forwarded = Vec::new();
        let mut received = 0;
        while received < 5 {
            let event = tokio::time::timeout(Duration::from_secs(2), rx.recv()).await.unwrap().unwrap();
            if matches!(event, CarLifeEvent::AudioData {..}) { received += 1; }
            crate::engine::forward_headset_audio(&event, true, |tts, _, _, pcm| {
                assert!(!tts);
                forwarded.push(pcm.first().copied().unwrap_or(0));
            });
        }
        worker.abort();
        assert_eq!(forwarded, [0, 1, 0, 3, 0, 0, 5]);
    }

    #[tokio::test]
    async fn tts_decrypts_init_and_pcm_preserves_format_and_accepts_empty_stop() {
        exercise_audio(MediaKind::Tts, true, 16000, 1,
            &[8,128,125,16,1,24,16], 0x40001, 0x40003, 0x40002).await;
        exercise_audio(MediaKind::Tts, true, 16000, 1,
            &[8,128,125,16,1,24,16], MEDIA_INIT, MEDIA_DATA, MEDIA_STOP).await;
    }

    async fn exercise_audio(kind:MediaKind, tts:bool, rate:u32, channels:u8,
        init:&[u8], init_service:u32, data_service:u32, stop_service:u32) {
        let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client=TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let(mut peer,_)=listener.accept().await.unwrap();peer.set_nodelay(true).unwrap();
        let state=session::microphone_test_session();let(tx,mut rx)=mpsc::unbounded_channel();
        let worker=tokio::spawn(handle_media_client(client,tx,kind,if tts {"TTS"}else{"MEDIA"},Some(state.clone()),Arc::default(),None,None));
        let encrypted_init=state.lock().encrypt(init).unwrap();
        // The first twelve PCM bytes resemble an outer header. They remain samples;
        // a second header strip or incorrect MEDIA decryption must fail this assertion.
        let pcm=vec![0,0,0,4,0,0,0,7,0,4,0,3,1,0,254,255,2,0,253,255];
        let body=if tts {state.lock().encrypt(&pcm).unwrap()} else {pcm.clone()};
        let first=build_media_frame(init_service,0,&encrypted_init);
        peer.write_all(&first[..5]).await.unwrap();
        assert!(tokio::time::timeout(Duration::from_millis(20),rx.recv()).await.is_err(),"partial header cannot yield an audio event");
        // Finish a fragmented INIT and coalesce two DATA frames plus empty STOP.
        let mut rest=[first[5..].to_vec(),build_media_frame(data_service,1,&body)].concat();
        if !tts {
            let empty = state.lock().encrypt(&[]).unwrap();
            rest.extend(build_media_frame(MEDIA_PAUSE, 1, &empty));
            rest.extend(build_media_frame(MEDIA_RESUME, 2, &empty));
        }
        rest.extend(build_media_frame(data_service,2,&body));
        rest.extend(build_media_frame(stop_service,3,&[]));
        for bytes in rest.chunks(17) {peer.write_all(bytes).await.unwrap();tokio::task::yield_now().await;}
        let lane = if tts { None } else {
            let Some(CarLifeEvent::MediaTransportState { lane, active: true, .. }) = rx.recv().await else { panic!("missing MEDIA lane") };
            Some(lane)
        };
        let event=tokio::time::timeout(Duration::from_secs(1),rx.recv()).await.unwrap();
        assert!(matches!(event,Some(CarLifeEvent::AudioInit{lane:_,tts:t,rate:r,channels:c}) if (t,r,c)==(tts,rate,channels)),"INIT must preserve stream and source format: {event:?}");
        for packet in 0..2 {
            if packet == 1 && !tts {
                for expected_active in [false, true] {
                    assert!(matches!(rx.recv().await, Some(CarLifeEvent::MediaTransportState { lane: id, active, .. })
                        if Some(id) == lane && active == expected_active));
                }
            }
            let event=tokio::time::timeout(Duration::from_secs(1),rx.recv()).await.unwrap();
            assert!(matches!(event,Some(CarLifeEvent::AudioData{tts:t,rate:r,channels:c,data,media_lane,..})
                if (t,r,c)==(tts,rate,channels) && data==pcm &&
                media_lane.map(|a| (a.lane, a.music, a.paused))==lane.map(|id| (id, data_service == MEDIA_DATA, false))),
                "PCM must stay byte-exact and only live MEDIA data may count towards music recovery");
        }
        let event=tokio::time::timeout(Duration::from_secs(1),rx.recv()).await.unwrap();
        assert!(matches!(event,Some(CarLifeEvent::AudioStop{tts:t,..}) if t==tts),"STOP cannot affect another stream: {event:?}");
        assert!(rx.try_recv().is_err(),"headers must not become extra audio events");
        peer.shutdown().await.unwrap();
        let end = tokio::time::timeout(Duration::from_secs(2),worker).await.unwrap().unwrap();
        assert_eq!(end.to_string(), if tts { "channel=TTS reason=eof" } else { "channel=MEDIA reason=eof" });
        if let Some(active) = lane {
            assert!(matches!(rx.recv().await, Some(CarLifeEvent::MediaTransportState { lane, active: false, .. }) if lane == active));
        }
        assert!(matches!(rx.recv().await, Some(CarLifeEvent::ClientLeft { video: false })));
    }

    #[test]
    fn round_microphone_only_arms_for_encrypted_41() {
        let probe = Arc::new(crate::mic_probe::ProbeControl::for_carwith());
        assert!(round_microphone(CarLifeDialect::CarWithEncrypted41, Some(&probe)).is_some());
        assert!(round_microphone(CarLifeDialect::CarWithEncrypted41, None).is_none());
        assert!(round_microphone(CarLifeDialect::SystemPlain30, Some(&probe)).is_none());
        assert!(round_microphone(CarLifeDialect::SystemPlain32, Some(&probe)).is_none());
        assert!(round_microphone(CarLifeDialect::SystemAuto, Some(&probe)).is_none());
    }
}
