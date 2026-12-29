//! A CarPlay main-audio stream for an active cellular call. Local PCM belongs
//! to the shell call-redirection endpoints and never enters the media/VR mixer.
use std::{collections::VecDeque, os::{fd::{AsRawFd, RawFd}, unix::net::UnixStream as LocalSocket}, sync::atomic::{AtomicBool, AtomicI64, AtomicU64, Ordering}, time::{Duration, SystemTime, UNIX_EPOCH}};
use parking_lot::Mutex;
use tokio::{io::{AsyncReadExt, AsyncWriteExt}, net::{UdpSocket, UnixStream}, sync::mpsc, time::Instant};
use crate::{audio_out::AudioOut, aux_audio::Session, bplist::{self, Value}, mic_probe, rtsp::RtspMessage};
use crate::call_aac_eld::{self, CallAacEld};

const TYPE: i64 = 100;
const TELEPHONY: &str = "telephony";

#[derive(Clone, Copy)]
pub(crate) struct CallTrace {
    rtsp: u64,
    token: i64,
    offer: i64,
}

impl CallTrace {
    pub(crate) fn new(rtsp: u64, token: i64, offer: i64) -> Self { Self { rtsp, token, offer } }

    pub(crate) fn log(self, detail: std::fmt::Arguments<'_>) {
        crate::emit_log(&format!("CALL-STATE: RTSP#{} token={} offer={} monoNs={} {detail}",
            self.rtsp, self.token, self.offer, crate::timing::monotonic_nanos()));
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Codec { Pcm, Opus, AacEld }

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct Format { pub rate: u32, channels: usize, mask: i64, codec: Codec }

impl Format {
    fn frames(self) -> usize {
        match self.codec {
            Codec::AacEld => call_aac_eld::SAMPLES_PER_AU,
            Codec::Pcm if self.channels == 2 => 352,
            _ => self.rate as usize / 50,
        }
    }

    fn compression(self) -> i64 {
        match self.codec { Codec::Pcm => 1, Codec::AacEld => 8, Codec::Opus => 32 }
    }
}

pub(crate) fn formats(info: &Value) -> impl Iterator<Item = Format> + '_ {
    let rows = crate::audio_formats::rows(info, TYPE, TELEPHONY);
    // Keep the established PCM/Opus priority when a receiver also supports ELD.
    use Codec::{AacEld, Opus, Pcm};
    [(24_000, 1, 6, Pcm), (16_000, 1, 4, Pcm), (48_000, 2, 15, Pcm),
        (44_100, 2, 11, Pcm), (24_000, 1, 29, Opus), (16_000, 1, 28, Opus),
        (24_000, 1, 27, AacEld), (16_000, 1, 26, AacEld)]
        .into_iter().filter_map(move |(rate, channels, bit, codec)| {
            let mask = 1 << bit;
            rows.clone().any(|(_, row)| {
                ["audioInputFormats", "audioOutputFormats"].iter().all(|key| {
                    row.get(key).and_then(Value::as_int).is_some_and(|value| value >= 0 && value & mask != 0)
                })
            }).then_some(Format { rate, channels, mask, codec })
        })
}

pub(crate) fn capability_summary(info: &Value, audio: bool, calls: bool) -> String {
    let candidates = formats(info).map(|f| {
        let codec = match f.codec { Codec::Pcm => "PCM", Codec::Opus => "Opus", Codec::AacEld => "AAC-ELD" };
        let input = crate::airplay::input_latency_us(info, TYPE, TELEPHONY,
            [f.rate.into(), 16, f.channels as i64, f.compression()]);
        format!("{codec}/{}Hz/{}ch/spf={}/{:#x}/input_us={input:?}", f.rate, f.channels, f.frames(), f.mask)
    }).collect::<Vec<_>>();
    let gate = if !audio { "audio_disabled" } else if !calls { "calls_disabled" }
        else if candidates.is_empty() { "no_duplex_match" } else { "candidate" };
    format!("CALL-AUDIO: type=100 role=telephony audio={audio} calls={calls} duplex=[{}] gate={gate} (capabilities only, not SETUP)",
        candidates.join(","))
}

pub(crate) struct PreparedFormat {
    format: Format,
    eld: Option<CallAacEld>,
}

/// A declared ELD format is usable only if the phone can actually encode and decode
/// the 480-sample configuration. Check before touching the shared media stream.
pub(crate) async fn prepare_formats(info: &Value) -> Vec<PreparedFormat> {
    let candidates = formats(info).collect::<Vec<_>>();
    let mut prepared = Vec::with_capacity(candidates.len());
    for format in candidates {
        let eld = if format.codec == Codec::AacEld {
            let started = Instant::now();
            let probe = tokio::task::spawn_blocking(move || CallAacEld::probe(format.rate));
            let result = match tokio::time::timeout(Duration::from_secs(1), probe).await {
                Ok(result) => result.map_err(|error| error.to_string()).and_then(|result| result),
                Err(_) => Err("codec probe timed out".into()),
            };
            match result {
                Ok(codec) => {
                    crate::emit_log(&format!("CALL-AUDIO: AAC-ELD {}Hz encoder={} decoder=MediaCodec spf=480 roundtrip=ok probe_ms={}",
                        format.rate, codec.encoder_description(), started.elapsed().as_millis()));
                    Some(codec)
                }
                Err(error) => {
                    crate::emit_log(&format!("CALL-AUDIO: AAC-ELD {}Hz unavailable: {error}", format.rate));
                    continue;
                }
            }
        } else { None };
        prepared.push(PreparedFormat { format, eld });
    }
    prepared
}

static NEXT_TOKEN: AtomicI64 = AtomicI64::new(1);

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
#[repr(i32)]
pub(crate) enum OfferResult {
    #[default]
    Pending = 0,
    SameRate = 1,
    NextRate = 2,
    Rejected = 3,
    Withdrawn = 4,
}

pub(crate) struct Offer { pub attempt: i64, pub rate: u32, pub socket: LocalSocket, pub mute_compat: bool }
struct Inbox { token: i64, sender: mpsc::Sender<Offer>, result: Option<(i64, OfferResult)> }
static OFFER: Mutex<Option<Inbox>> = Mutex::new(None);

pub(crate) fn armed(token: i64) -> bool {
    OFFER.lock().as_ref().is_some_and(|inbox| inbox.token == token)
}

#[cfg(test)]
pub(crate) fn offer(token: i64, attempt: i64, rate: u32, socket: LocalSocket) -> bool {
    offer_with_policy(token, attempt, rate, socket, false)
}

pub(crate) fn offer_with_policy(token: i64, attempt: i64, rate: u32, socket: LocalSocket, mute_compat: bool) -> bool {
    if !matches!(rate, 16_000 | 24_000 | 44_100 | 48_000) { return false; }
    OFFER.lock().as_ref().is_some_and(|inbox| inbox.token == token && attempt > 0
        && inbox.sender.try_send(Offer { attempt, rate, socket, mute_compat }).is_ok())
}

pub(crate) fn take_result(token: i64, attempt: i64) -> OfferResult {
    let mut active = OFFER.lock();
    let Some(inbox) = active.as_mut().filter(|inbox| inbox.token == token && inbox.result.is_some_and(|(id, _)| id == attempt)) else {
        return OfferResult::Pending;
    };
    inbox.result.take().map_or(OfferResult::Pending, |(_, result)| result)
}

#[cfg(test)]
pub(crate) fn take_retry(token: i64, attempt: i64) -> bool {
    matches!(take_result(token, attempt), OfferResult::SameRate | OfferResult::NextRate)
}

#[cfg(test)]
pub(crate) fn token_for_test() -> Option<i64> { OFFER.lock().as_ref().map(|inbox| inbox.token) }

pub(crate) struct Offers { token: i64, pub rx: mpsc::Receiver<Offer> }

impl Offers {
    pub(crate) fn token(&self) -> i64 { self.token }
    pub fn arm(format: Format) -> Self {
        let token = NEXT_TOKEN.fetch_add(1, Ordering::Relaxed);
        let (tx, rx) = mpsc::channel(1);
        *OFFER.lock() = Some(Inbox { token, sender: tx, result: None });
        crate::emit_state("call_audio_armed", &format!("{token} {}", format.rate));
        Self { token, rx }
    }

    pub fn complete(&self, attempt: i64, result: OfferResult) {
        if let Some(inbox) = OFFER.lock().as_mut().filter(|inbox| inbox.token == self.token) {
            inbox.result = Some((attempt, result));
        }
    }

    pub fn finish_before_setup(&self, attempt: i64, outcome: OfferResult, reason: String) {
        self.report_stopping(attempt, None, &Err(reason));
        self.complete(attempt, outcome);
    }

    pub(crate) fn finish_queued_on_shutdown(&mut self) {
        self.rx.close();
        while let Ok(Offer { attempt, socket, .. }) = self.rx.try_recv() {
            drop(socket);
            self.finish_before_setup(attempt, OfferResult::Withdrawn, "session stopped before dequeuing call offer".into());
        }
    }

    pub fn report_stopping(&self, attempt: i64, stream_id: Option<i64>, result: &Result<(), String>) {
        let reason = result.as_ref().err().map(String::as_str).unwrap_or("session stopped");
        crate::emit_log(&format!("CALL-AUDIO: telephony stopping token={} offer={attempt} stream={stream_id:?} reason={reason}", self.token));
        crate::emit_state("call_audio_stopping", &format!("{} offer={attempt}", self.token));
    }
}

impl Drop for Offers {
    fn drop(&mut self) {
        // Stop admission before reporting offers that the worker never dequeued.
        self.finish_queued_on_shutdown();
        let mut offer = OFFER.lock();
        if offer.as_ref().is_some_and(|inbox| inbox.token == self.token) { *offer = None; }
    }
}

pub(crate) fn check_phone_endpoint(fd: RawFd) -> Result<(), String> {
    let mut state = libc::pollfd { fd, events: 0, revents: 0 };
    loop {
        // The Unix socket stays alive through this check. A hangup is reported even with unread PCM.
        let result = unsafe { libc::poll(&mut state, 1, 0) };
        if result >= 0 {
            if state.revents & (libc::POLLHUP | libc::POLLERR | libc::POLLNVAL) != 0 {
                return Err("phone downlink PCM endpoint closed".into());
            }
            return Ok(());
        }
        let error = std::io::Error::last_os_error();
        if error.kind() != std::io::ErrorKind::Interrupted {
            return Err(format!("phone PCM endpoint poll failed: {error}"));
        }
    }
}

#[derive(Clone, Copy)]
enum SetupFields { Extended(Option<u16>), Compact }

fn declared_latency(format: Format, info: &Value) -> Option<i64> {
    crate::airplay::output_audio_latency_ms(info, TYPE, TELEPHONY,
        [format.rate.into(), 16, format.channels as i64, format.compression()], true)
}

fn setup(format: Format, id: i64, data: u16, shape: SetupFields, info: &Value) -> Vec<u8> {
    let compression = format.compression();
    let latency = declared_latency(format, info);
    let mut fields = vec![
        ("type", Value::int(TYPE)), ("audioType", Value::str(TELEPHONY)),
        ("audioFormat", Value::int(format.mask)), ("streamConnectionID", Value::int(id)),
        ("input", Value::bool(true)), ("dataPort", Value::int(data.into())),
    ];
    if let Some(latency) = latency { fields.push(("audioLatencyMs", Value::int(latency))); }
    if let SetupFields::Extended(control) = shape {
        fields.extend([
            ("spf", Value::int(format.frames() as i64)),
            ("supportsRTPPacketRedundancy", Value::bool(false)), ("ct", Value::int(compression)),
            ("sr", Value::int(format.rate.into())),
        ]);
        if let Some(port) = control { fields.push(("controlPort", Value::int(port.into()))); }
    }
    if info.get("extendedFeatures").and_then(Value::as_array).is_some_and(|features| {
        features.iter().any(|item| item.as_str() == Some("vocoderInfo"))
    }) {
        // The box declares a 16 kHz vocoder separately from the RTP stream's negotiated clock.
        fields.push(("vocoderInfo", Value::dict(vec![("sampleRate", Value::real(16_000.0))])));
    }
    bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(fields)]))]))
}

fn setup_response(reply: &RtspMessage) -> Result<Value, String> {
    crate::resource_trace::validate_ack("TELEPHONY_SETUP", reply)?;
    bplist::parse_rtsp(&reply.body).map_err(|_| "invalid telephony SETUP plist".into())
}

