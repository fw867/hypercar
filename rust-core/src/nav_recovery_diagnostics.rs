use crate::{bplist::{self, Value}, rtsp::{RequestError, RtspMessage}};

const QUIET_NS: u64 = 60_000_000_000;
pub(crate) const FEEDBACK_QUEUE: usize = 4;

#[derive(Clone, Copy)]
pub(crate) struct Packet {
    pub(crate) stream: i64,
    pub(crate) rtp: u32,
    pub(crate) rate: u32,
    pub(crate) ns: u64,
}

pub(crate) struct Recovery {
    last: Option<Packet>,
    phone_epoch: u64,
    phone_active: bool,
    after_call: bool,
    before_call: Option<Packet>,
}

impl Recovery {
    pub(crate) fn new(phone_epoch: u64, phone_active: bool) -> Self {
        Self { last: None, phone_epoch, phone_active, after_call: false, before_call: None }
    }

    pub(crate) fn phone_changed(&mut self, epoch: u64, active: bool) {
        if self.phone_epoch == epoch { return; }
        if !self.phone_active { self.before_call = self.last; }
        self.phone_epoch = epoch;
        self.phone_active = active;
        self.after_call = !active;
    }

    pub(crate) fn written(&mut self, current: Packet, signal: bool) -> Option<Event> {
        let previous = self.last.replace(current);
        let gap_ns = previous.map(|packet| current.ns.saturating_sub(packet.ns));
        let after_quiet = gap_ns.is_some_and(|gap| gap > QUIET_NS);
        let after_call = signal && self.after_call;
        if !after_quiet && !after_call { return None; }
        let call_epoch = after_call.then_some(self.phone_epoch);
        let previous = if after_call && !after_quiet { self.before_call } else { previous };
        let call_baseline = after_call.then(|| self.before_call.take()).flatten();
        if after_call { self.after_call = false; }
        Some(Event { current, previous, gap_ns, after_quiet, call_epoch, call_baseline })
    }

    pub(crate) fn wants_signal(&self) -> bool { self.after_call }
}

#[derive(Clone, Copy)]
pub(crate) struct Event {
    pub(crate) current: Packet,
    previous: Option<Packet>,
    gap_ns: Option<u64>,
    after_quiet: bool,
    call_epoch: Option<u64>,
    call_baseline: Option<Packet>,
}

impl Event {
    fn quiet_ms(&self) -> Option<u64> {
        self.gap_ns.map(|gap| gap / 1_000_000)
    }

    pub(crate) fn rtp_delta(&self) -> Option<u32> { self.delta_from(self.previous) }

    fn delta_from(&self, packet: Option<Packet>) -> Option<u32> {
        let packet = packet?;
        (packet.stream == self.current.stream && packet.rate == self.current.rate)
            .then(|| self.current.rtp.wrapping_sub(packet.rtp))
    }

    pub(crate) fn lifecycle(&self) -> &'static str {
        self.lifecycle_from(self.previous)
    }

    fn lifecycle_from(&self, previous: Option<Packet>) -> &'static str {
        match previous {
            None => "first_setup",
            Some(packet) if packet.stream == self.current.stream => "reused",
            Some(_) => "rebuilt",
        }
    }

    pub(crate) fn log(&self, rtsp: u64, feedback: &str) {
        let current = self.current;
        crate::emit_log(&format!("NAV-RECOVERY: RTSP#{rtsp} type=101 streamConnectionID={} firstRtpMonoNs={} quietOver60s={} gapMs={:?} phoneCallEndEpoch={:?} previousStream={:?} lifecycle={} rate={} firstRtpTs={} previousRtpTs={:?} rtpDeltaFrames={:?} preCallStream={:?} callLifecycle={} callRtpDeltaFrames={:?} feedback={feedback}",
            current.stream, current.ns, self.after_quiet, self.quiet_ms(), self.call_epoch,
            self.previous.map(|packet| packet.stream), self.lifecycle(), current.rate, current.rtp,
            self.previous.map(|packet| packet.rtp), self.rtp_delta(), self.call_baseline.map(|packet| packet.stream),
            self.call_epoch.map_or("NA", |_| self.lifecycle_from(self.call_baseline)), self.delta_from(self.call_baseline)));
    }

    pub(crate) fn log_feedback(&self, rtsp: u64, poll: u8, result: &Result<RtspMessage, RequestError>) {
        let detail = match result {
            Ok(reply) => {
                let status = reply.status();
                let fields = if status == 200 { feedback_fields(&reply.body, self.current.stream) }
                    else { "rejected".into() };
                format!("cseq={:?} status={status} {fields}", reply.cseq())
            }
            Err(RequestError::ReplyTimeout(_)) => "state=timeout".into(),
            Err(_) => "state=request_failed".into(),
        };
        crate::emit_log(&format!("NAV-RECOVERY: RTSP#{rtsp} type=101 streamConnectionID={} firstRtpMonoNs={} feedbackPoll={poll} replyMonoNs={} {detail}",
            self.current.stream, self.current.ns, crate::timing::monotonic_nanos()));
    }
}

