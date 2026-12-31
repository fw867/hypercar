//! Xiaomi CarWith 4.1: channel admission, challenge proof and content encryption are separate gates.
use super::*;
use crate::emit_state;
use aes::cipher::{BlockDecrypt, BlockEncrypt, KeyInit};
use rsa::pkcs8::EncodePublicKey;
use sha2::Digest;
use super::protocol_selection::Progress;
use std::sync::atomic::Ordering;

mod mic_prepare;

pub(super) type Shared = Arc<Mutex<Session>>;

/// A weak target always belongs to exactly one live CMD connection, never its retry.
#[derive(Default)]
pub(super) struct HardKeyTarget(Mutex<std::sync::Weak<Mutex<Session>>>);
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum VoiceRoute { Cmd(u64), EncryptedCtrl(u64) }

// Check the captured player or iAP2 registration outside all session locks.
// A registration check may re-enter native Wi-Fi state, but never queries a service.
pub(crate) type IdleCheck = Arc<dyn Fn() -> bool + Send + Sync>;

#[derive(Default)]
struct TrackKeys {
    // The Android session lookup is asynchronous. Retire reservations together
    // with the transport, even when the outer AirPlay owner stays the same.
    reserved: std::collections::VecDeque<(u64, u64, std::time::Instant)>,
    owner: std::sync::Weak<crate::shutdown::EngineShutdown>,
    edges: crate::media_key::skip::Edges,
    pending: std::collections::VecDeque<(u64, std::time::Instant, Option<IdleCheck>)>,
    request: Arc<Notify>,
}

impl TrackKeys {
    fn enqueue_plain(&mut self, code: u64, expires: std::time::Instant, check: Option<IdleCheck>) -> bool {
        if self.pending.len() >= 16 { return false; }
        self.pending.push_back((code, expires, check));
        self.request.notify_one();
        true
    }

    fn retire(&mut self) {
        self.reserved.clear();
        self.pending.clear();
        self.edges = Default::default();
        self.owner = Default::default();
    }
}

const TRACK_TTL: Duration = Duration::from_secs(1);

// The gateway can outlive its AirPlay subscriber. Recheck after pacing and
// every Pending poll, up to the first accepted byte. Finish partial frames
// on the same socket to preserve framing for the other hard keys.
async fn write_track<W: tokio::io::AsyncWrite + Unpin>(
    writer: &mut W, state: &Shared, owner: &std::sync::Weak<crate::shutdown::EngineShutdown>,
    expires: std::time::Instant, plain: bool, wire: &[u8], check: Option<&IdleCheck>,
    notify: impl FnOnce(&Arc<crate::shutdown::EngineShutdown>, std::time::Instant) -> bool,
) -> std::io::Result<bool> {
    use std::task::Poll;
    let Some(engine) = owner.upgrade() else { return Ok(false); };
    let at = expires - TRACK_TTL;
    let written = std::future::poll_fn(|cx| {
        if check.is_some_and(|current| !current()) {
            crate::emit_hid_log("MEDIA-KEY: track dropped before first byte; player, transport or registration changed");
            return Poll::Ready(Ok(None));
        }
        let s = state.lock();
        if !s.tracks.owner.ptr_eq(owner) || s.keys_bound_at.is_none_or(|bound| at < bound) || !s.track_ready(plain) {
            return Poll::Ready(Ok(None));
        }
        engine.with_live_key(at, || {
            let dispatched_at = std::time::Instant::now();
            if dispatched_at >= expires { return Poll::Ready(Ok(None)); }
            std::pin::Pin::new(&mut *writer).poll_write(cx, wire)
                .map_ok(|n| Some((n, dispatched_at, s.keys_bound_at)))
        }).unwrap_or(Poll::Ready(Ok(None)))
    }).await?;
    let Some((n, dispatched_at, binding)) = written else { return Ok(false); };
    if n == 0 { return Err(std::io::ErrorKind::WriteZero.into()); }
    writer.write_all(&wire[n..]).await?;
    // A partial write must finish on the old socket, but cannot arm a new
    // subscriber's mixer. Never take the engine registry lock under Session.
    let current = {
        let s = state.lock();
        s.keys_bound_at == binding && s.tracks.owner.ptr_eq(owner) && s.track_ready(plain)
    };
    if current && engine.accepts_key(dispatched_at) && std::time::Instant::now() < expires {
        // The command is already on the wire. A retired mixer is not a retry.
        let _ = notify(&engine, dispatched_at);
    }
    Ok(true)
}

// KEYCODE_TEL is context sensitive. Only the synthetic requestUI dialer
// shortcut requires proof that the original connection and idle call still exist.
pub(super) struct DialerTicket {
    pub(super) epoch: u64,
    engine: std::sync::Weak<crate::shutdown::EngineShutdown>,
    received: std::time::Instant,
}

impl DialerTicket {
    pub(super) fn expires(&self) -> std::time::Instant { self.received + Duration::from_secs(1) }

    fn attempt<T>(&self, state: &Shared, idle: impl FnOnce() -> bool, send: impl FnOnce() -> T) -> Option<T> {
        let engine = self.engine.upgrade()?;
        // Android can block on Binder. Never hold the CMD or engine lock during this check.
        if !engine.accepts_key(self.received) || std::time::Instant::now() >= self.expires() || !idle() {
            return None;
        }
        let s = state.lock();
        if s.voice_epoch != self.epoch || !s.track_ready(false) ||
            s.keys_bound_at.is_none_or(|bound| self.received < bound) { return None; }
        engine.with_live_key(self.received, || (std::time::Instant::now() < self.expires()).then(send)).flatten()
    }

    async fn write(&self, stream: &TcpStream, state: &Shared, guard: &jni::objects::GlobalRef,
        wire: &[u8]) -> std::io::Result<bool> {
        let mut written = 0;
        while written < wire.len() {
            let ready = tokio::time::timeout_at(self.expires().into(), stream.writable()).await;
            let result = match ready {
                Err(_) => None,
                Ok(ready) => {
                    ready?;
                    self.attempt(state, || crate::input_current(guard), || stream.try_write(&wire[written..]))
                }
            };
            match result {
                None if written == 0 => return Ok(false),
                // Never finish a stale command or append another frame to a truncated one.
                None => return Err(std::io::Error::from(std::io::ErrorKind::Interrupted)),
                Some(Ok(0)) => return Err(std::io::ErrorKind::WriteZero.into()),
                Some(Ok(n)) => written += n,
                Some(Err(e)) if e.kind() == std::io::ErrorKind::WouldBlock => continue,
                Some(Err(e)) => return Err(e),
            }
        }
        Ok(true)
    }
}

impl HardKeyTarget {
    pub(super) fn dialer_ticket(&self, engine: &Arc<crate::shutdown::EngineShutdown>,
        received: std::time::Instant) -> Option<DialerTicket> {
        let VoiceRoute::EncryptedCtrl(epoch) = self.route_at(received)? else { return None; };
        let ticket = DialerTicket { epoch, engine: Arc::downgrade(engine), received };
        (engine.accepts_key(received) && std::time::Instant::now() < ticket.expires()).then_some(ticket)
    }

    #[cfg(test)]
    pub(super) fn track_key(&self, engine: &Arc<crate::shutdown::EngineShutdown>, code: u64, at: std::time::Instant, source: crate::media_key::skip::Source,
                            ticket: Option<u64>, enqueue: impl FnOnce(std::time::Instant) -> bool) -> &'static str {
        self.guarded_track_key(engine, code, at, source, ticket, None, |expires, _| enqueue(expires))
    }

    pub(super) fn guarded_track_key(&self, engine: &Arc<crate::shutdown::EngineShutdown>, code: u64,
        at: std::time::Instant, source: crate::media_key::skip::Source, ticket: Option<u64>, check: Option<IdleCheck>,
        enqueue: impl FnOnce(std::time::Instant, Option<IdleCheck>) -> bool) -> &'static str {
        if !matches!(code, 15 | 16) { return "invalid"; }
        // A queued press from a retired registration must not reserve the new
        // round's first real edge, including when Samsung uses MediaSession.
        if check.as_ref().is_some_and(|current| !current()) { return "stale"; }
        // Pin this round until the single selected writer owns the key. A failed
        // enqueue is never retried via Android's global media session.
        let target = self.0.lock();
        let Some(state) = target.upgrade() else { return "unbound"; };
        let mut s = state.lock();
        let expires = at + TRACK_TTL;
        if !engine.accepts_key(at) || std::time::Instant::now() >= expires || s.keys_bound_at.is_none_or(|bound| at < bound) {
            return "stale";
        }
        let plain = s.is_system_plain();
        if !s.track_ready(plain) { return "not-ready"; }
        let owner = Arc::downgrade(engine);
        if !s.tracks.owner.ptr_eq(&owner) {
            s.tracks.retire();
            s.tracks.owner = owner;
        }
        if s.tracks.edges.duplicate(code, at, source) { return "mirror"; }
        // Reserve the same edge for either transport. JNI runs after releasing both locks.
        if let Some(id) = ticket {
            // The prepared Android action owns the guard. Its native fallback
            // supplies a combined player and registration check to finish_track.
            s.tracks.reserved.retain(|item| item.2 > std::time::Instant::now());
            if s.tracks.reserved.len() >= 16 { return "full"; }
            s.tracks.reserved.push_back((id, code, expires));
            return "Samsung";
        }
        if plain {
            return if s.tracks.enqueue_plain(code, expires, check) { "CMD" } else { "full" };
        }
        drop(s);
        if enqueue(expires, check) { "CTRL" } else { "closed" }
    }

    pub(super) fn finish_track(&self, id: u64, native: Option<IdleCheck>,
        enqueue: impl FnOnce(&Arc<crate::shutdown::EngineShutdown>, u64, std::time::Instant) -> bool) -> bool {
        let target = self.0.lock();
        let Some(state) = target.upgrade() else { return false; };
        let mut s = state.lock();
        let Some(index) = s.tracks.reserved.iter().position(|item| item.0 == id) else { return false; };
        let (_, code, expires) = s.tracks.reserved.remove(index).unwrap();
        let Some(engine) = s.tracks.owner.upgrade() else { return false; };
        let at = expires - TRACK_TTL;
        let plain = s.is_system_plain();
        if std::time::Instant::now() >= expires || !engine.accepts_key(at) ||
            s.keys_bound_at.is_none_or(|bound| at < bound) || !s.track_ready(plain) { return false; }
        if native.is_none() { return true; }
        if plain { return s.tracks.enqueue_plain(code, expires, native); }
        drop(s);
        enqueue(&engine, code, expires)
    }

    pub(super) fn route(&self) -> Option<VoiceRoute> {
        self.route_at(std::time::Instant::now())
    }

    pub(super) fn route_at(&self, received_at: std::time::Instant) -> Option<VoiceRoute> {
        let state = self.0.lock().upgrade()?;
        let session = state.lock();
        if received_at < session.keys_bound_at? { return None; }
        if session.is_system_plain() {
            Some(VoiceRoute::Cmd(session.voice_epoch))
        } else if session.dialect == CarLifeDialect::CarWithEncrypted41 && session.encrypted_ready() {
            Some(VoiceRoute::EncryptedCtrl(session.voice_epoch))
        } else { None }
    }

    pub(super) fn encrypted_start(&self, epoch: u64, enqueue: impl FnOnce() -> bool) -> bool {
        // clear() precedes draining CTRL. Keep the binding pinned through enqueue.
        let target = self.0.lock();
        let Some(state) = target.upgrade() else { return false; };
        {
            let session = state.lock();
            if session.voice_epoch != epoch || session.dialect != CarLifeDialect::CarWithEncrypted41 ||
                !session.encrypted_ready() { return false; }
        }
        enqueue()
    }

    pub(super) fn bind(&self, state: &Shared) {
        let mut target = self.0.lock();
        state.lock().keys_bound_at = Some(std::time::Instant::now());
        *target = Arc::downgrade(state);
    }
    pub(super) fn clear(&self) {
        let mut target = self.0.lock();
        if let Some(state) = target.upgrade() {
            let mut s = state.lock();
            s.keys_bound_at = None;
            s.tracks.retire();
        }
        *target = Default::default();
    }
    pub(super) fn epoch(&self) -> Option<u64> {
        match self.route()? { VoiceRoute::Cmd(epoch) => Some(epoch), _ => None }
    }
    pub(super) fn queue(&self, key: u64) -> bool {
        let Some(epoch)=self.epoch() else { return false; };
        self.queue_for_epoch(epoch,key)
    }
    pub(super) fn queue_for_epoch(&self, epoch:u64, key:u64) -> bool {
        // Hold the target lock through validation and enqueue, so a new connection
        // cannot inherit a delayed STOP from an old actor lease.
        let target=self.0.lock();
        let Some(state)=target.upgrade() else { return false; };
        let mut session=state.lock();
        session.voice_epoch==epoch && session.queue_voice(key)
    }
}

#[test]
fn native_tracks_require_current_started_round_and_consume_mirrors() {
    use crate::media_key::skip::Source::*;
    use std::time::Instant;
    let target = HardKeyTarget::default();
    let engine = Arc::new(crate::shutdown::EngineShutdown::new());
    let state = Arc::new(Mutex::new(Session::new(CarLifeDialect::CarWithEncrypted41)));
    target.bind(&state);
    assert_eq!(target.track_key(&engine, 16, Instant::now(), Hid, None, |_| panic!()), "not-ready");
    {
        let mut s = state.lock();
        s.started = true;
        s.ready = true;
        s.admitted = true;
        s.proof_ok = true;
    }
    let at = Instant::now();
    assert_eq!(target.track_key(&engine, 15, at, Hid, Some(11), |_| panic!()), "Samsung");
    assert_eq!(target.track_key(&engine, 15, at, Wifi, None, |_| panic!()), "mirror");
    assert_eq!(target.track_key(&engine, 15, at, Hid, Some(12), |_| panic!()), "Samsung");
    assert!(target.finish_track(11, None, |_, _, _| panic!()));
    assert!(!target.finish_track(11, Some(Arc::new(|| true)), |_, _, _| panic!()));
    assert!(target.finish_track(12, Some(Arc::new(|| true)), |_, code, _| code == 15));
    assert!(!target.finish_track(12, None, |_, _, _| panic!()));
    assert_eq!(target.track_key(&engine, 15, at, Hid, Some(13), |_| panic!()), "Samsung");
    assert_eq!(target.track_key(&engine, 16, at, Wifi, None, |_| true), "CTRL");
    assert_eq!(target.track_key(&engine, 16, at, Hid, None, |_| panic!()), "mirror");
    target.clear();
    assert_eq!(target.track_key(&engine, 15, at, Bluetooth, None, |_| panic!()), "unbound");
    target.bind(&state);
    assert!(!target.finish_track(13, None, |_, _, _| panic!()));
    let before = state.lock().keys_bound_at.unwrap() - Duration::from_millis(1);
    assert_eq!(target.track_key(&engine, 15, before, Bluetooth, None, |_| panic!()), "stale");
}

#[test]
fn dialer_rechecks_call_binding_and_engine_on_each_write_attempt() {
    let target = HardKeyTarget::default();
    let ready = || {
        let mut s = Session::new(CarLifeDialect::CarWithEncrypted41);
        s.started = true;
        s.ready = true;
        s.admitted = true;
        s.proof_ok = true;
        Arc::new(Mutex::new(s))
    };
    let state = ready();
    target.bind(&state);
    let engine = Arc::new(crate::shutdown::EngineShutdown::new());
    let at = std::time::Instant::now();
    let first = target.dialer_ticket(&engine, at).unwrap();
    assert_eq!(first.attempt(&state, || true, || std::io::ErrorKind::WouldBlock), Some(std::io::ErrorKind::WouldBlock));
    assert_eq!(first.attempt(&state, || false, || panic!("incoming call")), None::<()>);
    let next = ready();
    assert_eq!(first.attempt(&state, || { target.clear(); target.bind(&next); true },
        || panic!("retired during idle check")), None::<()>);
    assert_eq!(first.attempt(&next, || true, || panic!("old dialer on new connection")), None::<()>);
    let before = next.lock().keys_bound_at.unwrap() - Duration::from_millis(1);
    assert!(target.dialer_ticket(&engine, before).is_none());
    let current = target.dialer_ticket(&engine, std::time::Instant::now()).unwrap();
    assert_eq!(current.attempt(&next, || true, || 2), Some(2));
    assert_eq!(current.attempt(&next, || { engine.request(false); true }, || panic!("retired engine")), None::<()>);
}

#[tokio::test]
async fn retired_iap2_registration_cannot_reserve_a_mirror_or_start_a_queued_track_write() {
    use crate::media_key::skip::Source::{Bluetooth, Hid, Wifi};
    use std::time::Instant;
    for plain in [false, true] {
        let state = if plain {
            let mut s = Session::new(CarLifeDialect::SystemPlain32);
            s.started = true;
            s.matched = true;
            s.info = Some(Default::default());
            Arc::new(Mutex::new(s))
        } else { microphone_test_session() };
        let target = Arc::new(HardKeyTarget::default());
        let engine = Arc::new(crate::shutdown::EngineShutdown::new());
        target.bind(&state);
        let live = Arc::new(AtomicBool::new(false));
        let check: IdleCheck = {
            let (live, state, target) = (live.clone(), Arc::downgrade(&state), Arc::downgrade(&target));
            Arc::new(move || {
                assert!(target.upgrade().unwrap().0.try_lock().is_some());
                assert!(state.upgrade().unwrap().try_lock().is_some());
                live.load(Ordering::Acquire)
            })
        };
        let at = Instant::now();
        // A stale edge waiting in the engine cannot consume a subsequent HID press
        // or reserve a Samsung action in the same live gateway.
        assert_eq!(target.guarded_track_key(&engine, 15, at, Wifi, Some(77), Some(check.clone()),
            |_, _| panic!()), "stale");
        assert!(!target.finish_track(77, None, |_, _, _| panic!()));
        assert_eq!(target.track_key(&engine, 15, at, Hid, Some(78), |_| panic!()), "Samsung");
        assert!(target.finish_track(78, None, |_, _, _| panic!()));

        live.store(true, Ordering::Release);
        let mut ctrl = None;
        let route = target.guarded_track_key(&engine, 16, at, if plain { Bluetooth } else { Wifi },
            None, Some(check.clone()), |expires, current| { ctrl = Some((16, expires, current)); true });
        assert_eq!(route, if plain { "CMD" } else { "CTRL" });
        let (code, expires, current) = if plain {
            assert!(ctrl.is_none());
            state.lock().tracks.pending.pop_front().unwrap()
        } else { ctrl.unwrap() };
        let current = current.unwrap();
        assert!(Arc::ptr_eq(&current, &check));
        let owner = Arc::downgrade(&engine);
        let (mut tx, mut rx) = tokio::io::duplex(1);
        tx.write_all(&[1]).await.unwrap();
        let wire = [code as u8];
        let send = write_track(&mut tx, &state, &owner, expires, plain, &wire, Some(&current),
            |_, _| panic!("retired iAP2 press armed the mixer"));
        tokio::pin!(send);
        tokio::select! {
            biased;
            _ = &mut send => panic!("blocked writer completed"),
            _ = tokio::task::yield_now() => {}
        }
        live.store(false, Ordering::Release);
        assert_eq!(rx.read_u8().await.unwrap(), 1);
        assert!(!send.await.unwrap());
    }
}

#[tokio::test]
async fn samsung_native_track_rechecks_idle_after_backpressure_and_rebind() {
    use crate::media_key::skip::Source::Hid;
    let target = HardKeyTarget::default();
    let state = microphone_test_session();
    let engine = Arc::new(crate::shutdown::EngineShutdown::new());
    let owner = Arc::downgrade(&engine);
    target.bind(&state);
    let at = std::time::Instant::now();
    assert_eq!(target.track_key(&engine, 16, at, Hid, Some(1), |_| panic!()), "Samsung");
    let idle = Arc::new(AtomicBool::new(true));
    let check: IdleCheck = { let idle = idle.clone(); Arc::new(move || idle.load(Ordering::Acquire)) };
    let mut deadline = None;
    assert!(target.finish_track(1, Some(check.clone()), |_, _, expires| { deadline = Some(expires); true }));
    let (mut tx, mut rx) = tokio::io::duplex(1);
    tx.write_all(&[1]).await.unwrap();
    let send = write_track(&mut tx, &state, &owner, deadline.unwrap(), false, &[16], Some(&check),
        |_, _| panic!("rejected Samsung key armed the mixer"));
    tokio::pin!(send);
    tokio::select! {
        biased;
        _ = &mut send => panic!("blocked writer completed"),
        _ = tokio::task::yield_now() => {}
    }
    idle.store(false, Ordering::Release);
    assert_eq!(rx.read_u8().await.unwrap(), 1);
    assert!(!send.await.unwrap());
    assert!(!target.finish_track(1, None, |_, _, _| panic!()));
    for (id, dialect) in [(2, CarLifeDialect::SystemPlain32), (3, CarLifeDialect::CarWithEncrypted41)] {
        assert_eq!(target.track_key(&engine, 15, std::time::Instant::now(), Hid, Some(id), |_| panic!()), "Samsung");
        target.clear();
        let replacement = Arc::new(Mutex::new(Session::new(dialect)));
        target.bind(&replacement);
        assert!(!target.finish_track(id, None, |_, _, _| panic!()));
        target.clear();
        target.bind(&state);
    }
}

#[tokio::test]
async fn track_skip_is_published_once_only_after_a_complete_current_write() {
    use crate::media_key::skip::Source::{Hid, Wifi};
    use std::time::Instant;
    for plain in [false, true] {
        for outcome in ["sent", "iap-reset", "rebind", "shutdown", "broken"] {
            let state = if plain {
                let mut s = Session::new(CarLifeDialect::SystemPlain32);
                s.started = true;
                s.matched = true;
                s.info = Some(Default::default());
                Arc::new(Mutex::new(s))
            } else { microphone_test_session() };
            let target = HardKeyTarget::default();
            target.bind(&state);
            let engine = Arc::new(crate::shutdown::EngineShutdown::new());
            let owner = Arc::downgrade(&engine);
            let at = Instant::now();
            assert_eq!(target.track_key(&engine, 16, at, Hid, None, |_| true), if plain { "CMD" } else { "CTRL" });
            assert_eq!(target.track_key(&engine, 16, at, Wifi, None, |_| panic!()), "mirror");
            let (mut tx, mut rx) = tokio::io::duplex(1);
            let notified = std::cell::Cell::new(None);
            let before = Instant::now();
            let registered = Arc::new(AtomicBool::new(true));
            let check: IdleCheck = {
                let registered = registered.clone();
                Arc::new(move || registered.load(Ordering::Acquire))
            };
            let send = write_track(&mut tx, &state, &owner, at + TRACK_TTL, plain, &[8, 16],
                (outcome == "iap-reset").then_some(&check), |live, sent| {
                assert!(Arc::ptr_eq(live, &engine));
                assert!(state.try_lock().is_some());
                assert!(notified.replace(Some(sent)).is_none());
                false // A closed mixer must never retry a sent hard key.
            });
            tokio::pin!(send);
            tokio::select! {
                biased;
                _ = &mut send => panic!("partial frame reported as complete"),
                first = rx.read_u8() => assert_eq!(first.unwrap(), 8),
            }
            let first_written = Instant::now();
            assert!(notified.get().is_none());
            let replacement;
            match outcome {
                // After the first accepted byte the command is committed. Finish
                // the existing frame on this socket, never start a second one.
                "iap-reset" => registered.store(false, Ordering::Release),
                "rebind" => {
                    target.clear();
                    replacement = microphone_test_session();
                    target.bind(&replacement);
                    assert_eq!(target.track_key(&engine, 15, Instant::now(), Hid, None, |_| true), "CTRL");
                }
                "shutdown" => engine.request(false),
                "broken" => {
                    drop(rx);
                    assert!(send.await.is_err());
                    assert!(notified.get().is_none());
                    continue;
                }
                _ => {}
            }
            assert!(send.await.unwrap());
            assert_eq!(rx.read_u8().await.unwrap(), 16);
            assert_eq!(notified.get().is_some(), matches!(outcome, "sent" | "iap-reset"));
            if let Some(sent) = notified.get() { assert!((before..=first_written).contains(&sent)); }
        }
    }
}

#[tokio::test]
async fn native_track_rechecks_owner_after_backpressure_and_protocol_changes() {
    use crate::media_key::skip::Source::*;
    use crate::shutdown::EngineShutdown;
    use std::time::Instant;
    let target = HardKeyTarget::default();
    let state = microphone_test_session();
    target.bind(&state);
    let old = Arc::new(EngineShutdown::new());
    let at = Instant::now();
    assert_eq!(target.track_key(&old, 16, at, Hid, None, |_| true), "CTRL");
    let (mut tx, mut rx) = tokio::io::duplex(1);
    tx.write_all(&[1]).await.unwrap();
    let owner = Arc::downgrade(&old);
    let send = write_track(&mut tx, &state, &owner, at + TRACK_TTL, false, &[16], None,
        |_, _| panic!("retired engine armed the mixer"));
    tokio::pin!(send);
    tokio::select! {
        biased;
        _ = &mut send => panic!("blocked writer completed"),
        _ = tokio::task::yield_now() => {}
    }
    old.request(false);
    assert_eq!(rx.read_u8().await.unwrap(), 1);
    assert!(!send.await.unwrap());
    let next = Arc::new(EngineShutdown::new());
    let at = Instant::now();
    assert_eq!(target.track_key(&next, 16, at, Wifi, None, |_| true), "CTRL");
    assert_eq!(target.track_key(&old, 15, at, Bluetooth, None, |_| panic!()), "stale");
    assert_eq!(target.track_key(&next, 16, at, Hid, None, |_| panic!()), "mirror");
    target.clear();
    let plain = Arc::new(Mutex::new(Session::new(CarLifeDialect::SystemPlain32)));
    target.bind(&plain);
    let before = plain.lock().keys_bound_at.unwrap() - Duration::from_millis(1);
    assert_eq!(target.track_key(&next, 15, before, Bluetooth, None, |_| panic!()), "stale");
    assert!(!write_track(&mut tokio::io::sink(), &state, &Arc::downgrade(&next),
        at + TRACK_TTL, false, &[16], None, |_, _| panic!("stale key armed the mixer")).await.unwrap());
}

#[test]
fn voice_ctrl_requires_current_authenticated_encrypted_round() {
    let target = HardKeyTarget::default();
    let encrypted = || Arc::new(Mutex::new(Session::new(CarLifeDialect::CarWithEncrypted41)));
    let old = encrypted();
    target.bind(&old);
    assert_eq!(target.route(), None);
    let admit = |state: &Shared| {
        let mut s = state.lock();
        s.proof_ok = true;
        s.admitted = true;
        s.ready = true;
    };
    admit(&old);
    let Some(VoiceRoute::EncryptedCtrl(epoch)) = target.route() else { panic!() };
    assert!(target.encrypted_start(epoch, || true));
    assert!(!target.queue_for_epoch(epoch, 0x22));
    target.clear();
    assert!(!target.encrypted_start(epoch, || panic!()));
    let new = encrypted();
    admit(&new);
    target.bind(&new);
    let before = new.lock().keys_bound_at.unwrap() - std::time::Duration::from_millis(1);
    assert_eq!(target.route_at(before), None);
    assert!(matches!(target.route(), Some(VoiceRoute::EncryptedCtrl(_))));
    assert!(!target.encrypted_start(epoch, || panic!()));
    let plain = Arc::new(Mutex::new(Session::new(CarLifeDialect::SystemPlain32)));
    target.bind(&plain);
    assert_eq!(target.route_at(before), None);
    let cmd_epoch = target.epoch().unwrap();
    target.bind(&new);
    assert!(!target.queue_for_epoch(cmd_epoch, 0x22));
    target.bind(&plain);
    assert!(matches!(target.route(),Some(VoiceRoute::Cmd(_))));
    assert!(!target.encrypted_start(epoch, || panic!()));
}

#[cfg(test)]
mod video_packet_probe;
#[cfg(test)]
mod auto_protocol_tests;
#[cfg(test)]
pub(super) use video_packet_probe::VideoPacketProbe;

#[cfg(test)]
pub(super) fn canvas_for_receiver(width:u32,height:u32)->(u32,u32) {
    super::fit_video_canvas(width, height, 2560)
}

#[derive(Clone, Default)]
pub(super) struct TouchGesture {
    active: bool,
    last: (u32, u32),
    primary_id: Option<u32>,
    secondary: Option<(u32, (u32, u32))>,
    compound: bool,
}

pub(super) const TOUCH_CANCEL: u32 = 3;
const TOUCH_POINTER_DOWN: u32 = 5;
const TOUCH_POINTER_UP: u32 = 6;
const TOUCH_SECOND_INDEX: u32 = 1 << 8;

impl TouchGesture {
    pub fn accept(&mut self,action:u32,x:u32,y:u32,size:(u32,u32))->Option<Vec<u8>> {
        if size.0<2 || size.1<2 {return None;}
        let point=(x.min(size.0-1),y.min(size.1-1));
        let kind=match action {
            TOUCH_DOWN if !self.active=>{self.active=true;0x68002},
            TOUCH_DOWN | TOUCH_MOVE if self.active=>0x68004,
            TOUCH_UP if self.active=>{self.active=false;0x68003},
            _=>return None,
        };
        if kind!=0x68003 {self.last=point;}
        let mut body=Vec::new();
        proto::varint(&mut body,1,self.last.0 as u64);
        proto::varint(&mut body,2,self.last.1 as u64);
        Some(build_cmd_frame(kind,&body))
    }

    pub(super) fn accept_report(&mut self, report: &crate::airplay::TouchInput, size: (u32, u32)) -> Vec<Vec<u8>> {
        let action = report.action & 0xff;
        if action == TOUCH_CANCEL || size.0 < 2 || size.1 < 2 {
            return self.release();
        }

        if report.pointers.is_empty() {
            if self.compound {
                // A legacy report cannot move either pointer of a compound gesture.
                // A fresh DOWN ends the old gesture before starting a single touch.
                if action == TOUCH_DOWN {
                    let mut frames = self.release();
                    frames.extend(self.accept(action, report.x, report.y, size));
                    return frames;
                }
                return if action == TOUCH_UP { self.finish_compound(TOUCH_UP, self.last) } else { Vec::new() };
            }
            return self.accept(action, report.x, report.y, size).into_iter().collect();
        }

        let point = |p: &crate::airplay::TouchPoint| (p.x.min(size.0 - 1), p.y.min(size.1 - 1));
        if action == TOUCH_DOWN {
            let mut frames = self.release();
            let first = &report.pointers[0];
            self.primary_id = Some(first.id);
            frames.extend(self.accept(TOUCH_DOWN, first.x, first.y, size));
            return frames;
        }
        if !self.active { return Vec::new(); }

        let primary = report.pointers.iter().find(|p| Some(p.id) == self.primary_id).map(point);
        let changed = report.pointers.get((report.action >> 8) as usize);
        match action {
            TOUCH_POINTER_DOWN if self.secondary.is_none() => {
                let (Some(primary), Some(other)) = (primary, changed.filter(|p| Some(p.id) != self.primary_id)) else {
                    return Vec::new();
                };
                self.last = primary;
                self.secondary = Some((other.id, point(other)));
                self.compound = true;
                vec![Self::compound_frame(TOUCH_POINTER_DOWN | TOUCH_SECOND_INDEX, primary, self.secondary.map(|(_, p)| p))]
            }
            TOUCH_MOVE => {
                let Some(primary) = primary else { return Vec::new(); };
                if !self.compound {
                    return self.accept(TOUCH_MOVE, primary.0, primary.1, size).into_iter().collect();
                }
                let secondary = if let Some((id, _)) = self.secondary {
                    let Some(p) = report.pointers.iter().find(|p| p.id == id).map(point) else { return Vec::new(); };
                    self.secondary = Some((id, p));
                    Some(p)
                } else { None };
                self.last = primary;
                vec![Self::compound_frame(TOUCH_MOVE, primary, secondary)]
            }
            TOUCH_POINTER_UP => {
                let (Some((second_id, old_second)), Some(released), Some(primary)) = (self.secondary, changed, primary) else {
                    return Vec::new();
                };
                let second = report.pointers.iter().find(|p| p.id == second_id).map(point).unwrap_or(old_second);
                if released.id == second_id {
                    self.last = primary;
                    self.secondary = None;
                    vec![Self::compound_frame(TOUCH_POINTER_UP | TOUCH_SECOND_INDEX, primary, Some(second))]
                } else if Some(released.id) == self.primary_id {
                    // CarLife receivers follow a single remaining MOVE with pointer ID 0.
                    // Close the old ID 1 before continuing that finger as the new primary.
                    self.primary_id = Some(second_id);
                    self.secondary = None;
                    self.last = second;
                    vec![Self::compound_frame(TOUCH_POINTER_UP, primary, Some(second)),
                        Self::compound_frame(TOUCH_UP, second, None), Self::compound_frame(TOUCH_DOWN, second, None)]
                } else { Vec::new() }
            }
            TOUCH_UP if self.compound => self.finish_compound(TOUCH_UP, primary.unwrap_or(self.last)),
            TOUCH_UP => {
                let up = self.accept(TOUCH_UP, 0, 0, size);
                *self = Self::default();
                up.into_iter().collect()
            }
            _ => Vec::new(),
        }
    }

