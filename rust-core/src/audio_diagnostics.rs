//! Receiver feedback and retransmission of already sealed realtime main audio RTP.
use crate::{bplist::{self, Value}, buffered_ownership::Ownership, emit_log, timing::monotonic_nanos};
use parking_lot::Mutex;
use std::os::fd::AsRawFd;
use std::{collections::VecDeque, io, net::{IpAddr, SocketAddr}, sync::{Arc, Weak, atomic::{AtomicU64, Ordering}}, time::{Duration, Instant}};
use tokio::{net::UdpSocket, sync::{mpsc, watch}};

const CACHE_PACKETS: usize = 32;
const PCM_CACHE_PACKETS: usize = 72;
const CACHE_AGE: Duration = Duration::from_millis(500);
const MAX_PER_REQUEST: u16 = 16;
const MAX_PER_SECOND: u16 = 32;
const MAX_FUTILE_PER_SECOND: u16 = 8;

struct ResendBudget {
    attempts: u16,
    futile_attempts: u16,
}

impl Default for ResendBudget {
    fn default() -> Self {
        Self { attempts: MAX_PER_SECOND, futile_attempts: MAX_FUTILE_PER_SECOND }
    }
}

struct CachedRtp {
    seq: u16,
    generation: u64,
    sent_at: Instant,
    wire: Vec<u8>,
}

struct ResendCache {
    active: Mutex<bool>,
    capacity: usize,
    ownership: watch::Receiver<Ownership>,
    packets: Mutex<VecDeque<CachedRtp>>,
}

impl ResendCache {
    fn new(ownership: watch::Receiver<Ownership>, capacity: usize, active: bool) -> Self {
        Self { active: Mutex::new(active), capacity, ownership, packets: Mutex::new(VecDeque::with_capacity(capacity)) }
    }

    fn generation(&self) -> Option<u64> {
        let state = self.ownership.borrow();
        (state.owned && *self.active.lock()).then_some(state.losses)
    }

    fn set_active(&self, active: bool) { *self.active.lock() = active; }

    fn with_send<T>(&self, generation: u64, send: impl FnOnce() -> T) -> Option<T> {
        let state = self.ownership.borrow();
        let active = self.active.lock();
        (state.owned && state.losses == generation && *active).then(send)
    }

    fn remember(&self, seq: u16, generation: u64, wire: Vec<u8>) {
        let mut packets = self.packets.lock();
        if packets.back().is_some_and(|packet| packet.generation != generation) { packets.clear(); }
        if packets.len() == self.capacity { packets.pop_front(); }
        packets.push_back(CachedRtp { seq, generation, sent_at: Instant::now(), wire });
    }

    fn response(&self, seq: u16, generation: u64) -> Option<(Vec<u8>, Instant)> {
        let packets = self.packets.lock();
        let packet = packets.iter().rev().find(|p|
            p.seq == seq && p.generation == generation && p.sent_at.elapsed() <= CACHE_AGE)?;
        let original = &packet.wire;
        let length = u16::try_from(original.len()).ok()?;
        let mut response = Vec::with_capacity(4 + original.len());
        response.extend_from_slice(&[0x80, 0xd6]);
        // xiap2 _audioReceiveRTCP writes the original RTP byte count as a native
        // little-endian halfword. The reference receiver uses the datagram size
        // and dispatches everything after the four-byte header to its RTP path.
        response.extend_from_slice(&length.to_le_bytes());
        response.extend_from_slice(original);
        Some((response, packet.sent_at))
    }
}

#[derive(Default)]
struct ResendTotals {
    hits: u64,
    misses: u64,
    sent: u64,
    futile_sent: u64,
    send_errors: u64,
    skipped: u64,
    futile_limited: u64,
    max_sent_age_us: Option<u64>,
}

impl ResendTotals {
    fn add(&mut self, result: &Self) {
        self.hits += result.hits;
        self.misses += result.misses;
        self.sent += result.sent;
        self.futile_sent += result.futile_sent;
        self.send_errors += result.send_errors;
        self.skipped += result.skipped;
        self.futile_limited += result.futile_limited;
        self.max_sent_age_us = self.max_sent_age_us.max(result.max_sent_age_us);
    }

    fn fields(&self) -> String {
        format!("cacheHits={} cacheMisses={} d6Sent={} d6SendErrors={} d6FutileSent={} resendSkipped={} futileLimited={} maxSentAgeUs={:?}",
            self.hits, self.misses, self.sent, self.send_errors, self.futile_sent, self.skipped,
            self.futile_limited, self.max_sent_age_us)
    }
}

fn resend(socket: &UdpSocket, destination: Option<SocketAddr>, cache: &ResendCache, first: u16, count: u16, budget: &mut ResendBudget) -> ResendTotals {
    let limit = count.min(MAX_PER_REQUEST);
    let mut result = ResendTotals { skipped: u64::from(count - limit), ..Default::default() };
    let Some(generation) = cache.generation() else {
        result.skipped = u64::from(count);
        return result;
    };
    let mut candidates: Vec<_> = (0..limit).map(|offset| {
        let seq = first.wrapping_add(offset);
        (seq, cache.response(seq, generation))
    }).collect();
    candidates.sort_by_key(|(_, response)| response.is_none());
    for (seq, response) in candidates {
        let hit = response.is_some();
        result.hits += u64::from(hit);
        result.misses += u64::from(!hit);
        if !hit && budget.futile_attempts == 0 {
            result.skipped += 1;
            result.futile_limited += 1;
            continue;
        }
        if budget.attempts == 0 {
            result.skipped += 1;
            continue;
        }
        // xiap2 uses an eight-byte negative response with original sequence and zero pad.
        let [hi, lo] = seq.to_be_bytes();
        let futile = [0x80, 0xd6, 4, 0, hi, lo, 0, 0];
        let bytes = response.as_ref().map_or(futile.as_slice(), |(wire, _)| wire.as_slice());
        let socket = socket2::SockRef::from(socket);
        let Some(written) = cache.with_send(generation, || match destination {
            Some(peer) => socket.send_to_with_flags(bytes, &peer.into(), libc::MSG_DONTWAIT),
            None => socket.send_with_flags(bytes, libc::MSG_DONTWAIT),
        }) else {
            result.skipped += 1;
            continue;
        };
        budget.attempts -= 1;
        if !hit { budget.futile_attempts -= 1; }
        match written {
            Ok(n) if n == bytes.len() => {
                if let Some((_, sent_at)) = response {
                    result.sent += 1;
                    result.max_sent_age_us = result.max_sent_age_us.max(Some(sent_at.elapsed().as_micros() as u64));
                } else {
                    result.futile_sent += 1;
                }
            }
            _ => result.send_errors += 1,
        }
    }
    result
}

fn resend_request(packet: &[u8]) -> Option<(u16, u16, u16)> {
    if !matches!(packet.len(), 8 | 16) || packet[0] != 0x80 || packet[1] != 0xd5 { return None; }
    let word = |i| u16::from_be_bytes([packet[i], packet[i+1]]);
    let count = word(6);
    let length = word(2);
    // The optional NTP timestamp contributes two more words.
    (usize::from(length) == packet.len() / 4 - 1 && count != 0).then(|| (length, word(4), count))
}

pub(crate) struct ControlObserver {
    worker: tokio::task::JoinHandle<()>,
    label: String,
    requests: Arc<AtomicU64>,
    cache: Arc<ResendCache>,
    totals: Arc<Mutex<ResendTotals>>,
}

impl Drop for ControlObserver {
    fn drop(&mut self) {
        self.set_resend_active(false);
        self.worker.abort();
        emit_log(&format!("AUDIO-RTCP: {} stream retired observedD5={} {}", self.label,
            self.requests.load(Ordering::Relaxed), self.totals.lock().fields()));
    }
}

impl ControlObserver {
    pub(crate) fn set_resend_active(&self, active: bool) { self.cache.set_active(active); }

    pub(crate) fn discard_previous_media(&self) {
        self.cache.packets.lock().clear();
    }

    pub(crate) fn start(socket: Arc<UdpSocket>, label: String, ownership: watch::Receiver<Ownership>,
        pcm: bool, peer_ip: Option<IpAddr>, port_refusal: Option<Arc<UdpRefusals>>, resend_active: bool) -> Self {
        let local = socket.local_addr().map(|a| a.port()).ok();
        let peer = socket.peer_addr().map(|a| a.port()).ok();
        let source = if peer_ip.is_some() { "session_address" } else { "negotiated_endpoint" };
        emit_log(&format!("AUDIO-RTCP: {label} listening localPort={local:?} peerControlPort={peer:?} sourceFilter={source}"));
        let requests = Arc::new(AtomicU64::new(0));
        let cache = Arc::new(ResendCache::new(ownership, if pcm { PCM_CACHE_PACKETS } else { CACHE_PACKETS }, resend_active));
        let totals = Arc::new(Mutex::new(ResendTotals::default()));
        let worker = crate::callback_context::spawn(observe_control(socket, peer_ip, label.clone(), requests.clone(),
            cache.clone(), totals.clone(), port_refusal, emit_log));
        Self { worker, label, requests, cache, totals }
    }

    pub(crate) fn generation(&self) -> Option<u64> { self.cache.generation() }

    pub(crate) fn remember_sent(&self, seq: u16, generation: u64, wire: Vec<u8>) {
        self.cache.remember(seq, generation, wire);
    }
}

