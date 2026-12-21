//! Source-scoped CarWith hardware scaling and encoding. Transport stays in ScreenSender.
use crate::carlife::CarWithSourceBudget;
use crate::video_format::{FrameOrigin, VideoCodec};
use crate::display_layout::{ViewportProjection, Rect};
use std::collections::VecDeque;
use std::io;

const LEGACY_CONSTRAINED_FPS: u32 = 30;

pub struct Unit {
    pub pts: u64,
    pub data: Vec<u8>,
    pub codec: VideoCodec,
    pub origin: FrameOrigin,
    pub queued_at: Option<tokio::time::Instant>,
    pub transcoded: bool,
    pub viewport_content: Option<Rect>,
}
pub trait Codec: Send {
    fn queue(&mut self, data:&[u8], pts:u64)->io::Result<()>;
    fn drain(&mut self)->io::Result<Vec<Unit>>;
    fn request_output_sync(&mut self) {}
}
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct Composition {
    view: Rect,
    fill: bool,
}

type Factory = Box<dyn FnMut(VideoCodec, VideoCodec, (u32,u32), (u32,u32), u32, &[u8], Option<Composition>) -> io::Result<Box<dyn Codec>> + Send>;

#[derive(PartialEq, Eq)]
enum HevcFallback {
    Unavailable,
    AfterAvcStartupFailure,
    Selected,
}

struct ScreenReturn {
    connection: u64,
    grant: u64,
    phase: ReturnPhase,
}

enum ReturnPhase {
    AwaitSource { requested: tokio::time::Instant },
    AwaitEncoder { first_pts: u64, queued_at: tokio::time::Instant, retry: Option<tokio::time::Instant> },
    Ready,
}

