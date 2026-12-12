//! Output-only MainAudio alert. No Android PCM, microphone or phoneCall declaration.
use super::{AudioOut, Cleanup, Controller, MainCommand, Session, Stop, Value};
use crate::{airplay, aux_setup, bplist, mic_probe, opus_encode::OpusEncoder};
use std::sync::{Arc, atomic::{AtomicBool, Ordering}};
use std::time::Duration;
use tokio::sync::{mpsc, watch};
use tokio::time::Instant;

const OPUS: i64 = 1 << 30;
const PCM48: i64 = 1 << 15;
const PCM44: i64 = 1 << 11;

fn format(info: &Value) -> Option<i64> {
    let mask = crate::audio_formats::rows(info, 100, "alert")
        .filter_map(|(_, row)| row.get("audioOutputFormats")?.as_int().filter(|n| *n >= 0))
        .fold(0, |a, b| a | b);
    [OPUS, PCM48, PCM44].into_iter().find(|bit| mask & bit != 0)
}

pub(crate) fn supported(info: &Value) -> bool { format(info).is_some() }

fn setup(info: &Value, mask: i64, id: i64) -> Vec<u8> {
    let rate = if mask == PCM44 { 44100 } else { 48000 };
    let fields = if mask == OPUS { [rate, 16, 1, 32] } else { [rate, 16, 2, 1] };
    let mut row = vec![
        ("type", Value::int(100)), ("streamConnectionID", Value::int(id)),
        ("audioType", Value::str("alert")), ("audioFormat", Value::int(mask)),
    ];
    if let Some(ms) = airplay::output_audio_latency_ms(info, 100, "alert", fields, true) {
        row.push(("audioLatencyMs", Value::int(ms)));
    }
    if mask != OPUS {
        row.push(("spf", Value::int(crate::audio_out::SAMPLES_PER_PACKET as i64)));
    }
    bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(row)]))]))
}

