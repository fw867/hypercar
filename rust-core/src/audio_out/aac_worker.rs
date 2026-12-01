//! MediaCodec runs independently of the real-time audio pump.
use crate::{aac::AacEncoder, audio_pacing::StageSpan, buffered_ownership::Ownership};
use std::{collections::VecDeque, io, sync::{Arc, atomic::{AtomicU64, Ordering}, mpsc::{self, Receiver, SyncSender, TryRecvError, TrySendError}}, time::{Duration, Instant}};
use tokio::sync::watch;

// A 352-frame mixer block represents about 7–8 ms at the supported rates.
pub(super) const QUEUED_BLOCKS: usize = 8;
const CHANNELS: usize = crate::audio_out::CHANNELS;
const AU_SAMPLES: usize = crate::aac::FRAMES * CHANNELS;
const RECOVERY_GOOD_UNITS: u8 = 3;
const RECOVERY_EXPIRED_UNITS: u8 = 3;
const RECOVERY_RESTART_INTERVAL: Duration = Duration::from_secs(1);
const NO_INPUT_DROP: u64 = u64::MAX;

struct CodecRecovery {
    timely_units: u8,
    expired_units: u8,
    restart_after: Instant,
}

struct Input {
    generation: u64,
    pcm: Box<[i16]>,
    timing: AacTiming,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) struct AacTiming {
    pub ts: u32,
    pub recover_until: Option<Instant>,
    pub live_until: Option<Instant>,
    pub schedule: Option<crate::audio_out::SampleSchedule>,
    pub rtp_generation: Option<u64>,
    pub playback_generation: Option<u64>,
}

impl AacTiming {
    pub fn live_expired(self, now: Instant) -> bool {
        self.live_until.is_some_and(|deadline| now >= deadline)
    }
}

#[derive(Default)]
struct AacInput {
    partial: Vec<i16>,
    timing: Option<AacTiming>,
    submitted: VecDeque<AacTiming>,
}

impl AacInput {
    fn prepare(&mut self, mut pcm: &[i16], mut timing: AacTiming, ready: &mut Vec<i16>) {
        ready.clear();
        if self.timing.is_some_and(|start| {
            start.ts.wrapping_add((self.partial.len() / CHANNELS) as u32) != timing.ts
        }) {
            // Only complete access units reach MediaCodec, so no AU can straddle a gap.
            self.partial.clear();
            self.timing = None;
        }
        let mut recovered_samples = crate::audio_out::SAMPLES_PER_PACKET * CHANNELS;
        while !pcm.is_empty() {
            let take = pcm.len().min(AU_SAMPLES - self.partial.len());
            let start = self.timing.get_or_insert(timing);
            // The AU may contain PCM prepared on both sides of a handover even
            // when the worker admitted the blocks under one current ownership generation.
            if start.rtp_generation != timing.rtp_generation { start.rtp_generation = None; }
            if start.playback_generation != timing.playback_generation { start.playback_generation = None; }
            if let Some(deadline) = timing.recover_until {
                start.recover_until = Some(start.recover_until.map_or(deadline, |old| old.min(deadline)));
            }
            if let Some(deadline) = timing.live_until {
                start.live_until = Some(start.live_until.map_or(deadline, |old| old.min(deadline)));
            }
            self.partial.extend_from_slice(&pcm[..take]);
            pcm = &pcm[take..];
            let frames = (take / CHANNELS) as u32;
            timing.ts = timing.ts.wrapping_add(frames);
            if let Some(schedule) = &mut timing.schedule { schedule.advance(frames); }
            recovered_samples = recovered_samples.saturating_sub(take);
            if recovered_samples == 0 { timing.recover_until = None; }
            if self.partial.len() == AU_SAMPLES {
                ready.extend_from_slice(&self.partial);
                self.partial.clear();
                self.submitted.push_back(self.timing.take().unwrap());
            }
        }
    }
}

pub(super) struct Output {
    pub generation: u64,
    pub payload: io::Result<Option<Vec<u8>>>,
    pub encode_span: StageSpan,
    pub timing: Option<AacTiming>,
}

pub(super) struct AacWorker {
    input: SyncSender<Input>,
    output: Receiver<Output>,
    ownership: watch::Receiver<Ownership>,
    input_drop_generation: Arc<AtomicU64>,
}

