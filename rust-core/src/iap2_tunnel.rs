//! iAP2 DataStream. Receivers can reply here or on the RTSP channel.
use bytes::{Buf, Bytes, BytesMut};
use std::sync::Arc;
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;
use tokio::sync::oneshot;

use crate::airplay::{random_positive_i64, SocketProvider};
use crate::bplist::{self, Value};
use crate::rtsp::{ControlCipher, RequestError, RtspChannel, RtspMessage};
use crate::shutdown::EngineShutdown;

const STREAM_TYPE: i64 = 130;
const CLIENT_UUID: &str = "E9459FD0-BCAD-4C45-820F-1E72447EF2F2";
const HEADER_BYTES: usize = 32;

#[derive(Clone)]
pub(crate) struct Target {
    pub diplay: bool,
    pub host: String,
    pub factory: Arc<dyn SocketProvider>,
    pub shared: [u8; 32],
}

pub(crate) struct Tunnel {
    socket: TcpStream,
    cipher: ControlCipher,
    allocation: Allocation,
    sequence: u64,
    incoming: Incoming,
}

pub(crate) enum Packet {
    Sync([u8; 8]),
    Comm(u64, Bytes),
    Ignored,
}

// A select! can cancel the read at any await. Both levels of partial data
// and the generation of their first byte belong to this allocation.
#[derive(Default)]
struct Incoming {
    wire: BytesMut,
    wire_generation: u64,
    last_read: u64,
    plain: BytesMut,
    plain_generation: u64,
    last_record: u64,
}

impl Incoming {
    fn append(&mut self, bytes: &[u8], generation: u64) {
        self.last_read = generation;
        if self.wire.is_empty() { self.wire_generation = generation; }
        self.wire.extend_from_slice(bytes);
    }

    fn next(&mut self, cipher: &mut ControlCipher) -> Result<Option<Packet>, String> {
        loop {
            if self.plain.len() >= 4 {
                let len = (&self.plain[..]).get_u32() as usize;
                if !(HEADER_BYTES..=HEADER_BYTES + u16::MAX as usize).contains(&len) {
                    return Err(format!("type 130 invalid package size {len}"));
                }
                if self.plain.len() >= len {
                    let package = self.plain.split_to(len).freeze();
                    let generation = self.plain_generation;
                    self.plain_generation = self.last_record;
                    return Ok(Some(match &package[4..8] {
                        b"sync" if len == HEADER_BYTES && package[16..20] == [0; 4] =>
                            Packet::Sync(package[20..28].try_into().unwrap()),
                        b"sync" | b"rply" => Packet::Ignored,
                        _ if &package[16..20] == b"comm" && len > HEADER_BYTES =>
                            Packet::Comm(generation, package.slice(HEADER_BYTES..)),
                        _ => Packet::Ignored,
                    }));
                }
            }
            if self.wire.len() < 2 { return Ok(None); }
            let size = 2 + (&self.wire[..]).get_u16_le() as usize + 16;
            if self.wire.len() < size { return Ok(None); }
            let (bytes, _) = cipher.decrypt(&self.wire.split_to(size))?;
            if self.plain.is_empty() { self.plain_generation = self.wire_generation; }
            self.last_record = self.wire_generation;
            self.wire_generation = self.last_read;
            self.plain.extend_from_slice(&bytes);
        }
    }
}

#[derive(Debug)]
pub(crate) struct OpenError {
    pub message: String,
    pub allows_fallback: bool,
}

struct Allocation {
    diplay: bool,
    control: Arc<RtspChannel>,
    id: i64,
    armed: bool,
}

impl Target {
    pub async fn open(self, control: Arc<RtspChannel>, shutdown: Arc<EngineShutdown>) -> Result<Tunnel, OpenError> {
        let (ready, result) = oneshot::channel();
        // The writer can be aborted with SETUP in flight. Finish the bounded
        // transaction on its original channel and retire any unused allocation.
        crate::callback_context::spawn(async move {
            let result = self.allocate(control, &shutdown, &ready).await;
            let _ = ready.send(result);
        });
        result.await.map_err(|_| OpenError {
            message: "type 130 setup task closed".into(), allows_fallback: false,
        })?
    }

