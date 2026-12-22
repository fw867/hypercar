//! 非阻塞 logcat 出口：实时线程只把行交给工作线程，由它去写 logd。
//!
//! 反馈、保活、音频、视频这几条实时回路每秒都要写一行日志。`__android_log_write`
//! 在 logd 忙的时候会阻塞，2026-12-16 下午的现场就是四条回路连同主线程一起停了
//! 2.3–3.3 秒（车机约 3 秒收不到任何包就复位会话）。这里 `log()` 只格式化并入队，
//! 真正会阻塞的写只发生在 `hypercar-logcat` 一个线程上；队列满了就计数丢弃，
//! 下一条写出前补一条「丢弃 N 行」，保证实时线程永不等待。
use log::{Level, LevelFilter, Log, Metadata, Record};
use once_cell::sync::OnceCell;
use std::{
    io,
    sync::{
        atomic::{AtomicUsize, Ordering},
        mpsc, Arc, OnceLock,
    },
};

const CAPACITY: usize = 256;
const TAG: &str = "HyperCar-Core";

static SINK: OnceLock<android_logger::AndroidLogger> = OnceLock::new();
static QUEUE: OnceCell<Option<Queue>> = OnceCell::new();

struct Queue {
    sender: mpsc::SyncSender<(Level, String)>,
    dropped: Arc<AtomicUsize>,
}

impl Queue {
    fn start(
        capacity: usize,
        mut write: impl FnMut(Level, &str) + Send + 'static,
    ) -> io::Result<Self> {
        let (sender, receiver) = mpsc::sync_channel::<(Level, String)>(capacity);
        let dropped = Arc::new(AtomicUsize::new(0));
        let overflow = dropped.clone();
        std::thread::Builder::new()
            .name("hypercar-logcat".into())
            .spawn(move || {
                while let Ok((level, line)) = receiver.recv() {
                    let count = overflow.swap(0, Ordering::Relaxed);
                    if count != 0 {
                        write(Level::Warn, &format!("LOG-NATIVE: logcat 队列已满，丢弃 {count} 行"));
                    }
                    write(level, &line);
                }
            })?;
        Ok(Self { sender, dropped })
    }

    fn offer(&self, level: Level, line: String) -> bool {
        if self.sender.try_send((level, line)).is_ok() {
            return true;
        }
        self.dropped.fetch_add(1, Ordering::Relaxed);
        false
    }
}

struct AsyncLogger;

impl Log for AsyncLogger {
    fn enabled(&self, metadata: &Metadata) -> bool {
        metadata.level() <= Level::Info
    }

    fn log(&self, record: &Record) {
        if !self.enabled(record.metadata()) {
            return;
        }
        let level = record.level();
        let line = record.args().to_string();
        match QUEUE.get() {
            Some(Some(queue)) => {
                queue.offer(level, line);
            }
            // 队列没起来（初始化之前、宿主机单测）：直接写，保持旧行为。
            _ => write_now(level, &line),
        }
    }

    fn flush(&self) {}
}

/// 同步写一行到 logcat。队列工作线程与 panic 钩子共用。
pub(crate) fn write_now(level: Level, line: &str) {
    if let Some(sink) = SINK.get() {
        sink.log(
            &Record::builder()
                .args(format_args!("{line}"))
                .level(level)
                .target(TAG)
                .build(),
        );
    }
}

/// 装上异步 logger；重复调用无害。
pub(crate) fn init() {
    let _ = SINK.set(android_logger::AndroidLogger::new(
        android_logger::Config::default()
            .with_max_level(LevelFilter::Info)
            .with_tag(TAG),
    ));
    QUEUE.get_or_init(|| match Queue::start(CAPACITY, write_now) {
        Ok(queue) => Some(queue),
        Err(error) => {
            write_now(Level::Warn, &format!("LOG-NATIVE: logcat 工作线程起不来：{error}"));
            None
        }
    });
    if log::set_boxed_logger(Box::new(AsyncLogger)).is_ok() {
        log::set_max_level(LevelFilter::Info);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration;

    #[test]
    fn a_stalled_writer_never_blocks_the_caller_and_reports_the_overflow() {
        let (started, wait) = mpsc::channel();
        let (release, blocked) = mpsc::channel();
        let (written, result) = mpsc::channel();
        let queue = Queue::start(1, move |level, line| {
            if line == "first" {
                started.send(()).unwrap();
                blocked.recv().unwrap();
            }
            written.send((level, line.to_string())).unwrap();
        })
        .unwrap();
        assert!(queue.offer(Level::Info, "first".into()));
        wait.recv_timeout(Duration::from_secs(1)).unwrap();
        // 写端卡住时，入队必须立刻返回：第二条进队列，第三条被丢弃并计数。
        assert!(queue.offer(Level::Info, "second".into()));
        assert!(!queue.offer(Level::Error, "overflow".into()));
        assert!(result.try_recv().is_err());
        release.send(()).unwrap();
        assert_eq!(
            result.recv_timeout(Duration::from_secs(1)).unwrap(),
            (Level::Info, "first".into())
        );
        let (level, overflow) = result.recv_timeout(Duration::from_secs(1)).unwrap();
        assert_eq!(level, Level::Warn);
        assert!(overflow.contains("丢弃 1 行"), "溢出提示：{}", overflow);
        assert_eq!(
            result.recv_timeout(Duration::from_secs(1)).unwrap(),
            (Level::Info, "second".into())
        );
    }
}
