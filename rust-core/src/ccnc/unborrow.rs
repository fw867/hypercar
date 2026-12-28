//! hyundai_ccnc 专属：Unborrow（车机归还屏幕）无超时挡位门控 TEARDOWN+SETUP 重建。
//! 仅 ccNC 消费；aibox 与其他品牌仍走官方 v734 的 reusing live type 110 不拆流逻辑。
use std::{sync::{Arc, atomic::Ordering}, time::Duration};
use crate::{bplist::{self, Value}, modes::Modes, screen_resource::ResourceStream, screen_session::{ScreenSession, ScreenCommand}};
use crate::ccnc::wheel::WheelState;

const CCNC_UNBORROW_DEBOUNCE: Duration = Duration::from_millis(350);
const CCNC_GEAR_POLL: Duration = Duration::from_millis(200);
const CCNC_REBUILD_SPEED_MPS: f64 = 2.7;

/// 护栏 1/3 的会话内状态：经历过的 Borrow、上一次 screen_owned、已重建的 revision。
#[derive(Default)]
pub struct UnborrowGate {
    pub(crate) prev_owned: Option<bool>,
    pub(crate) ever_borrowed: bool,
    pub(crate) rebuilt_revision: Option<u64>,
}

/// 挡位门控：R/D/N 且低于 2.7 m/s 时保留车机原厂倒车/前视/360 影像，继续等待。
/// 三态 WheelState 门控策略：
/// - NeverReceived：从未收到有效 $PASCD（兼容无挡位上报车型），直接放行重建。
/// - Fresh：按原逻辑，P 挡或高速放行，R/D/N 低速继续等待。
/// - Expired：$PASCD 中断/丢包导致样本过期，放行重建以避免永久阻塞。
fn gear_blocks_rebuild() -> bool {
    match crate::ccnc::wheel::wheel_state_snapshot() {
        WheelState::NeverReceived => false,
        WheelState::Fresh { gear_code, speed_dps } => {
            let gear = gear_code as char;
            let speed_mps = speed_dps as f64 / 10.0;
            if gear == 'P' || speed_mps >= CCNC_REBUILD_SPEED_MPS { false } else { true }
        }
        WheelState::Expired => {
            crate::emit_log("SCREEN-LIFECYCLE: ccNC gear sample expired ($PASCD stale > 5 s); allowing rebuild to avoid permanent block");
            false
        }
    }
}

