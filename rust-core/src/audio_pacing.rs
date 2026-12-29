//! Audio scheduling shared by the production pump and its stalled-worker regression.
use crate::{audio_resample::SourceSpan, aux_setup::Kind};
use std::{collections::VecDeque, time::{Duration, Instant}};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct StreamId {
    pub rtsp: u64,
    pub stream_id: i64,
    pub setup_accepted_at: Instant,
}

#[derive(Clone, Copy, Default, PartialEq)]
pub(crate) struct DroppedFrames {
    pub media: u64,
    media_pre_setup: u64,
    media_post_setup: u64,
    pub expired_media_ingress: u64,
    pub tts_overflow: u64,
    pub voice_overflow: u64,
}

/// Provenance of the stereo frames in the mixer FIFO, including TTS on a MEDIA socket.
#[derive(Default)]
pub(crate) struct MediaQueueTrace {
    batches: VecDeque<MediaBatch>,
    frames: usize,
    prompt_frames: usize,
    previous_input: Option<InputTime>,
    // A fragmented input can leave resampler bytes without producing a batch.
    partial_music_input: Option<InputTime>,
    last_mixed_music: Option<InputTime>,
    splice_pending: bool,
    splice_remaining: usize,
    // Advances only on music samples. A gap, a new INIT or a silent RTP tick
    // must not consume a track fade that hasn't reached the mixer yet.
    track_position: Option<usize>,
}

#[derive(Clone, Copy)]
struct InputTime { arrival: Instant, capture_nanos: Option<u64> }

impl InputTime {
    fn since(self, since_ns: u64) -> bool {
        crate::timing::monotonic_at(self.arrival) >= since_ns
            && self.capture_nanos.is_none_or(|capture| capture >= since_ns)
    }

    fn started_since(self, since: Instant) -> bool {
        self.arrival >= since &&
            self.capture_nanos.is_none_or(|stamp| stamp >= crate::timing::monotonic_at(since))
    }
}

struct MediaBatch {
    arrival: Instant,
    // None denotes TTS_DATA on the gateway's MEDIA socket.
    music_started: Option<Instant>,
    capture_nanos: Option<u64>,
    remaining: usize,
    consumed: usize,
    previous_input: Option<InputTime>,
    oldest_input: Instant,
    splice_before: bool,
}

// Check the socket read, the oldest sample carried through resampling and
// (when present) the capture timestamp. Gateway PCM needs no clock conversion.
fn music_since(since: Instant) -> impl FnMut(&MediaBatch) -> bool {
    let mut capture_cut = None;
    move |batch| batch.music_started.is_some_and(|started| started >= since)
        && batch.oldest_input >= since
        && batch.capture_nanos.is_none_or(|stamp|
            stamp >= *capture_cut.get_or_insert_with(|| crate::timing::monotonic_at(since)))
}

impl MediaQueueTrace {
    pub fn clear(&mut self) {
        self.clear_queue();
        self.clear_resampler_history();
        self.last_mixed_music = None;
    }

    fn clear_queue(&mut self) {
        self.batches.clear();
        self.frames = 0;
        self.prompt_frames = 0;
        self.splice_pending = false;
        self.splice_remaining = 0;
        self.track_position = None;
    }

    pub fn has_prompt(&self) -> bool { self.prompt_frames != 0 }

    #[cfg(test)]
    fn contains_music_since(&self, since: Instant) -> bool {
        self.music_in_next(since, usize::MAX)
    }

    // A late player callback is common. Do not cut on receipt of the first
    // post-key read while a full tick of older audio is still ahead of it.
    pub fn music_in_next(&self, since: Instant, mut frames: usize) -> bool {
        let mut fresh = music_since(since);
        for batch in &self.batches {
            if frames == 0 { break; }
            if fresh(batch) { return true; }
            frames = frames.saturating_sub(batch.remaining);
        }
        false
    }

    pub fn mixed_music_since(&self, since: Instant) -> bool {
        self.last_mixed_music.is_some_and(|input| input.started_since(since))
    }

    pub fn ends_before(&self, since: Instant) -> bool {
        self.partial_music_input.is_some_and(|input| !input.started_since(since)) ||
            self.batches.back().is_some_and(|batch| batch.music_started.is_some() && !music_since(since)(batch))
    }

    pub fn fresh_partial_since(&self, since: Instant) -> bool {
        self.partial_music_input.is_some_and(|input| input.started_since(since))
    }

    // Only samples queued before the accepted command are known to belong to
    // the old song. Never mute future PCM while waiting for Android metadata.
    pub fn fade_track_tail(&self, media: &mut VecDeque<i16>, at: Instant, rate: u32) -> usize {
        // Fade the last run of old music, never a prompt at or across its tail.
        let (mut offset, mut run, mut end, mut count) = (0, 0, 0, 0);
        for batch in self.batches.iter().take_while(|batch| batch.arrival < at) {
            offset += batch.remaining;
            if batch.music_started.is_none() {
                run = 0;
            } else {
                run += batch.remaining;
                end = offset;
                count = run.min(media_fade_frames(rate) as usize);
            }
        }
        if end > media.len() / 2 { return 0; }
        for i in 0..count {
            let gain = media_fade_gain(i, count.saturating_sub(1).max(1));
            let offset = (end - 1 - i) * 2;
            for lane in [offset, offset + 1] {
                media[lane] = (media[lane] as f32 * gain).round() as i16;
            }
        }
        count
    }

    // A new song can already be in the FIFO by the time its metadata arrives.
    // Retain all verified new PCM, even when an older read completes later.
    pub fn begin_track(&mut self, media: &mut VecDeque<i16>, since: Instant) -> usize {
        let keep = self.retain_since(media, since);
        self.track_position = Some(0);
        keep
    }

    pub fn retain_since(&mut self, media: &mut VecDeque<i16>, since: Instant) -> usize {
        self.remove_front(self.frames.saturating_sub(media.len() / 2), None);
        let mut fresh = music_since(since);
        if self.ends_before(since) && !self.fresh_partial_since(since) { self.clear_resampler_history(); }
        self.remove_music(media, |batch| batch.music_started.is_some() && !fresh(batch))
    }

    pub fn pause_music(&mut self, media: &mut VecDeque<i16>) {
        self.remove_front(self.frames.saturating_sub(media.len() / 2), None);
        self.remove_music(media, |batch| batch.music_started.is_some());
        self.clear_resampler_history();
        self.last_mixed_music = None;
        self.splice_pending = false;
    }

    fn remove_music(&mut self, media: &mut VecDeque<i16>, mut stale: impl FnMut(&MediaBatch) -> bool) -> usize {
        let prefix = self.batches.iter().take_while(|batch| stale(batch)).map(|batch| batch.remaining).sum::<usize>();
        if prefix == self.frames {
            media.clear();
            // The converter and the last submitted packet outlive the FIFO.
            self.clear_queue();
            return 0;
        }
        // In-order music needs only a prefix drain. Compact samples only when
        // prompts or delayed packets actually split the stale part of the queue.
        if prefix != 0 {
            media.drain(..2 * prefix);
            self.remove_front(prefix, None);
        }
        if self.batches.iter().skip(1).any(&mut stale) {
            let mut keep_samples = self.batches.iter_mut().flat_map(|batch| {
                let samples = batch.remaining * 2;
                let keep = !stale(batch);
                if !keep { batch.remaining = 0; }
                std::iter::repeat_n(keep, samples)
            });
            media.retain(|_| keep_samples.next().unwrap_or(false));
            self.batches.retain(|batch| batch.remaining != 0);
            self.frames = media.len() / 2;
        }
        self.splice_remaining = 0;
        self.track_position = None;
        self.frames
    }

    pub fn clear_resampler_history(&mut self) {
        self.previous_input = None;
        self.partial_music_input = None;
    }

    pub fn retire_unqueued_splice(&mut self) {
        self.splice_pending = false;
        if self.frames == 0 {
            self.splice_remaining = 0;
        }
    }

    pub fn note_splice(&mut self) {
        self.splice_pending = true;
    }

    /// Expire only the PCM that a newly installed realtime stream would inherit.
    /// The mixer can have accepted out-of-order source events before it knew the transport.
    pub fn expire_startup_media(&mut self, media: &mut VecDeque<i16>, now: Instant) -> usize {
        self.remove_front(self.frames.saturating_sub(media.len() / 2), None);
        let mut discarded = 0;
        let mut splice = false;
        let mut keep_samples = self.batches.iter_mut().flat_map(|batch| {
            let frames = batch.remaining;
            let keep = !realtime_media_expired(now, batch.oldest_input);
            if keep {
                batch.splice_before |= std::mem::take(&mut splice);
            } else {
                discarded += frames;
                batch.remaining = 0;
                splice = true;
            }
            std::iter::repeat_n(keep, frames * 2)
        });
        media.retain(|_| keep_samples.next().unwrap_or(true));
        self.batches.retain(|batch| batch.remaining != 0);
        self.frames -= discarded;
        if discarded != 0 && self.has_prompt() {
            self.prompt_frames = self.batches.iter().filter(|batch| batch.music_started.is_none())
                .map(|batch| batch.remaining).sum();
        }
        self.splice_pending |= splice;
        discarded
    }

    #[cfg(test)]
    pub fn take_splice_gains(&mut self, gains: &mut [f32], rate: u32) {
        self.take_mix_gains(gains, rate, None);
    }

    pub fn take_mix_gains(&mut self, mut gains: &mut [f32], rate: u32,
        mut gateway: Option<(&VecDeque<i16>, &mut Vec<std::ops::Range<usize>>)>) -> bool {
        let mut offset = 0;
        let mut prompt = false;
        gains.fill(1.0);
        let fade_frames = media_fade_frames(rate) as usize;
        while !gains.is_empty() {
            let Some(batch) = self.batches.front_mut() else { break; };
            let frames = gains.len().min(batch.remaining);
            if std::mem::take(&mut batch.splice_before) { self.splice_remaining = fade_frames; }
            for gain in gains.iter_mut().take(frames.min(self.splice_remaining)) {
                *gain = media_fade_gain(fade_frames - self.splice_remaining, fade_frames);
                self.splice_remaining -= 1;
            }
            if let Some(started) = batch.music_started {
                self.last_mixed_music = Some(InputTime {
                    arrival: started.min(batch.oldest_input), capture_nanos: batch.capture_nanos,
                });
                if let Some(position) = self.track_position {
                    let total = rate as usize * TRACK_FADE_MS / 1000;
                    let n = frames.min(total.saturating_sub(position));
                    for (i, gain) in gains[..n].iter_mut().enumerate() {
                        *gain = (*gain).min(media_fade_gain(position + i, total));
                    }
                    self.track_position = (position + n < total).then_some(position + n);
                }
            } else if let Some((samples, spans)) = &mut gateway {
                // Only this TTS_DATA span counts. Adjacent music in the same
                // tick must not turn a silent gateway prompt into speech.
                if samples.range(offset..offset + frames * 2).any(|&sample| sample != 0) {
                    prompt = true;
                    spans.push(offset / 2..offset / 2 + frames);
                }
            }
            offset += frames * 2;
            self.remove_front(frames, None);
            gains = &mut gains[frames..];
        }
        prompt
    }

    pub fn discard_front(&mut self, count: usize, setup: Option<Instant>) -> usize {
        if count == 0 { return 0; }
        let (pre_setup, removed_splice) = self.remove_front(count, setup);
        let fading = std::mem::take(&mut self.splice_remaining) != 0;
        if removed_splice || fading {
            if let Some(batch) = self.batches.front_mut() {
                batch.splice_before = true;
            } else {
                self.note_splice();
            }
        }
        pre_setup
    }

    pub fn recent_frames(&mut self, queued: usize, now: Instant) -> usize {
        self.remove_front(self.frames.saturating_sub(queued), None);
        // A short FIFO after a long stall can contain both stale backlog and freshly queued PCM.
        self.batches.iter().rev()
            .take_while(|batch| now.saturating_duration_since(batch.arrival) < RECOVERY_DEADLINE)
            .map(|batch| batch.remaining).sum()
    }

    fn remove_front(&mut self, mut count: usize, setup: Option<Instant>) -> (usize, bool) {
        let mut pre_setup = 0;
        let mut removed_splice = false;
        while count > 0 {
            let Some(batch) = self.batches.front_mut() else { break; };
            let n = count.min(batch.remaining);
            if setup.is_some_and(|at| batch.arrival < at) { pre_setup += n; }
            removed_splice |= std::mem::take(&mut batch.splice_before);
            count -= n;
            self.frames -= n;
            if batch.music_started.is_none() { self.prompt_frames -= n; }
            batch.remaining -= n;
            batch.consumed += n;
            if batch.remaining == 0 { self.batches.pop_front(); }
        }
        (pre_setup, removed_splice)
    }

    #[cfg(test)]
    pub fn observe_push(&mut self, queued_before: usize, appended: usize, overflow: usize,
        arrival: Instant, setup: Option<Instant>, dropped: &mut DroppedFrames) {
        let span = SourceSpan { first_frame: 0, frames: appended, oldest_input: arrival, oldest_read: arrival };
        self.observe_timed_push(queued_before, &[span], appended, overflow, arrival, Some(arrival), None, setup, dropped);
    }

