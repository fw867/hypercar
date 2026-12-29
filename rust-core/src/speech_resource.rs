//! ACK-committed temporary speech ownership; navigation only updates its app state.
use std::sync::{Arc,atomic::AtomicBool};
use std::time::Duration;
#[cfg(test)]
use std::sync::atomic::Ordering;
use parking_lot::Mutex;
use crate::{bplist,modes::{AuxTransition,CallAudioTransition,Modes},rtsp::RtspChannel};
pub use crate::modes::{SpeechLease,NavigationLease};
pub(crate) use crate::modes::CallAudioLease;
use crate::aux_audio::NavigationOutput;
use crate::call_audio::CallTrace;

pub(crate) struct NavigationAudio {
    pub profile: &'static str,
    pub input: Arc<crate::aux_audio::Input>,
    pub self_capture: bool,
    pub independent_output: bool,
    pub pipeline: Arc<Mutex<crate::pipeline::Pipeline>>,
}

impl NavigationAudio {
    // BMW A/B test: retain the HUD route and both audio streams without claiming appStateID 3.
    fn skip_route_claim(&self) -> bool {
        self.profile == "bmw_id85" && self.independent_output && self.input.uses_bmw_receiver_mixer()
    }

    fn output(&self, modes: &Modes) -> NavigationOutput {
        self.with_output(modes, |output| output)
    }
    fn with_output<T>(&self, modes: &Modes, use_output: impl FnOnce(NavigationOutput) -> T) -> T {
        let capture_split = if self.self_capture {
            let bridge = crate::TRANSCODER_BRIDGE.read().clone();
            match bridge.and_then(|bridge| crate::with_env(|env| {
                env.call_method(bridge.as_obj(), "projectedNavigationCapturePath", "()I", &[])?.i()
            })) {
                Some(1) => Some(false),
                Some(2) => Some(true),
                _ => return use_output(NavigationOutput::Pending),
            }
        } else { None };
        self.input.with_navigation_output(capture_split, self.independent_output, modes, use_output)
    }
    fn log(&self, rtsp: u64, route: u64, output: NavigationOutput, owner_phone: bool) {
        let declaration = match output {
            _ if self.skip_route_claim() => "bmw_test_no_route_claim",
            NavigationOutput::Mixed => "skipped_single_mix",
            NavigationOutput::Pending => "waiting_for_audio_path",
            NavigationOutput::Independent => "independent_full_modes",
        };
        let (stream, codec, ready, sent, signal) = {
            let pipeline = self.pipeline.lock();
            (pipeline.main_audio_stream_type, pipeline.audio_codec.clone(), pipeline.audio_ready,
                pipeline.audio_packets_written, pipeline.audio_signal_packets)
        };
        let mono_ns = crate::timing::monotonic_nanos();
        crate::emit_log(&format!("NAVIGATION-RESOURCE: RTSP#{rtsp} profile={} route={route} appStateID=3 declaration={declaration} mono_ns={mono_ns}", self.profile));
        crate::emit_log(&format!("AUDIO-SOURCE: RTSP#{rtsp} route={route} navigation_output={output:?} main_type={stream:?} codec={codec} sender_ready={ready} owner_phone={owner_phone} rtp_packets={sent} signal_packets={signal} receiver_audio=unknown mono_ns={mono_ns}"));
    }
}

pub(crate) fn projected_route_generation() -> Option<Option<u64>> {
    let bridge = crate::TRANSCODER_BRIDGE.read().clone()?;
    let generation = crate::with_env(|env| {
        env.call_method(bridge.as_obj(), "projectedNavigationRouteGeneration", "()J", &[])?.j()
    })?;
    let generation = u64::try_from(generation).ok()?;
    Some((generation != 0).then_some(generation))
}

pub(crate) fn with_projected_route_write(generation: Option<u64>, write: &mut dyn FnMut() -> std::io::Result<usize>)
    -> Option<std::io::Result<usize>>
{
    let generation = i64::try_from(generation.unwrap_or(0)).ok()?;
    crate::with_navigation_source_write(|bridge| crate::with_env(|env| {
        env.call_method(bridge.as_obj(), "acquireProjectedNavigationRouteWrite", "(J)J", &[generation.into()])?.j()
    }), write)
}

enum CallAck { Accepted, Rejected, Withdrawn, Unconfirmed }

pub struct SpeechResource {
    pub control:Arc<RtspChannel>,
    pub modes:Arc<Mutex<Modes>>,
    pub owned:Arc<AtomicBool>,
    serial:Arc<tokio::sync::Mutex<()>>,
}
impl SpeechResource {
    pub fn new(control:Arc<RtspChannel>,modes:Arc<Mutex<Modes>>,owned:Arc<AtomicBool>)->Self {
        control.bind_modes(modes.clone());
        Self{control,modes,owned,serial:Arc::new(tokio::sync::Mutex::new(()))}
    }
    pub fn serial(&self)->Arc<tokio::sync::Mutex<()>> {self.serial.clone()}
    pub fn speech_valid(&self,lease:&SpeechLease)->bool {lease.valid(&self.modes.lock())}
    #[cfg(test)]
    fn navigation_valid(&self,lease:&NavigationLease)->bool {lease.valid(&self.modes.lock())}
    pub(crate) async fn borrow_for_call(&self, attempted: &mut Option<(u64, u64, u64)>, trace: CallTrace,
        offer_is_live: impl FnOnce() -> bool) -> Option<CallAudioLease> {
        let _serial = self.serial.lock().await;
        if !offer_is_live() { return None; }
        let (proposal, lease) = {
            let modes = self.modes.lock();
            let epochs = modes.call_borrow_epochs();
            if *attempted == Some(epochs) { return None; }
            let proposal = modes.call_audio_begin()?;
            *attempted = Some(epochs);
            proposal
        };
        let reconcile = match self.call_declaration(&proposal.declaration(), "borrow_for_call", 1, trace,
            |modes| proposal.is_current(modes)).await {
            CallAck::Accepted => {
                if self.commit_call_audio(&proposal) { return Some(lease); }
                true
            }
            CallAck::Rejected | CallAck::Withdrawn => false,
            CallAck::Unconfirmed => true,
        };
        if reconcile && !self.reconcile_call_modes(trace).await {
            crate::emit_log("CALL-AUDIO: pending borrow state could not be reconciled; close session");
            self.control.close();
        }
        None
    }

    pub(crate) async fn return_call_borrow(&self, lease: &CallAudioLease, trace: CallTrace) -> bool {
        let _serial = self.serial.lock().await;
        let proposal = self.modes.lock().call_audio_end(lease);
        let Some(proposal) = proposal else {
            trace.log(format_args!("phase=return_call_borrow outcome=lease_no_longer_current"));
            return true;
        };
        if !matches!(self.call_declaration(&proposal.declaration(), "return_call_borrow", 0, trace,
            |modes| proposal.is_current(modes)).await, CallAck::Accepted) {
            return false;
        }
        let committed = self.commit_call_audio(&proposal);
        trace.log(format_args!("phase=return_call_borrow committed={committed}"));
        committed
    }

    fn commit_call_audio(&self, proposal: &CallAudioTransition) -> bool {
        let mut modes = self.modes.lock();
        if !modes.commit_call_audio(proposal) { return false; }
        self.control.buffered_ownership.publish_with_gate(&self.owned, modes.audio_can_send());
        true
    }

    pub(crate) fn enable_call_audio(&self, lease: &CallAudioLease) -> bool {
        let mut modes = self.modes.lock();
        if !modes.enable_call_audio(lease) { return false; }
        self.control.buffered_ownership.publish_with_gate(&self.owned, modes.audio_can_send());
        true
    }

    async fn call_declaration(&self, body: &[u8], phase: &str, entity: i64, trace: CallTrace,
        is_current: impl Fn(&Modes) -> bool + Sync) -> CallAck {
        trace.log(format_args!("phase={phase} request phoneEntity={entity}"));
        let reply = self.control.request_call_modes(body, &is_current).await;
        let ack = match &reply {
            Ok(reply) if response_accepted(reply.status(), &reply.body) => (CallAck::Accepted, "accepted"),
            Ok(reply) if response_rejected(reply.status(), &reply.body) => (CallAck::Rejected, "rejected"),
            Err(crate::rtsp::RequestError::Withdrawn) => (CallAck::Withdrawn, "withdrawn_before_write"),
            _ => (CallAck::Unconfirmed, "unconfirmed"),
        };
        match &reply {
            Ok(reply) => {
                let business = bplist::parse_rtsp(&reply.body).ok().and_then(|value| value.get("status").and_then(bplist::Value::as_int));
                trace.log(format_args!("phase={phase} phoneEntity={entity} cseq={:?} rtspStatus={} businessStatus={business:?} bodyBytes={} ack={}",
                    reply.cseq(), reply.status(), reply.body.len(), ack.1));
            }
            Err(_) => trace.log(format_args!("phase={phase} phoneEntity={entity} ack={}", ack.1)),
        }
        ack.0
    }

    async fn reconcile_call_modes(&self, trace: CallTrace) -> bool {
        for _ in 0..2 {
            let (epochs, entity, body) = {
                let modes = self.modes.lock();
                (modes.call_audio_epochs(), modes.phone_entity(), modes.declaration())
            };
            match self.call_declaration(&body, "reconcile_phone", entity, trace,
                |modes| modes.call_audio_epochs() == epochs).await {
                CallAck::Accepted if self.modes.lock().call_audio_epochs() == epochs => return true,
                CallAck::Accepted | CallAck::Withdrawn => continue,
                CallAck::Rejected | CallAck::Unconfirmed => return false,
            }
        }
        false
    }