    async fn allocate(self, control: Arc<RtspChannel>, shutdown: &EngineShutdown,
        ready: &oneshot::Sender<Result<Tunnel, OpenError>>,
    ) -> Result<Tunnel, OpenError> {
        let seed = random_positive_i64();
        let id = random_positive_i64();
        let body = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(STREAM_TYPE)), ("clientTypeUUID", Value::str(CLIENT_UUID)),
            ("seed", Value::int(seed)), ("streamConnectionID", Value::int(id)),
        ])]))]));
        let check = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
            shutdown.while_running(|| control.while_session_live(|| (!ready.is_closed()).then(write)))
                .flatten().flatten()
        };
        let reply = control.request_plist_while("SETUP", control.absolute_session_uri().unwrap_or("/"),
            &body, Duration::from_secs(2), Some(&check)).await;
        match &reply {
            Err(RequestError::Withdrawn) => return Err(OpenError {
                message: "type 130 setup cancelled before write".into(), allows_fallback: false,
            }),
            // The receiver explicitly rejected this single-stream transport offer.
            Ok(reply) if matches!(reply.status(), 400 | 451 | 461) &&
                (self.diplay || explicit_rejection(reply)) => return Err(OpenError {
                message: format!("SETUP status={}", reply.status()), allows_fallback: true,
            }),
            _ => {}
        }

        let diplay = self.diplay;
        let mut allocation = Allocation { diplay, control: control.clone(), id, armed: true };
        let mut conflicting_id = false;
        let setup_replied = reply.is_ok();
        let startup_live = || !shutdown.requested() && !ready.is_closed() && control.session_is_live();
        let connected: Result<(TcpStream, ControlCipher), String> = async {
            let reply = reply.map_err(|err| err.to_string())?;
            let port = setup_port(&reply, id, &mut conflicting_id, diplay)?;
            if !startup_live() { return Err("type 130 startup cancelled".into()); }
            // A started blocking dial cannot be aborted. Drop its socket before
            // releasing the receiver's port so the dial cannot race its reuse.
            let data = self.connect(&control, seed, port).await?;
            if !startup_live() { return Err("type 130 startup cancelled during TCP connect".into()); }
            Ok(data)
        }.await;
        match connected {
            Ok((socket, cipher)) => Ok(Tunnel { socket, cipher, allocation, sequence: 1, incoming: Incoming::default() }),
            Err(error) => {
                allocation.armed = false;
                let cleanup = retire(&control, id, Retirement::rollback(diplay)).await;
                // A lost SETUP reply does not rule out an allocation that finishes after cleanup.
                let allows_fallback = setup_replied && cleanup.is_ok() && !conflicting_id &&
                    (diplay || startup_live());
                Err(OpenError { message: format!("{error}; type 130 cleanup={cleanup:?}"), allows_fallback })
            }
        }
    }

    async fn connect(self, control: &RtspChannel, seed: i64, port: u16) -> Result<(TcpStream, ControlCipher), String> {
        let read_key = crate::mic_probe::input_key(&self.shared, seed as u64);
        let write_key = crate::airplay::stream_key(&self.shared, seed as u64);
        let socket = tokio::task::spawn_blocking(move || self.factory.open_tcp(&self.host, port, 2500)).await
            .map_err(|error| format!("type 130 connect task: {error}"))?.ok_or("type 130 TCP connect failed")?;
        crate::emit_log(&format!("IAP-TUNNEL: type 130 connected RTSP#{} dataPort={port}", control.trace_id()));
        Ok((socket, ControlCipher::new(read_key, write_key)))
    }
}

// A negative status accompanied by an allocation is not a clean transport rejection.
fn explicit_rejection(reply: &RtspMessage) -> bool {
    reply.first_line.starts_with("RTSP/") && (reply.body.is_empty() ||
        bplist::parse_rtsp(&reply.body).is_ok_and(|root| root.as_dict().is_some() &&
            ["streams", "type", "dataPort", "streamID", "streamConnectionID"].iter()
                .all(|key| root.get(key).is_none())))
}

// Value::get returns the first match. Do not let a second, contradictory field
// authorize a new transport, even when the first connection ID was correct.
fn corsair_scope(root: &Value, id: i64) -> bool {
    let valid = |row: &Value| {
        let Some(fields) = row.as_dict() else { return false };
        ["streams", "type", "streamID", "streamConnectionID", "dataPort", "status"].iter()
            .all(|key| fields.iter().filter(|(k, _)| k.as_str() == Some(*key)).take(2).count() <= 1) &&
            row.get("type").is_none_or(|v| v.as_int() == Some(STREAM_TYPE)) &&
            row.get("streamConnectionID").is_none_or(|v| v.as_int() == Some(id)) &&
            row.get("streamID").is_none_or(|v| v.as_int() == Some(1))
    };
    valid(root) && root.get("streams").is_none_or(|streams| matches!(streams.as_array().map(Vec::as_slice),
        Some([row]) if row.get("streams").is_none() && valid(row)))
}

fn setup_port(reply: &RtspMessage, id: i64, conflicting_id: &mut bool, diplay: bool) -> Result<u16, String> {
    if diplay && reply.status() != 200 { return Err(format!("SETUP status={}", reply.status())); }
    let parsed = bplist::parse_rtsp(&reply.body);
    if !diplay {
        // An empty reply alone never authorizes POST. A subsequent scoped
        // TEARDOWN can still prove retirement if no conflicting ID was returned.
        *conflicting_id = !reply.first_line.starts_with("RTSP/") || (!reply.body.is_empty() &&
            !parsed.as_ref().is_ok_and(|root| corsair_scope(root, id)));
        if *conflicting_id { return Err("ambiguous Corsair type 130 SETUP".into()); }
        if reply.status() != 200 { return Err(format!("SETUP status={}", reply.status())); }
    }
    let response = parsed.map_err(|error| format!("SETUP plist: {error}"))?;
    let streams = response.get("streams").and_then(Value::as_array).ok_or("SETUP missing streams")?;
    *conflicting_id = streams.iter().any(|stream| {
        stream.get("type").and_then(Value::as_int) == Some(STREAM_TYPE) &&
            stream.get("streamConnectionID").and_then(Value::as_int).is_some_and(|other| other != id)
    });
    crate::resource_trace::validate_ack("IAP_TUNNEL_SETUP", reply)?;
    let [stream] = streams.as_slice() else { return Err("SETUP expected one data stream".into()); };
    if stream.get("type").and_then(Value::as_int) != Some(STREAM_TYPE)
        || stream.get("streamID").and_then(Value::as_int) != Some(1)
        || stream.get("streamConnectionID").is_some_and(|value| value.as_int() != Some(id)) {
        return Err("SETUP returned an unrelated data stream".into());
    }
    if stream.get("status").is_some_and(|status| status.as_int() != Some(0)) {
        return Err("SETUP rejected type 130 stream".into());
    }
    stream.get("dataPort").and_then(crate::airplay::valid_port)
        .ok_or_else(|| "SETUP missing valid dataPort".into())
}

#[derive(PartialEq)]
enum Retirement { Corsair, DiPlayRollback, DiPlayEstablished }

impl Retirement {
    fn rollback(diplay: bool) -> Self {
        if diplay { Self::DiPlayRollback } else { Self::Corsair }
    }
}

