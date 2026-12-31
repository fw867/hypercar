//! HyperCar 核心层 —— JNI 入口、Tokio 运行时、引擎生命周期。
//!
//! 与「参考文档」的架构差异（docs/NEGOTIATION-GAPS.md）：
//!  参考文档里 AirPlay 协商留在 Kotlin，Rust 只接「已连通 FD + 已派生密钥」；
//!  本项目把协商整体下沉到 Rust（/info → pair-verify → SETUP → RECORD → 心跳），
//!  Kotlin 只提供「绑定车机网络的 socket FD 供给器」——协商状态机只有一份实现。
//!
//! JNI 命名对应 io.github.hypercar.core.RustCoreBridge（下划线式导出名）。
//!

mod airplay;
mod nbt;
mod negotiation_cleanup;
mod audio_out;
mod audio_formats;
mod audio_diagnostics;
mod audio_levels;
mod nav_media_diagnostics;
mod nav_recovery_diagnostics;
mod audio_clock;
mod audio_selfcheck;
mod audio_metrics;
mod realtime_flush;
mod audio_pacing;
mod audio_thread;
mod media_log;
mod async_logger;
mod audio_resample;
mod aac;
mod opus;
mod opus_encode;
mod speech_resource;
mod aux_audio;
mod aux_setup;
mod mic_probe;
mod call_aac_eld;
mod navigation_eld;
mod call_audio;
mod call_mute;
mod audio_resource;
mod bplist;
mod consumer_hid;
mod voice_key;
mod media_key;
mod crypto;
mod carlife;
mod carwith_source;
mod yadea_source;
mod yadea_yuv;
mod engine;
mod modes;
mod pairing;
mod rtsp;
mod resource_trace;
mod rtsp_uri;
mod screen;
mod traffic_qos;
mod screen_write;
mod video_queue;
mod h264;
mod video_transcode;
mod hevc;
mod video_format;
mod video_feedback;
mod pipeline;
mod tcp_diagnostics;
mod screen_session;
mod cluster_screen;
mod screen_resource;
mod srp6a;
mod tlv8;
mod timing;
mod udp_keepalive;
mod buffered_ownership;
mod buffered_control;
mod wifi_iap2;
mod iap2_tunnel;
mod auth_setup;
mod display_layout;
mod receiver_ui;
mod shutdown;
mod callback_context;
#[cfg(test)]
mod wire_compat;

use std::os::unix::io::{FromRawFd, RawFd};
use std::sync::Arc;

