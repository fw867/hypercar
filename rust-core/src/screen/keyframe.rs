//! Track observations independently on either side of optional transcoding. A picture
//! dequeued after a request can already have been queued or be a cached replay.
use crate::video_format::{FrameOrigin, VideoCodec};
use parking_lot::Mutex;
use std::collections::VecDeque;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use tokio::time::Instant;

const MAX_PENDING: usize = 8;
const RETURN_SYNC_INTERVAL: std::time::Duration = std::time::Duration::from_secs(1);

#[derive(Clone, Copy, Debug)]
struct Request {
    id: u64, reason: &'static str, at_ms: u64,
    source: bool, sender: bool, written: bool,
}

#[derive(Clone, Copy)]
enum Stage { Source { queue_age_ms: Option<u64> }, Sender, Written }

#[derive(Default, Debug)]
struct Requests {
    sequence: u64, pending: VecDeque<Request>, released: bool,
    m2pro_recovery: Option<M2ProRecovery>,
    m2pro_promoted: bool,
    m2pro_idle_retry: Option<Instant>,
    picture_started: bool,
    screen: ScreenGrant,
    reset: ScreenReset,
    ordinary_reset: bool,
    // Only the most recent Lincoln requestUI may publish its config after ACK.
    lincoln_ui: Option<ScreenReset>,
}

// Captured on the event reader, before the business ACK. The CMD writer
// shares only this small lock, never the pipeline or the RTSP modes lock.
#[derive(Clone, Debug, Default)]
pub(crate) struct ScreenReset(Arc<Mutex<ResetState>>);

#[derive(Clone, Copy, Debug, Default, PartialEq)]
enum ResetState {
    #[default]
    Open,
    // Only for the first M2PRO handoff. A committed CMD survives promotion,
    // but a queued CMD and its old picture must each lose their authority.
    M2ProStart(Option<Instant>),
    WritingIdr,
    Cancelled,
}

impl ResetState {
    fn can_request(self) -> bool { matches!(self, Self::Open | Self::M2ProStart(None)) }

    fn mark_requested(&mut self) {
        if let Self::M2ProStart(sent) = self { *sent = Some(Instant::now()); }
    }
}

impl ScreenReset {
    pub(crate) fn valid(&self) -> bool { self.0.lock().can_request() }

    pub(super) fn claim_local_request(&self) -> bool {
        let mut state = self.0.lock();
        if !state.can_request() { return false; }
        state.mark_requested();
        true
    }

    pub(crate) fn try_prefix(&self, write: &mut dyn FnMut() -> std::io::Result<usize>)
        -> Option<std::io::Result<usize>> {
        let mut state = self.0.lock();
        if !state.can_request() { return None; }
        let result = write();
        if matches!(result, Ok(n) if n > 0) { state.mark_requested(); }
        Some(result)
    }

    // Serialize the two sockets' first bytes, including the transition to
    // WritingIdr. Once a record starts, its tail must finish outside the lock.
    fn try_idr_prefix(&self, write: &mut dyn FnMut() -> std::io::Result<usize>)
        -> Option<std::io::Result<usize>> {
        let mut state = self.0.lock();
        if matches!(*state, ResetState::WritingIdr | ResetState::Cancelled) { return None; }
        let result = write();
        if matches!(result, Ok(n) if n > 0) { *state = ResetState::WritingIdr; }
        Some(result)
    }

    pub(crate) fn cancel(&self) { *self.0.lock() = ResetState::Cancelled; }
}

// Only the main screen with a retained socket participates. Resource-managed
// transports have their own install/promotion and preview rules.
#[derive(Debug, Default)]
enum ScreenGrant {
    #[default]
    Initial,
    Taken,
    Returning { window: ReturnWindow, last_request: Option<Instant> },
    Restored(Instant),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct ReturnWindow {
    pub grant: u64,
    pub since: Instant,
    source_us: Option<u64>,
}

impl ReturnWindow {
    pub(super) fn new(grant: u64, carlife: bool) -> Self {
        // CarLife stamps each AU at ingress, before distribution and the pump
        // queue. Local producers can supply a different PTS time base.
        let source_us = carlife.then(|| crate::timing::monotonic_nanos() / 1000);
        Self { grant, since: Instant::now(), source_us }
    }

    pub fn accepts(self, queued_at: Option<Instant>, pts_us: u64, origin: FrameOrigin) -> bool {
        origin == FrameOrigin::Live && queued_at.is_some_and(|at| at >= self.since)
            && self.source_us.is_none_or(|floor| pts_us >= floor)
    }
}

pub(super) enum SyncAction {
    Ordinary(ScreenReset),
    Suppress,
    Request(ScreenReset),
}

pub(super) enum ConfigRequest {
    Lincoln,
    M2Pro { promoted: bool },
}

#[derive(Debug)]
enum M2ProRecovery {
    Pending(tokio::time::Instant),
    Written(tokio::time::Instant),
}

impl Requests {
    fn renew_reset(&mut self) {
        if let Some(ui) = self.lincoln_ui.take() { ui.cancel(); }
        self.renew_picture();
    }

    fn renew_picture(&mut self) {
        self.reset.cancel();
        self.reset = ScreenReset::default();
        self.m2pro_idle_retry = None;
        self.ordinary_reset = false;
    }

    fn push(&mut self, reason: &'static str, at_ms: u64) -> (Request, Option<Request>) {
        self.sequence += 1;
        let request = Request { id: self.sequence, reason, at_ms, source: false, sender: false, written: false };
        let evicted = if self.pending.len() == MAX_PENDING { self.pending.pop_front() } else { None };
        self.pending.push_back(request);
        (request, evicted)
    }