pub(crate) async fn close(control: &crate::rtsp::RtspChannel, id: i64) -> Result<(), String> {
    mic_probe::close_audio(control, TYPE, id, TELEPHONY).await
}

fn accept(format: Format, id: i64, row: &Value) -> Result<(u16, Option<u16>), String> {
    if row.get("status").is_some_and(|v| v.as_int() != Some(0)) {
        return Err("telephony SETUP stream rejected or invalid status".into());
    }
    if row.get("audioType").is_some_and(|v| v.as_str() != Some(TELEPHONY))
        || row.get("streamConnectionID").is_some_and(|v| v.as_int() != Some(id))
        || row.get("audioFormat").is_some_and(|v| v.as_int() != Some(format.mask))
        || row.get("sr").is_some_and(|v| v.as_int() != Some(format.rate.into()))
        || row.get("ct").is_some_and(|v| v.as_int() != Some(format.compression()))
        || row.get("spf").is_some_and(|v| v.as_int() != Some(format.frames() as i64))
        || row.get("input").is_some_and(|v| v.as_bool() != Some(true)) {
        return Err("telephony SETUP response disagrees with the requested stream".into());
    }
    let data = row.get("dataPort").and_then(crate::airplay::valid_port).ok_or("telephony SETUP missing receiver dataPort")?;
    let control = crate::airplay::optional_control_port(row).map_err(|error| format!("telephony {error}"))?;
    Ok((data, control))
}

async fn announce_call(session: &Session, trace: CallTrace, announced: &mut bool, outcome: &mut OfferResult,
    grant_valid: impl FnOnce() -> bool) -> Result<(), String> {
    *announced = true; // Clear even if the receiver applied the declaration but its ACK was lost.
    if session.resource.set_phone_call(true, trace).await { return Ok(()); }
    if !grant_valid() { *outcome = OfferResult::SameRate; }
    Err("phoneCall app state rejected".into())
}

