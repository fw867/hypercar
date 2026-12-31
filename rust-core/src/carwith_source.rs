//! Source lifetime and bounded pre-roll are independent of AirPlay engine lifetime.
use std::{collections::VecDeque, sync::Arc, time::{Duration, Instant}};
use parking_lot::Mutex;
use once_cell::sync::Lazy;
use tokio::sync::mpsc;
use crate::{engine::{CarLifeEvent, EngineConfig}, carlife::{CarLifeConfig, CarLifeHub, CarWithSourceBudget, CarWithSourcePolicy, DialStop}, video_format::{FrameOrigin, VideoCodec}};

mod cadence;
pub(crate) use cadence::SourceCadence;

const MAX_GOP_BYTES: usize = 4 * 1024 * 1024;
const MAX_GOP_FRAMES: usize = 180;
const MAX_GOP_AGE: Duration = Duration::from_secs(2);

#[derive(Debug, Default)]
struct NavigationCache {
    revision: u64,
    cue: Option<(crate::carlife::navigation::NavigationUpdate, u64)>,
}

impl NavigationCache {
    fn replace(&mut self, cue: Option<(crate::carlife::navigation::NavigationUpdate, u64)>) {
        self.revision = self.revision.wrapping_add(1);
        self.cue = cue;
    }
}

#[derive(Debug, Clone)]
pub struct NavigationReplay {
    cache: Arc<Mutex<NavigationCache>>,
    revision: u64,
}

impl NavigationReplay {
    pub(crate) fn with_current<T>(&self,
        consume: impl FnOnce(&crate::carlife::navigation::NavigationUpdate, u64) -> T) -> Option<T> {
        let cache = self.cache.lock();
        if cache.revision != self.revision { return None; }
        cache.cue.as_ref().map(|(cue, sampled_at)| consume(cue, *sampled_at))
    }
}

#[derive(Default)]
struct Feed {
    target: Option<mpsc::UnboundedSender<(CarLifeEvent, FrameOrigin)>>,
    replay_wait: Option<Instant>,
    cadence: Option<Arc<Mutex<SourceCadence>>>,
    hub: std::sync::Weak<CarLifeHub>,
    parameters: Vec<(u8, CarLifeEvent)>,
    gop: VecDeque<CarLifeEvent>, bytes: usize, since: Option<Instant>,
    codec: Option<VideoCodec>, size: Option<(u32,u32)>, source_fps: Option<u32>,
    formats: [Option<CarLifeEvent>;3], handshake: bool,
    navigation: Arc<Mutex<NavigationCache>>,
    xiaomi_carwith: bool,
    pending_media: Option<(Instant, CarLifeEvent)>,
    // Lane numbers increase across reconnects. 3 = initialized, waiting for audible MEDIA.
    playback: (u64, u8),
    retired_media_lane: u64,
    media_rate: tokio::sync::watch::Sender<Option<u32>>,
}
impl Feed {
    fn reset_cadence(&self) {
        if let Some(stats) = &self.cadence { stats.lock().reset_window(); }
    }
    fn clear_video(&mut self) {self.gop.clear(); self.bytes=0; self.since=None;}
    fn reset_video(&mut self) {
        self.reset_cadence();
        self.replay_wait = None;
        self.clear_video(); self.parameters.clear(); self.codec=None;
        self.size=None; self.source_fps=None; self.handshake=false;
    }
    fn playback_state(&mut self, lane: u64, state: u8) {
        if lane < self.playback.0 { return; }
        if state != 0 && self.playback == (lane, state) { return; }
        // attach() replays the latest MEDIA state before any undelivered CMD. On Xiaomi,
        // don't let RESUME or a replacement stream confirm an earlier song and its JPEG.
        // A CMD before the first INIT or after PAUSE can still describe the next song.
        let replacement = (lane != self.playback.0 && self.playback.1 != 0) ||
            (state == 3 && matches!(self.playback.1, 1 | 2));
        if state == 0 || (self.xiaomi_carwith && (state == 2 || replacement)) {
            self.pending_media = None;
        }
        if state == 3 && self.playback == (lane, 1) { return; }
        self.playback = (lane, state);
        if let Some(tx) = &self.target {
            let _ = tx.send((CarLifeEvent::NowPlayingStatus(state), FrameOrigin::Live));
        }
    }

