//! Independent speech and navigation audio stream lifecycle.
use std::{collections::VecDeque,os::fd::AsRawFd,sync::{Arc,atomic::{AtomicBool,AtomicU8,AtomicU64,Ordering}},time::{Duration,Instant}};
use parking_lot::Mutex;
use tokio::sync::{mpsc,oneshot,watch,Notify};
use crate::{airplay::{AirplayParams,AudioCodec,RealtimeReplacementSetup,RealtimeSetupError,SocketProvider},audio_diagnostics::ClockTarget,audio_out::AudioOut,aux_setup::Kind,bplist::Value,rtsp::RtspChannel,speech_resource::SpeechResource};
use crate::audio_pacing::StreamId;
use crate::audio_diagnostics::PortRefusal;
use crate::call_audio::OfferResult;
use crate::nav_media_diagnostics::{CallFence, NavigationTeardown};
use crate::mic_probe::{self, InputFormat, InputStream, ProbeControl};
use crate::pipeline::PendingAacReplacement;
use crate::shutdown::EngineShutdown;
pub(crate) mod duplex;
pub(crate) mod ringtone;
mod ccnc;

#[derive(Clone, Copy)]
pub(crate) enum RealtimeReplacement {
    Legacy,
    Pending { pending: PendingAacReplacement, generation: u64 },
    Retired { target: ClockTarget, generation: u64 },
}

pub enum MainCommand {
    Pause {
        reply: oneshot::Sender<Option<AudioOut>>,
        hold_mixed_voice: bool,
    },
    Install(Option<AudioOut>),
    InstallCcnc(ccnc::Install),
    ObserveNavigationTeardown(NavigationTeardown),
    RetireRejectedRealtime {
        target: ClockTarget,
        grant: MainAudioGrant,
        reply: oneshot::Sender<()>,
    },
    ReplaceRealtime {
        output: AudioOut,
        grant: MainAudioGrant,
        replacement: RealtimeReplacement,
        reply: oneshot::Sender<()>,
    },
}

async fn wait_for_main_command<T>(mut reply: oneshot::Receiver<T>) -> Option<T> {
    match tokio::time::timeout(Duration::from_secs(1), &mut reply).await {
        Ok(result) => result.ok(),
        Err(_) => {
            reply.close();
            reply.try_recv().ok()
        }
    }
}

async fn pause_realtime_for_recovery(commands: &mpsc::UnboundedSender<MainCommand>, target: ClockTarget,
    grant: &MainAudioGrant) -> bool {
    let (reply, paused) = oneshot::channel();
    commands.send(MainCommand::RetireRejectedRealtime { target, grant: grant.clone(), reply }).is_ok()
        && wait_for_main_command(paused).await.is_some()
}

#[derive(Clone)]
pub struct MainAudioGrant {
    pub modes: Arc<Mutex<crate::modes::Modes>>,
    pub generation: Arc<AtomicU64>,
    pub expected: u64,
    pub media_epoch: u64,
    pub shutdown: Arc<EngineShutdown>,
}

impl MainAudioGrant {
    pub fn is_current(&self, modes: &crate::modes::Modes) -> bool {
        !self.shutdown.requested() && modes.media_rebuild_epoch() == Some(self.media_epoch)
            && self.generation.load(Ordering::Acquire) == self.expected
    }
}
#[derive(Clone,Copy,Debug,PartialEq,Eq)]
pub enum Route {Mix,Independent,Drop}
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum NavigationOutput { Pending, Mixed, Independent }
#[derive(Default)]
struct Pending {
    epoch: u64,
    recognition: Option<u64>,
    reply_duck_until: Option<Instant>,
    duplex: bool,
    duplex_tail: bool,
    format: Option<(u32, u8)>,
    samples: VecDeque<i16>,
    remain: crate::audio_resample::PcmToStereo,
    ended: bool,
    failed: Option<Route>,
    installed_navigation: Option<crate::modes::NavigationAudioLease>,
    navigation_stop: Option<NavigationStop>,
    route_closed: bool,
    route_ended: bool,
    retired_navigation_format: Option<(u32, u8)>,
    last_navigation_signal: Option<tokio::time::Instant>,
    navigation_quiet: bool,
}

const CARWITH_NAVIGATION_HOLD: Duration = Duration::from_millis(150);
const NAVIGATION_RELEASE_DELAY: Duration = Duration::from_millis(300);
// Match the map-UID capture gate. A stalled source without evidence of silence
// still gets the longer missing-STOP timeout.
const NAVIGATION_QUIET_TAIL: Duration = Duration::from_millis(400);
const NAVIGATION_SILENCE_RELEASE: Duration = Duration::from_secs(2);

// A delayed SETUP can leave the first word and a short pause queued when
// the second word arrives. Reclaim silent stereo frames before clipping speech.
fn trim_navigation_queue(samples: &mut VecDeque<i16>, cap: usize) {
    let mut excess = samples.len().saturating_sub(cap);
    if excess == 0 { return; }
    let pcm = samples.make_contiguous();
    let mut write = 0;
    for read in (0..pcm.len()).step_by(2) {
        if excess > 0 && pcm[read] == 0 && pcm[read + 1] == 0 {
            excess -= 2;
        } else {
            pcm[write] = pcm[read];
            pcm[write + 1] = pcm[read + 1];
            write += 2;
        }
    }
    samples.truncate(write);
    samples.drain(..excess);
}

#[derive(Clone, Copy, Default, PartialEq, Eq)]
struct NavigationPlayback {
    epoch: u64,
    revision: u64,
    release_at: Option<tokio::time::Instant>,
    drained: bool,
    released: bool,
    gain_failed: bool,
    silence_released: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct NavigationGainScope {
    pub rtsp: u64,
    pub stream: i64,
    pub epoch: u64,
    pub prompt: u64,
    pub phone_owned: bool,
    pub local_duck: bool,
}

#[derive(Default)]
struct NavigationStop {
    deadline: Option<tokio::time::Instant>,
    next_init: bool,
}

impl NavigationStop {
    fn can_resume(&self) -> bool {
        self.deadline.is_none_or(|deadline| tokio::time::Instant::now() < deadline)
    }
}

#[derive(Default)]
pub struct Input {
    lanes:[Mutex<Pending>;2],supported:AtomicU8,media_epoch:AtomicU64,wake:Notify,user_intent:Mutex<Option<std::time::Instant>>,
    shared_voice_wait:AtomicBool,
    speech_epoch: watch::Sender<u64>,
    speech_capture: std::sync::OnceLock<duplex::Binding>,
    navigation_epoch: watch::Sender<u64>,
    navigation_pcm_epoch: watch::Sender<u64>,
    navigation_pending_pcm: watch::Sender<Option<u64>>,
    navigation_gain_epoch: watch::Sender<u64>,
    navigation_playback: watch::Sender<NavigationPlayback>,
    navigation_gain_scope: watch::Sender<Option<NavigationGainScope>>,
    retain_navigation: bool,
    reuse_carwith_navigation: bool,
    pub(crate) box_navigation: bool,
    id85_queued_navigation: AtomicBool,
    realtime_playback: watch::Sender<RealtimePlayback>,
    realtime_grant_wake: Notify,
    pub(crate) buffered_owner: std::sync::OnceLock<tokio::sync::watch::Receiver<crate::buffered_ownership::Ownership>>,
    pub(crate) buffered_failed: watch::Sender<Option<StreamId>>,
    pub(crate) realtime_flush: watch::Sender<Option<crate::realtime_flush::Cut>>,
    pub(crate) realtime_flush_ack: watch::Sender<Option<crate::realtime_flush::Cut>>,
}
// Publish the local cut and its wire policy atomically. The external MEDIA
// socket can observe this before the dispatcher delivers the matching event.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum CutKind {
    Normal,
    Track { since: Instant },
    FollowupStop { track: Instant, since: Instant },
}

pub(crate) enum TrackStop { Unpaired, Published, Repeated }

#[derive(Clone, Copy, Debug)]
pub(crate) struct PlayerCut {
    pub at: Instant,
    pub generation: u64,
    pub kind: CutKind,
}

impl PlayerCut {
    pub(crate) fn since(self) -> Instant {
        match self.kind {
            CutKind::Track { since } | CutKind::FollowupStop { since, .. } => since,
            CutKind::Normal => self.at,
        }
    }
}

#[derive(Default)]
pub(crate) struct RealtimePlayback {
    generation: u64,
    flush_generation: u64,
    media_boundary: Option<PlayerCut>,
    stopped: bool,
    at: Option<std::time::Instant>,
}
fn index(kind:Kind)->usize {if kind==Kind::Speech {0}else{1}}
impl Input {
    #[cfg(test)]
    pub(crate) fn new(reuse_carwith_navigation: bool, box_navigation: bool) -> Self {
        Self { reuse_carwith_navigation, box_navigation, ..Self::default() }
    }

    pub(crate) fn for_session(reuse_carwith_navigation: bool, box_navigation: bool) -> Self {
        Self { retain_navigation: !box_navigation, reuse_carwith_navigation, box_navigation, ..Self::default() }
    }

    fn without_aux_audio<T>(&self, allocated: &[AtomicU8; 2], run: impl FnOnce() -> T) -> Option<T> {
        // FLUSH is optional. Yield if an auxiliary source is changing state.
        let speech = self.lanes[index(Kind::Speech)].try_lock()?;
        let navigation = self.lanes[index(Kind::Navigation)].try_lock()?;
        let idle_navigation = self.retain_navigation && navigation.samples.is_empty() &&
            navigation.installed_navigation.is_some() && {
                let phase = self.navigation_playback.borrow();
                phase.epoch == navigation.epoch && phase.released && (navigation.ended || phase.silence_released)
            };
        let active = |lane: &Pending| lane.format.is_some() && (!lane.ended || !lane.samples.is_empty());
        // INIT followed only by zero fill has no pending prompt or overlay.
        let awaiting_sound = (self.retain_navigation || self.box_navigation) && self.route(Kind::Navigation, &navigation) == Route::Independent
            && navigation.samples.is_empty() && navigation.last_navigation_signal.is_none();
        let input_active = active(&speech) || active(&navigation) && !idle_navigation && !awaiting_sound;
        if input_active || allocated[index(Kind::Speech)].load(Ordering::Acquire) != 0
            || allocated[index(Kind::Navigation)].load(Ordering::Acquire) != 0 && !idle_navigation { return None; }
        Some(run())
    }

    pub(crate) fn clear_buffered_failure(&self) {
        self.buffered_failed.send_if_modified(|failure| failure.take().is_some());
    }
    pub fn init(&self,kind:Kind,rate:u32,channels:u8) {
        self.init_at(kind, rate, channels, None);
    }
    pub(crate) fn init_at(&self,kind:Kind,rate:u32,channels:u8,source_generation:Option<u64>) {
        let mut pending=self.lanes[index(kind)].lock();
        let format = ((4000..=96000).contains(&rate) && (1..=2).contains(&channels))
            .then_some((rate, channels));
        let retain = self.retain_navigation && self.route(kind, &pending) == Route::Independent;
        if (self.reuse_carwith_navigation || self.box_navigation || retain) && kind == Kind::Navigation && format.is_some()
            && pending.format == format && (retain || self.box_navigation || pending.installed_navigation.is_some())
            && pending.failed.is_none()
        {
            if !pending.ended && (!pending.route_ended || pending.route_closed) { return; }
            if let Some(stopped) = (!pending.route_ended).then_some(&mut pending.navigation_stop)
                .and_then(Option::as_mut).filter(|stop| stop.can_resume()) {
                stopped.next_init = true;
                return;
            }
        }
        self.replace_input(kind, &mut pending, format);
        if kind == Kind::Speech {
            if let Some(binding) = self.speech_capture.get() {
                binding.bind(&mut pending, source_generation);
            }
        }
    }

    fn replace_input(&self, kind: Kind, pending: &mut Pending, format: Option<(u32, u8)>) {
        let epoch=pending.epoch.wrapping_add(1);
        if kind == Kind::Navigation {
            self.navigation_epoch.send_replace(epoch);
            self.navigation_pending_pcm.send_replace(None);
            self.navigation_playback.send_replace(NavigationPlayback { epoch, ..Default::default() });
        }
        if kind == Kind::Speech { self.speech_epoch.send_replace(epoch); }
        let route_closed = pending.route_closed;
        let route_ended = route_closed && format.is_some();
        *pending = Pending { epoch, format, route_closed, route_ended, ..Default::default() };
        self.wake.notify_waiters();
    }
    pub fn push(&self,kind:Kind,rate:u32,channels:u8,data:&[u8])->Route {
        let mut pending=self.lanes[index(kind)].lock();
        let format = Some((rate, channels));
        if data.len() % (usize::from(channels.max(1))*2) != 0 { return Route::Drop; }
        let independent_navigation = kind == Kind::Navigation && self.route(kind, &pending) == Route::Independent;
        let retained_navigation = independent_navigation && self.retain_navigation;
        let box_navigation_gate = independent_navigation && !self.retain_navigation && self.box_navigation;
        let navigation_signal = (retained_navigation || box_navigation_gate) && data.iter().any(|&byte| byte != 0);
        if retained_navigation && navigation_signal && !pending.route_closed &&
            (pending.route_ended && pending.format == format || pending.retired_navigation_format == format) {
            // A new route can reuse the source format without another INIT. The new
            // epoch queues its PCM while the old type 101 is being retired.
            self.replace_input(kind, &mut pending, format);
        }
        if box_navigation_gate && navigation_signal && !pending.route_closed && pending.retired_navigation_format == format {
            self.replace_input(kind, &mut pending, format);
        }
        if pending.format != format { return Route::Drop; }
        if (retained_navigation || box_navigation_gate) && !navigation_signal {
            let Some(last) = pending.last_navigation_signal else { return Route::Drop; };
            if pending.ended || data.is_empty() { return Route::Drop; }
            let already_quiet = std::mem::replace(&mut pending.navigation_quiet, true);
            // Empty output advances its own RTP clock. Keep intra-utterance gaps
            // behind queued speech, but never let zero fill evict a pending word.
            // Let the first quiet block flush any fractional resampler tail.
            if (already_quiet && pending.samples.is_empty()) || last.elapsed() >= NAVIGATION_QUIET_TAIL {
                pending.remain.clear();
                return Route::Drop;
            }
        }
        if pending.ended {
            if pending.route_ended { return Route::Drop; }
            let retain = kind == Kind::Navigation && self.retain_navigation && self.route(kind, &pending) == Route::Independent;
            let Some(stopped) = pending.navigation_stop.as_ref().filter(|stop| (retain || box_navigation_gate || stop.next_init) && !data.is_empty())
                else { return Route::Drop; };
            let queued = box_navigation_gate && pending.installed_navigation.is_none()
                && self.id85_queued_navigation.load(Ordering::Relaxed);
            if queued && !stopped.next_init { return Route::Drop; }
            if (pending.installed_navigation.is_some() || retain || queued) && stopped.can_resume() {
                pending.navigation_stop = None;
                pending.ended = false;
                pending.remain.clear();
            } else {
                // The INIT is still valid after the old stream expires. The first
                // late PCM starts a new epoch through the normal setup path.
                self.replace_input(kind, &mut pending, Some((rate, channels)));
            }
        }
        // Until the mixer takes the tail, append new PCM behind it in the same queue.
        let route = match self.route(kind,&pending) {
            Route::Mix if pending.duplex_tail => Route::Independent,
            route => route,
        };
        // Before the first media tick, /info can still route the queued VR
        // prefix to the independent speaker. Never mirror mixed navigation.
        let undecided_speech = kind == Kind::Speech && route == Route::Mix && pending.failed.is_none();
        if route == Route::Independent || undecided_speech {
            let pending_duplex = pending.duplex;
            let awaiting_setup = pending.installed_navigation.is_none();
            let Pending{remain,samples,..}=&mut *pending;
            let reply_is_waiting = kind == Kind::Speech && route == Route::Independent &&
                (pending_duplex || self.shared_voice_wait.load(Ordering::Acquire) || samples.len() > 48000);
            let cap = if reply_is_waiting { 480000 } else { 48000 };
            remain.push(data,rate,channels,48000,samples);
            let overflow=samples.len().saturating_sub(cap);
            if overflow>0 {
                if (retained_navigation || box_navigation_gate) && !navigation_signal { samples.truncate(cap); }
                else if retained_navigation || box_navigation_gate && awaiting_setup
                    && self.id85_queued_navigation.load(Ordering::Relaxed) { trim_navigation_queue(samples, cap); }
                else { samples.drain(..overflow); }
            }
            if kind == Kind::Navigation && route == Route::Independent && !samples.is_empty() {
                let epoch = pending.epoch;
                if navigation_signal {
                    pending.last_navigation_signal = Some(tokio::time::Instant::now());
                    pending.navigation_quiet = false;
                    self.navigation_playback.send_if_modified(|phase| {
                        if phase.release_at.is_none() { return false; }
                        *phase = NavigationPlayback { epoch, revision: phase.revision.wrapping_add(1), ..Default::default() };
                        true
                    });
                }
                self.navigation_pending_pcm.send_if_modified(|pending| {
                    if *pending == Some(epoch) { return false; }
                    *pending = Some(epoch);
                    true
                });
                self.navigation_pcm_epoch.send_if_modified(|current| {
                    if *current == epoch { return false; }
                    *current = epoch;
                    true
                });
            }
        }
        drop(pending);self.wake.notify_waiters();route
    }
    pub fn stop(&self, kind: Kind) {
        let mut pending = self.lanes[index(kind)].lock();
        let retain = self.retain_navigation && self.route(kind, &pending) == Route::Independent;
        if kind == Kind::Navigation && (retain || self.box_navigation || self.reuse_carwith_navigation) {
            if let Some(stopped) = &mut pending.navigation_stop {
                // A STOP for an INIT without data cannot extend the current deadline.
                stopped.next_init = false;
            } else if !pending.ended && pending.installed_navigation.is_none()
                && pending.failed.is_none() && !pending.samples.is_empty() && pending.last_navigation_signal.is_some()
                && self.id85_queued_navigation.load(Ordering::Relaxed) {
                // Keep queued speech across a same-format STOP/INIT while the receiver
                // answers SETUP. Neither repeated INIT nor zero fill renews the window.
                pending.navigation_stop = Some(NavigationStop {
                    deadline: Some(tokio::time::Instant::now() + NAVIGATION_RELEASE_DELAY),
                    next_init: false,
                });
            } else if !pending.ended && (retain || pending.installed_navigation.is_some()) {
                pending.navigation_stop = Some(NavigationStop::default());
                if retain {
                    self.navigation_playback.send_modify(|phase| {
                        if phase.release_at.is_none() {
                            let normal = tokio::time::Instant::now() + NAVIGATION_RELEASE_DELAY;
                            // The self-drawn source already waited for its quiet tail before STOP.
                            phase.release_at = Some(pending.last_navigation_signal.filter(|_| pending.navigation_quiet)
                                .map_or(normal, |at| normal.min(at + NAVIGATION_QUIET_TAIL)));
                        }
                    });
                }
            }
        }
        pending.ended = true;
        self.wake.notify_waiters();
    }

    pub(crate) fn reset_navigation_source(&self) {
        let kind = Kind::Navigation;
        let mut pending = self.lanes[index(kind)].lock();
        pending.route_closed = false;
        pending.route_ended = false;
        pending.retired_navigation_format = None;
        // A source reset also retires a SETUP in flight or a failed SETUP whose
        // PCM is already queued for the mixer. A normal STOP still drains its tail.
        if self.reuse_carwith_navigation || pending.failed.is_some() || self.route(kind, &pending) == Route::Independent {
            self.replace_input(Kind::Navigation, &mut pending, None);
        } else {
            drop(pending);
            self.stop(kind);
        }
    }

    pub(crate) fn end_navigation_route(&self) {
        let kind = Kind::Navigation;
        let mut pending = self.lanes[index(kind)].lock();
        if pending.installed_navigation.is_none() && self.id85_queued_navigation.load(Ordering::Relaxed) {
            pending.navigation_stop = None;
        }
        if self.retain_navigation {
            pending.route_closed = true;
            pending.route_ended = pending.format.is_some();
            self.wake.notify_waiters();
        }
    }