    pub fn observe_timed_push(&mut self, queued_before: usize, spans: &[SourceSpan], converted: usize, overflow: usize,
        arrival: Instant, music_started: Option<Instant>, capture_nanos: Option<u64>, setup: Option<Instant>, dropped: &mut DroppedFrames) {
        // Mirror prior playback/clears without counting them as overflow or touching PCM.
        debug_assert!(self.frames >= queued_before);
        self.remove_front(self.frames - queued_before, None);
        let mut retained_until = 0;
        for span in spans.iter().filter(|span| span.frames != 0) {
            let splice_before = std::mem::take(&mut self.splice_pending) || span.first_frame > retained_until;
            let music_started = music_started.map(|read| read.min(span.oldest_read));
            self.batches.push_back(MediaBatch { arrival, music_started, capture_nanos, remaining: span.frames, consumed: span.first_frame,
                previous_input: self.previous_input, oldest_input: span.oldest_input, splice_before });
            self.frames += span.frames;
            if music_started.is_none() { self.prompt_frames += span.frames; }
            retained_until = span.first_frame + span.frames;
        }
        self.splice_pending |= retained_until < converted;
        if converted == 0 {
            if let Some(started) = music_started {
                let input = self.partial_music_input.get_or_insert(InputTime { arrival: started, capture_nanos });
                input.arrival = input.arrival.min(started);
                input.capture_nanos = input.capture_nanos.into_iter().chain(capture_nanos).min();
            }
        } else {
            self.partial_music_input = None;
        }
        // Resampling can carry an endpoint from the preceding source batch.
        // A push with no new output can still leave that endpoint buffered.
        if !spans.is_empty() || self.previous_input.is_none() {
            self.previous_input = Some(InputTime { arrival, capture_nanos });
        }
        let old = self.discard_front(overflow, setup);
        dropped.media += overflow as u64;
        if setup.is_some() {
            dropped.media_pre_setup += old as u64;
            dropped.media_post_setup += (overflow - old) as u64;
        }
    }

    pub fn head_clock(&mut self, queued: usize, rate: u32) -> Option<(u64, Option<u64>)> {
        self.remove_front(self.frames.saturating_sub(queued), None);
        self.batches.front().map(|batch| {
            let capture = batch.capture_nanos.map(|ns| ns + batch.consumed as u64 * 1_000_000_000 / u64::from(rate));
            (crate::timing::monotonic_at(batch.arrival), capture)
        })
    }

    /// Read the provenance of the next mixer batch without consuming scheduling data.
    pub fn diagnostic_pcm_since(&self, queued: usize, mut frames: usize, since_ns: u64) -> bool {
        if frames == 0 || frames > queued || queued > self.frames { return false; }
        let mut skip = self.frames - queued;
        for batch in &self.batches {
            if skip >= batch.remaining {
                skip -= batch.remaining;
                continue;
            }
            if crate::timing::monotonic_at(batch.arrival) < since_ns
                || batch.capture_nanos.is_some_and(|capture| capture < since_ns)
                || batch.previous_input.is_some_and(|input| !input.since(since_ns)) {
                return false;
            }
            frames = frames.saturating_sub(batch.remaining - skip);
            if frames == 0 { return true; }
            skip = 0;
        }
        false
    }
}

/// Local to one mixer. A control connection can install more than one main sender.
pub(crate) struct PacingTrace {
    stream_id: Option<i64>,
    rtsp: Option<u64>,
    first_media_mono_ns: Option<u64>,
    startup: MissedTicks,
    playback: MissedTicks,
    navigation_only: MissedTicks,
    speech_without_media: MissedTicks,
    pub recovered: u64,
    pub expired_media: u64,
    pub expired_aac: u64,
    pub aac_input_overflow: u64,
    reported_aac_overflow: u64,
    pub costs: WindowCosts,
    pub dropped: DroppedFrames,
    expired_ingress_fragment: Option<(ExpiredIngressScope, usize)>,
    previous: DroppedFrames,
    last_report: Instant,
    window_start_ns: u64,
    pump_start: PumpClock,
}

#[derive(Clone, Copy, PartialEq, Eq)]
struct ExpiredIngressScope {
    source_epoch: u64,
    grant: Option<u64>,
    rate: u32,
    channels: u8,
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) struct CarLinkScope {
    pub rtsp: u64,
    pub stream: i64,
    pub kind: i64,
    pub rate: u32,
    pub grant: u64,
    pub source: u64,
    pub playback: u64,
}

/// Counts decoded transport packets and prepared media independently of their PCM values.
#[derive(Default)]
pub(crate) struct CarLinkContinuity {
    lane: u64,
    active: bool,
    scope: Option<CarLinkScope>,
    last_packet: Option<std::time::Instant>,
    heard_signal: bool,
    last_music: Option<Instant>,
    short_gap: bool,
    burst: Option<MediaBurst>,
    window_start_ns: u64,
    window: CarLinkWindow,
}

// The external MEDIA socket can deliver seconds of old music with fresh receive
// times after a process stall. Track only the brief catch-up after a source gap.
struct MediaBurst {
    start: Instant,
    last_growth: Instant,
    peak_excess_us: u64,
    growth_base_us: u64,
    packets: usize,
    frames: usize,
    source_rate: u32,
    gap: Duration,
}

const MEDIA_GAP: Duration = Duration::from_secs(1);
const MEDIA_OBSERVATION: Duration = Duration::from_millis(500);
const BURST_SETTLE: Duration = Duration::from_millis(60);
// A normal packet may move slightly either side of its nominal arrival time.
const BURST_GROWTH_US: u64 = 20_000;

#[derive(Default)]
struct CarLinkWindow {
    packets: u64,
    bytes: u64,
    gaps: u64,
    min_us: Option<u64>,
    max_us: u64,
    gap_sum_us: u64,
    gaps_over_80ms: u64,
    zero_fill_ticks: u64,
    zero_fill_frames: u64,
    short_gaps: u64,
    short_resumes: u64,
    catch_up_events: u64,
    catch_up_frames: u64,
    catch_up_gap_ms: u64,
}

impl CarLinkContinuity {
    /// Report only transitions that retire queued music. A repeated INIT or
    /// RESUME on the current socket must not discard its first samples.
    pub fn set_lane(&mut self, lane: u64, active: bool) -> bool {
        if lane >= self.lane && (lane, active) != (self.lane, self.active) {
            let retire = self.has_lane() && (lane != self.lane || !active);
            self.lane = lane;
            self.active = active;
            self.select(None, 0);
            return retire;
        }
        false
    }

    pub fn has_lane(&self) -> bool { self.lane != 0 }

    pub fn active(&self) -> bool { self.active }

    pub fn retired_lane(&self, lane: u64) -> bool { lane < self.lane }

    pub fn observe_lane(&mut self, lane: u64, paused: bool) -> bool {
        lane > self.lane && self.set_lane(lane, !paused)
    }

    pub fn accepts_lane(&self, lane: u64) -> bool {
        self.active && self.lane == lane
    }

    pub fn select(&mut self, scope: Option<CarLinkScope>, now_ns: u64) {
        if self.scope != scope {
            self.scope = scope;
            self.last_packet = None;
            self.heard_signal = false;
            self.last_music = None;
            self.short_gap = false;
            self.burst = None;
            self.window = CarLinkWindow::default();
            self.window_start_ns = now_ns;
        }
    }

    pub fn recent_music(&self, now: Instant) -> bool {
        self.active && self.scope.is_some_and(|s| s.kind == 102) && self.heard_signal && self.burst.is_none() &&
            self.last_music.and_then(|last| now.checked_duration_since(last))
                .is_some_and(|age| age < REALTIME_MEDIA_INGRESS_MAX_AGE)
    }

    // Smooth only the final 2 ms of a real underrun, before adding any auxiliary PCM.
    // Preserve stereo, the number of samples, and the exact silent suffix.
    pub fn smooth_short_gap(&mut self, now: Instant, mixed: &mut [i16], ready: usize, rate: u32) {
        if ready >= mixed.len() / 2 || !self.recent_music(now) { return; }
        if !self.short_gap { self.window.short_gaps += 1; }
        self.short_gap = true;
        let tail = ready.min((rate / 500) as usize);
        for (i, frame) in mixed[..ready * 2].rchunks_exact_mut(2).take(tail).enumerate() {
            let gain = media_fade_gain(i, tail);
            for sample in frame { *sample = (*sample as f32 * gain) as i16; }
        }
    }

    pub fn resume_after_gap(&mut self, at: Instant, music: bool) -> bool {
        let resume = std::mem::take(&mut self.short_gap) && music && self.recent_music(at);
        if resume { self.window.short_resumes += 1; }
        resume
    }

    /// Only the external music service has a socket read clock. A TTS alias,
    /// paused lane or ineligible format cannot supply a music baseline.
    pub fn observe_music(&mut self, at: Instant, intake: Instant, music_rate: Option<u32>, fresh_frames: usize, signal: bool) {
        let Some(source_rate) = music_rate else {
            self.last_music = None;
            self.burst = None;
            return;
        };
        // A dropped packet cannot shorten the gap to the next live read.
        if fresh_frames == 0 { return; }
        let previous = self.last_music;
        if previous.is_some_and(|last| last > at) {
            self.burst = None;
            return;
        }
        if previous.is_some() || signal { self.last_music = Some(at); }
        let Some(last) = previous else { return; };
        let gap = at - last;
        if gap >= MEDIA_GAP {
            self.burst = Some(MediaBurst { start: at, last_growth: intake, peak_excess_us: 0,
                growth_base_us: 0, packets: 0, frames: 0, source_rate, gap });
        }
        let Some(burst) = self.burst.as_mut() else { return; };
        let elapsed = at.saturating_duration_since(burst.start);
        if source_rate != burst.source_rate || elapsed > MEDIA_OBSERVATION {
            self.burst = None;
        } else if signal {
            // Silence occupies the socket but cannot prove that music was replayed.
            burst.frames += fresh_frames;
            burst.packets += 1;
            // Measure coverage exactly in the source clock. For settling, a
            // new wave can grow from a local low without setting a new peak.
            let duration_us = burst.frames as u64 * 1_000_000 / u64::from(source_rate);
            let excess_us = duration_us.saturating_sub(elapsed.as_micros() as u64);
            burst.peak_excess_us = burst.peak_excess_us.max(excess_us);
            burst.growth_base_us = burst.growth_base_us.min(excess_us);
            if excess_us >= burst.growth_base_us + BURST_GROWTH_US {
                burst.growth_base_us = excess_us;
                burst.last_growth = intake;
            }
        }
    }

    pub fn burst_pending(&self) -> bool { self.burst.is_some() }

    /// The tick scheduler already advanced RTP across the stall. Only splice the
    /// decoded MEDIA FIFO, once per gap, after the fast reads have settled.
    pub fn trim_media_burst(&mut self, now: Instant, mix: &mut VecDeque<i16>, trace: &mut MediaQueueTrace,
                              music_only: bool, ingress_empty: bool) -> usize {
        let Some(burst) = &self.burst else { return 0; };
        let elapsed = now.saturating_duration_since(burst.start);
        if !music_only || elapsed > MEDIA_OBSERVATION {
            self.burst = None;
            return 0;
        }
        // Empty between two socket reads does not mean caught up. Prebuffered
        // music can easily exceed 200 ms. Require enough excess PCM to cover the
        // original gap within the live allowance, then let the current wave
        // settle. Normal packets keep arriving without extending this wait.
        if burst.packets < 3 ||
            Duration::from_micros(burst.peak_excess_us) + REALTIME_MEDIA_INGRESS_MAX_AGE < burst.gap ||
            now.saturating_duration_since(burst.last_growth) < BURST_SETTLE {
            return 0;
        }
        let Some(scope) = self.scope else { return 0; };
        let rate = scope.rate as usize;
        let queued = mix.len() / 2;
        if queued <= rate / 5 {
            // Even with pending input the scheduler has already caught up.
            // A later normal refill must not inherit evidence from this stall.
            self.burst = None;
            return 0;
        }
        if !ingress_empty { return 0; }
        let trim = queued - rate / 10;
        mix.drain(..trim * 2);
        trace.discard_front(trim, None);
        if let Some(head) = trace.batches.front_mut() { head.splice_before = true; }
        self.window.catch_up_events += 1;
        self.window.catch_up_frames += trim as u64;
        self.window.catch_up_gap_ms = self.window.catch_up_gap_ms.max(burst.gap.as_millis() as u64);
        self.burst = None;
        trim
    }

    pub fn packet(&mut self, at: std::time::Instant, bytes: usize, has_signal: bool) {
        if self.scope.is_none() { return; }
        let window = &mut self.window;
        window.packets += 1;
        window.bytes += bytes as u64;
        if let Some(us) = self.last_packet.and_then(|last| at.checked_duration_since(last)).map(|gap| gap.as_micros() as u64) {
            window.gaps += 1;
            window.min_us = Some(window.min_us.map_or(us, |old| old.min(us)));
            window.max_us = window.max_us.max(us);
            window.gap_sum_us = window.gap_sum_us.saturating_add(us);
            window.gaps_over_80ms += u64::from(us >= 80_000);
        }
        self.last_packet = Some(self.last_packet.map_or(at, |last| last.max(at)));
        self.heard_signal |= has_signal;
    }

    pub fn mix(&mut self, ready: usize, needed: usize) {
        if self.scope.is_none() || !self.heard_signal { return; }
        let missing = needed.saturating_sub(ready) as u64;
        self.window.zero_fill_ticks += u64::from(missing != 0);
        self.window.zero_fill_frames += missing;
    }

    pub fn report(&mut self, now_ns: u64) -> Option<String> {
        let scope = self.scope?;
        let window = std::mem::take(&mut self.window);
        let start = std::mem::replace(&mut self.window_start_ns, now_ns);
        if window.packets == 0 && window.zero_fill_ticks == 0 && window.catch_up_events == 0 { return None; }
        let last_packet_ns = self.last_packet.map(crate::timing::monotonic_at);
        Some(format!(concat!("CARLINK-AUDIO: RTSP#{} streamConnectionID={} type={} rate={} grant={} sourceEpoch={} playback={} lane={} ",
            "windowStartMonoNs={start} monoNs={now_ns} packets={} pcmBytes={} gapCount={} gapMinUs={} gapMaxUs={} gapAvgUs={} ",
            "gapsGe80Ms={} lastPacketMonoNs={:?} zeroFillTicks={} zeroFillFrames={} ",
            "shortGaps={} shortResumes={} mediaCatchUp={} catchUpFrames={} catchUpGapMaxMs={} stage=media_mix no_content"),
            scope.rtsp, scope.stream, scope.kind, scope.rate, scope.grant, scope.source, scope.playback, self.lane,
            window.packets, window.bytes, window.gaps, window.min_us.unwrap_or(0), window.max_us,
            window.gap_sum_us.checked_div(window.gaps).unwrap_or(0), window.gaps_over_80ms,
            last_packet_ns, window.zero_fill_ticks, window.zero_fill_frames,
            window.short_gaps, window.short_resumes,
            window.catch_up_events, window.catch_up_frames, window.catch_up_gap_ms, start = start, now_ns = now_ns))
    }
}

