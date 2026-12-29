//! MediaCodec runs independently of the real-time audio pump.
use crate::{aac::AacEncoder, audio_pacing::StageSpan, buffered_ownership::Ownership};
use std::{collections::VecDeque, io, sync::{Arc, atomic::{AtomicU64, Ordering}, mpsc::{self, Receiver, SyncSender, TryRecvError, TrySendError}}, time::{Duration, Instant}};
use tokio::sync::watch;

// A 352-frame mixer block represents about 7–8 ms at the supported rates.
pub(super) const QUEUED_BLOCKS: usize = 8;
// Buffered TCP audio (type=103) tolerates deeper encoder buffering without real-time expiry.
pub(super) const BUFFERED_QUEUED_BLOCKS: usize = 24;
const CHANNELS: usize = crate::audio_out::CHANNELS;
const AU_SAMPLES: usize = crate::aac::FRAMES * CHANNELS;
const RECOVERY_GOOD_CALLS: u8 = 3;
const RECOVERY_EXPIRED_UNITS: u8 = 3;
const RECOVERY_RESTART_INTERVAL: Duration = Duration::from_secs(1);
const NO_INPUT_DROP: u64 = u64::MAX;

const BLOCK_SAMPLES: usize = crate::audio_out::SAMPLES_PER_PACKET * CHANNELS;

pub(super) fn recovered_blocks(samples: usize) -> usize {
    (samples / BLOCK_SAMPLES).saturating_sub(1)
}

struct CodecRecovery {
    timely_calls: u8,
    expired_units: u8,
    restart_after: Instant,
    stalled_after: Instant,
}

impl CodecRecovery {
    fn new(completed: Instant) -> Self {
        let retry = completed + RECOVERY_RESTART_INTERVAL;
        Self { timely_calls: 0, expired_units: 0, restart_after: retry, stalled_after: retry }
    }

    fn observe_batch(&mut self, probe: bool, all_timely: bool) {
        // A drain only observes already submitted audio. Count at most one
        // successful call, and never let a timely tail hide a late AU.
        if !all_timely {
            self.timely_calls = 0;
        } else if !probe {
            self.timely_calls = self.timely_calls.saturating_add(1);
        }
    }

    fn recovered(&self, now: Instant) -> bool {
        // Even a fast replacement may briefly catch up during a scheduling
        // stall. Sustained progress never shortens the minimum reset interval.
        now >= self.restart_after && self.timely_calls >= RECOVERY_GOOD_CALLS
    }

    fn can_retry(&self, now: Instant, saturated: bool) -> bool {
        // A completely silent replacement cannot reach an expired-output threshold.
        // Only retry a silent codec when it cannot admit the next AU and has made
        // no progress for a full cooldown. An empty poll is not progress.
        now >= self.restart_after && (self.expired_units >= RECOVERY_EXPIRED_UNITS ||
            (saturated && now >= self.stalled_after))
    }
}

#[derive(Clone, Copy, Default)]
struct MediaCut {
    epoch: u64,
    floor: Option<u32>,
}

struct Input {
    generation: u64,
    media_cut: MediaCut,
    pcm: Box<[i16]>,
    timing: AacTiming,
    mix: Option<MediaMix>,
}

pub(super) struct MediaMix {
    pub frames: Box<[MediaFrame]>,
    pub epoch: u64,
}