    fn observe(&mut self, stage: Stage, cutoff: u64) -> Vec<Request> {
        let mut seen = Vec::new();
        for r in self.pending.iter_mut().take_while(|r| r.id <= cutoff) {
            let flag = match stage {
                Stage::Source { .. } => &mut r.source,
                Stage::Sender => &mut r.sender,
                Stage::Written if r.sender => &mut r.written,
                Stage::Written => continue,
            };
            if !*flag { *flag = true; seen.push(*r); }
        }
        self.pending.retain(|r| !(r.source && r.written));
        seen
    }
}

#[derive(Debug)]
pub(crate) struct Trace {
    engine: u64,
    pub(super) control: Option<u64>,
    pub(super) connection: u64,
    requests: Mutex<Requests>,
    /// Fast path for ordinary access units when nobody has requested a keyframe.
    pending_through: AtomicU64,
    // Bound to this installed type 110, independent of diagnostic queue eviction.
    replay_config: AtomicBool,
    returning: AtomicBool,
}

pub(super) fn now_ms() -> u64 { crate::timing::monotonic_nanos() / 1_000_000 }

pub(crate) fn sync_frame(codec: VideoCodec, nals: &[&[u8]]) -> Option<&'static str> {
    nals.iter().find_map(|nal| match codec {
        VideoCodec::H264 => (super::nal_type(nal) == 5).then_some("idr"),
        VideoCodec::Hevc => match crate::hevc::nal_type(nal) {
            Some(19 | 20) => Some("idr"),
            Some(21) => Some("cra"),
            _ => None,
        },
    })
}

impl Trace {
    pub(super) fn new(engine: u64, control: Option<u64>, connection: u64) -> Self {
        Self { engine, control, connection, requests: Mutex::default(), pending_through: AtomicU64::new(0),
            replay_config: AtomicBool::new(false), returning: AtomicBool::new(false) }
    }

    pub(super) fn ownership_changed(&self, allowed: bool, grant: u64, carlife: bool) {
        let mut r = self.requests.lock();
        if r.released { return; }
        if !allowed {
            r.renew_reset();
            r.screen = ScreenGrant::Taken;
            self.returning.store(false, Ordering::Release);
        } else if matches!(r.screen, ScreenGrant::Initial | ScreenGrant::Taken) {
            // The caller has observed an actual closed -> open transition. Take
            // may predate this sender (initial /info or SETUP still pending).
            let window = ReturnWindow::new(grant, carlife);
            r.renew_reset();
            r.screen = ScreenGrant::Returning { window, last_request: None };
            self.returning.store(true, Ordering::Release);
        }
    }

    pub(super) fn pending_return(&self) -> Option<ReturnWindow> {
        if !self.returning.load(Ordering::Acquire) { return None; }
        match self.requests.lock().screen {
            ScreenGrant::Returning { window, .. } => Some(window),
            _ => None,
        }
    }

    pub(crate) fn reset_token(&self) -> ScreenReset { self.requests.lock().reset.clone() }

    // Reserve the UI request before its ACK. A bare IDR already in flight for
    // forceKeyFrame must not consume Lincoln's new config + IDR request.
    pub(crate) fn lincoln_ui_token(&self) -> ScreenReset {
        let mut r = self.requests.lock();
        if !r.released && matches!(r.screen, ScreenGrant::Initial | ScreenGrant::Restored(_))
            && *r.reset.0.lock() != ResetState::Cancelled {
            // A duplicate UI after a successful return will be debounced. It
            // cannot replace a forceKeyFrame still waiting for dispatch.
            if !r.ordinary_reset && matches!(r.screen, ScreenGrant::Restored(at) if at.elapsed() < RETURN_SYNC_INTERVAL) {
                return r.reset.clone();
            }
            // An active bare IDR needs a separate configuration request.
            if r.ordinary_reset { r.screen = ScreenGrant::Initial; }
            r.renew_reset();
            // The ACK can be delayed long enough for another forceKeyFrame
            // or a sender retry to start and finish an unrelated bare IDR.
            let ui = ScreenReset::default();
            r.lincoln_ui = Some(ui.clone());
            return ui;
        }
        r.reset.clone()
    }

    // Untake opens the M2PRO gate before its ACK. An IDR in that interval
    // must invalidate the delayed request even before it enters the CMD queue.
    pub(crate) fn m2pro_start_token(&self) -> ScreenReset {
        let mut r = self.requests.lock();
        // Serialize with the actual CMD prefix. Copy only a successful write,
        // never a queued request, WouldBlock or a previous source's permit.
        let previous = std::mem::replace(&mut *r.reset.0.lock(), ResetState::Cancelled);
        let sent = if let ResetState::M2ProStart(at) = previous { at } else { None };
        r.reset = ScreenReset(Arc::new(Mutex::new(ResetState::M2ProStart(sent))));
        // The only response to the temporary RESET could have been captured
        // before Untake. An idle source won't deliver deltas to drive a retry.
        r.m2pro_idle_retry = sent.map(|_| Instant::now());
        r.ordinary_reset = true;
        r.reset.clone()
    }

    pub(super) fn m2pro_idle_retry(&self) -> Option<ScreenReset> {
        let mut r = self.requests.lock();
        if r.released || r.picture_started || r.m2pro_idle_retry?.elapsed() < RETURN_SYNC_INTERVAL { return None; }
        r.m2pro_idle_retry = None;
        Some(r.reset.clone())
    }

    pub(super) fn picture_started(&self) -> bool { self.requests.lock().picture_started }

    pub(crate) fn source_changed(&self) {
        let mut r = self.requests.lock();
        r.renew_reset();
        if let ScreenGrant::Returning { last_request, .. } = &mut r.screen { *last_request = None; }
    }

    #[cfg(test)]
    pub(super) fn return_sync(&self, reason: &str, received: Option<&ScreenReset>) -> SyncAction {
        self.screen_sync(reason, received, None)
    }