    pub(crate) fn begin_navigation_route(&self) {
        self.lanes[index(Kind::Navigation)].lock().route_closed = false;
    }
    pub(crate) fn navigation_gain_scope(&self) -> Option<NavigationGainScope> {
        *self.navigation_gain_scope.borrow()
    }
    pub fn independent(&self,kind:Kind)->bool {self.route(kind,&self.lanes[index(kind)].lock())==Route::Independent}
    pub(crate) fn speech_epoch_is(&self, epoch: u64) -> bool { *self.speech_epoch.borrow() == epoch }

    #[cfg(test)]
    fn speech_duck_active(&self) -> bool { self.speech_mix_state(false).2 }

    #[cfg(test)]
    fn speech_mix_tick(&self) -> (bool, Option<VecDeque<i16>>) {
        let (clear, tail, _) = self.speech_mix_state(false);
        (clear, tail)
    }

    pub(crate) fn speech_mix_state(&self, mixing_voice: bool) -> (bool, Option<VecDeque<i16>>, bool) {
        let mut lane = self.lanes[index(Kind::Speech)].lock();
        let route = self.route(Kind::Speech, &lane);
        // Commit only when the pump takes this reply for an owned media tick.
        // An independent sender must never replay a prefix already mixed.
        if mixing_voice && route == Route::Mix && lane.failed.is_none() {
            lane.failed = Some(Route::Mix);
            lane.samples.clear();
            lane.remain.clear();
        }
        let tail = (route == Route::Mix && std::mem::take(&mut lane.duplex_tail))
            .then(|| std::mem::take(&mut lane.samples));
        // A newer capture also invalidates a previously handed-off mixed tail.
        let clear_mixed = route == Route::Independent || (route == Route::Drop && lane.recognition.is_some());
        let duck = route == Route::Independent && lane.reply_duck_until.is_some_and(|until| Instant::now() < until);
        (clear_mixed, tail, duck)
    }
    pub(crate) fn navigation_source_epoch(&self) -> Option<u64> {
        let epoch = *self.navigation_epoch.borrow();
        (epoch != 0).then_some(epoch)
    }
    #[cfg(test)]
    fn navigation_output(&self, capture_split: Option<bool>, independent_output: bool, modes: &crate::modes::Modes) -> NavigationOutput {
        self.with_navigation_output(capture_split, independent_output, modes, |output| output)
    }
    pub(crate) fn with_navigation_output<T>(&self, capture_split: Option<bool>, independent_output: bool,
        modes: &crate::modes::Modes, use_output: impl FnOnce(NavigationOutput) -> T) -> T {
        if capture_split == Some(false) || !independent_output { return use_output(NavigationOutput::Mixed); }
        let pending = self.lanes[index(Kind::Navigation)].lock();
        use_output(match pending.failed {
            Some(Route::Mix) => NavigationOutput::Mixed,
            Some(Route::Drop) => NavigationOutput::Pending,
            _ if (!pending.ended || !self.retain_navigation && pending.navigation_stop.is_some())
                && pending.installed_navigation.as_ref().is_some_and(|lease| lease.valid(modes)) => NavigationOutput::Independent,
            _ => NavigationOutput::Pending,
        })
    }
    fn set_navigation_output_installed(&self, kind: Kind, epoch: u64, lease: Option<crate::modes::NavigationAudioLease>) {
        if kind == Kind::Navigation {
            let mut pending = self.lanes[index(kind)].lock();
            if pending.epoch == epoch { pending.installed_navigation = lease; }
        }
    }
    fn route(&self,kind:Kind,pending:&Pending)->Route {
        // A fallback to mixing cannot outlive the recognition that owned it.
        if kind == Kind::Speech && pending.recognition.is_some_and(|id|
            self.speech_capture.get().is_some_and(|b| b.superseded(id))) {
            return Route::Drop;
        }
        if let Some(route)=pending.failed {return route;}
        if kind == Kind::Speech && pending.duplex { return Route::Independent; }
        if self.supported.load(Ordering::Acquire)&(1<<index(kind))!=0 {Route::Independent}else{Route::Mix}
    }
    fn fail(&self,kind:Kind,epoch:u64,route:Route)->Vec<i16> {
        let mut p=self.lanes[index(kind)].lock();
        if p.epoch!=epoch {return Vec::new();}
        p.failed=Some(route);p.remain.clear();
        p.reply_duck_until = None;
        if kind == Kind::Speech && route == Route::Mix && p.recognition.is_some() {
            // Keep the tail on this INIT until speech_mix_tick can check its
            // generation. An untagged AuxFallback could arrive after a new INIT.
            if self.route(kind, &p) == Route::Drop { p.samples.clear(); }
            p.duplex_tail = !p.samples.is_empty();
            return Vec::new();
        }
        if kind == Kind::Navigation { self.navigation_pending_pcm.send_replace(None); }
        let samples=p.samples.drain(..).collect();samples
    }
    fn retire_late(&self,kind:Kind,epoch:u64,frames:u64)->bool {
        let mut pending=self.lanes[index(kind)].lock();
        if pending.epoch!=epoch {return false;}
        let count=(frames as usize).saturating_mul(2).min(pending.samples.len());
        pending.samples.drain(..count);pending.remain.clear();true
    }
    fn user_initiated(&self)->bool {self.user_intent.lock().is_some_and(|at|at.elapsed()<Duration::from_secs(30))}
    pub fn media_restart(&self) {
        self.media_epoch.fetch_add(1, Ordering::AcqRel);
        self.wake.notify_waiters();
        self.update_realtime_playback(std::time::Instant::now(), false, false, true);
    }
    pub(crate) fn retry_rejected_media_on_playback_at(&self, at: std::time::Instant) {
        self.update_realtime_playback(at, false, true, false);
    }
    pub(crate) fn media_stopped(&self) {
        self.media_stopped_at(std::time::Instant::now());
    }
    pub(crate) fn media_stopped_at(&self, at: std::time::Instant) {
        self.update_realtime_playback(at, true, false, false);
    }
    pub(crate) fn observe_phone_playback(&self, playing: bool, at: std::time::Instant) {
        self.update_realtime_playback(at, !playing, false, false);
    }
    #[cfg(test)]
    pub(crate) fn playback_boundary(&self, at: Instant) -> Option<u64> {
        self.publish_cut(at, CutKind::Normal)
    }
    pub(crate) fn publish_cut(&self, at: Instant, kind: CutKind) -> Option<u64> {
        let mut generation = None;
        self.realtime_playback.send_if_modified(|state| {
            if state.at.is_some_and(|previous| at < previous) { return false; }
            state.at = Some(at);
            state.flush_generation = state.flush_generation.wrapping_add(1);
            state.media_boundary = Some(PlayerCut { at, generation: state.flush_generation, kind });
            generation = Some(state.flush_generation);
            true
        });
        generation
    }
    pub(crate) fn latest_media_boundary(&self) -> Option<Instant> {
        self.realtime_playback.borrow().media_boundary.map(|cut| cut.at)
    }
    /// Stop playback claims without revoking a queued FLUSH for this same
    /// track. A resume, new cut or MEDIA_INIT still invalidates the grant.
    pub(crate) fn stop_after_track(&self, at: Instant, track: Instant, since: Instant, generation: u64) -> TrackStop {
        let mut result = TrackStop::Unpaired;
        self.realtime_playback.send_if_modified(|state| {
            if state.flush_generation != generation || state.at.is_some_and(|last| at < last) {
                return false;
            }
            state.at = Some(at);
            if state.media_boundary.is_some_and(|cut| matches!(cut.kind, CutKind::FollowupStop { .. })) {
                result = TrackStop::Repeated;
                return false;
            }
            if !state.stopped { state.generation = state.generation.wrapping_add(1); }
            state.stopped = true;
            state.media_boundary = Some(PlayerCut { at, generation, kind: CutKind::FollowupStop { track, since } });
            result = TrackStop::Published;
            true
        });
        result
    }
    /// RESUME can overtake the queued pause notification. The local cut is
    /// still valid, but a remote FLUSH requires its original playback generation.
    pub(crate) fn pending_media_cut(&self, applied: Option<Instant>) -> Option<(PlayerCut, bool)> {
        let state = self.realtime_playback.borrow();
        let cut = state.media_boundary?;
        if applied.is_some_and(|last| cut.at <= last) { return None; }
        // If STOPPED overtook the track event in the mixer, it still owes the
        // first flush. Only suppress a follow-up to an already applied cut.
        let duplicate = matches!(cut.kind, CutKind::FollowupStop { track, .. } if applied == Some(track));
        let remote = !duplicate && cut.generation == state.flush_generation;
        Some((cut, remote))
    }
    pub(crate) fn media_boundary_guard(&self, applied: Option<Instant>) -> Option<watch::Ref<'_, RealtimePlayback>> {
        let state = self.realtime_playback.borrow();
        (state.media_boundary.map(|cut| cut.at) == applied).then_some(state)
    }
    pub(crate) fn boundary_guard(&self, generation: u64) -> Option<watch::Ref<'_, RealtimePlayback>> {
        let state = self.realtime_playback.borrow();
        (state.flush_generation == generation).then_some(state)
    }
    fn update_realtime_playback(&self, at: std::time::Instant, stopped: bool, retry_while_playing: bool, restarted: bool) {
        self.realtime_playback.send_if_modified(|state| {
            if state.at.is_some_and(|previous| at < previous || (at == previous && state.stopped && !stopped)) {
                return false;
            }
            state.at = Some(at);
            let changed = state.stopped != stopped;
            if changed { state.generation = state.generation.wrapping_add(1); }
            if changed || restarted { state.flush_generation = state.flush_generation.wrapping_add(1); }
            state.stopped = stopped;
            changed || retry_while_playing || restarted
        });
    }
    pub(crate) fn playing_generation(&self) -> Option<u64> {
        let state = self.realtime_playback.borrow();
        (!state.stopped).then_some(state.generation)
    }
    pub(crate) fn media_granted(&self) { self.realtime_grant_wake.notify_one(); }
    pub(crate) fn playback_guard(&self, generation: u64) -> Option<watch::Ref<'_, RealtimePlayback>> {
        let state = self.realtime_playback.borrow();
        (!state.stopped && state.generation == generation).then_some(state)
    }
    pub(crate) fn flush_playback_generation(&self) -> Option<u64> {
        let state = self.realtime_playback.borrow();
        (!state.stopped).then_some(state.flush_generation)
    }
    fn flush_playback_guard(&self, generation: u64) -> Option<watch::Ref<'_, RealtimePlayback>> {
        let state = self.realtime_playback.borrow();
        (!state.stopped && state.flush_generation == generation).then_some(state)
    }
    pub fn mark_user_intent(&self) {*self.user_intent.lock()=Some(std::time::Instant::now());}
    pub(crate) fn configure(&self,info:&Value,kinds:&[Kind]) {
        let mask=kinds.iter().copied().filter(|kind| crate::aux_setup::supports(info,*kind))
            .fold(0,|mask,kind| mask | 1<<index(kind));
        self.supported.store(mask,Ordering::Release);self.wake.notify_waiters();
    }
}

struct SharedVoiceWait<'a>(&'a AtomicBool);
impl<'a> SharedVoiceWait<'a> {
    fn start(input: &'a Input) -> Self {
        input.shared_voice_wait.store(true, Ordering::Release);
        Self(&input.shared_voice_wait)
    }
}
impl Drop for SharedVoiceWait<'_> {
    fn drop(&mut self) { self.0.store(false, Ordering::Release); }
}

pub struct Session {
    pub kinds: &'static [Kind],
    pub control:Arc<RtspChannel>,pub factory:Arc<dyn SocketProvider>,pub params:AirplayParams,
    pub shared:[u8;32],pub info:Value,pub resource:Arc<SpeechResource>,pub media_codec:Mutex<Option<AudioCodec>>,
    pub receiver_audio_generation: Arc<AtomicU64>,
    pub realtime_media_rebuild: bool,
    pub box_navigation: bool,
}
pub struct Controller {
    session: Arc<Session>,
    stop:Arc<Stop>,tasks:Vec<tokio::task::JoinHandle<()>>,allocated:Arc<[AtomicU8; 2]>,
    call_allocated: Arc<AtomicBool>,
}
#[derive(Default)]
struct MainAudioTransition {
    call_media_paused: bool,
    call_restore_trace: Option<crate::call_audio::CallTrace>,
    restored_unborrow_generation: u64,
}

#[derive(Default)]
struct Stop {
    requested:AtomicBool,
    ccnc_pending_setup: AtomicU8,
    wake:Notify,
    call_media_restore: Notify,
    call_pending: watch::Sender<bool>,
    // R14G17 type100/102 SETUP and TEARDOWN share a receiver slot. Serialize
    // media swaps and temporary users of the slot until cleanup is acknowledged.
    main_transition: Arc<tokio::sync::Mutex<MainAudioTransition>>,
}
struct CallPriority<'a>(&'a watch::Sender<bool>);
impl Drop for CallPriority<'_> {
    fn drop(&mut self) { self.0.send_replace(false); }
}
impl Stop {
    async fn wait(&self) {
        let wake=self.wake.notified();tokio::pin!(wake);wake.as_mut().enable();
        if !self.requested.load(Ordering::Acquire) {wake.await;}
    }
    fn with_call_idle<T>(&self, run: impl FnOnce() -> Option<T>) -> Option<T> {
        let transition = self.main_transition.try_lock().ok()?;
        if transition.call_media_paused { return None; }
        run()
    }
}
impl Controller {
    fn arm_media_restore(&mut self, recovery_commands: mpsc::UnboundedSender<MainCommand>) {
        let recovery = self.session.clone();
        let recovery_stop = self.stop.clone();
        self.tasks.push(crate::callback_context::spawn(async move {
            let mut ownership = recovery.control.buffered_ownership.subscribe();
            loop {
                tokio::select! {
                    biased;
                    _ = recovery_stop.wait() => break,
                    _ = recovery.control.wait_for_control_close() => break,
                    _ = recovery_stop.call_media_restore.notified() => {},
                }
                let transition = tokio::select! {
                    biased;
                    _ = recovery_stop.wait() => break,
                    _ = recovery.control.wait_for_control_close() => break,
                    transition = recovery_stop.main_transition.lock() => transition,
                };
                if !transition.call_media_paused { continue; }
                if !recovery.restore_media_after_call(&recovery_commands, &mut ownership, &recovery_stop, transition).await {
                    crate::emit_log("CALL-AUDIO: deferred media restore failed with a current grant; close session");
                    recovery.control.close();
                    break;
                }
            }
        }));
    }

    pub(crate) fn arm_calls(&mut self, commands: mpsc::UnboundedSender<MainCommand>) {
        let session = self.session.clone();
        let stop = self.stop.clone();
        let call_allocated = self.call_allocated.clone();
        let Some(format) = crate::call_audio::formats(&session.info).next().filter(|_| session.params.enable_audio) else {
            crate::emit_log("CALL-AUDIO: receiver has no compatible bidirectional telephony format");
            return;
        };
        self.tasks.push(crate::callback_context::spawn(async move {
            let mut offers = crate::call_audio::Offers::arm(format);
            let mut ownership = session.control.buffered_ownership.subscribe();
            while !stop.requested.load(Ordering::Acquire) && !session.control.is_closed() {
                let crate::call_audio::Offer { attempt, rate, socket: local, mute_compat } = tokio::select! {
                    biased;
                    _ = stop.wait() => break,
                    _ = session.control.wait_for_control_close() => break,
                    socket = offers.rx.recv() => match socket { Some(s) => s, None => break },
                };
                let trace = crate::call_audio::CallTrace::new(session.control.trace_id(), offers.token(), attempt);
                let local = match local.set_nonblocking(true).and_then(|()| tokio::net::UnixStream::from_std(local)) {
                    Ok(local) => local,
                    Err(error) => {
                        offers.finish_before_setup(attempt, OfferResult::Rejected, format!("phone PCM socket failed: {error}"));
                        continue;
                    }
                };
                let prepared = tokio::select! {
                    biased;
                    _ = stop.wait() => {
                        drop(local);
                        offers.finish_before_setup(attempt, OfferResult::Withdrawn, "session stopped before codec preparation".into());
                        break;
                    },
                    _ = local.readable() => {
                        drop(local);
                        offers.finish_before_setup(attempt, OfferResult::Withdrawn, "phone PCM closed before codec preparation".into());
                        continue;
                    },
                    prepared = crate::call_audio::prepare_formats(&session.info) => prepared,
                };
                if prepared.is_empty() {
                    drop(local);
                    offers.finish_before_setup(attempt, OfferResult::Rejected, "no usable local bidirectional telephony codec".into());
                    continue;
                }
                stop.call_pending.send_replace(true);
                let call_priority = CallPriority(&stop.call_pending);
                // A live call has priority over the optional assistant microphone lease.
                if let Some(probe) = &session.params.microphone_probe { probe.request(false); }
                let mut attempted_borrow = None;
                let grant = loop {
                    let transition = tokio::select! {
                        biased;
                        _ = stop.wait() => break Err("session stopped before call SETUP"),
                        _ = session.control.wait_for_control_close() => break Err("control closed before call SETUP"),
                        _ = local.readable() => break Err("phone PCM closed or readable before call SETUP"),
                        guard = stop.main_transition.lock() => guard,
                    };
                    let grant = *ownership.borrow_and_update();
                    if grant.owned && session.resource.modes.lock().call_can_use_main_audio() {
                        break Ok((transition, grant.losses, None));
                    }
                    if let Some(lease) = session.resource.borrow_for_call(&mut attempted_borrow, trace, ||
                        !stop.requested.load(Ordering::Acquire) && crate::call_audio::check_phone_endpoint(local.as_raw_fd()).is_ok()).await {
                        let grant = *ownership.borrow_and_update();
                        break Ok((transition, grant.losses, Some(lease)));
                    }
                    drop(transition);
                    tokio::select! {
                        biased;
                        _ = stop.wait() => break Err("session stopped while waiting for main audio"),
                        _ = session.control.wait_for_control_close() => break Err("control closed while waiting for main audio"),
                        _ = local.readable() => break Err("phone PCM closed or readable while waiting for main audio"),
                        changed = ownership.changed() => {
                            if changed.is_err() { break Err("main audio ownership closed before call SETUP"); }
                        },
                        // A new receiver constraint can allow borrowing without changing the holder.
                        _ = tokio::time::sleep(Duration::from_millis(200)) => {},
                    }
                };
                let (mut transition, grant, borrow) = match grant {
                    Ok(ready) => ready,
                    Err(reason) => {
                        drop(local);
                        offers.finish_before_setup(attempt, OfferResult::Withdrawn, reason.into());
                        continue;
                    }
                };
                let mut cleanup = Cleanup::default();
                let mut call_id = None;
                let mut announced = false;
                let mut outcome = OfferResult::Rejected;
                let pause = if stop.requested.load(Ordering::Acquire) || session.control.is_closed()
                    || crate::call_audio::check_phone_endpoint(local.as_raw_fd()).is_err() {
                    outcome = OfferResult::Withdrawn;
                    Err("call ended before media pause".into())
                } else if borrow.as_ref().is_some_and(|lease| !lease.valid(&session.resource.modes.lock())) {
                    outcome = OfferResult::SameRate;
                    Err("main audio borrow changed before media pause".into())
                } else if transition.call_media_paused {
                    cleanup.restore = true;
                    Ok(())
                } else {
                    session.pause_main(&commands, &mut cleanup, false).await
                };
                let pause = pause.and_then(|()| {
                    if borrow.as_ref().is_some_and(|lease| !session.resource.enable_call_audio(lease)) {
                        outcome = OfferResult::SameRate;
                        return Err("main audio borrow changed while retiring the media sender".into());
                    }
                    Ok(())
                });
                let result = match pause {
                    Ok(()) if !stop.requested.load(Ordering::Acquire) =>
                        crate::call_audio::run(&session, rate, local, prepared, grant, stop.wait(), &mut call_id, &call_allocated,
                            &mut announced, &mut outcome, trace, mute_compat).await,
                    result => {
                        // Let the phone endpoint close before we report the stop or wait for media cleanup.
                        drop(local);
                        result
                    }
                };
                offers.report_stopping(attempt, call_id, &result);
                let (phone_entity, phone_epoch, audio_epoch) = {
                    let modes = session.resource.modes.lock();
                    let (phone, audio) = modes.call_audio_epochs();
                    (modes.phone_entity(), phone, audio)
                };
                let owner_phone = ownership.borrow().owned;
                trace.log(format_args!("phase=cleanup_begin stream={call_id:?} endpointError={} phoneOnAttempted={announced} borrowed={} phoneEntity={phone_entity} phoneEpoch={phone_epoch} audioEpoch={audio_epoch} ownerPhone={owner_phone}",
                    result.is_err(), borrow.is_some()));
                if let Some(id) = call_id {
                    session.control.udp_media.set(100, false);
                    let mut closed = false;
                    for _ in 0..2 {
                        if crate::call_audio::close(&session.control, id).await.is_ok() { closed = true; break; }
                    }
                    if !closed {
                        crate::emit_log("CALL-AUDIO: telephony cleanup unconfirmed; close session before restoring media");
                        session.control.close();
                        break;
                    }
                    trace.log(format_args!("phase=telephony_teardown stream={id} ack=accepted"));
                    call_allocated.store(false, Ordering::Release);
                }
                if cleanup.retire_pending_media(&session).await.is_err() {
                    crate::emit_log("CALL-AUDIO: media teardown unconfirmed; close session");
                    session.control.close();
                    break;
                }
                let returned = if let Some(lease) = &borrow {
                    session.resource.return_call_borrow(lease, trace).await || session.resource.return_call_borrow(lease, trace).await
                } else if announced {
                    session.resource.set_phone_call(false, trace).await || session.resource.set_phone_call(false, trace).await
                } else {
                    trace.log(format_args!("phase=phone_clear outcome=phone_on_not_attempted"));
                    true
                };
                if !returned {
                    crate::emit_log("CALL-AUDIO: phone state cleanup unconfirmed; close session");
                    session.control.close();
                    break;
                }
                // The call stream is gone and phone clearance is confirmed. Waiting
                // for permanent media ownership must not block a fresh speech borrow.
                // main_transition still serializes the pause/restore handoff.
                drop(call_priority);
                if cleanup.restore {
                    transition.call_restore_trace = Some(trace);
                    if borrow.is_some() {
                        transition.call_media_paused = true;
                        drop(transition);
                        stop.call_media_restore.notify_one();
                    } else if !session.restore_media_after_call(&commands, &mut ownership, &stop, transition).await {
                        crate::emit_log("CALL-AUDIO: media restore failed with a current grant; close session");
                        session.control.close();
                        break;
                    }
                } else {
                    drop(transition);
                }
                offers.complete(attempt, if result.is_err() { outcome } else { OfferResult::Withdrawn });
                crate::emit_log(&format!("CALL-AUDIO: telephony cleanup complete token={} offer={attempt}", offers.token()));
            }
        }));
    }

