//! System CarLife+ phone-microphone voice key policy, independent of legacy sources.
use super::{Event, PressTracker};

#[derive(Default)]
pub struct SystemVoiceKey {
    press: PressTracker,
    pending: Option<u64>,
    lease: Option<u64>,
    triggered: bool,
}

impl SystemVoiceKey {
    pub fn reset(&mut self) { *self = Self::default(); }

    pub fn receive(&mut self, event: Event, now: u64, confirmed_bmw_prewarm: bool) -> Vec<u64> {
        // Once the hold deadline is reached, a release queued before the timer
        // wakes must still commit that press.
        let mut keys = self.advance(now);
        if let Some(press) = self.press.receive(event, now) {
            if press.first {
                self.triggered = false;
                self.pending = Some(press.prewarmed_at.unwrap_or(now).saturating_add(500));
            }
            // ID8.5's prewarm branch sends BUTTON_DOWN from the firmware's
            // long-press handler. A standalone BUTTON_DOWN can be a short press.
            if !self.triggered && confirmed_bmw_prewarm && press.prewarmed_at.is_some() {
                self.pending = Some(now);
            }
        } else if !self.press.held() {
            self.pending = None;
        }
        keys.extend(self.advance(now));
        keys
    }

    pub fn advance(&mut self, now: u64) -> Vec<u64> {
        self.press.expire(now);
        let mut keys = Vec::new();
        if self.lease.is_some_and(|at| now >= at) {
            self.lease = None;
            keys.push(0x22);
        }
        if !self.press.held() {
            self.pending = None;
        } else if self.pending.is_some_and(|at| now >= at) {
            self.pending = None;
            if self.lease.is_some() { keys.push(0x22); }
            keys.push(0x21);
            self.triggered = true;
            self.lease = Some(now.saturating_add(60_000));
        }
        keys
    }

    pub fn deadline(&self) -> Option<u64> {
        self.pending.into_iter().chain(self.lease).min()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::voice_key::{event, message, HID_UP};

    fn siri(action: i64) -> Event { event(message(action).unwrap()).unwrap() }

    fn legacy(key: &mut SystemVoiceKey, action: i64, now: u64) -> Vec<u64> {
        key.receive(siri(action), now, false)
    }
    #[test]
    fn short_press_is_ignored_and_hid_down_alone_can_hold() {
        let mut key=SystemVoiceKey::default();
        assert!(legacy(&mut key, 2, 0).is_empty());
        assert_eq!(key.deadline(),Some(500));
        assert!(legacy(&mut key, 3, 499).is_empty());
        assert!(key.advance(500).is_empty());
        legacy(&mut key, 2, 1000);
        assert!(key.advance(1499).is_empty());
        assert_eq!(key.advance(1500),vec![0x21]);
    }
    #[test]
    fn prewarm_and_duplicate_activation_do_not_restart_the_same_press() {
        let mut key=SystemVoiceKey::default();
        legacy(&mut key, 1, 0);assert_eq!(key.deadline(),None);
        legacy(&mut key, 2, 400);legacy(&mut key, 2, 450);
        assert_eq!(key.advance(500),vec![0x21]);
        assert!(legacy(&mut key, 2, 600).is_empty());
        assert!(legacy(&mut key, 3, 1000).is_empty());
        assert_eq!(key.deadline(),Some(60500));
    }
    #[test]
    fn another_hold_stops_previous_session_then_starts_in_order() {
        let mut key=SystemVoiceKey::default();
        legacy(&mut key, 2, 0);assert_eq!(key.advance(500),vec![0x21]);
        legacy(&mut key, 3, 600);legacy(&mut key, 2, 1000);
        assert_eq!(key.advance(1500),vec![0x22,0x21]);
        assert_eq!(key.deadline(),Some(61500));
        assert!(key.advance(60500).is_empty());
        assert_eq!(key.advance(61500),vec![0x22]);
        assert!(key.advance(62000).is_empty());
    }
    #[test]
    fn reset_discards_pending_and_old_leases() {
        let mut key=SystemVoiceKey::default();
        legacy(&mut key, 2, 0);key.reset();assert!(key.advance(500).is_empty());
        legacy(&mut key, 2, 1000);assert_eq!(key.advance(1500),vec![0x21]);
        key.reset();assert_eq!(key.deadline(),None);assert!(key.advance(61500).is_empty());
    }

    #[test]
    fn bmw_prewarmed_down_starts_before_immediate_release() {
        let mut key = SystemVoiceKey::default();
        assert!(key.receive(siri(1), 0, true).is_empty());
        assert_eq!(key.receive(siri(2), 160, true), vec![0x21]);
        assert!(key.receive(siri(3), 165, true).is_empty());
        let mut direct = SystemVoiceKey::default();
        assert!(direct.receive(siri(2), 0, true).is_empty());
        assert!(direct.receive(siri(3), 40, true).is_empty());
    }

    #[test]
    fn release_at_due_time_commits_only_its_own_hold() {
        let mut key = SystemVoiceKey::default();
        assert!(legacy(&mut key, 2, 0).is_empty());
        assert!(key.receive(event(HID_UP).unwrap(), 100, false).is_empty());
        assert_eq!(legacy(&mut key, 3, 500), vec![0x21]);
        assert!(legacy(&mut key, 3, 501).is_empty());
    }

    #[test]
    fn overlapping_hid_cannot_cancel_or_repeat_a_confirmed_siri_press() {
        let mut key = SystemVoiceKey::default();
        assert!(key.receive(siri(1), 0, true).is_empty());
        assert!(key.receive(event(0xcf).unwrap(), 50, true).is_empty());
        assert_eq!(key.receive(siri(2), 80, true), vec![0x21]);
        assert!(key.receive(event(HID_UP).unwrap(), 85, true).is_empty());
        assert!(key.receive(siri(2), 90, true).is_empty());
        assert!(key.receive(siri(3), 95, true).is_empty());
    }
}