    pub(super) fn release(&mut self) -> Vec<Vec<u8>> {
        if !self.active { return Vec::new(); }
        // A forced release must cancel even a one-finger tap so a held control cannot fire.
        self.finish_compound(TOUCH_CANCEL, self.last)
    }

    fn finish_compound(&mut self, action: u32, primary: (u32, u32)) -> Vec<Vec<u8>> {
        let mut frames = Vec::new();
        if let Some((_, second)) = self.secondary {
            frames.push(Self::compound_frame(TOUCH_POINTER_UP | TOUCH_SECOND_INDEX, primary, Some(second)));
        }
        frames.push(Self::compound_frame(action, primary, None));
        *self = Self::default();
        frames
    }

    fn compound_frame(action: u32, primary: (u32, u32), secondary: Option<(u32, u32)>) -> Vec<u8> {
        let mut body = Vec::new();
        proto::varint(&mut body, 1, u64::from(action));
        proto::varint(&mut body, 2, u64::from(primary.0));
        proto::varint(&mut body, 3, u64::from(primary.1));
        if let Some((x, y)) = secondary {
            proto::varint(&mut body, 4, u64::from(x));
            proto::varint(&mut body, 5, u64::from(y));
        }
        build_cmd_frame(0x68001, &body)
    }
}

pub(super) struct Session {
    dialect: CarLifeDialect,
    #[cfg(test)]
    probe_reset: Option<Arc<ResetRequests>>,
    #[cfg(test)]
    probe_reset_written: bool,
    challenge: String,
    info: Option<(String, String, String)>,
    proof_ok: bool,
    pub(super) protocol_progress: Arc<Progress>,
    admitted: bool,
    features_requested: bool,
    features_sent: bool,
    feature_ack: bool,
    feature_deadline: Option<tokio::time::Instant>,
    rsa: Option<Arc<rsa::RsaPrivateKey>>,
    seed: Option<Vec<u8>>,
    ready: bool,
    init_sent: bool,
    init_fps: Option<u32>,
    init_canvas: Option<(u32,u32)>,
    init_display: ReceiverDisplay,
    reconfigure_request: Arc<Notify>,
    pub(super) encoder_epoch: u64,
    encoder_actual: Option<(u32,u32)>,
    encoder_fps: Option<u32>,
    #[cfg(test)]
    init_used_fallback: bool,
    declared_display: Option<(u32,u32)>,
    pub started: bool,
    pub(super) video_start_written: Arc<Notify>,
    pub(super) diagnostic_attempt: u64,
    pub(super) diagnostic_round: u64,
    pub(super) sync_delay: Option<Duration>,
    pub(super) carwith_native_recovery: bool,
    pub(super) encoder_sync: Option<watch::Sender<VideoSync>>,
    pub(super) voice_trace: Option<Arc<super::channel_diagnostics::VoiceMark>>,
    pub(super) video_sync_received: Option<watch::Sender<VideoSync>>,
    pub(super) native_canvas: Option<watch::Sender<NativeCanvas>>,
    plain_native_feature: bool,
    matched: bool,
    navigation_requested: bool,
    navigation_started: bool,
    vehicle_gps_subscribed: bool,
    tracks: TrackKeys,
    voice_epoch: u64,
    keys_bound_at: Option<std::time::Instant>,
    voice_request: Arc<Notify>,
    mic_prepare: Option<mic_prepare::Preparation>,
    voice_lease: Option<tokio::time::Instant>,
    voice_pending: std::collections::VecDeque<(u64, std::time::Instant)>,
}

impl Default for Session {
    fn default() -> Self {
        Self { dialect: CarLifeDialect::default(), challenge: format!("2.0;{}", uuid::Uuid::new_v4().simple()), info: None,
            #[cfg(test)]
            probe_reset: None,
            #[cfg(test)]
            probe_reset_written: false,
            #[cfg(test)]
            init_used_fallback: false,
            proof_ok: false, protocol_progress: Arc::new(Progress::default()), admitted: false, features_requested: false, features_sent: false, feature_ack: false, feature_deadline: None,
            init_display: ReceiverDisplay::default(),
            diagnostic_attempt: 0,
            diagnostic_round: 0,
            sync_delay: None, carwith_native_recovery: false, encoder_sync: None,
            voice_trace: None,
            mic_prepare: None,
            rsa: None, seed: None, ready: false, init_sent: false, init_fps: None, init_canvas: None, reconfigure_request: Arc::new(Notify::new()), encoder_epoch: 0, encoder_actual: None, encoder_fps: None, declared_display: None, started: false, video_start_written:Arc::new(Notify::new()), video_sync_received:None, native_canvas:None, plain_native_feature:false, matched: false, navigation_requested: false, navigation_started: false, vehicle_gps_subscribed: false, tracks: TrackKeys::default(), voice_epoch: 0, keys_bound_at: None, voice_request: Arc::new(Notify::new()), voice_lease: None, voice_pending: std::collections::VecDeque::new() }
    }
}

#[cfg(test)]
pub(super) fn microphone_test_session()->Shared { let mut s=Session::new(CarLifeDialect::CarWithEncrypted41);s.started=true;s.proof_ok=true;s.admitted=true;s.ready=true;s.seed=Some(vec![7;16]);Arc::new(Mutex::new(s)) }

type Action = (u32, Vec<u8>);

enum CryptoWork {
    GenerateKey,
    DecryptSeed { key: Arc<rsa::RsaPrivateKey>, encoded: String },
}

enum CommandCrypto {
    PublicKey { key: Arc<rsa::RsaPrivateKey>, encoded: String },
    Seed(Vec<u8>),
}

impl CryptoWork {
    fn execute(self) -> Result<CommandCrypto, String> {
        match self {
            Self::GenerateKey => {
                #[cfg(test)]
                let started = {
                    log::info!(target: "carwith_probe", "RSA-2048 keygen begin");
                    std::time::Instant::now()
                };
                let key = rsa::RsaPrivateKey::new(&mut rand::thread_rng(), 2048).map_err(|e| e.to_string())?;
                #[cfg(test)]
                log::info!(target: "carwith_probe", "RSA-2048 keygen done duration_us={}", started.elapsed().as_micros());
                let der = key.to_public_key().to_public_key_der().map_err(|e| e.to_string())?;
                let encoded = base64::Engine::encode(&base64::engine::general_purpose::STANDARD, der.as_bytes());
                Ok(CommandCrypto::PublicKey { key: Arc::new(key), encoded })
            }
            Self::DecryptSeed { key, encoded } => {
                let encrypted = base64::Engine::decode(&base64::engine::general_purpose::STANDARD, encoded)
                    .map_err(|e| e.to_string())?;
                let seed = key.decrypt(rsa::Pkcs1v15Encrypt, &encrypted).map_err(|e| e.to_string())?;
                if !matches!(seed.len(), 16 | 24 | 32) { return Err("invalid AES seed length".into()); }
                Ok(CommandCrypto::Seed(seed))
            }
        }
    }
}

fn is_encryption_handshake(dialect: CarLifeDialect, kind: u32) -> bool {
    match kind {
        CMD_MD_AUTHEN_RESPONSE => dialect != CarLifeDialect::SystemPlain32,
        CMD_MD_RSA_KEY_REQUEST | CMD_MD_AES_SEED | CMD_MD_ENCRYPT_READY => true,
        _ => false,
    }
}

fn observe_buffered_authentication(progress: &Progress, dialect: CarLifeDialect, mut buffered: &[u8]) {
    // The AES seed cannot be installed before authentication is observed, so
    // only the pre-key stream needs this lookahead. Leave validation and all
    // protocol side effects in their original wire order.
    if progress.authentication.load(Ordering::Relaxed) { return; }
    while let Some((kind, _, consumed)) = cmd_frame_parts(buffered) {
        if is_encryption_handshake(dialect, kind) {
            progress.authentication.store(true, Ordering::Relaxed);
            return;
        }
        buffered = &buffered[consumed..];
    }
}

impl Session {
    pub(super) fn new(dialect: CarLifeDialect) -> Self {
        static NEXT_VOICE_EPOCH: std::sync::atomic::AtomicU64=std::sync::atomic::AtomicU64::new(1);
        let mut session=Self::default();session.dialect=dialect;
        session.voice_epoch=NEXT_VOICE_EPOCH.fetch_add(1,std::sync::atomic::Ordering::Relaxed);
        session
    }
    fn encrypted_ready(&self) -> bool { self.proof_ok && self.admitted && self.ready }

    pub(super) fn navigation_ready(&self) -> bool {
        match self.dialect {
            CarLifeDialect::CarWithEncrypted41 => self.encrypted_ready(),
            CarLifeDialect::SystemPlain30 | CarLifeDialect::SystemPlain32 => self.started && self.matched && self.info.is_some() && self.init_sent,
            CarLifeDialect::SystemAuto => false,
        }
    }
    #[cfg(test)]
    pub(super) fn protocol_evidence(&self) -> super::protocol_selection::Evidence {
        self.protocol_progress.evidence()
    }
    pub(super) fn is_system_plain(&self) -> bool { self.dialect.is_system_plain() }

    pub(super) fn media_ready(&self) -> bool {
        // Audio lanes retain their format and playback during video reconfiguration.
        self.started || (self.is_system_plain() && self.encoder_epoch!=0)
    }
    pub(super) fn request_reconfigure(&self) -> Option<u64> {
        if self.is_system_plain() && self.started && !self.native_canvas_status().is_some_and(NativeCanvas::awaiting_video) {
            self.reconfigure_request.notify_one();
            return Some(self.encoder_epoch);
        }
        None
    }
    fn native_canvas_status(&self) -> Option<NativeCanvas> {
        self.native_canvas.as_ref().map(|trial| *trial.borrow())
    }
    fn reconfigure(&mut self, display:ReceiverDisplay, cfg:&CarLifeConfig) -> Result<Vec<Action>,String> {
        if !self.is_system_plain() || !self.started || self.native_canvas_status().is_some_and(NativeCanvas::awaiting_video) {
            return Ok(Vec::new());
        }
        // A new encoder epoch keeps the owning CMD socket and the HU identity.
        // Feature ACK/timeout and INIT are independently deduplicated for this epoch.
        self.declared_display = (display.size.0>=2 && display.size.1>=2).then_some(display.size);
        if let Some(old) = self.encoder_sync.take() {
            old.send_if_modified(|v| v.finish(VideoSync::Expired));
        }
        self.encoder_epoch=self.encoder_epoch.wrapping_add(1).max(1);
        self.started=false;self.features_sent=false;self.feature_ack=false;self.feature_deadline=None;
        self.init_sent=false;self.init_fps=None;self.init_canvas=None;self.encoder_actual=None;self.encoder_fps=None;
        if let Some(trial) = &self.native_canvas {
            trial.send_if_modified(|status| {
                if *status != NativeCanvas::Accepted { return false; }
                *status = NativeCanvas::Idle;
                true
            });
        }
        self.receive_prepared(u32::MAX, &[], cfg, None)
    }
    fn feature_timeout(&self) -> Option<tokio::time::Instant> {
        self.feature_deadline.filter(|_| !self.init_sent)
    }
    fn vehicle_gps_ready(&self) -> bool {
        if self.is_system_plain() { self.media_ready() }
        else { self.vehicle_gps_subscribed && self.started && self.navigation_ready() }
    }
    fn track_ready(&self, plain: bool) -> bool {
        if plain { self.voice_ready() }
        else { self.dialect == CarLifeDialect::CarWithEncrypted41 && self.started && self.encrypted_ready() }
    }
    fn voice_ready(&self) -> bool {
        self.is_system_plain() && self.media_ready() && self.matched && self.info.is_some()
    }
    fn queue_voice(&mut self, key: u64) -> bool {
        if !matches!(key, 0x21 | 0x22) || !self.voice_ready() || self.voice_pending.len() >= 16 { return false; }
        self.voice_pending.push_back((key, std::time::Instant::now() + Duration::from_secs(2)));
        self.voice_request.notify_one();
        true
    }
    fn take_voice(&mut self) -> Option<u64> {
        while let Some((key, deadline)) = self.voice_pending.pop_front() {
            if std::time::Instant::now() < deadline && self.voice_ready() {
                if !self.voice_pending.is_empty() { self.voice_request.notify_one(); }
                return Some(key);
            }
        }
        None
    }
    pub fn encrypt(&self, bytes: &[u8]) -> Result<Vec<u8>, String> { crypt(bytes, self.seed.as_deref(), true) }
    pub fn decrypt(&self, bytes: &[u8]) -> Result<Vec<u8>, String> { crypt(bytes, self.seed.as_deref(), false) }

    fn observe_command(&self, kind: u32, body: &[u8]) {
        if is_encryption_handshake(self.dialect, kind) {
            self.protocol_progress.authentication.store(true, Ordering::Relaxed);
        }
        if kind == CMD_VERSION_MATCH_STATUS {
            match first_int(body, 1) {
                Some(1) => self.protocol_progress.version_matched.store(true, Ordering::Relaxed),
                Some(0 | 2) => self.protocol_progress.version_rejected.store(true, Ordering::Relaxed),
                _ => {}
            }
        }
    }

    // Take only the inputs the background job needs. A timed-out job can
    // neither hold the session lock nor publish a result to a retired round.
    fn crypto_work(&self, kind: u32, body: &[u8]) -> Result<Option<CryptoWork>, String> {
        if self.is_system_plain() { return Ok(None); }
        match kind {
            CMD_MD_RSA_KEY_REQUEST => {
                if !self.features_sent || self.rsa.is_some() { return Err("RSA request out of order".into()); }
                Ok(Some(CryptoWork::GenerateKey))
            }
            CMD_MD_AES_SEED => {
                if self.seed.is_some() { return Err("duplicate seed".into()); }
                let key = self.rsa.clone().ok_or("seed before RSA")?;
                let encoded = pb_first_string(body, 1).ok_or("missing seed")?;
                Ok(Some(CryptoWork::DecryptSeed { key, encoded }))
            }
            _ => Ok(None),
        }
    }

    #[cfg(test)]
    fn receive(&mut self, kind: u32, body: &[u8], cfg: &CarLifeConfig) -> Result<Vec<Action>, String> {
        self.observe_command(kind, body);
        let crypto = self.crypto_work(kind, body)?.map(CryptoWork::execute).transpose()?;
        self.receive_prepared(kind, body, cfg, crypto)
    }

    fn receive_prepared(&mut self, kind: u32, body: &[u8], cfg: &CarLifeConfig, crypto: Option<CommandCrypto>) -> Result<Vec<Action>, String> {
        let mut out = Vec::new();
        let plain = self.is_system_plain();
        let plain_32 = self.dialect == CarLifeDialect::SystemPlain32;
        // 3.2 uses the box's version check without negotiating a content key.
        if plain && is_encryption_handshake(self.dialect, kind) {
            return Err(format!("encrypted handshake message in {:?}", self.dialect));
        }
        match kind {
            CMD_MD_AUTHEN_RESULT if plain => {
                if !self.matched || (!plain_32 && self.info.is_none()) || first_int(body,1)!=Some(1) {
                    return Err("plaintext admission rejected/out of order".into());
                }
                self.admitted=true;
                out.push((CMD_HU_MD_AUTH_RESULT_ACK,vec![]));
            }
            CMD_VERSION_MATCH_STATUS if plain => {
                if first_int(body, 1) != Some(1) { return Err("protocol version rejected".into()); }
                if !self.matched {
                    out.push((CMD_HU_STATISTIC_INFO, proto_statistic_payload()));
                    if plain_32 {
                        let mut request = Vec::new();
                        proto::string(&mut request, 1, "CarLife_1.0.0");
                        out.push((CMD_HU_AUTHEN_REQUEST, request));
                    }
                }
                self.matched = true;
            }
            CMD_MD_INFO if plain => {
                if self.info.is_none() {
                    self.info = Some(Default::default());
                    let mut identity=cfg.clone();
                    if let Some((w,h))=self.declared_display { identity.width=w;identity.height=h; }
                    out.push((CMD_HU_INFO, proto_hu_info_payload(&identity)));
                }
            }
            CMD_MD_FEATURE_CONFIG_REQUEST if plain => { self.features_requested |= plain_32; }
            0x10026 if plain => {
                if let Some(control)=system_module_control(body) { out.push((0x18028,control)); }
            }
            0x10022 if plain && self.features_sent => { self.feature_ack = true; }
            // The phone can ask before admission. The fix itself is gated on the encrypted session.
            0x10031 if cfg.vehicle_gps.is_some() => {
                let mut gps_module = Vec::new();
                proto::varint(&mut gps_module, 1, 0);
                proto::varint(&mut gps_module, 2, 1);
                let mut modules = Vec::new();
                proto::varint(&mut modules, 1, 1);
                proto::bytes(&mut modules, 2, &gps_module);
                out.push((0x18032, modules));
                emit_log("CARWITH-GPS: capability reply 0x18032 module=0 flag=1");
            }
            0x10033 | 0x10034 if cfg.vehicle_gps.is_some() && first_int(body, 1) == Some(0) => {
                self.vehicle_gps_subscribed = kind == 0x10033 && first_int(body, 2) == Some(1);
                emit_log(&format!("CARWITH-GPS: subscription 0x{kind:x} active={}", self.vehicle_gps_subscribed));
            }
            CMD_VERSION_MATCH_STATUS => {
                if self.matched || first_int(body, 1) != Some(1) { return Err("protocol version rejected/duplicate".into()); }
                self.matched = true;
                out.push((CMD_HU_STATISTIC_INFO, proto_statistic_payload()));
            }
            CMD_MD_INFO => {
                if !self.matched || self.info.is_some() { return Err("MD_INFO out of order".into()); }
                let text = |id| pb_first_string(body, id).filter(|s| !s.trim().is_empty() && s.len() <= 1024)
                    .ok_or_else(|| format!("MD_INFO missing field {id}"));
                self.info = Some((text(4)?, text(14)?, text(20)?));
                let mut request = Vec::new();
                proto::string(&mut request, 1, &self.challenge);
                out.push((CMD_HU_INFO, proto_hu_info_payload(cfg)));
                out.push((CMD_HU_AUTHEN_REQUEST, request));
            }
            // The box treats this legacy version response as informational.
            // The local CarLife service separately grants admission to the stream.
            CMD_MD_AUTHEN_RESPONSE if plain_32 => {}
            CMD_MD_AUTHEN_RESPONSE => {
                let (brand, model, sdk) = self.info.as_ref().ok_or("auth before MD_INFO")?;
                if self.proof_ok { return Err("duplicate challenge response".into()); }
                let proof = pb_first_string(body, 1).ok_or("missing challenge proof")?;
                let material = format!("CARLIFE{brand}{model}{sdk}{}", &self.challenge[4..]);
                let expected = format!("{:x}", md5::Md5::digest(material.as_bytes()));
                if proof.len() != 32 || !proof.bytes().zip(expected.bytes()).all(|(a,b)| a == b) {
                    return Err("CarWith challenge proof mismatch".into());
                }
                self.proof_ok = true;
                out.push((CMD_HU_AUTHEN_RESULT, proto_authen_result_payload(true)));
            }
            CMD_MD_AUTHEN_RESULT => {
                if self.info.is_none() || self.admitted || first_int(body, 1) != Some(1) {
                    return Err("channel admission rejected/out of order".into());
                }
                self.admitted = true;
                out.push((CMD_HU_MD_AUTH_RESULT_ACK, vec![]));
            }
            CMD_MD_FEATURE_CONFIG_REQUEST => {
                if self.info.is_none() { return Err("features before MD_INFO".into()); }
                self.features_requested = true;
            }
            CMD_MD_RSA_KEY_REQUEST => {
                let Some(CommandCrypto::PublicKey { key, encoded }) = crypto else {
                    return Err("RSA key result missing".into());
                };
                let mut payload = Vec::new(); proto::string(&mut payload, 1, &encoded);
                self.rsa = Some(key);
                out.push((CMD_HU_RSA_PUBLIC_KEY, payload));
            }
            CMD_MD_AES_SEED => {
                let Some(CommandCrypto::Seed(seed)) = crypto else {
                    return Err("AES seed result missing".into());
                };
                self.seed = Some(seed);
                out.push((CMD_HU_AES_ACK, vec![]));
            }
            CMD_MD_ENCRYPT_READY => {
                if !body.is_empty() || self.seed.is_none() || self.ready { return Err("invalid ENCRYPT_READY".into()); }
                self.ready = true;
            }
            CMD_VIDEO_ENCODER_INIT_DONE => {
                if !self.init_sent || self.started { return Err("VIDEO_INIT_DONE out of order".into()); }
                let (w,h) = parse_encoder_info(body);
                if w < 2 || h < 2 { return Err("invalid encoder dimensions".into()); }
                // Arm before START can race the first picture on the VIDEO socket.
                self.encoder_sync = self.sync_delay.map(|_| watch::Sender::new(VideoSync::Waiting));
                self.started = true;
                self.encoder_actual=Some((w,h));
                self.encoder_fps = first_int(body, 3).and_then(|rate| u32::try_from(rate).ok()).filter(|&rate| rate > 0);
                out.push((CMD_VIDEO_ENCODER_START, vec![]));
                // A confirmed subscription belongs to CMD and survives a VIDEO reconfiguration.
                if cfg.navigation_updates && !self.navigation_started {
                    self.navigation_requested = true;
                    out.push((0x18043, navigation::subscription(navigation::MODULES)));
                }
            }
            0x10044 if self.navigation_requested && !self.navigation_started && self.navigation_ready() => {
                self.navigation_requested = false;
                match navigation::confirmed_modules(body) {
                    Some(ids) if !ids.is_empty() => {
                        self.navigation_started = true;
                        out.push((0x18045, navigation::subscription(&ids)));
                        emit_log(&format!("CARWITH-NAV: START confirmed modules={ids:?}"));
                    }
                    Some(_) => emit_log("CARWITH-NAV: no requested module supported; skip START"),
                    None => emit_log("CARWITH-NAV: invalid subscription response; skip START"),
                }
            }
            CMD_FOREGROUND | CMD_SCREEN_ON => {
                if self.matched { out.push((CMD_HU_GO_TO_FOREGROUND, vec![])); }
            }
            0x10024 if self.started && self.navigation_ready() => {
                if let Some(mic) = cfg.microphone.as_ref() {
                    if let Some(prepare) = &mut self.mic_prepare {
                        prepare.start(mic);
                    } else {
                        mic.request(true);
                        emit_log("CARWITH-MIC: RECOG_START; request declared car microphone");
                    }
                }
            }
            mic_prepare::START if body.is_empty() && self.started && self.encrypted_ready() => {
                if let (Some(prepare), Some(mic)) = (&mut self.mic_prepare, &cfg.microphone) {
                    prepare.request(mic.generation());
                }
            }
            0x10023 => {
                if let Some(prepare) = &mut self.mic_prepare { prepare.cancel("RECORD_END"); }
                if let Some(mic) = cfg.microphone.as_ref() { mic.request(false); }
            }
            0x10022 => {
                // The assistant may have closed its dialog without RECORD_END.
                // Retire only the prompt reply, leaving the capture policy unchanged.
                if let Some(prepare) = &mut self.mic_prepare { prepare.background(); }
                if cfg.microphone.is_some() { emit_log("CARWITH-MIC: background WAKEUP_START ignored; recognition requests only"); }
            }
            CMD_MD_EXIT => return Err("peer exited CarWith".into()),
            _ => {}
        }
        let feature_ready = if plain {
            self.matched && self.info.is_some() && (!plain_32 || self.features_requested)
        } else {
            self.proof_ok && self.features_requested
        };
        if !self.features_sent && feature_ready {
            self.features_sent = true;
            let mut features = if plain_32 {
                vec![("FOCUS_UI", 0), ("VOICE_MIC", 1), ("AUDIO_TRANSMISSION_MODE", 0)]
            } else {
                vec![("CONTENT_ENCRYPTION", u64::from(!plain)), ("VOICE_MIC", u64::from(cfg.microphone.is_none()))]
            };
            if plain && !plain_32 {
                features.push(("CONNECT_TYPE", 5));
                features.push(("I_FRAME_INTERVAL", 20));
                self.feature_deadline = Some(tokio::time::Instant::now() + Duration::from_secs(2));
            }
            self.plain_native_feature = plain_32 && self.native_canvas_status() == Some(NativeCanvas::Idle) &&
                self.declared_display.or_else(|| cfg.cached_system_canvas.as_ref()
                    .filter(|hint| (hint.is_current)()).map(|hint| hint.size)).is_some_and(valid_native_canvas);
            if self.plain_native_feature || !plain_32 && (plain || self.declared_display.is_some()) {
                features.push(("DISABLE_RESOLUTION_OPTION", 1));
            }
            let mut payload = Vec::new();
            proto::varint(&mut payload, 1, features.len() as u64);
            for (key, value) in features {
                let mut entry = Vec::new();
                proto::string(&mut entry, 1, key);
                proto::varint(&mut entry, 2, value);
                proto::bytes(&mut payload, 2, &entry);
            }
            if plain && !plain_32 {
                proto::varint(&mut payload,3,0);
                proto::string(&mut payload,4,&cfg.bt_name);
                proto::string(&mut payload,5,&cfg.bt_address);
            }
            out.push((CMD_HU_FEATURE_CONFIG_RESPONSE, payload));
        }
        let init_ready = if plain_32 {
            self.features_sent && self.admitted
        } else if plain {
            self.features_sent && (self.feature_ack || self.feature_deadline.is_some_and(|at| tokio::time::Instant::now() >= at))
        } else {
            self.proof_ok && self.admitted && self.ready
        };
        if !self.init_sent && init_ready {
            self.init_sent = true;
            let fps = cfg.source_fps(cfg.fps);
            self.init_fps = Some(fps);
            let (width,height) = self.declared_display.unwrap_or((cfg.width,cfg.height));
            let (w,h) = cfg.source_canvas(width, height);
            self.init_canvas = Some((w,h));
            self.init_display = ReceiverDisplay {
                size: self.declared_display.unwrap_or_default(),
                max_fps: Some(cfg.fps),
                ..ReceiverDisplay::default()
            };
            #[cfg(test)]
            { self.init_used_fallback = self.declared_display.is_none(); }
            out.push((CMD_VIDEO_ENCODER_INIT, proto_encoder_info_payload(w,h,fps)));
        }
        Ok(out)
    }
}

impl Drop for Session { fn drop(&mut self) { if let Some(seed) = &mut self.seed { seed.fill(0); } } }

// Only the public dialect responds to module reports. Bound both allocations and
// parsing work; a truncated/unknown protobuf structure cannot terminate CMD.
#[derive(Clone, Copy)]
enum ModuleField<'a> { Int(u64), Bytes(&'a [u8]) }
fn module_fields(bytes:&[u8])->Option<Vec<(u32,ModuleField<'_>)>> {
    if bytes.len()>4096 { return None; }
    let mut at=0;let mut fields=Vec::new();let mut scanned=0;
    while at<bytes.len() {
        scanned+=1;if scanned>96 { return None; }
        let (tag,next)=pb_read_varint(bytes,at)?;at=next;
        let field=u32::try_from(tag>>3).ok()?;if field==0 {return None;}
        match tag&7 {
            0=>{let (value,next)=pb_read_varint(bytes,at)?;at=next;fields.push((field,ModuleField::Int(value)));}
            2=>{
                let (len,next)=pb_read_varint(bytes,at)?;
                let end=next.checked_add(usize::try_from(len).ok()?)?;
                let value=bytes.get(next..end)?;at=end;fields.push((field,ModuleField::Bytes(value)));
            }
            1=>{at=at.checked_add(8)?;if at>bytes.len(){return None;}}
            5=>{at=at.checked_add(4)?;if at>bytes.len(){return None;}}
            _=>return None,
        }
    }
    Some(fields)
}
fn system_module_control(body:&[u8])->Option<Vec<u8>> {
    let fields=module_fields(body)?;let mut count=None;let mut modules=0;let mut enabled=Vec::new();
    for (field,value) in fields {
        match (field,value) {
            (1,ModuleField::Int(value))=>{if count.replace(value).is_some(){return None;}}
            (2,ModuleField::Bytes(bytes))=>{
                modules+=1;if modules>32{return None;}
                let mut id=None;let mut status=None;
                for (field,value) in module_fields(bytes)? {
                    match (field,value) {
                        (1,ModuleField::Int(value))=>{if id.replace(value).is_some(){return None;}}
                        (2,ModuleField::Int(value))=>{if status.replace(value).is_some(){return None;}}
                        (1|2,_)=>return None,
                        _=>{}
                    }
                }
                let (id,status)=(id?,status?);
                if (1..=9).contains(&id) && !(matches!(id,4|6) && status==0) && !enabled.contains(&id) {enabled.push(id);}
            }
            (1|2,_)=>return None,
            _=>{}
        }
    }
    if count.is_some_and(|count|count!=modules) || enabled.is_empty(){return None;}
    let mut out=Vec::new();proto::varint(&mut out,1,enabled.len() as u64);
    for id in enabled {
        let mut entry=Vec::new();proto::varint(&mut entry,1,id);proto::varint(&mut entry,2,1);proto::bytes(&mut out,2,&entry);
    }
    Some(out)
}

fn first_int(bytes: &[u8], field: u32) -> Option<u64> {
    let mut i = 0;
    while i < bytes.len() {
        let (tag,n) = pb_read_varint(bytes,i)?; i=n;
        match tag & 7 {
            0 => { let (value,n) = pb_read_varint(bytes,i)?; i=n; if tag >> 3 == field as u64 { return Some(value); } }
            2 => { let (len,n) = pb_read_varint(bytes,i)?; i=n.checked_add(usize::try_from(len).ok()?)?; if i>bytes.len() { return None; } }
            _ => return None,
        }
    }
    None
}

fn crypt(bytes: &[u8], key: Option<&[u8]>, encrypt: bool) -> Result<Vec<u8>,String> {
    if bytes.is_empty() || key.is_none() { return Ok(bytes.to_vec()); }
    let key = key.unwrap();
    let mut data = bytes.to_vec();
    if encrypt { let n=16-data.len()%16; data.extend(std::iter::repeat(n as u8).take(n)); }
    else if data.len()%16 != 0 { return Err("AES body not block aligned".into()); }
    macro_rules! apply { ($cipher:ty) => {{
        let cipher = <$cipher>::new_from_slice(key).map_err(|_| "invalid AES key")?;
        for block in data.chunks_exact_mut(16) {
            let block = aes::cipher::generic_array::GenericArray::from_mut_slice(block);
            if encrypt { cipher.encrypt_block(block); } else { cipher.decrypt_block(block); }
        }
    }}; }
    match key.len() { 16 => apply!(aes::Aes128), 24 => apply!(aes::Aes192), 32 => apply!(aes::Aes256), _ => return Err("invalid AES key".into()) }
    if !encrypt {
        let n = *data.last().ok_or("missing padding")? as usize;
        if n==0 || n>16 || n>data.len() || !data[data.len()-n..].iter().all(|&v| v as usize==n) { return Err("invalid AES padding".into()); }
        data.truncate(data.len()-n);
    }
    Ok(data)
}

