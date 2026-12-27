//! Bounded, content-free PCM level observation. Never retains or changes samples.
#[derive(Default)]
pub(crate) struct PcmLevel {
    samples: u64,
    nonzero: u64,
    peak: u32,
    squares: u64,
}

impl PcmLevel {
    pub fn is_empty(&self) -> bool { self.samples == 0 }

    pub fn observe_le(&mut self, data: &[u8]) -> u64 {
        self.observe(data.chunks_exact(2).map(|v| i16::from_le_bytes([v[0], v[1]])))
    }

    pub fn observe(&mut self, samples: impl IntoIterator<Item = i16>) -> u64 {
        let before = self.nonzero;
        for sample in samples {
            let value = i64::from(sample);
            self.samples += 1;
            self.nonzero += u64::from(sample != 0);
            self.peak = self.peak.max(value.unsigned_abs() as u32);
            self.squares = self.squares.saturating_add((value * value) as u64);
        }
        self.nonzero - before
    }

    fn merge(&mut self, other: Self) {
        self.samples += other.samples;
        self.nonzero += other.nonzero;
        self.peak = self.peak.max(other.peak);
        self.squares = self.squares.saturating_add(other.squares);
    }

    pub fn take_report(&mut self, prefix: &str) -> String {
        let window = std::mem::take(self);
        let rms = if window.samples == 0 { "none".into() }
            else if window.squares == 0 { "-inf".into() }
            else { format!("{:.1}", 10.0 * (window.squares as f64 / window.samples as f64 /
                (32768.0 * 32768.0)).log10()) };
        format!("{prefix}Samples={} {prefix}Nonzero={} {prefix}Peak={} {prefix}RmsDbfs={rms}",
            window.samples, window.nonzero, window.peak)
    }
}

// Collect only counters for a datagram. A queued retry carries them until the actual write.
#[derive(Default)]
pub(crate) struct PcmPacketLevels {
    pub media_after_gain: PcmLevel,
    pub tts: PcmLevel,
    pub payload: PcmLevel,
}

#[derive(Default)]
pub(crate) struct SentPcmLevels {
    ownership: Option<u64>,
    packets: u64,
    levels: PcmPacketLevels,
}

impl SentPcmLevels {
    pub fn record(&mut self, ownership: Option<u64>, packet: PcmPacketLevels) {
        if self.ownership != ownership {
            *self = Self { ownership, ..Default::default() };
        }
        self.packets += 1;
        self.levels.media_after_gain.merge(packet.media_after_gain);
        self.levels.tts.merge(packet.tts);
        self.levels.payload.merge(packet.payload);
    }

    pub fn take_report(&mut self) -> Option<String> {
        if self.packets == 0 { return None; }
        let mut window = std::mem::take(self);
        Some(format!("ownership={:?} packets={} {} {} {}", window.ownership, window.packets,
            window.levels.media_after_gain.take_report("mediaAfterGain"),
            window.levels.tts.take_report("tts"), window.levels.payload.take_report("payload")))
    }
}

#[derive(Default)]
pub(crate) struct NavigationMediaLevels {
    scope: Option<(crate::aux_audio::NavigationGainScope, Option<i64>, Option<u64>)>,
    input: PcmLevel,
    after_gain: PcmLevel,
    gain_range: Option<(f32, f32)>,
}

impl NavigationMediaLevels {
    pub fn select(&mut self, scope: Option<(crate::aux_audio::NavigationGainScope, Option<i64>, Option<u64>)>) {
        if self.scope == scope { return; }
        if let Some((previous, media, ownership)) = self.scope {
            let gain = self.gain_range.map_or_else(|| "none".into(), |(min, max)| format!("{min:.3}..{max:.3}"));
            crate::emit_log(&format!("NAV-MEDIA-LEVEL: RTSP#{} navStream={} navEpoch={} prompt={} mediaStream={media:?} ownership={ownership:?} owner_phone={} gain_owner={} gain={gain} {} {} stage=phone_pcm receiver_audio=unknown monoNs={}",
                previous.rtsp, previous.stream, previous.epoch, previous.prompt, previous.phone_owned,
                if previous.local_duck { "phone" } else { "receiver" }, self.input.take_report("input"),
                self.after_gain.take_report("afterGain"), crate::timing::monotonic_nanos()));
        }
        self.scope = scope;
        self.gain_range = None;
    }