// Two soft chimes every three seconds. Keep phase continuous across packet boundaries.
fn sample(frame: u32, rate: u32) -> i16 {
    let t = frame as f32 / rate as f32;
    let (t, hz) = if t < 0.34 { (t, 659.25) } else { (t - 0.34, 830.61) };
    if t >= 0.30 { return 0; }
    let gain = (t / 0.012).min(1.0) * ((0.30 - t) / 0.08).min(1.0) * (-3.0 * t).exp();
    let phase = std::f32::consts::TAU * hz * t;
    (gain * (phase.sin() + 0.22 * (2.0 * phase).sin()) * 8000.0) as i16
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ringtone_only_uses_matching_output_rows() {
        let row = |kind, role, mask| Value::dict(vec![("type", Value::int(kind)),
            ("audioType", Value::str(role)), ("audioOutputFormats", Value::int(mask))]);
        let info = |rows| Value::dict(vec![("audioFormats", Value::array(rows))]);
        assert_eq!(format(&info(vec![row(101, "alert", OPUS), row(100, "media", PCM48)])), None);
        assert_eq!(format(&info(vec![row(100, "default", OPUS), row(100, "alert", 1 << 6)])), None);
        assert_eq!(format(&info(vec![row(100, "default", PCM44), row(100, "compatibility", PCM48)])), Some(PCM44));
        assert_eq!(format(&info(vec![row(100, "alert", OPUS), row(100, "default", PCM48)])), Some(OPUS));
    }

    #[test]
    fn ringtone_soft_chimes_are_audible_with_quiet_gaps_at_both_rates() {
        for rate in [44100, 48000] {
            let peak = |a, b| (a..b).map(|i| sample(i, rate).abs()).max().unwrap();
            assert!(peak(0, rate * 3 / 10) > 4000);
            assert_eq!(peak(rate * 3 / 10, rate / 3), 0);
            assert!(peak(rate / 3, rate / 2) > 4000);
            assert_eq!(peak(rate * 2 / 3, rate * 3), 0);
        }
    }

    async fn udp_pair() -> (tokio::net::UdpSocket, std::net::UdpSocket) {
        let rx = std::net::UdpSocket::bind("127.0.0.1:0").unwrap();
        rx.set_nonblocking(true).unwrap();
        let tx = tokio::net::UdpSocket::bind("127.0.0.1:0").await.unwrap();
        tx.connect(rx.local_addr().unwrap()).await.unwrap();
        (tx, rx)
    }

    #[tokio::test(start_paused = true)]
    async fn ringtone_stall_skips_old_audio_and_reanchors_sync_without_bursting() {
        for (rate, frames) in [(48000, 960u64), (48000, 352), (44100, 352)] {
            let (data, rtp) = udp_pair().await;
            let (sync, d4) = udp_pair().await;
            let key = [9; 32];
            let mut output = AudioOut::new_pcm(data, Some(sync), key, rate);
            if frames == 960 { output.install_opus(OpusEncoder::new(rate, 960).unwrap()); }
            let mut clock = RingClock::new(&output);
            let start = clock.start;
            let origin = clock.start_ns;
            let task = tokio::spawn(async move { clock.play(&mut output).await });
            let mut packet = [0; 2048];
            // The second wake is six ms late. The third must retain its original
            // deadline. Then stall 156 ms past packet 3, as seen with WinPlay.
            let offset = |slot: u64| (slot * frames * 1_000_000_000).div_ceil(u64::from(rate));
            let stalled = offset(3) + 156_000_000;
            let current = stalled * u64::from(rate) / 1_000_000_000 / frames;
            let periodic = current + u64::from(rate).div_ceil(frames);
            let after_pause = (3 * u64::from(rate)).div_ceil(frames) + 1;
            let mut schedule = vec![(0, 2_000_000), (1, offset(1) + 6_000_000), (2, offset(2) + 2_000_000), (current, stalled)];
            schedule.extend((current + 1..=periodic).map(|slot| (slot, offset(slot) + 2_000_000)));
            // Cross both the next periodic sync and the start of the next chime.
            schedule.push((after_pause, offset(after_pause) + 2_000_000));
            for (seq, (slot, wake)) in schedule.into_iter().enumerate() {
                tokio::time::advance(Duration::from_nanos(wake) - start.elapsed()).await;
                tokio::task::yield_now().await;
                let n = rtp.recv(&mut packet).unwrap_or_else(|e| panic!("{rate}/{frames} slot={slot}: {e}"));
                let ts = slot * frames;
                assert_eq!(u16::from_be_bytes(packet[2..4].try_into().unwrap()), seq as u16);
                assert_eq!(u32::from_be_bytes(packet[4..8].try_into().unwrap()), ts as u32);
                let marked = slot == 0 || slot == current || slot == after_pause;
                assert_eq!(packet[1] & 128 != 0, marked);
                assert_eq!(&packet[n-8..n], &(seq as u64).to_le_bytes());
                let plain = crate::crypto::chacha_open(&key, &crate::crypto::nonce64(seq as u64),
                    &packet[12..n-8], &packet[4..12]).unwrap();
                if frames == 352 {
                    assert_eq!(&plain[..2], &sample(ts as u32 % (3 * rate), rate).to_be_bytes());
                }
                assert!(rtp.recv(&mut packet).is_err(), "stale packets were replayed");
                if marked || slot == periodic {
                    assert_eq!(d4.recv(&mut packet).unwrap(), 20);
                    assert_eq!(&packet[4..8], &(ts as u32).to_be_bytes());
                    assert_eq!(&packet[8..16], &crate::timing::ntp_be(origin + offset(slot)));
                    assert_eq!(&packet[16..20], &((ts + frames) as u32).to_be_bytes());
                }
                assert!(d4.recv(&mut packet).is_err());
            }
            task.abort();
            assert!(task.await.unwrap_err().is_cancelled());
        }
    }
}

// Every packet has an absolute sample position. A delayed wake must not move
// later deadlines or map an old RTP timestamp to the current D4 clock.
struct RingClock {
    start: Instant,
    start_ns: u64,
    rate: u32,
    frames: u64,
    next_frame: u64,
    sync_due: u64,
    skipped: u64,
    max_late: Duration,
}

impl RingClock {
    fn new(output: &AudioOut) -> Self {
        let start = Instant::now();
        Self {
            start, start_ns: crate::timing::monotonic_at(start.into_std()),
            rate: output.sample_rate(), frames: output.samples_per_packet() as u64,
            next_frame: 0, sync_due: 0, skipped: 0, max_late: Duration::ZERO,
        }
    }

    // Round absolute deadlines up so even fractional 44.1 kHz periods
    // map back to the correct frame when rounded down on wake.
    fn offset_ns(&self, frame: u64) -> u64 {
        (u128::from(frame) * 1_000_000_000).div_ceil(u128::from(self.rate)) as u64
    }

