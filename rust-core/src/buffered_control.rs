//! Playback control for one TCP main-buffered audio stream.
use crate::{
    bplist::{self, Value},
    buffered_ownership::Ownership,
    rtsp::RtspChannel,
};
use std::{io, sync::{Arc, OnceLock}, time::{Duration, Instant}};
use tokio::sync::{oneshot, watch, Mutex, OwnedMutexGuard};

const CONTROL_TIMEOUT: Duration = Duration::from_secs(1);

#[derive(Clone)]
pub(crate) struct MediaBoundary {
    pub(crate) input: Arc<crate::aux_audio::Input>,
    pub(crate) playback: u64,
    pub(crate) grant: u64,
    pub(crate) at: Instant,
    // A delayed title may arrive after the first new record. In that case
    // never extend the FLUSHBUFFERED range to the current writer position.
    pub(crate) through: Option<(u32, u32)>,
}

struct Playback {
    losses: u64,
    last_written: Option<(u32, u32)>,
    start_requested: bool,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Mode { GetAnchor, DeferredAnchor, Id9SetRate }

impl Mode {
    fn name(self) -> &'static str {
        match self {
            Self::GetAnchor => "GETANCHOR",
            Self::DeferredAnchor => "DEFERRED_ANCHOR",
            Self::Id9SetRate => "ID9_SETRATE",
        }
    }
}

#[derive(Debug)]
struct RtspStatus { method: &'static str, code: u16 }

impl std::fmt::Display for RtspStatus {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "type103 {} RTSP {}", self.method, self.code)
    }
}
impl std::error::Error for RtspStatus {}

struct Stream {
    channel: Arc<RtspChannel>,
    uri: String,
    anchor_uri: Option<String>,
    sample_rate: u32,
    samples_per_packet: u32,
    ownership: watch::Receiver<Ownership>,
    retired: watch::Receiver<bool>,
    failure: OnceLock<String>,
    mode: OnceLock<Mode>,
    playing_generation: parking_lot::Mutex<Option<u64>>,
    last_player_flush: parking_lot::Mutex<Option<(u64, u32, u32)>>,
}

impl Stream {
    fn mode(&self) -> Mode { self.mode.get().copied().unwrap_or(Mode::GetAnchor) }

    async fn request(&self, method: &'static str, body: Value) -> io::Result<Option<Value>> {
        self.request_while(method, body, CONTROL_TIMEOUT, None).await
    }

    async fn playback_request(&self, method: &'static str, body: Value, start_grant: Option<u64>) -> io::Result<Option<Value>> {
        if self.mode() != Mode::Id9SetRate { return self.request(method, body).await; }
        // The shared RTSP writer can be busy after buffered_commands was acquired.
        // Only the start needs its original grant. A rapid return still owes the
        // old prefix a flush and pause before new samples can be admitted.
        let check = |write: &mut dyn FnMut() -> io::Result<usize>| {
            let retired = self.retired.borrow();
            if *retired || self.channel.peer_teardown_pending() { return None; }
            let owner = self.ownership.borrow();
            if start_grant.is_some_and(|g| !owner.owned || owner.losses != g) { return None; }
            Some(write())
        };
        self.request_while(method, body, CONTROL_TIMEOUT, Some(&check)).await
    }

    async fn request_while(&self, method: &'static str, body: Value, timeout: Duration, check: Option<crate::rtsp::CheckedWrite<'_>>) -> io::Result<Option<Value>> {
        if *self.retired.borrow() {
            return Err(io::Error::new(io::ErrorKind::Interrupted, "buffered stream retired"));
        }
        let uri = if method == "GETANCHOR" { self.anchor_uri.as_deref().unwrap_or(&self.uri) } else { &self.uri };
        let response = self.channel.request_plist_while(method, uri, &bplist::encode(&body),
            timeout, check).await.map_err(|error| io::Error::other(error.to_string()))?;
        let status = response.status();
        if matches!(method, "FLUSHBUFFERED" | "SETRATE" | "SETRATEANCHORTIME") {
            self.channel.log_idc23(format!("BUFFERED-AUDIO: RTSP#{} type=103 method={method} CSeq={:?} rtsp_status={status} bodyBytes={} monoNs={} receiver_audio=unknown",
                self.channel.trace_id(), response.cseq(), response.body.len(), crate::timing::monotonic_nanos()));
        }
        // The shared channel can also parse HTTP replies. Only RTSP is evidence
        // for either an accepted control command or the GETANCHOR 501 fallback.
        if !response.first_line.starts_with("RTSP/") {
            return Err(io::Error::other(format!("type103 {method} non-RTSP status {status}")));
        }
        if status != 200 {
            return Err(io::Error::other(RtspStatus { method, code: status }));
        }
        if response.body.is_empty() { return Ok(None); }
        let plist = bplist::parse_rtsp(&response.body).map_err(io::Error::other)?;
        if plist.as_dict().is_none() { return Err(io::Error::other(format!("{method} response is not a dictionary"))); }
        if let Some(value) = plist.get("status") {
            let business = value.as_int().ok_or_else(|| io::Error::other(format!("type103 {method} invalid status")))?;
            if business != 0 {
                return Err(io::Error::other(format!("type103 {method} status {business}")));
            }
        }
        Ok(Some(plist))
    }

    // The CarPlay NTP path in mib2q-carplay-rgi/hook/audio/audio_hook.c
    // (spa103_get_session_network_time) returns a render time on its synchronized
    // session clock (including its chosen scheduling lead). Keep all four integers
    // unchanged, including signed NTP seconds, fractional bits and a zero NTP
    // timeline ID. A PTP grandmaster or synthesized local wall time is unnecessary.
    async fn clock(&self) -> io::Result<Option<Vec<(&'static str, Value)>>> {
        let Some(reply) = self.request("GETANCHOR", rate(1)).await? else { return Ok(None); };
        let fields = ["networkTimeSecs", "networkTimeFrac", "networkTimeTimelineID", "networkTimeFlags"]
            .into_iter().map(|key| {
                reply.get(key).and_then(Value::as_int).map(|n| (key, Value::int(n)))
                    .ok_or_else(|| io::Error::other(format!("type103 GETANCHOR missing {key}")))
            }).collect::<io::Result<_>>()?;
        Ok(Some(fields))
    }

