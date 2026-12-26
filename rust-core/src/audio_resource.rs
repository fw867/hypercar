//! Bounded playback-start recovery; PCM arrival alone never overrides a receiver take.
use std::sync::{Arc, atomic::{AtomicBool, AtomicU64, Ordering}};
use parking_lot::Mutex;
use crate::{bplist, modes::Modes, rtsp::RtspChannel};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PlaybackIntent {
    MediaInit,
    Play(u64),
    CarLifeResume { receiver: u64, transport: u64 },
}

impl PlaybackIntent {
    pub fn play(generation: &AtomicU64) -> Self {
        Self::Play(generation.load(Ordering::Acquire))
    }
    pub fn is_current(self, generation: &AtomicU64) -> bool {
        match self {
            Self::MediaInit => true,
            Self::Play(at_enqueue) | Self::CarLifeResume { receiver: at_enqueue, .. } =>
                at_enqueue == generation.load(Ordering::Acquire),
        }
    }
}

/// One per engine. A new play never revives a request made before a pause.
/// A seek or a metadata change is not a pause.
#[derive(Default)]
pub(crate) struct PlaybackFence {
    paused_at: Mutex<Option<std::time::Instant>>,
    pub(crate) transport: AtomicU64,
}

impl PlaybackFence {
    pub(crate) fn pause(&self, at: std::time::Instant) {
        let mut last = self.paused_at.lock();
        *last = (*last).max(Some(at));
    }

    pub(crate) fn current(&self, at: std::time::Instant) -> bool {
        self.paused_at.lock().is_none_or(|pause| at > pause)
    }
}

pub struct AudioResource {
    pub receiver_audio_generation: Arc<AtomicU64>,
    pub control: Arc<RtspChannel>,
    pub modes: Arc<Mutex<Modes>>,
    pub owned: Arc<AtomicBool>,
    pub serial: Arc<tokio::sync::Mutex<()>>,
}

impl AudioResource {
    #[cfg(test)]
    pub async fn request(&self, intent: PlaybackIntent) -> bool {
        self.control.bind_modes(self.modes.clone());
        self.request_checked(intent, |_| true, None).await
    }