pub struct Router {
    pub(crate) source_max_edge: Option<u32>,
    source_budget: Option<CarWithSourceBudget>,
    viewport_projection: Option<ViewportProjection>,
    reduced_viewport: Option<ViewportProjection>,
    viewport_retry_pending: bool,
    viewport_hevc_attempt: bool,
    viewport_use_avc: bool,
    viewport_content: Option<Rect>,
    composed_output_pts: Option<u64>,
    composed_output_needs_sync: bool,
    source_canvas: Option<(u32, u32)>,
    fit_oversize_display: bool,
    pub(crate) force_fill: bool,
    failed_output_pending: bool,
    requested_fps: u32,
    display_max_fps: Option<u32>,
    source_fps: Option<u32>,
    enabled:bool, factory:Factory, active:Option<Box<dyn Codec>>, failed:bool,
    hevc_fallback: HevcFallback,
    output_size: Option<(u32,u32)>, target: Option<(u32,u32)>, input_codec: Option<VideoCodec>, vps: Vec<u8>,
    sps:Vec<u8>,pps:Vec<u8>,waiting:bool, submitted:u64,produced:u64,
    // The hardware codec drains asynchronously, may skip pictures, and preserves PTS via EGL.
    // Keep this diagnostic history bounded even if the encoder stops producing output.
    origins: VecDeque<(u64, FrameOrigin, Option<tokio::time::Instant>)>,
    return_sync: Option<ScreenReturn>,
    progress:std::time::Instant,
    last_input:std::time::Instant,
}
impl Router {
    pub fn new(enabled: bool, fps: u32, factory: Factory) -> Self {
        Self {
            enabled, factory, requested_fps: fps, waiting: true,
            source_max_edge: None, source_budget: None, source_fps: None,
            display_max_fps: None,
            viewport_projection: None, reduced_viewport: None, viewport_retry_pending: false,
            viewport_hevc_attempt: false, viewport_use_avc: false,
            viewport_content: None, composed_output_pts: None, composed_output_needs_sync: false,
            source_canvas: None, fit_oversize_display: false, force_fill: false,
            failed_output_pending: false,
            input_codec: None, output_size: None, target: None,
            vps: Vec::new(), sps: Vec::new(), pps: Vec::new(), origins: VecDeque::new(), return_sync: None,
            active: None, failed: false,
            hevc_fallback: HevcFallback::Unavailable,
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
        self.reduced_viewport = None;
        self.viewport_retry_pending = false;
        self.viewport_use_avc = false;
        self.failed = false;
        self.hevc_fallback = HevcFallback::Unavailable;
    }
    pub fn reset_source(&mut self) {
        self.source_fps = None;
        self.source_canvas = None;
        self.failed_output_pending = false;
        self.reset();
    }

    // A new receiver socket alone does not change the decoder/encoder route.
    pub fn resume_target(&mut self, target: Option<(u32,u32)>, max_fps: Option<u32>) {
        if self.target != target || self.display_max_fps != max_fps {
            self.set_target(target, max_fps);
        }
    }

    pub fn set_target(&mut self, target: Option<(u32,u32)>, max_fps: Option<u32>) {
        if self.target != target || self.display_max_fps != max_fps {
            self.reset();
            self.target = target;
            self.display_max_fps = max_fps;
        } else {
            self.pause();
        }
    }

    pub fn set_source_fps(&mut self, fps: Option<u32>) {
        self.source_fps = fps;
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

    pub(crate) fn set_viewport_projection(&mut self, projection: Option<ViewportProjection>) -> bool {
        if self.viewport_projection == projection { return false; }
        self.viewport_projection = projection;
        self.reset();
        true
    }

    pub(crate) fn set_source_canvas(&mut self, canvas: (u32, u32)) -> bool {
        let canvas = ((16..=8192).contains(&canvas.0) && (16..=8192).contains(&canvas.1)).then_some(canvas);
        if self.source_canvas == canvas { return false; }
        self.source_canvas = canvas;
        let needs_sync = self.viewport_projection.is_some() && !self.waiting;
        if self.viewport_projection.is_some() { self.reset_route(); }
        needs_sync
    }

    pub(crate) fn viewport_failed(&self) -> bool {
        self.failed && self.viewport_projection.is_some()
    }

    pub(crate) fn take_viewport_retry(&mut self) -> bool {
        std::mem::take(&mut self.viewport_retry_pending)
    }

    fn target_fps(&self) -> u32 {
        let receiver_fps = self.requested_fps.min(self.display_max_fps.unwrap_or(self.requested_fps));
        let source_budget_fps = self.source_budget.map(|budget| budget.fps)
            .or(self.source_max_edge.map(|_| LEGACY_CONSTRAINED_FPS));
        receiver_fps.min(source_budget_fps.unwrap_or(receiver_fps))
    }
    fn output_canvas(&self, source: (u32,u32)) -> (u32,u32) {
        if let Some(projection) = self.reduced_viewport.or(self.viewport_projection) { return projection.canvas; }
        // A smaller picture can be centered even at a matching aspect ratio.
        // Do not add a downscale when the source already covers the display.
        if self.force_fill {
            if let Some(target) = self.target.filter(|&target|
                source.0 < target.0 || source.1 < target.1 || needs_stretch(source, target)) {
                return target;
            }
        }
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
    pub fn pause(&mut self) {
        self.active = None;
        self.return_sync = None;
        self.output_size = None;
        self.viewport_content = None;
        self.composed_output_pts = None;
        self.composed_output_needs_sync = false;
        self.viewport_hevc_attempt = false;
        self.waiting = true;
        self.submitted = 0;
        self.produced = 0;
    }
    pub fn discard_backlog(&mut self) {
        self.pause();
        self.vps.clear();
        self.sps.clear();
        self.pps.clear();
        self.origins.clear();
    }
    // The pump can still own a batch from the previous drain. A failed queue()
    // can also return the live source IDR immediately, which must survive.
    pub(crate) fn retire_failed_output(&mut self, pending: &mut VecDeque<Unit>) -> bool {
        if !std::mem::take(&mut self.failed_output_pending) { return false; }
        pending.retain(|frame| !frame.transcoded);
        true
    }

    fn fail(&mut self, error: impl std::fmt::Display) -> bool {
        if self.force_fill && self.active.is_some() && self.produced > 0 {
            self.failed_output_pending = true;
        }
        if self.active.is_some() && self.produced == 0 && self.hevc_fallback == HevcFallback::AfterAvcStartupFailure {
            // MediaCodec initialization runs off-thread. Dropping the old codec
            // also drops the input reference chain, so wait for a new source IDR.
            self.hevc_fallback = HevcFallback::Selected;
            self.pause();
            crate::emit_log(&format!("CARWITH-TRANSCODE: AVC startup failed: {error}; request source IDR for negotiated HEVC"));
            crate::emit_force_keyframe();
            return true;
        }
        let viewport_hevc_attempt = self.viewport_hevc_attempt;
        self.pause();
        if viewport_hevc_attempt {
            self.viewport_use_avc = true;
            self.viewport_retry_pending = true;
            crate::emit_log(&format!("CARWITH-TRANSCODE: viewport HEVC failed: {error}; retry H.264 at next source IDR"));
            return true;
        }
        if self.reduced_viewport.is_none() {
            if let Some(reduced) = self.viewport_projection.and_then(ViewportProjection::smaller) {
                self.reduced_viewport = Some(reduced);
                self.viewport_use_avc = false;
                self.viewport_retry_pending = true;
                crate::emit_log(&format!("CARWITH-TRANSCODE: viewport at original size failed: {error}; retry {}x{} at next source IDR", reduced.canvas.0, reduced.canvas.1));
                return true;
            }
        }
        self.failed = true;
        let fallback = if self.viewport_failed() {
            "viewport composition unavailable; withholding uncomposed video"
        } else { "source passthrough fallback latched" };
        crate::emit_log(&format!("CARWITH-TRANSCODE: {fallback}: {error}; request source IDR"));
        crate::emit_force_keyframe();
        false
    }

    fn sync_on_return(&mut self, connection: u64, grant: u64) {
        // An established passthrough sends deltas to ScreenSender, which retries
        // itself. Both a cold route and a running decoder can withhold them here.
        if self.active.is_none() && (!self.waiting || self.viewport_failed()) { return; }
        if self.return_sync.as_ref().is_some_and(|r| r.connection == connection && r.grant == grant) { return; }
        self.return_sync = Some(ScreenReturn {
            connection, grant, phase: ReturnPhase::AwaitSource { requested: tokio::time::Instant::now() },
        });
    }

    // The return event requests the first source IDR. While we withhold deltas
    // from the decoder, ScreenSender can't see them to run its usual retry.
    pub fn take_return_retry(&mut self) -> Option<u64> {
        let recovery = self.return_sync.as_mut()?;
        let ReturnPhase::AwaitSource { requested } = &mut recovery.phase else { return None; };
        if requested.elapsed() < std::time::Duration::from_secs(1) { return None; }
        *requested = tokio::time::Instant::now();
        Some(recovery.grant)
    }

    pub fn poll(&mut self)->Vec<Unit> {
        let Some(codec)=self.active.as_mut() else {return vec![];};
        match codec.drain() {
            Ok(mut out)=>{
                let produced = out.len() as u64;
                if let Some(projection) = self.reduced_viewport.or(self.viewport_projection) {
                    if out.iter().any(|unit| !unit.viewport_content.is_some_and(|rect| projection.contains(rect))) {
                        self.fail("encoded frame is missing a valid decoder viewport");
                        return vec![];
                    }
                    // The compositor feeds strictly increasing PTS. A delayed older access
                    // unit must not restore its viewport after a newer one was queued.
                    let mut request_sync = false;
                    out.retain(|unit| {
                        if self.composed_output_pts.is_some_and(|pts| unit.pts <= pts) {
                            request_sync |= !self.composed_output_needs_sync;
                            self.composed_output_needs_sync = true;
                            return false;
                        }
                        if self.composed_output_needs_sync &&
                            crate::screen::keyframe::sync_frame(unit.codec, &crate::screen::annexb_nals(&unit.data)).is_none() {
                            return false;
                        }
                        self.composed_output_needs_sync = false;
                        self.composed_output_pts = Some(unit.pts);
                        true
                    });
                    if request_sync && self.composed_output_needs_sync {
                        codec.request_output_sync();
                        crate::media_log::offer("CARWITH-VIEWPORT: late composed picture dropped; waiting for current encoder sync frame".into());
                    }
                }
                for unit in &mut out {
                    unit.transcoded = true;
                    // Keep the oldest match for repeated PTS. A late encoder callback
                    // must never make a pre-return frame look newly captured.
                    let mut origins = self.origins.iter().filter(|(pts, ..)| *pts == unit.pts);
                    let first = origins.next();
                    unit.queued_at = first.and_then(|entry| entry.2);
                    unit.origin = match first {
                        Some((_, origin, _)) if origins.all(|other| other.1 == *origin) => *origin,
                        _ => FrameOrigin::Unknown,
                    };
                }
                if let Some(recovery) = &mut self.return_sync {
                    match &mut recovery.phase {
                        ReturnPhase::AwaitSource { .. } => out.clear(),
                        ReturnPhase::AwaitEncoder { first_pts, queued_at, retry } => {
                            // A queued pre-return picture can consume the encoder's
                            // one-shot sync request. Never release it or its deltas.
                            let mut missed_sync = false;
                            let mut ready = false;
                            out.retain(|unit| {
                                let current = unit.origin == FrameOrigin::Live && unit.pts >= *first_pts
                                    && unit.queued_at.is_some_and(|at| at >= *queued_at);
                                if ready { return current; }
                                let sync = crate::screen::keyframe::sync_frame(unit.codec,
                                    &crate::screen::annexb_nals(&unit.data)).is_some();
                                ready = current && sync;
                                missed_sync |= current || sync;
                                ready
                            });
                            if ready {
                                recovery.phase = ReturnPhase::Ready;
                            } else if missed_sync && retry.is_none_or(|at| at.elapsed() >= std::time::Duration::from_secs(1)) {
                                codec.request_output_sync();
                                *retry = Some(tokio::time::Instant::now());
                            }
                        }
                        ReturnPhase::Ready => {}
                    }
                }
                if produced > 0 {self.produced+=produced;self.progress=std::time::Instant::now();}
                // GPU pacing may intentionally omit decoded pictures. Silence after successful
                // output is not a stall; initialization and actively arriving input remain watched.
                let deadline = std::time::Duration::from_secs(if self.produced == 0 { 8 } else { 2 });
                if self.submitted>self.produced && (self.produced==0 || self.last_input.elapsed()<std::time::Duration::from_millis(500)) && self.progress.elapsed()>deadline {self.fail(format!("no hardware output for {} seconds", deadline.as_secs()));return vec![];}out}
            Err(e)=>{self.fail(e);vec![]}
        }
    }

    #[cfg(test)]
    pub fn input(&mut self, hevc_allowed:bool, pts:u64,data:Vec<u8>,codec:VideoCodec,origin:FrameOrigin)->Vec<Unit> {
        self.input_at(hevc_allowed, pts, data, codec, origin, Some(tokio::time::Instant::now()), None)
    }

    pub fn input_at(&mut self, hevc_allowed:bool, pts:u64,data:Vec<u8>,codec:VideoCodec,origin:FrameOrigin,
        queued_at: Option<tokio::time::Instant>, returning: Option<(u64, u64)>)->Vec<Unit> {
        let pts = if pts == 0 { crate::timing::monotonic_nanos() / 1_000 } else { pts };
        // Keep an unsupported HEVC source tagged for ScreenSender's explicit session rejection.
        if !self.enabled || (self.viewport_projection.is_none() && !hevc_allowed &&
            (codec == VideoCodec::Hevc || (self.target.is_none() && self.display_max_fps.is_none()))) {
            if self.input_codec.is_some() { self.reset(); }
            return vec![Unit { pts, data, codec, origin, queued_at, transcoded: false, viewport_content: None }];
        }
        if self.input_codec != Some(codec) {
            self.reset();
            self.input_codec = Some(codec);
        }
        let mut changed = false;
        let mut idr = false;
        let mut has_sps = false;
        let mut has_pps = false;
        let mut has_vps = codec == VideoCodec::H264;
        for nal in crate::screen::annexb_nals(&data) {
            let (slot, seen) = match codec {
                VideoCodec::H264 => match nal.first().map(|v| v & 31) {
                    Some(7) => (&mut self.sps, &mut has_sps),
                    Some(8) => (&mut self.pps, &mut has_pps),
                    kind => { idr |= kind == Some(5); continue; }
                },
                VideoCodec::Hevc => match crate::hevc::nal_type(nal) {
                    Some(32) => (&mut self.vps, &mut has_vps),
                    Some(33) => (&mut self.sps, &mut has_sps),
                    Some(34) => (&mut self.pps, &mut has_pps),
                    kind => { idr |= matches!(kind, Some(16..=21)); continue; }
                },
            };
            *seen = true;
            if slot.as_slice() != nal { *slot = nal.to_vec(); changed = true; }
        }
        let target_fps = self.target_fps();
        if changed { self.pause(); }
        // Start the retry clock even when we have no IDR to open the codec yet.
        if let Some((connection, grant)) = returning { self.sync_on_return(connection, grant); }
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
                    let keep_avc = self.is_source_limited() && self.viewport_projection.is_none() &&
                        codec == VideoCodec::H264;
                    let mut output = if hevc_allowed && !keep_avc && !self.viewport_use_avc {
                        VideoCodec::Hevc
                    } else { VideoCodec::H264 };
                    let projection = self.reduced_viewport.or(self.viewport_projection);
                    let content = projection.map(|projection| if self.force_fill && !projection.fit_only {
                        projection.view
                    } else {
                        projection.content(source)
                    });
                    let composition = projection.map(|projection| {
                        let view = projection.view;
                        // A confirmed logical canvas matching the receiver can be recovered from
                        // a differently sized decoder picture without hiding any source controls.
                        let fill = !projection.fit_only && (self.force_fill || self.source_canvas.is_some_and(|canvas|
                            !needs_stretch(canvas, (view.w as u32, view.h as u32))));
                        Composition { view, fill }
                    });
                    let inset = content.is_some_and(|rect| rect.x != 0 || rect.y != 0 || (rect.w as u32, rect.h as u32) != target);
                    // The negotiated rate sets the target for an existing transform.
                    // A compatible source stays in passthrough even at a higher rate.
                    if codec != output || source != target || inset {
                        if keep_avc && hevc_allowed {
                            if self.hevc_fallback == HevcFallback::Selected { output = VideoCodec::Hevc; }
                            else { self.hevc_fallback = HevcFallback::AfterAvcStartupFailure; }
                        } else {
                            self.hevc_fallback = HevcFallback::Unavailable;
                        }
                        self.viewport_hevc_attempt = self.viewport_projection.is_some() && output == VideoCodec::Hevc;
                        let opened = match (self.factory)(codec, output, source, target, target_fps, &configured, composition) {
                            Err(error) if self.hevc_fallback == HevcFallback::AfterAvcStartupFailure => {
                                // No packets reached the failed factory, so reuse this IDR.
                                crate::emit_log(&format!("CARWITH-TRANSCODE: AVC open failed: {error}; try negotiated HEVC"));
                                self.hevc_fallback = HevcFallback::Selected;
                                output = VideoCodec::Hevc;
                                (self.factory)(codec, output, source, target, target_fps, &configured, composition)
                            }
                            result => result,
                        };
                        match opened {
                            Ok(c) => {
                                self.origins.clear(); self.active=Some(c); self.output_size=Some(target); self.submitted=0; self.produced=0;
                                self.viewport_content = content;
                                self.progress=std::time::Instant::now();
                                crate::emit_log(&format!("CARWITH-TRANSCODE: {} {}x{} -> {} {}x{} initializing target_fps={target_fps} composition={composition:?} logical_canvas={:?}",codec.as_str(),source.0,source.1,output.as_str(),target.0,target.1,self.source_canvas));
                            },
                            Err(e) => { self.fail(e); }
                        }
                    } else {
                        self.viewport_content = content;
                        crate::emit_log(&format!("CARWITH-TRANSCODE: {} {}x{} passthrough receiver={:?} requested_fps={} declared_max_fps={:?} source_ack_fps={:?} transcode_target_fps={target_fps}",
                            codec.as_str(), source.0, source.1, self.target, self.requested_fps, self.display_max_fps, self.source_fps));
                    }
                } else { self.fail("invalid source SPS dimensions"); }
            }
        }
        if self.viewport_projection.is_some() && self.viewport_content.is_none() { return vec![]; }
        if let Some(c)=self.active.as_mut() {
            if let Some(recovery) = self.return_sync.as_mut().filter(|r| matches!(r.phase, ReturnPhase::AwaitSource { .. })) {
                let Some(queued_at) = queued_at else { return vec![]; };
                if !idr || !matches!(crate::screen::recovery_access_unit(codec, &data, origin),
                    crate::screen::RecoveryAccessUnit::Sync) { return vec![]; }
                // A source IDR can still be encoded as a delta after composition.
                c.request_output_sync();
                recovery.phase = ReturnPhase::AwaitEncoder { first_pts: pts, queued_at, retry: None };
            }
            // Codec-specific data was supplied at decoder configuration time.
            match c.queue(&data,pts) {Ok(())=>{
                if self.origins.len() == 256 { self.origins.pop_front(); }
                self.origins.push_back((pts, origin, queued_at));
                // Idle pages may resume after arbitrarily long silence. Give the asynchronous
                // codec a fresh output deadline instead of treating the old idle time as a stall.
                if self.produced>0 && self.last_input.elapsed()>=std::time::Duration::from_millis(500) {self.progress=std::time::Instant::now();}
                self.waiting=false;self.submitted+=1;self.last_input=std::time::Instant::now();return self.poll();
            },Err(e)=>{
                if self.fail(e) || self.viewport_projection.is_some() { return vec![]; }
            }}
        }
        if self.waiting {
            if !idr {return vec![];}
            // The first decodable picture selected passthrough. Only the
            // sender can tell whether this IDR was written on the current grant.
            self.return_sync = None;
            self.waiting=false;
            if has_vps && has_sps && has_pps { return vec![Unit{pts,data,codec,origin,queued_at,transcoded:false,viewport_content:self.viewport_content}]; }
            if configured.is_empty() { configured = self.configuration(); }
            configured.extend(data);
            return vec![Unit{pts,data:configured,codec,origin,queued_at,transcoded:false,viewport_content:self.viewport_content}];
        }
        vec![Unit{pts,data,codec,origin,queued_at,transcoded:false,viewport_content:self.viewport_content}]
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
    fn request_output_sync(&mut self) {
        crate::with_env(|env| env.call_method(self.bridge.as_obj(), "requestOutputSync", "()V", &[]).map(|_| ()));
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
                const HEADER: usize = 24;
                if bytes.len() <= HEADER || bytes.len()>16*1024*1024 {return Err(jni::errors::Error::NullPtr("encoded AU bounds"));}
                let read = |at| i32::from_le_bytes(bytes[at..at+4].try_into().unwrap());
                let rect = Rect { x: read(8), y: read(12), w: read(16), h: read(20) };
                units.push(Unit {
                    pts: u64::from_le_bytes(bytes[..8].try_into().unwrap()), data: bytes[HEADER..].to_vec(),
                    codec: self.output, origin: FrameOrigin::Unknown, queued_at: None, transcoded: true,
                    viewport_content: (rect.w > 0 && rect.h > 0).then_some(rect),
                });
            }Ok(units)
        }).ok_or_else(||io::Error::other("MediaCodec drain failed"))
    }
}
impl Drop for JavaCodec {fn drop(&mut self){let _=crate::with_env(|env|env.call_method(self.bridge.as_obj(),"close","()V",&[]).map(|_|()));}}
pub fn hardware_factory()->Factory {Box::new(|codec,output,(w,h),(tw,th),fps,csd,composition| {
    let listener=crate::TRANSCODER_BRIDGE.read().clone().ok_or_else(||io::Error::other("no codec provider"))?;
    crate::with_env(|env| {
        let bytes=env.byte_array_from_slice(csd)?;
        let viewport = env.new_int_array(if composition.is_some() { 5 } else { 0 })?;
        if let Some(Composition { view, fill }) = composition {
            env.set_int_array_region(&viewport, 0, &[view.x, view.y, view.w, view.h, i32::from(fill)])?;
        }
        let obj=env.call_method(listener.as_obj(),"createCarWithTranscoder","(ZZIIIII[B[I)Lio/github/hypercar/core/CarWithHevcTranscoder;",&[(codec == VideoCodec::Hevc).into(),(output == VideoCodec::Hevc).into(),(w as i32).into(),(h as i32).into(),(tw as i32).into(),(th as i32).into(),(fps as i32).into(),(&bytes).into(),(&viewport).into()])?.l()?;
        let result=env.new_global_ref(&obj)?;env.delete_local_ref(obj)?;env.delete_local_ref(bytes)?;env.delete_local_ref(viewport)?;
        Ok(Box::new(JavaCodec{bridge:result,output}) as Box<dyn Codec>)
    }).ok_or_else(||io::Error::other("hardware codec pair unavailable or configure failed"))
})}

