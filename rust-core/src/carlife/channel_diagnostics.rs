//! Content-free, bounded observation of CarLife transport boundaries.
use super::{MEDIA_DATA, TTS_DATA};
use super::RoundEnd;
use std::sync::{Arc, OnceLock};

/// One per CMD round. A key write establishes a time reference, not a speech classification.
pub(super) struct VoiceMark {
    attempt: u64,
    boot_ms: std::sync::atomic::AtomicU64,
}

impl VoiceMark {
    pub fn new(attempt: u64) -> Self {
        Self { attempt, boot_ms: 0.into() }
    }
    pub fn written(&self, route: &str) {
        let now = crate::timing::elapsed_realtime_millis();
        self.boot_ms.store(now, std::sync::atomic::Ordering::Relaxed);
        crate::emit_hid_log(&format!("CARLIFE-VOICE: attempt={} route={route} keyWrittenBootMs={now} recognition=unknown", self.attempt));
    }
    pub fn latest(&self) -> u64 {
        self.boot_ms.load(std::sync::atomic::Ordering::Relaxed)
    }
}

/// Reuse the PCM counter. Debounce short silent gaps and bound log volume even on noisy MEDIA.
#[derive(Default)]
pub(super) struct VoiceMedia {
    key: u64,
    last_signal: Option<u64>,
    active: bool,
    reports: u8,
}

impl VoiceMedia {
    // A player can send repeated INIT/PAUSE/RESUME. Reset signal history without
    // granting a new log budget for each transport boundary.
    pub fn boundary(&mut self) {
        self.last_signal = None;
        self.active = false;
    }

    pub fn observe(&mut self, key: u64, now: u64, signal: bool) -> Option<String> {
        let previous = self.last_signal;
        if signal { self.last_signal = Some(now); }
        if key == 0 || now < key || now - key >= 30_000 { return None; }
        let recent = previous.is_some_and(|at| now.saturating_sub(at) < 180);
        let event = if self.key != key {
            self.key = key;
            self.reports = 0;
            self.active = signal || recent;
            "snapshot"
        } else if signal && (!self.active || !recent) {
            self.active = true;
            "signal"
        } else if !signal && self.active && !recent {
            self.active = false;
            "quiet"
        } else { return None; };
        if self.reports >= 24 { return None; }
        self.reports += 1;
        Some(format!("voiceWindow={event} keyWrittenBootMs={key} rxBootMs={now} deltaMs={} signal={signal} previousSignalBootMs={} stage=ingress_pcm16 mediaContent=unknown",
            now - key, previous.unwrap_or(0)))
    }
}

/// Keep the operation and OS error, never payloads or application-supplied error text.
#[derive(Debug, Clone, Copy)]
pub(super) struct ChannelEnd {
    channel: &'static str,
    reason: &'static str,
    io: Option<(std::io::ErrorKind, Option<i32>)>,
}

impl ChannelEnd {
    pub fn new(channel: &'static str, reason: &'static str) -> Self {
        Self { channel, reason, io: None }
    }

    pub fn io(channel: &'static str, operation: &'static str, error: std::io::Error) -> Self {
        Self { channel, reason: operation, io: Some((error.kind(), error.raw_os_error())) }
    }

    pub fn write_error(
        channel: &'static str, operation: &'static str,
        result: Result<std::io::Result<()>, tokio::time::error::Elapsed>,
    ) -> Option<Self> {
        match result {
            Ok(Ok(())) => None,
            Ok(Err(error)) => Some(Self::io(channel, operation, error)),
            Err(_) => Some(Self::io(channel, operation, std::io::ErrorKind::TimedOut.into())),
        }
    }
}

impl std::fmt::Display for ChannelEnd {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "channel={} reason={}", self.channel, self.reason)?;
        if let Some((kind, code)) = self.io {
            write!(f, " ioKind={kind:?}")?;
            if let Some(code) = code { write!(f, " errno={code}")?; }
        }
        Ok(())
    }
}

/// CMD is polled before join_next. Record the first worker to finish even if CMD also
/// becomes ready before the supervisor runs. Only round-ending exits are recorded.
#[derive(Clone, Default)]
pub(super) struct RoundChannels {
    pub number: u64,
    terminal: Arc<OnceLock<ChannelEnd>>,
    // Plain CarLife can reconnect individual lanes without ending CMD.
    first_lane: Arc<OnceLock<(std::time::Instant, ChannelEnd)>>,
}