    pub fn active(&self) -> bool { self.scope.is_some() }

    pub fn observe(&mut self, media: i16, gain: f32) {
        self.input.observe([media]);
        self.after_gain.observe([crate::audio_out::mix_media_sample(media, 0, gain)]);
        let (min, max) = self.gain_range.unwrap_or((gain, gain));
        self.gain_range = Some((min.min(gain), max.max(gain)));
    }
}

#[derive(Default)]
pub(crate) struct MainAudioLevels {
    stream: (Option<u64>, Option<i64>),
    ownership: Option<(u64, bool)>,
    paused: bool,
    rejected_media_samples: u64,
    pub media: PcmLevel,
    prepared: PcmLevel,
    gain: Option<(f32, f32)>,
    deferred_gain: bool,
    deferred_aux: bool,
}

#[derive(Default)]
pub(crate) struct AacRestartStages {
    pub release_us: u64,
    pub create_us: u64,
    pub first_encode_us: u64,
}

// Transferred once per codec call, including when several AUs complete together.
#[derive(Default)]
pub(crate) struct AacRecovery {
    pub stages: AacRestartStages,
    pub catch_ups: u32,
    pub probes: u32,
    pub early_probes: u32,
    pub early_drained: u32,
    pub early_errors: u32,
    pub early_span: Option<crate::audio_pacing::StageSpan>,
    pub probe_span: Option<crate::audio_pacing::StageSpan>,
    pub drained: u32,
    pub drain_errors: u32,
    pub max_depth: u32,
    pub max_overdue_us: u64,
    pub expired_input_frames: u64,
    pub trimmed_frames: u64,
    pub saturated_frames: u64,
    pub reset_frames: u64,
}

impl AacRecovery {
    pub(crate) fn observe_spans(&self, encode: crate::audio_pacing::StageSpan,
        mut observe: impl FnMut(crate::audio_pacing::StageSpan)) {
        if let Some(span) = self.early_span { observe(span); }
        if let Some(span) = self.probe_span { observe(span); }
        // A drain that returned AUs is the call represented by encode, not an extra encode.
        if self.drained == 0 && self.early_drained == 0 { observe(encode); }
    }
}

pub(crate) struct CodecObservation {
    input: PcmLevel,
    units: u64,
    bytes: u64,
    error: bool,
    restart: bool,
    pub recovery: AacRecovery,
}

impl CodecObservation {
    pub fn new(pcm: &[i16], restart: bool, result: &std::io::Result<Vec<Vec<u8>>>) -> Self {
        let mut input = PcmLevel::default();
        input.observe(pcm.iter().copied());
        let (units, bytes) = result.as_ref().map(|frames|
            (frames.len() as u64, frames.iter().map(|frame| frame.len() as u64).sum()))
            .unwrap_or((0, 0));
        Self { input, units, bytes, error: result.is_err(), restart, recovery: AacRecovery::default() }
    }
}

// The last successful write can be in the previous reporting window.
#[derive(Clone, Copy, Default)]
struct AacRtpCursor {
    playback: Option<u64>,
    first_input: Option<u32>,
    next_ts: Option<u32>,
}

#[derive(Default)]
pub(crate) struct AacLevelWindow {
    generation: Option<u64>,
    input: PcmLevel,
    calls: u64,
    units: u64,
    bytes: u64,
    errors: u64,
    restarts: u64,
    max_call_us: u64,
    max_restart_call_us: u64,
    max_probe_us: u64,
    recovery: AacRecovery,
    rtp: AacRtpCursor,
    gap_events: u64,
    gap_frames: u64,
    max_gap_frames: u32,
    expired_recovery_frames: u64,
    expired_live_frames: u64,
}

impl AacLevelWindow {
    fn select_generation(&mut self, generation: u64) {
        if self.generation != Some(generation) {
            self.rtp.next_ts = None;
            *self = Self { generation: Some(generation), rtp: self.rtp, ..Self::default() };
        }
    }