#[cfg(test)]
mod carlink_continuity_tests {
    use super::*;

    const STABLE: CarLinkScope = CarLinkScope { rtsp: 5, stream: 1, kind: 102, rate: 48_000,
        grant: 2, source: 3, playback: 4 };

    fn resumed(at: Instant, gap_ms: u64, packets: usize, fresh: usize) -> CarLinkContinuity {
        let mut link = CarLinkContinuity::default();
        link.set_lane(9, true);
        link.select(Some(STABLE), 10);
        let last = at - Duration::from_millis(gap_ms);
        link.observe_music(last, last, Some(48_000), 1024, true);
        link.packet(last, 4096, true);
        for i in 0..packets {
            link.observe_music(at, at, Some(48_000), if i < fresh { 1024 } else { 0 }, i < fresh);
            link.packet(at, 4096, i < fresh);
        }
        link
    }

    fn queued_music(at: Instant, frames: usize) -> (VecDeque<i16>, MediaQueueTrace) {
        let mut trace = MediaQueueTrace::default();
        trace.observe_push(0, frames, 0, at, None, &mut DroppedFrames::default());
        (VecDeque::from(vec![800; frames * 2]), trace)
    }

    #[test]
    fn short_music_gap_only_shapes_the_stereo_edge_and_splices_once() {
        let now = Instant::now();
        let mut link = resumed(now, 20, 0, 0);
        let mut samples = [0i16; 704];
        samples[..400].chunks_exact_mut(2).for_each(|s| s.copy_from_slice(&[12000, -12000]));
        let original = samples;
        link.smooth_short_gap(now, &mut samples, 352, 48_000);
        assert_eq!(samples, original);
        assert!(!link.resume_after_gap(now, true));
        link.smooth_short_gap(now, &mut samples, 200, 48_000);
        assert_eq!(samples[..208], original[..208]);
        assert!(samples[302] > 0 && samples[302] < 12000 && samples[303] == -samples[302]);
        assert!(samples[398..].iter().all(|&sample| sample == 0));
        link.smooth_short_gap(now, &mut [0; 704], 0, 48_000);
        assert!(link.resume_after_gap(now + Duration::from_millis(70), true));
        assert!(!link.resume_after_gap(now + Duration::from_millis(71), true));
        assert!(link.report(30).unwrap().contains("shortGaps=1 shortResumes=1"));
    }

    #[test]
    fn short_gap_never_follows_a_pause_late_input_new_song_or_pcm_stream() {
        let now = Instant::now();
        for case in 0..5 {
            let mut link = resumed(now, 20, 0, 0);
            if case == 4 {
                link.select(Some(CarLinkScope { kind: 100, ..STABLE }), 15);
                link.observe_music(now, now, Some(44_100), 352, true);
                link.packet(now, 1408, true);
            }
            link.smooth_short_gap(now, &mut [0; 704], 0, 44_100);
            if case == 0 { link.set_lane(9, false); }
            if case == 1 { link.select(Some(CarLinkScope { playback: 5, ..STABLE }), 20); }
            let at = if case == 2 { now + Duration::from_millis(80) } else { now };
            assert!(!link.resume_after_gap(at, case != 3));
            assert!(!link.resume_after_gap(now, true));
        }
    }

    #[test]
    fn silence_cannot_turn_a_normal_music_prefill_into_a_burst() {
        let at = Instant::now();
        for audible_prefix in [0, 1] {
            let mut link = resumed(at, 1000, audible_prefix, audible_prefix);
            for _ in audible_prefix..46 { link.observe_music(at, at, Some(48_000), 1024, false); }
            for _ in 0..12 { link.observe_music(at, at, Some(48_000), 1024, true); }
            let (mut mix, mut trace) = queued_music(at, 24_000);
            mix.make_contiguous()[..(24_000 - 12 * 1024) * 2].fill(0);
            assert_eq!(link.trim_media_burst(at + BURST_SETTLE, &mut mix, &mut trace, true, true), 0);
            assert_eq!(mix.iter().filter(|&&v| v == 800).count(), 12 * 2048);
        }
    }

    #[test]
    fn expired_packet_does_not_shorten_the_observed_music_gap() {
        let at = Instant::now();
        let mut link = resumed(at, 0, 0, 0);
        let stale = at + Duration::from_secs(2);
        link.observe_music(stale, stale + REALTIME_MEDIA_INGRESS_MAX_AGE, Some(48_000), 0, false);
        let start = at + Duration::from_secs(3);
        // 939 ms cannot cover the three seconds since the last accepted music.
        for _ in 0..44 { link.observe_music(start, start, Some(48_000), 1024, true); }
        let (mut mix, mut trace) = queued_music(start, 24_000);
        assert_eq!(link.trim_media_burst(start + BURST_SETTLE, &mut mix, &mut trace, true, true), 0);
    }

    #[test]
    fn a_late_wave_below_the_previous_peak_still_restarts_the_settle_interval() {
        let at = Instant::now();
        let mut link = resumed(at, 3000, 136, 136);
        let (mut mix, mut trace) = queued_music(at, 24_000);
        // Two packets at +55ms add 42.7ms, leaving total excess below the
        // original 2901ms peak. The next wave is still on its way at +60ms.
        for (ms, count, check_ms) in [(55, 2, 60), (80, 3, 139)] {
            let read = at + Duration::from_millis(ms);
            for _ in 0..count { link.observe_music(read, read, Some(48_000), 1024, true); }
            assert_eq!(link.trim_media_burst(at + Duration::from_millis(check_ms),
                &mut mix, &mut trace, true, true), 0);
        }
        assert_eq!(link.trim_media_burst(at + Duration::from_millis(140),
            &mut mix, &mut trace, true, true), 19_200);
    }

    #[test]
    fn two_twenty_ms_packets_in_one_late_read_restart_the_settle_interval() {
        let at = Instant::now();
        for rate in [44_100, 48_000] {
            let mut link = CarLinkContinuity::default();
            link.set_lane(9, true);
            link.select(Some(STABLE), 10);
            let before = at - Duration::from_secs(1);
            let frames = rate as usize / 50;
            link.observe_music(before, before, Some(rate), frames, true);
            for _ in 0..45 { link.observe_music(at, at, Some(rate), frames, true); }
            let (mut mix, mut trace) = queued_music(at, 24_000);
            // A second read starts just before the original settle deadline.
            // Its second packet adds exactly 20 ms over the first one's local low.
            let read = at + Duration::from_millis(55);
            for _ in 0..2 { link.observe_music(read, read, Some(rate), frames, true); }
            assert_eq!(link.trim_media_burst(at + BURST_SETTLE, &mut mix, &mut trace, true, true), 0);
            assert_eq!(link.trim_media_burst(read + BURST_SETTLE, &mut mix, &mut trace, true, true), 19_200);
        }
    }

    #[test]
    fn busy_inbox_cannot_carry_a_drained_burst_into_a_later_refill() {
        let at = Instant::now();
        let mut link = resumed(at, 3000, 142, 142);
        let (mut mix, mut trace) = queued_music(at, 9120);
        assert_eq!(link.trim_media_burst(at + Duration::from_millis(310),
            &mut mix, &mut trace, true, false), 0);
        let refill = at + Duration::from_millis(380);
        for _ in 0..12 { link.observe_music(refill, refill, Some(48_000), 1024, true); }
        mix.extend(std::iter::repeat_n(1200, 12 * 2048));
        trace.observe_push(9120, 12 * 1024, 0, refill, None, &mut DroppedFrames::default());
        assert_eq!(link.trim_media_burst(refill + BURST_SETTLE, &mut mix, &mut trace, true, true), 0);
        assert_eq!(trace.frames, 9120 + 12 * 1024);
    }

    #[test]
    fn exact_twenty_ms_packets_at_the_gap_tolerance_use_the_source_rate() {
        let at = Instant::now();
        for rate in [44_100, 48_000] {
            let mut link = CarLinkContinuity::default();
            link.set_lane(9, true);
            link.select(Some(STABLE), 10);
            let before = at - Duration::from_secs(1);
            let frames = rate as usize / 50;
            link.observe_music(before, before, Some(rate), frames, true);
            for _ in 0..45 { link.observe_music(at, at, Some(rate), frames, true); }
            let (mut mix, mut trace) = queued_music(at, 24_000);
            // A live 20 ms cadence must leave the same 900 ms excess.
            for ms in [20, 40, 60] {
                let read = at + Duration::from_millis(ms);
                link.observe_music(read, read, Some(rate), frames, true);
            }
            assert_eq!(link.trim_media_burst(at + BURST_SETTLE, &mut mix, &mut trace, true, true), 19_200);
            assert_eq!(trace.frames, 4800);
        }
    }

    #[test]
    fn media_recovery_waits_across_separate_socket_bursts_and_a_drained_inbox() {
        let at = Instant::now();
        let mut link = resumed(at, 3030, 12, 12);
        let mut fifo = MediaQueueTrace::default();
        let mut mix = VecDeque::from(vec![123; 12 * 2048]);
        fifo.observe_push(0, 12 * 1024, 0, at, None, &mut DroppedFrames::default());
        // The inbox is empty between reads. Even a long lull doesn't prove
        // that a few hundred milliseconds of music cover a three-second stall.
        for ms in [8, 32, 80] {
            assert_eq!(link.trim_media_burst(at + Duration::from_millis(ms), &mut mix, &mut fifo, true, true), 0);
        }
        let push = |link: &mut CarLinkContinuity, mix: &mut VecDeque<i16>, fifo: &mut MediaQueueTrace, ms, packets, sample| {
            let read = at + Duration::from_millis(ms);
            for _ in 0..packets {
                link.observe_music(read, read, Some(48_000), 1024, true);
                link.packet(read, 4096, true);
                let before = mix.len() / 2;
                mix.extend(std::iter::repeat_n(sample, 2048));
                let overflow = (before + 1024).saturating_sub(24_000);
                mix.drain(..overflow * 2);
                fifo.observe_push(before, 1024, overflow, read, None, &mut DroppedFrames::default());
            }
        };
        push(&mut link, &mut mix, &mut fifo, 90, 80, 456);
        assert_eq!(link.trim_media_burst(at + Duration::from_millis(168), &mut mix, &mut fifo, true, true), 0);
        push(&mut link, &mut mix, &mut fifo, 180, 59, 789);
        assert_eq!(link.trim_media_burst(at + Duration::from_millis(190), &mut mix, &mut fifo, true, true), 0);
        // Live music continues every ~21 ms. It must not keep postponing recovery.
        for ms in [201, 223, 244] { push(&mut link, &mut mix, &mut fifo, ms, 1, 900); }
        let settled = at + Duration::from_millis(254);
        assert_eq!(link.trim_media_burst(settled, &mut mix, &mut fifo, true, true), 19_200);
        assert_eq!((mix[0], mix[9599]), (789, 900));
        assert!(!link.burst_pending());
    }

    #[test]
    fn music_prebuffer_after_a_silent_source_gap_is_not_evidence_of_replay() {
        let at = Instant::now();
        for (packets, frames) in [(3, 3840), (12, 1024)] {
            let mut link = resumed(at, 0, 0, 0);
            let start = at + Duration::from_secs(1);
            let mut fifo = MediaQueueTrace::default();
            for _ in 0..packets {
                link.observe_music(start, start, Some(48_000), frames, true);
                link.packet(start, frames * 4, true);
            }
            let queued = packets * frames;
            let mut mix = VecDeque::from(vec![230; queued * 2]);
            fifo.observe_push(0, queued, 0, start, None, &mut DroppedFrames::default());
            for ms in [8, 32, 64, 120, 501] {
                assert_eq!(link.trim_media_burst(start + Duration::from_millis(ms), &mut mix, &mut fifo, true, true), 0);
            }
            assert_eq!((mix.len(), fifo.frames), (queued * 2, queued));
            assert!(!link.burst_pending());
        }
    }

    #[test]
    fn carlink_burst_after_three_seconds_splices_the_latest_stereo_pcm_only_once() {
        let at = Instant::now();
        let mut link = resumed(at, 3030, 141, 141);
        let mut fifo = MediaQueueTrace::default();
        let mut mix = VecDeque::new();
        let mut drops = DroppedFrames::default();
        for i in 0..142 {
            mix.extend(std::iter::repeat_n(i as i16, 2048));
            let queued = mix.len() / 2 - 1024;
            let overflow = (mix.len() / 2).saturating_sub(24_000);
            mix.drain(..overflow * 2);
            fifo.observe_push(queued, 1024, overflow, at, None, &mut drops);
        }
        assert_eq!(link.trim_media_burst(at, &mut mix, &mut fifo, true, true), 0);
        link.report(20); // The observation survives a diagnostics window boundary.
        let intake = at + Duration::from_millis(16);
        // The first reads are already a burst. A dispatch backlog must not consume
        // the one splice before all of the pending socket reads are admitted.
        assert_eq!(link.trim_media_burst(intake, &mut mix, &mut fifo, true, false), 0);
        link.observe_music(at, intake, Some(48_000), 1024, true);
        link.packet(at, 4096, true);
        assert_eq!(link.trim_media_burst(intake, &mut mix, &mut fifo, true, true), 0);
        let settled = intake + BURST_SETTLE;
        assert_eq!(link.trim_media_burst(settled, &mut mix, &mut fifo, true, true), 19_200);
        assert_eq!(mix.len(), 9600);
        assert_eq!((mix[0], mix[9599]), (137, 141));
        assert_eq!(fifo.frames, 4800);
        assert_eq!(drops.media, 142 * 1024 - 24_000);
        let mut gains = [1.0; 352];
        fifo.take_splice_gains(&mut gains, 48_000);
        assert_eq!((gains[0], gains[120], gains[240]), (0.0, 0.5, 1.0));
        assert!(link.burst.is_none());
        assert!(link.report(30).unwrap().contains("mediaCatchUp=1 catchUpFrames=19200 catchUpGapMaxMs=3030"));
    }

