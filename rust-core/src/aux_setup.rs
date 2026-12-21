//! Assistant/navigation output negotiation; resource ownership is managed by the caller.
use std::{collections::HashMap, future::Future, pin::Pin, sync::{atomic::{AtomicBool, Ordering}, Arc, LazyLock}, time::Duration};
use tokio::sync::oneshot;
use crate::{airplay::{AirplayParams,SocketProvider},audio_out::AudioOut,bplist::{self,Value},rtsp::{CheckedWrite,RequestError,RtspChannel,RtspMessage}};

const DUCK_RAMP_MS: u64 = 100;
const GAIN_TIMEOUT: Duration = Duration::from_secs(3);
const NEXT_PROMPT_UNDUCK_GRACE: Duration = Duration::from_millis(100);

enum GainWait<'a> {
    Ack,
    SignalWrite { written: oneshot::Sender<()>, superseded: oneshot::Receiver<()>, confirms_restore: bool },
    Until(Pin<&'a mut (dyn Future<Output = ()> + Send)>, Option<oneshot::Sender<()>>),
    FollowDuck(Pin<&'a mut (dyn Future<Output = ()> + Send)>, &'a crate::rtsp::DeferredReply),
}

#[derive(Clone,Copy,Debug,PartialEq,Eq)]
pub enum Kind { Speech, Navigation }
#[derive(Clone, Copy, Default)]
pub(crate) struct VolumeRestore<'a> {
    after_teardown: bool,
    wait_for_pcm_overlay: bool,
    media_type: Option<i64>,
    receiver: Option<&'a str>,
    phone_handles_gain: bool,
    box_navigation: bool,
    retained_navigation: bool,
}

#[derive(Default)]
struct ReceiverVolume {
    latest_duck: u64,
    duck_revision: u64,
    restore_pending: bool,
    restore_ready_at: Option<tokio::time::Instant>,
    buffered_overlay: Option<u64>,
    command: Arc<tokio::sync::Mutex<()>>,
}

impl ReceiverVolume {
    fn pending(&self) -> Option<(u64, Option<tokio::time::Instant>)> {
        self.restore_pending.then_some((self.latest_duck, self.restore_ready_at))
    }
}

// Keep the latest duck generation even after restore, to fence older RTSP sessions.
static RECEIVER_VOLUME: LazyLock<parking_lot::Mutex<HashMap<String, ReceiverVolume>>> =
    LazyLock::new(|| parking_lot::Mutex::new(HashMap::new()));

impl<'a> VolumeRestore<'a> {
    pub(crate) fn for_session(params: &'a AirplayParams, kind: Kind, media_type: Option<i64>) -> Self {
        if kind != Kind::Navigation { return Self::default(); }
        let receiver = params.receiver_id.as_deref().filter(|id| id.strip_prefix("bt_")
            .is_some_and(|mac| mac.len() == 12 && mac.bytes().all(|byte| byte.is_ascii_hexdigit())));
        let after_teardown = params.head_unit_profile == "bmw_id85";
        Self { after_teardown, wait_for_pcm_overlay: after_teardown && media_type == Some(100), media_type, receiver, ..Self::default() }
    }

    pub(crate) fn with_phone_gain(self, phone_handles_gain: bool) -> Self {
        Self { phone_handles_gain, ..self }
    }

    pub(crate) fn with_box_navigation(self, enabled: bool) -> Self {
        if !enabled { return self; }
        Self { box_navigation: true, after_teardown: false, wait_for_pcm_overlay: false, ..self }
    }

    pub(crate) fn with_retained_navigation(self, enabled: bool) -> Self {
        Self { retained_navigation: enabled, ..self }
    }

    pub(crate) fn restores_realtime_gain(self) -> bool {
        self.phone_handles_gain && !self.retained_navigation && matches!(self.media_type, Some(100 | 102))
    }

    async fn command(self) -> Option<tokio::sync::OwnedMutexGuard<()>> {
        let receiver = self.receiver?.to_ascii_lowercase();
        let command = RECEIVER_VOLUME.lock().entry(receiver).or_default().command.clone();
        Some(command.lock_owned().await)
    }

    fn can_write(self, trace_id: u64, allow_clean_generation: bool) -> bool {
        let Some(receiver) = self.receiver else { return true };
        RECEIVER_VOLUME.lock().get(&receiver.to_ascii_lowercase()).is_none_or(|state|
            state.buffered_overlay.is_none_or(|overlay| overlay <= trace_id)
                && (state.latest_duck < trace_id || state.latest_duck == trace_id && (allow_clean_generation || state.restore_pending)))
    }

    pub(crate) fn can_restore_realtime_gain(self, control: &RtspChannel) -> bool {
        self.can_write(control.trace_id(), true)
    }

    pub(crate) async fn reassert_after_box_teardown(self, control: &RtspChannel, allowed: CheckedWrite<'_>,
        cancel: impl Future<Output = ()>) -> Result<(), RequestError> {
        let check = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
            if !self.can_write(control.trace_id(), true) { return None; }
            allowed(write)
        };
        let reply = control.command_while(&gain_command(false), GAIN_TIMEOUT, &check, cancel).await?;
        gain_ack(control, &reply, false, "box_after_teardown")
    }

    fn mark(self, trace_id: u64) {
        if let Some(receiver) = self.receiver {
            let mut receivers = RECEIVER_VOLUME.lock();
            let state = receivers.entry(receiver.to_ascii_lowercase()).or_default();
            if state.latest_duck > trace_id { return; }
            state.latest_duck = trace_id;
            state.duck_revision = state.duck_revision.wrapping_add(1);
            state.restore_pending = true;
            state.restore_ready_at = None;
            state.buffered_overlay = None;
        }
    }

    fn observe_overlay(self, trace_id: u64, needs_restore: bool) {
        if needs_restore {
            self.mark(trace_id);
        } else if let Some(receiver) = self.receiver {
            let mut receivers = RECEIVER_VOLUME.lock();
            let state = receivers.entry(receiver.to_ascii_lowercase()).or_default();
            if state.latest_duck < trace_id {
                // A buffered overlay cannot pay an older session's volume debt.
                // Let it finish before attempting that restore on this session.
                if state.restore_pending {
                    state.buffered_overlay = Some(trace_id);
                } else {
                    state.latest_duck = trace_id;
                }
            }
        }
    }

    fn release_overlay(self, trace_id: u64) {
        let Some(receiver) = self.receiver else { return };
        if let Some(state) = RECEIVER_VOLUME.lock().get_mut(&receiver.to_ascii_lowercase()) {
            if state.buffered_overlay == Some(trace_id) {
                state.buffered_overlay = None;
            }
        }
    }

    fn pending_revision(self, trace_id: u64) -> Option<u64> {
        let receiver = self.receiver?.to_ascii_lowercase();
        let receivers = RECEIVER_VOLUME.lock();
        let state = receivers.get(&receiver)?;
        (state.restore_pending && state.latest_duck == trace_id).then_some(state.duck_revision)
    }

    fn has_pending_restore(self) -> bool {
        self.receiver.is_some_and(|receiver| RECEIVER_VOLUME.lock().get(&receiver.to_ascii_lowercase())
            .is_some_and(|state| state.restore_pending))
    }

    fn defer(self, trace_id: u64, ready_at: tokio::time::Instant) {
        let Some(receiver) = self.receiver else { return };
        if let Some(state) = RECEIVER_VOLUME.lock().get_mut(&receiver.to_ascii_lowercase()) {
            if state.latest_duck == trace_id && state.restore_pending {
                state.restore_ready_at = Some(ready_at);
            }
        }
    }

    pub(crate) fn clear(self, trace_id: u64) {
        self.clear_revision(trace_id, None);
    }

    fn clear_revision(self, trace_id: u64, revision: Option<u64>) {
        if let Some(receiver) = self.receiver {
            if let Some(state) = RECEIVER_VOLUME.lock().get_mut(&receiver.to_ascii_lowercase()) {
                if state.latest_duck == trace_id && revision.is_none_or(|expected| state.duck_revision == expected) {
                    state.restore_pending = false;
                    state.restore_ready_at = None;
                }
            }
        }
    }

    async fn change_gain(self, control: &RtspChannel, enabled: bool, phase: &str,
        allowed: Option<CheckedWrite<'_>>, mut wait: GainWait<'_>) -> (Result<(), RequestError>, bool) {
        let mut command = match &mut wait {
            GainWait::Until(cancel, _) | GainWait::FollowDuck(cancel, _) => tokio::select! {
                biased;
                _ = cancel => return (Err(RequestError::Withdrawn), false),
                command = self.command() => command,
            },
            _ => self.command().await,
        };
        let started = AtomicBool::new(false);
        let check = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
            if !self.can_write(control.trace_id(), enabled) { return None; }
            let mut track = || {
                let result = write();
                if matches!(result, Ok(bytes) if bytes > 0) {
                    started.store(true, Ordering::Relaxed);
                    if enabled { self.mark(control.trace_id()); }
                }
                result
            };
            match allowed { Some(allowed) => allowed(&mut track), None => control.while_session_live(track) }
        };
        let body = gain_command(enabled);
        let mut late_revision = None;
        let reply = match wait {
            GainWait::Ack => control.request_plist_while("POST", "/command", &body, GAIN_TIMEOUT, Some(&check)).await,
            GainWait::SignalWrite { written, mut superseded, confirms_restore } => {
                let revision = self.pending_revision(control.trace_id());
                let request = control.checked_command_with_write_signal(&body, GAIN_TIMEOUT, &check, written);
                tokio::pin!(request);
                tokio::select! {
                    biased;
                    Ok(()) = &mut superseded => {
                        // The command and its TEARDOWN are already on the wire.
                        // Keep this CSeq alive while allowing the next prompt to write.
                        drop(command.take());
                        if confirms_restore { late_revision = revision; }
                        request.await
                    }
                    reply = &mut request => reply,
                }
            }
            GainWait::Until(cancel, written) =>
                control.command_while_with_write_signal(&body, GAIN_TIMEOUT, &check, cancel, written).await,
            GainWait::FollowDuck(cancel, late) =>
                control.navigation_duck(&body, GAIN_TIMEOUT, &check, cancel, late).await,
        };
        let result = match reply.and_then(|reply| gain_ack(control, &reply, enabled, phase)) {
            Err(RequestError::Withdrawn) if !enabled && !self.can_write(control.trace_id(), false) => {
                crate::emit_log(&format!("NAV-VOLUME: RTSP#{} phase={phase} superseded", control.trace_id()));
                Ok(())
            }
            result => result,
        };
        if let (Ok(()), Some(revision)) = (&result, late_revision) {
            self.clear_revision(control.trace_id(), Some(revision));
        }
        (result, started.into_inner())
    }

    pub(crate) async fn change_gain_until(self, control: &RtspChannel, enabled: bool, phase: &str, checked: CheckedWrite<'_>,
        cancel: impl Future<Output = ()> + Send, written: Option<oneshot::Sender<()>>) -> (Result<(), RequestError>, bool) {
        tokio::pin!(cancel);
        self.change_gain(control, enabled, phase, Some(checked), GainWait::Until(cancel, written)).await
    }

    async fn unduck(self, control: &RtspChannel, phase: &str) -> Result<(), RequestError> {
        self.change_gain(control, false, phase, None, GainWait::Ack).await.0
    }

    pub(crate) async fn restore_realtime_gain(self, control: &RtspChannel, allowed: CheckedWrite<'_>,
        cancel: impl Future<Output = ()>) -> Result<(), RequestError> {
        tokio::pin!(cancel);
        let phase = if self.media_type == Some(100) { "realtime_pcm_overlay_release" } else { "realtime_aac_overlay_release" };
        let _command = tokio::select! {
            biased;
            _ = &mut cancel => return Err(RequestError::Withdrawn),
            command = async {
                // close() has already waited one ramp interval for BMW PCM.
                if !self.wait_for_pcm_overlay {
                    let phase = if self.media_type == Some(100) { "realtime_pcm_overlay_settle" } else { "realtime_aac_overlay_settle" };
                    crate::emit_log(&format!("NAV-VOLUME: RTSP#{} phase={phase} wait_ms={DUCK_RAMP_MS} monoNs={}",
                        control.trace_id(), crate::timing::monotonic_nanos()));
                    tokio::time::sleep(Duration::from_millis(DUCK_RAMP_MS)).await;
                }
                self.command().await
            } => command,
        };
        let check = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
            self.can_restore_realtime_gain(control).then(|| allowed(write)).flatten()
        };
        // command_while finishes a partially written RTSP frame before relinquishing its ACK.
        let result = control.command_while(&gain_command(false), GAIN_TIMEOUT, &check, cancel).await
            .and_then(|reply| gain_ack(control, &reply, false, phase));
        match &result {
            Ok(()) => self.clear(control.trace_id()),
            Err(RequestError::Withdrawn) => (),
            Err(error) => {
                crate::emit_log(&format!("NAV-VOLUME: RTSP#{} phase={phase} restore unconfirmed: {error}", control.trace_id()));
            }
        }
        result
    }

    pub(crate) async fn recover_on_reconnect(self, control: &RtspChannel, modes: &parking_lot::Mutex<crate::modes::Modes>) {
        let Some(key) = self.receiver.map(str::to_ascii_lowercase) else { return };
        let pending = || RECEIVER_VOLUME.lock().get(&key).and_then(|state|
            state.pending().map(|pending| (pending, state.buffered_overlay == Some(control.trace_id()))));
        let eligible = |modes: &crate::modes::Modes| modes.phone_entity() == 0 && modes.media_rebuild_epoch().is_some();
        let mut ownership = control.buffered_ownership.subscribe();
        loop {
            let command = self.command().await;
            let Some(((previous, ready_at), blocked)) = pending().filter(|((id, _), _)| *id < control.trace_id()) else { return };
            if let Some(ready_at) = ready_at.filter(|at| *at > tokio::time::Instant::now()) {
                drop(command);
                tokio::select! {
                    biased;
                    _ = control.wait_for_session_end() => return,
                    _ = tokio::time::sleep_until(ready_at) => continue,
                }
            }
            if blocked || !eligible(&modes.lock()) || control.without_pending_native_navigation_take(|| ()).is_none() {
                drop(command);
                tokio::select! {
                    _ = control.wait_for_session_end() => return,
                    _ = ownership.changed() => (),
                    // App-state and pending native navigation can change without a main-audio transfer.
                    _ = tokio::time::sleep(Duration::from_millis(200)) => (),
                }
                continue;
            }
            let check = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
                let modes = modes.lock();
                if !eligible(&modes) { return None; }
                control.while_session_live(|| control.without_pending_native_navigation_take(|| {
                    let receivers = RECEIVER_VOLUME.lock();
                    receivers.get(&key).is_some_and(|state| state.pending() == Some((previous, ready_at))
                        && state.buffered_overlay != Some(control.trace_id())).then(write)
                })).flatten().flatten()
            };
            match duck(control, false, Some(&check), "reconnect").await {
                Ok(()) => self.clear(previous),
                Err(RequestError::Withdrawn) if control.while_session_live(|| ()).is_some() => continue,
                Err(_) => (),
            }
            return;
        }
    }
}
#[derive(Debug, Default, Clone, Copy)]
enum CloseTarget {
    #[default]
    ByType,
    Echoed(i64),
    // Post-capture speech must retire by its offered ID even if SETUP is still in flight.
    SpeechTail(i64),
    Speech106(i64),
}

