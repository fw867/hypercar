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

// Two confirmed skips can share a wire position before the next AAC unit.
// Charge the position at the first successful RTSP write, never on enqueue:
// a newer generation may withdraw the first request before it sends a byte.
pub(crate) fn write_prefix_once<T: Eq>(last: &parking_lot::Mutex<Option<T>>, point: T,
    write: &mut dyn FnMut() -> std::io::Result<usize>) -> Option<std::io::Result<usize>> {
    let mut last = last.lock();
    if last.as_ref() == Some(&point) { return None; }
    let result = write();
    if matches!(&result, Ok(n) if *n > 0) { *last = Some(point); }
    Some(result)
}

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
    fn same_prefix_is_only_spent_by_a_successful_write_on_that_grant() {
        let last = parking_lot::Mutex::new(None);
        let point = (1, 42, 1024);
        assert!(write_prefix_once(&last, point, &mut || Err(std::io::ErrorKind::WouldBlock.into())).unwrap().is_err());
        assert_eq!(write_prefix_once(&last, point, &mut || Ok(8)).unwrap().unwrap(), 8);
        assert!(write_prefix_once(&last, point, &mut || panic!("duplicate FLUSH")).is_none());
        assert!(write_prefix_once(&last, (1, 43, 2048), &mut || Ok(8)).is_some());
        assert!(write_prefix_once(&last, (2, 43, 2048), &mut || Ok(8)).is_some());
    }

    #[test]
    fn distinguishes_large_forward_gaps_from_recovery_and_backward_positions() {
        assert!(!severe_gap(1000, 3880, 48_000));
        assert!(severe_gap(1000, 10600, 48_000));
        assert!(!severe_gap(10600, 1000, 48_000));
        let before = u32::MAX - 100;
        assert!(severe_gap(before, before.wrapping_add(10_000), 48_000));
    }
}
