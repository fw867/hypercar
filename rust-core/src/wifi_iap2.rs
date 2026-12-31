//! Reliable iAP2 bytes through RTSP commands or the negotiated DiPlay data stream.
//! A generation guard prevents an old Kotlin worker writing into a new CarPlay session.
use std::collections::{BTreeMap, HashMap, VecDeque};
use std::sync::{Arc, Weak, atomic::{AtomicBool, AtomicU64, Ordering}};
use std::time::Duration;
use once_cell::sync::Lazy;
use parking_lot::Mutex;
use tokio::sync::{mpsc, watch, Notify};
use crate::{bplist::{self, Value}, rtsp::RtspChannel, shutdown::EngineShutdown};

#[derive(Default)]
struct Handoff {
    ccnc_wheel: Option<CcncWheel>,
    id: u64, ready: bool, health: Option<std::time::Instant>, ready_token: u64, phase: String,
    // The RTSP socket outlives a DETECT restart. Bluetooth retirement on NBT
    // also needs a successful poll initiated on this logical iAP2 link.
    nbt_feedback: Option<std::time::Instant>,
    rejected: bool,
    tunnel_recovering: bool,
    tunnel_reset_cutoff: Option<u64>,
    event_packets: u64, event_bytes: u64, control_packets: u64, control_bytes: u64,
    rtsp_owner: Option<u64>,
    startup_detect: Option<StartupDetect>,
    // True once the cancellation has already been reported to the link engine.
    cancelled_writes: HashMap<u64, bool>,
    started_cancellable: Option<u64>,
    completed_cancellable: u64,
    writes: Vec<i64>,
    hud_replay: HudReplayHistory,
    started_hud_ticket: Option<u64>,
    ingress: BTreeMap<u64, RestartFence>,
    next_ingress: u64,
    link_ingress: LinkIngress,
    link_established: bool,
    link_previously_established: bool,
    written_syn_ack: u64,
    channel: Weak<RtspChannel>,
    shutdown: Weak<EngineShutdown>,
}

#[derive(Clone, Copy)]
struct HudReplay {
    route: u64,
    bit: Option<usize>,
    grant: Option<u64>,
}

impl HudReplay {
    fn new(route: u64, component: u16, message: u16, maneuver_index: u8) -> Option<Self> {
        let offset = match (message, maneuver_index) {
            (0x5202, 0) => 0,
            (0x5201, 0) => 1,
            (0x5204, 0) => 2,
            (0x5202, 1) => 3,
            _ => return None,
        };
        (route != 0).then_some(Self { route, bit: Some(usize::from(component) * 4 + offset), grant: None })
    }
}

#[derive(Default)]
struct HudReplayHistory {
    route: u64,
    words: Vec<u64>,
}

impl HudReplayHistory {
    fn written(&self, replay: HudReplay) -> bool {
        let Some(bit) = replay.bit else { return false; };
        replay.route < self.route || (replay.route == self.route &&
            self.words.get(bit / 64).is_some_and(|word| word & (1 << (bit % 64)) != 0))
    }

    fn record(&mut self, replay: HudReplay) {
        let Some(bit) = replay.bit else { return; };
        if self.written(replay) { return; }
        if replay.route > self.route {
            self.route = replay.route;
            self.words.clear();
        }
        let word = bit / 64;
        if word >= self.words.len() { self.words.resize(word + 1, 0); }
        self.words[word] |= 1 << (bit % 64);
    }
}
#[derive(Default)]
struct StartupDetect {
    screen_setup_seen: bool,
    peer_syn_seen: bool,
    queued: bool,
}

#[derive(Clone, Copy, Default)]
struct RestartFence {
    reset: bool,
    established_only: bool,
    reply: bool,
}

#[derive(Default)]
struct LinkIngress {
    // Each RTSP reader has its own ordered byte stream. Link identity is shared.
    partial: [Vec<u8>; 2],
    retired_suffix: [usize; 2],
    candidate_headers: [VecDeque<usize>; 2],
    peer_syn: Option<PeerSyn>,
    peer_syn_ticket: u64,
}

#[derive(PartialEq, Eq)]
struct PeerSyn {
    sequence: u8,
    offer: Vec<u8>,
}

impl PeerSyn {
    fn parse(sequence: u8, payload: &[u8]) -> Option<Self> {
        // Match Iap2LinkEngine.SynchronizationPayload.decode, including its
        // ignored link-session alias, so a retransmission compares the same way.
        if !(13..=778).contains(&payload.len()) || (payload.len() - 10) % 3 != 0 ||
            payload[0] != 1 || !(1..=127).contains(&payload[1]) || u16::from_be_bytes([payload[2], payload[3]]) < 24 {
            return None;
        }
        let mut offer = payload[..10].to_vec();
        let mut seen = [false; 256];
        let mut control = false;
        for session in payload[10..].chunks_exact(3) {
            let (id, kind) = (session[0], session[1]);
            if seen[usize::from(id)] || (kind == 0 && (id == 0 || control)) { return None; }
            seen[usize::from(id)] = true;
            control |= kind == 0;
            if id != 0 { offer.extend_from_slice(session); }
        }
        control.then_some(Self { sequence, offer })
    }
}

impl LinkIngress {
    // The command and event sockets may split a restart between two POSTs.
    // Delay only NBT Bluetooth retirement, never ordinary iAP2 output. Inspect
    // the pending frame prefix, not possible marker bytes inside its payload.
    fn possible_restart(&self) -> bool {
        self.partial.iter().any(|bytes| {
            !bytes.is_empty() && (DETECT.starts_with(bytes) ||
                bytes.starts_with(&[0xff, 0x5a]) && bytes.get(4).is_none_or(|&ctl| matches!(ctl, 0x10 | 0x80)))
        })
    }

    fn retire_partial(&mut self, event: bool) {
        let lane = usize::from(event);
        self.candidate_headers[lane].clear();
        let partial = &mut self.partial[lane];
        if partial.len() >= 9 && partial.starts_with(&[0xff, 0x5a]) && Self::checksum_valid(&partial[..9]) {
            self.retired_suffix[lane] = usize::from(u16::from_be_bytes([partial[2], partial[3]])).saturating_sub(partial.len());
        }
        partial.clear();
    }

    fn register(&mut self, ticket: u64, event: bool, bytes: &[u8], defer_initial_detect: bool) -> RestartFence {
        const HEADER: usize = 9;
        let mut fence = RestartFence::default();
        // A checked FF5A header delimits the entire record even when its body
        // is invalid. Retain at most one incomplete 16-bit-length frame.
        let lane = usize::from(event);
        let remaining = &mut self.retired_suffix[lane];
        let partial = &mut self.partial[lane];
        let candidates = &mut self.candidate_headers[lane];
        if *remaining != 0 && bytes.first() == Some(&0xff) { candidates.push_back(partial.len()); }
        partial.extend_from_slice(bytes);
        let mut offset = 0;
        if *remaining != 0 {
            // A bare Detect (or its prefix) can be file data. Only a checked
            // replacement header at the boundary can supersede the old length.
            while let Some(&start) = candidates.front() {
                if start >= *remaining { break; }
                let data = &partial[start..];
                if data == [0xff] || data.starts_with(&[0xff, 0x5a]) {
                    if data.len() < HEADER {
                        partial.drain(..start);
                        *remaining -= start;
                        for candidate in candidates { *candidate -= start; }
                        return fence;
                    }
                    if u16::from_be_bytes([data[2], data[3]]) >= HEADER as u16 && Self::checksum_valid(&data[..HEADER]) {
                        offset = start;
                        *remaining = 0;
                        break;
                    }
                }
                candidates.pop_front();
            }
            candidates.clear();
            if *remaining != 0 {
                offset = (*remaining).min(partial.len());
                *remaining -= offset;
            }
        }
        while offset < partial.len() {
            let data = &partial[offset..];
            if data[0] != 0xff {
                offset += 1;
            } else if data.len() == 1 {
                break;
            } else if data[1] == DETECT[1] {
                if data.len() < DETECT.len() { break; }
                if !data.starts_with(&DETECT) {
                    offset += 1;
                    continue;
                }
                if self.peer_syn.is_some() {
                    if defer_initial_detect {
                        fence.established_only = true;
                    } else {
                        self.peer_syn = None;
                        fence.reset = true;
                    }
                }
                offset += DETECT.len();
            } else if data[1] == 0x5a {
                if data.len() < HEADER { break; }
                let length = usize::from(u16::from_be_bytes([data[2], data[3]]));
                if length < HEADER || !Self::checksum_valid(&data[..HEADER]) {
                    offset += 1;
                    continue;
                }
                if data.len() < length { break; }
                if data[7] == 0 {
                    match data[4] {
                        0x10 if length == HEADER && self.peer_syn.take().is_some() => fence.reset = true,
                        0x80 if (HEADER + 14..=HEADER + 779).contains(&length) &&
                            Self::checksum_valid(&data[HEADER..length]) => {
                            if let Some(syn) = PeerSyn::parse(data[5], &data[HEADER..length - 1]) {
                                self.peer_syn_ticket = ticket;
                                if self.peer_syn.as_ref() != Some(&syn) {
                                    fence.established_only = true;
                                    self.peer_syn = Some(syn);
                                }
                            }
                        }
                        _ => {}
                    }
                }
                offset += length;
            } else {
                offset += 1;
            }
        }
        partial.drain(..offset);
        fence
    }

    fn checksum_valid(bytes: &[u8]) -> bool {
        bytes.iter().copied().fold(0u8, u8::wrapping_add) == 0
    }
}

#[derive(Clone, Copy)]
pub(crate) struct TransportReadiness {
    generation: u64,
    ready: bool,
}

impl Handoff {
    fn silent_peer(&self, id: u64) -> bool {
        id != 0 && self.id == id && self.rtsp_owner == Some(id) && self.next_ingress == 0 &&
            !self.ready && !self.rejected && !self.link_previously_established &&
            matches!(self.phase.as_str(), "" | "WAIT_PEER" | "WAIT_PEER_LONG")
    }

    fn new_session(id: u64) -> Self {
        Self { id, rtsp_owner: Some(id), ..Self::default() }
    }
    fn clear_writer(&mut self, id: u64) {
        if self.id == id {
            // The RTSP readers can observe EOF after the iAP writer has exited.
            *self = Self { rtsp_owner: self.rtsp_owner, ..Self::default() };
        }
    }
    fn take_rtsp_end(&mut self, id: u64) -> bool {
        if self.rtsp_owner != Some(id) { return false; }
        self.rtsp_owner = None;
        self.health = None;
        self.nbt_feedback = None;
        true
    }

    fn readiness(&self, id: u64) -> Option<TransportReadiness> {
        (self.id == id && self.rtsp_owner == Some(id)).then_some(TransportReadiness {
            generation: self.ready_token,
            ready: self.ready && !self.restart_pending(),
        })
    }

    fn restart_pending(&self) -> bool {
        self.ingress.values().any(|fence| fence.reset || (fence.established_only && self.link_established))
    }

    fn note_established(&mut self) {
        self.link_established = true;
        self.link_previously_established = true;
    }

    #[cfg(test)]
    fn register_ingress(&mut self, event: bool, data: &[u8]) -> u64 {
        self.register_packet(event, data, false, None)
    }

    fn register_packet(&mut self, event: bool, data: &[u8], standalone: bool, reply_generation: Option<u64>) -> u64 {
        // The ingress fence only guards an existing SYN. A late echo during the
        // first SYN/ACK must not retire it, even after MIB3 screen SETUP.
        let defer_initial_detect = self.startup_detect.is_some() && !self.link_previously_established;
        self.next_ingress += 1;
        // Separate whole records share link identity, never the unfinished bytes
        // of either iAPSendMessage request stream.
        let fence = if standalone {
            let mut packet = LinkIngress {
                peer_syn: self.link_ingress.peer_syn.take(),
                peer_syn_ticket: self.link_ingress.peer_syn_ticket,
                ..LinkIngress::default()
            };
            let fence = packet.register(self.next_ingress, event, data, defer_initial_detect);
            self.link_ingress.peer_syn = packet.peer_syn;
            self.link_ingress.peer_syn_ticket = packet.peer_syn_ticket;
            fence
        } else {
            self.link_ingress.register(self.next_ingress, event, data, defer_initial_detect)
        };
        if fence.reset || (fence.established_only && self.link_established) {
            self.link_ingress.retire_partial(!event);
            if standalone { self.link_ingress.retire_partial(event); }
        }
        self.ingress.insert(self.next_ingress, RestartFence { reply: reply_generation.is_some(), ..fence });
        self.next_ingress
    }

    fn ingress_fence(&self, through: u64) -> u64 {
        if through == 0 {
            return self.ingress.last_key_value().map_or(0, |(&ticket, _)| ticket);
        }
        if self.ingress.first_key_value().is_some_and(|(&ticket, _)| ticket <= through) { through } else { 0 }
    }
}
#[derive(Clone, Copy)]
struct CcncWheel {
    gear: u8,
    speed: f64,
    received_ms: u64,
}

impl Handoff {
    fn update_ccnc_wheel(&mut self, id: u64, generation: u64, gear: i32, speed: f64, received_ms: i64) {
        if id == 0 || self.id != id || self.rtsp_owner != Some(id) || self.ready_token != generation { return; }
        if gear == 0 {
            self.ccnc_wheel = None;
        } else if let Ok(gear @ (b'P' | b'R' | b'N' | b'D')) = u8::try_from(gear) {
            if speed.is_finite() && speed >= 0.0 && received_ms > 0 &&
                !self.ccnc_wheel.is_some_and(|last| last.received_ms > received_ms as u64) {
                self.ccnc_wheel = Some(CcncWheel { gear, speed, received_ms: received_ms as u64 });
            }
        }
    }

    fn ccnc_parking_blocked(&self, id: u64, now_ms: u64) -> bool {
        // PASCD is optional. Never inherit another session's gear or wait on stale data.
        self.id == id && self.rtsp_owner == Some(id) && self.ccnc_wheel.is_some_and(|s| {
            now_ms.checked_sub(s.received_ms).is_some_and(|age| age < 5_000) &&
                (s.gear == b'R' || (matches!(s.gear, b'D' | b'N') && s.speed < 2.7))
        })
    }
}

pub(crate) fn update_ccnc_wheel(id: u64, generation: u64, gear: i32, speed: f64, received_ms: i64) {
    HANDOFF.lock().update_ccnc_wheel(id, generation, gear, speed, received_ms);
}

pub(crate) fn ccnc_parking_blocked(id: u64) -> bool {
    HANDOFF.lock().ccnc_parking_blocked(id, crate::timing::monotonic_nanos() / 1_000_000)
}

// Keep PASCD updates serialized with just the nonblocking SETUP prefix, never
// with a socket wait. A different live link cannot authorize an old session.
pub(crate) fn while_ccnc_parking_clear<T>(id: u64, write: impl FnOnce() -> T) -> Option<T> {
    let link = HANDOFF.lock();
    if id != 0 && link.rtsp_owner.is_some_and(|owner| owner != id) { return None; }
    (!link.ccnc_parking_blocked(id, crate::timing::monotonic_nanos() / 1_000_000)).then(write)
}

static HANDOFF: Lazy<Mutex<Handoff>> = Lazy::new(|| Mutex::new(Handoff::default()));
// Control and event readers must register tickets in the same order as their JNI deliveries.
static WRITE_CHANGED: Lazy<watch::Sender<u64>> = Lazy::new(|| watch::channel(0).0);
fn wake_writer() { WRITE_CHANGED.send_modify(|value| *value = value.wrapping_add(1)); }
pub fn take_rtsp_end(id: u64) -> bool {
    let ended = HANDOFF.lock().take_rtsp_end(id);
    if ended { wake_writer(); }
    ended
}
pub fn is_active(id: u64) -> bool { HANDOFF.lock().id == id }
pub(crate) fn silent_peer(id: u64) -> bool { HANDOFF.lock().silent_peer(id) }
/// A DETECT restart can keep the same RTSP owner. Bind both the initial proof
/// and the later pin write to the logical link seen after RECORD.
#[derive(Clone, Copy)]
pub(crate) struct PairingLink {
    pub(crate) id: u64,
    generation: u64,
}

impl PairingLink {
    pub(crate) fn capture(id: u64) -> Option<Self> {
        let view = transport_readiness(id)?;
        Some(Self { id, generation: view.generation })
    }

    pub(crate) fn ready(self) -> bool { barrier_reached(self.id, self.generation) }

    pub(crate) async fn wait_ready(self, stop: Arc<Notify>, budget: Duration) -> bool {
        wait_ready_barrier(
            || transport_readiness(self.id).is_some_and(|view| view.generation == self.generation),
            || self.ready(), stop, budget,
        ).await
    }

    fn nbt_retirement_ready(self, state: &Handoff) -> bool {
        state.readiness(self.id).is_some_and(|view| view.generation == self.generation &&
            healthy_transport(view, state.nbt_feedback) && !state.link_ingress.possible_restart())
    }

    pub(crate) fn observe_feedback(self, healthy: bool) {
        let mut state = HANDOFF.lock();
        if state.id != self.id || state.rtsp_owner != Some(self.id) { return; }
        // Keep the existing RTSP liveness window for ordinary disconnects.
        // A rejected/timed-out poll must immediately withdraw a queued NBT handoff.
        let received = healthy.then(std::time::Instant::now);
        if healthy { state.health = received; }
        if state.ready_token == self.generation {
            state.nbt_feedback = received;
        }
    }

    pub(crate) async fn wait_for_retirement(self, stop: Arc<Notify>) -> Option<u64> {
        let current = || transport_readiness(self.id).is_some_and(|view| view.generation == self.generation);
        wait_ready_barrier(current, || self.nbt_retirement_ready(&HANDOFF.lock()), stop, Duration::from_secs(15))
            .await.then_some(self.generation)
    }

    // Called under the RTSP session lock, after Android proof verification.
    pub(crate) fn commit<T>(self, silent: bool, write: impl FnOnce() -> T) -> Option<T> {
        let state = HANDOFF.lock();
        let view = state.readiness(self.id)?;
        if view.generation != self.generation || state.rejected || state.tunnel_recovering { return None; }
        let valid = if silent { state.silent_peer(self.id) } else { view.ready };
        valid.then(write)
    }
}
pub(crate) fn while_rtsp_live<T>(id: u64, run: impl FnOnce() -> T) -> Option<T> {
    let state = HANDOFF.lock();
    (state.id == id && state.rtsp_owner == Some(id)).then(run)
}

// An overflow or a stopped writer revokes all link traffic immediately. Only
// the confirmed type 130 allocation can still be retired on its original RTSP
// session. Hold the owner check through the first write, just as for SETUP.
pub(crate) fn while_nbt_cleanup_owned<T>(id: u64, write: impl FnOnce() -> T) -> Option<T> {
    let state = HANDOFF.lock();
    (id != 0 && state.rtsp_owner == Some(id)).then(write)
}