    pub(crate) async fn request_checked(&self, intent: PlaybackIntent,
        current_playback: impl Fn(&Modes) -> bool + Sync, mut box_written: Option<&mut bool>) -> bool {
        let user_initiated = intent != PlaybackIntent::MediaInit;
        let _serial=self.serial.lock().await;
        let audio_epoch = self.modes.lock().audio_change_epoch();
        for attempt in 0..2 {
            let proposal = {
                let current = self.modes.lock();
                // Take and this comparison share the modes lock, including after a wait for serial.
                if !intent.is_current(&self.receiver_audio_generation) {
                    crate::emit_log("AUDIO-RESOURCE: dropped superseded play before proposal");
                    return false;
                }
                if current.audio_change_epoch() != audio_epoch || !current_playback(&current) { return false; }
                current.audio_claim(user_initiated)
            };
            let Some((epoch, claim)) = proposal else {
                crate::emit_log(&format!("AUDIO-RESOURCE: playback start user={user_initiated} no claim (owned/disabled/constrained); {}", self.modes.lock().diagnostics()));
                return false;
            };
            let body = claim.declaration();
            let timeout = std::time::Duration::from_secs(3);
            let eligible = |m: &Modes| m.audio_change_epoch() == audio_epoch &&
                intent.is_current(&self.receiver_audio_generation) && current_playback(m);
            let (written, mut ack) = if box_written.is_some() {
                let (tx, rx) = tokio::sync::oneshot::channel();
                (Some(tx), Some(rx))
            } else { (None, None) };
            let result = self.control.request_modes_checked(&body, &eligible, timeout, written).await;
            if let (Some(sent), Some(rx)) = (box_written.as_deref_mut(), ack.as_mut()) { *sent = rx.try_recv().is_ok(); }
            let accepted = match result {
                Ok(reply) => {
                    let accepted = response_accepted(reply.status(), &reply.body);
                    crate::emit_log(&format!("AUDIO-RESOURCE: claim user={user_initiated} RTSP={} accepted={accepted}", reply.status()));
                    accepted
                }
                Err(error) => { crate::emit_log(&format!("AUDIO-RESOURCE: claim failed {error}")); false }
            };
            if !accepted { return false; }
            let mut current = self.modes.lock();
            let previous = *self.control.buffered_ownership.subscribe().borrow();
            // A stale 200 is not a screen-only change and must not trigger another claim.
            if !eligible(&current) { return false; }
            let committed = current.commit_audio_claim(epoch, &claim);
            // A successful local reclaim (including a fresh MEDIA_INIT) cancels a pending car Take.
            if committed { crate::emit_receiver_audio_take(false); }
            // Event dispatch may have received another take while the RTSP request was in flight.
            // Never restore a grant from an older arbitration epoch.
            if committed && user_initiated && !previous.owned && previous.lost_at.is_some() && current.audio_can_send() {
                let generation = self.control.note_main_audio_return(current.call_audio_epochs().1);
                crate::emit_log(&format!("AUDIO-RESUME: RTSP#{} return={generation} event=phone_reclaimed_main_audio monoNs={}",
                    self.control.trace_id(), crate::timing::monotonic_nanos()));
            }
            self.control.buffered_ownership.publish_with_gate(&self.owned, current.audio_can_send());
            crate::emit_log(&format!("AUDIO-RESOURCE: committed={committed} {}; receiver audibility unconfirmed", current.diagnostics()));
            // Box retries are paced by fresh PCM, with one wire write per ticket.
            if committed || box_written.is_some() || current.audio_change_epoch() != audio_epoch || attempt == 1 { return committed; }
            drop(current);
            crate::emit_log("AUDIO-RESOURCE: screen-only event superseded snapshot; retry once with latest modes");
        }
        false
    }
}

