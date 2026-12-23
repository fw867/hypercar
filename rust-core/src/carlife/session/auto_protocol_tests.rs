use super::*;
use rsa::pkcs8::DecodePublicKey;
use tokio::net::TcpListener;

fn config() -> CarLifeConfig {
    CarLifeConfig {dialect:CarLifeDialect::SystemAuto,manufacturer:"Test HU".into(),model:"Receiver".into(),
        width:1280,height:720,fps:30,source_max_edge:None,source_budget:None,recover_missing_first_frame:false,cached_system_canvas:None,navigation_updates:false,microphone:None,vehicle_gps:None,theme:None,
        bt_address:"00:11:22:33:44:55".into(),bt_name:"Test HU".into()}
}
async fn listeners() -> (Vec<TcpListener>,[u16;7]) {
    let mut listeners=Vec::new();let mut ports=[0;7];
    for port in &mut ports {
        let listener=TcpListener::bind("127.0.0.1:0").await.unwrap();
        *port=listener.local_addr().unwrap().port();listeners.push(listener);
    }
    (listeners,ports)
}
async fn accept(listener:&TcpListener) -> TcpStream {
    tokio::time::timeout(Duration::from_secs(3),listener.accept()).await.unwrap().unwrap().0
}
async fn frame(socket:&mut TcpStream) -> (u32,Vec<u8>) {
    frame_with_timeout(socket, Duration::from_secs(3)).await
}
async fn frame_with_timeout(socket: &mut TcpStream, timeout: Duration) -> (u32, Vec<u8>) {
    timed_frame(socket, timeout, "CMD").await
}
async fn timed_frame(socket: &mut TcpStream, timeout: Duration, stage: &str) -> (u32,Vec<u8>) {
    tokio::time::timeout(timeout,async {
        let mut header=[0;8];socket.read_exact(&mut header).await.unwrap_or_else(|e| panic!("{stage} header: {e}"));
        let mut body=vec![0;u16::from_be_bytes([header[0],header[1]]) as usize];
        socket.read_exact(&mut body).await.unwrap();
        (u32::from_be_bytes(header[4..8].try_into().unwrap()),body)
    }).await.unwrap_or_else(|_| panic!("{stage} timed out after {timeout:?}"))
}
async fn send(socket:&mut TcpStream,id:u32,body:&[u8]) {
    socket.write_all(&build_cmd_frame(id,body)).await.unwrap();
}
const H264_SYNC: &[u8] = &[0,0,0,1,0x67,0x42,0,0x1f,0,0,0,1,0x68,1,
    0,0,0,1,0x65,0x80,0,0,0,1,0x41,0x80];

async fn plain_start(cmd: &mut TcpStream) {
    assert_eq!(frame(cmd).await, (CMD_HU_PROTOCOL_VERSION, vec![8, 3, 16, 0]));
    send(cmd, CMD_VERSION_MATCH_STATUS, &[8, 1]).await;
    assert_eq!(frame(cmd).await.0, CMD_HU_STATISTIC_INFO);
    send(cmd, CMD_MD_INFO, &[]).await;
    assert_eq!(frame(cmd).await.0, CMD_HU_INFO);
    assert_eq!(frame(cmd).await.0, CMD_HU_FEATURE_CONFIG_RESPONSE);
    send(cmd, CMD_MD_AUTHEN_RESULT, &[8, 1]).await;
    assert_eq!(frame(cmd).await.0, CMD_HU_MD_AUTH_RESULT_ACK);
    send(cmd, 0x10022, &[]).await;
    assert_eq!(frame(cmd).await.0, CMD_VIDEO_ENCODER_INIT);
    send(cmd, CMD_VIDEO_ENCODER_INIT_DONE, &proto_encoder_info_payload(1280, 720, 30)).await;
    assert_eq!(frame(cmd).await.0, CMD_VIDEO_ENCODER_START);
}

async fn accept_round(listeners: &[TcpListener]) -> Vec<TcpStream> {
    let mut peers = Vec::new();
    for listener in listeners { peers.push(accept(listener).await); }
    peers
}

async fn encrypted_start(cmd:&mut TcpStream,late_video:Option<u16>) -> (Vec<u8>,String,Option<(TcpListener,TcpStream)>) {
    encrypted_start_with_canvas(cmd, late_video, (1280, 720)).await
}

async fn handshake_frame(cmd: &mut TcpStream, expected: u32, stage: &str) -> Vec<u8> {
    let budget = if expected == CMD_HU_RSA_PUBLIC_KEY { 30 } else { 3 };
    let start = std::time::Instant::now();
    let (kind, body) = timed_frame(cmd, Duration::from_secs(budget), stage).await;
    let elapsed = start.elapsed();
    if elapsed >= Duration::from_millis(100) || expected == CMD_HU_RSA_PUBLIC_KEY {
        eprintln!("CarWith {:?} {stage} elapsed_ms={}", std::thread::current().name(), elapsed.as_millis());
    }
    assert_eq!(kind, expected, "waiting for {stage}");
    body
}

async fn encrypted_start_with_canvas(cmd: &mut TcpStream, late_video: Option<u16>, canvas: (u32, u32)) ->
    (Vec<u8>, String, Option<(TcpListener, TcpStream)>) {
    macro_rules! receive {
        ($id:ident) => { handshake_frame(cmd, $id, stringify!($id)).await };
    }
    assert_eq!(receive!(CMD_HU_PROTOCOL_VERSION), vec![8,4,16,1]);
    let late_video=if let Some(port)=late_video {
        let listener=TcpListener::bind(("127.0.0.1",port)).await.unwrap();
        let peer=accept(&listener).await;
        Some((listener,peer))
    }else{None};
    send(cmd,CMD_VERSION_MATCH_STATUS,&[8,1]).await;
    receive!(CMD_HU_STATISTIC_INFO);
    let mut info=Vec::new();
    for (id,text) in [(4,"Samsung"),(14,"Fold7"),(20,"sdk")] {proto::string(&mut info,id,text);}
    send(cmd,CMD_MD_INFO,&info).await;
    receive!(CMD_HU_INFO);
    let request = receive!(CMD_HU_AUTHEN_REQUEST);
    let challenge=pb_first_string(&request,1).unwrap();
    let proof=format!("{:x}",md5::Md5::digest(format!("CARLIFESamsungFold7sdk{}",&challenge[4..]).as_bytes()));
    let mut body=Vec::new();proto::string(&mut body,1,&proof);
    send(cmd,CMD_MD_FEATURE_CONFIG_REQUEST,&[]).await;
    send(cmd,CMD_MD_AUTHEN_RESPONSE,&body).await;
    receive!(CMD_HU_AUTHEN_RESULT);
    let features = receive!(CMD_HU_FEATURE_CONFIG_RESPONSE);
    assert!(features.windows(18).any(|bytes|bytes==b"CONTENT_ENCRYPTION"));
    send(cmd,CMD_MD_RSA_KEY_REQUEST,&[]).await;
    // Key generation is randomized and uses the authenticated handshake budget.
    let public = receive!(CMD_HU_RSA_PUBLIC_KEY);
    let der=base64::Engine::decode(&base64::engine::general_purpose::STANDARD,pb_first_string(&public,1).unwrap()).unwrap();
    let key=rsa::RsaPublicKey::from_public_key_der(&der).unwrap();
    let seed=vec![17;16];
    let wrapped=key.encrypt(&mut rand::thread_rng(),rsa::Pkcs1v15Encrypt,&seed).unwrap();
    let mut body=Vec::new();proto::string(&mut body,1,&base64::Engine::encode(&base64::engine::general_purpose::STANDARD,wrapped));
    send(cmd,CMD_MD_AES_SEED,&body).await;
    receive!(CMD_HU_AES_ACK);
    send(cmd,CMD_MD_ENCRYPT_READY,&[]).await;
    send(cmd,CMD_MD_AUTHEN_RESULT,&crypt(&[8,1],Some(&seed),true).unwrap()).await;
    receive!(CMD_HU_MD_AUTH_RESULT_ACK);
    let body = receive!(CMD_VIDEO_ENCODER_INIT);
    assert_eq!(parse_encoder_info(&crypt(&body,Some(&seed),false).unwrap()),canvas);
    send(cmd,CMD_VIDEO_ENCODER_INIT_DONE,&crypt(&proto_encoder_info_payload(canvas.0,canvas.1,30),Some(&seed),true).unwrap()).await;
    receive!(CMD_VIDEO_ENCODER_START);
    (seed,challenge,late_video)
}