#[cfg(test)] mod tests {
    use super::*;
    use std::sync::{Arc,atomic::{AtomicUsize,Ordering}};
    #[tokio::test(start_paused = true)]
    async fn main_screen_return_waits_for_source_then_encoder_sync_without_restarting_hardware() {
        #[derive(Default)]
        struct Hardware { inputs: Vec<u64>, outputs: Vec<Unit>, requests: usize }
        struct Active(Arc<parking_lot::Mutex<Hardware>>);
        impl Codec for Active {
            fn queue(&mut self, _: &[u8], pts: u64) -> io::Result<()> {
                self.0.lock().inputs.push(pts);
                Ok(())
            }
            fn drain(&mut self) -> io::Result<Vec<Unit>> { Ok(std::mem::take(&mut self.0.lock().outputs)) }
            fn request_output_sync(&mut self) { self.0.lock().requests += 1; }
        }
        let hw = Arc::new(parking_lot::Mutex::new(Hardware::default()));
        let mut handle = Some(Active(hw.clone()));
        let mut router = Router::new(true, 30, Box::new(move |_, _, _, _, _, _, _| {
            Ok(Box::new(handle.take().expect("must reuse the decoder and encoder")))
        }));
        router.set_target(Some((1280, 800)), None);
        let input = |router: &mut Router, grant, pts, sync, origin| router.input_at(false, pts, avc(sync),
            VideoCodec::H264, origin, Some(tokio::time::Instant::now()), Some((41, grant)));
        let output = |pts, sync| Unit {
            pts, codec: VideoCodec::H264, data: avc(sync), origin: FrameOrigin::Unknown,
            queued_at: None, transcoded: true, viewport_content: None,
        };
        // The first grant opens hardware. Its first real IDR must count even
        // when another source picture is queued before any output is ready.
        assert!(input(&mut router, 1, 1, true, FrameOrigin::Live).is_empty());
        assert!(input(&mut router, 1, 2, false, FrameOrigin::Live).is_empty());
        assert_eq!(hw.lock().inputs, [1, 2]);
        assert_eq!(hw.lock().requests, 1);
        router.resume_target(router.target, router.display_max_fps);
        assert!(input(&mut router, 2, 4, false, FrameOrigin::Live).is_empty());
        assert!(input(&mut router, 2, 5, true, FrameOrigin::Cached).is_empty());
        hw.lock().outputs.push(output(1, true));
        assert!(router.poll().is_empty());
        assert_eq!(hw.lock().inputs, [1, 2]);
        assert_eq!(hw.lock().requests, 1);
        assert_eq!(router.take_return_retry(), None);
        tokio::time::advance(std::time::Duration::from_secs(1)).await;
        assert!(input(&mut router, 2, 5, false, FrameOrigin::Live).is_empty());
        assert_eq!(router.take_return_retry(), Some(2));
        assert_eq!(router.take_return_retry(), None);

        assert!(input(&mut router, 2, 6, true, FrameOrigin::Live).is_empty());
        assert_eq!(hw.lock().requests, 2);
        // A pre-return callback consumed the first encoder request. Even a
        // live delta produced from the new source IDR cannot start playback.
        hw.lock().outputs.extend([output(2, true), output(6, false)]);
        assert!(router.poll().is_empty());
        assert_eq!(hw.lock().requests, 3);
        hw.lock().outputs.push(output(7, true));
        let resumed = input(&mut router, 2, 7, false, FrameOrigin::Live);
        assert_eq!(resumed[0].pts, 7);
        assert_eq!(hw.lock().inputs, [1, 2, 6, 7]);
        assert_eq!(hw.lock().requests, 3);
        assert!(input(&mut router, 4, 8, false, FrameOrigin::Live).is_empty());
        assert!(input(&mut router, 4, 9, true, FrameOrigin::Live).is_empty());
        assert_eq!(hw.lock().inputs, [1, 2, 6, 7, 9]);
        assert_eq!(hw.lock().requests, 4);
    }

    #[tokio::test(start_paused = true)]
    async fn main_screen_return_retries_before_first_idr_then_stops_for_passthrough() {
        let (mut router, _) = router(true, false);
        router.set_target(Some((1920, 1080)), None);
        let input = |router: &mut Router, pts, data| router.input_at(false, pts, data,
            VideoCodec::H264, FrameOrigin::Live, Some(tokio::time::Instant::now()), Some((41, 2)));
        let delta = || vec![0, 0, 0, 1, 0x41, 0x80];
        // The first RESET produced only deltas. Neither the sender nor a codec sees them.
        assert!(input(&mut router, 1, delta()).is_empty());
        tokio::time::advance(std::time::Duration::from_millis(999)).await;
        assert!(input(&mut router, 2, delta()).is_empty());
        assert_eq!(router.take_return_retry(), None);
        tokio::time::advance(std::time::Duration::from_millis(1)).await;
        assert!(input(&mut router, 3, delta()).is_empty());
        assert_eq!(router.take_return_retry(), Some(2));
        assert_eq!(router.take_return_retry(), None);

        let first = input(&mut router, 4, avc(true));
        assert_eq!(first[0].pts, 4);
        assert!(!first[0].transcoded);
        tokio::time::advance(std::time::Duration::from_secs(1)).await;
        assert_eq!(input(&mut router, 5, delta())[0].pts, 5);
        assert_eq!(router.take_return_retry(), None);
    }

    #[tokio::test(start_paused = true)]
    async fn main_screen_return_cold_retry_tracks_the_current_connection_and_grant() {
        let (mut router, _) = router(true, false);
        router.set_target(Some((1280, 800)), None);
        let delta = |router: &mut Router, transport| router.input_at(false, 1, avc(false),
            VideoCodec::H264, FrameOrigin::Live, Some(tokio::time::Instant::now()), transport);
        for transport in [None, Some((41, 1)), Some((42, 1)), Some((42, 2))] {
            assert!(delta(&mut router, transport).is_empty());
            assert_eq!(router.take_return_retry(), None);
            tokio::time::advance(std::time::Duration::from_secs(1)).await;
        }
        assert!(delta(&mut router, Some((42, 2))).is_empty());
        assert_eq!(router.take_return_retry(), Some(2));
        router.pause();
        tokio::time::advance(std::time::Duration::from_secs(1)).await;
        assert_eq!(router.take_return_retry(), None);
    }

    #[test]
    fn main_screen_return_leaves_passthrough_to_the_sender() {
        let (mut router, opens) = router(true, false);
        router.set_target(Some((1920, 1080)), None);
        assert!(!router.input(false, 1, avc(true), VideoCodec::H264, FrameOrigin::Live)[0].transcoded);
        let delta = router.input_at(false, 2, avc(false), VideoCodec::H264, FrameOrigin::Live,
            Some(tokio::time::Instant::now()), Some((41, 2)));
        assert_eq!(delta[0].pts, 2);
        assert_eq!(opens.load(Ordering::Relaxed), 0);
        assert!(router.return_sync.is_none());
    }

    #[test]
    fn outback_codec_receives_the_whole_allowed_area_for_decoder_based_fit() {
        let projection = ViewportProjection { canvas: (1080, 1920), fit_only: false, view: Rect { x: 0, y: 308, w: 1080, h: 1172 } };
        let fit = projection.content((1920, 1080));
        let mut router = Router::new(true, 60, Box::new(move |_, output, source, target, _, _, rect| {
            assert_eq!(source, (1920, 1080));
            assert_eq!(target, projection.canvas);
            assert_eq!(rect, Some(Composition { view: projection.view, fill: false }));
            Ok(Box::new(FakeViewport(Fake { output, fail: false, pending: vec![] }, fit)))
        }));
        router.set_viewport_projection(Some(projection));
        let frames = router.input(false, 1, avc(true), VideoCodec::H264, FrameOrigin::Live);
        assert_eq!(router.output_size(), Some(projection.canvas));
        assert_eq!(frames[0].viewport_content, Some(fit));
    }

    #[test]
    fn composed_output_does_not_send_a_late_picture_or_its_dependents_after_crop_changed() {
        struct Batch(Vec<Unit>);
        impl Codec for Batch {
            fn queue(&mut self, _: &[u8], _: u64) -> io::Result<()> { Ok(()) }
            fn drain(&mut self) -> io::Result<Vec<Unit>> { Ok(std::mem::take(&mut self.0)) }
        }
        let view = Rect { x: 10, y: 4, w: 2860, h: 836 };
        let old = Rect { x: 251, y: 4, w: 2377, h: 836 };
        let picture = |pts, viewport_content, sync| Unit {
            pts, codec: VideoCodec::H264, data: avc(sync), origin: FrameOrigin::Live,
            queued_at: None, transcoded: true, viewport_content: Some(viewport_content),
        };
        let mut router = Router::new(true, 60, Box::new(|_, _, _, _, _, _, _| unreachable!()));
        router.set_viewport_projection(Some(ViewportProjection { canvas: (2880, 960), fit_only: false, view }));
        router.active = Some(Box::new(Batch(vec![
            picture(10, old, true), picture(30, view, false), picture(20, old, false),
            picture(40, view, false), picture(50, old, true),
        ])));
        assert_eq!(router.poll().iter().map(|unit| (unit.pts, unit.viewport_content)).collect::<Vec<_>>(),
            [(10, Some(old)), (30, Some(view)), (50, Some(old))]);
        router.pause();
        router.active = Some(Box::new(Batch(vec![picture(5, view, true)])));
        assert_eq!(router.poll()[0].pts, 5);
    }

    #[test]
    fn carwith_id9_uses_a_matching_confirmed_logical_canvas_to_fill_the_safe_area() {
        let view = Rect { x: 10, y: 4, w: 2860, h: 836 };
        let projection = ViewportProjection { canvas: (2880, 960), fit_only: false, view };
        let mut router = Router::new(true, 60, Box::new(move |_, output, source, target, _, _, composition| {
            assert_ne!(source, (2560, 748));
            assert_eq!(target, projection.canvas);
            assert_eq!(composition, Some(Composition { view, fill: true }));
            Ok(Box::new(FakeViewport(Fake { output, fail: false, pending: vec![] }, view)))
        }));
        router.set_viewport_projection(Some(projection));
        assert!(!router.set_source_canvas((2560, 748)));
        let frames = router.input(true, 1, avc(true), VideoCodec::H264, FrameOrigin::Live);
        assert_eq!(frames[0].viewport_content, Some(view));
        assert!(router.set_source_canvas((0, 0)));
        assert_eq!(router.source_canvas, None);
        router.reset_source();
        assert_eq!(router.source_canvas, None);
    }
    #[test]
    fn viewport_codec_failure_retries_once_with_smaller_composed_canvas() {
        for runtime_failure in [false, true] {
            let projection = ViewportProjection { canvas: (1920, 960), fit_only: false, view: Rect { x: 40, y: 32, w: 1840, h: 896 } };
            let opens = Arc::new(AtomicUsize::new(0));
            let count = opens.clone();
            let mut router = Router::new(true, 60, Box::new(move |_, output, _, target, _, _, rect| {
                assert!(rect.is_some());
                let first = count.fetch_add(1, Ordering::SeqCst) == 0;
                if first && !runtime_failure { return Err(io::Error::other("cannot open full canvas")); }
                if !first {
                    assert_eq!(target, (1440, 720));
                    assert_eq!(rect.unwrap().view.y, 24);
                }
                Ok(Box::new(FakeViewport(Fake { output, fail: first, pending: vec![] }, rect.unwrap().view)))
            }));
            router.set_viewport_projection(Some(projection));
            assert!(router.input(false, 1, avc(true), VideoCodec::H264, FrameOrigin::Live).is_empty());
            assert!(router.input(false, 2, avc(false), VideoCodec::H264, FrameOrigin::Live).is_empty());
            let resumed = router.input(false, 3, avc(true), VideoCodec::H264, FrameOrigin::Live);
            assert!(resumed.first().is_some_and(|unit| unit.transcoded));
            assert_eq!(router.output_size(), Some((1440, 720)));
            assert_eq!(resumed[0].viewport_content.unwrap().y, 24);
            assert_eq!(opens.load(Ordering::SeqCst), 2);
        }
    }
    #[test]
    fn unavailable_viewport_stops_retrying_and_withholds_uncomposed_frames() {
        for hevc_allowed in [false, true] {
            let opens = Arc::new(AtomicUsize::new(0));
            let count = opens.clone();
            let mut router = Router::new(true, 60, Box::new(move |_, _, _, _, _, _, _| {
                count.fetch_add(1, Ordering::SeqCst);
                Err(io::Error::other("no hardware encoder"))
            }));
            router.set_viewport_projection(Some(ViewportProjection {
                canvas: (1920, 960), fit_only: false, view: Rect { x: 40, y: 32, w: 1840, h: 896 },
            }));
            let budget = if hevc_allowed { 4 } else { 2 };
            for pts in 1..=6 {
                assert!(router.input(hevc_allowed, pts, avc(true), VideoCodec::H264, FrameOrigin::Live).is_empty());
                assert_eq!(router.viewport_failed(), pts >= budget as u64);
            }
            assert_eq!(opens.load(Ordering::SeqCst), budget);
        }
    }

    #[test]
    fn viewport_can_fall_back_from_hevc_to_avc_at_the_same_size() {
        for runtime_failure in [false, true] {
            let attempts = Arc::new(parking_lot::Mutex::new(Vec::new()));
            let opened = attempts.clone();
            let mut router = Router::new(true, 60, Box::new(move |_, output, _, target, _, _, rect| {
                assert!(rect.is_some());
                opened.lock().push((output, target));
                if output == VideoCodec::Hevc && !runtime_failure { return Err(io::Error::other("no HEVC encoder")); }
                Ok(Box::new(FakeViewport(Fake { output, fail: output == VideoCodec::Hevc, pending: vec![] }, rect.unwrap().view)))
            }));
            let canvas = (1920, 960);
            router.set_viewport_projection(Some(ViewportProjection {
                canvas, fit_only: false, view: Rect { x: 40, y: 32, w: 1840, h: 896 },
            }));
            assert!(router.input(true, 1, avc(true), VideoCodec::H264, FrameOrigin::Live).is_empty());
            assert!(router.input(true, 2, avc(false), VideoCodec::H264, FrameOrigin::Live).is_empty());
            let resumed = router.input(true, 3, avc(true), VideoCodec::H264, FrameOrigin::Live);
            assert!(resumed.first().is_some_and(|unit| unit.transcoded && unit.codec == VideoCodec::H264));
            assert_eq!(*attempts.lock(), [(VideoCodec::Hevc, canvas), (VideoCodec::H264, canvas)]);
        }
    }

    const SPS:&[u8]=&[0x67,0x42,0xc0,0x28,0xda,0x01,0xe0,0x08,0x9f,0x97,1,1,1,2];
    const SPS_720: &[u8] = &[0x67,0x42,0x0,0x28,0xf4,0x3,0xc0,0x2d,0xc8];
    const SPS_744: &[u8] = &[0x67,0x42,0x0,0x28,0xf4,0x1,0x40,0xb,0xff,0x2a];
    fn avc(idr:bool)->Vec<u8> { avc_with_sps(SPS,idr) }
    fn avc_with_sps(sps:&[u8],idr:bool)->Vec<u8> {let mut v=vec![0,0,0,1];v.extend(sps);v.extend([0,0,0,1,0x68,1,0,0,0,1,if idr{0x65}else{0x41},0x80]);v}
    struct Fake {output:VideoCodec,fail:bool,pending:Vec<Unit>}
    impl Codec for Fake {
        fn queue(&mut self,_:&[u8],pts:u64)->io::Result<()> {if self.fail {return Err(io::Error::other("hardware failed"));}self.pending.push(Unit{pts,data:vec![],codec:self.output,origin:FrameOrigin::Unknown,queued_at:None,transcoded:true,viewport_content:None});Ok(())}
        fn drain(&mut self)->io::Result<Vec<Unit>> {Ok(std::mem::take(&mut self.pending))}
    }
    struct FakeViewport(Fake, Rect);
    impl Codec for FakeViewport {
        fn queue(&mut self, data: &[u8], pts: u64) -> io::Result<()> { self.0.queue(data, pts) }
        fn drain(&mut self) -> io::Result<Vec<Unit>> {
            let mut units = self.0.drain()?;
            for unit in &mut units { unit.viewport_content = Some(self.1); }
            Ok(units)
        }
    }
    fn router(enabled:bool,fail:bool)->(Router,Arc<AtomicUsize>) {let n=Arc::new(AtomicUsize::new(0));let count=n.clone();(Router::new(enabled,60,Box::new(move|_,output,source,_,_,_, _|{assert_eq!(source,(1920,1080));count.fetch_add(1,Ordering::SeqCst);Ok(Box::new(Fake{output,fail,pending:vec![]}))})),n)}
    #[test] fn priority_and_receiver_gate_hardware_creation() {for (on,allowed) in [(false,true),(true,false)] {let(mut r,n)=router(on,false);assert_eq!(r.input(allowed,1,avc(true),VideoCodec::H264,FrameOrigin::Live)[0].codec,VideoCodec::H264);assert_eq!(n.load(Ordering::SeqCst),0);}}

    #[test]
    fn force_fill_does_not_downscale_an_already_covering_passthrough_source() {
        for force in [false, true] {
            let (mut router, attempts) = router(true, false);
            router.force_fill = force;
            router.set_target(Some((1280, 720)), Some(30));
            let frames = router.input(false, 1, avc(true), VideoCodec::H264, FrameOrigin::Live);
            assert!(!frames[0].transcoded);
            assert_eq!(attempts.load(Ordering::SeqCst), 0);
        }
    }

    #[test]
    fn cutout_fit_overrides_logical_canvas_and_forced_stretch_even_on_retry() {
        use crate::display_layout::{self, ViewAreas, ProjectionArea};
        for (draw_outside, force_fill) in [(false, false), (false, true), (true, true)] {
            let info = display_layout::tests::cutout_display(draw_outside);
            let pipeline = Arc::new(parking_lot::Mutex::new(crate::pipeline::Pipeline::new()));
            let areas = ViewAreas::new(&info, 1896, 554, Some("Main"), true, false)
                .with_projection_pipeline(pipeline.clone(), Some(ProjectionArea::Safe));
            areas.publish_initial(&display_layout::read(&info, 1896, 554, Some("Main")).unwrap());
            let projection = pipeline.lock().viewport_projection.unwrap();
            let mut router = Router::new(true, 30, Box::new(move |_, output, _, target, _, _, composition| {
                let composition = composition.unwrap();
                assert!(!composition.fill);
                if target == (1896, 554) {
                    assert_eq!(composition.view, Rect { x:0, y:7, w:1728, h:540 });
                    return Err(io::Error::other("retry on smaller canvas"));
                }
                assert_eq!(target, (1422, 414));
                assert_eq!(composition.view, Rect { x:0, y:6, w:1296, h:402 });
                let content = Rect { x:291, y:6, w:714, h:402 };
                Ok(Box::new(FakeViewport(Fake { output, fail:false, pending:vec![] }, content)))
            }));
            router.set_viewport_projection(Some(projection));
            router.force_fill = force_fill;
            router.set_source_canvas((1728, 540));
            assert!(router.input(false, 1, avc_with_sps(SPS_720, true), VideoCodec::H264, FrameOrigin::Live).is_empty());
            assert!(router.take_viewport_retry());
            let frames = router.input(false, 2, avc_with_sps(SPS_720, true), VideoCodec::H264, FrameOrigin::Live);
            assert!(frames[0].transcoded);
        }
    }

    #[test]
    fn force_fill_stretches_only_inside_the_permitted_view_and_reports_its_touch_rect() {
        let view = Rect { x: 10, y: 4, w: 2860, h: 836 };
        let projection = ViewportProjection { canvas: (2880, 960), fit_only: false, view };
        let mut router = Router::new(true, 60, Box::new(move |_, output, _, target, _, _, composition| {
            assert_eq!(target, projection.canvas);
            assert_eq!(composition, Some(Composition { view, fill: true }));
            Ok(Box::new(FakeViewport(Fake { output, fail: false, pending: vec![] }, view)))
        }));
        router.force_fill = true;
        router.set_viewport_projection(Some(projection));
        router.set_source_canvas((1920, 1080));
        let frames = router.input(false, 1, avc(true), VideoCodec::H264, FrameOrigin::Live);
        assert_eq!(frames[0].viewport_content, Some(view));
    }

    #[test]
    fn force_fill_drain_failure_retires_queued_output_and_ignores_late_same_pts() {
        #[derive(Default)]
        struct Worker { ready: Vec<Unit>, failed: bool }
        struct AsyncCodec(Arc<parking_lot::Mutex<Worker>>);
        impl Codec for AsyncCodec {
            fn queue(&mut self, _: &[u8], _: u64) -> io::Result<()> { Ok(()) }
            fn drain(&mut self) -> io::Result<Vec<Unit>> {
                let mut worker = self.0.lock();
                if worker.failed { return Err(io::Error::other("drain failed")); }
                Ok(std::mem::take(&mut worker.ready))
            }
        }
        let old = Arc::new(parking_lot::Mutex::new(Worker::default()));
        let new = Arc::new(parking_lot::Mutex::new(Worker::default()));
        let mut workers = [old.clone(), new.clone()].into_iter();
        let mut router = Router::new(true, 30, Box::new(move |_, _, _, _, _, _, _|
            Ok(Box::new(AsyncCodec(workers.next().expect("no repeated open within one round"))))));
        router.force_fill = true;
        router.set_target(Some((2560, 1440)), Some(30));
        let encoded = |tag| Unit { pts: 7, data: vec![tag], codec: VideoCodec::H264,
            origin: FrameOrigin::Unknown, queued_at: None, transcoded: true, viewport_content: None };
        old.lock().ready.push(encoded(1));
        let mut pending = VecDeque::from(router.input(false, 7, avc(true), VideoCodec::H264, FrameOrigin::Live));
        assert_eq!(pending.len(), 1);
        // The timer drains the worker again before the pump sends its previous batch.
        old.lock().failed = true;
        pending.extend(router.poll());
        assert!(router.retire_failed_output(&mut pending));
        assert!(pending.is_empty());
        assert!(!router.retire_failed_output(&mut pending));
        old.lock().ready.push(encoded(2));
        assert!(router.poll().is_empty());
        assert!(router.input(false, 8, avc(false), VideoCodec::H264, FrameOrigin::Live).is_empty());
        let direct = router.input(false, 9, avc(true), VideoCodec::H264, FrameOrigin::Live);
        assert_eq!(direct[0].data, avc(true));
        assert!(!direct[0].transcoded);
        router.reset_source();
        new.lock().ready.push(encoded(3));
        let current = router.input(false, 7, avc(true), VideoCodec::H264, FrameOrigin::Live);
        assert_eq!(current[0].data, vec![3]);
        assert_eq!(current[0].origin, FrameOrigin::Live);
    }

    #[test]
    fn force_fill_queue_failure_keeps_immediate_source_idr() {
        let (mut router, _) = router(true, false);
        router.force_fill = true;
        router.set_target(Some((2560, 1440)), None);
        assert!(router.input(false, 1, avc(true), VideoCodec::H264, FrameOrigin::Live)[0].transcoded);
        router.active = Some(Box::new(Fake { output: VideoCodec::H264, fail: true, pending: vec![] }));
        let mut pending = VecDeque::from(router.input(false, 2, avc(true), VideoCodec::H264, FrameOrigin::Live));
        assert!(router.retire_failed_output(&mut pending));
        assert_eq!(pending.len(), 1);
        assert_eq!(pending[0].data, avc(true));
        assert!(!pending[0].transcoded);
    }

    #[test]
    fn force_fill_running_encoder_failure_falls_back_only_on_a_fresh_source_idr() {
        let (mut router, attempts) = router(true, false);
        router.force_fill = true;
        router.set_target(Some((2560, 1440)), Some(30));
        assert!(router.input(false, 1, avc(true), VideoCodec::H264, FrameOrigin::Live)[0].transcoded);
        assert_eq!(router.output_size(), Some((2560, 1440)));
        router.fail("encoder lost");
        assert_eq!(router.output_size(), None);
        assert!(router.input(false, 2, avc(false), VideoCodec::H264, FrameOrigin::Live).is_empty());
        let frames = router.input(false, 3, avc(true), VideoCodec::H264, FrameOrigin::Live);
        assert!(!frames[0].transcoded);
        assert_eq!(frames[0].data, avc(true));
        assert_eq!(attempts.load(Ordering::SeqCst), 1);
    }

    #[test]
    fn force_fill_keeps_matching_avc_canvas_passthrough() {
        let (mut router, attempts) = router(true, false);
        router.force_fill = true;
        router.set_target(Some((1920, 1080)), Some(30));
        router.set_source_fps(Some(60));
        let frames = router.input(false, 1, avc(true), VideoCodec::H264, FrameOrigin::Live);
        assert_eq!(frames[0].data, avc(true));
        assert!(!frames[0].transcoded);
        assert_eq!(attempts.load(Ordering::SeqCst), 0);
    }

    #[test]
    fn force_fill_overrides_only_output_size_and_preserves_source_budget() {
        let mut router = Router::for_carwith_profile(Some("bmw_id85"), 60,
            Box::new(|_, output, source, target, fps, _, _| {
                assert_eq!((source, target, fps), ((2560, 744), (2736, 800), 30));
                Ok(Box::new(Fake { output, fail: false, pending: vec![] }))
            }));
        router.source_max_edge = Some(1920);
        router.set_target(Some((2736, 800)), Some(60));
        for budget in [None, Some(CarWithSourceBudget { size: (1920, 560), fps: 30, limited: true })] {
            router.set_source_budget(budget);
            router.force_fill = false;
            assert_eq!(router.output_canvas((1920, 560)), (1920, 560));
            router.force_fill = true;
            assert_eq!(router.output_canvas((1920, 560)), (2736, 800));
            assert_eq!(router.target_fps(), 30);
        }
        let frames = router.input(false, 1, avc_with_sps(SPS_744, true), VideoCodec::H264, FrameOrigin::Live);
        assert!(frames[0].transcoded);
        router.set_target(None, None);
        assert_eq!(router.output_canvas((1920, 560)), (1920, 560));
    }

    #[test]
    fn force_fill_failure_keeps_original_stream_until_target_changes() {
        let (mut router, attempts) = router(true, true);
        router.force_fill = true;
        router.set_source_budget(Some(CarWithSourceBudget { size: (1920, 1080), fps: 30, limited: true }));
        router.set_target(Some((2560, 1440)), Some(60));
        for pts in 1..=2 {
            let frames = router.input(false, pts, avc(true), VideoCodec::H264, FrameOrigin::Live);
            assert_eq!(frames[0].data, avc(true));
            assert!(!frames[0].transcoded);
        }
        assert_eq!(attempts.load(Ordering::SeqCst), 1);
    }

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
    fn missing_ack_keeps_passthrough_with_a_phone_budget() {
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
                assert_eq!(units.len(), 1);
                assert!(!units[0].transcoded);
            }
            assert_eq!(opens.load(Ordering::SeqCst), 0);
        }
    }

    #[test]
    fn negotiated_sixty_fps_stays_in_passthrough_during_faster_arrivals() {
        let mut router = Router::for_carwith_profile(Some("bmw_id85"), 60,
            Box::new(|_, _, _, _, _, _, _| panic!("ingress jitter must not start a transcoder")));
        router.set_target(Some((1920, 1080)), Some(60));
        router.set_source_fps(Some(60));
        for index in 0..180 {
            let delay = 40_000_u64.saturating_sub(index * 550);
            let pts = 1_000_000 + index * 1_000_000 / 75 + delay;
            let units = router.input(false, pts, avc(index % 30 == 0),
                VideoCodec::H264, FrameOrigin::Live);
            assert_eq!(units.len(), 1, "frame {index}");
            assert!(!units[0].transcoded, "frame {index}");
        }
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
                assert_eq!(frames.len(), 1);
                assert!(!frames[0].transcoded);
                assert_eq!(frames[0].codec, VideoCodec::H264);
            }
        }
    }

    #[test]
    fn constrained_avc_async_startup_failure_tries_hevc_at_the_next_idr_once() {
        struct FailingStartup;
        impl Codec for FailingStartup {
            fn queue(&mut self, _: &[u8], _: u64) -> io::Result<()> { Ok(()) }
            fn drain(&mut self) -> io::Result<Vec<Unit>> { Err(io::Error::other("AVC configure failed")) }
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
            assert!(router.input(true, 1_016_667, avc(false), codec, live).is_empty());
            assert_eq!(opens.load(Ordering::SeqCst), 1, "the dropped references require a fresh IDR");

            let alternate = router.input(true, 1_033_334, avc(true), codec, live);
            assert_eq!(alternate.len(), usize::from(hevc_available));
            for pts in [1_050_000, 1_066_667] {
                let frames = router.input(true, pts, avc(true), codec, live);
                assert_eq!(frames.len(), 1);
                assert_eq!(frames[0].transcoded, hevc_available);
                assert_eq!(frames[0].codec, if hevc_available { VideoCodec::Hevc } else { VideoCodec::H264 });
            }
            assert_eq!(opens.load(Ordering::SeqCst), 2, "no loop after exhausting both encoders");
        }
    }

    #[test]
    fn resize_failure_falls_back_to_compatible_video_regardless_of_source_fps() {
        for source_fps in [Some(30), Some(60), None] {
            let (mut router, opens) = router(true, true);
            router.source_max_edge = Some(1920);
            router.set_target(Some((2736, 800)), Some(30));
            router.set_source_fps(source_fps);
            let frame = avc(true);
            let output = router.input(false, 10, frame.clone(), VideoCodec::H264, FrameOrigin::Live);
            assert_eq!(opens.load(Ordering::SeqCst), 1);
            assert_eq!(output[0].data, frame);
            assert!(!output[0].transcoded);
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
    fn passthrough_preserves_frames_regardless_of_rate_hints_across_reconnects() {
        let mut router = Router::for_carwith_profile(Some("bmw_id85"), 30,
            Box::new(|_, _, _, _, _, _, _| panic!("FPS must not start a transcoder")));
        for (target, receiver) in [
            (Some((1920, 1080)), Some(60)),
            (Some((1920, 1080)), Some(24)),
            (Some((1920, 1080)), None),
            (None, None),
        ] {
            router.reset_source();
            router.set_target(target, receiver);
            for (index, ack) in [None, Some(30), Some(60)].into_iter().enumerate() {
                router.set_source_fps(ack);
                let pts = 1_000_000 + index as u64 * 16_667;
                let frame = avc(index == 0);
                let output = router.input(false, pts, frame.clone(), VideoCodec::H264, FrameOrigin::Live);
                assert_eq!(output.len(), 1);
                assert_eq!((output[0].pts, &output[0].data), (pts, &frame));
                assert!(!output[0].transcoded);
            }
        }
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
                self.0.push(Unit { pts, data: vec![], codec: VideoCodec::Hevc, origin: FrameOrigin::Unknown, queued_at: None, transcoded: true, viewport_content: None });
                Ok(())
            }
            fn drain(&mut self) -> io::Result<Vec<Unit>> {
                Ok(if self.0.len() >= 2 { vec![self.0.remove(0)] } else { vec![] })
            }
        }
        let mut router = Router::new(true, 30, Box::new(|_, _, _, _, _, _, _| Ok(Box::new(DelayedCodec(vec![])))));
        assert!(router.input(true, 10, avc(true), VideoCodec::H264, FrameOrigin::Cached).is_empty());
        let before_return = tokio::time::Instant::now() - std::time::Duration::from_millis(20);
        let cached = router.input_at(true, 20, avc(false), VideoCodec::H264, FrameOrigin::Live, Some(before_return), None);
        assert_eq!((cached[0].pts, cached[0].origin), (10, FrameOrigin::Cached));
        let live = router.input(true, 30, avc(false), VideoCodec::H264, FrameOrigin::Live);
        assert_eq!((live[0].pts, live[0].origin), (20, FrameOrigin::Live));
        assert_eq!(live[0].queued_at, Some(before_return));
        let ambiguous = router.input(true, 30, avc(false), VideoCodec::H264, FrameOrigin::Cached);
        assert_eq!(ambiguous[0].origin, FrameOrigin::Unknown);
    }

    #[test] fn parameter_change_rebuilds_only_at_next_keyframe() {let(mut r,n)=router(true,false);r.input(true,1,avc(true),VideoCodec::H264,FrameOrigin::Live);let mut changed=avc(false);let at=changed.windows(2).position(|v|v==[0x68,1]).unwrap();changed[at+1]=2;assert!(r.input(true,2,changed,VideoCodec::H264,FrameOrigin::Live).is_empty());assert_eq!(n.load(Ordering::SeqCst),1);r.input(true,3,avc(true),VideoCodec::H264,FrameOrigin::Live);assert_eq!(n.load(Ordering::SeqCst),2);}
}
