//! Read-only MGU22 receiver statistics. The plist keys are decimal streamConnectionIDs.
use std::{sync::Arc, time::Duration};

use parking_lot::Mutex;
use tokio::sync::Notify;

use crate::{audio_diagnostics::ClockTarget, bplist, pipeline::Pipeline,
    rtsp::RtspChannel, timing::monotonic_nanos};

const INTERVAL: Duration = Duration::from_secs(5);
const COUNTERS: [&str; 6] = ["lasp", "gaps", "skip", "lost", "unre", "late"];

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Target {
    clock: ClockTarget,
    grant: u64,
}

struct Sample {
    target: Target,
    mono_ns: u64,
    counts: [Option<u64>; COUNTERS.len()],
}

#[derive(Default)]
struct Trace(Option<Sample>);

impl Trace {
    fn observe(&mut self, target: Target, now: u64, body: &[u8]) -> Option<String> {
        let state = bplist::parse_rtsp(body).ok()?;
        let key = target.clock.stream_id.to_string();
        let mut rows = state.as_dict()?.iter().filter(|(name, _)| name.as_str() == Some(&key));
        let row = &rows.next()?.1;
        if rows.next().is_some() || row.get("stty")?.as_int()? != target.clock.stream_type {
            return None;
        }
        let number = |name: &str| u64::try_from(row.get(name)?.as_int()?).ok();
        let counts = COUNTERS.map(number);
        if counts.iter().all(Option::is_none) { return None; }
        let previous = self.0.replace(Sample { target, mono_ns: now, counts })
            .filter(|sample| sample.target == target);
        let mut fields = Vec::new();
        if let Some(previous) = previous {
            fields.push(format!("fromMonoNs={}", previous.mono_ns));
            let mut resets = Vec::new();
            for ((name, current), old) in COUNTERS.into_iter().zip(counts).zip(previous.counts) {
                match (current, old) {
                    (Some(current), Some(old)) if current >= old => fields.push(format!("{name}Delta={}", current - old)),
                    (Some(current), old) => {
                        if old.is_some() { resets.push(name); }
                        fields.push(format!("{name}={current}"));
                    }
                    _ => {}
                }
            }
            if !resets.is_empty() { fields.push(format!("reset={}", resets.join(","))); }
        } else {
            fields.push("baseline".to_owned());
            for (name, count) in COUNTERS.into_iter().zip(counts) {
                if let Some(count) = count { fields.push(format!("{name}={count}")); }
            }
        }
        if let Some(buffer_ms) = number("abms") { fields.push(format!("abms={buffer_ms}")); }
        Some(fields.join(" "))
    }
}