#[tokio::test]
async fn receiver_theme_survives_system_carlife_fallback_without_leaking_into_handshake() {
    let (listeners, ports) = listeners().await;
    let source = crate::carlife::theme::ThemeSource::default();
    let panel = source.attach();
    panel.legacy(true);
    let mut cfg = config();
    cfg.theme = Some(source);
    let stop = Arc::new(DialStop::default());
    let (_hub, _events) = CarLifeHub::connect_to_ports(cfg, "127.0.0.1".into(), ports, stop.clone(), None, |_| {}).unwrap();
    let mut probe = accept_round(&listeners).await;
    assert_eq!(frame(&mut probe[0]).await, (CMD_HU_PROTOCOL_VERSION, vec![8, 4, 16, 1]));
    send(&mut probe[0], CMD_VERSION_MATCH_STATUS, &[8, 2]).await;
    assert!(tokio::time::timeout(Duration::from_secs(1), probe[0].read_u8()).await.unwrap().is_err());
    drop(probe);
    let mut peers = accept_round(&listeners).await;
    plain_start(&mut peers[0]).await;
    assert_eq!(frame(&mut peers[0]).await, (0x18078, vec![8, 1]));
    panel.legacy(false);
    assert_eq!(frame(&mut peers[0]).await, (0x18078, vec![8, 0]));
    stop.cancel();
}

#[test]
fn admission_is_not_a_content_encryption_signal_and_proof_failure_never_downgrades() {
    let mut cfg=config();cfg.dialect=CarLifeDialect::SystemPlain30;
    let mut plain=Session::new(cfg.dialect);
    plain.receive(CMD_VERSION_MATCH_STATUS,&[8,1],&cfg).unwrap();
    plain.receive(CMD_MD_INFO,&[],&cfg).unwrap();
    assert!(plain.receive(CMD_MD_AUTHEN_RESULT,&[8,1],&cfg).unwrap().iter().any(|(id,_)|*id==CMD_HU_MD_AUTH_RESULT_ACK));
    assert!(!plain.protocol_evidence().authentication && plain.seed.is_none());
    assert!(plain.receive(CMD_MD_AUTHEN_RESULT,&[8,0],&cfg).is_err());
    assert!(plain.receive(CMD_MD_RSA_KEY_REQUEST,&[],&cfg).is_err());
    assert!(plain.protocol_evidence().authentication && plain.seed.is_none());
    let mut choice=super::super::protocol_selection::Selection::new(CarLifeDialect::SystemAuto);
    let mut encrypted=Session::default();
    assert!(encrypted.receive(CMD_MD_AUTHEN_RESPONSE,&[],&config()).is_err());
    assert!(!choice.round_ended(encrypted.protocol_evidence(), RoundEnd::Command));
    assert!(!choice.round_ended(Default::default(), RoundEnd::Command));
}

#[test]
fn actual_plain_version_rejection_tries_legacy_version() {
    let mut cfg = config();
    cfg.dialect = CarLifeDialect::SystemPlain30;
    let mut choice = super::super::protocol_selection::Selection::new(config().dialect);
    assert!(choice.round_ended(Default::default(), RoundEnd::Command));
    let mut plain = Session::new(cfg.dialect);
    assert!(plain.receive(CMD_VERSION_MATCH_STATUS, &[8, 2], &cfg).is_err());
    assert!(choice.round_ended(plain.protocol_evidence(), RoundEnd::Command));
    assert_eq!(choice.current(), CarLifeDialect::SystemPlain32);
}

#[test]
fn system_plain32_keeps_phone_admission_and_observes_content_key_requests() {
    let mut cfg = config();
    cfg.dialect = CarLifeDialect::SystemPlain32;
    let mut session = Session::new(cfg.dialect);
    session.receive(CMD_VERSION_MATCH_STATUS, &[8, 1], &cfg).unwrap();
    session.receive(CMD_MD_INFO, &[], &cfg).unwrap();
    session.receive(CMD_MD_FEATURE_CONFIG_REQUEST, &[], &cfg).unwrap();
    let mut response = Vec::new();
    proto::string(&mut response, 1, "optional-legacy-response");
    assert!(session.receive(CMD_MD_AUTHEN_RESPONSE, &response, &cfg).unwrap().is_empty());
    assert!(!session.protocol_evidence().authentication);
    assert!(session.receive(CMD_MD_AUTHEN_RESULT, &[8, 0], &cfg).is_err());
    assert!(!session.init_sent);
    assert!(session.receive(CMD_MD_RSA_KEY_REQUEST, &[], &cfg).is_err());
    assert!(session.protocol_evidence().authentication && session.seed.is_none());
}

#[tokio::test]
async fn system_plain32_recovers_startup_and_reprobes_plain30_after_rejection() {
    let (listeners, ports) = listeners().await;
    let stop = Arc::new(DialStop::default());
    let (_hub, mut events) = CarLifeHub::connect_to_ports(config(), "127.0.0.1".into(), ports,
        stop.clone(), None, |_| {}).unwrap();

    for version in [[8, 4, 16, 1], [8, 3, 16, 0], [8, 3, 16, 0], [8, 3, 16, 0]] {
        let mut peers = accept_round(&listeners).await;
        assert_eq!(frame(&mut peers[0]).await, (CMD_HU_PROTOCOL_VERSION, version.to_vec()));
        if version[1] == 4 {
            send(&mut peers[0], CMD_VERSION_MATCH_STATUS, &[8, 2]).await;
        } else {
            send(&mut peers[0], CMD_VERSION_MATCH_STATUS, &[8, 1]).await;
            assert_eq!(frame(&mut peers[0]).await.0, CMD_HU_STATISTIC_INFO);
            send(&mut peers[0], CMD_MD_EXIT, &[]).await;
        }
        assert!(tokio::time::timeout(Duration::from_secs(2), peers[0].read_u8()).await.unwrap().is_err());
    }

    let mut interrupted = accept_round(&listeners).await;
    assert_eq!(frame(&mut interrupted[0]).await, (CMD_HU_PROTOCOL_VERSION, vec![8, 3, 16, 2]));
    send(&mut interrupted[0], CMD_VERSION_MATCH_STATUS, &[8, 1]).await;
    assert_eq!(frame(&mut interrupted[0]).await.0, CMD_HU_STATISTIC_INFO);
    assert_eq!(frame(&mut interrupted[0]).await.0, CMD_HU_AUTHEN_REQUEST);
    drop(interrupted);
    let mut encrypted_probe = accept_round(&listeners).await;
    assert_eq!(frame(&mut encrypted_probe[0]).await, (CMD_HU_PROTOCOL_VERSION, vec![8, 4, 16, 1]));
    send(&mut encrypted_probe[0], CMD_VERSION_MATCH_STATUS, &[8, 2]).await;
    assert!(tokio::time::timeout(Duration::from_secs(2), encrypted_probe[0].read_u8()).await.unwrap().is_err());
    drop(encrypted_probe);

    let mut interrupted = accept_round(&listeners).await;
    assert_eq!(frame(&mut interrupted[0]).await, (CMD_HU_PROTOCOL_VERSION, vec![8, 3, 16, 2]));
    send(&mut interrupted[0], CMD_VERSION_MATCH_STATUS, &[8, 1]).await;
    assert_eq!(frame(&mut interrupted[0]).await.0, CMD_HU_STATISTIC_INFO);
    assert_eq!(frame(&mut interrupted[0]).await.0, CMD_HU_AUTHEN_REQUEST);
    drop(interrupted);
    assert!(tokio::time::timeout(Duration::from_secs(2), listeners[0].accept()).await.is_err());

    let backoff = super::super::protocol_selection::PLAIN32_RECOVERY_BACKOFF;
    let (cmd, _) = tokio::time::timeout(backoff + Duration::from_secs(3), listeners[0].accept())
        .await.unwrap().unwrap();
    let mut encrypted_probe = vec![cmd];
    for listener in &listeners[1..] {
        encrypted_probe.push(accept(listener).await);
    }
    assert_eq!(frame(&mut encrypted_probe[0]).await, (CMD_HU_PROTOCOL_VERSION, vec![8, 4, 16, 1]));
    send(&mut encrypted_probe[0], CMD_VERSION_MATCH_STATUS, &[8, 2]).await;
    assert!(tokio::time::timeout(Duration::from_secs(2), encrypted_probe[0].read_u8()).await.unwrap().is_err());
    drop(encrypted_probe);

    let mut peers = accept_round(&listeners).await;
    let cmd = &mut peers[0];
    assert_eq!(frame(cmd).await, (CMD_HU_PROTOCOL_VERSION, vec![8, 3, 16, 2]));
    send(cmd, CMD_VERSION_MATCH_STATUS, &[8, 1]).await;
    assert_eq!(frame(cmd).await.0, CMD_HU_STATISTIC_INFO);
    let (kind, body) = frame(cmd).await;
    assert_eq!(kind, CMD_HU_AUTHEN_REQUEST);
    assert_eq!(pb_first_string(&body, 1).as_deref(), Some("CarLife_1.0.0"));
    send(cmd, CMD_MD_INFO, &[]).await;
    assert_eq!(frame(cmd).await.0, CMD_HU_INFO);
    send(cmd, CMD_MD_FEATURE_CONFIG_REQUEST, &[]).await;
    let (kind, features) = frame(cmd).await;
    assert_eq!(kind, CMD_HU_FEATURE_CONFIG_RESPONSE);
    for key in ["FOCUS_UI", "VOICE_MIC", "AUDIO_TRANSMISSION_MODE"] {
        assert!(features.windows(key.len()).any(|bytes| bytes == key.as_bytes()));
    }
    assert!(!features.windows(18).any(|bytes| bytes == b"CONTENT_ENCRYPTION"));
    assert!(tokio::time::timeout(Duration::from_millis(40), cmd.read_u8()).await.is_err());
    send(cmd, CMD_MD_AUTHEN_RESULT, &[8, 1]).await;
    assert_eq!(frame(cmd).await.0, CMD_HU_MD_AUTH_RESULT_ACK);
    let (kind, init) = frame(cmd).await;
    assert_eq!(kind, CMD_VIDEO_ENCODER_INIT);
    assert_eq!(parse_encoder_info(&init), (1280, 720));
    send(cmd, CMD_VIDEO_ENCODER_INIT_DONE, &proto_encoder_info_payload(1280, 720, 30)).await;
    assert_eq!(frame(cmd).await.0, CMD_VIDEO_ENCODER_START);
    peers[1].write_all(&build_media_frame(VIDEO_DATA, 0, H264_SYNC)).await.unwrap();
    tokio::time::timeout(Duration::from_secs(2), async {
        loop {
            if matches!(events.recv().await.unwrap(), CarLifeEvent::VideoFrameTagged { .. }) { break; }
        }
    }).await.unwrap();
    drop(peers);

    for version in [[8, 3, 16, 2], [8, 4, 16, 1]] {
        let mut peers = accept_round(&listeners).await;
        assert_eq!(frame(&mut peers[0]).await, (CMD_HU_PROTOCOL_VERSION, version.to_vec()));
        send(&mut peers[0], CMD_VERSION_MATCH_STATUS, &[8, 2]).await;
        assert!(tokio::time::timeout(Duration::from_secs(2), peers[0].read_u8()).await.unwrap().is_err());
    }
    let mut peers = accept_round(&listeners).await;
    plain_start(&mut peers[0]).await;
    peers[1].write_all(&build_media_frame(VIDEO_DATA, 0, H264_SYNC)).await.unwrap();
    tokio::time::timeout(Duration::from_secs(2), async {
        loop {
            if matches!(events.recv().await.unwrap(), CarLifeEvent::VideoFrameTagged { .. }) { break; }
        }
    }).await.unwrap();
    drop(peers);
    let mut next = accept(&listeners[0]).await;
    assert_eq!(frame(&mut next).await, (CMD_HU_PROTOCOL_VERSION, vec![8, 3, 16, 0]));
    stop.cancel();
}