    pub fn select_playback(&mut self, playback: Option<u64>, input_ts: u32) {
        if self.rtp.playback != playback {
            // An older or mixed AU can still drain after a cut, even with FLUSH disabled.
            self.rtp = AacRtpCursor { playback, first_input: Some(input_ts), next_ts: None };
        }
    }

    pub fn rtp_written(&mut self, generation: u64, ts: u32) {
        self.select_generation(generation);
        if self.rtp.playback.is_none() || self.rtp.first_input.is_some_and(|first| (ts.wrapping_sub(first) as i32) < 0) {
            return;
        }
        self.rtp.first_input = None;
        if let Some(expected) = self.rtp.next_ts {
            let gap = ts.wrapping_sub(expected) as i32;
            if gap < 0 {
                // An ambiguous/backward step cannot establish a forward gap on either side.
                self.rtp.next_ts = None;
                return;
            }
            if gap > 0 {
                self.gap_events += 1;
                self.gap_frames += gap as u64;
                self.max_gap_frames = self.max_gap_frames.max(gap as u32);
            }
        }
        self.rtp.next_ts = Some(ts.wrapping_add(crate::aac::FRAMES as u32));
    }

    pub fn expired_au(&mut self, generation: u64, recovery: bool) {
        self.select_generation(generation);
        let frames = if recovery { &mut self.expired_recovery_frames } else { &mut self.expired_live_frames };
        *frames += crate::aac::FRAMES as u64;
    }

    pub fn observe(&mut self, generation: u64, observation: CodecObservation, elapsed_ns: u64) {
        self.select_generation(generation);
        self.input.samples += observation.input.samples;
        self.input.nonzero += observation.input.nonzero;
        self.input.peak = self.input.peak.max(observation.input.peak);
        self.input.squares = self.input.squares.saturating_add(observation.input.squares);
        self.calls += 1;
        self.units += observation.units;
        self.bytes += observation.bytes;
        self.errors += u64::from(observation.error);
        self.restarts += u64::from(observation.restart);
        let r = observation.recovery;
        self.recovery.catch_ups += r.catch_ups;
        if let Some(span) = r.probe_span {
            self.max_probe_us = self.max_probe_us.max(span.duration_ns() / 1000);
        }
        self.recovery.probes += r.probes;
        self.recovery.early_probes += r.early_probes;
        self.recovery.early_drained += r.early_drained;
        self.recovery.early_errors += r.early_errors;
        self.recovery.drained += r.drained;
        self.recovery.drain_errors += r.drain_errors;
        self.recovery.max_depth = self.recovery.max_depth.max(r.max_depth);
        self.recovery.max_overdue_us = self.recovery.max_overdue_us.max(r.max_overdue_us);
        self.recovery.expired_input_frames += r.expired_input_frames;
        self.recovery.trimmed_frames += r.trimmed_frames;
        self.recovery.saturated_frames += r.saturated_frames;
        self.recovery.reset_frames += r.reset_frames;
        // A successful pre-reset read publishes its own output, without encoding new PCM.
        if r.drained == 0 && r.early_drained == 0 {
            let elapsed_us = elapsed_ns / 1000;
            if !observation.restart {
                self.max_call_us = self.max_call_us.max(elapsed_us);
            } else if elapsed_us >= self.max_restart_call_us {
                // All stages belong to the same slowest recovery, even if a
                // different call took longer in one of the individual stages.
                self.max_restart_call_us = elapsed_us;
                self.recovery.stages = r.stages;
            }
        }
    }

