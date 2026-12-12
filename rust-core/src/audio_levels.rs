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

pub(crate) struct CodecObservation {
    input: PcmLevel,
    units: u64,
    bytes: u64,
    error: bool,
    restart: bool,
}

impl CodecObservation {
    pub fn new(pcm: &[i16], restart: bool, result: &std::io::Result<Vec<Vec<u8>>>) -> Self {
        let mut input = PcmLevel::default();
        input.observe(pcm.iter().copied());
        let (units, bytes) = result.as_ref().map(|frames|
            (frames.len() as u64, frames.iter().map(|frame| frame.len() as u64).sum()))
            .unwrap_or((0, 0));
        Self { input, units, bytes, error: result.is_err(), restart }
    }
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
}

impl AacLevelWindow {
    pub fn observe(&mut self, generation: u64, observation: CodecObservation, elapsed_ns: u64) {
        if self.generation != Some(generation) { *self = Self { generation: Some(generation), ..Self::default() }; }
        self.input.samples += observation.input.samples;
        self.input.nonzero += observation.input.nonzero;
        self.input.peak = self.input.peak.max(observation.input.peak);
        self.input.squares = self.input.squares.saturating_add(observation.input.squares);
        self.calls += 1;
        self.units += observation.units;
        self.bytes += observation.bytes;
        self.errors += u64::from(observation.error);
        self.restarts += u64::from(observation.restart);
        let peak = if observation.restart { &mut self.max_restart_call_us } else { &mut self.max_call_us };
        *peak = (*peak).max(elapsed_ns / 1000);
    }

    pub fn take_report(&mut self, generation: u64) -> String {
        if self.generation != Some(generation) { *self = Self { generation: Some(generation), ..Self::default() }; }
        let mut window = std::mem::take(self);
        self.generation = Some(generation);
        format!("generation={generation} {} completedCodecCalls={} producedAu={} producedBytes={} codecErrors={} queueRecoveryRestarts={} maxNormalCallUs={} maxRecoveryCallUs={}",
            window.input.take_report("codecInput"), window.calls, window.units, window.bytes, window.errors, window.restarts,
            window.max_call_us, window.max_restart_call_us)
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
