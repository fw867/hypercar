//! Source-scoped CarWith hardware scaling and encoding. Transport stays in ScreenSender.
use crate::carlife::CarWithSourceBudget;
use crate::video_format::{FrameOrigin, VideoCodec};
use crate::display_layout::{OutbackProjection, Rect};
use std::collections::VecDeque;
use std::io;

const LEGACY_CONSTRAINED_FPS: u32 = 30;
const CADENCE_RECOVERY_WINDOWS: usize = 3;

pub struct Unit {
    pub pts: u64,
    pub data: Vec<u8>,
    pub codec: VideoCodec,
    pub origin: FrameOrigin,
    pub transcoded: bool,
}
pub trait Codec: Send {
    fn queue(&mut self, data:&[u8], pts:u64)->io::Result<()>;
    fn drain(&mut self)->io::Result<Vec<Unit>>;
    fn lacks_hardware_codec(&self) -> bool { false }
}
type Factory = Box<dyn FnMut(VideoCodec, VideoCodec, (u32,u32), (u32,u32), u32, &[u8], Option<Rect>) -> io::Result<Box<dyn Codec>> + Send>;

#[derive(Default)]
struct SourceCadence {
    window: Option<CadenceWindow>,
    sparse_run: Option<(u64, u8)>,
    consecutive_over_limit: u8,
    consecutive_within_limit: usize,
    transport_excess: i64,
    recent_transport_excess: [i64; CADENCE_RECOVERY_WINDOWS],
    confirmed_above: Option<u32>,
}

enum CadenceChange {
    Above(f64),
    Within,
}

#[derive(PartialEq, Eq)]
enum HevcFallback {
    Unavailable,
    AfterAvcStartupFailure,
    Selected,
}

struct CadenceWindow {
    first_us: u64,
    last_us: u64,
    intervals: u32,
}

impl SourceCadence {
    fn clear_window(&mut self) {
        self.window = None;
        self.sparse_run = None;
        self.consecutive_over_limit = 0;
        self.consecutive_within_limit = 0;
        self.transport_excess = 0;
        self.recent_transport_excess.fill(0);
    }

    fn exceeds(&self, limit: u32) -> bool {
        self.confirmed_above.is_some_and(|fps| fps >= limit)
    }

    fn observe(&mut self, received_us: u64, limit: u32, group_transport_batches: bool) -> Option<CadenceChange> {
        const WINDOW_US: u64 = 500_000;
        const JITTER_US: u64 = 5_000;
        const BATCH_GAP_US: u64 = 2_000;
        const MAX_BATCH_EXTENSION_US: u64 = 50_000;
        const TRANSPORT_JITTER_US: i64 = 35_000;
        const OVER_LIMIT_WINDOWS: u8 = 2;
        if received_us == 0 { return None; }

        let next_window = CadenceWindow { first_us: received_us, last_us: received_us, intervals: 0 };
        let mut inside_batch = false;
        if let Some(last_us) = self.window.as_ref().map(|window| window.last_us) {
            let fps = u64::from(limit.max(1));
            let min_frame_gap_us = 1_000_000 / fps;
            let max_regular_gap_us = 250_000.max(2_000_000 / fps);
            let max_sparse_gap_us = 2_000_000.max(2 * max_regular_gap_us);
            let gap = received_us.checked_sub(last_us);
            inside_batch = group_transport_batches && gap.is_some_and(|us| us <= BATCH_GAP_US);
            match gap {
                Some(gap_us) if gap_us <= max_sparse_gap_us && self.exceeds(limit) => {
                    // Recovery can span the regular window's continuity cutoff
                    // as long as each interval fits the receiver frame rate.
                    // Round down to allow quantized microsecond timestamps at the cap.
                    if gap_us >= min_frame_gap_us {
                        let (first_us, intervals) = self.sparse_run.get_or_insert((last_us, 0));
                        *intervals += 1;
                        if usize::from(*intervals) >= CADENCE_RECOVERY_WINDOWS &&
                            received_us - *first_us >= WINDOW_US * CADENCE_RECOVERY_WINDOWS as u64 {
                            return self.recover();
                        }
                    } else {
                        self.sparse_run = None;
                    }
                    if gap_us > max_regular_gap_us {
                        self.window = Some(next_window);
                        self.consecutive_over_limit = 0;
                        self.consecutive_within_limit = 0;
                        self.transport_excess = 0;
                        self.recent_transport_excess.fill(0);
                        return None;
                    }
                }
                Some(gap_us) if gap_us <= max_regular_gap_us => {},
                // A stall or a clock discontinuity cannot join independent bursts.
                _ => self.clear_window(),
            }
        }
        let Some(window) = self.window.as_mut() else {
            self.window = Some(next_window);
            return None;
        };
        window.last_us = received_us;
        window.intervals = window.intervals.saturating_add(1);
        let elapsed_us = received_us - window.first_us;
        if elapsed_us < WINDOW_US { return None; }
        // TCP ingress can cluster pictures. Count them all, and normally end a
        // window at the next batch's start so one burst cannot inflate two windows.
        // A continuously fast source still has to produce a measurement.
        if inside_batch && elapsed_us < WINDOW_US + MAX_BATCH_EXTENSION_US { return None; }
        let scaled_intervals = u64::from(window.intervals) * 1_000_000;
        self.window = Some(next_window);
        let within_limit = scaled_intervals <= u64::from(limit) * (elapsed_us + JITTER_US);
        if group_transport_batches {
            let excess = scaled_intervals as i64 - i64::from(limit) * elapsed_us as i64;
            let jitter = i64::from(limit) * TRANSPORT_JITTER_US;
            if self.exceeds(limit) {
                // Averaging adjacent windows cancels compression and expansion
                // as a TCP queue drains and fills again.
                self.recent_transport_excess.rotate_left(1);
                self.recent_transport_excess[CADENCE_RECOVERY_WINDOWS - 1] = excess;
                self.consecutive_within_limit = (self.consecutive_within_limit + 1).min(CADENCE_RECOVERY_WINDOWS);
                if self.consecutive_within_limit == CADENCE_RECOVERY_WINDOWS &&
                    self.recent_transport_excess.iter().sum::<i64>() <= jitter {
                    return self.recover();
                }
                return None;
            }
            if within_limit {
                self.transport_excess = 0;
                return None;
            }
            // Cap the contribution of each window so one large read burst plus
            // ordinary jitter cannot look like sustained over-rate delivery.
            self.transport_excess += excess.min(jitter);
            if self.transport_excess < 2 * jitter { return None; }
        } else {
            if within_limit {
                self.consecutive_over_limit = 0;
                if self.exceeds(limit) {
                    self.consecutive_within_limit += 1;
                    if self.consecutive_within_limit >= CADENCE_RECOVERY_WINDOWS {
                        return self.recover();
                    }
                }
                return None;
            }
            self.consecutive_within_limit = 0;
            if self.exceeds(limit) { return None; }
            self.consecutive_over_limit += 1;
            if self.consecutive_over_limit < OVER_LIMIT_WINDOWS { return None; }
        }
        self.confirmed_above = Some(limit);
        self.clear_window();
        Some(CadenceChange::Above(scaled_intervals as f64 / elapsed_us as f64))
    }

    fn recover(&mut self) -> Option<CadenceChange> {
        self.confirmed_above = None;
        self.clear_window();
        Some(CadenceChange::Within)
    }
}

pub struct Router {
    pub(crate) source_max_edge: Option<u32>,
    source_budget: Option<CarWithSourceBudget>,
    lacks_hardware_codec: bool,
    outback_projection: Option<OutbackProjection>,
    outback_content: Option<Rect>,
    fit_oversize_display: bool,
    requested_fps: u32,
    display_max_fps: Option<u32>,
    source_fps: Option<u32>,
    source_cadence: SourceCadence,
    enabled:bool, factory:Factory, active:Option<Box<dyn Codec>>, failed:bool,
    hevc_fallback: HevcFallback,
    rate_recovery_at: Option<tokio::time::Instant>,
    output_size: Option<(u32,u32)>, target: Option<(u32,u32)>, input_codec: Option<VideoCodec>, vps: Vec<u8>,
    sps:Vec<u8>,pps:Vec<u8>,waiting:bool, submitted:u64,produced:u64,
    // The hardware codec drains asynchronously, may skip pictures, and preserves PTS via EGL.
    // Keep this diagnostic history bounded even if the encoder stops producing output.
    origins: VecDeque<(u64, FrameOrigin)>,
    progress:std::time::Instant,
    last_input:std::time::Instant,
}
impl Router {
    pub fn new(enabled: bool, fps: u32, factory: Factory) -> Self {
        Self {
            enabled, factory, requested_fps: fps, waiting: true,
            source_max_edge: None, source_budget: None, source_fps: None,
            source_cadence: SourceCadence::default(), display_max_fps: None,
            outback_projection: None, outback_content: None, fit_oversize_display: false,
            input_codec: None, output_size: None, target: None,
            vps: Vec::new(), sps: Vec::new(), pps: Vec::new(), origins: VecDeque::new(),
            active: None, failed: false, lacks_hardware_codec: false,
            hevc_fallback: HevcFallback::Unavailable, rate_recovery_at: None,
            submitted: 0, produced: 0,
            progress: std::time::Instant::now(), last_input: std::time::Instant::now(),
        }
    }
    pub fn for_carwith_profile(profile: Option<&str>, fps: u32, factory: Factory) -> Self {
        let mut router = Self::new(profile.is_some(), fps, factory);
        // CarWith's source is capped at 2560; any receiver may expose a larger display.
        // Encode at the receiver size while keeping the actual source as the touch canvas.
        router.fit_oversize_display = profile.is_some();
        router
    }
    pub fn reset(&mut self) {
        self.reset_route();
        self.input_codec = None;
        self.vps.clear();
        self.sps.clear();
        self.pps.clear();
    }
    fn reset_route(&mut self) {
        self.pause();
        self.lacks_hardware_codec = false;
        self.source_cadence.clear_window();
        self.failed = false;
        self.hevc_fallback = HevcFallback::Unavailable;
        self.rate_recovery_at = None;
    }
    pub fn reset_source(&mut self) {
        self.source_fps = None;
        self.source_cadence = SourceCadence::default();
        self.reset();
    }

