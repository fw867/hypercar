//! AirPlay RTSP 控制通道（加密帧 + CSeq 异步派发）。
//!
//! 协议依据（docs/PROTOCOL-NOTES.md §9c/§9f 与 cardeck 实测）：
//!  - 控制通道密文帧 = [2B LE 长度][密文][16B Poly1305 tag]，AAD = 前 2 字节，
//!    nonce = 4 字节零 + 8 字节小端计数；收发方向各自的密钥与计数独立递增。
//!  - 单帧明文上限 **1422**（1440 MTU - 2B AAD - 16B tag；catplay 解码侧对
//!    len > 1422 直接判协议违规）；读方向保持宽松（车机的分片长度由它决定）。
//!  - 应答必须按 CSeq 异步派发：车机的音频 SETUP 实测可耗时 ~2.7s，
//!    同步读会把 /feedback 心跳饿死，3s 看门狗即拆会话（cardeck 2026-10-17 实测）。
//!  - 事件通道是双向 RTSP：车机的每个来向请求必须及时应答（echo CSeq），
//!    不应答 → 车机塞 3 条就断通道（§9c「触摸无报文（三）」）。

use std::collections::{HashMap, VecDeque};
use std::future::{poll_fn, Future};
use std::io;
use std::pin::Pin;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::task::Poll;
use std::time::Duration;

use parking_lot::Mutex;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::tcp::{OwnedReadHalf, OwnedWriteHalf};
use tokio::sync::{mpsc, oneshot, watch};

use crate::crypto::{chacha_open, chacha_seal, nonce64};

mod idc23_trace;

/// 1440 MTU - 2B AAD - 16B tag（catplay AIRPLAY_CIPHER_MTU_MAX 同口径）。
pub const CIPHER_MAX_PAYLOAD: usize = 1422;

const HEADER_SIZE: usize = 2;
const TAG_SIZE: usize = 16;
static CHANNEL_IDS: AtomicU64 = AtomicU64::new(1);

/// 控制通道密文帧编解码（每方向独立密钥与计数器）。
pub struct ControlCipher {
    read_key: [u8; 32],
    write_key: [u8; 32],
    read_counter: u64,
    write_counter: u64,
}

impl ControlCipher {
    pub fn new(read_key: [u8; 32], write_key: [u8; 32]) -> Self {
        Self {
            read_key,
            write_key,
            read_counter: 0,
            write_counter: 0,
        }
    }

    /// 明文 → 密文帧序列（按 1422B 分片，每片独立封帧）。
    #[cfg(test)]
    pub fn encrypt(&mut self, plaintext: &[u8]) -> Vec<u8> {
        let (wire, counter) = self.preview_encrypt(plaintext);
        self.commit_encrypt(counter);
        wire
    }

    pub(crate) fn preview_encrypt(&self, plaintext: &[u8]) -> (Vec<u8>, u64) {
        let mut out = Vec::with_capacity(plaintext.len() + 32);
        let mut offset = 0usize;
        let mut counter = self.write_counter;
        loop {
            let end = (offset + CIPHER_MAX_PAYLOAD).min(plaintext.len());
            let chunk = &plaintext[offset..end];
            let header = [(chunk.len() & 0xFF) as u8, ((chunk.len() >> 8) & 0xFF) as u8];
            let sealed = chacha_seal(&self.write_key, &nonce64(counter), chunk, &header);
            out.extend_from_slice(&header);
            out.extend_from_slice(&sealed);
            counter = counter.wrapping_add(1);
            if end >= plaintext.len() {
                break;
            }
            offset = end;
        }
        (out, counter)
    }

    pub(crate) fn commit_encrypt(&mut self, counter: u64) {
        self.write_counter = counter;
    }

    /// 从 buffer 里解出所有完整密文帧的明文拼接；返回 (明文, 已消费字节数)。
    /// 单帧 tag 校验失败视为通道被污染，返回 Err。
    pub fn decrypt(&mut self, buffer: &[u8]) -> Result<(Vec<u8>, usize), String> {
        let mut out = Vec::with_capacity(buffer.len());
        let mut offset = 0usize;
        while buffer.len() - offset >= HEADER_SIZE {
            let len =
                (buffer[offset] as usize) | ((buffer[offset + 1] as usize) << 8);
            let frame_end = offset + HEADER_SIZE + len + TAG_SIZE;
            if buffer.len() < frame_end {
                break;
            }
            let aad = &buffer[offset..offset + HEADER_SIZE];
            let sealed = &buffer[offset + HEADER_SIZE..frame_end];
            let plain =
                chacha_open(&self.read_key, &nonce64(self.read_counter), sealed, aad)
                    .map_err(|e| format!("控制通道解密失败: {e}"))?;
            out.extend_from_slice(&plain);
            self.read_counter = self.read_counter.wrapping_add(1);
            offset = frame_end;
        }
        Ok((out, offset))
    }
}

#[derive(Debug, Clone, Copy)]
pub(crate) struct ReceiverAudioReturn {
    pub epoch: u64,
    pub requires_claim: bool,
}

#[derive(Debug, Clone, Copy)]
pub(crate) struct HidScreenGrant {
    pub ownership: u64,
    pub configuration: u64,
}

/// 一条已解析的 RTSP 消息（请求或应答）。
#[derive(Debug, Clone)]
pub struct RtspMessage {
    /// Local monotonic time when the complete message was parsed, before CSeq dispatch.
    pub received_at: std::time::Instant,
    /// Order on this reader, independent of clock resolution and waiter scheduling.
    pub(crate) response_order: u64,
    /// Ownership and configuration observed when the event reader accepted a HID report.
    pub(crate) hid_screen_grant: Option<HidScreenGrant>,
    /// Sender and grant captured before a main-screen command's ACK.
    pub(crate) screen_reset: Option<crate::screen::keyframe::ScreenReset>,
    /// Local recovery token, delivered only after the release response is written.
    pub(crate) main_audio_return: Option<ReceiverAudioReturn>,
    /// 应答："RTSP/1.0 200 OK"；请求："POST /command RTSP/1.0"。
    pub first_line: String,
    pub headers: HashMap<String, String>,
    pub body: Vec<u8>,
}

impl RtspMessage {
    pub(crate) fn is_empty_server_error(&self) -> bool {
        self.status() == 500 && self.body.is_empty()
    }

    pub fn is_response(&self) -> bool {
        self.first_line.starts_with("RTSP/") || self.first_line.starts_with("HTTP/1.0 ") || self.first_line.starts_with("HTTP/1.1 ")
    }

    fn response_protocol(&self) -> &'static str {
        match self.first_line.split_whitespace().nth(2) {
            Some("HTTP/1.1") => "HTTP/1.1",
            Some("HTTP/1.0") => "HTTP/1.0",
            _ => "RTSP/1.0",
        }
    }

    pub fn status(&self) -> u16 {
        self.first_line
            .split_whitespace()
            .nth(1)
            .and_then(|s| s.parse().ok())
            .unwrap_or(0)
    }

    pub fn cseq(&self) -> Option<i32> {
        self.headers.get("cseq").and_then(|s| s.parse().ok())
    }

}

/// 增量重组：从裸字节流切出完整 RTSP 消息，残余留在 buf。
// Bounds apply to each message, not to a batch of pipelined messages.
const MAX_RTSP_HEADER: usize = 64 * 1024;
const MAX_RTSP_BODY: usize = 16 * 1024 * 1024;
const INBOUND_ACK_QUEUE: usize = 64;
const INBOUND_ACK_BACKLOG_WAIT: Duration = Duration::from_secs(1);

#[cfg(test)]
pub fn parse_rtsp_messages(buf: &mut Vec<u8>) -> Result<Vec<RtspMessage>, String> {
    parse_rtsp_messages_with(buf, |msg, _| msg)
}

fn parse_rtsp_messages_with<T>(buf: &mut Vec<u8>, mut collect: impl FnMut(RtspMessage, &[u8]) -> T) -> Result<Vec<T>, String> {
    let mut messages = Vec::new();
    loop {
        let head_end = match find_head_separator(buf) {
            Some(idx) => idx,
            None if buf.len() > MAX_RTSP_HEADER => return Err("RTSP header too large".into()),
            None => break,
        };
        if head_end > MAX_RTSP_HEADER { return Err("RTSP header too large".into()); }
        let head_text = String::from_utf8_lossy(&buf[..head_end]).to_string();
        let mut lines = head_text.split("\r\n");
        let first_line = lines.next().unwrap_or("").trim().to_string();
        let mut headers: HashMap<String, String> = HashMap::new();
        let mut conflicting_cseq = false;
        for line in lines {
            if let Some((k, v)) = line.split_once(':') {
                let key = k.trim().to_ascii_lowercase();
                let value = v.trim().to_string();
                if key == "content-length" {
                    if let Some(previous) = headers.get(&key) {
                        if previous != &value { return Err("RTSP conflicting Content-Length".into()); }
                    }
                } else if key == "cseq" && headers.get(&key).is_some_and(|previous| previous != &value) {
                    conflicting_cseq = true;
                }
                headers.insert(key, value);
            }
        }
        let content_length = match headers.get("content-length") {
            None => 0,
            Some(value) if !value.is_empty() && value.bytes().all(|b| b.is_ascii_digit()) =>
                value.parse::<usize>().map_err(|_| "RTSP invalid Content-Length")?,
            Some(_) => return Err("RTSP invalid Content-Length".into()),
        };
        if content_length > MAX_RTSP_BODY { return Err("RTSP body too large".into()); }
        let total = head_end.checked_add(4).and_then(|n| n.checked_add(content_length))
            .ok_or("RTSP message length overflow")?;
        if buf.len() < total {
            break;
        }
        let body = buf[head_end + 4..total].to_vec();
        let mut message = RtspMessage {
            received_at: std::time::Instant::now(),
            response_order: 0,
            hid_screen_grant: None, screen_reset: None,
            main_audio_return: None,
            first_line,
            headers,
            body,
        };
        // A late reply with two different CSeq values cannot be attributed to
        // either request. Keep framing and leave both transactions untouched.
        if conflicting_cseq && message.is_response() { message.headers.remove("cseq"); }
        messages.push(collect(message, &buf[..head_end + 4]));
        buf.drain(..total);
    }
    Ok(messages)
}

fn find_head_separator(buf: &[u8]) -> Option<usize> {
    if buf.len() < 4 {
        return None;
    }
    buf.windows(4)
        .position(|w| w == b"\r\n\r\n")
}

/// 控制通道：一条 RTSP 连接 + 可选密文帧 + CSeq 派发 + 入向请求应答。
///
/// - `request()`：串行化写、按 CSeq 登记 oneshot、读线程派发（心跳不会被慢应答饿死）。
/// - 入向请求（车机发来的 POST /command 等）：及时应答，非法 `/command` 回 400、未知命令回 501，
///   `/command` 的 body 经 [RtspChannel::inbound] 交给上层分发。
pub struct RtspChannel {
    pub(crate) call_mute: crate::call_mute::FeedbackTarget,
    pub(crate) nav_recovery_feedback: std::sync::OnceLock<mpsc::Sender<crate::nav_recovery_diagnostics::Event>>,
    pub(crate) focus_transfer: std::sync::OnceLock<crate::receiver_ui::FocusSession>,
    pub(crate) cluster_display: std::sync::OnceLock<Vec<crate::cluster_screen::Display>>,
    pub(crate) navigation_confirmation: Mutex<Option<(u64, crate::modes::NavigationLease)>>,
    unclaimed_hud: Mutex<UnclaimedHudNavigation>,
    trace_id: u64,
    event_trace: Option<Arc<EventTrace>>,
    session_end: Arc<SessionEnd>,
    /// 写半部：必须用 tokio Mutex——写+flush 是 await 点，parking_lot 的 guard
    /// 跨 await 会让 future 非 Send，tokio::spawn 拒收（CI 首编实证）。
    write: Arc<tokio::sync::Mutex<OwnedWriteHalf>>,
    cipher: Arc<Mutex<Option<ControlCipher>>>,
    cseq: Arc<Mutex<i32>>,
    pending: PendingMap,
    hud_replies: HudReplies,
    reader: tokio::task::JoinHandle<()>,
    closed: watch::Sender<bool>,
    pub(crate) nbt_recorded: tokio::sync::Mutex<bool>,
    pub(crate) udp_media: crate::udp_keepalive::MediaActivity,
    pub(crate) buffered_ownership: crate::buffered_ownership::BufferedOwnership,
    pub(crate) audio_unborrow_generation: Arc<AtomicU64>,
    pub(crate) audio_unborrow_wake: tokio::sync::Notify,
    main_audio_return_epoch: Mutex<Option<u64>>,
    pub(crate) buffered_cleanup_pending: AtomicBool,
    pub(crate) realtime_aac_cleanup_pending: AtomicBool,
    pub(crate) realtime_pcm_cleanup_pending: AtomicBool,
    pub(crate) media_allocations: Mutex<crate::airplay::MediaAllocations>,
    pub(crate) main_media_latency_source: std::sync::OnceLock<u64>,
    pub(crate) buffered_commands: tokio::sync::Mutex<()>,
    session_uri: Arc<std::sync::OnceLock<crate::rtsp_uri::SessionUri>>,
    session_header: Arc<SessionHeader>,
    pub(crate) view_areas: SharedViewAreas,
    pub(crate) id9_trace: std::sync::OnceLock<String>,
    idc23_trace: std::sync::OnceLock<Arc<idc23_trace::Queue>>,
    first_screen_cseq: std::sync::OnceLock<i32>,
}

const UNCLAIMED_HUD_GRANT: u64 = 1 << 62;

#[derive(Default)]
struct UnclaimedHudNavigation {
    route: Option<u64>,
    receiver_epoch: u64,
    revision: u64,
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) enum RtspEndCause { EventClosed, ControlClosed, FeedbackFailed, PeerTeardown, PeerTeardownIncomplete }

#[derive(Clone, Copy, Default, PartialEq, Eq)]
enum SessionEndState {
    #[default]
    Live,
    TeardownPending,
    Ended(RtspEndCause),
}

#[derive(Clone, Copy, Default)]
struct SessionEndStatus {
    state: SessionEndState,
    teardown_seen: bool,
    pending_acks: usize,
}

// Each control connection and its event reader share the first end cause.
// Session termination is owned by the Wi-Fi iAP2 generation's end gate.
#[derive(Default)]
struct SessionEnd {
    iap_ingress: Arc<crate::wifi_iap2::Ingress>,
    iap_post_replies: Mutex<VecDeque<IapPostReply>>,
    trace_library: AtomicBool,
    library_posts: Mutex<VecDeque<LibraryPost>>,
    map_suggestion_replies: Mutex<VecDeque<(u64, i32)>>,
    probe_setup_replies: Mutex<VecDeque<(u64, i32)>>,
    cluster_ingress: Arc<crate::cluster_screen::Ingress>,
    aibox_startup: std::sync::OnceLock<()>,
    ccnc_parking: std::sync::OnceLock<()>,
    // SETUP and the first control changeModes can share a TCP read, before
    // the event connection has installed its business reply callback.
    aibox_setup: std::sync::OnceLock<tokio::sync::Notify>,
    pending_mode_changes: Mutex<PendingModeChanges>,
    mode_changes_drained: tokio::sync::Notify,
    control_resource_reply: std::sync::OnceLock<std::sync::Weak<CommandHandler>>,
    modes: std::sync::OnceLock<Arc<Mutex<crate::modes::Modes>>>,
    bmw_audio_diagnostics: std::sync::OnceLock<BmwAudioDiagnostics>,
    ccnc_keep_alive: std::sync::OnceLock<Mutex<CcncKeepAlive>>,
    carwith_startup: std::sync::OnceLock<Arc<CarWithStartup>>,
    uri: Arc<std::sync::OnceLock<crate::rtsp_uri::SessionUri>>,
    session_header: Arc<SessionHeader>,
    status: watch::Sender<SessionEndStatus>,
}

pub(crate) struct CarWithStartup {
    attempt: u64,
    screen: Mutex<CarWithScreen>,
}

#[derive(Default, Clone, Copy)]
struct CarWithScreen {
    round: u64,
    dial: Option<tokio::time::Instant>,
    ready: Option<tokio::time::Instant>,
    connection: Option<u64>,
    opened: Option<tokio::time::Instant>,
    config: Option<tokio::time::Instant>,
    idr: Option<tokio::time::Instant>,
}

impl CarWithStartup {
    pub(crate) fn dial(&self, round: u64, at: tokio::time::Instant) {
        let mut s = self.screen.lock();
        if round <= s.round { return; }
        s.round = round;
        s.dial = Some(at);
        s.ready = None;
        s.config = None;
        s.idr = None;
    }

    pub(crate) fn channels_ready(&self, round: u64, at: tokio::time::Instant) {
        let mut s = self.screen.lock();
        if s.round == round { s.ready.get_or_insert(at); }
    }

    pub(crate) fn installed(&self, connection: u64, opened: tokio::time::Instant) {
        let mut s = self.screen.lock();
        s.connection = Some(connection);
        s.opened = Some(opened);
        s.config = None;
        s.idr = None;
    }

    pub(crate) fn written(&self, connection: u64, idr: bool, at: tokio::time::Instant) {
        let mut screen = self.screen.lock();
        // Round zero is an already-running source attached to a new RTSP session.
        if screen.connection == Some(connection) &&
            (screen.round == 0 || screen.ready.is_some_and(|ready| at >= ready)) {
            let slot = if idr { &mut screen.idr } else { &mut screen.config };
            slot.get_or_insert(at);
        }
    }

    fn snapshot(&self) -> CarWithScreen { *self.screen.lock() }
}

impl CarWithScreen {
    fn summary(&self, end: tokio::time::Instant) -> String {
        let (dial, ready) = (self.dial, self.ready);
        let ms = |a: Option<tokio::time::Instant>, b: Option<tokio::time::Instant>| {
            b.filter(|t| *t <= end).and_then(|t| t.checked_duration_since(a?))
                .map_or_else(|| "none".to_owned(), |d| d.as_millis().to_string())
        };
        format!("round={} streamConnectionID={:?} dial_to_channels_ms={} dial_to_end_ms={} channels_to_end_ms={} screen_open_to_end_ms={} screen_to_config_ms={} screen_to_idr_ms={} idr_to_end_ms={}",
            self.round, self.connection, ms(dial, ready), ms(dial, Some(end)),
            ms(ready, Some(end)), ms(self.opened, Some(end)), ms(self.opened, self.config),
            ms(self.opened, self.idr), ms(self.idr, Some(end)))
    }
}

// Shared by the control and event readers of one RTSP session. Only an
// installed main screen can publish successfully completed writes.
#[derive(Default, Clone, Copy)]
struct CcncKeepAlive {
    connection: Option<u64>,
    opened: Option<tokio::time::Instant>,
    writes: u64,
    first: Option<tokio::time::Instant>,
    last: Option<tokio::time::Instant>,
}

impl CcncKeepAlive {
    fn eof_summary(&self, now: tokio::time::Instant) -> String {
        let elapsed = |at: Option<tokio::time::Instant>| at
            .and_then(|t| now.checked_duration_since(t))
            .map_or_else(|| "none".to_owned(), |d| d.as_millis().to_string());
        format!("streamConnectionID={:?} writes={} first_keepalive_to_eof_ms={} last_keepalive_to_eof_ms={} screen_open_to_eof_ms={}",
            self.connection, self.writes, elapsed(self.first), elapsed(self.last), elapsed(self.opened))
    }
}

struct IapPostReply {
    channel: u64,
    cseq: i32,
    link: u64,
    generation: u64,
}

#[derive(Clone, Copy)]
pub(crate) struct LibraryPostTrace {
    pub link: u64,
    pub generation: u64,
    pub message: u16,
    pub seq: u8,
}

struct LibraryPost {
    channel: u64,
    cseq: i32,
    trace: LibraryPostTrace,
    written: bool,
}

impl LibraryPost {
    fn log(&self, event: &str) {
        let t = self.trace;
        crate::emit_log(&format!("IAP2-LIBRARY: WIFI-IAP#{} generation={} RTSP#{} CSeq={} id=0x{:04x} seq={} {event}",
            t.link, t.generation, self.channel, self.cseq, t.message, t.seq));
    }
}

/// Register before writing so an immediate RTSP response can be matched. A write that
/// never completes is removed on cancellation and cannot later be called a missing reply.
struct LibraryPostWrite<'a> {
    posts: &'a Mutex<VecDeque<LibraryPost>>,
    channel: u64,
    cseq: i32,
    written: bool,
}

impl LibraryPostWrite<'_> {
    fn finish(&mut self) {
        self.written = true;
        let mut posts = self.posts.lock();
        if let Some(post) = posts.iter_mut().find(|p| p.channel == self.channel && p.cseq == self.cseq) {
            post.written = true;
        }
    }
}

impl Drop for LibraryPostWrite<'_> {
    fn drop(&mut self) {
        if !self.written {
            self.posts.lock().retain(|p| p.channel != self.channel || p.cseq != self.cseq);
        }
    }
}

struct BmwAudioDiagnostics {
    control_id: u64,
    lines: mpsc::Sender<String>,
    dropped: Arc<AtomicU64>,
}

impl BmwAudioDiagnostics {
    fn start(control_id: u64) -> Self {
        let (lines, mut pending) = mpsc::channel::<String>(32);
        let dropped = Arc::new(AtomicU64::new(0));
        let overflow = dropped.clone();
        crate::callback_context::spawn(async move {
            while let Some(line) = pending.recv().await {
                let missed = overflow.swap(0, Ordering::Relaxed);
                if missed != 0 {
                    crate::notify_log_listener(&format!("BMW-AUDIO-ROUTE: control=RTSP#{control_id} dropped={missed}"));
                }
                crate::notify_log_listener(&line);
            }
        });
        Self { control_id, lines, dropped }
    }

    fn offer(&self, line: String) {
        if self.lines.try_send(line).is_err() { self.dropped.fetch_add(1, Ordering::Relaxed); }
    }
}

// The two sockets have independent CSeq, writers and encryption counters. Share
// only the business result of overlapping, identical transfers. Screen
// transfers join this queue exclusively for the Zhiduojing profile.
struct ResourceChange {
    resource: Option<crate::bplist::Value>,
    audio: bool,
    audio_untake: bool,
    response: std::sync::OnceLock<(Vec<u8>, Option<ReceiverAudioReturn>)>,
}

#[derive(Default)]
struct PendingModeChanges {
    aibox_screen_seen: bool,
    ccnc_screen_claims: usize,
    all: usize,
    navigation_updates: usize,
    navigation_takes: usize,
    audio: usize,
    last_resource: Option<(bool, std::sync::Weak<ResourceChange>)>,
    resource_queue: VecDeque<std::sync::Weak<ResourceChange>>,
    untake: std::sync::Weak<ResourceChange>,
}

impl PendingModeChanges {
    fn awaiting_reclaim_ack(&self, epoch: u64) -> bool {
        self.untake.upgrade().is_some_and(|change| {
            // The handler may have unlocked Modes before publishing its result.
            change.response.get().is_none_or(|(_, returned)| {
                returned.is_some_and(|r| r.requires_claim && r.epoch == epoch)
            })
        })
    }

    fn register_resource(&mut self, event: bool, resource: Option<crate::bplist::Value>,
        audio: bool, audio_untake: bool) -> Arc<ResourceChange> {
        self.audio += usize::from(audio);
        // Consume at most one mirror. Never collapse a fresh assertion on the
        // same socket, a different borrowID or a Take after an intervening return.
        if let Some((previous, weak)) = self.last_resource.take() {
            if previous != event && resource.is_some() {
                if let Some(change) = weak.upgrade() {
                    if change.resource == resource { return change; }
                }
            }
        }
        let change = Arc::new(ResourceChange { resource, audio, audio_untake, response: Default::default() });
        self.last_resource = Some((event, Arc::downgrade(&change)));
        self.resource_queue.push_back(Arc::downgrade(&change));
        change
    }
}

struct PendingModeChange<'a> {
    session: &'a SessionEnd,
    control_reply: Option<CommandReply>,
    change: Option<Arc<ResourceChange>>,
    navigation: bool,
    takes: bool,
    ccnc_claim: bool,
}

impl Drop for PendingModeChange<'_> {
    fn drop(&mut self) {
        let mut pending = self.session.pending_mode_changes.lock();
        pending.all -= 1;
        pending.ccnc_screen_claims -= usize::from(self.ccnc_claim);
        pending.navigation_updates -= usize::from(self.navigation);
        pending.navigation_takes -= usize::from(self.takes);
        if let Some(change) = self.change.take() {
            pending.audio -= usize::from(change.audio);
            drop(change);
            pending.resource_queue.retain(|entry| entry.strong_count() != 0);
        } else if pending.all != 0 { return; }
        self.session.mode_changes_drained.notify_waiters();
    }
}

struct TeardownAck<'a> {
    session_end: &'a SessionEnd,
    written: bool,
}

impl Drop for TeardownAck<'_> {
    fn drop(&mut self) {
        self.session_end.status.send_modify(|status| {
            status.pending_acks -= 1;
            if status.state == SessionEndState::TeardownPending {
                if self.written {
                    status.state = SessionEndState::Ended(RtspEndCause::PeerTeardown);
                } else if status.pending_acks == 0 {
                    status.state = SessionEndState::Ended(RtspEndCause::PeerTeardownIncomplete);
                }
            }
        });
    }
}

impl SessionEnd {
    // Apply transfers in parser order across both sockets, independently of
    // ACK completion. No queue lock is held through a callback or socket write.
    async fn apply_resource_change(&self, change: &Arc<ResourceChange>,
        apply: impl FnOnce() -> (Vec<u8>, Option<ReceiverAudioReturn>),
    ) -> (Vec<u8>, bool) {
        loop {
            let ready = self.mode_changes_drained.notified();
            if change.response.get().is_some() || self.pending_mode_changes.lock()
                .resource_queue.front().is_some_and(|entry| entry.as_ptr() == Arc::as_ptr(change)) {
                break;
            }
            ready.await;
        }
        let mut mirrored = true;
        let (body, _) = change.response.get_or_init(|| {
            mirrored = false;
            if change.audio_untake {
                self.pending_mode_changes.lock().untake = Arc::downgrade(change);
            }
            apply()
        });
        if !mirrored {
            self.pending_mode_changes.lock().resource_queue.pop_front();
            self.mode_changes_drained.notify_waiters();
        }
        (body.clone(), mirrored)
    }

    fn mode_snapshot(&self, body: &[u8], reply: bool) -> Option<ModeSnapshot<'_>> {
        let modes = self.modes.get()?;
        let value = crate::bplist::parse(body).ok()?;
        if !reply && value.get("type").and_then(crate::bplist::Value::as_str) != Some("modesChanged") { return None; }
        let apps = value.get("params")?.get("appStates")?.as_array()?;
        // An explicit turn-by-turn declaration has its own checked first write.
        if !apps.iter().any(|app| matches!(app.get("appStateID").and_then(crate::bplist::Value::as_int), Some(1 | 2))) {
            return None;
        }
        Some(ModeSnapshot { modes, native_pending: &self.pending_mode_changes, proposed: Some(value), native_reply: false, startup_claim: None,
            claim_epoch: (!reply).then(|| modes.lock().call_audio_epochs().1) })
    }

    fn register_mode_change(&self, command: &crate::bplist::Value, event: bool) -> Option<PendingModeChange<'_>> {
        let kind = command.get("type")?.as_str()?;
        // #585: requestUI can still be queued for dispatch after its empty
        // wire ACK. Fence only the optional AIBox announcement at ingress.
        if kind == "requestUI" && self.aibox_startup.get().is_some() {
            self.pending_mode_changes.lock().aibox_screen_seen = true;
        }
        let ccnc = self.ccnc_parking.get().is_some();
        // ccNC also reports the receiver as current owner via an event
        // snapshot. Leave its normal empty acknowledgement and audio path alone.
        if ccnc && event && kind == "modesChanged" {
            let rows = command.get("params")?.get("resources")?.as_array()?;
            if !rows.iter().take(8).any(|r| r.get("resourceID").and_then(|v| v.as_int()) == Some(1)
                && matches!(r.get("entity").and_then(|v| v.as_int()), Some(0 | 2))) { return None; }
            let mut pending = self.pending_mode_changes.lock();
            pending.all += 1;
            pending.ccnc_screen_claims += 1;
            return Some(PendingModeChange { session: self, control_reply: None, change: None,
                navigation: false, takes: false, ccnc_claim: true });
        }
        if kind != "changeModes" { return None; }
        let params = command.get("params")?;
        let apps = params.get("appStates").and_then(|v| v.as_array()).map(Vec::as_slice).unwrap_or_default();
        let resources = params.get("resources").and_then(|v| v.as_array());
        if apps.is_empty() && resources.is_none_or(Vec::is_empty) { return None; }
        // All nonempty changes can invalidate a full navigation snapshot. Keep the
        // existing HUD and native navigation gates specific to event appStateID 3.
        let mut states = apps.iter().filter_map(|app| {
            (app.get("appStateID")?.as_int()? == 3).then_some(app.get("state")?.as_bool()?)
        });
        let standalone = control_audio_change(command);
        let aibox_screen = self.aibox_startup.get().is_some() && control_screen_change(command);
        let screen = aibox_screen || ccnc && control_ccnc_screen_change(command);
        let control_reply = if !event && (standalone || screen) {
            self.control_resource_reply.get().and_then(std::sync::Weak::upgrade)
        } else { None };
        let routed = event || control_reply.is_some() || (screen && self.aibox_setup.get().is_some());
        let first = if routed && apps.len() <= 8 { states.next() } else { None };
        let navigation = first.is_some();
        let takes = first.is_some_and(|active| active || states.any(|state| state));
        let mut pending = self.pending_mode_changes.lock();
        if aibox_screen && routed {
            pending.aibox_screen_seen = true;
        }
        // Fence the timer at parse time, including a Borrow queued behind a
        // slow ACK. An Unborrow, audio transfer or app change alone is not a claim.
        let ccnc_claim = ccnc && routed && resources.is_some_and(|rows| rows.iter().take(8).any(|r|
            r.get("resourceID").and_then(|v| v.as_int()) == Some(1) &&
            matches!(r.get("transferType").and_then(|v| v.as_int()), Some(1 | 3))));
        pending.ccnc_screen_claims += usize::from(ccnc_claim);
        pending.all += 1;
        pending.navigation_updates += usize::from(navigation);
        pending.navigation_takes += usize::from(takes);
        let change = resources.filter(|_| routed).and_then(|entries| {
            let is_audio = |r: &crate::bplist::Value| r.get("resourceID").and_then(|v| v.as_int()) == Some(2);
            let audio = entries.iter().take(8).any(is_audio);
            // Mixed ccNC events still separate two otherwise identical holds
            // on opposite sockets. Order them without treating them as mirrors.
            if !screen && !audio && !(ccnc && event && control_screen_change(command)) { return None; }
            let audio_untake = (standalone || screen) && entries.iter().take(8)
                .any(|r| is_audio(r) && r.get("transferType").and_then(|v| v.as_int()) == Some(2));
            // Preserve a combined command atomically. Never identify it by a
            // single row and accidentally swallow another borrowID or app state.
            let resource = if standalone || (screen && entries.len() == 1 && apps.is_empty() &&
                params.get("appStates").is_none_or(|v| v.as_array().is_some())) {
                let mut value = entries[0].clone();
                if let crate::bplist::Value::Dict(fields) = &mut value {
                    fields.sort_by(|(a, _), (b, _)| a.as_str().cmp(&b.as_str()));
                }
                Some(value)
            } else { screen.then(|| params.clone()) };
            Some(pending.register_resource(event, resource, audio, audio_untake))
        });
        Some(PendingModeChange { session: self, control_reply, change, navigation, takes, ccnc_claim })
    }

    fn matches_teardown(&self, msg: &RtspMessage) -> bool {
        let Some(request) = msg.first_line.strip_prefix("TEARDOWN ") else { return false; };
        // A stream list (even an empty one) is distinct from our zero-body session TEARDOWN.
        if !msg.body.is_empty() || !msg.cseq().is_some_and(|cseq| cseq >= 0) { return false; }
        let mut line = request.split_ascii_whitespace();
        let (Some(target), Some("RTSP/1.0"), None) = (line.next(), line.next(), line.next()) else { return false; };
        let Some(uri) = self.uri.get() else { return false; };
        if target != "/" && uri.as_str() != target { return false; }
        if let Some(raw) = msg.headers.get("session") {
            let received = raw.split(';').next().unwrap_or("").trim();
            return self.session_header.state.lock().id.as_deref() == Some(received);
        }
        true
    }

    fn begin_teardown(&self) -> TeardownAck<'_> {
        self.status.send_modify(|status| {
            if status.state == SessionEndState::Live { status.state = SessionEndState::TeardownPending; }
            status.teardown_seen = true;
            status.pending_acks += 1;
        });
        TeardownAck { session_end: self, written: false }
    }

    fn record_end(&self, cause: RtspEndCause) {
        self.transition(SessionEndState::Live, SessionEndState::Ended(cause));
    }

    fn finish_teardown(&self, cause: RtspEndCause) {
        self.transition(SessionEndState::TeardownPending, SessionEndState::Ended(cause));
    }

    fn transition(&self, previous: SessionEndState, next: SessionEndState) {
        self.status.send_if_modified(|status| {
            if status.state != previous { return false; }
            status.state = next;
            true
        });
    }
}

