//! Receiver feedback is scoped to the socket alive at both request and reply.
use crate::{bplist::{self, Value}, pipeline::Pipeline};
use parking_lot::Mutex;
use std::sync::{Arc, Weak, atomic::{AtomicBool, AtomicU64, Ordering}};

#[derive(Default)]
struct ReceiverStats {
    state: &'static str,
    container: &'static str,
    rows: usize,
    stty: Option<i64>,
    rfps: Option<f64>,
    latency: Option<f64>,
    uuid: Option<String>,
}

fn receiver_stats(body: &[u8], stream_id: u64) -> ReceiverStats {
    stats_for(body, stream_id, 110, None, Report::Feedback)
}

#[derive(Clone, Copy, PartialEq)]
enum Report { Feedback, Metrics }

fn connection_id(key: &Value) -> Option<u64> {
    match key {
        Value::String(key) => key.parse::<u64>().ok().or_else(|| key.parse::<i64>().ok().map(|n| n as u64)),
        Value::Int(key) => Some(*key as u64),
        _ => None,
    }
}

fn stats_for(body: &[u8], stream_id: u64, expected_type: i64, display: Option<&str>, report: Report) -> ReceiverStats {
    let unavailable = |state| ReceiverStats { state, container: "none", ..Default::default() };
    if body.is_empty() { return unavailable("empty_body"); }
    if body.len() > 65536 { return unavailable("body_over_64KiB"); }
    let Ok(plist) = bplist::parse_rtsp(body) else { return unavailable("invalid_plist"); };
    // MGU22 /metrics uses the stream IDs as root keys. Never interpret arbitrary
    // /feedback root fields or the first audio stream as instrument statistics.
    let (container, stats) = match plist.get("statsDictionary") {
        Some(stats) => ("statsDictionary", stats),
        None if report == Report::Metrics => ("root", &plist),
        None => return ReceiverStats { rows: plist.get("streams").and_then(Value::as_array).map_or(0, Vec::len),
            container: if plist.get("streams").is_some() { "streams" } else { "none" },
            ..unavailable("missing_dictionary") },
    };
    let Some(rows) = stats.as_dict() else { return unavailable("invalid_dictionary"); };
    let unavailable = |state| ReceiverStats { state, container, rows: rows.len(), ..Default::default() };
    let mut matches = rows.iter().filter(|(key, _)| connection_id(key) == Some(stream_id));
    let Some((_, row)) = matches.next() else { return unavailable("stream_absent"); };
    if matches.next().is_some() { return unavailable("ambiguous_stream"); }
    if row.as_dict().is_none() { return unavailable("invalid_stream"); }
    let stty = row.get("stty");
    let stream_type = row.get("type");
    if report == Report::Metrics && stty.is_none() && stream_type.is_none() {
        return unavailable("missing_stream_type");
    }
    if expected_type == 111 && row.get("streamConnectionID").is_some_and(|v| connection_id(v) != Some(stream_id)) {
        return unavailable("stream_id_mismatch");
    }
    if [stty, stream_type].into_iter().flatten().any(|value| value.as_int() != Some(expected_type)) {
        return unavailable("stream_type_mismatch");
    }
    let uuid = crate::airplay::uuid_text(row.get("uuid"))
        .filter(|id| crate::receiver_ui::validate_screen_uuid(id).is_ok());
    if row.get("uuid").is_some() && display.is_some_and(|d|
        !uuid.as_deref().is_some_and(|id| crate::receiver_ui::same_uuid(d,id))) {
        return unavailable("display_mismatch");
    }
    let number = |field| match row.get(field) {
        Some(Value::Int(n)) => Some(*n as f64),
        Some(Value::Real(n)) if n.is_finite() => Some(*n),
        _ => None,
    };
    ReceiverStats {
        state: "matched", container, rows: rows.len(), stty: stty.and_then(Value::as_int),
        rfps: number("rfps").filter(|n| *n >= 0.0), latency: number("ltnc"),
        uuid,
    }
}

#[derive(Clone, Debug)]
pub(crate) struct FeedbackTarget {
    rtsp: u64,
    stream_id: u64,
    writes: Weak<AtomicU64>,
    projection_trace: Option<u64>,
    aibox_after_picture: bool,
}

impl FeedbackTarget {
    pub(crate) fn matches(&self, p: &Pipeline) -> bool {
        p.control_trace_id == Some(self.rtsp) &&
            self.writes.ptr_eq(&p.main_video_writes) && self.writes.strong_count() != 0 &&
            self.projection_trace == p.main_video_projection_trace &&
            self.aibox_after_picture == Self::after_picture(p) &&
            p.video_tcp.as_ref().is_some_and(|tcp| tcp.connection_id == self.stream_id)
    }

