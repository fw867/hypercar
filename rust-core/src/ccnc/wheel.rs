//! Wi-Fi iAP2 0xfffb（$PASCD）实时挡位与轮速。仅 hyundai_ccnc 消费。
//!
//! gear_code 存 P/R/N/D 的 ASCII 字节（0=未知）；speed 以分米/秒整型存储。
//! 时间戳与 Kotlin System.nanoTime 同用 CLOCK_MONOTONIC 毫秒基。持久保留，不过期。
use std::sync::atomic::{AtomicU8, AtomicU32, AtomicU64, Ordering};

pub static WHEEL_GEAR_CODE: AtomicU8 = AtomicU8::new(0);
pub static WHEEL_SPEED_DPS: AtomicU32 = AtomicU32::new(0);
pub static WHEEL_STATE_AT_MS: AtomicU64 = AtomicU64::new(0);

/// 最新挡位 + 车速（m/s）；只要曾收到过有效 P/R/N/D 样本就持续返回，不做过期丢失。
pub fn wheel_state_snapshot() -> Option<(char, f64)> {
    let at = WHEEL_STATE_AT_MS.load(Ordering::Acquire);
    if at == 0 { return None; }
    let gear = char::from(WHEEL_GEAR_CODE.load(Ordering::Acquire) as u8);
    if !matches!(gear, 'P' | 'R' | 'N' | 'D') { return None; }
    Some((gear, f64::from(WHEEL_SPEED_DPS.load(Ordering::Acquire)) / 10.0))
}

/// 会话启动/断开时重置为初始态。
pub fn reset_wheel_state() {
    WHEEL_GEAR_CODE.store(0, Ordering::Release);
    WHEEL_SPEED_DPS.store(0, Ordering::Release);
    WHEEL_STATE_AT_MS.store(0, Ordering::Release);
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeUpdateWheelSpeed(
    _env: jni::JNIEnv, _class: jni::objects::JClass, gear_code: jni::sys::jint,
    speed_decimeters_per_second: jni::sys::jlong, received_at_millis: jni::sys::jlong,
) {
    WHEEL_GEAR_CODE.store((gear_code & 0xff) as u8, Ordering::Release);
    WHEEL_SPEED_DPS.store(speed_decimeters_per_second.max(0) as u32, Ordering::Release);
    let now = crate::timing::monotonic_nanos() / 1_000_000;
    WHEEL_STATE_AT_MS.store(
        if received_at_millis > 0 { received_at_millis as u64 } else { now },
        Ordering::Release,
    );
}