/// Only the CMD writer owns the phone-microphone lease. Media actors may disappear
/// while this socket remains alive, so their timers cannot provide the final STOP.
async fn write_system_voice(wr:&mut tokio::net::tcp::OwnedWriteHalf, state:&Shared, key:u64) -> Result<(),String> {
    let mut body=Vec::new();proto::varint(&mut body,1,key);
    let written=tokio::time::timeout(Duration::from_millis(250),send_cmd(wr,0x68008,&body)).await;
    if !matches!(written,Ok(true)) { return Err("System CarLife voice command write failed".into()); }
    state.lock().voice_lease=if key==0x21 {Some(tokio::time::Instant::now()+Duration::from_secs(60))} else {None};
    if key == 0x21 {
        let trace = state.lock().voice_trace.clone();
        if let Some(trace) = trace { trace.written("CMD"); }
    }
    crate::emit_hid_log(&format!("VOICE-KEY: System CMD 0x68008 key=0x{key:x} written (recognition unconfirmed)"));
    Ok(())
}

/// A stream of foreground/keepalive messages must not keep an automatic probe
/// half-open forever. Authentication allows the longer budget, never plaintext.
pub(super) async fn handshake_deadline(progress: &Progress) {
    let start = tokio::time::Instant::now();
    tokio::time::sleep_until(start + Duration::from_secs(8)).await;
    let stage = progress.evidence();
    if stage.started {return std::future::pending().await;}
    if stage.authentication {
        tokio::time::sleep_until(start + Duration::from_secs(30)).await;
        if progress.evidence().started {return std::future::pending().await;}
    }
}

pub(super) fn accept_native_video(state: &Shared, epoch: u64, codec: crate::video_format::VideoCodec, data: &[u8]) -> bool {
    let sps = super::video::source_dimensions(codec, data);
    let (requested, ack, accepted, committed) = {
        let session = state.lock();
        if !session.started || session.encoder_epoch != epoch { return false; }
        let (Some(trial), Some(requested)) = (&session.native_canvas, session.init_canvas) else { return false; };
        let ack = session.encoder_actual;
        let accepted = matches_native_canvas(requested, ack, sps);
        let committed = trial.send_if_modified(|status| {
            if !matches!(*status, NativeCanvas::AwaitingVideo { epoch: pending, .. } if pending == epoch) {
                return false;
            }
            *status = if accepted { NativeCanvas::Accepted } else { NativeCanvas::Rejected };
            true
        });
        (requested, ack, accepted, committed)
    };
    if committed {
        let result = if !accepted { "mismatch" } else if sps == Some(requested) { "exact" } else { "source fallback" };
        emit_log(&format!("CARWITH-SIZE: first sync codec={} requested={requested:?} init_done={ack:?} sps={sps:?} native_canvas={result}", codec.as_str()));
    }
    committed && accepted
}

async fn write_display_init(
    wr: &mut tokio::net::tcp::OwnedWriteHalf,
    id: u32,
    requested: &DisplayRequest,
    cfg: &CarLifeConfig,
    state: &Shared,
) -> Result<bool, String> {
    let hint = cfg.cached_system_canvas.as_ref();
    if id != CMD_VIDEO_ENCODER_INIT || (hint.is_none() && cfg.source_budget.is_none() && state.lock().native_canvas.is_none()) {
        return Ok(false);
    }
    loop {
        wr.writable().await.map_err(|e| e.to_string())?;
        let display = *requested.borrow();
        let declared = display.size.0 >= 2 && display.size.1 >= 2;
        let ((width, height), source) = if declared {
            (display.size, "receiver")
        } else if let Some(hint) = hint.filter(|hint| (hint.is_current)()) {
            (hint.size, "receiver_cache")
        } else {
            ((cfg.width, cfg.height), "manual")
        };
        let (mode, budget) = cfg.select_source((width, height), display.effective_fps(cfg.fps),
            declared, display.preserve_source_canvas);
        let trial = {
            let session = state.lock();
            (!session.is_system_plain() || session.plain_native_feature)
                .then(|| session.native_canvas.clone()).flatten()
        }.filter(|trial| *trial.borrow() == NativeCanvas::Idle);
        let native = trial.as_ref().filter(|_| (declared || source == "receiver_cache") && !display.preserve_source_canvas)
            .and_then(|_| cfg.select_native_canvas((width, height), mode.1, budget));
        let ((w, h), fps) = native.map(|native| (native.size, native.fps)).unwrap_or(mode);
        let body = proto_encoder_info_payload(w, h, fps);
        let wire = state.lock().encrypt(&body)?;
        let frame = build_cmd_frame(id, &wire);
        // Choose again after WouldBlock. Once TCP has accepted a prefix, finish that frame.
        let written = match wr.try_write(&frame) {
            Ok(0) => return Err("CarLife INIT write returned zero".into()),
            Ok(n) => n,
            Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => continue,
            Err(e) => return Err(format!("CarLife INIT write failed: {e}")),
        };
        {
            let mut session = state.lock();
            session.init_canvas = Some((w, h));
            session.init_fps = Some(fps);
            session.init_display = display;
            if let Some(trial) = trial.filter(|_| native.is_some()) {
                trial.send_replace(NativeCanvas::AwaitingVideo {
                    epoch: session.encoder_epoch,
                    deadline: tokio::time::Instant::now() + Duration::from_secs(5),
                });
            }
        }
        let budget = native.or(budget);
        cfg.publish_source_budget(budget);
        wr.write_all(&frame[written..]).await.map_err(|e| e.to_string())?;
        let _ = wr.flush().await;
        emit_log(&format!("CARWITH-HS: TX 0x{id:x} payload={}B wire={}B", body.len(), wire.len()));
        emit_log(&format!("CARWITH-SIZE: receiver={width}x{height} request={w}x{h} requested_fps={} effective_fps={fps} canvas_source={source} budget={budget:?}", cfg.fps));
        return Ok(true);
    }
}

pub(super) async fn run(stream: TcpStream, events: mpsc::UnboundedSender<CarLifeEvent>,
    size: Arc<Mutex<(u32,u32)>>, requested: DisplayRequest, cfg: CarLifeConfig, state: Shared, reset_request: Arc<ResetRequests>, can_reopen_display: bool) -> Result<(),String> {
    let (mut rd, mut wr) = stream.into_split();
    let version = match cfg.dialect {
        CarLifeDialect::SystemPlain30 => vec![8, 3, 16, 0],
        CarLifeDialect::SystemPlain32 => vec![8, 3, 16, 2],
        _ => proto_version_payload(),
    };
    if !send_cmd(&mut wr, CMD_HU_PROTOCOL_VERSION, &version).await { return Err("version write failed".into()); }
    #[cfg(test)]
    log::info!(target: "carwith_probe", "CMD TX written id=0x{CMD_HU_PROTOCOL_VERSION:x}");
    let mut buf=Vec::new(); let mut chunk=[0;4096];
    let mut display_updates = requested.subscribe();
    // Each new CMD socket needs the current value once, even if the source survived the dial.
    let mut theme = cfg.theme.as_ref().map(super::theme::ThemeSource::subscribe);
    let mut sent_theme = None;
    let mut next_reset = tokio::time::Instant::now();
    let mut startup_reset: Option<SyncRetry> = None;
    #[cfg(test)]
    { state.lock().probe_reset = Some(reset_request.clone()); }
    let mut navigation_diagnostics = super::navigation::Diagnostics::default();
    let mut rx_log = super::log_sampling::CommandRx::default();
    let reconfigure_request=state.lock().reconfigure_request.clone();
    let voice_request = state.lock().voice_request.clone();
    let mic_ready = state.lock().mic_prepare.as_ref().map(|p| p.wake.clone());
    let track_request = state.lock().tracks.request.clone();
    let mut last_track: Option<(u64, std::time::Instant)> = None;
    let protocol_progress = state.lock().protocol_progress.clone();
    let mut next_gps = tokio::time::Instant::now();
    let mut gps_sent = 0_u64;
    let system_plain = cfg.dialect.is_system_plain();
    let source_sync = state.lock().video_sync_received.as_ref().map(watch::Sender::subscribe);
    let mut late_sync_deadline = None;
    let mut source_selection = None;
    loop {
        let (started, init_canvas, init_fps, init_display, actual, native_status, can_advertise_native) = {
            let session = state.lock();
            (session.started, session.init_canvas, session.init_fps, session.init_display, session.encoder_actual,
                session.native_canvas_status(), !system_plain || session.plain_native_feature)
        };
        let display = *display_updates.borrow_and_update();
        let receiver_fps = display.effective_fps(cfg.fps);
        let mut waiting_for_source_sync = false;
        let can_adjust = system_plain || can_reopen_display;
        let live_mode = if started && display.confirmed && (can_adjust || cfg.source_budget.is_some()) {
            let size = if display.preserve_source_canvas { actual.or(init_canvas).unwrap_or(display.size) }
                else { display.size };
            let selection_fps = if system_plain {
                receiver_fps
            } else {
                // The hardware budget can select a different canvas at a different rate.
                // Keep the current selection for this receiver viewport until it changes.
                let selection = source_selection.get_or_insert(init_display);
                if selection.size != display.size || selection.preserve_source_canvas != display.preserve_source_canvas {
                    *selection = display;
                }
                selection.effective_fps(cfg.fps)
            };
            let (mut mode, mut budget) = cfg.select_source(size, selection_fps, size.0 >= 2 && size.1 >= 2,
                display.preserve_source_canvas);
            if !display.preserve_source_canvas && can_advertise_native &&
                native_status.is_some_and(|status| status != NativeCanvas::Rejected) {
                if let Some(native) = cfg.select_native_canvas(size, mode.1, budget) {
                    mode = (native.size, native.fps);
                    budget = Some(native);
                }
            }
            cfg.publish_source_budget(budget);
            Some(mode)
        } else { None };
        if let Some((target, fps)) = live_mode.filter(|_| can_adjust) {
            let (w, h) = display.size;
            let target_changed = !display.preserve_source_canvas && w >= 2 && h >= 2 &&
                init_canvas.is_some_and(|initial| initial != target);
            if system_plain {
                if !native_status.is_some_and(NativeCanvas::awaiting_video) &&
                    (target_changed || init_fps.is_some_and(|initial| initial != fps)) {
                    reconfigure_request.notify_one();
                }
            } else {
                // The aspect-ratio threshold belongs to AirPlay stretching. Reopen the
                // source when its acknowledged pixel canvas still differs from the new INIT.
                let resize = target_changed && actual.is_some_and(|source| source != target);
                let late_lower_fps = !display.preserve_source_canvas &&
                    init_fps.is_some_and(|initial| initial > fps.min(receiver_fps));
                // The generic CarWith START watchdog already owns missing-picture recovery.
                waiting_for_source_sync = !cfg.recover_missing_first_frame && late_lower_fps &&
                    source_sync.as_ref().is_some_and(|sync| *sync.borrow() == VideoSync::Waiting);
                if waiting_for_source_sync && late_sync_deadline.is_none() {
                    let now = tokio::time::Instant::now();
                    if let Some(sync) = &source_sync {
                        startup_reset.get_or_insert_with(|| SyncRetry::new(sync.clone(), Duration::ZERO, now))
                            .expedite(now);
                    }
                    late_sync_deadline = Some(now + Duration::from_secs(8));
                }
                let no_sync = waiting_for_source_sync &&
                    late_sync_deadline.is_some_and(|deadline| tokio::time::Instant::now() >= deadline) &&
                    source_sync.as_ref().is_some_and(|sync| *sync.borrow() == VideoSync::Waiting);
                if resize || no_sync {
                    *size.lock() = (0, 0);
                    emit_log(&format!("CARWITH-SIZE: late receiver={w}x{h} restart local source once for {}x{} resize={resize} no_sync={no_sync}",target.0,target.1));
                    return Ok(());
                }
            }
        }
        if !waiting_for_source_sync { late_sync_deadline = None; }
        let gps = cfg.vehicle_gps.as_ref().filter(|_| state.lock().vehicle_gps_ready());
        let feature_deadline = state.lock().feature_timeout();
        let (voice_deadline, track, mic_reply) = {
            let s = state.lock();
            (s.voice_lease, s.tracks.pending.front().map(|(key, expires, _)| (*key, *expires)),
                s.mic_reply())
        };
        let theme_ready = started && theme.is_some() && state.lock().navigation_ready();
        let read = tokio::select! {
            _ = async { mic_ready.as_ref().unwrap().notified().await }, if mic_ready.is_some() && mic_reply.is_none() => continue,
            writable = wr.writable(), if mic_reply.is_some() && mic_prepare::can_reply(&buf) => {
                writable.map_err(|e| e.to_string())?;
                let before = buf.len();
                mic_prepare::write(&rd, &wr, &mut buf, &mut chunk, &state, &cfg, mic_reply.unwrap()).await?;
                if buf.len() == before { continue; }
                None // read ahead into buf, dispatch it through the normal parser
            }
            _ = async { theme.as_mut().unwrap().changed().await }, if theme_ready => {
                // The config holds the sender. Coalesce changes while START or a previous write was pending.
                let mode = *theme.as_mut().unwrap().borrow_and_update();
                let Some(night) = mode.night else { continue };
                if sent_theme == Some((mode.epoch, night)) { continue; }
                // CarlifeThemeChange.themeModes is a required int32, including explicit LIGHT=0.
                let wire = state.lock().encrypt(&[8, u8::from(night)])?;
                if !send_cmd(&mut wr, super::theme::HU_THEME_CHANGE, &wire).await {
                    return Err("CarLife theme write failed".into());
                }
                sent_theme = Some((mode.epoch, night));
                emit_log(&format!("CARLIFE-THEME: TX 0x18078 night={night} dialect={:?}", cfg.dialect));
                continue;
            }
            _ = reconfigure_request.notified(), if system_plain => {
                let display=*requested.borrow();
                let mut epoch_cfg=cfg.clone();epoch_cfg.fps=display.effective_fps(cfg.fps);
                let actions = {
                    let mut encoder = state.lock();
                    let previous = encoder.encoder_epoch;
                    let actions = encoder.reconfigure(display, &epoch_cfg)?;
                    if previous != encoder.encoder_epoch {
                        reset_request.retire_encoder();
                        startup_reset = None;
                    }
                    actions
                };
                for (id,body) in actions {
                    if write_display_init(&mut wr, id, &requested, &cfg, &state).await? { continue; }
                    if !send_cmd(&mut wr,id,&body).await { return Err("System CarLife reconfiguration write failed".into()); }
                }
                continue;
            }
            _ = track_request.notified(), if system_plain && track.is_none() => continue,
            // Pace identical presses without blocking CMD reads or the voice stop lease.
            _ = async {
                if let (Some((code, _)), Some((last, sent))) = (track, last_track) {
                    if code == last {
                        tokio::time::sleep_until((sent + Duration::from_millis(55)).into()).await;
                    }
                }
            }, if system_plain && track.is_some() => {
                let (code, expires, owner, check) = {
                    let mut s = state.lock();
                    if s.tracks.pending.front().map(|(key, expires, _)| (*key, *expires)) != track { continue; }
                    let Some((code, expires, check)) = s.tracks.pending.pop_front() else { continue; };
                    (code, expires, s.tracks.owner.clone(), check)
                };
                let wire = build_cmd_frame(CTRL_CAR_HARD_KEY_CODE, &[8, code as u8]);
                match tokio::time::timeout(Duration::from_millis(250),
                    write_track(&mut wr, &state, &owner, expires, true, &wire, check.as_ref(),
                        crate::notify_gateway_track_skip)).await {
                    Ok(Ok(false)) => continue,
                    Ok(Ok(true)) => {}
                    _ => return Err("CarLife track hard key write failed".into()),
                }
                last_track = Some((code, std::time::Instant::now()));
                crate::emit_hid_log(&format!("MEDIA-KEY: CMD written key={code}"));
                continue;
            }
            _ = voice_request.notified(), if system_plain => {
                let requested = state.lock().take_voice();
                if let Some(key) = requested {
                    let active=state.lock().voice_lease.is_some();
                    // A replacement media actor cannot know that this CMD still has
                    // an active recognition lease. Restart it in the same writer.
                    if key==0x21 && active {write_system_voice(&mut wr,&state,0x22).await?;}
                    // The source fallback may beat an old actor's STOP to this writer.
                    if key==0x21 || active {write_system_voice(&mut wr,&state,key).await?;}
                }
                continue;
            }
            _ = async {tokio::time::sleep_until(voice_deadline.unwrap()).await}, if voice_deadline.is_some() && system_plain => {
                write_system_voice(&mut wr,&state,0x22).await?;
                continue;
            }
            _ = async { tokio::time::sleep_until(feature_deadline.unwrap()).await }, if feature_deadline.is_some() => {
                let display = *requested.borrow();
                let mut timer_cfg = cfg.clone();
                timer_cfg.fps = display.effective_fps(cfg.fps);
                let actions = {
                    let mut session = state.lock();
                    session.declared_display = (display.size.0 >= 2 && display.size.1 >= 2).then_some(display.size);
                    session.receive_prepared(u32::MAX, &[], &timer_cfg, None)?
                };
                for (id, body) in actions {
                    if write_display_init(&mut wr, id, &requested, &cfg, &state).await? { continue; }
                    let wire = state.lock().encrypt(&body)?;
                    if !send_cmd(&mut wr, id, &wire).await { return Err("System CarLife INIT timer write failed".into()); }
                }
                continue;
            }
            _ = tokio::time::sleep_until(next_gps), if gps.is_some() => {
                if let Some(payload) = gps.and_then(|pending| pending.take()) {
                    let encrypted = state.lock().encrypt(&payload)?;
                    let written = tokio::time::timeout(Duration::from_millis(250),
                        send_cmd(&mut wr, super::vehicle_gps::GPS_MESSAGE, &encrypted)).await;
                    if !matches!(written, Ok(true)) {
                        emit_log("CARWITH-GPS: 0x18010 command write failed");
                        return Err("CarWith GPS command write failed".into());
                    }
                    gps_sent += 1;
                    if gps_sent <= 3 || gps_sent % 30 == 0 {
                        emit_log(&format!("CARWITH-GPS: TX 0x18010 count={gps_sent} payload={}B wire={}B",
                            payload.len(), encrypted.len()));
                    }
                }
                next_gps = tokio::time::Instant::now() + super::vehicle_gps::MIN_INTERVAL;
                continue;
            }
            _ = display_updates.changed() => continue,
            _ = async { tokio::time::sleep_until(late_sync_deadline.unwrap()).await }, if late_sync_deadline.is_some() => continue,
            reset = async {
                // Leave the single Notify permit pending through the cooldown.
                // The command socket can still read and handle other work meanwhile.
                if next_reset > tokio::time::Instant::now() { tokio::time::sleep_until(next_reset).await; }
                let Some(retry) = &startup_reset else { return reset_request.notified().await; };
                tokio::select! {
                    biased;
                    request = reset_request.notified() => request,
                    // Timer requests must stay bound to the originating encoder.
                    _ = tokio::time::sleep_until(retry.deadline) => ResetReason::MissingFirstFrame(retry.sync.clone()),
                }
            }, if started => {
                let startup = matches!(reset, ResetReason::MissingFirstFrame(_));
                // mcarplay CarLifeSession.requestKeyFrame: CMD 0x1800B, not CTRL or START.
                if !reset.send(&mut wr, &state).await.map_err(|e| format!("CarWith RESET write failed: {e}"))? {
                    if startup { startup_reset = None; }
                    continue;
                }
                // A screen request also satisfies the current retry. Never fire two timers.
                if let Some(retry) = startup_reset.as_mut() {
                    if startup {
                        let (attempt, round) = { let s = state.lock(); (s.diagnostic_attempt, s.diagnostic_round) };
                        crate::emit_media_trace(crate::timing::monotonic_nanos() / 1_000_000, "source_video_reset",
                            &format!("source_attempt={attempt} round={round} mode={:?} reason=no_sync_after_{}s", cfg.dialect, retry.delay.as_secs()));
                    }
                    retry.sent(tokio::time::Instant::now());
                }
                #[cfg(test)]
                { state.lock().probe_reset_written = true; }
                next_reset = tokio::time::Instant::now() + Duration::from_secs(1);
                emit_log("CARWITH-HS: TX 0x1800b VIDEO_ENCODER_RESET (keyframe request)");
                continue;
            }
            result = async {
                if started { Ok(rd.read(&mut chunk).await) }
                else { tokio::time::timeout(Duration::from_secs(20),rd.read(&mut chunk)).await }
            } => Some(result.map_err(|_| "CarWith command timeout")?),
        };
        if let Some(read) = read {
            let n=read.map_err(|e|format!("CMD read ioKind={:?} errno={:?}", e.kind(), e.raw_os_error()))?;
            if n==0 { return Err("CarWith command EOF".into()); }
            buf.extend_from_slice(&chunk[..n]);
        }
        observe_buffered_authentication(&protocol_progress, cfg.dialect, &buf);
        while let Some((kind, payload, consumed)) = read_cmd_frame(&buf) {
            // Production RX diagnostics below run after processing, which can include key generation.
            #[cfg(test)]
            log::info!(target: "carwith_probe", "CMD RX complete id=0x{kind:x} wire_bytes={consumed}");
            buf.drain(..consumed);
            let (payload, crypto_work) = {
                let session = state.lock();
                let decoded = session.decrypt(&payload)?;
                session.observe_command(kind, &decoded);
                let work = session.crypto_work(kind, &decoded);
                (decoded, work)
            };
            let display=*requested.borrow();
            let (w, h) = display.size;
            let declared = (w >= 2 && h >= 2).then_some((w, h));
            let mut cfg_copy=cfg.clone();
            cfg_copy.fps = display.effective_fps(cfg.fps);
            let actions = async {
                let crypto = if let Some(work) = crypto_work? {
                    let mut worker = tokio::task::JoinSet::new();
                    worker.spawn_blocking(move || work.execute());
                    Some(worker.join_next().await.expect("one crypto job").map_err(|error| error.to_string())??)
                } else {
                    None
                };
                let mut session = state.lock();
                session.declared_display = declared;
                session.receive_prepared(kind, &payload, &cfg_copy, crypto)
            }.await.map_err(|error| {
                emit_log(&format!("CARLIFE-PROTOCOL: RX rejected id=0x{kind:x} bytes={} mode={:?}: {error}",payload.len(),cfg.dialect));
                error
            })?;
            let status={let s=state.lock(); (s.proof_ok,s.admitted,s.ready)};
            if matches!(kind, super::navigation::NEXT_TURN | super::navigation::ASSISTANT) {
                let trace=navigation_diagnostics.observe("CMD",kind,consumed-8,Some(payload.len()));
                dispatch_navigation(kind,&payload,&state,&events,trace);
            } else if rx_log.due(kind, payload.len(), status == (true,true,true), std::time::Instant::now()) {
                emit_log(&format!("CARWITH-HS: RX 0x{kind:x} {}B proof={} admitted={} encrypted={}",payload.len(),status.0,status.1,status.2));
            }
            if kind == super::media_info::MEDIA_INFO {
                let ready = { let s = state.lock(); s.started && s.navigation_ready() };
                if ready {
                    if let Some((info, art)) = super::media_info::decode_parts(&payload) {
                        let _ = events.send(CarLifeEvent::MediaInfo(info, art));
                    }
                }
            }
            if kind==CMD_VIDEO_ENCODER_INIT_DONE {
                let (w,h)=parse_encoder_info(&payload); *size.lock()=(w,h);
                let ack = state.lock().encoder_fps;
                emit_log(&format!("CARWITH-SIZE: actual={w}x{h} encoder_ack_fps={ack:?}; touch target uses actual source pixels"));
                if let Some(rate) = ack { let _ = events.send(CarLifeEvent::EncoderFrameRate(rate)); }
                let _=events.send(CarLifeEvent::EncoderResolution { width:w,height:h });
            }
            if kind == CMD_GO_TO_DESKTOP && payload.is_empty() && state.lock().navigation_ready() && state.lock().started {
                let _ = events.send(CarLifeEvent::GoToDesktop);
            }
            for (id,body) in actions {
                if write_display_init(&mut wr, id, &requested, &cfg, &state).await? { continue; }
                let encrypted=state.lock().encrypt(&body)?;
                if !send_cmd(&mut wr,id,&encrypted).await { return Err(format!("CarWith write 0x{id:x} failed")); }
                emit_log(&format!("CARWITH-HS: TX 0x{id:x} payload={}B wire={}B",body.len(),encrypted.len()));
                if id == CMD_HU_FEATURE_CONFIG_RESPONSE {
                    emit_log(&format!("CARWITH-SIZE: prefer_vehicle_resolution={}", declared.is_some()));
                }
                if id==CMD_VIDEO_ENCODER_INIT {
                    let (width,height) = declared.unwrap_or((cfg.width,cfg.height));
                    emit_log(&format!("CARWITH-SIZE: receiver={width}x{height} request={}x{} max_edge={} requested_fps={} effective_fps={}",first_int(&body,1).unwrap_or(0),first_int(&body,2).unwrap_or(0),cfg.source_max_edge.unwrap_or(2560),cfg.fps,first_int(&body,3).unwrap_or(0)));
                }
                if id==CMD_VIDEO_ENCODER_START {
                    protocol_progress.started.store(true, Ordering::Relaxed);
                    startup_reset = {
                        let s = state.lock();
                        s.encoder_sync.as_ref().zip(s.sync_delay)
                            .map(|(sync, delay)| {
                                let now = tokio::time::Instant::now();
                                // The native trial runs from INIT, not START. After a display
                                // reopen the generic startup watchdog has already been spent.
                                let delay = match s.native_canvas_status() {
                                    Some(NativeCanvas::AwaitingVideo { deadline, .. }) if s.carwith_native_recovery =>
                                        delay.min(Duration::from_secs(2)).min(deadline.saturating_duration_since(now) / 2),
                                    _ => delay,
                                };
                                SyncRetry::new(sync.subscribe(), delay, now)
                            })
                    };
                    state.lock().video_start_written.notify_one();
                    if cfg.dialect == CarLifeDialect::CarWithEncrypted41 {
                        let (attempt, round) = { let s = state.lock(); (s.diagnostic_attempt, s.diagnostic_round) };
                        emit_log(&format!("CARWITH-START: stage=video_start_written attempt={attempt} round={round}"));
                    }
                    emit_log("CARWITH-NAV: authenticated CMD/DATA monitoring 0x10030; dashboard card alone does not confirm HUD output");
                    let _=events.send(CarLifeEvent::Handshake);
                    let state = match cfg.dialect {
                        CarLifeDialect::SystemPlain30 => "System CarLife 3.0 plaintext video START sent",
                        CarLifeDialect::SystemPlain32 => "System CarLife 3.2 plaintext video START sent",
                        _ => "CarWith proof/admission/encryption complete; video START sent",
                    };
                    emit_state("carlife_active", state);
                }
            }
        }
    }
}

async fn write_touch_frames(
    stream: &mut TcpStream, state: &Shared, frames: Vec<Vec<u8>>, grant: Option<&crate::airplay::TouchGrant>,
) -> std::io::Result<bool> {
    let (wire, epoch, system) = {
        let session = state.lock();
        if !session.started { return Ok(false); }
        let mut wire = Vec::new();
        for frame in frames {
            let (kind, body, _) = read_cmd_frame(&frame).expect("locally encoded touch frame");
            let encrypted = session.encrypt(&body).map_err(std::io::Error::other)?;
            wire.extend(build_cmd_frame(kind, &encrypted));
        }
        (wire, session.encoder_epoch, session.is_system_plain())
    };
    if grant.is_none() && !system {
        stream.write_all(&wire).await?;
        return Ok(true);
    }
    let mut written = 0;
    while written < wire.len() {
        stream.writable().await?;
        let session = system.then(|| state.lock());
        let write = || stream.try_write(&wire[written..]);
        let result = if session.as_ref().is_some_and(|s| s.encoder_epoch != epoch || !s.started) {
            None
        } else if let Some(grant) = grant {
            // A viewport change forbids starting an old report. Finish a report whose
            // first byte already went out so the receiving CTRL parser stays in sync.
            if written == 0 { grant.with_current(write) }
            else { grant.with_screen_ownership(write) }
        } else {
            Some(write())
        };
        match result {
            None if written == 0 => return Ok(false),
            None => return Err(std::io::Error::new(std::io::ErrorKind::Interrupted, "touch ownership changed during CTRL write")),
            Some(Ok(0)) => return Err(std::io::ErrorKind::WriteZero.into()),
            Some(Ok(count)) => written += count,
            Some(Err(error)) if error.kind() == std::io::ErrorKind::WouldBlock => continue,
            Some(Err(error)) => return Err(error),
        }
    }
    Ok(true)
}

pub(super) async fn control(mut stream: TcpStream, queue: Arc<Mutex<Vec<QueuedControl>>>, state: Shared, stop: Arc<Notify>) -> ChannelEnd {
    let mut sent=0u64;
    let mut last_selector: Option<(u64, std::time::Instant)> = None;
    let mut gesture = TouchGesture::default();
    let mut gesture_grant: Option<crate::airplay::TouchGrant> = None;
    let mut encoder_epoch=state.lock().encoder_epoch;
    loop {
        let epoch=state.lock().encoder_epoch;
        if epoch!=encoder_epoch {
            // System reconfiguration keeps CTRL alive. Retire old coordinates and
            // gesture state before accepting any input for the next encoder epoch.
            queue.lock().clear();
            let cancel=gesture.release().concat();
            if !cancel.is_empty() {
                let result = tokio::time::timeout(Duration::from_millis(250), stream.write_all(&cancel)).await;
                if let Some(end) = ChannelEnd::write_error("CTRL", "cancelWrite", result) { return end; }
            }
            gesture_grant=None;encoder_epoch=epoch;
        }
        if gesture_grant.as_ref().is_some_and(|grant| grant.with_current(|| ()).is_none()) {
            if let Err(e) = write_touch_frames(&mut stream, &state, gesture.release(), None).await { return ChannelEnd::io("CTRL", "releaseWrite", e); }
            gesture_grant = None;
        }
        let frame={let mut q=queue.lock(); if q.is_empty(){None}else{Some(q.remove(0))}};
        if let Some(packet)=frame {
            if let Some(input) = packet.touch {
                if packet.expires.is_some_and(|at| std::time::Instant::now() >= at) { continue; }
                match input {
                    QueuedTouch::Release => {
                        if let Err(e) = write_touch_frames(&mut stream, &state, gesture.release(), None).await { return ChannelEnd::io("CTRL", "releaseWrite", e); }
                        gesture_grant = None;
                    }
                    QueuedTouch::Report(report, size) => {
                        let same_grant = match (gesture_grant.as_ref(), report.grant.as_ref()) {
                            (Some(old), Some(new)) => old.same_as(new),
                            (None, None) => true,
                            _ => false,
                        };
                        if report.action & 0xff == TOUCH_CANCEL {
                            if same_grant {
                                if let Err(e) = write_touch_frames(&mut stream, &state, gesture.release(), None).await { return ChannelEnd::io("CTRL", "releaseWrite", e); }
                                gesture_grant = None;
                            }
                            continue;
                        }
                        {
                            let session=state.lock();
                            if (session.is_system_plain() || report.mapped_size.is_some()) &&
                                (!session.started || session.encoder_actual != Some(size)) { continue; }
                        }
                        if report.grant.as_ref().is_some_and(|grant| grant.with_current(|| ()).is_none()) { continue; }
                        if gesture.active && !same_grant {
                            if let Err(e) = write_touch_frames(&mut stream, &state, gesture.release(), None).await { return ChannelEnd::io("CTRL", "releaseWrite", e); }
                            gesture_grant = None;
                        }
                        let mut next = gesture.clone();
                        let frames = next.accept_report(&report, size);
                        if frames.is_empty() { continue; }
                        match write_touch_frames(&mut stream, &state, frames, report.grant.as_ref()).await {
                            Ok(true) => {
                                gesture = next;
                                gesture_grant = if gesture.active { report.grant } else { None };
                                sent += 1;
                                if sent <= 8 || sent % 60 == 0 { crate::emit_hid_log(&format!("CARWITH-TOUCH: encrypted CTRL report #{sent}")); }
                            }
                            Ok(false) => {}
                            Err(e) => return ChannelEnd::io("CTRL", "touchWrite", e),
                        }
                    }
                }
                continue;
            }
            let Some((kind, body, _)) = read_cmd_frame(&packet.bytes) else {continue};
            let hard_key = if kind == CTRL_CAR_HARD_KEY_CODE { first_int(&body, 1) } else { None };
            let phone_key = hard_key.filter(|code| matches!(code, 2 | 3));
            let track_key = hard_key.filter(|&code| matches!(code, 15 | 16));
            let selector = hard_key.filter(|&code| matches!(code, SELECTOR_PREVIOUS | SELECTOR_NEXT)).or(track_key);
            // CarlifeTouchManager drops an identical hard key within 50ms of the previous one.
            if let (Some(code), Some((previous, sent_at))) = (selector, last_selector) {
                let due = sent_at + Duration::from_millis(55);
                if code == previous && due > std::time::Instant::now() {
                    if packet.expires.is_some_and(|expires| due >= expires) { continue; }
                    tokio::select! {
                        _ = stop.notified() => return ChannelEnd::new("CTRL", "stopped"),
                        _ = tokio::time::sleep_until(due.into()) => {}
                    }
                }
            }
            if packet.expires.is_some_and(|at|std::time::Instant::now()>=at) {
                if let Some(code) = phone_key { crate::emit_hid_log(&format!("PHONE-KEY: key={code} dropped expired")); }
                continue;
            }
            let wire={
                let s=state.lock();
                if (phone_key.is_some() || track_key.is_some()) && (s.dialect != CarLifeDialect::CarWithEncrypted41 || !s.started || !s.navigation_ready()) {
                    crate::emit_hid_log(if track_key.is_some() { "MEDIA-KEY: dropped before encrypted source ready" }
                        else { "PHONE-KEY: dropped before authenticated CarWith source ready" });
                    continue;
                }
                if !s.started { if packet.expires.is_some(){emit_log("CARWITH-CTRL: source not ready; command dropped");} continue; }
                let Ok(body)=s.encrypt(&body) else {return ChannelEnd::new("CTRL", "encryptFailed")};
                build_cmd_frame(kind,&body)
            };
            if let Some((ticket, guard)) = &packet.dialer_guard {
                if phone_key != Some(2) { continue; }
                match ticket.write(&stream, &state, guard, &wire).await {
                    Ok(true) => {}
                    Ok(false) => {
                        crate::emit_hid_log("PHONE-KEY: stale or busy requestUI dialer dropped");
                        continue;
                    }
                    Err(error) => return ChannelEnd::io("CTRL", "write", error),
                }
            } else if track_key.is_some() {
                let (Some((owner, check)), Some(expires)) = (&packet.track_owner, packet.expires) else { continue; };
                match write_track(&mut stream, &state, owner, expires, false, &wire, check.as_ref(),
                    crate::notify_gateway_track_skip).await {
                    Ok(false) => continue,
                    Ok(true) => {}
                    Err(error) => return ChannelEnd::io("CTRL", "write", error),
                }
            } else if let Err(error) = stream.write_all(&wire).await {
                if let Some(code) = phone_key { crate::emit_hid_log(&format!("PHONE-KEY: key={code} CTRL write failed")); }
                return ChannelEnd::io("CTRL", "write", error);
            }
            sent+=1;
            if let Some(code) = phone_key { crate::emit_hid_log(&format!("PHONE-KEY: encrypted CTRL written key={code} (execution unconfirmed)")); }
            if let Some(code) = hard_key {
                if code == 0x21 {
                    let trace = state.lock().voice_trace.clone();
                    if let Some(trace) = trace { trace.written("CTRL"); }
                }
                last_selector = selector.map(|key| (key, std::time::Instant::now()));
                if track_key.is_some() || code == 0x21 || sent <= 8 || sent % 60 == 0 {
                    crate::emit_hid_log(&format!("CARWITH-KEY: encrypted CTRL write key={code}"));
                }
            }
            if sent<=8 || sent%60==0 {crate::emit_hid_log(&format!("CARWITH-TOUCH: encrypted CTRL packet #{sent} wire={}B",wire.len()));}
        } else {
            let plain=state.lock().is_system_plain();
            tokio::select! {
                _=stop.notified()=>return ChannelEnd::new("CTRL", "stopped"),
                result=stream.readable(), if plain => {
                    if let Err(e) = result { return ChannelEnd::io("CTRL", "readable", e); }
                    let mut discard=[0u8;1024];
                    match stream.try_read(&mut discard) {
                        Ok(0)=>return ChannelEnd::new("CTRL", "eof"),
                        Err(error) if error.kind()!=std::io::ErrorKind::WouldBlock=>return ChannelEnd::io("CTRL", "read", error),
                        _=>{}
                    }
                }
                _=tokio::time::sleep(Duration::from_millis(8))=>{}
            }
        }
    }
}