    async fn start(&self, generation: u64, ts: u32) -> io::Result<()> {
        let _ordered = self.channel.buffered_commands.lock().await;
        if !self.permits(generation) { return Ok(()); }
        match self.mode() {
            Mode::GetAnchor => {
                let Some(mut fields) = self.clock().await? else {
                    return Err(io::Error::other("type103 GETANCHOR returned no session clock"));
                };
                if !self.permits(generation) { return Ok(()); }
                for (key, value) in [
                    ("rate", 1), ("rtpTime", ts), ("mediaTimeValue", ts), ("mediaTimeScale", self.sample_rate),
                    ("firstAudibleRTPTime", ts), ("firstAudibleMediaTimeValue", ts),
                    ("firstAudibleMediaTimeScale", self.sample_rate),
                ] {
                    fields.push((key, Value::int(value.into())));
                }
                self.request("SETRATEANCHORTIME", Value::dict(fields)).await?;
            }
            // DiPlay's GETANCHOR is null until the first SETRATE. The rate command itself
            // creates the anchor from rtpTime and the receiver clock.
            Mode::DeferredAnchor => {
                self.request("SETRATEANCHORTIME", audible_rate(1, ts, self.sample_rate)).await?;
            }
            Mode::Id9SetRate => {
                let reply = self.playback_request("SETRATE", Value::dict(vec![
                    ("rate", Value::int(1)), ("mediaTimeValue", Value::int(ts.into())),
                    ("mediaTimeScale", Value::int(self.sample_rate.into())),
                ]), Some(generation)).await?.ok_or_else(|| io::Error::other("type103 SETRATE missing receiver anchor"))?;
                let [secs, frac, timeline, flags] = setrate_anchor(&reply, ts, self.sample_rate)?;
                crate::emit_log(&format!("BUFFERED-AUDIO: type103 mode=ID9_SETRATE lossGeneration={generation} rtp={ts} receiver_mapping=validated networkTimeSecs={secs} networkTimeFrac={frac} networkTimeTimelineID={timeline} networkTimeFlags={flags}"));
            }
        }
        if self.permits(generation) && !*self.retired.borrow() {
            *self.playing_generation.lock() = Some(generation);
        }
        Ok(())
    }

    fn permits(&self, generation: u64) -> bool {
        let owner = *self.ownership.borrow();
        owner.owned && owner.losses == generation
    }

    async fn flush_media_boundary(&self, state: &Mutex<Playback>, boundary: &MediaBoundary) {
        let deadline = boundary.deadline();
        // A saved prefix was captured after packet_written. It does not need
        // to contend with the next song's TCP reservation or stop its writer.
        let cutoff = if let Some(point) = boundary.through {
            Some(point)
        } else {
            let Ok(locked) = tokio::time::timeout_at(deadline.into(), state.lock()).await else { return; };
            locked.last_written.filter(|_| locked.losses == boundary.grant)
        };
        let Some((seq, ts)) = cutoff else { return; };
        let Ok(_ordered) = tokio::time::timeout_at(deadline.into(), self.channel.buffered_commands.lock()).await else { return; };
        let Some(remaining) = deadline.checked_duration_since(Instant::now()) else { return; };
        let check = |write: &mut dyn FnMut() -> io::Result<usize>| {
            let owner = self.ownership.borrow();
            if *self.retired.borrow() || self.channel.peer_teardown_pending() ||
                !owner.owned || owner.losses != boundary.grant ||
                Instant::now() >= deadline { return None; }
            let _playback = boundary.input.boundary_guard(boundary.playback)?;
            crate::realtime_flush::write_prefix_once(&self.last_player_flush, (boundary.grant, seq, ts), write)
        };
        let last_sample = ts.wrapping_add(self.samples_per_packet.saturating_sub(1));
        let result = self.request_while("FLUSHBUFFERED", Value::dict(vec![
            ("flushUntilSeq", Value::int(seq.into())),
            ("flushUntilTS", Value::int(last_sample.into())),
        ]), remaining, Some(&check)).await;
        crate::emit_log(&format!("BUFFERED-AUDIO: RTSP#{} playbackBoundary={} grant={} seq={seq} sample={last_sample} result={:?}",
            self.channel.trace_id(), boundary.playback, boundary.grant, result.map(|_| ())));
    }

    async fn reconcile_loss(&self, state: &mut Playback) -> io::Result<()> {
        let owner = *self.ownership.borrow();
        let generation = owner.losses;
        if generation == state.losses { return Ok(()); }
        state.losses = generation;
        state.start_requested = false;
        let Some((seq, ts)) = state.last_written.take() else { return Ok(()); };
        // Prefix flush uses the inclusive wire sequence and final sample of the
        // last completed AU. The first sample sent after regain survives wrap.
        let last_sample = ts.wrapping_add(self.samples_per_packet.saturating_sub(1));
        let _ordered = self.channel.buffered_commands.lock().await;
        let started = owner.lost_at.unwrap_or_else(Instant::now);
        let flush = self.playback_request("FLUSHBUFFERED", Value::dict(vec![
            ("flushUntilSeq", Value::int(seq.into())),
            ("flushUntilTS", Value::int(last_sample.into())),
        ]), None).await;
        let flush_ms = started.elapsed().as_millis();
        let mode = self.mode();
        let pause_method = match mode { Mode::Id9SetRate => "SETRATE", Mode::GetAnchor | Mode::DeferredAnchor => "SETRATEANCHORTIME" };
        let pause = self.playback_request(pause_method, rate(0), None).await;
        let pause_ms = started.elapsed().as_millis();
        // Even a rejected flush should still attempt to stop playback.
        crate::emit_log(&format!(
            "BUFFERED-AUDIO: type103 lossGeneration={generation} flushUntilSeq={seq} flushUntilTS={last_sample} flush_ms={flush_ms} flush={:?} mode={} pause_method={pause_method} rate=0 pause_ms={pause_ms} pause={:?}",
            flush.as_ref().map(|_| ()), mode.name(), pause.as_ref().map(|_| ())));
        flush.and(pause).map(|_| ()).inspect_err(|error| {
            if !*self.retired.borrow() && !(mode == Mode::Id9SetRate && self.channel.peer_teardown_pending()) {
                let _ = self.failure.set(error.to_string());
            }
        })?;
        Ok(())
    }
}

// Conservative receiver-selected anchor: accept only a clock paired with the
// actual AU we requested, even if the receiver expresses it in another scale.
fn setrate_anchor(reply: &Value, ts: u32, sample_rate: u32) -> io::Result<[i64; 4]> {
    let integer = |key| reply.get(key).and_then(Value::as_int)
        .ok_or_else(|| io::Error::other(format!("type103 SETRATE invalid/missing {key}")));
    let value = integer("mediaTimeValue")?;
    let scale = integer("mediaTimeScale")?;
    if sample_rate == 0 || scale <= 0 || i128::from(value) * i128::from(sample_rate) != i128::from(ts) * i128::from(scale)
        || reply.get("rtpTime").is_some_and(|v| v.as_int() != Some(ts.into())) {
        return Err(io::Error::other("type103 SETRATE media mapping does not match written AU"));
    }
    let clock = [integer("networkTimeSecs")?, integer("networkTimeFrac")?,
        integer("networkTimeTimelineID")?, integer("networkTimeFlags")?];
    if clock[0] == 0 && clock[1] == 0 { return Err(io::Error::other("type103 SETRATE zero network time")); }
    Ok(clock)
}

