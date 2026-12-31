//! Per-engine diagnostic facts. None of these facts confirms receiver display or speaker output.
use std::sync::atomic::{AtomicU64, Ordering};

static NEXT: AtomicU64 = AtomicU64::new(1);

#[derive(Clone, Debug, serde::Serialize)]
pub struct VideoFormat { pub width: u32, pub height: u32, pub codec: &'static str }

#[derive(Clone, Copy, Debug, PartialEq, Eq, serde::Serialize)]
#[serde(rename_all = "snake_case")]
pub enum VideoOutputMode { Passthrough, Transcoded, SelfDrawn }

#[derive(Clone, Debug)]
pub(crate) struct MainVideoConnection {
    pub id: u64,
    pub resource_grant: Option<(std::sync::Arc<parking_lot::Mutex<crate::modes::Modes>>, u64)>,
}

#[derive(Clone, Copy, Debug)]
pub(crate) struct RejectedAudioRecovery {
    pub retired: crate::audio_diagnostics::ClockTarget,
    pub cleanup_stream: Option<i64>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct PendingAacReplacement {
    pub active: crate::audio_diagnostics::ClockTarget,
    pub stream: i64,
    pub after_switch: bool,
}

impl PendingAacReplacement {
    pub(crate) fn after_switch(self) -> Self {
        Self {
            active: crate::audio_diagnostics::ClockTarget { stream_id: self.stream, ..self.active },
            stream: self.active.stream_id,
            after_switch: true,
        }
    }
}

// Only the AIBox bootstrap enables this diagnostic. An RTSP ACK, a TCP
// write and receiver-reported FPS are three different observations.
#[derive(Clone, Debug)]
pub(crate) struct AiBoxDiagnostics {
    pub hint: &'static str,
    pub feedback: Option<(crate::video_feedback::FeedbackTarget, &'static str, Option<f64>)>,
}

#[derive(Clone, Debug, serde::Serialize)]
pub struct Pipeline {
    #[serde(skip)]
    pub(crate) aibox: Option<AiBoxDiagnostics>,
    pub video_requested_fps: u32,
    pub display_max_fps: Option<u32>,
    /// Main video frame writes per second in the most recent sampling window.
    pub video_actual_fps: Option<f64>,
    pub display_size: Option<(u32,u32)>,
    pub video_format: Option<VideoFormat>,
    /// Processing used by the latest frame written on the current main connection.
    pub video_output_mode: Option<VideoOutputMode>,
    pub video_projection_failed: bool,
    /// Dimensions in the current sender's last successfully written VideoConfig header.
    #[serde(skip)]
    pub screen_config_size: Option<(u32,u32)>,
    #[serde(skip)]
    pub viewport_projection: Option<crate::display_layout::ViewportProjection>,
    #[serde(skip)]
    pub viewport_revision: u64,
    #[serde(skip)]
    pub(crate) external_video_epoch: u64,
    #[serde(skip)]
    pub viewport_presented: Option<crate::display_layout::Rect>,
    #[serde(skip)]
    pub(crate) screen_config_generation: u64,
    #[serde(skip)]
    pub(crate) touch_modes: std::sync::Weak<parking_lot::Mutex<crate::modes::Modes>>,
    pub generation: u64,
    pub snapshot_sequence: u64,
    pub control_ready: bool,
    #[serde(skip)]
    pub control_trace_id: Option<u64>,
    #[serde(skip)]
    pub(crate) m2pro_verified: bool,
    pub record_accepted: bool,
    pub resources_accepted: bool,
    pub screen_setup_accepted: bool,
    pub video_channel_ready: bool,
    pub wifi_id: u64,
    pub wifi_iap2: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub(crate) bmw_track_hid: Option<crate::consumer_hid::TrackHid>,
    pub screen_owned: Option<bool>,
    pub video_stream: String,
    pub video_source_units: u64,
    pub video_frames_written: u64,
    /// Current main connection with a completed video frame write. Telemetry totals span connections.
    #[serde(skip)]
    pub(crate) main_video_connection: Option<MainVideoConnection>,
    #[serde(skip)]
    pub(crate) main_video_clock: Option<(u64, u64, u64)>,
    #[serde(skip)]
    pub(crate) main_video_projection_trace: Option<u64>,
    #[serde(skip)]
    pub(crate) screen_source: Option<std::sync::Weak<crate::carlife::CarLifeHub>>,
    #[serde(skip)]
    pub(crate) keyframe_trace: std::sync::Weak<crate::screen::keyframe::Trace>,
    pub audio_ready: bool,
    pub audio_codec: String,
    pub main_audio_stream_type: Option<i64>,
    #[serde(skip)]
    pub(crate) main_audio_feedback: Option<crate::audio_diagnostics::FeedbackSource>,
    #[serde(skip)]
    pub(crate) rejected_audio_recovery: Option<RejectedAudioRecovery>,
    #[serde(skip)]
    pub(crate) pending_aac_replacement: Option<PendingAacReplacement>,
    pub audio_kbps: u64,
    pub audio_packets_written: u64,
    pub audio_signal_packets: u64,
    pub ui_requests: u64,
    pub screen_rebuilds: u64,
    pub timing: crate::timing::TimingDiagnostics,
    pub video_tcp: Option<crate::tcp_diagnostics::TcpSnapshot>,
    #[serde(skip)]
    pub(crate) source_cadence: Option<std::sync::Arc<parking_lot::Mutex<crate::carwith_source::SourceCadence>>>,
    // The sender owns the counter. An outstanding feedback request must not keep it alive.
    #[serde(skip)]
    pub(crate) main_video_writes: std::sync::Weak<AtomicU64>,
    // The instrument may remain active while the receiver borrows the main screen.
    #[serde(skip)]
    pub(crate) instrument_video: std::sync::Weak<crate::video_feedback::InstrumentTarget>,
    #[serde(skip)]
    retired_video_tcp: Option<crate::tcp_diagnostics::TcpSnapshot>,
}
impl Pipeline {
    pub(crate) fn retire_keyframe_trace(&mut self) {
        if let Some(trace) = std::mem::take(&mut self.keyframe_trace).upgrade() {
            trace.reset_token().cancel();
        }
    }

