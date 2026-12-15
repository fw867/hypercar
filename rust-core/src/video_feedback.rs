//! Receiver feedback is scoped to the socket alive at both request and reply.
use crate::{bplist::{self, Value}, pipeline::Pipeline};
use parking_lot::Mutex;
use std::sync::{Weak, atomic::{AtomicU64, Ordering}};

#[derive(Default)]
struct ReceiverStats {
    state: &'static str,
    stty: Option<i64>,
    rfps: Option<f64>,
    latency: Option<f64>,
    uuid: Option<uuid::Uuid>,
}

fn receiver_stats(body: &[u8], stream_id: u64) -> ReceiverStats {
    stats_for(body, stream_id, 110, None)
}

fn stats_for(body: &[u8], stream_id: u64, expected_type: i64, display: Option<uuid::Uuid>) -> ReceiverStats {
    let unavailable = |state| ReceiverStats { state, ..Default::default() };
    if body.is_empty() { return unavailable("empty_body"); }
    if body.len() > 65536 { return unavailable("body_over_64KiB"); }
    let Ok(plist) = bplist::parse_rtsp(body) else { return unavailable("invalid_plist"); };
    let Some(stats) = plist.get("statsDictionary") else { return unavailable("missing_dictionary"); };
    let Some(rows) = stats.as_dict() else { return unavailable("invalid_dictionary"); };
    let mut matches = rows.iter().filter(|(key, _)| {
        let id = match key {
            Value::String(key) => key.parse::<u64>().ok().or_else(|| key.parse::<i64>().ok().map(|n| n as u64)),
            Value::Int(key) => Some(*key as u64),
            _ => None,
        };
        id == Some(stream_id)
    });
    let Some((_, row)) = matches.next() else { return unavailable("stream_absent"); };
    if matches.next().is_some() { return unavailable("ambiguous_stream"); }
    if row.as_dict().is_none() { return unavailable("invalid_stream"); }
    let stty = row.get("stty");
    let stream_type = row.get("type");
    if [stty, stream_type].into_iter().flatten().any(|value| value.as_int() != Some(expected_type)) {
        return unavailable("stream_type_mismatch");
    }
    let uuid = row.get("uuid").and_then(Value::as_str).and_then(|s| uuid::Uuid::parse_str(s).ok());
    if display.is_some() && row.get("uuid").is_some() && uuid != display {
        return unavailable("display_mismatch");
    }
    let number = |field| match row.get(field) {
        Some(Value::Int(n)) => Some(*n as f64),
        Some(Value::Real(n)) if n.is_finite() => Some(*n),
        _ => None,
    };
    ReceiverStats {
        state: "matched", stty: stty.and_then(Value::as_int),
        rfps: number("rfps").filter(|n| *n >= 0.0), latency: number("ltnc"),
        uuid,
    }
}

#[derive(Clone)]
pub(crate) struct FeedbackTarget {
    stream_id: u64,
    writes: Weak<AtomicU64>,
    projection_trace: Option<u64>,
}

impl FeedbackTarget {
    pub(crate) fn current(p: &Pipeline, rtsp: u64) -> Option<Self> {
        if p.control_trace_id != Some(rtsp) || p.main_video_writes.strong_count() == 0 { return None; }
        Some(Self { stream_id: p.video_tcp.as_ref()?.connection_id, writes: p.main_video_writes.clone(),
            projection_trace: p.main_video_projection_trace })
    }
}

#[derive(Debug)]
pub(crate) struct InstrumentTarget {
    pub stream_id: u64,
    display: Option<uuid::Uuid>,
}

impl InstrumentTarget {
    pub fn attach(p: &mut Pipeline, stream_id: u64, display: &str) -> std::sync::Arc<Self> {
        let target = std::sync::Arc::new(Self { stream_id, display: uuid::Uuid::parse_str(display).ok() });
        p.instrument_video = std::sync::Arc::downgrade(&target);
        target
    }
}

#[derive(Default)]
pub(crate) struct FeedbackTrace {
    last: Option<(Weak<AtomicU64>, u64, u64, Option<u64>)>,
    last_instrument: Option<(Weak<InstrumentTarget>, u64)>,
}

impl FeedbackTrace {
    pub(crate) fn instrument(&mut self, pipeline: &Mutex<Pipeline>, requested: &Weak<InstrumentTarget>,
        rtsp: u64, cseq: i32, body: &[u8], now_ms: u64) -> Option<String> {
        if self.last_instrument.as_ref().is_some_and(|(last, at)|
            last.ptr_eq(requested) && now_ms.saturating_sub(*at) < 10_000) { return None; }
        let target = requested.upgrade()?;
        let stats = stats_for(body, target.stream_id, 111, target.display);
        let id = target.stream_id;
        drop(target);
        {
            let p = pipeline.lock();
            if p.control_trace_id != Some(rtsp) || !p.instrument_video.ptr_eq(requested) ||
                requested.strong_count() == 0 { return None; }
        }
        self.last_instrument = Some((requested.clone(), now_ms));
        let field = |v: Option<f64>| v.map(|v| v.to_string()).unwrap_or_else(|| "unknown".into());
        Some(format!("CLUSTER-FEEDBACK: RTSP#{rtsp} CSeq={cseq} type=111 streamConnectionID={id} stats={} rfps={} ltnc={} receiver_display=unknown",
            stats.state, field(stats.rfps), field(stats.latency)))
    }

    pub(crate) fn observe(&mut self, pipeline: &Mutex<Pipeline>, requested: &FeedbackTarget,
        rtsp: u64, cseq: i32, body: &[u8], now_ms: u64) -> Option<String> {
        let last = self.last.as_ref().filter(|(writes, _, _, _)| writes.ptr_eq(&requested.writes));
        let window_ms = last.map(|(_, then, _, _)| now_ms.saturating_sub(*then));
        let last_projection = last.and_then(|(_, _, _, trace)| *trace);
        let new_projection = requested.projection_trace.is_some() && requested.projection_trace != last_projection;
        if !new_projection && window_ms.is_some_and(|elapsed| elapsed < 10_000) { return None; }
        let (generation, frames, tcp) = {
            let p = pipeline.lock();
            if p.control_trace_id != Some(rtsp) || !p.main_video_writes.ptr_eq(&requested.writes) { return None; }
            // A reply to a pre-switch request cannot be attributed to the new page.
            if p.main_video_projection_trace != requested.projection_trace { return None; }
            let tcp = p.video_tcp.as_ref().filter(|s| s.connection_id == requested.stream_id)?;
            (p.generation, requested.writes.upgrade()?.load(Ordering::Relaxed), tcp.clone())
        };
        let fps = last.zip(window_ms.filter(|ms| *ms > 0)).and_then(|((_, _, previous, _), ms)|
            frames.checked_sub(*previous).map(|delta| format!("{:.1}", delta as f64 * 1000.0 / ms as f64)));
        self.last = Some((requested.writes.clone(), now_ms, frames, requested.projection_trace));
        let receiver = receiver_stats(body, requested.stream_id);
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
    fn instrument_336_feedback_requires_live_matching_socket_type_and_display() {
        let mut p = Pipeline::new();
        p.control_trace_id = Some(9);
        let uuid = "dd44b566-fa53-4893-b573-b6344b262958";
        let attach = |p: &mut Pipeline| InstrumentTarget::attach(p, 7, uuid);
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