    fn after_picture(p: &Pipeline) -> bool {
        p.aibox.is_some() && p.main_video_writes.upgrade().is_some_and(|w| w.load(Ordering::Relaxed) > 0)
    }

    pub(crate) fn current(p: &Pipeline, rtsp: u64) -> Option<Self> {
        if p.control_trace_id != Some(rtsp) || p.main_video_writes.strong_count() == 0 { return None; }
        Some(Self { rtsp, stream_id: p.video_tcp.as_ref()?.connection_id, writes: p.main_video_writes.clone(),
            projection_trace: p.main_video_projection_trace, aibox_after_picture: Self::after_picture(p) })
    }
}

// Shared only by the visible scenes of one granted stream. A new showUI,
// even on the same TCP connection, starts a separate timing observation.
#[derive(Debug)]
pub(crate) struct InstrumentActivation {
    show: std::time::Instant,
    revision: u64,
    positive: AtomicBool,
}

impl InstrumentActivation {
    pub(crate) fn new(show: std::time::Instant, revision: u64) -> Arc<Self> {
        Arc::new(Self { show, revision, positive: AtomicBool::new(false) })
    }
}

#[derive(Debug)]
pub(crate) struct InstrumentTarget {
    pub stream_id: u64,
    display: Arc<str>,
    pub source: (u64, u64),
    grant: Option<Weak<AtomicBool>>,
    activation: Option<Arc<InstrumentActivation>>,
}

impl InstrumentTarget {
    // A socket can outlive several maps and even stopUI while awaiting TEARDOWN.
    // The frame loop alone owns this token, from a successful write to withdrawal.
    pub fn publish(p: &mut Pipeline, rtsp: u64, stream_id: u64, display: &str, source: (u64, u64),
        grant: Option<&Arc<AtomicBool>>) -> Option<Arc<Self>> {
        Self::publish_timed(p, rtsp, stream_id, display, source, grant, None)
    }

    pub(crate) fn publish_timed(p: &mut Pipeline, rtsp: u64, stream_id: u64, display: &str, source: (u64, u64),
        grant: Option<&Arc<AtomicBool>>, activation: Option<Arc<InstrumentActivation>>) -> Option<Arc<Self>> {
        if p.control_trace_id != Some(rtsp) || grant.is_some_and(|g| !g.load(Ordering::Acquire)) { return None; }
        let target = Arc::new(Self { stream_id, display: Arc::from(display), source, activation,
            grant: grant.map(Arc::downgrade) });
        p.instrument_video = Arc::downgrade(&target);
        Some(target)
    }

    fn selected(&self) -> bool {
        self.grant.as_ref().is_none_or(|g| g.upgrade().is_some_and(|g| g.load(Ordering::Acquire)))
    }
}

#[derive(Default)]
pub(crate) struct FeedbackTrace {
    last: Option<(FeedbackTarget, u64, u64)>,
    last_instrument: Option<(Weak<InstrumentTarget>, u64)>,
    last_metrics: Option<(Weak<InstrumentTarget>, u64)>,
}

impl FeedbackTrace {
    pub(crate) fn instrument(&mut self, pipeline: &Mutex<Pipeline>, requested: &Weak<InstrumentTarget>,
        rtsp: u64, cseq: i32, body: &[u8], now_ms: u64) -> Option<String> {
        self.instrument_report(pipeline, requested, rtsp, cseq, body, now_ms, Report::Feedback)
    }

    pub(crate) fn instrument_metrics(&mut self, pipeline: &Mutex<Pipeline>, requested: &Weak<InstrumentTarget>,
        rtsp: u64, cseq: i32, body: &[u8], now_ms: u64) -> Option<String> {
        self.instrument_report(pipeline, requested, rtsp, cseq, body, now_ms, Report::Metrics)
    }