#[derive(Clone, Copy, Default)]
pub(super) struct MediaFrame {
    pub gain: Option<f32>,
    pub ingress_fade: Option<f32>,
    pub auxiliary: [i32; CHANNELS],
    pub splice: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) struct FadeTag {
    epoch: u64,
    ownership_generation: u64,
    playback_generation: Option<u64>,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub(super) enum AuxiliaryPcm {
    #[default]
    None,
    Mixed,
    Only,
    // Buffered type 103 has already combined music with navigation or speech.
    Premixed,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) struct AacTiming {
    pub ts: u32,
    pub recover_until: Option<Instant>,
    pub live_until: Option<Instant>,
    pub schedule: Option<crate::audio_out::SampleSchedule>,
    pub rtp_generation: Option<u64>,
    pub playback_generation: Option<u64>,
    pub auxiliary: AuxiliaryPcm,
    pub media_fade: Option<FadeTag>,
}

impl AacTiming {
    fn recovery_due(self, now: Instant, step: Duration, next: Self) -> bool {
        // A descheduled encoder can also have an ordinary live AU near expiry.
        // Drain once before feeding another complete AU, never extend its TTL.
        self.live_until.is_some() && next.live_until.is_some() &&
            self.auxiliary == AuxiliaryPcm::None && next.auxiliary == AuxiliaryPcm::None &&
            self.rtp_generation.is_some() && self.rtp_generation == next.rtp_generation &&
            self.playback_generation == next.playback_generation &&
            self.deadline().is_some_and(|d| d > now && d - now <= step * 2)
    }

    pub fn live_expired(self, now: Instant) -> bool {
        self.live_until.is_some_and(|deadline| now >= deadline)
    }

    pub fn deadline(self) -> Option<Instant> {
        match (self.live_until, self.recover_until) {
            (Some(live), Some(recovery)) => Some(live.min(recovery)),
            (live, recovery) => live.or(recovery),
        }
    }

    fn merge(&mut self, next: Self) {
        if let Some(schedule) = &mut self.schedule {
            if schedule.navigation_probe != next.schedule.and_then(|other| other.navigation_probe) {
                schedule.navigation_probe = None;
            }
        }
        if self.rtp_generation != next.rtp_generation { self.rtp_generation = None; }
        if self.playback_generation != next.playback_generation { self.playback_generation = None; }
        if self.auxiliary != next.auxiliary {
            self.auxiliary = if self.auxiliary == AuxiliaryPcm::Premixed || next.auxiliary == AuxiliaryPcm::Premixed {
                AuxiliaryPcm::Premixed
            } else { AuxiliaryPcm::Mixed };
        }
        if let Some(at) = next.recover_until {
            self.recover_until = Some(self.recover_until.map_or(at, |old| old.min(at)));
        }
        if let Some(at) = next.live_until {
            self.live_until = Some(self.live_until.map_or(at, |old| old.min(at)));
        }
    }

    fn advance(&mut self, frames: u32) {
        self.ts = self.ts.wrapping_add(frames);
        if let Some(schedule) = &mut self.schedule { schedule.advance(frames); }
    }

    fn trim_expired_recovery(self, pcm: &[i16], now: Instant, step: Duration) -> (&[i16], Self) {
        let Some(first) = self.recover_until else { return (pcm, self); };
        // Only a mixer batch ends in a full, separately reserved current slot.
        if pcm.len() % BLOCK_SAMPLES != 0 { return (pcm, self); }
        let blocks = recovered_blocks(pcm.len());
        let expired = (0..blocks).take_while(|&i| now >= first + step * i as u32).count();
        let mut timing = self;
        timing.advance((expired * BLOCK_SAMPLES / CHANNELS) as u32);
        if expired != 0 {
            timing.recover_until = (expired < blocks).then(|| first + step * expired as u32);
        }
        (&pcm[expired * BLOCK_SAMPLES..], timing)
    }
}

#[derive(Default)]
struct AacInput {
    partial: Vec<i16>,
    partial_mix: Vec<PartialMediaFrame>,
    timing: Option<AacTiming>,
    submitted: VecDeque<AacTiming>,
    partial_pieces: Vec<PartialPiece>,
    fade_tag: Option<FadeTag>,
    fade_frames: usize,
    fade_position: usize,
    splice_at_next_input: Option<FadeTag>,
}

#[derive(Clone, Copy, Default)]
struct PartialMediaFrame {
    media: MediaFrame,
    scope: Option<FadeTag>,
}

impl PartialMediaFrame {
    fn splice(self) -> Option<FadeTag> { self.scope.filter(|_| self.media.splice) }
}

struct PartialPiece {
    end: usize,
    timing: AacTiming,
    retired: bool,
}

impl AacInput {
    fn retire_partial_splice(&mut self) {
        self.splice_at_next_input = self.splice_at_next_input.or_else(||
            self.partial_mix.iter().rev().find_map(|frame| frame.splice()));
    }

    fn retry_splice(&mut self, tag: FadeTag) {
        if let Some(frame) = self.partial_mix.iter_mut().find(|frame|
            frame.scope == Some(tag) && frame.media.gain.is_some()) {
            frame.media.splice = true;
        } else {
            self.splice_at_next_input = Some(tag);
        }
    }

    fn clear_partial(&mut self) {
        self.partial.clear();
        self.partial_mix.clear();
        self.partial_pieces.clear();
        self.timing = None;
    }

    fn retire_partial_media(&mut self, floor: Option<u32>) {
        // A hard floor always wins, including a second cut before the next input.
        let Some(timing) = self.timing.filter(|t| t.auxiliary != AuxiliaryPcm::None &&
            floor.is_none_or(|floor| (t.ts.wrapping_sub(floor) as i32) >= 0)) else {
            self.clear_partial();
            return;
        };
        if timing.auxiliary == AuxiliaryPcm::Premixed {
            // Retain the prompt at its own RTP position. Other mixer blocks in
            // this partial AU can still be known to contain only old music.
            let mut start = 0;
            for piece in &self.partial_pieces {
                if piece.timing.auxiliary != AuxiliaryPcm::Premixed {
                    self.partial[start..piece.end].fill(0);
                }
                start = piece.end;
            }
        } else {
            self.partial.fill(0);
            for frame in &mut self.partial_mix {
                let auxiliary = frame.media.auxiliary;
                *frame = PartialMediaFrame::default();
                frame.media.auxiliary = auxiliary;
            }
        }
    }

    fn trim_partial_recovery(&mut self, now: Instant) -> usize {
        let mut expired = 0;
        let mut begin = 0;
        for piece in &mut self.partial_pieces {
            if !piece.retired && piece.timing.deadline().is_some_and(|at| now >= at) {
                // A later recovery can expire before an earlier live block. Keep the earlier
                // PCM and its RTP position, using silence only for the expired interval.
                self.partial[begin..piece.end].fill(0);
                if !self.partial_mix.is_empty() {
                    let mix = &mut self.partial_mix[begin / CHANNELS..piece.end / CHANNELS];
                    let splice = mix.iter().rev().find_map(|frame| frame.splice());
                    mix.fill(PartialMediaFrame::default());
                    mix[0].media.splice = splice.is_some();
                    mix[0].scope = splice;
                }
                piece.retired = true;
                expired += (piece.end - begin) / CHANNELS;
            }
            begin = piece.end;
        }
        if expired == 0 { return 0; }
        let Some(first) = self.partial_pieces.iter().position(|piece| !piece.retired) else {
            self.retire_partial_splice();
            self.clear_partial();
            return expired;
        };
        let prefix = first.checked_sub(1).map_or(0, |index| self.partial_pieces[index].end);
        if prefix > 0 {
            self.partial.drain(..prefix);
            if !self.partial_mix.is_empty() {
                let first_scope = self.partial_mix[prefix / CHANNELS].scope;
                let splice = self.partial_mix.drain(..prefix / CHANNELS).any(|frame|
                    frame.splice().is_some_and(|tag| Some(tag) == first_scope));
                self.partial_mix[0].media.splice |= splice;
            }
            self.partial_pieces.drain(..first);
            for piece in &mut self.partial_pieces { piece.end -= prefix; }
        }
        let mut retained = self.partial_pieces.iter().filter(|piece| !piece.retired);
        let mut start = retained.next().unwrap().timing;
        for piece in retained { start.merge(piece.timing); }
        self.timing = Some(start);
        expired
    }

    #[cfg(test)]
    fn prepare(&mut self, pcm: &[i16], timing: AacTiming, ready: &mut Vec<i16>) {
        self.prepare_at_rate(pcm, timing, ready, crate::audio_pacing::period(48_000));
    }

    #[cfg(test)]
    fn prepare_at_rate(&mut self, pcm: &[i16], timing: AacTiming, ready: &mut Vec<i16>, step: Duration) {
        self.prepare_after_trim(pcm, &[], None, timing, ready, step, false);
    }

    fn partial_len_for(&self, timing: AacTiming, trimmed_recovery: bool) -> usize {
        let Some(start) = self.timing else { return 0; };
        let expected = start.ts.wrapping_add((self.partial.len() / CHANNELS) as u32);
        let gap = timing.ts.wrapping_sub(expected) as i32;
        if gap == 0 { return self.partial.len(); }
        // Preserve the auxiliary tail's original slots through a media gap.
        // A navigation/assistant-only tail can also straddle a media restart.
        let preserve = trimmed_recovery || matches!(start.auxiliary, AuxiliaryPcm::Mixed | AuxiliaryPcm::Only);
        if preserve && gap > 0 && start.rtp_generation == timing.rtp_generation &&
            (start.playback_generation == timing.playback_generation || start.auxiliary == AuxiliaryPcm::Only) {
            let padding = (gap as usize).min((AU_SAMPLES - self.partial.len()) / CHANNELS) * CHANNELS;
            return self.partial.len() + padding;
        }
        0
    }

    fn prepare_after_trim(&mut self, mut pcm: &[i16], mut mix: &[MediaFrame], scope: Option<FadeTag>,
                          mut timing: AacTiming, ready: &mut Vec<i16>, step: Duration, trimmed_recovery: bool) {
        ready.clear();
        let partial_len = self.partial_len_for(timing, trimmed_recovery);
        if partial_len == 0 {
            self.retire_partial_splice();
            self.clear_partial();
        } else if partial_len > self.partial.len() {
            // Keep the live partial on its original clock. Pad only up to its AU
            // boundary; a larger gap is still a discontinuity between packets.
            let start = self.timing.unwrap();
            if self.partial_pieces.is_empty() {
                self.partial_pieces.push(PartialPiece { end: self.partial.len(), timing: start, retired: false });
            }
            self.partial.resize(partial_len, 0);
            if !self.partial_mix.is_empty() {
                self.partial_mix.resize(partial_len / CHANNELS, PartialMediaFrame::default());
            }
            self.partial_pieces.push(PartialPiece { end: partial_len, timing: start, retired: true });
            self.finish_unit(ready);
        }
        let mut recovered_samples = if timing.recover_until.is_some() {
            // Explicit synthetic AU inputs may contain only a single tagged recovery block.
            recovered_blocks(pcm.len()).max(1) * BLOCK_SAMPLES
        } else { 0 };
        while !pcm.is_empty() {
            let mut take = pcm.len().min(AU_SAMPLES - self.partial.len());
            if recovered_samples > 0 {
                let until_next = (recovered_samples - 1) % BLOCK_SAMPLES + 1;
                take = take.min(until_next);
            }
            // Gateway speech may be in a recovered MEDIA block or straddle
            // two AUs. Attribute it only to the samples kept in this piece.
            let piece_timing = if !mix.is_empty() && timing.auxiliary != AuxiliaryPcm::None {
                let audible = mix[..take / CHANNELS].iter().any(|frame| frame.auxiliary != [0; CHANNELS]);
                if audible { timing } else { AacTiming { auxiliary: AuxiliaryPcm::None, ..timing } }
            } else if recovered_samples > 0 {
                AacTiming { auxiliary: AuxiliaryPcm::None, ..timing }
            } else { timing };
            let track_pieces = timing.deadline().is_some() || timing.auxiliary == AuxiliaryPcm::Premixed;
            if track_pieces && self.partial_pieces.is_empty() && !self.partial.is_empty() {
                self.partial_pieces.push(PartialPiece { end: self.partial.len(), timing: self.timing.unwrap(), retired: false });
            }
            if track_pieces || !self.partial_pieces.is_empty() {
                self.partial_pieces.push(PartialPiece { end: self.partial.len() + take, timing: piece_timing, retired: false });
            }
            let start = self.timing.get_or_insert(piece_timing);
            // The AU may contain PCM prepared on both sides of a handover even
            // when the worker admitted the blocks under one current ownership generation.
            start.merge(piece_timing);
            if !mix.is_empty() || !self.partial_mix.is_empty() {
                let existing_frames = self.partial.len() / CHANNELS;
                let added_frames = take / CHANNELS;
                self.partial_mix.resize(existing_frames, PartialMediaFrame::default());
                if mix.is_empty() {
                    self.partial_mix.resize(existing_frames + added_frames, PartialMediaFrame::default());
                } else {
                    self.partial_mix.extend(mix[..added_frames].iter().copied().map(|media|
                        PartialMediaFrame { media, scope }));
                    self.partial_mix[existing_frames].media.splice |= self.splice_at_next_input.take().is_some_and(|tag| Some(tag) == scope);
                    mix = &mix[added_frames..];
                }
            }
            self.partial.extend_from_slice(&pcm[..take]);
            pcm = &pcm[take..];
            let frames = (take / CHANNELS) as u32;
            timing.advance(frames);
            if recovered_samples > 0 {
                recovered_samples -= take;
                if recovered_samples == 0 { timing.recover_until = None; }
                else if recovered_samples % BLOCK_SAMPLES == 0 {
                    timing.recover_until = timing.recover_until.map(|deadline| deadline + step);
                }
            }
            self.finish_unit(ready);
        }
    }

    fn finish_unit(&mut self, ready: &mut Vec<i16>) {
        if self.partial.len() == AU_SAMPLES {
            let mut timing = self.timing.unwrap();
            for (samples, frame) in self.partial.chunks_exact_mut(CHANNELS).zip(&self.partial_mix) {
                if frame.scope.is_some() && self.fade_tag != frame.scope {
                    self.fade_tag = frame.scope;
                    self.fade_position = self.fade_frames;
                }
                if frame.splice().is_some() { self.fade_position = 0; }
                // A track fade belongs to the surviving PCM, even across AU boundaries.
                // Recovery can further cap that envelope without applying it twice.
                let mut fade = frame.media.ingress_fade.unwrap_or(1.0);
                if frame.media.gain.is_some() && self.fade_position < self.fade_frames {
                    fade = fade.min(crate::audio_pacing::media_fade_gain(self.fade_position, self.fade_frames));
                    self.fade_position += 1;
                    timing.media_fade = self.fade_tag;
                }
                let gain = frame.media.gain.unwrap_or(1.0) * fade;
                for (sample, auxiliary) in samples.iter_mut().zip(frame.media.auxiliary) {
                    *sample = super::mix_media_sample(*sample, auxiliary, gain);
                }
            }
            ready.extend_from_slice(&self.partial);
            if let Some(schedule) = &mut timing.schedule {
                if schedule.navigation_probe.is_some() && self.partial_pieces.iter().any(|piece| piece.retired) {
                    schedule.navigation_probe = None;
                }
            }
            self.submitted.push_back(timing);
            self.clear_partial();
        }
    }
}

pub(super) struct Output {
    pub generation: u64,
    pub payload: io::Result<Option<Vec<u8>>>,
    pub encode_span: StageSpan,
    pub timing: Option<AacTiming>,
    pub observation: Option<crate::audio_levels::CodecObservation>,
}

enum CodecRequest<'a> {
    Drain,
    Encode { restart: bool, pcm: &'a [i16], stages: &'a mut crate::audio_levels::AacRestartStages },
}

pub(super) struct AacWorker {
    input: SyncSender<Input>,
    output: Receiver<Output>,
    ownership: watch::Receiver<Ownership>,
    input_drop_generation: Arc<AtomicU64>,
    fade_epoch: Arc<AtomicU64>,
    media_cut: MediaCut,
    fade_retry: watch::Sender<Option<FadeTag>>,
    queue_capacity: usize,
}