    pub(super) fn screen_sync(&self, reason: &str, received: Option<&ScreenReset>, config: Option<ConfigRequest>) -> SyncAction {
        let mut r = self.requests.lock();
        if matches!(config, Some(ConfigRequest::Lincoln)) && !r.released &&
            received.zip(r.lincoln_ui.as_ref()).is_some_and(|(token, ui)| Arc::ptr_eq(&token.0, &ui.0)) {
            // Promote the reserved UI token only for this sender and source.
            // Retirement cancels the active reset even before the sender drops.
            if *r.reset.0.lock() == ResetState::Cancelled { return SyncAction::Suppress; }
            r.reset.cancel();
            r.reset = r.lincoln_ui.take().unwrap();
            r.ordinary_reset = false;
        }
        if r.released || received.is_some_and(|token| !Arc::ptr_eq(&token.0, &r.reset.0)) {
            return SyncAction::Suppress;
        }
        let state = *r.reset.0.lock();
        if !matches!(state, ResetState::Open | ResetState::M2ProStart(_)) &&
            !(state == ResetState::WritingIdr && matches!(config, Some(ConfigRequest::M2Pro { .. }))) {
            return SyncAction::Suppress;
        }
        match &mut r.screen {
            ScreenGrant::Taken => SyncAction::Suppress,
            ScreenGrant::Returning { last_request, .. } => {
                if last_request.is_some_and(|at| at.elapsed() < RETURN_SYNC_INTERVAL) { return SyncAction::Suppress; }
                *last_request = Some(Instant::now());
                SyncAction::Request(r.reset.clone())
            }
            ScreenGrant::Restored(at) if reason == "requestUI" && at.elapsed() < RETURN_SYNC_INTERVAL => SyncAction::Suppress,
            _ if reason == "screen_return" => SyncAction::Suppress,
            _ => {
                // Publish config and reserve the new token under the same lock
                // used for the first IDR byte, including delayed M2PRO requests.
                match config {
                    Some(ConfigRequest::Lincoln) => self.request_config(),
                    Some(ConfigRequest::M2Pro { promoted }) => {
                        if !self.arm_m2pro_config(&mut r, promoted) { return SyncAction::Suppress; }
                        if state == ResetState::WritingIdr { r.renew_reset(); }
                    }
                    None => {}
                }
                r.ordinary_reset = true;
                // A delayed ACK cannot queue a second startup RESET to run
                // after CMD cooldown. Only an actual later retry can rearm it.
                if let ResetState::M2ProStart(Some(at)) = state {
                    if (received.is_some() && reason == "forceKeyFrame") || at.elapsed() < RETURN_SYNC_INTERVAL {
                        return SyncAction::Suppress;
                    }
                    r.m2pro_idle_retry = None;
                    *r.reset.0.lock() = ResetState::M2ProStart(None);
                }
                SyncAction::Ordinary(r.reset.clone())
            }
        }
    }

    pub(super) fn picture_token(&self) -> Option<ScreenReset> {
        let r = self.requests.lock();
        (r.ordinary_reset || matches!(r.screen, ScreenGrant::Returning { .. })).then(|| r.reset.clone())
    }

    pub(super) fn finish_picture(&self, token: &ScreenReset) {
        let mut r = self.requests.lock();
        // A source change also replaces this token, even within the same grant.
        if !Arc::ptr_eq(&token.0, &r.reset.0) || *token.0.lock() != ResetState::WritingIdr { return; }
        // A successful picture only completes the request that started it.
        r.renew_picture();
        if matches!(r.screen, ScreenGrant::Returning { .. }) {
            r.screen = ScreenGrant::Restored(Instant::now());
            self.returning.store(false, Ordering::Release);
        }
    }

    pub(super) fn can_publish_picture(&self) -> bool {
        matches!(self.requests.lock().screen, ScreenGrant::Initial | ScreenGrant::Restored(_))
    }

    // Caller takes the external source lock first. Hold the grant lock only
    // around try_write, never across socket readiness or a partial write.
    pub(super) fn try_prefix(&self, grant: Option<u64>, picture: Option<&ScreenReset>,
        write: &mut dyn FnMut() -> std::io::Result<usize>)
        -> Option<std::io::Result<usize>> {
        let mut r = self.requests.lock();
        let result = match r.screen {
            ScreenGrant::Taken => None,
            ScreenGrant::Returning { window, .. } if Some(window.grant) != grant => None,
            _ => match picture {
                Some(token) if !Arc::ptr_eq(&token.0, &r.reset.0) => None,
                // An intervening requestUI can still require a fresh VideoConfig.
                Some(token) if !self.replay_config.load(Ordering::Acquire) => token.try_idr_prefix(write),
                _ => Some(write()),
            },
        };
        if picture.is_some() && matches!(result, Some(Ok(n)) if n > 0) { r.picture_started = true; }
        result
    }

    pub(super) fn request_config(&self) { self.replay_config.store(true, Ordering::Release); }

    // Keep one recovery on this TCP connection until the picture, not just avcC,
    // has actually been written. Match the producer's one-second sync retry.
    #[cfg(test)]
    fn request_m2pro_config(&self, promoted: bool) -> bool {
        self.arm_m2pro_config(&mut self.requests.lock(), promoted)
    }

    fn arm_m2pro_config(&self, requests: &mut Requests, promoted: bool) -> bool {
        use M2ProRecovery::*;
        if requests.released { return false; }
        // A pre-Untake request must not debounce the first request after promotion.
        if promoted && !requests.m2pro_promoted {
            requests.m2pro_promoted = true;
            requests.m2pro_recovery = None;
        }
        match requests.m2pro_recovery {
            Some(Pending(at) | Written(at)) if at.elapsed() < std::time::Duration::from_secs(1) => return false,
            Some(Pending(_)) => {} // Retry a silent producer without re-arming avcC.
            _ => self.request_config(),
        }
        requests.m2pro_recovery = Some(Pending(tokio::time::Instant::now()));
        true
    }

    pub(super) fn wants_m2pro_preview(&self) -> bool {
        let requests = self.requests.lock();
        !requests.released && requests.m2pro_promoted &&
            matches!(requests.m2pro_recovery, Some(M2ProRecovery::Pending(_)))
    }

