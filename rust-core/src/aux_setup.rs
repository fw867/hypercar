//! Assistant/navigation output negotiation; resource ownership is managed by the caller.
use std::{collections::HashMap, sync::{Arc, LazyLock}, time::Duration};
use crate::{airplay::{AirplayParams,SocketProvider},audio_out::AudioOut,bplist::{self,Value},rtsp::{CheckedWrite,RequestError,RtspChannel,RtspMessage}};

const DUCK_RAMP_MS: u64 = 100;

#[derive(Clone,Copy,Debug,PartialEq,Eq)]
pub enum Kind { Speech, Navigation }
#[derive(Clone, Copy, Default)]
pub(crate) struct VolumeRestore<'a> {
    after_teardown: bool,
    wait_for_pcm_overlay: bool,
    receiver: Option<&'a str>,
    phone_handles_gain: bool,
}

#[derive(Default)]
struct ReceiverVolume {
    latest_duck: u64,
    restore_pending: bool,
    restore_ready_at: Option<tokio::time::Instant>,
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
        if kind != Kind::Navigation || params.head_unit_profile != "bmw_id85" { return Self::default(); }
        let receiver = params.receiver_id.as_deref().filter(|id| id.strip_prefix("bt_")
            .is_some_and(|mac| mac.len() == 12 && mac.bytes().all(|byte| byte.is_ascii_hexdigit())));
        Self { after_teardown: true, wait_for_pcm_overlay: media_type == Some(100), receiver, ..Self::default() }
    }

    pub(crate) fn with_phone_gain(self, phone_handles_gain: bool) -> Self {
        Self { phone_handles_gain, ..self }
    }

    pub(crate) fn restores_realtime_gain(self, media_type: Option<i64>) -> bool {
        self.after_teardown && self.phone_handles_gain && media_type == Some(102)
    }

    async fn command(self) -> Option<tokio::sync::OwnedMutexGuard<()>> {
        let receiver = self.receiver?.to_ascii_lowercase();
        let command = RECEIVER_VOLUME.lock().entry(receiver).or_default().command.clone();
        Some(command.lock_owned().await)
    }

    fn can_write(self, trace_id: u64, allow_clean_generation: bool) -> bool {
        let Some(receiver) = self.receiver else { return true };
        RECEIVER_VOLUME.lock().get(&receiver.to_ascii_lowercase()).is_none_or(|state|
            state.latest_duck < trace_id || state.latest_duck == trace_id && (allow_clean_generation || state.restore_pending))
    }

    fn mark(self, trace_id: u64) {
        if let Some(receiver) = self.receiver {
            let mut receivers = RECEIVER_VOLUME.lock();
            let state = receivers.entry(receiver.to_ascii_lowercase()).or_default();
            state.latest_duck = trace_id;
            state.restore_pending = true;
            state.restore_ready_at = None;
        }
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
        if let Some(receiver) = self.receiver {
            if let Some(state) = RECEIVER_VOLUME.lock().get_mut(&receiver.to_ascii_lowercase()) {
                if state.latest_duck == trace_id {
                    state.restore_pending = false;
                    state.restore_ready_at = None;
                }
            }
        }
    }

    pub(crate) async fn change_gain(self, control: &RtspChannel, enabled: bool, phase: &str,
        allowed: Option<CheckedWrite<'_>>) -> (Result<(), RequestError>, bool) {
        let _command = self.command().await;
        let started = std::sync::atomic::AtomicBool::new(false);
        let check = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
            if !self.can_write(control.trace_id(), enabled) { return None; }
            let mut track = || {
                let result = write();
                if matches!(result, Ok(bytes) if bytes > 0) {
                    started.store(true, std::sync::atomic::Ordering::Relaxed);
                    if enabled { self.mark(control.trace_id()); }
                }
                result
            };
            match allowed { Some(allowed) => allowed(&mut track), None => control.while_session_live(track) }
        };
        let result = match duck(control, enabled, Some(&check), phase).await {
            Err(RequestError::Withdrawn) if !enabled && !self.can_write(control.trace_id(), false) => {
                crate::emit_log(&format!("NAV-VOLUME: RTSP#{} phase={phase} superseded", control.trace_id()));
                Ok(())
            }
            result => result,
        };
        (result, started.into_inner())
    }

    async fn unduck(self, control: &RtspChannel, phase: &str) -> Result<(), RequestError> {
        self.change_gain(control, false, phase, None).await.0
    }

    pub(crate) async fn restore_realtime_gain(self, control: &RtspChannel, allowed: CheckedWrite<'_>,
        cancel: impl std::future::Future<Output = ()>) {
        tokio::pin!(cancel);
        crate::emit_log(&format!("NAV-VOLUME: RTSP#{} phase=realtime_aac_overlay_settle wait_ms={DUCK_RAMP_MS} monoNs={}",
            control.trace_id(), crate::timing::monotonic_nanos()));
        let _command = tokio::select! {
            biased;
            _ = &mut cancel => return,
            command = async {
                tokio::time::sleep(Duration::from_millis(DUCK_RAMP_MS)).await;
                self.command().await
            } => command,
        };
        let check = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
            self.can_write(control.trace_id(), true).then(|| allowed(write)).flatten()
        };
        // command_while finishes a partially written RTSP frame before relinquishing its ACK.
        let result = control.command_while(&gain_command(false), Duration::from_secs(3), &check, cancel).await
            .and_then(|reply| gain_ack(control, &reply, false, "realtime_aac_overlay_release"));
        if let Err(error) = result {
            if !matches!(error, RequestError::Withdrawn) {
                crate::emit_log(&format!("NAV-VOLUME: RTSP#{} realtime AAC restore unconfirmed: {error}", control.trace_id()));
            }
        }
    }

    pub(crate) async fn recover_on_reconnect(self, control: &RtspChannel, modes: &parking_lot::Mutex<crate::modes::Modes>) {
        let Some(key) = self.receiver.map(str::to_ascii_lowercase) else { return };
        let pending = || RECEIVER_VOLUME.lock().get(&key).and_then(ReceiverVolume::pending);
        let eligible = |modes: &crate::modes::Modes| modes.phone_entity() == 0 && modes.media_rebuild_epoch().is_some();
        let mut ownership = control.buffered_ownership.subscribe();
        loop {
            let command = self.command().await;
            let Some((previous, ready_at)) = pending().filter(|(id, _)| *id < control.trace_id()) else { return };
            if let Some(ready_at) = ready_at.filter(|at| *at > tokio::time::Instant::now()) {
                drop(command);
                tokio::select! {
                    biased;
                    _ = control.wait_for_session_end() => return,
                    _ = tokio::time::sleep_until(ready_at) => continue,
                }
            }
            if !eligible(&modes.lock()) || control.without_pending_native_navigation_take(|| ()).is_none() {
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
                    (receivers.get(&key).and_then(ReceiverVolume::pending) == Some((previous, ready_at))).then(write)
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
/// Preserve each successful cleanup ACK when the other step needs retrying.
#[derive(Debug,Default,Clone,Copy)]
pub struct CloseState {
    unducked:bool,
    torn_down:bool,
    restored_after_teardown:bool,
    post_teardown_ready_at: Option<tokio::time::Instant>,
}
#[derive(Debug)]
pub struct OpenError {
    pub message:String,
    pub withdrawn:bool,
    /// True only when no receiver mutation occurred, or all required cleanup ACKs arrived.
    pub cleanup_confirmed:bool,
    pub cleanup_state:CloseState,
}
impl std::fmt::Display for OpenError {
    fn fmt(&self,f:&mut std::fmt::Formatter<'_>)->std::fmt::Result {f.write_str(&self.message)}
}
impl std::error::Error for OpenError {}
impl Kind {
    pub fn stream_type(self)->i64 {match self {Self::Speech=>100,Self::Navigation=>101}}
    pub fn rate(self)->u32 {match self {Self::Speech=>24000,Self::Navigation=>48000}}
    pub fn spf(self)->usize {match self {Self::Speech=>480,Self::Navigation=>960}}
    pub fn label(self)->&'static str {match self {Self::Speech=>"speechRecognition",Self::Navigation=>"default"}}
    fn format(self)->i64 {match self {Self::Speech=>1<<29,Self::Navigation=>1<<30}}
}
#[derive(Clone, Copy, PartialEq, Eq)]
enum Codec { Opus, Eld }

impl Codec {
    fn mask(self, kind: Kind) -> i64 {
        match self { Self::Opus => kind.format(), Self::Eld => 1_i64 << 32 }
    }
    fn select(info: &Value, kind: Kind) -> Option<Self> {
        let formats = info.get("audioFormats")?.as_array()?;
        let mask = formats.iter().filter(|row|
            row.get("type").and_then(Value::as_int) == Some(kind.stream_type()) &&
            row.get("audioType").and_then(Value::as_str) == Some(kind.label()))
            .filter_map(|row| row.get("audioOutputFormats")?.as_int().filter(|bits| *bits >= 0))
            .fold(0, |mask, bits| mask | bits);
        if mask & kind.format() != 0 { Some(Self::Opus) }
        else if kind == Kind::Navigation && mask & Self::Eld.mask(kind) != 0 { Some(Self::Eld) }
        else { None }
    }
}
pub fn supports(info: &Value, kind: Kind) -> bool { Codec::select(info, kind).is_some() }
pub async fn open(control:&Arc<RtspChannel>,factory:&Arc<dyn SocketProvider>,params:&AirplayParams,shared:&[u8;32],info:&Value,kind:Kind,check:Option<CheckedWrite<'_>>,restore:VolumeRestore<'_>)->Result<AudioOut,OpenError> {
    open_at(control,factory,&params.car_ip,params.airplay_port,shared,info,kind,check,restore).await
}
fn latency_ms(info:&Value,kind:Kind, codec: Codec)->i64 {
    let compression = match codec { Codec::Opus => 32, Codec::Eld => 8 };
    crate::airplay::output_audio_latency_ms(info, kind.stream_type(), kind.label(),
        [i64::from(kind.rate()), 16, 1, compression], true).unwrap_or_default()
}
fn setup(info:&Value,kind:Kind,codec:Codec,id:i64)->Vec<u8> {
    bplist::encode(&Value::dict(vec![("streams",Value::array(vec![Value::dict(vec![
        ("type",Value::int(kind.stream_type())),("streamConnectionID",Value::int(id)),
        ("audioFormat",Value::int(codec.mask(kind))),("audioLatencyMs",Value::int(latency_ms(info,kind,codec))),
        ("audioType",Value::str(kind.label())),
    ])]))]))
}
fn ack(reply:&RtspMessage)->Result<(),String> {
    crate::resource_trace::validate_ack("AUX_AUDIO",reply)
}
fn check_status(v:&Value)->Result<(),String>{
    match v.get("status"){None|Some(Value::Int(0))=>Ok(()),_=>Err("invalid/rejected stream business status".into())}
}
fn response(reply:&RtspMessage,kind:Kind,codec:Codec,id:i64)->Result<(u16,Option<u16>),String> {
    ack(reply)?;
    let value=bplist::parse(&reply.body).map_err(|e|format!("invalid SETUP plist: {e:?}"))?;
    let stream=crate::screen_session::setup_stream::select(&value,kind.stream_type(),false)?;
    check_status(stream)?;
    for (field,expected) in [("streamConnectionID",id),("audioFormat",codec.mask(kind))] {
        if let Some(actual)=stream.get(field){if actual.as_int()!=Some(expected){return Err(format!("SETUP {field} mismatch"));}}
    }
    if let Some(actual)=stream.get("audioType"){if actual.as_str()!=Some(kind.label()){return Err("SETUP audioType mismatch".into());}}
    let data=stream.get("dataPort").and_then(Value::as_int).filter(|n|(1..=65535).contains(n)).ok_or("SETUP missing/invalid dataPort")? as u16;
    let control=if let Some(port)=stream.get("controlPort") {
        match port.as_int(){Some(0)=>None,Some(n) if (1..=65535).contains(&n)=>Some(n as u16),_=>return Err("SETUP invalid controlPort".into())}
    }else{None};
    Ok((data,control))
}
fn gain_command(enabled: bool) -> Vec<u8> {
    // xiap2 0x41bc0/0x42188: values are command parameters, not RTSP headers.
    bplist::encode(&Value::dict(vec![("type",Value::str(if enabled{"duckAudio"}else{"unduckAudio"})),
        ("params",Value::dict(vec![("durationMs",Value::real(DUCK_RAMP_MS as f64)),("volume",Value::real(if enabled{-12.0}else{0.2}))]))]))
}
fn gain_ack(control: &RtspChannel, reply: &RtspMessage, enabled: bool, phase: &str) -> Result<(), RequestError> {
    let result = ack(reply).map_err(RequestError::from);
    crate::emit_log(&format!("NAV-VOLUME: RTSP#{} cseq={:?} phase={phase} duck={enabled} acknowledged={} monoNs={}",
        control.trace_id(), reply.cseq(), result.is_ok(), crate::timing::monotonic_nanos()));
    result
}
async fn duck(control:&RtspChannel,enabled:bool,check:Option<CheckedWrite<'_>>,phase:&str)->Result<(),RequestError> {
    let reply=control.request_plist_while("POST","/command",&gain_command(enabled),Duration::from_secs(3),check).await?;
    gain_ack(control, &reply, enabled, phase)
}
async fn open_at(control:&Arc<RtspChannel>,factory:&Arc<dyn SocketProvider>,host:&str,port:u16,shared:&[u8;32],info:&Value,kind:Kind,check:Option<CheckedWrite<'_>>,restore:VolumeRestore<'_>)->Result<AudioOut,OpenError> {
    let before_write = |message, withdrawn| OpenError { message, withdrawn, cleanup_confirmed: true, cleanup_state: CloseState::default() };
    let codec = Codec::select(info,kind).ok_or_else(|| before_write(format!("{} output format unsupported",kind.label()), false))?;
    // Verify the actual local component before ducking or allocating a receiver stream.
    enum Encoder { Opus(crate::opus_encode::OpusEncoder), Eld(crate::navigation_eld::NavigationEncoder) }
    let encoder = match codec {
        Codec::Eld => Encoder::Eld(crate::navigation_eld::NavigationEncoder::new()
            .map_err(|e| before_write(format!("navigation AAC-ELD preflight: {e}"), false))?),
        Codec::Opus => Encoder::Opus(crate::opus_encode::OpusEncoder::new(kind.rate(), kind.spf())
            .map_err(|e| before_write(format!("Opus preflight: {e}"), false))?),
    };
    if restore.phone_handles_gain {
        crate::emit_log(&format!("NAV-VOLUME: RTSP#{} phase=start gain_owner=phone",control.trace_id()));
    } else if kind==Kind::Navigation {
        let (result, _) = restore.change_gain(control, true, "start", check).await;
        if let Err(error)=result {
            if matches!(error, RequestError::Withdrawn) { return Err(before_write(error.to_string(), true)); }
            let cleanup=restore.unduck(control,"failed_duck").await;
            if cleanup.is_ok() { restore.clear(control.trace_id()); }
            return Err(OpenError{message:format!("duck failed: {error}; unduck cleanup={cleanup:?}"),withdrawn:false,cleanup_confirmed:cleanup.is_ok(),
                cleanup_state:CloseState{unducked:cleanup.is_ok(),torn_down:true,restored_after_teardown:true,..CloseState::default()}}); // SETUP was never attempted.
        }
    }
    let id=crate::airplay::random_positive_i64();
    let body=setup(info,kind,codec,id);
    let reply=control.request_plist_while("SETUP",&crate::rtsp_uri::audio_uri(host,port),&body,Duration::from_secs(8),check).await;
    let withdrawn = matches!(reply, Err(RequestError::Withdrawn));
    let result: Result<AudioOut, String> = (|| {
        let reply=reply.map_err(|e|e.to_string())?;
        let (data_port,control_port)=response(&reply,kind,codec,id)?;
        control.udp_media.set(kind.stream_type(), true);
        let data=factory.open_udp(host,data_port).ok_or("cannot open audio data socket")?;
        let sync = match control_port {
            Some(port) => match factory.open_udp(host, port) {
                Some(socket) => Some(socket),
                None => {
                    crate::audio_diagnostics::D4Trace::start(control.trace_id(), id, kind.stream_type() as u8, port, false);
                    return Err("cannot open audio control socket".into());
                }
            },
            None => None,
        };
        let key = crate::airplay::stream_key(shared,id as u64);
        let mut output = AudioOut::new(data, sync, key, kind.stream_type() as u8);
        match encoder {
            Encoder::Opus(encoder) => output.install_opus(encoder),
            Encoder::Eld(encoder) => output.navigation_eld = Some(encoder),
        }
        output.observe_d4(control.trace_id(), id, control_port.unwrap_or(0));
        Ok(output)
    })();
    match result {
        Ok(out)=>Ok(out),
        // Even a malformed 200 or lost reply may have allocated a receiver stream.
        Err(error)=>{
            // A withdrawn SETUP wrote no bytes. Any preceding duck still needs
            // restoration, but no overlay was allocated to retire or settle.
            let mut cleanup_state=CloseState { torn_down: withdrawn, restored_after_teardown: withdrawn, ..CloseState::default() };
            let cleanup=close(control,kind,&mut cleanup_state,restore).await;
            Err(OpenError{message:format!("{} SETUP failed: {error}; cleanup={cleanup:?}",kind.label()),withdrawn,cleanup_confirmed:cleanup.is_ok(),cleanup_state})
        }
    }
}
pub async fn close(control:&Arc<RtspChannel>,kind:Kind,state:&mut CloseState,restore:VolumeRestore<'_>)->Result<(),String> {
    // Caller drops/stops AudioOut first. Firmware restores duck before retiring AltAudio.
    let unduck=if kind==Kind::Navigation && !restore.phone_handles_gain && !state.unducked {restore.unduck(control,"before_teardown").await}else{Ok(())};
    if unduck.is_ok() {state.unducked=true;}
    let body=bplist::encode(&Value::dict(vec![("streams",Value::array(vec![Value::dict(vec![("type",Value::int(kind.stream_type()))])]))]));
    control.udp_media.set(kind.stream_type(), false);
    let teardown=if state.torn_down {Ok(())}else{match control.request("TEARDOWN","/",&body,"application/x-apple-binary-plist",&[],Duration::from_secs(3)).await {
        Ok(reply)=>ack(&reply),Err(error)=>Err(error.to_string()),
    }};
    if teardown.is_ok() && !state.torn_down {
        state.torn_down = true;
        if restore.wait_for_pcm_overlay {
            let ready_at = tokio::time::Instant::now() + Duration::from_millis(DUCK_RAMP_MS);
            state.post_teardown_ready_at = Some(ready_at);
            if !restore.phone_handles_gain { restore.defer(control.trace_id(), ready_at); }
            crate::emit_log(&format!("NAV-VOLUME: RTSP#{} phase=pcm_overlay_settle wait_ms={DUCK_RAMP_MS} monoNs={}",
                control.trace_id(), crate::timing::monotonic_nanos()));
        }
    }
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
        let result = if restore.phone_handles_gain { Ok(()) } else { restore.unduck(control,"after_teardown").await };
        if result.is_ok() { state.restored_after_teardown = true; state.unducked = true; }
        result
    } else { Ok(()) };
    if state.unducked && state.torn_down && (!restore.after_teardown || state.restored_after_teardown) {
        if !restore.phone_handles_gain { restore.clear(control.trace_id()); }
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
                Kind::Navigation, None, restore).await
        });
        assert!(tokio::time::timeout(Duration::from_millis(75), new_peer.read_u8()).await.is_err());
        reply(&mut old_peer, &old_request, None).await;
        restoring.await.unwrap().unwrap();
        let new_request = next(&mut new_peer, &mut Vec::new()).await;
        assert_eq!(bplist::parse(&new_request.body).unwrap().get("type").and_then(Value::as_str), Some("duckAudio"));
        opening.abort();
        let _ = opening.await;
    }
    #[test]
    fn navigation_accepts_only_declared_eld_mono_output_and_prefers_opus() {
        let row = |stream, label, field, mask| Value::dict(vec![
            ("type", Value::int(stream)), ("audioType", Value::str(label)), (field, Value::int(mask))]);
        let info = |rows| Value::dict(vec![("audioFormats", Value::array(rows))]);
        let mask = 1_i64 << 32;
        let nav = |bits| row(101, "default", "audioOutputFormats", bits);
        for (rows, expected) in [(vec![nav(mask)], mask), (vec![nav(mask), nav(1<<30)], 1<<30)] {
            let receiver = info(rows);
            assert!(supports(&receiver, Kind::Navigation));
            let body = bplist::parse(&setup(&receiver, Kind::Navigation, Codec::select(&receiver, Kind::Navigation).unwrap(), 42)).unwrap();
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
    #[test] fn setup_response_rejects_bad_business_type_echo_format_and_ports(){
        let make=|root_fields:Vec<(&str,Value)>,fields:Vec<(&str,Value)>| {
            let mut body=root_fields;body.push(("streams",Value::array(vec![Value::dict(fields)])));
            let mut wire=format!("RTSP/1.0 200 OK\r\nContent-Length: {}\r\n\r\n",bplist::encode(&Value::dict(body.clone())).len()).into_bytes();
            wire.extend(bplist::encode(&Value::dict(body)));crate::rtsp::parse_rtsp_messages(&mut wire).unwrap().remove(0)
        };
        let valid=||vec![("type",Value::int(100)),("dataPort",Value::int(5555))];
        assert_eq!(response(&make(vec![],valid()),Kind::Speech,Codec::Opus,42).unwrap(),(5555,None));
        for status in [Value::int(1),Value::str("0"),Value::bool(false)] {assert!(response(&make(vec![("status",status)],valid()),Kind::Speech,Codec::Opus,42).is_err());}
        for (field,bad) in [("type",Value::int(101)),("streamConnectionID",Value::int(43)),("streamConnectionID",Value::str("42")),("audioFormat",Value::int(1<<30)),("audioType",Value::str("default")),("dataPort",Value::int(0)),("dataPort",Value::int(65536)),("controlPort",Value::str("5555")),("status",Value::int(2))] {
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
            let body = bplist::parse(&setup(&info, kind, codec, 42)).unwrap();
            let stream = &body.get("streams").unwrap().as_array().unwrap()[0];
            assert_eq!(stream.get("audioLatencyMs").and_then(Value::as_int), Some(expected));
        }
    }
    #[tokio::test] async fn rejected_duck_is_undone_without_setup_and_close_still_tears_down_on_unduck_error(){
        let(c,mut peer)=channel().await;let cc=c.clone();let mut buf=Vec::new();
        let task=tokio::spawn(async move{let f:Arc<dyn SocketProvider>=Arc::new(Factory{fail:false});open_at(&cc,&f,"127.0.0.1",7000,&[1;32],&info(Kind::Navigation),Kind::Navigation,None,VolumeRestore::default()).await});
        let m=next(&mut peer,&mut buf).await;reply(&mut peer,&m,Some(Value::dict(vec![("status",Value::int(1))]))).await;
        let m=next(&mut peer,&mut buf).await;assert_eq!(bplist::parse(&m.body).unwrap().get("type").and_then(Value::as_str),Some("unduckAudio"));reply(&mut peer,&m,None).await;
        assert!(task.await.unwrap().err().unwrap().cleanup_confirmed);
        let task=tokio::spawn(async move{close(&c,Kind::Navigation,&mut CloseState::default(),VolumeRestore::default()).await});
        let m=next(&mut peer,&mut buf).await;reply(&mut peer,&m,Some(Value::dict(vec![("status",Value::int(1))]))).await;
        let m=next(&mut peer,&mut buf).await;assert!(m.first_line.starts_with("TEARDOWN / "));reply(&mut peer,&m,None).await;
        assert!(task.await.unwrap().is_err());
    }
    #[tokio::test] async fn firmware_setup_duck_lifecycle_and_accepted_failure_cleanup(){
        for (kind,fail,bad_echo,cleanup_failure) in [(Kind::Speech,false,false,false),(Kind::Navigation,false,false,false),(Kind::Navigation,true,false,false),(Kind::Speech,false,true,false),(Kind::Speech,true,false,true)] {
            let(c,mut peer)=channel().await;let task_c=c.clone();
            let factory:Arc<dyn SocketProvider>=Arc::new(Factory{fail});
            let mut task=Some(tokio::spawn(async move{open_at(&task_c,&factory,"127.0.0.1",7000,&[7;32],&info(kind),kind,None,VolumeRestore::default()).await}));
            let mut buf=Vec::new();
            if kind==Kind::Navigation {
                let m=next(&mut peer,&mut buf).await;assert!(m.first_line.starts_with("POST /command "));
                let v=bplist::parse(&m.body).unwrap();assert_eq!(v.get("type").and_then(Value::as_str),Some("duckAudio"));reply(&mut peer,&m,None).await;
            }
            let m=next(&mut peer,&mut buf).await;assert!(m.first_line.starts_with("SETUP rtsp://127.0.0.1:7000/ "));
            let v=bplist::parse(&m.body).unwrap();let s=&v.get("streams").unwrap().as_array().unwrap()[0];
            assert_eq!(s.get("type").and_then(Value::as_int),Some(kind.stream_type()));assert_eq!(s.get("audioLatencyMs").and_then(Value::as_int),Some(98));
            assert_eq!(s.get("audioType").and_then(Value::as_str),Some(kind.label()));
            for absent in ["spf","sr","ct"] {assert!(s.get(absent).is_none());}
            let mut fields=vec![("type",Value::int(kind.stream_type())),("dataPort",Value::int(5555))];
            if bad_echo{fields.push(("streamConnectionID",Value::int(-1)));}
            reply(&mut peer,&m,Some(Value::dict(vec![("streams",Value::array(vec![Value::dict(fields)]))]))).await;
            let close_task=if fail||bad_echo {None}else {
                let out=task.take().unwrap().await.unwrap().unwrap();drop(out);let cc=c.clone();Some(tokio::spawn(async move{close(&cc,kind,&mut CloseState::default(),VolumeRestore::default()).await}))
            };
            if kind==Kind::Navigation {let m=next(&mut peer,&mut buf).await;let v=bplist::parse(&m.body).unwrap();assert_eq!(v.get("type").and_then(Value::as_str),Some("unduckAudio"));reply(&mut peer,&m,None).await;}
            let m=next(&mut peer,&mut buf).await;assert!(m.first_line.starts_with("TEARDOWN / "));reply(&mut peer,&m,cleanup_failure.then(||Value::dict(vec![("status",Value::int(1))]))).await;
            if let Some(t)=close_task {t.await.unwrap().unwrap();} else {assert_eq!(task.take().unwrap().await.unwrap().err().unwrap().cleanup_confirmed,!cleanup_failure);}
        }
    }
}
