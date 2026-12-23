//! Explicit, bounded microphone capture; never stores or plays received speech.
use std::{sync::{Arc,atomic::{AtomicU64,Ordering}},time::Duration};
use tokio::{sync::{watch,Notify}};
use crate::{airplay::{AirplayParams,SocketProvider},bplist::{self,Value},rtsp::{RtspChannel, RtspMessage}};
use crate::{call_aac_eld, call_audio::EldUplink};

pub struct ProbeControl {tx:watch::Sender<u64>,armed:AtomicU64,self_asr:bool,owner:u64,asr_token:AtomicU64,pub carwith:Option<Arc<crate::carlife::microphone::Microphone>>}
impl std::fmt::Debug for ProbeControl {fn fmt(&self,f:&mut std::fmt::Formatter<'_>)->std::fmt::Result{f.debug_struct("ProbeControl").field("carwith",&self.carwith.is_some()).finish()}}
impl ProbeControl {
    pub fn new()->Self {let(tx,_)=watch::channel(0);Self{tx,armed:AtomicU64::new(0),self_asr:false,owner:0,asr_token:AtomicU64::new(0),carwith:None}}
    pub fn for_self_asr(owner:u64)->Self {Self{self_asr:true,owner,..Self::new()}}
    pub fn for_carwith()->Self {Self{carwith:Some(Arc::new(Default::default())),..Self::new()}}
    #[cfg(test)] pub(crate) fn arm_test(&self){self.armed.store(1,Ordering::Release);}
    pub fn generation(&self)->u64 {*self.tx.borrow()}
    pub(crate) fn generation_guard(&self) -> watch::Ref<'_, u64> { self.tx.borrow() }
    pub(crate) fn subscribe(&self) -> watch::Receiver<u64> { self.tx.subscribe() }
    pub fn request(&self, active: bool) { self.set_request(active, None); }

    pub fn is_self_asr(&self, owner: u64) -> bool { self.self_asr && self.owner == owner }

    pub fn start_asr(&self, token: u64) {
        if self.self_asr && token != 0 { self.set_request(true, Some(token)); }
    }

    fn capture_token(&self, generation: u64) -> Option<u64> {
        // Read token under the generation guard so the next request cannot replace it.
        let current = self.tx.borrow();
        (*current == generation && generation & 1 != 0 && self.self_asr)
            .then(|| self.asr_token.load(Ordering::Acquire)).filter(|&id| id != 0)
    }

    fn set_request(&self, active: bool, token: Option<u64>) {
        let mut unavailable = false;
        let mut report = None;
        self.tx.send_if_modified(|v| {
            if active && self.armed.load(Ordering::Acquire) & 1 == 0 {
                unavailable = true;
                return false;
            }
            if let Some(id) = token {
                if *v & 1 != 0 && self.asr_token.load(Ordering::Acquire) == id { return false; }
                self.asr_token.store(id, Ordering::Release);
            } else if (*v&1!=0)==active {return false;}
            *v=((*v>>1).wrapping_add(1)<<1)|u64::from(active);
            if let Some(sink)=self.carwith.as_ref(){report = sink.transition(*v);}true
        });
        if unavailable {
            crate::emit_log("MIC-PROBE: role=speechRecognition unavailable/not ready; no car microphone started");
            if let Some(id) = token {
                crate::emit_microphone_pcm(self.owner, id, &[], 0, true);
            }
        }
        if let Some(line) = report { crate::emit_log(&line); }
    }
    pub fn cancel_asr(&self,id:u64) {
        self.tx.send_if_modified(|v| {
            if !self.self_asr || self.asr_token.load(Ordering::Acquire)!=id || *v&1==0 {return false;}
            *v=v.wrapping_add(1);true
        });
    }
    pub fn toggle(&self) {
        if self.self_asr {
            // Route the physical button through the same request owner as the screen button.
            crate::emit_microphone_pcm(self.owner, 0, &[], 0, false);
        } else {
            self.request(self.generation() & 1 == 0);
        }
    }
    pub(crate) fn finish(&self,generation:u64){
        let mut report = None;
        self.tx.send_if_modified(|v| {if *v!=generation{return false;}*v=v.wrapping_add(1);if let Some(sink)=self.carwith.as_ref(){report = sink.transition(*v);}true});
        if let Some(line) = report { crate::emit_log(&line); }
    }
    pub(crate) fn arm(self: &Arc<Self>) -> (Armed, watch::Receiver<u64>) {
        let id = self.change_owner(None);
        (Armed(self.clone(), id), self.tx.subscribe())
    }

    // A prepared CarWith source can outlive the engine using it. Serialize
    // owner changes with START/STOP so a retiring engine cannot stop the replacement.
    fn change_owner(&self, retiring: Option<u64>) -> u64 {
        let mut id = 0;
        let mut report = None;
        self.tx.send_if_modified(|generation| {
            let old = self.armed.load(Ordering::Acquire);
            if retiring.is_some_and(|expected| expected != old) { return false; }
            id = if retiring.is_some() { old.wrapping_add(1) } else { old.wrapping_add(1) | 1 };
            self.armed.store(id, Ordering::Release);
            if *generation & 1 != 0 {
                *generation = generation.wrapping_add(1);
                if let Some(sink) = &self.carwith { report = sink.transition(*generation); }
            }
            old & 1 != 0 // wake the replaced worker even if it was idle
        });
        if let Some(line) = report { crate::emit_log(&line); }
        id
    }
}
struct AsrLease {
    generation: u64,
    inner: Option<(Arc<ProbeControl>, u64, u32)>,
    delivered_pcm: bool,
    session_stopped: bool,
}
impl Drop for AsrLease {
    fn drop(&mut self) {
        if let Some((control, id, rate)) = &self.inner {
            if self.session_stopped || control.capture_token(self.generation) != Some(*id) { return; }
            if self.delivered_pcm {
                crate::emit_microphone_pcm(control.owner, *id, &[], *rate, true);
            } else {
                crate::emit_log("MIC-PROBE: role=speechRecognition self_asr received 0 car mic packets; falling back to phone mic");
                crate::emit_microphone_pcm(control.owner, *id, &[], 0, true);
            }
        }
    }
}
pub(crate) struct Armed(Arc<ProbeControl>, u64);
impl Armed {
    pub(crate) fn current(&self) -> bool { self.0.armed.load(Ordering::Acquire) == self.1 }
}
impl Drop for Armed { fn drop(&mut self) { self.0.change_owner(Some(self.1)); } }

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum InputFormat { Opus16, Pcm16, Opus24, Pcm24, Eld16, Eld24 }

impl InputFormat {
    fn mask(self) -> i64 {
        match self {
            Self::Opus16 => 1 << 28, Self::Pcm16 => 1 << 4, Self::Opus24 => 1 << 29,
            Self::Pcm24 => 1 << 6, Self::Eld16 => 1 << 26, Self::Eld24 => 1 << 27,
        }
    }

    pub(crate) fn rate(self) -> u32 {
        match self {
            Self::Opus16 | Self::Pcm16 | Self::Eld16 => 16_000,
            Self::Opus24 | Self::Pcm24 | Self::Eld24 => 24_000,
        }
    }

    pub(crate) fn is_eld(self) -> bool { matches!(self, Self::Eld16 | Self::Eld24) }

    fn spf(self) -> i64 {
        if self.is_eld() { call_aac_eld::SAMPLES_PER_AU as i64 } else { i64::from(self.rate() / 50) }
    }
}

fn declares_input(info: &Value, kind: i64, format: InputFormat) -> bool {
    crate::audio_formats::rows(info, kind, "speechRecognition").any(|(_, entry)| {
        let declares = |key| entry.get(key).and_then(Value::as_int)
            .is_some_and(|mask| mask >= 0 && mask & format.mask() != 0);
        declares("audioInputFormats") && (kind != 100 || declares("audioOutputFormats"))
    })
}

pub(crate) fn independent_format(info: &Value) -> Option<InputFormat> {
    [InputFormat::Opus16, InputFormat::Opus24, InputFormat::Eld24, InputFormat::Eld16]
        .into_iter().find(|&format| declares_input(info, 107, format))
}

pub(crate) fn log_input_latencies(info: &Value, rtsp: u64) {
    for (kind, candidate) in [(107, independent_format(info)), (100, shared_format(info))] {
        let Some(format) = candidate else { continue };
        let ct = match format {
            InputFormat::Opus16 | InputFormat::Opus24 => 32,
            InputFormat::Pcm16 | InputFormat::Pcm24 => 1,
            InputFormat::Eld16 | InputFormat::Eld24 => 8,
        };
        let us = crate::airplay::input_latency_us(info, kind, "speechRecognition", [format.rate().into(),16,1,ct]);
        crate::emit_log(&format!("MIC-CAP: RTSP#{rtsp} type={kind} role=speechRecognition sr={} ct={ct} declared_input_us={us:?}",format.rate()));
    }
}

pub fn supported(info:&Value)->bool { independent_format(info).is_some() }

pub(crate) fn shared_format(info: &Value) -> Option<InputFormat> {
    [InputFormat::Opus16, InputFormat::Pcm16, InputFormat::Opus24, InputFormat::Pcm24,
        InputFormat::Eld24, InputFormat::Eld16]
        .into_iter().find(|&format| declares_input(info, 100, format))
}

#[derive(Clone, Copy)]
pub(crate) enum InputStream { Independent(InputFormat), Shared(InputFormat) }

pub(crate) enum Allocation { Proposed(i64), Refused }
pub(crate) enum IndependentResult { Finished, Refused, CleanupUnconfirmed, Stopped }

impl InputStream {
    pub(crate) fn kind(self) -> i64 { match self { Self::Independent(_) => 107, Self::Shared(_) => 100 } }
    fn format(self) -> InputFormat { match self { Self::Independent(format) | Self::Shared(format) => format } }
}

fn description(input:InputStream,id:i64,data:u16,control:Option<u16>)->Vec<u8>{
    let mut fields = vec![
        ("type",Value::int(input.kind())),("streamConnectionID",Value::int(id)),("audioFormat",Value::int(input.format().mask())),
        ("audioType",Value::str("speechRecognition")),("input",Value::bool(true)),("audioLatencyMs",Value::int(0)),
        ("dataPort",Value::int(data.into())),("spf",Value::int(input.format().spf())),("supportsRTPPacketRedundancy",Value::bool(false)),
    ];
    if input.format().is_eld() {
        fields.extend([("ct", Value::int(8)), ("sr", Value::int(input.format().rate().into()))]);
    }
    if let Some(port) = control { fields.push(("controlPort",Value::int(port.into()))); }
    bplist::encode(&Value::dict(vec![("streams",Value::array(vec![Value::dict(fields)]))]))
}

pub(crate) fn teardown(kind:i64,id:i64)->Vec<u8>{bplist::encode(&Value::dict(vec![("streams",Value::array(vec![Value::dict(vec![
    ("type",Value::int(kind)),("streamConnectionID",Value::int(id)),
])]))]))}
pub fn input_key(shared:&[u8;32],id:u64)->[u8;32]{
    crate::crypto::hkdf_sha512(shared,format!("DataStream-Salt{id}").as_bytes(),b"DataStream-Input-Encryption-Key",32).try_into().unwrap()
}
pub(crate) fn normalized(ip:std::net::IpAddr)->std::net::IpAddr {match ip {std::net::IpAddr::V6(v)=>v.to_ipv4_mapped().map(std::net::IpAddr::V4).unwrap_or(ip),_=>ip}}

// Only allowlisted scalar facts: never dump a response plist (keys, UUIDs or speech).
fn scalar(value:Option<&Value>)->String {match value {
    None=>"absent".into(), Some(Value::Int(n))=>n.to_string(),
    Some(Value::Bool(b))=>b.to_string(), Some(_)=>"invalid-type".into(),
}}
fn setup_summary(root:&Value,id:i64)->String {
    let streams=root.get("streams");
    let shape=match streams {None=>"absent",Some(Value::Array(_))=>"array",Some(_)=>"invalid-type"};
    let entries=streams.and_then(Value::as_array);
    let details=entries.into_iter().flatten().take(8).enumerate().map(|(i,s)| {
        let cid=match s.get("streamConnectionID") {None=>"absent",Some(Value::Int(n)) if *n==id=>"match",Some(Value::Int(_))=>"mismatch",Some(_)=>"invalid-type"};
        let audio_type=match s.get("audioType") {None=>"absent",Some(Value::String(v)) if v=="speechRecognition"=>"speechRecognition",Some(_)=>"other"};
        format!("#{i}[type={} status={} input={} audioType={audio_type} audioFormat={} id={cid} dataPort={} controlPort={} spf={}]",
            scalar(s.get("type")),scalar(s.get("status")),scalar(s.get("input")),scalar(s.get("audioFormat")),
            scalar(s.get("dataPort")),scalar(s.get("controlPort")),scalar(s.get("spf")))
    }).collect::<Vec<_>>().join(" ");
    format!("root={} status={} streams={shape} count={} entries=[{details}] (max8; IDs/keys omitted)",
        if matches!(root,Value::Dict(_)){"dict"}else{"invalid-type"},scalar(root.get("status")),entries.map_or(0,Vec::len))
}
fn accepted_stream(root:&Value,id:i64,input:InputStream)->Result<&Value,String> {
    if !matches!(root,Value::Dict(_)){return Err("SETUP root is not a dictionary".into());}
    if root.get("status").is_some_and(|s|s.as_int()!=Some(0)){return Err("SETUP root business rejection/invalid status".into());}
    let stream=crate::screen_session::setup_stream::select_audio(root,input.kind(),id,false)?;
    if stream.get("status").is_some_and(|s|s.as_int()!=Some(0)){return Err("SETUP stream business rejection/invalid status".into());}
    if stream.get("streamConnectionID").is_some_and(|s|s.as_int()!=Some(id)){return Err("SETUP connection ID mismatch/invalid type".into());}
    if stream.get("input").is_some_and(|v|v.as_bool()!=Some(true)){return Err("SETUP input direction mismatch".into());}
    if stream.get("audioFormat").is_some_and(|v|v.as_int()!=Some(input.format().mask())){return Err("SETUP audio format mismatch".into());}
    if stream.get("audioType").is_some_and(|v|v.as_str()!=Some("speechRecognition")){return Err("SETUP audio type mismatch".into());}
    if input.format().is_eld() {
        for (name, expected) in [("sr", i64::from(input.format().rate())), ("ct", 8),
            ("spf", input.format().spf()), ("ch", 1), ("ss", 16)] {
            if stream.get(name).is_some_and(|v| v.as_int() != Some(expected)) {
                return Err(format!("AAC-ELD input SETUP {name} mismatch"));
            }
        }
        crate::airplay::optional_control_port(stream)?;
    }
    Ok(stream)
}

// Preserve the existing timestamp/SSRC AAD and explicit trailing nonce. Only the
// payload offset varies when a receiver includes RTP CSRCs or an extension.
fn input_rtp_header(kind:u8,wire:&[u8])->Option<usize> {
    if wire.len()<36 || wire.len()>8192 || wire[0]&0xe0!=0x80 || wire[1]&127!=kind {return None;}
    let mut header=12+usize::from(wire[0]&15)*4;
    if wire[0]&0x10!=0 {
        let extension=wire.get(header..header+4)?;
        header+=4+usize::from(u16::from_be_bytes([extension[2],extension[3]]))*4;
    }
    let body=wire.len().checked_sub(header+8)?;
    (16..=4112).contains(&body).then_some(header)
}

#[derive(Default,Debug)]
pub struct Stats {pub packets:u64,pub authenticated:u64,pub samples:u64,pub peak:u32,pub lost:u64,pub duplicates:u64,pub reordered:u64,pub rejected:u64,pub decode_errors:u64,sum:f64,last_nonce:Option<u64>,last_seq:Option<u16>}
impl Stats {
    // A sender may restart its RTP sequence, but a key's authenticated nonce never rolls back.
    pub(crate) fn reset_sequence(&mut self) { self.last_seq = None; }

    pub(crate) fn open(&mut self,kind:u8,wire:&[u8],key:&[u8;32])->Result<Vec<u8>,&'static str>{
        self.packets+=1;
        let header = input_rtp_header(kind,wire).ok_or_else(|| { self.rejected+=1; "invalid RTP framing/type" })?;
        let n=wire.len();let nonce=u64::from_le_bytes(wire[n-8..].try_into().unwrap());
        let payload=crate::crypto::chacha_open(key,&crate::crypto::nonce64(nonce),&wire[header..n-8],&wire[4..12]).map_err(|_|{self.rejected+=1;"authentication failed"})?;
        self.authenticated+=1;
        if self.last_nonce.is_some_and(|v|nonce<=v){self.duplicates+=1;return Err("replayed/reordered nonce");}
        let seq=u16::from_be_bytes(wire[2..4].try_into().unwrap());
        if let Some(last)=self.last_seq {let delta=seq.wrapping_sub(last);if delta==0||delta>=32768 {self.reordered+=1;return Err("old sequence");}self.lost+=u64::from(delta-1);}
        self.last_seq=Some(seq);self.last_nonce=Some(nonce);Ok(payload)
    }
    fn pcm(&mut self,pcm:&[i16]){for s in pcm {let v=i32::from(*s);self.peak=self.peak.max(v.unsigned_abs());self.sum+=f64::from(v)*f64::from(v);}self.samples+=pcm.len() as u64;}
    fn line(&self,rate:u32)->String {format!("packets={} authenticated={} samples={} rate={} peak={} rms={:.1} lost={} duplicate={} reordered={} rejected={} decodeErrors={}; PCM not saved, level is not recognition confirmation",self.packets,self.authenticated,self.samples,rate,self.peak,if self.samples==0 {0.0}else{(self.sum/self.samples as f64).sqrt()},self.lost,self.duplicates,self.reordered,self.rejected,self.decode_errors)}
}

pub fn spawn(control:Arc<RtspChannel>,factory:Arc<dyn SocketProvider>,shared:Option<[u8;32]>,params:&AirplayParams,info:&Value,stop:Arc<Notify>)->Option<tokio::task::JoinHandle<()>>{
    let trigger=params.microphone_probe.clone()?;
    let Some(shared)=shared else{crate::emit_log("MIC-PROBE: role=speechRecognition requires encrypted paired session");return None;};
    let Some(format) = independent_format(info) else {
        if shared_format(info).is_none() { crate::emit_log("MIC-PROBE: role=speechRecognition no compatible assistant input (type107/shared100), see CALL-AUDIO for telephony"); }
        return None;
    };
    // When both paths are available, the auxiliary controller owns this trigger.
    if shared_format(info).is_some() { return None; }
    let input_stream = InputStream::Independent(format);
    let (guard, mut rx) = trigger.arm();
    let host=params.car_ip.clone();let port=params.airplay_port;
    if trigger.carwith.is_some() {
        crate::emit_log(&format!("CARWITH-MIC: armed declared type107 {format:?}; await authenticated RECOG_START"));
    } else {
        crate::emit_log(&format!("MIC-PROBE: role=speechRecognition armed type107 {format:?}; long voice press toggles <=20s sample"));
    }
    Some(crate::callback_context::spawn(async move{
        let mut handled=0;
        loop {
            let generation=*rx.borrow_and_update();
            if !guard.current() { return; }
            if generation&1==0 || generation==handled {
                tokio::select!{biased;_=stop.notified()=>return,change=rx.changed()=>if change.is_err(){return;}};continue;
            }
            handled=generation;
            let session = InputSession { control: &control, factory: factory.as_ref(), shared: &shared, host: &host, port };
            if matches!(session.capture_independent(input_stream, &mut rx, stop.notified(), &trigger, generation).await,
                IndependentResult::Stopped) { return; }
            trigger.finish(generation);
            if control.is_closed(){return;}
        }
    }))
}

pub(crate) struct InputSession<'a> {
    pub(crate) control: &'a RtspChannel,
    pub(crate) factory: &'a dyn SocketProvider,
    pub(crate) shared: &'a [u8;32],
    pub(crate) host: &'a str,
    pub(crate) port: u16,
}