impl RoundChannels {
    pub fn spawn(&self, children: &mut tokio::task::JoinSet<()>,
                 task: impl std::future::Future<Output = ChannelEnd> + Send + 'static) {
        let first = self.terminal.clone();
        children.spawn(async move { let _ = first.set(task.await); });
    }

    pub fn first(&self, cause: RoundEnd) -> ChannelEnd {
        *self.terminal.get_or_init(|| match cause {
            RoundEnd::Command => ChannelEnd::new("CMD", "commandEnded"),
            RoundEnd::Transport => ChannelEnd::new("unknown", "workerFailed"),
            RoundEnd::VideoStartup => ChannelEnd::new("VIDEO", "startupFailed"),
        })
    }

    pub fn lane_ended(&self, end: ChannelEnd) {
        let _ = self.first_lane.set((std::time::Instant::now(), end));
    }

    pub fn first_lane_detail(&self) -> String {
        self.first_lane.get().map_or_else(String::new, |(at, end)| {
            format!(" firstLane=[{end} ageMs={}]", at.elapsed().as_millis())
        })
    }
}

struct MediaScope {
    attempt: u64,
    lane: u64,
    epoch: u64,
    state: &'static str,
    rate: u32,
    channels: u8,
    window_start_ms: u64,
}

#[derive(Default)]
pub(super) struct Stats {
    pub rx_bytes: u64, pub frames: u64, pub decrypt_ok: u64, pub decrypt_fail: u64,
    pub plain: u64, pub pcm_bytes: u64, pub nonzero_samples: u64, pub odd_bytes: u64,
    pub forwarded: u64, pub event_closed: u64, pub empty: u64, pub unknown: u64,
    pub parse_fail: u64, pub observed_only: u64, pub not_ready: u64,
    services: Vec<(u32,u64)>, other_services: u64,
    pub awaiting_signal_after: Option<&'static str>,
    level: crate::audio_levels::PcmLevel,
    media_scope: Option<MediaScope>,
    first_pcm_epoch: Option<u64>,
}
impl Stats {
    pub fn has_pcm_window(&self) -> bool { !self.level.is_empty() }

    pub fn begin_media(&mut self, attempt: u64, lane: u64, rate: u32, channels: u8, now_ms: u64) {
        self.first_pcm_epoch = None;
        self.media_scope = Some(MediaScope {
            attempt, lane, epoch: 0, state: "socket", rate, channels, window_start_ms: now_ms,
        });
    }

    // Bound startup tracing even when a sender repeatedly initializes the same lane.
    pub(super) fn take_first_media_epoch(&mut self) -> Option<u64> {
        let epoch = self.media_scope.as_ref()?.epoch;
        if epoch >= 16 || self.first_pcm_epoch == Some(epoch) { return None; }
        self.first_pcm_epoch = Some(epoch);
        Some(epoch)
    }

    pub fn media_boundary(&mut self, state: &'static str, rate: u32, channels: u8, now_ms: u64) {
        if let Some(scope) = self.media_scope.as_mut() {
            scope.epoch += 1;
            scope.state = state;
            scope.rate = rate;
            scope.channels = channels;
            scope.window_start_ms = now_ms;
            self.level = Default::default();
            self.awaiting_signal_after = match state {
                "init" | "mediaInitOnTts" => Some("INIT"),
                "pause" => Some("PAUSE"),
                "resume" => Some("RESUME"),
                _ => None,
            };
        }
    }