    pub fn spawn(session:Session,input:Arc<Input>,commands:mpsc::UnboundedSender<MainCommand>,fallback:mpsc::UnboundedSender<crate::engine::SourceEvent>,shutdown:Arc<EngineShutdown>)->Self {
        input.id85_queued_navigation.store(session.box_navigation && session.params.id85_independent_navigation(), Ordering::Relaxed);
        let independent = mic_probe::independent_format(&session.info).is_some();
        let reply = crate::aux_setup::speech106(&session.info);
        let shared = mic_probe::shared_format(&session.info).is_some();
        if let Some(trigger) = session.params.microphone_probe.as_ref().filter(|t| t.carwith.is_some() && (shared || reply)) {
            let _ = input.speech_capture.set(duplex::Binding::new(trigger.clone(), independent, reply));
        }
        crate::emit_log(&format!("AUX-AUDIO: RTSP#{} speech capabilities input107={independent} reply106={reply} duplex100={shared} output100={}",
            session.control.trace_id(), crate::aux_setup::speech100(&session.info)));
        input.configure(&session.info,session.kinds);
        let session=Arc::new(session);let stop=Arc::new(Stop::default());
        let allocated=Arc::new([AtomicU8::new(0), AtomicU8::new(0)]);
        let mut tasks: Vec<_> = session.kinds.iter().copied().map(|kind| {
            crate::callback_context::spawn(run_lane(kind,session.clone(),input.clone(),commands.clone(),fallback.clone(),stop.clone(),allocated.clone()))
        }).collect();
        if session.params.head_unit_profile == "bmw_id85" && !session.params.desktop_receiver &&
            session.params.request_receiver_stats {
            let session = session.clone();
            let stopping = stop.clone();
            let input = input.clone();
            let allocated = allocated.clone();
            tasks.push(crate::callback_context::spawn(async move {
                let mut requests = input.realtime_flush.subscribe();
                let ownership = session.control.buffered_ownership.subscribe();
                let mut last_confirmed: Option<(StreamId, Instant)> = None;
                let last_prefix = parking_lot::Mutex::new(None);
                loop {
                    tokio::select! {
                        biased;
                        _ = stopping.wait() => return,
                        _ = session.control.wait_for_control_close() => return,
                        changed = requests.changed() => if changed.is_err() { return; },
                    }
                    let Some(cut) = *requests.borrow_and_update() else { continue; };
                    if !cut.playback_boundary && last_confirmed.is_some_and(|(stream, at)| stream == cut.stream &&
                        cut.issued.saturating_duration_since(at) < Duration::from_secs(10)) { continue; }
                    let Ok(transition) = stopping.main_transition.try_lock() else { continue; };
                    if transition.call_media_paused || input.without_aux_audio(&allocated, || ()).is_none() { continue; }
                    let check = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
                        if stopping.requested.load(Ordering::Acquire) || session.control.peer_teardown_pending() ||
                            cut.issued.elapsed() > crate::realtime_flush::MAX_QUEUE_AGE {
                            return None;
                        }
                        let grant = ownership.borrow();
                        if !grant.owned || grant.losses != cut.grant { return None; }
                        let health = session.params.pipeline.lock();
                        let current = health.record_accepted && health.audio_ready &&
                            health.pending_aac_replacement.is_none() &&
                            health.main_audio_feedback.as_ref().is_some_and(|source|
                                source.target.rtsp == cut.stream.rtsp && source.target.stream_id == cut.stream.stream_id &&
                                source.target.stream_type == 102 && source.position.strong_count() != 0);
                        if !current { return None; }
                        let _playback = if cut.playback_boundary { input.boundary_guard(cut.playback_generation) }
                            else { input.flush_playback_guard(cut.playback_generation) }?;
                        if cut.playback_boundary {
                            let point = (cut.stream, cut.grant, cut.seq, cut.ts);
                            input.without_aux_audio(&allocated, ||
                                crate::realtime_flush::write_prefix_once(&last_prefix, point, write))?
                        } else {
                            input.without_aux_audio(&allocated, write)
                        }
                    };
                    let result = session.control.flush_realtime_audio(cut, &check).await;
                    drop(transition);
                    if matches!(result, Err(crate::rtsp::RequestError::Withdrawn)) { continue; }
                    let ack = result.as_ref().is_ok_and(|reply| reply.status() == 200 &&
                        reply.headers.get("rtp-info").is_some_and(|info|
                            crate::realtime_flush::reported_position(info).is_some()));
                    crate::emit_log(&format!("AAC-REALTIME-FLUSH: RTSP#{} streamConnectionID={} monoNs={} seq={} rtptime={} status={:?} confirmed={ack}",
                        cut.stream.rtsp, cut.stream.stream_id, crate::timing::monotonic_nanos(), cut.seq, cut.ts,
                        result.as_ref().ok().map(|reply| reply.status())));
                    if !ack {
                        if cut.playback_boundary { continue; }
                        return;
                    }
                    last_confirmed = Some((cut.stream, Instant::now()));
                    input.realtime_flush_ack.send_replace(Some(cut));
                }
            }));
        }
        if let Some((trigger, format)) = session.params.microphone_probe.clone().zip(mic_probe::shared_format(&session.info)) {
            let session = session.clone();
            let mix_input = input.clone();
            let commands = commands.clone();
            let stop = stop.clone();
            let allocated = allocated.clone();
            let owner = trigger.arm();
            tasks.push(crate::callback_context::spawn(async move {
                session.run_shared_microphone(trigger, owner, format, &mix_input, &commands, &stop, &allocated).await;
            }));
        }
        if *session.media_codec.lock() == Some(AudioCodec::BufferedAac) {
            let _ = input.buffered_owner.set(session.control.buffered_ownership.subscribe());
            let mut failures = input.buffered_failed.subscribe();
            let recovery = session.clone();
            let stopping = stop.clone();
            let commands = commands.clone();
            let engine_shutdown = shutdown.clone();
            tasks.push(crate::callback_context::spawn(async move {
                loop {
                    tokio::select! {
                        biased;
                        _ = engine_shutdown.wait() => return,
                        _ = stopping.wait() => return,
                        update = failures.changed() => if update.is_err() { return; },
                    }
                    let Some(failed) = *failures.borrow_and_update() else { continue; };
                    let transition = tokio::select! {
                        biased;
                        _ = engine_shutdown.wait() => return,
                        _ = stopping.wait() => return,
                        guard = stopping.main_transition.lock() => guard,
                    };
                    // Pause and restore can supersede this failure while recovery waits for the slot.
                    if transition.call_media_paused || *failures.borrow() != Some(failed) { continue; }
                    recovery.fallback_buffered(&commands, &stopping, &engine_shutdown).await;
                    return;
                }
            }));
        }
        if session.realtime_media_rebuild && (session.params.ccnc_startup() || matches!(*session.media_codec.lock(),
            Some(AudioCodec::Aac | AudioCodec::Aac441 | AudioCodec::BufferedAac))) {
            let recovery = session.clone();
            let stopping = stop.clone();
            let commands = commands.clone();
            let input = input.clone();
            tasks.push(crate::callback_context::spawn(async move {
                tokio::select! {
                    biased;
                    _ = shutdown.wait() => (),
                    _ = stopping.wait() => (),
                    _ = recovery.rebuild_on_unborrow(&commands, &shutdown, &stopping, &input) => (),
                }
            }));
        }
        let mut controller = Self{session,stop,tasks,allocated,call_allocated:Arc::default()};
        if controller.session.params.call_audio_enabled || ringtone::supported(&controller.session.info) {
            controller.arm_media_restore(commands);
        }
        controller
    }
    pub(crate) fn media_stream_type(&self) -> Option<i64> {
        self.session.media_codec.lock().map(AudioCodec::stream_type)
    }
    pub(crate) const SHUTDOWN_BUDGET_MS: u64 = 4_000;

    pub async fn shutdown(&mut self)->Vec<i64> {
        self.stop.requested.store(true,Ordering::Release);self.stop.wake.notify_waiters();
        // Both lanes clean up concurrently. Keep control alive until cleanup or its
        // bounded budget, then include unfinished stream types in final TEARDOWN.
        let wait=async {for task in &mut self.tasks {let _=task.await;}};
        if tokio::time::timeout(Duration::from_millis(Self::SHUTDOWN_BUDGET_MS),wait).await.is_err() {
            for task in &self.tasks {task.abort();}
            crate::emit_log("AUX-AUDIO: cleanup budget exceeded; final session teardown includes pending streams");
        }
        let mut pending: Vec<_> = self.allocated.iter().map(|slot| i64::from(slot.load(Ordering::Acquire)))
            .filter(|&stream_type| stream_type != 0).collect();
        if self.call_allocated.load(Ordering::Acquire) && !pending.contains(&100) { pending.push(100); }
        let kind = self.stop.ccnc_pending_setup.load(Ordering::Acquire) as i64;
        if kind != 0 && !pending.contains(&kind) { pending.push(kind); }
        pending
    }
}
impl Drop for Controller {fn drop(&mut self) {self.stop.requested.store(true,Ordering::Release);self.stop.wake.notify_waiters();for task in &self.tasks {task.abort();}}}

// PCM is removed from the queue before encoding. Revalidate the exact reply
// at the nonblocking write, including its D4 sync and any type 100 fallback.
pub(crate) struct SpeechOutputGrant {
    input: Arc<Input>,
    epoch: u64,
    stop: Arc<Stop>,
    resource: Arc<SpeechResource>,
    lease: crate::modes::SpeechLease,
    split: bool,
}
impl SpeechOutputGrant {
    pub(crate) fn while_valid<T>(&self, write: impl FnOnce() -> T) -> Option<T> {
        let modes = self.resource.modes.lock();
        if !self.lease.valid(&modes) || self.stop.requested.load(Ordering::Acquire) { return None; }
        let lane = self.input.lanes[index(Kind::Speech)].lock();
        if lane.epoch != self.epoch || lane.duplex || lane.failed.is_some() { return None; }
        let calls = self.stop.call_pending.borrow();
        if *calls { return None; }
        let send = || self.resource.control.while_session_live(write);
        match lane.recognition.zip(self.input.speech_capture.get()) {
            Some((turn, binding)) => binding.while_current(turn, self.split, send).flatten(),
            None => send(),
        }
    }
}

#[derive(Clone)]
pub(crate) struct NavigationAudioGrant {
    resource: Arc<SpeechResource>,
    lease: crate::modes::NavigationAudioLease,
    prompt_epoch: u64,
    current_prompt: watch::Receiver<u64>,
    queued_prompt: watch::Receiver<u64>,
    pending_prompt: watch::Receiver<Option<u64>>,
    gain_prompt: watch::Sender<u64>,
    stop: Arc<Stop>,
}
impl NavigationAudioGrant {
    fn valid(&self) -> bool { self.lease.valid(&self.resource.modes.lock()) }

    pub(crate) fn while_valid<T>(&self, write: impl FnOnce() -> T) -> Option<T> {
        self.while_valid_if(|_| true, || self.while_current_prompt(write)).flatten()
    }

    fn while_valid_if<T>(&self, allowed: impl FnOnce(&crate::modes::Modes) -> bool, write: impl FnOnce() -> T) -> Option<T> {
        let modes = self.resource.modes.lock();
        if !self.lease.valid(&modes) || !allowed(&modes) { return None; }
        self.resource.control.while_session_live(|| self.resource.control.without_pending_native_navigation_take(write)).flatten()
    }

    fn media_gain_epochs(modes: &crate::modes::Modes) -> Option<(u64, u64)> {
        (modes.phone_entity() == 0 && modes.media_rebuild_epoch().is_some()).then(|| modes.call_audio_epochs())
    }

    fn with_media_sender<T>(&self, pipeline: &Mutex<crate::pipeline::Pipeline>, media_type: Option<i64>,
        run: impl FnOnce() -> T) -> Option<T> {
        // The call holds this transition while it retires or negotiates the
        // sender. The media worker publishes the replacement after Install.
        let transition = self.stop.main_transition.try_lock().ok()?;
        if transition.call_media_paused || media_type.is_none() || pipeline.lock().main_audio_stream_type != media_type {
            return None;
        }
        Some(run())
    }

    fn current_media_gain_epochs(&self, pipeline: &Mutex<crate::pipeline::Pipeline>, media_type: Option<i64>)
        -> Option<(u64, u64)> {
        self.with_media_sender(pipeline, media_type, || Self::media_gain_epochs(&self.resource.modes.lock())).flatten()
    }

    fn while_current_prompt<T>(&self, write: impl FnOnce() -> T) -> Option<T> {
        let prompt = self.current_prompt.borrow();
        (*prompt == self.prompt_epoch && !self.stop.requested.load(Ordering::Acquire)).then(write)
    }

    async fn wait_for_prompt_end(&self) {
        tokio::select! {
            _ = self.wait_for_next_prompt() => (),
            _ = self.stop.wait() => (),
            _ = self.resource.control.wait_for_session_end() => (),
        }
    }

    async fn wait_for_next_prompt(&self) {
        let mut prompt = self.current_prompt.clone();
        if prompt.wait_for(|epoch| *epoch != self.prompt_epoch).await.is_err() {
            std::future::pending::<()>().await;
        }
    }

    async fn wait_for_next_prompt_pcm(&self) {
        let mut queued = self.queued_prompt.clone();
        if queued.wait_for(|epoch| *epoch != self.prompt_epoch).await.is_err() {
            std::future::pending::<()>().await;
        }
    }

    // Restoration follows the written overlay, not an INIT or discarded PCM.
    // A queued successor cancels this write, but only its first control write
    // permanently takes over the old restoration responsibility.
    fn while_restore_prompt<T>(&self, write: impl FnOnce() -> T) -> Option<T> {
        let gain = self.gain_prompt.borrow();
        let pending = self.pending_prompt.borrow();
        (*gain == self.prompt_epoch && pending.is_none_or(|epoch| epoch == self.prompt_epoch)
            && !self.stop.requested.load(Ordering::Acquire)).then(write)
    }

    async fn wait_for_restore_end(&self) {
        let mut gain = self.gain_prompt.subscribe();
        tokio::select! {
            _ = gain.wait_for(|epoch| *epoch != self.prompt_epoch) => (),
            _ = self.stop.wait() => (),
            _ = self.resource.control.wait_for_session_end() => (),
        }
    }

    async fn wait_for_restore_interruption(&self) {
        let mut pending = self.pending_prompt.clone();
        tokio::select! {
            _ = pending.wait_for(|epoch| epoch.is_some_and(|epoch| epoch != self.prompt_epoch)) => (),
            _ = self.wait_for_restore_end() => (),
        }
    }

    fn reassert_box_gain(&self, params: AirplayParams, call_epochs: (u64, u64), teardown_cseq: Option<i32>) {
        let grant = self.clone();
        // Give BMW's asynchronous Overlay release time to settle. The auxiliary
        // worker remains free to close the old prompt and start the next one.
        let ready_at = tokio::time::Instant::now() + Duration::from_millis(100);
        crate::callback_context::spawn(async move {
            let control = &grant.resource.control;
            let interrupted = async {
                tokio::select! {
                    _ = grant.wait_for_next_prompt_pcm() => (),
                    _ = grant.wait_for_restore_end() => (),
                }
            };
            tokio::pin!(interrupted);
            tokio::select! {
                biased;
                _ = &mut interrupted => return,
                _ = tokio::time::sleep_until(ready_at) => (),
            }
            let check = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
                grant.while_valid_if(|modes| modes.phone_entity() == 0 && modes.call_audio_epochs() == call_epochs, || {
                    let queued = grant.queued_prompt.borrow();
                    if *queued != grant.prompt_epoch { return None; }
                    grant.while_restore_prompt(write)
                }).flatten()
            };
            let restore = crate::aux_setup::VolumeRestore::for_session(&params, Kind::Navigation, None);
            if let Err(error) = restore.reassert_after_box_teardown(control, &check, interrupted).await {
                if !matches!(error, crate::rtsp::RequestError::Withdrawn) {
                    crate::emit_log(&format!("NAV-VOLUME: RTSP#{} phase=box_after_teardown teardownCSeq={teardown_cseq:?} prompt={} error={error}",
                        control.trace_id(), grant.prompt_epoch));
                }
            }
        });
    }

    async fn restore_realtime_gain(&self, restore: crate::aux_setup::VolumeRestore<'_>, epochs: (u64, u64),
        pipeline: &Mutex<crate::pipeline::Pipeline>, media_type: Option<i64>)
        -> Result<(), crate::rtsp::RequestError> {
        let check = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
            self.with_media_sender(pipeline, media_type, || {
                self.while_valid_if(|modes| Self::media_gain_epochs(modes) == Some(epochs),
                    || self.while_restore_prompt(write)).flatten()
            }).flatten()
        };
        restore.restore_realtime_gain(&self.resource.control, &check, self.wait_for_restore_interruption()).await
    }

    fn resume_gain_after_interruption(&self, params: AirplayParams, media_type: Option<i64>, mut failures: u8) {
        let grant = self.clone();
        crate::callback_context::spawn(async move {
            let restore = crate::aux_setup::VolumeRestore::for_session(&params, Kind::Navigation, media_type)
                .with_phone_gain(true);
            loop {
                if failures >= 3 {
                    crate::emit_log(&format!("NAV-VOLUME: RTSP#{} realtime restore retries exhausted; retain pending restore",
                        grant.resource.control.trace_id()));
                    return;
                }
                let delay = Duration::from_millis(if failures > 1 { 1000 } else { 200 });
                tokio::select! {
                    biased;
                    _ = grant.wait_for_restore_end() => return,
                    _ = tokio::time::sleep(delay) => (),
                }
                if grant.while_valid_if(|_| true, || *grant.gain_prompt.borrow() == grant.prompt_epoch) != Some(true)
                    || !restore.can_restore_realtime_gain(&grant.resource.control) { return; }
                let epochs = grant.current_media_gain_epochs(&params.pipeline, media_type);
                if let Some(epochs) = epochs {
                    match grant.restore_realtime_gain(restore, epochs, &params.pipeline, media_type).await {
                        Ok(()) => return,
                        Err(crate::rtsp::RequestError::Withdrawn) => (),
                        Err(_) => failures += 1,
                    }
                }
            }
        });
    }
}

