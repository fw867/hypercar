//! Streaming input conversion to the negotiated stereo mix clock.
use std::{collections::VecDeque, sync::OnceLock, time::Instant};

// 48 kHz -> 44.1 kHz polyphase Blackman-windowed sinc FIR (160/147 ratio, 32 taps, Q15).
const FIR_TAPS: usize = 32;
const FIR_CENTER: usize = 15;
const FIR_PHASES: usize = 147;
const FIR_STEP: u64 = 160;
const FIR_SCALE_BITS: u32 = 15;
const FIR_SCALE: i64 = 1 << FIR_SCALE_BITS;

// Retained bytes cover at most FIR_TAPS stereo frames plus a partial 3-byte frame.
const MAX_RETAINED_BYTES: usize = FIR_TAPS * 4 + 3;

fn fir_48k_to_44k1() -> &'static [[i32; FIR_TAPS]; FIR_PHASES] {
    static TABLE: OnceLock<[[i32; FIR_TAPS]; FIR_PHASES]> = OnceLock::new();
    TABLE.get_or_init(|| {
        // Cutoff ~18.5 kHz (0.42 * 44.1 / 48) keeps the audible band flat while strongly
        // rejecting energy above the 22.05 kHz Nyquist limit.
        let cutoff = 0.42 * (44_100.0 / 48_000.0);
        let pi = std::f64::consts::PI;
        let mut table = [[0i32; FIR_TAPS]; FIR_PHASES];
        for (phase, row) in table.iter_mut().enumerate() {
            let frac = phase as f64 / FIR_PHASES as f64;
            let mut weights = [0.0f64; FIR_TAPS];
            let mut sum = 0.0f64;
            for (tap, slot) in weights.iter_mut().enumerate() {
                let d = (tap as f64 - FIR_CENTER as f64) - frac;
                let sinc = if d.abs() < 1e-12 {
                    1.0
                } else {
                    let x = 2.0 * pi * cutoff * d;
                    x.sin() / x
                };
                let u = (d + (FIR_TAPS as f64) * 0.5) / (FIR_TAPS as f64);
                let window = if (0.0..=1.0).contains(&u) {
                    0.42 - 0.5 * (2.0 * pi * u).cos() + 0.08 * (4.0 * pi * u).cos()
                } else {
                    0.0
                };
                *slot = sinc * window;
                sum += *slot;
            }
            let mut q_sum = 0i32;
            for (tap, &w) in weights.iter().enumerate() {
                let q = ((w / sum) * FIR_SCALE as f64).round() as i32;
                row[tap] = q;
                q_sum += q;
            }
            // Enforce exact unity DC gain so steady levels never drift.
            row[FIR_CENTER] += FIR_SCALE as i32 - q_sum;
        }
        table
    })
}

fn uses_48k_to_44k1_fir(rate: u32, output_rate: u32) -> bool {
    rate == 48_000 && output_rate == 44_100
}

pub(crate) struct SourceSpan {
    pub first_frame: usize,
    pub frames: usize,
    pub oldest_input: Instant,
    pub oldest_read: Instant,
}

// Keep the two clocks independent. Startup expiry measures completed PCM,
// while a track change must also reject reads that straddled the key.
#[derive(Clone, Copy)]
struct InputStamp {
    arrival: Instant,
    read: Instant,
}

impl InputStamp {
    fn append(self, spans: &mut Vec<SourceSpan>, first_frame: usize, frames: usize) {
        if let Some(last) = spans.last_mut().filter(|s| s.oldest_input == self.arrival && s.oldest_read == self.read) {
            last.frames += frames;
        } else {
            spans.push(SourceSpan { first_frame, frames, oldest_input: self.arrival, oldest_read: self.read });
        }
    }
}

#[derive(Default)]
struct Conversion {
    before: usize,
    consumed: usize,
    appended: usize,
    first_phase: u64,
}

pub(crate) struct PcmToStereo {
    format: Option<(u32, u8, u32)>,
    bytes: Vec<u8>,
    arrivals: [Option<InputStamp>; MAX_RETAINED_BYTES],
    skip_prefix: usize,
    // Position of the next output sample, in units of 1/output_rate (or 1/FIR_PHASES for FIR).
    phase: u64,
}

impl Default for PcmToStereo {
    fn default() -> Self {
        Self {
            format: None,
            bytes: Vec::new(),
            arrivals: [None; MAX_RETAINED_BYTES],
            skip_prefix: 0,
            phase: 0,
        }
    }
}