pub(crate) async fn run(session: &Session, phone_rate: u32, mut local: UnixStream, prepared: Vec<PreparedFormat>,
    loss_generation: u64, stop: impl std::future::Future<Output = ()>, allocated: &mut Option<i64>,
    pending: &AtomicBool, announced: &mut bool, outcome: &mut OfferResult, trace: CallTrace, mute_compat: bool,
) -> Result<(), String> {
    let CallTrace { token, offer, .. } = trace;
    let mut ownership = session.control.buffered_ownership.subscribe();
    let valid = |state: &crate::buffered_ownership::Ownership| state.owned && state.losses == loss_generation;
    if !valid(&ownership.borrow()) {
        *outcome = OfferResult::SameRate;
        return Err("main audio grant changed before telephony SETUP".into());
    }
    let host = &session.params.car_ip;
    let uri = crate::rtsp_uri::audio_uri(host, session.params.airplay_port);
    let microphone = session.factory.open_udp(host, 0).ok_or("no microphone UDP socket")?;
    let data_port = microphone.local_addr().map_err(|e| e.to_string())?.port();
    let mut rtcp = session.factory.open_udp(host, 0).and_then(|socket| {
        let port = socket.local_addr().ok()?.port();
        (port != 0).then_some((socket, port))
    });
    tokio::pin!(stop);
    let mut candidates = prepared.into_iter();
    let mut selected = candidates.next().ok_or("no usable bidirectional telephony format")?;
    let mut setup_fields = SetupFields::Extended(rtcp.as_ref().map(|(_, port)| *port));
    let mut tried_compact = false;
    let early_phone = session.params.head_unit_profile == "bmw_id6";
    let (id, data, receiver_control_port, confirmed, control_declared) = loop {
        let format = selected.format;
        tokio::select! { biased; _ = &mut stop => return Ok(()), _ = std::future::ready(()) => {} }
        if !valid(&ownership.borrow()) {
            *outcome = OfferResult::SameRate;
            return Err("main audio grant changed during telephony SETUP".into());
        }
        if !matches!(local.try_read(&mut [0]), Err(error) if error.kind() == std::io::ErrorKind::WouldBlock) {
            *outcome = OfferResult::Withdrawn;
            return Err("phone call ended during SETUP".into());
        }
        // ID6 can borrow main audio on seeing SETUP without a phoneCall declaration.
        // A call borrow already declared it. set_phone_call is idempotent in that case.
        if early_phone && !*announced {
            trace.log(format_args!("phase=phone_before_setup profile=bmw_id6"));
            announce_call(session, trace, announced, outcome, || valid(&ownership.borrow())).await?;
            continue; // Recheck stop, grant generation and local hangup after the ACK.
        }
        let id = crate::airplay::random_positive_i64();
        *allocated = Some(id);
        pending.store(true, Ordering::Release);
        let body = setup(format, id, data_port, setup_fields, &session.info);
        trace.log(format_args!("phase=telephony_setup request stream={id} codec={:?} rate={}", format.codec, format.rate));
        let reply = session.control.request("SETUP", &uri, &body, "application/x-apple-binary-plist", &[], Duration::from_secs(3)).await;
        match &reply {
            Ok(reply) => trace.log(format_args!("phase=telephony_setup stream={id} cseq={:?} rtspStatus={}", reply.cseq(), reply.status())),
            Err(_) => trace.log(format_args!("phase=telephony_setup stream={id} ack=unconfirmed")),
        }
        let reply = reply?;
        if matches!(reply.status(), 400 | 451 | 461) && crate::aux_setup::format_rejected(&reply) {
            // These transport rejections leave the shared slot free. Unknown replies still require TEARDOWN.
            *allocated = None;
            pending.store(false, Ordering::Release);
            if matches!(setup_fields, SetupFields::Extended(Some(_))) {
                rtcp = None;
                setup_fields = SetupFields::Extended(None);
                crate::emit_log(&format!("CALL-AUDIO: SETUP status={}; retry without controlPort for format {:#x}", reply.status(), format.mask));
            } else if !tried_compact {
                tried_compact = true;
                setup_fields = SetupFields::Compact;
                crate::emit_log(&format!("CALL-AUDIO: SETUP status={}; retry compact request for format {:#x}", reply.status(), format.mask));
            } else if let Some(next) = candidates.next() {
                // A format refusal does not establish that optional fields caused it.
                setup_fields = SetupFields::Extended(None);
                crate::emit_log(&format!("CALL-AUDIO: SETUP status={}; try declared format {:#x}", reply.status(), next.format.mask));
                selected = next;
            } else {
                return Err(format!("telephony SETUP rejected status={}; no remaining declared format", reply.status()));
            }
            continue;
        }
        let root = setup_response(&reply)?;
        let selected = crate::screen_session::setup_stream::select_audio(&root, TYPE, id, false);
        // Only a unique echo of this call's ID lets us ignore sibling media streams.
        let confirmed = selected.as_ref().is_ok_and(|row| row.get("streamConnectionID").and_then(Value::as_int) == Some(id));
        let conflicting_id = !confirmed && root.get("streams").and_then(Value::as_array).into_iter().flatten()
            .filter(|row| row.get("type").and_then(Value::as_int) == Some(TYPE))
            .filter_map(|row| row.get("streamConnectionID").and_then(Value::as_int))
            .any(|other| other != id);
        if conflicting_id {
            // A scoped ACK for our proposed ID cannot retire a different receiver allocation.
            crate::emit_log("CALL-AUDIO: SETUP returned a different stream ID; closing session");
            session.control.close();
            return Err("telephony SETUP stream ID mismatch".into());
        }
        let row = selected?;
        let (data, sync) = accept(format, id, row)?;
        break (id, data, sync, confirmed, row.get("controlPort").is_some());
    };
    drop(candidates);
    let PreparedFormat { format, eld } = selected;
    if let Some(codec) = &eld {
        trace.log(format_args!("phase=telephony_setup accepted stream={id} rate={} encoder={} decoder=MediaCodec spf={}",
            format.rate, codec.encoder_description(), format.frames()));
    }
    let (mut eld_encoder, eld_decoder) = match eld.map(CallAacEld::into_parts) {
        Some((encoder, decoder)) => (Some(encoder), Some(decoder)),
        None => (None, None),
    };
    let decoder = (format.codec == Codec::Opus).then(|| CallOpusDecoder::new(format.rate)).transpose()?;
    let mut encoder = (format.codec == Codec::Opus).then(|| crate::opus_encode::OpusEncoder::new_call(format.rate, format.frames()))
        .transpose().map_err(|e| e.to_string())?;
    session.control.udp_media.set(TYPE, true);
    let socket = session.factory.open_udp(host, data).ok_or("no speaker UDP socket")?;
    let receiver = socket.peer_addr().map_err(|e| e.to_string())?;
    let receiver_ip = mic_probe::normalized(receiver.ip());
    let (sync, listening_on_offer) = if let Some(port) = receiver_control_port {
        let mut peer = receiver;
        peer.set_port(port);
        let bound = if let Some((rtcp, _)) = rtcp {
            rtcp.connect(peer).await.ok().map(|()| rtcp)
        } else { None };
        let listening = bound.is_some();
        (bound.or_else(|| session.factory.open_udp(host, port)), listening)
    } else { (None, false) };
    let rtsp = session.control.trace_id();
    crate::traffic_qos::configure_audio(&microphone, "call_input_rtp", true, rtsp, id);
    crate::traffic_qos::configure_audio(&socket, "call_output_rtp", true, rtsp, id);
    if let Some(socket) = &sync {
        crate::traffic_qos::configure_audio(socket, "call_rtcp", true, rtsp, id);
    }
    let output_key = crate::airplay::stream_key(&session.shared, id as u64);
    let mut speaker = AudioOut::new_call_pcm(socket, sync, output_key, format.rate);
    let mut report_socket = speaker.call_report_socket();
    let eligible = crate::call_mute::eligible(confirmed, receiver_control_port, control_declared,
        listening_on_offer && report_socket.is_some());
    let compat = mute_compat && eligible;
    let suggest_mute = !mute_compat && eligible && receiver_control_port.is_none();
    if receiver_control_port.is_some() && !listening_on_offer && report_socket.is_some() {
        crate::emit_log(&format!("CALL-AUDIO: stream={id} replacement RTCP socket; require verified reports"));
    }
    if report_socket.is_none() {
        // /feedback clocks can advance even when the unsynchronized receiver is silent.
        let reason = if receiver_control_port.is_some() { "socket_open_failed" } else { "receiver_omitted_control_port" };
        let action = if compat { "compat waiting for duplex and sampleTime" } else { "keep handset output" };
        crate::emit_log(&format!("CALL-AUDIO: telephony receiver report socket unavailable token={token} offer={offer} stream={id} reason={reason}; {action}"));
    }
    speaker.set_ownership(session.resource.owned.clone());
    speaker.track_rtp_ownership(&session.control.buffered_ownership);
    let input_key = mic_probe::input_key(&session.shared, id as u64);
    if !valid(&ownership.borrow()) {
        *outcome = OfferResult::SameRate;
        return Err("main audio grant changed during telephony SETUP".into());
    }
    match local.try_read(&mut [0]) {
        Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => {}
        _ => {
            *outcome = OfferResult::Withdrawn;
            return Err("phone call ended during SETUP".into());
        }
    }
    if !early_phone {
        announce_call(session, trace, announced, outcome, || valid(&ownership.borrow())).await?;
    }
    let eld = eld_decoder.map(|codec| EldUplink::from_decoder(codec, format.rate));
    let mut input = MicrophoneInput::new(&microphone, receiver_ip, input_key, format.channels, decoder, eld);
    input.timing.rate = format.rate;
    let mut startup = StartupMic::new(format.rate);
    let initial_pcm = tokio::select! {
        biased;
        _ = &mut stop => return Ok(()),
        _ = ownership.changed() => {
            *outcome = OfferResult::SameRate;
            return Err("main audio grant changed before call audio start".into());
        }
        // The phone checks the Bluetooth route and Telecom before committing its first PCM.
        ready = tokio::time::timeout(Duration::from_secs(2), async {
            local.write_u8(1).await?;
            let size = usize::from(local.read_u16().await?);
            if !(2..=1920).contains(&size) || size % 2 != 0 {
                return Err(std::io::Error::from(std::io::ErrorKind::InvalidData));
            }
            let mut first = vec![0; size];
            local.read_exact(&mut first).await?;
            if local.read_u8().await? != 1 {
                return Err(std::io::Error::from(std::io::ErrorKind::InvalidData));
            }
            Ok(first)
        }) => {
            match ready {
                Ok(Ok(first)) => first,
                _ => {
                    *outcome = OfferResult::NextRate;
                    return Err("phone call audio did not start".into());
                }
            }
        },
        // Some receivers send immediately after SETUP. Drain through the same
        // authentication and decoder state while the phone verifies its route.
        // Nothing is forwarded to the phone until the READY byte above.
        error = startup.collect(&mut input) => {
            *outcome = OfferResult::SameRate;
            return Err(error);
        }
    };
    *outcome = OfferResult::SameRate;
    let phone_ready = Instant::now();
    startup.finish(phone_ready);
    if startup.discarded > 0 {
        trace.log(format_args!("phase=telephony_mic_catchup stream={id} skippedMs={} retainedMs={}",
            startup.duration_ms(startup.discarded), startup.duration_ms(startup.samples)));
    }
    if input.port.is_none() { input.deadline = Some(Instant::now() + Duration::from_secs(5)); }
    crate::emit_log(&format!("CALL-AUDIO: telephony SETUP ready token={token} offer={offer} stream={id} type={TYPE} phoneRate={phone_rate} rate={} channels={} codec={:?} declaredLatencyMs={:?} controlPort={receiver_control_port:?} muteCompat={compat}",
        format.rate, format.channels, format.codec, declared_latency(format, &session.info)));
    let uplink_ownership = ownership.clone();
    let phone_fd = local.as_raw_fd();
    let (mut downlink, uplink) = local.split();
    let (first_rtp_sent, mut first_rtp) = tokio::sync::oneshot::channel();
    let speaker_receipt = Mutex::new(CallSpeakerReceipt::default());
    let expect_reports = report_socket.is_some();
    let compat = compat.then(|| {
        let state = std::sync::Arc::new(Mutex::new(crate::call_mute::CallMute::new(id, format.rate, format.mask)));
        session.control.call_mute.bind(&state);
        state
    });
    let mut pcm = DownlinkPcm::new(phone_rate, initial_pcm);
    let mut max_late_ms = 0;
    let down = async {
        let mut first_rtp_sent = Some(first_rtp_sent);
        let mut scratch = vec![0; 16 * 1024];
        let mut last_drop_log = None;
        let mut sync = std::time::Instant::now() - Duration::from_secs(1);
        let period = Duration::from_secs_f64(format.frames() as f64 / f64::from(format.rate));
        let mut eld_clock = EldClock::new(format);
        let mut next_packet = tokio::time::Instant::now();
        crate::emit_log("CALL-AUDIO: phone downlink PCM received");
        let mut last_sender_report = None;
        loop {
            if tokio::time::Instant::now() < next_packet {
                tokio::time::sleep_until(next_packet).await;
            }
            let before = pcm.skipped;
            tokio::time::timeout(Duration::from_secs(2), pcm.fill(&mut downlink, &mut scratch, format)).await
                .map_err(|_| "phone downlink PCM stalled")?
                .map_err(|error| format!("phone downlink PCM read failed: {error}"))?;
            // Pacing or capture can yield to a hangup with unread PCM. Check
            // before encoding as well as at the actual UDP write in AudioOut.
            check_phone_endpoint(phone_fd)?;
            let now = tokio::time::Instant::now();
            let late = now.saturating_duration_since(next_packet);
            max_late_ms = max_late_ms.max(late.as_millis());
            if late >= period { next_packet = now; }
            next_packet += period;
            if pcm.skipped != before && last_drop_log.is_none_or(|at: tokio::time::Instant| now - at >= Duration::from_secs(5)) {
                last_drop_log = Some(now);
                trace.log(format_args!("phase=telephony_catchup stream={id} skippedMs={} peakQueueMs={} lateMs={}",
                    pcm.ms(pcm.skipped - before), pcm.ms(pcm.peak), late.as_millis()));
            }
            if !speaker.owns_audio() { return Err("receiver took main audio".into()); }
            let frames = pcm.samples.drain(..format.frames());
            let payload = if let Some(eld) = &mut eld_encoder {
                let pcm: Vec<_> = frames.flat_map(i16::to_le_bytes).collect();
                let payload = transfer_eld(eld, &pcm, &mut eld_clock,
                    call_aac_eld::Encoder::try_queue_pcm, call_aac_eld::Encoder::poll_encoded).await?;
                let Some(payload) = payload else { continue; };
                payload
            } else if let Some(encoder) = &mut encoder {
                encoder.encode_mono_packet(&frames.collect::<Vec<_>>()).map_err(|e| e.to_string())?
            } else {
                frames.flat_map(|sample| std::iter::repeat_n(sample.to_be_bytes(), format.channels).flatten()).collect()
            };
            if sync.elapsed() >= Duration::from_secs(1) {
                let _ = speaker.send_call_sync(crate::timing::monotonic_nanos(), format.frames() as u32).await;
                sync = std::time::Instant::now();
            }
            let sent_at = expect_reports.then(receipt_clock);
            if let Some(sequence) = speaker.send_call_audio(&payload, format.frames() as u32, loss_generation, phone_fd).await
                .map_err(|error| format!("telephony downlink stopped: {error}"))? {
                if let Some(state) = &compat { state.lock().sent(receipt_clock()); }
                if let Some(started) = first_rtp_sent.take() {
                    let _ = started.send(());
                    if suggest_mute {
                        crate::emit_state("call_missing_control", &format!("{token} offer={offer} stream={id}"));
                    }
                    crate::emit_log(&format!("CALL-AUDIO: telephony first downlink RTP written token={token} offer={offer} stream={id} data_port={data} reports={expect_reports}; receiver playback unconfirmed"));
                }
                if let Some(sent_at) = sent_at {
                    let mut receipt = speaker_receipt.lock();
                    receipt.sent(sequence, sent_at);
                    if last_sender_report.is_none_or(|at: std::time::Instant| at.elapsed() >= Duration::from_secs(5)) {
                        last_sender_report = Some(std::time::Instant::now());
                        let ntp = next_call_sender_report_time();
                        if speaker.send_call_sender_report(ntp, format.frames() as u32) {
                            receipt.sent_sender_report((ntp >> 16) as u32, sent_at);
                        }
                    }
                }
            }
        }
    };
    let mut write_stats = MicWrites::default();
    let up = async {
        let mut resampler = MonoResampler::default();
        let mut converted = VecDeque::new();
        let mut report = [0; 2048];
        let mut receipt_logged = false;
        let mut startup_acknowledged = false;
        loop {
            let mut mic_frame = false;
            let frame = tokio::select! {
                result = &mut first_rtp, if !startup_acknowledged => {
                    result.map_err(|_| "phone downlink ended before the first RTP packet")?;
                    startup_acknowledged = true;
                    STARTED_FRAME.to_be_bytes().to_vec()
                }
                packet = receive_call_report(report_socket.as_deref(), &mut report) => {
                    let payload = match crate::call_mute::CallMute::control_payload(compat.as_deref(), packet, &report) {
                        Ok(Some(bytes)) => bytes,
                        Ok(None) => continue,
                        Err(error) => {
                            report_socket = None;
                            crate::emit_log(&format!("CALL-AUDIO: telephony receiver reports unavailable: {error}"));
                            continue;
                        }
                    };
                    let Some(deadline) = speaker_receipt.lock().confirmed(payload, receipt_clock()) else { continue; };
                    if !receipt_logged {
                        crate::emit_log(&format!("CALL-AUDIO: car confirmed telephony downlink RTP token={token} offer={offer} stream={id}"));
                        receipt_logged = true;
                    }
                    let deadline_ms = deadline.as_millis() as u64;
                    let mut frame = Vec::with_capacity(10);
                    frame.extend_from_slice(&OUTPUT_RECEIPT_FRAME.to_be_bytes());
                    frame.extend_from_slice(&deadline_ms.to_be_bytes());
                    frame
                }
                packet = startup.next(&mut input, phone_ready) => {
                    let Some(((port, pcm), live)) = packet? else {
                        resampler = MonoResampler::default();
                        continue;
                    };
                    input.playing(port);
                    write_stats.level(&pcm);
                    resampler.push(&pcm, format.rate, phone_rate, &mut converted);
                    let bytes = converted.len() * 2;
                    if bytes == 0 { continue; }
                    if bytes > 0x7ffe { return Err("phone call microphone frame is too large".into()); }
                    mic_frame = true;
                    let mut frame = Vec::with_capacity(2 + bytes);
                    frame.extend_from_slice(&(bytes as u16).to_be_bytes());
                    frame.extend(converted.drain(..).flat_map(i16::to_le_bytes));
                    // Deliver the authenticated microphone frame before the expiring lease.
                    // Earlier PCM is not proof of a live microphone for the mute lease.
                    if let Some(until) = compat.as_ref().filter(|_| live)
                        .and_then(|state| state.lock().microphone(receipt_clock())) {
                        frame.extend_from_slice(&OUTPUT_RECEIPT_FRAME.to_be_bytes());
                        // Tag only compatibility leases. Older shells see an expired
                        // signed deadline and safely keep the handset audible.
                        frame.extend_from_slice(&(COMPAT_RECEIPT | until.as_millis() as u64).to_be_bytes());
                    }
                    frame
                }
            };
            if !session.resource.owned.load(Ordering::Acquire) { return Err("receiver took main audio".into()); }
            let started = Instant::now();
            let written = tokio::time::timeout(Duration::from_millis(100), async {
                let mut written = 0;
                while written < frame.len() {
                    uplink.writable().await?;
                    let result = {
                        let grant = uplink_ownership.borrow();
                        if !valid(&grant) { return Err(std::io::Error::other("call microphone grant expired")); }
                        uplink.try_write(&frame[written..])
                    };
                    match result {
                        Ok(0) => return Err(std::io::ErrorKind::WriteZero.into()),
                        Ok(bytes) => written += bytes,
                        Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => continue,
                        Err(error) => return Err(error),
                    }
                }
                Ok(())
            }).await;
            if mic_frame {
                write_stats.write(started.elapsed(), matches!(written, Ok(Ok(()))));
            }
            written.map_err(|_| "phone uplink PCM write timed out")?
                .map_err(|error| format!("phone uplink PCM write failed: {error}"))?;
        }
    };
    let result = tokio::select! {
        biased;
        _ = &mut stop => Ok(()),
        _ = ownership.changed() => Err("main audio grant changed during call".into()),
        result = down => result,
        result = up => result,
    };
    let stats = &input.stats;
    let timing = &input.timing;
    crate::emit_log(&format!("CALL-UPLINK: token={token} offer={offer} stream={id} rate={} packets={} authenticated={} seqGaps={} reordered={} duplicateOrOldNonce={} rejected={} maxGapMs={} maxJitterUs={} samples={} peak={} rms={:.1} writes={} slowWrites20ms={} writeErrors={} maxWriteUs={} resets={}",
        format.rate, stats.packets, stats.authenticated, stats.lost, stats.reordered + timing.late,
        stats.duplicates, stats.rejected, timing.gap.as_millis(), timing.jitter.as_micros(),
        write_stats.samples, write_stats.peak, write_stats.rms(), write_stats.writes,
        write_stats.slow, write_stats.failed, write_stats.max.as_micros(), timing.resets));
    crate::emit_log(&format!("CALL-AUDIO: telephony downlink RTP writes token={token} offer={offer} stream={id} packets={} phone_pcm_reads={} phone_pcm_nonzero_reads={} peakQueueMs={} skippedMs={} maxLateMs={max_late_ms}",
        speaker.packets_sent(), pcm.reads, pcm.nonzero_reads, pcm.ms(pcm.peak), pcm.ms(pcm.skipped)));
    result
}

async fn receive_call_report(socket: Option<&UdpSocket>, report: &mut [u8]) -> std::io::Result<usize> {
    match socket {
        Some(socket) => socket.recv(report).await,
        None => std::future::pending().await,
    }
}

const SPEAKER_RECEIPT_LIFETIME: Duration = Duration::from_millis(650);
const MIN_SPEAKER_REPORT_GAP: Duration = Duration::from_millis(80);
const MAX_SPEAKER_REPORT_GAP: Duration = Duration::from_millis(400);
const SPEAKER_REPORT_QUALIFY: Duration = Duration::from_millis(1300);
const SENDER_REPORT_LIFETIME: Duration = Duration::from_secs(8);
pub(crate) const OUTPUT_RECEIPT_FRAME: u16 = 0x8000;
pub(crate) const COMPAT_RECEIPT: u64 = 1 << 63;
pub(crate) const STARTED_FRAME: u16 = 0x8001;