async fn retire(control: &RtspChannel, id: i64, mode: Retirement) -> Result<(), String> {
    let body = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
        ("type", Value::int(STREAM_TYPE)), ("streamConnectionID", Value::int(id)),
    ])]))]));
    let check = |write: &mut dyn FnMut() -> std::io::Result<usize>| control.while_session_live(write);
    let reply = control.request_plist_while("TEARDOWN", control.absolute_session_uri().unwrap_or("/"),
        &body, Duration::from_secs(2), Some(&check)).await.map_err(|error| error.to_string())?;
    crate::resource_trace::validate_ack("IAP_TUNNEL_TEARDOWN", &reply)?;
    // DiPlay tears down the single active stream by type and returns an empty
    // 200. Accept that response only for a data socket we actually established.
    // Startup rollback still needs explicit confirmation before POST fallback.
    if mode == Retirement::DiPlayEstablished && reply.body.is_empty() {
        crate::emit_log(&format!("IAP-TUNNEL: RTSP#{} DiPlay type 130 TEARDOWN accepted streamConnectionID={id}", control.trace_id()));
        return Ok(());
    }
    let root = bplist::parse_rtsp(&reply.body).map_err(|_| "type 130 retirement lacks a scoped reply")?;
    if mode == Retirement::Corsair && !corsair_scope(&root, id) {
        return Err("ambiguous Corsair type 130 TEARDOWN".into());
    }
    let matches_stream = |row: &Value| row.get("type").and_then(Value::as_int) == Some(STREAM_TYPE) &&
        row.get("streamConnectionID").and_then(Value::as_int) == Some(id);
    let confirmed = match root.get("streams") {
        Some(streams) => match streams.as_array().map(Vec::as_slice) {
            Some([row]) => matches_stream(row) && row.get("status").is_none_or(|status| status.as_int() == Some(0)),
            _ => false,
        },
        None => matches_stream(&root),
    };
    if !confirmed { return Err("type 130 retirement did not acknowledge the requested stream".into()); }
    crate::emit_log(&format!("IAP-TUNNEL: RTSP#{} scoped TEARDOWN confirmed streamConnectionID={id}", control.trace_id()));
    Ok(())
}

impl Drop for Allocation {
    fn drop(&mut self) {
        if self.armed && self.control.session_is_live() && tokio::runtime::Handle::try_current().is_ok() {
            let control = self.control.clone();
            let id = self.id;
            let mode = Retirement::rollback(self.diplay);
            crate::callback_context::spawn(async move {
                if let Err(error) = retire(&control, id, mode).await {
                    crate::emit_log(&format!("IAP-TUNNEL: RTSP#{} scoped cleanup unconfirmed: {error}", control.trace_id()));
                }
            });
        }
    }
}

impl Tunnel {
    pub(crate) async fn retire(self) -> Result<(), String> {
        let Self { socket, mut allocation, .. } = self;
        allocation.armed = false;
        let diplay = allocation.diplay;
        let control = allocation.control.clone();
        let id = allocation.id;
        // Complete a started scoped request even if the writer waiting on it is cancelled.
        crate::callback_context::spawn(async move {
            let mode = if diplay { Retirement::DiPlayEstablished } else { Retirement::Corsair };
            let result = retire(&control, id, mode).await;
            // A still-open data socket lets the receiver close it as part of
            // the scoped teardown without first seeing an unexpected reset.
            drop(socket);
            result
        }).await
            .map_err(|error| format!("type 130 retirement task: {error}"))?
    }

    pub(crate) async fn read_packet(&mut self, generation: impl Fn() -> u64) -> Result<Packet, String> {
        let mut chunk = [0; 4096];
        loop {
            if let Some(packet) = self.incoming.next(&mut self.cipher)? { return Ok(packet); }
            let n = self.socket.read(&mut chunk).await.map_err(|e| format!("type 130 TCP: {e}"))?;
            if n == 0 { return Err("type 130 peer closed TCP".into()); }
            self.incoming.append(&chunk[..n], generation());
        }
    }

    pub(crate) async fn reply_sync(&mut self, sequence: [u8; 8]) -> Result<(), String> {
        let mut package = [0; HEADER_BYTES];
        package[..4].copy_from_slice(&(HEADER_BYTES as u32).to_be_bytes());
        package[4..8].copy_from_slice(b"rply");
        package[20..28].copy_from_slice(&sequence);
        self.write_package(&package, None).await.map(|_| ())
    }

    #[cfg(test)]
    pub async fn write(&mut self, bytes: &[u8]) -> Result<(), String> {
        self.write_guarded(bytes, None).await.map(|_| ())
    }

    pub(crate) async fn write_guarded(
        &mut self, bytes: &[u8], start: Option<&crate::wifi_iap2::WriteStart>,
    ) -> Result<bool, String> {
        let mut package = vec![0; HEADER_BYTES];
        let length = (HEADER_BYTES + bytes.len()) as u32;
        package[..4].copy_from_slice(&length.to_be_bytes());
        package[16..20].copy_from_slice(b"comm");
        package[20..28].copy_from_slice(&self.sequence.to_be_bytes());
        package.extend_from_slice(bytes);
        let written = self.write_package(&package, start).await?;
        if written { self.sequence = self.sequence.wrapping_add(1); }
        Ok(written)
    }

