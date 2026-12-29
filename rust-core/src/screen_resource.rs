//! Experimental video-stream lifecycle driven by the latest screen resource grant.
//! One serialized owner reconciles initial setup, live mode changes and UI retries.
use std::sync::{Arc, atomic::Ordering};
use std::time::Duration;
use parking_lot::Mutex;
use crate::{bplist::{self, Value}, modes::Modes, screen_session::{GrantedTransport, ScreenSession, ScreenCommand}};

const ID9_UI_REBUILD_MIN_AGE: Duration = Duration::from_secs(2);
const ID9_UI_REBUILD_MIN_GAP: Duration = Duration::from_secs(1);
// #585: give normal AIBox Untake + requestUI priority over the one-shot
// post-SETUP readiness announcement. Keep it off the 1s keepAlive boundary.
const AIBOX_UI_WAIT: Duration = Duration::from_millis(3500);
const AIBOX_HINT_WRITE_BUDGET: Duration = Duration::from_millis(200);
const CCNC_RETURN_DEBOUNCE: Duration = Duration::from_millis(350);
const CCNC_GEAR_RECHECK: Duration = Duration::from_millis(200);

#[derive(Clone, Copy, Debug)]
struct Id9BootstrapUiRecovery {
    grant: u64,
    installed_at: std::time::Instant,
    first_request_ui: Option<std::time::Instant>,
}

impl Id9BootstrapUiRecovery {
    fn armed(grant: u64, installed_at: std::time::Instant) -> Self {
        Self { grant, installed_at, first_request_ui: None }
    }
}

#[derive(Default)]
pub(crate) struct ResourceStream {
    negotiated: bool,
    ever_installed: bool,
    startup_declaration: Option<(u64, Vec<u8>)>,
    // #531: a negotiated socket is not permission to install a video sender.
    aibox_pending: Option<Box<crate::screen::ScreenSender>>,
    aibox_session: std::sync::Weak<ScreenSession>,
    aibox_hint_connection: Option<(u64, std::sync::Weak<std::sync::atomic::AtomicU64>)>,
    ccnc_manual_take_pending: bool,
    // Keep the old stream identity until the receiver accepts the video-only TEARDOWN.
    ccnc_retiring: Option<u64>,
    pub(crate) installed: Option<GrantedTransport>,
    auto_retry_revision: Option<u64>,
    id9_ui_recovery: Option<Id9BootstrapUiRecovery>,
}

fn hid_input_mode(id: &Value) -> Vec<u8> {
    bplist::encode(&Value::dict(vec![("type", Value::str("hidSetInputMode")),
        ("params", Value::dict(vec![("hidInputMode", Value::int(0)), ("uuid", id.clone())]))]))
}

impl ScreenSession {
    pub(crate) fn note_reconcile_failure(&self) {
        let mut pipeline = self.params.pipeline.lock();
        // A duplicate requestUI may time out after the first grant has already
        // installed the sender. Only the socket writer can invalidate this TCP.
        if (self.params.is_zhiduojing_aibox() || self.params.ccnc_session(self.software_receiver, self.shared.is_some()))
            && pipeline.video_tcp.is_some() {
            return;
        }
        pipeline.video_stream = "FAILED".into();
    }

    /// #433: include the Take in the normal resource declaration. The video
    /// sender is installed only after its ACK, without an extra SETUP or RECORD.
    pub(crate) async fn activate_shared(&self, modes: &Mutex<Modes>, declaration: &[u8]) -> Result<(), String> {
        let pipeline = &self.params.pipeline;
        let Some(reason) = self.startup_claim else {
            return crate::airplay::activate_session(&self.control, declaration, pipeline).await;
        };
        crate::airplay::record_for_activation(&self.control, pipeline).await?;
        // A Take/Borrow can race RECORD or the control writer. Serialize live
        // owners at the first byte, and never commit an old snapshot on ACK.
        let reply = self.control.send_live_modes(modes, declaration, Duration::from_secs(5), Some(reason)).await?;
        crate::resource_trace::validate_ack("RESOURCES", &reply)?;
        crate::pipeline::activation(pipeline, "RESOURCES_ACCEPTED");
        let current = modes.lock();
        self.owned.store(current.screen_owned(), Ordering::Release);
        pipeline.lock().screen_owned = Some(current.screen_owned());
        crate::emit_log(&format!("MODES: RTSP#{} startup ACK reason={reason} {}; display unconfirmed",
            self.control.trace_id(), current.diagnostics()));
        Ok(())
    }

    // True means the initial sync request is deferred until Untake or timeout.
    pub(crate) fn on_main_keyframe_request(&self, modes: &Mutex<Modes>, received: std::time::Instant) -> bool {
        if !self.params.m2pro_bluetooth_handoff || !self.session_is_live() { return false; }
        let mut m = modes.lock();
        // An earlier forceKeyFrame may still be queued when Untake is applied
        // on the event reader. That grant already owns the fresh IDR request.
        if m.m2pro_return.is_some_and(|w| received <= w.since.into_std()) { return true; }
        if let Some(signal) = &self.m2pro_first_request {
            // Keep the event even if SETUP or the handoff worker is not ready yet.
            let first = signal.borrow().received.is_none();
            if first && m.defer_m2pro_video(received) {
                signal.send_modify(|s| s.received = Some(received));
                crate::emit_log("M2PRO: first forceKeyFrame; hold video for Bluetooth handoff and screen Untake");
                return true;
            }
            if m.pending_m2pro_handoff().is_some() { return true; }
        }
        if m.accept_m2pro_keyframe_request(received) {
            self.owned.store(true, Ordering::Release);
            crate::emit_log("M2PRO: main forceKeyFrame enabled type 110 video only, receiver still owns screen");
        }
        false
    }

    pub(crate) async fn monitor_transport_failures(&self, modes: &Arc<Mutex<Modes>>) {
        let mut failures = self.transport_failures.subscribe();
        loop {
            let failure = *failures.borrow_and_update();
            if let Some(transport) = failure {
                let mut state = self.resource_state.lock().await;
                let revision = transport.revision;
                let installed_matches = state.installed == Some(transport)
                    || ((self.params.ccnc_startup() || self.params.is_zhiduojing_aibox())
                        && state.installed.is_some_and(|s| s.connection_id == transport.connection_id));
                if self.activated.load(Ordering::Acquire) && self.session_is_live()
                    && installed_matches && state.auto_retry_revision != Some(revision)
                    && { let m = modes.lock(); m.can_open_main(revision) && m.ccnc_return().is_none() }
                {
                    // A replacement that immediately fails must not create an autonomous loop.
                    // Explicit receiver/UI reconciliation stays available after this attempt.
                    state.auto_retry_revision = Some(revision);
                    crate::emit_log(&format!("SCREEN-LIFECYCLE: main TCP failed; one screen-only retry revision={revision} connId={}", transport.connection_id));
                    let result = async {
                        self.release_resource_stream(&mut state).await?;
                        if self.session_is_live() && { let m = modes.lock(); m.can_open_main(revision) && m.ccnc_return().is_none() } {
                            self.establish_resource_stream(&mut state, modes, revision, true).await?;
                        }
                        Ok::<(),String>(())
                    }.await;
                    if let Err(error) = result {
                        self.params.pipeline.lock().video_stream = "FAILED".into();
                        crate::emit_log(&format!("SCREEN-LIFECYCLE: main TCP retry failed revision={revision}: {error}"));
                    }
                }
            }
            if failures.changed().await.is_err() { return; }
        }
    }
    /// #401: acknowledge the receiver's initial owners first. Normal reconciliation
    /// publishes the screen-only change and waits for its ACK before SETUP.
    pub(crate) async fn activate_ccnc(&self, modes: &Arc<Mutex<Modes>>) -> Result<(), String> {
        // The event channel is already live. An Untake or requestUI during
        // RECORD must be reflected in the very first modesChanged.
        crate::airplay::record_for_activation(&self.control, &self.params.pipeline).await?;
        let (declaration, grant, owners) = {
            let m = modes.lock();
            (m.declaration(), m.screen_grant_generation(), m.diagnostics())
        };
        crate::emit_log(&format!("HYUNDAI-CCNC: RTSP#{} after RECORD initial modesChanged {owners}", self.control.trace_id()));
        crate::airplay::declare_initial_resources(&self.control, &declaration, &self.params.pipeline).await?;
        let manual = self.params.ccnc_startup() && self.params.manual_connection;
        let mut state = self.resource_state.lock().await;
        let mut m = modes.lock();
        // Keep the receiver as permanent owner until the Take reaches the wire.
        // A pending Take needs feedback even if the initial declaration still matches.
        state.ccnc_manual_take_pending = manual && m.can_claim_startup_500();
        let priority = if state.ccnc_manual_take_pending {
            Some(500)
        } else {
            state.startup_declaration = Some((grant, declaration));
            m.claim_ccnc_screen()
        };
        self.owned.store(m.screen_owned(), Ordering::Release);
        self.params.pipeline.lock().screen_owned = Some(m.screen_owned());
        crate::emit_log(&format!("HYUNDAI-CCNC: RTSP#{} after initial ACK manual={manual} requested_screen_priority={priority:?} {}", self.control.trace_id(), m.diagnostics()));
        Ok(())
    }

    /// Match the MGU box's post-handoff initial Take, without replaying a receiver decision.
    /// The caller has completed RECORD/resources but has not activated screen reconciliation.
    pub async fn claim_box_startup_screen(&self, modes: &Arc<Mutex<Modes>>, revision: u64) -> Result<(), String> {
        if !self.params.bmw_capabilities || !self.params.bmw_box_bootstrap || self.software_receiver ||
            self.params.id9_screen_first() || self.params.nbt_audio_first || self.params.mbux_screen_bootstrap ||
            self.activated.load(Ordering::Acquire) { return Ok(()); }
        let (previous, claim_revision, declaration) = {
            let mut m = modes.lock();
            let previous = m.clone();
            if m.screen_generation() != revision || !m.claim_startup_screen() { return Ok(()); }
            self.owned.store(false,Ordering::Release);
            (previous,m.screen_generation(),m.declaration())
        };
        let result = self.control.request("POST","/command",&declaration,
            "application/x-apple-binary-plist",&[],Duration::from_secs(5)).await
            .and_then(|response|crate::resource_trace::validate_ack("BMW STARTUP_SCREEN_CLAIM",&response));
        // Event commands may have changed ownership while the claim was in flight.
        let mut m = modes.lock();
        if result.is_err() { m.restore_startup_screen(&previous,claim_revision); }
        self.owned.store(m.screen_owned(),Ordering::Release);
        self.params.pipeline.lock().screen_owned = Some(m.screen_owned());
        crate::emit_log(&format!("BMW-MGU: startup screen declaration accepted={} {}; latest receiver changes retained",result.is_ok(),m.diagnostics()));
        result
    }

    // Both immediate and delayed grants need a live video TCP connection and RECORD 200.
    async fn arm_box_hids(&self, modes: &Arc<Mutex<Modes>>, revision: u64) -> Result<(), String> {
        if !self.params.is_wireless_box() || self.bootstrap_hids.is_empty() { return Ok(()); }
        let deadline = tokio::time::Instant::now() + Duration::from_millis(600);
        let mut replies = Vec::new();
        for id in &self.bootstrap_hids {
            // #340: compare only the adapter's touch, knob and media devices.
            if !matches!(id.as_str(), Some("0" | "1" | "2")) && !matches!(id.as_int(), Some(0..=2)) {
                continue;
            }
            let remaining = deadline.saturating_duration_since(tokio::time::Instant::now());
            if remaining.is_zero() { break; }
            match self.control.post_box_hid(&hid_input_mode(id), remaining, &|write| {
                let grant = modes.lock();
                (self.session_is_live() && grant.can_restore_screen(revision) && tokio::time::Instant::now() < deadline).then(write)
            }).await {
                Ok(Some(reply)) => replies.push((id.clone(), reply)),
                Ok(None) => crate::emit_log(&format!("WIRELESS-BOX: control HID id={id:?} skipped before write")),
                Err(error) => {
                    if self.control.is_closed() { return Err(error.to_string()); }
                    crate::emit_log(&format!("WIRELESS-BOX: control HID unavailable ({error}), continuing without further HID writes"));
                    break;
                }
            }
        }
        // A silent HID must not hold the video pump or consume a later command's response.
        // #340 replies arrived together about one second after the writes.
        let reply_deadline = tokio::time::Instant::now() + Duration::from_secs(2);
        let rtsp = self.control.trace_id();
        crate::callback_context::spawn(async move {
            for (id, reply) in replies {
                let status = tokio::time::timeout_at(reply_deadline, reply.wait_for_reply()).await
                    .ok().flatten().map(|response| response.status());
                crate::emit_log(&format!("WIRELESS-BOX: RTSP#{rtsp} grant={revision} hidSetInputMode control id={id:?} status={status:?}"));
            }
        });
        Ok(())
    }

    /// #531: this adapter can wait for a connected type 110 before releasing
    /// its initial Take. Neither RECORD nor a modesChanged ACK grants the screen.
    pub(crate) async fn bootstrap_aibox(self: &Arc<Self>, modes: &Arc<Mutex<Modes>>) -> Result<(), String> {
        if !self.params.is_zhiduojing_aibox() || !self.params.id9_screen_bootstrap
            || !self.params.screen_resource_lifecycle || self.shared.is_none() {
            return Err("AIBox requires verified screen lifecycle".into());
        }
        let mut state = self.resource_state.lock().await;
        crate::airplay::record_for_activation(&self.control, &self.params.pipeline).await?;
        let (revision, declaration) = {
            let m = modes.lock();
            crate::emit_log(&format!("AIBox: RTSP#{} RECORD accepted, declaring live owners {}",
                self.control.trace_id(), m.diagnostics()));
            (m.screen_grant_generation(), m.declaration())
        };
        let reply = self.control.send_live_modes(modes, &declaration, Duration::from_secs(5), None).await?;
        crate::resource_trace::validate_ack("AIBox RESOURCES", &reply)?;
        crate::pipeline::activation(&self.params.pipeline, "RESOURCES_ACCEPTED");
        if !self.session_is_live() { return Err("AIBox session ended before screen SETUP".into()); }
        state.negotiated = true;
        let sender = match self.open_while(|| self.session_is_live()).await {
            Ok(sender) => sender,
            Err(error) => {
                crate::emit_log(&format!("AIBox: type 110 startup failed: {error}"));
                let _ = self.release_resource_stream(&mut state).await;
                return Err(error);
            }
        };
        let granted = {
            let m = modes.lock();
            if !self.session_is_live() { return Err("AIBox session ended during screen SETUP".into()); }
            self.owned.store(m.screen_owned(), Ordering::Release);
            self.params.pipeline.lock().screen_owned = Some(m.screen_owned());
            crate::emit_log(&format!("AIBox: type 110 TCP connected connId={:?} grant={} owned={} (no picture sent)",
                sender.connection_id(), m.screen_grant_generation(), m.screen_owned()));
            m.can_restore_screen(revision)
        };
        crate::pipeline::activation(&self.params.pipeline, "VIDEO_CHANNEL_READY");
        state.aibox_session = Arc::downgrade(self);
        state.startup_declaration = Some((revision, declaration));
        if granted {
            self.install_resource_sender(&mut state, modes, revision, sender).await?;
        } else {
            state.aibox_pending = Some(Box::new(sender));
        }
        state.aibox_hint_connection = state.aibox_pending.as_ref()
            .and_then(|s| Some((s.connection_id()?, s.writer_token()?)))
            .filter(|_| modes.lock().aibox_waiting_for_ui());
        let pending = state.aibox_hint_connection.as_ref().map(|(id, _)| *id);
        {
            let mut p = self.params.pipeline.lock();
            if p.control_trace_id != Some(self.control.trace_id()) { return Err("AIBox session replaced".into()); }
            p.aibox = Some(crate::pipeline::AiBoxDiagnostics {
                hint: if pending.is_some() { "scheduled" } else { "not_needed" }, feedback: None,
            });
        }
        self.keep_aibox_pending_alive(&state);
        self.activated.store(true, Ordering::Release);
        if let Some(id) = pending {
            let weak = Arc::downgrade(self);
            let due = tokio::time::Instant::now() + AIBOX_UI_WAIT;
            crate::callback_context::spawn(async move {
                tokio::time::sleep_until(due).await;
                if let Some(session) = weak.upgrade() {
                    session.aibox_ui_hint(id).await;
                }
            });
        }
        Ok(())
    }

    // Phone -> receiver requestUI selects the native head unit. Instead repeat
    // the live modes declaration once now that the box has its video socket.
    // Neither the write nor its reply can transfer a resource or install video.
    async fn aibox_ui_hint(&self, id: u64) {
        if !self.params.is_zhiduojing_aibox() || !self.session_is_live() { return; }
        let Some(modes) = self.control.bound_modes() else { return; };
        let rtsp = self.control.trace_id();
        let socket = {
            let mut state = self.resource_state.lock().await;
            let Some((_, socket)) = state.aibox_hint_connection.take_if(|(conn, _)| *conn == id) else { return; };
            let mut p = self.params.pipeline.lock();
            if p.control_trace_id != Some(rtsp) || !socket.ptr_eq(&p.main_video_writes) ||
                p.video_tcp.as_ref().map(|tcp| tcp.connection_id) != Some(id) { return; }
            if let Some(diag) = &mut p.aibox { diag.hint = "checking"; }
            socket
        };
        let current = |p: &crate::pipeline::Pipeline| p.control_trace_id == Some(rtsp) &&
            socket.ptr_eq(&p.main_video_writes) && socket.strong_count() > 0 &&
            p.video_tcp.as_ref().is_some_and(|tcp| tcp.connection_id == id);
        let until = tokio::time::Instant::now() + AIBOX_HINT_WRITE_BUDGET;
        let check = |live: &Modes| {
            // The writer holds the modes lock. Never wait for reconciliation
            // here. ModeSnapshot refreshes audio/navigation and checks pending
            // changes under lock immediately before the first byte.
            if tokio::time::Instant::now() >= until || !live.aibox_waiting_for_ui() || !self.session_is_live() ||
                self.control.peer_teardown_pending() { return false; }
            let Ok(state) = self.resource_state.try_lock() else { return false; };
            let Some(p) = self.params.pipeline.try_lock() else { return false; };
            !state.ever_installed && state.negotiated &&
                state.aibox_pending.as_ref().and_then(|s| s.writer_token()).is_some_and(|w| w.ptr_eq(&socket)) &&
                current(&p) && p.ui_requests == 0 && p.screen_owned == Some(false)
        };
        // The single timer owns this socket throughout. Never cancel an in-flight
        // write or retry an ACK timeout. Withdrawn precedes even the first byte.
        let mut attempts = 0;
        let (reply, sent) = loop {
            attempts += 1;
            let (written, mut signal) = tokio::sync::oneshot::channel();
            let reply = self.control.announce_modes_once(modes, &check, written).await;
            let sent = signal.try_recv().is_ok();
            if sent || !matches!(&reply, Err(crate::rtsp::RequestError::Withdrawn)) ||
                !self.session_is_live() || self.control.peer_teardown_pending() ||
                self.control.aibox_screen_seen() || !modes.lock().aibox_waiting_for_ui() ||
                tokio::time::Instant::now() + Duration::from_millis(25) >= until {
                break (reply, sent);
            }
            tokio::time::sleep(Duration::from_millis(25)).await;
        };
        if !self.session_is_live() || !current(&self.params.pipeline.lock()) { return; }
        let result = match reply {
            Ok(reply) if crate::resource_trace::validate_ack("AIBox POST_SETUP_MODES", &reply).is_ok() => "ack",
            Ok(_) | Err(crate::rtsp::RequestError::Rejected(_)) => "rejected",
            Err(crate::rtsp::RequestError::Withdrawn) => "superseded",
            Err(crate::rtsp::RequestError::ReplyTimeout(_)) => "timeout",
            Err(_) => "failed",
        };
        let mut pipeline = self.params.pipeline.lock();
        if !current(&pipeline) { return; }
        if let Some(diag) = &mut pipeline.aibox { diag.hint = result; }
        let owned = pipeline.screen_owned;
        drop(pipeline);
        crate::emit_log(&format!("AIBox: RTSP#{rtsp} post-SETUP modesChanged conn={id} attempts={attempts} sent={sent} result={result} screen_phone={owned:?} ACK_is_not_grant"));
    }

    // Start once per newly opened, parked socket. A rejected pump handoff
    // returns that same sender under the resource lock and needs no new task.
    fn keep_aibox_pending_alive(&self, state: &ResourceStream) {
        let Some(socket) = state.aibox_pending.as_ref().and_then(|s| s.writer_token()) else { return; };
        self.params.pipeline.lock().video_stream = "WAIT_OWNERSHIP".into();
        let weak = state.aibox_session.clone();
        crate::callback_context::spawn(async move {
            loop {
                tokio::time::sleep(Duration::from_millis(crate::screen::KEEPALIVE_INTERVAL_MS)).await;
                let Some(session) = weak.upgrade() else { return; };
                let mut state = session.resource_state.lock().await;
                if !session.session_is_live() { return; }
                let Some(sender) = state.aibox_pending.as_mut().filter(|s|
                    s.writer_token().is_some_and(|w| w.ptr_eq(&socket))) else { return; };
                // Never interleave a partial keepAlive with the pump's first config.
                if !matches!(tokio::time::timeout(Duration::from_secs(1), sender.maybe_send_keep_alive()).await, Ok(Ok(()))) {
                    session.discard_aibox_pending(&mut state, true);
                    crate::emit_log("AIBox: pending type 110 keepAlive failed, discard TCP and renegotiate on grant");
                    return;
                }
            }
        });
    }

    /// MBUX opens the screen TCP endpoint before RECORD, but never exposes it to the pump
    /// until RECORD succeeds. Event callbacks may arbitrate while this serialized bootstrap runs.
    pub async fn bootstrap_before_record(&self, modes: &Arc<Mutex<Modes>>) -> Result<(), String> {
        self.bootstrap_before_record_with(modes, async { Ok(()) }).await
    }

    /// NBT Evo inserts audio SETUP after the screen TCP is open, before activation.
    pub async fn bootstrap_before_record_with<T,F>(&self, modes: &Arc<Mutex<Modes>>, prepare: F) -> Result<T,String>
        where F: std::future::Future<Output=Result<T,String>> {
        let mut state = self.resource_state.lock().await;
        let label = if self.params.is_wireless_box() { "WIRELESS-BOX" } else if self.params.nbt_audio_first { "NBT" }
            else if self.params.id9_screen_bootstrap { "ID9" } else { "MBUX" };
        let wireless_box = self.params.is_wireless_box();
        let (screen_revision, mut revision, mut owned, declaration) = {
            let mut m = modes.lock();
            // #361: arbitrate locally before the single announcement. Acknowledgement
            // of modesChanged never grants a screen that the peer forbids taking.
            if wireless_box {
                if !m.screen_owned() && m.screen_generation() == 0 { m.request_ui(); }
                self.owned.store(m.screen_owned(), Ordering::Release);
                self.params.pipeline.lock().screen_owned = Some(m.screen_owned());
                crate::emit_log(&format!("WIRELESS-BOX: initial declaration {}; wait_for_grant={}", m.diagnostics(), !m.screen_owned()));
            }
            (m.screen_generation(), m.screen_grant_generation(), m.screen_owned(), m.declaration())
        };
        let response = self.control.request("POST", "/command", &declaration,
            "application/x-apple-binary-plist", &[], Duration::from_secs(5)).await?;
        crate::resource_trace::validate_ack(&format!("{label} RESOURCES"), &response)?;
        if self.params.id9_screen_bootstrap && !wireless_box {
            let claim = {
                let mut m = modes.lock();
                if m.screen_generation() == screen_revision { m.request_ui(); }
                self.owned.store(m.screen_owned(), Ordering::Release);
                revision = m.screen_grant_generation();
                owned = m.screen_owned();
                self.params.pipeline.lock().screen_owned = Some(owned);
                m.declaration()
            };
            let response = self.control.request("POST", "/command", &claim,
                "application/x-apple-binary-plist", &[], Duration::from_secs(5)).await?;
            crate::resource_trace::validate_ack(&format!("{label} SCREEN_CLAIM"), &response)?;
            if let Some(event) = &self.bootstrap_event {
                for id in &self.bootstrap_hids {
                    let body = hid_input_mode(id);
                    event.post_fire_and_forget("/command", &body, "application/x-apple-binary-plist").await?;
                    crate::emit_log(&format!("{label}: HID input mode initialized on event channel"));
                }
            }
        }
        crate::pipeline::activation(&self.params.pipeline, "RESOURCES_ACCEPTED");
        crate::emit_log(&format!("{label}: resource declaration accepted; local_screen_owned={owned}"));
        let sender = if owned && modes.lock().can_restore_screen(revision) {
            state.negotiated = true;
            match self.open().await {
                Ok(sender) => Some(sender),
                Err(error) => {
                    let _ = self.release_resource_stream(&mut state).await;
                    return Err(error);
                }
            }
        } else { None };
        let prepared = match prepare.await {
            Ok(value) => value,
            Err(error) => {
                drop(sender);
                if state.negotiated { let _ = self.release_resource_stream(&mut state).await; }
                return Err(error);
            }
        };
        let activation = if self.params.nbt_audio_first { crate::nbt::record_once(&self.control).await }
            else { crate::airplay::record_session(&self.control).await };
        if let Err(error) = activation {
            drop(sender);
            if state.negotiated { let _ = self.release_resource_stream(&mut state).await; }
            return Err(error);
        }
        crate::pipeline::activation(&self.params.pipeline, "RECORD");
        self.activated.store(true, Ordering::Release);
        crate::emit_log(&format!("{label}: RECORD accepted; video installation now permitted"));
        if let Some(sender) = sender {
            if let Err(error) = self.arm_box_hids(modes, revision).await {
                drop(sender);
                let _ = self.release_resource_stream(&mut state).await;
                return Err(error);
            }
            let (done, installed) = tokio::sync::oneshot::channel();
            let transport = sender.transport_for(revision);
            // The pump verifies both the latest grant and its revision after the network awaits.
            self.commands.send(ScreenCommand::InstallIfOwned {
                sender, modes: modes.clone(), revision, reply: done,
            }).await.map_err(|_| "视频泵已退出".to_string())?;
            if installed.await.map_err(|_| "视频安装未确认".to_string())?.is_ok() {
                state.installed = transport;
                state.ever_installed = true;
                if self.is_id9_bootstrap() {
                    state.id9_ui_recovery = Some(Id9BootstrapUiRecovery::armed(revision, std::time::Instant::now()));
                }
                crate::pipeline::activation(&self.params.pipeline, "VIDEO_CHANNEL_READY");
            } else {
                self.release_resource_stream(&mut state).await?;
            }
        }
        if wireless_box { state.startup_declaration = Some((revision, declaration)); }
        // A concurrent resource event can now reconcile; never keep the bootstrap lock across it.
        Ok(prepared)
    }

    // Pending senders have TCP diagnostics but never reached the pump's Pause path.
    fn discard_aibox_pending(&self, state: &mut ResourceStream, failed: bool) {
        let Some(sender) = state.aibox_pending.take() else { return; };
        state.aibox_hint_connection = None;
        let socket = sender.writer_token();
        drop(sender);
        let mut pipeline = self.params.pipeline.lock();
        if pipeline.control_trace_id == Some(self.control.trace_id()) &&
            socket.is_some_and(|w| w.ptr_eq(&pipeline.main_video_writes)) {
            pipeline.retire_video_tcp();
            if let Some(diag) = &mut pipeline.aibox { diag.hint = "retired"; }
            if failed { pipeline.video_stream = "FAILED".into(); }
        }
    }

    /// Query after event workers are stopped: graceful exit includes only negotiated streams.
    pub async fn resource_teardown(&self, audio: Option<i64>) -> Vec<Value> {
        let mut state = self.resource_state.lock().await;
        self.discard_aibox_pending(&mut state, false);
        let mut streams = Vec::new();
        if state.negotiated { streams.push(Value::dict(vec![("type",Value::int(110)),("uuid",Value::str(&self.uuid))])); }
        if let Some(kind) = audio { streams.push(Value::dict(vec![("type",Value::int(kind))])); }
        streams
    }

    pub(crate) fn ccnc_resume_deadline(&self, modes: &Mutex<Modes>) -> Option<(u64, tokio::time::Instant)> {
        if !self.params.ccnc_session(self.software_receiver, self.shared.is_some())
            || !self.activated.load(Ordering::Acquire) || !self.session_is_live() { return None; }
        modes.lock().ccnc_return().map(|(grant, since)| (grant, since + CCNC_RETURN_DEBOUNCE))
    }

    // One step only. The feedback worker services audio and newer grants between
    // checks. A newer borrow invalidates the timer even during Pause/TEARDOWN.
    pub(crate) async fn resume_ccnc_return(&self, modes: &Arc<Mutex<Modes>>, grant: u64)
        -> Result<Option<tokio::time::Instant>, String> {
        let current = || self.ccnc_resume_deadline(modes).filter(|(g, _)| *g == grant);
        let Some((_, deadline)) = current() else { return Ok(None); };
        if tokio::time::Instant::now() < deadline { return Ok(Some(deadline)); }
        let blocked = || self.control.without_pending_ccnc_claim(|| ()).is_none()
            || crate::wifi_iap2::ccnc_parking_blocked(self.wifi_iap_id);
        let recheck = || Some(tokio::time::Instant::now() + CCNC_GEAR_RECHECK);
        if blocked() { return Ok(recheck()); }
        let mut state = self.resource_state.lock().await;
        {
            // Serialize the decision with both parsed and applied claims.
            // Never hold these locks through Pause or the TEARDOWN reply.
            let live = modes.lock();
            if !self.session_is_live() || live.ccnc_return().map(|r| r.0) != Some(grant) { return Ok(None); }
            let admitted = self.control.without_pending_ccnc_claim(|| {
                crate::wifi_iap2::while_ccnc_parking_clear(self.wifi_iap_id, || {
                    if let Some(old) = state.installed.filter(|_| state.negotiated) {
                        state.ccnc_retiring = Some(old.connection_id);
                    }
                })
            }).flatten();
            if admitted.is_none() { return Ok(recheck()); }
        }
        if state.negotiated {
            crate::emit_log(&format!("HYUNDAI-CCNC: parking clear grant={grant} old={:?}; retire type 110 only", state.ccnc_retiring));
            self.release_resource_stream(&mut state).await?;
        }
        if current().is_none() { return Ok(None); }
        if blocked() { return Ok(recheck()); }
        let installed = self.setup_ccnc_return(&mut state, modes, grant).await?;
        if !installed && current().is_some() { return Ok(recheck()); }
        Ok(None)
    }