enum Decoder {
    Opus(crate::opus::OpusDecoder),
    Pcm(u32),
    Eld(u32, Box<EldUplink<call_aac_eld::Decoder>>),
}

// Some CarWith sources never send MIC_RECORD_END. Only shared recognition
// holds the media slot. Count actual decoded mono samples, never elapsed time
// without packets. A quiet start or a short prompt must not arm the endpoint.
#[derive(Default)]
struct SharedSpeechEnd {
    active_ms: u32,
    quiet_ms: u32,
    samples: u32,
    squares: u64,
}

impl SharedSpeechEnd {
    fn observe(&mut self, pcm: &[i16], rate: u32) -> bool {
        const FRAME_MS: u32 = 20;
        const ARM_MS: u32 = 240;
        const END_MS: u32 = 1200;
        for &sample in pcm {
            self.squares += i64::from(sample).pow(2) as u64;
            self.samples += 1;
            if self.samples < rate / (1000 / FRAME_MS) { continue; }
            let mean_square = self.squares / u64::from(self.samples);
            self.samples = 0;
            self.squares = 0;
            if self.active_ms < ARM_MS {
                // About -38 dBFS to arm, -48 dBFS to count as quiet.
                self.active_ms = if mean_square >= 400 * 400 {
                    self.active_ms + FRAME_MS
                } else {
                    self.active_ms.saturating_sub(FRAME_MS)
                };
            } else if mean_square <= 128 * 128 {
                self.quiet_ms += FRAME_MS;
                if self.quiet_ms >= END_MS { return true; }
            } else {
                self.quiet_ms = 0;
            }
        }
        false
    }
}