    #[test]
    fn carlink_counts_source_duration_separately_from_mixer_rate_and_needs_real_backlog() {
        let at = Instant::now();
        let start = at + Duration::from_secs(2);
        // 90 * 950 frames cover 1.94s at 44.1 kHz but only 1.78s at 48 kHz.
        let recovered = || {
            let mut link = CarLinkContinuity::default();
            link.set_lane(9, true);
            link.select(Some(STABLE), 10);
            link.observe_music(at, at, Some(44_100), 950, true);
            for _ in 0..90 {
                link.observe_music(start, start, Some(44_100), 950, true);
                link.packet(start, 3800, true);
            }
            link
        };
        let mut link = recovered();
        let mut mix = VecDeque::from(vec![12; 9600 * 2]);
        let mut fifo = MediaQueueTrace::default();
        fifo.observe_push(0, 9600, 0, start, None, &mut DroppedFrames::default());
        let tick = start + BURST_SETTLE;
        assert_eq!(link.trim_media_burst(tick, &mut mix, &mut fifo, true, true), 0);
        assert!(!link.burst_pending());
        link.observe_music(tick, tick, Some(44_100), 643, true);
        mix.extend(std::iter::repeat_n(21, 700 * 2));
        fifo.observe_push(9600, 700, 0, tick, None, &mut DroppedFrames::default());
        assert_eq!(link.trim_media_burst(tick, &mut mix, &mut fifo, true, true), 0);
        assert_eq!(fifo.frames, 10_300);
        // A separate stall with the same queue still above 200 ms on its
        // first settled tick must keep 100 ms at the mixer rate.
        assert_eq!(recovered().trim_media_burst(tick, &mut mix, &mut fifo, true, true), 5500);
        assert_eq!(fifo.frames, 4800);
    }

    #[test]
    fn carlink_jitter_normal_refill_expired_ingress_and_old_scopes_do_not_trim() {
        let at = Instant::now();
        let mut cases = vec![resumed(at, 999, 20, 20), resumed(at, 3020, 3, 3),
            resumed(at, 3020, 140, 2)];
        for scope in [CarLinkScope { grant: 9, ..STABLE }, CarLinkScope { playback: 5, ..STABLE },
                      CarLinkScope { source: 4, ..STABLE }, CarLinkScope { stream: 2, ..STABLE }] {
            let mut link = resumed(at, 3000, 142, 142);
            link.select(Some(scope), 100);
            cases.push(link);
        }
        let mut lane = resumed(at, 3000, 142, 142);
        lane.set_lane(10, true);
        assert!(lane.retired_lane(9) && !lane.accepts_lane(9));
        assert!(!lane.retired_lane(10) && lane.accepts_lane(10));
        cases.push(lane);
        let mut tts = resumed(at, 3000, 142, 142);
        tts.observe_music(at, at, None, 1024, false);
        cases.push(tts);
        let mut fifo = MediaQueueTrace::default();
        let mut mix = VecDeque::from(vec![100i16; 48_000]);
        fifo.observe_push(0, 24_000, 0, at, None, &mut DroppedFrames::default());
        let tick = at + BURST_SETTLE;
        for mut link in cases {
            assert_eq!(link.trim_media_burst(tick, &mut mix, &mut fifo, true, true), 0);
        }
        let mut normal = resumed(at, 3000, 1, 1);
        for i in 1..=20 {
            let next = at + Duration::from_micros(21333 * i);
            normal.observe_music(next, next, Some(48_000), 1024, true);
            normal.packet(next, 4096, true);
            assert_eq!(normal.trim_media_burst(next + Duration::from_millis(8), &mut mix, &mut fifo, true, true), 0);
        }
        let mut interrupted = resumed(at, 3000, 142, 142);
        assert_eq!(interrupted.trim_media_burst(tick, &mut mix, &mut fifo, false, true), 0);
        assert_eq!(interrupted.trim_media_burst(tick, &mut mix, &mut fifo, true, true), 0);
        assert_eq!(resumed(at, 3000, 142, 142).trim_media_burst(at + Duration::from_millis(501),
            &mut mix, &mut fifo, true, true), 0);
        assert_eq!(fifo.frames, 24_000);
    }

    #[test]
    fn arrival_gaps_and_zero_fill_share_the_active_grant_without_counting_source_silence() {
        let start = std::time::Instant::now();
        let mut trace = CarLinkContinuity::default();
        let scope = CarLinkScope { rtsp: 4, stream: 44, kind: 102, rate: 44_100,
            grant: 1, source: 2, playback: 3 };
        trace.set_lane(8, true);
        trace.select(Some(scope), 10);
        trace.packet(start, 7168, false);
        trace.mix(350, 352);
        trace.packet(start + Duration::from_millis(40), 7168, true);
        trace.mix(352, 352);
        trace.mix(300, 352);
        trace.packet(start + Duration::from_millis(130), 7168, false);
        let report = trace.report(20).unwrap();
        assert!(report.contains("gapCount=2 gapMinUs=40000 gapMaxUs=90000"), "{report}");
        assert!(report.contains("zeroFillTicks=1 zeroFillFrames=52"), "{report}");
        trace.select(Some(CarLinkScope { grant: 2, ..scope }), 20);
        trace.packet(start + Duration::from_millis(800), 7168, true);
        let report = trace.report(30).unwrap();
        assert!(report.contains("grant=2") && report.contains("gapCount=0"), "{report}");
        trace.set_lane(8, false);
        trace.select(None, 30);
        assert!(trace.report(40).is_none());
        trace.set_lane(9, true);
        trace.set_lane(8, false);
        assert!(trace.accepts_lane(9));
    }
}

#[derive(Default)]
struct MissedTicks {
    recoveries: u64,
    skipped: u64,
    max_late_us: u128,
}

#[derive(Default)]
pub(crate) struct WindowCosts {
    pub sync_us: u128,
    pub mix_us: u128,
    mix_cpu_us: Option<u64>,
    pub send_us: u128,
    pub wake: StagePeak,
    pub pcm_dispatch: StagePeak,
    pub pcm_enqueue: StagePeak,
    pub mix: StagePeak,
    pub aac: StagePeak,
    pub udp: StagePeak,
}

impl WindowCosts {
    fn stalled(&self) -> bool {
        // A shutdown can interrupt a slow send before the next tick counts a recovery.
        const STALL_US: u128 = 100_000;
        self.sync_us.max(self.mix_us).max(self.send_us) >= STALL_US ||
            [self.wake.0, self.pcm_dispatch.0, self.pcm_enqueue.0, self.mix.0, self.aac.0, self.udp.0]
                .into_iter().flatten().any(|span| u128::from(span.duration_ns()) >= STALL_US * 1_000)
    }

    pub fn observe_mix(&mut self, span: StageSpan, cpu_ns: Option<u64>) {
        if self.mix.0.is_none_or(|previous| span.duration_ns() > previous.duration_ns()) {
            self.mix_us = u128::from(span.duration_ns() / 1_000);
            self.mix_cpu_us = cpu_ns.map(|n| n / 1_000);
            self.mix.observe(span);
        }
    }
}

pub(crate) fn thread_cpu_ns() -> Option<u64> {
    let mut ts = libc::timespec { tv_sec: 0, tv_nsec: 0 };
    if unsafe { libc::clock_gettime(libc::CLOCK_THREAD_CPUTIME_ID, &mut ts) } != 0 { return None; }
    Some(ts.tv_sec as u64 * 1_000_000_000 + ts.tv_nsec as u64)
}

#[derive(Clone, Copy)]
struct PumpClock {
    tid: i32,
    cpu_ns: Option<u64>,
}

impl PumpClock {
    fn current() -> Self { Self { tid: thread_id(), cpu_ns: thread_cpu_ns() } }

    // Measure on the pump itself. By the time a queued diagnostic reaches Android,
    // its thread may no longer exist or its tid may belong to another engine.
    fn append_tail(self, line: &mut String, end: Self, costs: &WindowCosts, nice: impl FnOnce() -> Option<i32>) {
        use std::fmt::Write;
        if self.tid <= 0 || self.tid != end.tid ||
            [costs.wake.0, costs.mix.0, costs.udp.0].into_iter().flatten().any(|s| s.tid != self.tid) {
            line.push_str(" pumpTid=NA pumpNice=NA pumpCpuUs=NA");
            return;
        }
        let cpu_us = end.cpu_ns.zip(self.cpu_ns).and_then(|(now, start)| now.checked_sub(start)).map(|ns| ns / 1_000);
        let _ = write!(line, " pumpTid={} pumpNice={} pumpCpuUs={}", self.tid,
            nice().map_or_else(|| "NA".into(), |n| n.to_string()),
            cpu_us.map_or_else(|| "NA".into(), |n| n.to_string()));
    }
}

#[derive(Clone, Copy)]
pub(crate) struct StageSpan {
    start_ns: u64,
    end_ns: u64,
    tid: i32,
}

impl StageSpan {
    pub fn from_end(end_ns: u64, elapsed_ns: u128, tid: i32) -> Self {
        Self { start_ns: end_ns.saturating_sub(u64::try_from(elapsed_ns).unwrap_or(u64::MAX)), end_ns, tid }
    }

    pub fn since(start_ns: u64) -> Self {
        Self { start_ns, end_ns: crate::timing::monotonic_nanos().max(start_ns), tid: thread_id() }
    }

    pub fn duration_ns(self) -> u64 { self.end_ns - self.start_ns }
}

pub(crate) fn thread_id() -> i32 {
    #[cfg(target_os = "android")]
    { unsafe { libc::gettid() } }
    #[cfg(not(target_os = "android"))]
    { 0 }
}

#[derive(Default)]
pub(crate) struct StagePeak(Option<StageSpan>);

impl StagePeak {
    pub fn observe(&mut self, span: StageSpan) {
        if self.0.is_none_or(|previous| span.duration_ns() > previous.duration_ns()) {
            self.0 = Some(span);
        }
    }

    pub fn merge(&mut self, other: Self) {
        if let Some(span) = other.0 { self.observe(span); }
    }
}

impl std::fmt::Display for StagePeak {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self.0 {
            Some(span) => write!(f, "{},{},{}", span.start_ns, span.end_ns, span.tid),
            None => f.write_str("NA"),
        }
    }
}

#[derive(Default)]
pub(crate) struct AudioIoCosts {
    pub aac: StagePeak,
    pub udp: StagePeak,
}

pub(crate) fn boot_clock_anchor() -> Option<(u64, u64)> {
    #[cfg(target_os = "android")]
    {
        let before = crate::timing::monotonic_nanos();
        let mut ts = libc::timespec { tv_sec: 0, tv_nsec: 0 };
        if unsafe { libc::clock_gettime(libc::CLOCK_BOOTTIME, &mut ts) } != 0 { return None; }
        let after = crate::timing::monotonic_nanos();
        Some((before + after.saturating_sub(before) / 2, ts.tv_sec as u64 * 1_000_000_000 + ts.tv_nsec as u64))
    }
    #[cfg(not(target_os = "android"))]
    { None }
}

impl PacingTrace {
    pub fn new() -> Self {
        Self { stream_id: None, rtsp: None, first_media_mono_ns: None,
            startup: MissedTicks::default(), playback: MissedTicks::default(),
            navigation_only: MissedTicks::default(), speech_without_media: MissedTicks::default(),
            recovered: 0, expired_media: 0, expired_aac: 0, aac_input_overflow: 0, reported_aac_overflow: 0,
            costs: WindowCosts::default(), dropped: Default::default(), expired_ingress_fragment: None, previous: Default::default(),
            last_report: Instant::now(), window_start_ns: crate::timing::monotonic_nanos(), pump_start: PumpClock::current() }
    }

    pub fn select_stream(&mut self, rtsp: Option<u64>, stream_id: Option<i64>) -> Option<String> {
        if (self.rtsp, self.stream_id) == (rtsp, stream_id) { return None; }
        let now = crate::timing::monotonic_nanos();
        let tail = self.final_sample(now);
        // sample() advances the baseline only when the old stream emitted a report.
        if tail.is_none() { self.pump_start = PumpClock::current(); }
        self.rtsp = rtsp;
        self.stream_id = stream_id;
        self.first_media_mono_ns = None;
        self.startup = MissedTicks::default();
        self.playback = MissedTicks::default();
        self.navigation_only = MissedTicks::default();
        self.speech_without_media = MissedTicks::default();
        self.recovered = 0;
        self.expired_media = 0;
        self.expired_aac = 0;
        self.aac_input_overflow = 0;
        self.reported_aac_overflow = 0;
        self.costs = WindowCosts::default();
        self.dropped = DroppedFrames::default();
        self.expired_ingress_fragment = None;
        self.previous = DroppedFrames::default();
        self.last_report = Instant::now();
        self.window_start_ns = now;
        tail
    }

    // The sender's counter is already consumed on every mixer tick. The one-second
    // rate report needs its own cursor, independent of the five-second trace.
    pub fn take_aac_overflow_delta(&mut self) -> u64 {
        let previous = std::mem::replace(&mut self.reported_aac_overflow, self.aac_input_overflow);
        self.aac_input_overflow.saturating_sub(previous)
    }

    pub fn note_expired_ingress(&mut self, source_epoch: u64, grant: Option<u64>, (rate, channels): (u32, u8), bytes: usize) {
        if !(1..=2).contains(&channels) || rate == 0 || bytes == 0 { return; }
        let scope = ExpiredIngressScope { source_epoch, grant, rate, channels };
        let stride = usize::from(channels) * size_of::<i16>();
        let previous = self.expired_ingress_fragment.filter(|(old, _)| *old == scope).map_or(0, |(_, bytes)| bytes);
        let tail = previous + bytes % stride;
        self.dropped.expired_media_ingress = self.dropped.expired_media_ingress
            .saturating_add((bytes / stride + tail / stride) as u64);
        self.expired_ingress_fragment = Some((scope, tail % stride));
    }

    pub fn note_media_queued(&mut self) {
        self.first_media_mono_ns.get_or_insert_with(crate::timing::monotonic_nanos);
    }

    pub fn observe_tick(&mut self, missed: u64, skipped: u64, late: Duration, aux_without_media: Option<Kind>) {
        let counters = match aux_without_media {
            Some(Kind::Navigation) => &mut self.navigation_only,
            Some(Kind::Speech) => &mut self.speech_without_media,
            None if self.first_media_mono_ns.is_some() => &mut self.playback,
            None => &mut self.startup,
        };
        counters.max_late_us = counters.max_late_us.max(late.as_micros());
        counters.recoveries += u64::from(missed > 0);
        counters.skipped = counters.skipped.saturating_add(skipped);
    }