#[tokio::test]
async fn pre_auth_secondary_eof_reconnects_that_lane_without_losing_cmd() {
    let (listeners, ports) = listeners().await;
    let stop = Arc::new(DialStop::default());
    let (_hub, _events) = CarLifeHub::connect_to_ports(config(), "127.0.0.1".into(), ports,
        stop.clone(), None, |_| {}).unwrap();
    let mut peers = Vec::new();
    for listener in &listeners { peers.push(accept(listener).await); }
    assert_eq!(frame(&mut peers[0]).await, (CMD_HU_PROTOCOL_VERSION, vec![8, 4, 16, 1]));
    drop(peers.remove(3)); // TTS EOF while CMD remains open, before any authentication.
    let _tts = accept(&listeners[3]).await;
    send(&mut peers[0], CMD_VERSION_MATCH_STATUS, &[8, 1]).await;
    assert_eq!(frame(&mut peers[0]).await.0, CMD_HU_STATISTIC_INFO);
    let mut info = Vec::new();
    for (id, value) in [(4, "Samsung"), (14, "Fold7"), (20, "sdk")] {
        proto::string(&mut info, id, value);
    }
    send(&mut peers[0], CMD_MD_INFO, &info).await;
    assert_eq!(frame(&mut peers[0]).await.0, CMD_HU_INFO);
    assert_eq!(frame(&mut peers[0]).await.0, CMD_HU_AUTHEN_REQUEST);
    stop.cancel();
}

#[tokio::test]
async fn encrypted_start_without_video_socket_retires_and_retries_encrypted() {
    let (mut listeners, ports) = listeners().await;
    drop(listeners.remove(1));
    let stop = Arc::new(DialStop::default());
    let (_hub, _events) = CarLifeHub::connect_to_ports(config(), "127.0.0.1".into(), ports,
        stop.clone(), None, |_| {}).unwrap();
    let mut peers = Vec::new();
    for listener in &listeners { peers.push(accept(listener).await); }
    encrypted_start(&mut peers[0], None).await;
    assert_eq!(frame_with_timeout(&mut peers[0], Duration::from_secs(7)).await, (0x1800b, vec![]));
    assert!(tokio::time::timeout(Duration::from_secs(5), peers[0].read_u8()).await.unwrap().is_err());
    drop(peers);
    let mut next = accept(&listeners[0]).await;
    assert_eq!(frame(&mut next).await, (CMD_HU_PROTOCOL_VERSION, vec![8, 4, 16, 1]));
    stop.cancel();
}

#[tokio::test]
async fn system_listener_returns_on_manager_boundary_and_revokes_old_ticket() {
    let stop = DialStop::after_receiver_display();
    let first = tokio::time::Instant::now();
    let old = stop.queue_reopen(SourceReopen::ListenerManager).unwrap();
    let listener = TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
    let port = listener.local_addr().unwrap().port();
    // Simulate the prior Android resolver still holding an unsubmitted ticket.
    assert!(stop.begin_system_dial(Some(first), first + Duration::from_secs(8)));
    assert!(!stop.submit_reopen(old));
    let _cmd = stop.dial("127.0.0.1", port).await.unwrap().unwrap();
    stop.end_listener_refusal();
    assert!(!stop.system_listener_refused(old));
    assert!(stop.pending_reopen_ticket(true).is_none());
    assert!(!stop.begin_system_dial(None, first + Duration::from_secs(9)));
}

#[tokio::test]
async fn system_persistent_cmd_refusal_gives_one_hint_then_one_manager_opportunity() {
    let (mut listeners, ports) = listeners().await;
    drop(listeners.remove(0));
    let stop = Arc::new(DialStop::after_receiver_display().with_android_reopen_ack());
    stop.initial_launch_finished();
    let display = DisplayRequest::new(ReceiverDisplay { confirmed: true, ..Default::default() });
    let (send, mut receive) = mpsc::unbounded_channel();
    let cfg = config(); // SystemAuto without the HONOR / ID9 first-frame watchdog.
    let callback = stop.clone();
    let start = tokio::time::Instant::now();
    let (_hub, _events) = CarLifeHub::connect_to_ports(cfg, "127.0.0.1".into(), ports,
        stop.clone(), Some(display), move |startup| {
            let ticket = callback.pending_reopen_ticket(startup).unwrap();
            assert!(callback.submit_reopen(ticket));
            let _ = send.send((ticket, callback.system_listener_refused(ticket), start.elapsed()));
        }).unwrap();
    let (hint, manager, _) = tokio::time::timeout(Duration::from_secs(11), receive.recv()).await.unwrap().unwrap();
    assert!(!manager);
    stop.finish_reopen(hint);
    let (ticket, manager, elapsed) = tokio::time::timeout(Duration::from_secs(8), receive.recv()).await.unwrap().unwrap();
    assert!(manager && elapsed >= Duration::from_secs(8));
    // Leave the Android callback outstanding while CMD comes back. It must not
    // be able to open the manager while this connection waits for its first byte.
    let listener = TcpListener::bind(("127.0.0.1", ports[0])).await.unwrap();
    let mut cmd = accept(&listener).await;
    assert!(!stop.system_listener_refused(ticket));
    stop.finish_reopen(ticket);
    assert_eq!(frame(&mut cmd).await.0, CMD_HU_PROTOCOL_VERSION);
    assert!(receive.try_recv().is_err());
    stop.cancel();
}

