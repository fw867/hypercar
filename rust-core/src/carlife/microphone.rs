//! Bounded, generation-scoped car microphone PCM -> authenticated CarLife VR input.
use super::*;
use std::collections::VecDeque;
use std::time::Instant;

// Observation only. PCM stays on its original channel. A live music stream is
// evidence of MEDIA activity, never evidence of an assistant response.
const AFTER_CAPTURE: Duration = Duration::from_secs(3);

#[derive(Default)]
struct Activity {
    bytes: u64,
    nonzero: u64,
    first_signal_ms: Option<u128>,
}
impl Activity {
    fn add(&mut self, bytes: usize, nonzero: u64, elapsed: Duration) {
        self.bytes += bytes as u64;
        self.nonzero += nonzero;
        if nonzero > 0 { self.first_signal_ms.get_or_insert(elapsed.as_millis()); }
    }
}

struct Window {
    generation: u64,
    start: Instant,
    after: bool,
    media: Activity,
    vr: Activity,
    lane: Option<u64>,
    prior_media: bool,
}

impl Window {
    fn elapsed(&self, now: Instant) -> Option<Duration> {
        let elapsed = now.checked_duration_since(self.start)?;
        (!self.after || elapsed < AFTER_CAPTURE).then_some(elapsed)
    }

    fn report(self, now: Instant) -> String {
        let duration = now.saturating_duration_since(self.start);
        let (phase, duration) = if self.after { ("after", duration.min(AFTER_CAPTURE)) } else { ("capture", duration) };
        format!("CARWITH-VOICE: generation={} phase={phase} durationMs={} mediaLane={:?} mediaActiveBefore={} mediaBytes={} mediaNonzero={} mediaFirstSignalMs={:?} vrBytes={} vrNonzero={} vrFirstSignalMs={:?} mediaContent=unknown",
            self.generation, duration.as_millis(), self.lane, self.prior_media, self.media.bytes,
            self.media.nonzero, self.media.first_signal_ms, self.vr.bytes, self.vr.nonzero, self.vr.first_signal_ms)
    }
}

#[derive(Default)]
struct RecognitionTrace {
    window: Option<Window>,
    last_media: Option<(u64, Instant)>,
}
impl RecognitionTrace {
    fn transition(&mut self, generation: u64, now: Instant) -> Option<String> {
        let after = generation & 1 == 0;
        let id = if after { generation.wrapping_sub(1) } else { generation };
        let previous = self.window.take();
        let recent = self.last_media.filter(|(_, at)| now.saturating_duration_since(*at) < Duration::from_secs(1));
        self.window = Some(Window {
            generation: id, after, start: now, lane: recent.map(|(lane, _)| lane),
            prior_media: recent.is_some(), media: Activity::default(), vr: Activity::default(),
        });
        previous.map(|window| window.report(now))
    }

    fn media(&mut self, lane: Option<u64>, bytes: usize, nonzero: u64, now: Instant) {
        if nonzero > 0 { self.last_media = lane.map(|id| (id, now)); }
        let Some(window) = self.window.as_mut() else { return; };
        let Some(elapsed) = window.elapsed(now) else { return; };
        if lane != window.lane {
            window.lane = lane;
            window.prior_media = false;
            window.media = Activity::default();
        }
        window.media.add(bytes, nonzero, elapsed);
    }

    fn vr(&mut self, generation: Option<u64>, bytes: usize, nonzero: u64, now: Instant) {
        let Some(window) = self.window.as_mut() else { return; };
        if generation != Some(window.generation) &&
            !(window.after && generation == Some(window.generation.wrapping_add(1))) { return; }
        if let Some(elapsed) = window.elapsed(now) { window.vr.add(bytes, nonzero, elapsed); }
    }

    fn expire(&mut self, now: Instant) -> Option<String> {
        if self.window.as_ref().is_some_and(|w| w.after && w.elapsed(now).is_none()) {
            self.window.take().map(|w| w.report(now))
        } else { None }
    }
}