    fn deadline(&self) -> Instant {
        self.start + Duration::from_nanos(self.offset_ns(self.next_frame))
    }

    async fn play(&mut self, output: &mut AudioOut) -> std::io::Result<()> {
        let mut pcm = vec![0; self.frames as usize * 2];
        loop {
            tokio::time::sleep_until(self.deadline()).await;
            let now = Instant::now();
            self.max_late = self.max_late.max(now.saturating_duration_since(self.deadline()));
            let elapsed_frames = (now.duration_since(self.start).as_nanos() * u128::from(self.rate)
                / 1_000_000_000) as u64;
            let skipped = elapsed_frames.saturating_sub(self.next_frame) / self.frames * self.frames;
            let frame = self.next_frame + skipped;
            for (i, pair) in pcm.chunks_exact_mut(2).enumerate() {
                let phase = (frame + i as u64) % (3 * u64::from(self.rate));
                pair.fill(sample(phase as u32, self.rate));
            }
            // Generation itself may have been descheduled. Give cancellation
            // priority before recalculating the one live packet.
            if Instant::now() >= self.start + Duration::from_nanos(self.offset_ns(frame + self.frames)) {
                tokio::task::yield_now().await;
                continue;
            }
            if skipped > 0 {
                output.skip_source_frames(skipped);
                self.skipped += skipped / self.frames;
            }
            if skipped > 0 || frame >= self.sync_due {
                let scheduled = self.start_ns + self.offset_ns(frame);
                let _ = output.send_sync_now(scheduled).await;
                self.sync_due = frame + u64::from(self.rate);
            }
            output.send_pcm(&pcm).await?;
            self.next_frame = frame + self.frames;
        }
    }
}

struct Ring {
    session: Arc<Session>,
    stop: Arc<Stop>,
    allocated: Arc<AtomicBool>,
    commands: mpsc::UnboundedSender<MainCommand>,
    mask: i64,
}

impl Controller {
    pub(crate) fn arm_ringtone(&mut self, commands: mpsc::UnboundedSender<MainCommand>, state: watch::Receiver<i64>) {
        let Some(mask) = format(&self.session.info).filter(|_| self.session.params.enable_audio) else { return; };
        let ring = Ring {
            session: self.session.clone(), stop: self.stop.clone(), allocated: self.call_allocated.clone(),
            commands, mask,
        };
        self.tasks.push(crate::callback_context::spawn(ring.run(state)));
    }
}

impl Ring {
    async fn run(self, mut state: watch::Receiver<i64>) {
        let session = &self.session;
        let mut owner = session.control.buffered_ownership.subscribe();
        loop {
            let token = *state.borrow_and_update();
            if token > 0 {
                if !owner.borrow().owned {
                    crate::emit_log("RING: waiting for main audio grant");
                }
                let ready = async {
                    owner.wait_for(|grant| grant.owned).await.ok()?;
                    Some(self.stop.main_transition.lock().await)
                };
                let mut transition = tokio::select! {
                    biased;
                    _ = self.stop.wait() => return,
                    _ = session.control.wait_for_control_close() => return,
                    _ = state.changed() => continue,
                    guard = ready => match guard { Some(g) => g, None => return },
                };
                let granted = owner.borrow_and_update().owned;
                let mut cleanup = Cleanup::default();
                if granted && *state.borrow() == token && session.resource.modes.lock().phone_entity() == 0 {
                    let result = self.start(&state, &owner, transition.call_media_paused, &mut cleanup).await;
                    if let Err(error) = result { crate::emit_log(&format!("RING: {error}")); }
                }
                if cleanup.retire_pending_media(session).await.is_err() {
                    session.control.close();
                    return;
                }
                let restore = cleanup.restore;
                if restore { transition.call_media_paused = true; }
                drop(transition);
                if restore {
                    // Leave the slot free for a pending telephony offer. HFP and failed
                    // offers have no native handoff, so keep the wait bounded.
                    let mut next = state.clone();
                    let answered = *next.borrow_and_update() == -1;
                    if answered && session.params.call_audio_enabled {
                        tokio::select! {
                            _ = self.stop.wait() => return,
                            _ = session.control.wait_for_control_close() => return,
                            _ = next.changed() => (),
                            _ = tokio::time::sleep(Duration::from_millis(1500)) => (),
                        }
                    }
                    self.stop.call_media_restore.notify_one();
                }
            }
            tokio::select! {
                _ = self.stop.wait() => return,
                _ = session.control.wait_for_control_close() => return,
                changed = state.changed() => if changed.is_err() { return; },
            }
        }
    }