// nbt-aacp can start command transport instead. Serialize the last check
// before SETUP with ingress registration, including while queued for RTSP.
pub(crate) fn while_nbt_setup_allowed<T>(id: u64, write: impl FnOnce() -> T) -> Option<T> {
    let state = HANDOFF.lock();
    state.readiness(id)?;
    let silent = match state.tunnel_reset_cutoff {
        Some(cutoff) => !state.ready && state.next_ingress == cutoff,
        None => state.silent_peer(id),
    };
    (silent && !state.tunnel_recovering).then(write)
}
pub fn set_phase(id: u64, phase: &str) {
    if !matches!(phase,"WAIT_PEER"|"WAIT_PEER_LONG"|"LINK"|"IDENTIFICATION"|"CERTIFICATE"|"CHALLENGE"|"READY_PENDING"|"READY_BARRIER_QUEUED"|"FAILED"|"STOPPED") { return; }
    let mut s=HANDOFF.lock(); if s.id==id { s.phase=phase.into(); }
}
impl Handoff {
    // A DETECT or the first ingress byte can be pending before the worker
    // updates its phase. Sample the phase and both fences under the same lock.
    fn diagnostic_phase(&self, id: u64) -> (String, Option<u64>, bool) {
        if id == 0 { return ("WAIT_SESSION".into(), None, false); }
        if self.id != id { return ("STOPPED".into(), None, false); }
        if let Some(view) = self.readiness(id).filter(|view| view.ready) {
            return ("READY_TRANSPORT".into(), Some(view.generation), false);
        }
        let phase = if self.phase.is_empty() { "WAIT_PEER" } else { self.phase.as_str() };
        (phase.into(), None, phase == "WAIT_PEER_LONG" && self.silent_peer(id))
    }
}

pub(crate) fn diagnostic_phase(id: u64) -> (String, Option<u64>, bool) {
    HANDOFF.lock().diagnostic_phase(id)
}
pub fn phase(id: u64) -> String { diagnostic_phase(id).0 }

fn transport_state(id: Option<u64>) -> Option<(TransportReadiness, Option<std::time::Instant>)> {
    let (view, channel) = {
        let state = HANDOFF.lock();
        ((state.readiness(id.unwrap_or(state.id))?, state.health), state.channel.upgrade())
    };
    // RTSP gates take the session lock before HANDOFF. Read the channel after releasing HANDOFF.
    if channel.is_some_and(|channel| !channel.session_is_live()) { return None; }
    Some(view)
}

pub(crate) fn transport_readiness(id: u64) -> Option<TransportReadiness> {
    transport_state(Some(id)).map(|(readiness, _)| readiness)
}

pub(crate) fn transport_ready(id: u64) -> bool {
    transport_readiness(id).is_some_and(|state| state.ready)
}

pub(crate) fn barrier_reached(id: u64, generation: u64) -> bool {
    transport_readiness(id).is_some_and(|state| state.generation == generation && state.ready)
}

/// Bracket one attempt, so a reset followed by rapid reauthentication remains observable.
pub(crate) async fn watch_media_attempt<T>(snapshot: impl Fn() -> Option<TransportReadiness>,
    attempt: impl std::future::Future<Output = T>) -> (T, bool) {
    let before = snapshot();
    let result = attempt.await;
    let crossed_readiness = before.zip(snapshot()).is_some_and(|(before, after)|
        !before.ready || !after.ready || before.generation != after.generation);
    (result, crossed_readiness)
}
/// Readiness is a local write barrier, not certificate/signature verification.
pub async fn wait_transport_ready(id: u64, stop: Arc<Notify>, budget: Duration) -> bool {
    wait_ready_barrier(||transport_readiness(id).is_some(), ||transport_ready(id), stop, budget).await
}
async fn wait_ready_barrier(current:impl Fn()->bool, ready:impl Fn()->bool, stop:Arc<Notify>, budget:Duration)->bool {
    let deadline=tokio::time::sleep(budget);tokio::pin!(deadline);
    let mut tick=tokio::time::interval(Duration::from_millis(25));
    loop {
        tokio::select! {
            biased;
            _=stop.notified()=>return false,
            _=&mut deadline=>return false,
            _=tick.tick()=>{
                if !current() {return false;}
                if ready() {return true;}
            }
        }
    }
}
pub fn mark_ready(id: u64, ready: bool) -> bool {
    mark_ready_generation(id, None, ready)
}

pub fn mark_ready_generation(id: u64, generation: Option<u64>, ready: bool) -> bool {
    let token = {
        let mut state = HANDOFF.lock();
        if id == 0 || state.id != id || generation.is_some_and(|expected| state.ready_token != expected) {
            return false;
        }
        if !ready {
            state.ready = false;
            state.nbt_feedback = None;
            if state.rejected && state.ingress.get(&state.link_ingress.peer_syn_ticket).is_none_or(|pending| pending.reply) {
                // Only a pending inbound SYN can be adopted by the replacement.
                // A SYN in a reply is tied to the rejected generation.
                state.link_ingress.peer_syn = None;
            }
            state.rejected = false;
            state.link_established = false;
            state.ready_token = state.ready_token.wrapping_add(1);
            state.ccnc_wheel = None;
            state.cancelled_writes.clear();
            state.started_cancellable = None;
            state.completed_cancellable = 0;
            state.writes.clear();
            state.started_hud_ticket = None;
            state.written_syn_ack = 0;
            drop(state);
            wake_writer();
            return true;
        }
        if state.rtsp_owner != Some(id) || state.rejected || state.tunnel_recovering { return false; }
        state.note_established();
        state.ready_token
    };
    // FIFO barrier: only become transport-ready after earlier authentication/greeting writes.
    OUTPUT.lock().as_ref().filter(|(current,_)| *current == id)
        .is_some_and(|(_,tx)| tx.try_send(Outbound::Ready(token)).is_ok())
}
fn ready_written(id: u64, token: u64) -> bool {
    let reached_at = {
        let mut state = HANDOFF.lock();
        if !write_is_current(&state, id, token, false) { return false; }
        state.note_established();
        if state.restart_pending() { return false; }
        state.ready = true;
        crate::timing::monotonic_nanos() / 1_000_000
    };
    crate::emit_hid_log(&format!("HFP-NATIVE: wifi_iap2_ready mono_ms={reached_at} iap={id} generation={token}"));
    crate::emit_log(&format!("WIFI-IAP#{id}: READY transport barrier reached (peer authentication acceptance is separate)"));
    true
}
#[cfg(test)]
pub fn feedback(id: u64, healthy: bool) {
    if let Some(link) = PairingLink::capture(id) { link.observe_feedback(healthy); }
}
pub fn can_keep_session() -> bool {
    can_keep(None)
}
pub fn can_keep_generation(id: u64) -> bool {
    can_keep(Some(id))
}
fn can_keep(id: Option<u64>) -> bool {
    transport_state(id).is_some_and(|(view, health)| healthy_transport(view, health))
}
fn healthy_transport(view: TransportReadiness, health: Option<std::time::Instant>) -> bool {
    view.ready && health.is_some_and(|t| t.elapsed() < Duration::from_secs(5))
}

// The receiver can retire RFCOMM immediately on reading disableBluetooth. Require the
// same evidence used by the ACL-disconnect path, including a recent successful feedback.
pub(crate) async fn wait_for_retirement(id: u64, stop: Arc<Notify>) -> Option<u64> {
    if !wait_ready_barrier(|| transport_readiness(id).is_some(), || can_keep_generation(id),
        stop, Duration::from_secs(15)).await { return None; }
    let (view, health) = transport_state(Some(id))?;
    healthy_transport(view, health).then_some(view.generation)
}

pub(crate) fn while_retirement_ready<T>(id: u64, generation: u64, write: impl FnOnce() -> T) -> Option<T> {
    // Called with the control session lock held. Do not re-enter it via transport_state.
    let state = HANDOFF.lock();
    let view = state.readiness(id)?;
    (view.generation == generation && healthy_transport(view, state.health)).then(write)
}
fn clear_handoff(id: u64) { HANDOFF.lock().clear_writer(id); wake_writer(); }

pub fn ingress_summary(id: u64) -> String {
    let s=HANDOFF.lock();
    if s.id!=id { return "ingress=stale".into(); }
    format!("ingress_event={}/{}B ingress_control={}/{}B",s.event_packets,s.event_bytes,s.control_packets,s.control_bytes)
}

/// A valid transport command may carry empty Data; the box acknowledges it as a no-op.
pub fn command_data(command: &Value) -> Option<&[u8]> {
    if command.get("type").and_then(Value::as_str)!=Some("iAPSendMessage") { return None; }
    command.get("params").and_then(|p|p.get("data")).and_then(Value::as_bytes)
        .filter(|b| b.len()<=65535)
}

/// Only nonempty bytes can enter the link parser; empty commands do not start authentication.
pub fn command_bytes(command: &Value) -> Option<&[u8]> {
    command_data(command).filter(|b| !b.is_empty())
}

/// A reply or a standalone transport packet must be self-contained. Never
/// resync on a marker inside malformed payload or borrow a subsequent suffix.
pub(crate) fn valid_link_payload(mut bytes: &[u8]) -> bool {
    const HEADER: usize = 9;
    if bytes.is_empty() || bytes.len() > u16::MAX as usize { return false; }
    while !bytes.is_empty() {
        if let Some(rest) = bytes.strip_prefix(&DETECT) {
            bytes = rest;
            continue;
        }
        if bytes.len() < HEADER || !bytes.starts_with(&[0xff, 0x5a]) { return false; }
        let length = usize::from(u16::from_be_bytes([bytes[2], bytes[3]]));
        if length < HEADER || length == HEADER + 1 || length > bytes.len() ||
            !LinkIngress::checksum_valid(&bytes[..HEADER]) || !LinkIngress::checksum_valid(&bytes[HEADER..length]) {
            return false;
        }
        bytes = &bytes[length..];
    }
    true
}

struct IngressFrame {
    event: bool, bytes: Vec<u8>, ticket: u64, written_syn_ack: u64, count: u64,
    received_at_ms: u64, standalone: bool, reply_generation: Option<u64>,
}

impl IngressFrame {
    fn register(&mut self, handoff: &mut Handoff) {
        // Publish the arrival time with its ticket so expiry cannot race an unregistered timestamp.
        self.received_at_ms = crate::timing::monotonic_nanos() / 1_000_000;
        self.ticket = handoff.register_packet(self.event, &self.bytes, self.standalone, self.reply_generation);
        self.written_syn_ack = handoff.written_syn_ack;
        let (count, bytes) = if self.event {
            (&mut handoff.event_packets, &mut handoff.event_bytes)
        } else {
            (&mut handoff.control_packets, &mut handoff.control_bytes)
        };
        *count += 1;
        *bytes += self.bytes.len() as u64;
        self.count = *count;
    }
}

/// Both RTSP readers register and enqueue link bytes in the same order.
#[derive(Default)]
pub(crate) struct Ingress {
    state: Mutex<IngressQueue>,
    wake: Notify,
}

#[derive(Default)]
struct IngressQueue {
    owner: Option<u64>,
    stopped: bool,
    overflow: bool,
    frames: VecDeque<IngressFrame>,
}

struct StandaloneSource {
    id: u64,
    generation: u64,
    reply: bool,
}

impl Ingress {
    // Same lock order as enqueue. If the queue overflowed, even a reset that
    // could not get an ingress ticket must block the old handoff immediately.
    pub(crate) fn while_nbt_retirement_ready<T>(&self, link: PairingLink, write: impl FnOnce() -> T) -> Option<T> {
        let ingress = self.state.lock();
        if ingress.owner != Some(link.id) || ingress.stopped || ingress.overflow { return None; }
        let state = HANDOFF.lock();
        link.nbt_retirement_ready(&state).then(write)
    }

    pub(crate) fn queue(&self, event: bool, bytes: &[u8]) {
        self.enqueue(event, bytes, None);
    }

    pub(crate) fn queue_link_payload(&self, id: u64, generation: u64, event: bool, bytes: &[u8]) -> bool {
        self.queue_complete(StandaloneSource { id, generation, reply: true }, event, bytes)
    }

    pub(crate) fn queue_tunnel_payload(&self, id: u64, generation: u64, bytes: &[u8]) -> bool {
        self.queue_complete(StandaloneSource { id, generation, reply: false }, false, bytes)
    }

    fn queue_complete(&self, source: StandaloneSource, event: bool, bytes: &[u8]) -> bool {
        if !valid_link_payload(bytes) { return false; }
        let (channel, shutdown) = {
            let state = HANDOFF.lock();
            if !write_is_current(&state, source.id, source.generation, false) { return false; }
            (state.channel.upgrade(), state.shutdown.upgrade())
        };
        let (Some(channel), Some(shutdown)) = (channel, shutdown) else { return false; };
        // Same lock order as the writer. Recheck the owner and generation in
        // the critical section that assigns the ingress ticket.
        shutdown.while_running(|| channel.while_session_live(||
            self.enqueue(event, bytes, Some(source))
        )).flatten() == Some(true)
    }

    fn enqueue(&self, event: bool, bytes: &[u8], source: Option<StandaloneSource>) -> bool {
        let mut ingress = self.state.lock();
        if ingress.stopped || ingress.overflow { return false; }
        let mut bound = ingress.owner.map(|id| (id, HANDOFF.lock()));
        if bound.as_ref().is_some_and(|(id, state)|
            state.id != *id || state.rtsp_owner != Some(*id) || state.tunnel_recovering) {
            return false;
        }
        if let Some(source) = &source {
            let Some((owner, state)) = &bound else { return false; };
            // A reply belongs to an earlier outgoing POST. A tunnel record is
            // fresh inbound traffic and a SYN may immediately follow DETECT.
            if *owner != source.id || !write_is_current(state, source.id, source.generation, false) ||
                (source.reply && state.restart_pending()) {
                return false;
            }
        }
        let full = ingress.frames.len() >= 64;
        if full {
            ingress.overflow = true;
        } else {
            let mut frame = IngressFrame { event, bytes: bytes.to_vec(), ticket: 0, written_syn_ack: 0, count: 0,
                received_at_ms: 0, standalone: source.is_some(),
                reply_generation: source.filter(|s| s.reply).map(|s| s.generation) };
            if let Some((_, handoff)) = &mut bound {
                frame.register(handoff);
            }
            ingress.frames.push_back(frame);
        }
        drop(bound);
        drop(ingress);
        wake_writer();
        self.wake.notify_one();
        !full
    }

    fn bind(&self, id: u64) {
        let mut ingress = self.state.lock();
        if ingress.owner.is_some() || ingress.stopped {
            ingress.frames.clear();
            ingress.overflow = false;
        }
        ingress.owner = Some(id);
        ingress.stopped = false;
        let mut handoff = HANDOFF.lock();
        if handoff.id == id && handoff.rtsp_owner == Some(id) {
            for frame in &mut ingress.frames { frame.register(&mut handoff); }
        }
    }

    fn set_tunnel_recovering(&self, id: u64, recovering: bool) -> bool {
        let mut ingress = self.state.lock();
        let mut state = HANDOFF.lock();
        if ingress.owner != Some(id) || ingress.stopped || state.id != id || state.rtsp_owner != Some(id) {
            return false;
        }
        state.tunnel_recovering = recovering;
        if recovering {
            state.ready = false;
            state.rejected = true; // Reuse the Kotlin link reset and require fresh peer synchronization.
            state.tunnel_reset_cutoff = Some(state.next_ingress);
            state.link_ingress = LinkIngress::default();
            for frame in ingress.frames.drain(..) {
                state.ingress.remove(&frame.ticket);
            }
        }
        drop(state);
        drop(ingress);
        wake_writer();
        true
    }

    fn close(&self, id: u64) {
        let mut ingress = self.state.lock();
        if ingress.owner == Some(id) {
            ingress.stopped = true;
            ingress.frames.clear();
        }
    }

    async fn dispatch(&self, id: u64) {
        loop {
            let frame = {
                let mut ingress = self.state.lock();
                if ingress.owner != Some(id) || ingress.stopped { return; }
                if ingress.overflow {
                    drop(ingress);
                    crate::emit_log(&format!("WIFI-IAP#{id}: RTSP ingress queue overflow; stopping this link"));
                    clear_handoff(id);
                    close_output(id);
                    return;
                }
                ingress.frames.pop_front()
            };
            let Some(frame) = frame else {
                self.wake.notified().await;
                continue;
            };
            if frame.count <= 3 || frame.count % 100 == 0 {
                let source = if frame.event { "event" } else { "control" };
                crate::emit_log(&format!("WIFI-IAP#{id}: ingress source={source} count={} bytes={}; payload omitted",
                    frame.count, frame.bytes.len()));
            }
            if !crate::emit_iap2_ingress(id, frame.ticket, frame.written_syn_ack, frame.received_at_ms,
                &frame.bytes, frame.event, frame.standalone, frame.reply_generation) {
                finish_ingress(id, frame.ticket);
            }
        }
    }
}

pub fn finish_ingress(id: u64, ticket: u64) {
    let removed = {
        let mut state = HANDOFF.lock();
        state.id == id && state.ingress.remove(&ticket).is_some()
    };
    if removed { wake_writer(); }
}

pub fn ingress_fence(id: u64, through: u64) -> u64 {
    let state = HANDOFF.lock();
    if state.id == id { state.ingress_fence(through) } else { 0 }
}

pub fn destination_current(id: u64, generation: u64) -> bool {
    let channel = {
        let state = HANDOFF.lock();
        if !write_is_current(&state, id, generation, false) { return false; }
        state.channel.upgrade()
    };
    channel.is_some_and(|channel| {
        channel.while_session_live(|| current_write(id, generation, false)) == Some(true)
    })
}

// A peer DETECT can already be queued while the Kotlin worker still owns the
// previous registration. A normal key does not have to wait for the READY write.
pub(crate) fn track_current(id: u64, generation: u64) -> bool {
    if !destination_current(id, generation) { return false; }
    let state = HANDOFF.lock();
    write_is_current(&state, id, generation, false) && !state.restart_pending()
}

pub fn navigation_confirmed(id: u64, generation: u64, route: u64) -> bool {
    let channel = {
        let state = HANDOFF.lock();
        write_is_current(&state, id, generation, false).then(|| state.channel.upgrade()).flatten()
    };
    channel.is_some_and(|channel| channel.confirmed_navigation(route)) && destination_current(id, generation)
}

pub fn navigation_grant(id: u64, generation: u64, route: u64) -> Option<u64> {
    let channel = {
        let state = HANDOFF.lock();
        write_is_current(&state, id, generation, false).then(|| state.channel.upgrade()).flatten()?
    };
    let grant = channel.with_hud_lane_grant(route, None, |grant| grant)?;
    destination_current(id, generation).then_some(grant)
}

pub fn hud_replay_written(id: u64, route: u64, component: u16, message: u16, maneuver_index: u8) -> bool {
    let state = HANDOFF.lock();
    state.id == id && HudReplay::new(route, component, message, maneuver_index).is_some_and(|frame| state.hud_replay.written(frame))
}

pub fn hud_write_started(id: u64, generation: u64, ticket: u64) -> bool {
    let state = HANDOFF.lock();
    state.id == id && state.ready_token == generation && state.started_hud_ticket == Some(ticket)
}