    pub fn periodic(&mut self) -> Option<String> {
        (self.last_report.elapsed() >= Duration::from_secs(5))
            .then(|| self.sample("periodic", crate::timing::monotonic_nanos()))
    }

    fn final_sample(&mut self, now: u64) -> Option<String> {
        (self.stream_id.is_some() || self.startup.recoveries > 0 || self.playback.recoveries > 0
            || self.navigation_only.recoveries > 0 || self.speech_without_media.recoveries > 0
            || self.dropped != DroppedFrames::default() || self.expired_aac > 0 || self.aac_input_overflow > 0
            || self.costs.stalled())
            .then(|| self.sample("retired", now))
    }

    fn sample(&mut self, reason: &str, now: u64) -> String {
        let pump_start = std::mem::replace(&mut self.pump_start, PumpClock::current());
        let rtsp = self.rtsp.map_or_else(|| "unknown".into(), |n| n.to_string());
        let stream_id = self.stream_id.map_or_else(|| "unknown".into(), |n| n.to_string());
        let label = format!("RTSP#{rtsp} streamConnectionID={stream_id}");
        let start = std::mem::replace(&mut self.window_start_ns, now);
        let previous = std::mem::replace(&mut self.previous, self.dropped);
        let costs = std::mem::take(&mut self.costs);
        let media_delta = self.dropped.media - previous.media;
        let pre = self.dropped.media_pre_setup - previous.media_pre_setup;
        let post = self.dropped.media_post_setup - previous.media_post_setup;
        let anchor = boot_clock_anchor().map_or_else(|| "NA".into(), |(mono, boot)| format!("{mono},{boot}"));
        let first_media = self.first_media_mono_ns.map_or_else(|| "NA".into(), |ns| ns.to_string());
        self.last_report = Instant::now();
        let mut line = format!(concat!("AUDIO-PACING: {} monoNs={} windowStartMonoNs={} reason={} recoveries={} ",
            "skipped_source_frames={} dropped_media_frames={} tts_overflow_frames={} voice_overflow_frames={} ",
            "recovered_source_frames={} expired_media_frames={} expired_aac_frames={} aac_queue_dropped_frames={} ",
            "max_late_us={} dropped_media_frames_delta={} tts_overflow_frames_delta={} voice_overflow_frames_delta={} ",
            "media_pre_setup_delta={} media_post_setup_delta={} media_setup_unknown_delta={} ",
            "expired_media_ingress_frames={} expired_media_ingress_frames_delta={} ",
            "window_max_sync_us={} window_max_mix_us={} window_max_send_us={} ",
            "startup_silence_recoveries={} startup_silence_skipped_frames={} startup_max_late_us={} firstMediaMonoNs={} ",
            "nav_only_recoveries={} nav_only_skipped_frames={} nav_only_max_late_us={} ",
            "speech_without_media_recoveries={} speech_without_media_skipped_frames={} speech_without_media_max_late_us={} ",
            "clockAnchorMonoBootNs={} wake={} pcmDispatch={} pcmEnqueue={} mix={} aac={} udp={} peakMixCpuUs={}"),
            label, now, start, reason, self.playback.recoveries, self.playback.skipped, self.dropped.media, self.dropped.tts_overflow,
            self.dropped.voice_overflow, self.recovered, self.expired_media, self.expired_aac,
            self.aac_input_overflow, self.playback.max_late_us, media_delta,
            self.dropped.tts_overflow - previous.tts_overflow, self.dropped.voice_overflow - previous.voice_overflow,
            pre, post, media_delta - pre - post,
            self.dropped.expired_media_ingress, self.dropped.expired_media_ingress - previous.expired_media_ingress,
            costs.sync_us, costs.mix_us, costs.send_us, self.startup.recoveries, self.startup.skipped,
            self.startup.max_late_us, first_media,
            self.navigation_only.recoveries, self.navigation_only.skipped, self.navigation_only.max_late_us,
            self.speech_without_media.recoveries, self.speech_without_media.skipped, self.speech_without_media.max_late_us,
            anchor, costs.wake, costs.pcm_dispatch, costs.pcm_enqueue, costs.mix, costs.aac, costs.udp,
            costs.mix_cpu_us.map_or_else(|| "NA".into(), |n| n.to_string()));
        // A long stall can itself make the five-second report due. Capture it before
        // the window resets, even if the pump is stopped immediately afterwards.
        if reason == "retired" || costs.stalled() {
            pump_start.append_tail(&mut line, self.pump_start, &costs, crate::audio_thread::current_nice);
        }
        line
    }
}

impl Drop for PacingTrace {
    fn drop(&mut self) {
        if let Some(line) = self.final_sample(crate::timing::monotonic_nanos()) { crate::media_log::offer(line); }
    }
}

pub(crate) fn period(rate: u32) -> Duration { Duration::from_nanos(352 * 1_000_000_000 / u64::from(rate)) }

pub(crate) fn current_pcm_due(scheduled: Instant, missed_frames: u64, rate: u32) -> Instant {
    let missed_slots = missed_frames / crate::audio_out::SAMPLES_PER_PACKET as u64;
    let slot_ns = period(rate).as_nanos() as u64;
    scheduled + Duration::from_nanos(missed_slots.saturating_mul(slot_ns))
}

pub(crate) const RECOVERY_DEADLINE: Duration = Duration::from_millis(60);
// Time spent waiting for the mixer to accept a realtime media event.
pub(crate) const REALTIME_MEDIA_INGRESS_MAX_AGE: Duration = Duration::from_millis(100);
pub(crate) const MAX_RECOVERY_BLOCKS: usize = 8;
pub(crate) const TRACK_FADE_MS: usize = 20;

pub(crate) fn media_fade_frames(rate: u32) -> u32 {
    rate * 5 / 1000
}

pub(crate) fn media_fade_gain(position: usize, frames: usize) -> f32 {
    let phase = position as f32 / frames as f32;
    // Smoothstep keeps the slope flat at both ends of the fade.
    phase * phase * (3.0 - 2.0 * phase)
}

pub(crate) fn realtime_media_expired(now: Instant, oldest_input: Instant) -> bool {
    now.saturating_duration_since(oldest_input) >= REALTIME_MEDIA_INGRESS_MAX_AGE
}

pub(crate) fn expire_appended_media(media: &mut VecDeque<i16>, queued_before: usize, spans: &mut Vec<SourceSpan>,
    setup: Instant) -> usize {
    let mut discarded = 0;
    spans.retain(|span| {
        if !realtime_media_expired(setup, span.oldest_input) { return true; }
        let offset = queued_before + span.first_frame - discarded;
        media.drain(offset * 2..(offset + span.frames) * 2);
        discarded += span.frames;
        false
    });
    discarded
}

pub(crate) struct RecoveryPlan {
    pub recovered: usize,
    pub skipped: u64,
    pub discard: usize,
    pub first_due: Instant,
}

/// Right-align a short ready queue to the current slot instead of draining frames for slots
/// that have no PCM. If part of a long stall has expired and the FIFO is short, only reuse
/// its recently received suffix; do not relabel an old, incomplete backlog as live media.
pub(crate) fn plan_recovery(scheduled: Instant, now: Instant, rate: u32, queued: usize,
                            recent: usize) -> RecoveryPlan {
    let spf = crate::audio_out::SAMPLES_PER_PACKET;
    let slot = period(rate);
    let late = now.saturating_duration_since(scheduled);
    let missed = (late.as_nanos() / slot.as_nanos()).min(u64::MAX as u128 / spf as u128) as u64;
    let current_due = current_pcm_due(scheduled, missed * spf as u64, rate);
    let current_age = now.saturating_duration_since(current_due);
    let eligible = (RECOVERY_DEADLINE.saturating_sub(current_age).as_nanos().saturating_sub(1)
        / slot.as_nanos()).min(missed as u128).min(MAX_RECOVERY_BLOCKS as u128) as usize;

    let complete = (queued / spf) as u64 > missed;
    let available = if complete || missed == eligible as u64 { queued } else { recent.min(queued) };
    let recovered = (available / spf).saturating_sub(1).min(eligible) * spf;
    let skipped = missed * spf as u64 - recovered as u64;
    let discard = if complete { skipped as usize } else { queued - available };
    RecoveryPlan { recovered, skipped, discard, first_due: current_due - slot * (recovered / spf) as u32 }
}

/// Catch up missed mixer slots on a buffered TCP audio stream (`type=103`) without
/// discarding queued music or advancing the RTP timestamp across recoverable jitter.
pub(crate) fn plan_buffered_recovery(scheduled: Instant, now: Instant, rate: u32, queued: usize) -> RecoveryPlan {
    let spf = crate::audio_out::SAMPLES_PER_PACKET;
    let slot = period(rate);
    let late = now.saturating_duration_since(scheduled);
    let missed_slots = (late.as_nanos() / slot.as_nanos()).min(u64::MAX as u128 / spf as u128) as u64;
    let current_due = current_pcm_due(scheduled, missed_slots * spf as u64, rate);
    let available_extra_slots = (queued / spf).saturating_sub(1);
    let recovered_slots = (missed_slots.min(MAX_RECOVERY_BLOCKS as u64) as usize).min(available_extra_slots);
    let recovered = recovered_slots * spf;
    let skipped = missed_slots * spf as u64 - recovered as u64;
    RecoveryPlan { recovered, skipped, discard: 0, first_due: current_due - slot * recovered_slots as u32 }
}

pub(crate) fn interval(rate: u32) -> tokio::time::Interval {
    let mut tick = tokio::time::interval(period(rate));
    tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
    tick
}

/// Whole 352-frame source blocks missed while the worker was stalled. Sub-period jitter
/// must not reset a codec or discard a complete audio block.
pub(crate) fn missed_source_frames(scheduled: tokio::time::Instant, now: tokio::time::Instant, rate: u32) -> u64 {
    let late = now.saturating_duration_since(scheduled).as_nanos();
    (late / period(rate).as_nanos()).min(u64::MAX as u128 / 352) as u64 * 352
}

#[cfg(test)]
mod tests {
    use super::*;

    fn input_span(frames: usize, arrival: Instant) -> [SourceSpan; 1] {
        [SourceSpan { first_frame: 0, frames, oldest_input: arrival, oldest_read: arrival }]
    }

    #[test]
    fn overflow_and_fifo_discard_carry_the_unheard_splice_to_surviving_pcm() {
        let mut fifo = MediaQueueTrace::default();
        let mut drops = DroppedFrames::default();
        let now = Instant::now();
        fifo.observe_push(0, 100, 0, now, None, &mut drops);
        fifo.note_splice();
        fifo.observe_push(100, 300, 150, now, None, &mut drops);
        let mut gains = [1.0; 121];
        fifo.take_splice_gains(&mut gains, 48_000);
        assert_eq!(gains[0], 0.0);
        assert_eq!(gains[120], 0.5);

        fifo.discard_front(129, None);
        fifo.observe_push(0, 300, 0, now, None, &mut drops);
        fifo.take_splice_gains(&mut gains, 48_000);
        assert_eq!(gains[0], 0.0);
        assert_eq!(gains[120], 0.5);

        fifo.retire_unqueued_splice();
        fifo.take_splice_gains(&mut gains, 48_000);
        assert_eq!(gains[0], media_fade_gain(121, 240));
        assert_eq!(gains[120], 1.0);
    }

    #[test]
    fn skip_fades_only_the_queued_old_tail_and_keeps_new_audio_ahead_of_metadata() {
        for rate in [44_100, 48_000] {
            let mut fifo = MediaQueueTrace::default();
            let mut drops = DroppedFrames::default();
            let old = Instant::now();
            let command = old + Duration::from_millis(10);
            let fresh = command + Duration::from_millis(80);
            let mut pcm = VecDeque::from([1000, -1000].repeat(352));
            fifo.observe_push(0, 352, 0, old, None, &mut drops);
            // A CarLife read that started before the command is still stale
            // even though the socket finished reading it after the command.
            pcm.extend([2100, -2100].repeat(64));
            fifo.observe_timed_push(352, &input_span(64, fresh), 64, 0, fresh, Some(old), None, None, &mut drops);
            pcm.extend([3200, -3200].repeat(1200));
            fifo.observe_push(416, 1200, 0, fresh, None, &mut drops);
            assert_eq!(fifo.fade_track_tail(&mut pcm, command, rate), media_fade_frames(rate) as usize);
            assert_eq!((pcm[0], pcm[1], pcm[702], pcm[703]), (1000, -1000, 0, 0));
            assert_eq!((pcm[704], pcm[705]), (2100, -2100));
            assert_eq!(fifo.begin_track(&mut pcm, command), 1200);
            assert_eq!(pcm, [3200, -3200].repeat(1200));
            fifo.retire_unqueued_splice(); // MEDIA_INIT before the next mixer tick.
            let mut gains = [0.0; 1200];
            for tick in gains.chunks_mut(352) { fifo.take_splice_gains(tick, rate); }
            let fade = rate as usize / 50;
            assert_eq!(gains[0], 0.0);
            assert!(gains[120] > 0.0);
            assert_eq!(gains[fade / 2], 0.5);
            assert!(gains[fade..].iter().all(|&g| g == 1.0));
        }
    }