    fn receive(&mut self, event: CarLifeEvent) {
        // Retire stale events before forwarding to the engine or its headset tap.
        let lane = match &event {
            CarLifeEvent::MediaTransportState { lane, .. } => Some(*lane),
            CarLifeEvent::AudioData { media_lane, .. } => media_lane.map(|a| a.lane),
            CarLifeEvent::AudioInit { lane, .. } | CarLifeEvent::AudioStop { lane, .. } => *lane,
            _ => None,
        };
        if lane.is_some_and(|id| id <= self.retired_media_lane || id < self.playback.0) { return; }
        match &event {
            CarLifeEvent::SourceReset { cache_cleared } => {
                self.reset_video();
                self.formats=[None,None,None];
                self.navigation.lock().replace(None);
                self.pending_media = None;
                self.retired_media_lane = self.playback.0;
                self.playback.1 = 0;
                self.media_rate.send_replace(None);
                if let Some(cleared) = cache_cleared { cleared.notify_one(); }
            }
            CarLifeEvent::VideoTransportRetired => self.reset_video(),
            CarLifeEvent::Handshake => self.handshake=true,
            CarLifeEvent::Navigation(Some(update)) if matches!(update.action, 1 | 2) =>
                self.navigation.lock().replace(Some((update.clone(), crate::timing::elapsed_realtime_millis()))),
            CarLifeEvent::Navigation(Some(update)) if update.action == 3 => self.navigation.lock().replace(None),
            CarLifeEvent::NavigationReset => {
                self.navigation.lock().replace(None);
                self.pending_media = None;
                self.playback.1 = 0;
            }
            // The projection source can start before the first AirPlay subscriber. Never
            // replay already-delivered metadata when a later engine replaces it.
            CarLifeEvent::MediaTransportState { lane, playback, .. } => {
                if *playback == 0 {
                    self.retired_media_lane = *lane;
                    self.formats[0] = None;
                }
                self.playback_state(*lane, *playback);
            }
            CarLifeEvent::AudioData { tts: false, media_lane: Some(arrival), data, .. }
                if !arrival.paused && arrival.lane >= self.playback.0 &&
                    (arrival.lane > self.playback.0 || self.playback.1 == 3) && data.iter().any(|&b| b != 0) =>
                self.playback_state(arrival.lane, 1),
            CarLifeEvent::MediaInfo(..) => {
                // A receiver may disappear between events. Recover only the undelivered
                // message, including its artwork, without cloning or replaying a sent one.
                let unsent = match &self.target {
                    Some(tx) => match tx.send((event, FrameOrigin::Live)) {
                        Ok(()) => return,
                        Err(err) => err.0.0,
                    },
                    None => event,
                };
                self.target = None;
                self.pending_media = Some((Instant::now(), unsent));
                return;
            }
            CarLifeEvent::EncoderFrameRate(rate) => self.source_fps = Some(*rate),
            CarLifeEvent::EncoderResolution{width,height} => {
                if self.size.is_some_and(|old|old!=(*width,*height)) {
                    self.reset_cadence();
                    self.clear_video(); self.parameters.clear();
                }
                self.size=Some((*width,*height));
            }
            CarLifeEvent::AudioInit{tts,rate,..} => {
                self.formats[*tts as usize]=Some(event.clone());
                if !tts { self.media_rate.send_replace(Some(*rate)); }
            }
            CarLifeEvent::VoiceAudioInit{..} => self.formats[2]=Some(event.clone()),
            CarLifeEvent::AudioStop{tts, ..} => {
                if !tts { self.playback_state(self.playback.0, 0); }
                self.formats[*tts as usize]=None;
            }
            CarLifeEvent::NavigationAudioReset => self.formats[1]=None,
            CarLifeEvent::VoiceAudioStop => self.formats[2]=None,
            CarLifeEvent::ClientLeft{video:true} => {self.clear_video(); self.handshake=false; self.replay_wait=None; self.reset_cadence();}
            _=>{}
        }
        let frame=match &event {
            CarLifeEvent::VideoFrame{pts_us,data}=>Some((*pts_us,data,VideoCodec::H264)),
            CarLifeEvent::VideoFrameTagged{pts_us,data,codec}=>Some((*pts_us,data,*codec)), _=>None,
        };
        if let Some((pts_us,data,codec))=frame {
            if self.codec!=Some(codec) {
                if self.codec.is_some() { self.reset_cadence(); }
                self.clear_video();self.parameters.clear();self.codec=Some(codec);
            }
            let mut idr=false;
            let mut picture=false;
            let nals = crate::screen::annexb_nals(data);
            for &nal in &nals {
                let kind=match codec {VideoCodec::H264=>nal[0]&31, VideoCodec::Hevc=>crate::hevc::nal_type(nal).unwrap_or(255)};
                idr |= match codec {VideoCodec::H264=>kind==5, VideoCodec::Hevc=>matches!(kind,19..=21)};
                picture |= match codec {VideoCodec::H264=>matches!(kind,1..=5), VideoCodec::Hevc=>kind<=31};
                let parameter=match codec {VideoCodec::H264=>matches!(kind,7|8), VideoCodec::Hevc=>matches!(kind,32..=34)};
                if parameter && nal.len()<=16*1024 {
                    let mut bytes=vec![0,0,0,1];bytes.extend_from_slice(nal);
                    let config=match codec {VideoCodec::H264=>CarLifeEvent::VideoFrame{pts_us,data:bytes},
                        VideoCodec::Hevc=>CarLifeEvent::VideoFrameTagged{pts_us,data:bytes,codec}};
                    let data_of=|event:&CarLifeEvent| match event {
                        CarLifeEvent::VideoFrame{data,..}|CarLifeEvent::VideoFrameTagged{data,..}=>data.clone(),_=>Vec::new()
                    };
                    if self.parameters.iter().any(|(old,event)|*old==kind && data_of(event)!=data_of(&config)) {self.clear_video();}
                    self.parameters.retain(|(old,_)|*old!=kind); self.parameters.push((kind,config));
                }
            }
            if picture {
                if let Some(stats) = &self.cadence {
                    stats.lock().observe_live(Instant::now(), idr, data.len(), codec, &nals);
                }
            }
            if idr {self.clear_video();self.since=Some(Instant::now());self.replay_wait=None;}
            if self.since.is_some() {
                self.bytes=self.bytes.saturating_add(data.len());
                self.gop.push_back(event.clone());
                if self.bytes>MAX_GOP_BYTES || self.gop.len()>MAX_GOP_FRAMES || self.since.unwrap().elapsed()>MAX_GOP_AGE {
                    self.clear_video();
                }
            }
            // Deltas after a shortened replay reference omitted pictures. Keep receiving
            // them for the source cache, but don't forward them into the decoder.
            if let Some(since) = self.replay_wait.filter(|_| picture) {
                if since.elapsed() >= Duration::from_secs(3) {
                    self.replay_wait = Some(Instant::now());
                    if let Some(hub) = self.hub.upgrade() { hub.request_keyframe(); }
                }
                return;
            }
        }
        // Always drain the source. With no engine, PCM/video is never queued unboundedly.
        if self.target.as_ref().is_some_and(|tx|tx.send((event, FrameOrigin::Live)).is_err()) {self.target=None;}
    }
    fn attach(&mut self)->mpsc::UnboundedReceiver<(CarLifeEvent, FrameOrigin)> {
        let (tx,rx)=mpsc::unbounded_channel();
        let _=tx.send((CarLifeEvent::SourceReset { cache_cleared: None }, FrameOrigin::Live));
        if self.handshake {let _=tx.send((CarLifeEvent::Handshake, FrameOrigin::Live));}
        if self.playback.1 != 0 {
            let _ = tx.send((CarLifeEvent::NowPlayingStatus(self.playback.1), FrameOrigin::Cached));
        }
        if let Some((at, info)) = self.pending_media.take() {
            if at.elapsed() <= Duration::from_secs(5) {
                let _ = tx.send((info, FrameOrigin::Cached));
            }
        }
        {
            let mut cache = self.navigation.lock();
            cache.revision = cache.revision.wrapping_add(1);
            if cache.cue.is_some() {
                let replay = NavigationReplay { cache: self.navigation.clone(), revision: cache.revision };
                let _ = tx.send((CarLifeEvent::NavigationReplay(replay), FrameOrigin::Cached));
            }
        }
        for format in self.formats.iter().flatten() {let _=tx.send((format.clone(), FrameOrigin::Cached));}
        self.target=Some(tx); self.replay(); rx
    }
    fn replay(&mut self) {
        if self.since.is_some_and(|at|at.elapsed()>MAX_GOP_AGE) {self.clear_video();}
        let Some(tx)=&self.target else {return;};
        let _=tx.send((CarLifeEvent::VideoReplay, FrameOrigin::Cached));
        if let Some(rate)=self.source_fps {let _=tx.send((CarLifeEvent::EncoderFrameRate(rate), FrameOrigin::Cached));}
        if let Some((width,height))=self.size {let _=tx.send((CarLifeEvent::EncoderResolution{width,height}, FrameOrigin::Cached));}
        for (_,parameter) in &self.parameters {let _=tx.send((parameter.clone(), FrameOrigin::Cached));}
        // Count parameter units too and leave room for the next live frame.
        // Both attach and screen resume already request a fresh sync picture.
        let compact = self.parameters.len() + self.gop.len() >= crate::video_queue::MAX_FRAMES;
        self.replay_wait = compact.then(Instant::now);
        let count = if compact { 1 } else { self.gop.len() };
        for frame in self.gop.iter().take(count) {let _=tx.send((frame.clone(), FrameOrigin::Cached));}
    }
}

struct Prepared {
    theme: Option<crate::carlife::theme::ThemeSource>,
    owner: u64, hub: Arc<CarLifeHub>, feed: Arc<Mutex<Feed>>,
    display: crate::carlife::DisplayRequest, microphone: Option<Arc<crate::mic_probe::ProbeControl>>,
    vehicle_gps: Arc<crate::carlife::vehicle_gps::PendingLocation>,
    source_budget: Option<CarWithSourcePolicy>,
    stop: Arc<DialStop>, task: tokio::task::JoinHandle<()>,
}
impl Drop for Prepared {
    fn drop(&mut self) {
        self.stop.cancel();
        self.task.abort();
        self.feed.lock().navigation.lock().replace(None);
        if let Some(mic)=&self.microphone {mic.request(false);}
    }
}
#[derive(Default)]
struct Slot {newest:u64, current:Option<Prepared>}
static SOURCE: Lazy<Mutex<Slot>>=Lazy::new(||Mutex::new(Slot::default()));