struct Packet { generation:u64, born:Instant, bytes:Vec<u8> }
#[derive(Default)]
struct Queue { generation:u64, rate:u32, phase:u32, sum:i64, partial:Vec<u8>, packets:VecDeque<Packet>, dropped:u64 }
#[derive(Default)]
pub struct Microphone { queue:Mutex<Queue>, trace:Mutex<RecognitionTrace> }
impl Microphone {
    pub fn reset(&self,generation:u64) {
        *self.queue.lock()=Queue{generation,..Default::default()};
    }
    pub(crate) fn transition(&self, generation: u64) -> Option<String> {
        self.reset(generation);
        self.trace.lock().transition(generation, Instant::now())
    }
    pub(super) fn observe_media(&self, lane: Option<u64>, bytes: usize, nonzero: u64) {
        self.trace.lock().media(lane, bytes, nonzero, Instant::now());
    }
    pub(super) fn observe_vr(&self, generation: Option<u64>, bytes: usize, nonzero: u64) {
        self.trace.lock().vr(generation, bytes, nonzero, Instant::now());
    }
    pub fn push(&self,generation:u64,pcm:&[i16],rate:u32)->Result<(),String> {
        if !(8000..=48000).contains(&rate) {return Err("invalid decoder sample rate".into());}
        let mut q=self.queue.lock();
        if q.generation!=generation || generation&1==0 {return Err("stale microphone generation".into());}
        if q.rate!=rate {q.rate=rate;q.phase=0;q.sum=0;q.partial.clear();}
        // Area averaging preserves phase across codec buffers, including 24k/48k -> 16k.
        for &sample in pcm {
            let mut width=16000;
            while width>0 {
                let weight=width.min(rate-q.phase);q.sum+=i64::from(sample)*i64::from(weight);q.phase+=weight;width-=weight;
                if q.phase==rate {
                    let output=(q.sum/i64::from(rate)) as i16;q.partial.extend(output.to_le_bytes());q.phase=0;q.sum=0;
                    if q.partial.len()==1024 {
                        let bytes=std::mem::take(&mut q.partial);
                        if q.packets.len()>=8 {q.packets.pop_front();q.dropped+=1;}
                        q.packets.push_back(Packet{generation,born:Instant::now(),bytes});
                    }
                }
            }
        }
        Ok(())
    }
    #[cfg(test)] pub(crate) fn queued_bytes(&self)->usize {self.queue.lock().packets.iter().map(|p|p.bytes.len()).sum()}
    fn pop(&self,generation:u64)->Option<Vec<u8>> {
        let mut q=self.queue.lock();
        // The preceding VR_AUDIO_DONE write may have awaited across a restart.
        if q.generation != generation { return None; }
        while let Some(packet)=q.packets.pop_front() {
            if packet.generation==generation && packet.born.elapsed()<Duration::from_millis(250) {return Some(packet.bytes);}
            q.dropped+=1;
        }
        None
    }
}
struct CaptureLease(Arc<crate::mic_probe::ProbeControl>);
impl Drop for CaptureLease {
    fn drop(&mut self) {
        self.0.request(false);
        if let Some(sink) = self.0.carwith.as_ref() {
            *sink.trace.lock() = RecognitionTrace::default();
        }
    }
}

