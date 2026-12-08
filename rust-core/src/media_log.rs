//! Bounded handoff for diagnostics emitted by the audio, video and feedback loops.
use jni::objects::GlobalRef;
use once_cell::sync::OnceCell;
use std::{
    sync::{Arc, atomic::{AtomicUsize, Ordering}, mpsc as std_mpsc},
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};
use tokio::sync::mpsc;

const CAPACITY: usize = 128;
static QUEUE: OnceCell<Option<Queue>> = OnceCell::new();

struct Diagnostic {
    line: String,
    wall_ms: i64,
    listener: Option<GlobalRef>,
}

enum Entry {
    Line(Diagnostic),
    Barrier(std_mpsc::Sender<()>),
}

struct Queue {
    sender: mpsc::Sender<Entry>,
    dropped: Arc<AtomicUsize>,
}

impl Queue {
    fn start(capacity: usize, mut write: impl FnMut(Diagnostic) + Send + 'static) -> std::io::Result<Self> {
        let (sender, mut receiver) = mpsc::channel(capacity);
        let dropped = Arc::new(AtomicUsize::new(0));
        let overflow = dropped.clone();
        std::thread::Builder::new().name("hypercar-media-log".into()).spawn(move || {
            while let Some(entry) = receiver.blocking_recv() {
                match entry {
                    Entry::Line(record) => {
                        let count = overflow.swap(0, Ordering::Relaxed);
                        if count != 0 {
                            write(Diagnostic {
                                line: format!("MEDIA-NATIVE-LOG: queue full, dropped {count} diagnostics"),
                                wall_ms: record.wall_ms,
                                listener: record.listener.clone(),
                            });
                        }
                        write(record);
                    }
                    Entry::Barrier(done) => { let _ = done.send(()); }
                }
            }
        })?;
        Ok(Self { sender, dropped })
    }

    fn offer(&self, record: Diagnostic) -> bool {
        if self.sender.try_send(Entry::Line(record)).is_ok() { return true; }
        self.dropped.fetch_add(1, Ordering::Relaxed);
        false
    }

    fn flush(&self, timeout: Duration) {
        let (done, wait) = std_mpsc::channel();
        let deadline = Instant::now() + timeout;
        let mut barrier = Entry::Barrier(done);
        loop {
            match self.sender.try_send(barrier) {
                Ok(()) => { let _ = wait.recv_timeout(deadline.saturating_duration_since(Instant::now())); return; }
                Err(mpsc::error::TrySendError::Closed(_)) => return,
                Err(mpsc::error::TrySendError::Full(entry)) => { barrier = entry; }
            }
            let remaining = deadline.saturating_duration_since(Instant::now());
            if remaining.is_zero() { return; }
            std::thread::sleep(remaining.min(Duration::from_millis(5)));
        }
    }
}

// Called by JNI initialization before the media loops can start.
pub(crate) fn init() {
    QUEUE.get_or_init(|| match Queue::start(CAPACITY, |record| {
        log::info!("{}", record.line);
        if let Some(listener) = record.listener {
            crate::with_env(|env| env.with_local_frame(16, |env| {
                let line = env.new_string(record.line)?;
                env.call_method(listener.as_obj(), "onQueuedMediaDiagnostic", "(Ljava/lang/String;J)V",
                    &[(&line).into(), record.wall_ms.into()]).map(|_| ())
            }));
        }
    }) {
        Ok(queue) => Some(queue),
        Err(error) => { log::warn!("MEDIA-NATIVE-LOG: unable to start worker: {error}"); None }
    });
}

pub(crate) fn offer(line: String) {
    let Some(Some(queue)) = QUEUE.get() else { return; };
    let listener = crate::callback_context::current().and_then(|context| context.listener);
    let wall_ms = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_millis() as i64;
    queue.offer(Diagnostic { line, wall_ms, listener });
}

pub(crate) fn flush_for_export() {
    if let Some(Some(queue)) = QUEUE.get() { queue.flush(Duration::from_secs(1)); }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_stalled_writer_drops_overflow_and_keeps_enqueue_times() {
        let (started, wait) = std_mpsc::channel();
        let (release, blocked) = std_mpsc::channel();
        let (written, result) = std_mpsc::channel();
        let queue = Queue::start(1, move |record| {
            if record.line == "first" {
                started.send(()).unwrap();
                blocked.recv().unwrap();
            }
            written.send((record.line, record.wall_ms)).unwrap();
        }).unwrap();
        let record = |line: &str, wall_ms| Diagnostic { line: line.into(), wall_ms, listener: None };
        assert!(queue.offer(record("first", 500)));
        wait.recv_timeout(Duration::from_secs(1)).unwrap();
        assert!(queue.offer(record("second", 600)));
        assert!(!queue.offer(record("overflow", 700)));
        assert!(result.try_recv().is_err());
        release.send(()).unwrap();
        assert_eq!(result.recv_timeout(Duration::from_secs(1)).unwrap(), ("first".into(), 500));
        let (overflow, _) = result.recv_timeout(Duration::from_secs(1)).unwrap();
        assert!(overflow.contains("dropped 1"));
        assert_eq!(result.recv_timeout(Duration::from_secs(1)).unwrap(), ("second".into(), 600));
    }

    #[test]
    fn export_barrier_observes_previously_accepted_lines() {
        let (written, result) = std_mpsc::channel();
        let queue = Queue::start(1, move |record| written.send(record.line).unwrap()).unwrap();
        assert!(queue.offer(Diagnostic { line: "retired stream".into(), wall_ms: 500, listener: None }));
        queue.flush(Duration::from_secs(1));
        assert_eq!(result.try_recv().unwrap(), "retired stream");
    }
}