    pub(crate) fn retire_video_tcp(&mut self) {
        if let Some(stats) = &self.source_cadence { stats.lock().bind(None); }
        self.retire_keyframe_trace();
        self.main_video_connection = None;
        self.main_video_clock = None;
        self.main_video_projection_trace = None;
        self.main_video_writes = Default::default();
        self.video_output_mode = None;
        self.withdraw_viewport();
        self.set_screen_config_size(None);
        if let Some(sample) = self.video_tcp.take() { self.retired_video_tcp = Some(sample); }
    }

    pub(crate) fn last_video_tcp(&self) -> Option<&crate::tcp_diagnostics::TcpSnapshot> {
        self.video_tcp.as_ref().or(self.retired_video_tcp.as_ref())
    }
    pub(crate) fn observe_main_sender(&mut self, sender: Option<&crate::audio_out::AudioOut>) {
        self.rejected_audio_recovery = None;
        self.pending_aac_replacement = None;
        self.main_audio_stream_type = sender.map(crate::audio_out::AudioOut::stream_type);
        self.audio_codec = sender.map(crate::audio_out::AudioOut::codec_name).unwrap_or("").into();
        self.main_audio_feedback = sender.and_then(crate::audio_out::AudioOut::feedback_source);
    }

    /// Allocate the order under the same lock that protects the captured facts.
    pub(crate) fn snapshot(&mut self) -> Self {
        self.snapshot_sequence += 1;
        self.clone()
    }

