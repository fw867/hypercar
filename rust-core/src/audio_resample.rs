//! Streaming input conversion to the negotiated stereo mix clock.
use std::{collections::VecDeque, time::Instant};

// Linear interpolation retains at most one complete stereo PCM frame and a partial frame.
const MAX_RETAINED_BYTES: usize = 7;

pub(crate) struct SourceSpan {
    pub first_frame: usize,
    pub frames: usize,
    pub oldest_input: Instant,
}

#[derive(Default)]
struct Conversion {
    before: usize,
    consumed: usize,
    appended: usize,
    first_phase: u64,
}

#[derive(Default)]
pub(crate) struct PcmToStereo {
    format: Option<(u32, u8, u32)>,
    bytes: Vec<u8>,
    arrivals: [Option<Instant>; MAX_RETAINED_BYTES],
    skip_prefix: usize,
    // Position of the next output sample, in units of 1/output_rate of a source frame.
    phase: u64,
}

impl PcmToStereo {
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
    }

    pub fn push(&mut self, raw: &[u8], rate: u32, channels: u8, output_rate: u32, out: &mut VecDeque<i16>) {
        self.convert(raw, rate, channels, output_rate, out);
    }

    pub fn push_timed(&mut self, raw: &[u8], rate: u32, channels: u8, output_rate: u32, out: &mut VecDeque<i16>,
        arrival: Instant, spans: &mut Vec<SourceSpan>) {
        spans.clear();
        let conversion = self.convert(raw, rate, channels, output_rate, out);
        if output_rate == 0 || rate == 0 || !(1..=2).contains(&channels) { return; }
        let stride = channels as usize * 2;
        let clock = u64::from(output_rate);
        let step = u64::from(rate);
        let carried_until = (conversion.before.div_ceil(stride) as u64 * clock).saturating_sub(conversion.first_phase);
        let carried = (carried_until.div_ceil(step) as usize).min(conversion.appended);
        for offset in 0..carried {
            let phase = conversion.first_phase + offset as u64 * step;
            let start = (phase / clock) as usize * stride;
            let end = start + stride * (1 + usize::from(phase % clock != 0));
            let oldest = self.arrivals[start..end.min(conversion.before)]
                .iter().flatten().copied().fold(arrival, Instant::min);
            if let Some(last) = spans.last_mut().filter(|span| span.oldest_input == oldest) {
                last.frames += 1;
            } else {
                spans.push(SourceSpan { first_frame: offset, frames: 1, oldest_input: oldest });
            }
        }
        if conversion.appended > carried {
            let frames = conversion.appended - carried;
            if let Some(last) = spans.last_mut().filter(|span| span.oldest_input == arrival) {
                last.frames += frames;
            } else {
                spans.push(SourceSpan { first_frame: carried, frames, oldest_input: arrival });
            }
        }
        let previous = self.arrivals;
        for (offset, time) in self.arrivals.iter_mut().take(self.bytes.len()).enumerate() {
            let index = conversion.consumed * stride + offset;
            *time = if index < conversion.before { previous[index] } else { Some(arrival) };
        }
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
        for (source, target, expected_frames) in [(48000,44100,44100),(44100,44100,48000),(48000,48000,48000)] {
            for chunk in [1,703,4096,bytes.len()] {
                let mut converter = PcmToStereo::default();
                let mut result = VecDeque::new();
                for part in bytes.chunks(chunk) { converter.push(part,source,2,target,&mut result); }
                assert_eq!(result.len(),expected_frames*2);
                if source==target { assert_eq!(result.make_contiguous(),frames.as_slice()); }
                else {
                    for (i,pair) in result.make_contiguous().chunks_exact(2).enumerate() {
                        let pos=i*48000;
                        let a=frames[2*(pos/44100)] as i64;
                        let b=frames[2*(pos/44100+1)] as i64;
                        let frac=(pos%44100) as i64;
                        let sample=((a*(44100-frac)+b*frac)/44100) as i16;
                        assert_eq!(pair,[sample,-sample]);
                    }
                }
            }
        }
    }
}