    async fn write_package(&mut self, package: &[u8], start: Option<&crate::wifi_iap2::WriteStart>) -> Result<bool, String> {
        let (wire, counter) = self.cipher.preview_encrypt(package);
        tokio::time::timeout(Duration::from_secs(3), async {
            let offset = if let Some(start) = start {
                match start.prefix(wire.len(), || self.socket.writable(), || self.socket.try_write(&wire), Some(&self.allocation.control)).await? {
                    Some(count) => count,
                    None => return Ok(false),
                }
            } else { 0 };
            self.cipher.commit_encrypt(counter);
            if let Some(start) = start.filter(|start| start.tracks_write()) {
                start.finish_tracked(wire.len(), offset, || self.socket.writable(), |at| self.socket.try_write(&wire[at..])).await?;
            } else {
                self.socket.write_all(&wire[offset..]).await?;
            }
            Ok::<_, std::io::Error>(true)
        }).await
            .map_err(|_| "type 130 write timeout".to_string())?
            .map_err(|error| format!("type 130 write failed: {error}"))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::TcpListener;

    struct Loopback;
    impl SocketProvider for Loopback {
        fn open_tcp(&self, host: &str, port: u16, _: u32) -> Option<TcpStream> {
            assert_eq!(host, "127.0.0.1");
            let socket = std::net::TcpStream::connect((host, port)).ok()?;
            socket.set_nonblocking(true).ok()?;
            let _runtime = crate::TOKIO_RT.enter();
            TcpStream::from_std(socket).ok()
        }
        fn open_udp(&self, _: &str, _: u16) -> Option<tokio::net::UdpSocket> { None }
    }

    struct NoDataSocket;
    impl SocketProvider for NoDataSocket {
        fn open_tcp(&self, _: &str, _: u16, _: u32) -> Option<TcpStream> { None }
        fn open_udp(&self, _: &str, _: u16) -> Option<tokio::net::UdpSocket> { None }
    }

    async fn control_pair() -> (Arc<RtspChannel>, TcpStream) {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let phone = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (car, _) = listener.accept().await.unwrap();
        let (read, write) = phone.into_split();
        (RtspChannel::spawn(read, write, None).0, car)
    }

    async fn read_request(car: &mut TcpStream) -> RtspMessage {
        tokio::time::timeout(Duration::from_secs(3), async {
            let mut buf = Vec::new();
            loop {
                let mut chunk = [0; 1024];
                let len = car.read(&mut chunk).await.unwrap();
                assert!(len > 0, "control socket closed before request");
                buf.extend_from_slice(&chunk[..len]);
                if let Some(msg) = crate::rtsp::parse_rtsp_messages(&mut buf).unwrap().pop() {
                    return msg;
                }
            }
        }).await.expect("missing control request")
    }

    async fn reply(car: &mut TcpStream, request: &RtspMessage, status: u16, body: &[u8]) {
        let mut packet = format!("RTSP/1.0 {status} Test\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n",
            request.cseq().unwrap(), body.len()).into_bytes();
        packet.extend_from_slice(body);
        car.write_all(&packet).await.unwrap();
    }

    fn requested_connection(setup: &RtspMessage) -> i64 {
        let root = bplist::parse(&setup.body).unwrap();
        root.get("streams").unwrap().as_array().unwrap()[0]
            .get("streamConnectionID").unwrap().as_int().unwrap()
    }

    fn stream_list(properties: Vec<(&str, Value)>) -> Value {
        Value::dict(vec![("streams", Value::array(vec![Value::dict(properties)]))])
    }

    fn assert_scoped_teardown(request: &RtspMessage, address: &str, id: i64) {
        assert_eq!(request.first_line, format!("TEARDOWN {address} RTSP/1.0"));
        assert_eq!(bplist::parse(&request.body).unwrap(), stream_list(vec![
            ("type", Value::int(130)), ("streamConnectionID", Value::int(id)),
        ]));
    }

    async fn accept_setup(car: &mut TcpStream, setup: &RtspMessage, listener: &TcpListener) -> TcpStream {
        let body = bplist::encode(&stream_list(vec![
            ("type", Value::int(130)), ("streamID", Value::int(1)),
            ("dataPort", Value::int(listener.local_addr().unwrap().port().into())),
        ]));
        reply(car, setup, 200, &body).await;
        tokio::time::timeout(Duration::from_secs(3), listener.accept()).await.unwrap().unwrap().0
    }

    #[tokio::test]
    async fn local_stop_withdraws_type_130_setup_waiting_for_the_control_writer() {
        let (channel, mut car) = control_pair().await;
        let shutdown = Arc::new(EngineShutdown::new());
        let target = Target { diplay: true, host: "127.0.0.1".into(), factory: Arc::new(NoDataSocket), shared: [7; 32] };
        let write = channel.hold_writer_for_test().await;
        let before = channel.last_cseq_for_test();
        let original = channel.clone();
        let stop = shutdown.clone();
        let opened = tokio::spawn(async move { target.open(original, stop).await });
        tokio::time::timeout(Duration::from_secs(1), async {
            while channel.last_cseq_for_test() == before { tokio::task::yield_now().await; }
        }).await.expect("type 130 SETUP did not queue behind the writer lock");
        shutdown.request(true);
        drop(write);

        let result = tokio::time::timeout(Duration::from_secs(1), opened).await.unwrap().unwrap();
        assert_eq!(result.err().unwrap().message, "type 130 setup cancelled before write");
        assert!(channel.session_is_live());
        assert!(tokio::time::timeout(Duration::from_millis(30), car.read(&mut [0])).await.is_err());
    }

    #[tokio::test]
    async fn corsair_established_tunnel_must_confirm_retirement_before_reopen() {
        for scoped in [false, true] {
            let (channel, mut car) = control_pair().await;
            let data_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let target = Target { diplay: false, host: "127.0.0.1".into(), factory: Arc::new(Loopback), shared: [7; 32] };
            let original = channel.clone();
            let task = tokio::spawn(async move {
                let tunnel = target.open(original, Arc::new(EngineShutdown::new())).await.unwrap();
                tunnel.retire().await
            });
            let setup = read_request(&mut car).await;
            let id = requested_connection(&setup);
            let _socket = accept_setup(&mut car, &setup, &data_listener).await;
            let teardown = read_request(&mut car).await;
            assert_scoped_teardown(&teardown, "/", id);
            let ack = if scoped { bplist::encode(&stream_list(vec![
                ("type", Value::int(130)), ("streamConnectionID", Value::int(id)),
            ])) } else { Vec::new() };
            reply(&mut car, &teardown, 200, &ack).await;
            assert_eq!(task.await.unwrap().is_ok(), scoped);
            assert!(channel.session_is_live());
        }
    }

    #[tokio::test]
    async fn dropping_established_type_130_retires_only_its_stream() {
        let (channel, mut car) = control_pair().await;
        let data_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let target = Target { diplay: true, host: "127.0.0.1".into(), factory: Arc::new(Loopback), shared: [7; 32] };
        let original = channel.clone();
        let opened = tokio::spawn(async move { target.open(original, Arc::new(EngineShutdown::new())).await });
        let setup = read_request(&mut car).await;
        let id = requested_connection(&setup);
        let mut data = accept_setup(&mut car, &setup, &data_listener).await;
        drop(opened.await.unwrap().unwrap());
        let teardown = read_request(&mut car).await;
        assert_scoped_teardown(&teardown, "/", id);
        assert_eq!(data.read(&mut [0]).await.unwrap(), 0);
        let ack = bplist::encode(&stream_list(vec![
            ("type", Value::int(130)), ("streamConnectionID", Value::int(id)),
        ]));
        reply(&mut car, &teardown, 200, &ack).await;
        assert!(channel.session_is_live());
    }

    #[test]
    fn type_130_interleaved_records_keep_first_byte_generation_and_reject_bad_sizes() {
        let mut sender = ControlCipher::new([0; 32], [1; 32]);
        let mut reader = ControlCipher::new([1; 32], [2; 32]);
        let mut input = Incoming::default();
        let mut comm = [0u8; 38];
        comm[3] = 38;
        comm[16..20].copy_from_slice(b"comm");
        comm[32..].copy_from_slice(&[0xff, 0x55, 2, 0, 0xee, 0x10]);
        let first = sender.encrypt(&comm[..18]);
        input.append(&first[..1], 2);
        assert!(input.next(&mut reader).unwrap().is_none());
        input.append(&first[1..], 3);
        assert!(input.next(&mut reader).unwrap().is_none());
        input.append(&sender.encrypt(&[&comm[18..], &comm].concat()), 4);
        for expected in [2, 4] {
            let Some(Packet::Comm(generation, payload)) = input.next(&mut reader).unwrap() else { panic!() };
            assert_eq!(generation, expected);
            assert_eq!(payload, &comm[32..]);
        }
        for size in [0u32, 31, 65568, u32::MAX] {
            let mut input = Incoming::default();
            input.append(&sender.encrypt(&size.to_be_bytes()), 4);
            assert!(input.next(&mut reader).is_err());
        }
    }

    #[tokio::test]
    async fn nbt_tunnel_receives_event_commands_and_writes_to_the_data_port() {
        use crate::wifi_iap2::{ingress_summary, send, WifiIap2};
        let _guard = crate::wifi_iap2::tests::OUTPUT_TEST_LOCK.lock();
        let (channel, mut car) = control_pair().await;
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let event = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut peer, _) = listener.accept().await.unwrap();
        let (reader, writer) = event.into_split();
        let (_event, mut inbound) = channel.spawn_event(reader, writer, None, Arc::new(|_, _| {}));
        let target = Target { diplay: true, host: "127.0.0.1".into(), factory: Arc::new(Loopback), shared: [7; 32] };
        let link = WifiIap2::start(channel, "synthetic", "synthetic", "bmw_id9",
            Arc::new(EngineShutdown::new()), Some(target));
        let setup = read_request(&mut car).await;
        let offer = bplist::parse(&setup.body).unwrap();
        let stream = &offer.get("streams").unwrap().as_array().unwrap()[0];
        assert_eq!(stream.get("type").and_then(Value::as_int), Some(130));
        assert_eq!(stream.get("clientTypeUUID").and_then(Value::as_str), Some(CLIENT_UUID));
        let seed = stream.get("seed").unwrap().as_int().unwrap();
        let mut data = accept_setup(&mut car, &setup, &listener).await;

        // nbt-aacp sends its marker on the event socket and only reads from stream 130.
        let marker = [0xff, 0x55, 2, 0, 0xee, 0x10];
        let body = bplist::encode(&Value::dict(vec![("type", Value::str("iAPSendMessage")),
            ("params", Value::dict(vec![("data", Value::Data(marker.to_vec()))]))]));
        peer.write_all(format!("POST /command RTSP/1.0\r\nCSeq: 1\r\nContent-Length: {}\r\n\r\n", body.len()).as_bytes()).await.unwrap();
        peer.write_all(&body).await.unwrap();
        assert!(tokio::time::timeout(Duration::from_secs(2), inbound.recv()).await.unwrap().is_some());
        assert!(ingress_summary(link.id).contains("ingress_event=1/6B"));
        assert!(send(link.id, 0, marker.to_vec(), 0, 0));
        let mut wire = [0; 38 + 18];
        tokio::time::timeout(Duration::from_secs(2), data.read_exact(&mut wire)).await.unwrap().unwrap();
        let key = crate::airplay::stream_key(&[7; 32], seed as u64);
        let (packet, _) = ControlCipher::new(key, key).decrypt(&wire).unwrap();
        assert_eq!(&packet[16..20], b"comm");
        assert_eq!(&packet[32..], &marker);
    }