struct ModeSnapshot<'a> {
    modes: &'a Mutex<crate::modes::Modes>,
    startup_claim: Option<&'static str>,
    native_pending: &'a Mutex<PendingModeChanges>,
    // Claims and business replies carry a specific transition. Only unsolicited
    // state feedback describes the live owners at the first socket write.
    proposed: Option<crate::bplist::Value>,
    claim_epoch: Option<u64>,
    native_reply: bool,
}

impl ModeSnapshot<'_> {
    fn encoded(&self, modes: &crate::modes::Modes, pending: &PendingModeChanges) -> Vec<u8> {
        use crate::bplist::Value;
        fn get_mut<'a>(value: &'a mut Value, key: &str) -> Option<&'a mut Value> {
            let Value::Dict(fields) = value else { return None; };
            fields.iter_mut().find(|(name, _)| name.as_str() == Some(key)).map(|(_, value)| value)
        }
        let mut value = self.proposed.clone().unwrap_or_else(|| modes.declaration_value());
        // Even an unrelated event ACK includes both resources. Until the
        // permanent Untake is on the wire it can only report the free slot.
        if pending.awaiting_reclaim_ack(modes.call_audio_epochs().1) {
            if let Some(Value::Array(rows)) = get_mut(&mut value, "params").and_then(|p| get_mut(p, "resources")) {
                for row in rows {
                    if row.get("resourceID").and_then(Value::as_int) == Some(2)
                        && row.get("entity").and_then(Value::as_int) == Some(1) {
                        for key in ["entity", "permanentEntity"] {
                            if let Some(field) = get_mut(row, key) { *field = Value::int(0); }
                        }
                    }
                }
            }
        }
        if self.native_reply { return crate::bplist::encode(&value); }
        // An audio proposal may have waited for the writer through a camera
        // borrow or return. Keep its proposed audio, but report the live screen
        // under the same modes lock as the first write. Live screen requests
        // (including ccNC startup) have no precomputed proposal.
        if self.proposed.is_some() {
            if let Some((entity, permanent)) = modes.ccnc_screen_owners() {
                if let Some(Value::Array(rows)) = get_mut(&mut value, "params").and_then(|p| get_mut(p, "resources")) {
                    for row in rows {
                        if row.get("resourceID").and_then(Value::as_int) != Some(1) { continue; }
                        if let Some(field) = get_mut(row, "entity") { *field = Value::int(entity); }
                        if let Some(field) = get_mut(row, "permanentEntity") { *field = Value::int(permanent); }
                    }
                }
            }
        }
        let navigation = modes.wire_navigation(pending.navigation_updates != 0);
        if let Some(Value::Array(apps)) = get_mut(&mut value, "params").and_then(|params| get_mut(params, "appStates")) {
            apps.retain_mut(|app| {
                if app.get("appStateID").and_then(Value::as_int) != Some(3) { return true; }
                if let (Some(navigation), Some(entity)) = (navigation, get_mut(app, "entity")) {
                    *entity = Value::int(navigation);
                    true
                } else { false }
            });
        }
        crate::bplist::encode(&value)
    }

    async fn write_prefix<T>(&self, writer: &OwnedWriteHalf, cipher: &SharedCipher,
        condition: Option<ModeWriteCondition<'_>>, encode: impl Fn(&[u8]) -> (Vec<u8>, T),
    ) -> io::Result<Option<(usize, Vec<u8>, Option<u64>, Vec<u8>, T)>> {
        let optional = self.proposed.is_none() && condition.is_some();
        loop {
            if !optional { writer.writable().await?; }
            let mut modes = self.modes.lock();
            if condition.is_some_and(|is_current| !is_current(&modes)) { return Ok(None); }
            let native_pending = self.native_pending.lock();
            // An Untake reply still owes the receiver entity=0 before we may
            // advertise the reclaimed resource. Release the writer for that ACK.
            if self.proposed.is_none() && native_pending.all != 0 { return Ok(None); }
            if optional && native_pending.aibox_screen_seen { return Ok(None); }
            if self.claim_epoch.is_some_and(|epoch| native_pending.audio != 0 || modes.call_audio_epochs().1 != epoch) {
                return Ok(None);
            }
            // A queued Take must not change the permanent owner observed by a
            // parking Borrow. Recheck eligibility on every writable wakeup.
            let claim = self.startup_claim.and_then(|_| {
                let mut next = modes.clone();
                next.claim_startup_500().then_some(next)
            });
            let body = self.encoded(claim.as_ref().unwrap_or(&modes), &native_pending);
            let (plaintext, metadata) = encode(&body);
            let (wire, counter) = preview_wire(cipher, plaintext);
            match writer.try_write(&wire) {
                Ok(0) => return Err(io::ErrorKind::WriteZero.into()),
                Ok(written) => {
                    if let Some(reason) = self.startup_claim {
                        let claimed = claim.is_some();
                        if let Some(next) = claim { *modes = next; }
                        let state = modes.diagnostics();
                        drop(native_pending);
                        drop(modes);
                        crate::emit_log(&format!("MODES: startup reason={reason} takeConstraint=500 priority=500 claimed={claimed} {state}"));
                    }
                    return Ok(Some((written, wire, counter, body, metadata)));
                }
                Err(error) if error.kind() == io::ErrorKind::WouldBlock => {
                    if optional { return Ok(None); }
                    continue;
                }
                Err(error) => return Err(error),
            }
        }
    }
}

fn preview_wire(cipher: &SharedCipher, plaintext: Vec<u8>) -> (Vec<u8>, Option<u64>) {
    match cipher.lock().as_ref() {
        Some(cipher) => {
            let (wire, counter) = cipher.preview_encrypt(&plaintext);
            (wire, Some(counter))
        }
        None => (plaintext, None),
    }
}

#[derive(Clone, Copy, PartialEq)]
pub(crate) enum FeedbackFailure { Timeout, Rejected, EmptyServerError }

#[derive(Clone, Copy, PartialEq)]
pub(crate) enum InstrumentSetupKind { Probe, Selected, SelectedWithGrace }

enum RequestPurpose<'a> {
    Ordinary, SessionSetup, NbtTunnel, FeedbackRetry(FeedbackFailure), BluetoothHandoff,
    ModeFeedback(&'a Mutex<crate::modes::Modes>, Option<&'static str>, Option<ModeWriteCondition<'a>>),
    AudiMib3Release,
    InstrumentSetup(InstrumentSetupKind, &'a DeferredReply, ReplyCancellation<'a>), NavigationDuck(&'a DeferredReply),
    Metrics, RealtimeFlush, BoxHid(&'a DeferredReply), CheckedModes(ModeWriteCondition<'a>),
}

type ModeWriteCondition<'a> = &'a (dyn Fn(&crate::modes::Modes) -> bool + Sync);
type ReplyCancellation<'a> = Pin<&'a mut (dyn Future<Output = ()> + Send)>;

impl RtspEndCause {
    fn detail(self) -> &'static str {
        match self {
            Self::EventClosed => "事件通道关闭",
            Self::ControlClosed => "控制通道关闭",
            Self::FeedbackFailed => "控制保活失败",
            Self::PeerTeardown => "车机主动结束",
            Self::PeerTeardownIncomplete => "车机请求结束，应答未完成",
        }
    }
}

#[derive(Default)]
struct SessionHeaderState {
    id: Option<String>,
    // Ordinary transactions already have pending waiters. Remember recent asynchronous
    // writes too, so an unrelated or expired CSeq cannot replace the current identifier.
    async_cseqs: VecDeque<i32>,
}

#[derive(Default)]
struct SessionHeader {
    state: Mutex<SessionHeaderState>,
    mbux: AtomicBool,
}

impl SessionHeader {
    fn observe_response(&self, msg: &RtspMessage, cseq: i32, pending: Option<&PendingReply>, trace_id: u64) {
        // Data-stream acceptance is checked by the tunnel owner after this
        // reader delivers the reply. It cannot rename the live media session.
        if pending.is_some_and(|reply| reply.isolated_session) { return; }
        let mbux = self.mbux.load(Ordering::Relaxed);
        if !mbux && !pending.is_some_and(|reply| reply.is_setup) { return; }

        let mut state = self.state.lock();
        let async_reply = state.async_cseqs.iter().position(|&seq| seq == cseq)
            .and_then(|pos| state.async_cseqs.remove(pos));
        let Some(raw) = msg.headers.get("session") else { return; };
        let id = raw.split(';').next().unwrap_or("").trim();
        let accepted = (pending.is_some() || async_reply.is_some()) && (200..300).contains(&msg.status())
            && !id.is_empty() && id.bytes().all(|b| b.is_ascii_graphic());
        let changed = accepted && state.id.as_deref() != Some(id);
        if changed { state.id = Some(id.to_owned()); }
        drop(state);

        let queue = pending.and_then(|reply| reply.idc23_queue.as_deref());
        if mbux {
            RtspChannel::request_log(queue, format!("MBUX-SESSION RTSP#{trace_id} CSeq={cseq} status={} RX Session={:?} retained={accepted}",
                msg.status(), raw.chars().take(256).collect::<String>()));
        } else if changed {
            RtspChannel::request_log(queue, format!("RTSP-SESSION RTSP#{trace_id} CSeq={cseq} SETUP status={} carry=enabled", msg.status()));
        }
    }
}

type HudReplies = Arc<Mutex<VecDeque<(i32, HudPostTrace)>>>;

#[derive(Clone, Copy)]
pub(crate) struct HudPostTrace {
    pub link_id: u64,
    pub message_id: u16,
    pub seq: u8,
    pub serial: u64,
}

impl std::fmt::Display for HudPostTrace {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "WIFI-IAP#{} id=0x{:04x} seq={} hud_serial={}",
            self.link_id, self.message_id, self.seq, self.serial)
    }
}
type SharedViewAreas = Arc<std::sync::OnceLock<crate::display_layout::ViewAreas>>;

// The caller may hold its authorization lock around the single nonblocking write attempt.
pub(crate) type CheckedWrite<'a> = &'a (dyn Fn(&mut dyn FnMut() -> io::Result<usize>) -> Option<io::Result<usize>> + Sync);

pub(crate) async fn checked_prefix(w: &OwnedWriteHalf, wire: &[u8], check: CheckedWrite<'_>) -> io::Result<Option<usize>> {
    loop {
        let mut attempted = false;
        match check(&mut || { attempted = true; w.try_write(wire) }) {
            None => return Ok(None),
            Some(Ok(0)) => return Err(io::ErrorKind::WriteZero.into()),
            Some(Err(error)) if !attempted && error.kind() == io::ErrorKind::ResourceBusy => {
                // The instrument ownership lock is busy, not the socket. Yield to the
                // RTSP readers and recheck within the caller's existing write deadline.
                tokio::time::sleep(Duration::from_millis(1)).await;
            }
            Some(Err(error)) if error.kind() == io::ErrorKind::WouldBlock => {
                // Recheck authorization even if a stalled socket never becomes writable.
                tokio::select! {
                    readiness = w.writable() => readiness?,
                    _ = tokio::time::sleep(Duration::from_millis(20)) => {},
                }
            }
            Some(result) => return result.map(Some),
        }
    }
}

#[derive(Debug)]
pub(crate) enum RequestError {
    Withdrawn,
    ReplyDeferred,
    ReplyTimeout(String),
    Rejected(String),
    Other(String),
}

impl From<String> for RequestError {
    fn from(detail: String) -> Self { Self::Other(detail) }
}

impl std::fmt::Display for RequestError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Withdrawn => f.write_str("RTSP request withdrawn before write"),
            Self::ReplyDeferred => f.write_str("RTSP SETUP reply deferred after write"),
            Self::ReplyTimeout(detail) | Self::Rejected(detail) | Self::Other(detail) => f.write_str(detail),
        }
    }
}

// Removal is also required when a request future is cancelled by its caller. A partially
// written encrypted transaction cannot be resumed: its cipher counter has already advanced.
struct TransactionGuard<'a> {
    channel: &'a RtspChannel, cseq: i32, writing: bool, retain_reply: bool, map_suggestion: bool, iap_post: bool,
    unwritten_probe: bool,
}
impl Drop for TransactionGuard<'_> {
    fn drop(&mut self) {
        if !self.retain_reply { self.channel.pending.lock().remove(&self.cseq); }
        if self.map_suggestion && !self.retain_reply {
            let key = (self.channel.trace_id, self.cseq);
            self.channel.session_end.map_suggestion_replies.lock().retain(|entry| *entry != key);
        }
        if self.iap_post && !self.retain_reply {
            self.channel.session_end.iap_post_replies.lock()
                .retain(|post| post.channel != self.channel.trace_id || post.cseq != self.cseq);
        }
        if self.unwritten_probe {
            let key = (self.channel.trace_id, self.cseq);
            self.channel.session_end.probe_setup_replies.lock().retain(|entry| *entry != key);
        }
        if self.writing {
            self.channel.record_close("local_write_cancelled");
            self.channel.close();
        }
    }
}

type ReplyReceiver = oneshot::Receiver<(RtspMessage, Option<Vec<u8>>)>;

/// Dropping the allocation's reply handle removes its original CSeq.
pub(crate) struct DeferredReply {
    pending: PendingMap,
    reply: Mutex<Option<(i32, ReplyReceiver)>>,
}

impl DeferredReply {
    pub(crate) fn take_reply(&self) -> Option<RtspMessage> {
        self.reply.lock().as_mut()?.1.try_recv().ok().map(|(message, _)| message)
    }

    pub(crate) async fn wait_for_reply(&self) -> Option<RtspMessage> {
        poll_fn(|cx| {
            let mut reply = self.reply.lock();
            let Some((_, reply)) = reply.as_mut() else { return Poll::Ready(None); };
            Pin::new(reply).poll(cx).map(|result| result.ok().map(|(message, _)| message))
        }).await
    }

    pub(crate) fn pending(&self) -> bool { self.reply.lock().is_some() }
}

impl Drop for DeferredReply {
    fn drop(&mut self) {
        if let Some((cseq, _)) = self.reply.get_mut().take() { self.pending.lock().remove(&cseq); }
    }
}

impl RtspChannel {
    pub(crate) fn bind_modes(&self, modes: Arc<Mutex<crate::modes::Modes>>) {
        let _ = self.session_end.modes.set(modes);
    }
    pub(crate) fn bound_modes(&self) -> Option<&Arc<Mutex<crate::modes::Modes>>> {
        self.session_end.modes.get()
    }
    pub(crate) fn watch_aibox_startup(&self) {
        let _ = self.session_end.aibox_startup.set(());
    }
    pub(crate) fn watch_ccnc_parking(&self) {
        let _ = self.session_end.ccnc_parking.set(());
    }

    pub(crate) fn without_pending_ccnc_claim<T>(&self, run: impl FnOnce() -> T) -> Option<T> {
        let pending = self.session_end.pending_mode_changes.lock();
        (pending.ccnc_screen_claims == 0).then(run)
    }