impl AacWorker {
    pub fn start(encoder: AacEncoder, ownership: watch::Receiver<Ownership>) -> io::Result<Self> {
        let rate = encoder.sample_rate();
        let mut encoder = Some(encoder);
        let mut previous = ownership.borrow().losses;
        Self::spawn_resettable(ownership, rate, move |generation, restart, pcm| {
            if generation != previous || restart {
                encoder.take();
                previous = generation;
            }
            if encoder.is_none() {
                encoder = Some(AacEncoder::at_rate(rate)?);
            }
            let result = encoder.as_mut().unwrap().encode(pcm);
            if result.is_err() { encoder.take(); }
            result
        })
    }

    #[cfg(test)]
    pub(super) fn spawn(
        ownership: watch::Receiver<Ownership>,
        mut encode: impl FnMut(u64, &[i16]) -> io::Result<Vec<Vec<u8>>> + Send + 'static,
    ) -> io::Result<Self> {
        Self::spawn_resettable(ownership, 48_000, move |generation, _, pcm| encode(generation, pcm))
    }

    fn spawn_resettable(
        ownership: watch::Receiver<Ownership>,
        rate: u32,
        encode: impl FnMut(u64, bool, &[i16]) -> io::Result<Vec<Vec<u8>>> + Send + 'static,
    ) -> io::Result<Self> {
        let (input, jobs) = mpsc::sync_channel::<Input>(QUEUED_BLOCKS);
        let (results, output) = mpsc::sync_channel(QUEUED_BLOCKS);
        let worker_owner = ownership.clone();
        let input_drop_generation = Arc::new(AtomicU64::new(NO_INPUT_DROP));
        let input_drops = input_drop_generation.clone();
        let retirement = crate::callback_context::current()
            .and_then(|context| context.audio_shutdown)
            .map(|shutdown| shutdown.track_audio_thread());
        std::thread::Builder::new().name("hypercar-aac".into()).spawn(move || {
            // Local drop order matters, including early return and panic:
            // the captured codec must finish stop/delete before acknowledging
            // engine retirement. Dropping AacWorker itself never joins here.
            let _retirement = retirement;
            let mut encode = encode;
            let mut generation = None;
            let mut pcm = AacInput::default();
            let mut ready = Vec::new();
            let mut recovery: Option<CodecRecovery> = None;
            while let Ok(job) = jobs.recv() {
                let state = *worker_owner.borrow();
                if !state.owned || state.losses != job.generation { continue; }
                let now = Instant::now();
                if job.timing.live_expired(now) {
                    input_drops.store(job.generation, Ordering::Release);
                    continue;
                }
                if generation != Some(job.generation) {
                    generation = Some(job.generation);
                    pcm = AacInput::default();
                    recovery = None;
                }
                if pcm.timing.is_some_and(|timing| timing.live_expired(now)) {
                    input_drops.store(job.generation, Ordering::Release);
                    pcm.partial.clear();
                    pcm.timing = None;
                }
                let submitted = pcm.submitted.len();
                let stale_codec = pcm.submitted.front().is_some_and(|timing| timing.live_expired(now));
                // An encoder that resumes at input speed may keep emitting only expired
                // audio. Permit a new reset after observed stale output and a cooldown.
                let can_restart = stale_codec && recovery.as_ref().is_none_or(|state|
                    state.expired_units >= RECOVERY_EXPIRED_UNITS && now >= state.restart_after);
                let new_units = (pcm.partial.len() + job.pcm.len()) / AU_SAMPLES;
                // Every submitted AU may still be in the encoder's 500 ms PCM input buffer.
                // Leave overflow protection in AacEncoder for genuine codec failures.
                if recovery.is_some() && !can_restart && submitted + new_units > rate as usize / AU_SAMPLES {
                    input_drops.store(job.generation, Ordering::Release);
                    ready.clear();
                } else {
                    pcm.prepare(&job.pcm, job.timing, &mut ready);
                }
                let restart = can_restart && !ready.is_empty();
                if restart {
                    // Keep the new complete unit and any remaining fresh partial PCM.
                    pcm.submitted.drain(..submitted);
                    input_drops.store(job.generation, Ordering::Release);
                    recovery = Some(CodecRecovery { timely_units: 0, expired_units: 0, restart_after: now + RECOVERY_RESTART_INTERVAL });
                }
                let started = crate::timing::monotonic_nanos();
                let frames = encode(job.generation, restart, &ready);
                if frames.is_err() {
                    pcm = AacInput::default();
                    if let Some(state) = &mut recovery {
                        state.timely_units = 0;
                        state.expired_units = 0;
                    }
                }
                let encode_span = StageSpan::since(started);
                let state = *worker_owner.borrow();
                if !state.owned || state.losses != job.generation { continue; }
                let generation = job.generation;
                match frames {
                    Ok(frames) if !frames.is_empty() => {
                        for payload in frames {
                            let (payload, timing) = match pcm.submitted.pop_front() {
                                None => (Err(io::Error::other("AAC output has no input timestamp")), None),
                                Some(timing) => (Ok(Some(payload)), Some(timing)),
                            };
                            if results.send(Output { generation, payload, encode_span, timing }).is_err() { return; }
                            if let Some(state) = &mut recovery {
                                let now = Instant::now();
                                let expired = timing.is_some_and(|timing| timing.live_expired(now));
                                let timely = timing.is_some_and(|timing| !timing.live_expired(now) &&
                                    timing.recover_until.is_none_or(|deadline| now < deadline));
                                state.expired_units = if expired { state.expired_units.saturating_add(1) } else { 0 };
                                state.timely_units = if timely { state.timely_units + 1 } else { 0 };
                                if state.timely_units >= RECOVERY_GOOD_UNITS { recovery = None; }
                            }
                        }
                    }
                    other => if results.send(Output { generation, payload: other.map(|_| None), encode_span, timing: None }).is_err() { break; }
                }
            }
        })?;
        Ok(Self { input, output, ownership, input_drop_generation })
    }