fn dispatch_navigation(kind:u32, payload:&[u8], state:&Shared, events:&mpsc::UnboundedSender<CarLifeEvent>, trace:bool) {
    if kind != super::navigation::NEXT_TURN {return;}
    if !state.lock().navigation_ready() {
        if trace {emit_log("CARWITH-NAV: ignored before authenticated source ready");}
        return;
    }
    let update=super::navigation::decode(payload);
    if trace {
        if let Some(n)=&update {emit_log(&format!("CARWITH-NAV: decoded action={} turn={:?} distance={:?}m roadBytes={} (road/icon omitted)",n.action,n.turn,n.distance,n.road.len()));}
        else {emit_log("CARWITH-NAV: invalid navigation payload; guidance sample unavailable");}
    }
    let _=events.send(CarLifeEvent::Navigation(update));
}

pub(super) async fn data(mut stream:TcpStream,state:Shared,events:mpsc::UnboundedSender<CarLifeEvent>) -> ChannelEnd {
    emit_log("CARWITH-DATA: channel=DATA monitoring framed input (metadata only)");
    let mut buf=Vec::new(); let mut chunk=[0u8;4096];
    let mut diagnostic=super::navigation::Diagnostics::default();
    loop {
        let n=match stream.read(&mut chunk).await {
            Ok(0) => return ChannelEnd::new("DATA", "eof"),
            Err(error) => return ChannelEnd::io("DATA", "read", error),
            Ok(n) => n,
        };
        buf.extend_from_slice(&chunk[..n]);
        while let Some((kind,payload,consumed))=read_cmd_frame(&buf) {
            buf.drain(..consumed);
            if matches!(kind, super::navigation::NEXT_TURN | super::navigation::ASSISTANT) && state.lock().navigation_ready() {
                let plain=state.lock().decrypt(&payload);
                let trace=diagnostic.observe("DATA",kind,payload.len(),plain.as_ref().ok().map(Vec::len));
                if let Ok(plain)=plain {dispatch_navigation(kind,&plain,&state,&events,trace);}
                else if kind==super::navigation::NEXT_TURN {let _=events.send(CarLifeEvent::Navigation(None));}
            } else {diagnostic.observe("DATA",kind,payload.len(),None);}
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[tokio::test]
    async fn repeated_rotary_steps_arrive_after_the_carwith_debounce_interval() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let state = microphone_test_session();
        let queue = Arc::new(Mutex::new(vec![]));
        for code in [6, 6, 7] {
            queue.lock().push(QueuedControl {
                dialer_guard: None, track_owner: None,
                bytes: build_cmd_frame(0x68008, &[8, code]),
                expires: None,
                touch: None,
            });
        }
        let started = tokio::time::Instant::now();
        let writer = tokio::spawn(control(client, queue, state.clone(), Arc::new(Notify::new())));
        for expected in [6, 6, 7] {
            let mut frame = [0; 24];
            tokio::time::timeout(Duration::from_secs(2), peer.read_exact(&mut frame))
                .await.unwrap().unwrap();
            let (kind, body, _) = read_cmd_frame(&frame).unwrap();
            assert_eq!(kind, 0x68008);
            assert_eq!(state.lock().decrypt(&body).unwrap(), [8, expected]);
        }
        assert!(started.elapsed() >= Duration::from_millis(50));
        writer.abort();
    }

    #[test]
    fn console_keys_use_only_the_active_source_and_never_seek_tracks() {
        let queue=Arc::new(Mutex::new(Vec::new()));
        let hub = CarLifeHub {
            key_target: Default::default(), system_source: false,
            stop: Arc::new(DialStop::default()),
            input_queue: queue.clone(),
            encoder_size: Arc::new(Mutex::new((1920, 720))),
            keyframe_request: Arc::default(),
        };
        let engine = Arc::new(crate::shutdown::EngineShutdown::new());
        let mut local_keys = Vec::new();
        for (key, wire_code) in [
            (0x30001, 14), (0x30002, 20), (0x30003, 21), (0x30004, 22),
            (0x30005, 23), (0x30006, 24), (0x30007, 7), (0x30008, 6),
        ] {
            assert_eq!(crate::voice_key::event(key), None);
            crate::engine::route_display_key(None, key, |k| local_keys.push(k.usage));
            assert_eq!(local_keys.pop(), Some(key));
            crate::engine::route_display_key(Some((&hub, &engine)), key, |k| local_keys.push(k.usage));
            assert!(local_keys.is_empty(), "CarWith console key leaked to the local display");
            let packet = queue.lock().remove(0);
            assert!(packet.expires.is_some());
            assert_eq!(packet.bytes, [0, 2, 0, 0, 0, 6, 128, 8, 8, wire_code]);
        }
        crate::engine::route_display_key(None, 0xb5, |k| local_keys.push(k.usage));
        assert_eq!(local_keys.pop(), Some(0xb5));
        crate::engine::route_display_key(Some((&hub, &engine)), 0xb5, |_| panic!("unbound skip reached phone"));
        assert!(queue.lock().is_empty());
        let state = microphone_test_session();
        hub.key_target.bind(&state);
        for (usage, code) in [(0xb5, 16), (0xb6, 15)] {
            let mut mirror = crate::media_key::QueuedKey::from(usage);
            mirror.source = crate::media_key::skip::Source::Wifi;
            crate::engine::route_display_key(Some((&hub, &engine)), usage, |_| panic!("HID reached phone"));
            crate::engine::route_display_key(Some((&hub, &engine)), mirror, |_| panic!("iAP2 reached phone"));
            let mut packets = queue.lock();
            assert_eq!(packets.len(), 1);
            assert_eq!(packets.remove(0).bytes, [0, 2, 0, 0, 0, 6, 128, 8, 8, code]);
        }
    }

    #[tokio::test]
    async fn voice_start_uses_ctrl_protobuf_and_has_an_expiry() {
        let queue=Arc::new(Mutex::new(Vec::new()));
        let hub=CarLifeHub{key_target:Default::default(),system_source:false,stop:Arc::new(DialStop::default()),input_queue:queue.clone(),
            encoder_size:Arc::new(Mutex::new((1920,720))),keyframe_request:Arc::default()};
        {
            assert!(hub.system_voice_epoch().is_none());
            assert!(!hub.system_voice_key(0x22));
            let expected=33;
            hub.voice_start();
            let packet=queue.lock().remove(0);
            assert!(packet.expires.unwrap()>std::time::Instant::now());
            let (kind,body,_)=read_cmd_frame(&packet.bytes).unwrap();
            assert_eq!(kind,0x68008);assert_eq!(first_int(&body,1),Some(expected));
        }
    }

    #[test]
    fn phone_keys_preserve_carwith_commands_and_route_other_sources_to_local_call_control() {
        let engine = Arc::new(crate::shutdown::EngineShutdown::new());
        let queue=Arc::new(Mutex::new(Vec::new()));
        let mut hub=CarLifeHub{key_target:Default::default(),system_source:false,stop:Arc::new(DialStop::default()),input_queue:queue.clone(),
            encoder_size:Arc::new(Mutex::new((1920,720))),keyframe_request:Arc::default()};
        let mut local=Vec::new();
        for (key,code) in [(0xb0020,2),(0xb0026,3)] {
            crate::engine::route_display_key(None,key,|key|local.push(key.usage));
            assert_eq!(local.pop(), Some(key));
            crate::engine::route_display_key(Some((&hub, &engine)),key,|key|local.push(key.usage));
            assert!(local.is_empty());
            let packet=queue.lock().remove(0);
            assert!(packet.expires.unwrap() > std::time::Instant::now());
            assert!(packet.expires.unwrap() <= std::time::Instant::now()+Duration::from_secs(1));
            assert_eq!(packet.bytes,[0,2,0,0,0,6,128,8,8,code]);
        }
        hub.system_source=true;
        for key in [0xb0020, 0xb0026] {
            crate::engine::route_display_key(Some((&hub, &engine)),key,|key|local.push(key.usage));
            assert!(queue.lock().is_empty(),"system CarLife must not receive CarWith phone operations");
            assert_eq!(local.pop(), Some(key));
        }
        for key in [crate::consumer_hid::CARWITH_PHONE_HOOK, crate::consumer_hid::CARWITH_PHONE_DROP] {
            crate::engine::route_display_key(Some((&hub, &engine)),key,|key|local.push(key.usage));
            assert!(queue.lock().is_empty(),"system CarLife must not receive CarWith-only phone fallback");
            assert!(local.is_empty(),"CarWith-only phone fallback must not reach local call control");
        }
        hub.system_source=false;
        for (key,code) in [(crate::consumer_hid::CARWITH_PHONE_HOOK,2),(crate::consumer_hid::CARWITH_PHONE_DROP,3)] {
            crate::engine::route_display_key(Some((&hub, &engine)),key,|key|local.push(key.usage));
            assert!(local.is_empty());
            assert_eq!(queue.lock().remove(0).bytes,[0,2,0,0,0,6,128,8,8,code]);
        }
        hub.stop.cancel();
        crate::engine::route_display_key(Some((&hub, &engine)),0xb0026,|key|local.push(key.usage));
        assert!(queue.lock().is_empty());assert!(local.is_empty());
    }

    #[tokio::test]
    async fn phone_ctrl_encrypts_native_commands_and_drops_expired_or_unauthenticated_input() {
        let listener=TcpListener::bind("127.0.0.1:0").await.unwrap();
        let client=TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer,_)=listener.accept().await.unwrap();
        let state=microphone_test_session();
        let queue=Arc::new(Mutex::new(Vec::new()));
        let stop=Arc::new(Notify::new());
        let writer=tokio::spawn(control(client,queue.clone(),state.clone(),stop.clone()));
        for missing in 0..5 {
            {
                let mut session=state.lock();
                session.started=missing!=0;session.proof_ok=missing!=1;
                session.admitted=missing!=2;session.ready=missing!=3;
            }
            queue.lock().push(QueuedControl{
                dialer_guard: None, track_owner: None,
                bytes:build_cmd_frame(0x68008,&[8,2]),touch:None,
                expires:Some(if missing==4 {std::time::Instant::now()-Duration::from_secs(1)}
                    else {std::time::Instant::now()+Duration::from_secs(1)}),
            });
            tokio::time::timeout(Duration::from_secs(1),async {
                while !queue.lock().is_empty() {tokio::time::sleep(Duration::from_millis(1)).await;}
            }).await.unwrap();
            assert!(tokio::time::timeout(Duration::from_millis(30),peer.read_u8()).await.is_err(),
                "unready/expired telephone command was written: {missing}");
        }
        let engine = Arc::new(crate::shutdown::EngineShutdown::new());
        state.lock().keys_bound_at = Some(std::time::Instant::now());
        state.lock().tracks.owner = Arc::downgrade(&engine);
        for code in [2,3,15,16] {
            queue.lock().push(QueuedControl{dialer_guard: None, track_owner:(code >= 15).then(|| (Arc::downgrade(&engine), None)),bytes:build_cmd_frame(0x68008,&[8,code]),touch:None,
                expires:Some(std::time::Instant::now()+Duration::from_secs(1))});
            let mut frame=[0;24];
            tokio::time::timeout(Duration::from_secs(1),peer.read_exact(&mut frame)).await.unwrap().unwrap();
            let (kind,encrypted,_)=read_cmd_frame(&frame).unwrap();
            assert_eq!(kind,0x68008);
            assert_eq!(state.lock().decrypt(&encrypted).unwrap(),[8,code]);
        }
        stop.notify_one();
        let end = tokio::time::timeout(Duration::from_secs(1),writer).await.unwrap().unwrap();
        assert_eq!(end.to_string(), "channel=CTRL reason=stopped");
    }
    use tokio::net::TcpListener;
    fn cfg()->CarLifeConfig {CarLifeConfig{dialect:CarLifeDialect::default(),manufacturer:String::new(),model:String::new(),width:1280,height:720,fps:60,source_max_edge:None,source_budget:None,recover_missing_first_frame:false,cached_system_canvas:None,navigation_updates:false,microphone:None,vehicle_gps:None,theme:None,bt_address:"00:11:22:33:44:55".into(),bt_name:"HyperCar".into()}}

    #[test]
    fn vehicle_gps_requires_this_command_sessions_gps_subscription_and_encryption() {
        let mut session = Session::default();
        let mut config = cfg();
        assert!(session.receive(0x10031, &[], &config).unwrap().is_empty());
        config.vehicle_gps = Some(Arc::new(super::super::vehicle_gps::PendingLocation::default()));
        assert_eq!(session.receive(0x10031, &[], &config).unwrap(),
            vec![(0x18032, vec![8, 1, 18, 4, 8, 0, 16, 1])]);
        session.receive(0x10033, &[8, 1, 16, 1], &config).unwrap();
        assert!(!session.vehicle_gps_subscribed);
        session.receive(0x10033, &[8, 0, 16, 1], &config).unwrap();
        assert!(!session.vehicle_gps_ready());
        session.proof_ok = true;
        session.admitted = true;
        session.ready = true;
        session.started = true;
        assert!(session.vehicle_gps_ready());
        session.receive(0x10034, &[8, 0], &config).unwrap();
        assert!(!session.vehicle_gps_ready());
        assert!(!Session::default().vehicle_gps_ready());
    }

    #[tokio::test(start_paused = true)]
    async fn pause_at_canvas_deadline_prevents_reopen_and_next_port_dial() {
        let stop = Arc::new(DialStop::default());
        let (events, mut rx) = mpsc::unbounded_channel();
        let waiting = wait_for_canvas_reopen(&events, &stop);
        tokio::pin!(waiting);
        let reset = tokio::select! {
            biased;
            _ = &mut waiting => panic!("timer finished before cache reset"),
            event = rx.recv() => event.unwrap(),
        };
        let CarLifeEvent::SourceReset { cache_cleared: Some(done) } = reset else { panic!("missing reset"); };
        done.notify_one();
        tokio::select! { biased; _ = &mut waiting => panic!("timer skipped"), _ = tokio::task::yield_now() => {} }
        tokio::time::advance(Duration::from_secs(4)).await;
        // Both branches are ready for the same poll. Cancellation also survives into a new dial loop.
        stop.cancel();
        assert!(!waiting.await);
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let ports = [listener.local_addr().unwrap().port(); 7];
        let (_hub, mut output) = CarLifeHub::connect_to_ports(cfg(), "127.0.0.1".into(), ports,
            stop.clone(), None, |_| panic!("retired owner reopened")).unwrap();
        assert!(output.recv().await.is_none());
        assert!(tokio::time::timeout(Duration::from_millis(1), listener.accept()).await.is_err());
    }

    #[tokio::test]
    async fn receiver_gated_source_dials_after_display_while_initial_launch_is_pending() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let ports = [listener.local_addr().unwrap().port(); 7];
        for cancel in [false, true] {
            let stop = Arc::new(DialStop::after_receiver_display());
            let display = DisplayRequest::new(ReceiverDisplay { size: (1920, 960), ..Default::default() });
            let (_hub, mut output) = CarLifeHub::connect_to_ports(cfg(), "127.0.0.1".into(), ports,
                stop.clone(), Some(display.clone()), |_| {}).unwrap();
            let early = tokio::time::timeout(Duration::from_millis(25), listener.accept()).await;
            if early.is_ok() { stop.cancel(); }
            assert!(early.is_err(), "a historical canvas must not start a receiver-gated source");
            if cancel { stop.cancel(); }
            display.send_replace(ReceiverDisplay { confirmed: true, ..Default::default() });
            if cancel {
                assert!(output.recv().await.is_none());
                assert!(tokio::time::timeout(Duration::from_millis(25), listener.accept()).await.is_err());
            } else {
                assert!(tokio::time::timeout(Duration::from_secs(1), listener.accept()).await.is_ok(),
                    "an already-listening source must be usable before the launch callback");
                assert!(!stop.can_reopen_source());
                stop.initial_launch_finished();
                assert!(stop.can_reopen_source());
                stop.cancel();
                while output.recv().await.is_some() {}
                while let Ok(Ok(_)) = tokio::time::timeout(Duration::from_millis(25), listener.accept()).await {}
            }
        }
    }

    #[tokio::test(start_paused = true)]
    async fn carwith_listener_ready_on_two_second_boundary_opens_exactly_one_set() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        drop(listener);
        let (tx, mut delays) = mpsc::unbounded_channel();
        let mut gate = DialStop::after_receiver_display();
        gate.retry_probe = Some(tx);
        let stop = Arc::new(gate);
        let display = DisplayRequest::new(ReceiverDisplay { confirmed: true, ..Default::default() });
        let (_hub, mut events) = CarLifeHub::connect_to_ports(cfg(), "127.0.0.1".into(), [addr.port(); 7],
            stop.clone(), Some(display), |_| {}).unwrap();
        // Keep the paused clock runnable during TCP polls so Tokio cannot jump
        // straight to the three-second connect timeout.
        let ticker = tokio::spawn(async {
            let start = std::time::Instant::now();
            while start.elapsed() < Duration::from_secs(5) { tokio::task::yield_now().await; }
        });
        let (listener, _sockets) = tokio::time::timeout(Duration::from_secs(4), async {
            for index in 0..14 {
                let expected = Duration::from_millis(if index == 13 { 50 } else { 150 });
                assert_eq!(delays.recv().await, Some(expected));
                if index < 13 { tokio::time::advance(expected).await; }
            }
            let listener = TcpListener::bind(addr).await.unwrap();
            tokio::time::advance(Duration::from_millis(50)).await;
            let mut sockets = Vec::new();
            for _ in 0..7 { sockets.push(listener.accept().await.unwrap().0); }
            (listener, sockets)
        }).await.unwrap();
        ticker.abort();
        assert!(tokio::time::timeout(Duration::from_millis(300), listener.accept()).await.is_err());
        stop.cancel();
        while events.recv().await.is_some() {}
    }

    #[tokio::test(start_paused = true)]
    async fn receiver_gated_source_counts_refusals_only_after_the_initial_launch() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        drop(listener);
        let stop = Arc::new(DialStop::after_receiver_display());
        let display = DisplayRequest::new(ReceiverDisplay { confirmed: true, ..Default::default() });
        let (reopened, mut requests) = mpsc::unbounded_channel();
        let (_hub, mut output) = CarLifeHub::connect_to_ports(cfg(), "127.0.0.1".into(), [port; 7],
            stop.clone(), Some(display), move |startup| { let _ = reopened.send(startup); }).unwrap();

        assert!(tokio::time::timeout(Duration::from_secs(10), requests.recv()).await.is_err());
        stop.initial_launch_finished();
        assert!(tokio::time::timeout(Duration::from_secs(6), requests.recv()).await.is_err());
        assert_eq!(tokio::time::timeout(Duration::from_secs(8), requests.recv()).await.unwrap(), Some(true));
        stop.cancel();
        while output.recv().await.is_some() {}
    }

    #[tokio::test(start_paused = true)]
    async fn receiver_gated_source_recovers_once_when_only_cmd_is_listening() {
        let cmd = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let video = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let mut ports = [video.local_addr().unwrap().port(); 7];
        ports[0] = cmd.local_addr().unwrap().port();
        drop(video);
        let accept = tokio::spawn(async move { while cmd.accept().await.is_ok() {} });
        let stop = Arc::new(DialStop::after_receiver_display());
        let display = DisplayRequest::new(ReceiverDisplay { confirmed: true, ..Default::default() });
        let (reopens, mut reopened) = mpsc::unbounded_channel();
        let (_hub, mut output) = CarLifeHub::connect_to_ports(cfg(), "127.0.0.1".into(), ports,
            stop.clone(), Some(display), move |startup| { let _ = reopens.send(startup); }).unwrap();

        assert!(tokio::time::timeout(Duration::from_secs(12), reopened.recv()).await.is_err());
        stop.initial_launch_finished();
        assert_eq!(tokio::time::timeout(Duration::from_secs(12), reopened.recv()).await.unwrap(), Some(true));
        assert!(tokio::time::timeout(Duration::from_secs(12), reopened.recv()).await.is_err());
        stop.cancel();
        while output.recv().await.is_some() {}
        accept.abort();
    }

    #[test]
    fn deferred_source_recovery_runs_once_for_a_failed_round_and_skips_recovered_video() {
        use super::super::{DeferredSourceReopen, SourceReopen};
        for (video_ready, retired) in [(false, false), (true, false), (false, true)] {
            let stop = DialStop::after_receiver_display();
            let mut deferred = DeferredSourceReopen::default();
            deferred.observe_round(false, Some(SourceReopen::NativeCanvas));
            assert_eq!(deferred.take_ready(&stop, true), None);
            deferred.observe_round(video_ready, None);
            if retired { stop.cancel(); }
            stop.initial_launch_finished();
            assert_eq!(deferred.take_ready(&stop, true),
                (!video_ready && !retired).then_some(SourceReopen::NativeCanvas));
            assert_eq!(deferred.take_ready(&stop, true), None);
        }
    }

    #[test]
    fn system_manager_requires_a_new_refusal_after_eight_seconds() {
        use super::super::SourceReopen;
        let first = tokio::time::Instant::now();
        let stop = DialStop::after_receiver_display();
        let hint = stop.queue_reopen(SourceReopen::ListenerHint).unwrap();
        assert!(stop.submit_reopen(hint));
        assert!(!stop.system_listener_refused(hint));
        stop.finish_reopen(hint);
        assert!(!stop.begin_system_dial(Some(first), first + Duration::from_millis(7999)));
        assert!(stop.begin_system_dial(Some(first), first + Duration::from_secs(8)));
        // A successful boundary dial must never have an actionable ticket.
        assert!(stop.pending_reopen_ticket(true).is_none());
        stop.end_listener_refusal();
        assert!(!stop.begin_system_dial(None, first + Duration::from_secs(9)));
        let next = first + Duration::from_secs(10);
        assert!(!stop.begin_system_dial(Some(next), next + Duration::from_secs(7)));
        assert!(stop.begin_system_dial(Some(next), next + Duration::from_secs(8)));
        let ticket = stop.queue_reopen(SourceReopen::ListenerManager).unwrap();
        assert!(stop.submit_reopen(ticket));
        assert!(stop.system_listener_refused(ticket));
        // Another TCP connect in progress invalidates even a previously admitted intent.
        assert!(!stop.begin_system_dial(Some(next), next + Duration::from_secs(9)));
        assert!(!stop.system_listener_refused(ticket));
        assert!(stop.queue_reopen(SourceReopen::ListenerManager).is_none());
    }

    #[test]
    fn system_manager_deadline_survives_protocol_backoff_and_a_cold_first_launch() {
        use super::super::SourceReopen;
        let first = tokio::time::Instant::now();
        let stop = DialStop::after_receiver_display();
        // Protocol backoff can delay dial #2 beyond both the hint and manager deadlines.
        let retry = first + Duration::from_secs(15);
        assert!(stop.begin_system_dial(Some(first), retry));
        let cold = stop.queue_reopen(SourceReopen::ListenerManager).unwrap();
        assert!(stop.submit_reopen(cold));
        // Android has no recent video yet. Do not keep asking during the same outage.
        stop.finish_reopen(cold);
        assert!(!stop.begin_system_dial(Some(first), retry + Duration::from_secs(1)));
        stop.end_listener_refusal();
        let sync = watch::Sender::new(VideoSync::Ready);
        stop.track_reopen_video(Some(&sync));
        stop.retire_reopen_video();
        assert!(!stop.begin_system_dial(None, retry));
        assert!(stop.begin_system_dial(Some(retry), retry + Duration::from_secs(8)));
        let warm = stop.queue_reopen(SourceReopen::ListenerManager).unwrap();
        stop.finish_reopen(cold);
        assert!(stop.submit_reopen(warm));
        assert!(stop.system_listener_refused(warm));
    }

    #[test]
    fn system_manager_only_during_the_same_submitted_listener_refusal() {
        use super::super::SourceReopen;
        for reason in [SourceReopen::ListenerManager, SourceReopen::FirstFrame, SourceReopen::Handshake] {
            let stop = DialStop::after_receiver_display();
            let ticket = stop.queue_reopen(reason).unwrap();
            assert!(!stop.system_listener_refused(ticket));
            assert!(stop.submit_reopen(ticket));
            assert_eq!(stop.system_listener_refused(ticket), reason == SourceReopen::ListenerManager);
            assert!(!stop.system_listener_refused(ticket + 1));
            stop.end_listener_refusal();
            assert!(!stop.system_listener_refused(ticket));
            assert_eq!(stop.reopen_ticket_is_current(ticket), reason != SourceReopen::ListenerManager);
        }
        let stop = DialStop::after_receiver_display();
        let ticket = stop.queue_reopen(SourceReopen::ListenerManager).unwrap();
        stop.end_listener_refusal();
        assert!(!stop.submit_reopen(ticket));
        let next = stop.queue_reopen(SourceReopen::ListenerManager).unwrap();
        assert!(stop.submit_reopen(next));
        stop.finish_reopen(ticket);
        assert!(stop.system_listener_refused(next));
        stop.cancel();
        assert!(!stop.system_listener_refused(next));
    }

    #[test]
    fn configured_video_revokes_a_queued_source_reopen_ticket() {
        let stop = DialStop::after_receiver_display();
        let ticket = stop.queue_reopen(SourceReopen::Display).unwrap();
        let sync = watch::Sender::new(VideoSync::Waiting);
        stop.track_reopen_video(Some(&sync));
        assert!(stop.reopen_ticket_is_current(ticket));
        sync.send_replace(VideoSync::Ready);
        assert!(!stop.reopen_ticket_is_current(ticket));
        stop.retire_reopen_video();
        assert!(!stop.reopen_ticket_is_current(ticket));
        let next = stop.queue_reopen(SourceReopen::Display).unwrap();
        assert!(stop.reopen_ticket_is_current(next));
        stop.cancel();
        assert!(!stop.reopen_ticket_is_current(next));
    }

    #[tokio::test(start_paused = true)]
    async fn receiver_gated_source_refuses_again_after_an_unsubmitted_reopen_is_revoked() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        drop(listener);
        let stop = Arc::new(DialStop::after_receiver_display().with_android_reopen_ack());
        stop.initial_launch_finished();
        let display = DisplayRequest::new(ReceiverDisplay { confirmed: true, ..Default::default() });
        let (reopens, mut requests) = mpsc::unbounded_channel();
        let (_hub, mut output) = CarLifeHub::connect_to_ports(cfg(), "127.0.0.1".into(), [port; 7],
            stop.clone(), Some(display), move |startup| { let _ = reopens.send(startup); }).unwrap();
        assert_eq!(tokio::time::timeout(Duration::from_secs(12), requests.recv()).await.unwrap(), Some(true));
        let first = stop.pending_reopen_ticket(true).unwrap();
        let video = watch::Sender::new(VideoSync::Ready);
        stop.track_reopen_video(Some(&video));
        assert!(!stop.submit_reopen(first));
        stop.retire_reopen_video();

        assert_eq!(tokio::time::timeout(Duration::from_secs(12), requests.recv()).await.unwrap(), Some(true));
        let second = stop.pending_reopen_ticket(true).unwrap();
        assert_ne!(first, second);
        stop.finish_reopen(first);
        assert!(stop.submit_reopen(second));
        assert!(!stop.submit_reopen(second));
        stop.finish_reopen(second);
        assert!(tokio::time::timeout(Duration::from_secs(12), requests.recv()).await.is_err());
        stop.cancel();
        while output.recv().await.is_some() {}
    }

    #[test]
    fn configured_video_cancels_initial_entry_for_the_live_round() {
        let stop = DialStop::after_receiver_display();
        let sync = watch::Sender::new(VideoSync::Waiting);
        stop.track_reopen_video(Some(&sync));
        assert!(stop.needs_initial_entry());
        sync.send_replace(VideoSync::Ready);
        assert!(!stop.needs_initial_entry());
        stop.retire_reopen_video();
        assert!(stop.needs_initial_entry());
        stop.initial_launch_finished();
        assert!(!stop.needs_initial_entry());
    }

    #[tokio::test]
    async fn prewarm_hint_cannot_supply_touch_bounds_before_encoder_ack() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let ports = [listener.local_addr().unwrap().port(); 7];
        let stop = Arc::new(DialStop::default());
        let cached = DisplayRequest::new(ReceiverDisplay { size: (1920, 1080), ..Default::default() });
        let (hub, _events) = CarLifeHub::connect_to_ports(cfg(), "127.0.0.1".into(), ports,
            stop.clone(), Some(cached), |_| {}).unwrap();
        hub.inject_touch(TOUCH_DOWN, 40, 40);
        stop.cancel();
        let early_touch = hub.input_queue.lock().pop().unwrap().touch.unwrap();
        let QueuedTouch::Report(report, size) = early_touch else { panic!("missing touch report"); };
        assert!(TouchGesture::default().accept_report(&report, size).is_empty(),
            "prewarm dimensions cannot accept a touch before the phone acknowledges its canvas");
    }

    #[tokio::test]
    async fn carwith_abnormal_transport_end_stops_navigation_before_any_reconnect() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let ports = [listener.local_addr().unwrap().port(); 7];
        let stop = Arc::new(DialStop::default());
        let (_hub, mut events) = CarLifeHub::connect_to_ports(cfg(), "127.0.0.1".into(), ports,
            stop.clone(), None, |_| {}).unwrap();
        let test = async {
            let mut peers = Vec::new();
            for _ in ports { peers.push(listener.accept().await.unwrap().0); }
            assert!(matches!(events.recv().await, Some(CarLifeEvent::SourceReset { .. })));
            drop(listener);
            drop(peers.remove(3)); // TTS TCP EOF, with no source STOP on the wire.
            while let Some(event) = events.recv().await {
                if matches!(event, CarLifeEvent::NavigationAudioReset) { return true; }
            }
            false
        };
        let result = tokio::time::timeout(Duration::from_secs(2), test).await;
        stop.cancel();
        assert!(matches!(result, Ok(true)), "the dead CarWith round did not close navigation audio");
    }

    #[tokio::test]
    async fn independent_test_listeners_do_not_wait_for_another_port_group() {
        let mut sessions = Vec::new();
        for _ in 0..2 {
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let port = listener.local_addr().unwrap().port();
            let (hub, events) = CarLifeHub::connect_to_ports(cfg(), "127.0.0.1".into(), [port; 7],
                Arc::new(DialStop::default()), None, |_| {}).unwrap();
            let connection = tokio::time::timeout(Duration::from_secs(2), listener.accept()).await.unwrap().unwrap();
            sessions.push((hub, events, listener, connection));
        }
    }

    #[tokio::test]
    async fn same_address_dialer_waits_for_all_seven_previous_sockets() {
        // The entry command already reached Android. Both owners see the same listeners.
        let mut listeners = Vec::new();
        let mut ports = [0; 7];
        for port in &mut ports {
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            *port = listener.local_addr().unwrap().port();
            listeners.push(listener);
        }
        let old_stop = Arc::new(DialStop::default());
        let (_old, mut old_events) = CarLifeHub::connect_to_ports(cfg(), "127.0.0.1".into(), ports,
            old_stop.clone(), None, |_| {}).unwrap();
        let mut peers = Vec::new();
        for listener in &listeners { peers.push(listener.accept().await.unwrap().0); }
        assert!(matches!(old_events.recv().await, Some(CarLifeEvent::SourceReset { .. })));
        // An intermediate cancelled invitation must not let its successor bypass the old task.
        let skipped_stop = Arc::new(DialStop::default());
        let (_skipped, mut skipped_events) = CarLifeHub::connect_to_ports(cfg(), "127.0.0.1".into(), ports,
            skipped_stop.clone(), None, |_| {}).unwrap();
        skipped_stop.cancel();
        let (_new, _events) = CarLifeHub::connect_to_ports(cfg(), "127.0.0.1".into(), ports,
            Arc::new(DialStop::default()), None, |_| {}).unwrap();
        assert!(tokio::time::timeout(Duration::from_millis(80), listeners[0].accept()).await.is_err(),
            "new owner dialed while the previous seven sockets were live");
        old_stop.cancel();
        let _new_cmd = tokio::time::timeout(Duration::from_secs(2), listeners[0].accept()).await.unwrap().unwrap();
        assert!(skipped_events.recv().await.is_none());
        for peer in peers {
            // Nonblocking: require EOF already observable when the successor first connects.
            // CMD may still have a buffered protocol-version announcement before its FIN.
            let mut socket = peer.into_std().unwrap();
            std::io::Read::read_to_end(&mut socket, &mut Vec::new()).expect("old socket was still open");
        }
    }
    fn info()->Vec<u8> {let mut out=Vec::new(); for (field,text) in [(4,"Xiaomi"),(14,"test"),(20,"37")] {proto::string(&mut out,field,text);} out}
    fn prepared()->Session {
        let mut s=Session::default();
        s.receive(CMD_VERSION_MATCH_STATUS,&proto_authen_result_payload(true),&cfg()).unwrap();
        let actions=s.receive(CMD_MD_INFO,&info(),&cfg()).unwrap();
        assert_eq!(actions.iter().map(|a|a.0).collect::<Vec<_>>(),vec![CMD_HU_INFO,CMD_HU_AUTHEN_REQUEST]); s
    }
    fn proof(s:&Session)->Vec<u8> {
        let digest=format!("{:x}",md5::Md5::digest(format!("CARLIFEXiaomitest37{}",&s.challenge[4..]).as_bytes()));
        let mut out=Vec::new(); proto::string(&mut out,1,&digest); out
    }

    #[test] fn carwith_canvas_preserves_bmw_ratio_and_caps_both_axes() {
        assert_eq!(canvas_for_receiver(2560,744),(2560,744));
        assert_eq!(canvas_for_receiver(2732,794),(2560,744));
        assert_eq!(canvas_for_receiver(5120,2560),(2560,1280));
        assert_eq!(canvas_for_receiver(2000,4000),(1280,2560));
        assert_eq!(canvas_for_receiver(1920,720),(1920,720));
    }

    #[test]
    fn constrained_carwith_requests_a_smaller_source_before_video_start() {
        let mut c = cfg();
        c.source_max_edge = Some(1920);
        let mut s = prepared();
        s.proof_ok = true;
        s.declared_display = Some((2736, 800));
        s.receive(CMD_MD_FEATURE_CONFIG_REQUEST, &[], &c).unwrap();
        s.admitted = true;
        s.ready = true;
        let actions = s.receive(CMD_SCREEN_ON, &[], &c).unwrap();
        let init = &actions.iter().find(|a| a.0 == CMD_VIDEO_ENCODER_INIT).unwrap().1;
        assert_eq!((first_int(init, 1), first_int(init, 2), first_int(init, 3)),
            (Some(1920), Some(560), Some(30)));
        assert_eq!(s.init_canvas, Some((1920, 560)));
        assert_eq!(s.init_fps, Some(30));
        assert_eq!(c.source_fps(24), 24);
    }

    #[tokio::test]
    async fn carwith_native_canvas_uses_exact_init_and_falls_back_without_trial() {
        for (dialect, enabled, size, expected) in [
            (CarLifeDialect::CarWithEncrypted41, true, (2736, 800), (2736, 800)),
            (CarLifeDialect::CarWithEncrypted41, true, (2932, 800), (2932, 800)),
            (CarLifeDialect::CarWithEncrypted41, false, (2932, 800), (2560, 698)),
            (CarLifeDialect::SystemPlain32, true, (2880, 960), (2880, 960)),
            (CarLifeDialect::SystemPlain30, true, (2736, 800), (2560, 748)),
            (CarLifeDialect::CarWithEncrypted41, true, (2931, 800), (2560, 698)),
        ] {
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let stream = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let (mut phone, _) = listener.accept().await.unwrap();
            let state = microphone_test_session();
            let mut config = cfg();
            config.dialect = dialect;
            config.source_budget = Some(CarWithSourcePolicy::new(|size, fps| {
                Some((fit_video_canvas(size.0, size.1, 2560), fps))
            }));
            {
                let mut session = state.lock();
                session.started = false;
                session.dialect = dialect;
                session.plain_native_feature = dialect == CarLifeDialect::SystemPlain32;
                session.native_canvas = enabled.then(|| watch::Sender::new(NativeCanvas::Idle));
            }
            let requested = DisplayRequest::new(ReceiverDisplay { size, confirmed: true, ..Default::default() });
            let (_, mut sender) = stream.into_split();
            assert!(write_display_init(&mut sender, CMD_VIDEO_ENCODER_INIT, &requested, &config, &state).await.unwrap());
            let (kind, body) = late_display_frame(&mut phone).await.unwrap();
            assert_eq!(kind, CMD_VIDEO_ENCODER_INIT);
            let payload = state.lock().decrypt(&body).unwrap();
            assert_eq!(parse_encoder_info(&payload), expected);
        }
    }

    #[test]
    fn carlife_32_advertises_native_resolution_only_for_an_eligible_target() {
        for (size, retry_allowed, expected) in [((2736, 800), true, true), ((2932, 800), true, true),
            ((1920, 720), true, true), ((2736, 800), false, false), ((2931, 800), true, false), ((5000, 800), true, false)] {
            let mut config = cfg();
            config.dialect = CarLifeDialect::SystemPlain32;
            let mut session = Session::new(config.dialect);
            session.matched = true;
            session.info = Some(Default::default());
            session.declared_display = Some(size);
            session.native_canvas = retry_allowed.then(|| watch::Sender::new(NativeCanvas::Idle));
            let actions = session.receive(CMD_MD_FEATURE_CONFIG_REQUEST, &[], &config).unwrap();
            let features = &actions.iter().find(|(id, _)| *id == CMD_HU_FEATURE_CONFIG_RESPONSE).unwrap().1;
            assert_eq!(features.windows(b"DISABLE_RESOLUTION_OPTION".len()).any(|key| key == b"DISABLE_RESOLUTION_OPTION"),
                expected);
        }
    }

    #[test]
    fn native_canvas_compares_the_actual_video_to_the_size_requested_this_round() {
        let requested = (2932, 800);
        let exact = Some(requested);
        let smaller = Some((2736, 800));
        let legacy = Some((2560, 748));
        assert!(matches_native_canvas(requested, exact, exact));
        assert!(matches_native_canvas(requested, smaller, smaller));
        assert!(matches_native_canvas(requested, legacy, legacy));
        assert!(!matches_native_canvas(requested, exact, legacy));
        assert!(!matches_native_canvas(requested, None, None));
        let stale_larger = Some((3000, 800));
        assert!(!matches_native_canvas(requested, stale_larger, stale_larger));
    }

    #[tokio::test(start_paused = true)]
    async fn unconfirmed_native_canvas_expires_once_and_leaves_accepted_round_active() {
        let trial = watch::Sender::new(NativeCanvas::AwaitingVideo {
            epoch: 0, deadline: tokio::time::Instant::now() + Duration::from_secs(5),
        });
        native_canvas_deadline(Some(&trial)).await;
        assert!(*trial.borrow() == NativeCanvas::Rejected);
        let accepted = watch::Sender::new(NativeCanvas::Accepted);
        assert!(tokio::time::timeout(Duration::from_secs(6), native_canvas_deadline(Some(&accepted))).await.is_err());
        assert!(*accepted.borrow() == NativeCanvas::Accepted);
    }

    #[tokio::test(start_paused = true)]
    async fn native_canvas_deadline_follows_the_reconfigured_encoder() {
        let trial = watch::Sender::new(NativeCanvas::AwaitingVideo {
            epoch: 1, deadline: tokio::time::Instant::now() + Duration::from_secs(5),
        });
        let task = tokio::spawn({
            let trial = trial.clone();
            async move { native_canvas_deadline(Some(&trial)).await }
        });
        tokio::task::yield_now().await;
        tokio::time::advance(Duration::from_secs(4)).await;
        trial.send_replace(NativeCanvas::Accepted);
        trial.send_replace(NativeCanvas::AwaitingVideo {
            epoch: 2, deadline: tokio::time::Instant::now() + Duration::from_secs(5),
        });
        tokio::time::advance(Duration::from_secs(2)).await;
        assert!(!task.is_finished());
        assert!(trial.borrow().awaiting_video());
        tokio::time::advance(Duration::from_secs(3)).await;
        task.await.unwrap();
        assert!(*trial.borrow() == NativeCanvas::Rejected);
    }

    #[test]
    fn carwith_reconnect_rechecks_same_display_after_capability_failure() {
        let calls = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let n = calls.clone();
        let policy = CarWithSourcePolicy::new(move |size, fps| {
            match n.fetch_add(1, std::sync::atomic::Ordering::SeqCst) {
                0 => None,
                1 => Some(((1280, 720), 30)),
                _ => Some((size, fps)),
            }
        });
        let size = (1920, 1080);
        let current = policy.subscribe();
        for expected in [None, Some((1280, 720)), Some(size)] {
            policy.begin_session();
            assert!(current.borrow().is_none());
            for _ in 0..2 {
                let budget = policy.select(size, 60);
                assert_eq!(budget.map(|b| b.size), expected);
                policy.publish(budget);
            }
        }
        assert_eq!(calls.load(std::sync::atomic::Ordering::SeqCst), 3);
    }

    #[tokio::test]
    async fn carwith_init_uses_cached_and_fresh_viewport_budgets() {
        for (display_size, expected, cached) in [
            ((2736, 800), ((1920, 560), 60), true),
            ((1440, 420), ((1440, 420), 60), false),
        ] {
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let stream = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let (mut phone, _) = listener.accept().await.unwrap();
            let state = microphone_test_session();
            state.lock().started = false;
            let mut c = cfg();
            c.source_max_edge = Some(1280);
            c.source_budget = Some(CarWithSourcePolicy::new(|size, fps| match (size, fps) {
                ((2736, 800), 60) => Some(((1920, 560), 60)),
                ((1440, 420), 60) => Some(((1440, 420), 60)),
                _ => None,
            }));
            let mut budget = c.source_budget.as_ref().unwrap().subscribe();
            let initial = ReceiverDisplay { size: display_size, confirmed: !cached, ..Default::default() };
            let display = DisplayRequest::new(if cached { initial } else { ReceiverDisplay::default() });
            let (events, _rx) = mpsc::unbounded_channel();
            let task = tokio::spawn(run(stream, events, Arc::new(Mutex::new((0, 0))), display.clone(), c,
                state.clone(), Arc::default(), true));
            assert_eq!(late_display_frame(&mut phone).await.unwrap().0, CMD_HU_PROTOCOL_VERSION);
            if !cached { display.send_replace(initial); }
            phone.write_all(&build_cmd_frame(0x10026, &[])).await.unwrap();
            let (kind, body) = late_display_frame(&mut phone).await.unwrap();
            assert_eq!(kind, CMD_VIDEO_ENCODER_INIT);
            let fields = state.lock().decrypt(&body).unwrap();
            let ((w, h), fps) = expected;
            assert_eq!((first_int(&fields, 1), first_int(&fields, 2), first_int(&fields, 3)),
                (Some(u64::from(w)), Some(u64::from(h)), Some(u64::from(fps))));
            let selected = Some(CarWithSourceBudget { size: (w, h), fps, limited: cached });
            assert_eq!(*budget.borrow_and_update(), selected);
            if cached {
                let ack = state.lock().encrypt(&proto_encoder_info_payload(w, h, fps)).unwrap();
                phone.write_all(&build_cmd_frame(CMD_VIDEO_ENCODER_INIT_DONE, &ack)).await.unwrap();
                assert_eq!(late_display_frame(&mut phone).await.unwrap().0, CMD_VIDEO_ENCODER_START);
                display.send_modify(|d| d.update_carwith((0, 0), None, false, true));
                assert!(tokio::time::timeout(Duration::from_millis(50), budget.changed()).await.is_err());
                assert_eq!(*budget.borrow(), selected);
            }
            drop(phone);
            assert!(task.await.unwrap().is_err());
        }
    }

    #[tokio::test]
    async fn carwith_late_first_pairing_viewport_replaces_provisional_budget_and_reopens() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let stream = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut phone, _) = listener.accept().await.unwrap();
        let state = microphone_test_session();
        state.lock().started = false;
        let mut c = cfg();
        c.source_max_edge = Some(1280);
        c.source_budget = Some(CarWithSourcePolicy::new(|size, _| {
            assert_eq!(size, (2736, 800));
            Some(((1920, 560), 30))
        }));
        let budget = c.source_budget.as_ref().unwrap().subscribe();
        let display = DisplayRequest::new(ReceiverDisplay::default());
        let size = Arc::new(Mutex::new((0, 0)));
        let (events, _rx) = mpsc::unbounded_channel();
        let task = tokio::spawn(run(stream, events, size.clone(), display.clone(), c, state.clone(), Arc::default(), true));
        assert_eq!(late_display_frame(&mut phone).await.unwrap().0, CMD_HU_PROTOCOL_VERSION);
        phone.write_all(&build_cmd_frame(0x10026, &[])).await.unwrap();
        let (kind, body) = late_display_frame(&mut phone).await.unwrap();
        assert_eq!(kind, CMD_VIDEO_ENCODER_INIT);
        let fields = state.lock().decrypt(&body).unwrap();
        assert_eq!((first_int(&fields, 1), first_int(&fields, 2), first_int(&fields, 3)), (Some(1280), Some(720), Some(30)));
        assert_eq!(*budget.borrow(), None);
        let ack = state.lock().encrypt(&proto_encoder_info_payload(1280, 720, 30)).unwrap();
        phone.write_all(&build_cmd_frame(CMD_VIDEO_ENCODER_INIT_DONE, &ack)).await.unwrap();
        assert_eq!(late_display_frame(&mut phone).await.unwrap().0, CMD_VIDEO_ENCODER_START);

        display.send_replace(ReceiverDisplay { size: (2736, 800), confirmed: true, ..Default::default() });
        tokio::time::timeout(Duration::from_secs(1), task).await.unwrap().unwrap().unwrap();
        assert_eq!(*budget.borrow(), Some(CarWithSourceBudget { size: (1920, 560), fps: 30, limited: true }));
        assert_eq!(*size.lock(), (0, 0));
    }

    #[test]
    fn carwith_missing_live_dimensions_keeps_cached_canvas_and_unreplaced_fps() {
        let mut display = ReceiverDisplay {
            size: (2736, 800), max_fps: Some(48), ..Default::default()
        };
        display.update_carwith((0, 0), None, false, true);
        assert_eq!((display.size, display.max_fps, display.confirmed), ((2736, 800), Some(48), true));
        display.update_carwith((0, 0), Some(24), false, true);
        assert_eq!((display.size, display.max_fps), ((2736, 800), Some(24)));
        display.update_carwith((1920, 1080), None, false, true);
        assert_eq!((display.size, display.max_fps), ((1920, 1080), None));
    }

    #[tokio::test]
    async fn runtime_outback_lifts_the_provisional_budget_without_replacing_the_source_canvas() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let stream = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut phone, _) = listener.accept().await.unwrap();
        let state = microphone_test_session();
        state.lock().started = false;
        let mut config = cfg();
        config.width = 1920;
        config.height = 1080;
        config.source_max_edge = Some(1280);
        config.source_budget = Some(CarWithSourcePolicy::new(|_, _| panic!("Outback must bypass the phone budget")));
        let budget = config.source_budget.as_ref().unwrap().subscribe();
        let display = DisplayRequest::new(ReceiverDisplay::default());
        let size = Arc::new(Mutex::new((0, 0)));
        let (events, _rx) = mpsc::unbounded_channel();
        let task = tokio::spawn(run(stream, events, size.clone(), display.clone(), config, state.clone(),
            Arc::default(), true));
        assert_eq!(late_display_frame(&mut phone).await.unwrap().0, CMD_HU_PROTOCOL_VERSION);
        phone.write_all(&build_cmd_frame(0x10026, &[])).await.unwrap();
        let (kind, body) = late_display_frame(&mut phone).await.unwrap();
        assert_eq!(kind, CMD_VIDEO_ENCODER_INIT);
        let fields = state.lock().decrypt(&body).unwrap();
        assert_eq!((first_int(&fields, 1), first_int(&fields, 2), first_int(&fields, 3)),
            (Some(1280), Some(720), Some(30)));
        assert_eq!(*budget.borrow(), None);
        let ack = state.lock().encrypt(&proto_encoder_info_payload(1280, 720, 30)).unwrap();
        phone.write_all(&build_cmd_frame(CMD_VIDEO_ENCODER_INIT_DONE, &ack)).await.unwrap();
        assert_eq!(late_display_frame(&mut phone).await.unwrap().0, CMD_VIDEO_ENCODER_START);

        display.send_replace(ReceiverDisplay {
            size: (1080, 1172), confirmed: true, preserve_source_canvas: true, ..Default::default()
        });
        assert!(tokio::time::timeout(Duration::from_millis(50), late_display_frame(&mut phone)).await.is_err());
        assert_eq!(*size.lock(), (1280, 720));
        assert_eq!(display.borrow().size, (1080, 1172));
        assert_eq!(*budget.borrow(), Some(CarWithSourceBudget { size: (1280, 720), fps: 60, limited: false }));
        drop(phone);
        assert!(task.await.unwrap().is_err());
    }

    #[tokio::test]
    async fn late_rate_only_keeps_carwith_source_and_touch_canvas() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let stream = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut phone, _) = listener.accept().await.unwrap();
        let state = microphone_test_session();
        state.lock().started = false;
        let canvas = (2400, 1080);
        let size = Arc::new(Mutex::new((0, 0)));
        let display = DisplayRequest::new(ReceiverDisplay { size: canvas, ..Default::default() });
        let reset = Arc::new(ResetRequests::default());
        let (events, _rx) = mpsc::unbounded_channel();
        let task = tokio::spawn(run(stream, events, size.clone(), display.clone(), cfg(), state.clone(), reset.clone(), true));
        assert_eq!(late_display_frame(&mut phone).await.unwrap().0, CMD_HU_PROTOCOL_VERSION);
        phone.write_all(&build_cmd_frame(0x10026, &[])).await.unwrap();
        let (kind, body) = late_display_frame(&mut phone).await.unwrap();
        assert_eq!(kind, CMD_VIDEO_ENCODER_INIT);
        let fields = state.lock().decrypt(&body).unwrap();
        assert_eq!(first_int(&fields, 3), Some(60));
        let ack = state.lock().encrypt(&proto_encoder_info_payload(canvas.0, canvas.1, 60)).unwrap();
        phone.write_all(&build_cmd_frame(CMD_VIDEO_ENCODER_INIT_DONE, &ack)).await.unwrap();
        assert_eq!(late_display_frame(&mut phone).await.unwrap().0, CMD_VIDEO_ENCODER_START);

        display.send_replace(ReceiverDisplay { size: canvas, max_fps: Some(30), confirmed: true , preserve_source_canvas: false});
        let message = tokio::time::timeout(Duration::from_millis(50), late_display_frame(&mut phone)).await;
        assert!(message.is_err(), "a rate-only update sent a new INIT or closed the live CMD socket: {message:?}");
        assert_eq!(*size.lock(), canvas);
        reset.notify_one();
        let reset_command = tokio::time::timeout(Duration::from_secs(1), late_display_frame(&mut phone)).await.unwrap().unwrap();
        assert_eq!(reset_command, (0x1800b, vec![]));
        drop(phone);
        assert!(task.await.unwrap().is_err());
    }

    async fn late_display_frame(phone: &mut TcpStream) -> std::io::Result<(u32, Vec<u8>)> {
        let mut header = [0; 8];
        phone.read_exact(&mut header).await?;
        let mut body = vec![0; u16::from_be_bytes([header[0], header[1]]) as usize];
        phone.read_exact(&mut body).await?;
        Ok((u32::from_be_bytes(header[4..8].try_into().unwrap()), body))
    }

    #[tokio::test(start_paused = true)]
    async fn late_lower_rate_keeps_a_live_source_connected() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let stream = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut phone, _) = listener.accept().await.unwrap();
        let state = microphone_test_session();
        let canvas = (1920, 720);
        let sync = watch::Sender::new(VideoSync::Ready);
        let size = Arc::new(Mutex::new((0, 0)));
        {
            let mut session = state.lock();
            session.started = false;
            session.video_sync_received = Some(sync);
        }
        let display = DisplayRequest::new(ReceiverDisplay { size: canvas, ..Default::default() });
        let (events, _rx) = mpsc::unbounded_channel();
        let mut task = tokio::spawn(run(stream, events, size.clone(), display.clone(), cfg(), state.clone(), Arc::default(), true));
        assert_eq!(late_display_frame(&mut phone).await.unwrap().0, CMD_HU_PROTOCOL_VERSION);
        phone.write_all(&build_cmd_frame(0x10026, &[])).await.unwrap();
        assert_eq!(late_display_frame(&mut phone).await.unwrap().0, CMD_VIDEO_ENCODER_INIT);
        let ack = state.lock().encrypt(&proto_encoder_info_payload(canvas.0, canvas.1, 60)).unwrap();
        phone.write_all(&build_cmd_frame(CMD_VIDEO_ENCODER_INIT_DONE, &ack)).await.unwrap();
        assert_eq!(late_display_frame(&mut phone).await.unwrap().0, CMD_VIDEO_ENCODER_START);

        display.send_replace(ReceiverDisplay { size: canvas, max_fps: Some(30), confirmed: true , preserve_source_canvas: false});
        assert!(tokio::time::timeout(Duration::from_secs(9), &mut task).await.is_err());
        assert_eq!(*size.lock(), canvas);
        task.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn late_lower_rate_waits_for_source_sync_after_a_keyframe_request() {
        for (receives_sync, startup_watchdog) in [(false, false), (true, false), (false, true)] {
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let stream = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let (mut phone, _) = listener.accept().await.unwrap();
            let state = microphone_test_session();
            let canvas = (1920, 720);
            let sync = watch::Sender::new(VideoSync::Waiting);
            let display = DisplayRequest::new(ReceiverDisplay { size: canvas, ..Default::default() });
            {
                let mut session = state.lock();
                session.started = false;
                session.video_sync_received = Some(sync.clone());
            }
            let size = Arc::new(Mutex::new((0, 0)));
            let (events, _rx) = mpsc::unbounded_channel();
            let mut config = cfg();
            config.recover_missing_first_frame = startup_watchdog;
            let mut task = tokio::spawn(run(stream, events, size.clone(), display.clone(), config, state.clone(), Arc::default(), true));
            assert_eq!(late_display_frame(&mut phone).await.unwrap().0, CMD_HU_PROTOCOL_VERSION);
            phone.write_all(&build_cmd_frame(0x10026, &[])).await.unwrap();
            assert_eq!(late_display_frame(&mut phone).await.unwrap().0, CMD_VIDEO_ENCODER_INIT);
            let ack = state.lock().encrypt(&proto_encoder_info_payload(canvas.0, canvas.1, 60)).unwrap();
            phone.write_all(&build_cmd_frame(CMD_VIDEO_ENCODER_INIT_DONE, &ack)).await.unwrap();
            assert_eq!(late_display_frame(&mut phone).await.unwrap().0, CMD_VIDEO_ENCODER_START);

            // Prevent Tokio from auto-advancing while the RESET is in flight on TCP.
            let (release_clock, hold_clock) = std::sync::mpsc::channel();
            let clock = tokio::task::spawn_blocking(move || hold_clock.recv_timeout(Duration::from_secs(2)));
            display.send_replace(ReceiverDisplay { size: canvas, max_fps: Some(30), confirmed: true , preserve_source_canvas: false});
            if !startup_watchdog { assert_eq!(late_display_frame(&mut phone).await.unwrap(), (0x1800b, vec![])); }
            tokio::time::advance(Duration::from_secs(7)).await;
            assert!(!task.is_finished());
            if receives_sync { sync.send_replace(VideoSync::Ready); }
            release_clock.send(()).unwrap();
            clock.await.unwrap().unwrap();
            let result = tokio::time::timeout(Duration::from_secs(2), &mut task).await;
            if receives_sync || startup_watchdog {
                assert!(result.is_err(), "the late rate handler must leave the CMD stream open");
                assert_eq!(*size.lock(), canvas);
                drop(phone);
                assert!(task.await.unwrap().is_err());
            } else {
                result.expect("the late cap and missing configured video need one new INIT").unwrap().unwrap();
                assert_eq!(*size.lock(), (0, 0));
            }
        }
    }

    #[tokio::test]
    async fn late_confirmation_recovers_stale_cached_carwith_init() {
        for (cached, actual, confirmed, reopen) in [
            (((1920, 720), 30), ((1920, 720), 30), ((1920, 720), None), false),
            (((1920, 720), 30), ((1920, 720), 30), ((1920, 720), Some(60)), false),
            (((1280, 720), 60), ((1280, 720), 60), ((1920, 720), Some(60)), true),
            (((1280, 720), 60), ((1920, 720), 60), ((1920, 720), Some(60)), false),
            (((1920, 720), 30), ((1920, 720), 60), ((1920, 720), Some(60)), false),
        ] {
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let stream = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let (mut phone, _) = listener.accept().await.unwrap();
            let state = microphone_test_session();
            state.lock().started = false;
            let size = Arc::new(Mutex::new((0, 0)));
            let display = DisplayRequest::new(ReceiverDisplay { size: cached.0, max_fps: Some(cached.1), confirmed: false , preserve_source_canvas: false});
            let (events, _rx) = mpsc::unbounded_channel();
            let mut task = tokio::spawn(run(stream, events, size.clone(), display.clone(), cfg(), state.clone(), Arc::default(), true));
            assert_eq!(late_display_frame(&mut phone).await.unwrap().0, CMD_HU_PROTOCOL_VERSION);
            phone.write_all(&build_cmd_frame(0x10026, &[])).await.unwrap();
            let (kind, body) = late_display_frame(&mut phone).await.unwrap();
            assert_eq!(kind, CMD_VIDEO_ENCODER_INIT);
            let fields = state.lock().decrypt(&body).unwrap();
            assert_eq!(first_int(&fields, 3), Some(u64::from(cached.1)));
            let ack = state.lock().encrypt(&proto_encoder_info_payload(actual.0.0, actual.0.1, actual.1)).unwrap();
            phone.write_all(&build_cmd_frame(CMD_VIDEO_ENCODER_INIT_DONE, &ack)).await.unwrap();
            assert_eq!(late_display_frame(&mut phone).await.unwrap().0, CMD_VIDEO_ENCODER_START);

            display.send_replace(ReceiverDisplay { size: confirmed.0, max_fps: confirmed.1, confirmed: true, preserve_source_canvas: false });
            let result = tokio::time::timeout(Duration::from_millis(100), &mut task).await;
            if reopen {
                result.expect("late confirmation must repair a stale source INIT").unwrap().unwrap();
                assert_eq!(*size.lock(), (0, 0));
            } else {
                assert!(result.is_err(), "the active source already fits the live display");
                assert_eq!(*size.lock(), actual.0);
                drop(phone);
                assert!(task.await.unwrap().is_err());
            }
        }
    }

    #[tokio::test]
    async fn late_rate_change_does_not_reselect_the_hardware_canvas() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let stream = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut phone, _) = listener.accept().await.unwrap();
        let state = microphone_test_session();
        state.lock().started = false;
        let canvas = (1920, 1080);
        let mut config = cfg();
        config.source_budget = Some(CarWithSourcePolicy::new(move |size, fps| {
            assert_eq!(size, canvas);
            Some((if fps <= 30 { size } else { (1280, 720) }, fps))
        }));
        let budget = config.source_budget.as_ref().unwrap().subscribe();
        let display = DisplayRequest::new(ReceiverDisplay { size: canvas, max_fps: Some(30), ..Default::default() });
        let size = Arc::new(Mutex::new((0, 0)));
        let (events, _rx) = mpsc::unbounded_channel();
        let task = tokio::spawn(run(stream, events, size.clone(), display.clone(), config, state.clone(),
            Arc::default(), true));
        assert_eq!(late_display_frame(&mut phone).await.unwrap().0, CMD_HU_PROTOCOL_VERSION);
        phone.write_all(&build_cmd_frame(0x10026, &[])).await.unwrap();
        let (kind, body) = late_display_frame(&mut phone).await.unwrap();
        assert_eq!(kind, CMD_VIDEO_ENCODER_INIT);
        let expected = proto_encoder_info_payload(canvas.0, canvas.1, 30);
        assert_eq!(state.lock().decrypt(&body).unwrap(), expected);
        phone.write_all(&build_cmd_frame(CMD_VIDEO_ENCODER_INIT_DONE, &body)).await.unwrap();
        assert_eq!(late_display_frame(&mut phone).await.unwrap().0, CMD_VIDEO_ENCODER_START);

        for max_fps in [None, Some(60)] {
            display.send_replace(ReceiverDisplay { size: canvas, max_fps, confirmed: true, ..Default::default() });
            assert!(tokio::time::timeout(Duration::from_millis(50), late_display_frame(&mut phone)).await.is_err());
            assert_eq!(*size.lock(), canvas);
            assert_eq!(*budget.borrow(), Some(CarWithSourceBudget { size: canvas, fps: 30, limited: false }));
        }
        drop(phone);
        assert!(task.await.unwrap().is_err());
    }

    #[tokio::test]
    async fn late_uncached_same_aspect_display_requests_once_and_uses_the_returned_canvas() {
        async fn frame(phone: &mut TcpStream) -> (u32, Vec<u8>) {
            late_display_frame(phone).await.unwrap()
        }
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let stream = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut phone, _) = listener.accept().await.unwrap();
        let state = microphone_test_session();
        state.lock().started = false;
        let size = Arc::new(Mutex::new((0, 0)));
        // The live dimensions differ from the uncached 16:9 fallback and its ACK.
        let display = DisplayRequest::new(ReceiverDisplay::default());
        let (events, _rx) = mpsc::unbounded_channel();
        let task = tokio::spawn(run(stream, events, size.clone(), display.clone(), cfg(), state.clone(), Arc::default(), true));
        assert_eq!(frame(&mut phone).await.0, CMD_HU_PROTOCOL_VERSION);
        phone.write_all(&build_cmd_frame(0x10026, &[])).await.unwrap();
        assert_eq!(frame(&mut phone).await.0, CMD_VIDEO_ENCODER_INIT);
        let reply = |w,h| build_cmd_frame(CMD_VIDEO_ENCODER_INIT_DONE,
            &state.lock().encrypt(&proto_encoder_info_payload(w,h,60)).unwrap());
        phone.write_all(&reply(1024,576)).await.unwrap();
        assert_eq!(frame(&mut phone).await.0, CMD_VIDEO_ENCODER_START);
        display.send_modify(|d| d.size = (2880,1620));
        assert!(tokio::time::timeout(Duration::from_millis(30),frame(&mut phone)).await.is_err());
        assert_eq!(*size.lock(), (1024, 576));
        display.send_modify(|d| d.confirmed = true);
        tokio::time::timeout(Duration::from_secs(1),task).await.expect("late display did not restart source").unwrap().unwrap();
        assert_eq!(*size.lock(), (0, 0));
        drop(phone);
        let stream = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut phone, _) = listener.accept().await.unwrap();
        let state = microphone_test_session();
        state.lock().started = false;
        let (events, mut rx) = mpsc::unbounded_channel();
        let task = tokio::spawn(run(stream, events, size.clone(), display.clone(), cfg(), state.clone(), Arc::default(), false));
        assert_eq!(frame(&mut phone).await.0, CMD_HU_PROTOCOL_VERSION);
        phone.write_all(&build_cmd_frame(0x10026, &[])).await.unwrap();
        let (kind, bytes) = frame(&mut phone).await;
        assert_eq!(kind, CMD_VIDEO_ENCODER_INIT);
        let fields = state.lock().decrypt(&bytes).unwrap();
        assert_eq!((first_int(&fields,1), first_int(&fields,2), first_int(&fields,3)), (Some(2560),Some(1440),Some(60)));
        assert_eq!(*size.lock(),(0,0), "the fallback touch canvas survived the renegotiation gap");
        let actual = state.lock().encrypt(&proto_encoder_info_payload(2400,1350,60)).unwrap();
        phone.write_all(&build_cmd_frame(CMD_VIDEO_ENCODER_INIT_DONE, &actual)).await.unwrap();
        assert_eq!(frame(&mut phone).await.0, CMD_VIDEO_ENCODER_START);
        assert_eq!(*size.lock(),(2400,1350));
        let events: Vec<_> = std::iter::from_fn(||rx.try_recv().ok()).collect();
        assert!(events.iter().any(|e|matches!(e,CarLifeEvent::EncoderResolution{width:2400,height:1350})));
        assert!(events.iter().any(|e|matches!(e,CarLifeEvent::EncoderFrameRate(60))));
        display.send_replace(ReceiverDisplay { size:(1920,1080), max_fps:Some(12), confirmed:true , preserve_source_canvas: false});
        // The same attempt has already consumed its local reopen. A later AirPlay engine
        // can pace the source in hardware without closing these live seven sockets.
        assert!(tokio::time::timeout(Duration::from_millis(50),frame(&mut phone)).await.is_err());
        drop(phone);
        assert!(task.await.unwrap().is_err());
    }

    #[tokio::test]
    async fn outback_keeps_the_acknowledged_source_canvas_after_late_display() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let stream = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut phone, _) = listener.accept().await.unwrap();
        let state = microphone_test_session();
        state.lock().started = false;
        let size = Arc::new(Mutex::new((0, 0)));
        let display = DisplayRequest::new(ReceiverDisplay::default());
        let (events, _rx) = mpsc::unbounded_channel();
        let task = tokio::spawn(run(stream, events, size.clone(), display.clone(), cfg(), state.clone(), Arc::default(), true));
        assert_eq!(late_display_frame(&mut phone).await.unwrap().0, CMD_HU_PROTOCOL_VERSION);
        phone.write_all(&build_cmd_frame(0x10026, &[])).await.unwrap();
        assert_eq!(late_display_frame(&mut phone).await.unwrap().0, CMD_VIDEO_ENCODER_INIT);
        let actual = state.lock().encrypt(&proto_encoder_info_payload(1280,720,60)).unwrap();
        phone.write_all(&build_cmd_frame(CMD_VIDEO_ENCODER_INIT_DONE, &actual)).await.unwrap();
        assert_eq!(late_display_frame(&mut phone).await.unwrap().0, CMD_VIDEO_ENCODER_START);
        display.send_replace(ReceiverDisplay {
            size: (1080, 1172), max_fps: Some(30), confirmed: true, preserve_source_canvas: true,
        });
        assert!(tokio::time::timeout(Duration::from_millis(50), late_display_frame(&mut phone)).await.is_err());
        assert_eq!(*size.lock(), (1280, 720));
        drop(phone);
        assert!(task.await.unwrap().is_err());
    }

    #[test] fn carwith_touch_uses_separate_message_ids_and_actual_source_bounds() {
        let mut gesture=TouchGesture::default();
        assert!(gesture.accept(TOUCH_MOVE,100,100,(1280,372)).is_none());
        assert!(gesture.accept(TOUCH_UP,100,100,(1280,372)).is_none());
        let down=gesture.accept(TOUCH_DOWN,640,186,(1280,372)).unwrap();
        let (kind,body,_)=read_cmd_frame(&down).unwrap();
        assert_eq!(kind,0x68002); assert_eq!(first_int(&body,1),Some(640));assert_eq!(first_int(&body,2),Some(186));
        let moved=gesture.accept(TOUCH_MOVE,u32::MAX,u32::MAX,(1280,372)).unwrap();
        let (kind,body,_)=read_cmd_frame(&moved).unwrap();
        assert_eq!(kind,0x68004); assert_eq!(first_int(&body,1),Some(1279));assert_eq!(first_int(&body,2),Some(371));
        let released=gesture.accept(TOUCH_UP,0,0,(1280,372)).unwrap();
        let (kind,body,_)=read_cmd_frame(&released).unwrap();
        assert_eq!(kind,0x68003);assert_eq!(first_int(&body,1),Some(1279));assert_eq!(first_int(&body,2),Some(371));
        assert!(gesture.accept(TOUCH_UP,0,0,(1280,372)).is_none());
    }

    #[test]
    fn carwith_touch_sends_both_pointer_positions_and_rebases_the_remaining_finger() {
        fn event(action: u32, points: &[(u32, u32, u32)]) -> crate::airplay::TouchInput {
            let pointers = points.iter().map(|&(id, x, y)| crate::airplay::TouchPoint { id, x, y }).collect();
            crate::airplay::TouchInput { action, x: 0, y: 0, pointers, mapped_size: None, grant: None }
        }
        fn composite(frame: &[u8]) -> (u64, u64, u64, Option<u64>, Option<u64>) {
            let (kind, body, _) = read_cmd_frame(frame).unwrap();
            assert_eq!(kind, 0x68001);
            (first_int(&body, 1).unwrap(), first_int(&body, 2).unwrap(), first_int(&body, 3).unwrap(),
                first_int(&body, 4), first_int(&body, 5))
        }

        let mut gesture = TouchGesture::default();
        let size = (300, 200);
        let down = gesture.accept_report(&event(0, &[(5, 40, 60)]), size);
        assert_eq!(read_cmd_frame(&down[0]).unwrap().0, 0x68002);
        let second = gesture.accept_report(&event(261, &[(5, 40, 60), (9, 80, 120)]), size);
        assert_eq!(composite(&second[0]), (261, 40, 60, Some(80), Some(120)));
        let moved = gesture.accept_report(&event(2, &[(5, 35, 55), (9, 310, 125)]), size);
        assert_eq!(composite(&moved[0]), (2, 35, 55, Some(299), Some(125)));
        let primary_up = gesture.accept_report(&event(6, &[(5, 35, 55), (9, 95, 125)]), size);
        assert_eq!(primary_up.iter().map(|frame| composite(frame)).collect::<Vec<_>>(), vec![
            (6, 35, 55, Some(95), Some(125)), (1, 95, 125, None, None), (0, 95, 125, None, None),
        ]);
        let moved = gesture.accept_report(&event(2, &[(9, 100, 125)]), size);
        assert_eq!(composite(&moved[0]), (2, 100, 125, None, None));
        let cancelled = gesture.release();
        assert_eq!(composite(&cancelled[0]), (3, 100, 125, None, None));
        assert!(gesture.release().is_empty());
    }

    #[test]
    fn carwith_touch_single_finger_cancel_cannot_send_a_legacy_up() {
        use crate::airplay::{TouchInput, TouchPoint};
        let point = TouchPoint { id: 8, x: 40, y: 60 };
        let report = |action| TouchInput { action, x: point.x, y: point.y, pointers: vec![point], mapped_size: None, grant: None };
        let mut gesture = TouchGesture::default();
        let size = (300, 200);

        gesture.accept_report(&report(TOUCH_DOWN), size);
        let ended = gesture.accept_report(&report(TOUCH_CANCEL), size);
        assert_eq!(ended.len(), 1);
        let (kind, body, _) = read_cmd_frame(&ended[0]).unwrap();
        assert_eq!(kind, 0x68001);
        assert_eq!(first_int(&body, 1), Some(u64::from(TOUCH_CANCEL)));
        assert_eq!(first_int(&body, 2), Some(40));
        assert_eq!(first_int(&body, 3), Some(60));
        assert!(gesture.accept_report(&report(TOUCH_UP), size).is_empty());

        gesture.accept_report(&report(TOUCH_DOWN), size);
        let up = gesture.accept_report(&report(TOUCH_UP), size);
        assert_eq!(read_cmd_frame(&up[0]).unwrap().0, 0x68003);
    }

    #[test]
    fn carwith_touch_release_lifts_the_secondary_before_cancelling_the_primary() {
        use crate::airplay::{TouchInput, TouchPoint};
        let primary = TouchPoint { id: 2, x: 15, y: 20 };
        let second = TouchPoint { id: 7, x: 200, y: 110 };
        let mut gesture = TouchGesture::default();
        let size = (300, 200);
        gesture.accept_report(&TouchInput { action: 0, x: 15, y: 20, pointers: vec![primary], mapped_size: None, grant: None }, size);
        gesture.accept_report(&TouchInput { action: 261, x: 200, y: 110, pointers: vec![primary, second], mapped_size: None, grant: None }, size);
        let ended = gesture.release();
        assert_eq!(ended.len(), 2);
        let (kind, pointer_up, _) = read_cmd_frame(&ended[0]).unwrap();
        assert_eq!(kind, 0x68001);
        assert_eq!(first_int(&pointer_up, 1), Some(262));
        assert_eq!(first_int(&pointer_up, 4), Some(200));
        let (kind, cancel, _) = read_cmd_frame(&ended[1]).unwrap();
        assert_eq!(kind, 0x68001);
        assert_eq!(first_int(&cancel, 1), Some(3));
        assert!(gesture.release().is_empty());
    }

    #[test]
    fn carwith_touch_legacy_down_closes_a_previous_compound_gesture() {
        use crate::airplay::{TouchInput, TouchPoint};
        let first = TouchPoint { id: 1, x: 30, y: 50 };
        let second = TouchPoint { id: 4, x: 150, y: 80 };
        let size = (300, 200);
        let mut gesture = TouchGesture::default();
        gesture.accept_report(&TouchInput {
            action: TOUCH_DOWN, x: first.x, y: first.y, pointers: vec![first], mapped_size: None, grant: None,
        }, size);
        gesture.accept_report(&TouchInput {
            action: TOUCH_POINTER_DOWN | TOUCH_SECOND_INDEX, x: second.x, y: second.y,
            pointers: vec![first, second], mapped_size: None, grant: None,
        }, size);
        let next = gesture.accept_report(&TouchInput {
            action: TOUCH_DOWN, x: 190, y: 45, pointers: vec![], mapped_size: None, grant: None,
        }, size);
        let frames: Vec<_> = next.iter().map(|f| read_cmd_frame(f).unwrap()).collect();
        assert_eq!(frames.iter().map(|f| f.0).collect::<Vec<_>>(), [0x68001, 0x68001, 0x68002]);
        assert_eq!(first_int(&frames[0].1, 1), Some(u64::from(TOUCH_POINTER_UP | TOUCH_SECOND_INDEX)));
        assert_eq!(first_int(&frames[1].1, 1), Some(u64::from(TOUCH_CANCEL)));
        assert_eq!(first_int(&frames[2].1, 1), Some(190));
        assert_eq!(first_int(&frames[2].1, 2), Some(45));
    }

    #[test] fn channel_admission_never_skips_proof_features_or_encryption() {
        let mut s=prepared();
        assert_eq!(s.receive(CMD_MD_AUTHEN_RESULT,&proto_authen_result_payload(true),&cfg()).unwrap().len(),1);
        assert!(s.receive(CMD_MD_FEATURE_CONFIG_REQUEST,&[],&cfg()).unwrap().is_empty());
        assert!(!s.init_sent);
        let actions=s.receive(CMD_MD_AUTHEN_RESPONSE,&proof(&s),&cfg()).unwrap();
        assert_eq!(actions.iter().map(|a|a.0).collect::<Vec<_>>(),vec![CMD_HU_AUTHEN_RESULT,CMD_HU_FEATURE_CONFIG_RESPONSE]);
        assert_eq!(actions[1].1, b"\x08\x02\x12\x16\x0a\x12CONTENT_ENCRYPTION\x10\x01\x12\x0d\x0a\x09VOICE_MIC\x10\x01");
        assert!(!s.init_sent);
        assert!(s.receive(CMD_MD_ENCRYPT_READY,&[],&cfg()).is_err());
    }

    #[test]
    fn receiver_canvas_is_advertised_and_latest_declaration_wins_at_init() {
        let c = cfg();
        let mut s = prepared();
        s.proof_ok = true;
        s.declared_display = Some((1920,1080)); // same receiver's cached size
        let actions = s.receive(CMD_MD_FEATURE_CONFIG_REQUEST, &[], &c).unwrap();
        let fields = &actions.iter().find(|a| a.0 == CMD_HU_FEATURE_CONFIG_RESPONSE).unwrap().1;
        assert_eq!(first_int(fields, 1), Some(3));
        assert!(fields.ends_with(b"\x12\x1d\x0a\x19DISABLE_RESOLUTION_OPTION\x10\x01"));
        s.declared_display = Some((2760,800));
        s.admitted = true;
        s.ready = true;
        let actions = s.receive(CMD_SCREEN_ON, &[], &c).unwrap();
        let init = &actions.iter().find(|a| a.0 == CMD_VIDEO_ENCODER_INIT).unwrap().1;
        assert_eq!((first_int(init,1), first_int(init,2), first_int(init,3)), (Some(2560), Some(742), Some(60)));
    }

    #[tokio::test]
    async fn receiver_theme_cmd_waits_for_start_deduplicates_and_replays_on_reconnect() {
        use crate::carlife::theme::ThemeSource;
        for dialect in [CarLifeDialect::CarWithEncrypted41, CarLifeDialect::SystemPlain30, CarLifeDialect::SystemPlain32] {
            let source = ThemeSource::default();
            let panel = source.attach();
            panel.legacy(false);
            for round in 0..2 {
                let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
                let stream = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
                let (mut phone, _) = listener.accept().await.unwrap();
                let mut config = cfg();
                config.dialect = dialect;
                config.theme = Some(source.clone());
                let state = microphone_test_session();
                {
                    let mut s = state.lock();
                    s.dialect = dialect;
                    s.started = false;
                    s.matched = true;
                    s.features_sent = true;
                    s.info = Some(Default::default());
                    s.init_sent = true;
                    if dialect.is_system_plain() { s.seed = None; }
                }
                let (events, _rx) = mpsc::unbounded_channel();
                let task = tokio::spawn(run(stream, events, Arc::new(Mutex::new((1280,720))),
                    DisplayRequest::new(Default::default()), config, state.clone(), Arc::default(), true));
                assert_eq!(late_display_frame(&mut phone).await.unwrap().0, CMD_HU_PROTOCOL_VERSION);
                if round == 0 { panel.ui(true); }
                let init = state.lock().encrypt(&proto_encoder_info_payload(1280, 720, 30)).unwrap();
                phone.write_all(&build_cmd_frame(CMD_VIDEO_ENCODER_INIT_DONE, &init)).await.unwrap();
                assert_eq!(late_display_frame(&mut phone).await.unwrap().0, CMD_VIDEO_ENCODER_START);
                for (index, night) in [true, false, true].into_iter().enumerate() {
                    if index > 0 { panel.ui(night); }
                    let (id, wire) = tokio::time::timeout(Duration::from_secs(1), late_display_frame(&mut phone))
                        .await.expect("missing theme command").unwrap();
                    assert_eq!(id, 0x18078);
                    assert_eq!(wire.len(), if dialect.is_system_plain() { 2 } else { 16 });
                    assert_eq!(state.lock().decrypt(&wire).unwrap(), [8, u8::from(night)]);
                    panel.ui(night);
                    panel.legacy(!night);
                }
                assert!(tokio::time::timeout(Duration::from_millis(40), late_display_frame(&mut phone)).await.is_err());
                drop(phone);
                assert!(task.await.unwrap().is_err());
            }
        }
    }

    #[tokio::test]
    async fn desktop_click_reaches_live_source_and_preserves_cmd_connection() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let stream = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut phone, _) = listener.accept().await.unwrap();
        let state = microphone_test_session();
        state.lock().started = false;
        let (events, mut rx) = mpsc::unbounded_channel();
        let size = Arc::new(Mutex::new((1280,720)));
        let task = tokio::spawn(run(stream,events,size.clone(),DisplayRequest::new(ReceiverDisplay::default()),cfg(),state.clone(),Arc::default(), true));
        let click = build_cmd_frame(CMD_GO_TO_DESKTOP,&[]);
        phone.write_all(&click).await.unwrap();
        assert!(tokio::time::timeout(Duration::from_millis(100),rx.recv()).await.is_err());
        state.lock().started = true;
        for _ in 0..2 {
            phone.write_all(&click).await.unwrap();
            let event = tokio::time::timeout(Duration::from_secs(2),rx.recv()).await.unwrap();
            assert!(matches!(event,Some(CarLifeEvent::GoToDesktop)));
        }
        drop(phone);
        assert!(task.await.unwrap().is_err());
    }

    #[test] fn car_microphone_requires_explicit_option_authentication_and_recognition() {
        let mic=Arc::new(crate::mic_probe::ProbeControl::for_carwith());mic.arm_test();
        let mut cfg=cfg();cfg.microphone=Some(mic.clone());
        let mut session=prepared();
        session.receive(0x10024,&[],&cfg).unwrap();assert_eq!(mic.generation()&1,0);
        session.receive(CMD_MD_FEATURE_CONFIG_REQUEST,&[],&cfg).unwrap();
        let actions=session.receive(CMD_MD_AUTHEN_RESPONSE,&proof(&session),&cfg).unwrap();
        assert_eq!(*actions.last().unwrap().1.last().unwrap(),0);
        session.started=true;session.admitted=true;session.ready=true;
        session.receive(0x10022,&[],&cfg).unwrap();assert_eq!(mic.generation()&1,0);
        session.receive(0x10024,&[],&cfg).unwrap();let first=mic.generation();assert_eq!(first&1,1);
        session.receive(0x10024,&[],&cfg).unwrap();assert_eq!(mic.generation(),first);
        session.receive(0x10023,&[],&cfg).unwrap();assert_eq!(mic.generation()&1,0);
    }

    fn carwith_mic_session() -> (Shared, CarLifeConfig, Arc<crate::mic_probe::ProbeControl>) {
        let mic = Arc::new(crate::mic_probe::ProbeControl::for_carwith());
        mic.arm_test();
        let mut config = cfg();
        config.microphone = Some(mic.clone());
        let state = microphone_test_session();
        {
            let mut s = state.lock();
            s.matched = true;
            s.init_sent = true;
            s.enable_mic_prepare();
        }
        (state, config, mic)
    }

    #[tokio::test]
    async fn carwith_prepare_answers_once_on_cmd_after_first_encrypted_vr_packet() {
        async fn pair() -> (TcpStream, TcpStream) {
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let tx = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            (tx, listener.accept().await.unwrap().0)
        }
        async fn frame(phone: &mut TcpStream) -> (u32, Vec<u8>) {
            tokio::time::timeout(Duration::from_secs(3), late_display_frame(phone)).await.unwrap().unwrap()
        }
        let (state, config, mic) = carwith_mic_session();
        let (cmd, mut phone) = pair().await;
        let (vr, _vr_peer) = pair().await;
        let events = mpsc::unbounded_channel().0;
        let voice = tokio::spawn(crate::carlife::microphone::run(vr, state.clone(), mic.clone(),
            Arc::new(Notify::new()), events.clone(), Arc::default()));
        let command = tokio::spawn(run(cmd, events, Arc::new(Mutex::new((1280, 720))),
            DisplayRequest::new(ReceiverDisplay::default()), config, state.clone(), Arc::default(), true));
        assert_eq!(frame(&mut phone).await.0, CMD_HU_PROTOCOL_VERSION);
        // #541 with a repeated PREPARE. FOREGROUND acts as an ordered barrier.
        let batch: Vec<_> = [0x10024, 0x10071, 0x10024, 0x10071, CMD_FOREGROUND].into_iter()
            .flat_map(|id| build_cmd_frame(id, &[])).collect();
        phone.write_all(&batch).await.unwrap();
        assert_eq!(frame(&mut phone).await.0, CMD_HU_GO_TO_FOREGROUND);
        let generation = mic.generation();
        assert_eq!(generation, 3);
        mic.carwith.as_ref().unwrap().push(generation, &[123; 512], 16000).unwrap();
        assert_eq!(frame(&mut phone).await, (0x18072, vec![]));
        phone.write_all(&batch).await.unwrap();
        assert_eq!(frame(&mut phone).await.0, CMD_HU_GO_TO_FOREGROUND);
        assert_eq!(mic.generation(), generation);
        assert_eq!(state.lock().mic_prepare.as_ref().unwrap().pending(), None);

        // Opposite order on the same CMD connection: no extra VR packet is
        // needed to wake the writer after the later PREPARE. Leave a different
        // command's body incomplete until the empty reply has arrived.
        let restart: Vec<_> = [0x10023, 0x10024, CMD_FOREGROUND].into_iter()
            .flat_map(|id| build_cmd_frame(id, &[])).collect();
        phone.write_all(&restart).await.unwrap();
        assert_eq!(frame(&mut phone).await.0, CMD_HU_GO_TO_FOREGROUND);
        let next = mic.generation();
        assert_ne!(generation, next);
        state.lock().mic_first_vr_packet(next);
        let unrelated = build_cmd_frame(0x10026, &state.lock().encrypt(&[8, 1]).unwrap());
        let mut prepare = build_cmd_frame(0x10071, &[]);
        prepare.extend_from_slice(&unrelated[..10]);
        phone.write_all(&prepare).await.unwrap();
        assert_eq!(frame(&mut phone).await, (0x18072, vec![]));
        phone.write_all(&unrelated[10..]).await.unwrap();
        phone.write_all(&batch).await.unwrap();
        assert_eq!(frame(&mut phone).await.0, CMD_HU_GO_TO_FOREGROUND);
        assert_eq!(mic.generation(), next);
        assert!(state.lock().mic_reply().is_none());
        drop(phone);
        voice.abort();
        let _ = voice.await;
        assert!(command.await.unwrap().is_err());
    }

    #[test]
    fn carwith_prompt_both_orders_commit_once_across_short_writes() {
        for packet_first in [false, true] {
            let (state, config, mic) = carwith_mic_session();
            let mut s = state.lock();
            s.receive(0x10024, &[], &config).unwrap();
            let generation = mic.generation();
            if packet_first { s.mic_first_vr_packet(generation); }
            else { s.receive(0x10071, &[], &config).unwrap(); }
            assert!(s.mic_reply().is_none());
            s.receive(0x10024, &[], &config).unwrap();
            s.receive(0x10071, &[], &config).unwrap();
            s.mic_first_vr_packet(generation);
            let mut reply = s.mic_reply().unwrap();
            let mut wire = Vec::new();
            let blocked = reply.attempt(&mut s, &config, |part| {
                if !wire.is_empty() { return Err(std::io::ErrorKind::WouldBlock.into()); }
                wire.extend_from_slice(&part[..3]);
                Ok(3)
            });
            assert_eq!(blocked.unwrap_err().kind(), std::io::ErrorKind::WouldBlock);
            s.receive(0x10071, &[], &config).unwrap();
            s.mic_first_vr_packet(generation);
            assert!(reply.attempt(&mut s, &config, |tail| {
                wire.extend_from_slice(tail);
                Ok(tail.len())
            }).unwrap());
            assert_eq!(wire, build_cmd_frame(0x18072, &[]));
            s.receive(0x10071, &[], &config).unwrap();
            assert!(s.mic_reply().is_none());
            assert_eq!(mic.generation(), generation);
        }
    }

    #[test]
    fn carwith_prompt_call_preemption_cannot_finish_old_header_or_claim_next_capture() {
        let (state, config, mic) = carwith_mic_session();
        let mut s = state.lock();
        s.receive(0x10024, &[], &config).unwrap();
        let old = mic.generation();
        s.receive(0x10071, &[], &config).unwrap();
        s.mic_first_vr_packet(old);
        let mut reply = s.mic_reply().unwrap();
        let blocked = reply.attempt(&mut s, &config, |part| {
            if part.len() == 8 { Ok(2) } else { Err(std::io::ErrorKind::WouldBlock.into()) }
        });
        assert_eq!(blocked.unwrap_err().kind(), std::io::ErrorKind::WouldBlock);
        mic.request(false); // call priority can revoke without a CMD stop
        let stale = reply.attempt(&mut s, &config, |_| panic!("stale suffix"));
        assert_eq!(stale.unwrap_err().kind(), std::io::ErrorKind::Interrupted);
        assert!(s.mic_reply().is_none());
        assert_eq!(mic.generation() & 1, 0);
    }

    #[test]
    fn carwith_prompt_reconnect_reusing_generation_rejects_old_reply() {
        let (old_state, old_config, old_mic) = carwith_mic_session();
        let (new_state, new_config, new_mic) = carwith_mic_session();
        for (state, config, mic) in [(&old_state, &old_config, &old_mic), (&new_state, &new_config, &new_mic)] {
            let mut s = state.lock();
            s.receive(0x10024, &[], config).unwrap();
            s.receive(0x10071, &[], config).unwrap();
            s.mic_first_vr_packet(mic.generation());
        }
        assert_eq!(old_mic.generation(), new_mic.generation());
        let mut delayed = old_state.lock().mic_reply().unwrap();
        let mut s = new_state.lock();
        assert!(!delayed.attempt(&mut s, &new_config, |_| panic!("old socket")).unwrap());
        let mut fresh = s.mic_reply().unwrap();
        assert!(fresh.attempt(&mut s, &new_config, |frame| Ok(frame.len())).unwrap());
        assert!(s.mic_reply().is_none());
    }

    #[test]
    fn carwith_prompt_looks_past_unrelated_commands_but_waits_for_stop_header() {
        let mut batch = build_cmd_frame(CMD_FOREGROUND, &[]);
        let other = build_cmd_frame(0x10026, &[0; 16]);
        batch.extend_from_slice(&other[..10]);
        assert!(mic_prepare::can_reply(&batch));
        batch.extend_from_slice(&other[10..]);
        assert!(mic_prepare::can_reply(&batch));
        for stop in [0x10022, 0x10023, CMD_MD_EXIT] {
            let mut buf = batch.clone();
            for byte in build_cmd_frame(stop, &[]) {
                buf.push(byte);
                assert!(!mic_prepare::can_reply(&buf));
            }
            buf.extend_from_slice(&build_cmd_frame(0x10024, &[]));
            assert!(!mic_prepare::can_reply(&buf));
        }
    }

    #[test]
    fn carwith_prepare_drops_superseded_write_and_late_first_packet() {
        let (state, config, mic) = carwith_mic_session();
        let mut s = state.lock();
        s.receive(0x10024, &[], &config).unwrap();
        let old = mic.generation();
        s.mic_first_vr_packet(old);
        s.receive(0x10071, &[], &config).unwrap();
        let mut old_reply = s.mic_reply().unwrap();
        assert_eq!(old_reply.attempt(&mut s, &config, |_| Err(std::io::ErrorKind::WouldBlock.into()))
            .unwrap_err().kind(), std::io::ErrorKind::WouldBlock);
        assert_eq!(s.mic_prepare.as_ref().unwrap().pending(), Some(old));
        s.receive(0x10023, &[], &config).unwrap();
        s.receive(0x10071, &[], &config).unwrap(); // no active recognition
        s.receive(0x10024, &[], &config).unwrap();
        let current = mic.generation();
        assert_ne!(current, old);
        s.receive(0x10071, &[], &config).unwrap();
        s.mic_first_vr_packet(old);
        assert_eq!(s.mic_prepare.as_ref().unwrap().pending(), None);
        s.mic_first_vr_packet(current);
        assert!(!old_reply.attempt(&mut s, &config, |_| panic!("old CMD write")).unwrap());
        let mut current_reply = s.mic_reply().unwrap();
        assert!(current_reply.attempt(&mut s, &config, |bytes| Ok(bytes.len())).unwrap());
        s.receive(0x10024, &[], &config).unwrap();
        s.receive(0x10071, &[], &config).unwrap();
        assert!(s.mic_reply().is_none());
        assert_eq!(mic.generation(), current);
    }

    #[test]
    fn carwith_prepare_cannot_survive_dialog_close_or_engine_retirement() {
        let (state, config, mic) = carwith_mic_session();
        let mut s = state.lock();
        s.receive(0x10024, &[], &config).unwrap();
        let first = mic.generation();
        s.receive(0x10071, &[], &config).unwrap();
        s.receive(0x10022, &[], &config).unwrap();
        assert_eq!(mic.generation(), first); // background request does not touch capture
        s.mic_first_vr_packet(first);
        assert_eq!(s.mic_prepare.as_ref().unwrap().pending(), None);
        s.receive(0x10024, &[], &config).unwrap();
        let second = mic.generation();
        assert_ne!(first, second);
        s.receive(0x10071, &[], &config).unwrap();
        s.mic_first_vr_packet(second);
        let mut retired = s.mic_reply().unwrap();
        let (_new_engine, _) = mic.arm();
        mic.request(true);
        let replacement = mic.generation();
        assert!(!retired.attempt(&mut s, &config, |_| panic!("retired engine")).unwrap());
        assert_eq!(mic.generation(), replacement);
        let next = microphone_test_session();
        let mut reconnected = next.lock();
        reconnected.enable_mic_prepare();
        reconnected.receive(0x10024, &[], &config).unwrap();
        reconnected.mic_first_vr_packet(replacement);
        assert_eq!(reconnected.mic_prepare.as_ref().unwrap().pending(), None);
    }

    #[test]
    fn carwith_prepare_requires_hu_mic_admission_and_empty_command() {
        let (state, config, mic) = carwith_mic_session();
        let mut s = state.lock();
        s.receive(0x10071, &[], &config).unwrap();
        assert_eq!(mic.generation(), 0);
        s.receive(0x10024, &[], &config).unwrap();
        s.mic_first_vr_packet(mic.generation());
        s.receive(0x10071, &[1], &config).unwrap();
        s.receive(0x10071, &[], &cfg()).unwrap();
        s.admitted = false;
        s.receive(0x10071, &[], &config).unwrap();
        assert_eq!(s.mic_prepare.as_ref().unwrap().pending(), None);
        // System CarLife+ also negotiates encrypted 4.1 but has no CarWith prompt.
        let system = microphone_test_session();
        let mut other = system.lock();
        other.receive(0x10024, &[], &config).unwrap();
        other.receive(0x10071, &[], &config).unwrap();
        other.mic_first_vr_packet(mic.generation());
        assert!(other.mic_prepare.is_none());
    }

    #[test] fn invalid_proof_admission_and_stale_results_cannot_start_video() {
        let mut s=prepared();
        assert!(s.receive(CMD_MD_AUTHEN_RESPONSE,&[],&cfg()).is_err());
        assert!(s.receive(CMD_MD_AUTHEN_RESULT,&proto_authen_result_payload(false),&cfg()).is_err());
        assert!(s.receive(CMD_VIDEO_ENCODER_INIT_DONE,&proto_encoder_info_payload(1280,720,30),&cfg()).is_err());
        let mut fresh=Session::default();
        assert_ne!(s.challenge,fresh.challenge);
        assert!(fresh.receive(CMD_MD_AUTHEN_RESULT,&proto_authen_result_payload(true),&cfg()).is_err());
    }

    #[test] fn rsa_seed_and_peer_ready_gate_encrypted_video_init() {
        let mut s=prepared();
        s.receive(CMD_MD_FEATURE_CONFIG_REQUEST,&[],&cfg()).unwrap();
        s.receive(CMD_MD_AUTHEN_RESPONSE,&proof(&s),&cfg()).unwrap();
        s.receive(CMD_MD_AUTHEN_RESULT,&proto_authen_result_payload(true),&cfg()).unwrap();
        s.receive(CMD_MD_RSA_KEY_REQUEST,&[],&cfg()).unwrap();
        let key=s.rsa.as_ref().unwrap().to_public_key();
        let seed=[7u8;16];
        let encrypted=key.encrypt(&mut rand::thread_rng(),rsa::Pkcs1v15Encrypt,&seed).unwrap();
        let mut body=Vec::new(); proto::string(&mut body,1,&base64::Engine::encode(&base64::engine::general_purpose::STANDARD,encrypted));
        assert_eq!(s.receive(CMD_MD_AES_SEED,&body,&cfg()).unwrap()[0].0,CMD_HU_AES_ACK);
        assert!(!s.init_sent);
        let actions=s.receive(CMD_MD_ENCRYPT_READY,&[],&cfg()).unwrap();
        assert_eq!(actions[0].0,CMD_VIDEO_ENCODER_INIT);
        let wire=s.encrypt(&actions[0].1).unwrap();
        assert_ne!(wire,actions[0].1);
        assert_eq!(s.decrypt(&wire).unwrap(),actions[0].1);
        assert_eq!(first_int(&actions[0].1,3),Some(u64::from(cfg().fps)));
        assert!(s.receive(CMD_MD_AES_SEED,&body,&cfg()).is_err());
    }

    #[tokio::test]
    async fn reset_waits_for_video_start_and_uses_command_channel_with_throttling() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        async fn next(stream: &mut TcpStream) -> u32 {
            let mut header = [0; 8]; stream.read_exact(&mut header).await.unwrap();
            let mut body = vec![0; u16::from_be_bytes([header[0], header[1]]) as usize];
            stream.read_exact(&mut body).await.unwrap();
            u32::from_be_bytes(header[4..8].try_into().unwrap())
        }
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let stream = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut phone, _) = listener.accept().await.unwrap();
        let state = Shared::new(Mutex::new(Session::default()));
        let reset = Arc::new(ResetRequests::default());
        let (events, _rx) = mpsc::unbounded_channel();
        let size = Arc::new(Mutex::new((1280, 720)));
        let task = tokio::spawn(run(stream, events, size.clone(), DisplayRequest::new(ReceiverDisplay::default()), cfg(), state.clone(), reset.clone(), true));
        assert_eq!(next(&mut phone).await, CMD_HU_PROTOCOL_VERSION);
        phone.write_all(&build_cmd_frame(CMD_VERSION_MATCH_STATUS, &proto_authen_result_payload(true))).await.unwrap();
        assert_eq!(next(&mut phone).await, CMD_HU_STATISTIC_INFO);
        reset.notify_one();
        assert!(tokio::time::timeout(Duration::from_millis(30), next(&mut phone)).await.is_err());
        state.lock().init_sent = true;
        phone.write_all(&build_cmd_frame(CMD_VIDEO_ENCODER_INIT_DONE, &proto_encoder_info_payload(1280, 720, 30))).await.unwrap();
        assert_eq!(next(&mut phone).await, CMD_VIDEO_ENCODER_START);
        assert_eq!(tokio::time::timeout(Duration::from_secs(1), next(&mut phone)).await.unwrap(), 0x1800b);
        reset.notify_one();
        assert!(tokio::time::timeout(Duration::from_millis(30), next(&mut phone)).await.is_err());
        // The recovery request can arrive after the first RESET produced an IDR
        // but before the command cooldown ends. Multiple requests use one slot.
        reset.notify_one();
        reset.notify_one();
        phone.write_all(&build_cmd_frame(CMD_FOREGROUND, &[])).await.unwrap();
        assert_eq!(tokio::time::timeout(Duration::from_millis(500), next(&mut phone)).await.unwrap(), CMD_HU_GO_TO_FOREGROUND);
        assert_eq!(tokio::time::timeout(Duration::from_secs(2), next(&mut phone)).await.unwrap(), 0x1800b);
        assert!(tokio::time::timeout(Duration::from_millis(1100), next(&mut phone)).await.is_err());
        drop(phone);
        assert!(tokio::time::timeout(Duration::from_secs(1), task).await.unwrap().unwrap().is_err());
    }

    #[test]
    fn first_picture_publication_excludes_reset_after_would_block() {
        let state = microphone_test_session();
        let (sync, rx) = watch::channel(VideoSync::Waiting);
        let request = ResetReason::MissingFirstFrame(rx);
        let blocked = request.try_session_prefix(&state, &mut || Err(std::io::ErrorKind::WouldBlock.into()));
        assert_eq!(blocked.unwrap().unwrap_err().kind(), std::io::ErrorKind::WouldBlock);
        let publishing = state.lock();
        let busy = request.try_session_prefix(&state, &mut || panic!("raced VIDEO publication"));
        assert_eq!(busy.unwrap().unwrap_err().kind(), std::io::ErrorKind::ResourceBusy);
        sync.send_replace(VideoSync::Ready);
        drop(publishing);
        assert!(request.try_session_prefix(&state, &mut || panic!("duplicate RESET")).is_none());
    }

    #[tokio::test(start_paused = true)]
    async fn encoder_retirement_discards_pending_source_reset_but_preserves_screen_grant() {
        let resets = ResetRequests::default();
        resets.notify_one();
        resets.retire_encoder();
        assert!(tokio::time::timeout(Duration::from_secs(1), resets.notified()).await.is_err());
        resets.screen(crate::screen::keyframe::ScreenReset::default());
        resets.retire_encoder();
        assert!(matches!(resets.notified().await, ResetReason::Screen(_)));
    }

    #[tokio::test(start_paused = true)]
    async fn dequeued_reset_rechecks_grant_on_retry_before_first_cmd_byte() {
        let resets = ResetRequests::default();
        let old = crate::screen::keyframe::ScreenReset::default();
        resets.screen(old.clone());
        let selected = resets.notified().await;
        let blocked = selected.try_prefix(&mut || Err(std::io::ErrorKind::WouldBlock.into()));
        assert_eq!(blocked.unwrap().unwrap_err().kind(), std::io::ErrorKind::WouldBlock);
        old.cancel();
        let latest = crate::screen::keyframe::ScreenReset::default();
        resets.screen(latest.clone());
        assert!(selected.try_prefix(&mut || panic!("old RESET was written")).is_none());
        let current = resets.notified().await;
        assert_eq!(current.try_prefix(&mut || Ok(8)).unwrap().unwrap(), 8);
        resets.notify_one();
        latest.cancel();
        assert!(matches!(resets.notified().await, ResetReason::Source));
    }

    #[tokio::test(start_paused = true)]
    async fn screen_reset_rechecks_ownership_after_cooldown_and_keeps_independent_source_requests() {
        let resets = ResetRequests::default();
        let old = crate::screen::keyframe::ScreenReset::default();
        resets.screen(old.clone());
        old.cancel();
        tokio::time::advance(Duration::from_secs(1)).await;
        assert!(tokio::time::timeout(Duration::from_millis(10), resets.notified()).await.is_err());
        let old = crate::screen::keyframe::ScreenReset::default();
        let latest = crate::screen::keyframe::ScreenReset::default();
        resets.screen(old.clone());
        resets.screen(latest.clone());
        old.cancel();
        tokio::time::timeout(Duration::from_millis(10), resets.notified()).await.unwrap();
        assert!(tokio::time::timeout(Duration::from_millis(10), resets.notified()).await.is_err());
        resets.screen(latest.clone());
        resets.retire_screen();
        assert!(tokio::time::timeout(Duration::from_millis(10), resets.notified()).await.is_err());
        resets.notify_one();
        resets.screen(latest.clone());
        latest.cancel();
        tokio::time::timeout(Duration::from_millis(10), resets.notified()).await.unwrap();
    }

    #[test] fn aes_ecb_matches_known_block_and_rejects_bad_padding() {
        let key:Vec<u8>=(0u8..16).collect();
        let clear:Vec<u8>=(0u8..16).map(|i|i*17).collect();
        let encrypted=crypt(&clear,Some(&key),true).unwrap();
        assert_eq!(encrypted[..16],[0x69,0xc4,0xe0,0xd8,0x6a,0x7b,0x04,0x30,0xd8,0xcd,0xb7,0x80,0x70,0xb4,0xc5,0x5a]);
        assert_eq!(crypt(&encrypted,Some(&key),false).unwrap(),clear);
        assert!(crypt(&encrypted[..16],Some(&key),false).is_err());
        for n in [16,24,32] {let key=vec![1;n];let bytes=b"CarWith wire payload"; assert_eq!(crypt(&crypt(bytes,Some(&key),true).unwrap(),Some(&key),false).unwrap(),bytes);}
    }

    #[tokio::test]
    #[ignore = "requires a real Xiaomi phone with CarWith entry opened"]
    async fn live_carwith_proof_encryption_and_video() {
        use std::io::Write;
        let stop=Arc::new(DialStop::default());
        let mut config=cfg();config.width=2732;config.height=794;
        let (_hub,mut events)=CarLifeHub::connect(config,"127.0.0.1".into(),stop.clone(),None, |_| {}).unwrap();
        let mut authenticated=false;let mut frames=0;let mut touched=false;
        let began=std::time::Instant::now();
        let mut capture=std::fs::File::create("/data/local/tmp/hypercar-carwith-video.h264").unwrap();
        let result=tokio::time::timeout(Duration::from_secs(35),async {
            while let Some(event)=events.recv().await {match event {
                CarLifeEvent::Handshake=>authenticated=true,
                CarLifeEvent::VideoFrame{data,..}=>{
                    assert!(authenticated);assert!(data.starts_with(&[0,0,0,1])||data.starts_with(&[0,0,1]));
                    capture.write_all(&data).unwrap();frames+=1;
                    if !touched && began.elapsed()>=Duration::from_secs(4) {
                        let actual=*_hub.encoder_size.lock();
                        println!("CarWith touch test: actual={}x{}",actual.0,actual.1);
                        let (x,y)=(actual.0*45/1280,actual.1*665/720);
                        _hub.inject_touch(TOUCH_DOWN,x,y);tokio::time::sleep(Duration::from_millis(100)).await;
                        _hub.inject_touch(TOUCH_UP,x,y);touched=true;
                    }
                    if frames>=60 && began.elapsed()>=Duration::from_secs(12) {break;}
                }
                _=>{}
            }}
        }).await;
        stop.cancel();
        assert!(result.is_ok(),"CarWith did not produce decrypted video after authenticated handshake");
        assert!(authenticated && frames>=60);
        println!("CarWith verified: {frames} decrypted frames across {:?}",began.elapsed());
    }

    /// Source-only timing probe: no car connection, saved video, or injected user input.
    #[tokio::test]
    #[ignore = "requires a Xiaomi phone with the local CarWith entry open"]
    async fn live_carwith_late_display() {
        start_probe_timeline();
        // Optional test input to vary encoder packet lengths on a static phone display.
        let height = std::env::var("HC_PROBE_DISPLAY_HEIGHT").map(|value| value.parse::<u32>().unwrap()).unwrap_or(960);
        let receiver = (2880, height);
        let display = DisplayRequest::new(ReceiverDisplay::default());
        let stop = Arc::new(DialStop::default());
        let (_hub, mut events) = CarLifeHub::connect(cfg(), "127.0.0.1".into(), stop.clone(), Some(display.clone()), |startup| {
            if startup { return; }
            // This opt-in probe runs as adb shell; the app uses the attempt-scoped Kotlin callback.
            let status = std::process::Command::new("/system/bin/am").args(["start", "-n",
                "com.miui.carlink/com.miui.carlink.castfwk.usb.CarlifeAdbActivity"]).status().unwrap();
            assert!(status.success());
        }).unwrap();
        let mut rounds = 0;
        let result = tokio::time::timeout(Duration::from_secs(35), async {
            while let Some(event) = events.recv().await {
                match event {
                    CarLifeEvent::SourceReset { cache_cleared: Some(done) } => done.notify_one(),
                    CarLifeEvent::SourceReset { cache_cleared: None } => {
                        rounds += 1;
                        log::info!(target: "carwith_probe", "seven channels round={rounds}");
                    }
                    CarLifeEvent::EncoderResolution { width, height } =>
                        log::info!(target: "carwith_probe", "round={rounds} actual={width}x{height}"),
                    CarLifeEvent::VideoFrame {..} | CarLifeEvent::VideoFrameTagged {..} if rounds == 1 => {
                        display.send_if_modified(|value| {
                            if value.size == receiver { return false; }
                            log::info!(target: "carwith_probe", "round={rounds} first video event; declare 2880x{height}");
                            value.size = receiver;
                            value.confirmed = true;
                            true
                        });
                    }
                    CarLifeEvent::VideoFrame {..} | CarLifeEvent::VideoFrameTagged {..} if rounds == 2 => {
                        log::info!(target: "carwith_probe", "round={rounds} first video event");
                        return true;
                    }
                    _ => {}
                }
            }
            false
        }).await;
        stop.cancel();
        assert_eq!(result, Ok(true), "no video after late display, local rounds={rounds}");
    }

    fn start_probe_timeline() -> std::time::Instant {
        struct Timeline(std::time::Instant);
        impl log::Log for Timeline {
            fn enabled(&self, _: &log::Metadata<'_>) -> bool { true }
            fn log(&self, record: &log::Record<'_>) {
                let line=record.args().to_string();
                if record.target() == "carwith_probe" || line.starts_with("CARWITH-HS:") || line.starts_with("CARWITH-SIZE:") {
                    let epoch = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_millis();
                    println!("SOURCE-PROBE epoch_ms={epoch} +{}us {line}", self.0.elapsed().as_micros());
                }
            }
            fn flush(&self) {}
        }
        let began=std::time::Instant::now();
        let logger=Box::leak(Box::new(Timeline(began)));
        if log::set_logger(logger).is_ok() {log::set_max_level(log::LevelFilter::Info);}
        let epoch=std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_millis();
        println!("SOURCE-PROBE start_epoch_ms={epoch}");
        began
    }

    /// Source-only timing probe: no car connection, saved video, or injected user input.
    #[tokio::test]
    #[ignore = "requires a real Xiaomi phone; launch CarWith after probe start"]
    async fn live_carwith_startup_timing() {
        let began = start_probe_timeline();
        let stop=Arc::new(DialStop::default());
        let mut config=cfg();config.width=2736;config.height=800;
        let (_hub,mut events)=CarLifeHub::connect(config,"127.0.0.1".into(),stop.clone(),None, |_| {}).unwrap();
        let mut authenticated=false;
        let mut frames=0;
        let mut first_idr=None;
        let result=tokio::time::timeout(Duration::from_secs(25),async {
            while let Some(event)=events.recv().await {
                let (data,codec)=match event {
                    CarLifeEvent::SourceReset { .. }=>{println!("SOURCE-PROBE +{}ms all_channels_event",began.elapsed().as_millis());continue;},
                    CarLifeEvent::EncoderResolution{width,height}=>{println!("SOURCE-PROBE +{}ms encoder={width}x{height}",began.elapsed().as_millis());continue;},
                    CarLifeEvent::Handshake=>{authenticated=true;println!("SOURCE-PROBE +{}ms proof_admission_encryption_complete_video_START_written",began.elapsed().as_millis());continue;},
                    CarLifeEvent::VideoFrame{data,..}=>(data,crate::video_format::VideoCodec::H264),
                    CarLifeEvent::VideoFrameTagged{data,codec,..}=>(data,codec),
                    _=>continue,
                };
                frames+=1;
                let types:Vec<_>=crate::screen::annexb_nals(&data).iter().map(|nal|match codec {
                    crate::video_format::VideoCodec::H264=>nal[0]&31,
                    crate::video_format::VideoCodec::Hevc=>crate::hevc::nal_type(nal).unwrap_or(255),
                }).collect();
                if frames==1 {println!("SOURCE-PROBE +{}ms first_AU codec={codec:?} bytes={} types={types:?}",began.elapsed().as_millis(),data.len());}
                if first_idr.is_none() && types.iter().any(|&kind|match codec {
                    crate::video_format::VideoCodec::H264=>kind==5,
                    crate::video_format::VideoCodec::Hevc=>matches!(kind,19..=21),
                }) {
                    first_idr=Some(began.elapsed().as_millis());
                    println!("SOURCE-PROBE +{}ms first_IDR codec={codec:?}",first_idr.unwrap());
                }
                if authenticated && first_idr.is_some() && frames>=20 && began.elapsed()>=Duration::from_secs(3) {break;}
            }
        }).await;
        stop.cancel();
        println!("SOURCE-PROBE finished elapsed_ms={} authenticated={authenticated} frames={frames} first_idr_ms={first_idr:?}",began.elapsed().as_millis());
        assert!(result.is_ok() && authenticated && first_idr.is_some() && frames>=20,"CarWith source did not become ready within probe budget");
    }
}