    pub fn set_target(&mut self, target: Option<(u32,u32)>, max_fps: Option<u32>) {
        if self.target != target || self.display_max_fps != max_fps {
            self.reset();
            self.target = target;
            self.display_max_fps = max_fps;
        } else {
            self.source_cadence.clear_window();
            self.pause();
            self.rate_recovery_at = None;
        }
    }

    pub fn set_source_fps(&mut self, fps: Option<u32>) {
        let was_over = self.needs_rate_conversion();
        self.source_fps = fps;
        if self.needs_rate_conversion() != was_over { self.reset(); }
    }

    pub(crate) fn set_source_budget(&mut self, budget: Option<CarWithSourceBudget>) -> bool {
        if self.source_budget == budget { return false; }
        let was_routing = !self.waiting;
        self.source_budget = budget;
        self.reset_route();
        was_routing
    }

    pub(crate) fn is_source_limited(&self) -> bool {
        self.source_budget.map_or(self.source_max_edge.is_some(), |budget| budget.limited)
    }

    pub(crate) fn set_outback_projection(&mut self, projection: Option<OutbackProjection>) -> bool {
        if self.outback_projection == projection { return false; }
        self.outback_projection = projection;
        self.reset();
        true
    }

    pub(crate) fn outback_content(&self) -> Option<(OutbackProjection, Rect)> {
        self.outback_projection.zip(self.outback_content)
    }

    fn target_fps(&self) -> u32 {
        let receiver_fps = self.requested_fps.min(self.display_max_fps.unwrap_or(self.requested_fps));
        let source_budget_fps = self.source_budget.map(|budget| budget.fps)
            .or(self.source_max_edge.map(|_| LEGACY_CONSTRAINED_FPS));
        receiver_fps.min(source_budget_fps.unwrap_or(receiver_fps))
    }
    fn has_rate_ceiling(&self) -> bool {
        self.display_max_fps.is_some() || self.is_source_limited()
    }
    fn needs_rate_conversion(&self) -> bool {
        let target_fps = self.target_fps();
        // A phone-only budget was already sent in INIT. An omitted ACK rate
        // does not override it unless live input proves a sustained excess.
        self.has_rate_ceiling() && (self.source_fps.map_or(self.display_max_fps.is_some(), |source| source > target_fps) ||
            self.source_cadence.exceeds(target_fps))
    }
    fn output_canvas(&self, source: (u32,u32)) -> (u32,u32) {
        if let Some(projection) = self.outback_projection { return projection.canvas; }
        if let Some(budget) = self.source_budget.filter(|budget| budget.limited) {
            // Reuse the tested size when the source falls back to a different aspect.
            return self.target.filter(|&target| needs_stretch(source, target) &&
                !needs_stretch(budget.size, target)).map_or(source, |_| budget.size);
        }
        if let Some(edge) = self.source_max_edge.filter(|_| self.source_budget.is_none()) {
            // Keep an encoder-acknowledged source canvas if its aspect ratio fits the car.
            return self.target.filter(|&target| needs_stretch(source, target))
                .map(|(width, height)| crate::carlife::fit_video_canvas(width, height, edge))
                .unwrap_or(source);
        }
        self.target.filter(|&(w,h)| needs_stretch(source, (w,h)) ||
            (self.fit_oversize_display && w.max(h) > 2560)).unwrap_or(source)
    }
    pub fn output_size(&self) -> Option<(u32,u32)> { self.output_size }
    fn configuration(&self) -> Vec<u8> {
        let mut data = Vec::new();
        for set in [&self.vps, &self.sps, &self.pps].into_iter().filter(|s| !s.is_empty()) {
            data.extend([0,0,0,1]);
            data.extend(set);
        }
        data
    }
    pub fn pause(&mut self) {self.active=None;self.output_size=None;self.outback_content=None;self.waiting=true;self.submitted=0;self.produced=0;}
    pub fn discard_backlog(&mut self) {
        self.pause();
        self.source_cadence.clear_window();
        self.vps.clear();
        self.sps.clear();
        self.pps.clear();
        self.origins.clear();
    }
    fn fail(&mut self, error: impl std::fmt::Display) -> bool {
        if self.active.is_some() && self.produced == 0 && self.hevc_fallback == HevcFallback::AfterAvcStartupFailure {
            // MediaCodec initialization runs off-thread. Dropping the old codec
            // also drops the input reference chain, so wait for a new source IDR.
            self.hevc_fallback = HevcFallback::Selected;
            self.pause();
            crate::emit_log(&format!("CARWITH-TRANSCODE: AVC startup failed: {error}; request source IDR for negotiated HEVC"));
            crate::emit_force_keyframe();
            return true;
        }
        self.lacks_hardware_codec = self.active.as_ref().is_some_and(|codec| codec.lacks_hardware_codec());
        self.pause();
        self.failed = true;
        let fallback = if self.needs_rate_conversion() {
            self.rate_recovery_at = Some(tokio::time::Instant::now() + std::time::Duration::from_secs(3));
            "source frame rate unconfirmed or exceeds maxFPS; withholding video"
        }
            else { "source passthrough fallback latched" };
        crate::emit_log(&format!("CARWITH-TRANSCODE: {fallback}: {error}; request source IDR"));
        crate::emit_force_keyframe();
        false
    }

    pub(crate) fn hardware_capacity_blocks_video(&self) -> bool {
        self.is_source_limited() && self.failed && self.lacks_hardware_codec && self.needs_rate_conversion() &&
            (self.source_fps.is_some() || self.source_cadence.exceeds(self.target_fps()))
    }
    pub(crate) fn take_rate_recovery(&mut self) -> Option<u32> {
        if !self.needs_rate_conversion() {
            self.rate_recovery_at = None;
        }
        if self.rate_recovery_at.is_some_and(|deadline| tokio::time::Instant::now() >= deadline) {
            self.rate_recovery_at = None;
            return Some(self.target_fps());
        }
        None
    }
    pub fn poll(&mut self)->Vec<Unit> {
        let Some(codec)=self.active.as_mut() else {return vec![];};
        match codec.drain() {
            Ok(mut out)=>{
                for unit in &mut out {
                    unit.transcoded = true;
                    let mut origins = self.origins.iter().filter(|(pts, _)| *pts == unit.pts).map(|(_, origin)| *origin);
                    unit.origin = match origins.next() {
                        Some(first) if origins.all(|other| other == first) => first,
                        _ => FrameOrigin::Unknown,
                    };
                }
                if !out.is_empty() {self.produced+=out.len() as u64;self.progress=std::time::Instant::now();}
                // GPU pacing may intentionally omit decoded pictures. Silence after successful
                // output is not a stall; initialization and actively arriving input remain watched.
                let deadline = std::time::Duration::from_secs(if self.produced == 0 { 8 } else { 2 });
                if self.submitted>self.produced && (self.produced==0 || self.last_input.elapsed()<std::time::Duration::from_millis(500)) && self.progress.elapsed()>deadline {self.fail(format!("no hardware output for {} seconds", deadline.as_secs()));return vec![];}out}
            Err(e)=>{self.fail(e);vec![]}
        }
    }

    pub(crate) fn input_for_screen(&mut self, hevc_allowed: bool, pts: u64, data: Vec<u8>,
        codec: VideoCodec, origin: FrameOrigin) -> (Vec<Unit>, bool) {
        let was_passthrough = self.active.is_none() && !self.needs_rate_conversion();
        let units = self.input(hevc_allowed, pts, data, codec, origin);
        // An already running resize or codec conversion already applies the paced output clock.
        let resync_screen = was_passthrough && self.needs_rate_conversion();
        (units, resync_screen)
    }