    async fn setup_ccnc_return(&self, state: &mut ResourceStream, modes: &Arc<Mutex<Modes>>, grant: u64)
        -> Result<bool, String> {
        // The control writer can be busy long after the old stream's TEARDOWN.
        // Only a SETUP that actually started writing can need targeted cleanup.
        let id = crate::airplay::random_positive_i64();
        let body = crate::airplay::build_screen_setup(id, &self.uuid);
        let valid = |live: &Modes| live.ccnc_return().is_some_and(|(revision, since)|
            revision == grant && since.elapsed() >= CCNC_RETURN_DEBOUNCE);
        let response = {
            let allocation = Mutex::new(&mut *state);
            let check = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
                let live = modes.lock();
                if !valid(&live) { return None; }
                // Same lock order as navigation feedback: modes -> shutdown -> RTSP -> pending.
                let authorized = || self.control.without_pending_mode_change(|| {
                    crate::wifi_iap2::while_ccnc_parking_clear(self.wifi_iap_id, write)
                }).flatten();
                let result = self.shutdown.while_running(|| self.control.while_session_live(authorized))??;
                if matches!(result, Some(Ok(n)) if n > 0) {
                    let mut stream = allocation.lock();
                    stream.negotiated = true;
                    stream.ccnc_retiring = Some(id as u64);
                }
                result
            };
            self.control.request_plist_while("SETUP", self.control.absolute_session_uri().unwrap_or("/"),
                &body, crate::rtsp::RtspChannel::SCREEN_SETUP_TIMEOUT, Some(&check)).await
        };
        if matches!(response, Err(crate::rtsp::RequestError::Withdrawn)) {
            crate::emit_log(&format!("HYUNDAI-CCNC: parking SETUP withdrawn before write grant={grant}"));
            return Ok(false);
        }
        // Remember a cancellation across the cleanup ACK. Gear can change back
        // while TEARDOWN is in flight, in which case the timer must resume.
        let mut retired = false;
        let sender = response.map_err(|e| e.to_string()).and_then(|reply| self.finish_screen_setup(id, reply, || {
            retired = !self.session_is_live() || !valid(&modes.lock())
                || self.control.without_pending_ccnc_claim(|| ()).is_none()
                || crate::wifi_iap2::ccnc_parking_blocked(self.wifi_iap_id);
            !retired
        }));
        let sender = match sender {
            Ok(sender) => sender,
            Err(error) => {
                if state.negotiated && self.session_is_live() { self.release_resource_stream(state).await?; }
                if retired || !valid(&modes.lock()) { return Ok(false); }
                return Err(error);
            }
        };
        state.ccnc_retiring = None;
        self.params.pipeline.lock().video_stream = "REBUILDING".into();
        self.install_resource_sender(state, modes, grant, sender).await
    }

    async fn release_resource_stream(&self, state: &mut ResourceStream) -> Result<(), String> {
        // Even if Pause fails, the parked sender is already gone. Retire only its own trace.
        let pending = state.aibox_pending.is_some();
        self.discard_aibox_pending(state, false);
        let (done, released) = tokio::sync::oneshot::channel();
        tokio::time::timeout(Duration::from_secs(3), async {
            self.commands.send(ScreenCommand::Pause(done)).await.map_err(|_| "video pump closed")?;
            released.await.map_err(|_| "video pause not acknowledged")
        }).await.map_err(|_| "视频释放超时".to_string())?.map_err(str::to_string)?;
        // Pump acknowledgement follows socket drop. Never retain stale TCP samples as live facts.
        if !pending { self.params.pipeline.lock().retire_video_tcp(); }
        state.installed = None;
        state.id9_ui_recovery = None;
        if let Some(signal) = &self.m2pro_first_request { signal.send_modify(|s| s.installed = None); }
        // Shutdown includes every still-negotiated stream in its own final TEARDOWN.
        if !self.session_is_live() { return Ok(()); }
        if state.negotiated {
            let mut fields = vec![("type", Value::int(110)), ("uuid", Value::str(&self.uuid))];
            if let Some(id) = state.ccnc_retiring {
                fields.push(("streamConnectionID", Value::int(id as i64)));
            }
            let body = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(fields)]))]));
            self.control.udp_media.set(110, false);
            let response = self.control.request("TEARDOWN", "/", &body, "application/x-apple-binary-plist", &[], Duration::from_secs(3)).await?;
            crate::emit_log(&format!("SCREEN-LIFECYCLE: screen-only TEARDOWN status={}; audio/control retained", response.status()));
            validate_screen_teardown(&response, &self.uuid, state.ccnc_retiring)?;
            state.ccnc_retiring = None;
            state.negotiated = false;
        }
        Ok(())
    }

    pub(crate) async fn reconcile_after_record(&self, modes: &Arc<Mutex<Modes>>) -> Result<(), String> {
        // Skip only the startup echo. Live requestUI and audio returns still get feedback.
        if self.params.is_wireless_box() || self.params.ccnc_startup() {
            let mut state = self.resource_state.lock().await;
            if self.params.is_zhiduojing_aibox() && state.startup_declaration.is_none() {
                // Live feedback may have installed this grant between bootstrap
                // and the caller's startup pass. Don't ask for a second ACK.
                let m = modes.lock();
                if self.session_is_live() && self.params.pipeline.lock().video_stream != "FAILED"
                    && (state.installed.is_some_and(|s| m.can_restore_screen(s.revision))
                        || (!m.screen_owned() && state.aibox_pending.is_some())) {
                    return Ok(());
                }
            }
            if let Some((grant, sent)) = state.startup_declaration.take() {
                let open = {
                    let m = modes.lock();
                    if self.session_is_live() && m.screen_grant_generation() == grant && m.declaration() == sent {
                        let mut pipeline = self.params.pipeline.lock();
                        if !m.screen_owned() && (!state.negotiated || state.aibox_pending.is_some()) {
                            pipeline.video_stream = "WAIT_OWNERSHIP".into();
                            return Ok(());
                        }
                        if m.screen_owned() && pipeline.video_stream != "FAILED"
                            && state.installed.is_some_and(|stream| stream.revision == grant) {
                            return Ok(());
                        }
                        self.params.ccnc_startup() && m.main_video_allowed() && !state.negotiated
                    } else { false }
                };
                if open && self.establish_resource_stream(&mut state, modes, grant, false).await?
                    && modes.lock().screen_grant_generation() == grant {
                    return Ok(());
                }
            }
        }
        self.reconcile_resource(modes, None).await
    }

    fn is_id9_bootstrap(&self) -> bool {
        self.params.head_unit_profile == "bmw_id9"
            && self.params.id9_screen_first()
            && !self.software_receiver
    }

    fn should_rebuild_id9_bootstrap_screen(
        &self,
        state: &mut ResourceStream,
        revision: u64,
        transport: u64,
        request_ui_at: Option<std::time::Instant>,
    ) -> bool {
        if !self.is_id9_bootstrap() {
            state.id9_ui_recovery = None;
            return false;
        }
        let Some(recovery) = state.id9_ui_recovery.as_mut() else { return false; };
        if revision != recovery.grant || transport != recovery.grant || self.has_mapped_touch(recovery.grant) {
            state.id9_ui_recovery = None;
            return false;
        }
        let Some(at) = request_ui_at else { return false; };
        if at.checked_duration_since(recovery.installed_at)
            .is_none_or(|age| age < ID9_UI_REBUILD_MIN_AGE)
        {
            return false;
        }
        match recovery.first_request_ui {
            None => {
                recovery.first_request_ui = Some(at);
                false
            }
            Some(first) => {
                if at.checked_duration_since(first)
                    .is_none_or(|gap| gap < ID9_UI_REBUILD_MIN_GAP)
                {
                    return false;
                }
                state.id9_ui_recovery = None;
                true
            }
        }
    }

    pub async fn reconcile_resource(&self, modes: &Arc<Mutex<Modes>>, audio_return: Option<u64>) -> Result<(), String> {
        self.reconcile_resource_with_options(modes, audio_return, None, false).await
    }

    #[cfg(test)]
    async fn reconcile_resource_with_ui(
        &self,
        modes: &Arc<Mutex<Modes>>,
        audio_return: Option<u64>,
        request_ui_at: Option<std::time::Instant>,
    ) -> Result<(), String> {
        self.reconcile_resource_with_options(modes, audio_return, request_ui_at, false).await
    }

    pub(crate) async fn reconcile_resource_with_options(
        &self,
        modes: &Arc<Mutex<Modes>>,
        audio_return: Option<u64>,
        request_ui_at: Option<std::time::Instant>,
        suppress_feedback: bool,
    ) -> Result<(), String> {
        // Event dispatch is already running before the initial global RECORD. It may update
        // arbitration, but no lifecycle SETUP can precede successful session activation.
        if !self.activated.load(Ordering::Acquire) { return Ok(()); }
        let mut state = self.resource_state.lock().await;
        state.startup_declaration = None;
        let mut pending_ui = request_ui_at;
        let mut skip_next_echo = suppress_feedback;
        loop {
            if !self.session_is_live() { return Err("屏幕控制会话已结束".into()); }
            let manual_take = std::mem::take(&mut state.ccnc_manual_take_pending);
            let (revision, transport, can_open, declaration, note) = {
                let live = modes.lock();
                // Predict the grant for the ACK check only. The RTSP writer
                // rechecks Take/Borrow under the modes lock at the first byte.
                let preview = manual_take.then(|| {
                    let mut next = live.clone();
                    next.claim_startup_500();
                    next
                });
                let m = preview.as_ref().unwrap_or(&live);
                let transport = m.main_transport_generation();
                (m.screen_grant_generation(), transport, m.can_open_main(transport), m.declaration(), m.diagnostics())
            };
            crate::emit_log(&format!("SCREEN-LIFECYCLE: reconcile {note} negotiated={} installed={:?}", state.negotiated, state.installed));
            // This also publishes audio/app updates while video is awaiting screen ownership.
            // A receiver-pushed modesChanged on ccNC was already acknowledged on the event
            // channel; avoid echoing the same snapshot back to the head unit.
            let skip_echo = std::mem::take(&mut skip_next_echo) && self.params.ccnc_startup() && !manual_take && audio_return.is_none();
            if !skip_echo {
                let feedback = if manual_take {
                    let result = self.control.send_live_modes(modes, &declaration, Duration::from_secs(3),
                        Some("hyundai_ccnc_manual")).await;
                    let live = modes.lock();
                    self.owned.store(live.main_video_allowed(), Ordering::Release);
                    self.params.pipeline.lock().screen_owned = Some(live.screen_owned());
                    result
                } else {
                    self.control.send_mode_feedback(modes, &declaration).await
                }.and_then(|response| {
                        if self.params.is_zhiduojing_aibox() {
                            crate::resource_trace::validate_ack("AIBox SCREEN_MODES", &response)?;
                            return Ok(response);
                        }
                        // Apply the same ACK rules to both ccNC declarations. A
                        // malformed status must not be mistaken for an absent key.
                        if self.params.ccnc_startup() && self.shared.is_some() {
                            crate::resource_trace::validate_ack("HYUNDAI-CCNC SCREEN_MODES", &response)?;
                            return Ok(response);
                        }
                        let business = bplist::parse_rtsp(&response.body).ok().and_then(|v| v.get("status").and_then(Value::as_int));
                        crate::emit_log(&format!("SCREEN-LIFECYCLE: modes feedback revision={revision} RTSP_status={} business_status={business:?}; receiver display unconfirmed", response.status()));
                        if response.status() != 200 || business.is_some_and(|s| s != 0) {
                            return Err("画面资源声明未被接受".into());
                        }
                        Ok(response)
                    });
                let response = match feedback {
                    Ok(response) => response,
                    Err(error) => {
                        // A rejected snapshot is not a broken video socket. Only retain
                        // the original, still-authorized M2PRO pump. Never confirm audio.
                        if (self.m2pro_first_request.is_some() || self.params.m2pro_bluetooth_handoff) && self.session_is_live() &&
                            state.installed.is_some_and(|stream| {
                                let m = modes.lock();
                                let p = self.params.pipeline.lock();
                                m.can_open_main(stream.revision) && p.m2pro_verified && p.video_stream != "FAILED" &&
                                    p.video_tcp.as_ref().is_some_and(|tcp| tcp.connection_id == stream.connection_id) &&
                                    crate::screen::installed_trace(&p, self.control.trace_id()).is_some()
                            }) {
                            crate::emit_log(&format!("M2PRO: modes feedback failed: {error}; retaining live type 110"));
                            return Ok(());
                        }
                        return Err(error);
                    }
                };
                if let Some(epoch) = audio_return.filter(|_| crate::audio_resource::response_accepted(response.status(), &response.body)) {
                    self.control.confirm_receiver_audio_return(modes, epoch);
                }
            }
            {
                let live = modes.lock();
                if live.screen_grant_generation() != revision { continue; }
                if live.ccnc_return().is_some() {
                    self.owned.store(false, Ordering::Release);
                    let mut pipeline = self.params.pipeline.lock();
                    if pipeline.video_stream != "FAILED" { pipeline.video_stream = "WAIT_OWNERSHIP".into(); }
                    return Ok(());
                }
            }
            let failed = self.params.pipeline.lock().video_stream == "FAILED";
            // A failed modes reply doesn't invalidate the socket. Only a failed
            // keepAlive removes the pending sender before a subsequent grant.
            if let Some(sender) = state.aibox_pending.take() {
                if !can_open {
                    state.aibox_pending = Some(sender);
                    self.params.pipeline.lock().video_stream = "WAIT_OWNERSHIP".into();
                    crate::emit_log("AIBox: holding type 110 TCP for screen grant, keepAlive only");
                    return Ok(());
                }
                crate::emit_log(&format!("AIBox: grant={revision} reuse type 110 connId={:?}, request VideoConfig + live IDR",
                    sender.connection_id()));
                if !self.install_resource_sender(&mut state, modes, transport, *sender).await? { continue; }
                if modes.lock().screen_grant_generation() != revision { continue; }
                return Ok(());
            }
            let id9_ui_rebuild = state.negotiated && can_open && !failed
                && state.installed.map(|s| s.revision) == Some(transport)
                && self.should_rebuild_id9_bootstrap_screen(&mut state, revision, transport, pending_ui.take());
            if state.negotiated && (!can_open || state.installed.map(|s|s.revision) != Some(transport) || failed || id9_ui_rebuild) {
                // #497 / #531: the pump retains its TCP and gates every picture
                // against live ownership. ccNC camera returns are handled above.
                let retained = self.params.ccnc_startup() || self.params.is_zhiduojing_aibox();
                if retained && self.shared.is_some() && !failed && state.installed.is_some() {
                    let label = if self.params.is_zhiduojing_aibox() { "AIBox" } else { "ccNC" };
                    // The event reader closes the video gate under this lock.
                    // A late ACK must not reopen it after a newer camera Borrow.
                    let conn_id = state.installed.map_or(0, |s| s.connection_id);
                    {
                        let live = modes.lock();
                        if live.screen_grant_generation() != revision || !self.session_is_live() { continue; }
                        let mut pipeline = self.params.pipeline.lock();
                        if pipeline.video_stream == "FAILED" { continue; }
                        if can_open {
                            state.installed = Some(GrantedTransport { revision: transport, connection_id: conn_id });
                        }
                        self.owned.store(can_open, Ordering::Release);
                        pipeline.video_stream = if can_open { "READY" } else { "WAIT_OWNERSHIP" }.into();
                    }
                    if can_open {
                        crate::emit_log(&format!(
                            "SCREEN-LIFECYCLE: {label} screen returned revision={revision}; reusing live type 110 connId={conn_id}"
                        ));
                    } else {
                        crate::emit_log(&format!(
                            "SCREEN-LIFECYCLE: {label} receiver holds screen revision={revision}; retaining live type 110 connId={conn_id}"
                        ));
                    }
                    return Ok(());
                }
                if id9_ui_rebuild {
                    let conn_id = state.installed.map_or(0, |s| s.connection_id);
                    crate::emit_log(&format!(
                        "ID9: repeated requestUI without mapped touch on initial screenGrant={revision} connId={conn_id}; one screen-only TEARDOWN + SETUP rebuild"
                    ));
                }
                self.release_resource_stream(&mut state).await?;
                // A grant arriving during TEARDOWN needs its own current declaration before SETUP.
                if modes.lock().screen_grant_generation() != revision { continue; }
            }
            if !can_open {
                self.params.pipeline.lock().video_stream = "WAIT_OWNERSHIP".into();
                crate::emit_log("SCREEN-LIFECYCLE: no screen grant; no video socket; audio/control remain active");
                return Ok(());
            }
            if state.negotiated {
                if let Some(stream) = state.installed.filter(|_| transport != revision) {
                    crate::emit_log(&format!("M2PRO: retained type 110 connId={} transport={transport} grant={revision}", stream.connection_id));
                }
                return Ok(());
            }
            crate::emit_log(&format!("SCREEN-LIFECYCLE: SETUP after modes feedback revision={revision}"));
            if !self.establish_resource_stream(&mut state, modes, transport, false).await? { continue; }
            // A change concurrent with installation must be reconciled even on the initial call.
            if modes.lock().screen_grant_generation() != revision { continue; }
            return Ok(());
        }
    }

    async fn establish_resource_stream(&self, state: &mut ResourceStream, modes: &Arc<Mutex<Modes>>,
        revision: u64, transport_retry: bool) -> Result<bool,String> {
        let aibox = self.params.is_zhiduojing_aibox();
        let can_connect = || {
            if aibox { return self.session_is_live(); }
            !transport_retry || (self.session_is_live() && modes.lock().can_open_main(revision))
        };
        if !self.session_is_live() || !modes.lock().begin_main_setup(revision) { return Ok(false); }
        self.params.pipeline.lock().video_stream = "REBUILDING".into();
        // SETUP may have allocated a stream even if its response or the local TCP dial failed.
        state.negotiated = true;
        let sender = match self.open_while(can_connect).await {
            Ok(sender) => sender,
            Err(error) => {
                if self.session_is_live() {
                    self.release_resource_stream(state).await?;
                }
                return Err(error);
            }
        };
        let installed = self.install_resource_sender(state, modes, revision, sender).await?;
        if aibox && !installed { self.keep_aibox_pending_alive(state); }
        Ok(installed)
    }

    async fn install_resource_sender(&self, state: &mut ResourceStream, modes: &Arc<Mutex<Modes>>,
        revision: u64, sender: crate::screen::ScreenSender) -> Result<bool, String> {
        let current = || self.session_is_live() && modes.lock().can_open_main(revision);
        if !state.ever_installed && current() {
            if let Err(error) = self.arm_box_hids(modes, revision).await {
                drop(sender);
                let _ = self.release_resource_stream(state).await;
                return Err(error);
            }
        }
        let transport = sender.transport_for(revision);
        let outcome = if current() {
            let (done, installed) = tokio::sync::oneshot::channel();
            self.commands.send(ScreenCommand::InstallIfOwned {
                sender, modes: modes.clone(), revision, reply: done,
            }).await.map_err(|_| "视频泵已退出".to_string())?;
            installed.await.map_err(|_| "视频安装未确认".to_string())?
        } else { Err(Box::new(sender)) };
        if let Err(sender) = outcome {
            // The receiver can take the screen while HID is being armed or
            // while the pump is queued. Preserve the untouched preconnected socket.
            if self.params.is_zhiduojing_aibox() && self.session_is_live() {
                crate::emit_log(&format!("AIBox: grant={revision} retired before install, keep type 110 connId={:?}", sender.connection_id()));
                state.aibox_pending = Some(sender);
                return Ok(false);
            }
            if self.params.ccnc_session(self.software_receiver, self.shared.is_some()) {
                state.ccnc_retiring = sender.connection_id();
            }
            drop(sender);
            if self.session_is_live() { self.release_resource_stream(state).await?; }
            return Ok(false);
        }
        state.installed = transport;
        if let Some(signal) = &self.m2pro_first_request { signal.send_modify(|s| s.installed = transport); }
        if state.ever_installed { self.params.pipeline.lock().screen_rebuilds += 1; }
        state.ever_installed = true;
        crate::emit_log(&format!("SCREEN-LIFECYCLE: stream installed revision={revision}; fresh config/IDR requested; global RECORD retained"));
        Ok(true)
    }
}