    async fn start(&self, state: &watch::Receiver<i64>, owner: &watch::Receiver<crate::buffered_ownership::Ownership>,
        paused: bool, cleanup: &mut Cleanup) -> Result<(), String> {
        let session = &self.session;
        let control = &session.control;
        let params = &session.params;
        let encoder = (self.mask == OPUS).then(|| OpusEncoder::new(48000, 960))
            .transpose().map_err(|e| e.to_string())?;
        if paused { cleanup.restore = true; }
        else { session.pause_main(&self.commands, cleanup, false).await?; }
        let id = airplay::random_positive_i64();
        let mut calls = state.clone();
        let mut grants = owner.clone();
        let end = async {
            tokio::select! {
                _ = self.stop.wait() => (),
                _ = calls.changed() => (),
                _ = grants.changed() => (),
                _ = control.wait_for_control_close() => (),
            }
        };
        tokio::pin!(end);
        let check = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
            let call = state.borrow();
            let grant = owner.borrow();
            if call.has_changed() || grant.has_changed() || !grant.owned || self.stop.requested.load(Ordering::Acquire) {
                return None;
            }
            let result = control.while_session_live(write);
            if matches!(result, Some(Ok(n)) if n > 0) { self.allocated.store(true, Ordering::Release); }
            result
        };
        let uri = crate::rtsp_uri::audio_uri(&params.car_ip, params.airplay_port);
        let (reply, written) = control.request_plist_until("SETUP", &uri, &setup(&session.info, self.mask, id),
            Duration::from_secs(2), &check, end.as_mut(), None).await;
        if !written { return Ok(()); }
        // Only a clean refusal proves there is no remote allocation to retire.
        if reply.as_ref().is_ok_and(aux_setup::format_rejected) {
            self.allocated.store(false, Ordering::Release);
            return Err("alert format rejected; restoring media".into());
        }
        let result = async {
            let reply = match reply {
                Err(crate::rtsp::RequestError::Withdrawn) => return Ok(()),
                other => other.map_err(|e| e.to_string())?,
            };
            let (data, sync) = aux_setup::output_response(&reply, 100, "alert", self.mask, id)?;
            let socket = |port| session.factory.open_udp(&params.car_ip, port).ok_or("alert socket unavailable");
            let data = socket(data)?;
            let sync = sync.map(socket).transpose()?;
            crate::traffic_qos::configure_audio(&data, "alert_rtp", true, control.trace_id(), id);
            let key = airplay::stream_key(&session.shared, id as u64);
            let mut output = AudioOut::new_pcm(data, sync, key, if self.mask == PCM44 { 44100 } else { 48000 });
            if let Some(encoder) = encoder { output.install_opus(encoder); }
            output.set_ownership(session.resource.owned.clone());
            output.track_rtp_ownership(&control.buffered_ownership);
            control.udp_media.set(100, true);
            crate::emit_log(&format!("RING: type=100 audioType=alert stream={id} format={:#x}", self.mask));
            let mut clock = RingClock::new(&output);
            let played = tokio::select! {
                biased;
                _ = end.as_mut() => Ok(()),
                result = clock.play(&mut output) => result.map_err(|e| e.to_string()),
            };
            crate::emit_log(&format!("RING: stream={id} elapsedMs={} rtpPackets={} skippedPackets={} maxLateUs={}",
                clock.start.elapsed().as_millis(), output.packets_sent(), clock.skipped, clock.max_late.as_micros()));
            played
        }.await;
        control.udp_media.set(100, false);
        for _ in 0..2 {
            if control.is_closed() { break; }
            let ack = control.request("TEARDOWN", "/", &mic_probe::teardown(100, id),
                "application/x-apple-binary-plist", &[], Duration::from_secs(1)).await;
            if ack.is_ok_and(|r| mic_probe::audio_teardown_ack(&r, 100, id, "alert").is_ok()) {
                self.allocated.store(false, Ordering::Release);
                crate::emit_log(&format!("RING: retired stream={id}"));
                return result;
            }
        }
        control.close();
        Err("alert cleanup unconfirmed, closing session before slot reuse".into())
    }
}