    #[cfg(test)]
    pub(crate) fn queue_ccnc_claim_for_test(&self, command: &crate::bplist::Value) -> impl Drop + '_ {
        self.session_end.register_mode_change(command, true).unwrap()
    }
    pub(crate) fn aibox_screen_seen(&self) -> bool {
        self.session_end.pending_mode_changes.lock().aibox_screen_seen
    }
    pub(crate) fn enable_bmw_audio_diagnostics(&self) {
        self.session_end.bmw_audio_diagnostics.get_or_init(|| BmwAudioDiagnostics::start(self.trace_id));
    }

    pub(crate) fn enable_ccnc_keep_alive_diagnostics(&self) {
        self.session_end.ccnc_keep_alive.get_or_init(Default::default);
    }

    pub(crate) fn enable_carwith_startup(&self, source: Arc<crate::carlife::DiagnosticPhase>) {
        let trace = Arc::new(CarWithStartup { attempt: source.source_attempt, screen: Default::default() });
        let mut slot = source.startup.lock();
        if self.session_end.carwith_startup.set(trace.clone()).is_ok() {
            *slot = Arc::downgrade(&trace);
        }
    }

    pub(crate) fn carwith_startup(&self) -> Option<Arc<CarWithStartup>> {
        self.session_end.carwith_startup.get().cloned()
    }

    pub(crate) fn main_screen_installed(&self, connection: u64, opened: tokio::time::Instant) {
        if let Some(trace) = self.session_end.ccnc_keep_alive.get() {
            *trace.lock() = CcncKeepAlive { connection: Some(connection), opened: Some(opened), ..Default::default() };
        }
    }

    pub(crate) fn main_keep_alive_written(&self, connection: u64, at: tokio::time::Instant) {
        if let Some(trace) = self.session_end.ccnc_keep_alive.get() {
            let mut t = trace.lock();
            if t.connection != Some(connection) { return; }
            t.first.get_or_insert(at);
            t.last = Some(at);
            t.writes += 1;
        }
    }

    pub(crate) fn bmw_audio_diagnostics_enabled(&self) -> bool {
        self.session_end.bmw_audio_diagnostics.get().is_some()
    }
    pub(crate) fn confirmed_navigation(&self, route: u64) -> bool {
        self.with_confirmed_navigation(route, || ()).is_some()
    }
    pub(crate) fn with_confirmed_navigation<T>(&self, route: u64, write: impl FnOnce() -> T) -> Option<T> {
        self.with_navigation_grant(route, None, |_| write())
    }
    pub(crate) fn with_navigation_grant<T>(&self, route: u64, grant: Option<u64>, write: impl FnOnce(u64) -> T) -> Option<T> {
        self.with_navigation_write(route, grant, false, write)
    }
    fn with_navigation_write<T>(&self, route: u64, grant: Option<u64>, allow_unclaimed_hud: bool,
        write: impl FnOnce(u64) -> T) -> Option<T> {
        if !self.session_is_live() { return None; }
        // A HUD writer may hold the navigation source stamp while checking this lease.
        let modes = self.session_end.modes.get()?.try_lock()?;
        self.with_navigation_owner(&modes, route, grant, allow_unclaimed_hud, |token|
            self.without_pending_native_navigation_take(|| self.while_session_live(|| write(token))).flatten()
        ).flatten()
    }

    fn with_navigation_owner<T>(&self, modes: &crate::modes::Modes, route: u64, grant: Option<u64>,
        allow_unclaimed_hud: bool, write: impl FnOnce(u64) -> T) -> Option<T> {
        if allow_unclaimed_hud && grant.is_none_or(|id| id & UNCLAIMED_HUD_GRANT != 0) {
            let state = self.unclaimed_hud.lock();
            if state.route == Some(route) && state.receiver_epoch == modes.navigation_receiver_epoch() &&
                modes.navigation_audio().is_some() {
                let token = UNCLAIMED_HUD_GRANT | (state.revision & (UNCLAIMED_HUD_GRANT - 1));
                if grant.is_some_and(|id| id != token) { return None; }
                // Native navigation still has priority. This token does not confirm app-state ownership.
                return Some(write(token));
            }
        }
        let confirmed = self.navigation_confirmation.lock();
        let (generation, lease) = confirmed.as_ref()?;
        if *generation != route || !lease.valid(modes) || modes.wire_navigation(false) != Some(1) ||
            grant.is_some_and(|id| id != lease.generation()) {
            return None;
        }
        Some(write(lease.generation()))
    }

    pub(crate) fn with_instrument_navigation<T>(&self, modes: &crate::modes::Modes, route: Option<u64>,
        write: impl FnOnce(bool) -> T) -> Option<T> {
        match route {
            Some(route) => {
                // Keep the confirmation stable through the checked first write. HUD eligibility
                // alone allows a suggestion, but does not count as a navigation mode reply.
                let unclaimed = self.unclaimed_hud.lock();
                let confirmation = self.navigation_confirmation.lock();
                let confirmed = confirmation.as_ref().is_some_and(|(generation, lease)|
                    *generation == route && lease.valid(modes) && modes.wire_navigation(false) == Some(1));
                let can_use_unclaimed = unclaimed.route == Some(route)
                    && unclaimed.receiver_epoch == modes.navigation_receiver_epoch() && modes.navigation_audio().is_some();
                if !confirmed && !can_use_unclaimed { return None; }
                self.without_pending_native_navigation(|| write(confirmed))
            }
            None if modes.wire_navigation(false) == Some(0) => self.without_pending_native_navigation(|| write(false)),
            None => None,
        }
    }
    pub(crate) fn set_unclaimed_hud_route(&self, route: Option<u64>, receiver_epoch: u64) {
        let mut state = self.unclaimed_hud.lock();
        if (state.route, state.receiver_epoch) != (route, receiver_epoch) {
            state.route = route;
            state.receiver_epoch = receiver_epoch;
            state.revision = state.revision.wrapping_add(1);
        }
    }
    pub(crate) fn with_hud_lane_grant<T>(&self, route: u64, grant: Option<u64>, write: impl FnOnce(u64) -> T) -> Option<T> {
        self.with_navigation_write(route, grant, true, write)
    }
    pub(crate) fn carry_navigation_confirmation(&self, route: u64, modes: &crate::modes::Modes) -> bool {
        let mut confirmed = self.navigation_confirmation.lock();
        let Some((generation, lease)) = confirmed.as_mut() else { return false; };
        if !lease.valid(modes) || modes.wire_navigation(false) != Some(1) { return false; }
        self.without_pending_native_navigation_take(|| *generation = route).is_some()
    }
    pub(crate) fn session_is_live(&self) -> bool {
        !self.is_closed() && self.session_end.status.borrow().state == SessionEndState::Live
    }

    pub(crate) fn while_session_live<T>(&self, run: impl FnOnce() -> T) -> Option<T> {
        let closed = self.closed.borrow();
        let status = self.session_end.status.borrow();
        (!*closed && status.state == SessionEndState::Live && !self.reader.is_finished()).then(run)
    }

    pub(crate) fn while_event_open<T>(&self, run: impl FnOnce() -> T) -> Option<T> {
        let trace = self.event_trace.as_ref()?;
        let closed = trace.closed.lock();
        (!*closed).then(run)
    }

    pub(crate) fn without_pending_mode_change<T>(&self, run: impl FnOnce() -> T) -> Option<T> {
        let pending = self.session_end.pending_mode_changes.lock();
        if pending.all == 0 { Some(run()) } else { None }
    }

    pub(crate) fn without_pending_native_navigation<T>(&self, run: impl FnOnce() -> T) -> Option<T> {
        let pending = self.session_end.pending_mode_changes.lock();
        if pending.navigation_updates == 0 { Some(run()) } else { None }
    }

    pub(crate) fn without_pending_native_navigation_take<T>(&self, run: impl FnOnce() -> T) -> Option<T> {
        let pending = self.session_end.pending_mode_changes.lock();
        if pending.navigation_takes == 0 { Some(run()) } else { None }
    }

    pub(crate) fn end_detail(&self, fallback: RtspEndCause) -> &'static str {
        match self.session_end.status.borrow().state {
            SessionEndState::Ended(cause) => cause.detail(),
            _ => fallback.detail(),
        }
    }

    pub(crate) fn record_feedback_failure(&self) {
        self.session_end.record_end(RtspEndCause::FeedbackFailed);
    }

    pub(crate) fn peer_teardown_pending(&self) -> bool {
        let status = self.session_end.status.borrow();
        status.state == SessionEndState::TeardownPending || status.pending_acks != 0
    }

    pub(crate) async fn wait_for_peer_teardown(&self) -> RtspEndCause {
        let mut end = self.session_end.status.subscribe();
        let _ = end.wait_for(|status| status.teardown_seen).await;
        // Both sockets can have a valid request even after the first end cause is known.
        let finished = |status: &SessionEndStatus| status.pending_acks == 0 &&
            status.state != SessionEndState::TeardownPending;
        if tokio::time::timeout(Duration::from_secs(2), end.wait_for(finished)).await.is_err() {
            self.session_end.finish_teardown(RtspEndCause::PeerTeardownIncomplete);
        }
        let state = end.borrow().state;
        match state {
            SessionEndState::Ended(cause) => cause,
            _ => RtspEndCause::PeerTeardownIncomplete,
        }
    }

    pub(crate) async fn wait_for_control_close(&self) {
        if !self.is_closed() {
            let _ = self.closed.subscribe().wait_for(|closed| *closed).await;
        }
    }

    pub(crate) async fn wait_for_session_end(&self) {
        let mut status = self.session_end.status.subscribe();
        tokio::select! {
            _ = self.wait_for_control_close() => (),
            _ = status.wait_for(|status| status.state != SessionEndState::Live) => (),
        }
    }

    #[cfg(test)]
    pub(crate) fn spawn_event(&self, read: OwnedReadHalf, write: OwnedWriteHalf,
        reply: Option<CommandReply>, observer: EventObserver,
    ) -> (Arc<Self>, mpsc::UnboundedReceiver<RtspMessage>) {
        self.spawn_event_with_cipher(read, write, None, reply, observer)
    }

    pub(crate) fn spawn_event_with_cipher(&self, read: OwnedReadHalf, write: OwnedWriteHalf,
        cipher: Option<ControlCipher>, reply: Option<CommandReply>, observer: EventObserver,
    ) -> (Arc<Self>, mpsc::UnboundedReceiver<RtspMessage>) {
        if let Some(reply) = &reply {
            let _ = self.session_end.control_resource_reply.set(Arc::downgrade(reply));
            if let Some(ready) = self.session_end.aibox_setup.get() { ready.notify_one(); }
        }
        Self::spawn_with_reply(read, write, cipher, reply, self.view_areas.clone(),
            Some((observer, self.session_end.clone())))
    }

    pub(crate) fn iap_ingress(&self) -> Arc<crate::wifi_iap2::Ingress> {
        self.session_end.iap_ingress.clone()
    }

    pub(crate) fn cluster_ingress(&self) -> Arc<crate::cluster_screen::Ingress> {
        self.session_end.cluster_ingress.clone()
    }

    pub async fn local_addr(&self) -> std::io::Result<std::net::SocketAddr> {
        self.write.lock().await.local_addr()
    }

    /// 建立通道：返回共享句柄 + 入向请求接收器（车机 POST 来的 /command 等；
    /// reader 自动应答并仅分发合法命令，上层只需消费消息体）。
    pub fn spawn(
        read: OwnedReadHalf,
        write: OwnedWriteHalf,
        cipher: Option<ControlCipher>,
    ) -> (Arc<Self>, mpsc::UnboundedReceiver<RtspMessage>) {
        Self::spawn_with_reply(read, write, cipher, None, Default::default(), None)
    }

    fn spawn_with_reply(
        read: OwnedReadHalf, write: OwnedWriteHalf, cipher: Option<ControlCipher>,
        reply: Option<CommandReply>, view_areas: SharedViewAreas,
        event: Option<(EventObserver, Arc<SessionEnd>)>,
    ) -> (Arc<Self>, mpsc::UnboundedReceiver<RtspMessage>) {
        let write = Arc::new(tokio::sync::Mutex::new(write));
        let cipher = Arc::new(Mutex::new(cipher));
        let cseq = Arc::new(Mutex::new(0));
        let pending = Arc::new(Mutex::new(HashMap::new()));
        let hud_replies: HudReplies = Arc::default();
        let (inbound_tx, inbound) = mpsc::unbounded_channel();
        let trace_id = CHANNEL_IDS.fetch_add(1, Ordering::Relaxed);
        let session_uri = Arc::<std::sync::OnceLock<crate::rtsp_uri::SessionUri>>::default();
        let session_header = Arc::new(SessionHeader::default());
        let session_end = event.as_ref().map(|(_, end)| end.clone())
            .unwrap_or_else(|| Arc::new(SessionEnd {
                uri: session_uri.clone(), session_header: session_header.clone(), ..Default::default()
            }));
        let event_trace = event.map(|(observe, _)| {
            observe(trace_id, "open");
            Arc::new(EventTrace { id: trace_id, observe, closed: Mutex::new(false) })
        });

        let closed = watch::Sender::new(false);
        let read = reader_loop(
            read,
            write.clone(),
            cipher.clone(),
            pending.clone(),
            hud_replies.clone(),
            inbound_tx,
            trace_id,
            reply,
            session_header.clone(),
            view_areas.clone(),
            event_trace.clone(),
            session_end.clone(),
        );
        let reader_closed = closed.clone();
        let reader = crate::callback_context::spawn(async move {
            read.await;
            reader_closed.send_replace(true);
        });

        let this = Arc::new(Self {
            nav_recovery_feedback: Default::default(),
            call_mute: Default::default(),
            trace_id,
            event_trace,
            session_end,
            write,
            cipher,
            cseq,
            pending,
            hud_replies,
            reader,
            closed,
            nbt_recorded: tokio::sync::Mutex::new(false),
            udp_media: Default::default(),
            buffered_ownership: Default::default(),
            audio_unborrow_generation: Default::default(),
            audio_unborrow_wake: Default::default(),
            main_audio_return_epoch: Default::default(),
            buffered_cleanup_pending: AtomicBool::new(false),
            realtime_aac_cleanup_pending: AtomicBool::new(false),
            realtime_pcm_cleanup_pending: AtomicBool::new(false),
            media_allocations: Default::default(),
            main_media_latency_source: std::sync::OnceLock::new(),
            buffered_commands: Default::default(),
            session_uri,
            session_header,
            view_areas,
            focus_transfer: Default::default(),
            cluster_display: Default::default(),
            navigation_confirmation: Default::default(),
            unclaimed_hud: Default::default(),
            id9_trace: std::sync::OnceLock::new(),
            idc23_trace: Default::default(),
            first_screen_cseq: std::sync::OnceLock::new(),
        });
        (this, inbound)
    }

    /// pair-verify 完成后切换到密文帧（读写计数从 0 开始）。
    pub fn set_cipher(&self, cipher: ControlCipher) {
        *self.cipher.lock() = Some(cipher);
        crate::emit_log(&format!("RTSP#{} ENCRYPT enabled（不记录密钥）", self.trace_id));
    }

    pub fn trace_id(&self) -> u64 { self.trace_id }

    // The producer holds the modes lock through the matching ownership publish.
    // Readers validate the epoch under that same lock before creating a rebuild grant.
    pub(crate) fn note_main_audio_return(&self, media_epoch: u64) -> u64 {
        *self.main_audio_return_epoch.lock() = Some(media_epoch);
        self.audio_unborrow_generation.fetch_add(1, Ordering::AcqRel).wrapping_add(1)
    }

    pub(crate) fn confirm_receiver_audio_return(&self, modes: &Mutex<crate::modes::Modes>, epoch: u64) {
        let modes = modes.lock();
        if !self.session_is_live() || !modes.audio_can_send() || modes.call_audio_epochs().1 != epoch
            || *self.main_audio_return_epoch.lock() == Some(epoch) {
            return;
        }
        let generation = self.note_main_audio_return(epoch);
        crate::emit_log(&format!("AUDIO-RESUME: RTSP#{} return={generation} event=main_audio_returned monoNs={}",
            self.trace_id, crate::timing::monotonic_nanos()));
        self.audio_unborrow_wake.notify_one();
    }

    pub(crate) fn main_audio_return_is_current(&self, generation: u64, media_epoch: u64) -> bool {
        self.audio_unborrow_generation.load(Ordering::Acquire) == generation
            && self.main_audio_return_epoch.lock().is_none_or(|expected| expected == media_epoch)
    }
    pub(crate) fn enable_mbux_session_header(&self) {
        self.session_header.mbux.store(true, Ordering::Relaxed);
    }

    fn session_header_line(&self) -> String {
        self.session_header.state.lock().id.as_deref()
            .map(|id| format!("Session: {id}\r\n")).unwrap_or_default()
    }
    pub(crate) fn set_session_uri(&self,uri:crate::rtsp_uri::SessionUri)->Result<(),String> {
        self.session_uri.set(uri).map_err(|_|"session URI already belongs to this control channel".into())
    }

    pub(crate) fn absolute_session_uri(&self) -> Option<&str> {
        self.session_uri.get().map(crate::rtsp_uri::SessionUri::as_str)
    }

    pub fn next_cseq(&self) -> i32 {
        let mut c = self.cseq.lock();
        *c += 1;
        *c
    }

    #[cfg(test)]
    pub(crate) async fn hold_writer_for_test(&self) -> impl Drop + '_ { self.write.lock().await }

    #[cfg(test)]
    pub(crate) fn has_pending_reply_for_test(&self, cseq: i32) -> bool { self.pending.lock().contains_key(&cseq) }

    #[cfg(test)]
    pub(crate) fn last_cseq_for_test(&self) -> i32 { *self.cseq.lock() }

    /// 发起一次 RTSP 事务；[extra_headers] 为 (名, 值) 追加头。
    pub async fn request(
        &self,
        method: &str,
        path: &str,
        body: &[u8],
        content_type: &str,
        extra_headers: &[(&str, String)],
        timeout: Duration,
    ) -> Result<RtspMessage, String> {
        self.request_with_write_signal(method, path, body, content_type, extra_headers, timeout, None).await
    }

    pub(crate) async fn request_with_write_signal(
        &self, method: &str, path: &str, body: &[u8], content_type: &str,
        extra_headers: &[(&str, String)], timeout: Duration, written: Option<oneshot::Sender<()>>,
    ) -> Result<RtspMessage, String> {
        let purpose = if method == "SETUP" && path == "/setup" { RequestPurpose::SessionSetup } else { RequestPurpose::Ordinary };
        let path=self.session_uri.get().map(|uri|uri.resolve(method,path)).unwrap_or(path);
        self.request_resolved(method, path, body, content_type, extra_headers, timeout, written, purpose, None).await
            .map_err(|error| error.to_string())
    }

    pub(crate) async fn request_feedback(&self, previous_failure: Option<FeedbackFailure>) -> Result<RtspMessage, RequestError> {
        let purpose = previous_failure.map_or(RequestPurpose::Ordinary, RequestPurpose::FeedbackRetry);
        self.request_resolved("POST", "/feedback", &[], "application/octet-stream", &[],
            Duration::from_secs(3), None, purpose, None).await
    }

    pub(crate) async fn request_metrics(&self) -> Result<RtspMessage, RequestError> {
        self.request_resolved("POST", "/metrics", &[], "", &[], Duration::from_secs(2),
            None, RequestPurpose::Metrics, None).await
    }

    /// Issue the whole HID list before waiting on any one device. Keep the normal
    /// CSeq waiter only for commands that made it onto the wire.
    pub(crate) async fn post_box_hid(&self, body: &[u8], timeout: Duration, check: CheckedWrite<'_>)
        -> Result<Option<DeferredReply>, RequestError> {
        let path = self.session_uri.get().map_or_else(|| "/command".into(), |uri| uri.resolve("POST", "/command"));
        let reply = self.deferred_reply();
        match self.request_resolved("POST", path, body, "application/x-apple-binary-plist", &[],
            timeout, None, RequestPurpose::BoxHid(&reply), Some(check)).await {
            Err(RequestError::ReplyDeferred) => Ok(Some(reply)),
            Err(RequestError::Withdrawn) => Ok(None),
            Err(error) => Err(error),
            Ok(_) => unreachable!("box HID always defers replies"),
        }
    }

    pub(crate) async fn flush_realtime_audio(&self, cut: crate::realtime_flush::Cut,
        check: CheckedWrite<'_>) -> Result<RtspMessage, RequestError> {
        let path = self.session_uri.get().map_or("/", |uri| uri.as_str());
        let headers = [("RTP-Info", format!("seq={};rtptime={}", cut.seq, cut.ts))];
        self.request_resolved("FLUSH", path, &[], "", &headers, Duration::from_millis(250),
            None, RequestPurpose::RealtimeFlush, Some(check)).await
    }

    pub(crate) async fn bluetooth_handoff(&self, body: &[u8], written: Option<oneshot::Sender<()>>,
        check: Option<CheckedWrite<'_>>) -> Result<RtspMessage, RequestError> {
        let path = self.session_uri.get().map_or_else(|| "/command".into(), |uri| uri.resolve("POST", "/command"));
        self.request_resolved("POST", path, body, "application/x-apple-binary-plist", &[], Duration::from_secs(3),
            written, RequestPurpose::BluetoothHandoff, check).await
    }

    pub(crate) async fn screen_setup(&self, body: &[u8]) -> Result<RtspMessage, String> {
        let path = self.session_uri.get().map_or("/", |uri| uri.as_str());
        self.request_resolved("SETUP", path, body, "application/x-apple-binary-plist", &[],
            Duration::from_secs(8), None, RequestPurpose::Ordinary, None).await.map_err(|error| error.to_string())
    }

    pub(crate) const SCREEN_SETUP_TIMEOUT: Duration = Duration::from_secs(8);
    const INSTRUMENT_LATE_REPLY_GRACE: Duration = Duration::from_secs(1);

    pub(crate) fn deferred_reply(&self) -> DeferredReply {
        DeferredReply { pending: self.pending.clone(), reply: Mutex::new(None) }
    }

    pub(crate) async fn screen_setup_while<'a>(&self, body: &[u8], check: CheckedWrite<'_>,
        kind: InstrumentSetupKind, late: &'a DeferredReply, cancel_reply: ReplyCancellation<'a>) -> Result<Option<RtspMessage>, RequestError> {
        let path = self.session_uri.get().map_or("/", |uri| uri.as_str());
        let purpose = RequestPurpose::InstrumentSetup(kind, late, cancel_reply);
        match self.request_resolved("SETUP", path, body, "application/x-apple-binary-plist", &[],
            Self::SCREEN_SETUP_TIMEOUT, None, purpose, Some(check)).await {
            Err(RequestError::Withdrawn) => Ok(None),
            result => result.map(Some),
        }
    }

    pub(crate) async fn screen_teardown_while(&self, body: &[u8], check: CheckedWrite<'_>,
        cancel: Option<impl Future<Output = ()>>) -> Result<Option<RtspMessage>, RequestError> {
        let path = self.session_uri.get().map_or("/", |uri| uri.resolve("TEARDOWN", "/"));
        let timeout = Duration::from_secs(3);
        let result = match cancel {
            Some(cancel) => self.request_plist_until("TEARDOWN", path, body, timeout, check, cancel, None).await.0,
            None => self.request_resolved("TEARDOWN", path, body, "application/x-apple-binary-plist", &[],
                timeout, None, RequestPurpose::Ordinary, Some(check)).await,
        };
        match result {
            Err(RequestError::Withdrawn) => Ok(None),
            result => result.map(Some),
        }
    }

    pub(crate) async fn request_plist_while(&self, method: &str, path: &str, body: &[u8],
        timeout: Duration, check: Option<CheckedWrite<'_>>) -> Result<RtspMessage, RequestError> {
        self.request_resolved(method, path, body, "application/x-apple-binary-plist", &[],
            timeout, None, RequestPurpose::Ordinary, check).await
    }

    pub(crate) async fn request_iap_tunnel(&self, method: &str, body: &[u8], nbt: bool, check: CheckedWrite<'_>)
        -> Result<RtspMessage, RequestError> {
        let purpose = if nbt { RequestPurpose::NbtTunnel } else { RequestPurpose::Ordinary };
        self.request_resolved(method, self.absolute_session_uri().unwrap_or("/"), body,
            "application/x-apple-binary-plist", &[], Duration::from_secs(2), None, purpose, Some(check)).await
    }

    pub(crate) async fn send_mode_feedback(&self, modes: &Mutex<crate::modes::Modes>, body: &[u8]) -> Result<RtspMessage, String> {
        self.send_live_modes(modes, body, Duration::from_secs(3), None).await
    }

    pub(crate) async fn send_live_modes(&self, modes: &Mutex<crate::modes::Modes>, body: &[u8],
        timeout: Duration, startup_claim: Option<&'static str>) -> Result<RtspMessage, String> {
        let path = self.session_uri.get().map_or("/command", |uri| uri.resolve("POST", "/command"));
        let deadline = tokio::time::Instant::now() + timeout;
        loop {
            let drained = self.session_end.mode_changes_drained.notified();
            if !self.session_is_live() { return Err("modes feedback session ended".into()); }
            if self.session_end.pending_mode_changes.lock().all != 0 {
                tokio::select! {
                    _ = drained => (),
                    _ = self.wait_for_session_end() => return Err("modes feedback session ended".into()),
                    _ = tokio::time::sleep_until(deadline) => return Err("modes feedback blocked by receiver ACK".into()),
                }
                continue;
            }
            let timeout = deadline.saturating_duration_since(tokio::time::Instant::now());
            if timeout.is_zero() { return Err("modes feedback deadline expired".into()); }
            match self.request_resolved("POST", path, body, "application/x-apple-binary-plist", &[],
                timeout, None, RequestPurpose::ModeFeedback(modes, startup_claim, None), None).await {
                Err(RequestError::Withdrawn) => continue, // raced an inbound request before the first byte
                result => return result.map_err(|e| e.to_string()),
            }
        }
    }

    // One nonblocking attempt. Only Withdrawn guarantees zero bytes and permits
    // the AIBox caller to recheck the grant before another attempt.
    pub(crate) async fn announce_modes_once(&self, modes: &Mutex<crate::modes::Modes>,
        condition: ModeWriteCondition<'_>, written: oneshot::Sender<()>) -> Result<RtspMessage, RequestError> {
        let path = self.session_uri.get().map_or("/command", |uri| uri.resolve("POST", "/command"));
        let body = modes.lock().declaration();
        self.request_resolved("POST", path, &body, "application/x-apple-binary-plist", &[],
            Duration::from_secs(2), Some(written), RequestPurpose::ModeFeedback(modes, None, Some(condition)), None).await
    }

    /// Check ownership under the same mode lock that refreshes appStateID=3 on write.
    pub(crate) async fn request_call_modes(&self, body: &[u8],
        condition: ModeWriteCondition<'_>) -> Result<RtspMessage, RequestError> {
        self.request_modes_checked(body, condition, Duration::from_secs(2), None).await
    }

    pub(crate) async fn request_audi_mib3_release(&self, body: &[u8], timeout: Duration) -> Result<RtspMessage, String> {
        self.request_resolved("POST", "/command", body, "application/x-apple-binary-plist", &[],
            timeout, None, RequestPurpose::AudiMib3Release, None).await.map_err(|error| error.to_string())
    }

    pub(crate) async fn request_modes_checked(&self, body: &[u8], condition: ModeWriteCondition<'_>,
        timeout: Duration, written: Option<oneshot::Sender<()>>) -> Result<RtspMessage, RequestError> {
        let path = self.session_uri.get().map_or_else(|| "/command".into(), |uri| uri.resolve("POST", "/command"));
        let is_current = |modes: &crate::modes::Modes| self.session_is_live() && condition(modes);
        self.request_resolved("POST", path, body, "application/x-apple-binary-plist", &[],
            timeout, written, RequestPurpose::CheckedModes(&is_current), None).await
    }

    pub(crate) async fn checked_command_with_write_signal(&self, body: &[u8], timeout: Duration,
        check: CheckedWrite<'_>, written: oneshot::Sender<()>) -> Result<RtspMessage, RequestError> {
        let path = self.session_uri.get().map_or_else(|| "/command".into(), |uri| uri.resolve("POST", "/command"));
        self.request_resolved("POST", path, body, "application/x-apple-binary-plist", &[],
            timeout, Some(written), RequestPurpose::Ordinary, Some(check)).await
    }

    pub(crate) async fn command_while(&self, body: &[u8], timeout: Duration, check: CheckedWrite<'_>,
        cancel: impl std::future::Future<Output = ()>) -> Result<RtspMessage, RequestError> {
        self.command_while_with_write_signal(body, timeout, check, cancel, None).await
    }

    pub(crate) async fn command_while_with_write_signal(&self, body: &[u8], timeout: Duration, check: CheckedWrite<'_>,
        cancel: impl std::future::Future<Output = ()>, written_signal: Option<oneshot::Sender<()>>) -> Result<RtspMessage, RequestError> {
        self.request_plist_until("POST", "/command", body, timeout, check, cancel, written_signal).await.0
    }

    pub(crate) async fn navigation_duck(&self, body: &[u8], timeout: Duration, check: CheckedWrite<'_>,
        cancel: impl std::future::Future<Output = ()>, late: &DeferredReply) -> Result<RtspMessage, RequestError> {
        self.request_plist_with_purpose("POST", "/command", body, timeout, check, cancel, None,
            RequestPurpose::NavigationDuck(late)).await.0
    }

    /// Cancel a pending reply without truncating a request that has already started writing.
    pub(crate) async fn request_plist_until(&self, method: &str, path: &str, body: &[u8], timeout: Duration,
        check: CheckedWrite<'_>, cancel: impl std::future::Future<Output = ()>,
        written_signal: Option<oneshot::Sender<()>>) -> (Result<RtspMessage, RequestError>, bool) {
        self.request_plist_with_purpose(method, path, body, timeout, check, cancel, written_signal,
            RequestPurpose::Ordinary).await
    }

    async fn request_plist_with_purpose(&self, method: &str, path: &str, body: &[u8], timeout: Duration,
        check: CheckedWrite<'_>, cancel: impl std::future::Future<Output = ()>,
        written_signal: Option<oneshot::Sender<()>>, purpose: RequestPurpose<'_>) -> (Result<RtspMessage, RequestError>, bool) {
        let started = AtomicBool::new(false);
        let track_first_write = |write: &mut dyn FnMut() -> io::Result<usize>| check(&mut || {
            let result = write();
            if result.as_ref().is_ok_and(|&count| count > 0) { started.store(true, Ordering::Relaxed); }
            result
        });
        let (written, mut write_finished) = oneshot::channel();
        let request = self.request_resolved(method, path, body, "application/x-apple-binary-plist", &[],
            timeout, Some(written), purpose, Some(&track_first_write));
        tokio::pin!(request, cancel);
        let result = tokio::select! {
            biased;
            _ = &mut cancel => {
                if started.load(Ordering::Relaxed) {
                    // Preserve a frame whose first byte was written, then cancel its ACK wait.
                    tokio::select! {
                        biased;
                        _ = &mut write_finished => (),
                        _ = &mut request => (),
                    }
                }
                Err(RequestError::Withdrawn)
            }
            result = &mut request => result,
            Ok(()) = &mut write_finished, if written_signal.is_some() => {
                if let Some(written) = written_signal { let _ = written.send(()); }
                tokio::select! {
                    biased;
                    _ = &mut cancel => Err(RequestError::Withdrawn),
                    result = &mut request => result,
                }
            }
        };
        (result, started.load(Ordering::Relaxed))
    }

    pub(crate) fn enable_idc23_trace(&self) {
        self.idc23_trace.get_or_init(|| Arc::new(idc23_trace::Queue::start(self.trace_id)));
    }

    pub(crate) fn log_idc23(&self, line: String) {
        Self::request_log(self.idc23_trace.get().map(Arc::as_ref), line);
    }

    fn request_log(queue: Option<&idc23_trace::Queue>, line: String) {
        if let Some(queue) = queue { queue.detail(line); }
        else { crate::emit_log(&line); }
    }

    async fn request_resolved(&self, method: &str, path: &str, body: &[u8], content_type: &str,
        extra_headers: &[(&str, String)], timeout: Duration, written: Option<oneshot::Sender<()>>,
        purpose: RequestPurpose<'_>, check: Option<CheckedWrite<'_>>) -> Result<RtspMessage, RequestError> {
        let feedback = path == "/feedback";
        let stage = self.idc23_trace.get().and_then(|queue| {
            let kind = if feedback { Some("feedback") }
                else { crate::resource_trace::trace_kind(method, path, body).filter(|kind| matches!(*kind, "AUDIO_SETUP" | "MEDIA_SETUP")) };
            kind.map(|kind| (queue, kind))
        });
        let queue = stage.map(|(queue, _)| queue);
        let feedback_log = |event: &str, detail: String| {
            let at = crate::timing::monotonic_nanos() / 1_000_000;
            if let Some(queue) = queue { queue.detail(format!("MEDIA-TIMELINE: {at} {event} {detail}")); }
            else { crate::emit_media_trace(at, event, &detail); }
        };
        if self.is_closed() {
            if feedback {
                feedback_log("feedback_error", format!("RTSP#{} CSeq=NA control_closed_before_queue", self.trace_id));
            }
            return Err(RequestError::Other("控制通道已关闭".into()));
        }
        let deadline = tokio::time::Instant::now() + timeout;
        let cseq = self.next_cseq();
        let idc23_trace = stage.and_then(|(queue, kind)| idc23_trace::Request::start(queue.clone(), self.trace_id, cseq, kind, timeout));
        if feedback {
            feedback_log("feedback_queued",
                format!("RTSP#{} CSeq={cseq} afterRejection={} afterTimeout={}", self.trace_id,
                    matches!(purpose, RequestPurpose::FeedbackRetry(FeedbackFailure::Rejected | FeedbackFailure::EmptyServerError)),
                    matches!(purpose, RequestPurpose::FeedbackRetry(FeedbackFailure::Timeout))));
        }
        let result = self.request_transaction(method, path, body, content_type, extra_headers,
            timeout, written, purpose, deadline, cseq, check, queue, idc23_trace.as_ref().map(|trace| &trace.0)).await;
        if let (Some(trace), Err(error)) = (&idc23_trace, &result) {
            let outcome = match error {
                RequestError::ReplyTimeout(_) => "reply_timeout",
                RequestError::Withdrawn => "withdrawn",
                _ => "request_failed",
            };
            trace.0.finish(outcome, crate::timing::monotonic_nanos());
        }
        if feedback {
            let (event, detail) = match &result {
                Ok(reply) if reply.status() == 200 => ("feedback_ok", "status=200".to_owned()),
                Ok(reply) => ("feedback_error", format!("status={}", reply.status())),
                Err(RequestError::ReplyTimeout(detail)) => ("feedback_timeout", detail.clone()),
                Err(error) => ("feedback_error", error.to_string()),
            };
            feedback_log(event, format!("RTSP#{} CSeq={cseq} {detail}", self.trace_id));
        }
        result
    }

    async fn request_transaction(&self, method: &str, path: &str, body: &[u8], content_type: &str,
        extra_headers: &[(&str, String)], timeout: Duration, written: Option<oneshot::Sender<()>>,
        purpose: RequestPurpose<'_>, deadline: tokio::time::Instant, cseq: i32,
        check: Option<CheckedWrite<'_>>, queue: Option<&Arc<idc23_trace::Queue>>,
        idc23_trace: Option<&Arc<idc23_trace::Request>>) -> Result<RtspMessage, RequestError> {
        let log = |line| Self::request_log(queue.map(Arc::as_ref), line);
        let started = std::time::Instant::now();
        let trace = path != "/feedback";
        let kind = crate::resource_trace::trace_kind(method, path, body);
        let id9_kind = self.id9_trace.get().and_then(|session| {
            let stage = match kind {
                _ if matches!(purpose, RequestPurpose::SessionSetup) => "SESSION_SETUP",
                Some("RESOURCE") => "RESOURCE",
                Some("SCREEN_SETUP") if *self.first_screen_cseq.get_or_init(|| cseq) == cseq => "FIRST_SCREEN_SETUP",
                _ => return None,
            };
            Some(format!("{session} {stage}"))
        });
        let diagnostic_kind = id9_kind.as_deref().or(kind);
        if trace {
            let encrypted = self.cipher.lock().is_some();
            log(format!("RTSP#{} TXQ CSeq={cseq} {method} {path} body={}B encrypted={} timeout={}ms", self.trace_id, body.len(), encrypted, timeout.as_millis()));
        }
        let (tx, rx) = oneshot::channel();
        let mut transaction = TransactionGuard {
            channel: self, cseq, writing: false, retain_reply: false, map_suggestion: false, iap_post: false,
            unwritten_probe: false,
        };

        // Snapshot after taking the writer so queued requests can use the latest SETUP reply.
        let optional_write = matches!(purpose, RequestPurpose::Metrics | RequestPurpose::RealtimeFlush |
            RequestPurpose::BoxHid(_) | RequestPurpose::ModeFeedback(_, _, Some(_)));
        let snapshot = match purpose {
            RequestPurpose::ModeFeedback(modes, startup_claim, _) => Some(ModeSnapshot {
                startup_claim,
                modes, native_pending: &self.session_end.pending_mode_changes, proposed: None, claim_epoch: None, native_reply: false,
            }),
            // The final MIB3 declaration ends projection even if the phone keeps navigating.
            RequestPurpose::AudiMib3Release => None,
            _ if kind == Some("RESOURCE") && check.is_none() => self.session_end.mode_snapshot(body, false),
            _ => None,
        };
        let mut w = loop {
            let writer = if optional_write {
                self.write.try_lock().map_err(|_| RequestError::Withdrawn)?
            } else {
                tokio::time::timeout_at(deadline, self.write.lock()).await
                    .map_err(|_| format!("RTSP 等待写锁超时 CSeq={cseq} {method} {path}"))?
            };
            let drained = self.session_end.mode_changes_drained.notified();
            if snapshot.as_ref().is_none_or(|s| s.claim_epoch.is_none())
                || self.session_end.pending_mode_changes.lock().audio == 0 { break writer; }
            // The receiver's ACK may need this very writer. Recheck the epoch
            // and pending count atomically with the first byte after waking.
            drop(writer);
            tokio::time::timeout_at(deadline, drained).await
                .map_err(|_| RequestError::Withdrawn)?;
        };
        if self.is_closed() { return Err(RequestError::Other("控制通道已关闭".into())); }
        let session_header = if extra_headers.iter().any(|(key,_)| key.eq_ignore_ascii_case("session")) {
            String::new()
        } else { self.session_header_line() };
        let content_header = if content_type.is_empty() { String::new() }
            else { format!("Content-Type: {content_type}\r\n") };
        let extra = extra_headers
                .iter()
                .map(|(k, v)| format!("{k}: {v}\r\n"))
                .collect::<String>();
        let encode = |body: &[u8]| {
            let head = format!(
                "{method} {path} RTSP/1.0\r\n\
                 CSeq: {cseq}\r\n\
                 User-Agent: AirPlay/770.8.1\r\n\
                 {content_header}Content-Length: {}\r\n\
                 {session_header}{extra}\r\n", body.len(),
            );
            let mut plaintext = Vec::with_capacity(head.len() + body.len());
            plaintext.extend_from_slice(head.as_bytes());
            plaintext.extend_from_slice(body);
            (plaintext, head)
        };
        let log_packet = |head: &str, plaintext: &[u8], body: &[u8]| {
            if let Some(kind) = &id9_kind {
                crate::resource_trace::log_head(&format!("{kind} RTSP#{} CSeq={cseq} TX_HEAD_TEXT", self.trace_id), head.as_bytes());
            }
            if let Some(kind) = diagnostic_kind {
                for line in crate::resource_trace::outbound(kind, self.trace_id, cseq, plaintext, body) {
                    log(line);
                }
            }
        };
        let mode_condition = match purpose {
            RequestPurpose::ModeFeedback(_, _, condition) => condition,
            RequestPurpose::CheckedModes(condition) if snapshot.is_some() => Some(condition),
            RequestPurpose::CheckedModes(_) => return Err(RequestError::Withdrawn),
            _ => None,
        };
        let mut plaintext_bytes = 0;
        let mut written_snapshot = None;
        let mut idc23_written_ms = None;
        let mut handoff_written_ms = None;
        let bluetooth_handoff = matches!(purpose, RequestPurpose::BluetoothHandoff);

        {
            let isolated_session = matches!(purpose, RequestPurpose::NbtTunnel);
            self.pending.lock().insert(cseq, PendingReply {
                tx, trace_head: id9_kind.is_some(), is_setup: method == "SETUP" && !isolated_session,
                isolated_session, idc23_trace: idc23_trace.cloned(), idc23_queue: queue.cloned(),
            });
            // Only probe diagnostics survive retirement of their reply waiter.
            if matches!(purpose, RequestPurpose::InstrumentSetup(InstrumentSetupKind::Probe, ..)) {
                let mut replies = self.session_end.probe_setup_replies.lock();
                if replies.len() >= 8 { replies.pop_front(); }
                replies.push_back((self.trace_id, cseq));
                transaction.unwritten_probe = true;
            }
            // 心跳与 RECORD 可并发等待应答；加密 nonce 的分配顺序必须等于上线路序。
            let written = tokio::time::timeout_at(deadline, async {
                let (offset, wire, counter) = if let Some(snapshot) = snapshot {
                    let Some((offset, wire, counter, body, head)) =
                        snapshot.write_prefix(&w, &self.cipher, mode_condition, encode).await?
                    else { return Ok(false); };
                    plaintext_bytes = head.len() + body.len();
                    written_snapshot = Some((body, head));
                    (offset, wire, counter)
                } else {
                    let (plaintext, head) = encode(body);
                    plaintext_bytes = plaintext.len();
                    log_packet(&head, &plaintext, body);
                    let (wire, counter) = preview_wire(&self.cipher, plaintext);
                    let offset = if optional_write {
                        // Optional requests yield before their first byte on a busy socket.
                        if self.peer_teardown_pending() { return Ok(false); }
                        let mut write = || w.try_write(&wire);
                        let attempt = match check { Some(check) => check(&mut write), None => Some(write()) };
                        match attempt {
                            None | Some(Ok(0)) => return Ok(false),
                            Some(Ok(count)) => count,
                            Some(Err(error)) if error.kind() == io::ErrorKind::WouldBlock => return Ok(false),
                            Some(Err(error)) => return Err(error),
                        }
                    } else if let Some(check) = check {
                        let Some(offset) = checked_prefix(&w, &wire, check).await? else { return Ok(false); };
                        offset
                    } else { 0 };
                    (offset, wire, counter)
                };
                transaction.writing = true;
                if let Some(counter) = counter {
                    if let Some(cipher) = self.cipher.lock().as_mut() { cipher.commit_encrypt(counter); }
                }
                w.write_all(&wire[offset..]).await?;
                w.flush().await?;
                idc23_written_ms = idc23_trace.map(|_| crate::timing::monotonic_nanos() / 1_000_000);
                if bluetooth_handoff {
                    handoff_written_ms = Some(crate::timing::monotonic_nanos() / 1_000_000);
                }
                Ok::<_, io::Error>(true)
            }).await.map_err(|_| {
                if transaction.writing { self.record_close("write_timeout"); }
                format!("RTSP 发送超时 CSeq={cseq} {method} {path}")
            })?;
            match written {
                Ok(true) => {
                    transaction.writing = false;
                    transaction.unwritten_probe = false;
                }
                Ok(false) => return Err(RequestError::Withdrawn),
                Err(error) => {
                    if self.event_trace.is_some() { self.record_close(&io_close_reason("write_error", &error)); }
                    let detail = format!("RTSP#{} CSeq={cseq} {method} {path} 写失败: {error}", self.trace_id);
                    log(detail.clone());
                    return Err(detail.into());
                }
            }
        }
        drop(w);
        if let (Some(trace), Some(written_ms)) = (idc23_trace, idc23_written_ms) {
            trace.detail(&format!("written mono_ms={written_ms}"));
        }
        let mgu_handoff = written.is_some();
        if let Some(written) = written { let _ = written.send(()); }
        if let Some(mono_ms) = handoff_written_ms {
            let path = if mgu_handoff { "mgu" } else { "generic" };
            crate::emit_hid_log(&format!("HFP-NATIVE: disable_bluetooth_written mono_ms={mono_ms} rtsp={} cseq={cseq} path={path}", self.trace_id));
        }
        if matches!(purpose, RequestPurpose::AudiMib3Release) {
            let sent = written_snapshot.as_ref().map_or(body, |(bytes, _)| bytes.as_slice());
            log(format!("SESSION-CLOSE: audi_mib3 release written RTSP#{} CSeq={cseq} {}",
                self.trace_id, crate::resource_trace::audi_release_summary(sent)));
        }
        if let Some((body, head)) = written_snapshot {
            let mut plaintext = Vec::with_capacity(plaintext_bytes);
            plaintext.extend_from_slice(head.as_bytes());
            plaintext.extend_from_slice(&body);
            log_packet(&head, &plaintext, &body);
        }

        if matches!(kind, Some("AUDIO_SETUP" | "MEDIA_SETUP")) {
            for line in crate::resource_trace::media_setup_written_latency(self.trace_id, cseq, body) {
                log(line);
            }
        }
        if let Some(kind) = diagnostic_kind {
            log(format!("{kind} RTSP#{} CSeq={cseq} TX_WRITTEN bytes={} elapsed={}ms; socket write is not receiver acceptance",
                self.trace_id, plaintext_bytes, started.elapsed().as_millis()));
        }
        let mut rx = rx;
        let reply_deadline = if matches!(purpose, RequestPurpose::NavigationDuck(_)) {
            deadline.min(tokio::time::Instant::now() + Duration::from_millis(100))
        } else { deadline };
        let feedback_retry = match &purpose { RequestPurpose::FeedbackRetry(previous) => Some(*previous), _ => None };
        let reply = match purpose {
            RequestPurpose::BoxHid(late) => {
                *late.reply.lock() = Some((cseq, rx));
                transaction.retain_reply = true;
                return Err(RequestError::ReplyDeferred);
            }
            RequestPurpose::InstrumentSetup(kind, late, cancel) => {
                let retire_at = deadline + Self::INSTRUMENT_LATE_REPLY_GRACE;
                let wait = async {
                    let reply = tokio::time::timeout_at(reply_deadline, &mut rx).await;
                    if reply.is_ok() || kind == InstrumentSetupKind::Selected { return Ok(reply); }
                    log(format!("CLUSTER: RTSP#{} CSeq={cseq} SETUP reply late", self.trace_id));
                    tokio::select! {
                        biased;
                        reply = tokio::time::timeout_at(retire_at, &mut rx) => Ok(reply),
                        _ = self.wait_for_session_end() => Err(RequestError::Other("instrument SETUP session ended".into())),
                    }
                };
                let reply = tokio::select! {
                    biased;
                    reply = wait => Some(reply?),
                    _ = cancel => None,
                };
                // A withdrawn selection still owns any allocation from its written SETUP.
                if reply.as_ref().is_none_or(Result::is_err) {
                    *late.reply.lock() = Some((cseq, rx));
                    transaction.retain_reply = true;
                }
                reply.ok_or(RequestError::ReplyDeferred)?
            }
            RequestPurpose::NavigationDuck(late) => {
                let reply = tokio::time::timeout_at(reply_deadline, &mut rx).await;
                if reply.is_err() {
                    *late.reply.lock() = Some((cseq, rx));
                    transaction.retain_reply = true;
                }
                reply
            }
            _ => tokio::time::timeout_at(reply_deadline, &mut rx).await,
        };
        let result = match reply {
            Ok(Ok((msg, raw_head))) => {
                if self.session_header.mbux.load(Ordering::Relaxed) && trace && !msg.headers.contains_key("session") {
                    log(format!("MBUX-SESSION RTSP#{} CSeq={cseq} {method} {path} status={} RX Session=absent TX Session={:?}",
                        self.trace_id, msg.status(), session_header.trim_end().strip_prefix("Session: ")));
                }
                if let (Some(kind), Some(head)) = (&id9_kind, raw_head) {
                    let prefix = format!("{kind} RTSP#{} CSeq={cseq} RX_HEAD", self.trace_id);
                    crate::resource_trace::log_head(&format!("{prefix}_TEXT"), &head);
                    for line in crate::resource_trace::bytes_lines(&prefix, &head) { log(line); }
                }
                Ok(msg)
            }
            Ok(Err(_)) => {
                Err(format!("控制通道已关闭（等待 CSeq={cseq} {method} {path}）").into())
            }
            Err(_) => {
                Err(RequestError::ReplyTimeout(format!("RTSP 超时（{timeout:?}，CSeq={cseq} {method} {path}）")))
            }
        };
        if let Some(previous) = feedback_retry {
            let transport_confirmed = result.as_ref().is_ok_and(|reply| reply.status() == 200 ||
                (previous == FeedbackFailure::EmptyServerError && reply.is_empty_server_error()));
            if !transport_confirmed {
                self.record_feedback_failure();
            }
        }
        if path == "/info" || method == "RECORD" {
            if let Some(trace) = self.id9_trace.get() {
                let outcome = match &result {
                    Ok(message) => format!("status={}", message.status()),
                    Err(error) => format!("error={:?}", error.to_string()),
                };
                log(format!("{trace} RTSP#{} CSeq={cseq} {method} {path} {outcome}", self.trace_id));
            }
        }
        match &result {
            Ok(message) if trace || message.status() != 200 => log(format!("RTSP#{} RX CSeq={cseq} status={} body={}B elapsed={}ms", self.trace_id, message.status(), message.body.len(), started.elapsed().as_millis())),
            Err(error) => log(format!("RTSP#{} ERROR CSeq={cseq} elapsed={}ms {error}", self.trace_id, started.elapsed().as_millis())),
            _ => {}
        }
        if let Some(kind) = diagnostic_kind {
            match &result {
                Ok(message) => for line in crate::resource_trace::response(kind, self.trace_id, cseq, message) {
                    log(line);
                },
                Err(error) => log(format!("{kind} RTSP#{} CSeq={cseq} RX_NONE rtsp_status=unavailable business_status=unavailable error={:?}; no rejection code received", self.trace_id, error.to_string())),
            }
        }
        result
    }

    /// 事件通道 fire-and-forget：POST /command（不等应答，DiPlay 同款）。
    pub async fn post_fire_and_forget(
        &self,
        path: &str,
        body: &[u8],
        content_type: &str,
    ) -> Result<i32, String> {
        self.post_traced(path, body, content_type, None).await
    }

    pub(crate) async fn post_traced(
        &self, path: &str, body: &[u8], content_type: &str, hud: Option<HudPostTrace>,
    ) -> Result<i32, String> {
        self.post_guarded(path, body, content_type, hud, None).await
            .map(|cseq| cseq.expect("unconditional RTSP write"))
    }

    pub(crate) async fn post_guarded(
        &self, path: &str, body: &[u8], content_type: &str, hud: Option<HudPostTrace>,
        start: Option<&crate::wifi_iap2::WriteStart>,
    ) -> Result<Option<i32>, String> {
        self.post_with_first_write(path, body, content_type, hud, start, None, None).await
    }

    pub(crate) async fn post_library_guarded(&self, body: &[u8], start: &crate::wifi_iap2::WriteStart,
        library: LibraryPostTrace) -> Result<Option<i32>, String> {
        self.post_with_first_write("/command", body, "application/x-apple-binary-plist", None,
            Some(start), None, Some(library)).await
    }

    pub(crate) async fn post_map_suggestion(&self, body: &[u8], check: CheckedWrite<'_>) -> Result<Option<i32>, String> {
        self.post_with_first_write("/command", body, "application/x-apple-binary-plist", None, None, Some(check), None).await
    }

    async fn post_with_first_write(&self, path: &str, body: &[u8], content_type: &str, hud: Option<HudPostTrace>,
        start: Option<&crate::wifi_iap2::WriteStart>, suggestion_check: Option<CheckedWrite<'_>>,
        library: Option<LibraryPostTrace>) -> Result<Option<i32>, String> {
        if self.is_closed() { return Err("控制通道已关闭".into()); }
        let deadline = tokio::time::Instant::now() + Duration::from_secs(3);
        let cseq = self.next_cseq();
        let mut transaction = TransactionGuard {
            channel: self, cseq, writing: false, retain_reply: false, map_suggestion: suggestion_check.is_some(),
            iap_post: start.is_some(), unwritten_probe: false,
        };
        let lock = tokio::time::timeout_at(deadline, self.write.lock());
        let mut w = if let Some(start) = start {
            tokio::select! {
                biased;
                _ = start.cancelled() => return Ok(None),
                result = lock => result,
            }
        } else { lock.await }.map_err(|_| "事件通道等待写锁超时".to_string())?;
        if self.is_closed() { return Err("控制通道已关闭".into()); }
        let mut library_write = library.map(|trace| {
            self.session_end.trace_library.store(true, Ordering::Release);
            let posts = &self.session_end.library_posts;
            let evicted = {
                let mut pending = posts.lock();
                let evicted = (pending.len() >= 64).then(|| pending.pop_front()).flatten();
                pending.push_back(LibraryPost { channel: self.trace_id, cseq, trace, written: false });
                evicted
            };
            if let Some(post) = evicted { post.log("result=tracking_limit"); }
            LibraryPostWrite { posts, channel: self.trace_id, cseq, written: false }
        });
        // Register before writing so a reply racing flush still has its CSeq metadata.
        if let Some(start) = start {
            let (link, generation) = start.identity();
            let mut replies = self.session_end.iap_post_replies.lock();
            if replies.len() >= 256 { replies.pop_front(); }
            replies.push_back(IapPostReply { channel: self.trace_id, cseq, link, generation });
        }
        if let Some(hud) = hud {
            let mut replies = self.hud_replies.lock();
            if replies.len() >= 256 { replies.pop_front(); }
            replies.push_back((cseq, hud));
        }
        if suggestion_check.is_some() {
            let mut replies = self.session_end.map_suggestion_replies.lock();
            if replies.len() >= 8 { replies.pop_front(); }
            replies.push_back((self.trace_id, cseq));
        }
        if self.session_header.mbux.load(Ordering::Relaxed) {
            let mut state = self.session_header.state.lock();
            if state.async_cseqs.len() >= 128 { state.async_cseqs.pop_front(); }
            state.async_cseqs.push_back(cseq);
        }
        let session_header = self.session_header_line();
        let head = format!(
            "POST {path} RTSP/1.0\r\n\
             Content-Type: {content_type}\r\n\
             Content-Length: {}\r\n\
             CSeq: {cseq}\r\n{session_header}\r\n",
            body.len()
        );
        let mut plaintext = Vec::with_capacity(head.len() + body.len());
        plaintext.extend_from_slice(head.as_bytes());
        plaintext.extend_from_slice(body);
        let (wire, counter) = {
            let guard = self.cipher.lock();
            match guard.as_ref() {
                Some(cipher) => {
                    let (wire, counter) = cipher.preview_encrypt(&plaintext);
                    (wire, Some(counter))
                }
                None => (plaintext, None),
            }
        };
        let written = tokio::time::timeout_at(deadline, async {
            let offset = if let Some(start) = start {
                match start.prefix(wire.len(), || w.writable(), || w.try_write(&wire), Some(self)).await? {
                    Some(count) => count,
                    None => return Ok(false),
                }
            } else if let Some(check) = suggestion_check {
                let Some(count) = checked_prefix(&w, &wire, check).await? else { return Ok(false); };
                count
            } else { 0 };
            transaction.writing = true;
            if let Some(counter) = counter {
                if let Some(cipher) = self.cipher.lock().as_mut() { cipher.commit_encrypt(counter); }
            }
            if let Some(start) = start.filter(|start| start.tracks_write()) {
                start.finish_tracked(wire.len(), offset, || w.writable(), |at| w.try_write(&wire[at..])).await?;
            } else {
                w.write_all(&wire[offset..]).await?;
            }
            w.flush().await?;
            Ok::<_, std::io::Error>(true)
        }).await.map_err(|_| { self.record_close("write_timeout"); "事件通道发送超时".to_string() })?
            .map_err(|e| {
                if self.event_trace.is_some() { self.record_close(&io_close_reason("write_error", &e)); }
                format!("事件通道写失败: {e}")
            })?;
        transaction.writing = false;
        if !written {
            if hud.is_some() { self.hud_replies.lock().retain(|(id, _)| *id != cseq); }
            if self.session_header.mbux.load(Ordering::Relaxed) {
                self.session_header.state.lock().async_cseqs.retain(|id| *id != cseq);
            }
            return Ok(None);
        }
        if let Some(hud) = hud {
            crate::emit_log(&format!("HUD {hud} RTSP#{} CSeq={cseq} written", self.trace_id));
        }
        if let Some(writer) = &mut library_write {
            writer.finish();
            drop(w);
            let trace = library.expect("registered library trace");
            LibraryPost { channel: self.trace_id, cseq, trace, written: true }.log("written");
        }
        transaction.retain_reply = transaction.map_suggestion || transaction.iap_post;
        Ok(Some(cseq))
    }

    fn record_close(&self, cause: &str) {
        if let Some(trace) = &self.event_trace { trace.close(cause); }
    }

    pub fn close(&self) {
        self.record_close("local_close");
        self.closed.send_replace(true);
        self.reader.abort();
        self.pending.lock().clear();
        self.session_end.map_suggestion_replies.lock().retain(|(channel, _)| *channel != self.trace_id);
        self.session_end.probe_setup_replies.lock().retain(|(channel, _)| *channel != self.trace_id);
        self.session_end.iap_post_replies.lock().retain(|post| post.channel != self.trace_id);
        self.finish_library_posts("local_close");
    }

    fn finish_library_posts(&self, cause: &str) {
        if !self.session_end.trace_library.load(Ordering::Acquire) { return; }
        let completed = {
            let mut posts = self.session_end.library_posts.lock();
            let mut completed = Vec::new();
            posts.retain(|post| {
                if post.channel != self.trace_id { return true; }
                if post.written {
                    completed.push(LibraryPost { channel: post.channel, cseq: post.cseq, trace: post.trace, written: true });
                }
                false
            });
            completed
        };
        for post in completed { post.log(&format!("result=no_rtsp_reply_at_cleanup close={cause}")); }
    }

    pub fn is_closed(&self) -> bool { *self.closed.borrow() || self.reader.is_finished() }

    pub async fn shutdown(&self) {
        self.close();
        let _ = self.write.lock().await.shutdown().await;
    }
}

