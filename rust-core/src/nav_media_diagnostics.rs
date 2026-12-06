//! Read-only main-media observations after an acknowledged BMW AltAudio teardown.

#[cfg(test)]
mod tests {
    use super::*;

    fn scope() -> Scope {
        Scope {
            rtsp: 1, stream: 23, kind: 102, rate: 48_000, generation: 4,
            owned: true, paused: false, source_epoch: 5, setup: std::time::Instant::now(),
        }
    }

    fn marker() -> NavigationTeardown {
        let modes = Arc::new(Mutex::new(Modes::default()));
        NavigationTeardown {
            target: ClockTarget { rtsp: 1, stream_id: 23, stream_type: 102, rate: 48_000 },
            generation: 4, prompt: 7, call: CallFence::capture(&modes).unwrap(), ack_ns: 1_000, cseq: Some(21),
        }
    }

    #[test]
    fn nav_media_window_keeps_only_post_teardown_input_and_feedback() {
        let scope = scope();
        let mut window = MediaProbe::open(marker(), Some(scope), 50, Some(7), 1_001).unwrap();
        window.observe_input(999, None, &10_000i16.to_le_bytes());
        window.observe_input(1_001, Some(999), &10_000i16.to_le_bytes());
        window.observe_input(1_000, Some(1_000), &0i16.to_le_bytes());
        window.observe_input(window.deadline_ns(), None, &10_000i16.to_le_bytes());
        let reading = |sample, request_ns, mono_ns| ReceiverReading { sample, request_ns, mono_ns };
        window.observe_feedback(Some(reading(777, 999, 1_001)));
        window.observe_feedback(Some(reading(54, 1_001, 1_005)));
        window.observe_feedback(Some(reading(98, 1_100, 1_105)));
        window.observe_feedback(Some(reading(55, 1_002, 1_006)));
        window.observe_feedback(Some(reading(100, 1_200, window.deadline_ns() + 1)));
        let report = window.report(Some("decoded_nonzero"));
        assert!(report.contains("mediaSamples=1 mediaNonzero=0"));
        assert!(report.contains("feedbackFirstSample=54 feedbackLastSample=98"));
        assert!(report.contains("navTeardownCSeq=Some(21)"));
        assert!(report.contains("aac=decoded_nonzero"));
    }

    #[test]
    fn nav_media_window_rejects_changed_stream_owner_source_and_new_prompt() {
        let scope = scope();
        assert!(MediaProbe::open(marker(), Some(scope), 1_001, None, 1_010).is_none());
        assert!(MediaProbe::open(marker(), Some(scope), 50, Some(8), 1_010).is_none());
        assert!(MediaProbe::open(marker(), None, 50, None, 1_010).is_none());
        let window = MediaProbe::open(marker(), Some(scope), 50, None, 1_010).unwrap();
        for changed in [
            Scope { rtsp: 2, ..scope }, Scope { stream: 24, ..scope }, Scope { generation: 5, ..scope },
            Scope { owned: false, ..scope }, Scope { paused: true, ..scope }, Scope { source_epoch: 6, ..scope },
        ] {
            assert!(!window.is_current(Some(changed), None));
        }
        assert!(!window.is_current(Some(scope), Some(8)));
        assert!(window.is_current(Some(scope), Some(7)));
    }

    #[test]
    fn nav_media_window_rejects_call_that_started_and_ended_without_changing_the_stream() {
        let marker = marker();
        let modes = marker.call.modes.clone();
        let advance_call = || {
            let mut modes = modes.lock();
            modes.set_phone_entity(2);
            modes.set_phone_entity(0);
        };
        let window = MediaProbe::open(marker.clone(), Some(scope()), 50, Some(7), 1_010).unwrap();
        advance_call();
        assert!(!window.call_current());
        assert!(MediaProbe::open(marker, Some(scope()), 50, Some(7), 1_010).is_none());
    }
}
use parking_lot::Mutex;
use std::sync::Arc;
use crate::{
    audio_clock::{ReceiverReading, Scope},
    audio_diagnostics::ClockTarget,
    audio_levels::PcmLevel,
    modes::Modes,
};

// Cover two regular /feedback requests and give the background AAC decoder time.
const WINDOW_NS: u64 = 2_750_000_000;
const MAX_INPUT_BYTES: usize = 1_048_576;

#[derive(Clone)]
pub(crate) struct CallFence {
    modes: Arc<Mutex<Modes>>,
    epochs: (u64, u64),
}

impl CallFence {
    pub(crate) fn capture(modes: &Arc<Mutex<Modes>>) -> Option<Self> {
        let state = modes.try_lock()?;
        (state.phone_entity() == 0).then(|| Self { modes: modes.clone(), epochs: state.call_audio_epochs() })
    }