    #[tokio::test]
    async fn type_130_duplex_echoes_only_sync_and_delivers_comm_across_records() {
        use crate::wifi_iap2::{ingress_summary, send, WifiIap2};
        let _guard = crate::wifi_iap2::tests::OUTPUT_TEST_LOCK.lock();
        let (channel, mut car) = control_pair().await;
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let target = Target { diplay: true, host: "127.0.0.1".into(), factory: Arc::new(Loopback), shared: [7; 32] };
        let link = WifiIap2::start(channel.clone(), "synthetic", "synthetic", "diplay",
            Arc::new(EngineShutdown::new()), Some(target));
        let setup = read_request(&mut car).await;
        let offer = bplist::parse(&setup.body).unwrap();
        let seed = offer.get("streams").unwrap().as_array().unwrap()[0].get("seed").unwrap().as_int().unwrap();
        let mut data = accept_setup(&mut car, &setup, &listener).await;
        let key = |info: &[u8]| crate::crypto::hkdf_sha512(&[7; 32], format!("DataStream-Salt{seed}").as_bytes(),
            info, 32).try_into().unwrap();
        let mut peer = ControlCipher::new(key(b"DataStream-Output-Encryption-Key"), key(b"DataStream-Input-Encryption-Key"));
        let package = |tag: &[u8; 4], seq: u64, body: &[u8]| {
            let mut bytes = vec![0; 32];
            bytes[..4].copy_from_slice(&(32 + body.len() as u32).to_be_bytes());
            let pos = if tag == b"comm" { 16 } else { 4 };
            bytes[pos..pos+4].copy_from_slice(tag);
            bytes[20..28].copy_from_slice(&seq.to_be_bytes());
            bytes.extend_from_slice(body);
            bytes
        };
        let marker = [0xff, 0x55, 2, 0, 0xee, 0x10];
        let seq = 0xff02_0304_0506_0780;
        let sync = package(b"sync", seq, &[]);
        let first = peer.encrypt(&sync[..13]);
        data.write_all(&first[..1]).await.unwrap();
        // Force an outbound packet while a read is incomplete.
        assert!(send(link.id, 0, marker.to_vec(), 0, 0));
        let mut wire = vec![0; 38+18];
        tokio::time::timeout(Duration::from_secs(2), data.read_exact(&mut wire)).await.unwrap().unwrap();
        assert_eq!(peer.decrypt(&wire).unwrap().0, package(b"comm", 1, &marker));

        data.write_all(&first[1..]).await.unwrap();
        let rest = [&sync[13..], &package(b"rply", 9, &[]), &package(b"comm", 10, &[0xff, 0x55]),
            &package(b"comm", 11, &marker), &package(b"sync", 0, &[])].concat();
        data.write_all(&peer.encrypt(&rest)).await.unwrap();
        wire.resize(2 * (32+18), 0);
        tokio::time::timeout(Duration::from_secs(2), data.read_exact(&mut wire)).await.unwrap().unwrap();
        assert_eq!(peer.decrypt(&wire).unwrap().0, [package(b"rply", seq, &[]), package(b"rply", 0, &[])].concat());
        assert!(ingress_summary(link.id).contains("ingress_control=1/6B"));
        assert!(send(link.id, 0, marker.to_vec(), 0, 0));
        wire.resize(38+18, 0);
        tokio::time::timeout(Duration::from_secs(2), data.read_exact(&mut wire)).await.unwrap().unwrap();
        assert_eq!(peer.decrypt(&wire).unwrap().0, package(b"comm", 2, &marker));
        // A reflected outbound record fails authentication. Retire only this tunnel.
        data.write_all(&wire).await.unwrap();
        let teardown = read_request(&mut car).await;
        assert_scoped_teardown(&teardown, "/", requested_connection(&setup));
        assert!(channel.session_is_live());
    }