    pub fn take_report(&mut self, generation: u64) -> String {
        self.select_generation(generation);
        let mut window = std::mem::take(self);
        self.generation = Some(generation);
        self.rtp = window.rtp;
        format!(concat!("generation={} {} completedCodecCalls={} producedAu={} producedBytes={} codecErrors={} queueRecoveryRestarts={} maxNormalCallUs={} maxRecoveryCallUs={} ",
            "rtpGapEvents={} rtpGapFrames={} rtpGapMaxFrames={} expiredRecoveryFrames={} expiredLiveFrames={} ",
            "preResetProbes={} preResetDrainedAu={} preResetErrors={} preResetMaxUs={} staleMaxDepthAu={} staleMaxOverdueUs={} ",
            "earlyProbes={} earlyDrainedAu={} earlyErrors={} ",
            "expiredInputFrames={} resetDiscardedFrames={} expiredTrimFrames={} recoveryFullFrames={} ",
            "catchUpAttempts={} peakRecoveryReleaseUs={} peakRecoveryCreateUs={} peakRecoveryFirstEncodeUs={}"), generation,
            window.input.take_report("codecInput"), window.calls, window.units, window.bytes, window.errors, window.restarts,
            window.max_call_us, window.max_restart_call_us, window.gap_events, window.gap_frames, window.max_gap_frames,
            window.expired_recovery_frames, window.expired_live_frames,
            window.recovery.probes, window.recovery.drained, window.recovery.drain_errors, window.max_probe_us,
            window.recovery.max_depth, window.recovery.max_overdue_us,
            window.recovery.early_probes, window.recovery.early_drained, window.recovery.early_errors,
            window.recovery.expired_input_frames, window.recovery.reset_frames,
            window.recovery.trimmed_frames, window.recovery.saturated_frames,
            window.recovery.catch_ups, window.recovery.stages.release_us, window.recovery.stages.create_us,
            window.recovery.stages.first_encode_us)
    }
}

impl MainAudioLevels {
    pub fn select_ownership(&mut self, ownership: Option<(u64, bool)>, paused: bool) {
        if (self.ownership, self.paused) != (ownership, paused) {
            *self = Self { stream: self.stream, ownership, paused, ..Self::default() };
        }
    }

    pub fn observe_media(&mut self, pcm: &[u8], accepted: bool) {
        if accepted { self.media.observe_le(pcm); }
        else { self.rejected_media_samples += (pcm.len() / 2) as u64; }
    }
    pub fn select_stream(&mut self, rtsp: Option<u64>, stream: Option<i64>) {
        let next = (rtsp, stream);
        if self.stream != next { *self = Self { stream: next, ..Self::default() }; }
    }

    pub fn observe_prepared(&mut self, samples: &[i16], gain: f32, deferred_gain: bool, deferred_aux: bool) {
        self.prepared.observe(samples.iter().copied());
        let range = self.gain.get_or_insert((gain, gain));
        range.0 = range.0.min(gain);
        range.1 = range.1.max(gain);
        self.deferred_gain |= deferred_gain;
        self.deferred_aux |= deferred_aux;
    }

