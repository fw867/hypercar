//! Wi-Fi iAP2 0xfffb（$PASCD）实时挡位与轮速。仅 hyundai_ccnc 消费。
//!
//! gear_code 存 P/R/N/D 的 ASCII 字节（0=未知）；speed 以分米/秒整型存储。
//! 时间戳统一使用 Rust 侧 CLOCK_MONOTONIC 毫秒基，与 Kotlin elapsedRealtime 脱钩。
//! 单锁单原子：所有字段打包进一个 Mutex<Option<WheelSample>>，消除撕裂读取。

use std::sync::Mutex;

/// 样本超过此年龄视为过期（$PASCD 中断/丢包）。
pub const STALE_TTL_MS: u64 = 5000;

/// 单次 $PASCD 采样打包，Mutex 内一次性读写，彻底消除多原子并发撕裂。
#[derive(Clone, Copy, Debug)]
pub struct WheelSample {
    pub gear_code: u8,
    pub speed_dps: u32,
    pub received_at_millis: u64,
}

/// wheel_state_snapshot() 三态返回值。
///
/// - `NeverReceived`：从未收到任何有效 $PASCD 样本（兼容无挡位上报车型，unborrow.rs 护栏 4 放行重建）。
/// - `Fresh`：样本年龄 <= STALE_TTL_MS，挡位/轮速可信。
/// - `Expired`：样本年龄 > STALE_TTL_MS（$PASCD 中断或丢包），不应沿用陈旧 P 挡或高速样本。
#[derive(Clone, Copy, Debug)]
pub enum WheelState {
    NeverReceived,
    Fresh { gear_code: u8, speed_dps: u32 },
    Expired,
}

pub(crate) static WHEEL_SAMPLE: Mutex<Option<WheelSample>> = Mutex::new(None);

/// 获取当前挡位 + 轮速的新鲜度状态。
///
/// 返回三态：NeverReceived（从未收到）、Fresh（age <= 5 s）、Expired（age > 5 s）。
/// 调用方根据枚举分支决定放行/等待/重建策略（具体门控在 unborrow.rs 中处理）。
pub fn wheel_state_snapshot() -> WheelState {
    let guard = match WHEEL_SAMPLE.lock() {
        Ok(g) => g,
        Err(_) => return WheelState::NeverReceived,
    };
    let sample = match &*guard {
        Some(s) => *s,
        None => return WheelState::NeverReceived,
    };
    let now_ms = crate::timing::monotonic_nanos() / 1_000_000;
    let age_ms = now_ms.saturating_sub(sample.received_at_millis);
    if age_ms > STALE_TTL_MS {
        return WheelState::Expired;
    }
    WheelState::Fresh {
        gear_code: sample.gear_code,
        speed_dps: sample.speed_dps,
    }
}

