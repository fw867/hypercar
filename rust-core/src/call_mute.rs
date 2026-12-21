//! Opt-in PSTN fallback for receivers which omit the telephony control port.
//! Evidence is scoped to one offer. It cannot prove acoustic playback.
use std::time::Duration;
use std::sync::{Arc, Weak};
use parking_lot::Mutex;
use crate::bplist::{self, Value};

const FLOW_GAP: Duration = Duration::from_millis(350);
const FEEDBACK_GAP: Duration = Duration::from_millis(1800);

// A receiver can reuse a stream ID. A feedback request must still belong to
// the exact offer that was live when the request was queued.
#[derive(Default)]
pub(crate) struct FeedbackTarget(Mutex<Weak<Mutex<CallMute>>>);

impl FeedbackTarget {
    pub(crate) fn bind(&self, state: &Arc<Mutex<CallMute>>) {
        *self.0.lock() = Arc::downgrade(state);
    }

    pub(crate) fn snapshot(&self) -> Option<Weak<Mutex<CallMute>>> {
        let active = self.0.lock();
        (active.strong_count() != 0).then(|| active.clone())
    }

    pub(crate) fn current(&self, request: &Weak<Mutex<CallMute>>) -> Option<Arc<Mutex<CallMute>>> {
        let active = self.0.lock();
        if !active.ptr_eq(request) { return None; }
        active.upgrade()
    }
}

pub(crate) fn eligible(enabled: bool, echoed_id: bool, port: Option<u16>, declared: bool) -> bool {
    enabled && echoed_id && port.is_none() && !declared
}

#[derive(Default)]
struct Flow {
    since: Duration,
    last: Option<Duration>,
}

impl Flow {
    fn push(&mut self, now: Duration) {
        if !self.fresh(now) { self.since = now; }
        self.last = Some(now);
    }

    fn fresh(&self, now: Duration) -> bool {
        self.last.is_some_and(|at| now.saturating_sub(at) <= FLOW_GAP)
    }
}

pub(crate) struct CallMute {
    id: i64,
    rate: u32,
    format: i64,
    tx: Flow,
    rx: Flow,
    clock: Option<(Duration, u32)>,
    advances: u8,
    issued: Option<Duration>,
    stopped: bool,
}

impl CallMute {
    pub(crate) fn new(id: i64, rate: u32, format: i64) -> Self {
        Self { id, rate, format, tx: Flow::default(), rx: Flow::default(), clock: None,
            advances: 0, issued: None, stopped: false }
    }

    fn reset(&mut self) {
        self.clock = None;
        self.advances = 0;
        if self.issued.is_some() && !self.stopped {
            self.stopped = true;
            crate::emit_log(&format!("CALL-AUDIO: compat stream={} evidence lost; expire handset mute", self.id));
        }
    }

    fn check(&mut self, now: Duration) {
        if !self.tx.fresh(now) || !self.rx.fresh(now) ||
            self.clock.is_some_and(|(at, _)| now >= at + FEEDBACK_GAP) {
            self.reset();
        }
    }

    pub(crate) fn sent(&mut self, now: Duration) {
        self.check(now);
        self.tx.push(now);
    }

    pub(crate) fn microphone(&mut self, now: Duration) -> Option<Duration> {
        self.check(now);
        self.rx.push(now);
        if self.stopped || self.advances < 2 ||
            self.issued.is_some_and(|last| now < last + Duration::from_millis(200)) { return None; }
        let until = (self.clock?.0 + FEEDBACK_GAP)
            .min(self.tx.last?.min(now) + Duration::from_millis(650));
        if until <= now + Duration::from_millis(100) { return None; }
        if self.issued.replace(now).is_none() {
            crate::emit_log(&format!("CALL-AUDIO: compat stream={} duplex active sampleTime advancing; temporary handset mute requested, playback unconfirmed", self.id));
        }
        Some(until)
    }

    pub(crate) fn observe(state: &parking_lot::Mutex<Self>, started: Duration, body: Option<&[u8]>) {
        // Parsing must not hold up the RTP tasks.
        let plist = body.filter(|b| b.len() <= 65536).and_then(|b| bplist::parse_rtsp(b).ok())
            .filter(|p| p.get("status").is_none_or(|s| s.as_int() == Some(0)));
        let rows = plist.as_ref().and_then(|p| p.get("streams")).and_then(Value::as_array);
        state.lock().feedback(started, crate::call_audio::receipt_clock(), rows.map_or(&[], Vec::as_slice));
    }