impl PcmToStereo {
    pub fn has_fresh_remainder(&self, since: Instant) -> bool {
        // Ignore FIR zero padding. A short new read may not have produced
        // even one stereo frame yet when the title callback catches up.
        self.arrivals.iter().take(self.bytes.len()).flatten().map(|s| s.read).min()
            .is_some_and(|first| first >= since)
    }

    pub fn clear(&mut self) {
        self.format = None;
        self.bytes.clear();
        self.arrivals.fill(None);
        self.skip_prefix = 0;
        self.phase = 0;
    }

    fn select_format(&mut self, rate: u32, channels: u8, output_rate: u32) {
        if self.format != Some((rate, channels, output_rate)) {
            self.clear();
            self.format = Some((rate, channels, output_rate));
            if uses_48k_to_44k1_fir(rate, output_rate) && (1..=2).contains(&channels) {
                // Pre-pad FIR_CENTER zero frames so the first real input frame aligns with t = 0.
                self.bytes.resize(FIR_CENTER * channels as usize * 2, 0);
            }
        }
    }

    pub fn skip_input(&mut self, len: usize, rate: u32, channels: u8, output_rate: u32) {
        if len == 0 || !(1..=2).contains(&channels) { return; }
        self.select_format(rate, channels, output_rate);
        let stride = channels as usize * 2;
        // The next accepted event may start in the middle of a frame touched by the loss.
        let position = (self.bytes.len() + len % stride) % stride;
        self.skip_prefix = (self.skip_prefix + stride - position) % stride;
        self.bytes.clear();
        self.arrivals.fill(None);
        self.phase = 0;
        if uses_48k_to_44k1_fir(rate, output_rate) {
            self.bytes.resize(FIR_CENTER * stride, 0);
        }
    }

    pub fn push(&mut self, raw: &[u8], rate: u32, channels: u8, output_rate: u32, out: &mut VecDeque<i16>) {
        self.convert(raw, rate, channels, output_rate, out);
    }

    pub fn push_timed(&mut self, raw: &[u8], rate: u32, channels: u8, output_rate: u32, out: &mut VecDeque<i16>,
        arrival: Instant, read: Instant, spans: &mut Vec<SourceSpan>) {
        spans.clear();
        let stamp = InputStamp { arrival, read };
        let conversion = self.convert(raw, rate, channels, output_rate, out);
        if output_rate == 0 || rate == 0 || !(1..=2).contains(&channels) { return; }
        let stride = channels as usize * 2;
        let is_fir = uses_48k_to_44k1_fir(rate, output_rate);
        let clock = if is_fir { FIR_PHASES as u64 } else { u64::from(output_rate) };
        let step = if is_fir { FIR_STEP } else { u64::from(rate) };
        let carried_until = (conversion.before.div_ceil(stride) as u64 * clock).saturating_sub(conversion.first_phase);
        let carried = (carried_until.div_ceil(step) as usize).min(conversion.appended);
        for offset in 0..carried {
            let phase = conversion.first_phase + offset as u64 * step;
            let start = (phase / clock) as usize * stride;
            let end = if is_fir {
                start + stride * FIR_TAPS
            } else {
                start + stride * (1 + usize::from(phase % clock != 0))
            };
            let oldest = self.arrivals[start.min(self.arrivals.len())..end.min(conversion.before).min(self.arrivals.len())]
                .iter().flatten().fold(stamp, |a, b| InputStamp {
                    arrival: a.arrival.min(b.arrival), read: a.read.min(b.read),
                });
            oldest.append(spans, offset, 1);
        }
        if conversion.appended > carried {
            stamp.append(spans, carried, conversion.appended - carried);
        }
        // Only the retained bytes can contribute to the next conversion.
        let retained = self.bytes.len().min(MAX_RETAINED_BYTES);
        let start = conversion.consumed * stride;
        let carried_bytes = conversion.before.saturating_sub(start).min(retained);
        if carried_bytes != 0 { self.arrivals.copy_within(start..start + carried_bytes, 0); }
        self.arrivals[carried_bytes..retained].fill(Some(stamp));
    }