    fn instrument_report(&mut self, pipeline: &Mutex<Pipeline>, requested: &Weak<InstrumentTarget>,
        rtsp: u64, cseq: i32, body: &[u8], now_ms: u64, report: Report) -> Option<String> {
        let (tag, previous) = match report {
            Report::Feedback => ("CLUSTER-FEEDBACK", &mut self.last_instrument),
            Report::Metrics => ("CLUSTER-METRICS", &mut self.last_metrics),
        };
        let throttled = previous.as_ref().is_some_and(|(last, at)|
            last.ptr_eq(requested) && now_ms.saturating_sub(*at) < 10_000);
        // Do not extend the sender lifetime while parsing a late reply.
        let (id, display, (card, scene), activation) = requested.upgrade()
            .map(|t| (t.stream_id, t.display.clone(), t.source, t.activation.clone()))?;
        if throttled {
            // Throttle log output, not detection. A short show may have only
            // one positive report, immediately after an empty or zero poll.
            let timing = activation.as_ref()?;
            if timing.positive.load(Ordering::Relaxed) || body.is_empty() { return None; }
        }
        let stats = stats_for(body, id, 111, Some(&display), report);
        let positive = stats.rfps.is_some_and(|fps| fps > 0.0);
        if throttled && !positive { return None; }
        let first_positive = {
            let p = pipeline.lock();
            if p.control_trace_id != Some(rtsp) || !p.instrument_video.ptr_eq(requested) ||
                !requested.upgrade().is_some_and(|t| t.selected()) { return None; }
            positive && activation.as_ref().is_some_and(|timing| !timing.positive.swap(true, Ordering::Relaxed))
        };
        if throttled && !first_positive { return None; }
        let timing = activation.as_ref().map(|t| format!(" revision={} show_to_report_ms={} first_positive_rfps={first_positive}",
            t.revision, t.show.elapsed().as_millis())).unwrap_or_default();
        *previous = Some((requested.clone(), now_ms));
        let field = |v: Option<f64>| v.map(|v| v.to_string()).unwrap_or_else(|| "unknown".into());
        Some(format!("{tag}: RTSP#{rtsp} CSeq={cseq} type=111 streamConnectionID={id} card={card} scene={scene} stats={} rfps={} ltnc={} body={}B container={} rows={} monoMs={now_ms}{timing} receiver_display=unknown",
            stats.state, field(stats.rfps), field(stats.latency), body.len(), stats.container, stats.rows))
    }