async fn run_control_ingress(
    mut inbound: mpsc::UnboundedReceiver<crate::rtsp::RtspMessage>, id: u64, stop: Arc<Notify>,
    ui_since: std::time::Instant, screen_change: Option<fn(&Value) -> bool>, current: impl Fn() -> bool, mut deliver: impl FnMut(&[u8]),
    mut ui: impl FnMut(crate::rtsp::RtspMessage),
) -> &'static str {
    let mut other=std::collections::HashSet::new();
    let mut invalid=0;
    loop {
        if !current() { return "stale"; }
        let message=tokio::select! {
            biased;
            _=stop.notified()=>return "cancelled",
            message=inbound.recv()=>match message { Some(v)=>v,None=>return "closed" },
        };
        if !current() { return "stale"; }
        if message.first_line.split_whitespace().nth(1)!=Some("/command") { continue; }
        let command=match bplist::parse_rtsp(&message.body) {
            Ok(v)=>v,
            Err(_)=>{ if invalid<3 {crate::emit_log(&format!("WIFI-IAP#{id}: control command malformed; payload omitted"));} invalid+=1; continue; },
        };
        if let Some(data)=command_data(&command) { if !data.is_empty() { deliver(data); } }
        else if command.get("type").and_then(Value::as_str)==Some("iAPSendMessage") {
            if invalid<3 {crate::emit_log(&format!("WIFI-IAP#{id}: control iAP data missing/oversized"));} invalid+=1;
        } else {
            let kind=command.get("type").and_then(Value::as_str).unwrap_or("unknown");
            // updateViewArea is applied once by the RTSP reader on either socket.
            if matches!(kind, "showUI" | "stopUI" | "setLimitedUI" | "accessoryGiveFocus" | "accessoryAcquireFocus" |
                "forceKeyFrame" | "requestUI" | "changeUIContext" | "setNightMode" | "uiAppearanceUpdate" | "mapAppearanceUpdate" |
                "updateVehicleInformation") || crate::rtsp::control_audio_change(&command) ||
                screen_change.is_some_and(|accept| accept(&command)) {
                if message.received_at >= ui_since { ui(message); }
                continue;
            }
            if other.len()<16 && other.insert(kind.to_owned()) {
                crate::emit_log(&format!("CONTROL-IN: command type={} not routed as iAP; existing RTSP acknowledgement preserved",kind.chars().take(48).collect::<String>()));
            }
        }
    }
}

/// Some receivers place iAP commands on the control socket; its automatic 200 is not delivery.
pub fn spawn_control_ingress(
    inbound: mpsc::UnboundedReceiver<crate::rtsp::RtspMessage>, id: u64, stop: Arc<Notify>,
    ui_since: std::time::Instant, screen_change: Option<fn(&Value) -> bool>, current: impl Fn() -> bool + Send + 'static, ui: mpsc::UnboundedSender<crate::rtsp::RtspMessage>,
) -> tokio::task::JoinHandle<()> {
    crate::callback_context::spawn(async move {
        let reason=run_control_ingress(inbound,id,stop,ui_since,screen_change,current,|_| {},
            |message| { let _ = ui.send(message); }).await;
        if reason=="closed" { mark_ready(id,false); }
        crate::emit_log(&format!("WIFI-IAP#{id}: control ingress ended={reason}"));
    })
}

static NEXT_ID: AtomicU64 = AtomicU64::new(1);

// Link/CSM headers only: never expose certificate, challenge, media text or GPS payloads.
fn frame_diagnostic(data: &[u8]) -> String {
    if data.len() < 9 || data[..2] != [0xff, 0x5a] { return "link=detect_or_unparsed".into(); }
    let csm = frame_csm(data).map_or_else(|| "none".into(), |id| format!("0x{id:04x}"));
    format!("seq={} ack={} session={} csm={csm}",data[5],data[6],data[7])
}

fn frame_csm(data: &[u8]) -> Option<u16> {
    (data.len() >= 15 && data[..2] == [0xff, 0x5a] && data[4] & 0x80 == 0 &&
        data[7] != 0 && data[9..11] == [0x40, 0x40])
        .then(|| u16::from_be_bytes([data[13], data[14]]))
}
enum Outbound {
    Frame(u64, Vec<u8>, Option<crate::rtsp::HudPostTrace>, i64, bool, u64, bool, Option<HudReplay>),
    Ready(u64),
    StartupDetect(u64),
}
static OUTPUT: Lazy<Mutex<Option<(u64, mpsc::Sender<Outbound>)>>> = Lazy::new(|| Mutex::new(None));
const DETECT: [u8; 6] = [0xff, 0x55, 0x02, 0x00, 0xee, 0x10];

fn close_output(id: u64) {
    let mut current = OUTPUT.lock();
    if current.as_ref().is_some_and(|(active, _)| *active == id) { *current = None; }
}

impl Handoff {
    fn startup_detect_for(&mut self, id: u64) -> Option<&mut StartupDetect> {
        if self.id != id { return None; }
        self.startup_detect.as_mut()
    }
}

pub fn screen_setup_accepted(id: u64) {
    {
        let mut handoff = HANDOFF.lock();
        let Some(detect) = handoff.startup_detect_for(id) else { return; };
        if detect.screen_setup_seen { return; }
        detect.screen_setup_seen = true;
    }
    crate::emit_iap2_screen_setup_accepted(id);
}

pub fn peer_syn_accepted(id: u64) {
    let mut state = HANDOFF.lock();
    let Some(detect) = state.startup_detect_for(id) else { return; };
    detect.peer_syn_seen = true;
    drop(state);
    wake_writer();
}

pub fn queue_startup_detect(id: u64, generation: u64) -> bool {
    let sender = OUTPUT.lock().as_ref().filter(|(current, _)| *current == id).map(|(_, tx)| tx.clone());
    let Some(sender) = sender else { return false; };
    let mut handoff = HANDOFF.lock();
    if !write_is_current(&handoff, id, generation, true) { return false; }
    let Some(detect) = handoff.startup_detect_for(id) else { return false; };
    if !detect.screen_setup_seen || detect.queued { return false; }
    detect.queued = sender.try_send(Outbound::StartupDetect(generation)).is_ok();
    detect.queued
}

pub fn send_capacity(id: u64, generation: u64) -> Option<usize> {
    {
        let state = HANDOFF.lock();
        if state.id == id && state.rtsp_owner == Some(id) && state.ready_token == generation && state.tunnel_recovering {
            return Some(0);
        }
        if !write_is_current(&state, id, generation, false) { return None; }
    }
    OUTPUT.lock().as_ref().filter(|(current, _)| *current == id)
        .map(|(_, tx)| tx.capacity())
}

fn current_write(id: u64, token: u64, startup_detect: bool) -> bool {
    write_is_current(&HANDOFF.lock(), id, token, startup_detect)
}

fn write_is_current(state: &Handoff, id: u64, token: u64, startup_detect: bool) -> bool {
    state.id == id && state.rtsp_owner == Some(id) && state.ready_token == token && !state.rejected && !state.tunnel_recovering &&
        (!startup_detect || state.startup_detect.as_ref().is_some_and(|detect| !detect.peer_syn_seen))
}

pub(crate) fn reject_command(id: u64, generation: u64) -> bool {
    let mut state = HANDOFF.lock();
    if !write_is_current(&state, id, generation, false) { return false; }
    state.rejected = true;
    state.ready = false;
    drop(state);
    wake_writer();
    true
}

/// -2 means unchanged, -1 means in-band RTSP rejection, and a nonnegative
/// value is the last ingress ticket from an abandoned type 130 transport.
pub fn transport_rejection(id: u64, generation: u64, seen_cutoff: i64) -> i64 {
    let state = HANDOFF.lock();
    if state.id != id || state.rtsp_owner != Some(id) { return -2; }
    if let Some(cutoff) = state.tunnel_reset_cutoff.map(|ticket| ticket as i64).filter(|&ticket| ticket > seen_cutoff) {
        return cutoff;
    }
    if state.ready_token == generation && state.rejected { -1 } else { -2 }
}

#[cfg(test)]
fn command_rejected(id: u64, generation: u64) -> bool { transport_rejection(id, generation, i64::MAX) == -1 }

pub(crate) struct WriteStart {
    id: u64, generation: u64, startup_detect: bool, ticket: i64,
    pub(crate) syn_ack: bool,
    hud_start: Option<AtomicBool>,
    first_write_deadline: u64,
    live_first: bool,
    hud_replay: Option<HudReplay>,
}

impl WriteStart {
    pub(crate) fn identity(&self) -> (u64, u64) { (self.id, self.generation) }

    fn shutdown(&self) -> Option<Arc<EngineShutdown>> {
        let state = HANDOFF.lock();
        (state.id == self.id).then(|| state.shutdown.upgrade()).flatten()
    }

    fn allowed(&self, state: &Handoff) -> bool {
        write_is_current(state, self.id, self.generation, self.startup_detect) &&
            (self.first_write_deadline == 0 || crate::timing::monotonic_nanos() / 1_000_000 < self.first_write_deadline) &&
            (self.ticket >= 0 || (!state.cancelled_writes.contains_key(&self.ticket.unsigned_abs()) && state.ingress.is_empty()))
    }

    pub(crate) async fn cancelled(&self) {
        let retired = self.wait_until_retired();
        let Some(shutdown) = self.shutdown() else { return retired.await; };
        tokio::select! {
            biased;
            _ = shutdown.wait() => (),
            _ = retired => (),
        }
    }

    async fn wait_until_retired(&self) {
        let mut changes = WRITE_CHANGED.subscribe();
        while self.allowed(&HANDOFF.lock()) {
            if self.first_write_deadline == 0 {
                if changes.changed().await.is_err() { return; }
            } else {
                let remaining = self.first_write_deadline.saturating_sub(crate::timing::monotonic_nanos() / 1_000_000);
                tokio::select! {
                    _ = tokio::time::sleep(Duration::from_millis(remaining)) => return,
                    result = changes.changed() => if result.is_err() { return; },
                }
            }
        }
    }

    fn blocked_by_ingress(&self, state: &Handoff) -> bool {
        state.restart_pending()
    }

    async fn wait_for_ingress(&self) -> bool {
        let mut changes = WRITE_CHANGED.subscribe();
        loop {
            {
                let state = HANDOFF.lock();
                if !self.allowed(&state) { return false; }
                if !self.blocked_by_ingress(&state) { return true; }
            }
            if changes.changed().await.is_err() { return false; }
        }
    }

    fn try_first_write_while(&self, remaining: usize, write: impl FnOnce() -> std::io::Result<usize>,
        control: Option<&RtspChannel>) -> Option<std::io::Result<usize>> {
        // Acquire the source read stamp before HANDOFF and release it after this
        // nonblocking write attempt, so route publication and byte one are ordered.
        let _hud_permit = if let Some(revoked) = self.hud_start.as_ref().filter(|_| !self.live_first) {
            match crate::acquire_hud_iap2_write(self.id, self.generation, self.ticket.unsigned_abs()) {
                Some(permit) => Some(permit),
                None => {
                    revoked.store(true, Ordering::Release);
                    return None;
                }
            }
        } else { None };
        let attempt = || {
            if let Some(replay) = self.hud_replay {
                let channel = {
                    let state = HANDOFF.lock();
                    if !self.allowed(&state) { return None; }
                    state.channel.upgrade()
                };
                // Receiver-native navigation admission and the replay's first byte share
                // the same gate. Ordinary HUD and continuations use the existing path.
                let result = channel.and_then(|channel| {
                    let write = |_| self.write_if_current(remaining, write);
                    if replay.grant.is_some() { channel.with_hud_lane_grant(replay.route, replay.grant, write) }
                    else { channel.with_navigation_grant(replay.route, None, write) }
                });
                if result.is_none() {
                    if let Some(revoked) = self.hud_start.as_ref() { revoked.store(true, Ordering::Release); }
                }
                return result.flatten();
            }
            match control {
                Some(control) => control.while_session_live(|| self.write_if_current(remaining, write)).flatten(),
                None => self.write_if_current(remaining, write),
            }
        };
        match self.shutdown() {
            Some(shutdown) => shutdown.while_running(attempt).flatten(),
            None => attempt(),
        }
    }

    fn write_if_current(&self, remaining: usize, write: impl FnOnce() -> std::io::Result<usize>)
        -> Option<std::io::Result<usize>> {
        // A single nonblocking socket attempt shares the lock with ingress and cancellation.
        let mut state = HANDOFF.lock();
        if !self.allowed(&state) { return None; }
        if self.blocked_by_ingress(&state) {
            return Some(Err(std::io::ErrorKind::WouldBlock.into()));
        }
        // The Kotlin check reads volatile link/source tickets only. Ingress cannot retire
        // the ticket between the check and this nonblocking write.
        if self.live_first && !crate::can_start_iap2_write(self.id, self.generation, self.ticket.unsigned_abs()) {
            if let Some(revoked) = &self.hud_start { revoked.store(true, Ordering::Release); }
            return None;
        }
        if self.hud_replay.is_some_and(|replay| state.hud_replay.written(replay)) {
            if let Some(revoked) = &self.hud_start { revoked.store(true, Ordering::Release); }
            return None;
        }
        let result = write();
        if result.as_ref().is_ok_and(|&count| count != 0) {
            if self.ticket < 0 {
                state.started_cancellable = Some(self.ticket.unsigned_abs());
            }
            if self.hud_start.is_some() && !self.live_first && self.ticket != 0 {
                state.started_hud_ticket = Some(self.ticket.unsigned_abs());
            }
            if let Some(replay) = self.hud_replay { state.hud_replay.record(replay); }
        }
        if result.as_ref().is_ok_and(|&count| count == remaining) {
            self.record_written(&mut state);
        }
        Some(result)
    }

    pub(crate) async fn prefix<F, Fut>(
        &self, wire_len: usize, writable: F, write: impl Fn() -> std::io::Result<usize>,
        control: Option<&RtspChannel>,
    ) -> std::io::Result<Option<usize>>
    where F: Fn() -> Fut, Fut: std::future::Future<Output = std::io::Result<()>> {
        let start = async {
            loop {
                if !self.wait_for_ingress().await { return Ok(None); }
                writable().await?;
                match self.try_first_write_while(wire_len, &write, control) {
                    None => return Ok(None),
                    Some(Ok(0)) => return Err(std::io::ErrorKind::WriteZero.into()),
                    Some(Ok(count)) => return Ok(Some(count)),
                    Some(Err(error)) if error.kind() == std::io::ErrorKind::WouldBlock => continue,
                    Some(Err(error)) => return Err(error),
                }
            }
        };
        let rtsp_ended = async {
            match control {
                Some(control) => control.wait_for_session_end().await,
                None => std::future::pending().await,
            }
        };
        // A waiting POST can own the control writer. Release it for TEARDOWN.
        tokio::select! {
            biased;
            _ = self.cancelled() => Ok(None),
            _ = rtsp_ended => Ok(None),
            result = start => result,
        }
    }

    // Once bytes have started, finish the transport record even if the link is retired.
    // Publish the final socket write under the same lock as inbound registration.
    pub(crate) async fn finish_tracked<F, Fut>(
        &self, wire_len: usize, mut offset: usize, writable: F, write: impl Fn(usize) -> std::io::Result<usize>,
    ) -> std::io::Result<()>
    where F: Fn() -> Fut, Fut: std::future::Future<Output = std::io::Result<()>> {
        while offset < wire_len {
            writable().await?;
            let result = {
                let mut state = HANDOFF.lock();
                let result = write(offset);
                if result.as_ref().is_ok_and(|&count| count == wire_len - offset) &&
                    write_is_current(&state, self.id, self.generation, false) {
                    self.record_written(&mut state);
                }
                result
            };
            match result {
                Ok(0) => return Err(std::io::ErrorKind::WriteZero.into()),
                Ok(count) => offset += count,
                Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => continue,
                Err(error) => return Err(error),
            }
        }
        Ok(())
    }

    pub(crate) fn tracks_write(&self) -> bool { self.ticket != 0 }

    fn record_written(&self, state: &mut Handoff) {
        if self.syn_ack {
            state.written_syn_ack = self.ticket as u64;
        } else {
            self.record_completion(state, true);
        }
    }

    fn complete(&self, written: bool) {
        if self.ticket == 0 || self.syn_ack { return; }
        let mut state = HANDOFF.lock();
        if !write_is_current(&state, self.id, self.generation, false) { return; }
        self.record_completion(&mut state, written);
    }

    fn record_completion(&self, state: &mut Handoff, written: bool) {
        if self.ticket == 0 { return; }
        let ticket = self.ticket.unsigned_abs() as i64;
        if self.ticket < 0 {
            let ticket = ticket as u64;
            let cancellation_reported = state.cancelled_writes.remove(&ticket) == Some(true);
            if state.started_cancellable == Some(ticket) {
                state.started_cancellable = None;
            }
            state.completed_cancellable = state.completed_cancellable.max(ticket);
            if cancellation_reported { return; }
        }
        let time = if written {
            (crate::timing::monotonic_nanos() / 1_000_000) as i64
        } else if self.hud_start.as_ref().is_some_and(|revoked| revoked.load(Ordering::Acquire)) {
            -2 // source revocation is final even if Kotlin sees the same cue again
        } else { -1 };
        state.writes.extend([ticket, time]);
    }
}

pub fn cancel_pending_start(id: u64, generation: u64, ticket: u64) {
    let mut state = HANDOFF.lock();
    if !write_is_current(&state, id, generation, false) { return; }
    if ticket <= state.completed_cancellable || state.cancelled_writes.contains_key(&ticket) { return; }
    // The first socket write also holds HANDOFF. An unstarted packet can release its
    // provisional sequence now, even if the writer hasn't reached it in the queue.
    let unstarted = state.started_cancellable != Some(ticket);
    state.cancelled_writes.insert(ticket, unstarted);
    if unstarted { state.writes.extend([ticket as i64, -1]); }
    drop(state);
    wake_writer();
}

pub fn take_write_completions(id: u64, generation: u64) -> Vec<i64> {
    let mut state = HANDOFF.lock();
    if !write_is_current(&state, id, generation, false) { return Vec::new(); }
    if state.restart_pending() { return Vec::new(); }
    std::mem::take(&mut state.writes)
}

#[cfg(test)]
pub fn send(id: u64, generation: u64, data: Vec<u8>, hud_message_id: i32, hud_serial: i64) -> bool {
    send_packet(id, generation, data, hud_message_id, hud_serial, 0, false, 0, false, None, None)
}

pub fn send_packet(id: u64, generation: u64, data: Vec<u8>, hud_message_id: i32, hud_serial: i64,
    ticket: i64, hud_first: bool, first_write_deadline: u64, live_first: bool, replay_target: Option<(u64, u16, u8)>,
    lane_authority: Option<(u64, u64)>) -> bool {
    if data.is_empty() || data.len() > 65535 { return false; }
    {
        let mut state = HANDOFF.lock();
        if !write_is_current(&state, id, generation, false) { return false; }
        // The passive Kotlin engine only emits ordinary link frames in NORMAL.
        // Publish this before exposing the first such frame to the socket writer.
        if data.starts_with(&[0xff, 0x5a]) && data.get(4).is_some_and(|control| control & 0x80 == 0) {
            state.note_established();
        }
    }
    let hud = match (hud_message_id, data.get(5)) {
        (0x5201 | 0x5202 | 0x5204, Some(&seq)) if hud_serial > 0 => Some(crate::rtsp::HudPostTrace {
            link_id: id, message_id: hud_message_id as u16, seq, serial: hud_serial as u64,
        }),
        _ => None,
    };
    if hud_first && (hud.is_none() || ticket >= 0) { return false; }
    let mut hud_replay = if let Some((route, component, maneuver_index)) = replay_target {
        if !hud_first || live_first { return false; }
        let Some(replay) = hud.as_ref().and_then(|trace| HudReplay::new(route, component, trace.message_id, maneuver_index))
            else { return false; };
        Some(replay)
    } else { None };
    if let Some((route, grant)) = lane_authority {
        if !hud_first || live_first || hud_replay.is_some_and(|replay| route != replay.route) { return false; }
        hud_replay = Some(HudReplay { route, bit: hud_replay.and_then(|replay| replay.bit), grant: Some(grant) });
    }
    if (first_write_deadline != 0 || live_first) && ticket >= 0 { return false; }
    let output = OUTPUT.lock();
    output.as_ref().filter(|(current, _)| *current == id)
        .map(|(_, tx)| tx.try_send(Outbound::Frame(generation, data, hud, ticket, hud_first, first_write_deadline, live_first, hud_replay)).is_ok()).unwrap_or(false)
}