#[derive(Clone)]
enum Lease {Speech(crate::speech_resource::SpeechLease),Navigation(NavigationAudioGrant)}
impl Lease {
    fn valid(&self,session:&Session)->bool {match self {
        Self::Speech(lease)=>session.resource.speech_valid(lease),
        Self::Navigation(grant)=>grant.valid(),
    }}
    async fn finish(&self,session:&Session)->bool {match self {
        Self::Speech(lease)=>session.resource.end_speech(lease.clone()).await,
        Self::Navigation(_)=>true,
    }}
}
struct Active {
    output: AudioOut, lease: Lease, restore_media: bool,
    stream_id: i64,
    navigation_gain: Option<NavigationGain>,
    retained_gain: Option<NavigationGain>,
    pending_duck: Option<crate::aux_setup::PendingDuck>,
}

impl Active {
    fn navigation_pcm_ready(&self) -> bool {
        self.retained_gain.as_ref().and_then(|gain| gain.pcm_ready.as_ref())
            .is_none_or(|ready| ready.load(Ordering::Acquire))
    }
}

struct NavigationGain {
    lifetime: oneshot::Receiver<()>,
    worker: tokio::task::JoinHandle<bool>,
    pcm_ready: Option<Arc<AtomicBool>>,
}

fn needs_receiver_duck(modes: &crate::modes::Modes) -> bool {
    !modes.audio_owned() && modes.phone_entity() == 0
}

impl NavigationGain {
    fn follow_prompts(session: Arc<Session>, grant: NavigationAudioGrant,
        playback: watch::Sender<NavigationPlayback>, initial_duck: Option<Arc<AtomicBool>>,
        gain_scope: watch::Sender<Option<NavigationGainScope>>, stream_id: i64, receiver_ducked: bool) -> Self {
        let (mut alive, lifetime) = oneshot::channel();
        let pcm_ready = Arc::new(AtomicBool::new(false));
        let can_send_pcm = pcm_ready.clone();
        let worker = crate::callback_context::spawn(async move {
            let mut phases = playback.subscribe();
            let mut ducked = receiver_ducked;
            let mut restore_owed = receiver_ducked;
            let mut failed_restore = None;
            let mut ownership = session.control.buffered_ownership.subscribe();
            loop {
                if alive.is_closed() || !session.control.session_is_live() || grant.stop.requested.load(Ordering::Acquire) { break; }
                let phase = *phases.borrow_and_update();
                if phase.epoch != grant.prompt_epoch { break; }
                ownership.borrow_and_update();
                let (phone_owned, phone_idle, call_epochs) = {
                    let modes = grant.resource.modes.lock();
                    (modes.audio_owned(), modes.phone_entity() == 0, modes.call_audio_epochs())
                };
                let call_idle = phone_idle && grant.stop.with_call_idle(|| Some(())).is_some();
                let deadline = phase.release_at.filter(|_| phase.drained);
                let prompt_active = deadline.is_none_or(|at| tokio::time::Instant::now() < at);
                let local_duck = prompt_active && phone_owned && call_idle && !phase.gain_failed;
                let scope = (prompt_active && call_idle && !phase.gain_failed).then_some(NavigationGainScope {
                    rtsp: session.control.trace_id(), stream: stream_id, epoch: phase.epoch,
                    prompt: phase.revision, phone_owned, local_duck,
                });
                gain_scope.send_if_modified(|current| {
                    if *current == scope { return false; }
                    *current = scope;
                    true
                });
                let duck = prompt_active && !phone_owned;
                // After unduck, an idle retained stream must wait for the next
                // gain decision before draining the first packet of a new phrase.
                can_send_pcm.store(prompt_active && call_idle && !phase.gain_failed && (!duck || ducked), Ordering::Release);
                if !prompt_active && !restore_owed && !phase.released {
                    playback.send_if_modified(|current| {
                        if *current != phase { return false; }
                        current.released = true;
                        true
                    });
                    continue;
                }
                let gain_is_current = if duck { ducked } else { !restore_owed };
                if phase.gain_failed || !call_idle || gain_is_current {
                    let mut next_owner = ownership.clone();
                    tokio::select! {
                        _ = alive.closed() => (),
                        _ = grant.wait_for_prompt_end() => (),
                        _ = phases.changed() => (),
                        _ = next_owner.changed() => (),
                        _ = async {
                            if !call_idle {
                                tokio::time::sleep(Duration::from_millis(100)).await;
                            } else if let Some(deadline) = deadline.filter(|_| prompt_active) {
                                tokio::time::sleep_until(deadline).await;
                            } else { std::future::pending::<()>().await; }
                        } => (),
                    }
                } else {
                    let check = |write: &mut dyn FnMut() -> std::io::Result<usize>| grant.stop.with_call_idle(|| grant.while_valid_if(
                        |modes| modes.phone_entity() == 0 && modes.call_audio_epochs() == call_epochs
                            && modes.audio_owned() == phone_owned,
                        || {
                            let current = playback.borrow();
                            (*current == phase).then(|| grant.while_current_prompt(|| {
                                let result = write();
                                if matches!(result, Ok(bytes) if bytes > 0) {
                                    if let Some(initial) = &initial_duck { initial.store(true, Ordering::Release); }
                                    if !duck { can_send_pcm.store(false, Ordering::Release); }
                                }
                                result
                            })).flatten()
                        },
                    ).flatten());
                    let restore = crate::aux_setup::VolumeRestore::for_session(&session.params, Kind::Navigation, None);
                    let control = &session.control;
                    let mut prompt = phases.clone();
                    let mut owner = ownership.clone();
                    let gain_interrupted = async {
                        tokio::select! {
                            _ = alive.closed() => (),
                            _ = grant.wait_for_prompt_end() => (),
                            _ = owner.changed() => (),
                            _ = prompt.wait_for(|next| next.epoch != phase.epoch || next.revision != phase.revision) => (),
                        }
                    };
                    let (written, mut wire_complete) = oneshot::channel();
                    let phase_label = format!("retained_prompt navStream={stream_id} navEpoch={} prompt={} silence={}",
                        phase.epoch, phase.revision, phase.silence_released);
                    let change = restore.change_gain_until(control, duck, &phase_label, &check, gain_interrupted,
                        duck.then_some(written));
                    tokio::pin!(change);
                    let (result, started) = tokio::select! {
                        result = &mut change => result,
                        Ok(()) = &mut wire_complete, if duck => {
                            can_send_pcm.store(true, Ordering::Release);
                            change.await
                        }
                    };
                    if started {
                        ducked = duck;
                        restore_owed |= duck;
                        if duck && control.session_is_live() { can_send_pcm.store(true, Ordering::Release); }
                    }
                    match result {
                        Ok(()) if !duck => {
                            ducked = false;
                            restore_owed = false;
                            restore.clear(control.trace_id());
                            playback.send_if_modified(|current| {
                                if *current != phase { return false; }
                                current.released = !prompt_active;
                                true
                            });
                        }
                        Ok(()) => ducked = true,
                        Err(crate::rtsp::RequestError::Withdrawn) if !started && *playback.borrow() == phase => {
                            // An active call or a queued resource change can
                            // deny the write. Check again only while this prompt is current.
                            tokio::time::sleep(Duration::from_millis(100)).await;
                        }
                        Err(crate::rtsp::RequestError::Withdrawn) => (),
                        Err(error) => {
                            crate::emit_log(&format!("NAV-VOLUME: RTSP#{} retained prompt duck={duck} failed: {error}", control.trace_id()));
                            if !duck && failed_restore != Some(phase) {
                                failed_restore = Some(phase);
                                ducked = true;
                                tokio::time::sleep(Duration::from_millis(100)).await;
                            } else if !duck || !started || matches!(error, crate::rtsp::RequestError::Rejected(_)) {
                                // Keep restoration owed and retire this
                                // allocation if its current phase still failed.
                                playback.send_if_modified(|current| {
                                    if current.epoch != phase.epoch || current.revision != phase.revision { return false; }
                                    current.gain_failed = true;
                                    true
                                });
                            }
                        }
                    }
                }
            }
            gain_scope.send_if_modified(|current| {
                if !current.is_some_and(|scope| scope.stream == stream_id && scope.rtsp == session.control.trace_id()) {
                    return false;
                }
                *current = None;
                true
            });
            restore_owed
        });
        Self { lifetime, worker, pcm_ready: Some(pcm_ready) }
    }

    fn track(session: Arc<Session>, grant: NavigationAudioGrant, mut receiver_ducked: bool, initial_duck: Option<Arc<AtomicBool>>) -> Self {
        let (mut alive, lifetime) = oneshot::channel();
        let worker = crate::callback_context::spawn(async move {
            let control = &session.control;
            let mut ownership = control.buffered_ownership.subscribe();
            loop {
                let desired = {
                    let modes = grant.resource.modes.lock();
                    (modes.phone_entity() == 0).then(|| needs_receiver_duck(&modes))
                };
                let mut retry = Duration::from_millis(100);
                if let Some(duck) = desired.filter(|desired| *desired != receiver_ducked) {
                    let check = |write: &mut dyn FnMut() -> std::io::Result<usize>| grant.while_valid_if(
                        |modes| modes.phone_entity() == 0 && needs_receiver_duck(modes) == duck,
                        || grant.while_current_prompt(|| {
                            let result = write();
                            if matches!(result, Ok(bytes) if bytes > 0) {
                                if let Some(initial) = &initial_duck { initial.store(true, Ordering::Release); }
                            }
                            result
                        })).flatten();
                    let media_type = session.media_codec.lock().map(AudioCodec::stream_type);
                    let restore = crate::aux_setup::VolumeRestore::for_session(&session.params, Kind::Navigation, media_type);
                    let cancel = async {
                        tokio::select! {
                            _ = alive.closed() => (),
                            _ = grant.wait_for_prompt_end() => (),
                        }
                    };
                    let (result, started) = restore.change_gain_until(control, duck, "main_audio_handoff", &check, cancel, None).await;
                    match result {
                        Ok(()) => {
                            receiver_ducked = duck;
                            if !duck && !restore.with_phone_gain(true).restores_realtime_gain() { restore.clear(control.trace_id()); }
                        }
                        Err(crate::rtsp::RequestError::Withdrawn) if started => {
                            // The ordered cleanup can restore a written handoff duck.
                            // With realtime media, an unconfirmed unduck can be
                            // retried after the overlay releases.
                            if duck || restore.with_phone_gain(true).restores_realtime_gain() {
                                receiver_ducked = duck;
                            }
                        }
                        Err(crate::rtsp::RequestError::Withdrawn) => (),
                        Err(error) => {
                            // A lost ACK can still leave the receiver attenuated.
                            receiver_ducked |= duck && started;
                            retry = Duration::from_secs(1);
                            crate::emit_log(&format!("NAV-VOLUME: RTSP#{} handoff duck={duck} failed: {error}", control.trace_id()));
                        }
                    }
                }
                tokio::select! {
                    biased;
                    _ = alive.closed() => break,
                    _ = control.wait_for_session_end() => break,
                    _ = ownership.changed() => (),
                    _ = tokio::time::sleep(retry) => (),
                }
            }
            receiver_ducked
        });
        Self { lifetime, worker, pcm_ready: None }
    }
}
enum StartError {Refused(String),Failed(String),NavigationFailed(NavigationAudioGrant, String),NavigationDeferred}
impl Session {
    async fn rebuild_on_unborrow(&self, commands: &mpsc::UnboundedSender<MainCommand>, shutdown: &Arc<EngineShutdown>,
        stop: &Stop, input: &Input) {
        let unborrow = &self.control.audio_unborrow_generation;
        let mut handled = 0;
        let mut deferred_return = None;
        let mut playback = input.realtime_playback.subscribe();
        loop {
            let (playback_changed, grant_changed) = tokio::select! {
                _ = self.control.audio_unborrow_wake.notified() => (playback.has_changed().unwrap_or(false), false),
                change = playback.changed() => if change.is_ok() { (true, false) } else { return; },
                _ = input.realtime_grant_wake.notified() => (playback.has_changed().unwrap_or(false), true),
            };
            let generation = unborrow.load(Ordering::Acquire);
            let returned = generation != handled;
            handled = generation;
            if returned { deferred_return = None; }
            // A duplicate return can wake us just before resume. Don't consume
            // that playback change on a wake we are about to ignore.
            if !returned && !playback_changed && !grant_changed { continue; }
            let wants_playback = !playback.borrow_and_update().stopped;
            if !returned {
                let has_pending = {
                    let pipeline = self.params.pipeline.lock();
                    pipeline.rejected_audio_recovery.is_some() || pipeline.pending_aac_replacement.is_some()
                };
                if !has_pending && deferred_return.is_none() { continue; }
                if wants_playback && !grant_changed {
                    tokio::time::sleep(Duration::from_millis(500)).await;
                    // Use the most recent source state if playback stopped during backoff.
                    playback.borrow_and_update();
                }
            }
            let transition = stop.main_transition.lock().await;
            if transition.call_media_paused || ((returned || deferred_return.is_some()) && transition.restored_unborrow_generation == generation)
                || unborrow.load(Ordering::Acquire) != generation {
                deferred_return = None;
                continue;
            }
            let codec = *self.media_codec.lock();
            let Some(codec @ (AudioCodec::Aac | AudioCodec::Aac441)) = codec else { continue; };
            let (stream_type, old_sender, pending, candidate, active_session) = {
                let pipeline = self.params.pipeline.lock();
                (pipeline.main_audio_stream_type, pipeline.main_audio_feedback.clone(), pipeline.rejected_audio_recovery,
                    pipeline.pending_aac_replacement,
                    pipeline.record_accepted && pipeline.control_trace_id == Some(self.control.trace_id()))
            };
            let desktop = crate::airplay::effective_desktop(&self.params, &self.info);
            let local_restart = active_session && crate::airplay::declares_media(&self.info, codec)
                && crate::airplay::requires_aac_teardown_before_setup(&self.params, desktop);
            // Never fall through to a live replacement on an unconfirmed ccNC session.
            if self.params.ccnc_startup() && !desktop && !local_restart {
                deferred_return = None;
                continue;
            }
            if returned && input.playing_generation().is_none() && pending.is_none() && candidate.is_none() {
                deferred_return = old_sender.as_ref().filter(|sender| local_restart || sender.port_refusal.is_some())
                    .map(|sender| (generation, sender.target));
            }
            let grant = {
                let modes = self.resource.modes.lock();
                let Some(media_epoch) = modes.media_rebuild_epoch() else { continue; };
                // ccNC can publish local ownership before the modesChanged ACK.
                // A playback wake after TEARDOWN must not authorize a SETUP for
                // that new epoch; its confirmation will wake this loop again.
                let pending_ccnc = pending.is_some() && self.params.ccnc_startup() && !desktop;
                if (returned || deferred_return.is_some() || pending_ccnc)
                    && !self.control.main_audio_return_is_current(generation, media_epoch) {
                    deferred_return = None;
                    continue;
                }
                MainAudioGrant {
                    modes: self.resource.modes.clone(),
                    generation: self.receiver_audio_generation.clone(),
                    expected: self.receiver_audio_generation.load(Ordering::Acquire),
                    media_epoch,
                    shutdown: shutdown.clone(),
                }
            };
            if self.control.is_closed() || shutdown.requested() { continue; }
            if let Some(pending) = pending {
                deferred_return = None;
                drop(transition);
                self.recover_rejected_realtime(commands, codec, &grant, pending.retired, stop, input, !local_restart).await;
                continue;
            }
            if let Some(candidate) = candidate {
                deferred_return = None;
                // A delayed playback/grant wake can follow a successful switch.
                // Keep the installed sender until playback pauses or a new return occurs.
                if !returned && candidate.after_switch && input.playing_generation().is_some() { continue; }
                if old_sender.as_ref().is_some_and(|sender| sender.target == candidate.active) {
                    let acknowledged = pause_realtime_for_recovery(commands, candidate.active, &grant).await;
                    drop(transition);
                    if acknowledged {
                        self.recover_rejected_realtime(commands, codec, &grant, candidate.active, stop, input, true).await;
                    }
                }
                continue;
            }
            let Some(old_sender) = old_sender.filter(|_| stream_type == Some(102)) else {
                deferred_return = None;
                continue;
            };
            let old = old_sender.target;
            if !returned && deferred_return != Some((generation, old)) {
                deferred_return = None;
                continue;
            }
            if local_restart {
                if input.playing_generation().is_none() {
                    deferred_return = Some((generation, old));
                    continue;
                }
                deferred_return = None;
                // Stop the old sender before a type-only TEARDOWN. Some receivers
                // apply it to every stream of that type, regardless of the ID.
                let paused = pause_realtime_for_recovery(commands, old, &grant).await;
                drop(transition);
                if paused {
                    crate::emit_log(&format!("AUDIO-REBUILD: RTSP#{} profile={} retiring type=102 stream={} before SETUP",
                        self.control.trace_id(), self.params.head_unit_profile, old.stream_id));
                    self.recover_rejected_realtime(commands, codec, &grant, old, stop, input, false).await;
                }
                continue;
            }
            if let Some(refusals) = old_sender.port_refusal {
                if let Some(playback_generation) = input.playing_generation().filter(|_| grant.is_current(&grant.modes.lock())) {
                    deferred_return = None;
                    self.replace_live_aac(commands, codec, &grant, old, refusals, stop, input,
                        playback_generation, transition).await;
                } else {
                    deferred_return = Some((generation, old));
                }
                continue;
            }
            if !returned { continue; }
            let rtsp = self.control.trace_id();
            crate::emit_log(&format!("AUDIO-REBUILD: RTSP#{rtsp} unborrow={generation} setup type=102 codec={codec:?}"));
            let mut output = match crate::airplay::negotiate_realtime_audio(
                &self.control, &self.factory, Some(&self.shared), &self.params, false, &self.info, codec,
                Some(RealtimeReplacementSetup { exclude_id: old.stream_id, deadline: None, check: None }),
            ).await {
                Ok(output) => output,
                Err(error) => {
                    crate::emit_log(&format!("AUDIO-REBUILD: RTSP#{rtsp} unborrow={generation} setup unusable: {error:?}; retaining old sender"));
                    continue;
                }
            };
            let stream = output.pacing_id.map(|id| id.stream_id);
            if !grant.is_current(&grant.modes.lock()) { continue; }
            let record = crate::airplay::record_session(&self.control).await;
            if let Err(error) = record {
                crate::emit_log(&format!("AUDIO-REBUILD: RTSP#{rtsp} unborrow={generation} streamConnectionID={stream:?} RECORD failed: {error}; retaining old sender"));
                continue;
            }
            if !grant.is_current(&grant.modes.lock()) {
                crate::emit_log(&format!("AUDIO-REBUILD: RTSP#{rtsp} unborrow={generation} streamConnectionID={stream:?} RECORD confirmed after grant changed; retaining old sender"));
                continue;
            }
            output.set_ownership(self.resource.owned.clone());
            let (reply, installed) = oneshot::channel();
            if commands.send(MainCommand::ReplaceRealtime { output, grant, replacement: RealtimeReplacement::Legacy, reply }).is_err() {
                return;
            }
            if installed.await.is_err() {
                crate::emit_log(&format!("AUDIO-REBUILD: RTSP#{rtsp} unborrow={generation} switch superseded"));
                continue;
            }
            crate::emit_log(&format!("AUDIO-REBUILD: RTSP#{rtsp} unborrow={generation} streamConnectionID={stream:?} RECORD confirmed; sender switched"));
        }
    }