pub(crate) async fn run(control: Arc<RtspChannel>, pipeline: Arc<Mutex<Pipeline>>, stop: Arc<Notify>) {
    let ownership = control.buffered_ownership.subscribe();
    let target = || {
        if control.peer_teardown_pending() { return None; }
        let ownership = *ownership.borrow();
        let pipeline = pipeline.lock();
        let source = pipeline.main_audio_feedback.as_ref()?;
        let clock = source.target;
        (pipeline.record_accepted && pipeline.audio_ready && ownership.owned &&
            clock.rtsp == control.trace_id() && matches!(clock.stream_type, 100 | 102) &&
            source.position.strong_count() != 0).then_some(Target { clock, grant: ownership.losses })
    };
    let polling = async {
        let mut trace = Trace::default();
        let mut video = crate::video_feedback::FeedbackTrace::default();
        let mut previous_error = None;
        loop {
            tokio::time::sleep(INTERVAL).await;
            let Some(before) = target() else { trace = Trace::default(); continue; };
            // Piggyback on the existing ID8.5 poll. A main audio grant change
            // doesn't invalidate a still-live, independently owned type 111.
            let instrument = pipeline.lock().instrument_video.clone();
            let queued_ns = monotonic_nanos();
            let result = control.request_metrics().await;
            if let Ok(reply) = &result {
                if reply.status() == 200 {
                    if let Some(line) = reply.cseq().and_then(|seq| video.instrument_metrics(
                        &pipeline, &instrument, before.clock.rtsp, seq, &reply.body, monotonic_nanos() / 1_000_000,
                    )) {
                        crate::media_log::offer(line);
                    }
                }
            }
            if target() != Some(before) { trace = Trace::default(); continue; }
            let now = monotonic_nanos();
            let detail = match result {
                Ok(reply) if reply.status() == 200 => {
                    let sample = (reply.body.len() <= 32 * 1024).then(|| trace.observe(before, now, &reply.body)).flatten();
                    let Some(fields) = sample else {
                        trace = Trace::default();
                        if previous_error != Some("no_matching_row") {
                            crate::emit_log(&format!("AUDIO-METRICS: RTSP#{} monoNs={now} streamConnectionID={} type={} result=no_matching_row",
                                before.clock.rtsp, before.clock.stream_id, before.clock.stream_type));
                            previous_error = Some("no_matching_row");
                        }
                        continue;
                    };
                    previous_error = None;
                    crate::emit_log(&format!("AUDIO-METRICS: RTSP#{} CSeq={:?} monoNs={now} queuedMonoNs={queued_ns} streamConnectionID={} type={} sr={} grant={} {fields}",
                        before.clock.rtsp, reply.cseq(), before.clock.stream_id, before.clock.stream_type, before.clock.rate, before.grant));
                    continue;
                }
                Ok(reply) if matches!(reply.status(), 404 | 405 | 451 | 501) => {
                    crate::emit_log(&format!("AUDIO-METRICS: RTSP#{} monoNs={now} status={} polling=disabled", before.clock.rtsp, reply.status()));
                    return;
                }
                Ok(_) => "rejected",
                Err(crate::rtsp::RequestError::Withdrawn) => continue,
                Err(_) => "request_failed",
            };
            if previous_error != Some(detail) {
                crate::emit_log(&format!("AUDIO-METRICS: RTSP#{} monoNs={now} result={detail}", before.clock.rtsp));
                previous_error = Some(detail);
            }
        }
    };
    tokio::select! {
        biased;
        _ = stop.notified() => {}
        _ = control.wait_for_control_close() => {}
        _ = polling => {}
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::bplist::Value;

    fn target(id: i64, stream_type: i64, grant: u64) -> Target {
        Target { clock: ClockTarget { rtsp: 12, stream_id: id, stream_type, rate: 48_000 }, grant }
    }

    fn row(stream_type: i64, first: i64, second: i64) -> Value {
        Value::dict(vec![("stty", Value::int(stream_type)), ("gaps", Value::int(first)),
            ("skip", Value::int(second))])
    }

    fn payload(rows: Vec<(&str, Value)>) -> Vec<u8> {
        crate::bplist::encode(&Value::dict(rows))
    }

    #[test]
    fn deltas_are_bound_to_decimal_stream_key_and_grant() {
        let mut trace = Trace::default();
        let pcm = target(81, 100, 0);
        let first = payload(vec![("81", row(100, 4, 8)), ("82", row(100, 17, 21)),
            ("83", row(101, 250, 300))]);
        assert!(trace.observe(pcm, 10, &first).unwrap().contains("baseline"));
        let next = payload(vec![("81", row(100, 7, 8)), ("82", row(100, 22, 30))]);
        let line = trace.observe(pcm, 20, &next).unwrap();
        assert!(line.contains("fromMonoNs=10"));
        assert!(line.contains("gapsDelta=3 skipDelta=0"));
        assert!(trace.observe(target(81, 100, 1), 30, &next).unwrap().contains("baseline"));
        assert!(trace.observe(target(82, 100, 1), 40, &next).unwrap().contains("baseline"));
    }

    #[test]
    fn ignores_mismatched_rows_and_rebaselines_a_reset() {
        let mut trace = Trace::default();
        let pcm = target(81, 100, 0);
        assert!(trace.observe(pcm, 10, &payload(vec![("81", row(101, 4, 8))])).is_none());
        trace.observe(pcm, 20, &payload(vec![("81", row(100, 4, 8))])).unwrap();
        let reset = trace.observe(pcm, 30, &payload(vec![("81", row(100, 1, 9))])).unwrap();
        assert!(reset.contains("reset=gaps"));
        assert!(reset.contains("skipDelta=1"));
        let next = trace.observe(pcm, 40, &payload(vec![("81", row(100, 2, 9))])).unwrap();
        assert!(next.contains("gapsDelta=1"));
    }

    #[test]
    fn aac_buffer_level_is_a_gauge_and_duplicate_rows_are_ambiguous() {
        let aac = target(82, 102, 0);
        let mut trace = Trace::default();
        let aac_row = |buffer, lost| Value::dict(vec![("stty", Value::int(102)),
            ("abms", Value::int(buffer)), ("lost", Value::int(lost))]);
        let first = payload(vec![("82", aac_row(240, 8))]);
        assert!(trace.observe(aac, 10, &first).unwrap().contains("abms=240"));
        assert!(trace.observe(aac, 20, &payload(vec![("82", aac_row(150, 12)),
            ("82", aac_row(40, 20))])).is_none());
        let line = trace.observe(aac, 30, &payload(vec![("82", aac_row(140, 10))])).unwrap();
        assert!(line.contains("lostDelta=2"));
        assert!(line.contains("abms=140"));
        assert!(!line.contains("abmsDelta"));
    }
}