fn rate(value: i64) -> Value {
    Value::dict(vec![("rate", Value::int(value))])
}

fn audible_rate(value: i64, ts: u32, sample_rate: u32) -> Value {
    Value::dict(vec![
        ("rate", Value::int(value)), ("rtpTime", Value::int(ts.into())),
        ("mediaTimeValue", Value::int(ts.into())), ("mediaTimeScale", Value::int(sample_rate.into())),
        ("firstAudibleRTPTime", Value::int(ts.into())), ("firstAudibleMediaTimeValue", Value::int(ts.into())),
        ("firstAudibleMediaTimeScale", Value::int(sample_rate.into())),
    ])
}

impl MediaBoundary {
    fn deadline(&self) -> Instant { self.at + crate::realtime_flush::MAX_QUEUE_AGE }
}

pub(crate) struct BufferedControl {
    stream: Arc<Stream>,
    state: Arc<Mutex<Playback>>,
    // The ownership observer must include an in-flight data write in its cutoff.
    // Holding this guard from prepare through packet_written serializes those two
    // operations and the observer without ever blocking the RTSP event handler.
    reservation: Option<OwnedMutexGuard<Playback>>,
    first_write: Option<oneshot::Sender<u64>>,
    retire: watch::Sender<bool>,
    boundaries: watch::Sender<Option<MediaBoundary>>,
    suppress_player_flush: bool,
}

impl BufferedControl {
    pub(crate) fn new(channel: Arc<RtspChannel>, uri: String, anchor_uri: Option<String>,
        sample_rate: u32, samples_per_packet: u32, suppress_player_flush: bool) -> Self {
        let mut changes = channel.buffered_ownership.subscribe();
        let losses = changes.borrow().losses;
        let (retire, mut retired) = watch::channel(false);
        let (first_write, started) = oneshot::channel();
        let (boundaries, mut pending) = watch::channel::<Option<MediaBoundary>>(None);
        let boundary_state = boundaries.clone();
        let stream = Arc::new(Stream { channel, uri, anchor_uri, sample_rate, samples_per_packet,
            ownership: changes.clone(), retired: retired.clone(), failure: OnceLock::new(), mode: OnceLock::new(),
            playing_generation: Default::default(), last_player_flush: Default::default() });
        let state = Arc::new(Mutex::new(Playback { losses, last_written: None, start_requested: false }));
        let observer = stream.clone();
        let playback = state.clone();
        crate::callback_context::spawn(async move {
            // Start from the generation that wrote the first record. A take may
            // already have occurred between the final TCP write and this task.
            let Ok(mut reconciled) = started.await else { return; };
            loop {
                if changes.borrow_and_update().losses != reconciled {
                    let mut locked = playback.lock().await;
                    if *retired.borrow() || observer.reconcile_loss(&mut locked).await.is_err() { break; }
                    reconciled = locked.losses;
                }
                tokio::select! {
                    biased;
                    _ = retired.changed() => break,
                    event = changes.changed() => if event.is_err() { break; },
                    event = pending.changed() => {
                        if event.is_err() { break; }
                        let boundary = pending.borrow_and_update().clone();
                        if let Some(boundary) = boundary {
                            observer.flush_media_boundary(&playback, &boundary).await;
                            boundary_state.send_if_modified(|last| {
                                if last.as_ref().is_some_and(|last| last.playback == boundary.playback) {
                                    *last = None;
                                    true
                                } else { false }
                            });
                        }
                    },
                }
            }
        });
        Self { stream, state, reservation: None, first_write: Some(first_write), retire, boundaries, suppress_player_flush }
    }

    pub(crate) fn loss_generation(&self) -> u64 { self.stream.ownership.borrow().losses }

    pub(crate) fn request_media_boundary(&self, boundary: MediaBoundary) -> bool {
        if self.first_write.is_some() || !self.stream.permits(boundary.grant) { return false; }
        if self.suppress_player_flush {
            // The caller has already advanced the local AAC timestamp floor.
            // Leave the ownership-loss flush in reconcile_loss active.
            crate::media_log::offer(format!("BUFFERED-AUDIO: RTSP#{} playbackBoundary={} grant={} remoteFlush=skipped experiment=298",
                self.stream.channel.trace_id(), boundary.playback, boundary.grant));
            return false;
        }
        self.boundaries.send_replace(Some(boundary));
        true
    }

    pub(crate) fn media_boundary_pending(&self) -> bool {
        self.boundaries.borrow().as_ref().is_some_and(|boundary|
            boundary.through.is_none() && Instant::now() < boundary.deadline())
    }

    pub(crate) fn suppresses_player_flush(&self) -> bool { self.suppress_player_flush }

    pub(crate) fn playing(&self) -> bool {
        let confirmed = *self.stream.playing_generation.lock();
        confirmed.is_some_and(|generation| self.stream.permits(generation))
    }

    pub(crate) fn failed(&self) -> bool { self.stream.failure.get().is_some() }

    pub(crate) fn control_mode(&self) -> &'static str { self.stream.mode().name() }

    pub(crate) async fn probe_anchor_for_profile(&self, allow_id9_setrate: bool, defer_empty_anchor: bool) -> io::Result<()> {
        let _ordered = self.stream.channel.buffered_commands.lock().await;
        if self.stream.mode.get().is_some() { return Ok(()); }
        let mode = match self.stream.clock().await {
            Ok(Some(_)) => Mode::GetAnchor,
            Ok(None) if defer_empty_anchor => {
                crate::emit_log("BUFFERED-AUDIO: type103 GETANCHOR preflight empty mode=DEFERRED_ANCHOR until SETRATEANCHORTIME playback_unconfirmed");
                Mode::DeferredAnchor
            }
            Ok(None) => return Err(io::Error::other("type103 GETANCHOR returned no session clock")),
            Err(err) if allow_id9_setrate && matches!(err.get_ref().and_then(|e| e.downcast_ref::<RtspStatus>()),
                Some(RtspStatus { method: "GETANCHOR", code: 501 })) => {
                crate::emit_log("BUFFERED-AUDIO: type103 GETANCHOR preflight RTSP 501 mode=ID9_SETRATE deferred_until_packet_written playback_unconfirmed");
                Mode::Id9SetRate
            }
            Err(err) => return Err(err),
        };
        let _ = self.stream.mode.set(mode); // serialized by buffered_commands above
        Ok(())
    }

    pub(crate) async fn prepare_packet(&mut self, _seq: u32, _ts: u32, generation: u64) -> io::Result<bool> {
        if self.reservation.is_some() { return Err(io::Error::other("uncompleted buffered data write")); }
        if let Some(error) = self.stream.failure.get() { return Err(io::Error::other(error.clone())); }
        let Ok(mut state) = self.state.clone().try_lock_owned() else { return Ok(false); };
        if !self.stream.permits(generation) || self.media_boundary_pending() { return Ok(false); }
        // Until the first completed write there is nothing at the receiver to
        // flush. Adopt the fresh grant before reserving that first record.
        if self.first_write.is_some() { state.losses = generation; }
        if state.losses != generation { return Ok(false); }
        self.reservation = Some(state);
        Ok(true)
    }

