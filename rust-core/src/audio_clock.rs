//! Read-only main-media clock accounting. Never changes a queue, cursor, or grant.
#[derive(Default)]
pub(crate) struct SourceFrames {
    pub total: u64,
    format: Option<(u32, u8, u32)>,
    partial_bytes: usize,
    fraction: u64,
}

impl SourceFrames {
    pub fn reset_remainder(&mut self) {
        self.format = None;
        self.partial_bytes = 0;
        self.fraction = 0;
    }

    pub fn observe_pcm(&mut self, bytes: usize, (rate, channels): (u32, u8), mix_rate: u32) {
        if rate == 0 || mix_rate == 0 || !(1..=2).contains(&channels) { return; }
        let format = (rate, channels, mix_rate);
        if self.format != Some(format) {
            self.reset_remainder();
            self.format = Some(format);
        }
        // Count source duration in mix frames before resampling or expiry. Only
        // complete source frames contribute; keep the byte and clock remainders.
        let stride = u128::from(channels) * size_of::<i16>() as u128;
        let bytes = bytes as u128 + self.partial_bytes as u128;
        self.partial_bytes = (bytes % stride) as usize;
        let scaled = (bytes / stride) * u128::from(mix_rate) + u128::from(self.fraction);
        self.fraction = (scaled % u128::from(rate)) as u64;
        let frames = u64::try_from(scaled / u128::from(rate)).unwrap_or(u64::MAX);
        self.total = self.total.saturating_add(frames);
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct Scope {
    pub rtsp:u64, pub stream:i64, pub kind:i64, pub rate:u32,
    pub generation:u64, pub owned:bool, pub paused:bool, pub source_epoch:u64,
    pub setup:std::time::Instant,
}
#[derive(Clone, Copy)]
pub(crate) struct MediaQueue {
    pub generation: Option<u64>,
    pub rate: u32,
    pub frames: usize,
}
impl MediaQueue {
    pub fn frames_for(self, scope: Scope) -> u64 {
        if scope.owned && !scope.paused && self.rate == scope.rate &&
            self.generation.map_or(scope.generation == 0, |generation| generation == scope.generation) {
            self.frames as u64
        } else {
            0
        }
    }
}
#[derive(Clone, Copy, Debug)]
pub(crate) struct ReceiverReading { pub sample:u32, pub mono_ns:u64, pub request_ns:u64 }
#[derive(Clone, Copy, Debug, Default)]
pub(crate) struct Snapshot {
    pub mono_ns:u64, pub source_frames:u64, pub cursor:u32,
    pub packets:u64, pub payload_bytes:u64, pub queue_frames:u64,
    pub d4:Option<(u64,u64)>, pub receiver:Option<ReceiverReading>,
}
#[derive(Default)]
pub(crate) struct ClockWindow { scope:Option<Scope>, baseline:Option<Snapshot>, started_ns:u64 }
impl ClockWindow {
    pub fn scope(&self)->Option<Scope> {self.scope}
    pub fn select(&mut self, scope:Option<Scope>, snapshot:Option<Snapshot>) {
        self.scope=scope;
        self.started_ns=snapshot.map_or(0,|value|value.mono_ns);
        // A reply from before a scope boundary is not this window's baseline.
        self.baseline=snapshot.map(|mut value| {value.receiver=None;value});
    }
    pub fn report(&mut self, mut next:Snapshot)->Option<String> {
        next.receiver=next.receiver.filter(|reading|reading.mono_ns>=self.started_ns && reading.request_ns>=self.started_ns);
        let scope=self.scope?;
        let before=self.baseline?;
        let span=next.mono_ns.checked_sub(before.mono_ns)?;
        if span<1_000_000_000 {return None;}
        self.baseline=Some(next);
        let prefix=format!("AUDIO-CLOCK: RTSP#{} stream={} type={} rate={} generation={} sourceEpoch={} owner_phone={} paused={} windowStartMonoNs={} monoNs={} windowMs={}",
            scope.rtsp,scope.stream,scope.kind,scope.rate,scope.generation,scope.source_epoch,scope.owned,scope.paused,
            before.mono_ns,next.mono_ns,span/1_000_000);
        let cursor=next.cursor.wrapping_sub(before.cursor);
        let deltas=next.source_frames.checked_sub(before.source_frames)
            .zip(next.packets.checked_sub(before.packets))
            .zip(next.payload_bytes.checked_sub(before.payload_bytes));
        let Some(((source,packets),bytes))=deltas.filter(|_| cursor<=i32::MAX as u32 && scope.rate>0) else {
            return Some(format!("{prefix} state=counter_reset receiver_audio=unknown"));
        };
        let seconds=span as f64/1_000_000_000.0;
        let source_hz=source as f64/seconds;
        let cursor_hz=cursor as f64/seconds;
        let frames_per_packet=match scope.kind {100=>352,102=>1024,_=>0};
        let written=packets.saturating_mul(frames_per_packet);
        let d4=match before.d4.zip(next.d4) {
            Some(((a,b),(c,d))) if c>=a && d>=b && d-b<=c-a => {
                let attempts=c-a;let sent=d-b;let errors=attempts-sent;
                format!("d4Attempts={attempts} d4Sent={sent} d4Errors={errors} d4ErrorRatio={}",
                    if attempts==0 {"NA".into()}else{format!("{:.3}",errors as f64/attempts as f64)})
            }
            _=>"d4Attempts=NA d4Sent=NA d4Errors=NA d4ErrorRatio=NA".into(),
        };
        let feedback=feedback_report(before.receiver,next.receiver,next.mono_ns);
        Some(format!("{prefix} state=window sourceFrames={source} sourceHz={source_hz:.3} sourceVsNominalPpm={:.1} cursorFrames={cursor} cursorHz={cursor_hz:.3} cursorVsNominalPpm={:.1} rtpPackets={packets} writtenFrames={written} writtenHz={:.3} payloadBytes={bytes} queueFrames={} queueDeltaFrames={} {d4} {feedback} receiver_audio=unknown",
            (source_hz/f64::from(scope.rate)-1.0)*1_000_000.0,
            (cursor_hz/f64::from(scope.rate)-1.0)*1_000_000.0,written as f64/seconds,
            next.queue_frames,i128::from(next.queue_frames)-i128::from(before.queue_frames)))
    }
}
fn feedback_report(before:Option<ReceiverReading>,next:Option<ReceiverReading>,now:u64)->String {
    let Some(next)=next else {return "feedbackState=missing".into()};
    let Some(age)=now.checked_sub(next.mono_ns) else {return "feedbackState=future_observation".into()};
    if age>3_000_000_000 {return format!("feedbackState=stale feedbackAgeMs={}",age/1_000_000);}
    let Some(before)=before else {return format!("feedbackState=baseline feedbackAgeMs={}",age/1_000_000)};
    let span=next.mono_ns.saturating_sub(before.mono_ns);
    if span==0 {return format!("feedbackState=unchanged feedbackAgeMs={}",age/1_000_000);}
    let delta=next.sample.wrapping_sub(before.sample);
    if delta>i32::MAX as u32 {return "feedbackState=counter_jump".into();}
    format!("feedbackState=observed feedbackHz={:.3} feedbackIntervalMs={} feedbackAgeMs={} feedbackSamples={delta} feedbackClock=local_response_interval",
        f64::from(delta)*1_000_000_000.0/span as f64,span/1_000_000,age/1_000_000)
}
#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn source_clock_converts_fragmented_input_without_per_packet_rounding() {
        for (source_rate, mix_rate) in [(44_100, 48_000), (48_000, 44_100)] {
            let mut source = SourceFrames::default();
            let mut remaining = source_rate as usize * 4;
            while remaining != 0 {
                let bytes = remaining.min(47);
                source.observe_pcm(bytes, (source_rate, 2), mix_rate);
                remaining -= bytes;
            }
            assert_eq!(source.total, u64::from(mix_rate));
        }
    }