pub(crate) fn response_accepted(status: u16, body: &[u8]) -> bool {
    if status != 200 { return false; }
    if body.is_empty() { return true; }
    let Ok(value) = bplist::parse_rtsp(body) else { return false; };
    value.as_dict().is_some() && match value.get("status") {
        None => true,
        Some(status) => status.as_int() == Some(0),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::bplist::Value;
    fn receiver_take() -> Value {
        Value::dict(vec![("resources", Value::array(vec![Value::dict(vec![
            ("resourceID", Value::int(2)), ("transferType", Value::int(1)),
            ("transferPriority", Value::int(500)), ("takeConstraint", Value::int(500)),
            ("borrowConstraint", Value::int(100)),
        ])]))])
    }
    #[tokio::test]
    async fn box_counts_a_written_refusal_but_not_a_local_block() {
        use tokio::{io::{AsyncReadExt, AsyncWriteExt}, net::{TcpListener, TcpStream}};
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let (r, w) = socket.into_split();
        let (control, _) = RtspChannel::spawn(r, w, None);
        let modes = Arc::new(Mutex::new(Modes::initial()));
        assert!(modes.lock().change(&receiver_take()));
        control.bind_modes(modes.clone());
        let resource = AudioResource { control, modes, owned: Arc::default(),
            serial: Arc::default(), receiver_audio_generation: Arc::default() };
        let mut sent = false;
        assert!(!resource.request_checked(PlaybackIntent::Play(0), |m| m.box_media_allowed(false), Some(&mut sent)).await);
        assert!(!sent);
        let receiver = async {
            let mut bytes = Vec::new();
            let mut buf = [0; 4096];
            loop {
                let n = peer.read(&mut buf).await.unwrap();
                assert_ne!(n, 0);
                bytes.extend_from_slice(&buf[..n]);
                if let Some(msg) = crate::rtsp::parse_rtsp_messages(&mut bytes).unwrap().into_iter().next() {
                    assert!(msg.first_line.starts_with("POST /command "));
                    let reply = format!("RTSP/1.0 403 Forbidden\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n", msg.cseq().unwrap());
                    peer.write_all(reply.as_bytes()).await.unwrap();
                    break;
                }
            }
        };
        let (granted, ()) = tokio::time::timeout(std::time::Duration::from_secs(2), async {
            tokio::join!(resource.request_checked(PlaybackIntent::Play(0), |m| m.box_media_allowed(true), Some(&mut sent)), receiver)
        }).await.unwrap();
        assert!(sent);
        assert!(!granted);
    }

    #[tokio::test]
    async fn carlife_pause_before_commit_withdraws_a_queued_or_already_written_resume() {
        use tokio::{io::{AsyncReadExt, AsyncWriteExt}, net::{TcpListener, TcpStream}};
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let (r, w) = socket.into_split();
        let (control, _) = RtspChannel::spawn(r, w, None);
        let modes = Arc::new(Mutex::new(Modes::initial()));
        assert!(modes.lock().change(&receiver_take()));
        control.bind_modes(modes.clone());
        control.buffered_ownership.publish(false);
        let resource = AudioResource { control, modes, owned: Arc::default(),
            serial: Arc::default(), receiver_audio_generation: Arc::default() };
        let epoch = AtomicU64::new(0);
        let intent = |transport| PlaybackIntent::CarLifeResume { receiver: 0, transport };
        assert!(!resource.request_checked(intent(0), |_| false, None).await);
        for id in [0, 1] {
            let receiver = async {
                let mut data = vec![];
                let mut chunk = [0; 4096];
                loop {
                    let n = peer.read(&mut chunk).await.unwrap();
                    assert!(n > 0);
                    data.extend_from_slice(&chunk[..n]);
                    if let Some(request) = crate::rtsp::parse_rtsp_messages(&mut data).unwrap().first() {
                        if id == 0 { epoch.store(1, Ordering::Release); }
                        let reply = format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n", request.cseq().unwrap());
                        peer.write_all(reply.as_bytes()).await.unwrap();
                        break;
                    }
                }
            };
            let (granted, ()) = tokio::time::timeout(std::time::Duration::from_secs(2), async {
                tokio::join!(resource.request_checked(intent(id), |_| epoch.load(Ordering::Acquire) == id, None), receiver)
            }).await.unwrap();
            assert_eq!(granted, id == 1);
            assert_eq!(resource.modes.lock().audio_owned(), granted);
            assert_eq!(resource.owned.load(Ordering::Acquire), granted);
        }
    }

    #[tokio::test]
    async fn pause_after_write_rejects_old_card_and_init_replies_but_not_new_play() {
        use tokio::{io::{AsyncReadExt, AsyncWriteExt}, net::{TcpListener, TcpStream}};
        for intent in [PlaybackIntent::Play(0), PlaybackIntent::MediaInit] {
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let (mut peer, _) = listener.accept().await.unwrap();
            let (r, w) = socket.into_split();
            let (control, _) = RtspChannel::spawn(r, w, None);
            let modes = Arc::new(Mutex::new(Modes::box_initial()));
            control.bind_modes(modes.clone());
            control.buffered_ownership.publish(false);
            let resource = AudioResource { control, modes, owned: Arc::default(),
                serial: Arc::default(), receiver_audio_generation: Arc::default() };
            let fence = PlaybackFence::default();
            let start = std::time::Instant::now();
            for fresh in [false, true] {
                let at = if fresh { start + std::time::Duration::from_millis(1) } else { start };
                let receiver = async {
                    let mut data = vec![];
                    let mut chunk = [0; 4096];
                    loop {
                        let n = peer.read(&mut chunk).await.unwrap();
                        assert!(n > 0);
                        data.extend_from_slice(&chunk[..n]);
                        if let Some(request) = crate::rtsp::parse_rtsp_messages(&mut data).unwrap().first() {
                            if !fresh { fence.pause(start); }
                            let reply = format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n", request.cseq().unwrap());
                            peer.write_all(reply.as_bytes()).await.unwrap();
                            break;
                        }
                    }
                };
                let (granted, ()) = tokio::time::timeout(std::time::Duration::from_secs(2), async {
                    tokio::join!(resource.request_checked(intent, |_| fence.current(at), None), receiver)
                }).await.unwrap();
                assert_eq!(granted, fresh);
                assert_eq!(resource.modes.lock().audio_owned(), fresh);
                assert_eq!(resource.owned.load(Ordering::Acquire), fresh);
                assert_eq!(resource.control.buffered_ownership.subscribe().borrow().owned, fresh);
            }
        }
    }

    #[tokio::test]
    async fn retake_while_claim_waits_for_serial_drops_old_play_and_admits_new_play() {
        use tokio::{io::{AsyncReadExt, AsyncWriteExt}, net::{TcpListener, TcpStream}};
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let (r, w) = socket.into_split();
        let (control, _) = RtspChannel::spawn(r, w, None);
        let resource = AudioResource {
            control, modes: Arc::new(Mutex::new(Modes::initial())), owned: Arc::default(),
            serial: Arc::default(), receiver_audio_generation: Arc::default(),
        };
        let take = Value::dict(vec![("type", Value::str("changeModes")), ("params", receiver_take())]);
        resource.modes.lock().response(&take, &resource.receiver_audio_generation).unwrap();
        let serial = resource.serial.lock().await;
        let old_play = PlaybackIntent::play(&resource.receiver_audio_generation);
        let mut pending = Box::pin(resource.request(old_play));
        tokio::select! {
            biased;
            _ = &mut pending => panic!("claim bypassed serial"),
            _ = tokio::task::yield_now() => {}
        }
        resource.modes.lock().response(&take, &resource.receiver_audio_generation).unwrap();
        drop(serial);
        tokio::time::timeout(std::time::Duration::from_secs(1), pending).await.unwrap();
        resource.request(PlaybackIntent::MediaInit).await;
        let mut buf = [0; 4096];
        assert_eq!(peer.try_read(&mut buf).unwrap_err().kind(), std::io::ErrorKind::WouldBlock);
        assert!(!resource.owned.load(Ordering::Acquire));

        let new_play = PlaybackIntent::play(&resource.receiver_audio_generation);
        let receiver = async {
            let mut bytes = Vec::new();
            loop {
                let n = peer.read(&mut buf).await.unwrap();
                assert!(n > 0);
                bytes.extend_from_slice(&buf[..n]);
                if let Some(msg) = crate::rtsp::parse_rtsp_messages(&mut bytes).unwrap().into_iter().next() {
                    assert!(msg.first_line.starts_with("POST /command "));
                    let ok = format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n", msg.cseq().unwrap());
                    peer.write_all(ok.as_bytes()).await.unwrap();
                    break;
                }
            }
        };
        tokio::time::timeout(std::time::Duration::from_secs(1), async {
            tokio::join!(resource.request(new_play), receiver);
        }).await.unwrap();
        assert!(resource.owned.load(Ordering::Acquire));
    }

    #[tokio::test]
    async fn audio_gate_waits_for_acceptance_and_never_commits_over_a_new_receiver_take() {
        use tokio::{io::{AsyncReadExt, AsyncWriteExt}, net::{TcpListener, TcpStream}};
        for (status, retake, screen_only, previously_owned) in [
            (200, false, false, true), (403, false, false, true), (200, true, false, true),
            (200, false, true, true), (0, false, false, true), (200, false, false, false),
        ] {
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let (mut peer, _) = listener.accept().await.unwrap();
            let (r,w) = socket.into_split();
            let (control, _) = RtspChannel::spawn(r,w,None);
            let modes = Arc::new(Mutex::new(Modes::initial()));
            control.buffered_ownership.publish(previously_owned);
            assert!(modes.lock().change(&receiver_take()));
            control.buffered_ownership.publish(false);
            let owned = Arc::new(AtomicBool::new(false));
            let resource = AudioResource { receiver_audio_generation: Arc::default(), control: control.clone(), modes: modes.clone(), owned: owned.clone(), serial:Arc::new(tokio::sync::Mutex::new(())) };
            let task = tokio::spawn(async move { resource.request(PlaybackIntent::Play(0)).await });
            let mut buffer = Vec::new();
            let request = tokio::time::timeout(std::time::Duration::from_secs(1), async {
                loop {
                    let mut chunk = [0u8;4096];
                    let n = peer.read(&mut chunk).await.unwrap(); assert!(n>0);
                    buffer.extend_from_slice(&chunk[..n]);
                    if let Some(message) = crate::rtsp::parse_rtsp_messages(&mut buffer).unwrap().into_iter().next() { break message; }
                }
            }).await.unwrap();
            assert!(!owned.load(Ordering::Acquire));
            assert!(!modes.lock().audio_owned());
            assert_eq!(control.audio_unborrow_generation.load(Ordering::Acquire), 0);
            if status == 0 {
                task.await.unwrap();
                assert!(!owned.load(Ordering::Acquire));
                assert!(!modes.lock().audio_owned());
                assert_eq!(control.audio_unborrow_generation.load(Ordering::Acquire), 0);
                continue;
            }
            if retake { assert!(modes.lock().change(&receiver_take())); }
            if screen_only {
                let screen=Value::dict(vec![("resources",Value::array(vec![Value::dict(vec![
                    ("resourceID",Value::int(1)),("transferType",Value::int(3)),
                    ("transferPriority",Value::int(500)),("unborrowConstraint",Value::int(100)),
                ])]))]);
                assert!(modes.lock().change(&screen));
            }
            let response = format!("RTSP/1.0 {status} Response\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n", request.cseq().unwrap());
            peer.write_all(response.as_bytes()).await.unwrap();
            if screen_only {
                let second=tokio::time::timeout(std::time::Duration::from_secs(1),async {
                    loop {
                        let mut chunk=[0;4096];let n=peer.read(&mut chunk).await.unwrap();assert!(n>0);
                        buffer.extend_from_slice(&chunk[..n]);
                        if let Some(m)=crate::rtsp::parse_rtsp_messages(&mut buffer).unwrap().into_iter().next(){break m;}
                    }
                }).await.unwrap();
                assert!(!owned.load(Ordering::Acquire));
                let declaration=bplist::parse(&second.body).unwrap();
                let resources=declaration.get("params").unwrap().get("resources").unwrap().as_array().unwrap();
                assert_eq!(resources[0].get("entity").and_then(Value::as_int),Some(2));
                let response=format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n",second.cseq().unwrap());
                peer.write_all(response.as_bytes()).await.unwrap();
            }
            task.await.unwrap();
            assert_eq!(owned.load(Ordering::Acquire), status == 200 && !retake);
            assert_eq!(modes.lock().audio_owned(), status == 200 && !retake);
            let expected = u64::from(status == 200 && !retake && previously_owned);
            assert_eq!(control.audio_unborrow_generation.load(Ordering::Acquire), expected);
            if expected != 0 {
                let media_epoch = modes.lock().media_rebuild_epoch().unwrap();
                assert!(control.main_audio_return_is_current(expected, media_epoch));
                assert!(!control.main_audio_return_is_current(expected, media_epoch.wrapping_add(1)));
            }
            if screen_only { assert!(!modes.lock().screen_owned()); }
        }
    }
    #[test]
    fn refusal_timeout_payload_and_malformed_business_response_cannot_open_the_audio_gate() {
        assert!(response_accepted(200, &[]));
        let body = |v| bplist::encode(&Value::dict(vec![("status", v)]));
        assert!(response_accepted(200, &body(Value::int(0))));
        assert!(!response_accepted(200, &body(Value::int(1))));
        assert!(!response_accepted(200, &body(Value::str("0"))));
        assert!(!response_accepted(403, &body(Value::int(0))));
        assert!(!response_accepted(200, b"invalid"));
    }
}