    async fn lock_live_aac<'a>(&self, stop: &'a Stop, old: ClockTarget)
        -> Option<tokio::sync::MutexGuard<'a, MainAudioTransition>> {
        let transition = stop.main_transition.lock().await;
        let same_sender = self.params.pipeline.lock().main_audio_feedback.as_ref().is_some_and(|sender| sender.target == old);
        if stop.requested.load(Ordering::Acquire) || self.control.is_closed() || transition.call_media_paused || !same_sender {
            return None;
        }
        Some(transition)
    }

    async fn replace_live_aac(&self, commands: &mpsc::UnboundedSender<MainCommand>, codec: AudioCodec,
        grant: &MainAudioGrant, old: ClockTarget, mut refusals: watch::Receiver<Option<PortRefusal>>, stop: &Stop, input: &Input,
        generation: u64, transition: tokio::sync::MutexGuard<'_, MainAudioTransition>) {
        let ownership = self.control.buffered_ownership.subscribe();
        let returned = *ownership.borrow();
        if !returned.owned { return; }
        let current = || {
            let owner = *ownership.borrow();
            owner.owned && owner.losses == returned.losses
                && grant.is_current(&grant.modes.lock()) && input.playing_generation() == Some(generation)
        };
        let rtsp = self.control.trace_id();
        let setup_started = Instant::now();
        crate::emit_log(&format!("AUDIO-REBUILD: RTSP#{rtsp} replacing live type=102 codec={codec:?}"));
        let mut output = match crate::airplay::negotiate_realtime_audio(
            &self.control, &self.factory, Some(&self.shared), &self.params, false, &self.info, codec,
            Some(RealtimeReplacementSetup { exclude_id: old.stream_id, check: None,
                deadline: Some(tokio::time::Instant::now() + Duration::from_secs(2)) }),
        ).await {
            Ok(output) => output,
            Err(RealtimeSetupError::Rejected(400)) => {
                drop(transition);
                let refused = matches!(tokio::time::timeout(Duration::from_millis(1500), refusals.wait_for(|refusal|
                    refusal.is_some_and(|refusal| refusal.at >= setup_started && refusal.generation == returned.losses)
                )).await, Ok(Ok(_)));
                if !refused {
                    crate::emit_log(&format!("AUDIO-REBUILD: RTSP#{rtsp} no new port refusal; retaining old sender"));
                    return;
                }
                let Some(transition) = self.lock_live_aac(stop, old).await.filter(|_| current()) else { return; };
                let acknowledged = pause_realtime_for_recovery(commands, old, grant).await;
                drop(transition);
                if acknowledged {
                    self.recover_rejected_realtime(commands, codec, grant, old, stop, input, true).await;
                }
                return;
            }
            Err(error) => {
                crate::emit_log(&format!("AUDIO-REBUILD: RTSP#{rtsp} setup unusable: {error:?}; retaining old sender"));
                if let Some(stream) = error.cleanup_stream(Some(old.stream_id)) {
                    let pending = PendingAacReplacement { active: old, stream, after_switch: false };
                    self.params.pipeline.lock().pending_aac_replacement = Some(pending);
                    crate::emit_log(&format!("AUDIO-REBUILD: RTSP#{rtsp} deferred type102 cleanup until media pause stream={stream}"));
                }
                return;
            }
        };
        let Some(stream) = output.pacing_id else { return; };
        let pending = PendingAacReplacement { active: old, stream: stream.stream_id, after_switch: false };
        self.params.pipeline.lock().pending_aac_replacement = Some(pending);
        drop(transition);

        if self.record_live_aac(stop, pending, current).await {
            if let Some(_transition) = self.lock_live_aac(stop, old).await.filter(|_| current()) {
                output.set_ownership(self.resource.owned.clone());
                let (reply, installed) = oneshot::channel();
                if commands.send(MainCommand::ReplaceRealtime {
                    output, grant: grant.clone(), replacement: RealtimeReplacement::Pending { pending, generation }, reply,
                }).is_ok() && wait_for_main_command(installed).await.is_some() {
                    crate::emit_log(&format!("AUDIO-REBUILD: RTSP#{rtsp} RECORD confirmed; sender switched stream={} old_stream={} cleanup=deferred_until_pause",
                        pending.stream, old.stream_id));
                    return;
                }
            }
        }
        // If no takeover has consumed it, pause_main will inherit the candidate ID.
    }

    async fn record_live_aac(&self, stop: &Stop, pending: PendingAacReplacement, current: impl Fn() -> bool) -> bool {
        let Some(_transition) = self.lock_live_aac(stop, pending.active).await else { return false; };
        if !current() || self.params.pipeline.lock().pending_aac_replacement != Some(pending) {
            return false;
        }
        match crate::airplay::record_session_with_timeout(&self.control, Duration::from_secs(2)).await {
            Ok(()) => true,
            Err(error) => {
                crate::emit_log(&format!("AUDIO-REBUILD: RTSP#{} replacement RECORD failed stream={}: {error}",
                    self.control.trace_id(), pending.stream));
                false
            }
        }
    }

    async fn lock_rejected_realtime<'a>(&self, stop: &'a Stop, retired: ClockTarget)
        -> Option<tokio::sync::MutexGuard<'a, MainAudioTransition>> {
        let transition = stop.main_transition.lock().await;
        if stop.requested.load(Ordering::Acquire) || self.control.is_closed() || transition.call_media_paused {
            return None;
        }
        let pipeline = self.params.pipeline.lock();
        if !pipeline.rejected_audio_recovery.is_some_and(|state| state.retired == retired) ||
            (self.params.ccnc_startup() && (!pipeline.record_accepted ||
                pipeline.control_trace_id != Some(self.control.trace_id()) ||
                pipeline.main_audio_stream_type.is_some() || pipeline.main_audio_feedback.is_some())) {
            return None;
        }
        Some(transition)
    }

    async fn recover_rejected_realtime(&self, commands: &mpsc::UnboundedSender<MainCommand>, codec: AudioCodec,
        grant: &MainAudioGrant, retired: ClockTarget, stop: &Stop, input: &Input, record_required: bool) {
        let rtsp = self.control.trace_id();
        let current = || !self.control.is_closed() && grant.is_current(&grant.modes.lock());
        let generation = input.playing_generation();
        let may_restore = || current() && generation.is_some() && input.playing_generation() == generation;
        // Keep requests serialized against temporary users of the receiver slot, but
        // give those users a chance to acquire it between bounded RTSP transactions.
        let update_cleanup = |stream| {
            let mut pipeline = self.params.pipeline.lock();
            if let Some(recovery) = pipeline.rejected_audio_recovery.as_mut().filter(|r| r.retired == retired) {
                recovery.cleanup_stream = stream;
            }
        };
        for attempt in 1..=2 {
            if attempt > 1 { tokio::time::sleep(Duration::from_millis(100)).await; }
            let pending = self.params.pipeline.lock().rejected_audio_recovery.filter(|r| r.retired == retired);
            let Some(pending) = pending.filter(|_| current()) else { return; };
            if let Some(stream) = pending.cleanup_stream {
                if !self.clean_rejected_realtime(retired, stream, stop).await { continue; }
            }
            let Some(transition) = self.lock_rejected_realtime(stop, retired).await else { return; };
            if !may_restore() { return; }
            let check = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
                let Some(modes) = grant.modes.try_lock() else {
                    return Some(Err(std::io::ErrorKind::ResourceBusy.into()));
                };
                if stop.requested.load(Ordering::Acquire) || !grant.is_current(&modes) { return None; }
                let _playing = input.playback_guard(generation?)?;
                self.control.while_session_live(write)
            };
            let mut output = match crate::airplay::negotiate_realtime_audio(
                &self.control, &self.factory, Some(&self.shared), &self.params, false, &self.info, codec,
                Some(RealtimeReplacementSetup { exclude_id: retired.stream_id,
                    check: self.params.ccnc_startup().then_some(&check as crate::rtsp::CheckedWrite<'_>),
                    deadline: Some(tokio::time::Instant::now() + Duration::from_secs(2)) }),
            ).await {
                Ok(output) => output,
                Err(error) => {
                    if let Some(stream) = error.cleanup_stream(None) {
                        update_cleanup(Some(stream));
                        drop(transition);
                        self.clean_rejected_realtime(retired, stream, stop).await;
                    }
                    crate::emit_log(&format!("AUDIO-REBUILD: RTSP#{rtsp} scoped recovery SETUP failed attempt={attempt}: {error:?}"));
                    if !may_restore() { return; }
                    continue;
                }
            };
            let Some(stream) = output.pacing_id else { return; };
            update_cleanup(Some(stream.stream_id));
            drop(transition);
            let activation_ready = if !record_required {
                // The existing control session has already completed RECORD.
                // Installing this one stream still requires the current grant below.
                true
            } else if let Some(_transition) = self.lock_rejected_realtime(stop, retired).await.filter(|_| may_restore()) {
                match crate::airplay::record_session_with_timeout(&self.control, Duration::from_secs(2)).await {
                    Ok(()) => true,
                    Err(error) => {
                        crate::emit_log(&format!("AUDIO-REBUILD: RTSP#{rtsp} scoped recovery RECORD failed attempt={attempt}: {error}"));
                        false
                    }
                }
            } else { false };
            if activation_ready {
                if let Some(transition) = self.lock_rejected_realtime(stop, retired).await.filter(|_| may_restore()) {
                    output.set_ownership(self.resource.owned.clone());
                    let (reply, installed) = oneshot::channel();
                    if commands.send(MainCommand::ReplaceRealtime {
                        output, grant: grant.clone(), replacement: RealtimeReplacement::Retired {
                            target: retired, generation: generation.expect("playing generation checked before install"),
                        }, reply,
                    }).is_ok()
                        && wait_for_main_command(installed).await.is_some() {
                        self.control.udp_media.set(102, true);
                        crate::emit_log(&format!("AUDIO-REBUILD: RTSP#{rtsp} restored type102 stream={} repeated_record={record_required}", stream.stream_id));
                    } else {
                        drop(transition);
                        self.clean_rejected_realtime(retired, stream.stream_id, stop).await;
                    }
                    return;
                }
            }
            drop(output);
            self.clean_rejected_realtime(retired, stream.stream_id, stop).await;
            if !may_restore() { return; }
        }
        crate::emit_log(&format!("AUDIO-REBUILD: RTSP#{rtsp} scoped recovery exhausted; main audio paused"));
    }

    async fn clean_rejected_realtime(&self, retired: ClockTarget, stream: i64, stop: &Stop) -> bool {
        let pending = |recovery: &crate::pipeline::RejectedAudioRecovery| {
            recovery.retired == retired && recovery.cleanup_stream == Some(stream)
        };
        let Some(_transition) = self.lock_rejected_realtime(stop, retired).await else { return false; };
        if !self.params.pipeline.lock().rejected_audio_recovery.as_ref().is_some_and(pending) {
            return false;
        }
        if let Err(error) = self.teardown_paused_aac(Some(stream)).await {
            let rtsp = self.control.trace_id();
            crate::emit_log(&format!("AUDIO-REBUILD: RTSP#{rtsp} type102 cleanup unconfirmed stream={stream}: {error}"));
            return false;
        }
        let mut pipeline = self.params.pipeline.lock();
        let Some(recovery) = pipeline.rejected_audio_recovery.as_mut().filter(|r| pending(r)) else {
            return false;
        };
        recovery.cleanup_stream = None;
        true
    }

    async fn teardown_paused_aac(&self, stream: Option<i64>) -> Result<(), String> {
        {
            let pipeline = self.params.pipeline.lock();
            // Type-only receivers can close their active main stream regardless of the ID.
            if pipeline.main_audio_stream_type.is_some() || pipeline.main_audio_feedback.is_some() {
                return Err(format!("type102 TEARDOWN deferred until main audio is paused stream={stream:?}"));
            }
        }
        crate::airplay::retire_realtime_aac(&self.control).await
    }

    // The buffered stream owns only main media; independent audio keeps running.
    async fn fallback_buffered(&self, commands:&mpsc::UnboundedSender<MainCommand>, stop:&Stop, shutdown:&EngineShutdown) {
        let stopped = || stop.requested.load(Ordering::Acquire) || shutdown.requested() || self.control.is_closed();
        if stopped() { return; }
        self.params.pipeline.lock().audio_ready = false;
        let rtsp = self.control.trace_id();
        for attempt in 1..=2 {
            if stopped() { return; }
            match crate::airplay::retire_buffered_audio(&self.control).await {
                Ok(()) => {
                    crate::emit_log(&format!("BUFFERED-AUDIO: RTSP#{rtsp} type103 teardown confirmed attempt={attempt}"));
                    break;
                }
                Err(error) => {
                    let retry = attempt == 1 && !stopped();
                    crate::emit_log(&format!("BUFFERED-AUDIO: RTSP#{rtsp} type103 teardown unconfirmed attempt={attempt} retry={retry}: {error}"));
                    if !retry { return; }
                }
            }
        }
        *self.media_codec.lock() = None;
        if stopped() { return; }
        let desktop = crate::airplay::effective_desktop(&self.params, &self.info);
        for codec in crate::airplay::buffered_fallback_candidates(&self.params, &self.info).await {
            if stopped() { return; }
            let stream_type = codec.stream_type();
            // A stop can race the receiver allocating the stream before we read its reply.
            // Include that type in final TEARDOWN even if the recovery task is cancelled.
            *self.media_codec.lock() = Some(codec);
            if let Some(mut output) = crate::airplay::negotiate_audio(
                &self.control,&self.factory,Some(&self.shared),&self.params,desktop,&self.info,codec
            ).await {
                if stopped() { return; }
                output.set_ownership(self.resource.owned.clone());
                crate::emit_log(&format!("BUFFERED-AUDIO: type103 retired; type{stream_type} {codec:?} fallback ready"));
                self.params.pipeline.lock().audio_ready = commands.send(MainCommand::Install(Some(output))).is_ok();
                return;
            }
        }
        crate::emit_log("BUFFERED-AUDIO: no usable declared realtime fallback; video and independent audio continue");
    }
    async fn retire_media(&self)->Result<(),String> {
        let codec = *self.media_codec.lock();
        if self.control.realtime_pcm_cleanup_pending.load(Ordering::Acquire) || codec.is_some_and(|codec| codec.stream_type() == 100) {
            crate::airplay::retire_realtime_pcm(&self.control).await?;
            if codec.is_some_and(|codec| codec.stream_type() == 100) { return Ok(()); }
        }
        let Some(codec)=codec else {return Ok(());};
        if codec.stream_type() == 102 { return self.teardown_paused_aac(None).await; }
        crate::airplay::retire_buffered_audio(&self.control).await
    }
    async fn pause_main(&self, commands: &mpsc::UnboundedSender<MainCommand>, cleanup: &mut Cleanup,
        hold_mixed_voice: bool) -> Result<(), String> {
        // Pause clears the pump's state. Move the exact remote allocations to the
        // caller before that handoff, while it holds the main transition.
        let retire = {
            let pipeline = self.params.pipeline.lock();
            if let Some(recovery) = pipeline.rejected_audio_recovery {
                recovery.cleanup_stream.into_iter().map(MediaTeardown::Aac).collect()
            } else if let Some(pending) = pipeline.pending_aac_replacement {
                VecDeque::from([MediaTeardown::Aac(pending.stream)])
            } else {
                VecDeque::from([MediaTeardown::CurrentType])
            }
        };
        let (tx, rx) = oneshot::channel();
        if commands.send(MainCommand::Pause { reply: tx, hold_mixed_voice }).is_err() {
            return Err("media pump pause was not acknowledged".into());
        }
        let sender = wait_for_main_command(rx).await.ok_or("media pump pause was not acknowledged")?;
        drop(sender);
        cleanup.restore = true;
        cleanup.retire_media = retire;
        cleanup.retire_pending_media(self).await
    }

    async fn run_shared_microphone(&self, trigger: Arc<ProbeControl>, owner: (mic_probe::Armed, watch::Receiver<u64>), format: InputFormat,
        mix_input: &Input, commands: &mpsc::UnboundedSender<MainCommand>, stop: &Stop, allocated: &[AtomicU8; 2]) {
        const CAPTURE_START_BUDGET: Duration = Duration::from_secs(3);
        const SHARED_CLEANUP_ATTEMPTS: u32 = 3;
        let (armed, mut rx) = owner;
        let input = InputStream::Shared(format);
        let independent = mic_probe::independent_format(&self.info).map(InputStream::Independent);
        let capture = mic_probe::InputSession { control: &self.control, factory: self.factory.as_ref(),
            shared: &self.shared, host: &self.params.car_ip, port: self.params.airplay_port };
        let learn_sender_port = crate::airplay::is_diplay_receiver(&self.info);
        crate::emit_log(&format!("MIC-PROBE: role=speechRecognition armed declared shared type100 {format:?}; waiting for an explicit capture request"));
        let mut cleanup = Cleanup::default();
        let mut voice_wait = None;
        let mut handled = 0;
        let mut attempts = 0;
        let mut retry_at = tokio::time::Instant::now();
        let mut media_epoch = mix_input.media_epoch.load(Ordering::Acquire);
        let mut awaiting_capture = None;
        let mut shared_fallback_for = None;
        loop {
            if stop.requested.load(Ordering::Acquire) || self.control.is_closed() { break; }
            let generation = *rx.borrow_and_update();
            if !armed.current() { break; }
            // START and STOP can coalesce in the watch before a grant is attempted.
            duplex::release(mix_input, None, false);
            let now = tokio::time::Instant::now();
            if generation & 1 != 0 && generation != handled {
                if awaiting_capture.is_none_or(|(pending, _)| pending != generation) {
                    awaiting_capture = Some((generation, now + CAPTURE_START_BUDGET));
                }
            } else {
                awaiting_capture = None;
            }
            let capture_deadline = awaiting_capture.map(|(_, deadline)| deadline);
            if capture_deadline.is_some_and(|deadline| deadline <= now) {
                handled = generation;
                trigger.finish(generation);
                crate::emit_log("MIC-PROBE: role=speechRecognition capture start timed out waiting for main audio transition");
                continue;
            }
            let mut media_wake = std::pin::pin!(mix_input.wake.notified());
            media_wake.as_mut().enable();
            if cleanup.pending() {
                let current_media = mix_input.media_epoch.load(Ordering::Acquire);
                if cleanup.shared_input.is_none() && current_media != media_epoch {
                    media_epoch = current_media;
                    attempts = 0;
                    retry_at = tokio::time::Instant::now();
                }
                let retry_limit = if cleanup.shared_input.is_some() { SHARED_CLEANUP_ATTEMPTS } else { 2 };
                if attempts < retry_limit && now >= retry_at {
                    cleanup.run(Kind::Speech, self, commands, allocated, false).await;
                    attempts += 1;
                    let delay = if cleanup.shared_input.is_some() && attempts > 1 { 300 } else { 100 };
                    retry_at = tokio::time::Instant::now() + Duration::from_millis(delay);
                }
                if cleanup.shared_input.is_some() && attempts >= SHARED_CLEANUP_ATTEMPTS {
                    // The receiver may still own the shared type100 slot. Exiting
                    // this session avoids colliding with it by reopening media.
                    crate::emit_log("MIC-PROBE: role=speechRecognition shared input cleanup unconfirmed; ending control for session recovery");
                    self.control.close();
                    break;
                }
                if cleanup.pending() {
                    let wake_at = (attempts < retry_limit).then_some(retry_at).into_iter().chain(capture_deadline).min();
                    tokio::select! {
                        biased;
                        _ = stop.wait() => break,
                        change = rx.changed() => if change.is_err() { break; },
                        _ = media_wake => {},
                        _ = async { match wake_at { Some(at) => tokio::time::sleep_until(at).await, None => std::future::pending().await } } => {},
                    }
                    continue;
                }
            }
            voice_wait.take();
            let Some(capture_deadline) = capture_deadline else {
                tokio::select! { biased; _ = stop.wait() => break, change = rx.changed() => if change.is_err() { break; } }
                continue;
            };
            if let Some(independent) = independent.filter(|_| shared_fallback_for != Some(generation)) {
                use mic_probe::IndependentResult;
                match capture.capture_independent(independent, &mut rx, stop.wait(), &trigger, generation).await {
                    IndependentResult::Refused if trigger.generation() == generation && !stop.requested.load(Ordering::Acquire) => {
                        shared_fallback_for = Some(generation);
                        if let Some(binding) = mix_input.speech_capture.get() {
                            binding.use_shared(generation);
                        }
                        awaiting_capture = None;
                        crate::emit_log("MIC-PROBE: role=speechRecognition type107 refused and retired; trying declared shared type100");
                    }
                    IndependentResult::CleanupUnconfirmed | IndependentResult::Stopped => break,
                    _ => {
                        handled = generation;
                        trigger.finish(generation);
                    }
                }
                continue;
            }
            let transition = tokio::select! {
                biased;
                _ = stop.wait() => break,
                change = rx.changed() => { if change.is_err() { break; } continue; },
                _ = tokio::time::sleep_until(capture_deadline) => continue,
                guard = stop.main_transition.clone().lock_owned() => guard,
            };
            let media_ready = self.media_codec.lock().is_none_or(|codec| {
                let pipeline = self.params.pipeline.lock();
                pipeline.main_audio_stream_type == Some(codec.stream_type()) ||
                    pipeline.rejected_audio_recovery.is_some_and(|state| state.retired.stream_type == codec.stream_type())
            });
            if transition.call_media_paused || !media_ready || allocated[index(Kind::Speech)].load(Ordering::Acquire) == 106 {
                drop(transition);
                // Install is asynchronous, so its pipeline publication can trail
                // release of the transition guard.
                tokio::select! {
                    biased;
                    _ = stop.wait() => break,
                    change = rx.changed() => if change.is_err() { break; },
                    _ = tokio::time::sleep_until(capture_deadline.min(tokio::time::Instant::now() + Duration::from_millis(25))) => {},
                }
                continue;
            }
            handled = generation;
            let result = async {
                if trigger.generation() != generation || stop.requested.load(Ordering::Acquire) || self.control.is_closed() {
                    return Err("capture superseded".into());
                }
                voice_wait = Some(SharedVoiceWait::start(mix_input));
                let lease = self.resource.begin_recognition(|| trigger.generation() == generation
                    && !stop.requested.load(Ordering::Acquire) && !*stop.call_pending.borrow()).await.ok_or("recognition resource denied or superseded")?;
                cleanup.main_transition = Some(transition);
                cleanup.lease = Some(Lease::Speech(lease.clone()));
                let valid = || self.resource.speech_valid(&lease);
                if trigger.generation() != generation || stop.requested.load(Ordering::Acquire) || *stop.call_pending.borrow() || !valid() {
                    return Err("capture superseded after recognition grant".into());
                }
                self.pause_main(commands, &mut cleanup, true).await?;
                let duplex = trigger.carwith.as_ref().map(|_| duplex::Grant {
                    input: mix_input, generation, resource: &self.resource, lease: &lease, stopping: &stop.requested,
                });
                capture.sample(input, &mut rx, stop.wait(), &trigger, generation, Duration::from_secs(20), learn_sender_port, duplex, valid, |event| {
                    let id = match event { mic_probe::Allocation::Proposed(id) => Some(id), mic_probe::Allocation::Refused => None };
                    allocated[index(Kind::Speech)].store(if id.is_some() { 100 } else { 0 }, Ordering::Release);
                    cleanup.shared_input = id.map(|id| (input, id));
                }).await
            }.await;
            trigger.finish(generation);
            let revoked = matches!(&cleanup.lease, Some(Lease::Speech(lease)) if !self.resource.speech_valid(lease));
            duplex::release(mix_input, Some(generation), revoked || stop.requested.load(Ordering::Acquire) || self.control.is_closed());
            match result {
                Ok(stats) => crate::emit_log(&format!("MIC-PROBE: role=speechRecognition shared type100 stopped packets={} decoded_samples={}", stats.packets, stats.samples)),
                Err(error) => crate::emit_log(&format!("MIC-PROBE: role=speechRecognition shared type100 stopped: {error}")),
            }
            attempts = 0;
            retry_at = tokio::time::Instant::now();
        }
        duplex::release(mix_input, None, true);
        if cleanup.pending() { cleanup.run(Kind::Speech, self, commands, allocated, true).await; }
    }

    async fn restore_media(&self,commands:&mpsc::UnboundedSender<MainCommand>)->bool {
        let Some(codec)=*self.media_codec.lock() else {let _=commands.send(MainCommand::Install(None));return true;};
        for attempt in 1..=2 {
            if attempt > 1 { tokio::time::sleep(Duration::from_millis(100)).await; }
            if let Some(output) = self.negotiate_media_restore(codec, attempt).await {
                return commands.send(MainCommand::Install(Some(output))).is_ok();
            }
        }
        crate::emit_log("AUX-AUDIO: media restore pending; keep pump paused and retry on a fresh media start");
        false
    }

    async fn negotiate_media_restore(&self, codec: AudioCodec, attempt: usize) -> Option<AudioOut> {
        let desktop = crate::airplay::effective_desktop(&self.params, &self.info);
        let mut output = crate::airplay::negotiate_audio(&self.control, &self.factory, Some(&self.shared), &self.params, desktop, &self.info, codec).await?;
        output.set_ownership(self.resource.owned.clone());
        crate::emit_log(&format!("AUX-AUDIO: media restored attempt={attempt} owner_phone={}",self.resource.owned.load(Ordering::Acquire)));
        Some(output)
    }

    async fn restore_media_after_call(&self, commands: &mpsc::UnboundedSender<MainCommand>,
        ownership: &mut tokio::sync::watch::Receiver<crate::buffered_ownership::Ownership>, stop: &Stop,
        mut transition: tokio::sync::MutexGuard<'_, MainAudioTransition>) -> bool {
        let stopping = || stop.requested.load(Ordering::Acquire) || self.control.is_closed();
        if stopping() { return true; }
        let Some(codec) = *self.media_codec.lock() else {
            transition.call_media_paused = false;
            transition.call_restore_trace = None;
            let _ = commands.send(MainCommand::Install(None));
            return true;
        };
        // The call and previous sender are gone. Speech may borrow the slot while
        // the car owns it, with media restoration still owned by this task.
        transition.call_media_paused = true;
        drop(transition);
        let mut waiting_logged = false;
        'grants: loop {
            let losses = tokio::select! {
                biased;
                _ = stop.wait() => return true,
                _ = self.control.wait_for_control_close() => return true,
                grant = ownership.wait_for(|grant| grant.owned) => match grant {
                    Ok(grant) => grant.losses,
                    Err(_) => return true,
                },
            };
            let mut transition = tokio::select! {
                biased;
                _ = stop.wait() => return true,
                _ = self.control.wait_for_control_close() => return true,
                guard = stop.main_transition.lock() => guard,
            };
            if !transition.call_media_paused { return true; }
            let trace = transition.call_restore_trace;
            for attempt in 1..=2 {
                if stopping() { return true; }
                let grant = *ownership.borrow();
                if !grant.owned || grant.losses != losses { continue 'grants; }
                let (phone_epoch, phone_entity) = {
                    let modes = self.resource.modes.lock();
                    (modes.call_audio_epochs().0, modes.phone_entity())
                };
                if phone_entity != 0 {
                    if !waiting_logged {
                        if let Some(trace) = trace {
                            trace.log(format_args!("phase=media_wait receiverPhoneEntity={phone_entity} phoneEpoch={phone_epoch} ownerLosses={losses}"));
                        }
                        waiting_logged = true;
                    }
                    // The receiver's phone state can change without an ownership notification.
                    drop(transition);
                    tokio::select! {
                        biased;
                        _ = stop.wait() => return true,
                        _ = self.control.wait_for_control_close() => return true,
                        _ = tokio::time::sleep(Duration::from_millis(100)) => continue 'grants,
                    }
                }
                if let Some(trace) = trace {
                    trace.log(format_args!("phase=media_setup attempt={attempt} phoneEpoch={phone_epoch} ownerLosses={losses}"));
                }
                let output = self.negotiate_media_restore(codec, attempt).await;
                let current = *ownership.borrow();
                let phone_valid = {
                    let modes = self.resource.modes.lock();
                    modes.phone_entity() == 0 && modes.call_audio_epochs().0 == phone_epoch
                };
                if !current.owned || current.losses != losses || !phone_valid {
                    if let Some(trace) = trace {
                        trace.log(format_args!("phase=media_setup outcome=superseded phoneCurrent={phone_valid} ownerPhone={} ownerLosses={}", current.owned, current.losses));
                    }
                    if let Some(output) = output {
                        drop(output);
                        if self.retire_media().await.is_err() { return false; }
                    }
                    continue 'grants;
                }
                if let Some(output) = output {
                    // The same receiver return may also have queued a realtime rebuild.
                    transition.restored_unborrow_generation = self.control.audio_unborrow_generation.load(Ordering::Acquire);
                    transition.call_media_paused = false;
                    transition.call_restore_trace = None;
                    let stream_id = output.pacing_id.map(|stream| stream.stream_id);
                    let marker = self.control.bmw_audio_diagnostics_enabled().then_some(output.pacing_id).flatten();
                    let queued = commands.send(MainCommand::Install(Some(output))).is_ok();
                    drop(transition);
                    if let Some(trace) = trace {
                        trace.log(format_args!("phase=media_install stream={stream_id:?} queued={queued} phoneEpoch={phone_epoch} ownerLosses={losses}"));
                    }
                    if let Some(id) = marker.filter(|_| queued) {
                        crate::emit_log(&format!("CALL-AUDIO: RTSP#{} phase=media_restore_queued streamConnectionID={} monoNs={}",
                            id.rtsp, id.stream_id, crate::timing::monotonic_nanos()));
                    }
                    return queued;
                }
                if stopping() { return true; }
                if ownership.borrow().losses != losses { continue 'grants; }
                if attempt == 1 {
                    tokio::select! {
                        biased;
                        _ = stop.wait() => return true,
                        _ = ownership.changed() => continue 'grants,
                        _ = tokio::time::sleep(Duration::from_millis(100)) => {},
                    }
                }
            }
            return false;
        }
    }
}

