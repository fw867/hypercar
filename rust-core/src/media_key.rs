//! Capture local call, playback and scan targets before waiting behind other engine input.
pub(crate) mod skip;

pub(crate) struct QueuedKey<T = jni::objects::GlobalRef> {
    pub usage: u32,
    pub source: skip::Source,
    pub received_at: std::time::Instant,
    // iAP2 may restart while the AirPlay engine and CarLife connection survive.
    pub track_guard: Option<T>,
    pub dialer_guard: Option<T>,
    gateway_phone: bool,
    prepared: Option<Option<T>>,
}

impl<T> From<u32> for QueuedKey<T> {
    fn from(usage: u32) -> Self { Self { usage, source: skip::Source::Hid, received_at: std::time::Instant::now(), track_guard: None, dialer_guard: None, gateway_phone: false, prepared: None } }
}

impl<T> QueuedKey<T> {
    pub fn receive(usage: u32, local_phone: bool, prepare: impl FnOnce(u32) -> Option<T>) -> Self {
        let needs_target = matches!(usage, 0xb0 | 0xb1 | 0xb9 | 0xcd | 0xb3 | 0xb4 | crate::consumer_hid::PAUSE_NO_TOGGLE) ||
            (local_phone && crate::consumer_hid::is_phone_key(usage));
        let mut key = Self::from(usage);
        key.prepared = needs_target.then(|| prepare(usage));
        key
    }

    // Only a positively identified Car+ target may bypass the native hard key.
    pub fn with_phone_target(mut self, prepare: impl FnOnce(u32) -> Option<T>) -> Self {
        if self.prepared.is_none() && crate::consumer_hid::is_phone_key(self.usage) {
            if let Some(action) = prepare(self.usage) {
                self.prepared = Some(Some(action));
                self.gateway_phone = true;
            }
        }
        self
    }

    pub fn has_phone_target(&self) -> bool {
        self.gateway_phone
    }

    pub fn at(mut self, received_at: std::time::Instant) -> Self {
        self.received_at = received_at;
        self
    }

    pub fn dispatch(self, raw: impl FnOnce(u32), prepared: impl FnOnce(T)) {
        match self.prepared {
            Some(Some(action)) => prepared(action),
            Some(None) => {}, // Failed receipt capture must not bind to a newer call later.
            None => raw(self.usage),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn phone_playback_and_scan_capture_before_queue_and_never_rebind_on_delivery() {
        for usage in [0xb0020, 0xb0026, 0xb3, 0xb4, 0xb0, 0xb1, 0xb9, 0xcd, crate::consumer_hid::PAUSE_NO_TOGGLE] {
            let queued = QueuedKey::receive(usage, true, |_| Some("original-target"));
            queued.dispatch(|_| panic!("late target capture"), |target| assert_eq!(target, "original-target"));
            QueuedKey::<()>::receive(usage, true, |_| None)
                .dispatch(|_| panic!("unguarded fallback"), |_| panic!("missing action"));
        }
    }

    #[test]
    fn only_claimed_gateway_phone_actions_replace_the_native_key() {
        for usage in [0xb0020, 0xb0026] {
            let key = QueuedKey::receive(usage, false, |_| None).with_phone_target(|_| Some(7));
            assert!(key.has_phone_target());
            key.dispatch(|_| panic!("duplicate native key"), |action| assert_eq!(action, 7));
            let raw = QueuedKey::<()>::from(usage).with_phone_target(|_| None);
            assert!(!raw.has_phone_target());
            raw.dispatch(|v| assert_eq!(v, usage), |_| panic!("unexpected target"));
            let local = QueuedKey::receive(usage, true, |_| Some(1))
                .with_phone_target(|_| panic!("self-rendered call already captured"));
            assert!(!local.has_phone_target());
            local.dispatch(|_| panic!("local action lost"), |v| assert_eq!(v, 1));
        }
        for usage in [0xcf, 0xb5, crate::consumer_hid::CARWITH_PHONE_DROP] {
            let key = QueuedKey::<()>::from(usage).with_phone_target(|_| panic!("not a HID phone button"));
            assert!(!key.has_phone_target());
        }
    }

    #[test]
    fn native_carwith_phone_voice_console_and_release_keep_existing_routing() {
        for (usage, local) in [(0xb0020, false), (0xb0026, false), (0xcf, true),
            (0x20002, true), (0x100b3, true), (0x100b4, true), (0xb5, true)] {
            QueuedKey::<()>::receive(usage, local, |_| panic!("must keep native route"))
                .dispatch(|actual| assert_eq!(actual, usage), |_| panic!("unexpected preparation"));
        }
    }
}