pub struct WifiIap2 {
    pub id: u64,
    task: tokio::task::JoinHandle<()>,
    ingress: Arc<Ingress>,
    ingress_task: tokio::task::JoinHandle<()>,
}

async fn wait_nbt_retry(id: u64) -> bool {
    let mut changes = WRITE_CHANGED.subscribe();
    let deadline = tokio::time::sleep(Duration::from_millis(250));
    tokio::pin!(deadline);
    while silent_peer(id) {
        tokio::select! {
            biased;
            _ = &mut deadline => return silent_peer(id),
            change = changes.changed() => if change.is_err() { break; },
        }
    }
    false
}

async fn open_type_130(
    id: u64, target: crate::iap2_tunnel::Target, channel: &Arc<RtspChannel>, shutdown: &Arc<EngineShutdown>,
) -> Option<Result<crate::iap2_tunnel::Tunnel, crate::iap2_tunnel::OpenError>> {
    let nbt = target.receiver == crate::iap2_tunnel::Receiver::Nbt;
    let replaced = async {
        let mut changes = WRITE_CHANGED.subscribe();
        let owned = || if nbt { while_nbt_cleanup_owned(id, || ()) } else { while_rtsp_live(id, || ()) };
        while owned().is_some() {
            if changes.changed().await.is_err() { break; }
        }
    };
    tokio::select! {
        biased;
        // Keep an in-flight NBT SETUP and its scoped rollback inside the
        // existing drain budget. Shutdown or overflow forbids further dialing,
        // but an exact reply still owns its allocation until RTSP replacement.
        _ = shutdown.wait(), if !nbt => None,
        _ = channel.wait_for_session_end() => None,
        _ = replaced => None,
        result = target.open_for(channel.clone(), shutdown.clone(), id) => Some(result),
    }
}

impl WifiIap2 {
    pub(crate) const DRAIN_BUDGET: Duration = Duration::from_secs(3);

    pub(crate) async fn drain_until(&mut self, deadline: tokio::time::Instant) {
        let _ = tokio::time::timeout_at(deadline, &mut self.task).await;
    }

    #[cfg(test)]
    pub fn start(channel: Arc<RtspChannel>, device: &str, device_name: &str, profile_id: &str, shutdown: Arc<EngineShutdown>,
        tunnel: Option<crate::iap2_tunnel::Target>) -> Self {
        Self::start_for_receiver(channel, device, device_name, profile_id, shutdown, tunnel, false)
    }

    pub(crate) fn start_for_receiver(channel: Arc<RtspChannel>, device: &str, device_name: &str, profile_id: &str,
        shutdown: Arc<EngineShutdown>, tunnel: Option<crate::iap2_tunnel::Target>, bmw_tracks: bool) -> Self {
        let id = NEXT_ID.fetch_add(1, Ordering::Relaxed);
        let (tx, mut rx) = mpsc::channel::<Outbound>(64);
        *OUTPUT.lock() = Some((id, tx));
        let mut handoff = Handoff::new_session(id);
        handoff.channel = Arc::downgrade(&channel);
        handoff.shutdown = Arc::downgrade(&shutdown);
        if profile_id == "audi_mib3" { handoff.startup_detect = Some(StartupDetect::default()); }
        *HANDOFF.lock() = handoff;
        let ingress = channel.iap_ingress();
        ingress.bind(id);
        let writer_ingress = ingress.clone();
        let trace_library = profile_id == "toyota_wildlander";
        if trace_library { crate::emit_log(&format!("IAP2-LIBRARY: WIFI-IAP#{id} RTSP#{} bound", channel.trace_id())); }
        wake_writer();
        let task = crate::callback_context::spawn(async move {
            let finish_writer = || {
                close_output(id);
                clear_handoff(id);
                crate::emit_iap2_stop(id);
            };
            // Startup and a later transport failure share one re-open budget.
            let mut tunnel_reopened = false;
            let mut active_tunnel = if let Some(target) = &tunnel {
                let mut result = open_type_130(id, target.clone(), &channel, &shutdown).await;
                if let Some(Err(error)) = &result {
                    if error.retry_nbt && silent_peer(id) {
                        crate::emit_log(&format!("WIFI-IAP#{id}: {}. NBT retry once if peer stays silent", error.message));
                        let retry = tokio::select! {
                            biased;
                            _ = shutdown.wait() => { finish_writer(); return; }
                            _ = channel.wait_for_session_end() => { finish_writer(); return; }
                            retry = wait_nbt_retry(id) => retry,
                        };
                        if retry {
                            tunnel_reopened = true;
                            result = open_type_130(id, target.clone(), &channel, &shutdown).await;
                        } else if while_rtsp_live(id, || ()).is_none() {
                            finish_writer();
                            return;
                        }
                    }
                }
                match result {
                    Some(Ok(tunnel)) => Some(tunnel),
                    Some(Err(error)) if error.allows_fallback => {
                        crate::emit_log(&format!("WIFI-IAP#{id}: type 130 unavailable: {}; using RTSP commands", error.message));
                        None
                    }
                    Some(Err(error)) => {
                        crate::emit_log(&format!("WIFI-IAP#{id}: type 130 unavailable: {}; RTSP iAP fallback disabled", error.message));
                        finish_writer();
                        return;
                    }
                    None => {
                        finish_writer();
                        return;
                    }
                }
            } else { None };
            let mut sent = 0u64;
            let mut last_written = String::from("none");
            let mut tunnel_failure = None;
            let mut skipped_comm = 0u64;
            loop {
                if shutdown.requested() { break; }
                if let Some(error) = tunnel_failure.take() {
                    crate::emit_log(&format!("WIFI-IAP#{id}: type 130 transport failed: {error}"));
                    if !writer_ingress.set_tunnel_recovering(id, true) { break; }
                    if tunnel_reopened && !tunnel.as_ref().is_some_and(|t| t.receiver == crate::iap2_tunnel::Receiver::Nbt) {
                        break;
                    }
                    let (Some(old), Some(target)) = (active_tunnel.take(), tunnel.as_ref()) else { break; };
                    let retired = if target.receiver == crate::iap2_tunnel::Receiver::Nbt {
                        // Keep a started retirement inside the graceful drain even
                        // when shutdown races a data socket failure.
                        old.retire().await
                    } else {
                        tokio::select! {
                            biased;
                            _ = shutdown.wait() => break,
                            _ = channel.wait_for_session_end() => break,
                            result = old.retire() => result,
                        }
                    };
                    if let Err(error) = retired {
                        crate::emit_log(&format!("WIFI-IAP#{id}: type 130 recovery stopped: {error}"));
                        break;
                    }
                    if tunnel_reopened || shutdown.requested() || !channel.session_is_live() { break; }
                    // Admit a fresh DETECT/SYN even if it arrives with the next SETUP
                    // reply. This writer cannot transmit until the transport is decided.
                    if !writer_ingress.set_tunnel_recovering(id, false) { break; }
                    match open_type_130(id, target.clone(), &channel, &shutdown).await {
                        Some(Ok(reopened)) => {
                            active_tunnel = Some(reopened);
                            tunnel_reopened = true;
                        }
                        Some(Err(error)) if target.receiver != crate::iap2_tunnel::Receiver::DiPlay && error.allows_fallback => {
                            // The old socket was retired with its own ID. The replacement
                            // was rejected or separately released. Resume only fresh RTSP traffic.
                            crate::emit_log(&format!("WIFI-IAP#{id}: {:?} type 130 reopen declined: {}; using RTSP commands", target.receiver, error.message));
                        }
                        Some(Err(error)) => {
                            crate::emit_log(&format!("WIFI-IAP#{id}: type 130 reopen failed: {}", error.message));
                            break;
                        }
                        None => break,
                    }
                }
                let incoming = async {
                    match active_tunnel.as_mut() {
                        Some(tunnel) => tunnel.read_packet(|| HANDOFF.lock().ready_token).await,
                        None => std::future::pending().await,
                    }
                };
                let next = tokio::select! {
                    biased;
                    _ = shutdown.wait() => break,
                    _ = channel.wait_for_session_end() => break,
                    // Keep stop priority without starving either side of a busy tunnel.
                    next = async { tokio::select! {
                        packet = incoming => Err(packet),
                        bytes = rx.recv() => Ok(bytes),
                    }} => next,
                };
                let data = match next {
                    Ok(Some(data)) => data,
                    Ok(None) => break,
                    Err(result) => {
                        use crate::iap2_tunnel::Packet;
                        let Some(tunnel) = active_tunnel.as_mut() else { break; };
                        if !is_active(id) || !channel.session_is_live() || shutdown.requested() { break; }
                        match result {
                            Err(error) => tunnel_failure = Some(error),
                            Ok(Packet::Sync(sequence)) => tunnel_failure = tunnel.reply_sync(sequence).await.err(),
                            Ok(Packet::Comm(generation, bytes)) => {
                                if !writer_ingress.queue_tunnel_payload(id, generation, &bytes) {
                                    // Never scan raw CSM bodies for an embedded link header.
                                    skipped_comm += 1;
                                    if skipped_comm <= 3 || skipped_comm % 100 == 0 {
                                        let bare_csm = bytes.len() >= 6 && bytes.starts_with(&[0x40, 0x40]) &&
                                            u16::from_be_bytes([bytes[2], bytes[3]]) as usize == bytes.len();
                                        crate::emit_log(&format!("WIFI-IAP#{id}: type 130 ignored comm bytes={} bare_csm={bare_csm} count={skipped_comm}", bytes.len()));
                                    }
                                }
                            }
                            Ok(Packet::Ignored) => (),
                        }
                        continue;
                    }
                };
                let (token, data, hud, startup_detect, ticket, hud_first, first_write_deadline, live_first, hud_replay) = match data {
                    Outbound::Frame(token, data, hud, ticket, hud_first, deadline, live_first, hud_replay) =>
                        (token, data, hud, false, ticket, hud_first, deadline, live_first, hud_replay),
                    Outbound::Ready(token) => {
                        if !channel.session_is_live() { break; }
                        let barrier = WriteStart { id, generation: token, startup_detect: false, ticket: 0, syn_ack: false, hud_start: None, first_write_deadline: 0, live_first: false, hud_replay: None };
                        let publish = async {
                            while barrier.wait_for_ingress().await {
                                if ready_written(id, token) { break; }
                            }
                        };
                        tokio::select! {
                            biased;
                            _ = shutdown.wait() => break,
                            _ = channel.wait_for_session_end() => break,
                            _ = publish => {}
                        }
                        continue;
                    }
                    Outbound::StartupDetect(token) => (token, DETECT.to_vec(), None, true, 0, false, 0, false, None),
                };
                if !current_write(id, token, startup_detect) { continue; }
                let syn_ack = ticket > 0 && data.starts_with(&[0xff, 0x5a]) && data.get(4) == Some(&0xc0);
                let start = WriteStart { id, generation: token, startup_detect, ticket, syn_ack,
                    hud_start: (hud_first || live_first).then(AtomicBool::default), first_write_deadline, live_first, hud_replay };
                let frame_bytes = data.len();
                let metadata = if startup_detect { "link=startup_detect_after_screen_setup".into() } else { frame_diagnostic(&data) };
                let library = if trace_library {
                    frame_csm(&data).filter(|msg| matches!(msg, 0x4c01 | 0x4c04)).map(|message| {
                        crate::rtsp::LibraryPostTrace { link: id, generation: token, message, seq: data[5] }
                    })
                } else { None };
                if let Some(tunnel) = active_tunnel.as_mut() {
                    // Only the prefix is cancellable. Finish a started encrypted record
                    // within the tunnel write timeout before allowing teardown.
                    match tunnel.write_guarded(&data, Some(&start)).await {
                        Ok(written) => {
                            if !written { start.complete(false); }
                            if !written { continue; }
                        }
                        Err(error) => {
                            tunnel_failure = Some(error);
                            continue;
                        }
                    }
                    sent += 1;
                    last_written = metadata;
                    if sent <= 128 || sent % 50 == 0 {
                        crate::emit_log(&format!("WIFI-IAP#{id}: type 130 TCP written {last_written} frameBytes={frame_bytes} count={sent}"));
                    }
                    continue;
                }
                let body = bplist::encode(&Value::dict(vec![
                    ("type", Value::str("iAPSendMessage")),
                    ("params", Value::dict(vec![("data", Value::Data(data))])),
                ]));
                // Link ACKs arrive independently on the event socket. Do not block all SYN/CSM
                // output waiting for a separate RTSP response to the previous iAP packet.
                let post = async {
                    if let Some(library) = library {
                        channel.post_library_guarded(&body, &start, library).await
                    } else {
                        channel.post_guarded("/command", &body, "application/x-apple-binary-plist", hud, Some(&start)).await
                    }
                };
                match tokio::time::timeout(Duration::from_secs(3), post).await {
                    Ok(Ok(Some(cseq))) => {
                        sent += 1;
                        last_written = format!("CSeq={cseq} {metadata}");
                        if sent <= 128 || sent % 50 == 0 { crate::emit_log(&format!("WIFI-IAP#{id}: control POST written {last_written} frameBytes={frame_bytes} count={sent}; RTSP reply and link ACK separate")); }
                    }
                    Ok(Ok(None)) => {
                        start.complete(false);
                        crate::emit_log(&format!("WIFI-IAP#{id}: queued output withdrawn before write"));
                    },
                    other => {
                        if let Some(hud) = hud {
                            crate::emit_log(&format!("HUD {hud} RTSP#{} write_failed", channel.trace_id()));
                        }
                        crate::emit_log(&format!("WIFI-IAP#{id}: control transport failed {}", match other {
                            Ok(Err(error)) => error, Err(_) => "write timeout".to_string(),
                            Ok(Ok(_)) => unreachable!(),
                        }));
                        break;
                    }
                }
            }
            crate::emit_log(&format!("WIFI-IAP#{id}: writer ended written_frames={sent} output_pending={} last_written=[{last_written}]; queue acceptance is not socket write or peer acceptance",rx.len()));
            finish_writer();
            // Normal shutdown and ingress overflow can leave a healthy NBT
            // socket here. The graceful drain must include its scoped TEARDOWN,
            // not just schedule it in Allocation::drop after the RTSP owner exits.
            if tunnel.as_ref().is_some_and(|target| target.receiver == crate::iap2_tunnel::Receiver::Nbt) {
                if let Some(active) = active_tunnel {
                    if let Err(error) = active.retire().await {
                        crate::emit_log(&format!("WIFI-IAP#{id}: NBT type 130 cleanup unconfirmed: {error}"));
                    }
                }
            }
        });
        crate::emit_iap2_start(id, device, device_name, profile_id, bmw_tracks);
        let receive = ingress.clone();
        let ingress_task = crate::callback_context::spawn(async move { receive.dispatch(id).await });
        Self { id, task, ingress, ingress_task }
    }
}

impl Drop for WifiIap2 {
    fn drop(&mut self) {
        take_rtsp_end(self.id);
        self.ingress.close(self.id);
        self.ingress_task.abort();
        self.task.abort();
        clear_handoff(self.id);
        close_output(self.id);
        crate::emit_iap2_stop(self.id);
    }
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    #[test]
    fn ccnc_gear_protects_low_speed_and_expires_on_its_own_link() {
        let mut h = Handoff::new_session(42);
        assert!(!h.ccnc_parking_blocked(42, 100));
        for (gear, speed, blocked) in [(b'D', 2.699, true), (b'N', 0.0, true), (b'P', 0.0, false),
            (b'D', 2.7, false), (b'R', 4.0, true)] {
            h.update_ccnc_wheel(42, 0, gear.into(), speed, 100);
            assert_eq!(h.ccnc_parking_blocked(42, 101), blocked);
        }
        h.update_ccnc_wheel(42, 0, b'P'.into(), 0.0, 99);
        assert!(h.ccnc_parking_blocked(42, 5_099));
        assert!(!h.ccnc_parking_blocked(42, 5_100));
        h.clear_writer(42);
        assert!(!h.ccnc_parking_blocked(42, 101));
        let mut next = Handoff::new_session(43);
        next.ready_token = 1;
        next.update_ccnc_wheel(42, 1, b'R'.into(), 0.0, 110);
        next.update_ccnc_wheel(43, 0, b'R'.into(), 0.0, 110);
        assert!(!next.ccnc_parking_blocked(43, 111));
        next.update_ccnc_wheel(43, 1, b'D'.into(), 0.0, 112);
        next.update_ccnc_wheel(42, 1, 0, 0.0, 0);
        next.update_ccnc_wheel(43, 0, 0, 0.0, 0);
        assert!(next.ccnc_parking_blocked(43, 113));
        next.update_ccnc_wheel(43, 1, 0, 0.0, 0);
        assert!(!next.ccnc_parking_blocked(43, 113));
    }

    pub(crate) static OUTPUT_TEST_LOCK: parking_lot::Mutex<()> = parking_lot::Mutex::new(());
    pub(crate) fn set_handoff_session(id: u64) {
        *HANDOFF.lock() = if id == 0 { Handoff::default() } else { Handoff::new_session(id) };
    }
    pub(crate) fn bind_handoff_session(ingress: &Ingress, id: u64) {
        set_handoff_session(id);
        ingress.bind(id);
    }
    pub(crate) fn reach_handoff_barrier(id: u64) {
        assert!(ready_written(id, 0));
    }
    pub(crate) fn restart_ready_link(id: u64) {
        assert!(mark_ready_generation(id, Some(0), false));
        assert!(!ready_written(id, 0));
        assert!(ready_written(id, 1));
        assert!(transport_ready(id));
    }
    pub(crate) fn receive_first_byte(id: u64) {
        let mut state = HANDOFF.lock();
        assert!(state.silent_peer(id));
        state.register_ingress(false, &[0xff]);
    }
    impl WriteStart {
        fn try_first_write(&self, remaining: usize, write: impl FnOnce() -> std::io::Result<usize>) -> Option<std::io::Result<usize>> {
            self.try_first_write_while(remaining, write, None)
        }
    }