/// Preserve each successful cleanup ACK when the other step needs retrying.
#[derive(Debug,Default,Clone,Copy)]
pub struct CloseState {
    target: CloseTarget,
    unducked:bool,
    torn_down:bool,
    restored_after_teardown:bool,
    post_teardown_ready_at: Option<tokio::time::Instant>,
    pub(crate) confirmed_teardown: Option<(u64, Option<i32>)>,
    pub(crate) no_duck: bool,
}
impl CloseState {
    pub(crate) fn confirm_gain_restored(&mut self) {
        self.unducked = true;
        self.restored_after_teardown = true;
    }
}
#[derive(Debug)]
pub struct OpenError {
    pub message:String,
    pub withdrawn:bool,
    /// True only when no receiver mutation occurred, or all required cleanup ACKs arrived.
    pub cleanup_confirmed:bool,
    pub cleanup_state:CloseState,
    pub(crate) retry_format: bool,
}
impl std::fmt::Display for OpenError {
    fn fmt(&self,f:&mut std::fmt::Formatter<'_>)->std::fmt::Result {f.write_str(&self.message)}
}
impl std::error::Error for OpenError {}
impl OpenError {
    fn before_write(message: String, withdrawn: bool) -> Self {
        Self { message, withdrawn, cleanup_confirmed: true, cleanup_state: CloseState::default(), retry_format: false }
    }
}
impl Kind {
    pub fn stream_type(self)->i64 {match self {Self::Speech=>100,Self::Navigation=>101}}
    pub fn rate(self)->u32 {match self {Self::Speech=>24000,Self::Navigation=>48000}}
    pub fn spf(self)->usize {match self {Self::Speech=>480,Self::Navigation=>960}}
    pub fn label(self)->&'static str {match self {Self::Speech=>"speechRecognition",Self::Navigation=>"default"}}
    fn format(self)->i64 {match self {Self::Speech=>1<<29,Self::Navigation=>1<<30}}
}
#[derive(Clone, Copy, PartialEq, Eq)]
enum Codec { Opus, Speech106, Eld, SpeechPcm, NavigationPcm48, NavigationPcm441 }

impl Codec {
    fn stream_type(self, kind: Kind) -> i64 {
        if self == Self::Speech106 { 106 } else { kind.stream_type() }
    }

    fn compression(self) -> i64 {
        match self {
            Self::Opus | Self::Speech106 => 32, Self::Eld => 8,
            Self::SpeechPcm | Self::NavigationPcm48 | Self::NavigationPcm441 => 1,
        }
    }

    fn rate(self, kind: Kind) -> u32 {
        match self { Self::NavigationPcm441 => 44_100, Self::Speech106 => 48_000, _ => kind.rate() }
    }

    fn mask(self, kind: Kind) -> i64 {
        match self {
            Self::Opus => kind.format(), Self::Speech106 => 1 << 30, Self::Eld => 1_i64 << 32, Self::SpeechPcm => 1 << 6,
            Self::NavigationPcm48 => 1 << 14, Self::NavigationPcm441 => 1 << 10,
        }
    }
    fn declared_mask(info: &Value, kind: Kind) -> i64 {
        crate::audio_formats::rows(info, kind.stream_type(), kind.label())
            .filter_map(|(_, row)| row.get("audioOutputFormats")?.as_int().filter(|bits| *bits >= 0))
            .fold(0, |mask, bits| mask | bits)
    }

    fn candidates(info: &Value, kind: Kind) -> impl Iterator<Item = Self> {
        let mask = Self::declared_mask(info, kind);
        // Keep already supported receivers on their existing compressed stream.
        let order: &[Self] = match kind {
            Kind::Navigation => &[Self::Eld, Self::Opus, Self::NavigationPcm48, Self::NavigationPcm441],
            Kind::Speech => &[Self::Opus, Self::SpeechPcm],
        };
        order.iter().copied().filter(move |codec| mask & codec.mask(kind) != 0)
    }

    fn frames(self, kind: Kind) -> usize {
        match self {
            Self::Speech106 => 960,
            Self::Eld => crate::call_aac_eld::SAMPLES_PER_AU,
            Self::NavigationPcm48 | Self::NavigationPcm441 => crate::audio_out::SAMPLES_PER_PACKET,
            _ => kind.spf(),
        }
    }