pub(super) async fn run(stream:TcpStream,state:session::Shared,control:Arc<crate::mic_probe::ProbeControl>,stop:Arc<Notify>,events:mpsc::UnboundedSender<CarLifeEvent>, diagnostic_phase:Arc<DiagnosticPhase>) -> ChannelEnd {
    let _lease=CaptureLease(control.clone());
    let (mut rd,mut wr)=stream.into_split();let mut discard=[0;4096];
    let mut tick=tokio::time::interval(Duration::from_millis(8));
    let mut previous=0;let mut packets=0u64;
    let mut capture_started = Instant::now();
    let mut receiver=voice_audio::Receiver::with_control(control.clone());
    let mut stats=channel_diagnostics::Stats::default();
    let mut periodic=super::log_sampling::Repeats::default();
    let mut diagnostics=tokio::time::interval(Duration::from_secs(5));
    let mut trace_tick = tokio::time::interval(Duration::from_millis(500));
    diagnostics.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    loop {tokio::select! {biased;
        _=stop.notified()=>{emit_log(&stats.report("VR","stopped",receiver.pending()));control.request(false);return ChannelEnd::new("VR", "stopped");},
        _=trace_tick.tick()=>{
            let report = control.carwith.as_ref().and_then(|sink| sink.trace.lock().expire(Instant::now()));
            if let Some(line) = report { emit_log(&line); }
        },
        _=diagnostics.tick()=>{if diagnostic_phase.streaming() {periodic.periodic(stats.report("VR","periodic",receiver.pending()), |line| emit_log(line));}},
        received=rd.read(&mut discard)=>{match received {
            Ok(n) if n>0=>receiver.push(&discard[..n],&mut stats,&state,&events),
            result=>{
                emit_log(&stats.report("VR",if result.is_ok() {"eof"} else {"ioError"},receiver.pending()));
                control.request(false);
                return match result {
                    Ok(_) => ChannelEnd::new("VR", "eof"),
                    Err(error) => ChannelEnd::io("VR", "read", error),
                };
            }
        }},
        _=tick.tick()=>{
            let generation=control.generation();
            if previous!=0 && previous!=generation {
                let result = tokio::time::timeout(Duration::from_secs(1),wr.write_all(&build_media_frame(0x58009,now_ms(),&[]))).await;
                if let Some(end) = ChannelEnd::write_error("VR", "doneWrite", result) {
                    control.request(false);
                    return end;
                }
                emit_log(&format!("CARWITH-MIC: VR_AUDIO_DONE packets={packets} generation={previous} elapsedMs={}; input epoch closed",
                    capture_started.elapsed().as_millis()));
                previous=0;packets=0;
                if control.generation() != generation { continue; }
            }
            if generation&1==0 {continue;}
            if previous==0 { previous=generation; capture_started=Instant::now(); }
            let Some(sink)=control.carwith.as_ref() else {return ChannelEnd::new("VR", "missingSink");};
            let Some(pcm)=sink.pop(generation) else {continue;};
            let body={let s=state.lock();if !s.started || !s.navigation_ready(){continue;}match s.encrypt(&pcm){Ok(v)=>v,Err(_)=>return ChannelEnd::new("VR", "encryptFailed")}};
            if control.generation()!=generation {continue;}
            let wire=build_media_frame(0x58001,now_ms(),&body);
            let result = tokio::time::timeout(Duration::from_millis(500),wr.write_all(&wire)).await;
            if let Some(end) = ChannelEnd::write_error("VR", "dataWrite", result) {
                control.request(false);
                emit_log("CARWITH-MIC: VR write failed/timed out; stop capture");
                return end;
            }
            previous=generation;packets+=1;
            if packets == 1 {
                state.lock().mic_first_vr_packet(generation);
            }
            if packets==1 || packets%50==0 {emit_log(&format!("CARWITH-MIC: encrypted VR_DATA packets={packets} pcmBytes={} format=16000/mono/PCM16; not recognition confirmation",packets*1024));}
        }
    }}
}
#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rapid_restart_old_writer_cannot_drain_the_new_first_packet() {
        let mic = Microphone::default();
        mic.transition(3);
        mic.transition(4);
        mic.transition(7);
        mic.push(7, &[123; 512], 16000).unwrap();
        assert!(mic.pop(3).is_none());
        assert_eq!(mic.pop(7).unwrap(), 123i16.to_le_bytes().repeat(512));
    }

    #[test]
    fn continuous_music_is_never_counted_as_vr() {
        let mut trace = RecognitionTrace::default();
        let t = Instant::now();
        trace.media(Some(1), 4096, 1024, t);
        let start = t + Duration::from_millis(300);
        assert!(trace.transition(3, start).is_none());
        trace.media(Some(1), 4096, 2000, start);
        let line = trace.transition(4, start).unwrap();
        assert!(line.contains("mediaActiveBefore=true mediaBytes=4096 mediaNonzero=2000"));
        assert!(line.contains("vrBytes=0 vrNonzero=0 vrFirstSignalMs=None mediaContent=unknown"));
        trace.media(Some(1), 4096, 1999, start);
        trace.media(Some(2), 1024, 0, start);
        let line = trace.expire(start + AFTER_CAPTURE).unwrap();
        assert!(line.contains("mediaActiveBefore=false mediaBytes=1024 mediaNonzero=0 mediaFirstSignalMs=None"));
        assert!(line.contains("vrBytes=0"));
    }

    #[test]
    fn vr_tail_is_scoped_to_recognition_and_expires_once() {
        let mut trace = RecognitionTrace::default();
        let t = Instant::now();
        trace.transition(3, t);
        trace.vr(Some(1), 100, 50, t);
        trace.vr(Some(3), 200, 0, t);
        let line = trace.transition(4, t).unwrap();
        assert!(line.contains("generation=3 phase=capture"));
        assert!(line.contains("vrBytes=200 vrNonzero=0 vrFirstSignalMs=None"));
        trace.vr(Some(3), 80, 12, t + Duration::from_millis(20));
        trace.vr(Some(4), 20, 9, t + Duration::from_millis(30));
        let start = t + Duration::from_secs(1);
        let line = trace.transition(7, start).unwrap();
        assert!(line.contains("generation=3 phase=after durationMs=1000"));
        assert!(line.contains("vrBytes=100 vrNonzero=21 vrFirstSignalMs=Some(20)"));
        trace.vr(Some(4), 20, 9, start);
        assert!(trace.transition(8, start).unwrap().contains("vrBytes=0"));
        trace.vr(Some(8), 128, 60, start + AFTER_CAPTURE);
        let line = trace.expire(start + AFTER_CAPTURE).unwrap();
        assert!(line.contains("generation=7 phase=after durationMs=3000"));
        assert!(line.contains("vrBytes=0"));
        assert!(trace.expire(start + AFTER_CAPTURE).is_none());
    }

    #[test] fn resampling_keeps_phase_levels_and_rate_across_buffer_boundaries() {
        for rate in [8000,16000,24000,48000] {
            let mic=Microphone::default();mic.reset(1);
            let samples=vec![1200;rate as usize/10];
            for chunk in samples.chunks(173) {mic.push(1,chunk,rate).unwrap();}
            let mut count=0;
            while let Some(bytes)=mic.pop(1) {count+=bytes.len()/2;assert!(bytes.chunks_exact(2).all(|b|i16::from_le_bytes([b[0],b[1]])==1200));}
            assert_eq!(count,1536);assert_eq!(mic.queue.lock().partial.len(),128);
        }
    }
    #[test] fn stale_audio_and_overflow_cannot_cross_recognition_epochs() {
        let mic=Microphone::default();mic.reset(1);mic.push(1,&vec![1;16000],16000).unwrap();
        assert_eq!(mic.queue.lock().packets.len(),8);assert!(mic.queue.lock().dropped>0);
        mic.reset(2);assert!(mic.pop(2).is_none());assert!(mic.push(1,&[1;512],16000).is_err());
        mic.reset(3);mic.push(3,&[2;512],16000).unwrap();assert!(mic.pop(3).unwrap().chunks_exact(2).all(|b|b==[2,0]));
    }
}