impl Decoder {
    async fn new(format: InputFormat) -> Result<Self, String> {
        match format {
            InputFormat::Opus16 | InputFormat::Opus24 =>
                crate::opus::OpusDecoder::new(format.rate()).map(Self::Opus).map_err(|e| e.to_string()),
            InputFormat::Pcm16 | InputFormat::Pcm24 => Ok(Self::Pcm(format.rate())),
            InputFormat::Eld16 | InputFormat::Eld24 => {
                let rate = format.rate();
                let open = tokio::task::spawn_blocking(move || call_aac_eld::Decoder::recognition(rate));
                let codec = tokio::time::timeout(Duration::from_secs(1), open).await
                    .map_err(|_| "assistant AAC-ELD decoder open timed out")?
                    .map_err(|e| e.to_string())??;
                Ok(Self::Eld(rate, Box::new(EldUplink::from_decoder(codec, rate))))
            }
        }
    }

    fn rate(&self) -> u32 {
        match self { Self::Opus(decoder) => decoder.rate, Self::Pcm(rate) | Self::Eld(rate, _) => *rate }
    }

    fn poll_at(&self) -> Option<tokio::time::Instant> {
        match self { Self::Eld(_, decoder) => decoder.poll_at(), _ => None }
    }

    fn decode(&mut self, packet: Option<(u16, Vec<u8>)>) -> Result<Option<Vec<i16>>, String> {
        match (self, packet) {
            (Self::Eld(_, decoder), packet) => {
                let now = tokio::time::Instant::now();
                let decoded = match packet {
                    Some((port, au)) => {
                        if !call_aac_eld::valid_au_size(au.len()) { return Err("invalid AAC-ELD AU size".into()); }
                        decoder.offer(au, port, now)?
                    }
                    None => decoder.progress(now)?,
                };
                Ok(decoded.map(|(_, bytes)| bytes.chunks_exact(2)
                    .map(|s| i16::from_le_bytes([s[0], s[1]])).collect()))
            }
            (Self::Opus(decoder), Some((_, payload))) => decoder.decode(&payload).map(Some).map_err(|e| e.to_string()),
            (Self::Pcm(_), Some((_, payload))) => {
                if payload.is_empty() || payload.len() % 2 != 0 { return Err("invalid PCM16 payload".into()); }
                Ok(Some(payload.chunks_exact(2).map(|s| i16::from_be_bytes([s[0], s[1]])).collect()))
            }
            (_, None) => Ok(None),
        }
    }
}

