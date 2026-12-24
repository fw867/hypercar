use super::{watch, Duration, VideoSync};
use tokio::time::Instant;

#[derive(Default)]
pub(super) struct ListenerWait(Option<(u16, Instant)>);

impl ListenerWait {
    // Only a refused CMD before the very first seven-channel connection. Never
    // churn a partially opened set of sockets or accelerate a protocol fallback.
    pub(super) fn fast_carwith_cmd(dialect: super::CarLifeDialect, wait_for_display: bool,
        round: u64, elapsed: Duration, connected: usize, refused: bool) -> Option<Duration> {
        if dialect != super::CarLifeDialect::CarWithEncrypted41 || !wait_for_display ||
            round != 0 || connected != 0 || !refused { return None; }
        // One sleep in the serial dial loop, including the final boundary probe.
        let remaining = Duration::from_secs(2).saturating_sub(elapsed);
        (!remaining.is_zero()).then_some(remaining.min(Duration::from_millis(150)))
    }

    pub(super) fn interval(round: u64, elapsed: Duration) -> Duration {
        if round == 0 && elapsed < Duration::from_secs(30) {
            Duration::from_millis(250)
        } else {
            Duration::from_secs(1)
        }
    }

    pub(super) fn hint_due(&mut self, port: u16, now: Instant) -> bool {
        let (previous, since) = *self.0.get_or_insert((port, now));
        if previous != port {
            self.0 = Some((port, now));
            return false;
        }
        if now.duration_since(since) < Duration::from_secs(7) {
            return false;
        }
        self.0 = None;
        true
    }
}

// Only an explicit START arms this timer. A configured sync permanently disarms
// the epoch, even if a stationary map subsequently sends nothing for hours.
pub(super) struct SyncRetry {
    pub(super) sync: watch::Receiver<VideoSync>,
    pub(super) deadline: Instant,
    pub(super) delay: Duration,
    requested: bool,
}

impl SyncRetry {
    pub(super) fn new(sync: watch::Receiver<VideoSync>, delay: Duration, now: Instant) -> Self {
        Self { sync, deadline: now + delay, delay, requested: false }
    }

    // Late receiver metadata and START share one request and one backoff.
    pub(super) fn expedite(&mut self, now: Instant) {
        if !self.requested {
            self.deadline = now;
            self.delay = Duration::ZERO;
        }
    }

    pub(super) fn sent(&mut self, now: Instant) {
        self.requested = true;
        self.delay = (self.delay.max(Duration::from_secs(5)) * 2).min(Duration::from_secs(30));
        self.deadline = now + self.delay;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use super::super::ResetReason;

    #[test]
    fn only_cold_carwith_cmd_refusals_get_fast_retries() {
        use super::super::CarLifeDialect::*;
        let fast = |dialect, display, round, ms, opened, refused| ListenerWait::fast_carwith_cmd(
            dialect, display, round, Duration::from_millis(ms), opened, refused).is_some();
        let mut elapsed = Duration::ZERO;
        let mut probes = 0;
        while let Some(delay) = ListenerWait::fast_carwith_cmd(CarWithEncrypted41, true, 0, elapsed, 0, true) {
            assert!(!delay.is_zero() && delay <= Duration::from_millis(150));
            elapsed += delay;
            probes += 1;
        }
        assert_eq!((elapsed, probes), (Duration::from_secs(2), 14));
        assert!(fast(CarWithEncrypted41, true, 0, 1999, 0, true));
        assert!(!fast(CarWithEncrypted41, true, 0, 2000, 0, true));
        assert!(!fast(CarWithEncrypted41, false, 0, 0, 0, true)); // Yadea
        assert!(!fast(CarWithEncrypted41, true, 1, 0, 0, true));
        assert!(!fast(CarWithEncrypted41, true, 0, 0, 1, true));
        assert!(!fast(CarWithEncrypted41, true, 0, 0, 0, false));
        for dialect in [SystemAuto, SystemPlain30, SystemPlain32] {
            assert!(!fast(dialect, true, 0, 0, 0, true));
        }
    }

    #[test]
    fn listener_hint_uses_continuous_elapsed_time_and_fast_poll_is_bounded() {
        let mut wait = ListenerWait::default();
        let start = Instant::now();
        for i in 0..28 {
            assert!(!wait.hint_due(7240, start + Duration::from_millis(i * 250)));
        }
        assert!(wait.hint_due(7240, start + Duration::from_secs(7)));
        assert!(!wait.hint_due(7240, start + Duration::from_secs(8)));
        assert!(!wait.hint_due(7241, start + Duration::from_secs(15)));
        assert_eq!(ListenerWait::interval(0, Duration::from_millis(29999)), Duration::from_millis(250));
        assert_eq!(ListenerWait::interval(0, Duration::from_secs(30)), Duration::from_secs(1));
        assert_eq!(ListenerWait::interval(1, Duration::ZERO), Duration::from_secs(1));
    }

    #[test]
    fn late_rate_change_uses_existing_timer_and_cannot_repeat_a_sent_reset() {
        let (tx, rx) = watch::channel(VideoSync::Waiting);
        let start = Instant::now();
        let mut retry = SyncRetry::new(rx, Duration::from_secs(5), start);
        let earlier = start + Duration::from_secs(3);
        retry.expedite(earlier);
        assert_eq!(retry.deadline, earlier);
        retry.sent(earlier);
        retry.expedite(earlier + Duration::from_millis(1));
        assert_eq!(retry.deadline, earlier + Duration::from_secs(10));
        tx.send_replace(VideoSync::Ready);
        assert!(ResetReason::MissingFirstFrame(retry.sync).try_prefix(&mut || panic!("duplicate")).is_none());
    }

    #[test]
    fn sync_retry_backs_off_and_rechecks_static_picture_or_retirement_before_write() {
        for terminal in [VideoSync::Ready, VideoSync::Expired] {
            let (tx, rx) = watch::channel(VideoSync::Waiting);
            let mut now = Instant::now();
            let mut retry = SyncRetry::new(rx, Duration::from_secs(5), now);
            for secs in [5, 10, 20, 30, 30] {
                now += Duration::from_secs(secs);
                assert_eq!(retry.deadline, now);
                retry.sent(now);
            }
            let pending = ResetReason::MissingFirstFrame(retry.sync);
            assert!(pending.try_prefix(&mut || Ok(8)).is_some());
            tx.send_modify(|s| *s = terminal);
            assert!(pending.try_prefix(&mut || panic!("late reset")).is_none());
            assert!(!tx.send_if_modified(|s| s.finish(VideoSync::Waiting)));
        }
    }
}