    #[test]
    fn delayed_music_cannot_erase_a_new_head_or_fade_interleaved_gateway_prompts() {
        let mut trace = MediaQueueTrace::default();
        let mut pcm = VecDeque::new();
        let mut drops = DroppedFrames::default();
        let old = Instant::now();
        let key = old + Duration::from_millis(10);
        let fresh = key + Duration::from_millis(20);
        // A delayed old read can also be the final batch at the time of confirmation.
        for (arrival, music, sample, frames) in [
            (old, Some(old), 100i16, 8), (old, None, 700, 3),
            (fresh, Some(key), 200, 480), (fresh, Some(old), 101, 2),
            (fresh, None, 800, 1), (fresh, Some(fresh), 300, 481), (fresh, Some(old), 102, 1),
        ] {
            trace.observe_timed_push(pcm.len() / 2, &input_span(frames, arrival), frames, 0,
                arrival, music, None, None, &mut drops);
            pcm.extend([sample, -sample].repeat(frames));
        }
        assert!(trace.has_prompt());
        assert!(trace.contains_music_since(key));
        assert!(!trace.mixed_music_since(key));
        assert!(trace.ends_before(key));
        assert_eq!(trace.fade_track_tail(&mut pcm, key, 48_000), 8);
        assert_eq!((pcm[14], pcm[15], pcm[16], pcm[17]), (0, 0, 700, -700));
        assert_eq!(trace.begin_track(&mut pcm, key), 965);
        assert_eq!(pcm, [[700, -700].repeat(3), [200, -200].repeat(480),
            [800, -800].repeat(1), [300, -300].repeat(481)].concat());
        assert!(!trace.mixed_music_since(key));
        assert!(!trace.ends_before(key));
        let mut prompt = [0.0; 3];
        trace.take_splice_gains(&mut prompt, 48_000);
        assert_eq!(prompt, [1.0; 3]);
        assert!(!trace.mixed_music_since(key));
        assert!(trace.has_prompt());
        let mut gains = [0.0; 962];
        trace.take_splice_gains(&mut gains, 48_000);
        assert_eq!((gains[0], gains[480], gains[481], gains[961]), (0.0, 1.0, 0.5, 1.0));
        assert!(!trace.has_prompt());
        assert!(!trace.contains_music_since(key));
        assert!(trace.mixed_music_since(key));
        assert!(!trace.mixed_music_since(fresh + Duration::from_millis(1)));
    }

    #[test]
    fn late_capture_and_carried_samples_are_checked_independently_of_delivery() {
        let mut fifo = MediaQueueTrace::default();
        let mut pcm = VecDeque::new();
        let mut converter = crate::audio_resample::PcmToStereo::default();
        let mut drops = DroppedFrames::default();
        let mut spans = Vec::new();
        let old = Instant::now();
        let key = old + Duration::from_millis(5);
        let arrival = key + Duration::from_millis(15);
        for (value, read) in [(-100i16, old), (300, key)] {
            let before = pcm.len() / 2;
            converter.push_timed(&value.to_le_bytes().repeat(2), 16_000, 1, 48_000, &mut pcm, arrival, read, &mut spans);
            fifo.observe_timed_push(before, &spans, pcm.len() / 2 - before, 0,
                arrival, Some(read), None, None, &mut drops);
        }
        fifo.observe_timed_push(pcm.len() / 2, &input_span(1, arrival), 1, 0,
            arrival, Some(arrival), Some(1), None, &mut drops);
        pcm.extend([-500, -500]);
        assert!(fifo.contains_music_since(key));
        assert!(fifo.ends_before(key));
        assert_eq!(fifo.retain_since(&mut pcm, key), 4);
        assert_eq!(pcm, [300; 8]);
        assert!(fifo.contains_music_since(key));
        assert!(!fifo.ends_before(key));
        // A final half frame from an older read must retire the converter's
        // remainder without sacrificing the already converted new music.
        fifo.observe_timed_push(4, &[], 0, 0, arrival, Some(old), None, None, &mut drops);
        assert!(fifo.ends_before(key));
        assert_eq!(fifo.retain_since(&mut pcm, key), 4);
        assert_eq!(pcm, [300; 8]);
        assert!(!fifo.ends_before(key));
    }

    #[test]
    fn empty_or_stale_fifo_keeps_submitted_music_and_a_fresh_fragment() {
        let mut drops = DroppedFrames::default();
        let old = Instant::now();
        let key = old + Duration::from_millis(10);
        for stale in [false, true] {
            let mut trace = MediaQueueTrace::default();
            trace.observe_push(0, 1, 0, key, None, &mut drops);
            trace.take_splice_gains(&mut [0.0], 48_000);
            let mut pcm = VecDeque::new();
            if stale {
                trace.observe_push(0, 1, 0, old, None, &mut drops);
                pcm.extend([1, 1]);
            }
            trace.observe_timed_push(pcm.len() / 2, &[], 0, 0, key, Some(key), None, None, &mut drops);
            assert_eq!(trace.retain_since(&mut pcm, key), 0);
            assert!(trace.mixed_music_since(key));
            assert!(trace.partial_music_input.is_some());
            trace.retain_since(&mut pcm, key + Duration::from_millis(1));
            assert!(trace.partial_music_input.is_none());
        }
    }

    #[test]
    fn same_socket_pause_only_retires_music_between_gateway_prompts() {
        let mut trace = MediaQueueTrace::default();
        let mut pcm = VecDeque::new();
        let mut drops = DroppedFrames::default();
        let at = Instant::now();
        for (sample, music) in [(11, true), (700, false), (22, true), (800, false)] {
            trace.observe_timed_push(pcm.len() / 2, &input_span(1, at), 1, 0,
                at, music.then_some(at), None, None, &mut drops);
            pcm.extend([sample, -sample]);
        }
        trace.pause_music(&mut pcm);
        assert_eq!(pcm, [700, -700, 800, -800]);
        assert!(trace.has_prompt());
        trace.take_splice_gains(&mut [0.0; 2], 48_000);
        assert!(!trace.has_prompt());
        assert!(!trace.mixed_music_since(at));
    }

    #[test]
    fn only_audible_gateway_prompt_samples_in_the_consumed_range_count() {
        let mut drops = DroppedFrames::default();
        let mut trace = MediaQueueTrace::default();
        let at = Instant::now();
        trace.observe_push(0, 1, 0, at, None, &mut drops);
        trace.observe_timed_push(1, &input_span(2, at), 2, 0, at, None, None, None, &mut drops);
        let mut pcm = VecDeque::from([100, 100, 0, 0, 0, 500]);
        let mut spans = Vec::new();
        assert!(!trace.take_mix_gains(&mut [0.0; 2], 48_000, Some((&pcm, &mut spans))));
        assert!(spans.is_empty());
        pcm.drain(..4);
        assert!(trace.take_mix_gains(&mut [0.0], 48_000, Some((&pcm, &mut spans))));
        assert_eq!(spans, vec![0..1]);
        assert!(!trace.has_prompt());
    }

    #[test]
    fn only_consumed_music_advances_the_track_cut_position() {
        let mut trace = MediaQueueTrace::default();
        let mut drops = DroppedFrames::default();
        let key = Instant::now();
        let old = key - Duration::from_millis(10);
        let fresh = key + Duration::from_millis(5);
        let mut gain = [0.0];
        for (read, oldest, capture, mixed) in [
            (Some(old), fresh, None, false),
            (Some(fresh), old, None, false),
            (Some(fresh), fresh, Some(1), false),
            (Some(fresh), fresh, None, true),
            (None, fresh, None, true),
        ] {
            trace.observe_timed_push(0, &input_span(1, oldest), 1, 0, fresh, read, capture, None, &mut drops);
            trace.take_splice_gains(&mut gain, 48_000);
            assert_eq!(trace.mixed_music_since(key), mixed);
        }
        trace.take_splice_gains(&mut gain, 48_000); // an empty RTP tick
        assert!(trace.mixed_music_since(key));
        trace.clear();
        assert!(!trace.mixed_music_since(key));
    }

    #[test]
    fn prompt_protection_ends_on_expiry_overflow_and_clear() {
        let mut trace = MediaQueueTrace::default();
        let mut drops = DroppedFrames::default();
        let now = Instant::now();
        for i in 0..3 {
            trace.observe_timed_push(0, &input_span(4, now), 4, 0, now, None, None, None, &mut drops);
            assert!(trace.has_prompt());
            assert!(!trace.contains_music_since(now));
            match i {
                0 => {
                    let mut prompt = VecDeque::from([500; 8]);
                    assert_eq!(trace.expire_startup_media(&mut prompt, now + REALTIME_MEDIA_INGRESS_MAX_AGE), 4);
                }
                1 => { trace.discard_front(4, None); }
                _ => trace.clear(),
            }
            assert!(!trace.has_prompt());
        }
    }

    #[test]
    fn no_metadata_never_mutes_future_music_and_normal_gaps_keep_the_short_fade() {
        let mut fifo = MediaQueueTrace::default();
        let mut drops = DroppedFrames::default();
        let now = Instant::now();
        let mut pcm = VecDeque::from(vec![1000; 351 * 2]);
        fifo.observe_push(0, 351, 0, now, None, &mut drops);
        assert_eq!(fifo.fade_track_tail(&mut pcm, now, 48_000), 0);
        assert!(pcm.iter().all(|s| *s == 1000));
        let mut gains = [0.0; 351];
        fifo.take_splice_gains(&mut gains, 48_000);
        assert_eq!(gains, [1.0; 351]);
        fifo.begin_track(&mut pcm, now);
        fifo.clear(); // Pause/transport replacement cancels the pending track fade.
        fifo.note_splice();
        fifo.observe_push(0, 351, 0, now, None, &mut drops);
        fifo.take_splice_gains(&mut gains, 48_000);
        assert_eq!((gains[0], gains[120], gains[240]), (0.0, 0.5, 1.0));
    }

    #[test]
    fn retiring_a_source_clears_only_the_loss_without_queued_pcm() {
        let mut fifo = MediaQueueTrace::default();
        let mut drops = DroppedFrames::default();
        let now = Instant::now();
        fifo.observe_push(0, 20, 0, now, None, &mut drops);
        fifo.note_splice();
        fifo.observe_push(20, 240, 0, now, None, &mut drops);
        fifo.note_splice();
        fifo.retire_unqueued_splice();
        fifo.observe_push(260, 5, 0, now, None, &mut drops);
        let mut gains = [0.0; 265];
        fifo.take_splice_gains(&mut gains, 48_000);
        assert_eq!(gains[..20], [1.0; 20]);
        assert_eq!(gains[20], 0.0);
        assert_eq!(gains[140], 0.5);
        assert_eq!(gains[260..], [1.0; 5]);
    }

    #[test]
    fn expired_ingress_counts_fragments_without_crossing_source_grant_format_or_stream() {
        let mut trace = PacingTrace::new();
        trace.note_expired_ingress(1, Some(1), (48_000, 2), 2);
        assert_eq!(trace.dropped.expired_media_ingress, 0);
        trace.note_expired_ingress(1, Some(1), (48_000, 2), 2);
        assert_eq!(trace.dropped.expired_media_ingress, 1);
        trace.note_expired_ingress(1, Some(1), (48_000, 2), 2);
        trace.note_expired_ingress(2, Some(1), (48_000, 2), 2);
        trace.note_expired_ingress(2, Some(2), (48_000, 2), 2);
        trace.note_expired_ingress(2, Some(2), (44_100, 2), 2);
        assert_eq!(trace.dropped.expired_media_ingress, 1);
        trace.select_stream(Some(11), Some(20));
        trace.note_expired_ingress(2, Some(2), (44_100, 2), 2);
        assert_eq!(trace.dropped.expired_media_ingress, 0);
    }

    #[test]
    fn setup_expiry_fades_the_surviving_audio_only_after_each_stale_span() {
        let mut fifo = MediaQueueTrace::default();
        let mut drops = DroppedFrames::default();
        let mut queue = VecDeque::new();
        let now = Instant::now();
        let stale = now - Duration::from_millis(180);
        for (sample, time) in [(1, now), (-1, stale), (2, now), (-1, stale)] {
            let before = queue.len() / 2;
            queue.extend([sample; 16]);
            fifo.observe_push(before, 8, 0, time, None, &mut drops);
        }
        assert_eq!(fifo.expire_startup_media(&mut queue, now), 16);
        let mut gains = [0.0; 16];
        fifo.take_splice_gains(&mut gains, 48_000);
        assert_eq!(gains[..8], [1.0; 8]);
        assert_eq!(gains[8], 0.0);
        assert!(gains[9] > 0.0);

        fifo.observe_push(0, 16, 0, now, None, &mut drops);
        fifo.take_splice_gains(&mut gains, 48_000);
        assert_eq!(gains[0], 0.0);
        assert!(gains[1] > 0.0);
    }

    #[test]
    fn nav_media_pcm_ignores_old_queue_head_capture_and_resampler_boundary() {
        let mut fifo = MediaQueueTrace::default();
        let mut drops = DroppedFrames::default();
        let now = Instant::now();
        let cutoff = crate::timing::monotonic_nanos().saturating_add(1_000_000_000);
        let fresh = now + Duration::from_secs(2);
        fifo.observe_timed_push(0, &input_span(32, fresh), 32, 0, fresh, Some(fresh), Some(cutoff - 1), None, &mut drops);
        fifo.observe_timed_push(32, &input_span(32, fresh), 32, 0, fresh, Some(fresh), Some(cutoff + 10), None, &mut drops);
        fifo.observe_timed_push(64, &input_span(32, fresh), 32, 0, fresh, Some(fresh), Some(cutoff + 20), None, &mut drops);
        assert!(!fifo.diagnostic_pcm_since(96, 32, cutoff));
        assert!(!fifo.diagnostic_pcm_since(64, 32, cutoff));
        assert!(fifo.diagnostic_pcm_since(32, 32, cutoff));
        assert_eq!(fifo.frames, 96);
    }

    #[test]
    fn queue_head_capture_advances_when_playback_or_recovery_removes_samples() {
        let mut fifo = MediaQueueTrace::default();
        let mut drops = DroppedFrames::default();
        let arrival = Instant::now();
        fifo.observe_timed_push(0, &input_span(96, arrival), 96, 0, arrival, Some(arrival), Some(9_000_000), None, &mut drops);
        assert_eq!(fifo.head_clock(48, 48_000).unwrap().1, Some(10_000_000));
        fifo.observe_timed_push(48, &input_span(48, arrival), 48, 48, arrival, Some(arrival), None, None, &mut drops);
        assert_eq!(fifo.head_clock(48, 48_000).unwrap().1, None);
        assert_eq!(drops.media, 48);
    }