fn next_call_sender_report_time() -> u64 {
    static LAST_TICK: AtomicU64 = AtomicU64::new(0);
    let unix = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default();
    let wall = ((unix.as_secs() + 2_208_988_800) << 16) | ((u64::from(unix.subsec_nanos()) << 16) / 1_000_000_000);
    let new_tick = |last: u64| {
        let tick = wall.max(last + 1);
        // RTCP reserves an all-zero LSR for a receiver that hasn't seen a sender report.
        tick + u64::from(tick as u32 == 0)
    };
    let mut prior = LAST_TICK.load(Ordering::Relaxed);
    loop {
        let next = new_tick(prior);
        match LAST_TICK.compare_exchange_weak(prior, next, Ordering::Relaxed, Ordering::Relaxed) {
            Ok(_) => return next << 16,
            Err(updated) => prior = updated,
        }
    }
}

// Shared with System.nanoTime in the shell process. Carry the original RTP expiry
// through logging, scheduling and IPC without restarting its lifetime.
pub(crate) fn receipt_clock() -> Duration {
    Duration::from_nanos(crate::timing::monotonic_nanos())
}

struct SpeakerReportProgress {
    sequence: u32,
    received_at: Duration,
    deadline: Duration,
    stable_since: Duration,
}

#[derive(Default)]
struct CallSpeakerReceipt {
    sent: VecDeque<(u32, Duration)>,
    sender_reports: VecDeque<(u32, Duration)>,
    last_report: Option<SpeakerReportProgress>,
    qualified: bool,
    interrupted: bool,
}

impl CallSpeakerReceipt {
    fn sent(&mut self, sequence: u16, now: Duration) {
        let extended = self.sent.back().map_or(u32::from(sequence), |&(previous, _)| {
            previous.wrapping_add(u32::from(sequence.wrapping_sub(previous as u16)))
        });
        if self.sent.len() == 96 { self.sent.pop_front(); }
        self.sent.push_back((extended, now));
    }

    fn sent_sender_report(&mut self, lsr: u32, now: Duration) {
        if self.sender_reports.len() == 10 { self.sender_reports.pop_front(); }
        self.sender_reports.push_back((lsr, now));
    }

    fn confirmed(&mut self, report: &[u8], now: Duration) -> Option<Duration> {
        if self.interrupted { return None; }
        let (sequence, lsr) = call_reception_report(report)?;
        if !self.sender_reports.iter().any(|&(sent_lsr, at)|
            lsr == sent_lsr && now.saturating_sub(at) < SENDER_REPORT_LIFETIME) {
            return None;
        }
        if self.last_report.as_ref().is_some_and(|previous| (sequence.wrapping_sub(previous.sequence) as i32) <= 0) {
            return None;
        }
        let &(_, sent_at) = self.sent.iter().rev().find(|&&(sent, _)| sent == sequence)?;
        let deadline = sent_at + SPEAKER_RECEIPT_LIFETIME;
        if now >= deadline { return None; }
        if self.last_report.as_ref().is_some_and(|previous|
            now.saturating_sub(previous.received_at) < MIN_SPEAKER_REPORT_GAP) {
            return None;
        }
        let continued = self.last_report.as_ref().filter(|previous|
            now < previous.deadline && now.saturating_sub(previous.received_at) <= MAX_SPEAKER_REPORT_GAP);
        if self.qualified && continued.is_none() {
            // Once feedback continuity is lost, keep handset sound for the rest of this offer.
            self.interrupted = true;
            return None;
        }
        let stable_since = continued.map_or(now, |previous| previous.stable_since);
        self.last_report = Some(SpeakerReportProgress { sequence, received_at: now, deadline, stable_since });
        self.qualified = now.saturating_sub(stable_since) >= SPEAKER_REPORT_QUALIFY;
        self.qualified.then_some(deadline)
    }
}

// RFC 3550 reception report blocks can be carried by either RTCP RR or SR.
fn call_reception_report(mut datagram: &[u8]) -> Option<(u32, u32)> {
    let mut reception = None;
    while !datagram.is_empty() {
        let header = datagram.get(..4)?;
        if header[0] >> 6 != 2 { return None; }
        let size = (usize::from(u16::from_be_bytes([header[2], header[3]])) + 1) * 4;
        let (packet, rest) = datagram.split_at_checked(size)?;
        datagram = rest;
        let unpadded = if header[0] & 0x20 != 0 {
            let padding = usize::from(*packet.last()?);
            if !rest.is_empty() || padding == 0 || padding > size - 4 { return None; }
            &packet[..size - padding]
        } else { packet };
        let start = match header[1] { 200 => 28, 201 => 8, _ => continue };
        let end = start + usize::from(header[0] & 31) * 24;
        for block in unpadded.get(start..end)?.chunks_exact(24) {
            // CarPlay output retains SSRC 0 and uses a separate control socket for this offer.
            if block[..4] == [0; 4] && block[4] < u8::MAX {
                let lsr = u32::from_be_bytes(block[16..20].try_into().ok()?);
                if lsr != 0 {
                    reception = Some((u32::from_be_bytes(block[8..12].try_into().ok()?), lsr));
                }
            }
        }
    }
    reception
}

type EldQueue<C> = fn(&mut C, &[u8], u64) -> Result<bool, String>;
type EldPoll<C> = fn(&mut C) -> Result<Option<(u64, Vec<u8>)>, String>;
type SourcePcm = (u16, Vec<u8>);
type TimedPcm = (Instant, SourcePcm);
const STARTUP_MIC_WINDOW: Duration = Duration::from_millis(200);
// One 16 kHz AAC-ELD frame of extra media, independent of how RTP splits it.
// This allowance is local to call startup, never to the decoder or mute lease.
const STARTUP_MIC_EDGE: Duration = Duration::from_millis(30);
// READY validates the pre-roll before logging and dispatching the writer.
// Allow one short scheduling delay, with no additional buffering or waiting.
const STARTUP_MIC_DISPATCH: Duration = Duration::from_millis(5);

// Per-offer mono PCM, only for the phone startup handshake. A short pre-roll
// keeps the first syllable. A long one would leave AudioTrack and the handset
// mute receipts queued behind the route setup delay for the entire call.
struct StartupMic {
    rate: usize,
    queue: VecDeque<TimedPcm>,
    samples: usize,
    discarded: usize,
    dispatch_until: Option<Instant>,
    live_after: Option<Instant>,
}

impl StartupMic {
    fn new(rate: u32) -> Self {
        Self { rate: rate as usize, queue: VecDeque::new(), samples: 0, discarded: 0,
            dispatch_until: None, live_after: None }
    }

    fn duration_ms(&self, samples: usize) -> u64 {
        (samples as u64).saturating_mul(1000) / self.rate as u64
    }

    async fn collect<C>(&mut self, input: &mut MicrophoneInput<'_, C>) -> String {
        loop {
            match input.next_pcm().await {
                Ok(Some((received, packet))) => {
                    input.playing(packet.0);
                    self.push(received, packet);
                }
                Ok(None) => return "microphone timed out during phone startup".into(),
                Err(error) => return error,
            }
        }
    }

    fn push(&mut self, now: Instant, packet: SourcePcm) {
        self.samples += packet.1.len() / 2;
        self.queue.push_back((now, packet));
        // At the same media duration, 10 ms PCM packets and 30 ms AAC-ELD
        // packets must get the same protection. Only shorten an all-zero prefix.
        let limit = self.rate * STARTUP_MIC_WINDOW.as_millis() as usize / 1000;
        let edge = self.rate * STARTUP_MIC_EDGE.as_millis() as usize / 1000;
        while self.queue.len() > 1 && (self.samples > limit || self.queue.len() > 64) {
            let (_, (_, first)) = self.queue.front().unwrap();
            if self.queue.len() <= 64 && self.samples <= limit + edge &&
                first.iter().any(|&byte| byte != 0) {
                break;
            }
            self.discard_front();
        }
    }

    fn expire(&mut self, now: Instant) {
        while let Some((at, _)) = self.queue.front() {
            let age = now.duration_since(*at);
            if age <= STARTUP_MIC_WINDOW { break; }
            // READY and the first write can straddle the deadline. Only a
            // continuous chain of arrivals through that write earns grace.
            if age <= STARTUP_MIC_WINDOW + STARTUP_MIC_EDGE && self.continuous_until(now) { break; }
            self.discard_front();
        }
    }

    fn continuous_until(&self, mut newer: Instant) -> bool {
        for (at, _) in self.queue.iter().rev() {
            if newer.duration_since(*at) > STARTUP_MIC_EDGE * 2 { return false; }
            newer = *at;
        }
        true
    }

    fn finish(&mut self, ready: Instant) {
        self.expire(ready);
        // Short RTP packets can arrive together. Give the validated queue one
        // shared dispatch deadline, never consumed or renewed by individual pops.
        self.dispatch_until = self.queue.front()
            .filter(|(at, _)| ready.duration_since(*at) > STARTUP_MIC_WINDOW)
            .map(|_| ready + STARTUP_MIC_DISPATCH);
        // Catch up further only through an unambiguously silent prefix.
        // Never apply a level threshold to speech or remove gaps within it.
        if self.discarded == 0 { return; }
        while self.samples > self.rate * 60 / 1000 && self.queue.len() > 1 &&
            self.queue.front().is_some_and(|(_, (_, bytes))| bytes.iter().all(|&b| b == 0)) {
            self.discard_front();
        }
    }

    fn discard_front(&mut self) {
        let (_, (_, bytes)) = self.queue.pop_front().unwrap();
        self.samples -= bytes.len() / 2;
        self.discarded += bytes.len() / 2;
    }

    fn pop(&mut self) -> Option<SourcePcm> {
        if self.queue.is_empty() { return None; }
        let now = Instant::now();
        if self.dispatch_until.is_none_or(|until| now > until) { self.expire(now); }
        self.queue.pop_front().map(|(_, packet)| {
            self.samples -= packet.1.len() / 2;
            packet
        })
    }

    async fn next<C>(&mut self, input: &mut MicrophoneInput<'_, C>, ready: Instant)
        -> Result<Option<(SourcePcm, bool)>, String> {
        if let Some(packet) = self.pop() { return Ok(Some((packet, false))); }
        // READY wins a simultaneous select with RTP. Preserve those datagrams
        // but do not treat dequeue time (or late ELD output) as live duplex.
        if self.live_after.is_none() {
            let mut state = libc::pollfd { fd: input.socket.as_raw_fd(), events: libc::POLLIN, revents: 0 };
            // The borrowed socket stays open. Zero timeout, no datagram consumed.
            if unsafe { libc::poll(&mut state, 1, 0) } == 0 {
                self.live_after = Some(Instant::now().max(ready));
            }
        }
        Ok(input.next_pcm().await?.map(|(received, pcm)|
            (pcm, self.live_after.is_some_and(|after| received > after))))
    }
}

const ELD_POLL_INTERVAL: Duration = Duration::from_millis(2);
// Bound the codec backlog by both media age and packet count, including bursts.
const ELD_MAX_FRAME_AGE: Duration = Duration::from_millis(200);
const ELD_MAX_PENDING: usize = 12;

pub(crate) struct EldUplink<C> {
    codec: C,
    clock: EldClock,
    queue: EldQueue<C>,
    poll: EldPoll<C>,
    waiting: Option<(Vec<u8>, Instant)>,
    queued: VecDeque<(u64, Instant)>,
    pending_port: Option<u16>,
    next_poll: Instant,
}

impl EldUplink<call_aac_eld::Decoder> {
    pub(crate) fn from_decoder(codec: call_aac_eld::Decoder, rate: u32) -> Self {
        Self::new(codec, rate, call_aac_eld::Decoder::try_queue_au, call_aac_eld::Decoder::poll_decoded)
    }
}

impl<C> EldUplink<C> {
    fn new(codec: C, rate: u32, queue: EldQueue<C>, poll: EldPoll<C>) -> Self {
        Self { codec, clock: EldClock::with_frames(call_aac_eld::SAMPLES_PER_AU, rate), queue, poll, waiting: None,
            queued: VecDeque::new(), pending_port: None, next_poll: Instant::now() }
    }

    pub(crate) fn poll_at(&self) -> Option<Instant> {
        self.pending_port.map(|_| self.next_poll)
    }

    fn reset(&mut self) {
        // Keep PTS monotonic so a late codec buffer cannot match a new input.
        self.waiting = None;
        self.queued.clear();
        self.pending_port = None;
    }