    pub fn take_input_drop(&self, grant: Option<u64>) -> bool {
        let generation = self.input_drop_generation.swap(NO_INPUT_DROP, Ordering::AcqRel);
        generation != NO_INPUT_DROP && grant == Some(generation)
    }

    pub fn generation(&self) -> Option<u64> {
        let state = self.ownership.borrow();
        state.owned.then_some(state.losses)
    }

    pub fn submit(&self, generation: u64, pcm: &[i16], timing: AacTiming) -> io::Result<bool> {
        match self.input.try_send(Input { generation, pcm: pcm.into(), timing }) {
            Ok(()) => Ok(true),
            Err(TrySendError::Full(_)) => Ok(false),
            Err(TrySendError::Disconnected(_)) => Err(io::Error::other("AAC worker stopped")),
        }
    }

    pub fn try_output(&self) -> io::Result<Option<Output>> {
        match self.output.try_recv() {
            Ok(output) => Ok(Some(output)),
            Err(TryRecvError::Empty) => Ok(None),
            Err(TryRecvError::Disconnected) => Err(io::Error::other("AAC worker stopped")),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::buffered_ownership::BufferedOwnership;

    #[test]
    fn aac_unit_spanning_playback_generations_cannot_trigger_a_flush() {
        let mut input = AacInput::default();
        let mut ready = Vec::new();
        let timing = |ts, playback_generation| AacTiming {
            ts, recover_until: None, live_until: None, schedule: None, rtp_generation: Some(0),
            playback_generation: Some(playback_generation),
        };
        input.prepare(&[1; AU_SAMPLES / 2], timing(0, 4), &mut ready);
        input.prepare(&[2; AU_SAMPLES / 2], timing(512, 6), &mut ready);
        assert_eq!(input.submitted.pop_front().unwrap().playback_generation, None);
        input.prepare(&[3; AU_SAMPLES], timing(1024, 6), &mut ready);
        assert_eq!(input.submitted.pop_front().unwrap().playback_generation, Some(6));
    }

    #[test]
    fn realtime_codec_input_starvation_stays_below_the_encoder_limit() {
        use std::time::Duration;
        let owner = BufferedOwnership::default();
        owner.publish(true);
        let mut pending = 0;
        let (calls, observed) = mpsc::channel();
        let worker = AacWorker::spawn_resettable(owner.subscribe(), 44_100, move |_, restart, pcm| {
            if restart { pending = 0; }
            pending += pcm.len();
            calls.send((restart, pending)).unwrap();
            assert!(pending <= 44_100, "the real encoder would discard all input and restart");
            Ok(Vec::new())
        }).unwrap();
        let timeout = Duration::from_secs(1);
        let old_deadline = Instant::now() + Duration::from_millis(50);
        let submit = |ts, live_until| {
            assert!(worker.submit(0, &[1; AU_SAMPLES], AacTiming {
                ts, recover_until: None, live_until: Some(live_until), schedule: None, rtp_generation: None, playback_generation: None
            }).unwrap());
            let report = observed.recv_timeout(timeout).unwrap();
            assert!(worker.output.recv_timeout(timeout).unwrap().payload.unwrap().is_none());
            report
        };
        assert_eq!(submit(0, old_deadline), (false, AU_SAMPLES));
        std::thread::sleep(old_deadline.saturating_duration_since(Instant::now()));
        for i in 1..=60 {
            let (restarted, _) = submit(i * 1024, Instant::now() + timeout);
            assert_eq!(restarted, i == 1);
        }
    }

    #[test]
    fn stale_unencoded_pcm_notifies_its_owning_generation() {
        let owner = BufferedOwnership::default();
        owner.publish(true);
        let worker = AacWorker::spawn(owner.subscribe(), |_, _| Ok(Vec::new())).unwrap();
        let timing = AacTiming { ts: 0, recover_until: None, live_until: Some(Instant::now()),
            schedule: None, rtp_generation: Some(0), playback_generation: None };
        assert!(worker.submit(0, &[1; AU_SAMPLES], timing).unwrap());
        let fresh = AacTiming { ts: crate::aac::FRAMES as u32, live_until: None, ..timing };
        assert!(worker.submit(0, &[1; AU_SAMPLES], fresh).unwrap());
        worker.output.recv_timeout(Duration::from_secs(1)).unwrap();
        assert!(worker.take_input_drop(Some(0)));
        assert!(!worker.take_input_drop(Some(0)));
    }

    #[test]
    fn codec_that_resumes_at_live_speed_can_escape_its_expired_fifo() {
        use std::time::Duration;
        let owner = BufferedOwnership::default();
        owner.publish(true);
        let mut codec_queue = VecDeque::new();
        let mut resets = 0;
        let worker = AacWorker::spawn_resettable(owner.subscribe(), 48_000, move |_, restart, pcm| {
            if restart {
                resets += 1;
                codec_queue.clear();
            }
            codec_queue.extend(pcm.chunks_exact(AU_SAMPLES).map(|au| au[0] as u8));
            // After the first reset the codec accumulates a backlog, then emits only
            // one AU per input. A second reset discards that backlog.
            Ok(if resets >= 2 || pcm.first().is_some_and(|sample| *sample >= 20) {
                codec_queue.pop_front().map(|sample| vec![vec![sample]]).unwrap_or_default()
            } else { Vec::new() })
        }).unwrap();
        let timeout = Duration::from_secs(2);
        let submit = |sample: i16, ttl| {
            assert!(worker.submit(0, &[sample; AU_SAMPLES], AacTiming {
                ts: u32::from(sample as u16) * crate::aac::FRAMES as u32,
                recover_until: None, live_until: Some(Instant::now() + ttl), schedule: None,
                rtp_generation: None, playback_generation: None,
            }).unwrap());
            worker.output.recv_timeout(timeout).unwrap()
        };
        assert!(submit(0, Duration::from_millis(30)).payload.unwrap().is_none());
        std::thread::sleep(Duration::from_millis(35));
        for sample in 1..=12 {
            assert!(submit(sample, Duration::from_millis(100)).payload.unwrap().is_none());
        }
        std::thread::sleep(Duration::from_millis(120));
        for sample in 20..23 {
            let output = submit(sample, Duration::from_millis(100));
            assert!(output.timing.unwrap().live_expired(Instant::now()));
        }
        std::thread::sleep(Duration::from_secs(1));
        let output = submit(23, timeout);
        assert_eq!(output.payload.unwrap(), Some(vec![23]));
        assert!(!output.timing.unwrap().live_expired(Instant::now()));
    }

    #[test]
    fn aac_keeps_the_schedule_of_its_first_sample_across_mixer_blocks() {
        let mut input = AacInput::default();
        let mut ready = Vec::new();
        let timing = AacTiming { ts: 352, recover_until: None, live_until: None,
            schedule: Some(crate::audio_out::SampleSchedule { nanos: 1_000_000_000, rate: 48_000, capture_nanos: Some(900_000_000) }), rtp_generation: None, playback_generation: None };
        let first = crate::audio_out::SAMPLES_PER_PACKET;
        input.prepare(&[1; crate::audio_out::SAMPLES_PER_PACKET * CHANNELS], timing, &mut ready);
        assert!(ready.is_empty());
        let mut next = timing;
        next.ts += first as u32;
        next.schedule.as_mut().unwrap().advance(first as u32);
        input.prepare(&[1; AU_SAMPLES + 128 - crate::audio_out::SAMPLES_PER_PACKET * CHANNELS], next, &mut ready);
        assert_eq!(input.submitted.pop_front(), Some(timing));
        assert_eq!(input.timing.unwrap().ts, 1376);
        assert_eq!(input.timing.unwrap().schedule.unwrap().nanos, 1_021_333_333);
        assert_eq!(input.timing.unwrap().schedule.unwrap().capture_nanos, Some(921_333_333));
    }

    #[test]
    fn sustained_aac_backlog_keeps_fresh_partial_audio_and_restarts_only_once() {
        use std::time::Duration;
        let owner = BufferedOwnership::default();
        owner.publish(true);
        let (calls, observed) = mpsc::channel();
        let worker = AacWorker::spawn_resettable(owner.subscribe(), 48_000, move |_, restart, pcm| {
            calls.send((restart, pcm.first().copied(), pcm.last().copied())).unwrap();
            Ok(match pcm.first() {
                Some(4) => vec![vec![8], vec![4]],
                Some(&sample @ (5 | 6 | 10)) => vec![vec![sample as u8]],
                _ => Vec::new(),
            })
        }).unwrap();
        let timeout = Duration::from_secs(1);
        let timing = |ts, live_until| AacTiming { ts, recover_until: None, live_until: Some(live_until), schedule: None, rtp_generation: None, playback_generation: None };
        let deadline = Instant::now() + Duration::from_millis(100);
        assert!(worker.submit(0, &[1; AU_SAMPLES], timing(0, deadline)).unwrap());
        assert_eq!(observed.recv_timeout(timeout).unwrap(), (false, Some(1), Some(1)));
        assert!(worker.output.recv_timeout(timeout).unwrap().payload.unwrap().is_none());
        std::thread::sleep(deadline.saturating_duration_since(Instant::now()));

        let deadline = Instant::now() + Duration::from_millis(100);
        let first_fresh = timing(1024, deadline);
        assert!(worker.submit(0, &[8; AU_SAMPLES / 2], first_fresh).unwrap());
        assert_eq!(observed.recv_timeout(timeout).unwrap(), (false, None, None), "wait for a complete new AU before restarting");
        assert!(worker.output.recv_timeout(timeout).unwrap().payload.unwrap().is_none());
        assert!(worker.submit(0, &[9; AU_SAMPLES / 2], timing(1536, deadline)).unwrap());
        assert_eq!(observed.recv_timeout(timeout).unwrap(), (true, Some(8), Some(9)), "retain fresh PCM across the reset");
        assert!(worker.output.recv_timeout(timeout).unwrap().payload.unwrap().is_none());
        std::thread::sleep(deadline.saturating_duration_since(Instant::now()));

        let latest = timing(2048, Instant::now() + timeout);
        assert!(worker.submit(0, &[4; AU_SAMPLES], latest).unwrap());
        assert_eq!(observed.recv_timeout(timeout).unwrap(), (false, Some(4), Some(4)), "continued backlog must not restart again");
        assert_eq!(worker.output.recv_timeout(timeout).unwrap().timing, Some(first_fresh));
        let fresh = worker.output.recv_timeout(timeout).unwrap();
        assert_eq!(fresh.timing, Some(latest));
        assert_eq!(fresh.payload.unwrap(), Some(vec![4]));

        for (sample, ts) in [(5, 3072), (6, 4096)] {
            let next = timing(ts, Instant::now() + timeout);
            assert!(worker.submit(0, &[sample; AU_SAMPLES], next).unwrap());
            assert_eq!(observed.recv_timeout(timeout).unwrap(), (false, Some(sample), Some(sample)));
            assert_eq!(worker.output.recv_timeout(timeout).unwrap().timing, Some(next));
        }
        let deadline = Instant::now() + Duration::from_millis(100);
        assert!(worker.submit(0, &[7; AU_SAMPLES], timing(5120, deadline)).unwrap());
        assert_eq!(observed.recv_timeout(timeout).unwrap(), (false, Some(7), Some(7)));
        assert!(worker.output.recv_timeout(timeout).unwrap().payload.unwrap().is_none());
        std::thread::sleep(deadline.saturating_duration_since(Instant::now()));

        let next = timing(6144, Instant::now() + timeout);
        assert!(worker.submit(0, &[10; AU_SAMPLES], next).unwrap());
        assert_eq!(observed.recv_timeout(timeout).unwrap(), (true, Some(10), Some(10)), "fresh output must rearm recovery for a separate stall");
        assert_eq!(worker.output.recv_timeout(timeout).unwrap().timing, Some(next));
    }

    #[test]
    fn fresh_realtime_input_restarts_a_codec_with_expired_pending_audio() {
        use std::time::Duration;
        let owner = BufferedOwnership::default();
        owner.publish(true);
        let (calls, observed) = mpsc::channel();
        let worker = AacWorker::spawn_resettable(owner.subscribe(), 48_000, move |_, restart, pcm| {
            calls.send((restart, pcm[0])).unwrap();
            Ok(if restart { vec![vec![9]] } else { Vec::new() })
        }).unwrap();
        let deadline = Instant::now() + Duration::from_millis(100);
        let timing = |ts, live_until| AacTiming { ts, recover_until: None, live_until: Some(live_until), schedule: None, rtp_generation: None, playback_generation: None };
        let timeout = Duration::from_secs(1);
        assert!(worker.submit(0, &[1; AU_SAMPLES], timing(0, deadline)).unwrap());
        assert_eq!(observed.recv_timeout(timeout).unwrap(), (false, 1));
        assert!(worker.output.recv_timeout(timeout).unwrap().payload.unwrap().is_none());
        std::thread::sleep(deadline.saturating_duration_since(Instant::now()));
        assert!(worker.submit(0, &[2; AU_SAMPLES], timing(1024, deadline)).unwrap());
        let fresh = timing(2048, Instant::now() + timeout);
        assert!(worker.submit(0, &[9; AU_SAMPLES], fresh).unwrap());
        assert_eq!(observed.recv_timeout(timeout).unwrap(), (true, 9));
        let output = worker.output.recv_timeout(timeout).unwrap();
        assert_eq!(output.timing, Some(fresh));
        assert_eq!(output.payload.unwrap(), Some(vec![9]));
    }

    #[cfg(target_os = "android")]
    #[test]
    fn device_aac_music_stop_and_reconnect_cycles() {
        use std::{sync::Arc, time::Duration};
        let pcm: Vec<i16> = (0..AU_SAMPLES).map(|i| {
            (((i / CHANNELS) as f32 * 0.0576).sin() * 6000.) as i16
        }).collect();
        for cycle in 0..12 {
            let rate = if cycle % 2 == 0 { 44100 } else { 48000 };
            let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
            let mut context = crate::callback_context::Context::new(None);
            context.audio_shutdown = Some(shutdown.clone());
            let owner = BufferedOwnership::default();
            owner.publish(true);
            let encoder = AacEncoder::at_rate(rate).unwrap();
            let worker = crate::callback_context::sync_scope(context, || {
                AacWorker::start(encoder, owner.subscribe()).unwrap()
            });
            let mut packets = 0;
            let mut ts = 0;
            for _ in 0..30 {
                let timing = AacTiming { ts, recover_until: None, live_until: None, schedule: None, rtp_generation: None, playback_generation: None };
                assert!(worker.submit(0, &pcm, timing).unwrap());
                ts += crate::aac::FRAMES as u32;
                let output = worker.output.recv_timeout(Duration::from_secs(1)).unwrap();
                assert_eq!(output.generation, 0);
                if let Some(payload) = output.payload.unwrap() {
                    assert!(!payload.is_empty());
                    assert!(output.timing.is_some());
                    packets += 1;
                }
                if packets >= 4 { break; }
                std::thread::sleep(Duration::from_millis(5));
            }
            assert!(packets >= 4, "cycle={cycle} rate={rate}: music did not encode");
            // Retire with music still queued, without draining the output.
            for _ in 0..QUEUED_BLOCKS {
                let _ = worker.submit(0, &pcm, AacTiming {
                    ts, recover_until: None, live_until: None, schedule: None, rtp_generation: None, playback_generation: None
                }).unwrap();
                ts += crate::aac::FRAMES as u32;
            }
            let slot = parking_lot::Mutex::new(Some(shutdown.clone()));
            shutdown.finish();
            let started = Instant::now();
            drop(worker);
            assert!(crate::shutdown::stop_retaining(&slot, |old| {
                old.request(false);
                old.wait_done(Duration::from_secs(2))
            }), "cycle={cycle}: codec did not retire within normal stop budget");
            assert!(slot.lock().is_none());
            println!("AAC cycle={cycle} rate={rate} packets={packets} stop_ms={}", started.elapsed().as_millis());
        }
    }

    #[test]
    fn slow_codec_stop_is_bounded_and_reconnect_can_retry_after_retirement() {
        use std::{sync::Arc, time::Duration};
        struct EncoderRetirement(mpsc::Sender<()>, mpsc::Receiver<()>);
        impl Drop for EncoderRetirement {
            fn drop(&mut self) {
                let _ = self.0.send(());
                let _ = self.1.recv_timeout(Duration::from_secs(5));
            }
        }
        let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
        let mut context = crate::callback_context::Context::new(None);
        context.audio_shutdown = Some(shutdown.clone());
        let (started, retiring) = mpsc::channel();
        let (release, blocked) = mpsc::channel();
        let encoder = EncoderRetirement(started, blocked);
        let owner = BufferedOwnership::default();
        let worker = crate::callback_context::sync_scope(context, || {
            AacWorker::spawn(owner.subscribe(), move |_, _| {
                let _ = &encoder;
                Ok(Vec::new())
            }).unwrap()
        });
        drop(worker);
        retiring.recv_timeout(Duration::from_secs(1)).unwrap();
        shutdown.finish();
        let slot = parking_lot::Mutex::new(Some(shutdown.clone()));
        let began = Instant::now();
        let stopped = crate::shutdown::stop_retaining(&slot, |old| {
            old.request(false);
            old.wait_done(Duration::from_millis(20))
        });
        let elapsed = began.elapsed();
        let retained = slot.lock().as_ref().is_some_and(|old| Arc::ptr_eq(old, &shutdown));
        release.send(()).unwrap();
        assert!(!stopped && retained, "unfinished codec must retain its original engine");
        assert!(elapsed < Duration::from_secs(1), "stop blocked beyond its budget");
        assert!(crate::shutdown::stop_retaining(&slot, |old| old.wait_done(Duration::from_secs(1))));
        assert!(slot.lock().is_none(), "completed engine must no longer block reconnect");
    }

    #[test]
    fn engine_completion_waits_for_encoder_destructor_without_blocking_worker_drop() {
        use std::{sync::Arc, time::Duration};
        struct EncoderRetirement(mpsc::Sender<()>, mpsc::Receiver<()>);
        impl Drop for EncoderRetirement {
            fn drop(&mut self) {
                let _ = self.0.send(());
                let _ = self.1.recv_timeout(Duration::from_secs(5));
            }
        }
        let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
        let mut context = crate::callback_context::Context::new(None);
        context.audio_shutdown = Some(shutdown.clone());
        let (started, retiring) = mpsc::channel();
        let (release, blocked) = mpsc::channel();
        let encoder = EncoderRetirement(started, blocked);
        let owner = BufferedOwnership::default();
        let worker = crate::callback_context::sync_scope(context, || {
            AacWorker::spawn(owner.subscribe(), move |_, _| {
                let _ = &encoder;
                Ok(Vec::new())
            }).unwrap()
        });
        // Dropping channels must stay nonblocking on the real-time pump.
        drop(worker);
        retiring.recv_timeout(Duration::from_secs(1)).unwrap();
        shutdown.finish();
        let completed_before_encoder_release = shutdown.wait_done(Duration::from_millis(5));
        release.send(()).unwrap();
        assert!(shutdown.wait_done(Duration::from_secs(1)));
        assert!(!completed_before_encoder_release, "engine retired before its AAC codec");
    }

    #[test]
    fn full_output_queue_retires_without_joining_or_finishing_another_engine() {
        use std::{sync::Arc, time::Duration};
        let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
        let next = Arc::new(crate::shutdown::EngineShutdown::new());
        let mut context = crate::callback_context::Context::new(None);
        context.audio_shutdown = Some(shutdown.clone());
        let owner = BufferedOwnership::default();
        owner.publish(true);
        let worker = crate::callback_context::sync_scope(context, || {
            AacWorker::spawn(owner.subscribe(), |_, _| {
                Ok(vec![vec![1]; QUEUED_BLOCKS + 3])
            }).unwrap()
        });
        let timing = AacTiming { ts: 0, recover_until: None, live_until: None, schedule: None, rtp_generation: None, playback_generation: None };
        worker.submit(0, &[1; AU_SAMPLES], timing).unwrap();
        worker.output.recv_timeout(Duration::from_secs(1)).unwrap();
        shutdown.finish();
        next.finish();
        assert!(!shutdown.wait_done(Duration::from_millis(5)));
        assert!(next.wait_done(Duration::ZERO));
        // Results still exceed queue capacity. Dropping both channel ends
        // must unblock send, then release the old engine's guard.
        drop(worker);
        assert!(shutdown.wait_done(Duration::from_secs(1)));
    }

    #[test]
    fn worker_panic_still_retires_its_encoder_before_engine_completion() {
        use std::{sync::Arc, time::Duration};
        struct EncoderRetirement(mpsc::Sender<()>);
        impl Drop for EncoderRetirement {
            fn drop(&mut self) { let _ = self.0.send(()); }
        }
        let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
        let mut context = crate::callback_context::Context::new(None);
        context.audio_shutdown = Some(shutdown.clone());
        let (released, retired) = mpsc::channel();
        let encoder = EncoderRetirement(released);
        let owner = BufferedOwnership::default();
        owner.publish(true);
        let worker = crate::callback_context::sync_scope(context, || {
            AacWorker::spawn(owner.subscribe(), move |_, _| {
                let _ = &encoder;
                panic!("intentional AAC worker panic");
            }).unwrap()
        });
        shutdown.finish();
        worker.submit(0, &[1; AU_SAMPLES], AacTiming {
            ts: 0, recover_until: None, live_until: None, schedule: None, rtp_generation: None, playback_generation: None
        }).unwrap();
        assert!(shutdown.wait_done(Duration::from_secs(1)));
        retired.recv_timeout(Duration::from_secs(1)).unwrap();
        assert!(matches!(worker.output.recv_timeout(Duration::from_secs(1)),
            Err(mpsc::RecvTimeoutError::Disconnected)));
    }

    #[test]
    fn aac_timeline_preserves_source_positions_across_gaps_and_recovery() {
        let mark = Instant::now();
        let packet = |ts, recover_until| AacTiming { ts, recover_until, live_until: None, schedule: None, rtp_generation: None, playback_generation: None };
        let mut pcm = AacInput::default();
        let mut ready = Vec::new();
        pcm.prepare(&[1; 352 * CHANNELS], packet(0, None), &mut ready);
        assert!(ready.is_empty());
        pcm.prepare(&[2; 704 * CHANNELS], packet(352, Some(mark)), &mut ready);
        assert_eq!(ready.len(), AU_SAMPLES);
        assert!(ready[352 * CHANNELS..].iter().all(|&sample| sample == 2));
        // The following input arrives after one expired slot.
        pcm.prepare(&[3; AU_SAMPLES], packet(1408, None), &mut ready);
        assert_eq!(ready, vec![3; AU_SAMPLES]);
        pcm.prepare(&[4; AU_SAMPLES], packet(2432, None), &mut ready);
        assert_eq!(ready, vec![4; AU_SAMPLES]);
        assert_eq!(pcm.submitted.pop_front(), Some(packet(0, Some(mark))));
        assert_eq!(pcm.submitted.pop_front(), Some(packet(1408, None)));
        assert_eq!(pcm.submitted.pop_front(), Some(packet(2432, None)));
    }

    #[test]
    fn aac_feedback_skips_a_frame_prepared_across_ownership_generations() {
        let timing = |ts, rtp_generation| AacTiming { ts, recover_until: None, live_until: None, schedule: None, rtp_generation, playback_generation: None };
        let mut pcm = AacInput::default();
        let mut ready = Vec::new();
        pcm.prepare(&[1; AU_SAMPLES / 2], timing(0, Some(0)), &mut ready);
        pcm.prepare(&[2; AU_SAMPLES / 2], timing((crate::aac::FRAMES / 2) as u32, Some(1)), &mut ready);
        assert_eq!(ready.len(), AU_SAMPLES);
        assert_eq!(pcm.submitted.pop_front(), Some(timing(0, None)));

        pcm.prepare(&[3; AU_SAMPLES], timing(crate::aac::FRAMES as u32, Some(1)), &mut ready);
        assert_eq!(pcm.submitted.pop_front(), Some(timing(crate::aac::FRAMES as u32, Some(1))));
    }

    #[test]
    fn stalled_encoder_never_blocks_submission_and_old_generation_is_discarded() {
        let owner = BufferedOwnership::default();
        owner.publish(true);
        let (started, begun) = mpsc::channel();
        let (release, blocked) = mpsc::channel();
        let worker = AacWorker::spawn(owner.subscribe(), move |generation, pcm| {
            if generation == 0 {
                started.send(()).unwrap();
                blocked.recv().unwrap();
            }
            Ok(vec![vec![pcm[0] as u8]])
        }).unwrap();
        let timeout = std::time::Duration::from_secs(1);
        let timing = AacTiming { ts: 0, recover_until: None, live_until: None, schedule: None, rtp_generation: None, playback_generation: None };
        assert!(worker.submit(0, &[1; AU_SAMPLES], timing).unwrap());
        begun.recv_timeout(timeout).unwrap();
        assert!(worker.try_output().unwrap().is_none());
        for _ in 0..QUEUED_BLOCKS { assert!(worker.submit(0, &[2; AU_SAMPLES], timing).unwrap()); }
        assert!(!worker.submit(0, &[3; AU_SAMPLES], timing).unwrap());
        owner.publish(false);
        owner.publish(true);
        release.send(()).unwrap();
        let deadline = std::time::Instant::now() + timeout;
        while !worker.submit(1, &[9; AU_SAMPLES], timing).unwrap() {
            assert!(std::time::Instant::now() < deadline);
            std::thread::yield_now();
        }
        let result = worker.output.recv_timeout(timeout).unwrap();
        assert_eq!(result.generation, 1);
        assert_eq!(result.payload.unwrap(), Some(vec![9]));
        assert!(worker.try_output().unwrap().is_none());
    }
}