pub(crate) fn prepare(owner:u64,cfg:&EngineConfig, system_canvas:Option<crate::carlife::SystemCanvasHint>,
    source_budget: Option<CarWithSourcePolicy>,
)->Result<(),String> {
    prepare_source(owner, cfg, system_canvas, None, source_budget, DialStop::after_receiver_display().with_android_reopen_ack(),
        move |startup| {
            let ticket = SOURCE.lock().current.as_ref().filter(|source| source.owner == owner)
                .and_then(|source| source.stop.pending_reopen_ticket(startup));
            if let Some(ticket) = ticket {
                if !crate::reopen_carwith_entry(owner, startup, ticket) { finish_reopen(owner, ticket); }
            }
        })
}

pub(crate) fn honor_splash(owner: u64, ticket: u64) -> u64 {
    SOURCE.lock().current.as_ref().filter(|source| source.owner == owner)
        .map_or(0, |source| source.stop.honor_splash(ticket))
}

pub(crate) fn reopen_ticket_is_current(owner: u64, ticket: u64) -> bool {
    SOURCE.lock().current.as_ref().filter(|source| source.owner == owner)
        .is_some_and(|source| source.stop.reopen_ticket_is_current(ticket))
}

pub(crate) fn system_listener_refused(owner: u64, ticket: u64) -> bool {
    SOURCE.lock().current.as_ref().filter(|source| source.owner == owner)
        .is_some_and(|source| source.stop.system_listener_refused(ticket))
}

pub(crate) fn submit_reopen(owner: u64, ticket: u64) -> bool {
    SOURCE.lock().current.as_ref().filter(|source| source.owner == owner)
        .is_some_and(|source| source.stop.submit_reopen(ticket))
}

pub(crate) fn finish_reopen(owner: u64, ticket: u64) {
    if let Some(source) = SOURCE.lock().current.as_ref().filter(|source| source.owner == owner) {
        source.stop.finish_reopen(ticket);
    }
}

pub(crate) fn prepare_for(
    owner: u64,
    cfg: &EngineConfig,
    system_canvas: Option<crate::carlife::SystemCanvasHint>,
    receiver: Option<crate::carlife::ReceiverDisplay>,
    reopen: impl Fn(bool) + Send + Sync + 'static,
) -> Result<(), String> {
    prepare_source(owner, cfg, system_canvas, receiver, None, DialStop::default(), reopen)
}

fn prepare_source(
    owner: u64,
    cfg: &EngineConfig,
    system_canvas: Option<crate::carlife::SystemCanvasHint>,
    receiver: Option<crate::carlife::ReceiverDisplay>,
    source_budget: Option<CarWithSourcePolicy>,
    stop: DialStop,
    reopen: impl Fn(bool) + Send + Sync + 'static,
) -> Result<(), String> {
    let mut slot=SOURCE.lock();
    if slot.current.as_ref().is_some_and(|s|s.owner==owner) {return Ok(());}
    if owner==0 || owner<=slot.newest {return Err("stale CarWith source owner".into());}
    slot.current=None;slot.newest=owner;
    let system=cfg.system_carlife_source;
    let stop = Arc::new(stop.with_source_attempt(owner, system && cfg.samsung_carlife_diagnostics)
        .with_first_frame_policy(system, &cfg.head_unit_profile));
    // Cached display values are INIT hints. The AirPlay session confirms the live display.
    let cached = if cfg.carwith_cached_canvas && !system {
        crate::carlife::ReceiverDisplay {
            size: (cfg.width, cfg.height),
            max_fps: cfg.carwith_cached_max_fps.filter(|rate| *rate > 0),
            confirmed: false,
            preserve_source_canvas: false,
        }
    } else {
        crate::carlife::ReceiverDisplay::default()
    };
    let display = crate::carlife::DisplayRequest::new(receiver.unwrap_or(cached));
    let microphone=cfg.carlife_microphone_enabled().then(||Arc::new(crate::mic_probe::ProbeControl::for_carwith()));
    let vehicle_gps = Arc::new(crate::carlife::vehicle_gps::PendingLocation::default());
    let theme = cfg.carlife_receiver_theme.then(crate::carlife::theme::ThemeSource::default);
    let config=CarLifeConfig{
        dialect:if system {crate::carlife::CarLifeDialect::SystemAuto} else {crate::carlife::CarLifeDialect::CarWithEncrypted41},
        manufacturer:if system {cfg.hu_manufacturer.clone()} else {String::new()},
        model:if system {cfg.hu_model.clone()} else {String::new()},
        width:cfg.width,height:cfg.height,fps:cfg.carwith_fps(),
        source_max_edge:cfg.carwith_source_max_edge(),
        source_budget:source_budget.clone(),
        recover_missing_first_frame: cfg.carwith_recover_missing_first_frame,
        cached_system_canvas:system_canvas.filter(|_|system || cfg.denso_outback_hint),
        bt_address:if system && !cfg.hu_bt_address.is_empty() {cfg.hu_bt_address.clone()} else {cfg.device_id.clone()},
        bt_name:if system && !cfg.hu_bt_name.is_empty() {cfg.hu_bt_name.clone()} else {"HyperCar".into()},
        navigation_updates:cfg.carwith_navigation_enabled || cfg.enable_audio && cfg.independent_navigation_audio,
        microphone:microphone.clone(),vehicle_gps:Some(vehicle_gps.clone()),theme:theme.clone()};
    let (hub,mut events)=CarLifeHub::connect(config,"127.0.0.1".into(),stop.clone(),Some(display.clone()),
        reopen)?;
    let hub=Arc::new(hub);
    let feed = Arc::new(Mutex::new(Feed {
        hub: Arc::downgrade(&hub), xiaomi_carwith: cfg.xiaomi_carwith && !system, ..Feed::default()
    }));
    let sink = feed.clone();
    let task=tokio::spawn(async move {while let Some(event)=events.recv().await {sink.lock().receive(event);}});
    slot.current=Some(Prepared{owner,hub,feed,display,microphone,vehicle_gps,theme,source_budget,stop,task});
    drop(slot);
    crate::emit_log(&format!("CARWITH-SOURCE: owner={owner} seven-channel service prepared independently of AirPlay"));
    Ok(())
}
pub(crate) struct Attachment {
    pub cadence: Arc<Mutex<SourceCadence>>,
    pub theme: Option<Arc<crate::carlife::theme::ThemeLink>>,
    pub media_rate:tokio::sync::watch::Receiver<Option<u32>>,
    pub hub:Arc<CarLifeHub>, pub events:mpsc::UnboundedReceiver<(CarLifeEvent, FrameOrigin)>,
    pub display:crate::carlife::DisplayRequest, pub microphone:Option<Arc<crate::mic_probe::ProbeControl>>,
}
pub(crate) struct InputLease(pub Arc<CarLifeHub>);
impl Drop for InputLease {fn drop(&mut self) {self.0.release_touch();}}
pub(crate) fn attach(owner:u64)->Result<Attachment,String> {
    let slot=SOURCE.lock();let source=slot.current.as_ref().filter(|s|s.owner==owner).ok_or("CarWith source not prepared for this attempt")?;
    let cadence = Arc::new(Mutex::new(SourceCadence::default()));
    let (media_rate, events, compact) = {
        let mut feed = source.feed.lock();
        feed.cadence = Some(cadence.clone());
        (feed.media_rate.subscribe(), feed.attach(), feed.replay_wait.is_some())
    };
    source.hub.request_keyframe();
    crate::emit_log(&format!("CARWITH-SOURCE: owner={owner} media attached; cached GOP then live events compact={compact}"));
    let theme = source.theme.as_ref().map(|source| source.attach());
    Ok(Attachment{cadence,media_rate,hub:source.hub.clone(),events,display:source.display.clone(),theme,microphone:source.microphone.clone()})
}
pub(crate) fn stop(owner:u64) {
    let mut slot=SOURCE.lock();
    // A tap may retire this attempt before its off-thread prepare reaches Rust.
    slot.newest = slot.newest.max(owner);
    if slot.current.as_ref().is_some_and(|s|s.owner==owner) {slot.current=None;}
}