    fn select(info: &Value, kind: Kind) -> Option<Self> {
        Self::candidates(info, kind).next()
    }
}
pub(crate) fn speech106(info: &Value) -> bool {
    crate::mic_probe::independent_format(info).is_some() &&
        crate::audio_formats::rows(info, 106, Kind::Speech.label()).any(|(_, row)|
            row.get("audioOutputFormats").and_then(Value::as_int)
                .is_some_and(|mask| mask > 0 && mask & Codec::Speech106.mask(Kind::Speech) != 0))
}

pub(crate) fn speech100(info: &Value) -> bool { Codec::select(info, Kind::Speech).is_some() }

pub fn supports(info: &Value, kind: Kind) -> bool {
    Codec::select(info, kind).is_some() || kind == Kind::Speech && speech106(info)
}
#[derive(Clone, Copy)]
pub(crate) enum StreamWriteChecks<'a> {
    Navigation { setup: CheckedWrite<'a>, duck: CheckedWrite<'a> },
    SpeechTail(CheckedWrite<'a>),
}

pub(crate) struct OpenedStream {
    pub output: AudioOut,
    pub stream_id: i64,
    pub pending_duck: Option<PendingDuck>,
    pub close_state: CloseState,
}

pub(crate) async fn open(control:&Arc<RtspChannel>,factory:&Arc<dyn SocketProvider>,params:&AirplayParams,shared:&[u8;32],
    info:&Value,kind:Kind,checks:Option<StreamWriteChecks<'_>>,restore:VolumeRestore<'_>,cancel:impl Future<Output=()> + Send)->Result<OpenedStream,OpenError> {
    open_at(control,factory,&params.car_ip,params.airplay_port,shared,info,kind,checks,restore,cancel).await
}
pub(crate) async fn open_speech106(control: &Arc<RtspChannel>, factory: &Arc<dyn SocketProvider>,
    params: &AirplayParams, shared: &[u8; 32], info: &Value, check: CheckedWrite<'_>,
    cancel: impl Future<Output=()> + Send) -> Result<OpenedStream, OpenError> {
    open_codec_at(control, factory, &params.car_ip, params.airplay_port, shared, info, Kind::Speech,
        Codec::Speech106, Some(StreamWriteChecks::SpeechTail(check)), VolumeRestore::default(), false, cancel).await
}

fn latency_ms(info:&Value,kind:Kind, codec: Codec)->i64 {
    crate::airplay::output_audio_latency_ms(info, codec.stream_type(kind), kind.label(),
        [i64::from(codec.rate(kind)), 16, 1, codec.compression()], true)
        .unwrap_or(if kind == Kind::Navigation { DEFAULT_NAVIGATION_LATENCY_MS } else { 0 })
}

const DEFAULT_NAVIGATION_LATENCY_MS: i64 = 80;

fn box_navigation_latency_ms(info: &Value, codec: Codec) -> i64 {
    // xiap2 parseAudioFormats: the last matching output latency wins.
    // AltAudio rounds up to milliseconds and uses 80–350 ms for Opus/ELD.
    let micros = info.get("audioLatencies").and_then(Value::as_array).and_then(|rows| {
        rows.iter().rev().find_map(|row| {
            if ["type", "streamType"].into_iter().any(|key|
                    row.get(key).is_some_and(|v| !matches!(v.as_int(), Some(0 | 101))))
                || !row.get("audioType").is_none_or(|v| matches!(v.as_str(), Some("" | "default")))
                || [("sr", i64::from(codec.rate(Kind::Navigation))), ("ss", 16), ("ch", 1), ("ct", codec.compression())].into_iter().any(|(key, expected)|
                    row.get(key).is_some_and(|v| !v.as_int().is_some_and(|n| n == 0 || n == expected)))
            {
                return None;
            }
            row.get("outputLatencyMicros").and_then(Value::as_exact_int).filter(|&n| n >= 0)
        })
    });
    match micros {
        None => DEFAULT_NAVIGATION_LATENCY_MS,
        Some(0) => 0,
        Some(micros) => (micros.saturating_add(999) / 1000).clamp(DEFAULT_NAVIGATION_LATENCY_MS, 350),
    }
}

fn setup(kind:Kind,codec:Codec,id:i64,latency_ms:i64)->Vec<u8> {
    let mut stream = vec![
        ("type",Value::int(codec.stream_type(kind))),("streamConnectionID",Value::int(id)),
        ("audioFormat",Value::int(codec.mask(kind))),
        ("audioType",Value::str(kind.label())),
        ("audioLatencyMs", Value::int(latency_ms)),
    ];
    if codec == Codec::SpeechPcm {
        stream.push(("spf", Value::int(kind.spf() as i64)));
    } else if matches!(codec, Codec::NavigationPcm48 | Codec::NavigationPcm441) {
        stream.push(("spf", Value::int(crate::audio_out::SAMPLES_PER_PACKET as i64)));
    }
    bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(stream)]))]))
}
fn ack(reply:&RtspMessage)->Result<(),String> {
    crate::resource_trace::validate_ack("AUX_AUDIO",reply)
}
fn check_status(v:&Value)->Result<(),String>{
    match v.get("status"){None|Some(Value::Int(0))=>Ok(()),_=>Err("invalid/rejected stream business status".into())}
}
fn response(reply:&RtspMessage,kind:Kind,codec:Codec,id:i64)->Result<(u16,Option<u16>,Option<i64>),String> {
    checked_output(reply, codec.stream_type(kind), kind.label(), codec.mask(kind), id,
        (kind == Kind::Navigation || codec == Codec::Speech106).then_some(codec))
}
pub(crate) fn output_response(reply: &RtspMessage, stream_type: i64, role: &str, mask: i64, id: i64)
    -> Result<(u16, Option<u16>), String> {
    checked_output(reply, stream_type, role, mask, id, None).map(|(data, control, _)| (data, control))
}
fn checked_output(reply: &RtspMessage, stream_type: i64, role: &str, mask: i64, id: i64, codec: Option<Codec>)
    -> Result<(u16, Option<u16>, Option<i64>), String> {
    ack(reply)?;
    let value=bplist::parse_rtsp(&reply.body).map_err(|e|format!("invalid SETUP plist: {e:?}"))?;
    let stream=crate::screen_session::setup_stream::select_audio(&value,stream_type,id,false)?;
    check_status(stream)?;
    for (field,expected) in [("streamConnectionID",id),("audioFormat",mask)] {
        if let Some(actual)=stream.get(field){if actual.as_int()!=Some(expected){return Err(format!("SETUP {field} mismatch"));}}
    }
    if let Some(actual)=stream.get("audioType"){if actual.as_str()!=Some(role){return Err("SETUP audioType mismatch".into());}}
    // Both PCM fallbacks use type 101. Even without an audioFormat echo,
    // an explicit clock or packet size must describe this attempt.
    if let Some(codec) = codec {
        if codec == Codec::Speech106 && stream.get("input").is_some_and(|v| v.as_bool() != Some(false)) {
            return Err("type106 SETUP input mismatch".into());
        }
        let kind = if codec == Codec::Speech106 { Kind::Speech } else { Kind::Navigation };
        for (field, expected) in [("sr", i64::from(codec.rate(kind))), ("spf", codec.frames(kind) as i64),
            ("ct", codec.compression())] {
            if stream.get(field).is_some_and(|v| v.as_exact_int() != Some(expected)) {
                return Err(format!("type{stream_type} SETUP {field} mismatch"));
            }
        }
    }
    let data = stream.get("dataPort").and_then(crate::airplay::valid_port).ok_or("SETUP missing/invalid dataPort")?;
    let control = crate::airplay::optional_control_port(stream)?;
    Ok((data, control, stream.get("streamConnectionID").and_then(Value::as_int)))
}
fn gain_command(enabled: bool) -> Vec<u8> {
    // xiap2 0x41bc0/0x42188: values are command parameters, not RTSP headers.
    bplist::encode(&Value::dict(vec![("type",Value::str(if enabled{"duckAudio"}else{"unduckAudio"})),
        ("params",Value::dict(vec![("durationMs",Value::real(DUCK_RAMP_MS as f64)),("volume",Value::real(if enabled{-12.0}else{0.2}))]))]))
}
fn gain_ack(control: &RtspChannel, reply: &RtspMessage, enabled: bool, phase: &str) -> Result<(), RequestError> {
    let result = ack(reply).map_err(RequestError::Rejected);
    crate::emit_log(&format!("NAV-VOLUME: RTSP#{} cseq={:?} phase={phase} duck={enabled} acknowledged={} monoNs={}",
        control.trace_id(), reply.cseq(), result.is_ok(), crate::timing::monotonic_nanos()));
    result
}
async fn duck(control:&RtspChannel,enabled:bool,check:Option<CheckedWrite<'_>>,phase:&str)->Result<(),RequestError> {
    let reply=control.request_plist_while("POST","/command",&gain_command(enabled),GAIN_TIMEOUT,check).await?;
    gain_ack(control, &reply, enabled, phase)
}

pub(crate) struct PendingDuck {
    reply: crate::rtsp::DeferredReply,
    deadline: tokio::time::Instant,
    pub(crate) superseded: Arc<AtomicBool>,
    stream_id: i64,
}

impl PendingDuck {
    pub(crate) fn poll(&self, control: &RtspChannel) -> Option<bool> {
        if self.superseded.load(Ordering::Acquire) {
            Some(false)
        } else if let Some(reply) = self.reply.take_reply() {
            let rejected = reply.received_at <= self.deadline.into_std()
                && gain_ack(control, &reply, true, &format!("after_setup_late navStream={}", self.stream_id)).is_err();
            Some(rejected)
        } else if tokio::time::Instant::now() >= self.deadline {
            crate::emit_log(&format!("NAV-VOLUME: RTSP#{} phase=after_setup navStream={} duck ACK timed out after write", control.trace_id(), self.stream_id));
            Some(false)
        } else { None }
    }
}

async fn duck_after_setup(control: &RtspChannel, stream_id: i64, check: Option<CheckedWrite<'_>>,
    restore: VolumeRestore<'_>, cancel: Pin<&mut (dyn Future<Output = ()> + Send)>) -> (Result<Option<PendingDuck>, RequestError>, bool) {
    let phase = format!("after_setup navStream={stream_id}");
    if restore.box_navigation {
        let (result, started) = restore.change_gain(control, true, &phase, check, GainWait::Until(cancel, None)).await;
        return (result.map(|()| None), started);
    }
    let reply = control.deferred_reply();
    let (result, started) = restore.change_gain(control, true, &phase, check, GainWait::FollowDuck(cancel, &reply)).await;
    if matches!(result, Err(RequestError::ReplyTimeout(_))) && reply.pending() {
        crate::emit_log(&format!("NAV-VOLUME: RTSP#{} phase={phase} duck ACK pending after write", control.trace_id()));
        (Ok(Some(PendingDuck { reply, deadline: tokio::time::Instant::now() + GAIN_TIMEOUT,
            superseded: Arc::new(AtomicBool::new(false)), stream_id })), started)
    } else {
        (result.map(|()| None), started)
    }
}

async fn open_at(control:&Arc<RtspChannel>,factory:&Arc<dyn SocketProvider>,host:&str,port:u16,shared:&[u8;32],
    info:&Value,kind:Kind,checks:Option<StreamWriteChecks<'_>>,restore:VolumeRestore<'_>,cancel:impl Future<Output=()> + Send)->Result<OpenedStream,OpenError> {
    let mut candidates = Codec::candidates(info, kind);
    let mut codec = candidates.next()
        .ok_or_else(|| OpenError::before_write(format!("{} output format unsupported", kind.label()), false))?;
    tokio::pin!(cancel);
    loop {
        let next = if kind == Kind::Navigation { candidates.next() } else { None };
        let result = open_codec_at(control, factory, host, port, shared, info, kind, codec, checks, restore,
            next.is_some(), cancel.as_mut()).await;
        let (Err(error), Some(next)) = (&result, next) else { return result; };
        if !error.retry_format || !error.cleanup_confirmed || error.withdrawn { return result; }
        tokio::select! {
            biased;
            _ = cancel.as_mut() => return Err(OpenError::before_write("navigation superseded before format fallback".into(), true)),
            _ = std::future::ready(()) => {}
        }
        crate::emit_log(&format!("NAV-SETUP: RTSP#{} format fallback {:#x} -> {:#x}: {}",
            control.trace_id(), codec.mask(kind), next.mask(kind), error.message));
        codec = next;
    }
}

pub(crate) fn format_rejected(reply: &RtspMessage) -> bool {
    reply.first_line.starts_with("RTSP/") && matches!(reply.status(), 400 | 415 | 451 | 461) &&
        (reply.body.is_empty() || bplist::parse_rtsp(&reply.body).is_ok_and(|body| {
            body.as_dict().is_some() && body.get("status").is_none_or(|status| status.as_int().is_some_and(|code| code != 0))
                && ["streams", "dataPort", "controlPort", "streamConnectionID"]
                .into_iter().all(|key| body.get(key).is_none())
        }))
}