impl Drop for RtspChannel {
    fn drop(&mut self) {
        self.record_close("local_drop");
        self.reader.abort();
        self.session_end.map_suggestion_replies.lock().retain(|(channel, _)| *channel != self.trace_id);
        self.session_end.probe_setup_replies.lock().retain(|(channel, _)| *channel != self.trace_id);
        self.session_end.iap_post_replies.lock().retain(|post| post.channel != self.trace_id);
        self.finish_library_posts("local_drop");
    }
}

type CommandHandler = dyn Fn(&mut RtspMessage) -> Option<Vec<u8>> + Send + Sync;
pub type CommandReply = Arc<CommandHandler>;

// Only called behind a receiver profile gate. The normal Modes handler validates
// the entire request before committing any of it, including parking holds.
pub(crate) fn control_screen_change(command: &crate::bplist::Value) -> bool {
    use crate::bplist::Value;
    command.get("type").and_then(Value::as_str) == Some("changeModes") &&
        command.get("params").and_then(|p| p.get("resources")).and_then(Value::as_array)
            .is_some_and(|rows| rows.len() <= 8 && rows.iter().any(|r| r.get("resourceID").and_then(Value::as_int) == Some(1)))
}

// ccNC control may mirror the event socket. Do not extend its audio/app
// policies to mixed requests. A multi-row screen-only change is atomic.
pub(crate) fn control_ccnc_screen_change(command: &crate::bplist::Value) -> bool {
    use crate::bplist::Value;
    if !control_screen_change(command) { return false; }
    let Some(params) = command.get("params") else { return false; };
    params.get("appStates").is_none_or(|v| v.as_array().is_some_and(Vec::is_empty)) &&
        params.get("resources").and_then(Value::as_array).is_some_and(|rows|
            rows.iter().all(|r| r.get("resourceID").and_then(Value::as_int) == Some(1)))
}

// Only route a standalone main-audio transfer on the control connection.
// A combined event must never be partially applied or trigger UI side effects here.
pub(crate) fn control_audio_change(command: &crate::bplist::Value) -> bool {
    use crate::bplist::Value;
    if command.get("type").and_then(Value::as_str) != Some("changeModes") { return false; }
    let Some(params) = command.get("params") else { return false; };
    if params.get("appStates").is_some_and(|v| !v.as_array().is_some_and(Vec::is_empty)) { return false; }
    let Some(resources) = params.get("resources").and_then(Value::as_array) else { return false; };
    resources.len() == 1 && resources[0].get("resourceID").and_then(Value::as_int) == Some(2)
}
pub type EventObserver = Arc<dyn Fn(u64, &str) + Send + Sync>;
struct EventTrace {
    id: u64,
    observe: EventObserver,
    closed: Mutex<bool>,
}
impl EventTrace {
    fn close(&self, cause: &str) {
        let first_close = !std::mem::replace(&mut *self.closed.lock(), true);
        if first_close { (self.observe)(self.id, cause); }
    }
}

fn control_read_end(id: u64, reason: &str) {
    crate::emit_media_trace(crate::timing::monotonic_nanos() / 1_000_000,
        "control_read_end", &format!("RTSP#{id} reason={reason}"));
}

fn io_close_reason(operation: &str, error: &std::io::Error) -> String {
    format!("{operation} kind={:?} errno={:?}", error.kind(), error.raw_os_error())
}

type SharedWrite = Arc<tokio::sync::Mutex<OwnedWriteHalf>>;
type SharedCipher = Arc<Mutex<Option<ControlCipher>>>;
struct PendingReply {
    tx: oneshot::Sender<(RtspMessage, Option<Vec<u8>>)>,
    trace_head: bool,
    is_setup: bool,
    isolated_session: bool,
    idc23_trace: Option<Arc<idc23_trace::Request>>,
    idc23_queue: Option<Arc<idc23_trace::Queue>>,
}
type PendingMap = Arc<Mutex<HashMap<i32, PendingReply>>>;

/// CSeq belongs to a single reader. Older sequences stay retired when they leave the window.
#[derive(Default)]
struct InstrumentSelectionSequences {
    latest: Option<i32>,
    seen: u64,
}

impl InstrumentSelectionSequences {
    fn record(&mut self, cseq: i32) -> bool {
        let Some(latest) = self.latest else {
            self.latest = Some(cseq);
            self.seen = 1;
            return true;
        };
        let delta = i64::from(cseq) - i64::from(latest);
        if delta > 0 {
            self.latest = Some(cseq);
            self.seen = self.seen.checked_shl(delta as u32).unwrap_or(0) | 1;
            return true;
        }
        let Some(bit) = 1_u64.checked_shl((-delta) as u32) else { return false; };
        let first = self.seen & bit == 0;
        self.seen |= bit;
        first
    }
}

struct InboundRequest<'a> {
    message: RtspMessage,
    ui_type: Option<&'static str>,
    mode_change: Option<PendingModeChange<'a>>,
    audio_mode: Option<(u64, crate::resource_trace::AudioModeRequest)>,
    _budget: tokio::sync::OwnedSemaphorePermit,
}

type InboundTeardown<'a> = (RtspMessage, TeardownAck<'a>);

async fn reader_loop(
    read: OwnedReadHalf,
    write: SharedWrite,
    cipher: SharedCipher,
    pending: PendingMap,
    hud_replies: HudReplies,
    inbound_tx: mpsc::UnboundedSender<RtspMessage>,
    trace_id: u64,
    reply: Option<CommandReply>,
    session_header: Arc<SessionHeader>,
    view_areas: SharedViewAreas,
    event_trace: Option<Arc<EventTrace>>,
    session_end: Arc<SessionEnd>,
) {
    let (requests, queued) = mpsc::channel(INBOUND_ACK_QUEUE);
    let (teardowns, queued_teardowns) = mpsc::channel(4);
    let (retired, retired_rx) = watch::channel(false);
    let receive = read_messages(read, &cipher, &pending, &hud_replies, trace_id, &session_header,
        event_trace.as_deref(), &session_end, requests, teardowns, &retired);
    let dispatch = dispatch_requests(queued, queued_teardowns, &write, &cipher, &inbound_tx, trace_id,
        reply.as_ref(), &view_areas, retired_rx, &session_end);
    tokio::pin!(receive, dispatch);
    tokio::select! {
        biased;
        teardown_queued = &mut receive => {
            retired.send_replace(true);
            pending.lock().clear();
            if teardown_queued {
                // This socket still owes its replies even if the other socket ended the session.
                let _ = tokio::time::timeout(Duration::from_secs(2), &mut dispatch).await;
            }
        }
        _ = &mut dispatch => (),
    }
    if event_trace.is_some() { session_end.record_end(RtspEndCause::EventClosed); }
    pending.lock().clear();
}

async fn read_messages<'a>(
    mut read: OwnedReadHalf,
    cipher: &SharedCipher,
    pending: &PendingMap,
    hud_replies: &HudReplies,
    trace_id: u64,
    session_header: &SessionHeader,
    event_trace: Option<&EventTrace>,
    session_end: &'a SessionEnd,
    requests: mpsc::Sender<InboundRequest<'a>>,
    teardowns: mpsc::Sender<InboundTeardown<'a>>,
    retired: &watch::Sender<bool>,
) -> bool {
    let mut raw: Vec<u8> = Vec::with_capacity(8192);
    let mut plain: Vec<u8> = Vec::with_capacity(8192);
    let mut chunk = [0u8; 4096];
    let mut unsolicited_responses = 0u64;
    let mut response_order = 0u64;
    let mut teardown_queued = false;
    let mut instrument_selections = InstrumentSelectionSequences::default();
    let request_budget = Arc::new(tokio::sync::Semaphore::new(2 * (MAX_RTSP_BODY + MAX_RTSP_HEADER + 4)));
    // Bound read-ahead while keeping socket EOF, responses and TEARDOWN independent of ordinary ACKs.
    let mut deferred = VecDeque::new();
    let mut backlog_deadline = None;
    loop {
        let read_result = tokio::select! {
            biased;
            _ = tokio::time::sleep_until(backlog_deadline.unwrap_or_else(tokio::time::Instant::now)),
                if backlog_deadline.is_some() => {
                if let Some(trace) = event_trace { trace.close("inbound_ack_backlog"); } else { control_read_end(trace_id, "inbound_ack_backlog"); }
                crate::emit_log(&format!("RTSP#{trace_id}: inbound ACK queue did not advance; closing reader"));
                break;
            }
            permit = requests.reserve(), if !deferred.is_empty() => {
                let Ok(permit) = permit else { break; };
                permit.send(deferred.pop_front().unwrap());
                backlog_deadline = (!deferred.is_empty()).then(|| tokio::time::Instant::now() + INBOUND_ACK_BACKLOG_WAIT);
                continue;
            }
            result = read.read(&mut chunk) => result,
        };
        let disconnect_snapshot = || session_end.carwith_startup.get().map(|trace|
            (trace.attempt, trace.snapshot(), tokio::time::Instant::now()));
        let log_disconnect = |stage: &str, snapshot: Option<(u64, CarWithScreen, tokio::time::Instant)>| {
            if let Some((attempt, screen, at)) = snapshot {
                let channel = if event_trace.is_some() { "event" } else { "control" };
                crate::emit_log(&format!("CARWITH-START: stage={stage} RTSP#{trace_id} channel={channel} attempt={attempt} {}", screen.summary(at)));
            }
        };
        let n = match read_result {
            Ok(0) => {
                let end = disconnect_snapshot();
                let screen = session_end.ccnc_keep_alive.get().map(|trace| {
                    let state = trace.lock();
                    (*state, tokio::time::Instant::now())
                });
                retired.send_replace(true);
                if let Some(trace) = &event_trace {
                    // Capture read order before diagnostics or queued event dispatch can yield.
                    session_end.record_end(RtspEndCause::EventClosed);
                    trace.close("peer_eof");
                } else {
                    control_read_end(trace_id, "peer_eof");
                }
                crate::emit_log(&format!("RTSP#{trace_id}: 对端 EOF，未完成事务={}，残留密文={}B 明文={}B", pending.lock().len(), raw.len(), plain.len()));
                log_disconnect("peer_eof", end);
                if let Some((trace, at)) = screen {
                    let channel = if event_trace.is_some() { "event" } else { "control" };
                    crate::emit_log(&format!("HYUNDAI-CCNC: RTSP#{trace_id} peer_eof channel={channel} type=110 {}", trace.eof_summary(at)));
                }
                break;
            }
            Ok(n) => n,
            Err(error) => {
                let end = disconnect_snapshot();
                let reason = io_close_reason("read_error", &error);
                if let Some(trace) = &event_trace { trace.close(&reason); }
                else { control_read_end(trace_id, &reason); }
                log_disconnect("read_error", end);
                crate::emit_log(&format!("RTSP#{trace_id}: 读取失败：{error}，未完成事务={}", pending.lock().len()));
                break;
            }
        };
        let received_ns = crate::timing::monotonic_nanos();
        raw.extend_from_slice(&chunk[..n]);

        // 1) 若通道已加密，把所有完整密文帧解到 plain
        let decrypted = {
            let mut guard = cipher.lock();
            match guard.as_mut() {
                Some(c) => match c.decrypt(&raw) {
                    Ok((p, consumed)) => {
                        raw.drain(..consumed);
                        Some(p)
                    }
                    Err(e) => {
                        if let Some(trace) = &event_trace { trace.close("decrypt_error"); } else { control_read_end(trace_id, "decrypt_error"); }
                        log::error!("EVENT/CTRL: {e}——关闭通道");
                        crate::emit_log(&format!("RTSP#{trace_id}: 本地解密失败：{e}，关闭通道，未完成事务={}", pending.lock().len()));
                        break;
                    }
                },
                None => None,
            }
        };
        let stream: &mut Vec<u8> = if let Some(p) = decrypted {
            plain.extend_from_slice(&p);
            &mut plain
        } else {
            &mut raw
        };

        // 2) 切出完整 RTSP 消息并派发
        let messages = match parse_rtsp_messages_with(stream, |message, head| {
            let capture = message.is_response() && !(100..200).contains(&message.status()) && message.cseq().is_some_and(|cseq| {
                let pending = pending.lock();
                pending.get(&cseq).is_some_and(|request| {
                    if request.is_setup && message.status() == 200 && session_end.aibox_startup.get().is_some() {
                        session_end.aibox_setup.get_or_init(tokio::sync::Notify::new);
                    }
                    if let Some(trace) = &request.idc23_trace {
                        trace.finish(&format!("reply status={}", message.status()), received_ns);
                    }
                    request.trace_head
                })
            });
            let mut request = message.first_line.split_whitespace();
            let command = (request.next() == Some("POST") && request.next() == Some("/command"))
                .then(|| crate::bplist::parse_rtsp(&message.body).ok()).flatten();
            // Event changeModes applies in dispatch order. Fence cross-socket claims now,
            // including while a previous event response is waiting for the writer.
            let mode_change = command.as_ref()
                .and_then(|body| session_end.register_mode_change(body, event_trace.is_some()));
            (message, capture.then(|| head.to_vec()), head.len(), command, mode_change)
        }) {
            Ok(messages) => messages,
            Err(error) => {
                if let Some(trace) = &event_trace { trace.close(&format!("invalid_framing: {error}")); } else { control_read_end(trace_id, "invalid_framing"); }
                crate::emit_log(&format!("RTSP#{trace_id}: invalid framing: {error}; closing reader"));
                break;
            }
        };
        // Learn the Session header in wire order. Wake transaction waiters after registering the
        // whole batch so a following TEARDOWN or selection can fence their next write.
        let mut responses = Vec::new();
        for (mut msg, raw_head, head_len, command, mode_change) in messages {
            if msg.is_response() {
                // Interim replies do not retire the waiter for the final SETUP
                // or TEARDOWN result, or change the live Session header.
                if (100..200).contains(&msg.status()) { continue; }
                response_order += 1;
                msg.response_order = response_order;
                if let Some(c) = msg.cseq() {
                    let reply = pending.lock().remove(&c);
                    let probe_setup = if msg.status() >= 200 {
                        let mut replies = session_end.probe_setup_replies.lock();
                        replies.iter().position(|entry| *entry == (trace_id, c))
                            .and_then(|index| replies.remove(index)).is_some()
                    } else { false };
                    if probe_setup {
                        crate::emit_log(&format!("CLUSTER-PROBE: RTSP#{trace_id} type111 SETUP reply CSeq={c} status={}", msg.status()));
                    }
                    session_header.observe_response(&msg, c, reply.as_ref(), trace_id);
                    if let Some(reply) = reply {
                        responses.push((reply, msg, raw_head));
                    } else {
                        // iAP writes don't await replies. Only a matching final reply
                        // can reject the write or carry standalone link bytes.
                        unsolicited_responses += 1;
                        let body = crate::bplist::parse_rtsp(&msg.body).ok();
                        let business_status = body.as_ref().and_then(|v| v.get("status").and_then(crate::bplist::Value::as_int));
                        if msg.status() >= 200 {
                            let post = {
                                let mut posts = session_end.iap_post_replies.lock();
                                posts.iter().position(|post| post.channel == trace_id && post.cseq == c)
                                    .and_then(|index| posts.remove(index))
                            };
                            if let Some(post) = post {
                                if msg.status() >= 300 || business_status.is_some_and(|value| value != 0) {
                                    if crate::wifi_iap2::reject_command(post.link, post.generation) {
                                        crate::emit_log(&format!("WIFI-IAP#{}: current command rejected generation={} RTSP#{trace_id} CSeq={c} status={} business_status={business_status:?}",
                                            post.link, post.generation, msg.status()));
                                    }
                                } else if msg.status() == 200 && !*retired.borrow() && msg.body.starts_with(&[0xff]) {
                                    session_end.iap_ingress.queue_link_payload(post.link, post.generation,
                                        event_trace.is_some(), &msg.body);
                                }
                            }
                        }
                        let hud = {
                            let mut replies = hud_replies.lock();
                            replies.iter().position(|(seq, _)| *seq == c)
                                .and_then(|index| replies.remove(index)).map(|(_, trace)| trace)
                        };
                        let library = if session_end.trace_library.load(Ordering::Acquire) {
                            let mut posts = session_end.library_posts.lock();
                            posts.iter().position(|p| p.channel == trace_id && p.cseq == c)
                                .and_then(|i| posts.remove(i))
                        } else { None };
                        let map_suggestion = {
                            let mut replies = session_end.map_suggestion_replies.lock();
                            replies.iter().position(|entry| *entry == (trace_id, c))
                                .and_then(|index| replies.remove(index)).is_some()
                        };
                        if map_suggestion {
                            let empty_plist = body.as_ref().and_then(crate::bplist::Value::as_dict).is_some_and(|dict| dict.is_empty());
                            crate::emit_log(&format!("CLUSTER: suggestUI response RTSP#{trace_id} CSeq={c} status={} business_status={business_status:?} empty_plist={empty_plist} body={}B; selection separate", msg.status(), msg.body.len()));
                        } else if let Some(post) = library {
                            post.log(&format!("result=rtsp_reply status={} business_status={business_status:?}; link ACK separate", msg.status()));
                        } else if let Some(hud) = hud {
                            crate::emit_log(&format!("HUD {hud} RTSP#{trace_id} CSeq={c} response status={} business_status={business_status:?} body={}B",
                                msg.status(), msg.body.len()));
                        } else if !probe_setup && (msg.status() != 200 || business_status.is_some_and(|s|s != 0) || unsolicited_responses <= 128) {
                            crate::emit_log(&format!("RTSP#{trace_id} async RX CSeq={c} status={} business_status={business_status:?} body={}B; link ACK separate", msg.status(), msg.body.len()));
                        }
                    }
                }
                continue;
            }
            if session_end.matches_teardown(&msg) {
                if let Ok(permit) = teardowns.try_reserve() {
                    permit.send((msg, session_end.begin_teardown()));
                    teardown_queued = true;
                    retired.send_replace(true);
                    deferred.clear();
                    backlog_deadline = None;
                }
                continue;
            }
            if *retired.borrow() { continue; }
            let kind = command.as_ref().and_then(|body| body.get("type")?.as_str());
            if let (Some(kind), Some(body)) = (kind, command.as_ref()) {
                // Gate the instrument selection only. Replayed requests still reach the ACK writer.
                session_end.cluster_ingress.queue(kind, body, msg.received_at, || {
                    msg.cseq().is_none_or(|cseq| instrument_selections.record(cseq))
                });
                if let Some(bytes) = crate::wifi_iap2::command_bytes(body) {
                    // Both sockets share the end state. Hold the gate through admission
                    // while the TEARDOWN ACK is allowed to finish on either socket.
                    let status = session_end.status.borrow();
                    if status.state == SessionEndState::Live {
                        session_end.iap_ingress.queue(event_trace.is_some(), bytes);
                    }
                }
            }
            let ui_type = match kind {
                Some("requestUI") => Some("requestUI"),
                Some("changeUIContext") => Some("changeUIContext"),
                _ => None,
            };
            let budget = request_budget.clone().try_acquire_many_owned((head_len + msg.body.len()) as u32);
            if let Ok(budget) = budget {
                let audio_mode = if kind == Some("changeModes") && session_end.bmw_audio_diagnostics.get().is_some() {
                    command.as_ref().and_then(crate::resource_trace::AudioModeRequest::from_change_modes)
                        .map(|mode| (received_ns, mode))
                } else { None };
                let request = InboundRequest { message: msg, ui_type, mode_change, audio_mode, _budget: budget };
                if deferred.is_empty() {
                    match requests.try_send(request) {
                        Ok(()) => continue,
                        Err(mpsc::error::TrySendError::Full(request)) => deferred.push_back(request),
                        Err(mpsc::error::TrySendError::Closed(_)) => return teardown_queued,
                    }
                    backlog_deadline = Some(tokio::time::Instant::now() + INBOUND_ACK_BACKLOG_WAIT);
                    continue;
                }
                if deferred.len() < INBOUND_ACK_QUEUE {
                    deferred.push_back(request);
                    continue;
                }
            }
            // Beyond the bounded read-ahead, retire ordinary work and allow the final control
            // messages or FIN to arrive before the backlog deadline closes the transport.
            retired.send_replace(true);
            deferred.clear();
            backlog_deadline.get_or_insert_with(|| tokio::time::Instant::now() + INBOUND_ACK_BACKLOG_WAIT);
        }
        for (reply, msg, raw_head) in responses {
            let _ = reply.tx.send((msg, raw_head));
        }
    }
    teardown_queued
}