impl AacWorker {
    pub fn start(encoder: AacEncoder, ownership: watch::Receiver<Ownership>, realtime: bool) -> io::Result<Self> {
        let rate = encoder.sample_rate();
        let mut encoder = Some(encoder);
        let mut previous = ownership.borrow().losses;
        let capacity = if realtime { QUEUED_BLOCKS } else { BUFFERED_QUEUED_BLOCKS };
        Self::spawn_resettable_with_capacity(ownership, rate, capacity, move |generation, request| {
            let CodecRequest::Encode { restart, pcm, stages } = request else {
                // encode(&[]) can still submit buffered PCM. A pre-reset check must only
                // dequeue existing outputs, without changing the input timeline.
                return match encoder.as_mut() {
                    Some(codec) if generation == previous => codec.drain(),
                    _ => Ok(Vec::new()),
                };
            };
            if generation != previous || restart {
                let start = Instant::now();
                drop(encoder.take());
                stages.release_us = start.elapsed().as_micros() as u64;
                previous = generation;
            }
            if encoder.is_none() {
                let start = Instant::now();
                let created = AacEncoder::realtime(rate);
                stages.create_us = start.elapsed().as_micros() as u64;
                encoder = Some(created?);
            }
            let start = restart.then(Instant::now);
            let result = encoder.as_mut().unwrap().encode(pcm);
            if let Some(start) = start { stages.first_encode_us = start.elapsed().as_micros() as u64; }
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

    #[cfg(test)]
    fn spawn_resettable(
        ownership: watch::Receiver<Ownership>,
        rate: u32,
        mut encode: impl FnMut(u64, bool, &[i16]) -> io::Result<Vec<Vec<u8>>> + Send + 'static,
    ) -> io::Result<Self> {
        Self::spawn_resettable_with_capacity(ownership, rate, QUEUED_BLOCKS, move |generation, request| match request {
            CodecRequest::Drain => Ok(Vec::new()),
            CodecRequest::Encode { restart, pcm, .. } => encode(generation, restart, pcm),
        })
    }

    #[cfg(test)]
    pub(super) fn spawn_with_drain(
        ownership: watch::Receiver<Ownership>,
        mut encode: impl FnMut(u64, bool, &[i16]) -> io::Result<Vec<Vec<u8>>> + Send + 'static,
        mut drain: impl FnMut() -> io::Result<Vec<Vec<u8>>> + Send + 'static,
    ) -> io::Result<Self> {
        Self::spawn_resettable_with_capacity(ownership, 48_000, QUEUED_BLOCKS, move |generation, request| match request {
            CodecRequest::Drain => drain(),
            CodecRequest::Encode { restart, pcm, .. } => encode(generation, restart, pcm),
        })
    }

    fn spawn_resettable_with_capacity(
        ownership: watch::Receiver<Ownership>,
        rate: u32,
        queue_capacity: usize,
        encode: impl FnMut(u64, CodecRequest<'_>) -> io::Result<Vec<Vec<u8>>> + Send + 'static,
    ) -> io::Result<Self> {
        let (input, jobs) = mpsc::sync_channel::<Input>(queue_capacity);
        let (results, output) = mpsc::sync_channel(queue_capacity);
        let worker_owner = ownership.clone();
        let input_drop_generation = Arc::new(AtomicU64::new(NO_INPUT_DROP));
        let input_drops = input_drop_generation.clone();
        let fade_epoch = Arc::new(AtomicU64::new(0));
        let (fade_retry, mut worker_fade_retry) = watch::channel(None);
        let worker_fade_epoch = fade_epoch.clone();
        let block_period = crate::audio_pacing::period(rate);
        let fade_frames = crate::audio_pacing::media_fade_frames(rate) as usize;
        let context = crate::callback_context::current();
        let retirement = context.as_ref()
            .and_then(|context| context.audio_shutdown.as_ref())
            .map(|shutdown| shutdown.track_audio_thread());
        std::thread::Builder::new().name("hypercar-aac".into()).spawn(move || {
            // Local drop order matters, including early return and panic:
            // the captured codec must finish stop/delete before acknowledging
            // engine retirement. Dropping AacWorker itself never joins here.
            let _retirement = retirement;
            let mut encode = encode;
            if let Some(context) = context {
                crate::callback_context::sync_scope(context, || crate::audio_thread::prioritize("aac"));
            } else {
                crate::audio_thread::prioritize("aac");
            }
            let mut generation = None;
            let mut media_cut = 0;
            let mut pcm = AacInput::default();
            let mut ready = Vec::new();
            let mut recovery: Option<CodecRecovery> = None;
            let mut can_catch_up = false;
            let mut probe_armed = true;
            let mut last_early = None;
            let mut reset_required = false;
            let mut retry_input = None;
            let mut diagnostics = crate::audio_levels::AacRecovery::default();
            loop {
                let retrying = retry_input.is_some();
                let Some(job) = retry_input.take().or_else(|| jobs.recv().ok()) else { break; };
                let state = *worker_owner.borrow();
                if !state.owned || state.losses != job.generation { continue; }
                let now = Instant::now();
                if generation != Some(job.generation) {
                    generation = Some(job.generation);
                    last_early = None;
                    pcm = AacInput { fade_frames, fade_position: fade_frames, ..AacInput::default() };
                    recovery = None;
                    can_catch_up = false;
                    probe_armed = true;
                    reset_required = false;
                    diagnostics = Default::default();
                }
                if media_cut != job.media_cut.epoch {
                    // A true transport cut, not a repeated INIT. Do this in FIFO order
                    // so even a delayed job can't join old music to the next track.
                    media_cut = job.media_cut.epoch;
                    pcm.retire_partial_media(job.media_cut.floor);
                }
                // Accepted PCM keeps its original splice across a source transition.
                // A lost splice may only be retried within the same source and grant.
                let scope = job.mix.as_ref().map(|mix| FadeTag { epoch: mix.epoch,
                    ownership_generation: job.generation, playback_generation: job.timing.playback_generation });
                if scope.is_some() && pcm.splice_at_next_input != scope { pcm.splice_at_next_input = None; }
                let mix = job.mix.as_ref().map_or(&[][..], |mix| &mix.frames);
                if job.timing.live_expired(now) {
                    diagnostics.expired_input_frames += (job.pcm.len() / CHANNELS) as u64;
                    if mix.iter().any(|frame| frame.splice) { pcm.splice_at_next_input = scope; }
                    input_drops.store(job.generation, Ordering::Release);
                    continue;
                }
                let expired_partial = pcm.trim_partial_recovery(now);
                if expired_partial != 0 {
                    diagnostics.trimmed_frames += expired_partial as u64;
                    input_drops.store(job.generation, Ordering::Release);
                }
                let submitted = pcm.submitted.len();
                let stale_codec = pcm.submitted.front().is_some_and(|timing| timing.live_expired(now));
                if recovery.as_ref().is_some_and(|state| state.recovered(now)) { recovery = None; }
                let (samples, timing) = job.timing.trim_expired_recovery(&job.pcm, now, block_period);
                let trimmed_recovery = samples.len() != job.pcm.len();
                let trimmed_frames = (job.pcm.len() - samples.len()) / CHANNELS;
                let new_units = (pcm.partial_len_for(timing, trimmed_recovery) + samples.len()) / AU_SAMPLES;
                let saturated = submitted + new_units > rate as usize / AU_SAMPLES;
                // After a scheduling gap even a healthy codec can have four or
                // more AUs in flight. Give it one complete input to catch up,
                // bounded by the same FIFO scope as the pre-reset drain. Keep
                // each original timestamp and deadline, including expired AUs.
                let same_fifo = stale_codec && submitted <= QUEUED_BLOCKS && timing.live_until.is_some()
                    && pcm.submitted.iter().all(|t| t.playback_generation == timing.playback_generation
                        && t.rtp_generation == timing.rtp_generation);
                let catch_up = !reset_required && same_fifo && recovery.is_none() && can_catch_up && !saturated
                    && submitted + new_units <= QUEUED_BLOCKS;
                let can_restart = reset_required || stale_codec && !catch_up &&
                    recovery.as_ref().is_none_or(|state| state.can_retry(now, saturated));
                // One zero-timeout read at the point where a reset would discard a
                // complete input. Do not spend another mixer tick or change any TTL.
                // An already encoded music AU may expire behind the next vendor input call.
                // Read it once, without waiting, preserving the original FIFO and deadlines.
                let early = !retrying && !stale_codec && !reset_required && recovery.is_none() && new_units != 0 &&
                    submitted <= QUEUED_BLOCKS && pcm.submitted.front().is_some_and(|&head|
                        Some(head) != last_early && head.recovery_due(now, block_period, timing) &&
                        pcm.submitted.iter().all(|t| t.auxiliary == AuxiliaryPcm::None &&
                            t.rtp_generation == timing.rtp_generation && t.playback_generation == timing.playback_generation));
                let probe = early || (can_restart && new_units != 0 && probe_armed && !reset_required && same_fifo);
                // The zero-timeout probe retries this same job. Commit its prefix
                // discard and splice only when consuming the input for real.
                if trimmed_recovery && !probe {
                    diagnostics.trimmed_frames += trimmed_frames as u64;
                    if mix.get(..trimmed_frames).is_some_and(|retired| retired.iter().any(|frame| frame.splice)) {
                        pcm.splice_at_next_input = scope;
                    }
                    input_drops.store(job.generation, Ordering::Release);
                }
                let mix = mix.get(trimmed_frames..).unwrap_or_default();
                if stale_codec {
                    diagnostics.max_depth = diagnostics.max_depth.max(submitted as u32);
                    if let Some(deadline) = pcm.submitted[0].live_until {
                        diagnostics.max_overdue_us = diagnostics.max_overdue_us.max(now.duration_since(deadline).as_micros() as u64);
                    }
                }
                // Every submitted AU may still be in the encoder's 500 ms PCM input buffer.
                // Leave overflow protection in AacEncoder for genuine codec failures.
                if probe {
                    if early { last_early = pcm.submitted.front().copied(); } else { probe_armed = false; }
                    ready.clear();
                } else if recovery.is_some() && !can_restart && saturated {
                    diagnostics.saturated_frames += (samples.len() / CHANNELS) as u64;
                    input_drops.store(job.generation, Ordering::Release);
                    if mix.iter().any(|frame| frame.splice) { pcm.splice_at_next_input = scope; }
                    ready.clear();
                } else {
                    if let Some(tag) = scope {
                        let retry = tag.epoch == worker_fade_epoch.load(Ordering::Acquire) &&
                            worker_fade_retry.has_changed().unwrap_or(false) && *worker_fade_retry.borrow_and_update() == Some(tag);
                        let retiring_fade = can_restart && new_units != 0 && pcm.submitted.iter().any(|timing| timing.media_fade == Some(tag));
                        if retry || retiring_fade { pcm.retry_splice(tag); }
                    }
                    pcm.prepare_after_trim(samples, mix, scope, timing, &mut ready, block_period, trimmed_recovery);
                }
                let restart = can_restart && !ready.is_empty();
                // drain() may encounter an error after consuming one or more outputs.
                // The old FIFO is then untrustworthy, even for encode(&[]) while a
                // fresh partial AU is assembling. Wait for a complete replacement.
                if reset_required && !restart { continue; }
                if catch_up && !ready.is_empty() {
                    diagnostics.catch_ups += 1;
                    can_catch_up = false;
                }
                if restart {
                    can_catch_up = false;
                    reset_required = false;
                    probe_armed = true;
                    // Keep the new complete unit and any remaining fresh partial PCM.
                    diagnostics.reset_frames += (submitted * crate::aac::FRAMES) as u64;
                    pcm.submitted.drain(..submitted);
                    input_drops.store(job.generation, Ordering::Release);
                }
                let generation = job.generation;
                let started = crate::timing::monotonic_nanos();
                let frames = if probe {
                    // Re-admit exactly this input before fetching the next. A vendor
                    // dequeue may still block, so recheck ownership, deadlines and the
                    // oldest outstanding AU after publishing any already encoded output.
                    retry_input = Some(job);
                    if early { diagnostics.early_probes += 1; } else { diagnostics.probes += 1; }
                    let drained = encode(generation, CodecRequest::Drain);
                    // Even a zero-timeout dequeue may stall in a vendor codec. Carry
                    // its span on the next result without occupying another queue slot.
                    let span = Some(StageSpan::since(started));
                    if early { diagnostics.early_span = span; } else { diagnostics.probe_span = span; }
                    match drained {
                        Ok(units) if units.is_empty() => continue,
                        Ok(units) if units.len() <= submitted => {
                            if early { diagnostics.early_drained += units.len() as u32; }
                            else { diagnostics.drained += units.len() as u32; }
                            Ok(units)
                        }
                        _ => {
                            // Never assign an unexpected output to an unsubmitted input.
                            if early { diagnostics.early_errors += 1; } else { diagnostics.drain_errors += 1; }
                            reset_required = true;
                            continue;
                        }
                    }
                } else { encode(generation, CodecRequest::Encode { restart, pcm: &ready, stages: &mut diagnostics.stages }) };
                if restart || (frames.is_err() && recovery.is_some()) {
                    // Charge the cooldown to the replacement, never to time
                    // spent blocked in the vendor's stop/start calls.
                    recovery = Some(CodecRecovery::new(Instant::now()));
                }
                if frames.is_err() {
                    can_catch_up = false;
                    pcm.retire_partial_splice();
                    let splice_at_next_input = pcm.splice_at_next_input.or_else(||
                        pcm.submitted.iter().rev().find_map(|timing| timing.media_fade));
                    pcm = AacInput { fade_frames, fade_position: fade_frames, splice_at_next_input, ..AacInput::default() };
                }
                let encode_span = StageSpan::since(started);
                let state = *worker_owner.borrow();
                if !state.owned || state.losses != generation { continue; }
                // Carry one observation per completed codec call on the existing bounded queue.
                // No logging or cross-thread diagnostic lock enters the encoder path.
                let mut observation = crate::audio_levels::CodecObservation::new(&ready, restart, &frames);
                observation.recovery = std::mem::take(&mut diagnostics);
                let mut observation = Some(observation);
                match frames {
                    Ok(frames) if !frames.is_empty() => {
                        let mut all_timely = true;
                        for payload in frames {
                            let (payload, timing) = match pcm.submitted.pop_front() {
                                None => (Err(io::Error::other("AAC output has no input timestamp")), None),
                                Some(timing) => (Ok(Some(payload)), Some(timing)),
                            };
                            if results.send(Output { generation, payload, encode_span, timing,
                                observation: observation.take() }).is_err() { return; }
                            let now = Instant::now();
                            let timely = timing.is_some_and(|timing| timing.deadline().is_none_or(|deadline| now < deadline));
                            all_timely &= timely;
                            if timely && !probe {
                                can_catch_up = true;
                                probe_armed = true;
                            }
                            if let Some(state) = &mut recovery {
                                let expired = timing.is_some_and(|timing| timing.live_expired(now));
                                state.expired_units = if expired { state.expired_units.saturating_add(1) } else { 0 };
                                state.stalled_after = now + RECOVERY_RESTART_INTERVAL;
                            }
                        }
                        if let Some(state) = &mut recovery { state.observe_batch(probe, all_timely); }
                    }
                    other => if results.send(Output { generation, payload: other.map(|_| None), encode_span,
                        timing: None, observation }).is_err() { break; }
                }
            }
        })?;
        Ok(Self { input, output, ownership, input_drop_generation, fade_epoch, media_cut: MediaCut::default(), fade_retry, queue_capacity })
    }

    pub fn queue_capacity(&self) -> usize { self.queue_capacity }

    pub fn take_input_drop(&self, grant: Option<u64>) -> bool {
        let generation = self.input_drop_generation.swap(NO_INPUT_DROP, Ordering::AcqRel);
        generation != NO_INPUT_DROP && grant == Some(generation)
    }

    pub fn generation(&self) -> Option<u64> {
        let state = self.ownership.borrow();
        state.owned.then_some(state.losses)
    }

    pub fn fade_epoch(&self) -> u64 { self.fade_epoch.load(Ordering::Acquire) }

    pub fn clear_splice(&self) { self.fade_epoch.fetch_add(1, Ordering::AcqRel); }

    pub fn retire_partial_media(&mut self, floor: Option<u32>) {
        // Buffered audio is pre-mixed and has no worker fade epoch changes.
        self.media_cut = MediaCut { epoch: self.media_cut.epoch.wrapping_add(1), floor };
    }

    pub fn retry_splice(&self, tag: FadeTag, playback_generation: Option<u64>) {
        if self.is_current_fade(tag, playback_generation) {
            self.fade_retry.send_replace(Some(tag));
        }
    }

    pub fn is_current_fade(&self, tag: FadeTag, playback_generation: Option<u64>) -> bool {
        tag.epoch == self.fade_epoch() && tag.playback_generation == playback_generation &&
            self.generation() == Some(tag.ownership_generation)
    }

    #[cfg(test)]
    pub fn submit(&self, generation: u64, pcm: &[i16], timing: AacTiming) -> io::Result<bool> {
        self.submit_mixed(generation, pcm, timing, None)
    }

    pub fn submit_mixed(&self, generation: u64, pcm: &[i16], timing: AacTiming,
        mix: Option<MediaMix>) -> io::Result<bool> {
        match self.input.try_send(Input { generation, media_cut: self.media_cut, pcm: pcm.into(), timing, mix }) {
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
    fn buffered_cut_keeps_only_the_premixed_piece_in_its_original_slot() {
        let timing = |ts, auxiliary| AacTiming { ts, recover_until: None, live_until: None, schedule: None,
            rtp_generation: Some(0), playback_generation: Some(2), auxiliary, media_fade: None };
        let mut input = AacInput::default();
        let mut ready = Vec::new();
        let quarter = crate::aac::FRAMES / 4;
        for (i, sample) in [111, 777, 222].into_iter().enumerate() {
            let kind = if i == 1 { AuxiliaryPcm::Premixed } else { AuxiliaryPcm::None };
            input.prepare(&vec![sample; quarter * CHANNELS], timing((i * quarter) as u32, kind), &mut ready);
        }
        input.retire_partial_media(None);
        input.retire_partial_media(None);
        input.prepare(&vec![333; quarter * CHANNELS], timing((3 * quarter) as u32, AuxiliaryPcm::None), &mut ready);
        assert_eq!(ready.len(), AU_SAMPLES);
        for (chunk, sample) in ready.chunks_exact(quarter * CHANNELS).zip([0, 777, 0, 333]) {
            assert!(chunk.iter().all(|&x| x == sample));
        }
        let submitted = input.submitted.pop_front().unwrap();
        assert_eq!(submitted.ts, 0);
        assert_eq!(submitted.auxiliary, AuxiliaryPcm::Premixed);
    }

    #[test]
    fn media_envelope_survives_au_split_without_attenuating_auxiliary_samples() {
        let step = crate::audio_pacing::period(48_000);
        let mut input = AacInput { fade_frames: 240, ..AacInput::default() };
        let mut ready = Vec::new();
        let timing = |ts| AacTiming { ts, recover_until: None, live_until: None, schedule: None,
            rtp_generation: Some(0), playback_generation: Some(2), auxiliary: AuxiliaryPcm::Mixed, media_fade: None };
        let scope = FadeTag { epoch: 4, ownership_generation: 0, playback_generation: Some(2) };
        let start = crate::aac::FRAMES - 120;
        input.prepare(&vec![0; start * CHANNELS], timing(0), &mut ready);
        let mut mix = vec![MediaFrame { gain: Some(0.5), ingress_fade: Some(0.75),
            auxiliary: [700, 77], splice: false }; 120 + crate::aac::FRAMES];
        mix[0].splice = true;
        input.prepare_after_trim(&vec![2000; mix.len() * CHANNELS], &mix, Some(scope), timing(start as u32),
            &mut ready, step, false);
        assert_eq!(ready.len(), 2 * AU_SAMPLES);
        let frame = |i: usize| &ready[i * CHANNELS..(i + 1) * CHANNELS];
        assert_eq!(frame(start), &[700, 77]);
        assert_eq!(frame(start + 120), &[1200, 577]);
        assert_eq!(frame(start + 240), &[1450, 827]);
        assert_eq!(input.submitted[1].ts, crate::aac::FRAMES as u32);
    }

    #[test]
    fn audio_init_keeps_a_splice_on_already_accepted_pcm_but_cancels_its_replay() {
        let owner = BufferedOwnership::default();
        owner.publish(true);
        let (entered, started) = mpsc::channel();
        let (release, blocked) = mpsc::channel();
        let mut first = true;
        let worker = AacWorker::spawn(owner.subscribe(), move |_, pcm| {
            if std::mem::take(&mut first) {
                entered.send(()).unwrap();
                blocked.recv_timeout(Duration::from_secs(2)).unwrap();
            }
            Ok(pcm.chunks_exact(AU_SAMPLES).map(|au| [au[0], au[120 * CHANNELS], au[240 * CHANNELS]]
                .into_iter().flat_map(i16::to_be_bytes).collect()).collect())
        }).unwrap();
        let timing = |ts| AacTiming { ts, recover_until: None, live_until: None, schedule: None,
            rtp_generation: None, playback_generation: None, auxiliary: AuxiliaryPcm::None, media_fade: None };
        let mix = |samples, epoch, splice| {
            let mut frames = vec![MediaFrame { gain: Some(1.0), ..MediaFrame::default() }; samples / CHANNELS];
            frames[0].splice = splice;
            Some(MediaMix { frames: frames.into(), epoch })
        };
        let au = crate::aac::FRAMES as u32;
        let block = (BLOCK_SAMPLES / CHANNELS) as u32;
        assert!(worker.submit(0, &[1000; AU_SAMPLES], timing(0)).unwrap());
        started.recv_timeout(Duration::from_secs(1)).unwrap();
        assert!(worker.submit_mixed(0, &[1000; BLOCK_SAMPLES], timing(au),
            mix(BLOCK_SAMPLES, worker.fade_epoch(), true)).unwrap());
        worker.clear_splice();
        let tail = AU_SAMPLES - BLOCK_SAMPLES;
        assert!(worker.submit_mixed(0, &vec![1000; tail], timing(au + block), mix(tail, worker.fade_epoch(), false)).unwrap());
        release.send(()).unwrap();
        worker.output.recv_timeout(Duration::from_secs(1)).unwrap();
        worker.output.recv_timeout(Duration::from_secs(1)).unwrap();
        let preserved = worker.output.recv_timeout(Duration::from_secs(1)).unwrap();
        let samples = |values: [i16; 3]| values.into_iter().flat_map(i16::to_be_bytes).collect::<Vec<u8>>();
        assert_eq!(preserved.payload.unwrap().unwrap(), samples([0, 500, 1000]));
        worker.retry_splice(preserved.timing.unwrap().media_fade.unwrap(), None);
        assert!(worker.submit_mixed(0, &[1000; AU_SAMPLES], timing(2 * au), mix(AU_SAMPLES, worker.fade_epoch(), false)).unwrap());
        let next = worker.output.recv_timeout(Duration::from_secs(1)).unwrap();
        assert_eq!(next.payload.unwrap().unwrap(), samples([1000; 3]));
    }

    #[test]
    fn codec_observation_follows_the_real_input_once_when_encoding_returns_a_batch() {
        let owner = BufferedOwnership::default();
        owner.publish(true);
        let worker = AacWorker::spawn(owner.subscribe(), |_, pcm| {
            Ok(pcm.chunks_exact(AU_SAMPLES).map(|_| vec![0, 0, 0]).collect())
        }).unwrap();
        let timing = AacTiming { ts: 0, recover_until: None, live_until: None, schedule: None,
            rtp_generation: None, playback_generation: None, auxiliary: AuxiliaryPcm::None, media_fade: None };
        let input = vec![1; 2 * AU_SAMPLES];
        assert!(worker.submit(0, &input, timing).unwrap());
        let mut first = worker.output.recv_timeout(Duration::from_secs(1)).unwrap();
        let second = worker.output.recv_timeout(Duration::from_secs(1)).unwrap();
        assert_eq!(first.payload.unwrap().unwrap().len(), 3);
        assert_eq!(second.payload.unwrap().unwrap().len(), 3);
        assert!(second.observation.is_none());
        let mut levels = crate::audio_levels::AacLevelWindow::default();
        levels.observe(0, first.observation.take().unwrap(), first.encode_span.duration_ns());
        let report = levels.take_report(0);
        assert!(report.contains(&format!("codecInputSamples={} codecInputNonzero={}", input.len(), input.len())), "{report}");
        assert!(report.contains("completedCodecCalls=1 producedAu=2 producedBytes=6 codecErrors=0"), "{report}");
        assert!(input.iter().all(|&sample| sample == 1));
    }

    #[test]
    fn aac_unit_spanning_playback_generations_cannot_trigger_a_flush() {
        let mut input = AacInput::default();
        let mut ready = Vec::new();
        let timing = |ts, playback_generation| AacTiming {
            ts, recover_until: None, live_until: None, schedule: None, rtp_generation: Some(0),
            playback_generation: Some(playback_generation), auxiliary: AuxiliaryPcm::None, media_fade: None,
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
                ts, recover_until: None, live_until: Some(live_until), schedule: None, rtp_generation: None, playback_generation: None, auxiliary: AuxiliaryPcm::None, media_fade: None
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
    fn silent_replacement_gets_one_retry_after_saturation_and_no_progress() {
        for rate in [44_100, 48_000] {
            let owner = BufferedOwnership::default();
            owner.publish(true);
            let mut resets = 0;
            let worker = AacWorker::spawn_resettable(owner.subscribe(), rate, move |_, restart, pcm| {
                resets += usize::from(restart);
                Ok(if resets == 2 { vec![vec![pcm[0] as u8]] } else { vec![] })
            }).unwrap();
            let timeout = Duration::from_secs(2);
            let submit = |n: u32, deadline| {
                let timing = AacTiming { ts: n * 1024, recover_until: None, live_until: Some(deadline),
                    schedule: None, rtp_generation: Some(0), playback_generation: Some(9),
                    auxiliary: AuxiliaryPcm::None, media_fade: None };
                assert!(worker.submit(0, &[n as i16; AU_SAMPLES], timing).unwrap());
                worker.output.recv_timeout(timeout).unwrap()
            };
            let deadline = Instant::now() + Duration::from_millis(100);
            assert!(submit(0, deadline).payload.unwrap().is_none());
            std::thread::sleep(deadline.saturating_duration_since(Instant::now()));
            let until = Instant::now() + Duration::from_millis(200);
            let limit = rate as usize / AU_SAMPLES;
            for n in 1..=limit as u32 + 1 {
                let output = submit(n, until);
                assert!(output.payload.unwrap().is_none(), "repeated reset during cooldown");
                let full = output.observation.unwrap().recovery.saturated_frames;
                assert_eq!(full, if n as usize > limit { 1024 } else { 0 });
            }
            std::thread::sleep(RECOVERY_RESTART_INTERVAL);
            let retry = submit(50, Instant::now() + timeout);
            assert_eq!(retry.payload.unwrap(), Some(vec![50]), "stalled replacement at {rate} Hz");
            assert_eq!(retry.timing.unwrap().ts, 50 * 1024);
            assert_eq!(retry.observation.unwrap().recovery.reset_frames, limit as u64 * 1024);
        }
    }

    #[test]
    fn a_probed_input_retires_its_expired_prefix_only_once() {
        let owner = BufferedOwnership::default();
        owner.publish(true);
        let worker = AacWorker::spawn_with_drain(owner.subscribe(), |_, restart, pcm| {
            if restart { assert_eq!(pcm.len(), AU_SAMPLES); }
            Ok(vec![])
        }, || Ok(vec![])).unwrap();
        let timeout = Duration::from_secs(2);
        let deadline = Instant::now() + Duration::from_millis(100);
        let first = AacTiming { ts: 0, recover_until: None, live_until: Some(deadline),
            schedule: None, rtp_generation: Some(0), playback_generation: Some(7),
            auxiliary: AuxiliaryPcm::None, media_fade: None };
        let send = |samples: &[i16], timing| {
            assert!(worker.submit(0, samples, timing).unwrap());
            worker.output.recv_timeout(timeout).unwrap().observation.unwrap().recovery
        };
        send(&[1; AU_SAMPLES], first);
        let pending = AacTiming { ts: 1024, live_until: Some(Instant::now() + timeout), ..first };
        send(&[2; 2 * BLOCK_SAMPLES], pending);
        std::thread::sleep(deadline.saturating_duration_since(Instant::now()));
        let input = AacTiming { ts: 1024 + 2 * crate::audio_out::SAMPLES_PER_PACKET as u32,
            recover_until: Some(deadline), ..pending };
        let recovery = send(&[3; 2 * BLOCK_SAMPLES], input);
        assert_eq!((recovery.probes, recovery.reset_frames), (1, 1024));
        assert_eq!(recovery.trimmed_frames, (BLOCK_SAMPLES / CHANNELS) as u64);
    }

    #[test]
    fn replacement_keeps_a_full_cooldown_from_completion_and_still_allows_fault_recovery() {
        let completed = Instant::now();
        let retry = completed + RECOVERY_RESTART_INTERVAL;
        let before = retry - Duration::from_micros(1);
        let mut recovery = CodecRecovery::new(completed);
        assert!(!recovery.can_retry(before, true));
        assert!(recovery.can_retry(retry, true), "silent, saturated replacement must remain recoverable");
        recovery.expired_units = RECOVERY_EXPIRED_UNITS;
        assert!(!recovery.can_retry(before, false));
        assert!(recovery.can_retry(retry, false), "continuous expired output must remain recoverable");
        recovery.expired_units = 0;
        for _ in 0..RECOVERY_GOOD_CALLS { recovery.observe_batch(false, true); }
        assert!(!recovery.recovered(before), "brief progress after a fast restart must not rearm it early");
        assert!(recovery.recovered(retry));
    }

    #[test]
    fn late_output_and_pre_reset_drains_are_not_healthy_encode_calls() {
        let completed = Instant::now();
        let retry = completed + RECOVERY_RESTART_INTERVAL;
        let mut recovery = CodecRecovery::new(completed);
        for _ in 1..RECOVERY_GOOD_CALLS { recovery.observe_batch(false, true); }
        recovery.observe_batch(true, true);
        assert!(!recovery.recovered(retry), "a probe drained output without encoding fresh input");
        recovery.observe_batch(false, false);
        assert_eq!(recovery.timely_calls, 0, "an expired AU breaks the streak even with a live tail");
        for _ in 1..RECOVERY_GOOD_CALLS { recovery.observe_batch(false, true); }
        assert!(!recovery.recovered(retry));
        recovery.observe_batch(false, true);
        assert!(recovery.recovered(retry));
    }

    #[test]
    fn a_single_timely_batch_does_not_end_the_restart_cooldown() {
        let owner = BufferedOwnership::default();
        owner.publish(true);
        let (calls, observed) = mpsc::channel();
        let worker = AacWorker::spawn_resettable(owner.subscribe(), 48_000, move |_, restart, pcm| {
            calls.send(restart).unwrap();
            Ok(if pcm.len() == 3 * AU_SAMPLES { vec![vec![1], vec![2], vec![3]] } else { vec![] })
        }).unwrap();
        let timeout = Duration::from_secs(2);
        let submit = |n, len, deadline| {
            let timing = AacTiming { ts: n * 1024, recover_until: None, live_until: Some(deadline),
                schedule: None, rtp_generation: Some(0), playback_generation: Some(9),
                auxiliary: AuxiliaryPcm::None, media_fade: None };
            assert!(worker.submit(0, &vec![1; AU_SAMPLES * len], timing).unwrap());
            let restarted = observed.recv_timeout(timeout).unwrap();
            for _ in 0..len { worker.output.recv_timeout(timeout).unwrap(); }
            restarted
        };
        let deadline = Instant::now() + Duration::from_millis(100);
        assert!(!submit(0u32, 1, deadline));
        std::thread::sleep(deadline.saturating_duration_since(Instant::now()));
        assert!(submit(1, 3, Instant::now() + timeout));
        let deadline = Instant::now() + Duration::from_millis(100);
        assert!(!submit(4, 1, deadline));
        std::thread::sleep(deadline.saturating_duration_since(Instant::now()));
        for n in 5..=9 {
            assert!(!submit(n, 1, Instant::now() + timeout), "one callback rearmed recovery at input {n}");
        }
    }

    #[test]
    fn a_second_eligible_reset_also_checks_for_output_before_discarding_the_fifo() {
        let owner = BufferedOwnership::default();
        owner.publish(true);
        let mut probes = 0;
        let worker = AacWorker::spawn_with_drain(owner.subscribe(), |_, restart, pcm| {
            assert_eq!(restart, pcm[0] == 1);
            Ok(match pcm[0] {
                5 => vec![vec![1], vec![2], vec![3]],
                6 => vec![vec![6]],
                _ => vec![],
            })
        }, move || {
            probes += 1;
            Ok(if probes == 1 { vec![] } else { vec![vec![4], vec![5]] })
        }).unwrap();
        let timeout = Duration::from_secs(3);
        let send = |n: u32, deadline| {
            let timing = AacTiming { ts: n * 1024, recover_until: None, live_until: Some(deadline),
                schedule: None, rtp_generation: Some(0), playback_generation: Some(7),
                auxiliary: AuxiliaryPcm::None, media_fade: None };
            assert!(worker.submit(0, &[n as i16; AU_SAMPLES], timing).unwrap());
        };
        let receive = || worker.output.recv_timeout(timeout).unwrap();
        for batch in [0..=0, 1..=4] {
            let deadline = Instant::now() + Duration::from_millis(100);
            for n in batch {
                send(n, deadline);
                assert!(receive().payload.unwrap().is_none());
            }
            std::thread::sleep(deadline.saturating_duration_since(Instant::now()));
        }
        send(5, Instant::now() + timeout);
        for n in 1..=3 { assert_eq!(receive().payload.unwrap(), Some(vec![n])); }
        std::thread::sleep(RECOVERY_RESTART_INTERVAL);
        send(6, Instant::now() + timeout);
        for n in 4..=6 {
            let out = receive();
            let timing = out.timing.unwrap();
            assert_eq!(timing.ts, n * 1024);
            assert_eq!(timing.live_expired(Instant::now()), n == 4);
            assert_eq!(out.payload.unwrap(), Some(vec![n as u8]));
        }
    }

    #[test]
    fn stale_unencoded_pcm_notifies_its_owning_generation() {
        let owner = BufferedOwnership::default();
        owner.publish(true);
        let worker = AacWorker::spawn(owner.subscribe(), |_, _| Ok(Vec::new())).unwrap();
        let timing = AacTiming { ts: 0, recover_until: None, live_until: Some(Instant::now()),
            schedule: None, rtp_generation: Some(0), playback_generation: None, auxiliary: AuxiliaryPcm::None, media_fade: None };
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
                rtp_generation: None, playback_generation: None, auxiliary: AuxiliaryPcm::None, media_fade: None,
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
            schedule: Some(crate::audio_out::SampleSchedule { nanos: 1_000_000_000, rate: 48_000, capture_nanos: Some(900_000_000), navigation_probe: None }), rtp_generation: None, playback_generation: None, auxiliary: AuxiliaryPcm::None, media_fade: None };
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
    fn nav_media_aac_unit_requires_one_probe_for_all_samples() {
        let mut input = AacInput::default();
        let mut ready = Vec::new();
        let start = Instant::now();
        let block = |ts, probe| {
            let mut schedule = crate::audio_out::SampleSchedule::new(start, 48_000, None);
            schedule.advance(ts);
            schedule.navigation_probe = probe;
            AacTiming { ts, recover_until: None, live_until: None, schedule: Some(schedule),
                rtp_generation: Some(1), playback_generation: None, auxiliary: AuxiliaryPcm::None, media_fade: None }
        };
        input.prepare(&[1; AU_SAMPLES / 2], block(0, Some(10)), &mut ready);
        input.prepare(&[2; AU_SAMPLES / 2], block(512, Some(20)), &mut ready);
        let mixed = input.submitted.pop_front().unwrap();
        assert_eq!(mixed.ts, 0);
        assert_eq!(mixed.schedule.unwrap().navigation_probe, None);
        input.prepare(&[3; AU_SAMPLES / 2], block(1024, Some(20)), &mut ready);
        input.prepare(&[4; AU_SAMPLES / 2], block(1536, Some(20)), &mut ready);
        let fresh = input.submitted.pop_front().unwrap();
        assert_eq!(fresh.ts, 1024);
        assert_eq!(fresh.schedule.unwrap().navigation_probe, Some(20));
    }

    #[test]
    fn early_drain_is_confined_to_deadline_pressure_in_the_same_music_stream() {
        let now = Instant::now();
        let step = crate::audio_pacing::period(48_000);
        let head = AacTiming { ts: 0, recover_until: Some(now + step * 2), live_until: Some(now + step * 8),
            schedule: None, rtp_generation: Some(1), playback_generation: Some(2),
            auxiliary: AuxiliaryPcm::None, media_fade: None };
        let next = AacTiming { ts: 1024, recover_until: None, ..head };
        assert!(head.recovery_due(now, step, next));
        assert!(!head.recovery_due(now - step, step, next));
        assert!(!head.recovery_due(now + step * 2, step, next));
        assert!(!next.recovery_due(now, step, next));
        // A normal AU may already be queued when the encoder thread is descheduled.
        let live = AacTiming { live_until: Some(now + step * 2), ..next };
        assert!(live.recovery_due(now, step, next));
        assert!(!live.recovery_due(now - step, step, next));
        assert!(!live.recovery_due(now + step * 2, step, next));
        for different in [AacTiming { playback_generation: Some(3), ..next },
            AacTiming { rtp_generation: Some(0), ..next }, AacTiming { live_until: None, ..next },
            AacTiming { auxiliary: AuxiliaryPcm::Mixed, ..next }] {
            assert!(!head.recovery_due(now, step, different));
            assert!(!live.recovery_due(now, step, different));
        }
    }

    #[test]
    fn pre_reset_drain_preserves_deadlines_and_pairs_each_output_with_its_original_input() {
        let owner = BufferedOwnership::default();
        owner.publish(true);
        let (calls, observed) = mpsc::channel();
        let worker = AacWorker::spawn_resettable_with_capacity(owner.subscribe(), 48_000, QUEUED_BLOCKS,
            move |_, request| match request {
                CodecRequest::Drain => {
                    calls.send((0, false)).unwrap();
                    Ok(vec![vec![2], vec![3]])
                }
                CodecRequest::Encode { restart, pcm, .. } => {
                    let n = pcm[0] as u8;
                    calls.send((n, restart)).unwrap();
                    Ok(if n == 1 || n == 4 { vec![vec![n]] } else { vec![] })
                }
            }).unwrap();
        let timeout = Duration::from_secs(2);
        let timing = |n: u32, deadline| AacTiming {
            ts: n * 1024, recover_until: None, live_until: Some(deadline), schedule: None,
            rtp_generation: Some(0), playback_generation: Some(7), auxiliary: AuxiliaryPcm::None, media_fade: None,
        };
        let receive = || worker.output.recv_timeout(timeout).unwrap();
        let fresh = Instant::now() + timeout;
        assert!(worker.submit(0, &[1; AU_SAMPLES], timing(1, fresh)).unwrap());
        assert_eq!(receive().payload.unwrap(), Some(vec![1]));
        let deadline = Instant::now() + Duration::from_millis(100);
        assert!(worker.submit(0, &[2; AU_SAMPLES], timing(2, deadline)).unwrap());
        assert!(receive().payload.unwrap().is_none());
        std::thread::sleep(deadline.saturating_duration_since(Instant::now()));
        // Existing one-AU catch-up did not retrieve anything. The output becomes
        // available exactly before the next complete input would force a reset.
        assert!(worker.submit(0, &[3; AU_SAMPLES], timing(3, fresh)).unwrap());
        assert!(receive().payload.unwrap().is_none());
        assert!(worker.submit(0, &[4; AU_SAMPLES], timing(4, fresh)).unwrap());
        for n in 2..=4 {
            let out = receive();
            let stamp = out.timing.unwrap();
            assert_eq!(out.payload.unwrap(), Some(vec![n]));
            assert_eq!(stamp.ts, u32::from(n) * 1024);
            assert_eq!(stamp.live_expired(Instant::now()), n == 2);
        }
        assert_eq!(observed.try_iter().collect::<Vec<_>>(),
            [(1, false), (2, false), (3, false), (0, false), (4, false)]);
    }

    #[test]
    fn failed_or_unmatched_drain_cannot_shift_the_next_timestamp_or_feed_a_partial_to_the_old_codec() {
        for overrun in [false, true] {
            let owner = BufferedOwnership::default();
            owner.publish(true);
            let timeout = Duration::from_secs(2);
            let (entered, waiting) = mpsc::channel();
            let (release, blocked) = mpsc::channel();
            let worker = AacWorker::spawn_resettable_with_capacity(owner.subscribe(), 48_000, QUEUED_BLOCKS,
                move |_, request| match request {
                    CodecRequest::Drain => {
                        entered.send(()).unwrap();
                        blocked.recv_timeout(timeout).unwrap();
                        if overrun { Ok(vec![vec![1], vec![2]]) } else { Err(io::Error::other("read failed")) }
                    }
                    CodecRequest::Encode { restart, pcm, .. } => match pcm.first() {
                        Some(1) if !restart => Ok(vec![]),
                        Some(3) if restart && pcm.last() == Some(&4) => Ok(vec![vec![3]]),
                        _ => panic!("unexpected submission to a stale FIFO"),
                    }
                }).unwrap();
            let timing = |ts, deadline| AacTiming { ts, recover_until: None, live_until: Some(deadline),
                schedule: None, rtp_generation: Some(0), playback_generation: Some(7),
                auxiliary: AuxiliaryPcm::None, media_fade: None };
            let first = Instant::now() + Duration::from_millis(100);
            assert!(worker.submit(0, &[1; AU_SAMPLES], timing(0, first)).unwrap());
            worker.output.recv_timeout(timeout).unwrap();
            std::thread::sleep(first.saturating_duration_since(Instant::now()));
            let second = Instant::now() + Duration::from_millis(100);
            assert!(worker.submit(0, &[2; AU_SAMPLES], timing(1024, second)).unwrap());
            waiting.recv_timeout(timeout).unwrap();
            std::thread::sleep(second.saturating_duration_since(Instant::now()));
            let fresh = Instant::now() + timeout;
            assert!(worker.submit(0, &[3; AU_SAMPLES / 2], timing(2048, fresh)).unwrap());
            assert!(worker.submit(0, &[4; AU_SAMPLES / 2], timing(2560, fresh)).unwrap());
            release.send(()).unwrap();
            let new = worker.output.recv_timeout(timeout).unwrap();
            assert_eq!(new.payload.unwrap(), Some(vec![3]));
            assert_eq!(new.timing.unwrap().ts, 2048);
            let stats = new.observation.unwrap().recovery;
            assert!(stats.probe_span.is_some(), "failed dequeue still contributes to scheduling diagnostics");
            assert_eq!((stats.probes, stats.drain_errors, stats.reset_frames, stats.expired_input_frames),
                (1, 1, 1024, 1024));
        }
    }

    #[test]
    fn grant_change_during_drain_retires_both_output_and_retry_input() {
        let owner = BufferedOwnership::default();
        owner.publish(true);
        let transition = owner.clone();
        let (signal, changed) = mpsc::channel();
        let worker = AacWorker::spawn_resettable_with_capacity(owner.subscribe(), 48_000, QUEUED_BLOCKS,
            move |generation, request| match request {
                CodecRequest::Drain => {
                    transition.publish(false);
                    transition.publish(true);
                    signal.send(()).unwrap();
                    Ok(vec![vec![1]])
                }
                CodecRequest::Encode { pcm, .. } => match (generation, pcm[0]) {
                    (0, 1) => Ok(vec![]),
                    (1, 9) => Ok(vec![vec![9]]),
                    _ => panic!("old input crossed an ownership change"),
                }
            }).unwrap();
        let timeout = Duration::from_secs(2);
        let first = Instant::now() + Duration::from_millis(100);
        let timing = AacTiming { ts: 0, recover_until: None, live_until: Some(first), schedule: None,
            rtp_generation: Some(0), playback_generation: Some(7), auxiliary: AuxiliaryPcm::None, media_fade: None };
        assert!(worker.submit(0, &[1; AU_SAMPLES], timing).unwrap());
        worker.output.recv_timeout(timeout).unwrap();
        std::thread::sleep(first.saturating_duration_since(Instant::now()));
        let fresh = AacTiming { ts: 1024, live_until: Some(Instant::now() + timeout), ..timing };
        assert!(worker.submit(0, &[2; AU_SAMPLES], fresh).unwrap());
        changed.recv_timeout(timeout).unwrap();
        let next = AacTiming { ts: 2048, rtp_generation: Some(1), ..fresh };
        assert!(worker.submit(1, &[9; AU_SAMPLES], next).unwrap());
        let out = worker.output.recv_timeout(timeout).unwrap();
        assert_eq!((out.generation, out.payload.unwrap(), out.timing), (1, Some(vec![9]), Some(next)));
        assert_eq!(out.observation.unwrap().recovery.probes, 0);
    }

    #[test]
    fn healthy_codec_catches_up_four_delayed_units_without_retiming_them_or_restarting() {
        let owner = BufferedOwnership::default();
        owner.publish(true);
        let worker = AacWorker::spawn_with_drain(owner.subscribe(), |_, restart, pcm| {
            assert!(!restart);
            Ok(match pcm[0] {
                1 => vec![vec![1]],
                2 => vec![],
                6 => (2..=6).map(|n| vec![n]).collect(),
                _ => unreachable!(),
            })
        }, || panic!("should allow one fresh input before the pre-reset probe")).unwrap();
        let timeout = Duration::from_secs(2);
        let send = |n: u32, count, until| {
            let timing = AacTiming { ts: n * 1024, recover_until: None, live_until: Some(until), schedule: None,
                rtp_generation: Some(0), playback_generation: Some(1), auxiliary: AuxiliaryPcm::None, media_fade: None };
            assert!(worker.submit(0, &vec![n as i16; AU_SAMPLES * count], timing).unwrap());
        };
        let receive = || worker.output.recv_timeout(timeout).unwrap();
        send(1, 1, Instant::now() + timeout);
        assert_eq!(receive().payload.unwrap(), Some(vec![1]));
        let deadline = Instant::now() + Duration::from_millis(150);
        send(2, 4, deadline);
        assert!(receive().payload.unwrap().is_none());
        std::thread::sleep(deadline.saturating_duration_since(Instant::now()));
        let fresh = Instant::now() + timeout;
        send(6, 1, fresh);
        for n in 2..=6 {
            let out = receive();
            assert_eq!(out.payload.unwrap(), Some(vec![n]));
            let timing = out.timing.unwrap();
            assert_eq!(timing.ts, u32::from(n) * 1024);
            assert_eq!(timing.live_until, Some(if n == 6 { fresh } else { deadline }));
            assert_eq!(out.observation.map(|o| o.recovery.catch_ups), (n == 2).then_some(1));
        }
    }

    #[test]
    fn live_encoder_can_drain_a_short_expired_backlog_without_restarting() {
        let owner = BufferedOwnership::default();
        owner.publish(true);
        let worker = AacWorker::spawn_resettable(owner.subscribe(), 48_000, |_, restart, pcm| {
            assert!(!restart, "one delayed AU must not tear down a working encoder");
            Ok(match pcm[0] {
                1 => vec![vec![1]],
                2 => vec![],
                3 => vec![vec![2], vec![3]],
                _ => unreachable!(),
            })
        }).unwrap();
        let timeout = Duration::from_secs(2);
        let submit = |sample: i16, deadline| {
            let timing = AacTiming { ts: sample as u32 * 1024, recover_until: None, live_until: Some(deadline),
                schedule: None, rtp_generation: None, playback_generation: None, auxiliary: AuxiliaryPcm::None, media_fade: None };
            assert!(worker.submit(0, &[sample; AU_SAMPLES], timing).unwrap());
            worker.output.recv_timeout(timeout).unwrap()
        };
        assert_eq!(submit(1, Instant::now() + timeout).payload.unwrap(), Some(vec![1]));
        let deadline = Instant::now() + Duration::from_millis(100);
        assert!(submit(2, deadline).payload.unwrap().is_none());
        std::thread::sleep(deadline.saturating_duration_since(Instant::now()));
        let old = submit(3, Instant::now() + timeout);
        assert_eq!(old.payload.unwrap(), Some(vec![2]));
        assert!(old.timing.unwrap().live_expired(Instant::now()));
        let fresh = worker.output.recv_timeout(timeout).unwrap();
        assert_eq!(fresh.payload.unwrap(), Some(vec![3]));
        assert_eq!(fresh.timing.unwrap().ts, 3072);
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
                Some(&sample @ (5 | 6 | 7 | 12)) => vec![vec![sample as u8]],
                _ => Vec::new(),
            })
        }).unwrap();
        let timeout = Duration::from_secs(1);
        let timing = |ts, live_until| AacTiming { ts, recover_until: None, live_until: Some(live_until), schedule: None, rtp_generation: None, playback_generation: None, auxiliary: AuxiliaryPcm::None, media_fade: None };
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

        // Three separate timely calls after the mixed batch are still inside
        // the cooldown. A second short stall must not tear the codec down.
        for (sample, ts) in [(5, 3072), (6, 4096), (7, 5120)] {
            let next = timing(ts, Instant::now() + timeout);
            assert!(worker.submit(0, &[sample; AU_SAMPLES], next).unwrap());
            assert_eq!(observed.recv_timeout(timeout).unwrap(), (false, Some(sample), Some(sample)));
            assert_eq!(worker.output.recv_timeout(timeout).unwrap().timing, Some(next));
        }
        let deadline = Instant::now() + Duration::from_millis(100);
        assert!(worker.submit(0, &[8; AU_SAMPLES], timing(6144, deadline)).unwrap());
        assert_eq!(observed.recv_timeout(timeout).unwrap(), (false, Some(8), Some(8)));
        assert!(worker.output.recv_timeout(timeout).unwrap().payload.unwrap().is_none());
        std::thread::sleep(deadline.saturating_duration_since(Instant::now()));

        for (sample, ts) in [(9, 7168), (10, 8192), (11, 9216)] {
            if sample == 11 { std::thread::sleep(RECOVERY_RESTART_INTERVAL); }
            assert!(worker.submit(0, &[sample; AU_SAMPLES], timing(ts, Instant::now() + timeout)).unwrap());
            assert_eq!(observed.recv_timeout(timeout).unwrap(), (false, Some(sample), Some(sample)));
            let out = worker.output.recv_timeout(timeout).unwrap();
            assert!(out.payload.unwrap().is_none());
            assert_eq!(out.observation.unwrap().recovery.catch_ups, u32::from(sample == 11));
        }
        // The post-cooldown catch-up still produced nothing. Probe once and
        // replace on the next complete input, retaining its timestamp.
        let next = timing(10240, Instant::now() + timeout);
        assert!(worker.submit(0, &[12; AU_SAMPLES], next).unwrap());
        assert_eq!(observed.recv_timeout(timeout).unwrap(), (true, Some(12), Some(12)));
        let out = worker.output.recv_timeout(timeout).unwrap();
        assert_eq!(out.timing, Some(next));
        assert_eq!(out.payload.unwrap(), Some(vec![12]));
        assert_eq!(out.observation.unwrap().recovery.probes, 1);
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
        let timing = |ts, live_until| AacTiming { ts, recover_until: None, live_until: Some(live_until), schedule: None, rtp_generation: None, playback_generation: None, auxiliary: AuxiliaryPcm::None, media_fade: None };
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
                AacWorker::start(encoder, owner.subscribe(), true).unwrap()
            });
            let mut packets = 0;
            let mut ts = 0;
            for _ in 0..30 {
                let timing = AacTiming { ts, recover_until: None, live_until: None, schedule: None, rtp_generation: None, playback_generation: None, auxiliary: AuxiliaryPcm::None, media_fade: None };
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
                    ts, recover_until: None, live_until: None, schedule: None, rtp_generation: None, playback_generation: None, auxiliary: AuxiliaryPcm::None, media_fade: None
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
        let timing = AacTiming { ts: 0, recover_until: None, live_until: None, schedule: None, rtp_generation: None, playback_generation: None, auxiliary: AuxiliaryPcm::None, media_fade: None };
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
            ts: 0, recover_until: None, live_until: None, schedule: None, rtp_generation: None, playback_generation: None, auxiliary: AuxiliaryPcm::None, media_fade: None
        }).unwrap();
        assert!(shutdown.wait_done(Duration::from_secs(1)));
        retired.recv_timeout(Duration::from_secs(1)).unwrap();
        assert!(matches!(worker.output.recv_timeout(Duration::from_secs(1)),
            Err(mpsc::RecvTimeoutError::Disconnected)));
    }

    #[test]
    fn aac_timeline_preserves_source_positions_across_gaps_and_recovery() {
        let mark = Instant::now();
        let packet = |ts, recover_until| AacTiming { ts, recover_until, live_until: None, schedule: None, rtp_generation: None, playback_generation: None, auxiliary: AuxiliaryPcm::None, media_fade: None };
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
    fn aac_uses_the_earliest_deadline_inside_each_au_and_preserves_the_current_slot() {
        let now = Instant::now();
        let step = crate::audio_pacing::period(48_000);
        let timing = AacTiming { ts: u32::MAX - 100, recover_until: Some(now), live_until: None,
            schedule: None, rtp_generation: Some(0), playback_generation: None, auxiliary: AuxiliaryPcm::None, media_fade: None };
        let mut samples = vec![1; BLOCK_SAMPLES * 6];
        samples[BLOCK_SAMPLES * 5..].fill(2);
        let mut input = AacInput::default();
        let mut ready = Vec::new();
        input.prepare_at_rate(&samples, timing, &mut ready, step);
        assert_eq!(ready.len(), 2 * AU_SAMPLES);
        assert_eq!(input.submitted[0].recover_until, Some(now));
        assert_eq!(input.submitted[1].recover_until, Some(now + step * 2));
        assert_eq!(input.submitted[1].ts, timing.ts.wrapping_add(crate::aac::FRAMES as u32));
        assert_eq!(input.timing.unwrap().recover_until, None);
        assert!(input.partial.iter().all(|&sample| sample == 2));

        let (fresh, shifted) = timing.trim_expired_recovery(&samples, now + step, step);
        assert_eq!(fresh.len(), 4 * BLOCK_SAMPLES);
        assert_eq!(shifted.ts, timing.ts.wrapping_add(2 * crate::audio_out::SAMPLES_PER_PACKET as u32));
        assert_eq!(shifted.recover_until, Some(now + step * 2));
        let (fresh, shifted) = timing.trim_expired_recovery(&samples, now + step * 4, step);
        assert_eq!(fresh, &samples[5 * BLOCK_SAMPLES..]);
        assert_eq!(shifted.recover_until, None);
    }

    #[test]
    fn expired_partial_recovery_does_not_discard_the_unencoded_current_block() {
        let now = Instant::now();
        let spf = crate::audio_out::SAMPLES_PER_PACKET as u32;
        let timing = AacTiming { ts: 0, recover_until: Some(now), live_until: None,
            schedule: None, rtp_generation: Some(0), playback_generation: None, auxiliary: AuxiliaryPcm::None, media_fade: None };
        let mut samples = vec![1; BLOCK_SAMPLES * 2];
        samples[BLOCK_SAMPLES..].fill(2);
        let mut input = AacInput::default();
        let mut ready = Vec::new();
        input.prepare(&samples, timing, &mut ready);
        assert!(ready.is_empty());
        assert_eq!(input.trim_partial_recovery(now), spf as usize);
        assert_eq!(input.trim_partial_recovery(now), 0);
        input.prepare(&[3; 2 * BLOCK_SAMPLES], AacTiming {
            ts: 2 * spf, recover_until: None, ..timing
        }, &mut ready);
        assert_eq!(ready.len(), AU_SAMPLES);
        assert!(ready[..BLOCK_SAMPLES].iter().all(|&sample| sample == 2));
        assert_eq!(input.submitted[0].ts, spf);
        assert_eq!(input.submitted[0].recover_until, None);
    }

    #[test]
    fn an_expired_later_recovery_in_a_partial_au_preserves_earlier_live_pcm() {
        let now = Instant::now();
        let spf = crate::audio_out::SAMPLES_PER_PACKET as u32;
        let timing = AacTiming { ts: u32::MAX - 100, recover_until: None, live_until: Some(now + Duration::from_millis(40)),
            schedule: None, rtp_generation: Some(0), playback_generation: None, auxiliary: AuxiliaryPcm::None, media_fade: None };
        let mut input = AacInput::default();
        let mut ready = Vec::new();
        input.prepare(&[7; BLOCK_SAMPLES], timing, &mut ready);
        input.prepare(&[9; BLOCK_SAMPLES], AacTiming {
            ts: timing.ts.wrapping_add(spf), recover_until: Some(now), ..timing
        }, &mut ready);
        assert_eq!(input.trim_partial_recovery(now), spf as usize);
        assert_eq!(input.trim_partial_recovery(now), 0);
        input.prepare(&[5; BLOCK_SAMPLES], AacTiming {
            ts: timing.ts.wrapping_add(2 * spf), ..timing
        }, &mut ready);
        assert_eq!(ready.len(), AU_SAMPLES);
        assert!(ready[..BLOCK_SAMPLES].iter().all(|&sample| sample == 7));
        assert!(ready[BLOCK_SAMPLES..2 * BLOCK_SAMPLES].iter().all(|&sample| sample == 0));
        assert_eq!(input.submitted[0].ts, timing.ts);
        assert_eq!(input.submitted[0].recover_until, None);
    }

    #[test]
    fn trimming_a_new_job_preserves_live_partial_pcm_at_a_timestamp_gap() {
        let now = Instant::now();
        let step = crate::audio_pacing::period(48_000);
        let spf = crate::audio_out::SAMPLES_PER_PACKET as u32;
        let timing = AacTiming { ts: 0, recover_until: None, live_until: Some(now + Duration::from_millis(40)),
            schedule: None, rtp_generation: Some(1), playback_generation: None, auxiliary: AuxiliaryPcm::None, media_fade: None };
        let mut input = AacInput::default();
        let mut ready = Vec::new();
        input.prepare(&[7; BLOCK_SAMPLES], timing, &mut ready);
        let mut batch = [9; BLOCK_SAMPLES * 2];
        batch[BLOCK_SAMPLES..].fill(5);
        let job = AacTiming { ts: spf, recover_until: Some(now), ..timing };
        let (tail, shifted) = job.trim_expired_recovery(&batch, now, step);
        assert_eq!(input.partial_len_for(shifted, true), 2 * BLOCK_SAMPLES);
        input.prepare_after_trim(tail, &[], None, shifted, &mut ready, step, true);
        assert_eq!(ready.len(), AU_SAMPLES);
        assert!(ready[..BLOCK_SAMPLES].iter().all(|&sample| sample == 7));
        assert!(ready[BLOCK_SAMPLES..2 * BLOCK_SAMPLES].iter().all(|&sample| sample == 0));
        assert!(ready[2 * BLOCK_SAMPLES..].iter().all(|&sample| sample == 5));
        assert_eq!(input.submitted[0].ts, 0);
        assert_eq!(input.timing.unwrap().ts, crate::aac::FRAMES as u32);
        assert!(input.partial.iter().all(|&sample| sample == 5));
    }

    #[test]
    fn live_auxiliary_partial_survives_repeated_media_gaps_and_resumption() {
        let now = Instant::now();
        let spf = crate::audio_out::SAMPLES_PER_PACKET as u32;
        let start = AacTiming { ts: 0, recover_until: None, live_until: Some(now + Duration::from_millis(100)),
            schedule: None, rtp_generation: Some(1), playback_generation: None, auxiliary: AuxiliaryPcm::Only, media_fade: None };
        let mut input = AacInput::default();
        let mut ready = Vec::new();
        input.prepare(&[7; BLOCK_SAMPLES], start, &mut ready);
        assert!(ready.is_empty());
        for (slot, sample) in [(6, 8), (12, 9)] {
            input.prepare(&[sample; BLOCK_SAMPLES], AacTiming {
                ts: slot * spf, playback_generation: Some(2), ..start
            }, &mut ready);
            let submitted = input.submitted.pop_front().unwrap();
            assert_eq!(submitted.ts, (slot - 6) * spf);
            assert_eq!(submitted.deadline(), start.deadline());
            assert!(ready[..BLOCK_SAMPLES].iter().all(|&value| value == sample - 1));
            assert!(ready[BLOCK_SAMPLES..].iter().all(|&value| value == 0));
            assert_eq!(input.timing.unwrap().ts, slot * spf);
            assert!(input.partial.iter().all(|&value| value == sample));
        }
        // Real RTP ownership loss still fences the old partial.
        input.prepare(&[3; BLOCK_SAMPLES], AacTiming {
            ts: 18 * spf, rtp_generation: Some(2), ..start
        }, &mut ready);
        assert!(ready.is_empty());
        assert!(input.partial.iter().all(|&sample| sample == 3));
    }

    #[test]
    fn aac_feedback_skips_a_frame_prepared_across_ownership_generations() {
        let timing = |ts, rtp_generation| AacTiming { ts, recover_until: None, live_until: None, schedule: None, rtp_generation, playback_generation: None, auxiliary: AuxiliaryPcm::None, media_fade: None };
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
        let timing = AacTiming { ts: 0, recover_until: None, live_until: None, schedule: None, rtp_generation: None, playback_generation: None, auxiliary: AuxiliaryPcm::None, media_fade: None };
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