#[derive(Clone, Copy)]
enum MediaTeardown { CurrentType, Aac(i64) }

#[derive(Default)]
struct Cleanup {
    lease: Option<Lease>, close: bool, retire_media: VecDeque<MediaTeardown>, restore: bool,
    close_state:crate::aux_setup::CloseState,
    phone_handles_gain: bool,
    retained_navigation: bool,
    navigation_waiting_for_call: bool,
    shared_input: Option<(InputStream, i64)>,
    main_transition: Option<tokio::sync::OwnedMutexGuard<MainAudioTransition>>,
    navigation_probe: Option<(ClockTarget, u64, u64, CallFence)>,
}
impl Cleanup {
    fn pending(&self)->bool {self.lease.is_some()||self.close||!self.retire_media.is_empty()||self.restore||self.shared_input.is_some()}
    async fn retire_pending_media(&mut self, session: &Session) -> Result<(), String> {
        while let Some(target) = self.retire_media.front().copied() {
            match target {
                MediaTeardown::CurrentType => session.retire_media().await?,
                MediaTeardown::Aac(stream) => session.teardown_paused_aac(Some(stream)).await?,
            }
            self.retire_media.pop_front();
        }
        Ok(())
    }

    async fn run(&mut self,kind:Kind,session:&Session,commands:&mpsc::UnboundedSender<MainCommand>,allocated:&[AtomicU8; 2],stopping:bool)->bool {
        if let Err(error)=self.retire_pending_media(session).await {crate::emit_log(&format!("AUX-AUDIO: pending media teardown: {error}"));return false;}
        if self.close {
            let media_type = session.media_codec.lock().map(AudioCodec::stream_type);
            let box_navigation = kind == Kind::Navigation && session.box_navigation;
            let restore = crate::aux_setup::VolumeRestore::for_session(&session.params,kind,media_type)
                .with_box_navigation(box_navigation)
                .with_retained_navigation(self.retained_navigation)
                .with_phone_gain(self.phone_handles_gain);
            let box_call_epochs = if box_navigation && !self.retained_navigation && !stopping && !self.close_state.no_duck {
                let modes = session.resource.modes.lock();
                (modes.phone_entity() == 0).then(|| modes.call_audio_epochs())
            } else { None };
            let realtime_gain = match &self.lease {
                Some(Lease::Navigation(grant)) if !stopping && restore.restores_realtime_gain() =>
                    Some((grant, grant.current_media_gain_epochs(&session.params.pipeline, media_type))),
                _ => None,
            };
            let next_prompt = async {
                if let Some(Lease::Navigation(grant)) = &self.lease {
                    grant.wait_for_next_prompt_pcm().await;
                } else {
                    std::future::pending::<()>().await;
                }
            };
            let gain_blocked = AtomicBool::new(false);
            let gain_check = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
                let Some(Lease::Navigation(grant)) = &self.lease else { return None; };
                let result = grant.stop.with_call_idle(|| {
                    let modes = session.resource.modes.lock();
                    if modes.phone_entity() != 0 { return None; }
                    session.control.while_session_live(write)
                });
                gain_blocked.store(result.is_none(), Ordering::Relaxed);
                result
            };
            let gain_check = self.retained_navigation.then_some(&gain_check as crate::rtsp::CheckedWrite<'_>);
            let closed = crate::aux_setup::close_before_next_prompt(&session.control, kind, &mut self.close_state,
                restore, next_prompt, gain_check).await;
            self.navigation_waiting_for_call = gain_blocked.load(Ordering::Relaxed);
            if let Some((ack_ns, cseq)) = self.close_state.confirmed_teardown.take() {
                if let (Ok(()), Some(Lease::Navigation(grant)), Some(epochs)) = (&closed, &self.lease, box_call_epochs) {
                    grant.reassert_box_gain(session.params.clone(), epochs, cseq);
                }
                if let Some((target, generation, prompt, call)) = self.navigation_probe.take().filter(|_| !stopping) {
                    let probe = NavigationTeardown { target, generation, prompt, call, ack_ns, cseq };
                    let _ = commands.send(MainCommand::ObserveNavigationTeardown(probe));
                }
            }
            if let Err(error) = closed {crate::emit_log(&format!("AUX-AUDIO: {:?} pending stream cleanup: {error}",kind));return false;}
            self.close=false;allocated[index(kind)].store(0,Ordering::Release);
            if let Some((grant, epochs)) = realtime_gain {
                let result = match epochs {
                    Some(epochs) => grant.restore_realtime_gain(restore, epochs, &session.params.pipeline, media_type).await,
                    None => Err(crate::rtsp::RequestError::Withdrawn),
                };
                if let Err(error) = result {
                    let failures = u8::from(!matches!(error, crate::rtsp::RequestError::Withdrawn));
                    grant.resume_gain_after_interruption(session.params.clone(), media_type, failures);
                }
            }
        }
        if let Some((input, id)) = self.shared_input {
            if let Err(error) = mic_probe::close(&session.control, input, id).await {
                crate::emit_log(&format!("MIC-PROBE: role=speechRecognition shared type100 cleanup pending: {error}"));
                return false;
            }
            self.shared_input = None;
            session.control.udp_media.set(input.kind(), false);
            allocated[index(Kind::Speech)].store(0, Ordering::Release);
        }
        if let Some(lease)=self.lease.as_ref() {
            if !lease.finish(session).await {crate::emit_log(&format!("AUX-AUDIO: {:?} app/resource release pending",kind));return false;}
            self.lease=None;
        }
        if self.restore {
            if !stopping && !session.restore_media(commands).await {return false;}
            self.restore=false;
        }
        self.main_transition = None;
        true
    }
}
async fn start(kind:Kind,session:&Arc<Session>,input:&Arc<Input>,epoch:u64,stop:&Arc<Stop>,commands:&mpsc::UnboundedSender<MainCommand>,allocated:&[AtomicU8; 2],cleanup:&mut Cleanup,transition:Option<tokio::sync::OwnedMutexGuard<MainAudioTransition>>)->Result<Active,StartError> {
    let tail = if kind == Kind::Speech {
        let lane = input.lanes[index(kind)].lock();
        if lane.epoch != epoch || input.route(kind, &lane) != Route::Independent {
            return Err(StartError::Refused("superseded speech".into()));
        }
        lane.recognition.zip(session.params.microphone_probe.as_ref())
    } else { None };
    // A 107 refusal switches just this recognition to duplex 100. Its tail
    // must stay on that path even when the receiver advertises 106.
    let binding = tail.and_then(|(turn, _)| input.speech_capture.get().map(|b| (b, turn)));
    let shared = || binding.is_some_and(|(b, turn)| b.uses_shared(turn));
    let split = kind == Kind::Speech && crate::aux_setup::speech106(&session.info) && !shared();
    let interrupted = || kind == Kind::Speech && (*stop.call_pending.borrow() || (split && shared()));
    if interrupted() || (split && transition.as_ref().is_some_and(|state| state.call_media_paused)) {
        return Err(StartError::Refused("call or duplex capture has priority".into()));
    }
    let lease=match kind {
        Kind::Speech=>{
            if !split { crate::opus_encode::OpusEncoder::new(kind.rate(),kind.spf()).map_err(|e|StartError::Failed(e.to_string()))?; }
            Lease::Speech(session.resource.begin_speech_if(input.user_initiated(), ||
                input.speech_epoch_is(epoch) && !stop.requested.load(Ordering::Acquire) && !interrupted()).await.ok_or_else(||StartError::Refused("speech resource denied or superseded".into()))?)
        }
        Kind::Navigation=>{
            let lease = session.resource.modes.lock().navigation_audio()
                .ok_or_else(||StartError::Refused("receiver owns navigation".into()))?;
            Lease::Navigation(NavigationAudioGrant { resource: session.resource.clone(), lease,
                prompt_epoch: epoch, current_prompt: input.navigation_epoch.subscribe(),
                queued_prompt: input.navigation_pcm_epoch.subscribe(),
                pending_prompt: input.navigation_pending_pcm.subscribe(), gain_prompt: input.navigation_gain_epoch.clone(), stop: stop.clone() })
        }
    };
    cleanup.lease=Some(lease.clone());
    let call_media_paused = transition.as_ref().is_some_and(|state| state.call_media_paused);
    cleanup.main_transition = transition;
    let publish = |stream_type| {
        // Serialize publishing the allocation with the FLUSH first-byte check.
        let _lane = input.lanes[index(kind)].lock();
        allocated[index(kind)].store(stream_type, Ordering::Release);
    };
    cleanup.close_state=crate::aux_setup::CloseState::default(); // A new stream lifecycle, not a cleanup retry.
    let navigation = match &lease { Lease::Navigation(grant) => Some(grant), _ => None };
    // R14G17 delegates receiver ducking when the session does not own main audio.
    let box_navigation = navigation.is_some() && session.box_navigation;
    let retained_navigation = navigation.is_some() && input.retain_navigation;
    cleanup.retained_navigation = retained_navigation;
    let receiver_duck = (navigation.is_some() && (retained_navigation ||
        session.params.head_unit_profile == "bmw_id85" && !box_navigation))
        .then(|| needs_receiver_duck(&session.resource.modes.lock()));
    cleanup.phone_handles_gain = receiver_duck == Some(false);
    let check = |write: &mut dyn FnMut() -> std::io::Result<usize>, owns_gain: bool| navigation.and_then(|grant| {
        let mut write_prompt = || grant.while_valid_if(
            |modes| (!retained_navigation || modes.phone_entity() == 0)
                && receiver_duck.is_none_or(|duck| duck == needs_receiver_duck(modes)),
            || grant.while_current_prompt(|| {
                let result = write();
                if owns_gain && matches!(result, Ok(bytes) if bytes > 0) {
                    grant.gain_prompt.send_if_modified(|current| {
                        if *current == epoch { return false; }
                        *current = epoch;
                        true
                    });
                }
                result
            })).flatten();
        if retained_navigation { stop.with_call_idle(write_prompt) } else { write_prompt() }
    });
    let phone_gain = cleanup.phone_handles_gain;
    let setup_check = |write: &mut dyn FnMut() -> std::io::Result<usize>| check(write, phone_gain);
    let duck_check = |write: &mut dyn FnMut() -> std::io::Result<usize>| check(write, true);
    use crate::aux_setup::StreamWriteChecks;
    let reply_current = |lane: &Pending| !stop.requested.load(Ordering::Acquire) && !interrupted() &&
        !lane.duplex && lane.epoch == epoch && input.route(kind, lane) == Route::Independent;
    let reply_live = || reply_current(&input.lanes[index(kind)].lock()) && session.control.while_session_live(|| ()).is_some();
    // A cancelled grant still needs its own cleanup, but must never pause
    // main media or allocate a stream for the next INIT.
    if kind == Kind::Speech && (!reply_live() || !lease.valid(session)) {
        cleanup.run(kind, session, commands, allocated, false).await;
        return Err(StartError::Refused("speech superseded during grant".into()));
    }
    let tail_check = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
        let lane = input.lanes[index(kind)].lock();
        if !reply_current(&lane) { return None; }
        session.control.while_session_live(write)
    };
    let checks = navigation.map(|_| StreamWriteChecks::Navigation { setup: &setup_check, duck: &duck_check })
        .or_else(|| (tail.is_some() || split).then_some(StreamWriteChecks::SpeechTail(&tail_check)));
    let cancel = || async {
        if let Some(grant) = navigation {
            grant.wait_for_prompt_end().await;
        } else if tail.is_some() || split {
            let mut calls = stop.call_pending.subscribe();
            let mut inits = input.speech_epoch.subscribe();
            tokio::select! {
                _ = inits.wait_for(|&current| current != epoch) => {},
                _ = stop.wait() => {},
                _ = calls.wait_for(|&pending| pending) => {},
                _ = async {
                    if let Some((turn, probe)) = tail {
                        let mut changes = probe.subscribe();
                        let _ = changes.wait_for(|&id| id != turn && id != turn.wrapping_add(1)).await;
                    }
                }, if tail.is_some() => {},
                _ = async {
                    if let Some((b, turn)) = binding { b.wait_for_shared(turn).await; }
                }, if split && binding.is_some() => {},
            }
        } else {
            std::future::pending().await
        }
    };
    let media_type = session.media_codec.lock().map(AudioCodec::stream_type);
    let restore = crate::aux_setup::VolumeRestore::for_session(&session.params,kind,media_type)
        .with_box_navigation(box_navigation)
        .with_retained_navigation(retained_navigation)
        .with_phone_gain(cleanup.phone_handles_gain);
    let independent = if split {
        publish(106);
        // 106 does not replace main media. In particular, a slow SETUP must
        // not look like a phone call to the retained navigation sender.
        cleanup.main_transition = None;
        let opened = crate::aux_setup::open_speech106(&session.control, &session.factory, &session.params,
            &session.shared, &session.info, &tail_check, cancel()).await;
        match opened {
            Err(error) if error.retry_format && error.cleanup_confirmed && !error.withdrawn &&
                crate::aux_setup::speech100(&session.info) && lease.valid(session) && reply_live() => {
                // A call or a new INIT can win while media is changing. Do
                // not pause the new owner or transfer the stale PCM to MIX.
                let transition = tokio::select! {
                    biased;
                    _ = cancel() => None,
                    guard = stop.main_transition.clone().lock_owned() => Some(guard),
                };
                if let Some(guard) = transition.filter(|g| !g.call_media_paused && reply_live() && lease.valid(session)) {
                    cleanup.main_transition = Some(guard);
                    publish(0);
                    crate::emit_log(&format!("AUX-AUDIO: RTSP#{} type=106 unavailable, retired; fallback to declared type=100: {error}", session.control.trace_id()));
                    None
                } else {
                    Some(Err(crate::aux_setup::OpenError { withdrawn: true, ..error }))
                }
            }
            result => Some(result),
        }
    } else { None };
    let result = if let Some(result) = independent { result } else {
        if kind==Kind::Speech && !call_media_paused {
            if let Err(error)=session.pause_main(commands, cleanup, false).await {
                if cleanup.retire_media.is_empty() { cleanup.run(kind,session,commands,allocated,false).await; }
                return Err(StartError::Refused(format!("media teardown pending; no conflicting SETUP: {error}")));
            }
        }
        publish(kind.stream_type() as u8);
        crate::aux_setup::open(&session.control,&session.factory,&session.params,&session.shared,&session.info,kind,checks,restore,cancel()).await
    };
    match result {
        Ok(crate::aux_setup::OpenedStream { mut output, stream_id, pending_duck, close_state }) => {
            cleanup.close_state = close_state;
            if !lease.valid(session) || kind == Kind::Speech && !reply_live() {
                drop(output);cleanup.close=true;
                cleanup.run(kind,session,commands,allocated,false).await;
                return Err(StartError::Refused("resource changed during SETUP".into()));
            }
            if navigation.is_some_and(|grant| grant.while_current_prompt(|| ()).is_none()) {
                drop(output);cleanup.close=true;
                cleanup.run(kind,session,commands,allocated,stop.requested.load(Ordering::Acquire)).await;
                return Err(StartError::NavigationDeferred);
            }
            if let Lease::Speech(speech) = &lease {
                output.set_ownership(session.resource.owned.clone());
                output.set_speech_grant(SpeechOutputGrant {
                    input: input.clone(), epoch, stop: stop.clone(), resource: session.resource.clone(),
                    lease: speech.clone(), split,
                });
            }
            if let Some(grant) = navigation { output.set_navigation_grant(grant.clone()); }
            // Ownership of cleanup moves to Active only after the stream is usable.
            cleanup.lease = None;
            let restore_media = std::mem::take(&mut cleanup.restore);
            let initial_duck = pending_duck.as_ref().map(|pending| pending.superseded.clone());
            let navigation_gain = receiver_duck.filter(|_| !retained_navigation).zip(navigation).map(|(ducked, grant)|
                NavigationGain::track(session.clone(), grant.clone(), ducked, initial_duck.clone()));
            let retained_gain = navigation.filter(|_| retained_navigation)
                .map(|grant| NavigationGain::follow_prompts(session.clone(), grant.clone(), input.navigation_playback.clone(),
                    initial_duck, input.navigation_gain_scope.clone(), stream_id, !cleanup.phone_handles_gain));
            Ok(Active { output, lease, restore_media, stream_id, navigation_gain, retained_gain, pending_duck })
        }
        Err(error)=>{
            cleanup.close=!error.cleanup_confirmed;
            cleanup.close_state=error.cleanup_state;
            if error.cleanup_confirmed {allocated[index(kind)].store(0,Ordering::Release);}
            let cleaned=cleanup.run(kind,session,commands,allocated,false).await;
            if kind == Kind::Speech && (!reply_live() || error.withdrawn) {Err(StartError::Refused(error.to_string()))}
            else if error.withdrawn {Err(StartError::NavigationDeferred)}
            else if let Some(grant) = navigation {Err(StartError::NavigationFailed(grant.clone(), error.to_string()))}
            else if cleaned {Err(StartError::Failed(error.to_string()))}
            else {Err(StartError::Refused(format!("cleanup/recovery pending: {error}")))}
        }
    }
}
async fn finish(kind:Kind,active:Active,session:&Session,commands:&mpsc::UnboundedSender<MainCommand>,allocated:&[AtomicU8; 2],cleanup:&mut Cleanup,stopping:bool) {
    drop(active.output);
    if let Lease::Navigation(grant) = &active.lease {
        if session.params.head_unit_profile == "bmw_id85" && session.params.request_receiver_stats && !stopping {
            let owner = *session.control.buffered_ownership.subscribe().borrow();
            cleanup.navigation_probe = session.params.pipeline.lock().main_audio_feedback.as_ref()
                .filter(|source| owner.owned && source.target.rtsp == session.control.trace_id()
                    && matches!(source.target.stream_type, 100 | 102))
                .and_then(|source| CallFence::capture(&session.resource.modes)
                    .map(|call| (source.target, owner.losses, grant.prompt_epoch, call)));
        }
    }
    if let Some(gain) = active.navigation_gain {
        drop(gain.lifetime);
        cleanup.phone_handles_gain = !gain.worker.await.unwrap_or(true);
    }
    if let Some(gain) = active.retained_gain {
        drop(gain.lifetime);
        cleanup.phone_handles_gain = false;
        if !gain.worker.await.unwrap_or(true) {
            cleanup.close_state.confirm_gain_restored();
        }
    }
    cleanup.lease=Some(active.lease);cleanup.close=true;cleanup.restore=active.restore_media;
    cleanup.run(kind,session,commands,allocated,stopping).await;
}