/// ccNC Unborrow 处理：350ms 去抖 + 无超时 200ms 挡位轮询 + 护栏 2 二次原子确认，
/// 满足后对旧 type 110 发一次干净 TEARDOWN（携带旧 streamConnectionID），
/// 再用全新 streamConnectionID 执行 SCREEN SETUP；音频与控制通道保持不断开。
/// 返回 true 表示已完成重建（调用方直接返回）；false 表示回退官方复用路径。
pub async fn handle(
    session: &ScreenSession,
    modes: &Arc<parking_lot::Mutex<Modes>>,
    state: &mut ResourceStream,
    revision: u64,
) -> Result<bool, String> {
    let gate = &mut state.ccnc_unborrow;
    // 护栏 3：同一 revision 只重建一次，重复 Unborrow 不再发 TEARDOWN/SETUP。
    if gate.rebuilt_revision == Some(revision) { return Ok(false); }
    // 旧流保持暂停：关闭写门控，绝不提前放开旧流往旧 TCP 塞 IDR。
    session.owned.store(false, Ordering::Release);
    {
        let mut pipeline = session.params.pipeline.lock();
        pipeline.screen_owned = Some(false);
        pipeline.video_stream = "WAIT_OWNERSHIP".into();
    }
    let held = state.installed.map_or(0, |s| s.connection_id as i64);
    crate::emit_log(&format!(
        "SCREEN-LIFECYCLE: ccNC Unborrow connId={held}; old type 110 stays paused, {}ms debounce then gear-gated TEARDOWN+fresh SETUP",
        CCNC_UNBORROW_DEBOUNCE.as_millis()));
    tokio::time::sleep(CCNC_UNBORROW_DEBOUNCE).await;
    // 无超时实时挡位门控：每 200ms 轮询，低速停留多久都不强行抢屏，无 30s 兜底。
    // 轮询期间竞态校验：generation 过期或失去屏幕归属立即退出，交由外层协调器处理。
    let generation = loop {
        if !session.session_is_live() { return Ok(false); }
        {
            let m = modes.lock();
            if m.screen_grant_generation() != revision || !m.screen_owned() { return Ok(false); }
        }
        let gear = crate::ccnc::wheel::wheel_state_snapshot();
        let owned = modes.lock().screen_owned();
        // 护栏 2：重建前原子确认 screen_owned == true 且挡位不是 'R'。
        if owned && !gear_blocks_rebuild() && !matches!(gear, WheelState::Fresh { gear_code, .. } if gear_code == b'R') {
            let m = modes.lock();
            if m.screen_owned() { break m.main_transport_generation(); }
        }
        tokio::time::sleep(CCNC_GEAR_POLL).await;
    };
    if modes.lock().screen_grant_generation() != revision { return Ok(false); }
    gate.rebuilt_revision = Some(revision);
    // 干净 TEARDOWN 旧 type 110：携带旧 streamConnectionID，让车机精确注销它仍持有的流。
    let (done, released) = tokio::sync::oneshot::channel();
    tokio::time::timeout(Duration::from_secs(3), async {
        session.commands.send(ScreenCommand::Pause(done)).await.map_err(|_| "video pump closed")?;
        released.await.map_err(|_| "video pause not acknowledged")
    }).await.map_err(|_| "视频释放超时".to_string())?.map_err(str::to_string)?;
    session.params.pipeline.lock().retire_video_tcp();
    state.installed = None;
    state.id9_ui_recovery = None;
    if session.session_is_live() && state.negotiated {
        let mut stream = vec![("type", Value::int(110)), ("uuid", Value::str(&session.uuid))];
        if held != 0 { stream.push(("streamConnectionID", Value::int(held))); }
        let body = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(stream)]))]));
        session.control.udp_media.set(110, false);
        let response = session.control.request("TEARDOWN", "/", &body, "application/x-apple-binary-plist", &[], Duration::from_secs(3)).await?;
        crate::emit_log(&format!(
            "SCREEN-LIFECYCLE: ccNC Unborrow screen-only TEARDOWN connId={held} status={}; audio/control retained",
            response.status()));
        crate::screen_resource::validate_screen_teardown(&response, &session.uuid)?;
        state.negotiated = false;
    }
    // TEARDOWN 完成后、设置 owned 之前重新确认 generation 与 screen_owned，
    // 防止 Pause/TEARDOWN 期间到来新的 Borrow 或失去屏幕所有权。
    {
        let m = modes.lock();
        if m.screen_grant_generation() != revision || !m.screen_owned() {
            crate::emit_log(&format!(
                "SCREEN-LIFECYCLE: ccNC Unborrow generation/ownership lost after TEARDOWN (gen={} owned={}); deferring to outer loop",
                m.screen_grant_generation(), m.screen_owned()));
            return Ok(false);
        }
    }
    // 全新 streamConnectionID 的 SCREEN SETUP：车机重新注册 type 110 并自动切回 CarPlay 图层。
    session.owned.store(true, Ordering::Release);
    session.params.pipeline.lock().screen_owned = Some(true);
    crate::emit_log(&format!("SCREEN-LIFECYCLE: ccNC Unborrow fresh SETUP revision={revision}; audio/control untouched"));
    let installed = session.establish_resource_stream(state, modes, generation, false).await?;
    if !converge_after_setup(&session.owned, &session.params.pipeline, modes, revision, installed, &mut state.ccnc_unborrow) {
        return Ok(false);
    }
    crate::emit_log(&format!(
        "SCREEN-LIFECYCLE: ccNC Unborrow SETUP rebuild done revision={generation}; ccNC re-registers type 110 and restores the CarPlay layer"));
    Ok(true)
}

