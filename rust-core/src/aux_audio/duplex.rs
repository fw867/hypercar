//! CarWith VR playback on the already-granted type 100 recognition stream.
use super::{index, Input, InputFormat, Kind, Route, SpeechResource};
use crate::{audio_out, modes::SpeechLease, opus_encode::OpusEncoder};
use std::{io, net::SocketAddr, sync::atomic::{AtomicBool, Ordering}};
use tokio::{net::UdpSocket, sync::watch};

const INPUT_SAMPLES: usize = 960 * 2; // 20 ms of the existing 48 kHz stereo speech lane

// Bind at VR INIT, before the async microphone task can wait for main audio.
// A declared independent input keeps its ordinary speaker until confirmed fallback.
pub(super) struct Binding {
    probe: std::sync::Arc<super::ProbeControl>,
    prefer_independent: bool,
    independent_reply: bool,
    fallback: tokio::sync::watch::Sender<u64>,
}

impl Binding {
    pub(super) fn new(probe: std::sync::Arc<super::ProbeControl>, prefer_independent: bool, independent_reply: bool) -> Self {
        Self { probe, prefer_independent, independent_reply, fallback: Default::default() }
    }

    pub(super) fn use_shared(&self, generation: u64) {
        self.fallback.send_replace(generation);
    }

    pub(super) fn uses_shared(&self, generation: u64) -> bool {
        generation != 0 && *self.fallback.borrow() == generation
    }

    pub(super) async fn wait_for_shared(&self, generation: u64) {
        let mut rx = self.fallback.subscribe();
        let _ = rx.wait_for(|&id| id == generation).await;
    }

    pub(super) fn while_current<T>(&self, id: u64, split: bool, write: impl FnOnce() -> T) -> Option<T> {
        let current = self.probe.generation_guard();
        if *current != id && *current != id.wrapping_add(1) { return None; }
        let shared = self.fallback.borrow();
        if split && id != 0 && *shared == id { return None; }
        Some(write())
    }

    pub(super) fn superseded(&self, id: u64) -> bool {
        let current = self.probe.generation();
        current != id && current != id.wrapping_add(1)
    }

    pub(super) fn bind(&self, lane: &mut super::Pending, source: Option<u64>) {
        let current = self.probe.generation();
        let observed = source.unwrap_or(current);
        if observed == 0 {
            // An unsolicited reply before the first START also expires on wake.
            if self.independent_reply { lane.recognition = Some(0); }
            return;
        }
        // A response can start after MIC_RECORD_END. Play it normally, but
        // it still belongs to the preceding turn when another START arrives.
        let id = if observed & 1 == 0 { observed - 1 } else { observed };
        if self.prefer_independent && !self.uses_shared(id) {
            if self.independent_reply { lane.recognition = Some(id); }
            return;
        }
        lane.recognition = Some(id);
        lane.duplex = observed == id && current == id;
    }
}

// Called even when recognition was superseded before grant or media pause.
// Never retire a newer INIT, and only return an unsent tail on normal release.
pub(super) fn release(input: &Input, expected: Option<u64>, cancel: bool) {
    let Some(binding) = input.speech_capture.get() else { return; };
    let mut lane = input.lanes[index(Kind::Speech)].lock();
    let Some(id) = lane.recognition else { return; };
    if !lane.duplex || expected.is_some_and(|old| old != id) { return; }
    if !cancel && binding.probe.generation() == id { return; }
    lane.duplex = false;
    if cancel || binding.superseded(id) {
        lane.failed = Some(Route::Drop);
        lane.samples.clear();
        lane.remain.clear();
    } else if !lane.samples.is_empty() && input.route(Kind::Speech, &lane) == Route::Mix {
        lane.duplex_tail = true;
    }
    input.wake.notify_waiters();
}

pub(crate) struct Grant<'a> {
    pub(super) input: &'a Input,
    pub(super) generation: u64,
    pub(super) resource: &'a SpeechResource,
    pub(super) lease: &'a SpeechLease,
    pub(super) stopping: &'a AtomicBool,
}