async fn run_lane(kind:Kind,session:Arc<Session>,input:Arc<Input>,commands:mpsc::UnboundedSender<MainCommand>,fallback:mpsc::UnboundedSender<crate::engine::SourceEvent>,stop:Arc<Stop>,allocated:Arc<[AtomicU8; 2]>) {
    if !crate::aux_setup::supports(&session.info,kind) {return;}
    let retain_navigation = kind == Kind::Navigation && input.retain_navigation;
    // WinPlay's Opus renderer can compact a long timestamp gap, rebase to
    // the compacted position, then leave incoming packets queued in the future.
    let winplay = retain_navigation && [("model", "WinPlay"), ("manufacturer", "Roylyl")].iter()
        .all(|(field, value)| session.info.get(field).and_then(Value::as_str)
            .is_some_and(|declared| declared.eq_ignore_ascii_case(value)));
    let keep_opus_clock = |active: &Active| winplay && active.output.codec_name() == "OPUS";
    let mut recovery_diagnostics = (kind == Kind::Navigation && !winplay && !session.params.desktop_receiver
        && matches!(session.params.head_unit_profile.as_str(), "bmw_id85" | "bmw_id9")).then(|| {
        let modes = session.resource.modes.lock();
        crate::nav_recovery_diagnostics::Recovery::new(modes.call_audio_epochs().0, modes.phone_entity() != 0)
    });
    let mut active:Option<Active>=None;let mut handled=0;
    let mut fallback_after_cleanup: Option<(u64, NavigationAudioGrant)> = None;
    let mut cleanup=Cleanup::default();let mut cleanup_attempts=0;
    let mut cleanup_mark=tokio::time::Instant::now();
    let mut recovery_media_epoch=input.media_epoch.load(Ordering::Acquire);
    let mut recovery_source_epoch=0;
    let mut tick=tokio::time::interval(Duration::from_millis(20));tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
    let mut sync=tokio::time::interval(Duration::from_secs(1));sync.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
    let mut last_data=tokio::time::Instant::now();let mut last_log=last_data;
    let mut packets=0u64;let mut skipped=0u64;
    let awaiting_native_take = || kind == Kind::Navigation && session.control.without_pending_native_navigation_take(|| ()).is_none();
    let call_idle = || stop.with_call_idle(|| (session.resource.modes.lock().phone_entity() == 0).then_some(())).is_some();
    loop {
        let is_tick=tokio::select! {
            _=stop.wait()=>break,
            _=session.control.wait_for_session_end(), if retain_navigation=>break,
            _=input.wake.notified()=>false,
            _=sync.tick()=>{if let Some(a)=active.as_mut() {let _=a.output.send_sync_now(crate::timing::monotonic_nanos()).await;} false},
            scheduled=tick.tick()=>{
                if let Some(a)=active.as_mut() {
                    let late = tokio::time::Instant::now().saturating_duration_since(scheduled);
                    let missed_packets = (late.as_nanos() / tick.period().as_nanos()) as u64;
                    if missed_packets > 0 && !awaiting_native_take() {
                        let missed = a.output.aux_source_frames(missed_packets);
                        if !a.navigation_pcm_ready() || input.retire_late(kind,handled,missed) {
                            if !keep_opus_clock(a) { a.output.skip_aux_packets(missed_packets); }
                            skipped += missed;
                        }
                    }
                }
                true
            },
        };
        if stop.requested.load(Ordering::Acquire) {break;}
        if let Some(probe) = &mut recovery_diagnostics {
            if let Some(modes) = session.resource.modes.try_lock() {
                probe.phone_changed(modes.call_audio_epochs().0, modes.phone_entity() != 0);
            }
        }
        let(epoch,queued,route)={let p=input.lanes[index(kind)].lock();(p.epoch,p.samples.len(),input.route(kind,&p))};
        if cleanup.pending() {
            let media_epoch=input.media_epoch.load(Ordering::Acquire);
            let fresh=media_epoch!=recovery_media_epoch || epoch!=recovery_source_epoch;
            if fresh {cleanup_attempts=0;}
            let retry = if cleanup.navigation_waiting_for_call {
                call_idle()
            } else {
                fresh || cleanup_attempts < 2 && cleanup_mark.elapsed() >= Duration::from_secs(1)
            };
            if retry {
                cleanup.run(kind,&session,&commands,&allocated,false).await;
                cleanup_attempts+=1;cleanup_mark=tokio::time::Instant::now();
                recovery_media_epoch=media_epoch;recovery_source_epoch=epoch;
            }
            if cleanup.pending() {
                if cleanup_attempts >= 2 && cleanup.main_transition.as_ref().is_some_and(|state| state.call_media_paused) {
                    crate::emit_log("CALL-AUDIO: speech cleanup blocked media restoration; close session");
                    session.control.close();
                    break;
                }
                continue;
            }
        }
        if let Some((epoch, grant)) = fallback_after_cleanup.as_ref() {
            let completed = {
                let modes = grant.resource.modes.lock();
                grant.resource.control.without_pending_native_navigation_take(|| {
                    if grant.lease.valid(&modes) { fallback_to_mix(&input, kind, *epoch, &fallback); }
                    else { input.fail(kind, *epoch, Route::Drop); }
                }).is_some()
            };
            if completed { fallback_after_cleanup = None; }
            continue;
        }
        if awaiting_native_take() { continue; }
        if let Some(current)=active.as_mut() {
            let late_duck = current.pending_duck.as_ref().and_then(|pending| pending.poll(&session.control));
            if late_duck.is_some() { current.pending_duck = None; }
            let lease_valid = current.lease.valid(&session);
            let (epoch, stale, idle, gain_failed, close, silence_prompt) = {
                let mut lane = input.lanes[index(kind)].lock();
                // The tail speaker may have completed SETUP after a new
                // RECOG_START, even before the next VR INIT changes epoch.
                let preempted = kind == Kind::Speech && (*stop.call_pending.borrow() ||
                    current.output.stream_type() == 106 &&
                    lane.recognition.is_some_and(|id| input.speech_capture.get().is_some_and(|b| b.uses_shared(id))));
                let stale = lane.epoch != handled || !lease_valid || preempted ||
                    (kind == Kind::Speech && input.route(kind, &lane) == Route::Drop);
                let tail_empty = lane.samples.is_empty()
                    && !current.output.navigation_eld.as_ref().is_some_and(|eld| eld.overlap_pending());
                let drained = lane.ended && tail_empty;
                let idle = !retain_navigation && !(kind == Kind::Navigation && session.box_navigation)
                    && lane.navigation_stop.is_none() && lane.samples.is_empty()
                    && last_data.elapsed() > Duration::from_secs(5);
                let mut silence_prompt = None;
                let waiting = if retain_navigation {
                    let timeout = if lane.navigation_quiet { NAVIGATION_QUIET_TAIL } else { NAVIGATION_SILENCE_RELEASE };
                    let silence_expired = !lane.ended && tail_empty && lane.last_navigation_signal
                        .is_some_and(|at| at.elapsed() >= timeout);
                    if (drained || silence_expired) && !stale {
                        input.navigation_playback.send_if_modified(|phase| {
                            if phase.drained { return false; }
                            if silence_expired && phase.release_at.is_none() {
                                phase.release_at = Some(tokio::time::Instant::now());
                                phase.silence_released = true;
                                silence_prompt = Some(phase.revision);
                            }
                            if phase.release_at.is_none() { return false; }
                            phase.drained = true;
                            true
                        });
                    }
                    true
                } else if drained && !stale {
                    let hold = if kind == Kind::Navigation && session.box_navigation {
                        NAVIGATION_RELEASE_DELAY
                    } else {
                        CARWITH_NAVIGATION_HOLD
                    };
                    lane.navigation_stop.as_mut().is_some_and(|stop| {
                        // Give the next prompt a short interval after the old tail drains.
                        let now = tokio::time::Instant::now();
                        now < *stop.deadline.get_or_insert(now + hold)
                    })
                } else { false };
                let late_rejected = !stale && late_duck == Some(true);
                let gain_failed = retain_navigation && !stale && input.navigation_playback.borrow().gain_failed;
                let end_drained = retain_navigation && lane.route_ended && tail_empty &&
                    (lane.ended || last_data.elapsed() >= Duration::from_secs(1));
                let retire_route = end_drained && !stale && !gain_failed && !late_rejected;
                let box_silence_expired = !retain_navigation && kind == Kind::Navigation && session.box_navigation
                    && !lane.ended && tail_empty && lane.last_navigation_signal.is_some_and(|at| {
                        let timeout = if lane.navigation_quiet { NAVIGATION_QUIET_TAIL } else { NAVIGATION_SILENCE_RELEASE };
                        at.elapsed() >= timeout
                    });
                let close = stale || idle || gain_failed || late_rejected || retire_route || box_silence_expired || (drained && !waiting);
                let epoch = lane.epoch;
                if close && lane.epoch == handled {
                    lane.reply_duck_until = None;
                    // Commit the close under the same lock that admits new PCM.
                    lane.installed_navigation = None;
                    if gain_failed {
                        if let Some(stopped) = lane.navigation_stop.as_mut() {
                            stopped.deadline = Some(tokio::time::Instant::now());
                        }
                    }
                    let box_drained = !retain_navigation && kind == Kind::Navigation && session.box_navigation && drained && !waiting;
                    if retire_route || box_silence_expired || box_drained {
                        let retired_format = lane.format;
                        input.replace_input(kind, &mut lane, None);
                        lane.retired_navigation_format = retired_format;
                        if retire_route {
                            crate::emit_log("AUX-AUDIO: route ended; drained type 101");
                        } else if box_silence_expired {
                            crate::emit_log("AUX-AUDIO: bmw_id85 box_navigation silence timeout; retiring type 101");
                        }
                    }
                }
                (epoch, stale, idle, late_rejected || gain_failed && (!lane.ended || !tail_empty), close, silence_prompt)
            };
            if let Some(prompt) = silence_prompt {
                crate::emit_log(&format!("NAV-VOLUME: RTSP#{} navStream={} navEpoch={handled} prompt={prompt} phase=silence_timeout monoNs={}",
                    session.control.trace_id(), current.stream_id, crate::timing::monotonic_nanos()));
            }
            if close {
                let idle_navigation = match &current.lease {
                    Lease::Navigation(grant) if (idle || gain_failed) && !stale => Some(grant.clone()),
                    _ => None,
                };
                finish(kind,active.take().unwrap(),&session,&commands,&allocated,&mut cleanup,false).await;
                if stale && epoch==handled {input.fail(kind,epoch,Route::Drop);}
                else if let Some(grant) = idle_navigation { fallback_after_cleanup = Some((epoch, grant)); }
                else if idle && !stale {input.fail(kind,epoch,Route::Mix);}
                continue;
            }
        }
        if active.is_none() && route==Route::Independent && queued>0 && handled!=epoch {
            if retain_navigation && !call_idle() { continue; }
            let transition = if kind == Kind::Speech {
                // An assistant reply can arrive while its microphone stream is
                // releasing the main slot. Keep the bounded reply queue intact.
                let Ok(guard) = stop.main_transition.clone().try_lock_owned() else { continue; };
                // The duplex sender may have consumed this reply since the snapshot.
                let pending = input.lanes[index(kind)].lock();
                if pending.duplex || pending.epoch != epoch || pending.samples.is_empty() || input.route(kind, &pending) != Route::Independent {
                    continue;
                }
                Some(guard)
            } else { None };
            let prior_handled = std::mem::replace(&mut handled, epoch);
            match start(kind,&session,&input,epoch,&stop,&commands,&allocated,&mut cleanup,transition).await {
                Ok(output)=>{
                    let navigation = match &output.lease {
                        Lease::Navigation(grant) => Some(grant.lease.clone()),
                        Lease::Speech(_) => None,
                    };
                    let wire_type = output.output.stream_type();
                    let samples = output.output.samples_per_packet();
                    let rate = output.output.sample_rate();
                    let codec = output.output.codec_name();
                    tick = tokio::time::interval(Duration::from_nanos(samples as u64 * 1_000_000_000 / u64::from(rate)));
                    tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
                    active=Some(output);tick.reset();sync.reset();last_data=tokio::time::Instant::now();
                    input.set_navigation_output_installed(kind, epoch, navigation);
                    crate::emit_log(&format!("AUX-AUDIO: {:?} independent type={} {codec} {rate}Hz mono SPF{samples} ready; receiver audibility unconfirmed",kind,wire_type));
                }
                Err(error)=>{
                    let (message,route)=match error {
                        StartError::NavigationDeferred => { handled = prior_handled; continue; }
                        StartError::NavigationFailed(grant, e) => {
                            fallback_after_cleanup = Some((epoch, grant));
                            crate::emit_log(&format!("AUX-AUDIO: navigation SETUP failed: {e}"));
                            continue;
                        }
                        StartError::Refused(e)=>{input.fail(kind,epoch,Route::Drop);(e,Route::Drop)}
                        StartError::Failed(e)=>{fallback_to_mix(&input,kind,epoch,&fallback);(e,Route::Mix)}
                    };
                    crate::emit_log(&format!("AUX-AUDIO: {:?} start failed: {message}; route={route:?}",kind));
                }
            }
            continue;
        }
        if is_tick {
            if let Some(a)=active.as_mut() {
                // A new INIT can supersede an awaited SETUP. Never send its queued
                // samples with the preceding resource/stream generation.
                let keep_clock = keep_opus_clock(a);
                let mut frame={let mut p=input.lanes[index(kind)].lock();
                    if p.epoch!=handled || (kind == Kind::Speech && input.route(kind, &p) != Route::Independent) {continue;}
                    if a.navigation_pcm_ready() {
                        a.output.take_aux_frame(&mut p.samples)
                    } else if keep_clock {
                        // Carry only silence while the replacement duck is still queued.
                        Vec::new()
                    } else {
                        a.output.skip_aux_packets(1);
                        continue;
                    }
                };
                if retain_navigation && !keep_clock && frame.is_empty()
                    && !a.output.navigation_eld.as_ref().is_some_and(|eld| eld.overlap_pending()) {
                    // Keep the receiver's RTP clock moving between prompts with
                    // no silent audio packets or encoder work.
                    a.output.skip_aux_packets(1);
                    continue;
                }
                if !frame.is_empty() {last_data=tokio::time::Instant::now();}
                let rtp = a.output.next_rtp_timestamp();
                let before_write = a.output.packets_sent();
                let audible_reply = a.output.stream_type() == 106 && frame.iter().any(|sample| *sample != 0);
                let signal = recovery_diagnostics.as_ref().is_some_and(|probe|
                    probe.wants_signal() && frame.iter().any(|sample| *sample != 0));
                if let Err(error)=a.output.send_aux_pcm(&mut frame).await {
                    crate::emit_log(&format!("AUX-AUDIO: {:?} send failed: {error}",kind));
                    if let (Some(_), Lease::Navigation(grant)) = (&a.output.navigation_eld, &a.lease) {
                        let mut lane = input.lanes[index(kind)].lock();
                        if lane.epoch == handled {
                            for sample in frame.into_iter().rev() { lane.samples.push_front(sample); }
                        }
                        fallback_after_cleanup = Some((handled, grant.clone()));
                    } else { input.fail(kind,handled,Route::Drop); }
                    input.set_navigation_output_installed(kind, handled, None);
                    finish(kind,active.take().unwrap(),&session,&commands,&allocated,&mut cleanup,false).await;
                    continue;
                }
                packets=a.output.packets_sent();
                if packets > before_write {
                    if audible_reply {
                        let mut lane = input.lanes[index(kind)].lock();
                        if lane.epoch == handled {
                            lane.reply_duck_until = Some(Instant::now() + Duration::from_millis(150));
                        }
                    }
                    if before_write == 0 && a.output.stream_type() == 106 {
                        crate::emit_log(&format!("AUX-AUDIO: RTSP#{} type=106 first RTP id={} ts={rtp} signal={audible_reply}", session.control.trace_id(), a.stream_id));
                    }
                    if let Some(probe) = &mut recovery_diagnostics {
                        let packet = crate::nav_recovery_diagnostics::Packet { stream: a.stream_id, rtp,
                            rate: a.output.sample_rate(), ns: crate::timing::monotonic_nanos() };
                        if let Some(event) = probe.written(packet, signal) {
                            let feedback = match session.control.nav_recovery_feedback.get().map(|queue| queue.try_send(event)) {
                                Some(Ok(())) => "queued",
                                Some(Err(mpsc::error::TrySendError::Full(_))) => "queue_full",
                                _ => "poll_unavailable",
                            };
                            event.log(session.control.trace_id(), feedback);
                        }
                    }
                }
            }
        }
        if last_log.elapsed()>=Duration::from_secs(5) {
            crate::emit_log(&format!("AUX-AUDIO: {:?} active={} packets={packets} queuedFrames={} skippedSourceFrames={skipped}; no content",kind,active.is_some(),queued/2));
            last_log=tokio::time::Instant::now();
        }
    }
    if let Some(current)=active {
        input.set_navigation_output_installed(kind, handled, None);
        if kind == Kind::Speech { input.fail(kind, handled, Route::Drop); }
        finish(kind,current,&session,&commands,&allocated,&mut cleanup,true).await;
    }
    if cleanup.pending() {cleanup.run(kind,&session,&commands,&allocated,true).await;}
}