    fn prune(&mut self, now: Instant) {
        while self.queued.front().is_some_and(|&(_, received)| now - received >= ELD_MAX_FRAME_AGE) {
            self.queued.pop_front();
        }
        if self.waiting.as_ref().is_some_and(|(_, received)| now - *received >= ELD_MAX_FRAME_AGE) {
            self.waiting = None;
        }
        self.release_idle_port();
    }

    fn release_idle_port(&mut self) {
        if self.queued.is_empty() && self.waiting.is_none() {
            self.pending_port = None;
        }
    }

    pub(crate) fn offer(&mut self, au: Vec<u8>, port: u16, now: Instant) -> Result<Option<SourcePcm>, String> {
        Ok(self.offer_timed(au, port, now)?.map(|(_, pcm)| pcm))
    }

    fn offer_timed(&mut self, au: Vec<u8>, port: u16, now: Instant) -> Result<Option<TimedPcm>, String> {
        if !call_aac_eld::valid_au_size(au.len()) || self.waiting.is_some() || self.queued.len() >= ELD_MAX_PENDING {
            return Ok(None);
        }
        self.waiting = Some((au, now));
        self.pending_port = Some(port);
        self.progress_timed(now)
    }

    pub(crate) fn progress(&mut self, now: Instant) -> Result<Option<SourcePcm>, String> {
        Ok(self.progress_timed(now)?.map(|(_, pcm)| pcm))
    }

    fn progress_timed(&mut self, now: Instant) -> Result<Option<TimedPcm>, String> {
        self.prune(now);
        let Some(port) = self.pending_port else { return Ok(None); };
        self.next_poll = now + ELD_POLL_INTERVAL;
        if let Some((au, received)) = &self.waiting {
            if (self.queue)(&mut self.codec, au, self.clock.input)? {
                self.queued.push_back((self.clock.input, *received));
                self.clock.input += self.clock.step;
                self.waiting = None;
            }
        }
        for _ in 0..ELD_MAX_PENDING {
            let Some((pts, pcm)) = (self.poll)(&mut self.codec)? else { break; };
            let first = self.queued.front().map_or(self.clock.input, |&(pts, _)| pts);
            if pts < first { continue; } // Expired input or an already delivered frame.
            if pts >= self.clock.input || !(pts - first).is_multiple_of(self.clock.step) {
                return Err("AAC-ELD decoder output changed the packet clock".into());
            }
            // A decoder may drop a damaged AU. Retire the skipped timestamps with it.
            while self.queued.front().is_some_and(|&(queued, _)| queued < pts) {
                self.queued.pop_front();
            }
            let Some((_, received)) = self.queued.pop_front_if(|(queued, _)| *queued == pts) else {
                return Err("AAC-ELD decoder output has no matching input".into());
            };
            self.release_idle_port();
            return Ok(Some((received, (port, pcm))));
        }
        Ok(None)
    }
}

#[derive(Default)]
struct MicWrites {
    samples: u64, squares: u64, peak: u16,
    writes: u64, failed: u64, slow: u64, max: Duration,
}

impl MicWrites {
    fn level(&mut self, pcm: &[u8]) {
        for raw in pcm.chunks_exact(2) {
            let sample = i16::from_le_bytes([raw[0], raw[1]]);
            self.peak = self.peak.max(sample.unsigned_abs());
            self.squares += (i32::from(sample) * i32::from(sample)) as u64;
        }
        self.samples += (pcm.len() / 2) as u64;
    }

    fn rms(&self) -> f64 { (self.squares as f64 / self.samples.max(1) as f64).sqrt() }

    fn write(&mut self, elapsed: Duration, ok: bool) {
        self.writes += u64::from(ok);
        self.failed += u64::from(!ok);
        self.slow += u64::from(elapsed >= Duration::from_millis(20));
        self.max = self.max.max(elapsed);
    }
}

#[derive(Default)]
struct MicTiming {
    last: Option<(u16, u32, Instant)>,
    gap: Duration, jitter: Duration, late: u64, resets: u64, rate: u32,
}

impl MicTiming {
    fn receive(&mut self, seq: u16, timestamp: u32, now: Instant) {
        if let Some((prev, stamp, when)) = self.last {
            let gap = now.duration_since(when);
            self.gap = self.gap.max(gap);
            let ticks = timestamp.wrapping_sub(stamp);
            // Exclude sequence gaps and clock resets from the interarrival deviation.
            if seq == prev.wrapping_add(1) && ticks > 0 && ticks <= self.rate {
                let expected = Duration::from_micros(u64::from(ticks) * 1_000_000 / u64::from(self.rate));
                self.jitter = self.jitter.max(gap.abs_diff(expected));
            }
        }
        self.last = Some((seq, timestamp, now));
    }
}

struct MicrophoneInput<'a, C> {
    timing: MicTiming,
    socket: &'a UdpSocket,
    receiver_ip: std::net::IpAddr,
    key: [u8; 32],
    channels: usize,
    opus: Option<CallOpusDecoder>,
    eld: Option<EldUplink<C>>,
    stats: mic_probe::Stats,
    wire: [u8; 8193],
    port: Option<u16>,
    deadline: Option<Instant>,
}

impl<'a, C> MicrophoneInput<'a, C> {
    fn new(socket: &'a UdpSocket, receiver_ip: std::net::IpAddr, key: [u8; 32], channels: usize,
        opus: Option<CallOpusDecoder>, eld: Option<EldUplink<C>>) -> Self {
        Self { socket, receiver_ip, key, channels, opus, eld, stats: mic_probe::Stats::default(), timing: MicTiming::default(),
            wire: [0; 8193], port: None, deadline: Some(Instant::now() + Duration::from_secs(5)) }
    }

    fn playing(&mut self, port: u16) {
        if self.port.is_none() {
            crate::emit_log("CALL-AUDIO: authenticated microphone PCM flowing; remote audibility unconfirmed");
        }
        self.port = Some(port);
        self.deadline = Some(Instant::now() + Duration::from_secs(3));
    }

    async fn next_pcm(&mut self) -> Result<Option<TimedPcm>, String> {
        loop {
            let poll_at = self.eld.as_ref().and_then(EldUplink::poll_at);
            let packet = tokio::select! {
                biased;
                _ = wait_for(self.deadline) => {
                    crate::emit_log("CALL-AUDIO: no usable microphone RTP; speaker continues");
                    self.deadline = None;
                    self.port = None;
                    self.stats.reset_sequence();
                    self.timing.last = None;
                    self.timing.resets += 1;
                    if let Some(eld) = &mut self.eld { eld.reset(); }
                    if let Some(opus) = &mut self.opus { opus.reset(); }
                    return Ok(None);
                }
                _ = wait_for(poll_at) => {
                    if let Some(eld) = &mut self.eld {
                        if let Some(pcm) = eld.progress_timed(Instant::now())? { return Ok(Some(pcm)); }
                    }
                    continue;
                }
                packet = self.socket.recv_from(&mut self.wire) => packet,
            };
            let (n, source) = packet.map_err(|error| format!("car microphone RTP receive failed: {error}"))?;
            let now = Instant::now();
            let mut port = self.port;
            if let Some(eld) = &mut self.eld {
                eld.prune(now);
                port = port.or(eld.pending_port);
            }
            if mic_probe::normalized(source.ip()) != self.receiver_ip || port.is_some_and(|p| p != source.port()) {
                continue;
            }
            let duplicates = self.stats.duplicates;
            let Ok(payload) = self.stats.open(TYPE as u8, &self.wire[..n], &self.key) else {
                // Old nonces are rejected before the shared sequence checker.
                if self.stats.duplicates != duplicates {
                    let seq = u16::from_be_bytes([self.wire[2], self.wire[3]]);
                    if self.timing.last.is_some_and(|(last, _, _)| seq.wrapping_sub(last) > 32768) {
                        self.timing.late += 1;
                    }
                }
                continue;
            };
            let seq = u16::from_be_bytes([self.wire[2], self.wire[3]]);
            let timestamp = u32::from_be_bytes(self.wire[4..8].try_into().unwrap());
            self.timing.receive(seq, timestamp, now);
            if let Some(eld) = &mut self.eld {
                if let Some(pcm) = eld.offer_timed(payload, source.port(), now)? { return Ok(Some(pcm)); }
                continue;
            }
            let pcm = if let Some(opus) = &mut self.opus {
                opus.decode_rtp(&payload, seq, timestamp)
            } else {
                mono_pcm(&payload, self.channels)
            };
            if let Some(pcm) = pcm { return Ok(Some((now, (source.port(), pcm)))); }
        }
    }
}

async fn wait_for(deadline: Option<Instant>) {
    match deadline {
        Some(at) => tokio::time::sleep_until(at).await,
        None => std::future::pending().await,
    }
}

struct EldClock {
    input: u64,
    output: u64,
    step: u64,
}

impl EldClock {
    fn new(format: Format) -> Self {
        Self::with_frames(format.frames(), format.rate)
    }

    fn with_frames(frames: usize, rate: u32) -> Self {
        Self { input: 1_000_000, output: 1_000_000,
            step: frames as u64 * 1_000_000 / u64::from(rate) }
    }
}

async fn transfer_eld<C>(codec: &mut C, input: &[u8], clock: &mut EldClock,
    queue: EldQueue<C>, poll: EldPoll<C>,
) -> Result<Option<Vec<u8>>, String> {
    let mut output = None;
    tokio::time::timeout(Duration::from_millis(80), async {
        loop {
            if output.is_none() { output = poll(codec)?; }
            if queue(codec, input, clock.input)? {
                clock.input += clock.step;
                if output.is_none() { output = poll(codec)?; }
                let Some((pts, bytes)) = output else { return Ok(None); };
                if pts != clock.output { return Err("AAC-ELD codec output changed the packet clock".into()); }
                clock.output += clock.step;
                return Ok(Some(bytes));
            }
            tokio::time::sleep(Duration::from_millis(2)).await;
        }
    }).await.map_err(|_| "AAC-ELD codec input timed out".to_string())?
}

// One offer owns this PCM16 mono backlog. Trim before conversion so a long
// scheduler pause costs neither a burst of RTP nor resampling a second of stale audio.
struct DownlinkPcm {
    rate: usize,
    bytes: VecDeque<u8>,
    converter: MonoResampler,
    samples: VecDeque<i16>,
    reads: u64,
    nonzero_reads: u64,
    peak: u64,
    skipped: u64,
    over_limit_last_packet: bool,
}

impl DownlinkPcm {
    fn new(rate: u32, first: Vec<u8>) -> Self {
        Self {
            rate: rate as usize, reads: 1, nonzero_reads: u64::from(first.iter().any(|&b| b != 0)),
            peak: (first.len() / 2) as u64, skipped: 0, bytes: first.into(),
            converter: MonoResampler::default(), samples: VecDeque::new(), over_limit_last_packet: false,
        }
    }

    fn ms(&self, frames: u64) -> u64 { frames * 1000 / self.rate as u64 }

    fn append(&mut self, data: &[u8], skipped_before: u64, limit: usize) {
        self.reads += 1;
        self.nonzero_reads += u64::from(data.iter().any(|&b| b != 0));
        self.bytes.extend(data);
        let frames = self.bytes.len() / 2;
        let already_removed = self.skipped - skipped_before;
        self.peak = self.peak.max(frames as u64 + already_removed);
        // Once trimming starts, retain the newest 60 ms across all reads
        // for this packet. Keep a split sample aligned at the tail.
        if frames > limit || already_removed != 0 {
            let drop_frames = frames.saturating_sub(self.rate * 60 / 1000);
            self.bytes.drain(..drop_frames * 2);
            self.skipped += drop_frames as u64;
            self.samples.clear();
            self.converter = MonoResampler::default();
        }
    }