#[cfg(test)]
mod navigation_tests {
    use super::*;
    fn ready_state() -> Shared {
        let mut s=Session::default();
        s.proof_ok=true; s.admitted=true; s.ready=true; s.started=true;
        s.seed=Some(vec![7;16]);
        Arc::new(Mutex::new(s))
    }
    #[test]
    fn navigation_requires_auth_and_invalid_updates_clear_previous_data() {
        let (tx,mut rx)=mpsc::unbounded_channel();
        let unready=Arc::new(Mutex::new(Session::default()));
        dispatch_navigation(0x10030,&[8,2,16,5,40,35],&unready,&tx,false);
        assert!(rx.try_recv().is_err());
        let state=ready_state();
        dispatch_navigation(0x10030,&[8,2,16,5,40,35],&state,&tx,false);
        assert!(matches!(rx.try_recv().unwrap(),CarLifeEvent::Navigation(Some(n)) if n.turn==Some(5) && n.distance==Some(35)));
        dispatch_navigation(0x10047,&[8,2,16,5,40,35],&state,&tx,false);
        assert!(rx.try_recv().is_err());
        dispatch_navigation(0x10030,&[8,2,16],&state,&tx,false);
        assert!(matches!(rx.try_recv().unwrap(),CarLifeEvent::Navigation(None)));
    }
    #[tokio::test]
    async fn data_channel_reassembles_and_decrypts_fragmented_navigation() {
        let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let mut client=TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (server,_)=listener.accept().await.unwrap();
        let state=ready_state();
        let encrypted=state.lock().encrypt(&[8,2,16,5,40,35]).unwrap();
        let frame=build_cmd_frame(0x10030,&encrypted);
        let (tx,mut rx)=mpsc::unbounded_channel();
        let task=tokio::spawn(data(server,state,tx));
        for part in frame.chunks(3) {client.write_all(part).await.unwrap();}
        let event=tokio::time::timeout(Duration::from_secs(2),rx.recv()).await.unwrap().unwrap();
        assert!(matches!(event,CarLifeEvent::Navigation(Some(n)) if n.turn==Some(5) && n.distance==Some(35)));
        client.shutdown().await.unwrap();
        let end = tokio::time::timeout(Duration::from_secs(2),task).await.unwrap().unwrap();
        assert_eq!(end.to_string(), "channel=DATA reason=eof");
    }
}