    #[tokio::test]
    async fn corsair_rejected_reopen_returns_only_new_generation_to_rtsp() {
        use crate::wifi_iap2::{mark_ready_generation, send, WifiIap2};
        let _guard = crate::wifi_iap2::tests::OUTPUT_TEST_LOCK.lock();
        let (channel, mut car) = control_pair().await;
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let target = Target { diplay: false, host: "127.0.0.1".into(), factory: Arc::new(Loopback), shared: [7; 32] };
        let link = WifiIap2::start(channel.clone(), "synthetic", "synthetic", "generic",
            Arc::new(EngineShutdown::new()), Some(target));
        let setup = read_request(&mut car).await;
        let id = requested_connection(&setup);
        let mut socket = accept_setup(&mut car, &setup, &listener).await;
        socket.shutdown().await.unwrap();
        let teardown = read_request(&mut car).await;
        assert_scoped_teardown(&teardown, "/", id);
        assert!(mark_ready_generation(link.id, Some(0), false));
        let ack = bplist::encode(&stream_list(vec![
            ("type", Value::int(130)), ("streamConnectionID", Value::int(id)),
        ]));
        reply(&mut car, &teardown, 200, &ack).await;
        let replacement = read_request(&mut car).await;
        assert_ne!(requested_connection(&replacement), id);
        let marker = vec![0xff, 0x55, 2, 0, 0xee, 0x10];
        assert!(!send(link.id, 0, marker.clone(), 0, 0));
        assert!(send(link.id, 1, marker.clone(), 0, 0));
        reply(&mut car, &replacement, 461, &[]).await;
        let post = read_request(&mut car).await;
        assert!(post.first_line.starts_with("POST "));
        let body = bplist::parse(&post.body).unwrap();
        assert_eq!(body.get("params").and_then(|p| p.get("data")), Some(&Value::Data(marker)));
        reply(&mut car, &post, 200, &[]).await;
    }

    #[test]
    fn corsair_conflicting_or_duplicate_fields_cannot_authorize_a_second_transport() {
        let valid = stream_list(vec![("type", Value::int(130)), ("streamConnectionID", Value::int(42))]);
        assert!(corsair_scope(&valid, 42));
        assert!(!corsair_scope(&valid, 43));
        for ambiguous in [
            stream_list(vec![("type", Value::int(130)), ("streamConnectionID", Value::str("42"))]),
            stream_list(vec![("type", Value::int(130)), ("type", Value::int(110))]),
            stream_list(vec![("status", Value::int(0)), ("status", Value::int(-1))]),
            Value::dict(vec![("streamConnectionID", Value::int(43)), ("streams", valid.get("streams").unwrap().clone())]),
            Value::dict(vec![("streams", valid.get("streams").unwrap().clone()), ("streams", Value::array(vec![]))]),
        ] {
            assert!(!corsair_scope(&ambiguous, 42));
        }
    }