async fn dispatch_requests(
    mut requests: mpsc::Receiver<InboundRequest<'_>>, mut teardowns: mpsc::Receiver<InboundTeardown<'_>>,
    write: &SharedWrite, cipher: &SharedCipher,
    inbound_tx: &mpsc::UnboundedSender<RtspMessage>, trace_id: u64, reply: Option<&CommandReply>,
    view_areas: &SharedViewAreas, mut retired: watch::Receiver<bool>, session_end: &SessionEnd,
) {
    let mut inbound_requests = 0u64;
    let mut rejected_requests = 0u64;
    let mut accepted_trace = 0u64;
    let mut rejected_trace = 0u64;
    loop {
        let ordinary_live = !*retired.borrow();
        let InboundRequest { message: mut msg, ui_type, mode_change, audio_mode, _budget } = tokio::select! {
            biased;
            Some((msg, mut ack)) = teardowns.recv() => {
                let cseq = msg.cseq();
                let result = tokio::time::timeout(Duration::from_secs(1), async {
                    let mut writer = write.lock().await;
                    respond(&mut writer, cipher, msg.response_protocol(), cseq, 200, "OK", &[], None).await
                }).await;
                match result {
                    Ok(Ok(())) => {
                        crate::emit_log(&format!("RTSP#{trace_id}: peer TEARDOWN ACK written CSeq={cseq:?} status=200"));
                        ack.written = true;
                        drop(ack);
                        let _ = inbound_tx.send(msg);
                    }
                    Ok(Err(error)) => crate::emit_log(&format!("RTSP#{trace_id}: peer TEARDOWN ACK failed CSeq={cseq:?}: {error}")),
                    Err(_) => crate::emit_log(&format!("RTSP#{trace_id}: peer TEARDOWN ACK timeout CSeq={cseq:?}")),
                }
                continue;
            }
            Some(request) = requests.recv(), if ordinary_live => request,
            else => break,
        };
        if *retired.borrow() { continue; }
        let cseq = msg.cseq();
        let protocol = msg.response_protocol();
        let validation = validate_inbound_command(&msg, view_areas.get(), Some(&session_end.cluster_ingress));
        inbound_requests += 1;
        if validation.is_err() { rejected_requests += 1; }
        let trace_count=if validation.is_err() { &mut rejected_trace } else { &mut accepted_trace };
        if *trace_count < 32 {
            *trace_count += 1;
            let status=validation.as_ref().err().map(|v|v.0).unwrap_or(200);
            crate::emit_log(&format!("RTSP#{trace_id} IN request={inbound_requests} {} CSeq={cseq:?} validation_status={status}; pre-dispatch, response write separate",inbound_command_metadata(&msg)));
        }
        if let Err((status, reason)) = validation {
            if let Err(error) = respond_ordinary(write, cipher, &mut retired, protocol, cseq, status, reason, &[], None).await {
                crate::emit_log(&format!("RTSP#{trace_id}: rejection write failed CSeq={cseq:?} status={status}: {error}"));
            }
            continue;
        }
        let resource = mode_change.as_ref().and_then(|update| update.change.as_ref());
        let mut handler = reply.or_else(|| mode_change.as_ref()?.control_reply.as_ref());
        let early;
        if handler.is_none() && resource.is_some() {
            // Only post-SETUP AIBox screen changes can be queued before the
            // handler exists. Wait on the ACK worker, never on the socket
            // reader or writer. This also preserves order against the event.
            let Some(ready) = session_end.aibox_setup.get() else { continue; };
            if session_end.control_resource_reply.get().is_none() {
                tokio::select! {
                    biased;
                    _ = retired.wait_for(|retired| *retired) => continue,
                    _ = ready.notified() => (),
                }
            }
            early = session_end.control_resource_reply.get().and_then(std::sync::Weak::upgrade);
            handler = early.as_ref();
            if handler.is_none() { continue; }
        }
        let (body, mirrored) = if let Some(change) = resource {
            tokio::select! {
                biased;
                _ = retired.wait_for(|retired| *retired) => continue,
                result = session_end.apply_resource_change(change, || {
                    (handler.and_then(|f| f(&mut msg)).unwrap_or_default(), msg.main_audio_return)
                }) => result,
            }
        } else {
            (handler.and_then(|f| f(&mut msg)).unwrap_or_default(), false)
        };
        let resource_change = resource.is_some();
        let native_navigation = mode_change.as_ref().is_some_and(|update| update.navigation);
        let log_audio_mode = |result: &io::Result<bool>| {
            if let (Some((received_ns, mode)), Some(diag)) = (&audio_mode, session_end.bmw_audio_diagnostics.get()) {
                let control_id = diag.control_id;
                let ack = match result { Ok(true) => "written", Ok(false) => "retired", Err(_) => "write_failed" };
                let socket = if control_id == trace_id { "control" } else { "event" };
                let ack_mono_ns = matches!(result, Ok(true)).then(crate::timing::monotonic_nanos);
                diag.offer(format!(
                    "BMW-AUDIO-ROUTE: control=RTSP#{control_id} socket=RTSP#{trace_id} ingress={socket} CSeq={cseq:?} rx_mono_ns={received_ns} ack_mono_ns={ack_mono_ns:?} changeModes ack={ack} mirrored={mirrored} {}",
                    mode.describe(&body)));
            }
        };
        if let Some(ui_type) = ui_type {
            // Finish the UI command's acknowledgement before feedback can be scheduled.
            // iAP and touch keep their existing immediate dispatch path below.
            match respond_ordinary(write, cipher, &mut retired, protocol, cseq, 200, "OK", &body, None).await {
                Ok(true) => {
                    crate::emit_log(&format!("RTSP#{trace_id}: UI response TCP written type={ui_type} CSeq={cseq:?} status=200 body={}B",body.len()));
                    if !*retired.borrow() { let _ = inbound_tx.send(msg); }
                }
                Ok(false) => (),
                Err(error) => crate::emit_log(&format!("RTSP#{trace_id}: UI response failed type={ui_type} CSeq={cseq:?}: {error}")),
            }
        } else if body.is_empty() && !native_navigation {
            // Touch/iAP delivery remains immediate; it must not wait for a socket write.
            if !mirrored { let _ = inbound_tx.send(msg); }
            let result = respond_ordinary(write, cipher, &mut retired, protocol, cseq, 200, "OK", &body, None).await;
            log_audio_mode(&result);
            if let Err(error) = result {
                crate::emit_log(&format!("RTSP#{trace_id}: response write failed CSeq={cseq:?}: {error}"));
            }
        } else {
            // Complete changeModes' business reply before dispatch can schedule the next
            // modesChanged. CSeq/status are metadata; never dump private command bodies.
            // A native app3 ACK carries the state applied by this request. A queued native
            // update may still fence other traffic, including the next application claim.
            let mut snapshot = session_end.mode_snapshot(&body, true);
            if let Some(snapshot) = &mut snapshot { snapshot.native_reply = native_navigation; }
            let result = respond_ordinary(write, cipher, &mut retired, protocol, cseq, 200, "OK", &body, snapshot).await;
            let written = matches!(&result, Ok(true));
            if (native_navigation || resource_change) && !written {
                session_end.record_end(if reply.is_some() { RtspEndCause::EventClosed } else { RtspEndCause::ControlClosed });
            }
            drop(mode_change);
            log_audio_mode(&result);
            match result {
                Ok(true) => crate::emit_log(&format!("RTSP#{trace_id}: business response written CSeq={cseq:?} body={}B",body.len())),
                Ok(false) => (),
                Err(error) => crate::emit_log(&format!("RTSP#{trace_id}: business response failed CSeq={cseq:?}: {error}")),
            }
            if !mirrored && !*retired.borrow() && (written || msg.main_audio_return.is_none() &&
                !(resource_change && session_end.aibox_startup.get().is_some())) {
                let _ = inbound_tx.send(msg);
            }
        }
    }
    crate::emit_log(&format!("RTSP#{trace_id} IN summary requests={inbound_requests} rejected={rejected_requests} accepted_samples={accepted_trace}/32 rejected_samples={rejected_trace}/32; iAP delivery counted separately"));
}

fn inbound_command_metadata(message: &RtspMessage) -> String {
    let mut line=message.first_line.split_whitespace();
    let method=match line.next() {Some("POST")=>"POST",Some("GET")=>"GET",Some("OPTIONS")=>"OPTIONS",_=>"other"};
    let target=if line.next()==Some("/command") {"command"}else{"other"};
    let value=crate::bplist::parse_rtsp(&message.body).ok();
    let kind=value.as_ref().and_then(|v|v.get("type")).and_then(crate::bplist::Value::as_str)
        .filter(|s|!s.is_empty() && s.len()<=48 && s.bytes().all(|b|b.is_ascii_alphanumeric() || b==b'_' || b==b'-')).unwrap_or("unparsed_or_nonstandard");
    let iap_bytes=value.as_ref().and_then(crate::wifi_iap2::command_data).map(|data|data.len());
    format!("method={method} target={target} protocol={} type={kind} body={}B iap_bytes={iap_bytes:?}",message.response_protocol(),message.body.len())
}

#[cfg(test)]
mod ingress_metadata_tests {
    use super::*;
    use crate::bplist::{encode,Value};

    #[test]
    fn receiver_compat_control_padding_stays_inside_content_length() {
        let mut bytes = Vec::new();
        for (seq, suffix) in [(1, &b"\r\n\0"[..]), (2, b"xyz"), (3, b"")] {
            let mut body = encode(&Value::dict(vec![("type", Value::str("requestUI"))]));
            body.extend_from_slice(suffix);
            bytes.extend_from_slice(format!("POST /command RTSP/1.0\r\nCSeq: {seq}\r\nContent-Length: {}\r\n\r\n", body.len()).as_bytes());
            bytes.extend_from_slice(&body);
        }
        let commands = parse_rtsp_messages(&mut bytes).unwrap();
        assert_eq!(commands.len(), 3);
        for (msg, seq, result) in [(&commands[0],1,None), (&commands[1],2,Some(400)), (&commands[2],3,None)] {
            assert_eq!(msg.cseq(), Some(seq));
            assert_eq!(validate_inbound_command(msg, None, None).err().map(|e| e.0), result);
        }
        assert!(bytes.is_empty());
    }

    #[test]
    fn rejected_and_accepted_commands_have_metadata_without_private_bodies_or_urls() {
        for (kind,expected) in [("futureCommand",501),("iAPSendMessage",200),("modesChanged",200),("audioZcdStatusChanged",200)] {
            let message=RtspMessage {
                received_at: std::time::Instant::now(),
                response_order: 0,
                hid_screen_grant: None, screen_reset: None,
                main_audio_return: None,
                first_line:"POST /command RTSP/1.0".into(),headers:HashMap::new(),
                body:encode(&Value::dict(vec![("type",Value::str(kind)),("params",Value::dict(vec![
                    ("data",Value::Data(b"PRIVATE_PAYLOAD".to_vec())),("url",Value::str("scheme:PRIVATE_URL")),
                ]))])),
            };
            let validation=validate_inbound_command(&message, None, None);
            assert_eq!(validation.err().map(|v|v.0).unwrap_or(200),expected);
            let note=inbound_command_metadata(&message);
            assert!(note.contains(&format!("type={kind}")));
            assert!(note.contains("target=command"));
            assert!(!note.contains("PRIVATE"));
            assert!(!note.contains("scheme:"));
        }
        let message=RtspMessage {received_at: std::time::Instant::now(),response_order:0,hid_screen_grant:None, screen_reset: None,main_audio_return:None,first_line:"POST /PRIVATE_URL?secret=PRIVATE RTSP/1.0".into(),headers:HashMap::new(),body:b"PRIVATE_BODY".to_vec()};
        let note=inbound_command_metadata(&message);
        assert!(note.contains("target=other"));
        assert!(!note.contains("PRIVATE"));
    }
}

// These branches in the reference firmware only observe parameters and return empty 200.
// They do not grant screen/audio resources, start authentication or launch an arbitrary URL.
pub(crate) fn is_box_observation_command(kind: &str) -> bool {
    matches!(kind,"showUI"|"stopUI"|"setLimitedUI"|"updateDisplayPanels"|"accessoryGiveFocus")
}

// Validate only the command endpoint; other RTSP methods retain their existing behavior.
// Known no-op notifications remain accepted. Parameter rules follow our actual consumers,
// including both HID layouts and optional device UUID, rather than a stricter peer schema.
fn validate_inbound_command<'a>(message: &RtspMessage, areas: Option<&'a crate::display_layout::ViewAreas>,
    instrument: Option<&crate::cluster_screen::Ingress>)
    -> Result<Option<&'a crate::display_layout::Layout>, (u16, &'static str)> {
    use crate::bplist::Value;
    let mut line = message.first_line.split_whitespace();
    if line.next() != Some("POST") || line.next() != Some("/command") { return Ok(None); }
    let bad = (400, "Bad Request");
    let command = crate::bplist::parse_rtsp(&message.body).map_err(|_| bad)?;
    let kind = command.get("type").and_then(Value::as_str).filter(|s| !s.is_empty()).ok_or(bad)?;
    let field = |name: &str| command.get(name).or_else(|| command.get("params").and_then(|p| p.get(name)));
    let valid = match kind {
        "changeMapZoomLevel" => {
            instrument.ok_or((501, "Not Implemented"))?.zoom(&command, message.received_at)?;
            return Ok(None);
        }
        "updateViewArea" => {
            if crate::receiver_ui::display_target(&command).is_err() { return Err(bad); }
            if let Some(valid) = command.get("params").and_then(|p| instrument?.update_area(p, message.received_at)) {
                return if valid { Ok(None) } else { Err(bad) };
            }
            return crate::display_layout::match_update(areas, command.get("params"), crate::emit_log)
                .map(Some).map_err(|_| if areas.is_none() { (501, "Not Implemented") } else { bad });
        }
        "iAPSendMessage" => crate::wifi_iap2::command_data(&command).is_some(),
        "updateVehicleInformation" => crate::receiver_ui::vehicle_flags(&command).is_some(),
        kind if is_box_observation_command(kind) => command.get("params").is_none_or(|p|matches!(p,Value::Dict(_))),
        "hidSendReport" => {
            let report = command.get("hidReport").and_then(Value::as_bytes)
                .or_else(|| command.get("params").and_then(|p| p.get("report")).and_then(Value::as_bytes));
            report.is_some_and(|r| !r.is_empty()) && field("uuid").is_none_or(|id| id.as_str().is_some() || id.as_int().is_some_and(|n| n >= 0))
        }
        "requestSiri" => crate::voice_key::siri_action(&command).is_some(),
        "uiAppearanceUpdate" | "mapAppearanceUpdate" => crate::receiver_ui::appearance(&command).is_some(),
        "accessoryAcquireFocus" => command.get("params").is_none_or(|v| matches!(v, Value::Dict(_))),
        "setNightMode" => crate::receiver_ui::night_command(&command).is_some(),
        "requestUI" | "changeUIContext" | "changeModes" | "forceKeyFrame" |
        "hidSetInputMode" | "ping" | "fps" => true,
        // #497: receiver-pushed modesChanged snapshots and observation-only notifications.
        "modesChanged" | "audioZcdStatusChanged" | "startAudioLatencyMeasurement" |
        "stopAudioLatencyMeasurement" | "SetRouteChangeState" | "speakerIdentification" => {
            command.get("params").is_none_or(|p| matches!(p, Value::Dict(_)))
        }
        _ => return Err((501, "Not Implemented")),
    };
    if valid { Ok(None) } else { Err(bad) }
}

async fn respond_ordinary(write: &SharedWrite, cipher: &SharedCipher, retired: &mut watch::Receiver<bool>,
    protocol: &str, cseq: Option<i32>, status: u16, reason: &str, body: &[u8], snapshot: Option<ModeSnapshot<'_>>,
) -> std::io::Result<bool> {
    let mut writer = tokio::select! {
        biased;
        _ = retired.wait_for(|retired| *retired) => return Ok(false),
        writer = write.lock() => writer,
    };
    // Finish a started encrypted frame before the TEARDOWN writer can use this socket.
    respond(&mut writer, cipher, protocol, cseq, status, reason, body, snapshot).await.map(|()| true)
}

struct ResponseWrite<'a> {
    writer: &'a mut OwnedWriteHalf,
    partial: bool,
}

impl Drop for ResponseWrite<'_> {
    fn drop(&mut self) {
        if self.partial {
            let _ = socket2::SockRef::from(self.writer.as_ref()).shutdown(std::net::Shutdown::Write);
        }
    }
}