#[tokio::test]
async fn honor_listener_recovery_keeps_dialing_and_only_hints_once() {
    let (mut listeners, ports) = listeners().await;
    drop(listeners.remove(0));
    let stop = Arc::new(DialStop::after_receiver_display());
    stop.initial_launch_finished();
    let display = DisplayRequest::new(ReceiverDisplay { confirmed: true, ..Default::default() });
    let (hint, mut hints) = mpsc::unbounded_channel();
    let mut cfg = config();
    cfg.recover_missing_first_frame = true;
    let (_hub, _events) = CarLifeHub::connect_to_ports(cfg, "127.0.0.1".into(), ports,
        stop.clone(), Some(display), move |startup| { let _ = hint.send(startup); }).unwrap();
    assert!(tokio::time::timeout(Duration::from_millis(6500), hints.recv()).await.is_err());
    assert_eq!(tokio::time::timeout(Duration::from_secs(3), hints.recv()).await.unwrap(), Some(true));
    listeners.insert(0, TcpListener::bind(("127.0.0.1", ports[0])).await.unwrap());
    let mut peers = accept_round(&listeners).await;
    encrypted_start(&mut peers[0], None).await;
    // Even after the phone hint, a missing first sync picture gets a local RESET.
    assert_eq!(frame_with_timeout(&mut peers[0], Duration::from_secs(5)).await, (0x1800b, vec![]));
    assert!(tokio::time::timeout(Duration::from_secs(8), peers[0].read_u8()).await.unwrap().is_err());
    drop(peers);
    let mut next = accept(&listeners[0]).await;
    assert_eq!(frame(&mut next).await, (CMD_HU_PROTOCOL_VERSION, vec![8,4,16,1]));
    assert!(hints.try_recv().is_err());
    stop.cancel();
}

#[test]
fn honor_reset_rechecks_video_at_first_byte() {
    for final_state in [VideoSync::Ready, VideoSync::Expired] {
        let (tx, rx) = watch::channel(VideoSync::Waiting);
        let reset = ResetReason::MissingFirstFrame(rx);
        tx.send_replace(final_state);
        assert!(reset.try_prefix(&mut || panic!("stale RESET")).is_none());
    }
}

#[test]
fn id9_first_frame_reset_does_not_enable_other_sources_or_profiles() {
    for (system, profile, enabled) in [(true, "bmw_id9", true), (false, "bmw_id9", false),
        (true, "bmw_id85", false), (true, "generic", false)] {
        assert_eq!(DialStop::default().with_first_frame_policy(system, profile).system_first_frame_reset, enabled);
    }
}

#[tokio::test]
async fn honor_missing_sync_requests_one_reset_on_the_existing_cmd_then_disarms() {
    missing_sync_reset(true).await;
}

#[tokio::test]
async fn id9_system_missing_sync_recovers_once_and_static_picture_disarms_timer() {
    missing_sync_reset(false).await;
}

async fn missing_sync_reset(honor: bool) {
    let (listeners, ports) = listeners().await;
    let stop = Arc::new(DialStop::default().with_first_frame_policy(true, if honor { "generic" } else { "bmw_id9" }));
    let mut cfg = config();
    cfg.recover_missing_first_frame = honor;
    let (_hub, mut events) = CarLifeHub::connect_to_ports(cfg, "127.0.0.1".into(), ports,
        stop.clone(), None, |_| panic!("system engine must not be relaunched")).unwrap();
    for delayed in [true, false] {
        let mut peers = accept_round(&listeners).await;
        let (seed, _, _) = encrypted_start(&mut peers[0], None).await;
        if delayed {
            peers[1].write_all(&build_media_frame(VIDEO_HEARTBEAT, 0, &[])).await.unwrap();
            assert_eq!(frame_with_timeout(&mut peers[0], Duration::from_secs(5)).await, (0x1800b, vec![]));
            assert!(tokio::time::timeout(Duration::from_millis(2200), peers[0].read_u8()).await.is_err());
        }
        let encrypted = crypt(H264_SYNC, Some(&seed), true).unwrap();
        peers[1].write_all(&build_media_frame(VIDEO_DATA, 0, &encrypted)).await.unwrap();
        tokio::time::timeout(Duration::from_secs(2), async {
            while let Some(event) = events.recv().await {
                if matches!(event, CarLifeEvent::VideoFrameTagged { .. }) { return; }
            }
            panic!("source exited");
        }).await.unwrap();
        assert!(tokio::time::timeout(Duration::from_millis(2400), peers[0].read_u8()).await.is_err());
    }
    stop.cancel();
}

#[tokio::test]
async fn encrypted_video_socket_without_sync_picture_retries_encrypted() {
    let (listeners, ports) = listeners().await;
    let stop = Arc::new(DialStop::default());
    let (_hub, _events) = CarLifeHub::connect_to_ports(config(), "127.0.0.1".into(), ports,
        stop.clone(), None, |_| {}).unwrap();
    let mut peers = Vec::new();
    for listener in &listeners { peers.push(accept(listener).await); }
    let (seed, _, _) = encrypted_start(&mut peers[0], None).await;
    // A heartbeat and pictures without their parameter sets cannot start a decoder.
    peers[1].write_all(&build_media_frame(VIDEO_HEARTBEAT, 0, &[])).await.unwrap();
    let incomplete = [0,0,0,1,0x65,0x80,0,0,0,1,0x41,0x80];
    let encrypted = crypt(&incomplete, Some(&seed), true).unwrap();
    peers[1].write_all(&build_media_frame(VIDEO_DATA, 0, &encrypted)).await.unwrap();
    assert_eq!(frame_with_timeout(&mut peers[0], Duration::from_secs(7)).await, (0x1800b, vec![]));
    assert_eq!(tokio::time::timeout(Duration::from_secs(5), peers[0].read_u8()).await
        .expect("VIDEO without a sync picture must expire").unwrap_err().kind(), std::io::ErrorKind::UnexpectedEof);
    drop(peers);
    let mut next = accept(&listeners[0]).await;
    assert_eq!(frame(&mut next).await, (CMD_HU_PROTOCOL_VERSION, vec![8, 4, 16, 1]));
    stop.cancel();
}

#[tokio::test]
async fn id9_plain_first_frame_recovery_ignores_heartbeats_and_stops_on_sync() {
    let (listeners, ports) = listeners().await;
    let stop = Arc::new(DialStop::default().with_first_frame_policy(true, "bmw_id9"));
    let (_hub, mut events) = CarLifeHub::connect_to_ports(config(), "127.0.0.1".into(), ports,
        stop.clone(), None, |_| panic!("no entry restart")).unwrap();
    let mut probe = accept_round(&listeners).await;
    assert_eq!(frame(&mut probe[0]).await.0, CMD_HU_PROTOCOL_VERSION);
    send(&mut probe[0], CMD_VERSION_MATCH_STATUS, &[8, 2]).await;
    assert!(tokio::time::timeout(Duration::from_secs(1), probe[0].read_u8()).await.unwrap().is_err());
    drop(probe);
    let mut peers = accept_round(&listeners).await;
    plain_start(&mut peers[0]).await;
    peers[1].write_all(&build_media_frame(VIDEO_HEARTBEAT, 0, &[])).await.unwrap();
    assert_eq!(frame_with_timeout(&mut peers[0], Duration::from_secs(5)).await, (0x1800b, vec![]));
    peers[1].write_all(&build_media_frame(VIDEO_DATA, 0, H264_SYNC)).await.unwrap();
    tokio::time::timeout(Duration::from_secs(2), async {
        while let Some(event) = events.recv().await {
            if matches!(event, CarLifeEvent::VideoFrameTagged { .. }) { return; }
        }
        panic!("source exited");
    }).await.unwrap();
    assert!(tokio::time::timeout(Duration::from_millis(6500), peers[0].read_u8()).await.is_err());
    stop.cancel();
}

#[tokio::test]
async fn automatic_plain_start_without_a_sync_picture_tries_32_then_returns_to_41() {
    let (listeners, ports) = listeners().await;
    let stop = Arc::new(DialStop::default());
    let (_hub, _events) = CarLifeHub::connect_to_ports(config(), "127.0.0.1".into(), ports,
        stop.clone(), None, |_| {}).unwrap();
    let mut probe = accept_round(&listeners).await;
    assert_eq!(frame(&mut probe[0]).await, (CMD_HU_PROTOCOL_VERSION, vec![8, 4, 16, 1]));
    send(&mut probe[0], CMD_VERSION_MATCH_STATUS, &[8, 2]).await;
    assert!(tokio::time::timeout(Duration::from_secs(1), probe[0].read_u8()).await.unwrap().is_err());
    drop(probe);

    for _ in 0..3 {
        let mut peers = accept_round(&listeners).await;
        plain_start(&mut peers[0]).await;
        peers[1].write_all(&build_media_frame(VIDEO_HEARTBEAT, 0, &[])).await.unwrap();
        assert_eq!(frame_with_timeout(&mut peers[0], Duration::from_secs(7)).await, (0x1800b, vec![]));
        assert_eq!(tokio::time::timeout(Duration::from_secs(5), peers[0].read_u8()).await
            .expect("unconfirmed plaintext video must expire").unwrap_err().kind(),
            std::io::ErrorKind::UnexpectedEof);
    }
    let mut legacy = accept_round(&listeners).await;
    assert_eq!(frame(&mut legacy[0]).await, (CMD_HU_PROTOCOL_VERSION, vec![8, 3, 16, 2]));
    send(&mut legacy[0], CMD_VERSION_MATCH_STATUS, &[8, 2]).await;
    assert!(tokio::time::timeout(Duration::from_secs(2), legacy[0].read_u8()).await.unwrap().is_err());
    drop(legacy);

    let mut next = accept(&listeners[0]).await;
    assert_eq!(frame(&mut next).await, (CMD_HU_PROTOCOL_VERSION, vec![8, 4, 16, 1]));
    stop.cancel();
}