pub(crate) fn initial_launch_finished(owner: u64) {
    let slot = SOURCE.lock();
    if let Some(source) = slot.current.as_ref().filter(|source| source.owner == owner) {
        source.stop.initial_launch_finished();
    }
}

pub(crate) fn needs_initial_entry(owner: u64) -> bool {
    SOURCE.lock().current.as_ref().filter(|source| source.owner == owner)
        .is_some_and(|source| source.stop.needs_initial_entry())
}

pub(crate) fn observe_source_budget(owner: u64) -> Option<tokio::sync::watch::Receiver<Option<CarWithSourceBudget>>> {
    let slot = SOURCE.lock();
    slot.current.as_ref().filter(|source| source.owner == owner)?.source_budget.as_ref().map(CarWithSourcePolicy::subscribe)
}

pub(crate) fn with_hub(owner: u64, action: impl FnOnce(&CarLifeHub)) -> bool {
    let slot = SOURCE.lock();
    let Some(source) = slot.current.as_ref().filter(|source| source.owner == owner) else {
        return false;
    };
    action(&source.hub);
    true
}
pub(crate) fn phase_for_display(display: &crate::carlife::DisplayRequest) -> Option<Arc<crate::carlife::DiagnosticPhase>> {
    SOURCE.lock().current.as_ref().filter(|source| source.display.same_channel(display))
        .map(|source| source.stop.diagnostic_phase())
}
pub(crate) fn diagnostic_phase(owner: u64) -> Option<Arc<crate::carlife::DiagnosticPhase>> {
    SOURCE.lock().current.as_ref().filter(|source| source.owner == owner)
        .map(|source| source.stop.diagnostic_phase())
}
pub(crate) fn publish_vehicle_gps(owner: u64, tunnel: u64, fields: Option<[i64; 25]>) {
    let slot = SOURCE.lock();
    if let Some(source) = slot.current.as_ref().filter(|source| source.owner == owner) {
        source.vehicle_gps.update(tunnel, fields);
    }
}
pub(crate) fn replay(owner:u64) {
    let slot=SOURCE.lock();
    if let Some(source)=slot.current.as_ref().filter(|s|s.owner==owner) {
        let (cached, compact) = {
            let mut feed = source.feed.lock();
            feed.replay();
            (feed.gop.len(), feed.replay_wait.is_some())
        };
        source.hub.request_keyframe();
        crate::emit_log(&format!("CARWITH-SOURCE: owner={owner} screen ready; replay current bounded GOP frames={cached} compact={compact}"));
    }
}