    pub(crate) fn with_packet_ownership<T>(&self, generation: u64, write: impl FnOnce() -> T) -> Option<T> {
        let owner = self.stream.ownership.borrow();
        if !owner.owned || owner.losses != generation { return None; }
        let result = write();
        drop(owner);
        Some(result)
    }

    pub(crate) fn discard_reserved_packet(&mut self) {
        self.reservation.take();
    }

    pub(crate) async fn packet_written(&mut self, seq: u32, ts: u32) -> io::Result<()> {
        let mut state = self.reservation.take().ok_or_else(|| io::Error::other("unreserved buffered data write"))?;
        state.last_written = Some((seq, ts));
        if let Some(first_write) = self.first_write.take() { let _ = first_write.send(state.losses); }
        if !state.start_requested && self.stream.permits(state.losses) {
            state.start_requested = true;
            let generation = state.losses;
            let id9 = self.stream.mode() == Mode::Id9SetRate;
            let skip_stale_error = self.suppress_player_flush || id9;
            let stream = self.stream.clone();
            // Keep RTSP waits off the shared mixer. Same-generation AUs may prime
            // within the negotiated byte capacity until rate=1 is acknowledged.
            crate::callback_context::spawn(async move {
                let started = Instant::now();
                let result = stream.start(generation, ts).await;
                if *stream.retired.borrow() { return; }
                if let Err(error) = &result {
                    // A late rate=1 rejection from an ID9 grant already taken back
                    // must not prevent the next grant from anchoring its own RTP.
                    let owner = stream.ownership.borrow();
                    let stale = skip_stale_error && (!owner.owned || owner.losses != generation);
                    if !stale && !(id9 && stream.channel.peer_teardown_pending()) {
                        let _ = stream.failure.set(error.to_string());
                    }
                }
                crate::emit_log(&format!(
                    "BUFFERED-AUDIO: type103 rate=1 seq={seq} rtp={ts} sampleRate={} lossGeneration={generation} mode={} playing={} elapsed_ms={} result={result:?}",
                    stream.sample_rate, stream.mode().name(), *stream.playing_generation.lock() == Some(generation) && stream.permits(generation), started.elapsed().as_millis()));
            });
        }
        Ok(())
    }
}