impl InputSession<'_> {
pub(crate) async fn capture_independent(&self, input: InputStream, rx: &mut watch::Receiver<u64>,
    stop: impl std::future::Future<Output=()>, trigger: &Arc<ProbeControl>, generation: u64) -> IndependentResult {
    let mut id = None;
    let mut refused = false;
    let result = self.sample(input, rx, stop, trigger, generation, Duration::from_secs(20), false, None, || true, |event| match event {
        Allocation::Proposed(stream) => id = Some(stream),
        Allocation::Refused => refused = true,
    }).await;
    let stopped = result.as_ref().is_err_and(|error| error.starts_with("session stopped"));
    if let Some(id) = id {
        if let Err(error) = close(self.control, input, id).await {
            crate::emit_log(&format!("MIC-PROBE: role=speechRecognition type107 cleanup failed: {error}"));
            return if stopped { IndependentResult::Stopped } else { IndependentResult::CleanupUnconfirmed };
        }
    }
    match result {
        Ok(stats) => crate::emit_log(&format!("MIC-PROBE: role=speechRecognition stopped packets={} decoded_samples={}", stats.packets, stats.samples)),
        Err(error) => crate::emit_log(&format!("MIC-PROBE: role=speechRecognition stopped error={error}; media/control retained")),
    }
    if stopped { IndependentResult::Stopped }
    // The self-ASR lease has already signalled fallback to the phone on zero PCM.
    // Only a still-waiting client can retry capture on a shared stream.
    else if refused && !trigger.self_asr { IndependentResult::Refused }
    else { IndependentResult::Finished }
}

pub(crate) async fn sample(&self,input:InputStream,rx:&mut watch::Receiver<u64>,stop:impl std::future::Future<Output=()>,trigger:&Arc<ProbeControl>,generation:u64,
    limit:Duration,learn_sender_port:bool,duplex:Option<crate::aux_audio::duplex::Grant<'_>>,valid:impl Fn()->bool,mut allocated:impl FnMut(Allocation))->Result<Stats,String>{
    let Self { control, factory, shared, host, port } = *self;
    tokio::pin!(stop);
    let generation_valid = || trigger.generation() == generation && valid();
    if !generation_valid() { return Err("capture superseded before SETUP".into()); }
    let capture_token = trigger.capture_token(generation);
    let mut asr_lease = AsrLease {
        generation,
        inner: capture_token.map(|token| (trigger.clone(), token, input.format().rate())),
        delivered_pcm: false,
        session_stopped: false,
    };
    let peer=host.trim_matches(['[',']']).split('%').next().unwrap_or("").parse::<std::net::IpAddr>().map(normalized).map_err(|_|"probe requires numeric car IP")?;
    let mut decoder = tokio::select! {
        biased;
        _ = &mut stop => { asr_lease.session_stopped = true; return Err("session stopped".into()); }
        result = Decoder::new(input.format()) => match result {
            Ok(decoder) => decoder,
            Err(error) => {
                if input.format().is_eld() && generation_valid() { allocated(Allocation::Refused); }
                return Err(error);
            }
        }
    };
    let data=factory.open_udp(host,0).ok_or("network-bound receive socket unavailable")?;
    let ctrl=if matches!(input, InputStream::Independent(_)) {
        Some(factory.open_udp(host,0).ok_or("network-bound control socket unavailable")?)
    } else { None };
    let data_port=data.local_addr().map_err(|e|e.to_string())?.port();
    let control_port=ctrl.as_ref().map(|socket| socket.local_addr().map(|addr| addr.port())).transpose().map_err(|e| e.to_string())?;
    if data_port==0 || control_port==Some(0) {return Err("unbound receive port".into());}
    let id=crate::airplay::random_positive_i64();let key=input_key(shared,id as u64);
    crate::traffic_qos::configure_audio(&data, "speech_input_rtp", true, control.trace_id(), id);
    if let Some(socket) = &ctrl {
        crate::traffic_qos::configure_audio(socket, "speech_input_rtcp", true, control.trace_id(), id);
    }
    let uri=crate::rtsp_uri::audio_uri(host,port);
    let started=std::time::Instant::now();
    crate::emit_log(&format!("MIC-PROBE: role=speechRecognition RTSP#{} SETUP type{} input=true {:?} mono dataPort={data_port} controlPort={control_port:?}",control.trace_id(),input.kind(),input.format()));
    // Every attempted allocation is retired by type AND connection ID, including timeout/bad replies.
    let setup_body=description(input,id,data_port,control_port);
    if !generation_valid() { return Err("capture superseded before SETUP".into()); }
    allocated(Allocation::Proposed(id));
        // Let the bounded transaction finish even if recognition stops while
        // writing. Dropping a partial encrypted write would close RTSP itself.
        let reply = control.request("SETUP", &uri, &setup_body, "application/x-apple-binary-plist", &[], Duration::from_secs(3)).await?;
        if crate::aux_setup::format_rejected(&reply) { allocated(Allocation::Refused); }
        if matches!(input, InputStream::Independent(_)) && !generation_valid() {
            return Err("capture cancelled during SETUP".into());
        }
        let parsed=bplist::parse_rtsp(&reply.body);
        crate::emit_log(&format!("MIC-PROBE: role=speechRecognition RTSP#{} CSeq={:?} SETUP response status={} bytes={} {}; RTSP success alone is not input acceptance",
            control.trace_id(),reply.cseq(),reply.status(),reply.body.len(),parsed.as_ref().map(|root|setup_summary(root,id)).unwrap_or_else(|_|"body=empty-or-invalid-bplist".into())));
        if reply.status()!=200{return Err(format!("input SETUP rejected status={}",reply.status()));}
        let root=parsed.map_err(|_|"SETUP empty/invalid binary plist")?;
        let stream = accepted_stream(&root,id,input)?;
        let advertised_port = match input {
            InputStream::Independent(_) => None,
            InputStream::Shared(_) => {
                if stream.get("streamConnectionID").and_then(Value::as_int) != Some(id) {
                    return Err("shared input SETUP did not confirm streamConnectionID".into());
                }
                Some(stream.get("dataPort").and_then(crate::airplay::valid_port)
                    .ok_or("shared input SETUP missing peer dataPort")?)
            }
        };
        // A valid late SETUP still occupies main audio until its scoped cleanup ACK.
        if advertised_port.is_some() { control.udp_media.set(input.kind(), true); }
        if !generation_valid() { return Err("capture cancelled during SETUP".into()); }
        let mut output = if let (Some(grant), Some(port)) = (duplex, advertised_port) {
            let mut address = std::net::SocketAddr::new(peer, port);
            match (&mut address, data.local_addr()) {
                (std::net::SocketAddr::V4(v4), Ok(local)) if local.is_ipv6() => {
                    address = std::net::SocketAddr::new(v4.ip().to_ipv6_mapped().into(), port);
                }
                (std::net::SocketAddr::V6(v6), _) => {
                    if let Some(scope) = host.trim_matches(['[',']']).split_once('%').and_then(|(_, s)| s.parse().ok()) {
                        v6.set_scope_id(scope);
                    }
                }
                _ => {}
            }
            let sync = stream.get("controlPort").and_then(crate::airplay::valid_port);
            if stream.get("spf").is_some_and(|v| v.as_int() != Some(input.format().spf())) {
                crate::emit_log("CARWITH-VR: shared type100 unexpected spf, defer reply");
                None
            } else {
                crate::aux_audio::duplex::Sender::new(grant, address, sync, crate::airplay::stream_key(shared,id as u64), input.format())
                    .map_err(|e| crate::emit_log(&format!("CARWITH-VR: shared type100 output unavailable: {e}"))).ok()
            }
        } else { None };
        let mut reply_tick = tokio::time::interval(Duration::from_millis(20));
        reply_tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
        // DiPlay advertises its downlink listener in SETUP. Its separate uplink
        // socket can be identified only by a valid RTP packet from the car IP.
        let mut sender_port = if learn_sender_port { None } else { advertised_port };
        crate::emit_log("MIC-PROBE: role=speechRecognition SETUP accepted; awaiting authenticated RTP, not recording confirmation");
        let mut stats=Stats::default();let mut wire=[0u8;8193];let mut feedback=[0u8;2048];
        let mut tick=tokio::time::interval(Duration::from_secs(1));tick.tick().await;
        let mut last_packet=std::time::Instant::now();
        let mut speech_end = (matches!(input, InputStream::Shared(_)) && trigger.carwith.is_some())
            .then(SharedSpeechEnd::default);
        loop {
            let poll_at = decoder.poll_at();
            let packet = tokio::select!{biased;
            _=&mut stop=>{asr_lease.session_stopped=true;crate::emit_log(&format!("MIC-PROBE: role=speechRecognition final {}",stats.line(decoder.rate())));return Err("session stopped".into());},
            _=rx.changed()=>{rx.borrow_and_update();break;},
            _=tick.tick()=>{
                crate::emit_log(&format!("MIC-PROBE: role=speechRecognition {}",stats.line(decoder.rate())));
                if !generation_valid() { return Err("capture ownership changed".into()); }
                if started.elapsed()>=limit {break;}
                let first_packet_timeout = if trigger.self_asr { Duration::from_secs(2) } else { Duration::from_secs(5) };
                if stats.authenticated==0&&started.elapsed()>=first_packet_timeout{return Err(format!("no authenticated microphone RTP within {}s", first_packet_timeout.as_secs()));}
                if stats.authenticated>0&&last_packet.elapsed()>=Duration::from_secs(3){return Err("microphone RTP idle 3s".into());}
                continue;
            },
            scheduled=reply_tick.tick(), if output.is_some()=>{
                if !generation_valid() { return Err("capture ownership changed".into()); }
                let periods = 1 + scheduled.elapsed().as_millis() as u32 / 20;
                if let Err(e) = output.as_mut().unwrap().tick(&data, rx, generation, periods) {
                    crate::emit_log(&format!("CARWITH-VR: shared type100 output failed, defer unsent reply: {e}"));
                    output = None;
                }
                continue;
            },
            packet=async { match &ctrl { Some(socket) => socket.recv_from(&mut feedback).await, None => std::future::pending().await } }=>{if packet.is_err(){return Err("control UDP closed".into());} continue;},
            _ = async { if let Some(at) = poll_at { tokio::time::sleep_until(at).await } }, if poll_at.is_some() => None,
            packet=data.recv_from(&mut wire)=>{
                let(n,source)=packet.map_err(|e|e.to_string())?;
                if !generation_valid() { return Err("capture ownership changed".into()); }
                if normalized(source.ip())!=peer || sender_port.is_some_and(|port| port != source.port()) {continue;}
                let before=stats.authenticated;
                let Ok(payload)=stats.open(input.kind() as u8,&wire[..n],&key) else{continue;};
                if learn_sender_port && sender_port.is_none() {
                    sender_port = Some(source.port());
                    crate::emit_log(&format!("MIC-PROBE: role=speechRecognition authenticated uplink port={} advertisedDataPort={advertised_port:?}", source.port()));
                }
                if before==0 {crate::emit_log("MIC-PROBE: role=speechRecognition first authenticated RTP; decoder/recognition not yet confirmed");}
                last_packet=std::time::Instant::now();
                Some((source.port(), payload))
            }
            };
            if !generation_valid() { return Err("capture superseded".into()); }
            match decoder.decode(packet) {
                Ok(Some(pcm)) => {
                    if stats.samples==0 && !pcm.is_empty(){crate::emit_log("MIC-PROBE: role=speechRecognition first decoded PCM; assistant recognition and audible output remain unconfirmed");}
                    stats.pcm(&pcm);
                    if !generation_valid() {return Err("capture superseded".into());}
                    if let Some(token) = capture_token.filter(|_| !pcm.is_empty()) {
                        asr_lease.delivered_pcm = true;
                        let bytes:Vec<u8>=pcm.iter().flat_map(|s|s.to_le_bytes()).collect();
                        crate::emit_microphone_pcm(trigger.owner,token,&bytes,decoder.rate(),false);
                    }
                    if let Some(target)=trigger.carwith.as_ref(){target.push(generation,&pcm,decoder.rate())?;}
                    if speech_end.as_mut().is_some_and(|end| end.observe(&pcm, decoder.rate()))
                        && !output.as_ref().is_some_and(|sender| sender.has_ready_reply()) {
                        crate::emit_log("CARWITH-MIC: shared type100 speech followed by 1200ms quiet; end capture");
                        break;
                    }
                },
                Ok(None) => continue,
                Err(e) => {
                    stats.decode_errors+=1;
                    if input.format().is_eld() || stats.decode_errors>=8{return Err(format!("microphone decode failed: {e}"));}
                }
            }
        }
        crate::emit_log(&format!("MIC-PROBE: role=speechRecognition final {}",stats.line(decoder.rate())));Ok(stats)
}
}