pub(crate) fn request_fresh_video(owner: u64) {
    let slot = SOURCE.lock();
    if let Some(source) = slot.current.as_ref().filter(|source| source.owner == owner) {
        let feed = source.feed.lock();
        if let Some(tx) = &feed.target {
            for (_, parameter) in &feed.parameters {
                let _ = tx.send((parameter.clone(), FrameOrigin::Cached));
            }
        }
        source.hub.request_keyframe();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::sync::Notify;
    fn video(kind: u8) -> CarLifeEvent {
        CarLifeEvent::VideoFrame { pts_us: 1, data: vec![0,0,0,1,kind,8] }
    }

    #[test]
    fn media_during_initial_attach_is_consumed_once_and_never_reused_after_reset() {
        let attach = |feed: &mut Feed| {
            let mut stream = feed.attach();
            std::iter::from_fn(|| stream.try_recv().ok()).filter_map(|(event, _)| match event {
                CarLifeEvent::MediaInfo(text, _) => Some(text), _ => None,
            }).collect::<Vec<_>>()
        };
        let mut feed = Feed::default();
        feed.receive(CarLifeEvent::MediaInfo("a".into(), None));
        feed.receive(CarLifeEvent::MediaInfo("b".into(), None));
        assert_eq!(attach(&mut feed), vec!["b"]);
        assert!(attach(&mut feed).is_empty());
        for reset in [CarLifeEvent::NavigationReset, CarLifeEvent::SourceReset { cache_cleared: None }] {
            let mut feed = Feed::default();
            feed.receive(CarLifeEvent::MediaInfo("a".into(), None));
            feed.receive(reset);
            assert!(attach(&mut feed).is_empty());
        }
    }

    #[test]
    fn media_playback_follows_lane_and_reset() {
        let mut feed = Feed::default();
        feed.playback_state(5, 3);
        let mut rx = feed.attach();
        let next = |rx: &mut mpsc::UnboundedReceiver<(CarLifeEvent, FrameOrigin)>| {
            std::iter::from_fn(|| rx.try_recv().ok()).find_map(|(ev, _)| match ev {
                CarLifeEvent::NowPlayingStatus(s) => Some(s), _ => None,
            })
        };
        assert_eq!(next(&mut rx), Some(3));
        feed.playback_state(5, 1);
        feed.playback_state(5, 3);
        feed.playback_state(4, 0);
        assert_eq!(next(&mut rx), Some(1));
        assert_eq!(next(&mut rx), None);
        feed.playback_state(5, 2);
        assert_eq!(next(&mut rx), Some(2));
        feed.receive(CarLifeEvent::AudioStop { tts: false, lane: None });
        assert_eq!(next(&mut rx), Some(0));
    }

    #[test]
    fn retired_media_cannot_pause_resume_or_stop_a_replacement() {
        let mut feed = Feed::default();
        let signal = |lane, playback| CarLifeEvent::MediaTransportState { lane, active: playback == 1, playback };
        feed.receive(signal(7, 1));
        feed.receive(CarLifeEvent::SourceReset { cache_cleared: None });
        feed.receive(signal(7, 1));
        assert_eq!(feed.playback.1, 0);
        feed.receive(signal(8, 1));
        let mut rx = feed.attach();
        while rx.try_recv().is_ok() {}
        for state in [0, 1, 2, 3] { feed.receive(signal(7, state)); }
        feed.receive(CarLifeEvent::AudioInit { lane: Some(7), tts: false, rate: 44100, channels: 2 });
        feed.receive(CarLifeEvent::AudioStop { tts: false, lane: Some(7) });
        assert_eq!(feed.playback, (8, 1));
        assert!(rx.try_recv().is_err());
        feed.receive(signal(9, 3));
        assert!(matches!(rx.try_recv(), Ok((CarLifeEvent::NowPlayingStatus(3), _))));
    }

    #[test]
    fn only_xiaomi_drops_undelivered_songs_on_pause_or_replacement_stream() {
        for xiaomi_carwith in [true, false] {
            for (lane, state) in [(7, 2), (7, 3), (8, 3), (8, 1)] {
                let mut feed = Feed { xiaomi_carwith, ..Feed::default() };
                feed.playback_state(7, 1);
                drop(feed.attach());
                feed.receive(CarLifeEvent::MediaInfo("old".into(), Some(vec![1])));
                feed.playback_state(lane, state);
                feed.playback_state(lane, 1);
                let mut rx = feed.attach();
                let replayed = std::iter::from_fn(|| rx.try_recv().ok())
                    .any(|(event, _)| matches!(event, CarLifeEvent::MediaInfo(..)));
                assert_eq!(replayed, !xiaomi_carwith);
            }
        }
    }

    #[test]
    fn xiaomi_keeps_a_fresh_cmd_before_startup_init_or_after_pause() {
        for paused in [false, true] {
            let mut feed = Feed { xiaomi_carwith: true, ..Feed::default() };
            if paused {
                feed.playback_state(7, 1);
                feed.receive(CarLifeEvent::MediaInfo("old".into(), Some(vec![1])));
                feed.playback_state(7, 2);
            }
            feed.receive(CarLifeEvent::MediaInfo("new".into(), Some(vec![2])));
            if !paused { feed.playback_state(7, 3); }
            feed.playback_state(7, 1);
            let mut rx = feed.attach();
            let songs = std::iter::from_fn(|| rx.try_recv().ok()).filter_map(|(event, _)| match event {
                CarLifeEvent::MediaInfo(name, art) => Some((name, art)), _ => None,
            }).collect::<Vec<_>>();
            assert_eq!(songs, vec![("new".to_owned(), Some(vec![2]))]);
        }
    }

    #[test]
    fn cmd_song_before_replacement_init_survives_late_eof_and_closed_subscriber() {
        for attached in [true, false] {
            let mut feed = Feed::default();
            feed.playback_state(7, 1);
            let mut rx = Some(feed.attach());
            while rx.as_mut().unwrap().try_recv().is_ok() {}
            if !attached { drop(rx.take()); }
            feed.receive(CarLifeEvent::MediaInfo("new".into(), Some(vec![42])));
            feed.playback_state(8, 3);
            feed.receive(CarLifeEvent::AudioStop { tts: false, lane: Some(7) });
            let mut rx = rx.unwrap_or_else(|| feed.attach());
            let mut songs = 0;
            while let Ok((event, _)) = rx.try_recv() {
                match event {
                    CarLifeEvent::MediaInfo(name, art) => {
                        assert_eq!((name, art), ("new".into(), Some(vec![42])));
                        songs += 1;
                    }
                    CarLifeEvent::NowPlayingStatus(0) => panic!("spurious stop"),
                    _ => {}
                }
            }
            assert_eq!(songs, 1);
            let mut next = feed.attach();
            while let Ok((event, _)) = next.try_recv() {
                assert!(!matches!(event, CarLifeEvent::MediaInfo(..)));
            }
        }
    }

    #[test]
    fn undelivered_artwork_expires_or_is_cleared_on_disconnect() {
        for reset in [true, false] {
            let mut feed = Feed::default();
            drop(feed.attach());
            feed.receive(CarLifeEvent::MediaInfo("old".into(), Some(vec![1])));
            if reset { feed.receive(CarLifeEvent::SourceReset { cache_cleared: None }); }
            else { feed.pending_media.as_mut().unwrap().0 -= Duration::from_secs(6); }
            let mut next = feed.attach();
            while let Ok((event, _)) = next.try_recv() {
                assert!(!matches!(event, CarLifeEvent::MediaInfo(..)));
            }
        }
    }

    #[test]
    fn retired_video_cannot_replay_same_size_parameters_while_awaiting_reconnect() {
        let mut feed = Feed::default();
        feed.receive(CarLifeEvent::EncoderResolution { width: 2560, height: 748 });
        feed.receive(video(0x67));
        feed.receive(video(0x65));
        feed.receive(CarLifeEvent::AudioInit { lane: None, tts: false, rate: 48_000, channels: 2 });
        let mut receiver = feed.attach();
        while receiver.try_recv().is_ok() {}

        feed.receive(CarLifeEvent::VideoTransportRetired);
        assert!(matches!(receiver.try_recv(), Ok((CarLifeEvent::VideoTransportRetired, _))));
        feed.replay();
        assert!(matches!(receiver.try_recv(), Ok((CarLifeEvent::VideoReplay, _))));
        assert!(receiver.try_recv().is_err());
        assert_eq!(*feed.media_rate.borrow(), Some(48_000));
    }

    #[test]
    fn only_current_source_media_init_controls_the_negotiation_clock() {
        let mut feed=Feed::default();
        let rate=feed.media_rate.subscribe();
        feed.receive(CarLifeEvent::AudioInit { lane: None, tts: false,rate:44100,channels:2});
        feed.receive(CarLifeEvent::VoiceAudioInit{rate:16000,channels:1,generation:None});
        feed.receive(CarLifeEvent::AudioInit { lane: None, tts: true,rate:24000,channels:1});
        feed.receive(CarLifeEvent::AudioStop{tts:false, lane: None });
        assert_eq!(*rate.borrow(),Some(44100));
        feed.attach();
        assert_eq!(*feed.media_rate.subscribe().borrow(),Some(44100));
        feed.receive(CarLifeEvent::SourceReset{cache_cleared:None});
        assert_eq!(*rate.borrow(),None);
        feed.receive(CarLifeEvent::AudioInit { lane: None, tts: false,rate:48000,channels:2});
        assert_eq!(*rate.borrow(),Some(48000));
    }

    #[test]
    fn route_end_retains_carwith_tts_format_until_audio_stop() {
        let mut feed = Feed::default();
        feed.receive(CarLifeEvent::AudioInit { lane: None, tts: false, rate: 48_000, channels: 2 });
        feed.receive(CarLifeEvent::AudioInit { lane: None, tts: true, rate: 16_000, channels: 1 });
        feed.receive(CarLifeEvent::Navigation(Some(crate::carlife::navigation::NavigationUpdate {
            action: 3, turn: None, distance: None, road: String::new(),
        })));
        assert!(feed.formats[1].is_some());
        feed.receive(CarLifeEvent::AudioStop { tts: true, lane: None });
        assert!(feed.formats[1].is_none());
        assert_eq!(*feed.media_rate.borrow(), Some(48_000));
        assert!(feed.formats[0].is_some());
    }
    #[tokio::test]
    async fn pause_before_prepare_does_not_revive_retired_attempt() {
        let config: EngineConfig = serde_json::from_value(serde_json::json!({
            "device_id":"02:00:00:00:00:01","car_ip":"127.0.0.1","airplay_port":0,
            "width":2880,"height":960,"fps":60,"identity_path":"","carlife_source":true,
            "carwith_cached_canvas":true,"carwith_cached_max_fps":30
        })).unwrap();
        stop(710);
        assert!(prepare(710, &config, None, None).is_err());
        prepare(711, &config, None, None).unwrap();
        let first = attach(711).unwrap();
        let cached = *first.display.borrow();
        assert_eq!(cached.size, (2880, 960));
        assert!(!cached.confirmed);
        assert_eq!(cached.effective_fps(config.carwith_fps()), 30);
        first.display.send_modify(|display| {
            display.max_fps = Some(50);
            display.confirmed = true;
        });
        stop(710);
        prepare(711, &config, None, None).unwrap();
        let next_engine = attach(711).unwrap();
        assert!(Arc::ptr_eq(&first.hub, &next_engine.hub));
        assert!(!Arc::ptr_eq(&first.cadence, &next_engine.cadence));
        let confirmed = *next_engine.display.borrow();
        assert!(confirmed.confirmed);
        assert_eq!(confirmed.effective_fps(config.carwith_fps()), 50);
        stop(711);

        let system_config = EngineConfig { system_carlife_source: true, ..config };
        let hint = crate::carlife::SystemCanvasHint { size: (2880, 960), is_current: Arc::new(|| true) };
        prepare(712, &system_config, Some(hint), None).unwrap();
        let system = attach(712).unwrap();
        let reattached = attach(712).unwrap();
        assert!(!Arc::ptr_eq(&system.cadence, &reattached.cadence));
        let system_hint = *system.display.borrow();
        stop(712);
        assert_eq!(system_hint.size, (0, 0));
        assert!(!system_hint.confirmed);
        assert_eq!(system_hint.effective_fps(system_config.carwith_fps()), 60);
    }

    #[tokio::test(start_paused = true)]
    async fn media_reattach_during_canvas_wait_cannot_replay_old_source_or_restart_timer() {
        for pause in [true, false] {
            let mut feed = Feed::default();
            feed.receive(CarLifeEvent::EncoderResolution { width: 1024, height: 576 });
            for nal in [0x67, 0x68, 0x65] { feed.receive(video(nal)); }
            let (events, mut source) = mpsc::unbounded_channel();
            let stop = Arc::new(DialStop::default());
            let owner_stop = stop.clone();
            let waiting = tokio::spawn(async move {
                crate::carlife::wait_for_canvas_reopen(&events, &owner_stop).await
            });
            let reset = source.recv().await.unwrap();
            // Even a slow consumer must invalidate the old source before the four seconds start.
            tokio::time::advance(Duration::from_secs(5)).await;
            assert!(!waiting.is_finished());
            feed.receive(reset);
            tokio::task::yield_now().await;
            for _ in 0..2 {
                let mut engine = feed.attach();
                assert!(matches!(engine.try_recv(), Ok((CarLifeEvent::SourceReset { .. }, _))));
                assert!(matches!(engine.try_recv(), Ok((CarLifeEvent::VideoReplay, _))));
                assert!(engine.try_recv().is_err(), "reattached engine got a retired resolution, parameter or IDR");
            }
            tokio::time::advance(Duration::from_millis(3999)).await;
            assert!(!waiting.is_finished());
            if pause { stop.cancel(); }
            else { tokio::time::advance(Duration::from_millis(1)).await; }
            assert_eq!(waiting.await.unwrap(), !pause);
        }
    }
    #[test] fn changed_parameter_set_invalidates_old_gop() {
        let mut feed=Feed::default();feed.receive(video(0x67));feed.receive(video(0x65));
        feed.receive(CarLifeEvent::VideoFrame{pts_us:2,data:vec![0,0,0,1,0x67,9]});
        assert!(feed.gop.is_empty());
    }
    #[test] fn screen_replay_keeps_parameters_after_gop_expiry_without_replaying_audio() {
        let mut feed=Feed::default();
        feed.receive(CarLifeEvent::AudioInit { lane: None, tts: true,rate:16000,channels:1});
        feed.receive(video(0x67));feed.receive(video(0x68));feed.receive(video(0x65));
        let mut rx=feed.attach();while rx.try_recv().is_ok() {}
        feed.since=Some(Instant::now()-Duration::from_secs(3));feed.replay();
        assert!(matches!(rx.try_recv(),Ok((CarLifeEvent::VideoReplay, _))));
        for kind in [0x67,0x68] {
            match rx.try_recv().unwrap() {(CarLifeEvent::VideoFrame{data,..}, FrameOrigin::Cached)=>assert_eq!(data[4],kind),other=>panic!("{other:?}")}
        }
        assert!(rx.try_recv().is_err());
        assert!(feed.formats[1].is_some());
    }
    #[test] fn attach_starts_with_configuration_and_current_complete_gop() {
        let mut feed = Feed::default();
        feed.receive(CarLifeEvent::EncoderResolution{width:1920,height:720});
        feed.receive(video(0x67)); feed.receive(video(0x68));
        feed.receive(video(0x65)); feed.receive(video(0x41));
        let mut rx = feed.attach();
        assert!(matches!(rx.try_recv(),Ok((CarLifeEvent::SourceReset { .. }, _))));
        assert!(matches!(rx.try_recv(),Ok((CarLifeEvent::VideoReplay, _))));
        assert!(matches!(rx.try_recv(),Ok((CarLifeEvent::EncoderResolution{width:1920,..}, _))));
        let mut kinds = Vec::new();
        while let Ok((CarLifeEvent::VideoFrame{data,..}, FrameOrigin::Cached)) = rx.try_recv() {kinds.push(data[4]);}
        assert_eq!(kinds,vec![0x67,0x68,0x65,0x41]);
    }

    #[test]
    fn cadence_samples_live_sps_not_encoder_ack_or_cached_parameters() {
        let stats = Arc::new(Mutex::new(SourceCadence::default()));
        let mut feed = Feed { cadence: Some(stats.clone()), ..Feed::default() };
        feed.receive(CarLifeEvent::EncoderResolution { width: 1910, height: 834 });
        let sps = [0x67, 0x42, 0xc0, 0x28, 0xda, 0x01, 0xe0, 0x08, 0x9f, 0x97, 1, 1, 1, 2];
        let sync = || CarLifeEvent::VideoFrame {
            pts_us: 1,
            data: [&[0, 0, 0, 1][..], &sps, &[0, 0, 0, 1, 0x65, 0x80]].concat(),
        };
        feed.receive(sync());
        let _rx = feed.attach();
        stats.lock().bind(Some(10));
        let report = |id| stats.lock().report(Some(id), Instant::now() + Duration::from_secs(10)).unwrap();
        feed.receive(sync());
        feed.receive(video(0x41));
        let first = report(10);
        assert!(first.contains("frames=2 ") && first.contains("sourceSps=1920x1080"), "{first}");
        stats.lock().bind(Some(11));
        feed.receive(video(0x65));
        assert!(report(11).contains("sourceSps=na"));
    }

    #[test]
    fn resolution_change_keeps_first_live_sync_before_the_next_health_tick() {
        let mut feed = Feed::default();
        let stats = Arc::new(Mutex::new(SourceCadence::default()));
        feed.cadence = Some(stats.clone());
        let _rx = feed.attach();
        stats.lock().bind(Some(7));
        feed.receive(CarLifeEvent::EncoderResolution { width: 1920, height: 720 });
        feed.receive(video(0x65));
        feed.receive(CarLifeEvent::EncoderResolution { width: 2736, height: 800 });
        feed.receive(video(0x65));
        let now = Instant::now();
        assert!(stats.lock().report(Some(7), now).is_none());
        feed.receive(video(0x41));
        let report = stats.lock().report(Some(7), now + Duration::from_secs(10)).unwrap();
        assert!(report.contains("frames=2 ") && report.contains("idrs=1 "), "{report}");
        assert!(!report.contains("idrAgeMs=na"));
    }

    #[tokio::test]
    async fn full_replay_then_live_idr_and_delta_keep_the_live_pair() {
        use crate::engine::SourceEvent;
        let mut feed = Feed::default();
        let frame = |pts_us, sync| CarLifeEvent::VideoFrameTagged {
            pts_us, codec: VideoCodec::H264,
            data: if sync { vec![0,0,0,1,0x67,0x42,0,0x1f,0,0,0,1,0x68,1,0,0,0,1,0x65,2] }
                else { vec![0,0,0,1,0x41,3] },
        };
        feed.receive(frame(1, true));
        for n in 2..=29 { feed.receive(frame(n, false)); }
        let mut events = feed.attach();
        assert_eq!(feed.parameters.len() + feed.gop.len(), crate::video_queue::MAX_FRAMES - 1);
        feed.receive(frame(30, true));
        feed.receive(frame(31, false));
        let (tx, mut rx) = crate::video_queue::channel();
        while let Ok((event, origin)) = events.try_recv() {
            let ev = match event {
                CarLifeEvent::VideoReplay => SourceEvent::ReplayVideoSource,
                CarLifeEvent::VideoFrameTagged { pts_us, data, .. } | CarLifeEvent::VideoFrame { pts_us, data } =>
                    SourceEvent::VideoFrameTagged { pts_us, data, codec: VideoCodec::H264, origin, projection_trace: 0, source_at: None },
                _ => continue,
            };
            tx.send(ev).unwrap();
        }
        drop(tx);
        assert!(rx.take_discontinuity().is_none());
        let mut live = vec![];
        while let Some(ev) = rx.recv(Some(7)).await {
            if let SourceEvent::VideoFrameTagged { pts_us, origin: FrameOrigin::Live, .. } = ev {
                live.push(pts_us);
            }
        }
        assert_eq!(live, [30, 31]);
    }

    #[test]
    fn long_replay_waits_for_live_sync_and_counts_only_source_pictures() {
        for codec in [VideoCodec::H264, VideoCodec::Hevc] {
            let (config, sync, delta) = match codec {
                VideoCodec::H264 => (vec![0x67, 0x68], 0x65, 0x41),
                VideoCodec::Hevc => (vec![64, 66, 68], 38, 2),
            };
            let frame = |kind| CarLifeEvent::VideoFrameTagged {
                pts_us: 1, data: vec![0, 0, 0, 1, kind, 1, 8], codec,
            };
            let mut feed = Feed::default();
            for kind in &config { feed.receive(frame(*kind)); }
            feed.receive(frame(sync));
            for _ in 0..crate::video_queue::MAX_FRAMES - config.len() - 1 {
                feed.receive(frame(delta));
            }
            let stats = Arc::new(Mutex::new(SourceCadence::default()));
            feed.cadence = Some(stats.clone());
            stats.lock().bind(Some(1));
            let mut rx = feed.attach();
            let cached: Vec<_> = std::iter::from_fn(|| rx.try_recv().ok()).filter_map(|e| match e {
                (CarLifeEvent::VideoFrame {data, ..} | CarLifeEvent::VideoFrameTagged {data, ..}, FrameOrigin::Cached) => Some(data[4]),
                _ => None,
            }).collect();
            assert_eq!(cached, [config, vec![sync]].concat());
            feed.receive(frame(delta));
            feed.receive(CarLifeEvent::Handshake);
            assert!(matches!(rx.try_recv(), Ok((CarLifeEvent::Handshake, FrameOrigin::Live))));
            assert!(rx.try_recv().is_err());
            feed.receive(frame(sync));
            feed.receive(frame(delta));
            for kind in [sync, delta] {
                assert!(matches!(rx.try_recv(), Ok((CarLifeEvent::VideoFrameTagged {data, ..}, FrameOrigin::Live)) if data[4] == kind));
            }
            let report = stats.lock().report(Some(1), Instant::now() + Duration::from_secs(10)).unwrap();
            assert!(report.contains("frames=3") && report.contains("idrs=1"));
        }
    }

    #[test]
    fn reattaching_replays_guidance_only_until_cancel_or_source_reset() {
        use crate::carlife::navigation::NavigationUpdate;
        let mut feed = Feed::default();
        let update = NavigationUpdate { action: 2, turn: Some(7), distance: Some(35), road: String::new() };
        let restored = |feed: &mut Feed| {
            let mut rx = feed.attach();
            assert!(matches!(rx.try_recv(), Ok((CarLifeEvent::SourceReset { .. }, FrameOrigin::Live))));
            std::iter::from_fn(|| rx.try_recv().ok()).find_map(|(event, origin)| match (event, origin) {
                (CarLifeEvent::NavigationReplay(replay), FrameOrigin::Cached) => replay.with_current(|cue, _| cue.clone()),
                _ => None,
            })
        };
        feed.receive(CarLifeEvent::Navigation(Some(update.clone())));
        assert_eq!(restored(&mut feed), Some(update.clone()));
        feed.receive(CarLifeEvent::Navigation(None));
        assert_eq!(restored(&mut feed), Some(update.clone()));
        feed.receive(CarLifeEvent::Navigation(Some(NavigationUpdate { action: 3, ..update.clone() })));
        assert_eq!(restored(&mut feed), None);
        feed.receive(CarLifeEvent::Navigation(Some(update.clone())));
        feed.receive(CarLifeEvent::NavigationReset);
        assert_eq!(restored(&mut feed), None);
        feed.receive(CarLifeEvent::Navigation(Some(update)));
        feed.receive(CarLifeEvent::SourceReset { cache_cleared: None });
        assert_eq!(restored(&mut feed), None);
    }

    #[tokio::test]
    async fn screen_replay_writes_cached_avc_idr_without_a_new_source_frame() {
        verify_first_idr(FrameOrigin::Cached).await;
    }

    #[test]
    fn queued_navigation_replay_cannot_outlive_its_attach_cancel_or_reset() {
        use crate::carlife::navigation::NavigationUpdate;
        let mut feed = Feed::default();
        let update = NavigationUpdate { action: 2, turn: Some(7), distance: Some(35), road: String::new() };
        let capture = |feed: &mut Feed| {
            let mut rx = feed.attach();
            std::iter::from_fn(|| rx.try_recv().ok()).find_map(|(event, _)| match event {
                CarLifeEvent::NavigationReplay(replay) => Some(replay),
                _ => None,
            }).unwrap()
        };
        feed.receive(CarLifeEvent::Navigation(Some(update.clone())));
        let old_attach = capture(&mut feed);
        let current = capture(&mut feed);
        assert_eq!(old_attach.with_current(|cue, _| cue.clone()), None);
        assert_eq!(current.with_current(|cue, _| cue.clone()), Some(update.clone()));
        feed.receive(CarLifeEvent::Navigation(Some(NavigationUpdate { action: 3, ..update.clone() })));
        assert_eq!(current.with_current(|cue, _| cue.clone()), None);
        feed.receive(CarLifeEvent::Navigation(Some(update)));
        let before_reset = capture(&mut feed);
        feed.receive(CarLifeEvent::SourceReset { cache_cleared: None });
        assert_eq!(before_reset.with_current(|cue, _| cue.clone()), None);
    }

    #[tokio::test]
    async fn screen_replay_with_only_parameters_writes_a_live_idr() {
        verify_first_idr(FrameOrigin::Live).await;
    }

    async fn verify_first_idr(expected: FrameOrigin) {
        android_logger::init_once(android_logger::Config::default()
            .with_max_level(log::LevelFilter::Info).with_tag("HyperCar-IDR-test"));
        use crate::screen::{build_avcc, ScreenCipher, ScreenSender};
        use tokio::{io::AsyncReadExt, net::{TcpListener, TcpStream}};

        let mut feed = Feed::default();
        let mut events = feed.attach();
        let sps = [0x67, 0x42, 0, 0x1f];
        let pps = [0x68, 1];
        // Match the size and NAL layout of the 18:11 access unit without retaining its image.
        let mut idr = vec![0x55; 14_686 - 3 * 4 - sps.len() - pps.len()];
        idr[0] = 0x65;
        let mut au = Vec::new();
        for nal in [&sps[..], &pps, idr.as_slice()] {
            au.extend_from_slice(&[0, 0, 0, 1]);
            au.extend_from_slice(nal);
        }
        let pts = if expected == FrameOrigin::Cached { 1000 } else { 2000 };
        let initial = if expected == FrameOrigin::Cached { au.clone() } else { au[..8].to_vec() };
        feed.receive(CarLifeEvent::VideoFrame { pts_us: pts, data: initial });
        if expected == FrameOrigin::Cached {
            // A single replay burst used to discard both config and IDR at frame 33.
            for _ in 0..45 { feed.receive(video(0x41)); }
        }
        // The live copy arrived before screen installation and was consumed.
        while events.try_recv().is_ok() {}
        tokio::time::sleep(Duration::from_millis(125)).await;

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let key = [7; 32];
        let sender = ScreenSender::new(client.into_split().1, ScreenCipher::ChaCha(key), 2736, 800, false);
        let (commands, installs) = mpsc::channel(1);
        let (source, video) = crate::video_queue::channel();
        let stop = Arc::new(Notify::new());
        let pump = tokio::spawn(crate::engine::video_pump(
            stop.clone(), Default::default(), true,
            Arc::new(Mutex::new(crate::pipeline::Pipeline::new())), installs, video, None, 30, None, None,
        ));
        let ready = Instant::now();
        tokio::time::timeout(Duration::from_secs(1), async {
            let modes = crate::modes::Modes::initial();
            let (reply, accepted) = tokio::sync::oneshot::channel();
            commands.send(crate::screen_session::ScreenCommand::InstallIfOwned {
                sender, revision: modes.screen_grant_generation(), modes: Arc::new(Mutex::new(modes)), reply,
            }).await.unwrap();
            assert!(accepted.await.unwrap().is_ok());
            feed.replay();
            if expected == FrameOrigin::Live {
                feed.receive(CarLifeEvent::VideoFrame { pts_us: pts, data: au });
            }
            while let Ok((event, origin)) = events.try_recv() {
                let delivered = match event {
                    CarLifeEvent::VideoReplay => crate::engine::SourceEvent::ReplayVideoSource,
                    CarLifeEvent::VideoFrame { pts_us, data } => {
                        if crate::screen::annexb_nals(&data).iter().any(|n| n[0] & 31 == 5) {
                            assert_eq!(origin, expected);
                        }
                        crate::engine::SourceEvent::VideoFrameTagged { pts_us, data, origin, codec: VideoCodec::H264, projection_trace: 0, source_at: None }
                    }
                    other => panic!("unexpected replay event {other:?}"),
                };
                source.send(delivered).unwrap();
            }
            for opcode in [1, 0] {
                let mut header = [0; 128];
                peer.read_exact(&mut header).await.unwrap();
                assert_eq!(header[4], opcode);
                let len = u32::from_le_bytes(header[..4].try_into().unwrap()) as usize;
                let mut body = vec![0; len];
                peer.read_exact(&mut body).await.unwrap();
                if opcode == 1 {
                    assert_eq!(body, build_avcc(&sps, &pps));
                } else {
                    let plain = crate::crypto::chacha_open(&key, &crate::crypto::nonce64(0), &body, &header).unwrap();
                    assert_eq!(plain[..4], (idr.len() as u32).to_be_bytes());
                    assert_eq!(plain[4..], idr[..]);
                }
            }
        }).await.expect("peer did not receive cached configuration and IDR");
        println!("verified {} IDR, screen ready to loopback read: {} us", expected.as_str(), ready.elapsed().as_micros());
        stop.notify_one();
        pump.await.unwrap();
    }
    #[test] fn reset_and_overflow_never_replay_delta_without_idr() {
        let mut feed = Feed::default(); feed.receive(video(0x65));
        for _ in 0..300 {feed.receive(video(0x41));}
        assert!(feed.gop.is_empty());
        feed.receive(video(0x65)); feed.receive(CarLifeEvent::SourceReset { cache_cleared: None });
        feed.receive(video(0x41)); assert!(feed.gop.is_empty());
        assert!(feed.parameters.is_empty());
    }
    #[test] fn reconnect_reuses_live_source_and_discards_historical_pcm() {
        let mut feed = Feed::default();
        feed.receive(CarLifeEvent::AudioInit { lane: None, tts: false,rate:48000,channels:2});
        feed.receive(CarLifeEvent::AudioData{received_at:std::time::Instant::now(),tts:false,rate:48000,channels:2,data:vec![1;4096],media_lane:None});
        feed.receive(video(0x65));
        let first = feed.attach(); drop(first);
        feed.receive(video(0x41));
        let mut second = feed.attach(); let mut frames=0;
        while let Ok((event,_)) = second.try_recv() {
            assert!(!matches!(event,CarLifeEvent::AudioData{..}));
            if matches!(event,CarLifeEvent::VideoFrame{..}) {frames+=1;}
        }
        assert_eq!(frames,2);
        feed.receive(video(0x41)); assert!(second.try_recv().is_ok());
    }
    #[test] fn new_idr_replaces_previous_gop_and_bytes_are_bounded() {
        let mut feed = Feed::default();
        feed.receive(video(0x65)); feed.receive(video(0x41)); feed.receive(video(0x65));
        assert_eq!(feed.gop.len(),1);
        feed.receive(CarLifeEvent::VideoFrame{pts_us:2,data:vec![0;MAX_GOP_BYTES+1]});
        assert!(feed.gop.is_empty());
        assert_eq!(feed.bytes,0);
    }
}