use jni::objects::{GlobalRef, JByteArray, JClass, JIntArray, JLongArray, JObject, JShortArray, JString};
use jni::sys::{jboolean, jint, jlong, jlongArray, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use once_cell::sync::Lazy;
use parking_lot::RwLock;
use tokio::net::{TcpStream, UdpSocket};
use tokio::runtime::{Builder, Runtime};
use tokio::sync::mpsc;

use crate::airplay::{SocketProvider, TouchInput};

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeCallAudioArmed(
    _env: JNIEnv, _class: JClass, token: jlong,
) -> jboolean {
    if call_audio::armed(token) { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeOfferCallAudio(
    _env: JNIEnv, _class: JClass, token: jlong, attempt: jlong, rate: jint, fd: jint, mute_compat: jboolean,
) -> jboolean {
    if fd < 0 { return JNI_FALSE; }
    // The Java side detaches this FD even for offers from a retired engine.
    let socket = unsafe { std::os::unix::net::UnixStream::from_raw_fd(fd) };
    if call_audio::offer_with_policy(token, attempt, rate as u32, socket, mute_compat == JNI_TRUE) { JNI_TRUE } else { JNI_FALSE }
}

#[cfg(target_os = "android")]
#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeTryCallOutputJournalLock(
    _env: JNIEnv, _class: JClass, fd: jint,
) -> jboolean {
    if fd < 0 { return JNI_FALSE; }
    let mut lock: libc::flock = unsafe { std::mem::zeroed() };
    lock.l_type = libc::F_WRLCK as _;
    lock.l_whence = libc::SEEK_SET as _;
    // Linux's OFD lock survives the app closing its copy after the Binder transfer.
    const F_OFD_SETLK: libc::c_int = 37;
    if unsafe { libc::fcntl(fd, F_OFD_SETLK, &lock as *const libc::flock) } == 0 { JNI_TRUE } else { JNI_FALSE }
}

/// One resident, file-backed byte for the dispatch decision after the staged record has been synced.
/// The shell maps it only after accepting the locked descriptor and keeps both until process exit.
#[cfg(target_os = "android")]
#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeMapCallOutputSelector(
    mut env: JNIEnv, _class: JClass, fd: jint,
) -> jni::sys::jobject {
    let mut stat: libc::stat = unsafe { std::mem::zeroed() };
    if fd < 0 || unsafe { libc::fstat(fd, &mut stat) } != 0 ||
        stat.st_mode & libc::S_IFMT != libc::S_IFREG || stat.st_size < 1 {
        return std::ptr::null_mut();
    }
    let address = unsafe { libc::mmap(std::ptr::null_mut(), 1, libc::PROT_READ | libc::PROT_WRITE,
        libc::MAP_SHARED, fd, 0) };
    if address == libc::MAP_FAILED { return std::ptr::null_mut(); }
    if unsafe { libc::mlock(address, 1) } == 0 {
        if let Ok(buffer) = unsafe { env.new_direct_byte_buffer(address.cast(), 1) } {
            return buffer.into_raw();
        }
    }
    unsafe { libc::munmap(address, 1); }
    std::ptr::null_mut()
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeTakeCallAudioResult(
    _env: JNIEnv, _class: JClass, token: jlong, attempt: jlong,
) -> jint {
    call_audio::take_result(token, attempt) as jint
}

static TOKIO_RT: Lazy<Runtime> = Lazy::new(|| {
    Builder::new_multi_thread()
        .worker_threads(4)
        .thread_name("hypercar-core")
        .enable_all()
        .build()
        .expect("tokio runtime 创建失败")
});

static JAVA_VM: RwLock<Option<jni::JavaVM>> = RwLock::new(None);
static LISTENER: RwLock<Option<GlobalRef>> = RwLock::new(None);
static TRANSCODER_BRIDGE: RwLock<Option<GlobalRef>> = RwLock::new(None);

fn with_navigation_source_write<T>(acquire: impl FnOnce(&GlobalRef) -> Option<i64>, write: impl FnOnce() -> T) -> Option<T> {
    struct Permit { bridge: GlobalRef, stamp: i64 }
    impl Drop for Permit {
        fn drop(&mut self) {
            with_env(|env| env.call_method(self.bridge.as_obj(), "releaseProjectedNavigationRouteWrite", "(J)V",
                &[self.stamp.into()])?.v());
        }
    }
    let bridge = TRANSCODER_BRIDGE.read().clone()?;
    let stamp = acquire(&bridge)?;
    if stamp == 0 { return None; }
    let _permit = Permit { bridge, stamp };
    Some(write())
}
/// 车机 HID 触摸回调（Rust → Kotlin）。
///
/// 与 [LISTENER] 分开持有 GlobalRef：触摸是高频事件（车机滑一下就是几十条），
/// 不能因为 UI 层临时把 EventListener 置空而丢触摸；引擎重启不需要重装监听器。
static TOUCH_LISTENER: RwLock<Option<GlobalRef>> = RwLock::new(None);

struct EngineHandle {
    receiver_audio_generation: Arc<std::sync::atomic::AtomicU64>,
    playback_fence: Arc<audio_resource::PlaybackFence>,
    voice_input: voice_key::Input,
    shutdown: Arc<shutdown::EngineShutdown>,
    abort: tokio::task::AbortHandle,
    /// 自绘界面投喂给引擎的视频帧 / 音频 PCM（nativePushVideoFrame / nativePushAudioPcm）
    source_tx: mpsc::UnboundedSender<engine::SourceEvent>,
    ringtone: tokio::sync::watch::Sender<i64>,
    carwith_source: bool,
    carwith_source_owner: Option<u64>,
    /// 手机实际编码尺寸（触摸坐标目标）。与 /info 的 encoder_size 分开。
    touch_size: Arc<parking_lot::Mutex<(u32, u32)>>,
    pipeline: Arc<parking_lot::Mutex<pipeline::Pipeline>>,
}

// JNI start/stop must serialize even while ENGINE is temporarily taken for shutdown.
static ENGINE_LIFECYCLE: parking_lot::Mutex<()> = parking_lot::Mutex::new(());

static ENGINE: Lazy<parking_lot::Mutex<Option<EngineHandle>>> =
    Lazy::new(|| parking_lot::Mutex::new(None));

// ---------------------------------------------------------------- 回调工具

/// Rust → Kotlin 日志（经 EventListener.onLog；同时走 logcat）。
pub(crate) fn emit_log(line: &str) {
    log::info!("{line}");
    notify_log_listener(line);
}

/// The engine listener queues HID diagnostics for its asynchronous log writer.
pub(crate) fn emit_hid_log(line: &str) {
    notify_log_listener(line);
}

/// Authentication diagnostics are written to logcat and disk by the Android log worker.
pub(crate) fn emit_auth_log(line: &str) {
    notify_log_listener(line);
}

fn notify_log_listener(line: &str) {
    call_listener("onLog", |env, obj| {
        env.with_local_frame(16, |env| {
            let jline = env.new_string(line)?;
            env.call_method(obj, "onLog", "(Ljava/lang/String;)V", &[(&jline).into()])
                .map(|_| ())
        })
    });
}

pub(crate) fn reopen_carwith_entry(owner: u64, startup: bool, ticket: u64) -> bool {
    let mut delivered = false;
    call_listener("onCarWithReopen", |env, obj| {
        env.call_method(obj, "onCarWithReopen", "(JZJ)V", &[(owner as jlong).into(), jni::sys::jboolean::from(startup).into(), (ticket as jlong).into()])?;
        delivered = true;
        Ok(())
    });
    delivered
}

pub(crate) fn emit_pipeline(json: &str) {
    call_listener("onPipeline", |env,obj| {
        let data=env.new_string(json)?;
        env.call_method(obj,"onPipeline","(Ljava/lang/String;)V",&[(&data).into()]).map(|_| ())
    });
}

pub(crate) fn emit_media_trace(at_ms: u64, event: &str, detail: &str) {
    emit_log(&format!("MEDIA-TIMELINE: {at_ms} {event} {detail}"));
}

pub(crate) fn emit_event_channel(id: u64, at: u64, cause: &str, sample: Option<&tcp_diagnostics::TcpSnapshot>) {
    let tcp = sample.and_then(|s| serde_json::to_string(s).ok()).unwrap_or_default();
    call_listener("onEventChannel", |env,obj| {
        let cause = env.new_string(cause)?;
        let tcp = env.new_string(tcp)?;
        env.call_method(obj, "onEventChannel", "(JJLjava/lang/String;Ljava/lang/String;)V",
            &[(id as jlong).into(), (at as jlong).into(), (&cause).into(), (&tcp).into()]).map(|_| ())
    });
}

pub(crate) fn emit_state(state: &str, detail: &str) {
    log::info!("STATE engine={} {state}: {detail}", callback_context::current().map(|c|c.generation).unwrap_or(0));
    call_listener("onState", |env, obj| {
        let js = env.new_string(state)?;
        let jd = env.new_string(detail)?;
        env.call_method(
            obj,
            "onState",
            "(Ljava/lang/String;Ljava/lang/String;)V",
            &[(&js).into(), (&jd).into()],
        )
        .map(|_| ())
    });
}

#[allow(clippy::too_many_arguments)]
pub(crate) fn emit_stats(
    fps: i32,
    frames: i64,
    kbps: i64,
    audio_playing: bool,
    ducking: bool,
) {
    call_listener("onStats", |env, obj| {
        env.call_method(
            obj,
            "onStats",
            // Kotlin: onStats(fps:Int, frames:Long, kbps:Long, audioPlaying:Boolean, ducking:Boolean)
            // → I J J Z Z（5 个参数）。**必须严格 5 位**：旧值多写了一个 I（"(IJJIZZ)V"）
            // 导致 GetMethodID 直接失败、onStats 一次都没调到——首页帧率/码率/音频芯片全空
            // （2026-10-25 定谳）。
            "(IJJZZ)V",
            &[
                fps.into(),
                frames.into(),
                kbps.into(),
                jni::sys::jboolean::from(audio_playing).into(),
                jni::sys::jboolean::from(ducking).into(),
            ],
        )
        .map(|_| ())
    });
}

/// Notify Android after a permanent receiver main-audio ownership change.
pub(crate) fn emit_receiver_audio_take(taken: bool) {
    call_listener("onReceiverAudioTake", |env, obj| {
        env.call_method(obj, "onReceiverAudioTake", "(Z)V", &[taken.into()]).map(|_| ())
    });
}

pub(crate) fn emit_media_key(usage: u32) {
    call_listener("onMediaKey", |env, obj| {
        env.call_method(obj, "onMediaKey", "(I)V", &[(usage as jint).into()]).map(|_| ())
    });
}

fn prepare_carwith_dialer() -> Option<GlobalRef> {
    let mut guard = None;
    call_listener("prepareCarWithDialer", |env, obj| env.with_local_frame(2, |env| {
        let check = env.call_method(obj, "prepareCarWithDialer", "()Ljava/util/function/BooleanSupplier;", &[])?.l()?;
        if !check.is_null() { guard = Some(env.new_global_ref(check)?); }
        Ok(())
    }));
    guard
}

fn input_current(guard: &GlobalRef) -> bool {
    with_env(|env| env.call_method(guard.as_obj(), "getAsBoolean", "()Z", &[])?.z()).unwrap_or(false)
}

fn track_input_guard(guard: GlobalRef) -> Arc<dyn Fn() -> bool + Send + Sync> {
    Arc::new(move || input_current(&guard))
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeMhi2qZoomCurrent(
    _env: JNIEnv, _class: JClass, token: jlong,
) -> jboolean {
    if cluster_screen::zoom_current(token as u64) { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeFinishSamsungTrack(
    env: JNIEnv, _class: JClass, attempt: jlong, ticket: jlong, idle: JObject,
) -> jboolean {
    let native = if idle.is_null() { None } else {
        let Ok(guard) = env.new_global_ref(idle) else { return JNI_FALSE; };
        Some(track_input_guard(guard))
    };
    let mut accepted = false;
    carwith_source::with_hub(attempt as u64, |hub| {
        accepted = hub.finish_samsung_track(ticket as u64, native);
    });
    if accepted { JNI_TRUE } else { JNI_FALSE }
}

fn prepare_samsung_track(usage: u32, received: std::time::Instant, guard: Option<&GlobalRef>) -> Option<(u64, GlobalRef)> {
    static SERIAL: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(1);
    let id = SERIAL.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    let mut prepared = None;
    let at = timing::monotonic_nanos().saturating_sub(received.elapsed().as_nanos() as u64);
    call_listener("prepareSamsungTrack", |env, obj| env.with_local_frame(2, |env| {
        let null = JObject::null();
        let current = guard.map_or(&null, |g| g.as_obj());
        let action = env.call_method(obj, "prepareSamsungTrack", "(IJJLjava/util/function/BooleanSupplier;)Ljava/lang/Runnable;",
            &[(usage as jint).into(), (at as jlong).into(), (id as jlong).into(), current.into()])?.l()?;
        if !action.is_null() { prepared = Some(env.new_global_ref(action)?); }
        Ok(())
    }));
    prepared.map(|action| (id, action))
}

fn prepare_bmw_phone_key(usage: u32, received: std::time::Instant) -> Option<GlobalRef> {
    let mut prepared = None;
    let at = timing::monotonic_nanos().saturating_sub(received.elapsed().as_nanos() as u64) / 1_000_000;
    call_listener("prepareBmwPhoneKey", |env, obj| env.with_local_frame(2, |env| {
        let action = env.call_method(obj, "prepareBmwPhoneKey", "(IJ)Ljava/lang/Runnable;",
            &[(usage as jint).into(), (at as jlong).into()])?.l()?;
        if !action.is_null() { prepared = Some(env.new_global_ref(action)?); }
        Ok(())
    }));
    prepared
}

fn prepare_media_key(usage: u32) -> Option<GlobalRef> {
    let mut prepared = None;
    call_listener("prepareMediaKeyInput", |env, obj| env.with_local_frame(2, |env| {
        let action = env.call_method(obj, "prepareMediaKeyInput", "(I)Ljava/lang/Runnable;",
            &[(usage as jint).into()])?.l()?;
        if !action.is_null() { prepared = Some(env.new_global_ref(action)?); }
        Ok(())
    }));
    prepared
}

fn run_media_key(action: GlobalRef) {
    let _ = with_env(|env| env.call_method(action.as_obj(), "run", "()V", &[]).map(|_| ()));
}

pub(crate) fn emit_voice_assistant() {
    call_listener("onVoiceAssistant", |env,obj| env.call_method(obj,"onVoiceAssistant","()V",&[]).map(|_| ()));
}

pub(crate) fn emit_night_mode(night: bool) {
    call_listener("onNightMode", |env, obj| {
        env.call_method(
            obj,
            "onNightMode",
            "(Z)V",
            &[jni::sys::jboolean::from(night).into()],
        )
        .map(|_| ())
    });
}

pub(crate) fn emit_receiver_ui(kind: &str, payload: serde_json::Value) {
    let payload = payload.to_string();
    emit_log(&format!("RECEIVER-UI: {kind} {payload}"));
    call_listener("onReceiverUi", |env, obj| env.with_local_frame(2, |env| {
        let kind = env.new_string(kind)?;
        let payload = env.new_string(payload)?;
        env.call_method(obj, "onReceiverUi", "(Ljava/lang/String;Ljava/lang/String;)V",
            &[(&kind).into(), (&payload).into()]).map(|_| ())
    }));
}

/// Route forceKeyFrame to the active producer: CarWith CMD RESET or Kotlin MediaCodec.
pub(crate) fn emit_force_keyframe() {
    let routed = ENGINE.lock().as_ref().map(|h| h.carwith_source &&
        h.source_tx.send(engine::SourceEvent::RequestCarWithKeyFrame).is_ok()).unwrap_or(false);
    if routed { return; }
    emit_local_keyframe();
}

pub(crate) fn emit_local_keyframe() {
    call_listener("onForceKeyFrame", |env, obj| {
        env.call_method(obj, "onForceKeyFrame", "()V", &[])
            .map(|_| ())
    });
}

pub(crate) fn emit_carlife_media(json: &str, art: Option<&[u8]>) {
    call_listener("onCarLifeMedia", |env, obj| env.with_local_frame(3, |env| {
        let data = env.new_string(json)?;
        let cover = match art {
            Some(bytes) => JObject::from(env.byte_array_from_slice(bytes)?),
            None => JObject::null(),
        };
        env.call_method(obj, "onCarLifeMedia", "(Ljava/lang/String;[B)V", &[(&data).into(), (&cover).into()]).map(|_| ())
    }));
}

pub(crate) fn emit_carlife_status(status: u8) {
    call_listener("onCarLifeStatus", |env, obj| {
        env.call_method(obj, "onCarLifeStatus", "(I)V", &[jni::objects::JValue::Int(status.into())]).map(|_| ())
    });
}

pub(crate) fn emit_carwith_navigation(token:u64, update:Option<&carlife::navigation::NavigationUpdate>, source_reset:bool,
    replay_sampled_at: Option<u64>) {
    if token==0 {return;}
    let payload=if source_reset { r#"{"reset":true}"#.into() }
        else { update.and_then(|n| {
            if let Some(at) = replay_sampled_at {
                let mut value = serde_json::to_value(n).ok()?;
                value["replaySampledAt"] = at.into();
                Some(value.to_string())
            } else { serde_json::to_string(n).ok() }
        }).unwrap_or_else(||"null".into()) };
    call_listener("onCarWithNavigation", |env,obj| {
        let data=env.new_string(payload)?;
        env.call_method(obj,"onCarWithNavigation","(JLjava/lang/String;)V",&[(token as jlong).into(),(&data).into()]).map(|_|())
    });
}

pub(crate) fn emit_iap2_start(id: u64, device: &str, device_name: &str, profile_id: &str, bmw_tracks: bool) {
    call_listener("onIap2Start", |env, obj| {
        let name = env.new_string(device)?;
        let display_name = env.new_string(device_name)?;
        let profile = env.new_string(profile_id)?;
        env.call_method(obj, "onIap2Start", "(JLjava/lang/String;Ljava/lang/String;Ljava/lang/String;Z)V",
            &[(id as jlong).into(), (&name).into(), (&display_name).into(), (&profile).into(),
              (bmw_tracks as jboolean).into()]).map(|_| ())
    });
}

pub(crate) fn emit_iap2_ingress(id: u64, ticket: u64, written_syn_ack: u64, received_at_ms: u64, bytes: &[u8],
                               event: bool, standalone: bool, reply_generation: Option<u64>) -> bool {
    let mut accepted = false;
    call_listener("onIap2Ingress", |env, obj| {
        let data = env.byte_array_from_slice(bytes)?;
        accepted = env.call_method(obj, "onIap2Ingress", "(JJ[BJJZZJ)Z",
            &[(id as jlong).into(), (ticket as jlong).into(), (&data).into(), (written_syn_ack as jlong).into(),
              (received_at_ms as jlong).into(), (event as jboolean).into(), (standalone as jboolean).into(),
              reply_generation.map_or(-1, |generation| generation as jlong).into()])?.z()?;
        Ok(())
    });
    accepted
}

pub(crate) fn emit_iap2_stop(id: u64) {
    call_listener("onIap2Stop", |env, obj| {
        env.call_method(obj, "onIap2Stop", "(J)V", &[(id as jlong).into()]).map(|_| ())
    });
}

pub(crate) struct HudIap2WritePermit {
    listener: GlobalRef,
    stamp: jlong,
}

impl Drop for HudIap2WritePermit {
    fn drop(&mut self) {
        // Release through the exact listener, even if session ownership changed meanwhile.
        let _ = with_env(|env| env.call_method(self.listener.as_obj(), "releaseHudIap2Write", "(J)V",
            &[self.stamp.into()]).map(|_| ()));
    }
}

pub(crate) fn acquire_hud_iap2_write(id: u64, generation: u64, ticket: u64) -> Option<HudIap2WritePermit> {
    let listener = match callback_context::current() {
        Some(context) => context.listener.clone()?,
        None => LISTENER.read().clone()?,
    };
    let stamp = with_env(|env| env.call_method(listener.as_obj(), "acquireHudIap2Write", "(JJJ)J",
        &[(id as jlong).into(), (generation as jlong).into(), (ticket as jlong).into()])?.j())?;
    (stamp != 0).then(|| HudIap2WritePermit { listener, stamp })
}

pub(crate) fn emit_iap2_screen_setup_accepted(id: u64) {
    call_listener("onIap2ScreenSetupAccepted", |env, obj| {
        env.call_method(obj, "onIap2ScreenSetupAccepted", "(J)V", &[(id as jlong).into()]).map(|_| ())
    });
}

pub(crate) fn can_start_iap2_write(id: u64, generation: u64, ticket: u64) -> bool {
    let mut allowed = false;
    call_listener("canStartIap2Write", |env, obj| {
        allowed = env.call_method(obj, "canStartIap2Write", "(JJJ)Z",
            &[(id as jlong).into(), (generation as jlong).into(), (ticket as jlong).into()])?.z()?;
        Ok(())
    });
    allowed
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeCcncWheel(
    _env: JNIEnv, _class: JClass, id: jlong, generation: jlong, gear: jint, speed: jni::sys::jdouble, received_ms: jlong,
) {
    wifi_iap2::update_ccnc_wheel(id as u64, generation as u64, gear, speed, received_ms);
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeWifiIap2PeerSyn(
    _env: JNIEnv, _class: JClass, id: jlong,
) {
    wifi_iap2::peer_syn_accepted(id as u64);
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeSendWifiIap2Detect(
    _env: JNIEnv, _class: JClass, id: jlong, generation: jlong,
) -> jboolean {
    if id > 0 && wifi_iap2::queue_startup_detect(id as u64, generation as u64) { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeSendIap2(
    env: JNIEnv, _class: JClass, id: jlong, generation: jlong, bytes: JByteArray,
    hud_message_id: jint, hud_serial: jlong, ticket: jlong, hud_first: jboolean, first_write_deadline: jlong,
    live_first: jboolean, hud_replay_route: jlong, hud_replay_component: jint, hud_replay_maneuver_index: jint,
    hud_lane_route: jlong, hud_lane_grant: jlong,
) -> jboolean {
    if id <= 0 || first_write_deadline < 0 || hud_replay_route < 0 ||
        hud_lane_route < 0 || hud_lane_grant < 0 || (hud_lane_route == 0) != (hud_lane_grant == 0) { return JNI_FALSE; }
    let replay = if hud_replay_route > 0 {
        let (Ok(component), Ok(maneuver_index)) =
            (u16::try_from(hud_replay_component), u8::try_from(hud_replay_maneuver_index)) else { return JNI_FALSE; };
        Some((hud_replay_route as u64, component, maneuver_index))
    } else { None };
    match env.convert_byte_array(&bytes) {
        Ok(data) => if wifi_iap2::send_packet(id as u64, generation as u64, data, hud_message_id, hud_serial,
            ticket, hud_first != JNI_FALSE, first_write_deadline as u64, live_first != JNI_FALSE, replay,
            (hud_lane_route > 0).then_some((hud_lane_route as u64, hud_lane_grant as u64)))
            { JNI_TRUE } else { JNI_FALSE },
        _ => JNI_FALSE,
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeWifiIap2HudReplayWritten(
    _env: JNIEnv, _class: JClass, id: jlong, route: jlong, component: jint, message_id: jint, maneuver_index: jint,
) -> jboolean {
    let (Ok(component), Ok(message), Ok(maneuver_index)) =
        (u16::try_from(component), u16::try_from(message_id), u8::try_from(maneuver_index)) else {
        return JNI_FALSE;
    };
    if id > 0 && route > 0 && wifi_iap2::hud_replay_written(id as u64, route as u64, component, message, maneuver_index) {
        JNI_TRUE
    } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeCancelWifiIap2Write(
    _env: JNIEnv, _class: JClass, id: jlong, generation: jlong, ticket: jlong,
) {
    if id > 0 && ticket > 0 { wifi_iap2::cancel_pending_start(id as u64, generation as u64, ticket as u64); }
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeWifiIap2HudWriteStarted(
    _env: JNIEnv, _class: JClass, id: jlong, generation: jlong, ticket: jlong,
) -> jboolean {
    wifi_iap2::hud_write_started(id as u64, generation as u64, ticket as u64) as jboolean
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeTakeWifiIap2Writes(
    env: JNIEnv, _class: JClass, id: jlong, generation: jlong,
) -> jlongArray {
    let writes = wifi_iap2::take_write_completions(id as u64, generation as u64);
    if writes.is_empty() { return std::ptr::null_mut(); }
    match env.new_long_array(writes.len() as i32) {
        Ok(result) if env.set_long_array_region(&result, 0, &writes).is_ok() => result.into_raw(),
        _ => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeFinishWifiIap2Ingress(
    _env: JNIEnv, _class: JClass, id: jlong, ticket: jlong,
) {
    if id > 0 && ticket > 0 { wifi_iap2::finish_ingress(id as u64, ticket as u64); }
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeWifiIap2IngressFence(
    _env: JNIEnv, _class: JClass, id: jlong, through: jlong,
) -> jlong {
    wifi_iap2::ingress_fence(id as u64, through as u64) as jlong
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeWifiIap2DestinationCurrent(
    _env: JNIEnv, _class: JClass, id: jlong, generation: jlong,
) -> jboolean {
    if wifi_iap2::destination_current(id as u64, generation as u64) { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeWifiIap2NavigationConfirmed(
    _env: JNIEnv, _class: JClass, id: jlong, generation: jlong, route: jlong,
) -> jboolean {
    if id > 0 && generation >= 0 && route > 0 && wifi_iap2::navigation_confirmed(id as u64, generation as u64, route as u64) {
        JNI_TRUE
    } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeWifiIap2NavigationGrant(
    _env: JNIEnv, _class: JClass, id: jlong, generation: jlong, route: jlong,
) -> jlong {
    if id <= 0 || generation < 0 || route <= 0 { return 0; }
    wifi_iap2::navigation_grant(id as u64, generation as u64, route as u64).unwrap_or(0) as jlong
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeWifiIap2SendCapacity(
    _env: JNIEnv, _class: JClass, id: jlong, generation: jlong,
) -> jint {
    if id <= 0 { return -1; }
    wifi_iap2::send_capacity(id as u64, generation as u64).map_or(-1, |capacity| capacity as jint)
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeMarkWifiIap2Ready(
    _env: JNIEnv, _class: JClass, id: jlong, generation: jlong, ready: jboolean,
) -> jboolean {
    if id > 0 && wifi_iap2::mark_ready_generation(id as u64, Some(generation as u64), ready != JNI_FALSE) {
        JNI_TRUE
    } else { JNI_FALSE }
}
#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeWifiIap2TransportRejection(
    _env: JNIEnv, _class: JClass, id: jlong, generation: jlong, seen_cutoff: jlong,
) -> jlong {
    if id > 0 && generation >= 0 {
        wifi_iap2::transport_rejection(id as u64, generation as u64, seen_cutoff)
    } else { -2 }
}
#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeWifiIap2SilentPeer(
    _env: JNIEnv, _class: JClass, id: jlong,
) -> jboolean {
    if id > 0 && wifi_iap2::silent_peer(id as u64) { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeWifiIap2TrackCurrent(
    _env: JNIEnv, _class: JClass, id: jlong, generation: jlong,
) -> jboolean {
    if id > 0 && generation >= 0 && wifi_iap2::track_current(id as u64, generation as u64) {
        JNI_TRUE
    } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeWifiIap2BarrierReached(
    _env: JNIEnv, _class: JClass, id: jlong, generation: jlong,
) -> jboolean {
    if id > 0 && generation >= 0 && wifi_iap2::barrier_reached(id as u64, generation as u64) {
        JNI_TRUE
    } else { JNI_FALSE }
}
#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeCanKeepWifiSession(
    _env: JNIEnv, _class: JClass,
) -> jboolean { if wifi_iap2::can_keep_session() { JNI_TRUE } else { JNI_FALSE } }

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativePublishCarWithGps(
    env: JNIEnv, _obj: JObject, id: jlong, fields: JLongArray,
) {
    if id <= 0 || !wifi_iap2::is_active(id as u64) { return; }
    let owner = ENGINE.lock().as_ref().and_then(|engine| engine.carwith_source_owner);
    let Some(owner) = owner else { return; };
    let fix = if fields.is_null() { None } else {
        let mut sample = [0; 25];
        if env.get_array_length(&fields).ok() != Some(sample.len() as i32) ||
            env.get_long_array_region(&fields, 0, &mut sample).is_err() { return; }
        Some(sample)
    };
    carwith_source::publish_vehicle_gps(owner, id as u64, fix);
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeSetWifiIap2Phase(
    mut env: JNIEnv, _class: JClass, id: jlong, phase: JString,
) {
    if let Ok(phase)=env.get_string(&phase) { wifi_iap2::set_phase(id as u64,&phase.to_string_lossy()); }
}

pub(crate) fn emit_video_capabilities(hevc_allowed:bool) {
    call_listener("onVideoCapabilities", |env,obj| {
        env.call_method(obj,"onVideoCapabilities","(Z)V", &[(if hevc_allowed {JNI_TRUE} else {JNI_FALSE}).into()]).map(|_|())
    });
}

pub(crate) fn emit_display_size(width: u32, height: u32, max_fps: Option<u32>) {
    call_listener("onDisplaySize", |env, obj| {
        env.call_method(obj, "onDisplaySize", "(III)V", &[(width as jint).into(), (height as jint).into(), (max_fps.unwrap_or(0) as jint).into()]).map(|_| ())
    });
}

pub(crate) fn emit_display_layout(width: u32, height: u32, layout: &display_layout::Layout, right_hand_drive: bool) {
    let v=layout.view; let s=layout.safe;
    call_listener("onDisplayLayout", |env,obj| {
        env.call_method(obj,"onDisplayLayout","(IIIIIIIIIIZIZZ)V", &[
            (width as jint).into(),(height as jint).into(),v.x.into(),v.y.into(),v.w.into(),v.h.into(),
            s.x.into(),s.y.into(),s.w.into(),s.h.into(),(if layout.draw_outside { JNI_TRUE } else { JNI_FALSE }).into(),
            layout.status_bar_edge.unwrap_or(-1).into(),
            (if right_hand_drive { JNI_TRUE } else { JNI_FALSE }).into(),
            (if layout.allows_focus { JNI_TRUE } else { JNI_FALSE }).into(),
        ]).map(|_| ())
    });
}

pub(crate) fn emit_view_area_choices(revision: i64, uuid: &str, targets: &[i32]) {
    call_listener("onViewAreaChoices", |env, obj| env.with_local_frame(2, |env| {
        let display = env.new_string(uuid)?;
        let indices = env.new_int_array(targets.len() as jint)?;
        env.set_int_array_region(&indices, 0, targets)?;
        env.call_method(obj, "onViewAreaChoices", "(JLjava/lang/String;[I)V",
            &[revision.into(), (&display).into(), (&indices).into()]).map(|_| ())
    }));
}

fn with_env<T>(
    f: impl FnOnce(&mut JNIEnv) -> jni::errors::Result<T>,
) -> Option<T> {
    let vm_guard = JAVA_VM.read();
    let vm = vm_guard.as_ref()?;
    // 已 attach 的线程（JNI 调用栈内 / 已挂载 worker）→ 直接用；
    // tokio worker 线程 → daemon 挂载（进程退出不阻塞）。
    // jni 0.21：attach_current_thread_as_daemon 返回 JNIEnv（非 AttachGuard），无需 unsafe。
    let (mut env, owned) = match vm.get_env() {
        Ok(env) => (env, false),
        Err(_) => (vm.attach_current_thread_as_daemon().ok()?, true),
    };
    let result = f(&mut env);
    // **必须清理 Pending Java Exception**：JNI 调用失败（如方法签名不对 / 业务异常）后，
    // 异常会挂在这个线程上，下一次该线程的任何 JNI 调用（emit_log / openTcpFd …）都会
    // 立即失败甚至崩——必须 exception_clear 掉（2026-10-25 加固）。
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_describe();
        let _ = env.exception_clear();
    }
    // 本地引用只在本次 f 内使用；线程 attach 生命周期由 daemon 管理，无需 detach。
    let _ = owned;
    result.ok()
}

fn call_listener(method: &str, f: impl FnOnce(&mut JNIEnv, &JObject) -> jni::errors::Result<()>) {
    // Task-local capture also applies to aborted futures' destructors and panic watchers.
    if let Some(context) = callback_context::current() {
        if let Some(global) = context.listener.as_ref() {
            let _ = with_env(|env| f(env, global.as_obj()));
        }
        return;
    }
    // Engine state without an owner must never terminate whichever session happens to be current.
    if matches!(method, "onState" | "onReceiverAudioTake" | "onM2ProAudio" | "onCarLifeMedia" | "onCarLifeStatus") { return; }
    let guard = LISTENER.read();
    let Some(global) = guard.as_ref() else { return };
    let _ = with_env(|env| f(env, global.as_obj()));
}

fn verify_mfi_sap(certificate: &[u8], transcript: &[u8; 64], signature: &[u8]) -> Option<bool> {
    let mut verified = None;
    call_listener("verifyMfiSap", |env, obj| env.with_local_frame(3, |env| {
        let certificate = env.byte_array_from_slice(certificate)?;
        let transcript = env.byte_array_from_slice(transcript)?;
        let signature = env.byte_array_from_slice(signature)?;
        verified = Some(env.call_method(obj, "verifyMfiSap", "([B[B[B)Z",
            &[(&certificate).into(), (&transcript).into(), (&signature).into()])?.z()?);
        Ok(())
    }));
    verified
}

/// All self-rendered gestures use the same generation-aware callback.
fn emit_touch_frame(generation: u64, input: TouchInput) {
    let Some(grant) = input.grant.as_ref() else { return };
    let (width, height) = input.mapped_size.unwrap_or_default();
    let guard = TOUCH_LISTENER.read();
    let Some(global) = guard.as_ref() else { return };
    let single = airplay::TouchPoint { id: 0, x: input.x, y: input.y };
    let input_points = if input.pointers.is_empty() { std::slice::from_ref(&single) } else { &input.pointers };
    let mut points = [0; 16 * 3];
    let Some(points) = points.get_mut(..input_points.len() * 3) else { return };
    for (dst, point) in points.chunks_exact_mut(3).zip(input_points) {
        dst.copy_from_slice(&[point.id as jint, point.x as jint, point.y as jint]);
    }
    let _ = with_env(|env| env.with_local_frame(2, |env| {
        let packed = env.new_int_array(points.len() as i32)?;
        env.set_int_array_region(&packed, 0, points)?;
        env.call_method(
            global.as_obj(), "onTouchFrame", "(JJIII[I)V",
            &[(generation as jlong).into(), (grant.generation as jlong).into(),
                (width as jint).into(), (height as jint).into(), (input.action as jint).into(), (&packed).into()],
        ).map(|_| ())
    }));
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeTouchGrantCurrent(
    _env: JNIEnv, _class: JClass, generation: jlong, grant: jlong,
) -> jboolean {
    let pipeline = {
        let engine = ENGINE.lock();
        let Some(engine) = engine.as_ref().filter(|engine| engine.voice_input.token == generation as u64 &&
            !engine.shutdown.requested()) else { return JNI_FALSE };
        engine.pipeline.clone()
    };
    let modes = pipeline.lock().touch_modes.upgrade();
    if modes.is_some_and(|modes| modes.lock().can_restore_screen(grant as u64)) { JNI_TRUE } else { JNI_FALSE }
}

// ---------------------------------------------------------------- socket 供给器

/// Kotlin SocketProvider（carNetwork 绑定的 socket 工厂）→ Rust trait 实现。
struct JniSocketProvider {
    vm: jni::JavaVM,
    obj: GlobalRef,
}

impl JniSocketProvider {
    fn call_fd(&self, method: &str, host: &str, port: u16, timeout_ms: u32) -> Option<RawFd> {
        let mut env = self.vm.attach_current_thread_as_daemon().ok()?;
        let jhost = env.new_string(host).ok()?;
        let fd: jint = env
            .call_method(
                self.obj.as_obj(),
                method,
                "(Ljava/lang/String;II)I",
                &[
                    (&jhost).into(),
                    (port as jint).into(),
                    (timeout_ms as jint).into(),
                ],
            )
            .ok()?
            .i()
            .ok()?;
        if fd < 0 {
            None
        } else {
            Some(fd as RawFd)
        }
    }
}

impl SocketProvider for JniSocketProvider {
    fn bind_timing_network(&self, socket: &std::net::UdpSocket) -> std::io::Result<()> {
        use std::os::unix::io::AsRawFd;
        let mut env = self.vm.attach_current_thread_as_daemon().map_err(std::io::Error::other)?;
        let bound = env.call_method(self.obj.as_obj(), "bindTimingFd", "(I)Z", &[socket.as_raw_fd().into()])
            .and_then(|value| value.z()).map_err(std::io::Error::other)?;
        if bound { Ok(()) } else { Err(std::io::Error::other("session Wi-Fi bind failed")) }
    }

    fn pairing_recovery_pending(&self) -> bool {
        let Ok(mut env) = self.vm.attach_current_thread_as_daemon() else { return false };
        env.call_method(self.obj.as_obj(), "pairingRecoveryPending", "()Z", &[])
            .and_then(|value| value.z()).unwrap_or(false)
    }

    fn pairing_recovery_bluetooth(&self) -> bool {
        let Ok(mut env) = self.vm.attach_current_thread_as_daemon() else { return false };
        env.call_method(self.obj.as_obj(), "pairingRecoveryBluetooth", "()Z", &[])
            .and_then(|value| value.z()).unwrap_or(false)
    }

    fn pairing_recovery_allowed(&self, begin: bool, wifi_id: u64) -> bool {
        let Ok(mut env) = self.vm.attach_current_thread_as_daemon() else { return false };
        env.call_method(self.obj.as_obj(), "pairingRecoveryAllowed", "(ZJ)Z", &[jni::objects::JValue::Bool(begin as u8), (wifi_id as i64).into()])
            .and_then(|value| value.z()).unwrap_or(false)
    }

    fn open_tcp(&self, host: &str, port: u16, timeout_ms: u32) -> Option<TcpStream> {
        let fd = self.call_fd("openTcpFd", host, port, timeout_ms)?;
        unsafe {
            let std_stream = std::net::TcpStream::from_raw_fd(fd);
            let _ = std_stream.set_nonblocking(true);
            let _ = std_stream.set_nodelay(true);
            TcpStream::from_std(std_stream).ok()
        }
    }

    fn open_udp(&self, host: &str, port: u16) -> Option<UdpSocket> {
        // 注意 Kotlin 侧 openUdpFd(host, port) 只有两个参数，签名为 (Ljava/lang/String;I)I
        let mut env = self.vm.attach_current_thread_as_daemon().ok()?;
        let jhost = env.new_string(host).ok()?;
        let fd: jint = env
            .call_method(
                self.obj.as_obj(),
                "openUdpFd",
                "(Ljava/lang/String;I)I",
                &[(&jhost).into(), (port as jint).into()],
            )
            .ok()?
            .i()
            .ok()?;
        if fd < 0 {
            return None;
        }
        unsafe {
            let std_udp = std::net::UdpSocket::from_raw_fd(fd as RawFd);
            let _ = std_udp.set_nonblocking(true);
            UdpSocket::from_std(std_udp).ok()
        }
    }
}

// ---------------------------------------------------------------- JNI 导出

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeInitLogger(
    env: JNIEnv,
    bridge: JObject,
) {
    *JAVA_VM.write() = Some(env.get_java_vm().expect("JavaVM 获取失败"));
    *TRANSCODER_BRIDGE.write()=env.new_global_ref(bridge).ok();
    // logcat 写会阻塞，统一交给 async_logger 的工作线程；实时回路只入队。
    async_logger::init();
    media_log::init();
    // 崩溃取证：默认 panic hook 写 stderr，Android 应用进程的 stderr 基本看不到。
    // 换成打到 logcat（tag HyperCar-Core）后，App 侧用 Shizuku 跑 `logcat -s HyperCar-Core`
    // 就能把「哪一行 panic 的」抓进导出日志（现场 2026-10-23 20:30 崩得无声无息）。
    // 这里只用 liblog，不碰 JNI——panic 钩子里调 JNI 有死锁风险。
    // 进程马上要没了，不能等队列：直接同步写一行。
    std::panic::set_hook(Box::new(|info| {
        async_logger::write_now(log::Level::Error, &format!("PANIC: {info}"));
    }));
    log::info!("HyperCar Rust 核心层已初始化（协商下沉版）");
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeFlushMediaDiagnosticsForExport(
    _env: JNIEnv, _class: JClass,
) {
    media_log::flush_for_export();
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeSetListener(
    env: JNIEnv,
    _class: JClass,
    listener: JObject,
) {
    let mut guard = LISTENER.write();
    *guard = if listener.is_null() {
        None
    } else {
        Some(env.new_global_ref(listener).expect("GlobalRef 创建失败"))
    };
}

/// 装/卸车机触摸监听器（自绘界面的 HID 手势通过 `onTouchFrame` 回调）。
#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeSetTouchListener(
    env: JNIEnv,
    _class: JClass,
    listener: JObject,
) {
    let mut guard = TOUCH_LISTENER.write();
    *guard = if listener.is_null() {
        None
    } else {
        Some(env.new_global_ref(listener).expect("TouchListener GlobalRef 创建失败"))
    };
}

fn resolve_carwith_source_mode(size: (u32, u32), fps: u32) -> Option<carlife::CarWithVideoMode> {
    let (width, height) = size;
    if !(2..=16_384).contains(&width) || !(2..=16_384).contains(&height) || !(1..=60).contains(&fps) {
        return None;
    }
    let bridge = TRANSCODER_BRIDGE.read().clone()?;
    let [w, h, rate] = with_env(|env| env.with_local_frame(2, |env| {
        let result = env.call_method(bridge.as_obj(), "resolveCarWithSourceMode", "(III)[I",
            &[(width as jint).into(), (height as jint).into(), (fps as jint).into()])?.l()?;
        let mut mode = [0; 3];
        env.get_int_array_region(&JIntArray::from(result), 0, &mut mode)?;
        Ok(mode)
    }))?;
    if !(2..=width.min(2560) as jint).contains(&w) || !(2..=height.min(2560) as jint).contains(&h) ||
        w % 2 != 0 || h % 2 != 0 || !(1..=fps as jint).contains(&rate) {
        return None;
    }
    Some(((w as u32, h as u32), rate as u32))
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativePrepareCarWith(
    mut env:JNIEnv, _class:JClass, json:JString, owner:jlong, cached_width:jint, cached_height:jint, validator:JObject,
)->jboolean {
    let result=std::panic::catch_unwind(std::panic::AssertUnwindSafe(||->Result<(),String>{
        let text:String=env.get_string(&json).map_err(|e|e.to_string())?.into();
        let cfg:engine::EngineConfig=serde_json::from_str(&text).map_err(|e|e.to_string())?;
        let canvas = if (cfg.system_carlife_source || cfg.denso_outback_hint) && (2..=8192).contains(&cached_width) &&
            (2..=8192).contains(&cached_height) && !validator.is_null() {
            let validator = env.new_global_ref(validator).map_err(|e| e.to_string())?;
            Some(carlife::SystemCanvasHint {
                size: (cached_width as u32, cached_height as u32),
                is_current: Arc::new(move || with_env(|env|
                    env.call_method(validator.as_obj(), "isCurrent", "()Z", &[])?.z()
                ).unwrap_or(false)),
            })
        } else { None };
        let source_budget = (cfg.carlife_source && !cfg.system_carlife_source && !cfg.denso_outback_hint)
            .then(|| carlife::CarWithSourcePolicy::new(resolve_carwith_source_mode));
        let _entered=TOKIO_RT.enter();
        carwith_source::prepare(owner as u64,&cfg,canvas,source_budget)
    }));
    match result {Ok(Ok(()))=>JNI_TRUE, error=>{emit_log(&format!("CARWITH-SOURCE: prepare failed: {error:?}"));JNI_FALSE}}
}
#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeStopCarWith(
    _env:JNIEnv,_class:JClass,owner:jlong,
) {carwith_source::stop(owner as u64);}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeCarWithInitialLaunchFinished(
    _env: JNIEnv, _class: JClass, owner: jlong,
) {
    carwith_source::initial_launch_finished(owner as u64);
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeCarWithNeedsInitialEntry(
    _env: JNIEnv, _class: JClass, owner: jlong,
) -> jboolean {
    jboolean::from(carwith_source::needs_initial_entry(owner as u64))
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeHonorSplash(
    _env: JNIEnv, _class: JClass, owner: jlong, ticket: jlong,
) -> jlong {
    carwith_source::honor_splash(owner as u64, ticket as u64) as jlong
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeCarWithReopenCurrent(
    _env: JNIEnv, _class: JClass, owner: jlong, ticket: jlong,
) -> jboolean {
    jboolean::from(carwith_source::reopen_ticket_is_current(owner as u64, ticket as u64))
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeSystemListenerRefused(
    _env: JNIEnv, _class: JClass, owner: jlong, ticket: jlong,
) -> jboolean {
    jboolean::from(carwith_source::system_listener_refused(owner as u64, ticket as u64))
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeCarWithSubmitReopen(
    _env: JNIEnv, _class: JClass, owner: jlong, ticket: jlong,
) -> jboolean {
    jboolean::from(carwith_source::submit_reopen(owner as u64, ticket as u64))
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeCarWithFinishReopen(
    _env: JNIEnv, _class: JClass, owner: jlong, ticket: jlong,
) {
    carwith_source::finish_reopen(owner as u64, ticket as u64);
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeStart(
    env: JNIEnv,
    _class: JClass,
    config_json: JString,
    control_fd: jint,
    socket_provider: JObject,
) -> jboolean {
    let _lifecycle = ENGINE_LIFECYCLE.lock();
    let context = callback_context::Context::new(LISTENER.read().clone());
    callback_context::sync_scope(context, || {
        // 任何 panic 都不得越过 JNI 边界：一旦越过（哪怕 panic=unwind）Rust 会 abort 整个进程，
        // 现场只剩「进程消失 + 内存日志全丢」。这里兜住，翻译成 JNI_FALSE + 一条日志。
        let outcome = std::panic::catch_unwind(std::panic::AssertUnwindSafe(move || {
            native_start_impl(env, config_json, control_fd, socket_provider)
        }));
        match outcome {
            Ok(value) => value,
            Err(payload) => {
                let detail = payload
                    .downcast_ref::<&str>()
                    .map(|s| (*s).to_string())
                    .or_else(|| payload.downcast_ref::<String>().cloned())
                    .unwrap_or_else(|| "未知 panic".to_string());
                emit_log(&format!("nativeStart 内部 panic（已兜住，进程未退出）：{detail}"));
                emit_state("failed", "核心层启动时 panic（详见日志）");
                JNI_FALSE
            }
        }
    })
}

fn native_start_impl(
    mut env: JNIEnv,
    config_json: JString,
    control_fd: jint,
    socket_provider: JObject,
) -> jboolean {
    if control_fd < 0 {
        emit_log("controlFd 非法");
        return JNI_FALSE;
    }
    let std_stream = unsafe { std::net::TcpStream::from_raw_fd(control_fd as RawFd) };
    // Own the descriptor before any fallible operation; failure closes it through RAII.
    if !stop_engine(false) {
        emit_log("nativeStart: 旧引擎尚未退出，拒绝重叠启动");
        return JNI_FALSE;
    }

    let config_str: String = match env.get_string(&config_json) {
        Ok(s) => s.into(),
        Err(_) => return JNI_FALSE,
    };
    let mut cfg: engine::EngineConfig = match serde_json::from_str(&config_str) {
        Ok(c) => c,
        Err(e) => {
            emit_log(&format!("引擎配置解析失败: {e}"));
            return JNI_FALSE;
        }
    };
    emit_log("nativeStart: 配置已解析，开始接管控制 FD");

    // 控制 FD → 非阻塞 tokio TcpStream（所有权移交 Rust）
    //
    // **必须在 tokio runtime 上下文里做 `from_std`**：tokio 的文档明确写着
    // 「This function panics if thread-local runtime is not set」——而本函数是被 Kotlin
    // 的 IO 线程（Dispatchers.IO）直接调进来的，不是 tokio worker，没有线程局部 runtime。
    // 2026-10-23 20:44 的秒崩就死在这一行：日志停在「CORE: 调用 nativeStart」，之后
    // 一条 CORE 都没有（'there is no reactor running' panic → abort）。这里显式 enter()。
    let control_stream = {
        if let Err(error) = std_stream.set_nonblocking(true) {
            emit_log(&format!("控制 FD 设置非阻塞失败: {error}"));
            return JNI_FALSE;
        }
        let _ = std_stream.set_nodelay(true);
        let _enter = TOKIO_RT.enter();
        match TcpStream::from_std(std_stream) {
            Ok(s) => s,
            Err(e) => {
                emit_log(&format!("控制 FD 转换失败: {e}"));
                return JNI_FALSE;
            }
        }
    };
    emit_log("nativeStart: 控制 FD 已注册到 tokio");

    let vm = match env.get_java_vm() {
        Ok(vm) => vm,
        Err(_) => return JNI_FALSE,
    };
    let factory_obj = match env.new_global_ref(socket_provider) {
        Ok(g) => g,
        Err(_) => return JNI_FALSE,
    };
    let factory: Arc<dyn SocketProvider> = Arc::new(JniSocketProvider {
        vm,
        obj: factory_obj,
    });

    let (source_tx, source_rx) = mpsc::unbounded_channel::<engine::SourceEvent>();
    // A stop supersedes pending starts, even when the video source queue is backed up.
    let (ringtone, ring_state) = tokio::sync::watch::channel(0i64);
    let carwith_source = cfg.carlife_source;
    let carwith_source_owner = carwith_source.then_some(cfg.carwith_source_owner);
    let carwith_touch_source = cfg.carlife_source.then(|| source_tx.clone());
    let (touch_tx, mut touch_rx) = mpsc::unbounded_channel::<TouchInput>();
    let (key_tx, key_rx) = mpsc::unbounded_channel::<media_key::QueuedKey>();
    let voice_input=voice_key::Input::new(key_tx.clone());
    cfg.input_generation=voice_input.token;
    let touch_generation = voice_input.token;
    // 车机 HID 触摸 → Kotlin：airplay::handle_hid_report 只负责换算坐标与边沿，
    // 投递到这里后由独立任务回调监听器（P1 喂 Compose 首页，P2 注入 D2）。
    // 通道随引擎重建；监听器是独立 GlobalRef，不随引擎重启丢失。
    TOKIO_RT.spawn(callback_context::inherit(async move {
        while let Some(t) = touch_rx.recv().await {
            if let Some(source) = &carwith_touch_source {
                let _ = source.send(engine::SourceEvent::CarWithTouch(t));
            } else {
                emit_touch_frame(touch_generation, t);
            }
        }
    }));
    // Self-rendered media still uses source_tx/source_rx; CarWith routes only its own input above.
    // Wait for the actual encoder canvas. The requested size can differ after fallback.
    let touch_size = Arc::new(parking_lot::Mutex::new((0, 0)));
    let touch_size_engine = touch_size.clone();
    let pipeline = Arc::new(parking_lot::Mutex::new(pipeline::Pipeline::new()));
    let engine_pipeline = pipeline.clone();
    let receiver_audio_generation = Arc::new(std::sync::atomic::AtomicU64::new(0));
    let generation_for_engine = receiver_audio_generation.clone();
    let playback_fence = Arc::new(audio_resource::PlaybackFence::default());
    let fence_for_engine = playback_fence.clone();
    let shutdown = Arc::new(shutdown::EngineShutdown::new());

    let stop_run = shutdown.clone();
    let completion = shutdown::CompletionGuard(shutdown.clone());
    let stop_result = shutdown.clone();
    let touch_tx_engine = touch_tx.clone();
    let key_tx_engine = key_tx.clone();
    let mut engine_context = callback_context::current().expect("nativeStart callback context");
    engine_context.audio_shutdown = Some(shutdown.clone());
    let engine_task = callback_context::sync_scope(engine_context, || TOKIO_RT.spawn(callback_context::inherit(async move {
        let _completion = completion;
        let result = engine::run_engine(
            cfg,
            control_stream,
            factory,
            touch_tx_engine,
            key_tx_engine,
            key_rx,
            source_rx,
            ring_state,
            stop_run,
            touch_size_engine,
            engine_pipeline,
            generation_for_engine,
            fence_for_engine,
        )
        .await;
        if let Err(e) = &result {
            emit_log(&format!("引擎退出: {e}"));
            if !stop_result.requested() { emit_state("failed", e); }
        }
    })));
    let abort = engine_task.abort_handle();
    // panic 隔离看门狗：Cargo 已去掉 panic = "abort"，任务内 panic 由 tokio 捕获在
    // JoinHandle 里。这里把它报成「会话失败」并留日志，而不是让进程无声消失。
    TOKIO_RT.spawn(callback_context::inherit(async move {
        if let Err(join_error) = engine_task.await {
            if join_error.is_cancelled() { return; }
            emit_log(&format!("引擎任务异常退出: {join_error}"));
            emit_state("failed", "核心层内部异常（panic），请导出日志");
        }
    }));

    // 发送端留在句柄里（触摸/按键通道 P1 起接给自绘 UI）
    // 发送端留在句柄里，供 nativePushVideoFrame / nativePushAudioPcm 投喂数据
    *ENGINE.lock() = Some(EngineHandle {
        ringtone,
        receiver_audio_generation,
        playback_fence,
        voice_input,
        shutdown,
        abort,
        source_tx,
        carwith_source,
        carwith_source_owner,
        touch_size,
        pipeline,
    });

    emit_log("nativeStart: 引擎任务已派生");
    emit_state("starting", "核心层引擎已启动");
    JNI_TRUE
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeStop(
    _env: JNIEnv,
    _class: JClass,
) {
    let _lifecycle = ENGINE_LIFECYCLE.lock();
    stop_engine(false);
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeStopGracefully(
    _env: JNIEnv, _class: JClass,
) -> jboolean { let _lifecycle = ENGINE_LIFECYCLE.lock(); if stop_engine(true) { JNI_TRUE } else { JNI_FALSE } }

fn stop_engine(graceful: bool) -> bool {
    if graceful && ENGINE.lock().is_none() {
        emit_log("SESSION-CLOSE: skip TEARDOWN reason=no_engine");
        return true;
    }
    shutdown::stop_retaining(&ENGINE, |handle| {
        handle.shutdown.request(graceful);
        // Include all cleanup phases and leave time for the final session reply.
        let budget_ms = if graceful {
            engine::MEDIA_SHUTDOWN_BUDGET_MS + airplay::GRACEFUL_RTSP_CLOSE_BUDGET_MS + 500
        } else { 2_000 };
        let done = handle.shutdown.wait_done(std::time::Duration::from_millis(budget_ms));
        if !done {
            emit_log("SESSION-CLOSE: 旧引擎停止超时，强制取消");
            handle.abort.abort();
        }
        let done = done || handle.shutdown.wait_done(std::time::Duration::from_millis(300));
        emit_log(&format!("SESSION-CLOSE: 引擎清理 completed={done} retained={} graceful={graceful}", !done));
        done
    })
}

/// 投喂一帧 H.264（Annex B，来自本机 MediaCodec 的编码输出）。
#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativePushVideoFrame(
    env: JNIEnv,
    _class: JClass,
    data: JByteArray,
    pts_us: jlong,
) {
    // The legacy input accepts relative PTS. Only its JNI arrival is on our clock.
    let entered = tokio::time::Instant::now();
    let Ok(len) = env.get_array_length(&data) else {
        return;
    };
    if len <= 0 {
        return;
    }
    let mut buf = vec![0i8; len as usize];
    if env.get_byte_array_region(&data, 0, &mut buf).is_err() {
        return;
    }
    let bytes: Vec<u8> = buf.into_iter().map(|b| b as u8).collect();
    if let Some(handle) = ENGINE.lock().as_ref() {
        let _ = handle.source_tx.send(engine::SourceEvent::VideoFrameTagged {
            pts_us: pts_us.max(0) as u64,
            data: bytes,
            codec: video_format::VideoCodec::H264,
            origin: video_format::FrameOrigin::Live,
            projection_trace: 0,
            source_at: Some(entered),
        });
    }
}

fn owns_self_rendered_video(engine_token: u64, source_token: jlong, stopping: bool) -> bool {
    source_token > 0 && source_token as u64 == engine_token && !stopping
}

#[cfg(test)]
#[test]
fn self_rendered_video_rejects_retired_and_unbound_sources() {
    assert!(owns_self_rendered_video(8, 8, false));
    assert!(!owns_self_rendered_video(8, 7, false));
    assert!(!owns_self_rendered_video(8, 8, true));
    assert!(!owns_self_rendered_video(0, 0, false));
}

// SpikeCaster uses Android Surface timestamps (CLOCK_MONOTONIC). A pre-return
// picture may leave MediaCodec after the grant. Never let a missing or future
// timestamp move the frame past its JNI arrival, and keep the wire PTS intact.
fn surface_frame_time(entered: tokio::time::Instant, mono_ns: u64, pts_us: jlong) -> tokio::time::Instant {
    if pts_us <= 0 { return entered; }
    let age = mono_ns.saturating_sub((pts_us as u64).saturating_mul(1_000));
    entered.checked_sub(std::time::Duration::from_nanos(age)).unwrap_or(entered)
}

/// Codec-tagged Annex B from the self-rendered screen: 0=H.264, 1=HEVC.
#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativePushVideoFrameWithCodec(
    env: JNIEnv, _class: JClass, data: JByteArray, pts_us: jlong, codec: jint,
    trace_id: jlong, source_token: jlong,
) {
    let entered = tokio::time::Instant::now();
    let source_at = surface_frame_time(entered, timing::monotonic_nanos(), pts_us);
    let Some(codec) = video_format::VideoCodec::from_id(codec) else { return; };
    let Ok(bytes) = env.convert_byte_array(&data) else { return; };
    if bytes.is_empty() { return; }
    if let Some(handle) = ENGINE.lock().as_ref().filter(|handle|
        owns_self_rendered_video(handle.voice_input.token, source_token, handle.shutdown.requested())
    ) {
        let _ = handle.source_tx.send(engine::SourceEvent::VideoFrameTagged {
            pts_us: pts_us.max(0) as u64,
            data: bytes,
            codec,
            origin: video_format::FrameOrigin::Live,
            projection_trace: trace_id.max(0) as u64,
            source_at: Some(source_at),
        });
    }
}

/// 投喂编码画面的新尺寸（对齐 AirPlay VideoConfig）。
#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeSetVideoSize(
    _env: JNIEnv,
    _class: JClass,
    width: jint,
    height: jint,
    source_token: jlong,
) {
    if let Some(handle) = ENGINE.lock().as_ref().filter(|handle|
        owns_self_rendered_video(handle.voice_input.token, source_token, handle.shutdown.requested())
    ) {
        *handle.touch_size.lock() = (width.max(2) as u32, height.max(2) as u32);
        let _ = handle.source_tx.send(engine::SourceEvent::EncoderResolution {
            width: width.max(2) as u32,
            height: height.max(2) as u32,
            carwith: false,
            source_epoch: None,
        });
    }
}

/// 投喂一包 PCM（16-bit 小端交错；用于把手机音频送进 AirPlay 音频流）。
#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativePushAudioPcm(
    env: JNIEnv,
    _class: JClass,
    pcm: JShortArray,
    rate: jint,
    channels: jint,
    capture_nanos: jlong,
) {
    let Ok(len) = env.get_array_length(&pcm) else {
        return;
    };
    if len <= 0 {
        return;
    }
    let mut buf = vec![0i16; len as usize];
    if env.get_short_array_region(&pcm, 0, &mut buf).is_err() {
        return;
    }
    let bytes: Vec<u8> = buf.iter().flat_map(|s| s.to_le_bytes()).collect();
    if let Some(handle) = ENGINE.lock().as_ref() {
        let _ = handle.source_tx.send(engine::SourceEvent::AudioData {
            tts: false,
            rate: rate.max(8000) as u32,
            channels: channels.clamp(1, 2) as u8,
            received_at: std::time::Instant::now(),
            capture_nanos: u64::try_from(capture_nanos).ok().filter(|value| *value != 0),
            media_lane: None,
            data: bytes,
        });
    }
}

fn navigation_audio_format(rate:jint,channels:jint,samples:Option<usize>)->Option<(u32,u8)> {
    if !(4000..=96000).contains(&rate) || !(1..=2).contains(&channels) {return None;}
    if samples.is_some_and(|count|count==0 || count%channels as usize!=0) {return None;}
    Some((rate as u32,channels as u8))
}
fn navigation_audio_event(rate:jint,channels:jint,pcm:Option<&[i16]>)->Option<engine::SourceEvent> {
    let (rate,channels)=navigation_audio_format(rate,channels,pcm.map(<[i16]>::len))?;
    Some(match pcm {
        None=>engine::SourceEvent::audio_init(true, rate, channels),
        Some(pcm)=>engine::SourceEvent::AudioData{received_at:std::time::Instant::now(),capture_nanos:None,media_lane:None,tts:true,rate,channels,data:pcm.iter().flat_map(|s|s.to_le_bytes()).collect()},
    })
}
fn send_navigation_audio(event:engine::SourceEvent) {
    if let Some(handle)=ENGINE.lock().as_ref().filter(|h|!h.shutdown.requested()) {let _=handle.source_tx.send(event);}
}
/// UID-isolated self-rendered navigation; media capture keeps its existing lane.
#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeStartNavigationAudio(
    _env:JNIEnv,_class:JClass,rate:jint,channels:jint,
) {
    if let Some(event)=navigation_audio_event(rate,channels,None) {send_navigation_audio(event);}
}
#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativePushNavigationAudioPcm(
    env:JNIEnv,_class:JClass,pcm:JShortArray,rate:jint,channels:jint,
) {
    let Ok(len)=env.get_array_length(&pcm) else {return;};
    if navigation_audio_format(rate,channels,Some(len as usize)).is_none() {return;}
    let mut samples=vec![0i16;len as usize];
    if env.get_short_array_region(&pcm,0,&mut samples).is_err() {return;}
    if let Some(event)=navigation_audio_event(rate,channels,Some(&samples)) {send_navigation_audio(event);}
}
#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeStopNavigationAudio(
    _env:JNIEnv,_class:JClass,
) {send_navigation_audio(engine::SourceEvent::AudioStop{tts:true});}
#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeResetNavigationAudio(
    _env:JNIEnv,_class:JClass,
) {send_navigation_audio(engine::SourceEvent::ResetNavigationAudio);}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeBeginNavigationRoute(
    _env: JNIEnv, _cls: JClass,
) { send_navigation_audio(engine::SourceEvent::NavigationRouteStarted); }

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeEndNavigationRoute(
    _env: JNIEnv, _class: JClass,
) { send_navigation_audio(engine::SourceEvent::NavigationRouteEnded); }

#[cfg(test)]
mod navigation_audio_jni_tests {
    use super::*;
    #[test] fn navigation_pcm_rejects_invalid_format_and_incomplete_interleaved_frames() {
        for rate in [4000,16000,48000,96000] {
            for channels in [1,2] {assert_eq!(navigation_audio_format(rate,channels,Some(8)),Some((rate as u32,channels as u8)));}
        }
        for (rate,channels,samples) in [(3999,1,8),(96001,1,8),(48000,0,8),(48000,3,8),(48000,2,3),(48000,1,0)] {
            assert_eq!(navigation_audio_format(rate,channels,Some(samples)),None);
        }
        assert_eq!(navigation_audio_format(48000,2,None),Some((48000,2)));
    }
    #[test] fn navigation_events_preserve_pcm_and_use_only_the_tts_lane() {
        assert!(matches!(navigation_audio_event(48000,2,None),Some(engine::SourceEvent::AudioInit{tts:true,rate:48000,channels:2,..})));
        assert!(matches!(navigation_audio_event(16000,1,Some(&[1,-2])),Some(engine::SourceEvent::AudioData{tts:true,rate:16000,channels:1,data,..}) if data==[1,0,254,255]));
        assert!(navigation_audio_event(48000,2,Some(&[1])).is_none());
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeIsRunning(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    if ENGINE.lock().is_some() {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

/// Request audio for a fresh playback action; this does not directly enable RTP.
#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeRequestAudioOwnership(
    _env: JNIEnv, _class: JClass,
) -> jboolean {
    if ENGINE.lock().as_ref().is_some_and(|h| {
        let intent = audio_resource::PlaybackIntent::play(&h.receiver_audio_generation);
        !h.shutdown.requested() && h.source_tx.send(engine::SourceEvent::RequestAudioOwnership(intent, std::time::Instant::now())).is_ok()
    }) {
        JNI_TRUE
    } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeSetCarRingtone(
    _env: JNIEnv, _class: JClass, state: jlong,
) -> jboolean {
    ENGINE.lock().as_ref().is_some_and(|h| !h.shutdown.requested()
        && h.ringtone.send_if_modified(|old| {
            if *old == state { return false; }
            *old = state;
            true
        })) as jboolean
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeNotifyMediaPlayback(
    _env: JNIEnv, _class: JClass, playing: jboolean, stopped: jboolean, player: jlong,
) -> jboolean {
    ENGINE.lock().as_ref().is_some_and(|h| {
        if h.shutdown.requested() { return false; }
        let at = std::time::Instant::now();
        let playing = playing == JNI_TRUE;
        // Do not wait for the video/PCM dispatcher before invalidating an in-flight claim.
        if !playing { h.playback_fence.pause(at); }
        h.source_tx.send(engine::SourceEvent::PhoneMediaPlayback { playing, stopped: stopped == JNI_TRUE, player, at }).is_ok()
    }) as jboolean
}

// The gateway writer can survive an AirPlay reconnect. Only its original engine
// may see the successful write. A notification never dispatches another key.
fn notify_gateway_track_skip(owner: &Arc<shutdown::EngineShutdown>, at: std::time::Instant) -> bool {
    ENGINE.lock().as_ref().is_some_and(|h| Arc::ptr_eq(owner, &h.shutdown) && h.carwith_source &&
        owner.accepts_key(at) && h.source_tx.send(engine::SourceEvent::TrackSkip { at }).is_ok())
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeNotifyTrackSkip(
    _env: JNIEnv, _class: JClass, dispatched_nanos: jlong,
) -> jboolean {
    let Some(at) = media_key::skip::receipt(dispatched_nanos as u64, timing::monotonic_nanos(), std::time::Instant::now())
        else { return JNI_FALSE; };
    ENGINE.lock().as_ref().is_some_and(|h| h.shutdown.accepts_key(at) &&
        h.source_tx.send(engine::SourceEvent::TrackSkip { at }).is_ok()) as jboolean
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeNotifyMediaBoundary(
    _env: JNIEnv, _class: JClass, track_changed: jboolean, player: jlong, restart: jboolean,
) -> jboolean {
    ENGINE.lock().as_ref().is_some_and(|h| !h.shutdown.requested()
        && h.source_tx.send(engine::SourceEvent::PhoneMediaBoundary {
            at: std::time::Instant::now(), track_changed: track_changed == JNI_TRUE, player, restart: restart == JNI_TRUE,
        }).is_ok()) as jboolean
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeOfferFocus(
    _env: JNIEnv, _class: JClass, token: jlong, x: jint, y: jint, w: jint, h: jint, heading: jint,
) -> jboolean {
    let offer = receiver_ui::FocusOffer { token, rect: [x,y,w,h], heading };
    ENGINE.lock().as_ref().is_some_and(|engine| !engine.shutdown.requested()
        && engine.source_tx.send(engine::SourceEvent::OfferFocus(offer)).is_ok()) as jboolean
}

/// Queue a choice from the receiver's last active view-area declaration.
#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeRequestViewArea(
    mut env: JNIEnv, _class: JClass, revision: jlong, display: JString, target: jint,
) -> jboolean {
    let Ok(uuid) = env.get_string(&display) else { return JNI_FALSE; };
    let request = display_layout::ViewRequest { revision, uuid: uuid.into(), target };
    if ENGINE.lock().as_ref().is_some_and(|h| !h.shutdown.requested()
        && h.source_tx.send(engine::SourceEvent::RequestViewArea(request)).is_ok()) { JNI_TRUE } else { JNI_FALSE }
}

/// Ask the accessory to show its own UI; never stop the session or the audio pump.
#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeRequestHostUi(
    _env: JNIEnv, _class: JClass,
) -> jboolean {
    if ENGINE.lock().as_ref().map(|h| h.source_tx.send(engine::SourceEvent::RequestHostUi).is_ok()).unwrap_or(false) {
        JNI_TRUE
    } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeVoiceKeyToken(
    _env: JNIEnv, _class: JClass,
) -> jlong {
    ENGINE.lock().as_ref().filter(|h| !h.shutdown.requested())
        .map_or(0, |h| h.voice_input.token as jlong)
}
#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeSendVoiceKey(
    _env: JNIEnv, _class: JClass, token: jlong, action: jint, wifi_iap2: jboolean,
) -> jboolean {
    if ENGINE.lock().as_ref().is_some_and(|h| !h.shutdown.requested() &&
        h.voice_input.send(token as u64, action, wifi_iap2 != JNI_FALSE)) {
        JNI_TRUE
    } else { JNI_FALSE }
}
#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeSendTrackKey(
    env: JNIEnv, _class: JClass, token: jlong, usage: jint, wifi_iap2: jboolean, received_nanos: jlong,
    current: JObject,
) -> jboolean {
    let now = std::time::Instant::now();
    let Some(at) = media_key::skip::receipt(received_nanos as u64, timing::monotonic_nanos(), now)
        else { return JNI_FALSE; };
    let guard = if current.is_null() { None } else {
        let Ok(guard) = env.new_global_ref(current) else { return JNI_FALSE; };
        Some(guard)
    };
    if ENGINE.lock().as_ref().is_some_and(|h| !h.shutdown.requested() &&
        h.voice_input.send_skip(token as u64, usage as u32, wifi_iap2 != JNI_FALSE, at, guard)) {
        JNI_TRUE
    } else { JNI_FALSE }
}
#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeSendPhoneKey(
    _env: JNIEnv, _class: JClass, token: jlong, usage: jint,
) -> jboolean {
    if ENGINE.lock().as_ref().is_some_and(|h| !h.shutdown.requested() &&
        h.voice_input.send_carwith_phone(token as u64, usage as u32)) {
        JNI_TRUE
    } else { JNI_FALSE }
}

pub(crate) fn emit_m2pro_audio(tts: bool, rate: u32, channels: u8, pcm: &[u8]) {
    use jni::objects::JValue;
    call_listener("onM2ProAudio", |env, obj| env.with_local_frame(2, |env| {
        let data = env.byte_array_from_slice(pcm)?;
        env.call_method(obj, "onM2ProAudio", "(ZII[B)V", &[
            JValue::Bool(tts.into()), JValue::Int(rate as i32), JValue::Int(channels.into()),
            JValue::Object(&data),
        ]).map(|_| ())
    }));
}

/// Authenticated, decoded self-rendered microphone PCM; never written to logs or disk.
pub(crate) fn emit_microphone_pcm(owner:u64, token:u64, pcm:&[u8], rate:u32, end:bool) {
    call_listener("onMicrophonePcm", |env,obj| {
        let data=env.byte_array_from_slice(pcm)?;
        env.call_method(obj,"onMicrophonePcm","(JJ[BIZ)V",&[
            (owner as jlong).into(),(token as jlong).into(),(&data).into(),(rate as jint).into(),
            (if end {JNI_TRUE}else{JNI_FALSE}).into(),
        ]).map(|_|())
    });
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeCancelMicrophone(
    _env:JNIEnv,_class:JClass,token:jlong,
)->jboolean {
    if token>0 && ENGINE.lock().as_ref().is_some_and(|h|
        !h.shutdown.requested() && h.source_tx.send(engine::SourceEvent::CancelSelfAsr(token as u64)).is_ok()) {
        JNI_TRUE
    } else {JNI_FALSE}
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeStartSelfVoice(
    _env: JNIEnv, _class: JClass, owner: jlong, token: jlong,
) -> jboolean {
    if owner > 0 && token > 0 && ENGINE.lock().as_ref().is_some_and(|h|
        owns_self_rendered_video(h.voice_input.token, owner, h.shutdown.requested()) &&
        h.source_tx.send(engine::SourceEvent::StartSelfVoice(owner as u64, token as u64)).is_ok()) {
        JNI_TRUE
    } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeStartVoiceAudio(
    _env: JNIEnv, _class: JClass, owner: jlong, rate: jint, channels: jint,
) -> jboolean {
    let Some((rate, channels)) = navigation_audio_format(rate, channels, None) else { return JNI_FALSE; };
    if ENGINE.lock().as_ref().is_some_and(|h|
        owns_self_rendered_video(h.voice_input.token, owner, h.shutdown.requested()) &&
        h.source_tx.send(engine::SourceEvent::VoiceAudioInit { rate, channels, generation: None }).is_ok()) {
        JNI_TRUE
    } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativePushVoiceAudioPcm(
    env: JNIEnv, _class: JClass, owner: jlong, pcm: JShortArray, rate: jint, channels: jint,
) -> jboolean {
    let Ok(len) = env.get_array_length(&pcm) else { return JNI_FALSE; };
    let Some((rate, channels)) = navigation_audio_format(rate, channels, Some(len as usize)) else { return JNI_FALSE; };
    let mut samples = vec![0i16; len as usize];
    if env.get_short_array_region(&pcm, 0, &mut samples).is_err() { return JNI_FALSE; }
    let data: Vec<u8> = samples.iter().flat_map(|s| s.to_le_bytes()).collect();
    if ENGINE.lock().as_ref().is_some_and(|h|
        owns_self_rendered_video(h.voice_input.token, owner, h.shutdown.requested()) &&
        h.source_tx.send(engine::SourceEvent::VoiceAudioData { rate, channels, data }).is_ok()) {
        JNI_TRUE
    } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeStopVoiceAudio(
    _env: JNIEnv, _class: JClass, owner: jlong,
) -> jboolean {
    if ENGINE.lock().as_ref().is_some_and(|h|
        owns_self_rendered_video(h.voice_input.token, owner, h.shutdown.requested()) &&
        h.source_tx.send(engine::SourceEvent::VoiceAudioStop).is_ok()) {
        JNI_TRUE
    } else { JNI_FALSE }
}
