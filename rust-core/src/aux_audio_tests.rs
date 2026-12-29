//! Loopback receiver tests exercising Controller, resource ACKs and real Opus UDP.
use super::{Controller,Input,MainCommand,Session};
use crate::audio_diagnostics::PortRefusal;
use crate::call_audio::OfferResult;
use crate::{airplay::{AirplayParams,AudioCodec,SocketProvider},aux_setup::Kind,bplist::{self,Value},modes::Modes,rtsp::{RtspChannel,RtspMessage},speech_resource::SpeechResource};
use std::{collections::VecDeque,sync::{Arc,atomic::{AtomicBool, Ordering}},time::{Duration,Instant}};
use parking_lot::Mutex;
use tokio::{net::{TcpListener,TcpStream,UdpSocket},sync::{mpsc,watch},io::{AsyncReadExt,AsyncWriteExt}};

struct Factory { receive: bool }
impl SocketProvider for Factory {
    fn open_tcp(&self,_:&str,_:u16,_:u32)->Option<TcpStream>{None}
    fn open_udp(&self,host:&str,port:u16)->Option<UdpSocket>{
        let socket=std::net::UdpSocket::bind("127.0.0.1:0").ok()?;
        if port != 0 || !self.receive { socket.connect((host,port)).ok()?; }
        socket.set_nonblocking(true).ok()?;UdpSocket::from_std(socket).ok()
    }
}
struct Fixture {
    ring: watch::Sender<i64>,
    media: tokio::sync::watch::Receiver<crate::udp_keepalive::MediaState>,
    controller:Controller,input:Arc<Input>,peer:TcpStream,data:UdpSocket,sync:UdpSocket,
    commands:mpsc::UnboundedReceiver<&'static str>,fallback:mpsc::UnboundedReceiver<crate::engine::SourceEvent>,
    command_task:tokio::task::JoinHandle<()>,buffer:Vec<u8>,order:Vec<String>,
    received: VecDeque<RtspMessage>,
    shutdown:Arc<crate::shutdown::EngineShutdown>,
    installed_rate:Arc<std::sync::atomic::AtomicU32>,
}
impl Drop for Fixture {fn drop(&mut self){self.command_task.abort();}}
impl Fixture {
    async fn new()->Self {
        Self::with_config(|_, _| {}).await
    }
    async fn with_config(configure: impl FnOnce(&mut AirplayParams, &mut Value))->Self {
        Self::with_codec(AudioCodec::Pcm, configure).await
    }
    async fn with_codec(codec: AudioCodec, configure: impl FnOnce(&mut AirplayParams, &mut Value))->Self {
        Self::with_input(codec, configure, Input::default()).await
    }
    async fn carwith() -> Self {
        Self::with_input(AudioCodec::Pcm, |_, _| {}, Input::new(true, false)).await
    }
    async fn with_input(codec: AudioCodec, configure: impl FnOnce(&mut AirplayParams, &mut Value), input: Input)->Self {
        let listener=TcpListener::bind("127.0.0.1:0").await.unwrap();
        let stream=TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();let(peer,_)=listener.accept().await.unwrap();
        // Match the real control socket. Kernel delayed ACKs run on wall time
        // even when Tokio advances the audio clock between consecutive writes.
        stream.set_nodelay(true).unwrap();
        let(r,w)=stream.into_split();let(control,_)=RtspChannel::spawn(r,w,None);
        let modes=Arc::new(Mutex::new(if input.retain_navigation { Modes::box_initial() } else { Modes::initial() }));
        let resource=Arc::new(SpeechResource::new(control.clone(),modes,Arc::new(AtomicBool::new(true))));
        let mut params=AirplayParams {
            corsair_audio:None,
                wifi_mac_address:None,
            car_ip:"127.0.0.1".into(),airplay_port:7000,device_id:"test".into(),device_name:"Test phone".into(),identity_path:"unused".into(),
            receiver_id:None,receiver_model:None,receiver_previously_connected:true,enable_audio:true,audio_codec:"pcm".into(),video_codec:String::new(),bmw_capabilities:true,microphone_probe:None,keep_alive_stats:false,request_receiver_stats:false,
            manual_connection:false,
            call_audio_enabled: true, independent_navigation_audio: true,
            head_unit_profile:"bmw_id85".into(),bmw_box_bootstrap:true,skip_bluetooth_handoff:false,cadillac_bluetooth_handoff:false,m2pro_bluetooth_handoff:false,m2pro_can_learn:false,denso_outback_hint:false,mbux_screen_bootstrap:false,id9_screen_bootstrap:false,nbt_audio_first:false,mbux_media_compat:false,desktop_receiver:false,
            width:1920,height:720,touch_display:None,touch_rect:None,encoder_size:Arc::new(Mutex::new((1920,720))),touch_size:Arc::new(Mutex::new((1920,720))),
            carwith_display:None,carlife_theme:None,carwith_media_rate:None,carwith_stretch:false,system_carlife_source:false,screen_resource_lifecycle:true,pipeline:Arc::new(Mutex::new(crate::pipeline::Pipeline::new())),
        };
        let mut info=Value::dict(vec![("audioFormats",Value::array(vec![
            Value::dict(vec![("type",Value::int(100)),("audioType",Value::str("speechRecognition")),("audioOutputFormats",Value::int(1<<29))]),
            Value::dict(vec![("type",Value::int(101)),("audioType",Value::str("default")),("audioOutputFormats",Value::int(1<<30))]),
            Value::dict(vec![("type",Value::int(100)),("audioType",Value::str("media")),("audioOutputFormats",Value::int(1<<15))]),
        ]))]);
        let media=control.udp_media.subscribe();
        configure(&mut params, &mut info);
        {
            let mut pipeline = params.pipeline.lock();
            if pipeline.main_audio_stream_type.is_none() {
                pipeline.main_audio_stream_type = Some(codec.stream_type());
            }
            if pipeline.main_audio_stream_type == Some(102) && pipeline.main_audio_feedback.is_none() {
                pipeline.main_audio_feedback = Some(crate::audio_diagnostics::FeedbackSource {
                    target: crate::audio_diagnostics::ClockTarget {
                        rtsp: control.trace_id(), stream_id: 42, stream_type: 102,
                        rate: if codec == AudioCodec::Aac441 { 44_100 } else { 48_000 },
                    },
                    high_accuracy: false, position: std::sync::Weak::new(), port_refusal: None,
                });
            }
        }
        let kinds = crate::airplay::independent_audio_kinds(&params, &info);
        let realtime_media_rebuild = crate::airplay::supports_realtime_media_rebuild(&params, &info, params.desktop_receiver);
        let calls = crate::call_audio::formats(&info).next().is_some();
        if calls || super::ringtone::supported(&info) { control.buffered_ownership.publish(true); }
        let factory=Arc::new(Factory { receive: params.microphone_probe.is_some() || calls });
        let pipeline = params.pipeline.clone();
        let box_navigation = input.box_navigation && kinds.contains(&Kind::Navigation);
        let session=Session{kinds,control,factory,params,shared:[9;32],info,resource,media_codec:Mutex::new(Some(codec)),receiver_audio_generation:Arc::default(),realtime_media_rebuild,box_navigation};
        let input=Arc::new(input);let(command_tx,mut command_rx)=mpsc::unbounded_channel();
        let(event_tx,commands)=mpsc::unbounded_channel();let(fallback_tx,fallback)=mpsc::unbounded_channel();
        let installed_rate=Arc::new(std::sync::atomic::AtomicU32::new(0));
        let observed_rate=installed_rate.clone();
        let command_task=tokio::spawn(async move {while let Some(command)=command_rx.recv().await {
            match command {
                MainCommand::InstallCcnc(_) => panic!("ccNC uses its own main command queue"),
                MainCommand::Pause { reply, .. }=>{
                    pipeline.lock().observe_main_sender(None);
                    event_tx.send("pause").unwrap();
                    let _=reply.send(None);
                }
                MainCommand::Install(out)=>{assert!(out.is_some(),"working PCM media must be restored");
                    pipeline.lock().observe_main_sender(out.as_ref());
                    observed_rate.store(out.as_ref().unwrap().sample_rate(),std::sync::atomic::Ordering::Release);
                    event_tx.send("install").unwrap();drop(out);}
                MainCommand::ObserveNavigationTeardown(_) => { event_tx.send("nav diagnostic").unwrap(); }
                MainCommand::RetireRejectedRealtime { target, grant, reply } => {
                    assert!(grant.is_current(&grant.modes.lock()));
                    let mut pipeline = pipeline.lock();
                    assert_eq!(pipeline.main_audio_feedback.as_ref().map(|source| source.target), Some(target));
                    pipeline.observe_main_sender(None);
                    pipeline.rejected_audio_recovery = Some(crate::pipeline::RejectedAudioRecovery {
                        retired: target, cleanup_stream: Some(target.stream_id),
                    });
                    event_tx.send("retire rejected").unwrap();
                    let _ = reply.send(());
                }
                MainCommand::ReplaceRealtime { output, reply, replacement, .. } => {
                    assert_eq!(output.stream_type(), 102);
                    let mut pipeline = pipeline.lock();
                    match replacement {
                        super::RealtimeReplacement::Legacy => {}
                        super::RealtimeReplacement::Pending { pending, .. } => {
                            assert_eq!(pipeline.pending_aac_replacement, Some(pending));
                            pipeline.observe_main_sender(Some(&output));
                            pipeline.pending_aac_replacement = Some(pending.after_switch());
                        }
                        super::RealtimeReplacement::Retired { target, .. } => {
                            assert_eq!(pipeline.rejected_audio_recovery.unwrap().retired, target);
                            pipeline.observe_main_sender(Some(&output));
                        }
                    }
                    event_tx.send("replace").unwrap();
                    let _ = reply.send(());
                }
            }
        }});
        let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
        let mut controller=Controller::spawn(session,input.clone(),command_tx.clone(),fallback_tx,shutdown.clone());
        let (ring, state) = watch::channel(0);
        controller.arm_ringtone(command_tx.clone(), state);
        if calls { controller.arm_calls(command_tx); }
        Self{ring,media,controller,input,peer,data:UdpSocket::bind("127.0.0.1:0").await.unwrap(),sync:UdpSocket::bind("127.0.0.1:0").await.unwrap(),commands,fallback,command_task,buffer:Vec::new(),order:Vec::new(),received:VecDeque::new(),shutdown,installed_rate}
    }
    async fn request(&mut self,expected:&str)->(RtspMessage,Value){
        self.request_with_timeout(expected, Duration::from_secs(3)).await
    }
    async fn request_with_timeout(&mut self, expected: &str, timeout: Duration) -> (RtspMessage, Value) {
        let message=tokio::time::timeout(timeout,async {loop {
            self.received.extend(crate::rtsp::parse_rtsp_messages(&mut self.buffer).unwrap());
            if let Some(m)=self.received.pop_front(){return m;}
            let mut bytes=[0;4096];let n=self.peer.read(&mut bytes).await.unwrap();assert!(n>0);self.buffer.extend_from_slice(&bytes[..n]);
        }}).await.unwrap_or_else(|_| panic!("timed out waiting for {expected}, prior requests: {:?}", self.order));
        let value=if message.body.is_empty() { Value::dict(vec![]) } else { bplist::parse(&message.body).unwrap() };
        let actual=if message.first_line == "RECORD / RTSP/1.0" { "record".into() }
        else if message.first_line == "POST /feedback RTSP/1.0" { "feedback".into() }
        else if message.first_line.starts_with("POST /command ") {value.get("type").and_then(Value::as_str).unwrap().to_string()} else {
            let stream=&value.get("streams").unwrap().as_array().unwrap()[0];
            if message.first_line.starts_with("SETUP "){format!("setup:{}:{}",stream.get("type").unwrap().as_int().unwrap(),stream.get("audioType").unwrap().as_str().unwrap())}
            else {format!("teardown:{}",stream.get("type").unwrap().as_int().unwrap())}
        };
        assert_eq!(actual,expected,"unexpected request {}",message.first_line);self.order.push(actual);(message,value)
    }
    async fn ack(&mut self,message:&RtspMessage,body:Option<Value>){
        let bytes=body.map(|v|bplist::encode(&v)).unwrap_or_default();
        self.peer.write_all(format!("RTSP/1.0 200 OK\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n",message.cseq().unwrap(),bytes.len()).as_bytes()).await.unwrap();self.peer.write_all(&bytes).await.unwrap();
    }
    async fn reject(&mut self,message:&RtspMessage,status:u16){
        self.peer.write_all(format!("RTSP/1.0 {status} Rejected\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n",message.cseq().unwrap()).as_bytes()).await.unwrap();
    }
    async fn setup_reply(&mut self,message:&RtspMessage,value:&Value){
        self.setup_reply_with_type(message,value,true).await;
    }
    async fn setup_reply_with_type(&mut self,message:&RtspMessage,value:&Value,include_type:bool){
        let request=&value.get("streams").unwrap().as_array().unwrap()[0];
        let mut fields=vec![("dataPort",Value::int(self.data.local_addr().unwrap().port() as i64)),("controlPort",Value::int(self.sync.local_addr().unwrap().port() as i64))];
        if include_type { fields.push(("type",request.get("type").unwrap().clone())); }
        for field in ["streamConnectionID","audioFormat","audioType"]{if let Some(value)=request.get(field){fields.push((field,value.clone()));}}
        self.ack(message,Some(Value::dict(vec![("streams",Value::array(vec![Value::dict(fields)]))]))).await;
    }
    fn source(&self,kind:Kind){
        self.input.init(kind,16000,1);
        assert_eq!(self.input.push(kind,16000,1,&4000i16.to_le_bytes().repeat(1600)),super::Route::Independent);
        self.input.stop(kind);
    }
    async fn opus_packet(&self,typ:u8){
        let mut bytes=[0;2048];let n=tokio::time::timeout(Duration::from_secs(2),self.data.recv(&mut bytes)).await.unwrap().unwrap();
        assert!(n>36,"encrypted Opus packet must have payload/tag/counter");assert_eq!(bytes[0],0x80);assert_eq!(bytes[1]&127,typ);
    }
    fn buffered_failure(&self, stream_id: i64) {
        self.input.buffered_failed.send_replace(Some(crate::audio_pacing::StreamId {
            rtsp: self.controller.session.control.trace_id(),
            stream_id,
            setup_accepted_at: std::time::Instant::now(),
        }));
    }
    async fn stopped(&mut self){
        assert!(self.controller.shutdown().await.is_empty());assert!(self.fallback.try_recv().is_err());
    }
}

static CALL_AUDIO_TESTS: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

async fn ccnc_fixture() -> (Fixture, impl Fn(), mpsc::UnboundedReceiver<MainCommand>) {
    let mut f = Fixture::with_config(|p, info| {
        p.head_unit_profile = "hyundai_ccnc".into();
        p.bmw_box_bootstrap = false;
        p.bmw_capabilities = false;
        p.audio_codec = "auto".into();
        let mut formats = info.get("audioFormats").unwrap().as_array().unwrap().clone();
        formats.push(Value::dict(vec![("type",Value::int(102)), ("audioType",Value::str("media")),
            ("audioOutputFormats",Value::int(1<<23))]));
        *info = Value::dict(vec![("audioFormats",Value::array(formats))]);
    }).await;
    let session = f.controller.session.clone();
    *session.media_codec.lock() = None;
    session.params.pipeline.lock().observe_main_sender(None);
    let mut modes = Modes::ccnc_initial(&session.info, true);
    modes.set_receiver_profile("hyundai_ccnc");
    let _ = modes.claim_ccnc_screen();
    *session.resource.modes.lock() = modes;
    session.control.bind_modes(session.resource.modes.clone());
    session.control.buffered_ownership.publish_with_gate(&session.resource.owned, false);
    let resource = crate::audio_resource::AudioResource {
        receiver_audio_generation: session.receiver_audio_generation.clone(),
        control: session.control.clone(), modes: session.resource.modes.clone(),
        owned: session.resource.owned.clone(), serial: session.resource.serial(),
    };
    let state = Arc::new(Mutex::new(crate::engine::BoxMedia::ccnc(session.receiver_audio_generation.clone())));
    let (claims, rx) = mpsc::channel(4);
    let (tx, commands) = mpsc::unbounded_channel();
    let input = f.input.clone();
    // Bind the AAC worker to its test engine, just like the JNI entry point.
    let mut context = crate::callback_context::Context::new(None);
    context.audio_shutdown = Some(f.shutdown.clone());
    crate::callback_context::sync_scope(context, || {
        f.controller.arm_ccnc(resource, state.clone(), rx, input.clone(), tx);
    });
    (f, move || state.lock().signal(Instant::now(), input.flush_playback_generation().unwrap(), &claims), commands)
}

async fn stop_ccnc(f: &mut Fixture, expected: &[i64]) {
    assert_eq!(f.controller.shutdown().await, expected);
    assert!(f.fallback.try_recv().is_err());
    f.shutdown.finish();
    assert!(f.shutdown.wait_done(Duration::from_secs(3)), "AAC worker still owns MediaCodec");
}

#[tokio::test]
async fn ccnc_early_untake_waits_for_actual_music() {
    let (mut f, signal, mut commands) = ccnc_fixture().await;
    receiver_changes_call_resources(&f, vec![Value::dict(vec![
        ("resourceID", Value::int(2)), ("transferType", Value::int(2)),
    ])]);
    assert!(!f.controller.session.resource.modes.lock().audio_owned());
    assert!(commands.try_recv().is_err());
    signal();
    let (claim, _) = f.request("modesChanged").await;
    f.reject(&claim, 403).await;
    stop_ccnc(&mut f, &[]).await;
}

fn ccnc_take_return(f: &Fixture) {
    receiver_changes_call_resources(f, vec![Value::dict(vec![
        ("resourceID", Value::int(2)), ("transferType", Value::int(1)), ("transferPriority", Value::int(500)),
        ("takeConstraint", Value::int(100)), ("borrowConstraint", Value::int(100)),
    ])]);
    receiver_changes_call_resources(f, vec![Value::dict(vec![
        ("resourceID", Value::int(2)), ("transferType", Value::int(2)),
    ])]);
}

#[tokio::test]
async fn ccnc_take_return_during_setup_preserves_first_new_signal() {
    let (mut f, signal, mut commands) = ccnc_fixture().await;
    signal();
    let (claim, _) = f.request("modesChanged").await;
    f.ack(&claim,None).await;
    let (setup, body) = f.request("setup:102:media").await;
    ccnc_take_return(&f);
    signal();
    f.setup_reply(&setup, &body).await;
    let (retire, _) = f.request("teardown:102").await;
    assert!(commands.try_recv().is_err());
    f.ack(&retire,None).await;
    let (fresh, _) = f.request("modesChanged").await;
    f.ack(&fresh,None).await;
    let _ = f.request("setup:102:media").await;
    stop_ccnc(&mut f, &[102]).await;
}

async fn assert_ccnc_rtp(f: &Fixture, out: &mut crate::audio_out::AudioOut) {
    let mut packet = [0u8; 4096];
    for _ in 0..60 {
        out.send_pcm(&[1200;960]).await.unwrap();
        if out.packets_sent() > 0 { break; }
        tokio::time::sleep(Duration::from_millis(10)).await;
    }
    let size = tokio::time::timeout(Duration::from_secs(1), f.data.recv(&mut packet)).await.unwrap().unwrap();
    assert!(size > 12);
    assert_eq!(packet[1] & 0x7f, 102);
}

async fn ccnc_install(commands: &mut mpsc::UnboundedReceiver<MainCommand>) -> super::ccnc::Install {
    let command = tokio::time::timeout(Duration::from_secs(2), commands.recv()).await.unwrap();
    let Some(MainCommand::InstallCcnc(install)) = command else { panic!("missing ccNC installation") };
    install
}

#[tokio::test]
async fn ccnc_queued_install_cannot_cross_pause_or_receiver_round_trip() {
    for pause in [false, true] {
        let (mut f, signal, mut commands) = ccnc_fixture().await;
        signal();
        let (claim, _) = f.request("modesChanged").await;
        f.ack(&claim, None).await;
        let (setup, body) = f.request("setup:102:media").await;
        f.setup_reply(&setup, &body).await;
        let old = ccnc_install(&mut commands).await;
        assert_eq!(f.controller.media_stream_type(), None);
        if pause {
            f.input.observe_phone_playback(false, Instant::now());
            f.input.observe_phone_playback(true, Instant::now());
        } else {
            ccnc_take_return(&f);
        }
        assert!(old.accept(&f.input).is_none());
        let (retire, _) = f.request("teardown:102").await;
        f.ack(&retire, None).await;
        assert_eq!(f.controller.media_stream_type(), None);
        assert!(!f.controller.session.params.pipeline.lock().audio_ready);
        assert!(tokio::time::timeout(Duration::from_millis(60), f.peer.read_u8()).await.is_err());
        stop_ccnc(&mut f, &[]).await;
    }
}

#[tokio::test]
async fn ccnc_queued_restart_reuses_unsent_aac_only_after_fresh_grant() {
    for pause in [false, true] {
        let (mut f, signal, mut commands) = ccnc_fixture().await;
        signal();
        let (claim, _) = f.request("modesChanged").await;
        f.ack(&claim, None).await;
        let (setup, body) = f.request("setup:102:media").await;
        let id = body.get("streams").unwrap().as_array().unwrap()[0].get("streamConnectionID").unwrap().as_int().unwrap();
        f.setup_reply(&setup, &body).await;
        let old = ccnc_install(&mut commands).await;
        if pause {
            f.input.observe_phone_playback(false, Instant::now());
            f.input.observe_phone_playback(true, Instant::now());
        } else {
            ccnc_take_return(&f);
        }
        signal();
        signal();
        assert!(old.accept(&f.input).is_none());
        if !pause {
            let (fresh, _) = f.request("modesChanged").await;
            assert!(commands.try_recv().is_err());
            f.ack(&fresh, None).await;
        }
        let new = ccnc_install(&mut commands).await;
        let mut out = new.accept(&f.input).unwrap();
        assert_eq!(out.pacing_id.unwrap().stream_id, id);
        assert_eq!(out.packets_sent(), 0);
        let generation = f.controller.session.control.audio_unborrow_generation.load(std::sync::atomic::Ordering::Acquire);
        if !pause { assert_ne!(generation, 0); }
        assert_eq!(f.controller.stop.main_transition.lock().await.restored_unborrow_generation, generation);
        f.controller.session.control.audio_unborrow_wake.notify_one();
        signal();
        assert_ccnc_rtp(&f, &mut out).await;
        assert_eq!(f.controller.media_stream_type(), Some(102));
        assert!(commands.try_recv().is_err());
        assert!(f.received.is_empty() && f.buffer.is_empty());
        assert!(tokio::time::timeout(Duration::from_millis(60), f.peer.read_u8()).await.is_err());
        drop(out);
        stop_ccnc(&mut f, &[]).await;
    }
}

#[tokio::test]
async fn ccnc_queued_ack_timeout_reoffers_same_slot_and_rejects_old_command() {
    let (mut f, signal, mut commands) = ccnc_fixture().await;
    signal();
    let (claim, _) = f.request("modesChanged").await;
    f.ack(&claim, None).await;
    let (setup, body) = f.request("setup:102:media").await;
    f.setup_reply(&setup, &body).await;
    let old = ccnc_install(&mut commands).await;
    f.input.observe_phone_playback(false, Instant::now());
    f.input.observe_phone_playback(true, Instant::now());
    signal();
    let replacement = ccnc_install(&mut commands).await;
    assert!(old.accept(&f.input).is_none());
    assert_eq!(f.controller.media_stream_type(), None);
    let mut out = replacement.accept(&f.input).unwrap();
    assert_ccnc_rtp(&f, &mut out).await;
    assert!(tokio::time::timeout(Duration::from_millis(60), f.peer.read_u8()).await.is_err());
    assert!(commands.try_recv().is_err());
    drop(out);
    stop_ccnc(&mut f, &[]).await;
}

#[tokio::test]
async fn ccnc_queued_restart_losing_fresh_grant_retires_once() {
    for paused in [false, true] {
        let (mut f, signal, mut commands) = ccnc_fixture().await;
        signal();
        let (claim, _) = f.request("modesChanged").await;
        f.ack(&claim, None).await;
        let (setup, body) = f.request("setup:102:media").await;
        f.setup_reply(&setup, &body).await;
        let old = ccnc_install(&mut commands).await;
        ccnc_take_return(&f);
        signal();
        assert!(old.accept(&f.input).is_none());
        let (fresh, _) = f.request("modesChanged").await;
        if paused {
            f.input.observe_phone_playback(false, Instant::now());
            f.ack(&fresh, None).await;
        } else {
            f.reject(&fresh, 403).await;
        }
        let (retire, _) = f.request("teardown:102").await;
        f.ack(&retire, None).await;
        assert!(tokio::time::timeout(Duration::from_millis(60), f.peer.read_u8()).await.is_err());
        assert!(commands.try_recv().is_err());
        assert!(!f.controller.session.resource.modes.lock().audio_owned());
        assert_eq!(f.controller.media_stream_type(), None);
        stop_ccnc(&mut f, &[]).await;
    }
}

#[tokio::test]
async fn ccnc_queued_timeout_teardown_fences_next_setup_and_late_pump() {
    let (mut f, signal, mut commands) = ccnc_fixture().await;
    signal();
    let (claim, _) = f.request("modesChanged").await;
    f.ack(&claim, None).await;
    let (setup, body) = f.request("setup:102:media").await;
    f.setup_reply(&setup, &body).await;
    let old = ccnc_install(&mut commands).await;
    let (retire, _) = f.request("teardown:102").await;
    f.input.observe_phone_playback(false, Instant::now());
    f.input.observe_phone_playback(true, Instant::now());
    signal();
    signal();
    assert!(tokio::time::timeout(Duration::from_millis(60), f.peer.read_u8()).await.is_err());
    f.ack(&retire, None).await;
    let (fresh, body) = f.request("setup:102:media").await;
    f.setup_reply(&fresh, &body).await;
    let new = ccnc_install(&mut commands).await;
    let out = new.accept(&f.input).unwrap();
    assert!(old.accept(&f.input).is_none());
    f.ack(&retire, None).await;
    signal();
    assert!(tokio::time::timeout(Duration::from_millis(60), f.peer.read_u8()).await.is_err());
    assert_eq!(f.controller.media_stream_type(), Some(102));
    assert_eq!(f.controller.session.params.pipeline.lock().main_audio_feedback.as_ref().unwrap().target.stream_id,
        out.pacing_id.unwrap().stream_id);
    assert!(commands.try_recv().is_err());
    drop(out);
    stop_ccnc(&mut f, &[]).await;
}

#[tokio::test]
async fn ccnc_waits_for_grant_then_installs_main_high_only_once() {
    let (mut f, signal, mut commands) = ccnc_fixture().await;
    signal();
    let (claim, _) = f.request("modesChanged").await;
    signal();
    assert!(commands.try_recv().is_err());
    f.ack(&claim,None).await;
    let (setup, body) = f.request("setup:102:media").await;
    signal();
    f.setup_reply(&setup, &body).await;
    let install = ccnc_install(&mut commands).await;
    let mut out = install.accept(&f.input).unwrap();
    assert_eq!((out.stream_type(),out.sample_rate()), (102,48000));
    assert_ccnc_rtp(&f, &mut out).await;
    assert_eq!(f.controller.media_stream_type(), Some(102));
    assert!(f.controller.session.params.pipeline.lock().audio_ready);
    ccnc_take_return(&f);
    assert!(f.controller.session.resource.modes.lock().audio_owned());
    f.input.observe_phone_playback(false, Instant::now());
    f.input.observe_phone_playback(true, Instant::now());
    signal();
    assert!(tokio::time::timeout(Duration::from_millis(60), f.peer.read_u8()).await.is_err());
    assert!(commands.try_recv().is_err());
    drop(out);
    stop_ccnc(&mut f, &[]).await;
}

#[tokio::test]
async fn ccnc_shutdown_in_setup_keeps_pending_slot_for_final_teardown() {
    let (mut f, signal, mut commands) = ccnc_fixture().await;
    signal();
    let (claim, _) = f.request("modesChanged").await;
    f.ack(&claim,None).await;
    let _ = f.request("setup:102:media").await;
    stop_ccnc(&mut f, &[102]).await;
    assert!(commands.try_recv().is_err());
    assert_eq!(f.controller.media_stream_type(), None);
}

#[tokio::test]
async fn ccnc_receiver_take_invalidates_setup_even_with_more_pcm() {
    let (mut f, signal, mut commands) = ccnc_fixture().await;
    signal();
    let (claim, _) = f.request("modesChanged").await;
    f.ack(&claim,None).await;
    let (setup, body) = f.request("setup:102:media").await;
    receiver_changes_call_resources(&f, vec![Value::dict(vec![
        ("resourceID",Value::int(2)), ("transferType",Value::int(1)), ("transferPriority",Value::int(500)),
        ("takeConstraint",Value::int(100)), ("borrowConstraint",Value::int(100)),
    ])]);
    f.setup_reply(&setup, &body).await;
    let (retire, _) = f.request("teardown:102").await;
    f.ack(&retire,None).await;
    f.input.playback_boundary(Instant::now());
    signal();
    assert!(tokio::time::timeout(Duration::from_millis(80), f.peer.read_u8()).await.is_err());
    assert!(commands.try_recv().is_err());
    assert_eq!(f.controller.media_stream_type(),None);
    stop_ccnc(&mut f, &[]).await;
}

#[tokio::test]
async fn ccnc_pause_during_claim_cannot_start_media() {
    let (mut f, signal, mut commands) = ccnc_fixture().await;
    signal();
    let (claim, _) = f.request("modesChanged").await;
    f.input.observe_phone_playback(false, Instant::now());
    f.ack(&claim,None).await;
    assert!(tokio::time::timeout(Duration::from_millis(80), f.peer.read_u8()).await.is_err());
    assert!(!f.controller.session.resource.modes.lock().audio_owned());
    assert!(commands.try_recv().is_err());
    stop_ccnc(&mut f, &[]).await;
}

#[tokio::test]
async fn ccnc_paused_during_setup_retires_late_stream_before_fresh_pcm_fallback() {
    let (mut f, signal, mut commands) = ccnc_fixture().await;
    signal();
    let (claim, _) = f.request("modesChanged").await;
    f.ack(&claim,None).await;
    let (setup, body) = f.request("setup:102:media").await;
    f.input.observe_phone_playback(false, Instant::now());
    f.setup_reply(&setup, &body).await;
    let (retire, _) = f.request("teardown:102").await;
    assert!(commands.try_recv().is_err());
    f.ack(&retire,None).await;
    f.input.observe_phone_playback(true, Instant::now());
    signal();
    let (aac, _) = f.request("setup:102:media").await;
    f.reject(&aac, 415).await;
    let (pcm, value) = f.request("setup:100:media").await;
    f.setup_reply(&pcm, &value).await;
    let install = ccnc_install(&mut commands).await;
    let out = install.accept(&f.input).unwrap();
    assert_eq!(out.stream_type(),100);
    drop(out);
    stop_ccnc(&mut f, &[]).await;
}

async fn ringing_fixture(mask: i64, bridge: bool) -> Fixture {
    let mut f = Fixture::with_config(|params, info| {
        params.call_audio_enabled = bridge;
        let mut formats = info.get("audioFormats").unwrap().as_array().unwrap().clone();
        if bridge { formats.push(telephony_formats_row()); }
        formats.push(Value::dict(vec![("type", Value::int(100)), ("audioType", Value::str("alert")),
            ("audioOutputFormats", Value::int(mask))]));
        *info = Value::dict(vec![("audioFormats", Value::array(formats))]);
    }).await;
    f.ring.send(1).unwrap();
    let (pause, _) = f.request("teardown:100").await;
    assert_eq!(f.commands.recv().await, Some("pause"));
    f.ack(&pause, None).await;
    f
}

#[tokio::test]
async fn ringtone_is_output_only_and_restores_media_once_after_scoped_ack() {
    for (mask, frames) in [(1 << 30, 960), (1 << 15, 352), (1 << 11, 352)] {
        let mut f = ringing_fixture(mask, false).await;
        let (request, setup) = f.request("setup:100:alert").await;
        let row = &setup.get("streams").unwrap().as_array().unwrap()[0];
        assert_eq!(row.get("audioFormat").unwrap().as_int(), Some(mask));
        assert!(row.get("dataPort").is_none() && row.get("audioInputFormats").is_none());
        f.setup_reply(&request, &setup).await;
        let mut data = [0u8; 2048];
        let mut first = None;
        for _ in 0..2 {
            let n = tokio::time::timeout(Duration::from_secs(1), f.data.recv(&mut data)).await.unwrap().unwrap();
            assert!(n > 36);
            assert_eq!(data[1] & 127, 100);
            let ts = u32::from_be_bytes(data[4..8].try_into().unwrap());
            if let Some(prev) = first {
                // A real scheduler stall can skip complete packets. Only the first
                // packet after a gap may carry a discontinuity marker.
                let delta = ts.wrapping_sub(prev);
                assert!(delta >= frames && delta % frames == 0);
                assert_eq!(data[1] & 128 != 0, delta > frames);
            }
            first = Some(ts);
        }
        f.ring.send(0).unwrap();
        let (close, cleanup) = f.request("teardown:100").await;
        assert_eq!(cleanup.get("streams").unwrap().as_array().unwrap()[0].get("streamConnectionID").unwrap().as_int(),
            row.get("streamConnectionID").unwrap().as_int());
        assert!(f.commands.try_recv().is_err());
        f.ack(&close, None).await;
        let (restore, body) = f.request("setup:100:media").await;
        f.setup_reply(&restore, &body).await;
        assert_eq!(tokio::time::timeout(Duration::from_secs(1), f.commands.recv()).await.unwrap(), Some("install"));
        f.stopped().await;
    }
}

#[tokio::test]
async fn ringtone_clean_refusal_restores_media_without_tearing_down_an_absent_stream() {
    let mut f = ringing_fixture(1 << 30, false).await;
    let (setup, _) = f.request("setup:100:alert").await;
    f.reject(&setup, 451).await;
    let (restore, body) = f.request("setup:100:media").await;
    f.setup_reply(&restore, &body).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), f.commands.recv()).await.unwrap(), Some("install"));
    f.ring.send(0).unwrap();
    f.stopped().await;
}

#[tokio::test]
async fn ringtone_answer_during_setup_ignores_late_ack_and_hands_slot_to_telephony() {
    let _guard = CALL_AUDIO_TESTS.lock().await;
    let mut f = ringing_fixture(1 << 30, true).await;
    let token = call_audio_token().await;
    let (setup, body) = f.request("setup:100:alert").await;
    f.ring.send(-1).unwrap();
    let (close, _) = f.request("teardown:100").await;
    let (offered, phone) = tokio::net::UnixStream::pair().unwrap();
    assert!(crate::call_audio::offer(token, 1, 24_000, offered.into_std().unwrap()));
    f.setup_reply(&setup, &body).await;
    f.ack(&close, None).await;
    let (call, _) = f.request("setup:100:telephony").await;
    assert!(f.commands.try_recv().is_err());
    assert!(f.data.try_recv(&mut [0u8; 2048]).is_err());
    drop(phone);
    f.reject(&call, 500).await;
    let (close, _) = f.request("teardown:100").await;
    f.ack(&close, None).await;
    let (restore, body) = f.request("setup:100:media").await;
    f.setup_reply(&restore, &body).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), f.commands.recv()).await.unwrap(), Some("install"));
    f.stopped().await;
}

fn telephony_formats_row() -> Value {
    Value::dict(vec![("type", Value::int(100)), ("audioType", Value::str("telephony")),
        ("audioInputFormats", Value::int((1 << 4) | (1 << 6))),
        ("audioOutputFormats", Value::int((1 << 4) | (1 << 6)))])
}

async fn telephony_fixture() -> Fixture {
    telephony_fixture_for("bmw_id85").await
}

async fn telephony_fixture_for(profile: &str) -> Fixture {
    Fixture::with_config(|p, info| {
        p.head_unit_profile = profile.into();
        let mut formats = info.get("audioFormats").unwrap().as_array().unwrap().clone();
        formats.push(telephony_formats_row());
        *info = Value::dict(vec![("audioFormats", Value::array(formats))]);
    }).await
}

#[tokio::test]
async fn id6_phone_state_precedes_setup_once_and_clears_before_music() {
    let _guard = CALL_AUDIO_TESTS.lock().await;
    for interrupt in ["none", "hangup", "borrow", "reject", "borrow_at_setup"] {
        let mut f = telephony_fixture_for("bmw_id6").await;
        let token = call_audio_token().await;
        let (offered, phone) = tokio::net::UnixStream::pair().unwrap();
        let mut phone = Some(phone);
        assert!(crate::call_audio::offer(token, 1, 24_000, offered.into_std().unwrap()));
        let (pause, _) = f.request("teardown:100").await;
        f.ack(&pause, None).await;
        let (start, body) = f.request("modesChanged").await;
        let entity = |body: &Value| body.get("params").unwrap().get("appStates").unwrap()
            .as_array().unwrap()[1].get("entity").and_then(Value::as_int);
        assert_eq!(entity(&body), Some(1));
        let borrow = |f: &Fixture| receiver_changes_call_resources(f, vec![Value::dict(vec![
            ("resourceID", Value::int(2)), ("transferType", Value::int(3)),
            ("transferPriority", Value::int(500)), ("unborrowConstraint", Value::int(1000)),
        ])]);
        match interrupt {
            "hangup" => drop(phone.take()),
            "borrow" => borrow(&f),
            _ => {}
        }
        f.ack(&start, (interrupt == "reject").then(|| Value::dict(vec![("status", Value::int(1))]))).await;
        if matches!(interrupt, "none" | "borrow_at_setup") {
            let (first, _) = f.request("setup:100:telephony").await;
            f.reject(&first, 451).await;
            let (setup, body) = f.request("setup:100:telephony").await;
            if interrupt == "borrow_at_setup" { borrow(&f); }
            f.setup_reply(&setup, &body).await;
            let ready = tokio::time::timeout(Duration::from_secs(1), phone.as_mut().unwrap().read_u8()).await.unwrap();
            if interrupt == "none" { assert_eq!(ready.unwrap(), 1); } else { assert!(ready.is_err()); }
            drop(phone.take());
            let (close, _) = f.request("teardown:100").await;
            f.ack(&close, None).await;
        }
        let (clear, body) = f.request("modesChanged").await;
        assert_eq!(entity(&body), Some(0));
        if interrupt.starts_with("borrow") {
            let audio = &body.get("params").unwrap().get("resources").unwrap().as_array().unwrap()[1];
            assert_eq!(audio.get("entity").and_then(Value::as_int), Some(2));
        }
        f.ack(&clear, None).await;
        if interrupt.starts_with("borrow") {
            assert!(tokio::time::timeout(Duration::from_millis(50), f.peer.read_u8()).await.is_err());
            receiver_changes_call_resources(&f, vec![Value::dict(vec![
                ("resourceID", Value::int(2)), ("transferType", Value::int(4)),
            ])]);
        }
        let (restore, body) = f.request("setup:100:media").await;
        f.setup_reply(&restore, &body).await;
        assert_eq!(f.commands.try_recv().unwrap(), "pause");
        assert_eq!(tokio::time::timeout(Duration::from_secs(1), f.commands.recv()).await.unwrap(), Some("install"));
        f.stopped().await;
    }
}

#[tokio::test]
async fn shutdown_reports_accepted_call_offer_still_in_queue() {
    let _guard = CALL_AUDIO_TESTS.lock().await;
    let info = Value::dict(vec![("audioFormats", Value::array(vec![telephony_formats_row()]))]);
    let mut offers = crate::call_audio::Offers::arm(crate::call_audio::formats(&info).next().unwrap());
    let token = call_audio_token().await;
    let (offered, mut phone) = tokio::net::UnixStream::pair().unwrap();
    assert!(crate::call_audio::offer(token, 1, 24_000, offered.into_std().unwrap()));

    offers.finish_queued_on_shutdown();
    assert_eq!(crate::call_audio::take_result(token, 1), OfferResult::Withdrawn);
    assert_eq!(phone.read_u8().await.unwrap_err().kind(), std::io::ErrorKind::UnexpectedEof);
    let (late, _) = std::os::unix::net::UnixStream::pair().unwrap();
    assert!(!crate::call_audio::offer(token, 2, 24_000, late));
}

async fn call_audio_token() -> i64 {
    tokio::time::timeout(Duration::from_secs(1), async {
        loop {
            if let Some(token) = crate::call_audio::token_for_test() { break token; }
            tokio::task::yield_now().await;
        }
    }).await.unwrap()
}

async fn call_audio_result(token: i64, offer: i64) -> OfferResult {
    tokio::time::timeout(Duration::from_secs(1), async {
        loop {
            let result = crate::call_audio::take_result(token, offer);
            if result != OfferResult::Pending { break result; }
            tokio::task::yield_now().await;
        }
    }).await.expect("native must report how the offer ended")
}

fn receiver_changes_call_resources(fixture: &Fixture, resources: Vec<Value>) {
    let command = Value::dict(vec![("type", Value::str("changeModes")), ("params",
        Value::dict(vec![("resources", Value::array(resources))]))]);
    let session = &fixture.controller.session;
    let mut modes = session.resource.modes.lock();
    let reply = modes.response(&command, &session.receiver_audio_generation).unwrap();
    assert_eq!(bplist::parse(&reply.body).unwrap().get("status").and_then(Value::as_int), Some(0));
    session.control.buffered_ownership.publish_with_gate(&session.resource.owned, modes.audio_can_send());
}

fn receiver_takes_call_resources(fixture: &Fixture, borrow_constraint: i64) {
    let take = |id, borrow| Value::dict(vec![
        ("resourceID", Value::int(id)), ("transferType", Value::int(1)),
        ("transferPriority", Value::int(500)), ("takeConstraint", Value::int(1000)),
        ("borrowConstraint", Value::int(borrow)),
    ]);
    receiver_changes_call_resources(fixture, vec![take(1, 1000), take(2, borrow_constraint)]);
}

fn assert_call_modes(body: &Value, audio_entity: i64, phone_entity: i64) {
    let params = body.get("params").unwrap();
    let resources = params.get("resources").unwrap().as_array().unwrap();
    assert_eq!(resources[0].get("entity").and_then(Value::as_int), Some(2));
    assert_eq!(resources[1].get("entity").and_then(Value::as_int), Some(audio_entity));
    assert_eq!(resources[1].get("permanentEntity").and_then(Value::as_int), Some(2));
    assert_eq!(params.get("appStates").unwrap().as_array().unwrap()[1].get("entity").and_then(Value::as_int), Some(phone_entity));
}

#[tokio::test]
async fn call_borrows_receiver_audio_without_screen_and_later_offers_can_borrow_again() {
    let _guard = CALL_AUDIO_TESTS.lock().await;
    let mut fixture = telephony_fixture().await;
    let token = call_audio_token().await;
    receiver_takes_call_resources(&fixture, 500);
    let (offered, mut phone) = tokio::net::UnixStream::pair().unwrap();
    assert!(crate::call_audio::offer(token, 1, 24_000, offered.into_std().unwrap()));
    let (borrow, body) = fixture.request("modesChanged").await;
    assert_call_modes(&body, 1, 1);
    assert!(fixture.commands.try_recv().is_err(), "media cannot pause before the borrow is acknowledged");
    assert!(!fixture.controller.session.resource.modes.lock().audio_owned());
    fixture.ack(&borrow, None).await;
    let (retire, _) = fixture.request("teardown:100").await;
    assert!(!fixture.controller.session.resource.owned.load(Ordering::Acquire));
    fixture.ack(&retire, None).await;
    let (setup, body) = fixture.request("setup:100:telephony").await;
    assert!(fixture.controller.session.resource.owned.load(Ordering::Acquire));
    fixture.setup_reply(&setup, &body).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), phone.read_u8()).await.unwrap().unwrap(), 1);
    phone.write_all(&[0, 2, 0, 0, 1]).await.unwrap();
    drop(phone);
    let (close, _) = fixture.request("teardown:100").await;
    fixture.ack(&close, None).await;
    let (give_back, body) = fixture.request("modesChanged").await;
    assert_call_modes(&body, 2, 0);
    fixture.ack(&give_back, None).await;
    assert_ne!(call_audio_result(token, 1).await, OfferResult::Pending);

    let (offered, phone) = tokio::net::UnixStream::pair().unwrap();
    assert!(crate::call_audio::offer(token, 2, 24_000, offered.into_std().unwrap()));
    let (borrow, body) = fixture.request("modesChanged").await;
    assert_call_modes(&body, 1, 1);
    drop(phone);
    fixture.ack(&borrow, None).await;
    let (give_back, body) = fixture.request("modesChanged").await;
    assert_call_modes(&body, 2, 0);
    fixture.ack(&give_back, None).await;
    assert_eq!(call_audio_result(token, 2).await, OfferResult::Withdrawn);
    assert_eq!(fixture.commands.try_recv().unwrap(), "pause");
    assert!(fixture.commands.try_recv().is_err());

    let receiver_returns_audio = |fixture: &Fixture| receiver_changes_call_resources(fixture, vec![Value::dict(vec![
        ("resourceID", Value::int(2)), ("transferType", Value::int(2)),
    ])]);
    receiver_returns_audio(&fixture);
    let (interrupted, body) = fixture.request("setup:100:media").await;
    receiver_takes_call_resources(&fixture, 1000);
    fixture.setup_reply(&interrupted, &body).await;
    let (discard, _) = fixture.request("teardown:100").await;
    fixture.ack(&discard, None).await;
    assert!(fixture.commands.try_recv().is_err());

    receiver_returns_audio(&fixture);
    let (restore, body) = fixture.request("setup:100:media").await;
    fixture.setup_reply(&restore, &body).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), fixture.commands.recv()).await.unwrap(), Some("install"));
    fixture.stopped().await;
}

#[tokio::test]
async fn receiver_take_supersedes_a_pending_call_borrow_even_when_its_ack_arrives() {
    let _guard = CALL_AUDIO_TESTS.lock().await;
    let mut fixture = telephony_fixture().await;
    let token = call_audio_token().await;
    receiver_takes_call_resources(&fixture, 100);
    let (offered, phone) = tokio::net::UnixStream::pair().unwrap();
    assert!(crate::call_audio::offer(token, 1, 24_000, offered.into_std().unwrap()));
    let (borrow, body) = fixture.request("modesChanged").await;
    assert_call_modes(&body, 1, 1);

    receiver_takes_call_resources(&fixture, 1000);
    fixture.ack(&borrow, None).await;
    let (reconcile, body) = fixture.request("modesChanged").await;
    assert_call_modes(&body, 2, 0);
    fixture.ack(&reconcile, None).await;
    assert!(tokio::time::timeout(Duration::from_millis(250), fixture.peer.read_u8()).await.is_err());
    assert!(fixture.commands.try_recv().is_err());
    assert!(!fixture.controller.session.resource.modes.lock().audio_owned());

    drop(phone);
    assert_eq!(call_audio_result(token, 1).await, OfferResult::Withdrawn);
    fixture.stopped().await;
}

#[tokio::test]
async fn withdrawn_first_borrow_never_opens_the_media_gate() {
    let _guard = CALL_AUDIO_TESTS.lock().await;
    let mut fixture = telephony_fixture().await;
    let token = call_audio_token().await;
    receiver_takes_call_resources(&fixture, 100);
    let (offered, phone) = tokio::net::UnixStream::pair().unwrap();
    assert!(crate::call_audio::offer(token, 1, 24_000, offered.into_std().unwrap()));
    let (borrow, body) = fixture.request("modesChanged").await;
    assert_call_modes(&body, 1, 1);
    drop(phone);
    fixture.ack(&borrow, None).await;
    let (give_back, body) = fixture.request("modesChanged").await;
    assert_call_modes(&body, 2, 0);
    assert!(fixture.commands.try_recv().is_err(), "media sender was never paused");
    let resource = &fixture.controller.session.resource;
    assert!(!resource.owned.load(Ordering::Acquire));
    assert!(!resource.control.buffered_ownership.subscribe().borrow().owned);
    fixture.ack(&give_back, None).await;
    assert_eq!(call_audio_result(token, 1).await, OfferResult::Withdrawn);
    fixture.stopped().await;
}

#[tokio::test]
async fn call_offer_closed_while_waiting_for_main_audio_reports_withdrawal() {
    let _guard = CALL_AUDIO_TESTS.lock().await;
    let mut fixture = telephony_fixture().await;
    let token = call_audio_token().await;
    fixture.controller.session.control.buffered_ownership.publish(false);
    let (offered, phone) = tokio::net::UnixStream::pair().unwrap();
    assert!(crate::call_audio::offer(token, 1, 24_000, offered.into_std().unwrap()));
    assert!(tokio::time::timeout(Duration::from_millis(30), fixture.peer.read_u8()).await.is_err());
    drop(phone);
    assert_eq!(call_audio_result(token, 1).await, OfferResult::Withdrawn);
    fixture.stopped().await;
}

#[tokio::test]
async fn terminal_telephony_rejection_is_reported_after_media_restore() {
    let _guard = CALL_AUDIO_TESTS.lock().await;
    let mut fixture = telephony_fixture().await;
    let token = call_audio_token().await;
    let (offered, _phone) = tokio::net::UnixStream::pair().unwrap();
    assert!(crate::call_audio::offer(token, 1, 24_000, offered.into_std().unwrap()));
    let (pause, _) = fixture.request("teardown:100").await;
    fixture.ack(&pause, None).await;
    for _ in 0..4 {
        let (setup, _) = fixture.request("setup:100:telephony").await;
        fixture.reject(&setup, 451).await;
    }
    let (restore, body) = fixture.request("setup:100:media").await;
    assert_eq!(crate::call_audio::take_result(token, 1), OfferResult::Pending);
    fixture.setup_reply(&restore, &body).await;
    assert_eq!(call_audio_result(token, 1).await, OfferResult::Rejected);
    fixture.stopped().await;
}

#[tokio::test]
async fn telephony_rejection_with_a_stream_waits_for_cleanup_before_media() {
    let _guard = CALL_AUDIO_TESTS.lock().await;
    let mut f = telephony_fixture().await;
    let token = call_audio_token().await;
    let (offered, _phone) = tokio::net::UnixStream::pair().unwrap();
    assert!(crate::call_audio::offer(token, 1, 24_000, offered.into_std().unwrap()));
    let (pause, _) = f.request("teardown:100").await;
    f.ack(&pause, None).await;
    let (request, offer) = f.request("setup:100:telephony").await;
    let response = bplist::encode(&offer);
    f.peer.write_all(format!("RTSP/1.0 451 Rejected\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n",
        request.cseq().unwrap(), response.len()).as_bytes()).await.unwrap();
    f.peer.write_all(&response).await.unwrap();
    let (close, cleanup) = f.request("teardown:100").await;
    let stream = |root: &Value| root.get("streams").unwrap().as_array().unwrap()[0].get("streamConnectionID").unwrap().as_int().unwrap();
    assert_eq!(stream(&offer), stream(&cleanup));
    assert!(tokio::time::timeout(Duration::from_millis(30), f.peer.read_u8()).await.is_err());
    f.ack(&close, None).await;
    let (restore, body) = f.request("setup:100:media").await;
    f.setup_reply(&restore, &body).await;
    assert_eq!(call_audio_result(token, 1).await, OfferResult::Rejected);
    f.stopped().await;
}

#[tokio::test]
async fn telephony_teardown_checks_role_and_id_before_restoring_music() {
    let _guard = CALL_AUDIO_TESTS.lock().await;
    for (first_role, wrong_id) in [("telephony", false), ("speechRecognition", false), ("telephony", true)] {
        let mut f = telephony_fixture().await;
        let token = call_audio_token().await;
        let (offered, mut phone) = tokio::net::UnixStream::pair().unwrap();
        assert!(crate::call_audio::offer(token, 1, 24_000, offered.into_std().unwrap()));
        let (pause, _) = f.request("teardown:100").await;
        f.ack(&pause, None).await;
        let (setup, body) = f.request("setup:100:telephony").await;
        let stream_id = |root: &Value| root.get("streams").unwrap().as_array().unwrap()[0]
            .get("streamConnectionID").and_then(Value::as_int).unwrap();
        let id = stream_id(&body);
        f.setup_reply(&setup, &body).await;
        let (state, _) = f.request("modesChanged").await;
        f.ack(&state, None).await;
        assert_eq!(tokio::time::timeout(Duration::from_secs(1), phone.read_u8()).await.unwrap().unwrap(), 1);
        drop(phone);

        let reply = |role: &str, stream| Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(100)), ("streamConnectionID", Value::int(stream)),
            ("audioType", Value::str(role)), ("status", Value::int(0)),
        ])]))]);
        let (close, body) = f.request("teardown:100").await;
        assert_eq!(stream_id(&body), id);
        f.ack(&close, Some(reply(first_role, if wrong_id { id ^ 1 } else { id }))).await;
        if first_role != "telephony" || wrong_id {
            let (retry, body) = f.request("teardown:100").await;
            assert_eq!(stream_id(&body), id);
            f.ack(&retry, Some(reply("telephony", id))).await;
        }
        let (state, _) = f.request("modesChanged").await;
        f.ack(&state, None).await;
        let (restore, body) = f.request("setup:100:media").await;
        f.setup_reply(&restore, &body).await;
        f.stopped().await;
    }
}

#[tokio::test]
async fn audio_setup_multistream_call_conflict_without_unique_echo_still_closes_control() {
    let _guard = CALL_AUDIO_TESTS.lock().await;
    for duplicate in [false, true] {
        let mut f = telephony_fixture().await;
        let token = call_audio_token().await;
        let (offered, _phone) = tokio::net::UnixStream::pair().unwrap();
        assert!(crate::call_audio::offer(token, 1, 24_000, offered.into_std().unwrap()));
        let (pause, _) = f.request("teardown:100").await;
        f.ack(&pause, None).await;
        let (setup, body) = f.request("setup:100:telephony").await;
        let id = body.get("streams").unwrap().as_array().unwrap()[0].get("streamConnectionID").unwrap().as_int().unwrap();
        let row = |n| Value::dict(vec![
            ("type", Value::int(100)), ("streamConnectionID", Value::int(n)), ("dataPort", Value::int(1234)),
        ]);
        let mut rows = vec![row(id ^ 2)];
        if duplicate { rows.extend([row(id), row(id)]); }
        f.ack(&setup, Some(Value::dict(vec![("streams", Value::array(rows))]))).await;
        tokio::time::timeout(Duration::from_secs(1), async {
            while !f.controller.session.control.is_closed() { tokio::task::yield_now().await; }
        }).await.expect("conflicting call allocation must close control");
        f.controller.shutdown().await;
    }
}

#[tokio::test]
async fn call_cleanup_ack_and_receiver_call_end_are_required_after_conflicting_start_ack() {
    let _guard = CALL_AUDIO_TESTS.lock().await;
    let mut fixture = telephony_fixture().await;
    let session = fixture.controller.session.clone();
    let token = call_audio_token().await;
    let (offered, _phone) = tokio::net::UnixStream::pair().unwrap();
    assert!(crate::call_audio::offer(token, 1, 24_000, offered.into_std().unwrap()));
    let (pause, _) = fixture.request("teardown:100").await;
    fixture.ack(&pause, None).await;
    let (setup, body) = fixture.request("setup:100:telephony").await;
    fixture.setup_reply(&setup, &body).await;
    let (start, _) = fixture.request("modesChanged").await;
    let receiver_phone = |active| Value::dict(vec![("appStates", Value::array(vec![Value::dict(vec![
        ("appStateID", Value::int(2)), ("state", Value::bool(active)),
    ])]))]);
    assert!(session.resource.modes.lock().change(&receiver_phone(true)));
    fixture.ack(&start, None).await;
    let (close, _) = fixture.request("teardown:100").await;
    fixture.ack(&close, None).await;
    let (correct, body) = fixture.request("modesChanged").await;
    let phone = &body.get("params").unwrap().get("appStates").unwrap().as_array().unwrap()[1];
    assert_eq!(phone.get("entity").and_then(Value::as_int), Some(2));
    assert!(tokio::time::timeout(Duration::from_millis(50), fixture.peer.read_u8()).await.is_err());
    fixture.ack(&correct, None).await;
    assert!(tokio::time::timeout(Duration::from_millis(150), fixture.peer.read_u8()).await.is_err());
    assert!(session.resource.modes.lock().change(&receiver_phone(false)));
    let (interrupted, body) = fixture.request("setup:100:media").await;
    assert!(session.resource.modes.lock().change(&receiver_phone(true)));
    fixture.setup_reply(&interrupted, &body).await;
    let (discard, _) = fixture.request("teardown:100").await;
    fixture.ack(&discard, None).await;
    assert_eq!(fixture.commands.try_recv().unwrap(), "pause");
    assert!(fixture.commands.try_recv().is_err());
    assert!(session.resource.modes.lock().change(&receiver_phone(false)));
    let (restore, body) = fixture.request("setup:100:media").await;
    fixture.setup_reply(&restore, &body).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), fixture.commands.recv()).await.unwrap(), Some("install"));
    fixture.stopped().await;
}

#[tokio::test]
async fn call_setup_rejection_after_early_audio_return_waits_for_phone_clear_business_ack() {
    let _guard = CALL_AUDIO_TESTS.lock().await;
    let mut fixture = telephony_fixture().await;
    let token = call_audio_token().await;
    receiver_takes_call_resources(&fixture, 500);
    let (offered, _phone) = tokio::net::UnixStream::pair().unwrap();
    assert!(crate::call_audio::offer(token, 1, 24_000, offered.into_std().unwrap()));
    let (borrow, body) = fixture.request("modesChanged").await;
    assert_call_modes(&body, 1, 1);
    fixture.ack(&borrow, None).await;
    let (pause, _) = fixture.request("teardown:100").await;
    fixture.ack(&pause, None).await;
    for attempt in 0..4 {
        let (setup, _) = fixture.request("setup:100:telephony").await;
        if attempt == 0 {
            receiver_changes_call_resources(&fixture, vec![Value::dict(vec![
                ("resourceID", Value::int(2)), ("transferType", Value::int(2)),
            ])]);
        }
        fixture.reject(&setup, 451).await;
    }
    for attempt in 0..2 {
        let (clear, body) = fixture.request("modesChanged").await;
        let params = body.get("params").unwrap();
        assert_eq!(params.get("appStates").unwrap().as_array().unwrap()[1].get("entity").and_then(Value::as_int), Some(0));
        assert_eq!(params.get("resources").unwrap().as_array().unwrap()[1].get("permanentEntity").and_then(Value::as_int), Some(1));
        assert!(tokio::time::timeout(Duration::from_millis(50), fixture.peer.read_u8()).await.is_err());
        let business = Value::dict(vec![("status", Value::int(i64::from(attempt == 0)))]);
        fixture.ack(&clear, Some(business)).await;
    }
    let (restore, body) = fixture.request("setup:100:media").await;
    fixture.setup_reply(&restore, &body).await;
    assert_eq!(fixture.commands.try_recv().unwrap(), "pause");
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), fixture.commands.recv()).await.unwrap(), Some("install"));
    fixture.stopped().await;
}

#[tokio::test]
async fn rejected_media_pause_closes_phone_pcm_before_retrying_media_teardown() {
    let _guard = CALL_AUDIO_TESTS.lock().await;
    let mut fixture = telephony_fixture().await;
    let token = call_audio_token().await;
    let (offer, mut phone) = tokio::net::UnixStream::pair().unwrap();
    assert!(crate::call_audio::offer(token, 1, 16_000, offer.into_std().unwrap()));
    let (pause, _) = fixture.request("teardown:100").await;
    fixture.reject(&pause, 500).await;
    let (cleanup, _) = fixture.request("teardown:100").await;
    assert_eq!(tokio::time::timeout(Duration::from_millis(500), phone.read_u8()).await
        .expect("phone PCM must close while the media cleanup request is still pending").unwrap_err().kind(),
        std::io::ErrorKind::UnexpectedEof);
    fixture.ack(&cleanup, None).await;
    let (restore, body) = fixture.request("setup:100:media").await;
    fixture.setup_reply(&restore, &body).await;
    fixture.stopped().await;
}

#[tokio::test]
async fn revoked_phone_endpoint_discards_unread_speaker_pcm() {
    use std::os::fd::AsRawFd;

    let _guard = CALL_AUDIO_TESTS.lock().await;
    let mut fixture = telephony_fixture().await;
    let token = call_audio_token().await;
    let (offered, mut phone) = tokio::net::UnixStream::pair().unwrap();
    assert!(crate::call_audio::offer(token, 1, 24_000, offered.into_std().unwrap()));
    let (pause, _) = fixture.request("teardown:100").await;
    fixture.ack(&pause, None).await;
    let (setup, body) = fixture.request("setup:100:telephony").await;
    fixture.setup_reply(&setup, &body).await;
    let (state, _) = fixture.request("modesChanged").await;
    fixture.ack(&state, None).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), phone.read_u8()).await.unwrap().unwrap(), 1);

    // Enter the real streaming loop: a malformed length prefix would fail
    // before any queued speech reached the hangup guard.
    phone.write_u16(960).await.unwrap();
    phone.write_all(&123i16.to_le_bytes().repeat(480)).await.unwrap();
    phone.write_u8(1).await.unwrap();
    assert_eq!(phone.read_u16().await.unwrap(), crate::call_audio::STARTED_FRAME);
    let mut packet = [0; 2048];
    tokio::time::timeout(Duration::from_secs(1), fixture.data.recv(&mut packet)).await.unwrap().unwrap();
    let pcm = 456i16.to_le_bytes().repeat(24_000 * 400 / 1_000);
    assert_eq!(phone.try_write(&pcm).unwrap(), pcm.len());
    // As in the shell service, shut down both directions while the peer still has unread PCM.
    assert_eq!(unsafe { libc::shutdown(phone.as_raw_fd(), libc::SHUT_RDWR) }, 0);
    assert!(tokio::time::timeout(Duration::from_millis(100), fixture.data.recv(&mut packet)).await.is_err(),
        "the car received PCM from a revoked phone endpoint");

    let (teardown, _) = fixture.request("teardown:100").await;
    fixture.ack(&teardown, None).await;
    let (state, _) = fixture.request("modesChanged").await;
    fixture.ack(&state, None).await;
    let (restore, body) = fixture.request("setup:100:media").await;
    fixture.setup_reply(&restore, &body).await;
    fixture.stopped().await;
}

#[tokio::test]
async fn mgu_call_without_control_port_keeps_handset_output_with_advancing_feedback() {
    mgu_duplex_without_control_port(false, 24_000).await;
}

#[tokio::test]
async fn mgu_call_without_control_port_compat_requires_duplex_and_matching_feedback() {
    mgu_duplex_without_control_port(true, 24_000).await;
}

#[tokio::test]
async fn mgu_call_without_control_port_compat_keeps_24k_feedback_for_a_16k_phone() {
    mgu_duplex_without_control_port(true, 16_000).await;
}

async fn mgu_duplex_without_control_port(compat: bool, phone_rate: u32) {
    let _guard = CALL_AUDIO_TESTS.lock().await;
    let mut fixture = Fixture::with_config(|_, info| {
        let mut formats = info.get("audioFormats").unwrap().as_array().unwrap().clone();
        formats.push(telephony_formats_row());
        *info = Value::dict(vec![("model", Value::str("MGU")), ("audioFormats", Value::array(formats))]);
    }).await;
    let token = call_audio_token().await;
    let (offered, mut phone) = tokio::net::UnixStream::pair().unwrap();
    assert!(crate::call_audio::offer_with_policy(token, 1, phone_rate, offered.into_std().unwrap(), compat));
    let (pause, _) = fixture.request("teardown:100").await;
    fixture.ack(&pause, None).await;
    let (setup, body) = fixture.request("setup:100:telephony").await;
    let row = &body.get("streams").unwrap().as_array().unwrap()[0];
    assert_eq!(row.get("sr").and_then(Value::as_int), Some(24_000));
    assert_eq!(row.get("spf").and_then(Value::as_int), Some(480));
    let mic_port = row.get("dataPort").unwrap().as_int().unwrap() as u16;
    let id = row.get("streamConnectionID").unwrap().as_int().unwrap();
    fixture.ack(&setup, Some(Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
        ("type", Value::int(100)), ("dataPort", Value::int(fixture.data.local_addr().unwrap().port().into())),
        ("streamConnectionID", Value::int(id)),
    ])]))]))).await;
    let (state, _) = fixture.request("modesChanged").await;
    fixture.ack(&state, None).await;
    assert_eq!(phone.read_u8().await.unwrap(), 1);
    let phone_frames = phone_rate as usize / 50;
    let downlink = 123i16.to_le_bytes().repeat(phone_frames);
    phone.write_u16(downlink.len() as u16).await.unwrap();
    phone.write_all(&downlink).await.unwrap();
    phone.write_u8(1).await.unwrap();
    // #532: 16 -> 24 kHz interpolation needs the next block's first sample.
    // The shell keeps recording after READY without waiting for STARTED_FRAME.
    if phone_rate == 16_000 {
        phone.write_all(&downlink).await.unwrap();
    }
    assert_eq!(phone.read_u16().await.unwrap(), crate::call_audio::STARTED_FRAME);
    let (mut phone_out, mut phone_in) = phone.into_split();
    let pump = tokio::spawn(async move {
        let mic = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let key = crate::mic_probe::input_key(&[9;32], id as u64);
        let mut cadence = tokio::time::interval(Duration::from_millis(20));
        for n in 1u64.. {
            cadence.tick().await;
            phone_in.write_all(&downlink).await.unwrap();
            let mut packet = vec![0x80, 100, 0, n as u8];
            packet.extend_from_slice(&(n as u32 * 480).to_be_bytes());
            packet.extend_from_slice(&1u32.to_be_bytes());
            let payload = crate::crypto::chacha_seal(&key, &crate::crypto::nonce64(n),
                &321i16.to_be_bytes().repeat(480), &packet[4..12]);
            packet.extend(payload);
            packet.extend(n.to_le_bytes());
            mic.send_to(&packet, ("127.0.0.1", mic_port)).await.unwrap();
        }
    });
    let mut leases = tokio::spawn(async move {
        let mut count = 0;
        let expected_mic = 321i16.to_le_bytes().repeat(phone_frames);
        let mut pcm = vec![0; expected_mic.len()];
        loop {
            let len = phone_out.read_u16().await.unwrap();
            if len == crate::call_audio::OUTPUT_RECEIPT_FRAME {
                return (count, phone_out.read_u64().await.unwrap(), phone_out);
            }
            assert_eq!(usize::from(len), expected_mic.len());
            phone_out.read_exact(&mut pcm).await.unwrap();
            assert_eq!(pcm, expected_mic);
            count += 1;
        }
    });
    let control = fixture.controller.session.control.clone();
    let pipeline = fixture.controller.session.params.pipeline.clone();
    let feedback = tokio::spawn(async move { crate::airplay::run_feedback(&control, None, &pipeline, false).await });
    // A scheduling gap >350 ms invalidates pre-gap duplex evidence. Keep the
    // receiver answering real feedback polls while a fresh window builds.
    let origin = crate::call_audio::receipt_clock();
    let mut polls = Vec::new();
    let receipt = loop {
        let (request, _) = tokio::select! {
            biased;
            result = &mut leases => break Some(result.unwrap()),
            request = fixture.request("feedback") => request,
        };
        let elapsed = crate::call_audio::receipt_clock() - origin;
        polls.push(elapsed);
        let samples = (elapsed.as_nanos() * 24_000 / 1_000_000_000) as i64;
        fixture.ack(&request, Some(Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(100)), ("streamConnectionID", Value::int(id)), ("sr", Value::int(24_000)),
            ("sampleTime", Value::int(samples)), ("timestampRawNs", Value::int(elapsed.as_nanos() as i64)),
        ])]))]))).await;
        if polls.len() == if compat { 6 } else { 3 } {
            break tokio::time::timeout(Duration::from_millis(500), &mut leases).await.ok().map(Result::unwrap);
        }
    };
    if compat {
        let (mic_packets, deadline, _) = receipt.unwrap_or_else(|| panic!("no mute lease, feedback times: {polls:?}"));
        assert!(polls.len() >= 3, "early mute, feedback times: {polls:?}");
        assert!(mic_packets > 100);
        assert_ne!(deadline & crate::call_audio::COMPAT_RECEIPT, 0);
        let deadline = deadline & !crate::call_audio::COMPAT_RECEIPT;
        let now = crate::timing::monotonic_nanos() / 1_000_000;
        assert!(deadline > now && deadline <= now + 350);
    } else {
        assert!(receipt.is_none(), "default policy must keep handset audio");
        leases.abort();
    }
    pump.abort();
    feedback.abort();
    let (teardown, _) = fixture.request("teardown:100").await;
    fixture.ack(&teardown, None).await;
    let (state, _) = fixture.request("modesChanged").await;
    fixture.ack(&state, None).await;
    let (restore, body) = fixture.request("setup:100:media").await;
    fixture.setup_reply(&restore, &body).await;
    fixture.stopped().await;
}

// #430: loop synthetic phone audio back as receiver microphone RTP. Exercise
// the actual offer, negotiated packet clock and live codecs after probing.
#[cfg(target_os = "android")]
#[tokio::test]
async fn telephony_eld_only_receiver_roundtrips_480_sample_rtp_and_restores_media() {
    let _guard = CALL_AUDIO_TESTS.lock().await;
    crate::call_aac_eld::start_test_binder_pool();
    let mut f = Fixture::with_config(|_, info| {
        let mut rows = info.get("audioFormats").unwrap().as_array().unwrap().clone();
        rows.push(Value::dict(vec![("type", Value::int(100)), ("audioType", Value::str("telephony")),
            ("audioInputFormats", Value::int(0x0c00_0000)), ("audioOutputFormats", Value::int(0x0c00_0000))]));
        *info = Value::dict(vec![("audioFormats", Value::array(rows))]);
    }).await;
    let token = call_audio_token().await;
    let (offered, phone) = tokio::net::UnixStream::pair().unwrap();
    assert!(crate::call_audio::offer(token, 1, 16_000, offered.into_std().unwrap()));
    let previous = loopback_eld_call(&mut f, phone, None).await;
    let (close, _) = f.request("teardown:100").await;
    // Queue the second incoming call before the first TEARDOWN is acknowledged.
    let (offered, phone) = tokio::net::UnixStream::pair().unwrap();
    assert!(crate::call_audio::offer(token, 2, 16_000, offered.into_std().unwrap()));
    restore_call_media(&mut f, close).await;
    f.data = UdpSocket::bind("127.0.0.1:0").await.unwrap();
    loopback_eld_call(&mut f, phone, Some(previous)).await;
    let (close, _) = f.request("teardown:100").await;
    restore_call_media(&mut f, close).await;
    f.stopped().await;
}

#[cfg(target_os = "android")]
async fn loopback_eld_call(f: &mut Fixture, mut phone: tokio::net::UnixStream,
    previous: Option<(u64, Vec<u8>)>) -> (u64, Vec<u8>) {
    let (pause, _) = f.request("teardown:100").await;
    f.ack(&pause, None).await;
    let (setup, body) = f.request("setup:100:telephony").await;
    let row = &body.get("streams").unwrap().as_array().unwrap()[0];
    let field = |key| row.get(key).and_then(Value::as_int).unwrap();
    let id = field("streamConnectionID") as u64;
    let port = field("dataPort") as u16;
    assert_eq!((field("audioFormat"), field("ct"), field("sr"), field("spf")), (1 << 27, 8, 24_000, 480));
    f.setup_reply(&setup, &body).await;
    let (state, _) = f.request("modesChanged").await;
    f.ack(&state, None).await;
    let wait = Duration::from_secs(2);
    assert_eq!(tokio::time::timeout(wait, phone.read_u8()).await.unwrap().unwrap(), 1);
    let tone: Vec<u8> = (0..320).flat_map(|i| {
        let phase = std::f32::consts::TAU * 750.0 * i as f32 / 16_000.0;
        ((phase.sin() * 6000.0) as i16).to_le_bytes()
    }).collect();
    phone.write_u16(tone.len() as u16).await.unwrap();
    phone.write_all(&[0; 640]).await.unwrap();
    phone.write_u8(1).await.unwrap();
    phone.write_all(&[0; 4 * 640]).await.unwrap();
    // Keep the initial silence and feed live audio with RTP progress. Dumping
    // 340 ms at startup would intentionally discard the silence as stale speech.
    phone.write_all(&tone).await.unwrap();
    assert_eq!(tokio::time::timeout(wait, phone.read_u16()).await.unwrap().unwrap(), crate::call_audio::STARTED_FRAME);
    if let Some((old_id, old_mic)) = previous {
        assert_ne!(old_id, id);
        f.data.send_to(&old_mic, ("127.0.0.1", port)).await.unwrap();
    }
    let output_key = crate::airplay::stream_key(&[9; 32], id);
    let input_key = crate::mic_probe::input_key(&[9; 32], id);
    let mut previous: Option<u32> = None;
    let mut last_mic = Vec::new();
    for i in 1..=12u64 {
        if i > 1 { phone.write_all(&tone).await.unwrap(); }
        let mut packet = [0; 2048];
        let len = tokio::time::timeout(wait, f.data.recv(&mut packet)).await.unwrap().unwrap();
        let timestamp = u32::from_be_bytes(packet[4..8].try_into().unwrap());
        if let Some(last) = previous { assert_eq!(timestamp.wrapping_sub(last), 480); }
        previous = Some(timestamp);
        let nonce = u64::from_le_bytes(packet[len-8..len].try_into().unwrap());
        let au = crate::crypto::chacha_open(&output_key, &crate::crypto::nonce64(nonce),
            &packet[12..len-8], &packet[4..12]).unwrap();
        assert!(crate::call_aac_eld::valid_au_size(au.len()));
        let mut mic = packet[..12].to_vec();
        mic[1] = 100;
        let payload = crate::crypto::chacha_seal(&input_key, &crate::crypto::nonce64(i), &au, &mic[4..12]);
        mic.extend(payload);
        mic.extend(i.to_le_bytes());
        f.data.send_to(&mic, ("127.0.0.1", port)).await.unwrap();
        last_mic = mic;
    }
    let mut audible = false;
    for frame in 0..10 {
        let size = tokio::time::timeout(wait, phone.read_u16()).await.unwrap().unwrap();
        assert!((638..=642).contains(&size), "16 kHz phone frame: {size}");
        let mut pcm = vec![0; size as usize];
        tokio::time::timeout(wait, phone.read_exact(&mut pcm)).await.unwrap().unwrap();
        let peak = pcm.chunks_exact(2).map(|p| i16::from_le_bytes([p[0], p[1]]).unsigned_abs()).max().unwrap();
        if frame < 4 { assert!(peak <= 64, "probe or prior call leaked into frame {frame}: peak={peak}"); }
        if frame >= 6 { audible |= peak > 64; }
    }
    assert!(audible);
    (id, last_mic)
}

async fn restore_call_media(f: &mut Fixture, close: RtspMessage) {
    f.ack(&close, None).await;
    let (state, _) = f.request("modesChanged").await;
    f.ack(&state, None).await;
    let (restore, body) = f.request("setup:100:media").await;
    f.setup_reply(&restore, &body).await;
}

#[tokio::test]
async fn telephony_pcm_catchup_keeps_rtp_clock_and_redial_isolated_on_same_port() {
    use std::os::fd::AsRawFd;
    let _guard = CALL_AUDIO_TESTS.lock().await;
    let mut f = telephony_fixture().await;
    let token = call_audio_token().await;
    let (offered, mut phone) = tokio::net::UnixStream::pair().unwrap();
    assert!(crate::call_audio::offer(token, 1, 24_000, offered.into_std().unwrap()));
    let mut previous_id = None;
    for attempt in 1..=2 {
        let (pause, _) = f.request("teardown:100").await;
        f.ack(&pause, None).await;
        let (setup, body) = f.request("setup:100:telephony").await;
        let row = &body.get("streams").unwrap().as_array().unwrap()[0];
        let id = row.get("streamConnectionID").unwrap().as_int().unwrap() as u64;
        assert_ne!(previous_id, Some(id));
        previous_id = Some(id);
        assert_eq!(row.get("spf").unwrap().as_int(), Some(480));
        f.setup_reply(&setup, &body).await;
        let (state, _) = f.request("modesChanged").await;
        f.ack(&state, None).await;
        let wait = Duration::from_secs(2);
        assert_eq!(tokio::time::timeout(wait, phone.read_u8()).await.unwrap().unwrap(), 1);
        let first = attempt * 100i16;
        phone.write_u16(960).await.unwrap();
        phone.write_all(&first.to_le_bytes().repeat(480)).await.unwrap();
        phone.write_u8(1).await.unwrap();
        assert_eq!(tokio::time::timeout(wait, phone.read_u16()).await.unwrap().unwrap(), crate::call_audio::STARTED_FRAME);
        let mut previous = None;
        for index in 0..=3 {
            if index == 1 {
                let mut burst = (-321i16).to_le_bytes().repeat(24_000);
                for n in 1..=3 { burst.extend((first + n).to_le_bytes().repeat(480)); }
                phone.write_all(&burst).await.unwrap();
            }
            let mut packet = [0; 2048];
            let len = tokio::time::timeout(wait, f.data.recv(&mut packet)).await.unwrap().unwrap();
            let seq = u16::from_be_bytes(packet[2..4].try_into().unwrap());
            let ts = u32::from_be_bytes(packet[4..8].try_into().unwrap());
            if let Some((last_seq, last_ts)) = previous {
                assert_eq!(seq.wrapping_sub(last_seq), 1);
                assert_eq!(ts.wrapping_sub(last_ts), 480);
            }
            previous = Some((seq, ts));
            let nonce = u64::from_le_bytes(packet[len - 8..len].try_into().unwrap());
            let pcm = crate::crypto::chacha_open(&crate::airplay::stream_key(&[9; 32], id),
                &crate::crypto::nonce64(nonce), &packet[12..len - 8], &packet[4..12]).unwrap();
            assert_eq!(pcm, (first + index).to_be_bytes().repeat(480));
        }
        // Leave a partial frame pending and queue the next call before cleanup is acknowledged.
        phone.write_all(&[0x7f; 959]).await.unwrap();
        assert_eq!(unsafe { libc::shutdown(phone.as_raw_fd(), libc::SHUT_RDWR) }, 0);
        let (close, _) = f.request("teardown:100").await;
        if attempt == 1 {
            let (offered, next) = tokio::net::UnixStream::pair().unwrap();
            assert!(crate::call_audio::offer(token, 2, 24_000, offered.into_std().unwrap()));
            phone = next;
        }
        restore_call_media(&mut f, close).await;
    }
    f.stopped().await;
}

#[tokio::test]
async fn telephony_bridges_authenticated_pcm_both_ways_and_restores_original_media() {
    let _guard = CALL_AUDIO_TESTS.lock().await;
    let mut fixture = telephony_fixture().await;
    let token = call_audio_token().await;
    let (retired, _) = std::os::unix::net::UnixStream::pair().unwrap();
    assert!(!crate::call_audio::offer(token + 1, 1, 48_000, retired));
    fixture.controller.session.control.buffered_ownership.publish(false);
    let (offered, mut phone) = tokio::net::UnixStream::pair().unwrap();
    assert!(crate::call_audio::offer(token, 1, 48_000, offered.into_std().unwrap()));
    assert!(tokio::time::timeout(Duration::from_millis(30), fixture.peer.read_u8()).await.is_err());
    fixture.controller.session.control.buffered_ownership.publish(true);
    let (pause, _) = fixture.request("teardown:100").await;
    fixture.ack(&pause, None).await;
    let (first, body) = fixture.request("setup:100:telephony").await;
    let row = &body.get("streams").unwrap().as_array().unwrap()[0];
    let offered_port = row.get("dataPort").and_then(Value::as_int);
    assert_eq!(row.get("audioFormat").and_then(Value::as_int), Some(1 << 6));
    assert!(row.get("controlPort").is_some());
    fixture.reject(&first, 451).await;
    let (no_control, body) = fixture.request("setup:100:telephony").await;
    let row = &body.get("streams").unwrap().as_array().unwrap()[0];
    assert_eq!(row.get("audioFormat").and_then(Value::as_int), Some(1 << 6));
    assert_eq!(row.get("dataPort").and_then(Value::as_int), offered_port);
    assert!(row.get("controlPort").is_none());
    assert_eq!(row.get("ct").and_then(Value::as_int), Some(1));
    assert_eq!(row.get("sr").and_then(Value::as_int), Some(24_000));
    assert_eq!(row.get("spf").and_then(Value::as_int), Some(480));
    fixture.reject(&no_control, 451).await;
    let (compact, body) = fixture.request("setup:100:telephony").await;
    let row = &body.get("streams").unwrap().as_array().unwrap()[0];
    assert_eq!(row.get("audioFormat").and_then(Value::as_int), Some(1 << 6));
    assert_eq!(row.get("dataPort").and_then(Value::as_int), offered_port);
    assert!(row.get("streamConnectionID").and_then(Value::as_int).is_some_and(|id| id > 0));
    assert_eq!(row.get("input").and_then(Value::as_bool), Some(true));
    for field in ["controlPort", "ct", "sr", "spf", "supportsRTPPacketRedundancy"] {
        assert!(row.get(field).is_none(), "compact retry sent {field}");
    }
    fixture.reject(&compact, 461).await;
    let (setup, body) = fixture.request("setup:100:telephony").await;
    let row = &body.get("streams").unwrap().as_array().unwrap()[0];
    let id = row.get("streamConnectionID").unwrap().as_int().unwrap();
    let microphone_port = row.get("dataPort").unwrap().as_int().unwrap() as u16;
    assert_eq!(row.get("audioFormat").and_then(Value::as_int), Some(1 << 4));
    assert_eq!(row.get("input").and_then(Value::as_bool), Some(true));
    assert_eq!(row.get("dataPort").and_then(Value::as_int), offered_port);
    assert_eq!(row.get("ct").and_then(Value::as_int), Some(1));
    assert_eq!(row.get("sr").and_then(Value::as_int), Some(16_000));
    assert_eq!(row.get("spf").and_then(Value::as_int), Some(320));
    assert!(row.get("controlPort").is_none());
    // A receiver may list the media allocation before the current type 100 call.
    let media = Value::dict(vec![
        ("type", Value::int(100)), ("streamConnectionID", Value::int(id ^ 2)),
        ("audioType", Value::str("media")), ("dataPort", Value::int(1234)),
    ]);
    let call = Value::dict(vec![
        ("type", Value::int(100)), ("streamConnectionID", Value::int(id)),
        ("audioType", Value::str("telephony")), ("audioFormat", Value::int(1 << 4)),
        ("dataPort", Value::int(i64::from(fixture.data.local_addr().unwrap().port()))),
        ("controlPort", Value::int(i64::from(fixture.sync.local_addr().unwrap().port()))),
    ]);
    fixture.ack(&setup, Some(Value::dict(vec![("streams", Value::array(vec![media, call]))]))).await;
    let (state, body) = fixture.request("modesChanged").await;
    assert_eq!(body.get("params").unwrap().get("appStates").unwrap().as_array().unwrap()[1]
        .get("entity").and_then(Value::as_int), Some(1));
    fixture.ack(&state, None).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), phone.read_u8()).await.unwrap().unwrap(), 1);
    phone.write_u16(1920).await.unwrap();
    phone.write_all(&123i16.to_le_bytes().repeat(960)).await.unwrap();
    let mut packet = [0; 2048];
    assert!(tokio::time::timeout(Duration::from_millis(30), fixture.data.recv(&mut packet)).await.is_err());
    assert!(tokio::time::timeout(Duration::from_millis(30), phone.read_u8()).await.is_err());
    phone.write_u8(1).await.unwrap();
    let len = tokio::time::timeout(Duration::from_secs(1), fixture.data.recv(&mut packet)).await.unwrap().unwrap();
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), phone.read_u16()).await.unwrap().unwrap(),
        crate::call_audio::STARTED_FRAME);
    assert!(tokio::time::timeout(Duration::from_millis(30), phone.read_u8()).await.is_err());
    let nonce = u64::from_le_bytes(packet[len - 8..len].try_into().unwrap());
    let payload = crate::crypto::chacha_open(&crate::airplay::stream_key(&[9; 32], id as u64),
        &crate::crypto::nonce64(nonce), &packet[12..len - 8], &packet[4..12]).unwrap();
    assert_eq!(payload, 123i16.to_be_bytes().repeat(320));
    let mut sync = [0; 20];
    let (sync_len, sync_source) = tokio::time::timeout(Duration::from_millis(250), fixture.sync.recv_from(&mut sync)).await.unwrap().unwrap();
    assert_eq!(sync_len, 20);
    assert_eq!(sync[1], 0xd4);
    assert_eq!(u32::from_be_bytes(sync[16..20].try_into().unwrap()), 320);
    let mut sr = [0; 128];
    let (sr_len, sr_source) = tokio::time::timeout(Duration::from_millis(250), fixture.sync.recv_from(&mut sr)).await.unwrap().unwrap();
    assert_eq!(sr_source, sync_source);
    assert_eq!(sr_len, 60);
    assert_eq!(&sr[..4], &[0x80, 200, 0, 6]);
    let lsr = u32::from_be_bytes(sr[10..14].try_into().unwrap());
    assert_ne!(lsr, 0);

    for _ in 0..6 {
        phone.write_all(&123i16.to_le_bytes().repeat(960)).await.unwrap();
        assert!(tokio::time::timeout(Duration::from_millis(500), fixture.data.recv(&mut packet)).await.unwrap().unwrap() > 36);
        // Pause only for the deliberate idle jump, not while waiting on a real UDP socket.
        tokio::time::pause();
        tokio::time::advance(Duration::from_secs(1)).await;
        tokio::time::resume();
    }

    let input_key = crate::mic_probe::input_key(&[9;32], id as u64);
    let microphone_packet = |sequence: u8, nonce| {
        let mut packet = vec![0x80, 100, 0, sequence, 0, 0, 0, sequence, 0, 0, 0, 1];
        let mut encrypted = crate::crypto::chacha_seal(&input_key, &crate::crypto::nonce64(nonce),
            &(-321i16).to_be_bytes().repeat(320), &packet[4..12]);
        packet.append(&mut encrypted);
        packet.extend_from_slice(&nonce.to_le_bytes());
        packet
    };
    let packet = microphone_packet(100, 1);
    let mut invalid = packet.clone();
    invalid[12] ^= 1;
    fixture.data.send_to(&invalid, ("127.0.0.1", microphone_port)).await.unwrap();
    assert!(tokio::time::timeout(Duration::from_millis(30), phone.read_u8()).await.is_err());
    fixture.data.send_to(&packet, ("127.0.0.1", microphone_port)).await.unwrap();
    let mut pcm = vec![0; 1916];
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), phone.read_u16()).await.unwrap().unwrap(), 1916);
    tokio::time::timeout(Duration::from_secs(1), phone.read_exact(&mut pcm)).await.unwrap().unwrap();
    assert_eq!(pcm, (-321i16).to_le_bytes().repeat(958));

    let mut speaker_packet = [0; 2048];
    // Local writes and authenticated microphone packets alone cannot mute the phone.
    phone.write_all(&123i16.to_le_bytes().repeat(6 * 960)).await.unwrap();
    for _ in 0..6 {
        assert!(tokio::time::timeout(Duration::from_millis(500), fixture.data.recv(&mut speaker_packet)).await.unwrap().unwrap() > 36);
    }
    fixture.data.send_to(&microphone_packet(101, 2), ("127.0.0.1", microphone_port)).await.unwrap();
    let count = tokio::time::timeout(Duration::from_secs(1), phone.read_u16()).await.unwrap().unwrap() as usize;
    assert!(count > 0);
    let mut next_pcm = vec![0; count];
    tokio::time::timeout(Duration::from_secs(1), phone.read_exact(&mut next_pcm)).await.unwrap().unwrap();

    // The control port, RTP source, and received sequence must all match this offer.
    let mut report = [0u8; 32];
    report[..4].copy_from_slice(&[0x81, 201, 0, 7]);
    report[8..12].copy_from_slice(&speaker_packet[8..12]);
    let sent_sequence = u16::from_be_bytes(speaker_packet[2..4].try_into().unwrap());
    report[24..28].copy_from_slice(&lsr.to_be_bytes());
    report[18..20].copy_from_slice(&sent_sequence.wrapping_add(100).to_be_bytes());
    fixture.sync.send_to(&report, sync_source).await.unwrap();
    assert!(tokio::time::timeout(Duration::from_millis(30), phone.read_u8()).await.is_err());
    report[18..20].copy_from_slice(&sent_sequence.to_be_bytes());
    fixture.data.send_to(&report, sync_source).await.unwrap();
    assert!(tokio::time::timeout(Duration::from_millis(30), phone.read_u8()).await.is_err());
    report[24..28].copy_from_slice(&lsr.wrapping_sub(1).to_be_bytes());
    fixture.sync.send_to(&report, sync_source).await.unwrap();
    assert!(tokio::time::timeout(Duration::from_millis(30), phone.read_u8()).await.is_err());
    report[24..28].copy_from_slice(&lsr.to_be_bytes());
    fixture.sync.send_to(&report, sync_source).await.unwrap();
    assert!(tokio::time::timeout(Duration::from_millis(30), phone.read_u8()).await.is_err());
    // A scheduling gap above 400 ms restarts the 1.3 s qualification window.
    // Keep reporting fresh packets until the first receipt, within this SR's lifetime.
    let mut reports = 0;
    let accepted_receipt = tokio::time::timeout(Duration::from_secs(4), async {
        loop {
            if let Ok(first) = tokio::time::timeout(Duration::from_millis(150), phone.read_u8()).await {
                break u16::from_be_bytes([first.unwrap(), phone.read_u8().await.unwrap()]);
            }
            phone.write_all(&123i16.to_le_bytes().repeat(960)).await.unwrap();
            assert!(tokio::time::timeout(Duration::from_millis(500), fixture.data.recv(&mut speaker_packet)).await.unwrap().unwrap() > 36);
            report[18..20].copy_from_slice(&speaker_packet[2..4]);
            fixture.sync.send_to(&report, sync_source).await.unwrap();
            reports += 1;
        }
    }).await.unwrap_or_else(|_| panic!("no PCM receipt after {reports} fresh reports"));
    assert_eq!(accepted_receipt, crate::call_audio::OUTPUT_RECEIPT_FRAME);
    let deadline = tokio::time::timeout(Duration::from_secs(1), phone.read_u64()).await.unwrap().unwrap();
    assert!(deadline > crate::timing::monotonic_nanos() / 1_000_000);
    fixture.sync.send_to(&report, sync_source).await.unwrap();
    assert!(tokio::time::timeout(Duration::from_millis(30), phone.read_u8()).await.is_err());

    for _ in 0..4 {
        phone.write_all(&123i16.to_le_bytes().repeat(960)).await.unwrap();
        assert!(tokio::time::timeout(Duration::from_millis(500), fixture.data.recv(&mut speaker_packet)).await.unwrap().unwrap() > 36);
        tokio::time::pause();
        tokio::time::advance(Duration::from_secs(1)).await;
        tokio::time::resume();
    }
    let restarted_microphone = UdpSocket::bind("127.0.0.1:0").await.unwrap();
    restarted_microphone.send_to(&packet, ("127.0.0.1", microphone_port)).await.unwrap();
    assert!(tokio::time::timeout(Duration::from_millis(30), phone.read_u8()).await.is_err());
    restarted_microphone.send_to(&microphone_packet(1, 3), ("127.0.0.1", microphone_port)).await.unwrap();
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), phone.read_u16()).await.unwrap().unwrap(), 1916);
    tokio::time::timeout(Duration::from_secs(1), phone.read_exact(&mut pcm)).await.unwrap().unwrap();
    assert_eq!(pcm, (-321i16).to_le_bytes().repeat(958));
    fixture.controller.session.control.buffered_ownership.publish(false);
    fixture.controller.session.control.buffered_ownership.publish(true);
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), phone.read_u8()).await.unwrap().unwrap_err().kind(),
        std::io::ErrorKind::UnexpectedEof);

    let (teardown, body) = fixture.request("teardown:100").await;
    assert!(!crate::call_audio::take_retry(token, 1));
    assert_eq!(body.get("streams").unwrap().as_array().unwrap()[0].get("streamConnectionID").and_then(Value::as_int), Some(id));
    let set_receiver_main_audio = |fixture: &Fixture, takes: bool| {
        let session = &fixture.controller.session;
        let mut fields = vec![("resourceID", Value::int(2)), ("transferType", Value::int(if takes { 1 } else { 2 }))];
        if takes {
            fields.extend([("transferPriority", Value::int(500)), ("takeConstraint", Value::int(100)), ("borrowConstraint", Value::int(100))]);
        }
        let command = Value::dict(vec![("type", Value::str("changeModes")), ("params",
            Value::dict(vec![("resources", Value::array(vec![Value::dict(fields)]))]))]);
        let mut modes = session.resource.modes.lock();
        modes.response(&command, &session.receiver_audio_generation).unwrap();
        assert_eq!(modes.audio_owned(), !takes);
        session.control.buffered_ownership.publish_with_gate(&session.resource.owned, modes.audio_owned());
    };
    set_receiver_main_audio(&fixture, true);
    fixture.ack(&teardown, None).await;
    let (idle, body) = fixture.request("modesChanged").await;
    assert_eq!(body.get("params").unwrap().get("appStates").unwrap().as_array().unwrap()[1]
        .get("entity").and_then(Value::as_int), Some(0));
    assert!(*fixture.controller.stop.call_pending.borrow(), "keep priority through phone clear acknowledgement");
    fixture.ack(&idle, None).await;
    assert!(tokio::time::timeout(Duration::from_millis(50), fixture.peer.read_u8()).await.is_err(),
        "a receiver Take must leave control open and defer main media SETUP until the grant returns");
    assert!(!*fixture.controller.stop.call_pending.borrow(), "the ended call must not block a speech borrow");
    assert!(fixture.controller.stop.main_transition.lock().await.call_media_paused);
    // Keep the car's permanent grant. A speech reply can still borrow it temporarily.
    fixture.source(Kind::Speech);
    let (borrow, _) = fixture.request("modesChanged").await;
    fixture.ack(&borrow, None).await;
    let (speech, body) = fixture.request("setup:100:speechRecognition").await;
    fixture.setup_reply(&speech, &body).await;
    fixture.opus_packet(100).await;
    let (end_speech, _) = fixture.request("teardown:100").await;
    fixture.ack(&end_speech, None).await;
    let (unborrow, _) = fixture.request("modesChanged").await;
    fixture.ack(&unborrow, None).await;
    assert!(tokio::time::timeout(Duration::from_millis(50), fixture.peer.read_u8()).await.is_err(),
        "ending borrowed speech must not restore main media before the car returns it");
    set_receiver_main_audio(&fixture, false);
    let (interrupted, _) = fixture.request("setup:100:media").await;
    fixture.controller.session.control.buffered_ownership.publish(false);
    fixture.reject(&interrupted, 403).await;
    assert!(tokio::time::timeout(Duration::from_millis(150), fixture.peer.read_u8()).await.is_err(),
        "a Take while media SETUP is in flight must defer its retry until the grant returns");
    fixture.controller.session.control.buffered_ownership.publish(true);
    let (restore, body) = fixture.request("setup:100:media").await;
    fixture.setup_reply(&restore, &body).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), fixture.commands.recv()).await.unwrap(), Some("pause"));
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), fixture.commands.recv()).await.unwrap(), Some("install"));
    assert!(!crate::call_audio::take_retry(token, 2));
    assert!(crate::call_audio::take_retry(token, 1));
    assert!(!crate::call_audio::take_retry(token, 1));
    fixture.stopped().await;
    assert!(!crate::call_audio::armed(token));
}

#[tokio::test]
async fn shared_main_microphone_requires_an_explicit_start_and_restores_media_after_acknowledged_cleanup() {
    shared_microphone_handoff(SharedSetup::Audio).await;
}

#[tokio::test]
async fn shared_carwith_speech_then_quiet_restores_media_without_record_end() {
    shared_microphone_handoff(SharedSetup::Quiet).await;
}

async fn shared_pcm16_recognition() -> (Fixture, Arc<crate::mic_probe::ProbeControl>) {
    let probe = Arc::new(crate::mic_probe::ProbeControl::for_carwith());
    let f = Fixture::with_config(|p,info|{
        p.microphone_probe = Some(probe.clone());
        let rows = fixture_audio_formats(info);
        rows.retain(|row| row.get("audioType").and_then(Value::as_str) != Some("speechRecognition"));
        rows.push(Value::dict(vec![
            ("type",Value::int(100)), ("audioType",Value::str("speechRecognition")),
            ("audioInputFormats",Value::int(16)), ("audioOutputFormats",Value::int(16))
        ]));
    }).await;
    tokio::time::sleep(Duration::from_millis(35)).await;
    probe.request(true);
    assert_eq!(probe.generation() & 1, 1);
    (f,probe)
}

#[tokio::test]
async fn rapid_restart_engine_exit_after_late_setup_keeps_new_mic_packet() {
    let (mut f, probe) = shared_pcm16_recognition().await;
    let (m,_) = f.request("modesChanged").await;
    f.ack(&m,None).await;
    let (m,_) = f.request("teardown:100").await;
    f.ack(&m,None).await;
    let (old,s) = f.request("setup:100:speechRecognition").await;
    // A replacement engine attaches to the same prepared source before the
    // previous capture gets either its SETUP response or its cleanup ACK.
    let (replacement, _) = probe.arm();
    probe.request(true);
    let current = probe.generation();
    let mic = probe.carwith.as_ref().unwrap();
    mic.push(current, &[421; 512], 16000).unwrap();
    f.setup_reply(&old,&s).await;
    let (m,scope) = f.request("teardown:100").await;
    let id = |value: &Value| value.get("streams").unwrap().as_array().unwrap()[0]
        .get("streamConnectionID").unwrap().as_int().unwrap();
    assert_eq!(id(&scope), id(&s));
    f.ack(&m,None).await;
    let (m,_) = f.request("modesChanged").await;
    f.ack(&m,None).await;
    f.stopped().await;
    assert!(replacement.current());
    assert_eq!(probe.generation(), current);
    assert_eq!(mic.queued_bytes(), 1024);
}

#[tokio::test]
async fn rapid_restart_during_tail_setup_retires_old_speaker_before_new_capture() {
    restart_tail_setup(TailReply::BeforeTeardown).await;
}

#[tokio::test]
async fn rapid_restart_old_setup_200_during_teardown_cannot_ack_the_cleanup() {
    restart_tail_setup(TailReply::DuringTeardown).await;
}

#[tokio::test]
async fn rapid_restart_old_setup_200_after_teardown_cannot_replace_new_capture() {
    restart_tail_setup(TailReply::DuringNextSetup).await;
}

#[derive(Clone, Copy, PartialEq)]
enum TailReply { BeforeTeardown, DuringTeardown, DuringNextSetup }

async fn restart_tail_setup(order: TailReply) {
    let probe = Arc::new(crate::mic_probe::ProbeControl::for_carwith());
    let mut f = Fixture::with_config(|p,info| {
        p.microphone_probe = Some(probe.clone());
        fixture_audio_formats(info).push(Value::dict(vec![
            ("type",Value::int(100)), ("audioType",Value::str("speechRecognition")),
            ("audioInputFormats",Value::int(16)), ("audioOutputFormats",Value::int(16))
        ]));
    }).await;
    tokio::task::yield_now().await;
    probe.request(true);
    assert_eq!(probe.generation() & 1, 1);
    f.source(Kind::Speech);
    probe.request(false);
    let (m,_) = f.request("modesChanged").await;
    f.ack(&m,None).await;
    let (m,_) = f.request("teardown:100").await;
    f.ack(&m,None).await;
    let (old,desc) = f.request("setup:100:speechRecognition").await;
    let stream_id = |body: &Value| body.get("streams").unwrap().as_array().unwrap()[0]
        .get("streamConnectionID").and_then(Value::as_int);
    let old_id = stream_id(&desc).unwrap();
    probe.request(true);
    let current = probe.generation();
    if order == TailReply::BeforeTeardown { f.setup_reply(&old,&desc).await; }
    let (mut retire,scope) = tokio::time::timeout(Duration::from_secs(1), f.request("teardown:100"))
        .await.expect("tail SETUP blocked the next recognition");
    assert_eq!(stream_id(&scope), Some(old_id));
    if order == TailReply::DuringTeardown {
        f.setup_reply(&old,&desc).await;
        let wrong = Value::dict(vec![("type",Value::int(100)), ("streamConnectionID",Value::int(old_id ^ 1))]);
        f.ack(&retire, Some(Value::dict(vec![("streams",Value::array(vec![wrong]))]))).await;
        let (retry, scope) = f.request("teardown:100").await;
        assert_eq!(stream_id(&scope), Some(old_id));
        retire = retry;
    }
    let mut wire = [0; 1500];
    assert!(f.data.try_recv(&mut wire).is_err(), "superseded speaker sent old RTP");
    f.source(Kind::Speech);
    f.ack(&retire,None).await;
    let (m,_) = f.request("modesChanged").await;
    f.ack(&m,None).await;
    let (m,s) = f.request("setup:100:media").await;
    f.setup_reply(&m,&s).await;
    let (m,_) = f.request("modesChanged").await;
    f.ack(&m,None).await;
    let (m,_) = f.request("teardown:100").await;
    f.ack(&m,None).await;
    let (m,s) = f.request("setup:100:speechRecognition").await;
    assert_ne!(stream_id(&s), Some(old_id));
    if order == TailReply::DuringNextSetup {
        f.setup_reply(&old,&desc).await;
        f.ack(&retire,None).await;
    }
    f.setup_reply(&m,&s).await;
    let n = tokio::time::timeout(Duration::from_secs(1), f.data.recv(&mut wire)).await.unwrap().unwrap();
    assert_eq!(n, 12 + 640 + 24);
    assert_eq!(probe.generation(), current);
    probe.request(false);
    let (m,scope) = f.request("teardown:100").await;
    assert_eq!(stream_id(&scope), stream_id(&s));
    f.ack(&m,None).await;
    let (m,_) = f.request("modesChanged").await;
    f.ack(&m,None).await;
    let (m,s) = f.request("setup:100:media").await;
    f.setup_reply(&m,&s).await;
    for expected in ["pause", "install", "pause", "install"] {
        assert_eq!(tokio::time::timeout(Duration::from_secs(1), f.commands.recv()).await.unwrap(), Some(expected));
    }
    f.stopped().await;
}

#[tokio::test]
async fn shared_carwith_early_vr_init_reserves_the_current_capture() {
    let (mut f, probe) = shared_pcm16_recognition().await;
    f.input.init(Kind::Speech, 48000, 2);
    let pcm = 800i16.to_le_bytes().repeat(1920);
    assert_eq!(f.input.push(Kind::Speech,48000,2,&pcm), super::Route::Independent);
    let (m,_) = f.request("modesChanged").await;
    f.ack(&m,None).await;
    let (m,_) = f.request("teardown:100").await;
    f.ack(&m,None).await;
    let (m,s) = f.request("setup:100:speechRecognition").await;
    f.setup_reply(&m,&s).await;
    assert_eq!(f.input.push(Kind::Speech,48000,2,&pcm), super::Route::Independent);
    f.input.stop(Kind::Speech);
    for _ in 0..2 {
        let mut wire = [0; 1500];
        let n = tokio::time::timeout(Duration::from_secs(1), f.data.recv(&mut wire)).await.unwrap().unwrap();
        assert_eq!(n, 12 + 640 + 24);
        assert_eq!(wire[1] & 127, 100);
    }
    assert!(!f.media.borrow().idle());
    probe.request(false);
}
#[tokio::test]
async fn shared_carwith_superseded_before_grant_discards_old_tail() {
    let (mut f,probe)=shared_pcm16_recognition().await;
    let (m,_) = f.request("modesChanged").await;
    f.source(Kind::Speech);
    probe.request(false);
    probe.request(true);
    f.ack(&m,None).await;
    let (_end,_) = f.request("modesChanged").await;
    let tail=f.input.speech_mix_tick().1.map(|t|t.len()).unwrap_or_default();
    assert_eq!(tail, 0, "old grant must not forward its cancelled VR to the mixer");
}

#[tokio::test]
async fn shared_carwith_duplex_uses_one_stream_and_distinct_direction_keys() {
    shared_microphone_handoff(SharedSetup::Duplex).await;
}

#[cfg(target_os = "android")]
#[tokio::test]
async fn shared_carwith_duplex_opus24_keeps_nonce_and_clock_across_replies() {
    shared_microphone_handoff(SharedSetup::OpusDuplex).await;
}

#[tokio::test]
async fn rejected_shared_microphone_transport_restores_media_without_tearing_down_a_missing_stream() {
    for status in [400, 451, 461] {
        shared_microphone_handoff(SharedSetup::Rejected(status)).await;
    }
}

#[tokio::test]
async fn shared_microphone_cleans_up_a_rejection_that_contains_stream_fields() {
    shared_microphone_handoff(SharedSetup::ConflictingRejection).await;
}

#[cfg(target_os = "android")]
#[tokio::test]
async fn independent_microphone_fallback_requires_cleanup_and_the_same_capture() {
    for outcome in [SharedSetup::Fallback, SharedSetup::FallbackCancelled, SharedSetup::FallbackUnconfirmed] {
        shared_microphone_handoff(outcome).await;
    }
}

#[tokio::test]
async fn cancelling_shared_microphone_setup_waits_for_the_transaction_before_teardown() {
    shared_microphone_handoff(SharedSetup::Cancelled).await;
}

#[tokio::test]
async fn diplay_shared_microphone_latches_the_first_authenticated_uplink_port() {
    shared_microphone_handoff(SharedSetup::DiPlay).await;
}

#[tokio::test]
async fn shared_microphone_start_waits_for_an_existing_media_transition() {
    shared_microphone_handoff(SharedSetup::Busy).await;
}

#[tokio::test]
async fn shared_microphone_recovers_after_lost_ack_and_matching_stream_absent() {
    shared_microphone_handoff(SharedSetup::Absent).await;
}

#[tokio::test]
async fn shared_microphone_exhausts_cleanup_when_absence_is_not_scoped() {
    shared_microphone_handoff(SharedSetup::Unknown).await;
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum SharedSetup { Audio, Quiet, Duplex, OpusDuplex, Rejected(u16), ConflictingRejection, Fallback, FallbackCancelled, FallbackUnconfirmed, Cancelled, DiPlay, Busy, Absent, Unknown }

fn shared_input_absent(id: i64) -> Value {
    Value::dict(vec![("status", Value::int(-6727)), ("streams", Value::array(vec![Value::dict(vec![
        ("type", Value::int(100)), ("streamConnectionID", Value::int(id)), ("status", Value::int(-6727)),
    ])]))])
}

async fn shared_microphone_handoff(outcome: SharedSetup) {
    let probe = Arc::new(crate::mic_probe::ProbeControl::for_carwith());
    let format = if outcome == SharedSetup::OpusDuplex { 1 << 29 } else { 16 };
    let media = if outcome == SharedSetup::OpusDuplex { AudioCodec::Aac } else { AudioCodec::Pcm };
    let mut f = Fixture::with_codec(media, |params, info| {
        params.microphone_probe = Some(probe.clone());
        params.pipeline.lock().main_audio_stream_type = Some(media.stream_type());
        let Value::Dict(fields) = info else { panic!("/info dictionary"); };
        if outcome == SharedSetup::DiPlay { fields.push((Value::str("model"), Value::str("DiPlay"))); }
        let (_, Value::Array(formats)) = fields.iter_mut().find(|(key, _)| key.as_str() == Some("audioFormats")).unwrap() else { panic!("audioFormats array"); };
        if outcome == SharedSetup::Duplex {
            // No standalone 24 kHz speech output. The negotiated duplex format is sufficient.
            formats.retain(|row| row.get("audioType").and_then(Value::as_str) != Some("speechRecognition"));
        }
        if outcome == SharedSetup::OpusDuplex {
            formats.push(Value::dict(vec![
                ("type", Value::int(102)), ("audioType", Value::str("media")),
                ("audioOutputFormats", Value::int(1 << 23)),
            ]));
        }
        formats.push(Value::dict(vec![
            ("type", Value::int(100)), ("audioType", Value::str("speechRecognition")),
            ("audioInputFormats", Value::int(format)), ("audioOutputFormats", Value::int(format)),
        ]));
        if matches!(outcome, SharedSetup::Fallback | SharedSetup::FallbackCancelled | SharedSetup::FallbackUnconfirmed) {
            formats.push(Value::dict(vec![("type", Value::int(107)), ("audioType", Value::str("speechRecognition")),
                ("audioInputFormats", Value::int(1 << 29))]));
        }
    }).await;
    let sink = probe.carwith.as_ref().unwrap();
    let mut byte = [0];
    assert!(tokio::time::timeout(Duration::from_millis(30), f.peer.read(&mut byte)).await.is_err());
    let transition = if outcome == SharedSetup::Busy {
        Some(f.controller.stop.main_transition.clone().lock_owned().await)
    } else { None };
    probe.request(true);
    if matches!(outcome, SharedSetup::Fallback | SharedSetup::FallbackCancelled | SharedSetup::FallbackUnconfirmed) {
        let (request, setup) = f.request("setup:107:speechRecognition").await;
        let offered = &setup.get("streams").unwrap().as_array().unwrap()[0];
        assert!(f.commands.try_recv().is_err());
        f.reject(&request, 415).await;
        let (request, cleanup) = f.request("teardown:107").await;
        let retired = &cleanup.get("streams").unwrap().as_array().unwrap()[0];
        assert_eq!(offered.get("streamConnectionID"), retired.get("streamConnectionID"));
        assert!(tokio::time::timeout(Duration::from_millis(30), f.peer.read_u8()).await.is_err());
        if outcome == SharedSetup::FallbackCancelled { probe.request(false); }
        if outcome == SharedSetup::FallbackUnconfirmed { f.reject(&request, 500).await; }
        else { f.ack(&request, None).await; }
        if outcome != SharedSetup::Fallback {
            assert!(tokio::time::timeout(Duration::from_millis(60), f.peer.read_u8()).await.is_err());
            assert!(f.commands.try_recv().is_err());
            f.stopped().await;
            return;
        }
    }
    if transition.is_some() {
        assert!(tokio::time::timeout(Duration::from_millis(50), f.peer.read(&mut byte)).await.is_err());
    }
    drop(transition);
    let (m, modes) = f.request("modesChanged").await;
    let app = &modes.get("params").unwrap().get("appStates").unwrap().as_array().unwrap()[0];
    assert_eq!(app.get("speechMode").and_then(Value::as_int), Some(2));
    f.ack(&m, None).await;
    let (m, _) = f.request(if media == AudioCodec::Aac { "teardown:102" } else { "teardown:100" }).await;
    assert_eq!(f.commands.try_recv().unwrap(), "pause");
    f.ack(&m, None).await;
    let (m, setup) = f.request("setup:100:speechRecognition").await;
    let stream = &setup.get("streams").unwrap().as_array().unwrap()[0];
    assert_eq!(stream.get("input").and_then(Value::as_bool), Some(true));
    assert_eq!(stream.get("audioFormat").and_then(Value::as_int), Some(format));
    let id = stream.get("streamConnectionID").and_then(Value::as_int).unwrap();
    let port = stream.get("dataPort").and_then(Value::as_int).unwrap() as u16;
    if let SharedSetup::Rejected(status) = outcome {
        f.reject(&m, status).await;
    } else if outcome == SharedSetup::Duplex {
        let reply = Value::dict(vec![
            ("type", Value::int(100)), ("streamConnectionID", Value::int(id)),
            ("audioFormat", Value::int(format)), ("audioType", Value::str("speechRecognition")),
            ("dataPort", Value::str(&f.data.local_addr().unwrap().port().to_string())),
            ("controlPort", Value::real(f64::from(f.sync.local_addr().unwrap().port()))),
        ]);
        f.ack(&m, Some(Value::dict(vec![("streams", Value::array(vec![reply]))]))).await;
    } else if outcome == SharedSetup::OpusDuplex {
        // #304 returns just these three fields, without controlPort or format echoes.
        let port = f.data.local_addr().unwrap().port();
        f.ack(&m, Some(Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(100)), ("streamConnectionID", Value::int(id)),
            ("dataPort", Value::int(port.into())),
        ])]))]))).await;
    } else if outcome == SharedSetup::ConflictingRejection {
        let bytes = bplist::encode(&setup);
        f.peer.write_all(format!("RTSP/1.0 451 Rejected\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n",
            m.cseq().unwrap(), bytes.len()).as_bytes()).await.unwrap();
        f.peer.write_all(&bytes).await.unwrap();
    } else {
        if matches!(outcome, SharedSetup::Cancelled | SharedSetup::Busy | SharedSetup::Absent | SharedSetup::Unknown | SharedSetup::Fallback) {
            probe.request(false);
            assert!(tokio::time::timeout(Duration::from_millis(30), f.peer.read(&mut byte)).await.is_err());
        }
        f.setup_reply(&m, &setup).await;
    }

    if outcome == SharedSetup::OpusDuplex {
        assert_eq!(stream.get("spf").and_then(Value::as_int), Some(480));
        let key = crate::airplay::stream_key(&[9;32], id as u64);
        let microphone = crate::mic_probe::input_key(&[9;32], id as u64);
        let mut encoder = crate::opus_encode::OpusEncoder::new_call(24000, 480).unwrap();
        let mut wire = [0u8; 1500];
        let mut previous = None;
        for n in 0..10u64 {
            if n % 5 == 0 { f.source(Kind::Speech); }
            let (len, from) = tokio::time::timeout(Duration::from_secs(1), f.data.recv_from(&mut wire)).await.unwrap().unwrap();
            assert_eq!(from.port(), port);
            assert_eq!(wire[1] & 127, 100);
            if n % 5 == 0 { assert_ne!(wire[1] & 128, 0); }
            assert_eq!(u16::from_be_bytes(wire[2..4].try_into().unwrap()), n as u16);
            let timestamp = u32::from_be_bytes(wire[4..8].try_into().unwrap());
            if let Some(last) = previous {
                assert!(timestamp > last && (timestamp-last) % 480 == 0);
            }
            previous = Some(timestamp);
            assert_eq!(&wire[len-8..len], &n.to_le_bytes());
            let data = crate::crypto::chacha_open(&key, &crate::crypto::nonce64(n), &wire[12..len-8], &wire[4..12]).unwrap();
            assert_eq!(unsafe { audiopus_sys::opus_packet_get_nb_samples(data.as_ptr(), data.len() as i32, 24000) }, 480);
            let opus = encoder.encode_mono_packet(&[1500;480]).unwrap();
            let mut header = [0;12];
            header[0] = 0x80;
            header[1] = 100;
            header[3] = n as u8;
            header[4..8].copy_from_slice(&(n as u32 * 480).to_be_bytes());
            let mic = crate::audio_out::seal_audio_rtp(&microphone, n, &header, &opus);
            f.data.send_to(&mic, from).await.unwrap();
        }
        assert!(f.sync.try_recv(&mut wire).is_err());
        assert!(sink.queued_bytes() > 0);
        assert!(f.input.lanes[0].lock().samples.is_empty());
        probe.request(false);
    }
    if matches!(outcome, SharedSetup::Audio | SharedSetup::Quiet | SharedSetup::DiPlay | SharedSetup::Duplex) {
    let key = crate::mic_probe::input_key(&[9; 32], id as u64);
    let packet = |kind, sequence: u8, key: &[u8;32]| {
        let mut wire = vec![0x80, kind, 0, sequence, 0, 0, 0, 0, 0, 0, 0, 0];
        let sample: i16 = if outcome == SharedSetup::Quiet && sequence > 20 { 40 } else { 1234 };
        let payload = sample.to_be_bytes().repeat(512);
        wire.extend(crate::crypto::chacha_seal(key, &crate::crypto::nonce64(u64::from(sequence)), &payload, &[0;8]));
        wire.extend(u64::from(sequence).to_le_bytes());
        wire
    };
    let address = ("127.0.0.1", port);
    if outcome == SharedSetup::Audio {
        f.sync.send_to(&packet(100, 1, &key), address).await.unwrap(); // Wrong sender port.
    }
    f.data.send_to(&packet(107, 1, &key), address).await.unwrap();
    f.data.send_to(&packet(100, 1, &[0; 32]), address).await.unwrap();
    tokio::time::sleep(Duration::from_millis(30)).await;
    assert_eq!(sink.queued_bytes(), 0);
    let uplink = if outcome == SharedSetup::DiPlay { &f.sync } else { &f.data };
    uplink.send_to(&packet(100, 1, &key), address).await.unwrap();
    tokio::time::timeout(Duration::from_secs(1), async {
        while sink.queued_bytes() == 0 { tokio::time::sleep(Duration::from_millis(2)).await; }
    }).await.unwrap();
    assert_eq!(sink.queued_bytes(), 1024);
    if outcome == SharedSetup::DiPlay {
        f.data.send_to(&packet(100, 2, &key), address).await.unwrap();
        tokio::time::sleep(Duration::from_millis(30)).await;
        assert_eq!(sink.queued_bytes(), 1024, "an established sender cannot migrate to another port");
    }

    if outcome == SharedSetup::Duplex {
        assert!(!f.media.borrow().idle(), "shared speech must suppress idle keepalive");
        let out_key = crate::airplay::stream_key(&[9;32], id as u64);
        f.input.init(Kind::Speech, 48000, 2);
        let data = [1000i16.to_le_bytes(), 3000i16.to_le_bytes()].concat().repeat(1920);
        assert_eq!(f.input.push(Kind::Speech, 48000, 2, &data), super::Route::Independent);
        f.input.stop(Kind::Speech);
        let mut wire = [0; 1500];
        for n in 0..2u64 {
            let (len, from) = tokio::time::timeout(Duration::from_secs(1), f.data.recv_from(&mut wire)).await.unwrap().unwrap();
            assert_eq!(from.port(), port);
            assert_eq!(wire[1] & 127, 100);
            assert_eq!(u16::from_be_bytes(wire[2..4].try_into().unwrap()), n as u16);
            let timestamp = u32::from_be_bytes(wire[4..8].try_into().unwrap());
            assert_eq!(timestamp % 320, 0);
            assert_eq!(timestamp == 0, n == 0);
            assert_eq!(&wire[len-8..len], &n.to_le_bytes());
            let open = |key| crate::crypto::chacha_open(key, &crate::crypto::nonce64(n), &wire[12..len-8], &wire[4..12]);
            assert!(open(&key).is_err());
            assert_eq!(open(&out_key).unwrap(), 2000i16.to_be_bytes().repeat(320));
            if n == 0 { uplink.send_to(&packet(100, 2, &key), address).await.unwrap(); }
        }
        let (_, from) = tokio::time::timeout(Duration::from_secs(1), f.sync.recv_from(&mut wire)).await.unwrap().unwrap();
        assert_eq!(from.port(), port);
        assert_eq!(&wire[..2], &[0x90, 0xd4]);
        assert!(tokio::time::timeout(Duration::from_millis(60), f.data.recv(&mut wire)).await.is_err());
        assert_eq!(sink.queued_bytes(), 2048);
        assert!(f.input.lanes[0].lock().samples.is_empty());
        assert!(f.commands.try_recv().is_err());
        assert!(tokio::time::timeout(Duration::from_millis(30), f.peer.read_u8()).await.is_err());
    }
    if outcome == SharedSetup::Quiet {
        for seq in 2..=65 {
            uplink.send_to(&packet(100, seq, &key), address).await.unwrap();
            tokio::time::sleep(Duration::from_millis(2)).await;
        }
        tokio::time::timeout(Duration::from_secs(1), async {
            while probe.generation() & 1 != 0 { tokio::time::sleep(Duration::from_millis(2)).await; }
        }).await.expect("shared microphone must release the media slot without waiting 20s");
    } else {
        probe.request(false);
    }
    assert_eq!(sink.queued_bytes(), 0);
    if outcome == SharedSetup::Audio {
    f.input.init(Kind::Speech, 48000, 2);
    let mut reply = 4000i16.to_le_bytes().repeat(9_600);
    reply.extend(2000i16.to_le_bytes().repeat(57_600));
    assert_eq!(f.input.push(Kind::Speech, 48000, 2, &reply), super::Route::Independent);
    f.input.stop(Kind::Speech);
    assert_eq!(f.input.lanes[0].lock().samples.front(), Some(&4000), "preserve the start of the queued assistant reply");
    for _ in 0..2 {
        let (m, cleanup) = f.request("teardown:100").await;
        let rows = cleanup.get("streams").unwrap().as_array().unwrap();
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].get("streamConnectionID").and_then(Value::as_int), Some(id));
        assert!(f.commands.try_recv().is_err());
        f.reject(&m, 500).await;
    }
    assert!(tokio::time::timeout(Duration::from_millis(150), f.peer.read(&mut byte)).await.is_err());
    assert!(f.input.independent(Kind::Speech), "assistant reply must wait for the microphone teardown ACK");
    f.input.media_restart();
    }
    }
    if matches!(outcome, SharedSetup::Absent | SharedSetup::Unknown) {
        let _lost_ack = f.request("teardown:100").await;
        let (m, _) = f.request("teardown:100").await;
        if outcome == SharedSetup::Unknown {
            f.reject(&m, 454).await;
            let (r, _) = f.request("teardown:100").await;
            f.ack(&r, Some(shared_input_absent(id + 1))).await;
            tokio::time::timeout(Duration::from_secs(1), async {
                while !f.controller.session.control.is_closed() { tokio::time::sleep(Duration::from_millis(2)).await; }
            }).await.expect("unresolved stream cleanup must end the old control channel");
            assert!(f.commands.try_recv().is_err(), "never reopen the main stream over an unverified slot");
            return;
        }
        f.ack(&m, Some(shared_input_absent(id))).await;
    }
    if !matches!(outcome, SharedSetup::Rejected(_) | SharedSetup::Absent) {
        let (m, cleanup) = f.request("teardown:100").await;
        assert_eq!(cleanup.get("streams").unwrap().as_array().unwrap()[0].get("streamConnectionID").and_then(Value::as_int), Some(id));
        if matches!(outcome, SharedSetup::Duplex | SharedSetup::OpusDuplex | SharedSetup::Cancelled | SharedSetup::Audio) {
            assert!(!f.media.borrow().idle(), "accepted stream stays active until confirmed cleanup");
        }
        f.ack(&m, None).await;
    }
    let (m, _) = f.request("modesChanged").await;
    f.ack(&m, None).await;
    let (m, restored) = f.request(if media == AudioCodec::Aac { "setup:102:media" } else { "setup:100:media" }).await;
    assert!(f.media.borrow().idle(), "shared stream retired before media SETUP is accepted");
    let stream = &restored.get("streams").unwrap().as_array().unwrap()[0];
    assert_ne!(stream.get("streamConnectionID").and_then(Value::as_int), Some(id));
    assert_eq!(stream.get("input").and_then(Value::as_bool), Some(false));
    assert_eq!(stream.get("audioFormat").and_then(Value::as_int), Some(if media == AudioCodec::Aac { 1 << 23 } else { 1 << 15 }));
    f.setup_reply(&m, &restored).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), f.commands.recv()).await.unwrap(), Some("install"));
    if outcome == SharedSetup::Audio {
        let (m, _) = f.request("modesChanged").await;
        f.ack(&m, None).await;
        let (m, _) = f.request("teardown:100").await;
        assert_eq!(f.commands.try_recv().unwrap(), "pause");
        f.ack(&m, None).await;
        let (m, offer) = f.request("setup:100:speechRecognition").await;
        f.setup_reply(&m, &offer).await;
        f.opus_packet(100).await;
        let (m, _) = f.request("teardown:100").await;
        f.ack(&m, None).await;
        let (m, _) = f.request("modesChanged").await;
        f.ack(&m, None).await;
        let (m, offer) = f.request("setup:100:media").await;
        f.setup_reply(&m, &offer).await;
        assert_eq!(tokio::time::timeout(Duration::from_secs(1), f.commands.recv()).await.unwrap(), Some("install"));
    }
    f.stopped().await;
}

#[tokio::test]
async fn declared_pcm24_speech_sends_mono_with_a_24khz_rtp_clock() {
    let mut f = Fixture::with_config(|_, info| {
        let formats = fixture_audio_formats(info);
        formats.retain(|row| row.get("audioType").and_then(Value::as_str) != Some("speechRecognition"));
        formats.push(Value::dict(vec![("type", Value::int(100)), ("audioType", Value::str("speechRecognition")),
            ("audioOutputFormats", Value::int(1 << 6))]));
    }).await;
    f.source(Kind::Speech);
    let (m, _) = f.request("modesChanged").await;
    f.ack(&m, None).await;
    let (m, _) = f.request("teardown:100").await;
    f.ack(&m, None).await;
    let (m, offer) = f.request("setup:100:speechRecognition").await;
    let stream = &offer.get("streams").unwrap().as_array().unwrap()[0];
    assert_eq!(stream.get("audioFormat").and_then(Value::as_int), Some(1 << 6));
    assert_eq!(stream.get("spf").and_then(Value::as_int), Some(480));
    let id = stream.get("streamConnectionID").unwrap().as_int().unwrap() as u64;
    f.setup_reply(&m, &offer).await;
    let mut packet = [0; 1200];
    let mut previous = None;
    for _ in 0..2 {
        let len = tokio::time::timeout(Duration::from_secs(1), f.data.recv(&mut packet)).await.unwrap().unwrap();
        let stamp = u32::from_be_bytes(packet[4..8].try_into().unwrap());
        if let Some(previous) = previous { assert_eq!(stamp.wrapping_sub(previous), 480); }
        previous = Some(stamp);
        assert_eq!(packet[1] & 0x7f, 100);
        assert_eq!(len, 12 + 960 + 16 + 8);
        let pcm = crate::crypto::chacha_open(&crate::airplay::stream_key(&[9; 32], id),
            &crate::crypto::nonce64(u64::from_le_bytes(packet[len-8..len].try_into().unwrap())),
            &packet[12..len-8], &packet[4..12]).unwrap();
        assert_eq!(pcm, 4000i16.to_be_bytes().repeat(480));
    }
    let (m, _) = f.request("teardown:100").await;
    f.ack(&m, None).await;
    let (m, _) = f.request("modesChanged").await;
    f.ack(&m, None).await;
    let (m, media) = f.request("setup:100:media").await;
    f.setup_reply(&m, &media).await;
    assert_eq!(f.commands.recv().await, Some("pause"));
    assert_eq!(f.commands.recv().await, Some("install"));
    f.stopped().await;
}

#[tokio::test]
async fn id9_unborrow_only_switches_after_usable_setup_and_then_records() {
    use std::sync::atomic::Ordering;
    let mut f = Fixture::with_codec(AudioCodec::Aac, |p, _| {
        p.head_unit_profile = "bmw_id9".into();
        p.pipeline.lock().main_audio_stream_type = Some(102);
    }).await;
    let control = f.controller.session.control.clone();
    let trigger = |generation| {
        control.audio_unborrow_generation.store(generation, Ordering::Release);
        control.audio_unborrow_wake.notify_one();
    };
    trigger(1);
    let (setup, _) = f.request("setup:102:media").await;
    f.reject(&setup, 400).await;
    trigger(2);
    let (setup, _) = f.request("setup:102:media").await;
    assert!(f.commands.try_recv().is_err());
    // The 200 allocated a stream but its unusable body must not cause a type-wide TEARDOWN.
    f.ack(&setup, None).await;
    trigger(3);
    let (setup, offer) = f.request("setup:102:media").await;
    assert!(f.commands.try_recv().is_err());
    f.setup_reply(&setup, &offer).await;
    let (record, _) = f.request("record").await;
    assert!(f.commands.try_recv().is_err());
    f.ack(&record, None).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), f.commands.recv()).await.unwrap(), Some("replace"));
    trigger(3);
    let mut bytes = [0; 64];
    assert!(tokio::time::timeout(Duration::from_millis(60), f.peer.read(&mut bytes)).await.is_err());
}

#[tokio::test]
async fn committed_phone_take_recovers_by_actual_stream_and_receiver_policy() {
    for (profile, codec, desktop, rebuild) in [
        ("auto", AudioCodec::Aac, false, true),
        ("bmw_id85", AudioCodec::Aac441, false, true),
        ("bmw_id85", AudioCodec::Aac, false, true),
        ("bmw_id6", AudioCodec::Aac, false, false),
        ("mercedes_mbux", AudioCodec::Aac, false, false),
        ("auto", AudioCodec::Aac, true, false),
        ("auto", AudioCodec::Pcm, false, false),
        ("auto", AudioCodec::BufferedAac, false, false),
    ] {
        let (mut f, _refusal) = if profile == "bmw_id85" && codec == AudioCodec::Aac {
            let (fixture, refusal) = mgu103_recovery_fixture().await;
            (fixture, Some(refusal))
        } else {
            (Fixture::with_codec(codec, |params, _| {
                params.head_unit_profile = profile.into();
                params.desktop_receiver = desktop;
            }).await, None)
        };
        let session = f.controller.session.clone();
        session.control.buffered_ownership.publish(true);
        let take = Value::dict(vec![("type", Value::str("changeModes")), ("params", Value::dict(vec![("resources",
            Value::array(vec![Value::dict(vec![
                ("resourceID", Value::int(2)), ("transferType", Value::int(1)),
                ("transferPriority", Value::int(500)), ("takeConstraint", Value::int(500)),
                ("borrowConstraint", Value::int(100)),
            ])]))]))]);
        assert!(session.resource.modes.lock().response(&take, &session.receiver_audio_generation).unwrap().receiver_audio_take == Some(true));
        session.control.buffered_ownership.publish_with_gate(&session.resource.owned, false);
        let resource = crate::audio_resource::AudioResource {
            receiver_audio_generation: session.receiver_audio_generation.clone(), control: session.control.clone(),
            modes: session.resource.modes.clone(), owned: session.resource.owned.clone(), serial: session.resource.serial(),
        };
        let intent = crate::audio_resource::PlaybackIntent::play(&resource.receiver_audio_generation);
        let input = f.input.clone();
        let claim = tokio::spawn(async move {
            assert!(resource.request(intent).await);
            input.media_granted();
            resource
        });
        let (request, _) = f.request("modesChanged").await;
        assert!(!session.resource.owned.load(Ordering::Acquire));
        assert!(tokio::time::timeout(Duration::from_millis(40), f.peer.read_u8()).await.is_err());
        f.ack(&request, None).await;
        let resource = claim.await.unwrap();
        if rebuild {
            let (setup, offer) = f.request("setup:102:media").await;
            let stream = &offer.get("streams").unwrap().as_array().unwrap()[0];
            assert_ne!(stream.get("streamConnectionID").unwrap().as_int(), Some(42));
            assert_eq!(stream.get("audioFormat").unwrap().as_int(), Some(if codec == AudioCodec::Aac441 {1 << 22} else {1 << 23}));
            f.setup_reply(&setup, &offer).await;
            let (record, _) = f.request("record").await;
            assert!(f.commands.try_recv().is_err());
            f.ack(&record, None).await;
            assert_eq!(tokio::time::timeout(Duration::from_secs(1), f.commands.recv()).await.unwrap(), Some("replace"));
        }
        assert!(!resource.request(intent).await, "ordinary playback cannot claim again");
        f.input.media_granted();
        assert!(tokio::time::timeout(Duration::from_millis(60), f.peer.read_u8()).await.is_err(), "unexpected recovery for {profile} {codec:?}");
        assert!(f.commands.try_recv().is_err());
        f.stopped().await;
    }
}

#[tokio::test]
async fn declared_aac_restarts_inside_the_recorded_session() {
    for (profile, model) in [
        ("bmw_id85", "MGU-55"), ("bmw_id85", "MGU-103-F"),
        ("bmw_id9", "IDC23-G68-BMW-25-07"),
        ("hyundai_ccnc", "NE1KNAS"),
    ] {
        for action in [RestartAction::Accept, RestartAction::Retake] {
            check_local_aac_restart(profile, model, action).await;
        }
    }
}

#[derive(Clone, Copy)]
enum RestartAction { Accept, Retake, Pause, PauseThenReject, ReturnAtTeardown, ResumeAtTeardown }

#[tokio::test]
async fn ccnc_teardown_ack_cannot_authorize_another_return_or_duplicate_a_resumed_setup() {
    for action in [RestartAction::ReturnAtTeardown, RestartAction::ResumeAtTeardown] {
        check_local_aac_restart("hyundai_ccnc", "NE1KNAS", action).await;
    }
}

#[tokio::test]
async fn ccnc_pause_during_rebuild_fences_install_and_capability_retry() {
    for action in [RestartAction::Pause, RestartAction::PauseThenReject] {
        check_local_aac_restart("hyundai_ccnc", "NE1KNAS", action).await;
    }
}

async fn check_local_aac_restart(profile: &str, model: &str, action: RestartAction) {
    let mut f = Fixture::with_codec(AudioCodec::Aac, |p, info| {
        p.head_unit_profile = profile.into();
        if profile == "hyundai_ccnc" {
            p.bmw_box_bootstrap = false;
            p.bmw_capabilities = false;
        }
        let Value::Dict(fields) = info else { unreachable!() };
        fields.push((Value::str("model"), Value::str(model)));
        if profile.starts_with("bmw_") { fields.push((Value::str("manufacturer"), Value::str("BMW Group"))); }
        let formats = fields.iter_mut().find(|(k, _)| k.as_str() == Some("audioFormats")).unwrap();
        formats.1 = Value::array(vec![Value::dict(vec![
            ("type", Value::int(102)), ("audioType", Value::str("media")),
            ("audioOutputFormats", Value::int(1 << 23)),
        ])]);
    }).await;
    let session = f.controller.session.clone();
    session.control.set_session_uri(crate::rtsp_uri::SessionUri::new("127.0.0.1", 42).unwrap()).unwrap();
    {
        let mut pipeline = session.params.pipeline.lock();
        pipeline.record_accepted = true;
        pipeline.control_trace_id = Some(session.control.trace_id());
        if model == "MGU-103-F" || profile == "hyundai_ccnc" {
            pipeline.main_audio_feedback.as_mut().unwrap().port_refusal = Some(tokio::sync::watch::channel(None).1);
        }
    }
    {
        let modes = session.resource.modes.lock();
        session.control.note_main_audio_return(modes.media_rebuild_epoch().unwrap());
    }
    f.input.media_granted();
    let (teardown, body) = f.request("teardown:102").await;
    assert_eq!(teardown.first_line, "TEARDOWN rtsp://127.0.0.1/42 RTSP/1.0");
    assert_type102_teardown(&body);
    assert_eq!(f.commands.try_recv().unwrap(), "retire rejected");
    assert!(tokio::time::timeout(Duration::from_millis(40), f.peer.read_u8()).await.is_err());
    if matches!(action, RestartAction::ReturnAtTeardown) {
        receiver_changes_call_resources(&f, vec![Value::dict(vec![
            ("resourceID", Value::int(2)), ("transferType", Value::int(3)),
            ("transferPriority", Value::int(500)), ("unborrowConstraint", Value::int(1000)),
        ])]);
    }
    let pause_at = Instant::now();
    if matches!(action, RestartAction::ResumeAtTeardown) { f.input.media_stopped_at(pause_at); }
    f.ack(&teardown, None).await;
    if matches!(action, RestartAction::ReturnAtTeardown) {
        receiver_changes_call_resources(&f, vec![Value::dict(vec![
            ("resourceID", Value::int(2)), ("transferType", Value::int(4)),
        ])]);
        let epoch = session.resource.modes.lock().media_rebuild_epoch().unwrap();
        f.input.media_granted();
        assert!(tokio::time::timeout(Duration::from_millis(100), f.peer.read_u8()).await.is_err(),
            "local playback cannot substitute for confirmation of the new return");
        session.control.confirm_receiver_audio_return(&session.resource.modes, epoch);
    } else if matches!(action, RestartAction::ResumeAtTeardown) {
        session.control.audio_unborrow_wake.notify_one();
        tokio::task::yield_now().await;
        f.input.observe_phone_playback(true, pause_at + Duration::from_millis(1));
        f.input.media_granted();
    }
    let (setup, offer) = f.request("setup:102:media").await;
    assert_eq!(setup.first_line, "SETUP rtsp://127.0.0.1/42 RTSP/1.0");
    let id = offer.get("streams").unwrap().as_array().unwrap()[0].get("streamConnectionID").unwrap().as_int();
    assert_ne!(id, Some(42));
    assert!(f.commands.try_recv().is_err());
    if matches!(action, RestartAction::Retake) {
        let take = Value::dict(vec![("resources", Value::array(vec![Value::dict(vec![
            ("resourceID", Value::int(2)), ("transferType", Value::int(1)), ("transferPriority", Value::int(500)),
            ("takeConstraint", Value::int(500)), ("borrowConstraint", Value::int(100)),
        ])]))]);
        assert!(session.resource.modes.lock().change(&take));
    }
    if matches!(action, RestartAction::Pause | RestartAction::PauseThenReject) {
        f.input.media_stopped();
    }
    if matches!(action, RestartAction::PauseThenReject) {
        f.reject(&setup, 400).await;
    } else {
        f.setup_reply(&setup, &offer).await;
    }
    if matches!(action, RestartAction::Retake | RestartAction::Pause) {
        let (cleanup, body) = f.request("teardown:102").await;
        assert_eq!(body, scoped_aac_teardown(id.unwrap()));
        f.ack(&cleanup, None).await;
    } else if matches!(action, RestartAction::Accept | RestartAction::ReturnAtTeardown | RestartAction::ResumeAtTeardown) {
        assert_eq!(tokio::time::timeout(Duration::from_secs(1), f.commands.recv()).await.unwrap(), Some("replace"));
        if matches!(action, RestartAction::ReturnAtTeardown | RestartAction::ResumeAtTeardown) {
            // A real duplicate wake without advancing the already handled generation.
            session.control.audio_unborrow_wake.notify_one();
            tokio::task::yield_now().await;
        }
    }
    assert!(session.params.pipeline.lock().record_accepted);
    f.input.media_granted();
    assert!(tokio::time::timeout(Duration::from_millis(100), f.peer.read_u8()).await.is_err());
    assert!(f.commands.try_recv().is_err());
    f.stopped().await;
}

#[tokio::test]
async fn call_media_restore_consumes_the_same_unborrow_as_realtime_rebuild() {
    use std::sync::atomic::Ordering;
    let mut f = id9_aac_fixture().await;
    let control = f.controller.session.control.clone();
    control.buffered_ownership.publish(false);
    let session = f.controller.session.clone();
    let stop = f.controller.stop.clone();
    let (commands, mut installed) = mpsc::unbounded_channel();
    let restore = tokio::spawn(async move {
        let mut ownership = session.control.buffered_ownership.subscribe();
        let transition = stop.main_transition.lock().await;
        session.restore_media_after_call(&commands, &mut ownership, &stop, transition).await
    });

    control.audio_unborrow_generation.store(1, Ordering::Release);
    control.buffered_ownership.publish(true);
    let (setup, offer) = f.request("setup:102:media").await;
    control.audio_unborrow_wake.notify_one();
    f.setup_reply(&setup, &offer).await;
    assert!(matches!(installed.recv().await, Some(MainCommand::Install(Some(_)))));
    assert!(restore.await.unwrap());
    assert!(tokio::time::timeout(Duration::from_millis(100), f.peer.read_u8()).await.is_err(),
        "the return used to restore media cannot also start a realtime rebuild");

    control.audio_unborrow_generation.store(2, Ordering::Release);
    control.audio_unborrow_wake.notify_one();
    let (setup, _) = f.request("setup:102:media").await;
    f.reject(&setup, 400).await;
    f.stopped().await;
}

#[tokio::test]
async fn id9_rejected_or_timed_out_record_keeps_old_sender_and_ignores_late_200() {
    let mut f = id9_aac_fixture().await;
    let rejected = pending_id9_record(&mut f, 1).await;
    f.reject(&rejected, 455).await;
    let expired = pending_id9_record(&mut f, 2).await;
    // The peer uses real TCP sockets. Let the actual RECORD deadline expire.
    tokio::time::sleep(Duration::from_secs(6)).await;
    let fresh = pending_id9_record(&mut f, 3).await;
    f.ack(&expired, None).await;
    assert!(tokio::time::timeout(Duration::from_millis(50), f.commands.recv()).await.is_err());
    f.ack(&fresh, None).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), f.commands.recv()).await.unwrap(), Some("replace"));
}

async fn id9_aac_fixture() -> Fixture {
    Fixture::with_codec(AudioCodec::Aac, |p, info| {
        p.head_unit_profile = "bmw_id9".into();
        p.pipeline.lock().main_audio_stream_type = Some(102);
        let Value::Dict(fields) = info else { panic!("fixture /info must be a dictionary"); };
        fields.push((Value::str("audioLatencies"), Value::array(vec![Value::dict(vec![
            ("type", Value::int(102)), ("audioType", Value::str("media")),
            ("outputLatencyMicros", Value::int(325_000)),
        ])])));
    }).await
}

async fn pending_id9_record(f: &mut Fixture, generation: u64) -> RtspMessage {
    use std::sync::atomic::Ordering;
    f.controller.session.control.audio_unborrow_generation.store(generation, Ordering::Release);
    f.controller.session.control.audio_unborrow_wake.notify_one();
    let (setup, offer) = f.request("setup:102:media").await;
    let stream = &offer.get("streams").unwrap().as_array().unwrap()[0];
    assert_eq!(stream.get("audioLatencyMs").and_then(Value::as_int), Some(325));
    f.setup_reply(&setup, &offer).await;
    let (record, _) = f.request("record").await;
    assert!(f.commands.try_recv().is_err());
    record
}

#[tokio::test]
async fn media_setup_with_only_type_and_data_port_installs_the_offered_format() {
    for codec in [AudioCodec::Pcm, AudioCodec::Pcm441, AudioCodec::Aac, AudioCodec::Aac441] {
        let mut f = Fixture::with_codec(codec, generic_receiver).await;
        let session = f.controller.session.clone();
        let task = tokio::spawn(async move {
            crate::airplay::negotiate_audio(&session.control, &session.factory, Some(&session.shared),
                &session.params, false, &session.info, codec).await.map(|out| (out.stream_type(), out.sample_rate()))
        });
        let kind = codec.stream_type();
        let (request, _) = f.request(&format!("setup:{kind}:media")).await;
        let row = Value::dict(vec![("type", Value::int(kind)),
            ("dataPort", Value::int(f.data.local_addr().unwrap().port().into()))]);
        f.ack(&request, Some(Value::dict(vec![("streams", Value::array(vec![row]))]))).await;
        let rate = if matches!(codec, AudioCodec::Pcm441 | AudioCodec::Aac441) { 44100 } else { 48000 };
        assert_eq!(task.await.unwrap(), Some((kind, rate)));
        f.stopped().await;
    }
}

#[tokio::test]
async fn initial_aac_conflicting_setup_id_never_installs_the_sender() {
    let mut f = Fixture::with_codec(AudioCodec::Aac, generic_receiver).await;
    let session = f.controller.session.clone();
    let task = tokio::spawn(async move {
        crate::airplay::negotiate_audio(&session.control, &session.factory, Some(&session.shared),
            &session.params, false, &session.info, AudioCodec::Aac).await.is_some()
    });
    let (request, offer) = f.request("setup:102:media").await;
    let id = offer.get("streams").unwrap().as_array().unwrap()[0].get("streamConnectionID").unwrap().as_int().unwrap();
    let row = Value::dict(vec![("type", Value::int(102)), ("streamConnectionID", Value::int(id ^ 1)),
        ("dataPort", Value::int(f.data.local_addr().unwrap().port().into()))]);
    f.ack(&request, Some(Value::dict(vec![("streams", Value::array(vec![row]))]))).await;
    let (cleanup, _) = f.request("teardown:102").await;
    f.ack(&cleanup, None).await;
    assert!(!task.await.unwrap());
    f.stopped().await;
}

#[tokio::test]
async fn uncertain_pcm_setup_cannot_be_cleaned_by_only_the_previous_stream_id() {
    let mut f = Fixture::with_codec(AudioCodec::Pcm, |_, _| {}).await;
    let session = f.controller.session.clone();
    let old = Value::dict(vec![("streamConnectionID", Value::int(42))]);
    session.control.media_allocations.lock().observe(100, 42, Some(&old), None);
    let task = tokio::spawn(async move {
        let result = crate::airplay::negotiate_realtime_audio(&session.control, &session.factory,
            Some(&session.shared), &session.params, false, &session.info, AudioCodec::Pcm, None).await;
        assert!(matches!(result, Err(crate::airplay::RealtimeSetupError::PossiblyAllocated(_))));
        session.params.pipeline.lock().observe_main_sender(None);
        crate::airplay::retire_realtime_pcm(&session.control).await.unwrap();
    });
    let (setup, _) = f.request("setup:100:media").await;
    f.reject(&setup, 503).await;
    let (cleanup, body) = f.request("teardown:100").await;
    assert_eq!(body, Value::dict(vec![("streams", Value::array(vec![
        Value::dict(vec![("type", Value::int(100))]),
    ]))]));
    f.ack(&cleanup, None).await;
    task.await.unwrap();
    f.stopped().await;
}

#[tokio::test]
async fn realtime_aac_port_refusal_tracking_follows_receiver_policy_without_model_matching() {
    for (profile, codec, desktop, track) in [
        ("auto", AudioCodec::Aac, false, true),
        ("bmw_id85", AudioCodec::Aac, false, true),
        ("bmw_id9", AudioCodec::Aac441, false, true),
        ("bmw_id6", AudioCodec::Aac, false, false),
        ("mercedes_mbux", AudioCodec::Aac, false, false),
        ("auto", AudioCodec::Aac, true, false),
        ("auto", AudioCodec::Pcm, false, false),
    ] {
        let mut f = Fixture::with_codec(codec, |p, info| {
            p.head_unit_profile = profile.into();
            p.desktop_receiver = desktop;
            let Value::Dict(fields) = info else { unreachable!() };
            fields.push((Value::str("model"), Value::str("Generic head unit")));
        }).await;
        let session = f.controller.session.clone();
        let setup = tokio::spawn(async move {
            crate::airplay::negotiate_realtime_audio(&session.control, &session.factory, Some(&session.shared),
                &session.params, desktop, &session.info, codec, None).await.unwrap().feedback_source().unwrap().port_refusal.is_some()
        });
        let (request, offer) = f.request(if codec == AudioCodec::Pcm { "setup:100:media" } else { "setup:102:media" }).await;
        f.setup_reply(&request, &offer).await;
        assert_eq!(setup.await.unwrap(), track, "{profile} {codec:?} desktop={desktop}");
        f.stopped().await;
    }
}

#[tokio::test]
async fn generic_receiver_retires_only_failed_aac_after_rejected_unborrow_setup() {
    let (mut f, refusal) = aac_recovery_fixture("Generic head unit", true).await;
    reject_mgu103_aac_replacement(&mut f, 1).await;
    report_current_port_refusal(&refusal);
    let (cleanup, body) = f.request("teardown:102").await;
    assert_type102_teardown(&body);
    assert_eq!(f.commands.try_recv().unwrap(), "retire rejected");
    assert!(tokio::time::timeout(Duration::from_millis(40), f.peer.read_u8()).await.is_err());
    f.ack(&cleanup, None).await;
    let (setup, offer) = f.request("setup:102:media").await;
    f.setup_reply(&setup, &offer).await;
    let (record, _) = f.request("record").await;
    assert!(f.commands.try_recv().is_err());
    f.ack(&record, None).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), f.commands.recv()).await.unwrap(), Some("replace"));
    f.stopped().await;
}

#[tokio::test]
async fn aac_replacement_keeps_old_stream_unless_both_failure_signals_match() {
    for (status, delay, generation) in [
        (400, Duration::from_secs(2), 0),
        (400, Duration::ZERO, 1),
        (451, Duration::ZERO, 0),
    ] {
        let (mut f, refusal) = aac_recovery_fixture("Generic head unit", true).await;
        let control = &f.controller.session.control;
        control.audio_unborrow_generation.store(1, Ordering::Release);
        control.audio_unborrow_wake.notify_one();
        for _ in 0..2 {
            let (setup, _) = f.request("setup:102:media").await;
            f.reject(&setup, status).await;
        }
        refusal.send_replace(Some(PortRefusal { at: Instant::now() - delay, generation }));
        assert!(tokio::time::timeout(Duration::from_millis(1600), f.peer.read_u8()).await.is_err());
        assert!(f.commands.try_recv().is_err());
        f.stopped().await;
    }
}

#[tokio::test]
async fn mgu103_waits_for_cleanup_ack_before_reopening_even_on_a_new_return() {
    let (mut f, refusal) = mgu103_recovery_fixture().await;
    reject_mgu103_aac_replacement(&mut f, 1).await;
    report_current_port_refusal(&refusal);
    let stream_not_found = |kind| Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
        ("type", Value::int(kind)), ("status", Value::int(-6727)),
    ])]))]);
    let (cleanup, _) = f.request("teardown:102").await;
    let id_not_found = Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
        ("type", Value::int(102)), ("streamConnectionID", Value::int(42)), ("status", Value::int(-6727)),
    ])]))]);
    f.ack(&cleanup, Some(id_not_found)).await;
    let (cleanup, _) = f.request("teardown:102").await;
    f.ack(&cleanup, Some(stream_not_found(103))).await;
    assert_eq!(f.commands.try_recv().unwrap(), "retire rejected");
    assert!(tokio::time::timeout(Duration::from_millis(120), f.peer.read_u8()).await.is_err());
    let control = f.controller.session.control.clone();
    control.audio_unborrow_generation.store(2, Ordering::Release);
    control.audio_unborrow_wake.notify_one();
    let (cleanup, body) = f.request("teardown:102").await;
    assert_type102_teardown(&body);
    f.ack(&cleanup, Some(stream_not_found(102))).await;
    let (setup, offer) = f.request("setup:102:media").await;
    f.setup_reply(&setup, &offer).await;
    let (record, _) = f.request("record").await;
    f.ack(&record, None).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), f.commands.recv()).await.unwrap(), Some("replace"));
    f.stopped().await;
}

#[tokio::test]
async fn mgu103_cleans_failed_replacements_before_retry_and_after_exhaustion() {
    let (mut f, refusal) = mgu103_recovery_fixture().await;
    reject_mgu103_aac_replacement(&mut f, 1).await;
    report_current_port_refusal(&refusal);
    let (cleanup, _) = f.request("teardown:102").await;
    f.ack(&cleanup, None).await;
    for _ in 0..2 {
        let (setup, offer) = f.request("setup:102:media").await;
        f.setup_reply(&setup, &offer).await;
        let (record, _) = f.request("record").await;
        f.reject(&record, 455).await;
        let (cleanup, body) = f.request("teardown:102").await;
        let id = offer.get("streams").unwrap().as_array().unwrap()[0].get("streamConnectionID").unwrap().as_int().unwrap();
        assert_eq!(body, scoped_aac_teardown(id));
        f.ack(&cleanup, None).await;
    }
    assert_eq!(f.commands.try_recv().unwrap(), "retire rejected");
    assert!(tokio::time::timeout(Duration::from_millis(150), f.peer.read_u8()).await.is_err());
    assert!(f.commands.try_recv().is_err());
    assert!(f.controller.session.params.pipeline.lock().rejected_audio_recovery.unwrap().cleanup_stream.is_none());
    f.input.media_restart();
    let (setup, offer) = f.request("setup:102:media").await;
    f.setup_reply(&setup, &offer).await;
    let (record, _) = f.request("record").await;
    f.ack(&record, None).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), f.commands.recv()).await.unwrap(), Some("replace"));
    f.stopped().await;
}

#[tokio::test]
async fn mgu103_releases_main_transition_between_network_steps() {
    let (mut f, refusal) = mgu103_recovery_fixture().await;
    reject_mgu103_aac_replacement(&mut f, 1).await;
    report_current_port_refusal(&refusal);
    let (cleanup, _) = f.request("teardown:102").await;
    f.ack(&cleanup, None).await;
    let (setup, offer) = f.request("setup:102:media").await;
    f.setup_reply(&setup, &offer).await;
    let (record, _) = f.request("record").await;
    let transition = f.controller.stop.main_transition.clone();
    let mut waiting = Box::pin(transition.lock_owned());
    assert!(tokio::time::timeout(Duration::from_millis(10), &mut waiting).await.is_err());
    f.reject(&record, 455).await;
    let guard = tokio::time::timeout(Duration::from_millis(500), waiting).await.unwrap();
    assert!(tokio::time::timeout(Duration::from_millis(40), f.peer.read_u8()).await.is_err());
    drop(guard);
    let (cleanup, _) = f.request("teardown:102").await;
    f.ack(&cleanup, None).await;
    f.stopped().await;
}

#[tokio::test]
async fn mgu103_first_replacement_defers_cleanup_for_unusable_setup_and_failed_record() {
    for generation in 1..=2 {
        let (mut f, _) = mgu103_recovery_fixture().await;
        let control = f.controller.session.control.clone();
        control.audio_unborrow_generation.store(generation, Ordering::Release);
        control.audio_unborrow_wake.notify_one();
        let (setup, offer) = f.request("setup:102:media").await;
        let id = offer.get("streams").unwrap().as_array().unwrap()[0].get("streamConnectionID").unwrap().as_int();
        if generation == 1 {
            f.ack(&setup, Some(Value::dict(vec![]))).await;
        } else {
            f.setup_reply(&setup, &offer).await;
            let (record, _) = f.request("record").await;
            f.reject(&record, 455).await;
        }
        assert!(tokio::time::timeout(Duration::from_millis(180), f.peer.read_u8()).await.is_err());
        assert!(f.commands.try_recv().is_err(), "the old sender must stay installed");
        let pending = f.controller.session.params.pipeline.lock().pending_aac_replacement.unwrap();
        assert_eq!(pending.stream, id.unwrap());
        pause_mgu103_media(&mut f).await;
        f.stopped().await;
    }
}

#[tokio::test]
async fn mgu103_first_replacement_yields_between_setup_and_record() {
    let (mut f, _) = mgu103_recovery_fixture().await;
    let control = f.controller.session.control.clone();
    control.audio_unborrow_generation.store(1, Ordering::Release);
    control.audio_unborrow_wake.notify_one();
    let (setup, offer) = f.request("setup:102:media").await;
    let transition = f.controller.stop.main_transition.clone();
    let mut waiting = Box::pin(transition.lock_owned());
    assert!(tokio::time::timeout(Duration::from_millis(10), &mut waiting).await.is_err());
    f.setup_reply(&setup, &offer).await;
    let guard = tokio::time::timeout(Duration::from_millis(500), waiting).await.unwrap();
    assert!(tokio::time::timeout(Duration::from_millis(40), f.peer.read_u8()).await.is_err());
    drop(guard);
    let (record, _) = f.request("record").await;
    f.ack(&record, None).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), f.commands.recv()).await.unwrap(), Some("replace"));
    let new_id = offer.get("streams").unwrap().as_array().unwrap()[0]
        .get("streamConnectionID").and_then(Value::as_int).unwrap();
    assert_ne!(new_id, 42);
    assert!(tokio::time::timeout(Duration::from_millis(100), f.peer.read_u8()).await.is_err());
    f.input.media_stopped();
    let (teardown, body) = f.request("teardown:102").await;
    assert_eq!(f.commands.try_recv().unwrap(), "retire rejected");
    assert_type102_teardown(&body);
    f.ack(&teardown, None).await;
    assert!(tokio::time::timeout(Duration::from_millis(200), f.peer.read_u8()).await.is_err());
    f.input.media_restart();
    let (setup, offer) = f.request("setup:102:media").await;
    f.setup_reply(&setup, &offer).await;
    let (record, _) = f.request("record").await;
    f.ack(&record, None).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), f.commands.recv()).await.unwrap(), Some("replace"));
    f.stopped().await;
}

#[tokio::test]
async fn mgu103_playback_or_resource_return_pauses_and_clears_pending_type102_before_setup() {
    for returned in [false, true] {
        let (mut f, _) = mgu103_recovery_fixture().await;
        let control = f.controller.session.control.clone();
        control.audio_unborrow_generation.store(1, Ordering::Release);
        control.audio_unborrow_wake.notify_one();
        let (setup, _) = f.request("setup:102:media").await;
        f.ack(&setup, Some(Value::dict(vec![]))).await;
        assert!(tokio::time::timeout(Duration::from_millis(100), f.peer.read_u8()).await.is_err());
        if returned {
            control.audio_unborrow_generation.store(2, Ordering::Release);
            control.audio_unborrow_wake.notify_one();
        } else {
            f.input.media_restart();
        }
        let (teardown, body) = f.request("teardown:102").await;
        assert_eq!(f.commands.try_recv().unwrap(), "retire rejected");
        assert_type102_teardown(&body);
        f.ack(&teardown, None).await;
        let (setup, offer) = f.request("setup:102:media").await;
        f.setup_reply(&setup, &offer).await;
        let (record, _) = f.request("record").await;
        f.ack(&record, None).await;
        assert_eq!(tokio::time::timeout(Duration::from_secs(1), f.commands.recv()).await.unwrap(), Some("replace"));
        f.stopped().await;
    }
}

fn scoped_aac_teardown(id: i64) -> Value {
    Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
        ("type", Value::int(102)), ("streamConnectionID", Value::int(id)),
    ])]))])
}

fn assert_type102_teardown(body: &Value) {
    let streams = body.get("streams").unwrap().as_array().unwrap();
    assert_eq!(streams.len(), 1);
    assert_eq!(streams[0].get("type").and_then(Value::as_int), Some(102));
    assert!(streams[0].get("streamConnectionID").is_none());
}

#[tokio::test]
async fn mgu103_replays_one_return_after_playback_resumes() {
    let (mut f, _) = mgu103_recovery_fixture().await;
    f.input.observe_phone_playback(false, std::time::Instant::now());
    let control = f.controller.session.control.clone();
    control.audio_unborrow_generation.store(1, Ordering::Release);
    control.audio_unborrow_wake.notify_one();
    assert!(tokio::time::timeout(Duration::from_millis(100), f.peer.read_u8()).await.is_err());
    f.input.observe_phone_playback(true, std::time::Instant::now());
    let (setup, offer) = f.request("setup:102:media").await;
    f.setup_reply(&setup, &offer).await;
    let (record, _) = f.request("record").await;
    f.ack(&record, None).await;
    assert_eq!(f.commands.recv().await, Some("replace"));
    f.stopped().await;
}

#[tokio::test]
async fn scoped_media_teardown_cleans_both_paused_aac_allocations_and_retries_only_the_remaining_id() {
    let (mut f, _) = mgu103_recovery_fixture().await;
    let session = f.controller.session.clone();
    // The old AAC sender is still active while its candidate negotiates.
    let echo = |id| Value::dict(vec![("type", Value::int(102)), ("streamConnectionID", Value::int(id))]);
    session.control.media_allocations.lock().observe(102, 42, Some(&echo(42)), None);
    session.control.media_allocations.lock().observe(102, 43, Some(&echo(43)), Some(42));
    session.teardown_paused_aac(Some(43)).await.expect_err("active sender must block teardown");
    session.params.pipeline.lock().observe_main_sender(None);
    let task = tokio::spawn(async move {
        session.teardown_paused_aac(Some(43)).await.expect_err("old ACK cannot cover the candidate");
        session.teardown_paused_aac(Some(43)).await.unwrap();
    });
    for (requested, acknowledged) in [(42, 42), (43, 42), (43, 43)] {
        let (request, body) = f.request("teardown:102").await;
        assert_eq!(body, scoped_aac_teardown(requested));
        f.ack(&request, Some(scoped_aac_teardown(acknowledged))).await;
    }
    task.await.unwrap();
    f.stopped().await;
}

#[tokio::test]
async fn mgu103_ordinary_aac_pause_requires_type_ack_before_media_restore() {
    let (mut f, _) = mgu103_recovery_fixture().await;
    let session = f.controller.session.clone();
    session.params.pipeline.lock().observe_main_sender(None);
    let task = tokio::spawn(async move {
        session.retire_media().await.expect_err("single-stream reply cannot confirm type cleanup");
        session.negotiate_media_restore(AudioCodec::Aac, 1).await
    });
    let (teardown, body) = f.request("teardown:102").await;
    assert_type102_teardown(&body);
    let single = Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
        ("type", Value::int(102)), ("streamConnectionID", Value::int(42)), ("status", Value::int(0)),
    ])]))]);
    f.ack(&teardown, Some(single)).await;
    let (teardown, body) = f.request("teardown:102").await;
    assert_type102_teardown(&body);
    f.ack(&teardown, None).await;
    let (setup, offer) = f.request("setup:102:media").await;
    f.setup_reply(&setup, &offer).await;
    assert!(task.await.unwrap().is_some());
    f.stopped().await;
}

#[tokio::test]
async fn mgu103_recovers_after_grant_even_when_playback_timestamp_is_already_newer() {
    let (mut f, _) = mgu103_recovery_fixture().await;
    let control = f.controller.session.control.clone();
    control.audio_unborrow_generation.store(1, Ordering::Release);
    control.audio_unborrow_wake.notify_one();
    let (setup, _) = f.request("setup:102:media").await;
    f.ack(&setup, Some(Value::dict(vec![]))).await;
    assert!(tokio::time::timeout(Duration::from_millis(100), f.peer.read_u8()).await.is_err());
    let older_play = std::time::Instant::now();
    f.input.observe_phone_playback(true, std::time::Instant::now());
    f.input.retry_rejected_media_on_playback_at(older_play);
    f.input.media_granted();
    let (cleanup, body) = f.request("teardown:102").await;
    assert_type102_teardown(&body);
    f.ack(&cleanup, None).await;
    let (setup, offer) = f.request("setup:102:media").await;
    f.setup_reply(&setup, &offer).await;
    let (record, _) = f.request("record").await;
    f.ack(&record, None).await;
    assert_eq!(f.commands.recv().await, Some("retire rejected"));
    assert_eq!(f.commands.recv().await, Some("replace"));
    f.stopped().await;
}

#[tokio::test]
async fn mgu103_unusable_setup_preserves_the_reported_id_until_pause() {
    for (generation, reported, status) in [(1, Some(999), 0), (2, Some(42), 0), (3, None, -6700)] {
        let (mut f, _) = mgu103_recovery_fixture().await;
        let control = f.controller.session.control.clone();
        control.audio_unborrow_generation.store(generation, Ordering::Release);
        control.audio_unborrow_wake.notify_one();
        let (setup, offer) = f.request("setup:102:media").await;
        let offered = offer.get("streams").unwrap().as_array().unwrap()[0]
            .get("streamConnectionID").unwrap().as_int().unwrap();
        let reply = Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(102)), ("streamConnectionID", Value::int(reported.unwrap_or(offered))),
            ("status", Value::int(status)), ("dataPort", Value::int(i64::from(f.data.local_addr().unwrap().port()))),
        ])]))]);
        f.ack(&setup, Some(reply)).await;
        assert_ne!(offered, 42);
        assert!(tokio::time::timeout(Duration::from_millis(180), f.peer.read_u8()).await.is_err());
        assert!(f.commands.try_recv().is_err());
        let pending = f.controller.session.params.pipeline.lock().pending_aac_replacement.unwrap();
        assert_eq!(pending.stream, reported.filter(|id| *id != 42).unwrap_or(offered));
        pause_mgu103_media(&mut f).await;
        f.stopped().await;
    }
}

#[tokio::test]
async fn mgu103_teardown_entry_refuses_active_and_displaced_ids_before_pause() {
    let (mut f, _) = mgu103_recovery_fixture().await;
    let session = f.controller.session.clone();
    for stream in [42, 999] {
        let request = session.teardown_paused_aac(Some(stream));
        tokio::select! {
            result = request => assert!(result.is_err()),
            _ = f.peer.read_u8() => panic!("type102 TEARDOWN sent while main audio was active"),
        }
    }
    f.stopped().await;
}

async fn pause_mgu103_media(f: &mut Fixture) {
    let session = f.controller.session.clone();
    let stop = f.controller.stop.clone();
    let (commands, mut pump) = mpsc::unbounded_channel();
    let paused_session = session.clone();
    let task = tokio::spawn(async move {
        let _transition = stop.main_transition.lock().await;
        paused_session.pause_main(&commands, &mut super::Cleanup::default(), false).await
    });
    let Some(MainCommand::Pause { reply, .. }) = pump.recv().await else { panic!("expected pause") };
    session.params.pipeline.lock().observe_main_sender(None);
    reply.send(None).ok().unwrap();
    let (teardown, body) = f.request("teardown:102").await;
    assert_type102_teardown(&body);
    f.ack(&teardown, None).await;
    assert!(tokio::time::timeout(Duration::from_millis(400), task).await.unwrap().unwrap().is_ok());
    assert!(tokio::time::timeout(Duration::from_millis(80), f.peer.read_u8()).await.is_err());
}

#[tokio::test]
async fn mgu103_takeover_retries_failed_type_cleanup_while_paused() {
    let (mut f, _) = mgu103_recovery_fixture().await;
    let session = f.controller.session.clone();
    let old = session.params.pipeline.lock().main_audio_feedback.as_ref().unwrap().target;
    session.params.pipeline.lock().rejected_audio_recovery = Some(crate::pipeline::RejectedAudioRecovery {
        retired: old, cleanup_stream: Some(123),
    });
    let (commands, mut pump) = mpsc::unbounded_channel();
    let stop = f.controller.stop.clone();
    let peer_session = session.clone();
    let task = tokio::spawn(async move {
        let _transition = stop.main_transition.lock().await;
        let mut cleanup = super::Cleanup::default();
        assert!(peer_session.pause_main(&commands, &mut cleanup, false).await.is_err());
        cleanup.retire_pending_media(&peer_session).await
    });
    let Some(MainCommand::Pause { reply, .. }) = pump.recv().await else { panic!("expected pause") };
    session.params.pipeline.lock().observe_main_sender(None);
    reply.send(None).ok().unwrap();
    for rejected in [true, false] {
        let (teardown, body) = f.request("teardown:102").await;
        assert_type102_teardown(&body);
        let mut stream = vec![("type", Value::int(102)), ("status", Value::int(0))];
        if rejected { stream.push(("streamConnectionID", Value::int(123))); }
        let response = Value::dict(vec![("streams", Value::array(vec![Value::dict(stream)]))]);
        f.ack(&teardown, Some(response)).await;
    }
    task.await.unwrap().expect("type-level cleanup must succeed after the ID-only reply");
    f.stopped().await;
}

async fn mgu103_recovery_fixture() -> (Fixture, watch::Sender<Option<PortRefusal>>) {
    aac_recovery_fixture("MGU-103-F", false).await
}

async fn aac_recovery_fixture(model: &str, declares_aac: bool) -> (Fixture, watch::Sender<Option<PortRefusal>>) {
    let f = Fixture::with_codec(AudioCodec::Aac, |p, info| {
        let Value::Dict(fields) = info else { panic!("fixture /info must be a dictionary"); };
        fields.push((Value::str("model"), Value::str(model)));
        if declares_aac {
            p.head_unit_profile = "auto".into();
            let formats = fields.iter_mut().find(|(key, _)| key.as_str() == Some("audioFormats")).unwrap();
            formats.1 = Value::array(vec![Value::dict(vec![
                ("type", Value::int(102)), ("audioType", Value::str("media")),
                ("audioOutputFormats", Value::int(1 << 23)),
            ])]);
        }
        let mut pipeline = p.pipeline.lock();
        pipeline.main_audio_stream_type = Some(102);
        pipeline.record_accepted = declares_aac;
    }).await;
    f.controller.session.control.buffered_ownership.publish(true);
    let (refusal, observations) = tokio::sync::watch::channel(None);
    let mut pipeline = f.controller.session.params.pipeline.lock();
    pipeline.control_trace_id = Some(f.controller.session.control.trace_id());
    pipeline.main_audio_feedback = Some(crate::audio_diagnostics::FeedbackSource {
        target: crate::audio_diagnostics::ClockTarget {
            rtsp: f.controller.session.control.trace_id(), stream_id: 42, stream_type: 102, rate: 48_000,
        },
        high_accuracy: false, position: std::sync::Weak::new(), port_refusal: Some(observations),
    });
    drop(pipeline);
    (f, refusal)
}

fn report_current_port_refusal(refusal: &watch::Sender<Option<PortRefusal>>) {
    refusal.send_replace(Some(PortRefusal { at: Instant::now(), generation: 0 }));
}

async fn reject_mgu103_aac_replacement(f: &mut Fixture, generation: u64) {
    let control = f.controller.session.control.clone();
    control.audio_unborrow_generation.store(generation, Ordering::Release);
    control.audio_unborrow_wake.notify_one();
    // Advertised timestamp accuracy and its compatibility retry both fail.
    for _ in 0..2 {
        let (setup, _) = f.request("setup:102:media").await;
        f.reject(&setup, 400).await;
    }
}

#[tokio::test]
async fn non_id9_profiles_rebuild_realtime_audio_unless_receiver_uses_single_record() {
    use std::sync::atomic::Ordering;
    use AudioCodec::{Aac, Aac441};
    for (profile, model, manufacturer, codec, can_rebuild) in [
        ("bmw_id6", Some("F35-NBTEvo-0716"), Some("BMW"), Aac441, false),
        ("bmw_id6", None, None, Aac, false),
        ("bmw_id85", Some("MGU-55"), None, Aac, true),
        ("mercedes_mbux", Some("MB_E-P-4"), None, Aac, false),
        ("mercedes_mbux", Some("MB_D-PP-4"), None, Aac, false),
        ("mercedes_mbux", Some("Future model"), None, Aac, false),
        ("mercedes_mbux", None, None, Aac, false),
        ("auto", Some("MB_E-P-4"), None, Aac, false),
        ("auto", None, Some("Mercedes-Benz"), Aac, false),
        ("auto", Some("Other car"), None, Aac, true),
    ] {
        let mut f = Fixture::with_codec(codec, |p, info| {
            p.head_unit_profile = profile.into();
            p.nbt_audio_first = profile == "bmw_id6";
            if let Value::Dict(fields) = info {
                for (key, value) in [("model", model), ("manufacturer", manufacturer)] {
                    if let Some(value) = value {
                        fields.push((Value::str(key), Value::str(value)));
                    }
                }
            }
            p.pipeline.lock().main_audio_stream_type = Some(102);
        }).await;
        let control = f.controller.session.control.clone();
        control.audio_unborrow_generation.store(1, Ordering::Release);
        control.audio_unborrow_wake.notify_one();
        if can_rebuild {
            let (setup, offer) = f.request("setup:102:media").await;
            f.setup_reply(&setup, &offer).await;
            let (record, _) = f.request("record").await;
            assert!(f.commands.try_recv().is_err());
            f.ack(&record, None).await;
            assert_eq!(tokio::time::timeout(Duration::from_secs(1), f.commands.recv()).await.unwrap(), Some("replace"));
        } else {
            assert!(tokio::time::timeout(Duration::from_millis(60), f.peer.read_u8()).await.is_err(),
                "{profile} {model:?} must keep its existing {codec:?} stream on unborrow");
            assert!(f.commands.try_recv().is_err());
        }
        f.stopped().await;
    }
}

#[tokio::test]
async fn speech_lease_supersedes_pending_media_record() {
    use std::sync::atomic::Ordering;
    let mut f = Fixture::with_codec(AudioCodec::Aac, |p, _| {
        p.head_unit_profile = "bmw_id85".into();
        p.pipeline.lock().main_audio_stream_type = Some(102);
    }).await;
    let control = f.controller.session.control.clone();
    control.audio_unborrow_generation.store(1, Ordering::Release);
    control.audio_unborrow_wake.notify_one();
    let (setup, offer) = f.request("setup:102:media").await;
    f.setup_reply(&setup, &offer).await;
    let (record, _) = f.request("record").await;
    {
        let mut modes = f.controller.session.resource.modes.lock();
        let (speech, lease) = modes.speech_begin(false).unwrap();
        assert!(modes.commit_aux(&speech));
        let end = modes.speech_end(&lease).unwrap();
        assert!(modes.commit_aux(&end));
    }
    f.ack(&record, None).await;
    assert!(tokio::time::timeout(Duration::from_millis(60), f.commands.recv()).await.is_err());
}

#[tokio::test]
async fn id9_take_then_return_discards_pending_record_even_when_phone_owns_audio_again() {
    let mut f = id9_aac_fixture().await;
    let old = pending_id9_record(&mut f, 1).await;
    let session = &f.controller.session;
    let mut modes = session.resource.modes.lock();
    for transfer in [1, 2] {
        let mut fields = vec![("resourceID", Value::int(2)), ("transferType", Value::int(transfer))];
        if transfer == 1 {
            fields.extend([("transferPriority", Value::int(500)), ("takeConstraint", Value::int(100)), ("borrowConstraint", Value::int(100))]);
        }
        let command = Value::dict(vec![("type", Value::str("changeModes")), ("params",
            Value::dict(vec![("resources", Value::array(vec![Value::dict(fields)]))]))]);
        modes.response(&command, &session.receiver_audio_generation).unwrap();
        assert_eq!(modes.audio_owned(), transfer == 2);
    }
    drop(modes);
    f.ack(&old, None).await;
    assert!(tokio::time::timeout(Duration::from_millis(50), f.commands.recv()).await.is_err());
    let fresh = pending_id9_record(&mut f, 2).await;
    f.ack(&fresh, None).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), f.commands.recv()).await.unwrap(), Some("replace"));
}

#[tokio::test]
async fn id9_same_address_reinvite_discards_old_record_even_with_matching_cseq() {
    let mut old = id9_aac_fixture().await;
    let old_record = pending_id9_record(&mut old, 1).await;
    old.shutdown.request(false);
    old.stopped().await;
    let mut next = id9_aac_fixture().await;
    let next_record = pending_id9_record(&mut next, 1).await;
    assert_eq!(old_record.cseq(), next_record.cseq());
    old.ack(&old_record, None).await;
    assert!(old.commands.try_recv().is_err());
    assert!(tokio::time::timeout(Duration::from_millis(50), next.commands.recv()).await.is_err());
    next.ack(&next_record, None).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), next.commands.recv()).await.unwrap(), Some("replace"));
}

#[tokio::test]
async fn buffered_failure_waiting_behind_media_restore_cannot_retire_the_restored_sender() {
    let mut f = Fixture::with_codec(AudioCodec::BufferedAac, |_, _| {}).await;
    let transition = f.controller.stop.main_transition.clone();
    let restoring_media = transition.lock().await;
    f.buffered_failure(1);
    tokio::task::yield_now().await;

    let pipeline = f.controller.session.params.pipeline.clone();
    pipeline.lock().audio_ready = true;
    f.input.clear_buffered_failure();
    drop(restoring_media);
    assert!(tokio::time::timeout(Duration::from_millis(80), f.peer.read_u8()).await.is_err(),
        "an old sender failure must leave the restored type103 stream active");
    assert!(pipeline.lock().audio_ready);

    f.buffered_failure(2);
    let (teardown, _) = f.request("teardown:103").await;
    f.reject(&teardown, 500).await;
    let (retry, _) = f.request("teardown:103").await;
    f.reject(&retry, 500).await;
    f.stopped().await;
}

#[tokio::test]
async fn failed_buffered_teardown_never_starts_a_second_main_stream() {
    let mut f = Fixture::with_codec(AudioCodec::BufferedAac, |params, _| {
        params.head_unit_profile = "bmw_id9".into();
        params.audio_codec = "auto".into();
    }).await;
    f.buffered_failure(1);
    let (teardown, _) = f.request("teardown:103").await;
    f.reject(&teardown, 500).await;
    let (retry, _) = f.request("teardown:103").await;
    assert_ne!(teardown.cseq(), retry.cseq());
    f.reject(&retry, 500).await;
    assert!(tokio::time::timeout(Duration::from_millis(80), f.peer.read_u8()).await.is_err());
    assert_eq!(f.controller.media_stream_type(), Some(103));
    f.stopped().await;
}

#[cfg(target_os="android")]
async fn mbux_buffered_fixture() -> Fixture {
    let f = Fixture::with_codec(AudioCodec::BufferedAac, |p, info| {
        p.head_unit_profile = "mercedes_mbux".into();
        p.mbux_media_compat = true;
        p.audio_codec = "auto".into();
        *info = Value::dict(vec![("audioFormats", Value::array(vec![Value::dict(vec![
            ("type", Value::int(102)), ("audioType", Value::str("media")),
            ("audioOutputFormats", Value::int(1 << 23)),
        ])]))]);
    }).await;
    let control = &f.controller.session.control;
    control.udp_media.set(110, true);
    control.udp_media.set(103, true);
    f
}

#[cfg(target_os="android")]
#[tokio::test]
async fn buffered_cleanup_timeout_requires_new_ack_before_102_and_preserves_active_screen() {
    let mut f = mbux_buffered_fixture().await;
    f.buffered_failure(1);
    let (first, _) = f.request("teardown:103").await;
    let (retry, _) = f.request("teardown:103").await;
    assert_ne!(first.cseq(), retry.cseq());
    f.ack(&first, None).await;
    assert!(tokio::time::timeout(Duration::from_millis(60), f.peer.read_u8()).await.is_err());
    assert!(f.controller.session.control.buffered_cleanup_pending.load(std::sync::atomic::Ordering::Acquire));
    assert_eq!(f.controller.media_stream_type(), Some(103));
    f.ack(&retry, None).await;
    let (setup, offer) = f.request("setup:102:media").await;
    assert!(!f.media.borrow().idle(), "the screen remains an active media stream before 102 SETUP is acknowledged");
    f.setup_reply(&setup, &offer).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), f.commands.recv()).await.unwrap(), Some("install"));
    assert!(tokio::time::timeout(Duration::from_millis(60), f.peer.read_u8()).await.is_err());
    f.stopped().await;
}

#[cfg(target_os="android")]
#[tokio::test]
async fn buffered_cleanup_retry_reply_stays_on_its_session_during_same_address_reinvite() {
    let mut old = mbux_buffered_fixture().await;
    old.buffered_failure(1);
    let (first, _) = old.request("teardown:103").await;
    old.reject(&first, 500).await;
    let (old_retry, _) = old.request("teardown:103").await;
    old.shutdown.request(false);
    old.ack(&old_retry, None).await;
    old.stopped().await;
    assert!(old.commands.try_recv().is_err());
    assert!(tokio::time::timeout(Duration::from_millis(60), old.peer.read_u8()).await.is_err());

    let mut next = mbux_buffered_fixture().await;
    next.buffered_failure(1);
    let (first, _) = next.request("teardown:103").await;
    next.reject(&first, 500).await;
    let (next_retry, _) = next.request("teardown:103").await;
    assert_eq!(old_retry.cseq(), next_retry.cseq());
    old.ack(&old_retry, None).await;
    assert!(tokio::time::timeout(Duration::from_millis(60), next.peer.read_u8()).await.is_err());
    assert!(next.controller.session.control.buffered_cleanup_pending.load(std::sync::atomic::Ordering::Acquire));
    assert!(!next.media.borrow().idle());
    next.ack(&next_retry, None).await;
    let (setup, offer) = next.request("setup:102:media").await;
    next.setup_reply(&setup, &offer).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), next.commands.recv()).await.unwrap(), Some("install"));
    next.stopped().await;
}

#[cfg(target_os="android")]
#[tokio::test]
async fn failed_buffered_playback_recovers_only_main_audio_with_aac_102() {
    let mut f = Fixture::with_codec(AudioCodec::BufferedAac, |params, info| {
        params.head_unit_profile = "bmw_id9".into();
        params.audio_codec = "auto".into();
        *info = Value::dict(vec![("audioFormats", Value::array(vec![Value::dict(vec![
            ("type", Value::int(102)), ("audioType", Value::str("media")),
            ("audioOutputFormats", Value::int(1 << 23)),
        ])]))]);
    }).await;
    f.buffered_failure(1);
    let (teardown, _) = f.request("teardown:103").await;
    f.ack(&teardown, None).await;
    let (setup, request) = f.request("setup:102:media").await;
    f.setup_reply(&setup, &request).await;
    assert_eq!(f.commands.recv().await, Some("install"));
    assert_eq!(f.controller.media_stream_type(), Some(102));
    f.stopped().await;
}

#[tokio::test]
async fn failed_buffered_playback_uses_declared_pcm_when_no_aac_is_declared() {
    let mut f = Fixture::with_codec(AudioCodec::BufferedAac, |params, _| {
        params.audio_codec = "auto".into();
    }).await;
    f.buffered_failure(1);
    let (teardown, _) = f.request("teardown:103").await;
    assert!(f.commands.try_recv().is_err());
    f.ack(&teardown, None).await;
    let (setup, offer) = f.request("setup:100:media").await;
    assert!(f.commands.try_recv().is_err());
    f.setup_reply(&setup, &offer).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), f.commands.recv()).await.unwrap(), Some("install"));
    assert_eq!(f.controller.media_stream_type(), Some(100));
    assert!(tokio::time::timeout(Duration::from_millis(60), f.peer.read_u8()).await.is_err(), "fallback must not send another RECORD");
    f.stopped().await;
}

#[cfg(target_os="android")]
#[tokio::test]
async fn failed_buffered_playback_tries_preferred_aac_then_accepts_untyped_pcm_for_detected_diplay() {
    let media_format = |kind, bits| Value::dict(vec![
        ("type", Value::int(kind)), ("audioType", Value::str("media")),
        ("audioOutputFormats", Value::int(bits)),
    ]);
    let mut f = Fixture::with_codec(AudioCodec::BufferedAac, |params, info| {
        params.audio_codec = "aac".into();
        assert!(!params.desktop_receiver, "software receiver should be detected from /info only");
        *info = Value::dict(vec![
            ("name", Value::str("DiPlay")),
            ("audioFormats", Value::array(vec![media_format(100, 1 << 15), media_format(102, 1 << 23)])),
        ]);
    }).await;
    f.buffered_failure(1);
    let (teardown, _) = f.request("teardown:103").await;
    f.ack(&teardown, None).await;
    let (aac, offer) = f.request("setup:102:media").await;
    let stream = &offer.get("streams").unwrap().as_array().unwrap()[0];
    let port = stream.get("controlPort").cloned();
    f.reject(&aac, 400).await;
    if let Some(port) = port {
        assert_eq!(stream.get("supportsHighAccuracyTimestamps").and_then(Value::as_bool), Some(true));
        let (retry, offer) = f.request("setup:102:media").await;
        let stream = &offer.get("streams").unwrap().as_array().unwrap()[0];
        assert_eq!(stream.get("controlPort"), Some(&port));
        assert!(stream.get("supportsHighAccuracyTimestamps").is_none());
        f.reject(&retry, 400).await;
    }
    let (pcm, offer) = f.request("setup:100:media").await;
    f.setup_reply_with_type(&pcm, &offer, false).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), f.commands.recv()).await.unwrap(), Some("install"));
    assert_eq!(f.controller.media_stream_type(), Some(100));
    assert!(tokio::time::timeout(Duration::from_millis(60), f.peer.read_u8()).await.is_err(), "fallback must not send another RECORD");
    f.stopped().await;
}

fn add_speech106(info: &mut Value) {
    fixture_audio_formats(info).extend([
        Value::dict(vec![("type", Value::int(107)), ("audioType", Value::str("speechRecognition")),
            ("audioInputFormats", Value::int(1 << 29))]),
        Value::dict(vec![("type", Value::int(106)), ("audioType", Value::str("speechRecognition")),
            ("audioOutputFormats", Value::int(1 << 30))]),
    ]);
}

fn speech_stream(value: &Value) -> &Value {
    &value.get("streams").unwrap().as_array().unwrap()[0]
}

#[tokio::test]
async fn speech106_pairs_with_107_and_retains_main_audio_until_reply_drains() {
    let probe = Arc::new(crate::mic_probe::ProbeControl::for_carwith());
    let mut f = Fixture::with_config(|params, info| {
        params.microphone_probe = Some(probe.clone());
        add_speech106(info);
        fixture_audio_formats(info).push(Value::dict(vec![("type", Value::int(100)),
            ("audioType", Value::str("speechRecognition")), ("audioInputFormats", Value::int(1 << 29)),
            ("audioOutputFormats", Value::int(1 << 29))]));
    }).await;
    // The fixture preinstalls the main sender without a wire SETUP.
    f.controller.session.control.udp_media.set(100, true);
    probe.request(true);
    let (mic, capture) = f.request("setup:107:speechRecognition").await;
    assert_eq!(speech_stream(&capture).get("input").and_then(Value::as_bool), Some(true));
    f.setup_reply(&mic, &capture).await;
    probe.request(false);
    let (close, retired) = f.request("teardown:107").await;
    assert_eq!(speech_stream(&capture).get("streamConnectionID"), speech_stream(&retired).get("streamConnectionID"));
    f.ack(&close, None).await;

    f.input.init(Kind::Speech, 16000, 1);
    assert_eq!(f.input.push(Kind::Speech, 16000, 1, &4000i16.to_le_bytes().repeat(3200)), super::Route::Independent);
    let (start, _) = f.request("modesChanged").await;
    f.ack(&start, None).await;
    let (setup, value) = f.request("setup:106:speechRecognition").await;
    let stream = speech_stream(&value);
    assert_eq!(stream.get("audioFormat").and_then(Value::as_int), Some(1 << 30));
    assert!(stream.get("input").is_none());
    assert!(!f.input.speech_duck_active());
    f.setup_reply(&setup, &value).await;
    let mut times = Vec::new();
    for _ in 0..2 {
        let mut packet = [0; 2048];
        let n = tokio::time::timeout(Duration::from_secs(2), f.data.recv(&mut packet)).await.unwrap().unwrap();
        assert!(n > 36);
        assert_eq!(packet[1] & 127, 106);
        times.push(u32::from_be_bytes(packet[4..8].try_into().unwrap()));
    }
    assert_eq!(times[1].wrapping_sub(times[0]), 960);
    assert!(f.input.speech_duck_active());
    assert!(f.controller.stop.main_transition.try_lock().is_ok());
    assert_eq!(f.input.push(Kind::Speech, 16000, 1, &[0; 12800]), super::Route::Independent);
    tokio::time::timeout(Duration::from_secs(2), async {
        while f.input.speech_duck_active() { tokio::time::sleep(Duration::from_millis(10)).await; }
    }).await.unwrap();
    f.input.stop(Kind::Speech);
    let (close, retired) = f.request("teardown:106").await;
    assert_eq!(stream.get("streamConnectionID"), speech_stream(&retired).get("streamConnectionID"));
    f.ack(&close, None).await;
    let (end, _) = f.request("modesChanged").await;
    f.ack(&end, None).await;
    assert!(!f.input.speech_duck_active());
    assert!(f.commands.try_recv().is_err());
    assert!(!f.media.borrow().idle());
    f.controller.session.control.udp_media.set(100, false);
    assert!(f.media.borrow().idle(), "106 activity leaked past its own TEARDOWN");
    f.stopped().await;
}

#[tokio::test]
async fn speech106_restart_at_udp_write_fences_both_reply_formats_and_sync() {
    for (pt, rate, frames) in [(106, 48000, 960), (100, 24000, 480)] {
        let probe = Arc::new(crate::mic_probe::ProbeControl::for_carwith());
        probe.arm_test();
        let mut f = Fixture::with_config(|p, info| {
            p.microphone_probe = Some(probe.clone());
            add_speech106(info);
        }).await;
        probe.request(true);
        f.input.init(Kind::Speech, 48000, 2);
        probe.request(false);
        let resource = f.controller.session.resource.clone();
        let (proposal, lease) = resource.modes.lock().speech_begin(false).unwrap();
        assert!(resource.modes.lock().commit_aux(&proposal));
        let epoch = f.input.lanes[0].lock().epoch;
        let factory = Factory { receive: false };
        let socket = |receiver: &UdpSocket| factory.open_udp("127.0.0.1", receiver.local_addr().unwrap().port()).unwrap();
        let mut out = crate::audio_out::AudioOut::new(socket(&f.data), Some(socket(&f.sync)), [1; 32], pt);
        out.install_opus(crate::opus_encode::OpusEncoder::new(rate, frames).unwrap());
        out.set_speech_grant(super::SpeechOutputGrant {
            input: f.input.clone(), epoch, resource, lease, split: true, stop: f.controller.stop.clone(),
        });
        out.send_aux_pcm(&mut vec![1234; 1920]).await.unwrap();
        f.opus_packet(pt).await;
        f.input.lanes[0].lock().reply_duck_until = Some(Instant::now() + Duration::from_secs(1));
        assert!(f.input.speech_duck_active());
        out.before_rtp_write = Some(Box::new(move || probe.request(true)));
        out.send_aux_pcm(&mut vec![2345; 1920]).await.unwrap();
        assert!(out.before_rtp_write.is_none());
        out.send_sync_now(crate::timing::monotonic_nanos()).await.unwrap();
        assert_eq!(out.packets_sent(), 1);
        assert!(!f.input.speech_duck_active());
        assert!(f.data.try_recv(&mut [0; 2048]).is_err());
        assert!(f.sync.try_recv(&mut [0; 128]).is_err());
        f.stopped().await;
    }
}

#[tokio::test]
async fn speech106_superseded_while_waiting_to_pause_media_never_opens_old_type100() {
    let mut f = Fixture::with_config(|_, info| add_speech106(info)).await;
    f.source(Kind::Speech);
    let (start, _) = f.request("modesChanged").await;
    f.ack(&start, None).await;
    let (old, first) = f.request("setup:106:speechRecognition").await;
    let busy = f.controller.stop.main_transition.clone().try_lock_owned().expect("106 must leave navigation unblocked");
    f.reject(&old, 415).await;
    let (retire, retired) = f.request("teardown:106").await;
    assert_eq!(speech_stream(&first).get("streamConnectionID"), speech_stream(&retired).get("streamConnectionID"));
    f.ack(&retire, None).await;
    f.source(Kind::Speech);
    let (end, _) = f.request("modesChanged").await;
    f.ack(&end, None).await;
    drop(busy);
    let (start, _) = f.request("modesChanged").await;
    f.ack(&start, None).await;
    let (new, desc) = f.request("setup:106:speechRecognition").await;
    f.ack(&retire, None).await; // late duplicate of the previous cleanup
    f.setup_reply(&new, &desc).await;
    f.opus_packet(106).await;
    let (close, retired) = f.request("teardown:106").await;
    assert_eq!(speech_stream(&desc).get("streamConnectionID"), speech_stream(&retired).get("streamConnectionID"));
    f.ack(&close, None).await;
    let (end, _) = f.request("modesChanged").await;
    f.ack(&end, None).await;
    assert!(f.commands.try_recv().is_err());
    f.stopped().await;
}

#[tokio::test]
async fn speech106_rejection_retires_exact_id_before_type100_handoff_and_restore() {
    let f = Fixture::with_config(|_, info| add_speech106(info)).await;
    speech_handoff_fixture(f, false, 1 << 15).await;
}

#[tokio::test]
async fn speech106_only_new_turn_during_cleanup_discards_old_tail_and_keeps_next_reply() {
    speech106_replace_pending_setup(true).await;
}

#[tokio::test]
async fn speech106_new_init_in_same_turn_cancels_pending_setup_before_timeout() {
    speech106_replace_pending_setup(false).await;
}

async fn speech106_replace_pending_setup(restart: bool) {
    let probe = Arc::new(crate::mic_probe::ProbeControl::for_carwith());
    probe.arm_test();
    let mut f = Fixture::with_config(|params, info| {
        params.microphone_probe = Some(probe.clone());
        fixture_audio_formats(info).remove(0);
        add_speech106(info);
    }).await;
    probe.request(true);
    probe.request(false);
    f.source(Kind::Speech);
    let (start, _) = f.request("modesChanged").await;
    f.ack(&start, None).await;
    let (old, first) = f.request("setup:106:speechRecognition").await;
    if restart { probe.request(true); } else { f.source(Kind::Speech); }
    let (close, retired) = f.request("teardown:106").await;
    assert_eq!(speech_stream(&first).get("streamConnectionID"), speech_stream(&retired).get("streamConnectionID"));
    if restart { f.source(Kind::Speech); }
    f.setup_reply(&old, &first).await;
    f.ack(&close, None).await;
    for _ in 0..2 {
        let (mode, _) = f.request("modesChanged").await;
        f.ack(&mode, None).await;
    }
    let (setup, next) = f.request("setup:106:speechRecognition").await;
    assert_ne!(speech_stream(&first).get("streamConnectionID"), speech_stream(&next).get("streamConnectionID"));
    assert!(f.data.try_recv(&mut [0; 2048]).is_err());
    f.setup_reply(&setup, &next).await;
    f.opus_packet(106).await;
    let (close, retired) = f.request("teardown:106").await;
    assert_eq!(speech_stream(&next).get("streamConnectionID"), speech_stream(&retired).get("streamConnectionID"));
    f.ack(&close, None).await;
    let (end, _) = f.request("modesChanged").await;
    f.ack(&end, None).await;
    assert!(f.commands.try_recv().is_err());
    f.stopped().await;
}

#[tokio::test]
async fn speech100_stale_grant_never_pauses_music_on_reinit_or_incoming_call() {
    for call in [false, true] {
        let mut f = Fixture::new().await;
        f.source(Kind::Speech);
        let (start, _) = f.request("modesChanged").await;
        if call { f.controller.stop.call_pending.send_replace(true); }
        else { f.source(Kind::Speech); }
        f.ack(&start, None).await;
        let (end, body) = f.request("modesChanged").await;
        let apps = body.get("params").unwrap().get("appStates").unwrap().as_array().unwrap();
        assert_eq!(apps[0].get("speechMode").and_then(Value::as_int), Some(-1));
        assert!(f.commands.try_recv().is_err());
        f.ack(&end, None).await;
        if !call {
            let (fresh, _) = f.request("modesChanged").await;
            f.reject(&fresh, 403).await;
        }
        f.stopped().await;
    }
}

#[tokio::test]
async fn speech106_late_ack_after_call_preemption_cannot_pause_media_or_send_pcm() {
    let mut f = Fixture::with_config(|_, info| add_speech106(info)).await;
    f.source(Kind::Speech);
    let (start, _) = f.request("modesChanged").await;
    f.ack(&start, None).await;
    let (setup, value) = f.request("setup:106:speechRecognition").await;
    f.controller.stop.call_pending.send_replace(true);
    let (close, retired) = f.request("teardown:106").await;
    assert_eq!(speech_stream(&value).get("streamConnectionID"), speech_stream(&retired).get("streamConnectionID"));
    f.setup_reply(&setup, &value).await;
    f.ack(&close, None).await;
    let (end, _) = f.request("modesChanged").await;
    f.ack(&end, None).await;
    assert!(f.commands.try_recv().is_err());
    assert!(!f.input.speech_duck_active());
    assert!(f.data.try_recv(&mut [0; 2048]).is_err());
    f.stopped().await;
}

async fn speech_handoff(fail_first_restore:bool){
    speech_handoff_fixture(Fixture::new().await, fail_first_restore, 1<<15).await;
}
async fn speech_handoff_fixture(mut f: Fixture, fail_first_restore:bool, media_format:i64){
    let aac=media_format==1<<22 || media_format==1<<23;
    let media_type=if aac {102}else{100};
    let media_rate=if media_format==1<<11 || media_format==1<<22 {44100}else{48000};
    let media_setup=format!("setup:{media_type}:media");
    f.source(Kind::Speech);
    let(m,v)=f.request("modesChanged").await;
    let apps=v.get("params").unwrap().get("appStates").unwrap().as_array().unwrap();assert_eq!(apps[0].get("speechMode").and_then(Value::as_int),Some(1));
    f.ack(&m,None).await;
    let reject_106 = crate::aux_setup::speech106(&f.controller.session.info);
    if reject_106 {
        let (setup, value) = f.request("setup:106:speechRecognition").await;
        f.reject(&setup, 415).await;
        let (close, retired) = f.request("teardown:106").await;
        assert_eq!(speech_stream(&value).get("streamConnectionID"), speech_stream(&retired).get("streamConnectionID"));
        assert!(f.commands.try_recv().is_err());
        f.ack(&close, None).await;
    }
    assert_eq!(tokio::time::timeout(Duration::from_secs(1),f.commands.recv()).await.unwrap(),Some("pause"));
    let(m,_)=f.request(&format!("teardown:{media_type}")).await;f.ack(&m,None).await;
    let(m,v)=f.request("setup:100:speechRecognition").await;
    if reject_106 {
        assert!(f.data.try_recv(&mut [0; 2048]).is_err(), "no RTP before fallback acceptance");
        assert!(f.fallback.try_recv().is_err(), "the mixer must not also play the reply");
    }
    f.setup_reply(&m,&v).await;
    let speech_id = v.get("streams").unwrap().as_array().unwrap()[0].get("streamConnectionID").unwrap();
    f.opus_packet(100).await;
    let(m,retire)=f.request("teardown:100").await;
    if reject_106 {
        let mut count = 1;
        let mut packet = [0; 2048];
        while f.data.try_recv(&mut packet).is_ok() {
            assert_eq!(packet[1] & 127, 100);
            count += 1;
        }
        assert!(count <= 5, "100 ms source replayed as {count} packets");
        assert!(!f.input.speech_duck_active());
    }
    assert_eq!(retire.get("streams").unwrap().as_array().unwrap()[0].get("streamConnectionID"), Some(speech_id));
    f.ack(&m,None).await;
    let(m,v)=f.request("modesChanged").await;let apps=v.get("params").unwrap().get("appStates").unwrap().as_array().unwrap();
    assert_eq!(apps[0].get("entity").and_then(Value::as_int),Some(0));assert_eq!(apps[0].get("speechMode").and_then(Value::as_int),Some(-1));f.ack(&m,None).await;
    if fail_first_restore {
        let(m,_)=f.request(&media_setup).await;
        f.peer.write_all(format!("RTSP/1.0 400 Rejected\r\nCSeq: {}\r\nContent-Length: 0\r\n\r\n",m.cseq().unwrap()).as_bytes()).await.unwrap();
    }
    let(m,v)=f.request(&media_setup).await;
    let stream=&v.get("streams").unwrap().as_array().unwrap()[0];
    assert_eq!(stream.get("audioFormat").and_then(Value::as_int),Some(media_format));
    assert_eq!(stream.get("spf").and_then(Value::as_int),Some(if aac {1024}else{352}));
    if aac {assert_eq!(stream.get("sr").and_then(Value::as_int),Some(media_rate));}
    assert!(f.commands.try_recv().is_err(),"media install must wait for SETUP ACK");f.setup_reply(&m,&v).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1),f.commands.recv()).await.unwrap(),Some("install"));
    assert_eq!(f.installed_rate.load(std::sync::atomic::Ordering::Acquire),media_rate as u32);
    assert!(!f.media.borrow().idle());
    f.stopped().await;
    let mut expected=vec!["modesChanged".to_owned(),format!("teardown:{media_type}"),"setup:100:speechRecognition".into(),"teardown:100".into(),"modesChanged".into(),media_setup.clone()];
    if reject_106 { expected.splice(1..1, ["setup:106:speechRecognition".into(), "teardown:106".into()]); }
    if fail_first_restore {expected.push(media_setup);}
    assert_eq!(f.order,expected);
}
#[tokio::test] async fn siri_main_stream_handoff_restores_pcm_only_after_speech_teardown_and_end_ack(){speech_handoff(false).await;}
#[tokio::test] async fn rejected_first_media_restore_retries_without_installing_an_empty_sender(){speech_handoff(true).await;}

fn speech_profile(p: &mut AirplayParams, profile: &str, carwith: bool) {
    p.head_unit_profile=profile.into();
    p.bmw_capabilities=profile.starts_with("bmw_");
    p.id9_screen_bootstrap=profile=="bmw_id9";
    p.nbt_audio_first=profile=="bmw_id6";
    p.mbux_media_compat=profile=="mercedes_mbux";
    p.desktop_receiver=profile=="desktop";
    p.carwith_media_rate=carwith.then(||tokio::sync::watch::channel(None).1);
}
fn fixture_audio_formats(info: &mut Value) -> &mut Vec<Value> {
    let Value::Dict(fields)=info else {panic!("fixture /info dictionary")};
    let (_,Value::Array(rows))=fields.iter_mut().find(|(key,_)|key.as_str()==Some("audioFormats")).unwrap()
        else {panic!("fixture audioFormats array")};
    rows
}

#[tokio::test] async fn declared_speech_preserves_music_and_restores_both_rates_for_every_profile() {
    for profile in ["bmw_id9","bmw_id6","mercedes_mbux","generic","desktop","remote"] {
        for carwith in [false,true] {
            for (codec,media_format) in [(AudioCodec::Pcm,1<<15),(AudioCodec::Pcm441,1<<11),
                (AudioCodec::Aac,1<<23),(AudioCodec::Aac441,1<<22)] {
                let f=Fixture::with_codec(codec, |p,info| {
                    speech_profile(p,profile,carwith);
                    let aac=media_format==1<<22 || media_format==1<<23;
                    if aac {p.audio_codec="aac".into();}
                    {
                        let rows=fixture_audio_formats(info);
                        rows.retain(|row|row.get("audioType").and_then(Value::as_str)!=Some("media"));
                        rows.push(Value::dict(vec![("type",Value::int(if aac {102}else{100})),("audioType",Value::str("media")),("audioOutputFormats",Value::int(media_format))]));
                    }
                }).await;
                // Also exercise a rejected first restore without another RECORD.
                speech_handoff_fixture(f, carwith, media_format).await;
            }
        }
    }
}

#[tokio::test] async fn speech_without_output_capability_stays_mixed_without_pausing_music() {
    for profile in ["bmw_id85","bmw_id9","bmw_id6","mercedes_mbux","generic","desktop"] {
        let mut f=Fixture::with_config(|p,info| {
            speech_profile(p,profile,false);
            {
                let rows=fixture_audio_formats(info);
                rows.retain(|row|row.get("audioType").and_then(Value::as_str)!=Some("speechRecognition"));
            }
        }).await;
        f.input.init(Kind::Speech,16000,1);
        assert_eq!(f.input.push(Kind::Speech,16000,1,&4000i16.to_le_bytes().repeat(1600)),super::Route::Mix);
        assert!(tokio::time::timeout(Duration::from_millis(30),f.peer.read_u8()).await.is_err());
        assert!(f.commands.try_recv().is_err());
        f.stopped().await;
    }
}

#[tokio::test] async fn refused_declared_speech_restores_music_before_returning_pcm_to_mix() {
    for profile in ["bmw_id9","bmw_id6","mercedes_mbux","generic","desktop"] {
        let mut f=Fixture::with_config(|p,_|speech_profile(p,profile,false)).await;
        f.source(Kind::Speech);
        let(m,_)=f.request("modesChanged").await;f.ack(&m,None).await;
        assert_eq!(tokio::time::timeout(Duration::from_secs(1),f.commands.recv()).await.unwrap(),Some("pause"));
        let(m,_)=f.request("teardown:100").await;f.ack(&m,None).await;
        let(m,_)=f.request("setup:100:speechRecognition").await;f.reject(&m,400).await;
        let(m,_)=f.request("teardown:100").await;f.ack(&m,None).await;
        let(m,_)=f.request("modesChanged").await;f.ack(&m,None).await;
        let(m,v)=f.request("setup:100:media").await;
        assert!(f.fallback.try_recv().is_err(),"mix must wait until media is restored");
        f.setup_reply(&m,&v).await;
        assert_eq!(tokio::time::timeout(Duration::from_secs(1),f.commands.recv()).await.unwrap(),Some("install"));
        assert!(matches!(tokio::time::timeout(Duration::from_secs(1),f.fallback.recv()).await.unwrap(),
            Some(crate::engine::SourceEvent::AuxFallback{kind:Kind::Speech,samples,..}) if !samples.is_empty()));
        assert_eq!(f.order.iter().filter(|s|s.as_str()=="setup:100:speechRecognition").count(),1);
        f.stopped().await;
    }
}

fn id9_carwith(params: &mut AirplayParams, _: &mut Value) {
    params.head_unit_profile = "bmw_id9".into();
    params.id9_screen_bootstrap = true;
    params.carwith_media_rate = Some(tokio::sync::watch::channel(None).1);
}

#[tokio::test]
async fn bmw_nav_media_probe_waits_for_teardown_confirmation_and_fires_once() {
    let mut f = Fixture::with_input(AudioCodec::Aac, |params, _| {
        params.request_receiver_stats = true;
    }, Input::new(true, true)).await;
    f.controller.session.control.buffered_ownership.publish(true);
    let kind = Kind::Navigation;
    f.source(kind);
    let (duck, _) = f.request("duckAudio").await;
    f.ack(&duck, None).await;
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    f.opus_packet(101).await;
    let (unduck, _) = f.request("unduckAudio").await;
    f.ack(&unduck, None).await;
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&teardown, Some(Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
        ("type", Value::int(101)), ("status", Value::int(-1)),
    ])]))]))).await;
    assert!(tokio::time::timeout(Duration::from_millis(100), f.commands.recv()).await.is_err());
    let (retry, _) = f.request("teardown:101").await;
    f.ack(&retry, None).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), f.commands.recv()).await.unwrap(), Some("nav diagnostic"));
    let (restore, _) = f.request("unduckAudio").await;
    f.ack(&restore, None).await;
    assert!(tokio::time::timeout(Duration::from_millis(150), f.peer.read_u8()).await.is_err(),
        "the failed TEARDOWN must not schedule a second restore");
    f.stopped().await;
    assert!(f.commands.try_recv().is_err());
}

#[tokio::test]
async fn id85_active_type101_declares_full_route_and_preserves_hud_through_silence() {
    id85_route_with_silence(false).await;
}

#[tokio::test]
async fn id85_navigation_ack_after_quiet_teardown_still_confirms_the_same_route() {
    id85_route_with_silence(true).await;
}

async fn id85_route_with_silence(late_ack: bool) {
    let mut f = Fixture::with_input(AudioCodec::Aac, |p, _| {
        p.carwith_media_rate = Some(watch::channel(Some(48_000)).1);
    }, Input::for_session(true, true)).await;
    let session = f.controller.session.clone();
    let kind = Kind::Navigation;
    f.input.init(kind, 48_000, 1);
    assert_eq!(f.input.push(kind, 48_000, 1, &[0; 1920]), super::Route::Drop);
    assert_eq!(f.input.push(kind, 48_000, 1, &4000i16.to_le_bytes().repeat(960)), super::Route::Independent);
    let (duck, _) = f.request("duckAudio").await;
    f.ack(&duck, None).await;
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    f.opus_packet(101).await;
    assert_eq!(f.input.navigation_output(None, true, &session.resource.modes.lock()), super::NavigationOutput::Independent);

    // Poll with a live type 101. A pending SETUP alone would never trigger a claim.
    let audio = crate::airplay::navigation_audio_for_session(&session.params, false, true,
        session.kinds.contains(&kind), f.input.clone()).unwrap();
    let (route, current) = watch::channel(Some(7));
    let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
    let worker = tokio::spawn({
        let resource = session.resource.clone();
        let shutdown = shutdown.clone();
        async move {
            resource.follow_navigation_route(shutdown, || Some(*current.borrow()),
                |expected, write| (*current.borrow() == expected).then(write), Some(audio)).await;
        }
    });
    let hud = tokio::time::timeout(Duration::from_secs(1), async {
        loop {
            if let Some(token) = session.control.with_hud_lane_grant(7, None, |id| id) { break token; }
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
    }).await.unwrap();
    let (start, body) = f.request("modesChanged").await;
    let check_snapshot = |body: &Value, navigation, owner| {
        let params = body.get("params").unwrap();
        let apps = params.get("appStates").unwrap().as_array().unwrap();
        assert_eq!(apps.len(), 3);
        assert_eq!(apps[2].get("appStateID").and_then(Value::as_int), Some(3));
        assert_eq!(apps[2].get("entity").and_then(Value::as_int), Some(navigation));
        let resources = params.get("resources").unwrap().as_array().unwrap();
        assert_eq!(resources.len(), 2);
        assert_eq!(resources[1].get("resourceID").and_then(Value::as_int), Some(2));
        assert_eq!(resources[1].get("entity").and_then(Value::as_int), Some(owner));
        assert_eq!(resources[1].get("permanentEntity").and_then(Value::as_int), Some(owner));
    };
    check_snapshot(&body, 1, 1);
    assert!(!session.control.confirmed_navigation(7));
    let instrument = |route| session.control.with_instrument_navigation(
        &session.resource.modes.lock(), route, |confirmed| confirmed);
    assert_eq!(instrument(Some(7)), Some(false));
    assert_eq!(instrument(Some(8)), None);
    let confirmed = || tokio::time::timeout(Duration::from_secs(1), async {
        while !session.control.confirmed_navigation(7) { tokio::task::yield_now().await; }
    });
    if !late_ack {
        f.ack(&start, None).await;
        confirmed().await.unwrap();
    }
    // End the announcement with silence only. The map and HUD belong to the route,
    // not to the transient type 101 stream.
    let input = f.input.clone();
    let quiet = tokio::spawn(async move {
        for _ in 0..35 {
            input.push(kind, 48_000, 1, &[0; 1920]);
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
    });
    for command in ["unduckAudio", "teardown:101", "unduckAudio"] {
        let (message, _) = f.request(command).await;
        f.ack(&message, None).await;
    }
    quiet.await.unwrap();
    assert_eq!(session.control.with_hud_lane_grant(7, Some(hud), |_| ()), Some(()));
    if late_ack {
        assert_eq!(f.input.navigation_output(None, true, &session.resource.modes.lock()), super::NavigationOutput::Pending);
        assert!(session.control.has_pending_reply_for_test(start.cseq().unwrap()));
        receiver_takes_call_resources(&f, 1000);
        f.ack(&start, None).await;
        confirmed().await.unwrap();
        assert!(!session.resource.modes.lock().audio_owned());
    }
    assert_eq!(instrument(Some(7)), Some(true));
    if !late_ack { receiver_takes_call_resources(&f, 1000); }
    route.send(None).unwrap();
    let (end, body) = f.request("modesChanged").await;
    check_snapshot(&body, 0, 2);
    f.ack(&end, None).await;
    tokio::time::timeout(Duration::from_secs(1), async {
        while instrument(None) != Some(false) {
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
    }).await.unwrap();
    shutdown.request(false);
    worker.await.unwrap();
    assert!(!session.resource.modes.lock().audio_owned());
    assert!(session.control.with_hud_lane_grant(7, Some(hud), |_| ()).is_none());
    assert_eq!(instrument(Some(7)), None);
    assert_eq!(instrument(None), Some(false));
    assert!(f.received.is_empty() && tokio::time::timeout(Duration::from_millis(80), f.peer.read_u8()).await.is_err());
    f.stopped().await;
}

#[tokio::test]
async fn id85_short_gap_during_setup_preserves_both_words_and_restores_gain() {
    let mut f = Fixture::with_input(AudioCodec::Aac, |_, _| {}, Input::for_session(true, true)).await;
    let kind = Kind::Navigation;
    f.input.init(kind, 48_000, 1);
    f.input.push(kind, 48_000, 1, &1000i16.to_le_bytes().repeat(960));
    let (duck, _) = f.request("duckAudio").await;
    f.ack(&duck, None).await;
    let (setup, body) = f.request("setup:101:default").await;
    let epoch = f.input.navigation_source_epoch();
    f.input.stop(kind);
    f.input.init(kind, 48_000, 1);
    assert_eq!(f.input.push(kind, 48_000, 1, &[0; 1920]), super::Route::Drop);
    f.input.push(kind, 48_000, 1, &2000i16.to_le_bytes().repeat(960));
    assert_eq!(f.input.navigation_source_epoch(), epoch);
    {
        let lane = f.input.lanes[super::index(kind)].lock();
        assert_eq!(lane.samples.front(), Some(&1000));
        assert_eq!(lane.samples.back(), Some(&2000));
    }
    f.setup_reply(&setup, &body).await;
    f.opus_packet(101).await;
    f.opus_packet(101).await;
    f.input.stop(kind);
    for command in ["unduckAudio", "teardown:101", "unduckAudio"] {
        let (message, _) = f.request(command).await;
        f.ack(&message, None).await;
    }
    f.stopped().await;
}

#[tokio::test]
async fn bmw_box_short_gap_resumes_then_zero_fill_restores_before_teardown() {
    let mut f = Fixture::with_input(AudioCodec::Pcm, |_, _| {}, Input::for_session(true, true)).await;
    let kind = Kind::Navigation;
    let pcm = 4000i16.to_le_bytes().repeat(960);
    f.input.init(kind, 48_000, 1);
    assert_eq!(f.input.push(kind, 48_000, 1, &pcm), super::Route::Independent);
    let (duck, _) = f.request("duckAudio").await;
    f.ack(&duck, None).await;
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    let first = retained_navigation_rtp(&f).await;
    f.input.stop(kind);
    f.input.init(kind, 48_000, 1);
    assert_eq!(f.input.push(kind, 48_000, 1, &pcm), super::Route::Independent);
    let next = retained_navigation_rtp(&f).await;
    assert_eq!((next.0, next.2), (first.0.wrapping_add(1), first.2));
    let input = f.input.clone();
    let silence = tokio::spawn(async move {
        for _ in 0..40 {
            input.push(kind, 48_000, 1, &[0; 1920]);
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
    });
    let (restore, _) = f.request("unduckAudio").await;
    f.ack(&restore, None).await;
    let (end, _) = f.request("teardown:101").await;
    f.ack(&end, None).await;
    let (supplemental, _) = f.request("unduckAudio").await;
    f.ack(&supplemental, None).await;
    silence.await.unwrap();
    assert!(tokio::time::timeout(Duration::from_millis(80), f.peer.read_u8()).await.is_err());
    f.stopped().await;
}

#[tokio::test]
async fn bmw_box_lost_navigation_source_retires_written_setup_without_its_reply() {
    let mut f = Fixture::with_input(AudioCodec::Pcm, |_, _| {}, Input::new(true, true)).await;
    let kind = Kind::Navigation;
    f.input.init(kind, 16_000, 1);
    let pcm = 4000i16.to_le_bytes().repeat(320);
    assert_eq!(f.input.push(kind, 16_000, 1, &pcm), super::Route::Independent);
    let (duck, _) = f.request("duckAudio").await;
    f.ack(&duck, None).await;
    let (old_setup, old_body) = f.request("setup:101:default").await;

    f.input.reset_navigation_source();
    assert_eq!(f.input.push(kind, 16_000, 1, &pcm), super::Route::Drop);
    let (restore, _) = f.request("unduckAudio").await;
    f.ack(&restore, None).await;
    let (end, retire) = tokio::time::timeout(Duration::from_millis(700), f.request("teardown:101")).await
        .expect("source loss must restore gain and retire the possible stream");
    assert!(retire.get("streams").unwrap().as_array().unwrap()[0].get("streamConnectionID").is_none());
    f.setup_reply(&old_setup, &old_body).await;
    f.ack(&end, None).await;

    f.source(kind);
    let (duck, _) = f.request("duckAudio").await;
    f.ack(&duck, None).await;
    let (fresh, offer) = f.request("setup:101:default").await;
    assert_ne!(old_setup.cseq(), fresh.cseq());
    f.setup_reply(&fresh, &offer).await;
    f.opus_packet(101).await;
    let (unduck, _) = f.request("unduckAudio").await;
    f.ack(&unduck, None).await;
    let (end, _) = f.request("teardown:101").await;
    f.ack(&end, None).await;
    f.stopped().await;
}

#[tokio::test]
async fn bmw_box_alt_audio_uses_session_uri_and_keeps_the_main_sender() {
    for codec in [AudioCodec::Pcm, AudioCodec::Aac] {
        let mut f = Fixture::with_input(codec, |params, _| {
            params.receiver_id = Some("bt_020000000066".into());
        }, Input::new(codec == AudioCodec::Pcm, true)).await;
        let control = f.controller.session.control.clone();
        control.set_session_uri(crate::rtsp_uri::SessionUri::new("127.0.0.1", 42).unwrap()).unwrap();
        let kind = Kind::Navigation;
        let pcm = 4000i16.to_le_bytes().repeat(320);
        f.input.init(kind, 16000, 1);
        assert!(tokio::time::timeout(Duration::from_millis(35), f.peer.read_u8()).await.is_err());

        let mut stream_id = None;
        assert_eq!(f.input.push(kind, 16000, 1, &pcm), super::Route::Independent);
        for round in 0..2 {
            let (duck, body) = f.request("duckAudio").await;
            let gain = body.get("params").unwrap();
            assert!(matches!(gain.get("durationMs"), Some(Value::Real(100.0))));
            assert!(matches!(gain.get("volume"), Some(Value::Real(-12.0))));
            assert!(f.received.is_empty() && tokio::time::timeout(Duration::from_millis(130), f.peer.read_u8()).await.is_err(),
                "SETUP must wait for the duck reply");
            f.ack(&duck, None).await;
            let (setup, body) = f.request("setup:101:default").await;
            assert_eq!(setup.first_line, "SETUP rtsp://127.0.0.1/42 RTSP/1.0");
            let stream = &body.get("streams").unwrap().as_array().unwrap()[0];
            assert_eq!(stream.as_dict().unwrap().len(), 5);
            assert_eq!(stream.get("audioFormat").and_then(Value::as_int), Some(1 << 30));
            assert_eq!(stream.get("audioLatencyMs").and_then(Value::as_int), Some(80));
            let current_id = stream.get("streamConnectionID").and_then(Value::as_int).unwrap();
            assert_ne!(stream_id.replace(current_id), Some(current_id));
            if round == 0 {
                f.setup_reply(&setup, &body).await;
            } else {
                // A receiver can omit the echo on the next prompt. Do not reuse the previous ID.
                let row = Value::dict(vec![
                    ("type", Value::int(101)),
                    ("dataPort", Value::int(f.data.local_addr().unwrap().port() as i64)),
                    ("controlPort", Value::int(f.sync.local_addr().unwrap().port() as i64)),
                ]);
                f.ack(&setup, Some(Value::dict(vec![("streams", Value::array(vec![row]))]))).await;
            }
            f.opus_packet(101).await;

            f.input.init(kind, 16000, 1);
            assert!(tokio::time::timeout(Duration::from_millis(35), f.peer.read_u8()).await.is_err(),
                "same-format INIT before STOP should keep the existing stream");
            f.input.stop(kind);
            f.input.init(kind, 16000, 1);
            let stopped_at = tokio::time::Instant::now();
            let (unduck, body) = f.request("unduckAudio").await;
            assert!(stopped_at.elapsed() >= super::NAVIGATION_RELEASE_DELAY,
                "an empty INIT must not bypass the short prompt merge window");
            let gain = body.get("params").unwrap();
            assert!(matches!(gain.get("durationMs"), Some(Value::Real(100.0))));
            assert!(matches!(gain.get("volume"), Some(Value::Real(0.2))));
            assert!(f.received.is_empty() && tokio::time::timeout(Duration::from_millis(130), f.peer.read_u8()).await.is_err(),
                "TEARDOWN must wait for the restore reply");
            f.ack(&unduck, None).await;
            let (teardown, body) = f.request("teardown:101").await;
            assert_eq!(teardown.first_line, "TEARDOWN rtsp://127.0.0.1/42 RTSP/1.0");
            let row = &body.get("streams").unwrap().as_array().unwrap()[0];
            assert_eq!(row.get("streamConnectionID").and_then(Value::as_int), (round == 0).then_some(current_id));
            assert_eq!(row.as_dict().unwrap().len(), if round == 0 { 2 } else { 1 });
            if round == 0 {
                // The previous sender has stopped. Drain its final datagram so the next
                // opus_packet call cannot mistake it for output from the new SETUP.
                let mut packet = [0; 2048];
                loop {
                    match f.data.try_recv(&mut packet) {
                        Ok(_) => (),
                        Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => break,
                        Err(error) => panic!("failed to drain previous AltAudio stream: {error}"),
                    }
                }
                assert_eq!(f.input.push(kind, 16000, 1, &pcm), super::Route::Independent);
                assert!(f.received.is_empty() && tokio::time::timeout(Duration::from_millis(35), f.peer.read_u8()).await.is_err(),
                    "the next prompt's PCM must wait for the previous TEARDOWN reply");
            } else {
                assert!(f.received.is_empty() && tokio::time::timeout(Duration::from_millis(150), f.peer.read_u8()).await.is_err(),
                    "the supplemental restore must wait for TEARDOWN confirmation");
            }
            f.ack(&teardown, None).await;
        }
        let (restore, body) = f.request("unduckAudio").await;
        let gain = body.get("params").unwrap();
        assert!(matches!(gain.get("durationMs"), Some(Value::Real(100.0))));
        assert!(matches!(gain.get("volume"), Some(Value::Real(0.2))));
        f.reject(&restore, 500).await;
        assert!(f.received.is_empty() && tokio::time::timeout(Duration::from_millis(300), f.peer.read_u8()).await.is_err(),
            "a rejected supplemental restore must not be retried");
        f.stopped().await;
        assert!(f.commands.try_recv().is_err(), "AltAudio must not pause or replace the main sender");
    }
}

async fn box_navigation_teardown(f: &mut Fixture) -> RtspMessage {
    f.source(Kind::Navigation);
    let (duck, _) = f.request("duckAudio").await;
    f.ack(&duck, None).await;
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    f.opus_packet(101).await;
    let (unduck, _) = f.request("unduckAudio").await;
    f.ack(&unduck, None).await;
    f.request("teardown:101").await.0
}

// These tests expect every 10/20 ms packet, sometimes just one per prompt.
// An overloaded device can legitimately retire a late packet. Step the clock
// while polling loopback IO to test the protocol independent of scheduling.
struct SteppedAudioClock(tokio::task::JoinHandle<()>);

fn stepped_audio_clock() -> SteppedAudioClock {
    tokio::time::pause();
    SteppedAudioClock(tokio::spawn(async {
        loop { tokio::time::advance(Duration::from_millis(1)).await; }
    }))
}

impl Drop for SteppedAudioClock {
    fn drop(&mut self) {
        self.0.abort();
        tokio::time::resume();
    }
}

async fn retained_navigation_rtp(f: &Fixture) -> (u16, u32, u32) {
    let mut packet = [0; 2048];
    let size = tokio::time::timeout(Duration::from_secs(1), f.data.recv(&mut packet)).await.unwrap().unwrap();
    assert!(size > 36);
    assert_eq!(packet[1] & 127, 101);
    (u16::from_be_bytes(packet[2..4].try_into().unwrap()),
        u32::from_be_bytes(packet[4..8].try_into().unwrap()),
        u32::from_be_bytes(packet[8..12].try_into().unwrap()))
}

async fn wait_for_retained_navigation_restore(f: &Fixture) {
    let mut activity = f.input.navigation_playback.subscribe();
    tokio::time::timeout(Duration::from_secs(1), activity.wait_for(|phase| phase.released))
        .await.unwrap().unwrap();
}

#[tokio::test]
async fn navigation_reset_during_second_format_cleanup_fences_late_replies_and_gain() {
    let kind = Kind::Navigation;
    let pcm = 4000i16.to_le_bytes().repeat(1920);
    for pre_duck in [false, true] {
        let mut f = Fixture::with_input(AudioCodec::Pcm, |params, info| {
            if !pre_duck { generic_receiver(params, info); }
            fixture_audio_formats(info)[1] = Value::dict(vec![
                ("type", Value::int(101)), ("audioType", Value::str("default")),
                ("audioOutputFormats", Value::int((1 << 30) | (1 << 14) | (1 << 10)))]);
        }, Input::for_session(false, pre_duck)).await;
        f.input.init(kind, 48000, 1);
        assert_eq!(f.input.push(kind, 48000, 1, &pcm), super::Route::Independent);
        let mut ids = std::collections::HashSet::new();
        let mut old = None;
        for bit in [30, 14, 30] {
            if pre_duck {
                let (duck, _) = f.request("duckAudio").await;
                f.ack(&duck, None).await;
            }
            let (setup, offer) = f.request("setup:101:default").await;
            let row = &offer.get("streams").unwrap().as_array().unwrap()[0];
            assert_eq!(row.get("audioFormat").and_then(Value::as_int), Some(1 << bit));
            assert!(ids.insert(row.get("streamConnectionID").unwrap().as_int().unwrap()));
            if let Some((late_setup, late_offer, late_cleanup)) = old.take() {
                f.setup_reply(&late_setup, &late_offer).await;
                f.ack(&late_cleanup, None).await;
                f.setup_reply(&setup, &offer).await;
                break;
            }
            f.reject(&setup, 415).await;
            if pre_duck {
                let (gain, _) = f.request("unduckAudio").await;
                f.ack(&gain, None).await;
            }
            let (cleanup, _) = f.request("teardown:101").await;
            if bit == 14 {
                f.input.reset_navigation_source();
                f.input.init(kind, 48000, 1);
                assert_eq!(f.input.push(kind, 48000, 1, &pcm), super::Route::Independent);
            }
            f.ack(&cleanup, None).await;
            if bit == 14 { old = Some((setup, offer, cleanup)); }
        }
        if !pre_duck {
            let (duck, _) = f.request("duckAudio").await;
            f.ack(&duck, None).await;
        }
        f.opus_packet(101).await;
        f.input.stop(kind);
        let (gain, _) = f.request("unduckAudio").await;
        f.ack(&gain, None).await;
        if !pre_duck {
            wait_for_retained_navigation_restore(&f).await;
            f.input.end_navigation_route();
        }
        let (end, _) = f.request("teardown:101").await;
        f.ack(&end, None).await;
        if pre_duck {
            let (gain, _) = f.request("unduckAudio").await;
            f.ack(&gain, None).await;
        }
        f.stopped().await;
        assert!(f.commands.try_recv().is_err());
    }
}

#[tokio::test]
async fn navigation_retries_only_declared_formats_then_reuses_pcm_and_restores_music() {
    for order in [vec![32, 14], vec![30, 10], vec![32, 30, 14, 10]] {
        let mask = order.iter().fold(0i64, |mask, bit| mask | (1i64 << bit));
        let mut f = Fixture::with_input(AudioCodec::Pcm, |params, info| {
            generic_receiver(params, info);
            fixture_audio_formats(info)[1] = Value::dict(vec![
                ("type", Value::int(101)), ("audioType", Value::str("default")), ("audioOutputFormats", Value::int(mask))]);
        }, Input::for_session(true, false)).await;
        let mut ids = std::collections::HashSet::new();
        for turn in 0..2 {
            let kind = Kind::Navigation;
            f.input.init(kind, 48000, 1);
            assert_eq!(f.input.push(kind, 48000, 1, &[0; 480]), super::Route::Drop);
            assert_eq!(f.input.push(kind, 48000, 1, &4000i16.to_le_bytes().repeat(240)), super::Route::Independent);
            if turn == 0 {
                for (i, bit) in order.iter().enumerate() {
                    let (setup, offer) = f.request("setup:101:default").await;
                    let stream = &offer.get("streams").unwrap().as_array().unwrap()[0];
                    assert_eq!(stream.get("audioFormat").and_then(Value::as_int), Some(1i64 << bit));
                    assert!(ids.insert(stream.get("streamConnectionID").unwrap().as_int().unwrap()));
                    if i + 1 == order.len() {
                        assert_eq!(stream.get("spf").and_then(Value::as_int), Some(352));
                        f.setup_reply(&setup, &offer).await;
                    } else {
                        f.reject(&setup, 415).await;
                        let (cleanup, _) = f.request("teardown:101").await;
                        f.ack(&cleanup, None).await;
                    }
                }
            }
            let (duck, _) = f.request("duckAudio").await;
            f.ack(&duck, None).await;
            retained_navigation_rtp(&f).await;
            f.input.stop(kind);
            let (restore, _) = f.request("unduckAudio").await;
            f.ack(&restore, None).await;
            wait_for_retained_navigation_restore(&f).await;
        }
        f.input.end_navigation_route();
        let (cleanup, _) = f.request("teardown:101").await;
        f.ack(&cleanup, None).await;
        f.stopped().await;
    }
}

#[tokio::test]
async fn navigation_pcm_reuses_the_stream_and_sends_no_silent_rtp_between_prompts() {
    for mask in [1 << 14, 1 << 10] {
        let mut f = Fixture::with_input(AudioCodec::Pcm, |params, info| {
            generic_receiver(params, info);
            fixture_audio_formats(info)[1] = Value::dict(vec![
                ("type",Value::int(101)), ("audioType",Value::str("default")), ("audioOutputFormats",Value::int(mask))]);
        }, Input::for_session(true, false)).await;
        let kind = Kind::Navigation;
        f.input.init(kind, 48_000, 1);
        assert_eq!(f.input.push(kind, 48_000, 1, &[0; 480]), super::Route::Drop);
        let mut first = None;
        for value in [10_000i16, -4000i16] {
            assert_eq!(f.input.push(kind, 48_000, 1, &value.to_le_bytes().repeat(240)), super::Route::Independent);
            if first.is_none() {
                let (setup, body) = f.request("setup:101:default").await;
                let row = &body.get("streams").unwrap().as_array().unwrap()[0];
                assert_eq!(row.get("audioFormat").and_then(Value::as_int), Some(mask));
                assert_eq!(row.get("spf").and_then(Value::as_int), Some(352));
                f.setup_reply(&setup, &body).await;
            }
            let (duck, _) = f.request("duckAudio").await;
            f.ack(&duck, None).await;
            let packet = retained_navigation_rtp(&f).await;
            if let Some((seq, ts, _)) = first {
                assert_eq!(packet.0, seq + 1);
                assert!(packet.1.wrapping_sub(ts) > 352);
                assert_eq!(packet.1.wrapping_sub(ts) % 352, 0);
            }
            first = Some(packet);
            f.input.stop(kind);
            let (restore, _) = f.request("unduckAudio").await;
            f.ack(&restore, None).await;
            wait_for_retained_navigation_restore(&f).await;
            f.input.init(kind, 48_000, 1);
        }
        f.input.end_navigation_route();
        let (teardown, _) = f.request("teardown:101").await;
        f.ack(&teardown, None).await;
        f.stopped().await;
        assert!(f.commands.try_recv().is_err());
    }
}

#[tokio::test]
async fn independent_navigation_reuses_type101_when_music_resumes_between_prompts() {
    for carwith in [false, true] {
        let input = Input::for_session(carwith, false);
        let mut f = Fixture::with_input(AudioCodec::Pcm, generic_receiver, input).await;
        let kind = Kind::Navigation;
        let pcm = 4000i16.to_le_bytes().repeat(960);
        f.input.init(kind, 48_000, 1);
        assert_eq!(f.input.push(kind, 48_000, 1, &pcm), super::Route::Independent);
        let (setup, body) = f.request("setup:101:default").await;
        f.setup_reply(&setup, &body).await;
        let (duck, _) = f.request("duckAudio").await;
        f.ack(&duck, None).await;
        let _clock = stepped_audio_clock();
        let first = retained_navigation_rtp(&f).await;

        f.input.stop(kind);
        assert!(tokio::time::timeout(Duration::from_millis(120), f.peer.read_u8()).await.is_err());
        f.input.init(kind, 48_000, 1);
        assert_eq!(f.input.push(kind, 48_000, 1, &pcm), super::Route::Independent);
        let second = retained_navigation_rtp(&f).await;
        assert_eq!(second.0, first.0.wrapping_add(1));
        assert_eq!(second.2, first.2);
        assert!(tokio::time::timeout(Duration::from_millis(220), f.peer.read_u8()).await.is_err());

        f.input.stop(kind);
        f.input.init(kind, 48_000, 1); // INIT alone must not extend the old duck.
        assert!(f.input.without_aux_audio(&f.controller.allocated, || ()).is_none());
        assert!(tokio::time::timeout(Duration::from_millis(240), f.peer.read_u8()).await.is_err());
        let (restore, _) = f.request("unduckAudio").await;
        f.ack(&restore, None).await;
        wait_for_retained_navigation_restore(&f).await;
        assert_eq!(f.input.without_aux_audio(&f.controller.allocated, || ()), Some(()));
        assert!(tokio::time::timeout(Duration::from_millis(120), f.peer.read_u8()).await.is_err());

        assert_eq!(f.input.push(kind, 48_000, 1, &pcm), super::Route::Independent);
        let (duck, _) = f.request("duckAudio").await;
        f.ack(&duck, None).await;
        let third = retained_navigation_rtp(&f).await;
        assert_eq!(third.0, second.0.wrapping_add(1), "idle navigation must not send silent RTP");
        assert!(third.1.wrapping_sub(second.1) > 9_600, "the retained RTP clock must span the gap");
        assert_eq!(third.2, second.2);
        f.input.stop(kind);
        let (restore, _) = f.request("unduckAudio").await;
        f.ack(&restore, None).await;
        wait_for_retained_navigation_restore(&f).await;
        f.input.end_navigation_route();
        let (teardown, _) = f.request("teardown:101").await;
        f.ack(&teardown, None).await;
        assert_eq!(f.input.push(kind, 48_000, 1, &pcm), super::Route::Drop);
        f.stopped().await;
        assert!(f.commands.try_recv().is_err());
    }
}

#[tokio::test]
async fn route_end_before_first_init_drains_final_prompt_and_retires_type101() {
    let mut f = Fixture::with_input(AudioCodec::Aac, generic_receiver, Input::for_session(true, false)).await;
    f.input.end_navigation_route();
    start_retained_navigation(&mut f, 48_000).await;
    f.input.stop(Kind::Navigation);
    let (restore, _) = f.request("unduckAudio").await;
    f.ack(&restore, None).await;
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&teardown, None).await;
    f.stopped().await;
}

#[tokio::test]
async fn missing_navigation_stop_releases_gain_while_carwith_sends_zero_pcm() {
    let mut f = Fixture::with_input(AudioCodec::Pcm, generic_receiver, Input::for_session(true, false)).await;
    let _clock = stepped_audio_clock();
    let id = start_retained_navigation(&mut f, 48_000).await;
    let input = f.input.clone();
    let silence = tokio::spawn(async move {
        loop {
            let _ = input.push(Kind::Navigation, 48_000, 1, &[0; 1920]);
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
    });
    let (restore, _) = f.request("unduckAudio").await;
    f.ack(&restore, None).await;
    wait_for_retained_navigation_restore(&f).await;
    assert_eq!(f.input.without_aux_audio(&f.controller.allocated, || ()), Some(()));
    assert!(tokio::time::timeout(Duration::from_millis(100), f.peer.read_u8()).await.is_err(),
        "continued zero PCM must not reacquire gain or close type 101");
    silence.abort();
    let _ = silence.await;
    let control = f.controller.session.control.clone();
    let writer = control.hold_writer_for_test().await;
    let mut packet = [0; 2048];
    while f.data.try_recv(&mut packet).is_ok() {}
    assert_eq!(f.input.push(Kind::Navigation, 48_000, 1, &4000i16.to_le_bytes().repeat(960)), super::Route::Independent);
    assert!(f.input.without_aux_audio(&f.controller.allocated, || ()).is_none());
    assert!(tokio::time::timeout(Duration::from_millis(65), f.data.recv(&mut packet)).await.is_err(),
        "an idle type 101 must not consume the next word before its replacement duck");
    drop(writer);
    let (duck, _) = f.request("duckAudio").await;
    assert_eq!(f.input.navigation_gain_scope().map(|scope| scope.stream), Some(id));
    f.ack(&duck, None).await;
    f.opus_packet(101).await;
    f.input.stop(Kind::Navigation);
    let (restore, _) = f.request("unduckAudio").await;
    f.ack(&restore, None).await;
    wait_for_retained_navigation_restore(&f).await;
    f.input.end_navigation_route();
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&teardown, None).await;
    f.stopped().await;
}

#[tokio::test]
async fn navigation_route_exit_releases_duck_and_serializes_the_next_route() {
    let mut f = Fixture::with_input(AudioCodec::Aac, generic_receiver, Input::for_session(true, false)).await;
    let old_id = start_retained_navigation(&mut f, 48_000).await;

    f.input.end_navigation_route();
    let kind = Kind::Navigation;
    let pcm = 4000i16.to_le_bytes().repeat(960);
    assert_eq!(f.input.push(kind, 48_000, 1, &pcm), super::Route::Independent);
    f.input.stop(kind);
    assert_eq!(f.input.push(kind, 48_000, 1, &pcm), super::Route::Drop);
    f.opus_packet(101).await;
    let (restore, _) = f.request("unduckAudio").await;
    f.ack(&restore, None).await;
    let (teardown, _) = f.request("teardown:101").await;

    f.input.begin_navigation_route();
    assert_eq!(f.input.push(kind, 48_000, 1, &pcm), super::Route::Independent);
    assert!(tokio::time::timeout(Duration::from_millis(100), f.peer.read_u8()).await.is_err());
    f.ack(&teardown, None).await;

    let (setup, body) = f.request("setup:101:default").await;
    let stream = &body.get("streams").unwrap().as_array().unwrap()[0];
    assert_ne!(stream.get("streamConnectionID").and_then(Value::as_int), Some(old_id));
    f.setup_reply(&setup, &body).await;
    let (duck, _) = f.request("duckAudio").await;
    f.ack(&duck, None).await;
    f.opus_packet(101).await;
    f.input.stop(kind);
    let (restore, _) = f.request("unduckAudio").await;
    f.ack(&restore, None).await;
    wait_for_retained_navigation_restore(&f).await;
    assert!(tokio::time::timeout(Duration::from_millis(100), f.peer.read_u8()).await.is_err(),
        "a new route must retain its idle type 101");
    f.input.end_navigation_route();
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&teardown, None).await;
    f.stopped().await;
    assert!(f.commands.try_recv().is_err());
}

#[tokio::test]
async fn independent_navigation_cancels_queued_restore_and_fences_call_audio() {
    let kind = Kind::Navigation;
    let pcm = 4000i16.to_le_bytes().repeat(960);
    let mut f = Fixture::with_input(AudioCodec::Pcm, |params, _| {
        params.head_unit_profile = "generic".into();
    }, Input::for_session(true, false)).await;
    f.input.init(kind, 48_000, 1);
    assert_eq!(f.input.push(kind, 48_000, 1, &pcm), super::Route::Independent);
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    let (duck, _) = f.request("duckAudio").await;
    f.ack(&duck, None).await;
    let _clock = stepped_audio_clock();
    f.opus_packet(101).await;

    let control = f.controller.session.control.clone();
    let writer = control.hold_writer_for_test().await;
    f.input.stop(kind);
    tokio::time::sleep(Duration::from_millis(340)).await;
    // Some 9241 sources send the next same-format PCM without another INIT.
    assert_eq!(f.input.push(kind, 48_000, 1, &pcm), super::Route::Independent);
    drop(writer);
    f.opus_packet(101).await;
    assert!(tokio::time::timeout(Duration::from_millis(70), f.peer.read_u8()).await.is_err());

    f.controller.session.resource.modes.lock().set_phone_entity(2);
    f.input.stop(kind);
    assert!(tokio::time::timeout(Duration::from_millis(400), f.peer.read_u8()).await.is_err());
    f.controller.session.resource.modes.lock().set_phone_entity(0);
    let (restore, _) = f.request("unduckAudio").await;
    f.ack(&restore, None).await;
    wait_for_retained_navigation_restore(&f).await;

    f.input.reset_navigation_source();
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&teardown, None).await;
    f.stopped().await;
}

#[tokio::test]
async fn retained_navigation_restore_stays_with_its_original_rtsp_session() {
    let configure = |params: &mut AirplayParams, _: &mut Value| {
        params.receiver_id = Some("bt_020000000068".into());
        params.head_unit_profile = "generic".into();
    };
    let mut old = Fixture::with_input(AudioCodec::Aac, configure, Input::for_session(true, false)).await;
    let kind = Kind::Navigation;
    old.source(kind); // A trailing STOP is already queued while SETUP is in progress.
    let (setup, body) = old.request("setup:101:default").await;
    old.setup_reply(&setup, &body).await;
    let (duck, _) = old.request("duckAudio").await;
    old.ack(&duck, None).await;
    old.opus_packet(101).await;
    old.controller.session.control.close();

    let mut new = Fixture::with_input(AudioCodec::Aac, configure, Input::for_session(true, false)).await;
    assert!(tokio::time::timeout(Duration::from_millis(330), new.peer.read_u8()).await.is_err());
    new.source(kind);
    let (setup, body) = new.request("setup:101:default").await;
    new.setup_reply(&setup, &body).await;
    let (duck, _) = new.request("duckAudio").await;
    new.ack(&duck, None).await;
    new.opus_packet(101).await;
    let (restore, _) = new.request("unduckAudio").await;
    new.ack(&restore, None).await;
    wait_for_retained_navigation_restore(&new).await;
    assert!(!matches!(tokio::time::timeout(Duration::from_millis(20), old.peer.read_u8()).await, Ok(Ok(_))));
    new.input.reset_navigation_source();
    let (teardown, _) = new.request("teardown:101").await;
    new.ack(&teardown, None).await;
    new.stopped().await;
}

async fn start_retained_navigation(f: &mut Fixture, rate: u32) -> i64 {
    let kind = Kind::Navigation;
    f.input.init(kind, rate, 1);
    assert_eq!(f.input.push(kind, rate, 1, &4000i16.to_le_bytes().repeat(rate as usize / 50)), super::Route::Independent);
    let (setup, body) = f.request("setup:101:default").await;
    let id = body.get("streams").unwrap().as_array().unwrap()[0].get("streamConnectionID").unwrap().as_int().unwrap();
    f.setup_reply(&setup, &body).await;
    let (duck, _) = f.request("duckAudio").await;
    f.ack(&duck, None).await;
    f.opus_packet(101).await;
    id
}

#[tokio::test]
async fn self_drawn_navigation_zero_tail_restores_phone_music_and_reuses_type101() {
    let mut f = Fixture::with_input(AudioCodec::Pcm, generic_receiver, Input::for_session(false, false)).await;
    let session = &f.controller.session;
    {
        let mut modes = session.resource.modes.lock();
        let (generation, requested) = modes.audio_claim(true).unwrap();
        assert!(modes.commit_audio_claim(generation, &requested));
    }
    session.control.buffered_ownership.publish_with_gate(&session.resource.owned, true);
    let kind = Kind::Navigation;
    let sound = 800i16.to_le_bytes().repeat(1920);
    let silence = [0; 3840];
    f.input.init(kind, 48_000, 2);
    assert_eq!(f.input.push(kind, 48_000, 2, &silence), super::Route::Drop);
    assert!(f.input.navigation_gain_scope().is_none());
    f.input.push(kind, 48_000, 2, &sound);
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    f.opus_packet(101).await;
    let scope = f.input.navigation_gain_scope().unwrap();
    assert!(scope.local_duck);
    // No STOP yet. The source may continue writing digital silence indefinitely.
    for _ in 0..25 {
        f.input.push(kind, 48_000, 2, &silence);
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
    tokio::time::timeout(Duration::from_millis(500), wait_for_retained_navigation_restore(&f)).await.unwrap();
    assert!(f.input.navigation_gain_scope().is_none());
    f.input.stop(kind);
    f.input.init(kind, 48_000, 2);
    assert_eq!(f.input.push(kind, 48_000, 2, &silence), super::Route::Drop);
    assert!(f.input.navigation_gain_scope().is_none());
    f.input.push(kind, 48_000, 2, &sound);
    tokio::time::timeout(Duration::from_secs(1), async {
        while f.input.navigation_gain_scope().is_none() { tokio::task::yield_now().await; }
    }).await.unwrap();
    let next = f.input.navigation_gain_scope().unwrap();
    assert!(next.local_duck);
    assert_eq!(next.stream, scope.stream);
    f.input.stop(kind);
    wait_for_retained_navigation_restore(&f).await;
    f.input.end_navigation_route();
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&teardown, None).await;
    f.stopped().await;
}

#[tokio::test]
async fn retained_navigation_selects_gain_owner_on_the_same_stream() {
    let mut f = Fixture::with_input(AudioCodec::Aac, generic_receiver, Input::for_session(true, false)).await;
    let session = &f.controller.session;
    {
        let mut modes = session.resource.modes.lock();
        let (generation, requested) = modes.audio_claim(true).unwrap();
        assert!(modes.commit_audio_claim(generation, &requested));
    }
    session.control.buffered_ownership.publish_with_gate(&session.resource.owned, true);
    let kind = Kind::Navigation;
    let pcm = 4000i16.to_le_bytes().repeat(960);
    f.input.init(kind, 48_000, 1);
    f.input.push(kind, 48_000, 1, &pcm);
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    f.opus_packet(101).await;
    assert!(f.input.navigation_gain_scope().is_some_and(|scope| scope.local_duck));
    assert!(tokio::time::timeout(Duration::from_millis(75), f.peer.read_u8()).await.is_err());

    receiver_changes_call_resources(&f, vec![Value::dict(vec![
        ("resourceID", Value::int(2)), ("transferType", Value::int(1)), ("transferPriority", Value::int(500)),
        ("takeConstraint", Value::int(100)), ("borrowConstraint", Value::int(100)),
    ])]);
    let (duck, _) = f.request("duckAudio").await;
    assert!(!f.input.navigation_gain_scope().is_some_and(|scope| scope.local_duck));
    f.ack(&duck, None).await;
    receiver_changes_call_resources(&f, vec![Value::dict(vec![
        ("resourceID", Value::int(2)), ("transferType", Value::int(2)),
    ])]);
    let (restore, _) = f.request("unduckAudio").await;
    assert!(f.input.navigation_gain_scope().is_some_and(|scope| scope.local_duck));
    f.ack(&restore, None).await;
    f.input.stop(kind);
    wait_for_retained_navigation_restore(&f).await;
    assert!(!f.input.navigation_gain_scope().is_some_and(|scope| scope.local_duck));
    f.input.end_navigation_route();
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&teardown, None).await;
    f.stopped().await;
}

#[tokio::test]
async fn retained_navigation_falls_back_when_the_second_duck_is_rejected() {
    let mut f = Fixture::with_input(AudioCodec::Aac, generic_receiver, Input::for_session(true, false)).await;
    start_retained_navigation(&mut f, 48_000).await;
    let kind = Kind::Navigation;
    f.input.stop(kind);
    let (restore, _) = f.request("unduckAudio").await;
    f.ack(&restore, None).await;
    wait_for_retained_navigation_restore(&f).await;
    let pcm = 4000i16.to_le_bytes().repeat(24_000);
    f.input.init(kind, 48_000, 1);
    f.input.push(kind, 48_000, 1, &pcm);
    let (duck, _) = f.request("duckAudio").await;
    f.reject(&duck, 403).await;
    let (restore, _) = f.request("unduckAudio").await;
    f.ack(&restore, None).await;
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&teardown, None).await;
    assert!(tokio::time::timeout(Duration::from_secs(1), f.fallback.recv()).await.unwrap().is_some());
    assert_eq!(f.input.push(kind, 48_000, 1, &pcm), super::Route::Mix);
    f.stopped().await;
}

#[tokio::test]
async fn winplay_retained_opus_keeps_contiguous_rtp_between_prompts() {
    let kind = Kind::Navigation;
    let mut f = Fixture::with_input(AudioCodec::Pcm, |params, info| {
        generic_receiver(params, info);
        let formats = info.get("audioFormats").unwrap().clone();
        *info = Value::dict(vec![("audioFormats", formats), ("name", Value::str("Desktop PC")),
            ("model", Value::str("WinPlay")), ("manufacturer", Value::str("Roylyl"))]);
    }, Input::for_session(false, false)).await;
    start_retained_navigation(&mut f, 48_000).await;
    let mut previous = retained_navigation_rtp(&f).await;
    f.input.stop(kind);
    let (restore, _) = f.request("unduckAudio").await;
    f.ack(&restore, None).await;
    wait_for_retained_navigation_restore(&f).await;
    let stop = f.controller.stop.clone();
    let call = stop.main_transition.lock().await;
    f.controller.session.resource.modes.lock().set_phone_entity(1);
    // The same Opus clock survives both the release window and the call.
    for _ in 0..24 {
        let next = retained_navigation_rtp(&f).await;
        assert_eq!(next.0, previous.0.wrapping_add(1));
        assert_eq!(next.1.wrapping_sub(previous.1), 960);
        assert_eq!(next.2, previous.2);
        previous = next;
    }
    f.controller.session.resource.modes.lock().set_phone_entity(0);
    drop(call);
    f.input.init(kind, 48_000, 1);
    assert_eq!(f.input.push(kind, 48_000, 1, &4000i16.to_le_bytes().repeat(960)), super::Route::Independent);
    let (duck, _) = f.request("duckAudio").await;
    f.ack(&duck, None).await;
    let next = retained_navigation_rtp(&f).await;
    assert_eq!(next.0, previous.0.wrapping_add(1));
    assert_eq!(next.1.wrapping_sub(previous.1), 960);
    f.input.stop(kind);
    let (restore, _) = f.request("unduckAudio").await;
    f.ack(&restore, None).await;
    wait_for_retained_navigation_restore(&f).await;
    f.input.reset_navigation_source();
    let (end, _) = f.request("teardown:101").await;
    f.ack(&end, None).await;
    f.stopped().await;
}

#[tokio::test]
async fn retained_navigation_waits_for_new_duck_on_wire_after_an_old_restore_was_written() {
    let mut f = Fixture::with_input(AudioCodec::Pcm, generic_receiver, Input::for_session(false, false)).await;
    f.peer.set_nodelay(true).unwrap();
    // Both prompts contain just one packet. A delayed scheduler tick could
    // otherwise retire it before we can observe the ordering of gain and RTP.
    let _clock = stepped_audio_clock();
    let kind = Kind::Navigation;
    start_retained_navigation(&mut f, 48_000).await;
    f.input.stop(kind);
    let (old_restore, _) = f.request("unduckAudio").await;
    let control = f.controller.session.control.clone();
    let writer = control.hold_writer_for_test().await;
    f.input.init(kind, 48_000, 1);
    assert_eq!(f.input.push(kind, 48_000, 1, &4000i16.to_le_bytes().repeat(960)), super::Route::Independent);
    let mut packet = [0; 2048];
    assert!(tokio::time::timeout(Duration::from_millis(65), f.data.recv(&mut packet)).await.is_err(),
        "new PCM must wait for replacement duck if old unduck was already written");
    drop(writer);
    let (new_duck, _) = f.request("duckAudio").await;
    f.opus_packet(101).await;
    f.ack(&old_restore, None).await;
    f.ack(&new_duck, None).await;
    f.input.stop(kind);
    let (restore, _) = f.request("unduckAudio").await;
    f.ack(&restore, None).await;
    wait_for_retained_navigation_restore(&f).await;
    f.input.reset_navigation_source();
    let (end, _) = f.request("teardown:101").await;
    f.ack(&end, None).await;
    f.stopped().await;
}

#[tokio::test]
async fn retained_navigation_rejects_other_stream_ack_when_switching_format() {
    let mut f = Fixture::with_input(AudioCodec::Pcm, |p, _| {
        p.head_unit_profile = "generic".into();
    }, Input::for_session(true, false)).await;
    let kind = Kind::Navigation;
    let old_id = start_retained_navigation(&mut f, 48_000).await;
    f.input.stop(kind);
    let (gain, _) = f.request("unduckAudio").await;
    f.ack(&gain, None).await;
    wait_for_retained_navigation_restore(&f).await;

    f.input.init(kind, 16_000, 1);
    assert_eq!(f.input.push(kind, 16_000, 1, &4000i16.to_le_bytes().repeat(320)), super::Route::Independent);
    let (end, retire) = f.request("teardown:101").await;
    let retired_id = |body: &Value| body.get("streams").unwrap().as_array().unwrap()[0]
        .get("streamConnectionID").and_then(Value::as_int);
    assert_eq!(retired_id(&retire), Some(old_id));
    f.ack(&end, Some(Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
        ("type", Value::int(100)), ("status", Value::int(0)),
    ])]))]))).await;
    let (retry, retire) = f.request("teardown:101").await;
    assert_eq!(retired_id(&retire), Some(old_id));
    f.ack(&retry, None).await;
    let (setup, body) = f.request("setup:101:default").await;
    let new_id = body.get("streams").unwrap().as_array().unwrap()[0].get("streamConnectionID").unwrap().as_int().unwrap();
    assert_ne!(new_id, old_id);
    f.setup_reply(&setup, &body).await;
    let (duck, _) = f.request("duckAudio").await;
    f.ack(&duck, None).await;
    f.opus_packet(101).await;
    f.input.stop(kind);
    let (restore, _) = f.request("unduckAudio").await;
    f.ack(&restore, None).await;
    wait_for_retained_navigation_restore(&f).await;
    f.input.reset_navigation_source();
    let (end, retire) = f.request("teardown:101").await;
    assert_eq!(retired_id(&retire), Some(new_id));
    f.ack(&end, None).await;
    f.stopped().await;
}

#[tokio::test]
async fn retained_navigation_retires_during_call_and_defers_old_gain_until_after_it() {
    // ID9 retains type 101 and reports post-call recovery. ID8.5 retires AltAudio.
    let mut f = Fixture::with_input(AudioCodec::Aac, |params, _| {
        params.head_unit_profile = "bmw_id9".into();
    }, Input::for_session(false, false)).await;
    let kind = Kind::Navigation;
    let previous = start_retained_navigation(&mut f, 48_000).await;
    f.input.stop(kind);
    let session = f.controller.session.clone();
    let (events, mut recovery) = mpsc::channel(4);
    assert!(session.control.nav_recovery_feedback.set(events).is_ok());
    let stop = f.controller.stop.clone();
    let call_transition = stop.main_transition.lock().await;
    session.resource.modes.lock().set_phone_entity(1);
    f.input.reset_navigation_source();
    let (end, _) = f.request("teardown:101").await;
    f.ack(&end, None).await;
    f.input.init(kind, 48_000, 1);
    assert_eq!(f.input.push(kind, 48_000, 1, &4000i16.to_le_bytes().repeat(960)), super::Route::Independent);
    assert!(tokio::time::timeout(Duration::from_millis(120), f.peer.read_u8()).await.is_err());
    session.resource.modes.lock().set_phone_entity(0);
    drop(call_transition);
    let (restore, _) = f.request("unduckAudio").await;
    f.ack(&restore, None).await;
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    let (duck, _) = f.request("duckAudio").await;
    f.ack(&duck, None).await;
    let (_, timestamp, _) = retained_navigation_rtp(&f).await;
    let event = tokio::time::timeout(Duration::from_secs(1), recovery.recv()).await.unwrap().unwrap();
    assert_ne!(event.current.stream, previous);
    assert_eq!(event.current.rtp, timestamp);
    assert_eq!(event.lifecycle(), "rebuilt");
    assert_eq!(event.rtp_delta(), None);
    f.input.stop(kind);
    let (restore, _) = f.request("unduckAudio").await;
    f.ack(&restore, None).await;
    wait_for_retained_navigation_restore(&f).await;
    assert!(recovery.try_recv().is_err());
    f.input.reset_navigation_source();
    let (end, _) = f.request("teardown:101").await;
    f.ack(&end, None).await;
    f.stopped().await;
}

#[tokio::test]
async fn retained_navigation_retires_failed_restore_and_reopens_for_fresh_pcm() {
    let mut f = Fixture::with_input(AudioCodec::Pcm, |p, _| {
        p.head_unit_profile = "generic".into();
    }, Input::for_session(true, false)).await;
    let kind = Kind::Navigation;
    let old_id = start_retained_navigation(&mut f, 48_000).await;
    f.input.stop(kind);
    for _ in 0..2 {
        let (restore, _) = f.request("unduckAudio").await;
        f.reject(&restore, 500).await;
    }
    let (cleanup_gain, _) = f.request("unduckAudio").await;
    f.ack(&cleanup_gain, None).await;
    let (end, _) = f.request("teardown:101").await;
    f.ack(&end, None).await;
    let new_id = start_retained_navigation(&mut f, 48_000).await;
    assert_ne!(old_id, new_id);
    f.input.stop(kind);
    let (restore, _) = f.request("unduckAudio").await;
    f.ack(&restore, None).await;
    wait_for_retained_navigation_restore(&f).await;
    f.input.reset_navigation_source();
    let (end, _) = f.request("teardown:101").await;
    f.ack(&end, None).await;
    f.stopped().await;
}

#[tokio::test]
async fn bmw_box_supplemental_restore_ack_does_not_block_the_next_prompt() {
    let mut f = Fixture::with_input(AudioCodec::Aac, |_, _| {}, Input::new(true, true)).await;
    let teardown = box_navigation_teardown(&mut f).await;
    f.ack(&teardown, None).await;
    let (old_restore, _) = f.request("unduckAudio").await;

    f.source(Kind::Navigation);
    let (duck, _) = tokio::time::timeout(Duration::from_millis(500), f.request("duckAudio")).await
        .expect("the next prompt cannot wait for an old supplemental restore reply");
    f.ack(&old_restore, None).await;
    f.ack(&duck, None).await;
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    f.opus_packet(101).await;
    let (before_teardown, _) = f.request("unduckAudio").await;
    f.ack(&before_teardown, None).await;
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&teardown, None).await;
    let (new_restore, _) = f.request("unduckAudio").await;
    assert_ne!(new_restore.cseq(), old_restore.cseq());
    f.ack(&new_restore, None).await;
    f.stopped().await;
}

#[tokio::test]
async fn bmw_box_supplemental_restore_is_withdrawn_after_call_and_reconnect() {
    let configure = |params: &mut AirplayParams, _: &mut Value| {
        params.receiver_id = Some("bt_020000000067".into());
    };
    let mut old = Fixture::with_input(AudioCodec::Pcm, configure, Input::new(true, true)).await;
    let teardown = box_navigation_teardown(&mut old).await;
    // A full call cycle before the OK must invalidate the old restore even though the phone is idle again.
    {
        let mut modes = old.controller.session.resource.modes.lock();
        modes.set_phone_entity(2);
        modes.set_phone_entity(0);
    }
    old.ack(&teardown, None).await;
    assert!(tokio::time::timeout(Duration::from_millis(200), old.peer.read_u8()).await.is_err());

    let teardown = box_navigation_teardown(&mut old).await;
    old.ack(&teardown, None).await;
    assert!(tokio::time::timeout(Duration::from_millis(20), old.peer.read_u8()).await.is_err());
    old.controller.session.control.close();
    let mut fresh = Fixture::with_input(AudioCodec::Pcm, configure, Input::new(true, true)).await;
    let session = fresh.controller.session.clone();
    let restore = crate::aux_setup::VolumeRestore::for_session(&session.params, Kind::Navigation, None);
    restore.recover_on_reconnect(&session.control, &session.resource.modes).await;
    assert!(!matches!(tokio::time::timeout(Duration::from_millis(160), old.peer.read_u8()).await, Ok(Ok(_))));
    assert!(tokio::time::timeout(Duration::from_millis(35), fresh.peer.read_u8()).await.is_err());

    let teardown = box_navigation_teardown(&mut fresh).await;
    fresh.ack(&teardown, None).await;
    let (restore, _) = fresh.request("unduckAudio").await;
    fresh.ack(&restore, None).await;
    fresh.stopped().await;
}

#[tokio::test]
async fn bmw_box_alt_audio_requires_the_setting_and_declared_output() {
    for enabled in [false, true] {
        let mut f = Fixture::with_input(AudioCodec::Pcm, |params, info| {
            params.independent_navigation_audio = enabled;
            if enabled {
                *info = Value::dict(vec![("audioFormats", Value::array(vec![Value::dict(vec![
                    ("type", Value::int(101)), ("audioType", Value::str("default")),
                    ("audioInputFormats", Value::int(1 << 30)),
                ])]))]);
            }
        }, Input::for_session(true, enabled)).await;
        assert!(!f.controller.session.box_navigation);
        f.input.init(Kind::Navigation, 16000, 1);
        assert_eq!(f.input.push(Kind::Navigation, 16000, 1, &4000i16.to_le_bytes().repeat(320)), super::Route::Mix);
        assert!(tokio::time::timeout(Duration::from_millis(35), f.peer.read_u8()).await.is_err());
        f.stopped().await;
    }
}

#[tokio::test]
async fn carwith_repeat_init_keeps_the_active_navigation_stream() {
    let mut f = Fixture::carwith().await;
    let kind = Kind::Navigation;
    let pcm = 4000i16.to_le_bytes().repeat(320);
    f.input.init(kind, 16000, 1);
    assert_eq!(f.input.push(kind, 16000, 1, &pcm), super::Route::Independent);
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    f.opus_packet(101).await;

    f.input.init(kind, 16000, 1);
    assert_eq!(f.input.push(kind, 16000, 1, &pcm), super::Route::Independent);
    assert!(tokio::time::timeout(Duration::from_millis(60), f.peer.read_u8()).await.is_err(),
        "a same-format INIT must leave the first stream open");

    f.input.stop(kind);
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&teardown, None).await;
    let (restore, _) = f.request("unduckAudio").await;
    f.ack(&restore, None).await;
    f.stopped().await;
    assert!(f.commands.try_recv().is_err());
}

#[tokio::test]
async fn carwith_stop_with_prompt_pcm_reuses_navigation_past_the_wait_window() {
    let mut f = Fixture::carwith().await;
    let kind = Kind::Navigation;
    let pcm = 4000i16.to_le_bytes().repeat(320);
    f.input.init(kind, 16000, 1);
    assert_eq!(f.input.push(kind, 16000, 1, &pcm), super::Route::Independent);
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    f.opus_packet(101).await;

    f.input.stop(kind);
    f.input.init(kind, 16000, 1);
    assert!(tokio::time::timeout(Duration::from_millis(60), f.peer.read_u8()).await.is_err(),
        "the first stream must wait for the new prompt to deliver PCM");
    assert_eq!(f.input.push(kind, 16000, 1, &pcm), super::Route::Independent);
    assert!(tokio::time::timeout(Duration::from_millis(210), f.peer.read_u8()).await.is_err(),
        "accepted PCM must cancel the pending teardown");
    f.opus_packet(101).await;

    f.input.stop(kind);
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&teardown, None).await;
    let (restore, _) = f.request("unduckAudio").await;
    f.ack(&restore, None).await;
    f.stopped().await;
    assert!(f.commands.try_recv().is_err());
}

#[tokio::test]
async fn carwith_stop_with_init_only_restores_volume_and_late_pcm_opens_a_new_stream() {
    // Exercise the non-retained compatibility path separately from for_session below.
    let mut f = Fixture::carwith().await;
    let kind = Kind::Navigation;
    let pcm = 4000i16.to_le_bytes().repeat(320);
    f.input.init(kind, 16000, 1);
    assert_eq!(f.input.push(kind, 16000, 1, &pcm), super::Route::Independent);
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    f.opus_packet(101).await;

    let (teardown, _) = carwith_release_after_repeated_init(&mut f, 16_000, "teardown:101").await;
    f.ack(&teardown, None).await;
    let (restore, _) = f.request("unduckAudio").await;
    f.ack(&restore, None).await;
    assert_eq!(f.input.push(kind, 16000, 1, &pcm), super::Route::Independent);
    let (next, next_body) = f.request("setup:101:default").await;
    let stream_id = |body: &Value| body.get("streams").unwrap().as_array().unwrap()[0]
        .get("streamConnectionID").and_then(Value::as_int).unwrap();
    assert_ne!(stream_id(&body), stream_id(&next_body));
    f.setup_reply(&next, &next_body).await;
    f.opus_packet(101).await;
    f.input.stop(kind);
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&teardown, None).await;
    let (restore, _) = f.request("unduckAudio").await;
    f.ack(&restore, None).await;
    f.stopped().await;
}

// The compatibility and ID8.5 holds start when the last sample drains. A
// retained stream schedules gain restoration at STOP. Check the original
// deadline directly, independently of the host scheduler and RTSP read time.
async fn carwith_release_after_repeated_init(f: &mut Fixture, rate: u32, expected: &str) -> (RtspMessage, Value) {
    let _clock = stepped_audio_clock();
    let kind = Kind::Navigation;
    let input = &f.input;
    let retained = input.retain_navigation;
    let filters_silence = retained || input.box_navigation;
    let hold = if filters_silence { super::NAVIGATION_RELEASE_DELAY } else { super::CARWITH_NAVIGATION_HOLD };
    let release_at = || {
        if retained { input.navigation_playback.borrow().release_at }
        else { input.lanes[super::index(kind)].lock().navigation_stop.as_ref().and_then(|s| s.deadline) }
    };
    let stopped = tokio::time::Instant::now();
    input.stop(kind);
    input.init(kind, rate, 1);
    let silence = vec![0; if filters_silence { rate as usize / 50 * 2 } else { 0 }];
    let mut original = None;
    for _ in 0..3 {
        assert!(tokio::time::timeout(hold / 4, f.peer.read_u8()).await.is_err());
        let deadline = release_at().expect("STOP must arm release once the tail drains");
        assert_eq!(deadline, *original.get_or_insert(deadline));
        input.init(kind, rate, 1);
        assert_eq!(input.push(kind, rate, 1, &silence), super::Route::Drop);
        assert_eq!(release_at(), Some(deadline), "INIT without speech must not renew the hold");
    }
    let deadline = original.unwrap();
    assert!(deadline >= stopped + hold && deadline <= stopped + hold + Duration::from_millis(40));
    let message = tokio::time::timeout_at(deadline + Duration::from_millis(60), f.request(expected))
        .await.expect("release must follow the original deadline");
    assert!(tokio::time::Instant::now() >= deadline, "preserve the short pause between words");
    message
}

#[tokio::test]
async fn carwith_repeated_init_and_zero_pcm_restore_gain_on_the_retained_stream() {
    let mut f = Fixture::with_input(AudioCodec::Pcm, |params, info| {
        generic_receiver(params, info);
        params.carwith_media_rate = Some(watch::channel(Some(48_000)).1);
    }, Input::for_session(true, false)).await;
    let kind = Kind::Navigation;
    let pcm = 4000i16.to_le_bytes().repeat(960);
    f.input.init(kind, 48_000, 1);
    assert_eq!(f.input.push(kind, 48_000, 1, &pcm), super::Route::Independent);
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    let (duck, _) = f.request("duckAudio").await;
    f.ack(&duck, None).await;
    let first = retained_navigation_rtp(&f).await;
    let (restore, _) = carwith_release_after_repeated_init(&mut f, 48_000, "unduckAudio").await;
    f.ack(&restore, None).await;
    wait_for_retained_navigation_restore(&f).await;
    assert_eq!(f.input.push(kind, 48_000, 1, &pcm), super::Route::Independent);
    let (duck, _) = f.request("duckAudio").await;
    f.ack(&duck, None).await;
    let next = retained_navigation_rtp(&f).await;
    assert_eq!((next.0, next.2), (first.0.wrapping_add(1), first.2));
    f.input.stop(kind);
    let (restore, _) = f.request("unduckAudio").await;
    f.ack(&restore, None).await;
    wait_for_retained_navigation_restore(&f).await;
    f.input.end_navigation_route();
    let (end, _) = f.request("teardown:101").await;
    f.ack(&end, None).await;
    f.stopped().await;
}

#[tokio::test]
async fn id85_carwith_repeated_init_and_zero_pcm_restore_gain_before_teardown() {
    let mut f = Fixture::with_input(AudioCodec::Pcm, |params, _| {
        params.carwith_media_rate = Some(watch::channel(Some(48_000)).1);
    }, Input::for_session(true, true)).await;
    let kind = Kind::Navigation;
    f.input.init(kind, 48_000, 1);
    assert_eq!(f.input.push(kind, 48_000, 1, &4000i16.to_le_bytes().repeat(960)), super::Route::Independent);
    let (duck, _) = f.request("duckAudio").await;
    f.ack(&duck, None).await;
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    f.opus_packet(101).await;
    let (restore, _) = carwith_release_after_repeated_init(&mut f, 48_000, "unduckAudio").await;
    f.ack(&restore, None).await;
    let (end, _) = f.request("teardown:101").await;
    f.ack(&end, None).await;
    let (supplemental, _) = f.request("unduckAudio").await;
    f.ack(&supplemental, None).await;
    f.stopped().await;
}

#[tokio::test]
async fn carwith_stop_cannot_bridge_a_source_reset_or_format_change() {
    for reset in [true, false] {
        let mut f = Fixture::carwith().await;
        let kind = Kind::Navigation;
        let pcm = 4000i16.to_le_bytes().repeat(320);
        f.input.init(kind, 16000, 1);
        assert_eq!(f.input.push(kind, 16000, 1, &pcm), super::Route::Independent);
        let (setup, body) = f.request("setup:101:default").await;
        f.setup_reply(&setup, &body).await;
        f.opus_packet(101).await;

        f.input.stop(kind);
        f.input.init(kind, 16000, 1);
        assert!(tokio::time::timeout(Duration::from_millis(45), f.peer.read_u8()).await.is_err());
        let rate = if reset {
            f.input.reset_navigation_source();
            assert_eq!(f.input.push(kind, 16000, 1, &pcm), super::Route::Drop);
            16000
        } else {
            assert_eq!(f.input.push(kind, 24000, 1, &pcm), super::Route::Drop);
            24000
        };
        f.input.init(kind, rate, 1);
        let (teardown, _) = f.request("teardown:101").await;
        f.ack(&teardown, None).await;
        let (restore, _) = f.request("unduckAudio").await;
        f.ack(&restore, None).await;

        assert_eq!(f.input.push(kind, rate, 1, &pcm), super::Route::Independent);
        let (next, next_body) = f.request("setup:101:default").await;
        f.setup_reply(&next, &next_body).await;
        f.opus_packet(101).await;
        f.input.stop(kind);
        let (teardown, _) = f.request("teardown:101").await;
        f.ack(&teardown, None).await;
        let (restore, _) = f.request("unduckAudio").await;
        f.ack(&restore, None).await;
        f.stopped().await;
        assert_eq!(f.order, ["setup:101:default", "teardown:101", "unduckAudio",
            "setup:101:default", "teardown:101", "unduckAudio"]);
    }
}

#[tokio::test] async fn navigation_uses_current_output_capability_for_every_profile_and_source() {
    let mut f = Fixture::with_config(|p, info| {
        id9_carwith(p, info);
        let kinds = crate::airplay::independent_audio_kinds;
        assert_eq!(kinds(p, info), &[Kind::Speech,Kind::Navigation]);
        for (typ, label, field, mask) in [(100,"default","audioOutputFormats",1<<30),
            (101,"media","audioOutputFormats",1<<30),(101,"default","audioInputFormats",1<<30),
            (101,"default","audioOutputFormats",1<<29)] {
            let entry = Value::dict(vec![("type",Value::int(typ)),("audioType",Value::str(label)),(field,Value::int(mask))]);
            assert!(kinds(p,&Value::dict(vec![("audioFormats",Value::array(vec![entry]))])).is_empty());
        }
        p.carwith_media_rate = None;
        assert_eq!(kinds(p, info), &[Kind::Speech,Kind::Navigation]);
        for profile in ["bmw_id9", "bmw_id6", "mercedes_mbux", "generic", "motorcycle_generic", "desktop"] {
            for carwith in [false, true] {
                p.head_unit_profile = profile.into();
                p.bmw_capabilities = profile.starts_with("bmw_");
                p.nbt_audio_first = profile == "bmw_id6";
                p.id9_screen_bootstrap = profile == "bmw_id9";
                p.desktop_receiver = profile == "desktop";
                p.carwith_media_rate = carwith.then(|| tokio::sync::watch::channel(None).1);
                assert_eq!(kinds(p, info), &[Kind::Speech,Kind::Navigation], "profile={profile} carwith={carwith}");
                assert!(kinds(p, &Value::dict(vec![])).is_empty());
            }
        }
    }).await;
    f.stopped().await;
}

#[tokio::test]
async fn id85_receiver_mixer_ducks_owned_media_without_replacing_main() {
    for codec in [AudioCodec::Aac, AudioCodec::Pcm] {
        let mut f = Fixture::with_input(codec, |_, _| {}, Input::bmw_receiver_mixer()).await;
        f.source(Kind::Navigation);
        let (setup, body) = f.request("setup:101:default").await;
        f.setup_reply(&setup, &body).await;
        let (duck, params) = f.request("duckAudio").await;
        assert_eq!(params.get("params").unwrap().get("volume"), Some(&Value::real(-12.0)));
        f.ack(&duck, None).await;
        f.opus_packet(101).await;
        assert!(f.input.bmw_prompt_active(crate::timing::monotonic_nanos()));
        assert!(!f.input.bmw_prompt_active(crate::timing::monotonic_nanos() + 500_000_000));
        let (release, _) = f.request("unduckAudio").await;
        f.ack(&release, None).await;
        let (close, _) = f.request("teardown:101").await;
        f.ack(&close, None).await;
        let (restore, _) = f.request("unduckAudio").await;
        f.ack(&restore, None).await;
        f.stopped().await;
        assert!(f.commands.try_recv().is_err());
    }
}

#[tokio::test] async fn id85_phone_media_plays_independent_guidance_without_ducking_the_receiver() {
    for (codec, diplay) in [(AudioCodec::Pcm, false), (AudioCodec::BufferedAac, false), (AudioCodec::Aac, true)] {
        let mut f = Fixture::with_codec(codec, |_, info| {
            if diplay {
                let Value::Dict(fields) = info else { unreachable!() };
                fields.push((Value::str("name"), Value::str("DiPlay")));
            }
        }).await;
        f.source(Kind::Navigation);
        let (setup, body) = f.request("setup:101:default").await;
        f.setup_reply(&setup, &body).await;
        f.opus_packet(101).await;
        let (teardown, _) = f.request("teardown:101").await;
        f.ack(&teardown, None).await;
        let mut expected = vec!["setup:101:default", "teardown:101"];
        if codec != AudioCodec::BufferedAac {
            let (restore, _) = f.request("unduckAudio").await;
            f.ack(&restore, None).await;
            expected.push("unduckAudio");
        }
        f.stopped().await;
        assert!(f.commands.try_recv().is_err());
        assert_eq!(f.order, expected);
    }
}

#[tokio::test]
async fn id85_realtime_aac_next_prompt_starts_while_previous_unduck_ack_is_outstanding() {
    let mut f = Fixture::with_codec(AudioCodec::Aac, |_, _| {}).await;
    f.source(Kind::Navigation);
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    f.opus_packet(101).await;
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&teardown, None).await;
    let (restore, _) = f.request("unduckAudio").await;

    f.source(Kind::Navigation);
    let (setup, body) = tokio::time::timeout(Duration::from_millis(500), f.request("setup:101:default"))
        .await.expect("a missing compatibility ACK must not hold the next guidance prompt");
    f.setup_reply(&setup, &body).await;
    f.opus_packet(101).await;
    f.ack(&restore, None).await;
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&teardown, None).await;
    let (restore, _) = f.request("unduckAudio").await;
    f.ack(&restore, None).await;
    f.stopped().await;
}

#[tokio::test]
async fn realtime_navigation_init_without_pcm_does_not_abandon_volume_restore() {
    for codec in [AudioCodec::Pcm, AudioCodec::Aac] {
        let mut f = Fixture::with_codec(codec, |p, _| {
            p.receiver_id = Some(format!("bt_02000000{:04X}", 0xD0 + codec.stream_type()));
        }).await;
        f.source(Kind::Navigation);
        let (setup, body) = f.request("setup:101:default").await;
        f.setup_reply(&setup, &body).await;
        f.opus_packet(101).await;
        let (teardown, _) = f.request("teardown:101").await;
        let control = f.controller.session.control.clone();
        let writer = control.hold_writer_for_test().await;
        f.ack(&teardown, None).await;
        tokio::time::sleep(Duration::from_millis(160)).await;
        // CarWith may announce another prompt without delivering any audio.
        for _ in 0..3 { f.input.init(Kind::Navigation, 16000, 1); }
        f.input.stop(Kind::Navigation);
        drop(writer);
        let (restore, _) = f.request("unduckAudio").await;
        f.ack(&restore, None).await;
        assert!(f.commands.try_recv().is_err());
        f.stopped().await;
        assert_eq!(f.order, ["setup:101:default", "teardown:101", "unduckAudio"]);
    }
}

#[tokio::test]
async fn realtime_navigation_discarded_successor_pcm_does_not_abandon_volume_restore() {
    for codec in [AudioCodec::Pcm, AudioCodec::Aac] {
        let mut f = Fixture::with_codec(codec, |p, _| {
            p.receiver_id = Some(format!("bt_02000000{:04X}", 0x200 + codec.stream_type()));
        }).await;
        f.source(Kind::Navigation);
        let (setup, body) = f.request("setup:101:default").await;
        f.setup_reply(&setup, &body).await;
        f.opus_packet(101).await;
        let (teardown, _) = f.request("teardown:101").await;
        let control = f.controller.session.control.clone();
        let writer = control.hold_writer_for_test().await;
        f.ack(&teardown, None).await;
        tokio::time::sleep(Duration::from_millis(160)).await;
        // B queues PCM, then C discards it before the lane can negotiate B.
        f.source(Kind::Navigation);
        f.input.init(Kind::Navigation, 16000, 1);
        f.input.stop(Kind::Navigation);
        drop(writer);
        let (restore, _) = f.request("unduckAudio").await;
        f.ack(&restore, None).await;
        assert!(tokio::time::timeout(Duration::from_millis(350), f.peer.read_u8()).await.is_err());
        f.stopped().await;
        assert_eq!(f.order, ["setup:101:default", "teardown:101", "unduckAudio"]);
    }
}

#[tokio::test]
async fn realtime_navigation_failed_restore_retries_without_reopening_overlay() {
    for codec in [AudioCodec::Pcm, AudioCodec::Aac] {
        let mut f = Fixture::with_codec(codec, |p, _| {
            p.receiver_id = Some(format!("bt_02000000{:04X}", 0xE0 + codec.stream_type()));
        }).await;
        f.source(Kind::Navigation);
        let (setup, body) = f.request("setup:101:default").await;
        f.setup_reply(&setup, &body).await;
        f.opus_packet(101).await;
        let (teardown, _) = f.request("teardown:101").await;
        f.ack(&teardown, None).await;
        let (restore, _) = f.request("unduckAudio").await;
        f.reject(&restore, 503).await;
        let (retry, _) = f.request("unduckAudio").await;
        f.ack(&retry, None).await;
        assert!(tokio::time::timeout(Duration::from_millis(350), f.peer.read_u8()).await.is_err());
        assert!(f.commands.try_recv().is_err());
        f.stopped().await;
        assert_eq!(f.order, ["setup:101:default", "teardown:101", "unduckAudio", "unduckAudio"]);
    }
}

#[tokio::test]
async fn realtime_navigation_restore_retry_yields_to_new_pcm_or_a_call() {
    for codec in [AudioCodec::Pcm, AudioCodec::Aac] {
        for next_prompt in [false, true] {
            let mut f = Fixture::with_codec(codec, |p, _| {
                p.receiver_id = Some(format!("bt_02000000{:04X}", 0xF0 + codec.stream_type() * 2 + i64::from(next_prompt)));
            }).await;
            f.source(Kind::Navigation);
            let (setup, body) = f.request("setup:101:default").await;
            f.setup_reply(&setup, &body).await;
            f.opus_packet(101).await;
            let (teardown, _) = f.request("teardown:101").await;
            f.ack(&teardown, None).await;
            let (restore, _) = f.request("unduckAudio").await;
            let control = f.controller.session.control.clone();
            let writer = control.hold_writer_for_test().await;
            f.reject(&restore, 503).await;
            if !next_prompt { f.controller.session.resource.modes.lock().set_phone_entity(2); }
            // Make a retry wait for the RTSP writer, like a busy control plane.
            tokio::time::sleep(Duration::from_millis(350)).await;
            if next_prompt { f.source(Kind::Navigation); }
            drop(writer);
            if next_prompt {
                let (setup, body) = f.request("setup:101:default").await;
                f.setup_reply(&setup, &body).await;
                f.opus_packet(101).await;
                let (teardown, _) = f.request("teardown:101").await;
                f.ack(&teardown, None).await;
            } else {
                assert!(tokio::time::timeout(Duration::from_millis(250), f.peer.read_u8()).await.is_err());
                f.controller.session.resource.modes.lock().set_phone_entity(0);
            }
            let (restore, _) = f.request("unduckAudio").await;
            f.ack(&restore, None).await;
            assert!(tokio::time::timeout(Duration::from_millis(350), f.peer.read_u8()).await.is_err());
            f.stopped().await;
        }
    }
}

#[tokio::test]
async fn realtime_navigation_restore_retries_are_bounded() {
    let mut f = Fixture::with_config(|p, _| p.receiver_id = Some("bt_0200000001F0".into())).await;
    f.source(Kind::Navigation);
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    f.opus_packet(101).await;
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&teardown, None).await;
    for _ in 0..3 {
        let (restore, _) = f.request("unduckAudio").await;
        f.reject(&restore, 503).await;
    }
    assert!(tokio::time::timeout(Duration::from_millis(1250), f.peer.read_u8()).await.is_err());
    f.stopped().await;
}

#[tokio::test]
async fn mgu55_realtime_media_next_prompt_supersedes_unwritten_unduck() {
    for codec in [AudioCodec::Aac, AudioCodec::Pcm] {
        let mut f = Fixture::with_codec(codec, |_, info| {
            let Value::Dict(fields) = info else { unreachable!() };
            fields.push((Value::str("model"), Value::str("MGU-55")));
        }).await;
        f.source(Kind::Navigation);
        let (setup, body) = f.request("setup:101:default").await;
        f.setup_reply(&setup, &body).await;
        f.opus_packet(101).await;
        let (teardown, _) = f.request("teardown:101").await;
        let control = f.controller.session.control.clone();
        let writer = control.hold_writer_for_test().await;
        f.ack(&teardown, None).await;
        // Keep the first byte queued beyond the receiver's overlay settle interval.
        tokio::time::sleep(Duration::from_millis(160)).await;
        f.source(Kind::Navigation);
        drop(writer);
        let (setup, body) = f.request("setup:101:default").await;
        f.setup_reply(&setup, &body).await;
        f.opus_packet(101).await;
        let (teardown, _) = f.request("teardown:101").await;
        f.ack(&teardown, None).await;
        let (restore, _) = f.request("unduckAudio").await;
        f.ack(&restore, None).await;
        f.stopped().await;
    }
}

#[tokio::test]
async fn id85_realtime_aac_native_take_invalidates_retired_prompt_restore() {
    let mut f = Fixture::with_codec(AudioCodec::Aac, |_, _| {}).await;
    for release in [true, false] {
        f.source(Kind::Navigation);
        let (setup, body) = f.request("setup:101:default").await;
        f.setup_reply(&setup, &body).await;
        f.opus_packet(101).await;
        let (teardown, _) = f.request("teardown:101").await;
        let set_navigation = |taken| Value::dict(vec![("appStates", Value::array(vec![Value::dict(vec![
            ("appStateID", Value::int(3)), ("state", Value::Bool(taken)),
        ])]))]);
        {
            let mut modes = f.controller.session.resource.modes.lock();
            assert!(modes.change(&set_navigation(true)));
            if release { assert!(modes.change(&set_navigation(false))); }
        }
        f.ack(&teardown, None).await;
        assert!(tokio::time::timeout(Duration::from_millis(300), f.peer.read_u8()).await.is_err(),
            "retired guidance must not restore volume after a completed native take");
    }
    f.stopped().await;
}

#[tokio::test]
async fn mgu55_realtime_media_restores_gain_only_after_the_navigation_overlay_releases() {
    for codec in [AudioCodec::Aac, AudioCodec::Pcm] {
        let mut f = Fixture::with_codec(codec, |_, info| {
            let Value::Dict(fields) = info else { unreachable!() };
            fields.push((Value::str("model"), Value::str("MGU-55")));
        }).await;
        for call_state_after_teardown in [None, Some(2), Some(0)] {
            f.source(Kind::Navigation);
            let (setup, body) = f.request("setup:101:default").await;
            f.setup_reply(&setup, &body).await;
            f.opus_packet(101).await;
            let (teardown, _) = f.request("teardown:101").await;
            f.ack(&teardown, None).await;
            if let Some(phone_entity) = call_state_after_teardown {
                let mut modes = f.controller.session.resource.modes.lock();
                modes.set_phone_entity(2);
                modes.set_phone_entity(phone_entity);
            }
            assert!(tokio::time::timeout(Duration::from_millis(55), f.peer.read_u8()).await.is_err());
            if call_state_after_teardown.is_some() {
                assert!(tokio::time::timeout(Duration::from_millis(170), f.peer.read_u8()).await.is_err());
                f.controller.session.resource.modes.lock().set_phone_entity(0);
            } else {
                let (restore, _) = f.request("unduckAudio").await;
                f.ack(&restore, None).await;
            }
        }
        assert!(f.commands.try_recv().is_err());
        f.stopped().await;
    }
}

#[tokio::test] async fn id85_live_navigation_tracks_main_ownership_in_both_directions() {
    let mut f = Fixture::new().await;
    f.input.init(Kind::Navigation, 48000, 2);
    f.input.push(Kind::Navigation, 48000, 2, &4000i16.to_le_bytes().repeat(19200));
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    f.opus_packet(101).await;
    f.controller.session.resource.modes.lock().set_phone_entity(2);
    receiver_changes_call_resources(&f, vec![Value::dict(vec![
        ("resourceID", Value::int(2)), ("transferType", Value::int(3)),
        ("transferPriority", Value::int(500)), ("unborrowConstraint", Value::int(100)),
    ])]);
    assert!(tokio::time::timeout(Duration::from_millis(220), f.peer.read_u8()).await.is_err(),
        "native call gain must stay under the receiver's control");
    f.controller.session.resource.modes.lock().set_phone_entity(0);
    let (duck, _) = f.request("duckAudio").await;
    // Guidance RTP continues while the receiver is processing the command.
    let mut packet = [0; 2048];
    while f.data.try_recv(&mut packet).is_ok() {}
    f.opus_packet(101).await;
    f.ack(&duck, None).await;
    receiver_changes_call_resources(&f, vec![Value::dict(vec![
        ("resourceID", Value::int(2)), ("transferType", Value::int(4)),
    ])]);
    let (unduck, _) = f.request("unduckAudio").await;
    f.ack(&unduck, None).await;
    f.input.stop(Kind::Navigation);
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&teardown, None).await;
    let (restore, _) = f.request("unduckAudio").await;
    f.ack(&restore, None).await;
    f.stopped().await;
}

#[tokio::test] async fn id85_navigation_confirms_volume_restore_after_teardown_and_retries_only_restore() {
    let mut f = Fixture::with_config(|params, _| params.receiver_id = Some("bt_0200000000A5".into())).await;
    receiver_takes_call_resources(&f, 100);
    f.source(Kind::Navigation);
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    let (duck, _) = f.request("duckAudio").await;
    f.ack(&duck, None).await;
    f.opus_packet(101).await;
    let (before, _) = f.request("unduckAudio").await;
    f.ack(&before, None).await;
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&teardown, None).await;
    assert!(tokio::time::timeout(Duration::from_millis(60), f.peer.read_u8()).await.is_err(),
        "PCM restore must give the head unit time to release the navigation overlay");
    let (after, _) = f.request("unduckAudio").await;
    f.source(Kind::Navigation);
    // Reject within the 100 ms grace. A scheduled 75 ms sleep can overshoot
    // and legitimately let the next prompt supersede this pending restore.
    assert!(f.received.is_empty());
    f.reject(&after, 500).await;
    let (retry, _) = f.request("unduckAudio").await;
    f.ack(&retry, None).await;
    let (next_setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&next_setup, &body).await;
    let (next_duck, _) = f.request("duckAudio").await;
    f.ack(&next_duck, None).await;
    f.opus_packet(101).await;
    let (before, _) = f.request("unduckAudio").await;
    f.ack(&before, None).await;
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&teardown, None).await;
    let (after, _) = f.request("unduckAudio").await;
    f.ack(&after, None).await;
    assert!(f.commands.try_recv().is_err());
    f.stopped().await;
    assert_eq!(f.order, ["setup:101:default", "duckAudio", "unduckAudio", "teardown:101", "unduckAudio", "unduckAudio",
        "setup:101:default", "duckAudio", "unduckAudio", "teardown:101", "unduckAudio"]);
}

#[tokio::test] async fn id85_main_audio_returns_before_initial_duck() {
    let mut f = Fixture::new().await;
    receiver_changes_call_resources(&f, vec![Value::dict(vec![
        ("resourceID", Value::int(2)), ("transferType", Value::int(3)),
        ("transferPriority", Value::int(500)), ("unborrowConstraint", Value::int(100)),
    ])]);
    f.source(Kind::Navigation);
    let (old_setup, old_body) = f.request("setup:101:default").await;
    receiver_changes_call_resources(&f, vec![Value::dict(vec![
        ("resourceID", Value::int(2)), ("transferType", Value::int(4)),
    ])]);
    f.setup_reply(&old_setup, &old_body).await;
    let (end, _) = f.request("teardown:101").await;
    f.ack(&end, None).await;
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    f.opus_packet(101).await;
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&teardown, None).await;
    f.stopped().await;
    assert!(f.commands.try_recv().is_err());
}

#[tokio::test] async fn id9_navigation_waits_for_pcm_then_restores_music_volume() {
    let mut f = Fixture::with_config(|p,info| {
        id9_carwith(p,info);
        // This navigation test also checks speech mixing without a declaration.
        fixture_audio_formats(info).retain(|row|row.get("audioType").and_then(Value::as_str)!=Some("speechRecognition"));
    }).await;
    f.input.init(Kind::Speech,16000,1);
    assert_eq!(f.input.push(Kind::Speech,16000,1,&[1;640]),super::Route::Mix);
    f.input.init(Kind::Navigation,16000,1);
    let mut wire = [0; 512];
    let read = tokio::time::timeout(Duration::from_millis(80), f.peer.read(&mut wire)).await;
    assert!(read.is_err(), "unexpected RTSP bytes before navigation PCM: {read:?} {:?}", String::from_utf8_lossy(&wire));
    navigation_duck_cycle(f).await;
}

fn generic_receiver(params: &mut AirplayParams, _: &mut Value) {
    params.head_unit_profile = "generic".into();
    params.bmw_capabilities = false;
    params.carwith_media_rate = None;
}

#[tokio::test] async fn generic_self_drawn_navigation_preserves_media_and_restores_volume() {
    navigation_duck_cycle(Fixture::with_config(generic_receiver).await).await;
}

#[tokio::test] async fn generic_navigation_without_declared_output_stays_in_media_mix() {
    let mut f = Fixture::with_config(|p, info| {
        generic_receiver(p, info);
        *info = Value::dict(vec![]);
    }).await;
    f.input.init(Kind::Navigation, 48000, 2);
    assert_eq!(f.input.push(Kind::Navigation, 48000, 2, &3000i16.to_le_bytes().repeat(1920)), super::Route::Mix);
    assert!(f.fallback.try_recv().is_err(), "unsupported input already belongs to the media mix");
    f.stopped().await;
}

#[tokio::test] async fn id9_self_drawn_navigation_uses_independent_output() {
    navigation_duck_cycle(Fixture::with_config(|p, info| {
        id9_carwith(p, info);
        p.carwith_media_rate = None;
    }).await).await;
}

async fn navigation_duck_cycle(mut f: Fixture) {
    f.source(Kind::Navigation);
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    let(m,v)=f.request("duckAudio").await;
    assert_eq!(v.get("params").unwrap().get("volume"),Some(&Value::real(-12.0)));
    f.ack(&m,None).await;
    f.opus_packet(101).await;
    let(m,v)=f.request("unduckAudio").await;
    assert_eq!(v.get("params").unwrap().get("volume"),Some(&Value::real(0.2)));
    f.ack(&m,None).await;
    let(m,_)=f.request("teardown:101").await;assert!(f.media.borrow().idle());f.ack(&m,None).await;
    f.stopped().await;assert!(f.commands.try_recv().is_err());
    assert_eq!(f.order,["setup:101:default","duckAudio","unduckAudio","teardown:101"]);
}

#[tokio::test]
async fn navigation_teardown_does_not_wait_for_volume_ack_on_any_profile() {
    for (profile, codec) in [("generic", AudioCodec::Pcm), ("bmw_id9", AudioCodec::Aac),
        ("mercedes_mbux", AudioCodec::Aac), ("bmw_id85", AudioCodec::Pcm)] {
        let mut f = Fixture::with_codec(codec, |params, _| params.head_unit_profile = profile.into()).await;
        if profile == "bmw_id85" { receiver_takes_call_resources(&f, 100); }
        f.source(Kind::Navigation);
        let (setup, body) = f.request("setup:101:default").await;
        f.setup_reply(&setup, &body).await;
        let (duck, _) = f.request("duckAudio").await;
        f.ack(&duck, None).await;
        f.opus_packet(101).await;
        let (before, _) = f.request("unduckAudio").await;
        let (teardown, _) = tokio::time::timeout(Duration::from_millis(700), f.request("teardown:101"))
            .await.expect("the ordered teardown must follow the written unduck even without its ACK");
        f.ack(&before, None).await;
        f.ack(&teardown, None).await;
        if profile == "bmw_id85" {
            let (after, _) = f.request("unduckAudio").await;
            f.ack(&after, None).await;
        }
        f.stopped().await;
    }
}

#[tokio::test]
async fn finishing_navigation_releases_an_outstanding_handoff_ack() {
    for codec in [AudioCodec::Pcm, AudioCodec::Aac] {
        let mut f = Fixture::with_codec(codec, |_, _| {}).await;
        f.input.init(Kind::Navigation, 48000, 2);
        f.input.push(Kind::Navigation, 48000, 2, &4000i16.to_le_bytes().repeat(9600));
        let (setup, body) = f.request("setup:101:default").await;
        f.setup_reply(&setup, &body).await;
        f.opus_packet(101).await;
        receiver_changes_call_resources(&f, vec![Value::dict(vec![
            ("resourceID", Value::int(2)), ("transferType", Value::int(3)),
            ("transferPriority", Value::int(500)), ("unborrowConstraint", Value::int(100)),
        ])]);
        let (_missing_ack, _) = f.request("duckAudio").await;
        f.input.stop(Kind::Navigation);
        let (unduck, _) = tokio::time::timeout(Duration::from_millis(700), f.request("unduckAudio"))
            .await.expect("finishing guidance must release the in-flight gain ACK wait");
        f.ack(&unduck, None).await;
        let (teardown, _) = f.request("teardown:101").await;
        f.ack(&teardown, None).await;
        let (after, _) = f.request("unduckAudio").await;
        f.ack(&after, None).await;
        f.stopped().await;
    }
}

#[tokio::test]
async fn a_new_navigation_prompt_retires_the_previous_setup_and_written_duck() {
    for codec in [AudioCodec::Pcm, AudioCodec::Aac] {
        let mut f = Fixture::with_codec(codec, generic_receiver).await;
        f.source(Kind::Navigation);
        let (setup, body) = f.request("setup:101:default").await;
        f.setup_reply(&setup, &body).await;
        let (old_duck, _) = f.request("duckAudio").await;
        f.source(Kind::Navigation);
        let (restore, _) = tokio::time::timeout(Duration::from_millis(700), f.request("unduckAudio"))
            .await.expect("the retired prompt must restore its written duck without waiting for the old ACK");
        f.ack(&restore, None).await;
        let (end, _) = f.request("teardown:101").await;
        f.ack(&end, None).await;
        let (setup, body) = f.request("setup:101:default").await;
        f.setup_reply(&setup, &body).await;
        let (duck, _) = f.request("duckAudio").await;
        // Flush both replies without waiting for a real TCP delayed ACK.
        f.peer.set_nodelay(true).unwrap();
        {
            let _clock = stepped_audio_clock();
            f.ack(&old_duck, None).await;
            f.ack(&duck, None).await;
            f.opus_packet(101).await;
        }
        let (restore, _) = f.request("unduckAudio").await;
        f.ack(&restore, None).await;
        let (teardown, _) = f.request("teardown:101").await;
        f.ack(&teardown, None).await;
        assert_eq!(f.order.iter().filter(|item| *item == "setup:101:default").count(), 2);
        f.stopped().await;
    }
}

#[tokio::test]
async fn a_written_navigation_duck_cannot_stall_rtp_for_the_full_ack_timeout() {
    let mut f = Fixture::with_config(generic_receiver).await;
    f.source(Kind::Navigation);
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    let (_missing_ack, _) = f.request("duckAudio").await;
    tokio::time::timeout(Duration::from_millis(700), f.opus_packet(101))
        .await.expect("RTP should proceed after the short gain ACK grace");
    let (restore, _) = f.request("unduckAudio").await;
    f.ack(&restore, None).await;
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&teardown, None).await;
    f.stopped().await;
}

#[tokio::test]
async fn duck_refusal_after_setup_prevents_independent_rtp() {
    let mut f = Fixture::with_config(generic_receiver).await;
    f.source(Kind::Navigation);
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    let (duck, _) = f.request("duckAudio").await;
    f.reject(&duck, 403).await;
    let (unduck, _) = f.request("unduckAudio").await;
    f.ack(&unduck, None).await;
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&teardown, None).await;
    assert!(tokio::time::timeout(Duration::from_secs(1), f.fallback.recv()).await.unwrap().is_some());
    assert_eq!(f.data.try_recv(&mut [0; 2048]).unwrap_err().kind(), std::io::ErrorKind::WouldBlock);
    f.stopped().await;
}

#[tokio::test]
async fn late_duck_refusal_retires_the_stream_and_returns_the_remaining_pcm_to_mix() {
    let mut f = Fixture::with_input(AudioCodec::Aac, generic_receiver, Input::for_session(true, false)).await;
    let kind = Kind::Navigation;
    f.input.init(kind, 48_000, 1);
    let pcm = 4000i16.to_le_bytes().repeat(24_000);
    assert_eq!(f.input.push(kind, 48_000, 1, &pcm), super::Route::Independent);
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    let (duck, _) = f.request("duckAudio").await;
    f.opus_packet(101).await;
    f.reject(&duck, 403).await;
    let (unduck, _) = f.request("unduckAudio").await;
    f.ack(&unduck, None).await;
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&teardown, None).await;
    assert!(tokio::time::timeout(Duration::from_secs(1), f.fallback.recv()).await.unwrap().is_some());
    assert_eq!(f.input.push(kind, 48_000, 1, &pcm), super::Route::Mix);
    f.stopped().await;
}

#[tokio::test]
async fn teardown_ack_does_not_discard_the_successful_unduck_ack() {
    let mut f = Fixture::with_config(generic_receiver).await;
    f.source(Kind::Navigation);
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    let (duck, _) = f.request("duckAudio").await;
    f.ack(&duck, None).await;
    f.opus_packet(101).await;
    let (unduck, _) = f.request("unduckAudio").await;
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&teardown, None).await;
    tokio::time::sleep(Duration::from_millis(25)).await;
    f.ack(&unduck, None).await;
    f.source(Kind::Navigation);
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    let (duck, _) = f.request("duckAudio").await;
    f.ack(&duck, None).await;
    f.opus_packet(101).await;
    let (unduck, _) = f.request("unduckAudio").await;
    f.ack(&unduck, None).await;
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&teardown, None).await;
    f.stopped().await;
}

#[tokio::test]
async fn deferred_navigation_volume_waits_for_post_call_media_install() {
    let _guard = CALL_AUDIO_TESTS.lock().await;
    let mut f = telephony_fixture().await;
    f.source(Kind::Navigation);
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    f.opus_packet(101).await;
    let (navigation_teardown, _) = f.request("teardown:101").await;

    let token = call_audio_token().await;
    let (offered, mut phone) = tokio::net::UnixStream::pair().unwrap();
    assert!(crate::call_audio::offer(token, 17, 24_000, offered.into_std().unwrap()));
    let (pause, _) = f.request("teardown:100").await;
    f.ack(&pause, None).await;
    let (call, body) = f.request("setup:100:telephony").await;
    f.setup_reply(&call, &body).await;
    let (state, _) = f.request("modesChanged").await;
    f.ack(&state, None).await;
    assert_eq!(phone.read_u8().await.unwrap(), 1);
    f.ack(&navigation_teardown, None).await;
    assert!(tokio::time::timeout(Duration::from_millis(165), f.peer.read_u8()).await.is_err());

    drop(phone);
    let (hangup, _) = f.request("teardown:100").await;
    f.ack(&hangup, None).await;
    let (state, _) = f.request("modesChanged").await;
    f.ack(&state, None).await;
    let (media, body) = f.request("setup:100:media").await;
    assert!(tokio::time::timeout(Duration::from_millis(350), f.peer.read_u8()).await.is_err(),
        "navigation recovery must wait for the call's replacement media sender");
    f.setup_reply(&media, &body).await;
    assert_eq!(f.commands.recv().await, Some("pause"));
    assert_eq!(f.commands.recv().await, Some("install"));
    let (unduck, _) = f.request("unduckAudio").await;
    f.ack(&unduck, None).await;
    f.stopped().await;
}

#[tokio::test]
async fn lost_unduck_ack_keeps_its_cseq_without_stalling_the_next_prompt() {
    let mut f = Fixture::with_config(|params, info| {
        generic_receiver(params, info);
        params.receiver_id = Some("bt_0200000000F7".into());
    }).await;
    f.source(Kind::Navigation);
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    let (duck, _) = f.request("duckAudio").await;
    f.ack(&duck, None).await;
    f.opus_packet(101).await;
    let (old_unduck, _) = f.request("unduckAudio").await;
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&teardown, None).await;
    f.source(Kind::Navigation);
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    let (duck, _) = tokio::time::timeout(Duration::from_millis(500), f.request("duckAudio"))
        .await.expect("the next prompt must not wait for the retired stream's volume ACK");
    assert!(f.controller.session.control.has_pending_reply_for_test(old_unduck.cseq().unwrap()));
    f.ack(&old_unduck, None).await;
    f.ack(&duck, None).await;
    f.opus_packet(101).await;
    let (unduck, _) = f.request("unduckAudio").await;
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&unduck, None).await;
    f.ack(&teardown, None).await;
    f.stopped().await;
}

#[tokio::test]
async fn lost_post_teardown_unduck_ack_does_not_stall_the_next_bmw_prompt() {
    let mut f = Fixture::with_config(|params, _| {
        params.receiver_id = Some("bt_0200000000F8".into());
    }).await;
    receiver_takes_call_resources(&f, 100);
    f.source(Kind::Navigation);
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    let (duck, _) = f.request("duckAudio").await;
    f.ack(&duck, None).await;
    f.opus_packet(101).await;
    let (first_unduck, _) = f.request("unduckAudio").await;
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&first_unduck, None).await;
    f.ack(&teardown, None).await;
    let (late_unduck, _) = f.request("unduckAudio").await;

    f.source(Kind::Navigation);
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    let (duck, _) = tokio::time::timeout(Duration::from_millis(500), f.request("duckAudio"))
        .await.expect("a late BMW post-teardown response must not stall the next prompt");
    assert!(f.controller.session.control.has_pending_reply_for_test(late_unduck.cseq().unwrap()));
    f.ack(&late_unduck, None).await;
    f.ack(&duck, None).await;
    f.opus_packet(101).await;
    let (unduck, _) = f.request("unduckAudio").await;
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&unduck, None).await;
    f.ack(&teardown, None).await;
    let (unduck, _) = f.request("unduckAudio").await;
    f.ack(&unduck, None).await;
    f.stopped().await;
}

#[tokio::test]
async fn pending_navigation_restore_resumes_after_call_without_reconnect() {
    for codec in [AudioCodec::Pcm, AudioCodec::Aac] {
        let mut f = Fixture::with_codec(codec, |_, _| {}).await;
        f.source(Kind::Navigation);
        let (setup, body) = f.request("setup:101:default").await;
        f.setup_reply(&setup, &body).await;
        f.opus_packet(101).await;
        let (teardown, _) = f.request("teardown:101").await;
        f.controller.session.resource.modes.lock().set_phone_entity(2);
        f.ack(&teardown, None).await;
        assert!(tokio::time::timeout(Duration::from_millis(180), f.peer.read_u8()).await.is_err());
        f.controller.session.resource.modes.lock().set_phone_entity(0);
        let (unduck, _) = tokio::time::timeout(Duration::from_secs(1), f.request("unduckAudio"))
            .await.expect("pending media volume must recover after the call in the same session");
        f.ack(&unduck, None).await;
        f.stopped().await;
    }
}

#[tokio::test]
async fn a_late_setup_ack_retires_the_old_navigation_stream_without_using_the_new_pcm() {
    let mut f = Fixture::with_codec(AudioCodec::Aac, |_, _| {}).await;
    f.source(Kind::Navigation);
    let (old_setup, body) = f.request("setup:101:default").await;
    f.source(Kind::Navigation);
    f.setup_reply(&old_setup, &body).await;
    let (old_teardown, _) = f.request("teardown:101").await;
    assert_eq!(f.data.try_recv(&mut [0; 2048]).unwrap_err().kind(), std::io::ErrorKind::WouldBlock);
    f.ack(&old_teardown, None).await;
    let (new_setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&new_setup, &body).await;
    f.opus_packet(101).await;
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&teardown, None).await;
    let (restore, _) = f.request("unduckAudio").await;
    f.ack(&restore, None).await;
    f.stopped().await;
}

#[tokio::test]
async fn unusable_phone_owned_navigation_setup_restores_volume_in_the_same_session() {
    for (codec, intervening_call) in [(AudioCodec::Pcm, false), (AudioCodec::Aac, false), (AudioCodec::Aac, true)] {
        let mut f = Fixture::with_codec(codec, |_, _| {}).await;
        f.source(Kind::Navigation);
        let (setup, _) = f.request("setup:101:default").await;
        f.ack(&setup, Some(Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(101)), ("dataPort", Value::int(0)),
        ])]))]))).await;
        let (teardown, _) = f.request("teardown:101").await;
        if intervening_call {
            let mut modes = f.controller.session.resource.modes.lock();
            modes.set_phone_entity(2);
            modes.set_phone_entity(0);
        }
        f.ack(&teardown, None).await;
        assert!(tokio::time::timeout(Duration::from_millis(55), f.peer.read_u8()).await.is_err());
        if intervening_call {
            assert!(tokio::time::timeout(Duration::from_millis(140), f.peer.read_u8()).await.is_err());
            assert_eq!(f.order, ["setup:101:default", "teardown:101"]);
        } else {
            let (restore, _) = tokio::time::timeout(Duration::from_secs(1), f.request("unduckAudio"))
                .await.expect("teardown of a possibly allocated overlay must still restore media volume");
            f.ack(&restore, None).await;
            assert_eq!(f.order, ["setup:101:default", "teardown:101", "unduckAudio"]);
        }
        assert!(matches!(tokio::time::timeout(Duration::from_secs(1), f.fallback.recv()).await.unwrap(),
            Some(crate::engine::SourceEvent::AuxFallback {kind: Kind::Navigation, ..})));
        f.stopped().await;
    }
}

#[tokio::test]
async fn interrupted_navigation_restore_is_recovered_for_the_same_paired_receiver() {
    for (profile, codec, receiver) in [("bmw_id85", AudioCodec::Pcm, "bt_0200000000D2"),
        ("bmw_id85", AudioCodec::Aac, "bt_0200000000D3"), ("generic", AudioCodec::Aac, "bt_0200000000D4")] {
        let configure = |params: &mut AirplayParams, _: &mut Value| {
            params.head_unit_profile = profile.into();
            params.receiver_id = Some(receiver.into());
        };
        let mut old = Fixture::with_codec(codec, configure).await;
        old.source(Kind::Navigation);
        let (setup, body) = old.request("setup:101:default").await;
        old.setup_reply(&setup, &body).await;
        if profile != "bmw_id85" {
            let (duck, _) = old.request("duckAudio").await;
            old.ack(&duck, None).await;
        }
        old.opus_packet(101).await;
        if profile != "bmw_id85" { let _ = old.request("unduckAudio").await; }
        let (teardown, _) = old.request("teardown:101").await;
        old.ack(&teardown, None).await;
        if profile == "bmw_id85" {
            assert!(tokio::time::timeout(Duration::from_millis(20), old.peer.read_u8()).await.is_err());
        } else {
            // We intentionally left the first unduck unanswered. Its 3s ACK timer
            // must expire before the cleanup retry can arrive. Keep the retry
            // unanswered too, then exercise the separate 1s reconnect assertion.
            let _ = old.request_with_timeout("unduckAudio", Duration::from_secs(4)).await;
        }
        old.controller.session.control.close();

        let mut new = Fixture::with_codec(codec, |params, info| {
            configure(params, info);
            params.independent_navigation_audio = false;
        }).await;
        let session = new.controller.session.clone();
        let restore = crate::aux_setup::VolumeRestore::for_session(&session.params, Kind::Navigation, None);
        let server = async {
            let (unduck, _) = tokio::time::timeout(Duration::from_secs(1), new.request("unduckAudio"))
                .await.expect("rejoining the same receiver must restore an interrupted overlay");
            new.ack(&unduck, None).await;
        };
        tokio::join!(restore.recover_on_reconnect(&session.control, &session.resource.modes), server);
        new.stopped().await;
    }
}

async fn queued_native_navigation_take(f: &Fixture) -> (Arc<RtspChannel>, TcpStream, tokio::sync::oneshot::Sender<()>) {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
    let (mut peer, _) = listener.accept().await.unwrap();
    let (read, write) = socket.into_split();
    let modes = f.controller.session.resource.modes.clone();
    let reply: crate::rtsp::CommandReply = Arc::new(move |message| {
        let command = bplist::parse(&message.body).ok()?;
        modes.lock().response(&command, &Default::default()).map(|reply| reply.body)
    });
    let (event, mut inbound) = f.controller.session.control.spawn_event(read, write, Some(reply), Arc::new(|_, _| {}));
    let (release, wait) = tokio::sync::oneshot::channel();
    let (locked, ready) = tokio::sync::oneshot::channel();
    tokio::spawn({
        let event = event.clone();
        async move {
            let _writer = event.hold_writer_for_test().await;
            let _ = locked.send(());
            let _ = wait.await;
        }
    });
    ready.await.unwrap();
    peer.write_all(b"OPTIONS * RTSP/1.0\r\nCSeq: 1\r\nContent-Length: 0\r\n\r\n").await.unwrap();
    assert_eq!(tokio::time::timeout(Duration::from_secs(1), inbound.recv()).await.unwrap().unwrap().cseq(), Some(1));
    let body = bplist::encode(&Value::dict(vec![("type", Value::str("changeModes")),
        ("params", Value::dict(vec![("appStates", Value::array(vec![Value::dict(vec![
            ("appStateID", Value::int(3)), ("state", Value::Bool(true)),
        ])]))]))]));
    let mut request = format!("POST /command RTSP/1.0\r\nCSeq: 2\r\nContent-Length: {}\r\n\r\n", body.len()).into_bytes();
    request.extend(body);
    peer.write_all(&request).await.unwrap();
    tokio::time::timeout(Duration::from_secs(1), async {
        while event.without_pending_native_navigation(|| ()).is_some() { tokio::task::yield_now().await; }
    }).await.unwrap();
    (event, peer, release)
}

#[tokio::test]
async fn native_take_queued_behind_event_ack_blocks_navigation_setup_without_mixing() {
    let mut f = Fixture::with_config(generic_receiver).await;
    let (_event, _event_peer, writer) = queued_native_navigation_take(&f).await;
    f.source(Kind::Navigation);
    assert!(tokio::time::timeout(Duration::from_millis(100), f.peer.read_u8()).await.is_err());
    assert!(f.fallback.try_recv().is_err());
    assert!(f.commands.try_recv().is_err());
    drop(writer);
    assert!(tokio::time::timeout(Duration::from_millis(100), f.peer.read_u8()).await.is_err());
    f.stopped().await;
}

#[tokio::test]
async fn native_take_queued_behind_event_ack_stops_navigation_rtp_without_mixing() {
    let mut f = Fixture::with_config(generic_receiver).await;
    f.input.init(Kind::Navigation, 48000, 2);
    assert_eq!(f.input.push(Kind::Navigation, 48000, 2, &4000i16.to_le_bytes().repeat(24_000)), super::Route::Independent);
    let (setup, value) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &value).await;
    let (duck, _) = f.request("duckAudio").await;
    f.ack(&duck, None).await;
    f.opus_packet(101).await;
    let (_event, _event_peer, writer) = queued_native_navigation_take(&f).await;
    let mut packet = [0; 2048];
    while f.data.try_recv(&mut packet).is_ok() {}
    assert!(tokio::time::timeout(Duration::from_millis(100), f.data.recv(&mut packet)).await.is_err());
    assert!(f.fallback.try_recv().is_err());
    drop(writer);
    let (unduck, _) = f.request("unduckAudio").await;
    f.ack(&unduck, None).await;
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&teardown, None).await;
    f.stopped().await;
    assert!(f.commands.try_recv().is_err());
}

#[tokio::test]
async fn native_take_during_setup_ack_prevents_duck() {
    let mut f = Fixture::with_config(generic_receiver).await;
    f.source(Kind::Navigation);
    let (setup, body) = f.request("setup:101:default").await;
    let (_event, _event_peer, writer) = queued_native_navigation_take(&f).await;
    f.setup_reply(&setup, &body).await;
    let (end, _) = f.request("teardown:101").await;
    f.ack(&end, None).await;
    assert!(tokio::time::timeout(Duration::from_millis(100), f.peer.read_u8()).await.is_err());
    assert!(f.fallback.try_recv().is_err());
    drop(writer);
    assert!(tokio::time::timeout(Duration::from_millis(100), f.peer.read_u8()).await.is_err());
    f.stopped().await;
}

#[tokio::test]
async fn navigation_setup_refusal_during_native_take_does_not_fall_back_to_mix() {
    let mut f = Fixture::with_config(generic_receiver).await;
    f.source(Kind::Navigation);
    let (setup, _) = f.request("setup:101:default").await;
    let (_event, _event_peer, writer) = queued_native_navigation_take(&f).await;
    f.reject(&setup, 403).await;
    let (teardown, _) = f.request("teardown:101").await;
    f.ack(&teardown, None).await;
    assert!(tokio::time::timeout(Duration::from_millis(100), f.fallback.recv()).await.is_err());
    drop(writer);
    assert!(tokio::time::timeout(Duration::from_millis(100), f.fallback.recv()).await.is_err());
    f.stopped().await;
    assert!(f.commands.try_recv().is_err());
}

#[tokio::test]
async fn navigation_eld_only_uses_480_sample_rtp_and_drains_before_teardown() {
    let kind = Kind::Navigation;
    let mut f = Fixture::with_config(|params, info| {
        let rows = fixture_audio_formats(info);
        rows.retain(|row| row.get("type").and_then(Value::as_int) != Some(101));
        rows.push(Value::dict(vec![("type", Value::int(101)), ("audioType", Value::str("default")),
            ("audioOutputFormats", Value::int(1_i64<<32))]));
        params.independent_navigation_audio = false;
        assert!(!crate::airplay::independent_audio_kinds(params, info).contains(&Kind::Navigation));
        params.independent_navigation_audio = true;
    }).await;
    let frames = 12 * 480 - 13;
    let tone: Vec<u8> = (0..frames).flat_map(|i| {
        let phase = std::f64::consts::TAU * 1000.0 * f64::from(i) / 48_000.0;
        ((phase.sin() * 8000.0) as i16).to_le_bytes()
    }).collect();
    f.input.init(kind, 48_000, 1);
    assert_eq!(f.input.push(kind, 48_000, 1, &tone), super::Route::Independent);
    f.input.stop(kind);
    let (request, body) = f.request("setup:101:default").await;
    let stream = &body.get("streams").unwrap().as_array().unwrap()[0];
    assert_eq!(stream.get("audioFormat").and_then(Value::as_int), Some(1_i64<<32));
    let id = stream.get("streamConnectionID").unwrap().as_int().unwrap() as u64;
    let _clock = stepped_audio_clock();
    f.setup_reply(&request, &body).await;
    let mut aus = Vec::new();
    for index in 0..13u32 { // Twelve content AUs and the final analysis overlap.
        let mut wire = [0; 8192];
        let len = tokio::time::timeout(Duration::from_secs(1), f.data.recv(&mut wire)).await.unwrap().unwrap();
        assert_eq!(wire[1], if index == 0 { 0xe5 } else { 101 });
        assert_eq!(&wire[4..8], &(index * 480).to_be_bytes());
        let au = crate::crypto::chacha_open(&crate::airplay::stream_key(&[9;32], id),
            &crate::crypto::nonce64(u64::from(index)), &wire[12..len-8], &wire[4..12]).unwrap();
        assert!(crate::call_aac_eld::valid_au_size(au.len()));
        aus.push(au);
    }
    let (request, _) = f.request("teardown:101").await;
    f.ack(&request, None).await;
    assert!(f.commands.try_recv().is_err());
    f.stopped().await;
    #[cfg(target_os = "android")]
    {
        let samples = crate::call_aac_eld::decode_navigation_test_packets(&aus);
        let steady = &samples[3*480..10*480];
        let amplitude = |hz: f64| {
            let (mut cosine, mut sine) = (0.0, 0.0);
            for (i, &sample) in steady.iter().enumerate() {
                let phase = std::f64::consts::TAU * hz * i as f64 / 48_000.0;
                cosine += phase.cos() * f64::from(sample);
                sine += phase.sin() * f64::from(sample);
            }
            2.0 * cosine.hypot(sine) / steady.len() as f64
        };
        let tone = amplitude(1000.0);
        assert!(tone > 2000.0 && tone > 10.0 * amplitude(1700.0), "decoded tone amplitude {tone}");
        eprintln!("Android decoded {} samples from {} AUs; 1 kHz tone amplitude {tone:.1}", samples.len(), aus.len());
    }
}

#[tokio::test] async fn id9_rejected_navigation_setup_returns_pcm_to_mix_after_cleanup() {
    navigation_setup_failure(false, id9_carwith).await;
}

#[tokio::test]
async fn disabled_independent_navigation_routes_pcm_to_the_media_mixer() {
    let (_sender, rate) = tokio::sync::watch::channel(Some(48_000));
    for source_rate in [None, Some(rate)] {
        let mut f = Fixture::with_config(|params, _| {
            params.independent_navigation_audio = false;
            params.carwith_media_rate = source_rate;
        }).await;
        assert_eq!(f.controller.session.kinds, &[Kind::Speech]);
        f.input.init(Kind::Navigation, 48_000, 2);
        let pcm = 3000i16.to_le_bytes().repeat(1920);
        assert_eq!(f.input.push(Kind::Navigation, 48_000, 2, &pcm), super::Route::Mix);
        f.input.stop(Kind::Navigation);
        f.stopped().await;
        assert!(f.commands.try_recv().is_err());
        assert!(tokio::time::timeout(Duration::from_millis(60), f.peer.read_u8()).await.is_err());
    }
}

#[tokio::test] async fn id9_deferred_navigation_release_keeps_pcm_until_cleanup_ack() {
    navigation_setup_failure(true, id9_carwith).await;
}
#[tokio::test] async fn navigation_pcm_rejection_mixes_the_unchanged_source_once_after_cleanup() {
    navigation_setup_failure(false, |params, info| {
        generic_receiver(params, info);
        fixture_audio_formats(info)[1] = Value::dict(vec![
            ("type",Value::int(101)), ("audioType",Value::str("default")), ("audioOutputFormats",Value::int(1 << 10))]);
    }).await;
}

#[tokio::test] async fn generic_navigation_rejected_setup_falls_back_to_mix_once() {
    navigation_setup_failure(false, generic_receiver).await;
}

#[tokio::test] async fn generic_navigation_waits_for_cleanup_ack_before_mixing() {
    navigation_setup_failure(true, generic_receiver).await;
}

async fn navigation_setup_failure(reject_first_release: bool, configure: fn(&mut AirplayParams, &mut Value)) {
    let mut f = Fixture::with_config(configure).await;
    f.input.init(Kind::Navigation,48000,2);
    let pcm = 3000i16.to_le_bytes().repeat(1920);
    assert_eq!(f.input.push(Kind::Navigation,48000,2,&pcm),super::Route::Independent);
    let (m,_) = f.request("setup:101:default").await; f.reject(&m,400).await;
    let (m,_) = f.request("teardown:101").await;
    if reject_first_release {
        f.reject(&m,503).await;
        let (retry, _) = f.request("teardown:101").await;
        assert!(f.fallback.try_recv().is_err(), "cannot mix before cleanup ACK");
        f.ack(&retry,None).await;
    } else {
        assert!(f.fallback.try_recv().is_err(), "cannot mix before cleanup ACK");
        f.ack(&m,None).await;
    }
    let event = tokio::time::timeout(Duration::from_secs(1), f.fallback.recv()).await.unwrap();
    assert!(matches!(event,Some(crate::engine::SourceEvent::AuxFallback{kind:Kind::Navigation,samples,epoch})
        if Some(epoch) == f.input.navigation_source_epoch() && samples == vec![3000;1920]));
    assert_eq!(f.input.push(Kind::Navigation,48000,2,&pcm),super::Route::Mix);
    assert!(f.commands.try_recv().is_err());
    f.stopped().await;
}

#[tokio::test] async fn navigation_partial_cleanup_does_not_repeat_acknowledged_teardown() {
    for rejected_duck in [false, true] {
        let mut f = Fixture::with_config(generic_receiver).await;
        f.input.init(Kind::Navigation, 48000, 2);
        let pcm = 3000i16.to_le_bytes().repeat(1920);
        assert_eq!(f.input.push(Kind::Navigation, 48000, 2, &pcm), super::Route::Independent);
        let (m, v) = f.request("setup:101:default").await;
        f.setup_reply(&m, &v).await;
        let (m, _) = f.request("duckAudio").await;
        if rejected_duck { f.reject(&m, 400).await; }
        else {
            f.ack(&m, None).await;
            f.opus_packet(101).await;
            f.input.stop(Kind::Navigation);
        }
        let (m, _) = f.request("unduckAudio").await; f.reject(&m, 500).await;
        let (m, _) = f.request("teardown:101").await; f.ack(&m, None).await;
        assert!(f.fallback.try_recv().is_err(), "must not mix while volume cleanup is pending");
        let (m, _) = f.request("unduckAudio").await; f.ack(&m, None).await;
        // A second TEARDOWN may be a 404: the ACK above must remain recorded.
        if rejected_duck {
            let event = tokio::time::timeout(Duration::from_secs(1), f.fallback.recv()).await.unwrap();
            assert!(matches!(event, Some(crate::engine::SourceEvent::AuxFallback { kind: Kind::Navigation, samples, .. }) if samples == vec![3000; 1920]));
            assert_eq!(f.input.push(Kind::Navigation, 48000, 2, &pcm), super::Route::Mix);
        }
        assert!(f.fallback.try_recv().is_err(), "fallback must be emitted only once");
        assert!(f.commands.try_recv().is_err(), "navigation must never pause or reinstall music");
        f.stopped().await;
    }
}

#[tokio::test] async fn rejected_navigation_duck_retires_stream_and_retries_only_unduck() {
    let mut f = Fixture::with_config(generic_receiver).await;
    f.source(Kind::Navigation);
    let (setup, body) = f.request("setup:101:default").await;
    f.setup_reply(&setup, &body).await;
    let (m, _) = f.request("duckAudio").await; f.reject(&m, 400).await;
    let (m, _) = f.request("unduckAudio").await; f.reject(&m, 500).await;
    let (m, _) = f.request("teardown:101").await; f.ack(&m, None).await;
    let (m, _) = f.request("unduckAudio").await; f.ack(&m, None).await;
    assert!(tokio::time::timeout(Duration::from_secs(1), f.fallback.recv()).await.unwrap().is_some());
    assert!(f.commands.try_recv().is_err());
    f.stopped().await;
}

#[tokio::test] async fn navigation_teardown_retry_does_not_repeat_successful_volume_restore() {
    let mut f = Fixture::with_config(generic_receiver).await;
    f.source(Kind::Navigation);
    let (m, v) = f.request("setup:101:default").await;
    f.setup_reply(&m, &v).await;
    let (m, _) = f.request("duckAudio").await;
    f.ack(&m, None).await;
    f.opus_packet(101).await;
    let (m, _) = f.request("unduckAudio").await; f.ack(&m, None).await;
    let (m, _) = f.request("teardown:101").await; f.reject(&m, 500).await;
    let (m, _) = f.request("teardown:101").await; f.ack(&m, None).await;
    assert!(f.commands.try_recv().is_err());
    f.stopped().await;
}

#[tokio::test] async fn accepted_unusable_speech_setup_cleans_once_then_restores_media(){
    let mut f=Fixture::new().await;f.source(Kind::Speech);
    let(m,_)=f.request("modesChanged").await;f.ack(&m,None).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1),f.commands.recv()).await.unwrap(),Some("pause"));
    let(m,_)=f.request("teardown:100").await;f.ack(&m,None).await;
    let(m,_)=f.request("setup:100:speechRecognition").await;
    f.ack(&m,Some(Value::dict(vec![("streams",Value::array(vec![Value::dict(vec![("type",Value::int(100)),("dataPort",Value::int(0))])]))]))).await;
    let(m,_)=f.request("teardown:100").await;f.ack(&m,None).await;
    // A second TEARDOWN would be a 404 on a real receiver: expect end modes now.
    let(m,_)=f.request("modesChanged").await;f.ack(&m,None).await;
    let(m,v)=f.request("setup:100:media").await;f.setup_reply(&m,&v).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1),f.commands.recv()).await.unwrap(),Some("install"));
    assert!(matches!(tokio::time::timeout(Duration::from_secs(1),f.fallback.recv()).await.unwrap(),Some(crate::engine::SourceEvent::AuxFallback{kind:Kind::Speech,..})));
    f.stopped().await;
}

async fn completed_speech_before_end_ack()->Fixture {
    let mut f=Fixture::new().await;f.source(Kind::Speech);
    let(m,_)=f.request("modesChanged").await;f.ack(&m,None).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1),f.commands.recv()).await.unwrap(),Some("pause"));
    let(m,_)=f.request("teardown:100").await;f.ack(&m,None).await;
    let(m,v)=f.request("setup:100:speechRecognition").await;f.setup_reply(&m,&v).await;f.opus_packet(100).await;
    let(m,_)=f.request("teardown:100").await;f.ack(&m,None).await;
    f
}

#[tokio::test] async fn rejected_speech_end_retries_before_releasing_the_paused_media_sender(){
    let mut f=completed_speech_before_end_ack().await;
    let(m,v)=f.request("modesChanged").await;
    let first=v.get("params").unwrap().get("appStates").unwrap().as_array().unwrap()[0].clone();
    assert_eq!(first.get("entity").and_then(Value::as_int),Some(0));
    f.reject(&m,403).await;
    let(m,v)=f.request("modesChanged").await;
    assert!(f.commands.try_recv().is_err(),"end refusal must keep media paused");
    let retried=&v.get("params").unwrap().get("appStates").unwrap().as_array().unwrap()[0];
    assert_eq!(retried,&first,"end retry must release speech, never republish Speaking");
    f.ack(&m,None).await;
    let(m,v)=f.request("setup:100:media").await;f.setup_reply(&m,&v).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1),f.commands.recv()).await.unwrap(),Some("install"));
    f.stopped().await;
    assert_eq!(f.order,["modesChanged","teardown:100","setup:100:speechRecognition","teardown:100","modesChanged","modesChanged","setup:100:media"]);
}

#[tokio::test] async fn exhausted_restore_retries_resume_on_fresh_media_restart_without_replaying_speech(){
    let mut f=completed_speech_before_end_ack().await;
    let(m,_)=f.request("modesChanged").await;f.ack(&m,None).await;
    let mut refusals=0;
    loop {
        // Allow all bounded automatic recovery attempts to finish, then prove that
        // a new source media event wakes the pending recovery independently.
        if refusals>=2 && tokio::time::timeout(Duration::from_millis(1600),f.peer.readable()).await.is_err(){break;}
        let(m,_)=f.request("setup:100:media").await;f.reject(&m,400).await;refusals+=1;
        assert!(refusals<=18,"media recovery must remain bounded");
        assert!(f.commands.try_recv().is_err(),"refused restore cannot install an empty sender");
    }
    assert!(refusals>=2);
    f.input.media_restart();
    let(m,v)=f.request("setup:100:media").await;f.setup_reply(&m,&v).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1),f.commands.recv()).await.unwrap(),Some("install"));
    assert_eq!(f.order.iter().filter(|s|s.as_str()=="setup:100:speechRecognition").count(),1,"media restart cannot replay the completed speech epoch");
    assert_eq!(f.order.iter().filter(|s|s.as_str()=="modesChanged").count(),2,"media-only recovery cannot reclaim old speech resources");
    f.stopped().await;
}

#[tokio::test] async fn shutdown_during_unanswered_speech_setup_reports_main_stream_for_final_teardown(){
    let mut f=Fixture::new().await;f.source(Kind::Speech);
    let(m,_)=f.request("modesChanged").await;f.ack(&m,None).await;
    assert_eq!(tokio::time::timeout(Duration::from_secs(1),f.commands.recv()).await.unwrap(),Some("pause"));
    let(m,_)=f.request("teardown:100").await;f.ack(&m,None).await;
    let(_unanswered,_)=f.request("setup:100:speechRecognition").await;
    let start=tokio::time::Instant::now();
    let pending=tokio::time::timeout(Duration::from_secs(5),f.controller.shutdown()).await.unwrap();
    assert_eq!(pending,vec![100],"in-flight receiver allocation must survive worker cancellation into final TEARDOWN");
    assert!(start.elapsed()>=Duration::from_secs(3));
    assert!(f.commands.try_recv().is_err(),"shutdown must not install a replacement media sender");
}