#[cfg(test)]
mod navigation_subscription_tests {
    use super::*;
    const BOTH: &[u8] = &[8,2,18,4,8,0,16,1,18,4,8,1,16,1];
    const ZERO: &[u8] = &[8,1,18,4,8,0,16,1];
    const ONE: &[u8] = &[8,1,18,4,8,1,16,1];
    fn config(enabled:bool)->CarLifeConfig {CarLifeConfig{dialect:CarLifeDialect::default(),manufacturer:String::new(),model:String::new(),width:1280,height:720,fps:30,source_max_edge:None,source_budget:None,recover_missing_first_frame:false,cached_system_canvas:None,navigation_updates:enabled,microphone:None,vehicle_gps:None,theme:None,bt_address:String::new(),bt_name:String::new()}}
    fn ready()->Session {let mut s=Session::default();s.proof_ok=true;s.admitted=true;s.ready=true;s.init_sent=true;s}
    #[test] fn capability_query_ack_then_start_only_once() {
        let mut s=ready();let c=config(true);
        assert!(s.receive(0x10044,BOTH,&c).unwrap().is_empty());
        let actions=s.receive(CMD_VIDEO_ENCODER_INIT_DONE,&proto_encoder_info_payload(1280,720,30),&c).unwrap();
        assert_eq!(actions.iter().map(|a|a.0).collect::<Vec<_>>(),vec![CMD_VIDEO_ENCODER_START,0x18043]);
        assert_eq!(actions[1].1,BOTH);
        assert!(s.receive(u32::MAX,&[],&c).unwrap().is_empty());
        s.admitted=false;
        assert!(s.receive(0x10044,BOTH,&c).unwrap().is_empty());
        s.admitted=true;
        assert_eq!(s.receive(0x10044,BOTH,&c).unwrap(),vec![(0x18045,BOTH.to_vec())]);
        assert!(s.receive(0x10044,ZERO,&c).unwrap().is_empty());
    }
    #[test] fn start_contains_only_requested_and_confirmed_modules() {
        for (response, expected) in [
            (ZERO, ZERO), (ONE, ONE),
            (&[8,2,18,4,8,0,16,1,18,4,8,1,16,0], ZERO),
            (&[8,2,18,4,8,1,16,1,18,4,8,0,16,0], ONE),
            (&[8,2,18,4,8,2,16,1,18,4,8,1,16,1], ONE),
        ] {
            let mut s=ready();let c=config(true);
            s.receive(CMD_VIDEO_ENCODER_INIT_DONE,&proto_encoder_info_payload(1280,720,30),&c).unwrap();
            assert_eq!(s.receive(0x10044,response,&c).unwrap(),vec![(0x18045,expected.to_vec())]);
            assert!(s.receive(0x10044,BOTH,&c).unwrap().is_empty());
        }
    }
    #[test] fn disabled_unsupported_and_unsolicited_responses_do_not_start_subscription() {
        let mut s=ready();let c=config(false);
        assert_eq!(s.receive(CMD_VIDEO_ENCODER_INIT_DONE,&proto_encoder_info_payload(1280,720,30),&c).unwrap().len(),1);
        assert!(s.receive(0x10044,&[8,1,18,4,8,0,16,1],&c).unwrap().is_empty());
        let mut s=ready();let c=config(true);
        s.receive(CMD_VIDEO_ENCODER_INIT_DONE,&proto_encoder_info_payload(1280,720,30),&c).unwrap();
        assert!(s.receive(0x10044,&[8,1,18,4,8,0,16,0],&c).unwrap().is_empty());
        assert!(s.receive(0x10044,BOTH,&c).unwrap().is_empty());
    }
    #[test] fn malformed_or_unrelated_response_cannot_start_a_partial_subscription() {
        for response in [
            &[][..], &[8,0], &[8,1,18,4,8,8,16,1], &[8,2,18,4,8,0,16,1],
            &[8,2,18,4,8,0,16,1,18,4,8,0,16,0], // duplicate module
            &[8,2,18,4,8,0,16,1,18,2,8,1],      // missing supportFlag
            &[8,2,18,4,8,0,16,1,18,4,8,1,16,2], // invalid supportFlag
            &[8,2,18,4,8,0,16,1,18,4,8,1,16],   // truncated
            &[8,1,18,6,8,0,16,1,16,1],          // duplicate supportFlag
            &[8,1,18,6,8,0,8,1,16,1],           // duplicate ID field
        ] {
            let mut s=ready();let c=config(true);
            s.receive(CMD_VIDEO_ENCODER_INIT_DONE,&proto_encoder_info_payload(1280,720,30),&c).unwrap();
            assert!(s.receive(0x10044,response,&c).unwrap().is_empty(),"{response:?}");
            assert!(s.receive(0x10044,BOTH,&c).unwrap().is_empty());
        }
    }
}