#[test]
fn queued_authentication_is_observed_before_the_blocking_worker_runs() {
    tokio::runtime::Builder::new_current_thread().enable_all().max_blocking_threads(1)
        .build().unwrap().block_on(async {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let mut peer = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let stream = accept(&listener).await;
        let (events, _rx) = mpsc::unbounded_channel();
        let mut cfg = config();
        cfg.dialect = CarLifeDialect::CarWithEncrypted41;
        let state = Arc::new(Mutex::new(Session::new(cfg.dialect)));
        let cmd = tokio::spawn(run(stream, events, Arc::new(Mutex::new((1280,720))),
            DisplayRequest::new(ReceiverDisplay::default()), cfg, state.clone(), Arc::default(), false));
        assert_eq!(frame(&mut peer).await.0, CMD_HU_PROTOCOL_VERSION);
        send(&mut peer, CMD_VERSION_MATCH_STATUS, &[8,1]).await;
        assert_eq!(frame(&mut peer).await.0, CMD_HU_STATISTIC_INFO);
        let mut info = Vec::new();
        for (id, value) in [(4, "Samsung"), (14, "Fold7"), (20, "sdk")] {
            proto::string(&mut info, id, value);
        }
        send(&mut peer, CMD_MD_INFO, &info).await;
        assert_eq!(frame(&mut peer).await.0, CMD_HU_INFO);
        assert_eq!(frame(&mut peer).await.0, CMD_HU_AUTHEN_REQUEST);
        let (entered_tx, entered) = tokio::sync::oneshot::channel();
        let (release, blocked) = std::sync::mpsc::channel();
        let worker = tokio::task::spawn_blocking(move || {
            let _ = entered_tx.send(());
            let _ = blocked.recv_timeout(Duration::from_secs(3));
        });
        entered.await.unwrap();
        let batch = [
            build_cmd_frame(CMD_SCREEN_ON, &[]),
            build_cmd_frame(CMD_MD_AUTHEN_RESPONSE, &[]),
        ].concat();
        peer.write_all(&batch).await.unwrap();
        let observed = tokio::time::timeout(Duration::from_secs(1), async {
            while !state.lock().protocol_evidence().authentication {
                tokio::time::sleep(Duration::from_millis(5)).await;
            }
        }).await;
        release.send(()).unwrap();
        worker.await.unwrap();
        assert!(observed.is_ok(), "CMD must record authentication before dispatching validation");
        assert!(cmd.await.unwrap().is_err(), "invalid proof must still fail validation");
    });
}

#[test]
fn buffered_authentication_requires_a_complete_frame() {
    let progress = Progress::default();
    let batch = [
        build_cmd_frame(CMD_MD_AUTHEN_RESULT, &[8, 1]),
        build_cmd_frame(CMD_MD_AUTHEN_RESPONSE, &[0x0a, 1, b'x']),
    ].concat();
    observe_buffered_authentication(&progress, CarLifeDialect::CarWithEncrypted41, &batch[..batch.len() - 1]);
    assert!(!progress.evidence().authentication);
    observe_buffered_authentication(&progress, CarLifeDialect::CarWithEncrypted41, &batch);
    assert!(progress.evidence().authentication);
}

fn spawn_deadline(progress: Arc<Progress>) -> tokio::task::JoinHandle<()> {
    tokio::spawn(async move { handshake_deadline(&progress).await })
}

#[tokio::test]
async fn deferred_source_recovery_outlives_a_half_open_encrypted_round() {
    let (listeners, ports) = listeners().await;
    let stop = Arc::new(DialStop::after_receiver_display());
    let mut config = config();
    config.dialect = CarLifeDialect::CarWithEncrypted41;
    config.recover_missing_first_frame = true;
    let display = DisplayRequest::new(ReceiverDisplay { confirmed: true, ..Default::default() });
    let (reopens, mut reopened) = mpsc::unbounded_channel();
    let (_hub, mut events) = CarLifeHub::connect_to_ports(config, "127.0.0.1".into(), ports,
        stop.clone(), Some(display), move |startup| { let _ = reopens.send(startup); }).unwrap();
    let cache = tokio::spawn(async move {
        while let Some(event) = events.recv().await {
            if let CarLifeEvent::SourceReset { cache_cleared: Some(cleared) } = event { cleared.notify_one(); }
        }
    });

    let mut first = accept_round(&listeners).await;
    encrypted_start(&mut first[0], None).await;
    let mut retired_video = Vec::new();
    tokio::time::timeout(Duration::from_secs(7), first[1].read_to_end(&mut retired_video)).await.unwrap().unwrap();
    let mut second = accept_round(&listeners).await;
    assert!(reopened.try_recv().is_err());
    let connected = tokio::time::Instant::now();
    let (_read, mut write) = second.remove(0).into_split();
    let controls = tokio::spawn(async move {
        let frame = build_cmd_frame(0x10022, &[]);
        while write.write_all(&frame).await.is_ok() {
            tokio::time::sleep(Duration::from_millis(250)).await;
        }
    });
    stop.initial_launch_finished();
    assert_eq!(tokio::time::timeout(Duration::from_secs(11), reopened.recv()).await.unwrap(), Some(true));
    assert!(connected.elapsed() >= Duration::from_secs(7));
    stop.cancel();
    controls.abort();
    cache.abort();
}

#[tokio::test]
async fn carwith_listener_recovery_tries_native_canvas_before_falling_back() {
    exercise_native_canvas_after_listener_recovery(NativeFallback::ListenerReady).await;
}

#[tokio::test]
async fn carwith_native_canvas_timeout_reopens_a_closed_listener_once() {
    exercise_native_canvas_after_listener_recovery(NativeFallback::ListenerClosed).await;
}

#[tokio::test]
async fn carwith_transport_close_during_native_canvas_trial_keeps_native() {
    exercise_native_canvas_after_listener_recovery(NativeFallback::TransportClosed).await;
}

#[tokio::test]
async fn carwith_native_fallback_waits_if_only_video_listener_is_late() {
    exercise_native_canvas_after_listener_recovery(NativeFallback::VideoListenerLate).await;
}

