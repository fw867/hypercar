use std::collections::VecDeque;
use std::time::{Duration, Instant};

#[derive(Clone, Copy, Debug, PartialEq)]
pub(crate) enum Source { Hid, Bluetooth, Wifi }

// Android System.nanoTime and timing::monotonic_nanos share CLOCK_MONOTONIC.
// Keep the HID receipt time even if iAP2 had to defer a report until authentication.
pub(crate) fn receipt(at: u64, now: u64, instant: Instant) -> Option<Instant> {
    let age = Duration::from_nanos(now.checked_sub(at)?);
    if at == 0 || age >= Duration::from_secs(1) { return None; }
    instant.checked_sub(age)
}

pub(crate) fn hard_key(usage: u32) -> Option<u64> {
    match usage {
        0xb6 => Some(15),
        0xb5 => Some(16),
        _ => None,
    }
}

// Receiver reports have no common press ID. Match each transport once to the
// oldest compatible press, without extending its window or swallowing repeats.
#[derive(Default)]
pub(crate) struct Edges(VecDeque<Press>);

struct Press {
    code: u64,
    first: Instant,
    last: Instant,
    seen: u8,
}

impl Edges {
    pub(crate) fn duplicate(&mut self, key: u64, at: Instant, source: Source) -> bool {
        let bit = 1 << source as u8;
        // HID and iAP2 can be serviced out of timestamp order. Keep bounded
        // history and require all reports of a press to fit a single window.
        for press in &mut self.0 {
            if press.code != key || press.seen & bit != 0 { continue; }
            let first = press.first.min(at);
            let last = press.last.max(at);
            if last.duration_since(first) <= Duration::from_millis(60) {
                press.first = first;
                press.last = last;
                press.seen |= bit;
                return true;
            }
        }
        if self.0.len() == 8 { self.0.pop_front(); }
        self.0.push_back(Press { code: key, first: at, last: at, seen: bit });
        false
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use Source::*;

    #[test]
    fn original_receipt_survives_deferral_but_rejects_invalid_and_expired_reports() {
        let instant = Instant::now();
        let now = 2_000_000_000;
        assert_eq!(receipt(now - 70_000_000, now, instant), Some(instant - Duration::from_millis(70)));
        for at in [0, now + 1, now - 1_000_000_000, u64::MAX] {
            assert_eq!(receipt(at, now, instant), None);
        }
    }

    #[test]
    fn only_discrete_skips_use_seek_hard_keys() {
        assert_eq!(hard_key(0xb5), Some(16));
        assert_eq!(hard_key(0xb6), Some(15));
        for other in [0xcd, 0xb0, 0xb1, 0xb3, 0xb4, 0xcf, 0x100b5, 0xb0020] {
            assert_eq!(hard_key(other), None);
        }
    }

    #[test]
    fn late_mirror_survives_a_newer_press_without_extending_the_old_window() {
        let mut edges = Edges::default();
        let start = Instant::now();
        let mut press = |ms, source| edges.duplicate(16, start + Duration::from_millis(ms), source);
        assert!(!press(0, Bluetooth));
        assert!(!press(100, Bluetooth));
        assert!(press(5, Hid), "late HID mirror must still match the first press");
        assert!(press(105, Hid));
        assert!(!press(255, Hid));
        assert!(press(205, Wifi));
        assert!(!press(290, Bluetooth), "a third report must fit the entire 60 ms window");
        assert!(press(295, Hid));
    }

    #[test]
    fn mirrors_pair_per_press_direction_and_transport() {
        let mut edges = Edges::default();
        let start = Instant::now();
        let mut duplicate = |key, ms, source| edges.duplicate(key, start + Duration::from_millis(ms), source);
        assert!(!duplicate(16, 0, Hid));
        assert!(!duplicate(16, 10, Hid));
        assert!(duplicate(16, 15, Bluetooth));
        assert!(duplicate(16, 16, Bluetooth));
        assert!(!duplicate(15, 20, Wifi));
        assert!(duplicate(15, 18, Hid));
        assert!(duplicate(16, 60, Wifi));
        assert!(duplicate(16, 61, Wifi));
        assert!(!duplicate(16, 71, Bluetooth));
        assert!(!duplicate(16, 140, Hid));
    }
}