    pub(crate) async fn set_phone_call(&self, active: bool, trace: CallTrace) -> bool {
        let _serial = self.serial.lock().await;
        let phase = if active { "phone_set" } else { "phone_clear" };
        let (epochs, entity, body) = {
            let modes = self.modes.lock();
            let current = modes.phone_entity();
            if active && current == 1 { return true; }
            if active && current == 2 { return false; }
            if active && !modes.audio_owned() { return false; }
            // An in-flight phone-owned declaration may have reached the receiver
            // while a receiver-owned call replaced it locally. Reassert that call's
            // entity to clear the phone's claim without ending the receiver's call.
            let entity = if !active && current == 2 { 2 } else { i64::from(active) };
            let mut proposed = modes.clone();
            proposed.set_phone_entity(entity);
            (modes.call_audio_epochs(), entity, proposed.declaration())
        };
        if !matches!(self.call_declaration(&body, phase, entity, trace,
            |modes| modes.call_audio_epochs() == epochs).await, CallAck::Accepted) { return false; }
        let committed = {
            let mut modes = self.modes.lock();
            let current = modes.call_audio_epochs() == epochs;
            if current { modes.set_phone_entity(entity); }
            current
        };
        trace.log(format_args!("phase={phase} phoneEntity={entity} phoneEpoch={} audioEpoch={} committed={committed}", epochs.0, epochs.1));
        committed
    }
    #[cfg(test)]
    async fn begin_speech(&self, user: bool) -> Option<SpeechLease> {
        self.begin_speech_if(user, || true).await
    }
    pub(crate) async fn begin_speech_if(&self, user_initiated: bool, current: impl Fn() -> bool + Sync) -> Option<SpeechLease> {
        let _serial=self.serial.lock().await;
        let (proposal,lease)=self.modes.lock().speech_begin(user_initiated)?;
        if self.publish(proposal, current).await {Some(lease)} else {None}
    }
    pub(crate) async fn begin_recognition(&self, current: impl Fn() -> bool + Sync)->Option<SpeechLease> {
        let _serial=self.serial.lock().await;
        let (proposal,lease)=self.modes.lock().recognition_begin()?;
        if self.publish(proposal, current).await {Some(lease)} else {None}
    }
    pub async fn end_speech(&self,lease:SpeechLease)->bool {
        let _serial=self.serial.lock().await;
        let proposal=self.modes.lock().speech_end(&lease);
        match proposal {
            Some(proposal)=>self.publish(proposal, || true).await || self.modes.lock().speech_end(&lease).is_none(),
            None=>true,
        }
    }
    #[cfg(test)]
    async fn begin_navigation(&self)->Option<NavigationLease> {
        let (proposal,lease)=self.modes.lock().navigation_begin()?;
        if self.publish_test_navigation(proposal).await {Some(lease)} else {None}
    }
    #[cfg(test)]
    async fn end_navigation(&self,lease:NavigationLease)->bool {
        let proposal=self.modes.lock().navigation_end(&lease);
        match proposal {
            Some(proposal)=>self.publish_test_navigation(proposal).await || self.modes.lock().navigation_end(&lease).is_none(),
            None=>true,
        }
    }
    #[cfg(test)]
    async fn publish_test_navigation(&self, proposal: AuxTransition) -> bool {
        self.control.command_while(&proposal.declaration(), Duration::from_secs(3),
            &|write| self.modes.lock().navigation_write_current(&proposal).then(write), std::future::pending()).await
            .is_ok_and(|reply| response_accepted(reply.status(), &reply.body))
            && self.modes.lock().commit_aux(&proposal)
    }