#[tokio::test]
async fn carwith_native_fallback_reopens_if_lower_canvas_never_produces_video() {
    exercise_native_canvas_after_listener_recovery(NativeFallback::NoVideo).await;
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum NativeFallback { ListenerReady, ListenerClosed, TransportClosed, VideoListenerLate, NoVideo }

async fn wait_for_startup_reopen(reopened: &mut mpsc::UnboundedReceiver<bool>,
    events: &mut mpsc::UnboundedReceiver<CarLifeEvent>) -> Option<bool> {
    loop {
        tokio::select! {
            retry = reopened.recv() => return retry,
            event = events.recv() => match event? {
                CarLifeEvent::SourceReset { cache_cleared: Some(cleared) } => cleared.notify_one(),
                _ => (),
            },
        }
    }
}

async fn exercise_native_canvas_after_listener_recovery(scenario: NativeFallback) {
    let (mut listeners, mut ports) = listeners().await;
    let cmd_listener = tokio::net::TcpSocket::new_v4().unwrap();
    cmd_listener.set_reuseaddr(true).unwrap();
    cmd_listener.bind("127.0.0.1:0".parse().unwrap()).unwrap();
    ports[0] = cmd_listener.local_addr().unwrap().port();

    let stop = Arc::new(DialStop::after_receiver_display());
    stop.initial_launch_finished();
    let mut config = config();
    config.dialect = CarLifeDialect::CarWithEncrypted41;
    config.recover_missing_first_frame = true;
    let native_canvas = (2736, 800);
    let display = DisplayRequest::new(ReceiverDisplay {
        size: native_canvas, max_fps: Some(30), confirmed: true, ..Default::default()
    });
    let (reopens, mut reopened) = mpsc::unbounded_channel();
    let (_hub, mut events) = CarLifeHub::connect_to_ports(config, "127.0.0.1".into(), ports,
        stop.clone(), Some(display), move |startup| { let _ = reopens.send(startup); }).unwrap();

    assert_eq!(tokio::time::timeout(Duration::from_secs(12), reopened.recv()).await.unwrap(), Some(true));
    listeners[0] = cmd_listener.listen(8).unwrap();
    let mut first = accept_round(&listeners).await;
    encrypted_start_with_canvas(&mut first[0], None, native_canvas).await;
    if scenario == NativeFallback::TransportClosed {
        drop(first);
        let mut replacement = accept_round(&listeners).await;
        encrypted_start_with_canvas(&mut replacement[0], None, native_canvas).await;
        assert!(reopened.try_recv().is_err());
        stop.cancel();
        return;
    }

    // A real native-canvas failure consumes the trial, even when the entry launch already ran once.
    let mut retired_video = Vec::new();
    tokio::time::timeout(Duration::from_secs(7), first[1].read_to_end(&mut retired_video)).await.unwrap().unwrap();
    drop(first);
    if scenario == NativeFallback::ListenerClosed {
        drop(listeners.remove(0));
        let cmd_listener = tokio::net::TcpSocket::new_v4().unwrap();
        cmd_listener.set_reuseaddr(true).unwrap();
        cmd_listener.bind((std::net::Ipv4Addr::LOCALHOST, ports[0]).into()).unwrap();
        let retry = tokio::time::timeout(Duration::from_secs(6), wait_for_startup_reopen(&mut reopened, &mut events)).await.unwrap();
        assert_eq!(retry, Some(true));
        listeners.insert(0, cmd_listener.listen(8).unwrap());
    }
    if scenario == NativeFallback::VideoListenerLate {
        drop(listeners.remove(1));
        let _cmd = accept(&listeners[0]).await;
        assert!(tokio::time::timeout(Duration::from_millis(450),
            wait_for_startup_reopen(&mut reopened, &mut events)).await.is_err());
        listeners.insert(1, TcpListener::bind((std::net::Ipv4Addr::LOCALHOST, ports[1])).await.unwrap());
    }
    let mut fallback = accept_round(&listeners).await;
    let (mut seed, _, _) = encrypted_start_with_canvas(&mut fallback[0], None, (2560, 748)).await;
    if scenario == NativeFallback::NoVideo {
        let retry = tokio::time::timeout(Duration::from_secs(7), wait_for_startup_reopen(&mut reopened, &mut events)).await.unwrap();
        assert_eq!(retry, Some(true));
        drop(fallback);
        fallback = accept_round(&listeners).await;
        (seed, _, _) = encrypted_start_with_canvas(&mut fallback[0], None, (2560, 748)).await;
    }
    assert!(reopened.try_recv().is_err());
    fallback[1].write_all(&build_media_frame(VIDEO_DATA, 0, &crypt(H264_SYNC, Some(&seed), true).unwrap())).await.unwrap();
    tokio::time::timeout(Duration::from_secs(3), async {
        while !matches!(events.recv().await.unwrap(), CarLifeEvent::VideoFrameTagged { .. }) {}
    }).await.unwrap();
    stop.cancel();
}

#[tokio::test]
async fn receiver_gated_source_recovers_from_the_first_half_open_handshake() {
    let (listeners, ports) = listeners().await;
    let stop = Arc::new(DialStop::after_receiver_display());
    let mut config = config();
    config.dialect = CarLifeDialect::CarWithEncrypted41;
    let display = DisplayRequest::new(ReceiverDisplay { confirmed: true, ..Default::default() });
    let (reopens, mut reopened) = mpsc::unbounded_channel();
    let (_hub, mut events) = CarLifeHub::connect_to_ports(config, "127.0.0.1".into(), ports,
        stop.clone(), Some(display), move |startup| { let _ = reopens.send(startup); }).unwrap();
    let cache = tokio::spawn(async move {
        while let Some(event) = events.recv().await {
            if let CarLifeEvent::SourceReset { cache_cleared: Some(cleared) } = event { cleared.notify_one(); }
        }
    });
    stop.initial_launch_finished();
    let mut peers = accept_round(&listeners).await;
    assert_eq!(frame(&mut peers[0]).await.0, CMD_HU_PROTOCOL_VERSION);
    let started = tokio::time::Instant::now();
    let (_read, mut write) = peers.remove(0).into_split();
    let controls = tokio::spawn(async move {
        let frame = build_cmd_frame(0x10022, &[]);
        while write.write_all(&frame).await.is_ok() { tokio::time::sleep(Duration::from_millis(250)).await; }
    });
    assert_eq!(tokio::time::timeout(Duration::from_secs(11), reopened.recv()).await.unwrap(), Some(true));
    assert!(started.elapsed() >= Duration::from_secs(7));
    stop.cancel();
    controls.abort();
    cache.abort();
}

#[tokio::test]
async fn receiver_gated_source_recovers_once_after_sockets_close_before_the_first_handshake() {
    let (listeners, ports) = listeners().await;
    let stop = Arc::new(DialStop::after_receiver_display().with_android_reopen_ack());
    let mut config = config();
    config.dialect = CarLifeDialect::CarWithEncrypted41;
    let display = DisplayRequest::new(ReceiverDisplay { confirmed: true, ..Default::default() });
    let (reopens, mut reopened) = mpsc::unbounded_channel();
    let (_hub, mut events) = CarLifeHub::connect_to_ports(config, "127.0.0.1".into(), ports,
        stop.clone(), Some(display), move |startup| { let _ = reopens.send(startup); }).unwrap();

    let mut peers = accept_round(&listeners).await;
    assert_eq!(frame(&mut peers[0]).await.0, CMD_HU_PROTOCOL_VERSION);
    drop(listeners);
    drop(peers);
    tokio::time::timeout(Duration::from_secs(3), async {
        while !matches!(events.recv().await.unwrap(), CarLifeEvent::NavigationAudioReset) {}
    }).await.unwrap();

    assert!(stop.needs_initial_entry());
    assert!(reopened.try_recv().is_err());
    stop.initial_launch_finished();
    assert_eq!(tokio::time::timeout(Duration::from_secs(12), reopened.recv()).await
        .expect("closed pre-handshake sockets must leave startup recovery eligible"), Some(true));
    let ticket = stop.pending_reopen_ticket(true).unwrap();
    assert!(stop.submit_reopen(ticket));
    stop.finish_reopen(ticket);
    assert!(tokio::time::timeout(Duration::from_secs(10), reopened.recv()).await.is_err());
    stop.cancel();
    while events.recv().await.is_some() {}
}

#[tokio::test]
async fn receiver_gated_source_does_not_reopen_after_a_completed_first_handshake() {
    let (listeners, ports) = listeners().await;
    let stop = Arc::new(DialStop::after_receiver_display().with_android_reopen_ack());
    let mut config = config();
    config.dialect = CarLifeDialect::CarWithEncrypted41;
    let display = DisplayRequest::new(ReceiverDisplay { confirmed: true, ..Default::default() });
    let (reopens, mut reopened) = mpsc::unbounded_channel();
    let (_hub, mut events) = CarLifeHub::connect_to_ports(config, "127.0.0.1".into(), ports,
        stop.clone(), Some(display), move |startup| { let _ = reopens.send(startup); }).unwrap();

    let mut peers = accept_round(&listeners).await;
    encrypted_start(&mut peers[0], None).await;
    drop(listeners);
    drop(peers);
    tokio::time::timeout(Duration::from_secs(3), async {
        while !matches!(events.recv().await.unwrap(), CarLifeEvent::NavigationAudioReset) {}
    }).await.unwrap();

    assert!(stop.needs_initial_entry());
    stop.initial_launch_finished();
    assert!(tokio::time::timeout(Duration::from_secs(12), reopened.recv()).await.is_err());
    stop.cancel();
    while events.recv().await.is_some() {}
}

#[tokio::test]
async fn receiver_gated_source_recovers_once_when_its_reused_entry_disappears() {
    let (listeners, ports) = listeners().await;
    let stop = Arc::new(DialStop::after_receiver_display());
    let mut config = config();
    config.dialect = CarLifeDialect::CarWithEncrypted41;
    config.recover_missing_first_frame = true;
    let display = DisplayRequest::new(ReceiverDisplay { confirmed: true, ..Default::default() });
    let (reopens, mut reopened) = mpsc::unbounded_channel();
    let (_hub, mut events) = CarLifeHub::connect_to_ports(config, "127.0.0.1".into(), ports,
        stop.clone(), Some(display), move |startup| { let _ = reopens.send(startup); }).unwrap();

    let mut peers = accept_round(&listeners).await;
    let (seed, _, _) = encrypted_start(&mut peers[0], None).await;
    peers[1].write_all(&build_media_frame(VIDEO_DATA, 0, &crypt(H264_SYNC, Some(&seed), true).unwrap())).await.unwrap();
    tokio::time::timeout(Duration::from_secs(3), async {
        while !matches!(events.recv().await.unwrap(), CarLifeEvent::VideoFrameTagged { .. }) {}
    }).await.unwrap();
    assert!(!stop.needs_initial_entry());
    stop.initial_launch_finished();
    assert!(reopened.try_recv().is_err());
    drop(listeners);
    drop(peers);

    assert_eq!(tokio::time::timeout(Duration::from_secs(12), reopened.recv()).await.unwrap(), Some(true));
    assert!(tokio::time::timeout(Duration::from_secs(9), reopened.recv()).await.is_err());
    stop.cancel();
}

#[tokio::test]
async fn generic_carwith_reopens_once_when_start_has_no_sync_picture() {
    let (listeners, ports) = listeners().await;
    let stop = Arc::new(DialStop::default());
    let mut config = config();
    config.dialect = CarLifeDialect::CarWithEncrypted41;
    config.recover_missing_first_frame = true;
    let (reopens, mut reopened) = mpsc::unbounded_channel();
    let (video, mut pictures) = mpsc::unbounded_channel();
    let (_hub, mut events) = CarLifeHub::connect_to_ports(config, "127.0.0.1".into(), ports,
        stop.clone(), None, move |startup| { let _ = reopens.send(startup); }).unwrap();
    let cache = tokio::spawn(async move {
        while let Some(event) = events.recv().await {
            match event {
                CarLifeEvent::SourceReset { cache_cleared: Some(cleared) } => cleared.notify_one(),
                CarLifeEvent::VideoFrameTagged { data, codec, .. } => {
                    let _ = video.send(super::super::video::is_configured_sync(codec, &data));
                }
                _ => {}
            }
        }
    });
    let start = std::time::Instant::now();
    let mut first = accept_round(&listeners).await;
    encrypted_start(&mut first[0], None).await;
    let started = start.elapsed();
    // Keep the original total budget. Check that RESET precedes the single restart
    // and that the retry is still on the original CMD before opening new sockets.
    tokio::time::timeout(Duration::from_secs(7), async {
        assert_eq!(timed_frame(&mut first[0], Duration::from_secs(4), "first VIDEO RESET").await,
            (0x1800b, vec![]));
        assert_eq!(reopened.recv().await, Some(true));
    }).await.expect("missing restart");
    let reopened_at = start.elapsed();
    let mut pending = Vec::new();
    tokio::time::timeout(Duration::from_secs(2), first[1].read_to_end(&mut pending)).await.unwrap().unwrap();

    let mut second = accept_round(&listeners).await;
    let (seed, _, _) = encrypted_start(&mut second[0], None).await;
    let restarted = start.elapsed();
    // Wait for the second encoder's actual keyframe request rather than racing
    // the 5 s timer by sending a picture at the same instant.
    tokio::select! {
        biased;
        retry = reopened.recv() => panic!("unexpected second restart: {retry:?}"),
        reset = timed_frame(&mut second[0], Duration::from_secs(7), "second VIDEO RESET") => {
            assert_eq!(reset, (0x1800b, vec![]));
        }
    }
    let sent = start.elapsed();
    let encrypted = crypt(H264_SYNC, Some(&seed), true).unwrap();
    second[1].write_all(&build_media_frame(VIDEO_DATA, 0, &encrypted)).await.unwrap();
    assert_eq!(tokio::time::timeout(Duration::from_secs(2), pictures.recv()).await.expect("no picture after restart"), Some(true));
    assert!(reopened.try_recv().is_err());
    eprintln!("CarWith handshake={started:?} recovery={:?} reconnect={:?} picture={:?}",
        reopened_at - started, restarted - reopened_at, start.elapsed() - sent);
    stop.cancel();
    cache.abort();
}

#[tokio::test(start_paused = true)]
async fn configured_picture_at_the_deadline_wins_and_a_retired_round_stays_expired() {
    let budget = Duration::from_secs(4);
    let start = Arc::new(Notify::new());
    let old = watch::Sender::new(VideoSync::Waiting);
    start.notify_one();
    video_start_deadline(start.clone(), Some(old.clone()), budget).await;
    assert_eq!(*old.borrow(), VideoSync::Expired);

    let current = watch::Sender::new(VideoSync::Waiting);
    start.notify_one();
    let deadline = video_start_deadline(start, Some(current.clone()), budget);
    tokio::pin!(deadline);
    tokio::select! { biased; _ = &mut deadline => panic!("deadline fired early"), _ = async {} => {} }
    tokio::time::advance(budget).await;
    assert!(!old.send_if_modified(|state| state.finish(VideoSync::Ready)));
    assert_eq!(*current.borrow(), VideoSync::Waiting);
    assert!(current.send_if_modified(|state| state.finish(VideoSync::Ready)));
    assert!(tokio::time::timeout(Duration::from_millis(1), &mut deadline).await.is_err());
}

#[tokio::test]
async fn generic_carwith_canvas_reopen_consumes_first_frame_recovery() {
    check_canvas_reopen(false).await;
}

#[tokio::test]
async fn generic_carwith_native_trial_requests_sync_before_independent_size_fallback() {
    check_canvas_reopen(true).await;
}

async fn check_canvas_reopen(native: bool) {
    let (listeners, ports) = listeners().await;
    let stop = Arc::new(DialStop::default());
    let mut config = config();
    // A capped source still resizes, but never enters the independent native trial.
    if !native { config.source_max_edge = Some(2560); }
    config.dialect = CarLifeDialect::CarWithEncrypted41;
    config.recover_missing_first_frame = true;
    let display = DisplayRequest::new(ReceiverDisplay::default());
    let (reopens, mut reopened) = mpsc::unbounded_channel();
    let (_hub, mut events) = CarLifeHub::connect_to_ports(config, "127.0.0.1".into(), ports,
        stop.clone(), Some(display.clone()), move |startup| { let _ = reopens.send(startup); }).unwrap();
    let cache = tokio::spawn(async move {
        while let Some(event) = events.recv().await {
            if let CarLifeEvent::SourceReset { cache_cleared: Some(cleared) } = event { cleared.notify_one(); }
        }
    });
    let mut first = accept_round(&listeners).await;
    encrypted_start(&mut first[0], None).await;
    let canvas = (800, 456);
    display.send_replace(ReceiverDisplay { size: canvas, max_fps: Some(30), confirmed: true, preserve_source_canvas: false });
    assert_eq!(tokio::time::timeout(Duration::from_secs(7), reopened.recv()).await.unwrap(), Some(false));
    let mut second = accept_round(&listeners).await;
    encrypted_start_with_canvas(&mut second[0], None, canvas).await;
    if native {
        assert_eq!(timed_frame(&mut second[0], Duration::from_secs(4), "native trial RESET").await,
            (0x1800b, vec![]));
        assert!(reopened.try_recv().is_err());
        // Withhold VIDEO. The independent native size trial must still expire.
        assert_eq!(tokio::time::timeout(Duration::from_secs(5), reopened.recv()).await.unwrap(), Some(true));
    } else {
        assert!(tokio::time::timeout(Duration::from_secs(5), reopened.recv()).await.is_err());
    }
    stop.cancel();
    cache.abort();
}

#[tokio::test(start_paused = true)]
async fn authenticated_deadline_does_not_wait_for_the_session_lock() {
    let state = Arc::new(Mutex::new(Session::default()));
    let progress = state.lock().protocol_progress.clone();
    progress.authentication.store(true, Ordering::Relaxed);
    let deadline = spawn_deadline(progress);
    tokio::task::yield_now().await;
    tokio::time::advance(Duration::from_secs(8)).await;
    tokio::task::yield_now().await;
    assert!(!deadline.is_finished());
    let (entered_tx, entered) = std::sync::mpsc::channel();
    let (release, blocked) = std::sync::mpsc::channel();
    let worker = std::thread::spawn(move || {
        let _guard = state.lock();
        entered_tx.send(()).unwrap();
        blocked.recv_timeout(Duration::from_secs(2)).is_ok()
    });
    // Waiting outside Tokio's paused clock keeps it from advancing to 30s
    // before the other thread acquires the lock.
    entered.recv_timeout(Duration::from_secs(2)).unwrap();
    tokio::time::advance(Duration::from_secs(22)).await;
    deadline.await.unwrap();
    let _ = release.send(());
    assert!(worker.join().unwrap(), "deadline waited for the session lock");
}

#[tokio::test]
async fn automatic_encrypted_handshake_keeps_late_canvas_and_routes_ctrl_voice() {
    let (mut listeners,ports)=listeners().await;
    drop(listeners.remove(1)); // VIDEO is opened only after CMD receives HU4.1.
    let stop=Arc::new(DialStop::default());
    let display=DisplayRequest::new(ReceiverDisplay::default());
    let reopened=Arc::new(std::sync::atomic::AtomicU32::new(0));let observed=reopened.clone();
    let (hub,mut events)=CarLifeHub::connect_to_ports(config(),"127.0.0.1".into(),ports,stop.clone(),Some(display.clone()),move |_| {
        observed.fetch_add(1,std::sync::atomic::Ordering::Relaxed);
    }).unwrap();
    let mut peers=Vec::new();for listener in &listeners {peers.push(accept(listener).await);}
    let (seed,challenge,late)=encrypted_start(&mut peers[0],Some(ports[1])).await;
    let (listener,peer)=late.unwrap();listeners.insert(1,listener);peers.insert(1,peer);
    let encrypted = crypt(H264_SYNC, Some(&seed), true).unwrap();
    peers[1].write_all(&build_media_frame(VIDEO_DATA, 0, &encrypted)).await.unwrap();
    tokio::time::timeout(Duration::from_secs(1),async {loop {
        if let Some(CarLifeEvent::VideoFrameTagged {data, codec, ..}) = events.recv().await {
            assert!(super::super::video::is_configured_sync(codec, &data));
            break;
        }
    }}).await.unwrap();
    assert!(hub.system_voice_epoch().is_none());
    let Some(VoiceRoute::EncryptedCtrl(epoch)) = hub.system_voice_route() else { panic!("expected encrypted CTRL") };
    assert!(hub.encrypted_voice_start(epoch));
    let (id,body)=frame(&mut peers[5]).await;assert_eq!(id,CTRL_CAR_HARD_KEY_CODE);
    assert_eq!(first_int(&crypt(&body,Some(&seed),false).unwrap(),1),Some(0x21));
    display.send_replace(ReceiverDisplay {size:(1920,720),max_fps:Some(60),confirmed:true, preserve_source_canvas: false});
    assert!(tokio::time::timeout(Duration::from_millis(8250),peers[0].read_u8()).await.is_err(),
        "a configured sync picture must disarm the VIDEO startup deadline");
    assert_eq!(reopened.load(std::sync::atomic::Ordering::Relaxed),0);
    drop(peers);
    let mut next=Vec::new();for listener in &listeners {next.push(accept(listener).await);}
    assert_eq!(frame(&mut next[0]).await,(CMD_HU_PROTOCOL_VERSION,vec![8,4,16,1]));
    send(&mut next[0],CMD_VERSION_MATCH_STATUS,&[8,1]).await;
    assert_eq!(frame(&mut next[0]).await.0,CMD_HU_STATISTIC_INFO);
    let mut info=Vec::new();for (id,text) in [(4,"Samsung"),(14,"Fold7"),(20,"sdk")] {proto::string(&mut info,id,text);}
    send(&mut next[0],CMD_MD_INFO,&info).await;
    assert_eq!(frame(&mut next[0]).await.0,CMD_HU_INFO);
    let (id,body)=frame(&mut next[0]).await;assert_eq!(id,CMD_HU_AUTHEN_REQUEST);
    assert_ne!(pb_first_string(&body,1).unwrap(),challenge,"a retry must not reuse challenge or cipher state");
    stop.cancel();
    assert_eq!(tokio::time::timeout(Duration::from_secs(1),next[0].read_u8()).await.unwrap().unwrap_err().kind(),std::io::ErrorKind::UnexpectedEof);
}

#[tokio::test(start_paused=true)]
async fn probe_deadline_is_absolute_and_completed_plain_reconfiguration_is_not_a_new_probe() {
    let deadline = spawn_deadline(Arc::new(Progress::default()));
    tokio::task::yield_now().await;
    tokio::time::advance(Duration::from_secs(7)).await;
    assert!(!deadline.is_finished());
    tokio::time::advance(Duration::from_secs(1)).await;
    deadline.await.unwrap();
    let progress = Arc::new(Progress::default());
    progress.authentication.store(true, Ordering::Relaxed);
    let deadline = spawn_deadline(progress);
    tokio::task::yield_now().await;
    tokio::time::advance(Duration::from_secs(8)).await;
    tokio::task::yield_now().await;
    assert!(!deadline.is_finished());
    tokio::time::advance(Duration::from_secs(22)).await;
    deadline.await.unwrap();
    let session = Session::new(CarLifeDialect::SystemPlain30);
    session.protocol_progress.started.store(true, Ordering::Relaxed);
    assert!(!session.started, "video reconfiguration clears live START");
    let deadline = spawn_deadline(session.protocol_progress.clone());
    tokio::task::yield_now().await;
    tokio::time::advance(Duration::from_secs(60)).await;
    tokio::task::yield_now().await;
    assert!(!deadline.is_finished());
    deadline.abort();
}

#[tokio::test]
async fn rejected_encrypted_probe_trials_plain_then_locks_its_success_and_cmd_voice() {
    let (listeners,ports)=listeners().await;
    let stop=Arc::new(DialStop::default());
    let (hub,mut events)=CarLifeHub::connect_to_ports(config(),"127.0.0.1".into(),ports,stop.clone(),None,|_|{}).unwrap();
    let mut probe=accept(&listeners[0]).await;
    let mut probe_lanes=Vec::new();for listener in &listeners[1..] {probe_lanes.push(accept(listener).await);}
    assert_eq!(frame(&mut probe).await,(CMD_HU_PROTOCOL_VERSION,vec![8,4,16,1]));
    send(&mut probe,CMD_VERSION_MATCH_STATUS,&[8,2]).await;
    assert!(tokio::time::timeout(Duration::from_secs(1),probe.read_u8()).await.unwrap().is_err());
    drop(probe_lanes);
    let mut cmd=accept(&listeners[0]).await;
    let mut lanes=Vec::new();for listener in &listeners[1..] {lanes.push(accept(listener).await);}
    plain_start(&mut cmd).await;
    lanes[0].write_all(&build_media_frame(VIDEO_DATA, 0, H264_SYNC)).await.unwrap();
    tokio::time::timeout(Duration::from_secs(1), async {
        while !matches!(events.recv().await.unwrap(), CarLifeEvent::VideoFrameTagged { .. }) {}
    }).await.unwrap();
    let old_epoch=hub.system_voice_epoch().unwrap();
    hub.voice_start();
    let (id,body)=frame(&mut cmd).await;assert_eq!(id,0x68008);assert_eq!(first_int(&body,1),Some(0x21));
    drop(lanes.remove(0));
    let mut recovered_video = accept(&listeners[1]).await;
    assert_eq!(frame(&mut cmd).await.0, CMD_HU_FEATURE_CONFIG_RESPONSE);
    send(&mut cmd, 0x10022, &[]).await;
    assert_eq!(frame(&mut cmd).await.0, CMD_VIDEO_ENCODER_INIT);
    send(&mut cmd, CMD_VIDEO_ENCODER_INIT_DONE, &proto_encoder_info_payload(1280, 720, 30)).await;
    assert_eq!(frame(&mut cmd).await.0, CMD_VIDEO_ENCODER_START);
    // This new VIDEO socket must get its own first picture, without rebuilding CMD.
    assert_eq!(frame_with_timeout(&mut cmd, Duration::from_secs(7)).await, (0x1800b, vec![]));
    recovered_video.write_all(&build_media_frame(VIDEO_DATA, 0, H264_SYNC)).await.unwrap();
    tokio::time::timeout(Duration::from_secs(1), async {
        while !matches!(events.recv().await.unwrap(), CarLifeEvent::VideoFrameTagged { .. }) {}
    }).await.unwrap();
    assert!(tokio::time::timeout(Duration::from_millis(10500), cmd.read_u8()).await.is_err(),
        "plaintext VIDEO recovery must retain CMD after the first picture");
    drop(cmd);
    tokio::time::timeout(Duration::from_millis(750), async {
        while !matches!(events.recv().await.unwrap(), CarLifeEvent::SourceReset { .. }) {}
    }).await.expect("retired round must reset the source before dialing CMD again");
    let mut next=accept(&listeners[0]).await;
    assert_eq!(frame(&mut next).await,(CMD_HU_PROTOCOL_VERSION,vec![8,3,16,0]));
    assert!(!hub.system_voice_key_for_epoch(old_epoch,0x22),"old CMD voice lease must not cross a retry");
    send(&mut next,CMD_VERSION_MATCH_STATUS,&[8,1]).await;
    assert_eq!(frame(&mut next).await.0,CMD_HU_STATISTIC_INFO);
    send(&mut next,CMD_MD_INFO,&[]).await;
    assert_eq!(frame(&mut next).await.0,CMD_HU_INFO);
    assert_eq!(frame(&mut next).await.0,CMD_HU_FEATURE_CONFIG_RESPONSE);
    send(&mut next,CMD_MD_RSA_KEY_REQUEST,&[]).await;
    assert!(tokio::time::timeout(Duration::from_secs(1),next.read_u8()).await.unwrap().is_err());
    let mut upgraded=accept(&listeners[0]).await;
    assert_eq!(frame(&mut upgraded).await,(CMD_HU_PROTOCOL_VERSION,vec![8,4,16,1]));
    stop.cancel();
}