    #[test]
    fn source_clock_rebase_isolates_partial_frame_and_clock_remainders() {
        let mut source = SourceFrames::default();
        source.observe_pcm(47, (44_100, 2), 48_000);
        assert_eq!(source.total, 11);
        source.reset_remainder();
        source.observe_pcm(1, (44_100, 2), 48_000);
        assert_eq!(source.total, 11);
        source.observe_pcm(3, (44_100, 2), 48_000);
        assert_eq!(source.total, 12);
        source.observe_pcm(9, (16_000, 1), 48_000);
        assert_eq!(source.total, 24);
    }

    #[test]
    fn queue_baseline_excludes_old_grants_and_mixer_rates() {
        let initial = scope();
        let mut next = Scope { generation: 1, ..initial };
        let mut queue = MediaQueue { generation: Some(0), rate: 48_000, frames: 704 };
        assert_eq!(queue.frames_for(initial), 704);
        assert_eq!(queue.frames_for(next), 0, "old queue survived a quick borrow and return");
        queue.generation = Some(1);
        assert_eq!(queue.frames_for(next), 704);
        assert_eq!(queue.frames_for(Scope { rate: 44_100, ..next }), 0);
        assert_eq!(queue.frames_for(Scope { owned: false, ..next }), 0);
        assert_eq!(queue.frames_for(Scope { paused: true, ..next }), 0);
        queue.generation = None;
        assert_eq!(queue.frames_for(next), 0);
        next.generation = 0;
        assert_eq!(queue.frames_for(next), 704, "first SETUP can adopt queued PCM at the same rate");
    }
    fn scope()->Scope {Scope {rtsp:1,stream:2,kind:100,rate:48_000,generation:0,owned:true,paused:false,source_epoch:0,setup:std::time::Instant::now()}}
    fn sample(ns:u64,frames:u64)->Snapshot {Snapshot {mono_ns:ns,source_frames:frames,cursor:frames as u32,packets:frames/352,payload_bytes:frames*4,queue_frames:352,d4:Some((0,0)),receiver:None}}
    #[test] fn window_rates_and_d4_errors_use_deltas_not_totals() {
        let mut w=ClockWindow::default(); let s=scope();
        w.select(Some(s),Some(sample(1_000_000_000,480_000)));
        let mut next=sample(6_000_000_000,720_000);next.d4=Some((5,3));next.queue_frames=704;
        let r=w.report(next).expect("eligible window must report");
        for v in ["sourceFrames=240000", "sourceHz=48000.000", "cursorHz=48000.000", "cursorVsNominalPpm=0.0", "d4Attempts=5 d4Sent=3 d4Errors=2", "queueDeltaFrames=352"] {assert!(r.contains(v),"missing {v}: {r}");}
    }
    #[test] fn every_scope_boundary_rebases_without_old_counts() {
        let mut w=ClockWindow::default();let mut s=scope();
        w.select(Some(s),Some(sample(1_000_000_000,0)));
        for i in 0..9 {
            match i {0=>s.rtsp+=1,1=>s.stream+=1,2=>s.kind=102,3=>s.generation+=1,4=>s.owned=false,5=>s.owned=true,6=>s.paused=true,7=>s.source_epoch+=1,_=>s.setup+=std::time::Duration::from_millis(1)}
            w.select(Some(s),Some(sample(2_000_000_000,999_000)));
            let r=w.report(sample(7_000_000_000,1_239_000)).unwrap();
            assert!(r.contains("sourceFrames=240000"),"{r}");
        }
        w.select(None,None);assert!(w.report(sample(10_000_000_000,0)).is_none());
    }
    #[test] fn timestamp_wrap_is_not_a_counter_reset() {
        let mut w=ClockWindow::default(); let mut start=sample(1_000_000_000,0);start.cursor=u32::MAX-100;
        w.select(Some(scope()),Some(start));let mut end=sample(6_000_000_000,240_000);end.cursor=start.cursor.wrapping_add(240_000);
        assert!(w.report(end).unwrap().contains("cursorFrames=240000"));
    }
    #[test] fn counter_reset_or_tiny_window_cannot_invent_a_drift() {
        let mut w=ClockWindow::default();w.select(Some(scope()),Some(sample(1_000_000_000,1000)));
        assert!(w.report(sample(1_000_000_001,1001)).is_none());
        let r=w.report(sample(6_000_000_000,0)).unwrap();assert!(r.contains("state=counter_reset"),"{r}");assert!(!r.contains("sourceHz="));
        assert!(w.report(sample(11_000_000_000,240_000)).unwrap().contains("sourceHz=48000.000"));
    }
    #[test] fn receiver_rate_uses_its_own_reply_interval_and_expires() {
        let mut w=ClockWindow::default();w.select(Some(scope()),Some(sample(1_000_000_000,0)));
        let mut first=sample(6_000_000_000,240_000);first.receiver=Some(ReceiverReading {sample:100,mono_ns:5_500_000_000,request_ns:5_500_000_000});
        assert!(w.report(first).unwrap().contains("feedbackState=baseline"));
        let mut next=sample(11_000_000_000,480_000);next.receiver=Some(ReceiverReading {sample:192_100,mono_ns:9_500_000_000,request_ns:9_500_000_000});
        let r=w.report(next).unwrap();assert!(r.contains("feedbackHz=48000.000 feedbackIntervalMs=4000"),"{r}");
        let mut stale=sample(16_000_000_000,720_000);stale.receiver=next.receiver;
        let r=w.report(stale).unwrap();assert!(r.contains("feedbackState=stale"),"{r}");assert!(!r.contains("feedbackHz="));
    }
    #[test] fn feedback_from_before_this_scope_is_missing_even_if_recent() {
        let mut w=ClockWindow::default();w.select(Some(scope()),Some(sample(6_000_000_000,0)));
        let mut next=sample(7_000_000_000,48_000);next.receiver=Some(ReceiverReading {sample:10,mono_ns:5_900_000_000,request_ns:5_900_000_000});
        let r=w.report(next).unwrap();assert!(r.contains("feedbackState=missing"),"{r}");
    }
    #[test] fn gap_filled_clock_can_be_nominal_while_source_is_sparse_without_assuming_a_fault() {
        let mut w=ClockWindow::default();w.select(Some(scope()),Some(sample(1_000_000_000,0)));
        let mut n=sample(6_000_000_000,120_000);n.cursor=240_000;
        let r=w.report(n).unwrap();assert!(r.contains("sourceHz=24000.000"),"{r}");assert!(r.contains("cursorHz=48000.000"),"{r}");
        assert!(r.contains("receiver_audio=unknown"));assert!(!r.contains("fault="));
    }

    #[test] fn in_flight_feedback_started_before_a_new_source_cannot_enter_its_window() {
        let mut w=ClockWindow::default();w.select(Some(scope()),Some(sample(6_000_000_000,0)));
        let mut n=sample(7_000_000_000,48_000);
        n.receiver=Some(ReceiverReading {sample:100,mono_ns:6_900_000_000,request_ns:5_900_000_000});
        let r=w.report(n).unwrap();assert!(r.contains("feedbackState=missing"),"{r}");
    }

    #[test] fn an_old_receiver_observation_is_not_reused_after_reconnect() {
        let mut w=ClockWindow::default();let mut first=sample(1_000_000_000,0);first.receiver=Some(ReceiverReading {sample:55,mono_ns:1_000_000_000,request_ns:1_000_000_000});
        w.select(Some(scope()),Some(first));let mut n=sample(6_000_000_000,240_000);n.receiver=Some(ReceiverReading {sample:240_055,mono_ns:6_000_000_000,request_ns:6_000_000_000});
        assert!(w.report(n).unwrap().contains("feedbackState=baseline"));
    }
}