#[cfg(test)]
mod system_plain_tests {
    use super::*;
    fn cfg() -> CarLifeConfig {
        CarLifeConfig { dialect: CarLifeDialect::SystemPlain30, manufacturer: "BMW".into(), model: "ID8.5".into(),
            width:1280,height:720,fps:30,source_max_edge:None,source_budget:None,recover_missing_first_frame:false,cached_system_canvas:None,navigation_updates:true,microphone:None,vehicle_gps:None,theme:None,
            bt_address:"00:11:22:33:44:55".into(),bt_name:"Actual receiver".into() }
    }

    #[tokio::test]
    async fn system_plain32_reconfiguration_requests_native_size_again() {
        use tokio::net::TcpListener;

        let mut config = cfg();
        config.dialect = CarLifeDialect::SystemPlain32;
        let mut display = ReceiverDisplay { size: (2880, 960), confirmed: true, ..Default::default() };
        let requested = DisplayRequest::new(display);
        let mut session = Session::new(config.dialect);
        session.native_canvas = Some(watch::Sender::new(NativeCanvas::Accepted));
        session.matched = true;
        session.admitted = true;
        session.features_requested = true;
        session.info = Some(Default::default());
        session.started = true;
        session.init_canvas = Some(display.size);
        session.encoder_actual = Some(display.size);
        let state = Arc::new(Mutex::new(session));
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let (_, mut writer) = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap().into_split();
        let (mut peer, _) = listener.accept().await.unwrap();

        for size in [(2880, 960), (2960, 1000)] {
            display.size = size;
            requested.send_replace(display);
            let actions = state.lock().reconfigure(display, &config).unwrap();
            assert_eq!(actions.iter().map(|(id, _)| *id).collect::<Vec<_>>(),
                vec![CMD_HU_FEATURE_CONFIG_RESPONSE, CMD_VIDEO_ENCODER_INIT]);
            assert!(write_display_init(&mut writer, actions[1].0, &requested, &config, &state).await.unwrap());
            let (id, body) = next_frame(&mut peer).await;
            assert_eq!(id, CMD_VIDEO_ENCODER_INIT);
            assert_eq!(parse_encoder_info(&body), size);
            let epoch = {
                let mut session = state.lock();
                assert!(session.encoder_actual.is_none());
                session.receive(CMD_VIDEO_ENCODER_INIT_DONE, &body, &config).unwrap();
                session.encoder_epoch
            };
            assert!(!accept_native_video(&state, epoch - 1, crate::video_format::VideoCodec::H264, &[]));
            let session = state.lock();
            assert!(matches!(session.native_canvas_status(),
                Some(NativeCanvas::AwaitingVideo { epoch: pending, .. }) if pending == epoch));
            session.native_canvas.as_ref().unwrap().send_replace(NativeCanvas::Accepted);
        }
    }
    #[tokio::test]
    async fn system_canvas_hint_is_rechecked_on_the_init_socket() {
        use std::sync::atomic::AtomicBool;
        use tokio::net::TcpListener;

        let valid = Arc::new(AtomicBool::new(true));
        let guard = valid.clone();
        let mut config = cfg();
        let cached = (2736, 800);
        config.cached_system_canvas = Some(SystemCanvasHint {
            size: cached,
            is_current: Arc::new(move || guard.load(Ordering::Acquire)),
        });
        let requested = DisplayRequest::new(ReceiverDisplay::default());
        let state = Arc::new(Mutex::new(Session::new(config.dialect)));
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let (_, mut writer) = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap().into_split();
        let (mut peer, _) = listener.accept().await.unwrap();

        for (still_current, live, expected) in [
            (true, (0, 0), cached),
            (false, (0, 0), (1280, 720)),
            (false, (1920, 1080), (1920, 1080)),
        ] {
            valid.store(still_current, Ordering::Release);
            requested.send_replace(ReceiverDisplay { size: live, ..Default::default() });
            assert!(write_display_init(&mut writer, CMD_VIDEO_ENCODER_INIT, &requested, &config, &state).await.unwrap());
            let canvas = canvas_for_receiver(expected.0, expected.1);
            let expected_frame = build_cmd_frame(CMD_VIDEO_ENCODER_INIT, &proto_encoder_info_payload(canvas.0, canvas.1, 30));
            let mut actual = vec![0; expected_frame.len()];
            peer.read_exact(&mut actual).await.unwrap();
            assert_eq!(actual, expected_frame);
            assert_eq!(state.lock().init_canvas, Some(canvas));
        }
    }
    #[tokio::test]
    async fn system_plain_early_audio_format_and_reconfiguration_pcm_survive_video_epochs() {
        use tokio::net::TcpListener;
        for (kind,init,data,stop,tts) in [(MediaKind::Media,MEDIA_INIT,MEDIA_DATA,MEDIA_STOP,false),(MediaKind::Tts,TTS_INIT,TTS_DATA,TTS_STOP,true)] {
            let listener=TcpListener::bind("127.0.0.1:0").await.unwrap();
            let stream=TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let (mut peer,_)=listener.accept().await.unwrap();
            let mut session=Session::new(cfg().dialect);
            session.receive(CMD_MD_INFO,&[],&cfg()).unwrap();session.receive(CMD_VERSION_MATCH_STATUS,&[8,1],&cfg()).unwrap();
            let state=Arc::new(Mutex::new(session));let (tx,mut rx)=mpsc::unbounded_channel();
            let task=tokio::spawn(handle_media_client(stream,tx,kind,"audio-test",Some(state.clone()),Arc::default(),None,None));
            peer.write_all(&build_media_frame(init,0,&[8,128,247,2,16,1])).await.unwrap(); // 48000/mono
            if !tts { assert!(matches!(rx.recv().await, Some(CarLifeEvent::MediaTransportState { active: true, .. }))); }
            assert!(matches!(tokio::time::timeout(Duration::from_secs(1),rx.recv()).await.unwrap(),
                Some(CarLifeEvent::AudioInit{lane:_,tts:t,rate:48000,channels:1}) if t==tts));
            { let mut s=state.lock();s.receive(0x10022,&[],&cfg()).unwrap();s.receive(CMD_VIDEO_ENCODER_INIT_DONE,&proto_encoder_info_payload(1280,720,30),&cfg()).unwrap();
                s.reconfigure(ReceiverDisplay::default(),&cfg()).unwrap(); }
            peer.write_all(&build_media_frame(data,0,&[1,0,2,0])).await.unwrap();
            assert!(matches!(tokio::time::timeout(Duration::from_secs(1),rx.recv()).await.unwrap(),
                Some(CarLifeEvent::AudioData{tts:t,rate:48000,channels:1,data,..}) if t==tts && data==[1,0,2,0]));
            peer.write_all(&build_media_frame(stop,0,&[])).await.unwrap();
            assert!(matches!(tokio::time::timeout(Duration::from_secs(1),rx.recv()).await.unwrap(),
                Some(CarLifeEvent::AudioStop{tts:t,..}) if t==tts));
            task.abort();let _=task.await;
        }
    }
    #[tokio::test]
    async fn system_plain_encoder_epoch_cancels_touch_and_new_down_stays_down() {
        use tokio::net::TcpListener;
        let cfg=cfg();let mut session=Session::new(cfg.dialect);
        session.receive(CMD_MD_INFO,&[],&cfg).unwrap();session.receive(CMD_VERSION_MATCH_STATUS,&[8,1],&cfg).unwrap();
        session.receive(0x10022,&[],&cfg).unwrap();session.receive(CMD_VIDEO_ENCODER_INIT_DONE,&proto_encoder_info_payload(1280,720,30),&cfg).unwrap();
        let state=Arc::new(Mutex::new(session));
        let listener=TcpListener::bind("127.0.0.1:0").await.unwrap();
        let stream=TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();let (mut peer,_)=listener.accept().await.unwrap();
        let queue=Arc::new(Mutex::new(Vec::new()));let cancel=Arc::new(Notify::new());
        let writer=tokio::spawn(control(stream,queue.clone(),state.clone(),cancel.clone()));
        let touch=|action,size,x| QueuedControl{dialer_guard: None, track_owner:None,bytes:Vec::new(),expires:None,touch:Some(QueuedTouch::Report(
            crate::airplay::TouchInput{action,x,y:20,pointers:Vec::new(),mapped_size:None,grant:None},size))};
        queue.lock().push(touch(TOUCH_DOWN,(1280,720),10));assert_eq!(next_frame(&mut peer).await.0,0x68002);
        state.lock().reconfigure(ReceiverDisplay{size:(1600,600),confirmed:true,max_fps:None,preserve_source_canvas:false},&cfg).unwrap();
        queue.lock().push(touch(TOUCH_UP,(1280,720),10));
        let (id,body)=next_frame(&mut peer).await;assert_eq!(id,0x68001);assert_eq!(first_int(&body,1),Some(3));
        {let mut s=state.lock();s.receive(0x10022,&[],&cfg).unwrap();s.receive(CMD_VIDEO_ENCODER_INIT_DONE,&proto_encoder_info_payload(1600,600,30),&cfg).unwrap();}
        queue.lock().push(touch(TOUCH_DOWN,(1280,720),10)); // stale old-canvas report
        queue.lock().push(touch(TOUCH_DOWN,(1600,600),100));
        let (id,body)=next_frame(&mut peer).await;assert_eq!(id,0x68002);assert_eq!(first_int(&body,1),Some(100));
        cancel.notify_one();writer.await.unwrap();
    }
    #[test]
    fn system_plain_module_control_preserves_idle_voice_and_ignores_malformed_lists() {
        let cfg=cfg();let mut s=Session::new(cfg.dialect);
        let list=vec![8,4,18,4,8,1,16,0,18,4,8,4,16,0,18,4,8,6,16,0,18,4,8,2,16,1];
        assert_eq!(s.receive(0x10026,&list,&cfg).unwrap(),
            vec![(0x18028,vec![8,2,18,4,8,1,16,1,18,4,8,2,16,1])]);
        for invalid in [&[18,255][..],&[18,4,8,1,16][..],&[8,1,18,2,8,1][..],&[18,4,8,99,16,0][..]] {
            assert!(s.receive(0x10026,invalid,&cfg).unwrap().is_empty());
        }
        let mut legacy=Session::default();
        assert!(legacy.receive(0x10026,&list,&cfg).unwrap().is_empty());
    }
    #[test]
    fn system_plain_features_use_frame_interval_and_current_hu_identity() {
        let cfg=cfg();let mut s=Session::new(cfg.dialect);
        s.receive(CMD_MD_INFO,&[],&cfg).unwrap();
        let actions=s.receive(CMD_VERSION_MATCH_STATUS,&[8,1],&cfg).unwrap();
        let feature=&actions.iter().find(|(id,_)|*id==CMD_HU_FEATURE_CONFIG_RESPONSE).unwrap().1;
        let mut interval=Vec::new();proto::string(&mut interval,1,"I_FRAME_INTERVAL");proto::varint(&mut interval,2,20);
        assert!(feature.windows(interval.len()).any(|part|part==interval));
        assert_eq!(first_int(feature,3),Some(0));
        assert_eq!(pb_first_string(feature,4).as_deref(),Some("Actual receiver"));
        assert_eq!(pb_first_string(feature,5).as_deref(),Some("00:11:22:33:44:55"));
    }
    #[test]
    fn system_plain_version_first_sends_clear_wifi_features_and_hu_info_once() {
        let cfg=cfg();let mut s=Session::new(cfg.dialect);
        assert!(!s.navigation_ready());
        s.receive(CMD_VERSION_MATCH_STATUS,&[8,1],&cfg).unwrap();
        let actions=s.receive(CMD_MD_INFO,&[],&cfg).unwrap();
        let features=&actions.iter().find(|(id,_)|*id==CMD_HU_FEATURE_CONFIG_RESPONSE).unwrap().1;
        for entry in [vec![10,18,b'C',b'O',b'N',b'T',b'E',b'N',b'T',b'_',b'E',b'N',b'C',b'R',b'Y',b'P',b'T',b'I',b'O',b'N',16,0],
            vec![10,12,b'C',b'O',b'N',b'N',b'E',b'C',b'T',b'_',b'T',b'Y',b'P',b'E',16,5]] {
            assert!(features.windows(entry.len()).any(|part| part==entry));
        }
        assert!(s.receive(CMD_MD_INFO,&[],&cfg).unwrap().is_empty());
        assert!(s.receive(CMD_MD_FEATURE_CONFIG_REQUEST,&[],&cfg).unwrap().is_empty());
        assert!(s.receive(CMD_MD_AES_SEED,&[],&cfg).is_err());
        assert!(s.receive(CMD_MD_ENCRYPT_READY,&[],&cfg).is_err());
        assert!(!s.navigation_ready());
    }
    #[tokio::test(start_paused=true)]
    async fn system_plain_feature_deadline_does_not_need_incoming_traffic() {
        let cfg=cfg();let mut s=Session::new(cfg.dialect);
        s.receive(CMD_VERSION_MATCH_STATUS,&[8,1],&cfg).unwrap();
        s.receive(CMD_MD_INFO,&[],&cfg).unwrap();
        tokio::time::advance(Duration::from_millis(1999)).await;
        assert!(s.receive(u32::MAX,&[],&cfg).unwrap().is_empty());
        tokio::time::advance(Duration::from_millis(1)).await;
        assert_eq!(s.receive(u32::MAX,&[],&cfg).unwrap()[0].0,CMD_VIDEO_ENCODER_INIT);
        assert!(s.feature_timeout().is_none());
        assert!(s.receive(0x10022,&[],&cfg).unwrap().is_empty());
    }
    #[test]
    fn system_plain_confirmed_navigation_survives_video_reconfiguration() {
        let cfg=cfg();let mut s=Session::new(cfg.dialect);
        s.receive(CMD_MD_INFO,&[],&cfg).unwrap();
        s.receive(CMD_VERSION_MATCH_STATUS,&[8,1],&cfg).unwrap();
        s.receive(0x10022,&[],&cfg).unwrap();
        s.receive(CMD_VIDEO_ENCODER_INIT_DONE,&proto_encoder_info_payload(1280,720,30),&cfg).unwrap();
        let accepted=vec![8,1,18,4,8,1,16,1];
        assert_eq!(s.receive(0x10044,&accepted,&cfg).unwrap(),vec![(0x18045,accepted.clone())]);
        s.reconfigure(ReceiverDisplay{size:(1600,600),confirmed:true,max_fps:None,preserve_source_canvas:false},&cfg).unwrap();
        s.receive(0x10022,&[],&cfg).unwrap();
        let actions=s.receive(CMD_VIDEO_ENCODER_INIT_DONE,&proto_encoder_info_payload(1600,600,30),&cfg).unwrap();
        assert_eq!(actions,vec![(CMD_VIDEO_ENCODER_START,vec![])]);
        assert!(s.receive(0x10044,&accepted,&cfg).unwrap().is_empty());
        assert!(Session::new(cfg.dialect).receive(0x10044,&accepted,&cfg).unwrap().is_empty());
    }