fn fallback_to_mix(input: &Input, kind: Kind, epoch: u64, fallback: &mpsc::UnboundedSender<crate::engine::SourceEvent>) {
    let samples = input.fail(kind, epoch, Route::Mix);
    if !samples.is_empty() {
        let _ = fallback.send(crate::engine::SourceEvent::AuxFallback { kind, epoch, samples });
    }
}


#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test(start_paused = true)]
    async fn id85_queued_stop_only_bridges_a_prompt_in_the_same_short_gap() {
        let kind = Kind::Navigation;
        let sound = 1000i16.to_le_bytes().repeat(960);
        for (enabled, route_end, delay, reuse) in [
            (true, false, 299, true),
            (true, false, 300, false),
            (true, true, 1, false),
            (false, false, 1, false),
        ] {
            let input = Input::for_session(true, true);
            input.id85_queued_navigation.store(enabled, Ordering::Relaxed);
            input.configure(&capabilities(), &[kind]);
            input.init(kind, 48_000, 1);
            input.push(kind, 48_000, 1, &sound);
            let first = input.navigation_source_epoch();
            input.stop(kind);
            assert_eq!(input.push(kind, 48_000, 1, &sound), Route::Drop);
            input.init(kind, 48_000, 1);
            assert_eq!(input.push(kind, 48_000, 1, &[0; 1920]), Route::Drop);
            tokio::time::advance(Duration::from_millis(delay)).await;
            if route_end {
                input.end_navigation_route();
                input.begin_navigation_route();
            }
            input.stop(kind);
            input.init(kind, 48_000, 1);
            assert_eq!(input.push(kind, 48_000, 1, &sound), Route::Independent);
            assert_eq!(input.navigation_source_epoch() == first, reuse);
        }
    }

    #[tokio::test(start_paused = true)]
    async fn navigation_pause_under_setup_backpressure_preserves_both_words() {
        let input = Input::for_session(false, false);
        let kind = Kind::Navigation;
        input.configure(&capabilities(), &[kind]);
        input.init(kind, 48_000, 2);
        let word = |frame: [u8; 4]| frame.repeat(960);
        for _ in 0..10 {
            input.push(kind, 48_000, 2, &word([1, 0, 0, 0]));
        }
        for _ in 0..12 {
            tokio::time::advance(Duration::from_millis(20)).await;
            input.push(kind, 48_000, 2, &word([0; 4]));
        }
        for _ in 0..10 {
            input.push(kind, 48_000, 2, &word([0, 0, 2, 0]));
        }
        let mut lane = input.lanes[index(kind)].lock();
        let pcm = lane.samples.make_contiguous();
        assert_eq!(pcm.len(), 48_000);
        assert!(pcm[..19_200].chunks_exact(2).all(|frame| frame == [1, 0]));
        assert!(pcm[19_200..28_800].iter().all(|&sample| sample == 0));
        assert!(pcm[28_800..].chunks_exact(2).all(|frame| frame == [0, 2]));
        assert!(input.navigation_playback.borrow().release_at.is_none());
    }

    #[tokio::test(start_paused = true)]
    async fn independent_navigation_zero_fill_cannot_hold_flush_evict_speech_or_extend_stop() {
        for (carwith, bmw) in [(false, false), (true, true)] {
            let input = Input::for_session(carwith, bmw);
            let kind = Kind::Navigation;
            let allocated = [AtomicU8::new(0), AtomicU8::new(0)];
            let quiet = [0; 3840];
            input.init(kind, 48_000, 2);
            assert_eq!(input.push(kind, 48_000, 2, &quiet), Route::Mix);
            input.configure(&capabilities(), &[kind]);
            assert_eq!(input.push(kind, 48_000, 2, &quiet), Route::Drop);
            assert_eq!(input.without_aux_audio(&allocated, || 42), Some(42));
            let at = tokio::time::Instant::now();
            let sound = 1i16.to_le_bytes().repeat(1920);
            assert_eq!(input.push(kind, 48_000, 2, &sound), Route::Independent);
            for _ in 0..64 { input.push(kind, 48_000, 2, &quiet); }
            assert!(input.without_aux_audio(&allocated, || ()).is_none());
            {
                let mut lane = input.lanes[index(kind)].lock();
                assert_eq!(lane.samples.front(), Some(&1));
                lane.samples.clear();
            }
            tokio::time::advance(NAVIGATION_QUIET_TAIL).await;
            assert_eq!(input.push(kind, 48_000, 2, &quiet), Route::Drop);
            input.stop(kind);
            if bmw {
                // AltAudio restores on teardown, without a retained playback phase.
                assert!(input.navigation_playback.borrow().release_at.is_none());
            } else {
                assert_eq!(input.navigation_playback.borrow().release_at, Some(at + NAVIGATION_QUIET_TAIL));
            }
            input.init(kind, 48_000, 2);
            assert_eq!(input.push(kind, 48_000, 2, &quiet), Route::Drop);
            assert_eq!(input.push(kind, 48_000, 2, &sound), Route::Independent);
            assert!(input.navigation_playback.borrow().release_at.is_none());
            assert!(!input.lanes[index(kind)].lock().navigation_quiet);
        }
    }

    #[test]
    fn flush_waits_for_navigation_stream_teardown_after_the_input_drains() {
        let input = Input::default();
        let allocated = [AtomicU8::new(0), AtomicU8::new(0)];
        input.init(Kind::Navigation, 48_000, 2);
        input.stop(Kind::Navigation);
        allocated[index(Kind::Navigation)].store(101, Ordering::Release);
        assert!(input.without_aux_audio(&allocated, || 42).is_none());
        allocated[index(Kind::Navigation)].store(0, Ordering::Release);
        assert_eq!(input.without_aux_audio(&allocated, || 42), Some(42));
    }

    #[test]
    fn first_prompt_can_reuse_format_before_the_ended_route_retires() {
        let input = Input::for_session(true, false);
        let kind = Kind::Navigation;
        input.configure(&capabilities(), &[kind]);
        let rate = 48_000;
        let pcm = 4000i16.to_le_bytes().repeat(960);
        input.init(kind, rate, 1);
        assert_eq!(input.push(kind, rate, 1, &pcm), Route::Independent);
        let old_epoch = input.navigation_source_epoch();
        input.stop(kind);
        input.end_navigation_route();
        assert_eq!(input.push(kind, rate, 1, &pcm), Route::Drop);
        input.begin_navigation_route();
        assert_eq!(input.push(kind, rate, 1, &[0; 1920]), Route::Drop);
        assert_eq!(input.navigation_source_epoch(), old_epoch);
        assert_eq!(input.push(kind, rate, 1, &pcm), Route::Independent);
        assert_ne!(input.navigation_source_epoch(), old_epoch);
        let current = input.lanes[index(kind)].lock();
        assert!(!current.route_ended);
        assert_eq!(current.samples.len(), 1920);
    }
    fn capabilities()->Value {Value::dict(vec![("audioFormats",Value::array(vec![
        Value::dict(vec![("type",Value::int(100)),("audioType",Value::str("speechRecognition")),("audioOutputFormats",Value::int(1<<29))]),
        Value::dict(vec![("type",Value::int(101)),("audioType",Value::str("default")),("audioOutputFormats",Value::int(1<<30))]),
    ]))])}
    #[test]
    fn navigation_reset_retires_a_failed_setup_before_delayed_mix_delivery() {
        let kind = Kind::Navigation;
        for pre_duck in [true, false] {
            let input = Input::for_session(false, pre_duck);
            input.configure(&capabilities(), &[kind]);
            input.init(kind, 48000, 1);
            let epoch = input.navigation_source_epoch().unwrap();
            assert_eq!(input.push(kind, 48000, 1, &[1; 480]), Route::Independent);
            assert!(!input.fail(kind, epoch, Route::Mix).is_empty());
            input.reset_navigation_source();
            assert_ne!(input.navigation_source_epoch(), Some(epoch));
            assert_eq!(input.push(kind, 48000, 1, &[1; 480]), Route::Drop);
        }
    }
    #[test]
    fn actual_capture_and_output_fallback_override_the_advertised_split() {
        let input = Input::default();
        let mut modes = crate::modes::Modes::initial();
        input.configure(&capabilities(), &[Kind::Navigation]);
        assert_eq!(input.navigation_output(Some(false), true, &modes), NavigationOutput::Mixed);
        assert_eq!(input.navigation_output(None, true, &modes), NavigationOutput::Pending);
        assert_eq!(input.navigation_output(Some(true), false, &modes), NavigationOutput::Mixed);
        assert_eq!(input.navigation_output(Some(true), true, &modes), NavigationOutput::Pending);
        input.init(Kind::Navigation, 48000, 2);
        assert_eq!(input.navigation_output(None, true, &modes), NavigationOutput::Pending);
        let epoch = input.lanes[index(Kind::Navigation)].lock().epoch;
        let old_lease = modes.navigation_audio().unwrap();
        input.set_navigation_output_installed(Kind::Navigation, epoch, Some(old_lease.clone()));
        assert_eq!(input.navigation_output(None, true, &modes), NavigationOutput::Independent);
        for native in [true, false] {
            assert!(modes.change(&Value::dict(vec![("appStates", Value::array(vec![Value::dict(vec![
                ("appStateID", Value::int(3)), ("state", Value::Bool(native)),
            ])]))])));
            assert_eq!(input.navigation_output(None, true, &modes), NavigationOutput::Pending);
        }
        input.set_navigation_output_installed(Kind::Navigation, epoch, modes.navigation_audio());
        assert_eq!(input.navigation_output(None, true, &modes), NavigationOutput::Independent);
        input.fail(Kind::Navigation, epoch, Route::Mix);
        assert_eq!(input.navigation_output(Some(true), true, &modes), NavigationOutput::Mixed);
        input.init(Kind::Navigation, 48000, 2);
        input.set_navigation_output_installed(Kind::Navigation, epoch, Some(old_lease));
        assert_eq!(input.navigation_output(None, true, &modes), NavigationOutput::Pending);
    }
    #[test]
    fn independent_input_is_bounded_and_stop_keeps_only_its_tail() {
        let input=Input::default();input.configure(&capabilities(), &[Kind::Speech,Kind::Navigation]);
        input.init(Kind::Speech,16000,1);input.init(Kind::Navigation,48000,2);
        assert_eq!(input.push(Kind::Speech,16000,1,&1500i16.to_le_bytes().repeat(160)),Route::Independent);
        assert!(input.independent(Kind::Speech));
        let before=input.lanes[0].lock().samples.len();assert!(before>0);
        input.stop(Kind::Speech);
        assert_eq!(input.lanes[0].lock().samples.len(),before);
        assert_eq!(input.push(Kind::Speech,16000,1,&[1,0]),Route::Drop);
        assert_eq!(input.push(Kind::Navigation,48000,2,&[1;400000]),Route::Independent);
        assert_eq!(input.lanes[1].lock().samples.len(),48000);
        input.init(Kind::Speech,16000,1);assert!(input.lanes[0].lock().samples.is_empty());
    }
    #[test]
    fn old_stream_lateness_cannot_discard_a_new_reply_generation() {
        let input=Input::default();input.configure(&capabilities(), &[Kind::Speech,Kind::Navigation]);
        input.init(Kind::Speech,16000,1);
        let old=input.lanes[0].lock().epoch;
        input.push(Kind::Speech,16000,1,&[1;640]);
        input.init(Kind::Speech,16000,1);
        input.push(Kind::Speech,16000,1,&[2;640]);
        let next=input.lanes[0].lock().epoch;
        let samples=input.lanes[0].lock().samples.clone();
        assert!(!input.retire_late(Kind::Speech,old,9600));
        assert_eq!(input.lanes[0].lock().samples,samples);
        assert!(input.retire_late(Kind::Speech,next,960));
        assert!(input.lanes[0].lock().samples.len()<samples.len());
    }
    #[test]
    fn speech106_capabilities_before_first_mix_move_the_prefix_to_the_reply_lane_once() {
        let input = Input::default();
        input.init(Kind::Speech, 48000, 2);
        assert_eq!(input.push(Kind::Speech, 48000, 2, &[1; 3840]), Route::Mix);
        assert_eq!(input.speech_mix_state(false), (false, None, false));
        input.configure(&capabilities(), &[Kind::Speech]);
        assert_eq!(input.speech_mix_state(true), (true, None, false));
        assert_eq!(input.lanes[0].lock().samples.len(), 1920);
    }

    #[test]
    fn speech106_late_capabilities_do_not_replay_pcm_already_handed_to_the_mixer() {
        let input = Input::default();
        let reply = Kind::Speech;
        input.init(reply, 16000, 1);
        let previous = *input.speech_epoch.borrow();
        assert_eq!(input.push(reply, 16000, 1, &[1; 640]), Route::Mix);
        assert_eq!(input.speech_mix_state(true), (false, None, false));
        input.configure(&capabilities(), &[reply]);
        assert_eq!(input.push(reply, 16000, 1, &[2; 640]), Route::Mix);
        assert!(input.lanes[0].lock().samples.is_empty());
        input.stop(reply);
        input.init(reply, 16000, 1);
        assert!(!input.speech_epoch_is(previous));
        assert_eq!(input.push(reply, 16000, 1, &[3; 640]), Route::Independent);
    }

    #[test]
    fn unsupported_lanes_keep_the_existing_mixer_route() {
        let input=Input::default();input.configure(&Value::dict(vec![]), &[Kind::Speech,Kind::Navigation]);input.init(Kind::Speech,16000,1);
        assert_eq!(input.push(Kind::Speech,16000,1,&[1,0]),Route::Mix);
        assert!(!input.independent(Kind::Speech));
    }
}

#[cfg(test)]
#[path="aux_audio_tests.rs"]
mod integration_tests;