    pub fn frame(&mut self, service:u32) {
        self.frames+=1;
        if let Some((_,count))=self.services.iter_mut().find(|(s,_)|*s==service) {*count+=1;}
        else if self.services.len()<8 {self.services.push((service,1));}
        else {self.other_services+=1;}
    }
    pub fn pcm(&mut self, data:&[u8]) -> Option<&'static str> {
        self.pcm_bytes+=data.len() as u64;
        let nonzero = self.level.observe_le(data);
        self.nonzero_samples+=nonzero;
        self.odd_bytes+=(data.len()%2) as u64;
        if nonzero > 0 { self.awaiting_signal_after.take() } else { None }
    }

    pub(super) fn observe_audio_data(&mut self, tts: bool, service: u32, data: &[u8]) -> Option<&'static str> {
        // The TTS lane can carry prompts with either data ID.
        if service == MEDIA_DATA || (tts && service == TTS_DATA) {
            self.pcm(data)
        } else {
            None
        }
    }

    pub fn report(&mut self,label:&str,reason:&str,pending:usize)->String {
        let now_ms = self.media_scope.as_ref().map(|_| crate::timing::elapsed_realtime_millis()).unwrap_or(0);
        self.report_at(label, reason, pending, now_ms)
    }

    fn report_at(&mut self, label: &str, reason: &str, pending: usize, now_ms: u64) -> String {
        let services=self.services.iter().map(|(s,n)|format!("0x{s:x}:{n}")).collect::<Vec<_>>().join(",");
        let level = self.level.take_report("window");
        let media = self.media_scope.as_mut().map(|scope| {
            let start = std::mem::replace(&mut scope.window_start_ms, now_ms);
            format!(" attempt={} lane={} mediaEpoch={} mediaState={} rate={} channels={} windowStartBootMs={start} bootMs={now_ms} stage=ingress_pcm16",
                scope.attempt, scope.lane, scope.epoch, scope.state, scope.rate, scope.channels)
        }).unwrap_or_default();
        let window = if self.media_scope.is_some() { "current_window" } else { "since_previous_report" };
        format!("CARWITH-CHANNEL: {label} reason={reason} rxBytes={} frames={} services=[{services}] otherServices={} decryptOk={} decryptFail={} plain={} pcmBytes={} nonzeroSamples={} oddBytes={} forwarded={} eventClosed={} empty={} unknown={} parseFail={} observedOnly={} notReady={} pending={pending} {level}{media}; counters=cumulative level={window} no_content",self.rx_bytes,self.frames,self.other_services,self.decrypt_ok,self.decrypt_fail,self.plain,self.pcm_bytes,self.nonzero_samples,self.odd_bytes,self.forwarded,self.event_closed,self.empty,self.unknown,self.parse_fail,self.observed_only,self.not_ready)
    }
}
const MAX_PAYLOAD:usize=256*1024;
#[derive(Default)]
pub(super) struct Observer { buf:Vec<u8>, skip:u64 }
impl Observer {
    pub fn pending(&self)->usize {self.buf.len()+self.skip.min(usize::MAX as u64) as usize}
    pub fn push(&mut self, mut input:&[u8], stats:&mut Stats, mut frame:impl FnMut(u32,&[u8],&mut Stats)) {
        stats.rx_bytes+=input.len() as u64;
        while !input.is_empty() {
            if self.skip>0 {let n=self.skip.min(input.len() as u64) as usize;self.skip-=n as u64;input=&input[n..];continue;}
            if self.buf.len()<12 {
                let n=(12-self.buf.len()).min(input.len());self.buf.extend_from_slice(&input[..n]);input=&input[n..];
                if self.buf.len()<12 {break;}
                let len=u32::from_be_bytes(self.buf[..4].try_into().unwrap()) as usize;
                let service=u32::from_be_bytes(self.buf[8..12].try_into().unwrap());
                stats.frame(service);
                if len>MAX_PAYLOAD {stats.parse_fail+=1;self.skip=len as u64;self.buf.clear();continue;}
            }
            let total=12+u32::from_be_bytes(self.buf[..4].try_into().unwrap()) as usize;
            let n=(total-self.buf.len()).min(input.len());self.buf.extend_from_slice(&input[..n]);input=&input[n..];
            if self.buf.len()==total {
                let service=u32::from_be_bytes(self.buf[8..12].try_into().unwrap());
                frame(service,&self.buf[12..],stats);self.buf.clear();
            }
        }
    }
}
#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn media_edges_are_bounded_and_never_label_music_as_speech() {
        let mut trace = VoiceMedia::default();
        assert!(trace.observe(0, 900, true).is_none());
        let snapshot = trace.observe(1000, 1010, true).unwrap();
        assert!(snapshot.contains("previousSignalBootMs=900") && snapshot.contains("mediaContent=unknown"));
        assert!(trace.observe(1000, 1189, false).is_none());
        assert!(trace.observe(1000, 1190, false).unwrap().contains("quiet"));
        assert!(trace.observe(1000, 1200, true).unwrap().contains("signal"));
        for i in 0..50 {
            trace.boundary();
            trace.observe(1000, 1500 + i * 250, i % 2 == 0);
        }
        assert_eq!(trace.reports, 24);
        trace.boundary();
        assert!(trace.observe(1000, 14500, true).is_none());
        assert!(trace.observe(15000, 15001, true).unwrap().contains("deltaMs=1"));
        assert!(trace.observe(15000, 45000, false).is_none());
        assert_eq!(VoiceMark::new(2).latest(), 0);
        assert!(VoiceMedia::default().observe(15000, 15002, true).unwrap().contains("previousSignalBootMs=0"));
    }

    #[tokio::test]
    async fn first_channel_survives_simultaneous_cmd_end_and_sibling_cleanup_is_round_local() {
        let round = RoundChannels::default();
        let mut children = tokio::task::JoinSet::new();
        round.spawn(&mut children, async {
            ChannelEnd::io("VR/noCapture", "read", std::io::Error::new(
                std::io::ErrorKind::ConnectionReset, "sensitive detail",
            ))
        });
        children.join_next().await.unwrap().unwrap();
        round.spawn(&mut children, async { ChannelEnd::new("TTS", "eof") });
        children.join_next().await.unwrap().unwrap();
        assert_eq!(round.first(RoundEnd::Command).to_string(),
            "channel=VR/noCapture reason=read ioKind=ConnectionReset");

        let next = RoundChannels::default();
        let first = next.first(RoundEnd::Command);
        next.spawn(&mut children, async { ChannelEnd::new("DATA", "eof") });
        children.join_next().await.unwrap().unwrap();
        assert_eq!(first.channel, "CMD");
        assert_eq!(next.first(RoundEnd::Transport).channel, "CMD");
    }

    #[test]
    fn a_reconnecting_plain_lane_does_not_mask_the_terminal_channel() {
        let round = RoundChannels::default();
        round.clone().lane_ended(ChannelEnd::new("VIDEO", "eof"));
        round.lane_ended(ChannelEnd::new("MEDIA", "read"));
        assert!(round.first_lane_detail().contains("channel=VIDEO reason=eof"));
        assert_eq!(round.first(RoundEnd::Command).channel, "CMD");
        assert!(RoundChannels::default().first_lane_detail().is_empty());
    }

    #[tokio::test]
    async fn timed_write_is_distinct_from_peer_reset_and_eof() {
        let result = tokio::time::timeout(std::time::Duration::ZERO, std::future::pending()).await;
        assert_eq!(ChannelEnd::write_error("CTRL", "cancelWrite", result).unwrap().to_string(),
            "channel=CTRL reason=cancelWrite ioKind=TimedOut");
        let reset = std::io::Error::from_raw_os_error(104);
        let expected_kind = reset.kind();
        let end = ChannelEnd::write_error("VR", "dataWrite", Ok(Err(reset))).unwrap();
        assert_eq!(end.io, Some((expected_kind, Some(104))));
        assert!(ChannelEnd::write_error("VR", "doneWrite", Ok(Ok(()))).is_none());
    }

    #[test]
    fn media_stop_clears_first_signal_marker_and_next_resume_replaces_it() {
        let mut stats = Stats::default();
        stats.begin_media(3, 12, 48_000, 2, 100);
        stats.media_boundary("init", 48_000, 2, 110);
        stats.pcm(&[0, 0]);
        stats.media_boundary("stop", 48_000, 2, 120);
        assert_eq!(stats.pcm(&[1, 0]), None);
        stats.media_boundary("resume", 48_000, 2, 130);
        assert_eq!(stats.pcm(&[0, 0]), None);
        assert_eq!(stats.pcm(&[1, 0]), Some("RESUME"));
        assert_eq!(stats.pcm(&[1, 0]), None);
    }
    #[test]
    fn samsung_first_pcm_is_once_per_epoch_and_bounded_per_lane() {
        let mut stats = Stats::default();
        assert_eq!(stats.take_first_media_epoch(), None);
        stats.begin_media(1, 2, 44_100, 2, 100);
        for epoch in 0..=16 {
            assert_eq!(stats.take_first_media_epoch(), (epoch < 16).then_some(epoch));
            assert_eq!(stats.take_first_media_epoch(), None);
            stats.media_boundary("init", 44_100, 2, 101 + epoch);
        }
        stats.begin_media(1, 3, 44_100, 2, 200);
        assert_eq!(stats.take_first_media_epoch(), Some(0));
    }

    #[test]
    fn media_ingress_windows_are_bound_to_lane_format_and_transport_epoch() {
        let mut stats = Stats::default();
        stats.begin_media(284, 12, 44_100, 2, 100);
        stats.pcm(&[1, 0, 255, 255]);
        stats.media_boundary("init", 48_000, 2, 120);
        stats.pcm(&[0, 0, 0, 0]);
        let silent = stats.report_at("MEDIA", "periodic", 0, 5000);
        assert!(silent.contains("attempt=284 lane=12 mediaEpoch=1 mediaState=init rate=48000 channels=2"), "{silent}");
        assert!(silent.contains("windowStartBootMs=120 bootMs=5000"), "{silent}");
        assert!(silent.contains("windowSamples=2 windowNonzero=0 windowPeak=0 windowRmsDbfs=-inf"), "{silent}");
        assert_eq!(stats.nonzero_samples, 2);

        stats.pcm(&[1, 0]);
        stats.media_boundary("pause", 48_000, 2, 5100);
        let idle = stats.report_at("MEDIA", "periodic", 0, 10000);
        assert!(idle.contains("mediaEpoch=2 mediaState=pause"), "{idle}");
        assert!(idle.contains("windowSamples=0 windowNonzero=0 windowPeak=0 windowRmsDbfs=none"), "{idle}");

        let mut new_lane = Stats::default();
        new_lane.begin_media(285, 13, 44_100, 2, 11000);
        let reconnect = new_lane.report_at("MEDIA", "periodic", 0, 15000);
        assert!(reconnect.contains("attempt=285 lane=13 mediaEpoch=0 mediaState=socket rate=44100 channels=2"), "{reconnect}");
        assert!(reconnect.contains("windowSamples=0"), "{reconnect}");
    }

    #[test]
    fn short_tts_windows_keep_their_level_before_stop_and_reset_for_the_next_prompt() {
        let mut media = Stats::default();
        media.begin_media(294, 12, 48_000, 2, 100);
        media.pcm(&[0, 0]);
        let mut tts = Stats::default();
        tts.begin_media(294, 13, 44_100, 2, 100);
        tts.media_boundary("init", 16_000, 1, 120);
        assert_eq!(tts.pcm(&[0, 0]), None);
        assert!(tts.has_pcm_window());
        assert_eq!(tts.pcm(&[0, 128]), Some("INIT"));
        let first = tts.report_at("TTS", "firstNonSilentPCM", 0, 130);
        assert!(first.contains("attempt=294 lane=13 mediaEpoch=1 mediaState=init rate=16000 channels=1"), "{first}");
        assert!(first.contains("windowSamples=2 windowNonzero=1 windowPeak=32768"), "{first}");
        assert!(!tts.has_pcm_window());

        tts.pcm(&[1, 0]);
        let tail = tts.report_at("TTS", "beforeStop", 0, 145);
        assert!(tail.contains("windowSamples=1 windowNonzero=1 windowPeak=1"), "{tail}");
        tts.media_boundary("stop", 16_000, 1, 145);
        tts.media_boundary("init", 24_000, 1, 170);
        tts.pcm(&[0, 0]);
        let next = tts.report_at("TTS", "beforeStop", 0, 175);
        assert!(next.contains("mediaEpoch=3 mediaState=init rate=24000 channels=1"), "{next}");
        assert!(next.contains("windowSamples=1 windowNonzero=0 windowPeak=0"), "{next}");
        let music = media.report_at("MEDIA", "periodic", 0, 180);
        assert!(music.contains("lane=12") && music.contains("windowSamples=1 windowNonzero=0"), "{music}");
    }

    #[test]
    fn tts_media_alias_counts_on_tts_without_polluting_media_windows() {
        let mut tts = Stats::default();
        tts.begin_media(294, 12, 16_000, 1, 100);
        tts.media_boundary("mediaInitOnTts", 16_000, 1, 110);
        assert_eq!(tts.observe_audio_data(true, MEDIA_DATA, &[1, 0]), Some("INIT"));
        tts.observe_audio_data(true, TTS_DATA, &[0, 0, 0, 128]);
        let tts_window = tts.report_at("TTS", "beforeStop", 0, 120);
        assert!(tts_window.contains("windowSamples=3 windowNonzero=2 windowPeak=32768"), "{tts_window}");

        let mut media = Stats::default();
        media.begin_media(294, 13, 48_000, 2, 100);
        media.media_boundary("init", 48_000, 2, 110);
        assert_eq!(media.observe_audio_data(false, TTS_DATA, &[0, 128]), None);
        assert_eq!(media.observe_audio_data(false, MEDIA_DATA, &[1, 0]), Some("INIT"));
        let music_window = media.report_at("MEDIA", "periodic", 0, 120);
        assert!(music_window.contains("windowSamples=1 windowNonzero=1 windowPeak=1"), "{music_window}");
    }

    #[test]
    fn level_windows_distinguish_weak_pcm_from_silence_and_do_not_reuse_old_audio() {
        let mut s = Stats::default();
        s.pcm(&[1, 0, 255, 255]);
        let weak = s.report("MEDIA", "periodic", 0);
        assert!(weak.contains("windowSamples=2 windowNonzero=2 windowPeak=1 windowRmsDbfs=-90.3"), "{weak}");
        s.pcm(&[0, 0, 0, 0]);
        let silent = s.report("MEDIA", "periodic", 0);
        assert!(silent.contains("windowSamples=2 windowNonzero=0 windowPeak=0 windowRmsDbfs=-inf"), "{silent}");
        let idle = s.report("MEDIA", "periodic", 0);
        assert!(idle.contains("windowSamples=0 windowNonzero=0 windowPeak=0 windowRmsDbfs=none"), "{idle}");
        assert_eq!(s.nonzero_samples, 2); // Existing lifetime counters must retain their meaning.
    }

    #[test]
    fn level_window_handles_negative_full_scale_and_ignores_partial_samples() {
        let mut s = Stats::default();
        s.pcm(&[0, 128, 0, 0, 9]);
        let report = s.report("TTS", "eof", 0);
        assert!(report.contains("windowSamples=2 windowNonzero=1 windowPeak=32768 windowRmsDbfs=-3.0"), "{report}");
        assert_eq!(s.odd_bytes, 1);
    }

    #[test]
    fn pcm_counts_samples_without_exposing_content() {
        let mut s=Stats::default();s.pcm(&[0,0,1,0,0,128,9]);
        assert_eq!((s.pcm_bytes,s.nonzero_samples,s.odd_bytes),(7,2,1));
    }
    #[test]
    fn first_signal_follows_latest_media_marker_once_even_without_resume() {
        let mut s = Stats::default();
        assert_eq!(s.pcm(&[1, 0]), None);
        for marker in ["INIT", "PAUSE", "RESUME"] {
            s.awaiting_signal_after = Some(marker);
            assert_eq!(s.pcm(&[0, 0, 7]), None);
            assert_eq!(s.pcm(&[1, 0]), Some(marker));
            assert_eq!(s.pcm(&[1, 0]), None);
        }
        s.awaiting_signal_after = Some("PAUSE");
        assert_eq!(s.pcm(&[0, 0]), None);
        s.awaiting_signal_after = Some("INIT");
        assert_eq!(s.pcm(&[0, 1]), Some("INIT"));
    }
    #[test]
    fn service_cardinality_is_bounded_and_overflow_is_counted() {
        let mut s=Stats::default();for service in 0..100 {s.frame(service);}
        assert_eq!(s.frames,100);assert_eq!(s.services.len(),8);assert_eq!(s.other_services,92);
    }
    #[test]
    fn fragmented_and_coalesced_frames_are_observed_once() {
        let mut o=Observer::default();let mut s=Stats::default();let mut seen=Vec::new();
        let bytes=[0,0,0,2,0,0,0,7,0,5,128,1,3,4,0,0,0,0,0,0,0,8,0,5,128,9];
        for part in bytes.chunks(5) {o.push(part,&mut s,|service,p,_|seen.push((service,p.to_vec())));}
        assert_eq!(seen,vec![(0x58001,vec![3,4]),(0x58009,vec![])]);
        assert_eq!((s.frames,s.rx_bytes),(2,26));assert!(o.buf.is_empty());
    }
    #[test]
    fn oversized_payload_is_skipped_without_buffering_or_false_headers() {
        let mut o=Observer::default();let mut s=Stats::default();let mut seen=0;
        let mut header=[0;12];header[..4].copy_from_slice(&((MAX_PAYLOAD+1) as u32).to_be_bytes());
        o.push(&header,&mut s,|_,_,_|panic!("oversized frame delivered"));
        assert_eq!(s.parse_fail,1);assert!(o.buf.len()<=12);
        for part in vec![0;MAX_PAYLOAD+1].chunks(1024) {o.push(part,&mut s,|_,_,_|panic!("payload parsed as header"));assert!(o.buf.len()<=12);}
        o.push(&[0;12],&mut s,|_,_,_|seen+=1);assert_eq!(seen,1);assert_eq!(s.frames,2);
    }
}
