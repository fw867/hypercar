//! Internal key messages, not wire usages. Siri actions: prewarm=1, down=2, up=3.
pub mod system;
pub const HID_UP: u32 = 0x100cf;
pub const RESET: u32 = 0x20000;

pub(crate) fn siri_action(command: &crate::bplist::Value) -> Option<i64> {
    // A present params.siriAction is authoritative even if malformed. Never
    // turn an invalid nested release into a top-level button press.
    let value = command.get("params").and_then(|p| p.get("siriAction"))
        .or_else(|| command.get("siriAction"))?;
    match value.as_str().map(str::trim) {
        Some("1") => Some(1),
        Some("2") => Some(2),
        Some("3") => Some(3),
        _ => value.as_int().filter(|action| (1..=3).contains(action)),
    }
}

pub fn message(action: i64) -> Option<u32> { match action {1..=3=>Some(0x20000+action as u32),_=>None} }
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Source { RequestSiri, AirPlayHid, BluetoothIap2, WifiIap2 }

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct Event {
    pub source: Source,
    pub action: u8,
}

pub fn event(key: u32) -> Option<Event> {
    let (source, action) = match key {
        0xcf => (Source::AirPlayHid, 2),
        HID_UP => (Source::AirPlayHid, 3),
        0x20001..=0x20003 => (Source::RequestSiri, key - 0x20000),
        0x20012..=0x20013 => (Source::BluetoothIap2, key - 0x20010),
        0x20022..=0x20023 => (Source::WifiIap2, key - 0x20020),
        _ => return None,
    };
    Some(Event { source, action: action as u8 })
}

#[derive(Clone, Copy)]
pub(super) struct Press {
    pub first: bool,
    pub prewarmed_at: Option<u64>,
}

const STALE_PRESS_MS: u64 = 15_000;
const LATE_OTHER_SOURCE_MS: u64 = 120;

#[derive(Default)]
pub(super) struct PressTracker {
    down: u8,
    seen: u8,
    started_at: Option<u64>,
    released: Option<(u64, u8)>,
    prewarmed_at: Option<u64>,
}

impl PressTracker {
    pub fn expire(&mut self, now: u64) {
        if self.started_at.is_some_and(|at| now.saturating_sub(at) >= STALE_PRESS_MS) {
            self.down = 0;
            self.seen = 0;
            self.started_at = None;
            self.released = None;
        }
        if self.prewarmed_at.is_some_and(|at| now.saturating_sub(at) >= STALE_PRESS_MS) {
            self.prewarmed_at = None;
        }
    }

    pub fn held(&self) -> bool { self.down != 0 }

    pub fn receive(&mut self, event: Event, now: u64) -> Option<Press> {
        self.expire(now);
        let bit = 1 << event.source as u8;
        match event.action {
            1 if event.source == Source::RequestSiri => {
                if self.seen & bit == 0 { self.prewarmed_at.get_or_insert(now); }
                None
            }
            2 => {
                let prewarmed_at = if event.source == Source::RequestSiri { self.prewarmed_at.take() } else { None };
                if self.seen & bit != 0 { return None; }
                let first = !self.held();
                if first {
                    // The other transport can deliver the same physical press after the first
                    // transport has already delivered its release. A fresh press on a known
                    // source, or a new explicitly prewarmed press, can still start immediately.
                    if self.released.is_some_and(|(at, sources)| {
                        sources & bit == 0 && now.saturating_sub(at) <= LATE_OTHER_SOURCE_MS &&
                            prewarmed_at.is_none_or(|start| start <= at)
                    }) {
                        return None;
                    }
                    self.started_at = Some(now);
                    self.released = None;
                }
                self.down |= bit;
                self.seen |= bit;
                Some(Press { first, prewarmed_at })
            }
            3 => {
                if event.source == Source::RequestSiri { self.prewarmed_at = None; }
                if self.down & bit != 0 {
                    self.down &= !bit;
                    if !self.held() {
                        self.released = Some((now, self.seen));
                        self.seen = 0;
                        self.started_at = None;
                    }
                }
                None
            }
            _ => None,
        }
    }
}