    #[test]
    fn a_split_read_can_be_fresh_for_setup_but_stale_for_the_next_song() {
        let mut converter = crate::audio_resample::PcmToStereo::default();
        let mut queue = VecDeque::new();
        let mut spans = Vec::new();
        let mut fifo = MediaQueueTrace::default();
        let mut drops = DroppedFrames::default();
        let read = Instant::now();
        let setup = read + REALTIME_MEDIA_INGRESS_MAX_AGE;
        let command = read + Duration::from_millis(1);
        converter.push_timed(&123i16.to_le_bytes(), 48_000, 2, 48_000, &mut queue, setup, read, &mut spans);
        let rest: Vec<u8> = [456i16, 700, -700].into_iter().flat_map(i16::to_le_bytes).collect();
        converter.push_timed(&rest, 48_000, 2, 48_000, &mut queue, setup, setup, &mut spans);
        assert_eq!(expire_appended_media(&mut queue, 0, &mut spans, setup), 0);
        fifo.observe_timed_push(0, &spans, 2, 0, setup, Some(setup), None, Some(setup), &mut drops);
        assert_eq!(fifo.expire_startup_media(&mut queue, setup), 0);
        assert_eq!(queue, [123, 456, 700, -700]);
        assert_eq!(fifo.begin_track(&mut queue, command), 1);
        assert_eq!(queue, [700, -700]);
    }

    #[test]
    fn setup_expiry_keeps_fresh_resampling_tail_and_removes_stale_interpolation() {
        let mut fifo = MediaQueueTrace::default();
        let mut queue = VecDeque::new();
        let mut converter = crate::audio_resample::PcmToStereo::default();
        let mut drops = DroppedFrames::default();
        let mut spans = Vec::new();
        let now = Instant::now();
        let stale = now - Duration::from_millis(180);
        for (sample, arrival) in [(-100i16, stale), (300, now)] {
            let before = queue.len() / 2;
            converter.push_timed(&sample.to_le_bytes().repeat(2), 16_000, 1, 48_000, &mut queue, arrival, arrival, &mut spans);
            fifo.observe_timed_push(before, &spans, queue.len() / 2 - before, 0, arrival, Some(arrival), None, None, &mut drops);
        }
        // Four source frames expanded to ten outputs. Two at the fresh batch's start
        // depend on the prior endpoint, and four came entirely from the stale batch.
        assert_eq!(fifo.expire_startup_media(&mut queue, now), 6);
        assert_eq!(queue, [300; 8]);
        assert_eq!(fifo.batches.front().unwrap().arrival, now);
        converter.push(&900i16.to_le_bytes(), 16_000, 1, 48_000, &mut queue);
        assert_eq!(queue.drain(8..).collect::<Vec<_>>(), [500, 500, 700, 700, 900, 900]);
    }

    #[test]
    fn setup_prunes_interpolation_from_an_input_that_produced_no_output() {
        let mut fifo = MediaQueueTrace::default();
        let mut queue = VecDeque::new();
        let mut converter = crate::audio_resample::PcmToStereo::default();
        let mut drops = DroppedFrames::default();
        let mut spans = Vec::new();
        let now = Instant::now();
        let stale = now - Duration::from_millis(180);
        for (sample, arrival) in [(100i16, now), (-1000, stale), (200, now)] {
            let before = queue.len() / 2;
            converter.push_timed(&sample.to_le_bytes(), 88_200, 1, 48_000, &mut queue, arrival, arrival, &mut spans);
            fifo.observe_timed_push(before, &spans, queue.len() / 2 - before, 0, arrival, Some(arrival), None, None, &mut drops);
        }
        assert_eq!(queue, [100, 100, 5, 5]);
        assert_eq!(fifo.expire_startup_media(&mut queue, now), 1);
        assert_eq!(queue, [100, 100]);
    }

    #[test]
    fn setup_prunes_a_stale_partial_frame_completed_by_fresh_input() {
        let mut queue = VecDeque::new();
        let mut converter = crate::audio_resample::PcmToStereo::default();
        let mut spans = Vec::new();
        let now = Instant::now();
        let stale = now - Duration::from_millis(180);
        converter.push_timed(&11i16.to_le_bytes(), 48_000, 2, 48_000, &mut queue, stale, stale, &mut spans);
        assert!(queue.is_empty());
        let fresh: Vec<_> = [12i16, 700, -1300].into_iter().flat_map(i16::to_le_bytes).collect();
        converter.push_timed(&fresh, 48_000, 2, 48_000, &mut queue, now, now, &mut spans);
        assert_eq!(expire_appended_media(&mut queue, 0, &mut spans, now), 1);
        assert_eq!(queue, [700, -1300]);
    }

    #[test]
    fn startup_silence_is_counted_separately_and_resets_on_stream_replacement() {
        let mut trace = PacingTrace::new();
        trace.select_stream(Some(7), Some(8));
        trace.observe_tick(352, 352, Duration::from_millis(11), None);
        let startup = trace.sample("periodic", 20_000);
        assert!(startup.contains("reason=periodic recoveries=0 skipped_source_frames=0 "));
        assert!(startup.contains("startup_silence_recoveries=1 startup_silence_skipped_frames=352 startup_max_late_us=11000"));
        assert!(startup.contains(" max_late_us=0 "));

        trace.note_media_queued();
        trace.observe_tick(352, 0, Duration::from_millis(8), None);
        trace.observe_tick(704, 704, Duration::from_millis(18), None);
        let retired = trace.select_stream(Some(7), Some(9)).unwrap();
        assert!(retired.contains("reason=retired recoveries=2 skipped_source_frames=704 "));
        assert!(retired.contains("startup_silence_recoveries=1 startup_silence_skipped_frames=352"));
        assert!(retired.contains(" max_late_us=18000 "));

        trace.observe_tick(352, 352, Duration::from_millis(9), None);
        let replacement = trace.sample("periodic", 40_000);
        assert!(replacement.contains("reason=periodic recoveries=0 skipped_source_frames=0 "));
        assert!(replacement.contains("startup_silence_recoveries=1 startup_silence_skipped_frames=352 startup_max_late_us=9000"));
    }

    #[test]
    fn aac_rate_log_does_not_consume_the_pacing_total_or_repeat_a_retired_stream() {
        let mut trace = PacingTrace::new();
        trace.select_stream(Some(5), Some(7));
        trace.aac_input_overflow += 8 * 352;
        assert_eq!(trace.take_aac_overflow_delta(), 2816);
        assert_eq!(trace.take_aac_overflow_delta(), 0);
        trace.aac_input_overflow += 352;
        assert!(trace.sample("periodic", 5_000).contains("aac_queue_dropped_frames=3168 "));
        assert_eq!(trace.take_aac_overflow_delta(), 352);
        trace.aac_input_overflow += 352;
        trace.select_stream(Some(5), Some(8));
        assert_eq!(trace.take_aac_overflow_delta(), 0);
        trace.aac_input_overflow += 352;
        assert_eq!(trace.take_aac_overflow_delta(), 352);
    }

    #[test]
    fn mixed_auxiliary_slots_have_separate_diagnostics_even_after_media_started() {
        let mut trace = PacingTrace::new();
        trace.select_stream(Some(7), Some(8));
        trace.observe_tick(352, 352, Duration::from_millis(10), Some(Kind::Navigation));
        trace.observe_tick(352, 352, Duration::from_millis(12), Some(Kind::Speech));
        trace.note_media_queued();
        trace.observe_tick(704, 704, Duration::from_millis(19), Some(Kind::Navigation));
        trace.dropped.tts_overflow = 8;
        trace.dropped.voice_overflow = 6;
        trace.dropped.expired_media_ingress = 480;
        trace.expired_aac = 1024;
        trace.aac_input_overflow = 352;
        let line = trace.sample("periodic", 20_000);
        assert!(line.contains("reason=periodic recoveries=0 skipped_source_frames=0 "));
        assert!(line.contains("startup_silence_recoveries=0 startup_silence_skipped_frames=0 "));
        assert!(line.contains("nav_only_recoveries=2 nav_only_skipped_frames=1056 nav_only_max_late_us=19000 "));
        assert!(line.contains("speech_without_media_recoveries=1 speech_without_media_skipped_frames=352 "));
        assert!(line.contains("tts_overflow_frames=8 voice_overflow_frames=6 "));
        assert!(line.contains("tts_overflow_frames_delta=8 voice_overflow_frames_delta=6 "));
        assert!(line.contains("expired_aac_frames=1024 aac_queue_dropped_frames=352 "));
        assert!(line.contains("expired_media_ingress_frames=480 expired_media_ingress_frames_delta=480 "));
        let retired = trace.select_stream(Some(7), Some(9)).unwrap();
        assert!(retired.contains("tts_overflow_frames_delta=0 voice_overflow_frames_delta=0 "));
        assert!(retired.contains("expired_media_ingress_frames=480 expired_media_ingress_frames_delta=0 "));
        let replacement = trace.sample("periodic", 40_000);
        assert!(replacement.contains("nav_only_recoveries=0 nav_only_skipped_frames=0 "));
        assert!(replacement.contains("speech_without_media_recoveries=0 speech_without_media_skipped_frames=0 "));
        assert!(replacement.contains("tts_overflow_frames=0 voice_overflow_frames=0 "));
        assert!(replacement.contains("expired_aac_frames=0 aac_queue_dropped_frames=0 "));
        assert!(replacement.contains("expired_media_ingress_frames=0 expired_media_ingress_frames_delta=0 "));
    }

    #[test]
    fn catch_up_keeps_the_original_slots_and_the_current_block() {
        let rate = 48_000;
        let slot = period(rate);
        let spf = crate::audio_out::SAMPLES_PER_PACKET;
        let now = Instant::now();
        let stalled = |late, queued, fresh| plan_recovery(now - late, now, rate, queued, fresh);
        let plan = stalled(slot * 5, 6 * spf, 0);
        assert_eq!((plan.recovered, plan.skipped, plan.discard), (5 * spf, 0, 0));
        assert_eq!(plan.first_due, now - slot * 5);
        let plan = stalled(slot * 3, 2 * spf, 0);
        assert_eq!((plan.recovered, plan.skipped, plan.discard), (spf, 2 * spf as u64, 0));
        assert_eq!(plan.first_due, now - slot);
        let plan = stalled(slot * 3, spf / 2, 0);
        assert_eq!((plan.recovered, plan.skipped, plan.discard), (0, 3 * spf as u64, 0));

        let plan = stalled(RECOVERY_DEADLINE, 9 * spf, 0);
        assert_eq!((plan.recovered, plan.skipped, plan.discard), (7 * spf, spf as u64, spf));
        assert!(plan.first_due + RECOVERY_DEADLINE > now);
        let plan = stalled(slot * 16, 6 * spf, 0);
        assert_eq!((plan.recovered, plan.skipped, plan.discard), (0, 16 * spf as u64, 6 * spf));
        let plan = stalled(slot * 16, 6 * spf, 2 * spf);
        assert_eq!((plan.recovered, plan.skipped, plan.discard), (spf, 15 * spf as u64, 4 * spf));
        let plan = stalled(slot * 16, 16 * spf + 100, 1);
        assert_eq!((plan.recovered, plan.skipped, plan.discard), (0, 16 * spf as u64, 16 * spf + 99));
    }

    #[test]
    fn stage_peaks_keep_their_original_timestamp_and_reset_per_window() {
        let mut trace = PacingTrace::new();
        trace.costs.aac.observe(StageSpan::from_end(10_000, 3_000, 42));
        trace.costs.aac.observe(StageSpan::from_end(20_000, 1_000, 43));
        trace.costs.wake.observe(StageSpan::from_end(30_000, 8_000, 44));
        let first = trace.sample("periodic", 40_000);
        assert!(first.contains("aac=7000,10000,42"));
        assert!(first.contains("wake=22000,30000,44"));
        let next = trace.sample("periodic", 50_000);
        assert!(next.contains("aac=NA") && next.contains("wake=NA"));
    }

    #[test]
    fn tail_cpu_uses_only_the_same_pump_clock_and_preserves_a_valid_negative_nice() {
        let start = PumpClock { tid: 41, cpu_ns: Some(10_000_000) };
        let end = PumpClock { tid: 41, cpu_ns: Some(10_042_999) };
        let mut costs = WindowCosts::default();
        costs.aac.observe(StageSpan::from_end(20_000, 2_000, 42)); // Dedicated worker.
        let mut text = String::new();
        start.append_tail(&mut text, end, &costs, || Some(-1));
        assert_eq!(text, " pumpTid=41 pumpNice=-1 pumpCpuUs=42");
        for cpu_ns in [None, Some(9_999_999)] {
            text.clear();
            start.append_tail(&mut text, PumpClock { cpu_ns, ..end }, &costs, || None);
            assert_eq!(text, " pumpTid=41 pumpNice=NA pumpCpuUs=NA");
        }
        text.clear();
        start.append_tail(&mut text, PumpClock { tid: 43, ..end }, &costs, || panic!("wrong pump"));
        assert_eq!(text, " pumpTid=NA pumpNice=NA pumpCpuUs=NA");
        text.clear();
        costs.wake.observe(StageSpan::from_end(40_000, 4_000, 43));
        start.append_tail(&mut text, end, &costs, || panic!("stale wake peak"));
        assert_eq!(text, " pumpTid=NA pumpNice=NA pumpCpuUs=NA");
    }

    #[test]
    fn tail_keeps_an_isolated_stall_once_without_repeating_the_periodic_window() {
        for wake in [true, false] {
            let mut trace = PacingTrace::new();
            let peak = if wake { &mut trace.costs.wake } else { &mut trace.costs.udp };
            peak.observe(StageSpan::from_end(200_000_000, 99_999_999, 41));
            assert!(trace.final_sample(210_000_000).is_none());
            let peak = if wake { &mut trace.costs.wake } else { &mut trace.costs.udp };
            peak.observe(StageSpan::from_end(310_000_000, 100_000_000, 41));
            let line = trace.final_sample(320_000_000).unwrap();
            assert!(line.contains("reason=retired"));
            assert!(line.contains(if wake { " wake=210000000,310000000,41" } else { " udp=210000000,310000000,41" }));
            assert!(line.contains(" pumpTid=") && line.contains(" pumpNice=") && line.contains(" pumpCpuUs="));
            assert!(trace.final_sample(330_000_000).is_none());
            trace.costs.send_us = 2_247_506;
            let periodic = trace.sample("periodic", 3_000_000_000);
            assert!(periodic.contains(" pumpTid=") && periodic.contains(" pumpCpuUs="));
            assert!(trace.final_sample(3_000_000_001).is_none());
            assert!(!trace.sample("periodic", 8_000_000_000).contains(" pumpTid="));
        }
    }