    fn convert(&mut self, raw: &[u8], rate: u32, channels: u8, output_rate: u32, out: &mut VecDeque<i16>) -> Conversion {
        self.select_format(rate, channels, output_rate);
        if output_rate == 0 || rate == 0 || !(1..=2).contains(&channels) { return Conversion::default(); }
        let skip = self.skip_prefix.min(raw.len());
        self.skip_prefix -= skip;
        let raw = &raw[skip..];
        let stride = channels as usize * 2;
        let before = self.bytes.len();
        self.bytes.extend_from_slice(raw);
        let frames = self.bytes.len() / stride;
        if rate == output_rate {
            for frame in self.bytes.chunks_exact(stride) {
                out.push_back(i16::from_le_bytes([frame[0], frame[1]]));
                out.push_back(i16::from_le_bytes([frame[stride - 2], frame[stride - 1]]));
            }
            self.bytes.drain(..frames * stride);
            return Conversion { before, consumed: frames, appended: frames, first_phase: 0 };
        }
        if uses_48k_to_44k1_fir(rate, output_rate) {
            let table = fir_48k_to_44k1();
            let first_phase = self.phase;
            let clock = FIR_PHASES as u64;
            loop {
                let index = (self.phase / clock) as usize;
                if index + FIR_TAPS > frames { break; }
                let taps = &table[(self.phase % clock) as usize];
                for lane in [0, stride - 2] {
                    let mut acc = 0i64;
                    for (tap, &coeff) in taps.iter().enumerate() {
                        let offset = (index + tap) * stride + lane;
                        let sample = i16::from_le_bytes([self.bytes[offset], self.bytes[offset + 1]]) as i64;
                        acc += sample * coeff as i64;
                    }
                    let rounded = (acc + (FIR_SCALE >> 1)) >> FIR_SCALE_BITS;
                    out.push_back(rounded.clamp(i16::MIN as i64, i16::MAX as i64) as i16);
                }
                self.phase += FIR_STEP;
            }
            let appended = ((self.phase - first_phase) / FIR_STEP) as usize;
            let consumed = frames.min((self.phase / clock) as usize);
            self.bytes.drain(..consumed * stride);
            self.phase -= consumed as u64 * clock;
            return Conversion { before, consumed, appended, first_phase };
        }
        let clock = u64::from(output_rate);
        let step = u64::from(rate);
        let first_phase = self.phase;
        loop {
            let index = (self.phase / clock) as usize;
            let fraction = (self.phase % clock) as i64;
            let next = index + usize::from(fraction != 0);
            if next >= frames { break; } // Wait for the next packet's interpolation endpoint.
            for lane in [0, stride - 2] {
                let read = |frame| {
                    let offset: usize = frame * stride + lane;
                    i16::from_le_bytes([self.bytes[offset], self.bytes[offset + 1]]) as i64
                };
                let weighted = read(index) * (clock as i64 - fraction) + read(next) * fraction;
                out.push_back((weighted / clock as i64) as i16);
            }
            self.phase += step;
        }
        let appended = ((self.phase - first_phase) / step) as usize;
        let consumed = frames.min((self.phase / clock) as usize);
        self.bytes.drain(..consumed * stride);
        self.phase -= consumed as u64 * clock;
        Conversion { before, consumed, appended, first_phase }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration;
    #[test]
    fn partial_source_frames_do_not_cross_formats_or_restarts() {
        let mut converter = PcmToStereo::default();
        let mut out = VecDeque::new();
        converter.push(&[99], 44_100, 2, 48000, &mut out);
        converter.push(&[10, 0, 20], 48_000, 2, 48000, &mut out);
        assert!(out.is_empty());
        converter.push(&[0], 48_000, 2, 48000, &mut out);
        assert_eq!(out, [10, 20]);
        converter.push(&[99], 48_000, 1, 48000, &mut out);
        converter.clear();
        converter.push(&[30, 0], 48_000, 1, 48000, &mut out);
        assert_eq!(out, [10, 20, 30, 30]);
    }

    #[test]
    fn consecutive_skips_stop_at_the_next_frame_and_reset_with_format_or_source() {
        let mut converter = PcmToStereo::default();
        let mut out = VecDeque::new();
        converter.skip_input(1, 48_000, 2, 48_000);
        converter.skip_input(2, 48_000, 2, 48_000);
        converter.push(&[255, 10, 0, 20, 0], 48_000, 2, 48_000, &mut out);
        assert_eq!(out, [10, 20]);

        converter.skip_input(1, 48_000, 2, 48_000);
        converter.push(&30i16.to_le_bytes(), 48_000, 1, 48_000, &mut out);
        assert_eq!(out, [10, 20, 30, 30]);

        converter.skip_input(1, 48_000, 1, 48_000);
        converter.clear();
        converter.push(&40i16.to_le_bytes(), 48_000, 1, 48_000, &mut out);
        assert_eq!(out, [10, 20, 30, 30, 40, 40]);
    }

    #[test]
    fn stereo_conversion_is_chunk_invariant_at_both_mix_rates() {
        let frames: Vec<_> = (0..48000).flat_map(|i| [(i%30000) as i16,-((i%30000) as i16)]).collect();
        let bytes: Vec<_> = frames.iter().flat_map(|n| n.to_le_bytes()).collect();
        for (source, target) in [(48000,44100),(44100,44100),(48000,48000)] {
            let mut baseline = VecDeque::new();
            PcmToStereo::default().push(&bytes, source, 2, target, &mut baseline);
            if source == target {
                assert_eq!(baseline.make_contiguous(), frames.as_slice());
            } else {
                // 48k -> 44.1k FIR holds FIR_TAPS - 1 - FIR_CENTER (16) lookahead frames.
                let out_frames = baseline.len() / 2;
                assert!((44080..=44100).contains(&out_frames), "out_frames={out_frames}");
            }
            for chunk in [1, 703, 4096] {
                let mut converter = PcmToStereo::default();
                let mut result = VecDeque::new();
                for part in bytes.chunks(chunk) { converter.push(part, source, 2, target, &mut result); }
                assert_eq!(result, baseline, "chunk={chunk} source={source} target={target}");
            }
        }
    }

    #[test]
    fn fir_48k_to_44k1_preserves_audible_band_dc_and_attenuates_aliasing() {
        // 1) Unity DC gain in steady state.
        let dc_raw: Vec<u8> = [10_000i16, -10_000i16].repeat(512).into_iter().flat_map(i16::to_le_bytes).collect();
        let mut dc_out = VecDeque::new();
        PcmToStereo::default().push(&dc_raw, 48_000, 2, 44_100, &mut dc_out);
        for pair in dc_out.make_contiguous()[64..].chunks_exact(2) {
            assert_eq!(pair, [10_000, -10_000]);
        }

        // 2) 1 kHz music tone passes cleanly, 23 kHz ultrasonic tone is strongly attenuated.
        let tone_rms = |freq_hz: f64| -> f64 {
            let raw: Vec<u8> = (0..4_800).flat_map(|i| {
                let s = (20_000.0 * (2.0 * std::f64::consts::PI * freq_hz * i as f64 / 48_000.0).sin()).round() as i16;
                [s, s].into_iter().flat_map(i16::to_le_bytes)
            }).collect();
            let mut out = VecDeque::new();
            PcmToStereo::default().push(&raw, 48_000, 2, 44_100, &mut out);
            let steady: Vec<f64> = out.iter().skip(64).step_by(2).map(|&v| v as f64).collect();
            (steady.iter().map(|v| v * v).sum::<f64>() / steady.len() as f64).sqrt()
        };
        let passband = tone_rms(1_000.0);
        let stopband = tone_rms(23_000.0);
        let expected_rms = 20_000.0 / 2.0f64.sqrt();
        assert!((passband - expected_rms).abs() / expected_rms < 0.02, "passband={passband}");
        let rejection_db = 20.0 * (passband / stopband.max(1e-6)).log10();
        assert!(rejection_db > 35.0, "expected strong anti-aliasing rejection, got {rejection_db:.1} dB");
    }

    #[test]
    fn fir_48k_to_44k1_push_timed_tracks_carried_and_fresh_arrivals() {
        let mut converter = PcmToStereo::default();
        let mut out = VecDeque::new();
        let mut spans = Vec::new();
        let now = Instant::now();
        let earlier = now - Duration::from_millis(50);
        let chunk: Vec<u8> = [500i16, -500i16].repeat(64).into_iter().flat_map(i16::to_le_bytes).collect();
        let read = earlier - Duration::from_millis(60);
        converter.push_timed(&chunk, 48_000, 2, 44_100, &mut out, earlier, read, &mut spans);
        assert!(!spans.is_empty());
        assert!(spans.iter().all(|s| s.oldest_input == earlier));
        converter.push_timed(&chunk, 48_000, 2, 44_100, &mut out, now, now, &mut spans);
        assert_eq!(spans.first().unwrap().oldest_input, earlier);
        assert_eq!(spans.first().unwrap().oldest_read, read);
        assert_eq!(spans.last().unwrap().oldest_input, now);
        assert_eq!(spans.last().unwrap().oldest_read, now);
    }
}