#[derive(Default)]
pub struct VoiceKey(PressTracker);

impl VoiceKey {
    pub fn reset(&mut self) { self.0 = PressTracker::default(); }
    pub fn receive(&mut self, event: Event, now: u64) -> bool {
        self.0.receive(event, now).is_some_and(|press| press.first)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn prewarm_and_duplicate_down_never_launch_twice() {
        let mut key = VoiceKey::default();
        let siri = |action| event(message(action).unwrap()).unwrap();
        assert!(!key.receive(siri(1), 0));
        assert!(key.receive(siri(2), 10));
        assert!(!key.receive(siri(2), 30));
        assert!(!key.receive(siri(3), 300));
        assert!(!key.receive(siri(3), 301));
        assert!(key.receive(siri(2), 400));
    }

    #[test]
    fn delayed_other_source_does_not_retrigger_but_next_press_does() {
        let mut key = VoiceKey::default();
        let siri = |action| event(message(action).unwrap()).unwrap();
        let hid_down = event(0xcf).unwrap();
        let hid_up = event(HID_UP).unwrap();
        assert!(key.receive(siri(2), 0));
        assert!(!key.receive(siri(3), 100));
        assert!(!key.receive(hid_down, 140));
        assert!(!key.receive(hid_up, 150));
        assert!(key.receive(siri(2), 160));
        assert!(!key.receive(siri(3), 200));
        assert!(key.receive(hid_down, 321));
    }

    #[test]
    fn expired_or_reset_press_does_not_hold_the_next_session() {
        let mut key = VoiceKey::default();
        let siri = |action| event(message(action).unwrap()).unwrap();
        assert!(key.receive(siri(2), 0));
        assert!(key.receive(event(0xcf).unwrap(), 15_001));
        key.reset();
        assert!(!key.receive(siri(3), 18_000));
        assert!(key.receive(siri(2), 18_010));
        for invalid in [i64::MIN, -1, 0, 4, i64::MAX] { assert_eq!(message(invalid), None); }
    }
}

/// Generation-scoped iAP2 input into the existing AirPlay voice queue.
pub struct Input {
    pub token: u64,
    sender: tokio::sync::mpsc::UnboundedSender<crate::media_key::QueuedKey>,
}
impl Input {
    pub fn new(sender: tokio::sync::mpsc::UnboundedSender<crate::media_key::QueuedKey>) -> Self {
        static NEXT: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(1);
        Self { token: NEXT.fetch_add(1, std::sync::atomic::Ordering::Relaxed), sender }
    }
    pub fn send(&self, token: u64, action: i32, wifi: bool) -> bool {
        let base = if wifi { 0x20020 } else { 0x20010 };
        token == self.token && matches!(action, 2 | 3) &&
            self.sender.send((base + action as u32).into()).is_ok()
    }
    pub fn send_skip(&self, token: u64, usage: u32, wifi: bool, at: std::time::Instant,
                     guard: Option<jni::objects::GlobalRef>) -> bool {
        use crate::media_key::skip::{hard_key, Source};
        if token != self.token || hard_key(usage).is_none() { return false; }
        let mut key = crate::media_key::QueuedKey::from(usage).at(at);
        key.source = if wifi { Source::Wifi } else { Source::Bluetooth };
        key.track_guard = guard;
        self.sender.send(key).is_ok()
    }
    /// Generation-scoped CarWith-only phone control fallback (e.g. BMW ID8.5 iAP2 AcceptCall/EndCall).
    pub fn send_carwith_phone(&self, token: u64, usage: u32) -> bool {
        let key = match usage {
            crate::consumer_hid::PHONE_HOOK => crate::consumer_hid::CARWITH_PHONE_HOOK,
            crate::consumer_hid::PHONE_DROP => crate::consumer_hid::CARWITH_PHONE_DROP,
            _ => return false,
        };
        token == self.token && self.sender.send(key.into()).is_ok()
    }
}

#[cfg(test)]
mod input_tests {
    use super::*;
    #[test]
    fn track_keys_keep_transport_and_reject_stale_or_non_skip_input() {
        use crate::media_key::skip::Source;
        let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel();
        let input = Input::new(tx);
        let at = std::time::Instant::now();
        assert!(!input.send_skip(input.token + 1, 0xb5, false, at, None));
        assert!(!input.send_skip(input.token, 0xcd, true, at, None));
        for (usage, wifi, source) in [(0xb5, true, Source::Wifi), (0xb6, false, Source::Bluetooth)] {
            assert!(input.send_skip(input.token, usage, wifi, at, None));
            let key = rx.try_recv().unwrap();
            assert!(key.track_guard.is_none());
            assert_eq!((key.usage, key.source, key.received_at), (usage, source, at));
        }
        assert!(rx.try_recv().is_err());
    }
    #[test]
    fn releasing_one_source_does_not_unlock_another() {
        let mut voice = VoiceKey::default();
        assert!(voice.receive(event(0xcf).unwrap(), 0));
        assert!(!voice.receive(event(message(2).unwrap()).unwrap(), 10));
        assert!(!voice.receive(event(HID_UP).unwrap(), 20));
        assert!(!voice.receive(event(message(2).unwrap()).unwrap(), 30));
        assert!(!voice.receive(event(message(3).unwrap()).unwrap(), 40));
        assert!(voice.receive(event(message(2).unwrap()).unwrap(), 60));
    }