/// 会话启动/断开时重置为初始态（Mutex 锁后将 Option 置为 None）。
pub fn reset_wheel_state() {
    if let Ok(mut guard) = WHEEL_SAMPLE.lock() {
        *guard = None;
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_hypercar_core_RustCoreBridge_nativeUpdateWheelSpeed(
    _env: jni::JNIEnv, _class: jni::objects::JClass, gear_code: jni::sys::jint,
    speed_decimeters_per_second: jni::sys::jlong, _received_at_millis: jni::sys::jlong,
) {
    let now_ms = crate::timing::monotonic_nanos() / 1_000_000;
    let sample = WheelSample {
        gear_code: (gear_code & 0xff) as u8,
        speed_dps: speed_decimeters_per_second.max(0) as u32,
        received_at_millis: now_ms,
    };
    if let Ok(mut guard) = WHEEL_SAMPLE.lock() {
        *guard = Some(sample);
    }
}

#[cfg(test)]
pub(crate) fn ccnc_wheel_test_lock() -> std::sync::MutexGuard<'static, ()> {
    static LOCK: std::sync::OnceLock<Mutex<()>> = std::sync::OnceLock::new();
    LOCK.get_or_init(|| Mutex::new(())).lock().unwrap_or_else(|e| e.into_inner())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::thread;

    #[test]
    fn test_never_received_initially() {
        let _guard = super::ccnc_wheel_test_lock();
        reset_wheel_state();
        assert!(matches!(wheel_state_snapshot(), WheelState::NeverReceived));
    }

    #[test]
    fn test_fresh_sample_after_update() {
        let _guard = super::ccnc_wheel_test_lock();
        reset_wheel_state();
        // 模拟 JNI 调用注入样本（直接操作 Mutex）
        if let Ok(mut guard) = WHEEL_SAMPLE.lock() {
            *guard = Some(WheelSample {
                gear_code: b'P',
                speed_dps: 0,
                received_at_millis: crate::timing::monotonic_nanos() / 1_000_000,
            });
        }
        match wheel_state_snapshot() {
            WheelState::Fresh { gear_code, speed_dps } => {
                assert_eq!(gear_code, b'P');
                assert_eq!(speed_dps, 0);
            }
            _ => panic!("Expected Fresh state"),
        }
    }

    #[test]
    fn test_expired_after_ttl() {
        let _guard = super::ccnc_wheel_test_lock();
        reset_wheel_state();
        // 测试进程可能刚启动，单调基尚未超过 TTL；等待时钟越过 TTL 后再注入过期样本。
        let now_ms = crate::timing::monotonic_nanos() / 1_000_000;
        if now_ms <= STALE_TTL_MS {
            thread::sleep(std::time::Duration::from_millis(STALE_TTL_MS + 100 - now_ms));
        }
        let old_time = (crate::timing::monotonic_nanos() / 1_000_000).saturating_sub(STALE_TTL_MS + 100);
        if let Ok(mut guard) = WHEEL_SAMPLE.lock() {
            *guard = Some(WheelSample {
                gear_code: b'D',
                speed_dps: 50,
                received_at_millis: old_time,
            });
        }
        assert!(matches!(wheel_state_snapshot(), WheelState::Expired));
    }

    #[test]
    fn test_reset_clears_to_never_received() {
        let _guard = super::ccnc_wheel_test_lock();
        // 先注入一个样本
        if let Ok(mut guard) = WHEEL_SAMPLE.lock() {
            *guard = Some(WheelSample {
                gear_code: b'R',
                speed_dps: 20,
                received_at_millis: crate::timing::monotonic_nanos() / 1_000_000,
            });
        }
        assert!(matches!(wheel_state_snapshot(), WheelState::Fresh { gear_code, .. } if gear_code == b'R'));
        // 重置
        reset_wheel_state();
        assert!(matches!(wheel_state_snapshot(), WheelState::NeverReceived));
    }

    #[test]
    fn test_concurrent_write_read_no_tearing() {
        let _guard = super::ccnc_wheel_test_lock();
        reset_wheel_state();
        let handle = thread::spawn(|| {
            for i in 0u32..1000 {
                if let Ok(mut guard) = WHEEL_SAMPLE.lock() {
                    *guard = Some(WheelSample {
                        gear_code: (b'A' + (i % 26) as u8) as u8,
                        speed_dps: i as u32,
                        received_at_millis: crate::timing::monotonic_nanos() / 1_000_000,
                    });
                }
                thread::yield_now();
            }
        });
        let mut snapshot_count = 0;
        loop {
            let snap = wheel_state_snapshot();
            // 三态中任意一个都合法，只要不 panic 即可
            match snap {
                WheelState::NeverReceived | WheelState::Expired => {}
                WheelState::Fresh { gear_code, .. } => {
                    // gear_code 必须是合法 ASCII
                    assert!(gear_code.is_ascii());
                }
            }
            snapshot_count += 1;
            if snapshot_count >= 500 { break; }
        }
        handle.join().unwrap();
    }
}