    pub(crate) fn activation_snapshot(&mut self, stage: &str) -> Option<Self> {
        match stage {
            "RECORD" => self.record_accepted = true,
            "RESOURCES_ACCEPTED" => self.resources_accepted = true,
            "SCREEN_SETUP" => self.screen_setup_accepted = true,
            "VIDEO_CHANNEL_READY" => self.video_channel_ready = true,
            _ => return None,
        }
        Some(self.snapshot())
    }

    /// Missing observations, not inferred receiver requirements or a retry instruction.
    pub fn activation_gaps(&self) -> String {
        let mut gaps=Vec::new();
        if !self.control_ready {gaps.push("control");}
        if !self.record_accepted {gaps.push("RECORD");}
        if !self.resources_accepted {gaps.push("resources");}
        if self.wifi_iap2!="READY_TRANSPORT" {gaps.push("wifi_iap2_unconfirmed");}
        if self.screen_owned!=Some(true) {gaps.push("screen_ownership");}
        if !self.screen_setup_accepted {gaps.push("screen_SETUP");}
        if !self.video_channel_ready {gaps.push("video_TCP");}
        if self.video_frames_written==0 {gaps.push("first_video_write");}
        if !self.audio_ready {gaps.push("audio_SETUP");}
        if gaps.is_empty(){"none_observed_receiver_presentation_unconfirmed".into()}else{gaps.join(",")}
    }
    pub(crate) fn set_screen_config_size(&mut self, size: Option<(u32, u32)>) {
        if self.screen_config_size != size {
            self.screen_config_generation = self.screen_config_generation.wrapping_add(1);
            self.screen_config_size = size;
        }
    }

    pub(crate) fn withdraw_viewport(&mut self) {
        if self.viewport_presented.take().is_some() {
            self.screen_config_generation = self.screen_config_generation.wrapping_add(1);
        }
    }

    pub(crate) fn present_viewport(&mut self, content: crate::display_layout::Rect) -> bool {
        if self.viewport_presented == Some(content) { return false; }
        self.viewport_presented = Some(content);
        self.screen_config_generation = self.screen_config_generation.wrapping_add(1);
        true
    }

    pub(crate) fn invalidate_external_video(&mut self) -> u64 {
        if let Some(trace) = self.keyframe_trace.upgrade() { trace.source_changed(); }
        self.external_video_epoch = self.external_video_epoch.wrapping_add(1);
        self.withdraw_viewport();
        self.set_screen_config_size(None);
        self.external_video_epoch
    }

    pub(crate) fn video_frame_is_current(&self, connection: u64, viewport_revision: u64, source_epoch: u64) -> bool {
        self.viewport_revision == viewport_revision && self.external_video_epoch == source_epoch &&
            self.video_tcp.as_ref().is_some_and(|tcp| tcp.connection_id == connection)
    }