    fn is_current(&self) -> bool {
        self.modes.try_lock().is_some_and(|state| state.phone_entity() == 0 && state.call_audio_epochs() == self.epochs)
    }
}

#[derive(Clone)]
pub(crate) struct NavigationTeardown {
    pub target: ClockTarget,
    pub generation: u64,
    pub prompt: u64,
    pub call: CallFence,
    pub ack_ns: u64,
    pub cseq: Option<i32>,
}

pub(crate) struct MediaProbe {
    marker: NavigationTeardown,
    scope: Scope,
    input: PcmLevel,
    observed_bytes: usize,
    first_feedback: Option<ReceiverReading>,
    last_feedback: Option<ReceiverReading>,
    feedback_replies: u32,
}

impl MediaProbe {
    pub(crate) fn open(marker: NavigationTeardown, scope: Option<Scope>, source_changed_ns: u64,
        pending_prompt: Option<u64>, now_ns: u64) -> Option<Self> {
        let scope = scope?;
        if !scope.owned || scope.paused || !matches!(scope.kind, 100 | 102) || !marker.call.is_current()
            || marker.target != (ClockTarget { rtsp: scope.rtsp, stream_id: scope.stream, stream_type: scope.kind, rate: scope.rate })
            || marker.generation != scope.generation || source_changed_ns > marker.ack_ns
            || pending_prompt.is_some_and(|prompt| prompt != marker.prompt)
            || !(marker.ack_ns..marker.ack_ns.saturating_add(WINDOW_NS)).contains(&now_ns)
        {
            return None;
        }
        Some(Self { marker, scope, input: PcmLevel::default(), observed_bytes: 0, first_feedback: None, last_feedback: None, feedback_replies: 0 })
    }

    pub(crate) fn is_current(&self, scope: Option<Scope>, pending_prompt: Option<u64>) -> bool {
        scope == Some(self.scope) && pending_prompt.is_none_or(|prompt| prompt == self.marker.prompt)
    }

    pub(crate) fn call_current(&self) -> bool { self.marker.call.is_current() }

    pub(crate) fn ack_ns(&self) -> u64 { self.marker.ack_ns }

    pub(crate) fn generation(&self) -> u64 { self.scope.generation }

    pub(crate) fn deadline_ns(&self) -> u64 { self.marker.ack_ns.saturating_add(WINDOW_NS) }

    pub(crate) fn observe_input(&mut self, received_ns: u64, capture_ns: Option<u64>, pcm: &[u8]) {
        let window = self.ack_ns()..self.deadline_ns();
        if !window.contains(&received_ns) || capture_ns.is_some_and(|capture| !window.contains(&capture)) { return; }
        let count = pcm.len().min(MAX_INPUT_BYTES - self.observed_bytes) & !1;
        self.input.observe_le(&pcm[..count]);
        self.observed_bytes += count;
    }

    pub(crate) fn observe_feedback(&mut self, reading: Option<ReceiverReading>) {
        let Some(reading) = reading else { return; };
        if reading.request_ns < self.ack_ns() || reading.mono_ns >= self.deadline_ns()
            || self.last_feedback.is_some_and(|last| reading.request_ns <= last.request_ns)
        {
            return;
        }
        self.first_feedback.get_or_insert(reading);
        self.last_feedback = Some(reading);
        self.feedback_replies += 1;
    }

    pub(crate) fn report(mut self, aac: Option<&str>) -> String {
        let feedback = match (self.first_feedback, self.last_feedback) {
            (Some(first), Some(last)) => format!(
                "feedbackFirstSample={} feedbackLastSample={} feedbackFirstMonoNs={} feedbackLastMonoNs={} feedbackFirstRequestNs={} feedbackLastRequestNs={}",
                first.sample, last.sample, first.mono_ns, last.mono_ns, first.request_ns, last.request_ns),
            _ => "feedback=unavailable".to_owned(),
        };
        let aac = if self.scope.kind == 102 { aac.unwrap_or("unavailable") } else { "not_applicable" };
        format!("NAV-MEDIA: RTSP#{} stream={} type={} generation={} sourceEpoch={} navTeardownCSeq={:?} navTeardownNs={} endNs={} {} feedbackReplies={} {feedback} aac={aac} receiver_audio=unknown",
            self.scope.rtsp, self.scope.stream, self.scope.kind, self.scope.generation, self.scope.source_epoch,
            self.marker.cseq, self.ack_ns(), self.deadline_ns(), self.input.take_report("media"), self.feedback_replies)
    }
}

