//! AirPlay 发送端会话（协商整体下沉 Rust —— 与参考文档的关键差异，见 docs/NEGOTIATION-GAPS.md）。
//!
//! 流程（参照 CatPlay bootstrap，保留已验证的配对与流参数）：
//!  1. 配对前 /info best-effort 读取身份；pair-setup / pair-verify 建立加密控制通道。
//!  2. 会话 SETUP /setup → 会话内 /info（真实显示 UUID / 能力）。
//!  3. 连接事件通道，启动 UDP keepAlive（立即首发，后续周期取决于车机档案和活动媒体流）及 /feedback（1s）。
//!  4. RECORD 激活 → modesChanged 声明资源 → 屏幕流 SETUP / → 连接数据口。
//!  5. 激活后协商音频；视频 pump 维持独立的屏幕流 keepAlive（1s）。
//!  6. 事件通道 hidSendReport → 触摸坐标换算 → 本机自绘界面。

use std::sync::Arc;
use std::time::Duration;

use parking_lot::Mutex;

use tokio::net::tcp::{OwnedReadHalf, OwnedWriteHalf};
use tokio::net::{TcpStream, UdpSocket};
use tokio::sync::{mpsc, watch, Notify};

use crate::audio_out::AudioOut;
use crate::bplist::{self, Value};
use crate::pairing::{receiver_key_fingerprint, ControllerIdentity, PairSetupClient, PairVerifyClient, TlvTransport};
use crate::rtsp::{ControlCipher, FeedbackFailure, RtspChannel, RtspEndCause};
use crate::screen_session::{GrantedTransport, MainFrameSignal, ScreenSession};
use crate::timing::TimingServer;
use crate::{emit_auth_log, emit_log, emit_state};

/// Rust 需要新 socket 时回调 Kotlin（必须绑定车机网络，否则流量走手机）。
pub trait SocketProvider: Send + Sync {
    fn pairing_recovery_pending(&self) -> bool { false }
    fn pairing_recovery_bluetooth(&self) -> bool { false }
    fn pairing_recovery_allowed(&self, _begin: bool, _wifi_id: u64) -> bool { false }
    fn open_tcp(&self, host: &str, port: u16, timeout_ms: u32) -> Option<TcpStream>;
    // Port zero binds an ephemeral local port without connecting to a remote port.
    fn open_udp(&self, host: &str, port: u16) -> Option<UdpSocket>;
    fn bind_timing_network(&self, _socket: &std::net::UdpSocket) -> std::io::Result<()> {
        Err(std::io::Error::new(std::io::ErrorKind::Unsupported, "timing network binding unavailable"))
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, serde::Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum CorsairAudio { Airplay, A2dp }

#[derive(Clone, Debug)]
pub struct AirplayParams {
    pub car_ip: String,
    pub airplay_port: u16,
    /// 本机真实蓝牙 MAC（WinPlay 等接收端按 SETUP deviceID 过滤，占位值必 403）。
    pub device_id: String,
    pub wifi_mac_address: Option<String>,
    pub device_name: String,
    pub identity_path: String,
    pub receiver_id: Option<String>,
    pub receiver_model: Option<String>,
    pub receiver_previously_connected: bool,
    pub manual_connection: bool,
    pub enable_audio: bool,
    pub corsair_audio: Option<CorsairAudio>,
    pub call_audio_enabled: bool,
    pub independent_navigation_audio: bool,
    pub audio_codec: String,
    pub video_codec: String,
    pub bmw_capabilities: bool,
    pub microphone_probe: Option<Arc<crate::mic_probe::ProbeControl>>,
    pub keep_alive_stats: bool,
    pub request_receiver_stats: bool,
    pub bmw_box_bootstrap: bool,
    pub skip_bluetooth_handoff: bool,
    pub cadillac_bluetooth_handoff: bool,
    pub m2pro_bluetooth_handoff: bool,
    pub m2pro_can_learn: bool,
    pub denso_outback_hint: bool,
    pub head_unit_profile: String,
    pub mbux_screen_bootstrap: bool,
    pub id9_screen_bootstrap: bool,
    pub nbt_audio_first: bool,
    pub mbux_media_compat: bool,
    pub desktop_receiver: bool,
    /// 设置里的编码分辨率（仅作 `/info` 无显示器信息时的兜底）。
    pub width: u32,
    pub height: u32,
    /// **触摸的显示空间**（接收端屏幕像素）。`/info` 报 0x0 时用它；
    /// 真车会给真实尺寸，未提供有效像素尺寸的接收端按手动指定的触摸空间换算。
    /// 给错会让触摸整体缩放偏移——越靠右/下越明显（"按钮很难点上"）。
    pub touch_display: Option<(u32, u32)>,
    /// PC 接收端窗口在桌面上的矩形（left,top,right,bottom），HID 全局坐标；
    /// 仅当 `/info` 没有有效显示器尺寸时使用。
    pub touch_rect: Option<(u32, u32, u32, u32)>,
    /// 当前编码分辨率（共享单元）：
    /// `/info` 报到车机真实显示尺寸后由协商写入，手机在 `VIDEO_ENCODER_INIT_DONE`
    /// 里回报实际选择后由编码侧覆盖。触摸坐标换算与 VideoConfig 都读它。
    pub encoder_size: Arc<Mutex<(u32, u32)>>,
    /// 手机实际编码尺寸（`nativeSetVideoSize` 由 JNI 直接写入）。触摸坐标换算用它，
    /// 避免被 `/info` 的车机显示尺寸覆盖后把 HID 坐标缩放到画布外。
    pub touch_size: Arc<Mutex<(u32, u32)>>,
    /// CarWith-only requested canvas. None leaves the self-rendered display path unchanged.
    pub carwith_display: Option<crate::carlife::DisplayRequest>,
    pub(crate) carlife_theme: Option<Arc<crate::carlife::theme::ThemeLink>>,
    pub carwith_media_rate: Option<tokio::sync::watch::Receiver<Option<u32>>>,
    pub carwith_stretch: bool,
    pub system_carlife_source: bool,
    pub screen_resource_lifecycle: bool,
    pub pipeline: Arc<Mutex<crate::pipeline::Pipeline>>,
}

/// 车机触摸（已是编码画布坐标）。
#[derive(Debug, Clone)]
pub struct TouchInput {
    pub action: u32,
    pub x: u32,
    pub y: u32,
    pub pointers: Vec<TouchPoint>,
    pub(crate) mapped_size: Option<(u32, u32)>,
    pub(crate) grant: Option<TouchGrant>,
}

#[derive(Debug, Clone)]
pub(crate) struct TouchGrant {
    modes: std::sync::Weak<Mutex<crate::modes::Modes>>,
    pub(crate) generation: u64,
    screen_config: Option<(std::sync::Weak<Mutex<crate::pipeline::Pipeline>>, u64)>,
}

impl TouchGrant {
    pub(crate) fn new(modes: &Arc<Mutex<crate::modes::Modes>>, generation: u64) -> Self {
        Self { modes: Arc::downgrade(modes), generation, screen_config: None }
    }

    pub(crate) fn with_screen_config(mut self, pipeline: &Arc<Mutex<crate::pipeline::Pipeline>>, generation: u64) -> Self {
        self.screen_config = Some((Arc::downgrade(pipeline), generation));
        self
    }

    fn matches_mapping(&self, mapping: TouchMapping) -> bool {
        self.screen_config.as_ref().is_none_or(|(_, generation)| *generation == mapping.config_generation)
    }

    pub(crate) fn same_as(&self, other: &Self) -> bool {
        self.generation == other.generation && self.modes.ptr_eq(&other.modes) &&
            match (&self.screen_config, &other.screen_config) {
                (Some((a, x)), Some((b, y))) => x == y && a.ptr_eq(b),
                (None, None) => true,
                _ => false,
            }
    }

    pub(crate) fn with_current<T>(&self, action: impl FnOnce() -> T) -> Option<T> {
        self.with_screen_ownership(|| {
            if let Some((pipeline, generation)) = &self.screen_config {
                let pipeline = pipeline.upgrade()?;
                let state = pipeline.lock();
                (state.screen_config_generation == *generation && state.screen_config_size.is_some() &&
                    (state.viewport_projection.is_none() || state.viewport_presented.is_some())).then(action)
            } else {
                Some(action())
            }
        }).flatten()
    }

    pub(crate) fn with_screen_ownership<T>(&self, action: impl FnOnce() -> T) -> Option<T> {
        let modes = self.modes.upgrade()?;
        let current = modes.lock();
        current.can_restore_screen(self.generation).then(action)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct TouchPoint {
    pub id: u32,
    pub x: u32,
    pub y: u32,
}

pub struct AirplayOutcome {
    pub audio_resource: crate::audio_resource::AudioResource,
    pub aux_audio: Option<crate::aux_audio::Session>,
    pub control: Arc<RtspChannel>,
    pub event: Arc<RtspChannel>,
    pub audio: Option<AudioOut>,
    pub keepalive: KeepaliveTasks,
    pub teardown_streams: Vec<Value>,
    pub resource_session: Option<Arc<crate::screen_session::ScreenSession>>,
}

/// URI ownership is per control connection, independent of vehicle profiles.
fn install_session_uri(channel:&RtspChannel,host:&str)->Result<(),String> {
    let id=uuid::Uuid::new_v4();
    let session_id=u64::from_be_bytes(std::array::from_fn(|i|id.as_bytes()[i]));
    channel.set_session_uri(crate::rtsp_uri::SessionUri::new(host,session_id)?)?;
    emit_log("SESSION-URI: absolute target enabled for all profiles; one UUID-derived u64; no explicit port; shared SETUP/screen/RECORD/TEARDOWN");
    Ok(())
}

/// 跑完整个 AirPlay 协商，返回屏幕/音频发送器（交给 pump 任务）。
pub async fn negotiate(
    read: OwnedReadHalf,
    write: OwnedWriteHalf,
    p: &AirplayParams,
    factory: Arc<dyn SocketProvider>,
    touch_tx: mpsc::UnboundedSender<TouchInput>,
    key_tx: mpsc::UnboundedSender<crate::media_key::QueuedKey>,
    shutdown: Arc<crate::shutdown::EngineShutdown>,
    screen_ready: tokio::sync::mpsc::Sender<crate::screen_session::ScreenCommand>,
    pending_cleanup: &mut Option<crate::negotiation_cleanup::NegotiationCleanup>,
    receiver_audio_generation: Arc<std::sync::atomic::AtomicU64>,
    auxiliary_input: Arc<crate::aux_audio::Input>,
) -> Result<AirplayOutcome, String> {
    let mut halves = (read, write);
    let mut allow_migration = true;
    loop {
        let result = negotiate_connection(halves.0, halves.1, p, factory.clone(), touch_tx.clone(),
            key_tx.clone(), shutdown.clone(), screen_ready.clone(), pending_cleanup,
            receiver_audio_generation.clone(), auxiliary_input.clone(), allow_migration).await;
        let error = result.as_ref().err().map(String::as_str);
        if !allow_migration || !should_retry_legacy_pairing(error, pending_cleanup).await {
            return result;
        }
        allow_migration = false;
        if shutdown.requested() { return result; }
        emit_auth_log("PAIR: legacy receiver key unavailable; previous session closed before retrying pair-setup");
        halves = factory.open_tcp(&p.car_ip, p.airplay_port, 5_000)
            .ok_or("pair-setup retry: new control connection unavailable")?.into_split();
    }
}

const MIGRATION_KEY_UNAVAILABLE: &str = "legacy pairing migration: no attributable receiver key";

async fn should_retry_legacy_pairing(
    error: Option<&str>,
    cleanup: &mut Option<crate::negotiation_cleanup::NegotiationCleanup>,
) -> bool {
    if error != Some(MIGRATION_KEY_UNAVAILABLE) { return false; }
    if let Some(mut previous) = cleanup.take() {
        previous.stop(true).await;
    }
    true
}

async fn negotiate_connection(
    read: OwnedReadHalf,
    write: OwnedWriteHalf,
    p: &AirplayParams,
    factory: Arc<dyn SocketProvider>,
    touch_tx: mpsc::UnboundedSender<TouchInput>,
    key_tx: mpsc::UnboundedSender<crate::media_key::QueuedKey>,
    shutdown: Arc<crate::shutdown::EngineShutdown>,
    screen_ready: tokio::sync::mpsc::Sender<crate::screen_session::ScreenCommand>,
    pending_cleanup: &mut Option<crate::negotiation_cleanup::NegotiationCleanup>,
    receiver_audio_generation: Arc<std::sync::atomic::AtomicU64>,
    auxiliary_input: Arc<crate::aux_audio::Input>,
    allow_migration: bool,
) -> Result<AirplayOutcome, String> {
    let stop = shutdown.signal.clone();
    let mbux_media_compat = p.mbux_media_compat && !p.desktop_receiver;
    let spawn_control = |read, write| {
        let (control, inbound) = RtspChannel::spawn(read, write, None);
        {
            let mut pipeline = p.pipeline.lock();
            pipeline.control_trace_id = Some(control.trace_id());
            if p.is_zhiduojing_aibox() {
                pipeline.aibox = None;
                control.watch_aibox_startup();
            }
        }
        if mbux_media_compat { control.enable_mbux_session_header(); }
        if p.head_unit_profile == "bmw_id85" && !p.desktop_receiver { control.enable_bmw_audio_diagnostics(); }
        (control, inbound)
    };
    let (mut channel, mut control_inbound) = spawn_control(read, write);
    emit_log(&format!("AIRPLAY: 控制连接 RTSP#{} 开始", channel.trace_id()));

    // 保留配对前的 best-effort 身份读取，供旧凭证公钥索引兼容使用。
    // 此阶段的 455 不表示缺少显示能力；显示信息在会话 SETUP 成功后重新读取。
    let screen_first = p.id9_screen_first();
    if p.id9_record_first() {
        emit_log("ID9: BT 0x1D01 IDC23-U12-BMW-26-11 authenticated box startup; RECORD before screen; disableBluetooth suppressed");
    }
    let early_info = if screen_first {
        emit_log("ID9: pair first; defer /info until authenticated session SETUP");
        None
    } else { match fetch_info(&channel, Vec::new(), InfoPhase::BeforePairing).await {
        Ok(v) => Some(v),
        Err(e) => {
            emit_log(&format!(
                "AIRPLAY: 配对前 /info 不可用（{e}），继续配对流程，\
                 显示尺寸和能力暂用设置值，会话 SETUP 成功后再读取能力"
            ));
            None
        }
    }
    };
    let early_info_available = early_info.is_some();
    let early_pk_missing = missing_receiver_pk(early_info.as_ref());
    let mut info = early_info.unwrap_or_else(|| Value::dict(vec![]));
    // Keep this connection's early display declaration as a fallback after session SETUP.
    let early_connection = channel.trace_id();
    let early_display = receiver_main_display(&info, p);
    if early_info_available {
        crate::display_layout::log_displays(&info, early_display, "early", emit_log);
    }
    let early_rate = early_display.and_then(|d| Some((display_uuid(d), display_max_fps(d)?)));
    let early_carwith_size = p.carwith_display.as_ref().and_then(|_| early_display.map(read_display_size));
    let receiver_pk = info.get("pk").and_then(parse_receiver_info_key);

    // ---- 2. 配对：**先试 pair-verify（快路径），不行再 pair-setup** ----
    //
    // 为什么顺序要反过来：pair-setup 会在车机上**注册一条新配对**。我们以前每次都先
    // 做 pair-setup，第二次上车车机那边已经有我们的记录、又不接受重复注册，结果
    // 车机报"连接失败"、手机报"没发现 CarPlay 车机"，只有两边都删除配对才能重来
    // （2026-10-25 现场）。真 iPhone 的第二次连接只走 pair-verify，不碰 pair-setup。
    //
    // 因此：有身份就先 verify；verify 失败（未配对/车机重置过）才 pair-setup 再 verify。
    let identity = ControllerIdentity::load_or_create(std::path::Path::new(&p.identity_path))
        .map_err(|e| format!("身份载入失败: {e}"))?;
    let pair_log = |s: &str| emit_auth_log(&format!("PAIR: {s}"));

    let mut shared_secret: Option<[u8; 32]> = None;
    let mut m2pro_receiver = None;
    let mut pair_setup_key = None;
    let mut verified_receiver_key = None;

    // 与**这个接收端**是否配对过：pair-verify 只能验证"已存在的配对"。
    // 对 WinPlay/DiPlay 这类全新接收端，我们此前直接跳过快路径 verify，对方根本没有我们的
    // 配对记录，于是 verify 表面走完、派生的密钥却对不上，之后每个加密请求都被静默丢弃
    // （2026-10-25 23:19 DiPlay 现场：POST /command 与 SETUP /setup 一律无响应）。
    //
    // 标记的键 = **接收端的公钥指纹**（/info.pk 前 4 字节），拿不到才退回 IP：
    //   同一台手机可以连多台接收端，IP 常常一样（192.168.1.35 / 172.16.222.97），
    //   用 IP 当键会把"另一台没配过的接收端"误判成已配对；公钥指纹则是每台接收端唯一且稳定。
    // 标记文件与身份文件同目录（每台手机各自一份），不会跨设备互相覆盖。
    let legacy_receiver_tag = receiver_pk.as_ref().map_or_else(|| p.car_ip.replace('.', "_"), receiver_key_tag);
    let receiver_tag = credential_tag(p.receiver_id.as_deref(), &legacy_receiver_tag);
    let paired_marker = format!("{}.paired-{}", p.identity_path, receiver_tag);
    let legacy_marker = format!("{}.paired-{}", p.identity_path, legacy_receiver_tag);
    // 旧 IP 标记不能证明当前车机已授权。只有匹配到当前 /info 公钥时才可使用旧标记。
    let paired_before = std::path::Path::new(&paired_marker).exists()
        || ((receiver_pk.is_some() || p.receiver_previously_connected) && std::path::Path::new(&legacy_marker).exists());
    let saved_pin = read_pairing_pin(std::path::Path::new(&paired_marker))?;
    let m2pro_pin_path = (p.m2pro_bluetooth_handoff && p.skip_bluetooth_handoff && p.receiver_id.is_some())
        .then(|| std::path::PathBuf::from(format!("{paired_marker}.m2pro")));
    let m2pro_pin = m2pro_pin_path.as_deref().map(M2ProPin::read);
    let prior_key = saved_pin.as_ref().map(|pin| pin.key).or_else(||
        m2pro_pin.as_ref().and_then(|result| result.as_ref().ok()).and_then(Option::as_ref).and_then(|pin| pin.public_key));
    let sap_required = !p.nbt_audio_first && !screen_first && use_box_bootstrap(p.bmw_box_bootstrap, &info)
        || p.mbux_screen_bootstrap;
    let migrate = legacy_pairing_migration(allow_migration, paired_before, prior_key.is_some());
    let paired_bluetooth = receiver_tag != legacy_receiver_tag &&
        (std::path::Path::new(&paired_marker).is_file() || p.receiver_previously_connected);
    let attributable_key = |key: &[u8; 32]| legacy_key_matches(&p.identity_path, key, paired_bluetooth);
    let verification_key = prior_key.or_else(|| receiver_pk.filter(|key| migrate && attributable_key(key)));
    let key_source = if saved_pin.is_some() { "saved_pin" }
        else if prior_key.is_some() { "m2pro_pin" }
        else if verification_key.is_some() { "legacy_info" }
        else if migrate { "legacy_deferred" }
        else { "none" };
    emit_auth_log(&format!("PAIR: receiver key RTSP#{} stage=before_pairing source={key_source} key_fp={} {}",
        channel.trace_id(), verification_key.as_ref().map_or_else(|| "none".to_owned(), receiver_key_fingerprint),
        receiver_info_key_diagnostics(early_info_available.then_some(&info), verification_key.as_ref())));
    let mut migration_proof = None;
    let mut recovering = false;
    let mut rejected_m2 = None;
    let mut replacement_matches_m2 = false;
    emit_auth_log(&format!("PAIR-EVIDENCE: 本机身份=存在 本车凭证={} 曾成功会话={} 来源={}；凭证仅是本地历史，仍须 verify 通过", paired_before, p.receiver_previously_connected,
        if p.receiver_id.is_some() { "蓝牙车机身份" } else { "公钥/IP兼容键" }));
    emit_auth_log(&format!(
        "PAIR: 身份 {}… / 接收端 {}（{}）——{}",
        format!("{:02x}{:02x}", identity.public_key[0], identity.public_key[1]),
        receiver_tag,
        p.car_ip,
        if paired_before { "已配对，走 verify 快路径" } else { "未配对，先 pair-setup" }
    ));

    // 2a. 快路径：只在本机与这个接收端配对过时才直接 verify
    if paired_before && (verification_key.is_some() || migrate) {
        let mut transport = RtspTransport::new(&channel);
        let verified = if migrate && verification_key.is_none() {
            PairVerifyClient::begin_legacy_migration(&identity, &mut transport, &pair_log)
        } else {
            PairVerifyClient::verify_pin(&identity, &mut transport,
                verification_key.as_ref().ok_or(crate::pairing::RECEIVER_PROOF_REJECTED)?,
                &pair_log, &mut rejected_m2)
        };
        match verified {
            Ok(keys) => {
                channel.set_cipher(ControlCipher::new(keys.read_key, keys.write_key));
                if verification_key.is_none() {
                    emit_auth_log("PAIR: legacy marker, defer receiver identity until fresh session /info");
                    migration_proof = Some(keys.receiver.clone());
                } else {
                    emit_auth_log("AIRPLAY: saved receiver signature verified");
                }
                verified_receiver_key = verification_key;
                shared_secret = Some(keys.shared_secret);
                if p.m2pro_bluetooth_handoff { m2pro_receiver = Some(keys.receiver); }
            }
            Err(e) if e == crate::pairing::RECEIVER_PROOF_REJECTED => return Err(e),
            Err(e) if e == crate::pairing::M2_SIGNATURE_MISMATCH => {
                let id_fp = rejected_m2.as_ref().map(|proof| proof.identifier_fingerprint()).unwrap_or_default();
                emit_auth_log(&format!("PAIR: M2 mismatch id_fp={id_fp} previously_connected={} paired_bluetooth={paired_bluetooth} saved_pin={} {}",
                    p.receiver_previously_connected, saved_pin.is_some(),
                    receiver_info_key_diagnostics(early_info_available.then_some(&info), verification_key.as_ref())));
                // xiap2 schedules state 0x20 on a new control socket, without a pre-setup GET.
                let eligible = can_recover_pairing(p, early_info_available.then_some(&info),
                    saved_pin.as_ref(), paired_bluetooth);
                if !eligible || shutdown.requested() ||
                    !begin_pairing_recovery(factory.as_ref(), &shutdown).await {
                    if p.head_unit_profile == "bmw_id6" {
                        let reason = if !eligible { "ineligible" } else if shutdown.requested() { "stopped" }
                            else { "current_proof_not_admitted" };
                        emit_auth_log(&format!("PAIR: ID6 RTSP#{} stage=m2_mismatch recovery=skipped reason={reason} pin=unchanged",
                            channel.trace_id()));
                    }
                    return Err(e);
                }
                emit_auth_log("PAIR: authenticated Bluetooth hotspot confirmed; retrying pair-setup once after 100ms");
                channel.close();
                tokio::time::sleep(Duration::from_millis(100)).await;
                if shutdown.requested() || !factory.pairing_recovery_allowed(false, 0) {
                    if p.head_unit_profile == "bmw_id6" {
                        emit_auth_log(&format!("PAIR: ID6 RTSP#{} stage=before_retry recovery=retired pin=unchanged",
                            channel.trace_id()));
                    }
                    return Err(e);
                }
                let fresh = factory.open_tcp(&p.car_ip, p.airplay_port, 5_000).ok_or_else(|| e.clone())?;
                let (r, w) = fresh.into_split();
                (channel, control_inbound) = spawn_control(r, w);
                recovering = true;
            }
            Err(e) => {
                emit_auth_log(&format!(
                    "PAIR: pair-verify 未通过（{e}）——按真 iPhone 逻辑先做 pair-setup 注册本机"
                ));
                // 失败会污染这条连接的状态机：换一条新的再做 pair-setup
                match factory.open_tcp(&p.car_ip, p.airplay_port, 5_000) {
                    Some(stream) => {
                        let (r, w) = stream.into_split();
                        let (fresh, rx) = spawn_control(r, w);
                        channel = fresh;
                        control_inbound = rx;
                        emit_auth_log("PAIR: 已换新控制连接");
                    }
                    None => emit_auth_log("PAIR: ⚠ 新控制连接打开失败，沿用旧连接"),
                }
            }
        }
    }

    // A failed recovery is terminal. No unverified transport or second setup on a 403.
    let recovery_current = || !shutdown.requested() && factory.pairing_recovery_allowed(false, 0);
    if recovering {
        let mut transport = RtspTransport::new(&channel);
        transport.guard = Some(&recovery_current);
        let replacement = PairSetupClient::run(&identity, &mut transport, &pair_log)?;
        let keys = replacement.verify(&identity, &mut transport, &pair_log)?;
        if let Some(line) = id6_replacement_summary(&p.head_unit_profile, channel.trace_id(), saved_pin.as_ref(),
            &replacement.key, rejected_m2.as_ref().map(|proof| proof.identifier == keys.receiver.identifier)) {
            emit_auth_log(&line);
        }
        replacement_matches_m2 = rejected_m2.take().is_some_and(|proof|
            proof.identifier == keys.receiver.identifier && proof.verifies(&replacement.key));
        emit_auth_log(&format!("PAIR: replacement key_fp={} verifies_prior_m2={replacement_matches_m2}",
            receiver_key_fingerprint(&replacement.key)));
        if !recovery_current() { return Err(crate::pairing::RECEIVER_PROOF_REJECTED.into()); }
        channel.set_cipher(ControlCipher::new(keys.read_key, keys.write_key));
        verified_receiver_key = Some(replacement.key);
        shared_secret = Some(keys.shared_secret);
        emit_auth_log("PAIR: replacement verified fresh M6 and pair-verify; pin pending");
    }

    // 2b. 慢路径：pair-setup → pair-verify
    if shared_secret.is_none() {
        let mut pairing_forbidden = false;
        let mut pairing_unsupported = false;
        {
            let mut transport = RtspTransport::new(&channel);
            // No additional attempts during verify fallback, legacy migration or key recovery.
            let first_pairing = allow_migration && !paired_before && prior_key.is_none() && !p.receiver_previously_connected;
            let setup = if first_pairing {
                transport.first_setup_m2(&shutdown).await
                    .and_then(|m2| PairSetupClient::finish(&identity, &mut transport, &pair_log, &m2))
            } else {
                PairSetupClient::run(&identity, &mut transport, &pair_log)
            };
            match setup {
                Ok(peer) => {
                    let public_key = peer.key;
                    if verification_key.is_some_and(|saved| saved != public_key) {
                        return Err("pair-setup: saved receiver public key mismatch".into());
                    }
                    emit_auth_log("PAIR: ✓ pair-setup 完成（长期公钥已交换）");
                    pair_setup_key = Some((channel.trace_id(), public_key));
                }
                Err(e) => {
                    match transport.initial_status {
                        Some(403) => {
                            pairing_forbidden = true;
                            emit_auth_log("PAIR: initial pair-setup forbidden; require verified pair-verify");
                        }
                        status if permits_legacy_pairing(&p.head_unit_profile, info.get("features").and_then(Value::as_int),
                            status, paired_before || prior_key.is_some() || receiver_pk.is_some()) => {
                            pairing_unsupported = true;
                            emit_auth_log("PAIR: initial pair-setup endpoint unsupported on unpaired receiver");
                        }
                        _ => return Err(e),
                    }
                }
            }
        }

        if pairing_forbidden {
            match factory.open_tcp(&p.car_ip, p.airplay_port, 5_000) {
                Some(stream) => {
                    let (r, w) = stream.into_split();
                    let (fresh, rx) = spawn_control(r, w);
                    channel = fresh;
                    control_inbound = rx;
                    emit_auth_log("PAIR: 已换新控制连接");
                }
                None => emit_auth_log("PAIR: ⚠ 新控制连接打开失败，沿用旧连接（可能仍被 403 污染）"),
            }
        }

        if !pairing_unsupported {
            let mut transport = RtspTransport::new(&channel);
            let key = verification_key.or(pair_setup_key.map(|(_, key)| key));
            match PairVerifyClient::run(&identity, &mut transport, key.as_ref(), &pair_log) {
                Ok(keys) => {
                    channel.set_cipher(ControlCipher::new(keys.read_key, keys.write_key));
                    emit_auth_log("AIRPLAY: ✓ pair-verify 完成，控制通道已加密");
                    verified_receiver_key = key;
                    shared_secret = Some(keys.shared_secret);
                    if p.m2pro_bluetooth_handoff { m2pro_receiver = Some(keys.receiver); }
                }
                Err(e) => {
                    return Err(e);
                }
            }
        }
    }

    // Pairing retries above can replace the control connection. Bind the URI only to
    // the final channel; every shared stream/cleanup then reuses it without another ID.
    install_session_uri(&channel,&p.car_ip)?;
    let m2pro_link_key = pair_setup_key.filter(|(id, _)| *id == channel.trace_id()).map(|(_, key)| key)
        .or(receiver_pk.filter(|_| early_connection == channel.trace_id()));
    let m2pro_endpoint = !p.desktop_receiver &&
        (early_connection != channel.trace_id() || use_box_bootstrap(true, &info)) &&
        m2pro_receiver.as_ref().zip(m2pro_pin.as_ref())
            .is_some_and(|(proof, pin)| m2pro_endpoint_matches(proof, pin, p.m2pro_can_learn, m2pro_link_key.as_ref()));
    // HEVC is offered in SETUP, before the receiver publishes the final /info model.
    // Use the same final-socket identity as the handoff, then require a fresh model for the command.
    let prefer_hevc = !m2pro_endpoint && p.video_codec == "hevc";
    let mut box_bootstrap = !p.nbt_audio_first && !screen_first && use_box_bootstrap(p.bmw_box_bootstrap, &info);
    // ID9 verifies the encrypted connection before SAP in verify_screen_bootstrap.
    if box_bootstrap && !p.id9_record_first() { crate::auth_setup::run(&channel).await?; }
    else if p.mbux_screen_bootstrap {
        emit_log("MBUX: screen-before-RECORD bootstrap; auth-setup=true minimal_features=true latencyMs=100 deferred_audio=true");
        if shared_secret.is_none() {
            return Err("MBUX requires successful pair-verify; legacy SAP-only media is not enabled".into());
        }
        let previously_authenticated = saved_pin.as_ref().is_some_and(|pin|
            pin.mfi && Some(pin.key) == verified_receiver_key);
        crate::auth_setup::run_with_policy(&channel, previously_authenticated).await?;
    } else if hyundai_ccnc_sap_enabled(&p.head_unit_profile, p.desktop_receiver, shared_secret.is_some()) {
        emit_auth_log(&format!("HYUNDAI-CCNC: RTSP#{} /auth-setup before session SETUP", channel.trace_id()));
        crate::auth_setup::run_with_policy(&channel, true).await?;
    }
    p.verify_screen_bootstrap(&channel, shared_secret.is_some()).await?;

    let recovery_shutdown = shutdown.clone();
    let cleanup = pending_cleanup.insert(crate::negotiation_cleanup::NegotiationCleanup::new(channel.clone(), screen_first));
    let result = async {
    // CatPlay bootstrap: 会话 SETUP → /info → 事件通道/保活 → 资源声明 → 屏幕流。
    let control_local = channel.local_addr().await.map_err(|e| format!("读取控制连接本地地址失败: {e}"))?;
    let timing = TimingServer::start(channel.trace_id(), control_local,
        |socket| factory.bind_timing_network(socket), p.pipeline.clone())
        .map_err(|e| format!("计时服务启动失败 ({control_local}): {e}"))?;
    let propose_buffered = p.proposes_buffered_media(shared_secret.is_some(), &info);
    let options = SessionOptions::for_receiver(p);
    let local_focus = options.local_focus;
    let cluster = if options.wireless_box { None } else {
        crate::cluster_screen::Offer::prepare(&info, shared_secret.is_some(), p.mbux_screen_bootstrap,
            p.head_unit_profile == "bmw_id85" && !p.skip_bluetooth_handoff, options.id9_instrument)
    };
    let (root, session_info, hevc_proposed, buffered_offered) = setup_and_read_info(
        &channel, &p.device_id, &p.device_name, timing.port, shared_secret.is_some(), info, p.mbux_screen_bootstrap, p.id9_screen_bootstrap, mbux_media_compat, p.bmw_capabilities, prefer_hevc, propose_buffered, Some(&mut *cleanup), p.wifi_mac_address.as_deref(), cluster, options).await?;
    let same_connection = early_connection == channel.trace_id();
    session_info.bind_main_media_latency_source(&channel, early_connection);
    let auxiliary_info = session_info.audio_capabilities(same_connection);
    if !session_info.fresh && !same_connection {
        emit_log(&format!("AUDIO-CAPS: RTSP#{} ignoring auxiliary audio declarations from retired RTSP#{early_connection}", channel.trace_id()));
    }
    info = session_info.value;
    if let Some(proof) = migration_proof.as_ref() {
        let key = finish_legacy_migration(proof, &info, session_info.fresh)?;
        if !sap_required && !attributable_key(&key) {
            return Err(MIGRATION_KEY_UNAVAILABLE.into());
        }
        verified_receiver_key = Some(key);
        emit_auth_log("PAIR: verified legacy receiver signature against current session /info");
    }
    if recovering {
        if !session_info.fresh || !verified_receiver_key.as_ref().is_some_and(|key| recovery_info_matches(&info, key, receiver_pk.is_some())) {
            return Err(crate::pairing::RECEIVER_PROOF_REJECTED.into());
        }
    } else if shared_secret.is_some() {
        let pin = verified_receiver_key.map(|key| PairingPin {
            key, mfi: box_bootstrap || p.mbux_screen_bootstrap || saved_pin.as_ref().is_some_and(|pin| pin.mfi),
        });
        if pin != saved_pin || !std::path::Path::new(&paired_marker).exists() {
            save_pairing_marker(std::path::Path::new(&paired_marker), pin.as_ref())?;
            if let Some(pin) = &pin {
                emit_auth_log(&format!("PAIR: receiver key RTSP#{} stage=pin_stored key_fp={} {}", channel.trace_id(),
                    receiver_key_fingerprint(&pin.key),
                    receiver_info_key_diagnostics(session_info.fresh.then_some(&info), Some(&pin.key))));
            }
        }
    }


    let idc23_initial_aac = idc23_25_07_initial_media(p, &info, session_info.fresh);
    if idc23_initial_aac.is_some() {
        channel.enable_idc23_trace();
    }
    let desktop = effective_desktop(p, &info);
    let id9_modes = p.id9_screen_bootstrap.then(|| {
        if p.is_zhiduojing_aibox() {
            return crate::modes::Modes::aibox_initial(&info, p.enable_audio);
        }
        if p.is_wireless_box() {
            return crate::modes::Modes::screen_initial(&info, p.enable_audio, "WIRELESS-BOX", true);
        }
        crate::modes::Modes::id9_initial(&info, p.enable_audio,
            channel.id9_trace.get().map(String::as_str).unwrap_or("ID9"))
    });
    let hevc_allowed=negotiated_hevc(hevc_proposed,&root);
    crate::emit_video_capabilities(hevc_allowed);
    let preferred_codec = if m2pro_endpoint { "h264" } else { &p.video_codec };
    emit_log(&format!("VIDEO-CODEC: preferred={preferred_codec} hevc_proposed={hevc_proposed} hevc_accepted={hevc_allowed}"));
    for line in audio_capability_lines(&info) { emit_log(&line); }
    // Match the same session-scoped declarations as the actual call and recognition paths.
    crate::mic_probe::log_input_latencies(&auxiliary_info, channel.trace_id());
    emit_log(&crate::call_audio::capability_summary(&auxiliary_info, p.enable_audio, p.call_audio_enabled));
    emit_log(&format!("MIC-PROBE: role=speechRecognition type107={:?} shared100={:?} enabled={}",
        crate::mic_probe::independent_format(&auxiliary_info), crate::mic_probe::shared_format(&auxiliary_info), p.microphone_probe.is_some()));
    let nbt_mode = p.nbt_audio_first && !desktop;
    if nbt_mode && !crate::nbt::matches(&info) {
        return Err("ID6 profile requires NBT Evo receiver identity; select the MGU/IDC23 profile for those platforms".into());
    }
    if nbt_mode && p.enable_audio && shared_secret.is_none() {
        return Err("ID6 audio path requires pair-verify; no plaintext audio fallback".into());
    }
    // SETUP may be the first point at which /info reveals the real receiver identity.
    box_bootstrap = use_box_bootstrap(box_bootstrap, &info);
    emit_log(&format!("AIRPLAY: effective BMW box bootstrap={box_bootstrap} requested={}", p.bmw_box_bootstrap));
    let receiver_model = info.get("model").and_then(Value::as_str).unwrap_or("");
    let denso_outback = session_info.fresh && is_denso_outback(&info, p.denso_outback_hint);
    let outback_carwith = denso_outback && p.carwith_display.is_some() && !p.system_carlife_source;
    if denso_outback {
        emit_log(&format!("DENSO-OUTBACK: RTSP#{} touch=descriptor_only preserve_carwith_canvas={outback_carwith}", channel.trace_id()));
    }
    let m2pro_handoff = m2pro_endpoint && box_bootstrap && !desktop && session_info.fresh
        && is_m2pro_airplay_model(receiver_model);
    // Scope requestUI recovery and local headset playback to this authenticated session.
    p.pipeline.lock().m2pro_verified = m2pro_handoff;
    if p.m2pro_bluetooth_handoff {
        emit_log(&format!("M2PRO: RTSP#{} handoff eligible={m2pro_handoff} endpoint_matched={m2pro_endpoint} fresh_info={} receiver_model={receiver_model:?} codec={preferred_codec} audio={}",
            channel.trace_id(), session_info.fresh, p.enable_audio));
    }
    if m2pro_handoff && matches!(m2pro_pin, Some(Ok(None))) && !shutdown.requested() && channel.session_is_live() {
        if let Some((path, proof)) = m2pro_pin_path.as_deref().zip(m2pro_receiver.as_ref()) {
            let info_key = info.get("pk").and_then(Value::as_bytes).and_then(|key| <[u8; 32]>::try_from(key).ok());
            let public_key = m2pro_link_key.or(info_key.filter(|key| proof.verifies(key)));
            let pin = M2ProPin { identifier: proof.identifier.clone(), public_key };
            if let Err(error) = pin.save(path) {
                emit_log(&format!("M2PRO: RTSP#{} receiver pin save failed kind={:?}", channel.trace_id(), error.kind()));
            }
        }
    }
    let event_port = port_of(root.get("eventPort"));
    let keep_alive_port = port_of(root.get("keepAlivePort"));
    emit_log(&format!(
        "AIRPLAY: ✓ 会话 SETUP eventPort={event_port} keepAlive={keep_alive_port:?} enabledFeatures={:?}",
        root.get("enabledFeatures").and_then(Value::as_array)
    ));

    // 按会话 SETUP 后的 /info 选择显示 UUID、坐标空间和屏幕保活格式。
    let ccnc = p.ccnc_session(desktop, shared_secret.is_some());
    let keep_alive_stats = main_screen_keep_alive_stats(ccnc, p.keep_alive_stats, &info);
    let display = receiver_main_display(&info, p);
    crate::display_layout::log_displays(&info, display, if session_info.fresh { "session" } else { "fallback" }, emit_log);
    let display_uuid = display.and_then(display_uuid);
    if display.is_none() {
        if let Some(entries) = info.get("displays").and_then(Value::as_array) {
            if entries.iter().any(|d| display_kind(d) == Some(111)) {
                return Err("车机声明了副屏，但缺少可用主屏，已取消主屏 SETUP".into());
            }
            if !entries.is_empty() && !p.id9_screen_bootstrap {
                return Err("Invalid /info display declaration; refusing guessed screen SETUP".into());
            }
        }
    }
    if session_info.fresh {
        if let Some(panel) = display {
            let (ui, map) = crate::receiver_ui::declared_appearance(panel);
            for (kind, night) in [("uiAppearanceUpdate", ui), ("mapAppearanceUpdate", map)] {
                if let Some(dark) = night { crate::emit_receiver_ui(kind, serde_json::json!({"night": dark})); }
            }
        }
    }
    // Do not inherit UI state from a retired pre-pairing connection. Legacy
    // nightMode is a fallback on each panel, independently for UI and map.
    let current_info = session_info.fresh || same_connection && early_info_available;
    let empty_info = Value::dict(vec![]);
    let ui_info = if current_info { &info } else { &empty_info };
    if let Some(theme) = &p.carlife_theme {
        if let Some(panel) = display.filter(|_| current_info) {
            if let (Some(night), _) = crate::receiver_ui::declared_appearance(panel) { theme.ui(night); }
        }
    }
    if let Some(night) = crate::receiver_ui::initial_night(ui_info) {
        if let Some(theme) = &p.carlife_theme { theme.legacy(night); }
        channel.cluster_ingress().set_legacy_night(night);
        crate::emit_night_mode(night);
    }
    if let Some(initial) = crate::receiver_ui::VehicleUpdates::default().update(ui_info, session_info.setup_accepted_at) {
        crate::emit_receiver_ui("updateVehicleInformation", initial);
    }
    let mut limited_ui = crate::receiver_ui::LimitedUi::from_info(ui_info);
    if let Some(initial) = limited_ui.update(ui_info) {
        crate::emit_receiver_ui("setLimitedUI", initial);
    }
    let area_source = display.filter(|d| d.get("viewAreas").and_then(Value::as_array).is_some()).unwrap_or(&info);
    crate::display_layout::log_declaration(area_source, display_uuid.as_deref(), emit_log);
    if p.id9_screen_bootstrap && display_uuid.is_none() {
        return Err("ID9 /info lacks a valid main display UUID/size; refusing guessed screen SETUP".into());
    }
    let (disp_w, disp_h) = display.map(read_display_size)
        .or_else(|| early_carwith_size.filter(|_| same_connection && info.get("displays").is_none()))
        .unwrap_or((0, 0));
    let early_rate = early_rate.as_ref().filter(|_| same_connection).map(|(uuid, fps)| (uuid.as_deref(), *fps));
    let max_fps = session_display_max_fps(&info, display, session_info.fresh, early_rate);
    {
        let mut pipeline = p.pipeline.lock();
        pipeline.display_size = (disp_w >= 2 && disp_h >= 2).then_some((disp_w,disp_h));
        pipeline.display_max_fps = max_fps;
    }
    // 车机能力位图：判断是否支持 HEVC 等能力，只能靠它（codec 由本机编码器决定）
    let car_features = info.get("features").and_then(Value::as_int).unwrap_or(0);
    emit_log(&format!(
        "AIRPLAY: /info display uuid={:?} {}x{} features=0x{:x}",
        display_uuid, disp_w, disp_h, car_features
    ));

    // The receiver defines the viewport ratio, not the phone's encoding workload.
    // Kotlin chooses a proportional capped canvas and reports the actual size before its first frame.
    if p.carwith_display.is_none() { crate::emit_display_size(disp_w, disp_h, max_fps); }
    if let Some(layout) = crate::display_layout::read(area_source, disp_w, disp_h, display_uuid.as_deref()) {
        emit_log(&format!("DISPLAY: canvas={disp_w}x{disp_h} view={:?} safe={:?} drawOutside={}", layout.view,layout.safe,layout.draw_outside));
        let negotiated = root.get("enabledFeatures").and_then(Value::as_array)
            .is_some_and(|features| features.iter().any(|f| f.as_str() == Some("viewAreas")));
        let areas = channel.view_areas.get_or_init(|| crate::display_layout::ViewAreas::new(
            area_source, disp_w, disp_h, display_uuid.as_deref(), negotiated,
            crate::display_layout::right_hand_drive(&info))
            .with_projection_pipeline(p.pipeline.clone(), p.projection_area(outback_carwith)));
        areas.publish_initial(&layout);
        if outback_carwith {
            let projection = p.pipeline.lock().viewport_projection;
            if let Some(projection) = projection {
                crate::emit_receiver_ui("densoOutbackCanvas", serde_json::json!({
                    "width": projection.view.w, "height": projection.view.h, "maxFps": max_fps
                }));
            }
        }
    }

    // ---- 5. 事件通道 ----
    if event_port == 0 {
        return Err("SETUP 未返回 eventPort".to_string());
    }
    if let Some(requested) = &p.carwith_display {
        if !p.system_carlife_source {
            if let Some(source) = crate::carwith_source::phase_for_display(requested) {
                channel.enable_carwith_startup(source);
            }
        }
        let projection = p.pipeline.lock().viewport_projection;
        let (width, height) = if !current_info {
            (0, 0)
        } else if let Some(view) = projection.map(|projection| projection.view) {
            (view.w as u32, view.h as u32)
        } else {
            (disp_w, disp_h)
        };
        let source_fps = max_fps.filter(|_| current_info);
        emit_log(&format!("CARWITH-START: RTSP#{} /info resolved current={current_info} display={disp_w}x{disp_h} source={width}x{height} maxFPS={source_fps:?} preserve={outback_carwith}", channel.trace_id()));
        requested.send_modify(|d| {
            if p.system_carlife_source {
                d.size = (width, height);
                d.max_fps = source_fps;
                d.confirmed = true;
            } else {
                d.update_carwith((width, height), source_fps, outback_carwith, true);
            }
        });
        crate::emit_display_size(disp_w, disp_h, max_fps);
    }
    let event_stream = factory
        .open_tcp(&p.car_ip, event_port, 5_000)
        .ok_or_else(|| format!("事件通道连接失败 {}:{event_port}", p.car_ip))?;
    let (ev_r, ev_w) = event_stream.into_split();
    let mut initial_modes = if ccnc {
        channel.watch_ccnc_parking();
        channel.enable_ccnc_keep_alive_diagnostics();
        emit_log(&format!("HYUNDAI-CCNC: RTSP#{} type=110 keepAlive opcode=2 body=0B first_delay_ms={} period_ms={} receiver_stats={:?} forced_stats={} experiment=497",
            channel.trace_id(), crate::screen::CCNC_FIRST_KEEPALIVE_MS, crate::screen::KEEPALIVE_INTERVAL_MS,
            info.get("keepAliveSendStatsAsBody").and_then(Value::as_bool), p.keep_alive_stats));
        crate::modes::Modes::ccnc_initial(&info, p.enable_audio)
    } else if let Some(initial) = id9_modes {
        initial
    } else if p.mbux_screen_bootstrap || p.corsair_a2dp() {
        crate::modes::Modes::from_info_with_audio_policy(&info, p.main_media_enabled(), false, true)
    } else { crate::modes::Modes::from_info(&info, p.enable_audio, box_bootstrap) };
    initial_modes.set_receiver_profile(&p.head_unit_profile);
    initial_modes.configure_initial_screen_return(&info, &p.head_unit_profile, desktop, p.skip_bluetooth_handoff);
    let m2pro_direct_handoff = m2pro_direct_handoff_allowed(
        m2pro_handoff,
        p.screen_resource_lifecycle,
        &initial_modes,
    );
    initial_modes.prepare_m2pro_video(
        m2pro_handoff && p.screen_resource_lifecycle && !m2pro_direct_handoff,
    );
    let startup_claim = p.shared_screen_claim(&initial_modes, current_info, receiver_model, desktop);
    let modes = Arc::new(Mutex::new(initial_modes));
    channel.bind_modes(modes.clone());
    if local_focus && disp_w > 0 && disp_h > 0 && root.get("enabledFeatures").and_then(Value::as_array)
        .is_some_and(|features| features.iter().any(|f| f.as_str() == Some("focusTransfer"))) {
        let focus = channel.focus_transfer.get_or_init(|| crate::receiver_ui::FocusSession::new(
            (disp_w, disp_h), session_info.setup_accepted_at));
        if let Some(owned) = display.and_then(|d| d.get("accessoryGiveFocus")).and_then(value_as_bool) {
            focus.update(owned, modes.lock().screen_grant_generation(), session_info.setup_accepted_at);
        }
    }
    p.pipeline.lock().touch_modes = Arc::downgrade(&modes);
    let screen_owned = Arc::new(std::sync::atomic::AtomicBool::new(modes.lock().screen_owned()));
    let audio_owned = Arc::new(std::sync::atomic::AtomicBool::new(modes.lock().audio_owned()));
    channel.buffered_ownership.publish(modes.lock().audio_can_send());
    let reply_buffered = channel.buffered_ownership.clone();
    let reply_audio = audio_owned.clone();
    let reply_audio_generation = receiver_audio_generation.clone();
    let observe_audio_return = !desktop && p.enable_audio;
    let rtsp_id = channel.trace_id();
    let reply_modes = modes.clone();
    let main_screen_id = display_uuid.clone().unwrap_or_else(|| "6E4E3B31-0E5B-4A8F-9F1B-2C5D7E9A0C11".into());
    let reply_display = main_screen_id.clone();
    let reply_owner = screen_owned.clone();
    let retained_screen = !p.screen_resource_lifecycle || ccnc || p.is_zhiduojing_aibox();
    // Startup claims also update the pump gate. Track the last UI notification separately
    // so a local regrant is published before the next incoming focus or page request.
    let last_ui_owner = std::sync::atomic::AtomicBool::new(screen_owned.load(std::sync::atomic::Ordering::Acquire));
    let reply_pipeline=p.pipeline.clone();
    let box_session = p.is_wireless_box();
    let event_trace = channel.id9_trace.get().cloned();
    let event_health = p.pipeline.clone();
    let event_owner = crate::callback_context::current();
    let observe_event: crate::rtsp::EventObserver = Arc::new(move |id, cause| {
        let (at, mut sample, m2pro_close) = {
            let health = event_health.lock();
            let summary = (m2pro_endpoint && cause != "open").then(|| (health.screen_owned, health.ui_requests,
                health.screen_setup_accepted, health.video_frames_written));
            (crate::timing::monotonic_nanos() / 1_000_000, health.last_video_tcp().cloned(), summary)
        };
        if let Some(tcp) = &mut sample { tcp.age_ms = at.saturating_sub(tcp.sampled_ms); }
        if let Some(owner) = &event_owner {
            crate::callback_context::sync_scope(owner.clone(), || {
                crate::emit_event_channel(id, at, cause, sample.as_ref());
                if m2pro_endpoint && cause == "open" {
                    emit_log(&format!("M2PRO: control=RTSP#{rtsp_id} event=RTSP#{id} opened"));
                } else if let Some((screen, requests, setup, frames)) = m2pro_close {
                    emit_log(&format!("M2PRO: control=RTSP#{rtsp_id} event=RTSP#{id} closed cause={cause} screen_phone={screen:?} requestUI={requests} screen_setup={setup} video_frames={frames}"));
                }
            });
        }
    });
    let apply_receiver_modes: crate::rtsp::CommandReply = Arc::new(move |message| {
        if !message.first_line.contains("/command") { return None; }
        let command = bplist::parse_rtsp(&message.body).ok()?;
        let mut modes = reply_modes.lock();
        capture_hid_screen_grant(message, &command, &modes, &reply_pipeline);
        let main_ui = command.get("type").and_then(Value::as_str) == Some("requestUI")
            && crate::receiver_ui::main_target(&command, Some(&reply_display));
        let previous_m2pro = modes.m2pro_transport().then(|| modes.main_transport_generation());
        // Untake can outrun the forceKeyFrame dispatcher, or arrive just as the
        // compatibility timer opens the gate but before any picture is written.
        let awaiting_m2pro_grant = previous_m2pro.is_some() && !modes.screen_owned();
        if main_ui { modes.receiver_main_ui(&command, message.received_at); }
        let previous_audio = (box_session || ccnc).then(|| (modes.audio_owned(), reply_audio_generation.load(std::sync::atomic::Ordering::Acquire)));
        let response = modes.response_at(&command, &reply_audio_generation, message.received_at);
        if let Some((was_owned, before)) = previous_audio {
            let generation = reply_audio_generation.load(std::sync::atomic::Ordering::Acquire);
            if before != generation {
                let tag = if ccnc { "HYUNDAI-CCNC" } else { "WIRELESS-BOX" };
                emit_log(&format!("{tag}: RTSP#{rtsp_id} receiver audio generation={generation} phone_owned={was_owned}->{} {}", modes.audio_owned(), modes.diagnostics()));
            }
        }
        let m2pro_return = awaiting_m2pro_grant && crate::screen::m2pro_screen_returned(&reply_pipeline, &mut modes, m2pro_handoff);
        // Publish the Take/return to the pause gate before another task can observe the new modes.
        if let Some(taken) = response.as_ref().and_then(|reply| reply.receiver_audio_take) {
            crate::emit_receiver_audio_take(taken);
        }
        let screen_owned = modes.screen_owned();
        let allowed = modes.main_video_allowed();
        // Record even a Take/Untake pair that falls entirely between two video frames.
        // Close the gate first on Take, arm configuration replay before reopening it.
        let retained_change = retained_screen && reply_owner.load(std::sync::atomic::Ordering::Acquire) != allowed;
        if retained_change {
            if !allowed { reply_owner.store(false, std::sync::atomic::Ordering::Release); }
            crate::screen::retained_screen_changed(&reply_pipeline, rtsp_id, allowed, modes.screen_grant_generation());
        }
        reply_owner.store(allowed, std::sync::atomic::Ordering::Release);
        reply_buffered.publish_with_gate(&reply_audio, modes.audio_can_send());
        if let (true, Some(reply)) = (observe_audio_return, response.as_ref()) {
            stage_receiver_audio_return(message, &modes, reply);
        }
        let mut health=reply_pipeline.lock();
        health.screen_owned=Some(modes.screen_owned());
        if previous_m2pro.is_some_and(|revision| !modes.can_open_main(revision)) {
            if let Some(trace) = crate::screen::installed_trace(&health, rtsp_id) {
                trace.reset_token().cancel();
            }
        }
        if m2pro_return || (retained_screen && modes.ccnc_return().is_none() && ((retained_change && allowed) ||
            matches!(command.get("type").and_then(Value::as_str), Some("requestUI" | "forceKeyFrame")))) {
            message.screen_reset = crate::screen::installed_trace(&health, rtsp_id).map(|trace| {
                if m2pro_return { trace.m2pro_start_token() }
                else if main_ui && modes.lincoln { trace.lincoln_ui_token() }
                else { trace.reset_token() }
            });
        }
        if command.get("type").and_then(Value::as_str)==Some("requestUI") { health.ui_requests+=1; }
        drop(health);
        let command_type = command.get("type").and_then(Value::as_str).unwrap_or("?");
        let m2pro_screen = (m2pro_endpoint && (command_type == "changeModes" ||
            (command_type == "requestUI" && crate::receiver_ui::main_target(&command, Some(&reply_display)))))
            .then(|| modes.screen_grant_generation());
        if matches!(command_type, "changeModes" | "requestUI") || (ccnc && command_type == "modesChanged") {
            let prefix = event_trace.as_deref().unwrap_or("MODES:");
            emit_log(&format!("{prefix} event applied type={} {}; reply_bytes={} RTSP#{rtsp_id} screenGrant={}",
                command_type,modes.diagnostics(),response.as_ref().map_or(0, |r| r.body.len()),
                modes.screen_grant_generation()));
        }
        drop(modes);
        if let Some(grant) = m2pro_screen {
            emit_log(&format!("M2PRO: control=RTSP#{rtsp_id} screen update type={command_type} phone_owned={screen_owned} grant={grant}"));
        }
        if last_ui_owner.swap(screen_owned, std::sync::atomic::Ordering::Relaxed) != screen_owned {
            crate::emit_receiver_ui("screenOwned", serde_json::json!({"owned": screen_owned}));
        }
        response.map(|reply| reply.body)
    });
    // The receiver can write the first event as soon as TCP connects. Install the
    // event cipher before the reader can consume any bytes.
    let event_cipher = shared_secret.as_ref().map(|shared| {
        let (read_key, write_key) = derive_event_keys(shared);
        ControlCipher::new(read_key, write_key)
    });
    let event_encrypted = event_cipher.is_some();
    let (event_channel, event_rx) = channel.spawn_event_with_cipher(
        ev_r, ev_w, event_cipher, Some(apply_receiver_modes.clone()), observe_event,
    );

    emit_log(&format!("AIRPLAY: 事件连接 RTSP#{} 建立，port={event_port} encrypted={event_encrypted}", event_channel.trace_id()));
    if let Some(trace) = channel.id9_trace.get() {
        emit_log(&format!("{trace} control=RTSP#{} event=RTSP#{}", channel.trace_id(), event_channel.trace_id()));
    }
    let event_for_bootstrap = event_channel.clone();
    let mut keepalive = KeepaliveTasks(Vec::new(), None, None);
    // Both rollback and manual pause keep the event socket until control teardown finishes.
    cleanup.event = Some(event_channel.clone());
    let iap_channel = root.get("enabledFeatures").and_then(Value::as_array)
        .is_some_and(|features| features.iter().any(|feature| feature.as_str() == Some("iAPChannel")));
    use crate::iap2_tunnel::Receiver as TunnelReceiver;
    let tunnel_receiver = if let Some(route) = p.corsair_audio {
        let decision = corsair_tunnel(&info, session_info.fresh, verified_receiver_key.is_some() &&
            shared_secret.is_some(), iap_channel, desktop);
        emit_log(&format!("CORSAIR: RTSP#{rtsp_id} audio={route:?} mainMedia={} freshInfo={} iAPChannel={iap_channel} type130={} reason={}",
            p.main_media_enabled(), session_info.fresh, decision.is_ok(), decision.err().unwrap_or("matched")));
        decision.is_ok().then_some(TunnelReceiver::Corsair)
    } else if is_diplay_receiver(&info) {
        iap_channel.then_some(TunnelReceiver::DiPlay)
    } else {
        // nbt-aacp waits for a type 130 connection before starting its Wi-Fi
        // iAP2 link. The Bluetooth subscription disappears after projection starts.
        let verified = shared_secret.is_some() && verified_receiver_key.as_ref()
            .is_some_and(|key| recovery_info_matches(&info, key, false));
        let matched = nbt_tunnel(&info, display_uuid.as_deref(), session_info.fresh, verified, &root, desktop)
            .then_some(TunnelReceiver::Nbt);
        if info.get("model").and_then(Value::as_str) == Some("NBT") {
            emit_log(&format!("NBT: RTSP#{rtsp_id} type130={} freshInfo={} verified={verified} iAPChannel={iap_channel} desktop={desktop} recoveringPin={recovering}",
                session_tunnel(matched, recovering).is_some(), session_info.fresh));
        }
        matched
    };
    let tunnel = shared_secret.zip(session_tunnel(tunnel_receiver, recovering))
        .map(|(shared, receiver)| crate::iap2_tunnel::Target {
            receiver, host: p.car_ip.clone(), factory: factory.clone(), shared,
        });
    // /info can identify a desktop after the Android profile was selected. Use
    // one decision for the synchronous start callback and the HID observer.
    let bmw_tracks = SessionOptions::observe_mgu_tracks(p, desktop);
    let wifi_iap = crate::wifi_iap2::WifiIap2::start_for_receiver(channel.clone(), &p.device_id, &p.device_name,
        &p.head_unit_profile, shutdown.clone(), tunnel, bmw_tracks);
    let wifi_iap_id = wifi_iap.id;
    cleanup.wifi_iap2 = Some(wifi_iap);
    let mut consumer_hid = crate::consumer_hid::ConsumerHid::for_session_with_outback(wifi_iap_id, &info, &main_screen_id, denso_outback)
        .with_local_phone_dedup(p.carwith_display.is_none() || p.system_carlife_source)
        .with_call_control_trace(p.system_carlife_source);
    let bmw_track_hid = bmw_tracks.then(|| consumer_hid.observe_track_hid());
    {
        let mut state = p.pipeline.lock();
        state.wifi_id = wifi_iap_id;
        state.bmw_track_hid = bmw_track_hid;
    }
    let initially_owned=modes.lock().screen_owned();
    p.pipeline.lock().screen_owned=Some(initially_owned);
    let cadillac_handoff = cadillac_handoff_allowed(p, desktop, box_bootstrap, verified_receiver_key.is_some());
    if p.head_unit_profile == "gm_cadillac" {
        emit_log(&format!("CADILLAC: RTSP#{rtsp_id} handoff={cadillac_handoff} peer={} verified={} desktop={desktop} box={box_bootstrap}",
            p.cadillac_bluetooth_handoff, verified_receiver_key.is_some()));
    }
    let (first_frame_written, handoff_first_frame) = if (m2pro_handoff && !m2pro_direct_handoff) || cadillac_handoff {
        let (written, first_frame) = watch::channel(None);
        (Some(MainFrameSignal { modes: modes.clone(), written }), Some(first_frame))
    } else { (None, None) };
    let screen_session=Arc::new(ScreenSession {
        startup_claim,
        control:channel.clone(), shutdown, wifi_iap_id, factory:factory.clone(), params:p.clone(), shared:shared_secret,
        software_receiver:desktop,
        uuid:main_screen_id.clone(),
        hevc_allowed, keep_stats:keep_alive_stats, display:(disp_w,disp_h), owned:screen_owned.clone(),
        commands:screen_ready, transport_failures:tokio::sync::watch::channel(None).0,
        bootstrap_event: if screen_first { Some(event_for_bootstrap) } else { None },
        bootstrap_hids: if screen_first { id9_hid_ids(&info, display_uuid.as_deref()) } else { Vec::new() },
        activated:std::sync::atomic::AtomicBool::new(false), mapped_touch_grant:std::sync::atomic::AtomicU64::new(0), resource_state:tokio::sync::Mutex::new(Default::default()),
        first_frame_written,
        m2pro_first_request: (m2pro_handoff && !m2pro_direct_handoff).then(|| watch::channel(Default::default()).0),
    });
    let cluster = crate::cluster_screen::Commands::new(&info, &root, screen_session.clone(), session_info.setup_accepted_at,
        session_info.bmw_map_context && !desktop, &mut keepalive.0);
    let (control_ui_tx, control_ui_rx) = mpsc::unbounded_channel();
    let current = screen_session.clone();
    let screen_change: Option<fn(&Value) -> bool> = if p.is_zhiduojing_aibox() {
        Some(crate::rtsp::control_screen_change)
    } else if ccnc {
        Some(crate::rtsp::control_ccnc_screen_change)
    } else { None };
    keepalive.0.push(crate::wifi_iap2::spawn_control_ingress(control_inbound, wifi_iap_id, stop.clone(), session_info.setup_accepted_at,
        screen_change, move || current.session_is_live(), control_ui_tx));
    keepalive.0.push(spawn_event_dispatcher(
        event_rx,
        control_ui_rx,
        apply_receiver_modes,
        channel.clone(),
        p.pipeline.clone(),
        cluster,
        wifi_iap_id,
        modes.clone(),
        p.screen_resource_lifecycle.then(|| screen_session.clone()),
        touch_tx,
        key_tx,
        p.carwith_display.is_none() || p.system_carlife_source,
        consumer_hid,
        limited_ui,
        p.carlife_theme.clone(),
        Some(main_screen_id),
        // 触摸的「显示空间」分母，优先级：
        //  ① /info 报的显示器尺寸（真车会给真实值）
        //  ② `--touch-display` 手动指定（仅无有效上报时使用；历史 WinPlay 按窗口
        //     2732x794 算 HID 坐标；这个历史兜底不是宝马的固定尺寸）
        //  ③ 协商的屏幕尺寸
        // 绝不能用 max(1) 当分母：x_raw*编码宽/1 溢出后被 clamp 到边界，
        // 表现是「每一下都落在右下角」（2026-10-23 23:38 定位）。
        {
            let (dw, dh) = match (disp_w, disp_h) {
                (0, _) | (_, 0) => p.touch_display.unwrap_or((p.width, p.height)),
                v => v,
            };
            (dw.max(1), dh.max(1))
        },
        TouchSurface::for_receiver(p.carwith_display.is_some(), !desktop && receiver_centers_carwith(&info),
            (disp_w,disp_h), p.touch_rect, &p.pipeline),
        p.touch_size.clone(),
        stop.clone(),
    ));

    // 激活等待与后续音频协商期间也必须保持会话存活。
    // 句柄由协商结果持有；协商失败/取消时 Drop 自动停止本轮任务。
    let idle_only = crate::udp_keepalive::idle_only(&p.head_unit_profile, p.id9_screen_bootstrap, mbux_media_compat, desktop);
    let mut heartbeat_tasks = spawn_keepalive_loops(
        channel.clone(), factory.clone(), keep_alive_port, p.car_ip.clone(), stop.clone(), Some(wifi_iap_id), idle_only,
        p.pipeline.clone(), p.head_unit_profile == "bmw_id9",
    );
    keepalive.0.append(&mut heartbeat_tasks.0);
    if p.head_unit_profile == "bmw_id85" && !desktop && p.request_receiver_stats {
        keepalive.0.push(crate::callback_context::spawn(crate::audio_metrics::run(
            channel.clone(), p.pipeline.clone(), stop.clone())));
    }
    emit_log("AIRPLAY: 事件通道已建立，UDP/feedback 保活已启动（RECORD 前）");
    keepalive.2 = Some(timing);
    // BMW box activates the session before resource negotiation and video SETUP.
    let (declaration, initial_screen_revision) = {
        let m = modes.lock();
        (m.declaration(),m.screen_generation())
    };
    emit_log(&format!("TIMING: before RECORD {}",p.pipeline.lock().timing.summary()));
    // A retired connection's /info must not authorize a PCM -> AAC fallback.
    // Keep the existing bootstrap decisions for automatic and AAC-first sessions.
    let media_info = if p.audio_codec == "pcm" { &auxiliary_info } else { &info };
    let media_plan = || async {
        let plan = media_setup_candidates(media_info, &p.audio_codec, nbt_mode,
            p.id9_screen_bootstrap || mbux_media_compat, p.carwith_media_rate.as_ref()).await;
        log_pcm_plan(rtsp_id, &p.audio_codec, media_info, &plan);
        plan
    };
    let mut audio = None;
    if nbt_mode {
        emit_log("NBT: screen TCP -> audio SETUP -> single RECORD; media waits for activation");
        audio = screen_session.bootstrap_before_record_with(&modes, async {
            if !p.enable_audio { return Ok(None); }
            for codec in media_plan().await {
                if let Some(audio) = negotiate_audio(&channel,&factory,shared_secret.as_ref(),p,false,&info,codec).await {
                    return Ok(Some(audio));
                }
            }
            Err("NBT: no declared media format could be opened; RECORD not sent".into())
        }).await?;
    } else if p.is_zhiduojing_aibox() {
        screen_session.bootstrap_aibox(&modes).await?;
    } else if p.mbux_screen_bootstrap || screen_first {
        screen_session.bootstrap_before_record(&modes).await?;
    } else if ccnc {
        screen_session.activate_ccnc(&modes).await?;
    } else {
        screen_session.activate_shared(&modes, &declaration).await?;
    }
    emit_log(&format!("TIMING: after RECORD/resource response {}",p.pipeline.lock().timing.summary()));
    // #346: Some receivers keep Wi-Fi iAP2 silent even during playback.
    // Require continuity across both control sockets and a live, authenticated BT route.
    let recovery_link = if recovering {
        let link = crate::wifi_iap2::PairingLink::capture(wifi_iap_id).ok_or(crate::pairing::RECEIVER_PROOF_REJECTED)?;
        let bluetooth = can_recover_over_bluetooth(early_pk_missing, &info,
            replacement_matches_m2, wifi_iap_id, || factory.pairing_recovery_bluetooth());
        if bluetooth {
            emit_auth_log("PAIR: confirmed 0x4301 Bluetooth route and both M2 proofs; Wi-Fi iAP2 silent");
        } else if !link.wait_ready(stop.clone(), PAIRING_WIFI_WAIT).await ||
            !factory.pairing_recovery_allowed(false, wifi_iap_id) || !link.ready() {
            emit_auth_log("PAIR: no matching Wi-Fi MFi proof; keeping previous receiver pin");
            return Err(crate::pairing::RECEIVER_PROOF_REJECTED.into());
        }
        Some((link, bluetooth))
    } else { None };
    p.pipeline.lock().control_ready=true;

    let request_handoff = should_request_bluetooth_handoff(box_bootstrap, p.desktop_receiver, p.skip_bluetooth_handoff);
    // Keep the authenticated Bluetooth route until the pin is committed even
    // when type 130 itself is suppressed for this recovery connection.
    let nbt_handoff = request_handoff && defer_nbt_handoff(&info, tunnel_receiver, recovering);
    if nbt_handoff && recovering {
        emit_log(&format!("NBT: WIFI-IAP#{wifi_iap_id} defer Bluetooth handoff until pin commit and Wi-Fi readiness"));
    }
    let mgu_handoff = request_handoff && p.bmw_capabilities
        && (receiver_model == "MGU" || receiver_model.starts_with("MGU-"));
    if box_bootstrap && !p.desktop_receiver {
        if p.skip_bluetooth_handoff && !m2pro_handoff {
            emit_log("HANDOFF: disableBluetooth skipped by profile");
        } else if request_handoff && !mgu_handoff && !nbt_handoff {
            let result=request_bluetooth_handoff(&channel, &p.device_id,
                || crate::wifi_iap2::is_active(wifi_iap_id), stop.clone()).await;
            match result {
                Some(Ok(reply)) => {
                    let business=bplist::parse_rtsp(&reply.body).ok().and_then(|v|v.get("status").and_then(Value::as_int));
                    emit_log(&format!("HANDOFF: disableBluetooth rtsp_status={} business_status={business:?}; request only, keep_session_allowed={} wifi_phase={} {}",
                        reply.status(),crate::wifi_iap2::can_keep_generation(wifi_iap_id),crate::wifi_iap2::phase(wifi_iap_id),crate::wifi_iap2::ingress_summary(wifi_iap_id)));
                }
                Some(Err(error)) => emit_log(&format!("HANDOFF: disableBluetooth failed: {error}; no automatic resend")),
                None => return Err("交接请求取消或会话代次已失效".into()),
            }
        }
        if let Err(error) = screen_session.claim_box_startup_screen(&modes,initial_screen_revision).await {
            emit_log(&format!("BMW-MGU: startup screen claim failed: {error}; preserve control/audio and wait for receiver UI"));
        }
        if m2pro_handoff {
            let screen = modes.lock().diagnostics();
            emit_log(&format!("M2PRO: control=RTSP#{rtsp_id} startup screen {screen} direct_handoff={m2pro_direct_handoff}"));
        }
    }
    if let Some(first_frame) = handoff_first_frame {
        let session = screen_session.clone();
        let event = event_channel.clone();
        let device = p.device_id.clone();
        let stop_handoff = stop.clone();
        keepalive.0.push(crate::callback_context::spawn(async move {
            if cadillac_handoff {
                cadillac_handoff_after_screen(&session, first_frame, stop_handoff, &event).await;
                return;
            }
            emit_log(&format!("M2PRO: RTSP#{rtsp_id} disableBluetooth waiting for main forceKeyFrame or first screen frame"));
            let handoff_current = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
                event.while_event_open(|| crate::wifi_iap2::while_rtsp_live(wifi_iap_id, write)).flatten()
            };
            m2pro_handoff_after_screen(&session, &device, first_frame, &handoff_current).await;
        }));
    }

    // On MGU the iPhone publishes the initial screen owner before asking the receiver
    // to retire Bluetooth. The receiver may retain the screen and may initiate iAP only later.
    // #388: verified M2PRO with an initially locked screen (2/2 NEVER/NEVER) skips prebuilt
    // type 110 and retires Bluetooth once right after the initial screen decision so Untake
    // opens a single clean type 110 with zero TEARDOWN.
    let handoff = (mgu_handoff || m2pro_direct_handoff).then(|| async {
        let event = event_channel.clone();
        let current = move |write: &mut dyn FnMut() -> std::io::Result<usize>| {
            event.while_event_open(|| crate::wifi_iap2::while_rtsp_live(wifi_iap_id, write)).flatten()
        };
        if mgu_handoff {
            emit_log(&format!("HANDOFF: MGU initial screen decision complete; {}; wifi_phase={} {}",
                modes.lock().diagnostics(), crate::wifi_iap2::phase(wifi_iap_id), crate::wifi_iap2::ingress_summary(wifi_iap_id)));
            start_mgu_handoff(&mut keepalive.0, channel.clone(), p.device_id.clone(),
                screen_session.shutdown.clone(), current).await?;
            if !crate::wifi_iap2::is_active(wifi_iap_id) { return Err("MGU handoff session expired".into()); }
        } else {
            emit_log(&format!("M2PRO: RTSP#{rtsp_id} direct handoff starting after initial screen decision (no prebuilt type 110); {}",
                modes.lock().diagnostics()));
            start_m2pro_direct_handoff(&mut keepalive.0, channel.clone(), p.device_id.clone(),
                screen_session.shutdown.clone(), current).await?;
            if !crate::wifi_iap2::is_active(wifi_iap_id) { return Err("M2PRO direct handoff session expired".into()); }
        }
        Ok(())
    });
    let retry_screen = activate_screen_before_handoff(&screen_session, &modes, handoff, mbux_media_compat, recovering).await?;
    // ---- 9. 音频流 SETUP（会话已激活后再试；失败只记录）----
    // The phone is the resource arbiter. CatPlay marks changeModes FromAccessory;
    // sending it to BMW returned 422. Initial local ownership was already published via
    // modesChanged before stream SETUP. Receiver borrow/take requests still gate packets.
    {
        let modes = modes.lock();
        channel.buffered_ownership.publish_with_gate(&audio_owned, modes.audio_can_send());
    }
    emit_log(&format!("AUDIO: enabled={} preference={} owner_controller={}", p.main_media_enabled(), p.audio_codec, modes.lock().audio_owned()));
    let mut audio_retries = Vec::new();
    if p.enable_audio && ccnc {
        let candidates = p.ccnc_media_candidates(&auxiliary_info);
        log_pcm_plan(rtsp_id, &p.audio_codec, &auxiliary_info, &candidates);
        emit_log(&format!("HYUNDAI-CCNC: RTSP#{rtsp_id} waiting for audible MEDIA before claim and SETUP candidates={candidates:?}"));
        let _ = auxiliary_input.buffered_owner.set(channel.buffered_ownership.subscribe());
    } else if p.main_media_enabled() && !nbt_mode {
        let candidates = if let Some(candidates) = idc23_initial_aac {
            channel.log_idc23(format!("ID9-150: RTSP#{} mono_ms={} initial_media type103_skipped=true candidates={candidates:?}",
                channel.trace_id(), crate::timing::monotonic_nanos() / 1_000_000));
            candidates
        } else {
            let mut candidates = media_plan().await;
            if buffered_offered {
                prioritize_buffered_media(&info, &root, &mut candidates, &p.audio_codec);
                emit_log(&format!("BUFFERED-AUDIO: session_features={:?} type103_media_output_aac48={} candidates={candidates:?}",
                    root.get("enabledFeatures"), declares_media(&info, AudioCodec::BufferedAac)));
            }
            candidates
        };
        let mut buffered_failed = false;
        for codec in candidates {
            if buffered_failed { emit_log(&format!("BUFFERED-AUDIO: after type103 failure trying {codec:?} type={}", codec.stream_type())); }
            let (result, crossed_readiness) = crate::wifi_iap2::watch_media_attempt(
                || mbux_media_compat.then_some(wifi_iap_id).and_then(crate::wifi_iap2::transport_readiness),
                negotiate_audio(&channel, &factory, shared_secret.as_ref(), p, desktop, &info, codec),
            ).await;
            audio = result;
            if audio.is_some() { break; }
            if crossed_readiness && codec != AudioCodec::BufferedAac { audio_retries.push(codec); }
            buffered_failed |= codec == AudioCodec::BufferedAac;
        }
        if audio.is_none() { emit_log("AUDIO: no usable media stream; retain video/control"); }
    }

    // Retry only streams that failed before readiness or across a link reset.
    // A rejection entirely within one ready generation stays final.
    if retry_screen || (audio.is_none() && !audio_retries.is_empty()) {
        let ready = crate::wifi_iap2::wait_transport_ready(wifi_iap_id, stop.clone(), Duration::from_secs(3)).await;
        emit_log(&format!("MBUX-MEDIA: retry_barrier={ready} screen={retry_screen} audio={audio_retries:?}; no extra RECORD"));
        if ready {
            if retry_screen && crate::wifi_iap2::transport_ready(wifi_iap_id) {
                if let Err(error)=screen_session.reconcile_resource(&modes, None).await {
                    p.pipeline.lock().video_stream="FAILED".into();
                    emit_log(&format!("MBUX-MEDIA: one screen retry rejected: {error}; await real resource/UI event"));
                }
            }
            if audio.is_none() {
                for codec in audio_retries {
                    if !crate::wifi_iap2::transport_ready(wifi_iap_id) { break; }
                    audio = negotiate_audio(&channel, &factory, shared_secret.as_ref(), p, desktop, &info, codec).await;
                    if audio.is_some() {break;}
                }
            }
        }
    }

    if let Some(task) = crate::mic_probe::spawn(channel.clone(), factory.clone(), shared_secret, p, &auxiliary_info, stop.clone()) {
        keepalive.0.push(task);
    }
    p.pipeline.lock().audio_ready=audio.is_some();
    if shared_secret.is_some() && p.receiver_id.is_some() {
        // The receiver may keep main audio across reconnect. Wait independently
        // even when the new session uses mixed navigation audio.
        let (params, channel, modes) = (p.clone(), channel.clone(), modes.clone());
        keepalive.0.push(crate::callback_context::spawn(async move {
            crate::aux_setup::VolumeRestore::for_session(&params, crate::aux_setup::Kind::Navigation, None)
                .recover_on_reconnect(&channel, &modes).await;
        }));
    }
    if let Some(audio) = audio.as_mut() {
        audio.set_ownership(audio_owned.clone());
        emit_log(&format!("AUDIO: actual sender rate={}Hz timestamp clock; SPF={}",audio.sample_rate(),audio.samples_per_packet()));
    }

    // Resource-managed screens can be returned or rejected. The stop path snapshots them
    // after the workers exit. Only the legacy path has an unconditional successful SETUP.
    let mut streams = Vec::new();
    if !p.screen_resource_lifecycle {
        streams.push(Value::dict(vec![("type", Value::int(110)), ("uuid", Value::str(&screen_session.uuid))]));
    }
    if let Some(audio) = audio.as_ref() { streams.push(Value::dict(vec![("type", Value::int(audio.stream_type()))])); }
    if let Some((link, bluetooth)) = recovery_link {
        let pin = PairingPin {
            key: verified_receiver_key.ok_or(crate::pairing::RECEIVER_PROOF_REJECTED)?,
            mfi: box_bootstrap || p.mbux_screen_bootstrap,
        };
        finish_pairing_recovery(bluetooth, link, factory.as_ref(), &channel, &recovery_shutdown,
            || write_pairing_marker(std::path::Path::new(&paired_marker), Some(&pin), saved_pin.as_ref())).await?;
        if p.head_unit_profile == "bmw_id6" {
            emit_auth_log(&format!("PAIR: ID6 RTSP#{} stage=recovery_committed proof={}",
                channel.trace_id(), if bluetooth { "bluetooth" } else { "wifi_iap2" }));
        }
        emit_auth_log(&format!("PAIR: receiver key RTSP#{} stage=pin_recovered key_fp={}", channel.trace_id(),
            receiver_key_fingerprint(&pin.key)));
        // Only a committed replacement may release Android's credential inbox.
        report_connected(p.screen_resource_lifecycle);
    }
    // The NBT tunnel is optional. Do not hold up media, interrupt pairing
    // recovery, or retire Bluetooth on a failed/replaced Wi-Fi link.
    if nbt_handoff {
        if let Some(link) = nbt_retirement_link(wifi_iap_id, recovery_link.map(|(link, _)| link)) {
            let session = screen_session.clone();
            let event = event_channel.clone();
            let stop_handoff = stop.clone();
            keepalive.0.push(crate::callback_context::spawn(async move {
                nbt_handoff_when_ready(link, &session.control, &event, &session.shutdown,
                    &session.params.device_id, stop_handoff).await;
            }));
        } else {
            emit_log(&format!("NBT: WIFI-IAP#{wifi_iap_id} keep Bluetooth: optional writer stopped"));
        }
    }
    let speech_resource=Arc::new(crate::speech_resource::SpeechResource::new(channel.clone(),modes.clone(),audio_owned.clone()));
    let route_resource = speech_resource.clone();
    let route_shutdown = screen_session.shutdown.clone();
    let kinds = independent_audio_kinds(p, &auxiliary_info);
    let box_navigation = auxiliary_input.box_navigation && kinds.contains(&crate::aux_setup::Kind::Navigation);
    let buffered_media = audio.as_ref().is_some_and(|out| out.stream_type() == 103);
    let realtime_media_rebuild = supports_realtime_media_rebuild(p, &info, desktop);
    let realtime_media = realtime_media_rebuild && audio.as_ref().is_some_and(|out| out.stream_type() == 102);
    let shared_input = p.microphone_probe.is_some() && crate::mic_probe::shared_format(&auxiliary_info).is_some();
    let aux_audio=if shared_input || p.can_bridge_calls(&auxiliary_info) || p.enable_audio && (ccnc || !kinds.is_empty() || buffered_media || realtime_media
        || crate::aux_audio::ringtone::supported(&auxiliary_info)) {
        shared_secret.map(|shared|crate::aux_audio::Session {
            kinds,
            control:channel.clone(),factory:factory.clone(),params:p.clone(),shared,info:auxiliary_info,resource:speech_resource.clone(),
            receiver_audio_generation: receiver_audio_generation.clone(),
            realtime_media_rebuild,
            box_navigation,
            media_codec:Mutex::new(audio.as_ref().map(|a|match (a.stream_type(), a.sample_rate()) {
                (103, _) => AudioCodec::BufferedAac, (102, 44100) => AudioCodec::Aac441, (102, _) => AudioCodec::Aac,
                (100, 44100) => AudioCodec::Pcm441, _ => AudioCodec::Pcm,
            })),
        })
    }else{None};
    let independent_output = aux_audio.as_ref().is_some_and(|session| session.kinds.contains(&crate::aux_setup::Kind::Navigation));
    let navigation_audio = navigation_audio_for_session(p, desktop, audio.is_some(), independent_output, auxiliary_input);
    keepalive.0.push(crate::callback_context::spawn(async move {
        route_resource.follow_navigation_route(route_shutdown, crate::speech_resource::projected_route_generation,
            crate::speech_resource::with_projected_route_write, navigation_audio).await;
    }));
    keepalive.1 = cleanup.wifi_iap2.take();
    Ok(AirplayOutcome {
        audio_resource: crate::audio_resource::AudioResource { receiver_audio_generation, control: channel.clone(), modes, owned: audio_owned, serial:speech_resource.serial() },
        aux_audio,
        control: channel,
        event: event_channel,
        audio,
        keepalive,
        teardown_streams: streams,
        resource_session: p.screen_resource_lifecycle.then(|| screen_session.clone()),
    })
    }.await;
    match result {
        Ok(outcome)=>{cleanup.transfer();Ok(outcome)}
        Err(error)=>{cleanup.finish().await;Err(error)}
    }
}

fn report_connected(resource_managed: bool) {
    emit_state("connected", if resource_managed { "控制会话就绪；视频通道随主屏使用权建立" }
        else { "控制会话与视频通道就绪；车机显示尚未确认" });
}

pub(crate) async fn activate_screen_before_handoff(
    screen_session: &crate::screen_session::ScreenSession,
    modes: &Arc<Mutex<crate::modes::Modes>>,
    handoff: Option<impl std::future::Future<Output = Result<(), String>>>,
    retry_on_readiness: bool,
    recovering: bool,
) -> Result<bool, String> {
    let mut retry_screen = false;
    // ---- 6. 屏幕流 SETUP ----
    screen_session.activated.store(true, std::sync::atomic::Ordering::Release);
    emit_log(&format!("SCREEN-LIFECYCLE: session enabled={} initial={}", screen_session.params.screen_resource_lifecycle,modes.lock().diagnostics()));
    if screen_session.params.screen_resource_lifecycle {
        let (result, crossed_readiness) = crate::wifi_iap2::watch_media_attempt(
            || retry_on_readiness.then_some(screen_session.wifi_iap_id).and_then(crate::wifi_iap2::transport_readiness),
            screen_session.reconcile_after_record(modes),
        ).await;
        if let Err(error) = result {
            retry_screen = crossed_readiness;
            screen_session.note_reconcile_failure();
            emit_log(&format!("SCREEN-LIFECYCLE: initial video failed: {error}; preserve audio/control"));
        }
    } else {
        let screen = screen_session.open().await?;
        screen_session.install(screen).await?;
    }
    if !recovering { report_connected(screen_session.params.screen_resource_lifecycle); }
    if let Some(request) = handoff { request.await?; }
    Ok(retry_screen)
}

pub(crate) fn navigation_audio_for_session(p: &AirplayParams, desktop: bool, main_audio: bool,
    independent_output: bool, input: Arc<crate::aux_audio::Input>) -> Option<crate::speech_resource::NavigationAudio> {
    if desktop { return None; }
    let profile = match p.head_unit_profile.as_str() {
        // The receiver can accept type 101 even when main media SETUP failed.
        "bmw_id85" if main_audio || (p.id85_independent_navigation() && independent_output) => "bmw_id85",
        // #311: leave the independent navigation option (including fallback) untouched.
        "gm_cadillac" if main_audio && !p.independent_navigation_audio && !independent_output => "gm_cadillac",
        _ => return None,
    };
    Some(crate::speech_resource::NavigationAudio {
        profile, input, independent_output,
        self_capture: profile == "bmw_id85" && p.carwith_media_rate.is_none(),
        pipeline: p.pipeline.clone(),
    })
}

pub(crate) fn independent_audio_kinds(p: &AirplayParams, info: &Value) -> &'static [crate::aux_setup::Kind] {
    use crate::aux_setup::{supports, Kind};
    let navigation = p.independent_navigation_audio && supports(info, Kind::Navigation);
    // Speech still borrows/restores main audio through SpeechResource. Select
    // that implemented lane from its exact output declaration, not identity.
    let speech = supports(info, Kind::Speech);
    match (speech, navigation) {
        (true, true) => &[Kind::Speech, Kind::Navigation],
        (true, false) => &[Kind::Speech],
        (false, true) => &[Kind::Navigation],
        (false, false) => &[],
    }
}

pub(crate) fn is_diplay_receiver(info: &Value) -> bool {
    ["name", "model", "manufacturer"].into_iter().any(|key|
        info.get(key).and_then(Value::as_str).is_some_and(|v| v.to_ascii_lowercase().contains("diplay")))
}

// A replacement key is verified before the new pin is committed. A failed
// optional SETUP clears the Wi-Fi writer and invalidates both PairingLink proof
// paths. Keep the original command transport throughout that one recovery.
fn session_tunnel(receiver: Option<crate::iap2_tunnel::Receiver>, recovering_pin: bool)
    -> Option<crate::iap2_tunnel::Receiver> {
    receiver.filter(|kind| !recovering_pin || *kind != crate::iap2_tunnel::Receiver::Nbt)
}

fn nbt_identity(info: &Value) -> bool {
    let Some(fields) = info.as_dict() else { return false };
    [("manufacturer", "BMW"), ("model", "NBT")].into_iter().all(|(key, expected)| {
        let mut matches = fields.iter().filter(|(name, _)| name.as_str() == Some(key));
        matches.next().and_then(|(_, value)| value.as_str()) == Some(expected) && matches.next().is_none()
    })
}

// Recovery requires fresh verified /info above. Missing iAPChannel or a different
// display prevents type 130, but does not make it safe to drop the Bluetooth proof.
fn defer_nbt_handoff(info: &Value, receiver: Option<crate::iap2_tunnel::Receiver>, recovering_pin: bool) -> bool {
    receiver == Some(crate::iap2_tunnel::Receiver::Nbt) ||
        (recovering_pin && receiver.is_none() && nbt_identity(info))
}

fn nbt_retirement_link(id: u64, recovery: Option<crate::wifi_iap2::PairingLink>) -> Option<crate::wifi_iap2::PairingLink> {
    // DETECT may restart Wi-Fi iAP2 on this RTSP socket just after commit.
    // Never transfer the old proof to a newly captured generation.
    recovery.or_else(|| crate::wifi_iap2::PairingLink::capture(id)).filter(|link| link.id == id)
}

// nbt-aacp cp_airplay.c declares this main display, independently of the phone's
// selected BMW profile. Do not apply DiPlay's desktop or screen behavior to NBT.
fn nbt_tunnel(info: &Value, main: Option<&str>, fresh: bool, verified: bool, setup: &Value, desktop: bool) -> bool {
    const MAIN: &str = "e5f7a68d-7b0f-4305-984b-974f677a150b";
    let unique = |value: &Value, key: &str| value.as_dict().is_some_and(|fields|
        fields.iter().filter(|(name, _)| name.as_str() == Some(key)).count() == 1);
    if !fresh || !verified || desktop || !main.is_some_and(|id| crate::receiver_ui::same_uuid(id, MAIN)) ||
        !nbt_identity(info) || !unique(info, "displays") || (info.get("pk").is_some() && !unique(info, "pk")) ||
        !unique(setup, "enabledFeatures") || !setup.get("enabledFeatures").and_then(Value::as_array)
            .is_some_and(|list| list.iter().filter(|v| v.as_str() == Some("iAPChannel")).count() == 1) {
        return false;
    }
    let Some(displays) = info.get("displays").and_then(Value::as_array) else { return false };
    if !(1..=2).contains(&displays.len()) { return false; }
    let mut found = false;
    for display in displays {
        let Some(uuid) = display_uuid(display) else { return false };
        if !unique(display, "type") { return false; }
        let is_main = crate::receiver_ui::same_uuid(&uuid, MAIN);
        match display.get("type").and_then(Value::as_int) {
            Some(110) if is_main && !found => {
                let (w, h) = read_display_size(display);
                if w == 0 || h == 0 { return false; }
                found = true;
            }
            Some(111) if !is_main => {}
            _ => return false,
        }
    }
    found
}

async fn nbt_handoff_when_ready(
    link: crate::wifi_iap2::PairingLink, control: &RtspChannel, event: &RtspChannel,
    shutdown: &crate::shutdown::EngineShutdown, device: &str, stop: Arc<Notify>,
) {
    let id = link.id;
    let Some(generation) = link.wait_for_retirement(stop).await else {
        emit_log(&format!("NBT: WIFI-IAP#{id} keep Bluetooth: Wi-Fi handoff unavailable"));
        return;
    };
    let ingress = control.iap_ingress();
    let checked = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
        shutdown.while_running(|| control.while_session_live(||
            event.while_event_open(|| ingress.while_nbt_retirement_ready(link, write))))
            .flatten().flatten().flatten()
    };
    let body = disable_bluetooth_body(device);
    match control.bluetooth_handoff(&body, None, Some(&checked)).await {
        Ok(reply) => emit_log(&format!("NBT: WIFI-IAP#{id} disableBluetooth status={} generation={generation}", reply.status())),
        Err(error) => emit_log(&format!("NBT: WIFI-IAP#{id} disableBluetooth skipped or failed: {error}; keep media")),
    }
}

// #544: shared UUIDs alone also occur on desktop receivers and patched Audi units.
// Require the current authenticated session's Lincoln identity and main-screen HID pair.
fn corsair_tunnel(info: &Value, fresh: bool, verified: bool, channel: bool, desktop: bool)
    -> Result<(), &'static str> {
    if desktop || !fresh || !verified { return Err("session"); }
    if !channel { return Err("feature"); }
    if !info.get("model").and_then(Value::as_str).is_some_and(|model|
        ["Lincoln", "Lincoln Zephyr"].iter().any(|name| model.trim().eq_ignore_ascii_case(name))) {
        return Err("model");
    }
    if info.get("displays").and_then(Value::as_array).is_none_or(|screens| screens.len() != 2) ||
        !crate::cluster_screen::declares_diplay_displays(info) { return Err("displays"); }
    if ["hidDevices", "hids", "hid"].iter().any(|key| info.get(key).is_some_and(|list|
        list.as_array().is_none_or(|devices| devices.len() > crate::consumer_hid::MAX_HID_DEVICES))) {
        return Err("hid_list");
    }
    let ids = id9_hid_ids(info, Some(crate::cluster_screen::DIPLAY_MAIN_UUID));
    if !["2a2a2a2a", "2a2a2a2b"].iter().all(|&required|
        ids.iter().any(|id| crate::consumer_hid::identity(id).as_deref() == Some(required))) {
        return Err("hid");
    }
    Ok(())
}
fn should_request_bluetooth_handoff(box_bootstrap: bool, desktop_receiver: bool, skip: bool) -> bool {
    box_bootstrap && !desktop_receiver && !skip
}

fn is_m2pro_airplay_model(model: &str) -> bool {
    model.eq_ignore_ascii_case("Angle") || model.eq_ignore_ascii_case("M2PRO")
}

fn m2pro_direct_handoff_allowed(
    m2pro_handoff: bool,
    screen_resource_lifecycle: bool,
    modes: &crate::modes::Modes,
) -> bool {
    m2pro_handoff && screen_resource_lifecycle && modes.m2pro_locked_initial_screen()
}

fn is_denso_outback(info: &Value, bluetooth_confirmed: bool) -> bool {
    info.get("model").and_then(Value::as_str).is_some_and(|model| model.eq_ignore_ascii_case("Outback")) &&
        match info.get("manufacturer").and_then(Value::as_str).map(str::trim).filter(|name| !name.is_empty()) {
            Some(name) => name.eq_ignore_ascii_case("DENSO"),
            None => bluetooth_confirmed,
        }
}

#[derive(serde::Serialize, serde::Deserialize)]
struct M2ProPin {
    identifier: Vec<u8>,
    public_key: Option<[u8; 32]>,
}

impl M2ProPin {
    fn read(path: &std::path::Path) -> std::io::Result<Option<Self>> {
        match std::fs::read(path) {
            Ok(bytes) => serde_json::from_slice(&bytes).map(Some).map_err(std::io::Error::other),
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(None),
            Err(error) => Err(error),
        }
    }

    fn save(&self, path: &std::path::Path) -> std::io::Result<()> {
        let temporary = path.with_extension("m2pro.tmp");
        let result = std::fs::write(&temporary, serde_json::to_vec(self)?)
            .and_then(|_| std::fs::rename(&temporary, path));
        if result.is_err() { let _ = std::fs::remove_file(temporary); }
        result
    }
}

fn m2pro_endpoint_matches(
    proof: &crate::pairing::ReceiverProof, saved: &std::io::Result<Option<M2ProPin>>,
    can_learn: bool, link_key: Option<&[u8; 32]>,
) -> bool {
    if proof.identifier.is_empty() || proof.identifier.len() > 256 ||
        link_key.is_some_and(|key| !proof.verifies(key)) {
        return false;
    }
    match saved {
        Ok(Some(pin)) => pin.identifier == proof.identifier &&
            pin.public_key.as_ref().is_none_or(|key| proof.verifies(key)),
        Ok(None) => can_learn,
        Err(_) => false,
    }
}

fn cadillac_handoff_allowed(p: &AirplayParams, desktop: bool, box_bootstrap: bool, verified: bool) -> bool {
    p.head_unit_profile == "gm_cadillac" && p.cadillac_bluetooth_handoff && p.receiver_id.is_some()
        && verified && !desktop && !box_bootstrap && !p.skip_bluetooth_handoff
}

async fn wait_for_main_frame(
    control: &RtspChannel, shutdown: &crate::shutdown::EngineShutdown,
    first_frame: &mut watch::Receiver<Option<GrantedTransport>>,
) -> Option<GrantedTransport> {
    tokio::select! {
        biased;
        _ = shutdown.wait() => None,
        _ = control.wait_for_session_end() => None,
        changed = first_frame.changed() => changed.ok().and_then(|_| *first_frame.borrow_and_update()),
    }
}

/// #306: one request per verified wireless session. Never disconnect Android profiles
/// locally or block screen/audio setup on the receiver's reply.
pub(crate) async fn cadillac_handoff_after_screen(
    session: &ScreenSession, mut first_frame: watch::Receiver<Option<GrantedTransport>>,
    stop: Arc<Notify>, event: &RtspChannel,
) {
    let control = &session.control;
    let id = session.wifi_iap_id;
    let tag = format!("CADILLAC: RTSP#{} iap={id}", control.trace_id());
    let Some(frame) = wait_for_main_frame(control, &session.shutdown, &mut first_frame).await else { return };
    emit_log(&format!("{tag} first screen frame written connId={} waiting for Wi-Fi iAP2 and feedback", frame.connection_id));
    let Some(generation) = crate::wifi_iap2::wait_for_retirement(id, stop).await else {
        emit_log(&format!("{tag} disableBluetooth skipped: no healthy Wi-Fi handoff"));
        return;
    };
    let checked = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
        session.with_current_main_frame(frame, || {
            event.while_event_open(|| crate::wifi_iap2::while_retirement_ready(id, generation, write)).flatten()
        }).flatten()
    };
    let body = disable_bluetooth_body(&session.params.device_id);
    emit_log(&format!("{tag} disableBluetooth queued generation={generation}"));
    match control.bluetooth_handoff(&body, None, Some(&checked)).await {
        Ok(reply) => {
            let status = bplist::parse_rtsp(&reply.body).ok().and_then(|v| v.get("status").and_then(Value::as_int));
            emit_log(&format!("{tag} disableBluetooth rtsp_status={} business_status={status:?}", reply.status()));
        }
        Err(crate::rtsp::RequestError::Withdrawn) => emit_log(&format!("{tag} disableBluetooth withdrawn before write")),
        Err(error) => emit_log(&format!("{tag} disableBluetooth failed: {error}; no resend")),
    }
}

pub(crate) async fn m2pro_handoff_after_screen(
    session: &ScreenSession, device: &str, mut first_frame: watch::Receiver<Option<GrantedTransport>>,
    current: crate::rtsp::CheckedWrite<'_>,
) {
    let control = &session.control;
    if let Some(signal) = &session.m2pro_first_request {
        let mut request = signal.subscribe();
        // A normal grant can win before forceKeyFrame. Do not consume its frame
        // notification here: the checked first-frame path below still owns it.
        let mut frames = first_frame.clone();
        let ready = tokio::select! {
            biased;
            _ = wait_for_main_frame(control, &session.shutdown, &mut frames) => None,
            token = request.wait_for(|s| s.received.is_some() && s.installed.is_some()) =>
                token.ok().and_then(|v| v.received.zip(v.installed)),
        };
        if let Some((received, transport)) = ready {
            if m2pro_before_video(session, device, received, transport, current).await { return; }
        }
    }
    while let Some(frame) = wait_for_main_frame(control, &session.shutdown, &mut first_frame).await {
        emit_log(&format!("M2PRO: RTSP#{} first screen frame written connId={} grant={}; requesting Bluetooth handoff",
            control.trace_id(), frame.connection_id, frame.revision));
        let checked = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
            session.with_current_main_frame(frame, || current(write)).flatten()
        };
        if request_m2pro_handoff(control, device, &checked, None).await { return; }
    }
}

// #326: only the verified receiver's initial never/never screen. Wait for
// installation, never for an IDR that would start playback before the grant.
async fn m2pro_before_video(session: &ScreenSession, device: &str, received: std::time::Instant,
    transport: GrantedTransport, current: crate::rtsp::CheckedWrite<'_>) -> bool {
    let Some(signal) = &session.first_frame_written else { return false; };
    let control = &session.control;
    const WAIT_MS: u64 = 300;
    let deadline = tokio::time::Instant::now() + Duration::from_millis(WAIT_MS);
    // The timer and the first byte must refer to the very same session, grant
    // and installed TCP sender. Neither path may authorize a replacement.
    let guarded = |sending: bool, run: &mut dyn FnMut(&mut crate::modes::Modes, &crate::pipeline::Pipeline,
        &crate::screen::keyframe::Trace) -> std::io::Result<usize>| {
        let mut m = signal.modes.lock();
        if m.pending_m2pro_handoff() != Some(received) || !m.can_open_main(transport.revision) { return None; }
        let p = session.params.pipeline.lock();
        if !p.m2pro_verified || p.video_stream == "FAILED"
            || p.video_tcp.as_ref()?.connection_id != transport.connection_id { return None; }
        let trace = crate::screen::installed_trace(&p, control.trace_id())?;
        session.shutdown.while_running(|| control.while_session_live(|| {
            if sending && tokio::time::Instant::now() >= deadline { return None; }
            current(&mut || run(&mut m, &p, &trace))
        })).flatten().flatten()
    };
    let checked = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
        if tokio::time::Instant::now() >= deadline { return None; }
        guarded(true, &mut |_, _, _| write())
    };
    emit_log(&format!("M2PRO: RTSP#{} pre-video handoff connId={} wait_untake_ms={WAIT_MS}", control.trace_id(), transport.connection_id));
    // Untake opens video synchronously in the modes handler, even before the
    // RTSP reply. A slow ACK must not postpone the compatibility fallback.
    let (started, ()) = tokio::join!(request_m2pro_handoff(control, device, &checked, Some(deadline)), async {
        tokio::time::sleep_until(deadline).await;
        let mut reset = None;
        let _ = guarded(false, &mut |m, pipeline, trace| {
            if m.resume_m2pro_video(received) {
                crate::screen::start_m2pro_window(pipeline, m);
                reset = Some(trace.m2pro_start_token());
                session.owned.store(true, std::sync::atomic::Ordering::Release);
            }
            Ok(0) // Local gate only, no RTSP bytes.
        });
        let Some(token) = reset else { return; };
        emit_log(&format!("M2PRO: no screen Untake within {WAIT_MS}ms; resume temporary video connId={}", transport.connection_id));
        if !crate::screen::request_return_sync(&session.params.pipeline, control.trace_id(), "forceKeyFrame", Some(&token)) {
            crate::emit_local_keyframe();
        }
    });
    started
}

async fn request_m2pro_handoff(control: &RtspChannel, device: &str, check: crate::rtsp::CheckedWrite<'_>,
    deadline: Option<tokio::time::Instant>) -> bool {
    let id = control.trace_id();
    let started = std::time::Instant::now();
    emit_log(&format!("M2PRO: RTSP#{id} disableBluetooth starting"));
    let (written, flushed) = tokio::sync::oneshot::channel();
    let body = disable_bluetooth_body(device);
    let ((reply, sent), ()) = tokio::join!(
        async {
            if let Some(end) = deadline {
                control.request_plist_until("POST", "/command", &body, Duration::from_secs(3), check,
                    tokio::time::sleep_until(end), Some(written)).await
            } else {
                let result = control.checked_command_with_write_signal(&body, Duration::from_secs(3), check, written).await;
                let active = !matches!(result, Err(crate::rtsp::RequestError::Withdrawn));
                (result, active)
            }
        },
        async {
            if flushed.await.is_ok() {
                emit_log(&format!("M2PRO: RTSP#{id} disableBluetooth written elapsed_ms={}", started.elapsed().as_millis()));
            }
        },
    );
    let elapsed = started.elapsed().as_millis();
    match reply {
        Ok(reply) => {
            let business = bplist::parse_rtsp(&reply.body).ok().and_then(|value| value.get("status").and_then(Value::as_int));
            emit_log(&format!("M2PRO: RTSP#{id} disableBluetooth reply rtsp_status={} business_status={business:?} elapsed_ms={elapsed}", reply.status()));
        }
        Err(crate::rtsp::RequestError::Withdrawn) => emit_log(&format!("M2PRO: RTSP#{id} disableBluetooth wait ended sent={sent} elapsed_ms={elapsed}")),
        Err(error) => emit_log(&format!("M2PRO: RTSP#{id} disableBluetooth failed elapsed_ms={elapsed}: {error}")),
    }
    sent
}

/// Request the receiver's CarPlay Bluetooth retirement once. Never disable Android Bluetooth.
async fn request_bluetooth_handoff(
    control: &RtspChannel, device: &str, current: impl Fn() -> bool, stop: Arc<Notify>,
) -> Option<Result<crate::rtsp::RtspMessage, String>> {
    if !current() || control.is_closed() { return None; }
    let body = disable_bluetooth_body(device);
    let reply = tokio::select! {
        biased;
        _ = stop.notified() => return None,
        reply = control.bluetooth_handoff(&body, None, None) => reply,
    };
    current().then(|| reply.map_err(|error| error.to_string()))
}

pub(crate) async fn start_mgu_handoff(
    tasks: &mut Vec<tokio::task::JoinHandle<()>>, control: Arc<RtspChannel>, device: String,
    shutdown: Arc<crate::shutdown::EngineShutdown>,
    current: impl Fn(&mut dyn FnMut() -> std::io::Result<usize>) -> Option<std::io::Result<usize>> + Send + Sync + 'static,
) -> Result<(), String> {
    let (written, flushed) = tokio::sync::oneshot::channel();
    tasks.push(crate::callback_context::spawn(async move {
        // MGU can hand off before Wi-Fi iAP authenticates, including when the receiver owns the screen.
        let check = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
            shutdown.while_running(|| control.while_session_live(|| current(write))).flatten().flatten()
        };
        match control.bluetooth_handoff(&disable_bluetooth_body(&device), Some(written), Some(&check)).await {
            Ok(reply) => {
                let status = bplist::parse_rtsp(&reply.body).ok().and_then(|v| v.get("status").and_then(Value::as_int));
                emit_log(&format!("HANDOFF: MGU disableBluetooth rtsp_status={} business_status={status:?}", reply.status()));
            }
            Err(crate::rtsp::RequestError::Withdrawn) => emit_log("HANDOFF: MGU disableBluetooth withdrawn before write"),
            Err(error) => emit_log(&format!("HANDOFF: MGU disableBluetooth failed: {error}")),
        }
    }));
    flushed.await.map_err(|_| "MGU disableBluetooth cancelled or write failed".to_string())?;
    emit_log("HANDOFF: MGU disableBluetooth written after initial screen decision");
    Ok(())
}

pub(crate) async fn start_m2pro_direct_handoff(
    tasks: &mut Vec<tokio::task::JoinHandle<()>>, control: Arc<RtspChannel>, device: String,
    shutdown: Arc<crate::shutdown::EngineShutdown>,
    current: impl Fn(&mut dyn FnMut() -> std::io::Result<usize>) -> Option<std::io::Result<usize>> + Send + Sync + 'static,
) -> Result<(), String> {
    let id = control.trace_id();
    let started = std::time::Instant::now();
    let (written, flushed) = tokio::sync::oneshot::channel();
    tasks.push(crate::callback_context::spawn(async move {
        let check = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
            shutdown.while_running(|| control.while_session_live(|| current(write))).flatten().flatten()
        };
        match control.bluetooth_handoff(&disable_bluetooth_body(&device), Some(written), Some(&check)).await {
            Ok(reply) => {
                let business = bplist::parse_rtsp(&reply.body).ok().and_then(|v| v.get("status").and_then(Value::as_int));
                emit_log(&format!("M2PRO: RTSP#{id} direct disableBluetooth reply rtsp_status={} business_status={business:?} elapsed_ms={}",
                    reply.status(), started.elapsed().as_millis()));
            }
            Err(crate::rtsp::RequestError::Withdrawn) => emit_log(&format!("M2PRO: RTSP#{id} direct disableBluetooth withdrawn before write elapsed_ms={}",
                started.elapsed().as_millis())),
            Err(error) => emit_log(&format!("M2PRO: RTSP#{id} direct disableBluetooth failed elapsed_ms={}: {error}; no resend",
                started.elapsed().as_millis())),
        }
    }));
    flushed.await.map_err(|_| "M2PRO direct disableBluetooth cancelled or write failed".to_string())?;
    emit_log(&format!("M2PRO: RTSP#{id} direct disableBluetooth written elapsed_ms={}", started.elapsed().as_millis()));
    Ok(())
}

fn disable_bluetooth_body(device: &str) -> Vec<u8> {
    bplist::encode(&Value::dict(vec![
        ("type", Value::str("disableBluetooth")),
        ("params", Value::dict(vec![("deviceID", Value::str(device))])),
    ]))
}

const BUFFERED_CLOSE_WAIT_MS: u64 = 3_000;
const STREAM_CLOSE_BUDGET_MS: u64 = 900;
const SESSION_CLOSE_BUDGET_MS: u64 = 1_500;
const CONTROL_CLOSE_BUDGET_MS: u64 = 200;
pub(crate) const GRACEFUL_RTSP_CLOSE_BUDGET_MS: u64 = BUFFERED_CLOSE_WAIT_MS
    + STREAM_CLOSE_BUDGET_MS + SESSION_CLOSE_BUDGET_MS + CONTROL_CLOSE_BUDGET_MS;

const AUDI_RELEASE_MODES_BUDGET_MS: u64 = 300;

/// On Audi MIB3, return screen and audio ownership to the head unit before stream/session
/// TEARDOWN so MMI cleanly exits the CarPlay view instead of lingering on a black screen.
pub(crate) async fn release_resources_before_teardown(control: &RtspChannel) {
    if control.is_closed() {
        return;
    }
    let body = bplist::encode(&Value::dict(vec![
        ("type", Value::str("modesChanged")),
        ("params", Value::dict(vec![
            ("resources", Value::array(vec![
                Value::dict(vec![
                    ("resourceID", Value::int(1)),
                    ("entity", Value::int(2)),
                    ("permanentEntity", Value::int(2)),
                ]),
                Value::dict(vec![
                    ("resourceID", Value::int(2)),
                    ("entity", Value::int(2)),
                    ("permanentEntity", Value::int(2)),
                ]),
            ])),
            ("appStates", Value::array(vec![
                Value::dict(vec![
                    ("appStateID", Value::int(1)),
                    ("entity", Value::int(0)),
                    ("speechMode", Value::int(-1)),
                ]),
                Value::dict(vec![
                    ("appStateID", Value::int(2)),
                    ("entity", Value::int(0)),
                ]),
                Value::dict(vec![
                    ("appStateID", Value::int(3)),
                    ("entity", Value::int(0)),
                ]),
            ])),
        ])),
    ]));
    let started = tokio::time::Instant::now();
    match control.request_audi_mib3_release(&body, Duration::from_millis(AUDI_RELEASE_MODES_BUDGET_MS)).await {
        Ok(reply) => emit_log(&format!(
            "SESSION-CLOSE: audi_mib3 release modesChanged status={} CSeq={:?} elapsed_ms={}",
            reply.status(), reply.cseq(), started.elapsed().as_millis()
        )),
        Err(error) => emit_log(&format!(
            "SESSION-CLOSE: audi_mib3 release modesChanged failed elapsed_ms={}: {error}",
            started.elapsed().as_millis()
        )),
    }
}

/// Retire active resources while control is writable. Reserve a separate deadline for the
/// session request even when a receiver ignores all stream releases.
pub(crate) async fn finish_session(control: &RtspChannel, streams: &[Value], graceful: bool) {
    if graceful && !control.is_closed() {
        let buffered = control.buffered_cleanup_pending.load(std::sync::atomic::Ordering::Acquire)
            || streams.iter().any(|s| s.get("type").and_then(Value::as_int) == Some(103));
        // Let an already-written buffered command retire before the final close. A slow
        // or gone control peer still has a bounded shutdown path.
        let _buffered_guard = if buffered {
            tokio::time::timeout(Duration::from_millis(BUFFERED_CLOSE_WAIT_MS), control.buffered_commands.lock()).await.ok()
        } else { None };
        let stream_deadline = tokio::time::Instant::now() + Duration::from_millis(STREAM_CLOSE_BUDGET_MS);
        let pending = Value::dict(vec![("type", Value::int(103))]);
        let pending_aac = Value::dict(vec![("type", Value::int(102))]);
        let pending_pcm = Value::dict(vec![("type", Value::int(100))]);
        let pcm_needs_cleanup = control.realtime_pcm_cleanup_pending.load(std::sync::atomic::Ordering::Acquire);
        let mut ordered: Vec<_> = streams.iter().collect();
        if control.buffered_cleanup_pending.load(std::sync::atomic::Ordering::Acquire)
            && !streams.iter().any(|s| s.get("type").and_then(Value::as_int) == Some(103)) {
            ordered.push(&pending);
        }
        if control.realtime_aac_cleanup_pending.load(std::sync::atomic::Ordering::Acquire)
            && !streams.iter().any(|s| s.get("type").and_then(Value::as_int) == Some(102)) {
            ordered.push(&pending_aac);
        }
        if pcm_needs_cleanup && !streams.iter().any(|s| s.get("type").and_then(Value::as_int) == Some(100)) {
            ordered.push(&pending_pcm);
        }
        ordered.sort_by_key(|stream| stream.get("type").and_then(Value::as_int) == Some(110));
        for stream in ordered {
            let remaining = stream_deadline.saturating_duration_since(tokio::time::Instant::now());
            if remaining.is_zero() || control.is_closed() { break; }
            let kind = stream.get("type").and_then(Value::as_int);
            let timeout = remaining.min(Duration::from_millis(400));
            if let Some(kind) = kind.filter(|kind| *kind == 102 || *kind == 100 && pcm_needs_cleanup) {
                match retire_realtime_media(control, kind, timeout).await {
                    Ok(()) => emit_log(&format!("SESSION-CLOSE: stream type={kind} TEARDOWN confirmed")),
                    Err(error) => emit_log(&format!("SESSION-CLOSE: stream type={kind} TEARDOWN unconfirmed: {error}")),
                }
                continue;
            }
            let body = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![stream.clone()]))]));
            send_close_request(control, &format!("stream type={kind:?}"), &body, timeout).await;
        }
        if !control.is_closed() {
            send_close_request(control, "session", &[], Duration::from_millis(SESSION_CLOSE_BUDGET_MS)).await;
        } else {
            emit_log("SESSION-CLOSE: peer closed before session TEARDOWN");
        }
    } else if graceful {
        emit_log("SESSION-CLOSE: skip TEARDOWN reason=control_closed");
    } else {
        emit_log("SESSION-CLOSE: skip TEARDOWN reason=forced_stop_or_setup_not_accepted");
    }
    let _ = tokio::time::timeout(Duration::from_millis(CONTROL_CLOSE_BUDGET_MS), control.shutdown()).await;
}

async fn send_close_request(control: &RtspChannel, scope: &str, body: &[u8], timeout: Duration) {
    let content_type = if body.is_empty() { "" } else { "application/x-apple-binary-plist" };
    let started = tokio::time::Instant::now();
    match control.request("TEARDOWN", "/", body, content_type, &[], timeout).await {
        Ok(reply) => emit_log(&format!("SESSION-CLOSE: {scope} TEARDOWN status={} CSeq={:?} elapsed_ms={}",
            reply.status(), reply.cseq(), started.elapsed().as_millis())),
        Err(error) => emit_log(&format!("SESSION-CLOSE: {scope} TEARDOWN failed elapsed_ms={}: {error}",
            started.elapsed().as_millis())),
    }
}

#[cfg(test)]
mod shutdown_tests {
    use super::*;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    pub(super) async fn pair() -> (Arc<RtspChannel>, tokio::net::TcpStream) {
        let server = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client = tokio::net::TcpStream::connect(server.local_addr().unwrap()).await.unwrap();
        let (peer, _) = server.accept().await.unwrap();
        let (r, w) = client.into_split();
        (RtspChannel::spawn(r, w, None).0, peer)
    }
    #[tokio::test]
    async fn id9_diagnostics_match_wire_transactions_on_one_session() {
        // This current-thread loopback records just this test's log messages.
        struct Capture(std::thread::ThreadId, Mutex<Vec<String>>);
        impl log::Log for Capture {
            fn enabled(&self, _: &log::Metadata<'_>) -> bool { std::thread::current().id() == self.0 }
            fn log(&self, r: &log::Record<'_>) {
                if self.enabled(r.metadata()) { self.1.lock().push(r.args().to_string()); }
            }
            fn flush(&self) {}
        }
        let capture = Box::leak(Box::new(Capture(std::thread::current().id(), Mutex::new(Vec::new()))));
        log::set_logger(capture).unwrap();
        log::set_max_level(log::LevelFilter::Info);
        let (control, mut peer) = pair().await;
        install_session_uri(&control, "127.0.0.1").unwrap();
        let server = crate::callback_context::spawn(async move {
            let mut captures = Vec::new();
            for seq in 1..=4 {
                let mut wire = Vec::new();
                let mut chunk = [0; 2048];
                loop {
                    let n = peer.read(&mut chunk).await.unwrap();
                    assert!(n > 0);
                    wire.extend_from_slice(&chunk[..n]);
                    if !crate::rtsp::parse_rtsp_messages(&mut wire.clone()).unwrap().is_empty() { break; }
                }
                let body = match seq {
                    2 => bplist::encode(&Value::dict(vec![("model", Value::str("IDC23"))])),
                    4 => vec![],
                    _ => bplist::encode(&Value::dict(vec![])),
                };
                let status = if seq == 4 { "400 Bad Request" } else { "200 OK" };
                let head = format!("RTSP/1.0 {status}\r\ncSeQ: {seq}\r\nX-Test: first\r\nX-Test: second\r\nContent-Length: {}\r\n\r\n", body.len());
                peer.write_all(head.as_bytes()).await.unwrap();
                peer.write_all(&body).await.unwrap();
                captures.push((wire, head.into_bytes(), body));
            }
            captures
        });
        setup_and_read_info(&control, "phone", "test", 1234, true, Value::dict(vec![]),
            false, true, false, true, false, true, None, None, None, SessionOptions::default()).await.unwrap();
        for (method, path, body) in [
            ("POST", "/command", crate::modes::Modes::initial().declaration()),
            ("SETUP", "/", build_screen_setup(42, "display")),
        ] {
            control.request(method, path, &body, "application/x-apple-binary-plist", &[], Duration::from_secs(1)).await.unwrap();
        }
        let packets = server.await.unwrap();
        let setup = crate::rtsp::parse_rtsp_messages(&mut packets[0].0.clone()).unwrap().remove(0);
        let plist = bplist::parse(&setup.body).unwrap();
        let sid = plist.get("sessionCorrelationUUID").unwrap().as_str().unwrap();
        let trace = format!("ID9 sid={sid}");
        assert_eq!(control.id9_trace.get(), Some(&trace));
        let initial = |raw: Option<Value>| {
            let info = Value::dict(raw.into_iter().map(|value| ("modes", value)).collect());
            crate::modes::Modes::id9_initial(&info, true, &trace)
        };
        assert!(!initial(None).screen_owned());
        assert!(!initial(Some(Value::str("bad-modes"))).screen_owned());
        assert!(initial(Some(Value::dict(vec![]))).screen_owned());
        let loan = Value::dict(vec![("resourceID",Value::int(1)),("transferType",Value::int(3)),
            ("unborrowConstraint",Value::int(1000))]);
        assert!(!initial(Some(Value::dict(vec![("resources",Value::array(vec![loan]))]))).screen_owned());
        let logs = capture.1.lock();
        for detail in ["INFO_MODES absent", "INFO_MODES part=1 text=String(\"bad-modes\")",
            "INITIAL_MODES source=default_missing", "INITIAL_MODES source=default_invalid",
            "INITIAL_MODES source=receiver screen_defaults=current,permanent,take,borrow,unborrow screen=1/1",
            "INITIAL_MODES source=receiver screen_defaults=permanent,take,borrow screen=2/1 revision=0 take=100 borrow=100 unborrow=1000 borrows=1"] {
            assert!(logs.iter().any(|line| line.starts_with(&format!("{trace} {detail}"))), "{detail}");
        }
        for (seq, kind) in [(1,"SESSION_SETUP"), (3,"RESOURCE"), (4,"FIRST_SCREEN_SETUP")] {
            let prefix = format!("ID9 sid={sid} {kind} RTSP#{} CSeq={seq}", control.trace_id());
            let (tx, rx_head, rx_body) = &packets[seq-1];
            for (tag, expected) in [("TX_PREPARED_PLAINTEXT",tx), ("RX_HEAD",rx_head), ("RX_BODY",rx_body)] {
                let tag = format!("{prefix} {tag}");
                assert!(logs.iter().any(|s| s.starts_with(&format!("{tag} bytes={} ",expected.len()))), "{tag}");
                let mut bytes = Vec::new();
                for line in logs.iter().filter(|s|s.starts_with(&format!("{tag} offset="))) {
                    assert!(line.contains(&format!("offset={} ",bytes.len())));
                    let hex = line.split_once(" hex=").unwrap().1;
                    bytes.extend((0..hex.len()).step_by(2).map(|i| u8::from_str_radix(&hex[i..i+2],16).unwrap()));
                }
                assert_eq!(&bytes, expected, "{tag}");
            }
        }
    }

    #[tokio::test]
    async fn wireless_box_requires_fresh_sap_on_the_verified_control_connection() {
        for profile in ["wireless_carplay_box", "zhiduojing_aibox"] {
            let mut p = buffered_profile_params_for_test();
            p.head_unit_profile = profile.into();
            p.bmw_box_bootstrap = false;
            p.bmw_capabilities = false;
            assert_eq!(p.is_zhiduojing_aibox(), profile == "zhiduojing_aibox");
            assert!(!SessionOptions::for_receiver(&p).id9_instrument);
            verify_strict_sap(p).await;
        }
    }

    #[tokio::test]
    async fn id9_u12_requires_fresh_sap_and_keeps_instrument_policy() {
        let mut p = buffered_profile_params_for_test();
        p.skip_bluetooth_handoff = true;
        for model in [None, Some("IDC23-U12-BMW-26-10"), Some("IDC23-U12-BMW-26-11x")] {
            p.receiver_model = model.map(str::to_owned);
            assert!(p.id9_screen_first());
        }
        p.receiver_model = Some("IDC23-U12-BMW-26-11".into());
        assert!(!p.id9_screen_first());
        assert!(SessionOptions::for_receiver(&p).id9_instrument);
        assert!(!should_request_bluetooth_handoff(p.bmw_box_bootstrap, false, p.skip_bluetooth_handoff));
        p.desktop_receiver = true;
        assert!(!p.id9_record_first());
        p.desktop_receiver = false;
        verify_strict_sap(p).await;
    }

    async fn verify_strict_sap(p: AirplayParams) {
        let (control, _peer) = pair().await;
        assert!(p.verify_screen_bootstrap(&control, false).await.unwrap_err().contains("pair-verify"));
        let mut previous_key = None;
        for status in [403, 404, 200] {
            // Each attempt starts on its own pair-verified socket, even with a saved pairing.
            let (channel, mut socket) = pair().await;
            channel.set_cipher(ControlCipher::new([1; 32], [2; 32]));
            let receiver = async {
                let mut cipher = ControlCipher::new([2; 32], [1; 32]);
                let mut wire = Vec::new();
                let mut plain = Vec::new();
                let request = loop {
                    assert!(socket.read_buf(&mut wire).await.unwrap() > 0);
                    let (decoded, used) = cipher.decrypt(&wire).unwrap();
                    wire.drain(..used);
                    plain.extend(decoded);
                    if let Some(msg) = crate::rtsp::parse_rtsp_messages(&mut plain).unwrap().pop() {
                        break msg;
                    }
                };
                assert_eq!(request.first_line, "POST /auth-setup RTSP/1.0");
                assert_eq!(request.body.len(), 33);
                assert_eq!(request.body[0], 1);
                assert_ne!(previous_key.as_ref(), Some(&request.body));
                let reply = format!("RTSP/1.0 {status} Reply\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n",
                    request.cseq().unwrap());
                previous_key = Some(request.body);
                socket.write_all(&cipher.encrypt(reply.as_bytes())).await.unwrap();
            };
            let result = p.verify_screen_bootstrap(&channel, true);
            let (result, ()) = tokio::time::timeout(Duration::from_secs(2), async {
                tokio::join!(result, receiver)
            }).await.unwrap();
            let error = result.unwrap_err();
            if status == 200 {
                assert!(error.contains("invalid SAP response size"));
            } else {
                assert!(error.contains(&format!("rejected status={status}")));
            }
        }
    }

    #[tokio::test]
    async fn wireless_box_sap_does_not_run_for_id9_or_other_profiles() {
        let mut p = buffered_profile_params_for_test();
        for profile in ["bmw_id9", "bmw_id85", "generic"] {
            p.head_unit_profile = profile.into();
            p.id9_screen_bootstrap = profile == "bmw_id9";
            let (control, peer) = pair().await;
            assert_eq!(p.verify_screen_bootstrap(&control, false).await.is_err(), p.id9_screen_bootstrap);
            p.verify_screen_bootstrap(&control, true).await.unwrap();
            assert_eq!(peer.try_read(&mut [0]).unwrap_err().kind(), std::io::ErrorKind::WouldBlock);
        }
    }

    #[tokio::test]
    async fn wireless_box_compact_setup_is_scoped_to_one_session() {
        let mut p = buffered_profile_params_for_test();
        p.request_receiver_stats = true;
        for profile in ["wireless_carplay_box", "zhiduojing_aibox", "bmw_id9", "wireless_carplay_box"] {
            p.head_unit_profile = profile.into();
            let compact = profile != "bmw_id9";
            assert_eq!(p.proposes_buffered_media(true, &Value::dict(vec![])), !compact);
            let (control, mut peer) = pair().await;
            let server = tokio::spawn(async move {
                for stage in ["SETUP", "GET"] {
                    let msg = read_request(&mut peer).await;
                    assert!(msg.first_line.starts_with(stage));
                    if stage == "SETUP" {
                        let setup = bplist::parse(&msg.body).unwrap();
                        for key in ["deviceID", "macAddress"] {
                            assert_eq!(setup.get(key).and_then(Value::as_str), Some("phone"));
                        }
                        assert_eq!(setup.get("timingPort").and_then(Value::as_int), Some(1234));
                        assert!(setup.get("sessionUUID").and_then(Value::as_str).is_some());
                        for key in ["features", "sessionCorrelationUUID", "statsCollectionEnabled"] {
                            assert_eq!(setup.get(key).is_none(), compact, "{key}");
                        }
                        if !compact {
                            let features = setup.get("features").unwrap().as_array().unwrap();
                            assert!(features.contains(&Value::str("mainBuffered")));
                            assert!(features.contains(&Value::str("hevc")));
                        }
                    }
                    let body = bplist::encode(&Value::dict(vec![("model", Value::str("receiver"))]));
                    peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n",
                        msg.cseq().unwrap(), body.len()).as_bytes()).await.unwrap();
                    peer.write_all(&body).await.unwrap();
                }
            });
            let (_, _, hevc, buffered) = setup_and_read_info(&control, "phone", "name", 1234, true,
                Value::dict(vec![]), false, true, false, !compact, true, true, None, None,
                None, SessionOptions::for_receiver(&p)).await.unwrap();
            server.await.unwrap();
            assert_eq!((hevc, buffered), (!compact, !compact));
        }
    }

    #[tokio::test]
    async fn focus_transfer_is_only_offered_by_the_nonminimal_local_renderer() {
        for (local, minimal, expected) in [(true, false, true), (false, false, false), (true, true, false)] {
            let (control, mut peer) = pair().await;
            let server = tokio::spawn(async move {
                let setup = read_request(&mut peer).await;
                let value = bplist::parse(&setup.body).unwrap();
                let features = value.get("features").unwrap().as_array().unwrap();
                assert_eq!(features.iter().any(|f| f.as_str() == Some("focusTransfer")), expected);
                for message in [Some(setup), None] {
                    let message = match message { Some(m) => m, None => read_request(&mut peer).await };
                    let body = bplist::encode(&Value::dict(vec![]));
                    peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n",
                        message.cseq().unwrap(), body.len()).as_bytes()).await.unwrap();
                    peer.write_all(&body).await.unwrap();
                }
            });
            setup_and_read_info(&control, "phone", "name", 1234, true, Value::dict(vec![]),
                minimal, false, false, false, false, false, None, None, None, SessionOptions { local_focus: local, ..Default::default() }).await.unwrap();
            server.await.unwrap();
        }
    }

    #[tokio::test]
    async fn wifi_station_mac_is_scoped_to_bmw_and_ccnc_and_invalid_addresses_fall_back() {
        for (bmw,mbux,id9,model,mac,expected) in [
            (false,false,false,"ccNC",Some("06:12:34:56:78:90"),"06:12:34:56:78:90"),
            (false,false,false,"ccNC",Some("02:00:00:00:00:00"),"phone"),
            (true,false,false,"MGU",Some("06:12:34:56:78:90"),"06:12:34:56:78:90"),
            (false,false,false,"MGU",Some("06:12:34:56:78:90"),"phone"),
            (true,true,false,"MGU",Some("06:12:34:56:78:90"),"phone"),
            (true,false,true,"MGU",Some("06:12:34:56:78:90"),"phone"),
            (true,false,false,"DiPlay",Some("06:12:34:56:78:90"),"phone"),
            (true,false,false,"MGU",Some("02:00:00:00:00:00"),"phone"),
            (true,false,false,"MGU",Some("ff:ff:ff:ff:ff:ff"),"phone"),
            (true,false,false,"MGU",Some("not-a-mac"),"phone"),
            (true,false,false,"MGU",None,"phone"),
        ] {
            let (control,mut peer)=pair().await;
            let server=crate::callback_context::spawn(async move {
                let setup=read_request(&mut peer).await;
                assert!(setup.first_line.starts_with("SETUP "));
                let value=bplist::parse(&setup.body).unwrap();
                assert_eq!(value.get("deviceID").and_then(Value::as_str),Some("phone"));
                assert_eq!(value.get("macAddress").and_then(Value::as_str),Some(expected));
                for request in [Some(setup),None] {
                    let request=match request {Some(v)=>v,None=>read_request(&mut peer).await};
                    let body=bplist::encode(&Value::dict(vec![]));
                    peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n",request.cseq().unwrap(),body.len()).as_bytes()).await.unwrap();
                    peer.write_all(&body).await.unwrap();
                }
            });
            setup_and_read_info(&control,"phone","name",1234,true,Value::dict(vec![("model",Value::str(model))]),mbux,id9,false,bmw,false,false,None,mac, None, SessionOptions { ccnc: model == "ccNC", ..Default::default() }).await.unwrap();
            server.await.unwrap();
        }
    }

    #[tokio::test]
    async fn common_session_uri_initialization_is_profile_independent_and_fresh_per_connection() {
        let mut targets=std::collections::HashSet::new();
        for _ in 0..3 {
            let (control,mut peer)=pair().await;
            install_session_uri(&control,"fe80::1%wlan0").unwrap();
            let server=crate::callback_context::spawn(async move {
                let mut target=None;
                for method in ["SETUP","SETUP","RECORD","TEARDOWN"] {
                    let request=read_request(&mut peer).await;
                    let parts:Vec<_>=request.first_line.split_whitespace().collect();assert_eq!(parts[0],method);
                    assert!(parts[1].starts_with("rtsp://[fe80::1%25wlan0]/"),"{}",request.first_line);
                    assert!(parts[1].rsplit('/').next().unwrap().parse::<u64>().is_ok());
                    if let Some(uri)=&target {assert_eq!(parts[1],uri);}else{target=Some(parts[1].to_string());}
                    peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n",request.cseq().unwrap()).as_bytes()).await.unwrap();
                }
                target.unwrap()
            });
            for (method,path) in [("SETUP","/setup"),("SETUP","/"),("RECORD","/"),("TEARDOWN","/")] {
                control.request(method,path,&[],"application/x-apple-binary-plist",&[],Duration::from_secs(2)).await.unwrap();
            }
            assert!(targets.insert(server.await.unwrap()),"new control must allocate a fresh URI");
        }
    }
    async fn read_request(peer: &mut tokio::net::TcpStream) -> crate::rtsp::RtspMessage {
        read_request_with_timeout(peer, Duration::from_secs(1)).await
    }
    pub(super) async fn read_request_with_timeout(peer: &mut TcpStream, timeout: Duration) -> crate::rtsp::RtspMessage {
        tokio::time::timeout(timeout, async {
            let mut data=Vec::new();
            loop {
                let mut buf=[0;4096]; let n=peer.read(&mut buf).await.unwrap(); assert!(n>0);
                data.extend_from_slice(&buf[..n]);
                if let Some(msg)=crate::rtsp::parse_rtsp_messages(&mut data).unwrap().pop() { return msg; }
            }
        }).await.unwrap()
    }

    #[tokio::test]
    async fn feedback_timeout_retries_with_new_cseq_and_ignores_late_ok() {
        let (control, mut peer) = pair().await;
        let mut tasks = spawn_keepalive_loops(
            control, Arc::new(super::display_size_tests::LocalSockets), 0, "127.0.0.1".into(),
            Arc::new(Notify::new()), None, false, Arc::new(Mutex::new(crate::pipeline::Pipeline::new())), false,
        );
        let mut previous = 0;
        for attempt in 1..=4 {
            let request = read_request_with_timeout(&mut peer, Duration::from_secs(6)).await;
            assert_eq!(request.first_line, "POST /feedback RTSP/1.0");
            let cseq = request.cseq().unwrap();
            assert!(cseq > previous);
            // A timely 200 on attempt 2 renews the allowance. On attempt 4 only
            // the late response for attempt 3 arrives, so the worker must exit.
            let response = match attempt { 2 => Some(cseq), 4 => Some(previous), _ => None };
            if let Some(seq) = response {
                peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {seq}\r\nContent-Length: 0\r\n\r\n").as_bytes())
                    .await.unwrap();
            }
            previous = cseq;
        }
        tokio::time::timeout(Duration::from_secs(4), &mut tasks.0[0]).await
            .expect("two consecutive unanswered feedback requests must end the worker").unwrap();
    }

    #[tokio::test]
    async fn empty_feedback_500_leaves_control_open_until_transport_ends() {
        let (control, mut peer) = pair().await;
        let mut tasks = spawn_keepalive_loops(
            control.clone(), Arc::new(super::display_size_tests::LocalSockets), 0, "127.0.0.1".into(),
            Arc::new(Notify::new()), None, false, Arc::new(Mutex::new(crate::pipeline::Pipeline::new())), false,
        );
        for cseq in 1..=2 {
            let request = read_request_with_timeout(&mut peer, Duration::from_secs(2)).await;
            assert_eq!(request.first_line, "POST /feedback RTSP/1.0");
            assert_eq!(request.cseq(), Some(cseq));
            peer.write_all(format!("RTSP/1.0 500 Internal Server Error\r\nCSeq: {cseq}\r\nContent-Length: 0\r\n\r\n").as_bytes())
                .await.unwrap();
        }
        let mut extra = [0];
        assert!(tokio::time::timeout(Duration::from_millis(1300), peer.read(&mut extra)).await.is_err());
        assert!(control.session_is_live(), "empty /feedback 500 is not a closed control transport");
        assert!(!tasks.0[0].is_finished());

        let (reply, ()) = tokio::join!(
            control.request("POST", "/command", &[], "application/octet-stream", &[], Duration::from_secs(1)),
            async {
                let request = read_request(&mut peer).await;
                assert_eq!(request.first_line, "POST /command RTSP/1.0");
                peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n", request.cseq().unwrap()).as_bytes())
                    .await.unwrap();
            },
        );
        assert_eq!(reply.unwrap().status(), 200);
        peer.shutdown().await.unwrap();
        tokio::time::timeout(Duration::from_millis(500), &mut tasks.0[0]).await
            .expect("the worker must still observe control EOF").unwrap();
        assert!(!control.session_is_live());
    }

    #[tokio::test]
    async fn empty_feedback_500_after_success_still_observes_peer_teardown() {
        let (control, mut peer) = pair().await;
        control.set_session_uri(crate::rtsp_uri::SessionUri::new("127.0.0.1", 42).unwrap()).unwrap();
        let mut tasks = spawn_keepalive_loops(
            control.clone(), Arc::new(super::display_size_tests::LocalSockets), 0, "127.0.0.1".into(),
            Arc::new(Notify::new()), None, false, Arc::new(Mutex::new(crate::pipeline::Pipeline::new())), false,
        );
        for (cseq, status) in [(1, 200), (2, 500), (3, 500)] {
            let request = read_request_with_timeout(&mut peer, Duration::from_secs(2)).await;
            assert_eq!(request.first_line, "POST /feedback RTSP/1.0");
            assert_eq!(request.cseq(), Some(cseq));
            peer.write_all(format!("RTSP/1.0 {status} Reply\r\nCSeq: {cseq}\r\nContent-Length: 0\r\n\r\n").as_bytes())
                .await.unwrap();
        }
        let mut extra = [0];
        assert!(tokio::time::timeout(Duration::from_millis(1300), peer.read(&mut extra)).await.is_err());
        assert!(control.session_is_live());
        peer.write_all(b"TEARDOWN rtsp://127.0.0.1/42 RTSP/1.0\r\nCSeq: 72\r\n\r\n").await.unwrap();
        let ack = read_request(&mut peer).await;
        assert_eq!((ack.status(), ack.cseq()), (200, Some(72)));
        tokio::time::timeout(Duration::from_millis(500), &mut tasks.0[0]).await
            .expect("peer teardown must still end the session").unwrap();
        assert_eq!(control.end_detail(RtspEndCause::FeedbackFailed), "车机主动结束");
    }

    #[tokio::test]
    async fn feedback_rejection_retries_and_success_restores_the_retry() {
        let (control, mut peer) = pair().await;
        let mut tasks = spawn_keepalive_loops(
            control.clone(), Arc::new(super::display_size_tests::LocalSockets), 0, "127.0.0.1".into(),
            Arc::new(Notify::new()), None, false, Arc::new(Mutex::new(crate::pipeline::Pipeline::new())), false,
        );
        for (cseq, status, body) in [(1, 500, ""), (2, 200, ""), (3, 500, ""), (4, 500, "error")] {
            let request = read_request_with_timeout(&mut peer, Duration::from_secs(2)).await;
            assert_eq!(request.first_line, "POST /feedback RTSP/1.0");
            assert_eq!(request.cseq(), Some(cseq));
            assert!(control.session_is_live());
            peer.write_all(format!("RTSP/1.0 {status} Reply\r\nCSeq: {cseq}\r\nContent-Length: {}\r\n\r\n{body}", body.len()).as_bytes())
                .await.unwrap();
        }
        tokio::time::timeout(Duration::from_millis(500), &mut tasks.0[0]).await
            .expect("two consecutive rejections end the session").unwrap();
        assert!(!control.session_is_live());
        assert_eq!(control.end_detail(RtspEndCause::EventClosed), "控制保活失败");
    }

    #[tokio::test]
    async fn acknowledged_peer_teardown_ends_even_with_feedback_pending_and_sockets_open() {
        for on_event in [false, true] {
            let (control, mut control_peer) = pair().await;
            control.set_session_uri(crate::rtsp_uri::SessionUri::new("127.0.0.1", 42).unwrap()).unwrap();
            let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let event = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let (mut event_peer, _) = listener.accept().await.unwrap();
            let (read, write) = event.into_split();
            let (_event, _inbound) = control.spawn_event(read, write, None, Arc::new(|_, _| {}));
            let mut tasks = spawn_keepalive_loops(
                control.clone(), Arc::new(super::display_size_tests::LocalSockets), 0, "127.0.0.1".into(),
                Arc::new(Notify::new()), None, false, Arc::new(Mutex::new(crate::pipeline::Pipeline::new())), false,
            );
            let feedback = read_request_with_timeout(&mut control_peer, Duration::from_secs(2)).await;
            assert_eq!(feedback.first_line, "POST /feedback RTSP/1.0");
            let peer = if on_event { &mut event_peer } else { &mut control_peer };
            peer.write_all(b"TEARDOWN rtsp://127.0.0.1/42 RTSP/1.0\r\nCSeq: 72\r\n\r\n").await.unwrap();
            let ack = read_request(peer).await;
            assert_eq!(ack.cseq(), Some(72));
            assert_eq!(ack.status(), 200);
            tokio::time::timeout(Duration::from_millis(500), &mut tasks.0[0]).await
                .expect("peer teardown must end without waiting for feedback or EOF").unwrap();
            assert_eq!(control.end_detail(RtspEndCause::FeedbackFailed), "车机主动结束");
            assert!(!control.is_closed());
        }
    }

    #[tokio::test]
    async fn invalid_control_batch_does_not_leave_teardown_pending() {
        let (control, mut peer) = pair().await;
        control.set_session_uri(crate::rtsp_uri::SessionUri::new("127.0.0.1", 42).unwrap()).unwrap();
        let mut tasks = spawn_keepalive_loops(
            control.clone(), Arc::new(super::display_size_tests::LocalSockets), 0, "127.0.0.1".into(),
            Arc::new(Notify::new()), None, false, Arc::new(Mutex::new(crate::pipeline::Pipeline::new())), false,
        );
        let feedback = read_request_with_timeout(&mut peer, Duration::from_secs(2)).await;
        assert_eq!(feedback.first_line, "POST /feedback RTSP/1.0");
        peer.write_all(b"TEARDOWN / RTSP/1.0\r\nCSeq: 72\r\n\r\nRTSP/1.0 200 OK\r\nCSeq: 1\r\nContent-Length: invalid\r\n\r\n").await.unwrap();
        tokio::time::timeout(Duration::from_secs(1), &mut tasks.0[0]).await
            .expect("closing the control reader must finish the session").unwrap();
        assert!(!control.peer_teardown_pending());
        assert!(control.is_closed());
    }

    #[tokio::test]
    async fn rejected_hevc_session_retries_once_without_changing_other_fields() {
        let (control,mut peer)=pair().await;
        control.set_session_uri(crate::rtsp_uri::SessionUri::new("fe80::1%wlan0",66).unwrap()).unwrap();
        let server=crate::callback_context::spawn(async move {
            let first=read_request(&mut peer).await;
            assert_eq!(first.first_line,"SETUP rtsp://[fe80::1%25wlan0]/66 RTSP/1.0");
            let first_body=bplist::parse(&first.body).unwrap();
            assert_eq!(first_body.get("statsCollectionEnabled").and_then(Value::as_bool), Some(true));
            assert!(!first_body.get("features").unwrap().as_array().unwrap().iter()
                .any(|feature| feature.as_str() == Some("mainBuffered")));
            assert!(first_body.get("features").unwrap().as_array().unwrap().iter().any(|f|f.as_str()==Some("hevc")));
            peer.write_all(format!("RTSP/1.0 400 Bad Request\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n",first.cseq().unwrap()).as_bytes()).await.unwrap();
            let retry=read_request(&mut peer).await;
            assert_eq!(retry.first_line,first.first_line);
            let mut expected=first_body.clone();
            if let Value::Dict(fields)=&mut expected {let entry=fields.iter_mut().find(|(k,_)|k.as_str()==Some("features")).unwrap();entry.1=Value::array(entry.1.as_array().unwrap().iter().filter(|f|f.as_str()!=Some("hevc")).cloned().collect());}
            assert_eq!(bplist::parse(&retry.body).unwrap(),expected);
            let accepted=bplist::encode(&Value::dict(vec![("enabledFeatures",Value::array(vec![Value::str("hevc")]))]));
            peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n",retry.cseq().unwrap(),accepted.len()).as_bytes()).await.unwrap();peer.write_all(&accepted).await.unwrap();
            let info=read_request(&mut peer).await;assert!(info.first_line.starts_with("GET /info "));
            let body=bplist::encode(&Value::dict(vec![("model",Value::str("test"))]));
            peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n",info.cseq().unwrap(),body.len()).as_bytes()).await.unwrap();peer.write_all(&body).await.unwrap();
        });
        let result=setup_and_read_info(&control,"phone","name",1234,true,Value::dict(vec![]),false,true,false,true,true,false,None,None, None, SessionOptions { request_receiver_stats: true, ..Default::default() }).await;
        assert!(result.is_ok(),"{result:?}");assert!(!result.unwrap().2);server.await.unwrap();
    }
    #[tokio::test]
    async fn session_setup_offers_buffered_even_if_early_info_says_realtime_only() {
        let early_info = Value::dict(vec![("audioFormats", Value::array(vec![Value::dict(vec![
            ("type", Value::int(102)), ("audioType", Value::str("media")), ("audioOutputFormats", Value::int(1 << 23)),
        ])]))]);
        let p = buffered_profile_params_for_test();
        let offer = p.proposes_buffered_media(true, &early_info);
        assert!(offer);
        let (channel, mut peer) = pair().await;
        let receiver = tokio::spawn(async move {
            for stage in ["SETUP", "GET"] {
                let msg = read_request(&mut peer).await;
                assert!(msg.first_line.starts_with(stage));
                if stage == "SETUP" {
                    let body = bplist::parse(&msg.body).unwrap();
                    assert!(body.get("features").unwrap().as_array().unwrap().contains(&Value::str("mainBuffered")));
                }
                let body = bplist::encode(&Value::dict(vec![("audioFormats", Value::array(vec![Value::dict(vec![
                    ("type", Value::int(103)), ("audioType", Value::str("media")), ("audioOutputFormats", Value::int(1 << 23)),
                ])]))]));
                peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n",
                    msg.cseq().unwrap(), body.len()).as_bytes()).await.unwrap();
                peer.write_all(&body).await.unwrap();
            }
        });
        let (setup, info, _, offered) = setup_and_read_info(&channel,"phone","name",1234,true,early_info,
            false,false,true,false,false,offer,None,None, None, SessionOptions::default()).await.unwrap();
        receiver.await.unwrap();
        assert!(offered);
        let mut candidates = vec![AudioCodec::Aac];
        prioritize_buffered_media(&info.value, &setup, &mut candidates, "auto");
        assert_eq!(candidates, [AudioCodec::BufferedAac, AudioCodec::Aac]);
    }

    #[tokio::test]
    async fn diplay_instrument_negotiates_the_display_returned_after_setup() {
        for (bmw_mgu, id9, early_info) in [(true, false, true), (true, false, false),
            (false, true, false), (false, false, true)] {
            let screen = |kind, id| Value::dict(vec![("type", Value::int(kind)), ("uuid", Value::str(id)),
                ("widthPixels", Value::int(800)), ("heightPixels", Value::int(480))]);
            let info = Value::dict(vec![("name", Value::str("Beam Pro")), ("displays", Value::array(vec![
                screen(110, "b7e6c5a0-1111-4000-8000-000000000001"),
                screen(111, "b7e6c5a0-2222-4000-8000-000000000002"),
            ]))]);
            let previous = if early_info { info.clone() } else { Value::dict(vec![]) };
            let (channel, mut peer) = pair().await;
            let server = tokio::spawn(async move {
                let accepted = Value::dict(vec![("enabledFeatures", Value::array(vec![Value::str("altScreen")]))]);
                let mut requests = Vec::new();
                for response in [accepted, info] {
                    let request = read_request(&mut peer).await;
                    let body = bplist::encode(&response);
                    peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n",
                        request.cseq().unwrap(), body.len()).as_bytes()).await.unwrap();
                    peer.write_all(&body).await.unwrap();
                    requests.push(request);
                }
                requests
            });
            let offer = if bmw_mgu { crate::cluster_screen::Offer::BmwInstrument }
                else { crate::cluster_screen::Offer::AwaitingDisplays };
            setup_and_read_info(&channel, "phone", "name", 1234, true, previous,
                false, id9, false, bmw_mgu || id9, false, false, None, None, Some(offer), SessionOptions { bmw_mgu, id9_instrument: id9, ..Default::default() }).await.unwrap();
            let requests = server.await.unwrap();
            assert!(requests[0].first_line.starts_with("SETUP "));
            assert!(requests[1].first_line.starts_with("GET /info "));
            let request = bplist::parse(&requests[0].body).unwrap();
            let mut features = video_session_features(false, id9, false, bmw_mgu || id9, false);
            features.push(Value::str("altScreen"));
            assert_eq!(request.get("features"), Some(&Value::array(features)));
            let expected_urls = if bmw_mgu && !early_info { crate::cluster_screen::instrument_urls(true) }
                else { Value::array(vec![Value::str(crate::cluster_screen::MAP_URL), Value::str("maps:/car/instrumentcluster")]) };
            assert_eq!(request.get("altScreenURLs"), Some(&expected_urls));
            let info_request = bplist::parse(&requests[1].body).unwrap();
            assert_eq!(info_request.get("altScreenURLs").is_some(), id9 || bmw_mgu && !early_info);
            assert_eq!(channel.cluster_display.get().map(Vec::len), Some(1));
        }
    }

    #[tokio::test]
    async fn late_instrument_declaration_requires_an_accepted_offer_and_fresh_info() {
        for (withdraw, peer_accepts, fresh_info) in [
            (false, true, true), (false, false, true), (true, true, true), (false, true, false),
        ] {
            let screen = |kind,id| Value::dict(vec![("type", Value::int(kind)), ("uuid", Value::str(id)),
                ("widthPixels", Value::int(800)), ("heightPixels", Value::int(480))]);
            let cached = Value::dict(vec![("displays", Value::array(vec![
                screen(110,"71c97aaf-48eb-4d9a-91b6-fdd5e39a94b5"), screen(111,"1af5fe8c-b86a-4ede-8d08-2e29f0240980")
            ]))]);
            let info = cached.clone();
            let (channel, mut peer) = pair().await;
            let receiver = tokio::spawn(async move {
                let first = read_request(&mut peer).await;
                let mut expected = bplist::parse(&first.body).unwrap();
                assert!(expected.get("features").unwrap().as_array().unwrap().contains(&Value::str("altScreen")));
                assert_eq!(expected.get("altScreenURLs"), Some(&Value::array(vec![Value::str(crate::cluster_screen::MAP_URL), Value::str("maps:/car/instrumentcluster")])));
                let accepted = if withdraw {
                    peer.write_all(format!("RTSP/1.0 400 Bad Request\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n", first.cseq().unwrap()).as_bytes()).await.unwrap();
                    let retry = read_request(&mut peer).await;
                    assert_eq!(first.first_line, retry.first_line);
                    let Value::Dict(fields) = &mut expected else { panic!() };
                    fields.retain(|(k,_)| k.as_str() != Some("altScreenURLs"));
                    let (_,Value::Array(features)) = fields.iter_mut().find(|(k,_)| k.as_str()==Some("features")).unwrap() else { panic!() };
                    features.retain(|f| f.as_str()!=Some("altScreen"));
                    assert_eq!(bplist::parse(&retry.body).unwrap(), expected);
                    retry
                } else { first };
                let enabled = if peer_accepts { vec![Value::str("altScreen")] } else { vec![] };
                let setup = Value::dict(vec![("enabledFeatures", Value::array(enabled))]);
                for (i, body) in [setup, info].iter().enumerate() {
                    let cseq = if i == 0 { accepted.cseq().unwrap() } else {
                        let get = read_request(&mut peer).await;
                        assert!(get.first_line.starts_with("GET /info "));
                        get.cseq().unwrap()
                    };
                    if i == 1 && !fresh_info {
                        let rejection = |seq| format!("RTSP/1.0 455 Method Not Valid in This State\r\nCSeq: {seq}\r\nContent-Length: 0\r\n\r\n");
                        peer.write_all(rejection(cseq).as_bytes()).await.unwrap();
                        for method in ["POST /info ", "GET /info "] {
                            let next = read_request(&mut peer).await;
                            assert!(next.first_line.starts_with(method));
                            peer.write_all(rejection(next.cseq().unwrap()).as_bytes()).await.unwrap();
                        }
                        break;
                    }
                    let bytes = bplist::encode(body);
                    peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {cseq}\r\nContent-Length: {}\r\n\r\n", bytes.len()).as_bytes()).await.unwrap();
                    peer.write_all(&bytes).await.unwrap();
                }
            });
            let previous = if fresh_info { Value::dict(vec![]) } else { cached };
            setup_and_read_info(&channel,"phone","name",1234,true,previous,false,false,false,true,false,false,
                None,None,Some(crate::cluster_screen::Offer::AwaitingDisplays), SessionOptions::default()).await.unwrap();
            receiver.await.unwrap();
            assert_eq!(channel.cluster_display.get().is_some(), !withdraw && peer_accepts && fresh_info);
        }
    }
    #[tokio::test]
    async fn mgu_missing_roles_require_a_fresh_accepted_session_and_keep_main_fps() {
        let main = "13997179-6b5c-4b0c-b182-4de0b4b3ff43";
        let ic = "dd44b566-fa53-4893-b573-b6344b262958";
        #[derive(Debug, Clone, Copy, PartialEq)]
        enum Reply { Valid, Empty, Duplicate, ConflictingUid, UidOnly, Outside, Desktop }
        use Reply::*;
        for (profile, model, reverse, accepts, case, infer) in [
            ("bmw_id85", "MGU-55", false, true, Valid, true),
            ("bmw_id85", "mgu-55", true, true, Valid, true),
            ("bmw_id85", "MGU", true, false, Valid, false),
            ("bmw_id85", "MGU", true, true, Empty, false),
            ("bmw_id85", "MGU", true, true, Duplicate, false),
            ("bmw_id85", "MGU", true, true, ConflictingUid, false),
            ("bmw_id85", "MGU", true, true, UidOnly, false),
            ("bmw_id85", "MGU", true, true, Outside, false),
            ("bmw_id85", "MGU", true, true, Desktop, false),
            ("bmw_id85", "IDC23", true, true, Valid, false),
            ("bmw_id9", "MGU", true, true, Valid, false),
            ("generic", "MGU", true, true, Valid, false),
        ] {
            let mut p = buffered_profile_params_for_test();
            p.id9_screen_bootstrap = profile == "bmw_id9";
            p.head_unit_profile = profile.into();
            let options = SessionOptions::for_receiver(&p);
            let snapshot = |case, reversed: bool| {
                let main_id = if case == Duplicate { Value::str(&ic.to_uppercase()) } else { Value::str(main) };
                let ic_key = if case == UidOnly { "uid" } else { "uuid" };
                let safe = Value::dict(vec![("originXPixels", Value::int(536)), ("originYPixels", Value::int(110)),
                    ("widthPixels", Value::int(560)), ("heightPixels", Value::int(if case == Outside { 611 } else { 500 }))]);
                let view = Value::dict(vec![("widthPixels", Value::int(1632)), ("heightPixels", Value::int(720)), ("safeArea", safe)]);
                let mut displays = vec![
                    Value::dict(vec![("uuid", main_id), ("widthPixels", Value::int(1920)),
                        ("heightPixels", Value::int(720)), ("maxFPS", Value::int(60))]),
                    Value::dict(vec![(ic_key, Value::str(ic)), ("widthPixels", Value::int(1632)),
                        ("heightPixels", Value::int(720)), ("maxFPS", Value::int(30)),
                        ("initialViewArea", Value::int(0)), ("viewAreas", Value::array(vec![view]))]),
                ];
                if let Value::Dict(fields) = &mut displays[1] {
                    if case == ConflictingUid { fields.push((Value::str("uid"), Value::str(main))); }
                }
                if reversed { displays.reverse(); }
                let mut fields = vec![("model", Value::str(model)), ("displays", Value::array(displays))];
                if case == Desktop { fields.push(("name", Value::str("WinPlay"))); }
                Value::dict(fields)
            };
            // The receiver can reorder its display list between the two GETs.
            let early = snapshot(Valid, !reverse);
            let reply = if case == Empty { Value::dict(vec![]) } else { snapshot(case, reverse) };
            let raw = if case == Empty { &early } else { &reply }.clone();
            let (channel, mut peer) = pair().await;
            let server = tokio::spawn(async move {
                let features = if accepts { vec![Value::str("altScreen")] } else { vec![] };
                for response in [Value::dict(vec![("enabledFeatures", Value::array(features))]), reply] {
                    let req = read_request(&mut peer).await;
                    let body = bplist::encode(&response);
                    peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n",
                        req.cseq().unwrap(), body.len()).as_bytes()).await.unwrap();
                    peer.write_all(&body).await.unwrap();
                }
            });
            let offer = if options.bmw_mgu { crate::cluster_screen::Offer::BmwInstrument }
                else { crate::cluster_screen::Offer::AwaitingDisplays };
            let (_, negotiated, _, _) = setup_and_read_info(&channel, "phone", "name", 1234, true, early.clone(),
                false, p.id9_screen_bootstrap, false, profile != "generic", false, false, None, None, Some(offer), options).await.unwrap();
            server.await.unwrap();
            assert_eq!(channel.cluster_display.get().map(Vec::len), infer.then_some(1), "{profile} {model} {case:?}");
            if !infer { assert_eq!(raw, negotiated.value); }
            if case == Duplicate {
                assert!(receiver_main_display(&negotiated.value, &p).is_none());
            } else if profile == "bmw_id85" && model != "IDC23" && case != Desktop {
                for info in [&early, &negotiated.value] {
                    let d = receiver_main_display(info, &p).unwrap();
                    assert_eq!(display_uuid(d).as_deref(), Some(main));
                    assert_eq!(read_display_size(d), (1920, 720));
                    assert_eq!(display_max_fps(d), Some(60));
                }
            }
        }
    }

    #[test]
    fn hcp3_cluster_diagnostics_are_profile_scoped() {
        let mut p = buffered_profile_params_for_test();
        p.id9_screen_bootstrap = false;
        for profile in ["audi_hcp3", "audi_mib3", "audi_mhi2q", "generic", "bmw_id85", "bmw_id9"] {
            p.head_unit_profile = profile.into();
            for desktop in [false, true] {
                p.desktop_receiver = desktop;
                assert_eq!(SessionOptions::for_receiver(&p).hcp3_diagnostics, !desktop && profile == "audi_hcp3");
            }
        }
    }

    #[tokio::test]
    async fn bmw_instrument_map_urls_are_advertised_in_session_info() {
        for (peer_accepts, ui_context, bmw_instrument, offer_cluster) in [
            (true, true, true, true), (true, false, true, true), (false, true, true, true),
            (false, false, true, true), (true, true, false, true), (false, true, true, false),
        ] {
            let (channel, mut peer) = pair().await;
            let receiver = tokio::spawn(async move {
                let setup = read_request(&mut peer).await;
                assert!(setup.first_line.starts_with("SETUP "));
                let enabled = [(peer_accepts, "altScreen"), (ui_context, "uiContext")]
                    .into_iter().filter(|(enabled, _)| *enabled)
                    .map(|(_, feature)| Value::str(feature)).collect();
                let reply = bplist::encode(&Value::dict(vec![("enabledFeatures", Value::array(enabled))]));
                peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n",
                    setup.cseq().unwrap(), reply.len()).as_bytes()).await.unwrap();
                peer.write_all(&reply).await.unwrap();

                let info = read_request(&mut peer).await;
                assert!(info.first_line.starts_with("GET /info "));
                assert_eq!(info.headers.get("x-apple-protocolversion").map(String::as_str), bmw_instrument.then_some("1"));
                assert!(info.headers.get("x-apple-device-id").is_none());
                assert!(info.headers.get("x-apple-session-id").is_none());
                let body = bplist::parse(&info.body).unwrap();
                let expected = Value::array(vec![Value::str("maps:/car/instrumentcluster"), Value::str("maps:/car/instrumentcluster/map")]);
                let setup_body = bplist::parse(&setup.body).unwrap();
                let generic = Value::array(vec![Value::str(crate::cluster_screen::MAP_URL), Value::str("maps:/car/instrumentcluster")]);
                assert_eq!(setup_body.get("altScreenURLs"), offer_cluster.then_some(if bmw_instrument { &expected } else { &generic }));
                assert_eq!(setup_body.get("uiContextURLs"), None);
                let screen = |kind, id| Value::dict(vec![("type", Value::int(kind)), ("uuid", Value::str(id)),
                    ("widthPixels", Value::int(800)), ("heightPixels", Value::int(480))]);
                let mut displays = vec![
                    screen(110, "13997179-6b5c-4b0c-b182-4de0b4b3ff43"),
                    screen(111, "dd44b566-fa53-4893-b573-b6344b262958"),
                ];
                if bmw_instrument { displays.push(screen(111, "513c7fee-d270-4ee2-8c85-514d425899e4")); }
                let reply = bplist::encode(&Value::dict(vec![("displays", Value::array(displays))]));
                peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n",
                    info.cseq().unwrap(), reply.len()).as_bytes()).await.unwrap();
                peer.write_all(&reply).await.unwrap();
                let advertises_instrument = peer_accepts && bmw_instrument;
                assert_eq!(body.get("altScreenURLs"), advertises_instrument.then_some(&expected));
                let ui_context_urls = Value::array(vec![
                    Value::str("maps:"),
                    Value::str("mobilephone:"),
                    Value::str("nowplaying:"),
                ]);
                assert_eq!(body.get("uiContextURLs"), (bmw_instrument && ui_context).then_some(&ui_context_urls));
            });
            let offer = offer_cluster.then_some(if bmw_instrument { crate::cluster_screen::Offer::BmwInstrument }
                else { crate::cluster_screen::Offer::AwaitingDisplays });
            let (_, negotiated, _, _) = setup_and_read_info(&channel, "phone", "name", 1234, true, Value::dict(vec![]),
                false, false, false, bmw_instrument, false, false, None, None, offer, SessionOptions { bmw_mgu: bmw_instrument, ..Default::default() }).await.unwrap();
            receiver.await.unwrap();
            assert_eq!(negotiated.bmw_map_context, bmw_instrument && ui_context);
            assert_eq!(channel.cluster_display.get().is_some(), peer_accepts);
        }
    }
    #[tokio::test]
    async fn receiver_compat_empty_before_pairing_does_not_delay_pairing_or_repeat_info() {
        let (channel, mut peer) = pair().await;
        let receiver = tokio::spawn(async move {
            let first = read_request(&mut peer).await;
            peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n",
                first.cseq().unwrap()).as_bytes()).await.unwrap();
            assert!(tokio::time::timeout(Duration::from_millis(100),peer.read_u8()).await.is_err());
        });
        let info = tokio::time::timeout(Duration::from_millis(500),
            fetch_info(&channel, Vec::new(), InfoPhase::BeforePairing)).await.unwrap().unwrap();
        assert!(info.as_dict().unwrap().is_empty());
        receiver.await.unwrap();
    }

    #[tokio::test]
    async fn receiver_compat_empty_session_info_retries_plain_get_once_on_the_same_socket() {
        for empty in [Vec::new(), bplist::encode(&Value::dict(vec![]))] {
            let (channel, mut peer) = pair().await;
            let second_empty = !empty.is_empty();
            let receiver = tokio::spawn(async move {
                let setup = read_request(&mut peer).await;
                let reply = bplist::encode(&Value::dict(vec![("eventPort", Value::int(5001))]));
                peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n",
                    setup.cseq().unwrap(),reply.len()).as_bytes()).await.unwrap();
                peer.write_all(&reply).await.unwrap();
                let first = read_request(&mut peer).await;
                assert_eq!(first.first_line, "GET /info RTSP/1.0");
                peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n",
                    first.cseq().unwrap(),empty.len()).as_bytes()).await.unwrap();
                peer.write_all(&empty).await.unwrap();
                let retry = read_request_with_timeout(&mut peer, Duration::from_secs(3)).await;
                assert_eq!(retry.first_line, first.first_line);
                assert_ne!(retry.cseq(), first.cseq());
                assert_eq!(retry.body, first.body);
                let reply = if second_empty { Vec::new() } else {
                    bplist::encode(&Value::dict(vec![("model", Value::str("fresh"))]))
                };
                peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n",
                    retry.cseq().unwrap(),reply.len()).as_bytes()).await.unwrap();
                peer.write_all(&reply).await.unwrap();
                assert!(tokio::time::timeout(Duration::from_millis(60), peer.read_u8()).await.is_err());
            });
            let earlier = Value::dict(vec![("model", Value::str("early"))]);
            let (_, info, _, _) = setup_and_read_info(&channel, "phone", "name", 1234, true, earlier,
                false, false, false, false, false, false, None, None, None, SessionOptions::default()).await.unwrap();
            assert_eq!(info.fresh, !second_empty);
            assert_eq!(info.value.get("model").and_then(Value::as_str), Some(if second_empty { "early" } else { "fresh" }));
            receiver.await.unwrap();
        }
    }

    #[tokio::test]
    async fn bmw_session_info_keeps_plain_get_after_a_rejected_or_empty_versioned_get() {
        for (status, response_body) in [
            ("400 Bad Request", Vec::new()),
            ("200 OK", Vec::new()),
            ("200 OK", bplist::encode(&Value::dict(vec![]))),
        ] {
            check_bmw_plain_info_fallback(status, response_body).await;
        }
    }

    async fn check_bmw_plain_info_fallback(status: &'static str, response_body: Vec<u8>) {
        let (channel, mut peer) = pair().await;
        let receiver = tokio::spawn(async move {
            let body = bplist::encode(&Value::dict(vec![("model", Value::str("MGU-55"))]));
            for (version, status, response) in [
                (Some("1"), status, response_body.as_slice()),
                (None, "200 OK", body.as_slice()),
            ] {
                let request = read_request(&mut peer).await;
                assert_eq!(request.first_line, "GET /info RTSP/1.0");
                assert_eq!(request.headers.get("x-apple-protocolversion").map(String::as_str), version);
                assert_eq!(bplist::parse(&request.body).unwrap().get("uiContextURLs"),
                    Some(&Value::array(vec![Value::str("maps:")])));
                peer.write_all(format!("RTSP/1.0 {status}\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n",
                    request.cseq().unwrap(), response.len()).as_bytes()).await.unwrap();
                peer.write_all(response).await.unwrap();
            }
        });
        let fields = vec![("uiContextURLs", Value::array(vec![Value::str("maps:")]))];
        let info = fetch_info(&channel, fields, InfoPhase::Session { bmw: true }).await.unwrap();
        assert_eq!(info.get("model").and_then(Value::as_str), Some("MGU-55"));
        receiver.await.unwrap();
    }
    #[tokio::test]
    async fn session_rejection_withdraws_buffered_offer_before_other_features() {
        let (channel, mut peer) = pair().await;
        let server = tokio::spawn(async move {
            let first = read_request(&mut peer).await;
            let mut expected = bplist::parse(&first.body).unwrap();
            if let Value::Dict(fields) = &mut expected {
                let (_, Value::Array(offer)) = fields.iter_mut().find(|(k,_)| k.as_str() == Some("features")).unwrap() else { panic!() };
                assert!(offer.contains(&Value::str("hevc")));
                assert!(offer.contains(&Value::str("mainBuffered")));
                offer.retain(|f| f.as_str() != Some("mainBuffered"));
            }
            peer.write_all(format!("RTSP/1.0 400 Bad Request\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n", first.cseq().unwrap()).as_bytes()).await.unwrap();
            let retry = read_request(&mut peer).await;
            assert_eq!(retry.first_line, first.first_line);
            assert_eq!(bplist::parse(&retry.body).unwrap(), expected);
            for request in [Some(retry), None] {
                let request = match request { Some(msg) => msg, None => read_request(&mut peer).await };
                let body = bplist::encode(&Value::dict(vec![("model",Value::str("IDC23"))]));
                peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n",request.cseq().unwrap(),body.len()).as_bytes()).await.unwrap();
                peer.write_all(&body).await.unwrap();
            }
        });
        let outcome = setup_and_read_info(&channel,"phone","name",1234,true,Value::dict(vec![]),false,true,false,true,true,true,None,None, None, SessionOptions::default()).await.unwrap();
        assert!(outcome.2, "HEVC offer survives the buffered-only retry");
        assert!(!outcome.3, "withdrawn buffered feature cannot select type103 later");
        server.await.unwrap();
    }
    #[cfg(target_os = "android")]
    #[tokio::test]
    async fn buffered_tcp_or_anchor_failure_releases_103_before_fallback_to_102() {
        use std::sync::atomic::{AtomicUsize, Ordering};
        struct Network {
            fail_tcp: bool,
            tcp_opens: AtomicUsize,
            udp_opens: AtomicUsize,
        }
        impl SocketProvider for Network {
            fn open_tcp(&self, host: &str, port: u16, timeout: u32) -> Option<TcpStream> {
                assert_eq!(host, "127.0.0.1");
                assert!((1..=3000).contains(&timeout));
                self.tcp_opens.fetch_add(1, Ordering::Relaxed);
                if self.fail_tcp { return None; }
                let tcp = std::net::TcpStream::connect((host, port)).unwrap();
                tcp.set_nonblocking(true).unwrap();
                Some(TcpStream::from_std(tcp).unwrap())
            }
            fn open_udp(&self, host: &str, port: u16) -> Option<UdpSocket> {
                self.udp_opens.fetch_add(1, Ordering::Relaxed);
                let udp = std::net::UdpSocket::bind("127.0.0.1:0").unwrap();
                if port != 0 { udp.connect((host, port)).unwrap(); }
                udp.set_nonblocking(true).unwrap();
                Some(UdpSocket::from_std(udp).unwrap())
            }
        }
        async fn reply(peer: &mut TcpStream, msg: &crate::rtsp::RtspMessage, status: u16, body: Value) {
            let bytes = bplist::encode(&body);
            peer.write_all(format!("RTSP/1.0 {status} Test\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n",
                msg.cseq().unwrap(), bytes.len()).as_bytes()).await.unwrap();
            peer.write_all(&bytes).await.unwrap();
        }
        let mut p = buffered_profile_params_for_test();
        let cases = ["bmw_id9", "mercedes_mbux"].into_iter().flat_map(|profile|
            ["setup", "wrong_stream", "tcp", "anchor501", "anchor500", "anchor_missing", "none"].map(|failure| (profile, failure)));
        for (profile, failure) in cases {
            let buffered_latency = (profile == "mercedes_mbux").then_some(245);
            let latency_rows = std::iter::once((102, 0)).chain(buffered_latency.map(|ms| (103, ms * 1000)))
                .map(|(kind, micros)| Value::dict(vec![("type", Value::int(kind)), ("audioType", Value::str("media")),
                    ("outputLatencyMicros", Value::int(micros))])).collect();
            let info = Value::dict(vec![("model", Value::str("MB_E-P-4")), ("audioFormats", Value::array(vec![
                Value::dict(vec![("type", Value::int(103)), ("audioType", Value::str("media")), ("audioOutputFormats", Value::int(0xc00000))]),
            ])), ("audioLatencies", Value::array(latency_rows))]);
            let deferred = profile == "bmw_id9" && failure == "anchor501";
            let stays_buffered = failure == "none" || deferred;
            p.head_unit_profile = profile.into();
            p.id9_screen_bootstrap = profile == "bmw_id9";
            p.mbux_media_compat = profile == "mercedes_mbux";
            let (channel, mut peer) = pair().await;
            let session_uri = "rtsp://127.0.0.1/42";
            channel.set_session_uri(crate::rtsp_uri::SessionUri::new("127.0.0.1", 42).unwrap()).unwrap();
            let audio_uri = "rtsp://127.0.0.1:7000/";
            let anchor_uri = if profile == "bmw_id9" { session_uri } else { audio_uri };
            let data = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let port = data.local_addr().unwrap().port();
            let net = Arc::new(Network { fail_tcp:failure == "tcp", tcp_opens:0.into(), udp_opens:0.into() });
            let factory: Arc<dyn SocketProvider> = net.clone();
            channel.buffered_ownership.publish(true);
            let (pause_tx,pause_rx) = tokio::sync::oneshot::channel();
            let (play_tx,play_rx) = tokio::sync::oneshot::channel();
            let (wire_ids, mut proposed) = tokio::sync::mpsc::unbounded_channel();
            let (idle_tx, idle_rx) = tokio::sync::oneshot::channel();
            let (anchor_time_tx, anchor_time_rx) = tokio::sync::oneshot::channel();
            let server = tokio::spawn(async move {
                let streams = |fields| Value::dict(vec![("streams",Value::array(vec![Value::dict(fields)]))]);
                let record = read_request(&mut peer).await;
                assert_eq!(record.first_line, format!("RECORD {session_uri} RTSP/1.0"));
                reply(&mut peer, &record, 200, Value::dict(vec![])).await;
                let request = read_request(&mut peer).await;
                assert_eq!(request.first_line, format!("SETUP {audio_uri} RTSP/1.0"));
                let root = bplist::parse(&request.body).unwrap();
                let s = &root.get("streams").unwrap().as_array().unwrap()[0];
                wire_ids.send(s.get("streamConnectionID").unwrap().as_int().unwrap()).unwrap();
                for (k,v) in [("type",103),("audioFormat",1<<23),("spf",1024),("sr",48000),("ct",4),("audioLatencyMs",buffered_latency.unwrap_or(200))] {
                    assert_eq!(s.get(k).and_then(Value::as_int),Some(v),"{k}");
                }
                assert_eq!(s.get("input"), Some(&Value::bool(false)));
                assert!(s.get("audioBufferSize").is_none());
                let selected = if failure == "wrong_stream" { 102 } else { 103 };
                let mut response = vec![
                    ("type",Value::int(selected)), ("dataPort",Value::int(i64::from(port))),
                    ("audioBufferSize",Value::int(8388608))
                ];
                let mut cleanup_fields = vec![("type",Value::int(103))];
                if failure == "anchor500" {
                    let id = s.get("streamConnectionID").unwrap().clone();
                    response.push(("streamConnectionID", id.clone()));
                    cleanup_fields.push(("streamConnectionID", id));
                }
                reply(&mut peer,&request,if failure == "setup" {400} else {200},streams(response)).await;
                if matches!(failure, "anchor501" | "anchor500" | "anchor_missing" | "none") {
                    let (mut tcp,_) = data.accept().await.unwrap();
                    let anchor = read_request(&mut peer).await;
                    assert_eq!(anchor.first_line, format!("GETANCHOR {anchor_uri} RTSP/1.0"));
                    assert_eq!(bplist::parse(&anchor.body).unwrap(), Value::dict(vec![("rate", Value::int(1))]));
                    anchor_time_tx.send(anchor.received_at).unwrap();
                    let status = match failure { "anchor501" => 501, "anchor500" => 500, _ => 200 };
                    if status != 200 {
                        peer.write_all(format!("RTSP/1.0 {status} Error\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n",
                            anchor.cseq().unwrap()).as_bytes()).await.unwrap();
                    } else {
                        let clock = if failure == "anchor_missing" { vec![] } else { vec![
                            ("networkTimeSecs",Value::int(42)),("networkTimeFrac",Value::int(0)),
                            ("networkTimeTimelineID",Value::int(0)),("networkTimeFlags",Value::int(0)),
                        ] };
                        reply(&mut peer, &anchor, status, Value::dict(clock)).await;
                    }
                    if stays_buffered {
                        // The client withholds PCM until this gate. Don't accidentally allow
                        // a SETRATE queued during preflight to pass as post-write control.
                        if deferred {
                            assert!(tokio::time::timeout(Duration::from_millis(50),peer.read(&mut [0u8;1])).await.is_err());
                            idle_tx.send(()).unwrap();
                        }
                        let size = usize::from(tcp.read_u16().await.unwrap());
                        assert!(size > 38);
                        let mut packet = vec![0; size - 2];
                        tcp.read_exact(&mut packet).await.unwrap();
                        let key = stream_key(&[7;32], s.get("streamConnectionID").unwrap().as_int().unwrap() as u64);
                        let end = packet.len() - 8;
                        let counter = u64::from_le_bytes(packet[end..].try_into().unwrap());
                        let au = crate::crypto::chacha_open(&key, &crate::crypto::nonce64(counter), &packet[12..end], &packet[4..12]).unwrap();
                        assert!(!au.is_empty());
                        assert_eq!(packet[8],23);
                        let rtp = u32::from_be_bytes(packet[4..8].try_into().unwrap());
                        if deferred {
                            let start = read_request(&mut peer).await;
                            assert_eq!(start.first_line, format!("SETRATE {audio_uri} RTSP/1.0"));
                            let body = bplist::parse(&start.body).unwrap();
                            assert_eq!(body.as_dict().unwrap().len(), 3);
                            for (key, n) in [("rate",1),("mediaTimeValue",i64::from(rtp)),("mediaTimeScale",48_000)] {
                                assert_eq!(body.get(key).and_then(Value::as_int), Some(n));
                            }
                            reply(&mut peer,&start,200,Value::dict(vec![
                                ("mediaTimeValue", Value::int(i64::from(rtp))), ("mediaTimeScale", Value::int(48_000)),
                                ("networkTimeSecs",Value::int(43)),("networkTimeFrac",Value::int(0)),
                                ("networkTimeTimelineID",Value::int(0)),("networkTimeFlags",Value::int(0)),
                            ])).await;
                        } else {
                            let anchor = read_request(&mut peer).await;
                            assert_eq!(anchor.first_line, format!("GETANCHOR {anchor_uri} RTSP/1.0"));
                            assert_eq!(bplist::parse(&anchor.body).unwrap(), Value::dict(vec![("rate", Value::int(1))]));
                            reply(&mut peer,&anchor,200,Value::dict(vec![
                                ("networkTimeSecs",Value::int(43)),("networkTimeFrac",Value::int(0)),
                                ("networkTimeTimelineID",Value::int(0)),("networkTimeFlags",Value::int(0)),
                            ])).await;
                            let start = read_request(&mut peer).await;
                            assert_eq!(start.first_line, format!("SETRATEANCHORTIME {audio_uri} RTSP/1.0"));
                            let body = bplist::parse(&start.body).unwrap();
                            assert_eq!(body.get("rtpTime"),Some(&Value::int(i64::from(rtp))));
                            assert_eq!(body.get("networkTimeSecs"),Some(&Value::int(43)));
                            reply(&mut peer,&start,200,Value::dict(vec![])).await;
                        }
                        let _ = play_tx.send(());
                        let flush = read_request(&mut peer).await;
                        assert_eq!(flush.first_line, format!("FLUSHBUFFERED {audio_uri} RTSP/1.0"));
                        reply(&mut peer,&flush,200,Value::dict(vec![])).await;
                        let pause = read_request(&mut peer).await;
                        let pause_method = if deferred { "SETRATE" } else { "SETRATEANCHORTIME" };
                        assert_eq!(pause.first_line, format!("{pause_method} {audio_uri} RTSP/1.0"));
                        assert_eq!(bplist::parse(&pause.body).unwrap().get("rate"),Some(&Value::int(0)));
                        reply(&mut peer,&pause,200,Value::dict(vec![])).await;
                        let _ = pause_tx.send(());
                    } else {
                        let mut byte = [0;1];
                        assert_eq!(tcp.read(&mut byte).await.unwrap(),0);
                    }
                }
                if stays_buffered { return; }
                if failure != "setup" {
                    let cleanup = read_request(&mut peer).await;
                    assert_eq!(cleanup.first_line, format!("TEARDOWN {session_uri} RTSP/1.0"));
                    assert_eq!(bplist::parse(&cleanup.body).unwrap(),streams(cleanup_fields));
                    reply(&mut peer,&cleanup,200,Value::dict(vec![])).await;
                }
                let fallback = read_request(&mut peer).await;
                assert_eq!(fallback.first_line, format!("SETUP {audio_uri} RTSP/1.0"));
                let root = bplist::parse(&fallback.body).unwrap();
                let stream = &root.get("streams").unwrap().as_array().unwrap()[0];
                assert_eq!(stream.get("type"), Some(&Value::int(102)));
                assert_eq!(stream.get("audioLatencyMs"), Some(&Value::int(200)));
                assert_ne!(port_of(stream.get("controlPort")), 0);
                wire_ids.send(stream.get("streamConnectionID").unwrap().as_int().unwrap()).unwrap();
                reply(&mut peer,&fallback,200,streams(vec![("type",Value::int(102)),("dataPort",Value::int(i64::from(port)))])).await;
            });
            record_session(&channel).await.unwrap();
            let mut buffered = negotiate_audio(&channel, &factory, Some(&[7;32]), &p, false, &info, AudioCodec::BufferedAac).await;
            let buffered_id = proposed.try_recv().unwrap();
            assert_eq!(buffered.as_ref().map(AudioOut::stream_type), stays_buffered.then_some(103), "{profile}: {failure}");
            if let Some(output) = buffered.as_mut() {
                assert_eq!(output.pacing_id.map(|id| (id.rtsp, id.stream_id)), Some((channel.trace_id(), buffered_id)));
                assert!(output.pacing_id.unwrap().setup_accepted_at <= anchor_time_rx.await.unwrap(),
                    "classify from the SETUP response, before TCP/GETANCHOR finishes");
                p.pipeline.lock().observe_main_sender(Some(output));
                let owned = Arc::new(std::sync::atomic::AtomicBool::new(true));
                output.set_ownership(owned.clone());
                if deferred { tokio::time::timeout(Duration::from_secs(2), idle_rx).await.unwrap().unwrap(); }
                let pcm:Vec<i16> = (0..2048).map(|i| ((i as f32 * 0.0576).sin() * 6000.) as i16).collect();
                for _ in 0..24 {
                    output.send_pcm(&pcm).await.unwrap();
                    if output.packets_sent() > 0 { break; }
                    tokio::time::sleep(Duration::from_millis(22)).await;
                }
                assert!(output.packets_sent() > 0);
                let sent = output.packets_sent();
                tokio::time::timeout(Duration::from_secs(2),play_rx).await.unwrap().unwrap();
                owned.store(false, Ordering::Release);
                channel.buffered_ownership.publish(false);
                output.send_pcm(&pcm).await.unwrap();
                assert_eq!(output.packets_sent(),sent);
                tokio::time::timeout(Duration::from_secs(2),pause_rx).await.unwrap().unwrap();
                for stage in ["SCREEN_SETUP", "VIDEO_CHANNEL_READY"] {
                    let snap = p.pipeline.lock().activation_snapshot(stage).unwrap();
                    assert_eq!(serde_json::to_value(snap).unwrap()["main_audio_stream_type"], 103);
                }
            }
            drop(buffered);
            p.pipeline.lock().observe_main_sender(None);
            assert!(p.pipeline.lock().activation_snapshot("SCREEN_SETUP").unwrap().main_audio_stream_type.is_none());
            assert!(!channel.buffered_cleanup_pending.load(Ordering::Acquire));
            if !stays_buffered {
                let udp = negotiate_audio(&channel, &factory, Some(&[7;32]), &p, false, &info, AudioCodec::Aac).await.unwrap();
                let udp_id = proposed.try_recv().unwrap();
                assert_eq!(udp.pacing_id.map(|id| (id.rtsp, id.stream_id)), Some((channel.trace_id(), udp_id)));
                assert_eq!(udp.stream_type(), 102);
                p.pipeline.lock().observe_main_sender(Some(&udp));
                for stage in ["SCREEN_SETUP", "VIDEO_CHANNEL_READY"] {
                    let snap = p.pipeline.lock().activation_snapshot(stage).unwrap();
                    assert_eq!(serde_json::to_value(snap).unwrap()["main_audio_stream_type"], 102);
                }
            }
            assert_eq!(net.tcp_opens.load(Ordering::Relaxed), usize::from(!matches!(failure,"setup"|"wrong_stream")));
            assert_eq!(net.udp_opens.load(Ordering::Relaxed), 2 * usize::from(!stays_buffered));
            server.await.unwrap();
        }
    }
    #[tokio::test]
    async fn hevc_preference_never_retries_authorization_failures() {
        for status in [401,403] {
            let (control,mut peer)=pair().await;
            let server=crate::callback_context::spawn(async move {
                let request=read_request(&mut peer).await;
                peer.write_all(format!("RTSP/1.0 {status} Denied\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n",request.cseq().unwrap()).as_bytes()).await.unwrap();
                assert!(tokio::time::timeout(Duration::from_millis(50),peer.read(&mut [0u8;1])).await.is_err());
            });
            assert!(setup_and_read_info(&control,"phone","name",1234,true,Value::dict(vec![]),false,true,false,true,true,true,None,None, None, SessionOptions::default()).await.is_err());
            server.await.unwrap();
        }
    }
    #[test]
    fn mgu_track_observation_requires_handoff_and_a_non_desktop_receiver() {
        let mut p = buffered_profile_params_for_test();
        p.head_unit_profile = "bmw_id85".into();
        p.desktop_receiver = false;
        p.skip_bluetooth_handoff = false;
        let car = Value::dict(vec![("manufacturer", Value::str("BMW"))]);
        let enabled = |p: &AirplayParams, info: &Value| SessionOptions::observe_mgu_tracks(p, effective_desktop(p, info));
        assert!(enabled(&p, &car));
        for field in ["name", "model", "manufacturer"] {
            for name in ["WINPLAY", "DiPlay"] {
                assert!(!enabled(&p, &Value::dict(vec![(field, Value::str(name))])));
            }
        }
        p.desktop_receiver = true;
        assert!(!enabled(&p, &car));
        p.desktop_receiver = false;
        p.skip_bluetooth_handoff = true;
        assert!(!enabled(&p, &car));
        p.skip_bluetooth_handoff = false;
        for profile in ["bmw_id6", "bmw_id9", "generic", "zhiduojing_aibox"] {
            p.head_unit_profile = profile.into();
            assert!(!enabled(&p, &car));
        }
    }

    #[test]
    fn cadillac_handoff_is_only_for_verified_wireless_cadillac() {
        let mut p = buffered_profile_params_for_test();
        p.receiver_id = Some("bt_001122334455".into());
        p.head_unit_profile = "gm_cadillac".into();
        assert!(!cadillac_handoff_allowed(&p, false, false, true));
        p.cadillac_bluetooth_handoff = true;
        assert!(cadillac_handoff_allowed(&p, false, false, true));
        assert!(!cadillac_handoff_allowed(&p, true, false, true));
        assert!(!cadillac_handoff_allowed(&p, false, true, true));
        assert!(!cadillac_handoff_allowed(&p, false, false, false));
        p.skip_bluetooth_handoff = true;
        assert!(!cadillac_handoff_allowed(&p, false, false, true));
        p.skip_bluetooth_handoff = false;
        for profile in ["generic", "bmw_id85", "bmw_id9", "honda", "motorcycle"] {
            p.head_unit_profile = profile.into();
            assert!(!cadillac_handoff_allowed(&p, false, false, true));
        }
    }

    #[tokio::test]
    async fn handoff_requests_before_wifi_auth_and_rejection_is_not_replayed() {
        for status in [200,503] {
            let (control,mut peer)=pair().await;
            let server=crate::callback_context::spawn(async move {
                let msg=read_request(&mut peer).await;
                assert_eq!(msg.first_line,"POST /command RTSP/1.0");
                let body=bplist::parse(&msg.body).unwrap();
                assert_eq!(body.get("type").and_then(Value::as_str),Some("disableBluetooth"));
                assert_eq!(body.get("params").unwrap().get("deviceID").and_then(Value::as_str),Some("current-phone"));
                peer.write_all(format!("RTSP/1.0 {status} Result\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n",msg.headers.get("cseq").unwrap()).as_bytes()).await.unwrap();
                let mut byte=[0];
                assert!(tokio::time::timeout(Duration::from_millis(60),peer.read(&mut byte)).await.is_err());
            });
            let reply=request_bluetooth_handoff(&control,"current-phone",||true,Arc::new(Notify::new())).await.unwrap().unwrap();
            assert_eq!(reply.status(),status); server.await.unwrap();
        }
    }
    #[tokio::test]
    async fn stale_or_cancelled_handoff_never_writes() {
        for stale in [true,false] {
            let (control,mut peer)=pair().await; let stop=Arc::new(Notify::new());
            if !stale { stop.notify_one(); }
            assert!(request_bluetooth_handoff(&control,"test",||!stale,stop).await.is_none());
            assert!(tokio::time::timeout(Duration::from_millis(30),peer.read(&mut [0])).await.is_err());
        }
    }
    #[tokio::test]
    async fn nbt_pin_commit_cannot_retire_bluetooth_on_a_restarted_wifi_link() {
        use crate::wifi_iap2::{feedback, PairingLink, tests::{OUTPUT_TEST_LOCK, reach_handoff_barrier,
            restart_ready_link, set_handoff_session}};
        let _guard = OUTPUT_TEST_LOCK.lock();
        let id = 1598;
        for silent in [false, true] {
            set_handoff_session(id);
            let proof = PairingLink::capture(id).unwrap();
            if !silent { reach_handoff_barrier(id); }
            assert_eq!(proof.commit(silent, || ()), Some(()));
            restart_ready_link(id);
            feedback(id, true);
            let old = nbt_retirement_link(id, Some(proof)).unwrap();
            let current = nbt_retirement_link(id, None).unwrap();
            assert!(old.wait_for_retirement(Arc::new(Notify::new())).await.is_none());
            assert!(current.wait_for_retirement(Arc::new(Notify::new())).await.is_some());
            assert!(nbt_retirement_link(id + 1, Some(proof)).is_none());
        }
        set_handoff_session(0);
    }

    #[tokio::test]
    async fn nbt_handoff_withdraws_when_a_ready_link_is_replaced_before_the_control_write() {
        use crate::wifi_iap2::{feedback, PairingLink, tests::{OUTPUT_TEST_LOCK, reach_handoff_barrier,
            restart_ready_link, set_handoff_session}};
        let _guard = OUTPUT_TEST_LOCK.lock();
        let (control, mut peer) = pair().await;
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (_event_peer, _) = listener.accept().await.unwrap();
        let (read, write) = socket.into_split();
        let (event, _inbound) = control.spawn_event(read, write, None, Arc::new(|_, _| {}));
        let shutdown = crate::shutdown::EngineShutdown::new();
        let id = 598;
        crate::wifi_iap2::tests::bind_handoff_session(&control.iap_ingress(), id);
        let link = PairingLink::capture(id).unwrap();
        feedback(id, true);
        reach_handoff_barrier(id);
        let writer = control.hold_writer_for_test().await;
        let mut handoff = Box::pin(nbt_handoff_when_ready(link, &control, &event, &shutdown,
            "synthetic", Arc::new(Notify::new())));
        assert!(tokio::time::timeout(Duration::from_millis(30), &mut handoff).await.is_err());
        restart_ready_link(id);
        drop(writer);
        tokio::time::timeout(Duration::from_secs(1), handoff).await.unwrap();
        set_handoff_session(0);
        assert!(tokio::time::timeout(Duration::from_millis(30), peer.read(&mut [0])).await.is_err());
        assert!(control.session_is_live());
    }

    #[tokio::test]
    async fn mgu_handoff_never_writes_after_its_session_becomes_stale_while_queued() {
        #[derive(Debug)]
        enum Retire { Shutdown, Control, Event, Iap }
        for retire in [Retire::Shutdown, Retire::Control, Retire::Event, Retire::Iap] {
            let (control, mut peer) = pair().await;
            let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let (_event_peer, _) = listener.accept().await.unwrap();
            let (read, write) = socket.into_split();
            let (event, _inbound) = control.spawn_event(read, write, None, Arc::new(|_, _| {}));
            let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
            let iap_live = Arc::new(Mutex::new(true));
            let current_event = event.clone();
            let current_iap = iap_live.clone();
            let writer = control.hold_writer_for_test().await;
            let mut tasks = Vec::new();
            let mut startup = Box::pin(start_mgu_handoff(&mut tasks, control.clone(), "phone".into(),
                shutdown.clone(), move |write| {
                    current_event.while_event_open(|| (*current_iap.lock()).then(write)).flatten()
                }));
            assert!(tokio::time::timeout(Duration::from_millis(30), &mut startup).await.is_err());
            match retire {
                Retire::Shutdown => shutdown.request(false),
                Retire::Control => control.record_feedback_failure(),
                Retire::Event => event.close(),
                Retire::Iap => *iap_live.lock() = false,
            }
            drop(writer);
            assert!(startup.await.is_err(), "handoff completed after {retire:?}");
            assert!(tokio::time::timeout(Duration::from_millis(30), peer.read(&mut [0])).await.is_err(),
                "control received data or closed after {retire:?}");
            tasks.pop().unwrap().await.unwrap();
        }
    }
    #[tokio::test]
    async fn m2pro_first_frame_cannot_trigger_after_shutdown_or_rtsp_end() {
        for stop_engine in [false, true] {
            let (control, _peer) = pair().await;
            let shutdown = crate::shutdown::EngineShutdown::new();
            let (written, mut first_frame) = watch::channel(None);
            written.send_replace(Some(GrantedTransport { revision: 1, connection_id: 2 }));
            if stop_engine { shutdown.request(false); } else { control.record_feedback_failure(); }
            assert!(wait_for_main_frame(&control, &shutdown, &mut first_frame).await.is_none());
        }
    }
    #[tokio::test]
    async fn m2pro_handoff_never_writes_after_rtsp_end() {
        let (control, mut peer) = pair().await;
        let writer = control.hold_writer_for_test().await;
        let next = control.clone();
        let (waiting, started) = tokio::sync::oneshot::channel();
        let request = tokio::spawn(async move {
            let _ = waiting.send(());
            request_m2pro_handoff(&next, "current-phone",
                &|write| next.while_session_live(write), None).await
        });
        started.await.unwrap();
        tokio::task::yield_now().await;
        assert!(!request.is_finished());
        control.record_feedback_failure();
        drop(writer);
        assert!(!request.await.unwrap());
        assert!(tokio::time::timeout(Duration::from_millis(40), peer.read(&mut [0])).await.is_err());
    }
    #[test]
    fn m2pro_direct_handoff_is_scoped_to_verified_locked_m2pro() {
        let locked = crate::modes::Modes::from_info(&Value::dict(vec![("modes", Value::dict(vec![
            ("resources", Value::array(vec![Value::dict(vec![
                ("resourceID", Value::int(1)), ("transferType", Value::int(1)),
                ("takeConstraint", Value::int(1000)), ("borrowConstraint", Value::int(1000)),
            ])])),
        ]))]), false, true);
        assert!(locked.m2pro_locked_initial_screen());
        assert!(m2pro_direct_handoff_allowed(true, true, &locked));
        assert!(!m2pro_direct_handoff_allowed(false, true, &locked));
        assert!(!m2pro_direct_handoff_allowed(true, false, &locked));

        let takeable = crate::modes::Modes::from_info(&Value::dict(vec![("modes", Value::dict(vec![
            ("resources", Value::array(vec![Value::dict(vec![
                ("resourceID", Value::int(1)), ("transferType", Value::int(1)),
                ("takeConstraint", Value::int(100)), ("borrowConstraint", Value::int(1000)),
            ])])),
        ]))]), false, true);
        assert!(!takeable.m2pro_locked_initial_screen());
        assert!(!m2pro_direct_handoff_allowed(true, true, &takeable));

        let phone_owned = crate::modes::Modes::initial();
        assert!(!phone_owned.m2pro_locked_initial_screen());
        assert!(!m2pro_direct_handoff_allowed(true, true, &phone_owned));
    }
    #[tokio::test]
    async fn m2pro_direct_handoff_writes_once_without_waiting_for_reply_and_withdraws_if_stale() {
        for status in [200u16, 503] {
            let (control, mut peer) = pair().await;
            let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
            let mut tasks = Vec::new();
            let startup = tokio::time::timeout(
                Duration::from_secs(1),
                start_m2pro_direct_handoff(&mut tasks, control.clone(), "m2pro-phone".into(), shutdown, |write| Some(write())),
            ).await.expect("direct handoff must return once flushed, before receiver replies");
            assert!(startup.is_ok(), "{startup:?}");
            let request = read_request(&mut peer).await;
            assert_eq!(request.first_line, "POST /command RTSP/1.0");
            let body = bplist::parse(&request.body).unwrap();
            assert_eq!(body.get("type").and_then(Value::as_str), Some("disableBluetooth"));
            assert_eq!(body.get("params").unwrap().get("deviceID").and_then(Value::as_str), Some("m2pro-phone"));
            let reply_wire = format!("RTSP/1.0 {status} Result\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n", request.cseq().unwrap());
            peer.write_all(reply_wire.as_bytes()).await.unwrap();
            tokio::time::timeout(Duration::from_secs(1), tasks.pop().unwrap()).await.unwrap().unwrap();
            assert!(tokio::time::timeout(Duration::from_millis(50), peer.read(&mut [0])).await.is_err(),
                "rejected or accepted direct disableBluetooth must never resend");
        }

        #[derive(Debug)]
        enum Retire { Shutdown, Control, Event, Iap }
        for retire in [Retire::Shutdown, Retire::Control, Retire::Event, Retire::Iap] {
            let (control, mut peer) = pair().await;
            let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let (_event_peer, _) = listener.accept().await.unwrap();
            let (read, write) = socket.into_split();
            let (event, _inbound) = control.spawn_event(read, write, None, Arc::new(|_, _| {}));
            let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
            let iap_live = Arc::new(Mutex::new(true));
            let current_event = event.clone();
            let current_iap = iap_live.clone();
            let writer = control.hold_writer_for_test().await;
            let mut tasks = Vec::new();
            let mut startup = Box::pin(start_m2pro_direct_handoff(&mut tasks, control.clone(), "m2pro-phone".into(),
                shutdown.clone(), move |write| {
                    current_event.while_event_open(|| (*current_iap.lock()).then(write)).flatten()
                }));
            assert!(tokio::time::timeout(Duration::from_millis(30), &mut startup).await.is_err());
            match retire {
                Retire::Shutdown => shutdown.request(false),
                Retire::Control => control.record_feedback_failure(),
                Retire::Event => event.close(),
                Retire::Iap => *iap_live.lock() = false,
            }
            drop(writer);
            assert!(startup.await.is_err(), "direct handoff completed after {retire:?}");
            assert!(tokio::time::timeout(Duration::from_millis(30), peer.read(&mut [0])).await.is_err(),
                "control received data after {retire:?}");
            tasks.pop().unwrap().await.unwrap();
        }
    }
    #[test]
    fn m2pro_wifi_reconnect_requires_the_same_airplay_identity_and_saved_key() {
        use crate::crypto::Ed25519KeyPair;
        use crate::pairing::ReceiverProof;

        let receiver = Ed25519KeyPair::generate();
        let other = Ed25519KeyPair::generate();
        let signed = b"current pair-verify transcript".to_vec();
        let proof = |id: &[u8], signer: &Ed25519KeyPair| {
            ReceiverProof::new(id.to_vec(), signed.clone(), signer.sign(&signed).to_vec())
        };
        let pin = Ok(Some(M2ProPin { identifier: b"one".to_vec(), public_key: Some(receiver.public) }));
        assert!(m2pro_endpoint_matches(&proof(b"one", &receiver), &pin, false, None));
        assert!(!m2pro_endpoint_matches(&proof(b"two", &receiver), &pin, false, None));
        assert!(!m2pro_endpoint_matches(&proof(b"one", &other), &pin, true, None));
        assert!(!m2pro_endpoint_matches(&proof(b"one", &receiver), &Ok(None), false, None));
        assert!(m2pro_endpoint_matches(&proof(b"one", &receiver), &Ok(None), true, Some(&receiver.public)));
        assert!(!m2pro_endpoint_matches(&proof(b"one", &other), &Ok(None), true, Some(&receiver.public)));
    }
    #[tokio::test]
    async fn silent_handoff_is_bounded_and_inflight_request_can_be_cancelled() {
        for cancel in [true,false] {
            let (control,mut peer)=pair().await; let stop=Arc::new(Notify::new()); let signal=stop.clone();
            let server=crate::callback_context::spawn(async move {
                let _=read_request(&mut peer).await;
                if cancel {signal.notify_one();}
                tokio::time::sleep(Duration::from_millis(3300)).await;
            });
            let started=std::time::Instant::now();
            let reply=tokio::time::timeout(Duration::from_millis(3200),request_bluetooth_handoff(&control,"test",||true,stop)).await.unwrap();
            if cancel {assert!(reply.is_none());assert!(started.elapsed()<Duration::from_secs(1));}
            else {assert!(reply.unwrap().is_err());}
            server.abort();
        }
    }
    #[tokio::test]
    async fn late_handoff_reply_cannot_confirm_replaced_session() {
        use std::sync::atomic::{AtomicBool,Ordering};
        let (control,mut peer)=pair().await; let current=Arc::new(AtomicBool::new(true)); let flag=current.clone();
        let server=crate::callback_context::spawn(async move {
            let msg=read_request(&mut peer).await; flag.store(false,Ordering::SeqCst);
            peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n",msg.headers.get("cseq").unwrap()).as_bytes()).await.unwrap();
        });
        assert!(request_bluetooth_handoff(&control,"test",||current.load(Ordering::SeqCst),Arc::new(Notify::new())).await.is_none());
        server.await.unwrap();
    }
    #[tokio::test]
    async fn malformed_accepted_session_still_gets_global_cleanup_before_original_error_returns() {
        let (control,mut peer)=pair().await;
        let c=control.clone();
        let task=crate::callback_context::spawn(async move {
            let mut cleanup=crate::negotiation_cleanup::NegotiationCleanup::new(c.clone(),true);
            let result=setup_and_read_info(&c,"phone","name",1234,true,Value::dict(vec![]),false,true,false,false,false,true,Some(&mut cleanup),None, None, SessionOptions::default()).await;
            cleanup.finish().await;result
        });
        let setup=read_request(&mut peer).await;assert!(setup.first_line.starts_with("SETUP "));
        peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: 3\r\n\r\nbad",setup.cseq().unwrap()).as_bytes()).await.unwrap();
        let exit=read_request(&mut peer).await;assert_eq!(exit.first_line,"TEARDOWN / RTSP/1.0");assert!(exit.body.is_empty());
        peer.write_all(format!("RTSP/1.0 500 Failed\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n",exit.cseq().unwrap()).as_bytes()).await.unwrap();
        let error=task.await.unwrap().unwrap_err();assert!(error.contains("SETUP 应答解析失败"));assert!(control.is_closed());
    }
    #[tokio::test]
    async fn audi_mib3_exit_clears_navigation_on_wire_before_ordered_teardown() {
        let (control, mut peer) = pair().await;
        control.set_session_uri(crate::rtsp_uri::SessionUri::new("127.0.0.1", 42).unwrap()).unwrap();
        let mut modes = crate::modes::Modes::initial();
        let queued = modes.declaration();
        let (claim, lease) = modes.navigation_begin().unwrap();
        assert!(modes.commit_aux(&claim));
        let modes = Arc::new(Mutex::new(modes));
        control.bind_modes(modes.clone());
        let task = crate::callback_context::spawn(async move {
            // A normal queued snapshot must still pick up the live navigation owner.
            control.request("POST", "/command", &queued, "application/x-apple-binary-plist",
                &[], Duration::from_secs(1)).await.unwrap();
            release_resources_before_teardown(&control).await;
            let streams = [110, 100].map(|kind| Value::dict(vec![("type", Value::int(kind))]));
            finish_session(&control, &streams, true).await;
        });
        for expected_navigation in [1, 0] {
            let request = read_request(&mut peer).await;
            assert_eq!(request.first_line, "POST /command RTSP/1.0");
            let command = bplist::parse(&request.body).unwrap();
            assert_eq!(command.get("type").and_then(Value::as_str), Some("modesChanged"));
            let params = command.get("params").unwrap();
            let apps = params.get("appStates").unwrap().as_array().unwrap();
            let navigation = apps.iter().find(|a| a.get("appStateID").and_then(Value::as_int) == Some(3)).unwrap();
            assert_eq!(navigation.get("entity").and_then(Value::as_int), Some(expected_navigation));
            if expected_navigation == 0 {
                assert_eq!(crate::resource_trace::audi_release_summary(&request.body),
                    "screen_entity=2 audio_entity=2 navigation_entity=0");
                let resources = params.get("resources").unwrap().as_array().unwrap();
                for id in [1, 2] {
                    let row = resources.iter().find(|r| r.get("resourceID").and_then(Value::as_int) == Some(id)).unwrap();
                    assert_eq!(row.get("entity").and_then(Value::as_int), Some(2));
                    assert_eq!(row.get("permanentEntity").and_then(Value::as_int), Some(2));
                }
            }
            write_pcm_media_test_reply(&mut peer, &request, Value::dict(vec![])).await;
        }
        for kind in [Some(100), Some(110), None] {
            let request = read_request(&mut peer).await;
            assert_eq!(request.first_line, "TEARDOWN rtsp://127.0.0.1/42 RTSP/1.0");
            if let Some(kind) = kind {
                let body = bplist::parse(&request.body).unwrap();
                assert_eq!(body.get("streams").unwrap().as_array().unwrap()[0].get("type").and_then(Value::as_int), Some(kind));
            } else {
                assert!(request.body.is_empty());
            }
            write_pcm_media_test_reply(&mut peer, &request, Value::dict(vec![])).await;
        }
        task.await.unwrap();
        assert!(lease.valid(&modes.lock()), "closing the projection must not end the phone route");
    }

    #[tokio::test]
    async fn manual_pause_releases_audio_then_screen_then_the_session_on_its_own_uri() {
        let (control, mut peer) = pair().await;
        control.set_session_uri(crate::rtsp_uri::SessionUri::new("127.0.0.1", 42).unwrap()).unwrap();
        let screen = Value::dict(vec![("type", Value::int(110)), ("uuid", Value::str("main"))]);
        let audio = Value::dict(vec![("type", Value::int(100))]);
        let body = vec![screen.clone(), audio.clone()];
        let task = crate::callback_context::spawn(async move { finish_session(&control, &body, true).await });
        for (index, stream) in [Some(audio), Some(screen), None].into_iter().enumerate() {
            let request = read_request(&mut peer).await;
            assert_eq!(request.first_line, "TEARDOWN rtsp://127.0.0.1/42 RTSP/1.0");
            assert_eq!(request.cseq().unwrap() as usize, index + 1);
            if let Some(stream) = stream {
                let body = bplist::parse(&request.body).unwrap();
                assert_eq!(body.get("streams"), Some(&Value::array(vec![stream])));
            } else {
                assert!(request.body.is_empty());
                assert!(!request.headers.contains_key("content-type"));
                assert!(tokio::time::timeout(Duration::from_millis(30), peer.read(&mut [0])).await.is_err());
            }
            // A receiver may have already retired its audio stream.
            let status = if index == 0 { 455 } else { 200 };
            peer.write_all(format!("RTSP/1.0 {status} Result\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n",
                request.cseq().unwrap()).as_bytes()).await.unwrap();
        }
        task.await.unwrap();
        assert_eq!(peer.read(&mut [0]).await.unwrap(), 0);
    }
    #[tokio::test]
    async fn scoped_media_teardown_retries_only_the_confirmed_pcm_id() {
        let (control, mut peer) = pair().await;
        let data = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let port = data.local_addr().unwrap().port();
        let session = control.clone();
        let task = tokio::spawn(async move {
            let factory: Arc<dyn SocketProvider> = Arc::new(super::display_size_tests::LocalSockets);
            let params = buffered_profile_params_for_test();
            let out = negotiate_audio(&session, &factory, Some(&[7;32]), &params, false, &Value::dict(vec![]), AudioCodec::Pcm).await.unwrap();
            drop(out);
            assert!(retire_realtime_pcm(&session).await.is_err());
            retire_realtime_pcm(&session).await.unwrap();
        });
        let setup = read_request(&mut peer).await;
        let request = bplist::parse(&setup.body).unwrap();
        let id = request.get("streams").unwrap().as_array().unwrap()[0].get("streamConnectionID").unwrap().as_int().unwrap();
        let row = |id| Value::dict(vec![("type", Value::int(100)), ("streamConnectionID", Value::int(id))]);
        let rows = |entries| Value::dict(vec![("streams", Value::array(entries))]);
        let mut accepted = row(id);
        let Value::Dict(fields) = &mut accepted else { unreachable!() };
        fields.push((Value::str("dataPort"), Value::int(port.into())));
        write_pcm_media_test_reply(&mut peer, &setup, rows(vec![row(id ^ 1), accepted])).await;
        for echoed in [id ^ 1, id] {
            let request = read_request(&mut peer).await;
            assert!(request.first_line.starts_with("TEARDOWN "));
            assert_eq!(bplist::parse(&request.body).unwrap(), rows(vec![row(id)]));
            write_pcm_media_test_reply(&mut peer, &request, rows(vec![row(echoed)])).await;
        }
        task.await.unwrap();
        assert!(!control.realtime_pcm_cleanup_pending.load(std::sync::atomic::Ordering::Acquire));
    }

    #[tokio::test]
    async fn pcm_media_rejects_invalid_stream_echo_and_waits_for_type100_cleanup() {
        for (status, id_offset) in [(-6727, 0), (0, 1)] {
            let (control, mut peer) = pair().await;
            let data = UdpSocket::bind("127.0.0.1:0").await.unwrap();
            let port = data.local_addr().unwrap().port();
            let factory: Arc<dyn SocketProvider> = Arc::new(super::display_size_tests::LocalSockets);
            let params = buffered_profile_params_for_test();
            let session = control.clone();
            let setup = tokio::spawn(async move {
                let info = Value::dict(vec![]);
                assert!(negotiate_audio(&session, &factory, Some(&[7;32]), &params, false, &info, AudioCodec::Pcm).await.is_none());
                assert!(negotiate_audio(&session, &factory, Some(&[7;32]), &params, false, &info, AudioCodec::Pcm441).await.is_none());
                negotiate_audio(&session, &factory, Some(&[7;32]), &params, false, &info, AudioCodec::Pcm441).await
            });
            let request = read_request(&mut peer).await;
            assert!(request.first_line.starts_with("SETUP "));
            let body = bplist::parse(&request.body).unwrap();
            let id = body.get("streams").unwrap().as_array().unwrap()[0].get("streamConnectionID").unwrap().as_int().unwrap();
            let response = |kind, status, id: Option<i64>| {
                let mut stream = vec![("type", Value::int(kind)), ("status", Value::int(status)), ("dataPort", Value::int(i64::from(port)))];
                if let Some(id) = id { stream.push(("streamConnectionID", Value::int(id))); }
                Value::dict(vec![("streams", Value::array(vec![Value::dict(stream)]))])
            };
            write_pcm_media_test_reply(&mut peer, &request, response(100, status, Some(id.wrapping_add(id_offset)))).await;
            // A SETUP-shaped reply cannot confirm TEARDOWN, even with its CSeq.
            for body in [response(102, 0, None), response(100, 0, None), Value::dict(vec![])] {
                let request = read_request(&mut peer).await;
                assert!(request.first_line.starts_with("TEARDOWN "));
                let teardown = bplist::parse(&request.body).unwrap();
                assert_eq!(teardown.get("streams").unwrap().as_array().unwrap()[0].get("type").and_then(Value::as_int), Some(100));
                assert!(tokio::time::timeout(Duration::from_millis(30), peer.read(&mut [0])).await.is_err());
                write_pcm_media_test_reply(&mut peer, &request, body).await;
            }
            let request = read_request(&mut peer).await;
            assert!(request.first_line.starts_with("SETUP "));
            write_pcm_media_test_reply(&mut peer, &request, response(100, 0, None)).await;
            assert_eq!(setup.await.unwrap().unwrap().sample_rate(), 44_100);
        }
    }

    #[tokio::test]
    async fn pcm_media_cancel_after_setup_write_retires_type100_before_session_close() {
        let (control, mut peer) = pair().await;
        let factory: Arc<dyn SocketProvider> = Arc::new(super::display_size_tests::LocalSockets);
        let params = buffered_profile_params_for_test();
        let channel = control.clone();
        let task = tokio::spawn(async move {
            negotiate_audio(&channel, &factory, Some(&[7;32]), &params, false,
                &Value::dict(vec![]), AudioCodec::Pcm).await
        });
        let setup = read_request(&mut peer).await;
        assert!(setup.first_line.starts_with("SETUP "));
        task.abort();
        assert!(task.await.err().unwrap().is_cancelled());
        let cleanup = tokio::spawn(async move { finish_session(&control, &[], true).await });
        let stream_end = read_request(&mut peer).await;
        let streams = bplist::parse(&stream_end.body).unwrap();
        assert_eq!(streams.get("streams").unwrap().as_array().unwrap()[0].get("type").and_then(Value::as_int), Some(100));
        // The cancelled SETUP can still reply while the scoped teardown is pending.
        write_pcm_media_test_reply(&mut peer, &setup, Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(100)), ("dataPort", Value::int(7010)),
        ])]))])).await;
        assert!(tokio::time::timeout(Duration::from_millis(40), peer.read(&mut [0])).await.is_err());
        write_pcm_media_test_reply(&mut peer, &stream_end, Value::dict(vec![])).await;
        let session_end = read_request(&mut peer).await;
        assert!(session_end.first_line.starts_with("TEARDOWN "));
        assert!(session_end.body.is_empty());
        write_pcm_media_test_reply(&mut peer, &session_end, Value::dict(vec![])).await;
        cleanup.await.unwrap();
    }

    #[tokio::test]
    async fn pcm_media_setup_timeout_requires_cleanup_before_switching_formats() {
        let (control, mut peer) = pair().await;
        let factory: Arc<dyn SocketProvider> = Arc::new(super::display_size_tests::LocalSockets);
        let params = buffered_profile_params_for_test();
        let task = tokio::spawn(async move {
            let info = Value::dict(vec![]);
            assert!(negotiate_audio(&control, &factory, Some(&[7;32]), &params, false, &info, AudioCodec::Pcm).await.is_none());
            assert!(negotiate_audio(&control, &factory, Some(&[7;32]), &params, false, &info, AudioCodec::Pcm441).await.is_none());
        });
        let old = read_request(&mut peer).await;
        assert!(old.first_line.starts_with("SETUP "));
        let cleanup = read_request_with_timeout(&mut peer, Duration::from_secs(10)).await;
        assert!(cleanup.first_line.starts_with("TEARDOWN "));
        // The old SETUP can still reply, without acknowledging the new TEARDOWN.
        write_pcm_media_test_reply(&mut peer, &old, Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(100)), ("dataPort", Value::int(7010)),
        ])]))])).await;
        assert!(tokio::time::timeout(Duration::from_millis(30), peer.read(&mut [0])).await.is_err());
        write_pcm_media_test_reply(&mut peer, &cleanup, Value::dict(vec![])).await;
        let next = read_request(&mut peer).await;
        assert!(next.first_line.starts_with("SETUP "));
        peer.write_all(format!("RTSP/1.0 461 Unsupported\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n", next.cseq().unwrap()).as_bytes()).await.unwrap();
        let retry = read_request(&mut peer).await;
        assert!(retry.first_line.starts_with("SETUP "));
        peer.write_all(format!("RTSP/1.0 500 Error\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n", retry.cseq().unwrap()).as_bytes()).await.unwrap();
        let cleanup = read_request(&mut peer).await;
        assert!(cleanup.first_line.starts_with("TEARDOWN "));
        write_pcm_media_test_reply(&mut peer, &cleanup, Value::dict(vec![])).await;
        task.await.unwrap();
    }

    async fn write_pcm_media_test_reply(peer: &mut TcpStream, request: &crate::rtsp::RtspMessage, body: Value) {
        let bytes = bplist::encode(&body);
        let mut wire = format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n", request.cseq().unwrap(), bytes.len()).into_bytes();
        wire.extend_from_slice(&bytes);
        peer.write_all(&wire).await.unwrap();
    }

    #[tokio::test]
    async fn receiver_compat_rejected_session_setup_does_not_request_info() {
        let (control, mut peer) = pair().await;
        let server = tokio::spawn(async move {
            let request = read_request(&mut peer).await;
            assert!(request.first_line.starts_with("SETUP /setup "));
            write_pcm_media_test_reply(&mut peer, &request, Value::dict(vec![("status", Value::real(-6722.0))])).await;
            let mut next = [0u8; 1024];
            if let Ok(Ok(count)) = tokio::time::timeout(Duration::from_millis(500), peer.read(&mut next)).await {
                assert_eq!(count, 0, "unexpected request after rejection");
            }
        });
        let result = setup_and_read_info(&control, "phone", "name", 1234, true, Value::dict(vec![]),
            false, false, false, false, false, false, None, None, None, SessionOptions::default()).await;
        drop(control);
        server.await.unwrap();
        assert!(result.err().is_some_and(|error| error.contains("-6722")));
    }

    #[tokio::test]
    async fn media_latency_on_wire_is_scoped_to_the_stream_and_control_connection() {
        let (old_control, _old_peer) = pair().await;
        let data = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let port = data.local_addr().unwrap().port();
        let factory: Arc<dyn SocketProvider> = Arc::new(super::display_size_tests::LocalSockets);
        let declaration = |pcm48_us, pcm441_us| Value::dict(vec![("audioLatencies", Value::array(
            [(48_000, pcm48_us), (44_100, pcm441_us)].into_iter().map(|(rate, latency)| Value::dict(vec![
                ("type", Value::int(100)), ("audioType", Value::str("media")), ("sr", Value::int(rate)),
                ("outputLatencyMicros", Value::int(latency)),
            ])).collect(),
        ))]);
        for (fresh, retained_connection, expected) in [
            (false, true, [72, 84]), (false, false, [200, 200]), (true, false, [200, 135]),
        ] {
            let (control, mut peer) = pair().await;
            let early_connection = if retained_connection { control.trace_id() } else { old_control.trace_id() };
            let early = declaration(72_000, 84_000);
            let fresh_info = if fresh { declaration(0, 135_000) } else { Value::dict(vec![]) };
            let server = tokio::spawn(async move {
                let request = read_request(&mut peer).await;
                assert!(request.first_line.starts_with("SETUP /setup "));
                write_pcm_media_test_reply(&mut peer, &request, Value::dict(vec![])).await;
                let request = read_request(&mut peer).await;
                assert!(request.first_line.starts_with("GET /info "));
                write_pcm_media_test_reply(&mut peer, &request, fresh_info).await;
                if !fresh {
                    let retry = read_request_with_timeout(&mut peer, Duration::from_secs(3)).await;
                    assert!(retry.first_line.starts_with("GET /info "));
                    assert_eq!(retry.body, request.body);
                    write_pcm_media_test_reply(&mut peer, &retry, Value::dict(vec![])).await;
                }
                for (index, (codec, latency)) in [AudioCodec::Pcm, AudioCodec::Pcm441].into_iter().zip(expected).enumerate() {
                    if index > 0 {
                        let request = read_request(&mut peer).await;
                        assert!(request.first_line.starts_with("TEARDOWN "));
                        write_pcm_media_test_reply(&mut peer, &request, Value::dict(vec![])).await;
                    }
                    let request = read_request(&mut peer).await;
                    assert!(request.first_line.starts_with("SETUP rtsp://"));
                    let body = bplist::parse(&request.body).unwrap();
                    let stream = &body.get("streams").unwrap().as_array().unwrap()[0];
                    assert_eq!(stream.get("audioFormat").and_then(Value::as_int), Some(codec.format()));
                    assert_eq!(stream.get("audioLatencyMs").and_then(Value::as_int), Some(latency));
                    let mut fields = vec![("type", Value::int(100)), ("dataPort", Value::int(i64::from(port)))];
                    let mut rows = vec![];
                    if index > 0 {
                        let id = stream.get("streamConnectionID").and_then(Value::as_int).unwrap();
                        rows.push(Value::dict(vec![("type", Value::int(100)), ("streamConnectionID", Value::int(id ^ 2)), ("status", Value::int(1))]));
                        fields.push(("streamConnectionID", Value::int(id)));
                    }
                    rows.push(Value::dict(fields));
                    write_pcm_media_test_reply(&mut peer, &request, Value::dict(vec![("streams", Value::array(rows))])).await;
                }
            });
            let (_, info, _, _) = setup_and_read_info(&control, "phone", "name", 1234, true, early.clone(),
                false, false, false, false, false, false, None, None, None, SessionOptions::default()).await.unwrap();
            info.bind_main_media_latency_source(&control, early_connection);
            if !fresh { assert_eq!(info.value, early); }
            let params = buffered_profile_params_for_test();
            for codec in [AudioCodec::Pcm, AudioCodec::Pcm441] {
                let output = negotiate_audio(&control, &factory, Some(&[7; 32]), &params, false, &info.value, codec).await.unwrap();
                assert_eq!(output.sample_rate(), codec.rate());
                drop(output);
                if codec == AudioCodec::Pcm { retire_realtime_pcm(&control).await.unwrap(); }
            }
            server.await.unwrap();
        }
    }

    #[tokio::test]
    async fn shutdown_retries_pending_type102_cleanup_with_type_validation() {
        let (control, mut peer) = pair().await;
        control.realtime_aac_cleanup_pending.store(true, std::sync::atomic::Ordering::Release);
        let shutdown = control.clone();
        let task = crate::callback_context::spawn(async move { finish_session(&shutdown, &[], true).await });
        let request = read_request(&mut peer).await;
        let body = bplist::parse(&request.body).unwrap();
        let stream = &body.get("streams").unwrap().as_array().unwrap()[0];
        assert_eq!(stream.get("type").and_then(Value::as_int), Some(102));
        assert!(stream.get("streamConnectionID").is_none());
        let response = format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n", request.cseq().unwrap());
        peer.write_all(response.as_bytes()).await.unwrap();
        let end = read_request(&mut peer).await;
        assert!(end.body.is_empty());
        assert!(!control.realtime_aac_cleanup_pending.load(std::sync::atomic::Ordering::Acquire));
        let response = format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n", end.cseq().unwrap());
        peer.write_all(response.as_bytes()).await.unwrap();
        task.await.unwrap();
    }

    #[tokio::test]
    async fn unanswered_stream_release_still_leaves_time_to_end_session() {
        let (control, mut peer) = pair().await;
        let audio = Value::dict(vec![("type", Value::int(100))]);
        let task = crate::callback_context::spawn(async move { finish_session(&control, &[audio], true).await });
        let stream = read_request(&mut peer).await;
        assert!(!stream.body.is_empty());
        let session = read_request(&mut peer).await;
        assert_eq!(session.first_line, stream.first_line);
        assert!(session.body.is_empty());
        // A late stream reply must not complete the final session transaction.
        peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\n\r\n", stream.cseq().unwrap()).as_bytes()).await.unwrap();
        assert!(tokio::time::timeout(Duration::from_millis(30), peer.read(&mut [0])).await.is_err());
        drop(peer);
        tokio::time::timeout(Duration::from_secs(1), task).await.unwrap().unwrap();
    }
    #[tokio::test]
    async fn silent_receiver_cannot_block_stop() {
        let (control, mut peer) = pair().await;
        tokio::time::timeout(Duration::from_secs(2), finish_session(&control, &[], true)).await.unwrap();
        let mut bytes = Vec::new();
        tokio::time::timeout(Duration::from_millis(500), peer.read_to_end(&mut bytes)).await.unwrap().unwrap();
        assert!(bytes.starts_with(b"TEARDOWN"));
    }
    #[tokio::test]
    async fn manual_exit_keeps_control_open_for_a_delayed_session_reply() {
        let (control, mut peer) = pair().await;
        let task = tokio::spawn(async move { finish_session(&control, &[], true).await });
        let exit = read_request(&mut peer).await;
        assert!(exit.body.is_empty());

        assert!(tokio::time::timeout(Duration::from_secs(1), peer.read(&mut [0])).await.is_err(),
            "control must remain open while waiting for the receiver's session reply");
        peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n",
            exit.cseq().unwrap()).as_bytes()).await.unwrap();
        tokio::time::timeout(Duration::from_millis(400), task).await.unwrap().unwrap();
        assert_eq!(peer.read(&mut [0]).await.unwrap(), 0);
    }
    #[tokio::test]
    async fn forced_stop_closes_without_sending_protocol_messages() {
        let (control, mut peer) = pair().await;
        finish_session(&control, &[], false).await;
        let mut buf = [0; 1];
        assert_eq!(tokio::time::timeout(Duration::from_millis(500), peer.read(&mut buf)).await.unwrap().unwrap(), 0);
    }
}

/// Receiver declarations only: outgoing SETUP is never evidence of supported codecs.
fn audio_capability_lines(info: &Value) -> Vec<String> {
    let model = info.get("model").and_then(Value::as_str).unwrap_or("unknown");
    let Some(formats) = info.get("audioFormats").and_then(Value::as_array).filter(|f| !f.is_empty()) else {
        return vec![format!("AUDIO-CAPS: receiver={model} audioFormats absent/empty; AAC/PCM support unknown")];
    };
    let mut lines = vec![format!("AUDIO-CAPS: receiver={model} declared_formats={}", formats.len())];
    for (index, f) in formats.iter().take(64).enumerate() {
        let output = f.get("audioOutputFormats").and_then(Value::as_int);
        let input = f.get("audioInputFormats").and_then(Value::as_int);
        let bits = |v: Option<i64>| v.map(|n| format!("0x{n:x}")).unwrap_or_else(|| "unknown".into());
        let flag = |bit| output.filter(|&n| n >= 0).map(|n| (n & bit != 0).to_string()).unwrap_or_else(|| "unknown".into());
        lines.push(format!("AUDIO-CAPS: [{index}] type={:?} audioType={} output={} input={} mediaOutputFlags: PCM44={} PCM48={} AAC44={} AAC48={}",
            f.get("type").and_then(Value::as_int), f.get("audioType").and_then(Value::as_str).unwrap_or("unknown"),
            bits(output), bits(input), flag(1 << 11), flag(1 << 15), flag(1 << 22), flag(1 << 23)));
    }
    lines
}

/// Scope the receiver's alternate enum encodings to /info.displays. Stream
/// acknowledgements and other protocol fields still require their original types.
pub(crate) fn display_kind(display: &Value) -> Option<i64> {
    let mut fields = display.as_dict()?.iter().filter(|(key, _)| key.as_str() == Some("type"));
    let (_, value) = fields.next()?;
    if fields.next().is_some() { return None; }
    let kind = match value {
        Value::Int(n) => u32::try_from(*n).ok()?,
        Value::String(s) => s.trim().parse::<u32>().ok()?,
        Value::Real(n) if (0.0..=f64::from(u32::MAX)).contains(n) && n.fract() == 0.0 => *n as u32,
        _ => return None,
    };
    Some(i64::from(kind))
}

pub(crate) const DISPLAY_UUID_KEYS: [&str; 3] = ["uuid", "UUID", "displayUUID"];

/// A truly missing identifier permits the legacy main screen fallback. An
/// invalid or conflicting declaration must never be replaced by a guessed UUID.
fn declared_display_uuid(display: &Value) -> Result<Option<String>, ()> {
    let fields = display.as_dict().ok_or(())?;
    let mut id: Option<String> = None;
    for name in DISPLAY_UUID_KEYS {
        for (_, value) in fields.iter().filter(|(key, _)| key.as_str() == Some(name)) {
            let candidate = uuid_text(Some(value)).filter(|s| !s.trim().is_empty()).ok_or(())?;
            if let Some(previous) = &id {
                if !crate::receiver_ui::same_uuid(previous, &candidate) { return Err(()); }
            } else {
                id = Some(candidate);
            }
        }
    }
    Ok(id)
}

pub(crate) fn display_uuid(display: &Value) -> Option<String> {
    declared_display_uuid(display).ok().flatten()
}

/// Match the explicit main screen before considering the legacy type=0/unspecified form.
fn select_id9_display(info: &Value, bmw_id9: bool) -> Option<&Value> {
    let displays = info.get("displays")?.as_array()?;
    let dual_panel = bmw_id9 && displays.iter().any(crate::cluster_screen::id9_auxiliary_layout);
    let valid = |d: &&Value| {
        let (w,h) = read_display_size(d);
        if !(2..=16384).contains(&w) || !(2..=16384).contains(&h) { return false; }
        let Some(id) = display_uuid(d) else { return false; };
        if !bmw_id9 { return true; }
        // Both /info reads can precede instrument selection. A mislabelled
        // IC/Stage cannot supply the main UUID, canvas or maxFPS. The CarKit
        // uid may disqualify a conflicting declaration, never authorize it.
        !crate::cluster_screen::mgu_reserved_panel(d, Some(id.trim())) &&
            !crate::cluster_screen::id9_auxiliary_layout(d) &&
            !crate::cluster_screen::mgu_reserved_panel(d, None) &&
            (!dual_panel || crate::cluster_screen::panel_aliases_match(d, &id))
    };
    for kind in [Some(110), Some(0), None] {
        if let Some(display) = displays.iter().filter(valid).find(|d| match kind {
            Some(kind) => display_kind(d) == Some(kind),
            None => d.get("type").is_none(),
        }) {
            return Some(display);
        }
    }
    None
}

fn id9_hid_ids(info: &Value, display_uuid: Option<&str>) -> Vec<Value> {
    use crate::consumer_hid::{device_lists, display_bindings, identity, MAX_HID_DEVICES};
    // Match the report decoder's identity across all aliases, but echo the
    // first on-wire ID. A foreign owner anywhere vetoes the entire device.
    let mut devices: Vec<(String, &Value, bool)> = Vec::new();
    for hid in device_lists(info).flatten() {
        let Some(id) = hid.get("uuid") else { continue; };
        if id.as_str().is_some_and(|s| s.len() > 128) { continue; }
        let Some(key) = identity(id).filter(|s| !s.is_empty()) else { continue; };
        let main_only = display_bindings(hid).all(|binding| uuid_text(Some(binding)).zip(display_uuid)
            .is_some_and(|(owner, main)| crate::receiver_ui::same_uuid(&owner, main)));
        if let Some((_, _, allowed)) = devices.iter_mut().find(|(seen, _, _)| seen == &key) {
            *allowed &= main_only;
        } else {
            devices.push((key, id, main_only));
        }
    }
    devices.into_iter().filter_map(|(_, id, allowed)| allowed.then_some(id)).take(MAX_HID_DEVICES).cloned().collect()
}

#[cfg(test)]
mod id9_tests {
    use super::*;
    fn display(id: &str, kind: i64, w: i64) -> Value {
        Value::dict(vec![("uuid",Value::str(id)),("type",Value::int(kind)),("widthPixels",Value::int(w)),("heightPixels",Value::int(960))])
    }
    #[test]
    fn nbt_tunnel_requires_a_verified_current_nbt_aacp_display_and_iap_channel() {
        let id = "e5f7a68d-7b0f-4305-984b-974f677a150b";
        let main = Some(id);
        let receiver = |make: &str, model: &str, displays: Vec<Value>| Value::dict(vec![
            ("manufacturer", Value::str(make)), ("model", Value::str(model)), ("displays", Value::array(displays))]);
        let screen = || display(id, 110, 1280);
        let nbt = receiver("BMW", "NBT", vec![screen()]);
        let features = Value::array(vec![Value::str("iAPChannel")]);
        let setup = Value::dict(vec![("enabledFeatures", features.clone())]);
        let enabled = |info: &Value| nbt_tunnel(info, main, true, true, &setup, false);
        assert!(!is_diplay_receiver(&nbt));
        assert!(enabled(&nbt));
        assert!(enabled(&receiver("BMW", "NBT", vec![display("cluster", 111, 960), screen()])));
        assert!(!enabled(&receiver("BMW", "MGU", vec![screen()])));
        assert!(!enabled(&receiver("Other", "NBT", vec![screen()])));
        for displays in [vec![], vec![display(id, 111, 1280)], vec![screen(), screen()],
            vec![screen(), display(id, 111, 960)], vec![screen(), display("other", 110, 1920)]] {
            assert!(!enabled(&receiver("BMW", "NBT", displays)));
        }
        assert!(!nbt_tunnel(&nbt, None, true, true, &setup, false));
        assert!(!nbt_tunnel(&nbt, Some(crate::cluster_screen::DIPLAY_MAIN_UUID), true, true, &setup, false));
        assert!(!nbt_tunnel(&nbt, main, false, true, &setup, false));
        assert!(!nbt_tunnel(&nbt, main, true, false, &setup, false));
        assert!(!nbt_tunnel(&nbt, main, true, true, &Value::Null, false));
        assert!(!nbt_tunnel(&nbt, main, true, true, &setup, true));
        let duplicate = Value::dict(vec![("enabledFeatures", features), ("enabledFeatures", Value::array(vec![]))]);
        assert!(!nbt_tunnel(&nbt, main, true, true, &duplicate, false));
        let ambiguous = Value::dict(vec![("manufacturer", Value::str("BMW")), ("model", Value::str("NBT")),
            ("displays", Value::array(vec![screen()])), ("pk", Value::Data(vec![1; 32])), ("pk", Value::Data(vec![2; 32]))]);
        assert!(!enabled(&ambiguous));
    }

    #[test]
    fn nbt_pin_recovery_keeps_bluetooth_even_without_a_tunnel_offer() {
        use crate::iap2_tunnel::Receiver::{Corsair, DiPlay, Nbt};
        let receiver = |make: &str, model: &str| Value::dict(vec![
            ("manufacturer", Value::str(make)), ("model", Value::str(model))]);
        let nbt = receiver("BMW", "NBT");
        assert!(defer_nbt_handoff(&nbt, None, true));
        assert!(!defer_nbt_handoff(&nbt, None, false));
        for recovering in [false, true] {
            assert!(defer_nbt_handoff(&nbt, Some(Nbt), recovering));
            for other in [Some(DiPlay), Some(Corsair)] {
                assert!(!defer_nbt_handoff(&nbt, other, recovering));
            }
        }
        let ambiguous = Value::dict(vec![("manufacturer", Value::str("BMW")),
            ("model", Value::str("NBT")), ("model", Value::str("MGU"))]);
        for other in [receiver("BMW", "MGU"), receiver("Other", "NBT"), ambiguous] {
            assert!(!defer_nbt_handoff(&other, None, true));
        }
    }

    #[test]
    fn nbt_optional_transport_skips_only_pending_pin_recovery() {
        use crate::iap2_tunnel::Receiver::{Corsair, DiPlay, Nbt};
        assert_eq!(session_tunnel(Some(Nbt), false), Some(Nbt));
        assert_eq!(session_tunnel(Some(Nbt), true), None);
        for other in [None, Some(DiPlay), Some(Corsair)] {
            assert_eq!(session_tunnel(other, true), other);
            assert_eq!(session_tunnel(other, false), other);
        }
    }

    #[test]
    fn corsair_tunnel_requires_current_authenticated_lincoln_and_both_bound_hids() {
        let main = crate::cluster_screen::DIPLAY_MAIN_UUID;
        let alt = "b7e6c5a0-2222-4000-8000-000000000002";
        let fixture = |model: &str, aux: &str, knob: &str, owner: &str| Value::dict(vec![
            ("model", Value::str(model)),
            ("displays", Value::array(vec![display(aux, 111, 960), display(main, 110, 1920)])),
            ("hidDevices", Value::array(vec![
                Value::dict(vec![("uuid", Value::int(0x2a2a2a2a))]),
                Value::dict(vec![("uuid", Value::str(knob)), ("displayUUID", Value::str(owner))]),
            ])),
        ]);
        let info = fixture("Lincoln", alt, "2a2a2a2b", main);
        assert!(corsair_tunnel(&info, true, true, true, false).is_ok());
        for (fresh, verified, channel, desktop) in [
            (false,true,true,false), (true,false,true,false), (true,true,false,false), (true,true,true,true),
        ] {
            assert!(corsair_tunnel(&info, fresh, verified, channel, desktop).is_err());
        }
        for other in [
            fixture("Lincoln-compatible", alt, "2a2a2a2b", main),
            fixture("Lincoln", main, "2a2a2a2b", main),
            fixture("Lincoln", alt, "2a2a2a2c", main),
            fixture("Lincoln", alt, "2a2a2a2b", alt),
        ] {
            assert!(corsair_tunnel(&other, true, true, true, false).is_err());
        }
    }

    #[test]
    fn corsair_bluetooth_only_excludes_main_media() {
        let mut p = buffered_profile_params_for_test();
        p.head_unit_profile = "generic".into();
        p.call_audio_enabled = true;
        for route in [None, Some(CorsairAudio::Airplay), Some(CorsairAudio::A2dp)] {
            p.corsair_audio = route;
            let airplay = route != Some(CorsairAudio::A2dp);
            assert_eq!(p.main_media_enabled(), airplay);
            assert_eq!(p.allows_buffered_media(), airplay);
            assert!(p.enable_audio && p.call_audio_enabled);
        }
    }
    #[test]
    fn explicit_main_screen_wins_when_auxiliary_and_legacy_entries_come_first() {
        let info=Value::dict(vec![("displays",Value::array(vec![display("aux",111,2240),display("legacy",0,1024),display("main",110,2880)]))]);
        let selected=select_id9_display(&info, true).unwrap();
        assert_eq!(selected.get("uuid").and_then(Value::as_str),Some("main"));
        assert_eq!(read_display_size(selected),(2880,960));
        for displays in [vec![display("aux",111,2240)],vec![display("bad",110,0)],vec![]] {
            assert!(select_id9_display(&Value::dict(vec![("displays",Value::array(displays))]), true).is_none());
        }
    }
    #[test]
    fn nested_id9_view_area_is_kept_separate_from_canvas() {
        let display=Value::dict(vec![("viewAreas",Value::array(vec![Value::dict(vec![
            ("widthPixels",Value::int(2880)),("heightPixels",Value::int(840)),
            ("safeArea",Value::dict(vec![("widthPixels",Value::int(2860)),("heightPixels",Value::int(836)),("originXPixels",Value::int(10)),("originYPixels",Value::int(4))])),
        ])]))]);
        let layout=crate::display_layout::read(&display,2880,960,Some("main")).unwrap();
        assert_eq!((layout.view.w,layout.view.h),(2880,840));
        assert_eq!((layout.safe.x,layout.safe.y,layout.safe.w,layout.safe.h),(10,4,2860,836));
    }
    #[test]
    fn input_initialization_only_uses_declared_main_hid_devices() {
        let hid=|id:&str,display:&str| Value::dict(vec![("uuid",Value::str(id)),("displayUUID",Value::str(display))]);
        let info=Value::dict(vec![("hidDevices",Value::array(vec![hid("150B","main"),hid("150B","main"),hid("150C","main"),hid("other","aux")]))]);
        assert_eq!(id9_hid_ids(&info,Some("main")),vec![Value::str("150B"),Value::str("150C")]);
    }
    #[test]
    fn id9_hid_aliases_preserve_device_encoding_and_reject_conflicting_targets() {
        let hid = |id, owner| Value::dict(vec![("uuid", id), ("displayUUID", owner)]);
        let legacy = |id| Value::dict(vec![("uuid", Value::str(id))]);
        let info = Value::dict(vec![
            ("hidDevices", Value::array(vec![hid(Value::int(10), Value::Uid(77)), legacy("150B"), legacy("150C")])),
            ("hids", Value::array(vec![hid(Value::str("0xA"), Value::str("77")), legacy("150D"),
                hid(Value::str("150b"), Value::str("aux")), hid(Value::str("150E"), Value::Null)])),
            ("hid", Value::array(vec![hid(Value::str("0X150C"), Value::str("aux")), legacy("150E"),
                hid(Value::str("150F"), Value::int(77)), legacy(" "), legacy("0x"),
                Value::dict(vec![("uuid", Value::str("1510")), ("displayUUID", Value::Uid(77)),
                    ("displayUUID", Value::str("aux"))])])),
        ]);
        assert_eq!(id9_hid_ids(&info, Some("77")), vec![Value::int(10), Value::str("150D"), Value::str("150F")]);
        let decoder = crate::consumer_hid::ConsumerHid::for_session(1, &info, "77");
        let touch = |id| decoder.touch_sample(Some(&Value::str(id)), &[1, 20, 0, 30, 0], (1280, 720));
        assert!(touch("150F").is_some());
        for id in ["150B", "150C", "150E", "1510"] { assert!(touch(id).is_none(), "{id}"); }
    }

    #[test]
    fn id9_hid_aliases_check_later_conflicts_before_limiting_initialization() {
        let row = |id, display| Value::dict(vec![("uuid", Value::int(id)), ("displayUUID", Value::str(display))]);
        let info = Value::dict(vec![("hidDevices", Value::array((0..32).map(|n| row(n, "main")).collect())),
            ("hids", Value::array(vec![row(32, "main"), row(33, "main")])),
            ("hid", Value::array(vec![row(0, "aux")]))]);
        assert_eq!(id9_hid_ids(&info, Some("main")), (1..=32).map(Value::int).collect::<Vec<_>>());
    }
    #[test]
    fn id9_hid_display_binding_accepts_equivalent_uuid_encodings() {
        let uuid = uuid::Uuid::parse_str("a79b6782-1259-4ad2-bc9f-fbe8645d0525").unwrap();
        let hid = |name, binding| Value::dict(vec![("uuid",Value::str(name)),("displayUUID",binding)]);
        let info = Value::dict(vec![("hidDevices",Value::array(vec![
            hid("1",Value::str(&uuid.simple().to_string().to_uppercase())),
            hid("2",Value::Data(uuid.as_bytes().to_vec())),
            hid("3",Value::Data(vec![0;16])), hid("4",Value::Null),
        ]))]);
        assert_eq!(id9_hid_ids(&info,Some(&uuid.to_string())), vec![Value::str("1"),Value::str("2")]);
    }
    #[test]
    fn capability_diagnostics_distinguish_declarations_from_missing_info() {
        let missing=audio_capability_lines(&Value::dict(vec![])).join("\n");
        assert!(missing.contains("support unknown"));
        assert!(!missing.contains("AAC48=false"));
        let info=Value::dict(vec![("model",Value::str("MGU-fixture")),("audioFormats",Value::array(vec![Value::dict(vec![
            ("type",Value::int(102)),("audioType",Value::str("media")),("audioOutputFormats",Value::int(0x800000)),
        ])]))]);
        let lines=audio_capability_lines(&info).join("\n");
        assert!(lines.contains("receiver=MGU-fixture"));
        assert!(lines.contains("type=Some(102) audioType=media output=0x800000"));
        assert!(lines.contains("PCM44=false PCM48=false AAC44=false AAC48=true"));
        // This is a synthetic capability fixture, not evidence from a real MGU head unit.
    }
    #[test]
    fn buffered_priority_requires_declared_media_output_and_classic_framing() {
        let empty = Value::dict(vec![]);
        let format = |kind, label, direction, bits, apap| Value::dict(vec![
            ("type", Value::int(kind)), ("audioType", Value::str(label)), (direction, Value::int(bits)),
            ("packetFormatAPAP", Value::bool(apap)),
        ]);
        let tcp = || format(103, "media", "audioOutputFormats", 1 << 23, false);
        let udp = || format(102, "media", "audioOutputFormats", 1 << 23, false);
        let plan = |formats, session: &Value| {
            let info = Value::dict(vec![("audioFormats", Value::array(formats))]);
            let mut plan = audio_candidates(&info, "auto", true);
            prioritize_buffered_media(&info, session, &mut plan, "auto");
            plan
        };
        let features = |names| Value::dict(vec![("enabledFeatures", Value::array(names))]);
        assert_eq!(plan(vec![tcp(), udp()], &features(vec![Value::str("mainBuffered")])),
            [AudioCodec::BufferedAac, AudioCodec::Aac]);
        assert_eq!(plan(vec![tcp()], &empty), [AudioCodec::BufferedAac]);
        assert_eq!(plan(vec![tcp(), udp()], &features(vec![])), [AudioCodec::BufferedAac, AudioCodec::Aac]);
        let pcm = format(100, "media", "audioOutputFormats", 1 << 15, false);
        assert_eq!(plan(vec![pcm, udp()], &features(vec![Value::str("mainBuffered")])),
            [AudioCodec::Pcm, AudioCodec::Aac]);
        for bad in [format(103,"media","audioInputFormats",1<<23,false),
                    format(103,"media","audioOutputFormats",1<<22,false),
                    format(103,"media","audioOutputFormats",-1,false),
                    format(103,"media","audioOutputFormats",1<<23,true),
                    format(103,"speechRecognition","audioOutputFormats",1<<23,false)] {
            assert_eq!(plan(vec![bad, udp()], &empty), [AudioCodec::Aac]);
        }
    }

    #[test]
    fn buffered_offer_respects_audio_encryption_and_nbt_path() {
        let empty = Value::dict(vec![]);
        let diplay = Value::dict(vec![("model", Value::str("DiPlay"))]);
        let mut p = buffered_profile_params_for_test();
        assert!(p.proposes_buffered_media(true, &empty));
        assert!(!p.proposes_buffered_media(false, &empty));
        p.nbt_audio_first = true;
        assert!(!p.proposes_buffered_media(true, &empty));
        assert!(effective_desktop(&p, &diplay));
        assert!(p.proposes_buffered_media(true, &diplay));
        p.audio_codec = "pcm".into();
        assert!(!p.proposes_buffered_media(true, &diplay));
        p.audio_codec = "auto".into();
        p.enable_audio = false;
        assert!(!p.proposes_buffered_media(true, &diplay));
    }

    #[test]
    fn idc23_25_07_comparison_uses_only_declared_realtime_aac_on_current_id9() {
        let format = |kind, direction, bits| Value::dict(vec![
            ("type", Value::int(kind)), ("audioType", Value::str("media")), (direction, Value::int(bits)),
        ]);
        let info = |model: &str, realtime| {
            let mut formats = vec![format(103, "audioOutputFormats", 1 << 23),
                format(100, "audioOutputFormats", 1 << 15), format(102, "audioInputFormats", 1 << 23)];
            if realtime { formats.push(format(102, "audioOutputFormats", 1 << 23)); }
            Value::dict(vec![("model", Value::str(model)), ("audioFormats", Value::array(formats))])
        };
        let matched = info("IDC23-G68-BMW-25-07", true);
        let mut p = buffered_profile_params_for_test();
        assert_eq!(idc23_25_07_initial_media(&p, &matched, true), Some(vec![AudioCodec::Aac]));
        assert_eq!(idc23_25_07_initial_media(&p, &info("IDC23-G68-BMW-25-07", false), true), Some(vec![]));
        assert_eq!(idc23_25_07_initial_media(&p, &matched, false), None);
        assert_eq!(idc23_25_07_initial_media(&p, &info("IDC23-G68-BMW-26-07", true), true), None);
        assert_eq!(idc23_25_07_initial_media(&p, &info("IDC23-G68-BMW-25-07-other", true), true), None);
        p.audio_codec = "pcm".into();
        assert_eq!(idc23_25_07_initial_media(&p, &matched, true), None);
        p.audio_codec = "auto".into();
        p.head_unit_profile = "bmw_id85".into();
        assert_eq!(idc23_25_07_initial_media(&p, &matched, true), None);
    }

    #[test]
    fn buffered_setup_sends_the_stream_key_and_realtime_aac_does_not() {
        let id = 42;
        let key = stream_key(&[9; 32], id as u64);
        let buffered = bplist::parse(&build_audio_setup_request(id, 250, AudioCodec::BufferedAac, Some(&key), None, false)).unwrap();
        let stream = &buffered.get("streams").unwrap().as_array().unwrap()[0];
        assert_eq!(stream.get("shk").and_then(Value::as_bytes), Some(key.as_slice()));
        assert_eq!(stream.get("ct").and_then(Value::as_int), Some(4));
        assert_eq!(stream.get("spf").and_then(Value::as_int), Some(1024));
        let realtime = bplist::parse(&build_audio_setup_for_codec(id, 250, AudioCodec::Aac)).unwrap();
        assert!(realtime.get("streams").unwrap().as_array().unwrap()[0].get("shk").is_none());
    }

    #[test]
    fn setup_port_accepts_exact_numeric_encodings_without_clamping() {
        for (wire, expected) in [
            (Value::int(1), 1), (Value::int(65535), 65535),
            (Value::str("00123"), 123), (Value::str("65535"), 65535),
            (Value::real(1.0), 1), (Value::real(65535.0), 65535),
        ] {
            let decoded = bplist::parse(&bplist::encode(&wire)).unwrap();
            assert_eq!(port_of(Some(&decoded)), expected, "{wire:?}");
        }
        assert_eq!(port_of(None), 0);
        for wire in [
            Value::int(-1), Value::int(0), Value::int(65536), Value::int(i64::MAX),
            Value::str(""), Value::str("0"), Value::str("-1"), Value::str("+1"),
            Value::str(" 1"), Value::str("1 "), Value::str("1.0"), Value::str("1e3"),
            Value::str("１２３"), Value::str("65536"), Value::str("18446744073709551616"),
            Value::real(0.0), Value::real(-1.0), Value::real(65536.0), Value::real(123.5),
            Value::real(f64::NAN), Value::real(f64::INFINITY), Value::real(f64::NEG_INFINITY),
            Value::bool(true), Value::Uid(123), Value::Null,
        ] {
            assert_eq!(port_of(Some(&wire)), 0, "{wire:?}");
        }
    }

    #[test]
    fn buffered_response_rejects_invalid_echoes_endpoints_and_capacity() {
        let response = |field, value| {
            let mut fields = vec![("dataPort",Value::int(5555)),("audioBufferSize",Value::int(8388608))];
            fields.retain(|(k,_)| *k != field);
            fields.push((field,value));
            Value::dict(fields)
        };
        assert_eq!(buffered_endpoints(&response("controlPort", Value::int(65000)), 42).unwrap(), (5555,8388608));
        assert_eq!(buffered_endpoints(&response("controlPort", Value::str("1234")), 42).unwrap(), (5555,8388608));
        assert_eq!(buffered_endpoints(&response("dataPort", Value::real(65535.0)), 42).unwrap(), (65535,8388608));
        for (field, value) in [("dataPort",Value::int(-1)), ("dataPort", Value::int(65536)),
            ("controlPort",Value::str("1234x")), ("controlPort",Value::int(0)), ("controlPort",Value::real(0.0)),
            ("dataPort",Value::real(5555.5)), ("streamConnectionID",Value::str("42")), ("audioBufferSize",Value::int(0)),
            ("audioBufferSize",Value::int(38)), ("audioBufferSize", Value::int(i64::MAX)),
            ("input",Value::bool(true)), ("audioType",Value::str("default")), ("sr",Value::int(44100)),
            ("status", Value::int(2)), ("audioFormat",Value::int(1<<22)), ("spf",Value::int(480)),
            ("ct",Value::int(3)), ("streamConnectionID",Value::int(5)), ("packetFormatAPAP",Value::bool(true))] {
            assert!(buffered_endpoints(&response(field, value), 42).is_err(), "{field}");
        }
    }

    #[test]
    fn aac_only_receiver_is_never_sent_unadvertised_pcm_media() {
        let fmt=|kind,typ:&str,bits| Value::dict(vec![("type",Value::int(kind)),("audioType",Value::str(typ)),("audioOutputFormats",Value::int(bits))]);
        let info=Value::dict(vec![("audioFormats",Value::array(vec![fmt(102,"media",0x800000),fmt(100,"default",0x30000000)]))]);
        assert!(!declares_media(&info, AudioCodec::Pcm));
        assert!(!declares_media(&Value::dict(vec![]), AudioCodec::Pcm));
        assert!(!declares_media(&Value::dict(vec![("audioFormats",Value::array(vec![fmt(100,"telephony",0x8000)]))]), AudioCodec::Pcm));
        assert!(declares_media(&Value::dict(vec![("audioFormats",Value::array(vec![fmt(100,"media",0x8000)]))]), AudioCodec::Pcm));
    }
}

/// Encoders here accept whole frames per second. Round a finite numeric ceiling down.
pub(crate) fn display_max_fps(display: &Value) -> Option<u32> {
    let n = match display.get("maxFPS")? {
        Value::Int(n) => i32::try_from(*n).ok()?,
        Value::Real(n) if n.is_finite() && *n >= 1.0 && *n <= f64::from(i32::MAX) => n.floor() as i32,
        Value::String(text) => {
            let text = text.trim();
            let (whole, fraction) = text.split_once('.').unwrap_or((text, "0"));
            if fraction.is_empty() || !whole.bytes().chain(fraction.bytes()).all(|b| b.is_ascii_digit()) {
                return None;
            }
            let fps = whole.parse::<i32>().ok()?;
            if fps == i32::MAX && fraction.bytes().any(|b| b != b'0') { return None; }
            fps
        }
        _ => return None,
    };
    (n > 0).then_some(n as u32)
}

fn session_display_max_fps(info: &Value, display: Option<&Value>, fresh: bool, early: Option<(Option<&str>, u32)>) -> Option<u32> {
    // A failed /info can return a plist from a retired pairing socket. Only use the
    // early declaration supplied by the owner of the current control connection.
    if !fresh { return early.map(|(_, fps)| fps); }
    if let Some(fps) = display.and_then(display_max_fps) { return Some(fps); }
    let (early_uuid, fps) = early?;
    if info.get("displays").is_none() { return Some(fps); }
    let uuid = display_uuid(display?)?;
    early_uuid?.eq_ignore_ascii_case(&uuid).then_some(fps)
}

pub(crate) fn mgu_model_compatible(info: &Value) -> bool {
    // A session reply can omit model. Check the same desktop overrides as
    // effective_desktop even when the profile was chosen manually.
    if !use_box_bootstrap(true, info) { return false; }
    let Some(fields) = info.as_dict() else { return false; };
    let mut models = fields.iter().filter(|(key, _)| key.as_str() == Some("model"));
    let Some((_, model)) = models.next() else { return true; };
    models.next().is_none() && model.as_str().is_some_and(|s| {
        let name = s.trim();
        name.eq_ignore_ascii_case("MGU") || name.split_once('-')
            .is_some_and(|(base, suffix)| base.eq_ignore_ascii_case("MGU") && !suffix.is_empty())
    })
}

fn receiver_main_display<'a>(info: &'a Value, p: &AirplayParams) -> Option<&'a Value> {
    if p.id9_screen_bootstrap { return select_id9_display(info, SessionOptions::is_id9(p)); }
    if SessionOptions::is_mgu(p) && mgu_model_compatible(info) {
        return select_main(info, true);
    }
    select_display(info)
}

fn select_display(info: &Value) -> Option<&Value> {
    select_main(info, false)
}

/// Preserve BOX-OFF's type-zero preference while keeping instruments out of the main stream.
fn select_main(info: &Value, mgu: bool) -> Option<&Value> {
    let displays = info.get("displays")?.as_array()?;
    // Preserve the receiver's order for ties and the legacy size-less
    // fallback if all candidates in the preferred group lack dimensions.
    displays.iter().filter_map(|d| {
        let kind = display_kind(d);
        if kind == Some(111) || (kind.is_none() && d.get("type").is_some()) { return None; }
        let id = declared_display_uuid(d).ok()?;
        // Even before pairing or when altScreen was declined, an untyped
        // MGU instrument must never supply the main size, UUID or frame rate.
        if mgu && kind.is_none() && crate::cluster_screen::mgu_reserved_panel(d, id.as_deref()) {
            return None;
        }
        let (w, h) = read_display_size(d);
        Some(((kind != Some(0), w < 2 || h < 2), d))
    }).min_by_key(|(rank, _)| *rank).map(|(_, d)| d)
}

#[cfg(test)]
mod display_selection_tests {
    #[test]
    fn session_display_keeps_its_own_early_ceiling_until_a_valid_update() {
        let early = Some((Some("MAIN"), 30));
        for (id, cap, expected) in [
            ("main", None, Some(30)),
            ("main", Some(Value::str("invalid")), Some(30)),
            ("main", Some(Value::int(24)), Some(24)),
            ("other", None, None),
            ("", None, None),
        ] {
            let mut fields = vec![("type", Value::int(110)), ("uuid", Value::str(id))];
            if let Some(cap) = cap { fields.push(("maxFPS", cap)); }
            let fresh = info(vec![Value::dict(fields)]);
            assert_eq!(session_display_max_fps(&fresh, select_display(&fresh), true, early), expected, "{id}");
            if expected == Some(30) {
                assert_eq!(session_display_max_fps(&fresh, select_display(&fresh), true, None), None);
            }
        }
        let prior = info(vec![Value::dict(vec![("uuid", Value::str("main")), ("maxFPS", Value::int(30))])]);
        assert_eq!(session_display_max_fps(&prior, select_display(&prior), false, early), Some(30));
        assert_eq!(session_display_max_fps(&prior, select_display(&prior), false, None), None);
        assert_eq!(session_display_max_fps(&Value::dict(vec![]), None, true, early), Some(30));
        assert_eq!(session_display_max_fps(&info(vec![]), None, true, early), None);
    }

    #[test]
    fn selected_display_frame_limit_is_numeric_positive_and_local_to_main() {
        let aux = Value::dict(vec![("type",Value::int(111)), ("maxFPS",Value::int(1))]);
        for (value, expected) in [(Value::int(30),Some(30)), (Value::real(29.97),Some(29)),
            (Value::int(-1),None), (Value::int(0),None), (Value::str("30"),Some(30)),
            (Value::str(" 29.97 "),Some(29)), (Value::str("0"),None), (Value::str("3e1"),None),
            (Value::str("NaN"),None), (Value::str("30fps"),None), (Value::str("2147483648"),None)] {
            let main = Value::dict(vec![("type",Value::int(110)), ("maxFPS",value)]);
            let info = info(vec![aux.clone(), main]);
            assert_eq!(select_display(&info).and_then(display_max_fps),expected);
        }
        assert_eq!(display_max_fps(&Value::dict(vec![])),None);
    }

    use super::*;

    fn display(uuid: &str, type_value: Option<i64>) -> Value {
        let mut fields = vec![("uuid", Value::str(uuid))];
        if let Some(type_value) = type_value {
            fields.push(("type", Value::int(type_value)));
        }
        Value::dict(fields)
    }

    fn info(displays: Vec<Value>) -> Value {
        Value::dict(vec![("displays", Value::array(displays))])
    }

    fn selected_uuid(info: &Value) -> Option<String> {
        select_display(info).and_then(display_uuid)
    }

    #[test]
    fn receiver_compat_usable_size_wins_within_main_priority_only() {
        let auxiliary = panel(Value::int(111), "uuid", Value::str("cluster"));
        let empty = Value::dict(vec![("type", Value::int(0)), ("uuid", Value::str("empty")),
            ("widthPixels", Value::int(0)), ("heightPixels", Value::int(0))]);
        let valid = panel(Value::int(0), "uuid", Value::str("valid"));
        let main = panel(Value::int(110), "uuid", Value::str("main"));
        for screens in [vec![empty.clone(), auxiliary.clone(), valid.clone()], vec![valid.clone(), empty.clone()]] {
            assert_eq!(selected_uuid(&info(screens)).as_deref(), Some("valid"));
        }
        let fallback = info(vec![auxiliary, main.clone(), empty.clone()]);
        assert_eq!(select_display(&fallback), Some(&empty));
        assert_eq!(select_id9_display(&fallback, true), Some(&main));
        let ordinary = info(vec![display("no-size", Some(110)), main.clone()]);
        assert_eq!(select_display(&ordinary), Some(&main));
        let tied = info(vec![valid.clone(), panel(Value::int(0), "uuid", Value::str("later"))]);
        assert_eq!(select_display(&tied), Some(&valid));
    }

    #[test]
    fn type_zero_later_in_the_list_replaces_the_first_uuid() {
        let parsed = info(vec![
            display("first-screen", Some(110)),
            display("type-zero-screen", Some(0)),
        ]);
        assert_eq!(selected_uuid(&parsed).as_deref(), Some("type-zero-screen"));
        let chosen = build_screen_setup(42, "type-zero-screen");
        let previous_first = build_screen_setup(42, "first-screen");
        assert_ne!(chosen, previous_first);
        let body = bplist::parse(&chosen).unwrap();
        let stream = &body.get("streams").unwrap().as_array().unwrap()[0];
        assert_eq!(stream.get("uuid").and_then(Value::as_str), Some("type-zero-screen"));
        assert_eq!(stream.get("type").and_then(Value::as_int), Some(110));
        assert!(stream.get("viewAreas").is_none());
    }

    #[test]
    fn first_type_zero_keeps_the_same_screen_setup_bytes() {
        let parsed = info(vec![
            display("first-type-zero", Some(0)),
            display("later-screen", Some(110)),
        ]);
        assert_eq!(selected_uuid(&parsed).as_deref(), Some("first-type-zero"));
        assert_eq!(
            build_screen_setup(42, selected_uuid(&parsed).as_deref().unwrap()),
            build_screen_setup(42, "first-type-zero"),
        );
    }

    #[test]
    fn auxiliary_display_cannot_be_the_main_stream_target() {
        let list = info(vec![display("instrument", Some(111)), display("main", Some(110))]);
        assert_eq!(selected_uuid(&list).as_deref(), Some("main"));
        assert!(select_display(&info(vec![display("instrument", Some(111))])).is_none());
    }

    fn panel(kind: Value, key: &str, id: Value) -> Value {
        Value::dict(vec![("type", kind), (key, id),
            ("widthPixels", Value::int(1280)), ("heightPixels", Value::int(720))])
    }

    #[test]
    fn id9_reserved_panels_never_become_main_even_before_alt_screen_negotiation() {
        const IC: &str = "dd44b566-fa53-4893-b573-b6344b262958";
        const STAGE: &str = "513c7fee-d270-4ee2-8c85-514d425899e4";
        let mut p = buffered_profile_params_for_test();
        let main = panel(Value::int(0), "uuid", Value::str("real-main"));
        for id in [IC, STAGE] {
            let bytes = uuid::Uuid::parse_str(id).unwrap().as_bytes().to_vec();
            for (key, value) in [("uuid", Value::str(id)), ("UUID", Value::str(&id.to_uppercase())),
                                 ("displayUUID", Value::Data(bytes))] {
                for kind in [Some(110), Some(0), None] {
                    let mut fields = vec![(key, value.clone()), ("widthPixels", Value::int(2880)),
                        ("heightPixels", Value::int(960)), ("maxFPS", Value::int(30))];
                    if let Some(kind) = kind { fields.push(("type", Value::int(kind))); }
                    let wrong = Value::dict(fields);
                    assert!(receiver_main_display(&info(vec![wrong.clone()]), &p).is_none());
                    for screens in [vec![wrong.clone(), main.clone()], vec![main.clone(), wrong]] {
                        assert_eq!(receiver_main_display(&info(screens), &p), Some(&main));
                    }
                }
            }
        }
        let wrong = panel(Value::int(110), "uuid", Value::str(STAGE));
        let both = info(vec![main, wrong.clone()]);
        // Other profiles can reuse the ID9 startup order without BMW screen identities.
        for (profile, desktop) in [("generic", false), ("bmw_id85", false), ("bmw_id9", true)] {
            p.head_unit_profile = profile.into();
            p.desktop_receiver = desktop;
            assert_eq!(receiver_main_display(&both, &p), Some(&wrong));
        }
    }

    #[test]
    fn id9_known_auxiliary_layout_never_wins_main_selection_by_order_or_missing_type() {
        let p = buffered_profile_params_for_test();
        let main = panel(Value::int(0), "uuid", Value::str("real-main"));
        let rect = |x, y, w, h| Value::dict(vec![("originXPixels", Value::int(x)), ("originYPixels", Value::int(y)),
            ("widthPixels", Value::int(w)), ("heightPixels", Value::int(h))]);
        for (w, h, area) in [
            (2880, 960, rect(894,84,1922,716)),
            (2240, 896, Value::dict(vec![("widthPixels", Value::int(2240)), ("heightPixels", Value::int(896)),
                ("safeArea", rect(814,188,612,526))])),
        ] {
            for kind in [None, Some(0), Some(110)] {
                let mut fields = vec![("uuid", Value::str("fc507e30-80a7-4fa4-9ff0-de15941b6641")),
                    ("widthPixels", Value::int(w)), ("heightPixels", Value::int(h)),
                    ("viewAreas", Value::array(vec![area.clone()]))];
                if let Some(kind) = kind { fields.push(("type", Value::int(kind))); }
                let aux = Value::dict(fields);
                assert!(receiver_main_display(&info(vec![aux.clone()]), &p).is_none());
                for screens in [vec![aux.clone(), main.clone()], vec![main.clone(), aux]] {
                    assert_eq!(receiver_main_display(&info(screens), &p), Some(&main));
                }
            }
        }
        let ordinary = Value::dict(vec![("uuid", Value::str("regular")), ("type", Value::int(110)),
            ("widthPixels", Value::int(2880)), ("heightPixels", Value::int(960)),
            ("viewAreas", Value::array(vec![rect(895,84,1922,716)]))]);
        assert_eq!(receiver_main_display(&info(vec![ordinary.clone(), main]), &p), Some(&ordinary));
    }

    #[test]
    fn id9_main_requires_consistent_airplay_and_carkit_aliases_and_keeps_main_priority() {
        let p = buffered_profile_params_for_test();
        let main_id = "13997179-6b5c-4b0c-b182-4de0b4b3ff43";
        let screen = |key, id: &str| Value::dict(vec![("type", Value::int(110)), ("uuid", Value::str(main_id)),
            (key, Value::str(id)), ("widthPixels", Value::int(2880)), ("heightPixels", Value::int(960))]);
        let main = screen("uid", &main_id.to_uppercase());
        let legacy = panel(Value::int(0), "uuid", Value::str("legacy"));
        let later = panel(Value::int(110), "uuid", Value::str("later"));
        let stage = Value::dict(vec![("type", Value::int(111)), ("uuid", Value::str("fc507e30-80a7-4fa4-9ff0-de15941b6641")),
            ("widthPixels", Value::int(2880)), ("heightPixels", Value::int(960)),
            ("viewAreas", Value::array(vec![Value::dict(vec![("originXPixels", Value::int(894)),
                ("originYPixels", Value::int(84)), ("widthPixels", Value::int(1922)), ("heightPixels", Value::int(716))])]))]);
        let plain = screen("uid", "legacy-local-id");
        assert_eq!(receiver_main_display(&info(vec![plain.clone()]), &p), Some(&plain));
        for alias in ["uuid", "UUID", "displayUUID", "uid"] {
            for id in ["513c7fee-d270-4ee2-8c85-514d425899e4", "other"] {
                let wrong = screen(alias, id);
                assert!(receiver_main_display(&info(vec![wrong.clone(), stage.clone()]), &p).is_none());
                let list = info(vec![wrong, legacy.clone(), main.clone(), later.clone(), stage.clone()]);
                assert_eq!(receiver_main_display(&list, &p), Some(&main));
            }
        }
    }

    #[test]
    fn receiver_compat_main_uses_valid_alias_when_primary_pixel_value_is_unusable() {
        for bad in [Value::int(0), Value::int(1), Value::int(16385), Value::str("bad"), Value::Real(24.5)] {
            let main = Value::dict(vec![("type",Value::int(110)),("uuid",Value::str("main")),
                ("widthPixels",bad.clone()),("heightPixels",bad),
                ("pixelWidth",Value::int(1920)),("pixelHeight",Value::str("720")),
                ("width",Value::int(800)),("height",Value::int(480))]);
            let caps = Value::dict(vec![("displays",Value::array(vec![main]))]);
            assert_eq!(select_display(&caps).map(read_display_size), Some((1920,720)));
            assert_eq!(select_id9_display(&caps, true).map(read_display_size), Some((1920,720)));
        }
    }

    #[test]
    fn display_declaration_aliases_and_plist_uid_reach_setup_and_owner_checks() {
        for key in ["uuid", "UUID", "displayUUID"] {
            let root = Value::dict(vec![
                ("displays", Value::array(vec![panel(Value::int(110), key, Value::Uid(77))])),
                ("hidDevices", Value::array(vec![
                    Value::dict(vec![("uuid", Value::int(1)), ("displayUUID", Value::Uid(88))]),
                    Value::dict(vec![("uuid", Value::int(2)), ("displayUUID", Value::Uid(77))]),
                ])),
                ("viewAreas", Value::array(vec![Value::dict(vec![("displayUUID", Value::Uid(77)),
                    ("widthPixels", Value::int(1280)), ("heightPixels", Value::int(680))])])),
            ]);
            let parsed = bplist::parse(&bplist::encode(&root)).unwrap();
            let id = selected_uuid(&parsed);
            assert_eq!(id.as_deref(), Some("77"), "{key}");
            assert_eq!(select_id9_display(&parsed, true), select_display(&parsed));
            assert_eq!(build_screen_setup(42, id.as_deref().unwrap()), build_screen_setup(42, "77"));
            assert_eq!(id9_hid_ids(&parsed, id.as_deref()), vec![Value::int(2)]);
            assert_eq!(crate::display_layout::read(&parsed, 1280, 720, id.as_deref()).unwrap().view.h, 680);
            assert_eq!(session_display_max_fps(&parsed, select_display(&parsed), true, Some((Some("77"), 30))), Some(30));
        }
    }

    #[test]
    fn display_declaration_preserves_profile_order_and_excludes_non_integer_or_instrument_types() {
        let main = panel(Value::str("110"), "uuid", Value::str("main"));
        let legacy = panel(Value::real(0.0), "uuid", Value::str("legacy"));
        let both = info(vec![main.clone(), legacy.clone()]);
        assert_eq!(select_display(&both), Some(&legacy));
        assert_eq!(select_id9_display(&both, true), Some(&main));
        for kind in [Value::str("111"), Value::real(111.0), Value::real(110.5), Value::str("bad"), Value::bool(false)] {
            let aux = panel(kind, "uuid", Value::str("aux"));
            let only = info(vec![aux.clone()]);
            assert!(select_display(&only).is_none());
            assert!(select_id9_display(&only, true).is_none());
            let mixed = info(vec![aux, main.clone()]);
            assert_eq!(select_display(&mixed), Some(&main));
            assert_eq!(select_id9_display(&mixed, true), Some(&main));
        }
    }

    #[test]
    fn display_declaration_distinguishes_missing_fields_from_ambiguous_declarations() {
        let legacy = Value::dict(vec![("UUID", Value::str("main")),
            ("widthPixels", Value::int(1280)), ("heightPixels", Value::int(720))]);
        let mut duplicate = legacy.clone();
        let Value::Dict(fields) = &mut duplicate else { unreachable!() };
        fields.extend([(Value::str("type"), Value::int(110)), (Value::str("type"), Value::str("111"))]);
        let mut conflict = legacy.clone();
        let Value::Dict(fields) = &mut conflict else { unreachable!() };
        fields.push((Value::str("displayUUID"), Value::str("aux")));
        for invalid in [duplicate, conflict, panel(Value::int(110), "uuid", Value::Data(vec![0; 15]))] {
            let list = info(vec![invalid, legacy.clone()]);
            assert_eq!(select_display(&list), Some(&legacy));
            assert_eq!(select_id9_display(&list, true), Some(&legacy));
        }
        let unbound = info(vec![Value::dict(vec![("type", Value::int(0))])]);
        assert!(select_display(&unbound).is_some());
        assert!(select_id9_display(&unbound, true).is_none());
    }

    #[test]
    fn missing_type_zero_keeps_the_first_display_and_the_uuid_constant() {
        let parsed = info(vec![
            display("only-screen", Some(110)),
            display("another-screen", None),
        ]);
        assert_eq!(selected_uuid(&parsed).as_deref(), Some("only-screen"));
        let without_uuid = info(vec![Value::dict(vec![("type", Value::int(0))])]);
        assert_eq!(selected_uuid(&without_uuid), None);
        let uuid = selected_uuid(&without_uuid)
            .unwrap_or_else(|| "6E4E3B31-0E5B-4A8F-9F1B-2C5D7E9A0C11".into());
        assert_eq!(uuid, "6E4E3B31-0E5B-4A8F-9F1B-2C5D7E9A0C11");
        assert_eq!(select_display(&Value::dict(vec![])), None);
    }
}

/// Only display geometry accepts these encodings. Connection IDs and stream
/// types in SETUP replies keep their own validation.
pub(crate) fn pixel_value(value: &Value) -> Option<i64> {
    match value {
        Value::Int(n) => Some(*n),
        Value::String(s) if s.trim().bytes().all(|b| b.is_ascii_digit()) => s.trim().parse().ok(),
        Value::Real(n) if n.fract() == 0.0 && n.abs() <= 16384.0 => Some(*n as i64),
        _ => None,
    }
}

pub(crate) fn pixel_dimension(d: &Value, key: &str, alias: &str) -> Option<i64> {
    d.get(key).or_else(|| d.get(alias)).and_then(pixel_value)
}

/// Only the main screen has a legacy width/height fallback. Physical measurements are not pixels.
pub(crate) fn read_display_size(display: &Value) -> (u32, u32) {
    let dimension = |pixels, alias, legacy| {
        [pixels, alias, legacy].into_iter()
            .find_map(|key| display.get(key).and_then(pixel_value).filter(|n| (2..=16384).contains(n)))
            .unwrap_or(0) as u32
    };
    (dimension("widthPixels", "pixelWidth", "width"), dimension("heightPixels", "pixelHeight", "height"))
}

#[cfg(test)]
mod display_size_tests {
    use super::*;
    fn handle_hid_report(report: &[u8], touch_tx: &mpsc::UnboundedSender<TouchInput>, display: (u32,u32),
        surface: &TouchSurface, target_size: &Arc<Mutex<(u32,u32)>>, contact: &mut TouchContact, logged: &mut u32) {
        let sample = crate::consumer_hid::TouchSample::legacy(report).unwrap();
        handle_touch_sample(sample, touch_tx, display, surface, target_size, contact, logged, true, None);
    }

    #[tokio::test]
    async fn dropping_worker_while_feedback_pending_releases_control_without_stop_notification() {
        use tokio::io::AsyncReadExt;
        let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let phone=tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut car,_)=listener.accept().await.unwrap();let (r,w)=phone.into_split();
        let (control,_)=RtspChannel::spawn(r,w,None);let weak=Arc::downgrade(&control);
        let worker=spawn_mode_feedback(control,Arc::new(Notify::new()),Arc::new(Mutex::new(crate::modes::Modes::initial())),None);
        worker.schedule(ModeFeedback::Snapshot(std::time::Instant::now()));
        let mut bytes=[0;4096];assert!(car.read(&mut bytes).await.unwrap()>0);
        drop(worker);
        tokio::time::timeout(Duration::from_secs(1),async {
            while weak.upgrade().is_some() {tokio::task::yield_now().await;}
        }).await.unwrap();
        assert_eq!(car.read(&mut bytes).await.unwrap(),0);
    }
    #[test]
    fn descriptor_touch_coordinates_use_bit_ranges_and_logical_bounds() {
        let descriptor = vec![
            0x05,0x0d,0x09,0x04,0xa1,1,0x85,7,0x09,0x22,0xa1,2,
            0x09,0x42,0x15,0,0x25,1,0x75,1,0x95,1,0x81,2,
            0x75,7,0x95,1,0x81,1,
            0x05,1,0x09,0x30,0x09,0x31,0x15,0,0x26,0xff,0x0f,
            0x75,12,0x95,2,0x81,2,0xc0,0xc0,
        ];
        let id = Value::int(4);
        let mut hid = crate::consumer_hid::ConsumerHid::from_info(&Value::dict(vec![("hidDevices", Value::array(vec![
            Value::dict(vec![("uuid", id.clone()), ("hidDescriptor", Value::Data(descriptor))]),
        ]))]));
        let (tx, mut rx) = mpsc::unbounded_channel();
        let source = Arc::new(Mutex::new((2000, 1000)));
        let mut contact = TouchContact::Idle;
        let mut logged = 0;
        let report = [7, 1, 0, 8, 0x40]; // X=2048, Y=1024, both out of 4095.
        assert!(hid.report(Some(&id), &report).is_none());
        let sample = hid.touch_sample(Some(&id), &report, (2000, 1000)).unwrap();
        handle_touch_sample(sample, &tx, (2000, 1000),
            &TouchSurface::Display, &source, &mut contact, &mut logged, true, None);
        let touch = rx.try_recv().unwrap();
        assert_eq!((touch.action, touch.x, touch.y), (0, 1000, 250));
    }

    fn touch_contacts(device: &str, points: &[(u32, u32, u32)]) -> MultiTouchReport {
        MultiTouchReport {
            source: (device.to_owned(), 0),
            contacts: points.iter().map(|&(id, x, y)| (
                TouchIdentity::Identifier(id),
                crate::consumer_hid::TouchSample { pressed: true, x, y },
            )).collect(),
        }
    }

    #[test]
    fn multi_touch_keeps_android_ids_and_pointer_up_index_when_hid_slots_reorder() {
        let (tx, mut rx) = mpsc::unbounded_channel();
        let mut touch = TouchContacts::new(tx);
        let viewport = Some(TouchMapping::new((0, 0, 100, 100), (100, 100)));
        let drain = |rx: &mut mpsc::UnboundedReceiver<TouchInput>| {
            std::iter::from_fn(|| rx.try_recv().ok()).map(|input| (
                input.action, input.x, input.pointers.iter().map(|p| p.id).collect::<Vec<_>>(),
            )).collect::<Vec<_>>()
        };
        touch.update(touch_contacts("main", &[(9, 20, 10), (4, 70, 60)]), viewport, false);
        assert_eq!(drain(&mut rx), vec![(0, 20, vec![0]), (261, 70, vec![0, 1])]);
        touch.update(touch_contacts("main", &[(4, 71, 60), (9, 21, 10)]), viewport, false);
        assert_eq!(drain(&mut rx), vec![(2, 21, vec![0, 1])]);
        touch.update(touch_contacts("main", &[(4, 74, 60)]), viewport, false);
        assert_eq!(drain(&mut rx), vec![(6, 21, vec![0, 1])]);
        touch.update(touch_contacts("main", &[]), viewport, false);
        assert_eq!(drain(&mut rx), vec![(1, 74, vec![1])]);
    }

    #[test]
    fn multi_touch_captures_source_and_cancels_on_viewport_change_without_restarting_held_fingers() {
        let (tx, mut rx) = mpsc::unbounded_channel();
        let mut touch = TouchContacts::new(tx);
        let viewport = Some(TouchMapping::new((10, 10, 80, 80), (80, 80)));
        touch.update(touch_contacts("main", &[(1, 8, 10), (2, 20, 20)]), viewport, true);
        let down = rx.try_recv().unwrap();
        assert_eq!((down.action, down.x, down.pointers.len()), (0, 10, 1));
        // The first contact entered dead space and cannot start by sliding in.
        touch.update(touch_contacts("main", &[(1, 50, 50), (2, 8, 20)]), viewport, true);
        let moved = rx.try_recv().unwrap();
        assert_eq!((moved.action, moved.x, moved.pointers.len()), (2, 0, 1));
        assert_eq!(touch.update(touch_contacts("other", &[]), viewport, true), 0);
        assert_eq!(touch.update(touch_contacts("main", &[(2, 20, 20)]), None, true), 1);
        assert_eq!(rx.try_recv().unwrap().action, 3);
        assert_eq!(touch.update(touch_contacts("main", &[(2, 20, 20)]), viewport, true), 0);
        touch.update(touch_contacts("main", &[]), viewport, true);
        touch.update(touch_contacts("main", &[(2, 20, 20)]), viewport, true);
        assert_eq!(rx.try_recv().unwrap().action, 0);
        drop(touch);
        assert_eq!(rx.try_recv().unwrap().action, 3);
    }

    #[test]
    fn reduced_carwith_canvas_maps_receiver_pixels_only_after_source_ack() {
        let display = (2736, 800);
        assert!(TouchSurface::Display.mapping(display, (0, 0)).is_none());
        let mapping = TouchSurface::Display.mapping(display, (1920, 560)).unwrap();
        let center = mapping.point(1, 1368, 400);
        assert_eq!((center.x, center.y), (960, 280));
        let corner = mapping.point(2, 2735, 799);
        assert_eq!((corner.x, corner.y), (1919, 559));
    }

    #[test]
    fn held_single_touch_cancels_before_using_replacement_carwith_canvas() {
        let (tx,mut rx)=mpsc::unbounded_channel();
        let source=Arc::new(Mutex::new((1280,372)));
        let mut down=TouchContact::Idle;let mut logged=0;
        let report=[0,1,0x56,0x05,0x8d,0x01]; // receiver (1366,397), half of 2732x794.
        handle_hid_report(&report,&tx,(2732,794),&TouchSurface::Display,&source,&mut down,&mut logged);
        let touch=rx.try_recv().unwrap();assert_eq!((touch.action,touch.x,touch.y),(0,640,186));
        *source.lock()=(1920,720); // A negotiated source change is applied once, at the HID mapper.
        handle_hid_report(&report,&tx,(2732,794),&TouchSurface::Display,&source,&mut down,&mut logged);
        let touch=rx.try_recv().unwrap();assert_eq!((touch.action,touch.x,touch.y),(3,640,186));
        handle_hid_report(&report,&tx,(2732,794),&TouchSurface::Display,&source,&mut down,&mut logged);
        assert!(rx.try_recv().is_err());
        let release=[0,0,0x56,0x05,0x8d,0x01];
        handle_hid_report(&release,&tx,(2732,794),&TouchSurface::Display,&source,&mut down,&mut logged);
        assert!(rx.try_recv().is_err());
        handle_hid_report(&report,&tx,(2732,794),&TouchSurface::Display,&source,&mut down,&mut logged);
        let touch=rx.try_recv().unwrap();assert_eq!((touch.action,touch.x,touch.y),(0,960,360));
        handle_hid_report(&release,&tx,(2732,794),&TouchSurface::Display,&source,&mut down,&mut logged);
        assert_eq!(rx.try_recv().unwrap().action,1);
        // A stretched 16:9 source on a wide receiver still maps both axes independently.
        for ((x,y), expected) in [((0u16,0u16),(0,0)), ((2049,198),(1440,179))] {
            let [xl,xh]=x.to_le_bytes(); let [yl,yh]=y.to_le_bytes();
            handle_hid_report(&[0,1,xl,xh,yl,yh],&tx,(2732,794),&TouchSurface::Display,&source,&mut down,&mut logged);
            let touch=rx.try_recv().unwrap();assert_eq!((touch.x,touch.y),expected);
        }
    }
    #[tokio::test]
    async fn carwith_contacts_follow_the_current_written_video_config() {
        use crate::screen::{build_avcc, ScreenCipher, ScreenSender};
        use crate::pipeline::Pipeline;
        async fn write_picture(sender: &mut ScreenSender, pipeline: &Mutex<Pipeline>, annexb: &[u8]) {
            let frames = sender.frames_sent();
            sender.send_video_annexb(annexb, (frames + 1) * 1000).await.unwrap();
            assert_eq!(sender.frames_sent(), frames + 1);
            let mut p = pipeline.lock();
            if sender.connection_id().is_some_and(|id| {
                p.video_frame_is_current(id, 0, 0) && p.main_video_connection.as_ref().is_some_and(|video| video.id == id)
            }) {
                p.set_screen_config_size(sender.written_header_size());
            }
        }
        let idr = [0,0,1,0x65,0x88,0x84];
        let pipeline = Arc::new(Mutex::new(Pipeline::new()));
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let connect = |id| {
            let pipeline = pipeline.clone();
            let addr = listener.local_addr().unwrap();
            async move {
                let socket = TcpStream::connect(addr).await.unwrap();
                let mut sender = ScreenSender::new(socket.into_split().1, ScreenCipher::ChaCha([7;32]), 2736, 800, false);
                sender.attach_diagnostics(pipeline, id);
                sender
            }
        };
        let mut sender = connect(1).await;
        let (tx, mut rx) = mpsc::unbounded_channel();
        let surface = TouchSurface::for_receiver(true, true, (2736,800), None, &pipeline);
        let source = Arc::new(Mutex::new((2560,744)));
        let mut down = TouchContact::Idle;
        let mut logged = 0;
        let mut touch = |pressed: bool, x: u16, y: u16| {
            let [xl,xh] = x.to_le_bytes();
            let [yl,yh] = y.to_le_bytes();
            handle_hid_report(&[0,pressed as u8,xl,xh,yl,yh], &tx, (2736,800),
                &surface, &source, &mut down, &mut logged);
            rx.try_recv().ok().map(|t| (t.action,t.x,t.y))
        };
        // The 2560x744 SPS overrides the sender's 2736x800 size hint (passthrough/fallback).
        let native = build_avcc(&[0x67,0x42,0x0,0x28,0xf4,0x1,0x40,0xb,0xff,0x2a], &[0x68,1]);
        sender.send_config(&native).await.unwrap();
        assert_eq!(touch(true,176,283), None);
        assert_eq!(touch(false,176,283), None);
        write_picture(&mut sender, &pipeline, &idr).await;
        assert_eq!(touch(true,176,283), Some((0,88,255)));
        assert_eq!(touch(true,2700,790), Some((2,2559,743)));
        assert_eq!(touch(false,2700,790), Some((1,2559,743)));
        for (x,y) in [(87,28), (88,27), (2648,28), (88,772)] {
            assert_eq!(touch(true,x,y), None);
            assert_eq!(touch(true,1368,400), None);
            assert_eq!(touch(false,1368,400), None);
        }
        assert_eq!(touch(true,88,28), Some((0,0,0)));
        assert_eq!(touch(false,2647,771), Some((1,2559,743)));

        // First config of the replacement sender is pending. A stale sender cannot publish again.
        let mut replacement = connect(2).await;
        sender.send_config(&native).await.unwrap();
        write_picture(&mut sender, &pipeline, &idr).await;
        assert_eq!(touch(true,176,283), None);
        assert_eq!(touch(false,176,283), None);
        // Without parseable SPS the header uses the sender's output size (full hardware stretch).
        let full = build_avcc(&[0x67,0x42,0,0x1f], &[0x68,1]);
        replacement.send_config(&full).await.unwrap();
        drop(sender);
        assert_eq!(touch(true,0,0), None);
        assert_eq!(touch(false,0,0), None);
        write_picture(&mut replacement, &pipeline, &idr).await;
        assert_eq!(touch(true,0,0), Some((0,0,0)));
        assert_eq!(touch(true,1368,400), Some((2,1280,372)));
        assert_eq!(touch(false,2735,799), Some((1,2559,743)));
        replacement.send_config(&native).await.unwrap();
        write_picture(&mut replacement, &pipeline, &idr).await;
        assert_eq!(touch(true,176,283), Some((0,88,255)));
        replacement.reset_source();
        assert_eq!(touch(false,0,0), Some((3,88,255)));
        assert_eq!(touch(true,176,283), None);
        replacement.send_config(&native).await.unwrap();
        assert_eq!(touch(true,176,283), None);
        assert_eq!(touch(false,176,283), None);
        *source.lock() = (1280,372);
        write_picture(&mut replacement, &pipeline, &idr).await;
        assert_eq!(touch(true,176,284), Some((0,44,128)));
        write_picture(&mut replacement, &pipeline, &idr).await;
        assert_eq!(touch(true,176,284), Some((2,44,128)));
        replacement.reset_source();
        replacement.send_config(&native).await.unwrap();
        write_picture(&mut replacement, &pipeline, &idr).await;
        // The canvas disappeared and returned before the next HID report.
        assert_eq!(touch(true,176,284), Some((3,44,128)));
        assert_eq!(touch(true,176,284), None);
        assert_eq!(touch(false,176,284), None);
        assert_eq!(touch(true,176,284), Some((0,44,128)));
    }

    #[test]
    fn single_touch_cancels_at_resource_loss_and_waits_for_physical_release() {
        use crate::consumer_hid::TouchSample;
        let mut modes = crate::modes::Modes::initial();
        modes.request_ui();
        let resource = Value::dict(vec![("resources", Value::array(vec![Value::dict(vec![
            ("resourceID", Value::int(1)), ("transferType", Value::int(3)),
            ("transferPriority", Value::int(500)), ("unborrowConstraint", Value::int(100)),
        ])]))]);
        let (tx, mut rx) = mpsc::unbounded_channel();
        let mut contact = TouchContact::Idle;
        let mut multi = TouchContacts::new(tx.clone());
        let mut grant = modes.screen_grant_generation();
        let mut logged = 0;
        let target = Arc::new(Mutex::new((1920, 720)));
        let mut handle = |modes: &crate::modes::Modes, pressed: Option<bool>| {
            let owned = sync_touch_grant(modes, &mut grant, &mut contact, &mut multi, &tx);
            if let Some(pressed) = pressed {
                handle_touch_sample(TouchSample { pressed, x: 88, y: 255 },
                    &tx, (1920, 720), &TouchSurface::Display, &target, &mut contact, &mut logged, owned, None);
            }
            rx.try_recv().ok().map(|t| (t.action, t.x, t.y))
        };

        assert_eq!(handle(&modes, Some(true)), Some((0, 88, 255)));
        assert!(modes.change(&resource));
        assert!(!modes.screen_owned());
        assert_eq!(handle(&modes, None), Some((3, 88, 255)));
        assert_eq!(handle(&modes, Some(true)), None);
        assert_eq!(handle(&modes, Some(false)), None);
        // A new finger placed while the car owns the main screen stays suppressed.
        assert_eq!(handle(&modes, Some(true)), None);
        modes.request_ui();
        assert!(modes.screen_owned());
        assert_eq!(handle(&modes, Some(true)), None);
        assert_eq!(handle(&modes, Some(false)), None);
        assert_eq!(handle(&modes, Some(true)), Some((0, 88, 255)));
        // Resource messages may both be applied before the dispatcher reads the next HID report.
        assert!(modes.change(&resource));
        modes.request_ui();
        assert!(modes.screen_owned());
        assert_eq!(handle(&modes, Some(false)), Some((3, 88, 255)));
        assert_eq!(handle(&modes, Some(true)), Some((0, 88, 255)));
        assert_eq!(handle(&modes, Some(false)), Some((1, 88, 255)));
    }

    async fn dispatch_receiver_commands(commands: impl IntoIterator<Item = (u64, Value)>) -> (Option<bool>, Vec<u32>) {
        use tokio::net::{TcpListener, TcpStream};
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let _peer = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (phone, _) = listener.accept().await.unwrap();
        let (rd, wr) = phone.into_split();
        let (control, _input) = RtspChannel::spawn(rd, wr, None);
        let info = Value::dict(vec![]);
        let source = crate::carlife::theme::ThemeSource::default();
        let theme = source.attach();
        let (events, inbound) = mpsc::unbounded_channel();
        let (keys, mut key_rx) = mpsc::unbounded_channel();
        let dispatcher = spawn_event_dispatcher(inbound, mpsc::unbounded_channel().1, Arc::new(|_| None),
            control, Arc::new(Mutex::new(crate::pipeline::Pipeline::new())), Default::default(), 0,
            Arc::new(Mutex::new(crate::modes::Modes::initial())), None, mpsc::unbounded_channel().0,
            keys, false, crate::consumer_hid::ConsumerHid::for_session(0, &info, "main"),
            crate::receiver_ui::LimitedUi::from_info(&info), Some(theme.clone()), Some("main".into()),
            (1920, 720), TouchSurface::Display, Arc::new(Mutex::new((1920, 720))), Arc::default());
        let start = std::time::Instant::now();
        for (ms, command) in commands {
            events.send(crate::rtsp::RtspMessage {
                first_line: "POST /command RTSP/1.0".into(), headers: Default::default(),
                received_at: start + Duration::from_millis(ms), response_order: 0, hid_screen_grant: None, screen_reset: None,
                main_audio_return: None, body: bplist::encode(&command),
            }).unwrap();
        }
        drop(events);
        tokio::time::timeout(Duration::from_secs(2), dispatcher).await.unwrap().unwrap();
        let usages = std::iter::from_fn(|| key_rx.try_recv().ok().map(|key| key.usage)).collect();
        (source.night(), usages)
    }

    #[tokio::test]
    async fn receiver_theme_dispatch_only_uses_main_ui_and_ignores_stale_updates() {
        let commands = [
            (1, "setNightMode", "main", 0),
            (3, "uiAppearanceUpdate", "main", 1),
            (2, "uiAppearanceUpdate", "main", 0),
            (4, "mapAppearanceUpdate", "main", 0),
            (5, "uiAppearanceUpdate", "cluster", 0),
            (6, "setNightMode", "main", 0),
        ].map(|(ms, kind, uuid, mode)| {
            let params = Value::dict(vec![("uuid", Value::str(uuid)), ("appearanceMode", Value::int(mode)),
                ("nightMode", Value::bool(mode == 1))]);
            (ms, Value::dict(vec![("type", Value::str(kind)), ("params", params)]))
        });
        assert_eq!(dispatch_receiver_commands(commands).await.0, Some(true));
    }

    #[tokio::test]
    async fn receiver_string_commands_dispatch_preserves_legacy_order_and_siri_edges() {
        let night = |top, nested| Value::dict(vec![("type", Value::str("setNightMode")), ("nightMode", Value::str(top)),
            ("params", Value::dict(vec![("nightMode", Value::str(nested))]))]);
        let siri = |action| Value::dict(vec![("type", Value::str("requestSiri")), ("siriAction", Value::int(3)),
            ("params", Value::dict(vec![("siriAction", Value::str(action))]))]);
        let (mode, keys) = dispatch_receiver_commands([
            (2, night("unknown", " NIGHT ")), (1, night("0", "day")),
            (3, siri("1")), (4, siri(" 2 ")), (5, siri("2.5")),
            (6, Value::dict(vec![("type", Value::str("requestSiri")), ("siriAction", Value::str("3"))])),
        ]).await;
        assert_eq!(mode, Some(true));
        assert_eq!(keys, vec![0x20001, 0x20002, 0x20003]);
        assert_eq!(dispatch_receiver_commands([(1, night("False", "night"))]).await.0, Some(false));
    }

    #[tokio::test]
    async fn queued_hid_does_not_click_after_the_event_reader_applies_a_take_and_return() {
        check_queued_hid_after_screen_change(false).await;
    }

    #[tokio::test]
    async fn queued_hid_does_not_click_after_the_viewport_changes_without_an_ownership_transfer() {
        check_queued_hid_after_screen_change(true).await;
    }

    async fn check_queued_hid_after_screen_change(change_viewport: bool) {
        use tokio::{io::{AsyncReadExt, AsyncWriteExt}, net::{TcpListener, TcpStream}};

        async fn request(peer: &mut TcpStream, cseq: i32, command: Value) {
            let body = bplist::encode(&command);
            let header = format!("POST /command RTSP/1.0\r\nCSeq: {cseq}\r\nContent-Length: {}\r\n\r\n", body.len());
            peer.write_all(header.as_bytes()).await.unwrap();
            peer.write_all(&body).await.unwrap();
            let result = tokio::time::timeout(Duration::from_secs(1), async {
                let mut buffer = Vec::new();
                let mut chunk = [0; 1024];
                loop {
                    let bytes = peer.read(&mut chunk).await.unwrap();
                    assert!(bytes > 0);
                    buffer.extend_from_slice(&chunk[..bytes]);
                    if let Some(reply) = crate::rtsp::parse_rtsp_messages(&mut buffer).unwrap().pop() {
                        break reply;
                    }
                }
            }).await.unwrap();
            assert_eq!(result.cseq(), Some(cseq));
            assert_eq!(result.status(), 200);
        }

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let _control_peer = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (phone, _) = listener.accept().await.unwrap();
        let (read, write) = phone.into_split();
        let (control, _control_input) = RtspChannel::spawn(read, write, None);
        let mut peer = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (phone, _) = listener.accept().await.unwrap();
        let (read, write) = phone.into_split();
        let modes = Arc::new(Mutex::new(crate::modes::Modes::initial()));
        modes.lock().request_ui();
        let pipeline = Arc::new(Mutex::new(crate::pipeline::Pipeline::new()));
        pipeline.lock().set_screen_config_size(Some((1920, 720)));
        let reply_pipeline = pipeline.clone();
        let reply_modes = modes.clone();
        let reply: crate::rtsp::CommandReply = Arc::new(move |message| {
            let command = bplist::parse(&message.body).ok()?;
            let mut modes = reply_modes.lock();
            capture_hid_screen_grant(message, &command, &modes, &reply_pipeline);
            if command.get("type").and_then(Value::as_str) == Some("requestUI") { modes.request_ui(); }
            modes.response(&command, &Default::default()).map(|reply| reply.body)
        });
        let (_event, mut inbound) = control.spawn_event(read, write, Some(reply.clone()), Arc::new(|_, _| {}));
        let report = |pressed, x| Value::dict(vec![
            ("type", Value::str("hidSendReport")), ("hidReport", Value::Data(vec![pressed, x, 0, 100, 0])),
        ]);
        request(&mut peer, 1, report(1, 20)).await;
        request(&mut peer, 2, report(0, 20)).await;
        if change_viewport {
            let mut pipeline = pipeline.lock();
            pipeline.set_screen_config_size(None);
            pipeline.set_screen_config_size(Some((1920, 720)));
        } else {
            request(&mut peer, 3, Value::dict(vec![
            ("type", Value::str("changeModes")), ("params", Value::dict(vec![("resources", Value::array(vec![Value::dict(vec![
                ("resourceID", Value::int(1)), ("transferType", Value::int(3)),
                ("transferPriority", Value::int(500)), ("unborrowConstraint", Value::int(100)),
            ])]))])),
        ])).await;
        assert!(!modes.lock().screen_owned());
        request(&mut peer, 4, report(1, 30)).await;
        request(&mut peer, 5, Value::dict(vec![("type", Value::str("requestUI"))])).await;
        assert!(modes.lock().screen_owned());
            request(&mut peer, 6, report(0, 30)).await;
        }
        request(&mut peer, 7, report(1, 40)).await;
        request(&mut peer, 8, report(0, 40)).await;

        if change_viewport {
            // A second control channel can finish delivering an old UP after the new DOWN.
            let old_down = inbound.recv().await.unwrap();
            let old_up = inbound.recv().await.unwrap();
            let new_down = inbound.recv().await.unwrap();
            let new_up = inbound.recv().await.unwrap();
            let (tx, reordered) = mpsc::unbounded_channel();
            for event in [old_down, old_up.clone(), new_down, old_up, new_up] { tx.send(event).unwrap(); }
            inbound = reordered;
        }

        // The dispatcher first sees the old HID messages after the newer grant is already live.
        let (_ui, ui_rx) = mpsc::unbounded_channel();
        let (touch, mut touch_rx) = mpsc::unbounded_channel();
        let (keys, _key_rx) = mpsc::unbounded_channel();
        let info = Value::dict(vec![]);
        let surface = TouchSurface::for_receiver(change_viewport, false, (1920, 720), None, &pipeline);
        let dispatcher = spawn_event_dispatcher(inbound, ui_rx, reply, control, pipeline,
            crate::cluster_screen::Commands::default(), 0, modes, None, touch, keys, true,
            crate::consumer_hid::ConsumerHid::for_session(0, &info, "main"),
            crate::receiver_ui::LimitedUi::from_info(&info), None, Some("main".into()),
            (1920, 720), surface, Arc::new(Mutex::new((1920, 720))), Arc::default());
        for action in [0, 1] {
            let input = tokio::time::timeout(Duration::from_secs(1), touch_rx.recv()).await.unwrap().unwrap();
            assert_eq!((input.action, input.x, input.y), (action, 40, 100));
        }
        assert!(touch_rx.try_recv().is_err());
        dispatcher.abort();
    }

    #[test]
    fn force_fill_touch_tracks_the_written_config_across_source_fallback() {
        let pipeline = Arc::new(Mutex::new(crate::pipeline::Pipeline::new()));
        let display = (2736, 800);
        let source = (1920, 560);
        let surface = TouchSurface::for_receiver(true, true, display, None, &pipeline);
        pipeline.lock().set_screen_config_size(Some(display));
        let full = surface.mapping(display, source).unwrap();
        let point = full.point(0, 2735, 799);
        assert_eq!((point.x, point.y), (1919, 559));
        pipeline.lock().set_screen_config_size(None);
        assert!(surface.mapping(display, source).is_none());
        pipeline.lock().set_screen_config_size(Some(source));
        let centered = surface.mapping(display, source).unwrap();
        assert_ne!(full.config_generation, centered.config_generation);
        assert!(!centered.contains(407, 120));
        let point = centered.point(0, 408, 120);
        assert_eq!((point.x, point.y), (0, 0));
    }

    #[test]
    fn carwith_viewport_uses_the_actual_canvas_on_head_units_and_keeps_desktop_geometry() {
        let pipeline = Arc::new(Mutex::new(crate::pipeline::Pipeline::new()));
        pipeline.lock().set_screen_config_size(Some((2560,744)));
        for (carwith, centers, reported_display, expected) in [
            (false, false, (2736,800), (0,0,2736,800)),
            (true, false, (2736,800), (0,0,2736,800)),
            (true, true, (2736,800), (88,28,2560,744)),
            (true, true, (0,0), (0,0,2736,800)),
        ] {
            let surface = TouchSurface::for_receiver(carwith, centers, reported_display, None, &pipeline);
            assert_eq!(surface.mapping((2736,800), (1280,720)).map(|mapping| mapping.viewport), Some(expected));
        }
        for (model, centers) in [("MGU-55", true), ("MGU-86", false), ("MB_D-PP", false)] {
            let info = Value::dict(vec![("model", Value::str(model))]);
            assert_eq!(receiver_centers_carwith(&info), centers);
        }
        let surface = TouchSurface::for_receiver(true, true, (0,0), Some((10,20,1610,920)), &pipeline);
        assert_eq!(surface.mapping((1920,1080), (1280,720)).map(|mapping| mapping.viewport), Some((10,20,1600,900)));
    }
    #[test]
    fn media_latency_diagnostics_preserve_raw_values_and_mark_missing_entries() {
        let info = Value::dict(vec![("audioLatencies", Value::array(vec![
            Value::dict(vec![("type", Value::int(100)), ("audioType", Value::str("default")),
                ("outputLatencyMicros", Value::int(72_000))]),
            Value::dict(vec![("type", Value::int(102)), ("audioType", Value::str("media")),
                ("outputLatencyMicros", Value::int(214_000))]),
            Value::dict(vec![("streamType", Value::int(103)), ("audioType", Value::str("MEDIA"))]),
            Value::dict(vec![("type", Value::int(103)), ("audioType", Value::str("media")),
                ("outputLatencyMicros", Value::int(0))]),
        ]))]);
        let lines = media_info_latency_lines(31, "session_info", &info);
        assert_eq!(lines, [
            "AUDIO-LATENCY: RTSP#31 INFO source=session_info type=100 audioType=media outputLatencyMicros=missing_entry",
            "AUDIO-LATENCY: RTSP#31 INFO source=session_info type=102 audioType=media outputLatencyMicros=214000",
            "AUDIO-LATENCY: RTSP#31 INFO source=session_info type=103 audioType=media outputLatencyMicros=missing_field,0",
        ]);
        assert!(media_info_latency_lines(32, "fallback_error", &Value::dict(vec![])).iter()
            .all(|line| line.contains("RTSP#32 INFO source=fallback_error") && line.ends_with("missing_entry")));
    }

    #[test]
    fn media_setup_uses_declared_latency_or_200_ms_for_all_main_streams() {
        let entry = |kind, role, micros| Value::dict(vec![
            ("type", Value::int(kind)), ("audioType", Value::str(role)),
            ("outputLatencyMicros", Value::int(micros)),
        ]);
        let info = Value::dict(vec![("audioLatencies", Value::array(vec![
            entry(100, "speechRecognition", 900_000),
            entry(101, "media", 750_000),
            entry(100, "media", 350_900),
            entry(102, "media", 35_000),
            entry(103, "media", 410_000),
        ]))]);
        use AudioCodec::*;
        for (codec, expected) in [(Aac, 35), (Aac441, 35),
            (Pcm, 350), (Pcm441, 350), (BufferedAac, 410)] {
            let body = bplist::parse(&build_audio_setup_for_codec(42, media_latency_ms(&info, codec), codec)).unwrap();
            let stream = &body.get("streams").unwrap().as_array().unwrap()[0];
            assert_eq!(stream.get("audioLatencyMs").and_then(Value::as_int), Some(expected), "{codec:?}");
            assert_eq!(stream.get("audioType").and_then(Value::as_str), Some("media"));
            assert_eq!(media_latency_ms(&Value::dict(vec![]), codec), 200);
        }
        let larger = Value::dict(vec![("audioLatencies", Value::array(vec![entry(103, "media", 1_500_000)]))]);
        assert_eq!(media_latency_ms(&larger, AudioCodec::BufferedAac), 1500);
        let invalid = Value::dict(vec![("audioLatencies", Value::array(vec![entry(100, "media", -500_000)]))]);
        assert_eq!(media_latency_ms(&invalid, AudioCodec::Pcm), 200);
        let zero = Value::dict(vec![("audioLatencies", Value::array(vec![entry(100, "media", 0)]))]);
        assert_eq!(media_latency_ms(&zero, AudioCodec::Pcm), 200);
    }

    #[test]
    fn main_media_uses_positive_latency_with_200_ms_fallback_for_zero() {
        let info = |model, pcm_latency| Value::dict(vec![
            ("model", Value::str(model)),
            ("audioLatencies", Value::array(vec![
                Value::dict(vec![("type", Value::int(100)), ("outputLatencyMicros", Value::int(pcm_latency))]),
                Value::dict(vec![("type", Value::int(102)), ("outputLatencyMicros", Value::int(0))]),
                Value::dict(vec![("type", Value::int(103)), ("outputLatencyMicros", Value::int(0))]),
            ])),
        ]);
        let winplay = info("WinPlay", 0);
        assert_eq!(media_latency_ms(&winplay, AudioCodec::Pcm), 200);
        assert_eq!(media_latency_ms(&winplay, AudioCodec::Pcm441), 200);
        assert_eq!(media_latency_ms(&info("WINPLAY", 135_000), AudioCodec::Pcm), 135);
        assert_eq!(media_latency_ms(&info("DiPlay", 0), AudioCodec::Pcm), 200);
        assert_eq!(media_latency_ms(&info("MGU-55", 0), AudioCodec::Pcm), 200);
        assert_eq!(media_latency_ms(&info("BMW", 950), AudioCodec::Pcm), 200);
        assert_eq!(media_latency_ms(&winplay, AudioCodec::Aac), 200);
        assert_eq!(media_latency_ms(&winplay, AudioCodec::BufferedAac), 200);
    }

    #[test]
    fn media_latency_matches_rate_sample_size_channels_and_compression() {
        let entry = |kind, conditions: &[(&str, i64)], micros| {
            let mut fields = vec![("type", Value::int(kind)), ("audioType", Value::str("media")),
                ("outputLatencyMicros", Value::int(micros))];
            fields.extend(conditions.iter().map(|&(key, value)| (key, Value::int(value))));
            Value::dict(fields)
        };
        let info = Value::dict(vec![("audioLatencies", Value::array(vec![
            entry(102, &[("sr", 44_100), ("ss", 16), ("ch", 2), ("ct", 4)], 510_000),
            entry(102, &[("ss", 24)], 520_000),
            entry(102, &[("ch", 1)], 530_000),
            entry(102, &[("ct", 1)], 540_000),
            entry(102, &[("sr", 48_000), ("ss", 16), ("ch", 2), ("ct", 4)], 550_000),
            entry(100, &[("ct", 4)], 560_000),
            entry(100, &[("ct", 1), ("ss", 16)], 570_000),
            entry(103, &[("ct", 8)], 2_100_000),
            entry(103, &[("ct", 4)], 1_400_000),
        ]))]);
        for (codec, expected) in [
            (AudioCodec::Aac441, 510), (AudioCodec::Aac, 550),
            (AudioCodec::Pcm, 570), (AudioCodec::BufferedAac, 1400),
        ] {
            let setup = bplist::parse(&build_audio_setup_for_codec(42, media_latency_ms(&info, codec), codec)).unwrap();
            let stream = &setup.get("streams").unwrap().as_array().unwrap()[0];
            assert_eq!(stream.get("audioLatencyMs").and_then(Value::as_int), Some(expected), "{codec:?}");
        }
    }

    #[test]
    fn media_latency_uses_first_matching_entry_with_optional_selectors() {
        let info = Value::dict(vec![("audioLatencies", Value::array(vec![
            Value::dict(vec![("sr", Value::str("48000")), ("outputLatencyMicros", Value::int(800_000))]),
            Value::dict(vec![("audioType", Value::str("default")), ("outputLatencyMicros", Value::int(700_000))]),
            Value::dict(vec![("ch", Value::int(2)), ("outputLatencyMicros", Value::int(600_000))]),
            Value::dict(vec![("type", Value::int(100)), ("audioType", Value::str("media")),
                ("sr", Value::int(48_000)), ("outputLatencyMicros", Value::int(500_000))]),
        ]))]);
        assert_eq!(media_latency_ms(&info, AudioCodec::Pcm), 600);
    }

    #[test]
    fn media_latency_ignores_conflicting_stream_aliases_and_invalid_values() {
        let info = Value::dict(vec![("audioLatencies", Value::array(vec![
            Value::dict(vec![("type", Value::int(100)), ("streamType", Value::int(102)),
                ("outputLatencyMicros", Value::int(800_000))]),
            Value::dict(vec![("type", Value::int(100)), ("outputLatencyMicros", Value::int(-1))]),
            Value::dict(vec![("type", Value::int(100)), ("outputLatencyMicros", Value::str("900000"))]),
            Value::dict(vec![("streamType", Value::int(100)), ("outputLatencyMicros", Value::int(0))]),
        ]))]);
        assert_eq!(media_latency_ms(&info, AudioCodec::Pcm), 200);
        assert_eq!(media_latency_ms(&info, AudioCodec::Aac), 200);
    }

    #[test]
    fn pcm_setup_with_no_declared_latency_preserves_wire_format() {
        let codec = AudioCodec::Pcm;
        let body = bplist::parse(&build_audio_setup_for_codec(42, media_latency_ms(&Value::dict(vec![]), codec), codec)).unwrap();
        let stream = &body.get("streams").unwrap().as_array().unwrap()[0];
        assert_eq!(stream.get("audioLatencyMs").and_then(Value::as_int), Some(200));
        assert_eq!(stream.get("spf").and_then(Value::as_int), Some(352));
        assert_eq!(stream.get("audioFormat").and_then(Value::as_int), Some(1 << 15));
        assert_eq!(stream.get("streamConnectionID").and_then(Value::as_int), Some(42));
    }
    #[tokio::test(start_paused = true)]
    async fn carwith_media_init_orders_only_declared_matching_output_rates() {
        use AudioCodec::*;
        let formats = |aac,pcm| Value::dict(vec![("audioFormats",Value::array(vec![
            Value::dict(vec![("type",Value::int(102)),("audioType",Value::str("media")),
                ("audioOutputFormats",Value::int(aac)),("audioInputFormats",Value::int(1<<22))]),
            Value::dict(vec![("type",Value::int(100)),("audioType",Value::str("media")),
                ("audioOutputFormats",Value::int(pcm))]),
        ]))]);
        let both=formats((1<<22)|(1<<23),1<<15);
        let (tx,rx)=tokio::sync::watch::channel(None);
        let (plan,())=tokio::join!(media_setup_candidates(&both,"auto",false,true,Some(&rx)),async {
            tokio::time::sleep(Duration::from_millis(100)).await;
            tx.send_replace(Some(44100));
        });
        assert_eq!(plan, [Aac441,Pcm,Aac]);
        assert_eq!(media_setup_candidates(&formats(1<<23,0),"auto",false,true,Some(&rx)).await,[Aac]);
        assert_eq!(media_setup_candidates(&formats(1<<23,1<<11),"pcm",false,true,Some(&rx)).await,[Pcm441]);
        assert_eq!(media_setup_candidates(&both,"pcm",false,true,Some(&rx)).await,[Pcm]);
        tx.send_replace(Some(48000));
        assert_eq!(media_setup_candidates(&both,"auto",true,true,Some(&rx)).await,[Aac,Pcm,Aac441]);
        tx.send_replace(None);
        assert_eq!(media_setup_candidates(&both,"auto",false,true,Some(&rx)).await,[Pcm,Aac,Aac441]);
        assert_eq!(media_setup_candidates(&both,"auto",false,true,None).await,[Pcm,Aac,Aac441]);
    }

    #[test]
    fn nbt_selects_only_declared_output_and_setup_matches_encoder_rate() {
        let info=Value::dict(vec![("audioFormats",Value::array(vec![
            Value::dict(vec![("type",Value::int(102)),("audioType",Value::str("media")),
                ("audioOutputFormats",Value::int((1<<22)|(1<<23)))]),
            Value::dict(vec![("type",Value::int(100)),("audioType",Value::str("media")),
                ("audioOutputFormats",Value::int(1<<15))]),
        ]))]);
        assert_eq!(nbt_audio_candidates(&info,"auto"),vec![AudioCodec::Aac441,AudioCodec::Aac,AudioCodec::Pcm]);
        assert_eq!(nbt_audio_candidates(&info,"pcm"),vec![AudioCodec::Pcm]);
        assert!(nbt_audio_candidates(&Value::dict(vec![]),"auto").is_empty());
        let input=Value::dict(vec![("audioFormats",Value::array(vec![Value::dict(vec![
            ("type",Value::int(102)),("audioType",Value::str("media")),("audioInputFormats",Value::int(1<<22))])]))]);
        assert!(nbt_audio_candidates(&input,"auto").is_empty());
        for codec in [AudioCodec::Aac441,AudioCodec::Aac] {
            let setup=bplist::parse(&build_audio_setup_for_codec(42,0,codec)).unwrap();
            let stream=&setup.get("streams").unwrap().as_array().unwrap()[0];
            for (key,value) in [("type",102),("sr",codec.rate() as i64),("audioFormat",codec.format()),("spf",1024),("ct",4)] {
                assert_eq!(stream.get(key).and_then(Value::as_int),Some(value));
            }
        }
        assert_eq!(audio_candidates(&info, "auto", false), [AudioCodec::Pcm, AudioCodec::Aac, AudioCodec::Aac441]);
        assert_eq!(audio_candidates(&info, "auto", true), [AudioCodec::Pcm, AudioCodec::Aac, AudioCodec::Aac441]);
    }
    #[test]
    fn aac_setup_and_candidates_follow_declared_media_output_before_pcm_default() {
        let format=|kind,audio_type,bits| Value::dict(vec![("type",Value::int(kind)),
            ("audioType",Value::str(audio_type)),("audioOutputFormats",Value::int(bits))]);
        let info=|formats| Value::dict(vec![("audioFormats",Value::array(formats))]);
        let aac_only=info(vec![format(102,"media",1<<23)]);
        assert_eq!(audio_candidates(&aac_only,"auto",false),vec![AudioCodec::Aac,AudioCodec::Pcm]);
        assert_eq!(audio_candidates(&aac_only,"auto",true),vec![AudioCodec::Aac]);
        assert_eq!(audio_candidates(&aac_only,"pcm",false),vec![AudioCodec::Aac]);
        assert_eq!(audio_candidates(&aac_only,"pcm",true),vec![AudioCodec::Aac]);
        assert_eq!(audio_candidates(&aac_only,"aac",false),vec![AudioCodec::Aac,AudioCodec::Pcm]);
        assert_eq!(audio_candidates(&info(vec![format(102,"telephony",1<<23)]),"auto",true),vec![]);
        assert_eq!(audio_candidates(&info(vec![format(100,"media",1<<23)]),"auto",true),vec![]);
        assert_eq!(audio_candidates(&info(vec![]),"auto",false),vec![AudioCodec::Pcm]);
        let setup=bplist::parse(&build_audio_setup_for_codec(42,250,AudioCodec::Aac)).unwrap();
        let stream=&setup.get("streams").unwrap().as_array().unwrap()[0];
        for (key,value) in [("type",102),("audioFormat",1<<23),("spf",1024),("ct",4),("sr",48000)] {
            assert_eq!(stream.get(key).and_then(Value::as_int),Some(value));
        }
    }

    #[test]
    fn automatic_legacy_media_accepts_only_same_row_output_at_supported_rates() {
        use AudioCodec::*;
        let format = |kind, role, direction, bits| Value::dict(vec![
            ("type", Value::int(kind)), ("audioType", Value::str(role)), (direction, Value::int(bits)),
        ]);
        let info = Value::dict(vec![("audioFormats", Value::array(vec![
            format(102, "media", "audioInputFormats", 1 << 23),
            format(102, "default", "audioOutputFormats", 1 << 23),
            format(101, "media", "audioOutputFormats", 1 << 23),
            format(102, "media", "audioOutputFormats", -1),
            format(100, "media", "audioOutputFormats", 1 << 11),
            format(102, "media", "audioOutputFormats", 1 << 22),
        ]))]);
        assert_eq!(audio_candidates(&info, "auto", false), [Pcm441, Aac441, Pcm]);
        assert_eq!(audio_candidates(&info, "auto", true), [Pcm441, Aac441]);
    }
    #[test]
    fn desktop_info_overrides_bmw_bootstrap_without_weakening_real_car_grants() {
        for key in ["name", "model", "manufacturer"] {
            for identity in ["DiPlay", "WINPLAY"] {
                assert!(!use_box_bootstrap(true, &Value::dict(vec![(key, Value::str(identity))])));
            }
        }
        assert!(use_box_bootstrap(true, &Value::dict(vec![])));
        assert!(use_box_bootstrap(true, &Value::dict(vec![("manufacturer", Value::str("BMW"))])));
        assert!(!use_box_bootstrap(false, &Value::dict(vec![])));
    }
    #[test]
    fn motorcycle_keeps_box_bootstrap_without_requesting_bluetooth_handoff() {
        let info = Value::dict(vec![("model", Value::str("Angle"))]);
        let box_bootstrap = use_box_bootstrap(true, &info);
        assert!(box_bootstrap);
        assert!(!should_request_bluetooth_handoff(box_bootstrap, false, true));
        assert!(should_request_bluetooth_handoff(box_bootstrap, false, false));
        assert!(!should_request_bluetooth_handoff(box_bootstrap, true, false));
        assert!(!should_request_bluetooth_handoff(false, false, false));
    }
    #[test]
    fn bluetooth_credential_key_stays_stable_when_receiver_ip_changes() {
        assert_eq!(credential_tag(Some("bt_aabbccddee01"), "172_16_1_1"), "bt_aabbccddee01");
        assert_eq!(credential_tag(Some("bt_aabbccddee01"), "192_168_1_1"), "bt_aabbccddee01");
        assert_ne!(credential_tag(Some("bt_aabbccddee02"), "192_168_1_1"), "bt_aabbccddee01");
        assert_eq!(credential_tag(Some("../../other"), "receiver_pk"), "receiver_pk");
    }
    #[test]
    fn only_explicitly_absent_pairing_on_an_unpaired_receiver_allows_legacy_transport() {
        for status in [None, Some(200), Some(400), Some(403), Some(455), Some(500)] {
            assert!(!permits_legacy_pairing("generic", Some(1), status, false));
        }
        for status in [404, 405, 501] {
            assert!(permits_legacy_pairing("generic", Some(1), Some(status), false));
            assert!(!permits_legacy_pairing("generic", Some(1), Some(status), true));
            assert!(!permits_legacy_pairing("generic", None, Some(status), false));
            assert!(!permits_legacy_pairing("generic", Some(1 << 38), Some(status), false));
            for profile in ["bmw_id85", "bmw_id6", "bmw_id9", "mercedes_mbux", "audi_mib3", "winplay"] {
                assert!(!permits_legacy_pairing(profile, Some(1), Some(status), false));
            }
        }
    }

    #[test]
    fn previous_records_can_attempt_verify_before_setup_without_sap() {
        assert!(legacy_pairing_migration(true, true, false));
        assert!(!legacy_pairing_migration(true, false, false));
        assert!(!legacy_pairing_migration(true, true, true));
        assert!(!legacy_pairing_migration(false, true, false));
    }

    #[test]
    fn legacy_receiver_key_requires_bluetooth_history_or_its_own_marker() {
        let identity = std::env::temp_dir().join(format!("legacy-receiver-{}", uuid::Uuid::new_v4()));
        let identity = identity.to_str().unwrap();
        let key = [18u8; 32];
        let other = [19u8; 32];
        let ip_marker = format!("{identity}.paired-172_16_1_1");
        let key_marker = format!("{identity}.paired-{}", receiver_key_tag(&key));
        std::fs::write(&ip_marker, b"1").unwrap();
        assert!(!legacy_key_matches(identity, &key, false));
        assert!(legacy_key_matches(identity, &key, true));
        std::fs::write(&key_marker, b"1").unwrap();
        assert!(legacy_key_matches(identity, &key, false));
        assert!(!legacy_key_matches(identity, &other, false));
        std::fs::remove_file(ip_marker).unwrap();
        std::fs::remove_file(key_marker).unwrap();
    }

    #[tokio::test]
    async fn missing_migration_key_cleans_non_id9_session_before_retrying() {
        use super::shutdown_tests::{pair, read_request_with_timeout};
        use tokio::io::AsyncWriteExt;
        let (control, mut peer) = pair().await;
        let mut cleanup = crate::negotiation_cleanup::NegotiationCleanup::new(control.clone(), false);
        cleanup.accepted();
        let retry = tokio::spawn(async move {
            let mut pending = Some(cleanup);
            let allowed = should_retry_legacy_pairing(Some(MIGRATION_KEY_UNAVAILABLE), &mut pending).await;
            (allowed, pending.is_none(), control.is_closed())
        });
        let request = read_request_with_timeout(&mut peer, Duration::from_millis(500)).await;
        assert_eq!(request.first_line, "TEARDOWN / RTSP/1.0");
        peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\n\r\n", request.cseq().unwrap()).as_bytes()).await.unwrap();
        assert_eq!(retry.await.unwrap(), (true, true, true));
    }

    #[tokio::test(start_paused = true)]
    async fn early_ctrl_waits_only_for_pending_proof_and_claims_once() {
        use std::sync::atomic::{AtomicUsize, Ordering};
        use tokio::time::Instant;
        struct Proof {
            ready_at: Instant,
            claims: AtomicUsize,
        }
        impl SocketProvider for Proof {
            fn pairing_recovery_pending(&self) -> bool { Instant::now() < self.ready_at }
            fn pairing_recovery_allowed(&self, begin: bool, wifi_id: u64) -> bool {
                assert!(begin && wifi_id == 0 && !self.pairing_recovery_pending());
                self.claims.fetch_add(1, Ordering::Relaxed) == 0
            }
            fn open_tcp(&self, _: &str, _: u16, _: u32) -> Option<TcpStream> { panic!("unexpected dial") }
            fn open_udp(&self, _: &str, _: u16) -> Option<UdpSocket> { panic!("unexpected UDP") }
        }
        for ms in [0, 275, 1500, 1501] {
            let now = Instant::now();
            let proof = Proof { ready_at: now + Duration::from_millis(ms), claims: AtomicUsize::new(0) };
            let shutdown = crate::shutdown::EngineShutdown::new();
            assert_eq!(begin_pairing_recovery(&proof, &shutdown).await, ms <= 1500);
            assert_eq!(proof.claims.load(Ordering::Relaxed), usize::from(ms <= 1500));
            assert!(now.elapsed() <= Duration::from_millis(1500));
            if ms == 0 { assert!(now.elapsed().is_zero()); }
        }
        let proof = Proof { ready_at: Instant::now() + Duration::from_millis(300), claims: AtomicUsize::new(0) };
        let shutdown = crate::shutdown::EngineShutdown::new();
        let (allowed, ()) = tokio::join!(begin_pairing_recovery(&proof, &shutdown), async {
            tokio::time::sleep(Duration::from_millis(120)).await;
            shutdown.request(false);
        });
        assert!(!allowed);
        assert_eq!(proof.claims.load(Ordering::Relaxed), 0);
    }

    #[tokio::test(start_paused = true)]
    async fn late_wifi_pairing_recovery_waits_once_and_rechecks_proof_before_commit() {
        use super::shutdown_tests::pair;
        use crate::wifi_iap2::tests::{OUTPUT_TEST_LOCK, set_handoff_session, receive_first_byte, reach_handoff_barrier};
        const ID: u64 = 120;
        struct Proof(&'static str);
        impl SocketProvider for Proof {
            fn pairing_recovery_bluetooth(&self) -> bool {
                if self.0 == "race" { receive_first_byte(ID); }
                true
            }
            fn pairing_recovery_allowed(&self, begin: bool, id: u64) -> bool {
                assert!(!begin && id == ID && crate::wifi_iap2::transport_ready(id));
                if self.0 == "reset" { crate::wifi_iap2::mark_ready(id, false); }
                self.0 != "wrong_key"
            }
            fn open_tcp(&self, _: &str, _: u16, _: u32) -> Option<TcpStream> { unreachable!() }
            fn open_udp(&self, _: &str, _: u16) -> Option<UdpSocket> { unreachable!() }
        }
        let _guard = OUTPUT_TEST_LOCK.lock();
        for case in ["silent", "late", "race", "wrong_key", "reset", "timeout", "stop", "replaced", "normal",
            "reset_during_wait", "reset_after_proof"] {
            let (control, _peer) = pair().await;
            let shutdown = crate::shutdown::EngineShutdown::new();
            set_handoff_session(ID);
            if !matches!(case, "silent" | "race") { receive_first_byte(ID); }
            let link = crate::wifi_iap2::PairingLink::capture(ID).unwrap();
            let normal = matches!(case, "normal" | "reset_after_proof");
            if normal { reach_handoff_barrier(ID); }
            if case == "reset_after_proof" { crate::wifi_iap2::tests::restart_ready_link(ID); }
            let writes = std::cell::Cell::new(0);
            let start = tokio::time::Instant::now();
            let proof = Proof(case);
            let (result, ()) = tokio::join!(
                finish_pairing_recovery(!normal, link, &proof, &control, &shutdown, || {
                    writes.set(writes.get() + 1);
                    Ok(())
                }),
                async {
                    if normal || matches!(case, "silent" | "timeout") { return; }
                    tokio::time::sleep(Duration::from_millis(300)).await;
                    match case {
                        "stop" => { shutdown.request(false); }
                        "replaced" => set_handoff_session(ID + 1),
                        "reset_during_wait" => crate::wifi_iap2::tests::restart_ready_link(ID),
                        _ => reach_handoff_barrier(ID),
                    }
                }
            );
            let success = matches!(case, "silent" | "late" | "race" | "normal");
            assert_eq!(result.is_ok(), success, "{case}: {result:?}");
            assert_eq!(writes.get(), usize::from(success), "{case}");
            if case == "timeout" { assert_eq!(start.elapsed(), PAIRING_WIFI_WAIT); }
            else { assert!(start.elapsed() < Duration::from_secs(1), "{case}"); }
        }
        set_handoff_session(0);
    }

    #[test]
    fn bluetooth_recovery_needs_both_missing_keys_matching_proofs_and_a_silent_peer() {
        use crate::wifi_iap2::tests::{OUTPUT_TEST_LOCK, set_handoff_session};
        let _guard = OUTPUT_TEST_LOCK.lock();
        set_handoff_session(119);
        let info = Value::dict(vec![("name", Value::str("receiver"))]);
        let with_key = Value::dict(vec![("pk", Value::Data(vec![1; 32]))]);
        let malformed = Value::dict(vec![("pk", Value::Data(vec![]))]);
        assert!(can_recover_over_bluetooth(true, &info, true, 119, || true));
        assert!(!can_recover_over_bluetooth(true, &info, true, 119, || false));
        assert!(!can_recover_over_bluetooth(false, &info, true, 119, || true));
        for invalid in [&with_key, &malformed, &Value::dict(vec![])] {
            assert!(!can_recover_over_bluetooth(true, invalid, true, 119, || true));
        }
        assert!(!can_recover_over_bluetooth(true, &info, false, 119, || true));
        assert!(!can_recover_over_bluetooth(true, &info, true, 118, || true));
        set_handoff_session(0);
    }

    #[test]
    fn recovery_requires_a_pinned_physical_receiver_independent_of_early_key_discovery() {
        let mut p = buffered_profile_params_for_test();
        let pin = PairingPin { key: [42; 32], mfi: false };
        let absent = Value::dict(vec![("model", Value::str("test"))]);
        let valid = Value::dict(vec![("pk", Value::Data(pin.key.to_vec()))]);
        let invalid = Value::dict(vec![("pk", Value::Data(vec![42; 31]))]);
        for profile in ["bmw_id6", "generic", "gm_cadillac"] {
            p.head_unit_profile = profile.to_string();
            for info in [None, Some(&absent), Some(&valid)] {
                assert!(can_recover_pairing(&p, info, Some(&pin), true));
            }
            for info in [Some(&invalid), Some(&Value::dict(vec![])), Some(&Value::int(1))] {
                assert!(!can_recover_pairing(&p, info, Some(&pin), true));
            }
        }
        assert!(!can_recover_pairing(&p, Some(&absent), None, true));
        assert!(!can_recover_pairing(&p, Some(&absent), Some(&pin), false));
        p.desktop_receiver = true;
        assert!(!can_recover_pairing(&p, Some(&absent), Some(&pin), true));
        p.desktop_receiver = false;
        p.receiver_previously_connected = false;
        assert!(!can_recover_pairing(&p, Some(&absent), Some(&pin), true));
        assert!(recovery_info_matches(&absent, &pin.key, false));
        assert!(!recovery_info_matches(&absent, &pin.key, true));
        for advertised in [true, false] {
            assert!(recovery_info_matches(&valid, &pin.key, advertised));
            assert!(!recovery_info_matches(&valid, &[1; 32], advertised));
            assert!(!recovery_info_matches(&invalid, &pin.key, advertised));
        }
    }

    #[test]
    fn recovery_does_not_replace_a_newer_pin_or_recreate_a_reset_marker() {
        let path = std::env::temp_dir().join(format!("hypercar-recovery-{}", uuid::Uuid::new_v4()));
        let old = PairingPin { key: [1; 32], mfi: true };
        let new = PairingPin { key: [2; 32], mfi: false };
        save_pairing_marker(&path, Some(&old)).unwrap();
        assert!(save_pairing_marker(&path, Some(&new)).is_err());
        write_pairing_marker(&path, Some(&new), Some(&old)).unwrap();
        assert!(write_pairing_marker(&path, Some(&old), Some(&old)).is_err());
        assert!(read_pairing_pin(&path).unwrap() == Some(new));
        std::fs::remove_file(&path).unwrap();
        assert!(write_pairing_marker(&path, Some(&old), Some(&old)).is_err());
        assert!(!path.exists());
    }

    #[test]
    fn legacy_migration_checks_the_original_receiver_proof_and_a_fresh_key() {
        let receiver = crate::crypto::Ed25519KeyPair::generate();
        let transcript = vec![0x42; 68];
        let proof = crate::pairing::ReceiverProof::new(b"car".to_vec(), transcript.clone(), receiver.sign(&transcript).to_vec());
        let info = |key: &[u8]| Value::dict(vec![("pk", Value::Data(key.to_vec()))]);
        assert_eq!(finish_legacy_migration(&proof, &info(&receiver.public), true).unwrap(), receiver.public);
        assert_eq!(finish_legacy_migration(&proof, &info(&receiver.public), false).unwrap_err(), MIGRATION_KEY_UNAVAILABLE);
        assert_eq!(finish_legacy_migration(&proof, &Value::dict(vec![]), true).unwrap_err(), MIGRATION_KEY_UNAVAILABLE);
        for wrong in [vec![0; 31], crate::crypto::Ed25519KeyPair::generate().public.to_vec()] {
            assert_eq!(finish_legacy_migration(&proof, &info(&wrong), true).unwrap_err(), crate::pairing::RECEIVER_PROOF_REJECTED);
        }
    }

    #[test]
    fn id6_replacement_compares_verified_key_separately_from_untrusted_m2() {
        let pin = PairingPin { key: [42; 32], mfi: false };
        let changed = id6_replacement_summary("bmw_id6", 6, Some(&pin), &[9; 32], Some(true)).unwrap();
        assert_eq!(changed, "PAIR: ID6 RTSP#6 stage=replacement_verified vs_saved_key=changed vs_rejected_m2_id=same pin=pending");
        let same = id6_replacement_summary("bmw_id6", 7, Some(&pin), &pin.key, Some(false)).unwrap();
        assert!(same.contains("vs_saved_key=same vs_rejected_m2_id=different"));
        let unknown = id6_replacement_summary("bmw_id6", 8, None, &pin.key, None).unwrap();
        assert!(unknown.contains("vs_saved_key=unknown vs_rejected_m2_id=unknown"));
        for profile in ["generic", "bmw_id85", "bmw_id9", "audi_mib3"] {
            assert!(id6_replacement_summary(profile, 6, Some(&pin), &[9; 32], Some(true)).is_none());
        }
    }

    #[test]
    fn receiver_key_diagnostics_correlate_the_saved_pin_and_info_without_exposing_keys() {
        let path = std::env::temp_dir().join(format!("hypercar-pair-diagnostics-{}", uuid::Uuid::new_v4()));
        let original = PairingPin { key: [0x42; 32], mfi: false };
        save_pairing_marker(&path, Some(&original)).unwrap();
        let bytes_before = std::fs::read(&path).unwrap();
        let saved = read_pairing_pin(&path).unwrap().unwrap();
        let key_fp = receiver_key_fingerprint(&original.key);
        assert_eq!(receiver_key_fingerprint(&saved.key), key_fp);
        assert_eq!(key_fp.len(), 16);
        assert_ne!(key_fp, "4242424242424242");

        let matching = Value::dict(vec![("pk", Value::Data(original.key.to_vec()))]);
        let another = [0x24; 32];
        let differing = Value::dict(vec![("pk", Value::Data(another.to_vec()))]);
        assert_eq!(receiver_info_key_diagnostics(Some(&matching), Some(&saved.key)),
            format!("info_pk=match info_key_fp={key_fp}"));
        assert_eq!(receiver_info_key_diagnostics(Some(&differing), Some(&saved.key)),
            format!("info_pk=mismatch info_key_fp={}", receiver_key_fingerprint(&another)));
        assert_eq!(receiver_info_key_diagnostics(Some(&matching), None),
            format!("info_pk=present info_key_fp={key_fp}"));
        for pk in [Value::Data(vec![0; 31]), Value::str("wrong type")] {
            let invalid = Value::dict(vec![("pk", pk)]);
            assert_eq!(receiver_info_key_diagnostics(Some(&invalid), Some(&saved.key)), "info_pk=invalid");
        }
        assert_eq!(receiver_info_key_diagnostics(Some(&Value::dict(vec![])), Some(&saved.key)), "info_pk=missing");
        assert_eq!(receiver_info_key_diagnostics(None, Some(&saved.key)), "info_pk=unavailable");
        assert_eq!(std::fs::read(&path).unwrap(), bytes_before);
        std::fs::remove_file(path).unwrap();
    }

    #[test]
    fn a_legacy_pairing_marker_does_not_grant_an_mfi_exception() {
        let path = std::env::temp_dir().join(format!("hypercar-pair-{}", uuid::Uuid::new_v4()));
        save_pairing_marker(&path, None).unwrap();
        assert!(read_pairing_pin(&path).unwrap().is_none());
        for mfi in [false, true] {
            let pin = PairingPin { key: [17; 32], mfi };
            save_pairing_marker(&path, Some(&pin)).unwrap();
            assert!(read_pairing_pin(&path).unwrap().as_ref() == Some(&pin));
        }
        assert!(save_pairing_marker(&path, Some(&PairingPin { key: [99; 32], mfi: true })).is_err());
        save_pairing_marker(&path, Some(&PairingPin { key: [17; 32], mfi: false })).unwrap();
        assert!(read_pairing_pin(&path).unwrap().unwrap().mfi);
        std::fs::write(&path, b"truncated").unwrap();
        assert!(read_pairing_pin(&path).is_err());
        std::fs::remove_file(path).unwrap();
    }
    #[test]
    fn pixel_dimensions_take_precedence_over_legacy_fields() {
        let display = Value::dict(vec![("widthPixels", Value::Int(2880)), ("heightPixels", Value::Int(1080)),
            ("width", Value::Int(0)), ("height", Value::Int(0))]);
        assert_eq!(read_display_size(&display), (2880, 1080));
    }
    #[test]
    fn pixel_aliases_accept_exact_sizes_without_using_physical_units() {
        let display = Value::dict(vec![
            ("pixelWidth", Value::str(" 1920 ")), ("pixelHeight", Value::real(720.0)),
            ("width", Value::int(800)), ("height", Value::int(480)),
        ]);
        assert_eq!(read_display_size(&display), (1920, 720));
        for invalid in [Value::real(1080.5), Value::str("-1"), Value::str("1e3"),
            Value::real(f64::NAN), Value::str("16385"), Value::str("720px")] {
            let display = Value::dict(vec![("widthPixels", invalid.clone()), ("pixelHeight", invalid),
                ("widthPhysical", Value::int(320)), ("HeightPhysical", Value::int(180))]);
            assert_eq!(read_display_size(&display), (0, 0));
        }
    }
    #[test]
    fn legacy_dimensions_and_invalid_values() {
        assert_eq!(read_display_size(&Value::dict(vec![("width", Value::Int(2560)), ("height", Value::Int(744))])), (2560, 744));
        assert_eq!(read_display_size(&Value::dict(vec![("widthPixels", Value::Int(-1)), ("heightPixels", Value::Int(999999))])), (0, 0));
    }

    #[test]
    fn local_audio_is_declared_and_receiver_can_borrow_it() {
        let mut modes = crate::modes::Modes::initial();
        let command = bplist::parse(&modes.declaration()).unwrap();
        assert_eq!(command.get("type").and_then(Value::as_str), Some("modesChanged"));
        assert!(modes.audio_owned());
        let request = Value::dict(vec![("resources", Value::array(vec![Value::dict(vec![
            ("resourceID", Value::int(2)), ("transferType", Value::int(3)),
            ("transferPriority", Value::int(500)), ("unborrowConstraint", Value::int(100)),
        ])]))]);
        assert!(modes.change(&request)); assert!(!modes.audio_owned());
        let release = Value::dict(vec![("resources", Value::array(vec![Value::dict(vec![
            ("resourceID", Value::int(2)), ("transferType", Value::int(4)),
        ])]))]);
        assert!(modes.change(&release)); assert!(modes.audio_owned());
    }

    #[tokio::test]
    async fn untake_recovery_waits_for_ack_and_current_audio_claim() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        use std::sync::atomic::Ordering::Acquire;

        async fn read_message(peer: &mut TcpStream) -> crate::rtsp::RtspMessage {
            tokio::time::timeout(Duration::from_secs(1), async {
                let mut buffer = Vec::new();
                let mut chunk = [0; 1024];
                loop {
                    let size = peer.read(&mut chunk).await.unwrap();
                    assert!(size > 0);
                    buffer.extend_from_slice(&chunk[..size]);
                    if let Some(message) = crate::rtsp::parse_rtsp_messages(&mut buffer).unwrap().pop() {
                        return message;
                    }
                }
            }).await.unwrap()
        }

        for (business_status, intervening_transfer, close_before_ack) in [
            (0, None, false), (1, None, false), (0, Some(1), false),
            (0, Some(2), false), (0, None, true),
        ] {
            let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let address = listener.local_addr().unwrap();
            let socket = TcpStream::connect(address).await.unwrap();
            let (mut car, _) = listener.accept().await.unwrap();
            let (read, write) = socket.into_split();
            let (control, _) = RtspChannel::spawn(read, write, None);
            let event_socket = TcpStream::connect(address).await.unwrap();
            let (mut event_peer, _) = listener.accept().await.unwrap();
            let (event_read, event_write) = event_socket.into_split();
            let modes = Arc::new(Mutex::new(crate::modes::Modes::box_initial()));
            let reply: crate::rtsp::CommandReply = Arc::new({
                let modes = modes.clone();
                move |message| {
                    let command = bplist::parse(&message.body).ok()?;
                    let mut modes = modes.lock();
                    let reply = modes.response(&command, &Default::default())?;
                    stage_receiver_audio_return(message, &modes, &reply);
                    Some(reply.body)
                }
            });
            let (event, inbound) = control.spawn_event(event_read, event_write, Some(reply.clone()), Arc::new(|_, _| {}));
            let (_ui, ui_rx) = mpsc::unbounded_channel();
            let (touch, _) = mpsc::unbounded_channel();
            let (keys, _) = mpsc::unbounded_channel();
            let info = Value::dict(vec![]);
            let pipeline = Arc::new(Mutex::new(crate::pipeline::Pipeline::new()));
            let dispatcher = spawn_event_dispatcher(inbound, ui_rx, reply, control.clone(), pipeline,
                Default::default(), 0, modes.clone(), None, touch, keys, true,
                crate::consumer_hid::ConsumerHid::for_session(0, &info, "main"),
                crate::receiver_ui::LimitedUi::from_info(&info), None, Some("main".into()),
                (1920, 720), TouchSurface::Display, Arc::new(Mutex::new((1920, 720))), Arc::default());

            let writer = event.hold_writer_for_test().await;
            let body = bplist::encode(&Value::dict(vec![
                ("type", Value::str("changeModes")),
                ("params", Value::dict(vec![("resources", Value::array(vec![Value::dict(vec![
                    ("resourceID", Value::int(2)), ("transferType", Value::int(2)),
                ])]))])),
            ]));
            let mut request = format!("POST /command RTSP/1.0\r\nCSeq: 30\r\nContent-Length: {}\r\n\r\n", body.len()).into_bytes();
            request.extend_from_slice(&body);
            event_peer.write_all(&request).await.unwrap();
            tokio::time::timeout(Duration::from_secs(1), async {
                while !modes.lock().audio_owned() { tokio::task::yield_now().await; }
            }).await.unwrap();
            assert_eq!(control.audio_unborrow_generation.load(Acquire), 0, "release ACK is still queued");
            if close_before_ack {
                event.close();
                drop(writer);
                tokio::time::timeout(Duration::from_secs(1), dispatcher).await.unwrap().unwrap();
                assert_eq!(control.audio_unborrow_generation.load(Acquire), 0);
                continue;
            }
            drop(writer);
            let ack = read_message(&mut event_peer).await;
            assert_eq!((ack.cseq(), ack.status()), (Some(30), 200));
            let claim = read_message(&mut car).await;
            assert_eq!(claim.first_line, "POST /command RTSP/1.0");
            assert_eq!(control.audio_unborrow_generation.load(Acquire), 0, "audio claim is still awaiting its reply");
            if intervening_transfer == Some(1) {
                assert!(modes.lock().change(&Value::dict(vec![("resources", Value::array(vec![Value::dict(vec![
                    ("resourceID", Value::int(2)), ("transferType", Value::int(1)),
                    ("transferPriority", Value::int(500)),
                    ("takeConstraint", Value::int(100)), ("borrowConstraint", Value::int(100)),
                ])]))])));
            } else if intervening_transfer == Some(2) {
                let duplicate = bplist::parse(&body).unwrap();
                assert!(modes.lock().response(&duplicate, &Default::default()).is_some());
            }
            let body = bplist::encode(&Value::dict(vec![("status", Value::int(business_status))]));
            let mut response = format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n",
                claim.cseq().unwrap(), body.len()).into_bytes();
            response.extend_from_slice(&body);
            car.write_all(&response).await.unwrap();
            let wake = tokio::time::timeout(Duration::from_millis(150), control.audio_unborrow_wake.notified()).await;
            let accepted = intervening_transfer != Some(1) && business_status == 0;
            assert_eq!(wake.is_ok(), accepted, "intervening transfer {intervening_transfer:?}");
            assert_eq!(control.audio_unborrow_generation.load(Acquire), u64::from(accepted));
            dispatcher.abort();
        }
    }

    #[tokio::test]
    async fn slow_modes_feedback_does_not_block_iap_and_coalesces_latest_state() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut car,_) = listener.accept().await.unwrap();
        let (r,w) = socket.into_split(); let (control,_) = RtspChannel::spawn(r,w,None);
        let stop = Arc::new(Notify::new());
        let modes = Arc::new(Mutex::new(crate::modes::Modes::initial()));
        control.bind_modes(modes.clone());
        let feedback = spawn_mode_feedback(control.clone(), stop.clone(), modes.clone(), None);
        let writer = control.hold_writer_for_test().await;
        feedback.schedule(ModeFeedback::Snapshot(std::time::Instant::now()));
        tokio::time::timeout(Duration::from_secs(1), async {
            while control.last_cseq_for_test() == 0 { tokio::task::yield_now().await; }
        }).await.unwrap();
        // The receiver borrows audio while the old feedback is behind the RTSP writer.
        let transfer = |kind| {
            let mut fields = vec![("resourceID", Value::int(2)), ("transferType", Value::int(kind))];
            if kind == 3 {
                fields.extend([("transferPriority", Value::int(500)), ("unborrowConstraint", Value::int(100))]);
            }
            assert!(modes.lock().change(&Value::dict(vec![("resources", Value::array(vec![Value::dict(fields)]))])));
        };
        transfer(3);
        drop(writer);
        let read_request = |mut car: tokio::net::TcpStream| async move {
            let mut buffer=Vec::new(); let mut chunk=[0;4096];
            loop { let n=car.read(&mut chunk).await.unwrap(); assert!(n>0); buffer.extend_from_slice(&chunk[..n]);
                let messages=crate::rtsp::parse_rtsp_messages(&mut buffer).unwrap();
                if !messages.is_empty() { assert_eq!(messages.len(),1); return (car,messages.into_iter().next().unwrap()); }
            }
        };
        let (socket,first)=tokio::time::timeout(Duration::from_secs(1),read_request(car)).await.unwrap(); car=socket;
        assert_eq!(first.body, modes.lock().declaration(), "queued feedback must reflect the borrow");
        // Keep the first mode reply pending while subsequent state updates and iAP output arrive.
        transfer(4);
        feedback.schedule(ModeFeedback::Snapshot(std::time::Instant::now()));
        feedback.schedule(ModeFeedback::Snapshot(std::time::Instant::now()));
        let cseq=control.post_fire_and_forget("/command",b"iap-probe","application/octet-stream").await.unwrap();
        let (socket,iap)=tokio::time::timeout(Duration::from_secs(1),read_request(car)).await.unwrap(); car=socket;
        assert_eq!(iap.cseq(),Some(cseq)); assert_eq!(iap.body,b"iap-probe");
        let reply=format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n",first.cseq().unwrap());
        car.write_all(reply.as_bytes()).await.unwrap();
        let (socket,latest)=tokio::time::timeout(Duration::from_secs(1),read_request(car)).await.unwrap(); car=socket;
        assert!(modes.lock().audio_owned());
        assert_eq!(latest.body, modes.lock().declaration());
        drop(feedback); stop.notify_waiters(); drop(car);
    }

    #[test]
    fn ui_feedback_only_coalesces_the_same_return_grant_and_snapshot() {
        let at = std::time::Instant::now();
        let accepted = AcceptedScreenReturn { at, grant: 7, declaration: vec![1] };
        let mut pending = PendingModeFeedback::default();
        pending.update(ModeFeedback::Snapshot(at));
        assert!(!accepted.covers(pending, Some(7), &[1]));
        pending.update(ModeFeedback::RequestUi(at + Duration::from_millis(15)));
        assert!(accepted.covers(pending, Some(7), &[1]));
        assert!(!accepted.covers(pending, Some(8), &[1]));
        assert!(!accepted.covers(pending, None, &[1]));
        assert!(!accepted.covers(pending, Some(7), &[2]));
        pending.update(ModeFeedback::RequestUi(at + Duration::from_millis(101)));
        assert!(!accepted.covers(pending, Some(7), &[1]));
        pending.update(ModeFeedback::ReclaimAudio(5));
        pending.update(ModeFeedback::RequestUi(at + Duration::from_millis(20)));
        assert!(!accepted.covers(pending, Some(7), &[1]));
        assert_eq!(pending.audio_return, Some(5));
    }

    #[tokio::test]
    async fn request_ui_queued_during_screen_return_retries_only_after_rejection() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        async fn read(car: &mut TcpStream) -> crate::rtsp::RtspMessage {
            let mut data = Vec::new();
            let mut buf = [0; 1024];
            loop {
                let n = car.read(&mut buf).await.unwrap();
                assert_ne!(n, 0);
                data.extend_from_slice(&buf[..n]);
                if let Some(msg) = crate::rtsp::parse_rtsp_messages(&mut data).unwrap().pop() { return msg; }
            }
        }
        for rejected in [true, false] {
            let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let (r, w) = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap().into_split();
            let (mut car, _) = listener.accept().await.unwrap();
            let (control, _) = RtspChannel::spawn(r, w, None);
            let modes = Arc::new(Mutex::new(crate::modes::Modes::initial()));
            assert!(modes.lock().change(&Value::dict(vec![("resources", Value::array(vec![Value::dict(vec![
                ("resourceID", Value::int(1)), ("transferType", Value::int(1)),
                ("transferPriority", Value::int(500)), ("takeConstraint", Value::int(100)),
                ("borrowConstraint", Value::int(100)),
            ])]))])));
            let command = Value::dict(vec![("type", Value::str("changeModes")), ("params", Value::dict(vec![
                ("resources", Value::array(vec![Value::dict(vec![
                    ("resourceID", Value::int(1)), ("transferType", Value::int(2)),
                ])])),
            ]))]);
            modes.lock().response(&command, &Default::default()).unwrap();
            assert!(modes.lock().returned_screen_grant().is_some());
            let worker = spawn_mode_feedback(control, Arc::default(), modes.clone(), None);
            let at = std::time::Instant::now();
            worker.schedule(ModeFeedback::Snapshot(at));
            let first = tokio::time::timeout(Duration::from_secs(1), read(&mut car)).await.unwrap();
            assert_eq!(first.body, modes.lock().declaration());
            modes.lock().request_ui();
            worker.schedule(ModeFeedback::RequestUi(at + Duration::from_millis(15)));
            let body = bplist::encode(&if rejected {
                Value::dict(vec![("status", Value::int(1))])
            } else { Value::dict(vec![]) }); // ZLink3 acknowledges with an empty dictionary.
            let mut reply = format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n",
                first.cseq().unwrap(), body.len()).into_bytes();
            reply.extend_from_slice(&body);
            car.write_all(&reply).await.unwrap();
            if rejected {
                let retry = tokio::time::timeout(Duration::from_secs(1), read(&mut car)).await.unwrap();
                assert_eq!(retry.body, first.body);
            } else {
                assert!(tokio::time::timeout(Duration::from_millis(100), read(&mut car)).await.is_err());
            }
        }
    }

    #[tokio::test]
    async fn record_success_survives_peer_close_during_resource_declaration() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let address = listener.local_addr().unwrap();
        let peer = crate::callback_context::spawn(async move {
            let (mut socket, _) = listener.accept().await.unwrap();
            let mut buffer = Vec::new();
            let mut chunk = [0u8; 4096];
            loop {
                let n = socket.read(&mut chunk).await.unwrap();
                assert!(n > 0);
                buffer.extend_from_slice(&chunk[..n]);
                for request in crate::rtsp::parse_rtsp_messages(&mut buffer).unwrap() {
                    if request.first_line.starts_with("POST /command ") {
                        return; // BMW's observed EOF immediately following RECORD 200.
                    }
                    assert_eq!(request.first_line, "RECORD / RTSP/1.0");
                    let response = format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n", request.cseq().unwrap());
                    socket.write_all(response.as_bytes()).await.unwrap();
                }
            }
        });
        let socket = TcpStream::connect(address).await.unwrap();
        let (read, write) = socket.into_split();
        let (channel, _) = RtspChannel::spawn(read, write, None);
        let pipeline = Arc::new(Mutex::new(crate::pipeline::Pipeline::new()));
        let error = activate_session(&channel, &crate::modes::Modes::initial().declaration(), &pipeline).await.unwrap_err();
        assert!(error.contains("控制通道已关闭"), "{error}");
        let p = pipeline.lock();
        assert!(p.record_accepted);
        assert!(!p.resources_accepted);
        assert!(!p.video_channel_ready);
        drop(p);
        peer.await.unwrap();
    }

    #[tokio::test]
    async fn session_setup_and_info_precede_record_then_resource_declaration() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let peer = crate::callback_context::spawn(async move {
            let (mut socket, _) = listener.accept().await.unwrap();
            let mut buffer = Vec::new();
            let mut requests = Vec::new();
            let mut chunk = [0u8; 4096];
            while let Ok(n) = socket.read(&mut chunk).await {
                if n == 0 { break; }
                buffer.extend_from_slice(&chunk[..n]);
                for request in crate::rtsp::parse_rtsp_messages(&mut buffer).unwrap() {
                    requests.push(request.first_line.clone());
                    let body = match requests.len() - 1 {
                        0 => {
                            assert_eq!(request.first_line, "SETUP /setup RTSP/1.0");
                            let body=bplist::parse(&request.body).unwrap();
                            assert_eq!(body.get("deviceID").and_then(Value::as_str), Some("84:AE:DE:56:D3:76"));
                            assert_eq!(body.get("macAddress").and_then(Value::as_str), Some("06:12:34:56:78:90"));
                            let features=body.get("features").unwrap().as_array().unwrap();
                            for absent in ["hevc","mainBuffered","sessionManagement","logTransfer","vehicleStateProtocol"] {
                                assert!(!features.iter().any(|f|f.as_str()==Some(absent)));
                            }
                            assert!(features.iter().any(|f|f.as_str()==Some("iAPChannel")));
                            bplist::encode(&Value::dict(vec![("eventPort", Value::int(5001))]))
                        }
                        1 => {
                            assert_eq!(request.first_line, "GET /info RTSP/1.0");
                            bplist::encode(&Value::dict(vec![("displays", Value::array(vec![Value::dict(vec![
                                ("uuid", Value::str("actual-bmw-display")),
                                ("widthPixels", Value::int(2560)), ("heightPixels", Value::int(744)),
                            ])]))]))
                        }
                        2 => {
                            assert_eq!(request.first_line, "RECORD / RTSP/1.0");
                            assert!(request.body.is_empty());
                            Vec::new()
                        }
                        3 => {
                            assert_eq!(request.first_line, "POST /command RTSP/1.0");
                            assert_eq!(bplist::parse(&request.body).unwrap().get("type").and_then(Value::as_str), Some("modesChanged"));
                            Vec::new()
                        }
                        _ => panic!("unexpected extra request"),
                    };
                    let response = format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n", request.cseq().unwrap(), body.len());
                    socket.write_all(response.as_bytes()).await.unwrap();
                    socket.write_all(&body).await.unwrap();
                }
            }
            requests
        });
        let socket = TcpStream::connect(addr).await.unwrap();
        let (read, write) = socket.into_split();
        let (channel, _) = RtspChannel::spawn(read, write, None);
        let (_, info, _, _) = setup_and_read_info(&channel, "84:AE:DE:56:D3:76", "Test phone", 12345, true, Value::dict(vec![]), false, false, false, true, false, false, None, Some("06:12:34:56:78:90"), None, SessionOptions::default()).await.unwrap();
        let display = &info.value.get("displays").unwrap().as_array().unwrap()[0];
        assert_eq!(uuid_text(display.get("uuid")).as_deref(), Some("actual-bmw-display"));
        assert_eq!(read_display_size(display), (2560, 744));
        activate_session(&channel, &crate::modes::Modes::initial().declaration(), &Arc::new(Mutex::new(crate::pipeline::Pipeline::new()))).await.unwrap();
        drop(channel);
        assert_eq!(peer.await.unwrap().len(), 4);
    }

    pub(super) struct LocalSockets;
    impl SocketProvider for LocalSockets {
        fn open_tcp(&self, _: &str, _: u16, _: u32) -> Option<TcpStream> { None }
        fn open_udp(&self, host: &str, port: u16) -> Option<UdpSocket> {
            let socket = std::net::UdpSocket::bind("127.0.0.1:0").ok()?;
            if port != 0 { socket.connect((host, port)).ok()?; }
            socket.set_nonblocking(true).ok()?;
            UdpSocket::from_std(socket).ok()
        }
    }

    #[tokio::test]
    async fn realtime_media_advertises_its_actual_control_listener() {
        let factory = LocalSockets;
        let car = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let car_addr = car.local_addr().unwrap();
        for (codec, expected) in [
            (AudioCodec::Aac, true),
            (AudioCodec::Aac441, true),
            (AudioCodec::Pcm, true),
            (AudioCodec::Pcm441, true),
            (AudioCodec::BufferedAac, false),
        ] {
            let control = bind_main_audio_control(&factory, "127.0.0.1", codec);
            let port = control.as_ref().map(|s| s.local_addr().unwrap().port());
            let body = bplist::parse(&build_audio_setup_request(42, 300, codec, None, port, expected)).unwrap();
            let stream = &body.get("streams").unwrap().as_array().unwrap()[0];
            assert_eq!(stream.get("controlPort").and_then(Value::as_int), port.map(i64::from));
            assert_eq!(stream.get("supportsHighAccuracyTimestamps").and_then(Value::as_bool), expected.then_some(true));
            assert_eq!(control.is_some(), expected, "{codec:?}");
            if let Some(socket) = control {
                let local = socket.local_addr().unwrap();
                socket.connect(car_addr).await.unwrap();
                car.send_to(&[0x80, 0xd5, 0, 1, 0, 2, 0, 1], local).await.unwrap();
                let mut packet = [0u8; 8];
                let size = tokio::time::timeout(Duration::from_secs(1), socket.recv(&mut packet)).await.unwrap().unwrap();
                assert_eq!(&packet[..size], &[0x80, 0xd5, 0, 1, 0, 2, 0, 1]);
                socket.send(&[0x80, 0xd4]).await.unwrap();
                let (_, source) = car.recv_from(&mut packet).await.unwrap();
                assert_eq!(source.port(), port.unwrap());
            }
        }
    }

    #[tokio::test(start_paused = true)]
    async fn idle_udp_keepalive_sends_immediately_then_every_ten_seconds() {
        let udp = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let stop = Arc::new(Notify::new());
        let media = crate::udp_keepalive::MediaActivity::default();
        let worker = crate::callback_context::spawn(crate::udp_keepalive::run(Arc::new(LocalSockets),
            "127.0.0.1".into(), udp.local_addr().unwrap().port(), stop.clone(), 42, Some(media.subscribe())));
        tokio::task::yield_now().await;
        let mut bytes = [0; 4];
        for sequence in [1u32, 2] {
            if sequence == 2 {
                tokio::time::advance(Duration::from_millis(9999)).await;
                tokio::task::yield_now().await;
                assert!(matches!(udp.try_recv(&mut bytes), Err(e) if e.kind() == std::io::ErrorKind::WouldBlock));
                tokio::time::advance(Duration::from_millis(1)).await;
            }
            let size = tokio::time::timeout(Duration::from_millis(5), udp.recv(&mut bytes)).await
                .expect("UDP packet missing at scheduled tick").unwrap();
            assert_eq!(size, 4);
            assert_eq!(bytes, sequence.to_be_bytes());
        }
        stop.notify_one();
        worker.await.unwrap();
    }

    #[test]
    fn idle_udp_keepalive_scope() {
        for (id9, mbux, desktop, expected) in [
            (true, false, false, true), (false, true, false, true),
            (false, false, false, false), (true, false, true, false), (false, true, true, false),
        ] {
            assert_eq!(crate::udp_keepalive::idle_only("", id9, mbux, desktop), expected);
        }
        for (profile, desktop, expected) in [
            ("bmw_id85", false, true), ("bmw_id85", true, false),
            ("bmw_id6", false, false), ("bmw_custom", false, false),
        ] {
            assert_eq!(crate::udp_keepalive::idle_only(profile, false, false, desktop), expected);
        }
    }

    #[tokio::test(start_paused = true)]
    async fn udp_keepalive_only_rearms_after_last_media_teardown() {
        let udp = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let stop = Arc::new(Notify::new());
        let activity = crate::udp_keepalive::MediaActivity::default();
        let media = activity.subscribe();
        activity.set(110, true); // A fast SETUP must not suppress the first packet.
        let worker = crate::callback_context::spawn(crate::udp_keepalive::run(Arc::new(LocalSockets),
            "127.0.0.1".into(), udp.local_addr().unwrap().port(), stop.clone(), 42, Some(media)));
        let mut bytes = [0; 4];
        assert_eq!(tokio::time::timeout(Duration::from_millis(5), udp.recv(&mut bytes)).await.unwrap().unwrap(), 4);
        assert_eq!(bytes, 1u32.to_be_bytes());

        activity.set(100, true);
        activity.set(101, true);
        activity.set(110, false);
        activity.set(100, false); // Navigation still active.
        assert!(tokio::time::timeout(Duration::from_secs(25), udp.recv(&mut bytes)).await.is_err());
        activity.set(101, false);
        tokio::time::advance(Duration::from_secs(9)).await;
        activity.set(102, true); // MainHigh cancels the pending idle tick.
        assert!(tokio::time::timeout(Duration::from_secs(15), udp.recv(&mut bytes)).await.is_err());
        activity.set(102, false);
        tokio::time::advance(Duration::from_secs(7)).await;
        activity.set(110, false); // Repeated teardown does not restart the clock.
        assert!(tokio::time::timeout(Duration::from_millis(2998), udp.recv(&mut bytes)).await.is_err());
        assert_eq!(tokio::time::timeout(Duration::from_millis(5), udp.recv(&mut bytes)).await.unwrap().unwrap(), 4);
        assert_eq!(bytes, 2u32.to_be_bytes());
        activity.set(110, true);
        stop.notify_one();
        worker.await.unwrap();
        assert!(tokio::time::timeout(Duration::from_secs(12), udp.recv(&mut bytes)).await.is_err());
    }

    #[tokio::test]
    async fn keepalive_runs_while_record_waits_and_stops_with_its_owner() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let udp = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let udp_port = udp.local_addr().unwrap().port();
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let peer = crate::callback_context::spawn(async move {
            let (mut socket, _) = listener.accept().await.unwrap();
            let mut buffer = Vec::new();
            let mut chunk = [0u8; 4096];
            let mut record_cseq = None;
            loop {
                let n = socket.read(&mut chunk).await.unwrap();
                assert!(n > 0);
                buffer.extend_from_slice(&chunk[..n]);
                for request in crate::rtsp::parse_rtsp_messages(&mut buffer).unwrap() {
                    match request.first_line.as_str() {
                        "RECORD / RTSP/1.0" => {
                            assert!(request.body.is_empty(), "CatPlay RECORD has no plist body");
                            record_cseq = request.cseq();
                        }
                        "POST /feedback RTSP/1.0" => {
                            let record_cseq = record_cseq.expect("feedback must run during pending RECORD");
                            let response = format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\nRTSP/1.0 200 OK\r\nCSeq: {record_cseq}\r\nContent-Length: 0\r\n\r\n", request.cseq().unwrap());
                            socket.write_all(response.as_bytes()).await.unwrap();
                            // Hold the socket until the test aborts the receiver task.
                            std::future::pending::<()>().await;
                        }
                        other => panic!("unexpected request: {other}"),
                    }
                }
            }
        });
        let socket = TcpStream::connect(addr).await.unwrap();
        let (read, write) = socket.into_split();
        let (channel, _) = RtspChannel::spawn(read, write, None);
        let tasks = spawn_keepalive_loops(channel.clone(), Arc::new(LocalSockets), udp_port, "127.0.0.1".to_string(), Arc::new(Notify::new()), None, false, Arc::new(Mutex::new(crate::pipeline::Pipeline::new())), false);
        let handles: Vec<_> = tasks.0.iter().map(|task| task.abort_handle()).collect();
        let record = record_session(&channel);
        let ping = async {
            let mut bytes = [0u8; 8];
            let (len, _) = tokio::time::timeout(Duration::from_secs(1), udp.recv_from(&mut bytes)).await.unwrap().unwrap();
            assert_eq!(len, 4, "UDP keepalive must precede RECORD completion");
        };
        let (record_result, ()) = tokio::join!(record, ping);
        record_result.unwrap();
        drop(tasks);
        tokio::task::yield_now().await;
        assert!(handles.iter().all(|handle| handle.is_finished()));
        peer.abort();
    }

    #[tokio::test]
    async fn rejected_info_never_sends_state_changing_pairing_probes() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let peer = crate::callback_context::spawn(async move {
            let (mut socket, _) = listener.accept().await.unwrap();
            let mut buffer = Vec::new();
            let mut methods = Vec::new();
            let mut chunk = [0u8; 4096];
            while let Ok(n) = socket.read(&mut chunk).await {
                if n == 0 { break; }
                buffer.extend_from_slice(&chunk[..n]);
                for request in crate::rtsp::parse_rtsp_messages(&mut buffer).unwrap() {
                    methods.push(request.first_line.clone());
                    assert!(!request.first_line.contains("/pair-"), "diagnostic changed pairing state");
                    let response = format!("RTSP/1.0 455 Method Not Valid In This State\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n", request.cseq().unwrap());
                    socket.write_all(response.as_bytes()).await.unwrap();
                }
            }
            methods
        });
        let socket = TcpStream::connect(addr).await.unwrap();
        let (read, write) = socket.into_split();
        let (channel, _) = RtspChannel::spawn(read, write, None);
        assert!(fetch_info(&channel, Vec::new(), InfoPhase::BeforePairing).await.is_err());
        drop(channel);
        let methods = peer.await.unwrap();
        assert_eq!(methods, vec!["GET /info RTSP/1.0", "POST /info RTSP/1.0", "GET /info RTSP/1.0"]);
    }
}

// ---------------------------------------------------------------- /info

fn credential_tag<'a>(receiver_id: Option<&'a str>, fallback: &'a str) -> &'a str {
    receiver_id.filter(|id| id.starts_with("bt_") && id.len() == 15 && id[3..].bytes().all(|b| b.is_ascii_hexdigit()))
        .unwrap_or(fallback)
}

#[derive(serde::Serialize, serde::Deserialize, PartialEq, Eq)]
struct PairingPin {
    key: [u8; 32],
    mfi: bool,
}

fn permits_legacy_pairing(profile: &str, feature_mask: Option<i64>, initial_status: Option<u16>, has_pairing_evidence: bool) -> bool {
    // Pre-HomeKit receivers advertise a feature mask without HKPairingAndEncrypt (bit 38)
    // and have no pairing endpoint. Only the generic profile supports this legacy transport.
    profile == "generic" && feature_mask.is_some_and(|mask| mask & (1 << 38) == 0)
        && !has_pairing_evidence && matches!(initial_status, Some(404 | 405 | 501))
}

fn legacy_pairing_migration(allow: bool, paired_before: bool, has_pin: bool) -> bool {
    allow && paired_before && !has_pin
}

fn receiver_key_tag(key: &[u8; 32]) -> String {
    format!("{:02x}{:02x}{:02x}{:02x}", key[0], key[1], key[2], key[3])
}

// An early ctrl invitation can beat the current RFCOMM link's MFi exchange and
// 0x5703. Poll only readiness. The admission call consumes the single retry.
async fn begin_pairing_recovery(factory: &dyn SocketProvider, shutdown: &crate::shutdown::EngineShutdown) -> bool {
    let deadline = tokio::time::Instant::now() + Duration::from_millis(1500);
    while !shutdown.requested() && factory.pairing_recovery_pending() {
        let now = tokio::time::Instant::now();
        if now >= deadline { return false; }
        tokio::time::sleep_until(deadline.min(now + Duration::from_millis(50))).await;
    }
    !shutdown.requested() && factory.pairing_recovery_allowed(true, 0)
}

fn can_recover_pairing(p: &AirplayParams, info: Option<&Value>, saved: Option<&PairingPin>, paired_bluetooth: bool) -> bool {
    !p.desktop_receiver && !p.m2pro_bluetooth_handoff && p.receiver_previously_connected &&
        paired_bluetooth && saved.is_some() &&
        // Early /info can be deferred or refused. Never use it to authenticate a replacement.
        info.is_none_or(|v| missing_receiver_pk(Some(v)) || v.get("pk").and_then(parse_receiver_info_key).is_some())
}

const PAIRING_WIFI_WAIT: Duration = Duration::from_secs(5);

async fn finish_pairing_recovery(
    bluetooth: bool, link: crate::wifi_iap2::PairingLink, factory: &dyn SocketProvider, channel: &RtspChannel,
    shutdown: &crate::shutdown::EngineShutdown, commit: impl Fn() -> Result<(), String>,
) -> Result<(), String> {
    use crate::{pairing::RECEIVER_PROOF_REJECTED, wifi_iap2};
    // Keep Android proof queries outside the session locks. Serialize the actual
    // replacement with stop, RTSP retirement and first ingress / link reset.
    let id = link.id;
    let guarded = |silent| shutdown.while_running(|| channel.while_session_live(||
        link.commit(silent, &commit))).flatten().flatten();
    if bluetooth {
        if wifi_iap2::silent_peer(id) {
            if factory.pairing_recovery_bluetooth() {
                if let Some(result) = guarded(true) { return result; }
            }
            if wifi_iap2::silent_peer(id) { return Err(RECEIVER_PROOF_REJECTED.into()); }
        }
        // A first packet can even race the final Bluetooth check. Only this
        // branch skipped the normal post-RECORD wait and still has its budget.
        if shutdown.requested() || !channel.session_is_live() ||
            !link.wait_ready(shutdown.signal.clone(), PAIRING_WIFI_WAIT).await {
            return Err(RECEIVER_PROOF_REJECTED.into());
        }
    }
    if !link.ready() || !factory.pairing_recovery_allowed(false, id) { return Err(RECEIVER_PROOF_REJECTED.into()); }
    guarded(false).ok_or_else(|| RECEIVER_PROOF_REJECTED.to_owned())?
}

fn can_recover_over_bluetooth(early_pk_missing: bool, info: &Value, replacement_matches_m2: bool,
    wifi_id: u64, authenticated_route: impl FnOnce() -> bool) -> bool {
    early_pk_missing && missing_receiver_pk(Some(info)) && replacement_matches_m2 &&
        crate::wifi_iap2::silent_peer(wifi_id) && authenticated_route()
}

fn missing_receiver_pk(info: Option<&Value>) -> bool {
    info.is_some_and(|info| info.as_dict().is_some_and(|entries| !entries.is_empty()) && info.get("pk").is_none())
}

fn recovery_info_matches(info: &Value, key: &[u8; 32], previously_advertised: bool) -> bool {
    (!previously_advertised && missing_receiver_pk(Some(info))) ||
        info.get("pk").and_then(parse_receiver_info_key).as_ref() == Some(key)
}

fn parse_receiver_info_key(value: &Value) -> Option<[u8; 32]> {
    value.as_bytes()?.try_into().ok()
}

// A rejected M2 is not trusted identity evidence. Only compare it with the freshly
// verified peer, and never equate that comparison with committing the replacement.
fn id6_replacement_summary(profile: &str, rtsp: u64, saved: Option<&PairingPin>, verified: &[u8; 32],
                           same_m2_id: Option<bool>) -> Option<String> {
    if profile != "bmw_id6" { return None; }
    let key = match saved {
        Some(pin) if &pin.key == verified => "same",
        Some(_) => "changed",
        None => "unknown",
    };
    let id = match same_m2_id { Some(true) => "same", Some(false) => "different", None => "unknown" };
    Some(format!("PAIR: ID6 RTSP#{rtsp} stage=replacement_verified vs_saved_key={key} vs_rejected_m2_id={id} pin=pending"))
}

fn receiver_info_key_diagnostics(info: Option<&Value>, expected: Option<&[u8; 32]>) -> String {
    let Some(info) = info else { return "info_pk=unavailable".into(); };
    let Some(value) = info.get("pk") else { return "info_pk=missing".into(); };
    let Some(key) = parse_receiver_info_key(value) else { return "info_pk=invalid".into(); };
    let status = match expected {
        Some(expected) if expected == &key => "match",
        Some(_) => "mismatch",
        None => "present",
    };
    format!("info_pk={status} info_key_fp={}", receiver_key_fingerprint(&key))
}

fn legacy_key_matches(identity: &str, key: &[u8; 32], paired_bluetooth: bool) -> bool {
    paired_bluetooth ||
        std::path::Path::new(&format!("{identity}.paired-{}", receiver_key_tag(key))).is_file()
}

fn finish_legacy_migration(
    proof: &crate::pairing::ReceiverProof, info: &Value, fresh: bool,
) -> Result<[u8; 32], String> {
    let field = fresh.then(|| info.get("pk")).flatten().ok_or(MIGRATION_KEY_UNAVAILABLE)?;
    let encoded = field.as_bytes().ok_or(crate::pairing::RECEIVER_PROOF_REJECTED)?;
    let key: [u8; 32] = encoded.try_into().map_err(|_| crate::pairing::RECEIVER_PROOF_REJECTED)?;
    if !proof.verifies(&key) { return Err(crate::pairing::RECEIVER_PROOF_REJECTED.into()); }
    Ok(key)
}

fn read_pairing_pin(path: &std::path::Path) -> Result<Option<PairingPin>, String> {
    match std::fs::read(path) {
        Ok(bytes) if bytes == b"1" => Ok(None), // Existing installs recorded only a successful pairing.
        Ok(bytes) => serde_json::from_slice(&bytes).map(Some).map_err(|_| "invalid saved receiver key".into()),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(None),
        Err(e) => Err(format!("reading receiver pairing: {e}")),
    }
}

fn save_pairing_marker(path: &std::path::Path, pin: Option<&PairingPin>) -> Result<(), String> {
    write_pairing_marker(path, pin, None)
}

fn write_pairing_marker(path: &std::path::Path, pin: Option<&PairingPin>, replace: Option<&PairingPin>) -> Result<(), String> {
    static WRITE_LOCK: Mutex<()> = Mutex::new(());
    let _lock = WRITE_LOCK.lock();
    let current = read_pairing_pin(path)?;
    if let Some(expected) = replace {
        if current.as_ref() != Some(expected) || pin.is_none() {
            return Err("saved receiver key changed during recovery".into());
        }
    } else if let Some(current) = current {
        let Some(proposed) = pin.filter(|proposed| proposed.key == current.key) else {
            return Err("saved receiver key changed while pairing".into());
        };
        if current.mfi || !proposed.mfi { return Ok(()); }
    }
    let record = match pin {
        Some(pin) => serde_json::to_vec(pin).map_err(|e| e.to_string())?,
        None => b"1".to_vec(),
    };
    let temporary = path.with_extension(format!("tmp-{}", uuid::Uuid::new_v4()));
    let result = std::fs::write(&temporary, record).and_then(|_| std::fs::rename(&temporary, path));
    if result.is_err() { let _ = std::fs::remove_file(temporary); }
    result.map_err(|e| format!("saving receiver pairing: {e}"))
}

enum InfoPhase {
    BeforePairing,
    Session { bmw: bool },
}

async fn fetch_info(channel: &Arc<RtspChannel>, fields: Vec<(&str, Value)>, phase: InfoPhase) -> Result<Value, String> {
    let body = bplist::encode(&Value::dict(fields));
    let bmw_session_info = matches!(phase, InfoPhase::Session { bmw: true });
    // xiap2 sends a version header on its first session /info. Keep the
    // existing compatibility attempts available if this GET is rejected or empty.
    let version_header = [("X-Apple-ProtocolVersion", "1".to_owned())];
    let attempts: [(&str, &[(&str, String)]); 3] = [
        ("GET", &[]),
        ("POST", &[]),
        (
            "GET",
            &[
                ("X-Apple-ProtocolVersion", "1".to_string()),
                ("X-Apple-Device-ID", "0x0".to_string()),
                ("X-Apple-Session-ID", "1".to_string()),
            ],
        ),
    ];
    let mut failures = Vec::new();
    let attempts = bmw_session_info.then_some(("GET", version_header.as_slice())).into_iter().chain(attempts);
    for (index, (method, extra)) in attempts.enumerate() {
        let resp = channel
            .request(method, "/info", &body, "application/x-apple-binary-plist", extra, Duration::from_secs(10))
            .await?;
        let status = resp.status();
        if status != 200 {
            // 把车机原话完整记下来：状态行 + 头部（Server/X-Apple-* 头能直接看出它在跑什么）
            let mut head: Vec<String> = resp.headers.iter().map(|(k, v)| format!("{k}={v}")).collect();
            head.sort();
            let noted = format!(
                "{method} /info → [{}] 头部[{}]",
                resp.first_line,
                if head.is_empty() { "无".to_string() } else { head.join(", ") }
            );
            emit_log(&format!("AIRPLAY: ✗ {noted}"));
            failures.push(noted);
            continue;
        }
        let info = if resp.body.is_empty() {
            Value::dict(vec![])
        } else {
            bplist::parse_rtsp(&resp.body).map_err(|e| format!("/info 解析失败: {e}"))?
        };
        if bmw_session_info && index == 0 && info.as_dict().is_some_and(Vec::is_empty) {
            emit_log("AIRPLAY: 带版本头的 GET /info 返回空能力，继续普通 GET");
            continue;
        }
        // Some receivers acknowledge SETUP before their display table is ready.
        // Only retry the ordinary in-session GET. Preserve BMW's first probe and
        // do not start another connection or replay SETUP.
        if matches!(phase, InfoPhase::Session { .. }) && method == "GET" && extra.is_empty()
            && info.as_dict().is_some_and(Vec::is_empty) {
            emit_log("AIRPLAY: 会话 GET /info 返回空能力，800ms 后在原连接补查一次");
            tokio::select! {
                biased;
                _ = channel.wait_for_session_end() => return Err("/info 等待期间会话结束".into()),
                _ = tokio::time::sleep(Duration::from_millis(800)) => {}
            }
            if !channel.session_is_live() { return Err("/info 会话已结束".into()); }
            let retry = channel.request(method, "/info", &body, "application/x-apple-binary-plist",
                extra, Duration::from_secs(5)).await?;
            if retry.status() == 200 && !retry.body.is_empty() {
                return bplist::parse_rtsp(&retry.body).map_err(|e| format!("/info 补查解析失败: {e}"));
            }
            emit_log(&format!("AIRPLAY: /info 补查仍不可用 status={} bytes={}", retry.status(), retry.body.len()));
        }
        return Ok(info);
    }
    // /info 只做能力读取；禁止用空 pair-setup/pair-verify 请求探测状态。
    // 配对事务有状态且会注册身份，诊断不能污染当前连接。
    Err(format!("/info 请求均被拒：{}", failures.join("；")))
}

// ---------------------------------------------------------------- SETUP 报文体

/// SETUP 能力清单（接收端按「车机支持 ∩ 提议」计算 enabledFeatures；
/// 只提议 videoPlayback 会让视频管线整个不启用——奥迪 400 教训）。
const CONTROLLER_FEATURES: &[&str] = &[
    "uiContext",
    "viewAreas",
    "h.264Level5.1",
    // On-demand voice recognition uses requestSiri and the negotiated audio streams.
    // Enhanced Siri also requires continuous input and microphone pre-roll.
    "hevc",
    "iAPChannel",
    "videoPlayback",
];

fn session_features(mbux: bool, id9: bool, media_compat: bool) -> Vec<Value> {
    if mbux { return vec![Value::str("viewAreas")]; }
    // mainBuffered is added separately when the receiver declaration allows buffered media.
    CONTROLLER_FEATURES.iter().filter(|f| !((id9 || media_compat) && **f == "hevc"))
        .map(|f| Value::str(f)).collect()
}

#[cfg(test)]
#[test]
fn on_demand_voice_does_not_advertise_enhanced_siri() {
    for (mbux, id9, media_compat, bmw) in [
        (false, false, false, false),
        (false, false, false, true),
        (false, true, false, true),
        (false, false, true, false),
        (true, false, true, false),
    ] {
        let body = build_session_setup("device", "phone", 1234, true, mbux, id9, media_compat, false);
        let initial = bplist::parse(&body).unwrap();
        let proposed = video_session_features(mbux, id9, media_compat, bmw, true);
        for features in [initial.get("features").unwrap().as_array().unwrap(), &proposed] {
            assert!(!features.iter().any(|feature| feature.as_str() == Some("enhancedSiri")));
        }
    }
    assert_eq!(crate::voice_key::message(1), Some(0x20001));
}

// Codec preference is capability-gated across every profile. Keep all other profile
// compatibility switches independent. UDP Main/MainHigh are not MainBuffered.
fn video_session_features(mbux:bool,id9:bool,compat:bool,_bmw:bool,prefer_hevc:bool)->Vec<Value> {
    let mut features:Vec<_>=session_features(mbux,id9,compat).into_iter().filter(|feature| {
        let name=feature.as_str().unwrap_or("");
        name!="hevc" || prefer_hevc
    }).collect();
    if prefer_hevc && !features.iter().any(|f|f.as_str()==Some("hevc")) {features.push(Value::str("hevc"));}
    features
}
fn negotiated_hevc(proposed:bool,setup:&Value)->bool {
    proposed && setup.get("enabledFeatures").and_then(Value::as_array)
        .map(|features|features.iter().any(|f|f.as_str()==Some("hevc"))).unwrap_or(false)
}

#[test]
fn every_profile_proposes_hevc_only_when_effective_preference_allows_it() {
    for mbux in [false,true] {for id9 in [false,true] {for compat in [false,true] {for bmw in [false,true] {
        let off=video_session_features(mbux,id9,compat,bmw,false);
        let on=video_session_features(mbux,id9,compat,bmw,true);
        assert!(!off.iter().any(|f|f.as_str()==Some("hevc")));
        assert_eq!(on.iter().filter(|f|f.as_str()==Some("hevc")).count(),1,"profile={mbux}/{id9}/{compat}/{bmw}");
        for features in [&off, &on] {
            assert!(!features.iter().any(|feature| feature.as_str() == Some("mainBuffered")));
        }
        assert_eq!(on.into_iter().filter(|f|f.as_str()!=Some("hevc")).collect::<Vec<_>>(),off);
    }}}}
}

#[test]
fn hyundai_ccnc_sap_gate_is_scoped_to_encrypted_non_desktop_profile() {
    assert!(hyundai_ccnc_sap_enabled("hyundai_ccnc", false, true));
    assert!(!hyundai_ccnc_sap_enabled("hyundai_ccnc", false, false));
    assert!(!hyundai_ccnc_sap_enabled("hyundai_ccnc", true, true));
    for other in ["bmw_id85", "generic", "mercedes_mbux", "gm_cadillac", "honda_hft1"] {
        assert!(!hyundai_ccnc_sap_enabled(other, false, true), "{other}");
    }
}

#[test]
fn bmw_capabilities_match_implemented_paths_and_hevc_is_opt_in() {
    let features = video_session_features(false, false, false, true, false);
    for absent in ["hevc", "mainBuffered", "sessionManagement", "logTransfer", "vehicleStateProtocol", "altScreen"] {
        assert!(!features.iter().any(|f| f.as_str() == Some(absent)));
    }
    for present in ["uiContext", "viewAreas", "iAPChannel"] {
        assert!(features.iter().any(|f| f.as_str() == Some(present)));
    }
    assert!(video_session_features(false, false, false, true, true).iter().any(|f| f.as_str()==Some("hevc")));
    assert!(video_session_features(false, true, false, true, true).iter().any(|f| f.as_str()==Some("hevc")));
    let accepted=Value::dict(vec![("enabledFeatures",Value::array(vec![Value::str("hevc")]))]);
    assert!(negotiated_hevc(true,&accepted));
    assert!(!negotiated_hevc(false,&accepted));
    assert!(!negotiated_hevc(true,&Value::dict(vec![])));
}

#[test]
fn every_profile_omits_unimplemented_controller_features() {
    for mbux in [false,true] { for id9 in [false,true] { for compat in [false,true] { for bmw in [false,true] {
        for proposed in [session_features(mbux,id9,compat), video_session_features(mbux,id9,compat,bmw,true)] {
            for absent in ["sessionManagement", "logTransfer", "vehicleStateProtocol", "focusTransfer"] {
                assert!(!proposed.iter().any(|f| f.as_str() == Some(absent)), "unsupported {absent} profile={mbux}/{id9}/{compat}/{bmw}");
            }
            assert!(proposed.iter().any(|f| f.as_str() == Some("viewAreas")));
            if !mbux { for present in ["uiContext", "iAPChannel", "videoPlayback"] {
                assert!(proposed.iter().any(|f| f.as_str() == Some(present)));
            }}
        }
    }}}}
}

fn build_session_setup(device_id: &str, device_name: &str, timing_port: u16, encrypted: bool, mbux: bool, id9: bool, media_compat: bool, request_receiver_stats: bool) -> Vec<u8> {
    let session_uuid = box_session_uuid();
    let mut fields: Vec<(&str, Value)> = vec![
        ("deviceID", Value::str(device_id)),
        // This is the resolved phone identity (real or existing stable fallback), not an AP BSSID.
        ("macAddress", Value::str(device_id)),
        ("name", Value::str(device_name)),
        ("model", Value::str("iPhone16,1")),
        ("osName", Value::str("iPhone OS")),
        ("osBuildVersion", Value::str("21F90")),
        ("osVersion", Value::str("17.5.1")),
        ("sourceVersion", Value::str("770.8.1")),
        ("timingPort", Value::int(timing_port as i64)),
        ("sessionUUID", Value::str(&session_uuid)),
        ("sessionCorrelationUUID", Value::str(&random_uuid_upper())),
        ("statsCollectionEnabled", Value::bool(request_receiver_stats)),
        ("updateSessionRequest", Value::bool(false)),
        ("keepAliveLowPower", Value::bool(true)),
        (
            "features",
            Value::array(session_features(mbux, id9, media_compat)),
        ),
    ];
    if !encrypted {
        // AirPlayEncryptionType::NONE = 1<<0（未配对会话必须显式声明，否则被当
        // 「声明加密但无密钥」拒收）。
        fields.push(("et", Value::int(1)));
    }
    bplist::encode(&Value::dict(fields))
}

pub(crate) fn supports_realtime_media_rebuild(p: &AirplayParams, info: &Value, desktop: bool) -> bool {
    // NBT Evo closes the session after a second RECORD on main-audio unborrow (#197).
    if p.head_unit_profile == "bmw_id6" { return false; }
    // The shared MBUX policy uses a single RECORD, even without a model in /info.
    let mercedes = p.head_unit_profile == "mercedes_mbux"
        || info.get("manufacturer").and_then(Value::as_str)
            .is_some_and(|name| name.to_ascii_lowercase().contains("mercedes"))
        || info.get("model").and_then(Value::as_str).filter(|model| !model.is_empty())
            .or(p.receiver_model.as_deref())
            .is_some_and(|model| model.to_ascii_uppercase().starts_with("MB_"));
    !desktop && !mercedes
}

pub(crate) fn requires_aac_teardown_before_setup(p: &AirplayParams, desktop: bool) -> bool {
    // Mobis ccNC rejects a second live type 102 with 400 and closes control (#561).
    !desktop && (p.ccnc_startup() || matches!(p.head_unit_profile.as_str(), "bmw_id85" | "bmw_id9"))
}

fn use_box_bootstrap(requested: bool, info: &Value) -> bool {
    requested && !["name", "model", "manufacturer"].iter().any(|key| {
        let value = info.get(key).and_then(Value::as_str).unwrap_or("").to_ascii_lowercase();
        value.contains("winplay") || value.contains("diplay")
    })
}

/// Issue #401: Hyundai Mobis ccNC (AirTunes/450.14.3) experimental MFi SAP exchange.
/// Strictly scoped to `hyundai_ccnc` on non-desktop encrypted sessions.
fn hyundai_ccnc_sap_enabled(head_unit_profile: &str, desktop_receiver: bool, encrypted: bool) -> bool {
    head_unit_profile == "hyundai_ccnc" && !desktop_receiver && encrypted
}

pub(crate) async fn activate_session(channel: &Arc<RtspChannel>, declaration: &[u8], pipeline: &Arc<Mutex<crate::pipeline::Pipeline>>) -> Result<(), String> {
    record_for_activation(channel, pipeline).await?;
    declare_initial_resources(channel, declaration, pipeline).await
}

pub(crate) async fn record_for_activation(channel: &Arc<RtspChannel>, pipeline: &Arc<Mutex<crate::pipeline::Pipeline>>) -> Result<(), String> {
    emit_log("AIRPLAY: 开始 RECORD（屏幕流建立前）");
    record_session(channel).await?;
    crate::pipeline::activation(pipeline, "RECORD");
    emit_log("AIRPLAY: ✓ RECORD 完成；声明资源后建立屏幕流");
    Ok(())
}

pub(crate) async fn declare_initial_resources(channel: &Arc<RtspChannel>, declaration: &[u8], pipeline: &Arc<Mutex<crate::pipeline::Pipeline>>) -> Result<(), String> {
    let reply = channel.request("POST", "/command", declaration, "application/x-apple-binary-plist", &[], Duration::from_secs(5)).await?;
    crate::resource_trace::validate_ack("RESOURCES", &reply)?;
    crate::pipeline::activation(pipeline, "RESOURCES_ACCEPTED");
    emit_log("MODES: initial resource declaration acknowledged; ownership and receiver UI remain separate");
    Ok(())
}

pub(crate) async fn record_session(channel: &Arc<RtspChannel>) -> Result<(), String> {
    record_session_with_timeout(channel, Duration::from_secs(5)).await
}

pub(crate) async fn record_session_with_timeout(channel: &Arc<RtspChannel>, timeout: Duration) -> Result<(), String> {
    // CatPlay AirPlayRtspClient::record 使用无请求体的 RECORD /。
    let reply = channel.request(
        "RECORD", "/", &[], "application/x-apple-binary-plist", &[], timeout,
    ).await?;
    crate::resource_trace::validate_ack("RECORD", &reply)?;
    Ok(())
}

fn valid_station_mac(value: &str) -> Option<String> {
    let parts=value.split(':').collect::<Vec<_>>();
    if parts.len()!=6 || parts.iter().any(|part|part.len()!=2 || !part.bytes().all(|b|b.is_ascii_hexdigit())) { return None; }
    let first=u8::from_str_radix(parts[0],16).ok()?;
    let normalized=value.to_ascii_lowercase();
    if first&1!=0 || normalized=="00:00:00:00:00:00" || normalized=="02:00:00:00:00:00" { return None; }
    Some(normalized)
}

#[derive(Debug)]
struct SessionInfo {
    value: Value,
    fresh: bool,
    bmw_map_context: bool,
    setup_accepted_at: std::time::Instant,
}

impl SessionInfo {
    fn audio_capabilities(&self, same_connection: bool) -> Value {
        let mut info = self.value.clone();
        if !self.fresh && !same_connection {
            if let Value::Dict(entries) = &mut info {
                entries.retain(|(key, _)| !matches!(key.as_str(), Some("audioFormats" | "audioLatencies")));
            }
        }
        info
    }

    fn bind_main_media_latency_source(&self, channel: &RtspChannel, early_connection: u64) {
        let rtsp = channel.trace_id();
        let source = if self.fresh { rtsp } else { early_connection };
        let _ = channel.main_media_latency_source.set(source);
        if source != rtsp {
            emit_log(&format!("AUDIO-LATENCY: RTSP#{rtsp} ignoring main media declaration from retired RTSP#{source}"));
        }
    }
}

#[test]
fn retired_info_cannot_supply_auxiliary_audio_formats_or_latency() {
    let mut info = SessionInfo {
        value: Value::dict(vec![("model", Value::str("BMW")),
            ("audioFormats", Value::array(vec![])), ("audioLatencies", Value::array(vec![]))]),
        fresh: false,
        bmw_map_context: false,
        setup_accepted_at: std::time::Instant::now(),
    };
    let retired = info.audio_capabilities(false);
    assert_eq!(retired.get("model").and_then(Value::as_str), Some("BMW"));
    assert!(retired.get("audioFormats").is_none());
    assert!(retired.get("audioLatencies").is_none());
    assert!(info.audio_capabilities(true).get("audioFormats").is_some());
    info.fresh = true;
    assert!(info.audio_capabilities(false).get("audioFormats").is_some());
}

#[derive(Default)]
struct SessionOptions {
    ccnc: bool,
    hcp3_diagnostics: bool,
    id9_instrument: bool,
    request_receiver_stats: bool,
    bmw_mgu: bool,
    local_focus: bool,
    wireless_box: bool,
}

impl SessionOptions {
    fn is_id9(p: &AirplayParams) -> bool {
        p.head_unit_profile == "bmw_id9" && p.id9_screen_bootstrap && !p.desktop_receiver
    }

    fn is_mgu(p: &AirplayParams) -> bool {
        p.head_unit_profile == "bmw_id85" && !p.skip_bluetooth_handoff && !p.desktop_receiver
    }

    fn observe_mgu_tracks(p: &AirplayParams, desktop: bool) -> bool {
        Self::is_mgu(p) && !desktop
    }

    fn for_receiver(p: &AirplayParams) -> Self {
        Self {
            ccnc: p.ccnc_startup(),
            hcp3_diagnostics: p.head_unit_profile == "audi_hcp3" && !p.desktop_receiver,
            request_receiver_stats: p.request_receiver_stats,
            id9_instrument: Self::is_id9(p),
            bmw_mgu: Self::is_mgu(p),
            local_focus: !p.is_wireless_box() && p.carwith_display.is_none() && !p.mbux_screen_bootstrap && !p.desktop_receiver,
            wireless_box: p.is_wireless_box(),
        }
    }
}

async fn setup_and_read_info(
    channel: &Arc<RtspChannel>, device_id: &str, device_name: &str, timing_port: u16, encrypted: bool, previous_info: Value, mbux: bool, id9: bool, media_compat: bool, bmw: bool, prefer_hevc: bool, propose_buffered: bool, cleanup: Option<&mut crate::negotiation_cleanup::NegotiationCleanup>, network_mac: Option<&str>, cluster: Option<crate::cluster_screen::Offer>, options: SessionOptions,
) -> Result<(Value, SessionInfo, bool, bool), String> {
    let SessionOptions { id9_instrument, request_receiver_stats, bmw_mgu, local_focus, wireless_box, ccnc, hcp3_diagnostics } = options;
    if hcp3_diagnostics {
        // A command may arrive before the session /info reply or display attachment.
        channel.cluster_ingress().enable_hcp3_diagnostics(channel.trace_id());
    }
    let request_receiver_stats = request_receiver_stats && !wireless_box;
    let prefer_hevc = prefer_hevc && !wireless_box;
    let cluster = cluster.filter(|_| !wireless_box);
    if id9_instrument && cluster.is_some() {
        // The first IC show/stop can race the authenticated /info response.
        channel.cluster_ingress().track_pending_id9_selections();
    }
    emit_log(&format!("AIRPLAY: session device name={device_name} statsCollectionEnabled={request_receiver_stats}"));
    let mut buffered_offered = propose_buffered && !wireless_box;
    let mut cluster_offered = cluster.is_some();
    let bmw_instrument_urls = cluster.as_ref().is_some_and(|offer| offer.advertises_bmw_urls(&previous_info));
    let bmw_session_info = encrypted && bmw_mgu && use_box_bootstrap(true, &previous_info)
        && !crate::cluster_screen::declares_diplay_displays(&previous_info);
    let mut request = bplist::parse(&build_session_setup(device_id, device_name, timing_port, encrypted, mbux, id9, media_compat, request_receiver_stats)).map_err(|e|e.to_string())?;
    if let Value::Dict(fields) = &mut request {
        // #340: the working trace has no advertised features. Keep the real controller
        // identity and fresh timing/session fields. The exact plist size is not a contract.
        if wireless_box {
            fields.retain(|(key, _)| matches!(key.as_str(),
                Some("deviceID" | "macAddress" | "name" | "model" | "sourceVersion" | "timingPort" | "sessionUUID" | "et")));
        }
        if (ccnc && encrypted) || (bmw && !id9 && !mbux && use_box_bootstrap(true, &previous_info)) {
            if let Some(mac) = network_mac.and_then(valid_station_mac) {
                if let Some((_,value)) = fields.iter_mut().find(|(key,_)|key.as_str()==Some("macAddress")) {
                    *value = Value::str(&mac);
                }
                emit_log("SESSION-IDENTITY: SETUP macAddress uses verified Wi-Fi station; deviceID unchanged");
            }
        }
        if let Some((_,features))=fields.iter_mut().find(|(key,_)|key.as_str()==Some("features")) {
            let mut offer = video_session_features(mbux,id9,media_compat,bmw,prefer_hevc);
            if local_focus && !mbux { offer.push(Value::str("focusTransfer")); }
            if cluster_offered {
                offer.push(Value::str("altScreen"));
            }
            if buffered_offered {
                offer.push(Value::str("mainBuffered"));
            }
            *features=Value::array(offer);
        }
        if cluster_offered {
            fields.push((Value::str("altScreenURLs"), crate::cluster_screen::instrument_urls(bmw_instrument_urls)));
        }
    }
    let body=bplist::encode(&request);
    if media_compat {
        emit_log(&format!("MBUX-MEDIA: hevc_proposed={prefer_hevc} mainBuffered_proposed={buffered_offered}"));
    }
    if wireless_box {
        emit_log(&format!("WIRELESS-BOX: session SETUP bytes={} features=0 codec=h264 mainBuffered=false", body.len()));
    } else if id9 {
        if let Some(sid) = request.get("sessionCorrelationUUID").and_then(Value::as_str) {
            channel.id9_trace.get_or_init(|| format!("ID9 sid={sid}"));
        }
        let features = request.get("features").and_then(Value::as_array).map(Vec::as_slice).unwrap_or_default();
        emit_log(&format!("ID9: session SETUP identity_consistent=true features={} hevc_proposed={prefer_hevc} mainBuffered_proposed={} timing_port_valid={}",
            features.len(), features.iter().any(|f|f.as_str()==Some("mainBuffered")), timing_port != 0));
    }
    let mut hevc_proposed=prefer_hevc;
    let mut reply = channel.request(
        "SETUP", "/setup", &body, "application/x-apple-binary-plist", &[], Duration::from_secs(10),
    ).await?;
    // An explicit rejection has not created a session. Withdraw each offered feature
    // at most once, keeping the same URI and identity. Never replay an uncertain SETUP.
    for (name, offered) in [("altScreen", &mut cluster_offered), ("mainBuffered", &mut buffered_offered), ("hevc", &mut hevc_proposed)] {
        if !*offered || !matches!(reply.status(),400|406|415|451|456|461) { continue; }
        emit_log(&format!("AIRPLAY: session SETUP rejected status={}; retry without {name}",reply.status()));
        if let Value::Dict(fields)=&mut request {
            if name == "altScreen" {
                fields.retain(|(key, _)| key.as_str() != Some("altScreenURLs"));
            }
            if let Some((_,Value::Array(offer)))=fields.iter_mut().find(|(key,_)|key.as_str()==Some("features")) {
                offer.retain(|f| f.as_str() != Some(name));
            }
        }
        *offered=false;
        reply=channel.request("SETUP","/setup",&bplist::encode(&request),"application/x-apple-binary-plist",&[],Duration::from_secs(10)).await?;
    }
    if reply.status() != 200 {
        return Err(format!("会话 SETUP 被拒 [{}]（deviceID={device_id}；接收端若启用设备过滤请选择该地址）", reply.first_line));
    }
    if let Some(cleanup)=cleanup {cleanup.accepted();}
    let setup = bplist::parse_rtsp(&reply.body).map_err(|e| format!("SETUP 应答解析失败: {e}"))?;
    crate::resource_trace::validate_status("SESSION_SETUP", &setup)?;
    // SETUP 前的 455 只说明阶段未就绪，不能据此认定车机没有显示能力。
    emit_log("AIRPLAY: 会话 SETUP 已接受——读取会话内 /info");
    // MGU22 keeps separate lists for alternate-screen and main UI contexts.
    // The IC still selects its own display URL.
    let advertise_instrument_map = encrypted && cluster_offered && (bmw_instrument_urls || id9_instrument) &&
        crate::cluster_screen::alt_screen_enabled(&setup);
    let mut info_fields = Vec::new();
    if advertise_instrument_map {
        info_fields.push(("altScreenURLs", crate::cluster_screen::instrument_urls(true)));
    }
    let id9_map = id9_instrument && advertise_instrument_map;
    let advertise_map_context = (bmw_session_info || id9_map) && setup.get("enabledFeatures").and_then(Value::as_array)
        .is_some_and(|features| features.iter().any(|feature| feature.as_str() == Some("uiContext")));
    if advertise_map_context {
        info_fields.push(("uiContextURLs", Value::array(vec![
            Value::str("maps:"),
            Value::str("mobilephone:"),
            Value::str("nowplaying:"),
        ])));
    }
    let (info, info_source) = match fetch_info(channel, info_fields, InfoPhase::Session { bmw: bmw_session_info }).await {
        Ok(mut value) if value.as_dict().map(|d| !d.is_empty()).unwrap_or(false) => {
            if let Some(trace) = channel.id9_trace.get() { emit_log(&format!("{trace} INFO_RESULT source=session_info")); }
            emit_log("AIRPLAY: 会话内 /info 成功，采用本轮车机显示能力");
            if bmw_mgu && !id9 && advertise_instrument_map {
                match crate::cluster_screen::normalize_mgu_pair(&mut value) {
                    Ok(Some(index)) => emit_log(&format!("CLUSTER: RTSP#{} /info MGU missing_type accepted ic_index={index} role=111 source=ic_uuid", channel.trace_id())),
                    Err(reason) => emit_log(&format!("CLUSTER: RTSP#{} /info MGU missing_type rejected={reason}", channel.trace_id())),
                    Ok(None) => {}
                }
            }
            if let Some(contexts) = crate::receiver_ui::info_context_summary(&value, bmw_session_info) {
                emit_log(&format!("RECEIVER-UI: RTSP#{} /info ui_context_advertised={advertise_map_context} {contexts}", channel.trace_id()));
            }
            if bmw_session_info || id9_map {
                emit_log(&format!("CLUSTER: RTSP#{} /info {}", channel.trace_id(), crate::cluster_screen::bmw_initial_urls(&value)));
                emit_log(&format!("CLUSTER: RTSP#{} /info altScreenSuggestUIURLs={}", channel.trace_id(),
                    crate::cluster_screen::bmw_suggestion_list(&value)));
            }
            (value, "session_info")
        }
        Ok(_) => {
            if let Some(trace) = channel.id9_trace.get() { emit_log(&format!("{trace} INFO_RESULT source=fallback_empty")); }
            emit_log("AIRPLAY: 会话内 /info 为空，保留先前能力或设置兜底");
            buffered_offered = false;
            (previous_info, "fallback_empty")
        }
        Err(error) => {
            if let Some(trace) = channel.id9_trace.get() { emit_log(&format!("{trace} INFO_RESULT source=fallback_error error={error:?}")); }
            emit_log(&format!("AIRPLAY: 会话内 /info 仍不可用（{error}），保留先前能力或设置兜底"));
            buffered_offered = false;
            (previous_info, "fallback_error")
        }
    };
    for line in media_info_latency_lines(channel.trace_id(), info_source, &info) {
        emit_log(&line);
    }
    if let Some(offer) = cluster.filter(|_| cluster_offered) {
        let deferred = !matches!(offer, crate::cluster_screen::Offer::Declared(_));
        if info_source == "session_info" {
            if let Some(display) = offer.resolve_with_diagnostics(&info, &setup, id9_instrument, |line| {
                emit_log(&format!("CLUSTER: RTSP#{} /info {line}", channel.trace_id()));
            }) {
                channel.cluster_ingress().configure_views(&display);
                let _ = channel.cluster_display.set(display);
            }
        }
        emit_log(&format!("CLUSTER: altScreen offered=true awaited_displays={deferred} info_source={info_source} map_url_in_info_request={advertise_instrument_map} maps_context_in_info_request={advertise_map_context} confirmed={}",
            channel.cluster_display.get().is_some()));
    }
    let fresh = info_source == "session_info";
    if hcp3_diagnostics {
        // Inspect the final SETUP after any feature rejection. An earlier /info is
        // never proof of a map choice on this session.
        let setup_urls = request.get("altScreenURLs").and_then(Value::as_array).map_or(0, Vec::len);
        let peer_context = setup.get("enabledFeatures").and_then(Value::as_array)
            .is_some_and(|features| features.iter().any(|v| v.as_str() == Some("uiContext")));
        let declared = if fresh { crate::cluster_screen::hcp3_declarations(&info) } else { "declarations=unavailable".into() };
        emit_log(&format!("HCP3-CLUSTER: RTSP#{} setup_urls={setup_urls} peer_altScreen={} peer_uiContext={peer_context} info_map_urls={advertise_instrument_map} info_maps_context={advertise_map_context} info_source={info_source} {declared}",
            channel.trace_id(), crate::cluster_screen::alt_screen_enabled(&setup)));
    }
    Ok((setup, SessionInfo { value: info, fresh, bmw_map_context: fresh && advertise_map_context,
        setup_accepted_at: reply.received_at }, hevc_proposed, buffered_offered))
}

pub(crate) fn build_screen_setup(conn_id: i64, uuid: &str) -> Vec<u8> {
    build_screen_setup_with_latency(conn_id, uuid, 25)
}

pub(crate) fn build_screen_setup_with_latency(conn_id: i64, uuid: &str, latency_ms: i64) -> Vec<u8> {
    bplist::encode(&Value::dict(vec![(
        "streams",
        Value::array(vec![Value::dict(vec![
            ("type", Value::int(110)), // 110=主屏（100 是音频，会开 UDP 端口）
            ("streamConnectionID", Value::int(conn_id)),
            ("uuid", Value::str(uuid)),
            ("latencyMs", Value::int(latency_ms)),
        ])]),
    )]))
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
// Main and MainHigh use UDP. MainBuffered uses length-prefixed TCP.
pub(crate) enum AudioCodec { Pcm, Pcm441, Aac, Aac441, BufferedAac }
impl AudioCodec {
    pub(crate) fn stream_type(self) -> i64 { match self { Self::Pcm | Self::Pcm441 => 100, Self::BufferedAac => 103, Self::Aac | Self::Aac441 => 102 } }
    fn format(self) -> i64 { match self {Self::Pcm=>1<<15,Self::Pcm441=>1<<11,Self::Aac | Self::BufferedAac=>1<<23,Self::Aac441=>1<<22} }
    fn rate(self) -> u32 { if matches!(self, Self::Aac441 | Self::Pcm441) {44100} else {48000} }
    fn spf(self) -> i64 { if matches!(self, Self::Pcm | Self::Pcm441) {352} else {1024} }
    fn compression_type(self) -> i64 {
        match self {
            Self::Pcm | Self::Pcm441 => 1,
            Self::Aac | Self::Aac441 | Self::BufferedAac => 4,
        }
    }
}
fn media_priority(info: &Value, codec: AudioCodec) -> Option<crate::audio_formats::Priority> {
    crate::audio_formats::rows(info, codec.stream_type(), "media").find_map(|(rank, row)| {
        let bits = row.get("audioOutputFormats")?.as_int()?;
        (bits >= 0 && bits & codec.format() != 0
            && (codec != AudioCodec::BufferedAac || uses_classic_buffered_packets(row))).then_some(rank)
    })
}

pub(crate) fn declares_media(info: &Value, codec: AudioCodec) -> bool {
    media_priority(info, codec).is_some()
}

// Keep existing profile/rate ordering within each tier. The legacy PCM48
// attempt has no matching declaration and must stay behind declared formats.
fn order_media_roles(info: &Value, preference: &str, plan: &mut [AudioCodec]) {
    // AAC preference already places PCM retries at the appropriate rate.
    // Only rank adjacent AAC choices against one another in that mode.
    for group in plan.chunk_by_mut(|a, b| {
        preference != "aac" || (a.stream_type() == 100) == (b.stream_type() == 100)
    }) {
        group.sort_by_key(|&codec| {
            let rank = media_priority(info, codec);
            (rank.is_none(), rank)
        });
    }
}

pub(crate) fn effective_desktop(p: &AirplayParams, info: &Value) -> bool {
    p.desktop_receiver || !use_box_bootstrap(true, info)
}

// #401: retain the empty opcode 2 body during the first-delay experiment.
fn main_screen_keep_alive_stats(ccnc: bool, forced: bool, info: &Value) -> bool {
    !ccnc && (forced || info.get("keepAliveSendStatsAsBody").and_then(Value::as_bool).unwrap_or(false))
}

const ZHIDUOJING_AIBOX: &str = "zhiduojing_aibox";

pub(crate) fn wireless_adapter(profile: &str) -> bool {
    matches!(profile, "wireless_carplay_box" | ZHIDUOJING_AIBOX)
}

impl AirplayParams {
    fn corsair_a2dp(&self) -> bool { self.corsair_audio == Some(CorsairAudio::A2dp) }

    fn main_media_enabled(&self) -> bool { self.enable_audio && !self.corsair_a2dp() }

    // Only /info on this connection can identify an automatic reconnect.
    // Never infer a click from the Bluetooth direction, a cached name or a paired MAC.
    pub(crate) fn shared_screen_claim(&self, modes: &crate::modes::Modes, fresh: bool,
        model: &str, desktop: bool) -> Option<&'static str> {
        if !modes.can_claim_startup_500() || !fresh || desktop || self.desktop_receiver || self.bmw_capabilities ||
            self.bmw_box_bootstrap || self.nbt_audio_first || self.id9_screen_bootstrap ||
            self.mbux_screen_bootstrap || self.ccnc_startup() || self.is_wireless_box() {
            return None;
        }
        if self.manual_connection { return Some("manual"); }
        (self.receiver_previously_connected && model.trim().eq_ignore_ascii_case("smart-DHU"))
            .then_some("smart-DHU_reconnect")
    }

    pub(crate) fn id85_independent_navigation(&self) -> bool {
        // The motorcycle profile shares ID8.5's protocol ID but skips Bluetooth handoff.
        self.head_unit_profile == "bmw_id85" && !self.skip_bluetooth_handoff
            && !self.desktop_receiver && self.independent_navigation_audio
    }

    pub(crate) fn ccnc_session(&self, desktop: bool, encrypted: bool) -> bool {
        self.ccnc_startup() && !desktop && encrypted
    }

    pub(crate) fn ccnc_startup(&self) -> bool {
        self.head_unit_profile == "hyundai_ccnc" && !self.desktop_receiver && self.screen_resource_lifecycle
            && !self.id9_screen_bootstrap && !self.mbux_screen_bootstrap && !self.nbt_audio_first
    }

    pub(crate) fn ccnc_media_candidates(&self, info: &Value) -> Vec<AudioCodec> {
        // The ccNC advertises both 100/PCM and 102/AAC. Respect an explicit PCM override.
        audio_candidates(info, if self.audio_codec == "pcm" { "pcm" } else { "aac" }, true)
    }

    pub(crate) fn is_wireless_box(&self) -> bool {
        wireless_adapter(&self.head_unit_profile)
    }

    pub(crate) fn is_zhiduojing_aibox(&self) -> bool {
        self.head_unit_profile == ZHIDUOJING_AIBOX
    }

    // Keep ID9 capability, audio and cluster policy independent of the type 110 order.
    pub(crate) fn id9_record_first(&self) -> bool {
        self.head_unit_profile == "bmw_id9" && self.id9_screen_bootstrap && self.bmw_box_bootstrap
            && self.skip_bluetooth_handoff && !self.desktop_receiver && !self.nbt_audio_first
            && !self.mbux_screen_bootstrap && self.receiver_model.as_deref() == Some("IDC23-U12-BMW-26-11")
    }

    pub(crate) fn id9_screen_first(&self) -> bool {
        self.id9_screen_bootstrap && !self.id9_record_first()
    }

    async fn verify_screen_bootstrap(&self, channel: &Arc<RtspChannel>, encrypted: bool) -> Result<(), String> {
        if !self.id9_screen_bootstrap { return Ok(()); }
        if !encrypted {
            return Err("ID9 requires successful pair-verify; no plaintext media fallback".into());
        }
        // #340 shares ID9's screen ordering only. Run SAP on the final verified socket
        // every time, without enabling BMW resource, handoff or pairing migration policy.
        if self.is_wireless_box() || self.id9_record_first() {
            let tag = if self.is_zhiduojing_aibox() { "AIBox" }
                else if self.is_wireless_box() { "WIRELESS-BOX" } else { "ID9-U12" };
            emit_auth_log(&format!("{tag}: RTSP#{} /auth-setup before session SETUP", channel.trace_id()));
            crate::auth_setup::run(channel).await?;
        }
        Ok(())
    }

    fn projection_area(&self, outback_carwith: bool) -> Option<crate::display_layout::ProjectionArea> {
        use crate::display_layout::ProjectionArea;
        if outback_carwith {
            Some(ProjectionArea::View)
        } else if self.carwith_display.is_some() || self.system_carlife_source {
            Some(ProjectionArea::Safe)
        } else {
            None
        }
    }
    fn can_bridge_calls(&self, info: &Value) -> bool {
        self.enable_audio && self.call_audio_enabled && crate::call_audio::formats(info).next().is_some()
    }

    fn allows_buffered_media(&self) -> bool {
        self.main_media_enabled() && self.audio_codec != "pcm" && !self.is_wireless_box()
    }

    /// The pre-SETUP /info may omit type 103 even if it lists other formats.
    /// Propose here, but select type 103 only from fresh session capabilities.
    fn proposes_buffered_media(&self, encrypted: bool, info: &Value) -> bool {
        self.allows_buffered_media() && encrypted
            && (!self.nbt_audio_first || effective_desktop(self, info))
    }
}

#[cfg(test)]
fn buffered_profile_params_for_test() -> AirplayParams {
    AirplayParams {
        car_ip:"127.0.0.1".into(), airplay_port:7000, device_id:String::new(), device_name:String::new(),
        wifi_mac_address:None, identity_path:String::new(), receiver_id:None, receiver_model:None, receiver_previously_connected:true,
        manual_connection:false,
        enable_audio:true, corsair_audio:None, call_audio_enabled:false, independent_navigation_audio:true, audio_codec:"auto".into(), video_codec:"h264".into(), bmw_capabilities:true,
        microphone_probe:None, keep_alive_stats:false, request_receiver_stats:false, bmw_box_bootstrap:true, skip_bluetooth_handoff:false, cadillac_bluetooth_handoff:false, m2pro_bluetooth_handoff:false, m2pro_can_learn:false,denso_outback_hint:false, head_unit_profile:"bmw_id9".into(),
        mbux_screen_bootstrap:false, id9_screen_bootstrap:true, nbt_audio_first:false, mbux_media_compat:false,
        desktop_receiver:false, width:1920, height:720, touch_display:None, touch_rect:None,
        encoder_size:Arc::new(Mutex::new((1920,720))), touch_size:Arc::new(Mutex::new((1920,720))),
        carwith_display:None, carlife_theme:None, carwith_media_rate:None, carwith_stretch:false, system_carlife_source:false, screen_resource_lifecycle:true,
        pipeline:Arc::new(Mutex::new(crate::pipeline::Pipeline::new())),
    }
}

#[test]
fn external_video_sources_respect_receiver_viewports() {
    use crate::display_layout::ProjectionArea;
    let mut params = buffered_profile_params_for_test();
    assert!(params.projection_area(false).is_none());
    params.carwith_display = Some(crate::carlife::DisplayRequest::new(Default::default()));
    assert!(matches!(params.projection_area(false), Some(ProjectionArea::Safe)));
    assert!(matches!(params.projection_area(true), Some(ProjectionArea::View)));
    params.system_carlife_source = true;
    assert!(matches!(params.projection_area(false), Some(ProjectionArea::Safe)));
}

fn uses_classic_buffered_packets(value: &Value) -> bool {
    value.get("packetFormatAPAP").is_none_or(|v| v.as_bool() == Some(false))
}

/// #150 compares the first media SETUP after the existing ID9 bootstrap. The initial
/// session feature offer stays identical, so this comparison changes only media SETUP.
fn idc23_25_07_initial_media(p: &AirplayParams, info: &Value, fresh: bool) -> Option<Vec<AudioCodec>> {
    (fresh && p.enable_audio && p.audio_codec != "pcm" && p.id9_screen_bootstrap && p.head_unit_profile == "bmw_id9"
        && info.get("model").and_then(Value::as_str).is_some_and(|model| model.eq_ignore_ascii_case("IDC23-G68-BMW-25-07")))
        .then(|| [AudioCodec::Aac, AudioCodec::Aac441].into_iter().filter(|&codec| declares_media(info, codec)).collect())
}

fn prioritize_buffered_media(info: &Value, session: &Value, candidates: &mut Vec<AudioCodec>, preference: &str) {
    // /info declares the actual stream type, direction and format; the session's
    // feature summary is logged separately. A scoped SETUP determines acceptance.
    if !uses_classic_buffered_packets(info) || !uses_classic_buffered_packets(session) {
        return;
    }
    let Some(buffered) = media_priority(info, AudioCodec::BufferedAac) else { return };
    if !candidates.iter().any(|&codec| media_priority(info, codec).is_some_and(|rank| rank < buffered)) {
        prioritize_realtime_aac(candidates);
    }
    candidates.insert(0, AudioCodec::BufferedAac);
    order_media_roles(info, preference, candidates);
}

fn prioritize_realtime_aac(candidates: &mut [AudioCodec]) {
    if let Some(index) = candidates.iter().position(|codec| *codec == AudioCodec::Aac) {
        candidates[..=index].rotate_right(1);
    }
}

pub(crate) async fn buffered_fallback_candidates(p: &AirplayParams, info: &Value) -> Vec<AudioCodec> {
    let strict = p.id9_screen_bootstrap || (p.mbux_media_compat && !p.desktop_receiver);
    let mut candidates = media_setup_candidates(info, &p.audio_codec, false, strict, p.carwith_media_rate.as_ref()).await;
    candidates.retain(|codec| declares_media(info, *codec));
    // Before general 44.1 selection, strict/no-source recovery appended AAC44.1
    // then PCM44.1 after its 48 kHz candidates. Preserve that recovery order.
    if strict && p.carwith_media_rate.is_none() {
        candidates.sort_by_key(|codec| match codec { AudioCodec::Aac441 => 1, AudioCodec::Pcm441 => 2, _ => 0 });
    }
    // A receiver can declare only a 44.1 kHz fallback, even without a CarWith source.
    for codec in [AudioCodec::Aac441, AudioCodec::Pcm441] {
        if (p.audio_codec != "pcm" || codec.stream_type() == 100) && declares_media(info, codec)
            && !candidates.contains(&codec) {
            candidates.push(codec);
        }
    }
    prioritize_realtime_aac(&mut candidates);
    order_media_roles(info, &p.audio_codec, &mut candidates);
    candidates
}

// Check the source at the point of SETUP, including a late INIT during screen negotiation.
// A silent CarWith source must still allow navigation and session activation to proceed.
async fn media_setup_candidates(info: &Value, preference: &str, nbt: bool, strict: bool,
    source: Option<&tokio::sync::watch::Receiver<Option<u32>>>) -> Vec<AudioCodec> {
    let defaults = if nbt { nbt_audio_candidates(info, preference) }
        else { audio_candidates(info, preference, strict) };
    let Some(source) = source else { return defaults };
    let mut declared: Vec<_> = if nbt || preference == "aac" {
        vec![AudioCodec::Aac, AudioCodec::Aac441, AudioCodec::Pcm, AudioCodec::Pcm441]
    } else {
        vec![AudioCodec::Pcm, AudioCodec::Pcm441, AudioCodec::Aac, AudioCodec::Aac441]
    };
    // A source-rate match may reorder the eligible formats, never reintroduce
    // a format eliminated by the user's preference or an undeclared PCM probe.
    declared.retain(|codec| defaults.contains(codec) && declares_media(info,*codec));
    let mut source = source.clone();
    let mut rate = *source.borrow_and_update();
    if rate.is_none() && declared.iter().any(|c| c.rate()==44100) && declared.iter().any(|c| c.rate()==48000) {
        if let Ok(Ok(value)) = tokio::time::timeout(Duration::from_millis(350),source.wait_for(Option::is_some)).await {
            rate = *value;
        }
    }
    let mut plan = Vec::new();
    for codec in declared.iter().copied().filter(|c| Some(c.rate())==rate)
        .chain(defaults.iter().copied().filter(|c| declared.contains(c)))
        .chain(declared.iter().copied()).chain(defaults.iter().copied()) {
        if !plan.contains(&codec) { plan.push(codec); }
    }
    order_media_roles(info, preference, &mut plan);
    emit_log(&format!("AUDIO: CarWith MEDIA_INIT={rate:?}Hz media SETUP candidates={plan:?}"));
    plan
}
fn declared_realtime_candidates(info: &Value, preference: &str, order: [AudioCodec; 4]) -> Vec<AudioCodec> {
    let mut plan: Vec<_> = order.into_iter().filter(|&codec| declares_media(info, codec)).collect();
    // #533: only a missing PCM capability permits AAC. A rejected or timed-out
    // PCM SETUP does not mean that the receiver lacks PCM support.
    if preference == "pcm" && plan.iter().any(|codec| codec.stream_type() == 100) {
        plan.retain(|codec| codec.stream_type() == 100);
    }
    order_media_roles(info, preference, &mut plan);
    plan
}

fn nbt_audio_candidates(info: &Value, preference: &str) -> Vec<AudioCodec> {
    use AudioCodec::*;
    declared_realtime_candidates(info, preference, [Aac441, Aac, Pcm, Pcm441])
}

fn log_pcm_plan(rtsp: u64, preference: &str, info: &Value, plan: &[AudioCodec]) {
    if preference != "pcm" { return; }
    use AudioCodec::*;
    let reason = match plan.first() {
        Some(Aac | Aac441) => "pcm_not_declared_fallback_aac",
        Some(codec) if declares_media(info, *codec) => "pcm_declared",
        Some(_) => "legacy_pcm_probe",
        None => "no_declared_realtime_media",
    };
    emit_log(&format!("AUDIO-PLAN: RTSP#{rtsp} preference=pcm reason={reason} PCM44={} PCM48={} AAC44={} AAC48={} candidates={plan:?}",
        declares_media(info, Pcm441), declares_media(info, Pcm), declares_media(info, Aac441), declares_media(info, Aac)));
}

#[cfg(test)]
mod capability_audio_selection_tests {
    use super::*;
    use crate::aux_setup::Kind;
    fn format(kind: i64, role: &str, direction: &str, bits: i64) -> Value {
        Value::dict(vec![("type",Value::int(kind)),("audioType",Value::str(role)),(direction,Value::int(bits))])
    }
    fn info(formats: Vec<Value>) -> Value { Value::dict(vec![("audioFormats",Value::array(formats))]) }

    #[tokio::test]
    async fn pcm_preference_id6_uses_only_advertised_aac441_before_record() {
        use AudioCodec::*;
        // G38-NBTEvo-0716 (#533). The type 100 rows advertise no stereo PCM.
        let caps = info(vec![
            format(100, "default", "audioOutputFormats", 0xc000000),
            format(101, "default", "audioOutputFormats", 0x1000000),
            format(102, "media", "audioOutputFormats", 0x400000),
            format(100, "telephony", "audioOutputFormats", 0xc000000),
            format(100, "speechRecognition", "audioOutputFormats", 0x8000000),
            format(100, "alert", "audioOutputFormats", 0x1000000),
        ]);
        let (tx, rx) = tokio::sync::watch::channel(None);
        for preference in ["pcm", "auto", "aac"] {
            assert_eq!(nbt_audio_candidates(&caps, preference), [Aac441]);
            assert_eq!(media_setup_candidates(&caps, preference, true, false, Some(&rx)).await, [Aac441]);
        }
        tx.send_replace(Some(48000));
        assert_eq!(media_setup_candidates(&caps, "pcm", true, false, Some(&rx)).await, [Aac441]);
    }

    #[tokio::test]
    async fn pcm_preference_keeps_declared_pcm_and_ranks_only_eligible_carwith_rates() {
        use AudioCodec::*;
        let aac = format(102, "media", "audioOutputFormats", (1<<22) | (1<<23));
        let dual = info(vec![aac.clone()]);
        let mixed = info(vec![aac, format(100, "default", "audioOutputFormats", 1<<11)]);
        let (tx, rx) = tokio::sync::watch::channel(Some(48000));
        for (nbt, strict) in [(true, false), (false, true), (false, false)] {
            assert_eq!(media_setup_candidates(&dual, "pcm", nbt, strict, None).await,
                if nbt { [Aac441, Aac] } else { [Aac, Aac441] });
            tx.send_replace(Some(48000));
            assert_eq!(media_setup_candidates(&dual, "pcm", nbt, strict, Some(&rx)).await, [Aac, Aac441]);
            let expected = if nbt || strict { vec![Pcm441] } else { vec![Pcm441, Pcm] };
            assert_eq!(media_setup_candidates(&mixed, "pcm", nbt, strict, Some(&rx)).await, expected);
            tx.send_replace(Some(44100));
            assert_eq!(media_setup_candidates(&dual, "pcm", nbt, strict, Some(&rx)).await, [Aac441, Aac]);
        }
    }

    #[test]
    fn pcm_preference_does_not_infer_aac_from_unrelated_or_missing_outputs() {
        use AudioCodec::*;
        let invalid = info(vec![
            format(102, "media", "audioInputFormats", 1<<22),
            format(102, "telephony", "audioOutputFormats", 1<<23),
            format(102, "media", "audioOutputFormats", -1),
            format(103, "media", "audioOutputFormats", 1<<23),
            format(100, "media", "audioOutputFormats", 1<<22),
        ]);
        for caps in [invalid, info(vec![]), Value::dict(vec![])] {
            assert!(nbt_audio_candidates(&caps, "pcm").is_empty());
            assert!(audio_candidates(&caps, "pcm", true).is_empty());
            assert_eq!(audio_candidates(&caps, "pcm", false), [Pcm]);
        }
    }

    #[test]
    fn ccnc_only_overrides_requested_main_screen_keep_alive_body() {
        let mut p = buffered_profile_params_for_test();
        p.id9_screen_bootstrap = false;
        for profile in ["hyundai_ccnc", "hyundai", "bmw_id85", "bmw_id9", "wireless_carplay_box", "lincoln_generic", ""] {
            p.head_unit_profile = profile.into();
            assert_eq!(p.ccnc_session(false, true), profile == "hyundai_ccnc", "{profile}");
            assert!(!p.ccnc_session(true, true));
            assert!(!p.ccnc_session(false, false));
            for declared in [None, Some(false), Some(true)] {
                let info = Value::dict(declared.into_iter()
                    .map(|v| ("keepAliveSendStatsAsBody", Value::Bool(v))).collect());
                for forced in [false, true] {
                    assert_eq!(main_screen_keep_alive_stats(p.ccnc_startup(), forced, &info),
                        profile != "hyundai_ccnc" && (forced || declared == Some(true)), "{profile}");
                }
            }
        }
    }

    #[test]
    fn ccnc_defers_only_its_own_media_and_prefers_declared_main_high() {
        let mut p = buffered_profile_params_for_test();
        p.id9_screen_bootstrap = false;
        p.bmw_box_bootstrap = false;
        p.bmw_capabilities = false;
        let formats = info(vec![format(100,"media","audioOutputFormats",1<<15),
            format(102,"media","audioOutputFormats",1<<23)]);
        for profile in ["bmw_id85", "bmw_id9", "wireless_carplay_box", "lincoln_generic", ""] {
            p.head_unit_profile = profile.into();
            assert!(!p.ccnc_startup());
        }
        p.head_unit_profile = "hyundai_ccnc".into();
        assert!(p.ccnc_startup());
        assert_eq!(p.ccnc_media_candidates(&formats), vec![AudioCodec::Aac, AudioCodec::Pcm]);
        let pcm = info(vec![format(100,"media","audioOutputFormats",1<<15)]);
        assert_eq!(p.ccnc_media_candidates(&pcm), vec![AudioCodec::Pcm]);
        p.audio_codec = "pcm".into();
        assert_eq!(p.ccnc_media_candidates(&formats), vec![AudioCodec::Pcm]);
        assert_eq!(p.ccnc_media_candidates(&info(vec![format(102, "media", "audioOutputFormats", 1<<22)])),
            [AudioCodec::Aac441]);
        p.desktop_receiver = true;
        assert!(!p.ccnc_startup());
    }

    #[test]
    fn receiver_compat_role_case_never_displaces_exact_or_combines_directions() {
        let row = |role, input, output| Value::dict(vec![("type",Value::int(100)),("audioType",Value::str(role)),
            ("audioInputFormats",Value::int(input)),("audioOutputFormats",Value::int(output))]);
        let upper = row("SpeechRecognition",16,16);
        assert!(crate::mic_probe::shared_format(&info(vec![upper.clone()])).is_some());
        assert!(crate::mic_probe::shared_format(&info(vec![upper, row("speechRecognition",16,0)])).is_none());
        assert!(crate::mic_probe::shared_format(&info(vec![row("SpeechRecognition",16,0),row("SPEECHRECOGNITION",0,16)])).is_none());
        assert_eq!(audio_candidates(&info(vec![row("Media",0,1<<15)]),"auto",true),vec![AudioCodec::Pcm]);
        assert!(audio_candidates(&info(vec![row("Media",0,1<<15),row("media",0,0)]),"auto",true).is_empty());
    }

    #[test]
    fn receiver_compat_latency_accepts_only_exact_micros_and_keeps_selector_checks() {
        let latency = |value, sr| Value::dict(vec![("audioLatencies",Value::array(vec![
            Value::dict(vec![("type",Value::int(100)),("sr",sr),("outputLatencyMicros",value)])]))]);
        let measured = latency(Value::Real(35_000.0),Value::int(48_000));
        assert_eq!(media_latency_ms(&measured,AudioCodec::Pcm),35);
        assert!(media_info_latency_lines(1,"session_info",&measured)[0].contains("35000"));
        for bad in [Value::Real(35000.1),Value::Real(-35000.0),Value::Real(f64::NAN),Value::Real(f64::INFINITY),
                    Value::Real(2.0f64.powi(63)),Value::str("35000")] {
            assert_eq!(media_latency_ms(&latency(bad, Value::int(48000)),AudioCodec::Pcm),200);
        }
        assert_eq!(media_latency_ms(&latency(Value::Real(35000.0), Value::int(44100)),AudioCodec::Pcm),200);
    }

    #[test]
    fn audio_role_fallback_handles_omitted_roles_and_rejects_unrelated_ones() {
        for role in [None, Some("compatibility"), Some("default"), Some("alert"), Some(""), Some("MediaExtra")] {
            let row = |kind, mask| {
                let mut fields = vec![("type", Value::int(kind)), ("audioInputFormats", Value::int(mask)),
                    ("audioOutputFormats", Value::int(mask))];
                if let Some(name) = role { fields.push(("audioType", Value::str(name))); }
                Value::dict(fields)
            };
            let caps = info(vec![row(100, (1 << 15) | (1 << 29) | (1 << 4)), row(101, 1 << 30),
                row(102, 1 << 23), row(107, 1 << 29)]);
            let usable = matches!(role, None | Some("compatibility" | "default"));
            let expected = if usable { vec![AudioCodec::Pcm, AudioCodec::Aac] } else { vec![] };
            assert_eq!(audio_candidates(&caps, "auto", true), expected);
            assert_eq!(crate::aux_setup::supports(&caps, Kind::Navigation), usable);
            assert_eq!(crate::aux_setup::supports(&caps, Kind::Speech), usable);
            assert_eq!(crate::mic_probe::shared_format(&caps).is_some(), usable);
            assert_eq!(crate::mic_probe::independent_format(&caps).is_some(), usable);
            assert_eq!(crate::call_audio::formats(&caps).next().is_some(), usable);
        }
        let latencies = Value::dict(vec![("audioLatencies", Value::array(vec![Value::dict(vec![
            ("type", Value::int(100)), ("outputLatencyMicros", Value::int(123_000)),
        ])]))]);
        assert_eq!(media_latency_ms(&latencies, AudioCodec::Pcm), 123);
    }

    #[test]
    fn audio_role_never_combines_directions_or_inherits_a_lower_priority_mask() {
        use crate::mic_probe::{shared_format, independent_format, InputFormat};
        let duplex = |role: &str, bits| Value::dict(vec![("type", Value::int(100)), ("audioType", Value::str(role)),
            ("audioInputFormats", Value::int(bits)), ("audioOutputFormats", Value::int(bits))]);
        let mut rows = vec![
            duplex("compatibility", (1 << 4) | (1 << 15)),
            duplex("default", (1 << 29) | (1 << 11)),
            format(107, "compatibility", "audioInputFormats", 1 << 28),
            format(107, "speechRecognition", "audioInputFormats", 1 << 29),
            format(101, "compatibility", "audioOutputFormats", 1 << 30),
            format(101, "default", "audioInputFormats", 1 << 30),
        ];
        let caps = info(rows.clone());
        assert_eq!(shared_format(&caps), Some(InputFormat::Opus24));
        assert_eq!(independent_format(&caps), Some(InputFormat::Opus24));
        assert_eq!(audio_candidates(&caps, "auto", true), [AudioCodec::Pcm441]);
        assert!(!crate::aux_setup::supports(&caps, Kind::Navigation));
        for name in ["telephony", "speechRecognition"] {
            rows.push(format(100, name, "audioInputFormats", 1 << 29));
            rows.push(format(100, name, "audioOutputFormats", 1 << 29));
        }
        rows.reverse();
        let caps = info(rows);
        assert_eq!(shared_format(&caps), None);
        assert!(crate::call_audio::formats(&caps).next().is_none());
        assert!(crate::aux_setup::supports(&caps, Kind::Speech));
        let bad = info(vec![Value::dict(vec![("type", Value::int(100)), ("audioType", Value::int(0)),
            ("audioOutputFormats", Value::int(1 << 15))])]);
        assert!(!declares_media(&bad, AudioCodec::Pcm));
    }

    #[tokio::test]
    async fn audio_role_preserves_explicit_media_across_streams_rates_and_buffering() {
        use AudioCodec::*;
        let output = |kind, role, bits| format(kind, role, "audioOutputFormats", bits);
        let caps = info(vec![output(100, "default", 1 << 15), output(102, "media", 1 << 22),
            output(103, "compatibility", 1 << 23)]);
        let (_tx, source) = tokio::sync::watch::channel(Some(48_000));
        let mut plan = media_setup_candidates(&caps, "auto", false, true, Some(&source)).await;
        assert_eq!(plan, [Aac441, Pcm]);
        prioritize_buffered_media(&caps, &Value::dict(vec![]), &mut plan, "auto");
        assert_eq!(plan, [Aac441, Pcm, BufferedAac]);
        let mut aac = audio_candidates(&caps, "aac", true);
        prioritize_buffered_media(&caps, &Value::dict(vec![]), &mut aac, "aac");
        assert_eq!(aac, [Aac441, BufferedAac, Pcm]);
        assert_eq!(audio_candidates(&caps, "pcm", true), [Pcm]);
        let other = info(vec![output(100, "media", 1 << 15), output(102, "compatibility", 1 << 23)]);
        assert_eq!(nbt_audio_candidates(&other, "auto"), [Pcm, Aac]);
        assert_eq!(audio_candidates(&other, "aac", true), [Aac, Pcm]);
        let setup = bplist::parse(&build_audio_setup_for_codec(1, 200, plan[1])).unwrap();
        let row = &setup.get("streams").unwrap().as_array().unwrap()[0];
        assert_eq!(row.get("audioType").and_then(Value::as_str), Some("media"));
        let invalid = info(vec![Value::dict(vec![("type", Value::int(103)), ("packetFormatAPAP", Value::bool(true)),
            ("audioOutputFormats", Value::int(1 << 23))])]);
        assert!(!declares_media(&invalid, BufferedAac));
    }

    #[test]
    fn audio_role_probe_explicit_roles_from_mgu_and_box() {
        let duplex = |role: &str, bits| Value::dict(vec![("type", Value::int(100)), ("audioType", Value::str(role)),
            ("audioInputFormats", Value::int(bits)), ("audioOutputFormats", Value::int(bits))]);
        let mgu = info(vec![duplex("default", 0x30000000), duplex("telephony", 0x30000000),
            duplex("speechRecognition", 0x20000000), format(100, "alert", "audioOutputFormats", 0x40000000),
            format(102, "media", "audioOutputFormats", 0x800000), format(101, "default", "audioOutputFormats", 0x40000000)]);
        assert_eq!(audio_candidates(&mgu, "auto", true), [AudioCodec::Aac]);
        assert!(crate::aux_setup::supports(&mgu, Kind::Navigation));
        assert!(crate::aux_setup::supports(&mgu, Kind::Speech));
        assert!(crate::mic_probe::shared_format(&mgu).is_some());
        assert!(crate::mic_probe::independent_format(&mgu).is_none());
        assert!(crate::call_audio::formats(&mgu).next().is_some());
        let receiver = info(vec![format(100, "compatibility", "audioOutputFormats", 0x814),
            format(101, "compatibility", "audioOutputFormats", 0x800),
            format(100, "media", "audioOutputFormats", 0x800), format(102, "media", "audioOutputFormats", 0x400000)]);
        assert_eq!(audio_candidates(&receiver, "auto", true), [AudioCodec::Pcm441, AudioCodec::Aac441]);
        assert!(!crate::aux_setup::supports(&receiver, Kind::Navigation));
    }

    #[test]
    fn only_id85_with_independent_navigation_tracks_the_path_even_without_main_media() {
        let mut p = buffered_profile_params_for_test();
        for (profile, motorcycle, enabled, negotiated, without_media) in [
            ("bmw_id85", false, true, true, true),
            ("bmw_id85", true, true, true, false),
            ("bmw_id85", false, false, true, false),
            ("bmw_id85", false, true, false, false),
            ("bmw_id9", false, true, true, false),
            ("bmw_id6", false, true, true, false),
            ("gm_cadillac", false, true, true, false),
            ("generic", false, true, true, false),
        ] {
            p.head_unit_profile = profile.into();
            p.skip_bluetooth_handoff = motorcycle;
            p.independent_navigation_audio = enabled;
            let audio = navigation_audio_for_session(&p, false, false, negotiated, Arc::default());
            assert_eq!(audio.is_some(), without_media,
                "{profile} motorcycle={motorcycle} enabled={enabled} negotiated={negotiated}");
            assert!(navigation_audio_for_session(&p, true, true, negotiated, Arc::default()).is_none());
        }
    }

    #[test]
    fn cadillac_skips_navigation_claim_only_for_single_mix() {
        let navigation_audio_profile = |p: &AirplayParams, desktop, main, independent|
            navigation_audio_for_session(p, desktop, main, independent, Arc::default()).map(|audio| audio.profile);
        let mut p = buffered_profile_params_for_test();
        for enabled in [false, true] {
            p.independent_navigation_audio = enabled;
            for independent in [false, true] {
                p.head_unit_profile = "gm_cadillac".into();
                assert_eq!(navigation_audio_profile(&p, false, true, independent),
                    (!enabled && !independent).then_some("gm_cadillac"));
                assert_eq!(navigation_audio_profile(&p, true, true, independent), None);
                assert_eq!(navigation_audio_profile(&p, false, false, independent), None);
                p.head_unit_profile = "bmw_id85".into();
                assert_eq!(navigation_audio_profile(&p, false, true, independent), Some("bmw_id85"));
                for profile in ["generic", "bmw_id6", "bmw_id9", "mercedes_mbux"] {
                    p.head_unit_profile = profile.into();
                    assert_eq!(navigation_audio_profile(&p, false, true, independent), None);
                }
            }
        }
    }

    #[test]
    fn telephony_alone_can_create_an_auxiliary_controller_for_any_enabled_profile() {
        let bidirectional = info(vec![Value::dict(vec![
            ("type", Value::int(100)), ("audioType", Value::str("telephony")),
            ("audioInputFormats", Value::int(1 << 4)), ("audioOutputFormats", Value::int(1 << 4)),
        ])]);
        let output_only = info(vec![format(100, "telephony", "audioOutputFormats", 1 << 4)]);
        let mut params = buffered_profile_params_for_test();
        params.independent_navigation_audio = false;
        assert!(params.carwith_media_rate.is_none());
        assert!(independent_audio_kinds(&params, &bidirectional).is_empty());
        for profile in ["bmw_id85", "bmw_id9", "bmw_id6", "mercedes_mbux", "generic", "desktop", "remote"] {
            params.head_unit_profile = profile.into();
            params.enable_audio = true;
            params.call_audio_enabled = false;
            assert!(!params.can_bridge_calls(&bidirectional), "{profile}");
            params.call_audio_enabled = true;
            assert!(params.can_bridge_calls(&bidirectional), "{profile}");
            assert!(!params.can_bridge_calls(&output_only), "{profile}");
            params.enable_audio = false;
            assert!(!params.can_bridge_calls(&bidirectional), "{profile}");
        }
    }

    #[test]
    fn speech_requires_declared_output_for_every_profile() {
        let output = info(vec![format(100,"speechRecognition","audioOutputFormats",1<<29)]);
        let mut p = buffered_profile_params_for_test();
        for profile in ["bmw_id85","bmw_id9","bmw_id6","mercedes_mbux","generic","desktop","remote"] {
            p.head_unit_profile=profile.into();
            p.bmw_capabilities=profile.starts_with("bmw_");
            p.id9_screen_bootstrap=profile=="bmw_id9";
            p.nbt_audio_first=profile=="bmw_id6";
            p.desktop_receiver=profile=="desktop";
            assert_eq!(independent_audio_kinds(&p,&output), &[Kind::Speech], "{profile}");
            for wrong in [info(vec![]), info(vec![format(100,"speechRecognition","audioInputFormats",1<<29)]),
                info(vec![format(100,"media","audioOutputFormats",1<<29)]),
                info(vec![format(101,"speechRecognition","audioOutputFormats",1<<29)]),
                info(vec![format(100,"speechRecognition","audioOutputFormats",1<<28)]),
                info(vec![format(100,"speechRecognition","audioOutputFormats",-1)])] {
                assert!(independent_audio_kinds(&p,&wrong).is_empty(), "{profile}");
            }
        }
    }

    #[test]
    fn id85_keeps_independent_navigation_for_both_sources() {
        let formats = info(vec![
            format(100, "speechRecognition", "audioOutputFormats", 1 << 29),
            format(101, "default", "audioOutputFormats", 1 << 30),
        ]);
        let mut params = buffered_profile_params_for_test();
        let (_rate, carwith_rate) = tokio::sync::watch::channel(Some(48_000));
        for source_rate in [None, Some(carwith_rate)] {
            params.carwith_media_rate = source_rate;
            params.head_unit_profile = "bmw_id85".into();
            assert_eq!(independent_audio_kinds(&params, &formats), &[Kind::Speech, Kind::Navigation]);
        }
    }

    #[test]
    fn declared_44100_formats_survive_strict_nbt_and_user_preferences() {
        use AudioCodec::*;
        let only441=info(vec![format(100,"media","audioOutputFormats",1<<11),format(102,"media","audioOutputFormats",1<<22)]);
        for strict in [false,true] {
            let mut auto=vec![Pcm441,Aac441];
            let mut pcm=vec![Pcm441];
            let mut aac=vec![Aac441,Pcm441];
            if !strict {auto.push(Pcm);pcm.push(Pcm);aac.push(Pcm);}
            assert_eq!(audio_candidates(&only441,"auto",strict), auto);
            assert_eq!(audio_candidates(&only441,"pcm",strict), pcm);
            assert_eq!(audio_candidates(&only441,"aac",strict), aac);
        }
        assert_eq!(nbt_audio_candidates(&only441,"auto"), [Aac441,Pcm441]);
        assert_eq!(nbt_audio_candidates(&only441,"pcm"), [Pcm441]);
        let all=info(vec![format(100,"media","audioOutputFormats",(1<<11)|(1<<15)),format(102,"media","audioOutputFormats",(1<<22)|(1<<23))]);
        for strict in [false,true] {
            assert_eq!(audio_candidates(&all,"auto",strict), [Pcm,Aac,Pcm441,Aac441]);
            assert_eq!(audio_candidates(&all,"aac",strict), [Aac,Aac441,Pcm,Pcm441]);
            assert_eq!(audio_candidates(&all,"pcm",strict), [Pcm,Pcm441]);
        }
        assert_eq!(nbt_audio_candidates(&all,"auto"), [Aac441,Aac,Pcm,Pcm441]);
        let generic=info(vec![format(100,"media","audioInputFormats",1<<11),format(102,"default","audioOutputFormats",1<<22)]);
        assert_eq!(audio_candidates(&generic,"auto",true), [Aac441]);
        assert_eq!(nbt_audio_candidates(&generic,"auto"), [Aac441]);
        let invalid=info(vec![format(100,"media","audioInputFormats",1<<11),format(102,"alert","audioOutputFormats",1<<22)]);
        assert!(audio_candidates(&invalid,"auto",true).is_empty());
        assert!(nbt_audio_candidates(&invalid,"auto").is_empty());
    }

    #[tokio::test]
    async fn buffered_recovery_retains_existing_order_and_carwith_rate_ranking() {
        use AudioCodec::*;
        let formats=info(vec![format(100,"media","audioOutputFormats",(1<<11)|(1<<15)),
            format(102,"media","audioOutputFormats",(1<<22)|(1<<23))]);
        let mut p=buffered_profile_params_for_test();
        for preference in ["auto","aac"] {
            p.audio_codec=preference.into();
            assert_eq!(buffered_fallback_candidates(&p,&formats).await, [Aac,Pcm,Aac441,Pcm441]);
        }
        p.audio_codec="pcm".into();
        assert_eq!(buffered_fallback_candidates(&p,&formats).await, [Pcm,Pcm441]);
        p.audio_codec="auto".into();
        let only441=info(vec![format(100,"media","audioOutputFormats",1<<11),format(102,"media","audioOutputFormats",1<<22)]);
        assert_eq!(buffered_fallback_candidates(&p,&only441).await, [Aac441,Pcm441]);
        let (_tx,rx)=tokio::sync::watch::channel(Some(44100));
        p.carwith_media_rate=Some(rx);
        assert_eq!(buffered_fallback_candidates(&p,&only441).await, [Pcm441,Aac441]);
    }
}
fn audio_candidates(info: &Value, preference: &str, strict: bool) -> Vec<AudioCodec> {
    use AudioCodec::*;
    let ordered = match preference {
        "aac" => [Aac, Aac441, Pcm, Pcm441],
        _ => [Pcm, Aac, Pcm441, Aac441],
    };
    let mut candidates = declared_realtime_candidates(info, preference, ordered);
    // Some older receivers accept PCM48 SETUP even without a matching /info row.
    let aac_fallback = preference == "pcm" && matches!(candidates.first(), Some(Aac | Aac441));
    if !strict && !aac_fallback && !candidates.contains(&Pcm) {
        candidates.push(Pcm);
    }
    candidates
}
fn audio_latency_entries<'a>(info: &'a Value, stream_type: i64, audio_type: &'a str) -> impl Iterator<Item = &'a Value> {
    info.get("audioLatencies").and_then(Value::as_array).into_iter().flatten()
        .filter(move |entry| {
            let kind = entry.get("type").or_else(|| entry.get("streamType"));
            entry.as_dict().is_some()
                && kind.is_none_or(|value| value.as_int() == Some(stream_type))
                && (audio_type != "media" || entry.get("streamType").is_none_or(|value| value.as_int() == Some(stream_type)))
                && entry.get("audioType").is_none_or(|value| {
                    value.as_str().is_some_and(|role| role.eq_ignore_ascii_case(audio_type))
                })
        })
}

fn media_info_latency_lines(rtsp: u64, source: &str, info: &Value) -> [String; 3] {
    [100, 102, 103].map(|stream_type| {
        let values: Vec<_> = audio_latency_entries(info, stream_type, "media").map(|entry| {
            let micros = match entry.get("outputLatencyMicros") {
                Some(value) => value.as_exact_int().map_or_else(|| "invalid".to_owned(), |n| n.to_string()),
                None => "missing_field".to_owned(),
            };
            let selectors: Vec<_> = ["sr", "ss", "ch", "ct"].into_iter().filter_map(|key| {
                entry.get(key).map(|value| {
                    let value = value.as_int().map_or_else(|| "invalid".to_owned(), |n| n.to_string());
                    format!("{key}={value}")
                })
            }).collect();
            if selectors.is_empty() {
                micros
            } else {
                format!("{micros}[{}]", selectors.join(" "))
            }
        }).collect();
        let raw = if values.is_empty() { "missing_entry".into() } else { values.join(",") };
        format!("AUDIO-LATENCY: RTSP#{rtsp} INFO source={source} type={stream_type} audioType=media outputLatencyMicros={raw}")
    })
}

const DEFAULT_MEDIA_LATENCY_MS: i64 = 200;

fn declared_media_latency_ms(info: &Value, codec: AudioCodec) -> Option<i64> {
    // R14G17 uses 16-bit samples for these PCM formats and for decoded AAC-LC output.
    // A zero SETUP latency can select a receiver-specific fallback, e.g. 1 s on WinPlay.
    output_audio_latency_ms(info, codec.stream_type(), "media",
        [i64::from(codec.rate()), 16, 2, codec.compression_type()], false)
}

#[cfg(test)]
fn media_latency_ms(info: &Value, codec: AudioCodec) -> i64 {
    declared_media_latency_ms(info, codec).unwrap_or(DEFAULT_MEDIA_LATENCY_MS)
}

fn session_media_latency_ms(channel: &RtspChannel, info: &Value, codec: AudioCodec) -> (i64, &'static str) {
    if channel.main_media_latency_source.get().is_some_and(|&source| source != channel.trace_id()) {
        return (DEFAULT_MEDIA_LATENCY_MS, "default_stale_info");
    }
    declared_media_latency_ms(info, codec).map_or((DEFAULT_MEDIA_LATENCY_MS, "default"), |ms| (ms, "receiver"))
}

fn trace_main_setup(rtsp: u64, codec: AudioCodec, latency: (i64, &str), ready: bool,
                    control: bool, high_accuracy: bool) {
    // Only negotiated attributes. Never persist SETUP bodies, keys, addresses or stream identifiers.
    let event = if ready { "media_setup_ready" } else { "media_setup_offer" };
    crate::emit_media_trace(crate::timing::monotonic_nanos() / 1_000_000, event,
        &format!("RTSP#{rtsp} type={} codec={codec:?} rate={} spf={} audioLatencyMs={} latencySource={} controlPortPresent={control} highAccuracy={high_accuracy}",
            codec.stream_type(), codec.rate(), codec.spf(), latency.0, latency.1));
}

/// R14G17 orders the rows and treats absent selectors as wildcards.
// Receiver declaration in microseconds, not a measured capture delay.
// Preserve receiver ordering and wildcard selectors, including a real zero.
pub(crate) fn input_latency_us(info: &Value, kind: i64, role: &str, format: [i64; 4]) -> Option<i64> {
    audio_latency_entries(info, kind, role).filter(|row| {
        row.get("streamType").is_none_or(|v| v.as_exact_int() == Some(kind)) &&
        ["sr","ss","ch","ct"].into_iter().zip(format).all(|(k,n)|
            row.get(k).is_none_or(|v| v.as_exact_int() == Some(n)))
    }).find_map(|row| row.get("inputLatencyMicros")?.as_exact_int().filter(|us| *us >= 0))
}

#[test]
fn mic_latency_matches_direction_role_and_format() {
    let row = |kind, rate, delay| Value::dict(vec![("type",Value::int(kind)), ("sr",Value::int(rate)),
        ("audioType",Value::str("speechRecognition")), ("inputLatencyMicros",Value::int(delay))]);
    let info = Value::dict(vec![("audioLatencies",Value::array(vec![
        row(100,16000,10),row(107,24000,20),row(107,16000,-1),
        Value::dict(vec![("outputLatencyMicros", Value::int(40000))]),row(107,16000,0)]))]);
    assert_eq!(input_latency_us(&info,107,"speechRecognition",[16000,16,1,32]),Some(0));
    assert_eq!(input_latency_us(&info,100,"speechRecognition",[16000,16,1,32]),Some(10));
    assert_eq!(input_latency_us(&info,100,"telephony",[16000,16,1,32]),None);
}

pub(crate) fn output_audio_latency_ms(info: &Value, stream_type: i64, audio_type: &str,
    format: [i64; 4], allow_zero: bool) -> Option<i64> {
    let selectors = ["sr", "ss", "ch", "ct"].into_iter().zip(format);
    audio_latency_entries(info, stream_type, audio_type)
        .filter(|entry| selectors.clone().all(|(key, expected)| {
            entry.get(key).is_none_or(|value| value.as_int() == Some(expected))
        }))
        .find_map(|entry| entry.get("outputLatencyMicros").and_then(Value::as_exact_int)
            .filter(|&micros| micros >= 0)
            .map(|micros| micros / 1000)
            .filter(|&millis| allow_zero || millis > 0))
}

#[cfg(test)]
fn build_audio_setup_for_codec(conn_id: i64, latency_ms: i64, codec: AudioCodec) -> Vec<u8> {
    build_audio_setup_request(conn_id, latency_ms, codec, None, None, false)
}

fn bind_main_audio_control(factory: &dyn SocketProvider, host: &str, codec: AudioCodec) -> Option<UdpSocket> {
    if !matches!(codec.stream_type(), 100 | 102) { return None; }
    let socket = factory.open_udp(host, 0).filter(|socket|
        socket.local_addr().is_ok_and(|addr| addr.port() != 0));
    if socket.is_none() {
        emit_log(&format!("AUDIO-RTCP: type={} local bind failed; using existing SETUP", codec.stream_type()));
    }
    socket
}

fn build_audio_setup_request(conn_id: i64, latency_ms: i64, codec: AudioCodec, shk: Option<&[u8; 32]>, control_port: Option<u16>, high_accuracy: bool) -> Vec<u8> {
    let mut stream = vec![
        ("type", Value::int(codec.stream_type())),
        ("streamConnectionID", Value::int(conn_id)),
        ("audioFormat", Value::int(codec.format())),
        ("audioType", Value::str("media")),
        ("audioLatencyMs", Value::int(latency_ms)),
        ("input", Value::bool(false)),
        ("supportsRTPPacketRedundancy", Value::bool(false)),
        ("spf", Value::int(codec.spf())),
    ];
    // Leave the validated PCM proposal unchanged. AAC explicitly describes compression/rate.
    if matches!(codec.stream_type(), 102 | 103) {
        stream.extend([("ct", Value::int(codec.compression_type())), ("sr", Value::int(codec.rate().into()))]);
    }
    if let Some(port) = control_port {
        stream.push(("controlPort", Value::int(i64::from(port))));
        if high_accuracy { stream.push(("supportsHighAccuracyTimestamps", Value::bool(true))); }
    }
    // DiPlay decrypts type 103 with this key directly and drops the stream when it is absent.
    if let Some(key) = shk { stream.push(("shk", Value::Data(key.to_vec()))); }
    bplist::encode(&Value::dict(vec![("streams",Value::array(vec![Value::dict(stream)]))]))
}

// A receiver may omit echoes. An explicit conflict cannot be used to open
// a sender with the proposed key, packet size or clock.
fn validate_media_echo(stream: &Value, connection_id: i64, codec: AudioCodec) -> Result<(), String> {
    for (field, expected) in [("status", 0), ("streamConnectionID", connection_id),
        ("audioFormat", codec.format()), ("sr", i64::from(codec.rate())),
        ("spf", codec.spf()), ("ct", codec.compression_type())] {
        if stream.get(field).is_some_and(|v| v.as_int() != Some(expected)) {
            return Err(format!("unexpected {field}"));
        }
    }
    if stream.get("audioType").is_some_and(|v| v.as_str() != Some("media")) {
        return Err("unexpected audioType".into());
    }
    if stream.get("input").is_some_and(|v| v.as_bool() != Some(false)) {
        return Err("unexpected input".into());
    }
    Ok(())
}

#[test]
fn media_setup_echo_allows_omissions_but_rejects_conflicting_fields() {
    use AudioCodec::*;
    for codec in [Pcm, Pcm441, Aac, Aac441, BufferedAac] {
        let check = |row: Value| validate_media_echo(&row, 42, codec);
        assert!(check(Value::dict(vec![])).is_ok());
        let offer = bplist::parse(&build_audio_setup_for_codec(42, 100, codec)).unwrap();
        assert!(check(offer.get("streams").unwrap().as_array().unwrap()[0].clone()).is_ok());
        for (key, wrong) in [
            ("status", Value::int(1)), ("streamConnectionID", Value::int(43)),
            ("streamConnectionID", Value::real(42.0)), ("audioFormat", Value::int(1 << 6)),
            ("sr", Value::int(24000)), ("spf", Value::int(480)), ("ct", Value::int(32)),
            ("audioType", Value::str("telephony")), ("input", Value::bool(true)),
            ("input", Value::int(0)),
        ] {
            assert!(check(Value::dict(vec![(key, wrong)])).is_err(), "{codec:?} {key}");
        }
    }
}

/// Type 103 has a TCP data port. Its optional control port is separate from the RTSP anchor.
fn buffered_endpoints(stream: &Value, connection_id: i64) -> Result<(u16, u32), String> {
    validate_media_echo(stream, connection_id, AudioCodec::BufferedAac)?;
    if !uses_classic_buffered_packets(stream) {
        return Err("unsupported buffered packet format".into());
    }
    let data = stream.get("dataPort").and_then(valid_port).ok_or("invalid TCP dataPort")?;
    if stream.get("controlPort").is_some_and(|v| valid_port(v).is_none()) {
        return Err("invalid controlPort".into());
    }
    // Two-byte length, 12-byte header, tag, nonce and a nonempty AAC access unit.
    let buffer = stream.get("audioBufferSize").and_then(Value::as_int)
        .and_then(|n| u32::try_from(n).ok()).filter(|n| *n > 38).ok_or("invalid audioBufferSize")?;
    Ok((data, buffer))
}

/// Owned by one RTSP connection. A replacement can leave both the old sender
/// and a candidate allocated until the media pump acknowledges its pause.
#[derive(Default)]
pub(crate) struct MediaAllocations {
    // An empty queue means at least one allocation has no confirmed ID. Keep
    // the original type-wide cleanup for those peers, only while paused.
    scopes: std::collections::BTreeMap<i64, std::collections::VecDeque<i64>>,
}

impl MediaAllocations {
    pub(crate) fn observe(&mut self, kind: i64, offered: i64, accepted: Option<&Value>, live: Option<i64>) {
        let confirmed = accepted.is_some_and(|row|
            row.get("streamConnectionID").and_then(Value::as_int) == Some(offered)
            && row.get("status").is_none_or(|v| v.as_int() == Some(0))
            && row.get("audioType").is_none_or(|v| v.as_str() == Some("media")));
        let previous = self.scopes.get(&kind);
        if !confirmed || previous.is_some_and(|ids| ids.is_empty())
            || live.is_some_and(|old| !previous.is_some_and(|ids| ids.contains(&old))) {
            self.scopes.insert(kind, Default::default());
            return;
        }
        let ids = self.scopes.entry(kind).or_default();
        if !ids.contains(&offered) { ids.push_back(offered); }
    }

    fn next(&self, kind: i64) -> Option<i64> {
        self.scopes.get(&kind)?.front().copied()
    }

    fn acknowledged(&mut self, kind: i64, id: Option<i64>) -> Result<bool, String> {
        if self.next(kind) != id { return Err("stale media TEARDOWN confirmation".into()); }
        if let Some(ids) = self.scopes.get_mut(&kind) {
            ids.pop_front();
            if !ids.is_empty() { return Ok(false); }
        }
        self.scopes.remove(&kind);
        Ok(true)
    }
}

pub(crate) fn validate_scoped_audio_teardown(reply: &crate::rtsp::RtspMessage, kind: i64, id: i64, role: &str)
    -> Result<(), String> {
    crate::mic_probe::validate_audio_teardown(reply, kind, id, role, false)
}

async fn teardown_media(channel: &RtspChannel, kind: i64, timeout: Duration) -> Result<(), String> {
    let deadline = tokio::time::Instant::now() + timeout;
    loop {
        let id = channel.media_allocations.lock().next(kind);
        let body = match id {
            Some(id) => crate::mic_probe::teardown(kind, id),
            None => bplist::encode(&Value::dict(vec![("streams", Value::array(vec![
                Value::dict(vec![("type", Value::int(kind))]),
            ]))])),
        };
        let remaining = deadline.saturating_duration_since(tokio::time::Instant::now());
        if remaining.is_zero() { return Err(format!("type{kind} TEARDOWN deadline expired")); }
        let reply = channel.request("TEARDOWN", "/", &body, "application/x-apple-binary-plist", &[], remaining).await?;
        match id {
            Some(id) => validate_scoped_audio_teardown(&reply, kind, id, "media")?,
            None if kind == 103 => crate::resource_trace::validate_ack("BUFFERED_AUDIO_TEARDOWN", &reply)?,
            None => validate_realtime_teardown(&reply, kind)?,
        }
        // A failed or cancelled request leaves the exact same ID at the front
        // for the existing bounded retry. Never retry it as a type-wide removal.
        if channel.media_allocations.lock().acknowledged(kind, id)? { return Ok(()); }
    }
}

pub(crate) async fn retire_realtime_aac(channel: &RtspChannel) -> Result<(), String> {
    retire_realtime_media(channel, 102, Duration::from_secs(2)).await
}

pub(crate) async fn retire_realtime_pcm(channel: &RtspChannel) -> Result<(), String> {
    retire_realtime_media(channel, 100, Duration::from_secs(2)).await
}

async fn retire_realtime_media(channel: &RtspChannel, kind: i64, timeout: Duration) -> Result<(), String> {
    use std::sync::atomic::Ordering;
    let pending = if kind == 100 { &channel.realtime_pcm_cleanup_pending } else { &channel.realtime_aac_cleanup_pending };
    pending.store(true, Ordering::Release);
    channel.udp_media.set(kind, false);
    teardown_media(channel, kind, timeout).await?;
    pending.store(false, Ordering::Release);
    Ok(())
}

pub(crate) fn validate_realtime_teardown(reply: &crate::rtsp::RtspMessage, kind: i64) -> Result<(), String> {
    const AIRPLAY_NOT_FOUND: i64 = -6727;
    if kind == 101 && !reply.first_line.starts_with("RTSP/") {
        return Err("type101 teardown has no RTSP confirmation".into());
    }
    let validate_scope = |entry: &Value| {
        if entry.get("streamConnectionID").is_some() {
            return Err(format!("type{kind} teardown result covers only a stream ID"));
        }
        if matches!(kind, 100 | 101) {
            if entry.get("dataPort").is_some() || entry.get("controlPort").is_some() {
                return Err(format!("type{kind} teardown result contains SETUP ports"));
            }
            let role = if kind == 100 { "media" } else { "default" };
            if entry.get("type").is_some_and(|v| v.as_int() != Some(kind))
                || entry.get("audioType").is_some_and(|v| v.as_str() != Some(role)) {
                return Err(format!("type{kind} teardown result identifies a different stream"));
            }
        }
        Ok(())
    };
    if let Ok(root) = crate::bplist::parse_rtsp(&reply.body) {
        validate_scope(&root)?;
        if let Some(streams) = root.get("streams") {
            let streams = streams.as_array().ok_or("invalid realtime audio teardown stream list")?;
            if kind == 100 && streams.is_empty() { return Err("empty type100 teardown stream list".into()); }
            let mut absent = !streams.is_empty();
            for entry in streams {
                if entry.get("type").and_then(Value::as_int) != Some(kind) {
                    return Err(format!("type{kind} teardown result identifies a different stream type"));
                }
                validate_scope(entry)?;
                match entry.get("status").map(Value::as_int) {
                    Some(Some(AIRPLAY_NOT_FOUND)) => {}
                    None | Some(Some(0)) => absent = false,
                    _ => return Err(format!("type{kind} teardown rejected the requested media type")),
                }
            }
            if absent && matches!(reply.status(), 200 | 404)
                && root.get("status").is_none_or(|value| matches!(value.as_int(), Some(0 | AIRPLAY_NOT_FOUND))) {
                return Ok(());
            }
        }
    }
    let stage = match kind { 100 => "PCM_TEARDOWN", 101 => "NAV_TEARDOWN", _ => "AAC_TEARDOWN" };
    crate::resource_trace::validate_ack(stage, reply)
}

pub(crate) async fn retire_buffered_audio(channel: &RtspChannel) -> Result<(), String> {
    use std::sync::atomic::Ordering;
    let _ordered = channel.buffered_commands.lock().await;
    channel.buffered_cleanup_pending.store(true, Ordering::Release);
    teardown_media(channel, 103, Duration::from_secs(2)).await?;
    channel.udp_media.set(103, false);
    channel.buffered_cleanup_pending.store(false, Ordering::Release);
    Ok(())
}

async fn negotiate_buffered_audio(channel: &Arc<RtspChannel>, factory: &Arc<dyn SocketProvider>,
    shared: &[u8;32], p: &AirplayParams, desktop: bool, info: &Value) -> Option<AudioOut> {
    use std::sync::atomic::Ordering;
    use std::time::Instant;
    let is_bmw_id9 = p.head_unit_profile == "bmw_id9";
    let uri = crate::rtsp_uri::audio_uri(&p.car_ip, p.airplay_port);
    let anchor_uri = if is_bmw_id9 { channel.absolute_session_uri().map(str::to_owned) } else { None };
    let codec = AudioCodec::BufferedAac;
    let encoder = match crate::aac::AacEncoder::realtime(codec.rate()) {
        Ok(encoder) => encoder,
        Err(error) => { emit_log(&format!("BUFFERED-AUDIO: type103 encoder unavailable: {error}")); return None; }
    };
    let id = random_positive_i64();
    let latency = session_media_latency_ms(channel, info, codec);
    let latency_ms = latency.0;
    let key = stream_key(shared, id as u64);
    let request = build_audio_setup_request(id, latency_ms, codec, Some(&key), None, false);
    emit_log(&format!("BUFFERED-AUDIO: type103 SETUP latencyMs={latency_ms} shk_bytes={}", key.len()));
    let started = Instant::now();
    trace_main_setup(channel.trace_id(), codec, latency, false, false, false);
    channel.buffered_cleanup_pending.store(true, Ordering::Release);
    let accepted = channel.request("SETUP", &uri, &request, "application/x-apple-binary-plist",
        &[], Duration::from_secs(8)).await;
    let setup_ms = started.elapsed().as_millis();
    let result: Result<AudioOut, String> = async {
        let reply = accepted?;
        if reply.status() != 200 {
            channel.buffered_cleanup_pending.store(false, Ordering::Release);
            return Err(format!("SETUP rejected RTSP={}", reply.status()));
        }
        crate::resource_trace::validate_ack("BUFFERED_AUDIO_SETUP", &reply)?;
        let root = bplist::parse_rtsp(&reply.body).map_err(|e| format!("invalid SETUP response: {e:?}"))?;
        let stream = crate::screen_session::setup_stream::select_audio(&root, 103, id, false)?;
        channel.media_allocations.lock().observe(103, id, Some(stream), None);
        if !uses_classic_buffered_packets(&root) { return Err("unsupported SETUP packetFormatAPAP".into()); }
        let (data_port, buffer_bytes) = buffered_endpoints(stream, id)?;
        let factory = factory.clone();
        let host = p.car_ip.clone();
        let connect_started = Instant::now();
        let connect = tokio::task::spawn_blocking(move || factory.open_tcp(&host, data_port, 2500));
        let data = tokio::time::timeout(Duration::from_secs(3), connect).await
            .map_err(|_| "TCP connect deadline")?.map_err(|e| e.to_string())?
            .ok_or("network-bound TCP connection failed")?;
        let _ = data.set_nodelay(true);
        let _ = crate::traffic_qos::configure_cs4(&data);
        let connect_ms = connect_started.elapsed().as_millis();
        let control = crate::buffered_control::BufferedControl::new(
            channel.clone(), uri, anchor_uri, codec.rate(), codec.spf() as u32, is_bmw_id9);
        control.probe_anchor_for_profile(is_bmw_id9, desktop).await.map_err(|e| format!("GETANCHOR preflight: {e}"))?;
        let control_mode = control.control_mode();
        let mut out = AudioOut::new_buffered_aac(data, key, encoder, control, buffer_bytes);
        out.offload_aac(&channel.buffered_ownership).map_err(|error| format!("AAC worker: {error}"))?;
        out.observe_main_stream(channel.trace_id(), id, 0, reply.received_at, &channel.buffered_ownership, None);
        if is_bmw_id9 {
            emit_log(&format!("BUFFERED-AUDIO: RTSP#{} type103 streamConnectionID={id} playerBoundaryRemoteFlush=disabled experiment=298", channel.trace_id()));
        }
        emit_log(&format!("BUFFERED-AUDIO: type103 SETUP accepted rtsp_ms={setup_ms} tcp_port={data_port} tcp_ms={connect_ms} audioBufferSize={buffer_bytes} control_mode={control_mode} elapsed_ms={} playback_unconfirmed",
            started.elapsed().as_millis()));
        trace_main_setup(channel.trace_id(), codec, latency, true, port_of(stream.get("controlPort")) != 0, false);
        Ok(out)
    }.await;
    match result {
        Ok(out) => {
            channel.udp_media.set(103, true);
            channel.buffered_cleanup_pending.store(false, Ordering::Release);
            Some(out)
        }
        Err(error) => {
            emit_log(&format!("BUFFERED-AUDIO: type103 unusable reason={error} rtsp_ms={setup_ms} elapsed_ms={}", started.elapsed().as_millis()));
            if channel.buffered_cleanup_pending.load(Ordering::Acquire) {
                let cleanup = retire_buffered_audio(channel).await;
                emit_log(&format!("BUFFERED-AUDIO: type103 partial SETUP cleanup={cleanup:?}"));
            }
            None
        }
    }
}

pub(crate) async fn negotiate_audio(
    channel: &Arc<RtspChannel>,
    factory: &Arc<dyn SocketProvider>,
    shared: Option<&[u8; 32]>,
    p: &AirplayParams,
    desktop: bool,
    info: &Value,
    codec: AudioCodec,
) -> Option<AudioOut> {
    if channel.realtime_pcm_cleanup_pending.load(std::sync::atomic::Ordering::Acquire) {
        if let Err(error) = retire_realtime_media(channel, 100, Duration::from_secs(2)).await {
            emit_log(&format!("AUDIO: defer {codec:?}, type100 cleanup pending: {error}"));
            return None;
        }
    }
    if channel.realtime_aac_cleanup_pending.load(std::sync::atomic::Ordering::Acquire) {
        if let Err(error) = retire_realtime_aac(channel).await {
            emit_log(&format!("AUDIO: defer {codec:?}, type102 cleanup pending: {error}"));
            return None;
        }
    }
    if channel.buffered_cleanup_pending.load(std::sync::atomic::Ordering::Acquire) {
        if let Err(error) = retire_buffered_audio(channel).await {
            emit_log(&format!("BUFFERED-AUDIO: defer {codec:?}, type103 cleanup pending: {error}"));
            return None;
        }
    }
    if codec == AudioCodec::BufferedAac {
        if !p.allows_buffered_media() || !declares_media(info, codec) { return None; }
        return negotiate_buffered_audio(channel, factory, shared?, p, desktop, info).await;
    }
    match negotiate_realtime_audio(channel, factory, shared, p, desktop, info, codec, None).await {
        Ok(output) => Some(output),
        Err(error) => {
            if error.cleanup_stream(None).is_some() {
                if let Err(cleanup) = retire_realtime_media(channel, codec.stream_type(), Duration::from_secs(2)).await {
                    emit_log(&format!("AUDIO: unusable {codec:?} SETUP cleanup pending: {cleanup}"));
                }
            }
            None
        }
    }
}

#[derive(Debug)]
pub(crate) enum RealtimeSetupError {
    Rejected(u16),
    PossiblyAllocated(i64),
    UnexpectedStreamId { offered: i64, reported: i64 },
    Unavailable,
}

impl RealtimeSetupError {
    pub(crate) fn cleanup_stream(&self, active: Option<i64>) -> Option<i64> {
        let stream = match *self {
            Self::PossiblyAllocated(id) => id,
            Self::UnexpectedStreamId { reported, .. } if active != Some(reported) => reported,
            Self::UnexpectedStreamId { offered, .. } => offered,
            _ => return None,
        };
        (active != Some(stream)).then_some(stream)
    }
}

pub(crate) struct RealtimeReplacementSetup<'a> {
    pub exclude_id: i64,
    pub deadline: Option<tokio::time::Instant>,
    pub check: Option<crate::rtsp::CheckedWrite<'a>>,
}

fn distinct_realtime_stream_id(candidate: i64, excluded: Option<i64>) -> i64 {
    if excluded != Some(candidate) { return candidate; }
    if candidate == i64::MAX { 1 } else { candidate + 1 }
}

#[test]
fn realtime_stream_id_excludes_active_id_even_on_collision() {
    assert_eq!(distinct_realtime_stream_id(1, Some(1)), 2);
    assert_eq!(distinct_realtime_stream_id(i64::MAX, Some(i64::MAX)), 1);
    assert_eq!(distinct_realtime_stream_id(42, Some(1)), 42);
}

pub(crate) async fn negotiate_realtime_audio(
    channel: &Arc<RtspChannel>,
    factory: &Arc<dyn SocketProvider>,
    shared: Option<&[u8; 32]>,
    p: &AirplayParams,
    desktop: bool,
    info: &Value,
    codec: AudioCodec,
    replacement: Option<RealtimeReplacementSetup<'_>>,
) -> Result<AudioOut, RealtimeSetupError> {
    use std::sync::atomic::Ordering;
    let pcm = codec.stream_type() == 100;
    let pcm_pending = &channel.realtime_pcm_cleanup_pending;
    if pcm_pending.load(Ordering::Acquire) {
        return Err(RealtimeSetupError::Unavailable);
    }
    let replacing = replacement.is_some();
    let check = replacement.as_ref().and_then(|setup| setup.check);
    let setup_deadline = replacement.as_ref().and_then(|setup| setup.deadline);
    let encoder = if codec.stream_type() == 102 {
        match crate::aac::AacEncoder::realtime(codec.rate()) {
            Ok(encoder) => { emit_log(&format!("AUDIO: AAC-LC encoder ready {}Hz stereo 256kbps raw/SPF1024",codec.rate())); Some(encoder) }
            Err(error) => {
                emit_log(&format!("AUDIO: AAC encoder unavailable: {error}"));
                return Err(RealtimeSetupError::Unavailable);
            }
        }
    } else { None };
    let live = p.pipeline.lock().main_audio_feedback.as_ref()
        .filter(|sender| sender.target.rtsp == channel.trace_id() && sender.target.stream_type == codec.stream_type())
        .map(|sender| sender.target.stream_id);
    let excluded = replacement.map(|setup| setup.exclude_id).or(live);
    let conn_id = distinct_realtime_stream_id(random_positive_i64(), excluded);
    let latency = session_media_latency_ms(channel, info, codec);
    let latency_ms = latency.0;
    let mut local_control = bind_main_audio_control(factory.as_ref(), &p.car_ip, codec);
    let advertised_port = local_control.as_ref().and_then(|socket| socket.local_addr().ok()).map(|addr| addr.port());
    if let Some(port) = advertised_port {
        emit_log(&format!("AUDIO-RTCP: RTSP#{} type={} streamConnectionID={conn_id} SETUP advertisedControlPort={port}", channel.trace_id(), codec.stream_type()));
    }
    emit_log(&format!("AUDIO: SETUP {codec:?} {}Hz stereo SPF{} desktop={desktop} latencyMs={latency_ms}", codec.rate(), codec.spf()));
    // The BMW box uses its session URI for type 102 initial SETUP and stream replacement.
    let use_session_uri = (replacing && requires_aac_teardown_before_setup(p, desktop))
        || (codec.stream_type() == 102 && !desktop && p.head_unit_profile == "bmw_id85");
    let legacy_uri;
    let audio_uri = match channel.absolute_session_uri().filter(|_| use_session_uri) {
        Some(uri) => uri,
        None => {
            legacy_uri = crate::rtsp_uri::audio_uri(&p.car_ip, p.airplay_port);
            &legacy_uri
        }
    };
    let mut offer_port = advertised_port;
    let mut high_accuracy = offer_port.is_some();
    let resp = loop {
        let setup_timeout = setup_deadline.map_or(Duration::from_secs(8), |deadline| {
            deadline.saturating_duration_since(tokio::time::Instant::now())
        });
        if setup_timeout.is_zero() { return Err(RealtimeSetupError::Unavailable); }
        let body = build_audio_setup_request(conn_id, latency_ms, codec, None, offer_port, high_accuracy);
        trace_main_setup(channel.trace_id(), codec, latency, false, offer_port.is_some(), high_accuracy);
        let (reply, written) = if pcm {
            let mark_allocation = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
                channel.while_session_live(|| {
                    let result = write();
                    // The negotiation future may be cancelled while waiting for the reply.
                    if result.as_ref().is_ok_and(|&count| count > 0) { pcm_pending.store(true, Ordering::Release); }
                    result
                })
            };
            let reply = channel.request_plist_while("SETUP", audio_uri, &body, setup_timeout, Some(&mark_allocation)).await
                .map_err(|error| error.to_string());
            (reply, pcm_pending.load(Ordering::Acquire))
        } else if let Some(admit) = check {
            // Also fence the capability retry after a 400/451/461. Only a request
            // that actually reached the wire can require a subsequent TEARDOWN.
            let written = std::sync::atomic::AtomicBool::new(false);
            let guarded = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
                let result = admit(write);
                if matches!(result, Some(Ok(n)) if n > 0) { written.store(true, Ordering::Release); }
                result
            };
            let reply = channel.request_plist_while("SETUP", audio_uri, &body, setup_timeout, Some(&guarded)).await
                .map_err(|error| error.to_string());
            (reply, written.load(Ordering::Acquire))
        } else {
            let (signal, mut written) = tokio::sync::oneshot::channel();
            let reply = channel.request_with_write_signal("SETUP", audio_uri, &body, "application/x-apple-binary-plist",
                &[], setup_timeout, Some(signal)).await;
            (reply, written.try_recv().is_ok())
        };
        if pcm && reply.as_ref().is_ok_and(|reply| !matches!(reply.status(), 200 | 500..=599)) {
            // An explicit rejection did not allocate the stream. A capability retry starts fresh.
            pcm_pending.store(false, Ordering::Release);
        }
        match reply {
            Ok(reply) if high_accuracy && matches!(reply.status(), 400 | 451 | 461) => {
                emit_log(&format!("AUDIO-RTCP: type={} timestamp capability rejected status={}; retrying with the same local control port", codec.stream_type(), reply.status()));
                high_accuracy = false;
            }
            Ok(reply) if pcm && offer_port.is_some() && matches!(reply.status(), 400 | 451 | 461) => {
                emit_log(&format!("AUDIO-RTCP: type=100 controlPort SETUP rejected status={}; retrying PCM without a local port", reply.status()));
                offer_port = None;
                local_control = None;
                high_accuracy = false;
            }
            Ok(reply) => break reply,
            Err(error) => {
                emit_log(&format!("AIRPLAY: 音频 SETUP 失败 - {error}"));
                if written { channel.media_allocations.lock().observe(codec.stream_type(), conn_id, None, live); }
                return if written { Err(RealtimeSetupError::PossiblyAllocated(conn_id)) }
                    else { Err(RealtimeSetupError::Unavailable) };
            }
        }
    };
    if resp.status() != 200 {
        emit_log(&format!("AIRPLAY: 音频流被拒 [{}]", resp.first_line));
        if (pcm || check.is_some()) && (500..600).contains(&resp.status()) {
            channel.media_allocations.lock().observe(codec.stream_type(), conn_id, None, live);
            return Err(RealtimeSetupError::PossiblyAllocated(conn_id));
        }
        return Err(RealtimeSetupError::Rejected(resp.status()));
    }
    let root = bplist::parse_rtsp(&resp.body);
    let selected = root.as_ref().ok().map(|root|
        crate::screen_session::setup_stream::select_audio(root, codec.stream_type(), conn_id, desktop));
    let reported = selected.as_ref().and_then(|stream| stream.as_ref().ok())
        .and_then(|stream| stream.get("streamConnectionID")).and_then(Value::as_int);
    let allocation_error = match reported {
        Some(reported) if replacing && reported > 0 && reported != conn_id =>
            RealtimeSetupError::UnexpectedStreamId { offered: conn_id, reported },
        _ => RealtimeSetupError::PossiblyAllocated(conn_id),
    };
    let ack = crate::resource_trace::validate_ack("AUDIO_SETUP", &resp);
    let accepted = selected.as_ref().and_then(|stream| stream.as_ref().ok()).copied().filter(|_| ack.is_ok());
    channel.media_allocations.lock().observe(codec.stream_type(), conn_id, accepted, live);
    if let Err(error) = ack {
        emit_log(&format!("AUDIO: {error}"));
        return Err(allocation_error);
    }
    let result = async {
        let stream = match selected? {
            Ok(stream) => stream,
            Err(error) => { emit_log(&format!("AUDIO: {error}")); return None; }
        };
        if let Err(error) = validate_media_echo(stream, conn_id, codec) {
            emit_log(&format!("AUDIO: type{} {codec:?} SETUP {error} offered={conn_id} reported={reported:?} replacing={replacing}", codec.stream_type()));
            return None;
        }
        let data_port = port_of(stream.get("dataPort"));
        let control_port = port_of(stream.get("controlPort"));
        if data_port == 0 {
            emit_log("AIRPLAY: 音频流未返回 dataPort");
            return None;
        }
        if !replacing { channel.udp_media.set(codec.stream_type(), true); }
        let key = match shared {
            Some(s) => stream_key(s, conn_id as u64),
            None => {
                emit_log("AIRPLAY: 未配对会话无法派生音频密钥，跳过音频");
                return None;
            }
        };
        let udp = factory.open_udp(&p.car_ip, data_port)?;
        if matches!(codec, AudioCodec::Pcm | AudioCodec::Pcm441) {
            let actual = socket2::SockRef::from(&udp).send_buffer_size()
                .map_or_else(|error| format!("NA error={error}"), |bytes| bytes.to_string());
            emit_log(&format!("AUDIO-UDP-SNDBUF: RTSP#{} type=100 streamConnectionID={conn_id} dataPort={data_port} soSndbufBytes={actual}", channel.trace_id()));
        }
        let mut listening = None;
        let sync = if let Some(socket) = local_control {
            match udp.peer_addr() {
                Ok(peer) if control_port == 0 => {
                    emit_log(&format!("AUDIO-RTCP: RTSP#{} type={} streamConnectionID={conn_id} advertisedControlPort={offer_port:?} peer returned no controlPort", channel.trace_id(), codec.stream_type()));
                    listening = Some((socket, peer.ip()));
                    None
                }
                Ok(mut peer) => {
                    // Preserve the resolved address family and any IPv6 scope from the data socket.
                    peer.set_port(control_port);
                    match socket.connect(peer).await {
                        Ok(()) => Some(socket),
                        Err(error) => {
                            emit_log(&format!("AUDIO-RTCP: RTSP#{} type={} streamConnectionID={conn_id} advertisedControlPort={offer_port:?} peerControlPort={control_port} connect failed: {error}", channel.trace_id(), codec.stream_type()));
                            listening = Some((socket, peer.ip()));
                            None
                        }
                    }
                }
                Err(error) => {
                    emit_log(&format!("AUDIO-RTCP: RTSP#{} streamConnectionID={conn_id} missing data socket peer: {error}", channel.trace_id()));
                    None
                }
            }
        } else if control_port != 0 {
            factory.open_udp(&p.car_ip, control_port)
        } else {
            None
        };
        crate::traffic_qos::configure_audio(&udp, "media_rtp", false, channel.trace_id(), conn_id);
        if let Some(socket) = sync.as_ref().or_else(|| listening.as_ref().map(|(socket, _)| socket)) {
            crate::traffic_qos::configure_audio(socket, "media_rtcp", false, channel.trace_id(), conn_id);
        }
        let mut out = match encoder { Some(encoder) => AudioOut::new_aac(udp, sync, key, encoder), None => AudioOut::new_pcm(udp, sync, key, codec.rate()) };
        if let Err(error) = out.offload_aac(&channel.buffered_ownership) {
            emit_log(&format!("AUDIO: AAC worker unavailable: {error}"));
            return None;
        }
        if codec.stream_type() == 102 && supports_realtime_media_rebuild(p, info, desktop) {
            out.track_port_refusals();
        }
        out.observe_main_stream(channel.trace_id(), conn_id, control_port, resp.received_at, &channel.buffered_ownership, listening);
        if p.is_wireless_box() { out.trace_box_sync(); }
        out.enable_media_diagnostics(p.request_receiver_stats);
        out.high_accuracy_timestamps = high_accuracy;
        trace_main_setup(channel.trace_id(), codec, latency, true, control_port != 0, high_accuracy);
        if (p.head_unit_profile == "gm_cadillac" || p.corsair_audio.is_some()) && !desktop && out.uses_realtime_pcm() {
            out.enable_sent_pcm_levels();
        }
        out.scheduled_main_clock = p.head_unit_profile == "bmw_id85";
        out.realtime_flush_enabled = out.scheduled_main_clock && !p.desktop_receiver &&
            p.request_receiver_stats && codec.stream_type() == 102;
        if !desktop && ((p.head_unit_profile == "bmw_id6" && crate::nbt::matches(info))
            || p.head_unit_profile == "bmw_id85") {
            out.enable_nbt_media_resume();
        }
        if p.head_unit_profile == "bmw_id9" {
            out.observe_id9_resume(channel.audio_unborrow_generation.clone());
        }
        emit_log(&format!(
            "AIRPLAY: ✓ 音频流就绪 data={data_port} control={control_port}（{codec:?} {}Hz/SPF{}） RTSP#{} preference={} type={}",
            codec.rate(), codec.spf(), channel.trace_id(), p.audio_codec, codec.stream_type()
        ));
        Some(out)
    }.await;
    let output = result.ok_or(allocation_error)?;
    if pcm { pcm_pending.store(false, Ordering::Release); }
    Ok(output)
}

// ---------------------------------------------------------------- 心跳

/// 三条心跳里的前两条（屏幕 keepAlive 帧在视频 pump 里按 1s 节流）：
///  - UDP keepAlive：首包立即，默认每 5s；指定实车档案仅在媒体空闲时每 10s 续发。
///  - RTSP /feedback：1s 空体 POST（车机 ~3s 看门狗）
pub struct KeepaliveTasks(Vec<tokio::task::JoinHandle<()>>, Option<crate::wifi_iap2::WifiIap2>, Option<TimingServer>);

impl KeepaliveTasks {
    pub(crate) async fn drain_iap2_until(&mut self, deadline: tokio::time::Instant) {
        if let Some(iap) = self.1.as_mut() { iap.drain_until(deadline).await; }
    }
}

impl Drop for KeepaliveTasks {
    fn drop(&mut self) {
        for task in &self.0 { task.abort(); }
    }
}

fn spawn_keepalive_loops(
    channel: Arc<RtspChannel>,
    factory: Arc<dyn SocketProvider>,
    keep_alive_port: u16,
    car_ip: String,
    stop: Arc<Notify>,
    wifi_iap_id: Option<u64>,
    idle_only: bool,
    pipeline: Arc<Mutex<crate::pipeline::Pipeline>>,
    trace_buffered_recovery: bool,
) -> KeepaliveTasks {
    let mut tasks = Vec::new();
    if keep_alive_port != 0 {
        let media = idle_only.then(|| channel.udp_media.subscribe());
        tasks.push(crate::callback_context::spawn(crate::udp_keepalive::run(factory, car_ip, keep_alive_port, stop.clone(),
            wifi_iap_id.unwrap_or_default(), media)));
    } else {
        emit_log(&format!("AIRPLAY: keepAlive UDP 跳过 session={} port=0 reason=no_receiver_port",
            wifi_iap_id.unwrap_or_default()));
    }

    tasks.push(crate::callback_context::spawn(async move {
        let teardown = channel.wait_for_peer_teardown();
        tokio::pin!(teardown);
        let cause = tokio::select! {
            biased;
            _ = stop.notified() => return,
            cause = &mut teardown => cause,
            failure = run_feedback(&channel, wifi_iap_id, &pipeline, trace_buffered_recovery) => {
                if channel.peer_teardown_pending() {
                    tokio::select! {
                        _ = stop.notified() => return,
                        cause = &mut teardown => cause,
                    }
                } else {
                    if matches!(failure, RtspEndCause::FeedbackFailed) { channel.record_feedback_failure(); }
                    failure
                }
            }
        };
        if let Some(id) = wifi_iap_id { emit_rtsp_end(&channel, id, cause); }
    }));
    KeepaliveTasks(tasks, None, None)
}

pub(crate) async fn run_feedback(
    channel: &RtspChannel,
    wifi_iap_id: Option<u64>,
    pipeline: &Arc<Mutex<crate::pipeline::Pipeline>>,
    trace_buffered_recovery: bool,
) -> RtspEndCause {
    let mut first_reply = true;
    let mut previous_failure = None;
    let mut audio_trace = crate::audio_diagnostics::FeedbackTrace::new(trace_buffered_recovery);
    let mut video_trace = crate::video_feedback::FeedbackTrace::default();
    let (nav_probe_tx, mut nav_probe_rx) = tokio::sync::mpsc::channel(crate::nav_recovery_diagnostics::FEEDBACK_QUEUE);
    let _ = channel.nav_recovery_feedback.set(nav_probe_tx);
    let mut nav_probes = Vec::new();
    let audio_ownership = channel.buffered_ownership.subscribe();
    let audio_snapshot = || {
        let ownership = *audio_ownership.borrow();
        let p = pipeline.lock();
        let snapshot = p.main_audio_feedback.as_ref()
            .filter(|source| source.target.rtsp == channel.trace_id())
            .and_then(|source| {
                if trace_buffered_recovery && source.target.stream_type == 103 {
                    Some(source.snapshot_buffered_recovery(ownership))
                } else {
                    ownership.owned.then(|| source.snapshot(ownership.losses))
                }
            });
        let snapshot = snapshot.map(|mut sample| { sample.screen_owned = p.screen_owned; sample });
        drop(p);
        let current = audio_ownership.borrow();
        snapshot.filter(|_| current.owned == ownership.owned && current.losses == ownership.losses)
    };
    loop {
        tokio::time::sleep(Duration::from_secs(1)).await;
        let rtsp = channel.trace_id();
        let (target, instrument) = {
            let p = pipeline.lock();
            (crate::video_feedback::FeedbackTarget::current(&p, rtsp), p.instrument_video.clone())
        };
        let audio_before_queue = audio_snapshot();
        // Bind events before requesting feedback so a reply already in flight cannot be attributed to a later RTP write.
        for _ in 0..crate::nav_recovery_diagnostics::FEEDBACK_QUEUE {
            let Ok(event) = nav_probe_rx.try_recv() else { break; };
            nav_probes.push((event, 1));
        }
        // Never hand a response already in flight to a later call, even on the same channel.
        let mute = channel.call_mute.snapshot().map(|target| (target, crate::call_audio::receipt_clock()));
        let feedback_link = wifi_iap_id.and_then(crate::wifi_iap2::PairingLink::capture);
        let reply = channel.request_feedback(previous_failure).await;
        if let Some(link) = feedback_link {
            link.observe_feedback(reply.as_ref().is_ok_and(|r| r.status() == 200));
        }
        if let Some((mute, requested)) = mute.and_then(|(target, at)| channel.call_mute.current(&target).map(|m| (m, at))) {
            let body = reply.as_ref().ok().filter(|r| r.status() == 200 && r.cseq().is_some())
                .map(|r| r.body.as_slice());
            crate::call_mute::CallMute::observe(&mute, requested, body);
        }
        nav_probes.retain_mut(|(event, poll)| {
            event.log_feedback(rtsp, *poll, &reply);
            *poll += 1;
            *poll <= 2
        });
        match reply {
            Ok(reply) if reply.status() == 200 => {
                audio_trace.set_observation_snapshots(audio_before_queue, audio_snapshot());
                if let Some(line) = audio_trace.observe(rtsp, reply.cseq(), &reply.body) { channel.log_idc23(line); }
                if let Some(cseq) = reply.cseq() {
                    let now_ms = crate::timing::monotonic_nanos() / 1_000_000;
                    if let Some(line) = target.and_then(|t| video_trace.observe(pipeline, &t, rtsp, cseq, &reply.body, now_ms)) {
                        crate::media_log::offer(line);
                    }
                    if let Some(line) = video_trace.instrument(pipeline, &instrument, rtsp, cseq, &reply.body, now_ms) {
                        crate::media_log::offer(line);
                    }
                }
                if previous_failure.take().is_some() {
                    channel.log_idc23(format!("AIRPLAY: feedback 应答恢复 status=200 CSeq={:?}", reply.cseq()));
                }
                if first_reply {
                    channel.log_idc23(format!("AIRPLAY: feedback 首次成功应答 status=200 CSeq={:?}", reply.cseq()));
                    first_reply = false;
                }
            }
            Ok(reply) => {
                let retry = previous_failure.is_none() && !channel.is_closed();
                channel.log_idc23(format!("AIRPLAY: feedback rejected status={} CSeq={:?} retry={retry}", reply.status(), reply.cseq()));
                let empty_server_error = reply.is_empty_server_error();
                if !retry {
                    if empty_server_error && previous_failure == Some(FeedbackFailure::EmptyServerError) {
                        nav_probe_rx.close();
                        // The receiver answered both requests, but cannot provide feedback in this session.
                        channel.log_idc23(format!("AIRPLAY: feedback polling disabled after two empty 500 responses RTSP#{rtsp}; monitoring control transport"));
                        channel.wait_for_control_close().await;
                        return RtspEndCause::ControlClosed;
                    }
                    return RtspEndCause::FeedbackFailed;
                }
                previous_failure = Some(if empty_server_error { FeedbackFailure::EmptyServerError }
                    else { FeedbackFailure::Rejected });
            }
            Err(crate::rtsp::RequestError::ReplyTimeout(detail)) if previous_failure.is_none() && !channel.is_closed() => {
                previous_failure = Some(FeedbackFailure::Timeout);
                channel.log_idc23(format!("AIRPLAY: feedback 首次应答超时，下个周期使用新 CSeq 再发：{detail}"));
            }
            Err(error) => {
                channel.log_idc23(format!("AIRPLAY: feedback stopped: {error}"));
                return RtspEndCause::FeedbackFailed;
            }
        }
    }
}

fn emit_rtsp_end(control: &RtspChannel, id: u64, fallback: RtspEndCause) {
    if crate::wifi_iap2::take_rtsp_end(id) {
        crate::wifi_iap2::mark_ready(id, false);
        emit_state("ended", control.end_detail(fallback));
    }
}

// ---------------------------------------------------------------- 事件通道分发

fn stage_receiver_audio_return(
    message: &mut crate::rtsp::RtspMessage, modes: &crate::modes::Modes, reply: &crate::modes::ModeReply,
) {
    if !reply.audio_returned { return; }
    message.main_audio_return = Some(crate::rtsp::ReceiverAudioReturn {
        epoch: modes.call_audio_epochs().1,
        // Untake acknowledges a free resource. Unborrow returns it directly to its owner.
        requires_claim: reply.audio_requires_claim,
    });
}

fn spawn_event_dispatcher(
    mut inbound: tokio::sync::mpsc::UnboundedReceiver<crate::rtsp::RtspMessage>,
    mut control_ui: mpsc::UnboundedReceiver<crate::rtsp::RtspMessage>,
    apply_receiver_modes: crate::rtsp::CommandReply,
    control: Arc<RtspChannel>,
    pipeline: Arc<Mutex<crate::pipeline::Pipeline>>,
    cluster: crate::cluster_screen::Commands,
    wifi_iap_id: u64,
    modes: Arc<Mutex<crate::modes::Modes>>,
    screen_lifecycle: Option<Arc<crate::screen_session::ScreenSession>>,
    touch_tx: mpsc::UnboundedSender<TouchInput>,
    key_tx: mpsc::UnboundedSender<crate::media_key::QueuedKey>,
    local_phone: bool,
    mut consumer_hid: crate::consumer_hid::ConsumerHid,
    mut limited_ui: crate::receiver_ui::LimitedUi,
    carlife_theme: Option<Arc<crate::carlife::theme::ThemeLink>>,
    main_uuid: Option<String>,
    display_size: (u32, u32),
    touch_surface: TouchSurface,
    target_size: Arc<Mutex<(u32, u32)>>,
    stop: Arc<Notify>,
) -> tokio::task::JoinHandle<()> {
    let mode_feedback = spawn_mode_feedback(control.clone(), stop.clone(), modes.clone(), screen_lifecycle.clone());
    crate::callback_context::spawn(async move {
        // Dropping the event dispatcher (EOF, stop, or negotiation rollback) cancels
        // any pending main-screen recovery along with the mode feedback worker.
        let mut transport_worker = tokio::task::JoinSet::new();
        if let Some(session) = screen_lifecycle.clone() {
            let modes = modes.clone();
            transport_worker.spawn(crate::callback_context::inherit(async move {
                session.monitor_transport_failures(&modes).await;
            }));
        }
        let mut bad_commands = 0usize;
        let mut contact = TouchContact::Idle;
        let mut multi_touch = TouchContacts::new(touch_tx.clone());
        let mut touch_grant = modes.lock().screen_grant_generation();
        let mut seen_commands: Vec<String> = Vec::new();
        let mut box_first_hid = screen_lifecycle.as_ref().is_some_and(|s| s.params.is_wireless_box());
        let mut hid_reports: u64 = 0;
        let mut touch_logged: u32 = 0;
        let mut last_touch_trace = None;
        let mut last_mapped_grant = None;
        let mut other_lines: u64 = 0;
        let mut control_ui_open = true;
        let mut main_appearance = crate::receiver_ui::AppearanceOrder::default();
        let mut legacy_night_at = None;
        let mut vehicle = crate::receiver_ui::VehicleUpdates::default();
        loop {
            let (mut msg, from_control) = tokio::select! {
                _ = stop.notified() => return,
                m = control_ui.recv(), if control_ui_open => match m {
                    Some(m) if control.session_is_live() => (m, true),
                    Some(_) => continue,
                    None => { control_ui_open = false; continue; }
                },
                m = inbound.recv() => match m {
                    Some(m) if control.session_is_live() => (m, false),
                    Some(_) => continue,
                    None => {
                        if !control.peer_teardown_pending() {
                            emit_rtsp_end(&control, wifi_iap_id, RtspEndCause::EventClosed);
                        }
                        return;
                    },
                },
            };
            if !msg.first_line.contains("/command") {
                // 事件通道上除了 /command 还会有别的东西（RTSP 应答、心跳等）。
                // 以前这里静默 continue，导致「触控一点都没有」时完全无法判断
                // 是对方没发、还是报文格式和预期不同（现场 2026-10-23 23:20：
                // WinPlay 侧已确认发出触摸，我们这边却一条 EVENT 都没有）。
                other_lines += 1;
                if other_lines <= 5 {
                    emit_log(&format!(
                        "EVENT: 非 /command 报文（第 {other_lines} 条）first_line={:?} body={}B",
                        msg.first_line,
                        msg.body.len()
                    ));
                }
                continue;
            }
            let command = match bplist::parse_rtsp(&msg.body) {
                Ok(v) => v,
                Err(_) => {
                    bad_commands += 1;
                    if bad_commands <= 3 {
                        emit_log(&format!(
                            "EVENT: /command plist 解析失败 {}B（累计 {bad_commands}）",
                            msg.body.len()
                        ));
                    }
                    continue;
                }
            };
            let cmd_type = command.get("type").and_then(Value::as_str).unwrap_or("");
            // The event reader applies requestUI when answering. The control reader already
            // sent its empty ACK, so apply the same screen arbitration once before dispatch.
            if from_control && cmd_type == "requestUI" { apply_receiver_modes(&mut msg); }
            sync_touch_grant(&modes.lock(), &mut touch_grant, &mut contact, &mut multi_touch, &touch_tx);
            // 事件通道是「车机 → 手机」的唯一通道（触摸/HID/命令）。它是否在工作，
            // 现场只能靠日志判断，所以每类命令第一次出现时记一行（之后不刷屏）。
            if !seen_commands.iter().any(|c| c == cmd_type) {
                if seen_commands.len() < 32 {
                    seen_commands.push(cmd_type.to_string());
                }
                    let source = if from_control { "control" } else { "event" };
                    let line = format!("EVENT: 车机命令 type={cmd_type}（首次）source={source}");
                    if matches!(cmd_type, "hidSendReport" | "requestSiri") {
                        crate::emit_hid_log(&line);
                    } else {
                        emit_log(&line);
                    }
            }
            if cluster.dispatch(cmd_type, &command, msg.received_at) { continue; }
            match cmd_type {
                "requestSiri" => {
                    let action = crate::voice_key::siri_action(&command);
                    crate::emit_hid_log(&format!("VOICE-KEY: requestSiri action={action:?}"));
                    if let Some(key)=action.and_then(crate::voice_key::message) {let _=key_tx.send(crate::media_key::QueuedKey::from(key).at(msg.received_at));}
                }
                "iAPSendMessage" => {}, // Routed at RTSP enqueue on both sockets.
                "updateVehicleInformation" => {
                    if let Some(payload) = vehicle.update(&command, msg.received_at) {
                        crate::emit_receiver_ui(cmd_type, payload);
                    }
                }
                "setLimitedUI" => {
                    if let Some(payload) = limited_ui.update_at(&command, msg.received_at) {
                        crate::emit_receiver_ui(cmd_type, payload);
                    } else {
                        emit_log("RECEIVER-UI: ignored stale or malformed setLimitedUI");
                    }
                }
                "accessoryAcquireFocus" => {
                    if crate::receiver_ui::main_target(&command, main_uuid.as_deref()) {
                        if let Some(focus) = control.focus_transfer.get() {
                            focus.update(false, modes.lock().screen_grant_generation(), msg.received_at);
                        }
                    }
                }
                "accessoryGiveFocus" => {
                    if crate::receiver_ui::main_target(&command, main_uuid.as_deref()) && modes.lock().screen_owned() {
                        if let Some(payload) = crate::receiver_ui::focus(&command, display_size) {
                            if let Some(focus) = control.focus_transfer.get() {
                                if !focus.update(true, modes.lock().screen_grant_generation(), msg.received_at) { continue; }
                            }
                            crate::emit_receiver_ui(cmd_type, payload);
                        } else {
                            emit_log("RECEIVER-UI: ignored invalid focus rectangle or heading");
                        }
                    }
                }
                kind if crate::rtsp::is_box_observation_command(kind) => {
                    // Match the box's observation-only branches. In particular stopUI
                    // is not a request to tear down video/Wi-Fi or change resource ownership.
                }
                "changeModes" => {
                    // The event reader dispatches the return only after writing its business ACK.
                    if let Some(token) = msg.screen_reset.as_ref() {
                        if screen_lifecycle.as_ref().is_none_or(|s| s.params.ccnc_startup() || s.params.is_zhiduojing_aibox()) {
                            crate::screen::request_return_sync(&pipeline, control.trace_id(), "screen_return", Some(token));
                        } else if modes.lock().m2pro_return.is_some() &&
                            !crate::screen::request_return_sync(&pipeline, control.trace_id(), "forceKeyFrame", Some(token)) {
                            crate::emit_local_keyframe();
                        }
                    }
                    if let Some(release) = msg.main_audio_return {
                        if release.requires_claim {
                            mode_feedback.schedule(ModeFeedback::ReclaimAudio(release.epoch));
                            continue;
                        }
                        control.confirm_receiver_audio_return(&modes, release.epoch);
                    }
                    mode_feedback.schedule(ModeFeedback::Snapshot(msg.received_at));
                }
                "modesChanged" => {
                    if let Some(token) = msg.screen_reset.as_ref() {
                        if screen_lifecycle.as_ref().is_none_or(|s| s.params.ccnc_startup()) {
                            crate::screen::request_return_sync(&pipeline, control.trace_id(), "screen_return", Some(token));
                        }
                    }
                    if let Some(release) = msg.main_audio_return {
                        control.confirm_receiver_audio_return(&modes, release.epoch);
                    }
                    if screen_lifecycle.as_ref().is_some_and(|s| s.params.ccnc_startup()) {
                        mode_feedback.schedule(ModeFeedback::ReceiverModesChanged(msg.received_at));
                    }
                }
                "audioZcdStatusChanged" | "startAudioLatencyMeasurement" |
                "stopAudioLatencyMeasurement" | "SetRouteChangeState" | "speakerIdentification" => {}
                "requestUI" => {
                    log_ui_command(&command);
                    if !crate::receiver_ui::main_target(&command, main_uuid.as_deref()) { continue; }
                    let (owned, lincoln, promoted) = {
                        let m = modes.lock();
                        (m.screen_owned(), m.lincoln, m.screen_owned() && m.m2pro_transport())
                    };
                    if owned {
                        if let Some(url) = crate::receiver_ui::destination(&command) {
                            crate::emit_receiver_ui(cmd_type, serde_json::json!({"url": url}));
                            if url == "mobilephone:" && !local_phone {
                                if let Some(guard) = crate::prepare_carwith_dialer() {
                                    let mut key = crate::media_key::QueuedKey::from(
                                        crate::consumer_hid::CARWITH_PHONE_HOOK).at(msg.received_at);
                                    key.dialer_guard = Some(guard);
                                    let _ = key_tx.send(key);
                                } else {
                                    crate::emit_hid_log("PHONE-KEY: requestUI skipped (busy or idle unconfirmed)");
                                }
                            }
                        }
                    }
                    mode_feedback.schedule(ModeFeedback::RequestUi(msg.received_at));
                    // Installation requests its own live IDR. A request received
                    // while parked must not provoke a RESET on the old socket.
                    if msg.screen_reset.is_none() && screen_lifecycle.as_ref().is_some_and(|s|
                        s.params.is_zhiduojing_aibox() || s.params.ccnc_startup() && modes.lock().ccnc_return().is_some()) {
                        continue;
                    }
                    if crate::screen::observe_request_ui(&pipeline, control.trace_id(), lincoln, promoted, msg.screen_reset.as_ref()) {
                        crate::emit_force_keyframe();
                    }
                }
                "changeUIContext" => {
                    // The event transport acknowledges this request. Observe context without
                    // inventing resource transfers or treating an arbitrary URL as an intent.
                    log_ui_command(&command);
                    if screen_lifecycle.as_ref().is_some_and(|s| SessionOptions::is_mgu(&s.params))
                        && crate::receiver_ui::destination(&command) == Some("mobilephone:")
                        && crate::receiver_ui::main_target(&command, main_uuid.as_deref()) {
                        // The mode handler may already have applied a subsequent transfer. This
                        // is a snapshot at dispatch, not evidence of a call or a screen grant.
                        let (phone, snapshot) = {
                            let m = modes.lock();
                            (m.phone_entity(), m.diagnostics())
                        };
                        emit_log(&format!("BMW-HANDOFF: RTSP#{} WIFI-IAP#{wifi_iap_id} context=mobilephone action=observe dispatch_age_ms={} phone_entity={phone} {snapshot} wifi_phase={} {}",
                            control.trace_id(), msg.received_at.elapsed().as_millis(),
                            crate::wifi_iap2::phase(wifi_iap_id), crate::wifi_iap2::ingress_summary(wifi_iap_id)));
                    }
                }
                "hidSendReport" => {
                    // 两种布局都要认：
                    //  - 苹果/真车常见：{ params: { report: <data> } }
                    //  - WinPlay：      { type, uuid, hidReport: <data> }（顶层）
                    // 只认前者会表现成「收到了 hidSendReport 但没有 HID 报告」，
                    // 触摸静默失效（现场 2026-10-23 23:33 定位）。
                    let report = command
                        .get("hidReport")
                        .and_then(Value::as_bytes)
                        .or_else(|| {
                            command
                                .get("params")
                                .and_then(|p| p.get("report"))
                                .and_then(Value::as_bytes)
                        });
                    if let Some(report) = report {
                        let uuid = command.get("uuid").or_else(||command.get("params").and_then(|p|p.get("uuid")));
                        if box_first_hid && !from_control && !report.is_empty() {
                            box_first_hid = false;
                            emit_log(&format!("WIRELESS-BOX: control=RTSP#{} first HID carrier=event uuid={uuid:?} bytes={}", control.trace_id(), report.len()));
                        }
                        hid_reports += 1;
                        if hid_reports <= 3 || hid_reports % 20 == 0 {
                            crate::emit_hid_log(&format!(
                                "EVENT: HID 报告 #{hid_reports} device={uuid:?} {}B",
                                report.len()
                            ));
                        }
                        if let Some(keys) = consumer_hid.report_with_pad_grant(uuid, report, || {
                            let stamp = msg.hid_screen_grant?;
                            let state = modes.lock();
                            (state.can_restore_screen(stamp.ownership) &&
                                pipeline.lock().screen_config_generation == stamp.configuration)
                                .then_some((stamp.ownership, stamp.configuration))
                        }) {
                            for usage in keys {
                                crate::emit_hid_log(&format!("HID-KEY: device={uuid:?} input=0x{usage:x} pressed={}",usage!=crate::voice_key::HID_UP));
                                let key = crate::media_key::QueuedKey::receive(usage, local_phone, crate::prepare_media_key)
                                    .with_phone_target(|key| crate::prepare_bmw_phone_key(key, msg.received_at));
                                let _ = key_tx.send(key.at(msg.received_at));
                            }
                            continue;
                        }
                        let at = crate::timing::monotonic_nanos() / 1_000_000;
                        let touch_trace = last_touch_trace.is_none_or(|last| at.saturating_sub(last) >= 1000).then_some(at);
                        let before = touch_logged;
                        let decoded = consumer_hid.multi_touch_samples(uuid, report, display_size);
                        let state = modes.lock();
                        let owned = sync_touch_grant(&state, &mut touch_grant, &mut contact, &mut multi_touch, &touch_tx);
                        // A delayed report still carries physical press/release state, but it
                        // cannot dispatch coordinates after ownership was taken and returned.
                        let received = msg.hid_screen_grant.filter(|stamp| owned && stamp.ownership == touch_grant);
                        let owned = received.is_some();
                        let grant = received.map(|stamp| touch_surface.bind_grant(
                            TouchGrant::new(&modes, stamp.ownership), stamp.configuration));
                        match decoded {
                            Ok(Some(report)) if matches!(contact, TouchContact::Idle) => {
                                let current = owned.then(|| touch_surface.mapping(display_size, *target_size.lock())).flatten();
                                let mapping = current.filter(|mapping| grant.as_ref().is_none_or(|grant| grant.matches_mapping(*mapping)));
                                if current.is_some() && mapping.is_none() && multi_touch.mapping == current { continue; }
                                if multi_touch.source.is_none() {
                                    multi_touch.grant = grant.filter(|_| mapping.is_some());
                                }
                                let mapped = multi_touch.update(report, mapping, mapping.is_some_and(|m| m.exclude_dead_space));
                                touch_logged = touch_logged.wrapping_add(mapped);
                            }
                            Ok(None) if multi_touch.source.is_none() => {
                                let Some(sample) = consumer_hid.touch_sample(uuid, report, display_size) else {
                                    if consumer_hid.reject_outback_touch_without_range(uuid, report) {
                                        contact.cancel(&touch_tx);
                                    }
                                    continue;
                                };
                                handle_touch_sample(
                                    sample, &touch_tx, display_size, &touch_surface, &target_size,
                                    &mut contact, &mut touch_logged, owned, grant,
                                );
                            }
                            _ => continue,
                        }
                        drop(state);
                        // Only a successfully mapped report from this grant proves that
                        // touch returned. HID buttons and late gestures are not evidence.
                        let mapped = touch_logged != before;
                        let first_mapped = mapped && owned && last_mapped_grant != Some(touch_grant);
                        if first_mapped {
                            last_mapped_grant = Some(touch_grant);
                            if let Some(session) = &screen_lifecycle {
                                session.observe_mapped_touch(touch_grant);
                            }
                        }
                        if first_mapped || touch_trace.is_some() {
                            last_touch_trace = Some(at);
                            crate::emit_hid_log(&format!("MEDIA-TIMELINE: {at} hid_touch_in RTSP#{} bytes={} mapped={mapped} screenGrant={touch_grant} firstMapped={first_mapped} current={owned}",
                                control.trace_id(), report.len()));
                        }
                    }
                }
                "uiAppearanceUpdate" | "mapAppearanceUpdate" => {
                    if let Some((uuid, map, dark)) = crate::receiver_ui::appearance(&command) {
                        if main_uuid.as_ref().is_some_and(|main| crate::receiver_ui::same_uuid(main, &uuid)) {
                            if main_appearance.accept(map, msg.received_at) {
                                if !map {
                                    if let Some(theme) = &carlife_theme { theme.ui(dark); }
                                }
                                crate::emit_receiver_ui(cmd_type, serde_json::json!({"night": dark}));
                            }
                        } else {
                            control.cluster_ingress().appearance(&uuid, map, dark, msg.received_at);
                        }
                    }
                }
                "setNightMode" => {
                    // 车机日夜信号：宝马/CarPlay 接收端会随大灯/中控日夜模式下发。
                    if let Some(night) = crate::receiver_ui::night_command(&command) {
                        if !crate::receiver_ui::accept_timestamp(&mut legacy_night_at, msg.received_at) { continue; }
                        emit_log(&format!("EVENT: 车机日夜模式 nightMode={night}"));
                        if let Some(theme) = &carlife_theme { theme.legacy(night); }
                        control.cluster_ingress().set_legacy_night(night);
                        crate::emit_night_mode(night);
                    } else {
                        emit_log("EVENT: setNightMode 未解析出 nightMode 字段");
                    }
                }
                "forceKeyFrame" => {
                    if !crate::receiver_ui::main_target(&command, main_uuid.as_deref()) {
                        emit_log("EVENT: ignored forceKeyFrame for an unknown display");
                        continue;
                    }
                    if let Some(session) = &screen_lifecycle {
                        if session.params.is_zhiduojing_aibox() && msg.screen_reset.is_none() { continue; }
                        if session.params.ccnc_startup() && modes.lock().ccnc_return().is_some() { continue; }
                        if session.on_main_keyframe_request(&modes, msg.received_at) { continue; }
                    }
                    emit_log("EVENT: 车机请求关键帧 forceKeyFrame → requestSyncFrame");
                    if !crate::screen::request_return_sync(&pipeline, control.trace_id(), "forceKeyFrame", msg.screen_reset.as_ref()) {
                        crate::screen::observe_receiver_keyframe_request(&pipeline, control.trace_id(), "forceKeyFrame");
                        crate::emit_force_keyframe();
                    }
                }
                "hidSetInputMode" | "ping" | "fps" => {}
                other => {
                    bad_commands += 1;
                    if bad_commands <= 8 {
                        emit_log(&format!("EVENT: 未处理的车机命令 type={other}"));
                    }
                }
            }
        }
    })
}

/// Dirty-state worker, like CatPlay's tx_queue: waiting for a mode response must never
/// stop event dispatch (Wi-Fi iAP2 certificate exchange, touch and forceKeyFrame).
/// A watch channel keeps only the latest snapshot while a previous response is pending.
#[derive(Clone, Copy)]
enum ModeFeedback {
    Snapshot(std::time::Instant),
    ReceiverModesChanged(std::time::Instant),
    RequestUi(std::time::Instant),
    ReclaimAudio(u64),
}

#[derive(Clone, Copy, Default)]
struct PendingModeFeedback {
    audio_return: Option<u64>,
    snapshot_at: Option<std::time::Instant>,
    request_ui_at: Option<std::time::Instant>,
    suppress_feedback: bool,
}

impl PendingModeFeedback {
    fn update(&mut self, feedback: ModeFeedback) {
        // A UI or app-state update must not supersede a main-audio claim.
        match feedback {
            ModeFeedback::RequestUi(at) => {
                self.request_ui_at = Some(at);
                self.suppress_feedback = false;
            }
            ModeFeedback::Snapshot(at) => {
                self.snapshot_at = Some(at);
                self.request_ui_at = None;
                self.suppress_feedback = false;
            }
            ModeFeedback::ReceiverModesChanged(at) => {
                self.snapshot_at = Some(at);
                self.request_ui_at = None;
                if self.audio_return.is_none() {
                    self.suppress_feedback = true;
                }
            }
            ModeFeedback::ReclaimAudio(epoch) => {
                *self = Self { audio_return: Some(epoch), ..Default::default() };
            }
        }
    }
}

struct AcceptedScreenReturn {
    grant: u64,
    at: std::time::Instant,
    declaration: Vec<u8>,
}

impl AcceptedScreenReturn {
    fn covers(&self, feedback: PendingModeFeedback, grant: Option<u64>, declaration: &[u8]) -> bool {
        // #346: the receiver follows Untake with requestUI within 32 ms. Use ingress
        // timestamps so a slow RTSP reply cannot widen this window or delay a fresh UI request.
        grant == Some(self.grant) && feedback.snapshot_at == Some(self.at)
            && feedback.request_ui_at.and_then(|at| at.checked_duration_since(self.at))
                .is_some_and(|gap| gap <= Duration::from_millis(100))
            && declaration == self.declaration
    }
}

struct ModeFeedbackWorker {
    tx:tokio::sync::watch::Sender<PendingModeFeedback>,
    task:tokio::task::JoinHandle<()>,
}
impl Drop for ModeFeedbackWorker {fn drop(&mut self) {self.task.abort();}}

impl ModeFeedbackWorker {
    fn schedule(&self, feedback: ModeFeedback) {
        self.tx.send_modify(|pending| pending.update(feedback));
    }
}

#[cfg(test)]
pub(crate) fn screen_feedback_for_test(session: Arc<crate::screen_session::ScreenSession>,
    modes: Arc<Mutex<crate::modes::Modes>>) -> impl Fn() {
    let worker = spawn_mode_feedback(session.control.clone(), Arc::new(Notify::new()), modes, Some(session));
    move || worker.schedule(ModeFeedback::Snapshot(std::time::Instant::now()))
}

// A video-only TEARDOWN or SETUP can take seconds to answer. Keep publishing
// live modes and confirming audio returns without starting a second video job.
async fn resume_ccnc_with_feedback(
    session: &crate::screen_session::ScreenSession, modes: &Arc<Mutex<crate::modes::Modes>>,
    grant: u64, rx: &mut watch::Receiver<PendingModeFeedback>,
) -> Result<Option<tokio::time::Instant>, String> {
    let (done, mut finished) = tokio::sync::oneshot::channel();
    let (result, ()) = tokio::join!(async {
        let result = session.resume_ccnc_return(modes, grant).await;
        let _ = done.send(());
        result
    }, async {
        loop {
            tokio::select! {
                biased;
                _ = &mut finished => break,
                changed = rx.changed() => if changed.is_err() { break; },
            }
            let feedback = *rx.borrow_and_update();
            let declaration = {
                let live = modes.lock();
                if live.ccnc_return().map(|v| v.0) != Some(grant) {
                    // A different grant needs full reconciliation, including its own timer.
                    rx.mark_changed();
                    break;
                }
                if feedback.suppress_feedback && feedback.audio_return.is_none() { continue; }
                live.declaration()
            };
            // Never cancel an in-flight write just because video completed.
            let reply = session.control.send_mode_feedback(modes, &declaration).await.and_then(|reply| {
                crate::resource_trace::validate_ack("HYUNDAI-CCNC SCREEN_MODES", &reply)?;
                Ok(reply)
            });
            match reply {
                Ok(reply) => {
                    if let Some(epoch) = feedback.audio_return.filter(|_|
                        crate::audio_resource::response_accepted(reply.status(), &reply.body)) {
                        session.control.confirm_receiver_audio_return(modes, epoch);
                    }
                }
                Err(error) => emit_log(&format!("HYUNDAI-CCNC: modes feedback during parking return failed: {error}")),
            }
        }
    });
    result
}

fn spawn_mode_feedback(
    control: Arc<RtspChannel>, stop: Arc<Notify>, modes: Arc<Mutex<crate::modes::Modes>>,
    screen_lifecycle: Option<Arc<crate::screen_session::ScreenSession>>,
) -> ModeFeedbackWorker {
    let (tx, mut rx) = tokio::sync::watch::channel(PendingModeFeedback::default());
    let task=crate::callback_context::spawn(async move {
        let mut accepted_return: Option<AcceptedScreenReturn> = None;
        // Keep the wait interruptible by ordinary feedback, especially an audio
        // return. Never park the resource mutex or an RTSP request on wheel speed.
        let mut parking: Option<(u64, tokio::time::Instant)> = None;
        loop {
            tokio::select! {
                _ = stop.notified() => return,
                changed = rx.changed() => if changed.is_err() { return; },
                _ = async { tokio::time::sleep_until(parking.unwrap().1).await }, if parking.is_some() => {
                    let (grant, due) = parking.take().unwrap();
                    let Some(session) = screen_lifecycle.as_ref() else { continue; };
                    let result = tokio::select! {
                        _ = stop.notified() => return,
                        result = resume_ccnc_with_feedback(session, &modes, grant, &mut rx) => result,
                    };
                    match result {
                        Ok(Some(recheck)) => {
                            if session.ccnc_resume_deadline(&modes) == Some((grant, due)) {
                                emit_log(&format!("HYUNDAI-CCNC: grant={grant} parking protection active; wait for R exit and D/N >=2.7m/s or P, PASCD expiry 5s"));
                            }
                            parking = Some((grant, recheck));
                        }
                        Ok(None) => {}
                        Err(error) => {
                            session.note_reconcile_failure();
                            emit_log(&format!("HYUNDAI-CCNC: parking return grant={grant} failed: {error}; retain audio/control, retry on next event"));
                        }
                    }
                    continue;
                }
            }
            let feedback = *rx.borrow_and_update();
            let audio_return = feedback.audio_return;
            if let Some(session) = screen_lifecycle.as_ref() {
                let result = tokio::select! {
                    _ = stop.notified() => return,
                    result = session.reconcile_resource_with_options(&modes, audio_return, feedback.request_ui_at, feedback.suppress_feedback) => result,
                };
                if let Err(error) = result {
                    session.note_reconcile_failure();
                    emit_log(&format!("SCREEN-LIFECYCLE: failed: {error}; preserve audio/control; retry on next resource/UI event"));
                } else if session.params.ccnc_startup() {
                    let pending = session.ccnc_resume_deadline(&modes);
                    if parking.map(|p| p.0) != pending.map(|p| p.0) {
                        parking = pending;
                        if let Some((grant, _)) = parking {
                            emit_log(&format!("HYUNDAI-CCNC: parking returned grant={grant}, wait 350ms + PASCD; old type 110 gated"));
                        }
                    }
                }
                continue;
            }
            let (body, grant, epochs) = {
                let modes = modes.lock();
                (modes.declaration(), modes.returned_screen_grant(), modes.call_audio_epochs())
            };
            if accepted_return.as_ref().is_some_and(|prior| prior.covers(feedback, grant, &body)) {
                continue; // The event ACK, UI routing and video recovery run independently.
            }
            accepted_return = None;
            let response = tokio::select! {
                _ = stop.notified() => return,
                reply = control.send_mode_feedback(&modes, &body) => reply,
            };
            match response {
                Ok(reply) => {
                    let business_status = bplist::parse_rtsp(&reply.body).ok().and_then(|v| v.get("status").and_then(Value::as_int));
                    emit_log(&format!("MODES: modesChanged feedback RTSP_status={} business_status={business_status:?} body={}B; receiver display unconfirmed", reply.status(), reply.body.len()));
                    if (grant.is_some() || audio_return.is_some())
                        && crate::audio_resource::response_accepted(reply.status(), &reply.body) {
                        if let Some(epoch) = audio_return {
                            control.confirm_receiver_audio_return(&modes, epoch);
                        }
                        if let (Some(grant), Some(at)) = (grant, feedback.snapshot_at) {
                            if modes.lock().call_audio_epochs() == epochs {
                                accepted_return = Some(AcceptedScreenReturn { grant, at, declaration: body });
                            }
                        }
                    }
                }
                Err(error) => emit_log(&format!("MODES: modesChanged feedback failed {error}")),
            }
        }
    });
    ModeFeedbackWorker {tx,task}
}

fn log_ui_command(command: &Value) {
    // Log only bounded UI metadata. URLs can contain user data: keep their scheme, not path/query.
    fn shape(v: &Value, depth: usize) -> String {
        if depth > 2 { return "…".into(); }
        match v {
            Value::String(s) => {
                let scheme = s.split_once(':').map(|(scheme,_)| scheme)
                    .filter(|s| !s.is_empty() && s.len() <= 32 && s.chars().all(|c| c.is_ascii_alphanumeric() || matches!(c, '+' | '-' | '.')));
                scheme.map(|s| format!("scheme:{s}")).unwrap_or_else(|| format!("string({}B)", s.len()))
            }
            Value::Bool(v) => v.to_string(), Value::Int(v) => v.to_string(),
            Value::Array(a) => format!("[{}]", a.iter().take(6).map(|v| shape(v,depth+1)).collect::<Vec<_>>().join(",")),
            Value::Dict(d) => format!("{{{}}}", d.iter().take(12).map(|(k,v)| format!("{}:{}", k.as_str().unwrap_or("?").chars().filter(|c| !c.is_control()).take(48).collect::<String>(), shape(v,depth+1))).collect::<Vec<_>>().join(",")),
            Value::Data(d) => format!("data({}B)",d.len()), _ => "other".into(),
        }
    }
    let params = command.get("params").map(|p| shape(p,0)).unwrap_or_else(|| "absent".into());
    let url = command.get("url").map(|v| shape(v,0)).unwrap_or_else(|| "absent".into());
    emit_log(&format!("UI-COMMAND: type={} params={params} top_url={url}; observed context, not display confirmation", command.get("type").and_then(Value::as_str).unwrap_or("?")));
}

fn value_as_bool(v: &bplist::Value) -> Option<bool> {
    v.as_bool().or_else(|| v.as_int().map(|n| n != 0))
}

enum TouchSurface {
    Display,
    DesktopWindow(u32, u32, u32, u32),
    CarWith {
        pipeline: Arc<Mutex<crate::pipeline::Pipeline>>,
        center_smaller_canvas: bool,
    },
}

fn receiver_centers_carwith(info: &Value) -> bool {
    // VideoConfig states the encoded size. The receiver decides how to present it.
    info.get("model").and_then(Value::as_str) == Some("MGU-55")
}

#[cfg(test)]
#[test]
fn queued_touch_is_rejected_when_composited_video_is_withdrawn() {
    use crate::display_layout::{Rect, ViewportProjection};
    let pipeline = Arc::new(Mutex::new(crate::pipeline::Pipeline::new()));
    let modes = Arc::new(Mutex::new(crate::modes::Modes::initial()));
    modes.lock().request_ui();
    let canvas = (1920, 960);
    let view = Rect { x: 10, y: 10, w: 1900, h: 940 };
    let generation = {
        let mut p = pipeline.lock();
        p.set_screen_config_size(Some(canvas));
        p.viewport_projection = Some(ViewportProjection { canvas, fit_only: false, view });
        p.viewport_presented = Some(view);
        p.screen_config_generation
    };
    let ownership = modes.lock().screen_grant_generation();
    let grant = TouchGrant::new(&modes, ownership).with_screen_config(&pipeline, generation);
    assert_eq!(grant.with_current(|| ()), Some(()));
    pipeline.lock().withdraw_viewport();
    assert_eq!(grant.with_current(|| ()), None);
    assert_eq!(grant.with_screen_ownership(|| ()), Some(()));
    let mut report = crate::rtsp::parse_rtsp_messages(&mut b"POST /command RTSP/1.0\r\nCSeq: 1\r\n\r\n".to_vec())
        .unwrap().pop().unwrap();
    let command = Value::dict(vec![("type", Value::str("hidSendReport"))]);
    capture_hid_screen_grant(&mut report, &command, &modes.lock(), &pipeline);
    assert!(report.hid_screen_grant.is_none());
    let restored = {
        let mut p = pipeline.lock();
        p.viewport_presented = Some(view);
        TouchGrant::new(&modes, ownership).with_screen_config(&pipeline, p.screen_config_generation)
    };
    assert_eq!(grant.with_current(|| ()), None);
    assert_eq!(restored.with_current(|| ()), Some(()));
}

#[cfg(test)]
#[test]
fn cutout_touch_tracks_the_written_picture_for_both_external_sources() {
    use crate::display_layout::{self, ViewAreas, Rect};
    let display = (1896, 554);
    let source = (1280, 720);
    let info = display_layout::tests::cutout_display(true);
    for system in [false, true] {
        let mut params = buffered_profile_params_for_test();
        params.carwith_display = Some(crate::carlife::DisplayRequest::new(Default::default()));
        params.system_carlife_source = system;
        let pipeline = &params.pipeline;
        let areas = ViewAreas::new(&info, 1896, 554, Some("Main"), true, false)
            .with_projection_pipeline(pipeline.clone(), params.projection_area(false));
        areas.publish_initial(&display_layout::read(&info, 1896, 554, Some("Main")).unwrap());
        let surface = TouchSurface::for_receiver(true, false, display, None, pipeline);
        pipeline.lock().set_screen_config_size(Some(display));
        assert!(surface.mapping(display, source).is_none());
        let projection = pipeline.lock().viewport_projection.unwrap();
        assert_eq!(projection.canvas, display);
        let content = projection.content(source);
        assert_eq!(content, Rect { x:384, y:7, w:960, h:540 });
        pipeline.lock().present_viewport(content);
        let mapping = surface.mapping(display, source).unwrap();
        assert!(mapping.exclude_dead_space);
        for (x, y) in [(383, 277), (1344, 277), (864, 6), (864, 547), (1800, 200)] {
            assert!(!mapping.contains(x, y));
        }
        assert_eq!(mapping.point(1, 384, 7), TouchPoint { id:1, x:0, y:0 });
        assert_eq!(mapping.point(1, 864, 277), TouchPoint { id:1, x:640, y:360 });
        pipeline.lock().withdraw_viewport();
        assert!(surface.mapping(display, source).is_none());
    }
}

#[cfg(test)]
#[test]
fn system_carlife_touch_waits_for_composited_video_and_excludes_bars() {
    use crate::display_layout::{Rect, ViewportProjection};
    let display = (1920, 960);
    let source = (1920, 1080);
    let pipeline = Arc::new(Mutex::new(crate::pipeline::Pipeline::new()));
    let surface = TouchSurface::for_receiver(true, false, display, None, &pipeline);
    let projection = ViewportProjection { canvas: display, fit_only: false, view: Rect { x: 4, y: 6, w: 1910, h: 834 } };
    {
        let mut p = pipeline.lock();
        p.set_screen_config_size(Some(display));
        p.viewport_projection = Some(projection);
    }
    assert!(surface.mapping(display, source).is_none());
    pipeline.lock().viewport_presented = Some(projection.content(source));
    let mapping = surface.mapping(display, source).unwrap();
    assert!(mapping.exclude_dead_space);
    assert!(!mapping.contains(960, 840));
    assert!(!mapping.contains(217, 6));
    let center = mapping.point(0, 959, 423);
    assert_eq!((center.x, center.y), (960, 540));
}

#[cfg(test)]
#[test]
fn carwith_id9_touch_follows_written_content_and_excludes_bottom_controls() {
    use crate::display_layout::{Rect, ViewportProjection};
    let display = (2880, 960);
    let source = (2560, 748);
    let view = Rect { x: 10, y: 4, w: 2860, h: 836 };
    let projection = ViewportProjection { canvas: display, fit_only: false, view };
    let pipeline = Arc::new(Mutex::new(crate::pipeline::Pipeline::new()));
    let surface = TouchSurface::for_receiver(true, false, display, None, &pipeline);
    {
        let mut p = pipeline.lock();
        p.set_screen_config_size(Some(display));
        p.viewport_projection = Some(projection);
        p.present_viewport(projection.content((2560, 900)));
    }
    let old = surface.mapping(display, source).unwrap();
    assert!(!old.contains(10, 4));
    assert!(pipeline.lock().present_viewport(view));
    let mapping = surface.mapping(display, source).unwrap();
    assert_ne!(mapping.config_generation, old.config_generation);
    assert_eq!(mapping.point(0, 10, 4), TouchPoint { id: 0, x: 0, y: 0 });
    assert_eq!(mapping.point(0, 2869, 839), TouchPoint { id: 0, x: 2559, y: 747 });
    assert!(!mapping.contains(1440, 840));
    assert!(!pipeline.lock().present_viewport(view));
    assert_eq!(surface.mapping(display, source).unwrap().config_generation, mapping.config_generation);
}

#[cfg(test)]
#[test]
fn reduced_composition_maps_receiver_pixels_and_excludes_only_the_actual_bars() {
    use crate::display_layout::{Rect, ViewportProjection};
    let display = (1920, 960);
    let source = (1920, 1080);
    let pipeline = Arc::new(Mutex::new(crate::pipeline::Pipeline::new()));
    let projection = ViewportProjection { canvas: display, fit_only: false, view: Rect { x: 40, y: 32, w: 1840, h: 896 } };
    let reduced = projection.smaller().unwrap();
    {
        let mut p = pipeline.lock();
        p.set_screen_config_size(Some(reduced.canvas));
        p.viewport_projection = Some(projection);
        p.viewport_presented = Some(reduced.content(source));
    }
    let surface = TouchSurface::for_receiver(true, false, display, None, &pipeline);
    let mapping = surface.mapping(display, source).unwrap();
    assert!(mapping.contains(1500, 480));
    assert!(!mapping.contains(160, 480));
    let center = mapping.point(0, 960, 480);
    assert!(center.x.abs_diff(960) <= 1);
    assert_eq!(center.y, 540);

    let centered = TouchSurface::for_receiver(true, true, display, None, &pipeline).mapping(display, source).unwrap();
    assert_eq!(centered.viewport, (363, 144, 1194, 672));
    assert_eq!(centered.point(0, 960, 480), TouchPoint { id: 0, x: 960, y: 540 });
}

impl TouchSurface {
    fn bind_grant(&self, grant: TouchGrant, configuration: u64) -> TouchGrant {
        match self {
            Self::CarWith { pipeline, .. } => grant.with_screen_config(pipeline, configuration),
            _ => grant,
        }
    }

    fn for_receiver(carwith: bool, center_smaller_canvas: bool, display: (u32,u32),
        window: Option<(u32,u32,u32,u32)>, pipeline: &Arc<Mutex<crate::pipeline::Pipeline>>) -> Self {
        let display_known = display.0 >= 320 && display.1 >= 240;
        if let Some((left, top, right, bottom)) = window.filter(|_| !display_known) {
            return Self::DesktopWindow(left, top, right, bottom);
        }
        if carwith {
            return Self::CarWith { pipeline: pipeline.clone(), center_smaller_canvas: display_known && center_smaller_canvas };
        }
        Self::Display
    }

    fn mapping(&self, (dw, dh): (u32, u32), target: (u32, u32)) -> Option<TouchMapping> {
        if target.0 < 2 || target.1 < 2 { return None; }
        let (dw, dh) = (dw.max(1), dh.max(1));
        let (viewport, config_generation, exclude_dead_space) = match *self {
            Self::Display => ((0, 0, dw, dh), 0, false),
            Self::DesktopWindow(l, t, r, b) => ((l, t, r.saturating_sub(l).max(1), b.saturating_sub(t).max(1)), 0, false),
            Self::CarWith { ref pipeline, center_smaller_canvas } => {
                let pipeline = pipeline.lock();
                let (w,h) = pipeline.screen_config_size?;
                if w == 0 || h == 0 { return None; }
                let centered = center_smaller_canvas && w <= dw && h <= dh;
                let (left, top, width, height) = if centered {
                    ((dw-w)/2, (dh-h)/2, w, h)
                } else { (0, 0, dw, dh) };
                let (viewport, exclude_dead_space) = if pipeline.viewport_projection.is_some() {
                    let rect = pipeline.viewport_presented?;
                    // The presented rectangle is in encoded pixels, but HID uses the receiver display.
                    let scale = |pixel: i32, encoded, rendered| {
                        (u64::from((pixel.max(0) as u32).min(encoded)) * u64::from(rendered) / u64::from(encoded)) as u32
                    };
                    let x = scale(rect.x, w, width);
                    let y = scale(rect.y, h, height);
                    let right = scale(rect.x + rect.w, w, width);
                    let bottom = scale(rect.y + rect.h, h, height);
                    if right <= x || bottom <= y { return None; }
                    ((left + x, top + y, right - x, bottom - y), true)
                } else {
                    ((left, top, width, height), center_smaller_canvas)
                };
                (viewport, pipeline.screen_config_generation, exclude_dead_space)
            }
        };
        Some(TouchMapping { config_generation, exclude_dead_space, ..TouchMapping::new(viewport, target) })
    }
}

#[derive(Clone)]
enum TouchContact {
    Idle,
    Ignored,
    Active { x: u32, y: u32, mapping: TouchMapping, grant: Option<TouchGrant> },
}

impl TouchContact {
    fn cancel(&mut self, sender: &mpsc::UnboundedSender<TouchInput>) {
        if let Self::Active { x, y, grant, .. } = self {
            let _ = sender.send(TouchInput { action: 3, x: *x, y: *y, pointers: Vec::new(), mapped_size: None, grant: grant.clone() });
            *self = Self::Ignored;
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
struct TouchMapping {
    viewport: (u32, u32, u32, u32),
    target: (u32, u32),
    config_generation: u64,
    exclude_dead_space: bool,
}

impl TouchMapping {
    fn new(viewport: (u32, u32, u32, u32), (width, height): (u32, u32)) -> Self {
        Self { viewport, target: (width.max(2), height.max(2)), config_generation: 0, exclude_dead_space: false }
    }

    fn contains(self, x: u32, y: u32) -> bool {
        let (left, top, width, height) = self.viewport;
        (left..left.saturating_add(width)).contains(&x) && (top..top.saturating_add(height)).contains(&y)
    }

    fn point(self, id: u32, x: u32, y: u32) -> TouchPoint {
        let (left, top, width, height) = self.viewport;
        let scale = |raw: u32, origin, extent, target| {
            let offset = raw.saturating_sub(origin);
            (u64::from(offset) * u64::from(target) / u64::from(extent)).min(u64::from(target - 1)) as u32
        };
        TouchPoint { id, x: scale(x, left, width, self.target.0), y: scale(y, top, height, self.target.1) }
    }
}

use crate::consumer_hid::{MultiTouchReport, TouchIdentity};

struct TouchContacts {
    sender: mpsc::UnboundedSender<TouchInput>,
    grant: Option<TouchGrant>,
    source: Option<(String, u8)>,
    mapping: Option<TouchMapping>,
    active: Vec<(TouchIdentity, TouchPoint)>,
    ignored: Vec<TouchIdentity>,
    suppressed: bool,
}

impl TouchContacts {
    fn new(sender: mpsc::UnboundedSender<TouchInput>) -> Self {
        Self { sender, grant: None, source: None, mapping: None, active: Vec::new(), ignored: Vec::new(), suppressed: false }
    }

    fn send(&self, action: u32, changed: usize) {
        let point = self.active[changed].1;
        let pointers = self.active.iter().map(|(_, point)| *point).collect();
        let _ = self.sender.send(TouchInput { action, x: point.x, y: point.y, pointers,
            mapped_size: self.mapping.map(|mapping| mapping.target), grant: self.grant.clone() });
    }

    fn cancel(&mut self) {
        if !self.active.is_empty() { self.send(3, 0); }
        self.active.clear();
        self.suppressed = true;
    }

    fn update(&mut self, report: MultiTouchReport, mapping: Option<TouchMapping>, exclude_dead_space: bool) -> u32 {
        if self.source.as_ref().is_some_and(|source| source != &report.source) { return 0; }
        if self.source.is_none() && !report.contacts.is_empty() {
            self.source = Some(report.source);
            self.mapping = mapping;
        }
        let mut count = 0;
        if mapping.is_none() || self.mapping != mapping && self.source.is_some() {
            count += u32::from(!self.active.is_empty());
            self.cancel();
        }
        if let Some(mapping) = mapping.filter(|_| !self.suppressed) {
            count += self.apply_contacts(&report.contacts, mapping, exclude_dead_space);
        }
        if report.contacts.is_empty() {
            self.source = None;
            self.grant = None;
            self.mapping = None;
            self.ignored.clear();
            self.suppressed = false;
        }
        count
    }

    fn apply_contacts(&mut self, contacts: &[(TouchIdentity, crate::consumer_hid::TouchSample)],
        mapping: TouchMapping, exclude_dead_space: bool) -> u32 {
        let mut events = 0;
        let mut moved = false;
        self.ignored.retain(|id| contacts.iter().any(|(contact, _)| contact == id));
        // Slots may be reordered in the report. Android pointer order follows the gesture.
        for (identity, point) in &mut self.active {
            if let Some((_, sample)) = contacts.iter().find(|(id, _)| id == identity) {
                let next = mapping.point(point.id, sample.x, sample.y);
                moved |= next != *point;
                *point = next;
            }
        }
        for index in (0..self.active.len()).rev() {
            if !contacts.iter().any(|(id, _)| *id == self.active[index].0) {
                let action = if self.active.len() == 1 { 1 } else { 6 | (index as u32) << 8 };
                self.send(action, index);
                self.active.remove(index);
                events += 1;
            }
        }
        for (identity, sample) in contacts {
            if self.active.iter().any(|(id, _)| id == identity) || self.ignored.contains(identity) { continue; }
            if exclude_dead_space && !mapping.contains(sample.x, sample.y) {
                self.ignored.push(*identity);
                continue;
            }
            let pointer_id = (0..32).find(|id| self.active.iter().all(|(_, point)| point.id != *id))
                .expect("validated HID report has at most 16 contacts");
            let index = self.active.len();
            self.active.push((*identity, mapping.point(pointer_id, sample.x, sample.y)));
            self.send(if index == 0 { 0 } else { 5 | (index as u32) << 8 }, index);
            events += 1;
        }
        if events == 0 && moved {
            self.send(2, 0);
            events += 1;
        }
        events
    }
}

impl Drop for TouchContacts {
    fn drop(&mut self) { self.cancel(); }
}

fn capture_hid_screen_grant(message: &mut crate::rtsp::RtspMessage, command: &Value, modes: &crate::modes::Modes,
    pipeline: &Mutex<crate::pipeline::Pipeline>) {
    if command.get("type").and_then(Value::as_str) == Some("hidSendReport") {
        let pipeline = pipeline.lock();
        let viewport_ready = pipeline.viewport_projection.is_none() || pipeline.viewport_presented.is_some();
        message.hid_screen_grant = (modes.screen_owned() && viewport_ready).then(|| crate::rtsp::HidScreenGrant {
            ownership: modes.screen_grant_generation(),
            configuration: pipeline.screen_config_generation,
        });
    }
}

fn sync_touch_grant(
    modes: &crate::modes::Modes,
    observed: &mut u64,
    contact: &mut TouchContact,
    multi: &mut TouchContacts,
    sender: &mpsc::UnboundedSender<TouchInput>,
) -> bool {
    let current = modes.screen_grant_generation();
    let owned = modes.screen_owned();
    if !owned || *observed != current {
        contact.cancel(sender);
        if multi.source.is_some() { multi.cancel(); }
    }
    *observed = current;
    owned
}

/// Map receiver HID pixels into the local input canvas. Actions use Android DOWN/MOVE/UP/CANCEL.
fn handle_touch_sample(
    sample: crate::consumer_hid::TouchSample,
    touch_tx: &mpsc::UnboundedSender<TouchInput>,
    display: (u32, u32),
    surface: &TouchSurface,
    target_size: &Arc<Mutex<(u32, u32)>>,
    contact: &mut TouchContact,
    logged: &mut u32,
    owned: bool,
    grant: Option<TouchGrant>,
) {
    // Read the negotiated canvas for new contacts. A held contact cannot change its mapping.
    let target = *target_size.lock();
    let crate::consumer_hid::TouchSample { pressed, x: x_raw, y: y_raw } = sample;
    if matches!(contact, TouchContact::Ignored) {
        if !pressed { *contact = TouchContact::Idle; }
        return;
    }
    let (dw,dh) = (display.0.max(1), display.1.max(1));
    let mapping = owned.then(|| surface.mapping((dw, dh), target)).flatten();
    // A report from another event channel can arrive after a new gesture has started.
    if mapping.is_some_and(|current| grant.as_ref().is_some_and(|grant| !grant.matches_mapping(current)) &&
        matches!(*contact, TouchContact::Active { mapping, .. } if mapping == current)) {
        return;
    }
    let Some(mapping) = mapping.filter(|current| grant.as_ref().is_none_or(|grant| grant.matches_mapping(*current)) && !matches!(*contact, TouchContact::Active {
        mapping, ..
    } if mapping != *current)) else {
        // A screen take, a config reset or a replacement sender invalidates a held press.
        contact.cancel(touch_tx);
        *contact = if pressed { TouchContact::Ignored } else { TouchContact::Idle };
        return;
    };
    if mapping.exclude_dead_space &&
        matches!(contact, TouchContact::Idle) && pressed
        && !mapping.contains(x_raw, y_raw) {
        *contact = TouchContact::Ignored;
        return;
    }
    let TouchPoint { x, y, .. } = mapping.point(0, x_raw, y_raw);
    let action = match (&*contact, pressed) {
        (TouchContact::Idle, true) => 0,
        (TouchContact::Active { .. }, true) => 2,
        (TouchContact::Active { .. }, false) => 1,
        _ => return,
    };
    *contact = if pressed { TouchContact::Active { x, y, mapping, grant: grant.clone() } }
        else { TouchContact::Idle };
    *logged = logged.wrapping_add(1);
    if *logged <= 5 || *logged % 200 == 0 {
        let (left,top,width,height) = mapping.viewport;
        let (tw,th) = mapping.target;
        crate::emit_hid_log(&format!("TOUCH: 车机({x_raw},{y_raw}) 空间 {dw}x{dh} 画面 ({left},{top}) {width}x{height} → 画布 {tw}x{th} = ({x},{y})（第 {logged} 次）"));
    }
    let _ = touch_tx.send(TouchInput { action, x, y, pointers: Vec::new(), mapped_size: Some(mapping.target), grant });
}
// ---------------------------------------------------------------- 工具

/// RtspTransport 适配：pairing 层是同步 trait，跑在多线程 runtime 的 worker 上，
/// 用 block_in_place + block_on 桥接（配对只有 M1..M4 四次往返，代价可忽略）。
struct RtspTransport<'a> {
    guard: Option<&'a (dyn Fn() -> bool + Sync)>,
    channel: &'a Arc<RtspChannel>,
    initial_status: Option<u16>,
}

impl<'a> RtspTransport<'a> {
    fn new(channel: &'a Arc<RtspChannel>) -> Self {
        Self { channel, initial_status: None, guard: None }
    }

    async fn first_setup_m2(&mut self, shutdown: &crate::shutdown::EngineShutdown) -> Result<Vec<u8>, String> {
        let request = PairSetupClient::initial_request();
        let first = self.post("/pair-setup", &request).await?;
        let Some((code, delay)) = crate::pairing::setup_retry_delay(&first) else { return Ok(first) };
        emit_auth_log(&format!("PAIR: pair-setup M2 temporary error={code} retry_once_ms={}", delay.as_millis()));
        let channel = self.channel;
        tokio::select! {
            biased;
            _ = shutdown.wait() => Err("pair-setup: stopped during M2 backoff".into()),
            _ = channel.wait_for_session_end() => Err("pair-setup: control closed during M2 backoff".into()),
            result = async {
                tokio::time::sleep(delay).await;
                if shutdown.requested() || !channel.session_is_live() {
                    return Err("pair-setup: M2 retry cancelled".into());
                }
                // Keep initial_status=200. A subsequent rejection must never
                // enable the legacy or forbidden-endpoint fallback.
                self.post("/pair-setup", &request).await
            } => result,
        }
    }

    async fn post(&mut self, path: &str, body: &[u8]) -> Result<Vec<u8>, String> {
        if self.guard.is_some_and(|current| !current()) { return Err(crate::pairing::RECEIVER_PROOF_REJECTED.into()); }
        let resp = self.channel.request(
            "POST", path, body, "application/pairing+tlv8",
            &[("X-Apple-HKP", "2".to_string()), ("X-Apple-PD", "1".to_string())],
            Duration::from_secs(10),
        ).await?;
        self.initial_status.get_or_insert(resp.status());
        if resp.status() != 200 { return Err(format!("{path} 应答 [{}]", resp.first_line)); }
        Ok(resp.body)
    }
}

impl TlvTransport for RtspTransport<'_> {
    fn exchange(&mut self, path: &str, body: &[u8]) -> Result<Vec<u8>, String> {
        tokio::task::block_in_place(|| tokio::runtime::Handle::current().block_on(self.post(path, body)))
    }
}

#[cfg(test)]
mod setup_retry_tests {
    use super::*;
    use super::shutdown_tests::{pair, read_request_with_timeout};
    use crate::shutdown::EngineShutdown;
    use tokio::io::AsyncWriteExt;

    async fn answer_m1(peer: &mut TcpStream, status: u16, body: &[u8]) -> i32 {
        let request = read_request_with_timeout(peer, Duration::from_secs(3)).await;
        assert_eq!(request.first_line, "POST /pair-setup RTSP/1.0");
        assert_eq!(request.body, PairSetupClient::initial_request());
        let seq = request.cseq().unwrap();
        let header = format!("RTSP/1.0 {status} Reply\r\nCSeq: {seq}\r\nContent-Length: {}\r\n\r\n", body.len());
        peer.write_all(&[header.as_bytes(), body].concat()).await.unwrap();
        seq
    }

    #[tokio::test]
    async fn same_control_retries_once_and_never_treats_retry_rejection_as_legacy() {
        async fn check(retry_status: u16) {
            let (channel, mut peer) = pair().await;
            let mut transport = RtspTransport::new(&channel);
            let shutdown = EngineShutdown::new();
            let busy = [6, 1, 2, 7, 1, 7];
            let car = async {
                let before = tokio::time::Instant::now();
                let first = answer_m1(&mut peer, 200, &[7, 1, 3, 8, 1, 1, 6, 1, 2]).await;
                let second = answer_m1(&mut peer, retry_status, &busy).await;
                assert_ne!(first, second);
                assert!(before.elapsed() >= Duration::from_secs(1));
            };
            let (result, ()) = tokio::join!(transport.first_setup_m2(&shutdown), car);
            assert_eq!(transport.initial_status, Some(200));
            if retry_status == 200 {
                let identity = ControllerIdentity { pairing_id: "test".into(), private_key: [0; 32], public_key: [0; 32] };
                let failure = PairSetupClient::finish(&identity, &mut transport, &|_| {}, &result.unwrap()).err().unwrap();
                assert!(failure.contains("error=[7]"));
            } else {
                assert!(result.unwrap_err().contains(&retry_status.to_string()));
            }
        }
        tokio::join!(check(200), check(403), check(404));
    }

    #[tokio::test]
    async fn stop_or_control_close_cancels_pending_setup_retry() {
        for disconnect in [false, true] {
            let (channel, mut peer) = pair().await;
            let mut transport = RtspTransport::new(&channel);
            let shutdown = EngineShutdown::new();
            let car = async {
                let first = answer_m1(&mut peer, 200, &[6, 1, 2, 7, 1, 6]).await;
                tokio::time::sleep(Duration::from_millis(30)).await;
                if disconnect { peer.shutdown().await.unwrap(); } else { shutdown.request(false); }
                first
            };
            let (result, first) = tokio::join!(
                tokio::time::timeout(Duration::from_secs(2), transport.first_setup_m2(&shutdown)), car);
            assert!(result.unwrap().is_err());
            assert_eq!(transport.initial_status, Some(200));
            assert_eq!(channel.last_cseq_for_test(), first);
        }
    }
}

/// 事件通道控制密钥。
///
/// **注意：事件通道有独立的 HKDF 域**，不能复用控制通道的 `Control-Salt`——
/// 对照 cardeck `connectEventChannel`：
///   phoneWriteKey = HKDF(secret, "Events-Salt", "Events-Read-Encryption-Key")
///   phoneReadKey  = HKDF(secret, "Events-Salt", "Events-Write-Encryption-Key")
///   ControlCipher(phoneReadKey, phoneWriteKey)
/// 即标签按「配件视角」命名，与我们 read/write 是交叉的。
/// 曾错用 Control-Salt 派生 → 事件通道解密必失败 → 触摸/命令全丢。
fn derive_event_keys(shared: &[u8; 32]) -> ([u8; 32], [u8; 32]) {
    let write: [u8; 32] = crate::crypto::hkdf_sha512(
        shared,
        b"Events-Salt",
        b"Events-Read-Encryption-Key",
        32,
    )
    .try_into()
    .unwrap();
    let read: [u8; 32] = crate::crypto::hkdf_sha512(
        shared,
        b"Events-Salt",
        b"Events-Write-Encryption-Key",
        32,
    )
    .try_into()
    .unwrap();
    (read, write)
}

/// 屏幕/音频流密钥：HKDF-SHA512(shared, "DataStream-Salt<connId>", "DataStream-Output-Encryption-Key")。
pub fn stream_key(shared: &[u8; 32], conn_id: u64) -> [u8; 32] {
    let salt = format!("DataStream-Salt{conn_id}");
    crate::crypto::hkdf_sha512(
        shared,
        salt.as_bytes(),
        b"DataStream-Output-Encryption-Key",
        32,
    )
    .try_into()
    .unwrap()
}

/// et=NONE 会话的 AES 流密钥（会话密钥全零；catplay ScreenFrameCodec 同款）。
pub(crate) fn aes_stream_keys_zero(conn_id: u64) -> ([u8; 16], [u8; 16]) {
    fn digest(prefix: &str, conn_id: u64) -> [u8; 16] {
        let conn = conn_id.to_string();
        let mut out = [0u8; 16];
        out.copy_from_slice(
            &crate::crypto::sha512(&[prefix.as_bytes(), conn.as_bytes(), &[0u8; 16]])[..16],
        );
        out
    }
    (
        digest("AirPlayStreamKey", conn_id),
        digest("AirPlayStreamIV", conn_id),
    )
}

/// /info displays[].uuid 三种编码统一字符串化（字符串 / 16B UUID / UID 整数）。
pub(crate) fn uuid_text(v: Option<&Value>) -> Option<String> {
    match v? {
        Value::String(s) if !s.is_empty() => Some(s.clone()),
        Value::Data(d) if d.len() == 16 => {
            let hex: String = d.iter().map(|b| format!("{b:02x}")).collect();
            Some(format!(
                "{}-{}-{}-{}-{}",
                &hex[0..8],
                &hex[8..12],
                &hex[12..16],
                &hex[16..20],
                &hex[20..]
            ))
        }
        Value::Int(i) => Some(i.to_string()),
        Value::Uid(i) => Some(i.to_string()),
        _ => None,
    }
}

// Only ports allow alternate numeric encodings. Stream IDs, types and format
// parameters still require their original plist types.
pub(crate) fn valid_port(value: &Value) -> Option<u16> {
    match value {
        Value::Int(n) => u16::try_from(*n).ok(),
        Value::String(s) if !s.is_empty() && s.bytes().all(|ch| ch.is_ascii_digit()) => s.parse().ok(),
        Value::Real(n) if n.is_finite() && n.fract() == 0.0 && (1.0..=f64::from(u16::MAX)).contains(n) => Some(*n as u16),
        _ => None,
    }.filter(|&port| port != 0)
}

pub(crate) fn port_of(v: Option<&Value>) -> u16 {
    v.and_then(valid_port).unwrap_or_default()
}

// Auxiliary and telephony SETUPs also accept an explicit integer zero for
// “no control channel”. Other invalid values must still reject their SETUP.
pub(crate) fn optional_control_port(row: &Value) -> Result<Option<u16>, &'static str> {
    match row.get("controlPort") {
        None | Some(Value::Int(0)) => Ok(None),
        Some(value) => valid_port(value).map(Some).ok_or("SETUP invalid controlPort"),
    }
}

pub(crate) fn random_positive_i64() -> i64 {
    let mut b = [0u8; 8];
    getrandom::getrandom(&mut b).unwrap_or_default();
    (i64::from_le_bytes(b) & i64::MAX).max(1)
}

// Box 0x25adc uses this template with two runtime fields; do not copy a device's UUID.
fn box_session_uuid() -> String {
    format!("{:04X}8CD2-3073-4550-{:04X}-93D6385B7331", rand::random::<u16>(), rand::random::<u16>())
}

fn random_uuid_upper() -> String {
    uuid::Uuid::new_v4().simple().to_string().to_uppercase()
}

#[cfg(test)]
mod mbux_profile_tests {
    use super::*;
    #[test]
    fn box_session_uuid_changes_per_attempt_without_replacing_phone_identity() {
        let mut sessions=std::collections::HashSet::new();
        for _ in 0..16 {
            let body=bplist::parse(&build_session_setup("phone-device","phone",1234,true,false,false,false, false)).unwrap();
            assert_eq!(body.get("deviceID").and_then(Value::as_str),Some("phone-device"));
            let id=body.get("sessionUUID").and_then(Value::as_str).unwrap();
            assert_eq!(id.len(),36);
            assert_eq!(&id[4..19],"8CD2-3073-4550-");
            assert_eq!(&id[23..],"-93D6385B7331");
            assert!(uuid::Uuid::parse_str(id).is_ok());
            assert!(sessions.insert(id.to_owned()));
            assert_ne!(body.get("sessionCorrelationUUID").and_then(Value::as_str),Some(id));
        }
    }

    #[test]
    fn all_session_profiles_use_the_resolved_phone_identity_without_a_fixed_placeholder() {
        for encrypted in [true,false] {
            for mbux in [false,true] {
                for device_id in ["02:11:22:33:44:55", "02:66:77:88:99:00"] {
                    let body=bplist::parse(&build_session_setup(device_id,"test phone",1234,encrypted,mbux,false,false, false)).unwrap();
                    assert_eq!(body.get("macAddress").and_then(Value::as_str),Some(device_id));
                    assert_eq!(body.get("deviceID"),body.get("macAddress"));
                    assert_eq!(body.get("name").and_then(Value::as_str),Some("test phone"));
                    assert_eq!(body.get("timingPort").and_then(Value::as_int),Some(1234));
                    assert_eq!(body.get("statsCollectionEnabled").and_then(Value::as_bool),Some(false));
                    assert_eq!(body.get("et").and_then(Value::as_int),if encrypted {None} else {Some(1)});
                    let features=body.get("features").unwrap().as_array().unwrap();
                    assert_eq!(features.len(),if mbux {1} else {CONTROLLER_FEATURES.len()});
                    assert!(!features.contains(&Value::str("cornerMasks")));
                    if !mbux {
                        for capability in ["viewAreas","uiContext","iAPChannel"] {
                            assert!(features.iter().any(|v|v.as_str()==Some(capability)));
                        }
                    }
                }
            }
        }
    }

    #[test]
    fn mercedes_udp_audio_never_uses_buffered_type103_capabilities() {
        let formats=|kind,bits|Value::dict(vec![("audioFormats",Value::array(vec![Value::dict(vec![
            ("type",Value::int(kind)),("audioType",Value::str("media")),("audioOutputFormats",Value::int(bits))])]))]);
        assert!(audio_candidates(&formats(103,(1<<22)|(1<<23)),"auto",true).is_empty());
        assert_eq!(audio_candidates(&formats(102,1<<23),"auto",true),vec![AudioCodec::Aac]);
        assert_eq!(audio_candidates(&formats(100,1<<15),"auto",true),vec![AudioCodec::Pcm]);
        // Non-strict MGU/default behavior stays unchanged.
        assert_eq!(audio_candidates(&formats(103,1<<22),"auto",false),vec![AudioCodec::Pcm]);
    }
    #[test]
    fn mercedes_features_match_implemented_media_without_changing_other_fields() {
        let baseline=bplist::parse(&build_session_setup("phone","name",1234,true,false,false,false, false)).unwrap();
        let compat=bplist::parse(&build_session_setup("phone","name",1234,true,false,false,true, false)).unwrap();
        let features=compat.get("features").unwrap().as_array().unwrap();
        assert_eq!(features,&baseline.get("features").unwrap().as_array().unwrap().iter()
            .filter(|f| f.as_str()!=Some("hevc")).cloned().collect::<Vec<_>>());
        assert!(features.iter().any(|f|f.as_str()==Some("h.264Level5.1")));
        let stable=|v:&Value|v.as_dict().unwrap().iter().filter(|(k,_)|
            !matches!(k.as_str(),Some("features"|"sessionUUID"|"sessionCorrelationUUID"))).cloned().collect::<Vec<_>>();
        assert_eq!(stable(&baseline),stable(&compat));
        let base = session_features(false,false,false);
        assert!(!base.iter().any(|f| f.as_str()==Some("altScreen")));
        assert_eq!(session_features(false,true,false).len(),base.len()-1);
        assert_eq!(features.len(),base.len()-1);
    }
    #[test]
    fn id9_session_removes_only_hevc_and_preserves_other_profiles() {
        for encrypted in [false, true] {
            for mbux in [false, true] {
                let baseline = bplist::parse(&build_session_setup("phone", "name", 1234, encrypted, mbux, false,false, false)).unwrap();
                let id9 = bplist::parse(&build_session_setup("phone", "name", 1234, encrypted, mbux, true,false, false)).unwrap();
                let expected: Vec<_> = baseline.get("features").unwrap().as_array().unwrap().iter()
                    .filter(|f| f.as_str() != Some("hevc")).cloned().collect();
                assert_eq!(id9.get("features").unwrap().as_array().unwrap(), &expected);
                assert_eq!(expected.len(), if mbux { 1 } else { CONTROLLER_FEATURES.len()-1 });
                // These two UUIDs intentionally change on every build of a session body.
                let stable_fields = |v: &Value| v.as_dict().unwrap().iter()
                    .filter(|(k, _)| !matches!(k.as_str(), Some("features" | "sessionUUID" | "sessionCorrelationUUID")))
                    .cloned().collect::<Vec<_>>();
                assert_eq!(stable_fields(&baseline), stable_fields(&id9));
                assert_eq!(baseline.get("features").unwrap().as_array().unwrap(), &session_features(mbux, false, false));
                if !mbux {
                    assert_eq!(session_features(false, false, false), CONTROLLER_FEATURES.iter().map(|f| Value::str(f)).collect::<Vec<_>>());
                }
            }
        }
    }

    #[test]
    fn minimal_features_and_100ms_latency_are_explicit_profile_choices() {
        for mbux in [false,true] {
            let body=bplist::parse(&build_session_setup("real-mac","测试手机 \"BT\"",1234,true,mbux,false,false, false)).unwrap();
            assert_eq!(body.get("name").and_then(Value::as_str),Some("测试手机 \"BT\""));
            let features=body.get("features").unwrap().as_array().unwrap();
            assert_eq!(features.len(),if mbux {1} else {CONTROLLER_FEATURES.len()});
            assert_eq!(body.get("macAddress").and_then(Value::as_str),Some("real-mac"));
        }
        let body=bplist::parse(&build_screen_setup(42,"actual-display")).unwrap();
        assert_eq!(body.get("streams").unwrap().as_array().unwrap()[0].get("latencyMs").and_then(Value::as_int),Some(25));
    }
}