async fn respond(write: &mut OwnedWriteHalf, cipher: &SharedCipher, protocol: &str, cseq: Option<i32>,
    status: u16, reason: &str, body: &[u8], snapshot: Option<ModeSnapshot<'_>>,
) -> std::io::Result<()> {
    let encode = |body: &[u8]| {
        let mut head = format!("{protocol} {status} {reason}\r\nContent-Length: {}\r\n", body.len());
        if let Some(c) = cseq { head.push_str(&format!("CSeq: {c}\r\n")); }
        if !body.is_empty() { head.push_str("Content-Type: application/x-apple-binary-plist\r\n"); }
        head.push_str("\r\n");
        let mut plaintext = head.into_bytes();
        plaintext.extend_from_slice(body);
        (plaintext, ())
    };
    let mut response = ResponseWrite { writer: write, partial: false };
    let (written, wire, counter) = if let Some(snapshot) = snapshot {
        let (written, wire, counter, _, ()) = snapshot.write_prefix(response.writer, cipher, None, encode).await?
            .expect("unchecked mode response cannot be withdrawn");
        (written, wire, counter)
    } else {
        let (wire, counter) = preview_wire(cipher, encode(body).0);
        let written = response.writer.write(&wire).await?;
        (written, wire, counter)
    };
    if written == 0 { return Err(io::ErrorKind::WriteZero.into()); }
    response.partial = written < wire.len();
    if let Some(counter) = counter {
        if let Some(cipher) = cipher.lock().as_mut() { cipher.commit_encrypt(counter); }
    }
    response.writer.write_all(&wire[written..]).await?;
    response.partial = false;
    response.writer.flush().await
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ccnc_queued_audio_declaration_uses_current_camera_owner_at_first_write() {
        use crate::{bplist::Value, modes::Modes};
        let session = SessionEnd::default();
        let mut initial = Modes::ccnc_initial(&Value::dict(vec![]), true);
        assert!(initial.claim_ccnc_screen().is_some());
        let modes = Arc::new(Mutex::new(initial));
        assert!(session.modes.set(modes.clone()).is_ok());
        let (_, claim) = modes.lock().audio_claim(true).unwrap();
        let queued = session.mode_snapshot(&claim.declaration(), false).unwrap();
        for transfer in [3, 4] {
            let mut fields = vec![("resourceID", Value::int(1)), ("transferType", Value::int(transfer)),
                ("borrowID", Value::str("parking"))];
            if transfer == 3 {
                fields.extend([("transferPriority", Value::int(500)), ("unborrowConstraint", Value::int(1000))]);
            }
            let mut live = modes.lock();
            assert!(live.change(&Value::dict(vec![("resources", Value::array(vec![Value::dict(fields)]))])));
            let body = queued.encoded(&live, &session.pending_mode_changes.lock());
            let wire = crate::bplist::parse(&body).unwrap();
            let rows = wire.get("params").unwrap().get("resources").unwrap().as_array().unwrap();
            assert_eq!(rows[0].get("entity").unwrap().as_int(), Some(if transfer == 3 { 2 } else { 1 }));
            assert_eq!(rows[0].get("permanentEntity").unwrap().as_int(), Some(1));
            assert_eq!(rows[1].get("entity").unwrap().as_int(), Some(1));
            assert!(!live.audio_owned());
        }
    }

    #[test]
    fn view_area_event_resolves_only_this_displays_declared_index() {
        use crate::bplist::{encode, Value};
        use crate::display_layout::{Rect, ViewAreas};
        let rect = |x, w| Value::dict(vec![("originXPixels", Value::int(x)),
            ("widthPixels", Value::int(w)), ("heightPixels", Value::int(400))]);
        let cropped = Value::dict(vec![("widthPixels", Value::int(700)), ("heightPixels", Value::int(450)),
            ("safeArea", rect(20, 650))]);
        let info = Value::dict(vec![("viewAreas", Value::array(vec![rect(0, 800), cropped]))]);
        let areas = ViewAreas::new(&info, 800, 480, Some("Main"), true, false);
        let event = |uuid, index| RtspMessage { received_at: std::time::Instant::now(), response_order: 0, hid_screen_grant: None, screen_reset: None, main_audio_return: None, first_line: "POST /command RTSP/1.0".into(),
            headers: HashMap::new(), body: encode(&Value::dict(vec![("type", Value::str("updateViewArea")),
                ("params", Value::dict(vec![("uuid", Value::str(uuid)), ("viewAreaIndex", Value::int(index))]))])) };
        let layout = validate_inbound_command(&event("main", 1), Some(&areas), None).unwrap().unwrap();
        assert_eq!(layout.safe, Rect { x: 20, y: 0, w: 650, h: 400 });
        for invalid in [event("aux", 1), event("Main", 2), event("Main", -1)] {
            assert_eq!(validate_inbound_command(&invalid, Some(&areas), None), Err((400, "Bad Request")));
        }
        assert_eq!(validate_inbound_command(&event("Main", 0), None, None), Err((501, "Not Implemented")));
        let missing_params = RtspMessage { body: encode(&Value::dict(vec![("type", Value::str("updateViewArea"))])),
            ..event("Main", 0) };
        assert_eq!(validate_inbound_command(&missing_params, Some(&areas), None), Err((400, "Bad Request")));
        let aux = "acabed80-3883-435c-9260-19128a4c1a79";
        let instrument = Value::dict(vec![("displays", Value::array(vec![
            Value::dict(vec![("type", Value::int(110)), ("uuid", Value::str("Main"))]),
            Value::dict(vec![("type", Value::int(111)), ("uuid", Value::str(aux)), ("widthPixels", Value::int(800)),
                ("heightPixels", Value::int(480)), ("viewAreas", Value::array(vec![rect(0,800), rect(10,600)]))]),
        ]))]);
        let ingress = crate::cluster_screen::Ingress::default();
        ingress.configure_views(&[crate::cluster_screen::Display::declared(&instrument).unwrap()]);
        assert!(matches!(validate_inbound_command(&event(aux, 0), Some(&areas), Some(&ingress)), Ok(None)));
        assert_eq!(validate_inbound_command(&event(aux, 2), Some(&areas), Some(&ingress)), Err((400, "Bad Request")));
        assert!(matches!(validate_inbound_command(&event("main", 1), Some(&areas), Some(&ingress)), Ok(Some(_))));

    }

    async fn box_startup_sequence(kinds: &[&str]) {
        use crate::bplist::{encode,Value};
        for (protocol,encrypted) in [("RTSP/1.0",false),("HTTP/1.1",true)] {
            let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let mut car=tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let (phone,_)=listener.accept().await.unwrap();let(r,w)=phone.into_split();
            let modes=Arc::new(Mutex::new(crate::modes::Modes::from_info(&Value::dict(vec![]),true,true)));
            let before=modes.lock().diagnostics();
            let reply_modes=modes.clone();
            let reply=Arc::new(move |request: &mut RtspMessage| {
                let command=crate::bplist::parse(&request.body).ok()?;
                reply_modes.lock().response(&command, &Default::default()).map(|reply| reply.body)
            });
            let (_channel,mut inbound)=RtspChannel::spawn_with_reply(r,w,encrypted.then(||ControlCipher::new([1;32],[2;32])),Some(reply),Default::default(),None);
            let mut peer_cipher=ControlCipher::new([2;32],[1;32]);
            for (index,kind) in kinds.iter().chain(std::iter::once(&"iAPSendMessage")).enumerate() {
                let last=index==kinds.len();
                let data=if last {vec![0xff,0x55,2,0,0xee,0x10]}else{vec![]};
                let params=if *kind=="iAPSendMessage" {Value::dict(vec![("data",Value::Data(data.clone()))])}else{Value::dict(vec![])};
                let body=encode(&Value::dict(vec![("type",Value::str(kind)),("params",params)]));
                let mut request=format!("POST /command {protocol}\r\nCSeq: {index}\r\nContent-Length: {}\r\n\r\n",body.len()).into_bytes();request.extend_from_slice(&body);
                car.write_all(&if encrypted {peer_cipher.encrypt(&request)}else{request}).await.unwrap();
                let mut wire=Vec::new();let mut plain=Vec::new();let mut chunk=[0;2048];
                let response=loop {
                    let n=tokio::time::timeout(Duration::from_secs(1),car.read(&mut chunk)).await.unwrap().unwrap();assert!(n>0);wire.extend_from_slice(&chunk[..n]);
                    if encrypted {let (bytes,used)=peer_cipher.decrypt(&wire).unwrap();wire.drain(..used);plain.extend(bytes);}else{plain.append(&mut wire);}
                    if let Some(response)=parse_rtsp_messages(&mut plain).unwrap().pop(){break response;}
                };
                assert_eq!(response.first_line,format!("{protocol} 200 OK"),"kind={kind}");
                assert_eq!(response.cseq(),Some(index as i32));assert!(response.body.is_empty());
                let received=tokio::time::timeout(Duration::from_secs(1),inbound.recv()).await.unwrap().unwrap();
                assert_eq!(received.body,body);
                let command=crate::bplist::parse(&received.body).unwrap();
                if last {assert_eq!(crate::wifi_iap2::command_bytes(&command),Some(data.as_slice()));}
                else {assert!(crate::wifi_iap2::command_bytes(&command).is_none(),"notification/empty command must not enter link authentication");}
                assert_eq!(modes.lock().diagnostics(),before,"observation/empty command must not transfer screen or audio");
            }
        }
    }

    #[tokio::test]
    async fn box_empty_iap_envelope_is_acknowledged_before_real_detection() {
        box_startup_sequence(&["iAPSendMessage"]).await;
    }

    #[tokio::test]
    async fn pending_native_audio_orders_distinct_borrows_and_skips_cancelled_requests() {
        use crate::bplist::Value;
        let session = SessionEnd::default();
        let handler: CommandReply = Arc::new(|_| None);
        assert!(session.control_resource_reply.set(Arc::downgrade(&handler)).is_ok());
        let borrow = |id| Value::dict(vec![("type", Value::str("changeModes")), ("params", Value::dict(vec![
            ("resources", Value::array(vec![Value::dict(vec![
                ("resourceID", Value::int(2)), ("transferType", Value::int(3)), ("borrowID", Value::int(id)),
                ("transferPriority", Value::int(500)), ("unborrowConstraint", Value::int(100)),
            ])])),
        ]))]);
        let first = session.register_mode_change(&borrow(7), true).unwrap();
        let second = session.register_mode_change(&borrow(8), false).unwrap();
        let cancelled = session.register_mode_change(&borrow(9), true).unwrap();
        let last = session.register_mode_change(&borrow(7), false).unwrap();
        let waiting = session.apply_resource_change(second.change.as_ref().unwrap(), || (vec![8], None));
        tokio::pin!(waiting);
        tokio::select! {
            biased;
            _ = &mut waiting => panic!("control overtook an earlier event"),
            _ = tokio::task::yield_now() => (),
        }
        assert_eq!(session.apply_resource_change(first.change.as_ref().unwrap(), || (vec![7], None)).await, (vec![7], false));
        assert_eq!(waiting.await, (vec![8], false));
        drop(cancelled);
        let result = session.apply_resource_change(last.change.as_ref().unwrap(), || (vec![10], None));
        assert_eq!(tokio::time::timeout(Duration::from_secs(1), result).await.unwrap(), (vec![10], false));
    }

    #[tokio::test]
    async fn pending_native_take_fences_the_confirmed_navigation_write() {
        use crate::bplist::Value;
        let fixture = crate::screen_resource::tests::Fixture::new(crate::modes::Modes::initial()).await;
        let control = &fixture.session.control;
        let modes = Arc::new(Mutex::new(crate::modes::Modes::initial()));
        control.bind_modes(modes.clone());
        let lease = {
            let mut modes = modes.lock();
            let (claim, lease) = modes.navigation_begin().unwrap();
            assert!(modes.commit_aux(&claim));
            lease
        };
        *control.navigation_confirmation.lock() = Some((7, lease));
        assert_eq!(control.with_confirmed_navigation(7, || 1), Some(1));
        let grant = control.with_navigation_grant(7, None, |grant| grant).unwrap();
        assert_eq!(control.with_navigation_grant(7, Some(grant), |_| 1), Some(1));
        assert!(control.with_navigation_grant(7, Some(grant + 1), |_| panic!("foreign grant admitted")).is_none());
        let take = Value::dict(vec![("type", Value::str("changeModes")), ("params", Value::dict(vec![
            ("appStates", Value::array(vec![Value::dict(vec![("appStateID", Value::int(3)), ("state", Value::Bool(true))])])),
        ]))]);
        let pending = control.session_end.register_mode_change(&take, true).unwrap();
        assert!(control.with_confirmed_navigation(7, || panic!("replay passed a pending native take")).is_none());
        assert!(control.with_navigation_grant(7, Some(grant), |_| panic!("lane reference passed native take")).is_none());
        assert!(control.with_instrument_navigation(&modes.lock(), Some(7),
            |_| panic!("instrument suggestion passed a pending native take")).is_none());
        drop(pending);
        assert_eq!(control.with_confirmed_navigation(7, || 1), Some(1));
        let audio = Value::dict(vec![("type", Value::str("changeModes")), ("params", Value::dict(vec![
            ("resources", Value::array(vec![Value::dict(vec![
                ("resourceID", Value::int(2)), ("transferType", Value::int(1)),
            ])])),
        ]))]);
        let control_update = control.session_end.register_mode_change(&audio, false).unwrap();
        let event_update = control.session_end.register_mode_change(&audio, true).unwrap();
        assert!(control.without_pending_mode_change(|| panic!("sent stale audio owner")).is_none());
        assert_eq!(control.with_confirmed_navigation(7, || 1), Some(1));
        assert_eq!(control.with_instrument_navigation(&modes.lock(), Some(7), |ok| ok), Some(true));
        drop(event_update);
        assert!(control.without_pending_mode_change(|| 1).is_none());
        drop(control_update);
        assert_eq!(control.without_pending_mode_change(|| 1), Some(1));
        let _teardown = control.session_end.begin_teardown();
        assert!(control.with_confirmed_navigation(7, || panic!("replay passed TEARDOWN")).is_none());
    }

    #[tokio::test]
    async fn box_observation_notifications_do_not_block_following_detection() {
        box_startup_sequence(&["showUI","stopUI","setLimitedUI","updateDisplayPanels","accessoryGiveFocus"]).await;
    }

    #[test]
    fn http_status_lines_are_responses_rather_than_commands() {
        for protocol in ["HTTP/1.0","HTTP/1.1","RTSP/1.0"] {
            let mut wire=format!("{protocol} 200 OK\r\nCSeq: 7\r\nContent-Length: 0\r\n\r\n").into_bytes();
            let response=parse_rtsp_messages(&mut wire).unwrap().pop().unwrap();
            assert!(response.is_response(),"{}",response.first_line);
            assert_eq!(response.status(),200);
            assert_eq!(response.cseq(),Some(7));
        }
    }

    #[tokio::test]
    async fn http_reply_resolves_pending_request_without_dispatch_as_a_command() {
        let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client=tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer,_)=listener.accept().await.unwrap();let(r,w)=client.into_split();
        let (channel,mut inbound)=RtspChannel::spawn(r,w,None);
        let server=crate::callback_context::spawn(async move {
            let mut buffer=Vec::new();let mut chunk=[0;1024];
            let request=loop {
                let n=peer.read(&mut chunk).await.unwrap();assert!(n>0);buffer.extend_from_slice(&chunk[..n]);
                if let Some(request)=parse_rtsp_messages(&mut buffer).unwrap().pop(){break request;}
            };
            peer.write_all(format!("HTTP/1.1 200 OK\r\nCSeq: {}\r\nContent-Length: 2\r\n\r\nok",request.cseq().unwrap()).as_bytes()).await.unwrap();
        });
        let reply=channel.request("POST","/feedback",&[],"application/octet-stream",&[],Duration::from_secs(1)).await.unwrap();
        assert_eq!(reply.status(),200);assert_eq!(reply.body,b"ok");
        assert!(inbound.try_recv().is_err());server.await.unwrap();
    }

    #[tokio::test]
    async fn realtime_flush_carries_the_cut_and_withdraws_before_writing() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let (read, write) = client.into_split();
        let (control, _inbound) = RtspChannel::spawn(read, write, None);
        let cut = crate::realtime_flush::Cut {
            playback_boundary: false,
            stream: crate::audio_pacing::StreamId { rtsp: control.trace_id(), stream_id: 82,
                setup_accepted_at: std::time::Instant::now() },
            grant: 1, playback_generation: 2, seq: 0, ts: u32::MAX, issued: std::time::Instant::now(),
        };
        assert!(matches!(control.flush_realtime_audio(cut, &|_| None).await, Err(RequestError::Withdrawn)));
        let writer = control.write.lock().await;
        assert!(matches!(control.flush_realtime_audio(cut, &|write| Some(write())).await, Err(RequestError::Withdrawn)));
        drop(writer);
        let server = async {
            let mut wire = Vec::new();
            let request = loop {
                assert_ne!(peer.read_buf(&mut wire).await.unwrap(), 0);
                if let Some(message) = parse_rtsp_messages(&mut wire).unwrap().pop() { break message; }
            };
            assert_eq!(request.first_line, "FLUSH / RTSP/1.0");
            assert_eq!(request.headers.get("rtp-info").unwrap(), "seq=0;rtptime=4294967295");
            assert!(request.body.is_empty());
            peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nRTP-Info: rtptime=4294967294\r\nContent-Length: 0\r\n\r\n",
                request.cseq().unwrap()).as_bytes()).await.unwrap();
        };
        let (reply, ()) = tokio::time::timeout(Duration::from_secs(1), async {
            tokio::join!(control.flush_realtime_audio(cut, &|write| Some(write())), server)
        }).await.unwrap();
        let reply = reply.unwrap();
        assert_eq!(reply.status(), 200);
        assert_eq!(crate::realtime_flush::reported_position(&reply.headers["rtp-info"]), Some(u32::MAX - 1));
    }

    #[tokio::test]
    async fn metrics_skips_a_busy_writer_and_a_pending_sample_does_not_block_feedback() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let (read, write) = client.into_split();
        let (control, _inbound) = RtspChannel::spawn(read, write, None);
        let writer = control.write.lock().await;
        assert!(matches!(control.request_metrics().await, Err(RequestError::Withdrawn)));
        drop(writer);
        let server = async {
            let mut wire = Vec::new();
            let mut requests = Vec::new();
            while requests.len() < 2 {
                assert_ne!(peer.read_buf(&mut wire).await.unwrap(), 0);
                requests.extend(parse_rtsp_messages(&mut wire).unwrap());
            }
            assert_eq!(requests[0].first_line, "POST /metrics RTSP/1.0");
            assert!(requests[0].body.is_empty());
            assert_eq!(requests[1].first_line, "POST /feedback RTSP/1.0");
            // Answer heartbeat first while the optional metrics request is still pending.
            for (request, status) in [(&requests[1], "200 OK"), (&requests[0], "404 Not Found")] {
                peer.write_all(format!("RTSP/1.0 {status}\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n",
                    request.cseq().unwrap()).as_bytes()).await.unwrap();
            }
        };
        let (metrics, feedback, ()) = tokio::time::timeout(Duration::from_secs(3), async {
            tokio::join!(biased; control.request_metrics(), control.request_feedback(None), server)
        }).await.unwrap();
        assert_eq!(metrics.unwrap().status(), 404);
        assert_eq!(feedback.unwrap().status(), 200);
    }

    #[tokio::test]
    async fn iap_command_ack_matches_request_protocol_without_changing_payload_or_validation() {
        use crate::bplist::{encode,Value};
        for protocol in ["RTSP/1.0","HTTP/1.1","HTTP/1.0"] {
            for encrypted in [false,true] {
                for (kind,valid,status) in [("iAPSendMessage",true,200),("iAPSendMessage",false,400),("futureCommand",true,501)] {
                    let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
                    let mut car=tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
                    let (phone,_)=listener.accept().await.unwrap();let(r,w)=phone.into_split();
                    let cipher=encrypted.then(||ControlCipher::new([1;32],[2;32]));
                    let (_channel,mut inbound)=RtspChannel::spawn(r,w,cipher);
                    let marker=vec![0xff,0x55,2,0,0xee,0x10];
                    let params=if valid {Value::dict(vec![("data",Value::Data(marker.clone()))])}else{Value::dict(vec![])};
                    let body=encode(&Value::dict(vec![("type",Value::str(kind)),("params",params)]));
                    let sequence=if encrypted {"CSeq: 7\r\n"}else{""};
                    let mut request=format!("POST /command {protocol}\r\n{sequence}Content-Length: {}\r\n\r\n",body.len()).into_bytes();request.extend_from_slice(&body);
                    let mut peer_cipher=ControlCipher::new([2;32],[1;32]);
                    let wire=if encrypted {peer_cipher.encrypt(&request)}else{request};
                    car.write_all(&wire).await.unwrap();
                    let mut buffer=Vec::new();let mut chunk=[0;2048];
                    let response=loop {
                        let n=tokio::time::timeout(Duration::from_secs(1),car.read(&mut chunk)).await.unwrap().unwrap();assert!(n>0);
                        buffer.extend_from_slice(&chunk[..n]);
                        let parsed=if encrypted {peer_cipher.decrypt(&buffer).unwrap().0}else{buffer.clone()};
                        if let Some(response)=parse_rtsp_messages(&mut parsed.clone()).unwrap().pop() {break response;}
                    };
                    assert_eq!(response.first_line,format!("{protocol} {status} {}",match status{200=>"OK",400=>"Bad Request",_=>"Not Implemented"}));
                    assert_eq!(response.cseq(),encrypted.then_some(7));
                    if status==200 {
                        let delivered=tokio::time::timeout(Duration::from_secs(1),inbound.recv()).await.unwrap().unwrap();
                        assert_eq!(delivered.body,body);
                        assert_eq!(crate::wifi_iap2::command_bytes(&crate::bplist::parse(&delivered.body).unwrap()),Some(marker.as_slice()));
                    }else{assert!(inbound.try_recv().is_err());}
                }
            }
        }
    }

    #[tokio::test]
    async fn absolute_session_uri_is_immutable_reused_and_preserves_encrypted_transactions() {
        use crate::bplist::{self,Value};
        for session_id in [None,Some(7u64),Some(8u64)] {
            let session=bplist::encode(&Value::dict(vec![("features",Value::array(vec![Value::str("hevc")])),("timingPort",Value::int(12345))]));
            let screen=crate::airplay::build_screen_setup_with_latency(987,"display",75);
            let teardown=bplist::encode(&Value::dict(vec![("streams",Value::array(vec![Value::dict(vec![("type",Value::int(110))])]))]));
            let cases=vec![("SETUP","/setup",session),("SETUP","/",screen),("RECORD","/",vec![]),
                ("TEARDOWN","/",teardown),("TEARDOWN","/",bplist::encode(&Value::dict(vec![("streams",Value::Array(vec![]))]))),
                ("SETUP","rtsp://[fe80::1]:7000/",b"audio unchanged".to_vec()),("POST","/command",b"command unchanged".to_vec()),("GET","/info",vec![])];
            let expected=cases.clone();
            let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let client=tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let(mut peer,_)=listener.accept().await.unwrap();let(r,w)=client.into_split();
            let(channel,_)=RtspChannel::spawn(r,w,Some(ControlCipher::new([1;32],[2;32])));
            if let Some(id)=session_id {
                channel.set_session_uri(crate::rtsp_uri::SessionUri::new("fe80::1%wlan0",id).unwrap()).unwrap();
                assert!(channel.set_session_uri(crate::rtsp_uri::SessionUri::new("192.0.2.2",999).unwrap()).is_err());
            }
            let server=crate::callback_context::spawn(async move {
                let mut cipher=ControlCipher::new([2;32],[1;32]);let mut wire=vec![];let mut plain=vec![];
                for (index,(method,path,body)) in expected.into_iter().enumerate() {
                    let request=loop {
                        let mut buf=[0;4096];let n=peer.read(&mut buf).await.unwrap();assert!(n>0);wire.extend_from_slice(&buf[..n]);
                        let(decoded,used)=cipher.decrypt(&wire).unwrap();wire.drain(..used);plain.extend(decoded);
                        if let Some(msg)=parse_rtsp_messages(&mut plain).unwrap().pop(){break msg;}
                    };
                    let target=match session_id {Some(id) if index<5=>format!("rtsp://[fe80::1%25wlan0]/{id}"),_=>path.to_string()};
                    assert_eq!(request.first_line,format!("{method} {target} RTSP/1.0"));
                    assert_eq!(request.body,body);assert_eq!(request.cseq(),Some(index as i32+1));
                    assert_eq!(request.headers.get("user-agent").map(String::as_str),Some("AirPlay/770.8.1"));
                    peer.write_all(&cipher.encrypt(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n",request.cseq().unwrap()).as_bytes())).await.unwrap();
                }
            });
            for (method,path,body) in cases {assert_eq!(channel.request(method,path,&body,"application/x-apple-binary-plist",&[],Duration::from_secs(2)).await.unwrap().status(),200);}
            server.await.unwrap();
        }
    }

    #[test]
    fn framing_rejects_invalid_and_oversized_lengths_without_consuming_input() {
        for length in ["-1".to_string(), "+1".into(), "NaN".into(), usize::MAX.to_string(),
                       (MAX_RTSP_BODY + 1).to_string(), "99999999999999999999999999999".into()] {
            let mut bytes = format!("RTSP/1.0 200 OK\r\nContent-Length: {length}\r\n\r\n").into_bytes();
            let original = bytes.clone();
            assert!(parse_rtsp_messages(&mut bytes).is_err(), "length={length}");
            assert_eq!(bytes, original);
        }
        let mut conflict = b"RTSP/1.0 200 OK\r\nContent-Length: 0\r\ncontent-length: 5\r\n\r\n".to_vec();
        assert!(parse_rtsp_messages(&mut conflict).is_err());
        assert!(parse_rtsp_messages(&mut vec![b'x'; MAX_RTSP_HEADER + 1]).is_err());
    }

    #[test]
    fn fragmented_bodies_and_pipelined_messages_keep_framing() {
        let mut bytes = b"RTSP/1.0 200 OK\r\nCSeq: 7\r\nContent-Length: 5\r\n\r\nhe".to_vec();
        assert!(parse_rtsp_messages(&mut bytes).unwrap().is_empty());
        bytes.extend_from_slice(b"lloRTSP/1.0 200 OK\r\nCSeq: 8\r\n\r\npartial");
        let messages = parse_rtsp_messages(&mut bytes).unwrap();
        assert_eq!(messages.len(), 2);
        assert_eq!(messages[0].body, b"hello");
        assert_eq!(messages[1].cseq(), Some(8));
        assert_eq!(bytes, b"partial");
    }

    #[tokio::test]
    async fn malformed_response_wakes_pending_transaction_without_timeout() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let phone = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut car, _) = listener.accept().await.unwrap();
        let (r, w) = phone.into_split();
        let (channel, _) = RtspChannel::spawn(r, w, None);
        let peer = crate::callback_context::spawn(async move {
            let mut request = [0; 4096];
            assert!(car.read(&mut request).await.unwrap() > 0);
            car.write_all(b"RTSP/1.0 200 OK\r\nCSeq: 1\r\nContent-Length: -1\r\n\r\n").await.unwrap();
            // Keep TCP open: prompt failure must come from parsing, not EOF.
            tokio::time::sleep(Duration::from_secs(2)).await;
        });
        let result = tokio::time::timeout(Duration::from_secs(1), channel.request(
            "GET", "/info", &[], "", &[], Duration::from_secs(30)
        )).await.expect("invalid response must wake its waiter");
        assert!(result.unwrap_err().contains("控制通道已关闭"));
        assert!(channel.is_closed());
        assert!(channel.pending.lock().is_empty());
        peer.abort();
    }


    #[tokio::test]
    async fn inbound_commands_reject_malformed_and_unknown_without_dispatch() {
        use crate::bplist::{encode, Value};
        let mut cases = vec![
            ("POST /command RTSP/1.0", b"broken".to_vec(), 400),
            ("POST /command RTSP/1.0", encode(&Value::array(vec![])), 400),
            ("POST /command RTSP/1.0", encode(&Value::dict(vec![])), 400),
            ("POST /command RTSP/1.0", encode(&Value::dict(vec![("type", Value::int(3))])), 400),
            ("POST /command RTSP/1.0", encode(&Value::dict(vec![("type", Value::str("futureCommand"))])), 501),
            ("OPTIONS * RTSP/1.0", vec![], 200),
            ("POST /command-extra RTSP/1.0", b"opaque".to_vec(), 200),
        ];
        for kind in ["iAPSendMessage", "hidSendReport", "requestUI", "changeUIContext", "changeModes",
            "requestSiri", "setNightMode", "updateVehicleInformation", "uiAppearanceUpdate", "mapAppearanceUpdate", "forceKeyFrame", "hidSetInputMode", "ping", "fps"] {
            let params = match kind {
                "iAPSendMessage" => Value::dict(vec![("data",Value::Data(vec![1]))]),
                "hidSendReport" => Value::dict(vec![("report",Value::Data(vec![1]))]),
                "requestSiri" => Value::dict(vec![("siriAction",Value::int(2))]),
                "uiAppearanceUpdate" | "mapAppearanceUpdate" => Value::dict(vec![
                    ("uuid", Value::str("panel")), ("appearanceMode", Value::int(1)), ("appearanceSetting", Value::int(0)),
                ]),
                "setNightMode" => Value::dict(vec![("nightMode",Value::bool(true))]),
                "updateVehicleInformation" => Value::dict(vec![("vehicleInformation", Value::dict(vec![
                    ("NavigationAidedDriving", Value::dict(vec![("active", Value::bool(true))])),
                ]))]),
                _ => Value::dict(vec![]),
            };
            cases.push(("POST /command RTSP/1.0", encode(&Value::dict(vec![("type",Value::str(kind)),("params",params)])), 200));
        }
        for (kind, params) in [
            ("iAPSendMessage", Value::dict(vec![])),
            ("iAPSendMessage", Value::dict(vec![("data",Value::str("invalid"))])),
            ("iAPSendMessage", Value::dict(vec![("data",Value::Data(vec![0;65536]))])),
            ("hidSendReport", Value::dict(vec![])),
            ("hidSendReport", Value::dict(vec![("report",Value::str("invalid"))])),
            ("requestSiri", Value::dict(vec![("siriAction",Value::int(99))])),
            ("requestSiri", Value::dict(vec![("siriAction",Value::str("2.0"))])),
            ("requestSiri", Value::dict(vec![("siriAction",Value::str("4"))])),
            ("mapAppearanceUpdate", Value::dict(vec![("appearanceMode", Value::int(1))])),
            ("uiAppearanceUpdate", Value::dict(vec![("uuid", Value::str("panel")), ("appearanceMode", Value::int(2))])),
            ("uiAppearanceUpdate", Value::dict(vec![("uuid", Value::str("panel")), ("appearanceMode", Value::str("1"))])),
            ("setNightMode", Value::dict(vec![])),
            ("setNightMode", Value::dict(vec![("nightMode", Value::str("unknown"))])),
            ("updateVehicleInformation", Value::dict(vec![])),
            ("updateVehicleInformation", Value::dict(vec![("vehicleInformation", Value::str("invalid"))])),
        ] {
            cases.push(("POST /command RTSP/1.0",encode(&Value::dict(vec![("type",Value::str(kind)),("params",params)])),400));
        }
        for kind in ["showUI","stopUI","setLimitedUI","updateDisplayPanels","accessoryGiveFocus"] {
            cases.push(("POST /command RTSP/1.0",encode(&Value::dict(vec![("type",Value::str(kind)),("params",Value::str("not-a-dictionary"))])),400));
        }
        for (fields, status) in [
            (vec![("type",Value::str("hidSendReport")),("hidReport",Value::Data(vec![1])),("uuid",Value::str("touch"))],200),
            (vec![("type",Value::str("hidSendReport")),("hidReport",Value::Data(vec![1])),("uuid",Value::int(1))],200),
            (vec![("type",Value::str("requestSiri")),("siriAction",Value::int(3))],200),
            (vec![("type",Value::str("requestSiri")),("siriAction",Value::str("3"))],200),
            (vec![("type",Value::str("requestSiri")),("params",Value::dict(vec![("siriAction",Value::str(" 2 "))]))],200),
            (vec![("type",Value::str("requestSiri")),("siriAction",Value::int(2)),
                ("params",Value::dict(vec![("siriAction",Value::str("invalid"))]))],400),
            (vec![("type",Value::str("setNightMode")),("nightMode",Value::int(0))],200),
            (vec![("type",Value::str("setNightMode")),("nightMode",Value::str(" DAY "))],200),
            (vec![("type",Value::str("setNightMode")),("nightMode",Value::str("invalid")),
                ("params",Value::dict(vec![("nightMode",Value::str("true"))]))],200),
        ] { cases.push(("POST /command RTSP/1.0",encode(&Value::dict(fields)),status)); }
        for (id, status) in [(Value::str("touch"),200),(Value::int(0),200),(Value::int(1),200),
            (Value::int(-1),400),(Value::Data(vec![1]),400),(Value::bool(true),400)] {
            for nested in [false,true] {
                let mut fields = vec![("type",Value::str("hidSendReport"))];
                if nested { fields.push(("params",Value::dict(vec![("report",Value::Data(vec![1])),("uuid",id.clone())]))); }
                else { fields.extend([("hidReport",Value::Data(vec![1])),("uuid",id.clone())]); }
                cases.push(("POST /command RTSP/1.0",encode(&Value::dict(fields)),status));
            }
        }
        cases.push(("POST /command RTSP/1.0",encode(&Value::dict(vec![("type",Value::str("setNightMode")),
            ("nightMode",Value::str("invalid")),("params",Value::dict(vec![("nightMode",Value::bool(true))]))])),200));
        for (line, body, status) in cases {
            let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let mut car = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let (phone, _) = listener.accept().await.unwrap();
            let (r,w) = phone.into_split();
            let (_channel, mut inbound) = RtspChannel::spawn(r,w,None);
            car.write_all(format!("{line}\r\nCSeq: 23\r\nContent-Length: {}\r\n\r\n",body.len()).as_bytes()).await.unwrap();
            car.write_all(&body).await.unwrap();
            let mut buffer = Vec::new(); let mut chunk = [0;1024];
            let response = loop {
                let n = tokio::time::timeout(Duration::from_secs(1),car.read(&mut chunk)).await.unwrap().unwrap();
                assert!(n>0); buffer.extend_from_slice(&chunk[..n]);
                if let Some(message) = parse_rtsp_messages(&mut buffer).unwrap().pop() { break message; }
            };
            assert_eq!(response.status(),status,"{line} body={body:?}");
            assert_eq!(response.cseq(),Some(23));
            assert!(response.body.is_empty());
            if status == 200 { assert_eq!(inbound.recv().await.unwrap().body,body); }
            else { assert!(inbound.try_recv().is_err(),"rejected command was dispatched"); }
        }
    }

    #[tokio::test]
    async fn ui_commands_receive_empty_200_with_optional_cseq_before_dispatch() {
        for (kind,cseq) in [("requestUI",Some(19)),("changeUIContext",None)] {
            let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let mut car=tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let (phone,_)=listener.accept().await.unwrap(); let (r,w)=phone.into_split();
            let (_channel,mut inbound)=RtspChannel::spawn(r,w,None);
            let body=crate::bplist::encode(&crate::bplist::Value::dict(vec![
                ("type",crate::bplist::Value::str(kind)),
                ("params",crate::bplist::Value::dict(vec![("url",crate::bplist::Value::str("maps:private?test=1"))])),
            ]));
            let sequence=cseq.map(|c| format!("CSeq: {c}\r\n")).unwrap_or_default();
            car.write_all(format!("POST /command RTSP/1.0\r\n{sequence}Content-Length: {}\r\n\r\n",body.len()).as_bytes()).await.unwrap();
            car.write_all(&body).await.unwrap();
            let dispatched=tokio::time::timeout(Duration::from_secs(1),inbound.recv()).await.unwrap().unwrap();
            assert_eq!(dispatched.body,body);
            // At dispatch the complete reply is already writable/readable on the peer socket.
            let mut buffer=Vec::new(); let mut chunk=[0;1024];
            let response=loop {
                let n=tokio::time::timeout(Duration::from_secs(1),car.read(&mut chunk)).await.unwrap().unwrap();
                assert!(n>0); buffer.extend_from_slice(&chunk[..n]);
                if let Some(response)=parse_rtsp_messages(&mut buffer).unwrap().pop() { break response; }
            };
            assert_eq!(response.status(),200); assert_eq!(response.cseq(),cseq); assert!(response.body.is_empty());
        }
    }

    #[tokio::test]
    async fn media_setup_trace_preserves_wire_request_and_empty_400_response() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let address = listener.local_addr().unwrap();
        let body = crate::airplay::build_screen_setup(42, "screen-id");
        let expected = body.clone();
        let peer = crate::callback_context::spawn(async move {
            let (mut socket, _) = listener.accept().await.unwrap();
            let mut buffer = Vec::new();
            let mut chunk = [0u8; 1024];
            let request = loop {
                let n = socket.read(&mut chunk).await.unwrap();
                assert!(n > 0);
                buffer.extend_from_slice(&chunk[..n]);
                if let Some(request) = parse_rtsp_messages(&mut buffer).unwrap().pop() { break request; }
            };
            assert_eq!(request.first_line, "SETUP / RTSP/1.0");
            assert_eq!(request.body, expected);
            let reply = format!("RTSP/1.0 400 Bad Request\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n", request.cseq().unwrap());
            socket.write_all(reply.as_bytes()).await.unwrap();
        });
        let socket = tokio::net::TcpStream::connect(address).await.unwrap();
        let (read, write) = socket.into_split();
        let (channel, _inbound) = RtspChannel::spawn(read, write, None);
        let response = channel.request("SETUP", "/", &body, "application/x-apple-binary-plist", &[], Duration::from_secs(2)).await.unwrap();
        assert_eq!(response.status(), 400);
        assert!(response.body.is_empty());
        peer.await.unwrap();
    }

    #[tokio::test]
    async fn command_response_contains_business_status_and_matching_cseq() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let mut car = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (phone, _) = listener.accept().await.unwrap();
        let (r,w) = phone.into_split();
        let body = crate::bplist::encode(&crate::bplist::Value::dict(vec![("status", crate::bplist::Value::int(0))]));
        let expected = body.clone();
        let (_channel, mut inbound) = RtspChannel::spawn_with_reply(r,w,None,Some(Arc::new(move |_| Some(body.clone()))),Default::default(),None);
        let command = crate::bplist::encode(&crate::bplist::Value::dict(vec![("type",crate::bplist::Value::str("changeModes"))]));
        car.write_all(format!("POST /command RTSP/1.0\r\nCSeq: 19\r\nContent-Length: {}\r\n\r\n",command.len()).as_bytes()).await.unwrap();
        car.write_all(&command).await.unwrap();
        assert!(inbound.recv().await.is_some());
        let mut buffer = Vec::new(); let mut chunk = [0;1024];
        let response = loop {
            let n = car.read(&mut chunk).await.unwrap(); assert!(n>0);
            buffer.extend_from_slice(&chunk[..n]);
            if let Some(message) = parse_rtsp_messages(&mut buffer).unwrap().pop() { break message; }
        };
        assert_eq!(response.cseq(), Some(19));
        assert_eq!(response.status(), 200);
        assert_eq!(response.body, expected);
    }

    #[tokio::test]
    async fn queued_primary_commands_apply_and_acknowledge_in_order() {
        use crate::bplist::{encode, Value};
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let mut car = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (phone, _) = listener.accept().await.unwrap();
        let (r, w) = phone.into_split();
        let applied = Arc::new(Mutex::new(Vec::new()));
        let notified = Arc::new(tokio::sync::Notify::new());
        let (order, signal) = (applied.clone(), notified.clone());
        let reply: CommandReply = Arc::new(move |msg| {
            order.lock().push(msg.cseq());
            signal.notify_one();
            (msg.cseq() == Some(19)).then(|| encode(&Value::dict(vec![("status", Value::int(0))])))
        });
        let (channel, mut inbound) = RtspChannel::spawn_with_reply(r, w, None, Some(reply), Default::default(), None);
        let writer = channel.hold_writer_for_test().await;
        let mut commands = Vec::new();
        for (cseq, kind) in [(19, "changeModes"), (20, "requestUI")] {
            let body = encode(&Value::dict(vec![("type", Value::str(kind))]));
            commands.extend_from_slice(format!("POST /command RTSP/1.0\r\nCSeq: {cseq}\r\nContent-Length: {}\r\n\r\n", body.len()).as_bytes());
            commands.extend_from_slice(&body);
        }
        car.write_all(&commands).await.unwrap();
        tokio::time::timeout(Duration::from_secs(1), notified.notified()).await.unwrap();
        assert_eq!(*applied.lock(), vec![Some(19)]);
        assert!(inbound.is_empty());
        drop(writer);
        let responses = tokio::time::timeout(Duration::from_secs(1), async {
            let mut buffer = Vec::new();
            let mut chunk = [0; 1024];
            let mut responses = Vec::new();
            while responses.len() < 2 {
                let n = car.read(&mut chunk).await.unwrap();
                assert_ne!(n, 0);
                buffer.extend_from_slice(&chunk[..n]);
                responses.extend(parse_rtsp_messages(&mut buffer).unwrap());
            }
            responses
        }).await.unwrap();
        assert_eq!(responses.iter().map(RtspMessage::cseq).collect::<Vec<_>>(), vec![Some(19), Some(20)]);
        assert!(responses[1].body.is_empty());
        for cseq in [19, 20] {
            assert_eq!(tokio::time::timeout(Duration::from_secs(1), inbound.recv()).await.unwrap().unwrap().cseq(), Some(cseq));
        }
    }

    #[tokio::test]
    async fn a_request_burst_can_wait_for_the_ack_worker_to_free_queue_slots() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let mut requests = Vec::new();
        for cseq in 1..=70 {
            requests.extend_from_slice(format!("OPTIONS * RTSP/1.0\r\nCSeq: {cseq}\r\n\r\n").as_bytes());
        }
        assert!(requests.len() < 4096);
        peer.write_all(&requests).await.unwrap();
        let (r, w) = client.into_split();
        let (channel, _inbound) = RtspChannel::spawn(r, w, None);
        let responses = tokio::time::timeout(Duration::from_secs(2), async {
            let mut buffer = Vec::new();
            let mut responses = Vec::new();
            let mut chunk = [0; 4096];
            while responses.len() < 70 {
                let n = peer.read(&mut chunk).await.unwrap();
                assert_ne!(n, 0);
                buffer.extend_from_slice(&chunk[..n]);
                responses.extend(parse_rtsp_messages(&mut buffer).unwrap());
            }
            responses
        }).await.unwrap();
        assert_eq!(responses.iter().filter_map(RtspMessage::cseq).collect::<Vec<_>>(), (1..=70).collect::<Vec<_>>());
        assert!(responses.iter().all(|reply| reply.status() == 200));
        assert!(!channel.is_closed());
    }

    #[tokio::test]
    async fn eof_retires_queued_ui_but_allows_a_pending_session_teardown_ack() {
        use crate::bplist::{encode, Value};
        use tokio::time::timeout;
        for teardown in [false, true] {
            let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let client = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let (mut peer, _) = listener.accept().await.unwrap();
            let (r, w) = client.into_split();
            let state = Arc::new(SessionEnd::default());
            state.uri.set(crate::rtsp_uri::SessionUri::new("127.0.0.1", 41).unwrap()).unwrap();
            let applied = Arc::new(AtomicBool::new(false));
            let mode = applied.clone();
            let callback: CommandReply = Arc::new(move |msg| {
                if msg.cseq() == Some(2) { mode.store(true, Ordering::Release); }
                None
            });
            let (events, mut reasons) = mpsc::unbounded_channel();
            let (channel, mut inbound) = RtspChannel::spawn_with_reply(r, w, None, Some(callback), Default::default(),
                Some((Arc::new(move |_, why| { let _ = events.send(why.to_owned()); }), state)));
            assert_eq!(reasons.recv().await.unwrap(), "open");
            let held = channel.hold_writer_for_test().await;
            for (cseq, kind) in [(1, "ping"), (2, "changeModes")] {
                let body = encode(&Value::dict(vec![("type", Value::str(kind))]));
                peer.write_all(format!("POST /command RTSP/1.0\r\nCSeq: {cseq}\r\nContent-Length: {}\r\n\r\n", body.len()).as_bytes()).await.unwrap();
                peer.write_all(&body).await.unwrap();
                if cseq == 1 { assert_eq!(timeout(Duration::from_secs(1), inbound.recv()).await.unwrap().unwrap().cseq(), Some(1)); }
            }
            if teardown { peer.write_all(b"TEARDOWN / RTSP/1.0\r\nCSeq: 3\r\n\r\n").await.unwrap(); }
            peer.shutdown().await.unwrap();
            assert_eq!(timeout(Duration::from_secs(1), reasons.recv()).await.unwrap().unwrap(), "peer_eof");
            if !teardown {
                timeout(Duration::from_secs(1), channel.wait_for_control_close()).await.unwrap();
            }
            drop(held);
            if teardown {
                let received = timeout(Duration::from_secs(1), inbound.recv()).await.unwrap().unwrap();
                assert_eq!(received.cseq(), Some(3));
                assert_eq!(channel.end_detail(RtspEndCause::EventClosed), "车机主动结束");
            }
            assert!(!applied.load(Ordering::Acquire));
        }
    }

    #[tokio::test]
    async fn full_ack_queue_keeps_reading_fin_and_reserves_session_teardown() {
        use crate::bplist::{encode, Value};
        use tokio::time::timeout;
        for teardown in [false, true] {
            let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let client = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let (mut peer, _) = listener.accept().await.unwrap();
            let (r, w) = client.into_split();
            let state = Arc::new(SessionEnd::default());
            state.uri.set(crate::rtsp_uri::SessionUri::new("127.0.0.1", 41).unwrap()).unwrap();
            let applied = Arc::new(AtomicBool::new(false));
            let mode = applied.clone();
            let callback: CommandReply = Arc::new(move |msg| {
                if msg.cseq() == Some(2) { mode.store(true, Ordering::Release); }
                None
            });
            let (events, mut reasons) = mpsc::unbounded_channel();
            let (channel, mut inbound) = RtspChannel::spawn_with_reply(r, w, None, Some(callback), Default::default(),
                Some((Arc::new(move |_, why| { let _ = events.send(why.to_owned()); }), state)));
            assert_eq!(reasons.recv().await.unwrap(), "open");
            let held = channel.hold_writer_for_test().await;
            peer.write_all(b"OPTIONS * RTSP/1.0\r\nCSeq: 1\r\n\r\n").await.unwrap();
            assert_eq!(timeout(Duration::from_secs(1), inbound.recv()).await.unwrap().unwrap().cseq(), Some(1));
            let modes = encode(&Value::dict(vec![("type", Value::str("changeModes"))]));
            let mut burst = format!("POST /command RTSP/1.0\r\nCSeq: 2\r\nContent-Length: {}\r\n\r\n", modes.len()).into_bytes();
            burst.extend_from_slice(&modes);
            for cseq in 3..=82 {
                burst.extend_from_slice(format!("OPTIONS * RTSP/1.0\r\nCSeq: {cseq}\r\n\r\n").as_bytes());
            }
            if teardown { burst.extend_from_slice(b"TEARDOWN / RTSP/1.0\r\nCSeq: 83\r\n\r\n"); }
            peer.write_all(&burst).await.unwrap();
            peer.shutdown().await.unwrap();
            assert_eq!(timeout(Duration::from_millis(500), reasons.recv()).await.unwrap().unwrap(), "peer_eof");
            drop(held);
            if teardown {
                assert_eq!(timeout(Duration::from_secs(1), inbound.recv()).await.unwrap().unwrap().cseq(), Some(83));
                assert_eq!(channel.end_detail(RtspEndCause::EventClosed), "车机主动结束");
            } else {
                assert!(timeout(Duration::from_secs(1), inbound.recv()).await.unwrap().is_none());
            }
            assert!(!applied.load(Ordering::Acquire));
        }
    }

    #[tokio::test]
    async fn cancelled_queued_write_does_not_consume_an_encryption_nonce() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let peer = crate::callback_context::spawn(async move {
            let (mut socket, _) = listener.accept().await.unwrap();
            let mut cipher = ControlCipher::new([2; 32], [1; 32]);
            let mut wire = Vec::new();
            let mut plain = Vec::new();
            let mut chunk = [0u8; 2048];
            loop {
                let n = socket.read(&mut chunk).await.unwrap();
                assert!(n > 0);
                wire.extend_from_slice(&chunk[..n]);
                let (decoded, used) = cipher.decrypt(&wire).expect("wire order must match nonce order");
                wire.drain(..used);
                plain.extend_from_slice(&decoded);
                if let Some(request) = parse_rtsp_messages(&mut plain).unwrap().pop() {
                    assert_eq!(request.first_line, "RECORD / RTSP/1.0");
                    let response = format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n", request.cseq().unwrap());
                    socket.write_all(&cipher.encrypt(response.as_bytes())).await.unwrap();
                    break;
                }
            }
        });
        let socket = tokio::net::TcpStream::connect(addr).await.unwrap();
        let (read, write) = socket.into_split();
        let (channel, _) = RtspChannel::spawn(read, write, Some(ControlCipher::new([1; 32], [2; 32])));
        let busy_writer = channel.write.lock().await;
        let cancelled = tokio::time::timeout(Duration::from_millis(20), channel.request(
            "POST", "/feedback", &[], "application/octet-stream", &[], Duration::from_secs(2),
        )).await;
        assert!(cancelled.is_err());
        assert!(channel.pending.lock().is_empty());
        assert!(!channel.is_closed());
        assert_eq!(channel.cipher.lock().as_ref().unwrap().write_counter, 0);
        drop(busy_writer);
        assert_eq!(channel.request("RECORD", "/", &[], "application/octet-stream", &[], Duration::from_secs(2)).await.unwrap().status(), 200);
        peer.await.unwrap();
    }
}