fn feedback_fields(body: &[u8], stream_id: i64) -> String {
    if body.is_empty() { return "empty_body".into(); }
    if body.len() > 65_536 { return "body_over_64KiB".into(); }
    let Ok(value) = bplist::parse_rtsp(body) else { return "invalid_plist".into(); };
    let Some(streams) = value.get("streams").and_then(Value::as_array) else { return "streams_missing".into(); };
    let mut matches = streams.iter().filter(|row| row.get("type").and_then(Value::as_int) == Some(101)
        && row.get("streamConnectionID").and_then(Value::as_int) == Some(stream_id));
    let Some(row) = matches.next() else { return "stream_absent".into(); };
    if matches.next().is_some() { return "stream_ambiguous".into(); }
    let number = |field| row.get(field).and_then(Value::as_int);
    format!("state=matched sampleTime={:?} timestamp={:?} timestampRawNs={:?}",
        number("sampleTime"), number("timestamp"), number("timestampRawNs"))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn packet(stream: i64, rtp: u32, ms: u64) -> Packet {
        Packet { stream, rtp, rate: 48_000, ns: ms * 1_000_000 }
    }

    #[test]
    fn idle_boundary_and_wrap_are_measured_on_the_same_stream() {
        let mut state = Recovery::new(0, false);
        assert!(state.written(packet(10, u32::MAX - 100, 0), true).is_none());
        assert!(state.written(packet(10, u32::MAX - 50, 60_000), true).is_none());
        let resumed = state.written(packet(10, 959, 120_001), true).unwrap();
        assert_eq!(resumed.quiet_ms(), Some(60_001));
        assert_eq!(resumed.rtp_delta(), Some(1010));
        assert_eq!(resumed.lifecycle(), "reused");
        assert!(state.written(packet(10, 1919, 120_021), true).is_none());
    }

    #[test]
    fn call_resume_waits_for_signal_and_uses_the_pre_call_stream() {
        let mut state = Recovery::new(0, false);
        state.written(packet(1, 900, 0), true);
        state.phone_changed(1, true);
        assert!(state.written(packet(1, 1860, 20), true).is_none());
        state.phone_changed(2, false);
        assert!(state.written(packet(2, 200, 1000), false).is_none());
        let resumed = state.written(packet(2, 1160, 1020), true).unwrap();
        assert_eq!(resumed.call_epoch, Some(2));
        assert_eq!(resumed.quiet_ms(), Some(20));
        assert_eq!(resumed.previous.unwrap().stream, 1);
        assert_eq!(resumed.lifecycle(), "rebuilt");
        assert_eq!(resumed.rtp_delta(), None);
        assert!(state.written(packet(2, 2120, 1040), true).is_none());
        state.phone_changed(4, false);
        assert_eq!(state.written(packet(2, 3080, 3000), true).unwrap().call_epoch, Some(4));
    }

    #[test]
    fn newer_call_replaces_a_pending_resume_and_scopes_the_next_packet() {
        let mut state = Recovery::new(0, false);
        state.written(packet(1, 0, 0), true);
        state.phone_changed(2, false);
        state.phone_changed(3, true);
        assert!(state.written(packet(1, 960, 2000), true).is_none());
        state.phone_changed(4, false);
        let resumed = state.written(packet(1, 2880, 3000), true).unwrap();
        assert_eq!(resumed.call_epoch, Some(4));
        assert_eq!(resumed.rtp_delta(), Some(2880));
        assert!(Recovery::new(4, false).written(packet(1, 2880, 3000), true).is_none());
    }

    #[test]
    fn feedback_accepts_only_the_unique_navigation_stream_id() {
        use crate::bplist::{self, Value};
        let row = |kind, id, sample| Value::dict(vec![("type", Value::int(kind)),
            ("streamConnectionID", Value::int(id)), ("sampleTime", Value::int(sample))]);
        let body = |rows| bplist::encode(&Value::dict(vec![("streams", Value::array(rows))]));
        let matched = feedback_fields(&body(vec![row(100, 9, 321), row(101, 8, 432), row(101, 9, 543)]), 9);
        assert!(matched.contains("sampleTime=Some(543)"));
        assert_eq!(feedback_fields(&body(vec![row(101, 8, 432), row(100, 9, 321)]), 9), "stream_absent");
        assert_eq!(feedback_fields(&body(vec![row(101, 9, 432), row(101, 9, 543)]), 9), "stream_ambiguous");
        assert_eq!(feedback_fields(&[], 9), "empty_body");
    }
}
