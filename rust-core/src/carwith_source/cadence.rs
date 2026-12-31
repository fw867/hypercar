use std::time::{Duration, Instant};

// Count live source pictures before replay filtering and before the video queue.
// One instance per engine attachment, sampled by its existing health tick.
#[derive(Debug, Default)]
pub(crate) struct SourceCadence {
    connection: Option<u64>,
    start: Option<Instant>,
    pictures: u64,
    bytes: u64,
    syncs: u64,
    source_sps: Option<(u32, u32)>,
    last_picture: Option<Instant>,
    last_sync: Option<Instant>,
    max_gap: Duration,
    max_sync_gap: Option<Duration>,
}

impl SourceCadence {
    // Only the socket lifecycle changes the binding. A delayed health
    // snapshot must not reset a newer connection or discard its first IDR.
    pub(crate) fn bind(&mut self, connection: Option<u64>) {
        *self = Self { connection, ..Self::default() };
    }

    pub(super) fn reset_window(&mut self) {
        self.bind(self.connection);
    }

    pub(super) fn observe_live(&mut self, now: Instant, sync: bool, bytes: usize,
                              codec: crate::video_format::VideoCodec, nals: &[&[u8]]) {
        // Sample only the first live sync of this reporting window. Never substitute
        // INIT/ACK dimensions or parameter sets from a cached GOP for an absent SPS.
        if self.connection.is_some() && sync && self.syncs == 0 {
            self.source_sps = crate::carlife::source_dimensions_from_nals(codec, nals);
        }
        self.observe(now, sync, bytes);
    }

    fn observe(&mut self, now: Instant, sync: bool, bytes: usize) {
        if self.connection.is_none() { return; }
        self.start.get_or_insert(now);
        self.pictures += 1;
        self.bytes += bytes as u64;
        if let Some(prev) = self.last_picture.replace(now) {
            self.max_gap = self.max_gap.max(now.saturating_duration_since(prev));
        }
        if sync {
            self.syncs += 1;
            if let Some(prev) = self.last_sync.replace(now) {
                self.max_sync_gap = self.max_sync_gap.max(Some(now.saturating_duration_since(prev)));
            }
        }
    }

    pub(crate) fn report(&mut self, connection: Option<u64>, now: Instant) -> Option<String> {
        if self.connection != connection { return None; }
        let elapsed = now.saturating_duration_since(self.start?);
        if elapsed < Duration::from_secs(10) { return None; }
        let ms = |d: Option<Duration>| d.map_or_else(|| "na".to_string(), |v| v.as_millis().to_string());
        let age = |t: Option<Instant>| ms(t.map(|t| now.saturating_duration_since(t)));
        let sps = self.source_sps.map_or_else(|| "na".to_string(), |(w, h)| format!("{w}x{h}"));
        let report = format!("conn={} windowMs={} frames={} fps={:.2} kbps={:.0} maxGapMs={} idleMs={} idrs={} maxIdrGapMs={} idrAgeMs={} sourceSps={sps}",
            connection?, elapsed.as_millis(), self.pictures, self.pictures as f64 / elapsed.as_secs_f64(),
            self.bytes as f64 * 0.008 / elapsed.as_secs_f64(), self.max_gap.as_millis(),
            age(self.last_picture), self.syncs, ms(self.max_sync_gap), age(self.last_sync));
        *self = Self { connection, start: Some(now), last_picture: self.last_picture,
            last_sync: self.last_sync, ..Self::default() };
        Some(report)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn tcp_attachment_counts_first_picture_without_waiting_for_health_tick() {
        use std::sync::Arc;
        use parking_lot::Mutex;
        use crate::screen::{ScreenCipher, ScreenSender};
        let pipeline = Arc::new(Mutex::new(crate::pipeline::Pipeline::new()));
        let stats = Arc::new(Mutex::new(SourceCadence::default()));
        pipeline.lock().source_cadence = Some(stats.clone());
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let now = Instant::now();
        for id in [7, 8] {
            let socket = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let _peer = listener.accept().await.unwrap();
            let mut sender = ScreenSender::new(socket.into_split().1, ScreenCipher::ChaCha([1;32]), 2736, 800, false);
            sender.attach_diagnostics(pipeline.clone(), id);
            let start = now + Duration::from_secs(id * 20);
            stats.lock().observe(start, true, 128);
            let end = start + Duration::from_secs(10);
            assert!(stats.lock().report(Some(id - 1), end).is_none());
            let report = stats.lock().report(Some(id), end).unwrap();
            assert!(report.contains("frames=1 ") && report.contains("idrs=1 "), "{report}");
            pipeline.lock().retire_video_tcp();
            stats.lock().observe(end, false, 128);
            assert!(stats.lock().report(Some(id), end + Duration::from_secs(10)).is_none());
        }
    }

    #[test]
    fn hevc_source_size_expires_with_its_reporting_window() {
        let mut stats = SourceCadence::default();
        let start = Instant::now();
        let sps = crate::hevc::tests::fixture_sps();
        stats.bind(Some(1));
        stats.observe_live(start, true, 1024, crate::video_format::VideoCodec::Hevc,
            &[&[0x40, 1, 12], &sps, &[0x44, 1, 0xc0], &[38, 1, 0x80]]);
        assert!(stats.report(Some(1), start + Duration::from_secs(10)).unwrap().contains("sourceSps=1920x1080"));
        assert!(stats.report(Some(1), start + Duration::from_secs(20)).unwrap().contains("sourceSps=na"));
    }

    #[test]
    fn gaps_cross_windows_but_never_cross_connections() {
        let mut stats = SourceCadence::default();
        let start = Instant::now();
        let at = |s| start + Duration::from_secs(s);
        stats.bind(Some(1));
        stats.observe(start, true, 1250);
        assert!(stats.report(Some(1), at(9)).is_none());
        let first = stats.report(Some(1), at(10)).unwrap();
        assert!(first.contains("frames=1 fps=0.10 kbps=1"));
        stats.observe(at(11), true, 300);
        let second = stats.report(Some(1), at(20)).unwrap();
        assert!(second.contains("idrs=1 maxIdrGapMs=11000 idrAgeMs=9000"));
        assert!(stats.report(Some(1), at(30)).unwrap().contains("frames=0 fps=0.00"));
        stats.observe(at(31), true, 300);
        stats.bind(None);
        stats.observe(at(32), true, 300);
        stats.bind(Some(2));
        stats.observe(at(33), true, 300);
        assert!(stats.report(Some(1), at(43)).is_none());
        assert!(stats.report(None, at(43)).is_none());
        let third = stats.report(Some(2), at(43)).unwrap();
        assert!(third.contains("conn=2 windowMs=10000 frames=1"));
        assert!(third.contains("maxIdrGapMs=na"));
        assert!(stats.report(None, at(52)).is_none());
    }
}