    pub(crate) fn observe(&mut self, pipeline: &Mutex<Pipeline>, requested: &FeedbackTarget,
        rtsp: u64, cseq: i32, body: &[u8], now_ms: u64) -> Option<String> {
        // The first poll after AIBox writes a picture must not be throttled
        // by a poll made while it was only sending keepAlives.
        if requested.rtsp != rtsp { return None; }
        let last = self.last.as_ref().filter(|(target, _, _)| target.rtsp == rtsp && target.writes.ptr_eq(&requested.writes)
            && target.aibox_after_picture == requested.aibox_after_picture);
        let window_ms = last.map(|(_, then, _)| now_ms.saturating_sub(*then));
        let last_projection = last.and_then(|(target, _, _)| target.projection_trace);
        let new_projection = requested.projection_trace.is_some() && requested.projection_trace != last_projection;
        if !new_projection && window_ms.is_some_and(|elapsed| elapsed < 10_000) { return None; }
        let (generation, frames, tcp, aibox) = {
            let p = pipeline.lock();
            if p.control_trace_id != Some(rtsp) || !p.main_video_writes.ptr_eq(&requested.writes) { return None; }
            // A reply to a pre-switch request cannot be attributed to the new page.
            if p.main_video_projection_trace != requested.projection_trace { return None; }
            let tcp = p.video_tcp.as_ref().filter(|s| s.connection_id == requested.stream_id)?;
            (p.generation, requested.writes.upgrade()?.load(Ordering::Relaxed), tcp.clone(), p.aibox.is_some())
        };
        let fps = last.zip(window_ms.filter(|ms| *ms > 0)).and_then(|((_, _, previous), ms)|
            frames.checked_sub(*previous).map(|delta| format!("{:.1}", delta as f64 * 1000.0 / ms as f64)));
        let receiver = receiver_stats(body, requested.stream_id);
        if aibox {
            // Parse outside the pipeline lock. A late reply cannot describe
            // a replacement sender, including one reusing the numeric ID.
            let mut p = pipeline.lock();
            if p.control_trace_id != Some(rtsp) || !requested.matches(&p) { return None; }
            if let Some(diag) = &mut p.aibox {
                diag.feedback = Some((requested.clone(), receiver.state, receiver.rfps));
            }
        }
        self.last = Some((requested.clone(), now_ms, frames));
        fn field(v: Option<impl std::fmt::Display>) -> String {
            v.map(|n| n.to_string()).unwrap_or_else(|| "unknown".into())
        }
        Some(format!("VIDEO-FEEDBACK: RTSP#{rtsp} CSeq={cseq} gen={generation} streamConnectionID={} monoMs={now_ms} trace_at_request={} stats={} stty={} uuid={} rfps={} ltnc={} tcp_write_frames={frames} tcp_write_fps={} window_ms={} tcp_acked_bytes={} tcp_sample_age_ms={} receiver_display=unknown",
            requested.stream_id, field(requested.projection_trace), receiver.state, field(receiver.stty), field(receiver.uuid), field(receiver.rfps),
            field(receiver.latency), field(fps), field(window_ms), field(tcp.acked_bytes), now_ms.saturating_sub(tcp.sampled_ms)))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{bplist::{self, Value}, pipeline::Pipeline, tcp_diagnostics::TcpSnapshot};
    use std::sync::{Arc, atomic::AtomicU64};
    use parking_lot::Mutex;

    fn feedback(rows: Vec<(Value, Value)>) -> Vec<u8> {
        bplist::encode(&Value::dict(vec![("statsDictionary", Value::Dict(rows))]))
    }

    #[test]
    fn id85_first_positive_rate_is_visible_after_zero_but_not_after_stop() {
        let pipeline = Mutex::new(Pipeline::new());
        pipeline.lock().control_trace_id = Some(3);
        let grant = Arc::new(AtomicBool::new(true));
        let timing = InstrumentActivation::new(std::time::Instant::now(), 8);
        let target = InstrumentTarget::publish_timed(&mut pipeline.lock(), 3, 7, "ic", (1, 1),
            Some(&grant), Some(timing.clone())).unwrap();
        let requested = Arc::downgrade(&target);
        let mut trace = FeedbackTrace::default();
        let body = |rate| bplist::encode(&Value::dict(vec![("7", Value::dict(vec![
            ("stty", Value::int(111)), ("rfps", Value::int(rate))]))]));
        let zero = trace.instrument_metrics(&pipeline, &requested, 3, 1, &body(0), 10).unwrap();
        assert!(zero.contains("first_positive_rfps=false"));
        assert!(trace.instrument_metrics(&pipeline, &requested, 3, 2, &body(0), 11).is_none());
        let positive = trace.instrument_metrics(&pipeline, &requested, 3, 3, &body(3), 12).unwrap();
        assert!(positive.contains("revision=8 show_to_report_ms=") && positive.contains("first_positive_rfps=true"));
        assert!(trace.instrument_metrics(&pipeline, &requested, 3, 4, &body(3), 13).is_none());
        assert!(trace.instrument_metrics(&pipeline, &requested, 3, 5, &body(3), 2010).is_none());
        grant.store(false, Ordering::Release);
        assert!(trace.instrument_metrics(&pipeline, &requested, 3, 6, &body(3), 10510).is_none());
    }

    #[test]
    fn id85_late_positive_cannot_consume_the_current_scenes_first_report() {
        let pipeline = Mutex::new(Pipeline::new());
        pipeline.lock().control_trace_id = Some(3);
        let timing = InstrumentActivation::new(std::time::Instant::now(), 9);
        let publish = |scene| InstrumentTarget::publish_timed(&mut pipeline.lock(), 3, 7, "ic", (1, scene),
            None, Some(timing.clone())).unwrap();
        let old = publish(1);
        let new = publish(2);
        let mut trace = FeedbackTrace::default();
        let body = feedback(vec![(Value::str("7"), Value::dict(vec![
            ("stty", Value::int(111)), ("rfps", Value::int(5))]))]);
        assert!(trace.instrument(&pipeline, &Arc::downgrade(&new), 3, 1, &[], 10).is_some());
        assert!(trace.instrument(&pipeline, &Arc::downgrade(&old), 3, 2, &body, 11).is_none());
        let live = trace.instrument(&pipeline, &Arc::downgrade(&new), 3, 3, &body, 12).unwrap();
        assert!(live.contains("first_positive_rfps=true"));
    }

    #[test]
    fn instrument_440_metrics_are_independent_of_empty_feedback_and_old_connections() {
        let pipeline = Mutex::new(Pipeline::new());
        pipeline.lock().control_trace_id = Some(3);
        let uuid = "dd44b566-fa53-4893-b573-b6344b262958";
        let old = InstrumentTarget::publish(&mut pipeline.lock(), 3, 7, uuid, (1, 1), None).unwrap();
        let requested = Arc::downgrade(&old);
        let mut trace = FeedbackTrace::default();
        let empty = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![]))]));
        let line = trace.instrument(&pipeline, &requested, 3, 1, &empty, 1).unwrap();
        assert!(line.contains("missing_dictionary rfps=unknown") && line.contains("container=streams rows=0"));
        let rows = vec![
            (Value::str("2"), Value::dict(vec![("stty", Value::int(110)), ("rfps", Value::int(60))])),
            (Value::str("7"), Value::dict(vec![("stty", Value::int(111)), ("rfps", Value::real(4.25)),
                ("uuid", Value::str(uuid)), ("ltnc", Value::int(23))])),
        ];
        let direct = bplist::encode(&Value::Dict(rows.clone()));
        let line = trace.instrument_metrics(&pipeline, &requested, 3, 2, &direct, 2).unwrap();
        assert!(line.starts_with("CLUSTER-METRICS:") && line.contains("rfps=4.25 ltnc=23"));
        assert!(line.contains("container=root rows=2") && line.contains("receiver_display=unknown"));
        assert!(trace.instrument_metrics(&pipeline, &requested, 3, 3, &direct, 5002).is_none());
        let current = InstrumentTarget::publish(&mut pipeline.lock(), 3, 7, uuid, (2, 1), None).unwrap();
        assert!(trace.instrument_metrics(&pipeline, &requested, 3, 4, &direct, 10002).is_none());
        let new = Arc::downgrade(&current);
        assert!(trace.instrument_metrics(&pipeline, &new, 2, 5, &direct, 10003).is_none());
        let line = trace.instrument_metrics(&pipeline, &new, 3, 6, &feedback(rows), 10004).unwrap();
        assert!(line.contains("container=statsDictionary") && line.contains("rfps=4.25"));
        drop(current);
        assert!(trace.instrument_metrics(&pipeline, &new, 3, 7, &direct, 20004).is_none());
    }

    #[test]
    fn instrument_440_switch_back_and_stop_discard_both_pending_reports() {
        let pipeline = Mutex::new(Pipeline::new());
        pipeline.lock().control_trace_id = Some(11);
        let grant = Arc::new(AtomicBool::new(true));
        let bind = |rtsp, card| InstrumentTarget::publish(&mut pipeline.lock(), rtsp, 42, "map", (card, 5), Some(&grant));
        let old = bind(11, 1).unwrap();
        let middle = bind(11, 2).unwrap();
        let current = bind(11, 1).unwrap();
        let mut trace = FeedbackTrace::default();
        for stale in [&old, &middle] {
            let request = Arc::downgrade(stale);
            assert!(trace.instrument(&pipeline, &request, 11, 1, &[], 1).is_none());
            assert!(trace.instrument_metrics(&pipeline, &request, 11, 2, &[], 1).is_none());
        }
        let request = Arc::downgrade(&current);
        assert!(trace.instrument(&pipeline, &request, 11, 3, &[], 2).unwrap().contains("card=1 scene=5"));
        grant.store(false, Ordering::Release);
        assert!(trace.instrument_metrics(&pipeline, &request, 11, 4, &[], 3).is_none());
        assert!(trace.instrument(&pipeline, &request, 11, 5, &[], 10003).is_none());
        assert!(bind(11, 3).is_none());
        pipeline.lock().control_trace_id = Some(12);
        let next = InstrumentTarget::publish(&mut pipeline.lock(), 12, 42, "map", (1, 5), None).unwrap();
        assert!(InstrumentTarget::publish(&mut pipeline.lock(), 11, 42, "map", (1, 5), None).is_none());
        assert!(trace.instrument_metrics(&pipeline, &Arc::downgrade(&next), 12, 1, &[], 4).is_some());
    }

    #[test]
    fn instrument_440_metrics_reject_unrelated_or_ambiguous_rows_and_preserve_zero() {
        let row = |ty, id| Value::dict(vec![("stty", Value::int(ty)),
            ("streamConnectionID", Value::int(id)), ("rfps", Value::int(0))]);
        let read = |rows| stats_for(&bplist::encode(&Value::Dict(rows)), u64::MAX, 111, None, Report::Metrics);
        let key = || Value::str(&u64::MAX.to_string());
        assert_eq!(read(vec![(key(), row(111, -1))]).rfps, Some(0.0));
        for rows in [
            vec![(key(), row(102, -1))], vec![(key(), row(111, 8))],
            vec![(Value::str("8"), row(111, 8))],
            vec![(key(), Value::dict(vec![("rfps", Value::int(50))]))],
            vec![(key(), row(111, -1)), (Value::int(-1), row(111, -1))],
        ] {
            assert_eq!(read(rows).rfps, None);
        }
    }

    #[test]
    fn instrument_336_feedback_requires_live_matching_socket_type_and_display() {
        let mut p = Pipeline::new();
        p.control_trace_id = Some(9);
        let uuid = "dd44b566-fa53-4893-b573-b6344b262958";
        let attach = |p: &mut Pipeline| InstrumentTarget::publish(p, 9, 7, uuid, (1, 1), None).unwrap();
        let old = attach(&mut p);
        let previous = p.instrument_video.clone();
        let current = attach(&mut p);
        let requested = p.instrument_video.clone();
        let pipeline = Mutex::new(p);
        let mut trace = FeedbackTrace::default();
        let reply = |ty, id: &str| feedback(vec![
            (Value::int(99), Value::dict(vec![("rfps", Value::int(60))])),
            (Value::str("7"), Value::dict(vec![("stty", Value::int(ty)), ("rfps", Value::int(0)),
                ("uuid", Value::str(id)), ("ltnc", Value::int(31))]))]);
        let body = reply(111, uuid);
        let extended = "47f30ee3575830a7-616f22ab-4834-9a5b-599e6948652201f12cc28c90";
        let check = |id: &str| stats_for(&reply(111, id), 7, 111, Some(extended), Report::Feedback).state;
        assert_eq!(check(&extended.to_uppercase()), "matched");
        assert_eq!(check(&extended.replace("c90", "c91")), "display_mismatch");
        assert_eq!(check(uuid), "display_mismatch");
        assert!(trace.instrument(&pipeline, &previous, 9, 1, &body, 1).is_none());
        drop(old);
        assert!(trace.instrument(&pipeline, &requested, 8, 2, &body, 1).is_none());
        let line = trace.instrument(&pipeline, &requested, 9, 3, &body, 1).unwrap();
        assert!(line.contains("rfps=0 ltnc=31") && line.contains("streamConnectionID=7"));
        assert!(trace.instrument(&pipeline, &requested, 9, 4, &body, 200).is_none());
        for (n, other) in [reply(110, uuid), reply(111, "00000000-0000-0000-0000-000000000000"), feedback(vec![])].iter().enumerate() {
            let line = trace.instrument(&pipeline, &requested, 9, 5, other, 10_001 + n as u64 * 10_000).unwrap();
            assert!(line.contains("rfps=unknown ltnc=unknown"));
        }
        drop(current);
        assert!(trace.instrument(&pipeline, &requested, 9, 6, &body, 99_999).is_none());
    }

    #[test]
    fn audi_capture_reports_zero_and_ignores_metadata_and_other_streams() {
        // CL3D, 18:30:55.119, CarPToCarL docs/carplay-black-screen-20261106.md §8.
        let body = feedback(vec![
            (Value::str("showTime"), Value::real(203.956)),
            (Value::str("7"), Value::dict(vec![("stty", Value::int(111)), ("rfps", Value::int(5))])),
            (Value::str("7926980582282045449"), Value::dict(vec![
                ("ahea", Value::int(0)), ("ltnc", Value::int(25)),
                ("stty", Value::int(110)), ("rfps", Value::int(0)),
            ])),
        ]);
        let row = receiver_stats(&body, 7926980582282045449);
        assert_eq!((row.rfps, row.latency), (Some(0.0), Some(25.0)));
        assert_eq!(receiver_stats(&body, 7).rfps, None);
        assert_eq!(receiver_stats(&body, 792698058228204544).rfps, None);
    }

    #[test]
    fn unsigned_keys_and_partial_rows_preserve_unknown_values() {
        let row = |key, rate| feedback(vec![(key, Value::dict(vec![
            ("stty", Value::int(110)), ("rfps", rate)
        ]))]);
        for key in [Value::str("18446744073709551615"), Value::int(-1)] {
            assert_eq!(receiver_stats(&row(key, Value::real(29.7)), u64::MAX).rfps, Some(29.7));
        }
        for rate in [Value::Null, Value::str("0"), Value::int(-1), Value::real(f64::NAN)] {
            assert_eq!(receiver_stats(&row(Value::str("1"), rate), 1).rfps, None);
        }
        let missing = feedback(vec![(Value::str("1"), Value::dict(vec![("stty", Value::int(110))]))]);
        for body in [&missing[..], &[][..], &b"bad plist"[..], &vec![0; 65537][..]] {
            assert_eq!(receiver_stats(body, 1).rfps, None);
        }
    }

    #[test]
    fn conflicting_stream_evidence_cannot_supply_receiver_fps() {
        let row = Value::dict(vec![("stty", Value::int(110)), ("type", Value::int(111)), ("rfps", Value::int(25))]);
        assert_eq!(receiver_stats(&feedback(vec![(Value::str("7"), row)]), 7).rfps, None);
        let main = Value::dict(vec![("stty", Value::int(110)), ("rfps", Value::int(30))]);
        let duplicate = feedback(vec![(Value::str("7"), main.clone()), (Value::int(7), main)]);
        assert_eq!(receiver_stats(&duplicate, 7).rfps, None);
    }

    #[tokio::test]
    async fn local_count_tracks_frame_writes_and_expires_with_the_main_sender() {
        use crate::screen::{build_avcc, ScreenCipher, ScreenSender};
        use tokio::net::{TcpListener, TcpStream};
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let phone = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (_peer, _) = listener.accept().await.unwrap();
        let mut sender = ScreenSender::new(phone.into_split().1, ScreenCipher::ChaCha([1; 32]), 64, 48, false);
        let pipeline = Arc::new(Mutex::new(Pipeline::new()));
        pipeline.lock().control_trace_id = Some(12);
        sender.attach_diagnostics(pipeline.clone(), 42);
        let target = FeedbackTarget::current(&pipeline.lock(), 12).unwrap();
        sender.send_config(&build_avcc(&[0x67,0x42,0,0x1f], &[0x68,1])).await.unwrap();
        sender.send_video_annexb(&[0,0,1,0x41,9], 1000).await.unwrap();
        let mut trace = FeedbackTrace::default();
        let first = trace.observe(&pipeline, &target, 12, 4, &[], 1000).unwrap();
        assert!(first.contains("tcp_write_frames=0 "));
        sender.send_video_annexb(&[0,0,1,0x65,9], 2000).await.unwrap();
        let next = trace.observe(&pipeline, &target, 12, 14, &[], 11000).unwrap();
        assert!(next.contains("tcp_write_frames=1 tcp_write_fps=0.1"));
        drop(sender);
        assert!(trace.observe(&pipeline, &target, 12, 24, &[], 21000).is_none());
    }

    fn install(p: &mut Pipeline, id: u64, frames: u64, acked: Option<u64>) -> Arc<AtomicU64> {
        let writer = Arc::new(AtomicU64::new(frames));
        p.main_video_writes = Arc::downgrade(&writer);
        p.video_tcp = Some(TcpSnapshot { connection_id:id, acked_bytes:acked, ..Default::default() });
        writer
    }

    #[test]
    fn aibox_diagnostics_separate_grant_source_tcp_and_receiver_evidence() {
        let mut p = Pipeline::new();
        p.control_trace_id = Some(12);
        p.screen_owned = Some(false);
        let writer = install(&mut p, 42, 0, None);
        assert!(!p.summary().contains("AIBox["));
        p.aibox = Some(crate::pipeline::AiBoxDiagnostics { hint: "ack", feedback: None });
        assert!(p.summary().contains("AIBox[stage=waiting_screen_owner hint=ack"));
        p.screen_owned = Some(true);
        assert!(p.summary().contains("stage=waiting_source"));
        p.video_source_units = 1;
        assert!(p.summary().contains("stage=waiting_first_write"));
        let pipeline = Mutex::new(p);
        let mut trace = FeedbackTrace::default();
        let before = FeedbackTarget::current(&pipeline.lock(), 12).unwrap();
        let no_stats = bplist::encode(&Value::dict(vec![]));
        trace.observe(&pipeline, &before, 12, 0, &no_stats, 500).unwrap();
        writer.store(5, Ordering::Relaxed);
        assert!(pipeline.lock().summary().contains("feedback=pending"));
        let request = FeedbackTarget::current(&pipeline.lock(), 12).unwrap();
        trace.observe(&pipeline, &request, 12, 1, &no_stats, 1000).unwrap();
        let line = pipeline.lock().summary();
        assert!(line.contains("stage=sent_display_unconfirmed") && line.contains("receiver_display=unknown"));
        assert!(line.contains("feedback=missing_dictionary receiver_fps=unknown"));
        let body = feedback(vec![(Value::str("42"), Value::dict(vec![
            ("stty", Value::int(110)), ("rfps", Value::int(0)),
        ]))]);
        trace.observe(&pipeline, &request, 12, 2, &body, 11000).unwrap();
        assert!(pipeline.lock().summary().contains("feedback=matched receiver_fps=0.0"));
        pipeline.lock().main_video_projection_trace = Some(7);
        assert!(pipeline.lock().summary().contains("feedback=pending"));
        let current = FeedbackTarget::current(&pipeline.lock(), 12).unwrap();
        trace.observe(&pipeline, &current, 12, 3, &body, 12000).unwrap();
        pipeline.lock().control_trace_id = Some(13);
        assert!(pipeline.lock().summary().contains("feedback=pending"));
        assert!(trace.observe(&pipeline, &current, 13, 4, &body, 23000).is_none());
        pipeline.lock().control_trace_id = Some(12);
        let _replacement = install(&mut pipeline.lock(), 42, 0, None);
        assert!(trace.observe(&pipeline, &current, 12, 4, &body, 23000).is_none());
        assert!(pipeline.lock().summary().contains("feedback=pending receiver_fps=unknown"));
    }

    #[test]
    fn matched_reply_samples_only_this_socket_and_rtsp_connection() {
        let pipeline = Mutex::new(Pipeline::new());
        pipeline.lock().control_trace_id = Some(12);
        let mut trace = FeedbackTrace::default();
        let body = feedback(vec![(Value::str("42"), Value::dict(vec![
            ("stty", Value::int(110)), ("rfps", Value::int(0))
        ]))]);
        let writer = install(&mut pipeline.lock(), 42, 10, Some(100));
        let request = FeedbackTarget::current(&pipeline.lock(), 12).unwrap();
        let first = trace.observe(&pipeline, &request, 12, 1, &body, 1000).unwrap();
        assert!(first.contains("RTSP#12 CSeq=1 ") && first.contains("streamConnectionID=42") && first.contains("rfps=0"));
        assert!(first.contains("tcp_write_fps=unknown") && first.contains("tcp_acked_bytes=100"));
        writer.store(310, std::sync::atomic::Ordering::Relaxed);
        assert!(trace.observe(&pipeline, &request, 12, 2, &body, 2000).is_none());
        let next = trace.observe(&pipeline, &request, 12, 10, &body, 11000).unwrap();
        assert!(next.contains("tcp_write_fps=30.0") && next.contains("window_ms=10000"));
        assert!(FeedbackTarget::current(&pipeline.lock(), 13).is_none());
        let replacement = install(&mut pipeline.lock(), 42, 9, None);
        assert!(trace.observe(&pipeline, &request, 12, 11, &body, 21000).is_none());
        let fresh = FeedbackTarget::current(&pipeline.lock(), 12).unwrap();
        let new = trace.observe(&pipeline, &fresh, 12, 12, &[], 21010).unwrap();
        assert!(new.contains("tcp_write_fps=unknown") && new.contains("tcp_acked_bytes=unknown") && new.contains("rfps=unknown"));
        pipeline.lock().control_trace_id = Some(13);
        assert!(trace.observe(&pipeline, &fresh, 12, 13, &body, 31010).is_none());
        drop(replacement);
        assert!(FeedbackTarget::current(&pipeline.lock(), 13).is_none());
    }

    #[test]
    fn first_feedback_after_each_written_projection_sync_is_recorded_once() {
        let pipeline = Mutex::new(Pipeline::new());
        pipeline.lock().control_trace_id = Some(12);
        let _writer = install(&mut pipeline.lock(), 42, 10, None);
        let mut trace = FeedbackTrace::default();
        let before_switch = FeedbackTarget::current(&pipeline.lock(), 12).unwrap();
        assert!(trace.observe(&pipeline, &before_switch, 12, 1, &[], 1000).is_some());
        pipeline.lock().main_video_projection_trace = Some(8);
        assert!(trace.observe(&pipeline, &before_switch, 12, 2, &[], 1500).is_none());
        let written = FeedbackTarget::current(&pipeline.lock(), 12).unwrap();
        let after = trace.observe(&pipeline, &written, 12, 3, &[], 2000).unwrap();
        assert!(after.contains("trace_at_request=8 "));
        assert!(trace.observe(&pipeline, &written, 12, 4, &[], 2500).is_none());
        pipeline.lock().main_video_projection_trace = Some(9);
        assert!(trace.observe(&pipeline, &written, 12, 5, &[], 3000).is_none());
        let next = FeedbackTarget::current(&pipeline.lock(), 12).unwrap();
        assert!(trace.observe(&pipeline, &next, 12, 6, &[], 3500).unwrap().contains("trace_at_request=9 "));
    }
}