    pub fn new() -> Self {
        Self { aibox:None,screen_source:None, keyframe_trace:Default::default(),video_requested_fps:0,display_max_fps:None,video_actual_fps:None,display_size:None, video_format:None, video_output_mode:None, video_projection_failed:false, screen_config_size:None, viewport_projection:None, viewport_revision:0, external_video_epoch:0, viewport_presented:None, screen_config_generation:0, touch_modes:Default::default(), generation: NEXT.fetch_add(1,Ordering::Relaxed), snapshot_sequence:0, control_ready:false, control_trace_id:None, record_accepted:false, resources_accepted:false,
            m2pro_verified:false,screen_setup_accepted:false,video_channel_ready:false,wifi_id:0,
            wifi_iap2:"WAIT_SESSION".into(),bmw_track_hid:None,screen_owned:None,video_stream:"WAIT_SETUP".into(),
            video_source_units:0,video_frames_written:0,main_video_connection:None,main_video_clock:None,main_video_projection_trace:None,audio_ready:false,audio_codec:String::new(),main_audio_stream_type:None,
            main_audio_feedback:None,rejected_audio_recovery:None,pending_aac_replacement:None,audio_kbps:0,audio_packets_written:0,
            audio_signal_packets:0,ui_requests:0,screen_rebuilds:0,timing:Default::default(),video_tcp:None,main_video_writes:Default::default(),
            instrument_video:Default::default(),retired_video_tcp:None,source_cadence:None }
    }
    pub fn effective_fps(&self) -> u32 {
        self.display_max_fps.unwrap_or(self.video_requested_fps).min(self.video_requested_fps)
    }
    // Session milestones, never a liveness test: a still image may legitimately have zero FPS.
    fn startup_stage(&self) -> &'static str {
        if self.video_frames_written > 0 { "tcp_written" }
        else if !self.record_accepted { "waiting_record" }
        else if !self.resources_accepted { "waiting_resources" }
        else if self.screen_owned == Some(false) { "waiting_screen_owner" }
        else if !self.screen_setup_accepted { "waiting_setup110" }
        else if !self.video_channel_ready { "waiting_tcp" }
        else if self.video_source_units == 0 { "waiting_source" }
        else { "waiting_first_write" }
    }
    fn aibox_stage(&self) -> &'static str {
        if self.video_stream == "FAILED" { return "transport_failed"; }
        if self.screen_owned == Some(false) { return "waiting_screen_owner"; }
        let Some(writes) = self.main_video_writes.upgrade() else { return "waiting_transport"; };
        if writes.load(Ordering::Relaxed) > 0 { return "sent_display_unconfirmed"; }
        if self.video_source_units == 0 { "waiting_source" } else { "waiting_first_write" }
    }