    pub fn input(&mut self, hevc_allowed:bool, pts:u64,data:Vec<u8>,codec:VideoCodec,origin:FrameOrigin)->Vec<Unit> {
        // Encrypted CarWith assigns this monotonic timestamp at socket ingress.
        // Falling back to pump time is appropriate only for the output PTS.
        let received_us = pts;
        let pts = if pts == 0 { crate::timing::monotonic_nanos() / 1_000 } else { pts };
        // Keep an unsupported HEVC source tagged for ScreenSender's explicit session rejection.
        if !self.enabled || (self.outback_projection.is_none() && !hevc_allowed &&
            (codec == VideoCodec::Hevc || (self.target.is_none() && self.display_max_fps.is_none()))) {
            if self.input_codec.is_some() { self.reset(); }
            return vec![Unit { pts, data, codec, origin, transcoded: false }];
        }
        if self.input_codec != Some(codec) {
            self.reset();
            self.input_codec = Some(codec);
        }
        let mut changed = false;
        let mut idr = false;
        let mut picture = false;
        let mut has_sps = false;
        let mut has_pps = false;
        let mut has_vps = codec == VideoCodec::H264;
        for nal in crate::screen::annexb_nals(&data) {
            let (slot, seen) = match codec {
                VideoCodec::H264 => match nal.first().map(|v| v & 31) {
                    Some(7) => (&mut self.sps, &mut has_sps),
                    Some(8) => (&mut self.pps, &mut has_pps),
                    kind => { picture |= matches!(kind, Some(1..=5)); idr |= kind == Some(5); continue; }
                },
                VideoCodec::Hevc => match crate::hevc::nal_type(nal) {
                    Some(32) => (&mut self.vps, &mut has_vps),
                    Some(33) => (&mut self.sps, &mut has_sps),
                    Some(34) => (&mut self.pps, &mut has_pps),
                    kind => { picture |= matches!(kind, Some(0..=31)); idr |= matches!(kind, Some(16..=21)); continue; }
                },
            };
            *seen = true;
            if slot.as_slice() != nal { *slot = nal.to_vec(); changed = true; }
        }
        let target_fps = self.target_fps();
        if self.has_rate_ceiling() && origin == FrameOrigin::Live && picture {
            let was_paced = self.needs_rate_conversion();
            match self.source_cadence.observe(received_us, target_fps, self.is_source_limited()) {
                Some(CadenceChange::Above(observed_fps)) => {
                    crate::emit_log(&format!("CARWITH-TRANSCODE: observed_live_fps={observed_fps:.1} encoder_ack_fps={:?} target_fps={target_fps} force_pacing=true", self.source_fps));
                    if !was_paced && self.active.is_none() {
                        // A fresh over-limit period may reopen hardware once, after a
                        // synchronized passthrough frame actually ended the last failure.
                        if !self.waiting {
                            self.failed = false;
                            self.lacks_hardware_codec = false;
                            self.rate_recovery_at = None;
                        }
                        self.pause();
                    }
                }
                Some(CadenceChange::Within) if !self.needs_rate_conversion() && self.waiting && !idr => {
                    // Withheld access units broke the reference chain. Ask for fresh sync
                    // even if the failed codec is still latched for this configuration.
                    crate::emit_force_keyframe();
                }
                _ => {}
            }
        }
        if changed { self.pause(); }
        let mut configured = Vec::new();
        if self.waiting {
            if !idr || self.sps.is_empty() || self.pps.is_empty() ||
                (codec == VideoCodec::Hevc && self.vps.is_empty()) { return vec![]; }
            configured = self.configuration();
            if !self.failed {
                let source = match codec {
                    VideoCodec::Hevc => crate::hevc::build_config(&self.vps,&self.sps,&self.pps).map(|(_,size)|size),
                    VideoCodec::H264 => crate::h264::sps_dimensions(&self.sps),
                };
                if let Some(source) = source {
                    let target = self.output_canvas(source);
                    let keep_avc = self.is_source_limited() && self.outback_projection.is_none() &&
                        codec == VideoCodec::H264;
                    let mut output = if hevc_allowed && !keep_avc { VideoCodec::Hevc } else { VideoCodec::H264 };
                    let content = self.outback_projection.map(|projection| projection.content(source));
                    let inset = content.is_some_and(|rect| rect.x != 0 || rect.y != 0 || (rect.w as u32, rect.h as u32) != target);
                    if codec != output || source != target || inset || self.needs_rate_conversion() {
                        if keep_avc && hevc_allowed {
                            if self.hevc_fallback == HevcFallback::Selected { output = VideoCodec::Hevc; }
                            else { self.hevc_fallback = HevcFallback::AfterAvcStartupFailure; }
                        } else {
                            self.hevc_fallback = HevcFallback::Unavailable;
                        }
                        let opened = match (self.factory)(codec, output, source, target, target_fps, &configured, content) {
                            Err(error) if self.hevc_fallback == HevcFallback::AfterAvcStartupFailure => {
                                // No packets reached the failed factory, so reuse this IDR.
                                crate::emit_log(&format!("CARWITH-TRANSCODE: AVC open failed: {error}; try negotiated HEVC"));
                                self.hevc_fallback = HevcFallback::Selected;
                                output = VideoCodec::Hevc;
                                (self.factory)(codec, output, source, target, target_fps, &configured, content)
                            }
                            result => result,
                        };
                        match opened {
                            Ok(c) => {
                                self.origins.clear(); self.active=Some(c); self.output_size=Some(target); self.submitted=0; self.produced=0;
                                self.outback_content = content;
                                self.progress=std::time::Instant::now();
                                self.lacks_hardware_codec = false;
                                self.rate_recovery_at = None;
                                crate::emit_log(&format!("CARWITH-TRANSCODE: {} {}x{} -> {} {}x{} initializing target_fps={target_fps}",codec.as_str(),source.0,source.1,output.as_str(),target.0,target.1));
                            },
                            Err(e) => { self.fail(e); }
                        }
                    } else {
                        self.outback_content = content;
                        crate::emit_log(&format!("CARWITH-TRANSCODE: {} {}x{} passthrough receiver={:?} aspect difference within 3%", codec.as_str(), source.0, source.1, self.target));
                    }
                } else { self.fail("invalid source SPS dimensions"); }
            }
        }
        if self.outback_projection.is_some() && self.outback_content.is_none() { return vec![]; }
        if let Some(c)=self.active.as_mut() {
            // Codec-specific data was supplied at decoder configuration time.
            match c.queue(&data,pts) {Ok(())=>{
                if self.origins.len() == 256 { self.origins.pop_front(); }
                self.origins.push_back((pts, origin));
                // Idle pages may resume after arbitrarily long silence. Give the asynchronous
                // codec a fresh output deadline instead of treating the old idle time as a stall.
                if self.produced>0 && self.last_input.elapsed()>=std::time::Duration::from_millis(500) {self.progress=std::time::Instant::now();}
                self.waiting=false;self.submitted+=1;self.last_input=std::time::Instant::now();return self.poll();
            },Err(e)=>{
                if self.fail(e) || self.outback_projection.is_some() { return vec![]; }
            }}
        }
        // Dropping arbitrary P pictures would corrupt references. If the phone
        // exceeds the effective limit or omits its rate for a capped display, only paced output is valid.
        if self.needs_rate_conversion() { return vec![]; }
        if self.waiting {
            if !idr {return vec![];}
            self.waiting=false;
            if has_vps && has_sps && has_pps { return vec![Unit{pts,data,codec,origin,transcoded:false}]; }
            if configured.is_empty() { configured = self.configuration(); }
            configured.extend(data);
            return vec![Unit{pts,data:configured,codec,origin,transcoded:false}];
        }
        vec![Unit{pts,data,codec,origin,transcoded:false}]
    }
}

// Compare receiver and source aspect ratios relative to the source (the touch canvas).
pub(crate) fn needs_stretch((sw, sh): (u32,u32), (dw, dh): (u32,u32)) -> bool {
    let display = u128::from(dw) * u128::from(sh);
    let source = u128::from(sw) * u128::from(dh);
    display.abs_diff(source) * 100 > source * 3
}

struct JavaCodec { bridge: jni::objects::GlobalRef, output: VideoCodec }
impl Codec for JavaCodec {
    fn lacks_hardware_codec(&self) -> bool {
        crate::with_env(|env| env.call_method(self.bridge.as_obj(), "lacksHardwareCodec", "()Z", &[])?.z())
            .unwrap_or(false)
    }
    fn queue(&mut self,data:&[u8],pts:u64)->io::Result<()> {
        crate::with_env(|env|env.with_local_frame(8,|env|{let bytes=env.byte_array_from_slice(data)?;env.call_method(self.bridge.as_obj(),"queue","([BJ)V",&[(&bytes).into(),(pts as i64).into()])?;Ok(())})).ok_or_else(||io::Error::other("MediaCodec queue failed"))
    }
    fn drain(&mut self)->io::Result<Vec<Unit>> {
        crate::with_env(|env|{
            if env.call_method(self.bridge.as_obj(),"needsKeyFrame","()Z",&[])?.z()? {crate::emit_force_keyframe();}
            let mut units=vec![];
            for _ in 0..16 {
                let data=env.call_method(self.bridge.as_obj(),"drain","()[B",&[])?.l()?;
                if data.is_null(){break;}
                let arr=jni::objects::JByteArray::from(data);
                let bytes=env.convert_byte_array(&arr)?;env.delete_local_ref(arr)?;
                if bytes.len()<8 || bytes.len()>16*1024*1024 {return Err(jni::errors::Error::NullPtr("encoded AU bounds"));}
                units.push(Unit {pts:u64::from_le_bytes(bytes[..8].try_into().unwrap()),data:bytes[8..].to_vec(),codec:self.output,origin:FrameOrigin::Unknown,transcoded:true});
            }Ok(units)
        }).ok_or_else(||io::Error::other("MediaCodec drain failed"))
    }
}
impl Drop for JavaCodec {fn drop(&mut self){let _=crate::with_env(|env|env.call_method(self.bridge.as_obj(),"close","()V",&[]).map(|_|()));}}
pub fn hardware_factory()->Factory {Box::new(|codec,output,(w,h),(tw,th),fps,csd,content| {
    let listener=crate::TRANSCODER_BRIDGE.read().clone().ok_or_else(||io::Error::other("no codec provider"))?;
    crate::with_env(|env| {
        let bytes=env.byte_array_from_slice(csd)?;
        let viewport = env.new_int_array(if content.is_some() { 4 } else { 0 })?;
        if let Some(rect) = content { env.set_int_array_region(&viewport, 0, &[rect.x, rect.y, rect.w, rect.h])?; }
        let obj=env.call_method(listener.as_obj(),"createCarWithTranscoder","(ZZIIIII[B[I)Lio/github/hypercar/core/CarWithHevcTranscoder;",&[(codec == VideoCodec::Hevc).into(),(output == VideoCodec::Hevc).into(),(w as i32).into(),(h as i32).into(),(tw as i32).into(),(th as i32).into(),(fps as i32).into(),(&bytes).into(),(&viewport).into()])?.l()?;
        let result=env.new_global_ref(&obj)?;env.delete_local_ref(obj)?;env.delete_local_ref(bytes)?;env.delete_local_ref(viewport)?;
        Ok(Box::new(JavaCodec{bridge:result,output}) as Box<dyn Codec>)
    }).ok_or_else(||io::Error::other("hardware codec pair unavailable or configure failed"))
})}