async fn observe_control(socket: Arc<UdpSocket>, peer_ip: Option<IpAddr>, label: String, requests: Arc<AtomicU64>,
    cache: Arc<ResendCache>, totals: Arc<Mutex<ResendTotals>>, port_refusal: Option<Arc<UdpRefusals>>,
    log: impl Fn(&str)) {
    let period = Duration::from_secs(10);
    let mut summary = tokio::time::interval_at(tokio::time::Instant::now() + period, period);
    summary.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
    let (mut requested_packets, mut other, mut candidates, mut errors) = (0u64, 0u64, 0u64, 0u64);
    let mut last = None;
    let mut budget = ResendBudget::default();
    let mut budget_window = Instant::now();
    // The sentinel byte distinguishes an oversized datagram from the extended request.
    let mut bytes = [0; 17];
    loop {
        tokio::select! {
            result = socket.recv_from(&mut bytes) => match result {
                Ok((n, source)) => {
                    if peer_ip.is_some_and(|expected| expected.to_canonical() != source.ip().to_canonical()) {
                        continue;
                    }
                    if let Some((length, first, count)) = resend_request(&bytes[..n]) {
                        let seen = requests.fetch_add(1, Ordering::Relaxed) + 1;
                        requested_packets += u64::from(count);
                        let now = monotonic_nanos();
                        last = Some((first, count, now));
                        if budget_window.elapsed() >= Duration::from_secs(1) {
                            budget = ResendBudget::default();
                            budget_window = Instant::now();
                        }
                        let result = resend(&socket, peer_ip.map(|_| source), &cache, first, count, &mut budget);
                        totals.lock().add(&result);
                        if seen <= 3 {
                            log(&format!("AUDIO-RTCP: {label} RX=0xD5 lengthWordsMinusOne={length} firstMissingSeq={first} count={count} sourcePort={} monoNs={now} {}", source.port(), result.fields()));
                        }
                    } else if n >= 2 && bytes[1] == 0xd5 {
                        candidates += 1;
                        if candidates == 1 {
                            log(&format!("AUDIO-RTCP: {label} unconfirmed 0xD5 header={:02x?} capturedBytes={n} (max=17)", &bytes[..n]));
                        }
                    } else { other += 1; }
                }
                Err(error) => {
                    if let Some(refusals) = &port_refusal {
                        refusals.drain(&socket, &refusals.sent.lock());
                    }
                    errors += 1;
                    if errors == 1 { log(&format!("AUDIO-RTCP: {label} receive error={error}")); }
                    tokio::time::sleep(Duration::from_millis(250)).await;
                }
            },
            _ = summary.tick() => {
                log(&format!("AUDIO-RTCP: {label} d5={} requestedPackets={requested_packets} unconfirmedD5={candidates} other={other} receiveErrors={errors} lastFirstCountMonoNs={last:?} {}",
                    requests.load(Ordering::Relaxed), totals.lock().fields()));
            }
        }
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub(crate) struct PortRefusal {
    pub(crate) at: Instant,
    pub(crate) generation: u64,
}

// Match an ICMP quote to a datagram actually sent by this socket. An errno
// read during the next grant may still refer to a packet from the previous one.
pub(crate) struct UdpRefusals {
    sent: Mutex<VecDeque<SentDatagram>>,
    signal: watch::Sender<Option<PortRefusal>>,
    prefix_len: usize,
}

struct SentDatagram {
    prefix: [u8; 20],
    at: Instant,
    generation: Option<u64>,
}

impl UdpRefusals {
    pub(crate) fn enable(socket: &UdpSocket, prefix_len: usize,
        signal: watch::Sender<Option<PortRefusal>>) -> Option<Self> {
        let peer = socket.peer_addr().ok()?;
        let (level, option) = if peer.ip().to_canonical().is_ipv4() {
            (libc::IPPROTO_IP, libc::IP_RECVERR)
        } else {
            (libc::IPPROTO_IPV6, libc::IPV6_RECVERR)
        };
        let enabled = 1 as libc::c_int;
        let status = unsafe {
            libc::setsockopt(socket.as_raw_fd(), level, option, (&enabled as *const libc::c_int).cast(),
                std::mem::size_of_val(&enabled) as libc::socklen_t)
        };
        (status == 0).then(|| Self { sent: Mutex::new(VecDeque::with_capacity(128)), signal, prefix_len })
    }

    pub(crate) fn send(&self, socket: &UdpSocket, packet: &[u8], generation: Option<u64>) -> io::Result<usize> {
        let mut sent = self.sent.lock();
        let result = socket2::SockRef::from(socket).send_with_flags(packet, libc::MSG_DONTWAIT);
        if result.as_ref().is_ok_and(|size| *size == packet.len()) && packet.len() >= self.prefix_len {
            let mut prefix = [0; 20];
            prefix[..self.prefix_len].copy_from_slice(&packet[..self.prefix_len]);
            if sent.len() == sent.capacity() { sent.pop_front(); }
            sent.push_back(SentDatagram { prefix, at: Instant::now(), generation });
        } else if result.is_err() {
            self.drain(socket, &sent);
        }
        result
    }

    fn drain(&self, socket: &UdpSocket, sent: &VecDeque<SentDatagram>) {
        for _ in 0..8 {
            let Some((quote, len, refused)) = read_udp_error(socket) else { break; };
            if !refused || len < self.prefix_len { continue; }
            let mut matches = sent.iter().filter(|packet| packet.prefix[..self.prefix_len] == quote[..self.prefix_len]);
            let Some(packet) = matches.next().filter(|_| matches.next().is_none()) else { continue; };
            let Some(generation) = packet.generation else { continue; };
            let evidence = PortRefusal { at: packet.at, generation };
            self.signal.send_if_modified(|latest| {
                if latest.is_some_and(|previous| previous.at >= evidence.at) { return false; }
                *latest = Some(evidence);
                true
            });
        }
    }
}

fn read_udp_error(socket: &UdpSocket) -> Option<([u8; 20], usize, bool)> {
    // usize alignment satisfies cmsghdr on the supported Android and Linux ABIs.
    let mut control = [0usize; 16];
    let mut quote = [0; 20];
    let mut iov = libc::iovec { iov_base: quote.as_mut_ptr().cast(), iov_len: quote.len() };
    let mut message: libc::msghdr = unsafe { std::mem::zeroed() };
    message.msg_iov = &mut iov;
    message.msg_iovlen = 1;
    message.msg_control = control.as_mut_ptr().cast();
    message.msg_controllen = std::mem::size_of_val(&control) as _;
    unsafe {
        let len = libc::recvmsg(socket.as_raw_fd(), &mut message, libc::MSG_ERRQUEUE | libc::MSG_DONTWAIT);
        if len < 0 { return None; }
        let mut cmsg = libc::CMSG_FIRSTHDR(&message);
        while !cmsg.is_null() && message.msg_flags & libc::MSG_CTRUNC == 0 {
            let header = &*cmsg;
            if matches!((header.cmsg_level, header.cmsg_type),
                (libc::IPPROTO_IP, libc::IP_RECVERR) | (libc::IPPROTO_IPV6, libc::IPV6_RECVERR))
                && header.cmsg_len >= libc::CMSG_LEN(std::mem::size_of::<libc::sock_extended_err>() as _) as _ {
                let error = libc::CMSG_DATA(cmsg).cast::<libc::sock_extended_err>().read_unaligned();
                let refused = error.ee_errno == libc::ECONNREFUSED as u32 &&
                    matches!(error.ee_origin, libc::SO_EE_ORIGIN_ICMP | libc::SO_EE_ORIGIN_ICMP6);
                return Some((quote, len as usize, refused));
            }
            cmsg = libc::CMSG_NXTHDR(&message, cmsg);
        }
        Some((quote, len as usize, false))
    }
}

const D4_LOG_INTERVAL_NS: u64 = 10_000_000_000;
const D4_REPORTS_MAX_PENDING: usize = 4;

#[derive(Clone, Copy, Debug, Default)]
struct D4Counts {
    attempted: u64,
    sent: u64,
    would_block: u64,
    enobufs: u64,
    refused: u64,
    other: u64,
    short: u64,
    last_errno: Option<i32>,
}

impl D4Counts {
    fn record(&mut self, result: &io::Result<usize>, bytes: usize) -> bool {
        self.attempted += 1;
        match result {
            Ok(written) if *written == bytes => { self.sent += 1; return false; }
            Ok(_) => { self.short += 1; self.last_errno = None; }
            Err(error) => {
                self.last_errno = error.raw_os_error();
                match self.last_errno {
                    Some(libc::ENOBUFS) => self.enobufs += 1,
                    Some(libc::ECONNREFUSED) => self.refused += 1,
                    _ if error.kind() == io::ErrorKind::WouldBlock => self.would_block += 1,
                    _ => self.other += 1,
                }
            }
        }
        true
    }
}

#[derive(Debug)]
struct D4Report {
    mono_ns: u64,
    counts: D4Counts,
}

impl D4Report {
    fn log(self, label: &str) {
        let D4Report { mono_ns, counts: c } = self;
        emit_log(&format!("AUDIO-D4: {label} monoNs={mono_ns} attempted={} sent={} writeErrors={} wouldBlock={} enobufs={} connectionRefused={} other={} shortWrite={} lastErrno={:?}",
            c.attempted, c.sent, c.attempted - c.sent, c.would_block, c.enobufs, c.refused, c.other, c.short, c.last_errno));
    }
}

pub(crate) struct D4Trace {
    reports: mpsc::Sender<D4Report>,
    final_report: Option<mpsc::OwnedPermit<D4Report>>,
    counts: D4Counts,
    last_report_ns: u64,
    last_queued_attempts: u64,
    saw_error: bool,
}

impl D4Trace {
    pub(crate) fn start(rtsp: u64, stream_id: i64, kind: u8, peer_port: u16, socket_available: bool) -> Option<Self> {
        let label = format!("RTSP#{rtsp} type={kind} streamConnectionID={stream_id} peerControlPort={peer_port}");
        let mono = monotonic_nanos();
        if !socket_available {
            let reason = if peer_port == 0 { "no_control_port" } else { "socket_unavailable" };
            emit_log(&format!("AUDIO-D4: {label} monoNs={mono} state={reason} attempted=0 sent=0 writeErrors=0"));
            return None;
        }
        emit_log(&format!("AUDIO-D4: {label} monoNs={mono} state=ready"));
        Some(Self::drain_reports(mono, move |report| report.log(&label)))
    }

    fn drain_reports(mono: u64, log: impl Fn(D4Report) + Send + 'static) -> Self {
        let (trace, mut reports) = Self::report_queue(mono);
        crate::callback_context::spawn(async move {
            while let Some(report) = reports.recv().await {
                log(report);
            }
        });
        trace
    }

    fn report_queue(mono_ns: u64) -> (Self, mpsc::Receiver<D4Report>) {
        let (reports, receiver) = mpsc::channel(D4_REPORTS_MAX_PENDING);
        // A slow log consumer can drop intermediate snapshots. Reserve one slot
        // so retiring a stream can always enqueue its latest totals without waiting.
        let final_report = reports.clone().try_reserve_owned().expect("fresh D4 report queue has space");
        (Self { reports, final_report: Some(final_report), counts: D4Counts::default(),
            last_report_ns: mono_ns, last_queued_attempts: 0, saw_error: false }, receiver)
    }

    pub(crate) fn totals(&self)->(u64,u64) { (self.counts.attempted,self.counts.sent) }

    pub(crate) fn written(&mut self, result: &io::Result<usize>, bytes: usize) {
        self.written_at(result, bytes, monotonic_nanos());
    }

    fn written_at(&mut self, result: &io::Result<usize>, bytes: usize, now: u64) {
        let failed = self.counts.record(result, bytes);
        // Capture the first failure immediately. Persistent failures and healthy
        // traffic share the same bounded reporting interval.
        if self.counts.attempted == 1 || failed && !self.saw_error ||
            now.saturating_sub(self.last_report_ns) >= D4_LOG_INTERVAL_NS {
            self.last_report_ns = now;
            if self.reports.try_send(D4Report { mono_ns: now, counts: self.counts }).is_ok() {
                self.last_queued_attempts = self.counts.attempted;
            }
        }
        self.saw_error |= failed;
    }
}

impl Drop for D4Trace {
    fn drop(&mut self) {
        if self.counts.attempted != self.last_queued_attempts {
            if let Some(permit) = self.final_report.take() {
                let _ = permit.send(D4Report { mono_ns: monotonic_nanos(), counts: self.counts });
            }
        }
    }
}

/// One atomic read pairs the last original media write with its ownership
/// generation. The reserved value also prevents stale comparisons after overflow.
#[derive(Debug)]
pub(crate) struct RtpPosition {
    written:AtomicU64,
    pub(crate) box_sync: std::sync::OnceLock<Mutex<Option<BoxSync>>>,
    receiver:Mutex<Option<(u64,u64,crate::audio_clock::ReceiverReading)>>,
}

#[derive(Debug, Clone, Copy)]
pub(crate) struct BoxSync {
    pub generation: u64,
    pub rtp: u32,
    pub ntp_ns: u64,
    pub sent: bool,
}

impl Default for RtpPosition {
    fn default() -> Self { Self {written:AtomicU64::new(u64::MAX),box_sync:Default::default(),receiver:Mutex::new(None)} }
}

impl RtpPosition {
    pub(crate) fn record(&self, losses: u64, timestamp: u32) {
        if losses < u64::from(u32::MAX) {
            self.written.store((losses << 32) | u64::from(timestamp), Ordering::Release);
        }
    }

    pub(crate) fn read(&self, losses: u64) -> Option<u32> {
        let packed = self.written.load(Ordering::Acquire);
        (packed != u64::MAX && packed >> 32 == losses).then_some(packed as u32)
    }

    pub(crate) fn receiver_reading(&self, losses:u64)->Option<crate::audio_clock::ReceiverReading> {
        // This is diagnostic only. A busy feedback writer must not delay the audio pump.
        self.receiver.try_lock()?.as_ref().filter(|(generation,_,_)| *generation==losses).map(|(_,_,reading)| *reading)
    }
}

#[derive(Clone, Debug)]
pub(crate) struct FeedbackSource {
    pub(crate) target: ClockTarget,
    pub(crate) high_accuracy: bool,
    pub(crate) position: Weak<RtpPosition>,
    pub(crate) port_refusal: Option<watch::Receiver<Option<PortRefusal>>>,
}

pub(crate) struct FeedbackSnapshot {
    pub(crate) screen_owned: Option<bool>,
    box_sync: Option<BoxSync>,
    source: FeedbackSource,
    losses: u64,
    written_rtp: Option<u32>,
    mono_ns: u64,
    buffered_recovery_owned: Option<bool>,
}

impl FeedbackSource {
    pub(crate) fn snapshot(&self, losses: u64) -> FeedbackSnapshot {
        self.snapshot_at(losses, Some(losses), None)
    }

    pub(crate) fn snapshot_buffered_recovery(&self, ownership: Ownership) -> FeedbackSnapshot {
        // While the car holds audio, pair its current sample with the sender's
        // last write from immediately before this loss.
        let write_generation = if ownership.owned { Some(ownership.losses) } else { ownership.losses.checked_sub(1) };
        self.snapshot_at(ownership.losses, write_generation, Some(ownership.owned))
    }

    fn snapshot_at(&self, losses: u64, write_generation: Option<u64>, buffered_recovery_owned: Option<bool>) -> FeedbackSnapshot {
        let position = self.position.upgrade();
        let written_rtp = write_generation.and_then(|generation| position.as_ref()?.read(generation));
        let box_sync = position.as_ref().and_then(|p| p.box_sync.get())
            .and_then(|sync| *sync.lock()).filter(|sync| sync.generation == losses);
        FeedbackSnapshot { source: self.clone(), losses, written_rtp, mono_ns: monotonic_nanos(), buffered_recovery_owned,
            box_sync, screen_owned: None }
    }
}

#[derive(Clone, Copy)]
struct RtpObservation {
    written: u32,
    mono_ns: u64,
}

struct BufferedFeedbackWindow {
    target: ClockTarget,
    position: Weak<RtpPosition>,
    generation: u64,
    owned: bool,
    before_queue: RtpObservation,
    after_reply: RtpObservation,
}

struct BufferedFeedbackSample {
    window: BufferedFeedbackWindow,
    cseq: Option<i32>,
    sample_time: u32,
}

#[derive(Default)]
pub(crate) struct FeedbackTrace {
    box_sync: Option<(BoxSync, Option<bool>, Option<bool>)>,
    layout: String,
    repeats: u64,
    clock_target: Option<(ClockTarget, u64)>,
    clock: SampleClock,
    feedback_pair: Option<FeedbackPoint>,
    comparison: Option<(ClockTarget, RtpObservation, RtpObservation)>,
    feedback_sink:Option<(ClockTarget,u64,Weak<RtpPosition>,u64)>,
    previous_samples: Vec<((u64, i64, i64), u32)>,
    buffered_window: Option<BufferedFeedbackWindow>,
    buffered_previous: Option<BufferedFeedbackSample>,
    trace_buffered_recovery: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct ClockTarget {
    pub(crate) rtsp: u64,
    pub(crate) stream_id: i64,
    pub(crate) stream_type: i64,
    pub(crate) rate: u32,
}

#[derive(Default)]
struct SampleClock {
    previous: Option<(u32, u64)>,
    origin_ns: u64,
    frames_since_origin: u64,
}

// A feedback observation can be a cached snapshot. Only compare intervals:
// the receiver's monotonic epoch has no relationship to the phone's epoch.
#[derive(Clone, Copy)]
struct FeedbackPoint {
    request: u64,
    received: u64,
    raw: u64,
    sample: u32,
    written: u32,
}

impl FeedbackPoint {
    fn compare(self, previous: &mut Option<Self>, rate: u32) -> Option<(String, &'static str)> {
        if rate == 0 || self.raw == 0 || self.received < self.request { return None; }
        if previous.is_some_and(|p| self.request <= p.request || self.received <= p.received) { return None; }
        // A new request may return an older snapshot. Keep the last good anchor
        // unless the receiver clock has restarted, as in SampleClock below.
        if previous.is_some_and(|p| self.raw < p.raw && p.raw - self.raw <= 10_000_000_000) { return None; }
        let Some(old) = *previous else { *previous = Some(self); return None; };
        let local = self.received - old.received;
        let raw = self.raw.checked_sub(old.raw);
        if local > 10_000_000_000 || raw.is_none_or(|delta| delta > 15_000_000_000) {
            *previous = Some(self);
            return None;
        }
        let raw = raw?;
        let us = |n: u32, before: u32| i64::from(n.wrapping_sub(before) as i32) * 1_000_000 / i64::from(rate);
        let sample = us(self.sample, old.sample);
        let written = us(self.written, old.written);
        // A receiver can combine a fresh clock with a stale RTP sample. Don't
        // turn the following good observation into a fictitious clock jump.
        if sample < 0 || written < 0 { return None; }
        *previous = Some(self);
        let local = (local / 1000) as i64;
        let raw = (raw / 1000) as i64;
        let phase = sample - raw;
        let age_shift = local - raw;
        let sender = written - local;
        let evidence = if self.raw == old.raw && self.sample == old.sample { "repeat" }
            else if phase.abs() >= 50_000 { "sample_step" }
            else if sender.abs() >= 50_000 { "sender_step" }
            else if age_shift.abs() >= 100_000 { "snapshot_shift" }
            else { "aligned" };
        Some((format!(" clockPair={evidence} localDeltaUs={local} rawDeltaUs={raw} sampleVsRawUs={phase} localVsRawUs={age_shift} writtenVsLocalUs={sender}"),
            evidence))
    }
}

impl SampleClock {
    fn estimate(&mut self, stream: &Value, nominal_rate: u32) -> Option<(f64, i128)> {
        if !media_rate_valid(stream, f64::from(nominal_rate)) { return None; }
        let sample = feedback_sample_time(stream)?;
        let raw_ns = u64::try_from(stream.get("timestampRawNs")?.as_int()?).ok().filter(|n| *n != 0)?;
        let Some((previous_sample, previous_ns)) = self.previous else {
            self.reset(sample, raw_ns);
            return None;
        };
        let Some(elapsed_ns) = raw_ns.checked_sub(previous_ns) else {
            // Ignore reordered replies within the estimation window. Re-anchor
            // after a large backward step so a restarted receiver clock recovers.
            if previous_ns - raw_ns > 10_000_000_000 { self.reset(sample, raw_ns); }
            return None;
        };
        if elapsed_ns < 100_000_000 { return None; }
        let frames = u64::from(sample.wrapping_sub(previous_sample));
        let rate = frames as f64 * 1e9 / elapsed_ns as f64;
        let nominal = f64::from(nominal_rate);
        if elapsed_ns > 10_000_000_000 || !(0.95 * nominal..=1.05 * nominal).contains(&rate) {
            self.reset(sample, raw_ns);
            return None;
        }
        self.previous = Some((sample, raw_ns));
        self.frames_since_origin += frames;
        // Phase relative to the first observed sample at nominal rate. The
        // receiver's raw ticks have no shared epoch with the phone's clock.
        let nominal_ns = i128::from(self.frames_since_origin) * 1_000_000_000 / i128::from(nominal_rate);
        Some((rate, i128::from(raw_ns - self.origin_ns) - nominal_ns))
    }

    fn reset(&mut self, sample: u32, raw_ns: u64) {
        *self = Self { previous: Some((sample, raw_ns)), origin_ns: raw_ns, frames_since_origin: 0 };
    }
}

impl FeedbackTrace {
    pub(crate) fn new(trace_buffered_recovery: bool) -> Self {
        Self { trace_buffered_recovery, ..Self::default() }
    }

    fn set_clock_target(&mut self, target: Option<(ClockTarget, u64)>) {
        if self.clock_target != target {
            self.clock_target = target;
            self.clock = Default::default();
        }
    }

    pub(crate) fn set_observation_snapshots(&mut self, before: Option<FeedbackSnapshot>, after: Option<FeedbackSnapshot>) {
        let matching = before.zip(after).filter(|(before, after)| {
            before.losses == after.losses && before.source.target == after.source.target &&
                before.buffered_recovery_owned == after.buffered_recovery_owned &&
                before.source.position.ptr_eq(&after.source.position)
        });
        self.buffered_window = matching.as_ref().and_then(|(before, after)| {
            let target = before.source.target;
            if target.stream_type != 103 { return None; }
            Some(BufferedFeedbackWindow {
                target,
                position: before.source.position.clone(),
                generation: before.losses,
                owned: before.buffered_recovery_owned?,
                before_queue: RtpObservation { written: before.written_rtp?, mono_ns: before.mono_ns },
                after_reply: RtpObservation { written: after.written_rtp?, mono_ns: after.mono_ns },
            })
        });
        // Keep borrowed snapshots out of the generic audio clock diagnostics.
        let matching = matching.filter(|(before, _)| before.buffered_recovery_owned != Some(false));
        self.box_sync = matching.as_ref().and_then(|(before, after)|
            Some((after.box_sync?, before.screen_owned, after.screen_owned)));
        if !matching.as_ref().zip(self.feedback_sink.as_ref()).is_some_and(|((before, _), (target, generation, position, _))|
            before.source.target == *target && before.losses == *generation && before.source.position.ptr_eq(position)) {
            self.feedback_pair = None;
            self.clock = Default::default();
        }
        self.feedback_sink=matching.as_ref().map(|(before,_)| (before.source.target,before.losses,before.source.position.clone(),before.mono_ns));
        self.set_clock_target(matching.as_ref().and_then(|(before, _)| {
            before.source.high_accuracy.then_some((before.source.target, before.losses))
        }));
        self.comparison = matching.and_then(|(before, after)| {
            Some((before.source.target,
                RtpObservation { written: before.written_rtp?, mono_ns: before.mono_ns },
                RtpObservation { written: after.written_rtp?, mono_ns: after.mono_ns }))
        });
    }

    fn observe_buffered_return(&mut self, rtsp: u64, cseq: Option<i32>, streams: &[Value]) -> Option<String> {
        let window = self.buffered_window.take()?;
        let target = window.target;
        if target.rtsp != rtsp || target.rate == 0 { return None; }
        let stream = unique_stream(streams, target)?;
        let rate = f64::from(target.rate);
        if !media_rate_valid(stream, rate) {
            return None;
        }
        let sample_time = feedback_sample_time(stream)?;
        let after = BufferedFeedbackSample { window, cseq, sample_time };
        let before = self.buffered_previous.replace(after)?;
        let after = self.buffered_previous.as_ref()?;
        let generation = after.window.generation;
        let preceding_generation = if before.window.owned {
            before.window.generation.checked_add(1) == Some(generation)
        } else {
            before.window.generation == generation
        };
        if !after.window.owned || !preceding_generation || before.window.target != target ||
            !before.window.position.ptr_eq(&after.window.position) {
            return None;
        }
        let before_phase = if before.window.owned { "before_loss" } else { "borrowed" };
        let before_rtp_generation = if before.window.owned { before.window.generation } else { generation.checked_sub(1)? };
        let before_ahead = before.window.after_reply.written.wrapping_sub(before.sample_time) as i32;
        let after_ahead = after.window.after_reply.written.wrapping_sub(after.sample_time) as i32;
        Some(format!(concat!(
            "ID9-298 ownership_return generation={} type=103 streamConnectionID={} rate={} ",
            "beforePhase={} beforeGeneration={} beforeCSeq={:?} beforeSampleTime={} beforeWrittenRtp={} ",
            "beforeRtpGeneration={} beforeWrittenAheadFrames={} beforeQueueRtp={} beforeQueueMonoNs={} beforeReplyMonoNs={} ",
            "afterPhase=rtp_written afterCSeq={:?} afterSampleTime={} afterWrittenRtp={} afterWrittenAheadFrames={} ",
            "afterQueueRtp={} afterQueueMonoNs={} afterReplyMonoNs={}"),
            generation, target.stream_id, target.rate, before_phase, before.window.generation,
            before.cseq, before.sample_time, before.window.after_reply.written, before_rtp_generation, before_ahead,
            before.window.before_queue.written, before.window.before_queue.mono_ns, before.window.after_reply.mono_ns,
            after.cseq, after.sample_time, after.window.after_reply.written, after_ahead,
            after.window.before_queue.written, after.window.before_queue.mono_ns, after.window.after_reply.mono_ns))
    }

    pub(crate) fn observe(&mut self, rtsp: u64, cseq: Option<i32>, body: &[u8]) -> Option<String> {
        let mut layout = String::new();
        let mut rows = Vec::new();
        let mut current_samples = Vec::new();
        let mut buffered_return = None;
        if body.is_empty() { layout.push_str("empty_body"); }
        else if body.len() > 65536 { layout.push_str("body_over_64KiB"); }
        else if let Ok(plist) = bplist::parse_rtsp(body) {
            if let Some(streams) = plist.get("streams").and_then(Value::as_array) {
                buffered_return = self.observe_buffered_return(rtsp, cseq, streams);
                if let Some((target,generation,position,request_ns))=&self.feedback_sink {
                    if target.rtsp==rtsp && matches!(target.stream_type,100|102) {
                        if let Some(stream)=unique_stream(streams,*target) {
                            if media_rate_valid(stream, f64::from(target.rate)) {
                                if let (Some(position),Some(sample))=(position.upgrade(),feedback_sample_time(stream)) {
                                    // Feedback processing runs on the control worker, never the media pump.
                                    let mut latest=position.receiver.lock();
                                    if latest.as_ref().is_none_or(|(old_generation,old_request,_)| *old_generation<*generation || *old_generation==*generation && *old_request<*request_ns) {
                                        *latest=Some((*generation,*request_ns,crate::audio_clock::ReceiverReading {sample,mono_ns:monotonic_nanos(),request_ns:*request_ns}));
                                    }
                                }
                            }
                        }
                    }
                }
                let estimate = self.clock_target.and_then(|(target, _)| {
                    if target.rtsp != rtsp || target.rate == 0 { return None; }
                    let stream = unique_stream(streams, target)?;
                    self.clock.estimate(stream, target.rate).map(|estimate| (target, estimate))
                });
                let comparison = self.comparison.and_then(|(target, sent_before, sent_after)| {
                    if target.rtsp != rtsp || target.rate == 0 { return None; }
                    let stream = unique_stream(streams, target)?;
                    let rate = f64::from(target.rate);
                    if !media_rate_valid(stream, rate) {
                        return None;
                    }
                    let received = feedback_sample_time(stream)?;
                    let before_delta = sent_before.written.wrapping_sub(received) as i32;
                    let after_delta = sent_after.written.wrapping_sub(received) as i32;
                    if [before_delta, after_delta].contains(&i32::MIN) { return None; }
                    Some((target, sent_before, sent_after, before_delta, after_delta))
                });
                let pair = comparison.and_then(|(target, before, after, _, _)| {
                    if !matches!(target.stream_type, 100 | 102) { return None; }
                    let stream = unique_stream(streams, target)?;
                    FeedbackPoint {
                        request: before.mono_ns, received: after.mono_ns, written: after.written,
                        raw: stream.get("timestampRawNs")?.as_exact_int()?.try_into().ok()?,
                        sample: feedback_sample_time(stream)?,
                    }.compare(&mut self.feedback_pair, target.rate)
                });
                layout.push_str("no_audio_stream");
                for stream in streams {
                    let Some(kind @ 100..=103) = stream.get("type").and_then(Value::as_int) else { continue; };
                    if rows.is_empty() { layout.clear(); }
                    if rows.len() == 8 {
                        layout.push_str(" more");
                        rows.push("additional_streams_omitted".into());
                        break;
                    }
                    let id = stream.get("streamConnectionID").and_then(Value::as_int);
                    let mut row = match id {
                        Some(id) => format!("type={kind} streamConnectionID={id}"),
                        None => format!("type={kind} streamConnectionID=unknown attribution=unknown"),
                    };
                    layout.push_str(&format!(" {kind}/{id:?}"));
                    for field in ["sr", "mediaTime", "wallTime", "sampleTime", "timestamp", "timestampRawNs"] {
                        let value = if field == "sr" { feedback_rate_value(stream) } else { stream.get(field) };
                        let number = match value {
                            Some(Value::Int(n)) => Some(n.to_string()),
                            Some(Value::Real(n)) if n.is_finite() => Some(n.to_string()),
                            _ => None,
                        };
                        layout.push(if number.is_some() { '+' } else { '-' });
                        row.push_str(&format!(" {field}={}", number.as_deref().unwrap_or("NA")));
                    }
                    let sample = feedback_sample_time(stream);
                    let (progress, delta) = match (id, sample) {
                        // Use the sender- and grant-bound comparison for the ID9 experiment.
                        // The wire ID in a raw feedback row can be reused by a replacement.
                        _ if self.trace_buffered_recovery && kind == 103 => ("untracked", None),
                        (Some(id), Some(sample)) if streams.iter().filter(|entry| {
                            entry.get("type").and_then(Value::as_int) == Some(kind) &&
                                entry.get("streamConnectionID").and_then(Value::as_int) == Some(id)
                        }).count() == 1 => {
                            let key = (rtsp, kind, id);
                            current_samples.push((key, sample));
                            match self.previous_samples.iter().find(|(previous, _)| *previous == key) {
                                Some((_, previous)) => match sample.wrapping_sub(*previous) {
                                    0 => ("unchanged", Some(0)),
                                    n if n <= i32::MAX as u32 => ("advanced", Some(n)),
                                    _ => ("reset_or_reordered", None),
                                },
                                None => ("first_report", None),
                            }
                        }
                        _ => ("unknown", None),
                    };
                    if kind == 101 || matches!(progress, "unchanged" | "reset_or_reordered") {
                        layout.push_str(progress);
                    }
                    row.push_str(&format!(" receiverSampleProgress={progress} receiverSampleDelta={delta:?}"));
                    if let Some((_, (rate, offset))) = estimate.filter(|(target, _)|
                        kind == target.stream_type && id == Some(target.stream_id)) {
                        layout.push_str(" clock");
                        row.push_str(&format!(" rateHz={rate:.3} sampleClockOffsetNs={offset}"));
                    }
                    if let Some((_, before, after, ahead_before, ahead_after)) = comparison.filter(|(target, ..)|
                        kind == target.stream_type && id == Some(target.stream_id)) {
                        layout.push_str(" rtp_comparison");
                        if let Some((detail, evidence)) = &pair {
                            row.push_str(detail);
                            if *evidence != "aligned" {
                                layout.push(' ');
                                layout.push_str(evidence);
                            }
                        }
                        if let Some((sync, screen_before, screen_after)) = self.box_sync {
                            row.push_str(&format!(" boxSyncRtp={} boxSyncNtpNs={} boxSyncSent={} audioGeneration={} screenPhoneBefore={screen_before:?} screenPhoneAfter={screen_after:?}",
                                sync.rtp, sync.ntp_ns, sync.sent, sync.generation));
                        }
                        row.push_str(&format!(" beforeQueueMonoNs={} afterObservationMonoNs={} writtenRtpBeforeQueue={} writtenRtpAfterObservation={} writtenAheadFramesBeforeQueue={ahead_before} writtenAheadFramesAfterObservation={ahead_after}",
                            before.mono_ns, after.mono_ns, before.written, after.written));
                    }
                    rows.push(row);
                }
            } else { layout.push_str("missing_or_invalid_streams"); }
        } else { layout.push_str("invalid_plist"); }
        self.previous_samples = current_samples;
        if self.layout != layout {
            self.layout = layout;
            self.repeats = 0;
        }
        self.repeats += 1;
        // Capture a consecutive pair when fields first appear, then sample steady replies.
        if self.repeats > 2 && self.repeats % 10 != 0 && buffered_return.is_none() { return None; }
        let detail = if rows.is_empty() {
            format!("{} streamConnectionID=unknown attribution=unknown", self.layout)
        } else { rows.join(" | ") };
        let mut line = format!("AUDIO-FEEDBACK: RTSP#{rtsp} CSeq={cseq:?} monoNs={} bodyBytes={} {detail}; receiver_audio=unknown", monotonic_nanos(), body.len());
        if let Some(buffered_return) = buffered_return {
            line.push_str(" | ");
            line.push_str(&buffered_return);
        }
        Some(line)
    }
}

fn unique_stream(streams: &[Value], target: ClockTarget) -> Option<&Value> {
    unique_stream_id(streams, target.stream_type, target.stream_id)
}

fn unique_stream_id(streams: &[Value], kind: i64, id: i64) -> Option<&Value> {
    let mut matches = streams.iter().filter(|stream| {
        stream.get("type").and_then(Value::as_int) == Some(kind) &&
            stream.get("streamConnectionID").and_then(Value::as_int) == Some(id)
    });
    let stream = matches.next()?;
    matches.next().is_none().then_some(stream)
}

pub(crate) fn call_sample(streams: &[Value], stream_id: i64, rate: u32, format: i64) -> Option<u32> {
    let row = unique_stream_id(streams, 100, stream_id)?;
    if row.get("audioType").is_some_and(|v| v.as_str() != Some("telephony")) ||
        row.get("audioFormat").is_some_and(|v| v.as_int() != Some(format)) ||
        row.get("status").is_some_and(|v| v.as_int() != Some(0)) ||
        !call_rate_matches(row, rate) {
        return None;
    }
    feedback_sample_time(row)
}

// R14G17 /feedback reports a moving DAC clock estimate, not the SETUP
// format. Allow 1000 ppm here only. Both aliases must agree with the offer.
fn call_rate_matches(row: &Value, rate: u32) -> bool {
    let nominal = f64::from(rate);
    let tolerance = nominal / 1000.0;
    let allowed = nominal - tolerance..=nominal + tolerance;
    let mut found = false;
    for value in ["sr", "sampleRate"].into_iter().filter_map(|key| row.get(key)) {
        if !rate_number(value).is_some_and(|v| allowed.contains(&v)) {
            return false;
        }
        found = true;
    }
    found
}

fn rate_number(value: &Value) -> Option<f64> {
    match value {
        Value::Int(rate) if *rate > 0 => Some(*rate as f64),
        Value::Real(rate) if rate.is_finite() && *rate > 0.0 => Some(*rate),
        _ => None,
    }
}

fn feedback_rate_value(stream: &Value) -> Option<&Value> {
    ["sr", "sampleRate"].into_iter().filter_map(|key| stream.get(key)).find(|value| rate_number(value).is_some())
}

fn feedback_sample_time(stream: &Value) -> Option<u32> {
    u32::try_from(stream.get("sampleTime")?.as_exact_int()?).ok()
}

// A missing estimate is allowed. A malformed or contradictory estimate must
// never advance the media clock. Telephone mute uses its own stricter policy.
fn media_rate_valid(stream: &Value, nominal: f64) -> bool {
    let mut first: Option<f64> = None;
    for value in ["sr", "sampleRate"].into_iter().filter_map(|key| stream.get(key)) {
        let Some(rate) = rate_number(value) else { return false };
        if !(0.95 * nominal..=1.05 * nominal).contains(&rate)
            || first.is_some_and(|other| (other - rate).abs() > 1.0) { return false; }
        first = Some(rate);
    }
    true
}

#[test]
fn media_rate_aliases_allow_rounding_but_reject_bad_feedback() {
    let valid = |fields| media_rate_valid(&Value::dict(fields), 48000.0);
    assert!(valid(vec![]));
    assert!(valid(vec![("sr",Value::real(47999.7)),("sampleRate",Value::int(48000))]));
    assert!(!valid(vec![("sr",Value::int(48000)),("sampleRate",Value::int(47000))]));
    for bad in [Value::int(0),Value::int(-1),Value::real(f64::NAN),Value::real(f64::INFINITY),Value::str("48000"),Value::int(44100)] {
        assert!(!valid(vec![("sr",bad.clone())]));
        assert!(!valid(vec![("sr",Value::int(48000)),("sampleRate",bad)]));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn regressing_rtp_with_fresh_clock_does_not_poison_next_comparison() {
        let anchor = FeedbackPoint { request: 1, received: 10, raw: 100, sample: 96_000, written: 100_000 };
        for (sample, written) in [(48_000, 148_000), (144_000, 52_000)] {
            let mut previous = Some(anchor);
            let stale = FeedbackPoint { request: 1_000_000_001, received: 1_000_000_010,
                raw: 1_000_000_100, sample, written };
            assert!(stale.compare(&mut previous, 48_000).is_none());
            let good = FeedbackPoint { request: 2_000_000_001, received: 2_000_000_010,
                raw: 2_000_000_100, sample: 192_000, written: 196_000 };
            assert_eq!(good.compare(&mut previous, 48_000).unwrap().1, "aligned");
        }
    }

    #[test]
    fn clock_pair_separates_receiver_snapshot_age_from_a_sender_gap() {
        let mut previous = None;
        let initial = FeedbackPoint { request: 1, received: 10_000_000, raw: 1_000_000_000,
            sample: u32::MAX - 500, written: u32::MAX - 200 };
        assert!(initial.compare(&mut previous, 48_000).is_none());
        let later = FeedbackPoint { request: 1_000_000_001, received: 1_010_000_000, raw: 3_008_000_000,
            sample: initial.sample.wrapping_add(96_384), written: initial.written.wrapping_add(48_000) };
        let (text, evidence) = later.compare(&mut previous, 48_000).unwrap();
        assert_eq!(evidence, "snapshot_shift");
        assert!(text.contains("sampleVsRawUs=0"));
        assert!(initial.compare(&mut previous, 48_000).is_none());
        let repeat = FeedbackPoint { request: later.request + 1, received: later.received + 1, ..later };
        assert!(repeat.compare(&mut previous, 48_000).unwrap().0.contains("repeat"));
        let stale = FeedbackPoint { request: later.request + 2, received: later.received + 2, ..initial };
        assert!(stale.compare(&mut previous, 48_000).is_none());
        assert_eq!(previous.unwrap().raw, later.raw);
        let gap = FeedbackPoint { request: 2_000_000_001, received: 2_010_000_000, raw: 4_008_000_000,
            sample: later.sample + 48_000, written: later.written + 36_000 };
        assert!(gap.compare(&mut previous, 48_000).unwrap().0.contains("sender_step"));
        assert!(gap.compare(&mut None, 0).is_none());
    }

    #[test]
    fn receiver_compat_sample_time_accepts_integral_real_only_in_rtp_range() {
        let position = Arc::new(RtpPosition::default());
        let source = FeedbackSource {target:ClockTarget {rtsp:7,stream_id:42,stream_type:100,rate:48_000},
            high_accuracy:false,position:Arc::downgrade(&position),port_refusal:None};
        let mut trace = FeedbackTrace::default();
        for (n, value) in [48000.0, 1.5, -1.0, 4294967296.0, f64::INFINITY, f64::NAN].into_iter().enumerate() {
            let mut before = source.snapshot(0);
            before.mono_ns = 10 + n as u64;
            let mut after = source.snapshot(0);
            after.mono_ns = before.mono_ns + 1;
            trace.set_observation_snapshots(Some(before), Some(after));
            let row = Value::dict(vec![("type",Value::int(100)), ("streamConnectionID",Value::int(42)),
                ("sampleTime",Value::Real(value)), ("sr",Value::int(48000))]);
            let body = bplist::encode(&Value::dict(vec![("streams",Value::array(vec![row]))]));
            trace.observe(7, Some(n as i32), &body);
            assert_eq!(position.receiver_reading(0).map(|r|r.sample), Some(48000), "{value}");
        }
    }

    #[test]
    fn receiver_clock_only_accepts_unique_scoped_feedback_in_request_order() {
        let position=Arc::new(RtpPosition::default());
        let source=FeedbackSource {target:ClockTarget {rtsp:7,stream_id:42,stream_type:100,rate:48_000},
            high_accuracy:false,position:Arc::downgrade(&position),port_refusal:None};
        let mut trace=FeedbackTrace::default();
        let body=|id,sample,copies,rate| bplist::encode(&Value::dict(vec![("streams",Value::array((0..copies).map(|_|Value::dict(vec![
            ("type",Value::int(100)),("streamConnectionID",Value::int(id)),("sampleTime",Value::int(sample)),("sr",Value::int(rate))])).collect()))]));
        let set=|trace:&mut FeedbackTrace,before:u64,gen0:u64,gen1:u64| {
            let mut a=source.snapshot(gen0);a.mono_ns=before;
            let mut b=source.snapshot(gen1);b.mono_ns=before+1;
            trace.set_observation_snapshots(Some(a),Some(b));
        };
        set(&mut trace,2,0,0);
        trace.observe(7,Some(1),&body(42,200,1,48_000));
        assert_eq!(position.receiver_reading(0).unwrap().sample,200);
        trace.observe(8,Some(1),&body(42,999,1,48_000));
        trace.observe(7,Some(1),&body(43,999,1,48_000));
        trace.observe(7,Some(1),&body(42,999,2,48_000));
        trace.observe(7,Some(1),&body(42,999,1,96_000));
        assert_eq!(position.receiver_reading(0).unwrap().sample,200);
        set(&mut trace,1,0,0);trace.observe(7,Some(2),&body(42,100,1,48_000));
        assert_eq!(position.receiver_reading(0).unwrap().sample,200,"a reordered older request cannot overwrite a newer reading");
        set(&mut trace,3,0,1);trace.observe(7,Some(3),&body(42,999,1,48_000));
        assert!(position.receiver_reading(1).is_none());
        set(&mut trace,4,1,1);trace.observe(7,Some(4),&body(42,1000,1,48_000));
        assert_eq!(position.receiver_reading(1).unwrap().sample,1000);
        assert!(position.receiver_reading(0).is_none());
        let no_rate = bplist::encode(&Value::dict(vec![("streams",Value::array(vec![Value::dict(vec![
            ("type",Value::int(100)),("streamConnectionID",Value::int(42)),("sampleTime",Value::int(1100))])]))]));
        set(&mut trace,5,1,1);
        trace.observe(7,Some(5),&no_rate);
        assert_eq!(position.receiver_reading(1).unwrap().sample,1100);
        set(&mut trace,6,1,1);
        trace.observe(7,Some(6),&body(42,1200,1,0));
        assert_eq!(position.receiver_reading(1).unwrap().sample,1100);
    }

    #[test]
    fn media_clock_sampling_never_waits_for_the_feedback_writer() {
        let position=Arc::new(RtpPosition::default());
        let held=position.receiver.lock();
        let reader=position.clone();let (tx,rx)=std::sync::mpsc::channel();
        let task=std::thread::spawn(move||tx.send(reader.receiver_reading(0)).unwrap());
        let result=rx.recv_timeout(Duration::from_millis(250));
        drop(held);task.join().unwrap();
        assert!(matches!(result,Ok(None)),"diagnostic read must skip a busy writer");
    }

    #[test]
    fn resend_evidence_requires_the_full_request_and_nonzero_count() {
        let request = [0x80, 0xd5, 0, 1, 0xff, 0xff, 0, 2];
        assert_eq!(resend_request(&request), Some((1, 65535, 2)));
        for n in 0..8 { assert_eq!(resend_request(&request[..n]), None); }
        for (i, v) in [(0, 0x40), (1, 0xd6), (3, 0), (3, 2), (7, 0)] {
            let mut invalid = request;
            invalid[i] = v;
            assert_eq!(resend_request(&invalid), None);
        }
        assert_eq!(resend_request(&[0x80, 0xd5, 0, 1, 0, 2, 0, 3, 4]), None);
        let extended = [0x80, 0xd5, 0, 3, 0xff, 0xff, 0, 2, 1, 2, 3, 4, 5, 6, 7, 8];
        assert_eq!(resend_request(&extended), Some((3, 65535, 2)));
        assert_eq!(resend_request(&extended[..15]), None);
    }

    #[tokio::test]
    async fn cache_misses_leave_room_for_useful_replies_and_hits_go_first() {
        let ownership = crate::buffered_ownership::BufferedOwnership::default();
        ownership.publish(true);
        let cache = ResendCache::new(ownership.subscribe(), CACHE_PACKETS, true);
        cache.remember(102, cache.generation().unwrap(), vec![0x80, 0x66, 0, 102]);
        let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        socket.connect(peer.local_addr().unwrap()).await.unwrap();
        let mut budget = ResendBudget::default();
        let result = resend(&socket, None, &cache, 100, 3, &mut budget);
        let mut packet = [0; 16];
        let size = tokio::time::timeout(Duration::from_secs(1), peer.recv(&mut packet)).await.unwrap().unwrap();
        assert_eq!(&packet[..size], &[0x80, 0xd6, 4, 0, 0x80, 0x66, 0, 102]);
        assert_eq!((result.sent, result.futile_sent), (1, 2));
        assert!(result.max_sent_age_us.is_some());

        let mut suppressed = 0;
        for first in [200, 216] {
            suppressed += resend(&socket, None, &cache, first, 16, &mut budget).futile_limited;
        }
        assert_eq!(suppressed, 26);
        assert_eq!(budget.attempts, MAX_PER_SECOND - MAX_FUTILE_PER_SECOND - 1);
        let result = resend(&socket, None, &cache, 102, 1, &mut budget);
        assert_eq!(result.sent, 1);
    }

    #[tokio::test]
    async fn resend_cache_expires_packets_and_bounds_each_request() {
        let ownership = crate::buffered_ownership::BufferedOwnership::default();
        ownership.publish(true);
        let cache = ResendCache::new(ownership.subscribe(), CACHE_PACKETS, true);
        let generation = cache.generation().unwrap();
        for seq in 0..=CACHE_PACKETS as u16 {
            cache.remember(seq, generation, vec![0x80, 0x66]);
        }
        assert!(cache.response(0, generation).is_none());
        cache.packets.lock().front_mut().unwrap().sent_at = Instant::now() - CACHE_AGE - Duration::from_millis(1);
        assert!(cache.response(1, generation).is_none());
        let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        socket.connect(peer.local_addr().unwrap()).await.unwrap();
        let mut budget = ResendBudget { attempts: 2, ..Default::default() };
        let result = resend(&socket, None, &cache, 2, u16::MAX, &mut budget);
        assert_eq!((result.hits, result.sent, result.misses, result.send_errors), (16, 2, 0, 0));
        assert_eq!(result.skipped, u64::from(u16::MAX) - 2);
        assert_eq!(budget.attempts, 0);
    }

    #[test]
    fn resend_pause_waits_for_a_write_and_blocks_later_writes() {
        let ownership = crate::buffered_ownership::BufferedOwnership::default();
        ownership.publish(true);
        let cache = Arc::new(ResendCache::new(ownership.subscribe(), CACHE_PACKETS, true));
        let generation = cache.generation().unwrap();
        let (writing, entered) = std::sync::mpsc::channel();
        let (release, finish) = std::sync::mpsc::channel();
        let sender = cache.clone();
        let write = std::thread::spawn(move || sender.with_send(generation, || {
            writing.send(()).unwrap();
            finish.recv_timeout(Duration::from_secs(2)).unwrap();
        }));
        entered.recv_timeout(Duration::from_secs(2)).unwrap();
        let (pausing, started) = std::sync::mpsc::channel();
        let (paused, done) = std::sync::mpsc::channel();
        let retiring = cache.clone();
        let pause = std::thread::spawn(move || {
            pausing.send(()).unwrap();
            retiring.set_active(false);
            paused.send(()).unwrap();
        });
        started.recv_timeout(Duration::from_secs(2)).unwrap();
        assert_eq!(done.recv_timeout(Duration::from_millis(30)), Err(std::sync::mpsc::RecvTimeoutError::Timeout));
        release.send(()).unwrap();
        assert_eq!(write.join().unwrap(), Some(()));
        done.recv_timeout(Duration::from_secs(2)).unwrap();
        pause.join().unwrap();
        assert!(cache.with_send(generation, || panic!("paused sender wrote a packet")).is_none());
    }

    #[tokio::test]
    async fn prepared_control_observer_waits_for_sender_install_before_replying() {
        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let local = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
        let address = local.local_addr().unwrap();
        local.connect(peer.local_addr().unwrap()).await.unwrap();
        let ownership = crate::buffered_ownership::BufferedOwnership::default();
        ownership.publish(true);
        let observer = ControlObserver::start(local, "pending AAC".into(), ownership.subscribe(),
            false, None, None, false);
        let request = [0x80, 0xd5, 0, 1, 0, 9, 0, 1];
        let mut reply = [0; 16];
        peer.send_to(&request, address).await.unwrap();
        assert!(tokio::time::timeout(Duration::from_millis(50), peer.recv_from(&mut reply)).await.is_err());
        assert_eq!(observer.requests.load(Ordering::Relaxed), 1);
        observer.set_resend_active(true);
        peer.send_to(&request, address).await.unwrap();
        let (size, _) = tokio::time::timeout(Duration::from_secs(1), peer.recv_from(&mut reply)).await.unwrap().unwrap();
        assert_eq!(&reply[..size], &[0x80, 0xd6, 4, 0, 0, 9, 0, 0]);
    }

    #[tokio::test]
    async fn listener_without_peer_port_accepts_extended_request_only_from_session_address() {
        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let other = UdpSocket::bind("127.0.0.2:0").await.unwrap();
        let local = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
        let address = local.local_addr().unwrap();
        let ownership = crate::buffered_ownership::BufferedOwnership::default();
        ownership.publish(true);
        let observer = ControlObserver::start(local, "PCM test".into(), ownership.subscribe(), true,
            Some(peer.local_addr().unwrap().ip()), None, true);
        observer.remember_sent(9, observer.generation().unwrap(), vec![0x80, 100, 0, 9]);
        let request = [0x80, 0xd5, 0, 3, 0, 9, 0, 1, 1, 2, 3, 4, 5, 6, 7, 8];
        other.send_to(&request, address).await.unwrap();
        peer.send_to(&request, address).await.unwrap();
        let mut buf = [0; 16];
        let (n, origin) = tokio::time::timeout(Duration::from_secs(1), peer.recv_from(&mut buf)).await.unwrap().unwrap();
        assert_eq!(origin, address);
        assert_eq!(&buf[..n], &[0x80, 0xd6, 4, 0, 0x80, 100, 0, 9]);
        assert!(tokio::time::timeout(Duration::from_millis(20), other.recv(&mut buf)).await.is_err());
        assert_eq!(observer.requests.load(Ordering::Relaxed), 1);
    }

    #[tokio::test]
    async fn quoted_control_refusal_keeps_the_original_send_time_and_grant() {
        fn error_pending(socket: &UdpSocket) -> bool {
            // Inspect readiness without taking SO_ERROR or consuming the observer's ICMP quote.
            let mut fd = libc::pollfd { fd: socket.as_raw_fd(), events: 0, revents: 0 };
            assert!(unsafe { libc::poll(&mut fd, 1, 0) } >= 0);
            fd.revents & libc::POLLERR != 0
        }

        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let local = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
        local.connect(peer.local_addr().unwrap()).await.unwrap();
        let ownership = crate::buffered_ownership::BufferedOwnership::default();
        ownership.publish(true);
        let (refusal, mut observed) = watch::channel(None);
        let refusals = Arc::new(UdpRefusals::enable(&local, 20, refusal).unwrap());
        // Keep the port reserved while rejecting datagrams from local.
        peer.connect(peer.local_addr().unwrap()).await.unwrap();
        assert_eq!(refusals.send(&local, &[1; 20], Some(0)).unwrap(), 20);
        let next_attempt = Instant::now();
        ownership.publish(false);
        ownership.publish(true);
        let _observer = ControlObserver::start(local.clone(), "AAC control test".into(),
            ownership.subscribe(), false, None, Some(refusals.clone()), true);
        let first = *tokio::time::timeout(Duration::from_secs(1), observed.wait_for(Option::is_some))
            .await.unwrap().unwrap();
        let first = first.unwrap();
        assert!(first.at <= next_attempt);
        assert_eq!(first.generation, 0);

        assert_eq!(refusals.send(&local, &[2; 20], None).unwrap(), 20);
        assert!(error_pending(&local), "missing unowned loopback refusal");
        assert!(tokio::time::timeout(Duration::from_millis(350), observed.changed()).await.is_err());
        // Silence alone does not mean the observer has drained the unowned
        // refusal. Otherwise that errno can surface on the next grant's send.
        tokio::time::timeout(Duration::from_secs(1), async {
            while error_pending(&local) { tokio::time::sleep(Duration::from_millis(5)).await; }
        }).await.expect("control observer did not drain the unowned refusal");
        assert!(!observed.has_changed().unwrap());
        assert_eq!(refusals.send(&local, &[3; 20], Some(1)).unwrap(), 20);
        let fresh = *tokio::time::timeout(Duration::from_secs(1),
            observed.wait_for(|value| value.is_some_and(|refusal| refusal.generation == 1))).await.unwrap().unwrap();
        assert!(fresh.unwrap().at >= next_attempt);
    }

    #[tokio::test]
    async fn connected_control_socket_ignores_other_peers_and_logs_cache_misses() {
        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let other = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let local = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
        local.connect(peer.local_addr().unwrap()).await.unwrap();
        let addr = local.local_addr().unwrap();
        let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel();
        let count = Arc::new(AtomicU64::new(0));
        let ownership = crate::buffered_ownership::BufferedOwnership::default();
        ownership.publish(true);
        let cache = Arc::new(ResendCache::new(ownership.subscribe(), CACHE_PACKETS, true));
        let reader = tokio::spawn(observe_control(local.clone(), None, "RTSP#9".into(), count.clone(),
            cache, Arc::new(Mutex::new(ResendTotals::default())), None,
            move |line| { tx.send(line.to_owned()).unwrap(); }));
        other.send_to(&[0x80, 0xd5, 0, 1, 0, 0, 0, 9], addr).await.unwrap();
        peer.send_to(&[0x80, 0xd5, 0, 1, 0, 1, 0, 2], addr).await.unwrap();
        let line = tokio::time::timeout(Duration::from_secs(1), rx.recv()).await.unwrap().unwrap();
        assert!(line.contains("RTSP#9 RX=0xD5") && line.contains("firstMissingSeq=1 count=2"));
        assert!(line.contains("lengthWordsMinusOne=1") && !line.contains("requestSeq"));
        assert!(line.contains("cacheHits=0 cacheMisses=2 d6Sent=0 d6SendErrors=0"));
        assert_eq!(count.load(Ordering::Relaxed), 1);
        for seq in [1u8, 2] {
            let mut response = [0; 16];
            let n = tokio::time::timeout(Duration::from_secs(1), peer.recv(&mut response)).await.unwrap().unwrap();
            assert_eq!(&response[..n], &[0x80, 0xd6, 4, 0, 0, seq, 0, 0]);
        }
        assert_eq!(local.send(&[0x80, 0xd4]).await.unwrap(), 2);
        let mut sync = [0; 16];
        let (n, source) = peer.recv_from(&mut sync).await.unwrap();
        assert_eq!((&sync[..n], source), (&[0x80, 0xd4][..], addr));
        reader.abort();
        let _ = reader.await;
    }

    #[test]
    fn feedback_keeps_raw_clock_values_separate_and_reports_new_fields_immediately() {
        let mut trace = FeedbackTrace::default();
        for _ in 0..2 { assert!(trace.observe(1, Some(2), &[]).unwrap().contains("empty_body")); }
        assert!(trace.observe(1, Some(3), &[]).is_none());
        let response = |streams| bplist::encode(&Value::dict(vec![("streams", Value::array(streams))]));
        let video = Value::dict(vec![("type", Value::int(110))]);
        assert!(trace.observe(1, None, &response(vec![video])).unwrap().contains("no_audio_stream"));
        let primary = Value::dict(vec![("type", Value::int(102)), ("streamConnectionID", Value::int(42)),
            ("sr", Value::real(47999.75)), ("mediaTime", Value::int(512)), ("wallTime", Value::int(9007199254740993))]);
        let alternate = Value::dict(vec![("type", Value::int(103)), ("sr", Value::int(48000)),
            ("sampleTime", Value::int(0)), ("timestamp", Value::int(4294967295)), ("timestampRawNs", Value::int(123456))]);
        let body = response(vec![primary, alternate]);
        let line = trace.observe(1, Some(8), &body).unwrap();
        assert!(line.contains("RTSP#1 CSeq=Some(8)"));
        assert!(line.contains("type=102 streamConnectionID=42 sr="));
        assert!(line.contains("type=103 streamConnectionID=unknown attribution=unknown sr="));
        assert!(line.contains("sr=47999.75 mediaTime=512 wallTime=9007199254740993 sampleTime=NA"));
        assert!(line.contains("type=103") && line.contains("sr=48000 mediaTime=NA wallTime=NA sampleTime=0 timestamp=4294967295 timestampRawNs=123456"));
        assert!(trace.observe(1, None, &body).is_some());
        assert!(trace.observe(1, None, &body).is_none());
        assert!(FeedbackTrace::default().observe(2, Some(1), &body).unwrap().contains("RTSP#2"));
        assert!(trace.observe(1, None, b"broken").unwrap().contains("invalid_plist streamConnectionID=unknown attribution=unknown"));
    }

    #[test]
    fn feedback_reports_diplay_sample_rate_as_the_rtp_clock_rate() {
        let body = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(100)), ("streamConnectionID", Value::int(42)),
            ("sampleRate", Value::int(48_000)), ("sampleTime", Value::int(73_728)),
        ])]))]));
        let line = FeedbackTrace::default().observe(1, Some(1), &body).unwrap();
        assert!(line.contains("sr=48000"), "{line}");
    }

    #[test]
    fn feedback_progress_is_scoped_to_each_reported_audio_stream_and_rtsp_session() {
        let stream = |kind, id, sample: u32| Value::dict(vec![
            ("type", Value::int(kind)), ("streamConnectionID", Value::int(id)), ("sampleTime", Value::int(sample.into())),
        ]);
        let feedback = |streams| bplist::encode(&Value::dict(vec![("streams", Value::array(streams))]));
        let mut trace = FeedbackTrace::default();
        trace.observe(10, Some(1), &feedback(vec![stream(103, 7, u32::MAX - 15), stream(101, 8, 320)]));
        let line = trace.observe(10, Some(2), &feedback(vec![stream(103, 7, 16), stream(101, 8, 320)])).unwrap();
        assert!(line.contains("receiverSampleProgress=advanced receiverSampleDelta=Some(32)"), "{line}");
        assert!(line.contains("receiverSampleProgress=unchanged receiverSampleDelta=Some(0)"), "{line}");
        assert!(line.contains("receiver_audio=unknown"), "{line}");
        let line = trace.observe(10, Some(3), &feedback(vec![stream(103, 7, 48), stream(101, 8, 640), stream(101, 8, 960)])).unwrap();
        assert_eq!(line.matches("receiverSampleProgress=unknown").count(), 2, "{line}");
        let line = trace.observe(10, Some(4), &feedback(vec![stream(101, 8, 1280)])).unwrap();
        assert!(line.contains("receiverSampleProgress=first_report"), "{line}");
        let line = trace.observe(11, Some(1), &feedback(vec![stream(101, 8, 1600)])).unwrap();
        assert!(line.contains("receiverSampleProgress=first_report"), "{line}");
    }

    #[test]
    fn d4_write_totals_distinguish_udp_errors_and_do_not_count_short_writes_as_sent() {
        let mut counts = D4Counts::default();
        assert!(!counts.record(&Ok(20), 20));
        assert!(counts.record(&Ok(19), 20));
        for errno in [libc::EAGAIN, libc::ENOBUFS, libc::ECONNREFUSED, libc::EPIPE] {
            assert!(counts.record(&Err(io::Error::from_raw_os_error(errno)), 20));
        }
        assert_eq!((counts.attempted, counts.sent, counts.short, counts.would_block, counts.enobufs, counts.refused, counts.other),
            (6, 1, 1, 1, 1, 1, 1));
        assert_eq!(counts.last_errno, Some(libc::EPIPE));
    }

    #[test]
    fn d4_keeps_final_totals_when_periodic_reports_fill_the_queue() {
        let start = monotonic_nanos();
        let (mut trace, mut reports) = D4Trace::report_queue(start);
        let sent = Ok(20);
        let refused = Err(io::Error::from_raw_os_error(libc::ECONNREFUSED));
        trace.written_at(&sent, 20, start);
        trace.written_at(&refused, 20, start + 1);
        trace.written_at(&sent, 20, start + 2);
        trace.written_at(&sent, 20, start + D4_LOG_INTERVAL_NS + 1);
        trace.written_at(&sent, 20, start + 2 * D4_LOG_INTERVAL_NS + 1);
        drop(trace);

        let attempts: Vec<_> = std::iter::from_fn(|| reports.try_recv().ok()).map(|report| {
            (report.counts.attempted, report.counts.sent, report.counts.refused)
        }).collect();
        assert_eq!(attempts, vec![(1, 1, 0), (2, 1, 1), (4, 3, 1), (5, 4, 1)]);
        assert_eq!(reports.try_recv().unwrap_err(), mpsc::error::TryRecvError::Disconnected);
    }

    #[tokio::test]
    async fn d4_drains_final_totals_with_the_retired_engines_callback_context() {
        use crate::callback_context::{current, sync_scope, Context};

        let owner = Context::new(None);
        let owner_generation = owner.generation;
        let start = monotonic_nanos();
        let (seen, mut observations) = mpsc::unbounded_channel();
        let mut trace = sync_scope(owner, || D4Trace::drain_reports(start, move |report| {
            seen.send((current().map(|context| context.generation), report.counts.attempted)).unwrap();
        }));
        trace.written_at(&Ok(20), 20, start);
        trace.written_at(&Ok(20), 20, start + 1);
        // Retire the old stream before the single-threaded runtime first polls its log task.
        sync_scope(Context::new(None), || drop(trace));

        let observed = async {
            let mut rows = Vec::new();
            while let Some(report) = observations.recv().await { rows.push(report); }
            rows
        };
        assert_eq!(tokio::time::timeout(std::time::Duration::from_secs(1), observed).await.unwrap(),
            [(Some(owner_generation), 1), (Some(owner_generation), 2)]);
    }

    #[test]
    fn box_sync_matches_only_the_same_sender_and_audio_grant() {
        let position = Arc::new(RtpPosition::default());
        let source = FeedbackSource { target: ClockTarget { rtsp: 9, stream_id: 42, stream_type: 102, rate: 48_000 },
            high_accuracy: false, position: Arc::downgrade(&position), port_refusal: None };
        let body = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(102)), ("streamConnectionID", Value::int(42)),
            ("sr", Value::int(48_000)), ("sampleTime", Value::int(18720)),
        ])]))]));
        position.record(7, 48000);
        assert!(source.snapshot(7).box_sync.is_none());
        position.box_sync.get_or_init(|| Mutex::new(Some(BoxSync {
            generation: 7, rtp: 47000, ntp_ns: 1234, sent: true,
        })));
        let mut trace = FeedbackTrace::default();
        let mut before = source.snapshot(7);
        before.screen_owned = Some(false);
        let mut after = source.snapshot(7);
        after.screen_owned = Some(true);
        trace.set_observation_snapshots(Some(before), Some(after));
        let line = trace.observe(9, Some(1), &body).unwrap();
        assert!(line.contains("boxSyncRtp=47000 boxSyncNtpNs=1234 boxSyncSent=true"), "{line}");
        assert!(line.contains("screenPhoneBefore=Some(false) screenPhoneAfter=Some(true)"));
        let replacement = Arc::new(RtpPosition::default());
        replacement.record(7, 96000);
        let next = FeedbackSource { position: Arc::downgrade(&replacement), ..source.clone() };
        trace.set_observation_snapshots(Some(source.snapshot(7)), Some(next.snapshot(7)));
        assert!(trace.box_sync.is_none());
        position.record(8, 120000);
        assert!(source.snapshot(8).box_sync.is_none());
    }

    #[test]
    fn feedback_compares_both_sides_of_the_request_only_for_the_same_stream_and_ownership() {
        let position = Arc::new(RtpPosition::default());
        let source = FeedbackSource { target: ClockTarget { rtsp: 1, stream_id: 42, stream_type: 100, rate: 48_000 },
            high_accuracy: false, position: Arc::downgrade(&position), port_refusal: None };
        let row = |id, rate| Value::dict(vec![("type", Value::int(100)), ("streamConnectionID", Value::int(id)),
            ("sampleRate", Value::int(rate)), ("sampleTime", Value::int(i64::from(u32::MAX) - 99))]);
        let body = |rows| bplist::encode(&Value::dict(vec![("streams", Value::array(rows))]));
        let mut trace = FeedbackTrace::default();

        position.record(7, u32::MAX - 119);
        let before = source.snapshot(7);
        position.record(7, 100);
        let after = source.snapshot(7);
        let (before_ns, after_ns) = (before.mono_ns, after.mono_ns);
        trace.set_observation_snapshots(Some(before), Some(after));
        let line = trace.observe(1, Some(1), &body(vec![row(42, 48_000), row(43, 48_000)])).unwrap();
        assert!(line.contains("writtenAheadFramesBeforeQueue=-20 writtenAheadFramesAfterObservation=200"), "{line}");
        assert!(line.contains(&format!("beforeQueueMonoNs={before_ns} afterObservationMonoNs={after_ns}")), "{line}");
        assert_eq!(line.matches("writtenRtpBeforeQueue=").count(), 1);
        for invalid in [vec![row(42, 16_000)], vec![row(42, 48_000), row(42, 48_000)], vec![row(43, 48_000)]] {
            assert!(!trace.observe(1, Some(2), &body(invalid)).unwrap().contains("writtenRtpBeforeQueue="));
        }

        let before = source.snapshot(7);
        position.record(8, 200);
        trace.set_observation_snapshots(Some(before), Some(source.snapshot(8)));
        assert!(trace.comparison.is_none());
        assert!(source.snapshot(7).written_rtp.is_none());
        let replacement = Arc::new(RtpPosition::default());
        replacement.record(8, 400);
        let reused_id = FeedbackSource { position: Arc::downgrade(&replacement), ..source.clone() };
        trace.set_observation_snapshots(Some(source.snapshot(8)), Some(reused_id.snapshot(8)));
        assert!(trace.comparison.is_none());
    }

    #[test]
    fn buffered_feedback_pairs_borrowed_and_returned_samples_once_for_the_same_sender() {
        let position = Arc::new(RtpPosition::default());
        let target = ClockTarget { rtsp: 1, stream_id: 42, stream_type: 103, rate: 48_000 };
        let source = FeedbackSource { target, high_accuracy: false,
            position: Arc::downgrade(&position), port_refusal: None };
        let snapshot = |source: &FeedbackSource, owned, losses| {
            Some(source.snapshot_buffered_recovery(Ownership { owned, losses, ..Ownership::default() }))
        };
        let reply = |sample, ids: &[i64]| bplist::encode(&Value::dict(vec![("streams", Value::array(
            ids.iter().map(|&id| Value::dict(vec![("type", Value::int(103)),
                ("streamConnectionID", Value::int(id)), ("sampleTime", Value::int(sample))])).collect()
        ))]));
        let mut trace = FeedbackTrace::new(true);
        let mut observe = |before, after, cseq, sample, ids: &[i64]| {
            trace.set_observation_snapshots(before, after);
            trace.observe(target.rtsp, Some(cseq), &reply(sample, ids)).unwrap_or_default()
        };
        position.record(4, 100);
        assert!(!observe(snapshot(&source, false, 5), snapshot(&source, false, 5), 1, 120, &[42]).contains("ID9-298"));
        assert!(!observe(snapshot(&source, false, 5), snapshot(&source, true, 5), 2, 130, &[42]).contains("ID9-298"));
        assert!(!observe(snapshot(&source, true, 5), snapshot(&source, true, 5), 3, 140, &[42]).contains("ID9-298"));
        position.record(5, 170);
        assert!(!observe(snapshot(&source, true, 5), snapshot(&source, true, 5), 4, 150, &[42, 42]).contains("ID9-298"));
        let line = observe(snapshot(&source, true, 5), snapshot(&source, true, 5), 5, 160, &[42, 43]);
        assert!(line.contains("ID9-298 ownership_return generation=5"), "{line}");
        assert!(line.contains("beforePhase=borrowed beforeGeneration=5 beforeCSeq=Some(1) beforeSampleTime=120 beforeWrittenRtp=100"), "{line}");
        assert!(line.contains("beforeRtpGeneration=4"), "{line}");
        assert!(line.contains("afterCSeq=Some(5) afterSampleTime=160 afterWrittenRtp=170"), "{line}");
        assert!(!observe(snapshot(&source, true, 5), snapshot(&source, true, 5), 6, 161, &[42]).contains("ID9-298"));

        let replacement = Arc::new(RtpPosition::default());
        replacement.record(6, 250);
        let replacement_source = FeedbackSource { position: Arc::downgrade(&replacement), ..source.clone() };
        let delayed = observe(snapshot(&source, true, 5), snapshot(&replacement_source, true, 6), 7, 190, &[42]);
        assert!(delayed.contains("receiverSampleProgress=untracked receiverSampleDelta=None"), "{delayed}");
        assert!(!delayed.contains("writtenRtpAfterObservation="), "{delayed}");
        assert!(!delayed.contains("ID9-298"), "{delayed}");
        let new_stream = observe(snapshot(&replacement_source, true, 6), snapshot(&replacement_source, true, 6), 8, 205, &[42]);
        assert!(new_stream.contains("receiverSampleProgress=untracked receiverSampleDelta=None"), "{new_stream}");
        assert!(!new_stream.contains("ID9-298"), "{new_stream}");
        replacement.record(7, 300);
        let line = observe(snapshot(&replacement_source, true, 7), snapshot(&replacement_source, true, 7), 9, 221, &[42]);
        assert!(line.contains("beforePhase=before_loss beforeGeneration=6 beforeCSeq=Some(8)"), "{line}");
        replacement.record(9, 350);
        assert!(!observe(snapshot(&replacement_source, true, 9), snapshot(&replacement_source, true, 9), 10, 310, &[42]).contains("ID9-298"));
    }

    #[test]
    fn feedback_without_an_id_after_rebuild_never_inherits_the_previous_main_stream() {
        let mut trace = FeedbackTrace::default();
        for (rtsp, cseq, id) in [(3, 10, Some(91)), (3, 12, Some(92)), (3, 13, None), (4, 1, None)] {
            let mut fields = vec![("type", Value::int(102))];
            if let Some(id) = id { fields.push(("streamConnectionID", Value::int(id))); }
            let body = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(fields)]))]));
            let line = trace.observe(rtsp, Some(cseq), &body).unwrap();
            assert!(line.contains(&format!("RTSP#{rtsp} CSeq=Some({cseq})")));
            match id {
                Some(n) => assert!(line.contains(&format!("streamConnectionID={n} "))),
                None => assert!(line.contains("type=102 streamConnectionID=unknown attribution=unknown")),
            }
        }
    }

    #[test]
    fn high_accuracy_feedback_tracks_only_the_current_unique_stream_and_handles_sample_wrap() {
        let body = |rows: &[(i64, i64, i64)]| bplist::encode(&Value::dict(vec![
            ("streams", Value::array(rows.iter().map(|&(id, sample, raw)| Value::dict(vec![
                ("type", Value::int(102)), ("streamConnectionID", Value::int(id)),
                ("sampleTime", Value::int(sample)), ("timestampRawNs", Value::int(raw)),
            ])).collect())),
        ]));
        let mut trace = FeedbackTrace::default();
        trace.set_clock_target(Some((ClockTarget { rtsp: 3, stream_id: 91, stream_type: 102, rate: 48_000 }, 0)));
        let start = (1i64 << 32) - 24_000;
        let raw = 9_007_199_254_740_995;
        assert!(!trace.observe(3, Some(1), &body(&[(91, start, raw)])).unwrap().contains("rateHz="));
        let line = trace.observe(3, Some(2), &body(&[(91, 24_048, raw + 1_000_000_000)])).unwrap();
        assert!(line.contains("rateHz=48048.000 sampleClockOffsetNs=-1000000"), "{line}");
        let duplicate = trace.observe(3, Some(3), &body(&[(91, 72_096, raw + 2_000_000_000); 2])).unwrap();
        assert!(!duplicate.contains("rateHz="));
        trace.set_clock_target(Some((ClockTarget { rtsp: 3, stream_id: 92, stream_type: 102, rate: 48_000 }, 1)));
        let retired = trace.observe(3, Some(4), &body(&[(91, 72_096, raw + 2_000_000_000)])).unwrap();
        assert!(!retired.contains("rateHz="));
        let replaced = trace.observe(3, Some(5), &body(&[(92, 72_096, raw + 2_000_000_000)])).unwrap();
        assert!(!replaced.contains("rateHz="));
        let implausible = trace.observe(3, Some(6), &body(&[(92, 2, raw + 3_000_000_000)])).unwrap();
        assert!(!implausible.contains("rateHz="));
    }

    #[test]
    fn high_accuracy_feedback_recovers_after_a_receiver_clock_reset() {
        let stream = |sample, raw| Value::dict(vec![("sampleTime", Value::int(sample)), ("timestampRawNs", Value::int(raw))]);
        let mut clock = SampleClock::default();
        assert_eq!(clock.estimate(&stream(48_000, 30_000_000_000), 48_000), None);
        assert_eq!(clock.estimate(&stream(1, 29_000_000_000), 48_000), None);
        assert_eq!(clock.estimate(&stream(96_000, 31_000_000_000), 48_000), Some((48_000.0, 0)));
        assert_eq!(clock.estimate(&stream(0, 1_000_000_000), 48_000), None);
        assert_eq!(clock.estimate(&stream(48_000, 2_000_000_000), 48_000), Some((48_000.0, 0)));
    }
}