    #[tokio::test]
    async fn corsair_failed_data_dial_requires_its_own_retirement_for_post() {
        for scoped in [false, true] {
            let (channel, mut car) = control_pair().await;
            let target = Target { diplay: false, host: "127.0.0.1".into(), factory: Arc::new(NoDataSocket), shared: [7; 32] };
            let opened = tokio::spawn(async move { target.open(channel, Arc::new(EngineShutdown::new())).await });
            let setup = read_request(&mut car).await;
            let id = requested_connection(&setup);
            let offer = bplist::encode(&stream_list(vec![
                ("type", Value::int(130)), ("streamID", Value::int(1)), ("dataPort", Value::int(1234)),
            ]));
            reply(&mut car, &setup, 200, &offer).await;
            let teardown = read_request(&mut car).await;
            assert_scoped_teardown(&teardown, "/", id);
            let ack = bplist::encode(&stream_list(vec![
                ("type", Value::int(130)), ("streamConnectionID", Value::int(if scoped { id } else { id ^ 1 })),
            ]));
            reply(&mut car, &teardown, 200, &ack).await;
            assert_eq!(opened.await.unwrap().err().unwrap().allows_fallback, scoped);
        }
    }

    #[tokio::test]
    async fn established_type_130_fin_retires_before_one_fresh_setup() {
        use crate::wifi_iap2::{mark_ready_generation, send_capacity, transport_rejection, WifiIap2};
        let _guard = crate::wifi_iap2::tests::OUTPUT_TEST_LOCK.lock();
        let (channel, mut car) = control_pair().await;
        let data_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let target = Target { diplay: true, host: "127.0.0.1".into(), factory: Arc::new(Loopback), shared: [7; 32] };
        let link = WifiIap2::start(channel.clone(), "synthetic", "synthetic", "diplay",
            Arc::new(EngineShutdown::new()), Some(target));
        let setup = read_request(&mut car).await;
        let id = requested_connection(&setup);
        let mut data = accept_setup(&mut car, &setup, &data_listener).await;
        data.shutdown().await.unwrap();

        let teardown = read_request(&mut car).await;
        assert_scoped_teardown(&teardown, "/", id);
        let cutoff = transport_rejection(link.id, 0, -1);
        assert!(cutoff >= 0);
        assert!(mark_ready_generation(link.id, Some(0), false));
        assert_eq!(transport_rejection(link.id, 1, cutoff), -2);
        assert_eq!(send_capacity(link.id, 1), Some(0), "paused worker must stay alive");
        assert!(tokio::time::timeout(Duration::from_millis(30), car.read(&mut [0])).await.is_err());
        reply(&mut car, &teardown, 200, &[]).await; // DiPlay returns a bodyless scoped response.

        let replacement = read_request(&mut car).await;
        assert_eq!(replacement.first_line, "SETUP / RTSP/1.0");
        let replacement_id = requested_connection(&replacement);
        assert_ne!(replacement_id, id);
        let mut data = accept_setup(&mut car, &replacement, &data_listener).await;
        data.shutdown().await.unwrap();
        let teardown = read_request(&mut car).await;
        assert_scoped_teardown(&teardown, "/", replacement_id);
        reply(&mut car, &teardown, 200, &[]).await;
        assert!(channel.session_is_live());
        assert!(tokio::time::timeout(Duration::from_millis(30), car.read(&mut [0])).await.is_err());
    }

    #[tokio::test]
    async fn confirmed_setup_with_missing_port_rolls_back_only_its_type_130_stream() {
        let (channel, mut car) = control_pair().await;
        channel.set_session_uri(crate::rtsp_uri::SessionUri::new("127.0.0.1", 42).unwrap()).unwrap();
        let target = Target { diplay: true, host: "127.0.0.1".into(), factory: Arc::new(Loopback), shared: [7; 32] };
        let opened = tokio::spawn(async move { target.open(channel, Arc::new(EngineShutdown::new())).await });

        let setup = read_request(&mut car).await;
        assert_eq!(setup.first_line, "SETUP rtsp://127.0.0.1/42 RTSP/1.0");
        let id = requested_connection(&setup);
        let body = bplist::encode(&stream_list(vec![("type", Value::int(130)), ("streamID", Value::int(1))]));
        reply(&mut car, &setup, 200, &body).await;

        let teardown = read_request(&mut car).await;
        assert_scoped_teardown(&teardown, "rtsp://127.0.0.1/42", id);
        assert!(!opened.is_finished(), "fallback may start before the receiver confirms cleanup");
        let ack = bplist::encode(&stream_list(vec![
            ("type", Value::int(130)), ("streamConnectionID", Value::int(id)), ("status", Value::int(0)),
        ]));
        reply(&mut car, &teardown, 200, &ack).await;
        assert!(opened.await.unwrap().err().unwrap().allows_fallback);
    }

    #[tokio::test]
    async fn cancelling_an_in_flight_type_130_setup_retires_its_own_allocation() {
        let (channel, mut car) = control_pair().await;
        let target = Target { diplay: true, host: "127.0.0.1".into(), factory: Arc::new(Loopback), shared: [7; 32] };
        let old_control = channel.clone();
        let opened = tokio::spawn(async move { target.open(old_control, Arc::new(EngineShutdown::new())).await });

        let setup = read_request(&mut car).await;
        let id = requested_connection(&setup);
        opened.abort();
        assert!(opened.await.err().unwrap().is_cancelled());
        let data_listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let body = bplist::encode(&stream_list(vec![
            ("type", Value::int(130)), ("streamID", Value::int(1)),
            ("dataPort", Value::int(data_listener.local_addr().unwrap().port().into())),
        ]));
        reply(&mut car, &setup, 200, &body).await;

        let teardown = read_request(&mut car).await;
        assert_scoped_teardown(&teardown, "/", id);
        let ack = bplist::encode(&stream_list(vec![("type", Value::int(130)), ("streamConnectionID", Value::int(id))]));
        reply(&mut car, &teardown, 200, &ack).await;
        assert!(channel.session_is_live());
        assert!(tokio::time::timeout(Duration::from_millis(30), data_listener.accept()).await.is_err());
    }