    #[test]
    fn stall_at_periodic_boundary_survives_immediate_retirement_once() {
        let mut trace = PacingTrace::new();
        trace.select_stream(Some(3), Some(8));
        let now = crate::timing::monotonic_nanos();
        trace.costs.wake.observe(StageSpan::from_end(now, 2_241_000_000, thread_id()));
        trace.last_report -= Duration::from_secs(5);
        let periodic = trace.periodic().unwrap();
        assert!(periodic.contains(" pumpCpuUs=") && !periodic.contains(" wake=NA"));
        let tail = trace.select_stream(Some(3), None).unwrap();
        assert!(tail.contains(" wake=NA") && tail.contains("reason=retired"));
    }

    #[test]
    fn pump_baseline_restarts_on_silent_stream_selection_periodic_report_and_replacement() {
        let mut trace = PacingTrace::new();
        trace.pump_start.tid = -1;
        assert!(trace.select_stream(Some(1), Some(2)).is_none());
        assert_eq!(trace.pump_start.tid, thread_id());
        trace.pump_start.tid = -1;
        trace.sample("periodic", 100);
        assert_eq!(trace.pump_start.tid, thread_id());
        trace.pump_start.tid = -1;
        let tail = trace.select_stream(Some(1), Some(3)).unwrap();
        assert!(tail.contains("streamConnectionID=2 ") && tail.ends_with(" pumpTid=NA pumpNice=NA pumpCpuUs=NA"));
        assert_eq!(trace.pump_start.tid, thread_id());
        assert!(trace.select_stream(Some(1), Some(3)).is_none());
    }

    #[test]
    fn stage_costs_reset_after_each_report() {
        let mut trace = PacingTrace::new();
        trace.costs = WindowCosts { sync_us: 15, send_us: 120, ..Default::default() };
        trace.costs.observe_mix(StageSpan::from_end(40_000, 37_000, 1), Some(4_000));
        trace.costs.observe_mix(StageSpan::from_end(60_000, 18_000, 1), Some(16_000));
        let first = trace.sample("periodic", 1);
        assert!(first.contains("peakMixCpuUs=4"));
        assert!(first.contains("window_max_sync_us=15 window_max_mix_us=37 window_max_send_us=120"));
        let next = trace.sample("periodic", 2);
        assert!(next.contains("window_max_sync_us=0 window_max_mix_us=0 window_max_send_us=0"));
        assert!(next.contains("peakMixCpuUs=NA"));
    }

    #[test]
    fn resampled_44100_to_48000_boundary_frame_counts_only_in_post_setup_tail() {
        let mut converter = crate::audio_resample::PcmToStereo::default();
        let mut queue = VecDeque::new();
        let mut fifo = MediaQueueTrace::default();
        let mut trace = PacingTrace::new();
        trace.select_stream(Some(7), Some(88));
        let setup = Instant::now();
        let mut push = |frames: usize, sample: i16, arrival, dropped: &mut DroppedFrames| {
            let before = queue.len();
            converter.push(&sample.to_le_bytes().repeat(frames * 2), 44_100, 2, 48_000, &mut queue);
            let appended = (queue.len() - before) / 2;
            let first_sample = queue[before];
            let overflow = (queue.len() / 2).saturating_sub(24_000); // 500 ms at 48 kHz
            queue.drain(..overflow * 2);
            fifo.observe_push(before / 2, appended, overflow, arrival, Some(setup), dropped);
            (appended, overflow, first_sample)
        };
        let before = setup - Duration::from_millis(1);
        let after = setup + Duration::from_millis(1);
        assert_eq!(push(14_702, 0, before, &mut trace.dropped), (16_002, 0, 0));
        // The first post-SETUP frame interpolates between 0 and 10,000.
        assert_eq!(push(14_699, 10_000, after, &mut trace.dropped), (15_999, 8_001, 8_375));
        trace.last_report -= Duration::from_secs(5);
        let periodic = trace.periodic().unwrap();

        // Evict the remaining half of the old batch and exactly the interpolated frame.
        assert_eq!(push(7_352, 10_000, after, &mut trace.dropped), (8_002, 8_002, 10_000));
        let retired = trace.select_stream(Some(7), None).unwrap();
        let field = |line: &str, name: &str| -> u64 {
            line.split_whitespace().filter_map(|word| word.split_once('='))
                .find(|(key, _)| *key == name).unwrap().1.parse().unwrap()
        };
        for (line, pre, post) in [(&periodic, 8_001, 0), (&retired, 8_001, 1)] {
            assert_eq!(field(line, "media_pre_setup_delta"), pre);
            assert_eq!(field(line, "media_post_setup_delta"), post);
            assert_eq!(field(line, "media_setup_unknown_delta"), 0);
            assert_eq!(field(line, "dropped_media_frames_delta"), pre + post);
        }
        let total = field(&retired, "dropped_media_frames");
        assert_eq!(total, 16_003);
        assert_eq!(field(&periodic, "dropped_media_frames_delta")
            + field(&retired, "dropped_media_frames_delta"), total);
    }

    #[test]
    fn rebuilt_main_stream_classifies_evicted_fifo_head_across_setup_and_periodic_boundary() {
        let mut trace = PacingTrace::new();
        let mut fifo = MediaQueueTrace::default();
        let setup = Instant::now();
        let before = setup - Duration::from_millis(12);
        let after = setup + Duration::from_millis(1);
        trace.select_stream(Some(12), Some(41));
        fifo.observe_push(0, 8, 0, before, Some(before), &mut trace.dropped);
        trace.select_stream(Some(12), None);
        // Install clears the old queue. During the gap a separate overflow has no stream.
        fifo.observe_push(0, 5, 3, before, None, &mut trace.dropped);
        let gap = trace.select_stream(Some(12), Some(42)).unwrap();
        assert!(gap.contains("media_setup_unknown_delta=3"));

        // A delayed packet contributes eight frames; two play before the next arrival.
        fifo.observe_push(0, 8, 0, before, Some(setup), &mut trace.dropped);
        fifo.observe_push(6, 5, 7, setup, Some(setup), &mut trace.dropped);
        trace.last_report -= Duration::from_secs(5);
        let line = trace.periodic().unwrap();
        assert!(line.contains("dropped_media_frames_delta=7 "));
        assert!(line.contains("media_pre_setup_delta=6 media_post_setup_delta=1 media_setup_unknown_delta=0"));

        // Arrival order can differ from timestamps. A late old packet first evicts
        // two of the four post-SETUP frames, then the next overflow crosses both batches.
        fifo.observe_push(4, 4, 2, before, Some(setup), &mut trace.dropped);
        fifo.observe_push(6, 5, 5, after, Some(setup), &mut trace.dropped);
        let tail = trace.select_stream(Some(12), None).unwrap();
        assert!(tail.contains("RTSP#12 streamConnectionID=42 "));
        assert!(tail.contains("media_pre_setup_delta=3 media_post_setup_delta=4 media_setup_unknown_delta=0"));
    }

    #[test]
    fn queued_pcm_before_first_install_keeps_its_arrival_across_free_running_mixer_ticks() {
        let mut fifo = MediaQueueTrace::default();
        let mut trace = PacingTrace::new();
        let setup = Instant::now();
        fifo.observe_push(0, 8, 0, setup - Duration::from_millis(1), None, &mut trace.dropped);
        trace.select_stream(Some(1), Some(18));
        // The initial ready sender retains the same-rate queue. Three frames already played.
        fifo.observe_push(5, 4, 6, setup, Some(setup), &mut trace.dropped);
        let tail = trace.select_stream(Some(1), None).unwrap();
        assert!(tail.contains("media_pre_setup_delta=5 media_post_setup_delta=1 media_setup_unknown_delta=0"));
    }

    #[test]
    fn main_stream_rebuild_splits_even_a_partial_pacing_window() {
        let mut trace = PacingTrace::new();
        let rtsp = Some(12);
        let first = Some(41);
        let rebuilt = Some(42);
        trace.dropped.media = 700;
        assert!(trace.select_stream(rtsp, first).unwrap().contains("RTSP#unknown streamConnectionID=unknown"));
        trace.dropped = DroppedFrames { media: 100, tts_overflow: 20, voice_overflow: 3, ..DroppedFrames::default() };
        trace.last_report -= Duration::from_secs(5);
        let first_window = trace.periodic().unwrap();
        assert!(first_window.contains("dropped_media_frames_delta=100 "));
        assert!(trace.select_stream(rtsp, first).is_none());
        trace.dropped.media += 7;
        let tail = trace.select_stream(rtsp, rebuilt).unwrap();
        assert!(tail.contains("RTSP#12 streamConnectionID=41 monoNs=") && tail.contains("reason=retired"));
        assert!(tail.contains("dropped_media_frames=107 ") && tail.contains("dropped_media_frames_delta=7 "));
        assert!(tail.contains("tts_overflow_frames_delta=0 voice_overflow_frames_delta=0"));
        trace.dropped.media += 11;
        let next = trace.select_stream(rtsp, None).unwrap();
        assert!(next.contains("RTSP#12 streamConnectionID=42 monoNs="));
        assert!(next.contains("dropped_media_frames=11 ") && next.contains("dropped_media_frames_delta=11 "));
        assert!(next.contains("tts_overflow_frames=0 voice_overflow_frames=0"));
        trace.dropped.media = 1;
        let gap = trace.select_stream(rtsp, first).unwrap();
        assert!(gap.contains("RTSP#12 streamConnectionID=unknown ") && gap.contains("dropped_media_frames_delta=1 "));
    }

    #[tokio::test]
    async fn same_address_reinvite_keeps_a_late_pacing_tail_with_its_rtsp_connection() {
        use tokio::net::{TcpListener, TcpStream};
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let mut connections = Vec::new();
        let mut peers = Vec::new();
        for _ in 0..2 {
            let client = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            peers.push(listener.accept().await.unwrap().0);
            let (r, w) = client.into_split();
            connections.push(crate::rtsp::RtspChannel::spawn(r, w, None).0);
        }
        let old_id = connections[0].trace_id();
        let new_id = connections[1].trace_id();
        assert_ne!(old_id, new_id);
        let mut old = PacingTrace::new();
        let mut new = PacingTrace::new();
        // Even if the stream ID is reused, the old pump can finish after the new one starts.
        old.select_stream(Some(old_id), Some(42));
        let old_setup = Instant::now();
        let arrival = old_setup + Duration::from_millis(1);
        let new_setup = arrival + Duration::from_millis(1);
        let mut old_fifo = MediaQueueTrace::default();
        old_fifo.observe_push(0, 10, 0, arrival, Some(old_setup), &mut old.dropped);
        new.select_stream(Some(new_id), Some(42));
        let mut new_fifo = MediaQueueTrace::default();
        new_fifo.observe_push(0, 5, 2, arrival, Some(new_setup), &mut new.dropped);
        old_fifo.observe_push(10, 9, 9, arrival, Some(old_setup), &mut old.dropped);
        let late = old.select_stream(Some(old_id), None).unwrap();
        assert!(late.contains(&format!("RTSP#{old_id} streamConnectionID=42 monoNs=")));
        assert!(late.contains("dropped_media_frames_delta=9 "));
        assert!(late.contains("media_pre_setup_delta=0 media_post_setup_delta=9 media_setup_unknown_delta=0"));
        let fresh = new.select_stream(Some(new_id), None).unwrap();
        assert!(fresh.contains(&format!("RTSP#{new_id} streamConnectionID=42 monoNs=")));
        assert!(fresh.contains("dropped_media_frames_delta=2 "));
        assert!(fresh.contains("media_pre_setup_delta=2 media_post_setup_delta=0 media_setup_unknown_delta=0"));
    }

    #[tokio::test(start_paused = true)]
    async fn a_stalled_audio_worker_does_not_replay_elapsed_packets_in_a_burst() {
        let mut tick = interval(48000);
        tick.tick().await;
        tokio::time::advance(Duration::from_millis(100)).await;
        tick.tick().await;
        assert!(tokio::time::timeout(Duration::from_millis(1), tick.tick()).await.is_err(),
            "missed audio must advance the RTP clock, not replay immediately");
    }

    #[test]
    fn elapsed_source_frames_ignore_small_jitter_and_count_only_whole_periods() {
        let now=tokio::time::Instant::now();
        assert_eq!(missed_source_frames(now,now+Duration::from_millis(5),48000),0);
        assert_eq!(missed_source_frames(now,now+Duration::from_millis(100),48000),4576);
        assert_eq!(missed_source_frames(now,now+period(44100)*3,44100),1056);
    }

    #[test]
    fn buffered_recovery_catches_up_queued_media_without_discarding_or_skipping() {
        let rate = 48_000;
        let spf = crate::audio_out::SAMPLES_PER_PACKET;
        let slot = period(rate);
        let now = Instant::now();

        // 3 missed slots with plenty of queued media -> full catch-up, zero skip/discard.
        let plan = plan_buffered_recovery(now - slot * 3 - Duration::from_millis(1), now, rate, spf * 10);
        assert_eq!(plan.recovered, spf * 3);
        assert_eq!(plan.skipped, 0);
        assert_eq!(plan.discard, 0);

        // Long stall (> MAX_RECOVERY_BLOCKS) -> bounded to MAX_RECOVERY_BLOCKS, never discards queued PCM.
        let long = plan_buffered_recovery(now - slot * 12, now, rate, spf * 20);
        assert_eq!(long.recovered, spf * MAX_RECOVERY_BLOCKS);
        assert_eq!(long.skipped, (12 - MAX_RECOVERY_BLOCKS) as u64 * spf as u64);
        assert_eq!(long.discard, 0);

        // Empty or single-block queue (silence/paused) -> no extra catch-up, skips missed slots.
        let empty = plan_buffered_recovery(now - slot * 2, now, rate, spf);
        assert_eq!(empty.recovered, 0);
        assert_eq!(empty.skipped, 2 * spf as u64);
        assert_eq!(empty.discard, 0);
    }
}