    pub(super) fn recovery_written(&self) {
        let mut requests = self.requests.lock();
        // A request that arrived during an earlier IDR has not been consumed yet.
        if matches!(requests.m2pro_recovery, Some(M2ProRecovery::Pending(_))) &&
            !self.replay_config.load(Ordering::Acquire) {
            requests.m2pro_recovery = Some(M2ProRecovery::Written(tokio::time::Instant::now()));
        }
    }

    pub(super) fn take_config_request(&self) -> bool {
        self.replay_config.load(Ordering::Acquire) && self.replay_config.swap(false, Ordering::AcqRel)
    }

    pub(super) fn watermark(&self) -> u64 { self.pending_through.load(Ordering::Acquire) }

    #[cfg(test)]
    pub(crate) fn pending_with_reason(&self, reason: &str) -> usize {
        self.requests.lock().pending.iter().filter(|r| r.reason == reason).count()
    }

    fn emit(&self, at: u64, event: &str, r: Request, detail: std::fmt::Arguments<'_>) {
        crate::emit_media_trace(at, event, &format!(
            "engine={} RTSP#{} conn={} request={} reason={} elapsed_ms={} {detail}",
            self.engine, self.control.unwrap_or(0), self.connection, r.id, r.reason, at.saturating_sub(r.at_ms)));
    }

    fn end(&self, at: u64, r: Request, why: &str) {
        self.emit(at, "keyframe_end", r, format_args!(
            "status={why} source_sync={} sender_sync={} tcp_written={}", r.source, r.sender, r.written));
    }

    pub(super) fn request(&self, reason: &'static str) {
        let at = now_ms();
        let (r, evicted) = {
            let mut requests = self.requests.lock();
            if requests.released { return; }
            let result = requests.push(reason, at);
            self.pending_through.store(result.0.id, Ordering::Release);
            result
        };
        if let Some(old) = evicted { self.end(at, old, "capacity"); }
        self.emit(at, "keyframe_request", r, format_args!("status=requested"));
    }

    fn observe(&self, stage: Stage, cutoff: u64, codec: VideoCodec, frame: &str, pts_us: u64, origin: FrameOrigin, wire: usize) {
        if cutoff == 0 { return; }
        let at = now_ms();
        let seen = {
            let mut requests = self.requests.lock();
            let seen = requests.observe(stage, cutoff);
            if requests.pending.is_empty() { self.pending_through.store(0, Ordering::Release); }
            seen
        };
        let event = match stage { Stage::Source { .. } => "keyframe_source_sync", Stage::Sender => "keyframe_sender_sync",
            Stage::Written => "keyframe_tcp_write" };
        for r in seen {
            let detail = match stage {
                Stage::Source { queue_age_ms } => format!(" queue_age_ms={}", queue_age_ms.map_or(-1, i128::from)),
                Stage::Sender => String::new(),
                Stage::Written => format!(" wire_bytes={wire}"),
            };
            self.emit(at, event, r, format_args!("codec={} sync_frame={frame} pts_us={pts_us} origin={}{detail}",
                codec.as_str(), origin.as_str()));
        }
    }

    pub(super) fn source(&self, cutoff: u64, codec: VideoCodec, frame: &str, pts_us: u64, origin: FrameOrigin, queue_age_ms: Option<u64>) {
        self.observe(Stage::Source { queue_age_ms }, cutoff, codec, frame, pts_us, origin, 0);
    }
    pub(super) fn sender(&self, cutoff: u64, codec: VideoCodec, frame: &str, pts_us: u64, origin: FrameOrigin) {
        self.observe(Stage::Sender, cutoff, codec, frame, pts_us, origin, 0);
    }
    pub(super) fn written(&self, cutoff: u64, codec: VideoCodec, frame: &str, pts_us: u64, origin: FrameOrigin, bytes: usize) {
        self.observe(Stage::Written, cutoff, codec, frame, pts_us, origin, bytes);
    }