    pub fn take_report(&mut self) -> String {
        let mut window = std::mem::take(self);
        self.stream = window.stream;
        self.ownership = window.ownership;
        self.paused = window.paused;
        let (min, max) = window.gain.map(|(min, max)| (format!("{min:.3}"), format!("{max:.3}")))
            .unwrap_or_else(|| ("none".into(), "none".into()));
        format!("{} {} gainMin={min} gainMax={max} gainDeferred={} auxDeferred={} ownershipGeneration={:?} ownershipPhone={:?} paused={} rejectedMediaSamples={}",
            window.media.take_report("media"), window.prepared.take_report("prepared"),
            window.deferred_gain, window.deferred_aux, window.ownership.map(|(generation, _)| generation),
            window.ownership.map(|(_, owned)| owned), window.paused, window.rejected_media_samples)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejected_old_pcm_is_counted_without_polluting_current_level_or_retaining_bytes() {
        let mut levels = MainAudioLevels::default();
        levels.select_stream(Some(1), Some(2));
        levels.select_ownership(Some((1, true)), false);
        levels.observe_media(&10_000i16.to_le_bytes(), false);
        levels.observe_media(&0i16.to_le_bytes(), true);
        let report = levels.take_report();
        assert!(report.contains("mediaSamples=1 mediaNonzero=0 mediaPeak=0"), "{report}");
        assert!(report.contains("rejectedMediaSamples=1"), "{report}");
        assert!(report.contains("ownershipGeneration=Some(1) ownershipPhone=Some(true)"), "{report}");
        assert!(levels.take_report().contains("rejectedMediaSamples=0"));
    }

    #[test]
    fn a_call_take_and_return_on_the_same_sender_cannot_reuse_old_levels_or_gains() {
        let mut levels = MainAudioLevels::default();
        levels.select_stream(Some(1), Some(2));
        levels.select_ownership(Some((0, true)), false);
        levels.media.observe([10_000]);
        levels.observe_prepared(&[5_000], 0.25, true, true);
        // A short call can lose and regain audio before the pump next runs.
        levels.select_ownership(Some((1, true)), false);
        levels.media.observe([0]);
        levels.observe_prepared(&[0], 1.0, false, false);
        let report = levels.take_report();
        assert!(report.contains("mediaSamples=1 mediaNonzero=0 mediaPeak=0"), "{report}");
        assert!(report.contains("preparedSamples=1 preparedNonzero=0 preparedPeak=0"), "{report}");
        assert!(report.contains("gainMin=1.000 gainMax=1.000 gainDeferred=false auxDeferred=false"), "{report}");
        levels.media.observe([1]);
        levels.select_ownership(Some((1, true)), false);
        assert!(levels.take_report().contains("mediaSamples=1"));
    }

    #[test]
    fn an_ownership_return_and_a_pause_each_start_a_clean_window_even_without_a_new_stream() {
        let mut levels = MainAudioLevels::default();
        levels.select_stream(Some(1), Some(2));
        for (ownership, paused) in [(Some((1, false)), false), (Some((1, true)), false),
            (Some((1, true)), true), (Some((1, true)), false)] {
            levels.select_ownership(ownership, paused);
            assert!(levels.take_report().contains("mediaSamples=0"));
            levels.media.observe([10_000]);
        }
    }

    #[test]
    fn successful_aac_drain_is_charged_once_and_empty_probes_still_count() {
        use crate::audio_pacing::StageSpan;
        for (early_drained, drained, expected) in [(1, 0, 2), (0, 2, 5), (0, 0, 12)] {
            let recovery = AacRecovery {
                early_span: Some(StageSpan::from_end(2, 2, 1)),
                probe_span: (early_drained == 0).then(|| StageSpan::from_end(5, 3, 1)),
                early_drained, drained, ..Default::default()
            };
            let mut total = 0;
            recovery.observe_spans(StageSpan::from_end(12, 7, 1), |span| total += span.duration_ns());
            assert_eq!(total, expected);
        }
    }

    #[test]
    fn aac_diagnostics_distinguish_codec_input_from_compressed_output() {
        let mut levels = AacLevelWindow::default();
        let pcm = [1, -1];
        let encoded = Ok(vec![vec![0, 0, 0], vec![0, 0]]);
        levels.observe(1, CodecObservation::new(&pcm, false, &encoded), 5_000_000);
        let report = levels.take_report(1);
        assert!(report.contains("maxNormalCallUs=5000 maxRecoveryCallUs=0"), "{report}");
        assert!(report.contains("codecInputSamples=2 codecInputNonzero=2 codecInputPeak=1 codecInputRmsDbfs=-90.3"), "{report}");
        // Compressed zero bytes must never be interpreted as silent PCM.
        assert!(report.contains("completedCodecCalls=1 producedAu=2 producedBytes=5 codecErrors=0"), "{report}");
        assert_eq!(pcm, [1, -1]);
    }

    #[test]
    fn aac_restart_stages_follow_the_longest_single_reset_and_retire_with_the_window() {
        let mut levels = AacLevelWindow::default();
        for (elapsed, release, create, first) in [(600, 500, 80, 20), (800, 80, 710, 10), (500, 20, 30, 450)] {
            let mut reset = CodecObservation::new(&[0, 0], true, &Ok(Vec::new()));
            reset.recovery.stages = AacRestartStages { release_us: release, create_us: create, first_encode_us: first };
            levels.observe(1, reset, elapsed * 1000);
        }
        let mut normal = CodecObservation::new(&[1, 1], false, &Ok(Vec::new()));
        normal.recovery.catch_ups = 1;
        levels.observe(1, normal, 1_000_000);
        let line = levels.take_report(1);
        assert!(line.contains("queueRecoveryRestarts=3 maxNormalCallUs=1000 maxRecoveryCallUs=800"), "{line}");
        assert!(line.contains("catchUpAttempts=1 peakRecoveryReleaseUs=80 peakRecoveryCreateUs=710 peakRecoveryFirstEncodeUs=10"), "{line}");
        let empty = levels.take_report(1);
        assert!(empty.contains("catchUpAttempts=0 peakRecoveryReleaseUs=0 peakRecoveryCreateUs=0 peakRecoveryFirstEncodeUs=0"), "{empty}");
    }

    #[test]
    fn a_slow_empty_probe_is_separate_from_the_following_restart_and_only_reported_once() {
        let mut levels = AacLevelWindow::default();
        let mut restart = CodecObservation::new(&[0, 0], true, &Ok(Vec::new()));
        restart.recovery.probes = 1;
        restart.recovery.probe_span = Some(crate::audio_pacing::StageSpan::from_end(90_000_000, 42_000_000, 7));
        levels.observe(1, restart, 9_000_000);
        let line = levels.take_report(1);
        assert!(line.contains("maxNormalCallUs=0 maxRecoveryCallUs=9000"), "{line}");
        assert!(line.contains("preResetMaxUs=42000"), "{line}");
        assert!(levels.take_report(1).contains("preResetMaxUs=0"));
    }

    #[test]
    fn aac_gaps_follow_wrapping_rtp_across_reports_and_count_non_au_aligned_holes() {
        let mut levels = AacLevelWindow::default();
        let first = u32::MAX - 511;
        levels.select_playback(Some(1), first);
        levels.rtp_written(0, first);
        levels.rtp_written(0, 512);
        assert!(levels.take_report(0).contains("rtpGapEvents=0 rtpGapFrames=0 rtpGapMaxFrames=0"));

        levels.select_playback(Some(1), 1536);
        let second = 1536 + 352;
        levels.rtp_written(0, second);
        levels.rtp_written(0, second + 1024 + 14656);
        let report = levels.take_report(0);
        assert!(report.contains("rtpGapEvents=2 rtpGapFrames=15008 rtpGapMaxFrames=14656"), "{report}");
        levels.rtp_written(0, 128); // Backward, then the original cursor resumes.
        levels.rtp_written(0, second + 2048 + 14656);
        assert!(levels.take_report(0).contains("rtpGapEvents=0 rtpGapFrames=0 rtpGapMaxFrames=0"));
    }

    #[test]
    fn aac_gaps_exclude_pauses_queued_old_units_and_ownership_changes() {
        let mut levels = AacLevelWindow::default();
        levels.select_playback(Some(1), 0);
        levels.rtp_written(0, 0);
        levels.select_playback(Some(2), 6000);
        levels.rtp_written(0, 2048); // Old AU still queued at the cut.
        levels.rtp_written(0, 8000);
        levels.select_playback(None, 9500);
        levels.rtp_written(0, 12000);
        levels.rtp_written(0, 16000);
        levels.select_playback(Some(3), 21000);
        levels.rtp_written(0, 20900); // AU straddling resume.
        levels.rtp_written(0, 24000);
        assert!(levels.take_report(0).contains("rtpGapEvents=0"));

        levels.rtp_written(0, 26000);
        levels.expired_au(0, true);
        levels.expired_au(0, false);
        levels.rtp_written(1, 40000);
        levels.rtp_written(1, 41024 + 352);
        let report = levels.take_report(1);
        assert!(report.contains("rtpGapEvents=1 rtpGapFrames=352 rtpGapMaxFrames=352"), "{report}");
        assert!(report.contains("expiredRecoveryFrames=0 expiredLiveFrames=0"), "{report}");
    }

    #[test]
    fn aac_diagnostics_reset_on_ownership_changes_and_report_errors_without_stale_audio() {
        let mut levels = AacLevelWindow::default();
        levels.observe(1, CodecObservation::new(&[i16::MIN], false, &Ok(vec![vec![1]])), 55_000);
        let error = Err(std::io::Error::other("codec failure"));
        levels.observe(2, CodecObservation::new(&[0, 0], true, &error), 776_000_000);
        let report = levels.take_report(2);
        assert!(report.contains("maxNormalCallUs=0 maxRecoveryCallUs=776000"), "{report}");
        assert!(report.contains("codecInputSamples=2 codecInputNonzero=0 codecInputPeak=0 codecInputRmsDbfs=-inf"), "{report}");
        assert!(report.contains("producedAu=0 producedBytes=0 codecErrors=1 queueRecoveryRestarts=1"), "{report}");
        assert!(levels.take_report(2).contains("completedCodecCalls=0"));
        levels.observe(2, CodecObservation::new(&[100], false, &Ok(Vec::new())), 0);
        assert!(levels.take_report(3).contains("codecInputSamples=0"));
    }

    #[test]
    fn initial_install_and_resume_cannot_attribute_unowned_samples_to_a_new_sender() {
        let mut levels = MainAudioLevels::default();
        levels.select_stream(Some(1), None);
        levels.media.observe([10_000]);
        levels.observe_prepared(&[5_000], 0.25, true, true);
        levels.select_stream(Some(1), Some(2));
        let fresh = levels.take_report();
        assert!(fresh.contains("mediaSamples=0 mediaNonzero=0 mediaPeak=0"), "{fresh}");
        assert!(fresh.contains("gainMin=none gainMax=none gainDeferred=false auxDeferred=false"), "{fresh}");
        levels.media.observe([0]);
        levels.select_stream(Some(1), Some(2)); // The same sender must retain its current window.
        assert!(levels.take_report().contains("mediaSamples=1 mediaNonzero=0 mediaPeak=0"));
        levels.select_stream(Some(1), None);
        levels.media.observe([20_000]);
        levels.select_stream(Some(1), Some(3));
        assert!(levels.take_report().contains("mediaSamples=0 mediaNonzero=0 mediaPeak=0"));
    }

    #[test]
    fn windows_keep_the_sender_identity_and_reset_gains_and_deferred_mix_flags() {
        let mut levels = MainAudioLevels::default();
        levels.select_stream(Some(1), Some(2));
        levels.observe_prepared(&[100], 0.25, true, false);
        levels.observe_prepared(&[200], 1.0, false, true);
        let first = levels.take_report();
        assert!(first.contains("gainMin=0.250 gainMax=1.000 gainDeferred=true auxDeferred=true"), "{first}");
        levels.media.observe([1]);
        levels.select_stream(Some(1), Some(2));
        assert!(levels.take_report().contains("mediaSamples=1"));
        levels.media.observe([2]);
        levels.select_stream(Some(2), Some(2)); // A reused stream ID on another RTSP is still a new sender.
        assert!(levels.take_report().contains("mediaSamples=0"));
    }

    #[test]
    fn signed_pcm_and_byte_observation_match_without_modifying_input() {
        let samples = [i16::MIN, -1, 0, 1, i16::MAX];
        let bytes: Vec<_> = samples.iter().flat_map(|v| v.to_le_bytes()).collect();
        let original = bytes.clone();
        let mut raw = PcmLevel::default();
        let mut pcm = PcmLevel::default();
        assert_eq!(raw.observe_le(&bytes), 4);
        assert_eq!(pcm.observe(samples), 4);
        assert_eq!(raw.take_report("media"), pcm.take_report("media"));
        assert_eq!(bytes, original);
    }

    #[test]
    fn a_new_window_does_not_keep_a_previous_peak_or_silence_classification() {
        let mut level = PcmLevel::default();
        level.observe([i16::MIN]);
        assert_eq!(level.take_report("main"), "mainSamples=1 mainNonzero=1 mainPeak=32768 mainRmsDbfs=0.0");
        level.observe([0, 0]);
        assert_eq!(level.take_report("main"), "mainSamples=2 mainNonzero=0 mainPeak=0 mainRmsDbfs=-inf");
        assert_eq!(level.take_report("main"), "mainSamples=0 mainNonzero=0 mainPeak=0 mainRmsDbfs=none");
    }
}