    #[test]
    fn system_plain_gps_without_subscription_survives_video_reconfiguration() {
        let cfg=cfg();let mut s=Session::new(cfg.dialect);
        assert!(!s.vehicle_gps_ready());
        s.receive(CMD_MD_INFO,&[],&cfg).unwrap();
        s.receive(CMD_VERSION_MATCH_STATUS,&[8,1],&cfg).unwrap();
        s.receive(0x10022,&[],&cfg).unwrap();
        assert!(!s.vehicle_gps_ready());
        s.receive(CMD_VIDEO_ENCODER_INIT_DONE,&proto_encoder_info_payload(1280,720,30),&cfg).unwrap();
        assert!(s.vehicle_gps_ready(), "public System GPS must not wait for private MD subscription");
        s.receive(0x10034,&[8,0],&cfg).unwrap();
        assert!(s.vehicle_gps_ready());
        s.reconfigure(ReceiverDisplay{size:(1600,600),confirmed:true,max_fps:None,preserve_source_canvas:false},&cfg).unwrap();
        assert!(!s.started);
        assert!(s.vehicle_gps_ready(), "GPS must continue during video reconfiguration");
        assert!(!Session::new(cfg.dialect).vehicle_gps_ready());
    }

    #[tokio::test]
    async fn system_plain_voice_uses_current_cmd_without_ctrl_and_drops_before_ready() {
        use tokio::net::TcpListener;
        let listener=TcpListener::bind("127.0.0.1:0").await.unwrap();
        let unavailable=TcpListener::bind("127.0.0.1:0").await.unwrap();
        let absent=unavailable.local_addr().unwrap().port();drop(unavailable);
        let ports=[listener.local_addr().unwrap().port(),absent,absent,absent,absent,absent,absent];
        let stop=Arc::new(DialStop::default());
        let display=DisplayRequest::new(ReceiverDisplay::default());
        let (hub,mut events)=CarLifeHub::connect_to_ports(cfg(),"127.0.0.1".into(),ports,stop.clone(),Some(display.clone()),|_|{}).unwrap();
        let mut cmd=tokio::time::timeout(Duration::from_secs(2),listener.accept()).await.unwrap().unwrap().0;
        assert_eq!(next_frame(&mut cmd).await,(CMD_HU_PROTOCOL_VERSION,vec![8,3,16,0]));
        hub.voice_start();
        cmd.write_all(&build_cmd_frame(CMD_MD_INFO,&[])).await.unwrap();
        assert_eq!(next_frame(&mut cmd).await.0,CMD_HU_INFO);
        cmd.write_all(&build_cmd_frame(CMD_VERSION_MATCH_STATUS,&[8,1])).await.unwrap();
        assert_eq!(next_frame(&mut cmd).await.0,CMD_HU_STATISTIC_INFO);
        assert_eq!(next_frame(&mut cmd).await.0,CMD_HU_FEATURE_CONFIG_RESPONSE);
        cmd.write_all(&build_cmd_frame(0x10022,&[])).await.unwrap();
        assert_eq!(next_frame(&mut cmd).await.0,CMD_VIDEO_ENCODER_INIT);
        cmd.write_all(&build_cmd_frame(CMD_VIDEO_ENCODER_INIT_DONE,&proto_encoder_info_payload(1280,720,30))).await.unwrap();
        assert_eq!(next_frame(&mut cmd).await.0,CMD_VIDEO_ENCODER_START);
        assert_eq!(next_frame(&mut cmd).await.0,0x18043);
        while !matches!(events.recv().await,Some(CarLifeEvent::Handshake)) {}
        let mut byte=[0];
        assert!(tokio::time::timeout(Duration::from_millis(100),cmd.read(&mut byte)).await.is_err(), "early voice must not replay on ready");
        hub.voice_start();hub.release_touch();
        assert_eq!(next_frame(&mut cmd).await,(0x68008,vec![8,33]));
        use crate::media_key::skip::Source;
        let engine = Arc::new(crate::shutdown::EngineShutdown::new());
        let at = std::time::Instant::now();
        assert_eq!(hub.track_key(&engine, 16, at, Source::Wifi, Some(20), Some(Arc::new(|| false))), "stale");
        assert_eq!(hub.track_key(&engine, 16, at, Source::Hid, Some(21), None), "Samsung");
        assert!(hub.finish_samsung_track(21, Some(Arc::new(|| true))));
        assert!(!hub.finish_samsung_track(21, None));
        assert_eq!(hub.track_key(&engine, 16, at, Source::Bluetooth, None, None), "mirror");
        assert_eq!(hub.track_key(&engine, 16, at, Source::Wifi, None, None), "mirror");
        assert_eq!(hub.track_key(&engine, 16, at, Source::Hid, None, None), "CMD");
        assert_eq!(hub.track_key(&engine, 15, at, Source::Hid, Some(22), None), "Samsung");
        assert!(hub.finish_samsung_track(22, Some(Arc::new(|| false))));
        assert_eq!(hub.track_key(&engine, 15, at, Source::Hid, None, None), "CMD");
        for key in [16,16,15] {
            assert_eq!(next_frame(&mut cmd).await,(0x68008,vec![8,key]));
        }
        assert!(!hub.system_voice_key(0));
        assert!(hub.system_voice_key(0x22));
        assert!(hub.system_voice_key(0x21));
        assert_eq!(next_frame(&mut cmd).await,(0x68008,vec![8,34]));
        assert_eq!(next_frame(&mut cmd).await,(0x68008,vec![8,33]));
        display.send_replace(ReceiverDisplay{size:(1600,600),max_fps:None,confirmed:true, preserve_source_canvas: false});
        assert_eq!(next_frame(&mut cmd).await.0,CMD_HU_FEATURE_CONFIG_RESPONSE);
        assert!(hub.system_voice_key(0x22), "the lease STOP must remain available during video reconfiguration");
        assert_eq!(next_frame(&mut cmd).await,(0x68008,vec![8,34]));
        drop(cmd);
        let mut new_cmd=tokio::time::timeout(Duration::from_secs(3),listener.accept()).await.unwrap().unwrap().0;
        assert_eq!(next_frame(&mut new_cmd).await.0,CMD_HU_PROTOCOL_VERSION);
        assert!(tokio::time::timeout(Duration::from_millis(100),new_cmd.read(&mut byte)).await.is_err());
        stop.cancel();
    }

    #[tokio::test]
    async fn system_plain_voice_expiry_and_session_ownership_prevent_replay() {
        use tokio::net::TcpListener;
        let cfg=cfg();
        let ready=|| {
            let mut s=Session::new(cfg.dialect);
            s.receive(CMD_MD_INFO,&[],&cfg).unwrap();
            s.receive(CMD_VERSION_MATCH_STATUS,&[8,1],&cfg).unwrap();
            s.receive(0x10022,&[],&cfg).unwrap();
            s.receive(CMD_VIDEO_ENCODER_INIT_DONE,&proto_encoder_info_payload(1280,720,30),&cfg).unwrap();
            Arc::new(Mutex::new(s))
        };
        let target=HardKeyTarget::default();
        assert!(!target.queue(0x21));
        let old=ready();target.bind(&old);assert!(target.queue(0x21));
        let old_epoch=target.epoch().unwrap();
        let new=ready();target.bind(&new);
        assert_ne!(target.epoch(),Some(old_epoch));
        assert!(!target.queue_for_epoch(old_epoch,0x22), "a previous connection's lease STOP must be rejected");
        assert!(new.lock().take_voice().is_none(), "old CMD request must not migrate to its successor");
        assert!(target.queue(0x21));
        {
            let mut s=new.lock();
            s.matched=false;
            assert!(s.take_voice().is_none(), "a queued request loses CMD readiness before it is consumed");
            assert!(!s.queue_voice(0x21));
        }
        target.clear();assert!(target.epoch().is_none());assert!(!target.queue(0x21));
        let state=ready();target.bind(&state);assert!(target.queue(0x21));
        {
            let mut s=state.lock();
            let deadline=s.voice_pending.front().unwrap().1;
            assert!(deadline<=std::time::Instant::now()+Duration::from_secs(2));
            s.voice_pending.front_mut().unwrap().1=std::time::Instant::now()-Duration::from_millis(1);
        }
        let listener=TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket=TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer,_)=listener.accept().await.unwrap();
        let (events,_rx)=mpsc::unbounded_channel();
        let task=tokio::spawn(run(socket,events,Arc::new(Mutex::new((1280,720))),
            DisplayRequest::new(ReceiverDisplay::default()),cfg,state.clone(),Arc::default(),true));
        assert_eq!(next_frame(&mut peer).await,(CMD_HU_PROTOCOL_VERSION,vec![8,3,16,0]));
        let mut byte=[0];
        assert!(tokio::time::timeout(Duration::from_millis(100),peer.read(&mut byte)).await.is_err(), "expired voice must not reach CMD");
        assert!(state.lock().voice_pending.is_empty());
        task.abort();let _=task.await;
        let mut legacy=Session::default();
        legacy.started=true;legacy.proof_ok=true;legacy.admitted=true;legacy.ready=true;
        assert!(!legacy.queue_voice(0x21), "CarWith must retain its original CTRL hard key path");
    }

    async fn source_voice_writer() -> (Shared,TcpStream,tokio::task::JoinHandle<Result<(),String>>) {
        use tokio::net::TcpListener;
        let cfg=cfg();let mut session=Session::new(cfg.dialect);
        session.receive(CMD_MD_INFO,&[],&cfg).unwrap();
        session.receive(CMD_VERSION_MATCH_STATUS,&[8,1],&cfg).unwrap();
        session.receive(0x10022,&[],&cfg).unwrap();
        session.receive(CMD_VIDEO_ENCODER_INIT_DONE,&proto_encoder_info_payload(1280,720,30),&cfg).unwrap();
        let state=Arc::new(Mutex::new(session));
        let listener=TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket=TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer,_)=listener.accept().await.unwrap();
        let (events,_rx)=mpsc::unbounded_channel();
        let task=tokio::spawn(run(socket,events,Arc::new(Mutex::new((1280,720))),
            DisplayRequest::new(ReceiverDisplay::default()),cfg,state.clone(),Arc::default(),true));
        assert_eq!(next_frame(&mut peer).await,(CMD_HU_PROTOCOL_VERSION,vec![8,3,16,0]));
        (state,peer,task)
    }

    #[tokio::test(start_paused=true)]
    async fn replacing_engine_keeps_first_plain_skip_and_drops_the_old_queue() {
        use crate::media_key::skip::Source::*;
        let (state, mut peer, task) = source_voice_writer().await;
        let target = HardKeyTarget::default();
        target.bind(&state);
        let old = Arc::new(crate::shutdown::EngineShutdown::new());
        let at = std::time::Instant::now();
        assert_eq!(target.track_key(&old, 16, at, Hid, None, |_| panic!()), "CMD");
        assert_eq!(target.track_key(&old, 15, at, Hid, None, |_| panic!()), "CMD");
        old.finish();
        let next = Arc::new(crate::shutdown::EngineShutdown::new());
        assert_eq!(target.track_key(&next, 16, std::time::Instant::now(), Wifi, None, |_| panic!()), "CMD");
        assert_eq!(next_frame(&mut peer).await, (0x68008, vec![8,16]));
        assert!(state.lock().queue_voice(0x21));
        assert_eq!(next_frame(&mut peer).await, (0x68008, vec![8,33]));
        task.abort();
    }

    #[tokio::test(start_paused=true)]
    async fn system_plain_source_voice_lease_stops_without_an_engine_actor() {
        let (state,mut peer,task)=source_voice_writer().await;
        assert!(state.lock().queue_voice(0x21));
        assert_eq!(next_frame(&mut peer).await,(0x68008,vec![8,33]));
        tokio::time::advance(Duration::from_secs(60)).await;
        assert_eq!(next_frame(&mut peer).await,(0x68008,vec![8,34]), "CMD must own the 60-second fallback after its media actor has gone");
        // A delayed old actor STOP must not create a duplicate after source fallback.
        assert!(state.lock().queue_voice(0x22));
        let mut byte=[0];
        assert!(tokio::time::timeout(Duration::from_millis(100),peer.read(&mut byte)).await.is_err());
        task.abort();let _=task.await;
    }

    #[tokio::test(start_paused=true)]
    async fn system_plain_source_voice_restart_stops_the_previous_actor_lease() {
        let (state,mut peer,task)=source_voice_writer().await;
        assert!(state.lock().queue_voice(0x21));
        assert_eq!(next_frame(&mut peer).await,(0x68008,vec![8,33]));
        // A replacement media actor has no local knowledge of this CMD's old lease.
        assert!(state.lock().queue_voice(0x21));
        assert_eq!(next_frame(&mut peer).await,(0x68008,vec![8,34]));
        assert_eq!(next_frame(&mut peer).await,(0x68008,vec![8,33]));
        assert!(state.lock().queue_voice(0x22));
        assert_eq!(next_frame(&mut peer).await,(0x68008,vec![8,34]));
        tokio::time::advance(Duration::from_secs(60)).await;
        let mut byte=[0];
        assert!(tokio::time::timeout(Duration::from_millis(100),peer.read(&mut byte)).await.is_err(), "an explicit STOP clears the source lease");
        task.abort();let _=task.await;
    }

    #[test]
    fn system_plain_queued_voice_stop_survives_video_reconfiguration() {
        let cfg=cfg();let mut s=Session::new(cfg.dialect);
        s.receive(CMD_MD_INFO,&[],&cfg).unwrap();
        s.receive(CMD_VERSION_MATCH_STATUS,&[8,1],&cfg).unwrap();
        s.receive(0x10022,&[],&cfg).unwrap();
        s.receive(CMD_VIDEO_ENCODER_INIT_DONE,&proto_encoder_info_payload(1280,720,30),&cfg).unwrap();
        assert!(s.queue_voice(0x21));assert_eq!(s.take_voice(),Some(0x21));
        assert!(s.queue_voice(0x22));
        s.reconfigure(ReceiverDisplay::default(),&cfg).unwrap();
        assert!(!s.started);
        assert_eq!(s.take_voice(),Some(0x22), "queued lease STOP belongs to CMD, not the video epoch");
        assert!(s.queue_voice(0x21));assert_eq!(s.take_voice(),Some(0x21));
        assert!(s.queue_voice(0x22));assert_eq!(s.take_voice(),Some(0x22));
    }

    #[test]
    fn system_plain_voice_queue_is_bounded_ordered_and_skips_expired_requests() {
        let cfg=cfg();let mut s=Session::new(cfg.dialect);
        s.receive(CMD_MD_INFO,&[],&cfg).unwrap();
        s.receive(CMD_VERSION_MATCH_STATUS,&[8,1],&cfg).unwrap();
        s.receive(0x10022,&[],&cfg).unwrap();
        s.receive(CMD_VIDEO_ENCODER_INIT_DONE,&proto_encoder_info_payload(1280,720,30),&cfg).unwrap();
        assert!(!s.queue_voice(0));
        for i in 0..16 { assert!(s.queue_voice(if i%2==0 {0x22} else {0x21})); }
        assert!(!s.queue_voice(0x21));
        s.voice_pending.front_mut().unwrap().1=std::time::Instant::now()-Duration::from_millis(1);
        for i in 1..16 { assert_eq!(s.take_voice(),Some(if i%2==0 {0x22} else {0x21})); }
        assert!(s.take_voice().is_none());
    }

    async fn next_frame(peer:&mut TcpStream)->(u32,Vec<u8>) {
        let mut header=[0;8];
        tokio::time::timeout(Duration::from_secs(4),peer.read_exact(&mut header)).await.unwrap().unwrap();
        let count=u16::from_be_bytes([header[0],header[1]]) as usize;
        let mut body=vec![0;count];peer.read_exact(&mut body).await.unwrap();
        (u32::from_be_bytes(header[4..8].try_into().unwrap()),body)
    }
    #[tokio::test]
    async fn system_plain_loopback_starts_on_cmd_reconnects_late_video_and_optional_eof() {
        use tokio::net::TcpListener;
        let mut listeners=Vec::new();let mut ports=[0;7];
        for port in &mut ports {
            let listener=TcpListener::bind("127.0.0.1:0").await.unwrap();
            *port=listener.local_addr().unwrap().port();listeners.push(Some(listener));
        }
        // Some OEM engines open VIDEO only after processing the CMD handshake.
        drop(listeners[1].take());
        let stop=Arc::new(DialStop::default());
        let display=DisplayRequest::new(ReceiverDisplay::default());
        let (_hub,mut events)=CarLifeHub::connect_to_ports(cfg(),"127.0.0.1".into(),ports,stop.clone(),Some(display.clone()),|_|{}).unwrap();
        let mut cmd=tokio::time::timeout(Duration::from_secs(2),listeners[0].as_ref().unwrap().accept()).await.unwrap().unwrap().0;
        assert_eq!(next_frame(&mut cmd).await,(CMD_HU_PROTOCOL_VERSION,vec![8,3,16,0]));
        assert!(matches!(events.recv().await,Some(CarLifeEvent::SourceReset{..})));
        let mut peers=Vec::new();
        for listener in &listeners[2..] {
            peers.push(tokio::time::timeout(Duration::from_secs(2),listener.as_ref().unwrap().accept()).await.unwrap().unwrap().0);
        }
        drop(peers.remove(0)); // MEDIA EOF must reconnect its own lane, preserving CMD.
        let _media_again=tokio::time::timeout(Duration::from_secs(2),listeners[2].as_ref().unwrap().accept()).await.unwrap().unwrap();
        cmd.write_all(&build_cmd_frame(CMD_MD_INFO,&[])).await.unwrap();
        assert_eq!(next_frame(&mut cmd).await.0,CMD_HU_INFO);
        cmd.write_all(&build_cmd_frame(CMD_VERSION_MATCH_STATUS,&[8,1])).await.unwrap();
        assert_eq!(next_frame(&mut cmd).await.0,CMD_HU_STATISTIC_INFO);
        assert_eq!(next_frame(&mut cmd).await.0,CMD_HU_FEATURE_CONFIG_RESPONSE);
        let wait=tokio::time::Instant::now();
        // No packet is sent by the peer: a real timer must issue INIT.
        assert_eq!(next_frame(&mut cmd).await.0,CMD_VIDEO_ENCODER_INIT);
        assert!(wait.elapsed()>=Duration::from_millis(1800));
        let video=TcpListener::bind(("127.0.0.1",ports[1])).await.unwrap();
        let video_peer=tokio::time::timeout(Duration::from_secs(2),video.accept()).await.unwrap().unwrap();
        cmd.write_all(&build_cmd_frame(CMD_VIDEO_ENCODER_INIT_DONE,&proto_encoder_info_payload(1280,720,30))).await.unwrap();
        assert_eq!(next_frame(&mut cmd).await.0,CMD_VIDEO_ENCODER_START);
        assert_eq!(next_frame(&mut cmd).await.0,0x18043);
        loop { match tokio::time::timeout(Duration::from_secs(2),events.recv()).await.unwrap().unwrap() {
            CarLifeEvent::Handshake=>break,CarLifeEvent::SourceReset{..}=>panic!("optional lane reset CMD"),_=>{}
        }}
        display.send_replace(ReceiverDisplay{size:(1600,600),max_fps:Some(24),confirmed:true, preserve_source_canvas: false});
        assert_eq!(next_frame(&mut cmd).await.0,CMD_HU_FEATURE_CONFIG_RESPONSE,
            "late display must reconfigure on the existing CMD socket");
        cmd.write_all(&build_cmd_frame(0x10022,&[])).await.unwrap();
        let (id,init)=next_frame(&mut cmd).await;assert_eq!(id,CMD_VIDEO_ENCODER_INIT);
        assert_eq!(first_int(&init,1),Some(1600));assert_eq!(first_int(&init,2),Some(600));assert_eq!(first_int(&init,3),Some(24));
        cmd.write_all(&build_cmd_frame(CMD_VIDEO_ENCODER_INIT_DONE,&init)).await.unwrap();
        assert_eq!(next_frame(&mut cmd).await.0,CMD_VIDEO_ENCODER_START);
        assert_eq!(next_frame(&mut cmd).await.0,0x18043);
        // Discard the first reconfiguration's events before observing VIDEO EOF in isolation.
        loop { match tokio::time::timeout(Duration::from_secs(2),events.recv()).await.unwrap().unwrap() {
            CarLifeEvent::Handshake=>break,CarLifeEvent::SourceReset{..}=>panic!("video reconfiguration reset CMD"),_=>{}
        }}
        drop(video_peer);
        loop { match tokio::time::timeout(Duration::from_secs(2),events.recv()).await.unwrap().unwrap() {
            CarLifeEvent::VideoTransportRetired=>break,
            CarLifeEvent::SourceReset{..} | CarLifeEvent::AudioStop{..} | CarLifeEvent::NavigationReset=>
                panic!("independent VIDEO EOF reset a separate lane"),
            _=>{}
        }}
        let _video_again=tokio::time::timeout(Duration::from_secs(2),video.accept()).await.unwrap().unwrap();
        assert_eq!(next_frame(&mut cmd).await.0,CMD_HU_FEATURE_CONFIG_RESPONSE,
            "a reconnected VIDEO lane must request a new encoder epoch over CMD");
        cmd.write_all(&build_cmd_frame(0x10022,&[])).await.unwrap();
        let (id,init)=next_frame(&mut cmd).await;assert_eq!(id,CMD_VIDEO_ENCODER_INIT);
        cmd.write_all(&build_cmd_frame(CMD_VIDEO_ENCODER_INIT_DONE,&init)).await.unwrap();
        assert_eq!(next_frame(&mut cmd).await.0,CMD_VIDEO_ENCODER_START);
        assert_eq!(next_frame(&mut cmd).await.0,0x18043);
        drop(peers.remove(2)); // CTRL EOF is observed even with no queued writes.
        let _ctrl_again=tokio::time::timeout(Duration::from_secs(2),listeners[5].as_ref().unwrap().accept()).await.unwrap().unwrap();
        cmd.write_all(&build_cmd_frame(CMD_GO_TO_DESKTOP,&[])).await.unwrap();
        loop { match tokio::time::timeout(Duration::from_secs(2),events.recv()).await.unwrap().unwrap() {
            CarLifeEvent::GoToDesktop=>break,CarLifeEvent::SourceReset{..}=>panic!("optional lane reset CMD"),_=>{}
        }}
        stop.cancel();
    }
    #[test]
    fn system_plain_accepts_md_info_before_version_without_proprietary_fields() {
        let cfg=cfg();let mut s=Session::new(cfg.dialect);
        let actions=s.receive(CMD_MD_INFO,&[],&cfg).expect("public MD_INFO may arrive first");
        assert!(actions.iter().any(|(id,_)|*id==CMD_HU_INFO));
        let hu=&actions.iter().find(|(id,_)|*id==CMD_HU_INFO).unwrap().1;
        assert_eq!(pb_first_string(hu,13).as_deref(),Some("BMW"));
        assert_eq!(pb_first_string(hu,4).as_deref(),Some("BMW"));
        assert_eq!(pb_first_string(hu,7).as_deref(),Some("ID8.5"));
        assert_eq!(pb_first_string(hu,8).as_deref(),Some("1280x720"));
        assert_eq!(pb_first_string(hu,14).as_deref(),Some("ID8.5"));
        assert!(!actions.iter().any(|(id,_)|*id==CMD_HU_AUTHEN_REQUEST));
        let actions=s.receive(CMD_VERSION_MATCH_STATUS,&[8,1],&cfg).unwrap();
        assert!(actions.iter().any(|(id,_)|*id==CMD_HU_FEATURE_CONFIG_RESPONSE));
        assert!(!s.proof_ok && !s.admitted && !s.ready && s.seed.is_none());
    }
    #[test]
    fn system_plain_ack_initializes_once_and_starts_without_fake_auth() {
        let cfg=cfg();let mut s=Session::new(cfg.dialect);
        s.receive(CMD_VERSION_MATCH_STATUS,&[8,1],&cfg).unwrap();
        s.receive(CMD_MD_INFO,&[],&cfg).unwrap();
        let actions=s.receive(0x10022,&[],&cfg).unwrap();
        assert_eq!(actions.iter().filter(|(id,_)|*id==CMD_VIDEO_ENCODER_INIT).count(),1);
        assert!(s.receive(0x10022,&[],&cfg).unwrap().is_empty());
        s.receive(CMD_VIDEO_ENCODER_INIT_DONE,&proto_encoder_info_payload(1280,720,30),&cfg).unwrap();
        assert!(s.navigation_ready());
        assert!(!s.proof_ok && !s.admitted && !s.ready && s.seed.is_none());
        assert!(s.receive(CMD_MD_RSA_KEY_REQUEST,&[],&cfg).is_err());
        assert!(s.seed.is_none());
    }
}