async fn open_codec_at(control:&Arc<RtspChannel>,factory:&Arc<dyn SocketProvider>,host:&str,port:u16,shared:&[u8;32],
    info:&Value,kind:Kind,codec:Codec,checks:Option<StreamWriteChecks<'_>>,restore:VolumeRestore<'_>,
    allow_format_fallback:bool,cancel:impl Future<Output=()> + Send)->Result<OpenedStream,OpenError> {
    let before_write = OpenError::before_write;
    let (setup_check, duck_check) = match checks {
        Some(StreamWriteChecks::Navigation { setup, duck }) => (Some(setup), Some(duck)),
        Some(StreamWriteChecks::SpeechTail(setup)) => (Some(setup), None),
        None => (None, None),
    };
    let speech_tail = matches!(checks, Some(StreamWriteChecks::SpeechTail(_)));
    // Verify the actual local component before ducking or allocating a receiver stream.
    enum Encoder { Opus(crate::opus_encode::OpusEncoder), Eld(crate::navigation_eld::NavigationEncoder), SpeechPcm, NavigationPcm }
    let encoder = match codec {
        Codec::Eld => Encoder::Eld(crate::navigation_eld::NavigationEncoder::new()
            .map_err(|e| OpenError { retry_format: allow_format_fallback,
                ..before_write(format!("navigation AAC-ELD preflight: {e}"), false) })?),
        Codec::Opus | Codec::Speech106 => Encoder::Opus(crate::opus_encode::OpusEncoder::new(codec.rate(kind), codec.frames(kind))
            .map_err(|e| OpenError { retry_format: allow_format_fallback || codec == Codec::Speech106,
                ..before_write(format!("Opus preflight: {e}"), false) })?),
        Codec::SpeechPcm => Encoder::SpeechPcm,
        Codec::NavigationPcm48 | Codec::NavigationPcm441 => Encoder::NavigationPcm,
    };
    let id=crate::airplay::random_positive_i64();
    let latency_ms = if restore.box_navigation { box_navigation_latency_ms(info, codec) } else { latency_ms(info, kind, codec) };
    let body = setup(kind, codec, id, latency_ms);
    let stream_type = codec.stream_type(kind);
    if codec == Codec::Speech106 {
        crate::emit_log(&format!("AUX-AUDIO: RTSP#{} speechRecognition type=106 id={id} Opus 48000Hz SPF960 latencyMs={latency_ms} media_retained=true", control.trace_id()));
    }
    let audio_uri = crate::rtsp_uri::audio_uri(host, port);
    let uri = if restore.box_navigation { control.absolute_session_uri().unwrap_or(&audio_uri) } else { &audio_uri };
    if restore.box_navigation {
        crate::emit_log(&format!("AUX-AUDIO: RTSP#{} BMW AltAudio request type=101 audioType=default audioFormat={:#x} audioLatencyMs={latency_ms:?}",
            control.trace_id(), codec.mask(kind)));
    }
    let mut phone_setup_written = false;
    let new_overlay_revision = std::sync::OnceLock::new();
    let receiver_handles_gain = kind == Kind::Navigation && !restore.phone_handles_gain;
    let box_duck_before_setup = receiver_handles_gain && restore.box_navigation;
    tokio::pin!(cancel);
    let mut duck_started = false;
    if box_duck_before_setup {
        let phase = format!("before_setup navStream={id}");
        let (duck, started) = restore.change_gain(control, true, &phase, duck_check, GainWait::Until(cancel.as_mut(), None)).await;
        duck_started = started;
        if let Err(error) = duck {
            let withdrawn = matches!(error, RequestError::Withdrawn);
            if !duck_started {
                return Err(before_write(format!("duck failed before SETUP: {error}"), withdrawn));
            }
            let mut cleanup_state = CloseState { torn_down: true, ..CloseState::default() };
            let cleanup = close(control, kind, &mut cleanup_state, restore).await;
            return Err(OpenError {
                message: format!("duck failed before SETUP: {error}; cleanup={cleanup:?}"),
                withdrawn,
                cleanup_confirmed: cleanup.is_ok(),
                cleanup_state,
                retry_format: false,
            });
        }
    }
    let (reply, setup_started) = if restore.phone_handles_gain {
        crate::emit_log(&format!("NAV-VOLUME: RTSP#{} phase=start navStream={id} gain_owner=phone",control.trace_id()));
        let _command = restore.command().await;
        let started = AtomicBool::new(false);
        let checked = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
            if !restore.can_write(control.trace_id(), true) { return None; }
            let mut track = || {
                let result = write();
                if matches!(result, Ok(n) if n > 0) && !started.swap(true, Ordering::Relaxed) {
                    if !restore.retained_navigation {
                        let track_revision = allow_format_fallback && restore.restores_realtime_gain() && !restore.has_pending_restore();
                        restore.observe_overlay(control.trace_id(), restore.restores_realtime_gain());
                        if track_revision {
                            if let Some(revision) = restore.pending_revision(control.trace_id()) {
                                let _ = new_overlay_revision.set(revision);
                            }
                        }
                    }
                }
                result
            };
            match setup_check { Some(check) => check(&mut track), None => control.while_session_live(track) }
        };
        let reply = if restore.retained_navigation {
            control.request_plist_until("SETUP", uri, &body, Duration::from_secs(8),
                &checked, cancel.as_mut(), None).await.0
        } else {
            control.request_plist_while("SETUP", uri, &body, Duration::from_secs(8), Some(&checked)).await
        };
        phone_setup_written = started.into_inner();
        (reply, phone_setup_written)
    } else if receiver_handles_gain || speech_tail {
        let session_live = |write: &mut dyn FnMut() -> std::io::Result<usize>| control.while_session_live(write);
        control.request_plist_until("SETUP", uri, &body, Duration::from_secs(8),
            setup_check.unwrap_or(&session_live), cancel.as_mut(), None).await
    } else {
        (control.request_plist_while("SETUP", uri, &body, Duration::from_secs(8), setup_check).await, false)
    };
    if codec == Codec::Speech106 {
        let status = reply.as_ref().ok().map(RtspMessage::status);
        crate::emit_log(&format!("AUX-AUDIO: RTSP#{} type=106 id={id} SETUP started={setup_started} status={status:?}", control.trace_id()));
    }
    if kind == Kind::Navigation {
        let cseq = reply.as_ref().ok().and_then(RtspMessage::cseq);
        let status = reply.as_ref().ok().map(RtspMessage::status);
        crate::emit_log(&format!("NAV-SETUP: RTSP#{} navStream={id} cseq={cseq:?} rtsp_status={status:?} setup_started={setup_started} audioFormat={:#x} audioLatencyMs={latency_ms} monoNs={} receiver_audio=unknown",
            control.trace_id(), codec.mask(kind), crate::timing::monotonic_nanos()));
    }
    let mut withdrawn = matches!(reply, Err(RequestError::Withdrawn));
    let setup_unwritten = withdrawn && !setup_started;
    if ((receiver_handles_gain && !box_duck_before_setup) || restore.retained_navigation || speech_tail) && setup_unwritten {
        return Err(before_write(RequestError::Withdrawn.to_string(), true));
    }
    if allow_format_fallback && reply.as_ref().is_ok_and(format_rejected) {
        let status = reply.as_ref().unwrap().status();
        // BMW AltAudio may already have ducked before SETUP. Restore it even
        // when cancellation prevents the next format from ever starting.
        let mut cleanup_state = CloseState { no_duck: !duck_started, ..CloseState::default() };
        if !duck_started { cleanup_state.confirm_gain_restored(); }
        let cleanup = close(control, kind, &mut cleanup_state, restore.with_retained_navigation(true)).await;
        if cleanup.is_ok() {
            if let Some(&revision) = new_overlay_revision.get() {
                restore.clear_revision(control.trace_id(), Some(revision));
            }
        }
        return Err(OpenError {
            message: format!("navigation SETUP rejected status={status}; cleanup={cleanup:?}"),
            withdrawn: false,
            cleanup_confirmed: cleanup.is_ok(),
            cleanup_state,
            retry_format: true,
        });
    }
    let mut cleanup_state = CloseState { torn_down: setup_unwritten, ..CloseState::default() };
    let rejected_106 = codec == Codec::Speech106 && reply.as_ref().is_ok_and(format_rejected);
    if codec == Codec::Speech106 { cleanup_state.target = CloseTarget::Speech106(id); }
    else if speech_tail { cleanup_state.target = CloseTarget::SpeechTail(id); }
    let result: Result<AudioOut, String> = (|| {
        let reply=reply.map_err(|e|e.to_string())?;
        let (data_port,control_port,echoed_id)=response(&reply,kind,codec,id)?;
        // Capture the receiver's accepted scope before local socket setup or ducking can fail.
        if !speech_tail {
            if let Some(id) = echoed_id { cleanup_state.target = CloseTarget::Echoed(id); }
        }
        control.udp_media.set(stream_type, true);
        let data=factory.open_udp(host,data_port).ok_or("cannot open audio data socket")?;
        let sync = match control_port {
            Some(port) => match factory.open_udp(host, port) {
                Some(socket) => Some(socket),
                None => {
                    crate::audio_diagnostics::D4Trace::start(control.trace_id(), id, stream_type as u8, port, false);
                    return Err("cannot open audio control socket".into());
                }
            },
            None => None,
        };
        crate::traffic_qos::configure_audio(&data, "aux_rtp", true, control.trace_id(), id);
        if let Some(socket) = &sync {
            crate::traffic_qos::configure_audio(socket, "aux_rtcp", true, control.trace_id(), id);
        }
        let key = crate::airplay::stream_key(shared,id as u64);
        let mut output = AudioOut::new(data, sync, key, stream_type as u8);
        match encoder {
            Encoder::Opus(encoder) => output.install_opus(encoder),
            Encoder::Eld(encoder) => output.navigation_eld = Some(encoder),
            Encoder::SpeechPcm => output.install_speech_pcm(),
            Encoder::NavigationPcm => output.install_navigation_pcm(codec.rate(kind)),
        }
        output.observe_d4(control.trace_id(), id, control_port.unwrap_or(0));
        Ok(output)
    })();
    let mut pending_duck = None;
    let result = match result {
        Ok(out) if receiver_handles_gain && !box_duck_before_setup => {
            let (duck, started) = duck_after_setup(control, id, duck_check, restore, cancel.as_mut()).await;
            duck_started = started;
            match duck {
                Ok(late) => { pending_duck = late; Ok(out) }
                Err(error) => {
                    withdrawn = matches!(error, RequestError::Withdrawn);
                    Err(format!("duck failed after SETUP: {error}"))
                }
            }
        }
        result => result,
    };
    match result {
        Ok(output) => Ok(OpenedStream { output, stream_id: id, pending_duck, close_state: cleanup_state }),
        // Even a malformed 200 or lost reply may have allocated a receiver stream.
        Err(error)=>{
            if (receiver_handles_gain || restore.retained_navigation) && !duck_started {
                cleanup_state.no_duck = true;
                cleanup_state.confirm_gain_restored();
            }
            if restore.retained_navigation || phone_setup_written && restore.restores_realtime_gain() {
                // The lane owns both teardown and the guarded post-teardown volume
                // restore. Doing the teardown here would hide it from that path.
                return Err(OpenError { message: format!("{} SETUP failed: {error}", kind.label()),
                    withdrawn, cleanup_confirmed: false,
                    cleanup_state, retry_format: false });
            }
            if setup_unwritten { cleanup_state.restored_after_teardown = true; }
            let cleanup=close(control,kind,&mut cleanup_state,restore).await;
            Err(OpenError{message:format!("{} type={stream_type} SETUP failed: {error}; cleanup={cleanup:?}",kind.label()),withdrawn,cleanup_confirmed:cleanup.is_ok(),cleanup_state,retry_format:rejected_106})
        }
    }
}
pub async fn close(control:&Arc<RtspChannel>,kind:Kind,state:&mut CloseState,restore:VolumeRestore<'_>)->Result<(),String> {
    close_before_next_prompt(control, kind, state, restore, std::future::pending(), None).await
}

struct CleanupUnduck {
    reply: Pin<Box<dyn Future<Output = Result<(), RequestError>> + Send>>,
    written: oneshot::Receiver<()>,
    supersede: oneshot::Sender<()>,
}

impl CleanupUnduck {
    fn start(control: &Arc<RtspChannel>, restore: VolumeRestore<'_>, phase: &'static str, confirms_restore: bool) -> Self {
        let (written, write_finished) = oneshot::channel();
        let (supersede, superseded) = oneshot::channel();
        let channel = control.clone();
        let receiver = restore.receiver.map(str::to_owned);
        let unscoped = VolumeRestore { receiver: None, ..restore };
        let reply = Box::pin(async move {
            let restore = VolumeRestore { receiver: receiver.as_deref(), ..unscoped };
            let wait = GainWait::SignalWrite { written, superseded, confirms_restore };
            restore.change_gain(&channel, false, phase, None, wait).await.0
        });
        Self { reply, written: write_finished, supersede }
    }

    async fn wait(mut self, next: Pin<&mut impl Future<Output = ()>>) -> (Result<(), RequestError>, bool) {
        tokio::select! {
            biased;
            result = &mut self.reply => (result, false),
            Ok(()) = &mut self.written => self.wait_after_write(next).await,
        }
    }

    async fn wait_after_write(mut self, next: Pin<&mut impl Future<Output = ()>>) -> (Result<(), RequestError>, bool) {
        tokio::select! {
            biased;
            result = &mut self.reply => (result, false),
            _ = next => {
                tokio::select! {
                    biased;
                    result = &mut self.reply => (result, false),
                    _ = tokio::time::sleep(NEXT_PROMPT_UNDUCK_GRACE) => {
                        if self.supersede.send(()).is_ok() {
                            crate::callback_context::spawn(self.reply);
                            (Ok(()), true)
                        } else {
                            (self.reply.await, false)
                        }
                    },
                }
            },
        }
    }

}