    pub(crate) async fn follow_navigation_route(&self, shutdown: Arc<crate::shutdown::EngineShutdown>,
        route_generation: impl Fn() -> Option<Option<u64>> + Sync,
        with_route_write: impl Fn(Option<u64>, &mut dyn FnMut() -> std::io::Result<usize>) -> Option<std::io::Result<usize>> + Sync,
        navigation_audio: Option<NavigationAudio>) {
        const POLL: Duration = Duration::from_millis(250);
        const RETRY: Duration = Duration::from_secs(1);
        let mut tick = tokio::time::interval_at(tokio::time::Instant::now() + POLL, POLL);
        tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
        let mut lease: Option<NavigationLease> = None;
        let mut observed = None;
        let mut logged_output = None;
        let mut attempts = 0;
        let mut retry_at = tokio::time::Instant::now();
        loop {
            tokio::select! {
                biased;
                _ = shutdown.wait() => return,
                _ = self.control.wait_for_session_end() => return,
                _ = tick.tick() => (),
            }
            if !self.control.session_is_live() { return; }
            let Some(source_route) = route_generation() else { continue; };
            let (receiver_epoch, audio_output) = {
                let modes = self.modes.lock();
                (modes.navigation_receiver_epoch(),
                    source_route.and_then(|route| navigation_audio.as_ref().map(|audio| (route, audio.output(&modes)))))
            };
            if let Some(audio) = &navigation_audio {
                self.control.set_unclaimed_hud_route(source_route, receiver_epoch);
                if audio_output != logged_output {
                    logged_output = audio_output;
                    if let Some((route, output)) = audio_output {
                        let owner_phone = self.modes.lock().audio_can_send();
                        audio.log(self.control.trace_id(), route, output, owner_phone);
                    }
                }
                if audio.skip_route_claim() { continue; }
                if audio_output.is_some_and(|(_, output)| output == NavigationOutput::Pending) { continue; }
            }
            let generation = source_route.filter(|_| !audio_output.is_some_and(|(_, output)| output == NavigationOutput::Mixed));
            let active = generation.is_some();
            if observed != Some((generation, receiver_epoch)) {
                observed = Some((generation, receiver_epoch));
                attempts = 0;
                retry_at = tokio::time::Instant::now();
            }
            if attempts >= 3 || tokio::time::Instant::now() < retry_at { continue; }
            let proposal = {
                let modes = self.modes.lock();
                if lease.as_ref().is_some_and(|owned| !owned.valid(&modes)) { lease = None; }
                if let Some(route) = generation {
                    match lease.as_ref() {
                        Some(owned) if !self.control.carry_navigation_confirmation(route, &modes) =>
                            modes.navigation_reassert(owned),
                        None => modes.navigation_begin(),
                        Some(_) => None,
                    }.map(|(proposal, owned)| (proposal, Some(owned)))
                } else {
                    lease.as_ref().map_or_else(
                        || modes.reconcile_unconfirmed_navigation(receiver_epoch),
                        |owned| modes.navigation_end(owned),
                    ).map(|proposal| (proposal, None))
                }
            };
            let Some((proposal, new_lease)) = proposal else { continue; };
            let previous_wire_state = Mutex::new(None);
            let expected_output = if active { NavigationOutput::Independent } else { NavigationOutput::Mixed };
            let audio_path_current = || source_route.is_none() || navigation_audio.as_ref().is_none_or(|audio| {
                let output = audio.output(&self.modes.lock());
                // A quiet tail may retire type 101 before the route ACK. Pending
                // cannot start a claim, but it does not revoke an on-wire claim.
                output == expected_output || (active && output == NavigationOutput::Pending
                    && previous_wire_state.lock().is_some())
            });
            let check = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
                // Speech, calls and main media may have already proposed new ownership.
                // Yield to them and rebuild next tick. Never hold serial across a navigation ACK.
                let _serial = self.serial.try_lock().ok()?;
                // Match the cluster sender's modes -> shutdown -> RTSP lock order.
                let mut modes = self.modes.lock();
                if !modes.navigation_write_current(&proposal) { return None; }
                let mut changed = false;
                let result = shutdown.while_running(|| self.control.while_session_live(|| {
                    self.control.without_pending_mode_change(|| with_route_write(source_route, &mut || {
                        let Some(audio) = navigation_audio.as_ref().filter(|_| source_route.is_some()) else { return write(); };
                        audio.with_output(&modes, |output| {
                            if output != expected_output {
                                changed = true;
                                return Err(std::io::ErrorKind::WouldBlock.into());
                            }
                            write()
                        })
                    })).flatten()
                }).flatten()).flatten();
                if changed { return None; }
                if matches!(result.as_ref(), Some(Ok(written)) if *written != 0) {
                    *previous_wire_state.lock() = Some(modes.publish_navigation(&proposal));
                }
                result
            };
            let cancel = async {
                loop {
                    tokio::select! {
                        biased;
                        _ = shutdown.wait() => break,
                        _ = self.control.wait_for_session_end() => break,
                        _ = tick.tick() => {
                            if route_generation().is_some_and(|latest| latest != source_route) || !audio_path_current() ||
                                self.modes.lock().navigation_receiver_epoch() != receiver_epoch { break; }
                        }
                    }
                }
            };
            // A partial modesChanged can reset omitted main audio fields to the receiver (MGU22).
            let result = self.control.command_while(&proposal.declaration(), Duration::from_secs(3), &check, cancel).await;
            if previous_wire_state.lock().is_some() {
                let (owner, permanent) = proposal.main_audio_owners();
                crate::emit_log(&format!("NAVIGATION-RESOURCE: RTSP#{} full_modes active={active} mainAudio={owner} permanentEntity={permanent} status={:?}",
                    self.control.trace_id(), result.as_ref().ok().map(|reply| reply.status())));
            }
            if shutdown.requested() || !self.control.session_is_live() { return; }
            let accepted = result.as_ref().is_ok_and(|reply| response_accepted(reply.status(), &reply.body));
            if accepted && self.modes.lock().commit_aux(&proposal) {
                // A written claim can have taken effect even when its reply crossed a source
                // change. Retain that lease for release, but require fresh proof for replay.
                let confirmed = generation.zip(new_lease.clone())
                    .filter(|(route, _)| route_generation() == Some(Some(*route)) && audio_path_current());
                *self.control.navigation_confirmation.lock() = confirmed;
                lease = new_lease;
                crate::emit_log(&format!("NAVIGATION-RESOURCE: route active={active} acknowledged"));
            } else if !matches!(result, Err(crate::rtsp::RequestError::Withdrawn)) {
                if let Some(previous) = previous_wire_state.into_inner().filter(|_| {
                    result.as_ref().is_ok_and(|reply| response_rejected(reply.status(), &reply.body))
                }) {
                    self.modes.lock().reject_navigation(&proposal, previous);
                }
                attempts += 1;
                retry_at = tokio::time::Instant::now() + RETRY;
            }
        }
    }
    #[cfg(test)]
    async fn follow_test_navigation_route(&self, shutdown: Arc<crate::shutdown::EngineShutdown>,
        route_generation: impl Fn() -> Option<Option<u64>> + Sync) {
        self.follow_navigation_route(shutdown, &route_generation, |expected, write| {
            (route_generation() == Some(expected)).then(write)
        }, None).await;
    }
    async fn publish(&self, proposal: AuxTransition, current: impl Fn() -> bool + Sync) -> bool {
        use crate::rtsp::RequestError;
        // Use ModeSnapshot so pending navigation and receiver audio returns are
        // reconciled under the same lock as the first-byte ownership check.
        let result = self.control.request_modes_checked(&proposal.declaration(),
            &|modes| modes.speech_write_current(&proposal) && current(), Duration::from_secs(3), None).await;
        let reason = match &result {
            Ok(reply) if response_accepted(reply.status(), &reply.body) => None,
            Ok(reply) if reply.status() != 200 => Some(format!("rtsp={}", reply.status())),
            Ok(reply) => Some(bplist::parse_rtsp(&reply.body).ok()
                .and_then(|v| v.get("status").and_then(bplist::Value::as_int))
                .map_or_else(|| "invalid-response".to_owned(), |status| format!("status={status}"))),
            Err(RequestError::Withdrawn) => Some("stale-before-write".into()),
            Err(RequestError::ReplyTimeout(_)) => Some("timeout".into()),
            Err(RequestError::Rejected(_)) => Some("rejected".into()),
            Err(_) => Some("transport".into()),
        };
        if let Some(reason) = reason {
            let (owner, permanent) = proposal.main_audio_owners();
            crate::emit_log(&format!("SPEECH-RESOURCE: RTSP#{} declaration failed reason={reason} mainAudio={owner}/{permanent}; gate unchanged", self.control.trace_id()));
            return false;
        }
        let mut modes=self.modes.lock();
        let committed=modes.commit_aux(&proposal);
        self.control.buffered_ownership.publish_with_gate(&self.owned, modes.audio_can_send());
        crate::emit_log(&format!("SPEECH-RESOURCE: acknowledged committed={committed}; receiver audibility unconfirmed"));
        committed
    }
}
fn response_rejected(status: u16, body: &[u8]) -> bool {
    (400..500).contains(&status) || (status == 200 && bplist::parse_rtsp(body).ok()
        .and_then(|body| body.get("status").and_then(bplist::Value::as_int)).is_some_and(|status| status != 0))
}
fn response_accepted(status:u16,body:&[u8])->bool {
    if status!=200 {return false;}
    if body.is_empty() {return true;}
    let Ok(value)=bplist::parse_rtsp(body) else {return false;};
    value.as_dict().is_some() && match value.get("status") {None=>true,Some(status)=>status.as_int()==Some(0)}
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::bplist::Value;
    use tokio::{io::{AsyncReadExt,AsyncWriteExt},net::{TcpListener,TcpStream}};
    async fn request(peer:&mut TcpStream)->crate::rtsp::RtspMessage {
        request_with_timeout(peer, Duration::from_secs(1)).await
    }
    async fn request_with_timeout(peer: &mut TcpStream, timeout: Duration) -> crate::rtsp::RtspMessage {
        let mut bytes=Vec::new();
        tokio::time::timeout(timeout,async {
            loop {let mut chunk=[0;4096];let n=peer.read(&mut chunk).await.unwrap();assert!(n>0);
                bytes.extend_from_slice(&chunk[..n]);
                if let Some(message)=crate::rtsp::parse_rtsp_messages(&mut bytes).unwrap().into_iter().next(){return message;}
            }
        }).await.unwrap()
    }
    async fn ack(peer:&mut TcpStream,message:&crate::rtsp::RtspMessage,status:u16) {
        let header=format!("RTSP/1.0 {status} Response\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n",message.cseq().unwrap());
        peer.write_all(header.as_bytes()).await.unwrap();
    }

    async fn receiver_command(peer: &mut TcpStream, cseq: u32, kind: &str, params: Value) {
        let body = bplist::encode(&Value::dict(vec![("type", Value::str(kind)), ("params", params)]));
        let mut request = format!("POST /command RTSP/1.0\r\nCSeq: {cseq}\r\nContent-Length: {}\r\n\r\n", body.len()).into_bytes();
        request.extend(body);
        peer.write_all(&request).await.unwrap();
    }

    async fn route_fixture() -> (Arc<SpeechResource>, TcpStream) {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (peer, _) = listener.accept().await.unwrap();
        let (r, w) = socket.into_split();
        let (control, _) = RtspChannel::spawn(r, w, None);
        let modes = Arc::new(Mutex::new(Modes::box_initial()));
        (Arc::new(SpeechResource::new(control, modes, Arc::new(AtomicBool::new(false)))), peer)
    }

    #[tokio::test]
    async fn queued_speech_cancelled_before_write_does_not_reach_receiver() {
        let (resource, mut peer) = route_fixture().await;
        let writer = resource.control.hold_writer_for_test().await;
        let live = AtomicBool::new(true);
        let grant = resource.begin_recognition(|| live.load(Ordering::Acquire));
        tokio::pin!(grant);
        tokio::select! {
            biased;
            _ = &mut grant => panic!("expected queued speech"),
            _ = tokio::task::yield_now() => {}
        }
        live.store(false, Ordering::Release);
        drop(writer);
        assert!(tokio::time::timeout(Duration::from_millis(500), grant).await.unwrap().is_none());
        assert!(tokio::time::timeout(Duration::from_millis(30), peer.read_u8()).await.is_err());
        assert!(resource.modes.lock().recognition_begin().is_some());
    }

    #[tokio::test]
    async fn queued_call_cleanup_drops_the_old_receiver_call_at_the_writer() {
        let (resource, mut peer) = route_fixture().await;
        let trace = CallTrace::new(resource.control.trace_id(), 1, 1);
        resource.modes.lock().set_phone_entity(2);
        let writer = resource.control.hold_writer_for_test().await;
        let old_cleanup = resource.set_phone_call(false, trace);
        tokio::pin!(old_cleanup);
        tokio::select! {
            biased;
            _ = &mut old_cleanup => panic!("cleanup should wait for the RTSP writer"),
            _ = tokio::task::yield_now() => {}
        }
        resource.modes.lock().set_phone_entity(0);
        drop(writer);

        assert!(!tokio::time::timeout(Duration::from_millis(200), &mut old_cleanup).await
            .expect("superseded cleanup should finish without waiting for a reply"));
        assert!(tokio::time::timeout(Duration::from_millis(30), peer.read_u8()).await.is_err());
        let cleanup = resource.set_phone_call(false, trace);
        let acknowledge = async {
            let message = request(&mut peer).await;
            let body = bplist::parse(&message.body).unwrap();
            let apps = body.get("params").unwrap().get("appStates").unwrap().as_array().unwrap();
            assert_eq!(apps[1].get("entity").and_then(Value::as_int), Some(0));
            ack(&mut peer, &message, 200).await;
        };
        assert!(tokio::join!(cleanup, acknowledge).0);
    }

    fn receiver_navigation(modes: &mut Modes, active: bool) {
        assert!(modes.change(&Value::dict(vec![("appStates", Value::array(vec![Value::dict(vec![
            ("appStateID", Value::int(3)), ("state", Value::Bool(active)),
        ])]))])));
    }

    fn navigation_entity(message: &crate::rtsp::RtspMessage) -> i64 {
        let mode = bplist::parse(&message.body).unwrap();
        assert_eq!(mode.get("type").and_then(Value::as_str), Some("modesChanged"));
        snapshot_navigation_entity(&mode)
    }

    fn snapshot_navigation_entity(mode: &Value) -> i64 {
        optional_navigation_entity(mode).unwrap()
    }

    fn optional_navigation_entity(mode: &Value) -> Option<i64> {
        let apps = mode.get("params").unwrap().get("appStates").unwrap().as_array().unwrap();
        apps.iter().find(|app| app.get("appStateID").and_then(Value::as_int) == Some(3))
            .and_then(|app| app.get("entity")).and_then(Value::as_int)
    }

    fn native_navigation_params(active: bool) -> Value {
        Value::dict(vec![("appStates", Value::array(vec![Value::dict(vec![
            ("appStateID", Value::int(3)), ("state", Value::Bool(active)),
        ])]))])
    }

    async fn route_event(resource: &SpeechResource) -> (Arc<RtspChannel>, TcpStream,
        tokio::sync::mpsc::UnboundedReceiver<crate::rtsp::RtspMessage>, Arc<tokio::sync::Notify>) {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (event_peer, _) = listener.accept().await.unwrap();
        let (read, write) = socket.into_split();
        let encoded = Arc::new(tokio::sync::Notify::new());
        let reply: crate::rtsp::CommandReply = Arc::new({
            let modes = resource.modes.clone();
            let encoded = encoded.clone();
            move |message| {
                let command = bplist::parse(&message.body).ok()?;
                let mut modes = modes.lock();
                let reply = modes.response(&command, &Default::default())?;
                if reply.audio_returned {
                    message.main_audio_return = Some(crate::rtsp::ReceiverAudioReturn {
                        epoch: modes.call_audio_epochs().1, requires_claim: reply.audio_requires_claim,
                    });
                }
                encoded.notify_one();
                Some(reply.body)
            }
        });
        let (event, inbound) = resource.control.spawn_event(read, write, Some(reply), Arc::new(|_, _| {}));
        (event, event_peer, inbound, encoded)
    }

    #[tokio::test]
    async fn speech_declaration_omits_app3_while_the_navigation_claim_waits_for_ack() {
        let (resource, mut peer) = route_fixture().await;
        let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
        let worker = tokio::spawn({
            let resource = resource.clone();
            let shutdown = shutdown.clone();
            async move { resource.follow_test_navigation_route(shutdown, || Some(Some(1))).await }
        });
        let claim = request(&mut peer).await;
        assert_eq!(navigation_entity(&claim), 1);
        let speech = tokio::spawn({
            let resource = resource.clone();
            async move { resource.begin_speech(false).await }
        });
        let speech_declaration = request_with_timeout(&mut peer, Duration::from_millis(500)).await;
        let mode = bplist::parse(&speech_declaration.body).unwrap();
        assert_eq!(optional_navigation_entity(&mode), None);
        assert_eq!(mode.get("params").unwrap().get("appStates").unwrap().as_array().unwrap()[0]
            .get("entity").and_then(Value::as_int), Some(1));
        ack(&mut peer, &speech_declaration, 200).await;
        assert!(speech.await.unwrap().is_some());
        ack(&mut peer, &claim, 403).await;
        tokio::time::timeout(Duration::from_millis(500), async {
            while resource.modes.lock().wire_navigation(false) != Some(0) { tokio::task::yield_now().await; }
        }).await.unwrap();
        let feedback = tokio::spawn({
            let resource = resource.clone();
            async move {
                let body = resource.modes.lock().declaration();
                resource.control.request("POST", "/command", &body,
                    "application/x-apple-binary-plist", &[], Duration::from_secs(1)).await
            }
        });
        let feedback_wire = request(&mut peer).await;
        assert_eq!(navigation_entity(&feedback_wire), 0);
        ack(&mut peer, &feedback_wire, 200).await;
        feedback.await.unwrap().unwrap();
        shutdown.request(false);
        worker.await.unwrap();
    }

    #[tokio::test]
    async fn native_release_holds_projected_claim_until_its_business_ack() {
        let (resource, mut control_peer) = route_fixture().await;
        receiver_navigation(&mut resource.modes.lock(), true);
        let (event, mut event_peer, _, encoded) = route_event(&resource).await;
        let writer = event.hold_writer_for_test().await;
        receiver_command(&mut event_peer, 19, "changeModes", native_navigation_params(false)).await;
        tokio::time::timeout(Duration::from_secs(1), encoded.notified()).await.unwrap();
        let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
        let worker = tokio::spawn({
            let resource = resource.clone();
            let shutdown = shutdown.clone();
            async move { resource.follow_test_navigation_route(shutdown, || Some(Some(1))).await }
        });
        assert!(tokio::time::timeout(Duration::from_millis(350), control_peer.read_u8()).await.is_err());
        drop(writer);
        let release = request(&mut event_peer).await;
        assert_eq!(release.cseq(), Some(19));
        assert_eq!(snapshot_navigation_entity(&bplist::parse(&release.body).unwrap()), 0);
        let claim = request(&mut control_peer).await;
        assert_eq!(navigation_entity(&claim), 1);
        ack(&mut control_peer, &claim, 200).await;
        shutdown.request(false);
        worker.await.unwrap();
    }

    #[tokio::test]
    async fn bmw_mixed_navigation_keeps_hud_without_claiming_the_car_audio_source() {
        assert_hud_without_audio_claim("bmw_id85", false).await;
    }

    #[tokio::test]
    async fn cadillac_mixed_navigation_keeps_hud_without_claiming_the_car_audio_source() {
        assert_hud_without_audio_claim("gm_cadillac", false).await;
    }

    #[tokio::test]
    async fn bmw_hud_does_not_wait_for_independent_navigation_audio() {
        assert_hud_without_audio_claim("bmw_id85", true).await;
    }

    #[test]
    fn bmw_receiver_mixer_skips_only_independent_bmw_route_claim() {
        let mut audio = NavigationAudio {
            profile: "bmw_id85", input: Arc::new(crate::aux_audio::Input::bmw_receiver_mixer()),
            self_capture: false, independent_output: true,
            pipeline: Arc::new(Mutex::new(crate::pipeline::Pipeline::new())),
        };
        assert!(audio.skip_route_claim());
        audio.independent_output = false;
        assert!(!audio.skip_route_claim());
        audio.independent_output = true;
        audio.profile = "gm_cadillac";
        assert!(!audio.skip_route_claim());
        audio.profile = "bmw_id85";
        audio.input = Arc::new(crate::aux_audio::Input::default());
        assert!(!audio.skip_route_claim());
    }

    async fn assert_hud_without_audio_claim(profile: &'static str, independent_output: bool) {
        let (resource, mut peer) = route_fixture().await;
        let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
        let worker = tokio::spawn({
            let resource = resource.clone();
            let shutdown = shutdown.clone();
            async move {
                resource.follow_navigation_route(shutdown, || Some(Some(7)),
                    |route, write| (route == Some(7)).then(write),
                    Some(NavigationAudio {
                        profile, input: Arc::new(crate::aux_audio::Input::default()), self_capture: false,
                        independent_output,
                        pipeline: Arc::new(Mutex::new(crate::pipeline::Pipeline::new())),
                    })).await
            }
        });
        let hud_grant = tokio::time::timeout(Duration::from_secs(1), async {
            loop {
                if let Some(token) = resource.control.with_hud_lane_grant(7, None, |id| id) { break token; }
                tokio::task::yield_now().await;
            }
        }).await.unwrap();
        assert!(!resource.control.confirmed_navigation(7));
        assert_eq!(resource.control.with_hud_lane_grant(7, Some(hud_grant), |_| 1), Some(1));
        let mut byte = [0u8; 1];
        assert!(tokio::time::timeout(Duration::from_millis(320), peer.read(&mut byte)).await.is_err());
        receiver_navigation(&mut resource.modes.lock(), true);
        assert!(resource.control.with_hud_lane_grant(7, Some(hud_grant), |_| ()).is_none());
        shutdown.request(false);
        worker.await.unwrap();
    }

    #[tokio::test]
    async fn queued_native_events_each_acknowledge_their_own_navigation_entity() {
        let (resource, _control_peer) = route_fixture().await;
        let (_event, mut peer, _, _) = route_event(&resource).await;
        let mut batch = Vec::new();
        for (cseq, active) in [(4, true), (5, false)] {
            let command = Value::dict(vec![("type", Value::str("changeModes")),
                ("params", native_navigation_params(active))]);
            let body = bplist::encode(&command);
            batch.extend_from_slice(format!("POST /command RTSP/1.0\r\nCSeq: {cseq}\r\nContent-Length: {}\r\n\r\n", body.len()).as_bytes());
            batch.extend(body);
        }
        peer.write_all(&batch).await.unwrap();
        let replies = tokio::time::timeout(Duration::from_secs(1), async {
            let mut pending = Vec::new();
            let mut replies = Vec::new();
            while replies.len() < 2 {
                let mut bytes = [0; 4096];
                let count = peer.read(&mut bytes).await.unwrap();
                assert_ne!(count, 0);
                pending.extend_from_slice(&bytes[..count]);
                replies.extend(crate::rtsp::parse_rtsp_messages(&mut pending).unwrap());
            }
            replies
        }).await.unwrap();
        for (response, (cseq, entity)) in replies.iter().zip([(4, 2), (5, 0)]) {
            assert_eq!(response.cseq(), Some(cseq));
            assert_eq!(snapshot_navigation_entity(&bplist::parse(&response.body).unwrap()), entity);
        }
    }

    #[tokio::test]
    async fn a_snapshot_queued_before_native_navigation_reports_native_ownership_at_write() {
        let (resource, mut peer) = route_fixture().await;
        let writer = resource.control.hold_writer_for_test().await;
        let snapshot = resource.modes.lock().declaration();
        let pending = tokio::spawn({
            let resource = resource.clone();
            async move {
                resource.control.request("POST", "/command", &snapshot,
                    "application/x-apple-binary-plist", &[], Duration::from_secs(1)).await
            }
        });
        tokio::time::timeout(Duration::from_secs(1), async {
            while resource.control.last_cseq_for_test() == 0 { tokio::task::yield_now().await; }
        }).await.unwrap();
        receiver_navigation(&mut resource.modes.lock(), true);
        drop(writer);
        let snapshot = request(&mut peer).await;
        assert_eq!(navigation_entity(&snapshot), 2);
        ack(&mut peer, &snapshot, 200).await;
        pending.await.unwrap().unwrap();
    }

    #[tokio::test]
    async fn unrelated_change_modes_reply_omits_unconfirmed_navigation_claim_and_release() {
        use std::sync::atomic::AtomicU64;
        let (resource, mut control_peer) = route_fixture().await;
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut event_peer, _) = listener.accept().await.unwrap();
        let (read, write) = socket.into_split();
        let encoded = Arc::new(tokio::sync::Notify::new());
        let reply: crate::rtsp::CommandReply = Arc::new({
            let modes = resource.modes.clone();
            let encoded = encoded.clone();
            move |message| {
                let command = bplist::parse(&message.body).ok()?;
                let reply = modes.lock().response(&command, &Default::default())?;
                encoded.notify_one();
                Some(reply.body)
            }
        });
        let (event, _inbound) = resource.control.spawn_event(read, write, Some(reply), Arc::new(|_, _| {}));
        let generation = Arc::new(AtomicU64::new(0));
        let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
        let worker = tokio::spawn({
            let resource = resource.clone();
            let generation = generation.clone();
            let shutdown = shutdown.clone();
            async move { resource.follow_test_navigation_route(shutdown, || {
                let current = generation.load(Ordering::Acquire);
                Some((current != 0).then_some(current))
            }).await }
        });
        for (cseq, next, entity) in [(1, 7, 1), (2, 0, 0)] {
            let writer = event.hold_writer_for_test().await;
            receiver_command(&mut event_peer, cseq, "changeModes", Value::dict(vec![])).await;
            tokio::time::timeout(Duration::from_secs(1), encoded.notified()).await.unwrap();
            generation.store(next, Ordering::Release);
            let navigation = request(&mut control_peer).await;
            assert_eq!(navigation_entity(&navigation), entity);
            let body = bplist::parse(&navigation.body).unwrap();
            let params = body.get("params").unwrap();
            assert_eq!(params.get("resources").unwrap().as_array().unwrap().len(), 2);
            assert_eq!(params.get("appStates").unwrap().as_array().unwrap().len(), 3);
            drop(writer);
            let reply = request(&mut event_peer).await;
            assert_eq!(reply.cseq(), Some(cseq as i32));
            assert_eq!(optional_navigation_entity(&bplist::parse(&reply.body).unwrap()), None);
            ack(&mut control_peer, &navigation, 200).await;
            if next != 0 {
                tokio::time::timeout(Duration::from_secs(1), async {
                    while resource.modes.lock().navigation_begin().is_some() { tokio::task::yield_now().await; }
                }).await.unwrap();
            }
        }
        shutdown.request(false);
        worker.await.unwrap();
    }

    #[tokio::test]
    async fn replacement_generation_retries_after_three_refused_claims() {
        use std::sync::atomic::AtomicU64;
        let (resource, mut peer) = route_fixture().await;
        let generation = Arc::new(AtomicU64::new(7));
        let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
        let worker = tokio::spawn({
            let resource = resource.clone();
            let generation = generation.clone();
            let shutdown = shutdown.clone();
            async move { resource.follow_test_navigation_route(shutdown, || Some(Some(generation.load(Ordering::Acquire)))).await }
        });
        for _ in 0..3 {
            let claim = request_with_timeout(&mut peer, Duration::from_millis(1750)).await;
            assert_eq!(navigation_entity(&claim), 1);
            ack(&mut peer, &claim, 403).await;
        }
        let mut byte = [0];
        assert!(tokio::time::timeout(Duration::from_millis(1500), peer.read(&mut byte)).await.is_err());
        let feedback = tokio::spawn({
            let resource = resource.clone();
            async move {
                let body = resource.modes.lock().declaration();
                resource.control.request("POST", "/command", &body,
                    "application/x-apple-binary-plist", &[], Duration::from_secs(1)).await
            }
        });
        let feedback_wire = request(&mut peer).await;
        assert_eq!(navigation_entity(&feedback_wire), 0, "an explicit refusal must retire the optimistic claim");
        ack(&mut peer, &feedback_wire, 200).await;
        feedback.await.unwrap().unwrap();
        generation.store(8, Ordering::Release);
        let replacement = request(&mut peer).await;
        assert_eq!(navigation_entity(&replacement), 1);
        ack(&mut peer, &replacement, 200).await;
        shutdown.request(false);
        worker.await.unwrap();
    }

    #[tokio::test]
    async fn established_ownership_can_confirm_a_new_route_without_an_extra_claim() {
        use std::sync::atomic::AtomicU64;
        let (resource, mut peer) = route_fixture().await;
        let generation = Arc::new(AtomicU64::new(7));
        let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
        let worker = tokio::spawn({
            let (resource, generation, shutdown) = (resource.clone(), generation.clone(), shutdown.clone());
            async move { resource.follow_test_navigation_route(shutdown, || Some(Some(generation.load(Ordering::Acquire)))).await }
        });
        let first = request(&mut peer).await;
        ack(&mut peer, &first, 200).await;
        let control = &resource.control;
        let confirmed = |route| async move {
            while !control.confirmed_navigation(route) { tokio::task::yield_now().await; }
        };
        tokio::time::timeout(Duration::from_secs(1), confirmed(7)).await.unwrap();
        generation.store(8, Ordering::Release);
        tokio::time::timeout(Duration::from_secs(1), confirmed(8)).await.unwrap();
        assert!(!resource.control.confirmed_navigation(7));
        let mut byte = [0];
        assert!(tokio::time::timeout(Duration::from_millis(300), peer.read(&mut byte)).await.is_err());
        shutdown.request(false);
        worker.await.unwrap();
    }

    #[tokio::test]
    async fn an_ack_for_the_replaced_route_cannot_confirm_its_successor() {
        use std::sync::atomic::AtomicU64;
        let (resource, mut peer) = route_fixture().await;
        let generation = Arc::new(AtomicU64::new(7));
        let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
        let worker = tokio::spawn({
            let (resource, generation, shutdown) = (resource.clone(), generation.clone(), shutdown.clone());
            async move { resource.follow_test_navigation_route(shutdown, || Some(Some(generation.load(Ordering::Acquire)))).await }
        });
        let first = request(&mut peer).await;
        generation.store(8, Ordering::Release);
        ack(&mut peer, &first, 200).await;
        let second = request(&mut peer).await;
        assert_eq!(navigation_entity(&second), 1);
        assert!(!resource.control.confirmed_navigation(7));
        assert!(!resource.control.confirmed_navigation(8));
        ack(&mut peer, &second, 200).await;
        tokio::time::timeout(Duration::from_secs(1), async {
            while !resource.control.confirmed_navigation(8) { tokio::task::yield_now().await; }
        }).await.unwrap();
        shutdown.request(false);
        worker.await.unwrap();
    }

    #[tokio::test]
    async fn replacement_generation_withdraws_the_previous_claim_ack_wait() {
        use std::sync::atomic::AtomicU64;
        let (resource, mut peer) = route_fixture().await;
        let generation = Arc::new(AtomicU64::new(7));
        let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
        let worker = tokio::spawn({
            let resource = resource.clone();
            let generation = generation.clone();
            let shutdown = shutdown.clone();
            async move { resource.follow_test_navigation_route(shutdown, || {
                Some(Some(generation.load(Ordering::Acquire)))
            }).await }
        });
        let previous = request(&mut peer).await;
        assert_eq!(navigation_entity(&previous), 1);
        generation.store(8, Ordering::Release);
        let replacement = request(&mut peer).await;
        assert_eq!(navigation_entity(&replacement), 1);
        assert_ne!(replacement.cseq(), previous.cseq());
        assert!(!resource.control.has_pending_reply_for_test(previous.cseq().unwrap()));
        assert!(resource.modes.lock().navigation_begin().is_some());
        ack(&mut peer, &previous, 200).await;
        ack(&mut peer, &replacement, 200).await;
        tokio::time::timeout(Duration::from_secs(1), async {
            while resource.modes.lock().navigation_begin().is_some() { tokio::task::yield_now().await; }
        }).await.unwrap();
        shutdown.request(false);
        worker.await.unwrap();
    }

    #[tokio::test]
    async fn navigation_start_and_end_always_declare_full_modes() {
        for profile in ["", "bmw_id85", "bmw_id9", "lincoln_generic", "audi_mib3"] {
            let (resource, mut peer) = route_fixture().await;
            resource.modes.lock().set_receiver_profile(profile);
            let active = Arc::new(AtomicBool::new(true));
            let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
            let worker = tokio::spawn({
                let (resource, active, shutdown) = (resource.clone(), active.clone(), shutdown.clone());
                async move { resource.follow_test_navigation_route(shutdown, || Some(active.load(Ordering::Acquire).then_some(1))).await }
            });
            for entity in [1, 0] {
                let msg = request(&mut peer).await;
                assert_eq!(navigation_entity(&msg), entity);
                let mode = bplist::parse(&msg.body).unwrap();
                let params = mode.get("params").unwrap();
                let apps = params.get("appStates").unwrap().as_array().unwrap();
                assert_eq!(apps.len(), 3);
                assert_eq!(apps[0].get("speechMode").and_then(Value::as_int), Some(-1));
                assert_eq!(apps[1].get("entity").and_then(Value::as_int), Some(if entity == 1 { 0 } else { 2 }));
                let snapshot = resource.modes.lock().snapshot();
                assert_eq!(bplist::encode(params.get("resources").unwrap()), bplist::encode(snapshot.get("resources").unwrap()));
                ack(&mut peer, &msg, 200).await;
                if entity == 1 {
                    tokio::time::timeout(Duration::from_secs(1), async {
                        while !resource.control.confirmed_navigation(1) { tokio::task::yield_now().await; }
                    }).await.unwrap();
                    assert!(resource.control.with_hud_lane_grant(1, None, |_| ()).is_some());
                    resource.modes.lock().set_phone_entity(2);
                    active.store(false, Ordering::Release);
                }
            }
            shutdown.request(false);
            worker.await.unwrap();
        }
    }

    #[tokio::test]
    async fn queued_navigation_feedback_cannot_advertise_reclaim_before_audio_untake_ack() {
        let (resource, mut peer) = route_fixture().await;
        let (event, mut event_peer, _inbound, applied) = route_event(&resource).await;
        let writer = resource.control.hold_writer_for_test().await;
        let event_writer = event.hold_writer_for_test().await;
        let feedback = tokio::spawn({
            let resource = resource.clone();
            async move {
                let body = resource.modes.lock().declaration();
                resource.control.send_mode_feedback(&resource.modes, &body).await
            }
        });
        tokio::time::timeout(Duration::from_secs(1), async {
            while resource.control.last_cseq_for_test() == 0 { tokio::task::yield_now().await; }
        }).await.unwrap();
        receiver_command(&mut event_peer, 37, "changeModes", Value::dict(vec![
            ("resources", Value::array(vec![Value::dict(vec![
                ("resourceID", Value::int(2)), ("transferType", Value::int(2)),
            ])])),
        ])).await;
        tokio::time::timeout(Duration::from_secs(1), applied.notified()).await.unwrap();
        assert!(resource.modes.lock().audio_owned());
        drop(writer);
        assert!(tokio::time::timeout(Duration::from_millis(80), peer.read_u8()).await.is_err());
        drop(event_writer);
        let reply = request(&mut event_peer).await;
        let value = bplist::parse(&reply.body).unwrap();
        let audio = &value.get("params").unwrap().get("resources").unwrap().as_array().unwrap()[1];
        assert_eq!(audio.get("entity").and_then(Value::as_int), Some(0));
        let current = request(&mut peer).await;
        assert_eq!(current.body, resource.modes.lock().declaration());
        ack(&mut peer, &current, 200).await;
        assert!(feedback.await.unwrap().is_ok());
    }

    fn receiver_audio(transfer: i64, reverse: bool) -> Value {
        let mut fields = vec![("resourceID", Value::int(2)), ("transferType", Value::int(transfer))];
        if transfer == 1 {
            fields.extend([("transferPriority", Value::int(500)), ("takeConstraint", Value::int(100)),
                ("borrowConstraint", Value::int(100))]);
        }
        if reverse { fields.reverse(); }
        Value::dict(vec![("resources", Value::array(vec![Value::dict(fields)]))])
    }

    fn wire_audio(message: &crate::rtsp::RtspMessage) -> (i64, i64) {
        let body = bplist::parse(&message.body).unwrap();
        let audio = &body.get("params").unwrap().get("resources").unwrap().as_array().unwrap()[1];
        (audio.get("entity").unwrap().as_int().unwrap(), audio.get("permanentEntity").unwrap().as_int().unwrap())
    }

    #[tokio::test]
    async fn mirrored_audio_take_advances_once_and_each_socket_gets_its_own_ack() {
        let (resource, mut peer) = route_fixture().await;
        *resource.modes.lock() = Modes::initial();
        let (_event, mut event_peer, mut inbound, applied) = route_event(&resource).await;
        let writer = resource.control.hold_writer_for_test().await;
        receiver_command(&mut peer, 51, "changeModes", receiver_audio(1, false)).await;
        tokio::time::timeout(Duration::from_secs(1), applied.notified()).await.unwrap();
        let epoch = resource.modes.lock().call_audio_epochs().1;
        receiver_command(&mut event_peer, 54, "changeModes", receiver_audio(1, true)).await;
        let mirror = request(&mut event_peer).await;
        assert_eq!(mirror.cseq(), Some(54));
        assert_eq!(wire_audio(&mirror), (2, 2));
        assert_eq!(resource.modes.lock().call_audio_epochs().1, epoch);
        drop(writer);
        let first = request(&mut peer).await;
        assert_eq!(first.cseq(), Some(51));
        assert_eq!(first.body, mirror.body);
        // A later Take is a fresh assertion, even with identical constraints.
        receiver_command(&mut event_peer, 55, "changeModes", receiver_audio(1, false)).await;
        assert_eq!(request(&mut event_peer).await.cseq(), Some(55));
        assert_eq!(inbound.recv().await.unwrap().cseq(), Some(55));
        assert_eq!(resource.modes.lock().call_audio_epochs().1, epoch + 1);
    }

    #[tokio::test]
    async fn native_navigation_ack_during_control_untake_does_not_publish_local_reclaim() {
        let (resource, mut peer) = route_fixture().await;
        let (_event, mut event_peer, _inbound, applied) = route_event(&resource).await;
        let writer = resource.control.hold_writer_for_test().await;
        receiver_command(&mut peer, 56, "changeModes", receiver_audio(2, false)).await;
        tokio::time::timeout(Duration::from_secs(1), applied.notified()).await.unwrap();
        receiver_command(&mut event_peer, 57, "changeModes", native_navigation_params(true)).await;
        let nav = request(&mut event_peer).await;
        assert_eq!(snapshot_navigation_entity(&bplist::parse(&nav.body).unwrap()), 2);
        assert_eq!(wire_audio(&nav), (0, 0));
        drop(writer);
        assert_eq!(wire_audio(&request(&mut peer).await), (0, 0));
        receiver_command(&mut event_peer, 58, "changeModes", native_navigation_params(false)).await;
        let end = request(&mut event_peer).await;
        assert_eq!(wire_audio(&end), (1, 1));
        assert_eq!(snapshot_navigation_entity(&bplist::parse(&end.body).unwrap()), 0);
    }

    #[tokio::test]
    async fn mirrored_audio_untake_keeps_both_replies_released_and_fences_full_declaration() {
        let (resource, mut peer) = route_fixture().await;
        let (event, mut event_peer, mut inbound, applied) = route_event(&resource).await;
        let writer = event.hold_writer_for_test().await;
        receiver_command(&mut event_peer, 61, "changeModes", receiver_audio(2, false)).await;
        tokio::time::timeout(Duration::from_secs(1), applied.notified()).await.unwrap();
        receiver_command(&mut peer, 63, "changeModes", receiver_audio(2, true)).await;
        let mirror = request(&mut peer).await;
        assert_eq!(mirror.cseq(), Some(63));
        assert_eq!(wire_audio(&mirror), (0, 0));
        let declaration = resource.modes.lock().declaration();
        let send = resource.control.request("POST", "/command", &declaration,
            "application/x-apple-binary-plist", &[], Duration::from_secs(1));
        tokio::pin!(send);
        tokio::select! {
            result = &mut send => panic!("early completion {result:?}"),
            result = peer.read_u8() => panic!("early ownership declaration {result:?}"),
            _ = tokio::time::sleep(Duration::from_millis(60)) => (),
        }
        drop(writer);
        let first = request(&mut event_peer).await;
        assert_eq!(first.cseq(), Some(61));
        assert_eq!(first.body, mirror.body);
        assert_eq!(inbound.recv().await.unwrap().cseq(), Some(61));
        let (result, ()) = tokio::join!(send, async {
            let current = request(&mut peer).await;
            assert_eq!(wire_audio(&current), (1, 1));
            ack(&mut peer, &current, 200).await;
        });
        result.unwrap();
    }

    #[tokio::test]
    async fn control_audio_borrow_and_event_return_fence_navigation_without_changing_hud() {
        let (resource, mut peer) = route_fixture().await;
        *resource.modes.lock() = Modes::initial();
        let (event, mut event_peer, _inbound, applied) = route_event(&resource).await;
        let params = |transfer| {
            let mut fields = vec![("resourceID", Value::int(2)), ("transferType", Value::int(transfer))];
            if transfer == 3 {
                fields.extend([("transferPriority", Value::int(500)), ("unborrowConstraint", Value::int(100))]);
            }
            Value::dict(vec![("resources", Value::array(vec![Value::dict(fields)]))])
        };
        receiver_command(&mut peer, 41, "changeModes", params(3)).await;
        let borrowed = request(&mut peer).await;
        assert_eq!(borrowed.cseq(), Some(41));
        assert!(!resource.modes.lock().audio_owned());
        assert_eq!(bplist::parse(&borrowed.body).unwrap().get("status").and_then(Value::as_int), Some(0));
        tokio::time::timeout(Duration::from_secs(1), applied.notified()).await.unwrap();

        let writer = event.hold_writer_for_test().await;
        receiver_command(&mut event_peer, 42, "changeModes", params(4)).await;
        tokio::time::timeout(Duration::from_secs(1), applied.notified()).await.unwrap();
        assert!(resource.modes.lock().audio_owned());
        let stop = Arc::new(crate::shutdown::EngineShutdown::new());
        let task = tokio::spawn({
            let (resource, stop) = (resource.clone(), stop.clone());
            async move { resource.follow_test_navigation_route(stop, || Some(Some(8))).await }
        });
        tokio::time::timeout(Duration::from_secs(1), async {
            while resource.control.last_cseq_for_test() == 0 { tokio::task::yield_now().await; }
        }).await.unwrap();
        assert!(tokio::time::timeout(Duration::from_millis(60), peer.read_u8()).await.is_err());
        drop(writer);
        assert_eq!(request(&mut event_peer).await.cseq(), Some(42));
        let claim = request(&mut peer).await;
        assert_eq!(claim.body, resource.modes.lock().navigation_begin().unwrap().0.declaration());
        receiver_command(&mut peer, 43, "changeModes", params(3)).await;
        assert_eq!(request(&mut peer).await.cseq(), Some(43));
        ack(&mut peer, &claim, 200).await;
        tokio::time::timeout(Duration::from_secs(1), async {
            while !resource.control.confirmed_navigation(8) { tokio::task::yield_now().await; }
        }).await.unwrap();
        assert!(!resource.modes.lock().audio_owned());
        assert!(resource.control.with_hud_lane_grant(8, None, |_| ()).is_some());
        assert_eq!(resource.control.with_instrument_navigation(&resource.modes.lock(), Some(8), |valid| valid), Some(true));
        stop.request(false);
        task.await.unwrap();
    }

    #[tokio::test]
    async fn navigation_rebuilds_queued_snapshot_but_ack_preserves_later_changes() {
        let (resource, mut peer) = route_fixture().await;
        *resource.modes.lock() = Modes::initial();
        resource.modes.lock().set_receiver_profile("bmw_id85");
        let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
        let writer = resource.control.hold_writer_for_test().await;
        let (route, current) = tokio::sync::watch::channel(Some(5));
        let worker = tokio::spawn({
            let (resource, shutdown) = (resource.clone(), shutdown.clone());
            async move { resource.follow_test_navigation_route(shutdown, || Some(*current.borrow())).await }
        });
        tokio::time::timeout(Duration::from_secs(1), async {
            while resource.control.last_cseq_for_test() == 0 { tokio::task::yield_now().await; }
        }).await.unwrap();
        resource.modes.lock().set_phone_entity(2);
        let audio_change = |transfer| {
            let mut fields = vec![("resourceID", Value::int(2)), ("transferType", Value::int(transfer))];
            if transfer == 3 {
                fields.extend([("transferPriority", Value::int(500)), ("unborrowConstraint", Value::int(100))]);
            }
            assert!(resource.modes.lock().change(&Value::dict(vec![("resources", Value::array(vec![Value::dict(fields)]))])));
        };
        audio_change(3);
        drop(writer);
        let msg = request(&mut peer).await;
        let expected = resource.modes.lock().navigation_begin().unwrap().0.declaration();
        assert_eq!(msg.body, expected);
        let body = bplist::parse(&msg.body).unwrap();
        let audio = &body.get("params").unwrap().get("resources").unwrap().as_array().unwrap()[1];
        assert_eq!(audio.get("entity").and_then(Value::as_int), Some(2));
        assert_eq!(audio.get("permanentEntity").and_then(Value::as_int), Some(1));
        audio_change(4);
        resource.modes.lock().set_phone_entity(0);
        ack(&mut peer, &msg, 200).await;
        tokio::time::timeout(Duration::from_secs(1), async {
            while !resource.control.confirmed_navigation(5) { tokio::task::yield_now().await; }
        }).await.unwrap();
        assert_eq!(resource.modes.lock().phone_entity(), 0);
        assert!(resource.modes.lock().audio_owned());
        // Reverse the race at route end. Return while the release is queued,
        // then borrow again before its ACK. Neither transition belongs to app 3.
        audio_change(3);
        let writer = resource.control.hold_writer_for_test().await;
        let prior = resource.control.last_cseq_for_test();
        route.send(None).unwrap();
        tokio::time::timeout(Duration::from_secs(1), async {
            while resource.control.last_cseq_for_test() == prior { tokio::task::yield_now().await; }
        }).await.unwrap();
        audio_change(4);
        drop(writer);
        let release = request(&mut peer).await;
        assert_eq!(navigation_entity(&release), 0);
        let body = bplist::parse(&release.body).unwrap();
        let audio = &body.get("params").unwrap().get("resources").unwrap().as_array().unwrap()[1];
        assert_eq!(audio.get("entity").and_then(Value::as_int), Some(1));
        assert_eq!(audio.get("permanentEntity").and_then(Value::as_int), Some(1));
        audio_change(3);
        ack(&mut peer, &release, 200).await;
        tokio::time::timeout(Duration::from_secs(1), async {
            while resource.modes.lock().wire_navigation(false) != Some(0) { tokio::task::yield_now().await; }
        }).await.unwrap();
        assert!(!resource.modes.lock().audio_owned());
        audio_change(4);
        assert!(resource.modes.lock().audio_owned());
        shutdown.request(false);
        worker.await.unwrap();
    }

    #[tokio::test]
    async fn route_ownership_respects_native_navigation_and_remains_between_announcements() {
        let (resource, mut peer) = route_fixture().await;
        let active = Arc::new(AtomicBool::new(true));
        let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
        receiver_navigation(&mut resource.modes.lock(), true);
        let worker = tokio::spawn({
            let resource = resource.clone();
            let active = active.clone();
            let shutdown = shutdown.clone();
            async move { resource.follow_test_navigation_route(shutdown, || Some(active.load(Ordering::Acquire).then_some(1))).await }
        });
        let mut byte = [0];
        assert!(tokio::time::timeout(Duration::from_millis(320), peer.read(&mut byte)).await.is_err());
        assert!(resource.modes.lock().navigation_audio().is_none());
        receiver_navigation(&mut resource.modes.lock(), false);
        let claim = request(&mut peer).await;
        assert_eq!(navigation_entity(&claim), 1);
        ack(&mut peer, &claim, 200).await;
        let audio = resource.modes.lock().navigation_audio().unwrap();
        assert!(audio.valid(&resource.modes.lock()));
        // No new modes notification is driven by an audio announcement starting or ending.
        assert!(tokio::time::timeout(Duration::from_millis(320), peer.read(&mut byte)).await.is_err());
        active.store(false, Ordering::Release);
        let release = request(&mut peer).await;
        assert_eq!(navigation_entity(&release), 0);
        ack(&mut peer, &release, 200).await;
        shutdown.request(false);
        worker.await.unwrap();
    }

    #[tokio::test]
    async fn navigation_claim_waiting_for_writer_is_withdrawn_when_route_finishes() {
        let (resource, mut peer) = route_fixture().await;
        let active = Arc::new(AtomicBool::new(true));
        let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
        let writer = resource.control.hold_writer_for_test().await;
        let worker = tokio::spawn({
            let resource = resource.clone();
            let active = active.clone();
            let shutdown = shutdown.clone();
            async move { resource.follow_test_navigation_route(shutdown, || Some(active.load(Ordering::Acquire).then_some(1))).await }
        });
        tokio::time::timeout(Duration::from_secs(1), async {
            while resource.control.last_cseq_for_test() == 0 {
                tokio::task::yield_now().await;
            }
        }).await.unwrap();
        active.store(false, Ordering::Release);
        drop(writer);
        let mut byte = [0];
        assert!(tokio::time::timeout(Duration::from_millis(320), peer.read(&mut byte)).await.is_err());
        shutdown.request(false);
        worker.await.unwrap();
    }

    #[tokio::test]
    async fn a_written_unconfirmed_claim_is_reconciled_when_navigation_ends() {
        let (resource, mut peer) = route_fixture().await;
        let active = Arc::new(AtomicBool::new(true));
        let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
        let worker = tokio::spawn({
            let resource = resource.clone();
            let active = active.clone();
            let shutdown = shutdown.clone();
            async move { resource.follow_test_navigation_route(shutdown, || Some(active.load(Ordering::Acquire).then_some(1))).await }
        });
        let claim = request(&mut peer).await;
        assert_eq!(navigation_entity(&claim), 1);
        active.store(false, Ordering::Release);
        // The receiver saw the claim but its response is lost. A route end still owes a neutral declaration.
        let clear = request_with_timeout(&mut peer, Duration::from_secs(4)).await;
        assert_eq!(navigation_entity(&clear), 0);
        assert!(resource.modes.lock().navigation_begin().is_some(), "timeout must not grant local ownership");
        ack(&mut peer, &clear, 200).await;
        let mut byte = [0];
        assert!(tokio::time::timeout(Duration::from_millis(320), peer.read(&mut byte)).await.is_err());
        shutdown.request(false);
        worker.await.unwrap();
    }

    #[tokio::test]
    async fn native_navigation_waiting_for_the_event_writer_has_priority_over_a_claim() {
        let (resource, mut control_peer) = route_fixture().await;
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut event_peer, _) = listener.accept().await.unwrap();
        let (read, write) = socket.into_split();
        let modes = resource.modes.clone();
        let reply: crate::rtsp::CommandReply = Arc::new(move |message| {
            let body = bplist::parse(&message.body).ok()?;
            let params = body.get("params")?;
            assert!(modes.lock().change(params));
            None
        });
        let (event, mut inbound) = resource.control.spawn_event(read, write, Some(reply), Arc::new(|_, _| {}));
        let writer = event.hold_writer_for_test().await;
        event_peer.write_all(b"OPTIONS * RTSP/1.0\r\nCSeq: 1\r\nContent-Length: 0\r\n\r\n").await.unwrap();
        assert_eq!(tokio::time::timeout(Duration::from_secs(1), inbound.recv()).await.unwrap().unwrap().cseq(), Some(1));
        async fn native_navigation(peer: &mut TcpStream, active: bool, cseq: u32) {
            let body = bplist::encode(&Value::dict(vec![
                ("type", Value::str("changeModes")),
                ("params", Value::dict(vec![("appStates", Value::array(vec![Value::dict(vec![
                    ("appStateID", Value::int(3)), ("state", Value::Bool(active)),
                ])]))])),
            ]));
            let mut request = format!("POST /command RTSP/1.0\r\nCSeq: {cseq}\r\nContent-Length: {}\r\n\r\n", body.len()).into_bytes();
            request.extend(body);
            peer.write_all(&request).await.unwrap();
        }
        native_navigation(&mut event_peer, true, 2).await;
        let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
        let worker = tokio::spawn({
            let resource = resource.clone();
            let shutdown = shutdown.clone();
            async move { resource.follow_test_navigation_route(shutdown, || Some(Some(1))).await }
        });
        let mut byte = [0];
        assert!(tokio::time::timeout(Duration::from_millis(500), control_peer.read(&mut byte)).await.is_err());
        assert!(resource.modes.lock().navigation_audio().is_some());
        let feedback = tokio::spawn({
            let resource = resource.clone();
            async move {
                let body = resource.modes.lock().declaration();
                resource.control.request("POST", "/command", &body,
                    "application/x-apple-binary-plist", &[], Duration::from_secs(1)).await
            }
        });
        let snapshot = request(&mut control_peer).await;
        let snapshot_body = bplist::parse(&snapshot.body).unwrap();
        let apps = snapshot_body.get("params").unwrap().get("appStates").unwrap().as_array().unwrap();
        assert_eq!(apps.iter().filter_map(|app| app.get("appStateID").and_then(Value::as_int)).collect::<Vec<_>>(), vec![1, 2]);
        ack(&mut control_peer, &snapshot, 200).await;
        feedback.await.unwrap().unwrap();
        drop(writer);
        assert_eq!(tokio::time::timeout(Duration::from_secs(1), inbound.recv()).await.unwrap().unwrap().cseq(), Some(2));
        assert!(resource.modes.lock().navigation_audio().is_none());
        native_navigation(&mut event_peer, false, 3).await;
        assert_eq!(tokio::time::timeout(Duration::from_secs(1), inbound.recv()).await.unwrap().unwrap().cseq(), Some(3));
        let claim = request(&mut control_peer).await;
        assert_eq!(navigation_entity(&claim), 1);
        ack(&mut control_peer, &claim, 200).await;
        shutdown.request(false);
        worker.await.unwrap();
    }

    #[tokio::test]
    async fn a_new_route_reasserts_navigation_after_the_release_ack_is_lost() {
        use std::sync::atomic::AtomicU64;
        let (resource, mut peer) = route_fixture().await;
        let generation = Arc::new(AtomicU64::new(7));
        let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
        let worker = tokio::spawn({
            let resource = resource.clone();
            let generation = generation.clone();
            let shutdown = shutdown.clone();
            async move { resource.follow_test_navigation_route(shutdown, || {
                let current = generation.load(Ordering::Acquire);
                Some((current != 0).then_some(current))
            }).await }
        });
        let claim = request(&mut peer).await;
        assert_eq!(navigation_entity(&claim), 1);
        ack(&mut peer, &claim, 200).await;
        generation.store(0, Ordering::Release);
        let release = request(&mut peer).await;
        assert_eq!(navigation_entity(&release), 0);
        generation.store(8, Ordering::Release);
        let reassertion = request(&mut peer).await;
        assert_eq!(navigation_entity(&reassertion), 1);
        ack(&mut peer, &release, 200).await;
        ack(&mut peer, &reassertion, 200).await;
        generation.store(0, Ordering::Release);
        let final_release = request(&mut peer).await;
        assert_eq!(navigation_entity(&final_release), 0);
        ack(&mut peer, &final_release, 200).await;
        shutdown.request(false);
        worker.await.unwrap();
    }

    #[tokio::test]
    async fn replacement_route_reasserts_after_the_previous_reassertion_times_out() {
        use std::sync::atomic::AtomicU64;
        let (resource, mut peer) = route_fixture().await;
        let generation = Arc::new(AtomicU64::new(7));
        let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
        let worker = tokio::spawn({
            let resource = resource.clone();
            let generation = generation.clone();
            let shutdown = shutdown.clone();
            async move { resource.follow_test_navigation_route(shutdown, || {
                let current = generation.load(Ordering::Acquire);
                Some((current != 0).then_some(current))
            }).await }
        });
        let original = request(&mut peer).await;
        assert_eq!(navigation_entity(&original), 1);
        ack(&mut peer, &original, 200).await;
        generation.store(0, Ordering::Release);
        let release = request(&mut peer).await;
        assert_eq!(navigation_entity(&release), 0);
        generation.store(8, Ordering::Release);
        let previous = request(&mut peer).await;
        assert_eq!(navigation_entity(&previous), 1);
        tokio::time::timeout(Duration::from_secs(4), async {
            while resource.control.has_pending_reply_for_test(previous.cseq().unwrap()) {
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
        }).await.unwrap();
        generation.store(9, Ordering::Release);
        let current = request(&mut peer).await;
        assert_eq!(navigation_entity(&current), 1);
        assert_ne!(current.cseq(), previous.cseq());
        ack(&mut peer, &previous, 200).await;
        ack(&mut peer, &current, 200).await;
        assert!(tokio::time::timeout(Duration::from_millis(350), peer.read_u8()).await.is_err());
        shutdown.request(false);
        worker.await.unwrap();
    }

    #[tokio::test]
    async fn shutdown_releases_the_audio_serial_without_waiting_for_navigation_ack() {
        let (resource, mut peer) = route_fixture().await;
        let mut peer_cipher = crate::rtsp::ControlCipher::new([2; 32], [1; 32]);
        resource.control.set_cipher(crate::rtsp::ControlCipher::new([1; 32], [2; 32]));
        let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
        let worker = tokio::spawn({
            let resource = resource.clone();
            let shutdown = shutdown.clone();
            async move { resource.follow_test_navigation_route(shutdown, || Some(Some(1))).await }
        });
        async fn read_encrypted(peer: &mut TcpStream, cipher: &mut crate::rtsp::ControlCipher) -> crate::rtsp::RtspMessage {
            tokio::time::timeout(Duration::from_secs(1), async {
                let mut plaintext = Vec::new();
                loop {
                    let mut header = [0; 2];
                    peer.read_exact(&mut header).await.unwrap();
                    let mut packet = vec![0; 2 + usize::from(u16::from_le_bytes(header)) + 16];
                    packet[..2].copy_from_slice(&header);
                    peer.read_exact(&mut packet[2..]).await.unwrap();
                    plaintext.extend(cipher.decrypt(&packet).unwrap().0);
                    if let Some(message) = crate::rtsp::parse_rtsp_messages(&mut plaintext).unwrap().pop() {
                        return message;
                    }
                }
            }).await.unwrap()
        }
        let claim = read_encrypted(&mut peer, &mut peer_cipher).await;
        assert_eq!(navigation_entity(&claim), 1);
        shutdown.request(true);
        tokio::time::timeout(Duration::from_millis(250), worker).await.unwrap().unwrap();
        assert!(resource.serial.try_lock().is_ok());
        assert!(!resource.control.has_pending_reply_for_test(claim.cseq().unwrap()));
        assert!(!resource.control.is_closed(), "cancelling a reply wait leaves the writer available for cleanup");
        let cleanup = tokio::spawn({
            let control = resource.control.clone();
            async move { control.request("TEARDOWN", "/", &[], "", &[], Duration::from_secs(1)).await }
        });
        let teardown = read_encrypted(&mut peer, &mut peer_cipher).await;
        assert_eq!(teardown.first_line, "TEARDOWN / RTSP/1.0");
        let header = format!("RTSP/1.0 200 Response\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n", teardown.cseq().unwrap());
        peer.write_all(&peer_cipher.encrypt(header.as_bytes())).await.unwrap();
        assert_eq!(cleanup.await.unwrap().unwrap().status(), 200);
    }

    #[derive(Clone)]
    enum TestLease {Speech(SpeechLease),Navigation(NavigationLease)}
    impl TestLease {
        async fn end(self,resource:&SpeechResource)->bool {match self {
            Self::Speech(lease)=>resource.end_speech(lease).await,
            Self::Navigation(lease)=>resource.end_navigation(lease).await,
        }}
        fn valid(&self,resource:&SpeechResource)->bool {match self {
            Self::Speech(lease)=>resource.speech_valid(lease),Self::Navigation(lease)=>resource.navigation_valid(lease),
        }}
    }
    #[tokio::test]
    async fn unrelated_screen_update_merges_after_ack_and_rejected_end_is_retryable() {
        for navigation in [false,true] {
            let listener=TcpListener::bind("127.0.0.1:0").await.unwrap();
            let socket=TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();let(mut peer,_)=listener.accept().await.unwrap();
            let(r,w)=socket.into_split();let(control,_)=RtspChannel::spawn(r,w,None);
            let resource=Arc::new(SpeechResource::new(control,Arc::new(Mutex::new(Modes::box_initial())),Arc::new(AtomicBool::new(false))));
            let worker=resource.clone();let begin=tokio::spawn(async move {
                if navigation {worker.begin_navigation().await.map(TestLease::Navigation)}else{worker.begin_speech(false).await.map(TestLease::Speech)}
            });
            let incoming=request(&mut peer).await;
            assert!(resource.modes.lock().change(&Value::dict(vec![("resources",Value::array(vec![Value::dict(vec![
                ("resourceID",Value::int(1)),("transferType",Value::int(1)),("transferPriority",Value::int(500)),
                ("takeConstraint",Value::int(1000)),("borrowConstraint",Value::int(1000)),
            ])]))])));
            ack(&mut peer,&incoming,200).await;let lease=begin.await.unwrap().unwrap();
            assert!(lease.valid(&resource));assert!(!resource.modes.lock().screen_owned());
            let worker=resource.clone();let retry=lease.clone();let end=tokio::spawn(async move {retry.end(&worker).await});
            let incoming=request(&mut peer).await;ack(&mut peer,&incoming,403).await;
            assert!(!end.await.unwrap(),"refused cleanup must retain a retryable lease");assert!(lease.valid(&resource));
            let worker=resource.clone();let retry=lease.clone();let end=tokio::spawn(async move {retry.end(&worker).await});
            let incoming=request(&mut peer).await;ack(&mut peer,&incoming,200).await;
            assert!(end.await.unwrap());assert!(!lease.valid(&resource));assert!(!resource.modes.lock().screen_owned());
            // Cleanup was already completed; callers may safely retire their retained lease.
            assert!(lease.end(&resource).await);
        }
    }
    #[tokio::test]
    async fn full_navigation_snapshot_waits_for_pending_speech_borrow() {
        let (resource, mut peer) = route_fixture().await;
        let worker = resource.clone();
        let speech = tokio::spawn(async move { worker.begin_speech(false).await });
        let first = request(&mut peer).await;
        let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
        let worker = tokio::spawn({
            let (resource, shutdown) = (resource.clone(), shutdown.clone());
            async move { resource.follow_test_navigation_route(shutdown, || Some(Some(7))).await }
        });
        assert!(tokio::time::timeout(Duration::from_millis(400), peer.read_u8()).await.is_err());
        ack(&mut peer, &first, 200).await;
        let speech = speech.await.unwrap().unwrap();
        let next = request(&mut peer).await;
        assert_eq!(next.body, resource.modes.lock().navigation_begin().unwrap().0.declaration());
        ack(&mut peer, &next, 200).await;
        tokio::time::timeout(Duration::from_secs(1), async {
            while !resource.control.confirmed_navigation(7) { tokio::task::yield_now().await; }
        }).await.unwrap();
        assert!(resource.speech_valid(&speech));
        shutdown.request(false);
        worker.await.unwrap();
    }
    #[tokio::test]
    async fn speech_end_waits_for_ack_and_cannot_restore_over_receiver_take() {
        for retake in [false,true] {
            let listener=TcpListener::bind("127.0.0.1:0").await.unwrap();
            let socket=TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();let(mut peer,_)=listener.accept().await.unwrap();
            let(r,w)=socket.into_split();let(control,_)=RtspChannel::spawn(r,w,None);
            let modes=Arc::new(Mutex::new(Modes::box_initial()));let owned=Arc::new(AtomicBool::new(false));
            let resource=Arc::new(SpeechResource::new(control,modes.clone(),owned.clone()));
            let worker=resource.clone();let task=tokio::spawn(async move {worker.begin_speech(false).await});
            let incoming=request(&mut peer).await;ack(&mut peer,&incoming,200).await;
            let lease=task.await.unwrap().unwrap();assert!(resource.speech_valid(&lease));assert!(owned.load(Ordering::Acquire));
            let worker=resource.clone();let task=tokio::spawn(async move {worker.end_speech(lease).await});
            let incoming=request(&mut peer).await;
            assert!(owned.load(Ordering::Acquire),"unacknowledged end must not change the gate");
            if retake {assert!(modes.lock().change(&Value::dict(vec![("resources",Value::array(vec![Value::dict(vec![
                ("resourceID",Value::int(2)),("transferType",Value::int(1)),("transferPriority",Value::int(500)),
                ("takeConstraint",Value::int(1000)),("borrowConstraint",Value::int(1000)),
            ])]))])));}
            ack(&mut peer,&incoming,200).await;task.await.unwrap();
            assert!(!owned.load(Ordering::Acquire));assert!(!modes.lock().audio_owned());
            let speech=modes.lock().snapshot().get("appStates").unwrap().as_array().unwrap()[0].clone();
            assert_eq!(speech.get("entity").and_then(Value::as_int),Some(if retake {1}else{0}));
        }
    }
    #[tokio::test]
    async fn end_after_receiver_audio_take_clears_only_our_speech_and_allows_next_reply() {
        let listener=TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket=TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();let(mut peer,_)=listener.accept().await.unwrap();
        let(r,w)=socket.into_split();let(control,_)=RtspChannel::spawn(r,w,None);
        let modes=Arc::new(Mutex::new(Modes::box_initial()));
        let resource=Arc::new(SpeechResource::new(control,modes.clone(),Arc::new(AtomicBool::new(false))));
        let worker=resource.clone();let task=tokio::spawn(async move {worker.begin_speech(false).await});
        let incoming=request(&mut peer).await;ack(&mut peer,&incoming,200).await;let lease=task.await.unwrap().unwrap();
        assert!(modes.lock().change(&Value::dict(vec![("resources",Value::array(vec![Value::dict(vec![
            ("resourceID",Value::int(2)),("transferType",Value::int(1)),("transferPriority",Value::int(500)),
            ("takeConstraint",Value::int(1000)),("borrowConstraint",Value::int(100)),
        ])]))])));assert!(!resource.speech_valid(&lease));
        let worker=resource.clone();let task=tokio::spawn(async move {worker.end_speech(lease).await});
        let incoming=request(&mut peer).await;let declaration=bplist::parse(&incoming.body).unwrap();
        let params=declaration.get("params").unwrap();
        assert_eq!(params.get("resources").unwrap().as_array().unwrap()[1].get("entity").and_then(Value::as_int),Some(2));
        assert_eq!(params.get("appStates").unwrap().as_array().unwrap()[0].get("entity").and_then(Value::as_int),Some(0));
        ack(&mut peer,&incoming,200).await;task.await.unwrap();assert!(!modes.lock().audio_owned());
        let worker=resource.clone();let task=tokio::spawn(async move {worker.begin_speech(false).await});
        let incoming=request(&mut peer).await;ack(&mut peer,&incoming,200).await;
        assert!(resource.speech_valid(&task.await.unwrap().unwrap()));
    }
    #[tokio::test]
    async fn speech_and_navigation_wait_for_business_ack_and_receiver_epochs() {
        for navigation in [false,true] {for (status,retake,business) in [(200,false,0),(403,false,0),(200,false,1),(200,true,0)] {
            let listener=TcpListener::bind("127.0.0.1:0").await.unwrap();
            let socket=TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();let(mut peer,_)=listener.accept().await.unwrap();
            let(r,w)=socket.into_split();let(control,_)=RtspChannel::spawn(r,w,None);
            let modes=Arc::new(Mutex::new(Modes::box_initial()));let owned=Arc::new(AtomicBool::new(false));
            let resource=Arc::new(SpeechResource::new(control,modes.clone(),owned.clone()));
            let worker=resource.clone();let task=tokio::spawn(async move {
                if navigation {worker.begin_navigation().await.map(|_|())} else {worker.begin_speech(false).await.map(|_|())}
            });
            let incoming=request(&mut peer).await;
            assert!(!owned.load(Ordering::Acquire));assert!(!modes.lock().audio_owned());
            let declaration=bplist::parse(&incoming.body).unwrap();assert_eq!(declaration.get("type").and_then(Value::as_str),Some("modesChanged"));
            if retake {assert!(modes.lock().change(&Value::dict(vec![("appStates",Value::array(vec![Value::dict(vec![
                ("appStateID",Value::int(if navigation{3}else{1})),
                (if navigation{"state"}else{"speechMode"},if navigation{Value::Bool(true)}else{Value::int(2)}),
            ])]))])));}
            let body=bplist::encode(&Value::dict(vec![("status",Value::int(business))]));
            let header=format!("RTSP/1.0 {status} Response\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n",incoming.cseq().unwrap(),body.len());
            peer.write_all(header.as_bytes()).await.unwrap();peer.write_all(&body).await.unwrap();
            let allowed=status==200 && business==0 && !retake;
            assert_eq!(task.await.unwrap().is_some(),allowed);
            assert_eq!(owned.load(Ordering::Acquire),allowed && !navigation);
            assert_eq!(modes.lock().audio_owned(),allowed && !navigation);
        }}
    }
    #[test] fn malformed_and_refused_business_replies_cannot_commit() {
        assert!(response_accepted(200,&[]));assert!(!response_accepted(500,&[]));
        assert!(!response_accepted(200,b"not a plist"));
        assert!(!response_accepted(200,&bplist::encode(&Value::dict(vec![("status",Value::str("0"))]))));
    }
}