    pub(super) fn released(&self) {
        let pending = {
            let mut requests = self.requests.lock();
            requests.released = true;
            requests.reset.cancel();
            if let Some(ui) = requests.lincoln_ui.take() { ui.cancel(); }
            requests.screen = ScreenGrant::Taken;
            self.returning.store(false, Ordering::Release);
            self.pending_through.store(0, Ordering::Release);
            std::mem::take(&mut requests.pending)
        };
        let at = now_ms();
        for r in pending { self.end(at, r, "sender_released"); }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_live_carlife_frame_can_predate_the_return_even_when_enqueued_later() {
        let since = Instant::now();
        let window = ReturnWindow { grant: 1, since, source_us: Some(1_000_000) };
        let late = Some(since + std::time::Duration::from_millis(25));
        assert!(!window.accepts(late, 999_999, FrameOrigin::Live));
        assert!(window.accepts(late, 1_000_001, FrameOrigin::Live));
        assert!(ReturnWindow { source_us: None, ..window }.accepts(late, 123, FrameOrigin::Live));
    }

    #[tokio::test(start_paused = true)]
    async fn ordinary_reset_and_delayed_ack_expire_on_take_source_change_and_tcp_retirement() {
        let trace = Arc::new(Trace::new(1, Some(2), 3));
        let mut p = crate::pipeline::Pipeline::new();
        p.keyframe_trace = Arc::downgrade(&trace);
        let SyncAction::Ordinary(initial) = trace.return_sync("forceKeyFrame", None) else { panic!() };
        trace.ownership_changed(false, 1, true);
        trace.ownership_changed(true, 2, true);
        assert!(!initial.valid());
        assert!(matches!(trace.return_sync("requestUI", Some(&initial)), SyncAction::Suppress));
        let SyncAction::Request(first) = trace.return_sync("screen_return", None) else { panic!() };
        p.invalidate_external_video();
        assert!(!first.valid());
        assert!(matches!(trace.return_sync("screen_return", Some(&first)), SyncAction::Suppress));
        assert!(matches!(trace.return_sync("await_config_idr", None), SyncAction::Request(_)));
        let token = trace.picture_token().unwrap();
        assert_eq!(trace.try_prefix(Some(2), Some(&token), &mut || Ok(10)).unwrap().unwrap(), 10);
        trace.finish_picture(&token);
        tokio::time::advance(std::time::Duration::from_secs(1)).await;
        let SyncAction::Ordinary(restored) = trace.return_sync("requestUI", None) else { panic!() };
        trace.ownership_changed(false, 3, true);
        trace.ownership_changed(true, 4, true);
        assert!(!restored.valid());
        let SyncAction::Request(second) = trace.return_sync("screen_return", None) else { panic!() };
        p.retire_video_tcp();
        assert!(!second.valid());
    }

    #[tokio::test(start_paused = true)]
    async fn retained_first_return_after_take_before_install_requests_one_live_idr() {
        let trace = Trace::new(1, Some(2), 3);
        let old = trace.reset_token();
        // The /info gate was closed before the sender existed.
        trace.ownership_changed(true, 1, true);
        assert!(!old.valid());
        assert_eq!(trace.pending_return().unwrap().grant, 1);
        let SyncAction::Request(reset) = trace.return_sync("screen_return", None) else { panic!() };
        assert!(matches!(trace.return_sync("requestUI", Some(&reset)), SyncAction::Suppress));
        assert!(trace.try_prefix(Some(1), Some(&reset), &mut || Ok(1)).unwrap().is_ok());
        trace.finish_picture(&reset);
        assert!(trace.pending_return().is_none());
    }

    #[tokio::test(start_paused = true)]
    async fn retained_screen_cancels_late_reset_and_old_idr_cannot_complete_a_second_grant() {
        let trace = Trace::new(1, Some(2), 3);
        trace.ownership_changed(false, 1, false);
        trace.ownership_changed(true, 2, false);
        let SyncAction::Request(first) = trace.return_sync("requestUI", None) else { panic!() };
        assert!(matches!(trace.return_sync("await_config_idr", None), SyncAction::Suppress));
        trace.ownership_changed(false, 3, false);
        assert!(!first.valid());
        assert!(matches!(trace.return_sync("requestUI", None), SyncAction::Suppress));
        trace.ownership_changed(true, 4, false);
        let SyncAction::Request(second) = trace.return_sync("screen_return", None) else { panic!() };
        trace.finish_picture(&first);
        assert!(second.valid());
        assert_eq!(trace.pending_return().unwrap().grant, 4);
        tokio::time::advance(std::time::Duration::from_secs(1)).await;
        assert!(matches!(trace.return_sync("await_config_idr", None), SyncAction::Request(_)));
        assert_eq!(trace.try_prefix(Some(4), Some(&second), &mut || Ok(10)).unwrap().unwrap(), 10);
        trace.finish_picture(&second);
        assert!(!second.valid());
        assert!(matches!(trace.return_sync("requestUI", None), SyncAction::Suppress));
        assert!(matches!(trace.return_sync("forceKeyFrame", None), SyncAction::Ordinary(_)));
        tokio::time::advance(std::time::Duration::from_secs(1)).await;
        assert!(matches!(trace.return_sync("requestUI", None), SyncAction::Ordinary(_)));
        trace.ownership_changed(false, 5, false);
        trace.ownership_changed(true, 6, false);
        let SyncAction::Request(last) = trace.return_sync("screen_return", None) else { panic!() };
        trace.released();
        assert!(!last.valid());
    }

    #[tokio::test(start_paused = true)]
    async fn first_idr_byte_cancels_cmd_even_while_the_tail_is_blocked() {
        let trace = Trace::new(1, Some(2), 3);
        trace.ownership_changed(false, 1, true);
        trace.ownership_changed(true, 2, true);
        let SyncAction::Request(reset) = trace.return_sync("screen_return", None) else { panic!() };
        let picture = trace.picture_token().unwrap();
        assert_eq!(trace.try_prefix(Some(2), None, &mut || Ok(30)).unwrap().unwrap(), 30);
        let blocked = trace.try_prefix(Some(2), Some(&picture), &mut || Err(std::io::ErrorKind::WouldBlock.into()));
        assert_eq!(blocked.unwrap().unwrap_err().kind(), std::io::ErrorKind::WouldBlock);
        assert!(reset.valid(), "config and a blocked IDR cannot satisfy a pending reset");
        assert_eq!(trace.try_prefix(Some(2), Some(&picture), &mut || {
            assert!(reset.0.try_lock().is_none(), "CMD cannot race the IDR syscall");
            Ok(1)
        }).unwrap().unwrap(), 1);
        assert!(reset.try_prefix(&mut || panic!("late CMD")).is_none());
        tokio::time::advance(std::time::Duration::from_secs(2)).await;
        assert!(matches!(trace.return_sync("requestUI", None), SyncAction::Suppress));
        assert!(matches!(trace.return_sync("forceKeyFrame", None), SyncAction::Suppress));
        assert!(!trace.can_publish_picture(), "the tail is not written yet");

        // Same grant, but VIDEO restarted while the first picture was draining.
        trace.source_changed();
        let SyncAction::Request(next) = trace.return_sync("await_config_idr", None) else { panic!() };
        trace.finish_picture(&picture);
        assert!(next.valid());
        assert!(!trace.can_publish_picture());
        assert_eq!(trace.try_prefix(Some(2), Some(&next), &mut || Ok(1)).unwrap().unwrap(), 1);
        trace.ownership_changed(false, 3, true);
        trace.ownership_changed(true, 4, true);
        let SyncAction::Request(latest) = trace.return_sync("screen_return", None) else { panic!() };
        trace.finish_picture(&next);
        assert!(latest.valid());
        assert_eq!(trace.pending_return().unwrap().grant, 4);
    }

    #[test]
    fn lincoln_ui_supersedes_queued_force_even_before_dispatch() {
        let trace = Trace::new(1, Some(2), 3);
        let force = trace.reset_token();
        let ui = trace.lincoln_ui_token();
        assert!(matches!(trace.return_sync("forceKeyFrame", Some(&force)), SyncAction::Suppress));
        assert!(trace.picture_token().is_none());
        assert!(matches!(trace.screen_sync("requestUI", Some(&ui), Some(ConfigRequest::Lincoln)), SyncAction::Ordinary(_)));
        assert!(trace.take_config_request());
        assert!(trace.picture_token().is_some());
    }

    #[tokio::test(start_paused = true)]
    async fn lincoln_debounced_ui_preserves_a_queued_force_after_screen_return() {
        for force_first in [false, true] {
            let trace = Trace::new(1, Some(2), 3);
            trace.ownership_changed(true, 1, true);
            let restored = trace.picture_token().unwrap();
            assert_eq!(trace.try_prefix(Some(1), Some(&restored), &mut || Ok(1)).unwrap().unwrap(), 1);
            trace.finish_picture(&restored);
            let force = trace.reset_token();
            let duplicate = trace.lincoln_ui_token();
            let dispatch_ui = || trace.screen_sync("requestUI", Some(&duplicate), Some(ConfigRequest::Lincoln));
            if !force_first { assert!(matches!(dispatch_ui(), SyncAction::Suppress)); }
            assert!(matches!(trace.return_sync("forceKeyFrame", Some(&force)), SyncAction::Ordinary(_)));
            if force_first { assert!(matches!(dispatch_ui(), SyncAction::Suppress)); }
            assert!(force.valid());
            assert!(!trace.take_config_request());
            assert_eq!(trace.try_prefix(None, Some(&force), &mut || Ok(1)).unwrap().unwrap(), 1);
            trace.finish_picture(&force);

            tokio::time::advance(RETURN_SYNC_INTERVAL).await;
            let fresh = trace.lincoln_ui_token();
            assert!(matches!(trace.screen_sync("requestUI", Some(&fresh), Some(ConfigRequest::Lincoln)), SyncAction::Ordinary(_)));
            assert!(trace.take_config_request());
        }
    }

    #[test]
    fn lincoln_ui_during_bare_idr_survives_both_ack_orders_but_not_a_new_grant() {
        for ack_first in [false, true] {
            let trace = Trace::new(1, Some(2), 3);
            let SyncAction::Ordinary(old) = trace.return_sync("forceKeyFrame", None) else { panic!() };
            assert!(trace.try_prefix(None, Some(&old), &mut || Ok(1)).unwrap().is_ok());
            let ui = trace.lincoln_ui_token();
            if !ack_first { trace.finish_picture(&old); }
            let SyncAction::Ordinary(new) = trace.screen_sync("requestUI", Some(&ui), Some(ConfigRequest::Lincoln))
                else { panic!("late completion lost a newer UI request"); };
            if ack_first { trace.finish_picture(&old); }
            assert!(new.valid());
            assert!(trace.take_config_request());
            assert!(!trace.take_config_request());
            assert!(trace.try_prefix(None, Some(&new), &mut || Ok(1)).unwrap().is_ok());
            trace.finish_picture(&new);
            assert!(!new.valid());
            let late = trace.lincoln_ui_token();
            trace.ownership_changed(false, 1, true);
            trace.ownership_changed(true, 2, true);
            assert!(matches!(trace.screen_sync("requestUI", Some(&late), Some(ConfigRequest::Lincoln)), SyncAction::Suppress));
            assert!(!trace.take_config_request());
        }
    }

    #[test]
    fn lincoln_next_ui_survives_a_bare_sync_while_its_ack_is_pending() {
        for during_idr in [false, true] {
            for finish_first in [false, true] {
                let trace = Trace::new(1, Some(2), 3);
                let ui = trace.lincoln_ui_token();
                let SyncAction::Ordinary(first) = trace.screen_sync("requestUI", Some(&ui), Some(ConfigRequest::Lincoln))
                    else { panic!() };
                assert!(trace.take_config_request());
                assert_eq!(trace.try_prefix(None, None, &mut || Ok(12)).unwrap().unwrap(), 12);
                if during_idr {
                    assert_eq!(trace.try_prefix(None, Some(&first), &mut || Ok(1)).unwrap().unwrap(), 1);
                }

                // UI #2 arrives while the earlier config or IDR is still on TCP.
                let next = trace.lincoln_ui_token();
                if during_idr { trace.finish_picture(&first); }
                else { assert!(trace.try_prefix(None, Some(&first), &mut || panic!("retired picture")).is_none()); }
                assert!(!trace.take_config_request(), "wait for the UI ACK");

                // A skipped IDR can trigger the sender's retry. A control-socket
                // forceKeyFrame can also run before the event ACK is dispatched.
                let reason = if during_idr { "forceKeyFrame" } else { "await_config_idr" };
                let SyncAction::Ordinary(bare) = trace.return_sync(reason, None) else { panic!() };
                assert_eq!(trace.try_prefix(None, Some(&bare), &mut || Ok(1)).unwrap().unwrap(), 1);
                if finish_first { trace.finish_picture(&bare); }
                let SyncAction::Ordinary(current) = trace.screen_sync("requestUI", Some(&next), Some(ConfigRequest::Lincoln))
                    else { panic!("the bare IDR swallowed UI #2"); };
                if !finish_first { trace.finish_picture(&bare); }
                assert!(current.valid());
                assert!(trace.take_config_request());
                assert!(!trace.take_config_request());
                assert_eq!(trace.try_prefix(None, Some(&current), &mut || Ok(1)).unwrap().unwrap(), 1);
                trace.finish_picture(&current);
                assert!(!current.valid());
            }
        }
    }

    #[test]
    fn lincoln_pending_ack_cannot_outlive_another_ui_source_or_transport() {
        let trace = Trace::new(1, Some(2), 3);
        let old = trace.lincoln_ui_token();
        let latest = trace.lincoln_ui_token();
        let dispatch = |token: &ScreenReset| trace.screen_sync("requestUI", Some(token), Some(ConfigRequest::Lincoln));
        assert!(matches!(dispatch(&old), SyncAction::Suppress));
        trace.source_changed();
        assert!(matches!(dispatch(&latest), SyncAction::Suppress));
        let late = trace.lincoln_ui_token();
        trace.reset_token().cancel();
        assert!(matches!(dispatch(&late), SyncAction::Suppress));
        assert!(!trace.take_config_request());
    }

    #[test]
    fn m2pro_initial_untake_reuses_a_reset_already_on_the_wire() {
        let trace = Trace::new(1, Some(2), 3);
        let fallback = trace.m2pro_start_token();
        assert_eq!(fallback.try_prefix(&mut || Ok(1)).unwrap().unwrap(), 1);
        let grant = trace.m2pro_start_token();
        assert!(matches!(trace.return_sync("forceKeyFrame", Some(&grant)), SyncAction::Suppress));
        assert!(fallback.try_prefix(&mut || panic!("retired timer")).is_none());
        assert!(grant.try_prefix(&mut || panic!("duplicate startup RESET")).is_none());
        assert_eq!(trace.try_prefix(None, Some(&grant), &mut || Ok(1)).unwrap().unwrap(), 1);
        trace.finish_picture(&grant);
        assert!(grant.try_prefix(&mut || panic!("late RESET")).is_none());
    }

    #[tokio::test(start_paused = true)]
    async fn m2pro_initial_only_a_committed_reset_defers_the_new_request() {
        for written in [false, true] {
            let trace = Trace::new(1, Some(2), 3);
            let fallback = trace.m2pro_start_token();
            let sent = fallback.try_prefix(&mut || {
                if written { Ok(1) } else { Err(std::io::ErrorKind::WouldBlock.into()) }
            }).unwrap();
            assert_eq!(sent.is_ok(), written);
            let grant = trace.m2pro_start_token();
            assert!(fallback.try_prefix(&mut || panic!("late timer")).is_none());
            if written {
                tokio::time::advance(std::time::Duration::from_millis(999)).await;
                assert!(matches!(trace.return_sync("await_config_idr", Some(&grant)), SyncAction::Suppress));
                tokio::time::advance(std::time::Duration::from_millis(1)).await;
            }
            let SyncAction::Ordinary(retry) = trace.return_sync("await_config_idr", Some(&grant)) else { panic!() };
            assert_eq!(retry.try_prefix(&mut || Ok(1)).unwrap().unwrap(), 1);
            assert!(grant.try_prefix(&mut || panic!("duplicate ACK")).is_none());
            trace.source_changed();
            assert!(matches!(trace.return_sync("await_config_idr", Some(&grant)), SyncAction::Suppress));
        }
    }

    #[test]
    fn m2pro_idr_before_untake_ack_cancels_only_the_matching_request() {
        let trace = Trace::new(1, Some(2), 3);
        let pending = trace.m2pro_start_token();
        assert!(trace.try_prefix(None, trace.picture_token().as_ref(), &mut || Ok(1)).unwrap().is_ok());
        assert!(!pending.valid());
        let SyncAction::Ordinary(next) = trace.screen_sync("requestUI", None, Some(ConfigRequest::M2Pro { promoted: true }))
            else { panic!("the earlier IDR had no config for the new request"); };
        trace.finish_picture(&pending);
        assert!(next.valid());
        assert!(matches!(trace.return_sync("forceKeyFrame", Some(&pending)), SyncAction::Suppress));
        assert!(trace.take_config_request());
    }

    #[test]
    fn ordinary_reset_can_start_first_but_a_later_idr_expires_pending_retries() {
        let trace = Trace::new(1, Some(2), 3);
        let SyncAction::Ordinary(reset) = trace.return_sync("forceKeyFrame", None) else { panic!() };
        let picture = trace.picture_token().unwrap();
        assert_eq!(reset.try_prefix(&mut || {
            assert!(picture.0.try_lock().is_none(), "the CMD syscall owns the same lock");
            Ok(1)
        }).unwrap().unwrap(), 1);
        trace.request_config();
        assert_eq!(trace.try_prefix(None, Some(&picture), &mut || Ok(1)).unwrap().unwrap(), 1);
        trace.finish_picture(&picture);
        assert!(reset.valid(), "a new request still needs its VideoConfig");
        assert!(trace.take_config_request());
        assert_eq!(trace.try_prefix(None, Some(&picture), &mut || Ok(1)).unwrap().unwrap(), 1);
        assert!(reset.try_prefix(&mut || panic!("duplicate CMD")).is_none());
        assert!(matches!(trace.return_sync("forceKeyFrame", None), SyncAction::Suppress));
        trace.finish_picture(&picture);
        assert!(trace.picture_token().is_none());
        assert!(matches!(trace.return_sync("forceKeyFrame", Some(&reset)), SyncAction::Suppress));
        assert!(matches!(trace.return_sync("forceKeyFrame", None), SyncAction::Ordinary(_)));
    }

    #[tokio::test(start_paused = true)]
    async fn m2pro_retry_while_waiting_requests_only_a_picture_and_new_socket_starts_clean() {
        let trace = Trace::new(1, Some(2), 3);
        assert!(trace.request_m2pro_config(false));
        trace.recovery_written(); // earlier IDR was already being written
        assert!(trace.take_config_request());
        tokio::time::advance(std::time::Duration::from_secs(1)).await;
        assert!(trace.request_m2pro_config(false));
        assert!(!trace.take_config_request());
        trace.recovery_written();
        assert!(!trace.request_m2pro_config(false));
        let next = Trace::new(1, Some(2), 4);
        assert!(next.request_m2pro_config(false));
        assert!(next.take_config_request());
        tokio::time::advance(std::time::Duration::from_secs(1)).await;
        assert!(trace.request_m2pro_config(false));
        assert!(trace.take_config_request());
    }

    #[test]
    fn request_during_inflight_idr_needs_its_own_sender_observation_and_write() {
        let mut requests = Requests::default();
        let (first, _) = requests.push("resume", 10);
        assert_eq!(requests.observe(Stage::Source { queue_age_ms: Some(0) }, first.id).len(), 1);
        assert_eq!(requests.observe(Stage::Sender, first.id).len(), 1);
        let (second, _) = requests.push("forceKeyFrame", 15);
        let written = requests.observe(Stage::Written, first.id);
        assert_eq!(written.len(), 1);
        assert_eq!(written[0].id, first.id);
        assert!(requests.observe(Stage::Written, second.id).is_empty());
        assert_eq!(requests.observe(Stage::Sender, second.id).len(), 1);
        assert_eq!(requests.observe(Stage::Written, second.id).len(), 1);
        // A transcoder can produce an output IDR before the next upstream IDR.
        assert_eq!(requests.observe(Stage::Source { queue_age_ms: Some(12) }, second.id)[0].reason, "forceKeyFrame");
        assert!(requests.pending.is_empty());
    }

    #[test]
    fn storm_keeps_independent_requests_bounded_and_reports_the_displaced_request() {
        let mut requests = Requests::default();
        let (old, _) = requests.push("resume", 100);
        for n in 1..MAX_PENDING { assert!(requests.push("forceKeyFrame", 100 + n as u64).1.is_none()); }
        let (latest, evicted) = requests.push("await_config_idr", 120);
        assert_eq!(evicted.unwrap().id, old.id);
        let first_source = requests.observe(Stage::Source { queue_age_ms: None }, latest.id);
        assert_eq!(first_source.len(), MAX_PENDING);
        assert!(requests.observe(Stage::Source { queue_age_ms: None }, latest.id).is_empty());
    }

    #[tokio::test]
    async fn receiver_request_follows_its_connection_through_borrow_and_cached_replay() {
        use super::super::{observe_receiver_keyframe_request, ScreenCipher, ScreenSender};
        use std::sync::{Arc, atomic::AtomicBool};
        use tokio::net::{TcpListener, TcpStream};
        let pipeline = Arc::new(Mutex::new(crate::pipeline::Pipeline::new()));
        pipeline.lock().control_trace_id = Some(72);
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let connect = async |id| {
            let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let (peer,_) = listener.accept().await.unwrap();
            let mut sender = ScreenSender::new(socket.into_split().1, ScreenCipher::ChaCha([1;32]), 64, 48, false);
            sender.attach_diagnostics(pipeline.clone(), id);
            (sender, peer)
        };
        observe_receiver_keyframe_request(&pipeline, 72, "forceKeyFrame");
        let (mut sender, _peer) = connect(11).await;
        let trace = sender.keyframe_trace.clone().unwrap();
        observe_receiver_keyframe_request(&pipeline, 72, "forceKeyFrame");
        assert_eq!(trace.watermark(), 0);
        sender.activate_keyframe_trace();
        observe_receiver_keyframe_request(&pipeline, 71, "forceKeyFrame");
        assert_eq!(trace.watermark(), 0);
        observe_receiver_keyframe_request(&pipeline, 72, "forceKeyFrame");
        let idr = [0,0,1,0x67,0x42,0,0x1f, 0,0,1,0x68,1, 0,0,1,0x65,2];
        let owner = Arc::new(AtomicBool::new(false));
        sender.set_ownership(owner.clone());
        sender.observe_source_sync(&idr, 100, VideoCodec::H264, FrameOrigin::Cached, Some(42));
        sender.send_video_annexb_from(&idr, 100, FrameOrigin::Cached).await.unwrap();
        let blocked = trace.requests.lock().pending[0];
        assert!(blocked.source && blocked.sender && !blocked.written);
        owner.store(true, Ordering::Release);
        sender.send_video_annexb_from(&idr, 200, FrameOrigin::Live).await.unwrap();
        assert_eq!(sender.frames_sent(), 1);
        assert_eq!(trace.watermark(), 0);

        let (mut replacement, _peer2) = connect(12).await;
        replacement.activate_keyframe_trace();
        observe_receiver_keyframe_request(&pipeline, 72, "forceKeyFrame");
        sender.observe_source_sync(&idr, 300, VideoCodec::H264, FrameOrigin::Live, Some(0));
        sender.send_video_annexb_from(&idr, 300, FrameOrigin::Live).await.unwrap();
        let new_trace = replacement.keyframe_trace.as_ref().unwrap();
        let pending = new_trace.requests.lock().pending[0];
        assert!(!pending.source && !pending.sender && !pending.written);
        pipeline.lock().retire_video_tcp();
        observe_receiver_keyframe_request(&pipeline, 72, "forceKeyFrame");
        assert_eq!(new_trace.requests.lock().pending.len(), 1);
    }

    #[tokio::test]
    async fn hevc_cra_completes_the_keyframe_trace_after_tcp_write() {
        use super::super::{ScreenCipher, ScreenSender};
        let pipeline = std::sync::Arc::new(Mutex::new(crate::pipeline::Pipeline::new()));
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (_peer, _) = listener.accept().await.unwrap();
        let mut sender = ScreenSender::new(socket.into_split().1, ScreenCipher::ChaCha([1; 32]), 64, 48, false);
        sender.set_hevc_allowed(true);
        sender.set_video_codec(VideoCodec::Hevc).unwrap();
        sender.attach_diagnostics(pipeline, 42);
        sender.activate_keyframe_trace();
        sender.send_video_annexb(include_bytes!("../../tests/fixtures/hevc-phone/csd0.annexb"), 100).await.unwrap();
        sender.note_keyframe_request("resume");
        let cra = [0, 0, 1, 42, 1, 0x90];
        sender.observe_source_sync(&cra, 200, VideoCodec::Hevc, FrameOrigin::Live, Some(1));
        sender.send_video_annexb(&cra, 200).await.unwrap();
        assert_eq!(sender.frames_sent(), 1);
        assert!(sender.keyframe_trace.as_ref().unwrap().requests.lock().pending.is_empty());
    }
}