    #[test] fn iap2_and_airplay_share_deduplication_and_stale_engines_cannot_inject() {
        let (tx,mut rx)=tokio::sync::mpsc::unbounded_channel();
        let input=Input::new(tx.clone());let next=Input::new(tx.clone());
        assert!(!next.send(input.token,2,false));
        for action in [-1,0,1,4] {assert!(!input.send(input.token,action,false));}
        assert!(rx.try_recv().is_err());
        assert!(input.send(input.token,2,false));
        tx.send(message(2).unwrap().into()).unwrap(); // same press via requestSiri
        assert!(input.send(input.token,3,false));
        tx.send(message(3).unwrap().into()).unwrap();
        assert!(input.send(input.token,2,false));
        let mut voice=VoiceKey::default();let mut starts=0;
        while let Ok(key)=rx.try_recv(){if voice.receive(event(key.usage).unwrap(),100){starts+=1;}}
        assert_eq!(starts,2);
        drop(rx);assert!(!input.send(input.token,3,false));
    }

    #[test]
    fn bluetooth_iap2_release_leaves_wifi_iap2_held() {
        let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel();
        let input = Input::new(tx);
        let mut voice = VoiceKey::default();
        assert!(input.send(input.token, 2, true));
        assert!(input.send(input.token, 3, false));
        assert!(input.send(input.token, 2, true));
        assert!(input.send(input.token, 3, true));
        assert!(input.send(input.token, 2, true));
        let accepted: Vec<_> = std::iter::from_fn(|| rx.try_recv().ok().and_then(|key| event(key.usage)))
            .enumerate().map(|(i, edge)| voice.receive(edge, i as u64)).collect();
        assert_eq!(accepted, [true, false, false, false, true]);
    }

    #[test]
    fn carwith_phone_fallback_checks_token_and_usage() {
        let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel();
        let input = Input::new(tx.clone());
        let other = Input::new(tx);
        assert!(!other.send_carwith_phone(input.token, crate::consumer_hid::PHONE_HOOK));
        assert!(!input.send_carwith_phone(input.token, 0xb5));
        assert!(rx.try_recv().is_err());
        assert!(input.send_carwith_phone(input.token, crate::consumer_hid::PHONE_HOOK));
        assert!(input.send_carwith_phone(input.token, crate::consumer_hid::PHONE_DROP));
        assert_eq!(rx.try_recv().unwrap().usage, crate::consumer_hid::CARWITH_PHONE_HOOK);
        assert_eq!(rx.try_recv().unwrap().usage, crate::consumer_hid::CARWITH_PHONE_DROP);
    }
}
