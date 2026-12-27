//! CarWith's prompt completion is an empty CMD, not an audio frame. Only the
//! owning CMD connection may answer, after VR has written real microphone PCM.
use super::*;
use std::{io, time::Instant};

pub(super) const START: u32 = 0x10071;
// Empty CMD: zero length and reserved fields, then the big-endian command ID.
const DONE: [u8; 8] = 0x18072_u64.to_be_bytes();

// Inspect only headers. A busy stream of unrelated commands (even fragmented
// payloads) must not hold the reply until the recording times out.
#[derive(PartialEq, Eq)]
enum Ahead { Clear, PartialHeader, DialogChange }

fn inspect(mut buf: &[u8]) -> Ahead {
    while !buf.is_empty() {
        let Some(header) = buf.get(4..8) else { return Ahead::PartialHeader; };
        let kind = u32::from_be_bytes(header.try_into().unwrap());
        if matches!(kind, 0x10022 | 0x10023 | CMD_MD_EXIT | CMD_VERSION_MATCH_STATUS | CMD_MD_AUTHEN_RESULT)
            || is_encryption_handshake(CarLifeDialect::CarWithEncrypted41, kind) {
            return Ahead::DialogChange;
        }
        let Some((_, _, consumed)) = cmd_frame_parts(buf) else { break; };
        buf = &buf[consumed..];
    }
    Ahead::Clear
}

pub(super) fn can_reply(buf: &[u8]) -> bool { inspect(buf) == Ahead::Clear }

#[derive(Default)]
pub(super) struct Preparation {
    pub(super) wake: Arc<Notify>,
    active: Option<Recognition>,
    closed_generation: Option<u64>,
}

struct Recognition {
    generation: u64,
    started: Instant,
    requested: Option<Instant>,
    first_vr: bool,
    sent: bool,
}

impl Preparation {
    pub(super) fn start(&mut self, mic: &crate::mic_probe::ProbeControl) {
        // WAKEUP_START can replace RECORD_END when closing a dialog. Do not
        // change capture on that message. If the user starts another dialog
        // before quiet detection, retire only the previous dialog's capture.
        if let Some(previous) = self.closed_generation.take() {
            mic.finish(previous);
        }
        mic.request(true);
        let generation = mic.generation();
        if generation & 1 == 0 {
            self.cancel("unarmed");
            return;
        }
        if self.active.as_ref().is_some_and(|r| r.generation == generation) {
            emit_log(&format!("CARWITH-MIC: RECOG_START generation={generation} duplicate; reuse capture"));
            return;
        }
        self.cancel("superseded");
        self.active = Some(Recognition {
            generation, started: Instant::now(), requested: None, first_vr: false, sent: false,
        });
        emit_log(&format!("CARWITH-MIC: RECOG_START generation={generation}; request declared car microphone"));
    }

    pub(super) fn request(&mut self, generation: u64) {
        // Never save a request for a future START. There is no ID on the wire.
        let Some(r) = self.active.as_mut().filter(|r| r.generation == generation) else {
            emit_log("CARWITH-MIC: RX 0x10071 ignored; no current recognition");
            return;
        };
        let duplicate = r.requested.is_some();
        r.requested.get_or_insert_with(Instant::now);
        emit_log(&format!("CARWITH-MIC: RX 0x10071 generation={generation} elapsedMs={} firstVr={} duplicate={duplicate} sent={}",
            r.started.elapsed().as_millis(), r.first_vr, r.sent));
    }

    pub(super) fn pending(&self) -> Option<u64> {
        self.active.as_ref().filter(|r| r.first_vr && r.requested.is_some() && !r.sent)
            .map(|r| r.generation)
    }

    pub(super) fn background(&mut self) {
        if let Some(r) = &self.active {
            self.closed_generation = Some(r.generation);
        }
        self.cancel("WAKEUP_START");
    }

    pub(super) fn cancel(&mut self, reason: &str) {
        if let Some(r) = self.active.take() {
            emit_log(&format!("CARWITH-MIC: prompt closed generation={} reason={reason} elapsedMs={} requested={} firstVr={} sent={}",
                r.generation, r.started.elapsed().as_millis(), r.requested.is_some(), r.first_vr, r.sent));
        }
    }
}

impl Session {
    pub(in crate::carlife) fn enable_mic_prepare(&mut self) {
        if self.dialect == CarLifeDialect::CarWithEncrypted41 {
            self.mic_prepare = Some(Preparation::default());
        }
    }

    pub(in crate::carlife) fn mic_first_vr_packet(&mut self, generation: u64) {
        let Some(p) = &mut self.mic_prepare else { return; };
        let Some(r) = p.active.as_mut().filter(|r| r.generation == generation && !r.first_vr) else { return; };
        r.first_vr = true;
        emit_log(&format!("CARWITH-MIC: first VR_DATA written generation={generation} elapsedMs={} prepare={}",
            r.started.elapsed().as_millis(), r.requested.is_some()));
        // If PREPARE arrives later the CMD reader will observe first_vr itself.
        if r.requested.is_some() { p.wake.notify_one(); }
    }

