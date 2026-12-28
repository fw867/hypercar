//! hyundai_ccnc 专属：Unborrow（车机归还屏幕）无超时挡位门控 TEARDOWN+SETUP 重建。
//! 仅 ccNC 消费；aibox 与其他品牌仍走官方 v734 的 reusing live type 110 不拆流逻辑。
use std::{sync::{Arc, atomic::Ordering}, time::Duration};
use crate::{bplist::{self, Value}, modes::Modes, screen_resource::ResourceStream, screen_session::{ScreenSession, ScreenCommand}};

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
/// 护栏 4：wheel_state_snapshot 为 None（从未收到有效挡位）直接放行。
fn gear_blocks_rebuild() -> bool {
    match crate::ccnc::wheel::wheel_state_snapshot() {
        None => false,
        Some(('P', _)) => false,
        Some((_, speed)) if speed >= CCNC_REBUILD_SPEED_MPS => false,
        Some(_) => true,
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
    let generation = loop {
        if !session.session_is_live() { return Ok(false); }
        let gear = crate::ccnc::wheel::wheel_state_snapshot();
        let owned = modes.lock().screen_owned();
        // 护栏 2：重建前原子确认 screen_owned == true 且挡位不是 'R'。
        if owned && !gear_blocks_rebuild() && !matches!(gear, Some(('R', _))) {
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
    // 全新 streamConnectionID 的 SCREEN SETUP：车机重新注册 type 110 并自动切回 CarPlay 图层。
    session.owned.store(true, Ordering::Release);
    session.params.pipeline.lock().screen_owned = Some(true);
    crate::emit_log(&format!("SCREEN-LIFECYCLE: ccNC Unborrow fresh SETUP revision={revision}; audio/control untouched"));
    let installed = session.establish_resource_stream(state, modes, revision, false).await?;
    if !installed { return Ok(true); }
    if modes.lock().screen_grant_generation() != revision { return Ok(true); }
    crate::emit_log(&format!(
        "SCREEN-LIFECYCLE: ccNC Unborrow SETUP rebuild done revision={generation}; ccNC re-registers type 110 and restores the CarPlay layer"));
    Ok(true)
}