pub(crate) async fn close(control: &RtspChannel, input: InputStream, id: i64) -> Result<(), String> {
    close_audio(control, input.kind(), id, "speechRecognition").await
}

pub(crate) async fn close_audio(control: &RtspChannel, kind: i64, id: i64, role: &str) -> Result<(), String> {
    if control.is_closed() { return Err("control closed".into()); }
    let reply = control.request("TEARDOWN", "/", &teardown(kind, id), "application/x-apple-binary-plist", &[], Duration::from_secs(1)).await?;
    audio_teardown_ack(&reply, kind, id, role)
}

pub(crate) fn speech_teardown_ack(reply: &RtspMessage, kind: i64, id: i64) -> Result<(), String> {
    audio_teardown_ack(reply, kind, id, "speechRecognition")
}

pub(crate) fn audio_teardown_ack(reply: &RtspMessage, kind: i64, id: i64, role: &str) -> Result<(), String> {
    validate_audio_teardown(reply, kind, id, role, true)
}

pub(crate) fn validate_audio_teardown(reply: &RtspMessage, kind: i64, id: i64, role: &str, require_row_id: bool) -> Result<(), String> {
    const AIRPLAY_NOT_FOUND: i64 = -6727; // R14G17 CommonServices kNotFoundErr.
    if !reply.first_line.starts_with("RTSP/") { return Err("AUDIO_TEARDOWN missing RTSP confirmation".into()); }
    let validate_scope = |row: &Value| {
        if row.get("dataPort").is_some() || row.get("controlPort").is_some()
            || row.get("type").is_some_and(|value| value.as_int() != Some(kind))
            || row.get("streamConnectionID").is_some_and(|value| value.as_int() != Some(id))
            || row.get("audioType").is_some_and(|value| value.as_str() != Some(role)) {
            return Err("AUDIO_TEARDOWN result does not describe the requested stream");
        }
        Ok(())
    };
    if let Ok(root) = bplist::parse_rtsp(&reply.body) {
        validate_scope(&root)?;
        if root.get("streams").is_some() {
            let [row] = root.get("streams").and_then(Value::as_array).map(Vec::as_slice).unwrap_or(&[]) else {
                return Err("AUDIO_TEARDOWN unscoped stream results".into());
            };
            validate_scope(row)?;
            let status = row.get("status");
            // Some media receivers omit an ID in a successful type result. An
            // explicit mismatch was rejected above. Not-found must name our ID.
            if row.get("type").and_then(Value::as_int) != Some(kind) ||
                (require_row_id || status.and_then(Value::as_int) == Some(AIRPLAY_NOT_FOUND))
                    && row.get("streamConnectionID").is_none() {
                return Err("AUDIO_TEARDOWN stream result does not identify the requested stream".into());
            }
            if status.and_then(Value::as_int) == Some(AIRPLAY_NOT_FOUND) && matches!(reply.status(), 200 | 404) &&
                root.get("status").is_none_or(|value| matches!(value.as_int(), Some(0 | AIRPLAY_NOT_FOUND))) {
                crate::emit_log(&format!("AUDIO_TEARDOWN: type={kind} role={role} stream already absent by connection ID"));
                return Ok(());
            }
            if status.is_some_and(|value| value.as_int() != Some(0)) {
                return Err("AUDIO_TEARDOWN rejected the requested stream".into());
            }
        }
    }
    crate::resource_trace::validate_ack("AUDIO_TEARDOWN", reply)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn quiet_endpoint_requires_activity_then_uninterrupted_quiet_at_the_decoded_rate() {
        for rate in [16_000, 24_000, 48_000] {
            let mut end = SharedSpeechEnd::default();
            let mut feed = |ms: usize, amplitude| vec![amplitude; rate as usize * ms / 1000]
                .chunks(173).any(|pcm| end.observe(pcm, rate));
            assert!(!feed(2000, 0));
            assert!(!feed(100, i16::MIN));
            assert!(!feed(1800, 35));
            assert!(!feed(600, 1000));
            assert!(!feed(1180, 40));
            assert!(!feed(300, 200));
            assert!(!feed(1180, 40));
            assert!(feed(20, 40));
        }
    }
    #[test]
    fn shared_main_input_uses_the_same_declared_bidirectional_format_and_prefers_type107() {
        let row = |kind, role, input, output| Value::dict(vec![
            ("type", Value::int(kind)), ("audioType", Value::str(role)),
            ("audioInputFormats", Value::int(input)), ("audioOutputFormats", Value::int(output)),
        ]);
        let info = |rows| Value::dict(vec![("audioFormats", Value::array(rows))]);
        let pcm = row(100, "speechRecognition", 16, 16);
        assert_eq!(shared_format(&info(vec![pcm.clone()])), Some(InputFormat::Pcm16));
        assert_eq!(shared_format(&info(vec![pcm, row(107, "speechRecognition", 1 << 28, 0)])), Some(InputFormat::Pcm16));
        assert_eq!(shared_format(&info(vec![row(100, "speechRecognition", 1 << 28, 1 << 28)])), Some(InputFormat::Opus16));
        for rejected in [
            row(100, "media", 16, 16), row(100, "speechRecognition", 16, 1 << 15),
            row(100, "speechRecognition", 1 << 26, 1 << 27), row(100, "speechRecognition", -1, -1),
        ] {
            assert_eq!(shared_format(&info(vec![rejected])), None);
        }
    }

    #[test]
    fn magic_car_link_roles_have_independent_format_and_enablement_checks() {
        let row = |kind, role, input, output| Value::dict(vec![
            ("type", Value::int(kind)), ("audioType", Value::str(role)),
            ("audioInputFormats", Value::int(input)), ("audioOutputFormats", Value::int(output)),
        ]);
        let info = |rows| Value::dict(vec![("audioFormats", Value::array(rows))]);
        let phone = row(100, "telephony", 1 << 26, 1 << 26);
        let mic = row(107, "speechRecognition", 1 << 27, 0);
        let caps = info(vec![phone.clone(), mic.clone()]);
        assert_eq!(independent_format(&caps), Some(InputFormat::Eld24));
        assert_eq!(shared_format(&caps), None);
        let summary = crate::call_audio::capability_summary(&caps, true, true);
        assert!(summary.contains("AAC-ELD/16000Hz/1ch/spf=480/0x4000000"));
        assert!(summary.contains("gate=candidate") && !summary.contains("24000Hz"));
        assert!(crate::call_audio::capability_summary(&caps, true, false).contains("gate=calls_disabled"));
        assert!(crate::call_audio::capability_summary(&caps, false, true).contains("gate=audio_disabled"));
        assert!(crate::call_audio::capability_summary(&info(vec![mic]), true, true).contains("gate=no_duplex_match"));
        assert_eq!(shared_format(&info(vec![phone])), None);
        assert_eq!(independent_format(&info(vec![row(107, "telephony", 1<<27, 0)])), None);
        assert_eq!(independent_format(&info(vec![row(107, "speechRecognition", -1, 0)])), None);
        let both = (1<<26) | (1<<28);
        assert_eq!(independent_format(&info(vec![row(107,"speechRecognition",both,0)])), Some(InputFormat::Opus16));
        assert_eq!(shared_format(&info(vec![row(100,"speechRecognition",both,both)])), Some(InputFormat::Opus16));
        assert_eq!(shared_format(&info(vec![row(100,"speechRecognition",16 | (1<<26),16 | (1<<26))])), Some(InputFormat::Pcm16));
        assert_eq!(shared_format(&info(vec![row(100,"speechRecognition",1<<26,0), row(100,"speechRecognition",0,1<<26)])), None);
        assert_eq!(shared_format(&info(vec![row(100,"speechRecognition",1<<26,1<<26)])), Some(InputFormat::Eld16));
    }

    #[test]
    fn eld_recognition_checks_declared_clock_format_direction_and_identity() {
        for format in [InputFormat::Eld16, InputFormat::Eld24] {
            for input in [InputStream::Independent(format), InputStream::Shared(format)] {
                let setup = bplist::parse(&description(input, 42, 1234, None)).unwrap();
                let sent = accepted_stream(&setup, 42, input).unwrap();
                for (field, value) in [("spf",480),("sr",i64::from(format.rate())),("ct",8),("audioFormat",format.mask())] {
                    assert_eq!(sent.get(field).and_then(Value::as_int), Some(value));
                }
                let response = |key, value| Value::dict(vec![("streams",Value::array(vec![Value::dict(vec![
                    ("type",Value::int(input.kind())),(key,value),
                ])]))]);
                assert!(accepted_stream(&response("streamConnectionID",Value::int(42)),42,input).is_ok());
                for (name,bad) in [("sr",48000),("spf",512),("spf",320),("ct",32),("ch",2),("ss",24),
                    ("audioFormat", 1<<29),("streamConnectionID",43),("controlPort",-1)] {
                    assert!(accepted_stream(&response(name,Value::int(bad)),42,input).is_err(), "{name}");
                }
                assert!(accepted_stream(&response("input",Value::bool(false)),42,input).is_err());
                assert!(accepted_stream(&response("sr",Value::str("24000")),42,input).is_err());
            }
        }
    }

    #[test]
    fn microphone_uses_declared_24khz_and_keeps_16khz_preferred() {
        let info = |kind, bits| Value::dict(vec![("audioFormats", Value::array(vec![Value::dict(vec![
            ("type", Value::int(kind)), ("audioType", Value::str("speechRecognition")),
            ("audioInputFormats", Value::int(bits)), ("audioOutputFormats", Value::int(bits)),
        ])]))]);
        assert_eq!(independent_format(&info(107, 1 << 29)), Some(InputFormat::Opus24));
        assert_eq!(independent_format(&info(107, (1 << 28) | (1 << 29))), Some(InputFormat::Opus16));
        assert_eq!(shared_format(&info(100, 1 << 29)), Some(InputFormat::Opus24));
        assert_eq!(shared_format(&info(100, 1 << 6)), Some(InputFormat::Pcm24));
        assert_eq!(shared_format(&info(100, (1 << 4) | (1 << 29))), Some(InputFormat::Pcm16));
        let setup = bplist::parse(&description(InputStream::Independent(InputFormat::Opus24), 42, 1234, None)).unwrap();
        let stream = &setup.get("streams").unwrap().as_array().unwrap()[0];
        assert_eq!(stream.get("audioFormat").and_then(Value::as_int), Some(1 << 29));
        assert_eq!(stream.get("spf").and_then(Value::as_int), Some(480));
    }
    #[test] fn setup_200_without_input_stream_is_not_acceptance() {
        for root in [Value::dict(vec![]),Value::dict(vec![("streams",Value::array(vec![]))]),
            Value::dict(vec![("streams",Value::array(vec![Value::dict(vec![("dataPort",Value::int(6000))])]))]),
            Value::dict(vec![("streams",Value::array(vec![Value::dict(vec![("type",Value::int(110))])]))])] {
            assert!(accepted_stream(&root,42,InputStream::Independent(InputFormat::Opus16)).is_err());
            let summary=setup_summary(&root,42);
            assert!(summary.contains("streams="));assert!(!summary.contains("id=match"));
        }
    }
    #[test] fn audio_setup_multistream_input_checks_direction_on_the_current_id() {
        for input in [InputStream::Independent(InputFormat::Opus16), InputStream::Shared(InputFormat::Opus16)] {
            let row = |id, direction| Value::dict(vec![
                ("type", Value::int(input.kind())), ("streamConnectionID", Value::int(id)),
                ("input", Value::bool(direction)),
            ]);
            let reply = |direction| Value::dict(vec![("streams", Value::array(vec![row(41, true), row(42, direction)]))]);
            assert_eq!(accepted_stream(&reply(true), 42, input).unwrap().get("streamConnectionID").and_then(Value::as_int), Some(42));
            assert!(accepted_stream(&reply(false), 42, input).is_err());
        }
    }
    #[test] fn input_reply_checks_business_direction_format_and_id() {
        let response=|fields|Value::dict(vec![("streams",Value::array(vec![Value::dict(fields)]))]);
        assert!(accepted_stream(&response(vec![("type",Value::int(107))]),42,InputStream::Independent(InputFormat::Opus16)).is_ok());
        for (field,value) in [("status",Value::int(-6722)),("status",Value::str("0")),
            ("streamConnectionID",Value::int(43)),("streamConnectionID",Value::str("42")),
            ("input",Value::bool(false)),("audioFormat",Value::int(1<<29)),("audioType",Value::str("media"))] {
            assert!(accepted_stream(&response(vec![("type",Value::int(107)),(field,value)]),42,InputStream::Independent(InputFormat::Opus16)).is_err(),"{field}");
        }
        let mut root=response(vec![("type",Value::int(107)),("streamConnectionID",Value::int(42))]);
        assert!(accepted_stream(&root,42,InputStream::Independent(InputFormat::Opus16)).is_ok());
        if let Value::Dict(fields)=&mut root {fields.push((Value::str("status"),Value::int(-1)));}
        assert!(accepted_stream(&root,42,InputStream::Independent(InputFormat::Opus16)).unwrap_err().contains("root business"));
        assert!(accepted_stream(&Value::dict(vec![("streams",Value::array(vec![Value::dict(vec![("type",Value::int(107))]);2]))]),42,InputStream::Independent(InputFormat::Opus16)).is_err());
    }
    #[test] fn response_summary_is_bounded_and_does_not_expose_secrets() {
        let root=Value::dict(vec![("streams",Value::array(vec![Value::dict(vec![
            ("type",Value::int(107)),("streamConnectionID",Value::int(987654321)),
            ("audioType",Value::str("SECRET")),("shk",Value::str("SECRET")),("uuid",Value::str("SECRET")),
        ]);20]))]);
        let summary=setup_summary(&root,42);
        assert!(summary.contains("count=20"));assert!(summary.contains("id=mismatch"));
        assert!(summary.contains("#7["));assert!(!summary.contains("#8["));
        assert!(!summary.contains("SECRET"));assert!(!summary.contains("987654321"));
    }
    fn packet(key:&[u8;32],seq:u16,nonce:u64)->Vec<u8>{
        packet_with_payload(key,seq,nonce,&[0xf8,0xff,0xfe])
    }
    fn packet_with_payload(key:&[u8;32],seq:u16,nonce:u64, payload:&[u8])->Vec<u8>{
        let mut header=vec![0x80,107];header.extend(seq.to_be_bytes());header.extend([0,0,0,0,0,0,0,1]);
        let cipher=crate::crypto::chacha_seal(key,&crate::crypto::nonce64(nonce),payload,&header[4..12]);
        header.extend(cipher);header.extend(nonce.to_le_bytes());header
    }
    #[test] fn input_only_capabilities_and_selective_cleanup(){
        for (kind,format,expected) in [(100,1<<28,false),(107,1<<29,true),(107,1<<28,true),(107,1<<30,false)] {
            let info=Value::dict(vec![("audioFormats",Value::array(vec![Value::dict(vec![
                ("type",Value::int(kind)),("audioType",Value::str("speechRecognition")),("audioInputFormats",Value::int(format)),
            ])]))]);assert_eq!(supported(&info),expected);
        }
        let setup=bplist::parse(&description(InputStream::Independent(InputFormat::Opus16),42,1234,Some(5678))).unwrap();
        let streams=setup.get("streams").unwrap().as_array().unwrap();assert_eq!(streams.len(),1);
        assert_eq!(streams[0].get("type").unwrap().as_int(),Some(107));
        assert_eq!(streams[0].get("dataPort").unwrap().as_int(),Some(1234));
        let cleanup=bplist::parse(&teardown(107,42)).unwrap();let streams=cleanup.get("streams").unwrap().as_array().unwrap();
        assert_eq!(streams.len(),1);assert_eq!(streams[0].get("type").unwrap().as_int(),Some(107));
        assert_eq!(streams[0].get("streamConnectionID").unwrap().as_int(),Some(42));
    }
    #[test] fn authenticated_input_rejects_corruption_replay_and_accounts_for_loss(){
        let key=input_key(&[7;32],42);
        let output=crate::crypto::hkdf_sha512(&[7;32],b"DataStream-Salt42",b"DataStream-Output-Encryption-Key",32);
        assert_ne!(key.as_slice(),output.as_slice());
        let mut stats=Stats::default();
        assert_eq!(stats.open(107,&packet(&key,65535,0),&key).unwrap(),vec![0xf8,0xff,0xfe]);
        assert!(stats.open(107,&packet(&key,65535,0),&key).is_err());
        let mut bad=packet(&key,0,1);bad[12]^=1;assert!(stats.open(107,&bad,&key).is_err());
        assert!(stats.open(107,&packet(&key,0,1),&key).is_ok());
        assert!(stats.open(107,&packet(&key,3,2),&key).is_ok());assert_eq!(stats.lost,2);
        assert!(stats.open(107,&packet(&key,2,3),&key).is_err());
        assert!(stats.open(107,&packet(&key,4,3),&key).is_ok());
        assert!(stats.open(107,&[0;12],&key).is_err());
        stats.pcm(&[i16::MIN,i16::MAX]);assert_eq!(stats.peak,32768);assert_eq!(stats.samples,2);
    }
    #[test] fn input_rtp_extensions_and_csrc_keep_authenticated_payload_and_replay_checks() {
        let key=input_key(&[7;32],42);
        let fixed=packet(&key,1,0);
        let mut extended=fixed[..12].to_vec();extended[0]=0x91; // one CSRC plus extension
        extended.extend([0,0,0,2, 0xbe,0xde,0,1, 1,2,3,4]);
        extended.extend_from_slice(&fixed[12..]);
        let mut stats=Stats::default();
        assert_eq!(stats.open(107,&extended,&key).unwrap(),vec![0xf8,0xff,0xfe]);
        assert!(stats.open(107,&extended,&key).is_err());
        let mut corrupt=extended.clone();corrupt[24]^=1;
        assert!(Stats::default().open(107,&corrupt,&key).is_err());
        for end in 0..extended.len() {let _=Stats::default().open(107,&extended[..end],&key);}
        extended[18]=255;extended[19]=255;
        assert!(Stats::default().open(107,&extended,&key).is_err());
        let mut padded=fixed;padded[0]|=0x20;
        assert!(Stats::default().open(107,&padded,&key).is_err());
    }
    #[test]
    fn self_asr_cancel_before_setup_and_late_cleanup_are_request_scoped() {
        let control = ProbeControl::for_self_asr(7);
        control.arm_test();
        control.start_asr(41);
        let first = control.generation();
        control.cancel_asr(41);
        assert_eq!(control.generation() & 1, 0);
        assert_eq!(control.capture_token(first), None);
        control.start_asr(42);
        let second = control.generation();
        control.cancel_asr(41);
        control.finish(first);
        assert_eq!(control.capture_token(first), None);
        assert_eq!(control.capture_token(second), Some(42));
        control.start_asr(43);
        assert_eq!(control.capture_token(second), None);
        assert_eq!(control.capture_token(control.generation()), Some(43));
    }
    #[test] fn self_asr_cancellation_is_capture_scoped_and_separate_from_carwith() {
        let control=ProbeControl::for_self_asr(0);control.arm_test();control.request(true);
        control.asr_token.store(42,Ordering::Release);let generation=control.generation();
        control.cancel_asr(41);assert_eq!(control.generation(),generation);
        control.cancel_asr(42);assert_eq!(control.generation()&1,0);
        control.request(true);control.asr_token.store(43,Ordering::Release);
        let next=control.generation();control.cancel_asr(42);assert_eq!(control.generation(),next);
        let carwith=ProbeControl::for_carwith();carwith.arm_test();carwith.request(true);
        carwith.asr_token.store(42,Ordering::Release);let generation=carwith.generation();
        carwith.cancel_asr(42);assert_eq!(carwith.generation(),generation);
    }
    #[test] fn late_capture_cleanup_does_not_cancel_a_new_recognition_request(){
        let control=ProbeControl::for_carwith();control.arm_test();control.request(true);let old=control.generation();
        control.request(false);control.request(true);let new=control.generation();assert_ne!(old,new);
        control.finish(old);assert_eq!(control.generation(),new);control.finish(new);assert_eq!(control.generation()&1,0);
    }
    #[test]
    fn rapid_restart_replacing_an_active_owner_requires_a_fresh_start() {
        let control = Arc::new(ProbeControl::for_carwith());
        let (old, mut rx) = control.arm();
        control.request(true);
        let first = *rx.borrow_and_update();
        let (new, _) = control.arm();
        assert!(rx.has_changed().unwrap());
        assert!(!old.current() && new.current());
        assert_eq!(control.generation(), first + 1);
        control.request(true);
        drop(old);
        assert_eq!(control.generation(), first + 4);
    }

    #[test]
    fn rapid_restart_late_arm_cleanup_cannot_stop_the_replacement_engine() {
        let control = Arc::new(ProbeControl::for_carwith());
        let (old, _) = control.arm();
        control.request(true);
        let before = control.generation();
        control.request(false);
        let (new, _) = control.arm();
        control.request(true);
        let current = control.generation();
        let mic = control.carwith.as_ref().unwrap();
        mic.push(current, &[22; 512], 16000).unwrap();
        drop(old);
        control.finish(before);
        assert_eq!(control.generation(), current);
        assert_eq!(mic.queued_bytes(), 1024);
        control.request(false);
        control.request(true);
        assert_eq!(control.generation() & 1, 1);
        drop(new);
        assert_eq!(control.generation() & 1, 0);
    }
    #[test] fn unarmed_voice_does_not_queue_a_probe(){
        let control=ProbeControl::new();let rx=control.tx.subscribe();control.toggle();assert!(!rx.has_changed().unwrap());
    }
    #[cfg(target_os="android")]
    struct Factory;
    #[cfg(target_os="android")]
    impl SocketProvider for Factory {
        fn open_tcp(&self,_:&str,_:u16,_:u32)->Option<tokio::net::TcpStream>{None}
        fn open_udp(&self,_:&str,_:u16)->Option<tokio::net::UdpSocket>{
            let socket=std::net::UdpSocket::bind("127.0.0.1:0").ok()?;socket.set_nonblocking(true).ok()?;
            tokio::net::UdpSocket::from_std(socket).ok()
        }
    }
    #[cfg(target_os="android")]
    async fn fixture(send_audio:bool,reply_kind:u8,format:InputFormat)->Result<Stats,String>{
        let encoded = format.is_eld().then(|| crate::call_aac_eld::recognition_test_frames(format.rate()));
        use tokio::io::{AsyncReadExt,AsyncWriteExt};
        async fn read(peer:&mut tokio::net::TcpStream)->crate::rtsp::RtspMessage {
            let mut bytes=Vec::new();let mut buf=[0;4096];loop {
                let n=peer.read(&mut buf).await.unwrap();assert!(n>0);bytes.extend(&buf[..n]);
                if let Some(request)=crate::rtsp::parse_rtsp_messages(&mut bytes).unwrap().pop(){return request;}
            }
        }
        async fn reply(peer:&mut tokio::net::TcpStream,cseq:i32,status:u16,body:&[u8]){
            peer.write_all(format!("RTSP/1.0 {status} Response\r\nCSeq: {cseq}\r\nContent-Length: {}\r\n\r\n",body.len()).as_bytes()).await.unwrap();peer.write_all(body).await.unwrap();
        }
        let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket=tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let(mut peer,_)=listener.accept().await.unwrap();let(r,w)=socket.into_split();let(control,_)=RtspChannel::spawn(r,w,None);
        let client=control.clone();
        let probe=Arc::new(ProbeControl::for_carwith());let (_armed,mut rx)=probe.arm();probe.request(true);
        rx.borrow_and_update();
        let input=probe.clone();let generation=input.generation();
        let capture=crate::callback_context::spawn(async move {
            let session = InputSession { control: &client, factory: &Factory, shared: &[7;32], host: "127.0.0.1", port: 7000 };
            let mut id = None;
            let stream = InputStream::Independent(format);
            let result = session.sample(stream, &mut rx, std::future::pending(), &input, generation, Duration::from_millis(250), false, None, || true, |event| {
                if let Allocation::Proposed(stream) = event { id = Some(stream); }
            }).await;
            if let Some(id) = id { close(&client, stream, id).await.unwrap(); }
            result
        });
        let request=tokio::time::timeout(Duration::from_secs(3),read(&mut peer)).await.unwrap();
        assert!(request.first_line.starts_with("SETUP "));
        let root=bplist::parse(&request.body).unwrap();let stream=&root.get("streams").unwrap().as_array().unwrap()[0];
        assert_eq!(stream.get("audioFormat").and_then(Value::as_int), Some(format.mask()));
        assert_eq!(stream.get("spf").and_then(Value::as_int), Some(format.spf()));
        let id=stream.get("streamConnectionID").unwrap().as_int().unwrap();let port=stream.get("dataPort").unwrap().as_int().unwrap() as u16;
        let body=bplist::encode(&match reply_kind {
            2=>Value::dict(vec![("streams",Value::array(vec![]))]),
            3=>Value::dict(vec![("status",Value::int(-6722))]),
            _=>Value::dict(vec![("streams",Value::array(vec![Value::dict(vec![("type",Value::int(107)),("streamConnectionID",Value::int(id))])]))]),
        });
        reply(&mut peer,request.cseq().unwrap(),if reply_kind==1{400}else{200},&body).await;
        if send_audio {
            let udp=tokio::net::UdpSocket::bind("127.0.0.1:0").await.unwrap();let key=input_key(&[7;32],id as u64);
            for i in 0..12 {
                let wire = match &encoded {
                    Some(aus) => packet_with_payload(&key, i, i as u64, &aus[i as usize]),
                    None => packet(&key,i,i as u64),
                };
                udp.send_to(&wire,("127.0.0.1",port)).await.unwrap();
                tokio::time::sleep(Duration::from_millis(format.spf() as u64 * 1000 / u64::from(format.rate()))).await;
            }
        }
        let request=tokio::time::timeout(Duration::from_secs(3),read(&mut peer)).await.unwrap();assert!(request.first_line.starts_with("TEARDOWN "));
        let root=bplist::parse(&request.body).unwrap();let streams=root.get("streams").unwrap().as_array().unwrap();assert_eq!(streams.len(),1);
        assert_eq!(streams[0].get("type").unwrap().as_int(),Some(107));assert_eq!(streams[0].get("streamConnectionID").unwrap().as_int(),Some(id));
        reply(&mut peer,request.cseq().unwrap(),200,&[]).await;
        let result=capture.await.unwrap();if send_audio {assert!(probe.carwith.as_ref().unwrap().queued_bytes()>0);}
        assert!(!control.is_closed());control.close();result
    }
    #[cfg(target_os="android")]
    #[tokio::test]
    async fn device_encrypted_eld_assistant_reaches_carwith_at_both_rates() {
        crate::call_aac_eld::start_test_binder_pool();
        for format in [InputFormat::Eld16, InputFormat::Eld24] {
            let stats = fixture(true, 0, format).await.unwrap();
            assert_eq!(stats.authenticated, 12);
            assert_eq!(stats.decode_errors, 0);
            assert!(stats.samples >= 8 * 480 && stats.samples <= 12 * 480 && stats.peak > 0);
            assert_eq!(stats.samples % 480, 0);
        }
    }
    #[cfg(target_os="android")]
    #[tokio::test] async fn encrypted_rtp_decodes_and_only_input_stream_is_retired(){
        let stats=fixture(true,0,InputFormat::Opus16).await.unwrap();assert_eq!(stats.authenticated,12);assert!(stats.samples>0);
    }
    #[cfg(target_os="android")]
    #[tokio::test] async fn encrypted_24khz_microphone_reaches_the_carwith_resampler() {
        let stats = fixture(true, 0, InputFormat::Opus24).await.unwrap();
        assert_eq!(stats.authenticated, 12);
        assert!(stats.samples > 0);
    }
    #[cfg(target_os="android")]
    #[tokio::test] async fn rejected_setup_still_retires_only_input_stream(){assert!(fixture(false,1,InputFormat::Opus16).await.unwrap_err().contains("400"));}
    #[cfg(target_os="android")]
    #[tokio::test] async fn bounded_silent_probe_does_not_stop_control_session(){let stats=fixture(false,0,InputFormat::Opus16).await.unwrap();assert_eq!(stats.samples,0);}
    #[cfg(target_os="android")]
    #[tokio::test] async fn missing_input_despite_200_only_retires_input_stream(){assert!(fixture(false,2,InputFormat::Opus16).await.unwrap_err().contains("omitted type107"));}
    #[cfg(target_os="android")]
    #[tokio::test] async fn business_rejection_despite_200_only_retires_input_stream(){assert!(fixture(false,3,InputFormat::Opus16).await.unwrap_err().contains("root business"));}
}