pub(crate) struct Sender<'a> {
    grant: Grant<'a>,
    peer: SocketAddr,
    control_port: Option<u16>,
    key: [u8; 32],
    opus: Option<OpusEncoder>,
    frames: u32,
    timestamp: u32,
    packets: u64,
    epoch: Option<u64>,
    gap: bool,
    sync_sent: bool,
}

impl<'a> Sender<'a> {
    pub(crate) fn has_ready_reply(&self) -> bool {
        let lane = self.grant.input.lanes[index(Kind::Speech)].lock();
        ready(&lane, self.grant.generation)
    }

    pub(crate) fn new(grant: Grant<'a>, peer: SocketAddr, control_port: Option<u16>,
        key: [u8; 32], format: InputFormat) -> io::Result<Self> {
        // An ELD decoder does not imply a same-stream ELD encoder. Leave the
        // queued reply for release() rather than labeling PCM as AAC-ELD.
        if format.is_eld() {
            return Err(io::Error::new(io::ErrorKind::Unsupported, "AAC-ELD recognition input only"));
        }
        let rate = format.rate();
        let frames = rate / 50;
        let opus = matches!(format, InputFormat::Opus16 | InputFormat::Opus24)
            .then(|| OpusEncoder::new_call(rate, frames as usize)).transpose()?;
        Ok(Self { grant, peer, control_port, key, opus, frames, timestamp: 0, packets: 0,
            epoch: None, gap: true, sync_sent: false })
    }

    pub(crate) fn tick(&mut self, socket: &UdpSocket, capture: &watch::Receiver<u64>, generation: u64,
        periods: u32) -> io::Result<()> {
        let timestamp = if self.packets == 0 { 0 } else { self.timestamp.wrapping_add(self.frames.wrapping_mul(periods - 1)) };
        self.timestamp = timestamp.wrapping_add(self.frames);
        let input = self.grant.input;
        let speech = &input.lanes[index(Kind::Speech)];
        let mut frame = [0i16; INPUT_SAMPLES];
        let (epoch, count) = {
            let lane = speech.lock();
            if !ready(&lane, generation) {
                self.gap = true;
                return Ok(());
            }
            for (out, sample) in frame.iter_mut().zip(&lane.samples) { *out = *sample; }
            (lane.epoch, lane.samples.len().min(INPUT_SAMPLES))
        };
        let marker = self.gap || self.epoch != Some(epoch) || periods > 1;
        let payload = encode(&frame, self.frames, &mut self.opus, marker)?;
        let mut header = [0u8; 12];
        header[0] = 0x80;
        header[1] = 100 | if marker { 0x80 } else { 0 };
        header[2..4].copy_from_slice(&(self.packets as u16).to_be_bytes());
        header[4..8].copy_from_slice(&timestamp.to_be_bytes());
        let wire = audio_out::seal_audio_rtp(&self.key, self.packets, &header, &payload);
        // Commit only this exact queue head. No await, socket creation or
        // encoding under the source, capture and resource guards.
        let mut lane = speech.lock();
        if lane.epoch != epoch || lane.samples.len() < count || lane.failed.is_some()
            || !lane.samples.iter().take(count).eq(&frame[..count]) {
            self.gap = true;
            return Ok(());
        }
        let active = capture.borrow();
        if *active != generation { return Ok(()); }
        let Some(modes) = self.grant.resource.modes.try_lock() else {
            self.gap = true;
            return Ok(());
        };
        if self.grant.stopping.load(Ordering::Acquire) || !self.grant.lease.valid(&modes)
            || !self.grant.resource.owned.load(Ordering::Acquire) { self.gap = true; return Ok(()); }
        self.grant.resource.control.while_session_live(|| {
            let udp = socket2::SockRef::from(socket);
            if let Some(port) = self.control_port.filter(|_| marker || !self.sync_sent || self.packets % 50 == 0) {
                let mut peer = self.peer;
                peer.set_port(port);
                let sync = audio_out::build_sync_packet_for_frames(!self.sync_sent, timestamp,
                    crate::timing::monotonic_nanos(), self.frames);
                self.sync_sent |= udp.send_to(&sync, &peer.into()).is_ok();
            }
            udp.send_to(&wire, &self.peer.into())
        }).ok_or_else(|| io::Error::other("speech session closed"))??;
        lane.samples.drain(..count);
        self.epoch = Some(epoch);
        self.gap = false;
        self.packets += 1;
        drop(modes);
        drop(active);
        drop(lane);
        if self.packets == 1 {
            crate::emit_log(&format!("CARWITH-VR: shared type100 first reply RTP generation={} frames={} codec={} receiver_audio=unknown",
                self.grant.generation, self.frames, if self.opus.is_some() { "Opus" } else { "PCM16" }));
        }
        Ok(())
    }
}