#[cfg(test)] mod tests {
    use super::*;
    use std::sync::{Arc,atomic::{AtomicUsize,Ordering}};
    #[test]
    fn outback_encoder_gets_the_same_inset_as_touch_mapping() {
        let projection = OutbackProjection { canvas: (1080, 1920), view: Rect { x: 0, y: 308, w: 1080, h: 1172 } };
        let fit = projection.content((1920, 1080));
        let mut router = Router::new(true, 60, Box::new(move |_, output, source, target, _, _, rect| {
            assert_eq!(source, (1920, 1080));
            assert_eq!(target, projection.canvas);
            assert_eq!(rect, Some(fit));
            Ok(Box::new(Fake { output, fail: false, pending: vec![] }))
        }));
        router.set_outback_projection(Some(projection));
        let _ = router.input(false, 1, avc(true), VideoCodec::H264, FrameOrigin::Live);
        assert_eq!(router.output_size(), Some(projection.canvas));
        assert_eq!(router.outback_content(), Some((projection, fit)));
        router.set_outback_projection(None);
        assert_eq!(router.outback_content(), None);
    }
    const SPS:&[u8]=&[0x67,0x42,0xc0,0x28,0xda,0x01,0xe0,0x08,0x9f,0x97,1,1,1,2];
    const SPS_720: &[u8] = &[0x67,0x42,0x0,0x28,0xf4,0x3,0xc0,0x2d,0xc8];
    const SPS_744: &[u8] = &[0x67,0x42,0x0,0x28,0xf4,0x1,0x40,0xb,0xff,0x2a];
    fn avc(idr:bool)->Vec<u8> { avc_with_sps(SPS,idr) }
    fn avc_with_sps(sps:&[u8],idr:bool)->Vec<u8> {let mut v=vec![0,0,0,1];v.extend(sps);v.extend([0,0,0,1,0x68,1,0,0,0,1,if idr{0x65}else{0x41},0x80]);v}
    struct Fake {output:VideoCodec,fail:bool,pending:Vec<Unit>}
    impl Codec for Fake {
        fn queue(&mut self,_:&[u8],pts:u64)->io::Result<()> {if self.fail {return Err(io::Error::other("hardware failed"));}self.pending.push(Unit{pts,data:vec![],codec:self.output,origin:FrameOrigin::Unknown,transcoded:true});Ok(())}
        fn drain(&mut self)->io::Result<Vec<Unit>> {Ok(std::mem::take(&mut self.pending))}
    }
    fn router(enabled:bool,fail:bool)->(Router,Arc<AtomicUsize>) {let n=Arc::new(AtomicUsize::new(0));let count=n.clone();(Router::new(enabled,60,Box::new(move|_,output,source,_,_,_, _|{assert_eq!(source,(1920,1080));count.fetch_add(1,Ordering::SeqCst);Ok(Box::new(Fake{output,fail,pending:vec![]}))})),n)}
    #[test] fn priority_and_receiver_gate_hardware_creation() {for (on,allowed) in [(false,true),(true,false)] {let(mut r,n)=router(on,false);assert_eq!(r.input(allowed,1,avc(true),VideoCodec::H264,FrameOrigin::Live)[0].codec,VideoCodec::H264);assert_eq!(n.load(Ordering::SeqCst),0);}}

    #[test]
    fn constrained_carwith_passes_compatible_avc_without_upscaling_or_converting_to_hevc() {
        let mut router = Router::for_carwith_profile(Some("bmw_id85"), 60,
            Box::new(|_, _, _, _, _, _, _| panic!("compatible source must bypass the codec")));
        router.source_max_edge = Some(1920);
        router.set_target(Some((2736, 800)), Some(60));
        router.set_source_fps(Some(30));
        let frame = avc_with_sps(SPS_744, true);
        for pts in [10, 12, 13] {
            let output = router.input(true, pts, frame.clone(), VideoCodec::H264, FrameOrigin::Live);
            assert_eq!(output[0].data, frame);
            assert_eq!(output[0].codec, VideoCodec::H264);
            assert!(!output[0].transcoded);
        }
        assert_eq!(router.output_canvas((1280, 720)), (1920, 560));
    }

    #[test]
    fn missing_ack_rate_only_requires_immediate_pacing_for_a_receiver_ceiling() {
        for ceiling in [None, Some(30)] {
            let (mut router, opens) = router(true, true);
            router.set_source_budget(Some(CarWithSourceBudget {
                size: (1920, 1080), fps: 30, limited: true,
            }));
            router.set_target(Some((1920, 1080)), ceiling);
            let start = 1_000_000;
            for frame in 0..65 {
                let units = router.input(false, start + frame * 1_000_000 / 30,
                    avc(frame == 0), VideoCodec::H264, FrameOrigin::Live);
                assert_eq!(units.len(), usize::from(ceiling.is_none()));
            }
            assert_eq!(opens.load(Ordering::SeqCst), usize::from(ceiling.is_some()));
            if ceiling.is_none() {
                for frame in 0..100 {
                    router.input(false, 3_200_000 + frame * 1_000_000 / 60,
                        avc(false), VideoCodec::H264, FrameOrigin::Live);
                }
                assert!(router.needs_rate_conversion());
                assert!(router.input(false, 4_900_000, avc(true), VideoCodec::H264, FrameOrigin::Live).is_empty());
                assert_eq!(opens.load(Ordering::SeqCst), 1);
            }
        }
    }

    #[test]
    fn constrained_carwith_does_not_switch_away_from_passthrough_on_tcp_batches() {
        let mut router = Router::new(true, 30, Box::new(|_, _, _, _, _, _, _|
            panic!("batched arrivals must not start a transcoder")));
        router.source_max_edge = Some(1920);
        router.set_target(Some((1920, 1080)), Some(30));
        router.set_source_fps(Some(30));
        let (output, resync) = router.input_for_screen(false, 1, avc(true), VideoCodec::H264, FrameOrigin::Live);
        assert_eq!(output.len(), 1);
        assert!(!resync);
        for batch in 1..=40 {
            // A single short drain can contain extra arrivals around a window boundary.
            let frames = if batch == 16 { 24 } else { 2 };
            for frame in 0..frames {
                let jitter = [8_000, 0, 4_000, 1_000][batch as usize % 4];
                let pts = batch * 1_000_000 / 15 + jitter + frame * 50;
                let (output, resync) = router.input_for_screen(false, pts, avc(false), VideoCodec::H264, FrameOrigin::Live);
                assert_eq!(output.len(), 1);
                assert!(!resync);
            }
        }
    }

    #[test]
    fn decreasing_transport_delay_does_not_rebuild_a_compliant_source() {
        let mut router = Router::new(true, 30, Box::new(|_, _, _, _, _, _, _|
            panic!("compliant arrivals must not start a transcoder")));
        router.source_max_edge = Some(1920);
        router.set_target(Some((1920, 1080)), Some(30));
        router.set_source_fps(Some(30));
        for batch in 0..=40 {
            let delay_us = 24_000 - (batch / 8).min(2) * 12_000;
            for packet in 0..2 {
                let pts = 1_000_000 + batch * 1_000_000 / 15 + delay_us + packet * 50;
                let idr = batch == 0 && packet == 0;
                let (units, resync) = router.input_for_screen(false, pts, avc(idr), VideoCodec::H264, FrameOrigin::Live);
                assert_eq!(units.len(), 1, "the source cadence stayed at 30 fps");
                assert!(!resync);
            }
        }
    }

    #[test]
    fn constrained_carwith_paces_sustained_tcp_batches_and_recovers_at_an_idr() {
        let (mut router, opens) = router(true, true);
        router.source_max_edge = Some(1920);
        router.set_target(Some((1920, 1080)), Some(30));
        router.set_source_fps(Some(30));
        let codec = VideoCodec::H264;
        let live = FrameOrigin::Live;
        let idr = avc(true);
        router.input(false, 1_000_000, idr.clone(), codec, live);

        let mut resyncs = 0;
        for batch in 0..35 {
            for frame in 0..3 {
                let pts = 1_040_000 + batch * 40_000 + frame * 50;
                let (_, resync) = router.input_for_screen(false, pts, avc(false), codec, live);
                resyncs += usize::from(resync);
            }
        }
        assert_eq!(resyncs, 1, "sustained 75 fps needs pacing even when TCP groups the frames");
        assert_eq!(opens.load(Ordering::SeqCst), 0, "wait for a source IDR before decoding");
        assert!(router.input(false, 2_450_000, idr.clone(), codec, live).is_empty());
        assert_eq!(opens.load(Ordering::SeqCst), 1);

        for batch in 0..25 {
            for frame in 0..3 {
                let pts = 2_550_000 + batch * 100_000 + frame * 50;
                assert!(router.input(false, pts, avc(false), codec, live).is_empty());
            }
        }
        let resumed = router.input(false, 5_050_000, idr.clone(), codec, live);
        assert_eq!(resumed.len(), 1, "compliant batched cadence allows passthrough at an IDR");
        assert_eq!(resumed[0].data, idr);
        assert_eq!(opens.load(Ordering::SeqCst), 1);
    }

    #[test]
    fn constrained_stretch_and_pacing_use_the_source_and_receiver_rate_budgets() {
        for (receiver, rate) in [(Some(24), 24), (Some(60), 30), (None, 30)] {
            let mut router = Router::new(true, 60, Box::new(move |_, output, _, target, fps, _, _| {
                assert_eq!((target, fps), ((1920, 560), rate));
                Ok(Box::new(Fake { output, fail: false, pending: vec![] }))
            }));
            router.source_max_edge = Some(1920);
            router.set_target(Some((2736, 800)), receiver);
            router.set_source_fps(Some(30));
            let frames = router.input(true, 1_000_000, avc(true), VideoCodec::H264, FrameOrigin::Live);
            assert_eq!(frames.len(), 1);
            assert_eq!(frames[0].codec, VideoCodec::H264);
        }
    }

    #[test]
    fn a_selected_source_mode_can_keep_sixty_fps_at_a_verified_smaller_canvas() {
        for (receiver, rate) in [(Some(48), 48), (Some(60), 60), (None, 60)] {
            let mut router = Router::new(true, 60, Box::new(move |_, output, _, target, fps, _, _| {
                assert_eq!((target, fps), ((1920, 560), rate));
                Ok(Box::new(Fake { output, fail: false, pending: vec![] }))
            }));
            router.source_max_edge = Some(1080);
            router.set_target(Some((2736, 800)), receiver);
            router.set_source_budget(Some(CarWithSourceBudget { size: (1920, 560), fps: 60, limited: true }));
            router.set_source_fps(Some(60));
            let frames = router.input(true, 1_000_000, avc(true), VideoCodec::H264, FrameOrigin::Live);
            assert_eq!(frames.len(), 1);
            assert_eq!(frames[0].codec, VideoCodec::H264);
        }
    }

    #[test]
    fn constrained_avc_transform_can_try_negotiated_hevc_after_a_factory_failure() {
        for hevc_allowed in [true, false] {
            let mut router = Router::new(true, 60, Box::new(|_, output, _, _, _, _, _| {
                match output {
                    VideoCodec::H264 => Err(io::Error::other("AVC encoder unavailable")),
                    VideoCodec::Hevc => Ok(Box::new(Fake { output, fail: false, pending: vec![] })),
                }
            }));
            router.source_max_edge = Some(1920);
            router.set_target(Some((2736, 800)), Some(30));
            router.set_source_fps(Some(60));
            let frames = router.input(hevc_allowed, 1_000_000, avc(true), VideoCodec::H264, FrameOrigin::Live);
            if hevc_allowed {
                assert_eq!(frames.len(), 1);
                assert_eq!(frames[0].codec, VideoCodec::Hevc);
            } else {
                assert!(frames.is_empty(), "withhold over-limit AVC when HEVC was not negotiated");
            }
        }
    }

    #[test]
    fn constrained_avc_async_startup_failure_tries_hevc_at_the_next_idr_once() {
        struct FailingStartup;
        impl Codec for FailingStartup {
            fn queue(&mut self, _: &[u8], _: u64) -> io::Result<()> { Ok(()) }
            fn drain(&mut self) -> io::Result<Vec<Unit>> { Err(io::Error::other("AVC configure failed")) }
            fn lacks_hardware_codec(&self) -> bool { true }
        }
        for hevc_available in [true, false] {
            let opens = Arc::new(AtomicUsize::new(0));
            let count = opens.clone();
            let mut router = Router::new(true, 60, Box::new(move |_, output, _, _, _, _, _| {
                count.fetch_add(1, Ordering::SeqCst);
                match output {
                    VideoCodec::H264 => Ok(Box::new(FailingStartup)),
                    VideoCodec::Hevc if hevc_available => Ok(Box::new(Fake { output, fail: false, pending: vec![] })),
                    VideoCodec::Hevc => Ok(Box::new(FailingStartup)),
                }
            }));
            router.source_max_edge = Some(1920);
            router.set_target(Some((2736, 800)), Some(30));
            router.set_source_fps(Some(60));
            let codec = VideoCodec::H264;
            let live = FrameOrigin::Live;
            assert!(router.input(true, 1_000_000, avc(true), codec, live).is_empty());
            assert_eq!(opens.load(Ordering::SeqCst), 1);
            assert!(!router.hardware_capacity_blocks_video(), "the alternate encoder is still eligible");
            assert!(router.input(true, 1_016_667, avc(false), codec, live).is_empty());
            assert_eq!(opens.load(Ordering::SeqCst), 1, "the dropped references require a fresh IDR");

            for pts in [1_033_334, 1_050_000, 1_066_667] {
                let frames = router.input(true, pts, avc(true), codec, live);
                assert_eq!(frames.len(), usize::from(hevc_available));
                if hevc_available { assert_eq!(frames[0].codec, VideoCodec::Hevc); }
            }
            assert_eq!(opens.load(Ordering::SeqCst), 2, "no loop after exhausting both encoders");
            assert_eq!(router.hardware_capacity_blocks_video(), !hevc_available);
        }
    }

    #[test]
    fn capacity_warning_requires_missing_hardware_and_no_compliant_passthrough() {
        struct FailingCodec { missing: bool }
        impl Codec for FailingCodec {
            fn queue(&mut self, _: &[u8], _: u64) -> io::Result<()> { Err(io::Error::other("failed")) }
            fn drain(&mut self) -> io::Result<Vec<Unit>> { Ok(Vec::new()) }
            fn lacks_hardware_codec(&self) -> bool { self.missing }
        }
        for (source_fps, missing, warning) in [(Some(30), true, false), (Some(60), false, false),
            (Some(60), true, true), (None, true, false)] {
            let mut router = Router::new(true, 30, Box::new(move |_, _, _, _, _, _, _|
                Ok(Box::new(FailingCodec { missing }))));
            router.source_max_edge = Some(1920);
            // An aspect mismatch tries the codec even for a source allowed to bypass it.
            router.set_target(Some((2736, 800)), Some(30));
            router.set_source_fps(source_fps);
            let output = router.input(false, 10, avc(true), VideoCodec::H264, FrameOrigin::Live);
            assert_eq!(router.hardware_capacity_blocks_video(), warning);
            assert_eq!(!output.is_empty(), source_fps == Some(30));
        }
    }
    #[tokio::test]
    async fn avc_only_receiver_passes_near_ratio_source_unchanged() {
        use tokio::io::AsyncReadExt;
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut receiver, _) = listener.accept().await.unwrap();
        let key = [7;32];
        let mut sender = crate::screen::ScreenSender::new(client.into_split().1,
            crate::screen::ScreenCipher::ChaCha(key), 2560, 744, false);
        sender.set_receiver_size((2736,800));
        let (mut router, opened) = router(true, false);
        router.set_target(sender.receiver_size(), None);
        for (pts, origin, bytes) in [(1, FrameOrigin::Cached, avc_with_sps(SPS_744,true)), (2, FrameOrigin::Live, avc_with_sps(SPS_744,false))] {
            let frames = router.input(false, pts, bytes.clone(), VideoCodec::H264, origin);
            assert_eq!(frames.len(), 1);
            assert_eq!((frames[0].pts, frames[0].origin, frames[0].codec), (pts, origin, VideoCodec::H264));
            assert_eq!(frames[0].data, bytes);
            sender.send_video_annexb_from(&frames[0].data, pts, origin).await.unwrap();
        }
        assert_eq!(opened.load(Ordering::SeqCst), 0);
        assert_eq!(sender.frames_sent(), 2);
        for index in 0..3 {
            let mut header = [0;128];
            receiver.read_exact(&mut header).await.unwrap();
            let mut body = vec![0; u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
            receiver.read_exact(&mut body).await.unwrap();
            if index == 0 {
                assert_eq!(body, crate::screen::build_avcc(SPS_744, &[0x68,1]));
                assert_eq!(crate::h264::avcc_dimensions(&body), Some((2560,744)));
            } else {
                let plain = crate::crypto::chacha_open(&key, &crate::crypto::nonce64(index-1), &body, &header).unwrap();
                assert_eq!(plain, [0,0,0,2,if index == 1 {0x65} else {0x41},0x80]);
            }
        }
    }
    #[test]
    fn unconfirmed_handset_rate_requires_pacing_for_any_declared_ceiling() {
        for ceiling in [30, 60] {
            let mut router = Router::new(true, 30, Box::new(|_, output, _, _, fps, _, _| {
                assert_eq!(fps, 30);
                Ok(Box::new(Fake { output, fail: false, pending: vec![] }))
            }));
            router.set_target(Some((1920, 1080)), Some(ceiling));
            for (pts, idr) in [(1, true), (2, false), (3, false)] {
                let output = router.input(false, pts, avc(idr), VideoCodec::H264, FrameOrigin::Live);
                assert_eq!(output.len(), 1);
                assert!(output[0].data.is_empty(), "the compressed picture bypassed the decoder");
                assert_eq!(output[0].pts, pts);
            }
            router.set_source_fps(Some(30));
            let frame = avc(true);
            assert_eq!(router.input(false, 4, frame.clone(), VideoCodec::H264, FrameOrigin::Live)[0].data, frame);
        }
    }

    #[test]
    fn handset_above_receiver_limit_is_decoded_before_pacing_even_at_native_size() {
        for failed in [false,true] {
            let (mut router, opens) = router(true,failed);
            router.set_target(Some((1920,1080)), Some(30));
            router.set_source_fps(Some(30));
            let frame = avc(true);
            assert_eq!(router.input(false,1,frame.clone(),VideoCodec::H264, FrameOrigin::Live)[0].data,frame);
            assert_eq!(opens.load(Ordering::SeqCst),0);
            router.set_source_fps(Some(60));
            for (pts, idr) in [(2,true),(3,false)] {
                let frames = router.input(false,pts,avc(idr),VideoCodec::H264, FrameOrigin::Live);
                assert_eq!(frames.len(),usize::from(!failed));
                if !failed { assert!(frames[0].data.is_empty()); } // Fake decoder/encoder output
            }
            assert_eq!(opens.load(Ordering::SeqCst),1);
            router.set_target(Some((1920,1080)), None);
            assert_eq!(router.input(false,4,frame.clone(),VideoCodec::H264, FrameOrigin::Live)[0].data,frame);
        }
    }

    #[tokio::test(start_paused = true)]
    async fn sustained_rate_conversion_failure_requests_one_source_recovery() {
        for conversion_fails in [false, true] {
            let (mut router, _) = router(true, conversion_fails);
            router.set_target(Some((1920, 1080)), Some(30));
            router.set_source_fps(Some(60));
            let frames = router.input(false, 1, avc(true), VideoCodec::H264, FrameOrigin::Live);
            assert_eq!(frames.is_empty(), conversion_fails);
            tokio::time::advance(std::time::Duration::from_secs(2)).await;
            assert_eq!(router.take_rate_recovery(), None);
            tokio::time::advance(std::time::Duration::from_secs(1)).await;
            assert_eq!(router.take_rate_recovery(), conversion_fails.then_some(30));
            assert_eq!(router.take_rate_recovery(), None);
        }
    }

    #[test]
    fn sustained_live_rate_overrides_a_low_ack_and_waits_for_sync() {
        let (mut router, opens) = router(true, false);
        router.set_target(Some((1920, 1080)), Some(30));
        router.set_source_fps(Some(30));
        let start = 1_000_000;
        let keyframe = avc(true);
        assert_eq!(router.input(false, start, keyframe.clone(), VideoCodec::H264, FrameOrigin::Live)[0].data, keyframe);

        // The source ACKs 30 fps, but continues delivering 60 fps from the socket.
        for index in 1..60 {
            router.input(false, start + index * 1_000_000 / 60, avc(false), VideoCodec::H264, FrameOrigin::Live);
        }
        assert_eq!(opens.load(Ordering::SeqCst), 0);
        assert!(router.input(false, start + 1_050_000, avc(false), VideoCodec::H264, FrameOrigin::Live).is_empty(),
            "stop passing through once sustained excess is confirmed");
        assert_eq!(opens.load(Ordering::SeqCst), 0, "wait for the next IDR before decoding");
        router.set_source_fps(Some(30));
        let frames = router.input(false, start + 1_067_000, keyframe, VideoCodec::H264, FrameOrigin::Live);
        assert_eq!(opens.load(Ordering::SeqCst), 1);
        assert_eq!(frames.len(), 1);
        assert!(frames[0].data.is_empty(), "the access unit must pass through the paced converter");

        // Reinstalling the screen and replaying the current source doesn't change its cadence.
        router.set_target(Some((1920, 1080)), Some(30));
        router.reset();
        assert!(router.needs_rate_conversion());
        router.set_source_fps(Some(24));
        assert!(router.needs_rate_conversion());

        // A new CarWith source starts with a clean measurement.
        router.reset_source();
        router.set_source_fps(Some(30));
        let frame = avc(true);
        assert_eq!(router.input(false, start, frame.clone(), VideoCodec::H264, FrameOrigin::Live)[0].data, frame);
    }

    #[test]
    fn compliant_live_rate_resumes_same_source_at_idr_after_pacer_creation_fails() {
        let opened = Arc::new(AtomicUsize::new(0));
        let count = opened.clone();
        let mut router = Router::new(true, 30, Box::new(move |_, _, _, _, _, _, _| {
            count.fetch_add(1, Ordering::SeqCst);
            Err(io::Error::other("hardware unavailable"))
        }));
        router.set_target(Some((1920, 1080)), Some(30));
        router.set_source_fps(Some(30));

        let codec = VideoCodec::H264;
        let live = FrameOrigin::Live;
        let start = 1_000_000;
        let idr = avc(true);
        assert_eq!(router.input(false, start, idr.clone(), codec, live)[0].data, idr);
        for index in 1..=66 {
            router.input(false, start + index * 1_000_000 / 60, avc(false), codec, live);
        }
        assert!(router.needs_rate_conversion());
        for pts in [2_117_000, 2_134_000, 2_151_000] {
            assert!(router.input(false, pts, idr.clone(), codec, live).is_empty());
        }
        assert_eq!(opened.load(Ordering::SeqCst), 1);

        let steady = 2_151_000;
        // A single compliant window is not enough to resume unpaced video.
        for index in 1..=16 {
            assert!(router.input(false, steady + index * 1_000_000 / 30, idr.clone(), codec, live).is_empty());
        }
        assert!(router.needs_rate_conversion());
        for index in 17..=65 {
            assert!(router.input(false, steady + index * 1_000_000 / 30, avc(false), codec, live).is_empty(),
                "discarded access units make passthrough unsafe until the next IDR");
        }
        let resumed = router.input(false, steady + 66 * 1_000_000 / 30, idr.clone(), codec, live);
        assert_eq!(resumed.len(), 1, "stable cadence should allow same-source passthrough");
        assert_eq!(resumed[0].data, idr);
        assert_eq!(opened.load(Ordering::SeqCst), 1, "do not reopen hardware while awaiting synchronization");
    }

    #[test]
    fn newly_confirmed_excess_retries_pacing_once_after_live_passthrough_recovers() {
        struct MissingHardware;
        impl Codec for MissingHardware {
            fn queue(&mut self, _: &[u8], _: u64) -> io::Result<()> { Err(io::Error::other("hardware temporarily unavailable")) }
            fn drain(&mut self) -> io::Result<Vec<Unit>> { Ok(vec![]) }
            fn lacks_hardware_codec(&self) -> bool { true }
        }
        let opened = Arc::new(AtomicUsize::new(0));
        let count = opened.clone();
        let mut router = Router::new(true, 30, Box::new(move |_, output, _, _, _, _, _| {
            if count.fetch_add(1, Ordering::SeqCst) == 0 {
                return Ok(Box::new(MissingHardware));
            }
            Ok(Box::new(Fake { output, fail: false, pending: vec![] }))
        }));
        router.source_max_edge = Some(1920);
        router.set_target(Some((1920, 1080)), Some(30));
        router.set_source_fps(Some(30));
        let live = FrameOrigin::Live;
        let codec = VideoCodec::H264;
        let idr = avc(true);
        router.input(false, 1_000_000, idr.clone(), codec, live);
        for index in 1..=66 {
            router.input(false, 1_000_000 + index * 1_000_000 / 60, avc(false), codec, live);
        }
        assert!(router.input(false, 2_117_000, idr.clone(), codec, live).is_empty());
        assert_eq!(opened.load(Ordering::SeqCst), 1);
        assert!(router.hardware_capacity_blocks_video());
        for index in 1..=66 {
            assert!(router.input(false, 2_117_000 + index * 1_000_000 / 30, avc(false), codec, live).is_empty());
        }
        let resumed = router.input(false, 4_350_000, idr.clone(), codec, live);
        assert_eq!(resumed[0].data, idr);
        assert_eq!(opened.load(Ordering::SeqCst), 1);

        for index in 1..=66 {
            router.input(false, 4_350_000 + index * 1_000_000 / 60, avc(false), codec, live);
        }
        assert!(router.needs_rate_conversion());
        assert_eq!(opened.load(Ordering::SeqCst), 1, "wait for a fresh IDR");
        let paced = router.input(false, 5_467_000, idr.clone(), codec, live);
        assert_eq!(opened.load(Ordering::SeqCst), 2, "renewed excess warrants one new open");
        assert_eq!(paced.len(), 1);
        assert!(paced[0].data.is_empty(), "output came from the paced converter");
        assert!(!router.hardware_capacity_blocks_video(), "a recovered encoder restores capacity");
        router.input(false, 5_484_000, idr, codec, live);
        assert_eq!(opened.load(Ordering::SeqCst), 2);
    }

    #[test]
    fn repeated_sparse_live_frames_recover_but_separate_bursts_do_not() {
        let mut router = Router::new(true, 30, Box::new(|_, _, _, _, _, _, _|
            Err(io::Error::other("hardware unavailable"))));
        router.set_target(Some((1920, 1080)), Some(30));
        router.set_source_fps(Some(30));
        let live = FrameOrigin::Live;
        let codec = VideoCodec::H264;
        let idr = avc(true);
        router.input(false, 1_000_000, idr.clone(), codec, live);
        for index in 1..=66 {
            router.input(false, 1_000_000 + index * 1_000_000 / 60, avc(false), codec, live);
        }
        assert!(router.input(false, 2_117_000, idr.clone(), codec, live).is_empty());
        for burst in 0..8 {
            let start = 3_000_000 + burst * 600_000;
            for pts in [start, start + 16_667] {
                assert!(router.input(false, pts, avc(false), codec, live).is_empty());
            }
            assert!(router.needs_rate_conversion(), "isolated bursts cannot supply sparse cadence evidence");
        }

        for index in 0..12 {
            assert!(router.input(false, 8_000_000 + index * 1_000_000 / 3, avc(false), codec, live).is_empty(),
                "wait for live synchronization after the compliant sparse run");
        }
        let resumed = router.input(false, 12_000_000, idr.clone(), codec, live);
        assert_eq!(resumed.len(), 1, "continuous 3 fps must be eligible for recovery");
        assert_eq!(resumed[0].data, idr);
    }

    #[test]
    fn sparse_live_cadence_with_jitter_recovers_at_idr_after_a_fresh_run() {
        assert_sparse_live_cadence_recovers_at_idr(240_000, 260_000);
        assert_sparse_live_cadence_recovers_at_idr(124_000, 276_000);
    }

    fn assert_sparse_live_cadence_recovers_at_idr(short_gap: u64, long_gap: u64) {
        let opened = Arc::new(AtomicUsize::new(0));
        let count = opened.clone();
        let mut router = Router::new(true, 30, Box::new(move |_, _, _, _, _, _, _| {
            count.fetch_add(1, Ordering::SeqCst);
            Err(io::Error::other("hardware unavailable"))
        }));
        router.set_target(Some((1920, 1080)), Some(30));
        router.set_source_fps(Some(30));
        let codec = VideoCodec::H264;
        let live = FrameOrigin::Live;
        let idr = avc(true);
        router.input_for_screen(false, 1_000_000, idr.clone(), codec, live);
        for index in 1..=66 {
            router.input_for_screen(false, 1_000_000 + index * 1_000_000 / 60, avc(false), codec, live);
        }
        let mut pts = 2_117_000;
        assert!(router.input_for_screen(false, pts, idr.clone(), codec, live).0.is_empty());
        assert!(router.needs_rate_conversion());

        let jittered_gaps = [short_gap, long_gap, short_gap, long_gap, short_gap];
        for gap in jittered_gaps {
            pts += gap;
            assert!(router.input_for_screen(false, pts, idr.clone(), codec, live).0.is_empty());
        }
        pts += 2_100_000;
        assert!(router.input_for_screen(false, pts, avc(false), codec, live).0.is_empty());
        for gap in jittered_gaps {
            pts += gap;
            assert!(router.input_for_screen(false, pts, idr.clone(), codec, live).0.is_empty());
        }
        assert!(router.needs_rate_conversion(), "the long stall separated the two runs");

        for gap in [long_gap, short_gap, long_gap] {
            pts += gap;
            let (units, resync_screen) = router.input_for_screen(false, pts, avc(false), codec, live);
            assert!(units.is_empty(), "recovery must still wait for an IDR");
            assert!(!resync_screen);
        }
        assert!(!router.needs_rate_conversion(), "a stable sparse cadence should recover with {short_gap}/{long_gap} us gaps");
        let (units, resync_screen) = router.input_for_screen(false, pts + short_gap, idr.clone(), codec, live);
        assert_eq!(units.len(), 1);
        assert_eq!(units[0].data, idr);
        assert!(!resync_screen);
        assert_eq!(opened.load(Ordering::SeqCst), 1);
    }

    #[test]
    fn confirmed_excess_resyncs_screen_only_when_replacing_passthrough() {
        for (target, already_transcoding) in [((1920, 1080), false), ((1280, 960), true)] {
            let (mut router, opened) = router(true, false);
            router.set_target(Some(target), Some(30));
            router.set_source_fps(Some(30));
            let live = FrameOrigin::Live;
            let codec = VideoCodec::H264;
            let (_, resync) = router.input_for_screen(false, 1_000_000, avc(true), codec, live);
            assert!(!resync);
            assert_eq!(opened.load(Ordering::SeqCst), usize::from(already_transcoding));
            let mut screen_resyncs = 0;
            for index in 1..=66 {
                let (units, resync) = router.input_for_screen(false, 1_000_000 + index * 1_000_000 / 60, avc(false), codec, live);
                screen_resyncs += usize::from(resync);
                if already_transcoding { assert_eq!(units.len(), 1, "the running converter kept producing"); }
            }
            assert!(router.needs_rate_conversion());
            assert_eq!(screen_resyncs, usize::from(!already_transcoding));
            assert_eq!(opened.load(Ordering::SeqCst), usize::from(already_transcoding));
        }
    }

    #[test]
    fn fps_cap_without_receiver_dimensions_detects_small_sustained_overshoot() {
        let opened = Arc::new(AtomicUsize::new(0));
        let count = opened.clone();
        let mut router = Router::new(true, 30, Box::new(move |_, output, source, target, fps, _, _| {
            assert_eq!(source, target);
            assert_eq!(fps, 30);
            count.fetch_add(1, Ordering::SeqCst);
            Ok(Box::new(Fake { output, fail: false, pending: vec![] }))
        }));
        router.set_target(None, Some(60));
        router.set_source_fps(Some(30));
        for index in 0..40 {
            router.input(false, 1_000_000 + index * 1_000_000 / 31, avc(index == 0), VideoCodec::H264, FrameOrigin::Live);
        }
        assert!(router.needs_rate_conversion());
        assert_eq!(opened.load(Ordering::SeqCst), 0, "await a fresh source IDR");
        router.input(false, 2_300_000, avc(true), VideoCodec::H264, FrameOrigin::Live);
        assert_eq!(opened.load(Ordering::SeqCst), 1);
    }

    #[test]
    fn cached_frames_and_a_short_burst_do_not_override_a_compliant_live_rate() {
        let (mut router, opens) = router(true, false);
        router.set_target(Some((1920, 1080)), Some(30));
        router.set_source_fps(Some(30));
        let start = 1_000_000;
        let keyframe = avc(true);
        router.input(false, start, keyframe.clone(), VideoCodec::H264, FrameOrigin::Live);
        for index in 1..=60 {
            let pts = start + index * 1_000_000 / 30;
            router.input(false, pts - 2, vec![0,0,0,1,0x68,1], VideoCodec::H264, FrameOrigin::Live);
            router.input(false, pts - 1, avc(false), VideoCodec::H264, FrameOrigin::Cached);
            router.input(false, pts, avc(false), VideoCodec::H264, FrameOrigin::Live);
        }
        for index in 1..=24 {
            router.input(false, start + 2_000_000 + index * 2_000, avc(false), VideoCodec::H264, FrameOrigin::Live);
        }
        // Drain pause breaks the measurement window. The stream resumed at 30 fps.
        for index in 0..60 {
            router.input(false, start + 3_000_000 + index * 1_000_000 / 30, avc(false), VideoCodec::H264, FrameOrigin::Live);
        }
        let frames = router.input(false, start + 5_000_000, keyframe.clone(), VideoCodec::H264, FrameOrigin::Live);
        assert_eq!(frames[0].data, keyframe);
        assert_eq!(opens.load(Ordering::SeqCst), 0);
    }

    #[test]
    fn stretch_encoder_uses_requested_frame_rate_for_avc_and_hevc() {
        for fps in [12, 30, 60] {
            for hevc_allowed in [false, true] {
                let codec = if hevc_allowed { VideoCodec::Hevc } else { VideoCodec::H264 };
                let mut router = Router::new(true, 60, Box::new(move |input, output, source, target, rate, _, _| {
                    assert_eq!((input, output, rate), (VideoCodec::H264, codec, fps));
                    assert_eq!((source, target), ((1920,720), (2736,800)));
                    Ok(Box::new(Fake { output, fail:false, pending:vec![] }))
                }));
                router.set_target(Some((2736,800)), Some(fps));
                let output = router.input(hevc_allowed, 90, avc_with_sps(SPS_720,true), VideoCodec::H264, FrameOrigin::Cached);
                assert_eq!(router.output_size(), Some((2736,800)));
                assert_eq!((output[0].pts, output[0].codec, output[0].origin), (90, codec, FrameOrigin::Cached));
            }
        }
    }
    #[test]
    fn every_carwith_profile_fills_oversize_screen_even_when_the_source_aspect_matches() {
        for profile in ["bmw_id85", "bmw_id9", "bmw_id6", "generic", "winplay",
            "audi_mib3", "volkswagen_mib", "mercedes_mbux", "remote_custom_profile"] {
            let mut router = Router::for_carwith_profile(Some(profile), 60,
                Box::new(|_, _, _, _, _, _, _| panic!("canvas negotiation should not start the codec")));
            for (source, display) in [((2560, 748), (2736, 800)), ((2560, 852), (2880, 960)),
                ((748, 2560), (800, 2736))] {
                router.set_target(Some(display), None);
                assert_eq!(router.output_canvas(source), display, "{profile}");
            }
            router.set_target(Some((2560, 748)), None);
            assert_eq!(router.output_canvas((2500, 730)), (2500, 730));
        }
        let mut router = Router::for_carwith_profile(None, 60,
            Box::new(|_, _, _, _, _, _, _| panic!("canvas negotiation should not start the codec")));
        router.set_target(Some((2736, 800)), None);
        assert_eq!(router.output_canvas((2560, 748)), (2560, 748));
    }
    #[test]
    fn every_carwith_profile_avc_only_receiver_starts_native_size_transcoding() {
        for profile in ["bmw_id85", "bmw_id9", "bmw_id6", "generic", "winplay",
            "audi_mib3", "volkswagen_mib", "mercedes_mbux", "remote_custom_profile"] {
        let mut router = Router::for_carwith_profile(Some(profile), 60,
            Box::new(|input, output, source, target, _, _, _| {
                assert_eq!((input, output), (VideoCodec::H264, VideoCodec::H264));
                assert_eq!((source, target), ((2560, 744), (2736, 800)));
                Ok(Box::new(Fake { output, fail: false, pending: vec![] }))
            }));
        router.set_target(Some((2736, 800)), None);
        let frames = router.input(false, 90, avc_with_sps(SPS_744, true), VideoCodec::H264, FrameOrigin::Live);
        assert_eq!(router.output_size(), Some((2736, 800)));
        assert_eq!((frames[0].pts, frames[0].codec, frames[0].origin), (90, VideoCodec::H264, FrameOrigin::Live));
        }
    }

    #[test]
    fn self_drawn_source_never_starts_carwith_scaling_on_an_oversize_display() {
        let mut router = Router::for_carwith_profile(None, 60,
            Box::new(|_, _, _, _, _, _, _| panic!("self-drawn source must not create a CarWith codec")));
        router.set_target(Some((2736, 800)), None);
        let source = avc_with_sps(SPS_744, true);
        let frames = router.input(false, 91, source.clone(), VideoCodec::H264, FrameOrigin::Cached);
        assert_eq!(router.output_size(), None);
        assert_eq!(frames[0].data, source);
        assert_eq!((frames[0].pts, frames[0].origin), (91, FrameOrigin::Cached));
    }

    #[test]
    fn oversize_non_bmw_hardware_failures_latch_source_passthrough() {
        for fail_creation in [true, false] {
            let opened = Arc::new(AtomicUsize::new(0));
            let count = opened.clone();
            let mut router = Router::for_carwith_profile(Some("audi_mib3"), 60,
                Box::new(move |input, output, source, target, _, _, _| {
                    assert_eq!((input, output), (VideoCodec::H264, VideoCodec::H264));
                    assert_eq!((source, target), ((2560, 744), (2736, 800)));
                    count.fetch_add(1, Ordering::SeqCst);
                    if fail_creation { Err(io::Error::other("unsupported display size")) }
                    else { Ok(Box::new(Fake { output, fail: true, pending: vec![] })) }
                }));
            router.set_target(Some((2736, 800)), None);
            for pts in [92, 93] {
                let source = avc_with_sps(SPS_744, true);
                let frames = router.input(false, pts, source.clone(), VideoCodec::H264, FrameOrigin::Live);
                assert_eq!(frames.len(), 1);
                assert_eq!(frames[0].data, source);
                assert_eq!(router.output_size(), None);
            }
            assert_eq!(opened.load(Ordering::SeqCst), 1);
        }
    }

    #[test]
    fn stretch_threshold_is_strict_and_source_relative() {
        for dw in [970,1030] { assert!(!needs_stretch((1000,500),(dw,500))); }
        for dw in [969,1031] { assert!(needs_stretch((1000,500),(dw,500))); }
    }

    #[test]
    fn failed_avc_stretch_joins_split_parameters_to_source_idr() {
        let (mut router, opened) = router(true, true);
        router.set_target(Some((2736,800)), None);
        let separate = avc(true);
        let idr_at = separate.len()-6;
        assert!(router.input(false, 8, separate[..idr_at].to_vec(), VideoCodec::H264, FrameOrigin::Cached).is_empty());
        let units = router.input(false, 9, separate[idr_at..].to_vec(), VideoCodec::H264, FrameOrigin::Live);
        assert_eq!((units[0].codec, units[0].origin), (VideoCodec::H264, FrameOrigin::Live));
        assert_eq!(units[0].data, separate);
        assert_eq!(router.output_size(), None);
        router.input(false, 10, avc(true), VideoCodec::H264, FrameOrigin::Live);
        assert_eq!(opened.load(Ordering::SeqCst), 1);
    }

    #[test]
    fn forbidden_hevc_stays_tagged_for_transport_rejection() {
        let (mut router, opened) = router(true, false);
        router.set_target(Some((2736,800)), None);
        let data = vec![0,0,0,1,0x26,1,0x80];
        let units = router.input(false, 10, data.clone(), VideoCodec::Hevc, FrameOrigin::Live);
        assert_eq!(units[0].codec, VideoCodec::Hevc);
        assert_eq!(units[0].data, data);
        assert_eq!(opened.load(Ordering::SeqCst), 0);
    }

    #[test] fn avc_is_converted_only_after_configuration_and_idr() {let(mut r,n)=router(true,false);assert!(r.input(true,1,vec![0,0,0,1,0x41,0x80],VideoCodec::H264,FrameOrigin::Live).is_empty());let out=r.input(true,2,avc(true),VideoCodec::H264,FrameOrigin::Live);assert_eq!(out[0].codec,VideoCodec::Hevc);assert!(out[0].transcoded);assert_eq!(out[0].pts,2);assert_eq!(n.load(Ordering::SeqCst),1);}
    #[test] fn runtime_failure_latches_avc_fallback() {let(mut r,n)=router(true,true);let out=r.input(true,1,avc(true),VideoCodec::H264,FrameOrigin::Live);assert_eq!(out[0].codec,VideoCodec::H264);assert!(!out[0].transcoded);assert_eq!(r.input(true,2,avc(true),VideoCodec::H264,FrameOrigin::Live)[0].codec,VideoCodec::H264);assert_eq!(n.load(Ordering::SeqCst),1);}
    #[test]
    fn first_hevc_idr_uses_current_display_only_when_resize_is_needed() {
        let mut data=Vec::new();
        for nal in [vec![0x40,1,12],crate::hevc::tests::fixture_sps(),vec![0x44,1,0xc0],vec![0x26,1,0x80]] {
            data.extend([0,0,0,1]); data.extend(nal);
        }
        for target in [(1920,1080),(1280,720),(1960,1080),(2400,1080)] {
            let opened=Arc::new(AtomicUsize::new(0)); let count=opened.clone();
            let mut r=Router::new(true,30,Box::new(move |codec,encoded,source,output,_,_, _| {
                assert_eq!((codec,source,output),(VideoCodec::Hevc,(1920,1080),target));
                count.fetch_add(1,Ordering::SeqCst);
                Ok(Box::new(Fake{output:encoded,fail:false,pending:vec![]}))
            }));
            r.set_target(Some(target), None);
            assert_eq!(r.input(true,1,data.clone(),VideoCodec::Hevc,FrameOrigin::Cached)[0].codec,VideoCodec::Hevc);
            assert_eq!(opened.load(Ordering::SeqCst),usize::from(target==(2400,1080)));
        }
    }
    #[test] fn pause_waits_for_keyframe_and_retains_failure_latch() {let(mut r,n)=router(true,true);r.input(true,1,avc(true),VideoCodec::H264,FrameOrigin::Live);r.pause();assert!(r.input(true,2,avc(false),VideoCodec::H264,FrameOrigin::Live).is_empty());assert_eq!(r.input(true,3,avc(true),VideoCodec::H264,FrameOrigin::Live)[0].codec,VideoCodec::H264);assert_eq!(n.load(Ordering::SeqCst),1);r.reset();r.input(true,4,avc(true),VideoCodec::H264,FrameOrigin::Live);assert_eq!(n.load(Ordering::SeqCst),2);}
    #[test] fn output_watchdog_waits_for_idr_before_avc_fallback() {let(mut r,_)=router(true,false);r.input(true,1,avc(true),VideoCodec::H264,FrameOrigin::Live);r.submitted=9;r.progress=std::time::Instant::now()-std::time::Duration::from_secs(3);assert!(r.poll().is_empty());assert!(r.input(true,2,avc(false),VideoCodec::H264,FrameOrigin::Live).is_empty());assert_eq!(r.input(true,3,avc(true),VideoCodec::H264,FrameOrigin::Live)[0].codec,VideoCodec::H264);}
    #[test] fn unsupported_hardware_falls_back_without_retry_loop() {let count=Arc::new(AtomicUsize::new(0));let n=count.clone();let mut r=Router::new(true,30,Box::new(move|_,_,_,_,_,_, _|{n.fetch_add(1,Ordering::SeqCst);Err(io::Error::other("unsupported"))}));assert_eq!(r.input(true,1,avc(true),VideoCodec::H264,FrameOrigin::Live)[0].codec,VideoCodec::H264);assert_eq!(r.input(true,2,avc(true),VideoCodec::H264,FrameOrigin::Live)[0].codec,VideoCodec::H264);assert_eq!(count.load(Ordering::SeqCst),1);}
    #[test] fn paced_source_idle_is_not_a_false_stall() {let(mut r,_)=router(true,false);r.input(true,1,avc(true),VideoCodec::H264,FrameOrigin::Live);r.submitted=9;r.progress=std::time::Instant::now()-std::time::Duration::from_secs(3);r.last_input=r.progress;assert!(r.poll().is_empty());assert!(!r.failed);}
    #[test] fn cold_start_has_its_own_bounded_first_output_deadline() {
        let (mut router,_) = router(true,false);
        router.input(true,1,avc(true),VideoCodec::H264,FrameOrigin::Live);
        router.produced = 0;
        router.progress = std::time::Instant::now()-std::time::Duration::from_secs(3);
        assert!(router.poll().is_empty() && !router.failed);
        router.progress -= std::time::Duration::from_secs(6);
        assert!(router.poll().is_empty() && router.failed);
    }
    #[test] fn first_packet_after_idle_gets_a_fresh_async_deadline() {
        struct Delayed;impl Codec for Delayed {fn queue(&mut self,_:&[u8],_:u64)->io::Result<()>{Ok(())}fn drain(&mut self)->io::Result<Vec<Unit>>{Ok(vec![])}}
        let(mut r,_)=router(true,false);r.input(true,1,avc(true),VideoCodec::H264,FrameOrigin::Live);r.active=Some(Box::new(Delayed));r.submitted=9;r.progress=std::time::Instant::now()-std::time::Duration::from_secs(3);r.last_input=r.progress;
        assert!(r.input(true,2,avc(false),VideoCodec::H264,FrameOrigin::Live).is_empty());assert!(!r.failed);assert!(r.progress.elapsed()<std::time::Duration::from_secs(1));
    }

    #[test]
    fn delayed_hevc_output_uses_its_input_pts_even_after_a_live_input() {
        struct DelayedCodec(Vec<Unit>);
        impl Codec for DelayedCodec {
            fn queue(&mut self, _: &[u8], pts: u64) -> io::Result<()> {
                self.0.push(Unit { pts, data: vec![], codec: VideoCodec::Hevc, origin: FrameOrigin::Unknown, transcoded: true });
                Ok(())
            }
            fn drain(&mut self) -> io::Result<Vec<Unit>> {
                Ok(if self.0.len() >= 2 { vec![self.0.remove(0)] } else { vec![] })
            }
        }
        let mut router = Router::new(true, 30, Box::new(|_, _, _, _, _, _, _| Ok(Box::new(DelayedCodec(vec![])))));
        assert!(router.input(true, 10, avc(true), VideoCodec::H264, FrameOrigin::Cached).is_empty());
        let cached = router.input(true, 20, avc(false), VideoCodec::H264, FrameOrigin::Live);
        assert_eq!((cached[0].pts, cached[0].origin), (10, FrameOrigin::Cached));
        let live = router.input(true, 30, avc(false), VideoCodec::H264, FrameOrigin::Live);
        assert_eq!((live[0].pts, live[0].origin), (20, FrameOrigin::Live));
        let ambiguous = router.input(true, 30, avc(false), VideoCodec::H264, FrameOrigin::Cached);
        assert_eq!(ambiguous[0].origin, FrameOrigin::Unknown);
    }

    #[test] fn parameter_change_rebuilds_only_at_next_keyframe() {let(mut r,n)=router(true,false);r.input(true,1,avc(true),VideoCodec::H264,FrameOrigin::Live);let mut changed=avc(false);let at=changed.windows(2).position(|v|v==[0x68,1]).unwrap();changed[at+1]=2;assert!(r.input(true,2,changed,VideoCodec::H264,FrameOrigin::Live).is_empty());assert_eq!(n.load(Ordering::SeqCst),1);r.input(true,3,avc(true),VideoCodec::H264,FrameOrigin::Live);assert_eq!(n.load(Ordering::SeqCst),2);}
}
