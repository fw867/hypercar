//! #401: keep the main slot free until the first audible MEDIA packet.
use super::{Controller, Input, MainAudioTransition, MainCommand, Session, Stop, wait_for_main_command};
use crate::{
    airplay::{self, AudioCodec},
    audio_out::AudioOut,
    audio_resource::{AudioResource, PlaybackIntent},
    engine::BoxMedia,
};
use parking_lot::Mutex;
use std::{sync::{Arc, atomic::Ordering}, time::Instant};
use tokio::sync::{mpsc, oneshot};

// Keep the receiver slot reserved until the audio pump accepts the command.
// A successful RTSP response alone cannot make this sender live.
struct Allocation {
    session: Arc<Session>,
    stop: Arc<Stop>,
    state: Arc<Mutex<BoxMedia>>,
    codec: AudioCodec,
    output: Mutex<Option<AudioOut>>,
}

pub(crate) struct Install {
    allocation: Arc<Allocation>,
    at: Instant,
    reply: oneshot::Sender<u64>,
}

impl Install {
    pub(crate) fn accept(self, input: &Input) -> Option<AudioOut> {
        let Self { allocation, at, reply } = self;
        let Allocation { session, stop, state, codec, output } = &*allocation;
        if reply.is_closed() { return None; }
        let mut modes = session.resource.modes.lock();
        let state = state.lock();
        if !modes.audio_can_send() || !state.eligible(at, input, &modes) { return None; }
        let mut current = session.media_codec.lock();
        let mut pipeline = session.params.pipeline.lock();
        let _playback = input.flush_playback_guard(state.playback_at(at)?)?;
        if current.is_some() || stop.requested.load(Ordering::Acquire) { return None; }
        session.control.while_session_live(|| {
            let mut slot = output.lock();
            let sender = slot.as_ref()?;
            // A timeout closes the reply before the controller retires the allocation.
            // Capture this return under the modes lock; sampling after the ACK
            // could swallow a separate Take/return that follows installation.
            reply.send(session.control.audio_unborrow_generation.load(Ordering::Acquire)).ok()?;
            modes.ccnc_media_installed();
            *current = Some(*codec);
            pipeline.observe_main_sender(Some(sender));
            pipeline.audio_ready = true;
            slot.take()
        })?
    }
}

impl Allocation {
    // Only an acknowledged, never-used type 102 can be offered again. Keep
    // main_transition throughout, as for a call borrow. Nothing else may
    // replace this slot between the new modes claim and the pump's ACK.
    async fn handoff(
        self: &Arc<Self>, at: &mut Instant, transition: &mut MainAudioTransition,
        input: &Input, resource: &AudioResource,
        requests: &mut mpsc::Receiver<(PlaybackIntent, Instant)>,
        commands: &mpsc::UnboundedSender<MainCommand>,
    ) -> bool {
        let live = || !self.stop.requested.load(Ordering::Acquire) && self.session.control.session_is_live();
        loop {
            let (reply, accepted) = oneshot::channel();
            let install = Install { allocation: self.clone(), at: *at, reply };
            if commands.send(MainCommand::InstallCcnc(install)).is_err() { return false; }
            if let Some(generation) = wait_for_main_command(accepted).await {
                // The deferred installation already satisfies this return. A
                // queued rebuild_on_unborrow must not issue another type 102.
                transition.restored_unborrow_generation = generation;
                return true;
            }
            if self.codec.stream_type() != 102 || !live() { return false; }

            // A pause or Take without new audible PCM must still retire the slot.
            // The old command's reply channel is closed, even if it is still queued.
            let mut next = None;
            while let Ok(ticket) = requests.try_recv() { next = Some(ticket); }
            let Some((claim @ PlaybackIntent::Play(_), fresh)) = next else { return false; };
            *at = fresh;
            let eligible = |m: &crate::modes::Modes| live() && self.state.lock().eligible(fresh, input, m);
            let owned = {
                let modes = resource.modes.lock();
                if !eligible(&modes) { return false; }
                modes.audio_can_send()
            };
            if !owned {
                let mut written = false;
                let granted = tokio::select! {
                    biased;
                    _ = self.stop.wait() => return false,
                    result = resource.request_checked(claim, &eligible, Some(&mut written)) => result,
                };
                if !granted { return false; }
            }
            let modes = resource.modes.lock();
            if !modes.audio_can_send() || !eligible(&modes) { return false; }
            crate::emit_log(&format!("HYUNDAI-CCNC: RTSP#{} fresh MEDIA reuses uninstalled type 102 after grant",
                self.session.control.trace_id()));
        }
    }
}