#[cfg(test)]
mod cancellation_tests {
    use super::*;
    use std::future::{Future, poll_fn};
    use std::task::Poll;
    use tokio::net::{TcpListener, TcpStream};

    #[tokio::test]
    async fn aibox_ingress_withdraws_only_the_optional_announcement_before_dispatch() {
        use crate::bplist::Value;
        for event in [false, true] {
            for transfer in [None, Some(2), Some(3)] {
                let (control, peer) = pair().await;
                control.watch_aibox_startup();
                let handler: CommandReply = Arc::new(|_| None);
                assert!(control.session_end.control_resource_reply.set(Arc::downgrade(&handler)).is_ok());
                let command = if let Some(kind) = transfer {
                    Value::dict(vec![("type", Value::str("changeModes")), ("params", Value::dict(vec![
                        ("resources", Value::array(vec![Value::dict(vec![
                            ("resourceID", Value::int(1)), ("transferType", Value::int(kind)),
                        ])])),
                    ]))])
                } else { Value::dict(vec![("type", Value::str("requestUI"))]) };
                let pending = control.session_end.register_mode_change(&command, event);
                // Include the gap after the reader ACK and before UI dispatch.
                drop(pending);
                assert_eq!(control.without_pending_mode_change(|| true), Some(true));
                let (written, mut rx) = oneshot::channel();
                let modes = Mutex::new(crate::modes::Modes::initial());
                let reply = control.announce_modes_once(&modes, &|_| true, written).await;
                assert!(matches!(reply, Err(RequestError::Withdrawn)));
                assert!(rx.try_recv().is_err());
                assert_eq!(peer.try_read(&mut [0; 1]).unwrap_err().kind(), io::ErrorKind::WouldBlock);
            }
        }
    }

    #[tokio::test]
    async fn only_aibox_applies_control_screen_return_after_both_parking_holds() {
        use crate::{bplist::{encode, parse, Value}, modes::Modes};
        for enabled in [false, true] {
            let (control, mut peer) = pair().await;
            if enabled { control.watch_aibox_startup(); }
            let modes = Arc::new(Mutex::new(Modes::aibox_initial(&Value::dict(vec![]), true)));
            let live = modes.clone();
            let handler: CommandReply = Arc::new(move |msg| {
                let command = parse(&msg.body).ok()?;
                live.lock().response_at(&command, &Default::default(), msg.received_at).map(|r| r.body)
            });
            let sender = control.clone();
            let setup = tokio::spawn(async move { sender.screen_setup(&[]).await });
            let cseq = read_request(&mut peer).await.cseq().unwrap();
            let mut packet = format!("RTSP/1.0 200 OK\r\nCSeq: {cseq}\r\nContent-Length: 0\r\n\r\n").into_bytes();
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let mut socket = Some(TcpStream::connect(listener.local_addr().unwrap()).await.unwrap());
            let (_car, _) = listener.accept().await.unwrap();
            let steps = [(3,7), (3,8), (2,0), (4,7), (4,7), (4,8)];
            let mut event = None;
            for (index, (kind, id)) in steps.into_iter().enumerate() {
                let mut fields = vec![("resourceID", Value::int(1)), ("transferType", Value::int(kind))];
                if id != 0 { fields.push(("borrowID", Value::int(id))); }
                if kind == 3 {
                    fields.push(("transferPriority", Value::int(500)));
                    fields.push(("unborrowConstraint", Value::int(1000)));
                }
                let command = Value::dict(vec![("type", Value::str("changeModes")), ("params", Value::dict(vec![
                    ("resources", Value::array(vec![Value::dict(fields)])),
                ]))]);
                let body = encode(&command);
                packet.extend_from_slice(format!("POST /command RTSP/1.0\r\nCSeq: {index}\r\nContent-Length: {}\r\n\r\n", body.len()).as_bytes());
                packet.extend_from_slice(&body);
                peer.write_all(&packet).await.unwrap();
                packet.clear();
                if index == 0 {
                    // The camera command shares the SETUP response batch. Install
                    // the event handler only after the reader has seen the borrow.
                    if enabled {
                        tokio::time::timeout(Duration::from_secs(2), async {
                            while !control.aibox_screen_seen() { tokio::task::yield_now().await; }
                        }).await.unwrap();
                    }
                    let (read, write) = socket.take().unwrap().into_split();
                    event = Some(control.spawn_event(read, write, Some(handler.clone()), Arc::new(|_, _| {})));
                }
                let ack = tokio::time::timeout(Duration::from_secs(2), read_request(&mut peer)).await.unwrap();
                assert_eq!(ack.status(), 200);
                assert_eq!(ack.cseq(), Some(index as i32));
                if enabled {
                    assert_eq!(parse(&ack.body).unwrap().get("status").and_then(Value::as_int), Some(0));
                } else { assert!(ack.body.is_empty()); }
                assert_eq!(modes.lock().main_video_allowed(), enabled && index == 5);
            }
            assert_eq!(setup.await.unwrap().unwrap().status(), 200);
            drop(event);
        }
    }

    #[tokio::test]
    async fn ccnc_claim_fences_both_sockets_until_the_last_mirror_drains() {
        use crate::bplist::Value;
        let (control, _peer) = pair().await;
        let session = &control.session_end;
        let handler: CommandReply = Arc::new(|_| None);
        assert!(session.control_resource_reply.set(Arc::downgrade(&handler)).is_ok());
        let change = |kind, field, value| Value::dict(vec![("type", Value::str(kind)), ("params", Value::dict(vec![
            ("resources", Value::array(vec![Value::dict(vec![("resourceID", Value::int(1)),
                (field, Value::int(value))])])),
        ]))]);
        let borrow = change("changeModes", "transferType", 3);
        assert!(session.register_mode_change(&borrow, false).unwrap().change.is_none());
        control.watch_ccnc_parking();
        let first = session.register_mode_change(&borrow, false).unwrap();
        let echo = session.register_mode_change(&borrow, true).unwrap();
        assert!(control.without_pending_ccnc_claim(|| ()).is_none());
        assert_eq!(session.apply_resource_change(first.change.as_ref().unwrap(), || (vec![1], None)).await, (vec![1], false));
        drop(first);
        assert_eq!(session.apply_resource_change(echo.change.as_ref().unwrap(), || panic!("duplicate borrow")).await, (vec![1], true));
        assert!(control.without_pending_ccnc_claim(|| ()).is_none());
        drop(echo);
        let _release = session.register_mode_change(&change("changeModes", "transferType", 4), true).unwrap();
        assert_eq!(control.without_pending_ccnc_claim(|| 1), Some(1));
        let snapshot = session.register_mode_change(&change("modesChanged", "entity", 2), true).unwrap();
        assert!(control.without_pending_ccnc_claim(|| ()).is_none());
        drop(snapshot);
        assert_eq!(control.without_pending_ccnc_claim(|| 1), Some(1));
    }

    #[tokio::test]
    async fn aibox_mirrored_screen_command_shares_one_result_without_fencing_audio() {
        use crate::bplist::Value;
        let session = SessionEnd::default();
        session.aibox_startup.set(()).unwrap();
        let handler: CommandReply = Arc::new(|_| None);
        assert!(session.control_resource_reply.set(Arc::downgrade(&handler)).is_ok());
        let change = |id| Value::dict(vec![("type", Value::str("changeModes")), ("params", Value::dict(vec![
            ("resources", Value::array(vec![Value::dict(vec![("resourceID", Value::int(1)),
                ("transferType", Value::int(4)), ("borrowID", Value::int(id))])])),
        ]))]);
        let first = session.register_mode_change(&change(7), false).unwrap();
        let echo = session.register_mode_change(&change(7), true).unwrap();
        let next = session.register_mode_change(&change(8), true).unwrap();
        assert_eq!(session.pending_mode_changes.lock().audio, 0);
        assert_eq!(session.apply_resource_change(first.change.as_ref().unwrap(), || (vec![7], None)).await, (vec![7], false));
        assert_eq!(session.apply_resource_change(echo.change.as_ref().unwrap(), || panic!("duplicate return")).await, (vec![7], true));
        assert_eq!(session.apply_resource_change(next.change.as_ref().unwrap(), || (vec![8], None)).await, (vec![8], false));
    }

    #[tokio::test]
    async fn idc23_trace_preserves_the_received_reply_if_the_waiter_is_cancelled() {
        let (control, mut peer) = pair().await;
        let (queue, _stalled_writer) = idc23_trace::Queue::new();
        let queue = Arc::new(queue);
        assert!(control.idc23_trace.set(queue.clone()).is_ok());

        let mut cancelled = Box::pin(control.request_feedback(None));
        assert!(poll_fn(|cx| Poll::Ready(cancelled.as_mut().poll(cx).is_pending())).await);
        let cancelled_cseq = read_request(&mut peer).await.cseq().unwrap();
        drop(cancelled);
        assert!(control.pending.lock().is_empty());

        use crate::bplist::{Value, encode};
        let body = encode(&Value::dict(vec![("streams", Value::array(vec![
            Value::dict(vec![("type", Value::int(102))]),
        ]))]));
        let mut setup = Box::pin(control.request("SETUP", "/", &body, "application/x-apple-binary-plist", &[], Duration::from_secs(3)));
        assert!(poll_fn(|cx| Poll::Ready(setup.as_mut().poll(cx).is_pending())).await);
        let reply_cseq = read_request(&mut peer).await.cseq().unwrap();
        peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {reply_cseq}\r\nContent-Length: 0\r\n\r\n").as_bytes()).await.unwrap();
        tokio::time::timeout(Duration::from_secs(1), async {
            while !control.pending.lock().is_empty() { tokio::task::yield_now().await; }
        }).await.unwrap();
        let before_cancellation = crate::timing::monotonic_nanos() / 1_000_000;
        tokio::time::sleep(Duration::from_millis(50)).await;
        drop(setup);

        let log = queue.take_lines().into_iter().filter(|line| line.starts_with("ID9-150:")).collect::<Vec<_>>();
        assert_eq!(log.len(), 6, "{log:?}");
        assert!(log[0].contains(&format!("CSeq={cancelled_cseq} feedback queued")));
        assert!(log[1].contains(&format!("CSeq={cancelled_cseq} feedback written")));
        assert!(log[2].contains(&format!("CSeq={cancelled_cseq} feedback cancelled")));
        assert!(log[5].contains(&format!("CSeq={reply_cseq} AUDIO_SETUP reply status=200")));
        let timestamp = |line: &str| line.split_once("mono_ms=").unwrap().1.split_whitespace().next().unwrap().parse::<u64>().unwrap();
        assert!(timestamp(&log[4]) <= timestamp(&log[5]), "{log:?}");
        assert!(timestamp(&log[5]) <= before_cancellation, "{log:?}");
    }

    #[tokio::test]
    async fn event_channel_acknowledges_encrypted_request_queued_before_reader_starts() {
        let (control, _control_peer) = pair().await;
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let mut peer = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (socket, _) = listener.accept().await.unwrap();
        let mut peer_cipher = ControlCipher::new([2; 32], [1; 32]);
        let request = peer_cipher.encrypt(b"OPTIONS / RTSP/1.0\r\nCSeq: 1\r\nContent-Length: 0\r\n\r\n");
        peer.write_all(&request).await.unwrap();
        socket.readable().await.unwrap();

        let (read, write) = socket.into_split();
        let (_event, mut inbound) = control.spawn_event_with_cipher(
            read, write, Some(ControlCipher::new([1; 32], [2; 32])), None, Arc::new(|_, _| {}),
        );
        tokio::time::timeout(Duration::from_secs(1), async {
            let mut header = [0; HEADER_SIZE];
            peer.read_exact(&mut header).await.unwrap();
            let mut frame = header.to_vec();
            frame.resize(HEADER_SIZE + usize::from(u16::from_le_bytes(header)) + TAG_SIZE, 0);
            peer.read_exact(&mut frame[HEADER_SIZE..]).await.unwrap();
            let (mut plain, consumed) = peer_cipher.decrypt(&frame).unwrap();
            assert_eq!(consumed, frame.len());
            let mut reply = parse_rtsp_messages(&mut plain).unwrap();
            assert_eq!(reply.len(), 1);
            let reply = reply.pop().unwrap();
            assert_eq!(reply.status(), 200);
            assert_eq!(reply.cseq(), Some(1));
            assert_eq!(inbound.recv().await.unwrap().cseq(), Some(1));
        }).await.unwrap();
    }

    async fn event_eof_with_queued_request(control: &RtspChannel) -> mpsc::UnboundedReceiver<RtspMessage> {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let (r, w) = socket.into_split();
        let (tx, mut observed) = mpsc::unbounded_channel();
        let (_event, inbound) = control.spawn_event(r, w, None, Arc::new(move |_, cause| {
            if cause == "peer_eof" { tx.send(()).unwrap(); }
        }));
        peer.write_all(b"OPTIONS / RTSP/1.0\r\nCSeq: 1\r\nContent-Length: 0\r\n\r\n").await.unwrap();
        tokio::time::timeout(Duration::from_secs(2), async {
            while inbound.is_empty() {
                tokio::task::yield_now().await;
            }
        }).await.unwrap();
        peer.shutdown().await.unwrap();
        tokio::time::timeout(Duration::from_secs(2), observed.recv()).await.unwrap().unwrap();
        assert_eq!(inbound.len(), 1, "EOF must be observable while session handling is still pending");
        inbound
    }

    #[tokio::test]
    async fn end_detail_event_eof_before_second_feedback_timeout() {
        let (control, _peer) = pair().await;
        assert!(matches!(control.request_feedback(None).await, Err(RequestError::ReplyTimeout(_))));
        let _queued = event_eof_with_queued_request(&control).await;
        assert!(matches!(control.request_feedback(Some(FeedbackFailure::Timeout)).await, Err(RequestError::ReplyTimeout(_))));
        assert_eq!(control.end_detail(RtspEndCause::FeedbackFailed), "事件通道关闭");
    }

    #[tokio::test]
    async fn end_detail_second_feedback_timeout_before_event_eof() {
        let (control, _peer) = pair().await;
        for retry in [None, Some(FeedbackFailure::Timeout)] {
            assert!(matches!(control.request_feedback(retry).await, Err(RequestError::ReplyTimeout(_))));
        }
        let _queued = event_eof_with_queued_request(&control).await;
        assert_eq!(control.end_detail(RtspEndCause::EventClosed), "控制保活失败");
    }

