use std::collections::VecDeque;
use std::sync::{Arc, atomic::{AtomicBool, Ordering}};
use std::time::Duration;

use parking_lot::Mutex;
use tokio::sync::mpsc;

use crate::timing::monotonic_nanos;

const CAPACITY: usize = 128;

#[derive(Default)]
struct Buffer {
    lines: VecDeque<(String, bool)>,
    // Includes queued terminals and requests that still owe a terminal.
    terminal_slots: usize,
    dropped_detail: usize,
    untraced_requests: usize,
}

impl Buffer {
    fn reserve_terminal(&mut self) -> bool {
        if self.terminal_slots == CAPACITY {
            self.untraced_requests += 1;
            return false;
        }
        self.terminal_slots += 1;
        true
    }

    fn push(&mut self, line: String, terminal: bool) {
        if self.lines.len() == CAPACITY {
            self.dropped_detail += 1;
            if !terminal { return; }
            // A reserved terminal always has either a free slot or a detail to replace.
            let detail = self.lines.iter().position(|(_, terminal)| !terminal).unwrap();
            self.lines.remove(detail);
        }
        self.lines.push_back((line, terminal));
    }

    fn take(&mut self) -> (VecDeque<(String, bool)>, usize, usize) {
        let lines = std::mem::take(&mut self.lines);
        self.terminal_slots -= lines.iter().filter(|(_, terminal)| *terminal).count();
        (lines, std::mem::take(&mut self.dropped_detail), std::mem::take(&mut self.untraced_requests))
    }
}

pub(super) struct Queue {
    buffer: Arc<Mutex<Buffer>>,
    wake: mpsc::Sender<()>,
}

impl Queue {
    pub(super) fn start(rtsp: u64) -> Self {
        let (queue, mut wake) = Self::new();
        let buffer = queue.buffer.clone();
        let context = crate::callback_context::current();
        tokio::spawn(async move {
            while wake.recv().await.is_some() {
                let (lines, dropped, untraced) = buffer.lock().take();
                if lines.is_empty() && dropped == 0 && untraced == 0 { continue; }
                let context = context.clone();
                let worker = tokio::task::spawn_blocking(move || {
                    let write = || {
                        if dropped != 0 || untraced != 0 {
                            crate::emit_log(&format!("ID9-150: RTSP#{rtsp} overflow detail_dropped={dropped} requests_untraced={untraced}"));
                        }
                        for (line, _) in lines { crate::emit_log(&line); }
                    };
                    match context {
                        Some(context) => crate::callback_context::sync_scope(context, write),
                        None => write(),
                    }
                });
                if worker.await.is_err() { break; }
            }
        });
        queue
    }

    pub(super) fn new() -> (Self, mpsc::Receiver<()>) {
        let (wake, receiver) = mpsc::channel(1);
        (Self { buffer: Arc::default(), wake }, receiver)
    }

    pub(super) fn detail(&self, line: String) {
        self.buffer.lock().push(line, false);
        let _ = self.wake.try_send(());
    }

    #[cfg(test)]
    pub(super) fn take_lines(&self) -> Vec<String> {
        self.buffer.lock().take().0.into_iter().map(|(line, _)| line).collect()
    }
}

pub(super) struct Request {
    queue: Arc<Queue>,
    prefix: String,
    queued_ns: u64,
    finished: AtomicBool,
}

impl Request {
    pub(super) fn start(queue: Arc<Queue>, rtsp: u64, cseq: i32, stage: &str, timeout: Duration) -> Option<RequestGuard> {
        if !queue.buffer.lock().reserve_terminal() {
            let _ = queue.wake.try_send(());
            return None;
        }
        let request = Arc::new(Self {
            queue,
            prefix: format!("ID9-150: RTSP#{rtsp} CSeq={cseq} {stage}"),
            queued_ns: monotonic_nanos(),
            finished: AtomicBool::new(false),
        });
        request.detail(&format!("queued mono_ms={} timeout_ms={}", request.queued_ns / 1_000_000, timeout.as_millis()));
        Some(RequestGuard(request))
    }

    pub(super) fn detail(&self, detail: &str) {
        self.queue.detail(format!("{} {detail}", self.prefix));
    }

    pub(super) fn finish(&self, outcome: &str, at_ns: u64) {
        if self.finished.swap(true, Ordering::Relaxed) { return; }
        let elapsed_ms = at_ns.saturating_sub(self.queued_ns) / 1_000_000;
        self.queue.buffer.lock().push(
            format!("{} {outcome} mono_ms={} elapsed_ms={elapsed_ms}", self.prefix, at_ns / 1_000_000),
            true,
        );
        let _ = self.queue.wake.try_send(());
    }
}

pub(super) struct RequestGuard(pub(super) Arc<Request>);

impl Drop for RequestGuard {
    fn drop(&mut self) {
        self.0.finish("cancelled", monotonic_nanos());
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn idc23_full_queue_preserves_terminals_and_reports_untraced_requests() {
        let (queue, _wake) = Queue::new();
        let queue = Arc::new(queue);
        let guards = (0..CAPACITY).map(|cseq| {
            Request::start(queue.clone(), 1, cseq as i32, "feedback", Duration::from_secs(3)).unwrap()
        }).collect::<Vec<_>>();
        assert!(Request::start(queue.clone(), 1, CAPACITY as i32, "feedback", Duration::from_secs(3)).is_none());
        drop(guards);
        let (lines, dropped, untraced) = queue.buffer.lock().take();
        assert_eq!((lines.len(), dropped, untraced), (CAPACITY, CAPACITY, 1));
        for (cseq, (line, terminal)) in lines.iter().enumerate() {
            assert!(*terminal && line.contains(&format!("CSeq={cseq} feedback cancelled")));
        }
    }
}