fn ready(lane: &super::Pending, generation: u64) -> bool {
    lane.duplex && lane.recognition == Some(generation) && lane.failed.is_none() &&
        (lane.samples.len() >= INPUT_SAMPLES || (lane.ended && !lane.samples.is_empty()))
}

impl Drop for Sender<'_> {
    fn drop(&mut self) {
        crate::emit_log(&format!("CARWITH-VR: shared type100 reply packets={} generation={} receiver_audio=unknown", self.packets, self.grant.generation));
    }
}

fn encode(frame: &[i16; INPUT_SAMPLES], frames: u32, opus: &mut Option<OpusEncoder>, reset: bool) -> io::Result<Vec<u8>> {
    let mono: Vec<i16> = frame.chunks_exact(INPUT_SAMPLES / frames as usize).map(|group| {
        (group.iter().map(|s| i32::from(*s)).sum::<i32>() / group.len() as i32) as i16
    }).collect();
    if let Some(codec) = opus {
        if reset { codec.reset()?; }
        codec.encode_mono_packet(&mono)
    } else {
        Ok(mono.into_iter().flat_map(i16::to_be_bytes).collect())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn setup(input: &Input) -> std::sync::Arc<super::super::ProbeControl> {
        let probe = std::sync::Arc::new(super::super::ProbeControl::for_carwith());
        probe.arm_test();
        assert!(input.speech_capture.set(Binding::new(probe.clone(), false, false)).is_ok());
        probe
    }

    #[test]
    fn rapid_restart_invalidates_a_reply_initialized_after_stop() {
        let input = Input::default();
        let probe = setup(&input);
        probe.request(true);
        probe.request(false);
        let after = probe.generation();
        let push = || input.push(Kind::Speech, 48000, 2, &[1; 3840]);
        input.init_at(Kind::Speech, 48000, 2, Some(after));
        assert_eq!(push(), Route::Mix);
        probe.request(true);
        assert_eq!(input.speech_mix_tick(), (true, None));
        assert_eq!(push(), Route::Drop);
        input.init_at(Kind::Speech, 48000, 2, Some(after));
        assert_eq!(push(), Route::Drop);
        input.init_at(Kind::Speech, 48000, 2, Some(probe.generation()));
        assert_eq!(push(), Route::Independent);
    }

    #[test]
    fn queued_init_and_late_release_cannot_reassign_a_new_capture() {
        let input = Input::default();
        let probe = setup(&input);
        probe.request(true);
        let old = probe.generation();
        probe.request(false);
        probe.request(true);
        let current = probe.generation();
        let push = || input.push(Kind::Speech, 48000, 2, &[1; 3840]);
        input.init_at(Kind::Speech, 48000, 2, Some(old));
        assert_eq!(push(), Route::Drop);
        input.init_at(Kind::Speech, 48000, 2, Some(current));
        assert_eq!(push(), Route::Independent);
        release(&input, Some(old), true);
        assert!(ready(&input.lanes[0].lock(), current));
        assert!(!ready(&input.lanes[0].lock(), old));
        probe.request(false);
        release(&input, Some(current), false);
        probe.request(true);
        assert_eq!(input.speech_mix_tick(), (true, None));
        assert_eq!(push(), Route::Drop);
    }

    #[test]
    fn rejected_tail_speaker_preserves_the_recognition_boundary() {
        for restart in [false, true] {
            let input = Input::default();
            let probe = setup(&input);
            input.supported.store(1 << index(Kind::Speech), Ordering::Release);
            probe.request(true);
            input.init(Kind::Speech, 48000, 2);
            let push = || input.push(Kind::Speech, 48000, 2, &[1; 3840]);
            assert_eq!(push(), Route::Independent);
            probe.request(false);
            release(&input, None, false);
            let epoch = input.lanes[index(Kind::Speech)].lock().epoch;
            if restart { probe.request(true); }
            let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel();
            super::super::fallback_to_mix(&input, Kind::Speech, epoch, &tx);
            assert!(rx.try_recv().is_err(), "do not detach the tail from its VR INIT");
            if restart {
                assert_eq!(push(), Route::Drop);
                assert_eq!(input.speech_mix_tick(), (true, None));
            } else {
                assert!(input.speech_mix_tick().1.is_some_and(|tail| !tail.is_empty()));
                assert_eq!(input.speech_mix_tick(), (false, None));
                assert_eq!(push(), Route::Mix);
                probe.request(true);
                assert_eq!(input.speech_mix_tick(), (true, None));
            }
        }
    }

    #[test]
    fn type107_keeps_its_speaker_until_a_scoped_fallback() {
        let input = Input::default();
        let probe = std::sync::Arc::new(super::super::ProbeControl::for_carwith());
        probe.arm_test();
        assert!(input.speech_capture.set(Binding::new(probe.clone(), true, false)).is_ok());
        probe.request(true);
        let push = || {
            input.init(Kind::Speech, 48000, 2);
            input.push(Kind::Speech, 48000, 2, &[1; 3840])
        };
        assert_eq!(push(), Route::Mix);
        input.speech_capture.get().unwrap().use_shared(probe.generation());
        assert_eq!(push(), Route::Independent);
        probe.request(false);
        probe.request(true);
        assert_eq!(push(), Route::Mix);
    }

    #[test]
    fn duplex_tail_handoff_is_ordered_single_use_and_scoped_to_vr_init() {
        let input = Input::default();
        let probe = setup(&input);
        let push = |value: i16| input.push(Kind::Speech, 48000, 2, &value.to_le_bytes().repeat(INPUT_SAMPLES));
        input.init(Kind::Speech, 48000, 2);
        probe.request(true);
        assert_eq!(push(1), Route::Mix, "pre-existing VR must not join capture");
        assert!(!ready(&input.lanes[0].lock(), probe.generation()));
        input.init(Kind::Speech, 48000, 2);
        assert_eq!(push(2), Route::Independent);
        assert_eq!(push(3), Route::Independent);
        assert!(ready(&input.lanes[0].lock(), probe.generation()));
        input.lanes[0].lock().samples.drain(..INPUT_SAMPLES);
        probe.request(false);
        release(&input, None, false);
        assert_eq!(push(4), Route::Independent);
        let (independent, tail) = input.speech_mix_tick();
        assert!(!independent);
        let tail = tail.unwrap();
        assert_eq!(tail.len(), INPUT_SAMPLES * 2);
        assert_eq!((tail[0], tail[INPUT_SAMPLES]), (3, 4));
        assert!(input.speech_mix_tick().1.is_none());
        assert_eq!(push(5), Route::Mix);
        probe.request(true);
        input.init(Kind::Speech, 48000, 2);
        assert_eq!(push(6), Route::Independent);
        probe.request(false);
        release(&input, None, false);
        input.init(Kind::Speech, 48000, 2);
        assert!(input.speech_mix_tick().1.is_none());
    }

    #[test]
    fn cancelled_duplex_grant_discards_unplayed_pcm_until_new_init() {
        let input = Input::default();
        let probe = setup(&input);
        probe.request(true);
        input.init(Kind::Speech, 48000, 2);
        let push = || input.push(Kind::Speech, 48000, 2, &[1; 480]);
        assert_eq!(push(), Route::Independent);
        assert!(!ready(&input.lanes[0].lock(), probe.generation()));
        probe.request(false);
        release(&input, None, true);
        assert_eq!(push(), Route::Drop);
        assert!(input.speech_mix_tick().1.is_none());
        probe.request(true);
        input.init(Kind::Speech, 48000, 2);
        assert_eq!(push(), Route::Independent);
        input.stop(Kind::Speech);
        assert!(ready(&input.lanes[0].lock(), probe.generation()));
        assert_eq!(input.lanes[0].lock().samples.len(), 240);
    }
}