    #[tokio::test]
    async fn end_detail_same_address_reinvite_ignores_late_old_observations() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let (old, _old_peer) = pair_on(&listener).await;
        let (new, _new_peer) = pair_on(&listener).await;
        let _queued = event_eof_with_queued_request(&old).await;
        assert_eq!(old.end_detail(RtspEndCause::FeedbackFailed), "事件通道关闭");
        assert_eq!(new.end_detail(RtspEndCause::FeedbackFailed), "控制保活失败");
        assert!(matches!(new.request_feedback(Some(FeedbackFailure::Timeout)).await, Err(RequestError::ReplyTimeout(_))));
        assert_eq!(new.end_detail(RtspEndCause::EventClosed), "控制保活失败");
        assert_eq!(old.end_detail(RtspEndCause::FeedbackFailed), "事件通道关闭");
    }

    async fn send_peer_teardown(peer: &mut TcpStream, target: &str, body: &[u8], seq: i32) {
        let mut wire = format!("TEARDOWN {target} RTSP/1.0\r\nCSeq: {seq}\r\nContent-Length: {}\r\n\r\n", body.len()).into_bytes();
        wire.extend_from_slice(body);
        peer.write_all(&wire).await.unwrap();
        let reply = tokio::time::timeout(Duration::from_secs(2), read_request(peer)).await.unwrap();
        assert_eq!((reply.status(), reply.cseq()), (200, Some(seq)));
    }

    #[tokio::test]
    async fn peer_teardown_on_control_survives_feedback_timeout_and_event_eof() {
        let (control, mut peer) = pair().await;
        control.set_session_uri(crate::rtsp_uri::SessionUri::new("127.0.0.1", 42).unwrap()).unwrap();
        send_peer_teardown(&mut peer, "rtsp://127.0.0.1/42", &[], 10).await;
        assert!(!control.is_closed());
        assert!(matches!(control.request_feedback(Some(FeedbackFailure::Timeout)).await, Err(RequestError::ReplyTimeout(_))));
        let _queued = event_eof_with_queued_request(&control).await;
        assert_eq!(control.end_detail(RtspEndCause::FeedbackFailed), "车机主动结束");
    }

    #[tokio::test]
    async fn event_eof_cannot_strand_pending_control_teardown() {
        let (control, mut peer) = pair().await;
        control.set_session_uri(crate::rtsp_uri::SessionUri::new("127.0.0.1", 42).unwrap()).unwrap();
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let event_socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (event_peer, _) = listener.accept().await.unwrap();
        let (read, write) = event_socket.into_split();
        let (_event, mut inbound) = control.spawn_event(read, write, None, Arc::new(|_, _| {}));
        let writer = control.write.lock().await;
        peer.write_all(b"TEARDOWN / RTSP/1.0\r\nCSeq: 77\r\n\r\n").await.unwrap();
        tokio::time::timeout(Duration::from_secs(1), async {
            while !control.peer_teardown_pending() { tokio::task::yield_now().await; }
        }).await.unwrap();
        control.record_feedback_failure();
        drop(event_peer);
        assert!(tokio::time::timeout(Duration::from_secs(1), inbound.recv()).await.unwrap().is_none());
        drop(writer);
        let ack = read_request(&mut peer).await;
        assert_eq!((ack.status(), ack.cseq()), (200, Some(77)));
        tokio::time::timeout(Duration::from_secs(1), control.wait_for_peer_teardown()).await
            .expect("acknowledged TEARDOWN must finish after the other socket closes");
        assert_eq!(control.end_detail(RtspEndCause::FeedbackFailed), "车机主动结束");
    }

    #[tokio::test]
    async fn teardown_and_fin_are_acknowledged_after_the_other_socket_ends() {
        let (control, mut peer) = pair().await;
        control.set_session_uri(crate::rtsp_uri::SessionUri::new("127.0.0.1", 42).unwrap()).unwrap();
        let _queued = event_eof_with_queued_request(&control).await;
        let held = control.write.lock().await;
        peer.write_all(b"TEARDOWN / RTSP/1.0\r\nCSeq: 77\r\n\r\n").await.unwrap();
        peer.shutdown().await.unwrap();
        tokio::time::sleep(Duration::from_millis(40)).await;
        drop(held);
        let ack = tokio::time::timeout(Duration::from_secs(1), read_request(&mut peer)).await.unwrap();
        assert_eq!((ack.status(), ack.cseq()), (200, Some(77)));
        assert_eq!(control.end_detail(RtspEndCause::FeedbackFailed), "事件通道关闭");
    }

    #[tokio::test]
    async fn teardown_after_setup_response_in_the_same_read_uses_the_learned_session() {
        let (control, mut peer) = pair().await;
        control.enable_mbux_session_header();
        control.set_session_uri(crate::rtsp_uri::SessionUri::new("127.0.0.1", 42).unwrap()).unwrap();
        let setup = crate::callback_context::spawn({
            let control = control.clone();
            async move { control.request("SETUP", "/", &[], "", &[], Duration::from_secs(2)).await }
        });
        let cseq = read_request(&mut peer).await.cseq().unwrap();
        let batch = format!("RTSP/1.0 200 OK\r\nCSeq: {cseq}\r\nSession: current\r\n\r\nTEARDOWN / RTSP/1.0\r\nCSeq: 77\r\nSession: current\r\n\r\n");
        peer.write_all(batch.as_bytes()).await.unwrap();
        peer.shutdown().await.unwrap();
        assert_eq!(setup.await.unwrap().unwrap().status(), 200);
        let ack = tokio::time::timeout(Duration::from_secs(1), read_request(&mut peer)).await.unwrap();
        assert_eq!((ack.status(), ack.cseq()), (200, Some(77)));
        assert_eq!(control.end_detail(RtspEndCause::FeedbackFailed), "车机主动结束");
    }

    #[tokio::test]
    async fn simultaneous_teardowns_finish_after_both_sockets_write_their_ack() {
        let (control, mut control_peer) = pair().await;
        control.set_session_uri(crate::rtsp_uri::SessionUri::new("127.0.0.1", 42).unwrap()).unwrap();
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let event_socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut event_peer, _) = listener.accept().await.unwrap();
        let (r, w) = event_socket.into_split();
        let (event, _inbound) = control.spawn_event(r, w, None, Arc::new(|_, _| {}));
        let control_writer = control.write.lock().await;
        let event_writer = event.write.lock().await;
        let mut status = control.session_end.status.subscribe();
        control_peer.write_all(b"TEARDOWN / RTSP/1.0\r\nCSeq: 77\r\n\r\n").await.unwrap();
        event_peer.write_all(b"TEARDOWN / RTSP/1.0\r\nCSeq: 88\r\n\r\n").await.unwrap();
        control_peer.shutdown().await.unwrap();
        event_peer.shutdown().await.unwrap();
        tokio::time::timeout(Duration::from_secs(1), status.wait_for(|state| state.pending_acks == 2)).await.unwrap().unwrap();
        drop(event_writer);
        let ack = read_request(&mut event_peer).await;
        assert_eq!((ack.status(), ack.cseq()), (200, Some(88)));
        assert!(tokio::time::timeout(Duration::from_millis(30), control.wait_for_peer_teardown()).await.is_err());
        drop(control_writer);
        let ack = read_request(&mut control_peer).await;
        assert_eq!((ack.status(), ack.cseq()), (200, Some(77)));
        assert!(matches!(tokio::time::timeout(Duration::from_secs(1), control.wait_for_peer_teardown()).await.unwrap(),
            RtspEndCause::PeerTeardown));
    }

    #[tokio::test]
    async fn closing_reader_during_teardown_has_a_bounded_end() {
        let (control, mut peer) = pair().await;
        control.set_session_uri(crate::rtsp_uri::SessionUri::new("127.0.0.1", 42).unwrap()).unwrap();
        let _writer = control.write.lock().await;
        peer.write_all(b"TEARDOWN / RTSP/1.0\r\nCSeq: 77\r\n\r\n").await.unwrap();
        tokio::time::timeout(Duration::from_secs(1), async {
            while !control.peer_teardown_pending() { tokio::task::yield_now().await; }
        }).await.unwrap();
        control.close();
        tokio::time::timeout(Duration::from_secs(3), control.wait_for_peer_teardown()).await
            .expect("cancelled RTSP reader must not strand the pending end");
        assert_eq!(control.end_detail(RtspEndCause::FeedbackFailed), "车机请求结束，应答未完成");
    }

    #[tokio::test]
    async fn peer_teardown_on_event_is_scoped_to_session_and_preserves_dispatch() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let (old, _old_peer) = pair_on(&listener).await;
        let (new, mut new_peer) = pair_on(&listener).await;
        for (control, id) in [(&old, 41), (&new, 42)] {
            control.set_session_uri(crate::rtsp_uri::SessionUri::new("127.0.0.1", id).unwrap()).unwrap();
        }
        let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let (r, w) = socket.into_split();
        let (_event, mut inbound) = old.spawn_event(r, w, None, Arc::new(|_, _| {}));
        old.enable_mbux_session_header();
        old.session_header.state.lock().id = Some("current".into());
        let stream = crate::bplist::Value::dict(vec![("type", crate::bplist::Value::int(110))]);
        let body = crate::bplist::encode(&crate::bplist::Value::dict(vec![("streams", crate::bplist::Value::array(vec![stream]))]));
        send_peer_teardown(&mut peer, "rtsp://127.0.0.1/41", &body, 1).await;
        send_peer_teardown(&mut peer, "/stream/110", &[], 2).await;
        peer.write_all(b"TEARDOWN / RTSP/1.0\r\nCSeq: 3\r\nSession: retired\r\n\r\n").await.unwrap();
        assert_eq!(read_request(&mut peer).await.status(), 200);
        assert_eq!(old.end_detail(RtspEndCause::EventClosed), "事件通道关闭");
        peer.write_all(b"TEARDOWN / RTSP/1.0\r\nCSeq: 4\r\nSession: current;timeout=30\r\n\r\n").await.unwrap();
        let ack = read_request(&mut peer).await;
        assert_eq!((ack.status(), ack.cseq()), (200, Some(4)));
        peer.shutdown().await.unwrap();
        for seq in 1..=4 { assert_eq!(inbound.recv().await.unwrap().cseq(), Some(seq)); }
        assert!(inbound.recv().await.is_none());
        assert_eq!(old.end_detail(RtspEndCause::EventClosed), "车机主动结束");
        send_peer_teardown(&mut new_peer, "rtsp://127.0.0.1/41", &[], 4).await;
        new_peer.write_all(b"TEARDOWN / RTSP/1.0\r\nCSeq: 5\r\nSession: retired\r\n\r\n").await.unwrap();
        assert_eq!(read_request(&mut new_peer).await.status(), 200);
        new_peer.write_all(b"TEARDOWN / RTSP/1.0\r\n\r\n").await.unwrap();
        assert_eq!(read_request(&mut new_peer).await.status(), 200);
        assert_eq!(new.end_detail(RtspEndCause::FeedbackFailed), "控制保活失败");
        send_peer_teardown(&mut new_peer, "/", &[], 6).await;
        new.wait_for_peer_teardown().await;
        assert_eq!(new.end_detail(RtspEndCause::EventClosed), "车机主动结束");
    }

    #[tokio::test]
    async fn event_diagnostics_keep_first_close_cause_and_socket_id() {
        for expected in ["peer_eof", "read_error", "decrypt_error", "invalid_framing", "local_close", "local_drop"] {
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let client = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let (mut peer, _) = listener.accept().await.unwrap();
            let (read, write) = client.into_split();
            let (tx, mut events) = mpsc::unbounded_channel();
            let cipher = (expected == "decrypt_error").then(|| ControlCipher::new([1;32], [2;32]));
            let (channel, mut inbound) = RtspChannel::spawn_with_reply(read, write, cipher, None, Default::default(),
                Some((Arc::new(move |id, cause| { tx.send((id, cause.to_owned())).unwrap(); }), Default::default())));
            let id = channel.trace_id();
            assert_eq!(events.recv().await.unwrap(), (id, "open".to_owned()));
            assert_eq!(channel.while_event_open(|| id), Some(id));
            match expected {
                "peer_eof" => peer.shutdown().await.unwrap(),
                "read_error" => { socket2::SockRef::from(&peer).set_linger(Some(std::time::Duration::ZERO)).unwrap(); drop(peer); }
                "decrypt_error" => peer.write_all(&[0;18]).await.unwrap(),
                "invalid_framing" => peer.write_all(b"POST /command RTSP/1.0\r\nContent-Length: invalid\r\n\r\n").await.unwrap(),
                "local_close" => channel.close(),
                _ => {}
            }
            if expected == "local_drop" { drop(channel); }
            else {
                assert!(tokio::time::timeout(std::time::Duration::from_secs(2), inbound.recv()).await.unwrap().is_none());
                channel.close();
                assert!(channel.while_event_open(|| ()).is_none());
            }
            let (closed_id, cause) = events.recv().await.unwrap();
            assert_eq!(closed_id, id);
            assert!(cause.starts_with(expected), "{cause}");
            if expected == "read_error" { assert!(cause.contains("ConnectionReset") && cause.contains("errno=Some("), "{cause}"); }
            assert!(events.try_recv().is_err());
        }
    }

    #[tokio::test]
    async fn bmw_audio_diagnostics_preserve_control_and_event_replies() {
        use crate::bplist::{encode, Value};
        let (control, mut control_peer) = pair().await;
        let (lines, mut received) = mpsc::channel(4);
        assert!(control.session_end.bmw_audio_diagnostics.set(BmwAudioDiagnostics {
            control_id: control.trace_id(), lines, dropped: Arc::default(),
        }).is_ok());
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let mut event_peer = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (event_socket, _) = listener.accept().await.unwrap();
        let (r, w) = event_socket.into_split();
        let reply = encode(&Value::dict(vec![("status", Value::int(0)), ("params", Value::dict(vec![
            ("resources", Value::array(vec![Value::dict(vec![("resourceID", Value::int(2)), ("entity", Value::int(2))])])),
        ]))]));
        let reply_body = reply.clone();
        let (_event, _inbound) = control.spawn_event(r, w, Some(Arc::new(move |_| Some(reply_body.clone()))), Arc::new(|_, _| {}));
        let request = encode(&Value::dict(vec![("type", Value::str("changeModes")), ("params", Value::dict(vec![
            ("reason", Value::str("PRIVATE_REASON")),
            ("resources", Value::array(vec![Value::dict(vec![("resourceID", Value::int(2)), ("transferType", Value::int(1))])])),
            ("appStates", Value::array(vec![Value::dict(vec![("appStateID", Value::int(3)), ("state", Value::Bool(true))])])),
        ]))]));
        for (peer, ingress, expected) in [(&mut control_peer, "control", &[][..]), (&mut event_peer, "event", reply.as_slice())] {
            peer.write_all(format!("POST /command RTSP/1.0\r\nCSeq: 19\r\nContent-Length: {}\r\n\r\n", request.len()).as_bytes()).await.unwrap();
            peer.write_all(&request).await.unwrap();
            let ack = tokio::time::timeout(Duration::from_secs(2), read_request(peer)).await.unwrap();
            assert_eq!(ack.status(), 200);
            assert_eq!(ack.cseq(), Some(19));
            assert_eq!(ack.body.as_slice(), expected);
            let line = tokio::time::timeout(Duration::from_secs(2), received.recv()).await.unwrap().unwrap();
            assert!(line.contains(&format!("ingress={ingress} CSeq=Some(19)")));
            assert!(line.contains("ack=written mirrored=false"));
            assert!(line.contains("main_audio=true transfer=Some(1) turn_by_turn=true requested_active=Some(true)"));
            assert!(!line.contains("PRIVATE_REASON"));
            if ingress == "control" { assert!(line.contains("business_status=None reply_main_entity=None")); }
            else { assert!(line.contains("business_status=Some(0) reply_main_entity=Some(2)")); }
        }
    }

    #[tokio::test(start_paused = true)]
    async fn carwith_startup_trace_keeps_first_writes_and_rejects_retired_screen() {
        use tokio::time::{advance, Instant, Duration};
        let (control, _car) = pair().await;
        let source = Arc::new(crate::carlife::DiagnosticPhase::default());
        control.enable_carwith_startup(source.clone());
        assert!(control.session_end.ccnc_keep_alive.get().is_none());
        let trace = control.session_end.carwith_startup.get().unwrap();
        trace.dial(1, Instant::now());
        trace.installed(1, Instant::now());
        advance(Duration::from_secs(1)).await;
        trace.channels_ready(1, Instant::now());
        advance(Duration::from_millis(89)).await;
        let early = trace.snapshot().summary(Instant::now());
        assert!(early.contains("channels_to_end_ms=89 "));
        assert!(early.contains("screen_to_config_ms=none screen_to_idr_ms=none"));
        trace.written(1, false, Instant::now());
        advance(Duration::from_millis(10)).await;
        trace.written(1, true, Instant::now());
        advance(Duration::from_millis(40)).await;
        trace.written(1, false, Instant::now());
        let eof = trace.snapshot();
        assert!(eof.summary(Instant::now()).contains("screen_to_config_ms=1089 screen_to_idr_ms=1099 idr_to_end_ms=40"));
        trace.dial(2, Instant::now());
        trace.channels_ready(1, Instant::now());
        trace.written(1, true, Instant::now());
        assert!(trace.snapshot().ready.is_none() && trace.snapshot().idr.is_none());
        trace.channels_ready(2, Instant::now());
        trace.installed(2, Instant::now());
        trace.written(1, true, Instant::now());
        assert!(trace.snapshot().summary(Instant::now()).contains("screen_to_config_ms=none screen_to_idr_ms=none"));
        let (next, _peer) = pair().await;
        next.enable_carwith_startup(source.clone());
        let fresh = source.startup.lock().upgrade().unwrap();
        assert!(Arc::ptr_eq(&fresh, &next.carwith_startup().unwrap()));
        fresh.installed(2, Instant::now());
        trace.written(2, true, Instant::now());
        assert!(fresh.snapshot().dial.is_none() && fresh.snapshot().idr.is_none());
        assert_eq!(eof.connection, Some(1));
        assert_eq!(eof.round, 1);
    }

    #[tokio::test(start_paused = true)]
    async fn ccnc_empty_keep_alive_at_two_hundred_then_every_second_and_eof_timing_per_stream() {
        use crate::screen::{ScreenCipher, ScreenSender};
        use tokio::time::{advance, Instant};
        let (control, _car) = pair().await;
        control.enable_ccnc_keep_alive_diagnostics();
        let trace = control.session_end.ccnc_keep_alive.get().unwrap();
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let mut sender = ScreenSender::new(socket.into_split().1, ScreenCipher::ChaCha([7;32]), 1920, 720, false);
        sender.transport_monitor = Some(crate::screen_session::TransportMonitor {
            control: control.clone(), shutdown: Arc::new(crate::shutdown::EngineShutdown::new()),
            failures: watch::channel(None).0, connection_id: 17,
        });
        sender.delay_ccnc_first_keep_alive();
        sender.activate_keyframe_trace();
        advance(Duration::from_millis(199)).await;
        sender.maybe_send_keep_alive().await.unwrap();
        let early = trace.lock().eof_summary(Instant::now());
        assert!(early.contains("writes=0 first_keepalive_to_eof_ms=none"), "{early}");
        assert!(early.contains("screen_open_to_eof_ms=199"), "{early}");
        advance(Duration::from_millis(1)).await;
        sender.maybe_send_keep_alive().await.unwrap();
        assert_eq!(trace.lock().writes, 1);
        for count in 1..3 {
            advance(Duration::from_millis(999)).await;
            sender.maybe_send_keep_alive().await.unwrap();
            assert_eq!(trace.lock().writes, count);
            advance(Duration::from_millis(1)).await;
            sender.maybe_send_keep_alive().await.unwrap();
            assert_eq!(trace.lock().writes, count + 1);
        }
        advance(Duration::from_millis(97)).await;
        let summary = trace.lock().eof_summary(Instant::now());
        assert!(summary.contains("first_keepalive_to_eof_ms=2097 last_keepalive_to_eof_ms=97"), "{summary}");
        assert!(summary.contains("screen_open_to_eof_ms=2297"), "{summary}");
        assert!(sender.diagnostics().contains("first_keepalive_ms=200 last_interval_ms=1000"));
        drop(sender);
        let mut wire = Vec::new();
        peer.read_to_end(&mut wire).await.unwrap();
        // #719: keepAlive 锁定 Standard opcode=2 空体格式，禁止 opcode=5 stats 包：
        // 每帧 128B 头 + 0B 体，头偏移 0..4 的 u32LE body 长度必须为 0。
        let mut expected = [0u8; 384];
        expected[4] = 2;
        expected[132] = 2;
        expected[260] = 2;
        assert_eq!(wire, expected);
        for frame in wire.chunks_exact(128) {
            assert_eq!(u32::from_le_bytes([frame[0], frame[1], frame[2], frame[3]]), 0);
            assert_eq!(frame[4], 2);
        }

        control.main_screen_installed(18, Instant::now());
        control.main_keep_alive_written(17, Instant::now());
        assert!(trace.lock().eof_summary(Instant::now()).contains(
            "writes=0 first_keepalive_to_eof_ms=none last_keepalive_to_eof_ms=none"));
        let (next, _next_car) = pair().await;
        next.main_screen_installed(18, Instant::now());
        assert!(next.session_end.ccnc_keep_alive.get().is_none());
        next.enable_ccnc_keep_alive_diagnostics();
        next.main_screen_installed(18, Instant::now());
        control.main_keep_alive_written(18, Instant::now());
        assert_eq!(next.session_end.ccnc_keep_alive.get().unwrap().lock().writes, 0);
    }

    async fn pair() -> (Arc<RtspChannel>, TcpStream) {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        pair_on(&listener).await
    }
    async fn pair_on(listener: &TcpListener) -> (Arc<RtspChannel>, TcpStream) {
        let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (peer, _) = listener.accept().await.unwrap();
        let (r,w) = socket.into_split();
        let (channel,_) = RtspChannel::spawn(r,w,None);
        (channel,peer)
    }

    async fn assert_control_close_wakes_waiters(close_locally: bool) {
        use std::future::{Future, poll_fn};
        use std::pin::pin;
        use std::task::Poll;

        let (channel, mut peer) = pair().await;
        let mut first = pin!(channel.wait_for_control_close());
        let mut second = pin!(channel.wait_for_control_close());
        poll_fn(|cx| {
            assert!(first.as_mut().poll(cx).is_pending());
            assert!(second.as_mut().poll(cx).is_pending());
            Poll::Ready(())
        }).await;

        if close_locally {
            channel.close();
        } else {
            peer.shutdown().await.unwrap();
        }

        tokio::time::timeout(Duration::from_secs(1), async {
            tokio::join!(first, second);
        }).await.expect("control close must wake all registered waiters");
        assert!(channel.is_closed());
        tokio::time::timeout(Duration::from_secs(1), channel.wait_for_control_close())
            .await.expect("new waiters must observe that the control channel is closed");
    }

    #[tokio::test]
    async fn local_control_close_wakes_all_waiters() {
        assert_control_close_wakes_waiters(true).await;
    }

    #[tokio::test]
    async fn control_reader_eof_wakes_all_waiters() {
        assert_control_close_wakes_waiters(false).await;
    }

    async fn read_request(peer: &mut TcpStream) -> RtspMessage {
        let mut bytes = Vec::new();
        let mut chunk = [0; 2048];
        loop {
            let n = peer.read(&mut chunk).await.unwrap();
            assert!(n > 0);
            bytes.extend_from_slice(&chunk[..n]);
            if let Some(message) = parse_rtsp_messages(&mut bytes).unwrap().pop() { return message; }
        }
    }

    #[tokio::test]
    async fn hud_post_does_not_wait_and_only_matching_cseq_consumes_its_trace() {
        let (channel, mut peer) = pair().await;
        let message = HudPostTrace { link_id: 7, message_id: 0x5201, seq: 255, serial: 3 };
        let cseq = channel.post_traced("/command", b"hud", "application/octet-stream", Some(message)).await.unwrap();
        let request = read_request(&mut peer).await;
        assert_eq!(request.cseq(), Some(cseq));
        assert_eq!(request.body, b"hud");
        let next = channel.post_traced("/command", b"turn", "application/octet-stream",
            Some(HudPostTrace { message_id: 0x5202, seq: 0, serial: 4, ..message })).await.unwrap();
        assert_eq!(read_request(&mut peer).await.cseq(), Some(next));
        let body = crate::bplist::encode(&crate::bplist::Value::dict(vec![
            ("status", crate::bplist::Value::Int(-10)),
        ]));
        peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {next}\r\nContent-Length: {}\r\n\r\n", body.len()).as_bytes()).await.unwrap();
        peer.write_all(&body).await.unwrap();
        tokio::time::timeout(Duration::from_secs(1), async {
            while channel.hud_replies.lock().len() != 1 {
                tokio::task::yield_now().await;
            }
        }).await.unwrap();
        assert_eq!(channel.hud_replies.lock().front().map(|(seq, trace)| (*seq, trace.serial)), Some((cseq, 3)));
    }

    #[tokio::test]
    async fn probe_setup_trace_survives_dropped_reply_waiter_and_matches_cseq() {
        let (channel, mut peer) = pair().await;
        let worker_channel = channel.clone();
        let (cancel, stopped) = oneshot::channel();
        let worker = tokio::spawn(async move {
            let late = worker_channel.deferred_reply();
            let allow = |write: &mut dyn FnMut() -> std::io::Result<usize>| Some(write());
            let stopped = async { let _ = stopped.await; };
            tokio::pin!(stopped);
            let result = worker_channel.screen_setup_while(b"probe", &allow, InstrumentSetupKind::Probe, &late, stopped).await;
            assert!(matches!(result, Err(RequestError::ReplyDeferred)));
        });
        let cseq = read_request(&mut peer).await.cseq().unwrap();
        cancel.send(()).unwrap();
        worker.await.unwrap();
        let key = (channel.trace_id(), cseq);
        assert!(!channel.pending.lock().contains_key(&cseq));
        assert!(channel.session_end.probe_setup_replies.lock().contains(&key));

        let next = channel.post_traced("/command", b"other", "application/octet-stream", None).await.unwrap();
        assert_eq!(read_request(&mut peer).await.cseq(), Some(next));
        peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {next}\r\nContent-Length: 0\r\n\r\n").as_bytes()).await.unwrap();
        peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {cseq}\r\nContent-Length: 0\r\n\r\n").as_bytes()).await.unwrap();
        tokio::time::timeout(Duration::from_secs(1), async {
            while channel.session_end.probe_setup_replies.lock().contains(&key) { tokio::task::yield_now().await; }
        }).await.unwrap();
    }

    #[tokio::test]
    async fn map_suggestion_reply_tracking_is_nonblocking_and_scoped_to_cseq() {
        let (channel, mut peer) = pair().await;
        let allow = |write: &mut dyn FnMut() -> std::io::Result<usize>| Some(write());
        let cseq = channel.post_map_suggestion(b"map", &allow).await.unwrap().unwrap();
        assert_eq!(read_request(&mut peer).await.cseq(), Some(cseq));
        let other = channel.post_traced("/command", b"other", "application/octet-stream", None).await.unwrap();
        assert_eq!(read_request(&mut peer).await.cseq(), Some(other));
        peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {other}\r\nContent-Length: 0\r\n\r\n").as_bytes()).await.unwrap();
        assert_eq!(channel.session_end.map_suggestion_replies.lock().front().copied(), Some((channel.trace_id(), cseq)));
        peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {cseq}\r\nContent-Length: 0\r\n\r\n").as_bytes()).await.unwrap();
        tokio::time::timeout(Duration::from_secs(1), async {
            while !channel.session_end.map_suggestion_replies.lock().is_empty() { tokio::task::yield_now().await; }
        }).await.unwrap();
        let deny = |_: &mut dyn FnMut() -> std::io::Result<usize>| None;
        assert_eq!(channel.post_map_suggestion(b"map", &deny).await.unwrap(), None);
        assert!(channel.session_end.map_suggestion_replies.lock().is_empty());
    }

    #[tokio::test]
    async fn library_post_tracks_each_reply_and_clears_only_its_own_connection() {
        let (channel, mut peer) = pair().await;
        let trace = LibraryPostTrace { link: 21, generation: 3, message: 0x4c01, seq: 42 };
        let first = channel.post_with_first_write("/command", b"info", "application/octet-stream",
            None, None, None, Some(trace)).await.unwrap().unwrap();
        assert_eq!(read_request(&mut peer).await.cseq(), Some(first));
        let second = channel.post_with_first_write("/command", b"update", "application/octet-stream",
            None, None, None, Some(LibraryPostTrace { message: 0x4c04, seq: 43, ..trace })).await.unwrap().unwrap();
        assert_eq!(read_request(&mut peer).await.cseq(), Some(second));
        peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {second}\r\nContent-Length: 0\r\n\r\n").as_bytes()).await.unwrap();
        tokio::time::timeout(Duration::from_secs(1), async {
            while channel.session_end.library_posts.lock().len() != 1 { tokio::task::yield_now().await; }
        }).await.unwrap();
        assert_eq!(channel.session_end.library_posts.lock().front().map(|p| (p.cseq, p.written)), Some((first, true)));
        channel.close();
        assert!(channel.session_end.library_posts.lock().is_empty());
    }

    #[tokio::test]
    async fn session_header_is_negotiated_by_setup_and_scoped_to_its_connection() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let (channel, mut peer) = pair_on(&listener).await;
        let responder = crate::callback_context::spawn(async move {
            for (method, status, headers, expected) in [
                ("SETUP", 200, "", None),
                ("POST", 200, "Session: premature\r\n", None),
                ("SETUP", 400, "Session: rejected\r\n", None),
                ("SETUP", 200, "Session: bad id\r\n", None),
                ("SETUP", 200, "sEsSiOn: learned-1;timeout=60\r\n", None),
                ("RECORD", 200, "Session: unrelated-command\r\n", Some("learned-1")),
                ("SETUP", 200, "Session: learned-2\r\n", Some("learned-1")),
            ] {
                let request = read_request(&mut peer).await;
                assert_eq!(request.first_line.split_ascii_whitespace().next(), Some(method));
                assert_eq!(request.headers.get("session").map(String::as_str), expected);
                if headers.is_empty() {
                    peer.write_all(b"RTSP/1.0 200 OK\r\nCSeq: 9999\r\nSession: unsolicited\r\n\r\n").await.unwrap();
                }
                let cseq = request.cseq().unwrap();
                peer.write_all(format!("RTSP/1.0 {status} Reply\r\nCSeq: {cseq}\r\n{headers}\r\n").as_bytes()).await.unwrap();
            }
            let request = read_request(&mut peer).await;
            assert_eq!(request.headers.get("session").map(String::as_str), Some("learned-2"));
        });
        for method in ["SETUP", "POST", "SETUP", "SETUP", "SETUP", "RECORD", "SETUP"] {
            channel.request(method, "/", &[], "", &[], Duration::from_secs(2)).await.unwrap();
        }
        channel.post_fire_and_forget("/command", &[], "").await.unwrap();
        responder.await.unwrap();

        let (reconnected, mut peer) = pair_on(&listener).await;
        reconnected.post_fire_and_forget("/command", &[], "").await.unwrap();
        assert!(!read_request(&mut peer).await.headers.contains_key("session"));
    }

    #[tokio::test]
    async fn queued_record_uses_session_header_learned_while_waiting_for_writer() {
        let (channel, mut peer) = pair().await;
        let setup = crate::callback_context::spawn({
            let channel = channel.clone();
            async move { channel.request("SETUP", "/setup", &[], "", &[], Duration::from_secs(2)).await }
        });
        let setup_request = read_request(&mut peer).await;
        let writer = channel.write.lock().await;
        let record = channel.request("RECORD", "/", &[], "", &[], Duration::from_secs(2));
        tokio::pin!(record);
        tokio::select! {
            biased;
            _ = &mut record => panic!("RECORD completed before it could write"),
            _ = std::future::ready(()) => {}
        }
        let cseq = setup_request.cseq().unwrap();
        peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {cseq}\r\nSession: queued\r\n\r\n").as_bytes()).await.unwrap();
        assert_eq!(setup.await.unwrap().unwrap().status(), 200);
        drop(writer);

        let (reply, ()) = tokio::join!(record, async {
            let request = read_request(&mut peer).await;
            assert_eq!(request.headers.get("session").map(String::as_str), Some("queued"));
            let cseq = request.cseq().unwrap();
            peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {cseq}\r\n\r\n").as_bytes()).await.unwrap();
        });
        assert_eq!(reply.unwrap().status(), 200);
    }

    #[tokio::test]
    async fn mercedes_session_header_is_learned_only_from_success_on_this_control_socket() {
        for enabled in [true, false, true] {
            let (channel, mut peer) = pair().await;
            if enabled { channel.enable_mbux_session_header(); }
            let (sent, received) = oneshot::channel();
            let responder = crate::callback_context::spawn(async move {
                for (status, header, expected) in [
                    (200, "sEsSiOn: Box_1;timeout=60\r\n", None),
                    (400, "Session: rejected\r\n", Some("Box_1")),
                    (200, "", Some("Box_1")),
                    (200, "Session: Box-2\r\n", Some("Box_1")),
                ] {
                    let request = read_request(&mut peer).await;
                    assert_eq!(request.headers.get("session").map(String::as_str), expected.filter(|_| enabled));
                    if status == 400 {
                        peer.write_all(b"RTSP/1.0 200 OK\r\nCSeq: 9999\r\nSession: unrelated\r\n\r\n").await.unwrap();
                    }
                    peer.write_all(format!("RTSP/1.0 {status} Reply\r\nCSeq: {}\r\n{header}Content-Length: 0\r\n\r\n", request.cseq().unwrap()).as_bytes()).await.unwrap();
                }
                let request = read_request(&mut peer).await;
                assert_eq!(request.headers.get("session").map(String::as_str), enabled.then_some("Box-2"));
                peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nSession: Async;timeout=30\r\n\r\n", request.cseq().unwrap()).as_bytes()).await.unwrap();
                sent.send(()).unwrap();
                let request = read_request(&mut peer).await;
                assert_eq!(request.headers.get("session").map(String::as_str), enabled.then_some("Async"));
            });
            for _ in 0..4 {
                channel.request("POST", "/command", &[], "", &[], Duration::from_secs(2)).await.unwrap();
            }
            channel.post_fire_and_forget("/command", b"iap", "application/octet-stream").await.unwrap();
            received.await.unwrap();
            if enabled {
                tokio::time::timeout(Duration::from_secs(2), async {
                    while channel.session_header_line() != "Session: Async\r\n" { tokio::task::yield_now().await; }
                }).await.unwrap();
            }
            channel.post_fire_and_forget("/feedback", &[], "").await.unwrap();
            responder.await.unwrap();
        }
    }

    #[tokio::test]
    async fn request_budget_includes_waiting_for_writer() {
        let (channel,_peer) = pair().await;
        let held = channel.write.lock().await;
        let result = tokio::time::timeout(Duration::from_secs(1), channel.request(
            "RECORD", "/", &[], "application/octet-stream", &[], Duration::from_millis(20),
        )).await.unwrap();
        assert!(result.unwrap_err().contains("写锁超时"));
        assert!(channel.pending.lock().is_empty());
        assert!(!channel.is_closed());
        drop(held); channel.close();
    }

    #[tokio::test]
    async fn cancelled_response_waiter_is_removed_without_closing_healthy_channel() {
        let (channel,mut peer) = pair().await;
        let requester = channel.clone();
        let task = crate::callback_context::spawn(async move { requester.request(
            "POST", "/command", &[], "application/octet-stream", &[], Duration::from_secs(3),
        ).await });
        let _ = read_request(&mut peer).await;
        task.abort(); assert!(task.await.unwrap_err().is_cancelled());
        assert!(channel.pending.lock().is_empty());
        assert!(!channel.is_closed());
        let car = crate::callback_context::spawn(async move {
            let request = read_request(&mut peer).await;
            peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n",request.cseq().unwrap()).as_bytes()).await.unwrap();
        });
        assert_eq!(channel.request("RECORD", "/", &[], "application/octet-stream", &[], Duration::from_secs(1)).await.unwrap().status(), 200);
        car.await.unwrap();
    }

    #[tokio::test]
    async fn wireless_box_hid_skips_before_first_byte_and_drops_unanswered_cseq() {
        let (channel, mut peer) = pair().await;
        let budget = Duration::from_millis(600);
        let held = channel.hold_writer_for_test().await;
        assert!(channel.post_box_hid(b"busy", budget, &|_| panic!("writer is busy")).await.unwrap().is_none());
        drop(held);
        assert!(channel.post_box_hid(b"revoked", budget, &|_| None).await.unwrap().is_none());
        assert!(channel.post_box_hid(b"blocked", budget,
            &|_| Some(Err(io::ErrorKind::WouldBlock.into()))).await.unwrap().is_none());
        assert!(channel.pending.lock().is_empty());
        assert!(!channel.is_closed());
        channel.write.lock().await.writable().await.unwrap();
        let handle = channel.post_box_hid(b"touch", budget, &|write| Some(write())).await.unwrap().unwrap();
        assert_eq!(read_request(&mut peer).await.body, b"touch");
        assert_eq!(channel.pending.lock().len(), 1);
        drop(handle);
        assert!(channel.pending.lock().is_empty());
        assert!(!channel.is_closed());
    }

    #[tokio::test]
    async fn wireless_box_hid_partial_write_must_retire_control() {
        let (channel, _peer) = pair().await;
        channel.write.lock().await.writable().await.unwrap();
        // Force a real partial TCP write by withholding reads, as in the ordinary-request test below.
        let body = vec![7; 16 * 1024 * 1024];
        let result = channel.post_box_hid(&body, Duration::from_millis(100), &|write| Some(write())).await;
        assert!(result.is_err());
        assert!(channel.is_closed());
        assert!(channel.pending.lock().is_empty());
    }

    #[tokio::test]
    async fn timed_out_partial_write_invalidates_transport_and_all_pending_requests() {
        let (channel,_peer) = pair().await;
        // A peer that never reads cannot accept this body into its TCP receive window.
        let payload = vec![7; 16 * 1024 * 1024];
        let result = tokio::time::timeout(Duration::from_secs(2), channel.request(
            "POST", "/command", &payload, "application/octet-stream", &[], Duration::from_millis(30),
        )).await.unwrap();
        assert!(result.unwrap_err().contains("发送超时"));
        assert!(channel.is_closed());
        assert!(channel.pending.lock().is_empty());
        assert!(channel.request("RECORD", "/", &[], "application/octet-stream", &[], Duration::from_secs(1)).await.is_err());
    }
}