pub(crate) async fn close_before_next_prompt(control: &Arc<RtspChannel>, kind: Kind, state: &mut CloseState,
    restore: VolumeRestore<'_>, next_prompt: impl Future<Output = ()> + Send,
    retained_gain_check: Option<CheckedWrite<'_>>) -> Result<(), String> {
    tokio::pin!(next_prompt);
    let mut prompt_ready = false;
    let next = std::future::poll_fn(|cx| {
        if !prompt_ready { prompt_ready = next_prompt.as_mut().poll(cx).is_ready(); }
        if prompt_ready { std::task::Poll::Ready(()) } else { std::task::Poll::Pending }
    });
    tokio::pin!(next);
    let already_torn_down = state.torn_down;
    let target = state.target;
    let teardown = async {
        if !matches!(target, CloseTarget::SpeechTail(_) | CloseTarget::Speech106(_)) { control.udp_media.set(kind.stream_type(), false); }
        if already_torn_down { return Ok(None); }
        let (body, timeout) = match target {
            CloseTarget::Speech106(id) => (crate::mic_probe::teardown(106, id), Duration::from_secs(1)),
            CloseTarget::SpeechTail(id) => (crate::mic_probe::teardown(kind.stream_type(), id), Duration::from_secs(1)),
            CloseTarget::Echoed(id) => (crate::mic_probe::teardown(kind.stream_type(), id), Duration::from_secs(3)),
            CloseTarget::ByType => (bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
                ("type", Value::int(kind.stream_type())),
            ])]))])), Duration::from_secs(3)),
        };
        let reply = control.request("TEARDOWN", "/", &body, "application/x-apple-binary-plist", &[], timeout)
            .await.map_err(|error| error.to_string())?;
        match target {
            CloseTarget::Speech106(id) => {
                crate::airplay::validate_scoped_audio_teardown(&reply, 106, id, kind.label())?;
                control.udp_media.set(106, false);
                crate::emit_log(&format!("AUX-AUDIO: RTSP#{} type=106 id={id} TEARDOWN confirmed", control.trace_id()));
            }
            CloseTarget::SpeechTail(id) => {
                crate::mic_probe::speech_teardown_ack(&reply, kind.stream_type(), id)?;
                control.udp_media.set(kind.stream_type(), false);
            }
            CloseTarget::Echoed(id) => crate::airplay::validate_scoped_audio_teardown(&reply, kind.stream_type(), id, kind.label())?,
            CloseTarget::ByType if kind == Kind::Navigation && (restore.box_navigation || restore.retained_navigation) =>
                crate::airplay::validate_realtime_teardown(&reply, kind.stream_type())?,
            CloseTarget::ByType => ack(&reply)?,
        }
        restore.release_overlay(control.trace_id());
        Ok::<_, String>(Some((tokio::time::Instant::now(), crate::timing::monotonic_at(reply.received_at), reply.cseq())))
    };
    let mut advanced = false;
    let (unduck, teardown) = if kind == Kind::Navigation && !restore.phone_handles_gain && !state.unducked {
        if let Some(check) = retained_gain_check {
            // Retire the overlay even when a live call currently forbids gain changes.
            let unduck = restore.change_gain(control, false, "retained_teardown", Some(check), GainWait::Ack).await.0;
            (unduck, teardown.await)
        } else if restore.box_navigation {
            let unduck = restore.unduck(control, "before_teardown").await;
            (unduck, teardown.await)
        } else {
            let mut gain = CleanupUnduck::start(control, restore, "before_teardown", !restore.after_teardown);
            if state.torn_down {
                let (unduck, superseded) = gain.wait(next.as_mut()).await;
                advanced = superseded;
                (unduck, Ok(None))
            } else {
                // Keep command order on the wire without waiting for the gain reply.
                tokio::pin!(teardown);
                tokio::select! {
                    biased;
                    result = &mut gain.reply => (result, teardown.await),
                    Ok(()) = &mut gain.written => tokio::select! {
                        biased;
                        result = &mut gain.reply => (result, teardown.await),
                        retired = &mut teardown => {
                            let unduck = if retired.is_ok() {
                                let (unduck, superseded) = gain.wait_after_write(next.as_mut()).await;
                                advanced = superseded;
                                unduck
                            } else { gain.reply.await };
                            (unduck, retired)
                        }
                    }
                }
            }
        }
    } else {
        (Ok(()), teardown.await)
    };
    if let Ok(Some((torn_down_at, ack_ns, cseq))) = teardown {
        state.torn_down = true;
        state.confirmed_teardown = Some((ack_ns, cseq));
        let ready_at = torn_down_at + Duration::from_millis(DUCK_RAMP_MS);
        if !state.no_duck && (restore.wait_for_pcm_overlay || restore.restores_realtime_gain()) {
            restore.defer(control.trace_id(), ready_at);
        }
        if !state.no_duck && restore.wait_for_pcm_overlay {
            state.post_teardown_ready_at = Some(ready_at);
            crate::emit_log(&format!("NAV-VOLUME: RTSP#{} phase=pcm_overlay_settle wait_ms={DUCK_RAMP_MS} monoNs={}",
                control.trace_id(), crate::timing::monotonic_nanos()));
        }
    }
    if advanced {
        // The successor owns volume changes from this point. The older worker
        // can still record its ACK, but has no remaining writes.
        return Ok(());
    }
    if unduck.is_ok() {state.unducked=true;}
    // MGU dispatches Overlay release and the volume ramp separately. Give the
    // selected media paths one ramp interval after the ACK before reasserting gain.
    let after = if state.torn_down && restore.after_teardown && !state.restored_after_teardown {
        if let Some(ready_at) = state.post_teardown_ready_at {
            tokio::select! {
                biased;
                _ = control.wait_for_session_end() => return Err("session ended before post-teardown volume restore".into()),
                _ = tokio::time::sleep_until(ready_at) => (),
            }
            state.post_teardown_ready_at = None;
        }
        let result = if restore.phone_handles_gain { Ok(()) } else {
            let (result, superseded) = CleanupUnduck::start(control, restore, "after_teardown", true).wait(next.as_mut()).await;
            if superseded { return Ok(()); }
            result
        };
        if result.is_ok() { state.restored_after_teardown = true; state.unducked = true; }
        result
    } else { Ok(()) };
    if state.unducked && state.torn_down && (!restore.after_teardown || state.restored_after_teardown) {
        if !restore.phone_handles_gain && !state.no_duck { restore.clear(control.trace_id()); }
        Ok(())
    } else { Err(format!("unduck={unduck:?}; teardown={teardown:?}; post_teardown={after:?}")) }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::{net::{TcpListener,TcpStream,UdpSocket},io::{AsyncReadExt,AsyncWriteExt}};
    struct Factory {fail:bool}
    impl SocketProvider for Factory {
        fn open_tcp(&self,_:&str,_:u16,_:u32)->Option<TcpStream>{None}
        fn open_udp(&self,host:&str,port:u16)->Option<UdpSocket>{
            if self.fail{return None;}
            let s=std::net::UdpSocket::bind("127.0.0.1:0").ok()?;s.connect((host,port)).ok()?;s.set_nonblocking(true).ok()?;UdpSocket::from_std(s).ok()
        }
    }
    fn info(kind:Kind)->Value {Value::dict(vec![
        ("audioFormats",Value::array(vec![Value::dict(vec![("type",Value::int(kind.stream_type())),("audioType",Value::str(kind.label())),("audioOutputFormats",Value::int(kind.format()))])])),
        ("audioLatencies",Value::array(vec![Value::dict(vec![("type",Value::int(kind.stream_type())),("audioType",Value::str(kind.label())),("outputLatencyMicros",Value::int(98000))])]))])}
    async fn next(peer:&mut TcpStream,buf:&mut Vec<u8>)->RtspMessage {
        tokio::time::timeout(Duration::from_secs(2),async {loop {
            if let Some(m)=crate::rtsp::parse_rtsp_messages(buf).unwrap().into_iter().next(){return m;}
            let mut b=[0;4096];let n=peer.read(&mut b).await.unwrap();assert!(n>0);buf.extend_from_slice(&b[..n]);
        }}).await.unwrap()
    }
    async fn reply(peer:&mut TcpStream,m:&RtspMessage,value:Option<Value>){
        let body=value.map(|v|bplist::encode(&v)).unwrap_or_default();
        peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n",m.cseq().unwrap(),body.len()).as_bytes()).await.unwrap();peer.write_all(&body).await.unwrap();
    }
    async fn channel()->(Arc<RtspChannel>,TcpStream){
        let listener=TcpListener::bind("127.0.0.1:0").await.unwrap();let stream=TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();let(peer,_)=listener.accept().await.unwrap();let(r,w)=stream.into_split();let(c,_)=RtspChannel::spawn(r,w,None);(c,peer)
    }
    #[tokio::test]
    async fn navigation_retries_declared_opus_only_after_a_confirmed_rejection_cleanup() {
        async fn gain(peer: &mut TcpStream, buf: &mut Vec<u8>, expected: &str) {
            let request = next(peer, buf).await;
            assert_eq!(bplist::parse(&request.body).unwrap().get("type").and_then(Value::as_str), Some(expected));
            reply(peer, &request, None).await;
        }
        for pre_duck in [true, false] {
            for (cleanup_ok, superseded, reject_restore) in [
                (true, false, false), (false, false, false), (true, true, false), (true, false, true),
            ] {
                if reject_restore && !pre_duck { continue; }
                let (control, mut peer) = channel().await;
                let factory: Arc<dyn SocketProvider> = Arc::new(Factory { fail: false });
                let (cancel, cancelled) = oneshot::channel();
                let restore = VolumeRestore {
                    receiver: reject_restore.then_some("bt_0200000000F8"), ..VolumeRestore::default()
                }.with_retained_navigation(!pre_duck).with_box_navigation(pre_duck);
                let session = control.clone();
                let task = tokio::spawn(async move {
                    let info = Value::dict(vec![("audioFormats", Value::array(vec![Value::dict(vec![
                        ("type", Value::int(101)), ("audioType", Value::str("default")),
                        ("audioOutputFormats", Value::int((1_i64 << 30) | (1_i64 << 32))),
                    ])]))]);
                    open_at(&control, &factory, "127.0.0.1", 7000, &[7; 32], &info, Kind::Navigation,
                        None, restore, async { let _ = cancelled.await; }).await
                });
                let mut buf = Vec::new();
                if pre_duck { gain(&mut peer, &mut buf, "duckAudio").await; }
                let first = next(&mut peer, &mut buf).await;
                let body = bplist::parse(&first.body).unwrap();
                let eld = &body.get("streams").unwrap().as_array().unwrap()[0];
                assert_eq!(eld.get("audioFormat").and_then(Value::as_int), Some(1_i64 << 32));
                peer.write_all(format!("RTSP/1.0 415 Unsupported Media Type\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n",
                    first.cseq().unwrap()).as_bytes()).await.unwrap();
                if reject_restore {
                    let gain = next(&mut peer, &mut buf).await;
                    assert_eq!(bplist::parse(&gain.body).unwrap().get("type").and_then(Value::as_str), Some("unduckAudio"));
                    peer.write_all(format!("RTSP/1.0 500 Error\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n",
                        gain.cseq().unwrap()).as_bytes()).await.unwrap();
                } else if pre_duck { gain(&mut peer, &mut buf, "unduckAudio").await; }
                let teardown = next(&mut peer, &mut buf).await;
                assert!(teardown.first_line.starts_with("TEARDOWN "));
                let retired = bplist::parse(&teardown.body).unwrap();
                assert!(retired.get("streams").unwrap().as_array().unwrap()[0].get("streamConnectionID").is_none());
                if superseded { cancel.send(()).unwrap(); }
                reply(&mut peer, &teardown, (!cleanup_ok).then(|| Value::dict(vec![("dataPort", Value::int(5555))]))).await;
                if reject_restore {
                    let mut error = task.await.unwrap().err().unwrap();
                    assert!(!error.cleanup_confirmed && restore.has_pending_restore());
                    assert!(error.cleanup_state.torn_down && !error.cleanup_state.unducked);
                    // Retry only the unacknowledged gain change, never SETUP or TEARDOWN.
                    let retry = close(&session, Kind::Navigation, &mut error.cleanup_state, restore);
                    let (result, ()) = tokio::join!(retry, gain(&mut peer, &mut buf, "unduckAudio"));
                    result.unwrap();
                    assert!(!restore.has_pending_restore());
                    continue;
                }
                if !cleanup_ok {
                    assert!(!task.await.unwrap().err().unwrap().cleanup_confirmed);
                    continue;
                }
                if superseded {
                    let error = task.await.unwrap().err().unwrap();
                    assert!(error.withdrawn && error.cleanup_confirmed);
                    continue;
                }
                if pre_duck { gain(&mut peer, &mut buf, "duckAudio").await; }
                let second = next(&mut peer, &mut buf).await;
                assert!(second.first_line.starts_with("SETUP "));
                let body = bplist::parse(&second.body).unwrap();
                let opus = &body.get("streams").unwrap().as_array().unwrap()[0];
                assert_eq!(opus.get("audioFormat").and_then(Value::as_int), Some(1_i64 << 30));
                assert_ne!(opus.get("streamConnectionID"), eld.get("streamConnectionID"));
                reply(&mut peer, &second, Some(Value::dict(vec![("streams", Value::array(vec![
                    Value::dict(vec![("type", Value::int(101)), ("dataPort", Value::int(5555))]),
                ]))]))).await;
                if !pre_duck { gain(&mut peer, &mut buf, "duckAudio").await; }
                assert_eq!(task.await.unwrap().unwrap().output.codec_name(), "OPUS");
            }
        }
    }
    #[tokio::test]
    async fn id85_recovers_an_interrupted_volume_restore_only_for_the_same_receiver() {
        let restore = VolumeRestore { after_teardown: true, receiver: Some("bt_0200000000A1"), ..VolumeRestore::default() };
        let (old, old_peer) = channel().await;
        restore.mark(old.trace_id());
        drop(old_peer);
        let (new, mut peer) = channel().await;
        let modes = parking_lot::Mutex::new(crate::modes::Modes::initial());
        assert!(modes.lock().audio_can_send());
        let other = VolumeRestore { receiver: Some("bt_0200000000a2"), ..restore };
        other.recover_on_reconnect(&new, &modes).await;
        restore.recover_on_reconnect(&old, &modes).await;
        let receiver_owned = parking_lot::Mutex::new(crate::modes::Modes::box_initial());
        assert!(tokio::time::timeout(Duration::from_millis(30), restore.recover_on_reconnect(&new, &receiver_owned)).await.is_err());
        let mut call_modes = crate::modes::Modes::box_initial();
        let (call, lease) = call_modes.call_audio_begin().unwrap();
        assert!(call_modes.commit_call_audio(&call));
        assert!(call_modes.enable_call_audio(&lease));
        assert!(call_modes.audio_can_send());
        let active_call = parking_lot::Mutex::new(call_modes);
        assert!(tokio::time::timeout(Duration::from_millis(30), restore.recover_on_reconnect(&new, &active_call)).await.is_err());
        assert!(tokio::time::timeout(Duration::from_millis(30), peer.read_u8()).await.is_err());

        let mut buffer = Vec::new();
        let expect_restore = async {
            let request = next(&mut peer, &mut buffer).await;
            assert_eq!(bplist::parse(&request.body).unwrap().get("type").and_then(Value::as_str), Some("unduckAudio"));
            reply(&mut peer, &request, None).await;
        };
        tokio::join!(restore.recover_on_reconnect(&new, &modes), expect_restore);
        assert!(!RECEIVER_VOLUME.lock()["bt_0200000000a1"].restore_pending);
        restore.recover_on_reconnect(&new, &modes).await;
        assert!(tokio::time::timeout(Duration::from_millis(30), peer.read_u8()).await.is_err());
    }

    #[tokio::test]
    async fn rejected_buffered_navigation_preserves_the_previous_session_restore() {
        let restore = VolumeRestore {
            receiver: Some("bt_0200000000FA"), after_teardown: true,
            media_type: Some(103), phone_handles_gain: true, ..VolumeRestore::default()
        };
        let (old, _peer) = channel().await;
        let (new, mut peer) = channel().await;
        restore.mark(old.trace_id());
        let modes = parking_lot::Mutex::new(crate::modes::Modes::initial());
        modes.lock().set_phone_entity(2);
        let opening = tokio::spawn({
            let new = new.clone();
            async move {
                let factory: Arc<dyn SocketProvider> = Arc::new(Factory { fail: false });
                open_at(&new, &factory, "127.0.0.1", 7000, &[1;32], &info(Kind::Navigation), Kind::Navigation, None,
                    restore, std::future::pending()).await
            }
        });
        let mut buffer = Vec::new();
        let setup = next(&mut peer, &mut buffer).await;
        assert!(setup.first_line.starts_with("SETUP "));
        peer.write_all(format!("RTSP/1.0 403 Rejected\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n", setup.cseq().unwrap()).as_bytes()).await.unwrap();
        let teardown = next(&mut peer, &mut buffer).await;
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        reply(&mut peer, &teardown, None).await;
        assert!(opening.await.unwrap().err().unwrap().cleanup_confirmed);
        modes.lock().set_phone_entity(0);
        let receiver = async {
            let request = tokio::time::timeout(Duration::from_millis(600), next(&mut peer, &mut buffer)).await
                .expect("failed buffered navigation must not erase the old volume restore");
            assert_eq!(bplist::parse(&request.body).unwrap().get("type").and_then(Value::as_str), Some("unduckAudio"));
            reply(&mut peer, &request, None).await;
        };
        tokio::join!(restore.recover_on_reconnect(&new, &modes), receiver);
        assert!(RECEIVER_VOLUME.lock()["bt_0200000000fa"].pending().is_none());
    }

    #[tokio::test]
    async fn id85_reconnect_rechecks_call_and_owner_without_a_prompt() {
        let restore = VolumeRestore { receiver: Some("bt_0200000000B7"), ..VolumeRestore::default() };
        let (old, _old_peer) = channel().await;
        let (new, mut peer) = channel().await;
        restore.mark(old.trace_id());
        let modes = parking_lot::Mutex::new(crate::modes::Modes::box_initial());
        let server = async {
            assert!(tokio::time::timeout(Duration::from_millis(130), peer.read_u8()).await.is_err());
            {
                let mut modes = modes.lock();
                let (call, lease) = modes.call_audio_begin().unwrap();
                assert!(modes.commit_call_audio(&call));
                assert!(modes.enable_call_audio(&lease));
            }
            assert!(tokio::time::timeout(Duration::from_millis(130), peer.read_u8()).await.is_err());
            *modes.lock() = crate::modes::Modes::initial();
            let request = tokio::time::timeout(Duration::from_secs(2), next(&mut peer, &mut Vec::new())).await
                .expect("reconnect must restore once the phone can resume media");
            assert_eq!(bplist::parse(&request.body).unwrap().get("type").and_then(Value::as_str), Some("unduckAudio"));
            reply(&mut peer, &request, None).await;
        };
        tokio::join!(restore.recover_on_reconnect(&new, &modes), server);
        assert!(!RECEIVER_VOLUME.lock()["bt_0200000000b7"].restore_pending);
    }

    #[tokio::test]
    async fn id85_waiting_reconnect_yields_to_a_new_receiver_duck() {
        let restore = VolumeRestore { receiver: Some("bt_0200000000B8"), ..VolumeRestore::default() };
        let (old, _old_peer) = channel().await;
        let (new, mut peer) = channel().await;
        restore.mark(old.trace_id());
        let modes = parking_lot::Mutex::new(crate::modes::Modes::box_initial());
        let server = async {
            assert!(tokio::time::timeout(Duration::from_millis(100), peer.read_u8()).await.is_err());
            restore.mark(new.trace_id());
            *modes.lock() = crate::modes::Modes::initial();
        };
        tokio::time::timeout(Duration::from_secs(2), async {
            tokio::join!(restore.recover_on_reconnect(&new, &modes), server);
        }).await.unwrap();
        assert!(tokio::time::timeout(Duration::from_millis(50), peer.read_u8()).await.is_err());
        assert!(RECEIVER_VOLUME.lock()["bt_0200000000b8"].restore_pending);
    }

    #[tokio::test]
    async fn id85_reconnect_preserves_the_pcm_overlay_wait_after_disconnect() {
        let restore = VolumeRestore { after_teardown: true, wait_for_pcm_overlay: true, receiver: Some("bt_0200000000A6"), ..VolumeRestore::default() };
        let (old, mut old_peer) = channel().await;
        let (new, mut peer) = channel().await;
        restore.mark(old.trace_id());
        let cleanup = tokio::spawn(async move {
            let mut state = CloseState { unducked: true, ..CloseState::default() };
            close(&old, Kind::Navigation, &mut state, restore).await
        });
        let teardown = next(&mut old_peer, &mut Vec::new()).await;
        reply(&mut old_peer, &teardown, None).await;
        assert!(tokio::time::timeout(Duration::from_millis(15), old_peer.read_u8()).await.is_err());
        drop(old_peer);
        assert!(cleanup.await.unwrap().is_err());

        let modes = parking_lot::Mutex::new(crate::modes::Modes::initial());
        let server = async {
            assert!(tokio::time::timeout(Duration::from_millis(50), peer.read_u8()).await.is_err(),
                "reconnect must not bypass the old stream's Overlay settle interval");
            let request = next(&mut peer, &mut Vec::new()).await;
            assert_eq!(bplist::parse(&request.body).unwrap().get("type").and_then(Value::as_str), Some("unduckAudio"));
            reply(&mut peer, &request, None).await;
        };
        tokio::join!(restore.recover_on_reconnect(&new, &modes), server);
        assert!(!RECEIVER_VOLUME.lock()["bt_0200000000a6"].restore_pending);
    }

    #[tokio::test]
    async fn id85_old_navigation_cannot_restore_volume_after_a_new_session_ducks() {
        let restore = VolumeRestore { after_teardown: true, wait_for_pcm_overlay: true, receiver: Some("bt_0200000000A3"), ..VolumeRestore::default() };
        let (old, mut peer) = channel().await;
        let (new, _new_peer) = channel().await;
        restore.mark(old.trace_id());
        let mut state = CloseState {
            unducked: true, torn_down: true,
            post_teardown_ready_at: Some(tokio::time::Instant::now() + Duration::from_millis(DUCK_RAMP_MS)),
            ..CloseState::default()
        };
        let (_, result) = tokio::join!(async {
            assert!(tokio::time::timeout(Duration::from_millis(25), peer.read_u8()).await.is_err());
            restore.mark(new.trace_id());
            restore.clear(new.trace_id()); // The older restore stays fenced even after the newer stream finishes.
            assert!(tokio::time::timeout(Duration::from_millis(DUCK_RAMP_MS), peer.read_u8()).await.is_err());
        }, close(&old, Kind::Navigation, &mut state, restore));
        assert!(result.is_ok());
    }

    #[tokio::test]
    async fn id85_new_session_duck_waits_for_an_inflight_restore() {
        let restore = VolumeRestore { after_teardown: true, receiver: Some("bt_0200000000A4"), ..VolumeRestore::default() };
        let (old, mut old_peer) = channel().await;
        let (new, mut new_peer) = channel().await;
        restore.mark(old.trace_id());
        let restoring = tokio::spawn(async move { restore.unduck(&old, "old_session").await });
        let old_request = next(&mut old_peer, &mut Vec::new()).await;
        let opening = tokio::spawn(async move {
            let factory: Arc<dyn SocketProvider> = Arc::new(Factory{fail:false});
            open_at(&new, &factory, "127.0.0.1", 7000, &[1;32], &info(Kind::Navigation),
                Kind::Navigation, None, restore, std::future::pending()).await
        });
        let mut buffer = Vec::new();
        let setup = next(&mut new_peer, &mut buffer).await;
        assert!(setup.first_line.starts_with("SETUP "));
        reply(&mut new_peer, &setup, Some(Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(101)), ("dataPort", Value::int(5555)),
        ])]))]))).await;
        assert!(tokio::time::timeout(Duration::from_millis(75), new_peer.read_u8()).await.is_err());
        reply(&mut old_peer, &old_request, None).await;
        restoring.await.unwrap().unwrap();
        let new_request = next(&mut new_peer, &mut Vec::new()).await;
        assert_eq!(bplist::parse(&new_request.body).unwrap().get("type").and_then(Value::as_str), Some("duckAudio"));
        opening.abort();
        let _ = opening.await;
    }
    #[test]
    fn box_navigation_latency_matches_the_selected_compression() {
        let row = |compression, micros| Value::dict(vec![
            ("type", Value::int(101)), ("audioType", Value::str("default")),
            ("ct", Value::int(compression)), ("outputLatencyMicros", Value::int(micros)),
        ]);
        let receiver = Value::dict(vec![("audioLatencies", Value::array(vec![row(32, 160_000), row(8, 90_000)]))]);
        assert_eq!(box_navigation_latency_ms(&receiver, Codec::Opus), 160);
        assert_eq!(box_navigation_latency_ms(&receiver, Codec::Eld), 90);
    }

    #[test]
    fn bmw_box_alt_audio_latency_uses_matching_output_rows_and_box_limits() {
        let row = |stream, channels, micros| Value::dict(vec![
            ("type", Value::int(stream)), ("audioType", Value::str("default")),
            ("sr", Value::int(48_000)), ("ch", Value::int(channels)),
            ("outputLatencyMicros", Value::int(micros)),
        ]);
        let info = |rows| Value::dict(vec![("audioLatencies", Value::array(rows))]);
        assert_eq!(box_navigation_latency_ms(&info(vec![]), Codec::Opus), 80);
        assert_eq!(box_navigation_latency_ms(&info(vec![row(101, 1, 0)]), Codec::Opus), 0);
        assert_eq!(box_navigation_latency_ms(&info(vec![row(101, 1, 34_999)]), Codec::Opus), 80);
        assert_eq!(box_navigation_latency_ms(&info(vec![row(101, 1, 888_888)]), Codec::Opus), 350);
        assert_eq!(box_navigation_latency_ms(&info(vec![
            row(101, 1, 95_000), row(0, 0, 123_001), row(101, 2, 180_000), row(102, 1, 240_000),
        ]), Codec::Opus), 124);
    }

    #[test]
    fn navigation_pcm_requires_declared_mono_output_and_uses_its_own_latency() {
        let row = |stream, label, field, mask| Value::dict(vec![
            ("type", Value::int(stream)), ("audioType", Value::str(label)), (field, Value::int(mask))]);
        let nav = |mask| row(101, "default", "audioOutputFormats", mask);
        let delay = |rate, micros| Value::dict(vec![("type",Value::int(101)), ("sr",Value::int(rate)),
            ("ch",Value::int(1)), ("ct",Value::int(1)), ("outputLatencyMicros",Value::real(micros))]);
        let info = |rows| Value::dict(vec![("audioFormats",Value::array(rows)),
            ("audioLatencies",Value::array(vec![delay(48_000, 120_000.0),delay(44_100, 95_000.0),
                delay(44_100, 204_000.5)]))]);
        for (mask, expected, latency) in [(0x4400, 1 << 14, 120), (1 << 10, 1 << 10, 95)] {
            let receiver = info(vec![nav(mask)]);
            let codec = Codec::select(&receiver, Kind::Navigation).unwrap();
            assert_eq!(latency_ms(&receiver, Kind::Navigation, codec), latency);
            assert_eq!(box_navigation_latency_ms(&receiver, codec), latency);
            let body = bplist::parse(&setup(Kind::Navigation, codec, 42, latency)).unwrap();
            let stream = &body.get("streams").unwrap().as_array().unwrap()[0];
            assert_eq!(stream.get("audioFormat").and_then(Value::as_int), Some(expected));
            assert_eq!(stream.get("spf").and_then(Value::as_int), Some(352));
            assert_eq!(stream.get("audioLatencyMs").and_then(Value::as_int), Some(latency));
            assert_eq!(stream.get("audioType").and_then(Value::as_str), Some("default"));
        }
        for mask in [1 << 32, 1 << 30] {
            let receiver = info(vec![nav(mask | 0x4400)]);
            let codec = Codec::select(&receiver, Kind::Navigation).unwrap();
            assert_eq!(codec.mask(Kind::Navigation), mask);
        }
        let mismatch = info(vec![row(100, "default", "audioOutputFormats", 0x4400),
            row(101, "media", "audioOutputFormats", 0x4400), row(101, "default", "audioInputFormats", 0x4400),
            nav((1 << 15) | (1 << 11))]);
        assert!(!supports(&mismatch, Kind::Navigation));
    }

    #[test]
    fn speech106_requires_matching_input_and_output() {
        let row = |stream, label, field, mask| Value::dict(vec![
            ("type", Value::int(stream)), ("audioType", Value::str(label)), (field, Value::int(mask))]);
        let info = |rows| Value::dict(vec![("audioFormats", Value::array(rows))]);
        let mic = row(107, "speechRecognition", "audioInputFormats", 1 << 28);
        let speaker = row(106, "speechRecognition", "audioOutputFormats", 1 << 30);
        let pair = info(vec![mic.clone(), speaker.clone()]);
        assert!(supports(&pair, Kind::Speech) && speech106(&pair) && !speech100(&pair));
        assert!(!supports(&info(vec![speaker]), Kind::Speech));
        for bad in [row(106, "media", "audioOutputFormats", 1 << 30),
            row(106, "speechRecognition", "audioInputFormats", 1 << 30),
            row(106, "speechRecognition", "audioOutputFormats", 1 << 29)] {
            assert!(!speech106(&info(vec![mic.clone(), bad])));
        }
    }

    #[test]
    fn navigation_prefers_declared_eld_mono_output() {
        let row = |stream, label, field, mask| Value::dict(vec![
            ("type", Value::int(stream)), ("audioType", Value::str(label)), (field, Value::int(mask))]);
        let info = |rows| Value::dict(vec![("audioFormats", Value::array(rows))]);
        let mask = 1_i64 << 32;
        let nav = |bits| row(101, "default", "audioOutputFormats", bits);
        for (rows, expected) in [(vec![nav(mask)], mask), (vec![nav(1<<30), nav(mask)], mask), (vec![nav(1<<30)], 1<<30)] {
            let receiver = info(rows);
            assert!(supports(&receiver, Kind::Navigation));
            let codec = Codec::select(&receiver, Kind::Navigation).unwrap();
            let body = bplist::parse(&setup(Kind::Navigation, codec, 42, latency_ms(&receiver, Kind::Navigation, codec))).unwrap();
            let stream = &body.get("streams").unwrap().as_array().unwrap()[0];
            assert_eq!(stream.get("audioFormat").and_then(Value::as_int), Some(expected));
        }
        let mismatches = info(vec![row(100, "default", "audioOutputFormats", mask),
            row(101, "media", "audioOutputFormats", mask), row(101, "default", "audioInputFormats", mask),
            nav(1<<25)]);
        assert!(!supports(&mismatches, Kind::Navigation));
        assert!(!supports(&info(vec![row(100, "speechRecognition", "audioOutputFormats", mask)]), Kind::Speech));
    }
    #[test] fn capability_requires_matching_output_type_audio_type_and_mask(){
        for k in [Kind::Speech,Kind::Navigation]{assert!(supports(&info(k),k));assert!(!supports(&info(k),if k==Kind::Speech{Kind::Navigation}else{Kind::Speech}));}
        assert!(!supports(&Value::dict(vec![]),Kind::Speech));
        for (typ,label,mask,key) in [(100,"media",1<<29,"audioOutputFormats"),(100,"speechRecognition",1<<28,"audioOutputFormats"),(100,"speechRecognition",1<<29,"audioInputFormats")] {
            let v=Value::dict(vec![("audioFormats",Value::array(vec![Value::dict(vec![("type",Value::int(typ)),("audioType",Value::str(label)),(key,Value::int(mask))])]))]);
            assert!(!supports(&v,Kind::Speech));
        }
    }
    #[test] fn audio_setup_multistream_aux_uses_only_the_current_port_and_status() {
        let make = |status| {
            let row = |id, port, code| Value::dict(vec![
                ("type", Value::int(101)), ("streamConnectionID", Value::int(id)),
                ("dataPort", Value::int(port)), ("status", Value::int(code)),
            ]);
            let body = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![row(41, 1234, 0), row(42, 5678, status)]))]));
            let mut wire = format!("RTSP/1.0 200 OK\r\nContent-Length: {}\r\n\r\n", body.len()).into_bytes();
            wire.extend(body);
            crate::rtsp::parse_rtsp_messages(&mut wire).unwrap().remove(0)
        };
        assert_eq!(response(&make(0), Kind::Navigation, Codec::Opus, 42).unwrap(), (5678, None, Some(42)));
        assert!(response(&make(1), Kind::Navigation, Codec::Opus, 42).is_err());
    }
    #[test] fn setup_response_rejects_bad_business_type_echo_format_and_ports(){
        let make=|root_fields:Vec<(&str,Value)>,fields:Vec<(&str,Value)>| {
            let mut body=root_fields;body.push(("streams",Value::array(vec![Value::dict(fields)])));
            let mut wire=format!("RTSP/1.0 200 OK\r\nContent-Length: {}\r\n\r\n",bplist::encode(&Value::dict(body.clone())).len()).into_bytes();
            wire.extend(bplist::encode(&Value::dict(body)));crate::rtsp::parse_rtsp_messages(&mut wire).unwrap().remove(0)
        };
        let valid=||vec![("type",Value::int(100)),("dataPort",Value::int(5555))];
        let reply106 = || vec![("type", Value::int(106)), ("dataPort", Value::int(5555))];
        assert!(response(&make(vec![], reply106()), Kind::Speech, Codec::Speech106, 42).is_ok());
        for bad in [("sr", Value::int(24000)), ("spf", Value::int(480)), ("input", Value::bool(true)),
            ("ct", Value::int(8)), ("audioFormat", Value::int(1 << 29)), ("streamConnectionID", Value::int(43))] {
            let mut fields = reply106();
            fields.push(bad);
            assert!(response(&make(vec![], fields), Kind::Speech, Codec::Speech106, 42).is_err());
        }
        for (key, value) in [("sr", 48000), ("spf", 960), ("ct", 32)] {
            let fields = vec![("type", Value::int(101)), ("dataPort", Value::int(5555)), (key, Value::int(value))];
            assert!(response(&make(vec![], fields), Kind::Navigation, Codec::NavigationPcm441, 42).is_err());
        }
        assert_eq!(response(&make(vec![],valid()),Kind::Speech,Codec::Opus,42).unwrap(),(5555,None,None));
        for (control, expected) in [(Value::int(0), None), (Value::str("5555"), Some(5555)), (Value::real(65535.0), Some(65535))] {
            let fields = vec![("type", Value::int(100)), ("dataPort", Value::str("5001")), ("controlPort", control)];
            assert_eq!(response(&make(vec![],fields),Kind::Speech,Codec::Opus,42).unwrap(),(5001,expected,None));
        }
        for status in [Value::int(1),Value::str("0"),Value::bool(false)] {assert!(response(&make(vec![("status",status)],valid()),Kind::Speech,Codec::Opus,42).is_err());}
        for (field,bad) in [("type",Value::int(101)),("streamConnectionID",Value::int(43)),("streamConnectionID",Value::str("42")),("audioFormat",Value::int(1<<30)),("audioType",Value::str("default")),("dataPort",Value::int(0)),("dataPort",Value::int(65536)),("controlPort",Value::str("5555x")),("status",Value::int(2))] {
            let mut fields=valid();fields.retain(|(key,_)|*key!=field);fields.push((field,bad));
            assert!(response(&make(vec![],fields),Kind::Speech,Codec::Opus,42).is_err(),"must reject {field}");
        }
    }
    #[test] fn receiver_latency_matches_type_and_output_and_converts_microseconds(){
        let entry=|typ,label,field,n|Value::dict(vec![("type",Value::int(typ)),("audioType",Value::str(label)),(field,Value::int(n))]);
        let info=Value::dict(vec![("audioLatencies",Value::array(vec![
            entry(101,"default","outputLatencyMicros",98000),entry(100,"speechRecognition","inputLatencyMicros",98000),
            entry(100,"speechRecognition","outputLatencyMicros",72555)]))]);
        assert_eq!(latency_ms(&info,Kind::Speech,Codec::Opus),72);assert_eq!(latency_ms(&info,Kind::Navigation,Codec::Opus),98);
        assert_eq!(latency_ms(&Value::dict(vec![]),Kind::Speech,Codec::Opus),0);
    }
    #[test]
    fn navigation_setup_uses_wireless_default_but_keeps_explicit_zero() {
        for (rows, expected) in [
            (vec![], Some(80)),
            (vec![Value::dict(vec![("type", Value::int(102)), ("outputLatencyMicros", Value::int(123_000))])], Some(80)),
            (vec![Value::dict(vec![("type", Value::int(101)), ("ct", Value::int(8)), ("outputLatencyMicros", Value::int(123_000))])], Some(80)),
            (vec![Value::dict(vec![("type", Value::int(101)), ("outputLatencyMicros", Value::int(0))])], Some(0)),
        ] {
            let receiver = Value::dict(vec![("audioLatencies", Value::array(rows))]);
            for latency in [latency_ms(&receiver, Kind::Navigation, Codec::Opus), box_navigation_latency_ms(&receiver, Codec::Opus)] {
                let body = bplist::parse(&setup(Kind::Navigation, Codec::Opus, 42, latency)).unwrap();
                let stream = &body.get("streams").unwrap().as_array().unwrap()[0];
                assert_eq!(stream.get("audioLatencyMs").and_then(Value::as_int), expected);
            }
        }
    }
    #[test]
    fn setup_latency_uses_the_negotiated_mono_codec_and_wildcards() {
        let row = |selectors: &[(&str, i64)], micros| {
            let mut fields = vec![("outputLatencyMicros", Value::int(micros))];
            fields.extend(selectors.iter().map(|&(key, value)| (key, Value::int(value))));
            Value::dict(fields)
        };
        let info = Value::dict(vec![("audioLatencies", Value::array(vec![
            row(&[("type", 100), ("sr", 48_000)], 999_000),
            row(&[("type", 100), ("ch", 2)], 888_000),
            row(&[("type", 100), ("ss", 24)], 777_000),
            row(&[("type", 100), ("ct", 4)], 666_000),
            row(&[("streamType", 100), ("sr", 24_000), ("ss", 16), ("ch", 1), ("ct", 32)], 72_555),
            row(&[("sr", 48_000), ("ct", 32)], 98_000),
            row(&[("type", 101), ("sr", 48_000), ("ch", 1), ("ct", 8)], 42_000),
        ]))]);
        for (kind, codec, expected) in [(Kind::Speech, Codec::Opus, 72),
            (Kind::Navigation, Codec::Opus, 98), (Kind::Navigation, Codec::Eld, 42)] {
            let body = bplist::parse(&setup(kind, codec, 42, latency_ms(&info, kind, codec))).unwrap();
            let stream = &body.get("streams").unwrap().as_array().unwrap()[0];
            assert_eq!(stream.get("audioLatencyMs").and_then(Value::as_int), Some(expected));
        }
    }
    #[tokio::test] async fn rejected_duck_retires_setup_even_when_unduck_fails(){
        let(c,mut peer)=channel().await;let cc=c.clone();let mut buf=Vec::new();
        let task=tokio::spawn(async move{let f:Arc<dyn SocketProvider>=Arc::new(Factory{fail:false});open_at(&cc,&f,"127.0.0.1",7000,&[1;32],&info(Kind::Navigation),Kind::Navigation,None,VolumeRestore::default(),std::future::pending()).await});
        let setup = next(&mut peer, &mut buf).await;
        assert!(setup.first_line.starts_with("SETUP "));
        reply(&mut peer, &setup, Some(Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(101)), ("dataPort", Value::int(5555)),
        ])]))]))).await;
        for command in ["duckAudio", "unduckAudio"] {
            let request = next(&mut peer, &mut buf).await;
            assert_eq!(bplist::parse(&request.body).unwrap().get("type").and_then(Value::as_str), Some(command));
            reply(&mut peer, &request, Some(Value::dict(vec![("status", Value::int(1))]))).await;
        }
        let teardown = next(&mut peer, &mut buf).await;
        assert!(teardown.first_line.starts_with("TEARDOWN / "));
        reply(&mut peer, &teardown, None).await;
        let error = task.await.unwrap().err().unwrap();
        assert!(!error.cleanup_confirmed);
        assert!(error.cleanup_state.torn_down);
    }
    #[tokio::test]
    async fn echoed_aux_teardown_keeps_its_id_on_retry_and_accepts_type_only_success() {
        for kind in [Kind::Navigation, Kind::Speech] {
            let (control, mut peer) = channel().await;
            let mut state = CloseState { target: CloseTarget::Echoed(42), unducked: true, ..CloseState::default() };
            let mut buf = Vec::new();
            for wrong_id in [true, false] {
                let receiver = async {
                    let request = next(&mut peer, &mut buf).await;
                    assert!(request.first_line.starts_with("TEARDOWN "));
                    let scope = bplist::parse(&request.body).unwrap();
                    let row = &scope.get("streams").unwrap().as_array().unwrap()[0];
                    assert_eq!(row.get("streamConnectionID").and_then(Value::as_int), Some(42));
                    let mut fields = vec![("type", Value::int(kind.stream_type())), ("status", Value::int(0))];
                    if wrong_id { fields.push(("streamConnectionID", Value::int(41))); }
                    reply(&mut peer, &request, Some(Value::dict(vec![("streams", Value::array(vec![Value::dict(fields)]))]))).await;
                };
                let (result, ()) = tokio::join!(close(&control, kind, &mut state, VolumeRestore::default()), receiver);
                assert_eq!(result.is_ok(), !wrong_id);
                assert_eq!(state.torn_down, !wrong_id);
            }
        }
    }
    #[tokio::test]
    async fn failed_local_aux_socket_retires_only_an_accepted_matching_setup_id() {
        for kind in [Kind::Navigation, Kind::Speech] {
            for (echo, status) in [(true, 0), (false, 0), (true, 1)] {
                let (control, mut peer) = channel().await;
                let task = tokio::spawn(async move {
                    let factory: Arc<dyn SocketProvider> = Arc::new(Factory { fail: true });
                    open_at(&control, &factory, "127.0.0.1", 7000, &[7; 32], &info(kind), kind,
                        None, VolumeRestore::default(), std::future::pending()).await
                });
                let mut buf = Vec::new();
                let setup = next(&mut peer, &mut buf).await;
                let body = bplist::parse(&setup.body).unwrap();
                let id = body.get("streams").unwrap().as_array().unwrap()[0].get("streamConnectionID").unwrap();
                let mut row = vec![("type", Value::int(kind.stream_type())), ("dataPort", Value::int(5555)),
                    ("status", Value::int(status))];
                if echo { row.push(("streamConnectionID", id.clone())); }
                reply(&mut peer, &setup, Some(Value::dict(vec![("streams", Value::array(vec![Value::dict(row)]))]))).await;
                let retire = next(&mut peer, &mut buf).await;
                assert!(retire.first_line.starts_with("TEARDOWN "));
                let scope = bplist::parse(&retire.body).unwrap();
                let row = &scope.get("streams").unwrap().as_array().unwrap()[0];
                assert_eq!(row.get("type").and_then(Value::as_int), Some(kind.stream_type()));
                assert_eq!(row.get("streamConnectionID"), (echo && status == 0).then_some(id));
                reply(&mut peer, &retire, None).await;
                assert!(task.await.unwrap().err().unwrap().cleanup_confirmed);
            }
        }
    }
    #[tokio::test] async fn firmware_setup_duck_lifecycle_and_accepted_failure_cleanup(){
        for (kind,fail,bad_echo,cleanup_failure) in [(Kind::Speech,false,false,false),(Kind::Navigation,false,false,false),(Kind::Navigation,true,false,false),(Kind::Speech,false,true,false),(Kind::Speech,true,false,true)] {
            let(c,mut peer)=channel().await;let task_c=c.clone();
            let factory:Arc<dyn SocketProvider>=Arc::new(Factory{fail});
            let mut task=Some(tokio::spawn(async move{open_at(&task_c,&factory,"127.0.0.1",7000,&[7;32],&info(kind),kind,None,VolumeRestore::default(),std::future::pending()).await}));
            let mut buf=Vec::new();
            let m=next(&mut peer,&mut buf).await;assert!(m.first_line.starts_with("SETUP rtsp://127.0.0.1:7000/ "));
            let v=bplist::parse(&m.body).unwrap();let s=&v.get("streams").unwrap().as_array().unwrap()[0];
            assert_eq!(s.get("type").and_then(Value::as_int),Some(kind.stream_type()));assert_eq!(s.get("audioLatencyMs").and_then(Value::as_int),Some(98));
            assert_eq!(s.get("audioType").and_then(Value::as_str),Some(kind.label()));
            for absent in ["spf","sr","ct"] {assert!(s.get(absent).is_none());}
            let mut fields=vec![("type",Value::int(kind.stream_type())),("dataPort",Value::int(5555))];
            if bad_echo{fields.push(("streamConnectionID",Value::int(-1)));}
            reply(&mut peer,&m,Some(Value::dict(vec![("streams",Value::array(vec![Value::dict(fields)]))]))).await;
            if kind==Kind::Navigation && !fail && !bad_echo {
                let m=next(&mut peer,&mut buf).await;assert!(m.first_line.starts_with("POST /command "));
                let v=bplist::parse(&m.body).unwrap();assert_eq!(v.get("type").and_then(Value::as_str),Some("duckAudio"));reply(&mut peer,&m,None).await;
            }
            let close_task=if fail||bad_echo {None}else {
                let OpenedStream { mut close_state, .. } = task.take().unwrap().await.unwrap().unwrap();
                let cc = c.clone();
                Some(tokio::spawn(async move { close(&cc, kind, &mut close_state, VolumeRestore::default()).await }))
            };
            if kind==Kind::Navigation && !fail && !bad_echo {let m=next(&mut peer,&mut buf).await;let v=bplist::parse(&m.body).unwrap();assert_eq!(v.get("type").and_then(Value::as_str),Some("unduckAudio"));reply(&mut peer,&m,None).await;}
            let m=next(&mut peer,&mut buf).await;assert!(m.first_line.starts_with("TEARDOWN / "));reply(&mut peer,&m,cleanup_failure.then(||Value::dict(vec![("status",Value::int(1))]))).await;
            if let Some(t)=close_task {t.await.unwrap().unwrap();} else {assert_eq!(task.take().unwrap().await.unwrap().err().unwrap().cleanup_confirmed,!cleanup_failure);}
        }
    }
}