    #[tokio::test]
    async fn failed_data_connection_does_not_allow_fallback_after_unscoped_ack() {
        let (channel, mut car) = control_pair().await;
        let target = Target { diplay: true, host: "127.0.0.1".into(), factory: Arc::new(NoDataSocket), shared: [7; 32] };
        let opened = tokio::spawn(async move { target.open(channel, Arc::new(EngineShutdown::new())).await });
        let setup = read_request(&mut car).await;
        let id = requested_connection(&setup);
        let body = bplist::encode(&stream_list(vec![
            ("type", Value::int(130)), ("streamID", Value::int(1)),
            ("streamConnectionID", Value::int(id)), ("dataPort", Value::int(1234)),
        ]));
        reply(&mut car, &setup, 200, &body).await;

        let teardown = read_request(&mut car).await;
        assert_scoped_teardown(&teardown, "/", id);
        reply(&mut car, &teardown, 200, &[]).await;
        assert!(!opened.await.unwrap().err().unwrap().allows_fallback);
    }

    #[tokio::test]
    async fn type_130_setup_with_different_connection_id_never_retires_that_id_or_allows_fallback() {
        let (channel, mut car) = control_pair().await;
        let target = Target { diplay: true, host: "127.0.0.1".into(), factory: Arc::new(NoDataSocket), shared: [7; 32] };
        let opened = tokio::spawn(async move { target.open(channel, Arc::new(EngineShutdown::new())).await });
        let setup = read_request(&mut car).await;
        let id = requested_connection(&setup);
        let body = bplist::encode(&stream_list(vec![
            ("type", Value::int(130)), ("streamID", Value::int(1)),
            ("streamConnectionID", Value::int(id ^ 1)), ("dataPort", Value::int(1234)),
        ]));
        reply(&mut car, &setup, 200, &body).await;

        let teardown = read_request(&mut car).await;
        assert_scoped_teardown(&teardown, "/", id);
        let ack = bplist::encode(&stream_list(vec![("type", Value::int(130)), ("streamConnectionID", Value::int(id))]));
        reply(&mut car, &teardown, 200, &ack).await;
        assert!(!opened.await.unwrap().err().unwrap().allows_fallback);
    }

    #[tokio::test]
    async fn explicit_type_130_transport_rejection_permits_fallback_without_teardown() {
        let (channel, mut car) = control_pair().await;
        let target = Target { diplay: true, host: "127.0.0.1".into(), factory: Arc::new(NoDataSocket), shared: [7; 32] };
        let original = channel.clone();
        let opened = tokio::spawn(async move { target.open(original, Arc::new(EngineShutdown::new())).await });
        let setup = read_request(&mut car).await;
        reply(&mut car, &setup, 461, &[]).await;
        assert!(opened.await.unwrap().err().unwrap().allows_fallback);
        assert!(channel.session_is_live());
        assert!(tokio::time::timeout(Duration::from_millis(30), car.read(&mut [0])).await.is_err());
    }

    #[tokio::test]
    async fn type_130_setup_carries_encrypted_iap_bytes_to_its_returned_port() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let car_data = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let phone = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut car, _) = listener.accept().await.unwrap();
        let (read, write) = phone.into_split();
        let (channel, _inbound) = RtspChannel::spawn(read, write, None);
        let shared = [7; 32];
        let target = Target { diplay: true, host: "127.0.0.1".into(), factory: Arc::new(Loopback), shared };
        let marker = [0xff, 0x55, 2, 0, 0xee, 0x10];
        let car = tokio::spawn(async move {
            let mut buf = Vec::new();
            let request = loop {
                let mut chunk = [0; 1024];
                let len = car.read(&mut chunk).await.unwrap();
                assert!(len > 0);
                buf.extend_from_slice(&chunk[..len]);
                if let Some(msg) = crate::rtsp::parse_rtsp_messages(&mut buf).unwrap().pop() { break msg; }
            };
            assert_eq!(request.first_line, "SETUP / RTSP/1.0");
            let offer = bplist::parse(&request.body).unwrap();
            let stream = &offer.get("streams").unwrap().as_array().unwrap()[0];
            assert_eq!(stream.get("type").unwrap().as_int(), Some(130));
            assert_eq!(stream.get("clientTypeUUID").unwrap().as_str(), Some("E9459FD0-BCAD-4C45-820F-1E72447EF2F2"));
            let seed = stream.get("seed").unwrap().as_int().unwrap();
            let connection = stream.get("streamConnectionID").unwrap().as_int().unwrap();
            let response = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
                ("type", Value::int(130)), ("streamID", Value::int(1)),
                ("streamConnectionID", Value::int(connection)),
                ("dataPort", Value::str(&car_data.local_addr().unwrap().port().to_string())),
            ])]))]));
            car.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n",
                request.cseq().unwrap(), response.len()).as_bytes()).await.unwrap();
            car.write_all(&response).await.unwrap();
            let (mut data, _) = car_data.accept().await.unwrap();
            let key = crate::crypto::hkdf_sha512(&shared, format!("DataStream-Salt{seed}").as_bytes(),
                b"DataStream-Output-Encryption-Key", 32).try_into().unwrap();
            let mut cipher = ControlCipher::new(key, key);
            for _ in 0..2 {
                let mut encrypted = [0; 2 + 32 + 6 + 16];
                data.read_exact(&mut encrypted).await.unwrap();
                let (plain, consumed) = cipher.decrypt(&encrypted).unwrap();
                assert_eq!(consumed, encrypted.len());
                assert_eq!(&plain[..4], &38u32.to_be_bytes());
                assert_eq!(&plain[16..20], b"comm");
                assert_eq!(&plain[32..], &marker);
            }
        });
        let mut tunnel = target.open(channel, Arc::new(EngineShutdown::new())).await.unwrap();
        tunnel.write(&marker).await.unwrap();
        tunnel.write(&marker).await.unwrap();
        car.await.unwrap();
    }
}