impl Controller {
    pub(crate) fn arm_ccnc(&mut self, resource: AudioResource, state: Arc<Mutex<BoxMedia>>,
        mut requests: mpsc::Receiver<(PlaybackIntent, Instant)>, input: Arc<Input>,
        commands: mpsc::UnboundedSender<MainCommand>) {
        let session = self.session.clone();
        let stop = self.stop.clone();
        let rtsp = session.control.trace_id();
        let candidates = session.params.ccnc_media_candidates(&session.info);
        if candidates.is_empty() {
            crate::emit_log(&format!("HYUNDAI-CCNC: RTSP#{rtsp} no declared main media format"));
            return;
        }
        self.tasks.push(crate::callback_context::spawn(async move {
            loop {
                let first = tokio::select! {
                    biased;
                    _ = stop.wait() => return,
                    request = requests.recv() => match request { Some(request) => request, None => return },
                };
                // Validate freshness against the last audible PCM, not the enqueue
                // time. The first new packet may wait behind a stale TEARDOWN.
                let (claim @ PlaybackIntent::Play(_), at) = first else { continue; };
                let live = || !stop.requested.load(Ordering::Acquire) && session.control.session_is_live();
                let eligible = |m: &crate::modes::Modes| live() && state.lock().eligible(at, &input, m);
                let mut written = false;
                let owned = {
                    let modes = resource.modes.lock();
                    if !eligible(&modes) {
                        state.lock().complete(at, false, false, Instant::now());
                        continue;
                    }
                    modes.audio_can_send()
                };
                let granted = owned || tokio::select! {
                    biased;
                    _ = stop.wait() => return,
                    result = resource.request_checked(claim, &eligible, Some(&mut written)) => result,
                };
                let mut installed = false;
                let mut completed_at = at;
                if granted {
                    // Defer reserving the shared slot until the initial grant.
                    let mut transition = tokio::select! {
                        _ = stop.wait() => return,
                        guard = stop.main_transition.lock() => guard,
                    };
                    let valid = |m: &crate::modes::Modes| m.audio_can_send() && eligible(m);
                    if !transition.call_media_paused && valid(&resource.modes.lock()) {
                        installed = session.media_codec.lock().is_some();
                        if !installed {
                            for &codec in &candidates {
                                if !valid(&resource.modes.lock()) { break; }
                                written = true;
                                crate::emit_log(&format!("HYUNDAI-CCNC: RTSP#{rtsp} audible MEDIA grant -> SETUP {codec:?} ageMs={}", at.elapsed().as_millis()));
                                // If shutdown interrupts the exchange, final session TEARDOWN
                                // still needs to cover the possibly allocated receiver slot.
                                stop.ccnc_pending_setup.store(codec.stream_type() as u8, Ordering::Release);
                                let output = tokio::select! {
                                    biased;
                                    _ = stop.wait() => return,
                                    result = airplay::negotiate_audio(&session.control, &session.factory,
                                        Some(&session.shared), &session.params, false, &session.info, codec) => result,
                                };
                                let Some(mut output) = output else {
                                    stop.ccnc_pending_setup.store(0, Ordering::Release);
                                    continue;
                                };
                                output.set_ownership(resource.owned.clone());
                                if valid(&resource.modes.lock()) {
                                    let allocation = Arc::new(Allocation {
                                        session: session.clone(), stop: stop.clone(), state: state.clone(),
                                        codec, output: Mutex::new(Some(output)),
                                    });
                                    installed = allocation.handoff(&mut completed_at, &mut transition,
                                        &input, &resource, &mut requests, &commands).await;
                                    // Detach a timed-out command before any wire cleanup.
                                    if !installed { allocation.output.lock().take(); }
                                }
                                if !installed {
                                    // A stop, track change or receiver Take won during SETUP.
                                    // Retire our allocation before another user can enter the slot.
                                    let result = if codec.stream_type() == 102 {
                                        airplay::retire_realtime_aac(&session.control).await
                                    } else {
                                        airplay::retire_realtime_pcm(&session.control).await
                                    };
                                    crate::emit_log(&format!("HYUNDAI-CCNC: RTSP#{rtsp} stale {codec:?} SETUP retired={result:?}"));
                                }
                                stop.ccnc_pending_setup.store(0, Ordering::Release);
                                break;
                            }
                        }
                    }
                }
                state.lock().complete(completed_at, written, installed, Instant::now());
                if installed { input.media_granted(); }
                if granted || written {
                    crate::emit_log(&format!("HYUNDAI-CCNC: RTSP#{rtsp} granted={granted} installed={installed} {}", resource.modes.lock().diagnostics()));
                }
            }
        }));
    }
}