    async fn fill(&mut self, reader: &mut tokio::net::unix::ReadHalf<'_>, scratch: &mut [u8],
        format: Format) -> std::io::Result<()> {
        let before = self.skipped;
        // A capture batch can include the next packet just before a send.
        // Allow one packet of overshoot once, never once per socket fragment.
        let high = self.rate * 120 / 1000;
        let packet = (format.frames() * self.rate).div_ceil(format.rate as usize);
        let limit = if self.over_limit_last_packet { high } else { high + packet };
        let mut reads_left = 16;
        while self.samples.len() < format.frames() {
            if self.bytes.len() < 2 {
                let n = reader.read(scratch).await?;
                if n == 0 { return Err(std::io::ErrorKind::UnexpectedEof.into()); }
                self.append(&scratch[..n], before, limit);
            }
            // Include data that arrived during pacing or the blocking read.
            // Bound the opportunistic drain even on a busy socket.
            while reads_left > 0 {
                reads_left -= 1;
                match reader.try_read(scratch) {
                    Ok(0) => return Err(std::io::ErrorKind::UnexpectedEof.into()),
                    Ok(n) => self.append(&scratch[..n], before, limit),
                    Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => break,
                    Err(e) => return Err(e),
                }
            }
            self.over_limit_last_packet = self.bytes.len() / 2 > high;
            let needed = ((format.frames() - self.samples.len()) * self.rate).div_ceil(format.rate as usize);
            let count = needed.min(self.bytes.len() / 2) * 2;
            self.converter.push(&self.bytes.make_contiguous()[..count], self.rate as u32, format.rate, &mut self.samples);
            self.bytes.drain(..count);
        }
        Ok(())
    }
}

#[derive(Default)]
struct MonoResampler(crate::audio_resample::PcmToStereo, VecDeque<i16>);

impl MonoResampler {
    fn push(&mut self, pcm: &[u8], from: u32, to: u32, out: &mut VecDeque<i16>) {
        if from == to {
            out.extend(pcm.chunks_exact(2).map(|raw| i16::from_le_bytes([raw[0], raw[1]])));
        } else {
            self.0.push(pcm, from, 1, to, &mut self.1);
            out.extend(self.1.drain(..).step_by(2));
        }
    }
}

struct CallOpusDecoder {
    decoder: *mut audiopus_sys::OpusDecoder,
    pcm: Vec<i16>,
    rate: u32,
    previous: Option<(u16, u32, u32)>,
}

// Tokio can migrate the task, but only the uplink future ever accesses the decoder.
unsafe impl Send for CallOpusDecoder {}

impl CallOpusDecoder {
    fn new(rate: u32) -> Result<Self, String> {
        let mut error = 0;
        let decoder = unsafe { audiopus_sys::opus_decoder_create(rate as i32, 1, &mut error) };
        if decoder.is_null() || error != 0 { return Err(format!("call Opus decoder status={error}")); }
        Ok(Self { decoder, pcm: vec![0; rate as usize * 120 / 1000], rate, previous: None })
    }

    fn reset(&mut self) {
        self.previous = None;
        unsafe { audiopus_sys::opus_decoder_ctl(self.decoder, audiopus_sys::OPUS_RESET_STATE); }
    }

    fn decode_rtp(&mut self, payload: &[u8], seq: u16, timestamp: u32) -> Option<Vec<u8>> {
        if payload.is_empty() || payload.len() > 4096 { return None; }
        let frames = unsafe { audiopus_sys::opus_packet_get_nb_samples(payload.as_ptr(),
            payload.len() as i32, self.rate as i32) };
        let frames = u32::try_from(frames).ok().filter(|&frames| frames > 0)?;
        let mut pcm = Vec::new();
        if let Some((previous_seq, previous_ts, previous_frames)) = self.previous {
            let step = seq.wrapping_sub(previous_seq);
            let elapsed = timestamp.wrapping_sub(previous_ts);
            if step == 2 && elapsed == 2 * previous_frames && previous_frames == self.rate / 50 &&
                frames == previous_frames {
                let count = unsafe { audiopus_sys::opus_decode(self.decoder, std::ptr::null(), 0,
                    self.pcm.as_mut_ptr(), previous_frames as i32, 0) };
                if count == previous_frames as i32 {
                    pcm.extend(self.pcm[..count as usize].iter().copied().flat_map(i16::to_le_bytes));
                }
            } else if step != 1 || elapsed != previous_frames {
                self.reset();
            }
        }
        let Some(decoded) = self.decode(payload) else { self.reset(); return None; };
        pcm.extend(decoded.iter().copied().flat_map(i16::to_le_bytes));
        self.previous = Some((seq, timestamp, frames));
        Some(pcm)
    }

    fn decode(&mut self, payload: &[u8]) -> Option<&[i16]> {
        if payload.is_empty() || payload.len() > 4096 { return None; }
        let frames = unsafe { audiopus_sys::opus_decode(self.decoder, payload.as_ptr(), payload.len() as i32,
            self.pcm.as_mut_ptr(), self.pcm.len() as i32, 0) };
        self.pcm.get(..usize::try_from(frames).ok()?).filter(|samples| !samples.is_empty())
    }
}

impl Drop for CallOpusDecoder {
    fn drop(&mut self) { unsafe { audiopus_sys::opus_decoder_destroy(self.decoder); } }
}

#[test]
fn opus_uplink_conceals_one_consistent_gap_and_restarts_after_discontinuity() {
    let mut encoder = crate::opus_encode::OpusEncoder::new_call(16_000, 320).unwrap();
    let payload = encoder.encode_mono_packet(&[600; 320]).unwrap();
    let mut decoder = CallOpusDecoder::new(16_000).unwrap();
    assert_eq!(decoder.decode_rtp(&payload, u16::MAX, u32::MAX - 319).unwrap().len(), 640);
    assert_eq!(decoder.decode_rtp(&payload, 1, 320).unwrap().len(), 1280);
    assert_eq!(decoder.decode_rtp(&payload, 8, 2560).unwrap().len(), 640);
    decoder.reset();
    assert_eq!(decoder.decode_rtp(&payload, 10, 3200).unwrap().len(), 640);
}