    pub(super) fn mic_reply(&self) -> Option<Reply> {
        let generation = self.mic_prepare.as_ref()?.pending()?;
        Some(Reply { epoch: self.voice_epoch, generation, offset: 0 })
    }

    // A phone call or engine replacement can revoke capture during backpressure.
    // Check the live generation for every nonblocking attempt, including tails.
    fn try_mic_reply(&mut self, generation: u64, cfg: &CarLifeConfig,
        write: impl FnOnce() -> io::Result<()>) -> io::Result<bool> {
        let ready = self.started && self.encrypted_ready() && self.seed.is_some();
        let Some(p) = &mut self.mic_prepare else { return Ok(false); };
        if p.pending() != Some(generation) { return Ok(false); }
        let current = cfg.microphone.as_ref().map(|mic| mic.generation_guard());
        if !ready || current.as_deref() != Some(&generation) {
            drop(current);
            p.cancel("stale");
            return Ok(false);
        }
        write()?;
        drop(current);
        p.active.as_mut().unwrap().sent = true;
        Ok(true)
    }
}

// Only the CMD actor owns this frame. Never release the writer to another
// command after a partial header, or carry its suffix to a replacement socket.
pub(super) struct Reply {
    epoch: u64,
    generation: u64,
    offset: usize,
}

impl Reply {
    pub(super) fn attempt(&mut self, state: &mut Session, cfg: &CarLifeConfig,
        mut send: impl FnMut(&[u8]) -> io::Result<usize>) -> io::Result<bool> {
        // Different sources can both start their first recording at generation 3.
        if state.voice_epoch != self.epoch { return Ok(false); }
        let sent = state.try_mic_reply(self.generation, cfg, || {
            while self.offset < DONE.len() {
                let n = send(&DONE[self.offset..])?;
                if n == 0 { return Err(io::ErrorKind::WriteZero.into()); }
                self.offset += n;
            }
            Ok(())
        })?;
        if !sent && self.offset != 0 {
            return Err(io::Error::new(io::ErrorKind::Interrupted, "retired during partial CMD"));
        }
        Ok(sent)
    }
}

pub(super) async fn write(rd: &tokio::net::tcp::OwnedReadHalf, wr: &tokio::net::tcp::OwnedWriteHalf,
    buf: &mut Vec<u8>, chunk: &mut [u8], state: &Shared, cfg: &CarLifeConfig, mut reply: Reply) -> Result<(), String> {
    let generation = reply.generation;
    let deadline = tokio::time::Instant::now() + Duration::from_millis(250);
    loop {
        if reply.offset != 0 && tokio::time::Instant::now() >= deadline {
            return Err("CarWith 0x18072 partial write timeout".into());
        }
        // Read ahead without consuming a command twice. The CMD loop parses
        // everything appended here before sending any other command.
        let count = match rd.try_read(&mut *chunk) {
            Ok(0) => return Err("CarWith command EOF".into()),
            Ok(n) => n,
            Err(e) if e.kind() == io::ErrorKind::WouldBlock => 0,
            Err(e) => return Err(format!("CarWith CMD read during 0x18072: {e}")),
        };
        buf.extend_from_slice(&chunk[..count]);
        if count == chunk.len() && reply.offset == 0 { return Ok(()); }
        match inspect(buf) {
            Ahead::Clear => {}
            _ if reply.offset == 0 => return Ok(()),
            Ahead::DialogChange => return Err("CarWith 0x18072 interrupted during partial CMD".into()),
            Ahead::PartialHeader => {
                tokio::time::timeout_at(deadline, rd.readable()).await
                    .map_err(|_| "CarWith 0x18072 pending CMD header timeout".to_string())?
                    .map_err(|e| format!("CarWith 0x18072 readable failed: {e}"))?;
                continue;
            }
        }
        let result = reply.attempt(&mut state.lock(), cfg, |bytes| wr.try_write(bytes));
        match result {
            Ok(true) => break,
            Ok(false) => return Ok(()),
            Err(e) if e.kind() == io::ErrorKind::WouldBlock => {
                // No prefix yet: let the main select drain queued cancellations.
                if reply.offset == 0 { return Ok(()); }
                tokio::time::timeout_at(deadline, wr.writable()).await
                    .map_err(|_| "CarWith 0x18072 partial write timeout".to_string())?
                    .map_err(|e| format!("CarWith 0x18072 writable failed: {e}"))?;
            }
            Err(e) => return Err(format!("CarWith 0x18072 write failed: {e}")),
        }
    }
    let s = state.lock();
    if let Some((r, requested)) = s.mic_prepare.as_ref().and_then(|p| p.active.as_ref())
        .filter(|r| r.generation == generation).and_then(|r| r.requested.map(|t| (r, t))) {
        emit_log(&format!("CARWITH-MIC: TX 0x18072 round={} generation={generation} elapsedMs={} prepareMs={}; recognition unconfirmed",
            s.diagnostic_round, r.started.elapsed().as_millis(), requested.elapsed().as_millis()));
    }
    Ok(())
}
