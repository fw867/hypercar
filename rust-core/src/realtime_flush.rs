use std::time::{Duration, Instant};
use crate::audio_pacing::StreamId;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct Cut {
    pub stream: StreamId,
    pub grant: u64,
    pub playback_generation: u64,
    pub playback_boundary: bool,
    pub seq: u16,
    pub ts: u32,
    pub issued: Instant,
}

pub(crate) const MAX_QUEUE_AGE: Duration = Duration::from_millis(150);

pub(crate) fn severe_gap(previous_end: u32, next: u32, rate: u32) -> bool {
    let frames = next.wrapping_sub(previous_end);
    rate > 0 && frames < (1 << 31) && u64::from(frames) * 5 >= u64::from(rate)
}

pub(crate) fn reported_position(header: &str) -> Option<u32> {
    header.split(';').find_map(|field| {
        let (key, value) = field.trim().split_once('=')?;
        if key == "rtptime" { value.trim().parse().ok() } else { None }
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn distinguishes_large_forward_gaps_from_recovery_and_backward_positions() {
        assert!(!severe_gap(1000, 3880, 48_000));
        assert!(severe_gap(1000, 10600, 48_000));
        assert!(!severe_gap(10600, 1000, 48_000));
        let before = u32::MAX - 100;
        assert!(severe_gap(before, before.wrapping_add(10_000), 48_000));
    }
}