#[cfg(test)]
mod wire_tests {
    use super::*;
    #[tokio::test]
    async fn encrypted_vr_pcm_and_done_are_isolated_from_other_channels() {
        let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client=TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();let(mut peer,_)=listener.accept().await.unwrap();
        let control=Arc::new(crate::mic_probe::ProbeControl::for_carwith());control.arm_test();control.request(true);
        let generation=control.generation();let state=session::microphone_test_session();let stop=Arc::new(Notify::new());
        let worker=tokio::spawn(run(client,state.clone(),control.clone(),stop.clone(),mpsc::unbounded_channel().0,Arc::default()));
        control.carwith.as_ref().unwrap().push(generation,&[1234;512],16000).unwrap();
        let mut header=[0;12];tokio::time::timeout(Duration::from_secs(2),peer.read_exact(&mut header)).await.unwrap().unwrap();
        assert_eq!(u32::from_be_bytes(header[8..].try_into().unwrap()),0x58001);
        let mut encrypted=vec![0;u32::from_be_bytes(header[..4].try_into().unwrap()) as usize];peer.read_exact(&mut encrypted).await.unwrap();
        assert_eq!(encrypted.len(),1040);let plain=state.lock().decrypt(&encrypted).unwrap();
        assert_eq!(plain.len(),1024);assert!(plain.chunks_exact(2).all(|b|i16::from_le_bytes([b[0],b[1]])==1234));
        control.request(false);tokio::time::timeout(Duration::from_secs(2),peer.read_exact(&mut header)).await.unwrap().unwrap();
        assert_eq!(u32::from_be_bytes(header[..4].try_into().unwrap()),0);assert_eq!(u32::from_be_bytes(header[8..].try_into().unwrap()),0x58009);
        assert!(state.lock().started);assert!(control.carwith.as_ref().unwrap().push(generation,&[1;512],16000).is_err());
        stop.notify_waiters();tokio::time::timeout(Duration::from_secs(2),worker).await.unwrap().unwrap();
    }
}

#[cfg(test)]
mod cancellation_tests {
    use super::*;
    #[tokio::test] async fn aborted_vr_writer_retires_capture_and_queued_audio() {
        let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client=TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();let(_peer,_)=listener.accept().await.unwrap();
        let control=Arc::new(crate::mic_probe::ProbeControl::for_carwith());control.arm_test();control.request(true);
        let generation=control.generation();control.carwith.as_ref().unwrap().push(generation,&[1;512],16000).unwrap();
        let task=tokio::spawn(run(client,session::microphone_test_session(),control.clone(),Arc::new(Notify::new()),mpsc::unbounded_channel().0,Arc::default()));
        tokio::task::yield_now().await;task.abort();assert!(task.await.unwrap_err().is_cancelled());
        assert_eq!(control.generation()&1,0);assert_eq!(control.carwith.as_ref().unwrap().queued_bytes(),0);
    }
}