    fn feedback(&mut self, started: Duration, now: Duration, rows: &[Value]) {
        self.check(now);
        if self.stopped { return; }
        let sample = crate::audio_diagnostics::call_sample(rows, self.id, self.rate, self.format);
        let Some(sample) = sample.filter(|_| now.saturating_sub(started) <= Duration::from_millis(600)
            && self.tx.fresh(now) && self.rx.fresh(now)
            && self.tx.since.max(self.rx.since) <= started) else { return self.reset(); };
        if let Some((last, before)) = self.clock {
            let interval = started.saturating_sub(last);
            let delta = sample.wrapping_sub(before);
            let expected = interval.as_secs_f64() * f64::from(self.rate);
            if interval < Duration::from_millis(700) || interval >= FEEDBACK_GAP ||
                !(0.75 * expected..=1.25 * expected).contains(&f64::from(delta)) { return self.reset(); }
            self.advances = self.advances.saturating_add(1);
        }
        self.clock = Some((started, sample));
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::bplist::Value;

    fn ms(t: u64) -> Duration { Duration::from_millis(t) }

    fn row(id: i64, sample: i64) -> Value {
        Value::dict(vec![("type", Value::int(100)), ("streamConnectionID", Value::int(id)),
            ("sr", Value::int(24_000)), ("sampleTime", Value::int(sample))])
    }

    fn tick(state: &mut CallMute, t: u64) -> Option<Duration> {
        state.sent(ms(t));
        state.microphone(ms(t))
    }

    fn ready() -> CallMute {
        let mut state = CallMute::new(7, 24_000, 1 << 6);
        for t in (0..=3000).step_by(20) {
            assert_eq!(tick(&mut state, t), None);
            if t > 0 && t % 1000 == 0 {
                state.feedback(ms(t), ms(t), &[row(7, (t as i64 - 1000) * 24)]);
            }
        }
        state
    }

    #[test]
    fn only_explicit_opt_in_with_missing_port_and_echoed_id() {
        assert!(eligible(true, true, None, false));
        assert!(!eligible(false, true, None, false));
        assert!(!eligible(true, false, None, false));
        assert!(!eligible(true, true, Some(6001), true));
        assert!(!eligible(true, true, None, true)); // malformed/zero is not an omission
    }

    #[test]
    fn request_cannot_follow_a_new_call_even_with_the_same_stream_id() {
        let target = FeedbackTarget::default();
        assert!(target.snapshot().is_none());
        let first = Arc::new(Mutex::new(ready()));
        target.bind(&first);
        let old = target.snapshot().unwrap();
        let second = Arc::new(Mutex::new(CallMute::new(7, 24_000, 1 << 6)));
        target.bind(&second);
        assert!(target.current(&old).is_none());
        assert!(tick(&mut second.lock(), 3020).is_none());
        let current = target.snapshot().unwrap();
        assert!(Arc::ptr_eq(&second, &target.current(&current).unwrap()));
        drop(second);
        assert!(target.current(&current).is_none());
        assert!(target.snapshot().is_none());
    }

    #[test]
    fn uninterrupted_rtp_does_not_hold_mute_when_feedback_stops_and_returns() {
        let mut state = ready();
        let mut last = tick(&mut state, 3020).unwrap();
        for t in (3040..=9000).step_by(20) {
            if let Some(deadline) = tick(&mut state, t) {
                assert!(t < 4800);
                last = deadline;
            }
            if t >= 5000 && t % 1000 == 0 {
                state.feedback(ms(t), ms(t), &[row(7, (t as i64 - 1000) * 24)]);
            }
        }
        assert_eq!(last, ms(4800));
    }

    #[test]
    fn short_leases_require_live_duplex_and_two_advances_and_expire_on_loss() {
        let mut state = ready();
        let expiry = tick(&mut state, 3020).unwrap();
        assert!(expiry > ms(3020) && expiry <= ms(3670));
        for t in (3040..=5000).step_by(20) {
            if let Some(until) = tick(&mut state, t) { assert!(until <= ms(4800)); }
        }
        assert!(tick(&mut state, 5200).is_none());
        let mut state = ready();
        assert!(tick(&mut state, 3020).is_some());
        for t in (3040..=3900).step_by(20) { state.sent(ms(t)); }
        assert!(tick(&mut state, 3920).is_none());
        let mut state = ready();
        assert!(tick(&mut state, 3020).is_some());
        assert!(state.microphone(ms(3900)).is_none());
    }

    #[test]
    fn wrong_stale_ambiguous_or_stuck_feedback_cannot_renew() {
        for rows in [vec![], vec![row(8, 72000)], vec![row(7, 72000), row(7, 72000)],
                     vec![row(7, 48000)], vec![row(7, 47999)], vec![row(7, 500000)]] {
            let mut state = ready();
            for t in (3020..=4000).step_by(20) { tick(&mut state, t); }
            state.feedback(ms(4000), ms(4000), &rows);
            assert!(tick(&mut state, 4020).is_none());
        }
        let mut state = ready();
        for t in (3020..=4000).step_by(20) { tick(&mut state, t); }
        state.feedback(ms(3100), ms(4000), &[row(7, 72000)]);
        assert!(tick(&mut state, 4020).is_none());
    }

    #[test]
    fn estimated_dac_rate_still_requires_duplex_and_two_advances() {
        for (rate, bit) in [(16000, 4), (24000, 6), (44100, 11), (48000, 15)] {
            let mut state = CallMute::new(7, rate, 1 << bit);
            for t in (0..=3000).step_by(20) {
                assert!(tick(&mut state, t).is_none());
                if t > 0 && t % 1000 == 0 {
                    let sr = f64::from(rate) + if t == 2000 { -0.25 } else { 0.25 };
                    let stream = Value::dict(vec![("type", Value::int(100)), ("streamConnectionID", Value::int(7)),
                        ("sr", Value::real(sr)), ("sampleRate", Value::int(rate.into())), ("audioFormat", Value::int(1 << bit)),
                        ("sampleTime", Value::int((t as i64 / 1000 - 1) * i64::from(rate)))]);
                    state.feedback(ms(t), ms(t), &[stream]);
                }
            }
            assert!(tick(&mut state, 3020).is_some());
            assert!(state.microphone(ms(3500)).is_none());
        }
    }

    #[test]
    fn estimated_rate_cannot_hide_a_different_call_format_or_stalled_clock() {
        for wrong_format in [false, true] {
            let mut state = CallMute::new(7, 44_100, 1 << 11);
            for t in (0..=4000).step_by(20) {
                assert!(tick(&mut state, t).is_none());
                if t > 0 && t % 1000 == 0 {
                    let row = Value::dict(vec![("type", Value::int(100)), ("streamConnectionID", Value::int(7)),
                        ("audioFormat", Value::int(if wrong_format { 1 << 15 } else { 1 << 11 })),
                        ("sr", Value::real(44100.25)), ("sampleTime", Value::int(if wrong_format { t as i64 * 44 } else { 0 }))]);
                    state.feedback(ms(t), ms(t), &[row]);
                }
            }
        }
    }

    #[test]
    fn estimated_rate_tolerance_is_bounded_and_checks_each_alias() {
        for key in ["sr", "sampleRate"] {
            for (rate, ok) in [(23976.0, true), (24024.0, true), (23975.99, false), (24024.01, false),
                (f64::NAN, false), (f64::INFINITY, false), (0.0, false)] {
                let row = Value::dict(vec![("type", Value::int(100)), ("streamConnectionID", Value::int(7)),
                    (key, Value::real(rate)), ("sampleTime", Value::int(512))]);
                assert_eq!(crate::audio_diagnostics::call_sample(&[row], 7, 24000, 1 << 6).is_some(), ok, "{key} {rate}");
            }
        }
    }

    #[test]
    fn wrong_rate_or_media_cannot_confirm_the_call_and_late_feedback_cannot_rearm() {
        for (tag, value) in [("sampleRate", Value::int(48000)), ("audioType", Value::str("media")),
                             ("audioFormat", Value::int(1 << 29)), ("status", Value::int(1))] {
            let mut state = ready();
            for t in (3020..=4000).step_by(20) { tick(&mut state, t); }
            let stream = Value::dict(vec![("type", Value::int(100)), ("streamConnectionID", Value::int(7)),
                ("sr", Value::int(24000)), ("sampleTime", Value::int(72000)), (tag, value)]);
            state.feedback(ms(4000), ms(4000), &[stream]);
            for t in (4020..=8000).step_by(20) {
                assert!(tick(&mut state, t).is_none());
                if t % 1000 == 0 { state.feedback(ms(t), ms(t), &[row(7, t as i64 * 24)]); }
            }
        }
    }
}