    pub fn summary(&self) -> String {
        let stage = self.startup_stage();
        let declared = self.display_max_fps.map_or_else(|| "undeclared".into(), |fps| fps.to_string());
        let actual = self.video_actual_fps.map_or_else(|| "pending".into(), |fps| format!("{fps:.1}"));
        let mut line = format!("PIPELINE#{}: control={} record={} resources={} screen_setup={} video_tcp_ready={} wifi_iap2={} screen_phone={:?} video={} source_units={} tcp_frames={} startup={stage} requested_fps={} declared_max_fps={declared} effective_fps={} actual_tcp_fps={actual} audio_ready={} audio_codec={} audio_kbps={} rtp_packets={} signal_packets={} requestUI={} rebuilds={} timing=[{}] tcp=[{}] activation_gaps=[{}] receiver_display=unknown receiver_audio=unknown",
            self.generation,self.control_ready,self.record_accepted,self.resources_accepted,self.screen_setup_accepted,self.video_channel_ready,self.wifi_iap2,self.screen_owned,self.video_stream,
            self.video_source_units,self.video_frames_written,self.video_requested_fps,self.effective_fps(),self.audio_ready,self.audio_codec,self.audio_kbps,self.audio_packets_written,
            self.audio_signal_packets,self.ui_requests,self.screen_rebuilds,self.timing.summary(),
            self.video_tcp.as_ref().map(|s|s.summary()).unwrap_or_else(||"not sampled".into()),self.activation_gaps());
        if let Some(diag) = &self.aibox {
            let (stats, fps) = diag.feedback.as_ref()
                .filter(|(target, ..)| target.matches(self))
                .map_or(("pending", None), |(_, state, fps)| (*state, *fps));
            let rfps = fps.map_or_else(|| "unknown".to_owned(), |n| format!("{n:.1}"));
            line.push_str(&format!(" AIBox[stage={} hint={} feedback={stats} receiver_fps={rfps}]",
                self.aibox_stage(), diag.hint));
        }
        line
    }
    pub fn stage_key(&self) -> String {
        let mut key = format!("{}:{}:{:?}:{}:{}:{}:{}",self.control_ready,self.wifi_iap2,self.screen_owned,self.video_stream,
            self.audio_ready,self.ui_requests,self.screen_rebuilds);
        if let Some(diag) = &self.aibox {
            key.push_str(self.aibox_stage());
            key.push_str(diag.hint);
        }
        key
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn disconnect_keeps_latest_video_sample_after_screen_retirement_only_in_this_engine() {
        let mut p = Pipeline::new();
        p.video_tcp = Some(crate::tcp_diagnostics::TcpSnapshot { connection_id: 9, sampled_ms: 123, ..Default::default() });
        p.retire_video_tcp();
        p.retire_video_tcp();
        assert!(p.video_tcp.is_none());
        assert_eq!(p.last_video_tcp().unwrap().sampled_ms, 123);
        p.video_tcp = Some(crate::tcp_diagnostics::TcpSnapshot { connection_id: 10, sampled_ms: 145, ..Default::default() });
        assert_eq!(p.last_video_tcp().unwrap().connection_id, 10);
        assert!(Pipeline::new().last_video_tcp().is_none());
    }

    #[test]
    fn periodic_and_immediate_snapshots_share_an_order_per_engine() {
        let mut pipeline = Pipeline::new();
        let first = pipeline.snapshot();
        let setup = pipeline.activation_snapshot("SCREEN_SETUP").unwrap();
        let tcp = pipeline.activation_snapshot("VIDEO_CHANNEL_READY").unwrap();
        let last = pipeline.snapshot();
        for (index, captured) in [first, setup, tcp, last].iter().enumerate() {
            assert_eq!(captured.generation, pipeline.generation);
            assert_eq!(serde_json::to_value(captured).unwrap()["snapshot_sequence"], index + 1);
        }
        let next = Pipeline::new().snapshot();
        assert!(next.generation > pipeline.generation);
        assert_eq!(next.snapshot_sequence, 1);
        assert!(next.main_audio_stream_type.is_none());
    }
    #[test] fn first_write_diagnostic_never_treats_idle_video_as_a_failed_start() {
        let mut p = Pipeline::new();
        p.record_accepted = true;
        assert_eq!(p.startup_stage(), "waiting_resources");
        p.resources_accepted = true;
        p.screen_owned = Some(false);
        assert_eq!(p.startup_stage(), "waiting_screen_owner");
        p.screen_owned = Some(true);
        assert_eq!(p.startup_stage(), "waiting_setup110");
        p.screen_setup_accepted = true;
        assert_eq!(p.startup_stage(), "waiting_tcp");
        p.video_channel_ready = true;
        assert_eq!(p.startup_stage(), "waiting_source");
        p.video_source_units = 1;
        assert_eq!(p.startup_stage(), "waiting_first_write");
        p.video_frames_written = 1;
        p.video_actual_fps = Some(0.0);
        assert!(p.summary().contains("startup=tcp_written"));
    }

    #[test] fn control_and_audio_do_not_prove_carplay_activation() {
        let mut p=Pipeline::new();p.control_ready=true;p.record_accepted=true;p.resources_accepted=true;p.audio_ready=true;
        assert!(p.activation_gaps().contains("wifi_iap2_unconfirmed"));
        assert!(p.activation_gaps().contains("screen_SETUP"));
        p.screen_owned=Some(true);p.screen_setup_accepted=true;p.video_channel_ready=true;p.video_frames_written=4187;
        assert_eq!(p.activation_gaps(),"wifi_iap2_unconfirmed");
        p.wifi_iap2="READY_TRANSPORT".into();
        assert_eq!(p.activation_gaps(),"none_observed_receiver_presentation_unconfirmed");
        assert!(p.summary().contains("receiver_display=unknown"));
        p.screen_owned=Some(false);assert_eq!(p.activation_gaps(),"screen_ownership");
    }
}

/// Publish exact acceptance boundaries immediately; a peer can close before the next heartbeat.
pub(crate) fn activation(pipeline: &std::sync::Arc<parking_lot::Mutex<Pipeline>>, stage: &str) {
    let Some(snapshot) = pipeline.lock().activation_snapshot(stage) else { return };
    if let Ok(json) = serde_json::to_string(&snapshot) { crate::emit_pipeline(&json); }
    crate::emit_state("activation", stage);
}