impl Drop for BufferedControl {
    fn drop(&mut self) {
        // Finish any RTSP bytes already in flight before a stream TEARDOWN can
        // acquire buffered_commands. Do not abort a partly written encrypted request.
        self.retire.send_replace(true);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::rtsp::{parse_rtsp_messages, RtspMessage};
    use tokio::{io::{AsyncReadExt, AsyncWriteExt}, net::{TcpListener, TcpStream}, time::timeout};

    const URI: &str = "rtsp://127.0.0.1:7000/";

    async fn pair() -> (BufferedControl, Arc<RtspChannel>, TcpStream) {
        pair_with_player_flush_suppressed(false).await
    }

    async fn pair_with_player_flush_suppressed(suppress_player_flush: bool) -> (BufferedControl, Arc<RtspChannel>, TcpStream) {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (peer, _) = listener.accept().await.unwrap();
        let (read, write) = client.into_split();
        let (channel, _) = RtspChannel::spawn(read, write, None);
        channel.buffered_ownership.publish(true);
        (BufferedControl::new(channel.clone(), URI.into(), None, 48_000, 1024, suppress_player_flush), channel, peer)
    }

    async fn read_message(peer: &mut TcpStream) -> RtspMessage {
        let mut data = vec![];
        timeout(Duration::from_secs(2), async {
            loop {
                let mut bytes = [0; 4096];
                let n = peer.read(&mut bytes).await.unwrap();
                assert_ne!(n, 0);
                data.extend_from_slice(&bytes[..n]);
                if let Some(message) = parse_rtsp_messages(&mut data).unwrap().pop() {
                    return message;
                }
            }
        }).await.expect("expected buffered audio RTSP request")
    }

    async fn request(peer: &mut TcpStream, method: &str) -> (RtspMessage, Value) {
        let message = read_message(peer).await;
        assert_eq!(message.first_line, format!("{method} {URI} RTSP/1.0"));
        assert_eq!(message.headers["content-type"], "application/x-apple-binary-plist");
        let plist = bplist::parse(&message.body).unwrap();
        (message, plist)
    }

    async fn reply(peer: &mut TcpStream, message: &RtspMessage, status: u16, body: Option<Value>) {
        let body = body.map(|value| bplist::encode(&value)).unwrap_or_default();
        let mut text = format!("RTSP/1.0 {status} Reply\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n",
            message.cseq().unwrap(), body.len()).into_bytes();
        text.extend(body);
        peer.write_all(&text).await.unwrap();
    }

    async fn http_reply(peer: &mut TcpStream, message: &RtspMessage, status: u16) {
        let text = format!("HTTP/1.1 {status} Reply\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n", message.cseq().unwrap());
        peer.write_all(text.as_bytes()).await.unwrap();
    }

    fn clock(seconds: i64) -> Value {
        Value::dict(vec![("status", Value::int(0)), ("networkTimeSecs", Value::int(seconds)),
            ("networkTimeFrac", Value::int(i64::MIN)), ("networkTimeTimelineID", Value::int(0)),
            ("networkTimeFlags", Value::int(0))])
    }

    async fn anchor(peer: &mut TcpStream, ts: i64, seconds: i64) {
        let (get, rate) = request(peer, "GETANCHOR").await;
        assert_eq!(rate.get("rate"), Some(&Value::int(1)));
        reply(peer, &get, 200, Some(clock(seconds))).await;
        let (play, body) = request(peer, "SETRATEANCHORTIME").await;
        for (key, expected) in [
            ("rate", 1), ("rtpTime", ts), ("mediaTimeValue", ts), ("mediaTimeScale", 48000),
            ("firstAudibleRTPTime", ts), ("firstAudibleMediaTimeValue", ts),
            ("firstAudibleMediaTimeScale", 48000), ("networkTimeSecs", seconds),
            ("networkTimeFrac", i64::MIN), ("networkTimeTimelineID", 0), ("networkTimeFlags", 0)
        ] {
            assert_eq!(body.get(key), Some(&Value::int(expected)), "{key}");
        }
        reply(peer, &play, 200, None).await;
    }

    #[tokio::test]
    async fn empty_buffer_accepts_first_fresh_au_at_zero_after_rapid_take_and_return() {
        let (mut control, channel, mut peer) = pair().await;
        let old = control.loss_generation();
        channel.buffered_ownership.publish(false);
        channel.buffered_ownership.publish(true);
        let fresh = control.loss_generation();
        assert_ne!(old, fresh);
        assert!(!control.prepare_packet(0, 0, old).await.unwrap());
        // There is no receiver data to flush. Prepare the fresh AU before any
        // background task has had a chance to observe the ownership updates.
        assert!(control.prepare_packet(0, 0, fresh).await.unwrap());
        control.packet_written(0, 0).await.unwrap();
        anchor(&mut peer, 0, 42).await;
    }

    #[tokio::test]
    async fn delayed_title_flush_stops_before_the_already_written_new_record() {
        let (mut control, _, mut peer) = pair().await;
        let grant = control.loss_generation();
        assert!(control.prepare_packet(7, u32::MAX - 31, grant).await.unwrap());
        control.packet_written(7, u32::MAX - 31).await.unwrap();
        anchor(&mut peer, i64::from(u32::MAX - 31), 42).await;
        timeout(Duration::from_secs(1), async {
            while !control.prepare_packet(8, 992, grant).await.unwrap() {
                tokio::task::yield_now().await;
            }
        }).await.unwrap();
        control.packet_written(8, 992).await.unwrap();
        let input = Arc::new(crate::aux_audio::Input::default());
        let at = Instant::now();
        let playback = input.playback_boundary(at).unwrap();
        assert!(control.request_media_boundary(MediaBoundary {
            input, playback, grant, at, through: Some((7, u32::MAX - 31)),
        }));
        // Keep the next AU reserved while the control writer sends FLUSH.
        assert!(control.prepare_packet(9, 2016, grant).await.unwrap());
        let (flush, body) = request(&mut peer, "FLUSHBUFFERED").await;
        assert_eq!(body.get("flushUntilSeq"), Some(&Value::int(7)));
        assert_eq!(body.get("flushUntilTS"), Some(&Value::int(991)));
        control.packet_written(9, 2016).await.unwrap();
        reply(&mut peer, &flush, 200, None).await;
    }

    #[tokio::test]
    async fn playback_boundary_flushes_written_prefix_without_pausing_the_stream() {
        let (mut control, _, mut peer) = pair().await;
        let grant = control.loss_generation();
        assert!(control.prepare_packet(7, u32::MAX - 31, grant).await.unwrap());
        control.packet_written(7, u32::MAX - 31).await.unwrap();
        anchor(&mut peer, i64::from(u32::MAX - 31), 42).await;
        let input = Arc::new(crate::aux_audio::Input::default());
        let at = Instant::now();
        let playback = input.playback_boundary(at).unwrap();
        assert!(control.request_media_boundary(MediaBoundary { input, playback, grant, at, through: None }));
        assert!(!control.prepare_packet(8, 992, grant).await.unwrap());
        let (flush, body) = request(&mut peer, "FLUSHBUFFERED").await;
        assert_eq!(body.get("flushUntilSeq"), Some(&Value::int(7)));
        assert_eq!(body.get("flushUntilTS"), Some(&Value::int(991)));
        reply(&mut peer, &flush, 200, None).await;
        timeout(Duration::from_secs(1), async {
            while !control.prepare_packet(8, 992, grant).await.unwrap() {
                tokio::task::yield_now().await;
            }
        }).await.unwrap();
        control.packet_written(8, 992).await.unwrap();
        assert!(control.playing());
    }

    #[tokio::test]
    async fn superseded_boundary_does_not_write_a_buffered_flush() {
        let (mut control, channel, mut peer) = pair().await;
        let grant = control.loss_generation();
        assert!(control.prepare_packet(5, 100, grant).await.unwrap());
        control.packet_written(5, 100).await.unwrap();
        anchor(&mut peer, 100, 42).await;
        let ordered = channel.buffered_commands.lock().await;
        let input = Arc::new(crate::aux_audio::Input::default());
        let at = Instant::now();
        let playback = input.playback_boundary(at).unwrap();
        assert!(control.request_media_boundary(MediaBoundary { input: input.clone(), playback, grant, at, through: None }));
        input.playback_boundary(at);
        drop(ordered);
        let mut data = [0; 64];
        assert!(timeout(Duration::from_millis(30), peer.read(&mut data)).await.is_err());
        assert!(control.prepare_packet(6, 1124, grant).await.unwrap());
    }

    #[tokio::test]
    async fn queued_boundary_expires_while_command_lock_is_held() {
        let (mut control, channel, mut peer) = pair().await;
        let grant = control.loss_generation();
        assert!(control.prepare_packet(5, 100, grant).await.unwrap());
        control.packet_written(5, 100).await.unwrap();
        anchor(&mut peer, 100, 42).await;
        let ordered = channel.buffered_commands.lock().await;
        let input = Arc::new(crate::aux_audio::Input::default());
        let at = Instant::now();
        let playback = input.playback_boundary(at).unwrap();
        let boundary = MediaBoundary { input, playback, grant, at, through: None };
        let deadline = boundary.deadline();
        assert!(control.request_media_boundary(boundary));
        assert!(!control.prepare_packet(6, 1124, grant).await.unwrap());
        tokio::time::sleep_until(deadline.into()).await;
        assert!(!control.media_boundary_pending());
        assert!(control.prepare_packet(6, 1124, grant).await.unwrap());
        control.discard_reserved_packet();
        drop(ordered);
        let mut data = [0; 64];
        assert!(timeout(Duration::from_millis(30), peer.read(&mut data)).await.is_err());
    }

    #[tokio::test]
    async fn loss_after_first_tcp_write_but_before_completion_still_flushes_it() {
        let (mut control, channel, mut peer) = pair().await;
        let generation = control.loss_generation();
        assert!(control.prepare_packet(7, 0, generation).await.unwrap());
        assert_eq!(control.with_packet_ownership(generation, || 40), Some(40));
        channel.buffered_ownership.publish(false);
        channel.buffered_ownership.publish(true);
        control.packet_written(7, 0).await.unwrap();
        assert!(!control.prepare_packet(8, 1024, control.loss_generation()).await.unwrap());
        let (flush, body) = request(&mut peer, "FLUSHBUFFERED").await;
        assert_eq!(body.get("flushUntilSeq"), Some(&Value::int(7)));
        assert_eq!(body.get("flushUntilTS"), Some(&Value::int(1023)));
        reply(&mut peer, &flush, 200, None).await;
        let (pause, body) = request(&mut peer, "SETRATEANCHORTIME").await;
        assert_eq!(body, rate(0));
        reply(&mut peer, &pause, 200, None).await;
    }

    #[tokio::test]
    async fn rapid_take_and_return_flushes_without_waiting_for_pcm_and_resumes_at_fresh_samples() {
        let (mut control, channel, mut peer) = pair().await;
        let original = control.loss_generation();
        assert!(control.prepare_packet(0x7fffff, u32::MAX-1023, original).await.unwrap());
        let (written, ()) = tokio::join!(control.packet_written(0x7fffff, u32::MAX-1023),
            anchor(&mut peer, i64::from(u32::MAX)-1023, -1));
        written.unwrap();
        channel.buffered_ownership.publish(false);
        channel.buffered_ownership.publish(true);
        let (flush, cut) = request(&mut peer, "FLUSHBUFFERED").await;
        assert_eq!(cut.get("flushUntilSeq"), Some(&Value::int(0x7fffff)));
        assert_eq!(cut.get("flushUntilTS"), Some(&Value::int(u32::MAX.into())));
        reply(&mut peer, &flush, 200, None).await;
        let (pause, rate) = request(&mut peer, "SETRATEANCHORTIME").await;
        assert_eq!(rate, Value::dict(vec![("rate", Value::int(0))]));
        reply(&mut peer, &pause, 200, None).await;
        assert!(!control.prepare_packet(0, 0, original).await.unwrap());
        let fresh = control.loss_generation();
        timeout(Duration::from_secs(1), async {
            while !control.prepare_packet(0, 0, fresh).await.unwrap() { tokio::task::yield_now().await; }
        }).await.unwrap();
        let (written, ()) = tokio::join!(control.packet_written(0, 0), anchor(&mut peer, 0, 42));
        written.unwrap();
    }

    #[tokio::test]
    async fn malformed_clock_or_application_error_never_starts_playback() {
        for (reply_body, status) in [(Value::dict(vec![]), 200), (clock(1), 501),
            (Value::dict(vec![("status", Value::int(-6718))]), 200),
            (Value::dict(vec![("status", Value::str("invalid"))]), 200)] {
            let (control, _, mut peer) = pair().await;
            let (result, ()) = tokio::join!(control.probe_anchor_for_profile(false, false), async {
                let (get, _) = request(&mut peer, "GETANCHOR").await;
                reply(&mut peer, &get, status, Some(reply_body)).await;
            });
            assert!(result.is_err());
        }
    }
    async fn probe(control: &BufferedControl, peer: &mut TcpStream, allow: bool, code: u16, body: Option<Value>) -> io::Result<()> {
        let (result, ()) = tokio::join!(control.probe_anchor_for_profile(allow, false), async {
            let (get, _) = request(peer, "GETANCHOR").await;
            reply(peer, &get, code, body).await;
        });
        result
    }

    fn mapping(value: i64, scale: i64) -> Value {
        Value::dict(vec![("networkTimeSecs", Value::int(-1)), ("networkTimeFrac", Value::int(i64::MIN)),
            ("networkTimeTimelineID", Value::int(0)), ("networkTimeFlags", Value::int(0)),
            ("mediaTimeValue", Value::int(value)), ("mediaTimeScale", Value::int(scale))])
    }

    async fn next_setrate(peer: &mut TcpStream, ts: u32) -> RtspMessage {
        let (msg, fields) = request(peer, "SETRATE").await;
        assert_eq!(fields.as_dict().unwrap().len(), 3);
        for (key, val) in [("rate", 1), ("mediaTimeValue", ts), ("mediaTimeScale", 48000)] {
            assert_eq!(fields.get(key), Some(&Value::int(val.into())));
        }
        msg
    }

    async fn until(mut predicate: impl FnMut() -> bool) {
        timeout(Duration::from_secs(1), async {
            while !predicate() { tokio::task::yield_now().await; }
        }).await.unwrap();
    }

    #[tokio::test]
    async fn only_opted_in_preflight_rtsp_501_selects_setrate() {
        for (code, body) in [(500, None), (200, None), (200, Some(rate(501))),
            (200, Some(Value::dict(vec![("status", Value::int(501))])))] {
            let (control, _, mut peer) = pair().await;
            assert!(probe(&control, &mut peer, true, code, body).await.is_err());
            assert_eq!(control.control_mode(), "GETANCHOR");
        }
        for status in [200, 501] {
            let (control, _, mut peer) = pair().await;
            let (result, ()) = tokio::join!(control.probe_anchor_for_profile(true, true), async {
                let (get, _) = request(&mut peer, "GETANCHOR").await;
                http_reply(&mut peer, &get, status).await;
            });
            assert!(result.unwrap_err().to_string().contains("non-RTSP"));
            assert_eq!(control.control_mode(), "GETANCHOR");
        }
        let (mut control, _, mut peer) = pair().await;
        probe(&control, &mut peer, true, 200, Some(clock(12))).await.unwrap();
        assert!(control.prepare_packet(1, 10, control.loss_generation()).await.unwrap());
        control.packet_written(1, 10).await.unwrap();
        let (get, _) = request(&mut peer, "GETANCHOR").await;
        reply(&mut peer, &get, 501, None).await;
        until(|| control.failed()).await;
        assert!(!control.playing());
        assert_eq!(control.control_mode(), "GETANCHOR");
    }

    #[tokio::test]
    async fn empty_getanchor_on_a_desktop_receiver_starts_from_setrateanchortime() {
        let (mut control, _, mut peer) = pair().await;
        let (result, ()) = tokio::join!(control.probe_anchor_for_profile(true, true), async {
            let (get, body) = request(&mut peer, "GETANCHOR").await;
            assert_eq!(body.get("rate"), Some(&Value::int(1)));
            reply(&mut peer, &get, 200, None).await;
        });
        result.unwrap();
        assert_eq!(control.control_mode(), "DEFERRED_ANCHOR");
        let generation = control.loss_generation();
        assert!(control.prepare_packet(3, 2048, generation).await.unwrap());
        control.packet_written(3, 2048).await.unwrap();
        let (play, body) = request(&mut peer, "SETRATEANCHORTIME").await;
        assert_eq!(body.get("rtpTime"), Some(&Value::int(2048)));
        assert_eq!(body.get("rate"), Some(&Value::int(1)));
        assert!(body.get("networkTimeSecs").is_none());
        reply(&mut peer, &play, 200, None).await;
        until(|| control.playing()).await;
    }

    #[tokio::test]
    async fn http_200_does_not_acknowledge_deferred_playback() {
        let (mut control, _, mut peer) = pair().await;
        let (result, ()) = tokio::join!(control.probe_anchor_for_profile(false, true), async {
            let (get, _) = request(&mut peer, "GETANCHOR").await;
            reply(&mut peer, &get, 200, None).await;
        });
        result.unwrap();
        assert!(control.prepare_packet(3, 2048, control.loss_generation()).await.unwrap());
        control.packet_written(3, 2048).await.unwrap();
        let (play, _) = request(&mut peer, "SETRATEANCHORTIME").await;
        http_reply(&mut peer, &play, 200).await;
        until(|| control.failed()).await;
        assert!(!control.playing());
    }

    #[tokio::test]
    async fn id9_skips_player_flush_and_reanchors_on_ownership_return() {
        let (mut control, channel, mut peer) = pair_with_player_flush_suppressed(true).await;
        probe(&control, &mut peer, true, 501, None).await.unwrap();
        assert_eq!(control.control_mode(), "ID9_SETRATE");
        let generation = control.loss_generation();
        let ts = u32::MAX - 2047;
        assert!(control.prepare_packet(7, ts, generation).await.unwrap());
        let mut byte = [0; 1];
        assert!(timeout(Duration::from_millis(30), peer.peek(&mut byte)).await.is_err());
        control.packet_written(7, ts).await.unwrap();
        let play = next_setrate(&mut peer, ts).await;
        assert!(!control.playing());
        reply(&mut peer, &play, 200, Some(mapping(i64::from(ts) * 2, 96000))).await;
        until(|| control.playing()).await;
        let input = Arc::new(crate::aux_audio::Input::default());
        let at = Instant::now();
        let playback = input.playback_boundary(at).unwrap();
        assert!(!control.request_media_boundary(MediaBoundary { input, playback, grant: generation, at, through: None }));
        assert!(!control.media_boundary_pending());
        assert!(timeout(Duration::from_millis(30), peer.peek(&mut byte)).await.is_err());
        assert!(control.prepare_packet(8, ts + 1024, generation).await.unwrap());
        control.packet_written(8, ts + 1024).await.unwrap();
        assert!(control.playing());
        channel.buffered_ownership.publish(false);
        let (flush, body) = request(&mut peer, "FLUSHBUFFERED").await;
        assert_eq!(body.get("flushUntilSeq"), Some(&Value::int(8)));
        assert_eq!(body.get("flushUntilTS"), Some(&Value::int(u32::MAX.into())));
        reply(&mut peer, &flush, 200, None).await;
        let (pause, body) = request(&mut peer, "SETRATE").await;
        assert_eq!(body, rate(0));
        reply(&mut peer, &pause, 200, None).await;
        channel.buffered_ownership.publish(true);
        assert!(!control.playing());
        let fresh = control.loss_generation();
        assert_ne!(generation, fresh);
        timeout(Duration::from_secs(1), async {
            while !control.prepare_packet(9, 0, fresh).await.unwrap() { tokio::task::yield_now().await; }
        }).await.unwrap();
        control.packet_written(9, 0).await.unwrap();
        let play = next_setrate(&mut peer, 0).await;
        reply(&mut peer, &play, 200, Some(mapping(0, 48000))).await;
        until(|| control.playing()).await;
    }

    #[tokio::test]
    async fn id9_queued_start_loses_ownership_before_the_first_byte() {
        let (mut control, channel, mut peer) = pair_with_player_flush_suppressed(true).await;
        probe(&control, &mut peer, true, 501, None).await.unwrap();
        let held = channel.hold_writer_for_test().await;
        let before = channel.last_cseq_for_test();
        assert!(control.prepare_packet(7, 0, control.loss_generation()).await.unwrap());
        control.packet_written(7, 0).await.unwrap();
        until(|| channel.last_cseq_for_test() != before).await;
        channel.buffered_ownership.publish(false);
        channel.buffered_ownership.publish(true);
        drop(held);
        let (flush, body) = request(&mut peer, "FLUSHBUFFERED").await;
        assert_eq!(body.get("flushUntilSeq"), Some(&Value::int(7)));
        let fresh = control.loss_generation();
        assert!(!control.prepare_packet(8, 1024, fresh).await.unwrap());
        assert!(timeout(Duration::from_millis(30), peer.peek(&mut [0])).await.is_err());
        reply(&mut peer, &flush, 200, None).await;
        let (pause, body) = request(&mut peer, "SETRATE").await;
        assert_eq!(body, rate(0));
        assert!(!control.prepare_packet(8, 1024, fresh).await.unwrap());
        reply(&mut peer, &pause, 200, None).await;
        until(|| control.state.try_lock().is_ok()).await;
        assert!(control.prepare_packet(8, 1024, fresh).await.unwrap());
        control.packet_written(8, 1024).await.unwrap();
        let play = next_setrate(&mut peer, 1024).await;
        reply(&mut peer, &play, 200, Some(mapping(1024, 48000))).await;
        until(|| control.playing()).await;
    }

    #[tokio::test]
    async fn id9_retired_stream_never_writes_queued_flush_or_pause() {
        for during_pause in [false, true] {
            let (mut control, channel, mut peer) = pair_with_player_flush_suppressed(true).await;
            probe(&control, &mut peer, true, 501, None).await.unwrap();
            assert!(control.prepare_packet(7, 0, control.loss_generation()).await.unwrap());
            control.packet_written(7, 0).await.unwrap();
            let play = next_setrate(&mut peer, 0).await;
            reply(&mut peer, &play, 200, Some(mapping(0, 48000))).await;
            until(|| control.playing()).await;
            let flush = if during_pause {
                channel.buffered_ownership.publish(false);
                Some(request(&mut peer, "FLUSHBUFFERED").await.0)
            } else { None };
            let held = channel.hold_writer_for_test().await;
            let before = channel.last_cseq_for_test();
            if let Some(flush) = flush { reply(&mut peer, &flush, 200, None).await; }
            else { channel.buffered_ownership.publish(false); }
            until(|| channel.last_cseq_for_test() != before).await;
            drop(control);
            drop(held);
            until(|| channel.buffered_commands.try_lock().is_ok()).await;
            assert!(timeout(Duration::from_millis(30), peer.peek(&mut [0])).await.is_err());
        }
    }

    #[tokio::test]
    async fn id9_late_start_rejection_cannot_poison_the_next_grant() {
        let (mut control, channel, mut peer) = pair_with_player_flush_suppressed(true).await;
        probe(&control, &mut peer, true, 501, None).await.unwrap();
        let old = control.loss_generation();
        assert!(control.prepare_packet(7, 0, old).await.unwrap());
        control.packet_written(7, 0).await.unwrap();
        let old_start = next_setrate(&mut peer, 0).await;

        channel.buffered_ownership.publish(false);
        channel.buffered_ownership.publish(true);
        let fresh = control.loss_generation();
        assert_ne!(old, fresh);
        reply(&mut peer, &old_start, 501, None).await;
        let (flush, cutoff) = request(&mut peer, "FLUSHBUFFERED").await;
        assert_eq!(cutoff.get("flushUntilTS"), Some(&Value::int(1023)));
        reply(&mut peer, &flush, 200, None).await;
        let (pause, body) = request(&mut peer, "SETRATE").await;
        assert_eq!(body, rate(0));
        reply(&mut peer, &pause, 200, None).await;

        timeout(Duration::from_secs(1), async {
            while !control.prepare_packet(8, 1024, fresh).await.unwrap() { tokio::task::yield_now().await; }
        }).await.unwrap();
        control.packet_written(8, 1024).await.unwrap();
        let fresh_start = next_setrate(&mut peer, 1024).await;
        assert!(!control.playing());
        reply(&mut peer, &fresh_start, 200, Some(mapping(1024, 48000))).await;
        until(|| control.playing()).await;
        assert!(!control.failed());
    }

    #[tokio::test]
    async fn setrate_rejection_or_invalid_mapping_latches_runtime_failure() {
        let with_field = |key, field| {
            let Value::Dict(mut fields) = mapping(110, 48000) else { unreachable!() };
            fields.retain(|(name, _)| name.as_str() != Some(key));
            fields.push((Value::str(key), field));
            Value::Dict(fields)
        };
        for (code, body) in [(501, None), (200, None), (200, Some(clock(1))),
            (200, Some(mapping(111, 48000))), (200, Some(mapping(110, 0))),
            (200, Some(with_field("rtpTime", Value::int(109)))),
            (200, Some(with_field("networkTimeFrac", Value::str("0")))),
            (200, Some(with_field("status", Value::int(501)))),
            (200, Some(Value::dict(vec![("mediaTimeValue", Value::int(110)), ("mediaTimeScale", Value::int(48000))])))] {
            let (mut control, _, mut peer) = pair_with_player_flush_suppressed(true).await;
            probe(&control, &mut peer, true, 501, None).await.unwrap();
            let generation = control.loss_generation();
            assert!(control.prepare_packet(8, 110, generation).await.unwrap());
            control.packet_written(8, 110).await.unwrap();
            let play = next_setrate(&mut peer, 110).await;
            reply(&mut peer, &play, code, body).await;
            until(|| control.failed()).await;
            assert!(!control.playing());
            assert!(control.prepare_packet(9, 1134, generation).await.is_err());
        }
    }

    #[tokio::test]
    async fn take_while_waiting_for_receiver_clock_discards_the_inflight_au() {
        let (mut control, channel, mut peer) = pair().await;
        assert!(control.prepare_packet(788, 4321, control.loss_generation()).await.unwrap());
        let (result, ()) = tokio::join!(control.packet_written(788, 4321), async {
            let (get, _) = request(&mut peer, "GETANCHOR").await;
            channel.buffered_ownership.publish(false);
            reply(&mut peer, &get, 200, Some(clock(16))).await;
            let (flush, cut) = request(&mut peer, "FLUSHBUFFERED").await;
            assert_eq!(cut.get("flushUntilSeq"), Some(&Value::int(788)));
            assert_eq!(cut.get("flushUntilTS"), Some(&Value::int(5344)));
            reply(&mut peer, &flush, 200, None).await;
            let (pause, body) = request(&mut peer, "SETRATEANCHORTIME").await;
            assert_eq!(body.get("rate"), Some(&Value::int(0)));
            reply(&mut peer, &pause, 200, None).await;
        });
        result.unwrap();
        assert!(!control.prepare_packet(789, 5345, control.loss_generation()).await.unwrap());
    }

    #[tokio::test]
    async fn rejected_flush_still_pauses_and_latches_failure_without_pcm() {
        let (mut control, channel, mut peer) = pair().await;
        assert!(control.prepare_packet(7, 9, control.loss_generation()).await.unwrap());
        let (written, ()) = tokio::join!(control.packet_written(7, 9), anchor(&mut peer, 9, 11));
        written.unwrap();
        channel.buffered_ownership.publish(false);
        let (flush, _) = request(&mut peer, "FLUSHBUFFERED").await;
        reply(&mut peer, &flush, 400, None).await;
        let (pause, body) = request(&mut peer, "SETRATEANCHORTIME").await;
        assert_eq!(body.get("rate"), Some(&Value::int(0)));
        reply(&mut peer, &pause, 200, None).await;
        timeout(Duration::from_secs(1), async {
            while !control.failed() { tokio::task::yield_now().await; }
        }).await.unwrap();
        channel.buffered_ownership.publish(true);
        assert!(control.prepare_packet(8, 1033, control.loss_generation()).await.is_err());
    }

    #[tokio::test]
    async fn retiring_during_flush_never_sends_a_pause_after_teardown() {
        let (mut control, channel, mut peer) = pair().await;
        assert!(control.prepare_packet(7, 9, control.loss_generation()).await.unwrap());
        let (written, ()) = tokio::join!(control.packet_written(7, 9), anchor(&mut peer, 9, 11));
        written.unwrap();
        channel.buffered_ownership.publish(false);
        let (flush, _) = request(&mut peer, "FLUSHBUFFERED").await;
        drop(control);
        reply(&mut peer, &flush, 200, None).await;
        let _ordered = channel.buffered_commands.lock().await;
        let (result, ()) = tokio::join!(
            channel.request("TEARDOWN", URI, &[], "application/x-apple-binary-plist", &[], Duration::from_secs(1)),
            async {
                let msg = read_message(&mut peer).await;
                assert_eq!(msg.first_line, format!("TEARDOWN {URI} RTSP/1.0"));
                reply(&mut peer, &msg, 200, None).await;
            });
        assert_eq!(result.unwrap().status(), 200);
    }
    #[tokio::test]
    async fn stalled_control_allows_same_generation_priming_but_blocks_writes_during_flush() {
        let (mut control, channel, mut peer) = pair().await;
        let generation = control.loss_generation();
        assert!(control.prepare_packet(1, 1024, generation).await.unwrap());
        timeout(Duration::from_millis(50), control.packet_written(1, 1024))
            .await.expect("audio pump must continue during RTSP").unwrap();
        let (get, _) = request(&mut peer, "GETANCHOR").await;
        assert!(!control.playing());
        assert!(timeout(Duration::from_millis(50), control.prepare_packet(2, 2048, generation))
            .await.expect("control backlog must not stall navigation").unwrap());
        control.packet_written(2, 2048).await.unwrap();
        reply(&mut peer, &get, 200, Some(clock(5))).await;
        let (play, _) = request(&mut peer, "SETRATEANCHORTIME").await;
        reply(&mut peer, &play, 200, None).await;
        channel.buffered_ownership.publish(false);
        let (flush, cut) = request(&mut peer, "FLUSHBUFFERED").await;
        assert_eq!(cut.get("flushUntilSeq"), Some(&Value::int(2)));
        assert_eq!(cut.get("flushUntilTS"), Some(&Value::int(3071)));
        channel.buffered_ownership.publish(true);
        let fresh = control.loss_generation();
        assert!(!timeout(Duration::from_millis(50), control.prepare_packet(2, 2048, fresh))
            .await.expect("ownership cleanup must not stall navigation").unwrap());
        reply(&mut peer, &flush, 200, None).await;
        let (pause, _) = request(&mut peer, "SETRATEANCHORTIME").await;
        reply(&mut peer, &pause, 200, None).await;
    }
}