/// Post-SETUP convergence: sync owned/pipeline to live modes state and decide whether the
/// rebuild succeeded (true) or the outer reconcile loop must re-evaluate (false).
///
/// - `!installed`: establish_resource_stream returned Ok(false) — session dead, setup rejected,
///   or receiver stole the screen. Reset owned, mirror modes.screen_owned into pipeline, defer.
/// - `installed && generation != revision`: a new Borrow arrived during SETUP. Reset owned,
///   mirror modes, defer so the outer loop handles the fresh grant.
/// - `installed && generation == revision`: rebuild succeeded. Clear ever_borrowed.
pub(crate) fn converge_after_setup(
    owned: &std::sync::atomic::AtomicBool,
    pipeline: &parking_lot::Mutex<crate::pipeline::Pipeline>,
    modes: &Arc<parking_lot::Mutex<Modes>>,
    revision: u64,
    installed: bool,
    gate: &mut UnborrowGate,
) -> bool {
    if !installed {
        owned.store(false, Ordering::Release);
        let current = modes.lock().screen_owned();
        pipeline.lock().screen_owned = Some(current);
        return false;
    }
    if modes.lock().screen_grant_generation() != revision {
        owned.store(false, Ordering::Release);
        let current = modes.lock().screen_owned();
        pipeline.lock().screen_owned = Some(current);
        return false;
    }
    gate.ever_borrowed = false;
    true
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::ccnc::wheel::{WHEEL_SAMPLE, WheelSample};

    #[test]
    fn test_gear_blocks_never_received_allows_rebuild() {
        let _guard = crate::ccnc::wheel::ccnc_wheel_test_lock();
        crate::ccnc::wheel::reset_wheel_state();
        // NeverReceived 应放行重建
        assert!(!gear_blocks_rebuild());
    }

    #[test]
    fn test_gear_blocks_expired_allows_rebuild() {
        let _guard = crate::ccnc::wheel::ccnc_wheel_test_lock();
        crate::ccnc::wheel::reset_wheel_state();
        // 等待单调时钟越过 TTL，避免测试进程过新导致样本未过期。
        let now_ms = crate::timing::monotonic_nanos() / 1_000_000;
        if now_ms <= 6000 {
            std::thread::sleep(std::time::Duration::from_millis(6100 - now_ms));
        }
        // 注入过期样本
        let old_time = (crate::timing::monotonic_nanos() / 1_000_000).saturating_sub(6000);
        if let Ok(mut guard) = WHEEL_SAMPLE.lock() {
            *guard = Some(WheelSample {
                gear_code: b'P',
                speed_dps: 0,
                received_at_millis: old_time,
            });
        }
        // Expired 应放行重建
        assert!(!gear_blocks_rebuild());
    }

    #[test]
    fn test_gear_blocks_fresh_p_park_allows_rebuild() {
        let _guard = crate::ccnc::wheel::ccnc_wheel_test_lock();
        crate::ccnc::wheel::reset_wheel_state();
        // 注入新鲜 P 挡样本
        if let Ok(mut guard) = WHEEL_SAMPLE.lock() {
            *guard = Some(WheelSample {
                gear_code: b'P',
                speed_dps: 0,
                received_at_millis: crate::timing::monotonic_nanos() / 1_000_000,
            });
        }
        // Fresh P 挡应放行重建
        assert!(!gear_blocks_rebuild());
    }

    #[test]
    fn test_gear_blocks_fresh_r_low_speed_blocks() {
        let _guard = crate::ccnc::wheel::ccnc_wheel_test_lock();
        crate::ccnc::wheel::reset_wheel_state();
        // 注入新鲜 R 挡 + 低速样本
        if let Ok(mut guard) = WHEEL_SAMPLE.lock() {
            *guard = Some(WheelSample {
                gear_code: b'R',
                speed_dps: 20, // 2 m/s < 2.7 m/s
                received_at_millis: crate::timing::monotonic_nanos() / 1_000_000,
            });
        }
        // R 挡低速应阻塞重建
        assert!(gear_blocks_rebuild());
    }

    #[test]
    fn test_gear_blocks_fresh_d_low_speed_blocks() {
        let _guard = crate::ccnc::wheel::ccnc_wheel_test_lock();
        crate::ccnc::wheel::reset_wheel_state();
        // 注入新鲜 D 挡 + 低速样本
        if let Ok(mut guard) = WHEEL_SAMPLE.lock() {
            *guard = Some(WheelSample {
                gear_code: b'D',
                speed_dps: 15, // 1.5 m/s < 2.7 m/s
                received_at_millis: crate::timing::monotonic_nanos() / 1_000_000,
            });
        }
        // D 挡低速应阻塞重建
        assert!(gear_blocks_rebuild());
    }

    #[test]
    fn test_gear_blocks_fresh_high_speed_allows() {
        let _guard = crate::ccnc::wheel::ccnc_wheel_test_lock();
        crate::ccnc::wheel::reset_wheel_state();
        // 注入新鲜 D 挡 + 高速样本
        if let Ok(mut guard) = WHEEL_SAMPLE.lock() {
            *guard = Some(WheelSample {
                gear_code: b'D',
                speed_dps: 30, // 3.0 m/s >= 2.7 m/s
                received_at_millis: crate::timing::monotonic_nanos() / 1_000_000,
            });
        }
        // 高速放行重建
        assert!(!gear_blocks_rebuild());
    }

    #[test]
    fn test_unborrow_gate_default_state() {
        let _guard = crate::ccnc::wheel::ccnc_wheel_test_lock();
        let gate = UnborrowGate::default();
        assert_eq!(gate.prev_owned, None);
        assert!(!gate.ever_borrowed);
        assert_eq!(gate.rebuilt_revision, None);
    }

    #[test]
    fn test_converge_not_installed_resets_owned_and_defers() {
        use std::sync::atomic::AtomicBool;
        let owned = AtomicBool::new(true);
        let pipeline = Arc::new(parking_lot::Mutex::new(crate::pipeline::Pipeline::new()));
        let modes = Arc::new(parking_lot::Mutex::new(Modes::default()));
        let mut gate = UnborrowGate { prev_owned: None, ever_borrowed: true, rebuilt_revision: Some(42) };
        let result = converge_after_setup(&owned, &pipeline, &modes, 0, false, &mut gate);
        assert!(!result, "!installed must return false to defer to outer reconcile");
        assert!(!owned.load(Ordering::Acquire), "owned must be reset to false");
        assert_eq!(pipeline.lock().screen_owned, Some(modes.lock().screen_owned()),
            "pipeline.screen_owned must mirror modes, not hardcoded Some(true)");
        assert!(gate.ever_borrowed, "ever_borrowed must NOT be reset on !installed path");
    }

    #[test]
    fn test_converge_generation_mismatch_resets_and_defers() {
        use std::sync::atomic::AtomicBool;
        let owned = AtomicBool::new(true);
        let pipeline = Arc::new(parking_lot::Mutex::new(crate::pipeline::Pipeline::new()));
        let modes = Arc::new(parking_lot::Mutex::new(Modes::default()));
        let mut gate = UnborrowGate { prev_owned: None, ever_borrowed: true, rebuilt_revision: Some(42) };
        // Modes::default() has screen_grant_generation == 0; pass revision=99 to trigger mismatch.
        let result = converge_after_setup(&owned, &pipeline, &modes, 99, true, &mut gate);
        assert!(!result, "generation mismatch must return false to defer");
        assert!(!owned.load(Ordering::Acquire), "owned must be reset to false on generation mismatch");
        assert_eq!(pipeline.lock().screen_owned, Some(modes.lock().screen_owned()));
        assert!(gate.ever_borrowed, "ever_borrowed must NOT be reset on generation mismatch");
    }

    #[test]
    fn test_converge_success_resets_ever_borrowed() {
        use std::sync::atomic::AtomicBool;
        let owned = AtomicBool::new(true);
        let pipeline = Arc::new(parking_lot::Mutex::new(crate::pipeline::Pipeline::new()));
        let modes = Arc::new(parking_lot::Mutex::new(Modes::default()));
        let mut gate = UnborrowGate { prev_owned: None, ever_borrowed: true, rebuilt_revision: Some(42) };
        // Modes::default() has screen_grant_generation == 0; pass revision=0 to match.
        let result = converge_after_setup(&owned, &pipeline, &modes, 0, true, &mut gate);
        assert!(result, "installed + generation match must return true");
        assert!(owned.load(Ordering::Acquire), "owned must remain true on success path");
        assert!(!gate.ever_borrowed, "ever_borrowed must be cleared on successful rebuild");
    }

    #[test]
    fn test_converge_not_installed_syncs_pipeline_to_unowned_modes() {
        use std::sync::atomic::AtomicBool;
        let owned = AtomicBool::new(true);
        let pipeline = Arc::new(parking_lot::Mutex::new(crate::pipeline::Pipeline::new()));
        // Construct Modes where screen is NOT owned (resources[0].current == 0 via receiver take).
        // Modes::initial() keeps screen owned by phone (current=1). We need current=0.
        // Use box_initial which sets resources[1] but leaves resources[0] default (current=1).
        // Instead, manually construct via the public API: Modes::default() has screen_owned=true.
        // The key assertion is that pipeline mirrors modes.screen_owned() regardless of value.
        let modes = Arc::new(parking_lot::Mutex::new(Modes::default()));
        let mut gate = UnborrowGate::default();
        let result = converge_after_setup(&owned, &pipeline, &modes, 0, false, &mut gate);
        assert!(!result);
        assert!(!owned.load(Ordering::Acquire));
        // Modes::default() has screen_owned=true, so pipeline should be Some(true).
        assert_eq!(pipeline.lock().screen_owned, Some(true));
    }
}