fn validate_screen_teardown(reply: &crate::rtsp::RtspMessage, uuid: &str, retiring: Option<u64>) -> Result<(), String> {
    const STAGE: &str = "SCREEN_TEARDOWN";
    crate::resource_trace::validate_ack(STAGE, reply)?;
    if reply.body.is_empty() { return Ok(()); }
    let body = bplist::parse_rtsp(&reply.body).map_err(|_| format!("{STAGE} malformed response"))?;
    if let Some(streams) = body.get("streams") {
        let streams = streams.as_array().ok_or_else(|| format!("{STAGE} invalid streams"))?;
        for stream in streams {
            if stream.as_dict().is_none()
                || stream.get("type").is_some_and(|value| value.as_int() != Some(110))
                || stream.get("uuid").is_some_and(|value| value.as_str() != Some(uuid))
                || retiring.is_some_and(|id| stream.get("streamConnectionID").is_some_and(|v| v.as_int() != Some(id as i64)))
                || stream.get("status").is_some_and(|value| value.as_int() != Some(0)) {
                return Err(format!("{STAGE} rejected stream or identity mismatch"));
            }
        }
    }
    Ok(())
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use std::sync::atomic::AtomicBool;
    use tokio::{net::{TcpListener,TcpStream,UdpSocket},io::{AsyncReadExt,AsyncWriteExt},sync::{mpsc,Notify}};
    use crate::{airplay::{AirplayParams,SocketProvider},engine::{SourceEvent,PumpStat,video_pump},rtsp::{RtspChannel,RtspMessage}};

    struct Factory;
    impl SocketProvider for Factory {
        fn open_tcp(&self,host:&str,port:u16,_timeout:u32)->Option<TcpStream> {
            let socket=std::net::TcpStream::connect((host,port)).ok()?;
            socket.set_nonblocking(true).ok()?;TcpStream::from_std(socket).ok()
        }
        fn open_udp(&self,_host:&str,_port:u16)->Option<UdpSocket> { None }
    }
    pub(crate) async fn read(car:&mut TcpStream)->RtspMessage {
        tokio::time::timeout(Duration::from_secs(2),async {
            let mut buffer = Vec::new();
            while !buffer.ends_with(b"\r\n\r\n") {
                buffer.push(car.read_u8().await.unwrap());
            }
            let header = std::str::from_utf8(&buffer).unwrap();
            let length = header.lines().filter_map(|line| line.split_once(':'))
                .find(|(name, _)| name.eq_ignore_ascii_case("Content-Length"))
                .map_or(0, |(_, length)| length.trim().parse::<usize>().unwrap());
            let header_len = buffer.len();
            buffer.resize(header_len + length, 0);
            car.read_exact(&mut buffer[header_len..]).await.unwrap();
            crate::rtsp::parse_rtsp_messages(&mut buffer).unwrap().pop().unwrap()
        }).await.unwrap()
    }

    #[tokio::test]
    async fn fixture_reads_coalesced_rtsp_requests_in_wire_order() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let mut client = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut server, _) = listener.accept().await.unwrap();
        client.write_all(b"POST /command RTSP/1.0\r\nCSeq: 1\r\nContent-Length: 3\r\n\r\nabcSETUP / RTSP/1.0\r\nCSeq: 2\r\nContent-Length: 0\r\n\r\n").await.unwrap();
        let command = read(&mut server).await;
        assert_eq!(command.cseq(), Some(1));
        assert_eq!(command.body, b"abc");
        assert_eq!(read(&mut server).await.cseq(), Some(2));
    }
    pub(crate) async fn reply(car:&mut TcpStream,message:&RtspMessage,status:u16,body:&[u8]) {
        car.write_all(format!("RTSP/1.0 {status} Reply\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n",message.cseq().unwrap(),body.len()).as_bytes()).await.unwrap();
        car.write_all(body).await.unwrap();
    }
    fn borrow_params(unborrow:i64) -> Value {
        Value::dict(vec![("resources",Value::array(vec![Value::dict(vec![
            ("resourceID",Value::int(1)),("transferType",Value::int(3)),
            ("transferPriority",Value::int(500)),("unborrowConstraint",Value::int(unborrow)),
        ])]))])
    }
    fn borrow(modes:&mut Modes,unborrow:i64) {
        assert!(modes.change(&borrow_params(unborrow)));
    }
    pub(crate) struct Fixture {
        pub(crate) session:Arc<ScreenSession>,modes:Arc<Mutex<Modes>>,pub(crate) car:TcpStream,video:TcpListener,
        source:crate::video_queue::Sender,pump:tokio::task::JoinHandle<()>,
    }
    impl Drop for Fixture {fn drop(&mut self) {self.pump.abort();}}
    impl Fixture {
        pub(crate) async fn new(modes:Modes)->Self { Self::with_bootstrap(modes, false).await }
        async fn with_bootstrap(modes:Modes, mbux:bool)->Self {
            let listener=TcpListener::bind("127.0.0.1:0").await.unwrap();
            let socket=TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let (car,_)=listener.accept().await.unwrap();let (r,w)=socket.into_split();
            let (control,_)=RtspChannel::spawn(r,w,None);
            let video=TcpListener::bind("127.0.0.1:0").await.unwrap();
            let pipeline=Arc::new(Mutex::new(crate::pipeline::Pipeline::new()));
            pipeline.lock().audio_ready=true;
            let params=AirplayParams {
                corsair_audio:None,
                wifi_mac_address:None,
                manual_connection:false,
                car_ip:"127.0.0.1".into(),airplay_port:7000,device_id:"test".into(),device_name:"Test phone".into(),identity_path:"unused".into(),
                receiver_id:None,receiver_model:None,receiver_previously_connected:true,enable_audio:true,audio_codec:String::new(),video_codec:String::new(),bmw_capabilities:true,microphone_probe:None,keep_alive_stats:false,request_receiver_stats:false,
                call_audio_enabled: false, independent_navigation_audio: true,
                head_unit_profile:if mbux { "mercedes_mbux" } else { "bmw_id85" }.into(),
                bmw_box_bootstrap:!mbux,skip_bluetooth_handoff:false,cadillac_bluetooth_handoff:false,m2pro_bluetooth_handoff:false,m2pro_can_learn:false,denso_outback_hint:false,mbux_screen_bootstrap:mbux,id9_screen_bootstrap:false,nbt_audio_first:false,mbux_media_compat:false,desktop_receiver:false,width:1920,height:720,touch_display:None,touch_rect:None,
                encoder_size:Arc::new(Mutex::new((1920,720))),touch_size:Arc::new(Mutex::new((1920,720))),
                carwith_display:None,carlife_theme:None,carwith_media_rate:None,carwith_stretch:false,system_carlife_source:false,screen_resource_lifecycle:true,pipeline:pipeline.clone(),
            };
            let (commands,rx)=mpsc::channel(2);let (source,video_rx)=crate::video_queue::channel();
            let pump=tokio::spawn(video_pump(Arc::new(Notify::new()),Arc::new(Mutex::new(PumpStat::default())),true,pipeline,rx,video_rx,None,30,None,None));
            let owned=Arc::new(AtomicBool::new(modes.screen_owned()));
            let session=Arc::new(ScreenSession {control,shutdown:Arc::new(crate::shutdown::EngineShutdown::new()),wifi_iap_id:0,factory:Arc::new(Factory),params,shared:Some([9;32]),uuid:"screen-test".into(),transport_failures:tokio::sync::watch::channel(None).0,first_frame_written:None,
                startup_claim:None,
                m2pro_first_request:None,hevc_allowed:false,keep_stats:false,software_receiver:false,display:(1920,720),owned,commands,bootstrap_event:None,bootstrap_hids:Vec::new(),activated:AtomicBool::new(!mbux),mapped_touch_grant:std::sync::atomic::AtomicU64::new(0),resource_state:tokio::sync::Mutex::new(Default::default())});
            Self {session,modes:Arc::new(Mutex::new(modes)),car,video,source,pump}
        }
        fn reconcile(&self)->tokio::task::JoinHandle<Result<(),String>> {
            let session=self.session.clone();let modes=self.modes.clone();
            tokio::spawn(async move {session.reconcile_resource(&modes, None).await})
        }
        fn update(&self,f:impl FnOnce(&mut Modes)) {
            let mut modes=self.modes.lock();
            let awaiting_grant = modes.m2pro_transport() && !modes.screen_owned();
            f(&mut modes);
            if awaiting_grant { crate::screen::m2pro_screen_returned(&self.session.params.pipeline, &mut modes, self.session.m2pro_first_request.is_some()); }
            self.session.owned.store(modes.screen_owned() && modes.ccnc_return().is_none(),Ordering::Release);
        }
        async fn modes_reply(&mut self,owner:i64) {
            self.modes_reply_with_audio(owner, 1).await;
        }
        async fn modes_reply_with_audio(&mut self,owner:i64,audio:i64) {
            let request=read(&mut self.car).await;assert!(request.first_line.starts_with("POST /command "));
            let body=bplist::parse(&request.body).unwrap();assert_eq!(body.get("type").and_then(Value::as_str),Some("modesChanged"));
            let resources=body.get("params").unwrap().get("resources").unwrap().as_array().unwrap();
            assert_eq!(resources[0].get("entity").and_then(Value::as_int),Some(owner));
            assert_eq!(resources[1].get("entity").and_then(Value::as_int),Some(audio));
            reply(&mut self.car,&request,200,&[]).await;
        }
        pub(crate) async fn setup_reply(&mut self,request:&RtspMessage)->(TcpStream,u64) {
            assert!(request.first_line.starts_with("SETUP "));
            let body=bplist::parse(&request.body).unwrap();let streams=body.get("streams").unwrap().as_array().unwrap();
            assert_eq!(streams.len(),1);assert_eq!(streams[0].get("type").and_then(Value::as_int),Some(110));
            let id=streams[0].get("streamConnectionID").and_then(Value::as_int).unwrap() as u64;
            let response=bplist::encode(&Value::dict(vec![("streams",Value::array(vec![Value::dict(vec![
                ("type",Value::int(110)),("dataPort",Value::int(self.video.local_addr().unwrap().port() as i64)),
            ])]))]));
            reply(&mut self.car,request,200,&response).await;
            let (peer,_)=tokio::time::timeout(Duration::from_secs(2),self.video.accept()).await.unwrap().unwrap();
            (peer,id)
        }
        async fn teardown_reply(&mut self) {
            let request=read(&mut self.car).await;assert!(request.first_line.starts_with("TEARDOWN "));
            let body=bplist::parse(&request.body).unwrap();let streams=body.get("streams").unwrap().as_array().unwrap();
            assert_eq!(streams.len(),1);assert_eq!(streams[0].get("type").and_then(Value::as_int),Some(110));
            reply(&mut self.car,&request,200,&[]).await;
        }
        async fn video_frame(&self,peer:&mut TcpStream,id:u64) {
            self.source.send(SourceEvent::h264(2000, vec![0,0,0,1,0x67,0x42,0,0x1f,0,0,0,1,0x68,1,0,0,0,1,0x65,2])).unwrap();
            tokio::time::timeout(Duration::from_secs(2),async {
                let mut config=false;
                loop {
                    let mut header=[0;128];peer.read_exact(&mut header).await.unwrap();
                    let mut body=vec![0;u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];peer.read_exact(&mut body).await.unwrap();
                    match header[4] {
                        1=>{config=true;assert_eq!(header[6],4);},
                        0=>{assert!(config);let plain=crate::crypto::chacha_open(&crate::airplay::stream_key(&[9;32],id),&crate::crypto::nonce64(0),&body,&header).unwrap();assert_eq!(plain,vec![0,0,0,2,0x65,2]);break;},
                        _=>{},
                    }
                }
            }).await.unwrap();
        }
    }
    #[tokio::test]
    async fn nbt_screen_then_audio_then_record_with_failure_cleanup() {
        for fail in [false,true] {
            let mut f=Fixture::with_bootstrap(Modes::initial(),true).await;
            {let session=Arc::get_mut(&mut f.session).unwrap();
                session.params.mbux_screen_bootstrap=false;session.params.nbt_audio_first=true;}
            let session=f.session.clone();let modes=f.modes.clone();
            let task=tokio::spawn(async move {
                let control=session.control.clone();
                session.bootstrap_before_record_with(&modes,async move {
                    let r=control.request("SETUP","/",b"test audio","application/octet-stream",&[],Duration::from_secs(2)).await?;
                    if r.status()!=200 {return Err("audio rejected".into());} Ok(42)
                }).await
            });
            f.modes_reply(1).await;
            let setup=read(&mut f.car).await;let(mut video,id)=f.setup_reply(&setup).await;
            let audio=read(&mut f.car).await;assert_eq!(audio.body,b"test audio");
            assert!(!f.session.activated.load(Ordering::Acquire));
            reply(&mut f.car,&audio,if fail{400}else{200},&[]).await;
            if fail {
                f.teardown_reply().await; // No RECORD is allowed on failed audio preparation.
                assert!(task.await.unwrap().is_err());
                assert!(!f.session.activated.load(Ordering::Acquire));
                assert!(!f.session.resource_state.lock().await.negotiated);
            } else {
                let record=read(&mut f.car).await;assert_eq!(record.first_line,"RECORD / RTSP/1.0");
                reply(&mut f.car,&record,200,&[]).await;
                assert_eq!(task.await.unwrap().unwrap(),42);
                f.video_frame(&mut video,id).await;
                crate::nbt::record_once(&f.session.control).await.unwrap();
                let streams = f.session.resource_teardown(Some(102)).await;
                assert_eq!(streams[1].get("type").and_then(Value::as_int),Some(102));
            }
            let mut byte=[0];assert!(tokio::time::timeout(Duration::from_millis(30),f.car.read(&mut byte)).await.is_err());
        }
    }
    fn startup_screen_modes(constraint: i64) -> Modes {
        let info=Value::dict(vec![("modes",Value::dict(vec![("initialPermanentEntity",Value::array(vec![
            Value::dict(vec![("resourceID",Value::int(1)),("permanentEntity",Value::int(2)),
                ("takeConstraint",Value::int(constraint)),("borrowConstraint",Value::int(100))]),
        ]))]))]);
        Modes::from_info(&info,true,true)
    }
    async fn shared_screen_fixture() -> Fixture {
        let mut f = Fixture::new(startup_screen_modes(500)).await;
        let s = Arc::get_mut(&mut f.session).unwrap();
        s.params.head_unit_profile = "generic".into();
        s.params.bmw_capabilities = false;
        s.params.bmw_box_bootstrap = false;
        s.params.screen_resource_lifecycle = false;
        s.activated.store(false, Ordering::Release);
        s.startup_claim = s.params.shared_screen_claim(&f.modes.lock(), true, "smart-DHU", false);
        s.params.pipeline.lock().control_trace_id = Some(s.control.trace_id());
        f
    }

    fn shared_receiver_take(m: &mut Modes) {
        assert!(m.change(&Value::dict(vec![("resources", Value::array(vec![Value::dict(vec![
            ("resourceID", Value::int(1)), ("transferType", Value::int(1)),
            ("transferPriority", Value::int(500)), ("takeConstraint", Value::int(500)),
            ("borrowConstraint", Value::int(100)),
        ])]))])));
    }

    fn end_parking(m: &mut Modes) {
        assert!(m.change(&Value::dict(vec![("resources", Value::array(vec![
            Value::dict(vec![("resourceID", Value::int(1)), ("transferType", Value::int(4))])
        ]))])));
    }

    #[tokio::test]
    async fn smart_dhu_requires_current_exact_model_and_previous_session_unless_manual() {
        let f = shared_screen_fixture().await;
        let mut p = f.session.params.clone();
        let eligible = |p: &crate::airplay::AirplayParams, fresh, model: &str, desktop| {
            p.shared_screen_claim(&f.modes.lock(), fresh, model, desktop).is_some()
        };
        p.receiver_model = Some("smart-DHU".into());
        assert!(!eligible(&p, false, "smart-DHU", false));
        assert!(!eligible(&p, true, "", false));
        assert!(!eligible(&p, true, "smart-DHU Plus", false));
        assert!(eligible(&p, true, "smart-DHU", false));
        p.receiver_previously_connected = false;
        assert!(!eligible(&p, true, "smart-DHU", false));
        p.manual_connection = true;
        assert!(eligible(&p, true, "Other", false));
        assert!(!eligible(&p, true, "Other", true));
        assert!(p.shared_screen_claim(&startup_screen_modes(1000), true, "Other", false).is_none());
        assert!(p.shared_screen_claim(&startup_screen_modes(100), true, "Other", false).is_none());
        p.bmw_capabilities = true;
        assert!(!eligible(&p, true, "MGU", false));
    }

    #[tokio::test]
    async fn smart_dhu_reconnect_declares_phone_and_starts_one_live_stream() {
        let mut f = shared_screen_fixture().await;
        f.session.params.pipeline.lock().screen_source = Some(std::sync::Weak::new());
        let (session, modes) = (f.session.clone(), f.modes.clone());
        let task = tokio::spawn(async move {
            let declaration = modes.lock().declaration();
            session.activate_shared(&modes, &declaration).await.unwrap();
            crate::airplay::activate_screen_before_handoff(&session, &modes,
                None::<std::future::Ready<Result<(), String>>>, false, false).await.unwrap();
        });
        let record = read(&mut f.car).await;
        assert!(record.first_line.starts_with("RECORD "));
        reply(&mut f.car, &record, 200, &[]).await;
        f.modes_reply(1).await;
        let setup = read(&mut f.car).await;
        let (mut peer, id) = f.setup_reply(&setup).await;
        task.await.unwrap();
        assert!(f.session.owned.load(Ordering::Acquire));
        use crate::video_format::{FrameOrigin, VideoCodec};
        tokio::time::timeout(Duration::from_secs(1), async {
            while f.session.params.pipeline.lock().keyframe_trace.upgrade().is_none() {
                tokio::task::yield_now().await;
            }
        }).await.unwrap();
        for nonce in 0..=2 {
            let old = crate::timing::monotonic_nanos() / 1_000;
            tokio::time::sleep(Duration::from_millis(2)).await;
            if nonce != 0 {
                let pipeline = &f.session.params.pipeline;
                let control = f.session.control.trace_id();
                if nonce == 1 { f.update(shared_receiver_take); } else { f.update(|m| borrow(m, 1000)); }
                assert!(!f.session.owned.load(Ordering::Acquire));
                crate::screen::retained_screen_changed(pipeline, control, false, f.modes.lock().screen_grant_generation());
                if nonce == 1 { f.update(|m| m2pro_release(m, &[1])); } else { f.update(end_parking); }
                assert!(f.session.owned.load(Ordering::Acquire));
                crate::screen::retained_screen_changed(pipeline, control, true, f.modes.lock().screen_grant_generation());
            }
            let fresh = crate::timing::monotonic_nanos() / 1_000;
            let tag = 8 + nonce as u8;
            for (pts_us, origin, byte) in [(fresh, FrameOrigin::Cached, 6), (if nonce == 0 { 1 } else { old }, FrameOrigin::Live, 7), (fresh, FrameOrigin::Live, tag)] {
                f.source.send(SourceEvent::VideoFrameTagged {
                    pts_us, data: vec![0,0,1,0x67,0x42,0,0x1f,0,0,1,0x68,1,0,0,1,0x65,byte],
                    codec: VideoCodec::H264, origin, projection_trace: 0, source_at: None,
                }).unwrap();
            }
            next_m2pro_record(&mut peer, 1, id, nonce).await;
            assert_eq!(next_m2pro_record(&mut peer, 0, id, nonce).await, [0,0,0,2,0x65,tag]);
        }
    }

    #[tokio::test]
    async fn smart_dhu_queued_take_does_not_change_parking_permanent_owner() {
        let mut f = shared_screen_fixture().await;
        let (session, modes) = (f.session.clone(), f.modes.clone());
        let task = tokio::spawn(async move {
            let declaration = modes.lock().declaration();
            session.activate_shared(&modes, &declaration).await.unwrap();
        });
        let record = read(&mut f.car).await;
        let held = f.session.control.hold_writer_for_test().await;
        reply(&mut f.car, &record, 200, &[]).await;
        tokio::time::timeout(Duration::from_secs(1), async {
            while !f.session.params.pipeline.lock().record_accepted { tokio::task::yield_now().await; }
        }).await.unwrap();
        f.update(|m| borrow(m, 1000));
        drop(held);
        let request = read(&mut f.car).await;
        let body = bplist::parse(&request.body).unwrap();
        let screen = &body.get("params").unwrap().get("resources").unwrap().as_array().unwrap()[0];
        assert_eq!(screen.get("entity").and_then(Value::as_int), Some(2));
        assert_eq!(screen.get("permanentEntity").and_then(Value::as_int), Some(2));
        reply(&mut f.car, &request, 200, &[]).await;
        task.await.unwrap();
        assert!(!f.session.owned.load(Ordering::Acquire));
    }

    #[tokio::test]
    async fn smart_dhu_return_before_sender_install_discards_delayed_idr() {
        use crate::video_format::{FrameOrigin, VideoCodec};
        let mut f = shared_screen_fixture().await;
        let pipeline = f.session.params.pipeline.clone();
        let control = f.session.control.trace_id();
        pipeline.lock().screen_source = Some(std::sync::Weak::new());
        f.update(|m| assert!(m.claim_startup_500()));
        let session = f.session.clone();
        let task = tokio::spawn(async move { session.open().await.unwrap() });
        let setup = read(&mut f.car).await;
        let (_peer, _) = f.setup_reply(&setup).await;
        let mut sender = task.await.unwrap();
        f.update(|m| borrow(m, 1000));
        crate::screen::retained_screen_changed(&pipeline, control, false, 1);
        let old = crate::timing::monotonic_nanos() / 1_000;
        tokio::time::sleep(Duration::from_millis(2)).await;
        f.update(end_parking);
        crate::screen::retained_screen_changed(&pipeline, control, true, 2);
        sender.activate_keyframe_trace();
        let stale = |pts| sender.stale_for_return(Some(tokio::time::Instant::now()), pts,
            FrameOrigin::Live, VideoCodec::H264, &[0,0,1,0x65,2]);
        assert!(stale(old));
        assert!(!stale(crate::timing::monotonic_nanos() / 1_000));
    }

    #[tokio::test]
    async fn smart_dhu_late_ack_respects_take_or_parking_borrow_and_return() {
        for parking in [false, true] {
            let mut f = shared_screen_fixture().await;
            let (session, modes) = (f.session.clone(), f.modes.clone());
            let task = tokio::spawn(async move {
                let declaration = modes.lock().declaration();
                session.activate_shared(&modes, &declaration).await.unwrap();
            });
            let record = read(&mut f.car).await;
            reply(&mut f.car, &record, 200, &[]).await;
            let request = read(&mut f.car).await;
            assert!(f.modes.lock().screen_owned());
            if parking { f.update(|m| borrow(m, 1000)); } else { f.update(shared_receiver_take); }
            reply(&mut f.car, &request, 200, &[]).await;
            task.await.unwrap();
            assert!(!f.session.owned.load(Ordering::Acquire));
            assert_eq!(f.session.params.pipeline.lock().screen_owned, Some(false));
            if parking { f.update(end_parking); } else { f.update(|m| m2pro_release(m, &[1])); }
            assert!(f.session.owned.load(Ordering::Acquire));
            assert!(f.modes.lock().audio_owned());
        }
    }

    #[tokio::test]
    async fn smart_dhu_receiver_decision_during_record_cancels_startup_claim() {
        for transfer in [1, 3] {
            let mut f = shared_screen_fixture().await;
            let (session, modes) = (f.session.clone(), f.modes.clone());
            let task = tokio::spawn(async move {
                let declaration = modes.lock().declaration();
                session.activate_shared(&modes, &declaration).await.unwrap();
            });
            let record = read(&mut f.car).await;
            assert!(record.first_line.starts_with("RECORD "));
            f.update(|m| if transfer == 3 { borrow(m, 100); } else { shared_receiver_take(m); });
            reply(&mut f.car, &record, 200, &[]).await;
            f.modes_reply(2).await;
            task.await.unwrap();
            assert!(!f.session.owned.load(Ordering::Acquire));
        }
    }

    async fn streaming_mgu(start: std::time::Instant) -> (Fixture, RtspMessage, TcpStream, u64, tokio::task::JoinHandle<()>, u128, u128) {
        let mut f = Fixture::new(startup_screen_modes(500)).await;
        f.session.activated.store(false, Ordering::Release);
        let session = f.session.clone();
        let modes = f.modes.clone();
        let revision = modes.lock().screen_generation();
        let claim = tokio::spawn(async move {session.claim_box_startup_screen(&modes, revision).await});
        f.modes_reply(1).await;
        claim.await.unwrap().unwrap();
        let session = f.session.clone();
        let modes = f.modes.clone();
        let setup = tokio::spawn(async move {
            let mut tasks = Vec::new();
            let handoff = crate::airplay::start_mgu_handoff(&mut tasks, session.control.clone(),
                "phone".into(), session.shutdown.clone(), |write| Some(write()));
            assert!(!crate::airplay::activate_screen_before_handoff(&session, &modes, Some(handoff), false, false).await.unwrap());
            tasks.pop().unwrap()
        });
        f.modes_reply(1).await;
        let request = read(&mut f.car).await;
        let setup_ms = start.elapsed().as_millis();
        let (mut video, id) = f.setup_reply(&request).await;
        let handoff = read(&mut f.car).await;
        assert_eq!(bplist::parse(&handoff.body).unwrap().get("type").and_then(Value::as_str), Some("disableBluetooth"));
        let task = setup.await.unwrap();
        f.video_frame(&mut video, id).await;
        let idr_ms = start.elapsed().as_millis();
        (f, handoff, video, id, task, setup_ms, idr_ms)
    }

    #[tokio::test]
    async fn first_ui_after_mgu_startup_keeps_stream_and_sends_declaration() {
        let (mut f, handoff, mut video, id, task, _, _) = streaming_mgu(std::time::Instant::now()).await;
        reply(&mut f.car, &handoff, 200, &[]).await;
        task.await.unwrap();

        f.update(Modes::request_ui);
        let reconcile = f.reconcile();
        f.modes_reply(1).await;
        // A healthy stream can still deliver a P-frame encrypted under the original key.
        verify_followup_frame(&f, &mut video, id, 0x33).await;
        reconcile.await.unwrap().unwrap();
        assert_eq!(f.session.params.pipeline.lock().screen_rebuilds, 0);
    }

    #[tokio::test]
    async fn first_ui_during_mgu_setup_preserves_inflight_grant() {
        let mut modes = startup_screen_modes(500);
        assert!(modes.claim_startup_screen());
        let mut f = Fixture::new(modes).await;
        let setup = f.reconcile();
        f.modes_reply(1).await;
        let request = read(&mut f.car).await;
        f.update(Modes::request_ui);
        let ui = f.reconcile();
        let (mut video, id) = f.setup_reply(&request).await;
        f.modes_reply(1).await;
        setup.await.unwrap().unwrap();
        ui.await.unwrap().unwrap();
        f.video_frame(&mut video, id).await;
    }

    async fn ccnc_fixture() -> Fixture {
        ccnc_startup_fixture(100, false).await
    }

    async fn ccnc_startup_fixture(priority: i64, manual: bool) -> Fixture {
        // #401 and #478 declare iOS owners then Take both resources at 100 and 500 respectively.
        let info = Value::dict(vec![("modes", Value::dict(vec![
            ("initialPermanentEntity", Value::array((1..=2).map(|id| Value::dict(vec![
                ("resourceID", Value::int(id)), ("permanentEntity", Value::int(1)),
            ])).collect())),
            ("resources", Value::array((1..=2).map(|id| Value::dict(vec![
                ("resourceID", Value::int(id)), ("transferType", Value::int(1)),
                ("transferPriority", Value::int(priority)), ("takeConstraint", Value::int(priority)),
                ("borrowConstraint", Value::int(100)),
            ])).collect())),
            ("appStates", Value::array(vec![
                Value::dict(vec![("appStateID", Value::int(2)), ("state", Value::Bool(false))]),
                Value::dict(vec![("appStateID", Value::int(1)), ("speechMode", Value::int(-1))]),
                Value::dict(vec![("appStateID", Value::int(3)), ("state", Value::Bool(false))]),
            ])),
        ]))]);
        let mut f = Fixture::new(Modes::ccnc_initial(&info, true)).await;
        let session = Arc::get_mut(&mut f.session).unwrap();
        session.params.head_unit_profile = "hyundai_ccnc".into();
        session.control.watch_ccnc_parking();
        session.params.manual_connection = manual;
        session.params.bmw_capabilities = false;
        session.params.bmw_box_bootstrap = false;
        session.activated.store(false, Ordering::Release);
        f
    }

    #[tokio::test]
    async fn ccnc_delays_only_the_first_main_video_keepalive() {
        use tokio::time::advance;
        // A second ccNC session must wait again. The following BMW session
        // must keep its own normal cadence even in the same runtime.
        for ccnc in [true, true, false] {
            let mut f = if ccnc { ccnc_fixture().await } else { Fixture::new(Modes::initial()).await };
            tokio::time::pause();
            let session = f.session.clone();
            let opening = tokio::spawn(async move { session.open().await.unwrap() });
            let setup = read(&mut f.car).await;
            let (mut peer, _) = f.setup_reply(&setup).await;
            let mut sender = opening.await.unwrap();
            sender.activate_keyframe_trace();
            if ccnc {
                advance(Duration::from_millis(199)).await;
                sender.maybe_send_keep_alive().await.unwrap();
                let early = sender.diagnostics();
                assert!(early.contains("keepalive_writes=0 "), "ccnc=true early {early}");
                advance(Duration::from_millis(1)).await;
                sender.maybe_send_keep_alive().await.unwrap();
                let first = sender.diagnostics();
                assert!(first.contains("keepalive_writes=1 first_keepalive_ms=200 "), "ccnc=true first {first}");
                for writes in 2..=3 {
                    advance(Duration::from_secs(1)).await;
                    sender.maybe_send_keep_alive().await.unwrap();
                    let report = sender.diagnostics();
                    assert!(report.contains(&format!("keepalive_writes={writes} ")), "ccnc=true writes={writes} {report}");
                }
            } else {
                for second in 1..=4 {
                    advance(Duration::from_secs(1)).await;
                    sender.maybe_send_keep_alive().await.unwrap();
                    let report = sender.diagnostics();
                    assert!(report.contains(&format!("keepalive_writes={second} ")), "ccnc=false second={second} {report}");
                }
            }
            tokio::time::resume();
            drop(sender);
            let mut wire = Vec::new();
            peer.read_to_end(&mut wire).await.unwrap();
            let mut empty = [0u8; 128];
            empty[4] = 2;
            assert_eq!(wire, empty.repeat(if ccnc { 3 } else { 4 }));
        }
    }

    #[tokio::test]
    async fn ccnc_untake_during_record_is_in_first_declaration() {
        let mut f = ccnc_fixture().await;
        let (session, modes) = (f.session.clone(), f.modes.clone());
        let task = tokio::spawn(async move {
            session.activate_ccnc(&modes).await.unwrap();
            session.activated.store(true, Ordering::Release);
            session.reconcile_after_record(&modes).await.unwrap();
        });
        let record = read(&mut f.car).await;
        assert!(record.first_line.starts_with("RECORD "));
        f.update(|m| {
            let release = Value::dict(vec![("resourceID", Value::int(1)), ("transferType", Value::int(2))]);
            let command = Value::dict(vec![("type", Value::str("changeModes")),
                ("params", Value::dict(vec![("resources", Value::array(vec![release]))]))]);
            m.response(&command, &Default::default()).unwrap();
            assert!(m.screen_owned());
        });
        reply(&mut f.car, &record, 200, &[]).await;
        f.modes_reply_with_audio(1, 2).await;
        let setup = read(&mut f.car).await;
        let (_video, _) = f.setup_reply(&setup).await;
        task.await.unwrap();
    }

    #[tokio::test]
    async fn ccnc_invalid_screen_ack_cannot_start_video() {
        verify_ccnc_invalid_ack(ccnc_fixture().await).await;
        verify_ccnc_invalid_ack(ccnc_startup_fixture(500, true).await).await;
    }

    async fn verify_ccnc_invalid_ack(mut f: Fixture) {
        let (session, modes) = (f.session.clone(), f.modes.clone());
        let task = tokio::spawn(async move {
            session.activate_ccnc(&modes).await.unwrap();
            session.activated.store(true, Ordering::Release);
            session.reconcile_after_record(&modes).await
        });
        let record = read(&mut f.car).await;
        reply(&mut f.car, &record, 200, &[]).await;
        f.modes_reply_with_audio(2, 2).await;
        let claim = read(&mut f.car).await;
        assert!(claim.first_line.starts_with("POST /command "));
        let malformed = bplist::encode(&Value::dict(vec![("status", Value::str("rejected"))]));
        reply(&mut f.car, &claim, 200, &malformed).await;
        tokio::select! {
            result = task => assert!(result.unwrap().unwrap_err().contains("invalid business status")),
            request = read(&mut f.car) => panic!("unexpected stream after invalid ACK: {}", request.first_line),
        }
    }

    #[tokio::test]
    async fn ccnc_reports_car_then_screen_only_before_single_setup() {
        verify_ccnc_setup(ccnc_fixture().await).await;
    }

    #[tokio::test]
    async fn ccnc_manual_500_claims_only_screen_after_initial_ack() {
        verify_ccnc_setup(ccnc_startup_fixture(500, true).await).await;
    }

    #[tokio::test]
    async fn ccnc_500_auto_or_borrow_during_initial_ack_keeps_receiver_ownership() {
        for manual in [false, true] {
            let mut f = ccnc_startup_fixture(500, manual).await;
            let (session, modes) = (f.session.clone(), f.modes.clone());
            let task = tokio::spawn(async move { session.activate_ccnc(&modes).await.unwrap() });
            let record = read(&mut f.car).await;
            reply(&mut f.car, &record, 200, &[]).await;
            let initial = read(&mut f.car).await;
            if manual { borrow(&mut f.modes.lock(), 100); }
            reply(&mut f.car, &initial, 200, &[]).await;
            task.await.unwrap();
            assert!(!f.session.owned.load(Ordering::Acquire));
            assert!(!f.modes.lock().screen_owned());
            assert!(!f.modes.lock().audio_owned());
        }
    }

    #[tokio::test]
    async fn ccnc_queued_manual_take_preserves_car_owner_during_parking() {
        let mut f = ccnc_startup_fixture(500, true).await;
        let (session, modes) = (f.session.clone(), f.modes.clone());
        let task = tokio::spawn(async move {
            session.activate_ccnc(&modes).await.unwrap();
            session.activated.store(true, Ordering::Release);
            session.reconcile_after_record(&modes).await.unwrap();
        });
        let record = read(&mut f.car).await;
        reply(&mut f.car, &record, 200, &[]).await;
        let initial = read(&mut f.car).await;
        let held = f.session.control.hold_writer_for_test().await;
        reply(&mut f.car, &initial, 200, &[]).await;
        tokio::time::timeout(Duration::from_secs(1), async {
            while f.session.resource_state.try_lock().is_ok() || !f.session.activated.load(Ordering::Acquire) { tokio::task::yield_now().await; }
        }).await.unwrap();
        f.update(|m| borrow(m, 1000));
        drop(held);
        f.modes_reply_with_audio(2, 2).await;
        f.modes_reply_with_audio(2, 2).await;
        task.await.unwrap();
        f.update(end_parking);
        assert!(!f.modes.lock().screen_owned());
        assert!(!f.modes.lock().audio_owned());
    }

    #[tokio::test]
    async fn ccnc_late_manual_ack_respects_take_and_parking_then_sets_up_once() {
        for parking in [false, true] {
            let mut f = ccnc_startup_fixture(500, true).await;
            let (session, modes) = (f.session.clone(), f.modes.clone());
            let task = tokio::spawn(async move {
                session.activate_ccnc(&modes).await.unwrap();
                session.activated.store(true, Ordering::Release);
                session.reconcile_after_record(&modes).await.unwrap();
            });
            let record = read(&mut f.car).await;
            reply(&mut f.car, &record, 200, &[]).await;
            f.modes_reply_with_audio(2, 2).await;
            let claim = read(&mut f.car).await;
            assert!(f.modes.lock().screen_owned());
            if parking { f.update(|m| borrow(m, 1000)); } else { f.update(shared_receiver_take); }
            reply(&mut f.car, &claim, 200, &[]).await;
            f.modes_reply_with_audio(2, 2).await;
            task.await.unwrap();
            assert!(!f.session.owned.load(Ordering::Acquire));
            if parking { f.update(end_parking); } else { f.update(|m| m2pro_release(m, &[1])); }
            let first = f.reconcile();
            f.modes_reply_with_audio(1, 2).await;
            let setup = read(&mut f.car).await;
            f.update(|m| m.receiver_request_ui_at(std::time::Instant::now()));
            let duplicate = f.reconcile();
            let (_video, id) = f.setup_reply(&setup).await;
            first.await.unwrap().unwrap();
            f.modes_reply_with_audio(1, 2).await;
            duplicate.await.unwrap().unwrap();
            assert_eq!(f.session.resource_state.lock().await.installed.unwrap().connection_id, id);
            assert!(!f.modes.lock().audio_owned());
        }
    }

    async fn verify_ccnc_setup(mut f: Fixture) {
        let (session, modes) = (f.session.clone(), f.modes.clone());
        let task = tokio::spawn(async move {
            session.activate_ccnc(&modes).await.unwrap();
            session.activated.store(true, Ordering::Release);
            session.reconcile_after_record(&modes).await.unwrap();
        });
        let record = read(&mut f.car).await;
        assert!(record.first_line.starts_with("RECORD "));
        reply(&mut f.car, &record, 200, &[]).await;
        f.modes_reply_with_audio(2, 2).await;
        f.modes_reply_with_audio(1, 2).await;
        let setup = read(&mut f.car).await;
        let (_video, _) = f.setup_reply(&setup).await;
        task.await.unwrap();
        assert!(f.session.owned.load(Ordering::Acquire));
        assert!(!f.modes.lock().audio_owned());
    }

    async fn ccnc_with_live_screen() -> (Fixture, TcpStream, u64) {
        let mut f = ccnc_fixture().await;
        f.session.params.pipeline.lock().control_trace_id = Some(f.session.control.trace_id());
        let (session, modes) = (f.session.clone(), f.modes.clone());
        let task = tokio::spawn(async move {
            session.activate_ccnc(&modes).await.unwrap();
            session.activated.store(true, Ordering::Release);
            session.reconcile_after_record(&modes).await.unwrap();
        });
        let record = read(&mut f.car).await;
        reply(&mut f.car, &record, 200, &[]).await;
        f.modes_reply_with_audio(2, 2).await;
        f.modes_reply_with_audio(1, 2).await;
        let setup = read(&mut f.car).await;
        let (video, conn_id) = f.setup_reply(&setup).await;
        task.await.unwrap();
        (f, video, conn_id)
    }

    #[tokio::test]
    async fn ccnc_camera_return_gates_old_pictures_and_rebuilds_only_video_once() {
        let (mut f, mut old, old_id) = ccnc_with_live_screen().await;
        let feedback = crate::airplay::screen_feedback_for_test(f.session.clone(), f.modes.clone());
        let control_id = f.session.control.trace_id();
        f.video_frame(&mut old, old_id).await;
        f.update(|m| borrow(m, 1000));
        crate::screen::retained_screen_changed(&f.session.params.pipeline, control_id, false,
            f.modes.lock().screen_grant_generation());
        feedback();
        f.modes_reply_with_audio(2, 2).await;
        assert_eq!(f.session.resource_state.lock().await.installed.unwrap().connection_id, old_id);
        f.update(end_parking);
        let (grant, deadline) = f.session.ccnc_resume_deadline(&f.modes).unwrap();
        assert!(!f.session.owned.load(Ordering::Acquire));
        feedback();
        f.modes_reply_with_audio(1, 2).await;
        // A duplicate release must neither extend the deadline nor hold up feedback.
        f.update(end_parking);
        assert_eq!(f.session.ccnc_resume_deadline(&f.modes), Some((grant, deadline)));
        feedback();
        f.modes_reply_with_audio(1, 2).await;
        f.source.send(SourceEvent::h264(2500, vec![0,0,0,1,0x65,0x22])).unwrap();
        let teardown = read(&mut f.car).await;
        assert!(tokio::time::Instant::now() >= deadline);
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        let body = bplist::parse(&teardown.body).unwrap();
        let streams = body.get("streams").unwrap().as_array().unwrap();
        assert_eq!(streams.len(), 1);
        assert_eq!(streams[0].get("type").and_then(Value::as_int), Some(110));
        assert_eq!(streams[0].get("streamConnectionID").and_then(Value::as_int), Some(old_id as i64));
        // The old socket can still carry its normal empty opcode 2 keep-alives.
        let mut wire = Vec::new();
        tokio::time::timeout(Duration::from_secs(1), old.read_to_end(&mut wire)).await.unwrap().unwrap();
        let mut keepalive = [0u8; 128];
        keepalive[4] = 2;
        assert_eq!(wire, keepalive.repeat(wire.len() / 128));
        // Hold the video reply. A duplicate return gets modes feedback on the
        // same channel without waiting for it or initiating another rebuild.
        f.update(end_parking);
        feedback();
        f.modes_reply_with_audio(1, 2).await;
        reply(&mut f.car, &teardown, 200, &[]).await;
        let setup = read(&mut f.car).await;
        assert!(!f.session.owned.load(Ordering::Acquire));
        let (mut new, new_id) = f.setup_reply(&setup).await;
        assert_ne!(old_id, new_id);
        // The resource lock is released only after the video pump accepted installation.
        assert_eq!(f.session.resource_state.lock().await.installed.unwrap().connection_id, new_id);
        assert!(f.session.owned.load(Ordering::Acquire));
        f.video_frame(&mut new, new_id).await;
        f.update(end_parking);
        feedback();
        f.modes_reply_with_audio(1, 2).await;
        assert_eq!(f.session.control.trace_id(), control_id);
        assert!(f.session.params.pipeline.lock().audio_ready);
        assert_eq!(f.session.params.pipeline.lock().screen_rebuilds, 1);
        assert!(f.session.ccnc_resume_deadline(&f.modes).is_none());
        assert!(f.session.resume_ccnc_return(&f.modes, grant).await.unwrap().is_none());
        // A failed ACK for duplicate feedback cannot turn a live new TCP into a failed one.
        f.session.note_reconcile_failure();
        assert_ne!(f.session.params.pipeline.lock().video_stream, "FAILED");
        let duplicate = f.reconcile();
        f.modes_reply_with_audio(1, 2).await;
        duplicate.await.unwrap().unwrap();
        assert_eq!(f.session.resource_state.lock().await.installed.unwrap().connection_id, new_id);
    }

    #[tokio::test]
    async fn ccnc_low_speed_wait_leaves_feedback_and_control_available() {
        use crate::wifi_iap2::{tests::{OUTPUT_TEST_LOCK, set_handoff_session}, update_ccnc_wheel};
        const LINK: u64 = 559;
        let (mut f, _video, old_id) = ccnc_with_live_screen().await;
        let _exclusive = OUTPUT_TEST_LOCK.lock();
        struct ClearLink;
        impl Drop for ClearLink {
            fn drop(&mut self) { set_handoff_session(0); }
        }
        let _clear = ClearLink;
        set_handoff_session(LINK);
        Arc::get_mut(&mut f.session).unwrap().wifi_iap_id = LINK;
        f.session.params.pipeline.lock().wifi_id = LINK;
        let feedback = crate::airplay::screen_feedback_for_test(f.session.clone(), f.modes.clone());
        f.update(|m| borrow(m, 1000));
        f.update(end_parking);
        let (grant, deadline) = f.session.ccnc_resume_deadline(&f.modes).unwrap();
        // The host monotonic time base starts at the first timing call.
        let now = || (crate::timing::monotonic_nanos() / 1_000_000).max(1) as i64;
        update_ccnc_wheel(LINK, 0, b'D'.into(), 1.0, now());
        feedback();
        f.modes_reply_with_audio(1, 2).await;
        tokio::time::sleep_until(deadline + Duration::from_millis(10)).await;
        assert!(f.session.resume_ccnc_return(&f.modes, grant).await.unwrap().is_some());
        feedback();
        f.modes_reply_with_audio(1, 2).await;
        assert_eq!(f.session.resource_state.lock().await.installed.unwrap().connection_id, old_id);
        assert!(!f.session.owned.load(Ordering::Acquire));
        update_ccnc_wheel(LINK, 0, b'P'.into(), 0.0, now());
        f.teardown_reply().await;
        let setup = read(&mut f.car).await;
        let (_new, new_id) = f.setup_reply(&setup).await;
        assert_ne!(old_id, new_id);
        assert_eq!(f.session.resource_state.lock().await.installed.unwrap().connection_id, new_id);
    }

    #[tokio::test]
    async fn ccnc_queued_setup_rechecks_borrow_and_gear_before_first_byte() {
        use crate::wifi_iap2::{tests::{OUTPUT_TEST_LOCK, set_handoff_session}, update_ccnc_wheel};
        const LINK: u64 = 1559;
        let mut f = ccnc_fixture().await;
        let _exclusive = OUTPUT_TEST_LOCK.lock();
        struct ClearLink;
        impl Drop for ClearLink {
            fn drop(&mut self) { set_handoff_session(0); }
        }
        let _clear = ClearLink;
        set_handoff_session(LINK);
        Arc::get_mut(&mut f.session).unwrap().wifi_iap_id = LINK;
        f.session.activated.store(true, Ordering::Release);
        // Model a completed old TEARDOWN: no negotiated transport, replacement pending.
        f.update(|m| {
            assert!(m.claim_ccnc_screen().is_some());
            m.ccnc_video_installed();
            borrow(m, 1000);
            end_parking(m);
        });
        let _ = crate::timing::monotonic_nanos();
        let (grant, deadline) = f.session.ccnc_resume_deadline(&f.modes).unwrap();
        tokio::time::sleep_until(deadline).await;
        for reborrow in [false, true] {
            let writer = f.session.control.hold_writer_for_test().await;
            let before = f.session.control.last_cseq_for_test();
            let pending = f.session.resume_ccnc_return(&f.modes, grant);
            tokio::pin!(pending);
            tokio::select! {
                biased;
                _ = &mut pending => panic!("expected queued SETUP"),
                _ = tokio::task::yield_now() => {}
            }
            assert_eq!(f.session.control.last_cseq_for_test(), before + 1);
            if reborrow {
                f.update(|m| borrow(m, 1000));
            } else {
                let now = (crate::timing::monotonic_nanos() / 1_000_000) as i64;
                update_ccnc_wheel(LINK, 0, b'N'.into(), 0.3, now);
            }
            drop(writer);
            assert_eq!(pending.await.unwrap().is_some(), !reborrow);
            assert_eq!(f.session.control.last_cseq_for_test(), before + 1, "no cleanup of unsent SETUP");
            assert!(!f.session.resource_state.lock().await.negotiated);
            assert!(!f.session.owned.load(Ordering::Acquire));
            update_ccnc_wheel(LINK, 0, 0, 0.0, 0);
        }
        assert!(matches!(f.car.try_read(&mut [0; 1]), Err(e) if e.kind() == std::io::ErrorKind::WouldBlock));
    }

    #[tokio::test]
    async fn ccnc_borrow_parsed_at_350ms_blocks_retirement_before_business_reply() {
        let (f, _video, old_id) = ccnc_with_live_screen().await;
        tokio::time::pause();
        f.update(|m| borrow(m, 1000));
        f.update(end_parking);
        let (grant, deadline) = f.session.ccnc_resume_deadline(&f.modes).unwrap();
        tokio::time::advance(Duration::from_millis(350)).await;
        assert_eq!(tokio::time::Instant::now(), deadline);
        let command = Value::dict(vec![("type", Value::str("changeModes")), ("params", borrow_params(1000))]);
        let pending = f.session.control.queue_ccnc_claim_for_test(&command);
        let before = f.session.control.last_cseq_for_test();
        assert!(f.session.resume_ccnc_return(&f.modes, grant).await.unwrap().is_some());
        assert_eq!(f.session.control.last_cseq_for_test(), before);
        assert_eq!(f.session.resource_state.lock().await.installed.unwrap().connection_id, old_id);
        f.update(|m| borrow(m, 1000));
        drop(pending);
        assert!(f.session.resume_ccnc_return(&f.modes, grant).await.unwrap().is_none());
        f.update(end_parking);
        let (next, due) = f.session.ccnc_resume_deadline(&f.modes).unwrap();
        assert_ne!(next, grant);
        assert_eq!(due, deadline + CCNC_RETURN_DEBOUNCE);
        assert!(!f.session.owned.load(Ordering::Acquire));
    }

    #[tokio::test]
    async fn ccnc_reborrow_cancels_old_timer_and_late_teardown_cannot_open_a_new_grant() {
        let (mut f, _video, _) = ccnc_with_live_screen().await;
        tokio::time::pause();
        f.update(|m| borrow(m, 1000));
        f.update(end_parking);
        let (first, deadline) = f.session.ccnc_resume_deadline(&f.modes).unwrap();
        tokio::time::advance(Duration::from_millis(349)).await;
        assert_eq!(f.session.resume_ccnc_return(&f.modes, first).await.unwrap(), Some(deadline));
        f.update(|m| borrow(m, 1000));
        tokio::time::advance(Duration::from_millis(1)).await;
        assert!(f.session.resume_ccnc_return(&f.modes, first).await.unwrap().is_none());
        f.update(end_parking);
        let (second, _) = f.session.ccnc_resume_deadline(&f.modes).unwrap();
        assert_ne!(first, second);
        tokio::time::advance(Duration::from_millis(350)).await;
        tokio::time::resume();
        let (session, modes) = (f.session.clone(), f.modes.clone());
        let retiring = tokio::spawn(async move { session.resume_ccnc_return(&modes, second).await });
        let teardown = read(&mut f.car).await;
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        f.update(|m| borrow(m, 1000));
        f.update(end_parking);
        reply(&mut f.car, &teardown, 200, &[]).await;
        assert!(retiring.await.unwrap().unwrap().is_none());
        assert!(!f.session.owned.load(Ordering::Acquire));
        assert!(!f.session.resource_state.lock().await.negotiated);
        let (third, deadline) = f.session.ccnc_resume_deadline(&f.modes).unwrap();
        assert_ne!(third, second);
        f.update(end_parking);
        assert_eq!(f.session.ccnc_resume_deadline(&f.modes), Some((third, deadline)));
        tokio::time::sleep_until(deadline).await;
        let (session, modes) = (f.session.clone(), f.modes.clone());
        let replacement = tokio::spawn(async move { session.resume_ccnc_return(&modes, third).await });
        let setup = read(&mut f.car).await;
        assert!(setup.first_line.starts_with("SETUP "));
        // Replayed old ACK while the replacement SETUP is pending must not complete its CSeq.
        reply(&mut f.car, &teardown, 200, &[]).await;
        let (_new, new_id) = f.setup_reply(&setup).await;
        assert!(replacement.await.unwrap().unwrap().is_none());
        assert!(f.session.resume_ccnc_return(&f.modes, third).await.unwrap().is_none());
        assert_eq!(f.session.resource_state.lock().await.installed.unwrap().connection_id, new_id);
        assert_eq!(f.session.params.pipeline.lock().screen_rebuilds, 1);
    }

    #[tokio::test]
    async fn ccnc_ordinary_borrow_and_return_reuses_same_type110_tcp_and_nonce() {
        let (mut f, mut video, conn_id) = ccnc_with_live_screen().await;

        let idr = vec![0,0,0,1,0x67,0x42,0,0x1f, 0,0,0,1,0x68,0x01, 0,0,0,1,0x65,0x11];
        f.source.send(SourceEvent::h264(1000, idr.clone())).unwrap();
        tokio::time::timeout(Duration::from_secs(1), async {
            let mut saw_frame = false;
            while !saw_frame {
                let mut header = [0u8; 128];
                video.read_exact(&mut header).await.unwrap();
                let len = u32::from_le_bytes(header[..4].try_into().unwrap()) as usize;
                let mut body = vec![0u8; len];
                video.read_exact(&mut body).await.unwrap();
                if header[4] == 0 {
                    let key = crate::airplay::stream_key(&[9; 32], conn_id);
                    assert_eq!(crate::crypto::chacha_open(&key, &crate::crypto::nonce64(0), &body, &header).unwrap(),
                        [0,0,0,2,0x65,0x11]);
                    saw_frame = true;
                }
            }
        }).await.unwrap();

        // An interruptible borrow alone is not a protected camera hold.
        let control_id = f.session.control.trace_id();
        f.update(|m| borrow(m, 100));
        let borrowed_grant = f.modes.lock().screen_grant_generation();
        crate::screen::retained_screen_changed(&f.session.params.pipeline, control_id, false, borrowed_grant);
        let pause = f.reconcile();
        f.modes_reply_with_audio(2, 2).await;
        pause.await.unwrap().unwrap();
        assert_eq!(f.session.params.pipeline.lock().video_stream, "WAIT_OWNERSHIP");
        assert_eq!(f.session.resource_state.lock().await.installed.unwrap().connection_id, conn_id);
        assert!(!f.session.owned.load(Ordering::Acquire));

        // Frames queued during the borrow are skipped while the live socket remains usable.
        f.source.send(SourceEvent::h264(2000, vec![0,0,0,1,0x41,0x22])).unwrap();
        tokio::time::sleep(Duration::from_millis(40)).await;
        assert!(tokio::time::timeout(Duration::from_millis(60), read(&mut f.car)).await.is_err(),
            "ccNC ordinary borrow must not TEARDOWN or SETUP");

        // Reuse the socket and continue nonce=1 after VideoConfig replay.
        f.update(end_parking);
        let returned_grant = f.modes.lock().screen_grant_generation();
        crate::screen::retained_screen_changed(&f.session.params.pipeline, control_id, true, returned_grant);
        let resume = f.reconcile();
        f.modes_reply_with_audio(1, 2).await;
        resume.await.unwrap().unwrap();
        assert_eq!(f.session.params.pipeline.lock().video_stream, "READY");
        let installed = f.session.resource_state.lock().await.installed.unwrap();
        assert_eq!(installed.connection_id, conn_id);
        assert_eq!(installed.revision, returned_grant);
        assert!(tokio::time::timeout(Duration::from_millis(60), read(&mut f.car)).await.is_err(),
            "ccNC ordinary return must not send a second SETUP");

        // Stale P-frame is dropped until a fresh live IDR arrives, preceded by replayed VideoConfig.
        f.source.send(SourceEvent::h264(3000, vec![0,0,0,1,0x41,0x33])).unwrap();
        tokio::time::sleep(Duration::from_millis(20)).await;
        f.source.send(SourceEvent::h264(4000, vec![0,0,0,1,0x65,0x44])).unwrap();
        tokio::time::timeout(Duration::from_secs(1), async {
            let mut saw_config = false;
            loop {
                let mut header = [0u8; 128];
                video.read_exact(&mut header).await.unwrap();
                let len = u32::from_le_bytes(header[..4].try_into().unwrap()) as usize;
                let mut body = vec![0u8; len];
                video.read_exact(&mut body).await.unwrap();
                match header[4] {
                    1 => saw_config = true,
                    0 => {
                        assert!(saw_config, "returned ccNC stream must replay VideoConfig before live IDR");
                        let key = crate::airplay::stream_key(&[9; 32], conn_id);
                        assert_eq!(crate::crypto::chacha_open(&key, &crate::crypto::nonce64(1), &body, &header).unwrap(),
                            [0,0,0,2,0x65,0x44]);
                        break;
                    }
                    2 => {} // keepAlive on the same live socket
                    other => panic!("unexpected opcode {other}"),
                }
            }
        }).await.unwrap();
    }

    #[tokio::test]
    async fn ccnc_receiver_modes_changed_skips_echo_and_rebuilds_only_on_tcp_failure() {
        let mut f = ccnc_fixture().await;
        let (session, modes) = (f.session.clone(), f.modes.clone());
        let task = tokio::spawn(async move {
            session.activate_ccnc(&modes).await.unwrap();
            session.activated.store(true, Ordering::Release);
            session.reconcile_after_record(&modes).await.unwrap();
        });
        let record = read(&mut f.car).await;
        reply(&mut f.car, &record, 200, &[]).await;
        f.modes_reply_with_audio(2, 2).await;
        f.modes_reply_with_audio(1, 2).await;
        let setup = read(&mut f.car).await;
        let (_video, first_id) = f.setup_reply(&setup).await;
        task.await.unwrap();

        // Receiver-pushed modesChanged takes screen -> suppress_feedback skips redundant echo and retains type 110.
        let take_snapshot = Value::dict(vec![
            ("type", Value::str("modesChanged")),
            ("params", Value::dict(vec![("resources", Value::array(vec![Value::dict(vec![
                ("resourceID", Value::int(1)), ("entity", Value::int(2)), ("permanentEntity", Value::int(1)),
            ])]))])),
        ]);
        f.update(|m| { assert!(m.response(&take_snapshot, &Default::default()).is_some()); });
        f.session.reconcile_resource_with_options(&f.modes, None, None, true).await.unwrap();
        assert_eq!(f.session.params.pipeline.lock().video_stream, "WAIT_OWNERSHIP");
        assert_eq!(f.session.resource_state.lock().await.installed.unwrap().connection_id, first_id);
        assert!(tokio::time::timeout(Duration::from_millis(60), read(&mut f.car)).await.is_err(),
            "receiver modesChanged must not echo modesChanged or TEARDOWN");

        // The receiver returns the first hold but starts parking while the
        // return declaration is in flight. Neither requestUI nor its late ACK
        // may resume the existing sender over the new hold.
        f.update(end_parking);
        let resume = f.reconcile();
        let pending = read(&mut f.car).await;
        assert!(pending.first_line.starts_with("POST /command "));
        assert!(f.session.owned.load(Ordering::Acquire));
        f.update(|m| {
            m.response(&take_snapshot, &Default::default()).unwrap();
            m.receiver_request_ui_at(std::time::Instant::now());
        });
        reply(&mut f.car, &pending, 200, &[]).await;
        f.modes_reply_with_audio(2, 2).await;
        resume.await.unwrap().unwrap();
        assert!(!f.session.owned.load(Ordering::Acquire));
        assert_eq!(f.session.params.pipeline.lock().video_stream, "WAIT_OWNERSHIP");
        assert_eq!(f.session.resource_state.lock().await.installed.unwrap().connection_id, first_id);

        // Simulate TCP failure during reverse; receiver modesChanged return must now rebuild cleanly.
        f.session.params.pipeline.lock().video_stream = "FAILED".into();
        let return_snapshot = Value::dict(vec![
            ("type", Value::str("modesChanged")),
            ("params", Value::dict(vec![("resources", Value::array(vec![Value::dict(vec![
                ("resourceID", Value::int(1)), ("entity", Value::int(1)), ("permanentEntity", Value::int(1)),
            ])]))])),
        ]);
        f.update(|m| { assert!(m.response(&return_snapshot, &Default::default()).is_some()); });
        let session = f.session.clone();
        let modes = f.modes.clone();
        let rebuild = tokio::spawn(async move {
            session.reconcile_resource_with_options(&modes, None, None, true).await
        });
        let teardown = read(&mut f.car).await;
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        reply(&mut f.car, &teardown, 200, &[]).await;
        let setup2 = read(&mut f.car).await;
        assert!(setup2.first_line.starts_with("SETUP "));
        let (_video2, second_id) = f.setup_reply(&setup2).await;
        rebuild.await.unwrap().unwrap();
        assert_ne!(second_id, first_id);
        assert_eq!(f.session.resource_state.lock().await.installed.unwrap().connection_id, second_id);
    }

    #[tokio::test]
    async fn mgu_screen_and_idr_arrive_before_delayed_handoff_reply() {
        let start = std::time::Instant::now();
        let (mut f, handoff, _video, _id, task, setup_ms, idr_ms) = streaming_mgu(start).await;
        tokio::time::sleep(Duration::from_millis(500)).await;
        assert!(!task.is_finished());
        reply(&mut f.car, &handoff, 200, &[]).await;
        task.await.unwrap();
        println!("MGU loopback type110={setup_ms}ms decrypted_IDR={idr_ms}ms handoff_reply={}ms",start.elapsed().as_millis());
    }

    async fn verify_followup_frame(f: &Fixture, video: &mut TcpStream, id: u64, marker: u8) {
        f.source.send(SourceEvent::h264(35_333, vec![0,0,0,1,0x41,marker])).unwrap();
        tokio::time::timeout(Duration::from_secs(1), async {
            loop {
                let mut header = [0;128];
                video.read_exact(&mut header).await.unwrap();
                let mut body = vec![0;u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
                video.read_exact(&mut body).await.unwrap();
                if header[4] == 0 {
                    let key = crate::airplay::stream_key(&[9;32], id);
                    assert_eq!(crate::crypto::chacha_open(&key, &crate::crypto::nonce64(1), &body, &header).unwrap(),
                        [0,0,0,2,0x41,marker]);
                    break;
                }
            }
        }).await.unwrap();
    }

    async fn verify_feedback(f: &mut Fixture) {
        let control = f.session.control.clone();
        let task = tokio::spawn(async move {
            control.request("POST", "/feedback", &[], "application/octet-stream", &[], Duration::from_secs(1)).await
        });
        let msg = read(&mut f.car).await;
        assert!(msg.first_line.starts_with("POST /feedback "));
        reply(&mut f.car, &msg, 200, &[]).await;
        assert_eq!(task.await.unwrap().unwrap().status(), 200);
    }

    async fn streaming_for_recovery() -> (Fixture, TcpStream, u64, tokio::task::JoinHandle<()>) {
        let mut f = Fixture::new(Modes::initial()).await;
        let session = f.session.clone();
        let modes = f.modes.clone();
        let worker = tokio::spawn(async move { session.monitor_transport_failures(&modes).await });
        let initial = f.reconcile();
        f.modes_reply(1).await;
        let setup = read(&mut f.car).await;
        let (mut peer, id) = f.setup_reply(&setup).await;
        initial.await.unwrap().unwrap();
        f.video_frame(&mut peer, id).await;
        (f, peer, id, worker)
    }

    fn reset_video_socket(peer: TcpStream) {
        socket2::SockRef::from(&peer).set_linger(Some(Duration::ZERO)).unwrap();
        drop(peer);
    }

    #[tokio::test]
    async fn main_tcp_failure_recovers_once_per_grant_without_ui_or_audio_setup() {
        let (mut f, peer, first, worker) = streaming_for_recovery().await;
        reset_video_socket(peer);
        f.source.send(SourceEvent::h264(3000, vec![0,0,0,1,0x41,3])).unwrap();
        f.teardown_reply().await;
        let setup = read(&mut f.car).await;
        let (mut replacement, second) = f.setup_reply(&setup).await;
        assert_ne!(first, second);
        // The pump must have acknowledged installation before source delivery.
        tokio::time::timeout(Duration::from_secs(2), async {
            while f.session.params.pipeline.lock().screen_rebuilds != 1 { tokio::task::yield_now().await; }
        }).await.unwrap();
        f.video_frame(&mut replacement, second).await;
        reset_video_socket(replacement); // An idle sender will detect this on its keepAlive.
        tokio::time::timeout(Duration::from_secs(3), async {
            while f.session.params.pipeline.lock().video_stream != "FAILED" { tokio::task::yield_now().await; }
        }).await.unwrap();
        assert!(tokio::time::timeout(Duration::from_millis(150), read(&mut f.car)).await.is_err());
        assert!(f.session.params.pipeline.lock().audio_ready);
        verify_feedback(&mut f).await;
        worker.abort();
    }

    #[tokio::test]
    async fn stale_main_tcp_recovery_does_not_use_returned_grant_after_teardown() {
        let (mut f, peer, _, worker) = streaming_for_recovery().await;
        reset_video_socket(peer); // No source frames. Only the keepAlive can start recovery.
        let teardown = read(&mut f.car).await;
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        f.update(|m| { borrow(m,100); m.request_ui(); });
        reply(&mut f.car,&teardown,200,&[]).await;
        assert!(tokio::time::timeout(Duration::from_millis(150), read(&mut f.car)).await.is_err());
        assert!(f.session.params.pipeline.lock().audio_ready);
        verify_feedback(&mut f).await;
        worker.abort();
    }

    #[tokio::test]
    async fn rejected_main_tcp_recovery_leaves_feedback_and_explicit_retry_available() {
        let (mut f, peer, _, worker) = streaming_for_recovery().await;
        reset_video_socket(peer);
        f.teardown_reply().await;
        let setup = read(&mut f.car).await;
        assert!(setup.first_line.starts_with("SETUP "));
        reply(&mut f.car,&setup,400,&[]).await;
        f.teardown_reply().await;
        verify_feedback(&mut f).await;
        let retry = f.reconcile();
        f.modes_reply(1).await;
        let setup = read(&mut f.car).await;
        let (mut peer, id) = f.setup_reply(&setup).await;
        retry.await.unwrap().unwrap();
        f.video_frame(&mut peer,id).await;
        assert!(f.session.params.pipeline.lock().audio_ready);
        worker.abort();
    }

    #[tokio::test]
    async fn receiver_session_teardown_during_main_tcp_recovery_prevents_new_setup() {
        let (mut f, peer, _, worker) = streaming_for_recovery().await;
        f.session.control.set_session_uri(crate::rtsp_uri::SessionUri::new("127.0.0.1", 7).unwrap()).unwrap();
        reset_video_socket(peer);
        let teardown = read(&mut f.car).await;
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        f.car.write_all(b"TEARDOWN / RTSP/1.0\r\nCSeq: 77\r\nContent-Length: 0\r\n\r\n").await.unwrap();
        reply(&mut f.car, &teardown, 200, &[]).await;
        let ack = tokio::time::timeout(Duration::from_secs(1), read(&mut f.car)).await.unwrap();
        assert_eq!((ack.status(), ack.cseq()), (200, Some(77)));
        assert!(tokio::time::timeout(Duration::from_millis(150), read(&mut f.car)).await.is_err());
        worker.abort();
    }

    #[tokio::test]
    async fn main_tcp_recovery_rechecks_grant_and_engine_stop_before_dial() {
        for stopped in [false, true] {
            let (mut f, peer, _, worker) = streaming_for_recovery().await;
            reset_video_socket(peer);
            f.teardown_reply().await;
            let setup = read(&mut f.car).await;
            assert!(setup.first_line.starts_with("SETUP "));
            if stopped { f.session.shutdown.request(true); }
            else { f.update(|m| { borrow(m,100); m.request_ui(); }); }
            let stream = Value::dict(vec![("type", Value::int(110)),
                ("dataPort", Value::int(f.video.local_addr().unwrap().port() as i64))]);
            reply(&mut f.car, &setup, 200, &bplist::encode(&Value::dict(vec![
                ("streams", Value::array(vec![stream]))
            ]))).await;
            // A still-live session cleans the negotiated partial stream. During engine
            // shutdown the ordinary final TEARDOWN owns it.
            if !stopped { f.teardown_reply().await; }
            assert!(tokio::time::timeout(Duration::from_millis(150),f.video.accept()).await.is_err());
            assert_eq!(f.session.params.pipeline.lock().screen_rebuilds,0);
            worker.abort();
        }
    }

    #[tokio::test]
    async fn mgu_handoff_timeout_and_late_rejection_preserve_video_and_isolate_reconnect() {
        let start = std::time::Instant::now();
        let (mut old, old_msg, mut old_video, old_id, old_task, _, idr) = streaming_mgu(start).await;
        tokio::time::timeout(Duration::from_secs(4), old_task).await.unwrap().unwrap();
        assert!(start.elapsed() >= Duration::from_secs(3));
        verify_followup_frame(&old, &mut old_video, old_id, 0x11).await;
        verify_feedback(&mut old).await;
        println!("old CSeq={:?} IDR={idr}ms subsequent P frame and feedback OK at {}ms", old_msg.cseq(), start.elapsed().as_millis());
        let next = std::time::Instant::now();
        let (mut new, new_msg, mut new_video, new_id, new_task, _, idr) = streaming_mgu(next).await;
        assert_eq!(old_msg.cseq(), new_msg.cseq());
        // Keep the retiring control socket readable to exercise an actual late arrival.
        reply(&mut old.car, &old_msg, 503, &[]).await;
        verify_feedback(&mut old).await;
        old.session.control.close();
        drop(old_video);
        drop(old);
        tokio::time::sleep(Duration::from_secs(1)).await;
        assert!(!new_task.is_finished(), "old reply completed the new transaction");
        let reject = next.elapsed().as_millis();
        reply(&mut new.car, &new_msg, 500, &[]).await;
        tokio::time::timeout(Duration::from_millis(500), new_task).await.unwrap().unwrap();
        verify_followup_frame(&new, &mut new_video, new_id, 0x22).await;
        verify_feedback(&mut new).await;
        println!("new CSeq={:?} IDR={idr}ms delayed 500={reject}ms subsequent P frame and feedback OK at {}ms",
            new_msg.cseq(), next.elapsed().as_millis());
    }

    #[tokio::test]
    async fn id9_u12_record_and_grant_precede_type110() {
        let mut f = Fixture::new(startup_screen_modes(500)).await;
        let s = Arc::get_mut(&mut f.session).unwrap();
        s.params.head_unit_profile = "bmw_id9".into();
        s.params.receiver_model = Some("IDC23-U12-BMW-26-11".into());
        s.params.id9_screen_bootstrap = true;
        s.params.skip_bluetooth_handoff = true;
        assert!(!s.params.id9_screen_first());
        s.activated.store(false, Ordering::Release);
        let (session, modes) = (f.session.clone(), f.modes.clone());
        let task = tokio::spawn(async move {
            let revision = modes.lock().screen_generation();
            let declaration = modes.lock().declaration();
            session.activate_shared(&modes, &declaration).await.unwrap();
            session.claim_box_startup_screen(&modes, revision).await.unwrap();
            session.activated.store(true, Ordering::Release);
            session.reconcile_after_record(&modes).await.unwrap();
        });
        let record = read(&mut f.car).await;
        assert!(record.first_line.starts_with("RECORD "));
        reply(&mut f.car, &record, 200, &[]).await;
        f.modes_reply(2).await;
        f.modes_reply(1).await;
        f.modes_reply(1).await;
        let setup = read(&mut f.car).await;
        let (_video, _) = f.setup_reply(&setup).await;
        task.await.unwrap();
    }

    #[tokio::test]
    async fn box_startup_claim_unblocks_500_only_after_its_ack_and_preserves_newer_owner() {
        for receiver_changes in [false,true] {
            let mut f=Fixture::new(startup_screen_modes(500)).await;
            f.session.activated.store(false,Ordering::Release);
            let revision=f.modes.lock().screen_generation();
            let session=f.session.clone(); let modes=f.modes.clone();
            let task=tokio::spawn(async move {session.claim_box_startup_screen(&modes,revision).await});
            let request=tokio::time::timeout(Duration::from_millis(500),read(&mut f.car)).await
                .expect("BMW startup must publish a constrained screen claim instead of waiting indefinitely");
            assert!(request.first_line.starts_with("POST /command "));
            let body=bplist::parse(&request.body).unwrap();
            assert_eq!(body.get("type").and_then(Value::as_str),Some("modesChanged"));
            let resources=body.get("params").unwrap().get("resources").unwrap().as_array().unwrap();
            assert_eq!(resources[0].get("entity").and_then(Value::as_int),Some(1));
            assert_eq!(resources[1].get("entity").and_then(Value::as_int),Some(1));
            assert!(!f.session.activated.load(Ordering::Acquire));
            assert!(!f.session.owned.load(Ordering::Acquire),"no screen gate before claim ACK");
            assert!(tokio::time::timeout(Duration::from_millis(30),f.video.accept()).await.is_err());
            if receiver_changes {f.update(|m|borrow(m,1000));}
            reply(&mut f.car,&request,200,&bplist::encode(&Value::dict(vec![("status",Value::int(0))]))).await;
            task.await.unwrap().unwrap();
            assert_eq!(f.modes.lock().screen_owned(),!receiver_changes);
            assert_eq!(f.session.owned.load(Ordering::Acquire),!receiver_changes);
            let latest=f.modes.lock().screen_generation();
            f.session.claim_box_startup_screen(&f.modes,latest).await.unwrap();
            assert!(tokio::time::timeout(Duration::from_millis(30),read(&mut f.car)).await.is_err());
        }
    }
    #[tokio::test]
    async fn box_startup_claim_respects_never_borrows_revision_and_profile_exclusions() {
        for case in 0..8 {
            let mut f=Fixture::new(startup_screen_modes(if case==0 {1000}else{500})).await;
            let mut revision=f.modes.lock().screen_generation();
            if case==1 {f.update(|m|m.request_ui()); f.update(|m|borrow(m,1000)); revision=f.modes.lock().screen_generation();}
            if case==2 {f.update(|m|m.request_ui()); f.update(|m|borrow(m,100));}
            let session=Arc::get_mut(&mut f.session).unwrap();
            session.activated.store(false,Ordering::Release);
            if case==3 {session.params.id9_screen_bootstrap=true;}
            if case==4 {session.params.nbt_audio_first=true;}
            if case==5 {session.software_receiver=true;}
            if case==6 {session.params.bmw_box_bootstrap=false;}
            if case==7 {session.params.mbux_screen_bootstrap=true;}
            let before=f.modes.lock().snapshot();
            f.session.claim_box_startup_screen(&f.modes,revision).await.unwrap();
            assert_eq!(f.modes.lock().snapshot(),before,"case {case}");
            assert!(tokio::time::timeout(Duration::from_millis(30),read(&mut f.car)).await.is_err(),"case {case}");
        }
    }
    #[tokio::test]
    async fn box_startup_claim_rejection_cannot_open_a_video_socket() {
        let mut f=Fixture::new(startup_screen_modes(500)).await;
        f.session.activated.store(false,Ordering::Release);
        let revision=f.modes.lock().screen_generation();
        let session=f.session.clone();let modes=f.modes.clone();
        let task=tokio::spawn(async move {session.claim_box_startup_screen(&modes,revision).await});
        let request=tokio::time::timeout(Duration::from_millis(500),read(&mut f.car)).await.unwrap();
        reply(&mut f.car,&request,200,&bplist::encode(&Value::dict(vec![("status",Value::int(1))]))).await;
        assert!(task.await.unwrap().unwrap_err().contains("business rejection"));
        assert!(!f.modes.lock().screen_owned(),"rejected startup claim restores earlier screen owner");
        assert!(!f.session.owned.load(Ordering::Acquire));
        assert!(!f.session.activated.load(Ordering::Acquire));
        assert!(tokio::time::timeout(Duration::from_millis(30),f.video.accept()).await.is_err());
    }
    #[tokio::test]
    async fn box_startup_claim_rejection_preserves_concurrent_screen_and_audio_changes() {
        for screen_change in [false,true] {
            let mut f=Fixture::new(startup_screen_modes(500)).await;
            f.session.activated.store(false,Ordering::Release);
            let revision=f.modes.lock().screen_generation();
            let session=f.session.clone();let modes=f.modes.clone();
            let task=tokio::spawn(async move {session.claim_box_startup_screen(&modes,revision).await});
            let request=tokio::time::timeout(Duration::from_millis(500),read(&mut f.car)).await.unwrap();
            if screen_change {f.update(|m|borrow(m,1000));}
            else {f.update(|m|assert!(m.change(&Value::dict(vec![("resources",Value::array(vec![Value::dict(vec![
                ("resourceID",Value::int(2)),("transferType",Value::int(1)),
                ("transferPriority",Value::int(500)),("takeConstraint",Value::int(100)),("borrowConstraint",Value::int(100)),
            ])]))]))));}
            let after_receiver=f.modes.lock().snapshot();
            reply(&mut f.car,&request,400,&[]).await;
            assert!(task.await.unwrap().is_err());
            let modes=f.modes.lock();
            if screen_change {assert_eq!(modes.snapshot(),after_receiver);}
            else {assert!(!modes.audio_owned());}
            assert!(!modes.screen_owned());
            assert!(!f.session.owned.load(Ordering::Acquire));
        }
    }
    fn enable_id9(f: &mut Fixture) {
        let session=Arc::get_mut(&mut f.session).unwrap();
        session.params.id9_screen_bootstrap=true;
        session.params.bmw_box_bootstrap=false;
        session.activated.store(false,Ordering::Release);
    }
    #[tokio::test]
    async fn id9_declares_requests_screen_sets_up_tcp_and_records_before_any_frame() {
        for (status,revoke) in [(200,false),(403,false),(200,true)] {
            let mut f=Fixture::new(Modes::id9_initial(&Value::dict(vec![]),true,"ID9 test")).await;
            enable_id9(&mut f);
            let session=f.session.clone();let modes=f.modes.clone();
            let task=tokio::spawn(async move {session.bootstrap_before_record(&modes).await});
            f.modes_reply(2).await;
            f.modes_reply(1).await;
            assert_eq!(f.session.params.pipeline.lock().screen_owned, Some(true));
            let setup=read(&mut f.car).await;
            let body=bplist::parse(&setup.body).unwrap();
            let stream=&body.get("streams").unwrap().as_array().unwrap()[0];
            assert_eq!(stream.get("uuid").and_then(Value::as_str),Some("screen-test"));
            assert_eq!(stream.get("latencyMs").and_then(Value::as_int),Some(75));
            assert_eq!(stream.as_dict().unwrap().len(),4);
            assert_eq!(stream.get("type").and_then(Value::as_int),Some(110));
            assert!(stream.get("streamConnectionID").and_then(Value::as_int).unwrap()>0);
            let (mut video,id)=f.setup_reply(&setup).await;
            let record=read(&mut f.car).await;assert_eq!(record.first_line,"RECORD / RTSP/1.0");
            assert!(!f.session.activated.load(Ordering::Acquire));
            assert!(!f.session.params.pipeline.lock().video_channel_ready);
            f.source.send(SourceEvent::h264(1, vec![0,0,0,1,0x65,2])).unwrap();
            let mut byte=[0];
            assert!(tokio::time::timeout(Duration::from_millis(30),video.read(&mut byte)).await.is_err());
            if revoke { f.update(|m|borrow(m,1000)); }
            reply(&mut f.car,&record,status,&[]).await;
            if status!=200 || revoke {
                f.teardown_reply().await;
                assert_eq!(task.await.unwrap().is_ok(),status==200);
                assert_eq!(f.session.params.pipeline.lock().video_frames_written,0);
                assert!(!f.session.resource_state.lock().await.negotiated);
            } else {
                task.await.unwrap().unwrap();
                f.video_frame(&mut video,id).await;
            }
        }
    }
    #[tokio::test]
    async fn id9_screen_400_never_sends_record_and_business_rejection_never_sends_setup() {
        for business_reject in [false,true] {
            let mut f=Fixture::new(Modes::id9_initial(&Value::dict(vec![]),true,"ID9 test")).await;
            enable_id9(&mut f);
            let session=f.session.clone();let modes=f.modes.clone();
            let task=tokio::spawn(async move {session.bootstrap_before_record(&modes).await});
            f.modes_reply(2).await;
            if business_reject {
                let claim=read(&mut f.car).await;
                reply(&mut f.car,&claim,200,&bplist::encode(&Value::dict(vec![("status",Value::int(-1))]))).await;
            } else {
                f.modes_reply(1).await;
                let setup=read(&mut f.car).await;assert!(setup.first_line.starts_with("SETUP "));
                reply(&mut f.car,&setup,400,&[]).await;
                f.teardown_reply().await;
            }
            assert!(task.await.unwrap().is_err());
            assert!(!f.session.activated.load(Ordering::Acquire));
            assert!(!f.session.params.pipeline.lock().record_accepted);
            let mut byte=[0];
            assert!(tokio::time::timeout(Duration::from_millis(30),f.car.read(&mut byte)).await.is_err());
        }
    }
    #[tokio::test]
    async fn mgu_box_latency_is_75_while_generic_and_nbt_remain_25() {
        for (bmw,nbt,expected) in [(true,false,75),(false,false,25),(true,true,25)] {
            let mut f=Fixture::new(Modes::initial()).await;
            let session=Arc::get_mut(&mut f.session).unwrap();
            session.params.bmw_capabilities=bmw;
            session.params.bmw_box_bootstrap=bmw;
            session.params.nbt_audio_first=nbt;
            let session=f.session.clone();
            let task=tokio::spawn(async move {session.open().await.err().unwrap()});
            let request=read(&mut f.car).await;
            let proposal=bplist::parse(&request.body).unwrap();
            assert_eq!(proposal.get("streams").unwrap().as_array().unwrap()[0]
                .get("latencyMs").and_then(Value::as_int),Some(expected));
            reply(&mut f.car,&request,400,&[]).await;
            assert!(task.await.unwrap().contains("400"));
        }
    }
    #[tokio::test]
    async fn screen_business_rejection_or_missing_port_never_opens_data_socket_or_marks_setup() {
        for reject_business in [true, false] {
            let mut f=Fixture::new(Modes::initial()).await;
            let media = f.session.control.udp_media.subscribe();
            let session=f.session.clone();
            let task=tokio::spawn(async move { session.open().await.err().unwrap() });
            let setup=read(&mut f.car).await;
            assert_eq!(setup.first_line,"SETUP / RTSP/1.0");
            let proposal=bplist::parse(&setup.body).unwrap();
            assert_eq!(proposal.get("streams").unwrap().as_array().unwrap()[0]
                .get("latencyMs").and_then(Value::as_int),Some(75));
            let body=if reject_business {
                // A transport 200 and a plausible port must not override a business rejection.
                Value::dict(vec![("status",Value::int(-1)),("streams",Value::array(vec![Value::dict(vec![
                    ("type",Value::int(110)),("dataPort",Value::int(f.video.local_addr().unwrap().port() as i64)),
                ])]))])
            } else { Value::dict(vec![("streams",Value::array(vec![Value::dict(vec![("type",Value::int(110))])]))]) };
            reply(&mut f.car,&setup,200,&bplist::encode(&body)).await;
            let error=task.await.unwrap();
            assert!(error.contains(if reject_business { "business rejection" } else { "dataPort" }));
            assert!(!f.session.params.pipeline.lock().screen_setup_accepted);
            assert!(media.borrow().idle());
            assert!(tokio::time::timeout(Duration::from_millis(60),f.video.accept()).await.is_err());
        }
    }

    #[tokio::test]
    async fn wireless_box_arms_hids_after_record_and_keeps_one_screen() {
        exercise_wireless_box_hids(false, false).await;
    }

    #[tokio::test]
    async fn wireless_box_silent_first_hid_cannot_starve_touch_or_consume_modes_reply() {
        exercise_wireless_box_hids(true, false).await;
    }

    #[tokio::test]
    async fn wireless_box_never_take_waits_for_untake_then_arms_hid_once_without_another_record() {
        exercise_wireless_box_hids(false, true).await;
    }

    async fn aibox_fixture() -> Fixture {
        let info = Value::dict(vec![("modes", m2pro_take())]);
        let mut f = Fixture::new(Modes::aibox_initial(&info, true)).await;
        enable_id9(&mut f);
        let session = Arc::get_mut(&mut f.session).unwrap();
        session.params.head_unit_profile = "zhiduojing_aibox".into();
        session.params.bmw_capabilities = false;
        session.params.pipeline.lock().control_trace_id = Some(session.control.trace_id());
        session.bootstrap_hids = vec![Value::str("0"), Value::str("3")];
        f
    }

    #[test]
    fn aibox_hint_only_for_uncontested_initial_double_never() {
        let info = Value::dict(vec![("modes", m2pro_take())]);
        assert!(!Modes::screen_initial(&info, true, "box", true).aibox_waiting_for_ui());
        assert!(!Modes::ccnc_initial(&info, true).aibox_waiting_for_ui());
        assert!(!Modes::aibox_initial(&Value::dict(vec![]), true).aibox_waiting_for_ui());
        let initial = Modes::aibox_initial(&info, true);
        assert!(initial.aibox_waiting_for_ui());
        let mut repeated = initial.clone();
        assert!(repeated.change(&m2pro_take()));
        assert!(!repeated.aibox_waiting_for_ui());
        let mut early = initial.clone();
        early.request_ui();
        assert!(!early.screen_owned() && !early.aibox_waiting_for_ui());
        let mut parking = initial;
        borrow(&mut parking, 100);
        assert!(!parking.aibox_waiting_for_ui());
        end_parking(&mut parking);
        assert!(!parking.aibox_waiting_for_ui());
    }

    async fn waiting_aibox() -> (Fixture, TcpStream, u64) {
        let mut f = aibox_fixture().await;
        f.session.control.bind_modes(f.modes.clone());
        let (session, modes) = (f.session.clone(), f.modes.clone());
        let boot = tokio::spawn(async move {
            session.bootstrap_aibox(&modes).await?;
            session.reconcile_after_record(&modes).await
        });
        let record = read(&mut f.car).await;
        reply(&mut f.car, &record, 200, &[]).await;
        f.modes_reply_with_audio(2, 2).await;
        let setup = read(&mut f.car).await;
        let (video, id) = f.setup_reply(&setup).await;
        boot.await.unwrap().unwrap();
        assert_eq!(f.session.resource_state.lock().await.aibox_hint_connection.as_ref().map(|t| t.0), Some(id));
        (f, video, id)
    }

    #[tokio::test]
    async fn aibox_post_setup_announcement_is_once_and_ack_never_grants_video() {
        let (mut f, _video, id) = waiting_aibox().await;
        tokio::time::pause();
        tokio::time::advance(AIBOX_UI_WAIT + Duration::from_millis(5)).await;
        tokio::time::resume();
        let hint = read(&mut f.car).await;
        assert!(hint.first_line.starts_with("POST /command "));
        let body = bplist::parse(&hint.body).unwrap();
        assert_eq!(body.get("type").and_then(Value::as_str), Some("modesChanged"));
        let rows = body.get("params").unwrap().get("resources").unwrap().as_array().unwrap();
        assert_eq!(rows.len(), 2);
        for row in rows {
            assert_eq!(row.get("entity").and_then(Value::as_int), Some(2));
            assert_eq!(row.get("permanentEntity").and_then(Value::as_int), Some(2));
            assert!(row.get("transferType").is_none());
        }
        reply(&mut f.car, &hint, 200, &[]).await;
        tokio::time::timeout(Duration::from_secs(2), async {
            while f.session.params.pipeline.lock().aibox.as_ref().unwrap().hint != "ack" {
                tokio::task::yield_now().await;
            }
        }).await.unwrap();
        assert!(!f.modes.lock().screen_owned());
        assert!(f.session.resource_state.lock().await.installed.is_none());
        f.session.aibox_ui_hint(id).await;
        // The next command must describe the actual return, not a second
        // activation or a replacement SETUP. Reuse the original connection.
        f.update(|m| { m2pro_release(m, &[1]); m.request_ui(); });
        let resumed = f.reconcile();
        f.modes_reply_with_audio(1, 2).await;
        let hid = read(&mut f.car).await;
        assert_eq!(hid.body, hid_input_mode(&Value::str("0")));
        reply(&mut f.car, &hid, 200, &[]).await;
        resumed.await.unwrap().unwrap();
        assert_eq!(f.session.resource_state.lock().await.installed.unwrap().connection_id, id);
    }

    #[tokio::test]
    async fn aibox_busy_writer_rechecks_the_live_grant_before_a_single_hint() {
        for camera in [false, true] {
            let (mut f, _video, id) = waiting_aibox().await;
            let control = f.session.control.clone();
            let writer = control.hold_writer_for_test().await;
            let session = f.session.clone();
            tokio::time::pause();
            let work = tokio::spawn(async move { session.aibox_ui_hint(id).await });
            while !work.is_finished() && f.session.params.pipeline.lock().aibox.as_ref().unwrap().hint != "checking" {
                tokio::task::yield_now().await;
            }
            assert!(!work.is_finished());
            assert_eq!(f.session.params.pipeline.lock().aibox.as_ref().unwrap().hint, "checking");
            if camera { f.update(|m| borrow(m, 1000)); }
            drop(writer);
            tokio::time::advance(Duration::from_millis(26)).await;
            tokio::time::resume();
            if !camera {
                let hint = read(&mut f.car).await;
                assert_eq!(bplist::parse(&hint.body).unwrap().get("type").and_then(Value::as_str), Some("modesChanged"));
                reply(&mut f.car, &hint, 200, &[]).await;
            }
            work.await.unwrap();
            f.session.aibox_ui_hint(id).await;
            assert_eq!(f.car.try_read(&mut [0; 1]).unwrap_err().kind(), std::io::ErrorKind::WouldBlock);
            assert!(!f.modes.lock().screen_owned());
        }
    }

    #[tokio::test]
    async fn aibox_rejected_hint_does_not_retire_or_retry_the_waiting_transport() {
        let (mut f, _video, id) = waiting_aibox().await;
        let session = f.session.clone();
        let hint = tokio::spawn(async move { session.aibox_ui_hint(id).await });
        let request = read(&mut f.car).await;
        reply(&mut f.car, &request, 200, &bplist::encode(&Value::dict(vec![("status", Value::int(1))]))).await;
        hint.await.unwrap();
        assert_eq!(f.session.params.pipeline.lock().aibox.as_ref().unwrap().hint, "rejected");
        f.session.aibox_ui_hint(id).await;
        assert_eq!(f.car.try_read(&mut [0; 1]).unwrap_err().kind(), std::io::ErrorKind::WouldBlock);
        let state = f.session.resource_state.lock().await;
        assert!(!state.ever_installed && state.negotiated);
        assert_eq!(state.aibox_pending.as_ref().unwrap().connection_id(), Some(id));
    }

    #[tokio::test]
    async fn aibox_late_announcement_ack_cannot_override_a_camera_borrow() {
        let (mut f, _video, id) = waiting_aibox().await;
        let session = f.session.clone();
        let hint = tokio::spawn(async move { session.aibox_ui_hint(id).await });
        let request = read(&mut f.car).await;
        f.update(|m| { m2pro_release(m, &[1]); borrow(m, 100); m.request_ui(); });
        reply(&mut f.car, &request, 200, &[]).await;
        hint.await.unwrap();
        assert!(!f.modes.lock().screen_owned());
        let state = f.session.resource_state.lock().await;
        assert!(state.installed.is_none());
        assert_eq!(state.aibox_pending.as_ref().unwrap().connection_id(), Some(id));
    }

    #[tokio::test]
    async fn aibox_reused_id_rejects_old_timer_reply_and_pending_sender_cleanup() {
        use crate::screen::{ScreenCipher, ScreenSender};
        for in_flight in [false, true] {
            let (mut f, _video, id) = waiting_aibox().await;
            let old = if in_flight {
                let session = f.session.clone();
                let task = tokio::spawn(async move { session.aibox_ui_hint(id).await });
                Some((task, read(&mut f.car).await))
            } else { None };
            let next = TcpStream::connect(f.video.local_addr().unwrap()).await.unwrap();
            let (_peer, _) = f.video.accept().await.unwrap();
            let mut replacement = ScreenSender::new(next.into_split().1, ScreenCipher::ChaCha([7; 32]), 1920, 720, false);
            replacement.aibox_grant_guard = true;
            let pipeline = &f.session.params.pipeline;
            replacement.attach_diagnostics(pipeline.clone(), id);
            pipeline.lock().set_screen_config_size(Some((1920, 720)));
            if let Some((task, request)) = old {
                reply(&mut f.car, &request, 200, &[]).await;
                task.await.unwrap();
            } else {
                f.session.aibox_ui_hint(id).await;
                assert_eq!(f.car.try_read(&mut [0; 1]).unwrap_err().kind(), std::io::ErrorKind::WouldBlock);
            }
            f.session.resource_teardown(None).await;
            let p = pipeline.lock();
            assert_eq!(p.aibox.as_ref().unwrap().hint, "replacement");
            assert_eq!(p.screen_config_size, Some((1920, 720)));
            assert!(p.video_tcp.is_some() && replacement.writer_token().unwrap().ptr_eq(&p.main_video_writes));
        }
    }

    #[tokio::test]
    async fn aibox_grant_or_borrow_wins_when_the_timer_is_already_due() {
        for parking in [false, true] {
            let (f, _video, id) = waiting_aibox().await;
            // Hold the reconciliation lock past the timer wakeup. The receiver
            // updates Modes independently, before the optional RTSP first byte.
            let state = f.session.resource_state.lock().await;
            tokio::time::pause();
            tokio::time::advance(AIBOX_UI_WAIT + Duration::from_millis(1)).await;
            tokio::task::yield_now().await;
            f.update(|m| {
                if parking { borrow(m, 100); }
                m2pro_release(m, &[1]);
                m.request_ui();
            });
            tokio::time::resume();
            drop(state);
            tokio::time::timeout(Duration::from_secs(2), async {
                while f.session.params.pipeline.lock().aibox.as_ref().unwrap().hint != "superseded" {
                    tokio::task::yield_now().await;
                }
            }).await.unwrap();
            f.session.aibox_ui_hint(id).await;
            assert_eq!(f.car.try_read(&mut [0; 1]).unwrap_err().kind(), std::io::ErrorKind::WouldBlock);
            assert_eq!(f.modes.lock().screen_owned(), !parking);
            let state = f.session.resource_state.lock().await;
            assert!(state.aibox_hint_connection.is_none() && state.installed.is_none());
            assert_eq!(state.aibox_pending.as_ref().unwrap().connection_id(), Some(id));
        }
    }

    #[tokio::test]
    async fn aibox_pending_announcement_yields_to_ui_borrow_return_or_teardown() {
        for event in ["requestUI", "borrow", "return", "teardown"] {
            let (f, _video, id) = waiting_aibox().await;
            match event {
                "requestUI" => f.update(|m| m.request_ui()),
                "borrow" => f.update(|m| borrow(m, 1000)),
                "return" => f.update(|m| m2pro_release(m, &[1])),
                _ => { f.session.resource_teardown(None).await; }
            }
            f.session.aibox_ui_hint(id).await;
            assert_eq!(f.car.try_read(&mut [0; 1]).unwrap_err().kind(), std::io::ErrorKind::WouldBlock);
            assert!(f.session.resource_state.lock().await.installed.is_none());
        }
    }

    #[tokio::test]
    async fn aibox_preconnects_once_but_waits_for_grant_and_fresh_picture() {
        use crate::video_format::{FrameOrigin, VideoCodec};
        for during_setup in [false, true] {
            let mut f = aibox_fixture().await;
            let (session, modes) = (f.session.clone(), f.modes.clone());
            let task = tokio::spawn(async move {
                session.bootstrap_aibox(&modes).await?;
                session.reconcile_after_record(&modes).await
            });
            let record = read(&mut f.car).await;
            assert!(record.first_line.starts_with("RECORD "));
            reply(&mut f.car, &record, 200, &[]).await;
            f.modes_reply_with_audio(2, 2).await;
            let setup = read(&mut f.car).await;
            let release = |m: &mut Modes| { m2pro_release(m, &[1]); m.request_ui(); };
            if during_setup { f.update(release); }
            let (mut video, id) = f.setup_reply(&setup).await;
            let task = if during_setup { task } else {
                task.await.unwrap().unwrap();
                assert_eq!(f.session.params.pipeline.lock().video_stream, "WAIT_OWNERSHIP");
                assert!(f.session.resource_state.lock().await.aibox_pending.is_some());
                // A successful ACK and an early requestUI cannot defeat NEVER.
                f.update(|m| m.request_ui());
                let early = f.reconcile();
                f.modes_reply_with_audio(2, 2).await;
                early.await.unwrap().unwrap();
                assert!(!f.modes.lock().screen_owned());
                f.source.send(SourceEvent::h264(1, vec![0,0,1,0x67,0x42,0,31,0,0,1,0x68,1,0,0,1,0x65,8])).unwrap();
                // Read through a real keepAlive boundary rather than assuming
                // that no bytes arrive during a short scheduler-dependent gap.
                let mut header = [0; 128];
                tokio::time::timeout(Duration::from_secs(3), video.read_exact(&mut header)).await.unwrap().unwrap();
                assert_eq!(header[4], 2);
                assert_eq!(&header[..4], &[0; 4]);
                f.update(release);
                f.reconcile()
            };
            f.modes_reply_with_audio(1, 2).await;
            let hid = read(&mut f.car).await;
            assert_eq!(hid.body, hid_input_mode(&Value::str("0")));
            reply(&mut f.car, &hid, 200, &[]).await;
            task.await.unwrap().unwrap();
            f.update(|m| m.request_ui());
            let repeated = f.reconcile();
            f.modes_reply_with_audio(1, 2).await;
            repeated.await.unwrap().unwrap();
            assert_eq!(f.session.resource_state.lock().await.installed.unwrap().connection_id, id);
            assert_eq!(f.session.params.pipeline.lock().screen_rebuilds, 0);
            f.source.send(SourceEvent::VideoFrameTagged {
                pts_us: 1000, data: vec![0,0,1,0x67,0x42,0,31,0,0,1,0x68,1,0,0,1,0x65,9],
                codec: VideoCodec::H264, origin: FrameOrigin::Cached, projection_trace: 0, source_at: None,
            }).unwrap();
            // Checks VideoConfig before IDR, decrypts the first picture with
            // nonce zero, and rejects either the old (8) or cached (9) payload.
            f.video_frame(&mut video, id).await;
        }
    }

    #[tokio::test]
    async fn aibox_stale_pump_handoff_returns_the_socket_to_the_next_grant() {
        let mut f = aibox_fixture().await;
        // Hold the actual install command at the pump boundary. The first
        // handoff must be rejected even if another grant arrives before dequeue.
        let (tx, mut pending) = mpsc::channel(2);
        let session = Arc::get_mut(&mut f.session).unwrap();
        let pump = std::mem::replace(&mut session.commands, tx);
        session.bootstrap_hids.clear();
        let (session, modes) = (f.session.clone(), f.modes.clone());
        let task = tokio::spawn(async move {
            session.bootstrap_aibox(&modes).await?;
            session.reconcile_after_record(&modes).await
        });
        let record = read(&mut f.car).await;
        assert!(record.first_line.starts_with("RECORD "));
        reply(&mut f.car, &record, 200, &[]).await;
        f.modes_reply_with_audio(2, 2).await;
        let setup = read(&mut f.car).await;
        f.update(|m| m2pro_release(m, &[1]));
        let (mut video, id) = f.setup_reply(&setup).await;
        f.modes_reply_with_audio(1, 2).await;
        let old = tokio::time::timeout(Duration::from_secs(2), pending.recv()).await.unwrap().unwrap();
        assert!(matches!(&old, ScreenCommand::InstallIfOwned { .. }));
        f.update(|m| borrow(m, 1000));
        f.update(end_parking);
        pump.send(old).await.unwrap();
        f.modes_reply_with_audio(1, 2).await;
        let new = tokio::time::timeout(Duration::from_secs(2), pending.recv()).await.unwrap().unwrap();
        let ScreenCommand::InstallIfOwned { sender, revision, .. } = &new else { panic!("unexpected stream teardown") };
        assert_eq!(sender.connection_id(), Some(id));
        assert_eq!(*revision, f.modes.lock().screen_grant_generation());
        pump.send(new).await.unwrap();
        task.await.unwrap().unwrap();
        f.video_frame(&mut video, id).await;
        assert_eq!(f.session.params.pipeline.lock().screen_rebuilds, 0);
    }

    #[tokio::test]
    async fn aibox_teardown_retires_preconnected_tcp_without_losing_disconnect_diagnostics() {
        let mut f = aibox_fixture().await;
        let (session, modes) = (f.session.clone(), f.modes.clone());
        let task = tokio::spawn(async move { session.bootstrap_aibox(&modes).await });
        let record = read(&mut f.car).await;
        reply(&mut f.car, &record, 200, &[]).await;
        f.modes_reply_with_audio(2, 2).await;
        let setup = read(&mut f.car).await;
        let (_video, id) = f.setup_reply(&setup).await;
        task.await.unwrap().unwrap();
        assert_eq!(f.session.resource_teardown(None).await.len(), 1);
        let pipeline = f.session.params.pipeline.lock();
        assert!(pipeline.video_tcp.is_none());
        assert_eq!(pipeline.last_video_tcp().unwrap().connection_id, id);
    }

    #[tokio::test]
    async fn aibox_tcp_recovery_keeps_the_replacement_if_parking_starts_during_setup() {
        let mut f = aibox_fixture().await;
        Arc::get_mut(&mut f.session).unwrap().bootstrap_hids.clear();
        f.update(|m| m2pro_release(m, &[1]));
        let (session, modes) = (f.session.clone(), f.modes.clone());
        let boot = tokio::spawn(async move { session.bootstrap_aibox(&modes).await });
        let record = read(&mut f.car).await;
        reply(&mut f.car, &record, 200, &[]).await;
        f.modes_reply_with_audio(1, 2).await;
        let setup = read(&mut f.car).await;
        let (mut first, old_id) = f.setup_reply(&setup).await;
        boot.await.unwrap().unwrap();
        f.video_frame(&mut first, old_id).await;

        // Inject the exact writer failure rather than racing TCP reset delivery.
        let failed = f.session.resource_state.lock().await.installed.unwrap();
        f.session.transport_failures.send_replace(Some(failed));
        let (session, modes) = (f.session.clone(), f.modes.clone());
        let worker = tokio::spawn(async move { session.monitor_transport_failures(&modes).await });
        f.teardown_reply().await;
        let setup = read(&mut f.car).await;
        f.update(|m| borrow(m, 1000));
        let (mut replacement, id) = f.setup_reply(&setup).await;
        assert_ne!(id, old_id);
        let mut header = [0; 128];
        tokio::time::timeout(Duration::from_secs(3), replacement.read_exact(&mut header)).await.unwrap().unwrap();
        assert_eq!(&header[..5], &[0, 0, 0, 0, 2]);
        f.update(end_parking);
        let resume = f.reconcile();
        f.modes_reply_with_audio(1, 2).await;
        resume.await.unwrap().unwrap();
        f.video_frame(&mut replacement, id).await;
        assert_eq!(f.session.resource_state.lock().await.installed.unwrap().connection_id, id);
        assert_eq!(f.session.params.pipeline.lock().screen_rebuilds, 1);
        worker.abort();
    }

    #[tokio::test]
    async fn aibox_late_startup_pass_and_failed_feedback_preserve_the_live_tcp() {
        let mut f = aibox_fixture().await;
        Arc::get_mut(&mut f.session).unwrap().bootstrap_hids.clear();
        let (session, modes) = (f.session.clone(), f.modes.clone());
        let boot = tokio::spawn(async move { session.bootstrap_aibox(&modes).await });
        let record = read(&mut f.car).await;
        reply(&mut f.car, &record, 200, &[]).await;
        f.modes_reply_with_audio(2, 2).await;
        let setup = read(&mut f.car).await;
        let (mut video, id) = f.setup_reply(&setup).await;
        boot.await.unwrap().unwrap();
        f.update(|m| m2pro_release(m, &[1]));
        let grant = f.reconcile();
        f.modes_reply_with_audio(1, 2).await;
        grant.await.unwrap().unwrap();
        f.session.reconcile_after_record(&f.modes).await.unwrap();
        f.video_frame(&mut video, id).await;

        let repeated = f.reconcile();
        let command = read(&mut f.car).await;
        assert!(command.first_line.starts_with("POST /command "));
        reply(&mut f.car, &command, 500, &[]).await;
        assert!(repeated.await.unwrap().is_err());
        f.session.note_reconcile_failure();
        assert_eq!(f.session.params.pipeline.lock().video_stream, "READY");

        let control = f.session.control.trace_id();
        let pipeline = &f.session.params.pipeline;
        f.update(|m| borrow(m, 1000));
        crate::screen::retained_screen_changed(pipeline, control, false, f.modes.lock().screen_grant_generation());
        let hold = f.reconcile();
        f.modes_reply_with_audio(2, 2).await;
        hold.await.unwrap().unwrap();
        assert_eq!(f.session.params.pipeline.lock().video_stream, "WAIT_OWNERSHIP");
        f.source.send(SourceEvent::VideoFrameTagged {
            pts_us: 3000, data: vec![0,0,1,0x65,0x55],
            codec: crate::video_format::VideoCodec::H264, origin: crate::video_format::FrameOrigin::Live,
            projection_trace: 0, source_at: Some(tokio::time::Instant::now() - Duration::from_secs(1)),
        }).unwrap();
        f.update(end_parking);
        crate::screen::retained_screen_changed(&f.session.params.pipeline, control, true, f.modes.lock().screen_grant_generation());
        let resume = f.reconcile();
        f.modes_reply_with_audio(1, 2).await;
        resume.await.unwrap().unwrap();
        assert_eq!(f.session.resource_state.lock().await.installed.unwrap().connection_id, id);
        f.source.send(SourceEvent::h264(4000, vec![0,0,1,0x65,0x66])).unwrap();
        next_m2pro_record(&mut video, 1, id, 1).await;
        assert_eq!(next_m2pro_record(&mut video, 0, id, 1).await, [0,0,0,2,0x65,0x66]);
        assert_eq!(f.session.params.pipeline.lock().screen_rebuilds, 0);
    }

    #[tokio::test]
    async fn aibox_release_during_record_is_reflected_in_the_initial_declaration() {
        let mut f = aibox_fixture().await;
        let (session, modes) = (f.session.clone(), f.modes.clone());
        let task = tokio::spawn(async move {
            session.bootstrap_aibox(&modes).await?;
            session.reconcile_after_record(&modes).await
        });
        let record = read(&mut f.car).await;
        assert!(record.first_line.starts_with("RECORD "));
        f.update(|m| m2pro_release(m, &[1]));
        reply(&mut f.car, &record, 200, &[]).await;
        f.modes_reply_with_audio(1, 2).await;
        let setup = read(&mut f.car).await;
        let (mut video, id) = f.setup_reply(&setup).await;
        let hid = read(&mut f.car).await;
        assert_eq!(hid.body, hid_input_mode(&Value::str("0")));
        reply(&mut f.car, &hid, 200, &[]).await;
        task.await.unwrap().unwrap();
        f.video_frame(&mut video, id).await;
    }

    #[tokio::test]
    async fn aibox_rejected_declaration_never_starts_a_video_transport() {
        let mut f = aibox_fixture().await;
        let (session, modes) = (f.session.clone(), f.modes.clone());
        let task = tokio::spawn(async move { session.bootstrap_aibox(&modes).await });
        let record = read(&mut f.car).await;
        assert!(record.first_line.starts_with("RECORD "));
        reply(&mut f.car, &record, 200, &[]).await;
        let declaration = read(&mut f.car).await;
        assert!(declaration.first_line.starts_with("POST /command "));
        reply(&mut f.car, &declaration, 200, &bplist::encode(&Value::dict(vec![("status", Value::int(1))]))).await;
        assert!(task.await.unwrap().is_err());
        assert!(!f.session.activated.load(Ordering::Acquire));
        assert!(f.session.resource_teardown(None).await.is_empty());
    }

    #[test]
    fn aibox_partial_modes_and_interruptible_parking_are_not_a_screen_grant() {
        let mut modes = Modes::aibox_initial(&Value::dict(vec![("modes", Value::dict(vec![]))]), true);
        assert!(!modes.screen_owned() && !modes.audio_owned());
        modes.request_ui();
        assert!(modes.screen_owned());
        borrow(&mut modes, 100);
        modes.request_ui();
        assert!(!modes.screen_owned());
        end_parking(&mut modes);
        assert!(modes.screen_owned());
    }

    async fn exercise_wireless_box_hids(silent_first: bool, delayed: bool) {
        let info = if delayed { Value::dict(vec![("modes", m2pro_take())]) } else { Value::dict(vec![]) };
        let mut f = Fixture::new(Modes::screen_initial(&info, true, "box", true)).await;
        enable_id9(&mut f);
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut event_peer, _) = listener.accept().await.unwrap();
        let (r, w) = socket.into_split();
        let (event, _) = RtspChannel::spawn(r, w, None);
        let s = Arc::get_mut(&mut f.session).unwrap();
        s.params.head_unit_profile = "wireless_carplay_box".into();
        s.params.bmw_capabilities = false;
        s.bootstrap_event = Some(event);
        let ids = ["0", "1", "2", "3", "150B"];
        s.bootstrap_hids = ids.iter().map(|id| Value::str(id)).collect();
        let (session, modes) = (f.session.clone(), f.modes.clone());
        let task = tokio::spawn(async move {
            session.bootstrap_before_record(&modes).await?;
            session.reconcile_after_record(&modes).await
        });
        f.modes_reply_with_audio(if delayed { 2 } else { 1 }, 2).await;
        let mut video = None;
        if !delayed {
            let setup = read(&mut f.car).await;
            video = Some(f.setup_reply(&setup).await.0);
        }
        let record = read(&mut f.car).await;
        assert!(record.first_line.starts_with("RECORD "), "{}", record.first_line);
        reply(&mut f.car, &record, 200, &[]).await;
        let task = if delayed {
            tokio::time::timeout(Duration::from_secs(1), task).await.unwrap().unwrap().unwrap();
            assert_eq!(f.session.params.pipeline.lock().video_stream, "WAIT_OWNERSHIP");
            assert!(!f.session.resource_state.lock().await.negotiated);
            assert!(!f.modes.lock().screen_owned());
            f.update(|m| { m2pro_release(m, &[1]); m.request_ui(); });
            let task = f.reconcile();
            f.modes_reply_with_audio(1, 2).await;
            let setup = read(&mut f.car).await;
            video = Some(f.setup_reply(&setup).await.0);
            task
        } else { task };
        let _video = video.unwrap();
        let mut late = None;
        for id in ["0", "1", "2"] {
            let command = read(&mut f.car).await;
            assert!(command.first_line.starts_with("POST "), "missing control HID {id}");
            assert_eq!(command.body, hid_input_mode(&Value::str(id)));
            if silent_first && id == "0" {
                late = Some(command);
                continue;
            }
            reply(&mut f.car, &command, 200, &[]).await;
        }
        tokio::time::timeout(Duration::from_secs(1), task).await.unwrap().unwrap().unwrap();
        if let Some(hid) = late { reply(&mut f.car, &hid, 500, &[]).await; }
        let again = f.reconcile();
        f.modes_reply_with_audio(1, 2).await;
        again.await.unwrap().unwrap();
        assert!(f.session.resource_state.lock().await.installed.is_some());
        assert_eq!(f.session.params.pipeline.lock().screen_rebuilds, 0);
        assert!(tokio::time::timeout(Duration::from_millis(30), event_peer.read(&mut [0])).await.is_err());
    }

    #[tokio::test]
    async fn id9_hid_initialization_uses_event_channel_before_screen_setup() {
        let mut f=Fixture::new(Modes::id9_initial(&Value::dict(vec![]),true,"ID9 test")).await;
        enable_id9(&mut f);
        let listener=TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket=TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut car_event,_)=listener.accept().await.unwrap();let(r,w)=socket.into_split();
        let(event,_)=RtspChannel::spawn(r,w,None);
        let session=Arc::get_mut(&mut f.session).unwrap();
        session.bootstrap_event=Some(event);
        session.bootstrap_hids=vec![Value::str("150B"),Value::str("150C"),Value::str("150D")];
        let session=f.session.clone();let modes=f.modes.clone();
        let task=tokio::spawn(async move {session.bootstrap_before_record(&modes).await});
        f.modes_reply(2).await;f.modes_reply(1).await;
        let mut buffer=Vec::new();
        let mut received=Vec::new();
        while received.len()<3 {
            let mut chunk=[0u8;4096];
            let n=tokio::time::timeout(Duration::from_secs(2),car_event.read(&mut chunk)).await.unwrap().unwrap();
            assert!(n>0);buffer.extend_from_slice(&chunk[..n]);
            for request in crate::rtsp::parse_rtsp_messages(&mut buffer).unwrap() {
                let body=bplist::parse(&request.body).unwrap();
                assert_eq!(body.get("type").and_then(Value::as_str),Some("hidSetInputMode"));
                received.push(body.get("params").unwrap().get("uuid").and_then(Value::as_str).unwrap().to_owned());
                reply(&mut car_event,&request,200,&[]).await;
            }
        }
        assert_eq!(received,vec!["150B","150C","150D"]);
        let setup=read(&mut f.car).await;
        reply(&mut f.car,&setup,400,&[]).await;f.teardown_reply().await;
        assert!(task.await.unwrap().is_err());
    }

    #[tokio::test]
    async fn mbux_screen_socket_precedes_record_but_frames_wait_for_success() {
        for (record_status, revoke) in [(200, false), (403, false), (200, true)] {
            let modes=Modes::from_info_with_audio_policy(&Value::dict(vec![]),true,false,true);
            let mut f=Fixture::with_bootstrap(modes,true).await;
            let session=f.session.clone();let modes=f.modes.clone();
            let task=tokio::spawn(async move {session.bootstrap_before_record(&modes).await});
            let declare=read(&mut f.car).await;
            assert_eq!(declare.first_line,"POST /command RTSP/1.0");
            let body=bplist::parse(&declare.body).unwrap();
            let resources=body.get("params").unwrap().get("resources").unwrap().as_array().unwrap();
            assert_eq!(resources[0].get("entity").and_then(Value::as_int),Some(1));
            assert_eq!(resources[1].get("entity").and_then(Value::as_int),Some(2));
            reply(&mut f.car,&declare,200,&[]).await;
            let setup=read(&mut f.car).await;
            let b=bplist::parse(&setup.body).unwrap();
            assert_eq!(b.get("streams").unwrap().as_array().unwrap()[0].get("latencyMs").and_then(Value::as_int),Some(100));
            let (mut video,id)=f.setup_reply(&setup).await;
            let record=read(&mut f.car).await;
            assert_eq!(record.first_line,"RECORD / RTSP/1.0");
            assert!(!f.session.activated.load(Ordering::Acquire));
            assert!(!f.session.params.pipeline.lock().video_channel_ready);
            f.source.send(SourceEvent::h264(1, vec![0,0,0,1,0x65,2])).unwrap();
            let mut byte=[0];
            assert!(tokio::time::timeout(Duration::from_millis(30),video.read(&mut byte)).await.is_err());
            if revoke {f.update(|m|borrow(m,1000));}
            reply(&mut f.car,&record,record_status,&[]).await;
            if record_status!=200 || revoke {
                f.teardown_reply().await;
                let result=task.await.unwrap();
                assert_eq!(result.is_ok(),record_status==200);
                let mut byte=[0];
                assert_eq!(tokio::time::timeout(Duration::from_secs(1),video.read(&mut byte)).await.unwrap().unwrap(),0);
                assert_eq!(f.session.params.pipeline.lock().video_frames_written,0);
                assert!(!f.session.resource_state.lock().await.negotiated);
            } else {
                task.await.unwrap().unwrap();
                assert!(f.session.activated.load(Ordering::Acquire));
                f.video_frame(&mut video,id).await;
            }
        }
    }

    #[tokio::test]
    async fn screen_business_rejection_leaves_allocation_pending_cleanup() {
        let (mut f, _peer, _, worker) = streaming_for_recovery().await;
        f.update(|modes| borrow(modes, 100));
        let task = f.reconcile();
        f.modes_reply(2).await;
        let teardown = read(&mut f.car).await;
        assert!(teardown.first_line.starts_with("TEARDOWN "));
        let rejected = bplist::encode(&Value::dict(vec![("streams", Value::array(vec![Value::dict(vec![
            ("type", Value::int(110)), ("status", Value::int(-1)),
        ])]))]));
        reply(&mut f.car, &teardown, 200, &rejected).await;
        assert!(task.await.unwrap().unwrap_err().contains("SCREEN_TEARDOWN"));
        assert!(f.session.resource_state.lock().await.negotiated);
        worker.abort();
        let mut byte = [0];
        assert!(tokio::time::timeout(Duration::from_millis(30), f.car.read(&mut byte)).await.is_err());
    }

    #[tokio::test]
    async fn mbux_screen_rejection_does_not_send_record_or_report_ready() {
        let mut f=Fixture::with_bootstrap(Modes::initial(),true).await;
        let session=f.session.clone();let modes=f.modes.clone();
        let task=tokio::spawn(async move {session.bootstrap_before_record(&modes).await});
        f.modes_reply(1).await;
        let setup=read(&mut f.car).await;assert!(setup.first_line.starts_with("SETUP "));
        reply(&mut f.car,&setup,400,&[]).await;
        f.teardown_reply().await;
        assert!(task.await.unwrap().unwrap_err().contains("400"));
        assert!(!f.session.activated.load(Ordering::Acquire));
        assert!(!f.session.params.pipeline.lock().record_accepted);
    }

    #[tokio::test]
    async fn no_setup_before_activation_or_screen_grant_and_never_is_respected() {
        let mut modes=Modes::initial();borrow(&mut modes,1000);modes.request_ui();assert!(!modes.screen_owned());
        let mut f=Fixture::new(modes).await;
        f.session.activated.store(false,Ordering::Release);
        f.reconcile().await.unwrap().unwrap();
        let mut byte=[0];assert!(tokio::time::timeout(Duration::from_millis(25),f.car.read(&mut byte)).await.is_err());
        f.session.activated.store(true,Ordering::Release);
        let task=f.reconcile();f.modes_reply(2).await;task.await.unwrap().unwrap();
        assert_eq!(f.session.params.pipeline.lock().video_stream,"WAIT_OWNERSHIP");
        assert!(f.session.params.pipeline.lock().audio_ready);
        assert!(tokio::time::timeout(Duration::from_millis(25),f.video.accept()).await.is_err());
        assert!(tokio::time::timeout(Duration::from_millis(25),f.car.read(&mut byte)).await.is_err());
    }
    fn bmw_pending_initial_return() -> Modes {
        let params = |entry| Value::dict(vec![("resources", Value::array(vec![entry]))]);
        let info = Value::dict(vec![("modes", params(Value::dict(vec![
            ("resourceID", Value::int(1)), ("transferType", Value::int(3)), ("transferPriority", Value::int(500)),
            ("borrowID", Value::str("")), ("unborrowConstraint", Value::int(1000)),
        ])))]);
        let mut modes = Modes::from_info(&info, true, true);
        modes.configure_initial_screen_return(&info, "bmw_id85", false, false);
        assert!(modes.change(&params(Value::dict(vec![
            ("resourceID", Value::int(1)), ("transferType", Value::int(4)), ("borrowID", Value::str("return")),
        ]))));
        assert!(!modes.screen_owned());
        modes
    }

    #[tokio::test]
    async fn bmw_parking_during_type_110_setup_retires_late_reply_and_blocks_duplicate_ui() {
        let mut modes = bmw_pending_initial_return();
        modes.receiver_request_ui_at(std::time::Instant::now());
        let mut f = Fixture::new(modes).await;
        let task = f.reconcile();
        f.modes_reply(1).await;
        let setup = read(&mut f.car).await;
        f.update(|m| {
            borrow(m, 1000);
            m.receiver_request_ui_at(std::time::Instant::now());
            m.receiver_request_ui_at(std::time::Instant::now());
            assert!(!m.screen_owned());
        });
        let (mut peer, _) = f.setup_reply(&setup).await;
        f.teardown_reply().await;
        f.modes_reply(2).await;
        task.await.unwrap().unwrap();
        assert_eq!(peer.read(&mut [0]).await.unwrap(), 0);
        assert_eq!(f.session.params.pipeline.lock().video_stream, "WAIT_OWNERSHIP");
        assert!(f.session.params.pipeline.lock().audio_ready);
    }

    #[tokio::test]
    async fn bmw_initial_unborrow_then_request_ui_starts_type_110_once() {
        let mut modes = bmw_pending_initial_return();
        modes.receiver_request_ui_at(std::time::Instant::now());
        assert_bmw_single_setup(modes).await;
    }

    #[tokio::test]
    async fn bmw_reconnect_delayed_home_after_parking_starts_type_110_once() {
        let mut modes = bmw_pending_initial_return();
        let at = std::time::Instant::now();
        let generation = Default::default();
        for (ms, transfer, id) in [(5, 4, "return"), (2122, 3, "park"), (33933, 4, "park")] {
            let mut fields = vec![("resourceID", Value::int(1)), ("transferType", Value::int(transfer)),
                ("borrowID", Value::str(id))];
            if transfer == 3 {
                fields.extend([("transferPriority", Value::int(500)), ("unborrowConstraint", Value::int(1000))]);
            }
            let command = Value::dict(vec![("type", Value::str("changeModes")),
                ("params", Value::dict(vec![("resources", Value::array(vec![Value::dict(fields)]))]))]);
            modes.response_at(&command, &generation, at + Duration::from_millis(ms)).unwrap();
            assert!(!modes.screen_owned());
        }
        let request = Value::dict(vec![("type", Value::str("requestUI")),
            ("params", Value::dict(vec![("url", Value::str(""))]))]);
        modes.receiver_main_ui(&request, at + Duration::from_millis(42804));
        assert_bmw_single_setup(modes).await;
    }

    async fn assert_bmw_single_setup(modes: Modes) {
        assert!(modes.screen_owned());
        let mut f = Fixture::new(modes).await;
        let task = f.reconcile();
        f.modes_reply(1).await;
        let setup = read(&mut f.car).await;
        f.update(|m| m.receiver_request_ui_at(std::time::Instant::now()));
        let duplicate = f.reconcile();
        let (mut peer, key) = f.setup_reply(&setup).await;
        f.modes_reply(1).await;
        task.await.unwrap().unwrap();
        duplicate.await.unwrap().unwrap();
        f.video_frame(&mut peer, key).await;
        f.update(|m| m.receiver_request_ui_at(std::time::Instant::now()));
        let task = f.reconcile();
        f.modes_reply(1).await;
        task.await.unwrap().unwrap();
        assert_eq!(f.session.params.pipeline.lock().screen_rebuilds, 0);
        assert!(f.session.params.pipeline.lock().audio_ready);
    }

    #[tokio::test]
    async fn first_grant_setup_then_borrow_closes_video_and_return_uses_fresh_crypto() {
        let mut modes=Modes::initial();borrow(&mut modes,100);
        let mut f=Fixture::new(modes).await;
        let media = f.session.control.udp_media.subscribe();
        let task=f.reconcile();f.modes_reply(2).await;task.await.unwrap().unwrap();
        f.update(|m|m.request_ui());let task=f.reconcile();f.modes_reply(1).await;
        let setup=read(&mut f.car).await;let (mut peer,first)=f.setup_reply(&setup).await;task.await.unwrap().unwrap();
        f.video_frame(&mut peer,first).await;
        assert!(!media.borrow().idle());
        // A repeated click with the same grant sends feedback, without destructive teardown.
        f.update(|m|m.request_ui());let task=f.reconcile();f.modes_reply(1).await;task.await.unwrap().unwrap();
        assert_eq!(f.session.params.pipeline.lock().screen_rebuilds,0);
        f.update(|m|borrow(m,100));let task=f.reconcile();f.modes_reply(2).await;
        f.teardown_reply().await;task.await.unwrap().unwrap();
        assert!(media.borrow().idle());
        let mut byte=[0];assert_eq!(tokio::time::timeout(Duration::from_secs(1),peer.read(&mut byte)).await.unwrap().unwrap(),0);
        assert!(f.session.params.pipeline.lock().video_tcp.is_none());
        let streams = f.session.resource_teardown(Some(100)).await;
        assert_eq!(streams.len(),1);assert_eq!(streams[0].get("type").and_then(Value::as_int),Some(100));
        assert!(f.session.params.pipeline.lock().audio_ready);
        f.update(|m|m.request_ui());let task=f.reconcile();f.modes_reply(1).await;
        let setup=read(&mut f.car).await;let (mut peer,second)=f.setup_reply(&setup).await;task.await.unwrap().unwrap();
        assert_ne!(first,second);f.video_frame(&mut peer,second).await;
        assert_eq!(f.session.params.pipeline.lock().screen_rebuilds,1);
        // The test parser expects modes/SETUP/TEARDOWN only: no new global RECORD or audio setup.
        f.session.control.post_fire_and_forget("/feedback",&[],"application/octet-stream").await.unwrap();
        assert!(read(&mut f.car).await.first_line.contains("/feedback"));
    }
    #[tokio::test]
    async fn borrow_during_setup_cleans_partial_stream_and_does_not_publish_stale_grant() {
        let mut f=Fixture::new(Modes::initial()).await;
        let task=f.reconcile();f.modes_reply(1).await;let setup=read(&mut f.car).await;
        f.update(|m|borrow(m,1000));
        let (mut peer,_)=f.setup_reply(&setup).await;
        f.teardown_reply().await;f.modes_reply(2).await;task.await.unwrap().unwrap();
        let mut byte=[0];assert_eq!(peer.read(&mut byte).await.unwrap(),0);
        assert_eq!(f.session.params.pipeline.lock().video_stream,"WAIT_OWNERSHIP");
        assert!(f.session.params.pipeline.lock().audio_ready);
    }
    #[tokio::test]
    async fn mercedes_rejected_screen_can_retry_without_repeating_record_or_reviving_lost_grant() {
        for revoked in [false,true] {
            let mut f=Fixture::new(Modes::initial()).await;
            {let session=Arc::get_mut(&mut f.session).unwrap();session.params.mbux_media_compat=true;session.params.bmw_box_bootstrap=false;}
            let control=f.session.control.clone();let record=tokio::spawn(async move {crate::airplay::record_session(&control).await});
            let request=read(&mut f.car).await;assert_eq!(request.first_line,"RECORD / RTSP/1.0");
            reply(&mut f.car,&request,200,&[]).await;record.await.unwrap().unwrap();
            let task=f.reconcile();f.modes_reply(1).await;let setup=read(&mut f.car).await;
            reply(&mut f.car,&setup,400,&[]).await;f.teardown_reply().await;assert!(task.await.unwrap().is_err());
            if revoked {f.update(|m|borrow(m,100));}
            // Same reconciliation path used by the one pre-ready retry.
            let task=f.reconcile();f.modes_reply(if revoked {2}else{1}).await;
            if !revoked {
                let setup=read(&mut f.car).await;let(mut peer,id)=f.setup_reply(&setup).await;
                task.await.unwrap().unwrap();f.video_frame(&mut peer,id).await;
            } else {task.await.unwrap().unwrap();assert_eq!(f.session.params.pipeline.lock().video_stream,"WAIT_OWNERSHIP");}
            assert!(f.session.params.pipeline.lock().audio_ready);
            assert!(tokio::time::timeout(Duration::from_millis(30),f.car.read(&mut [0])).await.is_err());
        }
    }
    #[tokio::test]
    async fn mercedes_screen_retry_uses_the_same_absolute_session_uri() {
        let mut f = Fixture::new(Modes::initial()).await;
        let session = Arc::get_mut(&mut f.session).unwrap();
        session.params.mbux_media_compat = true;
        session.control.set_session_uri(crate::rtsp_uri::SessionUri::new("127.0.0.1", 7).unwrap()).unwrap();
        for _ in 0..2 {
            let task = f.reconcile();
            f.modes_reply(1).await;
            let setup = read(&mut f.car).await;
            assert_eq!(setup.first_line, "SETUP rtsp://127.0.0.1/7 RTSP/1.0");
            reply(&mut f.car, &setup, 400, &[]).await;
            let teardown = read(&mut f.car).await;
            assert_eq!(teardown.first_line, "TEARDOWN rtsp://127.0.0.1/7 RTSP/1.0");
            reply(&mut f.car, &teardown, 200, &[]).await;
            assert!(task.await.unwrap().is_err());
        }
    }

    #[tokio::test]
    async fn rejected_setup_cleans_video_only_and_next_ui_can_retry() {
        let mut f=Fixture::new(Modes::initial()).await;
        let task=f.reconcile();f.modes_reply(1).await;let setup=read(&mut f.car).await;
        reply(&mut f.car,&setup,500,&[]).await;f.teardown_reply().await;
        assert!(task.await.unwrap().is_err());assert!(f.session.params.pipeline.lock().audio_ready);
        let task=f.reconcile();f.modes_reply(1).await;let setup=read(&mut f.car).await;
        let (mut peer,id)=f.setup_reply(&setup).await;task.await.unwrap().unwrap();f.video_frame(&mut peer,id).await;
    }
    #[tokio::test]
    async fn active_sender_does_not_resume_old_grant_after_fast_borrow_and_return() {
        let mut f=Fixture::new(Modes::initial()).await;
        let task=f.reconcile();f.modes_reply(1).await;let setup=read(&mut f.car).await;
        let (mut peer,id)=f.setup_reply(&setup).await;task.await.unwrap().unwrap();
        f.video_frame(&mut peer,id).await;
        let requested = AtomicBool::new(true);
        assert_eq!(crate::cluster_screen::active_main_connection(&f.session,&requested), Some(id));
        f.update(|m|{borrow(m,100);m.request_ui();});
        assert_eq!(crate::cluster_screen::active_main_connection(&f.session,&requested), None);
        // The dispatcher can see borrow+return faster than lifecycle cleanup runs. The old
        // active sender must still stop; merely seeing phone_owned=true again is insufficient.
        f.source.send(SourceEvent::h264(3000, vec![0,0,0,1,0x41,3])).unwrap();
        assert!(tokio::time::timeout(Duration::from_millis(100),async {
            loop {
                let mut header=[0;128];peer.read_exact(&mut header).await.unwrap();
                let mut body=vec![0;u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];peer.read_exact(&mut body).await.unwrap();
                if header[4]==0 {break;}
            }
        }).await.is_err());
        let task=f.reconcile();f.modes_reply(1).await;f.teardown_reply().await;
        let setup=read(&mut f.car).await;let (mut peer,new_id)=f.setup_reply(&setup).await;
        task.await.unwrap().unwrap();assert_ne!(id,new_id);f.video_frame(&mut peer,new_id).await;
    }

    #[tokio::test]
    async fn cadillac_handoff_needs_frame_and_healthy_wifi_and_rechecks_at_write() {
        use crate::wifi_iap2::{feedback, tests::{OUTPUT_TEST_LOCK, set_handoff_session, reach_handoff_barrier}};
        let _guard = OUTPUT_TEST_LOCK.lock();
        for case in ["wifi_first", "screen_first", "feedback_last", "reconnect", "call"] {
            let mut f = Fixture::new(Modes::initial()).await;
            let (written, first_frame) = tokio::sync::watch::channel(None);
            let session = Arc::get_mut(&mut f.session).unwrap();
            session.params.cadillac_bluetooth_handoff = true;
            session.wifi_iap_id = 923;
            session.first_frame_written = Some(crate::screen_session::MainFrameSignal { modes: f.modes.clone(), written });
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let socket = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let (_peer, _) = listener.accept().await.unwrap();
            let (r, w) = socket.into_split();
            let (event, _rx) = session.control.spawn_event(r, w, None, Arc::new(|_, _| {}));
            let task = f.reconcile();
            f.modes_reply(1).await;
            let setup = read(&mut f.car).await;
            let (mut video, id) = f.setup_reply(&setup).await;
            task.await.unwrap().unwrap();
            set_handoff_session(923);
            if case != "screen_first" { reach_handoff_barrier(923); }
            if case != "feedback_last" { feedback(923, true); }
            let session = f.session.clone();
            let control = session.control.clone();
            let before = control.last_cseq_for_test();
            let writer = control.hold_writer_for_test().await;
            let handoff = tokio::spawn(async move {
                crate::airplay::cadillac_handoff_after_screen(&session, first_frame, Arc::new(Notify::new()), &event).await
            });
            tokio::task::yield_now().await;
            assert_eq!(before, control.last_cseq_for_test());
            f.video_frame(&mut video, id).await;
            if matches!(case, "screen_first" | "feedback_last") {
                tokio::time::sleep(Duration::from_millis(35)).await;
                assert_eq!(before, control.last_cseq_for_test(), "queued too early: {case}");
                if case == "screen_first" { reach_handoff_barrier(923); } else { feedback(923, true); }
            }
            tokio::time::timeout(Duration::from_secs(2), async {
                while control.last_cseq_for_test() == before { tokio::task::yield_now().await; }
            }).await.unwrap();
            if case == "reconnect" { set_handoff_session(924); reach_handoff_barrier(924); feedback(924, true); }
            if case == "call" { f.update(|m| m.set_phone_entity(2)); }
            drop(writer);
            if matches!(case, "wifi_first" | "screen_first" | "feedback_last") {
                let request = read(&mut f.car).await;
                let command = bplist::parse(&request.body).unwrap();
                assert_eq!(command.get("type").and_then(Value::as_str), Some("disableBluetooth"));
                assert_eq!(command.get("params").unwrap().get("deviceID").and_then(Value::as_str), Some("test"));
                reply(&mut f.car, &request, if case == "wifi_first" { 200 } else { 503 }, &[]).await;
            }
            tokio::time::timeout(Duration::from_secs(2), handoff).await.unwrap().unwrap();
            assert!(matches!(f.car.try_read(&mut [0]), Err(err) if err.kind() == std::io::ErrorKind::WouldBlock));
            assert!(control.session_is_live());
            set_handoff_session(0);
        }
    }

    pub(crate) fn m2pro_take() -> Value {
        Value::dict(vec![("resources", Value::array(vec![Value::dict(vec![
            ("resourceID", Value::int(1)), ("transferType", Value::int(1)),
            ("transferPriority", Value::int(500)), ("takeConstraint", Value::int(1000)),
            ("borrowConstraint", Value::int(1000)),
        ])]))])
    }

    pub(crate) fn m2pro_modes(verified: bool) -> Modes {
        let mut m = Modes::from_info(&Value::dict(vec![("modes", m2pro_take())]), false, true);
        m.prepare_m2pro_video(verified);
        m
    }

    #[test]
    fn m2pro_video_needs_verified_endpoint_and_initial_never_take_and_borrow() {
        let mut ordinary = startup_screen_modes(1000); // borrow still permitted
        ordinary.prepare_m2pro_video(true);
        let mut camera = m2pro_modes(false);
        borrow(&mut camera, 1000);
        camera.prepare_m2pro_video(true);
        for mut m in [m2pro_modes(false), ordinary, camera] {
            assert!(!m.begin_main_setup(m.screen_grant_generation()));
            assert!(!m.accept_m2pro_keyframe_request(std::time::Instant::now()));
            assert!(!m.main_video_allowed());
        }
        let mut m = m2pro_modes(true);
        assert!(!m.accept_m2pro_keyframe_request(std::time::Instant::now()));
        assert!(m.begin_main_setup(0));
        assert!(m.accept_m2pro_keyframe_request(std::time::Instant::now()));
        assert!(m.can_write_main(0));
        assert!(m.begin_main_setup(0)); // a replacement transport needs a new request
        assert!(!m.can_write_main(0));
        borrow(&mut m, 1000);
        assert!(!m.can_open_main(m.screen_grant_generation()));
        assert!(!m.accept_m2pro_keyframe_request(std::time::Instant::now()));
    }

    #[tokio::test]
    async fn m2pro_take_during_setup_cancels_probe_and_late_force_cannot_restore_it() {
        let mut f = Fixture::new(m2pro_modes(true)).await;
        Arc::get_mut(&mut f.session).unwrap().params.m2pro_bluetooth_handoff = true;
        let task = f.reconcile();
        f.modes_reply(2).await;
        let setup = read(&mut f.car).await;
        let queued_request = std::time::Instant::now();
        f.update(|m| assert!(m.change(&m2pro_take())));
        f.session.on_main_keyframe_request(&f.modes, queued_request);
        let (mut peer, _) = f.setup_reply(&setup).await;
        f.teardown_reply().await;
        f.modes_reply(2).await;
        task.await.unwrap().unwrap();
        assert_eq!(peer.read(&mut [0]).await.unwrap(), 0);
        f.session.on_main_keyframe_request(&f.modes, std::time::Instant::now());
        assert!(!f.session.owned.load(Ordering::Acquire));
        assert_eq!(f.session.params.pipeline.lock().video_stream, "WAIT_OWNERSHIP");
    }

    #[tokio::test]
    async fn m2pro_waits_for_main_keyframe_then_writes_idr_until_identical_receiver_take() {
        let mut f = Fixture::new(m2pro_modes(true)).await;
        let (written, mut frames) = tokio::sync::watch::channel(None);
        let session = Arc::get_mut(&mut f.session).unwrap();
        session.params.m2pro_bluetooth_handoff = true;
        session.first_frame_written = Some(crate::screen_session::MainFrameSignal {
            modes: f.modes.clone(), written,
        });
        let task = f.reconcile();
        f.modes_reply(2).await;
        let setup = read(&mut f.car).await;
        let (mut video, id) = f.setup_reply(&setup).await;
        task.await.unwrap().unwrap();
        f.session.on_main_keyframe_request(&f.modes, std::time::Instant::now() - Duration::from_secs(60));
        assert!(!f.session.owned.load(Ordering::Acquire));
        assert!(!f.modes.lock().can_write_main(0));
        // The producer may already be running. Its early IDR must not become the
        // handoff frame, even if a keepalive is written on this socket.
        f.source.send(SourceEvent::h264(1000, vec![0,0,0,1,0x67,0x42,0,0x1f,0,0,0,1,0x68,1,0,0,0,1,0x65,99])).unwrap();
        assert!(tokio::time::timeout(Duration::from_millis(50), frames.changed()).await.is_err());
        assert!(frames.borrow().is_none());
        f.session.on_main_keyframe_request(&f.modes, std::time::Instant::now());
        f.session.on_main_keyframe_request(&f.modes, std::time::Instant::now());
        assert!(!f.modes.lock().can_restore_screen(0)); // no implicit HID or auxiliary display grant
        let task = f.reconcile();
        f.modes_reply(2).await;
        task.await.unwrap().unwrap();
        f.video_frame(&mut video, id).await;
        tokio::time::timeout(Duration::from_secs(2), frames.changed()).await.unwrap().unwrap();
        let frame = frames.borrow().unwrap();
        assert_eq!(frame.connection_id, id);
        assert_eq!(f.session.with_current_main_frame(frame, || true), Some(true));
        verify_followup_frame(&f, &mut video, id, 42).await;
        f.update(|m| assert!(m.change(&m2pro_take())));
        f.session.on_main_keyframe_request(&f.modes, std::time::Instant::now());
        assert!(!f.session.owned.load(Ordering::Acquire));
        assert_eq!(f.session.with_current_main_frame(frame, || true), None);
        let task = f.reconcile();
        f.modes_reply(2).await;
        f.teardown_reply().await;
        task.await.unwrap().unwrap();
        let pipeline = f.session.params.pipeline.lock();
        assert_eq!(pipeline.screen_rebuilds, 0);
        assert_eq!(pipeline.video_stream, "WAIT_OWNERSHIP");
        assert!(pipeline.video_tcp.is_none());
    }

    pub(crate) fn m2pro_release(m: &mut Modes, ids: &[i64]) {
        let entries = ids.iter().map(|id| Value::dict(vec![
            ("resourceID", Value::int(*id)), ("transferType", Value::int(2)),
        ])).collect();
        let command = Value::dict(vec![("type", Value::str("changeModes")),
            ("params", Value::dict(vec![("resources", Value::array(entries))]))]);
        let ack = m.response(&command, &std::sync::atomic::AtomicU64::new(0)).unwrap();
        assert_eq!(bplist::parse(&ack.body).unwrap().get("status").and_then(Value::as_int), Some(0));
    }

    async fn m2pro_initial_handoff(during_setup: bool) -> (Fixture, TcpStream, u64, tokio::task::JoinHandle<()>) {
        let mut f = Fixture::new(m2pro_modes(true)).await;
        let (written, frames) = tokio::sync::watch::channel(None);
        let session = Arc::get_mut(&mut f.session).unwrap();
        session.params.m2pro_bluetooth_handoff = true;
        session.m2pro_first_request = Some(tokio::sync::watch::channel(Default::default()).0);
        session.first_frame_written = Some(crate::screen_session::MainFrameSignal {
            modes: f.modes.clone(), written,
        });
        {
            let mut p = session.params.pipeline.lock();
            p.m2pro_verified = true;
            p.control_trace_id = Some(session.control.trace_id());
        }
        let task = f.reconcile();
        f.modes_reply(2).await;
        let setup = read(&mut f.car).await;
        // The event channel may be faster than the SETUP 200 on the control channel.
        if during_setup {
            assert!(f.session.on_main_keyframe_request(&f.modes, std::time::Instant::now()));
            assert!(f.session.on_main_keyframe_request(&f.modes, std::time::Instant::now()));
            assert!(!f.session.owned.load(Ordering::Acquire), "premature M2PRO video");
        }
        let session = f.session.clone();
        let handoff = tokio::spawn(async move {
            crate::airplay::m2pro_handoff_after_screen(&session, "test", frames, &|write| Some(write())).await;
        });
        let (video, id) = f.setup_reply(&setup).await;
        task.await.unwrap().unwrap();
        (f, video, id, handoff)
    }

    async fn replace_probe(f: &mut Fixture, old: u64) -> (TcpStream, u64) {
        assert!(!f.modes.lock().can_write_main(0));
        let task = f.reconcile();
        f.modes_reply(1).await;
        f.teardown_reply().await;
        let setup = read(&mut f.car).await;
        let (video, id) = f.setup_reply(&setup).await;
        task.await.unwrap().unwrap();
        assert_ne!(old, id);
        assert_eq!(f.session.params.pipeline.lock().screen_rebuilds, 1);
        (video, id)
    }

    #[tokio::test]
    async fn m2pro_initial_untake_before_ack_replaces_only_the_probe_once() {
        let (mut f, mut video, id, handoff) = m2pro_initial_handoff(true).await;
        let cmd = read(&mut f.car).await;
        assert_eq!(bplist::parse(&cmd.body).unwrap().get("type").and_then(Value::as_str), Some("disableBluetooth"));
        f.session.on_main_keyframe_request(&f.modes, std::time::Instant::now());
        assert!(!f.modes.lock().can_write_main(0));
        f.source.send(SourceEvent::h264(1000, vec![0,0,0,1,0x67,0x42,0,0x1f,0,0,0,1,0x68,1,0,0,0,1,0x65,99])).unwrap();
        f.update(|m| m2pro_release(m, &[1]));
        reply(&mut f.car, &cmd, 200, &[]).await;
        tokio::time::timeout(Duration::from_secs(1), handoff).await.unwrap().unwrap();
        let (mut next, new_id) = replace_probe(&mut f, id).await;
        assert_eq!(video.read(&mut [0;1]).await.unwrap(), 0);
        f.video_frame(&mut next, new_id).await;
        f.update(|m| m.request_ui());
        let task = f.reconcile();
        f.modes_reply(1).await;
        task.await.unwrap().unwrap();
        verify_followup_frame(&f, &mut next, new_id, 42).await;
        assert_eq!(f.session.params.pipeline.lock().screen_rebuilds, 1);
    }

    #[tokio::test]
    async fn m2pro_initial_untake_rejects_cached_and_delayed_carwith_idrs() {
        use crate::video_format::FrameOrigin;
        let (mut f, _old, id, handoff) = m2pro_initial_handoff(false).await;
        f.session.params.pipeline.lock().screen_source = Some(std::sync::Weak::new());
        assert!(f.session.on_main_keyframe_request(&f.modes, std::time::Instant::now()));
        let cmd = read(&mut f.car).await;
        reply(&mut f.car, &cmd, 200, &[]).await;
        f.update(|m| m2pro_release(m, &[1]));
        let (mut video, id) = replace_probe(&mut f, id).await;
        let fresh = crate::timing::monotonic_nanos() / 1_000;
        // All three arrive in the pump FIFO after Untake. The first is cached,
        // the next was read before the grant and the last is actually new.
        for (pts, origin, tag) in [(fresh, FrameOrigin::Cached, 6), (1, FrameOrigin::Live, 7), (fresh, FrameOrigin::Live, 8)] {
            f.source.send(SourceEvent::VideoFrameTagged {
                pts_us: pts, data: vec![0,0,1,0x67,0x42,0,0x1f,0,0,1,0x68,1,0,0,1,0x65,tag],
                codec: crate::video_format::VideoCodec::H264, origin, projection_trace: 0, source_at: None,
            }).unwrap();
        }
        next_m2pro_record(&mut video, 1, id, 0).await;
        assert_eq!(next_m2pro_record(&mut video, 0, id, 0).await, [0,0,0,2,0x65,8]);
        // A delayed encoder output can follow the first fresh picture.
        for (pts_us, tag) in [(2, 9), (fresh + 1, 10)] {
            f.source.send(SourceEvent::VideoFrameTagged {
                pts_us, data: vec![0,0,1,0x65,tag],
                codec: crate::video_format::VideoCodec::H264, origin: FrameOrigin::Live, projection_trace: 0, source_at: None,
            }).unwrap();
        }
        assert_eq!(next_m2pro_record(&mut video, 0, id, 1).await, [0,0,0,2,0x65,10]);
        tokio::time::timeout(Duration::from_secs(1), handoff).await.unwrap().unwrap();
    }

    #[tokio::test]
    async fn m2pro_initial_encoder_sync_needs_fresh_input_and_the_same_grant() {
        use crate::video_format::FrameOrigin;
        let mut f = Fixture::new(m2pro_modes(true)).await;
        let session = f.session.clone();
        let (mut sender, (_video, _)) = tokio::join!(async { session.open().await.unwrap() }, async {
            let setup = read(&mut f.car).await;
            f.setup_reply(&setup).await
        });
        sender.set_resource_grant(f.modes.clone(), 0, true);
        f.update(|m| {
            assert!(m.begin_main_setup(0));
            assert!(m.defer_m2pro_video(std::time::Instant::now()));
        });
        let early = tokio::time::Instant::now() - Duration::from_millis(1);
        f.update(|m| m2pro_release(m, &[1]));
        let fresh = tokio::time::Instant::now();
        assert_eq!(sender.fresh_return_grant(Some(early), 100, FrameOrigin::Live), None);
        assert_eq!(sender.fresh_return_grant(Some(fresh), 100, FrameOrigin::Cached), None);
        assert_eq!(sender.fresh_return_grant(Some(fresh), 100, FrameOrigin::Live),
            Some(f.modes.lock().screen_grant_generation()));
        f.update(|m| assert!(m.change(&m2pro_take())));
        assert_eq!(sender.fresh_return_grant(Some(fresh), 100, FrameOrigin::Live), None);
    }

    #[tokio::test]
    async fn m2pro_initial_timeout_preview_cannot_cross_replacement() {
        let (mut f, mut video, id, handoff) = m2pro_initial_handoff(true).await;
        let cmd = read(&mut f.car).await;
        reply(&mut f.car, &cmd, 200, &[]).await;
        tokio::time::timeout(Duration::from_secs(2), handoff).await.unwrap().unwrap();
        f.video_frame(&mut video, id).await;
        f.update(|m| m2pro_release(m, &[1]));
        let (mut next, new_id) = replace_probe(&mut f, id).await;
        f.video_frame(&mut next, new_id).await;
    }

    #[tokio::test]
    async fn m2pro_initial_timeout_rejects_the_old_gop_before_untake() {
        use crate::video_format::FrameOrigin;
        let (f, mut video, id, handoff) = m2pro_initial_handoff(true).await;
        f.session.params.pipeline.lock().screen_source = Some(std::sync::Weak::new());
        let before = crate::timing::monotonic_nanos() / 1_000;
        tokio::time::timeout(Duration::from_secs(2), handoff).await.unwrap().unwrap();
        assert!(!f.modes.lock().screen_owned());
        let now = crate::timing::monotonic_nanos() / 1_000;
        for (pts_us, origin, tag) in [(now, FrameOrigin::Cached, 5), (before, FrameOrigin::Live, 6), (now, FrameOrigin::Live, 7)] {
            f.source.send(SourceEvent::VideoFrameTagged {
                pts_us, data: vec![0,0,1,0x67,0x42,0,0x1f,0,0,1,0x68,1,0,0,1,0x65,tag],
                codec: crate::video_format::VideoCodec::H264, origin, projection_trace: 0, source_at: None,
            }).unwrap();
        }
        next_m2pro_record(&mut video, 1, id, 0).await;
        assert_eq!(next_m2pro_record(&mut video, 0, id, 0).await, [0,0,0,2,0x65,7]);
    }

    #[tokio::test]
    async fn m2pro_initial_untake_before_force_dispatch_or_first_temporary_picture_fences_old_frames() {
        for expired in [false, true] {
            let (mut f, _old, id, handoff) = m2pro_initial_handoff(false).await;
            let received = std::time::Instant::now();
            if expired {
                assert!(f.session.on_main_keyframe_request(&f.modes, received));
                let cmd = read(&mut f.car).await;
                reply(&mut f.car, &cmd, 200, &[]).await;
                tokio::time::timeout(Duration::from_secs(1), handoff).await.unwrap().unwrap();
                assert!(f.modes.lock().can_write_main(0));
            } else {
                handoff.abort();
            }
            f.update(|m| m2pro_release(m, &[1]));
            assert!(f.modes.lock().m2pro_return.is_some());
            assert!(f.session.on_main_keyframe_request(&f.modes, received));
            f.source.send(SourceEvent::VideoFrameTagged {
                pts_us: 1000, data: vec![0,0,1,0x67,0x42,0,0x1f,0,0,1,0x68,1,0,0,1,0x65,99],
                codec: crate::video_format::VideoCodec::H264, origin: crate::video_format::FrameOrigin::Cached,
                projection_trace: 0, source_at: None,
            }).unwrap();
            let (mut video, id) = replace_probe(&mut f, id).await;
            f.video_frame(&mut video, id).await;
        }
    }

    #[tokio::test]
    async fn m2pro_initial_live_idr_retires_queued_reset_but_preview_does_not() {
        use crate::video_format::FrameOrigin;
        let mut f = Fixture::new(m2pro_modes(true)).await;
        let session = f.session.clone();
        let control = session.control.trace_id();
        let p = &session.params.pipeline;
        p.lock().control_trace_id = Some(control);
        p.lock().screen_source = Some(std::sync::Weak::new());
        let (mut sender, (_video, _)) = tokio::join!(async { session.open().await.unwrap() }, async {
            let setup = read(&mut f.car).await;
            f.setup_reply(&setup).await
        });
        sender.set_resource_grant(f.modes.clone(), 0, true);
        sender.activate_keyframe_trace();
        f.update(|m| {
            assert!(m.begin_main_setup(0));
            assert!(m.accept_m2pro_keyframe_request(std::time::Instant::now()));
        });
        session.owned.store(true, Ordering::Release);
        let idr = [0,0,1,0x67,0x42,0,0x1f,0,0,1,0x68,1,0,0,1,0x65,9];
        assert!(sender.send_external_video_while(&idr, 500, FrameOrigin::Live, &|write| Some(write())).await.unwrap());
        f.update(|m| m2pro_release(m, &[1]));
        assert!(f.modes.lock().m2pro_return.is_none(), "do not restart an active preview");
        let trace = crate::screen::installed_trace(&p.lock(), control).unwrap();
        let reset = trace.reset_token();
        assert!(crate::screen::request_return_sync(p, control, "forceKeyFrame", Some(&reset)));
        assert!(sender.send_m2pro_preview(&idr, 1000, &|write| Some(write())).await.unwrap());
        assert!(reset.valid());
        assert!(sender.send_external_video_while(&idr, 2000, FrameOrigin::Live, &|write| Some(write())).await.unwrap());
        assert!(!reset.valid(), "cooldown must not send a redundant RESET after the live IDR");
        assert!(trace.reset_token().valid());
    }

    #[tokio::test]
    async fn m2pro_initial_handoff_does_not_wait_for_unrelated_modes_feedback() {
        let (mut f, mut video, id, handoff) = m2pro_initial_handoff(false).await;
        let feedback = f.reconcile();
        let pending = read(&mut f.car).await;
        assert!(f.session.on_main_keyframe_request(&f.modes, std::time::Instant::now()));
        tokio::time::timeout(Duration::from_secs(1), async {
            while !f.modes.lock().can_write_main(0) { tokio::task::yield_now().await; }
        }).await.expect("mode feedback must not hold the 300 ms fallback");
        reply(&mut f.car, &pending, 200, &[]).await;
        feedback.await.unwrap().unwrap();
        f.video_frame(&mut video, id).await;
        handoff.abort();
    }

    #[tokio::test]
    async fn m2pro_initial_feedback_rejection_keeps_live_transport_and_first_frame() {
        let (mut f, mut video, id, handoff) = m2pro_initial_handoff(false).await;
        let feedback = f.reconcile();
        let pending = read(&mut f.car).await;
        reply(&mut f.car, &pending, 200, &bplist::encode(&Value::dict(vec![("status", Value::int(1))]))).await;
        feedback.await.unwrap().unwrap();
        assert!(f.session.on_main_keyframe_request(&f.modes, std::time::Instant::now()));
        let cmd = read(&mut f.car).await;
        reply(&mut f.car, &cmd, 200, &[]).await;
        tokio::time::timeout(Duration::from_secs(1), handoff).await.unwrap().unwrap();
        f.video_frame(&mut video, id).await;
        let retry = f.reconcile();
        f.modes_reply(2).await;
        retry.await.unwrap().unwrap();
        assert_eq!(f.session.params.pipeline.lock().screen_rebuilds, 0);
    }

    #[tokio::test]
    async fn m2pro_initial_silent_receiver_falls_back_once_even_if_ack_is_late() {
        let (mut f, mut video, id, handoff) = m2pro_initial_handoff(false).await;
        assert!(f.session.on_main_keyframe_request(&f.modes, std::time::Instant::now()));
        let cmd = read(&mut f.car).await;
        assert_eq!(bplist::parse(&cmd.body).unwrap().get("type").and_then(Value::as_str), Some("disableBluetooth"));
        assert!(!f.modes.lock().can_write_main(0));
        tokio::time::timeout(Duration::from_secs(1), handoff).await.unwrap().unwrap();
        assert!(!f.modes.lock().screen_owned());
        assert!(f.modes.lock().can_write_main(0));
        f.video_frame(&mut video, id).await;
        reply(&mut f.car, &cmd, 200, &[]).await;
        f.update(|m| m2pro_release(m, &[1]));
        let (mut next, new_id) = replace_probe(&mut f, id).await;
        f.video_frame(&mut next, new_id).await;
    }

    #[tokio::test]
    async fn m2pro_initial_timeout_cannot_revive_a_revoked_or_failed_transport() {
        for lost in ["take", "shutdown", "tcp"] {
            let (mut f, _video, _, handoff) = m2pro_initial_handoff(true).await;
            let cmd = read(&mut f.car).await;
            reply(&mut f.car, &cmd, 200, &[]).await;
            match lost {
                "take" => f.update(|m| assert!(m.change(&m2pro_take()))),
                "shutdown" => f.session.shutdown.request(false),
                _ => f.session.params.pipeline.lock().video_stream = "FAILED".into(),
            }
            tokio::time::timeout(Duration::from_secs(1), handoff).await.unwrap().unwrap();
            assert!(!f.session.owned.load(Ordering::Acquire), "stale timeout after {lost}");
            assert!(!f.modes.lock().can_write_main(0));
        }
    }

    #[tokio::test]
    async fn m2pro_initial_blocked_writer_withdraws_early_command_then_uses_first_frame_once() {
        let (mut f, mut video, id, handoff) = m2pro_initial_handoff(false).await;
        let control = f.session.control.clone();
        let writer = control.hold_writer_for_test().await;
        assert!(f.session.on_main_keyframe_request(&f.modes, std::time::Instant::now()));
        tokio::time::timeout(Duration::from_secs(1), async {
            while !f.session.owned.load(Ordering::Acquire) {
                tokio::time::sleep(Duration::from_millis(5)).await;
            }
        }).await.unwrap();
        drop(writer);
        assert!(tokio::time::timeout(Duration::from_millis(40), f.car.read(&mut [0])).await.is_err());
        f.video_frame(&mut video, id).await;
        let cmd = read(&mut f.car).await;
        assert_eq!(bplist::parse(&cmd.body).unwrap().get("type").and_then(Value::as_str), Some("disableBluetooth"));
        reply(&mut f.car, &cmd, 200, &[]).await;
        tokio::time::timeout(Duration::from_secs(1), handoff).await.unwrap().unwrap();
    }

    #[tokio::test]
    async fn m2pro_without_verified_handoff_keeps_socket_id_and_cipher_until_real_take() {
        // #326: initial receiver ownership of both resources, audio disabled.
        let mut modes = m2pro_modes(true);
        assert!(modes.change(&Value::dict(vec![("resources", Value::array(vec![Value::dict(vec![
            ("resourceID", Value::int(2)), ("transferType", Value::int(1)),
            ("transferPriority", Value::int(500)), ("takeConstraint", Value::int(100)),
            ("borrowConstraint", Value::int(100)),
        ])]))])));
        let mut f = Fixture::new(modes).await;
        let (written, frames) = tokio::sync::watch::channel(None);
        let session = Arc::get_mut(&mut f.session).unwrap();
        session.params.m2pro_bluetooth_handoff = true;
        session.first_frame_written = Some(crate::screen_session::MainFrameSignal {
            modes: f.modes.clone(), written,
        });
        let task = f.reconcile();
        f.modes_reply_with_audio(2, 2).await;
        let setup = read(&mut f.car).await;
        let (mut video, id) = f.setup_reply(&setup).await;
        task.await.unwrap().unwrap();
        f.session.on_main_keyframe_request(&f.modes, std::time::Instant::now());
        assert!(!f.modes.lock().owns_main_transport(0));
        f.video_frame(&mut video, id).await;
        let session = f.session.clone();
        tokio::time::timeout(Duration::from_secs(2), async {
            tokio::join!(crate::airplay::m2pro_handoff_after_screen(
                &session, "test", frames, &|write| Some(write())), async {
                let command = read(&mut f.car).await;
                assert_eq!(bplist::parse(&command.body).unwrap().get("type").and_then(Value::as_str),
                    Some("disableBluetooth"));
                // The event can precede the control reply by a few milliseconds.
                f.update(|m| m2pro_release(m, &[1, 2]));
                reply(&mut f.car, &command, 200, &[]).await;
            });
        }).await.unwrap();
        for repeat in [false, true] {
            if repeat { f.update(|m| { m.request_ui(); m2pro_release(m, &[1]); }); }
            let task = f.reconcile();
            f.modes_reply_with_audio(1, 0).await;
            tokio::time::timeout(Duration::from_secs(1), task).await.unwrap().unwrap().unwrap();
            let m = f.modes.lock();
            assert!(m.owns_main_transport(0));
            assert!(!m.can_restore_screen(0));
            assert!(m.can_restore_screen(m.screen_grant_generation()));
        }
        // The very next P frame must decrypt with the original key and nonce 1.
        verify_followup_frame(&f, &mut video, id, 0x43).await;
        assert_eq!(f.session.params.pipeline.lock().screen_rebuilds, 0);
        f.update(|m| assert!(m.change(&m2pro_take())));
        assert!(!f.modes.lock().can_write_main(0));
        let task = f.reconcile();
        f.modes_reply_with_audio(2, 0).await;
        f.teardown_reply().await;
        task.await.unwrap().unwrap();
        f.update(|m| m2pro_release(m, &[1]));
        assert!(!f.modes.lock().can_open_main(0));
        let task = f.reconcile();
        f.modes_reply_with_audio(1, 0).await;
        let setup = read(&mut f.car).await;
        let (_replacement, new_id) = f.setup_reply(&setup).await;
        task.await.unwrap().unwrap();
        assert_ne!(new_id, id);
    }

    async fn m2pro_preview_fixture() -> (Fixture, TcpStream, u64) {
        let mut f = Fixture::new(m2pro_modes(true)).await;
        let session = Arc::get_mut(&mut f.session).unwrap();
        session.params.m2pro_bluetooth_handoff = true;
        {
            let mut p = session.params.pipeline.lock();
            p.m2pro_verified = true;
            p.control_trace_id = Some(session.control.trace_id());
        }
        let task = f.reconcile();
        f.modes_reply(2).await;
        let setup = read(&mut f.car).await;
        let (mut video, id) = f.setup_reply(&setup).await;
        task.await.unwrap().unwrap();
        f.session.on_main_keyframe_request(&f.modes, std::time::Instant::now());
        f.video_frame(&mut video, id).await;
        (f, video, id)
    }

    async fn next_m2pro_record(video: &mut TcpStream, opcode: u8, id: u64, nonce: u64) -> Vec<u8> {
        tokio::time::timeout(Duration::from_millis(500), async {
            loop {
                let mut header = [0;128];
                video.read_exact(&mut header).await.unwrap();
                let mut body = vec![0; u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
                video.read_exact(&mut body).await.unwrap();
                if matches!(header[4], 2 | 5) { continue; }
                assert_eq!(header[4], opcode);
                if opcode == 1 {
                    assert_eq!(header[6], 4);
                    return body;
                }
                return crate::crypto::chacha_open(&crate::airplay::stream_key(&[9;32], id),
                    &crate::crypto::nonce64(nonce), &body, &header).unwrap();
            }
        }).await.expect("requestUI recovery must not depend on another source frame")
    }

    #[tokio::test]
    async fn m2pro_promoted_request_replays_once_on_idle_socket_then_waits_for_live_sync() {
        let (f, mut video, id) = m2pro_preview_fixture().await;
        let pipeline = &f.session.params.pipeline;
        let request = |promoted| crate::screen::observe_request_ui(pipeline, f.session.control.trace_id(), false, promoted, None);
        verify_followup_frame(&f, &mut video, id, 42).await;
        assert!(request(false));
        f.update(|m| m2pro_release(m, &[1]));
        assert!(f.modes.lock().owns_main_transport(0));
        assert!(request(true));
        assert!(!request(true));
        assert_eq!(next_m2pro_record(&mut video, 1, id, 0).await,
            crate::screen::build_avcc(&[0x67,0x42,0,0x1f], &[0x68,1]));
        assert_eq!(next_m2pro_record(&mut video, 0, id, 2).await, [0,0,0,2,0x65,2]);
        assert!(!request(true));
        for (pts_us, kind, marker) in [(40_000,0x41,3), (50_000,0x65,4), (60_000,0x41,5)] {
            f.source.send(SourceEvent::h264(pts_us, vec![0,0,0,1,kind,marker])).unwrap();
        }
        assert_eq!(next_m2pro_record(&mut video, 0, id, 3).await, [0,0,0,2,0x65,4]);
        assert_eq!(next_m2pro_record(&mut video, 0, id, 4).await, [0,0,0,2,0x41,5]);
        let p = pipeline.lock();
        assert_eq!(p.video_frames_written, 5);
        assert_eq!(p.screen_rebuilds, 0);
        assert_eq!(p.main_video_connection.as_ref().unwrap().id, id);
    }

    #[tokio::test]
    async fn m2pro_live_delta_after_untake_retires_the_temporary_preview() {
        let (f, mut video, id) = m2pro_preview_fixture().await;
        f.update(|m| m2pro_release(m, &[1]));
        // Observe the newer picture on the same socket before requesting UI.
        verify_followup_frame(&f, &mut video, id, 42).await;
        let pipeline = &f.session.params.pipeline;
        let request = || crate::screen::observe_request_ui(pipeline, f.session.control.trace_id(), false, true, None);
        assert!(request());
        assert!(!request());
        let mut byte = [0];
        assert!(tokio::time::timeout(Duration::from_millis(80), video.peek(&mut byte)).await.is_err());
        for (pts_us, kind, marker) in [(40_000,0x41,3), (50_000,0x65,4), (60_000,0x41,5)] {
            f.source.send(SourceEvent::h264(pts_us, vec![0,0,0,1,kind,marker])).unwrap();
        }
        assert_eq!(next_m2pro_record(&mut video, 1, id, 0).await,
            crate::screen::build_avcc(&[0x67,0x42,0,0x1f], &[0x68,1]));
        assert_eq!(next_m2pro_record(&mut video, 0, id, 2).await, [0,0,0,2,0x65,4]);
        assert_eq!(next_m2pro_record(&mut video, 0, id, 3).await, [0,0,0,2,0x41,5]);
        assert_eq!(pipeline.lock().screen_rebuilds, 0);
    }

    #[tokio::test]
    async fn m2pro_expired_preview_falls_back_to_fresh_config_and_idr() {
        let (f, mut video, id) = m2pro_preview_fixture().await;
        tokio::time::pause();
        tokio::time::advance(Duration::from_secs(3)).await;
        tokio::time::resume();
        f.update(|m| m2pro_release(m, &[1]));
        let pipeline = &f.session.params.pipeline;
        assert!(crate::screen::observe_request_ui(pipeline, f.session.control.trace_id(), false, true, None));
        tokio::time::sleep(Duration::from_millis(80)).await;
        f.source.send(SourceEvent::h264(100_000, vec![0,0,0,1,0x65,7])).unwrap();
        next_m2pro_record(&mut video, 1, id, 0).await;
        assert_eq!(next_m2pro_record(&mut video, 0, id, 1).await, [0,0,0,2,0x65,7]);
    }

    #[tokio::test]
    async fn m2pro_request_does_not_replay_across_source_reset_or_screen_take() {
        for take in [false, true] {
            let (f, mut video, id) = m2pro_preview_fixture().await;
            f.update(|m| m2pro_release(m, &[1]));
            let pipeline = &f.session.params.pipeline;
            if !take { f.source.send(SourceEvent::ResetVideoSource(1)).unwrap(); }
            assert!(crate::screen::observe_request_ui(pipeline, f.session.control.trace_id(), false, true, None));
            if take { f.update(|m| assert!(m.change(&m2pro_take()))); }
            let mut byte = [0];
            assert!(tokio::time::timeout(Duration::from_millis(80), video.read(&mut byte)).await.is_err());
            if !take {
                pipeline.lock().external_video_epoch = 1;
                f.source.send(SourceEvent::h264(90_000, vec![0,0,0,1,0x67,0x42,0,0x1f,0,0,0,1,0x68,1,0,0,0,1,0x65,9])).unwrap();
                next_m2pro_record(&mut video, 1, id, 0).await;
                assert_eq!(next_m2pro_record(&mut video, 0, id, 1).await, [0,0,0,2,0x65,9]);
            }
        }
    }

    #[tokio::test]
    async fn m2pro_verified_untake_during_setup_retires_late_reply_before_real_grant() {
        let mut f = Fixture::new(m2pro_modes(true)).await;
        let session = Arc::get_mut(&mut f.session).unwrap();
        session.params.m2pro_bluetooth_handoff = true;
        session.params.pipeline.lock().m2pro_verified = true;
        session.m2pro_first_request = Some(tokio::sync::watch::channel(Default::default()).0);
        let task = f.reconcile();
        f.modes_reply(2).await;
        let setup = read(&mut f.car).await;
        f.update(|m| m2pro_release(m, &[1]));
        let (_old, id) = f.setup_reply(&setup).await;
        f.teardown_reply().await;
        f.modes_reply(1).await;
        let setup = read(&mut f.car).await;
        let (mut next, new_id) = f.setup_reply(&setup).await;
        assert_ne!(id, new_id);
        task.await.unwrap().unwrap();
        f.video_frame(&mut next, new_id).await;
        f.update(|m| assert!(m.change(&m2pro_take())));
        assert!(!f.modes.lock().m2pro_replacement());
        let task = f.reconcile();
        f.modes_reply(2).await;
        f.teardown_reply().await;
        task.await.unwrap().unwrap();
        assert!(!f.modes.lock().main_video_allowed());
    }

    #[tokio::test]
    async fn m2pro_without_verified_handoff_keeps_the_inflight_or_installed_setup() {
        for early in [true, false] {
            let mut f = Fixture::new(m2pro_modes(true)).await;
            Arc::get_mut(&mut f.session).unwrap().params.m2pro_bluetooth_handoff = true;
            let task = f.reconcile();
            f.modes_reply(2).await;
            let setup = read(&mut f.car).await;
            if early { f.update(|m| m2pro_release(m, &[1])); }
            let (mut video, id) = f.setup_reply(&setup).await;
            let task = if early { task } else {
                task.await.unwrap().unwrap();
                assert!(!f.modes.lock().can_write_main(0));
                f.update(|m| m2pro_release(m, &[1]));
                f.reconcile()
            };
            f.modes_reply(1).await;
            tokio::time::timeout(Duration::from_secs(1), task).await.unwrap().unwrap().unwrap();
            assert!(!f.modes.lock().can_restore_screen(0));
            f.video_frame(&mut video, id).await;
            assert_eq!(f.session.params.pipeline.lock().screen_rebuilds, 0);
        }
    }

    #[tokio::test]
    async fn m2pro_take_while_idr_is_queued_stops_at_the_config_boundary() {
        let mut f = Fixture::new(m2pro_modes(true)).await;
        f.update(|m| {
            assert!(m.begin_main_setup(0));
            m2pro_release(m, &[1]);
        });
        let session = f.session.clone();
        let (mut sender, (mut video, _)) = tokio::join!(async { session.open().await.unwrap() }, async {
            let setup = read(&mut f.car).await;
            f.setup_reply(&setup).await
        });
        sender.set_resource_grant(f.modes.clone(), 0, true);
        let config = AtomicBool::new(false);
        let blocked = Notify::new();
        let check = |write: &mut dyn FnMut() -> std::io::Result<usize>| {
            if !config.load(Ordering::Acquire) {
                let result = write();
                if result.is_ok() { config.store(true, Ordering::Release); }
                return Some(result);
            }
            blocked.notify_one();
            Some(Err(std::io::ErrorKind::ResourceBusy.into()))
        };
        let idr = [0,0,0,1,0x67,0x42,0,0x1f,0,0,0,1,0x68,1,0,0,0,1,0x65,2];
        tokio::time::timeout(Duration::from_secs(2), async {
            let (written, ()) = tokio::join!(
                sender.send_external_video_while(&idr, 1000, crate::video_format::FrameOrigin::Live, &check),
                async {
                    blocked.notified().await;
                    f.update(|m| assert!(m.change(&m2pro_take())));
                });
            assert!(!written.unwrap());
        }).await.unwrap();
        assert_eq!(sender.frames_sent(), 0);
        drop(sender);
        let mut bytes = Vec::new();
        video.read_to_end(&mut bytes).await.unwrap();
        assert_eq!(bytes[4], 1);
        assert_eq!(bytes.len(), 128 + u32::from_le_bytes(bytes[..4].try_into().unwrap()) as usize);
    }

    #[test]
    fn m2pro_untake_before_setup_or_after_borrow_cannot_retain_old_video() {
        let mut pending = m2pro_modes(true);
        m2pro_release(&mut pending, &[1]);
        assert!(!pending.can_open_main(0));
        let mut streaming = m2pro_modes(true);
        assert!(streaming.begin_main_setup(0));
        assert!(streaming.accept_m2pro_keyframe_request(std::time::Instant::now()));
        m2pro_release(&mut streaming, &[1]);
        assert!(streaming.can_write_main(0));
        borrow(&mut streaming, 100);
        streaming.request_ui();
        assert!(streaming.screen_owned());
        assert!(!streaming.can_write_main(0));
    }

    #[tokio::test]
    async fn m2pro_handoff_waits_for_a_current_main_frame_after_grant_or_socket_changes() {
        for replace_socket in [false, true] {
            let mut f = Fixture::new(Modes::initial()).await;
            let (written, first_frame) = tokio::sync::watch::channel(None);
            Arc::get_mut(&mut f.session).unwrap().first_frame_written = Some(crate::screen_session::MainFrameSignal {
                modes: f.modes.clone(), written,
            });
            let task = f.reconcile();
            f.modes_reply(1).await;
            let setup = read(&mut f.car).await;
            let (mut video, id) = f.setup_reply(&setup).await;
            task.await.unwrap().unwrap();

            let session = f.session.clone();
            let control = &session.control;
            let mut handoff = std::pin::pin!(crate::airplay::m2pro_handoff_after_screen(
                &session, "test", first_frame, &|write| Some(write())));
            let mut byte = [0];
            tokio::select! {
                biased;
                _ = &mut handoff => panic!("handoff completed before any main frame"),
                result = tokio::time::timeout(Duration::from_millis(40), f.car.read(&mut byte)) => {
                    assert!(result.is_err(), "handoff wrote before any main frame");
                }
            }
            let writer = control.hold_writer_for_test().await;
            f.video_frame(&mut video, id).await;
            // The handoff has observed the old frame but cannot write while RTSP is busy.
            tokio::select! {
                biased;
                _ = &mut handoff => panic!("handoff completed while RTSP writer was held"),
                _ = std::future::ready(()) => {}
            }

            if replace_socket {
                let (released, paused) = tokio::sync::oneshot::channel();
                session.commands.send(ScreenCommand::Pause(released)).await.unwrap();
                paused.await.unwrap();
                session.params.pipeline.lock().video_stream = "FAILED".into();
            } else {
                f.update(|m| { borrow(m, 100); m.request_ui(); });
            }
            drop(writer);
            tokio::select! {
                biased;
                _ = &mut handoff => panic!("handoff stopped waiting for a valid frame"),
                result = tokio::time::timeout(Duration::from_millis(40), f.car.read(&mut byte)) => {
                    assert!(result.is_err(), "stale main frame triggered an RTSP write");
                }
            }

            let task = f.reconcile();
            f.modes_reply(1).await;
            f.teardown_reply().await;
            let setup = read(&mut f.car).await;
            let (mut video, new_id) = f.setup_reply(&setup).await;
            task.await.unwrap().unwrap();
            assert_ne!(id, new_id);
            f.video_frame(&mut video, new_id).await;

            tokio::time::timeout(Duration::from_secs(2), async {
                tokio::join!(handoff, async {
                    let request = read(&mut f.car).await;
                    let command = bplist::parse(&request.body).unwrap();
                    assert_eq!(command.get("type").and_then(Value::as_str), Some("disableBluetooth"));
                    assert_eq!(command.get("params").unwrap().get("deviceID").and_then(Value::as_str), Some("test"));
                    reply(&mut f.car, &request, 503, &[]).await;
                    assert!(tokio::time::timeout(Duration::from_millis(40), f.car.read(&mut byte)).await.is_err());
                });
            }).await.unwrap();
        }
    }

    #[tokio::test]
    async fn queued_install_rejects_old_grant_even_after_screen_is_returned() {
        let video=TcpListener::bind("127.0.0.1:0").await.unwrap();
        let socket=TcpStream::connect(video.local_addr().unwrap()).await.unwrap();
        let (mut peer,_)=video.accept().await.unwrap();let (_,write)=socket.into_split();
        let modes=Arc::new(Mutex::new(Modes::initial()));let revision=modes.lock().screen_grant_generation();
        let (commands,rx)=mpsc::channel(2);let (source,video_rx)=crate::video_queue::channel();
        let (done,accepted)=tokio::sync::oneshot::channel();
        commands.send(ScreenCommand::InstallIfOwned {
            sender:crate::screen::ScreenSender::new(write,crate::screen::ScreenCipher::ChaCha([1;32]),1920,720,false),
            modes:modes.clone(),revision,reply:done,
        }).await.unwrap();
        {let mut m=modes.lock();borrow(&mut m,100);m.request_ui();assert!(m.screen_owned());}
        let pipeline=Arc::new(Mutex::new(crate::pipeline::Pipeline::new()));
        let pump=tokio::spawn(video_pump(Arc::new(Notify::new()),Arc::new(Mutex::new(PumpStat::default())),true,pipeline,rx,video_rx,None,30,None,None));
        assert!(tokio::time::timeout(Duration::from_secs(1),accepted).await.unwrap().unwrap().is_err());
        let mut byte=[0];assert_eq!(peer.read(&mut byte).await.unwrap(),0);
        pump.abort();drop(source);
    }
    #[tokio::test]
    async fn cancelled_setup_never_installs_a_late_video_sender() {
        let mut f=Fixture::new(Modes::initial()).await;
        let task=f.reconcile();f.modes_reply(1).await;let setup=read(&mut f.car).await;
        task.abort();assert!(task.await.unwrap_err().is_cancelled());
        let body=bplist::encode(&Value::dict(vec![("streams",Value::array(vec![Value::dict(vec![("type",Value::int(110)),("dataPort",Value::int(f.video.local_addr().unwrap().port() as i64))])]))]));
        reply(&mut f.car,&setup,200,&body).await;
        assert!(tokio::time::timeout(Duration::from_millis(50),f.video.accept()).await.is_err());
    }

    #[tokio::test]
    async fn m2pro_direct_handoff_waits_for_untake_then_opens_single_type110_without_teardown() {
        let mut f = Fixture::new(m2pro_modes(false)).await;
        {
            let session = Arc::get_mut(&mut f.session).unwrap();
            session.params.head_unit_profile = "motorcycle_generic".into();
            session.params.skip_bluetooth_handoff = true;
            session.params.m2pro_bluetooth_handoff = true;
            session.activated.store(false, Ordering::Release);
            let mut p = session.params.pipeline.lock();
            p.m2pro_verified = true;
            p.control_trace_id = Some(session.control.trace_id());
        }
        assert!(f.modes.lock().m2pro_locked_initial_screen());
        assert!(!f.modes.lock().m2pro_transport());

        let mut tasks = Vec::new();
        let session = f.session.clone();
        let modes = f.modes.clone();
        let control = session.control.clone();
        let shutdown = session.shutdown.clone();
        let (startup, disable_bt) = tokio::join!(
            crate::airplay::activate_screen_before_handoff(
                &session,
                &modes,
                Some(async {
                    crate::airplay::start_m2pro_direct_handoff(
                        &mut tasks,
                        control,
                        "m2pro-phone".into(),
                        shutdown,
                        |write| Some(write()),
                    ).await
                }),
                false,
                false,
            ),
            async {
                // Initial reconcile sends modesChanged (screen=2/2) with NO prebuilt SETUP.
                f.modes_reply(2).await;
                let command = read(&mut f.car).await;
                assert_eq!(command.first_line, "POST /command RTSP/1.0");
                let body = bplist::parse(&command.body).unwrap();
                assert_eq!(body.get("type").and_then(Value::as_str), Some("disableBluetooth"));
                assert_eq!(body.get("params").unwrap().get("deviceID").and_then(Value::as_str), Some("m2pro-phone"));
                command
            },
        );
        assert!(!startup.unwrap());
        assert_eq!(f.session.params.pipeline.lock().video_stream, "WAIT_OWNERSHIP");
        assert!(tokio::time::timeout(Duration::from_millis(50), f.video.accept()).await.is_err(),
            "no prebuilt video TCP before Untake");

        // Receiver emits Untake before replying to disableBluetooth.
        f.update(|m| m2pro_release(m, &[1]));
        let reconcile = f.reconcile();
        f.modes_reply(1).await;
        let setup = read(&mut f.car).await;
        assert!(setup.first_line.starts_with("SETUP "), "expected single SCREEN_SETUP, got {}", setup.first_line);
        let (mut video, id) = f.setup_reply(&setup).await;
        reconcile.await.unwrap().unwrap();
        reply(&mut f.car, &disable_bt, 200, &[]).await;
        tasks.pop().unwrap().await.unwrap();

        f.video_frame(&mut video, id).await;
        assert_eq!(f.session.params.pipeline.lock().screen_rebuilds, 0);

        // A rejected modesChanged after requestUI retains the single live type 110.
        f.update(|m| m.request_ui());
        let feedback = f.reconcile();
        let pending = read(&mut f.car).await;
        reply(&mut f.car, &pending, 200, &bplist::encode(&Value::dict(vec![("status", Value::int(1))]))).await;
        feedback.await.unwrap().unwrap();
        assert_eq!(f.session.params.pipeline.lock().screen_rebuilds, 0);
        verify_followup_frame(&f, &mut video, id, 0x55).await;

        // A real Take still tears down the single type 110 cleanly.
        f.update(|m| assert!(m.change(&m2pro_take())));
        let take = f.reconcile();
        f.modes_reply(2).await;
        f.teardown_reply().await;
        take.await.unwrap().unwrap();
        assert_eq!(f.session.params.pipeline.lock().video_stream, "WAIT_OWNERSHIP");
    }

    async fn bootstrap_id9_fixture(profile: &str) -> (Fixture, TcpStream, u64) {
        let mut f = Fixture::with_bootstrap(Modes::id9_initial(&Value::dict(vec![]), true, "ID9 test"), true).await;
        {
            let session = Arc::get_mut(&mut f.session).unwrap();
            session.params.head_unit_profile = profile.into();
            session.params.mbux_screen_bootstrap = false;
            session.params.id9_screen_bootstrap = true;
            session.params.bmw_box_bootstrap = false;
        }
        let session = f.session.clone();
        let modes = f.modes.clone();
        let task = tokio::spawn(async move { session.bootstrap_before_record(&modes).await });
        if profile == "wireless_carplay_box" {
            f.modes_reply(1).await;
        } else {
            f.modes_reply(2).await;
            f.modes_reply(1).await;
        }
        let setup = read(&mut f.car).await;
        let (video, id) = f.setup_reply(&setup).await;
        let record = read(&mut f.car).await;
        assert_eq!(record.first_line, "RECORD / RTSP/1.0");
        reply(&mut f.car, &record, 200, &[]).await;
        task.await.unwrap().unwrap();
        (f, video, id)
    }

    #[tokio::test]
    async fn id9_repeated_request_ui_without_touch_rebuilds_screen_once() {
        let (mut f, mut video, first_id) = bootstrap_id9_fixture("bmw_id9").await;
        f.video_frame(&mut video, first_id).await;
        let installed_at = f.session.resource_state.lock().await.id9_ui_recovery.unwrap().installed_at;
        assert_eq!(f.session.params.pipeline.lock().screen_rebuilds, 0);

        let reconcile_ui = |f: &Fixture, at: std::time::Instant| {
            let session = f.session.clone();
            let modes = f.modes.clone();
            tokio::spawn(async move { session.reconcile_resource_with_ui(&modes, None, Some(at)).await })
        };

        // Too early after bootstrap install: keep existing stream.
        f.update(|m| m.request_ui());
        let early = reconcile_ui(&f, installed_at + Duration::from_millis(500));
        f.modes_reply(1).await;
        early.await.unwrap().unwrap();
        assert_eq!(f.session.params.pipeline.lock().screen_rebuilds, 0);

        // First qualifying requestUI arms recovery without disrupting normal sessions.
        f.update(|m| m.request_ui());
        let first_ui = reconcile_ui(&f, installed_at + Duration::from_secs(3));
        f.modes_reply(1).await;
        first_ui.await.unwrap().unwrap();
        assert_eq!(f.session.params.pipeline.lock().screen_rebuilds, 0);

        // Burst duplicate within 1s must not trigger rebuild.
        f.update(|m| m.request_ui());
        let burst_ui = reconcile_ui(&f, installed_at + Duration::from_millis(3500));
        f.modes_reply(1).await;
        burst_ui.await.unwrap().unwrap();
        assert_eq!(f.session.params.pipeline.lock().screen_rebuilds, 0);

        // Second spaced requestUI with zero mapped touch triggers one screen-only TEARDOWN + SETUP.
        f.update(|m| m.request_ui());
        let rebuild = reconcile_ui(&f, installed_at + Duration::from_secs(5));
        f.modes_reply(1).await;
        f.teardown_reply().await;
        let setup = read(&mut f.car).await;
        let (mut rebuilt_video, second_id) = f.setup_reply(&setup).await;
        rebuild.await.unwrap().unwrap();
        assert_ne!(second_id, first_id);
        assert_eq!(f.session.params.pipeline.lock().screen_rebuilds, 1);
        f.video_frame(&mut rebuilt_video, second_id).await;

        // Further requestUI calls after the single rebuild never loop.
        for offset in [8u64, 12] {
            f.update(|m| m.request_ui());
            let task = reconcile_ui(&f, installed_at + Duration::from_secs(offset));
            f.modes_reply(1).await;
            task.await.unwrap().unwrap();
        }
        assert_eq!(f.session.params.pipeline.lock().screen_rebuilds, 1);
        let mut byte = [0];
        assert!(tokio::time::timeout(Duration::from_millis(30), f.car.read(&mut byte)).await.is_err());
    }

    #[tokio::test]
    async fn id9_request_ui_does_not_rebuild_after_mapped_touch_or_receiver_take() {
        // Case 1: mapped touch confirms display on initial screenGrant=1.
        let (mut f, mut video, first_id) = bootstrap_id9_fixture("bmw_id9").await;
        f.video_frame(&mut video, first_id).await;
        let installed_at = f.session.resource_state.lock().await.id9_ui_recovery.unwrap().installed_at;
        let grant = f.modes.lock().screen_grant_generation();
        f.session.observe_mapped_touch(grant);
        for offset in [3u64, 6] {
            f.update(|m| m.request_ui());
            let session = f.session.clone();
            let modes = f.modes.clone();
            let task = tokio::spawn(async move {
                session.reconcile_resource_with_ui(&modes, None, Some(installed_at + Duration::from_secs(offset))).await
            });
            f.modes_reply(1).await;
            task.await.unwrap().unwrap();
        }
        assert_eq!(f.session.params.pipeline.lock().screen_rebuilds, 0);

        // Case 2: receiver Take tears down initial stream and disarms bootstrap recovery.
        let (mut f2, _video2, _id2) = bootstrap_id9_fixture("bmw_id9").await;
        let installed_at2 = f2.session.resource_state.lock().await.id9_ui_recovery.unwrap().installed_at;
        f2.update(|m| borrow(m, 100));
        let take = f2.reconcile();
        f2.modes_reply(2).await;
        f2.teardown_reply().await;
        take.await.unwrap().unwrap();
        assert!(f2.session.resource_state.lock().await.id9_ui_recovery.is_none());
        f2.update(|m| m.request_ui());
        let return_ui = {
            let session = f2.session.clone();
            let modes = f2.modes.clone();
            tokio::spawn(async move {
                session.reconcile_resource_with_ui(&modes, None, Some(installed_at2 + Duration::from_secs(3))).await
            })
        };
        f2.modes_reply(1).await;
        let setup = read(&mut f2.car).await;
        let (_rebuilt, _id3) = f2.setup_reply(&setup).await;
        return_ui.await.unwrap().unwrap();
        assert_eq!(f2.session.params.pipeline.lock().screen_rebuilds, 1);
        for offset in [6u64, 10] {
            f2.update(|m| m.request_ui());
            let session = f2.session.clone();
            let modes = f2.modes.clone();
            let task = tokio::spawn(async move {
                session.reconcile_resource_with_ui(&modes, None, Some(installed_at2 + Duration::from_secs(offset))).await
            });
            f2.modes_reply(1).await;
            task.await.unwrap().unwrap();
        }
        assert_eq!(f2.session.params.pipeline.lock().screen_rebuilds, 1);
    }

    #[tokio::test]
    async fn non_id9_profile_never_auto_rebuilds_on_repeated_request_ui() {
        let (mut f, mut video, first_id) = bootstrap_id9_fixture("wireless_carplay_box").await;
        f.video_frame(&mut video, first_id).await;
        assert!(f.session.resource_state.lock().await.id9_ui_recovery.is_none());
        let now = std::time::Instant::now();
        for offset in [3u64, 6] {
            f.update(|m| m.request_ui());
            let session = f.session.clone();
            let modes = f.modes.clone();
            let task = tokio::spawn(async move {
                session.reconcile_resource_with_ui(&modes, None, Some(now + Duration::from_secs(offset))).await
            });
            f.modes_reply(1).await;
            task.await.unwrap().unwrap();
        }
        assert_eq!(f.session.params.pipeline.lock().screen_rebuilds, 0);
    }
}