    #[test]
    fn late_peer_or_replaced_owner_blocks_silent_pin_commit() {
        let _lock = OUTPUT_TEST_LOCK.lock();
        set_handoff_session(117);
        assert!(silent_peer(117));
        let link = PairingLink::capture(117).unwrap();
        assert_eq!(link.commit(true, || 1), Some(1));
        HANDOFF.lock().register_ingress(false, &[0xff]);
        assert_eq!(link.commit(true, || panic!("late peer")), None::<()>);
        set_handoff_session(118);
        assert_eq!(link.commit(true, || panic!("old owner")), None::<()>);
        set_handoff_session(0);
    }

    #[test]
    fn nbt_queued_setup_yields_to_current_ingress_and_replaced_rtsp_owner() {
        let _guard = OUTPUT_TEST_LOCK.lock();
        let id = 713;
        *HANDOFF.lock() = Handoff::new_session(id);
        assert_eq!(while_nbt_setup_allowed(id, || 1), Some(1));
        HANDOFF.lock().register_ingress(true, &DETECT);
        assert_eq!(while_nbt_setup_allowed(id, || 1), None);
        {
            let mut state = HANDOFF.lock();
            state.tunnel_reset_cutoff = Some(state.next_ingress);
            state.tunnel_recovering = true;
        }
        assert_eq!(while_nbt_setup_allowed(id, || 1), None);
        HANDOFF.lock().tunnel_recovering = false;
        assert_eq!(while_nbt_setup_allowed(id, || 1), Some(1));
        HANDOFF.lock().register_ingress(false, &DETECT);
        assert_eq!(while_nbt_setup_allowed(id, || 1), None);
        *HANDOFF.lock() = Handoff::new_session(id + 1);
        assert_eq!(while_nbt_setup_allowed(id, || 1), None);
        assert_eq!(while_rtsp_live(id, || 1), None);
        assert_eq!(while_nbt_setup_allowed(id + 1, || 1), Some(1));
        *HANDOFF.lock() = Handoff::default();
    }

    #[tokio::test]
    async fn nbt_retry_yields_to_commands_or_replacement_without_extending_the_delay() {
        let _guard = OUTPUT_TEST_LOCK.lock();
        tokio::time::pause();
        for change in ["command", "replacement", "other"] {
            let id = 716;
            let ingress = Ingress::default();
            bind_handoff_session(&ingress, id);
            let retry = wait_nbt_retry(id);
            tokio::pin!(retry);
            let start = tokio::time::Instant::now();
            assert!(tokio::time::timeout(Duration::from_millis(150), &mut retry).await.is_err());
            match change {
                "command" => ingress.queue(true, &DETECT),
                "replacement" => { set_handoff_session(id + 1); wake_writer(); }
                _ => wake_writer(),
            }
            assert_eq!(retry.await, change == "other");
            if change == "other" {
                assert!((250..=252).contains(&start.elapsed().as_millis()));
            } else {
                assert!(start.elapsed() < Duration::from_millis(200));
            }
        }
        set_handoff_session(0);
    }

    #[test]
    fn silent_peer_is_fenced_by_owner_first_ingress_and_failure() {
        let mut s = Handoff::new_session(17);
        assert!(s.silent_peer(17));
        assert!(!s.silent_peer(18));
        s.phase = "FAILED".into();
        assert!(!s.silent_peer(17));
        s.phase = "WAIT_PEER_LONG".into();
        assert!(s.silent_peer(17));
        assert_eq!(s.diagnostic_phase(17), ("WAIT_PEER_LONG".into(), None, true));
        s.register_ingress(true, &[0xff]);
        assert!(!s.silent_peer(17));
        assert_eq!(s.diagnostic_phase(17), ("WAIT_PEER_LONG".into(), None, false));
        let mut next = Handoff::new_session(18);
        assert_eq!(next.diagnostic_phase(17), ("STOPPED".into(), None, false));
        next.ready = true;
        next.ready_token = 3;
        assert_eq!(next.diagnostic_phase(18), ("READY_TRANSPORT".into(), Some(3), false));
        next.take_rtsp_end(18);
        assert_eq!(next.diagnostic_phase(18).1, None);
        assert!(!next.silent_peer(18));
    }

    #[test]
    fn writer_failure_preserves_exactly_one_rtsp_end_for_the_current_session() {
        let mut state = Handoff::new_session(17);
        state.clear_writer(17);
        assert_eq!(state.id, 0);
        assert!(state.take_rtsp_end(17));
        assert!(!state.take_rtsp_end(17));

        let mut next = Handoff::new_session(18);
        next.clear_writer(17);
        assert_eq!(next.id, 18);
        assert!(!next.take_rtsp_end(17));
        assert!(next.take_rtsp_end(18));
    }
    #[test]
    fn frame_diagnostics_include_only_link_and_message_headers() {
        let mut frame = vec![0xff,0x5a,0,23,0x40,117,146,1,0,0x40,0x40,0,14,0x50,1];
        frame.extend_from_slice(b"private!");
        assert_eq!(frame_diagnostic(&frame),"seq=117 ack=146 session=1 csm=0x5001");
        frame[9]=0;
        assert_eq!(frame_diagnostic(&frame),"seq=117 ack=146 session=1 csm=none");
        assert_eq!(frame_diagnostic(&[0xff,0x55,2,0,0xee,0x10]),"link=detect_or_unparsed");
    }
    fn incoming(data: Vec<u8>) -> crate::rtsp::RtspMessage {
        crate::rtsp::RtspMessage { received_at: std::time::Instant::now(), response_order: 0, hid_screen_grant: None, screen_reset: None, main_audio_return: None, first_line:"POST /command RTSP/1.0".into(),headers:Default::default(),body:data }
    }
    fn iap(data:Vec<u8>)->Vec<u8> {
        bplist::encode(&Value::dict(vec![("type",Value::str("iAPSendMessage")),("params",Value::dict(vec![("data",Value::Data(data))]))]))
    }

    #[tokio::test]
    async fn local_stop_withdraws_queued_iap_posts_and_preserves_teardown() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let _guard = OUTPUT_TEST_LOCK.lock();
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let local = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let (read, write) = local.into_split();
        let (channel, _inbound) = RtspChannel::spawn(read, write, None);
        let shutdown = Arc::new(EngineShutdown::new());
        let link = WifiIap2::start(channel.clone(), "test", "test", "", shutdown.clone(), None);
        let held = channel.hold_writer_for_test().await;
        let before = channel.last_cseq_for_test();
        for _ in 0..2 {
            assert!(send(link.id, 0, DETECT.to_vec(), 0, 0));
        }
        tokio::time::timeout(Duration::from_secs(1), async {
            while channel.last_cseq_for_test() == before { tokio::task::yield_now().await; }
        }).await.expect("ordinary iAP POST did not queue behind the writer lock");
        shutdown.request(true);
        assert!(channel.session_is_live());
        drop(held);