fn mono_pcm(payload: &[u8], channels: usize) -> Option<Vec<u8>> {
    if payload.is_empty() || payload.len() % (channels * 2) != 0 { return None; }
    Some(payload.chunks_exact(channels * 2).flat_map(|frame| {
        let left = i16::from_be_bytes([frame[0], frame[1]]);
        let mono = if channels == 2 {
            ((i32::from(left) + i32::from(i16::from_be_bytes([frame[2], frame[3]]))) / 2) as i16
        } else { left };
        mono.to_le_bytes()
    }).collect())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn microphone_timing_skips_sequence_gaps_and_handles_both_wraps() {
        let mut t = MicTiming { rate: 24_000, ..Default::default() };
        let start = Instant::now();
        t.receive(u16::MAX, u32::MAX - 479, start);
        t.receive(0, 0, start + Duration::from_millis(23));
        t.receive(4, 1920, start + Duration::from_millis(143));
        assert_eq!(t.gap, Duration::from_millis(120));
        assert_eq!(t.jitter, Duration::from_millis(3));
    }

    #[test]
    fn microphone_levels_and_write_delays_are_per_call() {
        let mut w = MicWrites::default();
        w.level(&[0, 128, 0, 0]);
        assert_eq!((w.peak, w.samples), (32768, 2));
        assert_eq!(w.rms().round() as u32, 23170);
        w.write(Duration::from_millis(19), true);
        w.write(Duration::from_millis(100), false);
        assert_eq!((w.slow, w.failed, w.writes, w.max.as_millis()), (1, 1, 1, 100));
        assert_eq!(MicWrites::default().rms(), 0.0);
    }

    #[tokio::test]
    async fn telephony_pcm_catches_up_after_one_second_without_splicing_old_samples() {
        for (rate, output, codec) in [
            (48_000, 16_000, Codec::Pcm), (16_000, 24_000, Codec::Opus),
            (44_100, 44_100, Codec::Pcm), (24_000, 16_000, Codec::AacEld),
        ] {
            let format = Format { rate: output, codec, mask: 0, channels: if output == 44_100 { 2 } else { 1 } };
            let (mut phone, mut local) = UnixStream::pair().unwrap();
            let (mut reader, _) = local.split();
            let mut pcm = DownlinkPcm::new(rate, vec![]);
            // A previous partial conversion may still contain old speech.
            pcm.samples.push_back(-999);
            pcm.converter.push(&(-999i16).to_le_bytes(), rate, output, &mut pcm.samples);
            let mut burst = (-999i16).to_le_bytes().repeat(rate as usize);
            burst.extend(1234i16.to_le_bytes().repeat(rate as usize * 60 / 1000));
            let mut scratch = vec![0; 16 * 1024];
            let (written, filled) = tokio::join!(phone.write_all(&burst), pcm.fill(&mut reader, &mut scratch, format));
            written.unwrap();
            filled.unwrap();
            assert_eq!(pcm.ms(pcm.peak), 1060);
            assert_eq!(pcm.ms(pcm.skipped), 1000);
            assert!(pcm.samples.len() >= format.frames());
            assert!(pcm.samples.iter().all(|&v| v == 1234));
        }
    }

    #[tokio::test]
    async fn telephony_pcm_keeps_jitter_and_split_samples_at_the_limit() {
        let format = Format { rate: 16_000, codec: Codec::Pcm, mask: 0, channels: 1 };
        let (mut phone, mut local) = UnixStream::pair().unwrap();
        let (mut reader, _) = local.split();
        let mut pcm = DownlinkPcm::new(16_000, vec![]);
        let data: Vec<_> = (0..2240i16).flat_map(i16::to_le_bytes).collect();
        pcm.append(&data[..3841], 0, 1920); // 120 ms plus the first byte of the next sample.
        let mut scratch = [0; 127];
        for i in 0..7 {
            if i == 6 { phone.write_all(&data[3841..]).await.unwrap(); }
            pcm.fill(&mut reader, &mut scratch, format).await.unwrap();
            assert!(pcm.samples.drain(..).eq(i * 320..(i + 1) * 320));
        }
        assert_eq!(pcm.skipped, 0);
        pcm.append(&data[..3843], 0, 1920);
        pcm.append(&data[3843..], 0, 1920);
        assert_eq!(pcm.bytes.make_contiguous(), &data[2560..]);
        assert_eq!(pcm.skipped, 1280);
    }

    #[tokio::test]
    async fn telephony_pcm_one_packet_overshoot_gets_one_send_not_one_grace_per_read() {
        let format = Format { rate: 16_000, codec: Codec::Pcm, mask: 0, channels: 1 };
        for sustained in [false, true] {
            let (mut phone, mut local) = UnixStream::pair().unwrap();
            let (mut reader, _) = local.split();
            let mut pcm = DownlinkPcm::new(16_000, vec![]);
            let mut scratch = [0; 321]; // more than one odd-sized read above 120 ms
            let data: Vec<_> = (0..2560i16).flat_map(i16::to_le_bytes).collect();
            phone.write_all(&data[..4480]).await.unwrap();
            pcm.fill(&mut reader, &mut scratch, format).await.unwrap();
            assert!(pcm.samples.drain(..).eq(0..320));
            assert_eq!(pcm.skipped, 0);
            if sustained {
                phone.write_all(&data[4480..]).await.unwrap();
                reader.readable().await.unwrap();
                pcm.fill(&mut reader, &mut scratch, format).await.unwrap();
                assert_eq!(pcm.ms(pcm.skipped), 80);
                assert!(pcm.samples.drain(..).eq(1600..1920));
            } else {
                for i in 1..7 {
                    pcm.fill(&mut reader, &mut scratch, format).await.unwrap();
                    assert!(pcm.samples.drain(..).eq(i * 320..(i + 1) * 320));
                }
                assert_eq!(pcm.skipped, 0);
            }
            assert!(!pcm.over_limit_last_packet);
        }
    }

    fn report(sequence: u32, lsr: u32) -> [u8; 32] {
        let mut bytes = [0; 32];
        bytes[..4].copy_from_slice(&[0x81, 201, 0, 7]);
        bytes[16..20].copy_from_slice(&sequence.to_be_bytes());
        bytes[24..28].copy_from_slice(&lsr.to_be_bytes());
        bytes
    }

    #[test]
    fn loss_and_missing_sender_report_never_validate_playback_or_block_later_good_reports() {
        let mut receipt = CallSpeakerReceipt::default();
        receipt.sent_sender_report(128, Duration::ZERO);
        for seq in 0..=20u16 {
            let at = Duration::from_millis(200 * u64::from(seq));
            receipt.sent(seq, at);
            let mut rr = report(seq.into(), if seq < 10 && seq % 2 == 0 { 0 } else { 128 });
            if seq < 10 && seq % 2 == 1 { rr[12] = 255; }
            assert_eq!(receipt.confirmed(&rr, at), (seq >= 17).then_some(at + SPEAKER_RECEIPT_LIFETIME));
        }
    }

    #[test]
    fn speaker_receipt_requires_a_new_stable_window_after_a_late_report() {
        for gap in [400, 401] {
            let mut receipt = CallSpeakerReceipt::default();
            receipt.sent_sender_report(128, Duration::ZERO);
            let restart = 900 + gap;
            let times = [0, 300, 600, 900, restart, restart + 400, restart + 800, restart + 1200, restart + 1300];
            for (seq, ms) in times.into_iter().enumerate() {
                let at = Duration::from_millis(ms);
                receipt.sent(seq as u16, at);
                let expected = if gap == 400 { ms >= 1300 } else { ms >= restart + 1300 };
                assert_eq!(receipt.confirmed(&report(seq as u32, 128), at),
                    expected.then_some(at + SPEAKER_RECEIPT_LIFETIME), "gap={gap}ms at={ms}ms");
            }
        }
    }

    #[test]
    fn call_speaker_receipt_matches_only_recent_sent_sequences_and_rejects_replay() {
        let start = Duration::from_secs(12);
        let mut receipt = CallSpeakerReceipt::default();
        receipt.sent_sender_report(128, start);
        receipt.sent(u16::MAX, start);
        receipt.sent(1, start + Duration::from_millis(40)); // seq 0 was not written.
        let now = start + Duration::from_millis(100);
        assert_eq!(receipt.confirmed(&[], now), None);
        assert_eq!(receipt.confirmed(&report(65536, 128), now), None);
        assert_eq!(receipt.confirmed(&report(1, 128), now), None);
        assert_eq!(receipt.confirmed(&report(65537, 127), now), None);
        assert!(receipt.last_report.is_none());
        let mut wrong_source = report(65537, 128);
        wrong_source[11] = 1;
        assert_eq!(receipt.confirmed(&wrong_source, now), None);
        let mut invalid_compound = report(65537, 128).to_vec();
        invalid_compound.extend_from_slice(&[0x81, 201, 0, 7]);
        assert_eq!(receipt.confirmed(&invalid_compound, now), None);
        assert_eq!(receipt.confirmed(&report(65537, 128), now), None);
        assert_eq!(receipt.confirmed(&report(65537, 128), now), None);
        assert_eq!(receipt.confirmed(&report(65535, 128), now), None);
        receipt.sent(2, now);
        assert_eq!(receipt.confirmed(&report(65538, 128), now), None);
        assert_eq!(receipt.last_report.as_ref().unwrap().sequence, 65537);
        let second = now + MIN_SPEAKER_REPORT_GAP;
        assert_eq!(receipt.confirmed(&report(65538, 128), second), None);
        let third = second + MIN_SPEAKER_REPORT_GAP;
        receipt.sent(3, third);
        assert_eq!(receipt.confirmed(&report(65539, 128), third), None);
        for (start_seq, start_ms, count, stable) in [(4, 5000, 3, false), (7, 10000, 11, true), (18, 15000, 11, false)] {
            let group = start + Duration::from_millis(start_ms);
            receipt.sent_sender_report(start_seq, group);
            for index in 0..count {
                let at = group + Duration::from_millis(150 * u64::from(index));
                let seq = start_seq + index;
                receipt.sent(seq as u16, at);
                let confirmed = receipt.confirmed(&report(65536 + seq, start_seq), at + Duration::from_millis(40));
                assert_eq!(confirmed, (stable && index >= 9).then_some(at + SPEAKER_RECEIPT_LIFETIME));
            }
        }
    }

    #[test]
    fn compound_sender_report_can_confirm_the_same_call_ssrc() {
        let mut sr = vec![0; 8 + 52];
        sr[..4].copy_from_slice(&[0x80, 201, 0, 1]);
        sr[8..12].copy_from_slice(&[0x81, 200, 0, 12]);
        sr[44..48].copy_from_slice(&42u32.to_be_bytes());
        sr[52..56].copy_from_slice(&128u32.to_be_bytes());
        assert_eq!(call_reception_report(&sr), Some((42, 128)));
        sr[40] = u8::MAX;
        assert_eq!(call_reception_report(&sr), None);
    }
    use std::{io::Write, os::fd::AsRawFd};

    const MIC_TEST_KEY: [u8; 32] = [42; 32];

    #[derive(Default)]
    struct DelayedEld(VecDeque<(Instant, u64, Vec<u8>)>);

    impl DelayedEld {
        fn queue(&mut self, au: &[u8], pts: u64) -> Result<bool, String> {
            let Some(&sample) = au.first() else { return Err("invalid raw access unit size".into()); };
            let delay = match sample {
                42 => 0,
                77 => return Err("decoder runtime failure".into()),
                99 => 300,
                _ => 6,
            };
            let pcm = vec![sample; call_aac_eld::PCM_BYTES_PER_AU];
            self.0.push_back((Instant::now() + Duration::from_millis(delay), pts, pcm));
            Ok(true)
        }

        fn poll(&mut self) -> Result<Option<(u64, Vec<u8>)>, String> {
            Ok(self.0.pop_front_if(|(ready_at, _, _)| Instant::now() >= *ready_at)
                .map(|(_, pts, pcm)| (pts, pcm)))
        }
    }

    fn eld_microphone(socket: &UdpSocket) -> MicrophoneInput<'_, DelayedEld> {
        let format = Format { rate: 24_000, channels: 1, mask: 1 << 27, codec: Codec::AacEld };
        MicrophoneInput::new(socket, socket.local_addr().unwrap().ip(), MIC_TEST_KEY, format.channels, None,
            Some(EldUplink::new(DelayedEld::default(), format.rate, DelayedEld::queue, DelayedEld::poll)))
    }

    async fn send_mic_packet(sender: &UdpSocket, socket: &UdpSocket, seq: u16, nonce: u64, au: &[u8]) {
        let mut rtp = vec![0x80, TYPE as u8];
        rtp.extend(seq.to_be_bytes());
        rtp.extend([0, 0, 0, 0, 0, 0, 0, 1]);
        let sealed = crate::crypto::chacha_seal(&MIC_TEST_KEY, &crate::crypto::nonce64(nonce), au, &rtp[4..12]);
        rtp.extend(sealed);
        rtp.extend(nonce.to_le_bytes());
        sender.send_to(&rtp, socket.local_addr().unwrap()).await.unwrap();
    }

    #[test]
    fn startup_mic_diagnostic_converts_large_sample_counts_before_multiplication() {
        let startup = StartupMic::new(48_000);
        assert_eq!(startup.duration_ms(4_800_000), 100_000);
        assert_eq!(startup.duration_ms(960), 20);
    }

    #[test]
    fn call_route_preserves_short_preroll_and_limits_long_mic_backlog_by_sample_rate() {
        let now = Instant::now();
        for rate in [16_000, 24_000, 44_100, 48_000] {
            let mut startup = StartupMic::new(rate);
            let packet = |n| (6000, vec![n; rate as usize / 50 * 2]);
            for n in 1..=10 { startup.push(now, packet(n)); }
            startup.expire(now + Duration::from_millis(200));
            assert_eq!(startup.discarded, 0);
            assert_eq!(startup.queue.front().unwrap().1, packet(1));
            startup.push(now, packet(11));
            assert_eq!(startup.discarded, 0);
            assert_eq!(startup.queue.front().unwrap().1, packet(1));
            for n in 12..=30 { startup.push(now, packet(n)); }
            startup.finish(now);
            assert_eq!(startup.discarded, rate as usize * 380 / 1000);
            assert_eq!(startup.samples, rate as usize * 220 / 1000);
            assert_eq!(startup.queue.into_iter().map(|(_, frame)| frame).collect::<Vec<_>>(),
                (20..=30).map(packet).collect::<Vec<_>>());
        }
    }

    #[tokio::test(start_paused = true)]
    async fn call_route_ready_and_first_write_straddle_the_preroll_boundary() {
        let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let mut input = eld_microphone(&socket);
        let mut startup = StartupMic::new(24_000);
        for n in 1..=11 {
            if n > 1 { tokio::time::advance(Duration::from_millis(20)).await; }
            startup.push(Instant::now(), (6000, vec![n; 960]));
        }
        tokio::time::advance(Duration::from_millis(1)).await;
        let ready = Instant::now();
        startup.finish(ready);
        tokio::time::advance(Duration::from_millis(20)).await;
        for n in 1..=11 {
            assert_eq!(startup.next(&mut input, ready).await.unwrap(), Some(((6000, vec![n; 960]), false)));
        }
        assert_eq!((startup.discarded, startup.samples), (0, 0));
    }

    #[test]
    fn call_route_grace_preserves_partial_frames_but_never_replays_a_stalled_burst() {
        let now = Instant::now();
        for (rate, frames) in [(44_100, 352usize), (48_000, 352), (16_000, 480)] {
            let mut startup = StartupMic::new(rate);
            let count = rate as usize / 5 / frames + 1;
            for n in 0..count {
                startup.push(now + Duration::from_secs_f64((n * frames) as f64 / rate as f64),
                    (6000, vec![1; frames * 2]));
            }
            startup.finish(now + Duration::from_millis(201));
            assert_eq!(startup.samples, count * frames);
            startup.expire(now + Duration::from_millis(231));
            assert!(startup.discarded >= frames);
        }
        let mut burst = StartupMic::new(24_000);
        for _ in 0..11 { burst.push(now, (6000, vec![1; 960])); }
        burst.finish(now + Duration::from_millis(201));
        assert!(burst.queue.is_empty());
    }

    #[tokio::test(start_paused = true)]
    async fn call_route_at_230ms_keeps_the_first_quiet_packet_only_across_short_dispatch() {
        let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let mut input = eld_microphone(&socket);
        for (ready_ms, dispatch_ms, first) in [(230, 1, 1), (230, 5, 1), (230, 6, 2), (231, 0, 2)] {
            let mut startup = StartupMic::new(24_000);
            let start = Instant::now();
            for n in 0..23 {
                let mut pcm = vec![0; 480];
                pcm[0] = n as u8 + 1;
                startup.push(start + Duration::from_millis(n * 10), (6000, pcm));
            }
            assert_eq!(startup.samples, 23 * 240);
            tokio::time::advance(Duration::from_millis(ready_ms)).await;
            let ready = Instant::now();
            startup.finish(ready);
            tokio::time::advance(Duration::from_millis(dispatch_ms)).await;
            let ((_, pcm), live) = startup.next(&mut input, ready).await.unwrap().unwrap();
            assert_eq!(pcm[0], first);
            assert!(!live);
        }
    }

    #[tokio::test(start_paused = true)]
    async fn call_route_coalesced_packets_share_one_fixed_dispatch_deadline_without_mute_credit() {
        let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let mut input = eld_microphone(&socket);
        let mut startup = StartupMic::new(24_000);
        let start = Instant::now();
        for n in 0..23 {
            // Three 10 ms packets arrived in the first 2 ms, then normal cadence.
            let arrival_ms = if n < 3 { n } else { n * 10 };
            startup.push(start + Duration::from_millis(arrival_ms), (6000, vec![n as u8 + 1; 480]));
        }
        tokio::time::advance(Duration::from_millis(230)).await;
        let ready = Instant::now();
        startup.finish(ready);
        tokio::time::advance(Duration::from_millis(5)).await;
        for n in [1, 2] {
            assert_eq!(startup.next(&mut input, ready).await.unwrap(), Some(((6000, vec![n; 480]), false)));
        }
        // Do not extend grace through a second write. The third packet is
        // over 230 ms old after the deadline, while the fourth is still fresh.
        tokio::time::advance(Duration::from_micros(1)).await;
        assert_eq!(startup.next(&mut input, ready).await.unwrap(), Some(((6000, vec![4; 480]), false)));
        assert_eq!(startup.discarded, 240);
    }

    #[tokio::test(start_paused = true)]
    async fn call_route_rtp_queued_at_ready_is_delivered_without_mute_credit() {
        let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let sender = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let mut input = eld_microphone(&socket);
        let mut startup = StartupMic::new(24_000);
        send_mic_packet(&sender, &socket, 1, 1, &[42]).await;
        send_mic_packet(&sender, &socket, 2, 2, &[17]).await;
        socket.readable().await.unwrap();
        let ready = Instant::now();
        startup.finish(ready);
        tokio::time::advance(STARTUP_MIC_DISPATCH).await;
        for sample in [42, 17] {
            let ((_, pcm), live) = startup.next(&mut input, ready).await.unwrap().unwrap();
            assert_eq!(pcm, vec![sample; 960]);
            assert!(!live);
        }
        let (packet, ()) = tokio::join!(biased;
            startup.next(&mut input, ready),
            async {
                tokio::time::sleep(Duration::from_millis(10)).await;
                send_mic_packet(&sender, &socket, 3, 3, &[42]).await;
            }
        );
        assert!(packet.unwrap().unwrap().1);
    }

    #[test]
    fn call_route_silent_start_does_not_cut_the_first_quiet_syllable() {
        let now = Instant::now();
        let mut startup = StartupMic::new(24_000);
        for n in 0..31 {
            let mut pcm = vec![0; 960];
            if n >= 25 && n != 27 { pcm[0] = 1; }
            startup.push(now + Duration::from_millis(n * 20), (6000, pcm));
        }
        startup.finish(now + Duration::from_millis(620));
        assert_eq!(startup.samples, 6 * 480);
        assert_eq!(startup.queue.iter().map(|(_, (_, bytes))| bytes[0]).collect::<Vec<_>>(), [1, 1, 0, 1, 1, 1]);
    }

    #[tokio::test(start_paused = true)]
    async fn call_route_delayed_eld_before_ready_is_speech_but_not_mute_evidence() {
        let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let mut input = eld_microphone(&socket);
        let mut startup = StartupMic::new(24_000);
        let first = Instant::now();
        startup.push(first, (6000, vec![1; 960]));
        assert_eq!(input.eld.as_mut().unwrap().offer_timed(vec![17], 6000, first).unwrap(), None);
        tokio::time::advance(Duration::from_millis(2)).await;
        let ready = Instant::now();
        startup.finish(ready);
        assert_eq!(startup.next(&mut input, ready).await.unwrap(), Some(((6000, vec![1; 960]), false)));
        assert_eq!(startup.next(&mut input, ready).await.unwrap(), Some(((6000, vec![17; 960]), false)));
        assert_eq!(input.eld.as_mut().unwrap().offer_timed(vec![18], 6000, Instant::now()).unwrap(), None);
        assert_eq!(startup.next(&mut input, ready).await.unwrap(), Some(((6000, vec![18; 960]), true)));
    }

    #[test]
    fn call_route_does_not_replay_stalled_packets_or_inherit_the_previous_offers_backlog() {
        let now = Instant::now();
        let mut startup = StartupMic::new(24_000);
        startup.push(now, (6000, vec![1; 960]));
        startup.push(now + Duration::from_millis(180), (6000, vec![2; 960]));
        startup.expire(now + Duration::from_millis(201));
        assert_eq!((startup.discarded, startup.samples), (480, 480));
        assert_eq!(startup.queue.front().unwrap().1, (6000, vec![2; 960]));
        drop(startup);
        let mut next = StartupMic::new(24_000);
        assert_eq!(next.pop(), None);
        for _ in 0..100 { next.push(now, (6001, vec![3; 2])); }
        assert_eq!((next.queue.len(), next.samples), (64, 64));
    }

    #[tokio::test]
    async fn call_route_preroll_uses_the_live_authenticated_decoder_and_propagates_failures() {
        let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let sender = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let mut input = eld_microphone(&socket);
        let mut startup = StartupMic::new(24_000);
        send_mic_packet(&sender, &socket, 1, 1, &[42]).await;
        send_mic_packet(&sender, &socket, 1, 1, &[42]).await;
        send_mic_packet(&sender, &socket, 2, 2, &[77]).await;
        let failure = tokio::time::timeout(Duration::from_secs(2), startup.collect(&mut input)).await.unwrap();
        assert_eq!(failure, "decoder runtime failure");
        assert_eq!(input.stats.duplicates, 1);
        assert_eq!(startup.samples, 480);
        assert_eq!(startup.queue.front().unwrap().1, (sender.local_addr().unwrap().port(), vec![42; 960]));
    }

    #[tokio::test]
    async fn telephony_drops_authenticated_empty_eld_without_losing_microphone() {
        let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let sender = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let mut input = eld_microphone(&socket);
        send_mic_packet(&sender, &socket, 1, 1, &[]).await;
        send_mic_packet(&sender, &socket, 2, 2, &[42]).await;
        let result = tokio::time::timeout(Duration::from_millis(100), input.next_pcm()).await.unwrap().unwrap();
        assert_eq!(result.map(|(_, pcm)| pcm), Some((sender.local_addr().unwrap().port(), vec![42; 960])));
    }

    #[tokio::test]
    async fn telephony_delivers_delayed_eld_pcm_without_another_rtp_packet() {
        let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let sender = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let mut input = eld_microphone(&socket);
        send_mic_packet(&sender, &socket, 1, 1, &[17]).await;
        let result = tokio::time::timeout(Duration::from_millis(100), input.next_pcm()).await;
        assert_eq!(result.unwrap().unwrap().map(|(_, pcm)| pcm), Some((sender.local_addr().unwrap().port(), vec![17; 960])));
    }

    #[tokio::test]
    async fn telephony_does_not_treat_an_eld_decoder_failure_as_a_bad_rtp_packet() {
        let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let sender = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let mut input = eld_microphone(&socket);
        send_mic_packet(&sender, &socket, 1, 1, &[77]).await;
        let result = tokio::time::timeout(Duration::from_millis(100), input.next_pcm()).await.unwrap();
        assert_eq!(result, Err("decoder runtime failure".into()));
    }

    #[tokio::test]
    async fn telephony_discards_delayed_eld_pcm_when_a_new_sender_arrives_after_idle() {
        let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let first = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let second = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let mut input = eld_microphone(&socket);
        input.deadline = Some(Instant::now() + Duration::from_millis(30));
        send_mic_packet(&first, &socket, 11, 1, &[99]).await;
        assert_eq!(input.next_pcm().await.unwrap(), None);
        tokio::time::sleep(Duration::from_millis(300)).await;
        send_mic_packet(&second, &socket, 1, 2, &[42]).await;
        let result = tokio::time::timeout(Duration::from_millis(100), input.next_pcm()).await.unwrap().unwrap();
        assert_eq!(result.map(|(_, pcm)| pcm), Some((second.local_addr().unwrap().port(), vec![42; 960])));
    }

    #[test]
    fn abandoned_local_microphone_socket_reports_hangup_before_draining_pcm() {
        let (mut rust, shell) = LocalSocket::pair().unwrap();
        rust.write_all(&[0, 2, 42, 0]).unwrap();
        drop(rust);
        let mut state = libc::pollfd { fd: shell.as_raw_fd(), events: 0, revents: 0 };
        assert_eq!(unsafe { libc::poll(&mut state, 1, 0) }, 1);
        assert_ne!(state.revents & libc::POLLHUP, 0);
    }

    #[test]
    fn setup_port_telephony_keeps_optional_control_and_strict_id() {
        let format = Format { rate: 16_000, channels: 1, mask: 1 << 4, codec: Codec::Pcm };
        let row = |id, data, control| Value::dict(vec![("streamConnectionID", id), ("dataPort", data), ("controlPort", control)]);
        assert_eq!(accept(format, 1, &row(Value::int(1), Value::real(7001.0), Value::str("7002"))), Ok((7001, Some(7002))));
        assert_eq!(accept(format, 1, &row(Value::int(1), Value::str("7001"), Value::int(0))), Ok((7001, None)));
        assert!(accept(format, 1, &row(Value::str("1"), Value::int(7001), Value::int(0))).is_err());
        assert!(accept(format, 1, &row(Value::int(1), Value::str("0"), Value::int(0))).is_err());
        assert!(accept(format, 1, &row(Value::int(1), Value::int(7001), Value::real(7002.5))).is_err());
    }

    #[test]
    fn telephony_rejects_stream_level_refusal_and_conflicting_packet_format() {
        let format = Format { rate: 16_000, channels: 1, mask: 1 << 4, codec: Codec::Pcm };
        let reply = |extra| {
            let mut fields = vec![("type", Value::int(100)), ("dataPort", Value::int(7010))];
            fields.extend(extra);
            Value::dict(fields)
        };
        assert_eq!(accept(format, 1, &reply(vec![])), Ok((7010, None)));
        assert_eq!(accept(format, 1, &reply(vec![("status", Value::int(0))])), Ok((7010, None)));
        for field in [("status", Value::int(-6722)), ("status", Value::str("0")),
            ("ct", Value::int(32)), ("spf", Value::int(480))] {
            assert!(accept(format, 1, &reply(vec![field.clone()])).is_err(), "accepted {field:?}");
        }
    }

    #[test]
    fn telephony_requires_a_single_bidirectional_receiver_record() {
        let row = |kind, audio_type, input, output| Value::dict(vec![
            ("type", Value::int(kind)), ("audioType", Value::str(audio_type)),
            ("audioInputFormats", Value::int(input)), ("audioOutputFormats", Value::int(output)),
        ]);
        let info = |rows| Value::dict(vec![("audioFormats", Value::array(rows))]);
        let pcm16 = 1 << 4;
        assert!(formats(&info(vec![row(100, "telephony", 0, pcm16), row(100, "telephony", pcm16, 0),
            row(100, "speechRecognition", pcm16, pcm16), row(102, "telephony", pcm16, pcm16)])).next().is_none());
        let selected = formats(&info(vec![row(100, "telephony", 1 << 28, 1 << 28)])).next().unwrap();
        assert_eq!((selected.rate, selected.frames(), selected.codec), (16000, 320, Codec::Opus));
        let mut encoder = crate::opus_encode::OpusEncoder::new_call(selected.rate, selected.frames()).unwrap();
        let encoded = encoder.encode_mono_packet(&[10; 320]).unwrap();
        let mut decoder = CallOpusDecoder::new(selected.rate).unwrap();
        let decoded = decoder.decode(&encoded).unwrap();
        assert_eq!(decoded.len(), 320);
        assert!(encoder.encode_mono_packet(&[10; 319]).is_err());
    }

    #[test]
    fn telephony_matches_mgu_aac_eld_at_both_declared_rates() {
        let info = Value::dict(vec![("audioFormats", Value::array(vec![Value::dict(vec![
            ("type", Value::int(100)), ("audioType", Value::str("telephony")),
            ("audioInputFormats", Value::int(0x0c00_0000)), ("audioOutputFormats", Value::int(0x0c00_0000)),
        ])]))]);
        let actual = formats(&info).map(|format| (format.mask, format.rate, format.frames(), format.compression()))
            .collect::<Vec<_>>();
        assert_eq!(actual, [(1 << 27, 24_000, 480, 8), (1 << 26, 16_000, 480, 8)]);
    }

    #[test]
    fn telephony_preserves_declared_zero_latency_but_omits_unknown_latency() {
        let format = Format { rate: 24_000, channels: 1, mask: 1 << 29, codec: Codec::Opus };
        let declared = Value::dict(vec![("audioLatencies", Value::array(vec![Value::dict(vec![
            ("type", Value::int(100)), ("audioType", Value::str("telephony")), ("outputLatencyMicros", Value::int(0)),
        ])]))]);
        for (info, expected) in [(Value::dict(vec![]), None), (declared, Some(0))] {
            let request = bplist::parse(&setup(format, 7, 7001, SetupFields::Extended(Some(7002)), &info)).unwrap();
            let stream = &request.get("streams").unwrap().as_array().unwrap()[0];
            assert_eq!(stream.get("audioLatencyMs").and_then(Value::as_int), expected);
        }
    }

    #[test]
    fn telephony_sets_vocoder_rate_only_when_receiver_advertises_it() {
        let format = Format { rate: 24_000, channels: 1, mask: 1 << 29, codec: Codec::Opus };
        let advertised = Value::dict(vec![("extendedFeatures", Value::array(vec![Value::str("vocoderInfo")]))]);
        let other = Value::dict(vec![("extendedFeatures", Value::array(vec![Value::str("other")]))]);
        for (info, expected) in [(advertised, Some(Value::Real(16_000.0))), (other, None), (Value::dict(vec![]), None)] {
            let request = bplist::parse(&setup(format, 7, 7001, SetupFields::Extended(None), &info)).unwrap();
            let stream = &request.get("streams").unwrap().as_array().unwrap()[0];
            assert_eq!(stream.get("sr"), Some(&Value::Int(24_000)));
            assert_eq!(stream.get("vocoderInfo").and_then(|info| info.get("sampleRate")), expected.as_ref());
        }
    }

    #[test]
    fn telephony_stereo_microphone_is_downmixed_and_converted_to_native_endian() {
        assert_eq!(mono_pcm(&[0x11, 0x22, 0x13, 0x24], 2), Some(vec![0x23, 0x12]));
        assert_eq!(mono_pcm(&[0xff, 0x80], 1), Some(vec![0x80, 0xff]));
        assert_eq!(mono_pcm(&[0, 0, 0], 2), None);
    }
}