        let teardown = channel.request("TEARDOWN", "/", &[], "", &[], Duration::from_secs(1));
        let answer = async {
            let requests = tokio::time::timeout(Duration::from_secs(1), async {
                let mut pending = Vec::new();
                loop {
                    let mut bytes = [0; 1024];
                    let count = peer.read(&mut bytes).await.unwrap();
                    assert!(count > 0);
                    pending.extend_from_slice(&bytes[..count]);
                    let requests = crate::rtsp::parse_rtsp_messages(&mut pending).unwrap();
                    if !requests.is_empty() { break requests; }
                }
            }).await.unwrap();
            assert_eq!(requests.len(), 1);
            let request = &requests[0];
            assert_eq!(request.first_line, "TEARDOWN / RTSP/1.0");
            let cseq = request.cseq().unwrap();
            peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {cseq}\r\n\r\n").as_bytes()).await.unwrap();
        };
        let (response, ()) = tokio::join!(teardown, answer);
        assert_eq!(response.unwrap().status(), 200);
        assert!(tokio::time::timeout(Duration::from_millis(30), peer.read(&mut [0])).await.is_err());
    }

    #[tokio::test]
    async fn local_stop_fences_the_next_record_and_allows_a_started_record_to_finish() {
        let _guard = OUTPUT_TEST_LOCK.lock();
        let shutdown = Arc::new(EngineShutdown::new());
        let id = 793;
        let mut state = Handoff::new_session(id);
        state.shutdown = Arc::downgrade(&shutdown);
        *HANDOFF.lock() = state;
        let start = WriteStart { id, generation: 0, startup_detect: false, ticket: 4, syn_ack: false,
            hud_start: None, first_write_deadline: 0, live_first: false, hud_replay: None };
        assert_eq!(start.try_first_write(2, || Ok(1)).unwrap().unwrap(), 1);
        shutdown.request(true);
        assert!(start.try_first_write(2, || panic!("a stopped first byte reached the socket")).is_none());
        start.finish_tracked(2, 1, || std::future::ready(Ok(())), |offset| {
            assert_eq!(offset, 1);
            Ok(1)
        }).await.unwrap();
        assert_eq!(take_write_completions(id, 0)[0], 4);
        clear_handoff(id);
    }

    #[tokio::test]
    async fn peer_teardown_fences_iap_on_the_other_socket_before_handoff_retirement() {
        let _guard = OUTPUT_TEST_LOCK.lock();
        use tokio::io::AsyncWriteExt;
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let address = listener.local_addr().unwrap();
        let socket = tokio::net::TcpStream::connect(address).await.unwrap();
        let (mut car_control, _) = listener.accept().await.unwrap();
        let (r, w) = socket.into_split();
        let (control, mut inbound) = RtspChannel::spawn(r, w, None);
        control.set_session_uri(crate::rtsp_uri::SessionUri::new("127.0.0.1", 77).unwrap()).unwrap();
        let socket = tokio::net::TcpStream::connect(address).await.unwrap();
        let (mut car_event, _) = listener.accept().await.unwrap();
        let (r, w) = socket.into_split();
        let (_event, _event_inbound) = control.spawn_event(r, w, None, Arc::new(|_, _| {}));
        let id = 792;
        let mut state = Handoff::new_session(id);
        state.channel = Arc::downgrade(&control);
        *HANDOFF.lock() = state;
        let iap_ingress = control.iap_ingress();
        iap_ingress.bind(id);
        assert!(ready_written(id, 0));
        feedback(id, true);
        assert!(can_keep_generation(id));

        car_event.write_all(b"TEARDOWN / RTSP/1.0\r\nCSeq: 1\r\n\r\n").await.unwrap();
        tokio::time::timeout(Duration::from_secs(1), control.wait_for_session_end()).await.unwrap();
        assert!(while_rtsp_live(id, || ()).is_some());

        let body = iap(DETECT.to_vec());
        car_control.write_all(format!("POST /command RTSP/1.0\r\nCSeq: 2\r\nContent-Length: {}\r\n\r\n", body.len()).as_bytes()).await.unwrap();
        car_control.write_all(&body).await.unwrap();
        let _ = tokio::time::timeout(Duration::from_secs(1), inbound.recv()).await.unwrap().unwrap();
        let start = WriteStart { id, generation: 0, startup_detect: false, ticket: 0, syn_ack: false,
            hud_start: None, first_write_deadline: 0, live_first: false, hud_replay: None };
        let written = control.post_guarded("/command", &body, "application/x-apple-binary-plist", None, Some(&start)).await.unwrap();
        let control_packets = HANDOFF.lock().control_packets;
        let kept = can_keep_generation(id);
        iap_ingress.close(id);
        clear_handoff(id);
        assert_eq!((control_packets, written, kept), (0, None, false));
    }
    #[tokio::test]
    async fn acknowledged_control_ui_reaches_the_session_dispatcher_in_order() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let (r,w) = socket.into_split();
        let (_control, requests) = RtspChannel::spawn(r,w,None);
        let (to_dispatch, mut ui) = mpsc::unbounded_channel();
        let receiver = tokio::spawn(run_control_ingress(requests, 1, Arc::new(Notify::new()), std::time::Instant::now(), None, || true,
            |_| panic!("unexpected iAP"), move |message| { to_dispatch.send(message).unwrap(); }));
        let expected = ["setLimitedUI","showUI","forceKeyFrame","stopUI","accessoryGiveFocus","accessoryAcquireFocus","requestUI","setNightMode","updateVehicleInformation","uiAppearanceUpdate","mapAppearanceUpdate"];
        for (seq, kind) in expected.iter().enumerate() {
            let body = bplist::encode(&Value::dict(vec![("type", Value::str(kind)),("params",Value::dict(vec![
                ("uuid",Value::str("target")), ("nightMode",Value::bool(true)), ("limitedUI", Value::bool(true)),
                ("vehicleInformation", Value::dict(vec![("ElectronicTollCollection",
                    Value::dict(vec![("active", Value::bool(false))]))])),
                ("appearanceMode", Value::int(1)), ("appearanceSetting", Value::int(0))
            ]))]));
            peer.write_all(format!("POST /command RTSP/1.0\r\nCSeq: {seq}\r\nContent-Length: {}\r\n\r\n", body.len()).as_bytes()).await.unwrap();
            peer.write_all(&body).await.unwrap();
            let mut buf = Vec::new();
            let ack = tokio::time::timeout(Duration::from_secs(2), async {
                loop {
                    let mut chunk = [0u8;512];
                    let n = peer.read(&mut chunk).await.unwrap();
                    assert_ne!(n,0);
                    buf.extend_from_slice(&chunk[..n]);
                    if let Some(reply) = crate::rtsp::parse_rtsp_messages(&mut buf).unwrap().pop() { break reply; }
                }
            }).await.unwrap();
            assert_eq!(ack.status(), 200);
            assert_eq!(ack.cseq(), Some(seq as i32));
        }
        drop(peer);
        assert_eq!(receiver.await.unwrap(),"closed");
        for kind in expected {
            let message = ui.recv().await.expect("acknowledged UI was not forwarded");
            let body = bplist::parse(&message.body).unwrap();
            assert_eq!(body.get("type").and_then(Value::as_str), Some(kind));
            assert_eq!(body.get("params").unwrap().get("uuid").and_then(Value::as_str),Some("target"));
        }
        assert!(ui.recv().await.is_none());
    }
    #[tokio::test]
    async fn control_ingress_routes_only_live_standalone_audio_transfers_for_feedback() {
        let (tx, rx) = mpsc::unbounded_channel();
        let change = |ids: &[i64], navigation: bool| {
            let resources = ids.iter().map(|&id| Value::dict(vec![
                ("resourceID", Value::int(id)), ("transferType", Value::int(2)),
            ])).collect();
            let apps = if navigation { vec![Value::dict(vec![("appStateID", Value::int(3)), ("state", Value::Bool(true))])] }
                else { Vec::new() };
            incoming(bplist::encode(&Value::dict(vec![("type", Value::str("changeModes")),
                ("params", Value::dict(vec![("resources", Value::array(resources)), ("appStates", Value::array(apps))]))])))
        };
        let since = std::time::Instant::now();
        let mut old = change(&[2], false);
        old.received_at = since - Duration::from_millis(1);
        for message in [old, change(&[1], false), change(&[1, 2], false), change(&[2], true), change(&[2], false)] {
            tx.send(message).unwrap();
        }
        drop(tx);
        let mut count = 0;
        let result = run_control_ingress(rx, 9, Arc::new(Notify::new()), since, None, || true,
            |_| panic!("unexpected iAP"), |_| count += 1).await;
        assert_eq!(result, "closed");
        assert_eq!(count, 1);
        let (tx, rx) = mpsc::unbounded_channel();
        let mut old = change(&[1], false);
        old.received_at = since - Duration::from_millis(1);
        for message in [old, change(&[1], false), change(&[1, 2], false), change(&[2], true)] {
            tx.send(message).unwrap();
        }
        drop(tx);
        let mut screens = 0;
        run_control_ingress(rx, 9, Arc::new(Notify::new()), since, Some(crate::rtsp::control_screen_change), || true,
            |_| panic!("unexpected iAP"), |_| screens += 1).await;
        assert_eq!(screens, 2);
        let (tx, rx) = mpsc::unbounded_channel();
        let screen = change(&[1], false);
        for message in [change(&[1, 2], false), change(&[1], true), screen] { tx.send(message).unwrap(); }
        drop(tx);
        let mut screens = 0;
        run_control_ingress(rx, 9, Arc::new(Notify::new()), since, Some(crate::rtsp::control_ccnc_screen_change), || true,
            |_| panic!("unexpected iAP"), |_| screens += 1).await;
        assert_eq!(screens, 1);
    }

    #[tokio::test]
    async fn control_ingress_filters_invalid_and_delivers_only_iap_data() {
        let (tx,rx)=mpsc::unbounded_channel();
        for data in [vec![0],iap(vec![]),iap(vec![0;65536]),bplist::encode(&Value::dict(vec![("type",Value::str("requestSiri"))])),
            bplist::encode(&Value::dict(vec![("type",Value::str("setLimitedUI"))])),iap(vec![4,5,6])] {
            tx.send(incoming(data)).unwrap();
        }
        drop(tx); let mut delivered=Vec::new();
        let result=run_control_ingress(rx,9,Arc::new(Notify::new()),std::time::Instant::now(),None,||true,|data|delivered.push(data.to_vec()), |_| panic!("pre-SETUP UI")).await;
        assert_eq!(result,"closed"); assert_eq!(delivered,vec![vec![4,5,6]]);
    }
    #[tokio::test]
    async fn stopped_or_replaced_control_ingress_cannot_deliver_queued_bytes() {
        use std::sync::atomic::AtomicUsize;
        for mode in 0..3 {
            let (tx,rx)=mpsc::unbounded_channel(); tx.send(incoming(iap(vec![1]))).unwrap(); drop(tx);
            let stop=Arc::new(Notify::new()); if mode==0 {stop.notify_one();}
            let probes=AtomicUsize::new(0); let mut delivered=false;
            let reason=run_control_ingress(rx,9,stop,std::time::Instant::now(),None,||match mode {1=>false,2=>probes.fetch_add(1,Ordering::SeqCst)==0,_=>true},|_|delivered=true, |_| panic!("stale UI")).await;
            assert_eq!(reason,if mode==0 {"cancelled"}else{"stale"}); assert!(!delivered);
        }
    }
    #[tokio::test]
    async fn control_command_is_acked_and_queued_until_consumer_starts() {
        use tokio::io::{AsyncReadExt,AsyncWriteExt};
        let server=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let phone=tokio::net::TcpStream::connect(server.local_addr().unwrap()).await.unwrap();
        let (mut peer,_)=server.accept().await.unwrap(); let (r,w)=phone.into_split();
        let (_control,rx)=RtspChannel::spawn(r,w,None); let payload=vec![255,85,2,0,238,16]; let body=iap(payload.clone());
        peer.write_all(format!("POST /command RTSP/1.0\r\nCSeq: 9\r\nContent-Length: {}\r\n\r\n",body.len()).as_bytes()).await.unwrap();
        peer.write_all(&body).await.unwrap();
        let ack=tokio::time::timeout(Duration::from_secs(1),async {
            let mut data=Vec::new(); loop {let mut buf=[0;1024];let n=peer.read(&mut buf).await.unwrap();assert!(n>0);data.extend_from_slice(&buf[..n]);if let Some(msg)=crate::rtsp::parse_rtsp_messages(&mut data).unwrap().pop(){return msg;}}
        }).await.unwrap();
        assert_eq!(ack.status(),200);assert_eq!(ack.headers.get("cseq").map(String::as_str),Some("9"));
        let stop=Arc::new(Notify::new());let notify=stop.clone();let mut delivered=Vec::new();
        assert_eq!(run_control_ingress(rx,9,stop,std::time::Instant::now(),None,||true,|data|{delivered.push(data.to_vec());notify.notify_one();}, |_| panic!("unexpected UI")).await,"cancelled");
        assert_eq!(delivered,vec![payload]);
    }
    #[tokio::test]
    async fn explicit_command_rejection_retires_only_its_current_iap_generation() {
        let _test_lock = OUTPUT_TEST_LOCK.lock();
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        async fn receive(peer: &mut tokio::net::TcpStream) -> crate::rtsp::RtspMessage {
            tokio::time::timeout(Duration::from_secs(2), async {
                let mut data = Vec::new();
                let mut chunk = [0; 1024];
                loop {
                    let count = peer.read(&mut chunk).await.unwrap();
                    assert!(count > 0);
                    data.extend_from_slice(&chunk[..count]);
                    if let Some(message) = crate::rtsp::parse_rtsp_messages(&mut data).unwrap().pop() { return message; }
                }
            }).await.unwrap()
        }
        async fn reply(peer: &mut tokio::net::TcpStream, cseq: i32, status: &str, body: &[u8]) {
            peer.write_all(format!("RTSP/1.0 {status}\r\nCSeq: {cseq}\r\nContent-Length: {}\r\n\r\n", body.len()).as_bytes()).await.unwrap();
            peer.write_all(body).await.unwrap();
        }

        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let phone = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut car, _) = listener.accept().await.unwrap();
        let (reader, writer) = phone.into_split();
        let (channel, _) = RtspChannel::spawn(reader, writer, None);
        let link = WifiIap2::start(channel.clone(), "test", "Test phone", "", Arc::new(EngineShutdown::new()), None);
        assert!(send(link.id, 0, vec![1], 0, 0));
        let old = receive(&mut car).await.cseq().unwrap();
        assert!(mark_ready_generation(link.id, Some(0), false));
        assert!(send(link.id, 1, vec![2], 0, 0));
        let current = receive(&mut car).await.cseq().unwrap();
        assert!(mark_ready_generation(link.id, Some(1), true));
        assert!(wait_transport_ready(link.id, Arc::new(Notify::new()), Duration::from_secs(2)).await);

        reply(&mut car, old, "400 Bad Request", &[]).await;
        reply(&mut car, current + 100, "400 Bad Request", &[]).await;
        car.write_all(b"OPTIONS * RTSP/1.0\r\nCSeq: 950\r\nContent-Length: 0\r\n\r\n").await.unwrap();
        assert_eq!(receive(&mut car).await.cseq(), Some(950));
        assert!(!command_rejected(link.id, 1));
        assert!(barrier_reached(link.id, 1));

        for (generation, sequence, status, body) in [
            (1, Some(current), "200 OK", bplist::encode(&Value::dict(vec![("status", Value::int(-1))]))),
            (2, None, "400 Bad Request", Vec::new()),
            (3, None, "200 OK", [bplist::encode(&Value::dict(vec![("status", Value::real(1.0))])), b"\r\n".to_vec()].concat()),
        ] {
            let sequence = if let Some(sequence) = sequence { sequence } else {
                assert!(send(link.id, generation, vec![3], 0, 0));
                receive(&mut car).await.cseq().unwrap()
            };
            reply(&mut car, sequence, status, &body).await;
            tokio::time::timeout(Duration::from_secs(2), async {
                while !command_rejected(link.id, generation) { tokio::task::yield_now().await; }
            }).await.unwrap();
            assert!(!barrier_reached(link.id, generation));
            assert!(!send(link.id, generation, vec![4], 0, 0));
            assert!(channel.session_is_live());
            assert!(mark_ready_generation(link.id, Some(generation), false));
        }
        assert!(send(link.id, 4, vec![5], 0, 0));
        assert_eq!(command_bytes(&bplist::parse(&receive(&mut car).await.body).unwrap()), Some(&[5][..]));
    }

    #[tokio::test]
    async fn link_output_does_not_wait_for_previous_rtsp_response() {
        let _test_lock = OUTPUT_TEST_LOCK.lock();
        use tokio::io::AsyncReadExt;
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let phone = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut car, _) = listener.accept().await.unwrap();
        let (r,w) = phone.into_split();
        let (channel, _) = RtspChannel::spawn(r,w,None);
        let guard = WifiIap2::start(channel, "unit-test", "Test phone", "", Arc::new(EngineShutdown::new()), None);
        // The old write remains in the same RTSP FIFO when the iAP2 link detects a restart.
        assert!(send(guard.id, 0, vec![0xff], 0, 0));
        assert!(mark_ready(guard.id, false));
        assert!(send(guard.id, 1, vec![1,2,3], 0, 0));
        assert!(send(guard.id, 1, vec![4,5,6], 0, 0));
        let requests = tokio::time::timeout(Duration::from_secs(1), async {
            let mut buffer = Vec::new(); let mut chunk = [0;4096]; let mut requests = Vec::new();
            while requests.len() < 2 {
                let n = car.read(&mut chunk).await.unwrap(); assert!(n>0);
                buffer.extend_from_slice(&chunk[..n]);
                requests.extend(crate::rtsp::parse_rtsp_messages(&mut buffer).unwrap());
            }
            requests
        }).await.unwrap();
        for (request, expected) in requests.into_iter().zip([&[1, 2, 3][..], &[4, 5, 6][..]]) {
            assert_eq!(request.first_line, "POST /command RTSP/1.0");
            assert_eq!(command_bytes(&bplist::parse(&request.body).unwrap()), Some(expected));
        }
        let id = guard.id;
        drop(guard);
        assert!(!send(id, 1, vec![7], 0, 0));
    }

    #[test]
    fn audi_setup_does_not_turn_reflected_detect_into_pending_syn_reset() {
        let mut state = Handoff::new_session(933);
        state.startup_detect = Some(StartupDetect::default());
        state.link_ingress.peer_syn = Some(PeerSyn { sequence: 1, offer: Vec::new() });
        let ticket = state.register_packet(true, &DETECT, false, None);
        let fence = state.ingress.get(&ticket).unwrap();
        assert!(fence.established_only && !fence.reset);
        state.startup_detect.as_mut().unwrap().screen_setup_seen = true;
        state.link_ingress.peer_syn = Some(PeerSyn { sequence: 2, offer: Vec::new() });
        let ticket = state.register_packet(true, &DETECT, false, None);
        let fence = state.ingress.get(&ticket).unwrap();
        assert!(fence.established_only && !fence.reset);
        assert_eq!(state.link_ingress.peer_syn.as_ref().unwrap().sequence, 2);
        state.link_previously_established = true;
        let ticket = state.register_packet(true, &DETECT, false, None);
        assert!(state.ingress[&ticket].reset);
    }

    #[test]
    fn audi_startup_detect_retries_after_full_queue_until_syn() {
        let _test_lock = OUTPUT_TEST_LOCK.lock();
        for peer_syn in [false, true] {
            let id = 932;
            *HANDOFF.lock() = Handoff::new_session(id);
            HANDOFF.lock().startup_detect = Some(StartupDetect { screen_setup_seen: true, ..Default::default() });
            let (tx, mut rx) = tokio::sync::mpsc::channel(1);
            assert!(tx.try_send(Outbound::Ready(0)).is_ok());
            *OUTPUT.lock() = Some((id, tx));
            assert!(!queue_startup_detect(id, 0));
            if peer_syn { peer_syn_accepted(id); }
            assert!(matches!(rx.try_recv(), Ok(Outbound::Ready(0))));
            assert_eq!(queue_startup_detect(id, 0), !peer_syn);
            if !peer_syn { assert!(matches!(rx.try_recv(), Ok(Outbound::StartupDetect(0)))); }
            assert!(!queue_startup_detect(id, 0));
            assert!(rx.try_recv().is_err());
            clear_handoff(id);
            *OUTPUT.lock() = None;
        }
    }

    #[tokio::test]
    async fn audi_startup_detect_is_single_use_and_old_or_syn_ready_writes_are_skipped() {
        let _test_lock = OUTPUT_TEST_LOCK.lock();
        use tokio::io::AsyncReadExt;
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let phone = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut car, _) = listener.accept().await.unwrap();
        let (r, w) = phone.into_split();
        let (channel, _rx) = RtspChannel::spawn(r, w, None);
        let start = || WifiIap2::start(channel.clone(), "phone", "Test phone", "audi_mib3", Arc::new(EngineShutdown::new()), None);
        let old = start();
        let old_id = old.id;
        assert!(!queue_startup_detect(old.id, 0));
        screen_setup_accepted(old.id);
        assert!(queue_startup_detect(old.id, 0));
        peer_syn_accepted(old.id);
        assert!(!queue_startup_detect(old.id, 0));
        // Use the same control socket to expose any late writes from the retired writer.
        let current = start();
        drop(old);
        screen_setup_accepted(old_id);
        peer_syn_accepted(old_id);
        assert!(!queue_startup_detect(current.id, 0));
        screen_setup_accepted(current.id);
        assert!(queue_startup_detect(current.id, 0));
        screen_setup_accepted(current.id);
        assert!(!queue_startup_detect(current.id, 0));

        let request = tokio::time::timeout(Duration::from_secs(1), async {
            let mut buffer = Vec::new();
            loop {
                let n = car.read_buf(&mut buffer).await.unwrap();
                assert!(n > 0);
                let messages = crate::rtsp::parse_rtsp_messages(&mut buffer).unwrap();
                if !messages.is_empty() {
                    assert_eq!(messages.len(), 1);
                    return messages.into_iter().next().unwrap();
                }
            }
        }).await.unwrap();
        assert_eq!(command_bytes(&bplist::parse(&request.body).unwrap()), Some(DETECT.as_slice()));

        // A SYN adopted after queueing but before the write must suppress the marker too.
        let next = start();
        drop(current);
        screen_setup_accepted(next.id);
        assert!(queue_startup_detect(next.id, 0));
        peer_syn_accepted(next.id);
        let mut extra = [0u8; 1];
        assert!(tokio::time::timeout(Duration::from_millis(60), car.read(&mut extra)).await.is_err());
    }

    #[tokio::test]
    async fn media_retry_barrier_is_bounded_cancelled_and_generation_scoped() {
        use std::sync::atomic::AtomicBool;
        let budget=Duration::from_millis(80);
        let stop=Arc::new(Notify::new());
        assert!(!wait_ready_barrier(||true,||false,stop.clone(),budget).await);
        assert!(!wait_ready_barrier(||false,||true,stop.clone(),budget).await);
        stop.notify_one();assert!(!wait_ready_barrier(||true,||true,stop.clone(),budget).await);
        let flag=Arc::new(AtomicBool::new(false));let update=flag.clone();
        let worker=crate::callback_context::spawn(async move {tokio::time::sleep(Duration::from_millis(30)).await;update.store(true,Ordering::Release);});
        assert!(wait_ready_barrier(||true,||flag.load(Ordering::Acquire),stop,Duration::from_secs(1)).await);
        worker.await.unwrap();
    }

    #[tokio::test]
    async fn media_attempt_observes_link_reset_even_when_ready_again_before_reply() {
        use std::cell::Cell;

        let ready = TransportReadiness { generation: 3, ready: true };
        let reset = TransportReadiness { generation: 4, ready: false };
        let recovered = TransportReadiness { ready: true, ..reset };
        let snapshot = Cell::new(Some(ready));

        let (_, crossing) = watch_media_attempt(|| snapshot.get(), async { 400 }).await;
        assert!(!crossing, "an ordinary rejection from a ready receiver is final");

        let (status, crossing) = watch_media_attempt(|| snapshot.get(), async {
            snapshot.set(Some(reset));
            tokio::task::yield_now().await;
            snapshot.set(Some(recovered));
            400
        }).await;
        assert_eq!(status, 400);
        assert!(crossing, "reset and reauthentication during SETUP allow a retry");

        let (_, crossing) = watch_media_attempt(|| snapshot.get(), async { 400 }).await;
        assert!(!crossing, "a later audio candidate starts in its own ready generation");

        snapshot.set(Some(reset));
        let (_, crossing) = watch_media_attempt(|| snapshot.get(), async {
            snapshot.set(Some(recovered));
        }).await;
        assert!(crossing, "an attempt that began during negotiation can be retried");

        let (_, crossing) = watch_media_attempt(|| snapshot.get(), async { snapshot.set(None) }).await;
        assert!(!crossing, "a retired AirPlay session cannot retry");
    }

    #[tokio::test]
    async fn media_attempt_observes_not_ready_before_the_generation_changes() {
        use std::cell::Cell;
        let ready = TransportReadiness { generation: 3, ready: true };
        let snapshot = Cell::new(Some(ready));
        let (_, crossing) = watch_media_attempt(|| snapshot.get(), async {
            snapshot.set(Some(TransportReadiness { ready: false, ..ready }));
        }).await;
        assert!(crossing, "the native RTSP reader clears ready before Kotlin advances the generation");
    }

    #[test]
    fn a_registered_restart_invalidates_ready_before_kotlin_handles_it() {
        let _guard = OUTPUT_TEST_LOCK.lock();
        let id = 791;
        *HANDOFF.lock() = Handoff::new_session(id);
        let syn = HANDOFF.lock().register_ingress(true, &peer_syn(6, 24));
        finish_ingress(id, syn);
        assert!(ready_written(id, 0));
        feedback(id, true);
        assert!(can_keep_session());
        assert_eq!(diagnostic_phase(id).1, Some(0));
        HANDOFF.lock().register_ingress(true, &DETECT);
        assert_eq!(diagnostic_phase(id).1, None);
        assert!(!barrier_reached(id, 0));
        assert!(!can_keep_session());
        assert!(!can_keep_generation(id));
        clear_handoff(id);
    }

    #[test]
    fn nbt_handoff_requires_a_successful_poll_started_on_the_current_link() {
        let _guard = OUTPUT_TEST_LOCK.lock();
        let id = 15982;
        let ingress = Ingress::default();
        bind_handoff_session(&ingress, id);
        let old = PairingLink::capture(id).unwrap();
        reach_handoff_barrier(id);
        old.observe_feedback(true);
        assert_eq!(ingress.while_nbt_retirement_ready(old, || 1), Some(1));
        restart_ready_link(id);
        let current = PairingLink::capture(id).unwrap();
        assert_eq!(ingress.while_nbt_retirement_ready(current, || 1), None);
        old.observe_feedback(true);
        assert_eq!(ingress.while_nbt_retirement_ready(current, || 1), None);
        current.observe_feedback(true);
        assert_eq!(ingress.while_nbt_retirement_ready(current, || 1), Some(1));
        current.observe_feedback(false);
        assert!(can_keep_generation(id));
        assert_eq!(ingress.while_nbt_retirement_ready(current, || 1), None);
        current.observe_feedback(true);
        assert_eq!(ingress.while_nbt_retirement_ready(current, || 1), Some(1));
        clear_handoff(id);
    }

    #[test]
    fn nbt_pin_handoff_yields_to_split_restarts_on_either_socket() {
        let _guard = OUTPUT_TEST_LOCK.lock();
        let id = 15980;
        for event in [false, true] {
            for (restart, split) in [(DETECT.to_vec(), 2), (link_packet(0x10, 7, 0, &[]), 6), (peer_syn(7, 24), 16)] {
                let ingress = Ingress::default();
                bind_handoff_session(&ingress, id);
                let syn = HANDOFF.lock().register_ingress(!event, &peer_syn(6, 24));
                finish_ingress(id, syn);
                let proof = PairingLink::capture(id).unwrap();
                reach_handoff_barrier(id);
                feedback(id, true);
                assert_eq!(proof.commit(false, || ()), Some(()));
                assert_eq!(ingress.while_nbt_retirement_ready(proof, || 1), Some(1));

                let prefix = HANDOFF.lock().register_ingress(event, &restart[..split]);
                finish_ingress(id, prefix);
                // A partial frame does not interrupt normal traffic or the ready barrier.
                assert!(can_keep_generation(id));
                assert!(!proof.nbt_retirement_ready(&HANDOFF.lock()));
                assert_eq!(ingress.while_nbt_retirement_ready(proof, || 1), None);
                let suffix = HANDOFF.lock().register_ingress(event, &restart[split..]);
                assert_eq!(ingress.while_nbt_retirement_ready(proof, || 1), None);
                assert!(mark_ready_generation(id, Some(0), false));
                finish_ingress(id, suffix);
                assert!(ready_written(id, 1));
                feedback(id, true);
                assert_eq!(ingress.while_nbt_retirement_ready(proof, || 1), None);
                let current = PairingLink::capture(id).unwrap();
                assert_eq!(ingress.while_nbt_retirement_ready(current, || 1), Some(1));
            }
        }
        clear_handoff(id);
    }

    #[test]
    fn nbt_handoff_ignores_embedded_markers_but_rejects_ingress_overflow() {
        let _guard = OUTPUT_TEST_LOCK.lock();
        let id = 15981;
        let ingress = Ingress::default();
        bind_handoff_session(&ingress, id);
        let proof = PairingLink::capture(id).unwrap();
        assert_eq!(proof.commit(true, || ()), Some(()));
        let syn = HANDOFF.lock().register_ingress(true, &peer_syn(6, 24));
        finish_ingress(id, syn);
        reach_handoff_barrier(id);
        feedback(id, true);
        let data = link_packet(0x40, 7, 10, &DETECT);
        ingress.queue(false, &data[..11]);
        assert_eq!(ingress.while_nbt_retirement_ready(proof, || 1), Some(1));
        ingress.queue(false, &data[11..]);
        for _ in 2..64 { ingress.queue(false, &data); }
        assert_eq!(ingress.while_nbt_retirement_ready(proof, || 1), Some(1));
        ingress.queue(true, &DETECT);
        assert!(ingress.state.lock().overflow);
        assert_eq!(ingress.while_nbt_retirement_ready(proof, || 1), None);
        clear_handoff(id);
    }

    #[test]
    fn bluetooth_retirement_requires_current_ready_and_fresh_health() {
        let _guard = OUTPUT_TEST_LOCK.lock();
        let (tx,mut rx)=mpsc::channel(4);
        *OUTPUT.lock()=Some((77,tx));
        *HANDOFF.lock() = Handoff::new_session(77);
        assert!(!can_keep_session()); feedback(77, true); assert!(!can_keep_session());
        assert!(!mark_ready(76, true)); assert!(!can_keep_session());
        for _ in 0..4 { assert!(send(77, 0, vec![1,2,3], 0, 0)); }
        assert!(!mark_ready(77, true));
        match rx.try_recv().unwrap() { Outbound::Frame(0, data, None, 0, false, 0, false, None)=>assert_eq!(data,vec![1,2,3]), _=>panic!("barrier overtook frame") }
        assert!(mark_ready(77, true)); assert!(!can_keep_session());
        assert!(!barrier_reached(77, 0));
        for _ in 0..3 { assert!(matches!(rx.try_recv().unwrap(), Outbound::Frame(0, _, None, 0, false, 0, false, None))); }
        let token=match rx.try_recv().unwrap() { Outbound::Ready(t)=>t, _=>panic!("expected barrier") };
        ready_written(77,token);
        assert!(barrier_reached(77, token));
        assert!(!barrier_reached(76, token));
        assert!(!barrier_reached(77, token + 1));
        assert!(can_keep_generation(77)); assert!(!can_keep_generation(76));
        assert_eq!(while_retirement_ready(77, token, || 1), Some(1));
        assert_eq!(while_retirement_ready(77, token + 1, || 1), None);
        assert_eq!(while_retirement_ready(76, token, || 1), None);
        clear_handoff(76); assert!(can_keep_session());
        HANDOFF.lock().health = Some(std::time::Instant::now() - Duration::from_secs(6));
        assert_eq!(while_retirement_ready(77, token, || 1), None);
        assert!(!can_keep_session()); feedback(77, true); mark_ready(77, false); assert!(!can_keep_session());
        mark_ready(77,true);
        let token=match rx.try_recv().unwrap() { Outbound::Ready(t)=>t, _=>panic!("expected barrier") };
        mark_ready(77,false); ready_written(77,token); assert!(!can_keep_session());
        assert!(mark_ready(77, true));
        let token=match rx.try_recv().unwrap() { Outbound::Ready(t)=>t, _=>panic!("expected barrier") };
        assert!(take_rtsp_end(77));
        ready_written(77,token);
        assert!(!mark_ready(77, true));
        assert!(!can_keep_session());
        clear_handoff(77); assert!(!can_keep_session()); *OUTPUT.lock()=None;
    }
    #[test]
    fn stale_generation_and_queue_overflow_are_rejected() {
        let _guard = OUTPUT_TEST_LOCK.lock();
        let (tx, mut rx) = mpsc::channel(1);
        *HANDOFF.lock() = Handoff::new_session(999);
        *OUTPUT.lock() = Some((999, tx));
        assert!(!send(998, 0, vec![1], 0, 0));
        assert_eq!(send_capacity(999, 0), Some(1));
        assert!(send(999, 0, vec![1], 0, 0));
        assert_eq!(send_capacity(999, 0), Some(0));
        assert!(!send(999, 0, vec![2], 0, 0));
        assert!(!send(999, 0, vec![0; 65536], 0, 0));
        assert!(mark_ready_generation(999, Some(0), false));
        assert!(!mark_ready_generation(999, Some(0), true));
        assert!(!mark_ready_generation(999, Some(0), false));
        assert_eq!(send_capacity(999, 0), None);
        let Outbound::Frame(retired, _, _, _, _, _, _, _) = rx.try_recv().unwrap() else { panic!("expected old output"); };
        assert!(!current_write(999, retired, false));
        assert!(!send(999, 0, vec![2], 0, 0));
        assert!(send(999, 1, vec![2], 0, 0));
        let Outbound::Frame(current, _, _, _, _, _, _, _) = rx.try_recv().unwrap() else { panic!("expected fresh output"); };
        assert!(current_write(999, current, false));
        assert!(take_rtsp_end(999));
        assert!(!current_write(999, current, false));
        clear_handoff(999);
        *OUTPUT.lock() = None;
    }

    #[tokio::test]
    async fn cancellation_wakes_a_first_write_that_is_waiting_for_socket_capacity() {
        let _test_lock = OUTPUT_TEST_LOCK.lock();
        let id = 778;
        *HANDOFF.lock() = Handoff::new_session(id);
        let start = WriteStart { id, generation: 0, startup_detect: false, ticket: -4, syn_ack: false, hud_start: None, first_write_deadline: 0, live_first: false, hud_replay: None };
        let waiting = start.prefix(
            1,
            std::future::pending::<std::io::Result<()>>,
            || panic!("cancelled packet reached the socket"),
            None,
        );
        let cancel = async { tokio::task::yield_now().await; cancel_pending_start(id, 0, 4); };
        let (written, ()) = tokio::join!(waiting, cancel);
        assert_eq!(written.unwrap(), None);
        assert_eq!(take_write_completions(id, 0), vec![4, -1]);
        cancel_pending_start(id, 0, 4);
        start.complete(false);
        assert!(take_write_completions(id, 0).is_empty());
        assert!(HANDOFF.lock().cancelled_writes.is_empty());
        assert!(mark_ready_generation(id, Some(0), false));
        let old = WriteStart { id, generation: 0, startup_detect: false, ticket: 7, syn_ack: false, hud_start: None, first_write_deadline: 0, live_first: false, hud_replay: None };
        assert!(old.try_first_write(1, || panic!("retired packet reached the socket")).is_none());
        let current = WriteStart { id, generation: 1, startup_detect: false, ticket: -8, syn_ack: false, hud_start: None, first_write_deadline: 0, live_first: false, hud_replay: None };
        assert_eq!(current.prefix(1, || std::future::ready(Ok(())), || Ok(1), None).await.unwrap(), Some(1));
        current.complete(true);
        let completed = take_write_completions(id, 1);
        assert_eq!(completed[0], 8);
        assert!(completed[1] >= 0);
        clear_handoff(id);
    }

    #[test]
    fn written_hud_replays_survive_reauthentication_independently() {
        let _test_lock = OUTPUT_TEST_LOCK.lock();
        let id = 783;
        *HANDOFF.lock() = Handoff::new_session(id);
        let start = |generation, message, maneuver_index| WriteStart {
            id, generation, startup_detect: false, ticket: -4, syn_ack: false,
            hud_start: Some(AtomicBool::default()), first_write_deadline: 0, live_first: false,
            hud_replay: HudReplay::new(10, 42, message, maneuver_index),
        };
        assert!(!hud_write_started(id, 0, 4));
        assert_eq!(start(0, 0x5202, 0).write_if_current(2, || Ok(1)).unwrap().unwrap(), 1);
        assert!(hud_write_started(id, 0, 4));
        assert!(mark_ready_generation(id, Some(0), false));
        assert!(!hud_write_started(id, 0, 4));
        assert!(!hud_write_started(id, 1, 4));
        assert!(hud_replay_written(id, 10, 42, 0x5202, 0));
        assert!(!hud_replay_written(id, 10, 42, 0x5202, 1));
        assert!(!hud_replay_written(id, 10, 42, 0x5201, 0));
        assert!(!hud_replay_written(id, 10, 42, 0x5204, 0));
        assert!(!hud_replay_written(id, 10, 43, 0x5202, 0));
        assert!(start(1, 0x5202, 0).write_if_current(2, || panic!("duplicate replay")).is_none());
        assert_eq!(start(1, 0x5202, 1).write_if_current(2, || Ok(2)).unwrap().unwrap(), 2);
        assert!(hud_replay_written(id, 10, 42, 0x5202, 1));
        assert_eq!(start(1, 0x5201, 0).write_if_current(2, || Ok(2)).unwrap().unwrap(), 2);
        assert_eq!(start(1, 0x5204, 0).write_if_current(2, || Ok(2)).unwrap().unwrap(), 2);
        assert!(hud_replay_written(id, 10, 42, 0x5201, 0));
        assert!(hud_replay_written(id, 10, 42, 0x5204, 0));
        assert!(!hud_replay_written(id, 10, 43, 0x5204, 0));
        clear_handoff(id);
    }

    #[test]
    fn queued_ingress_blocks_only_an_unstarted_message_until_stop_or_detect_is_processed() {
        let _test_lock = OUTPUT_TEST_LOCK.lock();
        let id = 779;
        *HANDOFF.lock() = Handoff::new_session(id);
        let optional = WriteStart { id, generation: 0, startup_detect: false, ticket: -4, syn_ack: false, hud_start: None, first_write_deadline: 0, live_first: false, hud_replay: None };
        let required = WriteStart { id, generation: 0, startup_detect: false, ticket: 0, syn_ack: false, hud_start: None, first_write_deadline: 0, live_first: false, hud_replay: None };
        let stop = HANDOFF.lock().register_ingress(true, &[0x52, 0x03]);
        assert!(optional.try_first_write(1, || panic!("optional write overtook STOP")).is_none());
        assert_eq!(required.try_first_write(1, || Ok(1)).unwrap().unwrap(), 1);
        cancel_pending_start(id, 0, 4);
        finish_ingress(id, stop);
        assert!(optional.try_first_write(1, || panic!("cancelled write reached the socket")).is_none());

        let syn = HANDOFF.lock().register_ingress(true, &peer_syn(6, 24));
        finish_ingress(id, syn);
        let first = HANDOFF.lock().register_ingress(true, &DETECT[..2]);
        let last = HANDOFF.lock().register_ingress(true, &DETECT[2..]);
        finish_ingress(id, first);
        assert_eq!(required.try_first_write(1, || panic!("old write overtook DETECT")).unwrap().unwrap_err().kind(),
            std::io::ErrorKind::WouldBlock);
        assert!(mark_ready_generation(id, Some(0), false));
        finish_ingress(id, last);
        assert!(required.try_first_write(1, || panic!("retired write reached the socket")).is_none());
        clear_handoff(id);
    }

    #[tokio::test]
    async fn a_split_reset_fences_first_bytes_and_ready_without_truncating_a_started_record() {
        let _guard = OUTPUT_TEST_LOCK.lock();
        let id = 784;
        *HANDOFF.lock() = Handoff::new_session(id);
        let start = WriteStart { id, generation: 0, startup_detect: false, ticket: 4, syn_ack: false,
            hud_start: None, first_write_deadline: 0, live_first: false, hud_replay: None };
        let syn = HANDOFF.lock().register_ingress(true, &peer_syn(6, 24));
        finish_ingress(id, syn);
        assert_eq!(start.try_first_write(2, || Ok(1)).unwrap().unwrap(), 1);

        let reset = link_packet(0x10, 6, 0, &[]);
        let first = HANDOFF.lock().register_ingress(true, &reset[..4]);
        finish_ingress(id, first);
        let last = HANDOFF.lock().register_ingress(true, &reset[4..]);
        assert_eq!(start.try_first_write(1, || Ok(1)).unwrap().unwrap_err().kind(), std::io::ErrorKind::WouldBlock);
        assert!(!ready_written(id, 0));
        assert!(mark_ready_generation(id, Some(0), false));
        start.finish_tracked(2, 1, || std::future::ready(Ok(())), |offset| {
            assert_eq!(offset, 1);
            Ok(1)
        }).await.unwrap();
        finish_ingress(id, last);
        assert!(start.try_first_write(1, || Ok(1)).is_none());
        clear_handoff(id);
    }

    #[test]
    fn a_fresh_valid_syn_fences_an_established_link_and_negotiating_syns_do_not() {
        let _guard = OUTPUT_TEST_LOCK.lock();
        let id = 785;
        *HANDOFF.lock() = Handoff::new_session(id);
        let start = WriteStart { id, generation: 0, startup_detect: false, ticket: 0, syn_ack: false,
            hud_start: None, first_write_deadline: 0, live_first: false, hud_replay: None };
        for (sequence, maximum) in [(6, 24), (7, 24), (7, 24)] {
            let ticket = HANDOFF.lock().register_ingress(true, &peer_syn(sequence, maximum));
            assert_eq!(start.try_first_write(1, || Ok(1)).unwrap().unwrap(), 1);
            finish_ingress(id, ticket);
        }
        assert!(ready_written(id, 0));
        let duplicate = HANDOFF.lock().register_ingress(true, &peer_syn(7, 24));
        assert_eq!(start.try_first_write(1, || Ok(1)).unwrap().unwrap(), 1);
        finish_ingress(id, duplicate);

        let next = peer_syn(7, 25);
        let first = HANDOFF.lock().register_ingress(true, &next[..16]);
        finish_ingress(id, first);
        let last = HANDOFF.lock().register_ingress(true, &next[16..]);
        assert_eq!(start.try_first_write(1, || Ok(1)).unwrap().unwrap_err().kind(), std::io::ErrorKind::WouldBlock);
        assert!(!ready_written(id, 0));
        finish_ingress(id, last);
        clear_handoff(id);
    }

    #[test]
    fn rtsp_readers_keep_independent_frame_prefixes_and_one_link_identity() {
        let mut state = Handoff::new_session(1);
        let mut register = |event, bytes: &[u8]| {
            let mut frame = IngressFrame { event, bytes: bytes.to_vec(), ticket: 0, written_syn_ack: 0,
                count: 0, received_at_ms: 0, standalone: false, reply_generation: None };
            frame.register(&mut state);
            state.ingress[&frame.ticket]
        };
        let syn = peer_syn(6, 24);
        assert!(!register(true, &syn[..8]).established_only);
        assert!(!register(false, &link_packet(0x40, 8, 1, &[1, 2])).reset);
        assert!(register(true, &syn[8..]).established_only);
        assert!(register(false, &DETECT).reset);
    }

    #[test]
    fn retired_file_tail_is_skipped_even_when_it_starts_with_detect() {
        for finish_old in [true, false] {
            let mut state = LinkIngress::default();
            let old = link_packet(0x40, 8, 2, &[&[1, 2][..], &DETECT, &[0; 64]].concat());
            state.register(1, false, &old[..11], false);
            state.retire_partial(false);
            state.register(2, true, &peer_syn(8, 24), false);
            let new = peer_syn(9, 24);
            if !finish_old {
                state.register(3, false, &old[11..16], false);
                state.register(3, false, &[0xff], false);
            }
            let wire = if finish_old { [&old[11..], new.as_slice()].concat() } else { new };
            state.register(3, false, &wire[..1], false);
            let fence = state.register(4, false, &wire[1..], false);
            assert!(!fence.reset);
            assert!(fence.established_only);
        }
    }

    #[test]
    fn valid_link_payload_does_not_create_a_detect_reset_or_syn_fence() {
        let _guard = OUTPUT_TEST_LOCK.lock();
        let id = 786;
        *HANDOFF.lock() = Handoff::new_session(id);
        let start = WriteStart { id, generation: 0, startup_detect: false, ticket: 0, syn_ack: false,
            hud_start: None, first_write_deadline: 0, live_first: false, hud_replay: None };
        let syn = HANDOFF.lock().register_ingress(true, &peer_syn(6, 24));
        finish_ingress(id, syn);
        assert!(ready_written(id, 0));
        let embedded = [DETECT.as_slice(), &link_packet(0x10, 7, 0, &[]), &peer_syn(8, 24)].concat();
        let data = link_packet(0x40, 7, 10, &embedded);
        let first = HANDOFF.lock().register_ingress(true, &data[..12]);
        finish_ingress(id, first);
        let last = HANDOFF.lock().register_ingress(true, &data[12..]);
        assert_eq!(start.try_first_write(1, || Ok(1)).unwrap().unwrap(), 1);
        finish_ingress(id, last);
        // A complete marker immediately after the packet is a link restart.
        let last = HANDOFF.lock().register_ingress(true, &[data.as_slice(), DETECT.as_slice()].concat());
        assert_eq!(start.try_first_write(1, || Ok(1)).unwrap().unwrap_err().kind(), std::io::ErrorKind::WouldBlock);
        finish_ingress(id, last);
        clear_handoff(id);
    }

    #[test]
    fn first_normal_output_activates_a_fresh_syn_fence_already_in_the_ingress_queue() {
        let _guard = OUTPUT_TEST_LOCK.lock();
        let id = 787;
        *HANDOFF.lock() = Handoff::new_session(id);
        let (send_frames, mut frames) = mpsc::channel(2);
        *OUTPUT.lock() = Some((id, send_frames));
        let first = HANDOFF.lock().register_ingress(true, &peer_syn(6, 24));
        finish_ingress(id, first);
        let pending = HANDOFF.lock().register_ingress(true, &peer_syn(7, 24));

        let syn_ack = link_packet(0xc0, 100, 0, &[1, 8, 0, 24, 0, 0, 0, 0, 0, 0, 10, 0, 2]);
        assert!(send(id, 0, syn_ack, 0, 0));
        assert!(!HANDOFF.lock().restart_pending());
        assert!(send(id, 0, link_packet(0x40, 100, 10, &[0x40, 0x40]), 0, 0));
        assert!(HANDOFF.lock().restart_pending());
        assert!(!ready_written(id, 0));

        assert!(mark_ready_generation(id, Some(0), false));
        finish_ingress(id, pending);
        assert!(!HANDOFF.lock().restart_pending());
        assert!(matches!(frames.try_recv(), Ok(Outbound::Frame(0, ..))));
        assert!(matches!(frames.try_recv(), Ok(Outbound::Frame(0, ..))));
        close_output(id);
        clear_handoff(id);
    }

    #[test]
    fn a_rejected_generation_keeps_transport_framing_for_its_replacement() {
        let _guard = OUTPUT_TEST_LOCK.lock();
        let id = 788;
        *HANDOFF.lock() = Handoff::new_session(id);
        let syn = HANDOFF.lock().register_ingress(true, &peer_syn(6, 24));
        finish_ingress(id, syn);
        let data = link_packet(0x40, 7, 10, &DETECT);
        let prefix = HANDOFF.lock().register_ingress(true, &data[..11]);
        finish_ingress(id, prefix);
        assert!(reject_command(id, 0));
        assert!(mark_ready_generation(id, Some(0), false));

        let suffix = [&data[11..], peer_syn(7, 24).as_slice()].concat();
        let syn = HANDOFF.lock().register_ingress(true, &suffix);
        assert!(!HANDOFF.lock().restart_pending());
        finish_ingress(id, syn);
        let reset = HANDOFF.lock().register_ingress(true, &link_packet(0x10, 7, 0, &[]));
        assert!(HANDOFF.lock().restart_pending());
        finish_ingress(id, reset);
        clear_handoff(id);
    }

    fn link_packet(control: u8, sequence: u8, session: u8, payload: &[u8]) -> Vec<u8> {
        let length = 9 + if payload.is_empty() { 0 } else { payload.len() + 1 };
        let [hi, lo] = (length as u16).to_be_bytes();
        let checksum = |data: &[u8]| data.iter().fold(0u8, |sum, &byte| sum.wrapping_sub(byte));
        let mut data = vec![0xff, 0x5a, hi, lo, control, sequence, 0, session];
        data.push(checksum(&data));
        if !payload.is_empty() {
            data.extend_from_slice(payload);
            data.push(checksum(payload));
        }
        data
    }

    fn peer_syn(sequence: u8, maximum: u8) -> Vec<u8> {
        link_packet(0x80, sequence, 0, &[1, 8, 0, maximum, 0, 0, 0, 0, 0, 0, 10, 0, 2])
    }

    #[test]
    fn rtsp_raw_iap_reply_keeps_both_request_fragments_and_shares_restart_fences() {
        let mut state = Handoff::new_session(13);
        let syn = peer_syn(6, 24);
        let payload = link_packet(0x40, 8, 1, &DETECT);
        for event in [true, false] { state.register_ingress(event, &payload[..9]); }
        let ticket = state.register_packet(false, &syn, true, Some(0));
        assert!(state.ingress[&ticket].established_only);
        for event in [true, false] {
            assert_eq!(state.link_ingress.partial[usize::from(event)], payload[..9]);
            let tail = state.register_ingress(event, &payload[9..]);
            assert!(!state.ingress[&tail].reset);
            state.register_ingress(event, &payload[..9]);
        }
        let reset = state.register_packet(true, &DETECT, true, Some(0));
        assert!(state.ingress[&reset].reset);
        assert_eq!(state.link_ingress.retired_suffix, [payload.len() - 9; 2]);
    }

    #[tokio::test]
    async fn track_authority_ends_at_reset_ingress_even_before_the_worker_runs() {
        let _guard = OUTPUT_TEST_LOCK.lock();
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (_peer, _) = listener.accept().await.unwrap();
        let (r, w) = socket.into_split();
        let (control, _inbound) = RtspChannel::spawn(r, w, None);
        let id = 791;
        let mut state = Handoff::new_session(id);
        state.channel = Arc::downgrade(&control);
        *HANDOFF.lock() = state;
        for generation in 0..2 {
            let syn = HANDOFF.lock().register_ingress(true, &peer_syn(6, 24));
            finish_ingress(id, syn);
            assert!(track_current(id, generation));
            assert!(ready_written(id, generation));
            assert!(track_current(id, generation));
            let repeat = HANDOFF.lock().register_ingress(true, &peer_syn(6, 24));
            assert!(track_current(id, generation));
            finish_ingress(id, repeat);
            let ticket = HANDOFF.lock().register_ingress(true, &DETECT);
            assert!(destination_current(id, generation));
            assert!(!track_current(id, generation));
            assert!(mark_ready_generation(id, Some(generation), false));
            finish_ingress(id, ticket);
            assert!(!track_current(id, generation));
        }
        assert!(track_current(id, 2));
        clear_handoff(id);
        assert!(!track_current(id, 2));
    }

    #[tokio::test]
    async fn rtsp_raw_iap_reply_cannot_cross_a_restart_but_tunnel_detect_then_syn_can() {
        let _guard = OUTPUT_TEST_LOCK.lock();
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (_peer, _) = listener.accept().await.unwrap();
        let (r, w) = socket.into_split();
        let (control, _inbound) = RtspChannel::spawn(r, w, None);
        let shutdown = Arc::new(EngineShutdown::new());
        let id = 796;
        let mut state = Handoff::new_session(id);
        state.channel = Arc::downgrade(&control);
        state.shutdown = Arc::downgrade(&shutdown);
        *HANDOFF.lock() = state;
        let ingress = control.iap_ingress();
        let syn = peer_syn(3, 24);
        assert!(!ingress.queue_tunnel_payload(id, 0, &syn));
        ingress.bind(id);
        assert!(!ingress.queue_tunnel_payload(id + 1, 0, &syn));
        assert!(ingress.queue_tunnel_payload(id, 0, &syn));
        assert!(ingress.queue_tunnel_payload(id, 0, &DETECT));
        assert!(HANDOFF.lock().restart_pending());
        assert!(!ingress.queue_link_payload(id, 0, false, &syn));
        assert!(ingress.queue_tunnel_payload(id, 0, &syn));
        assert_eq!(ingress_fence(id, 0), 3);
        assert!(ingress.state.lock().frames.iter().all(|f| f.standalone && !f.event && f.reply_generation.is_none()));
        for ticket in 1..=3 { finish_ingress(id, ticket); }
        assert!(mark_ready_generation(id, Some(0), false));
        assert!(!ingress.queue_tunnel_payload(id, 0, &DETECT));
        assert!(ingress.queue_link_payload(id, 1, true, &syn));
        assert_eq!(ingress.state.lock().frames.back().unwrap().reply_generation, Some(1));
        assert!(reject_command(id, 1));
        assert!(mark_ready_generation(id, Some(1), false));
        assert!(HANDOFF.lock().link_ingress.peer_syn.is_none(), "rejected reply must not seed the next handshake");
        shutdown.request(true);
        assert!(!ingress.queue_link_payload(id, 2, true, &syn));
        assert!(!ingress.queue_tunnel_payload(id, 2, &syn));
        assert_eq!(ingress_fence(id, 0), 4);
        clear_handoff(id);
    }

    #[test]
    fn rtsp_raw_iap_reply_requires_checked_whole_records() {
        let ack = link_packet(0x40, 8, 0, &[]);
        let syn = peer_syn(6, 24);
        let valid = [&DETECT[..], &ack, &syn].concat();
        assert!(valid_link_payload(&valid));
        assert!(!valid_link_payload(&[]));
        for frame in [&DETECT[..], &ack, &syn] {
            assert!(valid_link_payload(frame));
            for end in 1..frame.len() { assert!(!valid_link_payload(&frame[..end])); }
            for pos in 0..frame.len() {
                let mut corrupt = frame.to_vec();
                corrupt[pos] ^= 1;
                assert!(!valid_link_payload(&corrupt));
                assert!(!valid_link_payload(&[&ack[..], &corrupt].concat()));
            }
        }
        let mut no_payload = ack;
        no_payload[3] += 1;
        no_payload[8] = no_payload[8].wrapping_sub(1);
        no_payload.push(0);
        assert!(!valid_link_payload(&no_payload));
        assert!(!valid_link_payload(&[&valid[..], &[0xff]].concat()));
        assert!(!valid_link_payload(&DETECT.repeat(11_000)));
    }

    #[tokio::test]
    async fn rtsp_raw_iap_reply_matches_channel_sequence_and_live_generation_once() {
        use tokio::io::AsyncWriteExt;
        async fn post(channel: &RtspChannel, id: u64, generation: u64) -> i32 {
            let start = WriteStart { id, generation, startup_detect: false, ticket: 0, syn_ack: false,
                hud_start: None, first_write_deadline: 0, live_first: false, hud_replay: None };
            channel.post_guarded("/command", &iap(DETECT.to_vec()), "application/x-apple-binary-plist", None,
                Some(&start)).await.unwrap().unwrap()
        }
        async fn reply(peer: &mut tokio::net::TcpStream, seq: i32, status: u16, data: &[u8]) {
            let mut wire = format!("RTSP/1.0 {status} Test\r\nCSeq: {seq}\r\nContent-Length: {}\r\n\r\n", data.len()).into_bytes();
            wire.extend_from_slice(data);
            peer.write_all(&wire).await.unwrap();
        }
        async fn fence(peer: &mut tokio::net::TcpStream, rx: &mut mpsc::UnboundedReceiver<crate::rtsp::RtspMessage>) {
            peer.write_all(b"OPTIONS * RTSP/1.0\r\nCSeq: 900\r\n\r\n").await.unwrap();
            let msg = tokio::time::timeout(Duration::from_secs(2), rx.recv()).await.unwrap().unwrap();
            assert_eq!(msg.cseq(), Some(900));
        }

        let _guard = OUTPUT_TEST_LOCK.lock();
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut car_control, _) = listener.accept().await.unwrap();
        let (r, w) = socket.into_split();
        let (control, mut inbound) = RtspChannel::spawn(r, w, None);
        control.set_session_uri(crate::rtsp_uri::SessionUri::new("127.0.0.1", 795).unwrap()).unwrap();
        let socket = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut car_event, _) = listener.accept().await.unwrap();
        let (r, w) = socket.into_split();
        let (event, mut events) = control.spawn_event(r, w, None, Arc::new(|_, _| {}));
        let shutdown = Arc::new(EngineShutdown::new());
        let id = 795;
        let mut state = Handoff::new_session(id);
        state.channel = Arc::downgrade(&control);
        state.shutdown = Arc::downgrade(&shutdown);
        *HANDOFF.lock() = state;
        let ingress = control.iap_ingress();
        ingress.bind(id);

        let old = post(&control, id, 0).await;
        assert!(mark_ready_generation(id, Some(0), false));
        let current = post(&control, id, 1).await;
        let syn = peer_syn(3, 24);
        reply(&mut car_event, current, 200, &syn).await;
        fence(&mut car_event, &mut events).await;
        reply(&mut car_control, old, 200, &syn).await;
        reply(&mut car_control, current + 100, 200, &syn).await;
        reply(&mut car_control, current, 100, &syn).await;
        fence(&mut car_control, &mut inbound).await;
        assert!(ingress.state.lock().frames.is_empty());

        reply(&mut car_control, current, 200, &DETECT).await;
        reply(&mut car_control, current, 200, &syn).await;
        fence(&mut car_control, &mut inbound).await;
        let sequence = post(&event, id, 1).await;
        reply(&mut car_event, sequence, 200, &syn).await;
        fence(&mut car_event, &mut events).await;
        {
            let queue = ingress.state.lock();
            assert_eq!(queue.frames.len(), 2);
            assert!(queue.frames.iter().all(|f| f.standalone && f.reply_generation == Some(1)));
            assert_eq!((queue.frames[0].event, queue.frames[0].ticket, &queue.frames[0].bytes[..]), (false, 1, &DETECT[..]));
            assert_eq!((queue.frames[1].event, queue.frames[1].ticket, &queue.frames[1].bytes), (true, 2, &syn));
        }
        for (status, bytes) in [(200, &syn[..8]), (204, &syn[..]), (200, &iap(syn.clone())[..])] {
            let sequence = post(&control, id, 1).await;
            reply(&mut car_control, sequence, status, bytes).await;
            reply(&mut car_control, sequence, 200, &syn).await;
        }
        fence(&mut car_control, &mut inbound).await;
        assert_eq!(ingress.state.lock().frames.len(), 2);
        let after_end = post(&control, id, 1).await;
        car_event.write_all(b"TEARDOWN / RTSP/1.0\r\nCSeq: 90\r\n\r\n").await.unwrap();
        tokio::time::timeout(Duration::from_secs(2), control.wait_for_session_end()).await.unwrap();
        reply(&mut car_control, after_end, 200, &syn).await;
        fence(&mut car_control, &mut inbound).await;
        assert_eq!(ingress.state.lock().frames.len(), 2);
        assert!(!command_rejected(id, 1));
        clear_handoff(id);
    }

    #[test]
    fn hud_start_without_a_source_permit_is_terminal_but_retransmission_can_write() {
        let _test_lock = OUTPUT_TEST_LOCK.lock();
        let id = 782;
        *HANDOFF.lock() = Handoff::new_session(id);
        let first = WriteStart { id, generation: 0, startup_detect: false, ticket: -4, syn_ack: false,
            hud_start: Some(AtomicBool::default()), first_write_deadline: 0, live_first: false, hud_replay: None };
        assert!(first.try_first_write(1, || panic!("HUD start reached the socket without a source permit")).is_none());
        first.complete(false);
        assert_eq!(take_write_completions(id, 0), vec![4, -2]);
        let retry = WriteStart { id, generation: 0, startup_detect: false, ticket: -5, syn_ack: false, hud_start: None, first_write_deadline: 0, live_first: false, hud_replay: None };
        assert_eq!(retry.try_first_write(1, || Ok(1)).unwrap().unwrap(), 1);
        let completed = take_write_completions(id, 0);
        assert_eq!(completed.len(), 2);
        assert_eq!(completed[0], 5);
        assert!(completed[1] >= 0);
        clear_handoff(id);
    }

    #[tokio::test]
    async fn first_write_deadline_blocks_stale_output_but_allows_a_started_record_to_finish() {
        let _guard = OUTPUT_TEST_LOCK.lock();
        let id = 784;
        *HANDOFF.lock() = Handoff::new_session(id);
        let mut start = WriteStart { id, generation: 0, startup_detect: false, ticket: -4, syn_ack: false,
            hud_start: None, first_write_deadline: crate::timing::monotonic_nanos() / 1_000_000 + 1_000, live_first: false, hud_replay: None };
        assert_eq!(start.try_first_write(3, || Ok(1)).unwrap().unwrap(), 1);
        start.first_write_deadline = crate::timing::monotonic_nanos() / 1_000_000;
        assert!(start.try_first_write(3, || panic!("expired first write reached socket")).is_none());
        start.finish_tracked(3, 1, || std::future::ready(Ok(())), |_| Ok(2)).await.unwrap();
        assert_eq!(take_write_completions(id, 0).len(), 2);
        clear_handoff(id);
    }

    #[tokio::test]
    async fn tracked_write_publishes_completion_only_after_its_final_byte() {
        let _guard = OUTPUT_TEST_LOCK.lock();
        let id = 783;
        *HANDOFF.lock() = Handoff::new_session(id);
        let start = WriteStart { id, generation: 0, startup_detect: false, ticket: -4, syn_ack: false, hud_start: None, first_write_deadline: 0, live_first: false, hud_replay: None };
        assert_eq!(start.try_first_write(3, || Ok(1)).unwrap().unwrap(), 1);
        assert!(take_write_completions(id, 0).is_empty());
        cancel_pending_start(id, 0, 4);
        assert!(take_write_completions(id, 0).is_empty());
        start.finish_tracked(3, 1, || std::future::ready(Ok(())), |_| Ok(2)).await.unwrap();
        let writes = take_write_completions(id, 0);
        assert_eq!(writes.len(), 2);
        assert_eq!(writes[0], 4);
        assert!(writes[1] >= 0);
        assert!(HANDOFF.lock().cancelled_writes.is_empty());
        clear_handoff(id);
    }

    #[test]
    fn cancel_queued_write_releases_its_sequence_before_the_writer_reaches_it() {
        let _guard = OUTPUT_TEST_LOCK.lock();
        let id = 797;
        *HANDOFF.lock() = Handoff::new_session(id);
        let old = WriteStart { id, generation: 0, startup_detect: false, ticket: -4, syn_ack: false,
            hud_start: None, first_write_deadline: 0, live_first: false, hud_replay: None };
        let fresh = WriteStart { ticket: -5, hud_start: None, ..old };
        cancel_pending_start(id, 0, 4);
        assert_eq!(take_write_completions(id, 0), vec![4, -1]);
        assert!(old.try_first_write(1, || panic!("cancelled frame reached the socket")).is_none());
        assert_eq!(fresh.try_first_write(1, || Ok(1)).unwrap().unwrap(), 1);
        old.complete(false);
        let completed = take_write_completions(id, 0);
        assert_eq!(completed.len(), 2);
        assert_eq!(completed[0], 5);
        assert!(completed[1] >= 0);
        clear_handoff(id);
    }

    #[tokio::test]
    async fn late_eak_write_cannot_complete_a_reused_ticket_after_link_reset() {
        let _guard = OUTPUT_TEST_LOCK.lock();
        let id = 807;
        set_handoff_session(id);
        let retry = |generation, ticket| WriteStart {
            id, generation, ticket, startup_detect: false, syn_ack: false, hud_start: None,
            first_write_deadline: 0, live_first: false, hud_replay: None,
        };
        // Leave one completion unread and another write in progress across the reset.
        assert_eq!(retry(0, -3).try_first_write(1, || Ok(1)).unwrap().unwrap(), 1);
        let old = retry(0, -4);
        assert_eq!(old.try_first_write(3, || Ok(1)).unwrap().unwrap(), 1);
        cancel_pending_start(id, 0, 4);
        cancel_pending_start(id, 0, 4);
        assert!(mark_ready_generation(id, Some(0), false));
        let current = retry(1, -4);
        assert_eq!(current.try_first_write(3, || Ok(1)).unwrap().unwrap(), 1);
        old.finish_tracked(3, 1, || std::future::ready(Ok(())), |_| Ok(2)).await.unwrap();
        cancel_pending_start(id, 0, 4);
        cancel_pending_start(id, 1, 4);
        assert!(take_write_completions(id, 0).is_empty());
        assert!(take_write_completions(id, 1).is_empty());
        current.finish_tracked(3, 1, || std::future::ready(Ok(())), |_| Ok(2)).await.unwrap();
        cancel_pending_start(id, 1, 4);
        let written = take_write_completions(id, 1);
        assert_eq!(written.len(), 2);
        assert_eq!(written[0], 4);
        assert!(written[1] >= 0);
        assert!(take_write_completions(id, 1).is_empty());
        clear_handoff(id);
    }

    #[tokio::test]
    async fn enqueue_snapshots_only_the_syn_ack_whose_final_byte_has_been_written() {
        let _guard = OUTPUT_TEST_LOCK.lock();
        let id = 781;
        *HANDOFF.lock() = Handoff::new_session(id);
        let ingress = Ingress::default();
        ingress.queue(false, &[0x80]);
        ingress.bind(id);
        let start = WriteStart { id, generation: 0, startup_detect: false, ticket: 9, syn_ack: true, hud_start: None, first_write_deadline: 0, live_first: false, hud_replay: None };
        assert_eq!(start.try_first_write(3, || Ok(1)).unwrap().unwrap(), 1);
        ingress.queue(true, &[0x40]);
        start.finish_tracked(3, 1, || std::future::ready(Ok(())), |_| Ok(2)).await.unwrap();
        ingress.queue(false, &[0x41]);
        let state = ingress.state.lock();
        assert_eq!(state.frames.iter().map(|frame| frame.ticket).collect::<Vec<_>>(), vec![1, 2, 3]);
        assert_eq!(state.frames.iter().map(|frame| frame.written_syn_ack).collect::<Vec<_>>(), vec![0, 0, 9]);
        assert_eq!(ingress_fence(id, 0), 3);
        drop(state);
        clear_handoff(id);
    }

    #[tokio::test]
    async fn rtsp_readers_register_before_either_dispatcher_consumes_the_command() {
        use tokio::io::AsyncWriteExt;
        let _guard = OUTPUT_TEST_LOCK.lock();
        let id = 782;
        *HANDOFF.lock() = Handoff::new_session(id);
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let control = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut control_peer, _) = listener.accept().await.unwrap();
        let (r, w) = control.into_split();
        let (control, mut control_inbound) = RtspChannel::spawn(r, w, None);
        let ingress = control.iap_ingress();
        ingress.bind(id);
        let event = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut event_peer, _) = listener.accept().await.unwrap();
        let (r, w) = event.into_split();
        let (_event, mut event_inbound) = control.spawn_event(r, w, None, Arc::new(|_, _| {}));
        let syn = peer_syn(6, 24);
        for (bytes, peer, inbound) in [
            (syn.as_slice(), &mut control_peer, &mut control_inbound),
            (&DETECT[..], &mut event_peer, &mut event_inbound),
        ] {
            let body = iap(bytes.to_vec());
            peer.write_all(format!("POST /command RTSP/1.0\r\nCSeq: 1\r\nContent-Length: {}\r\n\r\n", body.len())
                .as_bytes()).await.unwrap();
            peer.write_all(&body).await.unwrap();
            assert!(tokio::time::timeout(Duration::from_secs(1), inbound.recv()).await.unwrap().is_some());
            assert!(ingress_fence(id, 0) > 0);
        }
        let state = ingress.state.lock();
        assert_eq!(state.frames.iter().map(|frame| frame.event).collect::<Vec<_>>(), vec![false, true]);
        assert!(state.frames.iter().all(|f| !f.standalone && f.reply_generation.is_none()));
        assert_eq!(ingress_fence(id, 0), 2);
        assert!(HANDOFF.lock().restart_pending());
        drop(state);
        clear_handoff(id);
    }

    #[test]
    fn retry_fence_waits_for_all_preexisting_acks_and_excludes_future_arrivals() {
        let mut state = Handoff::new_session(780);
        let duplicate = state.register_ingress(true, &[0x40, 0]);
        let current = state.register_ingress(true, &[0x40, 1]);
        let boundary = state.ingress_fence(0);
        assert_eq!(boundary, current);
        state.ingress.remove(&duplicate);
        assert_eq!(state.ingress_fence(boundary), boundary);
        state.register_ingress(true, &[0x40, 2]);
        state.ingress.remove(&current);
        assert_eq!(state.ingress_fence(boundary), 0);
    }
}
